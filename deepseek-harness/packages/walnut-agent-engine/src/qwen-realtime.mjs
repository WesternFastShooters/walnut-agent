// 通义千问实时模型（Qwen3.8-Omni-Flash-Realtime）WebSocket 客户端。
import { EventEmitter } from 'node:events'
import { connectWebSocket } from './mini-ws.mjs'

export const QWEN_DEFAULT_MODEL = 'qwen3.8-omni-flash-realtime'
export const QWEN_REGIONS = Object.freeze({
  beijing: 'cn-beijing.maas.aliyuncs.com',
  singapore: 'ap-southeast-1.maas.aliyuncs.com',
})

export const DEFAULT_TURN_DETECTION = Object.freeze({
  type: 'semantic_vad',
  interrupt_response: false,
  silence_duration_ms: 600,
})

export function normalizeQwenRegion(raw) {
  const v = String(raw ?? '').trim().toLowerCase()
  if (v === 'singapore' || v === 'sg' || v === 'ap-southeast-1') return 'singapore'
  return 'beijing'
}

export function maskSecret(secret) {
  const s = String(secret ?? '').trim()
  if (!s) return ''
  if (s.length <= 8) return '****'
  return `${s.slice(0, 5)}…${s.slice(-4)}`
}

/**
 * 拼出千问实时模型接入地址。
 * qwen3.8-omni-flash-realtime 必须使用业务空间专属域名（见 docs/MULTI_AGENT_SPEC.md §6.4）。
 */
function normalizeWorkspaceId(raw) {
  return String(raw ?? '').trim()
    .replace(/[\u2010-\u2015\u2212\uFF0D]/g, '-')
    .replace(/[\s\u200B\uFEFF]/g, '')
}

export function buildQwenRealtimeUrl({ region = 'beijing', workspaceId = '', model = QWEN_DEFAULT_MODEL, url = '' } = {}) {
  const override = String(url ?? '').trim()
  if (override) return override
  const space = normalizeWorkspaceId(workspaceId)
  if (!space) {
    const err = new Error('缺少千问业务空间 ID')
    err.code = 'QWEN_WORKSPACE_ID_MISSING'
    throw err
  }
  const hostSuffix = QWEN_REGIONS[normalizeQwenRegion(region)] ?? QWEN_REGIONS.beijing
  const cleanModel = String(model ?? '').trim() || QWEN_DEFAULT_MODEL
  return `wss://${space}.${hostSuffix}/api-ws/v1/realtime?model=${encodeURIComponent(cleanModel)}`
}

/**
 * 从环境变量、构造参数和运行时补丁里解析千问配置。
 */
export function resolveQwenConfig({ env = process.env, base = {}, patch = {} } = {}) {
  const pick = (...vals) => {
    for (const v of vals) {
      if (v !== undefined && v !== null && String(v).trim() !== '') return String(v).trim()
    }
    return ''
  }
  const apiKey = pick(patch.apiKey, base.apiKey, env.QWEN_API_KEY, env.DASHSCOPE_API_KEY)
  const region = normalizeQwenRegion(pick(patch.region, base.region, env.WALNUT_QWEN_REGION, 'beijing'))
  const workspaceId = normalizeWorkspaceId(pick(patch.workspaceId, base.workspaceId, env.WALNUT_QWEN_WORKSPACE_ID))
  const model = pick(patch.model, base.model, env.WALNUT_QWEN_MODEL, QWEN_DEFAULT_MODEL)
  const url = pick(patch.url, base.url, env.WALNUT_QWEN_WS_URL)
  return { apiKey, region, workspaceId, model, url }
}

/**
 * 一条常开的千问实时会话连接。
 * 事件：'ready'、'response' ({ trigger, text, toolCalls, responseId })、'error'、'close'。
 */
export class QwenRealtimeClient extends EventEmitter {
  constructor({
    apiKey,
    region = 'beijing',
    workspaceId = '',
    model = QWEN_DEFAULT_MODEL,
    url = '',
    instructions = '',
    tools = [],
    turnDetection = DEFAULT_TURN_DETECTION,
    connectTimeoutMs = 15_000,
    onToolCall = null,
  } = {}) {
    super()
    this.apiKey = String(apiKey ?? '').trim()
    this.region = normalizeQwenRegion(region)
    this.workspaceId = String(workspaceId ?? '').trim()
    this.model = String(model ?? '').trim() || QWEN_DEFAULT_MODEL
    this.url = String(url ?? '').trim()
    this.instructions = String(instructions ?? '')
    this.tools = Array.isArray(tools) ? tools : []
    // null / { type: 'manual' } 表示手动分轮：由调用方 commit + response.create 触发回复。
    this.turnDetection = turnDetection === null || turnDetection?.type === 'manual' || turnDetection?.manual === true
      ? null
      : { ...DEFAULT_TURN_DETECTION, ...(turnDetection ?? {}) }
    this.connectTimeoutMs = Math.max(1000, Math.trunc(Number(connectTimeoutMs) || 15_000))
    this.onToolCall = typeof onToolCall === 'function' ? onToolCall : null

    this.ws = null
    this.ready = false
    this.closed = false
    this.nextPrompt = null
    this.current = null
    this.pendingToolCalls = null
    this.lastError = null
    this.rawEvents = 0
    this.keepaliveTimer = null
    this.eventStats = {
      speechStarted: 0,
      speechStopped: 0,
      committed: 0,
      responsesStarted: 0,
      responsesDone: 0,
      errors: 0,
      lastEventType: '',
      eventTypes: {},
    }
  }

  get endpointUrl() {
    if (!this.apiKey) {
      const err = new Error('缺少千问 API Key')
      err.code = 'QWEN_KEY_MISSING'
      throw err
    }
    return buildQwenRealtimeUrl({
      region: this.region,
      workspaceId: this.workspaceId,
      model: this.model,
      url: this.url,
    })
  }

  async connect() {
    if (this.ws) return
    const url = this.endpointUrl
    const ws = await connectWebSocket(url, {
      headers: {
        Authorization: `Bearer ${this.apiKey}`,
      },
      handshakeTimeoutMs: this.connectTimeoutMs,
    })
    if (this.closed) {
      ws.close(1000, 'cancelled')
      return
    }
    this.ws = ws
    const readyPromise = new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        cleanup()
        reject(Object.assign(new Error('等待千问会话确认超时'), { code: 'QWEN_READY_TIMEOUT' }))
      }, this.connectTimeoutMs)
      timer.unref?.()
      const onReady = () => {
        cleanup()
        resolve()
      }
      const onErr = (err) => {
        cleanup()
        reject(err instanceof Error ? err : new Error(String(err)))
      }
      const onClose = () => {
        cleanup()
        reject(Object.assign(new Error('千问连接已关闭'), { code: 'QWEN_CONNECTION_CLOSED' }))
      }
      const cleanup = () => {
        clearTimeout(timer)
        this.off('_session_updated', onReady)
        this.off('_fatal', onErr)
        this.off('close', onClose)
      }
      this.on('_session_updated', onReady)
      this.on('_fatal', onErr)
      this.on('close', onClose)
    })

    ws.on('message', (data, info) => {
      if (info?.binary) return
      this.#handleMessage(String(data))
    })
    ws.on('close', (code, reason) => {
      this.ready = false
      this.#stopKeepalive()
      this.emit('close', { code, reason })
    })
    ws.on('error', (err) => {
      this.emit('error', err)
    })

    this.#send({
      type: 'session.update',
      session: this.#buildSessionPayload(),
    })

    try {
      await readyPromise
    } catch (err) {
      this.close()
      throw err
    }
    this.ready = true
    this.readyAt = Date.now()
    this.#startKeepalive()
    this.emit('ready')
  }

  #buildSessionPayload() {
    const session = {
      modalities: ['text'],
      instructions: this.instructions,
      turn_detection: this.turnDetection === null
        ? null
        : {
            type: this.turnDetection.type ?? 'semantic_vad',
            interrupt_response: false,
            ...(this.turnDetection.silence_duration_ms !== undefined
              ? { silence_duration_ms: Number(this.turnDetection.silence_duration_ms) }
              : {}),
          },
    }
    if (this.tools.length > 0) {
      session.tools = this.tools
    }
    return session
  }

  #send(payload) {
    if (!this.ws || !this.ws.open) return false
    return this.ws.send(JSON.stringify(payload), { binary: false })
  }

  #startKeepalive() {
    this.#stopKeepalive()
    this.keepaliveTimer = setInterval(() => {
      if (!this.ws || !this.ws.open) return
      try { this.ws.ping('keepalive') } catch {}
    }, 20_000)
    this.keepaliveTimer.unref?.()
  }

  #stopKeepalive() {
    if (this.keepaliveTimer) {
      clearInterval(this.keepaliveTimer)
      this.keepaliveTimer = null
    }
  }

  #handleMessage(raw) {
    let ev
    try {
      ev = JSON.parse(raw)
    } catch {
      return
    }
    if (!ev || typeof ev !== 'object') return
    this.rawEvents += 1
    const type = String(ev.type ?? '')
    this.eventStats.lastEventType = type
    this.eventStats.eventTypes[type] = (this.eventStats.eventTypes[type] ?? 0) + 1
    if (type.includes('speech_started')) this.eventStats.speechStarted += 1
    if (type.includes('speech_stopped')) this.eventStats.speechStopped += 1
    if (type === 'input_audio_buffer.committed') this.eventStats.committed += 1
    if (type === 'response.created') this.eventStats.responsesStarted += 1
    if (type === 'response.done') this.eventStats.responsesDone += 1
    if (type === 'error' || type === 'session.error') this.eventStats.errors += 1
    if (!type.includes('.delta') && type !== 'response.output_item.added' && type !== 'response.output_item.done' && type !== 'response.function_call_arguments.done') {
      try { this.emit('server-event', { type, event: ev }) } catch {}
    }

    if (type === 'session.created') {
      this.sessionId = ev.session?.id ?? this.sessionId ?? null
      return
    }
    if (type === 'session.updated') {
      this.sessionId = ev.session?.id ?? this.sessionId ?? null
      this.emit('_session_updated', ev)
      return
    }
    if (type === 'response.created') {
      const prompt = this.nextPrompt ?? { trigger: 'ambient', toolFollowup: false }
      this.nextPrompt = null
      this.current = {
        id: ev.response?.id ?? null,
        trigger: prompt.trigger,
        toolFollowup: Boolean(prompt.toolFollowup),
        text: '',
        sawDelta: false,
        calls: [],
        callMeta: new Map(),
      }
      this.emit('response-started', { trigger: this.current.trigger })
      return
    }
    if (type === 'response.output_item.added' || type === 'response.output_item.done') {
      const item = ev.item
      if (item && item.type === 'function_call') {
        const id = item.call_id ?? item.id ?? ''
        if (id && this.current) {
          this.current.callMeta.set(id, { name: item.name ?? '', call_id: item.call_id ?? item.id ?? '' })
        }
      }
      return
    }
    if (type === 'response.function_call_arguments.done') {
      if (this.current) {
        const callId = String(ev.call_id ?? '')
        const meta = this.current.callMeta.get(callId) ?? {}
        this.current.calls.push({
          call_id: callId || `call_${this.current.calls.length}`,
          name: String(ev.name ?? meta.name ?? ''),
          arguments: String(ev.arguments ?? ''),
        })
      }
      return
    }
    if (type === 'response.text.delta' || type === 'response.output_text.delta') {
      const delta = String(ev.delta ?? '')
      if (this.current) {
        this.current.text += delta
        if (delta) this.current.sawDelta = true
      }
      return
    }
    if (type === 'response.text.done' || type === 'response.output_text.done') {
      const text = String(ev.text ?? '')
      if (this.current && !this.current.sawDelta && text) this.current.text = text
      return
    }
    if (type === 'response.done') {
      this.#finalizeResponse(ev.response ?? ev)
      return
    }
    if (type === 'error' || type === 'session.error') {
      const errObj = ev.error ?? ev
      const message = String(errObj?.message ?? errObj?.code ?? '千问实时接口返回错误')
      const err = Object.assign(new Error(message), { code: String(errObj?.code ?? 'QWEN_ERROR') })
      this.lastError = message
      if (!this.ready) this.emit('_fatal', err)
      this.emit('error', err)
    }
  }

  #finalizeResponse(responseObj) {
    const cur = this.current
    this.current = null
    if (!cur) return
    const calls = [...cur.calls]
    if (Array.isArray(responseObj?.output)) {
      for (const item of responseObj.output) {
        if (item?.type === 'function_call' && item.call_id && !calls.some((c) => c.call_id === item.call_id)) {
          calls.push({
            call_id: item.call_id,
            name: String(item.name ?? ''),
            arguments: String(item.arguments ?? ''),
          })
        }
      }
    }
    const text = String(cur.text ?? '').trim()
    const result = {
      responseId: cur.id ?? responseObj?.id ?? null,
      trigger: cur.trigger,
      toolFollowup: cur.toolFollowup,
      text,
      toolCalls: calls,
    }
    if (calls.length > 0 && this.onToolCall) {
      void this.#handleToolCalls(result).catch((err) => {
        this.emit('error', err instanceof Error ? err : new Error(String(err)))
      })
      this.emit('response', result)
      return
    }
    this.emit('response', result)
  }

  async #handleToolCalls(result) {
    let wantsFollowup = true
    for (const call of result.toolCalls) {
      let outputObj
      try {
        const args = call.arguments ? JSON.parse(call.arguments) : {}
        outputObj = await this.onToolCall({ name: call.name, arguments: args, call_id: call.call_id, trigger: result.trigger })
      } catch (err) {
        outputObj = { ok: false, error: `工具调用失败：${err?.message ?? err}` }
      }
      if (outputObj && outputObj.followup === false) wantsFollowup = false
      const output = typeof outputObj === 'string'
        ? outputObj
        : JSON.stringify(outputObj ?? { ok: false, error: '工具没有返回结果' })
      if (outputObj && outputObj.triggerFollowup === true) wantsFollowup = true
      this.#send({
        type: 'conversation.item.create',
        item: {
          type: 'function_call_output',
          call_id: call.call_id,
          output,
        },
      })
    }
    if (wantsFollowup) {
      this.createResponse({ trigger: result.trigger, toolFollowup: true })
    }
  }

  /** 追加一段 base64 编码的 PCM 音频（客户端自定义方法）。 */
  appendAudioBase64(base64Audio) {
    if (!this.ready) return false
    return this.#send({
      type: 'input_audio_buffer.append',
      audio: base64Audio,
    })
  }

  /** 手动分轮模式下提交当前音频缓冲，生成一条用户音频消息（不触发回复）。 */
  commitAudio() {
    if (!this.ready) return false
    return this.#send({ type: 'input_audio_buffer.commit' })
  }

  /** 追加二进制 PCM16 帧。 */
  appendAudioBuffer(pcmBuffer) {
    if (!pcmBuffer || pcmBuffer.length === 0) return false
    return this.appendAudioBase64(Buffer.from(pcmBuffer).toString('base64'))
  }

  /** 以文本消息形式写入会话（不触发生成）。 */
  insertText(role, text) {
    const clean = String(text ?? '').trim()
    if (!clean) return false
    const safeRole = ['user', 'assistant', 'system'].includes(role) ? role : 'user'
    const contentType = safeRole === 'assistant' ? 'text' : 'input_text'
    return this.#send({
      type: 'conversation.item.create',
      item: {
        type: 'message',
        role: safeRole,
        content: [{ type: contentType, text: clean }],
      },
    })
  }

  /** 触发一次模型回复，并记录这次回复的来源标记。 */
  createResponse({ trigger = 'ambient', toolFollowup = false } = {}) {
    if (!this.ready) return false
    this.nextPrompt = { trigger, toolFollowup }
    return this.#send({ type: 'response.create' })
  }

  /** 取消正在生成中的回复（用户发消息或切换模式时调用）。 */
  cancelCurrentResponse() {
    if (!this.ready) return false
    if (!this.current) return true
    return this.#send({ type: 'response.cancel' })
  }

  close(code = 1000, reason = '') {
    this.closed = true
    this.ready = false
    this.#stopKeepalive()
    if (this.ws) {
      try { this.ws.close(code, reason) } catch {}
      this.ws = null
    }
  }

  /**
   * 用当前配置建立一次实时连接并立即关闭，用于设置页「测试连接」。
   */
  static async testConnection(config, { timeoutMs = 10_000 } = {}) {
    const resolved = resolveQwenConfig({ base: config })
    if (!resolved.apiKey) {
      return { ok: false, code: 'QWEN_KEY_MISSING', error: '尚未填写千问 API Key' }
    }
    if (!resolved.workspaceId && !resolved.url) {
      return { ok: false, code: 'QWEN_WORKSPACE_ID_MISSING', error: '尚未填写业务空间 ID' }
    }
    const client = new QwenRealtimeClient({
      apiKey: resolved.apiKey,
      region: resolved.region,
      workspaceId: resolved.workspaceId,
      model: resolved.model,
      url: resolved.url,
      connectTimeoutMs: timeoutMs,
      instructions: '连接测试，不需要回复。',
    })
    try {
      await client.connect()
      return {
        ok: true,
        model: client.model,
        region: client.region,
        sessionId: client.sessionId ?? null,
      }
    } catch (err) {
      return {
        ok: false,
        code: String(err?.code ?? 'QWEN_CONNECT_FAILED'),
        error: String(err?.message ?? err),
      }
    } finally {
      try { client.close() } catch {}
    }
  }
}
