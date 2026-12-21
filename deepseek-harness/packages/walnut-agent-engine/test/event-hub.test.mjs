import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import {
  createWalnutRuntime,
  EVERYTHING_CHANNEL_ID,
  ALLOWED_EVENT_KINDS,
  isMarketingSms,
  isVerificationCodeSms,
} from '../src/index.mjs'
import { WalnutEventHub } from '../src/plugins/event-hub.mjs'
import { startWalnutServer } from '../src/server.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

class MockAdapter extends LlmAdapter {
  constructor(handler) {
    super()
    this.handler = handler
  }

  async resolveModel(provider, model) {
    return {
      provider,
      id: model,
      name: model,
      context: { contextWindow: 128_000 },
      defaultMaxTokens: 32_000,
    }
  }

  async *stream(options) {
    const chunks = await this.handler(options)
    for (const chunk of chunks) yield chunk
  }
}

function toolCallsChunks(calls) {
  const chunks = []
  calls.forEach((call, index) => {
    const raw = JSON.stringify(call.args ?? {})
    chunks.push({ type: 'block-start', index, blockType: 'tool-call' })
    chunks.push({
      type: 'tool-call-delta',
      index,
      id: call.id,
      name: call.name,
      argumentsDelta: raw,
    })
    chunks.push({
      type: 'block-end',
      index,
      block: { type: 'tool-call', id: call.id, name: call.name, arguments: raw },
    })
  })
  chunks.push({ type: 'usage', usage: { inputTokens: 100, outputTokens: 30 } })
  chunks.push({ type: 'finish', reason: { kind: 'tool-calls' } })
  return chunks
}

function textChunks(text) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens: 80, outputTokens: 20 } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

test('Event Hub: ambient speech containing walnut is treated as a normal debounced event', () => {
  const emitted = []
  const fakeCtx = { emit: (name, payload) => emitted.push({ name, payload }) }
  const hub = new WalnutEventHub(fakeCtx, { debounceMs: 5000 })
  try {
    const res = hub.ingest({ kind: 'ambient_speech', speaker: 'user', text: 'Walnut 帮我定个闹钟' })
    assert.equal(res.accepted, true)
    assert.equal(Object.hasOwn(res.event, 'isWakeWord'), false)
    // 不再因为文本里出现 walnut 而绕过防抖立即 flush
    assert.equal(hub.pendingCount(), 1)
    assert.equal(emitted.some((e) => e.name === 'walnut/trigger'), false)
  } finally {
    hub.dispose()
  }
})

test('Event Hub: allows sms, notification & ambient_speech, filters marketing/noise, flags OTP non-memorable, deduplicates notices, and debounces batches over HTTP/SSE', async () => {
  assert.deepEqual([...ALLOWED_EVENT_KINDS], ['sms', 'notification', 'ambient_speech', 'self_speech'])
  assert.equal(isVerificationCodeSms('【支付宝】您的验证码为 492817，5分钟内有效'), true)
  assert.equal(isMarketingSms('【商城】限时特惠满300减50，回T退订'), true)
  assert.equal(isMarketingSms('【银行】您的验证码是 123456，回T退订'), false)

  const dir = mkdtempSync(join(tmpdir(), 'walnut-event-hub-e2e-'))
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      port: 0,
      seedIfEmpty: false,
      autoOrganizeSummaries: false,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      events: { debounceMs: 60, maxBatchSize: 10, dedupWindowMs: 2000 },
    }))

    const receivedBatches = []
    const receivedTriggers = []
    srv.ctx.on('walnut/events-batch', (b) => receivedBatches.push(b))
    srv.ctx.on('walnut/trigger', (ev) => receivedTriggers.push(ev))

    // Connect SSE listener to verify event.batch broadcast
    const sseAbort = new AbortController()
    const sseRes = await fetch(`${srv.url}/api/events`, { signal: sseAbort.signal })
    assert.equal(sseRes.status, 200)
    const reader = sseRes.body.getReader()
    const decoder = new TextDecoder()
    let sseBuf = ''
    const sseEvents = []

    const waitForSse = async (eventName) => {
      const deadline = Date.now() + 3000
      while (Date.now() < deadline) {
        const idx = sseEvents.findIndex((e) => e.event === eventName)
        if (idx >= 0) return sseEvents.splice(idx, 1)[0]
        const { value, done } = await reader.read()
        if (done) break
        sseBuf += decoder.decode(value, { stream: true })
        const frames = sseBuf.split('\n\n')
        sseBuf = frames.pop() ?? ''
        for (const frame of frames) {
          let evName = ''
          let dataStr = ''
          for (const line of frame.split('\n')) {
            if (line.startsWith('event: ')) evName = line.slice(7).trim()
            else if (line.startsWith('data: ')) dataStr += line.slice(6)
          }
          if (evName && dataStr) sseEvents.push({ event: evName, data: JSON.parse(dataStr) })
        }
      }
      throw new Error(`Timed out waiting for SSE ${eventName}`)
    }

    await waitForSse('connected')

    // 1. Unsupported event kind (e.g. phone call / location) must be rejected with 400
    const badRes = await fetch(`${srv.url}/api/events/ingest`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ kind: 'call_incoming', number: '13800138000' }),
    })
    assert.equal(badRes.status, 400)
    const badJson = await badRes.json()
    assert.equal(badJson.accepted, false)
    assert.equal(badJson.reason, 'unsupported_event_kind')

    // 2. Marketing SMS filtered locally (accepted=false, not batched)
    const mktRes = await fetch(`${srv.url}/api/events/ingest`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        kind: 'sms',
        sender: '10690001',
        body: '【某商城】限时特惠满200减30，点击抢购，回T退订',
      }),
    })
    assert.equal(mktRes.status, 202)
    assert.equal((await mktRes.json()).reason, 'marketing_filtered')

    // 3. OTP SMS accepted with allowLongTermMemory=false
    const otpRes = await fetch(`${srv.url}/api/events/ingest`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        kind: 'sms',
        sender: '95555',
        body: '【招商银行】您的动态验证码为 654321，5分钟内有效。',
      }),
    })
    assert.equal(otpRes.status, 202)
    const otpJson = await otpRes.json()
    assert.equal(otpJson.accepted, true)
    assert.equal(otpJson.event.isVerificationCode, true)
    assert.equal(otpJson.event.allowLongTermMemory, false)

    // 4. Whitelisted app notification accepted, immediate duplicate filtered
    const n1 = await fetch(`${srv.url}/api/events/ingest`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        kind: 'notification',
        packageName: 'com.tencent.mm',
        appName: '微信',
        title: '老王',
        text: '今晚7点吃饭别忘了',
      }),
    })
    assert.equal(n1.status, 202)
    assert.equal((await n1.json()).accepted, true)

    const nDup = await fetch(`${srv.url}/api/events/ingest`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        kind: 'notification',
        packageName: 'com.tencent.mm',
        appName: '微信',
        title: '老王',
        text: '今晚7点吃饭别忘了',
      }),
    })
    assert.equal(nDup.status, 202)
    assert.equal((await nDup.json()).reason, 'duplicate_filtered')

    // 5. Debounced batch fires and broadcasts over SSE `event.batch`
    const batchFrame = await waitForSse('event.batch')
    assert.equal(batchFrame.data.batch.count, 2)
    assert.equal(batchFrame.data.batch.events[0].kind, 'sms')
    assert.equal(batchFrame.data.batch.events[0].allowLongTermMemory, false)
    assert.equal(batchFrame.data.batch.events[1].kind, 'notification')
    assert.equal(batchFrame.data.batch.events[1].appName, '微信')

    assert.equal(receivedBatches.length, 1)
    assert.equal(receivedTriggers.length, 2)

    const recentJson = await (await fetch(`${srv.url}/api/events/recent`)).json()
    assert.equal(recentJson.events.length, 2)

    sseAbort.abort()
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Spec Chapter 1 new native tools: Worker invokes phone_sms_list, phone_contacts_search, phone_location, phone_system_state, phone_recorder cleanly', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-native-tools-e2e-'))
  let ctx
  try {
    const calledTools = []
    const fakeBridge = {
      baseUrl: 'http://127.0.0.1:18998',
      token: 'tok',
      isConfigured: () => true,
      callTool: async ({ tool, args }) => {
        calledTools.push({ tool, args })
        return { ok: true, text: `native_ok:${tool}` }
      },
    }

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      phoneBridge: fakeBridge,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (!sid.startsWith('walnut-task-')) return textChunks('ok')
      const toolMsgs = options.messages.filter((m) => m.role === 'tool')
      if (toolMsgs.length === 0) {
        return toolCallsChunks([
          { id: 'c1', name: 'phone_sms_list', args: { query: '快递', limit: 5 } },
          { id: 'c2', name: 'phone_contacts_search', args: { query: '老王' } },
          { id: 'c3', name: 'phone_location', args: {} },
          { id: 'c4', name: 'phone_system_state', args: { action: 'get' } },
          { id: 'c5', name: 'phone_recorder', args: { action: 'list', limit: 5 } },
        ])
      }
      if (toolMsgs.length === 5) {
        const joined = toolMsgs.map((m) => m.content.map((b) => b.text).join('')).join(',')
        return toolCallsChunks([
          { id: 'c6', name: 'task_report', args: { state: 'ready', message: joined } },
        ])
      }
      return textChunks('done')
    })
    ctx.llm.registerAdapter(['mock'], mock)

    const { task } = ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '测试 5 把原生工具',
      originMessage: '依次查询短信、通讯录、定位、系统状态和最近录音',
    })
    const settled = await ctx.walnut.workers.whenTaskSettled(task.id)

    assert.equal(settled.status, 'ready')
    assert.deepEqual(
      calledTools.map((c) => c.tool),
      [
        'phone_sms_list',
        'phone_contacts_search',
        'phone_location',
        'phone_system_state',
        'phone_recorder',
      ],
    )
    assert.match(settled.latestReport, /native_ok:phone_sms_list/)
    assert.match(settled.latestReport, /native_ok:phone_recorder/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
