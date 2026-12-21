import test from 'node:test'
import assert from 'node:assert/strict'
import { WalnutStore } from '../src/store/walnut-store.mjs'

test('repairDispatchedTaskBindings moves social_dispatch cards onto the adjacent tool_followup bubble', () => {
  const store = new WalnutStore(':memory:')
  const channelId = 'everything'
  const t0 = 1_700_000_000_000

  const unrelated = store.appendMessage({
    channelId, role: 'assistant', content: '无关的主动提词', createdAt: t0,
    meta: { agentKind: 'ambient.cue', triggerReason: 'proactive' },
  })
  const laterProactive = store.appendMessage({
    channelId, role: 'assistant', content: '后来的主动提词', createdAt: t0 + 30_000,
    meta: { agentKind: 'ambient.cue', triggerReason: 'proactive' },
  })
  const followup = store.appendMessage({
    channelId, role: 'assistant', content: '我已经让后台去查', createdAt: t0 + 10_500,
    meta: { agentKind: 'ambient.cue', triggerReason: 'tool_followup' },
  })

  store.createTask({
    id: 'task-social-1', channelId, title: '查资料', cardType: 'social_dispatch', status: 'working',
  })
  store.db.prepare('UPDATE tasks SET created_at = ? WHERE id = ?').run(t0 + 10_000, 'task-social-1')
  // 旧版本把卡片错误挂在了任务创建之前的无关气泡上，另一个后来的气泡也重复挂了同一任务。
  store.updateMessageMeta(unrelated.id, { dispatchedTaskId: 'task-social-1', dispatchedTaskTitle: '查资料' })
  store.updateMessageMeta(laterProactive.id, { dispatchedTaskId: 'task-social-1', dispatchedTaskTitle: '查资料' })

  const result = store.repairDispatchedTaskBindings()
  assert.equal(result.cleared, 2)
  assert.equal(result.assigned, 1)

  const messages = store.listMessages(channelId, { limit: 10 })
  const byId = new Map(messages.map((m) => [m.id, m]))
  assert.equal(byId.get(unrelated.id).meta.dispatchedTaskId, undefined)
  assert.equal(byId.get(laterProactive.id).meta.dispatchedTaskId, undefined)
  assert.equal(byId.get(followup.id).meta.dispatchedTaskId, 'task-social-1')
  assert.equal(byId.get(followup.id).meta.dispatchedTaskTitle, '查资料')
  store.db.close()
})

test('repairDispatchedTaskBindings keeps valid non-social bindings untouched', () => {
  const store = new WalnutStore(':memory:')
  const channelId = 'everything'
  const t0 = 1_700_000_000_000

  const user = store.appendMessage({ channelId, role: 'user', content: '帮我查一下', createdAt: t0 })
  const reply = store.appendMessage({
    channelId, role: 'assistant', content: '正在帮你查', createdAt: t0 + 800, meta: { dshMessageId: 'm-1' },
  })
  store.createTask({
    id: 'task-normal-1', channelId, title: '普通任务', originMessageId: user.id, status: 'working',
  })
  store.db.prepare('UPDATE tasks SET created_at = ? WHERE id = ?').run(t0 + 1000, 'task-normal-1')
  store.updateMessageMeta(reply.id, { dispatchedTaskId: 'task-normal-1', dispatchedTaskTitle: '普通任务' })

  const result = store.repairDispatchedTaskBindings()
  assert.equal(result.cleared, 0)
  assert.equal(result.assigned, 0)
  assert.equal(store.getMessageById(reply.id).meta.dispatchedTaskId, 'task-normal-1')
  store.db.close()
})
