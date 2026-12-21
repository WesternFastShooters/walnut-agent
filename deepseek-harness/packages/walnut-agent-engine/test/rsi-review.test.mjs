import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { createWalnutRuntime, EVERYTHING_CHANNEL_ID, WalnutReviewWorker, WalnutStore } from '../src/index.mjs'
import { traceTarget } from '../src/plugins/phone-tools.mjs'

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

const REVIEW_JSON = JSON.stringify({
  memory_hints: [{ text: '这两天上火，吃清淡一点', kind: 'state', long_term: false, ttl_days: 3 }],
  skill_candidate: {
    name: '美团下单',
    app: '美团',
    sections: { entry: '首页搜索', steps: '1. 搜索\n2. 选门店\n3. 提交', done: '出现待支付' },
  },
  app_lessons: [{ app: '美团', lesson: '下单前有弹窗要关掉' }],
  skill_outcomes: [],
})

test('复盘 Worker 只写草稿本：正式记忆一条不动，手机步骤 <3 不收技能', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-review-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const { store } = ctx.walnut
    store.addMemory('回答必须结论先行')

    const adapter = new ScriptedAdapter(() => textChunks(REVIEW_JSON))
    ctx.llm.registerAdapter(['mock'], adapter)

    const worker = new WalnutReviewWorker(ctx, store, { route: { provider: 'mock', model: 'mock-v1' } })
    const task = store.createTask({
      id: 'task-1',
      channelId: EVERYTHING_CHANNEL_ID,
      title: '在美团点一份清淡的粥',
      originMessage: '这两天上火，帮我点一份清淡的粥',
      status: 'working',
    })
    store.recordTaskReport(task.id, { state: 'ready', message: '已下单一份蔬菜粥。' })

    // 只有 2 步手机操作：不够 3 步，技能候选必须被代码丢掉
    store.addPhoneTrace({ taskId: task.id, tool: 'phone_open', appName: '美团' })
    store.addPhoneTrace({ taskId: task.id, tool: 'phone_tap', appName: '美团', target: '搜索' })

    await worker.reviewTask(task.id)

    const drafts = store.listRsiDrafts({ status: 'pending' })
    const kinds = drafts.map((draft) => draft.kind).sort()
    assert.deepEqual(kinds, ['app_lessons', 'memory_hints'])
    assert.equal(store.listMemories().length, 1, '复盘绝不允许写正式记忆')
    assert.equal(store.listSkillRecords().length, 0)

    // 补到 3 步后，办成的任务才收技能
    store.addPhoneTrace({ taskId: task.id, tool: 'phone_tap', appName: '美团', target: '提交订单' })
    const worker2 = new WalnutReviewWorker(ctx, store, { route: { provider: 'mock', model: 'mock-v1' } })
    await worker2.reviewTask(task.id)
    assert.ok(store.listRsiDrafts({ status: 'pending' }).some((draft) => draft.kind === 'skill_candidate'))
    worker.dispose()
    worker2.dispose()
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('手机轨迹只记工具/App/目标元素/成败，绝不记输入文字', () => {
  assert.equal(traceTarget('phone_tap', { text: '提交订单' }), '提交订单')
  assert.equal(traceTarget('phone_tap', { id: 3 }), '#3')
  assert.equal(traceTarget('phone_type', { text: '我的银行卡密码是123456' }), '')
  assert.equal(traceTarget('phone_scroll', { direction: 'up' }), 'up')
  assert.equal(traceTarget('phone_open', { app: '美团' }), '美团')
  assert.equal(traceTarget('phone_intent', { kind: 'alarm', message: '吃药' }), 'alarm')

  const store = new WalnutStore(':memory:')
  store.addPhoneTrace({ taskId: 't1', tool: 'phone_open', appName: '美团' })
  const [trace] = store.listPhoneTraces('t1')
  assert.equal(trace.tool, 'phone_open')
  assert.equal(trace.target, '')
  assert.equal(trace.ok, true)
  assert.equal(store.countPhoneSteps('t1'), 1)
  store.close()
})

test('隐式反馈：纠正话术与 24 小时内重复要求都会记信号', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-signal-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const { store } = ctx.walnut
    ctx.llm.registerAdapter(['mock'], new ScriptedAdapter(() => textChunks('好的')))

    const say = (content) => {
      const message = store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content })
      ctx.emit('walnut/message-created', { message })
    }
    say('不对，我要的是明天的')
    say('帮我查下丽江机票')
    say('帮我查下丽江机票')

    const signals = store.listRsiSignals({ from: 0, to: Date.now() + 1000 })
    assert.ok(signals.some((signal) => signal.kind === 'correction'))
    assert.ok(signals.some((signal) => signal.kind === 'repeat'))
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('复盘 Worker：把试用中技能带给模型，并监听 task-handback 入队', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-trial-handback-'))
  let ctx
  let seenPrompt = ''
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const { store } = ctx.walnut
    store.upsertSkillRecord({
      name: 'learned-meituan-order',
      path: join(dir, 'skills', 'learned-meituan-order.md'),
      status: 'trial',
    })
    ctx.llm.registerAdapter(['mock'], new ScriptedAdapter((req) => {
      seenPrompt = (req.messages ?? [])
        .flatMap((m) => m.content ?? [])
        .map((b) => b.text ?? '')
        .join('\n')
      return textChunks(JSON.stringify({
        memory_hints: [],
        skill_candidate: null,
        app_lessons: [],
        skill_outcomes: [{ name: 'learned-meituan-order', outcome: 'ok' }],
      }))
    }))

    const worker = new WalnutReviewWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
    })
    worker.attach()

    const task = store.createTask({
      id: 'task-handback-1',
      channelId: EVERYTHING_CHANNEL_ID,
      title: '帮我在美团点单',
      originMessage: '美团帮我再点一次',
      status: 'needs_input',
    })
    ctx.emit('walnut/task-handback', { taskId: task.id })
    await worker.drainNow()
    // drainNow 在已有并发 #drain 运行时会直接返回，短等一轮事件循环确保落盘
    for (let i = 0; i < 20 && worker.running; i++) {
      await new Promise((r) => setTimeout(r, 10))
    }

    assert.match(seenPrompt, /learned-meituan-order（试用中）/)
    const drafts = store.listRsiDrafts({ status: 'pending' })
    assert.ok(drafts.some((d) => d.kind === 'skill_outcomes'))
    worker.dispose()
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
