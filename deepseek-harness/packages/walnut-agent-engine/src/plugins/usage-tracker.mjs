import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'

/** Local calendar date YYYY-MM-DD (matches Android LocalDate.now()). */
export function localDateKey(now = new Date()) {
  const y = now.getFullYear()
  const m = String(now.getMonth() + 1).padStart(2, '0')
  const d = String(now.getDate()).padStart(2, '0')
  return `${y}-${m}-${d}`
}

function atomicWriteJson(filePath, obj) {
  mkdirSync(dirname(filePath), { recursive: true })
  const tmpPath = `${filePath}.${process.pid}.${Date.now()}.tmp`
  writeFileSync(tmpPath, JSON.stringify(obj), 'utf8')
  try {
    renameSync(tmpPath, filePath)
  } catch {
    writeFileSync(filePath, JSON.stringify(obj), 'utf8')
  }
}

function readJsonSafe(filePath) {
  if (!existsSync(filePath)) return null
  try {
    return JSON.parse(readFileSync(filePath, 'utf8'))
  } catch {
    return null
  }
}

/** Extract total billed tokens from a single DSH StreamChunk usage payload. */
export function extractUsageTotalTokens(usage) {
  if (!usage || typeof usage !== 'object') return 0
  const explicitTotal = Number(usage.totalTokens)
  if (Number.isFinite(explicitTotal) && explicitTotal > 0) {
    return Math.trunc(explicitTotal)
  }
  const input = Math.max(0, Number(usage.inputTokens) || 0)
  const output = Math.max(0, Number(usage.outputTokens) || 0)
  const cacheRead = Math.max(0, Number(usage.cacheReadTokens) || 0)
  const cacheWrite = Math.max(0, Number(usage.cacheWriteTokens) || 0)
  return Math.trunc(input + output + cacheRead + cacheWrite)
}

/** Extract detailed token breakdown from a single DSH StreamChunk usage payload. */
export function extractUsageBreakdown(usage) {
  if (!usage || typeof usage !== 'object') {
    return { totalTokens: 0, inputTokens: 0, outputTokens: 0, cacheReadTokens: 0, cacheWriteTokens: 0 }
  }
  const inputTokens = Math.max(0, Math.trunc(Number(usage.inputTokens) || 0))
  const outputTokens = Math.max(0, Math.trunc(Number(usage.outputTokens) || 0))
  const cacheReadTokens = Math.max(0, Math.trunc(Number(usage.cacheReadTokens) || 0))
  const cacheWriteTokens = Math.max(0, Math.trunc(Number(usage.cacheWriteTokens) || 0))
  return {
    totalTokens: extractUsageTotalTokens(usage),
    inputTokens,
    outputTokens,
    cacheReadTokens,
    cacheWriteTokens,
  }
}

function emptyUsageState(date) {
  return {
    date,
    tokens: 0,
    calls: 0,
    inputTokens: 0,
    outputTokens: 0,
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    lastContextTokens: 0,
    contextWindow: 0,
  }
}

function nonNegInt(val) {
  return Math.max(0, Math.trunc(Number(val) || 0))
}

function toSnapshot(state) {
  return {
    date: state.date,
    tokensUsed: state.tokens,
    callsUsed: state.calls,
    inputTokens: state.inputTokens,
    outputTokens: state.outputTokens,
    cacheReadTokens: state.cacheReadTokens,
    cacheWriteTokens: state.cacheWriteTokens,
    lastContextTokens: state.lastContextTokens,
    contextWindow: state.contextWindow,
  }
}

/**
 * 真实的每日 Agent 用量账本：
 * - 读写 `dataDir/applink-usage.json`（与 Android 端 WalnutAppLinkStore 共享同一文件与 schema）
 * - 统计每日真实 Token（含输入/输出/缓存明细）、请求次数与最近一次上下文占用（按本地自然日自动清零），不做限额拦截
 */
export class WalnutUsageTracker {
  constructor(options = {}) {
    const dataDir = options.dataDir ? resolve(options.dataDir) : null
    this.memoryOnly = options.memoryOnly === true || !dataDir
    this.usageFile = this.memoryOnly ? null : resolve(dataDir, 'applink-usage.json')
    this.nowFn = typeof options.now === 'function' ? options.now : () => new Date()
    this.memState = emptyUsageState(localDateKey(this.nowFn()))
  }

  read(today = localDateKey(this.nowFn())) {
    if (this.memoryOnly || !this.usageFile) {
      if (this.memState.date !== today) {
        this.memState = emptyUsageState(today)
      }
      return toSnapshot(this.memState)
    }
    const raw = readJsonSafe(this.usageFile)
    if (raw && raw.date === today) {
      this.memState = {
        date: today,
        tokens: nonNegInt(raw.tokens),
        calls: nonNegInt(raw.calls),
        inputTokens: nonNegInt(raw.inputTokens),
        outputTokens: nonNegInt(raw.outputTokens),
        cacheReadTokens: nonNegInt(raw.cacheReadTokens),
        cacheWriteTokens: nonNegInt(raw.cacheWriteTokens),
        lastContextTokens: nonNegInt(raw.lastContextTokens),
        contextWindow: nonNegInt(raw.contextWindow),
      }
      return toSnapshot(this.memState)
    }
    this.memState = emptyUsageState(today)
    return toSnapshot(this.memState)
  }

  record(tokensOrBreakdown, callsDelta = 1, today = localDateKey(this.nowFn())) {
    const current = this.read(today)
    const payload = typeof tokensOrBreakdown === 'object' && tokensOrBreakdown !== null
      ? tokensOrBreakdown
      : { totalTokens: tokensOrBreakdown }
    const addTokens = nonNegInt(payload.totalTokens)
    const addCalls = nonNegInt(callsDelta)
    const addInput = nonNegInt(payload.inputTokens)
    const addOutput = nonNegInt(payload.outputTokens)
    const addCacheRead = nonNegInt(payload.cacheReadTokens)
    const addCacheWrite = nonNegInt(payload.cacheWriteTokens)
    const nextContextTokens = nonNegInt(payload.contextTokens)
    const nextContextWindow = nonNegInt(payload.contextWindow)

    const nextState = {
      date: today,
      tokens: current.tokensUsed + addTokens,
      calls: current.callsUsed + addCalls,
      inputTokens: current.inputTokens + addInput,
      outputTokens: current.outputTokens + addOutput,
      cacheReadTokens: current.cacheReadTokens + addCacheRead,
      cacheWriteTokens: current.cacheWriteTokens + addCacheWrite,
      lastContextTokens: nextContextTokens > 0 ? nextContextTokens : current.lastContextTokens,
      contextWindow: nextContextWindow > 0 ? nextContextWindow : current.contextWindow,
    }
    this.memState = nextState
    if (!this.memoryOnly && this.usageFile) {
      atomicWriteJson(this.usageFile, nextState)
    }
    return toSnapshot(nextState)
  }
}

/**
 * 将 WalnutUsageTracker 挂载到 DSH `llm/stream` waterfall，仅统计真实 Token 明细、请求次数与上下文占用，不做限额拦截。
 */
export function attachUsageGuard(ctx, tracker) {
  return ctx.on('llm/stream', (options, next) => {
    const inner = next()
    return (async function* meteredStream() {
      let bestBreakdown = { totalTokens: 0, inputTokens: 0, outputTokens: 0, cacheReadTokens: 0, cacheWriteTokens: 0 }
      let finishedNormally = false
      let sawUsage = false
      try {
        for await (const chunk of inner) {
          if (chunk?.type === 'usage' && chunk.usage) {
            sawUsage = true
            const breakdown = extractUsageBreakdown(chunk.usage)
            if (breakdown.totalTokens >= bestBreakdown.totalTokens) {
              bestBreakdown = breakdown
            }
          } else if (chunk?.type === 'finish') {
            const kind = chunk.reason?.kind
            if (kind && kind !== 'error') {
              finishedNormally = true
            }
          }
          yield chunk
        }
      } finally {
        if (sawUsage || finishedNormally) {
          let contextWindow = 0
          try {
            if (options?.provider && options?.model && typeof ctx.llm?.resolveModelInfo === 'function') {
              const info = await ctx.llm.resolveModelInfo(options.provider, options.model)
              contextWindow = nonNegInt(info?.context?.contextWindow)
            }
          } catch {
            contextWindow = 0
          }
          const contextTokens = (
            bestBreakdown.inputTokens +
            bestBreakdown.cacheReadTokens +
            bestBreakdown.cacheWriteTokens +
            bestBreakdown.outputTokens
          ) || bestBreakdown.totalTokens
          try {
            const snapshot = tracker.record({
              ...bestBreakdown,
              contextTokens,
              contextWindow,
            }, 1)
            ctx.emit('walnut/usage-updated', { usage: snapshot })
          } catch (err) {
            console.warn('[walnut-usage-tracker] failed to record usage:', err?.message ?? err)
          }
        }
      }
    })()
  })
}
