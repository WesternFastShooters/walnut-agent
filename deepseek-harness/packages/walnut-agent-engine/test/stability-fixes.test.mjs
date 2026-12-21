import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { resolveCredentialRef } from '@deepseek-ai/dsh-credentials'
import { createWalnutRuntime, EVERYTHING_CHANNEL_ID } from '../src/index.mjs'
import { startWalnutServer } from '../src/server.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'
import { WalnutStore } from '../src/store/walnut-store.mjs'
import { WalnutEventConsumer } from '../src/plugins/event-consumer.mjs'
import { PhoneLiveHub } from '../src/phone/phone-live-hub.mjs'
import { WalnutDreamWorker } from '../src/rsi/dream-worker.mjs'
import { WalnutSummaryOrganizer } from '../src/summary-organizer.mjs'

class ErrorAdapter extends LlmAdapter {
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
      defaultMaxTokens: 4096,
    }
  }

  async *stream(options) {
    yield* this.handler(options)
  }
}

test('WalnutStore: sets busy_timeout=5000, synchronous=NORMAL, whitelists addMemory kind, and checkpoints on close', () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-store-stab-'))
  const store = new WalnutStore(join(dir, 'walnut.db'))
  try {
    const busyTimeout = store.db.prepare('PRAGMA busy_timeout').get()
    assert.equal(busyTimeout.timeout ?? busyTimeout.busy_timeout, 5000)

    const syncMode = store.db.prepare('PRAGMA synchronous').get()
    assert.equal(syncMode.synchronous, 1) // NORMAL

    const pref = store.addMemory('喜欢清淡少辣', { kind: 'preference' })
    assert.equal(pref.status, 'added')
    assert.equal(pref.memory.kind, 'preference')

    const habit = store.addMemory('每天早上八点喝美式', { kind: 'habit' })
    assert.equal(habit.memory.kind, 'habit')

    const person = store.addMemory('表哥叫小明，在深圳工作', { kind: 'person' })
    assert.equal(person.memory.kind, 'person')

    const recent = store.addMemory('这周在准备架构评审', { kind: 'recent_state' })
    assert.equal(recent.memory.kind, 'recent_state')

    const invalid = store.addMemory('无效分类应回退到 fact', { kind: 'bogus_kind' })
    assert.equal(invalid.memory.kind, 'fact')

    const formatted = store.formatCoreMemory()
    assert.ok(formatted.includes('每天早上八点喝美式'))
    assert.ok(formatted.includes('表哥叫小明'))
    assert.ok(formatted.includes('这周在准备架构评审'))
  } finally {
    store.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('HTTP Server: /api/memories respects category/kind, /api/rsi/dream defaults to async and supports sync=true, 413 on >32MB', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-srv-stab-'))
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    }))

    // 1. /api/memories accepts category and kind
    const resCat = await fetch(`${srv.url}/api/memories`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ content: '我习惯睡前看书半小时', category: 'habit' }),
    })
    assert.equal(resCat.status, 201)
    const bodyCat = await resCat.json()
    assert.equal(bodyCat.memory.kind, 'habit')

    const resKind = await fetch(`${srv.url}/api/memories`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ content: '最近在学 Rust', kind: 'recent_state' }),
    })
    assert.equal(resKind.status, 201)
    const bodyKind = await resKind.json()
    assert.equal(bodyKind.memory.kind, 'recent_state')

    // 2. /api/rsi/dream non-blocking by default
    const asyncDream = await fetch(`${srv.url}/api/rsi/dream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({}),
    })
    assert.equal(asyncDream.status, 200)
    const asyncBody = await asyncDream.json()
    assert.equal(asyncBody.ok, true)
    assert.equal(asyncBody.started, true)
    assert.equal(asyncBody.status, 'running')

    // Brief wait so background dream finishes before sync test
    await new Promise((r) => setTimeout(r, 120))

    // 3. /api/rsi/dream with sync=true awaits result
    const syncDream = await fetch(`${srv.url}/api/rsi/dream`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sync: true }),
    })
    assert.equal(syncDream.status, 200)
    const syncBody = await syncDream.json()
    assert.equal(syncBody.ok, true)
    assert.ok(syncBody.result && typeof syncBody.result === 'object')

    // 4. Payload > 32MB returns 413
    const huge = 'a'.repeat(32 * 1024 * 1024 + 64)
    const bigRes = await fetch(`${srv.url}/api/memories`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: `{"content":"${huge}"}`,
    })
    assert.equal(bigRes.status, 413)
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('WalnutEventConsumer: flushBucket catches network/model errors safely without unhandledRejection', async () => {
  const listeners = new Map()
  const fakeCtx = {
    on(event, fn) {
      listeners.set(event, fn)
      return () => listeners.delete(event)
    },
    emit() {},
  }
  const consumer = new WalnutEventConsumer(fakeCtx, {
    mode: 'passive',
    maxBucketSize: 1,
    maxWindowMs: 0,
    summaryOrganizer: {
      async organizeFromEvents() {
        throw new Error('simulated network disconnect')
      },
    },
  })

  try {
    listeners.get('walnut/events-batch')({
      events: [{ id: 'ev-1', kind: 'notification', text: 'hello', timestampMs: Date.now() }],
    })
    await new Promise((r) => setTimeout(r, 30))
    assert.equal(consumer.inFlight, false)
    assert.equal(consumer.bucket.length, 1)
  } finally {
    consumer.dispose()
  }
})

test('ChannelManager & WorkerManager: LLM turn/end errors surface friendly error bubble & fail worker + dispose terminal handles', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-err-stab-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      agentOptions: { provider: 'mock-err', model: 'err-model' },
      workerAgentOptions: { provider: 'mock-err', model: 'err-model' },
    })

    let workerShouldSucceed = false
    ctx.llm.registerAdapter(['mock-err'], new ErrorAdapter(function* (options) {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-task-') && workerShouldSucceed) {
        if (options.messages?.some((m) => m.role === 'tool')) {
          const text = '已汇报完成'
          yield { type: 'block-start', index: 0, blockType: 'text' }
          yield { type: 'text-delta', index: 0, text }
          yield { type: 'block-end', index: 0, block: { type: 'text', text } }
          yield { type: 'finish', reason: { kind: 'stop' } }
          return
        }
        const raw = JSON.stringify({ state: 'ready', message: '完成任务' })
        yield { type: 'block-start', index: 0, blockType: 'tool-call' }
        yield { type: 'tool-call-delta', index: 0, id: 'tc-1', name: 'task_report', argumentsDelta: raw }
        yield { type: 'block-end', index: 0, block: { type: 'tool-call', id: 'tc-1', name: 'task_report', arguments: raw } }
        yield { type: 'finish', reason: { kind: 'tool-calls' } }
        return
      }
      throw new Error('upstream 503 service unavailable')
    }))

    // 1. Frontdesk channel turn error persists friendly error bubble + broadcasts message-created
    const createdEvents = []
    ctx.on('walnut/message-created', (payload) => createdEvents.push(payload))

    const { agent } = await ctx.walnut.channels.send(EVERYTHING_CHANNEL_ID, '你好，在吗？')
    await agent.whenIdle()
    await new Promise((r) => setTimeout(r, 50))

    const msgs = ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID)
    const errBubble = msgs.find((m) => m.role === 'assistant' && m.meta?.delivery === 'turn-error')
    assert.ok(errBubble, 'expected a persisted turn-error assistant bubble')
    assert.match(errBubble.content, /503|临时异常/)
    assert.ok(createdEvents.some((e) => e.message?.id === errBubble.id))

    // 2. Worker LLM error marks task failed with clear reason and removes handle from workers.handles
    const { task: failTask, done: failDone } = ctx.walnut.workers.dispatchTask({
      id: 'task-llm-fail',
      title: '测试报错任务',
      originMessage: '执行一个会断网的任务',
    })
    const settledFail = await failDone
    assert.equal(settledFail.status, 'failed')
    assert.match(settledFail.latestReport, /503|出错/)
    assert.equal(ctx.walnut.workers.handles.has(failTask.id), false)
    const failBubbles = ctx.walnut.store
      .listMessages(EVERYTHING_CHANNEL_ID)
      .filter((m) => m.meta?.fromTaskId === failTask.id)
    assert.equal(failBubbles.length, 1, 'Worker 异常失败应仅向聊天流推送 1 条失败通知气泡')
    assert.equal(failBubbles[0].meta?.taskState, 'failed')
    assert.match(failBubbles[0].content, /503|出错/)

    // 3. Worker succeeding to ready also removes handle from workers.handles
    workerShouldSucceed = true
    const { task: okTask, done: okDone } = ctx.walnut.workers.dispatchTask({
      id: 'task-llm-ok',
      title: '测试成功任务',
      originMessage: '执行一个会成功的任务',
    })
    const settledOk = await okDone
    assert.equal(settledOk.status, 'ready')
    assert.equal(ctx.walnut.workers.handles.has(okTask.id), false)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('PhoneLiveHub: terminal cleanup and dispose evict cached JPEG buffers and states', async () => {
  const listeners = new Map()
  const fakeCtx = {
    on(event, fn) {
      let set = listeners.get(event)
      if (!set) {
        set = new Set()
        listeners.set(event, set)
      }
      set.add(fn)
      return () => set.delete(fn)
    },
    emit(event, payload) {
      for (const fn of listeners.get(event) ?? []) fn(payload)
    },
  }

  const hub = new PhoneLiveHub(fakeCtx, {
    bridge: { isConfigured: () => false },
    terminalCleanupGraceMs: 20,
  })
  try {
    hub.cacheFrame('task-1', { buffer: Buffer.from([0xff, 0xd8, 0xff, 0xd9]), contentType: 'image/jpeg', frameSeq: 1 })
    assert.equal(hub.frames.has('task-1'), true)
    assert.equal(hub.states.has('task-1'), true)

    fakeCtx.emit('walnut/task-updated', { task: { id: 'task-1', status: 'ready' } })
    await new Promise((r) => setTimeout(r, 50))
    assert.equal(hub.frames.has('task-1'), false)
    assert.equal(hub.states.has('task-1'), false)

    hub.cacheFrame('task-2', { buffer: Buffer.from([0xff, 0xd8, 0xff, 0xd9]), contentType: 'image/jpeg', frameSeq: 1 })
    assert.equal(hub.frames.has('task-2'), true)
  } finally {
    hub.dispose()
  }
  assert.equal(hub.frames.size, 0)
  assert.equal(hub.states.size, 0)
})

test('WalnutDreamWorker: skips writing memories and keeps drafts pending when callRsiModelJson returns null', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-dream-stab-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      agentOptions: { provider: 'mock-fail', model: 'fail-model' },
      workerAgentOptions: { provider: 'mock-fail', model: 'fail-model' },
    })

    ctx.llm.registerAdapter(['mock-fail'], new ErrorAdapter(function* () {
      throw new Error('network offline during dream')
    }))

    const draftId = ctx.walnut.store.addRsiDraft({
      kind: 'memory_hints',
      payload: {
        hints: [{ text: '断网时不该直接落库的草稿', kind: 'fact', longTerm: false }],
      },
    })

    const worker = new WalnutDreamWorker(ctx, ctx.walnut.store, {
      route: { provider: 'mock-fail', model: 'fail-model' },
    })
    const result = await worker.run()
    assert.equal(result.status, 'done')

    // Zero memories written from failed model call
    assert.equal(ctx.walnut.store.listMemories().length, 0)

    // Draft remains pending for next retry
    const pendingDrafts = ctx.walnut.store.listRsiDrafts({ status: 'pending' })
    assert.ok(pendingDrafts.some((d) => d.id === draftId), 'memory_hints draft should remain pending for retry')

    const runRecord = ctx.walnut.store.getRsiRun(result.runId)
    assert.equal(runRecord.notes.memorySkippedReason, 'model_call_failed')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('WalnutStore: safeJsonParse survives corrupted JSON rows, pruneOldLogs trims 5 log tables safely, and listSummaries caps default limit', () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-store-prune-'))
  const dbPath = join(dir, 'walnut.db')
  const store = new WalnutStore(dbPath)
  try {
    // 1. Corrupted JSON rows do not crash reads
    const msg = store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: 'hi', meta: { ok: true } })
    store.db.prepare('UPDATE messages SET meta = ? WHERE id = ?').run('{broken-json', msg.id)
    assert.equal(store.getMessageById(msg.id).meta, null)
    assert.equal(store.listMessages(EVERYTHING_CHANNEL_ID)[0].meta, null)
    assert.equal(store.listMessagesFrom(EVERYTHING_CHANNEL_ID, 0)[0].meta, null)

    const task = store.createTask({ title: '坏JSON任务', originMessage: 'test' })
    store.recordTaskReport(task.id, { state: 'progress', message: 'step 1' })
    store.db.prepare('UPDATE tasks SET checklist = ?, question = ?, artifacts = ? WHERE id = ?')
      .run('{bad', '{bad', '{bad', task.id)
    store.db.prepare('UPDATE task_reports SET question = ?, artifacts = ? WHERE task_id = ?')
      .run('{bad', '{bad', task.id)
    const loadedTask = store.getTask(task.id)
    assert.deepEqual(loadedTask.checklist, [])
    assert.equal(loadedTask.question, null)
    assert.deepEqual(loadedTask.artifacts, [])
    const reports = store.listTaskReports(task.id)
    assert.equal(reports[0].question, null)
    assert.deepEqual(reports[0].artifacts, [])

    const draftId = store.addRsiDraft({ kind: 'memory_hints', payload: { a: 1 } })
    store.db.prepare('UPDATE rsi_drafts SET payload = ? WHERE id = ?').run('not-json', draftId)
    assert.deepEqual(store.listRsiDrafts({ status: 'pending' })[0].payload, {})

    store.upsertSkillRecord({ name: 'bad-skill', outcomes: [1] })
    store.db.prepare('UPDATE skill_records SET outcomes = ? WHERE name = ?').run('[bad', 'bad-skill')
    assert.deepEqual(store.getSkillRecord('bad-skill').outcomes, [])

    const run = store.createRsiRun({ trigger: 'test', notes: { a: 1 } })
    store.db.prepare('UPDATE rsi_runs SET notes = ? WHERE id = ?').run('{bad', run.id)
    assert.deepEqual(store.getRsiRun(run.id).notes, {})
    assert.deepEqual(store.listRsiRuns()[0].notes, {})

    store.createRsiSnapshot({ runId: run.id, payload: { ok: true } })
    store.db.prepare('UPDATE rsi_snapshots SET payload = ? WHERE run_id = ?').run('{bad', run.id)
    assert.deepEqual(store.getRsiSnapshot(run.id).payload, {})

    // 2. pruneOldLogs trims 5 tables while keeping newest rows and all pending rsi_drafts
    for (let i = 0; i < 8; i++) {
      store.appendAmbientEvent({ id: `ev-${i}`, kind: 'ambient_speech', text: `speech ${i}` })
      store.addPhoneTrace({ taskId: task.id, tool: 'tap', target: `t-${i}` })
      store.addRsiSignal({ kind: 'correction', detail: `sig-${i}` })
      store.addRsiDraft({ kind: 'memory_hints', payload: { idx: i }, status: 'consumed' })
      store.addRsiDraft({ kind: 'memory_hints', payload: { idx: i }, status: 'pending' })
    }
    const pruned = store.pruneOldLogs({
      ambientEvents: 5,
      phoneTraces: 4,
      rsiSignals: 3,
      rsiDrafts: 2,
      rsiSnapshots: 1,
    })
    assert.equal(pruned.ambientEvents, 3)
    assert.equal(pruned.phoneTraces, 4)
    assert.equal(pruned.rsiSignals, 5)
    assert.equal(pruned.rsiDrafts, 6)
    assert.equal(store.db.prepare('SELECT COUNT(*) AS c FROM ambient_events').get().c, 5)
    assert.equal(store.db.prepare('SELECT COUNT(*) AS c FROM phone_traces').get().c, 4)
    assert.equal(store.db.prepare('SELECT COUNT(*) AS c FROM rsi_signals').get().c, 3)
    assert.equal(store.db.prepare("SELECT COUNT(*) AS c FROM rsi_drafts WHERE status != 'pending'").get().c, 2)
    // Pending drafts (1 original + 8 new = 9) are completely untouched
    assert.equal(store.db.prepare("SELECT COUNT(*) AS c FROM rsi_drafts WHERE status = 'pending'").get().c, 9)

    // 3. listSummaries & listSummaryTitles enforce default limit=200 and accept custom limit
    for (let i = 0; i < 6; i++) {
      store.upsertSummary({ title: `摘要-${i}`, content: `正文-${i}` })
    }
    assert.equal(store.listSummaries({ limit: 3 }).length, 3)
    assert.equal(store.listSummaryTitles({ limit: 4 }).length, 4)
    assert.equal(store.listSummaries().length, 6)

    // 4. Constructor automatically prunes rsi_snapshots to latest 30 on startup
    for (let i = 0; i < 35; i++) {
      store.createRsiSnapshot({ runId: run.id + i + 1, payload: { i } })
    }
    assert.equal(store.db.prepare('SELECT COUNT(*) AS c FROM rsi_snapshots').get().c, 36)
  } finally {
    store.close()
  }

  const reopened = new WalnutStore(dbPath)
  try {
    assert.equal(reopened.db.prepare('SELECT COUNT(*) AS c FROM rsi_snapshots').get().c, 30)
  } finally {
    reopened.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('WalnutSummaryOrganizer: does not advance summary_cursors on LLM error/abort (step 1 or step 2), advances only after normal completion', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-org-stab-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      agentOptions: { provider: 'mock-org', model: 'org-model' },
      workerAgentOptions: { provider: 'mock-org', model: 'org-model' },
    })

    let mode = 'step1-error'
    let callCount = 0
    ctx.llm.registerAdapter(['mock-org'], new ErrorAdapter(function* () {
      callCount += 1
      if (mode === 'step1-error') {
        throw new Error('network offline during triage')
      }
      if (mode === 'step2-error') {
        if (callCount === 1) {
          const text = JSON.stringify({ action: 'update', target_id: 'sum-existing', notes: '新增预算' })
          yield { type: 'block-start', index: 0, blockType: 'text' }
          yield { type: 'text-delta', index: 0, delta: text }
          yield { type: 'block-end', index: 0, block: { type: 'text', text } }
          yield { type: 'finish', reason: { kind: 'stop' } }
          return
        }
        throw new Error('network offline during merge')
      }
      const text = JSON.stringify({ action: 'ignore' })
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, delta: text }
      yield { type: 'block-end', index: 0, block: { type: 'text', text } }
      yield { type: 'finish', reason: { kind: 'stop' } }
    }))

    const store = ctx.walnut.store
    store.upsertSummary({ id: 'sum-existing', title: '云南旅行计划', content: '> 初步计划' })
    let lastMsgId = 0
    for (let i = 0; i < 4; i++) {
      const m = store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: i % 2 === 0 ? 'user' : 'assistant', content: `消息 ${i}` })
      lastMsgId = m.id
    }

    const organizer = new WalnutSummaryOrganizer(ctx, store, {
      minNewMessages: 4,
      route: { provider: 'mock-org', model: 'org-model' },
    })

    // 1. Step 1 LLM error -> cursor must NOT advance
    const r1 = await organizer.maybeOrganizeChannel(EVERYTHING_CHANNEL_ID)
    assert.equal(r1.action, 'error')
    assert.equal(store.getSummaryCursor(EVERYTHING_CHANNEL_ID), 0)

    // 2. Step 1 returns update, Step 2 merge fails -> cursor must NOT advance
    mode = 'step2-error'
    callCount = 0
    const r2 = await organizer.maybeOrganizeChannel(EVERYTHING_CHANNEL_ID)
    assert.equal(r2.action, 'error')
    assert.equal(store.getSummaryCursor(EVERYTHING_CHANNEL_ID), 0)

    // 3. Recovery: model returns normal ignore -> cursor advances to lastMsgId
    mode = 'ok-ignore'
    callCount = 0
    const r3 = await organizer.maybeOrganizeChannel(EVERYTHING_CHANNEL_ID)
    assert.equal(r3.action, 'ignore')
    assert.equal(store.getSummaryCursor(EVERYTHING_CHANNEL_ID), lastMsgId)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('createWalnutRuntime: does not mount unimplemented abstract CredentialProvider and resolves DEEPSEEK_API_KEY from env', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-cred-ref-'))
  const prevKey = process.env.DEEPSEEK_API_KEY
  process.env.DEEPSEEK_API_KEY = 'sk-test-env-credential-000'
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: ':memory:',
      sessionsDir: join(dir, 'sessions'),
      rsi: false,
      autoOrganizeSummaries: false,
    })
    const credSvc = ctx.get('credentials')
    assert.ok(credSvc === undefined || typeof credSvc.resolve === 'function',
      'ctx.credentials must not be an unimplemented abstract base without resolve()')
    const resolved = await resolveCredentialRef(ctx, 'DEEPSEEK_API_KEY')
    assert.equal(resolved, 'sk-test-env-credential-000')
  } finally {
    if (prevKey === undefined) delete process.env.DEEPSEEK_API_KEY
    else process.env.DEEPSEEK_API_KEY = prevKey
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('WalnutStore: generates printable ASCII IDs/dshSessionIds for Chinese titles and migrates legacy non-ASCII rows', () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-ascii-sid-'))
  const dbPath = join(dir, 'walnut.db')
  const asciiRe = /^[\x21-\x7E]+$/

  const store = new WalnutStore(dbPath)
  try {
    const ch = store.createSubChannel({ name: '周末咖啡日记' })
    const task = store.createTask({ title: '快速整理3条防晒贴士', originMessage: '整理一下' })
    assert.match(ch.id, asciiRe)
    assert.match(ch.dshSessionId, asciiRe)
    assert.ok(ch.dshSessionId.startsWith('walnut-ch-'))
    assert.match(task.id, asciiRe)
    assert.match(task.dshSessionId, asciiRe)
    assert.ok(task.dshSessionId.startsWith('walnut-task-'))

    // Simulate legacy pre-fix rows containing Chinese characters in dsh_session_id
    store.db.prepare(`UPDATE channels SET dsh_session_id = ? WHERE id = ?`).run('walnut-ch-周末咖啡日记', ch.id)
    store.db.prepare(`UPDATE tasks SET dsh_session_id = ? WHERE id = ?`).run('walnut-task-快速整理', task.id)
  } finally {
    store.close()
  }

  const migrated = new WalnutStore(dbPath)
  try {
    const chRow = migrated.db.prepare(`SELECT id, dsh_session_id AS dshSessionId FROM channels WHERE id != ?`).get(EVERYTHING_CHANNEL_ID)
    const taskRow = migrated.db.prepare(`SELECT id, dsh_session_id AS dshSessionId FROM tasks`).get()
    assert.match(chRow.dshSessionId, asciiRe)
    assert.ok(chRow.dshSessionId.startsWith('walnut-ch-'))
    assert.match(taskRow.dshSessionId, asciiRe)
    assert.ok(taskRow.dshSessionId.startsWith('walnut-task-'))
  } finally {
    migrated.close()
    rmSync(dir, { recursive: true, force: true })
  }
})
