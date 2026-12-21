export const name = 'walnut-event-hub'
export const inject = []

/**
 * 底层统一监听事件源：
 * 1. `sms`：收到新短信（发信人 + 时间 + 正文）
 * 2. `notification`：收到白名单应用通知（来源 App + 时间 + 标题 + 正文）
 * 3. `ambient_speech`：听你所听（环境语音经端侧 VAD + ASR 切句转写）
 */
export const ALLOWED_EVENT_KINDS = Object.freeze(['sms', 'notification', 'ambient_speech', 'self_speech'])

const OTP_KEYWORD_RE = /(验证码|校验码|动态码|动态密码|确认码|安全码|口令码|verification\s*code|passcode|\botp\b)/i
const DIGITS_4_TO_8_RE = /(?<!\d)\d{4,8}(?!\d)/
const MARKETING_SMS_RE = /(退订|回\s*t\b|回复\s*td|回\s*td|拒收请回复|限时特惠|满\d+减\d+|领券|免息额度|借款额度|贷款额度|点击抢购|推广短信)/i
const AMBIENT_FILLER_RE = /^[\s，。！？,.!?嗯啊哦额呃哈呵嘶哼]+$/
export function isAmbientNoise(text) {
  const clean = String(text ?? '').trim()
  if (!clean) return true
  if (AMBIENT_FILLER_RE.test(clean)) return true
  const effective = clean.replace(/[\s，。！？,.!?、；;：:""''()（）]/g, '')
  return effective.length < 2
}

export function isVerificationCodeSms(body) {
  const text = String(body ?? '').trim()
  if (!text) return false
  return OTP_KEYWORD_RE.test(text) && DIGITS_4_TO_8_RE.test(text)
}

export function isMarketingSms(body) {
  const text = String(body ?? '').trim()
  if (!text) return false
  if (isVerificationCodeSms(text)) return false
  return MARKETING_SMS_RE.test(text)
}

/**
 * 核桃 Agent (Walnut Agent) 底层事件接收与防抖攒批中心：
 * - 严格仅承接 `sms` 与 `notification` 2 个底层事件源，拒绝多余事件；
 * - 本地防线：营销短信过滤、验证码强制标注 `allowLongTermMemory: false`、短窗通知去重；
 * - 防抖攒批（debounceMs / maxBatchSize）后通过 `walnut/events-batch` 与 `walnut/trigger` 分发给上层。
 */
export class WalnutEventHub {
  constructor(ctx, options = {}) {
    this.ctx = ctx
    this.store = options.store ?? null
    this.debounceMs = Math.max(0, Math.trunc(Number(options.debounceMs ?? 1500)))
    this.maxBatchSize = Math.max(1, Math.trunc(Number(options.maxBatchSize ?? 20)))
    this.dedupWindowMs = Math.max(0, Math.trunc(Number(options.dedupWindowMs ?? 2000)))
    this.maxRecent = Math.max(10, Math.trunc(Number(options.maxRecent ?? 100)))
    this.pending = []
    this.recent = []
    this.recentNoticeKeys = new Map()
    this.recentClientEventIds = new Map()
    this.clientEventIdTtlMs = Math.max(60_000, Math.trunc(Number(options.clientEventIdTtlMs ?? 5 * 60_000)))
    this.timer = null
    this.seq = 0
    this.batchSeq = 0
    this.disposed = false
  }

  /**
   * 接收单条底层事件（`sms` 或 `notification`），执行校验、过滤与防抖入队。
   */
  ingest(raw) {
    if (this.disposed) {
      return { accepted: false, reason: 'disposed' }
    }
    if (!raw || typeof raw !== 'object') {
      return { accepted: false, reason: 'empty_payload' }
    }

    const kind = String(raw.kind ?? '').trim().toLowerCase()
    if (!ALLOWED_EVENT_KINDS.includes(kind)) {
      return { accepted: false, reason: 'unsupported_event_kind' }
    }

    const now = Date.now()
    const clientEventId = String(raw.clientEventId ?? '').trim()
    if (clientEventId) {
      this.#pruneClientEventIds(now)
      if (this.recentClientEventIds.has(clientEventId)) {
        return { accepted: false, reason: 'duplicate_client_event_id' }
      }
      this.recentClientEventIds.set(clientEventId, now)
    }

    const timestampMs = Number.isFinite(Number(raw.timestampMs ?? raw.timestamp_ms))
      ? Math.trunc(Number(raw.timestampMs ?? raw.timestamp_ms))
      : now

    let event
    if (kind === 'sms') {
      const sender = String(raw.sender ?? '').trim()
      const body = String(raw.body ?? '').trim()
      if (!body) {
        return { accepted: false, reason: 'empty_payload' }
      }
      if (isMarketingSms(body)) {
        return { accepted: false, reason: 'marketing_filtered' }
      }
      const isOtp = Boolean(raw.isVerificationCode) || isVerificationCodeSms(body)
      event = {
        id: `ev-${++this.seq}`,
        kind: 'sms',
        sender,
        timestampMs,
        body,
        isVerificationCode: isOtp,
        allowLongTermMemory: !isOtp,
        receivedAt: now,
      }
    } else if (kind === 'notification') {
      const packageName = String(raw.packageName ?? raw.pkg ?? '').trim()
      const appName = String(raw.appName ?? '').trim() || packageName
      const title = String(raw.title ?? '').trim()
      const text = String(raw.text ?? '').trim()
      const key = String(raw.key ?? '').trim()
      if (!packageName || (!title && !text)) {
        return { accepted: false, reason: 'empty_payload' }
      }

      if (this.dedupWindowMs > 0) {
        this.#pruneDedupKeys(now)
        const dedupSig = `${packageName}\u0000${title}\u0000${text}`
        const lastSeen = this.recentNoticeKeys.get(dedupSig)
        if (lastSeen !== undefined && now - lastSeen <= this.dedupWindowMs) {
          return { accepted: false, reason: 'duplicate_filtered' }
        }
        this.recentNoticeKeys.set(dedupSig, now)
      }

      event = {
        id: `ev-${++this.seq}`,
        kind: 'notification',
        packageName,
        appName,
        timestampMs,
        title,
        text,
        ...(key ? { key } : {}),
        allowLongTermMemory: true,
        receivedAt: now,
      }
    } else if (kind === 'self_speech') {
      const text = String(raw.text ?? '').trim()
      if (!text) return { accepted: false, reason: 'empty_payload' }
      if (isAmbientNoise(text)) return { accepted: false, reason: 'noise_filtered' }
      const sessionId = String(raw.sessionId ?? '').trim()
      const durationMs = Number.isFinite(Number(raw.durationMs)) ? Math.max(0, Math.trunc(Number(raw.durationMs))) : 0
      const startedMs = Number.isFinite(Number(raw.startedMs)) ? Math.trunc(Number(raw.startedMs)) : null
      const endedMs = Number.isFinite(Number(raw.endedMs)) ? Math.trunc(Number(raw.endedMs)) : null
      const clientEventIdSelf = clientEventId ? { clientEventId } : {}
      event = {
        id: `ev-${++this.seq}`,
        kind: 'self_speech',
        text,
        timestampMs,
        durationMs,
        ...(startedMs !== null ? { startedMs } : {}),
        ...(endedMs !== null ? { endedMs } : {}),
        ...(sessionId ? { sessionId } : {}),
        ...clientEventIdSelf,
        allowLongTermMemory: false,
        receivedAt: now,
      }
      this.recent.push(event)
      if (this.recent.length > this.maxRecent) {
        this.recent.splice(0, this.recent.length - this.maxRecent)
      }
      this.ctx.emit('walnut/trigger', event)
      return { accepted: true, event }
    } else {
      const text = String(raw.text ?? '').trim()
      const source = String(raw.source ?? 'phone_mic').trim() || 'phone_mic'
      const rawSpeaker = String(raw.speaker ?? 'unknown').trim().toLowerCase()
      const speaker = ['user', 'known', 'other', 'unknown'].includes(rawSpeaker) ? rawSpeaker : 'unknown'
      if (!text) {
        return { accepted: false, reason: 'empty_payload' }
      }
      if (isAmbientNoise(text)) {
        return { accepted: false, reason: 'noise_filtered' }
      }

      if (this.dedupWindowMs > 0) {
        this.#pruneDedupKeys(now)
        const dedupSig = `ambient\u0000${source}\u0000${speaker}\u0000${text}`
        const lastSeen = this.recentNoticeKeys.get(dedupSig)
        if (lastSeen !== undefined && now - lastSeen <= this.dedupWindowMs) {
          return { accepted: false, reason: 'duplicate_filtered' }
        }
        this.recentNoticeKeys.set(dedupSig, now)
      }

      const durationMs = Number.isFinite(Number(raw.durationMs)) ? Math.max(0, Math.trunc(Number(raw.durationMs))) : 0
      const confidence = Number.isFinite(Number(raw.confidence)) ? Number(raw.confidence) : null
      const sessionId = String(raw.sessionId ?? '').trim()
      const rawSpeakerLabel = String(raw.speakerLabel ?? '').replace(/[\r\n\[\]<>]/g, ' ').trim()
      const speakerLabel = speaker === 'known'
        ? rawSpeakerLabel.slice(0, 32)
        : speaker === 'other'
          ? (/^[A-Z]$/i.test(rawSpeakerLabel) ? rawSpeakerLabel.toUpperCase() : '')
          : ''
      const rawSpeakerNote = String(raw.speakerNote ?? '').replace(/[\r\n\[\]<>]/g, ' ').trim()
      const speakerNote = speaker === 'known' ? rawSpeakerNote.slice(0, 64) : ''
      const speakerScore = Number.isFinite(Number(raw.speakerScore)) ? Number(raw.speakerScore) : null

      event = {
        id: `ev-${++this.seq}`,
        kind: 'ambient_speech',
        source,
        speaker,
        ...(speakerLabel ? { speakerLabel } : {}),
        ...(speakerNote ? { speakerNote } : {}),
        ...(speakerScore !== null ? { speakerScore } : {}),
        ...(clientEventId ? { clientEventId } : {}),
        text,
        timestampMs,
        durationMs,
        ...(confidence !== null ? { confidence } : {}),
        ...(sessionId ? { sessionId } : {}),
        allowLongTermMemory: true,
        receivedAt: now,
      }
    }

    if (this.store && event.allowLongTermMemory !== false) {
      try {
        this.store.appendAmbientEvent(event)
      } catch {}
    }

    this.recent.push(event)
    if (this.recent.length > this.maxRecent) {
      this.recent.splice(0, this.recent.length - this.maxRecent)
    }

    this.pending.push(event)
    if (this.pending.length >= this.maxBatchSize || this.debounceMs === 0) {
      this.flush()
    } else {
      this.#scheduleFlush()
    }

    return { accepted: true, event }
  }

  /** 立即冲刷当前攒批队列，向事件总线发出 `walnut/events-batch` 与逐条 `walnut/trigger`。 */
  flush() {
    if (this.timer) {
      clearTimeout(this.timer)
      this.timer = null
    }
    if (this.pending.length === 0) return null

    const events = this.pending.splice(0)
    const batch = {
      id: `batch-${++this.batchSeq}`,
      flushedAt: Date.now(),
      count: events.length,
      events,
    }
    this.ctx.emit('walnut/events-batch', batch)
    for (const ev of events) {
      this.ctx.emit('walnut/trigger', ev)
    }
    return batch
  }

  listRecent(limit = 50) {
    const n = Math.max(1, Math.min(this.maxRecent, Math.trunc(Number(limit ?? 50))))
    return this.recent.slice(-n)
  }

  pendingCount() {
    return this.pending.length
  }

  dispose() {
    this.disposed = true
    if (this.timer) {
      clearTimeout(this.timer)
      this.timer = null
    }
    this.pending.length = 0
    this.recentNoticeKeys.clear()
    this.recentClientEventIds.clear()
  }

  #scheduleFlush() {
    if (this.timer) clearTimeout(this.timer)
    this.timer = setTimeout(() => {
      this.timer = null
      this.flush()
    }, this.debounceMs)
    this.timer.unref?.()
  }

  #pruneDedupKeys(now) {
    const cutoff = now - this.dedupWindowMs
    for (const [k, ts] of this.recentNoticeKeys) {
      if (ts < cutoff) this.recentNoticeKeys.delete(k)
    }
  }

  #pruneClientEventIds(now) {
    const cutoff = now - this.clientEventIdTtlMs
    for (const [k, ts] of this.recentClientEventIds) {
      if (ts < cutoff) this.recentClientEventIds.delete(k)
    }
  }
}

export function apply(ctx, config = {}) {
  const hub = config?.hub ?? new WalnutEventHub(ctx, config)
  ctx.effect(() => () => {
    hub.dispose()
  })
}
