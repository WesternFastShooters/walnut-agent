// 豆包 SeedRealtime（Doubao-Seed-Realtime-1.0）WebSocket 客户端。
// 协议：纯 JSON 文本帧，wss://openspeech.bytedance.com/api/v3/realtime，X-Api-Key 鉴权，
// 音频以 base64 PCM16 放进 input_audio_buffer.append，由服务端模型自己判断何时开口。
import { EventEmitter } from 'node:events'
import { connectWebSocket } from './mini-ws.mjs'

export function maskSecret(secret) {
  const s = String(secret ?? '').trim()
  if (!s) return ''
  if (s.length <= 8) return '****'
  return `${s.slice(0, 5)}…${s.slice(-4)}`
}

export const DOUBAO_DEFAULT_MODEL = '1.3.0.0'
export const DOUBAO_DEFAULT_VOICE = 'zh_female_vv_jupiter_bigtts'
export const DOUBAO_DEFAULT_URL = 'wss://openspeech.bytedance.com/api/v3/realtime'
export const DOUBAO_INPUT_SAMPLE_RATE = 16000
export const DOUBAO_OUTPUT_SAMPLE_RATE = 24000
export const DOUBAO_INPUT_PACKET_BYTES = 640 // 20ms @ 16k mono int16

export function resolveDoubaoConfig({ env = process.env, base = {}, patch = {} } = {}) {
  const pick = (...vals) => {
    for (const v of vals) {
      if (v !== undefined && v !== null && String(v).trim() !== '') return String(v).trim()
    }
    return ''
  }
  const apiKey = pick(patch.apiKey, base.apiKey, env.DOUBAO_API_KEY, env.VOLC_DOUBAO_API_KEY)
  const model = pick(patch.model, base.model, env.WALNUT_DOUBAO_MODEL, DOUBAO_DEFAULT_MODEL)
  const voice = pick(patch.voice, base.voice, env.WALNUT_DOUBAO_VOICE, DOUBAO_DEFAULT_VOICE)
  const url = pick(patch.url, base.url, env.WALNUT_DOUBAO_WS_URL, DOUBAO_DEFAULT_URL)
  return { apiKey, model, voice, url }
}

/** 把握手/服务端错误码翻成普通用户能看懂的说明。 */
export function describeDoubaoError(code, fallbackMessage = '') {
  const c = String(code ?? '').trim()
  if (c === '45000030') return '豆包语音账号还没有开通实时语音服务，请在火山引擎控制台「开通管理」里开通后再试'
  if (c === '401' || c === '403' || /Unauthorized|Forbidden/i.test(fallbackMessage)) {
    return '豆包 API Key 无效或没有权限，请检查 Key 和所属项目'
  }
  if (c === '45000003') return '豆包实时会话长时间没有互动已断开'
  if (c === '55000001') return '豆包实时会话已关闭'
  if (c === 'DOUBAO_KEY_MISSING') return '尚未填写豆包 API Key'
  return fallbackMessage || (c ? `豆包实时接口返回错误（${c}）` : '豆包实时接口返回错误')
}

function parseHandshakeError(err) {
  const raw = String(err?.message ?? err ?? '')
  const parseFrom = (text, depth = 0) => {
    if (depth > 3) return null
    const jsonStart = String(text ?? '').indexOf('{')
    if (jsonStart < 0) return null
    try {
      const obj = JSON.parse(String(text).slice(jsonStart))
      const errObj = obj?.error ?? obj
      if (typeof errObj === 'string') return parseFrom(errObj, depth + 1)
      const code = String(errObj?.code ?? '')
      const message = String(errObj?.message ?? '')
      if (code || message) {
        return {
          code: code || 'DOUBAO_CONNECT_FAILED',
          message: describeDoubaoError(code, message),
        }
      }
    } catch {}
    return null
  }
  const parsed = parseFrom(raw)
  if (parsed) return parsed
  const statusMatch = raw.match(/HTTP\s+(\d{3})/)
  const code = statusMatch ? statusMatch[1] : 'DOUBAO_CONNECT_FAILED'
  return { code, message: describeDoubaoError(code, raw) }
}

/**
 * 一条常开的豆包实时会话连接。
 * 与 QwenRealtimeClient 对外保持同一套方法与事件，便于 WalnutSocialAgent 直接复用。
 * 事件：'ready'、'response' ({ trigger, text, toolCalls, responseId })、'response-started'、'error'、'close'。
 */
export class DoubaoRealtimeClient extends EventEmitter {
  constructor({
    apiKey,
    model = DOUBAO_DEFAULT_MODEL,
    voice = DOUBAO_DEFAULT_VOICE,
    url = DOUBAO_DEFAULT_URL,
    instructions = '',
    tools = [],
    connectTimeoutMs = 15_000,
    onToolCall = null,
  } = {}) {
    super()
    this.provider = 'doubao'
    // 豆包由服务端模型自己决定是否开口：客户端只按间隔 commit 音频分段，不发送 response.create。
    this.proactiveResponses = true
    this.requiresAudioCommit = true
    this.apiKey = String(apiKey ?? '').trim()
    this.model = String(model ?? '').trim() || DOUBAO_DEFAULT_MODEL
    this.voice = String(voice ?? '').trim() || DOUBAO_DEFAULT_VOICE
    this.url = String(url ?? '').trim() || DOUBAO_DEFAULT_URL
    this.instructions = String(instructions ?? '')
    this.tools = Array.isArray(tools) ? tools : []
    this.connectTimeoutMs = Math.max(1000, Math.trunc(Number(connectTimeoutMs) || 15_000))
    this.onToolCall = typeof onToolCall === 'function' ? onToolCall : null

    this.ws = null
    this.ready = false
    this.closed = false
    this.closing = false
    this.nextPrompt = null
    this.current = null
    this.pendingPcm = Buffer.alloc(0)
    this.lastError = null
    this.rawEvents = 0
    this.sessionId = null
    this.finishedResponseIds = new Set()
    this.keepaliveTimer = null
    this.closeTimer = null
    this.toolFinalizeTimer = null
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
      const err = new Error(describeDoubaoError('DOUBAO_KEY_MISSING'))
      err.code = 'DOUBAO_KEY_MISSING'
      throw err
    }
    return this.url
  }

  #buildSessionPayload() {
    const session = {
      model: this.model,
      instructions: this.instructions,
      audio: {
        input: { format: { type: 'pcm', rate: DOUBAO_INPUT_SAMPLE_RATE } },
        output: {
          format: { type: 'pcm_s16le', rate: DOUBAO_OUTPUT_SAMPLE_RATE },
          voice: this.voice,
        },
      },
    }
    if (this.tools.length > 0) {
      // 千问使用 { type, function: { name, description, parameters } }；豆包要求把函数字段平铺。
      session.tools = this.tools.map((t) => (t?.function
        ? {
            type: 'function',
            name: t.function.name,
            ...(t.function.description ? { description: t.function.description } : {}),
            ...(t.function.parameters ? { parameters: t.function.parameters } : {}),
          }
        : t))
    }
    return { type: 'session.create', session }
  }

  async connect() {
    if (this.ws) return
    const url = this.endpointUrl
    let ws
    try {
      ws = await connectWebSocket(url, {
        headers: { 'X-Api-Key': this.apiKey },
        handshakeTimeoutMs: this.connectTimeoutMs,
      })
    } catch (err) {
      const parsed = parseHandshakeError(err)
      const error = Object.assign(new Error(parsed.message), { code: parsed.code })
      this.lastError = parsed.message
      throw error
    }
    if (this.closed) {
      ws.close(1000, 'cancelled')
      return
    }
    this.ws = ws
    const readyPromise = new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        cleanup()
        reject(Object.assign(new Error('等待豆包会话确认超时'), { code: 'DOUBAO_READY_TIMEOUT' }))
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
        reject(Object.assign(new Error('豆包连接已关闭'), { code: 'DOUBAO_CONNECTION_CLOSED' }))
      }
      const cleanup = () => {
        clearTimeout(timer)
        this.off('_session_updated', onReady)
        this.off('_fatal', onErr)
        this.off('close', onClose)
      }
      this.once('_session_updated', onReady)
      this.once('_fatal', onErr)
      this.once('close', onClose)
    })

    ws.on('message', (data, info) => {
      if (info?.binary) return
      this.#handleMessage(String(data))
    })
    ws.on('close', (code, reason) => {
      this.ready = false
      this.#stopKeepalive()
      if (this.closeTimer) {
        clearTimeout(this.closeTimer)
        this.closeTimer = null
      }
      this.emit('close', { code, reason })
    })
    ws.on('error', (err) => {
      this.emit('error', err)
    })

    this.#send(this.#buildSessionPayload())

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

  #ensureCurrent() {
    if (this.current) return this.current
    const prompt = this.nextPrompt ?? { trigger: 'ambient_proactive', toolFollowup: false }
    this.nextPrompt = null
    this.current = {
      id: null,
      trigger: prompt.trigger,
      toolFollowup: Boolean(prompt.toolFollowup),
      text: '',
      sawDelta: false,
      calls: [],
      callMeta: new Map(),
    }
    this.emit('response-started', { trigger: this.current.trigger })
    return this.current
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
    if (!type.includes('.delta') && type !== 'response.function_call_arguments.done' && type !== 'response.output_item.added' && type !== 'response.output_item.done') {
      try { this.emit('server-event', { type, event: ev }) } catch {}
    }

    if (type === 'session.created' || type === 'session.updated') {
      this.sessionId = ev.session?.id ?? this.sessionId ?? null
      this.emit('_session_updated', ev)
      return
    }
    if (type === 'session.closed') {
      if (this.closing && this.ws) {
        if (this.closeTimer) {
          clearTimeout(this.closeTimer)
          this.closeTimer = null
        }
        try { this.ws.close(1000, 'closed') } catch {}
      }
      return
    }
    if (type === 'response.created') {
      if (this.current) {
        // 上一条还没收到 response.done 就开始了新回复，先把上一条收尾。
        this.#finalizeResponse({})
      }
      const prompt = this.nextPrompt ?? { trigger: 'ambient_proactive', toolFollowup: false }
      this.nextPrompt = null
      this.current = {
        id: ev.response?.id ?? ev.response_id ?? null,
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
        if (id) {
          this.#ensureCurrent().callMeta.set(id, { name: item.name ?? '', call_id: item.call_id ?? item.id ?? '' })
        }
      }
      return
    }
    if (type === 'response.function_call_arguments.done') {
      const cur = this.#ensureCurrent()
      // 豆包实际把工具调用放在 items 数组里：{ items: [{ name, arguments, call_id }] }；
      // 同时兼容旧格式/测试里的顶层 name、arguments、call_id 字段。
      const items = Array.isArray(ev.items)
        ? ev.items
        : [{ name: ev.name, arguments: ev.arguments, call_id: ev.call_id }]
      for (const item of items) {
        if (!item || typeof item !== 'object') continue
        const callId = String(item.call_id ?? item.id ?? '')
        const meta = cur.callMeta.get(callId) ?? {}
        const rawArgs = item.arguments ?? ''
        cur.calls.push({
          call_id: callId || `call_${cur.calls.length}`,
          name: String(item.name ?? meta.name ?? ''),
          arguments: typeof rawArgs === 'string' ? rawArgs : JSON.stringify(rawArgs),
        })
      }
      if (cur.calls.length > 0 && !cur.text.trim()) this.#scheduleToolFinalize()
      return
    }
    if (type === 'response.output_text.delta' || type === 'response.text.delta') {
      const rid = String(ev.response_id ?? '')
      if (rid && this.finishedResponseIds.has(rid)) return
      const delta = String(ev.delta ?? '')
      const cur = this.#ensureCurrent()
      if (!cur.id && rid) cur.id = rid
      cur.text += delta
      if (delta) cur.sawDelta = true
      return
    }
    if (type === 'response.output_text.done' || type === 'response.text.done') {
      const rid = String(ev.response_id ?? '')
      if (rid && this.finishedResponseIds.has(rid)) return
      const text = String(ev.text ?? '')
      const cur = this.#ensureCurrent()
      if (!cur.id && rid) cur.id = rid
      // done 事件带的是完整文本，优先采用，避免增量事件只是前半句时截断。
      if (text) cur.text = text
      // 文字生成结束就交付；不等 response.done（还要等语音合成结束，可能晚好几秒）。
      if (cur.text.trim()) this.#finalizeResponse({})
      return
    }
    if (type === 'response.canceled' || type === 'response.cancelled') {
      // 豆包会在新音频进来时取消正在进行的回复；已生成的文字仍要交付，不能丢。
      if (this.current) this.#finalizeResponse({})
      return
    }
    if (type === 'response.done') {
      const resp = ev.response ?? ev
      const rid = String(resp.id ?? resp.response_id ?? ev.response_id ?? '')
      if (this.current && rid && this.current.id && rid !== String(this.current.id)) return
      this.#finalizeResponse(resp)
      return
    }
    if (type === 'error' || type === 'session.error' || type === 'session.failed') {
      const errObj = ev.error ?? ev
      const code = String(errObj?.code ?? 'DOUBAO_ERROR')
      const message = describeDoubaoError(code, String(errObj?.message ?? errObj?.code ?? '豆包实时接口返回错误'))
      const err = Object.assign(new Error(message), { code })
      this.lastError = message
      if (!this.ready) this.emit('_fatal', err)
      this.emit('error', err)
    }
  }

  // 豆包的参数完成事件已经带齐工具名和参数；不依赖可能迟迟不来的 response.done，
  // 短暂合并同一批事件后立即交付工具调用，避免用户请求完没人动作。
  #scheduleToolFinalize() {
    if (this.toolFinalizeTimer) return
    this.toolFinalizeTimer = setTimeout(() => {
      this.toolFinalizeTimer = null
      if (this.current && this.current.calls.length > 0 && !this.current.text.trim()) {
        this.#finalizeResponse({})
      }
    }, 40)
    this.toolFinalizeTimer.unref?.()
  }

  #finalizeResponse(responseObj) {
    if (this.toolFinalizeTimer) {
      clearTimeout(this.toolFinalizeTimer)
      this.toolFinalizeTimer = null
    }
    const cur = this.current
    this.current = null
    if (!cur) return
    const finalId = cur.id ?? responseObj?.id ?? null
    if (finalId) {
      this.finishedResponseIds.add(String(finalId))
      if (this.finishedResponseIds.size > 32) {
        const first = this.finishedResponseIds.values().next().value
        this.finishedResponseIds.delete(first)
      }
    }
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
        items: [{
          type: 'message',
          role: 'tool',
          call_id: call.call_id,
          content: [{ type: 'input_text', text: output }],
        }],
      })
    }
    if (wantsFollowup) {
      this.createResponse({ trigger: result.trigger, toolFollowup: true })
    }
  }

  /** 追加二进制 PCM16 帧；按协议切成 20ms（640 字节）一包再发送。 */
  appendAudioBuffer(pcmBuffer) {
    if (!pcmBuffer || pcmBuffer.length === 0) return false
    if (!this.ready) return false
    const chunk = Buffer.from(pcmBuffer)
    this.pendingPcm = this.pendingPcm.length > 0 ? Buffer.concat([this.pendingPcm, chunk]) : chunk
    let offset = 0
    while (this.pendingPcm.length - offset >= DOUBAO_INPUT_PACKET_BYTES) {
      const packet = this.pendingPcm.subarray(offset, offset + DOUBAO_INPUT_PACKET_BYTES)
      offset += DOUBAO_INPUT_PACKET_BYTES
      if (!this.appendAudioBase64(packet.toString('base64'))) {
        this.pendingPcm = this.pendingPcm.subarray(offset)
        return false
      }
    }
    this.pendingPcm = offset >= this.pendingPcm.length ? Buffer.alloc(0) : this.pendingPcm.subarray(offset)
    return true
  }

  appendAudioBase64(base64Audio) {
    if (!this.ready) return false
    return this.#send({
      type: 'input_audio_buffer.append',
      audio: base64Audio,
    })
  }

  /** 手动结束当前音频片段，触发服务端判停；平时由服务端自动连续判断。 */
  commitAudio() {
    if (!this.ready) return false
    if (this.pendingPcm.length > 0) {
      const rest = this.pendingPcm
      this.pendingPcm = Buffer.alloc(0)
      this.appendAudioBase64(rest.toString('base64'))
    }
    return this.#send({ type: 'input_audio_buffer.commit' })
  }

  /** 以文本消息形式写入会话。豆包协议使用 items 数组。 */
  insertText(role, text) {
    const clean = String(text ?? '').trim()
    if (!clean) return false
    const safeRole = ['user', 'assistant', 'system'].includes(role) ? role : 'user'
    const contentType = safeRole === 'assistant' ? 'output_text' : 'input_text'
    return this.#send({
      type: 'conversation.item.create',
      items: [{
        type: 'message',
        role: safeRole,
        content: [{ type: contentType, text: clean }],
      }],
    })
  }

  /**
   * 写入一轮成对的 user/assistant 历史上下文（用于把其他通道的问答同步给实时语音）。
   * 豆包协议要求历史上下文按 user / assistant 成对提交。
   */
  insertHistoryPair(userText, assistantText) {
    const user = String(userText ?? '').trim()
    const assistant = String(assistantText ?? '').trim()
    if (!user || !assistant) return false
    return this.#send({
      type: 'conversation.item.create',
      items: [
        { type: 'message', role: 'user', content: [{ type: 'input_text', text: user }] },
        { type: 'message', role: 'assistant', content: [{ type: 'output_text', text: assistant }] },
      ],
    })
  }

  /**
   * 记录接下来这次回复的来源标记。
   * 豆包协议没有 response.create；服务端自己决定何时回复，文本消息写入后由服务端接管。
   */
  createResponse({ trigger = 'ambient', toolFollowup = false } = {}) {
    if (!this.ready) return false
    this.nextPrompt = { trigger, toolFollowup }
    return true
  }

  cancelCurrentResponse() {
    if (!this.ready) return false
    if (!this.current) return true
    return this.#send({ type: 'response.cancel' })
  }

  close(code = 1000, reason = '') {
    this.closed = true
    this.ready = false
    if (this.toolFinalizeTimer) {
      clearTimeout(this.toolFinalizeTimer)
      this.toolFinalizeTimer = null
    }
    this.#stopKeepalive()
    if (!this.ws) return
    const ws = this.ws
    this.ws = null
    if (this.closing) return
    this.closing = true
    try { ws.send(JSON.stringify({ type: 'session.close' }), { binary: false }) } catch {}
    this.closeTimer = setTimeout(() => {
      this.closeTimer = null
      try { ws.close(code, reason) } catch {}
    }, 500)
    this.closeTimer.unref?.()
  }

  static async testConnection(config, { timeoutMs = 10_000 } = {}) {
    const resolved = resolveDoubaoConfig({ base: config })
    if (!resolved.apiKey) {
      return { ok: false, code: 'DOUBAO_KEY_MISSING', error: describeDoubaoError('DOUBAO_KEY_MISSING') }
    }
    const client = new DoubaoRealtimeClient({
      apiKey: resolved.apiKey,
      model: resolved.model,
      voice: resolved.voice,
      url: resolved.url,
      connectTimeoutMs: timeoutMs,
      instructions: '连接测试，不需要回复。',
    })
    try {
      await client.connect()
      return {
        ok: true,
        model: client.model,
        sessionId: client.sessionId ?? null,
        apiKeyMasked: maskSecret(resolved.apiKey),
      }
    } catch (err) {
      return {
        ok: false,
        code: String(err?.code ?? 'DOUBAO_CONNECT_FAILED'),
        error: String(err?.message ?? err),
      }
    } finally {
      try { client.close() } catch {}
    }
  }
}
