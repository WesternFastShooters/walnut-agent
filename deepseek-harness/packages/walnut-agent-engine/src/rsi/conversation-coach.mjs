import {
  buildCommunicationDirective,
  buildDispatchDirective,
  computeProactivePolicy,
  detectCommunicationFeedback,
  detectDispatchFeedback,
  detectProactiveFeedback,
  extractLifeThreadCandidate,
  normalizeProactiveOutcome,
  PROACTIVE_IGNORE_AFTER_MS,
  PROACTIVE_REPLY_WINDOW_MS,
  sanitizeText,
} from './rules.mjs'

export const DISPATCH_NOTE_KEY = 'dispatch'
export const PROACTIVE_POLICY_KEY = 'proactive_policy'
export const PROACTIVE_LAST_NOTIFIED_KEY = 'proactive_last_notified_at'

/**
 * 前台「当场纠偏」教练（白天快通道，零模型调用、同步执行）：
 * 用户每说一句话，在前台受理 Agent 生成回复「之前」先过一遍：
 * 1) 表达吐槽/认可（听不懂、别掉书袋、画图讲 / 秒懂了）→ 立刻写进相处笔记的「用户亲口要求」，本轮尾部就带上；
 * 2) 派活分寸负反馈（直接说就行 / 你倒是去办啊 / 我不是说过…）→ 立刻写进「受理分寸」笔记；
 * 3) 主动提醒的回应（嫌烦 / 接话采纳）→ 结算主动触达台账并即时重算「何时开口」策略；
 * 4) 有时效的生活主线（这周在准备面试 / 下月去日本）→ 立刻记进生活主线；
 * 同时写信号与草稿，交给复盘 Worker 与夜里做梦进一步沉淀成前台表达类 Skill。
 */
export class WalnutConversationCoach {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.reviewWorker = options.reviewWorker ?? null
    this.enabled = options.enabled !== false
    this.reviewEveryUserMessages = Math.max(0, Math.trunc(Number(options.reviewEveryUserMessages ?? 0)))
    this.replyWindowMs = Math.max(1000, Number(options.replyWindowMs ?? PROACTIVE_REPLY_WINDOW_MS))
    this.ignoreAfterMs = Math.max(1000, Number(options.ignoreAfterMs ?? PROACTIVE_IGNORE_AFTER_MS))
    this.quickStopMs = Math.max(1000, Number(options.quickStopMs ?? 90_000))
    this.now = typeof options.now === 'function' ? options.now : () => Date.now()
    this.userCounters = new Map()
    this.unsubscribes = []
  }

  attach() {
    if (!this.enabled) return
    this.unsubscribes.push(this.ctx.on('walnut/task-updated', ({ task }) => {
      if (!task || task.status !== 'stopped') return
      this.#observeQuickStop(task)
    }))
  }

  dispose() {
    for (const off of this.unsubscribes.splice(0)) {
      try { off() } catch {}
    }
  }

  #latestAssistant(channelId) {
    try {
      const recent = this.store.listMessages(channelId, { limit: 8 })
      return [...recent].reverse().find((m) => m.role === 'assistant' && m.meta?.delivery !== 'turn-error') ?? null
    } catch {
      return null
    }
  }

  #signal(kind, { channelId = null, taskId = null, detail = '' } = {}) {
    try {
      this.store.addRsiSignal({ kind, channelId, taskId, detail: sanitizeText(detail, { maxChars: 160 }), createdAt: this.now() })
    } catch {}
  }

  #draft(kind, payload, { channelId = null, taskId = null } = {}) {
    try {
      this.store.addRsiDraft({ kind, payload, channelId, taskId })
    } catch {}
  }

  /**
   * 同步过一遍用户这句话；返回要附在本轮尾部的即时指引（extraContext）。
   * 在 channel-manager 组装本轮用户消息之前调用，保证「当场纠错，本轮就改」。
   */
  observeUserTurn(channelId, text) {
    if (!this.enabled) return { extraContext: '', applied: [] }
    const raw = String(text ?? '').trim()
    if (!raw) return { extraContext: '', applied: [] }
    const now = this.now()
    const applied = []
    const lines = []
    const lastAssistant = this.#latestAssistant(channelId)
    const assistantText = String(lastAssistant?.content ?? '')

    // 1) 表达方式：吐槽 / 认可 → 立即写相处笔记
    const comm = detectCommunicationFeedback(raw)
    if (comm.polarity && (lastAssistant || comm.longTerm)) {
      const directive = buildCommunicationDirective(comm, { assistantText })
      if (directive) {
        try {
          this.store.appendUserRapportDirective(directive)
          applied.push({ type: 'rapport', polarity: comm.polarity, directive })
        } catch {}
      }
      this.#signal(comm.polarity === 'complaint' ? 'communication_complaint' : 'communication_praise', {
        channelId,
        detail: `${comm.tags.join(',')}｜${raw}`,
      })
      this.#draft('conversation_feedback', {
        polarity: comm.polarity,
        tags: comm.tags,
        longTerm: comm.longTerm,
        userText: sanitizeText(raw, { maxChars: 160 }),
        assistantExcerpt: sanitizeText(assistantText, { maxChars: 240 }),
        directive,
        at: now,
      }, { channelId })
      if (comm.polarity === 'complaint') {
        lines.push(
          '### 他刚刚在纠正你的讲法（已记进相处笔记，从本轮起立刻生效）',
          `- ${directive || '换一种他能听懂的讲法'}`,
          '- 先别急着往下讲：换成他熟悉的参照物重讲刚才那段；目录里若有 `frontdesk-plain-explainer` / `frontdesk-visual-explainer` 技能，先用 `skill` 工具加载再重讲。',
        )
      } else if (directive) {
        lines.push('### 他刚刚认可了你的讲法（已记进相处笔记）', `- ${directive}`)
      }
      this.reviewWorker?.enqueueConversation?.(channelId, { reason: `feedback-${comm.polarity}` })
    }

    // 2) 受理 / 派活分寸
    const dispatch = detectDispatchFeedback(raw)
    if (dispatch.kind) {
      const lastTask = this.#latestTask(channelId)
      const directive = buildDispatchDirective(dispatch.kind, { text: raw, topic: lastTask?.title ?? '' })
      if (directive) {
        try {
          this.store.appendRsiNoteDirective(DISPATCH_NOTE_KEY, directive)
          applied.push({ type: 'dispatch', kind: dispatch.kind, directive })
        } catch {}
        lines.push('### 他刚刚对你的受理/派活方式有意见（已记进受理分寸，本轮立刻照做）', `- ${directive}`)
      }
      this.#signal('dispatch_feedback', { channelId, taskId: lastTask?.id ?? null, detail: `${dispatch.kind}｜${raw}` })
      this.#draft('dispatch_lessons', {
        lessons: [{ kind: dispatch.kind, lesson: directive || raw }],
        userText: sanitizeText(raw, { maxChars: 160 }),
        lastTaskTitle: lastTask?.title ?? '',
      }, { channelId, taskId: lastTask?.id ?? null })
      if (dispatch.kind === 'missing_context') {
        const condition = sanitizeText(raw, { maxChars: 100 })
        this.#draft('memory_hints', { hints: [{ text: condition, kind: 'preference', longTerm: true, ttlDays: null }] }, { channelId })
      }
      this.reviewWorker?.enqueueConversation?.(channelId, { reason: `dispatch-${dispatch.kind}` })
    }

    // 3) 主动提醒的回应
    const proactive = this.#observeProactiveReply(channelId, raw, now)
    if (proactive) applied.push(proactive)
    if (proactive?.outcome === 'annoyed') {
      lines.push('### 他嫌你主动打扰（已收敛主动开口频率）', '- 这轮先道个歉、一句话收住，别再主动推送或追问。')
    }

    // 4) 阶段性生活主线
    const life = extractLifeThreadCandidate(raw, now)
    if (life) {
      try {
        const res = this.store.upsertLifeThread({ title: life.title, expiresAt: life.expiresAt, source: 'chat', now })
        applied.push({ type: 'life-thread', status: res.status, id: res.thread?.id ?? null, title: life.title })
      } catch {}
    }

    // 5) 纯聊天的常规复盘放到夜里做梦时补跑（conversations 阶段），白天只在出现明确反馈时即时复盘，不抢前台额度
    const count = (this.userCounters.get(channelId) ?? 0) + 1
    this.userCounters.set(channelId, count)
    if (this.reviewEveryUserMessages > 0 && count % this.reviewEveryUserMessages === 0) {
      this.reviewWorker?.enqueueConversation?.(channelId, { reason: 'periodic' })
    }

    return { extraContext: lines.join('\n'), applied }
  }

  #latestTask(channelId) {
    try {
      return this.store.listTasks({ channelId, limit: 1 })[0] ?? null
    } catch {
      return null
    }
  }

  #observeQuickStop(task) {
    const createdAt = Number(task.createdAt ?? 0)
    if (!createdAt || this.now() - createdAt > this.quickStopMs) return
    this.#draft('dispatch_lessons', {
      lessons: [{ kind: 'over_dispatch', lesson: `「${sanitizeText(task.title, { maxChars: 30 })}」刚派出去就被叫停：这类诉求先确认或直接答` }],
      userText: '',
      lastTaskTitle: task.title,
    }, { channelId: task.channelId, taskId: task.id })
  }

  // ------------------------------------------------------------------ 主动触达

  #observeProactiveReply(channelId, raw, now) {
    let event = null
    try {
      event = this.store.latestUnresolvedProactiveEvent({ channelId, withinMs: this.replyWindowMs, now })
    } catch {}
    const annoyed = detectProactiveFeedback(raw) === 'annoyed'
    if (!event && annoyed) {
      // 已经结算过（比如被划掉记成忽略）但用户随后骂了一句：仍然按「嫌烦」覆盖最近一次
      try {
        event = this.store.listProactiveEvents({ since: now - this.ignoreAfterMs * 2, limit: 1 })[0] ?? null
      } catch {}
    }
    if (!event) return null
    const outcome = annoyed ? 'annoyed' : 'adopted'
    return this.recordProactiveFeedback(event.cueId, outcome, { now, detail: raw })
  }

  /** 显式（通知按钮 / API）或隐式（接话 / 骂一句）结算一次主动触达，并立刻重算主动策略。 */
  recordProactiveFeedback(cueId, outcome, { now = this.now(), detail = '' } = {}) {
    const normalized = normalizeProactiveOutcome(outcome)
    if (!normalized) return null
    const resolved = this.store.resolveProactiveEvent(cueId, normalized, { now })
    if (!resolved) return null
    this.#signal(`proactive_${normalized}`, { channelId: resolved.channelId, detail: detail || resolved.headline })
    this.#draft('proactive_feedback', { cueId: resolved.cueId, outcome: normalized, trigger: resolved.trigger, at: now }, { channelId: resolved.channelId })
    const policy = this.recomputeProactivePolicy(now)
    try {
      this.ctx.emit('walnut/proactive-policy', { policy, cueId: resolved.cueId, outcome: normalized })
    } catch {}
    return { type: 'proactive', cueId: resolved.cueId, outcome: normalized, policy }
  }

  sweepIgnored(now = this.now()) {
    const rows = this.store.sweepIgnoredProactiveEvents({ now, afterMs: this.ignoreAfterMs })
    for (const row of rows) this.#signal('proactive_ignored', { channelId: row.channelId, detail: row.cueId })
    if (rows.length > 0) this.recomputeProactivePolicy(now)
    return rows.length
  }

  recomputeProactivePolicy(now = this.now(), { rsiRunId = null } = {}) {
    const events = this.store.listProactiveEvents({ since: now - 14 * 24 * 60 * 60 * 1000, limit: 1000 })
    const policy = { ...computeProactivePolicy(events, now), computedAt: now }
    this.store.setKv(PROACTIVE_POLICY_KEY, policy, { rsiRunId })
    return policy
  }

  getProactivePolicy(now = this.now()) {
    const cached = this.store.getKv(PROACTIVE_POLICY_KEY, null)
    if (cached && typeof cached === 'object') return cached
    return computeProactivePolicy([], now)
  }

  // ------------------------------------------------------------------ 旁听 / 系统事件

  /** 旁听转写 / 短信 / 通知里的生活主线：先确定性抓取，再交给复盘 Worker 做模型提炼。 */
  observeAmbientEvents(events, { channelId = null } = {}) {
    if (!this.enabled || !Array.isArray(events) || events.length === 0) return []
    const now = this.now()
    const captured = []
    for (const ev of events) {
      if (ev?.allowLongTermMemory === false) continue
      const text = ev.kind === 'sms' ? (ev.body ?? ev.text) : ev.text
      if (ev.kind === 'ambient_speech' && ev.speaker && ev.speaker !== 'user') continue
      const life = extractLifeThreadCandidate(text, now)
      if (!life) continue
      try {
        const res = this.store.upsertLifeThread({ title: life.title, expiresAt: life.expiresAt, source: ev.kind === 'ambient_speech' ? 'ambient' : 'event', now })
        captured.push(res.thread)
      } catch {}
    }
    this.reviewWorker?.enqueueAmbient?.(events, { channelId })
    return captured
  }
}
