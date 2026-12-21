import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { defineTool } from '@deepseek-ai/dsh-tools'
import { renderPrompt } from '@deepseek-ai/dsh-system-prompt'
import { createWalnutRuntime, FRONTDESK_ALLOWED_TOOLS } from '../src/index.mjs'

class ScriptedLlmAdapter extends LlmAdapter {
  constructor(handler) {
    super()
    this.handler = handler
    this.calls = []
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
    this.calls.push(options)
    const actions = await this.handler(options, this.calls.length)
    for (const chunk of actions) {
      yield chunk
    }
  }
}

function textChunks(text) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens: 120, outputTokens: 20 } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

function toolCallChunks(calls) {
  const out = []
  calls.forEach((call, idx) => {
    const argsStr = typeof call.arguments === 'string' ? call.arguments : JSON.stringify(call.arguments ?? {})
    out.push({ type: 'block-start', index: idx, blockType: 'tool-call' })
    out.push({ type: 'tool-call-delta', index: idx, id: call.id, name: call.name, argumentsDelta: argsStr })
    out.push({
      type: 'block-end',
      index: idx,
      block: { type: 'tool-call', id: call.id, name: call.name, arguments: argsStr },
    })
  })
  out.push({ type: 'usage', usage: { inputTokens: 150, outputTokens: 40 } })
  out.push({ type: 'finish', reason: { kind: 'tool-calls' } })
  return out
}

function extractSystemText(options) {
  return (options.messages ?? [])
    .filter((m) => m.role === 'system')
    .flatMap((m) => m.content ?? [])
    .filter((b) => b.type === 'text')
    .map((b) => b.text)
    .join('\n')
}

test('Worker built-in Code Mode (run_code) runs alongside normal tools with SDK declarations and executes bound tools', async () => {
  const tmpDir = mkdtempSync(join(tmpdir(), 'walnut-codemode-'))
  let observedToolNames = []
  let observedSystemPrompt = ''
  let codeRunOutput = ''
  let workerStep = 0
  const calcDoubleCalls = []

  const adapter = new ScriptedLlmAdapter((options) => {
    if (options.sessionId?.startsWith('walnut-task-')) {
      workerStep++
      if (workerStep === 1) {
        observedToolNames = (options.tools ?? []).map((t) => t.name)
        observedSystemPrompt = extractSystemText(options)
        return toolCallChunks([
          {
            id: 'tc_code_1',
            name: 'run_code',
            arguments: {
              description: 'Double two numbers via bound tools and sum them',
              code: [
                'const a = await tools.calc_double({ n: 21 });',
                'const b = await tools.calc_double({ n: 10 });',
                'console.log(JSON.stringify({ sum: a.value + b.value, first: a.value }));',
              ].join('\n'),
            },
          },
        ])
      }
      if (workerStep === 2) {
        // Step 2: inspect run_code result and directly call normal tool `task_report` (NO mode switch!)
        const lastMsg = options.messages[options.messages.length - 1]
        codeRunOutput = (lastMsg?.content ?? [])
          .filter((b) => b.type === 'text')
          .map((b) => b.text)
          .join('\n')
        return toolCallChunks([
          {
            id: 'tc_report_1',
            name: 'task_report',
            arguments: {
              state: 'ready',
              message: 'Code Mode 批量执行完成',
              summary: codeRunOutput,
            },
          },
        ])
      }
      return textChunks('Code Mode 执行完毕。')
    }
    return textChunks('收到')
  })

  const ctx = await createWalnutRuntime({
    dbPath: join(tmpDir, 'walnut.db'),
    sessionsDir: join(tmpDir, 'sessions'),
    dataDir: tmpDir,
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    // 这两个用例只验工具隔离与能力边界，关掉 RSI 以免后台复盘/做梦的额外模型调用污染观察结果
    rsi: false,
    agentOptions: { provider: 'mock', model: 'mock-v1' },
    decorateWorker: (agentCtx) => {
      agentCtx.tools.register(defineTool({
        name: 'calc_double',
        description: 'Return 2 * n for testing PTC Code Mode bindings',
        parameters: {
          n: { type: 'number', required: true, description: 'Number to double' },
        },
        output: {
          schema: {
            type: 'object',
            additionalProperties: false,
            properties: {
              value: { type: 'number', required: true },
            },
          },
          render: (_args, val) => [{ type: 'text', text: String(val.value) }],
        },
        execute: async ({ n }) => {
          calcDoubleCalls.push(n)
          return { value: n * 2 }
        },
      }))
    },
  })
  ctx.llm.registerAdapter(['mock'], adapter)

  try {
    // Frontdesk check: NO run_code, NO tools:sdk
    const fdAgent = await ctx.walnut.channels.ensureAgent('everything')
    const fdTools = ctx.tools.getAll(fdAgent).map((t) => t.name).sort()
    assert.ok(!fdTools.includes('run_code'), 'Frontdesk must NOT expose run_code')
    const fdAssembly = await ctx.systemPrompt.assemble({ scope: fdAgent, agent: fdAgent })
    const fdPrompt = renderPrompt(fdAssembly)
    assert.ok(!fdPrompt.includes('calc_double'), 'Frontdesk prompt must not include Worker SDK')
    assert.ok(!fdAssembly.sections.some((s) => s.name === 'tools:sdk'), 'Frontdesk must not have tools:sdk section')

    // Dispatch Worker and run real run_code + direct task_report
    const { task, done } = ctx.walnut.workers.dispatchTask({
      title: '测试内置 Code Mode',
      brief: '用 run_code 调用 calc_double 并汇报',
    })
    const settled = await done
    assert.equal(settled.status, 'ready')

    // Verify run_code AND normal tools coexisted in the exact same turn (no mode switch!)
    assert.ok(observedToolNames.includes('run_code'), 'Worker must expose run_code')
    assert.ok(observedToolNames.includes('task_report'), 'Worker must also expose direct task_report alongside run_code')
    assert.ok(observedToolNames.includes('calc_double'), 'Worker must also expose direct calc_double alongside run_code')
    assert.ok(observedToolNames.includes('todo_write'), 'Worker must expose todo_write')
    assert.ok(observedToolNames.includes('create_goal'), 'Worker must expose create_goal')
    assert.ok(observedToolNames.includes('schedule_create'), 'Worker must expose schedule_create')
    assert.ok(observedToolNames.includes('web_fetch'), 'Worker must expose web_fetch')

    // Verify Worker prompt includes TypeScript SDK declarations for bound tools AND does not enforce PTC-only
    assert.ok(observedSystemPrompt.includes('calc_double'), 'Worker systemPrompt must expose TypeScript SDK declarations for bound tools')
    assert.ok(!observedSystemPrompt.includes('is the only tool you can call directly'), 'Worker must NOT be locked into PTC-only mode')

    // Verify run_code actually executed inside Node process and returned { sum: 62, first: 42 }
    assert.deepEqual(calcDoubleCalls, [21, 10], 'Bound tool calc_double must have been invoked from inside run_code')
    assert.ok(codeRunOutput.includes('62'), `Expected run_code output to contain 62, got: ${codeRunOutput}`)
    assert.ok(codeRunOutput.includes('42'), `Expected run_code output to contain 42, got: ${codeRunOutput}`)
    assert.equal(ctx.walnut.store.getTask(task.id).status, 'ready')
  } finally {
    await ctx.walnut.dispose()
    rmSync(tmpDir, { recursive: true, force: true })
  }
})

test('Worker todo_write (allowParallelInProgress) projects checklist/todos live into SQLite tasks & SSE task.updated', async () => {
  const tmpDir = mkdtempSync(join(tmpdir(), 'walnut-todo-'))
  let step = 0
  const taskUpdatedEvents = []

  const adapter = new ScriptedLlmAdapter((options) => {
    if (!options.sessionId?.startsWith('walnut-task-')) return textChunks('收到')
    step++
    if (step === 1) {
      return toolCallChunks([
        {
          id: 'tc_todo_1',
          name: 'todo_write',
          arguments: {
            todos: [
              { content: '调研方案 A', status: 'in_progress' },
              { content: '调研方案 B', status: 'in_progress' },
              { content: '汇总结论', status: 'pending' },
            ],
          },
        },
      ])
    }
    if (step === 2) {
      return toolCallChunks([
        {
          id: 'tc_todo_2',
          name: 'todo_write',
          arguments: {
            todos: [
              { content: '调研方案 A', status: 'completed' },
              { content: '调研方案 B', status: 'completed' },
              { content: '汇总结论', status: 'completed' },
            ],
          },
        },
        {
          id: 'tc_rep_1',
          name: 'task_report',
          arguments: { state: 'ready', message: '全部子项已完成' },
        },
      ])
    }
    return textChunks('全部完成。')
  })

  const ctx = await createWalnutRuntime({
    dbPath: join(tmpDir, 'walnut.db'),
    sessionsDir: join(tmpDir, 'sessions'),
    dataDir: tmpDir,
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    // 这两个用例只验工具隔离与能力边界，关掉 RSI 以免后台复盘/做梦的额外模型调用污染观察结果
    rsi: false,
    agentOptions: { provider: 'mock', model: 'mock-v1' },
  })
  ctx.llm.registerAdapter(['mock'], adapter)
  ctx.on('walnut/task-updated', ({ task }) => {
    taskUpdatedEvents.push({ status: task.status, checklist: task.checklist, todos: task.todos })
  })

  try {
    const { task, done } = ctx.walnut.workers.dispatchTask({
      title: '并行调研任务',
      brief: '同时推进 A 和 B 并记录 checklist',
    })
    const settled = await done
    assert.equal(settled.status, 'ready')

    // Verify allowParallelInProgress: true succeeded (2 simultaneous in_progress items recorded)
    const sawParallel = taskUpdatedEvents.some(
      (ev) => ev.checklist.filter((item) => item.status === 'in_progress').length === 2,
    )
    assert.ok(sawParallel, 'Expected SSE task-updated event carrying 2 parallel in_progress checklist items')

    // Verify final persisted checklist & todos alias in SQLite
    const stored = ctx.walnut.store.getTask(task.id)
    assert.equal(stored.checklist.length, 3)
    assert.deepEqual(stored.todos, stored.checklist)
    assert.ok(stored.checklist.every((item) => item.status === 'completed'))
  } finally {
    await ctx.walnut.dispose()
    rmSync(tmpDir, { recursive: true, force: true })
  }
})

test('Worker official DSH plugins (Goal, Plan-Mode, Schedule, Web, Guard, Spill, Pruner, Time) mounted & strictly isolated from Frontdesk KV-Cache', async () => {
  const tmpDir = mkdtempSync(join(tmpdir(), 'walnut-caps-'))
  const frontdeskRequests = []
  let workerStep = 0
  let goalResultText = ''

  const adapter = new ScriptedLlmAdapter((options) => {
    if (options.sessionId?.startsWith('walnut-task-')) {
      workerStep++
      if (workerStep === 1) {
        return toolCallChunks([
          {
            id: 'tc_goal_1',
            name: 'create_goal',
            arguments: { objective: '完成三家云厂商价格核验并输出对比表' },
          },
        ])
      }
      if (workerStep === 2) {
        const lastMsg = options.messages[options.messages.length - 1]
        goalResultText = (lastMsg?.content ?? []).filter((b) => b.type === 'text').map((b) => b.text).join('\n')
        return toolCallChunks([
          {
            id: 'tc_goal_done',
            name: 'complete_goal',
            arguments: { summary: '已完成价格核验' },
          },
          {
            id: 'tc_rep_done',
            name: 'task_report',
            arguments: { state: 'ready', message: '目标与排期核验完成' },
          },
        ])
      }
      return textChunks('目标完成。')
    }
    frontdeskRequests.push({
      system: extractSystemText(options),
      tools: (options.tools ?? []).map((t) => t.name).sort(),
      messages: options.messages ?? [],
    })
    return textChunks('好，收到。')
  })

  const ctx = await createWalnutRuntime({
    dbPath: join(tmpDir, 'walnut.db'),
    sessionsDir: join(tmpDir, 'sessions'),
    dataDir: tmpDir,
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    // 这两个用例只验工具隔离与能力边界，关掉 RSI 以免后台复盘/做梦的额外模型调用污染观察结果
    rsi: false,
    timeContextRefreshIntervalMs: 0, // force time-context on every eligible step to prove Frontdesk isolation!
    agentOptions: { provider: 'mock', model: 'mock-v1' },
  })
  ctx.llm.registerAdapter(['mock'], adapter)

  try {
    // 1. Verify all official DSH services are mounted
    assert.ok(ctx.get('ptcRuntime'), 'ptcRuntime must be mounted')
    assert.ok(ctx.get('goals'), 'goals service must be mounted')
    assert.ok(ctx.get('planMode'), 'planMode service must be mounted')
    assert.ok(ctx.get('schedule'), 'schedule service must be mounted')
    assert.ok(ctx.get('web'), 'web service must be mounted')
    assert.ok(ctx.get('spillStore'), 'spillStore must be mounted')
    assert.ok(ctx.get('toolResultPruner'), 'toolResultPruner must be mounted')

    // 2. Verify Frontdesk across 2 turns: exact 13 light tools, byte-identical systemPrompt, ZERO time-context leak
    await ctx.walnut.channels.send('everything', '早安')
    await (await ctx.walnut.channels.ensureAgent('everything')).whenIdle()
    await ctx.walnut.channels.send('everything', '今天有什么安排')
    await (await ctx.walnut.channels.ensureAgent('everything')).whenIdle()

    assert.equal(frontdeskRequests.length, 2)
    const expectedFrontdeskTools = [...FRONTDESK_ALLOWED_TOOLS].sort()
    assert.deepEqual(frontdeskRequests[0].tools, expectedFrontdeskTools)
    assert.deepEqual(frontdeskRequests[1].tools, expectedFrontdeskTools)
    assert.equal(
      frontdeskRequests[0].system,
      frontdeskRequests[1].system,
      'Frontdesk systemPrompt must remain byte-identical within window',
    )
    for (const req of frontdeskRequests) {
      assert.ok(!req.system.includes('create_goal'), 'Frontdesk systemPrompt must not leak tool:goal')
      assert.ok(!req.system.includes('Plan mode is active'), 'Frontdesk systemPrompt must not leak plan-mode')
      const hasTimeReminder = req.messages.some((m) => m?.source?.kind === 'time-context')
      assert.equal(hasTimeReminder, false, 'Frontdesk must NOT receive time-context reminders')
    }

    // 3. Verify Worker can invoke create_goal / complete_goal AND receives time-context
    const { done } = ctx.walnut.workers.dispatchTask({
      title: '核验云厂商价格',
      brief: '建立目标并完成',
    })
    const settled = await done
    assert.equal(settled.status, 'ready')
    assert.ok(goalResultText.length > 0, 'Worker create_goal must execute and return result')

    const workerCalls = adapter.calls.filter((c) => c.sessionId?.startsWith('walnut-task-'))
    assert.ok(workerCalls.length >= 2)
    const workerSawTimeContext = workerCalls.some((c) =>
      (c.messages ?? []).some((m) => m?.source?.kind === 'time-context'),
    )
    assert.ok(workerSawTimeContext, 'Worker must receive dsh-time-context reminders')
  } finally {
    await ctx.walnut.dispose()
    rmSync(tmpDir, { recursive: true, force: true })
  }
})
