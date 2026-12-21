import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import {
  createWalnutRuntime,
  EVERYTHING_CHANNEL_ID,
  WalnutDreamWorker,
  WalnutRollbackMonitor,
  captureChannelSnapshot,
  buildVolatileTailContext,
} from '../src/index.mjs'

class ScriptedAdapter extends LlmAdapter {
  constructor(responder) {
    super()
    this.responder = responder
  }

  async resolveModel(provider, model) {
    return { provider, id: model, name: model, context: { contextWindow: 128_000 }, defaultMaxTokens: 8_000 }
  }

  async *stream(request) {
    const chunks = await this.responder(request)
    for (const chunk of chunks) yield chunk
  }
}

function textChunks(text) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens: 10, outputTokens: 10 } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

const DAY_MS = 24 * 60 * 60 * 1000

test('相处笔记快通道：窗内更新不破前缀 KV Cache，尾部立刻生效，切新窗折回前缀', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-rapport-kv-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const { store } = ctx.walnut
    const channel = store.getChannel(EVERYTHING_CHANNEL_ID)

    // 1. 建窗快照：前缀拍死
    const snap1 = captureChannelSnapshot(store, channel)
    const prefixBefore = snap1.text
    assert.equal(snap1.rapportVersion, 0)
    const tailInitial = buildVolatileTailContext(store, channel, snap1)
    assert.match(tailInitial, /当前时间/)
    assert.doesNotMatch(tailInitial, /最新相处方式/)

    // 2. 聊天中途通过前台工具 remember_fact(scope=rapport) 立刻写入用户亲口要求
    const tool = ctx.tools.get('remember_fact')
    assert.ok(tool)
    const res = await tool.execute({ content: '以后像干物妹小埋那样用短句跟我聊', scope: 'rapport' })
    assert.equal(res.status, 'updated')
    assert.equal(res.version, 1)

    // 3. 同一热窗的前缀逐字节不动（KV Cache 零失效），但尾部立刻带出最新相处方式
    assert.equal(snap1.text, prefixBefore, '窗内前缀必须逐字节不动')
    const tail = buildVolatileTailContext(store, channel, snap1)
    assert.match(tail, /最新相处方式/)
    assert.match(tail, /干物妹小埋/)

    // 4. 自然切新窗后，最新相处笔记折进新前缀，尾部不再重复注入
    const snap2 = captureChannelSnapshot(store, channel)
    assert.equal(snap2.rapportVersion, 1)
    assert.match(snap2.text, /怎么和这个人相处/)
    assert.match(snap2.text, /干物妹小埋/)
    const tailAfterCut = buildVolatileTailContext(store, channel, snap2)
    assert.match(tailAfterCut, /当前时间/)
    assert.doesNotMatch(tailAfterCut, /最新相处方式/)
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('夜间相处磨合：基于真实多轮对话自由演化，保留用户亲口要求，变差自动回滚', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-rapport-dream-'))
  let ctx
  let rapportPromptSeen = ''
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const { store } = ctx.walnut

    // 用户先亲口定过一条底线
    store.appendUserRapportDirective('先给结论，不要长篇铺垫')

    // 白天多轮真实对话
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '讲一下什么叫幂等，别用术语' })
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'assistant', content: '幂等就是按一次电梯按钮和按十次，电梯都只来一趟。' })
    store.appendMessage({ channelId: EVERYTHING_CHANNEL_ID, role: 'user', content: '哈哈这个电梯比喻一下就秒懂了！' })

    ctx.llm.registerAdapter(['mock'], new ScriptedAdapter((req) => {
      if (req.purpose === 'rsi-dream-rapport') {
        rapportPromptSeen = (req.messages ?? []).flatMap((m) => m.content ?? []).map((b) => b.text ?? '').join('\n')
        return textChunks(JSON.stringify({
          changed: true,
          body: '用户吃生活类比，讨厌术语套娃。正例：用「按电梯按钮」讲幂等，对方秒懂且开心。',
        }))
      }
      return textChunks('{"ops":[],"conflicting_ids":[]}')
    }))

    const worker = new WalnutDreamWorker(ctx, store, {
      route: { provider: 'mock', model: 'mock-v1' },
      skillsRoot: join(dir, 'skills'),
    })
    const result = await worker.run()
    assert.equal(result.status, 'done')
    assert.match(rapportPromptSeen, /按一次电梯按钮/)

    const updated = store.getRapportNote()
    assert.match(updated.userDirectives, /先给结论，不要长篇铺垫/, '用户亲口要求绝不能被做梦覆盖')
    assert.match(updated.body, /生活类比/)
    assert.equal(updated.rsiRunId, result.runId)
    const versionAfterDream = updated.version

    // 模拟 3 天观察期负反馈明显上升 → 自动回滚相处笔记
    const finishedAt = Date.now() - 4 * DAY_MS
    store.updateRsiRun(result.runId, { status: 'done', rollbackStatus: 'pending', finishedAt })
    const at = (ms) => finishedAt + ms
    for (let i = 0; i < 8; i++) {
      store.createTask({ id: `rb-base-${i}`, channelId: EVERYTHING_CHANNEL_ID, title: `基线${i}`, status: 'ready' })
    }
    store.db.prepare(`UPDATE tasks SET updated_at = ? WHERE id LIKE 'rb-base-%'`).run(at(-2 * DAY_MS))
    for (let i = 0; i < 2; i++) store.addRsiSignal({ kind: 'correction', createdAt: at(-2 * DAY_MS) })

    for (let i = 0; i < 6; i++) {
      store.createTask({ id: `rb-cur-${i}`, channelId: EVERYTHING_CHANNEL_ID, title: `观察${i}`, status: 'ready' })
    }
    store.db.prepare(`UPDATE tasks SET updated_at = ? WHERE id LIKE 'rb-cur-%'`).run(at(DAY_MS))
    for (let i = 0; i < 6; i++) store.addRsiSignal({ kind: 'correction', createdAt: at(DAY_MS + i) })

    const monitor = new WalnutRollbackMonitor(ctx, store, { skillsRoot: join(dir, 'skills') })
    const outcomes = await monitor.maybeEvaluate({ now: Date.now() })
    assert.equal(outcomes[0].rolledBack, true)

    const rolled = store.getRapportNote()
    assert.equal(rolled.body, '', '做梦新写的相处体悟已回滚到快照')
    assert.match(rolled.userDirectives, /先给结论，不要长篇铺垫/, '用户亲口要求依然保留')
    assert.ok(rolled.version > versionAfterDream, '回滚后版本号递增，热窗尾插无感切回旧版')
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
