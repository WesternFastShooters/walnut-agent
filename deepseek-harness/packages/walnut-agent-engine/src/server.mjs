import http from 'node:http'
import { timingSafeEqual } from 'node:crypto'
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs'
import { extname, join, resolve, sep } from 'node:path'
import { createWalnutRuntime, EVERYTHING_CHANNEL_ID } from './index.mjs'
import { inspectImageHeader, sanitizeFileLeafName } from './plugins/local-attachments.mjs'

/**
 * 轻量读取 .env 文件（不覆盖已有 process.env）。
 */
export function loadDotEnv(envPaths = []) {
  for (const p of envPaths) {
    if (!p || !existsSync(p)) continue
    const raw = readFileSync(p, 'utf8')
    for (const line of raw.split(/\r?\n/)) {
      const trimmed = line.trim()
      if (!trimmed || trimmed.startsWith('#')) continue
      const eq = trimmed.indexOf('=')
      if (eq <= 0) continue
      const key = trimmed.slice(0, eq).trim()
      let val = trimmed.slice(eq + 1).trim()
      if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
        val = val.slice(1, -1)
      }
      if (key && process.env[key] === undefined) {
        process.env[key] = val
      }
    }
  }
}

async function readJsonBody(req, maxBytes = 32 * 1024 * 1024) {
  const chunks = []
  let totalBytes = 0
  for await (const chunk of req) {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk)
    totalBytes += buf.length
    if (totalBytes > maxBytes) {
      const err = new Error(`Request body too large (limit ${maxBytes} bytes)`)
      err.statusCode = 413
      throw err
    }
    chunks.push(buf)
  }
  const raw = Buffer.concat(chunks).toString('utf8').trim()
  if (!raw) return {}
  return JSON.parse(raw)
}

function sendJson(res, status, data) {
  const body = JSON.stringify(data)
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
  })
  res.end(body)
}

function verifyBearerToken(req, expectedToken) {
  if (!expectedToken) return false
  const auth = req.headers.authorization
  if (typeof auth !== 'string' || !auth.startsWith('Bearer ')) return false
  const provided = auth.slice('Bearer '.length)
  const providedBuf = Buffer.from(provided, 'utf8')
  const expectedBuf = Buffer.from(expectedToken, 'utf8')
  if (providedBuf.length !== expectedBuf.length) return false
  return timingSafeEqual(providedBuf, expectedBuf)
}

const ATTACHMENT_SHA256_RE = /^sha256:([a-f0-9]{64})$/

const EXTENSION_MIME_TYPES = Object.freeze({
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.gif': 'image/gif',
  '.pdf': 'application/pdf',
  '.txt': 'text/plain; charset=utf-8',
  '.md': 'text/markdown; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.csv': 'text/csv; charset=utf-8',
  '.xml': 'application/xml; charset=utf-8',
  '.html': 'text/html; charset=utf-8',
  '.mp3': 'audio/mpeg',
  '.wav': 'audio/wav',
  '.m4a': 'audio/mp4',
  '.mp4': 'video/mp4',
})

function isPathInsideRoot(rootDir, targetPath) {
  const resolvedRoot = resolve(rootDir)
  const resolvedTarget = resolve(targetPath)
  const prefix = resolvedRoot.endsWith(sep) ? resolvedRoot : `${resolvedRoot}${sep}`
  return resolvedTarget.startsWith(prefix)
}

function readLocalAttachment(attachmentsRoot, attachmentId, preferredName = null) {
  const match = ATTACHMENT_SHA256_RE.exec(String(attachmentId ?? ''))
  if (!match) return { error: 'invalid' }
  const sha256 = match[1]
  const shard = sha256.slice(0, 2)

  // 1. Check content-addressed images directory
  const imagePath = resolve(attachmentsRoot, 'images', shard, sha256)
  if (isPathInsideRoot(attachmentsRoot, imagePath) && existsSync(imagePath)) {
    const st = statSync(imagePath)
    if (st.isFile()) {
      const data = readFileSync(imagePath)
      const header = inspectImageHeader(data)
      return {
        data,
        contentType: header?.mediaType || 'application/octet-stream',
        fileName: null,
      }
    }
  }

  // 2. Check content-addressed files directory
  const fileDir = resolve(attachmentsRoot, 'files', shard, sha256)
  if (isPathInsideRoot(attachmentsRoot, fileDir) && existsSync(fileDir)) {
    const dirStat = statSync(fileDir)
    if (dirStat.isDirectory()) {
      let chosenName = null
      if (preferredName) {
        const safeName = sanitizeFileLeafName(preferredName)
        const candidate = resolve(fileDir, safeName)
        if (isPathInsideRoot(fileDir, candidate) && existsSync(candidate) && statSync(candidate).isFile()) {
          chosenName = safeName
        }
      }
      if (!chosenName) {
        const entries = readdirSync(fileDir)
        for (const entry of entries) {
          const candidate = resolve(fileDir, entry)
          if (isPathInsideRoot(fileDir, candidate) && statSync(candidate).isFile()) {
            chosenName = entry
            break
          }
        }
      }
      if (chosenName) {
        const filePath = resolve(fileDir, chosenName)
        if (isPathInsideRoot(attachmentsRoot, filePath)) {
          const data = readFileSync(filePath)
          const ext = extname(chosenName).toLowerCase()
          const header = inspectImageHeader(data)
          const contentType = EXTENSION_MIME_TYPES[ext] || header?.mediaType || 'application/octet-stream'
          return {
            data,
            contentType,
            fileName: chosenName,
          }
        }
      }
    }
  }

  return null
}

/**
 * 启动核桃 Agent（Walnut Agent）本地 HTTP + SSE 后台服务，供安卓 / iOS 原生壳通过 127.0.0.1 直连。
 */
export async function startWalnutServer(options = {}) {
  const host = options.host ?? process.env.WALNUT_HOST ?? '127.0.0.1'
  const port = Number(options.port ?? process.env.WALNUT_PORT ?? 8787)
  const apiToken = String(options.apiToken ?? process.env.WALNUT_API_TOKEN ?? '').trim()
  const allowUnauthenticated = options.allowUnauthenticated === true && process.platform !== 'android'
  if (!apiToken && !allowUnauthenticated) {
    throw new Error('WALNUT_API_TOKEN (or options.apiToken) is required to start Walnut server')
  }
  const hasApiKey = () => Boolean(process.env.DEEPSEEK_API_KEY?.trim())

  const agentOptions = options.agentOptions ?? {
    provider: 'deepseek-official',
    model: process.env.WALNUT_MODEL ?? 'deepseek-chat',
  }
  const workerAgentOptions = options.workerAgentOptions ?? {
    provider: agentOptions.provider,
    model: process.env.WALNUT_WORKER_MODEL?.trim() || agentOptions.model,
  }
  const usesCustomAdapter = Boolean(options.llmAdapter) || agentOptions.provider !== 'deepseek-official'
  const isCredentialReady = () => (usesCustomAdapter ? true : hasApiKey())
  const apiKeyEnvName = options.apiKeyEnv ?? 'DEEPSEEK_API_KEY'
  const buildMissingCredentialPayload = () => ({
    ok: false,
    code: 'MISSING_CREDENTIAL',
    provider: agentOptions.provider,
    apiKeyEnv: apiKeyEnvName,
    error: '尚未配置 DeepSeek API Key，请前往「设置 → 模型与引擎」填写官方 API Key 后重试。',
  })
  const getRuntimeInfo = (extra = {}) => {
    const configured = isCredentialReady()
    const mode = !configured
      ? 'unconfigured'
      : (agentOptions.provider === 'deepseek-official' ? 'deepseek' : agentOptions.provider)
    const availableModels = !configured
      ? []
      : [...new Set([agentOptions.model, workerAgentOptions.model])]
    const missingCredential = configured
      ? null
      : {
          code: 'MISSING_CREDENTIAL',
          provider: agentOptions.provider,
          apiKeyEnv: apiKeyEnvName,
          message: '尚未配置 DeepSeek API Key，请前往「设置 → 模型与引擎」填写官方 API Key。',
        }
    return {
      mode,
      configured,
      provider: agentOptions.provider,
      model: configured ? agentOptions.model : null,
      workerModel: configured ? workerAgentOptions.model : null,
      availableModels,
      missingCredential,
      ...extra,
    }
  }
  const requireConfiguredCredential = (res) => {
    if (isCredentialReady()) return true
    sendJson(res, 412, buildMissingCredentialPayload())
    return false
  }
  const initialConfigured = isCredentialReady()

  const ctx = await createWalnutRuntime({
    ...(options.dataDir !== undefined ? { dataDir: options.dataDir } : (process.env.WALNUT_DATA_DIR ? { dataDir: process.env.WALNUT_DATA_DIR } : {})),
    ...(options.usage !== undefined ? { usage: options.usage } : {}),
    dbPath: options.dbPath ?? process.env.WALNUT_DB_PATH ?? './.walnut-agent/walnut.db',
    sessionsDir: options.sessionsDir ?? process.env.WALNUT_SESSIONS_DIR ?? './.walnut-agent/sessions',
    ...(options.skillDirs !== undefined ? { skillDirs: options.skillDirs } : {}),
    ...(options.includeDefaultSkillRoots !== undefined ? { includeDefaultSkillRoots: options.includeDefaultSkillRoots } : {}),
    ...(options.watchSkills !== undefined ? { watchSkills: options.watchSkills } : {}),
    ...(options.mcpServers !== undefined ? { mcpServers: options.mcpServers } : {}),
    ...(options.mcpConfigPath !== undefined ? { mcpConfigPath: options.mcpConfigPath } : {}),
    ...(options.approvalPolicy !== undefined ? { approvalPolicy: options.approvalPolicy } : {}),
    ...(options.approvalTimeoutMs !== undefined ? { approvalTimeoutMs: options.approvalTimeoutMs } : {}),
    ...(options.connectors !== undefined ? { connectors: options.connectors } : {}),
    ...(options.events !== undefined ? { events: options.events } : {}),
    ...(options.rsi !== undefined ? { rsi: options.rsi } : (!initialConfigured ? { rsi: { enabled: false } } : {})),
    enableDeepseekProvider: options.enableDeepseekProvider ?? (agentOptions.provider === 'deepseek-official'),
    agentOptions,
    workerAgentOptions,
    subagentAgentOptions: options.subagentAgentOptions,
    subagentTimeoutMs: options.subagentTimeoutMs,
    decorateWorker: options.decorateWorker,
    decorateSubagent: options.decorateSubagent,
    enableSubagentPhoneTools: options.enableSubagentPhoneTools,
    phone: options.phone,
    phoneBridge: options.phoneBridge,
    phoneBridgeUrl: options.phoneBridgeUrl,
    phoneBridgeToken: options.phoneBridgeToken,
    phoneStatePollIntervalMs: options.phoneStatePollIntervalMs,
    autoOrganizeSummaries: options.autoOrganizeSummaries ?? initialConfigured,
    ...(options.social !== undefined ? { social: options.social } : {}),
  })

  if (options.llmAdapter) {
    ctx.llm.registerAdapter([agentOptions.provider], options.llmAdapter)
  }

  const { store, channels, workers, schedules, phone, approvals, connectors, webServer, events, skills, mcp, usage, traces } = ctx.walnut
  const social = ctx.walnut.social
  const buildAmbientStatus = () => {
    const ecStatus = ctx.walnut.ambient.getStatus()
    const socialStatus = social.getStatus()
    return {
      ...ecStatus,
      ...socialStatus,
      mode: social.getEffectiveMode(),
      bucketCount: ecStatus.bucketCount,
      stats: ecStatus.stats,
      lastCue: socialStatus.lastCue ?? ecStatus.lastCue ?? null,
    }
  }
  social.setAudioAuthorizer((request, url) => {
    if (allowUnauthenticated) return true
    if (verifyBearerToken(request, apiToken)) return true
    const token = url?.searchParams?.get('token')
    return Boolean(token && apiToken && token === apiToken)
  })

  // 启动时仅在凭据就绪时自动恢复因重启中断的后台 Worker 任务
  if (initialConfigured) {
    workers.recoverInterruptedTasks()
  }

  // SSE & MJPEG 订阅管理
  const sseClients = new Set()
  const upgradeSockets = new Set()
  const sseCleanups = new Set()
  const mjpegCleanups = new Set()
  const broadcast = (eventName, payload) => {
    const frame = `event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`
    for (const res of sseClients) {
      try {
        res.write(frame)
      } catch {
        sseClients.delete(res)
      }
    }
  }

  ctx.on('walnut/message-created', ({ message }) => broadcast('message.created', { message }))
  ctx.on('walnut/channel-turn', (payload) => {
    const traceId = payload?.traceId || traces?.getActiveTraceId({ channelId: payload?.channelId }) || ''
    broadcast('channel.turn', traceId ? { ...payload, traceId } : payload)
  })
  ctx.on('walnut/task-updated', (payload) => {
    const traceId = traces?.getActiveTraceId({ taskId: payload?.task?.id, channelId: payload?.task?.channelId }) || ''
    broadcast('task.updated', traceId ? { ...payload, traceId } : payload)
  })
  ctx.on('walnut/task-handback', (payload) => broadcast('task.handback', payload))
  ctx.on('walnut/summary-updated', (payload) => broadcast('summary.updated', payload))
  ctx.on('schedule/changed', () => {
    void schedules.catalog().then((items) => {
      broadcast('schedule.updated', { schedules: items })
    }).catch(() => {})
  })
  ctx.on('walnut/phone-state', (payload) => broadcast('phone.state', payload))
  ctx.on('walnut/events-batch', (batch) => broadcast('event.batch', { batch }))
  ctx.on('walnut/ambient-cue', (cue) => broadcast('ambient.cue', { cue }))
  ctx.on('walnut/ambient-status', (status) => broadcast('ambient.status', { status }))
  ctx.on('walnut/social-status', (status) => broadcast('social.status', {
    sessionId: status?.socialSessionId ?? null,
    qwen: status?.qwenConnection ?? 'disconnected',
    mode: status?.mode ?? 'passive',
    degradedReason: status?.degradedReason ?? '',
    status,
  }))
  ctx.on('walnut/usage-updated', (payload) => broadcast('usage.updated', payload))
  ctx.on('walnut/rsi-dream-finished', (payload) => broadcast('rsi.dream.finished', payload ?? {}))
  ctx.on('walnut/rsi-rollback', (payload) => broadcast('rsi.rollback', payload ?? {}))
  ctx.on('walnut/approval-updated', (payload) => {
    if (payload?.action === 'requested') {
      broadcast('approval.requested', { approval: payload.approval })
    } else if (payload?.action === 'resolved') {
      broadcast('approval.resolved', { approval: payload.approval })
    }
  })
  ctx.on('walnut/connect-updated', (payload) => {
    if (payload?.action === 'requested') {
      broadcast('connect.requested', { card: payload.card })
    } else if (payload?.action === 'resolved') {
      broadcast('connect.resolved', { card: payload.card })
    }
  })

  const server = http.createServer(async (req, res) => {
    try {
      const incomingUrl = new URL(req.url ?? '/', `http://${req.headers.host || `${host}:${port}`}`)
      const incomingPath = incomingUrl.pathname

      // OAuth 浏览器回调（早于 Origin 403 与 /api/* Bearer 鉴权，由 DSH mcp-client / WalnutWebServerAdapter 接管）
      if (
        req.method === 'GET'
        && webServer
        && (incomingPath.startsWith('/mcp/oauth/callback/') || incomingPath.startsWith('/oauth/'))
      ) {
        const handled = await webServer.handleHttpRequest(req, res)
        if (handled) return
      }

      // 拦截浏览器跨域请求（对齐 DSH-Go：带 Origin 一律拒绝）
      if (req.headers.origin !== undefined) {
        return sendJson(res, 403, { error: 'Browser requests are not allowed' })
      }

      const url = incomingUrl
      const path = incomingPath

      // Bearer Token 鉴权（强制保护所有 /api/* 路由，仅非 Android 测试显式传 allowUnauthenticated 时放行）
      if (!allowUnauthenticated && (path.startsWith('/api/') || path === '/api')) {
        if (!verifyBearerToken(req, apiToken)) {
          return sendJson(res, 401, { error: 'Unauthorized' })
        }
      }

      // Health
      if (req.method === 'GET' && path === '/api/health') {
        return sendJson(res, 200, { ok: true, ...getRuntimeInfo() })
      }

      // Runtime: lightweight engine status for first-screen startup.
      if (req.method === 'GET' && path === '/api/runtime') {
        return sendJson(res, 200, getRuntimeInfo())
      }

      // Settings detail: slow/optional engine info, never on the startup path.
      if (req.method === 'GET' && path === '/api/settings/engine-info') {
        const skillsCount = await skills.count().catch(() => 0)
        return sendJson(res, 200, {
          skillsCount,
          mcpServers: mcp.servers(),
        })
      }

      // SSE Events
      if (req.method === 'GET' && path === '/api/events') {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream; charset=utf-8',
          'Cache-Control': 'no-cache, no-transform',
          Connection: 'keep-alive',
        })
        const rt = getRuntimeInfo()
        res.write(`event: connected\ndata: ${JSON.stringify({ ok: true, mode: rt.mode, configured: rt.configured })}\n\n`)
        sseClients.add(res)
        try {
          res.write(`event: ambient.status\ndata: ${JSON.stringify({ status: buildAmbientStatus() })}\n\n`)
        } catch {}
        let cleaned = false
        const cleanup = () => {
          if (cleaned) return
          cleaned = true
          clearInterval(heartbeat)
          sseClients.delete(res)
          sseCleanups.delete(cleanup)
          try { res.end() } catch {}
        }
        const heartbeat = setInterval(() => {
          if (cleaned || res.destroyed || res.writableEnded) {
            cleanup()
            return
          }
          try {
            res.write(': ping\n\n')
          } catch {
            cleanup()
          }
        }, 25_000)
        heartbeat.unref?.()
        sseCleanups.add(cleanup)
        req.on('close', cleanup)
        req.on('error', cleanup)
        res.on('close', cleanup)
        res.on('error', cleanup)
        return
      }

      // Event Ingestion (sms / notification / ambient_speech)
      if (req.method === 'POST' && path === '/api/events/ingest') {
        const body = await readJsonBody(req)
        const result = events.ingest(body)
        if (!result.accepted && (result.reason === 'unsupported_event_kind' || result.reason === 'empty_payload')) {
          return sendJson(res, 400, { ok: false, ...result })
        }
        return sendJson(res, 202, { ok: true, ...result })
      }
      if (req.method === 'GET' && path === '/api/events/recent') {
        const limit = Number(url.searchParams.get('limit') ?? 50)
        return sendJson(res, 200, { events: events.listRecent(limit) })
      }

      // Ambient Listening Status & Hot Config
      if (req.method === 'GET' && path === '/api/ambient/status') {
        return sendJson(res, 200, {
          status: buildAmbientStatus(),
          coldLogCount: store.listAmbientEvents({ limit: 50 }).length,
        })
      }
      if (req.method === 'POST' && path === '/api/ambient/mode') {
        const body = await readJsonBody(req)
        const result = await social.setMode(body?.mode, {
          localModelReady: body?.localModelReady,
          consentGranted: body?.consentGranted,
        })
        if (!result.ok) {
          const status = result.code === 'INVALID_MODE' ? 400 : 409
          return sendJson(res, status, {
            ok: false,
            code: result.code,
            error: result.error,
            status: buildAmbientStatus(),
          })
        }
        return sendJson(res, 200, { ok: true, status: buildAmbientStatus() })
      }
      if (req.method === 'POST' && path === '/api/ambient/config') {
        const body = await readJsonBody(req)
        const { mode: rawMode, ...rest } = body ?? {}
        if (Object.keys(rest).length > 0) {
          try { social.updateConfig(rest) } catch {}
        }
        if (rawMode !== undefined && String(rawMode).trim().toLowerCase() === 'off') {
          const result = await social.setMode('off')
          return sendJson(res, 200, { ok: true, status: buildAmbientStatus(), result })
        }
        const ecBody = rawMode !== undefined ? { ...rest, mode: rawMode } : rest
        try {
          const ecStatus = ctx.walnut.ambient.updateConfig(ecBody)
          return sendJson(res, 200, { ok: true, status: { ...buildAmbientStatus(), mode: ecStatus.mode } })
        } catch (err) {
          return sendJson(res, 400, { ok: false, error: err?.message ?? String(err) })
        }
      }
      // Consents
      if (req.method === 'GET' && path === '/api/consents') {
        return sendJson(res, 200, {
          consents: social.getConsents(),
          required: { key: 'qwen_audio_upload', version: 1 },
          status: buildAmbientStatus(),
        })
      }
      if (req.method === 'POST' && path === '/api/consents') {
        const body = await readJsonBody(req)
        try {
          const consent = social.setConsent(body ?? {})
          return sendJson(res, 200, {
            ok: true,
            consent,
            consents: social.getConsents(),
            status: buildAmbientStatus(),
          })
        } catch (err) {
          return sendJson(res, Number(err?.statusCode) || 400, { ok: false, code: err?.code ?? 'CONSENT_ERROR', error: err?.message ?? String(err) })
        }
      }
      // Qwen realtime model config & connection test
      if (req.method === 'POST' && path === '/api/models/qwen/test') {
        const body = await readJsonBody(req).catch(() => ({}))
        const result = await social.testQwenConnection(body ?? {})
        return sendJson(res, result.ok ? 200 : 400, result)
      }
      if (req.method === 'POST' && path === '/api/models/qwen/config') {
        const body = await readJsonBody(req)
        const patch = body?.qwen ?? body ?? {}
        const status = await social.applyQwenConfigUpdate({
          ...(patch.apiKey !== undefined ? { apiKey: patch.apiKey } : {}),
          ...(patch.region !== undefined ? { region: patch.region } : {}),
          ...(patch.workspaceId !== undefined ? { workspaceId: patch.workspaceId } : {}),
          ...(patch.model !== undefined ? { model: patch.model } : {}),
          ...(patch.url !== undefined ? { url: patch.url } : {}),
        })
        return sendJson(res, 200, { ok: true, qwen: social.getPublicQwenConfig(), status: { ...buildAmbientStatus(), ...status } })
      }
      if (req.method === 'POST' && path === '/api/models/qwen/clear') {
        const status = await social.applyQwenConfigUpdate({ apiKey: '' })
        return sendJson(res, 200, { ok: true, qwen: social.getPublicQwenConfig(), status: { ...buildAmbientStatus(), ...status } })
      }
      // Doubao realtime model config & connection test
      if (req.method === 'POST' && path === '/api/models/doubao/test') {
        const body = await readJsonBody(req).catch(() => ({}))
        const result = await social.testDoubaoConnection(body ?? {})
        return sendJson(res, result.ok ? 200 : 400, result)
      }
      if (req.method === 'POST' && path === '/api/models/doubao/config') {
        const body = await readJsonBody(req)
        const patch = body?.doubao ?? body ?? {}
        const status = await social.applyDoubaoConfigUpdate({
          ...(patch.apiKey !== undefined ? { apiKey: patch.apiKey } : {}),
          ...(patch.model !== undefined ? { model: patch.model } : {}),
          ...(patch.voice !== undefined ? { voice: patch.voice } : {}),
          ...(patch.url !== undefined ? { url: patch.url } : {}),
        })
        return sendJson(res, 200, { ok: true, doubao: social.getPublicDoubaoConfig(), status: { ...buildAmbientStatus(), ...status } })
      }
      if (req.method === 'POST' && path === '/api/models/doubao/clear') {
        const status = await social.applyDoubaoConfigUpdate({ apiKey: '' })
        return sendJson(res, 200, { ok: true, doubao: social.getPublicDoubaoConfig(), status: { ...buildAmbientStatus(), ...status } })
      }
      if (req.method === 'POST' && path === '/api/models/realtime/provider') {
        const body = await readJsonBody(req)
        const status = await social.applyRealtimeProvider(body?.provider)
        return sendJson(res, 200, { ok: true, provider: social.getRealtimeProvider(), status: { ...buildAmbientStatus(), ...status } })
      }
      // Social session debug/recovery API
      if (req.method === 'GET' && path === '/api/social/session/current') {
        return sendJson(res, 200, { ok: true, ...social.getCurrentSessionSnapshot(), status: buildAmbientStatus() })
      }
      if (req.method === 'POST' && path === '/api/social/session/reset') {
        const result = await social.resetSession()
        return sendJson(res, 200, { ...result, status: buildAmbientStatus() })
      }
      if (req.method === 'POST' && path === '/api/ambient/flush') {
        let body = {}
        try {
          body = await readJsonBody(req)
        } catch (err) {
          if (err?.statusCode === 413) throw err
        }
        const result = await ctx.walnut.ambient.flushBucket(body?.reason || 'manual_api')
        return sendJson(res, 200, { ok: true, result, status: ctx.walnut.ambient.getStatus() })
      }

      // Approvals
      if (req.method === 'GET' && path === '/api/approvals') {
        return sendJson(res, 200, { approvals: approvals.listPending() })
      }
      const approvalRespondMatch = path.match(/^\/api\/approvals\/([^/]+)\/respond$/)
      if (approvalRespondMatch && req.method === 'POST') {
        const approvalId = decodeURIComponent(approvalRespondMatch[1])
        const body = await readJsonBody(req)
        const resolved = approvals.respond(approvalId, {
          approved: Boolean(body.approved),
          note: body.note ?? '',
        })
        if (!resolved) {
          return sendJson(res, 404, { error: 'Approval request not found' })
        }
        return sendJson(res, 200, { ok: true, approval: resolved })
      }

      // Connectors / Inline OAuth Connect Cards
      if (req.method === 'GET' && path === '/api/connect/pending') {
        return sendJson(res, 200, { connects: connectors?.authHub?.listPending?.() ?? [] })
      }
      const connectRespondMatch = path.match(/^\/api\/connect\/([^/]+)\/respond$/)
      if (connectRespondMatch && req.method === 'POST') {
        const connectId = decodeURIComponent(connectRespondMatch[1])
        const body = await readJsonBody(req)
        const resolved = await connectors?.authHub?.respond?.(connectId, {
          action: body.action ?? 'skip',
          value: body.value ?? '',
        })
        if (!resolved) {
          return sendJson(res, 404, { error: 'Connect request not found' })
        }
        return sendJson(res, 200, { ok: true, card: resolved })
      }

      // Channels
      if (req.method === 'GET' && path === '/api/channels') {
        return sendJson(res, 200, {
          channels: store.listChannels(),
          runningChannels: channels.getRunningChannelIds(),
        })
      }
      if (req.method === 'POST' && path === '/api/channels') {
        const body = await readJsonBody(req)
        const channel = store.createSubChannel({
          name: body.name,
          description: body.description ?? '',
        })
        const welcome = store.appendMessage({
          channelId: channel.id,
          role: 'assistant',
          content: `已进入子频道「${channel.name}」。这里的对话只留在本频道，不会刷进 Everything。`,
        })
        broadcast('channel.created', { channel, welcome })
        return sendJson(res, 201, { channel, welcome })
      }

      // Channel Messages
      const chMsgMatch = path.match(/^\/api\/channels\/([^/]+)\/messages$/)
      if (chMsgMatch) {
        const channelId = decodeURIComponent(chMsgMatch[1])
        if (req.method === 'GET') {
          const beforeId = url.searchParams.get('beforeId')
          const rawLimit = Number(url.searchParams.get('limit') ?? 50)
          const limit = Math.max(1, Math.min(100, Number.isFinite(rawLimit) ? Math.trunc(rawLimit) : 50))
          const rows = store.listMessages(channelId, {
            beforeId: beforeId ? Number(beforeId) : null,
            limit: limit + 1,
          })
          const hasMore = rows.length > limit
          const messages = hasMore ? rows.slice(rows.length - limit) : rows
          return sendJson(res, 200, { messages, hasMore })
        }
        if (req.method === 'POST') {
          const body = await readJsonBody(req)
          const mode = body.mode ?? 'followup'
          const segments = Array.isArray(body.segments) ? body.segments : null
          const replyToMessageId = body.replyToMessageId ?? body.quoteMessageId ?? null
          const clientMessageId = body.clientMessageId ?? null
          const socialTyped = social.mode === 'tactical'
          if (socialTyped && social.canHandleTypedTurns()) {
            const text = String(body.text ?? '').trim() || (segments ?? []).map((seg) => String(seg?.text ?? '')).join('')
            if (!text.trim()) return sendJson(res, 400, { error: 'Message text cannot be empty' })
            const { userMessage, deduplicated } = await social.handleTypedMessage(channelId, text, {
              clientMessageId,
              replyToMessageId,
              segments,
            })
            return sendJson(res, 202, {
              userMessage,
              routedTo: 'social',
              ...(deduplicated ? { deduplicated: true } : {}),
            })
          }
          if (!requireConfiguredCredential(res)) return
          // 主动响应但实时语音不支持纯文字提问（例如豆包）：交给普通聊天模型回答，带上现场上下文，
          // 回答完成后同步写回社交会话与实时语音历史，保证语音/文字上下文连续。
          const handoffContext = socialTyped
            ? social.getTypedFallbackContext(channelId)
            : social.getHandoffContext(channelId)
          const { persisted, deduplicated, agent } = await channels.send(channelId, body.text ?? '', {
            mode,
            segments,
            replyToMessageId,
            clientMessageId,
            ...(handoffContext ? { extraContext: handoffContext } : {}),
          })
          if (socialTyped && persisted?.id && !deduplicated) {
            void (async () => {
              try {
                if (agent?.whenIdle) await agent.whenIdle()
              } catch {}
              const deadline = Date.now() + 90_000
              while (Date.now() < deadline) {
                const recent = store.listMessages(channelId, { limit: 20 })
                const reply = [...recent].reverse().find(
                  (m) => m.role === 'assistant' && Number(m.id) > Number(persisted.id) && m.meta?.dshMessageId,
                )
                if (reply?.content) {
                  social.recordExternalExchange(channelId, persisted.content, reply.content, {
                    userMessageId: persisted.id,
                    assistantMessageId: reply.id,
                  })
                  return
                }
                await new Promise((resolve) => setTimeout(resolve, 500))
              }
            })()
          }
          return sendJson(res, 202, {
            userMessage: persisted,
            ...(deduplicated ? { deduplicated: true } : {}),
          })
        }
      }

      // Stop the active reply turn of a channel
      const chStopMatch = path.match(/^\/api\/channels\/([^/]+)\/stop$/)
      if (chStopMatch && req.method === 'POST') {
        const channelId = decodeURIComponent(chStopMatch[1])
        const stopped = channels.stopReply(channelId)
        return sendJson(res, 200, { ok: true, stopped })
      }

      // Cross-channel or scoped message search
      if (req.method === 'GET' && path === '/api/messages/search') {
        const query = url.searchParams.get('q') ?? ''
        const channelId = url.searchParams.get('channelId') || null
        const fromDate = url.searchParams.get('fromDate') || null
        const toDate = url.searchParams.get('toDate') || null
        const limit = Number(url.searchParams.get('limit') ?? 20)
        return sendJson(res, 200, {
          matches: store.searchMessages({ query, channelId, fromDate, toDate, limit }),
        })
      }

      // Tasks (Todo)
      if (req.method === 'GET' && path === '/api/tasks') {
        const channelId = url.searchParams.get('channelId') || null
        const effective = channelId === EVERYTHING_CHANNEL_ID ? null : channelId
        const limit = Number(url.searchParams.get('limit') ?? 20)
        const cursor = url.searchParams.get('cursor') || null
        const rawStatus = url.searchParams.get('status') || ''
        const statuses = rawStatus ? rawStatus.split(',').map((v) => v.trim()).filter(Boolean) : null
        const page = store.listTasksPage({ channelId: effective, statuses, limit, cursor })
        return sendJson(res, 200, {
          tasks: page.items,
          nextCursor: page.nextCursor,
          attentionCount: store.getAttentionCount({ channelId: effective }),
        })
      }
      if (req.method === 'POST' && path === '/api/tasks') {
        if (!requireConfiguredCredential(res)) return
        const body = await readJsonBody(req)
        const channelId = body.channelId ?? EVERYTHING_CHANNEL_ID
        const title = String(body.title ?? body.originMessage ?? '').trim()
        const originMessage = String(body.originMessage ?? title).trim()
        const { task } = workers.dispatchTask({
          channelId,
          title: title.slice(0, 40),
          originMessage,
          originMessageId: body.originMessageId ?? store.getLatestUserMessageId(channelId),
          delivery: body.delivery === 'chat' ? 'chat' : 'todo',
          cardType: body.cardType ?? body.card_type ?? null,
          brief: body.brief ?? '',
        })
        return sendJson(res, 201, { task })
      }
      const phoneMatch = path.match(/^\/api\/tasks\/([^/]+)\/phone\/(state|frame|stream|confirm|resume|stop)$/)
      if (phoneMatch) {
        const taskId = decodeURIComponent(phoneMatch[1])
        const action = phoneMatch[2]

        if (action === 'state' && req.method === 'GET') {
          const liveState = phone.liveHub.getState(taskId)
          if (liveState) {
            return sendJson(res, 200, { state: liveState })
          }
          const task = store.getTask(taskId)
          if (!task) return sendJson(res, 404, { error: 'Task not found' })
          const mappedStatus = task.status === 'ready'
            ? 'completed'
            : task.status === 'failed'
              ? 'failed'
              : task.status === 'stopped'
                ? 'stopped'
                : task.status === 'needs_input'
                  ? 'handoff'
                  : task.status === 'working'
                    ? 'running'
                    : 'idle'
          return sendJson(res, 200, {
            state: {
              taskId: task.id,
              cardType: task.cardType ?? 'phone_live',
              status: mappedStatus,
              screenMode: 'main',
              appName: '',
              packageName: '',
              currentAction: '',
              steps: [],
              frameSeq: 0,
              pendingPrompt: null,
              handoffReason: mappedStatus === 'handoff' ? (task.question?.text || task.latestReport || null) : null,
              updatedAt: task.updatedAt,
            },
          })
        }

        if (action === 'frame' && req.method === 'GET') {
          const frame = await phone.liveHub.getLatestFrame(taskId)
          if (!frame) {
            return sendJson(res, 404, { error: 'No preview frame available' })
          }
          res.writeHead(200, {
            'Content-Type': frame.contentType || 'image/jpeg',
            'Content-Length': String(frame.buffer.length),
            'X-Frame-Seq': String(frame.frameSeq ?? 0),
            'Cache-Control': 'no-store',
          })
          res.end(frame.buffer)
          return
        }

        if (action === 'stream' && req.method === 'GET') {
          res.writeHead(200, {
            'Content-Type': 'multipart/x-mixed-replace; boundary=frame',
            'Cache-Control': 'no-store, no-cache',
            Connection: 'keep-alive',
          })
          res.flushHeaders?.()

          let closed = false
          let lastSentSeq = -1

          const writeMjpegFrame = (frame) => {
            if (closed || !frame || !Buffer.isBuffer(frame.buffer) || frame.buffer.length === 0) return
            if (frame.frameSeq && frame.frameSeq === lastSentSeq) return
            lastSentSeq = frame.frameSeq ?? lastSentSeq + 1
            try {
              const header =
                `--frame\r\n` +
                `Content-Type: ${frame.contentType || 'image/jpeg'}\r\n` +
                `Content-Length: ${frame.buffer.length}\r\n` +
                `X-Frame-Seq: ${frame.frameSeq ?? 0}\r\n\r\n`
              res.write(header)
              res.write(frame.buffer)
              res.write('\r\n')
            } catch {
              cleanup()
            }
          }

          const unsubscribe = phone.liveHub.subscribeFrames(taskId, writeMjpegFrame)
          const cleanup = () => {
            if (closed) return
            closed = true
            unsubscribe()
            mjpegCleanups.delete(cleanup)
            try { res.end() } catch {}
          }
          mjpegCleanups.add(cleanup)
          req.on('close', cleanup)
          res.on('close', cleanup)

          const initial = await phone.liveHub.getLatestFrame(taskId)
          if (!closed && initial) {
            writeMjpegFrame(initial)
          }
          return
        }

        if ((action === 'confirm' || action === 'resume') && req.method === 'POST') {
          const message = `HTTP /api/tasks/:id/phone/${action} 已下线：该动作必须由用户在 App 进程内安全通道触发，禁止经 HTTP 调用。`
          return sendJson(res, 410, {
            ok: false,
            code: 'CONFIRM_CHANNEL_FORBIDDEN',
            error: message,
            message,
          })
        }

        if (action === 'stop' && req.method === 'POST') {
          const body = await readJsonBody(req)
          const bridgeResult = await phone.liveHub.stop(taskId, {
            reason: body.reason ?? 'user_stop',
          })
          let stoppedTask = null
          if (store.getTask(taskId)) {
            stoppedTask = await workers.stopTask(taskId)
          }
          return sendJson(res, 200, { ok: true, task: stoppedTask, result: bridgeResult })
        }
      }
      const taskActionMatch = path.match(/^\/api\/tasks\/([^/]+)\/(reply|stop|resume|reports)$/)
      if (taskActionMatch) {
        const taskId = decodeURIComponent(taskActionMatch[1])
        const action = taskActionMatch[2]
        if (action === 'reports' && req.method === 'GET') {
          return sendJson(res, 200, { reports: store.listTaskReports(taskId) })
        }
        if (action === 'reply' && req.method === 'POST') {
          if (!requireConfiguredCredential(res)) return
          const body = await readJsonBody(req)
          const resReply = workers.replyToTask(taskId, body.text)
          return sendJson(res, 200, { task: resReply.task, steered: resReply.steered })
        }
        if (action === 'stop' && req.method === 'POST') {
          const stopped = await workers.stopTask(taskId)
          return sendJson(res, 200, { task: stopped })
        }
        if (action === 'resume' && req.method === 'POST') {
          if (!requireConfiguredCredential(res)) return
          const resumed = workers.resumeTask(taskId)
          return sendJson(res, 200, { task: resumed.task })
        }
      }

      // Schedules (定时提醒 / 盯梢)
      if (req.method === 'GET' && path === '/api/schedules') {
        const channelId = url.searchParams.get('channelId') || null
        const items = await schedules.catalog({ channelId })
        const rawLimit = Number(url.searchParams.get('limit') ?? 20)
        const limit = Math.max(1, Math.min(100, Number.isFinite(rawLimit) ? Math.trunc(rawLimit) : 20))
        const rawCursor = Number(url.searchParams.get('cursor') ?? 0)
        const offset = Number.isFinite(rawCursor) && rawCursor > 0 ? Math.trunc(rawCursor) : 0
        const page = items.slice(offset, offset + limit)
        const nextCursor = offset + page.length < items.length ? String(offset + page.length) : null
        return sendJson(res, 200, { schedules: page, nextCursor })
      }
      if (req.method === 'POST' && path === '/api/schedules/delete-inactive') {
        const result = await schedules.deleteInactive()
        return sendJson(res, 200, result)
      }
      const scheduleActionMatch = path.match(/^\/api\/schedules\/([^/]+)\/(pause|resume|run|history)$/)
      if (scheduleActionMatch) {
        const scheduleId = decodeURIComponent(scheduleActionMatch[1])
        const action = scheduleActionMatch[2]
        if (action === 'history' && req.method === 'GET') {
          const limit = Math.min(100, Math.max(1, Number(url.searchParams.get('limit') || 20)))
          const cursor = url.searchParams.get('cursor') || undefined
          const result = await schedules.history(scheduleId, { limit, cursor })
          if (result?.code === 'schedule_not_found') return sendJson(res, 404, { error: 'Schedule not found', code: result.code })
          return sendJson(res, 200, result)
        }
        if (action === 'pause' && req.method === 'POST') {
          const result = await schedules.pause(scheduleId)
          if (result?.code === 'schedule_not_found') return sendJson(res, 404, { error: 'Schedule not found', code: result.code })
          return sendJson(res, 200, { schedule: result })
        }
        if (action === 'resume' && req.method === 'POST') {
          const result = await schedules.resume(scheduleId)
          if (result?.code === 'schedule_not_found') return sendJson(res, 404, { error: 'Schedule not found', code: result.code })
          return sendJson(res, 200, { schedule: result })
        }
        if (action === 'run' && req.method === 'POST') {
          if (!requireConfiguredCredential(res)) return
          const result = await schedules.run(scheduleId)
          if (result?.code === 'schedule_not_found') return sendJson(res, 404, { error: 'Schedule not found', code: result.code })
          if (result?.code === 'schedule_execution_pending') return sendJson(res, 409, { error: 'Schedule is already running', code: result.code })
          return sendJson(res, 200, { schedule: result })
        }
      }
      const scheduleItemMatch = path.match(/^\/api\/schedules\/([^/]+)$/)
      if (scheduleItemMatch) {
        const scheduleId = decodeURIComponent(scheduleItemMatch[1])
        if (req.method === 'GET') {
          const result = await schedules.view(scheduleId)
          if (result?.code === 'schedule_not_found') return sendJson(res, 404, { error: 'Schedule not found', code: result.code })
          return sendJson(res, 200, { schedule: result })
        }
        if (req.method === 'PATCH') {
          const body = await readJsonBody(req)
          const patch = {}
          if (typeof body.active === 'boolean') patch.active = body.active
          if (typeof body.title === 'string') patch.title = body.title
          if (typeof body.prompt === 'string') patch.prompt = body.prompt
          if (body.timing !== undefined) patch.timing = body.timing
          if (Object.keys(patch).length === 0) {
            return sendJson(res, 400, { error: 'At least one patch field is required' })
          }
          const result = await schedules.update(scheduleId, patch, body.expectedUpdatedAt)
          if (result?.code === 'schedule_not_found') return sendJson(res, 404, { error: 'Schedule not found', code: result.code })
          if (result?.code === 'schedule_conflict') return sendJson(res, 409, { error: 'Schedule conflict', code: result.code })
          return sendJson(res, 200, { schedule: result })
        }
        if (req.method === 'DELETE') {
          const result = await schedules.delete(scheduleId)
          if (result?.code === 'schedule_not_found') return sendJson(res, 404, { error: 'Schedule not found', code: result.code })
          return sendJson(res, 200, result)
        }
      }

      // Summaries
      if (req.method === 'GET' && path === '/api/summaries') {
        const channelId = url.searchParams.get('channelId') || null
        const effective = channelId === EVERYTHING_CHANNEL_ID ? null : channelId
        const limit = Number(url.searchParams.get('limit') ?? 20)
        const cursor = url.searchParams.get('cursor') || null
        const page = store.listSummariesPage({ channelId: effective, limit, cursor })
        return sendJson(res, 200, { summaries: page.items, nextCursor: page.nextCursor })
      }
      if (req.method === 'POST' && path === '/api/summaries') {
        const body = await readJsonBody(req)
        const summary = store.upsertSummary({
          channelId: body.channelId ?? EVERYTHING_CHANNEL_ID,
          title: body.title?.trim() || '无标题摘要',
          content: body.content ?? '',
          pinned: Boolean(body.pinned),
          updatedBy: 'user',
        })
        broadcast('summary.updated', { action: 'create', summary })
        return sendJson(res, 201, { summary })
      }
      const sumMatch = path.match(/^\/api\/summaries\/([^/]+)$/)
      if (sumMatch) {
        const sumId = decodeURIComponent(sumMatch[1])
        if (req.method === 'PATCH') {
          const body = await readJsonBody(req)
          const existing = store.getSummary(sumId)
          if (!existing) return sendJson(res, 404, { error: 'Summary not found' })
          const summary = store.upsertSummary({
            id: existing.id,
            channelId: existing.channelId,
            title: body.title !== undefined ? (String(body.title).trim() || '无标题摘要') : existing.title,
            content: body.content !== undefined ? String(body.content) : existing.content,
            pinned: body.pinned !== undefined ? Boolean(body.pinned) : existing.pinned,
            updatedBy: 'user',
          })
          broadcast('summary.updated', { action: 'update', summary })
          return sendJson(res, 200, { summary })
        }
        if (req.method === 'DELETE') {
          const deleted = store.deleteSummary(sumId)
          broadcast('summary.updated', { action: 'delete', id: sumId })
          return sendJson(res, 200, { deleted })
        }
      }

      // Usage (real LLM metering)
      if (req.method === 'GET' && path === '/api/usage') {
        return sendJson(res, 200, { usage: usage.read() })
      }

      // RSI Self-Evolution Status & Manual Dream Trigger
      if (req.method === 'GET' && path === '/api/rsi/status') {
        const rsi = ctx.walnut.rsi
        const rawStatus = typeof rsi?.status === 'function' ? rsi.status() : null
        const runs = Array.isArray(rawStatus?.runs) ? rawStatus.runs : []
        const lastFinishedRun = runs.find((r) => r?.status === 'done' && r?.finishedAt) ?? runs[0] ?? null
        return sendJson(res, 200, {
          enabled: Boolean(rsi?.enabled),
          lastDreamAt: lastFinishedRun?.finishedAt ?? lastFinishedRun?.startedAt ?? null,
          lastDecision: rawStatus?.lastDecision ?? null,
          runs,
          memories: rawStatus?.memories ?? '',
          appNotes: rawStatus?.appNotes ?? '',
          skills: Array.isArray(rawStatus?.skills) ? rawStatus.skills : [],
          pendingDrafts: Number(rawStatus?.pendingDrafts ?? 0),
          lifeThreads: Array.isArray(rawStatus?.lifeThreads) ? rawStatus.lifeThreads : [],
          rapport: rawStatus?.rapport ?? '',
          dispatchPlaybook: rawStatus?.dispatchPlaybook ?? '',
          proactivePolicy: rawStatus?.proactivePolicy ?? null,
        })
      }
      // 主动提醒 / 事件触达的反馈：通知上点「有用」「别烦我」或划掉忽略
      if (req.method === 'POST' && path === '/api/proactive/feedback') {
        const body = await readJsonBody(req)
        const cueId = String(body?.cueId ?? body?.id ?? body?.messageId ?? '').trim()
        const outcome = String(body?.outcome ?? body?.verdict ?? '').trim()
        if (!cueId || !outcome) {
          return sendJson(res, 400, { ok: false, error: 'cueId and outcome are required' })
        }
        const rsi = ctx.walnut.rsi
        if (typeof rsi?.proactiveFeedback !== 'function' || !rsi.enabled) {
          return sendJson(res, 503, { ok: false, error: 'RSI is disabled' })
        }
        const result = rsi.proactiveFeedback(cueId, outcome)
        if (!result) return sendJson(res, 404, { ok: false, error: 'Unknown cue or invalid outcome' })
        return sendJson(res, 200, { ok: true, outcome: result.outcome, policy: result.policy })
      }
      if (req.method === 'POST' && path === '/api/rsi/dream') {
        if (!requireConfiguredCredential(res)) return
        const rsi = ctx.walnut.rsi
        if (typeof rsi?.dreamNow !== 'function') {
          return sendJson(res, 503, { ok: false, error: 'RSI dream scheduler is not available' })
        }
        let body = {}
        try {
          body = await readJsonBody(req)
        } catch (err) {
          if (err?.statusCode === 413) throw err
        }
        const opts = body && typeof body === 'object' ? body : {}
        if (opts.sync === true) {
          const result = await rsi.dreamNow(opts)
          return sendJson(res, 200, { ok: true, result })
        }
        void Promise.resolve()
          .then(() => rsi.dreamNow(opts))
          .catch((err) => {
            console.error('[walnut-server] async /api/rsi/dream failed:', err?.stack ?? err)
          })
        return sendJson(res, 200, { ok: true, started: true, status: 'running' })
      }

      // Local Attachments Readback
      const attachmentMatch = path.match(/^\/api\/attachments\/([^/]+)$/)
      if (attachmentMatch && req.method === 'GET') {
        let attachmentId
        try {
          attachmentId = decodeURIComponent(attachmentMatch[1])
        } catch {
          return sendJson(res, 400, { error: 'Invalid attachment id encoding' })
        }
        const attachmentsRoot = ctx.attachments?.root
        if (!attachmentsRoot) {
          return sendJson(res, 404, { error: 'Attachment store not configured' })
        }
        const preferredName = url.searchParams.get('name') || null
        const found = readLocalAttachment(attachmentsRoot, attachmentId, preferredName)
        if (found?.error === 'invalid') {
          return sendJson(res, 400, { error: 'Invalid attachment id' })
        }
        if (!found) {
          return sendJson(res, 404, { error: 'Attachment not found' })
        }
        const headers = {
          'Content-Type': found.contentType,
          'Content-Length': String(found.data.length),
          'Cache-Control': 'private, max-age=31536000, immutable',
          'X-Content-Type-Options': 'nosniff',
        }
        if (found.fileName) {
          headers['Content-Disposition'] = `inline; filename="${found.fileName.replace(/["\\\r\n]/g, '_')}"`
        }
        res.writeHead(200, headers)
        res.end(found.data)
        return
      }

      // Traces（全链路观测与异常排查，留在手机本地 walnut.db）
      if (req.method === 'GET' && path === '/api/traces') {
        const limit = Number(incomingUrl.searchParams.get('limit') || 50)
        const status = incomingUrl.searchParams.get('status') || ''
        const taskId = incomingUrl.searchParams.get('taskId') || ''
        const channelId = incomingUrl.searchParams.get('channelId') || ''
        const rootKind = incomingUrl.searchParams.get('rootKind') || ''
        const rawErr = incomingUrl.searchParams.get('hasError')
        const rawAnom = incomingUrl.searchParams.get('hasAnomaly')
        const hasError = rawErr === '1' || rawErr === 'true' ? true : (rawErr === '0' || rawErr === 'false' ? false : null)
        const hasAnomaly = rawAnom === '1' || rawAnom === 'true' ? true : (rawAnom === '0' || rawAnom === 'false' ? false : null)
        return sendJson(res, 200, {
          traces: store.listTraces({ limit, status, hasError, hasAnomaly, taskId, channelId, rootKind }),
        })
      }
      if (req.method === 'GET' && path === '/api/traces/anomalies') {
        const limit = Number(incomingUrl.searchParams.get('limit') || 50)
        const all = store.listTraces({ limit: Math.min(500, Math.max(limit * 4, 100)) })
        const anomalies = all.filter((t) => t.hasError || t.hasAnomaly).slice(0, Math.max(1, Math.min(200, limit)))
        return sendJson(res, 200, { traces: anomalies })
      }
      if (req.method === 'POST' && path === '/api/traces/client-error') {
        const body = await readJsonBody(req)
        const traceId = traces?.recordErrorSpan({
          traceId: String(body.traceId ?? ''),
          actor: String(body.actor ?? 'android'),
          kind: String(body.kind ?? 'ui_error'),
          name: String(body.name ?? 'client_error'),
          channelId: String(body.channelId ?? ''),
          taskId: String(body.taskId ?? ''),
          errorCode: String(body.errorCode ?? 'CLIENT_ERROR'),
          errorMessage: String(body.errorMessage ?? body.message ?? ''),
          evidence: body.evidence ?? null,
        }) || ''
        return sendJson(res, 201, { ok: true, traceId })
      }
      const traceMatch = path.match(/^\/api\/traces\/([^/]+)$/)
      if (traceMatch && req.method === 'GET') {
        const key = decodeURIComponent(traceMatch[1])
        const trace = store.getTrace(key) ?? store.getTraceByTaskId(key)
        if (!trace) return sendJson(res, 404, { error: `Trace not found: ${key}` })
        return sendJson(res, 200, { trace })
      }

      // Memories
      if (req.method === 'GET' && path === '/api/memories') {
        const status = url.searchParams.get('status') || null
        const limit = Number(url.searchParams.get('limit') ?? 50)
        const cursor = url.searchParams.get('cursor') || null
        const page = store.listMemoriesPage({ status, limit, cursor })
        return sendJson(res, 200, { memories: page.items, nextCursor: page.nextCursor })
      }
      if (req.method === 'POST' && path === '/api/memories') {
        const body = await readJsonBody(req)
        const kind = body.category ?? body.kind
        const result = store.addMemory(body.content, { ...(kind !== undefined ? { kind } : {}) })
        return sendJson(res, 201, result)
      }
      const memMatch = path.match(/^\/api\/memories\/(\d+)$/)
      if (memMatch && req.method === 'DELETE') {
        const removed = store.removeMemory(Number(memMatch[1]))
        return sendJson(res, 200, { removed })
      }

      return sendJson(res, 404, { error: `Not found: ${req.method} ${path}` })
    } catch (err) {
      if (res.headersSent || res.writableEnded) {
        try { res.end() } catch {}
        return
      }
      const status = Number.isInteger(err?.statusCode) ? err.statusCode : 500
      const traceId = traces?.recordErrorSpan({
        actor: 'ui',
        kind: 'http_error',
        name: `${req.method || 'REQ'} ${req.url || ''}`.slice(0, 120),
        errorCode: String(err?.code ?? `HTTP_${status}`),
        errorMessage: String(err?.message ?? err),
        evidence: { status },
      }) || ''
      return sendJson(res, status, {
        ...(err?.code ? { code: String(err.code) } : {}),
        ...(traceId ? { traceId } : {}),
        error: err?.message ?? String(err),
      })
    }
  })

  server.on('upgrade', (req, socket, head) => {
    upgradeSockets.add(socket)
    socket.on('close', () => upgradeSockets.delete(socket))
    try {
      const upgradeUrl = new URL(req.url ?? '/', `http://${req.headers.host || `${host}:${port}`}`)
      if (upgradeUrl.pathname.startsWith('/api/ambient/audio')) {
        const handled = social.handleAudioUpgrade(req, socket, head, { path: upgradeUrl.pathname, url: upgradeUrl })
        if (!handled) {
          try { socket.destroy() } catch {}
        }
        return
      }
      try { socket.destroy() } catch {}
    } catch {
      try { socket.destroy() } catch {}
    }
  })

  await new Promise((resolveListen, rejectListen) => {
    server.once('error', rejectListen)
    server.listen(port, host, () => resolveListen())
  })

  const actualPort = server.address().port
  if (webServer && typeof webServer.setOrigin === 'function') {
    webServer.setOrigin(`http://${host}:${actualPort}`)
  }
  return {
    ctx,
    server,
    host,
    port: actualPort,
    url: `http://${host}:${actualPort}`,
    mode: getRuntimeInfo().mode,
    configured: isCredentialReady(),
    async close() {
      for (const cleanup of [...mjpegCleanups]) {
        try { cleanup() } catch {}
      }
      mjpegCleanups.clear()
      for (const cleanup of [...sseCleanups]) {
        try { cleanup() } catch {}
      }
      sseCleanups.clear()
      for (const res of sseClients) {
        try { res.end() } catch {}
      }
      sseClients.clear()
      for (const sock of [...upgradeSockets]) {
        try { sock.destroy() } catch {}
      }
      upgradeSockets.clear()
      const closePromise = new Promise((r) => server.close(() => r()))
      if (typeof server.closeAllConnections === 'function') {
        try { server.closeAllConnections() } catch {}
      }
      await closePromise
      await ctx.walnut.dispose()
    },
  }
}
