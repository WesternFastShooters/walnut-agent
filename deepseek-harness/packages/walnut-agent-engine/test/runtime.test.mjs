import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { renderPrompt } from '@deepseek-ai/dsh-system-prompt'
import {
  createWalnutRuntime,
  WalnutStore,
  EVERYTHING_CHANNEL_ID,
  WALNUT_COMPACTION_INSTRUCTION,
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

test('WalnutStore: SQLite persistence, channel UI isolation, pagination, cross-channel search, ±2 context & memory cap', () => {
  const store = new WalnutStore(':memory:')
  try {
    const channels = store.listChannels()
    assert.equal(channels.length, 1)
    assert.equal(channels[0].id, EVERYTHING_CHANNEL_ID)

    const interview = store.createSubChannel({
      id: 'interview',
      name: '求职面试',
      description: '准备 AI Agent 岗位面试与项目口述',
    })
    assert.equal(interview.parentId, EVERYTHING_CHANNEL_ID)

    // 写入 Everything 和子频道各若干条消息
    const e1 = store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '明天上午10点产品评审会' })
    const e2 = store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'assistant', content: '记下了：明天 10:00 产品评审会。' })
    const e3 = store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '押金写的是押一付三，退租7天退还 ¥4500' })

    const i1 = store.appendMessage({ channelId: 'interview', role: 'user', content: '面试官问多 Agent 调度怎么防死锁' })
    const i2 = store.appendMessage({ channelId: 'interview', role: 'assistant', content: '用任务台账 + 单向路由，回复直达原 Worker 会话。' })
    const i3 = store.appendMessage({ channelId: 'interview', role: 'user', content: '好，这个防死锁答法我记住了' })

    // 严格 UI 隔离：Everything 看不到子频道消息，子频道也看不到 Everything
    const evMsgs = store.listMessages(EVERYTHING_CHANNEL_ID)
    assert.deepEqual(evMsgs.map((m) => m.id), [e1.id, e2.id, e3.id])

    const ivMsgs = store.listMessages('interview')
    assert.deepEqual(ivMsgs.map((m) => m.id), [i1.id, i2.id, i3.id])

    // 游标分页测试
    const page1 = store.listMessages(EVERYTHING_CHANNEL_ID, { limit: 2 })
    assert.deepEqual(page1.map((m) => m.id), [e2.id, e3.id])
    const page2 = store.listMessages(EVERYTHING_CHANNEL_ID, { beforeId: page1[0].id, limit: 2 })
    assert.deepEqual(page2.map((m) => m.id), [e1.id])

    // 跨频道搜索（Everything）vs 局部搜索（子频道）
    const globalHits = store.searchMessages({ query: '防死锁' })
    assert.equal(globalHits.length, 2)
    assert.equal(globalHits[0].channelId, 'interview')

    const scopedMiss = store.searchMessages({ query: '押金', channelId: 'interview' })
    assert.equal(scopedMiss.length, 0)

    // ±2 上下文拉取
    const ctxAround = store.getMessageWithContext(i2.id, { around: 1 })
    assert.deepEqual(ctxAround.messages.map((m) => m.id), [i1.id, i2.id, i3.id])

    // 核心记忆上限与去重
    const m1 = store.addMemory('回答必须结论先行，少废话')
    assert.equal(m1.status, 'added')
    assert.equal(store.addMemory('回答必须结论先行，少废话').status, 'duplicate')
    assert.equal(store.addMemory('x'.repeat(4005)).status, 'full')
    assert.equal(store.removeMemory(m1.memory.id), true)
  } finally {
    store.close()
  }
})

test('WalnutRuntime: DSH system prompt assembly, cross-channel recall tool call, persistence & personal compaction', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-runtime-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, channels } = ctx.walnut
    store.addMemory('偏好：纯中文、先给结论、不要播音腔')
    store.createSubChannel({
      id: 'interview',
      name: '求职面试',
      description: 'AI Agent 面试准备专用频道',
    })
    store.appendMessage({
      channelId: 'interview',
      role: 'user',
      content: '面试官问我：DeepSeek Super Agent 上下文怎么管？',
    })
    store.upsertSummary({
      id: 'sum-hiring',
      channelId: EVERYTHING_CHANNEL_ID,
      title: '求职进度总览',
      content: '已拿到两轮终面，下周三复盘。',
      pinned: true,
    })
    store.createTask({
      id: 'task-gpu',
      channelId: EVERYTHING_CHANNEL_ID,
      title: '调研三家云 GPU 价格',
      status: 'ready',
    })
    store.updateTask('task-gpu', { latestReport: 'A100 包月最低 ¥7,800' })

    // 注册 Mock LLM：
    // - 第 1 次请求（Everything）：触发 recall_messages 跨频道查“Super Agent”
    // - 第 2 次请求（带工具结果）：给出最终中文回复
    // - purpose === 'compaction'：验证收到的是个人助手中文压缩指令并返回结构化检查点
    let sawPersonalCompactionPrompt = false
    const textChunks = (text, inputTokens = 200, outputTokens = 40) => [
      { type: 'block-start', index: 0, blockType: 'text' },
      { type: 'text-delta', index: 0, text },
      { type: 'block-end', index: 0, block: { type: 'text', text } },
      { type: 'usage', usage: { inputTokens, outputTokens } },
      { type: 'finish', reason: { kind: 'stop' } },
    ]
    const mock = new MockAdapter((options) => {
      if (options.purpose === 'compaction') {
        const lastMsg = options.messages[options.messages.length - 1]
        const lastText = lastMsg?.content?.map((b) => b.text).join('') ?? ''
        if (lastText.includes('个人生活助手') && lastText === WALNUT_COMPACTION_INSTRUCTION) {
          sawPersonalCompactionPrompt = true
        }
        return textChunks(
          '## 用户目标与背景\n- 跨频道查询面试记录\n\n## 偏好、规矩与纠正\n- 结论先行\n\n## 已完成事项与结论\n- 已查出面试频道记录\n\n## 重要事实与细节\n- （无）\n\n## 未完成与待跟进\n- （无）\n\n## 当前焦点与下一步\n- （无）',
          120,
          60,
        )
      }

      const lastUser = [...options.messages].reverse().find((m) => m.role === 'user')
      const lastUserText = lastUser?.content?.map((b) => b.text).join('') ?? ''
      const hasToolResult = options.messages.some((m) => m.role === 'tool')

      if (lastUserText.includes('Super Agent') && !hasToolResult) {
        const argsObj = { query: 'Super Agent' }
        return [
          { type: 'block-start', index: 0, blockType: 'tool-call' },
          {
            type: 'tool-call-delta',
            index: 0,
            id: 'call_recall_1',
            name: 'recall_messages',
            argumentsDelta: JSON.stringify(argsObj),
          },
          {
            type: 'block-end',
            index: 0,
            block: {
              type: 'tool-call',
              id: 'call_recall_1',
              name: 'recall_messages',
              arguments: JSON.stringify(argsObj),
            },
          },
          { type: 'usage', usage: { inputTokens: 200, outputTokens: 30 } },
          { type: 'finish', reason: { kind: 'tool-calls' } },
        ]
      }

      if (lastUserText.includes('Super Agent') && hasToolResult) {
        const toolMsg = options.messages.find((m) => m.role === 'tool')
        const toolText = toolMsg?.content?.map((b) => b.text).join('') ?? ''
        return textChunks(
          `查到了：你在「求职面试」频道问过相关问题（命中片段：${toolText.includes('Super Agent') ? 'OK' : 'MISS'}）。`,
          280,
          40,
        )
      }

      return textChunks(`收到：${lastUserText}`, 220, 30)
    })

    ctx.llm.registerAdapter(['mock'], mock)

    // 1. 验证系统提示词组装：Everything vs 子频道
    const evAgent = await channels.ensureAgent(EVERYTHING_CHANNEL_ID)
    const ivAgent = await channels.ensureAgent('interview')

    const evAssembly = await ctx.systemPrompt.assemble({ scope: evAgent, agent: evAgent })
    const ivAssembly = await ctx.systemPrompt.assemble({ scope: ivAgent, agent: ivAgent })
    const evPrompt = renderPrompt(evAssembly)
    const ivPrompt = renderPrompt(ivAssembly)

    assert.ok(evPrompt.includes('偏好：纯中文、先给结论、不要播音腔'))
    assert.ok(evPrompt.includes('求职进度总览'))
    assert.ok(!evPrompt.includes('调研三家云 GPU 价格'), '易变的后台任务台账不再塞进头部 systemPrompt，改为尾部注入')
    assert.ok(evPrompt.includes('全局大厅 Everything'))
    assert.ok(ivPrompt.includes('子频道「求职面试」'))
    assert.ok(!ivPrompt.includes('调研三家云 GPU 价格'), '子频道不默认展示 Everything 的任务目录')
    assert.deepEqual(
      evAssembly.tools.map((t) => t.name).sort(),
      [
        'forget_fact',
        'list_tasks',
        'phone_calendar_list',
        'phone_contacts_search',
        'phone_location',
        'phone_system_state',
        'read_message_context',
        'read_summary',
        'recall_messages',
        'remember_fact',
        'schedule_create',
        'schedule_edit',
        'schedule_list',
        'schedule_view',
        'search_summaries',
        'skill',
        'task_dispatch',
        'task_message',
        'task_stop',
        'upsert_summary',
        'web_fetch',
        'web_search',
      ],
    )

    // 2. 验证完整聊天回合 + 工具调用 + 尾部活跃任务注入 + SQLite 干净双向持久化
    const turn = await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我查一下面试频道里聊过的 Super Agent 问题')
    assert.ok(turn.userMessage)
    assert.ok(turn.latestReply)
    assert.match(turn.latestReply.content, /命中片段：OK/)

    // 验证发给 LLM 的第一条用户消息尾部附带了活跃后台任务，但 SQLite 里的用户原话保持纯净
    // 前台技能目录（<available_skills>，只含 frontdesk-*）作为背景消息排在用户原话之前，这里取真正的用户消息
    const firstReqUser = mock.requests[0].messages.find(
      (m) => m.role === 'user' && !m.content.map((b) => b.text ?? '').join('').includes('<available_skills>'),
    )
    const firstReqUserText = firstReqUser.content.map((b) => b.text).join('')
    assert.ok(firstReqUserText.includes('调研三家云 GPU 价格'), '活跃后台任务应附挂在发往 LLM 的用户消息尾部')
    assert.ok(firstReqUserText.includes('<walnut-live-context>'))

    const persistedEv = store.listMessages(EVERYTHING_CHANNEL_ID)
    assert.equal(persistedEv.length, 2)
    assert.equal(persistedEv[0].role, 'user')
    assert.equal(persistedEv[0].content, '帮我查一下面试频道里聊过的 Super Agent 问题', 'SQLite 用户原话绝不被尾部状态污染')
    assert.equal(persistedEv[1].role, 'assistant')

    // 3. 验证再补几轮较长对话后，DSH 原生压缩引擎用个人助手提示词压缩成功，且 SQLite 原话一条不丢
    const longDetail = '详细背景说明：'.repeat(80)
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, `第一段长讨论 ${longDetail}`)
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, `第二段长讨论 ${longDetail}`)
    const compactRes = await ctx.compaction.compactNow(evAgent, new AbortController().signal)
    assert.ok(compactRes, 'compactNow should succeed with WalnutCompactionEngine')
    assert.equal(sawPersonalCompactionPrompt, true, 'must use personal assistant compaction prompt')
    assert.equal(store.listMessages(EVERYTHING_CHANNEL_ID).length, 6, 'SQLite lossless history must stay intact after DSH compaction')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('WalnutWorkerManager: two-layer Frontdesk dispatch -> isolated Worker -> needs_input -> direct human reply -> ready', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-worker-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
      maxConcurrentWorkers: 1,
    })

    const { store, channels, workers } = ctx.walnut
    const taskEvents = []
    ctx.on('walnut/task-updated', (payload) => taskEvents.push(payload))

    const textChunks = (text) => [
      { type: 'block-start', index: 0, blockType: 'text' },
      { type: 'text-delta', index: 0, text },
      { type: 'block-end', index: 0, block: { type: 'text', text } },
      { type: 'usage', usage: { inputTokens: 120, outputTokens: 30 } },
      { type: 'finish', reason: { kind: 'stop' } },
    ]
    const toolChunk = (id, name, argsObj) => [
      { type: 'block-start', index: 0, blockType: 'tool-call' },
      { type: 'tool-call-delta', index: 0, id, name, argumentsDelta: JSON.stringify(argsObj) },
      {
        type: 'block-end',
        index: 0,
        block: { type: 'tool-call', id, name, arguments: JSON.stringify(argsObj) },
      },
      { type: 'usage', usage: { inputTokens: 150, outputTokens: 40 } },
      { type: 'finish', reason: { kind: 'tool-calls' } },
    ]

    let workerToolsObserved = null
    const mock = new MockAdapter((options) => {
      const toolNames = (options.tools ?? []).map((t) => t.name)
      const isWorkerSession = String(options.sessionId ?? '').startsWith('walnut-task-')

      if (isWorkerSession) {
        workerToolsObserved = toolNames
        const allUserText = options.messages
          .filter((m) => m.role === 'user')
          .map((m) => m.content.map((b) => b.text).join(''))
          .join('\n')
        const toolResultsCount = options.messages.filter((m) => m.role === 'tool').length

        // 第 1 轮：Worker 提出 needs_input 问题（无默认项 → 停下等用户拍板）
        if (!allUserText.includes('按包月价') && toolResultsCount === 0) {
          return toolChunk('call_report_1', 'task_report', {
            state: 'needs_input',
            message: '需要确认比较口径：按包月价还是按小时价？',
            question: '比较包月价还是按小时价？',
            options: ['包月价', '按小时价'],
          })
        }
        if (!allUserText.includes('按包月价') && toolResultsCount === 1) {
          return textChunks('已通过 task_report 提问，等待用户回答。')
        }

        // 恢复已停止任务：Worker 核对现状后汇报 ready
        if (allUserText.includes('用户恢复任务') && toolResultsCount === 2) {
          return toolChunk('call_report_resume', 'task_report', {
            state: 'ready',
            message: '恢复后已完成任务。',
            summary: '恢复后完成任务。',
          })
        }

        // 第 2 轮：用户直接回复「按包月价」→ Worker 汇报 ready
        if (allUserText.includes('按包月价') && toolResultsCount === 1) {
          return toolChunk('call_report_2', 'task_report', {
            state: 'ready',
            message: '调研完成：A100 包月最低 ¥7,800（已按包月价整理）。',
            summary: '对比了三家云厂商的 A100 包月报价，最低为 ¥7,800/月。',
            artifacts: ['gpu-price-report.md'],
          })
        }
        return textChunks('任务已交付。')
      }

      // 受理 Agent 会话：收到调研请求后直接调 task_dispatch 派活
      const hasTool = options.messages.some((m) => m.role === 'tool')
      if (!hasTool) {
        return toolChunk('call_dispatch_1', 'task_dispatch', {
          title: '调研三家云 GPU 价格',
          origin_message: '帮我后台调研一下三家云的 A100 GPU 价格',
          brief: '用户想对比主流三家云厂商报价',
        })
      }
      return textChunks('好，已交给后台处理，好了直接在 Todo 亮灯提醒你。')
    })

    ctx.llm.registerAdapter(['mock'], mock)

    // 1. 受理 Agent 派发后台任务
    const frontdeskTurn = await channels.sendAndWait(
      EVERYTHING_CHANNEL_ID,
      '帮我后台调研一下三家云的 A100 GPU 价格',
    )
    assert.match(frontdeskTurn.latestReply.content, /Todo/)

    const tasksAfterDispatch = store.listTasks()
    assert.equal(tasksAfterDispatch.length, 1)
    const taskId = tasksAfterDispatch[0].id

    // 等待 Worker 第一轮完成（应停在 needs_input）
    const waitingTask = await workers.whenTaskSettled(taskId)
    assert.equal(waitingTask.status, 'needs_input')
    assert.equal(waitingTask.question?.text, '比较包月价还是按小时价？')
    assert.equal(store.getAttentionCount(), 1)

    // 验证工具隔离：Worker 有 task_report，且绝对没有 task_dispatch/task_message/task_stop
    assert.ok(workerToolsObserved.includes('task_report'))
    assert.ok(!workerToolsObserved.includes('task_dispatch'))
    assert.ok(!workerToolsObserved.includes('task_message'))
    assert.ok(!workerToolsObserved.includes('task_stop'))

    // Worker 进入 needs_input 时主动向原频道聊天流推送请示气泡（且不额外唤醒前台重复回复）
    const msgsAfterNeedsInput = store.listMessages(EVERYTHING_CHANNEL_ID)
    assert.equal(msgsAfterNeedsInput.length, 3)
    const askBubble = msgsAfterNeedsInput[2]
    assert.equal(askBubble.role, 'assistant')
    assert.equal(askBubble.meta?.fromTaskId, taskId)
    assert.equal(askBubble.meta?.taskState, 'needs_input')
    assert.match(askBubble.content, /比较包月价还是按小时价/)

    // 2. 用户直接在 Todo 回答（绕过受理 Agent，直达该 Worker 会话）
    const replyRes = workers.replyToTask(taskId, '按包月价')
    const readyTask = await replyRes.done
    assert.equal(readyTask.status, 'ready')
    assert.equal(readyTask.question, null)
    assert.match(readyTask.latestReport, /¥7,800/)
    assert.deepEqual(readyTask.artifacts, ['gpu-price-report.md'])
    assert.equal(store.listTaskReports(taskId).length, 2)
    const msgsAfterReady = store.listMessages(EVERYTHING_CHANNEL_ID)
    assert.equal(msgsAfterReady.length, 4, 'Worker 完成后应主动向主聊天流推送交付气泡')
    assert.equal(msgsAfterReady[3].meta?.fromTaskId, taskId)
    assert.equal(msgsAfterReady[3].meta?.taskState, 'ready')
    assert.match(msgsAfterReady[3].content, /¥7,800/)
    assert.ok(taskEvents.length >= 3, '应持续触发 walnut/task-updated 事件供前端亮灯')

    // 3. 验证手动停止任务
    const stopped = await workers.stopTask(taskId)
    assert.equal(stopped.status, 'stopped')
    assert.throws(() => workers.replyToTask(taskId, '再试试'), /stopped/)

    // 4. 已停止任务可以恢复，沿用原 Worker 会话继续执行
    const resumed = workers.resumeTask(taskId)
    assert.equal(resumed.task.status, 'working')
    const resumedDone = await resumed.done
    assert.equal(resumedDone.status, 'ready')
    assert.match(resumedDone.latestReport, /恢复后已完成任务/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('WalnutSummaryOrganizer: ignores one-off weather chat, auto-creates on deepened Yunnan trip chat, updates same card on follow-up', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-summary-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false, // 手动在测试里显式触发以便断言每一步
      summaryMinNewMessages: 4,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, summaries } = ctx.walnut
    const summaryEvents = []
    ctx.on('walnut/summary-updated', (ev) => summaryEvents.push(ev))

    const mock = new MockAdapter((options) => {
      assert.equal(options.purpose, 'summary-organizer')
      const body = options.messages.map((m) => m.content.map((b) => b.text).join('')).join('\n')

      let json
      if (body.includes('云南') && body.includes('预算 5000')) {
        const existing = store.getSummary('云南旅游计划')
        json = {
          action: 'update',
          target_id: existing.id,
          title: '云南旅游计划',
          content: '> 晴天去云南，预算控制在 ¥5,000 内。\n\n## 行程偏好\n- 大理洱海 + 沙溪古镇\n- [ ] 查机票',
        }
      } else if (body.includes('云南')) {
        json = {
          action: 'create',
          title: '云南旅游计划',
          content: '> 方向已定：选晴天去云南慢逛。\n\n## 行程偏好\n- 大理洱海 + 沙溪古镇',
        }
      } else {
        json = { action: 'ignore' }
      }

      const txt = JSON.stringify(json)
      return [
        { type: 'block-start', index: 0, blockType: 'text' },
        { type: 'text-delta', index: 0, text: txt },
        { type: 'block-end', index: 0, block: { type: 'text', text: txt } },
        { type: 'usage', usage: { inputTokens: 80, outputTokens: 40 } },
        { type: 'finish', reason: { kind: 'stop' } },
      ]
    })
    ctx.llm.registerAdapter(['mock'], mock)

    // 1. 一次性查天气（只有 2 条消息，未达 4 条门槛 → 直接跳过，0 模型成本）
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '今天天气怎么样' })
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'assistant', content: '今天晴天，22℃。' })
    const r1 = await summaries.maybeOrganizeChannel(EVERYTHING_CHANNEL_ID)
    assert.equal(r1.action, 'skipped_threshold')
    assert.equal(store.listSummaries().length, 0)

    // 2. 接着聊深成「去云南旅游」（凑满 4 条 → 触发轻整理 → 自动建卡）
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '天气挺好，我想去云南旅游，大理和沙溪' })
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'assistant', content: '好，大理洱海加沙溪古镇很舒服。' })
    const r2 = await summaries.maybeOrganizeChannel(EVERYTHING_CHANNEL_ID)
    assert.equal(r2.action, 'create')
    assert.equal(r2.summary.title, '云南旅游计划')
    assert.equal(store.listSummaries().length, 1)

    // 3. 继续补充预算 → 再次凑满 4 条 → 原地更新同一张卡（绝不建重名卡）
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '云南预算 5000 内够吗' })
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'assistant', content: '淡季够，住安静民宿就行。' })
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '行那就定 5000 内，顺便提醒我查机票' })
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'assistant', content: '记好了。' })
    const r3 = await summaries.maybeOrganizeChannel(EVERYTHING_CHANNEL_ID)
    assert.equal(r3.action, 'update')
    assert.equal(r3.summary.id, r2.summary.id)
    assert.match(r3.summary.content, /5,000/)
    assert.equal(store.listSummaries().length, 1)
    assert.equal(summaryEvents.length, 2)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
