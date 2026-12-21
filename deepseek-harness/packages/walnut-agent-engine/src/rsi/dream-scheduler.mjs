import {
  DREAM_CHECK_INTERVAL_MS,
  DREAM_IDLE_MS,
  DEFAULT_DREAM_WINDOW,
  localDayKey,
  shouldDream,
} from './rules.mjs'

/**
 * 做梦调度器：每 10 分钟检查一次（unref 定时器，不阻止进程退出）。
 * 开跑条件全部满足才跑：窗口内 + 充电 + 息屏 + 闲置 30 分钟 + 有网 + 无活跃任务 + 今天没做过。
 * 距上次做梦超过 48 小时时只放宽时间窗口，仍需「拿到真实设备状态 + 充电 + 有网 + 闲置」。被打断立刻暂停并保存断点。
 */
export class WalnutDreamScheduler {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.dreamWorker = options.dreamWorker ?? null
    this.rollbackMonitor = options.rollbackMonitor ?? null
    this.enabled = options.enabled !== false
    this.window = { ...DEFAULT_DREAM_WINDOW, ...(options.window ?? {}) }
    this.checkIntervalMs = Math.max(1000, Number(options.checkIntervalMs ?? DREAM_CHECK_INTERVAL_MS))
    this.idleMs = Math.max(1000, Number(options.idleMs ?? DREAM_IDLE_MS))
    this.fallbackAfterMs = Math.max(60_000, Number(options.fallbackAfterMs ?? 48 * 60 * 60 * 1000))
    this.deviceStateProvider = options.deviceStateProvider ?? null
    this.now = typeof options.now === 'function' ? options.now : () => Date.now()
    this.route = options.route ?? null
    this.timer = null
    this.current = null
    this.disposed = false
    this.unsubscribes = []
    this.lastDecision = null
  }

  start() {
    if (!this.enabled || this.timer) return
    this.unsubscribes.push(this.ctx.on('walnut/message-created', ({ message }) => {
      if (message?.role === 'user') this.pause('user-message')
    }))
    this.unsubscribes.push(this.ctx.on('walnut/task-updated', ({ task }) => {
      if (!task) return
      if (task.status === 'queued' || task.status === 'working') this.pause('new-task')
    }))
    this.timer = setInterval(() => {
      void this.tick().catch(() => {})
    }, this.checkIntervalMs)
    this.timer.unref?.()
  }

  dispose() {
    this.disposed = true
    for (const off of this.unsubscribes.splice(0)) {
      try { off() } catch {}
    }
    if (this.timer) {
      clearInterval(this.timer)
      this.timer = null
    }
    this.pause('dispose')
  }

  pause(reason = 'user-activity') {
    if (!this.current) return
    try {
      this.current.abort(reason)
    } catch {}
  }

  /** 设备状态：向 Android 桥查询真实设备状态；未配置、请求失败或返回空时一律返回 null，绝不伪造。 */
  async resolveDeviceState(now = this.now()) {
    if (!this.deviceStateProvider) return null
    try {
      const provided = await this.deviceStateProvider({ now })
      if (!provided || typeof provided !== 'object' || provided.degraded === true) return null
      return provided
    } catch {
      return null
    }
  }

  #hasActiveWork() {
    try {
      return this.store.listTasks({ statuses: ['queued', 'working'], limit: 5 }).length > 0
    } catch {
      return false
    }
  }

  async tick({ force = false, deviceState = null, now = this.now() } = {}) {
    if (!this.enabled || this.disposed) return { started: false, reason: 'disabled' }
    if (!this.dreamWorker) return { started: false, reason: 'no-dream-worker' }
    if (this.current) return { started: false, reason: 'running' }

    if (this.rollbackMonitor) {
      try {
        await this.rollbackMonitor.maybeEvaluate({ now })
      } catch {}
    }

    // 断点续跑优先：上次被打断的那次，在条件重新满足时接着跑
    const paused = this.store.getLastDreamRun({ statuses: ['paused'] })
    const lastDone = this.store.getLastDreamRun({ statuses: ['done'] })
    const state = deviceState ?? await this.resolveDeviceState(now)
    const decision = shouldDream({
      now,
      deviceState: state,
      hasActiveWork: this.#hasActiveWork(),
      // 从没做过梦时不算“超过 48 小时”，否则一装好就会在白天乱跑
      lastDreamFinishedAt: lastDone?.finishedAt ?? (paused ? paused.startedAt : now),
      lastDreamDayKey: lastDone?.finishedAt ? localDayKey(lastDone.finishedAt, this.window.timeZone) : null,
      window: this.window,
      idleMs: this.idleMs,
      fallbackAfterMs: this.fallbackAfterMs,
    })
    this.lastDecision = { ...decision, deviceState: state, at: now }
    if (!force && !decision.go) return { started: false, ...decision }

    if (paused && !force) {
      return this.#launch({ run: paused, resumeFrom: paused.phase, now })
    }

    const run = this.store.createRsiRun({
      trigger: force ? 'forced' : decision.reason,
      phase: 'snapshot',
      notes: { deviceState: state, reason: decision.reason },
    })
    return this.#launch({ run, resumeFrom: 'snapshot', now })
  }

  async #launch({ run, resumeFrom, now }) {
    const controller = new AbortController()
    this.current = controller
    try {
      const result = await this.dreamWorker.run({
        run,
        signal: controller.signal,
        resumeFrom,
      })
      return { started: true, runId: run.id, resumeFrom, ...result, at: now }
    } finally {
      this.current = null
    }
  }
}
