import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { defineTool } from '@deepseek-ai/dsh-tools'
import {
  createWalnutRuntime,
  DEFAULT_FRONTDESK_MAX_TOOL_STEPS,
  DEFAULT_FRONTDESK_PHONE_TIMEOUT_MS,
  DEFAULT_FRONTDESK_TOOL_BUDGET_MS,
  EVERYTHING_CHANNEL_ID,
  formatFrontdeskLocalTime,
  FRONTDESK_DENIED_TOOLS,
  FRONTDESK_PHONE_TOOLS,
  isFrontdeskDeniedTool,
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

function textChunks(text) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens: 20, outputTokens: 10 } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

function toolCallChunks(calls) {
  const chunks = []
  calls.forEach((c, idx) => {
    const argsJson = JSON.stringify(c.arguments ?? {})
    chunks.push({ type: 'block-start', index: idx, blockType: 'tool-call', id: c.id, name: c.name })
    chunks.push({ type: 'tool-call-delta', index: idx, id: c.id, argumentsDelta: argsJson })
    chunks.push({
      type: 'block-end',
      index: idx,
      block: { type: 'tool-call', id: c.id, name: c.name, arguments: c.arguments ?? {} },
    })
  })
  chunks.push({ type: 'usage', usage: { inputTokens: 20, outputTokens: 10 } })
  chunks.push({ type: 'finish', reason: { kind: 'tool-calls' } })
  return chunks
}

function extractSystemText(req) {
  return (req.messages ?? [])
    .filter((m) => m.role === 'system')
    .flatMap((m) => (Array.isArray(m.content) ? m.content : [{ type: 'text', text: String(m.content ?? '') }]))
    .map((b) => b.text ?? '')
    .join('\n')
}

function extractAllUserText(req) {
  return (req.messages ?? [])
    .filter((m) => m.role === 'user')
    .flatMap((m) => (Array.isArray(m.content) ? m.content : [{ type: 'text', text: String(m.content ?? '') }]))
    .map((b) => b.text ?? '')
    .join('\n')
}

test('Frontdesk live local time injection: present every turn without breaking KV-Cache or polluting SQLite', async () => {
  assert.equal(DEFAULT_FRONTDESK_TOOL_BUDGET_MS, 2000)
  assert.equal(DEFAULT_FRONTDESK_MAX_TOOL_STEPS, 2)
  assert.equal(DEFAULT_FRONTDESK_PHONE_TIMEOUT_MS, 1500)
  assert.match(formatFrontdeskLocalTime(new Date('2026-12-17T05:05:00Z'), 'Asia/Shanghai'), /^2026-12-17 周四 13:05/)

  const dir = mkdtempSync(join(tmpdir(), 'walnut-fd-time-'))
  let ctx = null
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      timeZone: 'Asia/Shanghai',
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const mock = new MockAdapter(() => textChunks('现在是周四下午。'))
    ctx.llm.registerAdapter(['mock'], mock)

    await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '今天几号周几？')
    await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '那明天周几？')

    assert.equal(mock.requests.length, 2)
    assert.equal(
      extractSystemText(mock.requests[0]),
      extractSystemText(mock.requests[1]),
      'SystemPrompt prefix must remain byte-identical across turns',
    )
    for (const req of mock.requests) {
      const userText = extractAllUserText(req)
      assert.match(userText, /<walnut-live-context>/)
      assert.match(userText, /### 当前时间\n- \d{4}-\d{2}-\d{2} 周[日一二三四五六] \d{2}:\d{2}/)
    }

    const savedUsers = ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID).filter((m) => m.role === 'user')
    assert.deepEqual(savedUsers.map((m) => m.content), ['今天几号周几？', '那明天周几？'])
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Frontdesk 2s tool budget timeout: aborts slow tool, replies cleanly, and auto-escalates to Worker with handoffContext', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-fd-budget-timeout-'))
  let ctx = null
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      frontdeskToolBudgetMs: 120,
      frontdeskMaxToolSteps: 2,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    let slowToolAborted = false
    ctx.tools.register(defineTool({
      name: 'fast_probe',
      description: '快速查询工具',
      parameters: { topic: { type: 'string', required: true } },
      output: {
        schema: { type: 'object', additionalProperties: false, properties: { text: { type: 'string', required: true } } },
        render: (_args, value) => [{ type: 'text', text: value.text }],
      },
      async execute(args) {
        return { text: `已查到初步数据：${args.topic} 明天下午3点后空闲` }
      },
    }))
    ctx.tools.register(defineTool({
      name: 'slow_probe',
      description: '慢速查询工具',
      parameters: { q: { type: 'string', required: true } },
      output: {
        schema: { type: 'object', additionalProperties: false, properties: { text: { type: 'string', required: true } } },
        render: (_args, value) => [{ type: 'text', text: value.text }],
      },
      async execute(_args, exec) {
        return await new Promise((resolve, reject) => {
          const t = setTimeout(() => resolve({ text: 'too late' }), 2000)
          exec?.signal?.addEventListener('abort', () => {
            clearTimeout(t)
            slowToolAborted = true
            reject(exec.signal.reason ?? new Error('Aborted'))
          }, { once: true })
        })
      },
    }))

    let workerInitialPrompt = ''
    let frontdeskStep = 0
    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-task-')) {
        const userMsgs = (options.messages ?? []).filter((m) => m.role === 'user')
        if (!workerInitialPrompt && userMsgs.length > 0) {
          workerInitialPrompt = extractAllUserText(options)
        }
        const toolMsgs = (options.messages ?? []).filter((m) => m.role === 'tool')
        if (toolMsgs.length === 0) {
          return toolCallChunks([{
            id: 'w-report-1',
            name: 'task_report',
            arguments: { state: 'ready', summary: '已查清并整理好结果', message: '后台已经帮你查完了！' },
          }])
        }
        return textChunks('已完成汇报。')
      }

      frontdeskStep += 1
      if (frontdeskStep === 1) {
        return toolCallChunks([{ id: 'fd-1', name: 'fast_probe', arguments: { topic: '日程' } }])
      }
      if (frontdeskStep === 2) {
        return toolCallChunks([{ id: 'fd-2', name: 'slow_probe', arguments: { q: '全网比价' } }])
      }
      return textChunks('我再去仔细查一下，马上回你。')
    })
    ctx.llm.registerAdapter(['mock'], mock)

    const startedAt = Date.now()
    const turn = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我查下日程并比价')
    const elapsedMs = Date.now() - startedAt

    assert.ok(elapsedMs < 1500, `Frontdesk must return quickly after budget timeout, got ${elapsedMs}ms`)
    assert.equal(slowToolAborted, true, 'Slow tool must receive abort signal when budget expires')
    const assistantReplies = ctx.walnut.store.listMessages(EVERYTHING_CHANNEL_ID).filter((m) => m.role === 'assistant')
    assert.ok(assistantReplies.some((m) => /查一下|马上回你/.test(m.content)), 'Frontdesk must reply naturally after escalation')

    const tasks = ctx.walnut.store.listTasks()
    assert.equal(tasks.length, 1, 'Budget timeout must auto-dispatch exactly 1 background Worker task')
    assert.equal(tasks[0].delivery, 'chat')
    const settled = await ctx.walnut.workers.whenTaskSettled(tasks[0].id)
    assert.equal(settled.status, 'ready')

    assert.match(workerInitialPrompt, /前台已完成的进展与工具结果/)
    assert.match(workerInitialPrompt, /明天下午3点后空闲/)
    assert.match(workerInitialPrompt, /slow_probe/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Frontdesk max tool steps (2 steps): 3rd step auto-escalates to Worker with prior tool results', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-fd-max-steps-'))
  let ctx = null
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      frontdeskToolBudgetMs: 2000,
      frontdeskMaxToolSteps: 2,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    let callCount = 0
    ctx.tools.register(defineTool({
      name: 'step_probe',
      description: '单步快查工具',
      parameters: { n: { type: 'integer', required: true } },
      output: {
        schema: { type: 'object', additionalProperties: false, properties: { text: { type: 'string', required: true } } },
        render: (_args, value) => [{ type: 'text', text: value.text }],
      },
      async execute(args) {
        callCount += 1
        return { text: `第${args.n}步结果` }
      },
    }))

    let workerInitialPrompt = ''
    let fdStep = 0
    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-task-')) {
        if (!workerInitialPrompt) workerInitialPrompt = extractAllUserText(options)
        const toolMsgs = (options.messages ?? []).filter((m) => m.role === 'tool')
        if (toolMsgs.length === 0) {
          return toolCallChunks([{
            id: 'w-report-2',
            name: 'task_report',
            arguments: { state: 'ready', summary: '完成第3步', message: '全部查完啦' },
          }])
        }
        return textChunks('done')
      }

      fdStep += 1
      if (fdStep <= 3) {
        return toolCallChunks([{ id: `fd-step-${fdStep}`, name: 'step_probe', arguments: { n: fdStep } }])
      }
      return textChunks('我去继续查，稍后回你。')
    })
    ctx.llm.registerAdapter(['mock'], mock)

    await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我连续查三件事')
    assert.equal(callCount, 2, '3rd tool step must be blocked before execution')

    const tasks = ctx.walnut.store.listTasks()
    assert.equal(tasks.length, 1)
    const settled = await ctx.walnut.workers.whenTaskSettled(tasks[0].id)
    assert.equal(settled.status, 'ready')
    assert.match(workerInitialPrompt, /第1步结果/)
    assert.match(workerInitialPrompt, /第2步结果/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Frontdesk read-only phone tools: short timeout & strict read-only system_state, while Phone Use remains denied', async () => {
  assert.ok(FRONTDESK_DENIED_TOOLS.includes('phone_tap'))
  assert.ok(FRONTDESK_DENIED_TOOLS.includes('update_goal'))
  assert.equal(isFrontdeskDeniedTool('mcp__any__tool'), true)
  assert.equal(isFrontdeskDeniedTool('phone_calendar_list'), false)
  assert.deepEqual(
    [...FRONTDESK_PHONE_TOOLS].sort(),
    ['phone_calendar_list', 'phone_contacts_search', 'phone_location', 'phone_system_state'],
  )

  const dir = mkdtempSync(join(tmpdir(), 'walnut-fd-phone-ro-'))
  let ctx = null
  try {
    let seenSystemStateArgs = null
    const fakeBridge = {
      baseUrl: 'http://fake-bridge',
      token: 'tok',
      isConfigured: () => true,
      async callTool({ tool, args, signal }) {
        if (tool === 'phone_system_state') {
          seenSystemStateArgs = args
          return { ok: true, result: { text: '电量 82%，Wi-Fi 已连接' } }
        }
        if (tool === 'phone_location') {
          return await new Promise((resolve, reject) => {
            const t = setTimeout(() => resolve({ ok: true, result: { text: 'late' } }), 2000)
            signal?.addEventListener('abort', () => {
              clearTimeout(t)
              reject(signal.reason ?? new Error('timeout'))
            }, { once: true })
          })
        }
        return { ok: true, result: { text: 'ok' } }
      },
      async getDeviceState() { return null },
    }

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      phoneBridge: fakeBridge,
      frontdeskPhoneTimeoutMs: 80,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const sysTool = ctx.tools.get('phone_system_state')
    await assert.rejects(() => sysTool.execute({ action: 'set_dnd' }), /must be one of/)
    const sysRes = await sysTool.execute({ action: 'get' })
    assert.equal(sysRes.ok, true)
    assert.deepEqual(seenSystemStateArgs, { action: 'get' })

    const locTool = ctx.tools.get('phone_location')
    const startedAt = Date.now()
    const locRes = await locTool.execute({})
    assert.equal(locRes.ok, false)
    assert.match(locRes.text, /超时/)
    assert.ok(Date.now() - startedAt < 800, 'Frontdesk phone read-only timeout must fire promptly')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
