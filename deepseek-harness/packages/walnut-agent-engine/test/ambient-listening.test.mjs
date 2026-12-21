import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { createWalnutRuntime, EVERYTHING_CHANNEL_ID } from '../src/index.mjs'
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

function textChunks(text) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens: 60, outputTokens: 20 } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

test('Ambient Listening Passive: interviewer speech queues in bucket and is not injected into user turns', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-ambient-p0-'))
  let ctx
  try {
    const seenPrompts = []
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      events: { debounceMs: 0, dedupWindowMs: 500 },
      ambient: { mode: 'passive', maxBucketSize: 10, maxWindowMs: 0 },
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    ctx.llm.registerAdapter(['mock'], new MockAdapter((options) => {
      const lastUser = [...options.messages].reverse().find((m) => m.role === 'user')
      const txt = lastUser?.content?.map((b) => b.text ?? '').join('\n') ?? ''
      seenPrompts.push(txt)
      return textChunks('直接回怼：我们用单线程事件循环加幂等状态机，比盲目加锁稳得多。')
    }))

    // 噪声被过滤
    const noiseRes = ctx.walnut.events.ingest({ kind: 'ambient_speech', speaker: 'other', text: '嗯...' })
    assert.equal(noiseRes.accepted, false)
    assert.equal(noiseRes.reason, 'noise_filtered')

    // 模拟面试官咄咄逼人连说两句
    const r1 = ctx.walnut.events.ingest({
      kind: 'ambient_speech',
      speaker: 'other',
      text: '你这个架构连最基本的并发都没考虑清楚吧？',
    })
    const r2 = ctx.walnut.events.ingest({
      kind: 'ambient_speech',
      speaker: 'other',
      text: '这种水平也敢来面高级岗？',
    })
    assert.equal(r1.accepted, true)
    assert.equal(r2.accepted, true)

    // 此时前台聊天流仍然安静，两句话安静待在竹筒和冷日志里
    assert.equal(ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID).length, 0)
    assert.equal(ctx.walnut.ambient.peekBucket().length, 2)
    assert.equal(ctx.walnut.store.listAmbientEvents({ unconsumedOnly: true }).length, 2)

    // 用户敲回车发消息 → 不再自动抽干竹筒，也不把环境语音拼进本轮上下文
    const { latestReply: reply } = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我怼他底层原理')
    assert.match(reply.content, /单线程事件循环/)
    assert.equal(ctx.walnut.ambient.peekBucket().length, 2)
    assert.equal(ctx.walnut.store.listAmbientEvents({ unconsumedOnly: true }).length, 2)

    // 确认模型只看到了用户敲的字，没有看到面试官的两句原话
    assert.equal(seenPrompts.length, 1)
    assert.match(seenPrompts[0], /帮我怼他底层原理/)
    assert.doesNotMatch(seenPrompts[0], /最基本的并发都没考虑清楚/)
    assert.doesNotMatch(seenPrompts[0], /这种水平也敢来面高级岗/)

    // SQLite 持久化的用户原话保持纯净，不掺杂旁听标签
    const savedMsgs = ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID)
    assert.equal(savedMsgs[0].role, 'user')
    assert.equal(savedMsgs[0].content, '帮我怼他底层原理')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Ambient Listening Tactical & Passive: tactical mode pushes ambient.cue over SSE, passive mode organizes summaries silently', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-ambient-modes-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: true,
      idleCutMs: 0,
      events: { debounceMs: 0, dedupWindowMs: 500 },
      ambient: { mode: 'tactical', tacticalMinEvents: 1, maxBucketSize: 2, maxWindowMs: 0 },
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    ctx.llm.registerAdapter(['mock'], new MockAdapter((options) => {
      if (options.purpose === 'summary-organizer') {
        return textChunks(JSON.stringify({
          action: 'create',
          title: '晚饭聚餐与禁酒提醒',
          content: '> 旁听记录到今晚聚餐安排\n\n- 老王约今晚七点吃火锅',
        }))
      }
      return textChunks('先稳住节奏，反问他：你指的并发瓶颈是锁竞争还是 IO 调度？')
    }))

    // 1. 高敏军师模式：无需用户回车，听到发难自动广播 ambient.cue
    const cuePromise = new Promise((resolve) => {
      ctx.once('walnut/ambient-cue', resolve)
    })
    ctx.walnut.events.ingest({
      kind: 'ambient_speech',
      speaker: 'other',
      text: '你根本不懂高并发吧？',
    })
    const cue = await cuePromise
    assert.equal(cue.type, 'ambient.cue')
    assert.equal(cue.mode, 'tactical')
    assert.match(cue.headline, /先稳住节奏/)
    assert.match(cue.detail, /锁竞争还是 IO 调度/)

    // 2. 切回日常旁听模式：攒满 2 句静默生成活摘要，不新增前台聊天回复
    const msgCountBefore = ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID).length
    ctx.walnut.ambient.updateConfig({ mode: 'passive', maxBucketSize: 2 })

    const summaryPromise = new Promise((resolve) => {
      ctx.once('walnut/summary-updated', resolve)
    })
    ctx.walnut.events.ingest({ kind: 'ambient_speech', speaker: 'other', text: '今晚七点老地方吃火锅啊' })
    ctx.walnut.events.ingest({ kind: 'ambient_speech', speaker: 'user', text: '行，我准时到' })

    const summaryEv = await summaryPromise
    assert.equal(summaryEv.action, 'create')
    assert.equal(summaryEv.summary.title, '晚饭聚餐与禁酒提醒')
    assert.equal(ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID).length, msgCountBefore)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Ambient HTTP API: /api/ambient/status and /api/ambient/config hot-switch mode cleanly', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-ambient-http-'))
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      port: 0,
      seedIfEmpty: false,
      autoOrganizeSummaries: false,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      events: { debounceMs: 0 },
      ambient: { mode: 'passive', maxWindowMs: 0 },
    }))

    const s1 = await (await fetch(`${srv.url}/api/ambient/status`)).json()
    assert.equal(s1.status.mode, 'passive')

    const s2 = await (await fetch(`${srv.url}/api/ambient/config`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'tactical', enabled: true }),
    })).json()
    assert.equal(s2.ok, true)
    assert.equal(s2.status.mode, 'tactical')
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Ambient v2: speakerLabel, clientEventId idempotency, tactical non-user filter, and cold-log bucket restore', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-ambient-v2-'))
  const dbPath = join(dir, 'walnut.db')
  let ctx1
  let ctx2
  try {
    ctx1 = await createWalnutRuntime({
      dbPath,
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      events: { debounceMs: 0, dedupWindowMs: 100 },
      ambient: { mode: 'tactical', tacticalMinEvents: 1, maxBucketSize: 10, maxWindowMs: 0 },
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    let tacticalCount = 0
    ctx1.on('walnut/ambient-cue', () => { tacticalCount += 1 })
    ctx1.llm.registerAdapter(['mock'], new MockAdapter(() => textChunks('反击话术')))

    // 1. 高敏模式下：普通通知和用户自己说话不触发提词，只进竹筒排队
    const n1 = ctx1.walnut.events.ingest({
      kind: 'notification',
      packageName: 'com.meituan',
      appName: '美团',
      title: '订单',
      text: '外卖已送达',
      clientEventId: 'cid-notif-1',
    })
    assert.equal(n1.accepted, true)
    const u1 = ctx1.walnut.events.ingest({
      kind: 'ambient_speech',
      speaker: 'user',
      text: '我先介绍一下方案',
      clientEventId: 'cid-user-1',
    })
    assert.equal(u1.accepted, true)

    // 2. 相同 clientEventId 重复投递被幂等拦截
    const u1Dup = ctx1.walnut.events.ingest({
      kind: 'ambient_speech',
      speaker: 'user',
      text: '我先介绍一下方案',
      clientEventId: 'cid-user-1',
    })
    assert.equal(u1Dup.accepted, false)
    assert.equal(u1Dup.reason, 'duplicate_client_event_id')

    await new Promise((r) => setTimeout(r, 30))
    assert.equal(tacticalCount, 0)
    assert.equal(ctx1.walnut.ambient.peekBucket().length, 2)

    // 3. 旁人说话触发高敏提词，并附带 speakerLabel
    const cuePromise = new Promise((resolve) => ctx1.once('walnut/ambient-cue', resolve))
    ctx1.walnut.events.ingest({
      kind: 'ambient_speech',
      speaker: 'other',
      speakerLabel: 'B',
      text: '这个方案扛不住峰值流量',
      clientEventId: 'cid-other-b',
    })
    const cue = await cuePromise
    assert.equal(cue.mode, 'tactical')
    assert.equal(tacticalCount, 1)
    await ctx1.walnut.dispose()
    ctx1 = null

    // 再写入一条未消费的冷日志事件后启动新 runtime（模拟崩溃前落盘未消费）
    ctx2 = await createWalnutRuntime({
      dbPath,
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      events: { debounceMs: 0 },
      ambient: { mode: 'passive', maxBucketSize: 10, maxWindowMs: 0 },
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    // 模拟崩溃场景：把一条带 speakerLabel 的事件直接写进冷日志后测试 restorePendingFromStore
    ctx2.walnut.store.appendAmbientEvent({
      id: 'ev-crash-1',
      kind: 'ambient_speech',
      source: 'phone_mic',
      speaker: 'other',
      speakerLabel: 'B',
      text: '重启前刚说完的话',
      timestampMs: Date.now(),
    })
    const restored = ctx2.walnut.ambient.restorePendingFromStore()
    assert.ok(restored >= 1)
    const restoredEvent = ctx2.walnut.ambient.peekBucket().find((e) => e.id === 'ev-crash-1')
    assert.ok(restoredEvent)
    assert.equal(restoredEvent.speakerLabel, 'B')
    assert.equal(restoredEvent.text, '重启前刚说完的话')
  } finally {
    if (ctx1) await ctx1.walnut.dispose()
    if (ctx2) await ctx2.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Ambient v3: known speaker name + note flows through ingest, restore, prompt formatting, and summary organizer', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-ambient-known-'))
  const dbPath = join(dir, 'walnut.db')
  let ctx = null
  try {
    let organizedInputPrompt = ''
    ctx = await createWalnutRuntime({
      dbPath,
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: true,
      idleCutMs: 0,
      events: { debounceMs: 0 },
      ambient: { mode: 'passive', maxBucketSize: 10, maxWindowMs: 0 },
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    ctx.llm.registerAdapter(['mock'], new MockAdapter((options) => {
      if (options.purpose === 'summary-organizer') {
        organizedInputPrompt = JSON.stringify(options.messages ?? '')
        return textChunks(JSON.stringify({
          action: 'ignore',
          reason: 'test_capture',
        }))
      }
      return textChunks('收到')
    }))

    const ingested = ctx.walnut.events.ingest({
      kind: 'ambient_speech',
      speaker: 'known',
      speakerLabel: '张三',
      speakerNote: '直属老板',
      text: '下周二前把新版本发出来',
      clientEventId: 'cid-known-boss-1',
    })
    assert.equal(ingested.accepted, true)
    assert.equal(ingested.event.speaker, 'known')
    assert.equal(ingested.event.speakerLabel, '张三')
    assert.equal(ingested.event.speakerNote, '直属老板')

    const queued = ctx.walnut.ambient.peekBucket().find((e) => e.text === '下周二前把新版本发出来')
    assert.ok(queued)
    assert.equal(queued.speakerLabel, '张三')
    assert.equal(queued.speakerNote, '直属老板')

    // 摘要整理上下文也必须带上真实人名 + 关系备注（走真实 passive flush -> summary-organizer）
    ctx.walnut.events.ingest({
      kind: 'ambient_speech',
      speaker: 'known',
      speakerLabel: '张三',
      speakerNote: '直属老板',
      text: '这个版本周二前一定要发',
      clientEventId: 'cid-known-boss-2',
    })
    await ctx.walnut.ambient.flushBucket('test_v3')
    assert.match(organizedInputPrompt, /\[听觉·张三（直属老板）\] 这个版本周二前一定要发/)

    // 冷日志恢复后依然保留 speakerLabel 与 speakerNote
    ctx.walnut.store.appendAmbientEvent({
      id: 'ev-crash-known-1',
      kind: 'ambient_speech',
      source: 'phone_mic',
      speaker: 'known',
      speakerLabel: '李四',
      speakerNote: '产品经理',
      text: '评审会改到下午三点',
      timestampMs: Date.now(),
    })
    const restored = ctx.walnut.ambient.restorePendingFromStore()
    assert.ok(restored >= 1)
    const restoredKnown = ctx.walnut.ambient.peekBucket().find((e) => e.id === 'ev-crash-known-1')
    assert.ok(restoredKnown)
    assert.equal(restoredKnown.speakerLabel, '李四')
    assert.equal(restoredKnown.speakerNote, '产品经理')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
