import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import * as walnutEngine from '../src/index.mjs'
import {
  createWalnutRuntime,
  createSandboxProvider,
  registerWorkerSandboxTools,
  EVERYTHING_CHANNEL_ID,
  FRONTDESK_ALLOWED_TOOLS,
  WORKER_SANDBOX_TOOLS,
  SANDBOX_PROVIDER_KINDS,
  AndroidMikaSandboxProvider,
} from '../src/index.mjs'
import { LocalTestSandboxProvider } from './helpers/local-test-sandbox-provider.mjs'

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
    { type: 'usage', usage: { inputTokens: 60, outputTokens: 20 } },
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
  chunks.push({ type: 'usage', usage: { inputTokens: 90, outputTokens: 30 } })
  chunks.push({ type: 'finish', reason: { kind: 'tool-calls' } })
  return chunks
}

function extractToolNames(options) {
  return (options.tools ?? []).map((t) => t.name).sort()
}

function getLatestToolResults(options) {
  const msgs = options.messages ?? []
  const out = []
  for (const m of msgs) {
    if (m.role === 'tool' || m.role === 'user') {
      const blocks = Array.isArray(m.content) ? m.content : []
      for (const b of blocks) {
        if (b?.type === 'tool-result' || m.role === 'tool') {
          out.push(b)
        }
      }
    }
  }
  return out
}

async function createMockSandboxBridge({ token = 'sandbox-bridge-secret', workspacesDir }) {
  const requests = []
  const readBody = async (req) => {
    const chunks = []
    for await (const c of req) chunks.push(c)
    const raw = Buffer.concat(chunks).toString('utf8').trim()
    return raw ? JSON.parse(raw) : {}
  }
  const sendJson = (res, status, obj) => {
    res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' })
    res.end(JSON.stringify(obj))
  }

  const server = http.createServer(async (req, res) => {
    const auth = req.headers.authorization || ''
    if (auth !== `Bearer ${token}`) {
      return sendJson(res, 401, { ok: false, error: 'Unauthorized' })
    }
    const url = new URL(req.url ?? '/', 'http://127.0.0.1')

    if (req.method === 'GET' && url.pathname === '/sandbox/status') {
      requests.push({ method: 'GET', path: '/sandbox/status', auth })
      return sendJson(res, 200, {
        ok: true,
        kind: 'android-mika-linux',
        state: 'ready',
        ready: true,
        alpineVersion: '3.22.7',
        runtimeVersion: '3.22.7-7b1a5d5e3361',
        defaultNetwork: false,
        tools: { python3: true, node: true, sh: true },
      })
    }

    if (req.method === 'GET' && url.pathname === '/sandbox/workspace') {
      const key = url.searchParams.get('key') || 'default'
      const hostPath = join(workspacesDir, key, 'work')
      mkdirSync(hostPath, { recursive: true })
      requests.push({ method: 'GET', path: '/sandbox/workspace', key, auth })
      return sendJson(res, 200, {
        ok: true,
        workspaceKey: key,
        sanitizedKey: key,
        hostPath,
        sandboxPath: '/work',
        bytes: 0,
      })
    }

    if (req.method === 'POST' && url.pathname === '/sandbox/exec') {
      const body = await readBody(req)
      requests.push({ method: 'POST', path: '/sandbox/exec', body, auth })
      return sendJson(res, 200, {
        ok: true,
        exitCode: 0,
        stdout: `alpine:${body.workspaceKey}:${body.allowNetwork ? 'net-on' : 'net-off'}:${body.command}\n`,
        stderr: '',
        timedOut: false,
        durationMs: 42,
        network: Boolean(body.allowNetwork),
        workspaceKey: body.workspaceKey,
      })
    }

    if (req.method === 'POST' && url.pathname === '/sandbox/export') {
      const body = await readBody(req)
      requests.push({ method: 'POST', path: '/sandbox/export', body, auth })
      const finalName = body.name || body.relativePath.split('/').pop()
      return sendJson(res, 200, {
        ok: true,
        name: finalName,
        size: 123,
        savedAs: `Download/Walnut/${finalName}`,
        uri: `content://media/external/downloads/999`,
        sha256: 'deadbeef'.repeat(8),
        workspaceKey: body.workspaceKey,
      })
    }

    return sendJson(res, 404, { ok: false, error: 'Not found' })
  })

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const addr = server.address()
  return {
    url: `http://127.0.0.1:${addr.port}`,
    token,
    requests,
    close: () => new Promise((resolve) => server.close(() => resolve())),
  }
}

test('1. Frontdesk remains isolated from sandbox, fs, and phone-control tools', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-sb-frontdesk-'))
  let frontdeskTools = null
  const adapter = new MockAdapter((options) => {
    frontdeskTools = extractToolNames(options)
    return textChunks('收到，我来帮你处理。')
  })

  const ctx = await createWalnutRuntime({
    dbPath: ':memory:',
    dataDir: dir,
    sessionsDir: join(dir, 'sessions'),
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    phoneBridgeUrl: '',
    phoneBridgeToken: '',
    agentOptions: { provider: 'mock', model: 'mock-chat' },
  })
  ctx.llm.registerAdapter(['mock'], adapter)

  try {
    await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '你好')
    assert.ok(Array.isArray(frontdeskTools))
    assert.deepEqual(frontdeskTools, [...FRONTDESK_ALLOWED_TOOLS].sort())
    assert.equal(
      frontdeskTools.some((n) => n.startsWith('sandbox_') || n.startsWith('fs_') || n === 'phone_tap' || n === 'phone_run' || n === 'phone_android_shell'),
      false,
      `Frontdesk must not expose sandbox/fs/phone-control tools, got: ${frontdeskTools.join(', ')}`,
    )
  } finally {
    await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('2. Worker gets isolated /work sandbox tools via injected test sandboxProvider and blocks path traversal + symlink escapes', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-sb-local-'))
  const outsideSecret = join(dir, 'outside-secret.txt')
  writeFileSync(outsideSecret, 'DO_NOT_LEAK', 'utf8')
  const testProvider = new LocalTestSandboxProvider({
    workspacesDir: join(dir, 'sandbox', 'workspaces'),
    exportsDir: join(dir, 'sandbox', 'exports'),
  })

  let workerTools = null
  let step = 0
  const toolOutputs = {}

  const adapter = new MockAdapter((options) => {
    step++
    if (step === 1) {
      workerTools = extractToolNames(options)
      return toolCallsChunks([
        { id: 'c1', name: 'sandbox_status', args: {} },
        { id: 'c2', name: 'sandbox_write_file', args: { path: 'notes/hello.txt', content: 'line1\nline2\n' } },
        { id: 'c3', name: 'sandbox_read_file', args: { path: '../outside-secret.txt' } },
        { id: 'c4', name: 'sandbox_write_file', args: { path: '/etc/evil.txt', content: 'nope' } },
        { id: 'c5', name: 'sandbox_export_file', args: { path: '../../etc/passwd' } },
      ])
    }
    if (step === 2) {
      // Inspect outputs from step 1
      for (const m of options.messages ?? []) {
        if (m.role === 'tool') {
          toolOutputs[m.toolCallId] = m.content?.[0]?.text ?? ''
        }
      }
      return toolCallsChunks([
        { id: 'c6', name: 'sandbox_exec', args: { command: 'cat notes/hello.txt && echo err-line >&2' } },
        { id: 'c7', name: 'sandbox_read_file', args: { path: '/work/notes/hello.txt' } },
        { id: 'c8', name: 'sandbox_list_files', args: { recursive: true } },
        { id: 'c9', name: 'sandbox_export_file', args: { path: 'notes/hello.txt', name: 'deliverable.txt' } },
      ])
    }
    if (step === 3) {
      for (const m of options.messages ?? []) {
        if (m.role === 'tool') {
          toolOutputs[m.toolCallId] = m.content?.[0]?.text ?? ''
        }
      }
      return toolCallsChunks([
        {
          id: 'c10',
          name: 'task_report',
          args: { state: 'ready', message: '本地沙箱验证完成', summary: 'ok' },
        },
      ])
    }
    return textChunks('done')
  })

  const ctx = await createWalnutRuntime({
    dbPath: ':memory:',
    dataDir: dir,
    sessionsDir: join(dir, 'sessions'),
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    phoneBridgeUrl: '',
    phoneBridgeToken: '',
    sandboxProvider: testProvider,
    agentOptions: { provider: 'mock', model: 'mock-chat' },
  })
  ctx.llm.registerAdapter(['mock'], adapter)

  try {
    assert.equal(ctx.walnut.sandbox.provider, testProvider)
    assert.equal(ctx.walnut.sandbox.provider.kind, 'test-local')
    const { task, done } = ctx.walnut.workers.dispatchTask({
      id: 'task_local_1',
      title: '本地沙箱测试',
      originMessage: '在 /work 中写文件并执行命令',
    })
    const settled = await done
    assert.equal(settled.status, 'ready')

    for (const toolName of WORKER_SANDBOX_TOOLS) {
      assert.ok(workerTools.includes(toolName), `Worker missing sandbox tool ${toolName}`)
    }

    assert.match(toolOutputs.c1, /"kind":"test-local"/)
    assert.match(toolOutputs.c1, /"workspaceKey":"task_local_1"/)
    assert.match(toolOutputs.c2, /\/work\/notes\/hello\.txt/)
    assert.match(toolOutputs.c3, /path_outside_workspace/)
    assert.match(toolOutputs.c4, /path_outside_workspace/)
    assert.match(toolOutputs.c5, /path_outside_workspace/)
    assert.match(toolOutputs.c6, /exitCode=0/)
    assert.match(toolOutputs.c6, /line1/)
    assert.match(toolOutputs.c6, /err-line/)
    assert.match(toolOutputs.c7, /line1\nline2/)
    assert.match(toolOutputs.c8, /\/work\/notes\/hello\.txt/)
    assert.match(toolOutputs.c9, /Download\/Walnut\/deliverable\.txt/)

    // Verify exported file actually exists on disk in exports dir
    const exportedFile = join(dir, 'sandbox', 'exports', 'deliverable.txt')
    assert.equal(existsSync(exportedFile), true)
    assert.equal(readFileSync(exportedFile, 'utf8'), 'line1\nline2\n')

    // Symlink inside /work pointing outside must also be blocked on read & export!
    const ws = await ctx.walnut.sandbox.provider.ensureWorkspace(task.id)
    symlinkSync(outsideSecret, join(ws.hostPath, 'sneaky.txt'))
    await assert.rejects(
      () => ctx.walnut.sandbox.provider.readFile(task.id, 'sneaky.txt'),
      /Symlinks are not allowed|escapes \/work/,
    )
    await assert.rejects(
      () => ctx.walnut.sandbox.provider.exportFile(task.id, 'sneaky.txt'),
      /Symlinks are not allowed|escapes \/work/,
    )
  } finally {
    await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('3. Android bridge mode routes sandbox_exec / sandbox_export_file / sandbox_status with Bearer auth & offline default', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-sb-android-'))
  const workspacesDir = join(dir, 'android-workspaces')
  const bridge = await createMockSandboxBridge({ token: 'secret-32-byte-token', workspacesDir })

  let step = 0
  const toolOutputs = {}
  const adapter = new MockAdapter((options) => {
    step++
    if (step === 1) {
      return toolCallsChunks([
        { id: 'a1', name: 'sandbox_status', args: {} },
        { id: 'a2', name: 'sandbox_exec', args: { command: 'python3 -c "print(1+1)"', timeout_ms: 15000 } },
        { id: 'a3', name: 'sandbox_exec', args: { command: 'curl -I https://example.com', allow_network: true } },
        { id: 'a4', name: 'sandbox_export_file', args: { path: '/work/report.xlsx', name: 'Q1_report.xlsx' } },
        { id: 'a5', name: 'sandbox_export_file', args: { path: '../escape.xlsx' } },
      ])
    }
    for (const m of options.messages ?? []) {
      if (m.role === 'tool') toolOutputs[m.toolCallId] = m.content?.[0]?.text ?? ''
    }
    if (step === 2) {
      return toolCallsChunks([
        {
          id: 'a6',
          name: 'task_report',
          args: {
            state: 'ready',
            message: 'Android 桥接验证完成',
            artifacts: ['Download/Walnut/Q1_report.xlsx'],
          },
        },
      ])
    }
    return textChunks('done')
  })

  const ctx = await createWalnutRuntime({
    dbPath: ':memory:',
    dataDir: dir,
    sessionsDir: join(dir, 'sessions'),
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    phoneBridgeUrl: bridge.url,
    phoneBridgeToken: bridge.token,
    sandboxWorkspacesDir: workspacesDir,
    agentOptions: { provider: 'mock', model: 'mock-chat' },
  })
  ctx.llm.registerAdapter(['mock'], adapter)

  try {
    assert.ok(ctx.walnut.sandbox.provider instanceof AndroidMikaSandboxProvider)
    assert.equal(ctx.walnut.sandbox.provider.kind, 'android-mika-linux')

    const { done } = ctx.walnut.workers.dispatchTask({
      id: 'task_android_99',
      title: 'Android 沙箱路由测试',
      originMessage: '跑 python 并导出文件',
    })
    const settled = await done
    assert.equal(settled.status, 'ready')

    const statusReq = bridge.requests.find((r) => r.path === '/sandbox/status')
    assert.ok(statusReq)
    assert.equal(statusReq.auth, 'Bearer secret-32-byte-token')

    const execReqs = bridge.requests.filter((r) => r.path === '/sandbox/exec')
    assert.equal(execReqs.length, 2)
    assert.equal(execReqs[0].body.workspaceKey, 'task_android_99')
    assert.equal(execReqs[0].body.allowNetwork, false)
    assert.equal(execReqs[0].body.timeoutMs, 15000)
    assert.equal(execReqs[1].body.allowNetwork, true)

    const exportReqs = bridge.requests.filter((r) => r.path === '/sandbox/export')
    // Only the valid /work/report.xlsx hit the bridge; ../escape.xlsx was rejected client-side!
    assert.equal(exportReqs.length, 1)
    assert.equal(exportReqs[0].body.workspaceKey, 'task_android_99')
    assert.equal(exportReqs[0].body.relativePath, 'report.xlsx')
    assert.equal(exportReqs[0].body.name, 'Q1_report.xlsx')

    assert.match(toolOutputs.a1, /"kind":"android-mika-linux"/)
    assert.match(toolOutputs.a1, /"alpineVersion":"3\.22\.7"/)
    assert.match(toolOutputs.a2, /alpine:task_android_99:net-off:/)
    assert.match(toolOutputs.a3, /alpine:task_android_99:net-on:/)
    assert.match(toolOutputs.a4, /Download\/Walnut\/Q1_report\.xlsx/)
    assert.match(toolOutputs.a4, /uri=content:\/\/media\/external\/downloads\//)
    assert.match(toolOutputs.a5, /path_outside_workspace/)
    assert.ok(settled.artifacts.some((a) => /^content:\/\/media\/external\/downloads\//.test(a)))
  } finally {
    await ctx.walnut.dispose()
    await bridge.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('4. Subagent inherits parent Worker workspaceKey and shares /work files seamlessly', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-sb-subagent-'))
  const testProvider = new LocalTestSandboxProvider({
    workspacesDir: join(dir, 'sandbox', 'workspaces'),
    exportsDir: join(dir, 'sandbox', 'exports'),
  })
  let workerTurns = 0
  let subagentTurns = 0
  let workerReadSubFile = ''
  let subagentReadParentFile = ''

  const adapter = new MockAdapter((options) => {
    const sysText = (options.messages ?? [])
      .filter((m) => m.role === 'system')
      .map((m) => (typeof m.content === 'string' ? m.content : m.content?.map((c) => c.text).join('') ?? ''))
      .join('\n')
    const isSubagent = sysText.includes('当前一次性子任务')

    if (isSubagent) {
      subagentTurns++
      if (subagentTurns === 1) {
        return toolCallsChunks([
          { id: 's1', name: 'sandbox_read_file', args: { path: 'from-parent.txt' } },
          { id: 's2', name: 'sandbox_write_file', args: { path: 'from-subagent.txt', content: 'subagent-ack' } },
        ])
      }
      for (const m of options.messages ?? []) {
        if (m.role === 'tool' && m.toolCallId === 's1') {
          subagentReadParentFile = m.content?.[0]?.text ?? ''
        }
      }
      return textChunks('已读取父文件并写回 from-subagent.txt')
    }

    workerTurns++
    if (workerTurns === 1) {
      return toolCallsChunks([
        { id: 'w1', name: 'sandbox_write_file', args: { path: 'from-parent.txt', content: 'hello-from-worker' } },
      ])
    }
    if (workerTurns === 2) {
      return toolCallsChunks([
        {
          id: 'w2',
          name: 'spawn_subagent',
          args: { role: '文件协作者', goal: '读取 /work/from-parent.txt 并写入 /work/from-subagent.txt' },
        },
      ])
    }
    if (workerTurns === 3) {
      return toolCallsChunks([
        { id: 'w3', name: 'sandbox_read_file', args: { path: 'from-subagent.txt' } },
      ])
    }
    for (const m of options.messages ?? []) {
      if (m.role === 'tool' && m.toolCallId === 'w3') {
        workerReadSubFile = m.content?.[0]?.text ?? ''
      }
    }
    if (workerTurns === 4) {
      return toolCallsChunks([
        { id: 'w4', name: 'task_report', args: { state: 'ready', message: '父子共享 /work 协作成功' } },
      ])
    }
    return textChunks('done')
  })

  const ctx = await createWalnutRuntime({
    dbPath: ':memory:',
    dataDir: dir,
    sessionsDir: join(dir, 'sessions'),
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    phoneBridgeUrl: '',
    phoneBridgeToken: '',
    sandboxProvider: testProvider,
    agentOptions: { provider: 'mock', model: 'mock-chat' },
  })
  ctx.llm.registerAdapter(['mock'], adapter)

  try {
    const { done } = ctx.walnut.workers.dispatchTask({
      id: 'task_shared_ws',
      title: '父子共享工作区测试',
      originMessage: '父子协作读写 /work',
    })
    const settled = await done
    assert.equal(settled.status, 'ready')
    assert.match(subagentReadParentFile, /hello-from-worker/)
    assert.match(workerReadSubFile, /subagent-ack/)
  } finally {
    await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('5. Custom sandboxProvider plugs into createWalnutRuntime with zero Worker refactor', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-sb-custom-seam-'))
  const customCalls = []
  const fakeCustomProvider = {
    kind: 'custom-sandbox',
    async status() {
      return { ok: true, kind: 'custom-sandbox', state: 'ready', ready: true, runtimeVersion: 'custom-1.0' }
    },
    async ensureWorkspace(workspaceKey) {
      return { workspaceKey, hostPath: `/custom/${workspaceKey}/work`, sandboxPath: '/work' }
    },
    async exec(workspaceKey, opts) {
      customCalls.push({ workspaceKey, ...opts })
      return {
        ok: true,
        exitCode: 0,
        stdout: `custom:${workspaceKey}:${opts.command}\n`,
        stderr: '',
        timedOut: false,
        durationMs: 12,
        network: Boolean(opts.allowNetwork),
        workspaceKey,
      }
    },
    async exportFile(workspaceKey, relativePath) {
      return {
        ok: true,
        name: relativePath,
        size: 10,
        savedAs: `Download/Walnut/${relativePath}`,
        uri: 'content://custom/out',
        sha256: '0'.repeat(64),
        workspaceKey,
      }
    },
    async readFile() { return { ok: true, path: '/work/a', content: '', totalLines: 0, startLine: 1, returnedLines: 0, truncated: false, bytes: 0 } },
    async writeFile() { return { ok: true, path: '/work/a', bytes: 0, appended: false } },
    async listFiles() { return { ok: true, path: '/work', entries: [], truncated: false } },
  }

  let step = 0
  let statusText = ''
  const adapter = new MockAdapter((options) => {
    step++
    if (step === 1) {
      return toolCallsChunks([
        { id: 'r1', name: 'sandbox_status', args: {} },
        { id: 'r2', name: 'sandbox_exec', args: { command: 'uname -a' } },
      ])
    }
    for (const m of options.messages ?? []) {
      if (m.role === 'tool' && m.toolCallId === 'r1') statusText = m.content?.[0]?.text ?? ''
    }
    if (step === 2) {
      return toolCallsChunks([
        { id: 'r3', name: 'task_report', args: { state: 'ready', message: '自定义 provider seam 测试完成' } },
      ])
    }
    return textChunks('done')
  })

  const ctx = await createWalnutRuntime({
    dbPath: ':memory:',
    dataDir: dir,
    sessionsDir: join(dir, 'sessions'),
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    sandboxProvider: fakeCustomProvider,
    agentOptions: { provider: 'mock', model: 'mock-chat' },
  })
  ctx.llm.registerAdapter(['mock'], adapter)

  try {
    assert.equal(ctx.walnut.sandbox.provider.kind, 'custom-sandbox')
    const { done } = ctx.walnut.workers.dispatchTask({
      id: 'task_custom_1',
      title: '自定义宿主测试',
      originMessage: 'uname',
    })
    const settled = await done
    assert.equal(settled.status, 'ready')
    assert.equal(customCalls.length, 1)
    assert.equal(customCalls[0].workspaceKey, 'task_custom_1')
    assert.equal(customCalls[0].allowNetwork, false)
    assert.match(statusText, /"kind":"custom-sandbox"/)
  } finally {
    await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('6. Fail-closed: missing WALNUT_PHONE_BRIDGE_URL returns null provider and hides sandbox_* tools from Worker and Subagent', async () => {
  assert.equal('LocalFallbackSandboxProvider' in walnutEngine, false)
  assert.deepEqual(SANDBOX_PROVIDER_KINDS, ['android-mika-linux'])

  const prevUrl = process.env.WALNUT_PHONE_BRIDGE_URL
  delete process.env.WALNUT_PHONE_BRIDGE_URL
  try {
    assert.equal(createSandboxProvider(), null)
    assert.equal(createSandboxProvider({ url: '' }), null)
    assert.equal(createSandboxProvider({ url: '   ' }), null)

    process.env.WALNUT_PHONE_BRIDGE_URL = 'http://127.0.0.1:9999'
    assert.equal(createSandboxProvider({ url: '' }), null)
  } finally {
    if (prevUrl === undefined) delete process.env.WALNUT_PHONE_BRIDGE_URL
    else process.env.WALNUT_PHONE_BRIDGE_URL = prevUrl
  }

  const dir = mkdtempSync(join(tmpdir(), 'walnut-sb-fail-closed-'))
  let workerTools = null
  let workerSystem = ''
  let subagentTools = null
  let subagentSystem = ''
  let workerTurns = 0

  const extractSystemText = (options) => (options.messages ?? [])
    .filter((m) => m.role === 'system')
    .map((m) => (typeof m.content === 'string' ? m.content : m.content?.map((c) => c.text).join('') ?? ''))
    .join('\n')

  const adapter = new MockAdapter((options) => {
    const sysText = extractSystemText(options)
    const isSubagent = sysText.includes('当前一次性子任务')
    if (isSubagent) {
      subagentTools = extractToolNames(options)
      subagentSystem = sysText
      return textChunks('subagent done without sandbox')
    }

    workerTurns++
    if (workerTurns === 1) {
      workerTools = extractToolNames(options)
      workerSystem = sysText
      return toolCallsChunks([
        { id: 'w_sub', name: 'spawn_subagent', args: { role: '无沙箱检查员', goal: '检查是否拥有沙箱工具' } },
      ])
    }
    if (workerTurns === 2) {
      return toolCallsChunks([
        { id: 'w_rep', name: 'task_report', args: { state: 'ready', message: '无沙箱时 fail-closed 验证通过' } },
      ])
    }
    return textChunks('done')
  })

  const savedEnvUrl = process.env.WALNUT_PHONE_BRIDGE_URL
  delete process.env.WALNUT_PHONE_BRIDGE_URL

  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: ':memory:',
      dataDir: dir,
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      agentOptions: { provider: 'mock', model: 'mock-chat' },
    })
    ctx.llm.registerAdapter(['mock'], adapter)

    assert.equal(ctx.walnut.sandbox.provider, null)
    const { done } = ctx.walnut.workers.dispatchTask({
      id: 'task_no_sandbox',
      title: '无桥接 Fail-Closed 测试',
      originMessage: '验证缺少 WALNUT_PHONE_BRIDGE_URL 时不注册 sandbox 工具',
    })
    const settled = await done
    assert.equal(settled.status, 'ready')

    assert.ok(Array.isArray(workerTools))
    assert.ok(Array.isArray(subagentTools))
    for (const toolName of WORKER_SANDBOX_TOOLS) {
      assert.equal(workerTools.includes(toolName), false, `Worker must NOT get ${toolName} when bridge is missing`)
      assert.equal(subagentTools.includes(toolName), false, `Subagent must NOT get ${toolName} when bridge is missing`)
    }
    assert.equal(workerSystem.includes('隔离 Linux 沙箱工作区'), false)
    assert.equal(subagentSystem.includes('隔离 Linux 沙箱工作区'), false)
    assert.equal(existsSync(join(dir, 'sandbox')), false, 'Fail-closed runtime must not create local fallback sandbox dirs')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    if (savedEnvUrl === undefined) delete process.env.WALNUT_PHONE_BRIDGE_URL
    else process.env.WALNUT_PHONE_BRIDGE_URL = savedEnvUrl
    rmSync(dir, { recursive: true, force: true })
  }
})

test('7. Direct guards and attached-bridge sandbox_unavailable fail closed without running host /bin/sh', async () => {
  // 1) registerWorkerSandboxTools refuses null or unconfigured provider without throwing
  const registered = []
  const sections = []
  const fakeAgentCtx = {
    tools: {
      get: (name) => registered.find((t) => t.name === name),
      register: (def) => registered.push(def),
    },
    systemPrompt: {
      section: (sec) => sections.push(sec),
    },
  }
  assert.equal(registerWorkerSandboxTools(fakeAgentCtx, { provider: null }), false)
  assert.equal(
    registerWorkerSandboxTools(fakeAgentCtx, { provider: new AndroidMikaSandboxProvider({ url: '' }) }),
    false,
  )
  assert.equal(registered.length, 0)
  assert.equal(sections.length, 0)

  // 2) Direct unconfigured AndroidMikaSandboxProvider fails closed with sandbox_unavailable
  const unconfigured = new AndroidMikaSandboxProvider({ url: '' })
  await assert.rejects(() => unconfigured.status(), (err) => err?.code === 'sandbox_unavailable')
  await assert.rejects(() => unconfigured.exec('ws1', { command: 'echo SHOULD_NOT_RUN' }), (err) => err?.code === 'sandbox_unavailable')
  await assert.rejects(() => unconfigured.exportFile('ws1', 'a.txt'), (err) => err?.code === 'sandbox_unavailable')
  await assert.rejects(() => unconfigured.readFile('ws1', 'a.txt'), (err) => err?.code === 'sandbox_unavailable')
  await assert.rejects(() => unconfigured.writeFile('ws1', 'a.txt', 'hi'), (err) => err?.code === 'sandbox_unavailable')
  await assert.rejects(() => unconfigured.listFiles('ws1'), (err) => err?.code === 'sandbox_unavailable')

  // 3) Configured bridge returning sandbox_unavailable propagates sandbox_unavailable across all sandbox_* tools
  const token = 'unavailable-test-token'
  const server = http.createServer((req, res) => {
    res.writeHead(400, { 'Content-Type': 'application/json; charset=utf-8' })
    res.end(JSON.stringify({
      ok: false,
      error: 'sandbox_unavailable',
      message: 'Sandbox environment is not attached',
      recoverable: false,
    }))
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const bridgeUrl = `http://127.0.0.1:${server.address().port}`

  try {
    const provider = new AndroidMikaSandboxProvider({ url: bridgeUrl, token })
    assert.equal(registerWorkerSandboxTools(fakeAgentCtx, { workspaceKey: 'ws_unavail', provider }), true)
    assert.equal(registered.length, WORKER_SANDBOX_TOOLS.length)

    const byName = Object.fromEntries(registered.map((t) => [t.name, t]))

    const execRes = await byName.sandbox_exec.execute({ command: 'echo HOST_SH_MUST_NOT_RUN' })
    assert.equal(execRes.ok, false)
    assert.equal(execRes.error, 'sandbox_unavailable')
    assert.equal(execRes.stdout, '')

    const readRes = await byName.sandbox_read_file.execute({ path: 'a.txt' })
    assert.equal(readRes.ok, false)
    assert.equal(readRes.error, 'sandbox_unavailable')

    const writeRes = await byName.sandbox_write_file.execute({ path: 'a.txt', content: 'hi' })
    assert.equal(writeRes.ok, false)
    assert.equal(writeRes.error, 'sandbox_unavailable')

    const listRes = await byName.sandbox_list_files.execute({})
    assert.equal(listRes.ok, false)
    assert.equal(listRes.error, 'sandbox_unavailable')

    const exportRes = await byName.sandbox_export_file.execute({ path: 'a.txt' })
    assert.equal(exportRes.ok, false)
    assert.equal(exportRes.error, 'sandbox_unavailable')

    const statusRes = await byName.sandbox_status.execute({})
    assert.equal(statusRes.ok, false)
    assert.equal(statusRes.ready, false)
    assert.equal(statusRes.state, 'unavailable')
    assert.equal(statusRes.error, 'sandbox_unavailable')
  } finally {
    await new Promise((resolve) => server.close(() => resolve()))
  }

  // 4) Unreachable bridge (transport failure) also fails closed with sandbox_unavailable
  const unreachableProvider = new AndroidMikaSandboxProvider({
    url: bridgeUrl,
    token,
    fetchImpl: async () => {
      throw new TypeError('fetch failed')
    },
  })
  const unreachableTools = []
  const unreachableCtx = {
    tools: {
      get: (name) => unreachableTools.find((t) => t.name === name),
      register: (def) => unreachableTools.push(def),
    },
    systemPrompt: { section: () => {} },
  }
  assert.equal(registerWorkerSandboxTools(unreachableCtx, { workspaceKey: 'ws_down', provider: unreachableProvider }), true)
  const downExec = await unreachableTools.find((t) => t.name === 'sandbox_exec').execute({ command: 'echo NEVER_RUN' })
  assert.equal(downExec.ok, false)
  assert.equal(downExec.error, 'sandbox_unavailable')
  assert.equal(downExec.stdout, '')
})
