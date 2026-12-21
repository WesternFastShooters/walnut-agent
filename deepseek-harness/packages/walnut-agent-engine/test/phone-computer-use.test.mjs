import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { defineTool } from '@deepseek-ai/dsh-tools'
import {
  createWalnutRuntime,
  EVERYTHING_CHANNEL_ID,
  FRONTDESK_ALLOWED_TOOLS,
  FRONTDESK_PHONE_TOOLS,
  WORKER_PHONE_TOOLS,
} from '../src/index.mjs'
import { startWalnutServer } from '../src/server.mjs'

// 合法的最小 JPEG 字节序列（SOI + APP0 标记 + 负载 + EOI），便于验证二进制帧无损透传
function makeFakeJpeg(tagByte = 0x41) {
  return Buffer.from([
    0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0x00, 0x01,
    0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, tagByte, tagByte, 0xff, 0xd9,
  ])
}

// 带真实 SOF0 帧头尺寸的 JPEG 字节序列（用于验证纯 JS 维度解析与原字节端到端读回）
function makeRealJpegWithDimensions(width, height, tagByte = 0x55) {
  const buf = Buffer.from([
    0xff, 0xd8, // SOI
    0xff, 0xe0, 0x00, 0x10, // APP0 JFIF
    0x4a, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
    0xff, 0xc0, 0x00, 0x0b, // SOF0 length=11
    0x08, // 8-bit precision
    (height >> 8) & 0xff, height & 0xff,
    (width >> 8) & 0xff, width & 0xff,
    0x01, // 1 component
    0x01, 0x11, 0x00,
    0xff, 0xda, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3f, 0x00,
    tagByte,
    0xff, 0xd9, // EOI
  ])
  return buf
}

// 带真实 IHDR 尺寸的最小 PNG 字节序列
function makeRealPngWithDimensions(width, height, colorType = 6) {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
  const ihdrLen = Buffer.alloc(4)
  ihdrLen.writeUInt32BE(13, 0)
  const ihdrType = Buffer.from('IHDR', 'ascii')
  const ihdrData = Buffer.alloc(13)
  ihdrData.writeUInt32BE(width, 0)
  ihdrData.writeUInt32BE(height, 4)
  ihdrData[8] = 8 // bit depth
  ihdrData[9] = colorType
  const ihdrCrc = Buffer.alloc(4)
  const iend = Buffer.from([0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82])
  return Buffer.concat([sig, ihdrLen, ihdrType, ihdrData, ihdrCrc, iend])
}

// 真实 GIF89a 头部
function makeRealGifWithDimensions(width, height) {
  const buf = Buffer.alloc(14)
  buf.write('GIF89a', 0, 'ascii')
  buf.writeUInt16LE(width, 6)
  buf.writeUInt16LE(height, 8)
  buf[13] = 0x3b
  return buf
}

// 真实 WebP VP8X 头部
function makeRealWebpWithDimensions(width, height, alpha = true) {
  const buf = Buffer.alloc(30)
  buf.write('RIFF', 0, 'ascii')
  buf.writeUInt32LE(22, 4)
  buf.write('WEBP', 8, 'ascii')
  buf.write('VP8X', 12, 'ascii')
  buf.writeUInt32LE(10, 16)
  buf[20] = alpha ? 0x10 : 0x00
  const wMinus1 = width - 1
  const hMinus1 = height - 1
  buf[24] = wMinus1 & 0xff
  buf[25] = (wMinus1 >> 8) & 0xff
  buf[26] = (wMinus1 >> 16) & 0xff
  buf[27] = hMinus1 & 0xff
  buf[28] = (hMinus1 >> 8) & 0xff
  buf[29] = (hMinus1 >> 16) & 0xff
  return buf
}

class MockAdapter extends LlmAdapter {
  constructor(handler, { inputModalities } = {}) {
    super()
    this.handler = handler
    this.inputModalities = inputModalities
    this.requests = []
  }

  async resolveModel(provider, model) {
    return {
      provider,
      id: model,
      name: model,
      context: { contextWindow: 128_000 },
      defaultMaxTokens: 32_000,
      ...(this.inputModalities ? { inputModalities: this.inputModalities } : {}),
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
    { type: 'usage', usage: { inputTokens: 80, outputTokens: 25 } },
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
  chunks.push({ type: 'usage', usage: { inputTokens: 110, outputTokens: 35 } })
  chunks.push({ type: 'finish', reason: { kind: 'tool-calls' } })
  return chunks
}

/**
 * 真实本地 HTTP Mock Android Phone Bridge：
 * 校验 Bearer Token、记录工具调用与并发重叠、支持阻塞式敏感确认 (/confirm)、
 * 人工接管 (/resume)、急停 (/stop) 与帧序号递增 (/frame)。
 */
async function createMockAndroidBridge({ token = 'test-bridge-secret-token', onTool } = {}) {
  let frameSeq = 0
  let latestFrame = null
  const calls = []
  const stoppedTasks = []
  const pendingConfirms = new Map()
  const pendingHandoffs = new Map()
  const taskStates = new Map()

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

  const emitFrame = (taskId, tagByte = 0x41) => {
    frameSeq++
    latestFrame = makeFakeJpeg(tagByte)
    const prev = taskStates.get(taskId) ?? { taskId, status: 'running', screenMode: 'main', appName: '', packageName: '' }
    taskStates.set(taskId, { ...prev, frameSeq, updatedAt: Date.now() })
    return frameSeq
  }

  const server = http.createServer(async (req, res) => {
    const auth = req.headers.authorization || ''
    if (auth !== `Bearer ${token}`) {
      return sendJson(res, 401, { ok: false, error: 'Unauthorized' })
    }

    const url = new URL(req.url ?? '/', 'http://127.0.0.1')
    const taskIdQuery = url.searchParams.get('taskId') || ''

    if (req.method === 'GET' && url.pathname === '/health') {
      return sendJson(res, 200, { ok: true, screenMode: 'main', a11yReady: true })
    }

    if (req.method === 'GET' && url.pathname === '/state') {
      const base = taskStates.get(taskIdQuery) ?? {
        taskId: taskIdQuery,
        status: 'idle',
        screenMode: 'main',
        appName: '',
        packageName: '',
        frameSeq,
      }
      const confirm = pendingConfirms.get(taskIdQuery)?.prompt ?? null
      const handoff = pendingHandoffs.get(taskIdQuery)?.reason ?? null
      return sendJson(res, 200, {
        ...base,
        status: confirm ? 'confirm' : handoff ? 'handoff' : base.status,
        pendingPrompt: confirm,
        handoffReason: handoff,
        frameSeq: Math.max(base.frameSeq ?? 0, frameSeq),
      })
    }

    if (req.method === 'GET' && url.pathname === '/frame') {
      if (!latestFrame) {
        return sendJson(res, 404, { ok: false, error: 'No frame' })
      }
      res.writeHead(200, {
        'Content-Type': 'image/jpeg',
        'Content-Length': String(latestFrame.length),
        'X-Frame-Seq': String(frameSeq),
        'Cache-Control': 'no-store',
      })
      res.end(latestFrame)
      return
    }

    if (req.method === 'POST' && url.pathname === '/confirm') {
      const body = await readBody(req)
      const entry = pendingConfirms.get(body.taskId)
        ?? [...pendingConfirms.values()].find((e) => e.prompt.promptId === body.promptId)
      if (entry) {
        pendingConfirms.delete(entry.prompt.taskId)
        entry.resolve({ allow: Boolean(body.allow), waiveApp: Boolean(body.waiveApp) })
      }
      return sendJson(res, 200, { ok: true, resolved: Boolean(entry), body })
    }

    if (req.method === 'POST' && url.pathname === '/resume') {
      const body = await readBody(req)
      const entry = pendingHandoffs.get(body.taskId) ?? [...pendingHandoffs.values()][0]
      if (entry) {
        pendingHandoffs.delete(entry.taskId)
        entry.resolve({ resumed: true, note: String(body.note ?? '') })
      }
      return sendJson(res, 200, { ok: true, resolved: Boolean(entry), body })
    }

    if (req.method === 'POST' && url.pathname === '/stop') {
      const body = await readBody(req)
      stoppedTasks.push(body)
      const tid = body.taskId
      if (tid && pendingConfirms.has(tid)) {
        const entry = pendingConfirms.get(tid)
        pendingConfirms.delete(tid)
        entry.resolve({ allow: false, aborted: true })
      }
      if (tid && pendingHandoffs.has(tid)) {
        const entry = pendingHandoffs.get(tid)
        pendingHandoffs.delete(tid)
        entry.resolve({ resumed: false, aborted: true })
      }
      if (tid) {
        const prev = taskStates.get(tid) ?? { taskId: tid }
        taskStates.set(tid, { ...prev, status: 'stopped', pendingPrompt: null, handoffReason: null })
      }
      return sendJson(res, 200, { ok: true, stopped: true })
    }

    if (req.method === 'POST' && url.pathname === '/tool') {
      const body = await readBody(req)
      calls.push({ ...body, time: Date.now() })
      const helpers = {
        emitFrame,
        setTaskState: (tid, patch) => {
          const prev = taskStates.get(tid) ?? { taskId: tid, status: 'running', screenMode: 'main', appName: '', packageName: '' }
          taskStates.set(tid, { ...prev, ...patch, updatedAt: Date.now() })
        },
        waitConfirm: (tid, prompt) => new Promise((resolve) => {
          pendingConfirms.set(tid, { prompt, resolve })
        }),
        waitHandoff: (tid, reason) => new Promise((resolve) => {
          pendingHandoffs.set(tid, { taskId: tid, reason, resolve })
        }),
      }
      const result = onTool
        ? await onTool(body, helpers)
        : { ok: true, text: `mock:${body.tool}`, frameSeq: emitFrame(body.taskId, 0x42) }
      return sendJson(res, 200, result)
    }

    return sendJson(res, 404, { ok: false, error: 'Not found' })
  })

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const port = server.address().port
  return {
    url: `http://127.0.0.1:${port}`,
    token,
    calls,
    stoppedTasks,
    emitFrame,
    resolveConfirm(taskId, { promptId = null, allow = true, waiveApp = false } = {}) {
      const entry = pendingConfirms.get(taskId)
      if (!entry) return false
      if (promptId && entry.prompt.promptId !== promptId) return false
      pendingConfirms.delete(taskId)
      entry.resolve({ allow: Boolean(allow), waiveApp: Boolean(waiveApp) })
      return true
    },
    resolveHandoff(taskId, { note = '' } = {}) {
      const entry = pendingHandoffs.get(taskId)
      if (!entry) return false
      pendingHandoffs.delete(taskId)
      entry.resolve({ resumed: true, note: String(note ?? '') })
      return true
    },
    async close() {
      for (const entry of pendingConfirms.values()) entry.resolve({ allow: false, aborted: true })
      for (const entry of pendingHandoffs.values()) entry.resolve({ resumed: false, aborted: true })
      pendingConfirms.clear()
      pendingHandoffs.clear()
      await new Promise((r) => server.close(() => r()))
    },
  }
}

test('Physical tool isolation: Frontdesk has ZERO phone tools, Worker gets all 24 phone tools, unconfigured bridge fails cleanly', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-phone-iso-'))
  let ctx
  try {
    const observed = { frontdesk: null, worker: null }
    let unconfiguredWorkerReply = ''

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      phoneBridgeUrl: '',
      phoneBridgeToken: '',
      agentOptions: { provider: 'mock', model: 'mock-fd' },
      workerAgentOptions: { provider: 'mock', model: 'mock-wk' },
      decorateWorker: (agentCtx) => {
        agentCtx.tools.register(defineTool({
          name: 'user_custom_tool',
          description: '验证用户自定义 decorateWorker 不会被覆盖',
          parameters: {},
          output: {
            schema: { type: 'object', additionalProperties: false, properties: { ok: { type: 'boolean', required: true } } },
            render: () => [{ type: 'text', text: 'ok' }],
          },
          execute: async () => ({ ok: true }),
        }))
      },
    })

    const { channels, workers, store } = ctx.walnut

    ctx.llm.registerAdapter(['mock'], new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      const names = (options.tools ?? []).map((t) => t.name)

      if (sid.startsWith('walnut-task-')) {
        observed.worker = names
        const toolMsgs = options.messages.filter((m) => m.role === 'tool')
        if (toolMsgs.length === 0) {
          return toolCallsChunks([{ id: 'w_scr_1', name: 'phone_screen', args: {} }])
        }
        if (toolMsgs.length === 1) {
          unconfiguredWorkerReply = toolMsgs[0].content.map((b) => b.text).join('')
          return toolCallsChunks([{
            id: 'w_rep_1',
            name: 'task_report',
            args: { state: 'ready', message: '已确认未配置桥接时优雅降级。' },
          }])
        }
        return textChunks('done')
      }

      if (sid.startsWith('walnut-ch-') || (!observed.frontdesk && names.length > 0)) {
        observed.frontdesk = names
      }
      const hasTool = options.messages.some((m) => m.role === 'tool')
      if (!hasTool) {
        return toolCallsChunks([{
          id: 'fd_disp',
          name: 'task_dispatch',
          args: { title: '手机读屏检查', origin_message: '帮我看看手机当前界面', card_type: 'phone_live' },
        }])
      }
      return textChunks('已交给后台处理。')
    }))

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我看看手机当前界面')
    const [task] = store.listTasks()
    assert.ok(task)
    assert.equal(task.cardType, 'phone_live')

    const settled = await workers.whenTaskSettled(task.id)
    assert.equal(settled.status, 'ready')

    // Frontdesk: 仅开放 4 把纯只读无屏锁手机感知工具，全部 20 把操控/重型手机工具物理隔离在 Worker
    assert.deepEqual(
      [...FRONTDESK_PHONE_TOOLS].sort(),
      ['phone_calendar_list', 'phone_contacts_search', 'phone_location', 'phone_system_state'],
    )
    const fdPhoneTools = observed.frontdesk.filter((name) => name.startsWith('phone_')).sort()
    assert.deepEqual(fdPhoneTools, [...FRONTDESK_PHONE_TOOLS].sort())
    for (const phoneTool of WORKER_PHONE_TOOLS) {
      if (!FRONTDESK_PHONE_TOOLS.includes(phoneTool)) {
        assert.ok(!observed.frontdesk.includes(phoneTool), `Frontdesk must NOT have ${phoneTool}`)
      }
    }

    // Worker: 完整拥有全部 25 把手机工具 + 保留用户自定义 decorateWorker 工具
    assert.equal(WORKER_PHONE_TOOLS.length, 25)
    for (const phoneTool of WORKER_PHONE_TOOLS) {
      assert.ok(observed.worker.includes(phoneTool), `Worker should have ${phoneTool}`)
    }
    assert.ok(observed.worker.includes('user_custom_tool'))

    // 未配置桥接时返回清晰报错不崩溃
    assert.match(unconfiguredWorkerReply, /WALNUT_PHONE_BRIDGE_URL/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Main-screen exclusive lock serializes 2 concurrent phone Workers and releases cleanly on completion and stopTask', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-phone-lock-'))
  let bridge
  let ctx
  try {
    let activeOnScreen = 0
    let maxOverlap = 0
    const timeline = []

    bridge = await createMockAndroidBridge({
      onTool: async ({ taskId, tool }, helpers) => {
        if (tool === 'phone_handoff') {
          const res = await helpers.waitHandoff(taskId, '等待人工操作测试 stopTask 释放锁')
          return { ok: Boolean(res.resumed), text: res.aborted ? 'aborted' : 'resumed' }
        }
        activeOnScreen++
        maxOverlap = Math.max(maxOverlap, activeOnScreen)
        timeline.push({ event: 'start', taskId, tool })
        await new Promise((r) => setTimeout(r, 80))
        const seq = helpers.emitFrame(taskId, 0x51)
        timeline.push({ event: 'end', taskId, tool })
        activeOnScreen--
        return {
          ok: true,
          text: `屏幕 s1 · 微信 · ${tool}`,
          screenId: 's1',
          appName: '微信',
          packageName: 'com.tencent.mm',
          frameSeq: seq,
        }
      },
    })

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      maxConcurrentWorkers: 2,
      phoneBridgeUrl: bridge.url,
      phoneBridgeToken: bridge.token,
      phoneStatePollIntervalMs: 50,
      agentOptions: { provider: 'mock', model: 'mock-fd' },
      workerAgentOptions: { provider: 'mock', model: 'mock-wk' },
    })

    const { workers, phone } = ctx.walnut

    ctx.llm.registerAdapter(['mock'], new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      const userPrompt = options.messages.filter((m) => m.role === 'user').map((m) => m.content.map((b) => b.text).join('')).join('\n')
      const toolCount = options.messages.filter((m) => m.role === 'tool').length

      if (sid.startsWith('walnut-task-')) {
        if (userPrompt.includes('BLOCK_FOR_STOP')) {
          if (toolCount === 0) {
            return toolCallsChunks([{ id: `ho_${Date.now()}`, name: 'phone_handoff', args: { reason: '测试停止释放锁' } }])
          }
          return toolCallsChunks([{ id: `rep_${Date.now()}`, name: 'task_report', args: { state: 'ready', message: 'done' } }])
        }

        if (toolCount === 0) {
          return toolCallsChunks([{ id: `open_${Date.now()}`, name: 'phone_open', args: { app: '微信' } }])
        }
        if (toolCount === 1) {
          return toolCallsChunks([{ id: `tap_${Date.now()}`, name: 'phone_tap', args: { text: '搜索' } }])
        }
        if (toolCount === 2) {
          return toolCallsChunks([{ id: `rep_${Date.now()}`, name: 'task_report', args: { state: 'ready', message: '操作完成' } }])
        }
        return textChunks('done')
      }
      return textChunks('ok')
    }))

    // 场景 A：2 个并发手机任务同时派发，验证严格串行持有主屏锁（无交错）
    const d1 = workers.dispatchTask({ title: '手机任务1', originMessage: '打开微信点搜索1' })
    const d2 = workers.dispatchTask({ title: '手机任务2', originMessage: '打开微信点搜索2' })
    const [r1, r2] = await Promise.all([d1.done, d2.done])
    assert.equal(r1.status, 'ready')
    assert.equal(r2.status, 'ready')
    assert.equal(maxOverlap, 1, '物理主屏同一时刻绝不允许超过 1 个任务操作')
    assert.equal(phone.liveHub.getScreenOwner(), null, '任务完成后应自动释放主屏锁')

    // 校验 timeline：第一个拿到锁的任务完整跑完 open + tap 后，第二个任务才开始 open
    const firstTaskId = timeline[0].taskId
    const secondTaskId = firstTaskId === d1.task.id ? d2.task.id : d1.task.id
    const lastIdxOfFirst = timeline.map((e) => e.taskId).lastIndexOf(firstTaskId)
    const firstIdxOfSecond = timeline.findIndex((e) => e.taskId === secondTaskId)
    assert.ok(lastIdxOfFirst < firstIdxOfSecond, '第一个任务的完整屏幕操作必须在第二个任务开始前完成')

    // 场景 B：任务 A 占着主屏阻塞在 phone_handoff，任务 B 排队等待；stopTask(A) 后立刻释放锁，任务 B 接棒完成
    const dA = workers.dispatchTask({ title: '阻塞任务A', originMessage: 'BLOCK_FOR_STOP' })
    // 等待 A 拿到主屏锁并进入 handoff
    for (let i = 0; i < 40; i++) {
      if (phone.liveHub.getScreenOwner() === dA.task.id && phone.liveHub.getState(dA.task.id)?.status === 'handoff') break
      await new Promise((r) => setTimeout(r, 30))
    }
    assert.equal(phone.liveHub.getScreenOwner(), dA.task.id)

    const dB = workers.dispatchTask({ title: '排队任务B', originMessage: '等A停掉后操作微信' })
    for (let i = 0; i < 40; i++) {
      if (phone.liveHub.getQueuedTaskIds().includes(dB.task.id)) break
      await new Promise((r) => setTimeout(r, 30))
    }
    assert.ok(phone.liveHub.getQueuedTaskIds().includes(dB.task.id), '任务 B 应在主屏 FIFO 队列中等待')

    await workers.stopTask(dA.task.id)
    const settledB = await dB.done
    assert.equal(settledB.status, 'ready')
    assert.equal(phone.liveHub.getScreenOwner(), null)
    assert.ok(bridge.stoppedTasks.some((s) => s.taskId === dA.task.id), 'stopTask 应通知 Android Bridge /stop')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    if (bridge) await bridge.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Live bubble-card protocol: lightweight SSE (zero base64), JPEG /frame, MJPEG /stream, 410 retired HTTP /confirm & /resume, in-process gate, phone_run + phone_handoff & /stop', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-phone-proto-'))
  let bridge
  let srv
  let sseController
  let mjpegController
  try {
    bridge = await createMockAndroidBridge({
      onTool: async ({ taskId, tool, args }, helpers) => {
        if (tool === 'phone_run') {
          helpers.setTaskState(taskId, { appName: '美团外卖', packageName: 'com.sankuai.meituan.takeoutnew' })
          const seq1 = helpers.emitFrame(taskId, 0x31)
          return {
            ok: true,
            text: `多步计划完成（共 ${args.steps.length} 步）\n屏幕 s1 · 美团外卖\n[1] 按钮 立即支付 ⚠`,
            screenId: 's1',
            appName: '美团外卖',
            packageName: 'com.sankuai.meituan.takeoutnew',
            frameSeq: seq1,
          }
        }
        if (tool === 'phone_tap') {
          const prompt = {
            promptId: 'cfm-pay-001',
            taskId,
            action: '点击',
            target: '立即支付',
            appName: '美团外卖',
            packageName: 'com.sankuai.meituan.takeoutnew',
            reason: '即将点击敏感按钮「立即支付」',
            createdAt: Date.now(),
          }
          const decision = await helpers.waitConfirm(taskId, prompt)
          if (!decision.allow) {
            return { ok: false, text: '用户拒绝了敏感支付操作', error: 'confirmation_denied' }
          }
          const seq2 = helpers.emitFrame(taskId, 0x32)
          return {
            ok: true,
            text: '已批准并点击立即支付，进入验证码页面。\n屏幕 s2 · 美团外卖 · [隐私受保护]',
            screenId: 's2',
            appName: '美团外卖',
            packageName: 'com.sankuai.meituan.takeoutnew',
            frameSeq: seq2,
          }
        }
        if (tool === 'phone_handoff') {
          const res = await helpers.waitHandoff(taskId, args.reason)
          const seq3 = helpers.emitFrame(taskId, 0x33)
          return {
            ok: Boolean(res.resumed),
            text: res.resumed ? `人工接管已完成（备注：${res.note}）\n屏幕 s3 · 订单支付成功` : '人工接管已取消',
            screenId: 's3',
            appName: '美团外卖',
            packageName: 'com.sankuai.meituan.takeoutnew',
            frameSeq: seq3,
          }
        }
        return { ok: true, text: `ok:${tool}`, frameSeq: helpers.emitFrame(taskId, 0x30) }
      },
    })

    srv = await startWalnutServer({
      host: '127.0.0.1',
      port: 0,
      allowUnauthenticated: true,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      autoOrganizeSummaries: false,
      phoneBridgeUrl: bridge.url,
      phoneBridgeToken: bridge.token,
      phoneStatePollIntervalMs: 40,
      agentOptions: { provider: 'mock', model: 'mock-fd' },
      workerAgentOptions: { provider: 'mock', model: 'mock-wk' },
    })

    srv.ctx.llm.registerAdapter(['mock'], new MockAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (!sid.startsWith('walnut-task-')) return textChunks('ok')

      const userPrompt = options.messages.filter((m) => m.role === 'user').map((m) => m.content.map((b) => b.text).join('')).join('\n')
      const toolMsgs = options.messages.filter((m) => m.role === 'tool')

      if (userPrompt.includes('STOP_VIA_HTTP')) {
        if (toolMsgs.length === 0) {
          return toolCallsChunks([{ id: 'st_ho', name: 'phone_handoff', args: { reason: '等接口急停' } }])
        }
        return textChunks('stopped')
      }

      if (toolMsgs.length === 0) {
        return toolCallsChunks([{
          id: 'run_1',
          name: 'phone_run',
          args: {
            steps: [
              { do: 'open', app: '美团外卖' },
              { do: 'type', on: '搜索框', text: '瑞幸拿铁', submit: true },
              { do: 'tap', on: '去结算' },
            ],
          },
        }])
      }
      if (toolMsgs.length === 1) {
        return toolCallsChunks([{
          id: 'tap_pay',
          name: 'phone_tap',
          args: { screen: 's1', id: 1, text: '立即支付' },
        }])
      }
      if (toolMsgs.length === 2) {
        return toolCallsChunks([{
          id: 'ho_otp',
          name: 'phone_handoff',
          args: { reason: '请输入短信验证码完成支付' },
        }])
      }
      if (toolMsgs.length === 3) {
        const lastToolText = toolMsgs[2].content.map((b) => b.text).join('')
        assert.match(lastToolText, /已填完验证码/)
        return toolCallsChunks([{
          id: 'rep_ok',
          name: 'task_report',
          args: { state: 'ready', message: '瑞幸拿铁已下单完成。' },
        }])
      }
      return textChunks('done')
    }))

    // 1. 订阅 SSE /api/events，收集所有 phone.state 与 task.updated 事件
    const ssePhoneEvents = []
    const sseTaskEvents = []
    sseController = new AbortController()
    const sseRes = await fetch(`${srv.url}/api/events`, { signal: sseController.signal })
    assert.equal(sseRes.status, 200)
    const sseReader = sseRes.body.getReader()
    const sseDecoder = new TextDecoder()
    let sseBuf = ''
    const pumpSse = (async () => {
      try {
        while (true) {
          const { done, value } = await sseReader.read()
          if (done) break
          sseBuf += sseDecoder.decode(value, { stream: true })
          let idx
          while ((idx = sseBuf.indexOf('\n\n')) >= 0) {
            const rawBlock = sseBuf.slice(0, idx)
            sseBuf = sseBuf.slice(idx + 2)
            const eventLine = rawBlock.split('\n').find((l) => l.startsWith('event:'))
            const dataLine = rawBlock.split('\n').find((l) => l.startsWith('data:'))
            if (!eventLine || !dataLine) continue
            const evName = eventLine.slice(6).trim()
            const rawJson = dataLine.slice(5).trim()
            if (evName === 'phone.state') {
              ssePhoneEvents.push({ rawJson, data: JSON.parse(rawJson) })
            } else if (evName === 'task.updated') {
              sseTaskEvents.push(JSON.parse(rawJson))
            }
          }
        }
      } catch {}
    })()

    // 2. 通过 REST 派发手机任务（不显式传 cardType，验证首次调屏自动绑定 cardType: 'phone_live'）
    const createRes = await fetch(`${srv.url}/api/tasks`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title: '帮我点一杯瑞幸拿铁', originMessage: '打开美团外卖点一杯瑞幸拿铁' }),
    }).then((r) => r.json())
    const taskId = createRes.task.id

    // 3. 等待进入 confirm 状态（phone_run 完成后进入敏感 phone_tap）
    let stateSnap = null
    for (let i = 0; i < 80; i++) {
      const res = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(taskId)}/phone/state`).then((r) => r.json())
      stateSnap = res.state
      if (stateSnap?.status === 'confirm' && stateSnap?.pendingPrompt?.promptId === 'cfm-pay-001') break
      await new Promise((r) => setTimeout(r, 30))
    }
    assert.equal(stateSnap.status, 'confirm')
    assert.equal(stateSnap.pendingPrompt.promptId, 'cfm-pay-001')
    assert.equal(stateSnap.appName, '美团外卖')
    assert.equal(stateSnap.frameSeq, 1)

    // 4. 验证 /frame 返回真实 JPEG 字节与 X-Frame-Seq 头
    const frameRes = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(taskId)}/phone/frame`)
    assert.equal(frameRes.status, 200)
    assert.equal(frameRes.headers.get('content-type'), 'image/jpeg')
    assert.equal(frameRes.headers.get('x-frame-seq'), '1')
    assert.equal(frameRes.headers.get('cache-control'), 'no-store')
    const frameBuf = Buffer.from(await frameRes.arrayBuffer())
    assert.equal(frameBuf[0], 0xff)
    assert.equal(frameBuf[1], 0xd8)
    assert.equal(frameBuf[frameBuf.length - 2], 0xff)
    assert.equal(frameBuf[frameBuf.length - 1], 0xd9)

    // 5. 开启 MJPEG /stream 实时流，验证先收到第 1 帧，确认放行后自动推送第 2 帧
    mjpegController = new AbortController()
    const mjpegRes = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(taskId)}/phone/stream`, {
      signal: mjpegController.signal,
    })
    assert.equal(mjpegRes.status, 200)
    assert.match(mjpegRes.headers.get('content-type') || '', /multipart\/x-mixed-replace;\s*boundary=frame/)

    const mjpegReader = mjpegRes.body.getReader()
    const mjpegChunks = []
    const pumpMjpeg = (async () => {
      try {
        while (true) {
          const { done, value } = await mjpegReader.read()
          if (done) break
          mjpegChunks.push(Buffer.from(value))
        }
      } catch {}
    })()

    // 6. 验证 HTTP POST /confirm 已下线返回 410 Gone，随后由端侧进程内安全通道放行敏感点击，进入 phone_handoff
    const confirmHttpRes = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(taskId)}/phone/confirm`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ promptId: 'cfm-pay-001', allow: true, waiveApp: false }),
    })
    assert.equal(confirmHttpRes.status, 410)
    const confirmBody = await confirmHttpRes.json()
    assert.equal(confirmBody.ok, false)
    assert.equal(confirmBody.code, 'CONFIRM_CHANNEL_FORBIDDEN')
    assert.match(confirmBody.message ?? confirmBody.error, /进程内安全通道/)
    const stillConfirm = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(taskId)}/phone/state`).then((r) => r.json())
    assert.equal(stillConfirm.state.status, 'confirm')

    assert.equal(bridge.resolveConfirm(taskId, { promptId: 'cfm-pay-001', allow: true, waiveApp: false }), true)

    // 等待进入 handoff 状态
    for (let i = 0; i < 80; i++) {
      const res = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(taskId)}/phone/state`).then((r) => r.json())
      stateSnap = res.state
      if (stateSnap?.status === 'handoff' && stateSnap?.handoffReason?.includes('短信验证码')) break
      await new Promise((r) => setTimeout(r, 30))
    }
    assert.equal(stateSnap.status, 'handoff')
    assert.match(stateSnap.handoffReason, /短信验证码/)

    // 7. 验证 HTTP POST /resume 已下线返回 410 Gone，随后由端侧进程内安全通道继续并完成任务
    const resumeHttpRes = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(taskId)}/phone/resume`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ note: '已填完验证码' }),
    })
    assert.equal(resumeHttpRes.status, 410)
    const resumeBody = await resumeHttpRes.json()
    assert.equal(resumeBody.ok, false)
    assert.equal(resumeBody.code, 'CONFIRM_CHANNEL_FORBIDDEN')
    assert.match(resumeBody.message ?? resumeBody.error, /进程内安全通道/)
    const stillHandoff = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(taskId)}/phone/state`).then((r) => r.json())
    assert.equal(stillHandoff.state.status, 'handoff')

    assert.equal(bridge.resolveHandoff(taskId, { note: '已填完验证码' }), true)

    const settled = await srv.ctx.walnut.workers.whenTaskSettled(taskId)
    assert.equal(settled.status, 'ready')
    assert.equal(settled.cardType, 'phone_live')

    // 等待 MJPEG 收到至少 2 个 --frame 边界，然后断开并验证干净退订
    for (let i = 0; i < 40; i++) {
      const joined = Buffer.concat(mjpegChunks).toString('latin1')
      const count = (joined.match(/--frame\r\n/g) || []).length
      if (count >= 2) break
      await new Promise((r) => setTimeout(r, 30))
    }
    const mjpegText = Buffer.concat(mjpegChunks).toString('latin1')
    assert.ok((mjpegText.match(/--frame\r\n/g) || []).length >= 2, 'MJPEG stream should receive multiple frames as frameSeq increments')
    assert.ok(mjpegText.includes('X-Frame-Seq: 1'))
    assert.ok(mjpegText.includes('X-Frame-Seq: 2') || mjpegText.includes('X-Frame-Seq: 3'))

    mjpegController.abort()
    await pumpMjpeg
    // 给服务端一点时间触发 req.on('close') 清理监听
    for (let i = 0; i < 30; i++) {
      if (!srv.ctx.walnut.phone.liveHub.frameListeners.has(taskId)) break
      await new Promise((r) => setTimeout(r, 20))
    }
    assert.equal(srv.ctx.walnut.phone.liveHub.frameListeners.has(taskId), false, 'MJPEG 断开后必须立即退订监听器')

    // 8. 验证 SSE phone.state 事件：数量充足、绑定 cardType='phone_live'、零 base64 画面
    assert.ok(ssePhoneEvents.length >= 4)
    for (const ev of ssePhoneEvents) {
      assert.equal(ev.data.cardType, 'phone_live')
      assert.ok(!ev.rawJson.includes('data:image'), 'SSE 绝不能包含 data:image')
      assert.ok(!ev.rawJson.includes('/9j/'), 'SSE 绝不能包含 JPEG base64')
      assert.ok(!ev.rawJson.includes('frameBase64'), 'SSE 绝不能包含 base64 字段')
    }
    assert.ok(sseTaskEvents.some((t) => t.task?.id === taskId && t.task?.cardType === 'phone_live'))

    // 9. 验证卡内一键急停 POST /api/tasks/:id/phone/stop
    const stopTaskCreate = await fetch(`${srv.url}/api/tasks`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title: '测试急停任务', originMessage: 'STOP_VIA_HTTP' }),
    }).then((r) => r.json())
    const stopTaskId = stopTaskCreate.task.id

    for (let i = 0; i < 60; i++) {
      const s = srv.ctx.walnut.phone.liveHub.getState(stopTaskId)
      if (s?.status === 'handoff') break
      await new Promise((r) => setTimeout(r, 30))
    }

    const stopRes = await fetch(`${srv.url}/api/tasks/${encodeURIComponent(stopTaskId)}/phone/stop`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ reason: 'user_emergency_stop' }),
    }).then((r) => r.json())
    assert.equal(stopRes.ok, true)
    assert.equal(stopRes.task.status, 'stopped')
    assert.equal(srv.ctx.walnut.phone.liveHub.getScreenOwner(), null)

    sseController.abort()
    await pumpSse
  } finally {
    sseController?.abort()
    mjpegController?.abort()
    if (srv) await srv.close()
    if (bridge) await bridge.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Real DSH-Go Batch 1 tools: phone_collect, phone_tap_xy, phone_clipboard, phone_notify, phone_screen(image) & structured phone_run', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-phone-dshgo-'))
  let bridge = null
  let ctx = null
  try {
    const fakeShot = makeFakeJpeg(0x7a)
    const fakeShotBase64 = fakeShot.toString('base64')
    bridge = await createMockAndroidBridge({
      async onTool(body, helpers) {
        const seq = helpers.emitFrame(body.taskId, 0x7b)
        switch (body.tool) {
          case 'phone_screen':
            return {
              ok: true,
              text: 's1 · 示例应用 (com.example.shop)\n[1] 列表 商品列表\n[2] 按钮 结算',
              screenId: 's1',
              appName: '示例应用',
              packageName: 'com.example.shop',
              frameSeq: seq,
              imageBase64: body.args?.image ? fakeShotBase64 : undefined,
              imageMime: body.args?.image ? 'image/jpeg' : undefined,
            }
          case 'phone_collect':
            return {
              ok: true,
              text: '共收集 3 条（翻页 2 次，到达底部）：\n商品A\n商品B\n商品C',
              screenId: 's2',
              appName: '示例应用',
              packageName: 'com.example.shop',
              frameSeq: seq,
            }
          case 'phone_tap_xy':
            return {
              ok: true,
              text: `已执行坐标手势 ${body.args?.action ?? 'tap'} (${body.args?.x},${body.args?.y})`,
              screenId: 's3',
              appName: '示例应用',
              packageName: 'com.example.shop',
              frameSeq: seq,
            }
          case 'phone_clipboard':
            return {
              ok: true,
              text: body.args?.set ? `已写入剪贴板：${body.args.set}` : '剪贴板内容：ORDER-888',
              frameSeq: seq,
            }
          case 'phone_notify':
            return {
              ok: true,
              text: `已发送通知：${body.args?.title}`,
              frameSeq: seq,
            }
          case 'phone_run':
            return {
              ok: true,
              text: JSON.stringify({
                outcome: 'done',
                steps: [{ step: 1, do: 'tap', skipped: false }],
              }),
              screenId: 's4',
              appName: '示例应用',
              packageName: 'com.example.shop',
              frameSeq: seq,
            }
          default:
            return { ok: true, text: `ok:${body.tool}`, frameSeq: seq }
        }
      },
    })

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      phoneBridgeUrl: bridge.url,
      phoneBridgeToken: bridge.token,
      agentOptions: { provider: 'mock', model: 'mock-fd' },
      workerAgentOptions: { provider: 'mock', model: 'mock-wk' },
    })

    let workerStep = 0
    ctx.llm.registerAdapter(['mock'], new MockAdapter(async (options) => {
      const sid = String(options.sessionId ?? '')
      const toolNames = (options.tools ?? []).map((t) => t.name)

      if (!sid.startsWith('walnut-task-')) {
        // Frontdesk must NOT expose phone-control / write phone_* tools (only 4 read-only sensors allowed)
        for (const wt of WORKER_PHONE_TOOLS) {
          if (!FRONTDESK_PHONE_TOOLS.includes(wt)) {
            assert.equal(toolNames.includes(wt), false, `Frontdesk must NOT expose ${wt}`)
          }
        }
        return textChunks('frontdesk ok')
      }

      assert.ok(toolNames.includes('phone_collect'))
      assert.ok(toolNames.includes('phone_tap_xy'))
      assert.ok(toolNames.includes('phone_clipboard'))
      assert.ok(toolNames.includes('phone_notify'))
      assert.ok(toolNames.includes('phone_run'))

      workerStep++
      if (workerStep === 1) {
        return toolCallsChunks([
          {
            id: 'c-screen',
            name: 'phone_screen',
            args: { detail: true, image: true, background: false },
          },
        ])
      }
      if (workerStep === 2) {
        return toolCallsChunks([
          {
            id: 'c-collect',
            name: 'phone_collect',
            args: { screen: 's1', list: 1, max_pages: 5, until: '商品C' },
          },
          {
            id: 'c-tapxy',
            name: 'phone_tap_xy',
            args: { observation: 's1', x: 540, y: 1200, action: 'swipe', x2: 540, y2: 600, duration_ms: 350 },
          },
          {
            id: 'c-clip',
            name: 'phone_clipboard',
            args: { set: 'ORDER-888' },
          },
          {
            id: 'c-notify',
            name: 'phone_notify',
            args: { title: '商品汇总完成', text: '共找到 3 件商品' },
          },
          {
            id: 'c-run',
            name: 'phone_run',
            args: {
              screen: 'main',
              steps: [
                {
                  do: 'tap',
                  on: { text: '结算', role: '按钮' },
                  expect: { exists: { text: '确认订单' } },
                  timeout_ms: 5000,
                },
                {
                  do: 'wait',
                  until: { changed: true },
                  timeout_ms: 3000,
                },
              ],
            },
          },
        ])
      }
      if (workerStep === 3) {
        return toolCallsChunks([
          {
            id: 'c-report',
            name: 'task_report',
            args: { state: 'ready', message: '已通过完整 DSH-Go 工具集完成收集、坐标操作、剪贴板、通知与结构化计划。' },
          },
        ])
      }
      return textChunks('done')
    }))

    const phoneEvents = []
    ctx.on('walnut/phone-state', (ev) => phoneEvents.push(JSON.stringify(ev)))

    const dispatched = await ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '测试 DSH-Go 全量工具集',
      originMessage: '读取屏幕并收集商品、坐标滑动、写剪贴板、发通知、执行结构化计划',
      cardType: 'phone_live',
    })
    const task = dispatched?.task ?? dispatched
    const settled = await ctx.walnut.workers.whenTaskSettled(task.id)
    assert.equal(settled.status, 'ready')

    const calledTools = new Set(bridge.calls.map((c) => c.tool))
    for (const expected of ['phone_screen', 'phone_collect', 'phone_tap_xy', 'phone_clipboard', 'phone_notify', 'phone_run']) {
      assert.ok(calledTools.has(expected), `Expected ${expected} to be called via Android bridge`)
    }

    // Verify full structured DSH-Go phone_run payload reached Android Bridge intact
    const runCall = bridge.calls.find((c) => c.tool === 'phone_run')
    assert.equal(runCall.args.screen, 'main')
    assert.deepEqual(runCall.args.steps[0].on, { text: '结算', role: '按钮' })
    assert.deepEqual(runCall.args.steps[0].expect, { exists: { text: '确认订单' } })

    // Verify phone_screen(image: true) populated binary cache without leaking base64 to SSE state
    const cachedFrame = await ctx.walnut.phone.liveHub.getLatestFrame(task.id)
    assert.ok(cachedFrame && Buffer.isBuffer(cachedFrame.buffer) && cachedFrame.buffer.length > 0)
    for (const serialized of phoneEvents) {
      assert.ok(!serialized.includes(fakeShotBase64), 'SSE phone.state must NEVER leak imageBase64')
      assert.ok(!serialized.includes('imageBase64'), 'SSE phone.state must NEVER contain imageBase64 key')
    }
  } finally {
    if (ctx) await ctx.walnut.dispose()
    if (bridge) await bridge.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Batch 2 tools: phone_android_shell, phone_task (subagent delegation + fallback), phone_photos_recent, phone_photo_view (multimodal), and Frontdesk read-only phone isolation', async () => {
  assert.ok(FRONTDESK_ALLOWED_TOOLS.includes('skill'), 'Frontdesk allowlist must include the audience-filtered skill tool')
  assert.deepEqual(
    [...FRONTDESK_PHONE_TOOLS].sort(),
    ['phone_calendar_list', 'phone_contacts_search', 'phone_location', 'phone_system_state'],
    'FRONTDESK_PHONE_TOOLS must expose only the 4 read-only sensor tools',
  )
  assert.equal(WORKER_PHONE_TOOLS.length, 25, 'WORKER_PHONE_TOOLS must contain all 25 phone tools')
  for (const phoneTool of [
    'phone_intent',
    'phone_sms_list',
    'phone_call_log',
    'phone_recorder',
    'phone_android_shell',
    'phone_task',
    'phone_photos_recent',
    'phone_photo_view',
  ]) {
    assert.equal(FRONTDESK_ALLOWED_TOOLS.includes(phoneTool), false, `Frontdesk allowlist must exclude ${phoneTool}`)
    assert.equal(WORKER_PHONE_TOOLS.includes(phoneTool), true, `WORKER_PHONE_TOOLS must include ${phoneTool}`)
  }

  const dir = mkdtempSync(join(tmpdir(), 'walnut-phone-batch2-'))
  let bridge = null
  let ctx = null
  let ctxNoSub = null
  try {
    const fakePhoto = makeFakeJpeg(0x9c)
    const fakePhotoBase64 = fakePhoto.toString('base64')
    const subagentToolsObserved = []
    const workerPhotoToolBlocks = []
    const phoneEvents = []

    bridge = await createMockAndroidBridge({
      async onTool(body, helpers) {
        switch (body.tool) {
          case 'phone_android_shell': {
            const prompt = {
              promptId: 'cfm-shell-1',
              taskId: body.taskId,
              action: 'android_shell',
              target: body.args.command,
              appName: 'Android Shell',
              packageName: '',
              reason: `执行 Android 系统命令：${body.args.command}`,
              createdAt: Date.now(),
            }
            const decision = await helpers.waitConfirm(body.taskId, prompt)
            if (!decision.allow) {
              return { ok: false, text: JSON.stringify({ started: false, errorCode: 'confirmationDenied' }), error: 'confirmationDenied' }
            }
            return {
              ok: true,
              text: JSON.stringify({
                started: true,
                backend: 'shizuku',
                uid: 2000,
                exitCode: 0,
                stdout: 'Android 15\n',
                stderr: '',
                timedOut: false,
                cancelled: false,
                truncated: false,
                errorCode: null,
              }),
            }
          }
          case 'phone_photos_recent':
            return {
              ok: true,
              text: JSON.stringify({
                photos: [
                  { id: '42', name: 'IMG_0042.jpg', taken_at: '2026-05-01T10:15', album: 'Camera', width: 1280, height: 960 },
                ],
              }),
            }
          case 'phone_photo_view':
            return {
              ok: true,
              text: JSON.stringify({
                id: String(body.args.id),
                name: 'IMG_0042.jpg',
                taken_at: '2026-05-01T10:15',
                album: 'Camera',
                width: 1280,
                height: 960,
                mime_type: 'image/jpeg',
                question: body.args.question,
              }),
              imageBase64: fakePhotoBase64,
              imageMime: 'image/jpeg',
            }
          case 'phone_open':
          case 'phone_tap': {
            helpers.setTaskState(body.taskId, { appName: '设置', packageName: 'com.android.settings', screenMode: 'virtual' })
            const seq = helpers.emitFrame(body.taskId, body.tool === 'phone_open' ? 0x61 : 0x62)
            return {
              ok: true,
              text: `屏幕 b${seq} · 后台屏 · 设置`,
              screenId: `b${seq}`,
              appName: '设置',
              packageName: 'com.android.settings',
              screenMode: 'virtual',
              frameSeq: seq,
            }
          }
          default:
            return { ok: true, text: `ok:${body.tool}` }
        }
      },
    })

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      phoneBridgeUrl: bridge.url,
      phoneBridgeToken: bridge.token,
      phoneStatePollIntervalMs: 30,
      agentOptions: { provider: 'mock', model: 'mock-fd' },
      workerAgentOptions: { provider: 'mock', model: 'mock-wk' },
    })

    ctx.on('walnut/phone-state', (ev) => phoneEvents.push(JSON.stringify(ev)))

    let workerStep = 0
    let subStep = 0
    ctx.llm.registerAdapter(['mock'], new MockAdapter(async (options) => {
      const sid = String(options.sessionId ?? '')
      const toolNames = (options.tools ?? []).map((t) => t.name)

      // 1) Ephemeral phone_task subagent (walnut-sub-...)
      if (sid.startsWith('walnut-sub-')) {
        subagentToolsObserved.push(toolNames)
        subStep++
        if (subStep === 1) {
          return toolCallsChunks([{ id: 'sub-open', name: 'phone_open', args: { app: '设置', background: true } }])
        }
        if (subStep === 2) {
          return toolCallsChunks([{ id: 'sub-tap', name: 'phone_tap', args: { screen: 'b1', text: '关于手机' } }])
        }
        return textChunks('已在后台虚拟屏打开设置并进入「关于手机」页面。')
      }

      // 2) Parent Worker (walnut-task-...)
      if (sid.startsWith('walnut-task-')) {
        for (const t of ['phone_android_shell', 'phone_task', 'phone_photos_recent', 'phone_photo_view']) {
          assert.ok(toolNames.includes(t), `Worker must expose ${t}`)
        }
        const toolMsgs = options.messages.filter((m) => m.role === 'tool')
        if (toolMsgs.length >= 2) {
          for (const tm of toolMsgs) {
            if (tm.toolCallId === 'w-view' || tm.content.some((b) => b.type === 'text' && b.text.includes('照片 #42'))) {
              workerPhotoToolBlocks.push(tm.content)
            }
          }
        }

        workerStep++
        if (workerStep === 1) {
          return toolCallsChunks([
            { id: 'w-photos', name: 'phone_photos_recent', args: { limit: 5 } },
          ])
        }
        if (workerStep === 2) {
          return toolCallsChunks([
            { id: 'w-view', name: 'phone_photo_view', args: { id: '42', question: '这是在哪拍的？' } },
          ])
        }
        if (workerStep === 3) {
          return toolCallsChunks([
            { id: 'w-shell', name: 'phone_android_shell', args: { command: 'getprop ro.build.version.release', timeout_ms: 5000 } },
          ])
        }
        if (workerStep === 4) {
          return toolCallsChunks([
            { id: 'w-ptask', name: 'phone_task', args: { goal: '在后台屏打开设置并查看关于手机', hint: '优先使用 background: true' } },
          ])
        }
        if (workerStep === 5) {
          const lastToolText = toolMsgs[toolMsgs.length - 1].content.map((b) => b.text).join('')
          assert.match(lastToolText, /关于手机/)
          return toolCallsChunks([
            { id: 'w-rep', name: 'task_report', args: { state: 'ready', message: 'Batch 2 全部 4 项手机能力验证通过。' } },
          ])
        }
        return textChunks('done')
      }

      // 3) Frontdesk check (only 4 read-only sensors allowed, all 20 control/heavy phone tools excluded)
      for (const wt of WORKER_PHONE_TOOLS) {
        if (!FRONTDESK_PHONE_TOOLS.includes(wt)) {
          assert.equal(toolNames.includes(wt), false, `Frontdesk must NOT expose ${wt}`)
        }
      }
      return textChunks('frontdesk clean')
    }))

    // Verify Frontdesk isolation directly too
    await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '你好')

    const dispatched = ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: 'Batch 2 全能力联调',
      originMessage: '看相册、执行 android_shell、并通过 phone_task 操作后台屏',
      cardType: 'phone_live',
    })
    const taskId = dispatched.task.id

    // Wait for phone_android_shell confirmation prompt and approve in-card
    let confirmSeen = false
    for (let i = 0; i < 120; i++) {
      const st = ctx.walnut.phone.liveHub.getState(taskId)
      if (st?.status === 'confirm' && st?.pendingPrompt?.promptId === 'cfm-shell-1') {
        confirmSeen = true
        await ctx.walnut.phone.liveHub.confirm(taskId, { promptId: 'cfm-shell-1', allow: true })
        break
      }
      await new Promise((r) => setTimeout(r, 25))
    }
    assert.equal(confirmSeen, true, 'phone_android_shell should surface confirmation prompt in PhoneLiveHub')

    const settled = await ctx.walnut.workers.whenTaskSettled(taskId)
    assert.equal(settled.status, 'ready')

    // 1. Subagent ran with same taskId, had phone tools, and excluded phone_task (no recursion)
    assert.ok(subagentToolsObserved.length >= 2)
    for (const names of subagentToolsObserved) {
      assert.ok(names.includes('phone_open'), 'phone_task subagent must have phone_open')
      assert.ok(names.includes('phone_tap'), 'phone_task subagent must have phone_tap')
      assert.equal(names.includes('phone_task'), false, 'phone_task subagent must NOT expose recursive phone_task')
      assert.equal(names.includes('spawn_subagent'), false, 'phone_task subagent must NOT expose spawn_subagent')
    }
    // Live virtual-display frames streamed into parent task's PhoneLiveHub without deadlock
    const finalState = ctx.walnut.phone.liveHub.getState(taskId)
    assert.equal(finalState.screenMode, 'virtual')
    assert.equal(finalState.appName, '设置')
    assert.ok(finalState.frameSeq >= 2, 'Subagent virtual-display frames should advance parent task frameSeq')
    assert.equal(ctx.walnut.phone.liveHub.getScreenOwner(), null, 'Main-screen lock must be released after completion')

    // 2. phone_photo_view returned clean metadata text (with question hint) + multimodal DSH image block
    assert.ok(workerPhotoToolBlocks.length >= 1, 'Expected phone_photo_view tool result in Worker history')
    const photoBlocks = workerPhotoToolBlocks[0]
    const photoText = photoBlocks.filter((b) => b.type === 'text').map((b) => b.text).join('\n')
    assert.match(photoText, /IMG_0042\.jpg/)
    assert.match(photoText, /这是在哪拍的/)
    const imageBlock = photoBlocks.find((b) => b.type === 'image')
    if (imageBlock) {
      assert.match(imageBlock.attachment?.attachmentId || '', /^sha256:[0-9a-f]{64}$/)
      assert.equal(imageBlock.attachment?.mediaType, 'image/jpeg')
      assert.equal(imageBlock.attachment?.width, 1280)
      assert.equal(imageBlock.attachment?.height, 960)
      assert.equal(imageBlock.attachment?.bytes, fakePhoto.length)
    } else {
      assert.match(photoText, /attachment sha256:[0-9a-f]{8}/, 'phone_photo_view must emit a valid DSH ImageBlock')
    }
    // Zero raw base64 leaked into SSE phone.state
    for (const serialized of phoneEvents) {
      assert.ok(!serialized.includes(fakePhotoBase64), 'SSE phone.state must NEVER leak album photo base64')
      assert.ok(!serialized.includes('imageBase64'), 'SSE phone.state must NEVER contain imageBase64')
    }

    // 3. phone_task graceful fallback when subagent runner is unavailable/disabled
    ctxNoSub = await createWalnutRuntime({
      dbPath: join(dir, 'walnut-nosub.db'),
      sessionsDir: join(dir, 'sessions-nosub'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      enablePhoneTaskSubagent: false,
      phoneBridgeUrl: bridge.url,
      phoneBridgeToken: bridge.token,
      agentOptions: { provider: 'mock', model: 'mock-fd' },
      workerAgentOptions: { provider: 'mock', model: 'mock-wk' },
    })

    let fallbackReply = ''
    let nsStep = 0
    ctxNoSub.llm.registerAdapter(['mock'], new MockAdapter(async (options) => {
      const sid = String(options.sessionId ?? '')
      if (!sid.startsWith('walnut-task-')) return textChunks('ok')
      nsStep++
      if (nsStep === 1) {
        return toolCallsChunks([{ id: 'ns-pt', name: 'phone_task', args: { goal: '打开微信' } }])
      }
      if (nsStep === 2) {
        const toolMsgs = options.messages.filter((m) => m.role === 'tool')
        fallbackReply = toolMsgs[0].content.map((b) => b.text).join('')
        return toolCallsChunks([{ id: 'ns-rep', name: 'task_report', args: { state: 'ready', message: 'fallback verified' } }])
      }
      return textChunks('done')
    }))

    const nsTask = ctxNoSub.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: 'phone_task 降级测试',
      originMessage: '验证不可派生子 Agent 时不崩溃',
    })
    const nsSettled = await ctxNoSub.walnut.workers.whenTaskSettled(nsTask.task.id)
    assert.equal(nsSettled.status, 'ready')
    assert.match(fallbackReply, /无法派生手机操作子 Agent/)
  } finally {
    if (ctxNoSub) await ctxNoSub.walnut.dispose()
    if (ctx) await ctx.walnut.dispose()
    if (bridge) await bridge.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('End-to-end Vision & AttachmentStore: ctx.attachments mounted by default, phone_photo_view + phone_screen(image:true) + user inline image deliver real readable bytes', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-vision-e2e-'))
  let bridge = null
  let ctx = null
  try {
    const photoJpeg = makeRealJpegWithDimensions(1280, 960, 0x77)
    const screenPng = makeRealPngWithDimensions(1080, 2400, 6)
    const inlinePng = makeRealPngWithDimensions(640, 480, 2)
    const gifSample = makeRealGifWithDimensions(320, 240)
    const webpSample = makeRealWebpWithDimensions(400, 300, true)

    const photoBase64 = photoJpeg.toString('base64')
    const screenBase64 = screenPng.toString('base64')
    const inlineBase64 = inlinePng.toString('base64')

    bridge = await createMockAndroidBridge({
      async onTool(body, helpers) {
        const seq = helpers.emitFrame(body.taskId, 0x88)
        if (body.tool === 'phone_screen') {
          return {
            ok: true,
            text: 's1 · 相册 (com.android.gallery)\n[1] 按钮 分享',
            screenId: 's1',
            appName: '相册',
            packageName: 'com.android.gallery',
            frameSeq: seq,
            imageBase64: body.args?.image ? screenBase64 : undefined,
            imageMime: body.args?.image ? 'image/png' : undefined,
          }
        }
        if (body.tool === 'phone_photo_view') {
          if (body.args?.id === '999') {
            return {
              ok: true,
              text: JSON.stringify({ id: '999', name: 'corrupt.jpg', width: 100, height: 100 }),
              imageBase64: Buffer.from('not-a-valid-image').toString('base64'),
              imageMime: 'image/jpeg',
            }
          }
          return {
            ok: true,
            text: JSON.stringify({
              id: String(body.args.id),
              name: 'IMG_REAL.jpg',
              album: 'Camera',
              width: 1280,
              height: 960,
              mime_type: 'image/jpeg',
            }),
            imageBase64: photoBase64,
            imageMime: 'image/jpeg',
          }
        }
        return { ok: true, text: `ok:${body.tool}`, frameSeq: seq }
      },
    })

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      phoneBridgeUrl: bridge.url,
      phoneBridgeToken: bridge.token,
      agentOptions: { provider: 'mock-vision', model: 'mock-vision-1' },
      workerAgentOptions: { provider: 'mock-vision', model: 'mock-vision-1' },
    })

    // 1. Verify ctx.attachments is mounted by default with full DSH 0.3.x contract
    const attachments = ctx.get('attachments')
    assert.ok(attachments, 'ctx.get("attachments") must be mounted by default in createWalnutRuntime')
    assert.ok(attachments.imageLimits && attachments.limits, 'AttachmentStore must expose imageLimits and limits')
    assert.deepEqual([...attachments.imageLimits.mediaTypes], ['image/png', 'image/jpeg', 'image/webp', 'image/gif'])

    // Verify pure-JS GIF & WebP dimension parsing + file save/stream/read/admitEncodedFile
    const savedGif = await attachments.saveImage({ data: gifSample, mediaType: 'image/gif', name: 'anim.gif' })
    assert.equal(savedGif.width, 320)
    assert.equal(savedGif.height, 240)
    assert.ok(attachments.imageHostPath(savedGif).includes(join('attachments', 'v1', 'images')))

    const savedWebp = await attachments.saveImage({ data: webpSample, mediaType: 'image/webp', name: 'sticker.webp' })
    assert.equal(savedWebp.width, 400)
    assert.equal(savedWebp.height, 300)
    const webpReq = await attachments.readImageRequest(savedWebp, {
      width: 1024,
      height: 1024,
      maxImageBytes: 4 * 1024 * 1024,
      imageTargetBytes: 2 * 1024 * 1024,
    })
    assert.equal(webpReq.hasAlpha, true)
    assert.equal(webpReq.depth, 'uchar')
    assert.equal(webpReq.space, 'srgb')
    assert.deepEqual(Buffer.from(webpReq.data), webpSample)

    // Verify verbatim file storage + streaming + admitEncodedFile + admitPromptContent
    const payloadBuf = Buffer.from('hello walnut attachment file!', 'utf8')
    const fileRef = await attachments.admitEncodedFile({
      data: payloadBuf.toString('base64'),
      name: '../nested/report.txt',
    })
    assert.equal(fileRef.name, 'report.txt')
    assert.equal(fileRef.bytes, payloadBuf.length)
    assert.ok(attachments.fileHostPath(fileRef).includes(join('attachments', 'v1', 'files')))
    const streamedChunks = []
    for await (const chunk of attachments.readFileStream(fileRef)) streamedChunks.push(Buffer.from(chunk))
    assert.deepEqual(Buffer.concat(streamedChunks), payloadBuf)

    const streamedSaved = await attachments.saveFileStream({
      name: 'streamed.bin',
      data: (async function* () {
        yield Buffer.from('part1-')
        yield Buffer.from('part2')
      })(),
    })
    assert.equal(streamedSaved.bytes, 11)

    const admittedPrompt = await attachments.admitPromptContent([
      { type: 'text', text: 'check this' },
      { type: 'image', mediaType: 'image/gif', data: gifSample.toString('base64'), name: 'g.gif' },
    ])
    assert.equal(admittedPrompt[1].type, 'image')
    assert.equal(admittedPrompt[1].attachment.attachmentId, savedGif.attachmentId)

    // 2. Capture vision-model inputs for Frontdesk (inline image) and Worker (phone_screen + phone_photo_view)
    const frontdeskUserBlocks = []
    const workerScreenToolBlocks = []
    const workerPhotoToolBlocks = []
    const workerCorruptPhotoToolBlocks = []
    const phoneEvents = []
    ctx.on('walnut/phone-state', (ev) => phoneEvents.push(JSON.stringify(ev)))

    let workerStep = 0
    ctx.llm.registerAdapter(
      ['mock-vision'],
      new MockAdapter(async (options) => {
        const sid = String(options.sessionId ?? '')
        if (!sid.startsWith('walnut-task-')) {
          const userMsg = [...options.messages].reverse().find((m) => m.role === 'user')
          if (userMsg) frontdeskUserBlocks.push(userMsg.content)
          return textChunks('已收到图片并看清内容。')
        }

        const toolMsgs = options.messages.filter((m) => m.role === 'tool')
        for (const tm of toolMsgs) {
          if (tm.toolCallId === 'v-screen' && workerScreenToolBlocks.length === 0) {
            workerScreenToolBlocks.push(tm.content)
          }
          if (tm.toolCallId === 'v-photo' && workerPhotoToolBlocks.length === 0) {
            workerPhotoToolBlocks.push(tm.content)
          }
          if (tm.toolCallId === 'v-photo-bad' && workerCorruptPhotoToolBlocks.length === 0) {
            workerCorruptPhotoToolBlocks.push(tm.content)
          }
        }

        workerStep++
        if (workerStep === 1) {
          return toolCallsChunks([{ id: 'v-screen', name: 'phone_screen', args: { image: true } }])
        }
        if (workerStep === 2) {
          return toolCallsChunks([{ id: 'v-photo', name: 'phone_photo_view', args: { id: '77', question: '确认细节' } }])
        }
        if (workerStep === 3) {
          return toolCallsChunks([{ id: 'v-photo-bad', name: 'phone_photo_view', args: { id: '999' } }])
        }
        if (workerStep === 4) {
          return toolCallsChunks([{ id: 'v-rep', name: 'task_report', args: { state: 'ready', message: '视觉联调完成' } }])
        }
        return textChunks('done')
      }, { inputModalities: ['text', 'image'] }),
    )

    // 3. Test User Chat inline image segment -> stored in ctx.attachments & delivered as real image block
    const chatTurn = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '', {
      segments: [
        { type: 'text', text: '帮我看看这张图' },
        { type: 'image', id: 'u-img-1', mimeType: 'image/png', label: '发票照片', dataBase64: inlineBase64 },
      ],
    })
    assert.equal(chatTurn.userMessage.content, '帮我看看这张图[图片: 发票照片]')
    assert.equal(chatTurn.userMessage.meta.segments.length, 2)
    assert.ok(frontdeskUserBlocks.length >= 1)
    const userImageBlock = frontdeskUserBlocks[0].find((b) => b.type === 'image')
    assert.ok(userImageBlock, 'User inline image segment must be delivered as a real DSH { type: "image", attachment } block')
    assert.equal(userImageBlock.attachment.mediaType, 'image/png')
    assert.equal(userImageBlock.attachment.width, 640)
    assert.equal(userImageBlock.attachment.height, 480)
    const inlineRead = await attachments.readImageRequest(userImageBlock.attachment, {
      width: 1024,
      height: 1024,
      maxImageBytes: 4 * 1024 * 1024,
      imageTargetBytes: 2 * 1024 * 1024,
    })
    assert.deepEqual(Buffer.from(inlineRead.data), inlinePng)
    assert.equal(inlineRead.width, 640)
    assert.equal(inlineRead.height, 480)

    // 4. Test Worker phone_screen(image: true) + phone_photo_view + corrupt image rejection
    const dispatched = ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '端到端视觉图片验证',
      originMessage: '截屏并查看相册照片 77',
      cardType: 'phone_live',
    })
    const settled = await ctx.walnut.workers.whenTaskSettled(dispatched.task.id)
    assert.equal(settled.status, 'ready')

    // 4a. phone_screen(image: true) delivered BOTH text + real image block backed by ctx.attachments
    assert.equal(workerScreenToolBlocks.length, 1)
    const screenText = workerScreenToolBlocks[0].filter((b) => b.type === 'text').map((b) => b.text).join('\n')
    assert.match(screenText, /相册/)
    const screenImgBlock = workerScreenToolBlocks[0].find((b) => b.type === 'image')
    assert.ok(screenImgBlock, 'phone_screen(image: true) must return a real { type: "image", attachment } block')
    assert.equal(screenImgBlock.attachment.mediaType, 'image/png')
    assert.equal(screenImgBlock.attachment.width, 1080)
    assert.equal(screenImgBlock.attachment.height, 2400)
    const screenRead = await attachments.readImageRequest(screenImgBlock.attachment, {
      width: 2400,
      height: 2400,
      maxImageBytes: 8 * 1024 * 1024,
      imageTargetBytes: 4 * 1024 * 1024,
    })
    assert.deepEqual(Buffer.from(screenRead.data), screenPng)
    assert.equal(screenRead.width, 1080)
    assert.equal(screenRead.height, 2400)
    // Preview cache populated AND zero base64 leaked to SSE phone.state
    const cachedFrame = await ctx.walnut.phone.liveHub.getLatestFrame(dispatched.task.id)
    assert.ok(cachedFrame && Buffer.isBuffer(cachedFrame.buffer) && cachedFrame.buffer.equals(screenPng))
    for (const serialized of phoneEvents) {
      assert.ok(!serialized.includes(screenBase64), 'SSE phone.state must NEVER leak screenshot base64')
      assert.ok(!serialized.includes(photoBase64), 'SSE phone.state must NEVER leak photo base64')
      assert.ok(!serialized.includes('imageBase64'), 'SSE phone.state must NEVER contain imageBase64')
    }

    // 4b. phone_photo_view delivered real { type: "image", attachment } backed by ctx.attachments
    assert.equal(workerPhotoToolBlocks.length, 1)
    const photoImgBlock = workerPhotoToolBlocks[0].find((b) => b.type === 'image')
    assert.ok(photoImgBlock, 'phone_photo_view must return a real { type: "image", attachment } block')
    assert.equal(photoImgBlock.attachment.mediaType, 'image/jpeg')
    assert.equal(photoImgBlock.attachment.width, 1280)
    assert.equal(photoImgBlock.attachment.height, 960)
    const photoRead = await attachments.readImageRequest(photoImgBlock.attachment, {
      width: 1280,
      height: 1280,
      maxImageBytes: 8 * 1024 * 1024,
      imageTargetBytes: 4 * 1024 * 1024,
    })
    assert.deepEqual(Buffer.from(photoRead.data), photoJpeg)
    assert.equal(photoRead.width, 1280)
    assert.equal(photoRead.height, 960)

    // 4c. Corrupt image bytes fail cleanly with structured error (zero dangling fake sha256 ref)
    assert.equal(workerCorruptPhotoToolBlocks.length, 1)
    assert.equal(workerCorruptPhotoToolBlocks[0].some((b) => b.type === 'image'), false)
    const corruptText = workerCorruptPhotoToolBlocks[0].filter((b) => b.type === 'text').map((b) => b.text).join('')
    assert.match(corruptText, /保存相册照片附件失败/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    if (bridge) await bridge.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('PhoneLiveHub surfaces concise step errors and transitions to handoff on needs_input', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-phone-sync-test-'))
  let ctx = null
  let bridge = null
  try {
    bridge = await createMockAndroidBridge({
      async onTool() {
        return {
          ok: false,
          text: '无障碍操作暂时失败：目标按钮已消失\n请刷新屏幕后重试',
          frameSeq: 3,
        }
      },
    })

    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      phoneBridgeUrl: bridge.url,
      phoneBridgeToken: bridge.token,
      agentOptions: { provider: 'mock', model: 'mock-model' },
      workerAgentOptions: { provider: 'mock', model: 'mock-model' },
    })

    ctx.llm.registerAdapter(['mock'], new MockAdapter(async (opts) => {
      const sid = String(opts.sessionId ?? '')
      if (!sid.startsWith('walnut-task-')) {
        return textChunks('已派发。')
      }
      const toolMsgs = opts.messages.filter((m) => m.role === 'tool')
      if (toolMsgs.length === 0) {
        return toolCallsChunks([{ id: 'c-err', name: 'phone_open', args: { app: '计算器' } }])
      }
      if (toolMsgs.length === 1) {
        return toolCallsChunks([{
          id: 'c-ask',
          name: 'task_report',
          args: {
            state: 'needs_input',
            message: '请点亮或确认计算器界面',
            question: '请确认计算器是否已打开',
          },
        }])
      }
      return textChunks('等待用户处理')
    }))

    const observedStates = []
    ctx.on('walnut/phone-state', (ev) => {
      observedStates.push(JSON.parse(JSON.stringify(ev.state)))
    })

    const dispatched = ctx.walnut.workers.dispatchTask({
      channelId: EVERYTHING_CHANNEL_ID,
      title: '错误提示与接管同步验证',
      originMessage: '打开计算器',
      cardType: 'phone_live',
    })

    // Worker pauses in needs_input after task_report
    const deadline = Date.now() + 5_000
    let live = null
    while (Date.now() < deadline) {
      live = ctx.walnut.phone.liveHub.getState(dispatched.task.id)
      const taskRow = ctx.walnut.store.getTask(dispatched.task.id)
      if (taskRow?.status === 'needs_input' && live?.status === 'handoff') break
      await new Promise((r) => setTimeout(r, 25))
    }

    assert.ok(observedStates.some((s) =>
      s.steps?.some((st) => st.status === 'failed' && st.summary.includes('无障碍操作暂时失败')),
    ), 'failed phone step must surface concise error summary')
    assert.equal(live?.status, 'handoff', 'needs_input task must move live card into handoff')
    assert.match(live?.handoffReason ?? '', /请确认计算器是否已打开/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    if (bridge) await bridge.close()
    rmSync(dir, { recursive: true, force: true })
  }
})
