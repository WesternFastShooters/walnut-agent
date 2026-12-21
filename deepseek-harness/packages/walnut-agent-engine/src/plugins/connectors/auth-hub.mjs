export const DEFAULT_CONNECT_TIMEOUT_MS = 10 * 60 * 1000
export const MAX_CONSECUTIVE_CONNECT_FAILURES = 3
export const DEFAULT_USER_ACTION_TIMEOUT_MS = 30 * 60 * 1000

/**
 * 核桃 Agent（Walnut Agent）应用连接卡调度中心（对齐 approval-bridge.mjs 的挂起/唤醒范式）：
 * - 统一管理所有需要人类点击确认的登录卡（A/B 通道 MCP OAuth、C/D 通道 CLI 授权）；
 * - 同一应用多任务并发请求自动合并为一张卡，结算后同时唤醒全部等待方；
 * - 强校验授权 URL 白名单（防钓鱼），拒绝任何非官方域名；
 * - 连续 3 次失败自动熔断；同一任务内用户点「先不用」后不再重复打扰。
 */
export class WalnutAuthHub {
  constructor(ctx, catalog, options = {}) {
    this.ctx = ctx
    this.catalog = catalog
    this.timeoutMs = Math.max(
      100,
      Math.trunc(Number(options.timeoutMs ?? DEFAULT_CONNECT_TIMEOUT_MS)),
    )
    this.maxConsecutiveFailures = Math.max(
      1,
      Math.trunc(Number(options.maxConsecutiveFailures ?? MAX_CONSECUTIVE_CONNECT_FAILURES)),
    )
    this.userActionTimeoutMs = Math.max(
      100,
      Math.trunc(Number(options.userActionTimeoutMs ?? DEFAULT_USER_ACTION_TIMEOUT_MS)),
    )
    this.seq = 0
    this.disposing = false

    /** @type {Map<string, any>} cardId -> active entry */
    this.activeById = new Map()
    /** @type {Map<string, any>} appId -> active entry (for concurrency merge) */
    this.activeByApp = new Map()
    /** @type {Map<string, any>} `${taskId}:${appId}` -> active user-action entry */
    this.userActionByKey = new Map()
    /** @type {Set<string>} `${taskId}:${appId}` skipped in current task */
    this.skippedTasks = new Set()
    /** @type {Map<string, number>} `${taskId}:${appId}` consecutive failures */
    this.failureCounts = new Map()
  }

  #taskAppKey(taskId, appId) {
    return `${String(taskId ?? 'global')}:${String(appId ?? '')}`
  }

  wasSkipped(taskId, appId) {
    return this.skippedTasks.has(this.#taskAppKey(taskId, appId))
  }

  isCircuitBroken(taskId, appId) {
    return (this.failureCounts.get(this.#taskAppKey(taskId, appId)) ?? 0) >= this.maxConsecutiveFailures
  }

  recordFailure(taskId, appId) {
    const key = this.#taskAppKey(taskId, appId)
    const next = (this.failureCounts.get(key) ?? 0) + 1
    this.failureCounts.set(key, next)
    return next
  }

  resetFailures(taskId, appId) {
    this.failureCounts.delete(this.#taskAppKey(taskId, appId))
  }

  listPending() {
    return [...this.activeById.values()]
      .map((item) => ({ ...item.card }))
      .sort((a, b) => a.createdAt - b.createdAt)
  }

  getActiveForApp(appId) {
    return this.activeByApp.get(String(appId ?? '')) ?? null
  }

  /**
   * 发起或加入一个正在进行中的外部授权流程。
   * `driver(controls)` 负责驱动底层授权（例如 McpOAuthAuthorization），
   * 在拿到官方 URL / 设备码时调用 `controls.publishUrl(url, code?)`，
   * 在完成后返回 `{ status: 'connected' | 'cancelled' | 'expired' | 'failed', account?, reason? }`。
   */
  runExclusive({ appId, taskId = null, channelId = null, purpose = '', signal = null, driver }) {
    if (this.disposing) {
      return Promise.resolve({ status: 'cancelled', reason: 'disposed' })
    }
    if (signal?.aborted) {
      return Promise.resolve({ status: 'cancelled', reason: 'aborted' })
    }
    if (this.wasSkipped(taskId, appId)) {
      return Promise.resolve({ status: 'cancelled', reason: 'skipped_in_task' })
    }
    if (this.isCircuitBroken(taskId, appId)) {
      return Promise.resolve({ status: 'failed', reason: 'consecutive_failures_limit' })
    }

    const existing = this.activeByApp.get(appId)
    if (existing) {
      return this.#joinExisting(existing, signal)
    }

    const app = this.catalog.get(appId)
    const appName = this.catalog.displayName(app ?? appId, 'zh')
    const id = `conn-${Date.now()}-${++this.seq}`
    const createdAt = Date.now()
    const expiresAt = createdAt + this.timeoutMs

    const card = {
      id,
      kind: 'oauth',
      taskId: taskId ?? null,
      channelId: channelId ?? null,
      appId,
      appName,
      purpose: String(purpose || `用来继续你在 ${appName} 的操作`),
      url: null,
      code: null,
      status: 'pending',
      createdAt,
      expiresAt,
    }

    let settled = false
    let emittedRequested = false
    let timer = null
    let resolvePromise
    const promise = new Promise((resolve) => {
      resolvePromise = resolve
    })

    const entry = {
      id,
      kind: 'oauth',
      appId,
      taskId,
      card,
      promise,
      onCancel: null,
      onSubmit: null,
      finish: (outcome) => {
        if (settled) return null
        settled = true
        if (timer) {
          clearTimeout(timer)
          timer = null
        }
        this.activeById.delete(id)
        if (this.activeByApp.get(appId) === entry) {
          this.activeByApp.delete(appId)
        }
        if (entry.kind === 'user-action') {
          const ukey = this.#taskAppKey(entry.taskId, entry.appId)
          if (this.userActionByKey.get(ukey) === entry) {
            this.userActionByKey.delete(ukey)
          }
        }

        const status = outcome?.status ?? 'failed'
        const reason = String(outcome?.reason ?? '')
        const account = outcome?.account ?? undefined

        if (status === 'connected') {
          this.resetFailures(taskId, appId)
        } else if (status === 'failed') {
          this.recordFailure(taskId, appId)
        } else if (status === 'cancelled' && reason === 'user_skipped') {
          this.skippedTasks.add(this.#taskAppKey(taskId, appId))
        }

        const resolvedCard = {
          ...entry.card,
          status,
          ...(account ? { account } : {}),
          ...(reason ? { reason } : {}),
          resolvedAt: Date.now(),
        }
        entry.card = resolvedCard

        if (emittedRequested) {
          this.ctx.emit('walnut/connect-updated', {
            action: 'resolved',
            card: { ...resolvedCard },
          })
        }

        const finalOutcome = {
          status,
          ...(account ? { account } : {}),
          ...(reason ? { reason } : {}),
        }
        resolvePromise(finalOutcome)
        return resolvedCard
      },
    }

    this.activeById.set(id, entry)
    this.activeByApp.set(appId, entry)

    timer = setTimeout(() => {
      try { void entry.onCancel?.('timeout') } catch {}
      entry.finish({ status: 'expired', reason: 'timeout' })
    }, this.timeoutMs)
    timer.unref?.()

    const controls = {
      cardId: id,
      setCancelHandler: (fn) => { entry.onCancel = fn },
      setSubmitHandler: (fn) => { entry.onSubmit = fn },
      publishUrl: (rawUrl, code = null) => {
        if (settled) return false
        if (rawUrl && !this.catalog.isAuthUrlAllowed(appId, rawUrl)) {
          this.ctx.logger?.warn?.('walnut-auth-hub: blocked disallowed auth URL for app %s', appId)
          try { void entry.onCancel?.('disallowed_auth_url') } catch {}
          entry.finish({ status: 'failed', reason: 'disallowed_auth_url' })
          return false
        }
        entry.card = {
          ...entry.card,
          url: rawUrl ?? null,
          code: code ?? null,
        }
        emittedRequested = true
        this.ctx.emit('walnut/connect-updated', {
          action: 'requested',
          card: { ...entry.card },
        })
        return true
      },
    }

    Promise.resolve()
      .then(() => driver(controls))
      .then(
        (result) => {
          if (!settled) {
            entry.finish(result ?? { status: 'failed', reason: 'empty_result' })
          }
        },
        (error) => {
          if (!settled) {
            const msg = String(error?.message ?? error ?? 'authorization_failed')
            entry.finish({ status: 'failed', reason: msg })
          }
        },
      )

    return this.#joinExisting(entry, signal)
  }

  #joinExisting(entry, signal) {
    if (!signal) return entry.promise
    if (signal.aborted) {
      return Promise.resolve({ status: 'cancelled', reason: 'aborted' })
    }
    return new Promise((resolve) => {
      const onAbort = () => resolve({ status: 'cancelled', reason: 'aborted' })
      signal.addEventListener('abort', onAbort, { once: true })
      entry.promise.then((result) => {
        try { signal.removeEventListener('abort', onAbort) } catch {}
        resolve(result)
      })
    })
  }

  /**
   * 展示一张「需要用户自己来做一步」的操作卡（例如去第三方控制台配置 OAuth 客户端）：
   * - 非阻塞：立即落卡并通过 `connect.requested` 推给客户端，不等待用户点击；
   * - URL 必须命中连接器目录里该应用的允许域名白名单；
   * - 同一任务同一应用重复请求时原地更新卡片并重新推送。
   */
  requestUserAction({
    appId,
    taskId = null,
    channelId = null,
    title = '',
    purpose = '',
    instruction = '',
    url = '',
    actionLabel = '',
  } = {}) {
    if (this.disposing) return { ok: false, reason: 'disposed' }
    const cleanAppId = String(appId ?? '').trim()
    const app = this.catalog.get(cleanAppId)
    if (!app) return { ok: false, reason: 'app_not_in_catalog' }
    const appIdResolved = app.id
    if (this.wasSkipped(taskId, appIdResolved)) {
      return { ok: false, reason: 'skipped_in_task' }
    }
    const rawUrl = String(url ?? '').trim()
    if (!rawUrl) return { ok: false, reason: 'missing_action_url' }
    if (!this.catalog.isAuthUrlAllowed(appIdResolved, rawUrl)) {
      this.ctx.logger?.warn?.('walnut-auth-hub: blocked disallowed user action URL for app %s', appIdResolved)
      return { ok: false, reason: 'disallowed_action_url' }
    }
    const cleanInstruction = String(instruction ?? '').trim().slice(0, 4000)
    if (!cleanInstruction) return { ok: false, reason: 'missing_instruction' }

    const appName = this.catalog.displayName(app, 'zh')
    const cleanTitle = (String(title ?? '').trim() || `需要你帮忙配一下 ${appName}`).slice(0, 120)
    const cleanPurpose = (String(purpose ?? '').trim() || `用来继续你在 ${appName} 的操作`).slice(0, 400)
    const cleanActionLabel = (String(actionLabel ?? '').trim() || '去配置').slice(0, 24)
    const key = this.#taskAppKey(taskId, appIdResolved)

    const existing = this.userActionByKey.get(key)
    if (existing) {
      existing.card = {
        ...existing.card,
        channelId: channelId ?? existing.card.channelId,
        title: cleanTitle,
        purpose: cleanPurpose,
        instruction: cleanInstruction,
        url: rawUrl,
        actionLabel: cleanActionLabel,
        expiresAt: Date.now() + this.userActionTimeoutMs,
      }
      existing.touch()
      this.ctx.emit('walnut/connect-updated', {
        action: 'requested',
        card: { ...existing.card },
      })
      return { ok: true, card: { ...existing.card } }
    }

    const id = `conn-${Date.now()}-${++this.seq}`
    const createdAt = Date.now()
    const card = {
      id,
      kind: 'user-action',
      taskId: taskId ?? null,
      channelId: channelId ?? null,
      appId: appIdResolved,
      appName,
      title: cleanTitle,
      purpose: cleanPurpose,
      instruction: cleanInstruction,
      url: rawUrl,
      actionLabel: cleanActionLabel,
      code: null,
      status: 'pending',
      createdAt,
      expiresAt: createdAt + this.userActionTimeoutMs,
    }

    let settled = false
    let timer = null
    const entry = {
      id,
      kind: 'user-action',
      appId: appIdResolved,
      taskId,
      card,
      onCancel: null,
      onSubmit: null,
      touch: () => {
        if (timer) clearTimeout(timer)
        timer = setTimeout(() => {
          entry.finish({ status: 'expired', reason: 'timeout' })
        }, this.userActionTimeoutMs)
        timer.unref?.()
      },
      finish: (outcome) => {
        if (settled) return null
        settled = true
        if (timer) {
          clearTimeout(timer)
          timer = null
        }
        this.activeById.delete(id)
        if (this.userActionByKey.get(key) === entry) {
          this.userActionByKey.delete(key)
        }
        const status = outcome?.status ?? 'failed'
        const reason = String(outcome?.reason ?? '')
        if (status === 'connected') {
          this.resetFailures(taskId, appIdResolved)
        } else if (status === 'failed') {
          this.recordFailure(taskId, appIdResolved)
        } else if (status === 'cancelled' && reason === 'user_skipped') {
          this.skippedTasks.add(key)
        }
        const resolvedCard = {
          ...entry.card,
          status,
          ...(reason ? { reason } : {}),
          resolvedAt: Date.now(),
        }
        entry.card = resolvedCard
        this.ctx.emit('walnut/connect-updated', {
          action: 'resolved',
          card: { ...resolvedCard },
        })
        return resolvedCard
      },
    }

    this.activeById.set(id, entry)
    this.userActionByKey.set(key, entry)
    entry.touch()

    this.ctx.emit('walnut/connect-updated', {
      action: 'requested',
      card: { ...card },
    })
    return { ok: true, card: { ...card } }
  }

  /** Agent 复查确认用户已完成操作后，把对应操作卡标记为已完成。 */
  completeUserAction(cardId, { taskId = null } = {}) {
    const entry = this.activeById.get(String(cardId ?? ''))
    if (!entry || entry.kind !== 'user-action') {
      return { ok: false, reason: 'card_not_found' }
    }
    if (taskId && entry.taskId && entry.taskId !== taskId) {
      return { ok: false, reason: 'task_mismatch' }
    }
    const card = entry.finish({ status: 'connected' })
    return { ok: true, card }
  }

  async respond(id, { action = 'skip', value = '' } = {}) {
    const entry = this.activeById.get(String(id ?? ''))
    if (!entry) return null
    const normalized = String(action ?? 'skip').trim().toLowerCase()
    if (normalized === 'skip' || normalized === 'cancel') {
      try { await entry.onCancel?.('user_skipped') } catch {}
      return entry.finish({ status: 'cancelled', reason: 'user_skipped' })
    }
    if (normalized === 'done' && entry.kind === 'user-action') {
      return entry.finish({ status: 'connected' })
    }
    if (normalized === 'submit' && typeof entry.onSubmit === 'function') {
      await entry.onSubmit(String(value ?? ''))
      return { ...entry.card }
    }
    return { ...entry.card }
  }

  dispose() {
    this.disposing = true
    for (const entry of [...this.activeById.values()]) {
      try { void entry.onCancel?.('disposed') } catch {}
      entry.finish({ status: 'cancelled', reason: 'disposed' })
    }
    this.activeById.clear()
    this.activeByApp.clear()
  }
}
