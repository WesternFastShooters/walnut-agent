import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { EventEmitter } from 'node:events'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { createWalnutRuntime, EVERYTHING_CHANNEL_ID } from '../src/index.mjs'
import { startWalnutServer } from '../src/server.mjs'
import { acceptWebSocket, connectWebSocket } from '../src/mini-ws.mjs'
import {
  QwenRealtimeClient,
  buildQwenRealtimeUrl,
  resolveQwenConfig,
} from '../src/qwen-realtime.mjs'
import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

class FlagAdapter extends LlmAdapter {
  constructor(onCall) { super(); this.onCall = onCall }
  async resolveModel(provider, model) { return { provider, id: model, name: model, context: { contextWindow: 1000 }, defaultMaxTokens: 100 } }
  async *stream() { this.onCall(); yield { type: 'finish', reason: { kind: 'stop' } } }
}

function wait(ms = 20) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

function makeFakeQwen(records = {}) {
  const client = new EventEmitter()
  client.ready = false
  client.records = {
    inserted: [],
    responses: [],
    cancels: 0,
    audio: [],
    sessions: [],
    commits: 0,
    historyPairs: [],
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
  client.insertHistoryPair = (userText, assistantText) => {
    client.records.historyPairs.push({ userText, assistantText })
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

test('QwenRealtimeClient: builds business-space URL, session.update has no-interrupt semantic_vad, streams PCM, text and function calls', async () => {
  assert.equal(
    buildQwenRealtimeUrl({ region: 'beijing', workspaceId: 'ws-demo', model: 'qwen3.8-omni-flash-realtime' }),
    'wss://ws-demo.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen3.8-omni-flash-realtime',
  )
  assert.match(
    buildQwenRealtimeUrl({ region: 'singapore', workspaceId: 'ws-demo' }),
    /^wss:\/\/ws-demo\.ap-southeast-1\.maas\.aliyuncs\.com\/api-ws\/v1\/realtime\?model=/,
  )
  assert.throws(() => buildQwenRealtimeUrl({ workspaceId: '' }), /业务空间/)
  const resolved = resolveQwenConfig({
    env: { QWEN_API_KEY: 'k-test', WALNUT_QWEN_WORKSPACE_ID: 'ws-env', WALNUT_QWEN_REGION: 'singapore' },
  })
  assert.equal(resolved.apiKey, 'k-test')
  assert.equal(resolved.region, 'singapore')
  assert.equal(resolved.workspaceId, 'ws-env')

  const received = []
  let serverWs = null
  let forceToolNext = false
  const server = http.createServer()
  server.on('upgrade', (req, socket, head) => {
    const url = new URL(req.url, 'http://127.0.0.1')
    serverWs = acceptWebSocket(req, socket, head, (request) => {
      if (request.headers.authorization !== 'Bearer k-test') return { ok: false, status: 401, error: 'unauthorized' }
      return { ok: true }
    })
    serverWs.on('message', (data, info) => {
      if (info?.binary) return
      const msg = JSON.parse(String(data))
      received.push(msg)
      if (msg.type === 'session.update') {
        serverWs.send(JSON.stringify({ type: 'session.created', session: { id: 'sess-1' } }))
        serverWs.send(JSON.stringify({ type: 'session.updated', session: { id: 'sess-1' } }))
      } else if (msg.type === 'response.create') {
        if (forceToolNext) {
          forceToolNext = false
          const rid = `r-${received.length}`
          serverWs.send(JSON.stringify({ type: 'response.created', response: { id: rid } }))
          serverWs.send(JSON.stringify({
            type: 'response.output_item.added',
            item: { type: 'function_call', call_id: 'call-1', name: 'get_current_time' },
          }))
          serverWs.send(JSON.stringify({
            type: 'response.function_call_arguments.done',
            call_id: 'call-1',
            name: 'get_current_time',
            arguments: '{}',
          }))
          serverWs.send(JSON.stringify({
            type: 'response.done',
            response: { id: rid, output: [{ type: 'function_call', call_id: 'call-1', name: 'get_current_time', arguments: '{}' }] },
          }))
          return
        }
        const rid = `r-${received.length}`
        serverWs.send(JSON.stringify({ type: 'response.created', response: { id: rid } }))
        serverWs.send(JSON.stringify({ type: 'response.text.delta', delta: '别急，' }))
        serverWs.send(JSON.stringify({ type: 'response.text.delta', delta: '先问清费用。' }))
        serverWs.send(JSON.stringify({ type: 'response.text.done', text: '别急，先问清费用。' }))
        serverWs.send(JSON.stringify({
          type: 'response.done',
          response: { id: rid, output: [{ type: 'message' }] },
        }))
      }
    })
    void url
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  const port = server.address().port
  const toolCalls = []
  const client = new QwenRealtimeClient({
    apiKey: 'k-test',
    workspaceId: 'ws-demo',
    url: `ws://127.0.0.1:${port}/api-ws/v1/realtime?model=qwen3.8-omni-flash-realtime`,
    instructions: '你是随身老爷爷',
    tools: [{ type: 'function', function: { name: 'get_current_time', parameters: { type: 'object', properties: {} } } }],
    connectTimeoutMs: 4000,
    onToolCall: async (call) => {
      toolCalls.push(call)
      return { ok: true, local: '12:00' }
    },
  })
  const responses = []
  client.on('response', (r) => responses.push(r))
  try {
    await client.connect()
    assert.equal(client.ready, true)
    const upd = received.find((m) => m.type === 'session.update')
    assert.ok(upd)
    assert.deepEqual(upd.session.modalities, ['text'])
    assert.equal(upd.session.turn_detection.type, 'semantic_vad')
    assert.equal(upd.session.turn_detection.interrupt_response, false)
    assert.notEqual(upd.session.turn_detection.type, 'semantic_vad_ec')
    assert.equal(upd.session.tools.length, 1)

    assert.equal(client.appendAudioBuffer(Buffer.from([1, 2, 3, 4])), true)
    await wait(20)
    const audioMsg = received.find((m) => m.type === 'input_audio_buffer.append')
    assert.equal(audioMsg.audio, Buffer.from([1, 2, 3, 4]).toString('base64'))

    client.insertText('user', '你好')
    client.createResponse({ trigger: 'ambient' })
    await wait(50)
    const item = received.find((m) => m.type === 'conversation.item.create')
    assert.equal(item.item.content[0].text, '你好')
    assert.equal(responses.at(-1).text, '别急，先问清费用。')
    assert.equal(responses.at(-1).trigger, 'ambient')
    assert.equal(toolCalls.length, 0)

    // 工具调用：服务端下发 function_call，客户端回传 function_call_output 后再续答
    forceToolNext = true
    client.createResponse({ trigger: 'ambient' })
    await wait(100)
    assert.equal(toolCalls.length, 1)
    assert.equal(toolCalls[0].name, 'get_current_time')
    const outputs = received.filter((m) => m.type === 'conversation.item.create' && m.item?.type === 'function_call_output')
    assert.equal(outputs.length, 1)
    assert.equal(outputs[0].item.call_id, 'call-1')
    assert.match(outputs[0].item.output, /12:00/)
    assert.equal(received.filter((m) => m.type === 'response.create').length, 3)
    assert.equal(responses.at(-1).text, '别急，先问清费用。')
    assert.equal(responses.at(-1).toolFollowup, true)
  } finally {
    client.close()
    await new Promise((r) => server.close(() => r()))
  }
})

test('Social agent: preconditions, snapshot, typed routing, cue cooldown, local events, tools, consent revoke and handoff', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-social-core-'))
  let ctx
  try {
    let fake = null
    const fetchCalls = []
    const fetchImpl = async (url, init) => {
      fetchCalls.push({ url, body: JSON.parse(init.body) })
      return {
        ok: true,
        json: async () => ({
          choices: [{ message: { content: '摘要：用户在开会，讨论报价。\n交接：刚才旁人在催报价，已提醒先核实成本。' } }],
        }),
      }
    }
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
        env: { DEEPSEEK_API_KEY: 'test-summary-key', DEEPSEEK_BASE_URL: 'https://summary.example.test' },
        fetchImpl,
        qwen: { apiKey: 'qwen-test-key', region: 'beijing', workspaceId: 'ws-test' },
        config: { cueCooldownMs: 5000, recentTurns: 10 },
        qwenClientFactory: (opts) => {
          fake = makeFakeQwen()
          fake.sessionOptions = opts
          return fake
        },
      },
    })
    const social = ctx.walnut.social

    // 1. 前置校验
    const noConsent = await social.setMode('tactical')
    assert.equal(noConsent.ok, false)
    assert.equal(noConsent.code, 'CONSENT_REQUIRED')

    ctx.walnut.store.setConsent('qwen_audio_upload', 1, true)
    social.updateQwenConfig({ apiKey: '' })
    const noKey = await social.setMode('tactical')
    assert.equal(noKey.ok, false)
    assert.equal(noKey.code, 'QWEN_KEY_MISSING')

    social.updateQwenConfig({ apiKey: 'qwen-test-key', workspaceId: 'ws-test' })
    const missingWorkspace = social.updateQwenConfig({ workspaceId: '' })
    void missingWorkspace
    const noWs = await social.setMode('tactical')
    assert.equal(noWs.ok, false)
    assert.equal(noWs.code, 'QWEN_WORKSPACE_ID_MISSING')
    social.updateQwenConfig({ workspaceId: 'ws-test' })

    // 预置：聊天摘要 + 已有社交会话与逐轮记录
    const store = ctx.walnut.store
    store.setKv('social_handoff_at', 0)
    const seeded = store.createSocialSession({ channelId: EVERYTHING_CHANNEL_ID, mode: 'passive', sceneCard: '和客户谈年度合同', summary: '昨天聊到报价区间' })
    store.appendSocialTurn({ sessionId: seeded.id, speakerKind: 'other', speakerLabel: 'A', text: '你们这个价格能不能再低一点', origin: 'ambient_local_asr' })
    store.appendSocialTurn({ sessionId: seeded.id, speakerKind: 'user', text: '我先确认一下成本', origin: 'self_asr' })

    const ok = await social.setMode('tactical')
    assert.equal(ok.ok, true)
    assert.equal(social.mode, 'tactical')
    assert.equal(social.getStatus().qwenConnection, 'connected')
    assert.ok(fake)
    assert.equal(fake.records.responses.length, 0, '开场快照不得触发生成')
    const sysInsert = fake.records.inserted.find((x) => x.role === 'system')
    assert.ok(sysInsert)
    assert.match(sysInsert.text, /和客户谈年度合同/)
    assert.match(sysInsert.text, /昨天聊到报价区间/)
    assert.match(sysInsert.text, /你们这个价格能不能再低一点/)
    // 本地临时说话人编号不上传
    assert.doesNotMatch(sysInsert.text, /旁人A/)
    assert.match(fake.sessionOptions.instructions, /随身老爷爷/)
    assert.equal(fake.sessionOptions.turnDetection, null, '主动响应改用手动分轮，不依赖服务端等停顿')
    assert.ok(fake.sessionOptions.tools.some((t) => t.function.name === 'task_dispatch'))
    assert.ok(!fake.sessionOptions.tools.some((t) => /phone|shell|terminal|pay/i.test(t.function.name)))

    // 2. 输入框消息走社交前台，不调用聊天前台
    let deepseekCalled = false
    ctx.llm.registerAdapter(['mock'], new FlagAdapter(() => { deepseekCalled = true }))
    const typed = await social.handleTypedMessage(EVERYTHING_CHANNEL_ID, '帮我问清楚报价包含什么', { clientMessageId: 'c-1' })
    assert.equal(typed.deduplicated, false)
    assert.equal(typed.routedTo, 'social')
    assert.equal(typed.userMessage.role, 'user')
    assert.equal(fake.records.cancels, 1)
    assert.ok(fake.records.inserted.some((x) => x.role === 'user' && x.text === '帮我问清楚报价包含什么'))
    assert.equal(fake.records.responses.at(-1).trigger, 'typed')

    fake.emit('response', { trigger: 'typed', text: '报价里包含实施费和一年的维护费，后面两年要续费。', toolFollowup: false, toolCalls: [] })
    await wait(30)
    const msgs = store.listMessages(EVERYTHING_CHANNEL_ID)
    const reply = msgs.find((m) => m.role === 'assistant' && m.meta?.agentKind === 'chat.reply')
    assert.ok(reply)
    assert.equal(reply.meta.agentId, 'social')
    assert.equal(reply.meta.source, 'qwen_realtime')
    assert.equal(deepseekCalled, false, '主动响应下不得调用聊天前台 DeepSeek')
    assert.equal(social.canHandleTypedTurns(), true)
    assert.match(social.getTypedFallbackContext(EVERYTHING_CHANNEL_ID), /报价/)
    assert.equal(social.recordExternalExchange(EVERYTHING_CHANNEL_ID, '我住在柳州', '好的，柳州。'), true)
    assert.equal(fake.records.historyPairs.at(-1).userText, '我住在柳州')
    assert.equal(fake.records.historyPairs.at(-1).assistantText, '好的，柳州。')

    // 3. 主动提词：SILENT 丢弃、冷却生效
    fake.emit('response', { trigger: 'ambient', text: 'SILENT', toolCalls: [] })
    await wait(10)
    assert.equal(store.listMessages(EVERYTHING_CHANNEL_ID).filter((m) => m.meta?.agentKind === 'ambient.cue').length, 0)

    const cues = []
    ctx.on('walnut/ambient-cue', (cue) => cues.push(cue))
    fake.emit('response', { trigger: 'ambient', text: '别急着答应，先让他们把费用明细写下来。', toolCalls: [] })
    await wait(20)
    const cueMsgs = store.listMessages(EVERYTHING_CHANNEL_ID).filter((m) => m.meta?.agentKind === 'ambient.cue')
    assert.equal(cueMsgs.length, 1)
    assert.equal(cueMsgs[0].meta.agentId, 'social')
    assert.equal(cueMsgs[0].meta.triggerReason, 'vad_turn_end')
    assert.ok(cueMsgs[0].meta.headline.length > 0)
    assert.ok(cueMsgs[0].meta.cueId)
    assert.equal(cues.length, 1)
    assert.equal(cues[0].messageId, cueMsgs[0].id)

    fake.emit('response', { trigger: 'ambient', text: '第二条在冷却期内应该被丢弃。', toolCalls: [] })
    await wait(20)
    assert.equal(store.listMessages(EVERYTHING_CHANNEL_ID).filter((m) => m.meta?.agentKind === 'ambient.cue').length, 1)

    // 4. 本地事件写入 social_turns；self_speech 只插入文本不触发回复
    ctx.walnut.events.ingest({ kind: 'ambient_speech', speaker: 'other', speakerLabel: 'B', text: '那你们什么时候能签合同？', timestampMs: Date.now() })
    ctx.walnut.events.ingest({ kind: 'self_speech', text: '我今天下午给答复', startedMs: Date.now() - 1500, endedMs: Date.now() })
    await wait(20)
    const turns = store.listSocialTurns(seeded.id, { limit: 50 })
    assert.ok(turns.some((t) => t.origin === 'ambient_local_asr' && t.speakerKind === 'other' && t.text.includes('什么时候能签合同')))
    assert.ok(turns.some((t) => t.origin === 'self_asr' && t.speakerKind === 'user'))
    assert.ok(fake.records.inserted.some((x) => x.role === 'user' && x.text.includes('我今天下午给答复')))
    const responsesBefore = fake.records.responses.length
    await wait(10)
    assert.equal(fake.records.responses.length, responsesBefore, '本人本地转写不得触发回复')

    // 5. 工具：时间、派活、禁止花钱
    const onToolCall = fake.sessionOptions.onToolCall
    const timeRes = await onToolCall({ name: 'get_current_time', arguments: {} })
    assert.equal(timeRes.ok, true)
    assert.match(timeRes.local, /星期/)

    const spendRes = await onToolCall({ name: 'task_dispatch', arguments: { title: '帮我付款给供应商', brief: '转账 5000 元' } })
    assert.equal(spendRes.ok, false)
    assert.match(spendRes.error, /确认/)

    const dispatched = []
    social.workers = {
      dispatchTask: (args) => {
        dispatched.push(args)
        return { task: { id: 'task-social-1' }, done: Promise.resolve({}) }
      },
    }
    const dispatchRes = await onToolCall({ name: 'task_dispatch', arguments: { title: '查一下合同模板', brief: '找一份标准采购合同模板' } })
    assert.equal(dispatchRes.ok, true)
    assert.equal(dispatchRes.taskId, 'task-social-1')
    assert.equal(dispatched.length, 1)
    assert.equal(dispatched[0].delivery, 'chat')

    // 5.1 后台任务结果回到社交前台：写入系统提示并强制触发 worker_result 回复（绕过提词冷却）
    ctx.emit('walnut/task-updated', {
      task: { id: 'task-social-1', title: '查一下合同模板', status: 'ready', latestReport: '合同模板来源：官方标准文本，条款完整。' },
      attentionCount: 0,
    })
    await wait(20)
    assert.ok(fake.records.inserted.some((x) => x.role === 'system' && x.text.includes('后台任务结果') && x.text.includes('查一下合同模板')))
    assert.ok(fake.records.responses.some((r) => r.trigger === 'worker_result'))
    assert.ok(store.listSocialTurns(seeded.id, { limit: 100 }).some((t) => t.origin === 'worker_result'))
    const ambientTraceRow = store.listTraces({ limit: 50, rootKind: 'ambient' })[0]
    assert.ok(ambientTraceRow, '应创建 ambient trace')
    const ambientTrace = store.getTrace(ambientTraceRow.traceId)
    assert.ok((ambientTrace.spans ?? []).some((sp) => sp.name === 'worker_result'), 'worker_result 应写入 ambient trace')
    assert.ok((ambientTrace.spans ?? []).some((sp) => sp.name === 'task_dispatch'))
    fake.emit('response', { trigger: 'worker_result', text: '后台查到了：合同模板是官方标准文本，先核对条款再签。', toolCalls: [] })
    await wait(20)
    const workerCue = store.listMessages(EVERYTHING_CHANNEL_ID).find((m) => m.meta?.agentKind === 'ambient.cue' && m.meta?.triggerReason === 'worker_result')
    assert.ok(workerCue, 'worker_result 提词不得被冷却丢弃')

    // 6. 切换回被动监听：关闭会话、异步生成交接摘要、输入框交回聊天前台
    const passive = await social.setMode('passive')
    assert.equal(passive.ok, true)
    await social.waitForBackground()
    assert.ok(fetchCalls.length >= 1)
    const summarySession = store.getSocialSession(seeded.id)
    assert.match(summarySession.handoffSummary, /报价/)
    assert.match(summarySession.summary, /开会/)
    assert.ok(social.getHandoffContext(EVERYTHING_CHANNEL_ID).includes('social_handoff'))
    assert.match(social.getCurrentSessionSnapshot().session.handoffSummary, /报价/)

    // 7. 撤回授权：自动退回被动监听
    await social.setMode('tactical')
    assert.equal(social.mode, 'tactical')
    social.setConsent({ key: 'qwen_audio_upload', version: 1, granted: false })
    await wait(20)
    assert.equal(social.mode, 'passive')
    assert.equal(social.hasValidConsent(), false)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Social HTTP & audio WebSocket: mode API, consents, typed routing, audio forwarding, auth, session API', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-social-http-'))
  let srv
  const TOKEN = 'test-secret-token'
  let fake = null
  const authHeaders = { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/json' }
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      port: 0,
      apiToken: TOKEN,
      seedIfEmpty: false,
      autoOrganizeSummaries: false,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      events: { debounceMs: 0 },
      ambient: { mode: 'passive', maxWindowMs: 0 },
      social: {
        qwen: { apiKey: 'qwen-http-key', region: 'beijing', workspaceId: 'ws-http' },
        env: {},
        qwenClientFactory: (opts) => {
          fake = makeFakeQwen()
          fake.sessionOptions = opts
          return fake
        },
      },
    }))
    const api = async (path, method = 'GET', body = undefined, headers = authHeaders) => {
      const res = await fetch(`${srv.url}${path}`, {
        method,
        headers,
        ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
      })
      return { status: res.status, body: await res.json() }
    }

    // 未鉴权
    const unauth = await api('/api/ambient/status', 'GET', undefined, {})
    assert.equal(unauth.status, 401)

    // 未授权开启主动响应 → 409 CONSENT_REQUIRED
    const denied = await api('/api/ambient/mode', 'POST', { mode: 'tactical' })
    assert.equal(denied.status, 409)
    assert.equal(denied.body.code, 'CONSENT_REQUIRED')

    const c0 = await api('/api/consents')
    assert.equal(c0.status, 200)
    assert.equal(c0.body.consents.length, 0)
    const c1 = await api('/api/consents', 'POST', { key: 'qwen_audio_upload', version: 1, granted: true })
    assert.equal(c1.status, 200)
    assert.equal(c1.body.consent.granted, true)
    assert.equal(c1.body.consent.version, 1)

    const modeOn = await api('/api/ambient/mode', 'POST', { mode: 'tactical' })
    assert.equal(modeOn.status, 200)
    assert.equal(modeOn.body.status.mode, 'tactical')
    assert.equal(modeOn.body.status.qwenConnection, 'connected')
    const sessionId = modeOn.body.status.socialSessionId
    assert.ok(sessionId)
    assert.ok(fake)

    // 状态接口
    const st = await api('/api/ambient/status')
    assert.equal(st.body.status.mode, 'tactical')
    assert.equal(st.body.status.socialSessionId, sessionId)
    assert.equal(st.body.status.qwen.workspaceId, 'ws-http')
    assert.equal(st.body.status.qwen.apiKeyMasked.includes('qwen-http-key'), false)

    // 输入框消息在主动响应下走社交前台，返回 202 且写用户消息
    const sent = await api(`/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, 'POST', { text: '帮我回应一下', clientMessageId: 'm-1' })
    assert.equal(sent.status, 202)
    assert.equal(sent.body.routedTo, 'social')
    assert.equal(sent.body.userMessage.content, '帮我回应一下')
    const dedup = await api(`/api/channels/${EVERYTHING_CHANNEL_ID}/messages`, 'POST', { text: '帮我回应一下', clientMessageId: 'm-1' })
    assert.equal(dedup.body.deduplicated, true)
    assert.ok(fake.records.inserted.some((x) => x.role === 'user' && x.text === '帮我回应一下'))
    assert.equal(fake.records.responses.at(-1).trigger, 'typed')

    // 音频 WS：鉴权失败 / 模式不符拒绝；正常连接转发 PCM
    const wsBase = srv.url.replace(/^http/, 'ws')
    await assert.rejects(
      () => connectWebSocket(`${wsBase}/api/ambient/audio?sessionId=${sessionId}`, { headers: {} }),
      /401|rejected/i,
    )
    await assert.rejects(
      () => connectWebSocket(`${wsBase}/api/ambient/audio?sessionId=wrong-session`, { headers: { Authorization: `Bearer ${TOKEN}` } }),
      /409|rejected/i,
    )
    const audioWs = await connectWebSocket(`${wsBase}/api/ambient/audio?sessionId=${sessionId}`, {
      headers: { Authorization: `Bearer ${TOKEN}` },
    })
    const frames = []
    audioWs.on('message', (data, info) => { if (!info.binary) frames.push(JSON.parse(String(data))) })
    await wait(30)
    assert.ok(frames.some((f) => f.type === 'audio.ready' && f.sessionId === sessionId))
    const pcm = Buffer.alloc(640, 1)
    audioWs.send(pcm, { binary: true })
    audioWs.send(JSON.stringify({ type: 'audio.start', speakerLabel: 'A' }), { binary: false })
    audioWs.send(JSON.stringify({ type: 'ping', ts: 123 }), { binary: false })
    await wait(50)
    assert.equal(fake.records.audio.length, 1)
    assert.equal(fake.records.audio[0].length, 640)
    assert.ok(frames.some((f) => f.type === 'pong' && f.ts === 123))

    // 手动分轮：多人连续说话不停顿时，每 1.5 秒主动提交当前音频并请求一次判断
    const social = srv.ctx.walnut.social
    const speakFrame = Buffer.alloc(640, 0x11)
    const silenceFrame = Buffer.alloc(640, 0)
    for (let i = 0; i < 76; i++) social.forwardDebugAudioForTest(speakFrame)
    await wait(20)
    assert.equal(fake.records.commits, 1, '连续说话 1.5 秒应提交一次')
    assert.equal(fake.records.responses.at(-1).trigger, 'ambient_continuous')
    fake.emit('response', { trigger: 'ambient_continuous', text: 'SILENT', toolCalls: [] })
    await wait(10)
    // 低于最短语音时长（250ms）的碎片不提交
    for (let i = 0; i < 5; i++) social.forwardDebugAudioForTest(speakFrame)
    for (let i = 0; i < 30; i++) social.forwardDebugAudioForTest(silenceFrame)
    await wait(10)
    assert.equal(fake.records.commits, 1, '过短碎片不应提交')
    // 说完停顿 600ms 提交一次
    for (let i = 0; i < 20; i++) social.forwardDebugAudioForTest(speakFrame)
    for (let i = 0; i < 30; i++) social.forwardDebugAudioForTest(silenceFrame)
    await wait(10)
    assert.equal(fake.records.commits, 2, '停顿 600ms 应提交一次')
    assert.equal(fake.records.responses.at(-1).trigger, 'ambient_pause')
    fake.emit('response', { trigger: 'ambient_pause', text: 'SILENT', toolCalls: [] })
    await wait(10)
    // 模型配置回显与测试接口（缺 Key 失败）
    const qwenCfg = await api('/api/models/qwen/test', 'POST', { apiKey: '' })
    assert.equal(qwenCfg.status, 400)
    assert.equal(qwenCfg.body.ok, false)
    assert.equal(qwenCfg.body.code, 'QWEN_KEY_MISSING')

    // 调试/恢复接口
    const cur = await api('/api/social/session/current')
    assert.equal(cur.body.session.id, sessionId)
    assert.ok(cur.body.turns.some((t) => t.origin === 'typed'))
    const reset = await api('/api/social/session/reset', 'POST', {})
    assert.equal(reset.status, 200)
    assert.notEqual(reset.body.session.id, sessionId)
    assert.equal(reset.body.status.mode, 'tactical')

    // 切回被动监听：音频 WS 模式不符
    audioWs.close()
    const modeOffT = await api('/api/ambient/mode', 'POST', { mode: 'passive' })
    assert.equal(modeOffT.status, 200)
    assert.equal(modeOffT.body.status.mode, 'passive')
    await assert.rejects(
      () => connectWebSocket(`${wsBase}/api/ambient/audio`, { headers: { Authorization: `Bearer ${TOKEN}` } }),
      /409|rejected/i,
    )

    // /api/ambient/config {mode:'off'} 也可关闭
    const off = await api('/api/ambient/config', 'POST', { mode: 'off' })
    assert.equal(off.status, 200)
    assert.equal(off.body.status.mode, 'off')
  } finally {
    if (srv) await srv.close(); 
    rmSync(dir, { recursive: true, force: true })
  }
})
