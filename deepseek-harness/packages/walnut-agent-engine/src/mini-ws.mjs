// 极简 WebSocket（RFC 6455）客户端与服务端升级实现，仅依赖 Node 原生模块。
// 用途：1) 引擎连接阿里云千问实时 WebSocket；2) 引擎接受安卓本地音频上行 WebSocket。
import { EventEmitter } from 'node:events'
import http from 'node:http'
import https from 'node:https'
import { createHash, randomBytes } from 'node:crypto'
import { URL } from 'node:url'

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'

function acceptKey(key) {
  return createHash('sha1').update(`${key}${WS_GUID}`).digest('base64')
}

function encodeFrame(opcode, payload) {
  const data = Buffer.isBuffer(payload) ? payload : Buffer.from(String(payload ?? ''), 'utf8')
  const len = data.length
  let header
  if (len < 126) {
    header = Buffer.alloc(2)
    header[1] = 0x80 | len
  } else if (len < 65536) {
    header = Buffer.alloc(4)
    header[1] = 0x80 | 126
    header.writeUInt16BE(len, 2)
  } else {
    header = Buffer.alloc(10)
    header[1] = 0x80 | 127
    header.writeBigUInt64BE(BigInt(len), 2)
  }
  header[0] = 0x80 | opcode
  const mask = randomBytes(4)
  const masked = Buffer.allocUnsafe(len)
  for (let i = 0; i < len; i += 1) masked[i] = data[i] ^ mask[i & 3]
  return Buffer.concat([header, mask, masked])
}

/**
 * 增量解析 WebSocket 帧。接收端不要求掩码（客户端帧带掩码也会正确处理）。
 */
class FrameParser {
  constructor(onFrame) {
    this.buffer = Buffer.alloc(0)
    this.onFrame = onFrame
    this.fragments = []
    this.fragmentOpcode = 0
  }

  push(chunk) {
    this.buffer = this.buffer.length ? Buffer.concat([this.buffer, chunk]) : Buffer.from(chunk)
    while (true) {
      if (this.buffer.length < 2) return
      const b0 = this.buffer[0]
      const b1 = this.buffer[1]
      const fin = (b0 & 0x80) !== 0
      const opcode = b0 & 0x0f
      const masked = (b1 & 0x80) !== 0
      let len = b1 & 0x7f
      let offset = 2
      if (len === 126) {
        if (this.buffer.length < 4) return
        len = this.buffer.readUInt16BE(2)
        offset = 4
      } else if (len === 127) {
        if (this.buffer.length < 10) return
        const big = this.buffer.readBigUInt64BE(2)
        if (big > BigInt(Number.MAX_SAFE_INTEGER)) {
          this.buffer = Buffer.alloc(0)
          return
        }
        len = Number(big)
        offset = 10
      }
      const maskLen = masked ? 4 : 0
      if (this.buffer.length < offset + maskLen + len) return
      let payload = this.buffer.subarray(offset + maskLen, offset + maskLen + len)
      if (masked) {
        const mask = this.buffer.subarray(offset, offset + 4)
        const unmasked = Buffer.allocUnsafe(len)
        for (let i = 0; i < len; i += 1) unmasked[i] = payload[i] ^ mask[i & 3]
        payload = unmasked
      } else {
        payload = Buffer.from(payload)
      }
      this.buffer = this.buffer.subarray(offset + maskLen + len)

      if (opcode === 0x0) {
        if (this.fragmentOpcode === 0) continue
        this.fragments.push(payload)
        if (fin) {
          const full = Buffer.concat(this.fragments)
          const op = this.fragmentOpcode
          this.fragments = []
          this.fragmentOpcode = 0
          this.#emit(op, full)
        }
        continue
      }
      if (opcode === 0x8 || opcode === 0x9 || opcode === 0xa) {
        this.#emit(opcode, payload)
        continue
      }
      if (!fin) {
        this.fragmentOpcode = opcode
        this.fragments = [payload]
        continue
      }
      this.#emit(opcode, payload)
    }
  }

  #emit(opcode, payload) {
    this.onFrame(opcode, payload)
  }
}

export class MiniWebSocket extends EventEmitter {
  constructor(socket) {
    super()
    this.socket = socket
    this.open = true
    this.parser = new FrameParser((opcode, payload) => this.#onFrame(opcode, payload))
    socket.on('data', (chunk) => {
      if (!this.open) return
      try {
        this.parser.push(chunk)
      } catch (err) {
        this.emit('error', err)
        this.close(1002)
      }
    })
    socket.on('close', () => this.#onClose())
    socket.on('end', () => this.#onClose())
    socket.on('error', (err) => {
      if (this.listenerCount('error') > 0) this.emit('error', err)
      this.#onClose()
    })
  }

  #onFrame(opcode, payload) {
    if (opcode === 0x1) {
      this.emit('message', payload.toString('utf8'), { binary: false })
    } else if (opcode === 0x2) {
      this.emit('message', payload, { binary: true })
    } else if (opcode === 0x9) {
      this.#write(0xa, payload)
    } else if (opcode === 0xa) {
      this.emit('pong', payload)
    } else if (opcode === 0x8) {
      let code = 1000
      let reason = ''
      if (payload.length >= 2) {
        code = payload.readUInt16BE(0)
        reason = payload.subarray(2).toString('utf8')
      }
      this.close(code, reason, { echo: true })
      this.emit('close', code, reason)
    }
  }

  #write(opcode, payload) {
    if (!this.open || this.socket.destroyed) return false
    try {
      this.socket.write(encodeFrame(opcode, payload))
      return true
    } catch {
      return false
    }
  }

  send(data, { binary = false } = {}) {
    if (!this.open) return false
    return this.#write(binary ? 0x2 : 0x1, data)
  }

  ping(data = '') {
    return this.#write(0x9, data)
  }

  close(code = 1000, reason = '', { echo = false } = {}) {
    if (!this.open) return
    this.open = false
    if (!echo && !this.socket.destroyed) {
      const body = Buffer.alloc(2 + Buffer.byteLength(reason))
      body.writeUInt16BE(code, 0)
      body.write(reason, 2)
      try {
        this.socket.write(encodeFrame(0x8, body))
      } catch {}
    }
    try { this.socket.end() } catch {}
    if (!echo) setTimeout(() => { try { this.socket.destroy() } catch {} }, 200).unref?.()
  }

  #onClose() {
    if (!this.open) return
    this.open = false
    this.emit('close', 1006, '')
  }
}

function writeHttpError(socket, status, message) {
  try {
    const body = JSON.stringify({ error: message })
    socket.write(
      `HTTP/1.1 ${status} ${status === 401 ? 'Unauthorized' : status === 403 ? 'Forbidden' : status === 404 ? 'Not Found' : 'Bad Request'}\r\n`
      + 'Content-Type: application/json; charset=utf-8\r\n'
      + `Content-Length: ${Buffer.byteLength(body)}\r\n`
      + 'Connection: close\r\n\r\n'
      + body,
    )
  } catch {}
  try { socket.destroy() } catch {}
}

/**
 * 接受一个 HTTP Upgrade 请求，返回已建立的 MiniWebSocket。
 * onUpgrade(req) 可返回 { ok: true } 或 { ok: false, status, error } 进行前置校验。
 */
export function acceptWebSocket(req, socket, head, onUpgrade = null) {
  try {
    const verdict = typeof onUpgrade === 'function' ? onUpgrade(req) : { ok: true }
    if (verdict && verdict.ok === false) {
      writeHttpError(socket, verdict.status ?? 403, verdict.error ?? 'Forbidden')
      return null
    }
    const key = req.headers['sec-websocket-key']
    if (!key || String(req.headers.upgrade ?? '').toLowerCase() !== 'websocket') {
      writeHttpError(socket, 400, 'Bad WebSocket upgrade request')
      return null
    }
    const accept = acceptKey(String(key))
    const extraHeaders = verdict?.headers && typeof verdict.headers === 'object' ? verdict.headers : {}
    const headerLines = [
      'HTTP/1.1 101 Switching Protocols',
      'Upgrade: websocket',
      'Connection: Upgrade',
      `Sec-WebSocket-Accept: ${accept}`,
      ...Object.entries(extraHeaders).map(([k, v]) => `${k}: ${v}`),
    ]
    socket.write(`${headerLines.join('\r\n')}\r\n\r\n`)
    const ws = new MiniWebSocket(socket)
    if (head && head.length > 0) {
      setImmediate(() => {
        if (!ws.open) return
        try { ws.parser.push(head) } catch {}
      })
    }
    return ws
  } catch (err) {
    try { socket.destroy() } catch {}
    return null
  }
}

/**
 * 作为客户端连接远程 WebSocket。
 * @param {string} url ws:// 或 wss:// 地址
 * @param {{ headers?: Record<string,string>, handshakeTimeoutMs?: number }} options
 * @returns {Promise<MiniWebSocket>}
 */
export function connectWebSocket(url, { headers = {}, handshakeTimeoutMs = 15_000 } = {}) {
  return new Promise((resolve, reject) => {
    let parsed
    try {
      parsed = new URL(url)
    } catch (err) {
      reject(new Error(`Invalid WebSocket URL: ${url}`))
      return
    }
    if (parsed.protocol !== 'ws:' && parsed.protocol !== 'wss:') {
      reject(new Error(`Unsupported WebSocket protocol: ${parsed.protocol}`))
      return
    }
    const isSecure = parsed.protocol === 'wss:'
    const key = randomBytes(16).toString('base64')
    const reqOptions = {
      hostname: parsed.hostname,
      port: parsed.port || (isSecure ? 443 : 80),
      path: `${parsed.pathname}${parsed.search}`,
      method: 'GET',
      headers: {
        Connection: 'Upgrade',
        Upgrade: 'websocket',
        'Sec-WebSocket-Key': key,
        'Sec-WebSocket-Version': '13',
        ...headers,
      },
    }
    const lib = isSecure ? https : http
    let settled = false
    const timer = setTimeout(() => {
      if (settled) return
      settled = true
      try { req.destroy() } catch {}
      reject(new Error('WebSocket handshake timeout'))
    }, handshakeTimeoutMs)
    timer.unref?.()

    const req = lib.request(reqOptions)
    req.on('upgrade', (res, socket, head) => {
      if (settled) {
        try { socket.destroy() } catch {}
        return
      }
      settled = true
      clearTimeout(timer)
      const expected = acceptKey(key)
      if (res.headers['sec-websocket-accept'] !== expected) {
        try { socket.destroy() } catch {}
        reject(new Error('WebSocket handshake failed: invalid Sec-WebSocket-Accept'))
        return
      }
      const ws = new MiniWebSocket(socket)
      if (head && head.length > 0) {
        setImmediate(() => {
          if (!ws.open) return
          try { ws.parser.push(head) } catch {}
        })
      }
      resolve(ws)
    })
    req.on('response', (res) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      const chunks = []
      res.on('data', (c) => { if (chunks.length < 20) chunks.push(c) })
      res.on('end', () => {
        const body = Buffer.concat(chunks).toString('utf8').slice(0, 500)
        const err = new Error(`WebSocket handshake rejected: HTTP ${res.statusCode}${body ? ` ${body}` : ''}`)
        err.statusCode = res.statusCode
        reject(err)
      })
    })
    req.on('error', (err) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      reject(err)
    })
    req.end()
  })
}
