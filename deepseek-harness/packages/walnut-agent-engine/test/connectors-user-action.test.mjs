import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { Context } from '@deepseek-ai/cordis'
import { startWalnutServer } from '../src/server.mjs'
import {
  ConnectorCatalog,
  WalnutAuthHub,
} from '../src/plugins/connectors/index.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

function buildTestCatalog() {
  return new ConnectorCatalog({
    catalog: {
      schemaVersion: 1,
      revokedVersions: {},
      apps: [
        {
          id: 'demo-drive',
          displayName: { zh: 'Google Drive', 'zh-Hant': 'Google Drive', en: 'Google Drive' },
          aliases: ['google-drive', 'demo-drive', 'drive'],
          summary: { zh: '云盘文件查看' },
          channel: 'C',
          setup: { allowedHosts: ['console.example.com'] },
          fallback: 'web_search',
        },
      ],
    },
  })
}

test('WalnutAuthHub user-action cards: whitelist, merge, skip, expiry and completion', async () => {
  const ctx = new Context()
  const catalog = buildTestCatalog()
  const hub = new WalnutAuthHub(ctx, catalog, { timeoutMs: 5000, userActionTimeoutMs: 120 })
  const events = []
  ctx.on('walnut/connect-updated', (e) => events.push(e))

  try {
    // 1. Disallowed host -> rejected, no card emitted
    const bad = hub.requestUserAction({
      appId: 'google-drive',
      taskId: 't-bad',
      channelId: 'everything',
      purpose: '看文件',
      instruction: '去控制台配置',
      url: 'https://evil-phish.example/steal',
    })
    assert.equal(bad.ok, false)
    assert.equal(bad.reason, 'disallowed_action_url')
    assert.equal(events.length, 0)

    // 2. Allowed host -> card emitted with user-action fields and listed as pending
    const created = hub.requestUserAction({
      appId: 'google-drive',
      taskId: 't-1',
      channelId: 'everything',
      purpose: '需要连上你的 Google Drive 才能查看文件',
      instruction: '1. 打开控制台\n2. 创建 OAuth 客户端',
      url: 'https://console.example.com/apis/credentials',
    })
    assert.equal(created.ok, true)
    assert.equal(created.card.kind, 'user-action')
    assert.equal(created.card.appId, 'demo-drive')
    assert.equal(created.card.status, 'pending')
    assert.equal(created.card.actionLabel, '去配置')
    assert.equal(created.card.url, 'https://console.example.com/apis/credentials')
    assert.equal(hub.listPending().length, 1)
    assert.equal(events.length, 1)
    assert.equal(events[0].action, 'requested')

    // 3. Same task + app again -> update the same card in place rather than stacking cards
    const updated = hub.requestUserAction({
      appId: 'demo-drive',
      taskId: 't-1',
      channelId: 'everything',
      purpose: '更新后的用途',
      instruction: '更新后的步骤',
      url: 'https://console.example.com/apis/credentials',
      title: '需要你帮忙配 Google Drive',
    })
    assert.equal(updated.ok, true)
    assert.equal(updated.card.id, created.card.id)
    assert.equal(hub.listPending().length, 1)
    assert.equal(events.filter((e) => e.action === 'requested').length, 2)

    // 4. Complete -> connected + resolved event
    const done = hub.completeUserAction(created.card.id, { taskId: 't-1' })
    assert.equal(done.ok, true)
    assert.equal(done.card.status, 'connected')
    assert.equal(hub.listPending().length, 0)
    assert.ok(events.some((e) => e.action === 'resolved' && e.card.id === created.card.id && e.card.status === 'connected'))

    // 5. Skip in task -> cancelled; same task+app no longer prompts
    const second = hub.requestUserAction({
      appId: 'demo-drive',
      taskId: 't-2',
      purpose: '看文件',
      instruction: '去配置',
      url: 'https://console.example.com/apis/credentials',
    })
    assert.equal(second.ok, true)
    const skipped = await hub.respond(second.card.id, { action: 'skip' })
    assert.equal(skipped.status, 'cancelled')
    const again = hub.requestUserAction({
      appId: 'demo-drive',
      taskId: 't-2',
      purpose: '看文件',
      instruction: '去配置',
      url: 'https://console.example.com/apis/credentials',
    })
    assert.equal(again.ok, false)
    assert.equal(again.reason, 'skipped_in_task')

    // 6. Expiry emits an expired resolved card
    const third = hub.requestUserAction({
      appId: 'demo-drive',
      taskId: 't-3',
      purpose: '看文件',
      instruction: '去配置',
      url: 'https://console.example.com/apis/credentials',
    })
    assert.equal(third.ok, true)
    await new Promise((r) => setTimeout(r, 200))
    assert.ok(events.some((e) => e.action === 'resolved' && e.card.id === third.card.id && e.card.status === 'expired'))
    assert.equal(hub.listPending().length, 0)
  } finally {
    hub.dispose()
    await ctx.fiber.dispose()
  }
})

test('Phase 2 E2E: user-action card loop — Agent shows card, user replies 好了, Agent verifies, card completes, task resumes', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-user-step-e2e-'))
  let srv = null
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      dbPath: ':memory:',
      sessionsDir: join(dir, 'sessions'),
      allowUnauthenticated: true,
      enableRsi: false,
      connectors: {
        catalog: buildTestCatalog(),
        memoryOnly: true,
      },
    }))

    const connectEvents = []
    srv.ctx.on('walnut/connect-updated', (e) => connectEvents.push(e))
    const workers = srv.ctx.walnut.workers

    const { task } = workers.dispatchTask({
      channelId: 'everything',
      title: '查看 Google Drive 文件',
      originMessage: '[E2E_USER_STEP] 帮我看看 Google Drive 里有什么文件',
      delivery: 'chat',
    })

    // 1. Worker stops at needs_input after showing the user-action card
    const waiting = await workers.whenTaskSettled(task.id)
    assert.equal(waiting.status, 'needs_input')

    const requested = connectEvents.find((e) => e.action === 'requested')?.card
    assert.ok(requested, 'Expected a connect.requested event for the user-action card')
    assert.equal(requested.kind, 'user-action')
    assert.equal(requested.appId, 'demo-drive')
    assert.equal(requested.taskId, task.id)
    assert.equal(requested.channelId, 'everything')
    assert.equal(requested.status, 'pending')
    assert.equal(requested.url, 'https://console.example.com/apis/credentials')
    assert.match(requested.instruction, /Google Cloud/)
    assert.match(requested.purpose, /Google Drive/)

    // 2. Pending endpoint exposes the card to the client
    const pendingRes = await fetch(`${srv.url}/api/connect/pending`).then((r) => r.json())
    assert.equal(pendingRes.connects.length, 1)
    assert.equal(pendingRes.connects[0].id, requested.id)
    assert.equal(pendingRes.connects[0].kind, 'user-action')
    assert.equal(pendingRes.connects[0].instruction, requested.instruction)

    // A disallowed URL through the hub is still rejected at runtime
    const badUrl = srv.ctx.walnut.connectors.authHub.requestUserAction({
      appId: 'demo-drive',
      taskId: 'other-task',
      purpose: 'x',
      instruction: 'y',
      url: 'https://evil.example/credentials',
    })
    assert.equal(badUrl.ok, false)
    assert.equal(badUrl.reason, 'disallowed_action_url')

    // 3. User replies in chat / Todo: "好了" wakes the same Worker session
    const reply = workers.replyToTask(task.id, '好了')
    const done = await reply.done
    assert.equal(done.status, 'ready')
    assert.match(done.latestReport, /复查通过/)

    // 4. Agent confirmed the card after verification -> card resolved as connected and removed from pending
    const resolved = connectEvents.find((e) => e.action === 'resolved' && e.card.id === requested.id)?.card
    assert.ok(resolved, 'Expected connect.resolved event for the user-action card')
    assert.equal(resolved.status, 'connected')
    assert.equal(resolved.kind, 'user-action')
    const pendingAfter = await fetch(`${srv.url}/api/connect/pending`).then((r) => r.json())
    assert.equal(pendingAfter.connects.length, 0)
  } finally {
    if (srv) await srv.close?.()
    rmSync(dir, { recursive: true, force: true })
  }
})
