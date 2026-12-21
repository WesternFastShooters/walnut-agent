import { describe, it, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { createWalnutRuntime, WalnutUsageTracker, extractUsageTotalTokens, extractUsageBreakdown } from '../src/index.mjs'
import { startWalnutServer } from '../src/server.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

class MeteredTestAdapter extends LlmAdapter {
  constructor({ inputTokens = 300, outputTokens = 120, cacheReadTokens = 50 } = {}) {
    super()
    this.calls = 0
    this.inputTokens = inputTokens
    this.outputTokens = outputTokens
    this.cacheReadTokens = cacheReadTokens
  }

  async resolveModel(provider, model) {
    return {
      provider,
      id: model,
      name: model,
      context: { contextWindow: 128_000 },
      defaultMaxTokens: 4096,
    }
  }

  async *stream() {
    this.calls += 1
    yield { type: 'block-start', index: 0, blockType: 'text' }
    yield { type: 'text-delta', index: 0, text: `ok-${this.calls}` }
    yield { type: 'block-end', index: 0, block: { type: 'text', text: `ok-${this.calls}` } }
    // Emit two usage chunks to verify we do not double-count within a single request
    yield {
      type: 'usage',
      usage: { inputTokens: this.inputTokens, outputTokens: 20 },
    }
    yield {
      type: 'usage',
      usage: {
        inputTokens: this.inputTokens,
        outputTokens: this.outputTokens,
        cacheReadTokens: this.cacheReadTokens,
        totalTokens: this.inputTokens + this.outputTokens + this.cacheReadTokens,
      },
    }
    yield { type: 'finish', reason: { kind: 'stop' } }
  }
}

const tempDirs = []
function makeTempDir() {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-usage-test-'))
  tempDirs.push(dir)
  return dir
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()
    try { rmSync(dir, { recursive: true, force: true }) } catch {}
  }
})

describe('WalnutUsageTracker & real llm/stream metering', () => {
  it('extracts total tokens and component breakdown', () => {
    assert.equal(extractUsageTotalTokens({ inputTokens: 100, outputTokens: 50 }), 150)
    assert.equal(extractUsageTotalTokens({ inputTokens: 100, outputTokens: 50, cacheReadTokens: 25 }), 175)
    assert.equal(extractUsageTotalTokens({ inputTokens: 100, outputTokens: 50, totalTokens: 200 }), 200)
    assert.deepEqual(
      extractUsageBreakdown({ inputTokens: 100, outputTokens: 50, cacheReadTokens: 25, cacheWriteTokens: 10 }),
      { totalTokens: 185, inputTokens: 100, outputTokens: 50, cacheReadTokens: 25, cacheWriteTokens: 10 },
    )
  })

  it('persists real LLM usage breakdown & context window to applink-usage.json without blocking repeated calls', async () => {
    const dataDir = makeTempDir()
    const ctx = await createWalnutRuntime({
      dataDir,
      dbPath: join(dataDir, 'walnut.db'),
      sessionsDir: join(dataDir, 'sessions'),
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      rsi: false,
      agentOptions: { provider: 'test-metered', model: 'deepseek-chat' },
      workerAgentOptions: { provider: 'test-metered', model: 'deepseek-chat' },
    })

    const adapter = new MeteredTestAdapter({ inputTokens: 4000, outputTokens: 4000, cacheReadTokens: 2000 })
    ctx.llm.registerAdapter(['test-metered'], adapter)

    try {
      const chunks1 = []
      for await (const ch of ctx.llm.stream({
        provider: 'test-metered',
        model: 'deepseek-chat',
        messages: [{ role: 'user', content: [{ type: 'text', text: 'hello' }] }],
      })) {
        chunks1.push(ch)
      }
      assert.equal(adapter.calls, 1)

      const snap1 = ctx.walnut.usage.read()
      assert.equal(snap1.tokensUsed, 10_000)
      assert.equal(snap1.callsUsed, 1)
      assert.equal(snap1.inputTokens, 4000)
      assert.equal(snap1.outputTokens, 4000)
      assert.equal(snap1.cacheReadTokens, 2000)
      assert.equal(snap1.cacheWriteTokens, 0)
      assert.equal(snap1.lastContextTokens, 10_000)
      assert.equal(snap1.contextWindow, 128_000)

      // Verify on-disk applink-usage.json matches Android AppLinkUsageStore format
      const disk = JSON.parse(readFileSync(join(dataDir, 'applink-usage.json'), 'utf8'))
      assert.equal(disk.tokens, 10_000)
      assert.equal(disk.calls, 1)
      assert.equal(disk.inputTokens, 4000)
      assert.equal(disk.outputTokens, 4000)
      assert.equal(disk.cacheReadTokens, 2000)
      assert.equal(disk.lastContextTokens, 10_000)
      assert.equal(disk.contextWindow, 128_000)
      assert.equal(disk.date, snap1.date)

      // Repeated high-token calls must NEVER be blocked
      for (let i = 0; i < 2; i++) {
        for await (const ch of ctx.llm.stream({
          provider: 'test-metered',
          model: 'deepseek-chat',
          messages: [{ role: 'user', content: [{ type: 'text', text: `unbounded-${i}` }] }],
        })) {
          void ch
        }
      }
      assert.equal(adapter.calls, 3)
      const snap2 = ctx.walnut.usage.read()
      assert.equal(snap2.tokensUsed, 30_000)
      assert.equal(snap2.callsUsed, 3)
      assert.equal(snap2.inputTokens, 12_000)
      assert.equal(snap2.outputTokens, 12_000)
      assert.equal(snap2.cacheReadTokens, 6_000)
    } finally {
      await ctx.walnut.dispose()
    }
  })

  it('exposes GET /api/usage on HTTP server', async () => {
    const dataDir = makeTempDir()
    const handle = await startWalnutServer(withMockLlmServerOptions({
      port: 0,
      dataDir,
      dbPath: join(dataDir, 'walnut.db'),
      sessionsDir: join(dataDir, 'sessions'),
      autoOrganizeSummaries: false,
      seedIfEmpty: false,
    }))

    try {
      const r0 = await fetch(`${handle.url}/api/usage`).then((r) => r.json())
      assert.equal(r0.usage.tokensUsed, 0)
      assert.equal(r0.usage.callsUsed, 0)

      // Trigger one real agent turn through /api/channels/everything/messages
      await fetch(`${handle.url}/api/channels/everything/messages`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ text: '你好，测试真实用量统计' }),
      })

      // Wait briefly for the async turn to complete
      let r1 = null
      for (let i = 0; i < 40; i++) {
        r1 = await fetch(`${handle.url}/api/usage`).then((r) => r.json())
        if (r1.usage.callsUsed > 0) break
        await new Promise((r) => setTimeout(r, 100))
      }
      assert.ok(r1.usage.callsUsed >= 1)
      assert.ok(r1.usage.tokensUsed > 0)
      assert.equal(typeof r1.usage.inputTokens, 'number')
      assert.equal(typeof r1.usage.outputTokens, 'number')
      assert.equal(typeof r1.usage.cacheReadTokens, 'number')
      assert.equal(typeof r1.usage.lastContextTokens, 'number')
      assert.equal(typeof r1.usage.contextWindow, 'number')
    } finally {
      await handle.close()
    }
  })

  it('auto-resets usage when local date advances', () => {
    const dataDir = makeTempDir()
    let currentDay = new Date(2026, 11, 14, 10, 0, 0)
    const tracker = new WalnutUsageTracker({ dataDir, now: () => currentDay })
    tracker.record(1234, 2)
    assert.equal(tracker.read().tokensUsed, 1234)
    assert.equal(tracker.read().callsUsed, 2)

    tracker.record({
      totalTokens: 500,
      inputTokens: 200,
      outputTokens: 100,
      cacheReadTokens: 200,
      contextTokens: 500,
      contextWindow: 128_000,
    })
    assert.equal(tracker.read().inputTokens, 200)
    assert.equal(tracker.read().lastContextTokens, 500)

    currentDay = new Date(2026, 11, 15, 0, 1, 0)
    const nextSnap = tracker.read()
    assert.equal(nextSnap.tokensUsed, 0)
    assert.equal(nextSnap.callsUsed, 0)
    assert.equal(nextSnap.inputTokens, 0)
    assert.equal(nextSnap.outputTokens, 0)
    assert.equal(nextSnap.cacheReadTokens, 0)
    assert.equal(nextSnap.lastContextTokens, 0)
  })
})
