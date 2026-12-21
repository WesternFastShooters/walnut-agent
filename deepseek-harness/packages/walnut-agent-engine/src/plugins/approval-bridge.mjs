export const name = 'walnut-approval-bridge'
export const inject = ['approval']

export const DEFAULT_APPROVAL_TIMEOUT_MS = 5 * 60 * 1000

/**
 * 核桃 Agent（Walnut Agent）审批桥接器：
 * - 监听 DSH `approval/request` waterfall，挂起等待用户通过 HTTP/SSE 应答；
 * - 严格 fail-closed：超时或 dispose 时返回 `'unavailable'`，signal 中止时返回 `'cancelled'`；
 * - 定时使用 `.unref()` 避免阻止进程干净退出。
 */
export class WalnutApprovalHub {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.timeoutMs = Math.max(
      100,
      Math.trunc(Number(options.timeoutMs ?? DEFAULT_APPROVAL_TIMEOUT_MS)),
    )
    /** @type {Map<string, { entry: any, finish: (outcome: string, extra?: any) => any }>} */
    this.pending = new Map()
    this.seq = 0
    this.disposing = false
    this.unsub = null
  }

  attach() {
    if (this.unsub) return
    this.unsub = this.ctx.on('approval/request', (req) => this.handleRequest(req))
  }

  #resolveContextIds(agent) {
    const sessionId = String(agent?.id ?? '')
    let taskId = null
    let channelId = null

    if (sessionId.startsWith('walnut-task-')) {
      const candidateTaskId = sessionId.slice('walnut-task-'.length)
      const task = this.store?.getTask(candidateTaskId)
      if (task) {
        taskId = task.id
        channelId = task.channelId
      } else {
        taskId = candidateTaskId
      }
    } else if (sessionId.startsWith('walnut-sub-')) {
      const parentSession = String(agent?.session?.header?.parentSession ?? '')
      if (parentSession.startsWith('walnut-task-')) {
        const candidateTaskId = parentSession.slice('walnut-task-'.length)
        const task = this.store?.getTask(candidateTaskId)
        taskId = task ? task.id : candidateTaskId
        channelId = task?.channelId ?? null
      }
    } else if (sessionId) {
      const parentSession = String(agent?.session?.header?.parentSession ?? '')
      if (parentSession.startsWith('walnut-task-')) {
        const candidateTaskId = parentSession.slice('walnut-task-'.length)
        const task = this.store?.getTask(candidateTaskId)
        taskId = task ? task.id : candidateTaskId
        channelId = task?.channelId ?? null
      } else {
        const ch = this.store?.getChannelBySessionId(sessionId)
        if (ch) channelId = ch.id
      }
    }

    return { sessionId, taskId, channelId }
  }

  handleRequest(req) {
    if (this.disposing) {
      return Promise.resolve('unavailable')
    }
    if (req?.signal?.aborted) {
      return Promise.resolve('cancelled')
    }

    const id = `apr-${Date.now()}-${++this.seq}`
    const { sessionId, taskId, channelId } = this.#resolveContextIds(req?.agent)
    const toolName = String(req?.toolName ?? '')
    const rawDisplayReason = req?.displayReason
    const displayReasonText = typeof rawDisplayReason === 'string'
      ? rawDisplayReason
      : (rawDisplayReason && typeof rawDisplayReason === 'object'
        ? String(rawDisplayReason.zh ?? rawDisplayReason['zh-CN'] ?? rawDisplayReason['zh-Hant'] ?? rawDisplayReason.en ?? '')
        : '')
    const reason = (displayReasonText || String(req?.reason ?? '')).trim()
    const title = String(req?.title ?? '').trim() || (toolName ? `请求允许执行 ${toolName}` : '请求用户审批')
    const description = reason || (toolName ? `工具 ${toolName} 请求一次性执行许可` : '敏感操作需要你的确认')
    const argsPreview = typeof req?.argsPreview === 'string'
      ? req.argsPreview
      : (req?.args !== undefined ? JSON.stringify(req.args).slice(0, 300) : '')

    const entry = {
      id,
      sessionId,
      taskId,
      channelId,
      title,
      description,
      toolName,
      callId: req?.callId ?? null,
      reason,
      argsPreview,
      createdAt: Date.now(),
      status: 'pending',
    }

    return new Promise((resolve) => {
      let settled = false
      let timer = null
      const signal = req?.signal

      const onAbort = () => {
        finish('cancelled', { status: 'cancelled' })
      }

      const finish = (outcome, { status, note = '' } = {}) => {
        if (settled) return null
        settled = true
        if (timer) {
          clearTimeout(timer)
          timer = null
        }
        if (signal) {
          try { signal.removeEventListener('abort', onAbort) } catch {}
        }
        this.pending.delete(id)
        const resolvedEntry = {
          ...entry,
          status: status ?? (outcome === 'allowed-once' ? 'approved' : outcome),
          outcome,
          ...(note ? { note } : {}),
          resolvedAt: Date.now(),
        }
        this.ctx.emit('walnut/approval-updated', {
          action: 'resolved',
          approval: resolvedEntry,
        })
        resolve(outcome)
        return resolvedEntry
      }

      this.pending.set(id, { entry, finish })

      if (signal) {
        signal.addEventListener('abort', onAbort, { once: true })
      }

      timer = setTimeout(() => {
        finish('unavailable', { status: 'unavailable', note: 'timeout' })
      }, this.timeoutMs)
      timer.unref?.()

      this.ctx.emit('walnut/approval-updated', {
        action: 'requested',
        approval: { ...entry },
      })
    })
  }

  listPending() {
    return [...this.pending.values()]
      .map((item) => ({ ...item.entry }))
      .sort((a, b) => a.createdAt - b.createdAt)
  }

  respond(id, { approved, note = '' } = {}) {
    const record = this.pending.get(String(id ?? ''))
    if (!record) return null
    const isApproved = Boolean(approved)
    const outcome = isApproved ? 'allowed-once' : 'rejected'
    const status = isApproved ? 'approved' : 'rejected'
    const cleanNote = String(note ?? '').trim()
    return record.finish(outcome, { status, note: cleanNote })
  }

  dispose() {
    this.disposing = true
    if (this.unsub) {
      try { this.unsub() } catch {}
      this.unsub = null
    }
    for (const record of [...this.pending.values()]) {
      record.finish('unavailable', { status: 'unavailable', note: 'disposed' })
    }
    this.pending.clear()
  }
}

export function apply(ctx, config) {
  const hub = config?.hub
  if (!hub) {
    throw new Error('walnut-approval-bridge requires { hub }')
  }
  hub.attach()
  ctx.effect(() => () => {
    hub.dispose()
  }, 'walnut-approval-bridge')
}
