/**
 * Android 本地 Phone Bridge HTTP 客户端：
 * 默认读取环境变量 `WALNUT_PHONE_BRIDGE_URL` 与 `WALNUT_PHONE_BRIDGE_TOKEN`，
 * 也支持通过构造参数注入（便于单测与自定义桥接实例）。
 */
export class PhoneBridgeClient {
  constructor(options = {}) {
    const rawUrl = options.url !== undefined ? options.url : process.env.WALNUT_PHONE_BRIDGE_URL
    const rawToken = options.token !== undefined ? options.token : process.env.WALNUT_PHONE_BRIDGE_TOKEN
    this.baseUrl = rawUrl ? String(rawUrl).trim().replace(/\/+$/, '') : ''
    this.token = rawToken ? String(rawToken).trim() : ''
    this.fetchImpl = options.fetchImpl ?? globalThis.fetch
    this.defaultTimeoutMs = Math.max(1000, Number(options.timeoutMs ?? 60_000))
  }

  isConfigured() {
    return Boolean(this.baseUrl)
  }

  #headers(extra = {}) {
    const headers = { ...extra }
    if (this.token) {
      headers.Authorization = `Bearer ${this.token}`
    }
    return headers
  }

  #combineSignal(userSignal, timeoutMs) {
    const signals = []
    if (userSignal) signals.push(userSignal)
    if (timeoutMs && Number.isFinite(timeoutMs) && timeoutMs > 0 && typeof AbortSignal?.timeout === 'function') {
      signals.push(AbortSignal.timeout(timeoutMs))
    }
    if (signals.length === 0) return undefined
    if (signals.length === 1) return signals[0]
    if (typeof AbortSignal?.any === 'function') {
      return AbortSignal.any(signals)
    }
    return userSignal
  }

  async #requestJson(method, path, { body, signal, timeoutMs, headers: extraHeaders } = {}) {
    if (!this.isConfigured()) {
      throw new Error('Android Phone Bridge 未配置（缺少 WALNUT_PHONE_BRIDGE_URL）')
    }
    const url = `${this.baseUrl}${path}`
    const init = {
      method,
      headers: this.#headers({
        ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
        ...(extraHeaders ?? {}),
      }),
      signal: this.#combineSignal(signal, timeoutMs),
    }
    if (body !== undefined) {
      init.body = JSON.stringify(body)
    }

    const res = await this.fetchImpl(url, init)
    const rawText = await res.text()
    let parsed = null
    if (rawText) {
      try {
        parsed = JSON.parse(rawText)
      } catch {
        parsed = { ok: res.ok, text: rawText }
      }
    }
    if (!res.ok) {
      const msg = parsed?.error || parsed?.message || `Phone Bridge HTTP ${res.status}`
      const err = new Error(msg)
      err.status = res.status
      err.payload = parsed
      throw err
    }
    return parsed ?? { ok: true }
  }

  async health({ signal } = {}) {
    return this.#requestJson('GET', '/health', { signal, timeoutMs: 5000 })
  }

  async getBackgroundStatus({ signal } = {}) {
    return this.#requestJson('GET', '/background/status', { signal, timeoutMs: 5000 })
  }

  async callTool({ taskId = null, tool, args = {}, traceId = '', callId = '', signal, timeoutMs } = {}) {
    const headers = {}
    if (traceId) headers['X-Trace-Id'] = String(traceId)
    if (callId) headers['X-Call-Id'] = String(callId)
    return this.#requestJson('POST', '/tool', {
      headers,
      body: {
        taskId: taskId ?? undefined,
        traceId: traceId || undefined,
        callId: callId || undefined,
        tool,
        args,
      },
      signal,
      timeoutMs: timeoutMs ?? Math.max(this.defaultTimeoutMs, 180_000),
    })
  }

  async getState(taskId = null, { signal } = {}) {
    const qs = taskId ? `?taskId=${encodeURIComponent(taskId)}` : ''
    return this.#requestJson('GET', `/state${qs}`, { signal, timeoutMs: 5000 })
  }

  /**
   * 设备状态（夜间自进化调度用）：充电、亮屏、最后一次交互、联网。
   * 未配置或请求失败时返回 null，调度器会以 `no-device-state` 跳过本轮。
   */
  async getDeviceState({ signal } = {}) {
    if (!this.isConfigured()) return null
    try {
      const payload = await this.#requestJson('GET', '/device-state', { signal, timeoutMs: 5000 })
      if (!payload || payload.ok === false) return null
      return {
        charging: payload.charging === true,
        screenOn: payload.screenOn === true,
        locked: payload.locked === true,
        network: payload.network !== false,
        lastInteractionAt: Number(payload.lastInteractionAt) > 0 ? Number(payload.lastInteractionAt) : null,
        batteryPercent: Number(payload.batteryPercent ?? -1),
        degraded: payload.degraded === true,
      }
    } catch {
      return null
    }
  }

  async getFrame(taskId = null, { signal } = {}) {
    if (!this.isConfigured()) return null
    const qs = taskId ? `?taskId=${encodeURIComponent(taskId)}` : ''
    const res = await this.fetchImpl(`${this.baseUrl}/frame${qs}`, {
      method: 'GET',
      headers: this.#headers(),
      signal: this.#combineSignal(signal, 10_000),
    })
    if (res.status === 404 || res.status === 204) {
      return null
    }
    if (!res.ok) {
      const txt = await res.text().catch(() => '')
      throw new Error(txt || `Phone Bridge frame HTTP ${res.status}`)
    }
    const arrayBuf = await res.arrayBuffer()
    const buffer = Buffer.from(arrayBuf)
    if (buffer.length === 0) return null
    const contentType = res.headers.get('content-type') || 'image/jpeg'
    const frameSeqHeader = res.headers.get('x-frame-seq')
    const frameSeq = frameSeqHeader ? Number(frameSeqHeader) || 0 : 0
    return { buffer, contentType, frameSeq }
  }

  async confirm({ taskId, promptId, allow, waiveApp = false, signal } = {}) {
    return this.#requestJson('POST', '/confirm', {
      body: {
        taskId,
        promptId,
        allow: Boolean(allow),
        waiveApp: Boolean(waiveApp),
      },
      signal,
      timeoutMs: 10_000,
    })
  }

  async resume({ taskId, note = '', signal } = {}) {
    return this.#requestJson('POST', '/resume', {
      body: {
        taskId,
        note: String(note ?? ''),
      },
      signal,
      timeoutMs: 10_000,
    })
  }

  async stop({ taskId = null, reason = 'user_stop', signal } = {}) {
    return this.#requestJson('POST', '/stop', {
      body: {
        taskId: taskId ?? undefined,
        reason: String(reason ?? 'user_stop'),
      },
      signal,
      timeoutMs: 10_000,
    })
  }

  async vaultEncrypt(plaintext, { signal } = {}) {
    const payload = await this.#requestJson('POST', '/vault/encrypt', {
      body: { plaintext: String(plaintext ?? '') },
      signal,
      timeoutMs: 10_000,
    })
    if (!payload || payload.ok === false || !payload.ciphertext || !payload.iv || !payload.tag) {
      throw new Error(payload?.error || 'Phone Bridge vaultEncrypt returned invalid bundle')
    }
    return {
      version: Number(payload.version ?? 1),
      iv: String(payload.iv),
      ciphertext: String(payload.ciphertext),
      tag: String(payload.tag),
    }
  }

  async vaultDecrypt(bundle, { signal } = {}) {
    const payload = await this.#requestJson('POST', '/vault/decrypt', {
      body: {
        version: Number(bundle?.version ?? 1),
        iv: String(bundle?.iv ?? ''),
        ciphertext: String(bundle?.ciphertext ?? ''),
        tag: String(bundle?.tag ?? ''),
      },
      signal,
      timeoutMs: 10_000,
    })
    if (!payload || payload.ok === false || typeof payload.plaintext !== 'string') {
      throw new Error(payload?.error || 'Phone Bridge vaultDecrypt failed')
    }
    return payload.plaintext
  }
}
