import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import {
  createWalnutRuntime,
  WalnutDreamWorker,
  WalnutDreamScheduler,
  WalnutRollbackMonitor,
} from '../src/index.mjs'
import { DAY_MS, skillFolderName, TRIAL_SKILL_NOTICE } from '../src/rsi/rules.mjs'

function textChunks(text) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens: 10, outputTokens: 10 } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

class ScriptedAdapter extends LlmAdapter {
  constructor(handler) {
    super()
    this.handler = handler
    this.requests = []
  }

  async resolveModel(provider, model) {
    return { provider, id: model, name: model, context: { contextWindow: 128_000 }, defaultMaxTokens: 8_000 }
  }

  async *stream(options) {
    this.requests.push(options)
    for (const chunk of await this.handler(options, this.requests.length)) yield chunk
  }
}

function lastUserText(options) {
  const user = [...options.messages].reverse().find((message) => message.role === 'user')
  return user?.content?.map((block) => block.text).join('') ?? ''
}

async function makeRuntime(dir, handler) {
  const ctx = await createWalnutRuntime({
    dbPath: join(dir, 'walnut.db'),
    sessionsDir: join(dir, 'sessions'),
    dataDir: dir,
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    rsi: false,
    agentOptions: { provider: 'mock', model: 'mock-v1' },
  })
  ctx.llm.registerAdapter(['mock'], new ScriptedAdapter(handler))
  return ctx
}

test('端到端：白天写草稿 → 夜里做梦 → 只有带到期日的近期状态变，长期偏好不动 → 到期自动消失', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-dream-'))
  let ctx
  try {
    ctx = await makeRuntime(dir, (options) => {
      const user = lastUserText(options)
      if (user.includes('候选新写入的记忆')) return textChunks('{"conflicting_ids":[]}')
      if (user.includes('本次草稿本里的新线索')) {
        return textChunks(JSON.stringify({
          ops: [{ action: 'add', text: '这两天上火，吃清淡一点', kind: 'state', ttl_days: 3, reason: '一次性' }],
        }))
      }
      return textChunks('{}')
    })
    const { store } = ctx.walnut
    store.addMemory('回答必须结论先行')

    store.addRsiDraft({
      kind: 'memory_hints',
      payload: { hints: [{ text: '这两天上火，吃清淡一点', kind: 'state', longTerm: false, ttlDays: 3 }] },
    })

    const dream = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot: join(dir, 'skills'),
    })
    const result = await dream.run()
    assert.equal(result.status, 'done')

    const memories = store.listActiveMemories()
    assert.equal(memories.length, 2)
    const preference = memories.find((memory) => memory.content.includes('结论先行'))
    assert.equal(preference.kind, 'fact', '原有长期记忆不被改写类型')
    const state = memories.find((memory) => memory.content.includes('清淡'))
    assert.equal(state.kind, 'state')
    assert.ok(state.expiresAt > Date.now() + 2 * DAY_MS)
    assert.ok(state.expiresAt <= Date.now() + 3 * DAY_MS)

    const injected = store.formatCoreMemory()
    assert.ok(injected.includes('【事实】'))
    assert.ok(injected.includes('【近期状态】'))
    assert.ok(injected.includes('到期'))

    // 3 天后：短期状态自动消失，长期偏好还在
    store.db.prepare('UPDATE memories SET expires_at = ? WHERE id = ?').run(Date.now() - 1000, state.id)
    const removed = store.purgeExpiredStateMemories()
    assert.equal(removed, 1)
    const after = store.listActiveMemories()
    assert.equal(after.length, 1)
    assert.ok(after[0].content.includes('结论先行'))
    assert.equal(store.listRsiDrafts({ status: 'pending' }).length, 0, '消费过的草稿要标记掉')
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('证据门槛：同一条证据累计到 3 次且跨 2 天才升级为长期偏好', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-evidence-'))
  let ctx
  try {
    ctx = await makeRuntime(dir, (options) => {
      const user = lastUserText(options)
      if (user.includes('候选新写入的记忆')) return textChunks('{"conflicting_ids":[]}')
      if (user.includes('本次草稿本里的新线索')) {
        return textChunks(JSON.stringify({ ops: [{ action: 'add', text: '主人晚上不喜欢被打扰', kind: 'preference' }] }))
      }
      return textChunks('{}')
    })
    const { store } = ctx.walnut
    const dream = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot: join(dir, 'skills'),
    })

    const hintDraft = () => store.addRsiDraft({
      kind: 'memory_hints',
      payload: { hints: [{ text: '主人晚上不喜欢被打扰', kind: 'preference', longTerm: true }] },
    })

    hintDraft()
    await dream.run()
    let memory = store.listMemories().find((row) => row.content.includes('被打扰'))
    assert.equal(memory.kind, 'state', '第一次证据不足，只能先记成短期状态')
    assert.equal(memory.evidenceCount, 1)

    // 把首次证据时间往前挪两天，模拟真实的时间跨度
    store.db.prepare('UPDATE memories SET first_evidence_at = ? WHERE id = ?').run(Date.now() - 2 * DAY_MS, memory.id)
    hintDraft()
    await dream.run()
    memory = store.getMemory(memory.id)
    assert.equal(memory.evidenceCount, 2)
    assert.equal(memory.kind, 'state')

    hintDraft()
    await dream.run()
    memory = store.getMemory(memory.id)
    assert.equal(memory.evidenceCount, 3)
    assert.equal(memory.kind, 'preference', '3 次跨 2 天，升级为长期偏好')
    assert.equal(memory.expiresAt, null)
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('技能：起草 trial → 办成一次转正 → 最近 3 次里 2 次不灵停用；App 注意事项先试用', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-skill-'))
  let ctx
  try {
    ctx = await makeRuntime(dir, () => textChunks('{"conflicting_ids":[]}'))
    const { store } = ctx.walnut
    const skillsRoot = join(dir, 'skills')
    const dream = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot,
    })

    store.addRsiDraft({
      kind: 'skill_candidate',
      payload: {
        name: '美团下单',
        app: '美团',
        sections: { entry: '首页搜索', steps: '1. 搜索\n2. 选门店\n3. 提交', done: '出现待支付' },
      },
    })
    store.addRsiDraft({
      kind: 'app_lessons',
      payload: { lessons: [{ app: '美团', lesson: '下单前有弹窗要关掉' }] },
    })
    await dream.run()

    const folder = skillFolderName('美团下单')
    const record = store.getSkillRecord(folder)
    assert.equal(record.status, 'trial')
    assert.ok(existsSync(record.path))
    assert.ok(readFileSync(record.path, 'utf8').includes(TRIAL_SKILL_NOTICE))
    assert.ok(store.formatAppNotes().includes('下单前有弹窗要关掉'))

    const outcome = (value) => store.addRsiDraft({
      kind: 'skill_outcomes',
      payload: { outcomes: [{ name: folder, outcome: value }] },
    })

    outcome('ok')
    await dream.run()
    assert.equal(store.getSkillRecord(folder).status, 'active')
    assert.ok(!readFileSync(record.path, 'utf8').includes(TRIAL_SKILL_NOTICE), '转正后去掉试用提示')

    outcome('failed')
    await dream.run()
    assert.equal(store.getSkillRecord(folder).status, 'active')

    outcome('failed')
    await dream.run()
    assert.equal(store.getSkillRecord(folder).status, 'paused')
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('离线验收：跟用户明确说过的话冲突的新记忆当场退回', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-verify-'))
  let ctx
  try {
    ctx = await makeRuntime(dir, (options) => {
      const user = lastUserText(options)
      if (user.includes('候选新写入的记忆')) {
        const matched = user.match(/\[#(\d+)\]/)
        return textChunks(JSON.stringify({ conflicting_ids: matched ? [Number(matched[1])] : [] }))
      }
      if (user.includes('本次草稿本里的新线索')) {
        return textChunks(JSON.stringify({ ops: [{ action: 'add', text: '主人喜欢喝冰美式', kind: 'fact' }] }))
      }
      return textChunks('{}')
    })
    const { store } = ctx.walnut
    store.addMemory('主人不喝咖啡')
    store.appendMessage({ channelId: 'everything', role: 'user', content: '我不喝咖啡，别给我点' })

    store.addRsiDraft({
      kind: 'memory_hints',
      payload: { hints: [{ text: '主人喜欢喝冰美式', kind: 'fact' }] },
    })

    const dream = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot: join(dir, 'skills'),
    })
    const result = await dream.run()
    assert.equal(result.status, 'done')
    assert.equal(result.collected.reverted.length, 1)
    const memories = store.listMemories()
    assert.equal(memories.length, 1)
    assert.ok(memories[0].content.includes('不喝咖啡'))
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('调度：条件不满足不开跑；被打断保存断点，条件恢复后从断点续跑', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-schedule-'))
  let ctx
  try {
    let hold = null
    ctx = await makeRuntime(dir, async (options) => {
      const user = lastUserText(options)
      if (user.includes('本次草稿本里的新线索')) {
        if (hold) await hold
        return textChunks('{"ops":[]}')
      }
      return textChunks('{"conflicting_ids":[]}')
    })
    const { store } = ctx.walnut
    const dream = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot: join(dir, 'skills'),
    })
    const scheduler = new WalnutDreamScheduler(ctx, store, {
      dreamWorker: dream,
      window: { startHour: 0, endHour: 8 },
      checkIntervalMs: 3_600_000,
    })

    const night = new Date(2026, 2, 1, 3, 0, 0).getTime()
    const idle = { charging: true, screenOn: false, network: true, idle: true }

    const denied = await scheduler.tick({ now: night, deviceState: { ...idle, charging: false } })
    assert.equal(denied.started, false)
    assert.equal(denied.reason, 'not-charging')

    const daytime = new Date(2026, 2, 1, 15, 0, 0).getTime()
    const denied2 = await scheduler.tick({ now: daytime, deviceState: idle })
    assert.equal(denied2.reason, 'outside-window')

    // 让做梦卡在记忆阶段，然后模拟用户发消息打断
    store.addRsiDraft({
      kind: 'memory_hints',
      payload: { hints: [{ text: '夜里不打扰', kind: 'state' }] },
    })
    let release
    hold = new Promise((resolve) => { release = resolve })
    const runningPromise = scheduler.tick({ now: night, deviceState: idle })
    await new Promise((resolve) => setTimeout(resolve, 20))
    scheduler.pause('user-message')
    release()
    const interrupted = await runningPromise
    assert.equal(interrupted.status, 'paused')
    const pausedRun = store.getLastDreamRun({ statuses: ['paused'] })
    assert.ok(pausedRun)
    assert.equal(pausedRun.status, 'paused')

    // 条件恢复后从断点续跑，最终跑完
    hold = null
    const resumed = await scheduler.tick({ now: night + 60_000, deviceState: idle })
    assert.equal(resumed.started, true)
    assert.equal(resumed.status, 'done')
    assert.equal(store.listRsiDrafts({ status: 'pending' }).length, 0)
    scheduler.dispose()
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('调度：拿不到设备状态或 bridge 抛错一律不跑（no-device-state），48h 兜底断网/无状态也不跑', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-no-state-'))
  let ctx
  try {
    ctx = await makeRuntime(dir, () => textChunks('{"ops":[],"conflicting_ids":[]}'))
    const { store } = ctx.walnut
    const dream = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot: join(dir, 'skills'),
    })
    const night = new Date(2026, 2, 1, 3, 0, 0).getTime()
    const daytime = new Date(2026, 2, 1, 14, 0, 0).getTime()

    // 1. 未配置 deviceStateProvider
    const unconfigured = new WalnutDreamScheduler(ctx, store, {
      dreamWorker: dream,
      window: { startHour: 0, endHour: 8 },
    })
    const resUnconfigured = await unconfigured.tick({ now: night })
    assert.equal(resUnconfigured.started, false)
    assert.equal(resUnconfigured.reason, 'no-device-state')

    // 2. deviceStateProvider 返回 null
    const nullProvider = new WalnutDreamScheduler(ctx, store, {
      dreamWorker: dream,
      window: { startHour: 0, endHour: 8 },
      deviceStateProvider: async () => null,
    })
    const resNull = await nullProvider.tick({ now: night })
    assert.equal(resNull.started, false)
    assert.equal(resNull.reason, 'no-device-state')

    // 3. deviceStateProvider 抛错（请求失败/超时）
    const throwingProvider = new WalnutDreamScheduler(ctx, store, {
      dreamWorker: dream,
      window: { startHour: 0, endHour: 8 },
      deviceStateProvider: async () => { throw new Error('bridge timeout') },
    })
    const resThrow = await throwingProvider.tick({ now: night })
    assert.equal(resThrow.started, false)
    assert.equal(resThrow.reason, 'no-device-state')

    // 4. degraded 状态同样不得伪造开跑
    const degradedProvider = new WalnutDreamScheduler(ctx, store, {
      dreamWorker: dream,
      window: { startHour: 0, endHour: 8 },
      deviceStateProvider: async () => ({
        charging: true,
        screenOn: false,
        network: true,
        idle: true,
        degraded: true,
      }),
    })
    const resDegraded = await degradedProvider.tick({ now: night })
    assert.equal(resDegraded.started, false)
    assert.equal(resDegraded.reason, 'no-device-state')

    // 5. 超过 48 小时兜底：无设备状态或断网绝不开跑，有状态且充电+联网+闲置才开跑
    const oldRun = store.createRsiRun({ trigger: 'scheduled', phase: 'done' })
    store.updateRsiRun(oldRun.id, { status: 'done', finishedAt: daytime - 49 * 60 * 60 * 1000 })

    const fallbackNull = await nullProvider.tick({ now: daytime })
    assert.equal(fallbackNull.started, false)
    assert.equal(fallbackNull.reason, 'no-device-state')

    const offlineProvider = new WalnutDreamScheduler(ctx, store, {
      dreamWorker: dream,
      window: { startHour: 0, endHour: 8 },
      deviceStateProvider: async () => ({ charging: true, screenOn: false, network: false, idle: true }),
    })
    const fallbackOffline = await offlineProvider.tick({ now: daytime })
    assert.equal(fallbackOffline.started, false)
    assert.equal(fallbackOffline.reason, 'offline')

    const onlineProvider = new WalnutDreamScheduler(ctx, store, {
      dreamWorker: dream,
      window: { startHour: 0, endHour: 8 },
      deviceStateProvider: async () => ({ charging: true, screenOn: false, network: true, idle: true }),
    })
    const fallbackGo = await onlineProvider.tick({ now: daytime })
    assert.equal(fallbackGo.started, true)
    assert.equal(fallbackGo.status, 'done')

    unconfigured.dispose()
    nullProvider.dispose()
    throwingProvider.dispose()
    degradedProvider.dispose()
    offlineProvider.dispose()
    onlineProvider.dispose()
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('自动回滚：只撤回那次做梦改的条目，用户手动写的保留', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-rollback-'))
  let ctx
  try {
    ctx = await makeRuntime(dir, () => textChunks('{"ops":[]}'))
    const { store } = ctx.walnut
    const skillsRoot = join(dir, 'skills')

    const userMemory = store.insertMemoryRow({ content: '回答先给结论', kind: 'fact', source: 'user' })
    const run = store.createRsiRun({ trigger: 'test' })
    store.createRsiSnapshot({
      runId: run.id,
      payload: {
        memories: store.listMemories(),
        appNotes: [],
        skillRecords: [],
        skillFiles: [],
      },
    })

    // 做梦写了一条新记忆（打上 run 标记）
    const dreamt = store.insertMemoryRow({
      content: '主人喜欢早上六点跑步',
      kind: 'preference',
      source: 'dream',
      evidenceCount: 3,
      firstEvidenceAt: Date.now() - 3 * DAY_MS,
      lastEvidenceAt: Date.now(),
      rsiRunId: run.id,
    })
    const finishedAt = Date.now() - 4 * DAY_MS
    store.updateRsiRun(run.id, { status: 'done', rollbackStatus: 'pending', finishedAt })

    // 基线：前 7 天 10 个任务 4 个信号；观察期 6 个任务 6 个信号（明显上升）
    const at = (ms) => finishedAt + ms
    store.db.prepare(`UPDATE memories SET updated_at = ? WHERE id = ?`).run(at(-DAY_MS), userMemory.id)

    for (let i = 0; i < 10; i++) {
      store.createTask({ id: `base-${i}`, channelId: 'everything', title: `基线任务${i}`, status: 'ready' })
    }
    store.db.prepare(`UPDATE tasks SET updated_at = ? WHERE id LIKE 'base-%'`).run(at(-2 * DAY_MS))
    for (let i = 0; i < 4; i++) store.addRsiSignal({ kind: 'correction', createdAt: at(-3 * DAY_MS) })

    for (let i = 0; i < 6; i++) {
      store.createTask({ id: `cur-${i}`, channelId: 'everything', title: `观察任务${i}`, status: 'ready' })
    }
    store.db.prepare(`UPDATE tasks SET updated_at = ? WHERE id LIKE 'cur-%'`).run(at(DAY_MS))
    for (let i = 0; i < 6; i++) store.addRsiSignal({ kind: 'correction', createdAt: at(DAY_MS + i) })

    const monitor = new WalnutRollbackMonitor(ctx, store, { skillsRoot })
    const results = await monitor.maybeEvaluate({ now: Date.now() })
    assert.equal(results.length, 1)
    assert.equal(results[0].rolledBack, true)

    assert.equal(store.getMemory(dreamt.id), null, '做梦写的新条目被撤回')
    assert.ok(store.getMemory(userMemory.id), '用户手动写的条目必须保留')
    assert.equal(store.getRsiRun(run.id).rollbackStatus, 'rolled-back')
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('App 注意事项：当晚新写的不拿旧记录秒转正，等写入后真实成功才转正', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-appnote-trial-'))
  let ctx
  try {
    ctx = await makeRuntime(dir, () => textChunks('{"ops":[],"conflicting_ids":[]}'))
    const { store } = ctx.walnut

    // 写入教训之前，美团已有历史成功记录
    store.addPhoneTrace({ taskId: 'old-1', tool: 'phone_tap', appName: '美团', ok: true })
    store.addRsiDraft({
      kind: 'app_lessons',
      payload: { lessons: [{ app: '美团', lesson: '下单前先关广告弹窗' }] },
    })

    const worker = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot: join(dir, 'skills'),
    })
    await worker.run()

    const first = store.getAppNote('美团')
    assert.equal(first.status, 'trial', '新写的 App 注意事项不能当晚被旧轨迹秒转正')

    // 写入试用版之后，白天跑出一次真实成功
    await new Promise((r) => setTimeout(r, 10))
    store.addPhoneTrace({ taskId: 'new-1', tool: 'phone_tap', appName: '美团', ok: true })

    await worker.run()
    const second = store.getAppNote('美团')
    assert.equal(second.status, 'active', '试用期之后真实成功一次才转正')
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('断点续跑保留中断前写入记录：续跑后的 verify 仍能验收中断前的新记忆', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-resume-verify-'))
  let ctx
  let verifySeen = false
  try {
    ctx = await makeRuntime(dir, (req) => {
      if (req.purpose === 'rsi-dream-memory') {
        return textChunks(JSON.stringify({
          ops: [{ action: 'add', text: '主人很讨厌喝咖啡', kind: 'state', ttl_days: 3 }],
        }))
      }
      if (req.purpose === 'rsi-dream-verify') {
        verifySeen = true
        const prompt = (req.messages ?? []).flatMap((m) => m.content ?? []).map((b) => b.text ?? '').join('\n')
        const m = prompt.match(/\[#(\d+)\]/)
        return textChunks(JSON.stringify({ conflicting_ids: m ? [Number(m[1])] : [] }))
      }
      return textChunks('{"ops":[],"conflicting_ids":[]}')
    })
    const { store } = ctx.walnut
    store.appendMessage({ channelId: 'everything', role: 'user', content: '我每天都要喝美式咖啡' })
    store.addRsiDraft({
      kind: 'memory_hints',
      payload: { hints: [{ text: '主人很讨厌喝咖啡', kind: 'state', longTerm: false, ttlDays: 3 }] },
    })

    const worker = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot: join(dir, 'skills'),
    })

    // 第一段：跑完 memory 阶段后模拟中断（通过直接从 snapshot 跑到 memory 完成）
    const run = store.createRsiRun({ trigger: 'test', phase: 'snapshot' })
    const ac = new AbortController()
    // 在 memory 写入后、进入 skills 前通过拦截 updateRsiRun 触发 abort
    const origUpdate = store.updateRsiRun.bind(store)
    store.updateRsiRun = (id, patch) => {
      const res = origUpdate(id, patch)
      if (patch?.phase === 'skills') ac.abort('user-activity')
      return res
    }
    const paused = await worker.run({ run, signal: ac.signal, resumeFrom: 'snapshot' })
    store.updateRsiRun = origUpdate

    assert.equal(paused.status, 'paused')
    assert.equal(paused.phase, 'skills')
    assert.equal(store.listMemories().length, 1)

    // 第二段：从断点 skills 续跑，verify 必须仍能拿到中断前写入的 memoryId 并退回冲突条目
    const resumed = await worker.run({ run: store.getRsiRun(run.id), resumeFrom: 'skills' })
    assert.equal(resumed.status, 'done')
    assert.equal(verifySeen, true, '续跑后的 verify 必须检查中断前写入的新记忆')
    assert.equal(store.listMemories().length, 0, '冲突的新记忆被成功退回')
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
