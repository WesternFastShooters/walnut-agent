import test from 'node:test'
import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { PietoStore } from '../src/store/pieto-store.mjs'
import { PietoTraceRecorder } from '../src/plugins/trace-recorder.mjs'
import { startPietoServer } from '../src/server.mjs'

function createFakeCtx() {
  const emitter = new EventEmitter()
  return {
    on(event, listener) {
      emitter.on(event, listener)
      return () => emitter.off(event, listener)
    },
    emit(event, ...args) {
      emitter.emit(event, ...args)
    },
  }
}

test('trace-recorder links frontdesk -> worker -> phone_intent and flags unverified completion', () => {
  const store = new PietoStore(':memory:')
  const ctx = createFakeCtx()
  const recorder = new PietoTraceRecorder(ctx, store).start()

  // 1. 受理 Agent 收到用户消息并派单
  ctx.emit('session/event', { id: 'pieto-ch-everything' }, {
    type: 'user/message',
    seq: 1,
    data: { content: [{ type: 'text', text: '帮我订一个晚上22点的闹钟' }] },
  })
  ctx.emit('session/event', { id: 'pieto-ch-everything' }, { type: 'turn/start', seq: 2 })
  ctx.emit('session/event', { id: 'pieto-ch-everything' }, {
    type: 'tool/call',
    seq: 3,
    data: { callId: 'c-dispatch', name: 'task_dispatch', input: { title: '设置今晚22点闹钟' } },
  })
  recorder.bindTaskToTrace('task-alarm-1', '', { channelId: 'everything', title: '设置今晚22点闹钟' })
  ctx.emit('session/event', { id: 'pieto-ch-everything' }, {
    type: 'tool/result',
    seq: 4,
    data: { callId: 'c-dispatch', name: 'task_dispatch', output: { ok: true, taskId: 'task-alarm-1' } },
  })
  ctx.emit('session/event', { id: 'pieto-ch-everything' }, {
    type: 'turn/end',
    seq: 5,
    data: { reason: { kind: 'stop' } },
  })

  // 2. Worker 执行 phone_intent（返回已尝试）+ phone_screen 失败
  const traceId = recorder.getActiveTraceId({ taskId: 'task-alarm-1' })
  assert.ok(traceId, 'worker should inherit frontdesk traceId')

  ctx.emit('session/event', { id: 'pieto-task-task-alarm-1' }, { type: 'turn/start', seq: 1 })
  recorder.recordBridgeSpan({
    traceId,
    taskId: 'task-alarm-1',
    callId: 'c-intent',
    actor: 'phone',
    kind: 'phone_bridge',
    name: 'phone_intent',
    status: 'dispatched_unverified',
    errorCode: 'UNVERIFIED_DISPATCH',
    outputSummary: '已尝试设置闹钟',
    evidence: { canonicalTool: 'intent', verification: 'dispatched_unverified', packageName: 'com.android.deskclock' },
  })
  recorder.recordBridgeSpan({
    traceId,
    taskId: 'task-alarm-1',
    callId: 'c-screen',
    actor: 'phone',
    kind: 'phone_bridge',
    name: 'phone_screen',
    status: 'error',
    errorCode: 'PHONE_TOOL_ERROR',
    errorMessage: '本机后台虚拟屏助手未启动',
  })

  // 3. 任务汇报 ready -> 自动检出 unverified_completion 假完成异常
  ctx.emit('pieto/task-updated', {
    task: {
      id: 'task-alarm-1',
      channelId: 'everything',
      title: '设置今晚22点闹钟',
      status: 'ready',
      summary: '已为你设好今晚22:00的闹钟',
    },
  })

  const full = store.getTrace(traceId)
  assert.ok(full)
  assert.equal(full.taskId, 'task-alarm-1')
  assert.equal(full.hasAnomaly, true)
  assert.equal(full.hasError, true)
  const anomalySpan = full.spans.find((s) => s.kind === 'anomaly' && s.name === 'unverified_completion')
  assert.ok(anomalySpan, 'should record unverified_completion anomaly span')
  assert.match(anomalySpan.errorMessage, /phone_intent/)

  // 4. 验证主屏瞬闪监控（main_screen_flash）自动入账异常 span
  recorder.recordBridgeSpan({
    traceId,
    taskId: 'task-alarm-1',
    callId: 'c-flash',
    actor: 'phone',
    kind: 'phone_bridge',
    name: 'phone_intent',
    status: 'verified',
    evidence: {
      mainScreenFlash: {
        beforeTop: 'ai.pieto.app/.MainActivity',
        afterTop: 'ai.pieto.app/.MainActivity',
        flashed: true,
        flashedComponent: 'com.android.deskclock/.DeskClockTabActivity',
        flashDurationMs: 180,
        returnedToOrigin: true,
      },
    },
  })
  const fullWithFlash = store.getTrace(traceId)
  const flashSpan = fullWithFlash.spans.find((s) => s.kind === 'anomaly' && s.name === 'main_screen_flash')
  assert.ok(flashSpan, 'should record main_screen_flash anomaly span')
  assert.match(flashSpan.errorMessage, /com\.android\.deskclock/)
  assert.match(flashSpan.errorMessage, /180ms/)

  recorder.dispose()
})

test('server exposes /api/traces, /api/traces/anomalies and /api/traces/client-error', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'pieto-trace-srv-'))
  const srv = await startPietoServer({
    port: 0,
    dataDir: dir,
    allowUnauthenticated: true,
    autoOrganizeSummaries: false,
    rsi: { enabled: false },
    connectors: { memoryOnly: true },
  })
  try {
    const postRes = await fetch(`${srv.url}/api/traces/client-error`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        actor: 'android',
        name: 'ui_render_error',
        errorCode: 'UI_CRASH',
        errorMessage: '测试前端错误上报',
      }),
    })
    assert.equal(postRes.status, 201)
    const postJson = await postRes.json()
    assert.ok(postJson.traceId)

    const anomRes = await fetch(`${srv.url}/api/traces/anomalies`)
    assert.equal(anomRes.status, 200)
    const anomJson = await anomRes.json()
    assert.ok(anomJson.traces.some((t) => t.traceId === postJson.traceId))

    const detailRes = await fetch(`${srv.url}/api/traces/${encodeURIComponent(postJson.traceId)}`)
    assert.equal(detailRes.status, 200)
    const detailJson = await detailRes.json()
    assert.equal(detailJson.trace.traceId, postJson.traceId)
    assert.equal(detailJson.trace.spans[0].errorCode, 'UI_CRASH')
  } finally {
    await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})
