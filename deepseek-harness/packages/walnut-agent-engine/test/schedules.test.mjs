import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { startWalnutServer } from '../src/server.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

test('Walnut Schedules: CRUD, pause/resume, run-now wakes channel agent and persists reply to channel messages', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-schedule-test-'))
  let srv
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      dataDir: dir,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
    }))

    // 1. Schedules endpoint returns an empty list initially
    const list0 = await fetch(`${srv.url}/api/schedules`).then((r) => r.json())
    assert.deepEqual(list0.schedules, [])

    // 2. Create a recurring daily reminder targeting new_once (requires sessionController)
    const created = await srv.ctx.walnut.schedules.create({
      title: '每天吃药提醒',
      prompt: '提醒用户按时吃维生素 D',
      timing: { kind: 'daily', daily: { time: '09:00:00', time_zone: 'Asia/Shanghai' } },
      target: { kind: 'new_once' },
    })
    assert.equal(created.title, '每天吃药提醒')
    assert.equal(created.status, 'active')
    assert.equal(created.channelId, 'everything')

    // 3. List via REST
    const list1 = await fetch(`${srv.url}/api/schedules`).then((r) => r.json())
    assert.equal(list1.schedules.length, 1)
    assert.equal(list1.schedules[0].id, created.id)
    assert.equal(list1.schedules[0].channelId, 'everything')


    // 4. Pause & Resume via REST
    const pausedRes = await fetch(`${srv.url}/api/schedules/${encodeURIComponent(created.id)}/pause`, {
      method: 'POST',
    })
    assert.equal(pausedRes.status, 200)
    const paused = await pausedRes.json()
    assert.equal(paused.schedule.status, 'paused')

    const resumedRes = await fetch(`${srv.url}/api/schedules/${encodeURIComponent(created.id)}/resume`, {
      method: 'POST',
    })
    assert.equal(resumedRes.status, 200)
    const resumed = await resumedRes.json()
    assert.equal(resumed.schedule.status, 'active')

    // 5. Patch title via REST
    const patchedRes = await fetch(`${srv.url}/api/schedules/${encodeURIComponent(created.id)}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title: '每天早上吃药提醒' }),
    })
    assert.equal(patchedRes.status, 200)
    const patched = await patchedRes.json()
    assert.equal(patched.schedule.title, '每天早上吃药提醒')

    // 6. Run immediately -> must wake channel agent and deliver assistant reply to channel messages
    const runRes = await fetch(`${srv.url}/api/schedules/${encodeURIComponent(created.id)}/run`, {
      method: 'POST',
    })
    assert.equal(runRes.status, 200)
    const runBody = await runRes.json()
    assert.ok(runBody.schedule.lastDelivery?.deliveredAt, 'lastDelivery should be recorded after run')

    // Wait briefly for channel agent turn to persist assistant message
    let msgs = []
    for (let i = 0; i < 40; i++) {
      await new Promise((r) => setTimeout(r, 50))
      msgs = (await fetch(`${srv.url}/api/channels/everything/messages`).then((r) => r.json())).messages
      if (msgs.some((m) => m.role === 'assistant')) break
    }
    assert.ok(msgs.some((m) => m.role === 'assistant'), 'scheduled run should persist an assistant reply into channel messages')

    // 7. History endpoint returns delivery record
    const histRes = await fetch(`${srv.url}/api/schedules/${encodeURIComponent(created.id)}/history?limit=10`)
    assert.equal(histRes.status, 200)
    const hist = await histRes.json()
    assert.ok(Array.isArray(hist.records) && hist.records.length >= 1)

    // 8. Delete via REST
    const delRes = await fetch(`${srv.url}/api/schedules/${encodeURIComponent(created.id)}`, {
      method: 'DELETE',
    })
    assert.equal(delRes.status, 200)
    const delBody = await delRes.json()
    assert.equal(delBody.deleted, true)

    const listAfter = await fetch(`${srv.url}/api/schedules`).then((r) => r.json())
    assert.equal(listAfter.schedules.length, 0)
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})
