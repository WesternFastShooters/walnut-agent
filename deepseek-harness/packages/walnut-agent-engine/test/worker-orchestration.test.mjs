import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { DatabaseSync } from 'node:sqlite'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { defineTool } from '@deepseek-ai/dsh-tools'
import {
  createWalnutRuntime,
  EVERYTHING_CHANNEL_ID,
  DSH_SUBAGENT_TOOLS,
  DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK,
  DEFAULT_MAX_CONCURRENT_SUBAGENTS_GLOBAL,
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
    const result = await this.handler(options, this.requests.length)
    if (result && typeof result[Symbol.asyncIterator] === 'function') {
      for await (const chunk of result) {
        yield chunk
      }
      return
    }
    for (const chunk of result) {
      yield chunk
    }
  }
}

function textChunks(text, inputTokens = 100, outputTokens = 30) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens, outputTokens } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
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
  chunks.push({ type: 'usage', usage: { inputTokens: 140, outputTokens: 40 } })
  chunks.push({ type: 'finish', reason: { kind: 'tool-calls' } })
  return chunks
}

test('3-tier physical tool isolation, model routing & pluggable decorateWorker/decorateSubagent hooks', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-isolation-test-'))
  let ctx
  try {
    const observedTools = {
      frontdesk: null,
      worker: null,
      subagent: null,
    }
    const observedModels = {
      frontdesk: null,
      worker: null,
      subagent: null,
    }
    let workerSystemText = ''
    let workerAssemblySnapshot = null
    const hookCalls = { worker: 0, subagent: 0 }

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      // 这两个用例只验工具隔离与能力边界，关掉 RSI 以免后台复盘/做梦的额外模型调用污染观察结果
      rsi: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-frontdesk' },
      workerAgentOptions: { provider: 'mock', model: 'mock-worker' },
      subagentAgentOptions: { provider: 'mock', model: 'mock-subagent' },
      decorateWorker: (agentCtx, { task }) => {
        hookCalls.worker++
        agentCtx.tools.register(defineTool({
          name: 'custom_sandbox_ping',
          description: '未来沙箱扩展挂点测试工具（Worker）',
          parameters: { msg: { type: 'string', required: true } },
          output: {
            schema: {
              type: 'object',
              additionalProperties: false,
              properties: { pong: { type: 'string', required: true } },
            },
            render: (_a, v) => [{ type: 'text', text: v.pong }],
          },
          execute: async (args) => ({ pong: `worker:${task.id}:${args.msg}` }),
        }))
      },
      decorateSubagent: (subAgentCtx, { role }) => {
        hookCalls.subagent++
        subAgentCtx.tools.register(defineTool({
          name: 'custom_sub_probe',
          description: '未来沙箱扩展挂点测试工具（Subagent）',
          parameters: {},
          output: {
            schema: {
              type: 'object',
              additionalProperties: false,
              properties: { role: { type: 'string', required: true } },
            },
            render: (_a, v) => [{ type: 'text', text: v.role }],
          },
          execute: async () => ({ role }),
        }))
      },
    })

    const { channels, workers, store } = ctx.walnut

    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      const names = (options.tools ?? []).map((t) => t.name)

      if (sid.startsWith('walnut-sub-')) {
        observedTools.subagent = names
        observedModels.subagent = options.model
        const hasToolResult = options.messages.some((m) => m.role === 'tool')
        if (!hasToolResult) {
          return toolCallsChunks([{ id: 'sub_probe_1', name: 'custom_sub_probe', args: {} }])
        }
        return textChunks('子研究结论：隔离边界与扩展挂点验证通过。')
      }

      if (sid.startsWith('walnut-task-')) {
        observedTools.worker = names
        observedModels.worker = options.model
        if (!workerSystemText) {
          workerSystemText = options.messages
            .filter((m) => m.role === 'system')
            .flatMap((m) => m.content ?? [])
            .filter((b) => b.type === 'text')
            .map((b) => b.text)
            .join('\n')
        }
        const toolResults = options.messages.filter((m) => m.role === 'tool').length
        if (toolResults === 0) {
          const workerTaskId = sid.slice('walnut-task-'.length)
          const workerHandle = workers.handles.get(workerTaskId)
          if (workerHandle && !workerAssemblySnapshot) {
            workerAssemblySnapshot = ctx.systemPrompt.assemble({
              scope: workerHandle.agent,
              agent: workerHandle.agent,
            })
          }
          return toolCallsChunks([
            { id: 'w_ping_1', name: 'custom_sandbox_ping', args: { msg: 'ok' } },
            { id: 'w_sub_1', name: 'spawn_subagent', args: { role: '隔离验证员', goal: '核实工具列表并返回结论' } },
          ])
        }
        if (toolResults === 2) {
          return toolCallsChunks([
            {
              id: 'w_rep_1',
              name: 'task_report',
              args: { state: 'ready', message: '三层隔离与挂点测试完成。' },
            },
          ])
        }
        return textChunks('done')
      }

      // Frontdesk
      observedTools.frontdesk = names
      observedModels.frontdesk = options.model
      const hasTool = options.messages.some((m) => m.role === 'tool')
      if (!hasTool) {
        return toolCallsChunks([
          {
            id: 'fd_disp_1',
            name: 'task_dispatch',
            args: { title: '验证三层隔离', origin_message: '请帮我验证三层工具隔离和扩展挂点' },
          },
        ])
      }
      return textChunks('好，已交给后台处理。')
    })

    ctx.llm.registerAdapter(['mock'], mock)

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '请帮我验证三层工具隔离和扩展挂点')
    const [task] = store.listTasks()
    assert.ok(task)
    const settled = await workers.whenTaskSettled(task.id)
    assert.equal(settled.status, 'ready')

    // 1. Frontdesk 工具边界：有派活工具，绝无 Worker/Subagent/沙箱工具
    assert.ok(observedTools.frontdesk.includes('task_dispatch'))
    assert.ok(observedTools.frontdesk.includes('task_message'))
    assert.ok(observedTools.frontdesk.includes('task_stop'))
    assert.ok(!observedTools.frontdesk.includes('task_report'))
    assert.ok(!observedTools.frontdesk.includes('spawn_subagent'))
    assert.ok(!observedTools.frontdesk.includes('hand_back'))
    assert.ok(!observedTools.frontdesk.includes('custom_sandbox_ping'))
    assert.ok(!observedTools.frontdesk.includes('custom_sub_probe'))

    // 2. Worker 工具边界：有 task_report / spawn_subagent / phone_task / hand_back / decorateWorker 工具，
    //    绝无前台派活工具，且已收敛屏蔽所有 DSH 原生 subagent 工具群
    assert.ok(observedTools.worker.includes('task_report'))
    assert.ok(observedTools.worker.includes('spawn_subagent'))
    assert.ok(observedTools.worker.includes('phone_task'))
    assert.ok(observedTools.worker.includes('hand_back'))
    assert.ok(observedTools.worker.includes('custom_sandbox_ping'))
    assert.ok(!observedTools.worker.includes('task_dispatch'))
    assert.ok(!observedTools.worker.includes('task_message'))
    assert.ok(!observedTools.worker.includes('task_stop'))
    assert.ok(!observedTools.worker.includes('upsert_summary'))
    assert.ok(!observedTools.worker.includes('custom_sub_probe'))
    for (const dshSubTool of DSH_SUBAGENT_TOOLS) {
      assert.ok(!observedTools.worker.includes(dshSubTool), `Worker must NOT expose ${dshSubTool}`)
    }
    assert.ok(!workerSystemText.includes('无并发上限'), 'Worker prompt must NOT claim unlimited concurrency')
    assert.ok(!workerSystemText.includes('Start independent delegations with'), 'Worker prompt must NOT leak tool:subagent guidance')
    assert.ok(workerSystemText.includes('spawn_subagent'), 'Worker prompt must keep spawn_subagent guidance')
    const resolvedAssembly = await workerAssemblySnapshot
    assert.ok(resolvedAssembly, 'Worker systemPrompt assembly must be captured')
    assert.equal(
      resolvedAssembly.sections.some((s) => String(s.name ?? '').startsWith('tool:subagent')),
      false,
      'Worker systemPrompt sections must filter out tool:subagent',
    )
    assert.equal(
      resolvedAssembly.contexts.some((c) => c.name === 'subagent:identity' || String(c.name ?? '').startsWith('tool:subagent')),
      false,
      'Worker systemPrompt contexts must filter out subagent:identity and tool:subagent*',
    )

    // 3. Subagent 严格三层封顶：有 decorateSubagent 工具 + 只读召回，绝无 spawn_subagent / task_report / hand_back / task_dispatch / 写记忆
    assert.ok(observedTools.subagent.includes('custom_sub_probe'))
    assert.ok(observedTools.subagent.includes('recall_messages'))
    assert.ok(!observedTools.subagent.includes('spawn_subagent'))
    assert.ok(!observedTools.subagent.includes('task_report'))
    assert.ok(!observedTools.subagent.includes('hand_back'))
    assert.ok(!observedTools.subagent.includes('task_dispatch'))
    assert.ok(!observedTools.subagent.includes('task_message'))
    assert.ok(!observedTools.subagent.includes('task_stop'))
    assert.ok(!observedTools.subagent.includes('upsert_summary'))
    assert.ok(!observedTools.subagent.includes('remember_fact'))
    assert.ok(!observedTools.subagent.includes('forget_fact'))
    assert.ok(!observedTools.subagent.includes('custom_sandbox_ping'))

    // 4. 三层模型路由与扩展挂点调用次数
    assert.equal(observedModels.frontdesk, 'mock-frontdesk')
    assert.equal(observedModels.worker, 'mock-worker')
    assert.equal(observedModels.subagent, 'mock-subagent')
    assert.equal(hookCalls.worker, 1)
    assert.equal(hookCalls.subagent, 1)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Unified chat delivery: both delivery="chat" and delivery="todo" post ready reply to channel + SSE + silent inject AND archive in Todo', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-delivery-test-'))
  const dbPath = join(dir, 'legacy-tasks.db')

  // 先构造不含 delivery / origin_message_id 列的旧 tasks 表，验证幂等迁移
  const legacyDb = new DatabaseSync(dbPath)
  legacyDb.exec(`
    CREATE TABLE channels (
      id TEXT PRIMARY KEY,
      name TEXT NOT NULL,
      description TEXT NOT NULL DEFAULT '',
      parent_id TEXT,
      dsh_session_id TEXT NOT NULL UNIQUE,
      window_start_message_id INTEGER NOT NULL DEFAULT 0,
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    );
    INSERT INTO channels (id, name, description, parent_id, dsh_session_id, window_start_message_id, created_at, updated_at)
    VALUES ('everything', 'Everything', 'legacy', NULL, 'walnut-ch-everything', 0, 1000, 1000);
    CREATE TABLE tasks (
      id TEXT PRIMARY KEY,
      channel_id TEXT NOT NULL,
      title TEXT NOT NULL,
      brief TEXT NOT NULL DEFAULT '',
      origin_message TEXT NOT NULL DEFAULT '',
      status TEXT NOT NULL DEFAULT 'working',
      latest_report TEXT NOT NULL DEFAULT '',
      question TEXT,
      artifacts TEXT NOT NULL DEFAULT '[]',
      runs_count INTEGER NOT NULL DEFAULT 0,
      dsh_session_id TEXT,
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    );
    INSERT INTO tasks (id, channel_id, title, status, created_at, updated_at)
    VALUES ('task-legacy-1', 'everything', '旧版任务', 'ready', 1000, 1000);
  `)
  legacyDb.close()

  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath,
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      // 这两个用例只验工具隔离与能力边界，关掉 RSI 以免后台复盘/做梦的额外模型调用污染观察结果
      rsi: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, channels, workers } = ctx.walnut

    // 验证旧库迁移默认值
    const migratedLegacy = store.getTask('task-legacy-1')
    assert.equal(migratedLegacy.delivery, 'todo')
    assert.equal(migratedLegacy.originMessageId, null)

    const emittedMessages = []
    ctx.on('walnut/message-created', ({ message }) => emittedMessages.push(message))

    let frontdeskTurns = 0
    let thirdTurnSawInjectedDelivery = false

    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-task-')) {
        const hasTool = options.messages.some((m) => m.role === 'tool')
        const userAll = options.messages
          .filter((m) => m.role === 'user')
          .map((m) => m.content.map((b) => b.text).join(''))
          .join('\n')

        if (!hasTool) {
          if (userAll.includes('# 后台任务：深聊哥本哈根诠释')) {
            return toolCallsChunks([
              {
                id: 'rep_chat_1',
                name: 'task_report',
                args: {
                  state: 'ready',
                  message: '核心在于：波函数描述测量结果的概率分布，并在测量瞬间发生坍缩。',
                  summary: '核心在于：波函数描述测量结果的概率分布，并在测量瞬间发生坍缩。\n\n进一步展开：互补性原理指出波动性与粒子性互斥且互补，不存在独立于观测之外的确定隐变量轨迹。',
                },
              },
            ])
          }
          return toolCallsChunks([
            {
              id: 'rep_todo_1',
              name: 'task_report',
              args: {
                state: 'ready',
                message: '已整理完下周差旅清单。',
                summary: '机票、酒店与报销节点均已核对。',
              },
            },
          ])
        }
        return textChunks('已汇报。')
      }

      // Frontdesk
      frontdeskTurns++
      const allUsers = options.messages
        .filter((m) => m.role === 'user')
        .map((m) => m.content.map((b) => b.text).join(''))
      const rawLastUser = allUsers[allUsers.length - 1] ?? ''
      const lastUser = rawLastUser.replace(/\n*<walnut-live-context>[\s\S]*?<\/walnut-live-context>\s*$/g, '').trim()
      const hasTool = options.messages.some((m) => m.role === 'tool')

      if (lastUser.includes('哥本哈根诠释') && !hasTool) {
        return toolCallsChunks([
          {
            id: 'disp_chat_1',
            name: 'task_dispatch',
            args: {
              title: '深聊哥本哈根诠释',
              origin_message: '深入讲讲量子力学的哥本哈根诠释核心是什么',
              delivery: 'chat',
            },
          },
        ])
      }
      if (lastUser.includes('哥本哈根诠释') && hasTool) {
        return textChunks('好，我让后台深度梳理一下，想清楚后直接回在这条聊天里。')
      }

      if (lastUser.includes('那多世界诠释呢')) {
        if (allUsers.some((t) => t.includes('波函数描述测量结果的概率分布') && t.includes('已直接回复本频道'))) {
          thirdTurnSawInjectedDelivery = true
        }
        return textChunks('多世界诠释认为波函数从不坍缩，而是分裂出不同分支。')
      }

      if (lastUser.includes('差旅清单')) {
        const alreadyDispatchedTodo = options.messages.some(
          (m) => m.role === 'tool' && m.content.some((b) => b.text?.includes('整理下周差旅清单')),
        )
        if (!alreadyDispatchedTodo) {
          return toolCallsChunks([
            {
              id: 'disp_todo_1',
              name: 'task_dispatch',
              args: {
                title: '整理下周差旅清单',
                origin_message: '帮我后台整理一份下周差旅清单',
                delivery: 'todo',
              },
            },
          ])
        }
        return textChunks('好，交给后台整理，好了在 Todo 亮灯提醒你。')
      }

      return textChunks('收到。')
    })

    ctx.llm.registerAdapter(['mock'], mock)

    // 1. 派发 delivery="chat" 任务
    const chatTurn = await channels.sendAndWait(
      EVERYTHING_CHANNEL_ID,
      '深入讲讲量子力学的哥本哈根诠释核心是什么',
    )
    const chatTask = store.listTasks().find((t) => t.title === '深聊哥本哈根诠释')
    assert.ok(chatTask)
    assert.equal(chatTask.delivery, 'chat')
    assert.equal(chatTask.originMessageId, chatTurn.userMessage.id, '应自动捕获发起用户的消息 ID')

    const settledChat = await workers.whenTaskSettled(chatTask.id)
    assert.equal(settledChat.status, 'ready', 'Todo 档案中必须保留一条 ready 记录')

    const turnsBeforeFollowup = frontdeskTurns
    // 验证：SQLite messages 中出现了带引用元数据的助手回复，且广播了 walnut/message-created
    const evMsgsAfterChat = store.listMessages(EVERYTHING_CHANNEL_ID)
    const deliveredBubble = evMsgsAfterChat.find((m) => m.meta?.fromTaskId === chatTask.id)
    assert.ok(deliveredBubble, 'delivery="chat" 完成后必须直接写回原频道聊天流')
    assert.equal(deliveredBubble.role, 'assistant')
    assert.equal(deliveredBubble.meta.replyToMessageId, chatTurn.userMessage.id)
    assert.equal(deliveredBubble.meta.taskTitle, '深聊哥本哈根诠释')
    assert.equal(deliveredBubble.meta.delivery, 'chat')
    assert.match(deliveredBubble.content, /波函数描述测量结果的概率分布/)
    assert.match(deliveredBubble.content, /互补性原理/)
    assert.ok(
      emittedMessages.some((m) => m.id === deliveredBubble.id && m.meta?.fromTaskId === chatTask.id),
      '必须广播 walnut/message-created 供 SSE 实时推送',
    )
    // 静默 inject 不应触发前台多余回复
    assert.equal(frontdeskTurns, turnsBeforeFollowup)

    // 验证：下一轮用户追问时，活跃的前台 DSH 会话已经静默知情刚才的回复
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '那多世界诠释呢')
    assert.equal(thirdTurnSawInjectedDelivery, true, '活跃前台会话应通过静默 inject 感知后台 chat 交付内容')

    // 2. 派发 delivery="todo" 任务：完成后同样主动发聊天气泡 + SSE 推送 + 留档 Todo
    const msgCountBeforeTodo = store.listMessages(EVERYTHING_CHANNEL_ID).length
    const todoTurn = await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我后台整理一份下周差旅清单')
    const todoTask = store.listTasks().find((t) => t.title === '整理下周差旅清单')
    assert.ok(todoTask)
    assert.equal(todoTask.delivery, 'todo')

    const settledTodo = await workers.whenTaskSettled(todoTask.id)
    assert.equal(settledTodo.status, 'ready')

    const evMsgsAfterTodo = store.listMessages(EVERYTHING_CHANNEL_ID)
    // 用户问 + 前台答 + Worker 完成交付气泡 = +3 条
    assert.equal(evMsgsAfterTodo.length, msgCountBeforeTodo + 3)
    const todoDeliveredBubble = evMsgsAfterTodo.find((m) => m.meta?.fromTaskId === todoTask.id)
    assert.ok(todoDeliveredBubble, 'delivery="todo" 完成后也应向主聊天流推送交付气泡')
    assert.equal(todoDeliveredBubble.role, 'assistant')
    assert.equal(todoDeliveredBubble.meta.replyToMessageId, todoTurn.userMessage.id)
    assert.equal(todoDeliveredBubble.meta.taskTitle, '整理下周差旅清单')
    assert.equal(todoDeliveredBubble.meta.taskState, 'ready')
    assert.match(todoDeliveredBubble.content, /已整理完下周差旅清单/)
    assert.match(todoDeliveredBubble.content, /机票、酒店与报销节点均已核对/)
    assert.ok(
      emittedMessages.some((m) => m.id === todoDeliveredBubble.id && m.meta?.fromTaskId === todoTask.id),
      'delivery="todo" 完成交付气泡也必须广播 walnut/message-created',
    )
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Bounded parallel spawn_subagent queueing (per-task limit), timeout abort, parent-stop queue & active cascade, & guaranteed disposal', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-subagent-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      // 这两个用例只验工具隔离与能力边界，关掉 RSI 以免后台复盘/做梦的额外模型调用污染观察结果
      rsi: false,
      idleCutMs: 0,
      subagentTimeoutMs: 5000,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { workers } = ctx.walnut
    assert.equal(workers.maxConcurrentSubagentsPerTask, DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK)
    assert.equal(workers.maxConcurrentSubagentsGlobal, DEFAULT_MAX_CONCURRENT_SUBAGENTS_GLOBAL)

    const PARALLEL_COUNT = 12
    const CASCADE_TOTAL_COUNT = 6 // 4 running + 2 queued
    let inFlight = 0
    let peakConcurrency = 0
    const spawnedSessionIds = []

    let cascadeStartedCount = 0
    let cascadeAbortedCount = 0
    let cascadeQueueSaturatedResolve
    const cascadeQueueSaturated = new Promise((r) => {
      cascadeQueueSaturatedResolve = r
    })

    const mock = new MockAdapter(async (options) => {
      const sid = String(options.sessionId ?? '')

      // 子 Agent 会话
      if (sid.startsWith('walnut-sub-')) {
        spawnedSessionIds.push(sid)
        const prompt = options.messages.find((m) => m.role === 'user')?.content?.map((b) => b.text).join('') ?? ''

        // 场景 B：模拟超时卡死的子 Agent（监听 signal 响应中止）
        if (prompt.includes('SIMULATE_HUNG_SUBAGENT')) {
          return (async function* () {
            if (!options.signal?.aborted) {
              await new Promise((resolve) => {
                const t = setTimeout(resolve, 10_000)
                t.unref?.()
                options.signal?.addEventListener('abort', () => {
                  clearTimeout(t)
                  resolve()
                }, { once: true })
              })
            }
            if (options.signal?.aborted) {
              throw options.signal.reason ?? new Error('aborted')
            }
            for (const c of textChunks('never')) yield c
          })()
        }

        // 场景 C：模拟占满 4 个运行槽且队列仍有等待项，等待父任务 stopTask 级联取消
        if (prompt.includes('SIMULATE_CASCADE_STOP')) {
          cascadeStartedCount++
          return (async function* () {
            if (options.signal?.aborted) {
              cascadeAbortedCount++
              throw options.signal.reason ?? new Error('aborted')
            }
            await new Promise((resolve) => {
              const t = setTimeout(resolve, 10_000)
              t.unref?.()
              options.signal?.addEventListener('abort', () => {
                cascadeAbortedCount++
                clearTimeout(t)
                resolve()
              }, { once: true })
              if (
                cascadeStartedCount === DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK
                && workers.subagentWaitQueue.length === CASCADE_TOTAL_COUNT - DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK
              ) {
                cascadeQueueSaturatedResolve()
              }
            })
            if (options.signal?.aborted) {
              throw options.signal.reason ?? new Error('aborted')
            }
            for (const c of textChunks('never')) yield c
          })()
        }

        // 场景 A：12 路请求经由每任务并发上限 4 的异步信号量排队，全部完成且峰值严格不超过 4
        inFlight++
        if (inFlight > peakConcurrency) peakConcurrency = inFlight
        await new Promise((r) => setTimeout(r, 30))
        inFlight--
        const roleMatch = prompt.match(/角色：(.+)/)
        const roleName = roleMatch ? roleMatch[1].trim() : 'sub'
        return textChunks(`并行子结论:${roleName}:OK`)
      }

      // Worker 会话
      if (sid.startsWith('walnut-task-')) {
        const userText = options.messages
          .filter((m) => m.role === 'user')
          .map((m) => m.content.map((b) => b.text).join(''))
          .join('\n')
        const toolResults = options.messages.filter((m) => m.role === 'tool')

        if (userText.includes('TEST_PARALLEL_12')) {
          if (toolResults.length === 0) {
            const calls = Array.from({ length: PARALLEL_COUNT }, (_, i) => ({
              id: `par_sub_${i + 1}`,
              name: 'spawn_subagent',
              args: { role: `调研员-${i + 1}`, goal: `分析第 ${i + 1} 路资料` },
            }))
            return toolCallsChunks(calls)
          }
          if (toolResults.length === PARALLEL_COUNT) {
            const allText = toolResults.map((m) => m.content.map((b) => b.text).join('')).join('\n')
            const okCount = (allText.match(/:OK/g) ?? []).length
            return toolCallsChunks([
              {
                id: 'par_rep_1',
                name: 'task_report',
                args: {
                  state: 'ready',
                  message: `12 路排队并行汇总完成（成功 ${okCount}/${PARALLEL_COUNT}）。`,
                },
              },
            ])
          }
          return textChunks('done')
        }

        if (userText.includes('TEST_SUBAGENT_TIMEOUT')) {
          if (toolResults.length === 0) {
            return toolCallsChunks([
              {
                id: 'to_sub_1',
                name: 'spawn_subagent',
                args: { role: '慢节点', goal: 'SIMULATE_HUNG_SUBAGENT', timeout_ms: 60 },
              },
            ])
          }
          if (toolResults.length === 1) {
            const resText = toolResults[0].content.map((b) => b.text).join('')
            return toolCallsChunks([
              {
                id: 'to_rep_1',
                name: 'task_report',
                args: {
                  state: 'ready',
                  message: resText.includes('TIMEOUT') ? '已捕获子任务超时并安全降级。' : '未捕获超时',
                },
              },
            ])
          }
          return textChunks('done')
        }

        if (userText.includes('TEST_CASCADE_STOP')) {
          if (toolResults.length === 0) {
            const calls = Array.from({ length: CASCADE_TOTAL_COUNT }, (_, i) => ({
              id: `cs_sub_${i + 1}`,
              name: 'spawn_subagent',
              args: { role: `长耗时节点-${i + 1}`, goal: 'SIMULATE_CASCADE_STOP', timeout_ms: 10_000 },
            }))
            return toolCallsChunks(calls)
          }
          return textChunks('stopped')
        }
      }

      return textChunks('ok')
    })

    ctx.llm.registerAdapter(['mock'], mock)

    // 场景 A：12 个并行 spawn_subagent 受单任务上限 4 排队调度，全部完成且峰值 <= 4
    const tPar = workers.dispatchTask({
      id: 'task-par-12',
      title: '12路并发调研',
      originMessage: 'TEST_PARALLEL_12',
    })
    const settledPar = await tPar.done
    assert.equal(settledPar.status, 'ready')
    assert.ok(
      peakConcurrency >= 2 && peakConcurrency <= DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK,
      `峰值并发应受限于 <= ${DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK}，实际为 ${peakConcurrency}`,
    )
    assert.equal(peakConcurrency, DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK, '应打满单任务并发上限 4')
    assert.match(settledPar.latestReport, /12\/12/)
    assert.equal(workers.activeSubagents.size, 0, '所有并行子 Agent 完成后必须全部注销')
    assert.equal(workers.activeSubagentGlobalCount, 0)
    assert.equal(workers.activeSubagentTaskCounts.size, 0)
    assert.equal(workers.subagentWaitQueue.length, 0)
    for (const subId of spawnedSessionIds) {
      assert.equal(ctx.agents.get(subId), undefined, `子 Agent ${subId} 必须在 finally 中立即 dispose`)
    }

    // 场景 B：子 Agent 超时自动中止与回收（不挂死 Node）
    const tTimeout = workers.dispatchTask({
      id: 'task-sub-timeout',
      title: '子任务超时保护',
      originMessage: 'TEST_SUBAGENT_TIMEOUT',
    })
    const settledTimeout = await tTimeout.done
    assert.equal(settledTimeout.status, 'ready')
    assert.match(settledTimeout.latestReport, /已捕获子任务超时/)
    assert.equal(workers.activeSubagents.size, 0)
    assert.equal(workers.activeSubagentGlobalCount, 0)

    // 场景 C：父 Worker stopTask 立即释放排队项并级联取消运行中的子 Agent
    const tCascade = workers.dispatchTask({
      id: 'task-cascade-stop',
      title: '父停级联取消子任务',
      originMessage: 'TEST_CASCADE_STOP',
    })
    await cascadeQueueSaturated
    assert.equal(workers.subagentWaitQueue.length, 2, '停止前应有 2 个子任务正在信号量队列等待')
    const stopped = await workers.stopTask('task-cascade-stop')
    await tCascade.done.catch(() => {})
    assert.equal(stopped.status, 'stopped')
    assert.equal(cascadeStartedCount, DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK, '排队中的 2 个子任务绝不能在父停后被启动')
    assert.equal(cascadeAbortedCount, DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK, 'stopTask 必须级联取消所有运行中的子 Agent')
    assert.equal(workers.subagentWaitQueue.length, 0, 'stopTask 必须立即清空该任务的排队等待项')
    assert.equal(workers.activeSubagents.size, 0)
    assert.equal(workers.activeSubagentGlobalCount, 0)
    assert.equal(workers.activeSubagentTaskCounts.size, 0)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Global subagent concurrency cap across tasks & AbortSignal immediate queue release', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-subagent-global-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      idleCutMs: 0,
      maxConcurrentSubagentsPerTask: 3,
      maxConcurrentSubagentsGlobal: 4,
      subagentTimeoutMs: 5000,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { workers, store } = ctx.walnut
    assert.equal(workers.maxConcurrentSubagentsPerTask, 3)
    assert.equal(workers.maxConcurrentSubagentsGlobal, 4)

    let globalInFlight = 0
    let globalPeak = 0
    const perTaskInFlight = new Map()
    const perTaskPeak = new Map()
    let releaseSlowSubagents
    const slowGate = new Promise((r) => {
      releaseSlowSubagents = r
    })
    let slowStartedCount = 0
    let slowAllStartedResolve
    const slowAllStarted = new Promise((r) => {
      slowAllStartedResolve = r
    })

    const mock = new MockAdapter(async (options) => {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-sub-')) {
        const prompt = options.messages.find((m) => m.role === 'user')?.content?.map((b) => b.text).join('') ?? ''
        const taskId = sid.includes('task-g-1') ? 'task-g-1' : sid.includes('task-g-2') ? 'task-g-2' : 'task-abort'

        if (prompt.includes('HOLD_SLOT')) {
          globalInFlight++
          if (globalInFlight > globalPeak) globalPeak = globalInFlight
          slowStartedCount++
          if (slowStartedCount === 4) slowAllStartedResolve()
          await slowGate
          globalInFlight--
          return textChunks('HOLD_DONE')
        }

        globalInFlight++
        if (globalInFlight > globalPeak) globalPeak = globalInFlight
        const nextTaskFlight = (perTaskInFlight.get(taskId) ?? 0) + 1
        perTaskInFlight.set(taskId, nextTaskFlight)
        perTaskPeak.set(taskId, Math.max(perTaskPeak.get(taskId) ?? 0, nextTaskFlight))

        await new Promise((r) => setTimeout(r, 35))

        perTaskInFlight.set(taskId, (perTaskInFlight.get(taskId) ?? 1) - 1)
        globalInFlight--
        return textChunks(`OK:${taskId}`)
      }

      if (sid.startsWith('walnut-task-')) {
        const toolResults = options.messages.filter((m) => m.role === 'tool')
        if (toolResults.length === 0) {
          const calls = Array.from({ length: 4 }, (_, i) => ({
            id: `${sid}_sub_${i + 1}`,
            name: 'spawn_subagent',
            args: { role: `协作员-${i + 1}`, goal: `执行子目标-${i + 1}` },
          }))
          return toolCallsChunks(calls)
        }
        if (toolResults.length === 4) {
          const okCount = toolResults.filter((m) => m.content.some((b) => b.text.includes('OK:'))).length
          return toolCallsChunks([
            {
              id: `${sid}_rep`,
              name: 'task_report',
              args: { state: 'ready', message: `完成 ${okCount}/4` },
            },
          ])
        }
        return textChunks('done')
      }
      return textChunks('ok')
    })

    ctx.llm.registerAdapter(['mock'], mock)

    // 1. 两个任务同时各自派生 4 个 subagent（共 8 个）：全局峰值严格 <= 4，单任务峰值严格 <= 3，全部 8 个完成
    const t1 = workers.dispatchTask({ id: 'task-g-1', title: '全局上限测试-1', originMessage: 'RUN_G1' })
    const t2 = workers.dispatchTask({ id: 'task-g-2', title: '全局上限测试-2', originMessage: 'RUN_G2' })
    const [r1, r2] = await Promise.all([t1.done, t2.done])
    assert.equal(r1.status, 'ready')
    assert.equal(r2.status, 'ready')
    assert.match(r1.latestReport, /4\/4/)
    assert.match(r2.latestReport, /4\/4/)
    assert.ok(globalPeak >= 2 && globalPeak <= 4, `全局并发峰值应 <= 4，实际为 ${globalPeak}`)
    assert.equal(globalPeak, 4, '两任务并行应充分利用全局并发上限 4')
    assert.ok((perTaskPeak.get('task-g-1') ?? 0) <= 3, 'task-g-1 峰值应 <= 3')
    assert.ok((perTaskPeak.get('task-g-2') ?? 0) <= 3, 'task-g-2 峰值应 <= 3')
    assert.equal(workers.activeSubagentGlobalCount, 0)
    assert.equal(workers.subagentWaitQueue.length, 0)

    // 2. AbortSignal 取消排队中的项：占满全局 4 个槽位后，第 5 个在队列中响应 AbortSignal 立即释放且不占槽
    const holdTaskA = store.createTask({ id: 'task-hold-a', title: '占位任务A', originMessage: 'hold' })
    const holdTaskB = store.createTask({ id: 'task-hold-b', title: '占位任务B', originMessage: 'hold' })
    const holders = [
      workers.runPhoneOperatorSubagent(holdTaskA, { goal: 'HOLD_SLOT 1' }),
      workers.runPhoneOperatorSubagent(holdTaskA, { goal: 'HOLD_SLOT 2' }),
      workers.runPhoneOperatorSubagent(holdTaskB, { goal: 'HOLD_SLOT 3' }),
      workers.runPhoneOperatorSubagent(holdTaskB, { goal: 'HOLD_SLOT 4' }),
    ]
    await slowAllStarted
    assert.equal(workers.activeSubagentGlobalCount, 4)

    const ac = new AbortController()
    const queuedTask = store.createTask({ id: 'task-abort', title: '取消排队测试', originMessage: 'queued' })
    const queuedPromise = workers.runPhoneOperatorSubagent(queuedTask, { goal: 'SHOULD_ABORT_IN_QUEUE' }, ac.signal)
    assert.equal(workers.subagentWaitQueue.length, 1)

    ac.abort()
    const abortedResult = await queuedPromise
    assert.equal(abortedResult.ok, false)
    assert.equal(abortedResult.canceled, true)
    assert.equal(workers.subagentWaitQueue.length, 0, 'AbortSignal 必须立即移除队列等待项')

    releaseSlowSubagents()
    const holderResults = await Promise.all(holders)
    assert.ok(holderResults.every((r) => r.ok))
    assert.equal(workers.activeSubagentGlobalCount, 0)
    assert.equal(workers.activeSubagentTaskCounts.size, 0)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Worker hand_back emits walnut/task-handback cleanly for out-of-scope follow-ups', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-handback-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      // 这两个用例只验工具隔离与能力边界，关掉 RSI 以免后台复盘/做梦的额外模型调用污染观察结果
      rsi: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, workers, channels } = ctx.walnut
    const handbackEvents = []
    const createdMessages = []
    const frontdeskSeenPrompts = []
    ctx.on('walnut/task-handback', (payload) => handbackEvents.push(payload))
    ctx.on('walnut/message-created', ({ message }) => createdMessages.push(message))

    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      const userAll = options.messages
        .filter((m) => m.role === 'user')
        .map((m) => m.content.map((b) => b.text).join(''))
        .join('\n')
      const toolCount = options.messages.filter((m) => m.role === 'tool').length

      // 前台受理 Agent 收到 Worker 退回的越界请求
      if (!sid.startsWith('walnut-task-')) {
        frontdeskSeenPrompts.push(userAll)
        return textChunks('收到，我这边来帮你查明天去上海的高铁票。')
      }

      // 首轮：先进入 needs_input
      if (!userAll.includes('帮我订明天去上海的高铁票')) {
        if (toolCount === 0) {
          return toolCallsChunks([
            {
              id: 'hb_rep_0',
              name: 'task_report',
              args: {
                state: 'needs_input',
                message: '请确认 GPU 对比是按月还是按年？',
                question: '按月还是按年？',
              },
            },
          ])
        }
        return textChunks('等待回答。')
      }

      // 第二轮：收到无关追问 -> 调 hand_back 退回前台 + 维持原任务 needs_input 状态
      if (toolCount === 1) {
        return toolCallsChunks([
          {
            id: 'hb_call_1',
            name: 'hand_back',
            args: {
              reason: '订高铁票属于全新出行诉求，与当前 GPU 报价调研无关',
              original_message: '顺便帮我订明天去上海的高铁票',
            },
          },
        ])
      }
      if (toolCount === 2) {
        return toolCallsChunks([
          {
            id: 'hb_rep_1',
            name: 'task_report',
            args: {
              state: 'needs_input',
              message: '已将订票消息退回前台；本任务仍需确认按月还是按年对比。',
              question: '按月还是按年？',
            },
          },
        ])
      }
      return textChunks('已处理。')
    })

    ctx.llm.registerAdapter(['mock'], mock)

    const dispatched = workers.dispatchTask({
      id: 'task-gpu-hb',
      title: '调研 GPU 报价',
      originMessage: '帮我查 GPU 报价',
    })
    const waiting = await dispatched.done
    assert.equal(waiting.status, 'needs_input')

    // 误投一条不相关的消息给该 Worker
    const followup = workers.replyToTask('task-gpu-hb', '顺便帮我订明天去上海的高铁票')
    const afterFollowup = await followup.done
    assert.equal(afterFollowup.status, 'needs_input')

    // 等待前台受理 Agent 完成退回消息的处理
    await channels.waitForPendingCuts()

    assert.equal(handbackEvents.length, 1)
    assert.equal(handbackEvents[0].taskId, 'task-gpu-hb')
    assert.equal(handbackEvents[0].channelId, EVERYTHING_CHANNEL_ID)
    assert.match(handbackEvents[0].reason, /无关/)
    assert.equal(handbackEvents[0].originalMessage, '顺便帮我订明天去上海的高铁票')

    const reports = store.listTaskReports('task-gpu-hb')
    assert.ok(reports.some((r) => r.message.includes('已退回前台处理')))

    // 验证前台受理 Agent 收到退回原话与防递归上下文，并将回复写入该频道消息流 + 推送前端
    assert.equal(frontdeskSeenPrompts.length, 1)
    assert.match(frontdeskSeenPrompts[0], /顺便帮我订明天去上海的高铁票/)
    assert.match(frontdeskSeenPrompts[0], /后台任务退回通知/)
    assert.match(frontdeskSeenPrompts[0], /task-gpu-hb/)

    const channelMsgs = store.listMessages(EVERYTHING_CHANNEL_ID)
    const handbackUserMsg = channelMsgs.find((m) => m.role === 'user' && m.meta?.handbackFromTaskId === 'task-gpu-hb')
    assert.ok(handbackUserMsg)
    assert.equal(handbackUserMsg.content, '顺便帮我订明天去上海的高铁票')
    const handbackReplyMsg = channelMsgs.find((m) => m.role === 'assistant' && m.content.includes('明天去上海的高铁票'))
    assert.ok(handbackReplyMsg)
    const needsInputBubbles = channelMsgs.filter((m) => m.meta?.fromTaskId === 'task-gpu-hb' && m.meta?.taskState === 'needs_input')
    assert.equal(needsInputBubbles.length, 2, '两次 needs_input 请示均应推送到聊天流')
    assert.ok(createdMessages.some((m) => m.role === 'assistant' && m.content.includes('明天去上海的高铁票')))

    // 同一任务短时间内重复退回同一句话会被去重拦截，防止无限递归
    ctx.emit('walnut/task-handback', {
      taskId: 'task-gpu-hb',
      channelId: EVERYTHING_CHANNEL_ID,
      taskTitle: '调研 GPU 报价',
      reason: '重复退回测试',
      originalMessage: '顺便帮我订明天去上海的高铁票',
    })
    await channels.waitForPendingCuts()
    assert.equal(frontdeskSeenPrompts.length, 1)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Worker chat notifications: progress stays silent; needs_input (with options + silent inject), ready, and failed all push bubbles to chat', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-chat-notify-test-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const { store, channels, workers } = ctx.walnut
    const createdEvents = []
    ctx.on('walnut/message-created', ({ message }) => createdEvents.push(message))

    let frontdeskSawNeedsInputInject = false
    let forwardedTaskId = null

    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      const userTexts = options.messages
        .filter((m) => m.role === 'user')
        .map((m) => m.content.map((b) => b.text).join(''))
      const allUsers = userTexts.join('\n')
      const toolCount = options.messages.filter((m) => m.role === 'tool').length

      if (sid.startsWith('walnut-task-')) {
        // 失败任务：先报 progress（必须静默），再显式报 failed（必须推气泡）
        if (allUsers.includes('同步海外仓库存')) {
          if (toolCount === 0) {
            return toolCallsChunks([
              {
                id: 'fail_prog_1',
                name: 'task_report',
                args: { state: 'progress', message: '正在尝试连接海外仓接口...' },
              },
            ])
          }
          if (toolCount === 1) {
            return toolCallsChunks([
              {
                id: 'fail_rep_1',
                name: 'task_report',
                args: {
                  state: 'failed',
                  message: '海外仓接口鉴权已过期，暂时无法拉取最新库存，请更新密钥后重试。',
                },
              },
            ])
          }
          return textChunks('已汇报失败。')
        }

        // 正常流程任务：progress（静默） -> needs_input（带选项发气泡） -> 用户拍板 -> ready（发气泡）
        if (!allUsers.includes('选 3000 元以内')) {
          if (toolCount === 0) {
            return toolCallsChunks([
              {
                id: 'trip_prog_1',
                name: 'task_report',
                args: { state: 'progress', message: '正在检索机票和酒店价格...' },
              },
            ])
          }
          if (toolCount === 1) {
            return toolCallsChunks([
              {
                id: 'trip_ask_1',
                name: 'task_report',
                args: {
                  state: 'needs_input',
                  message: '已筛选出两套周末出游方案，需要你拍板预算档位',
                  question: '周末出游预算选 3000 元以内还是 5000 元以内？',
                  options: ['3000 元以内（性价比优先）', '5000 元以内（体验优先）'],
                },
              },
            ])
          }
          return textChunks('等待拍板。')
        }

        if (toolCount === 2) {
          return toolCallsChunks([
            {
              id: 'trip_ready_1',
              name: 'task_report',
              args: {
                state: 'ready',
                message: '已按 3000 元以内预算整理好周末出游行程单。',
                summary: '含往返高铁、市中心精品酒店及两日路线。',
              },
            },
          ])
        }
        return textChunks('已交付。')
      }

      // Frontdesk
      const rawLastUser = userTexts[userTexts.length - 1] ?? ''
      const lastUser = rawLastUser.replace(/\n*<walnut-live-context>[\s\S]*?<\/walnut-live-context>\s*$/g, '').trim()
      const lastIsTool = options.messages[options.messages.length - 1]?.role === 'tool'

      if (lastUser.includes('周末出游方案') && !lastIsTool) {
        return toolCallsChunks([
          {
            id: 'fd_trip_1',
            name: 'task_dispatch',
            args: {
              title: '规划周末出游',
              origin_message: '帮我规划一个周末出游方案',
              delivery: 'todo',
            },
          },
        ])
      }
      if (lastUser.includes('选 3000 元以内') && !lastIsTool) {
        if (
          userTexts.some((t) =>
            t.includes('周末出游预算选 3000 元以内还是 5000 元以内')
            && t.includes('task_message'),
          )
        ) {
          frontdeskSawNeedsInputInject = true
        }
        const task = store.listTasks().find((t) => t.title === '规划周末出游')
        forwardedTaskId = task?.id ?? null
        return toolCallsChunks([
          {
            id: 'fd_fwd_1',
            name: 'task_message',
            args: {
              task_id: forwardedTaskId,
              text: '用户拍板：选 3000 元以内',
            },
          },
        ])
      }
      if (lastUser.includes('同步海外仓库存') && !lastIsTool) {
        return toolCallsChunks([
          {
            id: 'fd_fail_1',
            name: 'task_dispatch',
            args: {
              title: '同步海外仓库存',
              origin_message: '帮我同步海外仓库存',
              delivery: 'todo',
            },
          },
        ])
      }
      return textChunks('好的，已安排。')
    })

    ctx.llm.registerAdapter(['mock'], mock)

    // 1. 派发任务 -> progress（静默） -> needs_input（推送气泡 + 静默注入前台）
    const turn1 = await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我规划一个周末出游方案')
    const tripTask = store.listTasks().find((t) => t.title === '规划周末出游')
    assert.ok(tripTask)
    const waiting = await workers.whenTaskSettled(tripTask.id)
    assert.equal(waiting.status, 'needs_input')

    // 等待前台空闲后静默 inject 落地
    await channels.waitForPendingCuts()

    const msgsAfterAsk = store.listMessages(EVERYTHING_CHANNEL_ID)
    // progress 绝不进入聊天流
    assert.equal(
      msgsAfterAsk.some((m) => m.content.includes('正在检索机票和酒店价格')),
      false,
      'progress 必须保持静默，不得发聊天气泡',
    )
    // needs_input 必须推送自然语言请示气泡
    const askBubbles = msgsAfterAsk.filter((m) => m.meta?.fromTaskId === tripTask.id)
    assert.equal(askBubbles.length, 1)
    const askBubble = askBubbles[0]
    assert.equal(askBubble.meta.replyToMessageId, turn1.userMessage.id)
    assert.equal(askBubble.meta.taskTitle, '规划周末出游')
    assert.equal(askBubble.meta.taskState, 'needs_input')
    assert.match(askBubble.content, /已筛选出两套周末出游方案/)
    assert.match(askBubble.content, /周末出游预算选 3000 元以内还是 5000 元以内/)
    assert.match(askBubble.content, /1\. 3000 元以内（性价比优先）/)
    assert.match(askBubble.content, /2\. 5000 元以内（体验优先）/)
    assert.doesNotMatch(askBubble.content, /needs_input|Worker/i, '请示气泡不得暴露技术黑话')
    assert.ok(createdEvents.some((m) => m.id === askBubble.id))

    // 2. 用户直接在聊天流回复拍板 -> 前台通过静默 inject 看到问题并 task_message 转交 -> ready 推送气泡
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '选 3000 元以内')
    assert.equal(frontdeskSawNeedsInputInject, true, '前台会话应通过静默 inject 看到 Worker 刚才的请示内容')
    assert.equal(forwardedTaskId, tripTask.id)

    const ready = await workers.whenTaskSettled(tripTask.id)
    assert.equal(ready.status, 'ready')

    const tripBubblesAfterReady = store
      .listMessages(EVERYTHING_CHANNEL_ID)
      .filter((m) => m.meta?.fromTaskId === tripTask.id)
    assert.equal(tripBubblesAfterReady.length, 2)
    const readyBubble = tripBubblesAfterReady[1]
    assert.equal(readyBubble.meta.taskState, 'ready')
    assert.match(readyBubble.content, /已按 3000 元以内预算整理好周末出游行程单/)
    assert.match(readyBubble.content, /含往返高铁/)
    assert.ok(createdEvents.some((m) => m.id === readyBubble.id))

    // 3. 派发会失败的任务 -> progress（静默） -> failed（推送简明失败原因气泡）
    const turn3 = await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我同步海外仓库存')
    const failTask = store.listTasks().find((t) => t.title === '同步海外仓库存')
    assert.ok(failTask)
    const failed = await workers.whenTaskSettled(failTask.id)
    assert.equal(failed.status, 'failed')

    const msgsAfterFail = store.listMessages(EVERYTHING_CHANNEL_ID)
    assert.equal(
      msgsAfterFail.some((m) => m.content.includes('正在尝试连接海外仓接口')),
      false,
      '失败任务的 progress 也必须保持静默',
    )
    const failBubbles = msgsAfterFail.filter((m) => m.meta?.fromTaskId === failTask.id)
    assert.equal(failBubbles.length, 1)
    assert.equal(failBubbles[0].meta.replyToMessageId, turn3.userMessage.id)
    assert.equal(failBubbles[0].meta.taskTitle, '同步海外仓库存')
    assert.equal(failBubbles[0].meta.taskState, 'failed')
    assert.match(failBubbles[0].content, /海外仓接口鉴权已过期/)
    assert.ok(createdEvents.some((m) => m.id === failBubbles[0].id))
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
