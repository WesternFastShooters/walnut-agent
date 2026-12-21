import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { startWalnutServer } from '../src/server.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

test('Walnut HTTP + SSE Server: runtime, channels, chat, task dispatch & reply, summary CRUD', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-http-test-'))
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    }))

    // 1. Health, runtime & granular first-screen endpoints
    const health = await fetch(`${srv.url}/api/health`).then((r) => r.json())
    assert.equal(health.ok, true)
    assert.equal(health.mode, 'test-mock')

    const runtime = await fetch(`${srv.url}/api/runtime`).then((r) => r.json())
    assert.equal(runtime.mode, 'test-mock')
    assert.equal(runtime.skillsCount, undefined)
    const engineInfo = await fetch(`${srv.url}/api/settings/engine-info`).then((r) => r.json())
    assert.equal(typeof engineInfo.skillsCount, 'number')
    assert.ok(Array.isArray(engineInfo.mcpServers))

    const channelsPayload = await fetch(`${srv.url}/api/channels`).then((r) => r.json())
    assert.equal(channelsPayload.channels.length, 1)
    assert.equal(channelsPayload.channels[0].id, 'everything')
    assert.deepEqual(channelsPayload.runningChannels, [])
    const firstMessages = await fetch(`${srv.url}/api/channels/everything/messages?limit=50`).then((r) => r.json())
    assert.deepEqual(firstMessages.messages, [])
    assert.equal(firstMessages.hasMore, false)
    const summaries0 = await fetch(`${srv.url}/api/summaries`).then((r) => r.json())
    assert.equal(summaries0.summaries.length, 0)

    // Explicit channel creation via REST
    const createdChannelRes = await fetch(`${srv.url}/api/channels`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: '工作项目', description: '项目推进记录' }),
    })
    assert.equal(createdChannelRes.status, 201)
    const createdChannel = await createdChannelRes.json()
    assert.equal(createdChannel.channel.name, '工作项目')
    assert.equal(createdChannel.welcome.role, 'assistant')

    // 2. Send chat message -> wait for assistant reply to persist
    const sendRes = await fetch(`${srv.url}/api/channels/everything/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: '帮我后台调研一下云厂商 GPU 报价' }),
    })
    assert.equal(sendRes.status, 202)

    // Poll briefly until assistant reply & worker task appear
    let msgs = []
    let tasks = []
    for (let i = 0; i < 30; i++) {
      await new Promise((r) => setTimeout(r, 60))
      msgs = (await fetch(`${srv.url}/api/channels/everything/messages`).then((r) => r.json())).messages
      tasks = (await fetch(`${srv.url}/api/tasks`).then((r) => r.json())).tasks
      if (msgs.some((m) => m.role === 'assistant' && m.content.includes('Todo')) && tasks.some((t) => t.status === 'ready')) {
        break
      }
    }
    assert.ok(msgs.some((m) => m.role === 'assistant' && m.content.includes('Todo')))
    assert.ok(tasks.length >= 1)
    assert.equal(tasks[0].status, 'ready')

    // 3. Create & update summary via REST
    const createdSum = await fetch(`${srv.url}/api/summaries`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ channelId: 'everything', title: '测试卡片', content: '> 初始结论', pinned: true }),
    }).then((r) => r.json())
    assert.equal(createdSum.summary.title, '测试卡片')

    const updatedSum = await fetch(`${srv.url}/api/summaries/${encodeURIComponent(createdSum.summary.id)}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ content: '> 更新后的结论' }),
    }).then((r) => r.json())
    assert.equal(updatedSum.summary.content, '> 更新后的结论')

    // 4. Cross-channel message search via REST
    const searchRes = await fetch(
      `${srv.url}/api/messages/search?q=${encodeURIComponent('GPU 报价')}&limit=20`
    ).then((r) => r.json())
    assert.ok(Array.isArray(searchRes.matches))
    assert.ok(searchRes.matches.some((m) => m.content.includes('云厂商 GPU 报价') && m.channelId === 'everything' && m.channelName))
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Walnut HTTP Server security: blocks Origin (403), strips CORS headers, enforces Bearer token (401)', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-sec-test-'))
  const token = 'a'.repeat(64)
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      apiToken: token,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    }))

    // 1. Browser Origin header is always rejected with 403 (even with valid Bearer token or OPTIONS)
    const originGet = await fetch(`${srv.url}/api/health`, {
      headers: {
        Origin: 'https://evil.example',
        Authorization: `Bearer ${token}`,
      },
    })
    assert.equal(originGet.status, 403)
    assert.equal(originGet.headers.get('access-control-allow-origin'), null)
    const originBody = await originGet.json()
    assert.equal(originBody.error, 'Browser requests are not allowed')

    const originOptions = await fetch(`${srv.url}/api/health`, {
      method: 'OPTIONS',
      headers: { Origin: 'http://localhost:3000' },
    })
    assert.equal(originOptions.status, 403)
    assert.equal(originOptions.headers.get('access-control-allow-origin'), null)

    // 2. Missing, wrong, or query-param token returns 401
    const noAuth = await fetch(`${srv.url}/api/health`)
    assert.equal(noAuth.status, 401)
    assert.equal(noAuth.headers.get('access-control-allow-origin'), null)

    const wrongAuth = await fetch(`${srv.url}/api/health`, {
      headers: { Authorization: `Bearer ${'b'.repeat(64)}` },
    })
    assert.equal(wrongAuth.status, 401)

    const queryAuth = await fetch(`${srv.url}/api/health?token=${token}`)
    assert.equal(queryAuth.status, 401)

    const sseNoAuth = await fetch(`${srv.url}/api/events`)
    assert.equal(sseNoAuth.status, 401)

    // 3. Valid Bearer token succeeds and has zero CORS wildcard headers
    const okRes = await fetch(`${srv.url}/api/health`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    assert.equal(okRes.status, 200)
    assert.equal(okRes.headers.get('access-control-allow-origin'), null)
    const okBody = await okRes.json()
    assert.equal(okBody.ok, true)

    // 4. SSE with valid Bearer token succeeds and has no Access-Control-Allow-Origin
    const ac = new AbortController()
    const sseRes = await fetch(`${srv.url}/api/events`, {
      headers: { Authorization: `Bearer ${token}` },
      signal: ac.signal,
    })
    assert.equal(sseRes.status, 200)
    assert.equal(sseRes.headers.get('access-control-allow-origin'), null)
    ac.abort()
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Walnut HTTP Server: RSI status/dream, SSE events, test-mock zero-quota RSI, and /api/attachments/:id', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-att-test-'))
  const token = 'f0e1d2c3'.repeat(8)
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      apiToken: token,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    }))
    const authHeaders = { Authorization: `Bearer ${token}` }

    // 1. RSI status
    const rsiStatus = await fetch(`${srv.url}/api/rsi/status`, { headers: authHeaders }).then((r) => r.json())
    assert.equal(typeof rsiStatus.enabled, 'boolean')
    assert.ok(Array.isArray(rsiStatus.runs))
    assert.ok(Array.isArray(rsiStatus.skills))

    // 2. RSI manual dream in test-mock mode does not burn token quota
    const usageBefore = await fetch(`${srv.url}/api/usage`, { headers: authHeaders }).then((r) => r.json())
    const dreamRes = await fetch(`${srv.url}/api/rsi/dream`, {
      method: 'POST',
      headers: { ...authHeaders, 'Content-Type': 'application/json' },
      body: JSON.stringify({}),
    })
    assert.equal(dreamRes.status, 200)
    const dreamBody = await dreamRes.json()
    assert.equal(dreamBody.ok, true)
    const usageAfter = await fetch(`${srv.url}/api/usage`, { headers: authHeaders }).then((r) => r.json())
    assert.equal(usageAfter.usage.tokensUsed, usageBefore.usage.tokensUsed)

    // 3. SSE broadcasts rsi.dream.finished and rsi.rollback
    const ac = new AbortController()
    const sseRes = await fetch(`${srv.url}/api/events`, { headers: authHeaders, signal: ac.signal })
    assert.equal(sseRes.status, 200)
    const reader = sseRes.body.getReader()
    const decoder = new TextDecoder()
    let sseBuf = ''
    const readUntil = async (needle) => {
      for (let i = 0; i < 20; i++) {
        if (sseBuf.includes(needle)) return true
        const { value, done } = await reader.read()
        if (done) break
        sseBuf += decoder.decode(value, { stream: true })
      }
      return sseBuf.includes(needle)
    }
    await readUntil('event: connected')
    srv.ctx.emit('walnut/rsi-dream-finished', { runId: 42 })
    srv.ctx.emit('walnut/rsi-rollback', { runId: 42, reverted: 1 })
    assert.equal(await readUntil('event: rsi.dream.finished'), true)
    assert.equal(await readUntil('event: rsi.rollback'), true)
    ac.abort()

    // 4. Local attachments readback (image + file + traversal guard + 404 + auth)
    // Minimal 1x1 PNG
    const pngBytes = Buffer.from(
      '89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000a49444154789c63000100000500010d0a2db40000000049454e44ae426082',
      'hex',
    )
    const imgRef = await srv.ctx.attachments.saveImage({ data: pngBytes, mediaType: 'image/png', name: 'dot.png' })
    const imgNoAuth = await fetch(`${srv.url}/api/attachments/${encodeURIComponent(imgRef.attachmentId)}`)
    assert.equal(imgNoAuth.status, 401)

    const imgRes = await fetch(`${srv.url}/api/attachments/${encodeURIComponent(imgRef.attachmentId)}`, {
      headers: authHeaders,
    })
    assert.equal(imgRes.status, 200)
    assert.equal(imgRes.headers.get('content-type'), 'image/png')
    assert.equal(imgRes.headers.get('access-control-allow-origin'), null)
    const imgBuf = Buffer.from(await imgRes.arrayBuffer())
    assert.deepEqual(imgBuf, pngBytes)

    const fileBytes = Buffer.from('hello walnut attachment', 'utf8')
    const fileRef = await srv.ctx.attachments.saveFile({ data: fileBytes, name: 'note.txt' })
    const fileRes = await fetch(`${srv.url}/api/attachments/${encodeURIComponent(fileRef.attachmentId)}`, {
      headers: authHeaders,
    })
    assert.equal(fileRes.status, 200)
    assert.match(fileRes.headers.get('content-type') || '', /^text\/plain/)
    assert.equal(await fileRes.text(), 'hello walnut attachment')

    const traversalRes = await fetch(`${srv.url}/api/attachments/${encodeURIComponent('../../etc/passwd')}`, {
      headers: authHeaders,
    })
    assert.equal(traversalRes.status, 400)

    const missingRes = await fetch(`${srv.url}/api/attachments/${encodeURIComponent(`sha256:${'0'.repeat(64)}`)}`, {
      headers: authHeaders,
    })
    assert.equal(missingRes.status, 404)
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Walnut HTTP Server: without API key stays unconfigured and rejects LLM writes with 412 MISSING_CREDENTIAL', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-nokey-test-'))
  const prevKey = process.env.DEEPSEEK_API_KEY
  delete process.env.DEEPSEEK_API_KEY

  let srv
  try {
    srv = await startWalnutServer({
      host: '127.0.0.1',
      port: 0,
      allowUnauthenticated: true,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    })

    assert.equal(srv.mode, 'unconfigured')
    assert.equal(srv.configured, false)

    const health = await fetch(`${srv.url}/api/health`).then((r) => r.json())
    assert.equal(health.ok, true)
    assert.equal(health.mode, 'unconfigured')
    assert.equal(health.configured, false)
    assert.deepEqual(health.availableModels, [])
    assert.equal(health.missingCredential?.code, 'MISSING_CREDENTIAL')

    const runtime = await fetch(`${srv.url}/api/runtime`).then((r) => r.json())
    assert.equal(runtime.mode, 'unconfigured')
    assert.equal(runtime.configured, false)
    assert.deepEqual(runtime.availableModels, [])
    const summaries0 = await fetch(`${srv.url}/api/summaries`).then((r) => r.json())
    assert.equal(summaries0.summaries.length, 0)
    const channelsPayload = await fetch(`${srv.url}/api/channels`).then((r) => r.json())
    assert.equal(channelsPayload.channels.length, 1)
    assert.equal(channelsPayload.channels[0].id, 'everything')

    // DSH model discovery hides routes with missing credential
    const discovered = await srv.ctx.llm.listModels('deepseek-official')
    assert.deepEqual(discovered, [])

    // Sending a chat message must fail hard with 412 MISSING_CREDENTIAL and NOT pollute history
    const sendRes = await fetch(`${srv.url}/api/channels/everything/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: '帮我查一下今天日程' }),
    })
    assert.equal(sendRes.status, 412)
    const sendBody = await sendRes.json()
    assert.equal(sendBody.ok, false)
    assert.equal(sendBody.code, 'MISSING_CREDENTIAL')

    const msgsAfter = (await fetch(`${srv.url}/api/channels/everything/messages`).then((r) => r.json())).messages
    assert.equal(msgsAfter.length, 0)

    // Dispatching a background task or triggering RSI dream must also fail with 412 MISSING_CREDENTIAL
    const taskRes = await fetch(`${srv.url}/api/tasks`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title: '测试任务', originMessage: '测试任务' }),
    })
    assert.equal(taskRes.status, 412)
    const taskBody = await taskRes.json()
    assert.equal(taskBody.code, 'MISSING_CREDENTIAL')

    const tasksAfter = (await fetch(`${srv.url}/api/tasks`).then((r) => r.json())).tasks
    assert.equal(tasksAfter.length, 0)

    const dreamRes = await fetch(`${srv.url}/api/rsi/dream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({}),
    })
    assert.equal(dreamRes.status, 412)
    const dreamBody = await dreamRes.json()
    assert.equal(dreamBody.code, 'MISSING_CREDENTIAL')
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
    if (prevKey !== undefined) process.env.DEEPSEEK_API_KEY = prevKey
    else delete process.env.DEEPSEEK_API_KEY
  }
})

test('Walnut HTTP Server: fails closed when WALNUT_API_TOKEN is missing unless allowUnauthenticated is set', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-failclosed-test-'))
  const prevToken = process.env.WALNUT_API_TOKEN
  delete process.env.WALNUT_API_TOKEN

  let srv
  try {
    await assert.rejects(
      () =>
        startWalnutServer({
          host: '127.0.0.1',
          port: 0,
          dbPath: join(dir, 'walnut.db'),
          sessionsDir: join(dir, 'sessions'),
        }),
      /WALNUT_API_TOKEN/,
    )

    await assert.rejects(
      () =>
        startWalnutServer({
          host: '127.0.0.1',
          port: 0,
          apiToken: '   ',
          dbPath: join(dir, 'walnut.db'),
          sessionsDir: join(dir, 'sessions'),
        }),
      /WALNUT_API_TOKEN/,
    )

    srv = await startWalnutServer({
      host: '127.0.0.1',
      port: 0,
      allowUnauthenticated: true,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    })
    const healthRes = await fetch(`${srv.url}/api/health`)
    assert.equal(healthRes.status, 200)
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
    if (prevToken !== undefined) process.env.WALNUT_API_TOKEN = prevToken
    else delete process.env.WALNUT_API_TOKEN
  }
})

test('Walnut HTTP Server: retired /api/tasks/:id/phone/confirm and /resume return 410 Gone instead of 500 bridge error', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-phone-410-test-'))
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    }))

    for (const action of ['confirm', 'resume']) {
      const res = await fetch(`${srv.url}/api/tasks/task-123/phone/${action}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ allow: true, note: 'via-http' }),
      })
      assert.equal(res.status, 410)
      const body = await res.json()
      assert.equal(body.ok, false)
      assert.equal(body.code, 'CONFIRM_CHANNEL_FORBIDDEN')
      assert.match(body.error, /进程内安全通道/)
      assert.equal(body.message, body.error)
    }
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('POST /api/channels/:id/stop cancels the active channel turn', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-stop-reply-test-'))
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    }))
    const channels = srv.ctx.walnut.channels
    const calls = []
    const idleAgent = { status: 'idle', cancel: (cause) => calls.push(cause) }
    channels.handles.set('everything', { agent: idleAgent, dispose: () => {} })

    // No running turn: returns stopped=false and never cancels.
    const idleRes = await fetch(`${srv.url}/api/channels/everything/stop`, { method: 'POST' })
    assert.equal(idleRes.status, 200)
    assert.deepEqual(await idleRes.json(), { ok: true, stopped: false })
    assert.equal(calls.length, 0)

    // Running turn: cancels with user cause and reports stopped=true once.
    const runningAgent = { status: 'running', cancel: (cause) => calls.push(cause) }
    channels.handles.set('everything', { agent: runningAgent, dispose: () => {} })
    channels.runningChannels.add('everything')
    const runningRes = await fetch(`${srv.url}/api/channels/everything/stop`, { method: 'POST' })
    assert.equal(runningRes.status, 200)
    assert.deepEqual(await runningRes.json(), { ok: true, stopped: true })
    assert.deepEqual(calls, [{ kind: 'user' }])
    assert.equal(channels.getRunningChannelIds().includes('everything'), false)

    runningAgent.status = 'idle'
    const againRes = await fetch(`${srv.url}/api/channels/everything/stop`, { method: 'POST' })
    assert.deepEqual(await againRes.json(), { ok: true, stopped: false })
    assert.equal(calls.length, 1)
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})
