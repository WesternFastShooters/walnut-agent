import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { EventEmitter } from 'node:events'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { createWalnutRuntime, EVERYTHING_CHANNEL_ID } from '../src/index.mjs'
import { acceptWebSocket } from '../src/mini-ws.mjs'
import {
  DoubaoRealtimeClient,
  describeDoubaoError,
  resolveDoubaoConfig,
} from '../src/doubao-realtime.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

function wait(ms = 20) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

test('DoubaoRealtimeClient: session.create, 20ms PCM packets, text insertion, proactive text and tool calls', async () => {
  const resolved = resolveDoubaoConfig({
    env: { DOUBAO_API_KEY: 'db-key', WALNUT_DOUBAO_MODEL: '1.3.0.0' },
  })
  assert.equal(resolved.apiKey, 'db-key')
  assert.equal(resolved.model, '1.3.0.0')
  assert.match(describeDoubaoError('45000030'), /开通管理/)
  assert.match(describeDoubaoError('403', 'Forbidden'), /API Key 无效/)

  const received = []
  let serverWs = null
  let toolNext = false
  let dispatchNext = false
  let authHeader = ''
  const server = http.createServer()
  server.on('upgrade', (req, socket, head) => {
    authHeader = req.headers['x-api-key'] ?? ''
    serverWs = acceptWebSocket(req, socket, head, () => (
      authHeader === 'db-key' ? { ok: true } : { ok: false, status: 403, error: '{"error":{"code":"45000030","message":"requested resource not granted"}}' }
    ))
    serverWs.on('message', (data, info) => {
      if (info?.binary) return
      const msg = JSON.parse(String(data))
      received.push(msg)
      if (msg.type === 'session.create') {
        serverWs.send(JSON.stringify({ type: 'session.created', session: { id: 'db-session-1' } }))
      } else if (msg.type === 'input_audio_buffer.commit') {
        serverWs.send(JSON.stringify({ type: 'input_audio_buffer.committed' }))
        // 服务端自己决定是否开口；这里模拟主动回复
        const rid = `r-${received.length}`
        serverWs.send(JSON.stringify({ type: 'response.created', response: { id: rid } }))
        if (toolNext) {
          toolNext = false
          // 豆包真实协议：工具调用放在 items 数组里，没有顶层 name/call_id/arguments
          serverWs.send(JSON.stringify({
            type: 'response.function_call_arguments.done',
            items: [{ call_id: 'call-db-1', name: 'get_current_time', arguments: '{}' }],
          }))
          serverWs.send(JSON.stringify({
            type: 'response.done',
            response: { id: rid, output: [{ type: 'function_call', call_id: 'call-db-1', name: 'get_current_time', arguments: '{}' }] },
          }))
        } else if (dispatchNext) {
          dispatchNext = false
          serverWs.send(JSON.stringify({
            type: 'response.function_call_arguments.done',
            items: [{ call_id: 'call-db-2', name: 'task_dispatch', arguments: '{"title":"查蓝精灵","brief":"查证成分"}' }],
          }))
          // 故意不发 response.done：工具调用也要立即执行
        } else {
          serverWs.send(JSON.stringify({ type: 'response.output_text.delta', delta: '可以，' }))
          serverWs.send(JSON.stringify({ type: 'response.output_text.done', text: '可以，先问清楚费用。' }))
          serverWs.send(JSON.stringify({ type: 'response.done', response: { id: rid } }))
        }
      } else if (msg.type === 'session.close') {
        serverWs.send(JSON.stringify({ type: 'session.closed' }))
      }
    })
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  const port = server.address().port
  const toolCalls = []
  const client = new DoubaoRealtimeClient({
    apiKey: 'db-key',
    url: `ws://127.0.0.1:${port}/api/v3/realtime`,
    instructions: '你是随身老爷爷',
    tools: [{ type: 'function', name: 'get_current_time', parameters: { type: 'object', properties: {} } }],
    connectTimeoutMs: 4000,
    onToolCall: async (call) => {
      toolCalls.push(call)
      return { ok: true, local: '12:00' }
    },
  })
  const responses = []
  const started = []
  client.on('response', (r) => responses.push(r))
  client.on('response-started', (r) => started.push(r))
  try {
    await client.connect()
    assert.equal(client.ready, true)
    assert.equal(authHeader, 'db-key')
    assert.equal(client.sessionId, 'db-session-1')
    const create = received.find((m) => m.type === 'session.create')
    assert.ok(create)
    assert.equal(create.session.model, '1.3.0.0')
    assert.equal(create.session.audio.input.format.rate, 16000)
    assert.equal(create.session.audio.output.format.rate, 24000)
    assert.equal(create.session.tools.length, 1)

    // 960 字节帧会被切成 640 字节的 20ms 包，余量留到下一帧
    assert.equal(client.appendAudioBuffer(Buffer.alloc(960, 1)), true)
    await wait(20)
    let appends = received.filter((m) => m.type === 'input_audio_buffer.append')
    assert.equal(appends.length, 1)
    assert.equal(Buffer.from(appends[0].audio, 'base64').length, 640)
    assert.equal(client.appendAudioBuffer(Buffer.alloc(960, 2)), true)
    await wait(20)
    appends = received.filter((m) => m.type === 'input_audio_buffer.append')
    assert.equal(appends.length, 3)
    assert.equal(Buffer.from(appends[2].audio, 'base64').length, 640)

    // 文本写入使用 items 数组；createResponse 不发送协议里不存在的 response.create
    assert.equal(client.insertText('user', '你好'), true)
    assert.equal(client.createResponse({ trigger: 'typed' }), true)
    await wait(20)
    const item = received.find((m) => m.type === 'conversation.item.create')
    assert.equal(item.items[0].role, 'user')
    assert.equal(item.items[0].content[0].text, '你好')
    assert.equal(received.some((m) => m.type === 'response.create'), false)

    // 成对历史上下文：用于把普通聊天模型的文字问答同步给实时语音
    assert.equal(client.insertHistoryPair('我住在柳州', '好的，柳州。'), true)
    await wait(20)
    const history = received.filter((m) => m.type === 'conversation.item.create').at(-1)
    assert.equal(history.items.length, 2)
    assert.equal(history.items[0].role, 'user')
    assert.equal(history.items[0].content[0].text, '我住在柳州')
    assert.equal(history.items[1].role, 'assistant')
    assert.equal(history.items[1].content[0].text, '好的，柳州。')

    // 音频分段提交后服务端主动回复文字
    assert.equal(client.commitAudio(), true)
    await wait(50)
    assert.equal(received.filter((m) => m.type === 'input_audio_buffer.commit').length, 1)
    assert.equal(started.at(-1).trigger, 'typed')
    assert.equal(responses.at(-1).text, '可以，先问清楚费用。')
    assert.equal(responses.at(-1).trigger, 'typed')

    // 工具调用：按豆包协议用 role=tool + call_id 回传
    toolNext = true
    assert.equal(client.createResponse({ trigger: 'ambient_proactive' }), true)
    client.commitAudio()
    await wait(80)
    assert.equal(toolCalls.length, 1)
    assert.equal(toolCalls[0].name, 'get_current_time')
    assert.deepEqual(toolCalls[0].arguments, {})
    const toolOut = received.find((m) => m.type === 'conversation.item.create' && m.items?.[0]?.role === 'tool')
    assert.ok(toolOut)
    assert.equal(toolOut.items[0].call_id, 'call-db-1')
    assert.match(toolOut.items[0].content[0].text, /12:00/)

    // items 数组里的 task_dispatch 参数要完整传给业务层，并用原 call_id 回传结果
    dispatchNext = true
    client.commitAudio()
    await wait(80)
    assert.equal(toolCalls.length, 2)
    assert.equal(toolCalls[1].name, 'task_dispatch')
    assert.equal(toolCalls[1].call_id, 'call-db-2')
    assert.deepEqual(toolCalls[1].arguments, { title: '查蓝精灵', brief: '查证成分' })
    const dispatchOut = received.find((m) => m.type === 'conversation.item.create' && m.items?.[0]?.call_id === 'call-db-2')
    assert.ok(dispatchOut)
    assert.equal(dispatchOut.items[0].role, 'tool')
    const newResponseCreate = received.filter((m) => m.type === 'response.create')
    assert.equal(newResponseCreate.length, 0)
  } finally {
    client.close()
    await new Promise((r) => server.close(() => r()))
  }
})

test('DoubaoRealtimeClient: delivers text at output_text.done without waiting for response.done', async () => {
  const server = http.createServer()
  let serverWs = null
  let finishLater = null
  server.on('upgrade', (req, socket, head) => {
    serverWs = acceptWebSocket(req, socket, head, () => ({ ok: true }))
    serverWs.on('message', (data, info) => {
      if (info?.binary) return
      const msg = JSON.parse(String(data))
      if (msg.type === 'session.create') {
        serverWs.send(JSON.stringify({ type: 'session.created', session: { id: 'db-session-3' } }))
      } else if (msg.type === 'input_audio_buffer.commit') {
        serverWs.send(JSON.stringify({ type: 'response.created', question_id: 'q-2' }))
        serverWs.send(JSON.stringify({ type: 'response.output_text.done', response_id: 'r-early', text: '快说重点。' }))
        finishLater = () => serverWs.send(JSON.stringify({ type: 'response.done', response_id: 'r-early' }))
      } else if (msg.type === 'session.close') {
        serverWs.send(JSON.stringify({ type: 'session.closed' }))
      }
    })
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  const port = server.address().port
  const client = new DoubaoRealtimeClient({
    apiKey: 'db-key',
    url: `ws://127.0.0.1:${port}/api/v3/realtime`,
    connectTimeoutMs: 4000,
  })
  const responses = []
  client.on('response', (r) => responses.push(r))
  try {
    await client.connect()
    client.commitAudio()
    await wait(60)
    assert.equal(responses.length, 1)
    assert.equal(responses[0].text, '快说重点。')
    assert.equal(responses[0].responseId, 'r-early')
    finishLater?.()
    await wait(60)
    assert.equal(responses.length, 1, 'response.done 不应重复交付')
  } finally {
    client.close()
    await new Promise((r) => server.close(() => r()))
  }
})

test('DoubaoRealtimeClient: canceled response keeps partial text and ignores late deltas', async () => {
  const server = http.createServer()
  let serverWs = null
  server.on('upgrade', (req, socket, head) => {
    serverWs = acceptWebSocket(req, socket, head, () => ({ ok: true }))
    serverWs.on('message', (data, info) => {
      if (info?.binary) return
      const msg = JSON.parse(String(data))
      if (msg.type === 'session.create') {
        serverWs.send(JSON.stringify({ type: 'session.created', session: { id: 'db-session-2' } }))
      } else if (msg.type === 'input_audio_buffer.commit') {
        serverWs.send(JSON.stringify({ type: 'response.created', question_id: 'q-1' }))
        serverWs.send(JSON.stringify({ type: 'response.output_text.delta', response_id: 'r-cancel', delta: '少喝点，' }))
        serverWs.send(JSON.stringify({ type: 'response.canceled', response_id: 'r-cancel' }))
        // 取消后迟到的 delta/done 不应再生成幽灵回复
        serverWs.send(JSON.stringify({ type: 'response.output_text.delta', response_id: 'r-cancel', delta: '迟到内容' }))
        serverWs.send(JSON.stringify({ type: 'response.output_text.done', response_id: 'r-cancel', text: '迟到内容' }))
        serverWs.send(JSON.stringify({ type: 'response.done', response_id: 'r-cancel' }))
      } else if (msg.type === 'session.close') {
        serverWs.send(JSON.stringify({ type: 'session.closed' }))
      }
    })
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  const port = server.address().port
  const client = new DoubaoRealtimeClient({
    apiKey: 'db-key',
    url: `ws://127.0.0.1:${port}/api/v3/realtime`,
    connectTimeoutMs: 4000,
  })
  const responses = []
  const started = []
  client.on('response', (r) => responses.push(r))
  client.on('response-started', (r) => started.push(r))
  try {
    await client.connect()
    client.commitAudio()
    await wait(80)
    assert.equal(started.length, 1)
    assert.equal(responses.length, 1)
    assert.equal(responses[0].text, '少喝点，')
    assert.equal(responses[0].responseId, 'r-cancel')
  } finally {
    client.close()
    await new Promise((r) => server.close(() => r()))
  }
})

test('DoubaoRealtimeClient: handshake 45000030 is reported with an actionable message', async () => {
  const server = http.createServer()
  server.on('upgrade', (req, socket, head) => {
    acceptWebSocket(req, socket, head, () => ({ ok: false, status: 403, error: '{"error":{"code":"45000030","message":"requested resource not granted"}}' }))
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  const port = server.address().port
  const result = await DoubaoRealtimeClient.testConnection({
    apiKey: 'db-bad',
    url: `ws://127.0.0.1:${port}/api/v3/realtime`,
  }, { timeoutMs: 3000 })
  await new Promise((r) => server.close(() => r()))
  assert.equal(result.ok, false)
  assert.equal(result.code, '45000030')
  assert.match(result.error, /开通管理/)
})

function makeFakeDoubao(records = {}) {
  const client = new EventEmitter()
  client.ready = false
  client.proactiveResponses = true
  client.requiresAudioCommit = true
  client.records = {
    inserted: [],
    responses: [],
    cancels: 0,
    audio: [],
    commits: 0,
    sessions: [],
  }
  client.connect = async () => {
    client.ready = true
    client.records.sessions.push(client.sessionOptions)
    return true
  }
  client.insertText = (role, text) => {
    client.records.inserted.push({ role, text })
    return true
  }
  client.createResponse = (opts = {}) => {
    client.records.responses.push(opts)
    return true
  }
  client.cancelCurrentResponse = () => {
    client.records.cancels += 1
    return true
  }
  client.appendAudioBuffer = (buf) => {
    client.records.audio.push(Buffer.from(buf))
    return true
  }
  client.commitAudio = () => {
    client.records.commits += 1
    return true
  }
  client.close = () => {
    client.ready = false
  }
  return client
}

test('Social agent with Doubao: streams audio, commits segments without response.create, and saves proactive cue', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-doubao-social-'))
  let ctx
  try {
    let fake = null
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      events: { debounceMs: 0 },
      ambient: { mode: 'passive', maxWindowMs: 0 },
      agentOptions: { provider: 'mock', model: 'mock-v1' },
      social: {
        provider: 'doubao',
        doubao: { apiKey: 'db-test-key' },
        env: {},
        config: { cueCooldownMs: 0, continuousChunkMs: 1500, activeChunkMs: 1000, minTurnSpeechMs: 250 },
        doubaoClientFactory: (opts) => {
          fake = makeFakeDoubao()
          fake.sessionOptions = opts
          return fake
        },
      },
    })
    const social = ctx.walnut.social
    assert.equal(social.getStatus().realtimeProvider, 'doubao')
    assert.equal(social.getStatus().doubaoConfigured, true)
    assert.equal(social.getStatus().realtimeConfigured, true)
    ctx.walnut.store.setConsent('qwen_audio_upload', 1, true)

    social.updateDoubaoConfig({ apiKey: '' })
    const noKey = await social.setMode('tactical')
    assert.equal(noKey.ok, false)
    assert.equal(noKey.code, 'DOUBAO_KEY_MISSING')
    social.updateDoubaoConfig({ apiKey: 'db-test-key' })

    const ok = await social.setMode('tactical')
    assert.equal(ok.ok, true)
    assert.equal(social.getStatus().qwenConnection, 'connected')
    assert.ok(fake)
    assert.equal(fake.sessionOptions.provider, 'doubao')
    assert.equal(fake.sessionOptions.model, '1.3.0.0')
    assert.equal(fake.sessionOptions.turnDetection, undefined, '豆包不发送 turnDetection')
    assert.ok(fake.sessionOptions.tools.some((t) => t.name === 'task_dispatch' || t.function?.name === 'task_dispatch'))

    // 30ms 非静音 PCM 帧：连续说满 2s 后提交一段音频，但不发送 response.create
    const loud = Buffer.alloc(960)
    for (let i = 0; i + 1 < loud.length; i += 2) loud.writeInt16LE(i % 4 === 0 ? 12000 : -12000, i)
    for (let i = 0; i < 66; i += 1) social.forwardDebugAudioForTest(loud)
    await wait(20)
    assert.equal(fake.records.commits, 0, '短句在 2s 内不会被切断')
    social.forwardDebugAudioForTest(loud)
    social.forwardDebugAudioForTest(loud)
    await wait(20)
    assert.equal(fake.records.commits, 1)
    assert.equal(fake.records.responses.length, 0)
    assert.equal(fake.records.audio.length, 68)

    // 上一条回复还在生成（response.done 迟迟不到）时，连续说话仍按 2s 分段提交
    const commitsBefore = fake.records.commits
    fake.emit('response-started', { trigger: 'ambient_proactive' })
    for (let i = 0; i < 200; i += 1) social.forwardDebugAudioForTest(loud)
    await wait(20)
    assert.ok(fake.records.commits - commitsBefore >= 3, `expected >=3 commits during long reply, got ${fake.records.commits - commitsBefore}`)
    assert.equal(fake.records.responses.length, 0)

    // 服务端主动开口
    fake.emit('response', { trigger: 'ambient_proactive', text: '先别急着喝，问清楚这是什么。', toolFollowup: false, toolCalls: [] })
    await wait(30)
    const cues = ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID).filter((m) => m.meta?.agentKind === 'ambient.cue')
    assert.equal(cues.length, 1)
    assert.equal(cues[0].meta.source, 'doubao_realtime')
    assert.equal(cues[0].meta.triggerReason, 'proactive')
    assert.equal(cues[0].meta.model, '1.3.0.0')
  } finally {
    if (ctx) await ctx.dispose?.()
    rmSync(dir, { recursive: true, force: true })
  }
})
