import { existsSync, mkdirSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'

import { isLearnedSkillFileName, NEGATIVE_SIGNAL_KINDS, shouldRollback } from './rules.mjs'

/**
 * 自动回滚监控：每次做梦之后观察 3 天，对比前 7 天每个任务平均的「纠正 + 打断 + 重复要求」次数。
 * 样本 ≥5 个任务且信号上升超过 50% → 只撤回那一次做梦改动的条目，用户手动改的保留。
 */
export class WalnutRollbackMonitor {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.skillsRoot = options.skillsRoot ?? null
    this.observeMs = Math.max(60_000, Number(options.observeMs ?? 3 * 24 * 60 * 60 * 1000))
    this.baselineMs = Math.max(60_000, Number(options.baselineMs ?? 7 * 24 * 60 * 60 * 1000))
    this.minTasks = Math.max(1, Math.trunc(Number(options.minTasks ?? 5)))
    this.riseRatio = Number(options.riseRatio ?? 0.5)
    /** 前台每多少句用户发言折算成 1 个样本（跟后台任务同口径计入分母）。 */
    this.turnsPerSample = Math.max(1, Math.trunc(Number(options.turnsPerSample ?? 3)))
    this.log = typeof options.log === 'function' ? options.log : () => {}
  }

  #countTasks(from, to) {
    const tasks = this.store.db.prepare(
      `SELECT COUNT(*) AS cnt FROM tasks WHERE updated_at >= ? AND updated_at < ?`,
    ).get(Number(from), Number(to))?.cnt ?? 0
    // 前台纯聊天的互动也算样本：前台表达/受理类学习是否学歪，只看后台任务数会永远样本不足
    const userTurns = typeof this.store.countUserMessages === 'function'
      ? this.store.countUserMessages({ from, to })
      : 0
    return Number(tasks) + Math.floor(Number(userTurns) / this.turnsPerSample)
  }

  #countSignals(from, to) {
    return this.store.countRsiSignals({ from, to, kinds: NEGATIVE_SIGNAL_KINDS })
  }

  async maybeEvaluate({ now = Date.now() } = {}) {
    const results = []
    const runs = this.store.listRsiRuns({ limit: 50 })
      .filter((run) => run.rollbackStatus === 'pending' && run.finishedAt)
      .filter((run) => Number(run.finishedAt) + this.observeMs <= Number(now))

    for (const run of runs) {
      const finish = Number(run.finishedAt)
      const baselineFrom = finish - this.baselineMs
      const baselineTasks = Number(this.#countTasks(baselineFrom, finish))
      const baselineSignals = this.#countSignals(baselineFrom, finish)
      const currentTo = finish + this.observeMs
      const currentTasks = Number(this.#countTasks(finish, currentTo))
      const currentSignals = this.#countSignals(finish, currentTo)

      const decision = shouldRollback({
        baselineTasks,
        baselineSignals,
        currentTasks,
        currentSignals,
        minTasks: this.minTasks,
        riseRatio: this.riseRatio,
      })

      if (!decision.rollback) {
        this.store.updateRsiRun(run.id, {
          rollbackStatus: 'kept',
          notes: { rollback: { ...decision, baselineTasks, baselineSignals, currentTasks, currentSignals } },
        })
        results.push({ runId: run.id, ...decision })
        continue
      }

      const snapshot = this.store.getRsiSnapshot(run.id)?.payload ?? null
      const outcome = this.store.rollbackRun(run.id, snapshot)
      const restoredFiles = this.restoreSkillFiles(snapshot, run)
      this.store.updateRsiRun(run.id, {
        rollbackStatus: 'rolled-back',
        notes: {
          rollback: {
            ...decision,
            baselineTasks,
            baselineSignals,
            currentTasks,
            currentSignals,
            restored: outcome.restored ?? 0,
            deleted: outcome.deleted ?? 0,
            restoredFiles,
          },
        },
      })
      try {
        this.ctx.emit('walnut/rsi-rollback', {
          runId: run.id,
          reason: decision.reason,
          baselineRate: decision.baselineRate,
          currentRate: decision.currentRate,
          timestamp: Date.now(),
        })
      } catch {}
      results.push({ runId: run.id, rolledBack: true, ...decision })
    }
    return results
  }

  /** 技能文件也一起收拾：删掉这次新建的，恢复被归档的旧版本。 */
  restoreSkillFiles(snapshot, run) {
    if (!this.skillsRoot) return 0
    let changed = 0
    const noteSkillNames = Array.isArray(run?.notes?.skills) ? run.notes.skills : []
    for (const name of noteSkillNames) {
      const file = join(this.skillsRoot, `${name}.md`)
      if (!existsSync(file)) continue
      try {
        rmSync(file, { force: true })
        changed += 1
      } catch {}
    }
    for (const file of Array.isArray(snapshot?.skillFiles) ? snapshot.skillFiles : []) {
      if (!file?.path) continue
      try {
        mkdirSync(dirname(file.path), { recursive: true })
        writeFileSync(file.path, String(file.content ?? ''))
        changed += 1
      } catch {}
    }
    return changed
  }
}

/** 排障用：列出当前学到的技能文件（不影响技能发现，.archive 目录深度 1 无 SKILL.md 会被自动跳过）。 */
export function listLearnedSkillFiles(skillsRoot) {
  if (!skillsRoot || !existsSync(skillsRoot)) return []
  try {
    return readdirSync(skillsRoot)
      .filter((name) => isLearnedSkillFileName(name))
      .map((name) => join(skillsRoot, name))
      .filter((path) => existsSync(path) && statSync(path).isFile())
  } catch {
    return []
  }
}
