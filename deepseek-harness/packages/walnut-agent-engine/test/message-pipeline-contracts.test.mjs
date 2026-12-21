import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { EVERYTHING_CHANNEL_ID } from '../src/index.mjs'
import { startWalnutServer } from '../src/server.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

class ContractAdapter extends LlmAdapter {
  constructor(onStream = null) {
    super()
    this.onStream = onStream
    this.streamCalls = 0
    this.seenMessages = []
  }

  async resolveModel(provider, model) {
    return {
      provider,
      id: model,
      name: model,
      context: { contextWindow: 128_000 },
      defaultMaxTokens: 4096,
    }
  }

  async *stream(options) {
    const purpose = String(options.purpose ?? '')
    if (purpose === 'rsi' || purpose.startsWith('rsi-')) {
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, text: '{}' }
      yield { type: 'block-end', index: 0, block: { type: 'text', text: '{}' } }
      yield { type: 'usage', usage: { inputTokens: 0, outputTokens: 0 } }
      yield { type: 'finish', reason: { kind: 'stop' } }
      return
    }
    if (options.messages?.[0]?.source?.kind !== 'system-prompt') {
      const text = '{"action":"ignore"}'
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, text }
      yield { type: 'block-end', index: 0, block: { type: 'text', text } }
      yield { type: 'usage', usage: { inputTokens: 0, outputTokens: 0 } }
      yield { type: 'finish', reason: { kind: 'stop' } }
      return
    }
    this.streamCalls++
    this.seenMessages.push(options.messages ?? [])
    if (this.onStream) {
      const result = await this.onStream(options, this.streamCalls)
      if (result?.error) throw result.error
      const reply = result?.reply ?? 'ok'
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, text: reply }
      yield { type: 'block-end', index: 0, block: { type: 'text', text: reply } }
      yield { type: 'usage', usage: { inputTokens: 10, outputTokens: 5 } }
      yield { type: 'finish', reason: { kind: 'stop' } }
      return
    }
    yield { type: 'block-start', index: 0, blockType: 'text' }
    yield { type: 'text-delta', index: 0, text: 'pong' }
    yield { type: 'block-end', index: 0, block: { type: 'text', text: 'pong' } }
    yield { type: 'usage', usage: { inputTokens: 10, outputTokens: 5 } }
    yield { type: 'finish', reason: { kind: 'stop' } }
  }
}

async function openSseReader(baseUrl) {
  const controller = new AbortController()
  const res = await fetch(`${baseUrl}/api/events`, { signal: controller.signal })
  assert.equal(res.status, 200)
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  const events = []
  const waiters = []

  const pump = (async () => {
    let buffer = ''
    try {
      while (true) {
        const { done, value } = await reader.read()
        if (done) break
        buffer += decoder.decode(value, { stream: true })
        const frames = buffer.split('\n\n')
        buffer = frames.pop() ?? ''
        for (const frame of frames) {
          let event = 'message'
          const dataLines = []
          for (const line of frame.split('\n')) {
            if (line.startsWith('event:')) event = line.slice(6).trim()
            else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim())
          }
          if (dataLines.length === 0) continue
          let payload = dataLines.join('\n')
          try {
            payload = JSON.parse(payload)
          } catch {
            // keep raw
          }
          const item = { event, payload }
          events.push(item)
          for (let i = waiters.length - 1; i >= 0; i--) {
            if (waiters[i].pred(item)) {
              const w = waiters.splice(i, 1)[0]
              w.resolve(item)
            }
          }
        }
      }
    } catch {
      // closed via abort
    }
  })()

  return {
    events,
    waitFor(pred, timeoutMs = 4000) {
      const existing = events.find(pred)
      if (existing) return Promise.resolve(existing)
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error('SSE waitFor timeout')), timeoutMs)
        waiters.push({
          pred,
          resolve: (v) => {
            clearTimeout(timer)
            resolve(v)
          },
        })
      })
    },
    async close() {
      controller.abort()
      await pump.catch(() => {})
    },
  }
}

test('POST /api/channels/:id/messages deduplicates concurrent and sequential clientMessageId retries', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-idem-'))
  let releaseStream
  const streamGate = new Promise((r) => { releaseStream = r })
  const adapter = new ContractAdapter(async () => {
    await streamGate
    return { reply: 'once' }
  })
  const srv = await startWalnutServer(withMockLlmServerOptions({
    host: '127.0.0.1',
    port: 0,
    workspace: dir,
    dbPath: join(dir, 'walnut.db'),
    sessionsDir: join(dir, 'sessions'),
    llmAdapter: adapter,
    enableProactive: false,
    enablePhoneServer: false,
  }))
  const sse = await openSseReader(srv.url)
  try {
    const body = JSON.stringify({
      text: '同一条重试消息',
      mode: 'followup',
      clientMessageId: 'cm-concurrent-1',
    })
    const [r1, r2] = await Promise.all([
      fetch(`${srv.url}/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body,
      }),
      fetch(`${srv.url}/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body,
      }),
    ])
    assert.ok(r1.status === 200 || r1.status === 202, `unexpected status ${r1.status}`)
    assert.ok(r2.status === 200 || r2.status === 202, `unexpected status ${r2.status}`)
    const j1 = await r1.json()
    const j2 = await r2.json()
    assert.equal(j1.userMessage.id, j2.userMessage.id)
    assert.equal(j1.deduplicated || j2.deduplicated, true)

    releaseStream()
    await sse.waitFor((e) => e.event === 'channel.turn' && e.payload.status === 'idle')

    const r3 = await fetch(`${srv.url}/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body,
    })
    assert.ok(r3.status === 200 || r3.status === 202, `unexpected status ${r3.status}`)
    const j3 = await r3.json()
    assert.equal(j3.deduplicated, true)
    assert.equal(j3.userMessage.id, j1.userMessage.id)

    const userMsgs = srv.ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID, { limit: 50 }).filter((m) => m.role === 'user')
    assert.equal(userMsgs.length, 1)
    assert.equal(adapter.streamCalls, 1)
  } finally {
    await sse.close()
    await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('ChannelManager.ensureAgent coalesces concurrent calls into a single session and listener binding', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-singleflight-'))
  const adapter = new ContractAdapter()
  const srv = await startWalnutServer(withMockLlmServerOptions({
    host: '127.0.0.1',
    port: 0,
    workspace: dir,
    dbPath: join(dir, 'walnut.db'),
    sessionsDir: join(dir, 'sessions'),
    llmAdapter: adapter,
    enableProactive: false,
    enablePhoneServer: false,
  }))
  try {
    const agents = await Promise.all([
      srv.ctx.walnut.channels.ensureAgent(EVERYTHING_CHANNEL_ID),
      srv.ctx.walnut.channels.ensureAgent(EVERYTHING_CHANNEL_ID),
      srv.ctx.walnut.channels.ensureAgent(EVERYTHING_CHANNEL_ID),
    ])
    assert.strictEqual(agents[0], agents[1])
    assert.strictEqual(agents[1], agents[2])

    const turnEvents = []
    srv.ctx.on('walnut/channel-turn', (p) => turnEvents.push(p))
    await srv.ctx.walnut.channels.send(EVERYTHING_CHANNEL_ID, 'hello', { mode: 'followup' })
    const deadline = Date.now() + 3000
    while (!turnEvents.some((e) => e.status === 'idle') && Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 20))
    }
    assert.equal(turnEvents.filter((e) => e.status === 'running').length, 1)
    assert.equal(turnEvents.filter((e) => e.status === 'idle').length, 1)
  } finally {
    await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Attachment save failure fails closed with 422 ATTACHMENT_SAVE_FAILED without persisting user message', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-att-fail-'))
  const wsDir = join(dir, 'ws')
  mkdirSync(wsDir, { recursive: true })
  writeFileSync(join(wsDir, 'attachments'), 'not-a-directory')

  const srv = await startWalnutServer(withMockLlmServerOptions({
    host: '127.0.0.1',
    port: 0,
    workspace: wsDir,
    dbPath: join(dir, 'walnut.db'),
    sessionsDir: join(dir, 'sessions'),
    llmAdapter: new ContractAdapter(),
    enableProactive: false,
    enablePhoneServer: false,
  }))
  try {
    const res = await fetch(`${srv.url}/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        text: '看这张图',
        mode: 'followup',
        segments: [
          { type: 'image', name: 'bad.png', mimeType: 'image/png', dataBase64: Buffer.from('png').toString('base64') },
        ],
      }),
    })
    assert.equal(res.status, 422)
    const errJson = await res.json()
    assert.equal(errJson.code, 'ATTACHMENT_SAVE_FAILED')
    assert.equal(srv.ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID, { limit: 50 }).length, 0)

    const okRes = await fetch(`${srv.url}/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        text: '仅元信息引用',
        mode: 'followup',
        segments: [{ type: 'image', name: 'ref.png', uri: 'file:///ref.png' }],
      }),
    })
    assert.ok(okRes.status === 200 || okRes.status === 202, `unexpected okRes status ${okRes.status}`)
  } finally {
    await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Synchronous dispatch failure rolls back persisted SQLite user message and running state', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rollback-'))
  const srv = await startWalnutServer(withMockLlmServerOptions({
    host: '127.0.0.1',
    port: 0,
    workspace: dir,
    dbPath: join(dir, 'walnut.db'),
    sessionsDir: join(dir, 'sessions'),
    llmAdapter: new ContractAdapter(),
    enableProactive: false,
    enablePhoneServer: false,
  }))
  try {
    const agent = await srv.ctx.walnut.channels.ensureAgent(EVERYTHING_CHANNEL_ID)
    agent.followup = () => { throw new Error('sync dispatch failure') }
    agent.steer = () => { throw new Error('sync dispatch failure') }
    agent.inject = () => { throw new Error('sync dispatch failure') }

    const res = await fetch(`${srv.url}/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        text: '不应该留在数据库里',
        mode: 'followup',
        clientMessageId: 'cm-rollback-1',
      }),
    })
    assert.equal(res.status, 500)
    assert.equal(srv.ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID, { limit: 50 }).length, 0)
    assert.equal(srv.ctx.walnut.store.getMessageByClientId(EVERYTHING_CHANNEL_ID, 'cm-rollback-1'), null)
    assert.deepEqual(srv.ctx.walnut.channels.getRunningChannelIds(), [])
  } finally {
    await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('channel.turn SSE, bootstrap.runningChannels, and turn-error exclusion from DSH session seed', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-turn-lifecycle-'))
  let releaseStream
  const streamGate = new Promise((r) => { releaseStream = r })
  const adapter = new ContractAdapter(async () => {
    await streamGate
    return { reply: '完成' }
  })
  let srv = await startWalnutServer(withMockLlmServerOptions({
    host: '127.0.0.1',
    port: 0,
    workspace: dir,
    dbPath: join(dir, 'walnut.db'),
    sessionsDir: join(dir, 'sessions'),
    llmAdapter: adapter,
    enableProactive: false,
    enablePhoneServer: false,
  }))
  let sse = await openSseReader(srv.url)
  try {
    const sendRes = await fetch(`${srv.url}/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: '触发长轮次', mode: 'followup' }),
    })
    assert.ok(sendRes.status === 200 || sendRes.status === 202, `unexpected sendRes status ${sendRes.status}`)

    await sse.waitFor((e) => e.event === 'channel.turn' && e.payload.channelId === EVERYTHING_CHANNEL_ID && e.payload.status === 'running')

    const bootDuring = await fetch(`${srv.url}/api/channels`).then((r) => r.json())
    assert.deepEqual(bootDuring.runningChannels, [EVERYTHING_CHANNEL_ID])

    releaseStream()
    await sse.waitFor((e) => e.event === 'channel.turn' && e.payload.channelId === EVERYTHING_CHANNEL_ID && e.payload.status === 'idle')

    const bootAfter = await fetch(`${srv.url}/api/channels`).then((r) => r.json())
    assert.deepEqual(bootAfter.runningChannels, [])

    // Seed old dropped turns + retained turn + turn-error so cutWindow cuts into a fresh DSH seed
    const baseTime = Date.now() - 3_600_000
    const recentTime = Date.now() - 1000
    srv.ctx.walnut.store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'user',
      content: '这是一条较长的早期对话历史内容用于凑足滑窗切分所需的头部消息数量与令牌总量，确保滑窗能够跨过话题分界点并切掉这部分旧历史',
      createdAt: baseTime,
    })
    srv.ctx.walnut.store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'assistant',
      content: '这是早期对话的助手回答内容用来配合滑窗从自然话题边界位置切掉前面的对话历史，这样新的会话窗口只会保留后面的正常轮次',
      createdAt: baseTime + 1000,
    })
    srv.ctx.walnut.store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'user',
      content: '需要保留的正常提问',
      createdAt: recentTime,
    })
    srv.ctx.walnut.store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'assistant',
      content: '需要保留的正常回答',
      createdAt: recentTime + 100,
    })
    srv.ctx.walnut.store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'assistant',
      content: '本轮模型请求出错（不应该喂回给 DSH 上下文）',
      meta: { delivery: 'turn-error', error: { message: 'boom' } },
      createdAt: recentTime + 200,
    })

    srv.ctx.walnut.channels.lowWatermarkTokens = 80
    srv.ctx.walnut.channels.topicGapMs = 60_000
    const cutRes = await srv.ctx.walnut.channels.cutWindow(EVERYTHING_CHANNEL_ID, { reason: 'test', force: true })
    assert.equal(cutRes.cut, true)

    await sse.close()
    await srv.close()

    const adapter2 = new ContractAdapter()
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      workspace: dir,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      llmAdapter: adapter2,
      enableProactive: false,
      enablePhoneServer: false,
    }))
    sse = await openSseReader(srv.url)

    await fetch(`${srv.url}/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: '重启后新提问', mode: 'followup' }),
    })
    await sse.waitFor((e) => e.event === 'channel.turn' && e.payload.status === 'idle')

    assert.ok(adapter2.seenMessages.length >= 1)
    const serialized = JSON.stringify(adapter2.seenMessages[adapter2.seenMessages.length - 1])
    assert.equal(serialized.includes('不应该喂回给 DSH 上下文'), false)
    assert.equal(serialized.includes('需要保留的正常提问'), true)
    assert.equal(serialized.includes('重启后新提问'), true)
  } finally {
    await sse.close().catch(() => {})
    await srv.close().catch(() => {})
    rmSync(dir, { recursive: true, force: true })
  }
})
