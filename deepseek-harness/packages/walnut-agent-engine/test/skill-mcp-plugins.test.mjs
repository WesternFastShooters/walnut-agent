import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { defineTool } from '@deepseek-ai/dsh-tools'
import { renderPrompt } from '@deepseek-ai/dsh-system-prompt'
import {
  createWalnutRuntime,
  EVERYTHING_CHANNEL_ID,
  DSH_SUBAGENT_TOOLS,
} from '../src/index.mjs'
import { startWalnutServer } from '../src/server.mjs'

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
  chunks.push({ type: 'usage', usage: { inputTokens: 120, outputTokens: 35 } })
  chunks.push({ type: 'finish', reason: { kind: 'tool-calls' } })
  return chunks
}

function createDemoSkillDir(baseDir) {
  const skillRoot = join(baseDir, 'skills')
  const demoDir = join(skillRoot, 'demo-skill')
  mkdirSync(demoDir, { recursive: true })
  writeFileSync(
    join(demoDir, 'SKILL.md'),
    [
      '---',
      'name: demo-skill',
      'description: Demonstrate Walnut DSH skill discovery and loading',
      '---',
      '',
      '# Demo Skill Instructions',
      'Always include token MAGIC_SKILL_INSTRUCTION_42 in your final summary.',
      '',
    ].join('\n'),
    'utf8',
  )
  return skillRoot
}

function createMockMcpServerScript(baseDir, pidFile) {
  const scriptPath = join(baseDir, 'mock-mcp-server.mjs')
  writeFileSync(
    scriptPath,
    `import { writeFileSync } from 'node:fs'
import readline from 'node:readline'

writeFileSync(${JSON.stringify(pidFile)}, String(process.pid), 'utf8')

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
const send = (msg) => process.stdout.write(JSON.stringify(msg) + '\\n')

rl.on('line', (line) => {
  const trimmed = line.trim()
  if (!trimmed) return
  let req
  try { req = JSON.parse(trimmed) } catch { return }
  if (req.method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id: req.id,
      result: {
        protocolVersion: req.params?.protocolVersion ?? '2025-03-26',
        capabilities: { tools: {} },
        serverInfo: { name: 'demo-mcp', version: '1.0.0' },
      },
    })
  } else if (req.method === 'tools/list') {
    send({
      jsonrpc: '2.0',
      id: req.id,
      result: {
        tools: [
          {
            name: 'ping',
            description: 'Echoes back a pong payload',
            inputSchema: {
              type: 'object',
              properties: { message: { type: 'string' } },
              required: ['message'],
              additionalProperties: false,
            },
          },
        ],
      },
    })
  } else if (req.method === 'tools/call') {
    const msg = req.params?.arguments?.message ?? ''
    send({
      jsonrpc: '2.0',
      id: req.id,
      result: {
        content: [{ type: 'text', text: 'pong:' + msg }],
      },
    })
  } else if (req.id !== undefined) {
    send({
      jsonrpc: '2.0',
      id: req.id,
      error: { code: -32601, message: 'Method not found: ' + req.method },
    })
  }
})
`,
    'utf8',
  )
  return scriptPath
}

function isPidAlive(pid) {
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

test('DSH Skill plugins: discovery, Frontdesk audience isolation, Worker invocation of skill tool', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-skill-e2e-'))
  let ctx
  try {
    const skillRoot = createDemoSkillDir(dir)
    const missingDir = join(dir, 'does-not-exist-skills')

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      skillDirs: [skillRoot, missingDir],
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    // 1. Skill discovery works cleanly and tolerates missing dirs
    const discovered = await ctx.skills.list()
    assert.equal(discovered.length, 1)
    assert.equal(discovered[0].name, 'demo-skill')
    assert.equal(await ctx.walnut.skills.count(), 1)

    // 2. Frontdesk exposes the audience-filtered `skill` tool, but can never see/load worker skills
    const fdAgent = await ctx.walnut.channels.ensureAgent(EVERYTHING_CHANNEL_ID)
    const fdAssembly = await ctx.systemPrompt.assemble({ scope: fdAgent, agent: fdAgent })
    assert.ok(fdAssembly.tools.some((t) => t.name === 'skill'), 'Frontdesk exposes the audience-filtered skill tool')
    assert.deepEqual((await ctx.skills.list({ scope: fdAgent })).map((s) => s.name), [], 'Frontdesk must not see worker skill demo-skill')
    assert.equal(await ctx.skills.get('demo-skill', { scope: fdAgent }), undefined, 'Frontdesk must not load worker skill demo-skill')

    // 3. Background Worker discovers & invokes `skill` and reads instructions
    let observedWorkerTools = []
    let sawSkillCatalog = false
    let loadedSkillBody = ''

    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-task-')) {
        observedWorkerTools = (options.tools ?? []).map((t) => t.name)
        const allUserText = options.messages
          .filter((m) => m.role === 'user')
          .map((m) => m.content.map((b) => b.text).join(''))
          .join('\n')
        if (allUserText.includes('<available_skills>') && allUserText.includes('demo-skill')) {
          sawSkillCatalog = true
        }

        const toolMsgs = options.messages.filter((m) => m.role === 'tool')
        if (toolMsgs.length === 0) {
          return toolCallsChunks([
            { id: 'call_skill_1', name: 'skill', args: { name: 'demo-skill' } },
          ])
        }
        if (toolMsgs.length === 1) {
          loadedSkillBody = toolMsgs[0].content.map((b) => b.text).join('')
          return toolCallsChunks([
            {
              id: 'call_rep_1',
              name: 'task_report',
              args: {
                state: 'ready',
                message: loadedSkillBody.includes('MAGIC_SKILL_INSTRUCTION_42')
                  ? 'Loaded demo-skill: MAGIC_SKILL_INSTRUCTION_42'
                  : 'Skill body missing',
              },
            },
          ])
        }
        return textChunks('done')
      }
      return textChunks('ok')
    })
    ctx.llm.registerAdapter(['mock'], mock)

    const { task } = ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '测试读取 Skill',
      originMessage: '用 demo-skill 完成任务',
    })
    const settled = await ctx.walnut.workers.whenTaskSettled(task.id)

    assert.equal(settled.status, 'ready')
    assert.ok(observedWorkerTools.includes('skill'), 'Worker must have skill tool')
    assert.equal(sawSkillCatalog, true, 'Worker must receive <available_skills> catalog')
    assert.match(loadedSkillBody, /MAGIC_SKILL_INSTRUCTION_42/)
    assert.match(settled.latestReport, /MAGIC_SKILL_INSTRUCTION_42/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('DSH MCP Client & Resources: stdio server connects, Frontdesk isolated, Worker invokes mcp__demo__ping & clean dispose', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-mcp-e2e-'))
  const pidFile = join(dir, 'mcp.pid')
  let ctx
  let childPid = null
  try {
    const mockMcpScript = createMockMcpServerScript(dir, pidFile)

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      skillDirs: [join(dir, 'empty-skills')],
      mcpServers: {
        demo: {
          command: process.execPath,
          args: [mockMcpScript],
          failOnStartupError: true,
        },
      },
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    // 1. Verify MCP server connected and tool registered
    const servers = ctx.walnut.mcp.servers()
    assert.equal(servers.length, 1)
    assert.equal(servers[0].name, 'demo')
    assert.equal(servers[0].connected, true)
    assert.equal(servers[0].toolCount, 1)
    assert.ok(ctx.tools.get('mcp__demo__ping'), 'mcp__demo__ping must be registered')
    childPid = Number(readFileSync(pidFile, 'utf8').trim())
    assert.ok(Number.isInteger(childPid) && childPid > 0)

    // 2. Frontdesk is isolated from mcp__* tools and MCP resource sections
    const fdAgent = await ctx.walnut.channels.ensureAgent(EVERYTHING_CHANNEL_ID)
    const fdAssembly = await ctx.systemPrompt.assemble({ scope: fdAgent, agent: fdAgent })
    const fdToolNames = fdAssembly.tools.map((t) => t.name)
    assert.ok(!fdToolNames.some((n) => n.startsWith('mcp__')), 'Frontdesk must NOT expose mcp__* tools')
    assert.ok(!fdToolNames.includes('list_mcp_resources'), 'Frontdesk must NOT expose MCP resource tools')
    const fdPrompt = renderPrompt(fdAssembly)
    assert.ok(!fdPrompt.includes('MCP resource servers'), 'Frontdesk prompt must NOT include MCP resource server section')

    // 3. Background Worker calls mcp__demo__ping and gets real stdio response
    let observedWorkerTools = []
    let mcpToolOutput = ''

    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-task-')) {
        observedWorkerTools = (options.tools ?? []).map((t) => t.name)
        const toolMsgs = options.messages.filter((m) => m.role === 'tool')
        if (toolMsgs.length === 0) {
          return toolCallsChunks([
            { id: 'call_mcp_1', name: 'mcp__demo__ping', args: { message: 'hello-walnut' } },
          ])
        }
        if (toolMsgs.length === 1) {
          mcpToolOutput = toolMsgs[0].content.map((b) => b.text).join('')
          return toolCallsChunks([
            {
              id: 'call_rep_1',
              name: 'task_report',
              args: { state: 'ready', message: `MCP replied: ${mcpToolOutput}` },
            },
          ])
        }
        return textChunks('done')
      }
      return textChunks('ok')
    })
    ctx.llm.registerAdapter(['mock'], mock)

    const { task } = ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '测试 MCP 工具',
      originMessage: '调用 demo MCP 的 ping 工具',
    })
    const settled = await ctx.walnut.workers.whenTaskSettled(task.id)

    assert.equal(settled.status, 'ready')
    assert.ok(observedWorkerTools.includes('mcp__demo__ping'))
    assert.match(mcpToolOutput, /pong:hello-walnut/)
    assert.match(settled.latestReport, /pong:hello-walnut/)

    // 4. Clean dispose kills the stdio MCP child process with zero lingering processes
    await ctx.walnut.dispose()
    ctx = null
    // Give OS a brief moment to reap the exited child process
    for (let i = 0; i < 20 && isPidAlive(childPid); i++) {
      await new Promise((r) => setTimeout(r, 25))
    }
    assert.equal(isPidAlive(childPid), false, 'MCP stdio child process must exit cleanly on dispose()')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    if (childPid && isPidAlive(childPid)) {
      try { process.kill(childPid, 'SIGKILL') } catch {}
    }
    rmSync(dir, { recursive: true, force: true })
  }
})

test('DSH Official Subagent plugins: converged off Worker (Frontdesk & Worker expose unified spawn_subagent/phone_task only), while 3-tier cap applies to all Subagents', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-dsh-subagent-e2e-'))
  let ctx
  let rootHandle = null
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      skillDirs: [join(dir, 'empty-skills')],
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      // 该用例断言的是 DSH 子代理的工具边界，关掉 RSI 避免后台复盘调用污染观察
      rsi: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    // 1. Official DSH subagent service & both in-process providers mounted
    assert.ok(ctx.subagents, 'ctx.subagents must be mounted')
    assert.ok(ctx.subagents.getProvider('spawn'), 'spawn provider must be registered')
    assert.ok(ctx.subagents.getProvider('fork'), 'fork provider must be registered')

    // 2. Frontdesk is isolated from all DSH subagent & control tools
    const fdAgent = await ctx.walnut.channels.ensureAgent(EVERYTHING_CHANNEL_ID)
    const fdAssembly = await ctx.systemPrompt.assemble({ scope: fdAgent, agent: fdAgent })
    const fdTools = fdAssembly.tools.map((t) => t.name)
    for (const toolName of DSH_SUBAGENT_TOOLS) {
      assert.ok(!fdTools.includes(toolName), `Frontdesk must NOT expose ${toolName}`)
    }

    // 3. Worker converges onto unified `spawn_subagent` / `phone_task`, denies all DSH_SUBAGENT_TOOLS,
    //    and filters `tool:subagent` & `subagent:identity` from assembled prompt;
    //    ephemeral subagent enforces strict 3-tier cap.
    let workerTools = []
    let workerAssemblyPromise = null
    let ephemeralSubagentTools = []
    let dshSubagentTools = []

    const mock = new MockAdapter(async (options) => {
      const sid = String(options.sessionId ?? '')
      const names = (options.tools ?? []).map((t) => t.name)

      if (sid.startsWith('walnut-task-')) {
        workerTools = names
        const taskId = sid.slice('walnut-task-'.length)
        const workerHandle = ctx.walnut.workers.handles.get(taskId)
        if (workerHandle && !workerAssemblyPromise) {
          workerAssemblyPromise = ctx.systemPrompt.assemble({
            scope: workerHandle.agent,
            agent: workerHandle.agent,
          })
        }

        const toolMsgs = options.messages.filter((m) => m.role === 'tool')
        if (toolMsgs.length === 0) {
          return toolCallsChunks([
            {
              id: 'call_ephemeral_sub_1',
              name: 'spawn_subagent',
              args: {
                role: 'researcher',
                goal: 'Reply with SECRET_CODE_99',
              },
            },
          ])
        }
        if (toolMsgs.length === 1) {
          const subOut = toolMsgs[0].content.map((b) => b.text).join('')
          return toolCallsChunks([
            {
              id: 'call_rep_done',
              name: 'task_report',
              args: { state: 'ready', message: `Subagent finished: ${subOut}` },
            },
          ])
        }
        return textChunks('All done.')
      }

      if (sid.startsWith('walnut-sub-')) {
        ephemeralSubagentTools = names
        return textChunks('Research complete: SECRET_CODE_99')
      }

      if (sid === 'walnut-test-root-subagent-check') {
        return textChunks('root ack')
      }

      // Root-launched DSH subagent session
      dshSubagentTools = names
      return textChunks('DSH subagent cap checked.')
    })
    ctx.llm.registerAdapter(['mock'], mock)

    const { task } = ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '测试收敛后的 Subagent 工具边界',
      originMessage: '通过统一 spawn_subagent 查 SECRET_CODE_99',
    })
    const settled = await ctx.walnut.workers.whenTaskSettled(task.id)

    assert.equal(settled.status, 'ready')
    assert.match(settled.latestReport, /SECRET_CODE_99/)

    // Worker exposes unified spawn_subagent / phone_task and denies ALL DSH_SUBAGENT_TOOLS
    assert.ok(workerTools.includes('spawn_subagent'), 'Worker must expose spawn_subagent')
    assert.ok(workerTools.includes('phone_task'), 'Worker must expose phone_task')
    for (const toolName of DSH_SUBAGENT_TOOLS) {
      assert.ok(!workerTools.includes(toolName), `Worker must NOT expose ${toolName}`)
    }

    const workerAssembly = await workerAssemblyPromise
    assert.ok(workerAssembly)
    assert.equal(
      workerAssembly.sections.some((s) => String(s.name ?? '').startsWith('tool:subagent')),
      false,
      'Worker systemPrompt must filter out tool:subagent sections',
    )
    assert.equal(
      workerAssembly.contexts.some((c) => c.name === 'subagent:identity' || String(c.name ?? '').startsWith('tool:subagent')),
      false,
      'Worker systemPrompt must filter out subagent:identity and tool:subagent* contexts',
    )

    // Ephemeral subagent enforces strict 3-tier cap
    for (const denied of [...DSH_SUBAGENT_TOOLS, 'spawn_subagent', 'task_dispatch', 'task_report', 'remember_fact', 'forget_fact']) {
      assert.ok(!ephemeralSubagentTools.includes(denied), `Ephemeral subagent must NOT expose ${denied}`)
    }
    assert.ok(ephemeralSubagentTools.includes('skill'), 'Ephemeral subagent should keep skill tool')
    assert.ok(ephemeralSubagentTools.includes('recall_messages'), 'Ephemeral subagent should keep recall_messages tool')

    // 4. DSH official subagent created from root ctx.subagents still gets 3-tier cap via agent/created hook
    rootHandle = await ctx.agents.create({
      sessionId: 'walnut-test-root-subagent-check',
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const ac = new AbortController()
    await ctx.subagents.startActivation({
      provider: 'spawn',
      parent: rootHandle.agent,
      label: 'direct-dsh-sub',
      name: 'direct-dsh-sub',
      prompt: [{ type: 'text', text: 'Check DSH subagent cap' }],
      signal: ac.signal,
      delivery: 'parent',
    })
    await ctx.subagents.waitForTreeWork(rootHandle.agent)
    await rootHandle.agent.whenIdle()
    await ctx.subagents.drainDescendants([rootHandle.agent])
    for (const denied of [...DSH_SUBAGENT_TOOLS, 'task_dispatch', 'task_report', 'remember_fact', 'forget_fact']) {
      assert.ok(!dshSubagentTools.includes(denied), `Spawned DSH subagent must NOT expose ${denied}`)
    }
    assert.ok(dshSubagentTools.includes('skill'), 'Spawned DSH subagent should keep skill tool')
    assert.ok(dshSubagentTools.includes('recall_messages'), 'Spawned DSH subagent should keep recall_messages tool')
  } finally {
    if (rootHandle) {
      try { await rootHandle.dispose() } catch {}
    }
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('DSH Selective User Approval + HTTP/SSE Bridge: suspend -> SSE approval.requested -> HTTP respond -> allow/reject/fail-closed dispose', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-approval-e2e-'))
  const pidFile = join(dir, 'mcp-approval.pid')
  let srv
  try {
    const skillRoot = createDemoSkillDir(dir)
    const mockMcpScript = createMockMcpServerScript(dir, pidFile)

    const approvalOutcomes = []
    let disposedPendingPromise = null

    srv = await startWalnutServer({
      port: 0,
      allowUnauthenticated: true,
      seedIfEmpty: false,
      autoOrganizeSummaries: false,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      skillDirs: [skillRoot],
      mcpServers: {
        demo: { command: process.execPath, args: [mockMcpScript], failOnStartupError: true },
      },
      agentOptions: { provider: 'mock', model: 'mock-v1' },
      workerAgentOptions: { provider: 'mock', model: 'mock-v1' },
      decorateWorker: (agentCtx) => {
        agentCtx.tools.register(defineTool({
          name: 'sensitive_op',
          description: 'Triggers DSH user approval before executing',
          parameters: {
            action: { type: 'string', required: true },
          },
          output: {
            schema: {
              type: 'object',
              additionalProperties: false,
              properties: { outcome: { type: 'string', required: true } },
            },
            render: (_a, v) => [{ type: 'text', text: `outcome:${v.outcome}` }],
          },
          execute: async (args, exec) => {
            const outcome = await srv.ctx.approval.request({
              agent: exec.agent,
              toolName: 'sensitive_op',
              callId: exec.callId,
              reason: `需要确认执行敏感动作：${args.action}`,
              signal: exec.signal,
            })
            approvalOutcomes.push({ action: args.action, outcome })
            return { outcome }
          },
        }))
      },
    })

    // 1. /api/settings/engine-info reports skillsCount & mcpServers
    const healthRes = await fetch(`${srv.url}/api/settings/engine-info`)
    const health = await healthRes.json()
    assert.equal(health.skillsCount, 1)
    assert.equal(health.mcpServers.length, 1)
    assert.equal(health.mcpServers[0].name, 'demo')
    assert.equal(health.mcpServers[0].connected, true)

    // 2. Register mock LLM driving two sequential approval requests (approve first, reject second)
    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-task-')) {
        const toolMsgs = options.messages.filter((m) => m.role === 'tool')
        if (toolMsgs.length === 0) {
          return toolCallsChunks([
            { id: 'call_sens_1', name: 'sensitive_op', args: { action: 'cleanup_cache' } },
          ])
        }
        if (toolMsgs.length === 1) {
          return toolCallsChunks([
            { id: 'call_sens_2', name: 'sensitive_op', args: { action: 'delete_archive' } },
          ])
        }
        if (toolMsgs.length === 2) {
          const r1 = toolMsgs[0].content.map((b) => b.text).join('')
          const r2 = toolMsgs[1].content.map((b) => b.text).join('')
          return toolCallsChunks([
            {
              id: 'call_rep_apr',
              name: 'task_report',
              args: { state: 'ready', message: `Approvals: ${r1}, ${r2}` },
            },
          ])
        }
        return textChunks('done')
      }
      return textChunks('ok')
    })
    srv.ctx.llm.registerAdapter(['mock'], mock)

    // 3. Connect SSE listener
    const sseAbort = new AbortController()
    const sseRes = await fetch(`${srv.url}/api/events`, { signal: sseAbort.signal })
    assert.equal(sseRes.status, 200)
    const sseReader = sseRes.body.getReader()
    const decoder = new TextDecoder()
    let sseBuffer = ''
    const sseEvents = []

    const waitForSseEvent = async (eventName, predicate = () => true) => {
      const deadline = Date.now() + 5000
      while (Date.now() < deadline) {
        const idx = sseEvents.findIndex((e) => e.event === eventName && predicate(e.data))
        if (idx >= 0) return sseEvents.splice(idx, 1)[0]
        const { value, done } = await sseReader.read()
        if (done) break
        sseBuffer += decoder.decode(value, { stream: true })
        const frames = sseBuffer.split('\n\n')
        sseBuffer = frames.pop() ?? ''
        for (const frame of frames) {
          let evName = ''
          let dataStr = ''
          for (const line of frame.split('\n')) {
            if (line.startsWith('event: ')) evName = line.slice(7).trim()
            else if (line.startsWith('data: ')) dataStr += line.slice(6)
          }
          if (evName && dataStr) {
            sseEvents.push({ event: evName, data: JSON.parse(dataStr) })
          }
        }
      }
      throw new Error(`Timed out waiting for SSE event ${eventName}`)
    }

    await waitForSseEvent('connected')

    // 4. Dispatch Worker that suspends on approval #1
    const { task } = srv.ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '测试敏感审批',
      originMessage: '执行两次敏感操作并走用户审批',
    })

    const req1Event = await waitForSseEvent('approval.requested')
    const apr1 = req1Event.data.approval
    assert.equal(apr1.toolName, 'sensitive_op')
    assert.equal(apr1.taskId, task.id)
    assert.equal(apr1.channelId, EVERYTHING_CHANNEL_ID)
    assert.equal(apr1.status, 'pending')

    // Verify GET /api/approvals includes the pending approval
    const listRes = await (await fetch(`${srv.url}/api/approvals`)).json()
    assert.equal(listRes.approvals.length, 1)
    assert.equal(listRes.approvals[0].id, apr1.id)

    // Approve #1 via HTTP POST
    const resp1 = await fetch(`${srv.url}/api/approvals/${encodeURIComponent(apr1.id)}/respond`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ approved: true, note: '允许清理缓存' }),
    })
    assert.equal(resp1.status, 200)
    const resp1Body = await resp1.json()
    assert.equal(resp1Body.ok, true)
    assert.equal(resp1Body.approval.outcome, 'allowed-once')

    const res1Event = await waitForSseEvent('approval.resolved', (d) => d.approval?.id === apr1.id)
    assert.equal(res1Event.data.approval.status, 'approved')

    // Wait for approval #2 and reject it via HTTP POST
    const req2Event = await waitForSseEvent('approval.requested', (d) => d.approval?.id !== apr1.id)
    const apr2 = req2Event.data.approval
    const resp2 = await fetch(`${srv.url}/api/approvals/${encodeURIComponent(apr2.id)}/respond`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ approved: false, note: '不要删归档' }),
    })
    assert.equal(resp2.status, 200)
    const resp2Body = await resp2.json()
    assert.equal(resp2Body.approval.outcome, 'rejected')

    const settled = await srv.ctx.walnut.workers.whenTaskSettled(task.id)
    assert.equal(settled.status, 'ready')
    assert.deepEqual(approvalOutcomes, [
      { action: 'cleanup_cache', outcome: 'allowed-once' },
      { action: 'delete_archive', outcome: 'rejected' },
    ])
    assert.match(settled.latestReport, /outcome:allowed-once/)
    assert.match(settled.latestReport, /outcome:rejected/)

    // 5. Verify fail-closed `'unavailable'` when disposed with a pending approval
    disposedPendingPromise = srv.ctx.walnut.approvals.handleRequest({
      agent: { id: 'walnut-ch-everything' },
      toolName: 'pending_on_shutdown',
      reason: 'Shutdown test',
    })
    assert.equal(srv.ctx.walnut.approvals.listPending().length, 1)

    sseAbort.abort()
    await srv.close()
    srv = null

    const shutdownOutcome = await disposedPendingPromise
    assert.equal(shutdownOutcome, 'unavailable', 'Pending approval must fail closed on dispose()')
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Builtin phone-app-routing skill: default discovery, Frontdesk isolation, Worker & phone_task subagent consumption, and user override priority', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-builtin-skill-e2e-'))
  let ctx
  let overrideCtx
  try {
    const fakePhoneBridge = {
      baseUrl: 'http://127.0.0.1:18999',
      token: 'test-token',
      isConfigured: () => true,
      callTool: async ({ tool }) => ({ ok: true, text: `mock:${tool}` }),
    }

    // 1. Default startup (no skillDirs passed) automatically discovers bundled phone-app-routing
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      phoneBridge: fakePhoneBridge,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })

    const discovered = await ctx.skills.list()
    const routingSummary = discovered.find((s) => s.name === 'phone-app-routing')
    assert.ok(routingSummary, 'Default startup must discover builtin phone-app-routing skill')
    assert.equal(routingSummary.source, 'bundled')

    const routingFull = await ctx.skills.get('phone-app-routing')
    assert.ok(routingFull?.content.includes('phone_handoff'))
    assert.ok(routingFull?.content.includes('支付宝'))

    // 2. Frontdesk gets `skill` but only frontdesk-* skills; phone-app-routing stays worker-only
    const fdAgent = await ctx.walnut.channels.ensureAgent(EVERYTHING_CHANNEL_ID)
    const fdAssembly = await ctx.systemPrompt.assemble({ scope: fdAgent, agent: fdAgent })
    assert.ok(fdAssembly.tools.some((t) => t.name === 'skill'), 'Frontdesk exposes the audience-filtered skill tool')
    const fdVisible = (await ctx.skills.list({ scope: fdAgent })).map((s) => s.name)
    assert.ok(fdVisible.includes('frontdesk-plain-explainer'), 'Frontdesk sees builtin frontdesk-plain-explainer')
    assert.ok(!fdVisible.includes('phone-app-routing'), 'Frontdesk must NOT see worker skill phone-app-routing')
    assert.equal(await ctx.skills.get('phone-app-routing', { scope: fdAgent }), undefined)

    // 3. Both Worker AND phone_task subagent discover & load phone-app-routing via `skill`
    let workerSawCatalog = false
    let workerSkillBody = ''
    let phoneSubagentSawCatalog = false
    let phoneSubagentSkillBody = ''
    let phoneSubagentTools = []

    const mock = new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      const allUserText = options.messages
        .filter((m) => m.role === 'user')
        .map((m) => m.content.map((b) => b.text).join(''))
        .join('\n')
      const toolMsgs = options.messages.filter((m) => m.role === 'tool')

      if (sid.startsWith('walnut-task-')) {
        if (allUserText.includes('<available_skills>') && allUserText.includes('phone-app-routing')) {
          workerSawCatalog = true
        }
        if (toolMsgs.length === 0) {
          return toolCallsChunks([
            { id: 'call_w_skill', name: 'skill', args: { name: 'phone-app-routing' } },
          ])
        }
        if (toolMsgs.length === 1) {
          workerSkillBody = toolMsgs[0].content.map((b) => b.text).join('')
          return toolCallsChunks([
            {
              id: 'call_w_phone_task',
              name: 'phone_task',
              args: { goal: '检查路由规则后汇报', hint: '先加载 phone-app-routing skill' },
            },
          ])
        }
        if (toolMsgs.length === 2) {
          const subOut = toolMsgs[1].content.map((b) => b.text).join('')
          return toolCallsChunks([
            {
              id: 'call_w_report',
              name: 'task_report',
              args: { state: 'ready', message: `Worker+Subagent loaded skill: ${subOut}` },
            },
          ])
        }
        return textChunks('done')
      }

      if (sid.startsWith('walnut-sub-')) {
        phoneSubagentTools = (options.tools ?? []).map((t) => t.name)
        if (allUserText.includes('<available_skills>') && allUserText.includes('phone-app-routing')) {
          phoneSubagentSawCatalog = true
        }
        if (toolMsgs.length === 0) {
          return toolCallsChunks([
            { id: 'call_sub_skill', name: 'skill', args: { name: 'phone-app-routing' } },
          ])
        }
        phoneSubagentSkillBody = toolMsgs[0].content.map((b) => b.text).join('')
        return textChunks(
          phoneSubagentSkillBody.includes('phone_handoff') && phoneSubagentSkillBody.includes('支付宝')
            ? 'SUBAGENT_ROUTING_OK'
            : 'SUBAGENT_ROUTING_MISSING',
        )
      }

      return textChunks('ok')
    })
    ctx.llm.registerAdapter(['mock'], mock)

    const { task } = ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '测试内置手机路由 Skill',
      originMessage: '帮我按手机路由规范执行一次跨应用任务',
    })
    const settled = await ctx.walnut.workers.whenTaskSettled(task.id)

    assert.equal(settled.status, 'ready')
    assert.equal(workerSawCatalog, true, 'Worker must see phone-app-routing in <available_skills>')
    assert.match(workerSkillBody, /phone_handoff/)
    assert.match(workerSkillBody, /phone_calendar_list/)
    assert.equal(phoneSubagentSawCatalog, true, 'phone_task subagent must see phone-app-routing in <available_skills>')
    assert.ok(phoneSubagentTools.includes('skill'), 'phone_task subagent must have skill tool')
    assert.ok(!phoneSubagentTools.includes('phone_task'), 'phone_task subagent must NOT recurse into phone_task')
    assert.match(phoneSubagentSkillBody, /phone_handoff/)
    assert.match(settled.latestReport, /SUBAGENT_ROUTING_OK/)

    // 4. User `<dataDir>/skills/phone-app-routing/SKILL.md` overrides bundled skill with higher priority
    const userSkillDir = join(dir, 'skills', 'phone-app-routing')
    mkdirSync(userSkillDir, { recursive: true })
    writeFileSync(
      join(userSkillDir, 'SKILL.md'),
      [
        '---',
        'name: phone-app-routing',
        'description: User custom override for phone-app-routing',
        '---',
        '',
        'USER_OVERRIDE_SENTINEL_777',
        '',
      ].join('\n'),
      'utf8',
    )

    overrideCtx = await createWalnutRuntime({
      dbPath: join(dir, 'override.db'),
      sessionsDir: join(dir, 'override-sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const overridden = await overrideCtx.skills.get('phone-app-routing')
    assert.equal(overridden?.source, 'custom')
    assert.match(overridden?.content ?? '', /USER_OVERRIDE_SENTINEL_777/)
  } finally {
    if (overrideCtx) await overrideCtx.walnut.dispose()
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
