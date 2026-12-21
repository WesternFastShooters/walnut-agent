import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { DatabaseSync } from 'node:sqlite'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import {
  createWalnutRuntime,
  WalnutStore,
  EVERYTHING_CHANNEL_ID,
  selectWindowCutIndex,
  estimateMessageTokens,
} from '../src/index.mjs'

class MockAdapter extends LlmAdapter {
  constructor(handler) {
    super()
    this.handler = handler
    this.requests = []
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
    this.requests.push(options)
    const chunks = await this.handler(options, this.requests.length)
    for (const chunk of chunks) {
      yield chunk
    }
  }
}

function textChunks(text, inputTokens = 120, outputTokens = 30) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens, outputTokens } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

function getSystemPromptText(request) {
  const sys = request.messages.find((m) => m.role === 'system')
  return sys?.content?.map((b) => b.text).join('') ?? ''
}

function getLastUserText(request) {
  const u = [...request.messages].reverse().find((m) => m.role === 'user')
  return u?.content?.map((b) => b.text).join('') ?? ''
}

test('KV-Cache safe systemPrompt: byte-identical within window, bounded summary catalog, volatile tasks & summary delta at tail without polluting SQLite', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-kv-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      maxActiveSummaryTitles: 5,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, channels } = ctx.walnut

    // 写入 2 张置顶摘要 + 12 张普通摘要，验证快照目录严格封顶（2 置顶 + 5 最近非置顶）
    store.upsertSummary({ id: 'sum-pin-1', title: '置顶长期偏好', content: '结论先行', pinned: true })
    store.upsertSummary({ id: 'sum-pin-2', title: '置顶工作规矩', content: '少废话', pinned: true })
    for (let i = 1; i <= 12; i++) {
      store.upsertSummary({
        id: `sum-act-${i}`,
        title: `普通主题卡片${i}`,
        content: `卡片${i}的正文内容`,
        pinned: false,
      })
      // 确保 updated_at 严格递增
      store.db.prepare(`UPDATE summaries SET updated_at = ? WHERE id = ?`).run(1000 + i * 10, `sum-act-${i}`)
    }

    const mock = new MockAdapter((options) => {
      const u = getLastUserText(options)
      const clean = u.split('\n\n<walnut-live-context>')[0]
      return textChunks(`回复：${clean}`)
    })
    ctx.llm.registerAdapter(['mock'], mock)

    // Turn 1: 拍定建窗快照
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '第一句你好')
    assert.equal(mock.requests.length, 1)
    const sys1 = getSystemPromptText(mock.requests[0])

    // 置顶卡全部在快照内，最近 5 张非置顶（8..12）在快照内，更早的（1..7）不在快照内
    assert.ok(sys1.includes('置顶长期偏好'))
    assert.ok(sys1.includes('置顶工作规矩'))
    assert.ok(sys1.includes('普通主题卡片12'))
    assert.ok(sys1.includes('普通主题卡片8'))
    assert.ok(!sys1.includes('普通主题卡片1\n') && !sys1.includes('[sum-act-1]'))
    assert.ok(sys1.includes('另有 7 张较早摘要'))
    // 第一轮时没有任何活跃任务和摘要增量，尾部仅附带当前本地时间（不污染 SQLite 原话）
    const turn1UserText = getLastUserText(mock.requests[0])
    assert.ok(turn1UserText.startsWith('第一句你好\n\n<walnut-live-context>'))
    assert.ok(turn1UserText.includes('### 当前时间'))
    assert.ok(!turn1UserText.includes('当前活跃后台任务'))
    assert.ok(!turn1UserText.includes('本窗内摘要卡片变更'))

    // 窗内高频变动：新建活跃任务 + 新增摘要 + 更新摘要 + 删除摘要
    store.createTask({
      id: 'task-flight',
      channelId: EVERYTHING_CHANNEL_ID,
      title: '查下周飞丽江机票',
      status: 'working',
    })
    store.updateTask('task-flight', { latestReport: '正在对比三家航司' })
    store.upsertSummary({ id: 'sum-new-1', title: '新开的丽江行程', content: '> 刚新建', pinned: false })
    store.upsertSummary({ id: 'sum-act-12', title: '普通主题卡片12-已改名', content: '> 更新后', pinned: false })
    store.deleteSummary('sum-act-1')

    // Turn 2: 同一热窗内继续对话
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '刚才那张机票查得咋样了')
    assert.equal(mock.requests.length, 2)
    const sys2 = getSystemPromptText(mock.requests[1])
    const user2Wire = getLastUserText(mock.requests[1])

    // 关键不变量 1：systemPrompt 在同一热窗内字节级完全一致（KV Cache 100% 命中）
    assert.equal(sys2, sys1, '同一热窗内即使任务和摘要大改，systemPrompt 也必须字节级不变')

    // 关键不变量 2：易变任务与摘要增量出现在发往 LLM 的消息尾部
    assert.ok(user2Wire.includes('<walnut-live-context>'))
    assert.ok(user2Wire.includes('查下周飞丽江机票'))
    assert.ok(user2Wire.includes('[新增] [sum-new-1] 新开的丽江行程'))
    assert.ok(user2Wire.includes('[更新] [sum-act-12] 普通主题卡片12-已改名'))
    assert.ok(user2Wire.includes('[删除] [sum-act-1] 普通主题卡片1'))

    // 关键不变量 3：SQLite 中保存的用户原话 100% 纯净，绝不带 <walnut-live-context>
    const persistedUsers = store.listMessages(EVERYTHING_CHANNEL_ID).filter((m) => m.role === 'user')
    assert.deepEqual(
      persistedUsers.map((m) => m.content),
      ['第一句你好', '刚才那张机票查得咋样了'],
    )

    // Turn 3: 没有新的摘要变动，验证已上报过的摘要增量不再重复刷屏，但活跃任务仍保鲜
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '好的继续')
    const sys3 = getSystemPromptText(mock.requests[2])
    const user3Wire = getLastUserText(mock.requests[2])
    assert.equal(sys3, sys1)
    assert.ok(user3Wire.includes('查下周飞丽江机票'))
    assert.ok(!user3Wire.includes('新开的丽江行程'), '已上报过的摘要增量不应在后续轮次重复注入')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Sliding window cut: topic-gap boundary selection, post-turn high-watermark zero-LLM rotation, fresh snapshot & lossless SQLite', async () => {
  // 1. 纯算法单元测试：验证 ±25% 缓冲带优先选择 ≥10 分钟的自然话题缝隙
  const baseTs = Date.UTC(2026, 4, 1, 9, 0, 0)
  const makeMsg = (id, role, text, offsetMin) => ({
    id,
    role,
    content: text,
    createdAt: baseTs + offsetMin * 60 * 1000,
  })
  // 每条约 45~50 tokens
  const chunk = '这是一段用于测试自然停顿边界的中文对话内容，确保长度合适。'.repeat(2)
  const sampleMsgs = [
    makeMsg(1, 'user', `旧话题A问：${chunk}`, 0),
    makeMsg(2, 'assistant', `旧话题A答：${chunk}`, 1),
    // 间隔 25 分钟！自然话题分界点
    makeMsg(3, 'user', `新话题B问：${chunk}`, 26),
    makeMsg(4, 'assistant', `新话题B答：${chunk}`, 27),
    makeMsg(5, 'user', `新话题B追问：${chunk}`, 28),
    makeMsg(6, 'assistant', `新话题B再答：${chunk}`, 29),
  ]
  const topicBTokens = sampleMsgs.slice(2).reduce((s, m) => s + estimateMessageTokens(m), 0)
  // 让 lowWatermark 设在 topicBTokens 的 0.9 倍附近（使 topicB 落在 ±25% 带内）
  const lowTarget = Math.round(topicBTokens * 0.88)
  const cutIdx = selectWindowCutIndex(sampleMsgs, {
    lowWatermarkTokens: lowTarget,
    topicGapMs: 10 * 60 * 1000,
  })
  assert.equal(cutIdx, 2, '应在 ±25% 缓冲带内优先选择 25 分钟的自然停顿点，而不是腰斩话题 B')

  // 2. 端到端运行时测试：回完间隙高水位触发异步零 LLM 切窗
  const dir = mkdtempSync(join(tmpdir(), 'walnut-window-high-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      lowWatermarkTokens: 110,
      highWatermarkTokens: 220,
      idleCutMs: 0,
      topicGapMs: 10 * 60 * 1000,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, channels } = ctx.walnut
    const cutEvents = []
    ctx.on('walnut/window-cut', (ev) => cutEvents.push(ev))

    const mock = new MockAdapter((options) => {
      const u = getLastUserText(options).split('\n\n<walnut-live-context>')[0]
      return textChunks(`收到并记下：${u.slice(0, 24)}。这里补充一段简短的助手回复内容以推动热窗增长。`)
    })
    ctx.llm.registerAdapter(['mock'], mock)

    const initialChannel = store.getChannel(EVERYTHING_CHANNEL_ID)
    const oldSessionId = initialChannel.dshSessionId

    // 连续多轮聊天，直到超过 highWatermarkTokens (220)
    const filler = '今天聊一段比较长的日常进展细节用于触发高水位滑窗切窗。'.repeat(2)
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, `第一轮标记OLD_MSG_1 ${filler}`)
    // 在旧窗期间新增一张摘要（切窗后应自动进入新窗的静态快照！）
    store.upsertSummary({ id: 'sum-mid-window', title: '切窗后应进头部快照的卡片', content: '> 重要进展', pinned: true })
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, `第二轮标记MID_MSG_2 ${filler}`)
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, `第三轮标记RECENT_MSG_3 ${filler}`)

    // 等待回完间隙的后台切窗完成
    await channels.waitForPendingCuts(EVERYTHING_CHANNEL_ID)

    // 验证确实触发了高水位异步切窗，且切窗过程零 LLM 调用（仍只有 3 次聊天调用）
    assert.ok(cutEvents.length >= 1, '超过高水位后应在回完间隙自动触发切窗')
    assert.equal(cutEvents[0].reason, 'high_watermark')
    assert.equal(mock.requests.length, 3, '切窗全程必须零 LLM 调用')

    const rotatedChannel = store.getChannel(EVERYTHING_CHANNEL_ID)
    assert.notEqual(rotatedChannel.dshSessionId, oldSessionId, '应轮换到全新的 DSH sessionId')
    assert.match(rotatedChannel.dshSessionId, /^everything-w\d+-\d+$/)
    assert.ok(rotatedChannel.windowStartMessageId > 0, 'window_start_message_id 应向前推进')

    // 下一句在新窗发出：验证 (a) 新窗 systemPrompt 已刷新包含新摘要；(b) 已灌入保留原话且不包含最旧滑出消息；(c) SQLite 历史 100% 完整
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '第四轮在新热窗继续聊')
    assert.equal(mock.requests.length, 4)

    const newWinReq = mock.requests[3]
    const newWinSys = getSystemPromptText(newWinReq)
    assert.ok(newWinSys.includes('切窗后应进头部快照的卡片'), '新热窗应拍定最新静态快照')

    const nonSysTexts = newWinReq.messages
      .filter((m) => m.role !== 'system')
      .map((m) => m.content.map((b) => b.text).join(''))
      .join('\n')
    assert.ok(!nonSysTexts.includes('OLD_MSG_1'), '已滑出旧窗的早期原话不应再带进新窗模型输入')
    assert.ok(nonSysTexts.includes('RECENT_MSG_3'), '刀口后保留的近期原话应零 LLM 灌入新窗')

    // SQLite 原始总账 8 条（4 问 + 4 答）一条不丢
    assert.equal(store.listMessages(EVERYTHING_CHANNEL_ID, { limit: 50 }).length, 8)

    // 验证重启后恢复轮换后的新 DSH 会话完全正常（v4 持久化格式合法）
    await ctx.walnut.dispose()
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const resumedMock = new MockAdapter(() => textChunks('重启后恢复正常。'))
    ctx.llm.registerAdapter(['mock'], resumedMock)
    const afterRestart = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '重启后的第一句')
    assert.equal(afterRestart.latestReply.content, '重启后恢复正常。')
    assert.equal(resumedMock.requests[0].sessionId, rotatedChannel.dshSessionId)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Idle timer window cut & idempotent SQLite migration for legacy DBs without window_start_message_id', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-idle-migration-test-'))
  const dbPath = join(dir, 'legacy.db')

  // 1. 先手工造一个没有 window_start_message_id 字段的旧库，验证 WalnutStore 幂等迁移
  const rawDb = new DatabaseSync(dbPath)
  rawDb.exec(`
    CREATE TABLE channels (
      id TEXT PRIMARY KEY,
      name TEXT NOT NULL,
      description TEXT NOT NULL DEFAULT '',
      parent_id TEXT,
      dsh_session_id TEXT NOT NULL UNIQUE,
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    );
    INSERT INTO channels (id, name, description, parent_id, dsh_session_id, created_at, updated_at)
    VALUES ('everything', 'Everything', 'legacy', NULL, 'walnut-ch-everything', 1000, 1000);
  `)
  rawDb.close()

  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath,
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      lowWatermarkTokens: 60,
      highWatermarkTokens: 2000,
      idleCutMs: 80, // 80ms 触发闲置切窗（验证 .unref() 定时器正常触发且不阻塞退出）
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, channels } = ctx.walnut
    const chBefore = store.getChannel(EVERYTHING_CHANNEL_ID)
    assert.equal(chBefore.windowStartMessageId, 0, '旧库迁移后 windowStartMessageId 应默认为 0')

    const cutEvents = []
    ctx.on('walnut/window-cut', (ev) => cutEvents.push(ev))

    const mock = new MockAdapter(() => textChunks('这是一段简短回复，用于让窗口超过低水位但远低于高水位。'))
    ctx.llm.registerAdapter(['mock'], mock)

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '第一句闲置测试消息：今天梳理一下周报和下周计划的初步思路。')
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '第二句闲置测试消息：顺便看看下个月的差旅安排和报销节点。')

    // 此时尚未超过 highWatermark (2000)，不会立刻切窗
    assert.equal(cutEvents.length, 0)

    // 等待闲置定时器（80ms）到期并在后台完成切窗
    for (let i = 0; i < 30 && cutEvents.length === 0; i++) {
      await new Promise((r) => setTimeout(r, 25))
    }
    await channels.waitForPendingCuts(EVERYTHING_CHANNEL_ID)

    assert.equal(cutEvents.length, 1, '闲置超时且超过低水位后应自动触发 idle 切窗')
    assert.equal(cutEvents[0].reason, 'idle')
    assert.equal(mock.requests.length, 2, '闲置切窗同样零 LLM 调用')
    assert.ok(store.getChannel(EVERYTHING_CHANNEL_ID).windowStartMessageId > 0)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('WalnutSummaryOrganizer 2-step scalability: Step 1 sends capped titles only (zero bodies), Step 2 loads only target card body on update', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-organizer-2step-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      summaryMinNewMessages: 2,
      summaryMaxCatalogTitles: 8,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, summaries } = ctx.walnut

    // 写入 2 张置顶卡 + 20 张非置顶卡，每张都带唯一正文标记，验证 Step 1 绝不泄露任何正文
    store.upsertSummary({
      id: 'sum-pin-trip',
      title: '云南旅游计划',
      content: '> 目标卡旧结论：SECRET_TARGET_BODY_YUNNAN\n- 大理洱海',
      pinned: true,
    })
    store.upsertSummary({
      id: 'sum-pin-pref',
      title: '饮食偏好',
      content: 'SECRET_OTHER_BODY_PREF 不吃香菜',
      pinned: true,
    })
    for (let i = 1; i <= 20; i++) {
      store.upsertSummary({
        id: `sum-old-${i}`,
        title: `历史卡片${i}`,
        content: `SECRET_OTHER_BODY_${i} 这是很长的正文内容`,
        pinned: false,
      })
      store.db.prepare(`UPDATE summaries SET updated_at = ? WHERE id = ?`).run(2000 + i * 10, `sum-old-${i}`)
    }

    const organizerPrompts = []
    const mock = new MockAdapter((options) => {
      assert.equal(options.purpose, 'summary-organizer')
      const userPrompt = options.messages.find((m) => m.role === 'user')?.content?.map((b) => b.text).join('') ?? ''
      organizerPrompts.push(userPrompt)

      // Step 2: 单卡定向合并
      if (userPrompt.includes('## 目标卡片当前正文')) {
        return textChunks(JSON.stringify({
          title: '云南旅游计划',
          content: '> 更新后结论：保留 SECRET_TARGET_BODY_YUNNAN 并新增预算 ¥5,000。\n- 大理洱海\n- 预算 ¥5,000',
        }))
      }

      // Step 1: 纯标题分流，仅返回 update + target_id + notes（不返回 content）
      return textChunks(JSON.stringify({
        action: 'update',
        target_id: 'sum-pin-trip',
        title: '云南旅游计划',
        notes: '补充预算上限 ¥5,000',
      }))
    })
    ctx.llm.registerAdapter(['mock'], mock)

    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '云南预算定在 5000 以内吧' })
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'assistant', content: '好，预算 ¥5,000 记下了。' })

    const res = await summaries.maybeOrganizeChannel(EVERYTHING_CHANNEL_ID)
    assert.equal(res.action, 'update')
    assert.equal(res.summary.id, 'sum-pin-trip')
    assert.match(res.summary.content, /5,000/)
    assert.match(res.summary.content, /SECRET_TARGET_BODY_YUNNAN/)

    // 验证精确发起了 2 次调用（Step 1 分流 + Step 2 单卡合并）
    assert.equal(organizerPrompts.length, 2)

    const step1Prompt = organizerPrompts[0]
    assert.ok(step1Prompt.includes('[sum-pin-trip] 📌 云南旅游计划'))
    assert.ok(step1Prompt.includes('历史卡片20'))
    assert.ok(!step1Prompt.includes('[sum-old-1]'), 'Step 1 标题目录必须按 maxCatalogTitles 封顶')
    assert.ok(!step1Prompt.includes('SECRET_TARGET_BODY_YUNNAN'), 'Step 1 绝不可传入任何卡片正文')
    assert.ok(!step1Prompt.includes('SECRET_OTHER_BODY_'), 'Step 1 绝不可传入任何其他卡片正文')

    const step2Prompt = organizerPrompts[1]
    assert.ok(step2Prompt.includes('SECRET_TARGET_BODY_YUNNAN'), 'Step 2 必须加载目标单卡正文')
    assert.ok(!step2Prompt.includes('SECRET_OTHER_BODY_'), 'Step 2 绝不可加载其他任何无关卡片正文')

    // 验证 organizeFromTaskReady 同样走两步流（Step 1 纯标题 + Step 2 仅单卡正文）
    const task = store.createTask({
      id: 'task-trip-tickets',
      channelId: EVERYTHING_CHANNEL_ID,
      title: '查云南机票价格',
      originMessage: '查下个月飞大理的机票',
      status: 'ready',
    })
    store.updateTask(task.id, { latestReport: '往返最低 ¥1,680' })
    const taskRes = await summaries.organizeFromTaskReady(store.getTask(task.id))
    assert.equal(taskRes.action, 'update')
    assert.equal(organizerPrompts.length, 4)
    assert.ok(!organizerPrompts[2].includes('SECRET_TARGET_BODY_YUNNAN'), 'Task Ready Step 1 也绝不可传入卡片正文')
    assert.ok(!organizerPrompts[2].includes('SECRET_OTHER_BODY_'))
    assert.ok(organizerPrompts[3].includes('SECRET_TARGET_BODY_YUNNAN'), 'Task Ready Step 2 应仅加载目标单卡正文')
    assert.ok(!organizerPrompts[3].includes('SECRET_OTHER_BODY_'))
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Enhanced SQLite recall_messages (date range & query-less browsing) and search_summaries tool', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-recall-search-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, channels } = ctx.walnut
    store.createSubChannel({ id: 'work', name: '工作频道', description: '项目讨论' })

    // 写入跨 3 个月份的消息
    store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'user',
      content: '四月去杭州看房子，押金 3000',
      createdAt: Date.UTC(2026, 3, 5, 10, 0, 0), // 2026-04-05
    })
    store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'user',
      content: '五月买了一把人体工学椅',
      createdAt: Date.UTC(2026, 4, 12, 14, 30, 0), // 2026-05-12
    })
    store.appendMessage({
      channelId: 'work',
      role: 'user',
      content: '五月项目评审确定上线排期',
      createdAt: Date.UTC(2026, 4, 15, 9, 0, 0), // 2026-05-15
    })
    store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'user',
      content: '六月去看演唱会',
      createdAt: Date.UTC(2026, 5, 20, 20, 0, 0), // 2026-06-20
    })

    // 写入多张摘要（含子频道专属卡与较早归档感卡片）
    store.upsertSummary({
      id: 'sum-house-old',
      channelId: EVERYTHING_CHANNEL_ID,
      title: '杭州租房合同要点',
      content: '> 押一付三，退租提前 30 天通知房东老张。',
      pinned: false,
    })
    store.upsertSummary({
      id: 'sum-work-only',
      channelId: 'work',
      title: '上线排期清单',
      content: '> 5 月 20 日灰度发布，房东无关。',
      pinned: false,
    })

    const evAgent = await channels.ensureAgent(EVERYTHING_CHANNEL_ID)
    const workAgent = await channels.ensureAgent('work')

    const recallTool = ctx.tools.get('recall_messages')
    const searchSumTool = ctx.tools.get('search_summaries')
    assert.ok(recallTool)
    assert.ok(searchSumTool)

    // 1. 纯日期范围浏览（不传 query），Everything 跨全频道命中五月的 2 条
    const mayAll = await recallTool.execute(
      { from_date: '2026-05-01', to_date: '2026-05-31' },
      { agent: evAgent },
    )
    assert.equal(mayAll.matches.length, 2)
    assert.ok(mayAll.matches.some((m) => m.content.includes('人体工学椅')))
    assert.ok(mayAll.matches.some((m) => m.content.includes('上线排期')))

    // 2. 子频道按日期范围浏览：严格只看本频道，绝不泄露 Everything 的消息
    const mayWork = await recallTool.execute(
      { from_date: '2026-05-01', to_date: '2026-05-31' },
      { agent: workAgent },
    )
    assert.equal(mayWork.matches.length, 1)
    assert.ok(mayWork.matches[0].content.includes('上线排期'))

    // 3. 关键词 + 日期范围联合过滤
    const aprilHouse = await recallTool.execute(
      { query: '押金', from_date: '2026-04-01', to_date: '2026-04-30' },
      { agent: evAgent },
    )
    assert.equal(aprilHouse.matches.length, 1)
    assert.ok(aprilHouse.matches[0].content.includes('杭州'))

    const mayHouseMiss = await recallTool.execute(
      { query: '押金', from_date: '2026-05-01', to_date: '2026-05-31' },
      { agent: evAgent },
    )
    assert.equal(mayHouseMiss.matches.length, 0)

    // 4. search_summaries：跨正文与标题命中较早摘要，且尊重子频道范围
    const sumHitsEv = await searchSumTool.execute({ query: '老张' }, { agent: evAgent })
    assert.equal(sumHitsEv.matches.length, 1)
    assert.equal(sumHitsEv.matches[0].id, 'sum-house-old')

    const sumHitsWork = await searchSumTool.execute({ query: '老张' }, { agent: workAgent })
    assert.equal(sumHitsWork.matches.length, 0, '子频道不应搜到 Everything 的摘要')

    const sumHitsWorkOwn = await searchSumTool.execute({ query: '灰度' }, { agent: workAgent })
    assert.equal(sumHitsWorkOwn.matches.length, 1)
    assert.equal(sumHitsWorkOwn.matches[0].id, 'sum-work-only')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
