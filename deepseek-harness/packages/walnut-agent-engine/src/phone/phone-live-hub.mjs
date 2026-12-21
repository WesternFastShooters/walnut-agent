const MAX_RECENT_STEPS = 20

function createAbortError(message = 'Phone screen lock acquisition aborted') {
  const err = new Error(message)
  err.name = 'AbortError'
  return err
}

function sanitizePrompt(prompt) {
  if (!prompt || typeof prompt !== 'object') return null
  return {
    promptId: String(prompt.promptId ?? prompt.id ?? ''),
    action: String(prompt.action ?? ''),
    target: String(prompt.target ?? ''),
    appName: String(prompt.appName ?? ''),
    packageName: String(prompt.packageName ?? ''),
    reason: String(prompt.reason ?? ''),
    createdAt: Number(prompt.createdAt ?? Date.now()),
  }
}

function sanitizeSteps(steps) {
  if (!Array.isArray(steps)) return []
  return steps.slice(-MAX_RECENT_STEPS).map((s) => ({
    id: String(s.id ?? ''),
    tool: String(s.tool ?? ''),
    summary: String(s.summary ?? ''),
    status: String(s.status ?? 'done'),
    timestamp: Number(s.timestamp ?? Date.now()),
  }))
}

/**
 * 手机 Computer Use 实时中枢：
 * 1) 管理按 taskId 索引的气泡内嵌实时卡片状态（严格轻量 JSON，绝不含 base64 画面）；
 * 2) 维护物理主屏幕互斥锁（Main-Screen Exclusive Lock，FIFO 排队、响应 AbortSignal 与任务停止）；
 * 3) 缓存与代理最新 JPEG 预览帧，并向 MJPEG 订阅者实时推帧；
 * 4) 监听任务终态（ready / failed / stopped），自动释放主屏锁并在停止时通知 Android Bridge 急停。
 */
export class PhoneLiveHub {
  constructor(ctx, { bridge, store = null, statePollIntervalMs = 200, terminalCleanupGraceMs = 60_000 } = {}) {
    this.ctx = ctx
    this.bridge = bridge
    this.store = store
    this.statePollIntervalMs = Math.max(50, Number(statePollIntervalMs ?? 200))
    this.terminalCleanupGraceMs = Math.max(0, Number(terminalCleanupGraceMs ?? 60_000))

    /** @type {Map<string, object>} */
    this.states = new Map()
    /** @type {Map<string, { buffer: Buffer, contentType: string, frameSeq: number, updatedAt: number }>} */
    this.frames = new Map()
    /** @type {Map<string, Set<(frame: { buffer: Buffer, contentType: string, frameSeq: number }) => void>>} */
    this.frameListeners = new Map()
    /** @type {Map<string, ReturnType<typeof setTimeout>>} */
    this.cleanupTimers = new Map()

    /** @type {string | null} */
    this.screenOwner = null
    /** @type {Array<{ taskId: string, resolve: Function, reject: Function, cleanup: Function }>} */
    this.screenQueue = []

    /** @type {Set<ReturnType<typeof setInterval>>} */
    this.pollTimers = new Set()
    this.stepSeq = 0
    this.disposed = false

    this.unsubTaskUpdated = this.ctx.on('walnut/task-updated', ({ task }) => {
      if (!task?.id) return
      if (task.status === 'ready' || task.status === 'failed' || task.status === 'stopped') {
        this.#onTaskTerminal(task.id, task.status)
        return
      }
      if (this.states.has(task.id) && (task.status === 'needs_input' || (task.status === 'working' && task.question))) {
        const cur = this.states.get(task.id)
        if (cur?.status !== 'confirm') {
          this.releaseMainScreen(task.id)
          const qText = typeof task.question === 'string'
            ? task.question
            : (task.question?.text || task.question?.prompt || task.question?.title || '')
          const reason = String(qText || task.latestReport || '需要你协助处理后继续').trim()
          this.updateState(task.id, {
            status: 'handoff',
            currentAction: reason,
            handoffReason: reason,
          })
        }
      }
    })
  }

  getScreenOwner() {
    return this.screenOwner
  }

  getQueuedTaskIds() {
    return this.screenQueue.map((w) => w.taskId)
  }

  #ensureState(taskId) {
    let state = this.states.get(taskId)
    if (!state) {
      state = {
        taskId,
        cardType: 'phone_live',
        status: 'idle',
        screenMode: 'main',
        appName: '',
        packageName: '',
        currentAction: '',
        steps: [],
        frameSeq: 0,
        pendingPrompt: null,
        handoffReason: null,
        updatedAt: Date.now(),
      }
      this.states.set(taskId, state)
    }
    return state
  }

  getState(taskId) {
    const existing = this.states.get(taskId)
    if (!existing) return null
    return this.#cloneState(existing)
  }

  listStates() {
    return [...this.states.values()].map((s) => this.#cloneState(s))
  }

  #cloneState(state) {
    return {
      taskId: state.taskId,
      cardType: 'phone_live',
      status: state.status,
      screenMode: state.screenMode === 'virtual' ? 'virtual' : 'main',
      appName: state.appName,
      packageName: state.packageName,
      currentAction: state.currentAction,
      steps: state.steps.map((s) => ({ ...s })),
      frameSeq: state.frameSeq,
      pendingPrompt: state.pendingPrompt ? { ...state.pendingPrompt } : null,
      handoffReason: state.handoffReason,
      updatedAt: state.updatedAt,
    }
  }

  #emitState(state) {
    if (this.disposed) return
    const snapshot = this.#cloneState(state)
    this.ctx.emit('walnut/phone-state', {
      taskId: snapshot.taskId,
      cardType: 'phone_live',
      state: snapshot,
    })
  }

  /**
   * 绑定任务与气泡内嵌实时卡片（cardType: "phone_live"），幂等落盘并广播任务更新。
   */
  bindTaskCard(taskId) {
    if (!taskId || !this.store) return
    const existing = this.store.getTask(taskId)
    if (!existing || existing.cardType === 'phone_live') return
    const updated = this.store.updateTask(taskId, { cardType: 'phone_live' })
    const attentionCount = this.store.getAttentionCount()
    this.ctx.emit('walnut/task-updated', { task: updated, attentionCount })
  }

  #cancelTerminalCleanup(taskId) {
    const timer = this.cleanupTimers.get(taskId)
    if (timer) {
      clearTimeout(timer)
      this.cleanupTimers.delete(taskId)
    }
  }

  #scheduleTerminalCleanup(taskId) {
    this.#cancelTerminalCleanup(taskId)
    const evict = () => {
      this.cleanupTimers.delete(taskId)
      this.frames.delete(taskId)
      this.states.delete(taskId)
    }
    if (this.terminalCleanupGraceMs <= 0) {
      evict()
      return
    }
    const timer = setTimeout(evict, this.terminalCleanupGraceMs)
    timer.unref?.()
    this.cleanupTimers.set(taskId, timer)
  }

  updateState(taskId, patch = {}) {
    if (patch.status && !['completed', 'failed', 'stopped'].includes(String(patch.status))) {
      this.#cancelTerminalCleanup(taskId)
    }
    const state = this.#ensureState(taskId)
    const prevFrameSeq = state.frameSeq

    if (patch.status !== undefined) state.status = String(patch.status)
    if (patch.screenMode !== undefined) {
      state.screenMode = patch.screenMode === 'virtual' ? 'virtual' : 'main'
    }
    if (patch.appName !== undefined && patch.appName !== null) {
      state.appName = String(patch.appName)
    }
    if (patch.packageName !== undefined && patch.packageName !== null) {
      state.packageName = String(patch.packageName)
    }
    if (patch.currentAction !== undefined) {
      state.currentAction = String(patch.currentAction ?? '')
    }
    if (patch.steps !== undefined) {
      state.steps = sanitizeSteps(patch.steps)
    }
    if (patch.frameSeq !== undefined && Number.isFinite(Number(patch.frameSeq))) {
      const nextSeq = Math.max(0, Math.trunc(Number(patch.frameSeq)))
      if (nextSeq > state.frameSeq) state.frameSeq = nextSeq
    }
    if (patch.pendingPrompt !== undefined) {
      state.pendingPrompt = sanitizePrompt(patch.pendingPrompt)
    }
    if (patch.handoffReason !== undefined) {
      state.handoffReason = patch.handoffReason ? String(patch.handoffReason) : null
    }
    state.updatedAt = Date.now()

    this.#emitState(state)

    if (state.frameSeq > prevFrameSeq) {
      void this.#refreshFrameForListeners(taskId, state.frameSeq)
    }
    return this.#cloneState(state)
  }

  appendStep(taskId, { tool, summary, status = 'running' }) {
    const state = this.#ensureState(taskId)
    const step = {
      id: `step-${++this.stepSeq}`,
      tool: String(tool ?? ''),
      summary: String(summary ?? ''),
      status: String(status),
      timestamp: Date.now(),
    }
    state.steps = [...state.steps, step].slice(-MAX_RECENT_STEPS)
    state.currentAction = status === 'running' ? step.summary : state.currentAction
    state.updatedAt = Date.now()
    this.#emitState(state)
    return step
  }

  finishStep(taskId, stepId, { status = 'done', summary } = {}) {
    const state = this.#ensureState(taskId)
    const idx = state.steps.findIndex((s) => s.id === stepId)
    if (idx >= 0) {
      state.steps[idx] = {
        ...state.steps[idx],
        status: String(status),
        ...(summary !== undefined ? { summary: String(summary) } : {}),
        timestamp: Date.now(),
      }
    }
    state.updatedAt = Date.now()
    this.#emitState(state)
  }

  /**
   * 从 Android Bridge 同步状态（例如工具运行期间发现敏感确认弹窗或 frameSeq 增长）。
   */
  applyBridgeSnapshot(taskId, remote) {
    if (!remote || typeof remote !== 'object') return
    const prev = this.states.get(taskId)
    const nextPending = sanitizePrompt(remote.pendingPrompt ?? remote.pendingConfirmation ?? null)
    const nextHandoff = remote.handoffReason ? String(remote.handoffReason) : null
    const nextFrameSeq = Number.isFinite(Number(remote.frameSeq)) ? Math.trunc(Number(remote.frameSeq)) : (prev?.frameSeq ?? 0)
    const nextApp = remote.appName ?? prev?.appName ?? ''
    const nextPkg = remote.packageName ?? prev?.packageName ?? ''
    const nextMode = remote.screenMode === 'virtual' ? 'virtual' : (prev?.screenMode ?? 'main')

    let nextStatus = prev?.status ?? 'running'
    if (nextPending) {
      nextStatus = 'confirm'
    } else if (nextHandoff) {
      nextStatus = 'handoff'
    } else if (remote.status && ['running', 'confirm', 'handoff', 'stopped', 'idle'].includes(remote.status)) {
      nextStatus = remote.status
    } else if (prev?.status === 'confirm' || prev?.status === 'handoff') {
      nextStatus = 'running'
    }

    const changed = !prev
      || prev.status !== nextStatus
      || prev.screenMode !== nextMode
      || prev.appName !== nextApp
      || prev.packageName !== nextPkg
      || prev.frameSeq < nextFrameSeq
      || (prev.pendingPrompt?.promptId ?? null) !== (nextPending?.promptId ?? null)
      || prev.handoffReason !== nextHandoff

    if (!changed) return

    this.updateState(taskId, {
      status: nextStatus,
      screenMode: nextMode,
      appName: nextApp,
      packageName: nextPkg,
      frameSeq: nextFrameSeq,
      pendingPrompt: nextPending,
      handoffReason: nextHandoff,
    })
  }

  /**
   * 工具调用期间启动轻量轮询，及时感知端侧敏感确认、人工接管与中间帧递增；
   * 返回 stopPolling 清理函数。
   */
  startToolStatePolling(taskId) {
    if (!this.bridge?.isConfigured() || this.disposed) return () => {}
    let inFlight = false
    const timer = setInterval(async () => {
      if (inFlight || this.disposed) return
      inFlight = true
      try {
        const remote = await this.bridge.getState(taskId)
        this.applyBridgeSnapshot(taskId, remote)
      } catch {
        // 轮询出错静默忽略，由主调用返回真实错误
      } finally {
        inFlight = false
      }
    }, this.statePollIntervalMs)
    timer.unref?.()
    this.pollTimers.add(timer)
    return () => {
      clearInterval(timer)
      this.pollTimers.delete(timer)
    }
  }

  // ---------------------------------------------------------------------------
  // Main-Screen Exclusive Lock (FIFO, AbortSignal & task-stop aware)
  // ---------------------------------------------------------------------------

  async acquireMainScreen(taskId, signal = null) {
    if (this.disposed) throw createAbortError('PhoneLiveHub 已销毁')
    if (signal?.aborted) throw createAbortError('任务已取消，未获取主屏幕控制权')

    if (this.screenOwner === taskId) {
      return
    }
    if (this.screenOwner === null) {
      this.screenOwner = taskId
      return
    }

    this.updateState(taskId, {
      status: 'queued',
      currentAction: '等待另一个手机任务释放主屏幕',
    })

    await new Promise((resolve, reject) => {
      const waiter = {
        taskId,
        resolve: null,
        reject: null,
        cleanup: () => {},
      }

      const onAbort = () => {
        const idx = this.screenQueue.indexOf(waiter)
        if (idx >= 0) this.screenQueue.splice(idx, 1)
        waiter.cleanup()
        reject(createAbortError('任务在等待主屏幕控制权时被取消'))
      }

      waiter.cleanup = () => {
        if (signal) {
          try { signal.removeEventListener('abort', onAbort) } catch {}
        }
      }
      waiter.resolve = () => {
        waiter.cleanup()
        resolve()
      }
      waiter.reject = (err) => {
        waiter.cleanup()
        reject(err)
      }

      if (signal) {
        if (signal.aborted) {
          onAbort()
          return
        }
        signal.addEventListener('abort', onAbort, { once: true })
      }

      this.screenQueue.push(waiter)
    })
  }

  releaseMainScreen(taskId) {
    // 1. 移除该任务在等待队列中的所有等待项
    for (let i = this.screenQueue.length - 1; i >= 0; i--) {
      if (this.screenQueue[i].taskId === taskId) {
        const [removed] = this.screenQueue.splice(i, 1)
        removed.reject(createAbortError(`任务 ${taskId} 已释放/停止，退出主屏排队`))
      }
    }

    // 2. 若当前持有者正是该任务，交棒给 FIFO 队列下一位
    if (this.screenOwner !== taskId) return
    this.screenOwner = null

    while (this.screenQueue.length > 0) {
      const next = this.screenQueue.shift()
      this.screenOwner = next.taskId
      next.resolve()
      return
    }
  }

  #onTaskTerminal(taskId, taskStatus) {
    const hadSession = this.states.has(taskId)
    const wasOwnerOrQueued = this.screenOwner === taskId
      || this.screenQueue.some((w) => w.taskId === taskId)

    this.releaseMainScreen(taskId)

    if (hadSession) {
      const phoneStatus = taskStatus === 'ready'
        ? 'completed'
        : taskStatus === 'stopped'
          ? 'stopped'
          : 'failed'
      this.updateState(taskId, {
        status: phoneStatus,
        currentAction: '',
        pendingPrompt: null,
        handoffReason: null,
      })
    }

    if (taskStatus === 'stopped' && (hadSession || wasOwnerOrQueued) && this.bridge?.isConfigured()) {
      void this.bridge.stop({ taskId, reason: 'task_stopped' }).catch(() => {})
    }

    if (hadSession || this.frames.has(taskId)) {
      this.#scheduleTerminalCleanup(taskId)
    }
  }

  // ---------------------------------------------------------------------------
  // Preview Frame Cache & MJPEG Subscriptions
  // ---------------------------------------------------------------------------

  cacheFrame(taskId, frame) {
    if (!frame || !Buffer.isBuffer(frame.buffer) || frame.buffer.length === 0) return null
    this.#cancelTerminalCleanup(taskId)
    const state = this.#ensureState(taskId)
    const seq = Number.isFinite(Number(frame.frameSeq)) && Number(frame.frameSeq) > 0
      ? Math.trunc(Number(frame.frameSeq))
      : Math.max(state.frameSeq, 1)
    const entry = {
      buffer: frame.buffer,
      contentType: frame.contentType || 'image/jpeg',
      frameSeq: seq,
      updatedAt: Date.now(),
    }
    this.frames.set(taskId, entry)
    if (seq > state.frameSeq) {
      state.frameSeq = seq
      state.updatedAt = Date.now()
      this.#emitState(state)
    }
    this.#notifyFrameListeners(taskId, entry)
    return entry
  }

  async getLatestFrame(taskId, { refresh = false } = {}) {
    const cached = this.frames.get(taskId) ?? null
    const state = this.states.get(taskId) ?? null
    const isRunning = state?.status === 'running'
    const needsInitialAttentionFrame = !cached && (state?.status === 'confirm' || state?.status === 'handoff')
    const runningStale = Boolean(isRunning && cached && (Date.now() - cached.updatedAt > 400))
    const needFetch = Boolean(this.bridge?.isConfigured())
      && (isRunning || needsInitialAttentionFrame)
      && (refresh || !cached || runningStale || (state && state.frameSeq > cached.frameSeq))

    if (needFetch) {
      try {
        const fetched = await this.bridge.getFrame(taskId)
        if (fetched) {
          return this.cacheFrame(taskId, fetched)
        }
      } catch {
        // 忽略瞬时拉帧错误，回退到缓存
      }
    }
    return cached
  }

  subscribeFrames(taskId, listener) {
    let set = this.frameListeners.get(taskId)
    if (!set) {
      set = new Set()
      this.frameListeners.set(taskId, set)
    }
    set.add(listener)
    return () => {
      const current = this.frameListeners.get(taskId)
      if (!current) return
      current.delete(listener)
      if (current.size === 0) this.frameListeners.delete(taskId)
    }
  }

  #notifyFrameListeners(taskId, frame) {
    const set = this.frameListeners.get(taskId)
    if (!set || set.size === 0) return
    for (const listener of [...set]) {
      try {
        listener(frame)
      } catch {}
    }
  }

  async #refreshFrameForListeners(taskId, expectedSeq) {
    const listeners = this.frameListeners.get(taskId)
    if (!listeners || listeners.size === 0) return
    if (!this.bridge?.isConfigured()) return
    const cached = this.frames.get(taskId)
    if (cached && cached.frameSeq >= expectedSeq) {
      this.#notifyFrameListeners(taskId, cached)
      return
    }
    try {
      const fetched = await this.bridge.getFrame(taskId)
      if (fetched) {
        this.cacheFrame(taskId, fetched)
      }
    } catch {}
  }

  // ---------------------------------------------------------------------------
  // In-card Actions (confirm / resume / stop)
  // ---------------------------------------------------------------------------

  async confirm(taskId, { promptId, allow, waiveApp = false } = {}) {
    if (!this.bridge?.isConfigured()) {
      throw new Error('Android Phone Bridge 未配置，无法提交确认')
    }
    const result = await this.bridge.confirm({
      taskId,
      promptId,
      allow: Boolean(allow),
      waiveApp: Boolean(waiveApp),
    })
    this.updateState(taskId, {
      status: 'running',
      ...(allow ? {} : { currentAction: '已拒绝该敏感操作，等待任务调整…' }),
      pendingPrompt: null,
    })
    return result
  }

  async resume(taskId, { note = '' } = {}) {
    if (!this.bridge?.isConfigured()) {
      throw new Error('Android Phone Bridge 未配置，无法继续执行')
    }
    const result = await this.bridge.resume({ taskId, note })
    this.updateState(taskId, {
      status: 'running',
      handoffReason: null,
    })
    return result
  }

  async stop(taskId, { reason = 'user_stop' } = {}) {
    this.releaseMainScreen(taskId)
    if (this.states.has(taskId)) {
      this.updateState(taskId, {
        status: 'stopped',
        currentAction: '',
        pendingPrompt: null,
        handoffReason: null,
      })
    }
    if (this.bridge?.isConfigured()) {
      return this.bridge.stop({ taskId, reason })
    }
    return { ok: true, stopped: true, bridgeConfigured: false }
  }

  dispose() {
    this.disposed = true
    if (this.unsubTaskUpdated) {
      try { this.unsubTaskUpdated() } catch {}
      this.unsubTaskUpdated = null
    }
    for (const timer of this.pollTimers) {
      clearInterval(timer)
    }
    this.pollTimers.clear()
    for (const timer of this.cleanupTimers.values()) {
      clearTimeout(timer)
    }
    this.cleanupTimers.clear()
    for (const waiter of this.screenQueue.splice(0)) {
      waiter.reject(createAbortError('PhoneLiveHub 已销毁'))
    }
    this.screenOwner = null
    this.frames.clear()
    this.states.clear()
    this.frameListeners.clear()
  }
}
