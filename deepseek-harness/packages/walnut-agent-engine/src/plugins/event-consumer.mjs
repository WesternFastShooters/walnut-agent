import { randomBytes } from 'node:crypto'

import { EVERYTHING_CHANNEL_ID } from '../store/walnut-store.mjs'
import { computeProactivePolicy, decideProactiveDelivery, formatProactivePolicyHint } from '../rsi/rules.mjs'

const PROACTIVE_POLICY_KEY = 'proactive_policy'
const PROACTIVE_LAST_NOTIFIED_KEY = 'proactive_last_notified_at'

export const AMBIENT_MODES = Object.freeze(['passive', 'tactical'])

function formatClockTime(ts) {
  const d = new Date(Number(ts) || Date.now())
  const hh = String(d.getHours()).padStart(2, '0')
  const mm = String(d.getMinutes()).padStart(2, '0')
  const ss = String(d.getSeconds()).padStart(2, '0')
  return `${hh}:${mm}:${ss}`
}

export function formatAmbientSpeaker(ev) {
  if (ev.speaker === 'user') return '你'
  if (ev.speaker === 'known') {
    const name = typeof ev.speakerLabel === 'string' ? ev.speakerLabel.trim() : ''
    const note = typeof ev.speakerNote === 'string' ? ev.speakerNote.trim() : ''
    if (name) return note ? `${name}（${note}）` : name
    return '熟人'
  }
  if (ev.speaker === 'other') {
    const label = typeof ev.speakerLabel === 'string' && /^[A-Z]$/.test(ev.speakerLabel) ? ev.speakerLabel : ''
    return label ? `旁人${label}` : '对方/旁人'
  }
  return '环境人声'
}

export function formatEventLine(ev) {
  const time = formatClockTime(ev.timestampMs ?? ev.receivedAt)
  if (ev.kind === 'ambient_speech') {
    const who = formatAmbientSpeaker(ev)
    return `[${time} 听觉·${who}] ${ev.text}`
  }
  if (ev.kind === 'sms') {
    const sender = ev.sender || '未知号码'
    return `[${time} 短信·${sender}] ${ev.body}`
  }
  if (ev.kind === 'notification') {
    const app = ev.appName || ev.packageName || '应用'
    const head = ev.title ? `${ev.title}：` : ''
    return `[${time} 通知·${app}] ${head}${ev.text}`
  }
  return `[${time} 事件] ${ev.text || ev.body || ''}`
}

export function formatEventsForPrompt(events) {
  if (!Array.isArray(events) || events.length === 0) return ''
  const lines = events.map((ev) => formatEventLine(ev))
  return [
    '<recent_ambient_events>',
    '以下是手机刚刚通过事件监听（环境语音 / 短信 / 应用通知）捕捉到的最新动态，请结合这些实时语境理解用户当前处境：',
    ...lines,
    '</recent_ambient_events>',
  ].join('\n')
}

function buildCueHeadline(text) {
  const clean = String(text ?? '')
    .replace(/\s+/g, ' ')
    .replace(/^[-*#>\s]+/, '')
    .trim()
  if (!clean) return ''
  const firstSentence = clean.split(/[。！？!?\n]/)[0]?.trim() || clean
  return firstSentence.length <= 36 ? firstSentence : `${firstSentence.slice(0, 35)}…`
}

/**
 * 核桃 Agent (Walnut Agent) 统一事件消费中心（竹筒缓冲）：
 * - 竹筒攒满 N 条或超过 T 毫秒后统一冲刷：
 *   - passive（日常旁听）：静默送后台 summaryOrganizer 更新活摘要/记忆，不打扰主聊天流；
 *   - tactical（高敏军师/面试提词）：旁人说话直通前台受理 Agent 秒吐 1~2 句精炼反击/应对提词并广播 ambient.cue。
 */
export class WalnutEventConsumer {
  constructor(ctx, {
    store = null,
    channels = null,
    summaryOrganizer = null,
    eventHub = null,
    mode = 'passive',
    activeChannelId = EVERYTHING_CHANNEL_ID,
    maxBucketSize = 10,
    maxWindowMs = 30_000,
    maxCapacity = 30,
    tacticalMinEvents = 1,
    enabled = true,
    lifeObserver = null,
    allowTacticalFrontdesk = true,
  } = {}) {
    this.ctx = ctx
    this.store = store
    this.channels = channels
    this.summaryOrganizer = summaryOrganizer
    this.eventHub = eventHub
    this.lifeObserver = lifeObserver
    this.allowTacticalFrontdesk = allowTacticalFrontdesk !== false

    this.mode = AMBIENT_MODES.includes(mode) ? mode : 'passive'
    this.activeChannelId = String(activeChannelId || EVERYTHING_CHANNEL_ID)
    this.maxBucketSize = Math.max(1, Math.trunc(Number(maxBucketSize) || 10))
    this.maxWindowMs = Math.max(0, Math.trunc(Number(maxWindowMs ?? 30_000)))
    this.maxCapacity = Math.max(this.maxBucketSize, Math.trunc(Number(maxCapacity) || 30))
    this.tacticalMinEvents = Math.max(1, Math.trunc(Number(tacticalMinEvents) || 1))
    this.enabled = Boolean(enabled)

    /** @type {Array<object>} */
    this.bucket = []
    this.windowTimer = null
    this.inFlight = false
    this.lastCue = null
    this.stats = {
      ingested: 0,
      tacticalCues: 0,
      passiveOrganizes: 0,
    }
    this.disposed = false

    this.unsubBatch = this.ctx.on('walnut/events-batch', (batch) => {
      this.#onEventsBatch(batch)
    })
  }

  getStatus() {
    return {
      enabled: this.enabled,
      mode: this.mode,
      activeChannelId: this.activeChannelId,
      bucketCount: this.bucket.length,
      maxBucketSize: this.maxBucketSize,
      maxWindowMs: this.maxWindowMs,
      lastCue: this.lastCue ? { ...this.lastCue } : null,
      stats: { ...this.stats },
      allowTacticalFrontdesk: this.allowTacticalFrontdesk,
    }
  }

  updateConfig(patch = {}) {
    if (patch.mode !== undefined) {
      const m = String(patch.mode).trim().toLowerCase()
      if (!AMBIENT_MODES.includes(m)) {
        throw new Error(`Unsupported ambient mode: ${patch.mode}`)
      }
      this.mode = m
    }
    if (patch.enabled !== undefined) {
      this.enabled = Boolean(patch.enabled)
    }
    if (patch.activeChannelId !== undefined && String(patch.activeChannelId).trim()) {
      this.activeChannelId = String(patch.activeChannelId).trim()
    }
    if (patch.maxBucketSize !== undefined && Number.isFinite(Number(patch.maxBucketSize))) {
      this.maxBucketSize = Math.max(1, Math.trunc(Number(patch.maxBucketSize)))
    }
    if (patch.maxWindowMs !== undefined && Number.isFinite(Number(patch.maxWindowMs))) {
      this.maxWindowMs = Math.max(0, Math.trunc(Number(patch.maxWindowMs)))
    }
    if (patch.tacticalMinEvents !== undefined && Number.isFinite(Number(patch.tacticalMinEvents))) {
      this.tacticalMinEvents = Math.max(1, Math.trunc(Number(patch.tacticalMinEvents)))
    }
    this.ctx.emit('walnut/ambient-status', this.getStatus())
    return this.getStatus()
  }

  /**
   * 社交前台接管主动响应后，禁止事件消费中心再用 DeepSeek 生成提词。
   */
  setTacticalFrontdeskEnabled(enabled) {
    this.allowTacticalFrontdesk = Boolean(enabled)
    this.emitStatus?.()
    this.ctx.emit('walnut/ambient-status', this.getStatus())
    return this.getStatus()
  }

  peekBucket() {
    return this.bucket.map((e) => ({ ...e }))
  }

  /**
   * 引擎重启后从冷日志恢复最近 5 分钟内尚未消费的事件回竹筒（7.3）。
   */
  restorePendingFromStore(windowMs = 5 * 60_000) {
    if (this.disposed || !this.store || typeof this.store.listAmbientEvents !== 'function') return 0
    const sinceMs = Date.now() - Math.max(0, Math.trunc(Number(windowMs) || 0))
    const rows = this.store.listAmbientEvents({
      sinceMs,
      unconsumedOnly: true,
      limit: this.maxCapacity,
    })
    if (!Array.isArray(rows) || rows.length === 0) return 0

    const existingIds = new Set(this.bucket.map((e) => e.id))
    let restored = 0
    for (const row of rows) {
      if (existingIds.has(row.eventId)) continue
      const meta = row.metadata && typeof row.metadata === 'object' ? row.metadata : {}
      const ev = {
        id: row.eventId,
        kind: row.kind,
        source: row.source,
        speaker: row.speaker,
        text: row.text,
        body: row.kind === 'sms' ? row.text : undefined,
        timestampMs: row.timestampMs,
        receivedAt: row.createdAt,
        ...(meta.appName ? { appName: meta.appName } : {}),
        ...(meta.title ? { title: meta.title } : {}),
        ...(meta.sender ? { sender: meta.sender } : {}),
        ...(meta.sessionId ? { sessionId: meta.sessionId } : {}),
        ...(meta.durationMs ? { durationMs: meta.durationMs } : {}),
        ...(meta.confidence !== undefined ? { confidence: meta.confidence } : {}),
        ...(meta.speakerLabel ? { speakerLabel: meta.speakerLabel } : {}),
        ...(meta.speakerNote ? { speakerNote: meta.speakerNote } : {}),
        ...(meta.speakerScore !== undefined ? { speakerScore: meta.speakerScore } : {}),
        ...(meta.clientEventId ? { clientEventId: meta.clientEventId } : {}),
        allowLongTermMemory: meta.allowLongTermMemory !== false,
      }
      this.bucket.push(ev)
      existingIds.add(ev.id)
      restored += 1
    }
    if (this.bucket.length > this.maxCapacity) {
      this.bucket.splice(0, this.bucket.length - this.maxCapacity)
    }
    if (restored > 0) {
      this.#scheduleWindowTimer()
    }
    return restored
  }

  #isTacticalTriggerEvent(ev) {
    return ev?.kind === 'ambient_speech' && ev?.speaker !== 'user'
  }

  #countTacticalTriggers(list) {
    let n = 0
    for (const ev of list) {
      if (this.#isTacticalTriggerEvent(ev)) n += 1
    }
    return n
  }

  /**
   * 主动触发一次竹筒冲刷（用于定时器到期、攒满或测试显式调用）。
   */
  async flushBucket(reason = 'manual') {
    if (this.disposed || !this.enabled || this.bucket.length === 0) return null
    if (this.inFlight) return null

    const hasTacticalSpeech = this.mode === 'tactical' && this.allowTacticalFrontdesk && this.#countTacticalTriggers(this.bucket) > 0
    const shouldFrontdesk = hasTacticalSpeech

    const consumedBy = shouldFrontdesk ? 'tactical_cue' : 'summary_organizer'

    const events = this.#takeBucket()
    if (events.length === 0) return null

    this.inFlight = true
    let dispatchFailed = false
    try {
      const result = shouldFrontdesk
        ? await this.#dispatchToFrontdesk(events, {
            triggerReason: reason,
            priority: this.mode === 'tactical' ? 'urgent' : 'normal',
          })
        : await this.#dispatchToSummaryOrganizer(events, reason)
      this.#markEventsConsumed(events, consumedBy)
      return result
    } catch (err) {
      dispatchFailed = true
      console.error(`[walnut-event-consumer] flushBucket(${reason}) failed:`, err?.stack ?? err)
      if (!this.disposed) {
        this.bucket.unshift(...events)
        if (this.bucket.length > this.maxCapacity) {
          this.bucket.splice(0, this.bucket.length - this.maxCapacity)
        }
      }
      return null
    } finally {
      this.inFlight = false
      // 并发防死锁：处理期间若有新事件进入且已达阈值，补跑下一批；
      // 若本次派发失败，改走窗口定时器退避重试，避免立即递归死循环。
      if (!this.disposed && this.bucket.length > 0) {
        if (dispatchFailed) {
          this.#scheduleWindowTimer()
        } else if (this.mode === 'tactical' && this.allowTacticalFrontdesk && this.#countTacticalTriggers(this.bucket) >= this.tacticalMinEvents) {
          void this.flushBucket('tactical_queued').catch((err) => {
            console.error('[walnut-event-consumer] flushBucket(tactical_queued) failed:', err?.stack ?? err)
          })
        } else if (this.bucket.length >= this.maxBucketSize) {
          void this.flushBucket('bucket_full').catch((err) => {
            console.error('[walnut-event-consumer] flushBucket(bucket_full) failed:', err?.stack ?? err)
          })
        } else {
          this.#scheduleWindowTimer()
        }
      }
    }
  }

  #onEventsBatch(batch) {
    if (this.disposed || !this.enabled) return
    const events = Array.isArray(batch?.events) ? batch.events : []
    if (events.length === 0) return

    for (const ev of events) {
      this.bucket.push(ev)
      this.stats.ingested += 1
    }
    if (this.bucket.length > this.maxCapacity) {
      this.bucket.splice(0, this.bucket.length - this.maxCapacity)
    }

    if (this.mode === 'tactical' && this.allowTacticalFrontdesk && this.#countTacticalTriggers(this.bucket) >= this.tacticalMinEvents) {
      void this.flushBucket('tactical_auto').catch((err) => {
        console.error('[walnut-event-consumer] flushBucket(tactical_auto) failed:', err?.stack ?? err)
      })
      return
    }

    if (this.bucket.length >= this.maxBucketSize) {
      void this.flushBucket('bucket_full').catch((err) => {
        console.error('[walnut-event-consumer] flushBucket(bucket_full) failed:', err?.stack ?? err)
      })
      return
    }

    this.#scheduleWindowTimer()
  }

  #takeBucket() {
    this.#clearWindowTimer()
    if (this.bucket.length === 0) return []
    return this.bucket.splice(0)
  }

  #markEventsConsumed(events, consumedBy) {
    if (!this.store || !events || events.length === 0) return
    try {
      this.store.markAmbientEventsConsumed(events.map((e) => e.id), consumedBy)
    } catch {}
  }

  async #dispatchToFrontdesk(events, { triggerReason, priority }) {
    if (!this.channels) return null
    const channelId = this.activeChannelId || EVERYTHING_CHANNEL_ID
    const eventsBlock = formatEventsForPrompt(events)
    const policy = this.#currentProactivePolicy()
    const policyHint = formatProactivePolicyHint(policy)
    const instruction = [
      '当前处于【高敏军师 / 实时提词模式】，手机刚刚监听到以上现场对话。',
      '请站在用户立场，直接给出 1~2 句最犀利、可直接照念的应对/反击话术（不要寒暄、不要长篇大论，适合手机一眼扫完或未来镜片提词）。',
      ...(policyHint ? [policyHint] : []),
    ].join('\n')

    const syntheticPrompt = `${eventsBlock}\n\n${instruction}`

    const res = await this.channels.sendAndWait(channelId, syntheticPrompt, {
      persist: false,
    })

    const reply = res?.latestReply ?? null
    const detail = String(reply?.content ?? '').trim()
    if (!detail) return null

    this.stats.tacticalCues += 1

    const headline = buildCueHeadline(detail)
    const triggerEventIds = events.map((e) => e.id)
    let messageId = reply?.id ?? null
    if (messageId === null && this.store && typeof this.store.appendMessage === 'function') {
      const saved = this.store.appendMessage({
        channelId,
        role: 'assistant',
        content: detail,
        meta: {
          origin: 'ambient',
          mode: this.mode,
          triggerReason,
          headline,
          triggerEventIds,
        },
      })
      messageId = saved?.id ?? null
      if (saved) {
        this.ctx.emit('walnut/message-created', { channelId, message: saved })
      }
    }

    const cue = {
      type: 'ambient.cue',
      id: `cue-${Date.now().toString(36)}-${randomBytes(3).toString('hex')}`,
      channelId,
      mode: this.mode,
      triggerReason,
      priority,
      headline,
      detail,
      messageId,
      triggerEventIds,
      timestampMs: Date.now(),
    }
    // 主动开口分寸：按用户对以往主动触达的「采纳 / 忽略 / 嫌烦」决定这次要不要弹系统通知
    const decision = decideProactiveDelivery(policy, {
      now: cue.timestampMs,
      lastNotifiedAt: Number(this.store?.getKv?.(PROACTIVE_LAST_NOTIFIED_KEY, 0) ?? 0),
      priority,
    })
    cue.notify = decision.notify
    cue.notifyReason = decision.reason
    cue.policyLevel = policy?.level ?? 'normal'
    if (this.store && typeof this.store.recordProactiveEvent === 'function') {
      try {
        this.store.recordProactiveEvent({
          cueId: cue.id,
          channelId,
          messageId,
          trigger: triggerReason,
          headline,
          notified: decision.notify,
          createdAt: cue.timestampMs,
        })
        if (decision.notify) this.store.setKv(PROACTIVE_LAST_NOTIFIED_KEY, cue.timestampMs)
      } catch {}
    }
    this.lastCue = cue
    this.ctx.emit('walnut/ambient-cue', cue)
    return { route: 'frontdesk', cue, reply }
  }

  #currentProactivePolicy() {
    try {
      const cached = this.store?.getKv?.(PROACTIVE_POLICY_KEY, null)
      if (cached && typeof cached === 'object') return cached
      if (typeof this.store?.listProactiveEvents === 'function') {
        return computeProactivePolicy(this.store.listProactiveEvents({ since: Date.now() - 14 * 24 * 60 * 60 * 1000 }))
      }
    } catch {}
    return null
  }

  async #dispatchToSummaryOrganizer(events, reason) {
    this.stats.passiveOrganizes += 1
    const channelId = this.activeChannelId || EVERYTHING_CHANNEL_ID
    const memorable = events.filter((e) => e.allowLongTermMemory !== false)
    if (memorable.length === 0) {
      return { route: 'summary', skipped: true, reason: 'no_memorable_events' }
    }
    // 日常旁听 / 短信 / 通知：同时接进记忆提炼与阶段性生活主线（走 RSI 草稿 + 夜间整理）
    let lifeThreads = []
    if (this.lifeObserver && typeof this.lifeObserver.observeAmbientEvents === 'function') {
      try {
        lifeThreads = this.lifeObserver.observeAmbientEvents(memorable, { channelId }) ?? []
      } catch {}
    }
    if (this.summaryOrganizer && typeof this.summaryOrganizer.organizeFromEvents === 'function') {
      const result = await this.summaryOrganizer.organizeFromEvents(memorable, channelId)
      return { route: 'summary', reason, result, lifeThreads }
    }
    return { route: 'summary', reason, archivedCount: memorable.length, lifeThreads }
  }

  #scheduleWindowTimer() {
    if (this.maxWindowMs <= 0 || this.windowTimer || this.disposed) return
    this.windowTimer = setTimeout(() => {
      this.windowTimer = null
      void this.flushBucket('window_timeout').catch((err) => {
        console.error('[walnut-event-consumer] flushBucket(window_timeout) failed:', err?.stack ?? err)
      })
    }, this.maxWindowMs)
    this.windowTimer.unref?.()
  }

  #clearWindowTimer() {
    if (this.windowTimer) {
      clearTimeout(this.windowTimer)
      this.windowTimer = null
    }
  }

  dispose() {
    this.disposed = true
    this.#clearWindowTimer()
    if (this.unsubBatch) {
      try { this.unsubBatch() } catch {}
      this.unsubBatch = null
    }
    this.bucket.length = 0
  }
}
