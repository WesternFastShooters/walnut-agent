import { callRsiModelJson } from './llm.mjs'
import {
  isCorrectionUtterance,
  normalizeMemoryText,
  sanitizeText,
  shouldAcceptSkillCandidate,
  validateConversationReviewOutput,
  validateReviewOutput,
} from './rules.mjs'

const REVIEW_SYSTEM_PROMPT = [
  '你是个人生活助手的「复盘 Worker」。你只做一件事：把一个刚结束的后台任务复盘成草稿，写进草稿本，等夜里再洗进正式记忆。',
  '',
  '铁律：',
  '1. 只输出严格 JSON，不要任何解释、不要 Markdown 代码块。',
  '2. 不要写具体的人名、金额、完整地址、电话号码、账号；需要复用时写成 <参数>。',
  '3. 没有值得沉淀的内容就全部留空数组，宁缺毋滥。',
  '4. skill_candidate 只在「任务办成了」且「手机步骤 ≥3」或「用户中途亲手接管示范过」时才给，否则必须为 null。有用户示范时，步骤里要写清「这一段照用户的做法」。',
  '5. memory_hints 里每条都要判断：这次一次性要求（long_term=false），还是可能长期有效（long_term=true）。',
  '',
  '输出结构：',
  '{',
  '  "memory_hints": [{"text":"不超过40字的事实或偏好","kind":"preference|fact|state","long_term":true,"ttl_days":3}],',
  '  "skill_candidate": {"name":"4~14字技能名","app":"涉及的App或空","sections":{"entry":"入口","steps":"步骤","pitfalls":"容易出错的地方","done":"怎样算办成","stop":"什么时候停下交给你"}} | null,',
  '  "app_lessons": [{"app":"App名","lesson":"一句坑点"}],',
  '  "skill_outcomes": [{"name":"用到的已学技能名","outcome":"ok|failed"}]',
  '}',
].join('\n')

const CONVERSATION_REVIEW_PROMPT = [
  '你是个人生活助手的「前台对话复盘 Worker」。你读一段刚发生的纯聊天（或旁听/手机事件），把值得沉淀的东西写成草稿，等夜里洗进正式库。',
  '',
  '铁律：',
  '1. 只输出严格 JSON，不要解释、不要 Markdown 代码块。',
  '2. 不写具体人名、金额、完整地址、电话、账号。',
  '3. 宁缺毋滥：没有就留空数组 / null。',
  '4. life_threads 只收「有时效的阶段性生活主线」（这周在准备面试、下月去日本），horizon_days 是大概还有几天有效。',
  '5. expression_skill 只在用户对讲法明确吐槽或明确认可时给：总结「以后对他该怎么讲」，写成可复用的前台表达技能。',
  '6. dispatch_lessons 只在用户对「直接答 vs 派后台 / 派活漏了个人条件」有意见、重复提问或打断时给。',
  '',
  '输出结构：',
  '{',
  '  "memory_hints": [{"text":"不超过40字的事实或偏好","kind":"preference|fact|state","long_term":true,"ttl_days":3}],',
  '  "life_threads": [{"title":"不超过20字","detail":"一句背景","horizon_days":14}],',
  '  "expression_skill": {"name":"4~14字技能名","when":"什么时候用","do":"怎么讲","avoid":"别这样","example":"聊僵了→聊顺了的对照"} | null,',
  '  "dispatch_lessons": [{"kind":"over_dispatch|under_dispatch|missing_context","lesson":"一句可复用的受理规则"}]',
  '}',
].join('\n')

function formatTraceSummary(traces) {
  if (!traces || traces.length === 0) return '（本任务没有手机操作记录）'
  const lines = traces.slice(-40).map((trace) => {
    if (trace.tool === 'user_demo') {
      return `- 【用户亲手示范】${trace.appName ? `@${trace.appName} ` : ''}${trace.target || '用户接管后自己完成了这一段'}`
    }
    const target = trace.target ? ` · ${trace.target}` : ''
    const err = trace.errorCode ? ` · 错误码 ${trace.errorCode}` : ''
    return `- ${trace.tool}${trace.appName ? ` @${trace.appName}` : ''}${target} · ${trace.ok ? '成功' : '失败'}${err}`
  })
  return lines.join('\n')
}

/**
 * 复盘 Worker（白天，轻量）：任务结束、用户打断或纠正时，只往草稿本里记。
 * 永远不写正式库；正式库只有做梦 Worker 能写。
 */
export class WalnutReviewWorker {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.route = options.route ?? options.agentOptions ?? null
    this.maxTokens = Math.max(400, Number(options.maxTokens ?? 1200))
    this.maxPendingDrafts = Math.max(20, Number(options.maxPendingDrafts ?? 400))
    this.enabled = options.enabled !== false
    this.retryDelayMs = Math.max(1000, Number(options.retryDelayMs ?? 30_000))
    this.queue = []
    this.reviewedTasks = new Set()
    this.running = false
    this.disposed = false
    this.timer = null
    this.unsubscribes = []
    this.recentUserMessages = new Map()
    this.conversationQueue = new Set()
    this.ambientQueue = []
    this.minConversationUserTurns = Math.max(1, Number(options.minConversationUserTurns ?? 2))
  }

  attach() {
    if (!this.enabled) return
    this.unsubscribes.push(this.ctx.on('walnut/task-updated', ({ task }) => {
      if (!task) return
      if (!['ready', 'failed', 'stopped'].includes(task.status)) return
      this.enqueueTask(task.id)
    }))
    this.unsubscribes.push(this.ctx.on('walnut/task-handback', (payload) => {
      const taskId = payload?.taskId ?? payload?.task?.id
      if (!taskId) return
      this.enqueueTask(taskId)
    }))
    this.unsubscribes.push(this.ctx.on('walnut/message-created', ({ message }) => {
      this.#observeUserMessage(message)
    }))
  }

  dispose() {
    this.disposed = true
    for (const off of this.unsubscribes.splice(0)) {
      try { off() } catch {}
    }
    if (this.timer) {
      clearTimeout(this.timer)
      this.timer = null
    }
    this.queue.length = 0
  }

  /** 隐式反馈：纠正类话术、同一诉求 24 小时内重复提。 */
  #observeUserMessage(message) {
    if (!message || message.role !== 'user') return
    const text = String(message.content ?? '').trim()
    if (!text) return

    if (isCorrectionUtterance(text)) {
      try {
        this.store.addRsiSignal({
          kind: 'correction',
          channelId: message.channelId ?? null,
          detail: sanitizeText(text, { maxChars: 120 }),
        })
      } catch {}
    }

    const signature = normalizeMemoryText(text)
    if (!signature) return
    const now = Date.now()
    const previous = this.recentUserMessages.get(signature)
    this.recentUserMessages.set(signature, now)
    if (previous && now - previous <= 24 * 60 * 60 * 1000) {
      try {
        this.store.addRsiSignal({
          kind: 'repeat',
          channelId: message.channelId ?? null,
          detail: sanitizeText(text, { maxChars: 120 }),
        })
      } catch {}
    }
    if (this.recentUserMessages.size > 500) {
      const cutoff = now - 48 * 60 * 60 * 1000
      for (const [key, at] of this.recentUserMessages) {
        if (at < cutoff) this.recentUserMessages.delete(key)
      }
    }
  }

  recordInterrupt(taskId, { channelId = null, detail = '用户打断了任务' } = {}) {
    try {
      this.store.addRsiSignal({ kind: 'interrupt', taskId, channelId, detail })
    } catch {}
  }

  enqueueTask(taskId) {
    if (!this.enabled || this.disposed) return
    const id = String(taskId ?? '').trim()
    if (!id || this.reviewedTasks.has(id)) return
    if (!this.queue.includes(id)) this.queue.push(id)
    void this.#drain()
  }

  /** 纯前台对话也复盘：纠偏/认可、定期、切窗时入队（同频道去重）。 */
  enqueueConversation(channelId, { reason = 'manual' } = {}) {
    if (!this.enabled || this.disposed) return
    const id = String(channelId ?? '').trim()
    if (!id) return
    this.conversationQueue.add(id)
    this.lastConversationReason = reason
    void this.#drain()
  }

  /** 旁听转写 / 短信 / 通知等生活事件：攒批复盘成记忆与生活主线草稿。 */
  enqueueAmbient(events, { channelId = null } = {}) {
    if (!this.enabled || this.disposed) return
    const usable = (events ?? []).filter((ev) => ev && ev.allowLongTermMemory !== false && String(ev.text ?? ev.body ?? '').trim())
    if (usable.length === 0) return
    this.ambientQueue.push({ events: usable.slice(-30), channelId })
    while (this.ambientQueue.length > 20) this.ambientQueue.shift()
    void this.#drain()
  }

  /** 复盘让路：有后台任务在跑，或前台还有没接住的用户消息时，先排队等。 */
  #hasActiveWork() {
    try {
      const running = this.store.listTasks({ statuses: ['queued', 'working'], limit: 5 })
      if (running.length > 0) return true
      const latest = this.store.listMessages(undefined, { limit: 2 })
      if (latest.length === 2 && latest[1].role === 'user' && latest[0].role === 'user') return true
    } catch {}
    return false
  }

  async #drain() {
    if (this.running || this.disposed) return
    this.running = true
    try {
      while ((this.queue.length > 0 || this.conversationQueue.size > 0 || this.ambientQueue.length > 0) && !this.disposed) {
        if (this.#hasActiveWork()) {
          this.#scheduleRetry()
          break
        }
        if (this.queue.length > 0) {
          const taskId = this.queue.shift()
          try {
            await this.reviewTask(taskId)
          } catch {
            // 单个任务复盘失败不影响任务本身，也不阻塞后续草稿
          }
          continue
        }
        if (this.conversationQueue.size > 0) {
          const channelId = this.conversationQueue.values().next().value
          this.conversationQueue.delete(channelId)
          try {
            await this.reviewConversation(channelId)
          } catch {}
          continue
        }
        const batch = this.ambientQueue.shift()
        try {
          await this.reviewAmbient(batch.events, { channelId: batch.channelId })
        } catch {}
      }
    } finally {
      this.running = false
    }
  }

  #scheduleRetry() {
    if (this.timer || this.disposed) return
    this.timer = setTimeout(() => {
      this.timer = null
      void this.#drain()
    }, this.retryDelayMs)
    this.timer.unref?.()
  }

  #buildInput(task) {
    const reports = this.store.listTaskReports(task.id, { limit: 6 })
    const reportText = reports
      .map((report) => `[${report.state}] ${report.message}`)
      .filter(Boolean)
      .join('\n')
    const traces = this.store.listPhoneTraces(task.id, { limit: 60 })
    const originMessageId = task.originMessageId ?? null
    const userMessages = []
    if (originMessageId) {
      const rows = this.store.listMessagesFrom(task.channelId, originMessageId, { limit: 60 })
      for (const row of rows) {
        if (row.role !== 'user') continue
        userMessages.push(sanitizeText(row.content, { maxChars: 160 }))
      }
    }
    const existingMemory = this.store.formatCoreMemory(1200)
    return {
      taskText: [
        `- 任务标题：${task.title}`,
        `- 原始诉求：${sanitizeText(task.originMessage, { maxChars: 300 }) || '（无）'}`,
        `- 交付方式：${task.delivery}`,
        `- 最终状态：${task.status}`,
        `- 最后汇报：${sanitizeText(task.latestReport, { maxChars: 300 }) || '（无）'}`,
        `- 手机步骤数：${this.store.countPhoneSteps(task.id)}`,
      ].join('\n'),
      reportText: reportText || '（无结构化汇报）',
      traceText: formatTraceSummary(traces),
      userText: userMessages.length > 0 ? userMessages.map((line) => `- ${line}`).join('\n') : '（任务期间用户没有额外说话）',
      existingMemory,
      learnedSkills: [
        ...this.store.listSkillRecords({ status: 'trial' }).map((record) => `${record.name}（试用中）`),
        ...this.store.listSkillRecords({ status: 'active' }).map((record) => `${record.name}（已转正）`),
      ],
      traces,
      userMessages,
    }
  }

  async reviewTask(taskId) {
    if (!this.enabled || this.disposed) return null
    const task = this.store.getTask(taskId)
    if (!task) return null
    if (this.reviewedTasks.has(task.id)) return null

    const input = this.#buildInput(task)
    const userPrompt = [
      '## 本任务',
      input.taskText,
      '',
      '## 结构化汇报',
      input.reportText,
      '',
      '## 手机操作轨迹（只有工具、App、目标元素、成败）',
      input.traceText,
      '',
      '## 任务期间用户说过的话',
      input.userText,
      '',
      '## 现有长期记忆（节选，避免重复）',
      input.existingMemory,
      '',
      '## 已学到的技能（含试用中与已转正；本次若用过，请在 skill_outcomes 里回报结果）',
      input.learnedSkills.length > 0 ? input.learnedSkills.map((name) => `- ${name}`).join('\n') : '（暂无）',
      '',
      '请按约定 JSON 复盘。',
    ].join('\n')

    this.reviewedTasks.add(task.id)

    const raw = await callRsiModelJson(this.ctx, {
      route: this.route,
      systemPrompt: REVIEW_SYSTEM_PROMPT,
      userPrompt,
      maxTokens: this.maxTokens,
      purpose: 'rsi-review',
    })
    const parsed = validateReviewOutput(raw)
    if (!parsed) return null

    // 技能候选由代码把关（不信模型自我判断）：全自动办成 ≥3 步，或用户中途接管示范后办成
    const autoSteps = input.traces.filter((trace) => trace.tool !== 'user_demo' && trace.tool !== 'phone_handoff').length
    const handoffCount = input.traces.filter((trace) => trace.tool === 'phone_handoff' && trace.ok).length
    const demoCount = input.traces.filter((trace) => trace.tool === 'user_demo').length
    const gate = shouldAcceptSkillCandidate({
      status: task.status,
      phoneSteps: handoffCount > 0 ? autoSteps : input.traces.length,
      handoffCount,
      demoCount,
    })
    const skillCandidate = gate.accept && parsed.skillCandidate
      ? { ...parsed.skillCandidate, origin: gate.source }
      : null

    if (this.#pendingDraftCount() + 1 > this.maxPendingDrafts) return null

    const common = { taskId: task.id, channelId: task.channelId }
    let written = 0
    if (parsed.memoryHints.length > 0) {
      this.store.addRsiDraft({ ...common, kind: 'memory_hints', payload: { hints: parsed.memoryHints } })
      written += 1
    }
    if (skillCandidate) {
      this.store.addRsiDraft({ ...common, kind: 'skill_candidate', payload: skillCandidate })
      written += 1
    }
    if (parsed.appLessons.length > 0) {
      this.store.addRsiDraft({ ...common, kind: 'app_lessons', payload: { lessons: parsed.appLessons } })
      written += 1
    }
    if (parsed.skillOutcomes.length > 0) {
      this.store.addRsiDraft({ ...common, kind: 'skill_outcomes', payload: { outcomes: parsed.skillOutcomes } })
      written += 1
    }
    return { taskId: task.id, written }
  }

  #pendingDraftCount() {
    try {
      return this.store.listRsiDrafts({ status: 'pending', limit: this.maxPendingDrafts + 1 }).length
    } catch {
      return 0
    }
  }

  #writeConversationDrafts(parsed, { channelId, source }) {
    const common = { taskId: null, channelId }
    let written = 0
    if (parsed.memoryHints.length > 0) {
      this.store.addRsiDraft({ ...common, kind: 'memory_hints', payload: { hints: parsed.memoryHints, source } })
      written += 1
    }
    if (parsed.lifeThreads.length > 0) {
      this.store.addRsiDraft({ ...common, kind: 'life_thread_hints', payload: { threads: parsed.lifeThreads, source } })
      written += 1
    }
    if (parsed.expressionSkill) {
      this.store.addRsiDraft({ ...common, kind: 'expression_skill_candidate', payload: { ...parsed.expressionSkill, source } })
      written += 1
    }
    if (parsed.dispatchLessons.length > 0) {
      this.store.addRsiDraft({ ...common, kind: 'dispatch_lessons', payload: { lessons: parsed.dispatchLessons, source } })
      written += 1
    }
    return written
  }

  /**
   * 前台纯聊天复盘：只看游标之后的新对话；模型失败不推进游标（下次重试），模型正常但无产出也推进。
   */
  async reviewConversation(channelId, { force = false } = {}) {
    if (!this.enabled || this.disposed) return null
    const cursorKey = `rsi_conv_cursor:${channelId}`
    const cursor = Number(this.store.getKv(cursorKey, 0) ?? 0)
    const fresh = this.store.listMessagesFrom(channelId, cursor + 1, { limit: 40 })
      .filter((m) => m.role === 'user' || m.role === 'assistant')
    const userTurns = fresh.filter((m) => m.role === 'user').length
    if (fresh.length === 0 || (!force && userTurns < this.minConversationUserTurns)) return { skipped: true, userTurns }
    if (this.#pendingDraftCount() + 1 > this.maxPendingDrafts) return null

    const transcript = fresh
      .map((m) => `[${m.role === 'user' ? '用户' : 'Walnut'}] ${sanitizeText(m.content, { maxChars: 200 })}`)
      .join('\n')
    const userPrompt = [
      '## 现有长期记忆（节选，避免重复）',
      this.store.formatCoreMemory(1000),
      '',
      '## 已记下的生活主线',
      (typeof this.store.formatLifeThreads === 'function' && this.store.formatLifeThreads()) || '（暂无）',
      '',
      '## 相处笔记',
      (typeof this.store.formatRapportNote === 'function' && this.store.formatRapportNote()) || '（暂无）',
      '',
      '## 刚发生的对话',
      transcript,
      '',
      '请按约定 JSON 复盘。',
    ].join('\n')

    const raw = await callRsiModelJson(this.ctx, {
      route: this.route,
      systemPrompt: CONVERSATION_REVIEW_PROMPT,
      userPrompt,
      maxTokens: this.maxTokens,
      purpose: 'rsi-review-conversation',
    })
    if (!raw) return { skipped: true, reason: 'model-unavailable' }
    this.store.setKv(cursorKey, fresh[fresh.length - 1].id)
    const parsed = validateConversationReviewOutput(raw)
    if (!parsed) return { channelId, written: 0 }
    return { channelId, written: this.#writeConversationDrafts(parsed, { channelId, source: 'chat' }) }
  }

  /** 旁听 / 手机事件复盘（只提炼用户自己的生活事实与阶段性主线）。 */
  async reviewAmbient(events, { channelId = null } = {}) {
    if (!this.enabled || this.disposed || !Array.isArray(events) || events.length === 0) return null
    if (this.#pendingDraftCount() + 1 > this.maxPendingDrafts) return null
    const lines = events.map((ev) => {
      if (ev.kind === 'ambient_speech') {
        const who = ev.speaker === 'user' ? '用户' : ev.speaker === 'other' ? '旁人' : '环境人声'
        return `[旁听·${who}] ${sanitizeText(ev.text, { maxChars: 160 })}`
      }
      if (ev.kind === 'sms') return `[短信] ${sanitizeText(ev.body ?? ev.text, { maxChars: 160 })}`
      if (ev.kind === 'notification') return `[通知·${ev.appName || ev.packageName || '应用'}] ${sanitizeText(`${ev.title ? `${ev.title}：` : ''}${ev.text}`, { maxChars: 160 })}`
      return `[事件] ${sanitizeText(ev.text ?? ev.body, { maxChars: 160 })}`
    })
    const userPrompt = [
      '## 已记下的生活主线',
      (typeof this.store.formatLifeThreads === 'function' && this.store.formatLifeThreads()) || '（暂无）',
      '',
      '## 手机刚听到 / 收到的生活事件（只提炼与用户本人生活有关的事实与主线；不要 expression_skill 与 dispatch_lessons）',
      lines.join('\n'),
      '',
      '请按约定 JSON 复盘。',
    ].join('\n')
    const raw = await callRsiModelJson(this.ctx, {
      route: this.route,
      systemPrompt: CONVERSATION_REVIEW_PROMPT,
      userPrompt,
      maxTokens: this.maxTokens,
      purpose: 'rsi-review-ambient',
    })
    const parsed = validateConversationReviewOutput(raw)
    if (!parsed) return { written: 0 }
    return { written: this.#writeConversationDrafts({ ...parsed, expressionSkill: null, dispatchLessons: [] }, { channelId, source: 'ambient' }) }
  }

  /** 供测试与排障使用：同步跑完当前队列。 */
  async drainNow() {
    if (this.running) return
    await this.#drain()
  }
}
