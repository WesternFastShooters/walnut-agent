import { randomBytes } from 'node:crypto'

export const name = 'walnut-trace-recorder'
export const inject = []

const UNVERIFIED_PHONE_TOOLS = new Set(['phone_intent'])
const PHONE_VERIFY_TOOLS = new Set(['phone_screen', 'phone_collect', 'phone_android_shell', 'phone_calendar_list', 'phone_run', 'phone_tap', 'phone_type', 'phone_scroll', 'phone_open'])
const VERIFIED_TEXT_RE = /(已静默保存并核验生效|已静默下发闹钟|已更新并核验生效)/
const UNVERIFIED_TEXT_RE = /(已尝试|未能二次核验|未启动|不可用|请.*确认|待确认|尚未在系统闹钟中核验到)/

function genId(prefix) {
  return `${prefix}-${Date.now().toString(36)}-${randomBytes(4).toString('hex')}`
}

function safeSummarize(value, maxLen = 400) {
  if (value === null || value === undefined) return ''
  if (typeof value === 'string') return value.replace(/\s+/g, ' ').trim().slice(0, maxLen)
  try {
    return JSON.stringify(value).slice(0, maxLen)
  } catch {
    return String(value).slice(0, maxLen)
  }
}

function extractTextFromBlocks(content) {
  if (typeof content === 'string') return content
  if (!Array.isArray(content)) return ''
  const parts = []
  for (const block of content) {
    if (!block) continue
    if (typeof block === 'string') parts.push(block)
    else if (typeof block.text === 'string') parts.push(block.text)
    else if (typeof block.content === 'string') parts.push(block.content)
  }
  return parts.join(' ').trim()
}

export function classifySessionActor(sessionId) {
  const sid = String(sessionId ?? '')
  if (sid.startsWith('walnut-ch-')) return 'frontdesk'
  if (sid.startsWith('walnut-task-')) return 'worker'
  if (sid.startsWith('walnut-sub-')) return 'subagent'
  if (sid.includes('schedule')) return 'schedule'
  return 'agent'
}

export function classifyToolActor(toolName) {
  const t = String(toolName ?? '').toLowerCase()
  if (t.startsWith('phone_')) return 'phone'
  if (t.startsWith('sandbox_') || t === 'bash' || t === 'shell' || t === 'exec') return 'sandbox'
  if (t.startsWith('mcp_') || t.startsWith('connector_') || t.startsWith('connect_')) return 'mcp'
  if (t.startsWith('web_')) return 'web'
  if (t.startsWith('task_') || t.startsWith('goal_') || t.startsWith('todo_')) return 'worker'
  if (t.startsWith('schedule_')) return 'schedule'
  if (t === 'skill' || t.startsWith('skill_')) return 'skill'
  return 'tool'
}

export function extractTaskIdFromSession(sessionId) {
  const sid = String(sessionId ?? '')
  if (sid.startsWith('walnut-task-')) return sid.slice('walnut-task-'.length)
  return ''
}

export function extractChannelIdFromSession(sessionId) {
  const sid = String(sessionId ?? '')
  if (!sid.startsWith('walnut-ch-')) return ''
  // e.g. walnut-ch-everything or walnut-ch-everything-w2
  const body = sid.slice('walnut-ch-'.length)
  return body.replace(/-w\d+$/, '')
}

export function classifyPhoneVerification(toolName, outputText, ok, bridgeEvidence = null) {
  if (ok === false) return 'error'
  const explicit = String(bridgeEvidence?.verification ?? '').trim()
  if (explicit === 'dispatched_unverified' || explicit === 'verified' || explicit === 'error') {
    return explicit
  }
  const t = String(toolName ?? '').toLowerCase()
  if (UNVERIFIED_PHONE_TOOLS.has(t)) {
    if (VERIFIED_TEXT_RE.test(String(outputText ?? ''))) return 'verified'
    if (bridgeEvidence?.verified === false) return 'dispatched_unverified'
    if (UNVERIFIED_TEXT_RE.test(String(outputText ?? ''))) return 'dispatched_unverified'
    if (t === 'phone_intent') return 'dispatched_unverified'
  }
  return 'ok'
}

export class WalnutTraceRecorder {
  constructor(ctx, store) {
    this.ctx = ctx
    this.store = store
    this.sessionToTrace = new Map()
    this.taskToTrace = new Map()
    this.channelToTrace = new Map()
    this.activeTurnSpan = new Map()
    this.activeToolSpan = new Map()
    this.activeCompactionSpan = new Map()
    this.disposers = []
  }

  start() {
    if (!this.ctx || !this.store) return this

    this.disposers.push(
      this.ctx.on('session/event', (session, event) => {
        try {
          this.#onSessionEvent(session, event)
        } catch {}
      }),
    )

    this.disposers.push(
      this.ctx.on('walnut/task-updated', (payload) => {
        try {
          this.#onTaskUpdated(payload)
        } catch {}
      }),
    )

    this.disposers.push(
      this.ctx.on('walnut/channel-turn', (payload) => {
        try {
          this.#onChannelTurn(payload)
        } catch {}
      }),
    )

    this.disposers.push(
      this.ctx.on('walnut/events-batch', (batch) => {
        try {
          const items = Array.isArray(batch) ? batch : []
          if (items.length === 0) return
          const traceId = genId('tr-ev')
          this.store.upsertTrace({
            traceId,
            rootKind: 'event',
            title: `事件批次 (${items.length} 条)`,
            status: 'ok',
          })
          this.store.addTraceSpan({
            spanId: genId('sp'),
            traceId,
            actor: 'event_hub',
            kind: 'event_batch',
            name: 'walnut/events-batch',
            status: 'ok',
            inputSummary: safeSummarize(items.map((e) => `${e.kind}:${e.source ?? ''}`)),
            endedAt: Date.now(),
          })
        } catch {}
      }),
    )

    this.disposers.push(
      this.ctx.on('walnut/rsi-dream-finished', (payload) => {
        try {
          const hasErr = Boolean(payload?.error || payload?.ok === false)
          const traceId = genId('tr-rsi')
          this.store.upsertTrace({
            traceId,
            rootKind: 'rsi',
            title: 'RSI Dream 自进化周期',
            status: hasErr ? 'error' : 'ok',
            hasError: hasErr,
            errorSummary: hasErr ? safeSummarize(payload?.error, 200) : '',
            endedAt: Date.now(),
          })
          this.store.addTraceSpan({
            spanId: genId('sp'),
            traceId,
            actor: 'rsi',
            kind: 'rsi_dream',
            name: 'walnut/rsi-dream-finished',
            status: hasErr ? 'error' : 'ok',
            errorMessage: hasErr ? safeSummarize(payload?.error, 300) : '',
            outputSummary: safeSummarize(payload, 500),
            endedAt: Date.now(),
          })
        } catch {}
      }),
    )

    this.disposers.push(
      this.ctx.on('walnut/rsi-rollback', (payload) => {
        try {
          const traceId = genId('tr-rsi')
          this.store.upsertTrace({
            traceId,
            rootKind: 'rsi',
            title: 'RSI 回滚触发',
            status: 'anomaly',
            hasAnomaly: true,
            errorSummary: safeSummarize(payload?.reason ?? payload, 200),
            endedAt: Date.now(),
          })
          this.store.addTraceSpan({
            spanId: genId('sp'),
            traceId,
            actor: 'rsi',
            kind: 'anomaly',
            name: 'walnut/rsi-rollback',
            status: 'dispatched_unverified',
            outputSummary: safeSummarize(payload, 500),
            endedAt: Date.now(),
          })
        } catch {}
      }),
    )

    this.disposers.push(
      this.ctx.on('walnut/approval-updated', (payload) => {
        try {
          const approval = payload?.approval ?? payload
          const taskId = String(approval?.taskId ?? '').trim()
          const sessionId = String(approval?.sessionId ?? '').trim()
          const traceId = this.getOrCreateTraceId({ sessionId, taskId, rootKind: 'approval', title: '审批流转' })
          const decision = String(approval?.decision ?? approval?.status ?? '')
          const isBlocked = decision === 'deny' || decision === 'rejected' || decision === 'timeout'
          this.store.addTraceSpan({
            spanId: genId('sp'),
            traceId,
            actor: 'approval',
            kind: 'approval',
            name: String(approval?.toolName ?? approval?.kind ?? 'approval'),
            sessionId,
            taskId,
            callId: String(approval?.callId ?? ''),
            status: isBlocked ? 'blocked' : 'ok',
            outputSummary: safeSummarize({ status: approval?.status, decision, reason: approval?.reason }),
            endedAt: Date.now(),
          })
        } catch {}
      }),
    )

    this.disposers.push(
      this.ctx.on('walnut/connect-updated', (payload) => {
        try {
          const card = payload?.card ?? payload
          const taskId = String(card?.taskId ?? '').trim()
          const traceId = this.getOrCreateTraceId({ taskId, rootKind: 'connect', title: `连接器授权:${card?.connectorId ?? ''}` })
          const status = String(card?.status ?? '')
          const isErr = status === 'failed' || status === 'denied' || status === 'expired'
          this.store.addTraceSpan({
            spanId: genId('sp'),
            traceId,
            actor: 'mcp',
            kind: 'connect',
            name: String(card?.connectorId ?? 'connector_auth'),
            taskId,
            status: isErr ? 'error' : 'ok',
            errorMessage: isErr ? safeSummarize(card?.error ?? status, 200) : '',
            outputSummary: safeSummarize({ status, connectorId: card?.connectorId }),
            endedAt: Date.now(),
          })
        } catch {}
      }),
    )

    return this
  }

  dispose() {
    for (const off of this.disposers) {
      try { off?.() } catch {}
    }
    this.disposers = []
  }

  getActiveTraceId({ sessionId = '', taskId = '', channelId = '' } = {}) {
    const cleanTask = String(taskId ?? '').trim()
    if (cleanTask && this.taskToTrace.has(cleanTask)) {
      return this.taskToTrace.get(cleanTask)
    }
    const cleanSession = String(sessionId ?? '').trim()
    if (cleanSession && this.sessionToTrace.has(cleanSession)) {
      return this.sessionToTrace.get(cleanSession)
    }
    const derivedTask = extractTaskIdFromSession(cleanSession)
    if (derivedTask && this.taskToTrace.has(derivedTask)) {
      const tid = this.taskToTrace.get(derivedTask)
      if (cleanSession) this.sessionToTrace.set(cleanSession, tid)
      return tid
    }
    const cleanChannel = String(channelId ?? '').trim() || extractChannelIdFromSession(cleanSession)
    if (cleanChannel && this.channelToTrace.has(cleanChannel)) {
      return this.channelToTrace.get(cleanChannel)
    }
    if (cleanTask) {
      const existing = this.store.getTraceByTaskId(cleanTask)
      if (existing?.traceId) {
        this.taskToTrace.set(cleanTask, existing.traceId)
        return existing.traceId
      }
    }
    return ''
  }

  getOrCreateTraceId({ sessionId = '', taskId = '', channelId = '', rootKind = 'chat', title = '' } = {}) {
    const existing = this.getActiveTraceId({ sessionId, taskId, channelId })
    if (existing) {
      if (taskId) this.taskToTrace.set(String(taskId), existing)
      if (sessionId) this.sessionToTrace.set(String(sessionId), existing)
      if (channelId) this.channelToTrace.set(String(channelId), existing)
      return existing
    }
    const traceId = genId('tr')
    const cleanTask = String(taskId ?? '').trim() || extractTaskIdFromSession(sessionId)
    const cleanChannel = String(channelId ?? '').trim() || extractChannelIdFromSession(sessionId)
    this.store.upsertTrace({
      traceId,
      rootKind,
      channelId: cleanChannel,
      taskId: cleanTask,
      sessionId: String(sessionId ?? '').trim(),
      title: String(title ?? '').slice(0, 200),
      status: 'running',
    })
    if (cleanTask) this.taskToTrace.set(cleanTask, traceId)
    if (sessionId) this.sessionToTrace.set(String(sessionId), traceId)
    if (cleanChannel) this.channelToTrace.set(cleanChannel, traceId)
    return traceId
  }

  bindTaskToTrace(taskId, traceId, { channelId = '', title = '', parentSpanId = '' } = {}) {
    const cleanTask = String(taskId ?? '').trim()
    if (!cleanTask) return ''
    const resolvedTraceId = String(traceId ?? '').trim()
      || this.getActiveTraceId({ channelId })
      || genId('tr-task')
    this.taskToTrace.set(cleanTask, resolvedTraceId)
    this.sessionToTrace.set(`walnut-task-${cleanTask}`, resolvedTraceId)
    if (channelId) this.channelToTrace.set(String(channelId), resolvedTraceId)
    this.store.upsertTrace({
      traceId: resolvedTraceId,
      rootKind: 'task',
      channelId,
      taskId: cleanTask,
      title,
      status: 'running',
    })
    this.store.addTraceSpan({
      spanId: genId('sp'),
      traceId: resolvedTraceId,
      parentSpanId,
      actor: 'frontdesk',
      kind: 'dispatch',
      name: 'task_dispatch',
      taskId: cleanTask,
      status: 'ok',
      outputSummary: safeSummarize({ taskId: cleanTask, title }),
      endedAt: Date.now(),
    })
    return resolvedTraceId
  }

  recordBridgeSpan({
    traceId = '',
    taskId = '',
    sessionId = '',
    callId = '',
    actor = 'phone',
    kind = 'phone_bridge',
    name = '',
    status = 'ok',
    errorCode = '',
    errorMessage = '',
    inputSummary = '',
    outputSummary = '',
    evidence = null,
    startedAt = Date.now(),
    endedAt = Date.now(),
  }) {
    const resolvedTraceId = String(traceId ?? '').trim()
      || this.getOrCreateTraceId({ sessionId, taskId, rootKind: actor, title: `${actor}:${name}` })
    const parentSpanId = callId ? (this.activeToolSpan.get(String(callId))?.spanId ?? '') : ''
    const spanId = this.store.addTraceSpan({
      spanId: genId('sp'),
      traceId: resolvedTraceId,
      parentSpanId,
      actor,
      kind,
      name,
      sessionId,
      taskId,
      callId,
      status,
      errorCode,
      errorMessage,
      inputSummary,
      outputSummary,
      evidence,
      startedAt,
      endedAt,
    })

    const flash = evidence?.mainScreenFlash
    if (flash && flash.flashed === true) {
      this.store.addTraceSpan({
        spanId: genId('sp-flash'),
        traceId: resolvedTraceId,
        parentSpanId: spanId || parentSpanId,
        actor: 'phone',
        kind: 'anomaly',
        name: 'main_screen_flash',
        sessionId,
        taskId,
        callId,
        status: 'dispatched_unverified',
        errorCode: 'MAIN_SCREEN_FLASH',
        errorMessage: `执行 ${name} 期间主屏瞬闪跳出 ${flash.flashedComponent || '其他应用'}（约 ${flash.flashDurationMs ?? 0}ms${flash.returnedToOrigin ? '，后自动切回' : '，未切回'}）`,
        evidence: flash,
        startedAt,
        endedAt,
      })
    }
    return spanId
  }

  /** 检查某任务是否存在未经核验且后续无成功核验的手机动作（用于拦截“假完成”）。 */
  getUnverifiedPhoneAction(taskId) {
    const cleanTask = String(taskId ?? '').trim()
    if (!cleanTask) return null
    const traceId = this.getActiveTraceId({ taskId: cleanTask })
    if (!traceId) return null
    const trace = this.store.getTrace(traceId)
    const spans = trace?.spans ?? []
    let lastUnverified = null
    let verifiedAfter = false
    for (const sp of spans) {
      if (sp.status === 'dispatched_unverified') {
        lastUnverified = sp
        verifiedAfter = false
      } else if (lastUnverified && (PHONE_VERIFY_TOOLS.has(sp.name) || sp.status === 'verified') && (sp.status === 'ok' || sp.status === 'verified')) {
        verifiedAfter = true
      }
    }
    return lastUnverified && !verifiedAfter ? lastUnverified : null
  }

  recordErrorSpan({
    traceId = '',
    actor = 'ui',
    kind = 'ui_error',
    name = 'error',
    channelId = '',
    taskId = '',
    sessionId = '',
    errorCode = '',
    errorMessage = '',
    evidence = null,
  }) {
    const resolvedTraceId = String(traceId ?? '').trim()
      || this.getOrCreateTraceId({ sessionId, taskId, channelId, rootKind: actor, title: `${actor}:${name}` })
    this.store.addTraceSpan({
      spanId: genId('sp'),
      traceId: resolvedTraceId,
      actor,
      kind,
      name,
      sessionId,
      taskId,
      status: 'error',
      errorCode,
      errorMessage,
      evidence,
      endedAt: Date.now(),
    })
    return resolvedTraceId
  }

  #onSessionEvent(session, event) {
    const sessionId = String(session?.id ?? '').trim()
    if (!sessionId || !event?.type) return
    const actor = classifySessionActor(sessionId)
    const taskId = extractTaskIdFromSession(sessionId)
    const channelId = extractChannelIdFromSession(sessionId)
    const seq = typeof event.seq === 'number' ? event.seq : null
    const parentSession = String(session?.header?.parentSession ?? '').trim()

    // 子 Agent 继承父会话 traceId
    if (!this.sessionToTrace.has(sessionId) && parentSession && this.sessionToTrace.has(parentSession)) {
      this.sessionToTrace.set(sessionId, this.sessionToTrace.get(parentSession))
    }

    if (event.type === 'user/message') {
      const text = extractTextFromBlocks(event.data?.content)
      if (actor === 'frontdesk') {
        // 前台用户新发消息 -> 开启新 trace_id
        const traceId = genId('tr-chat')
        this.sessionToTrace.set(sessionId, traceId)
        if (channelId) this.channelToTrace.set(channelId, traceId)
        this.store.upsertTrace({
          traceId,
          rootKind: 'chat',
          channelId,
          sessionId,
          title: text.slice(0, 120),
          status: 'running',
        })
      } else {
        const traceId = this.getOrCreateTraceId({ sessionId, taskId, channelId, rootKind: actor, title: text.slice(0, 120) })
        if (text) {
          this.store.upsertTrace({ traceId, title: text.slice(0, 120) })
        }
      }
      return
    }

    const traceId = this.getOrCreateTraceId({
      sessionId,
      taskId,
      channelId,
      rootKind: actor === 'frontdesk' ? 'chat' : actor,
    })

    if (event.type === 'turn/start') {
      const spanId = genId('sp-turn')
      this.activeTurnSpan.set(sessionId, spanId)
      this.store.addTraceSpan({
        spanId,
        traceId,
        actor,
        kind: 'turn',
        name: `${actor}:turn`,
        sessionId,
        sessionSeq: seq,
        taskId,
        status: 'running',
      })
      return
    }

    if (event.type === 'turn/end') {
      const spanId = this.activeTurnSpan.get(sessionId)
      this.activeTurnSpan.delete(sessionId)
      const reason = event.data?.reason ?? {}
      const isError = reason.kind === 'error'
      const isCanceled = reason.kind === 'abort' || reason.kind === 'canceled'
      const errObj = reason.error ?? null
      const errCode = String(errObj?.code ?? errObj?.failure?.code ?? (isError ? 'TURN_ERROR' : ''))
      const errMsg = isError ? safeSummarize(errObj?.message ?? errObj?.failure?.message ?? errObj, 350) : ''
      const status = isError ? 'error' : (isCanceled ? 'canceled' : 'ok')
      if (spanId) {
        this.store.finishTraceSpan(spanId, {
          status,
          errorCode: errCode,
          errorMessage: errMsg,
          outputSummary: safeSummarize({ reason: reason.kind }),
        })
      } else {
        this.store.addTraceSpan({
          spanId: genId('sp-turn'),
          traceId,
          actor,
          kind: 'turn',
          name: `${actor}:turn`,
          sessionId,
          sessionSeq: seq,
          taskId,
          status,
          errorCode: errCode,
          errorMessage: errMsg,
          endedAt: Date.now(),
        })
      }
      if (actor === 'frontdesk' && !this.taskToTrace.size) {
        this.store.upsertTrace({
          traceId,
          status: isError ? 'error' : 'ok',
          hasError: isError,
          errorSummary: errMsg,
          endedAt: Date.now(),
        })
      }
      return
    }

    if (event.type === 'llm/retry-started' || event.type === 'llm/retry') {
      const err = event.data?.error ?? event.data?.reason ?? ''
      this.store.addTraceSpan({
        spanId: genId('sp-retry'),
        traceId,
        parentSpanId: this.activeTurnSpan.get(sessionId) ?? '',
        actor,
        kind: 'llm_retry',
        name: event.type,
        sessionId,
        sessionSeq: seq,
        taskId,
        status: 'error',
        errorCode: String(event.data?.code ?? 'LLM_RETRY'),
        errorMessage: safeSummarize(err, 300),
        evidence: { attempt: event.data?.attempt, delayMs: event.data?.delayMs },
        endedAt: Date.now(),
      })
      return
    }

    if (event.type === 'tool/call') {
      const callId = String(event.data?.callId ?? event.data?.id ?? genId('call'))
      const toolName = String(event.data?.name ?? event.data?.tool ?? 'unknown_tool')
      const spanId = genId('sp-tool')
      const toolActor = classifyToolActor(toolName)
      this.activeToolSpan.set(callId, { spanId, traceId, toolName, toolActor, sessionId, taskId })
      this.store.addTraceSpan({
        spanId,
        traceId,
        parentSpanId: this.activeTurnSpan.get(sessionId) ?? '',
        actor: toolActor,
        kind: 'tool_call',
        name: toolName,
        sessionId,
        sessionSeq: seq,
        taskId,
        callId,
        status: 'running',
        inputSummary: safeSummarize(event.data?.input ?? event.data?.args ?? event.data?.arguments, 500),
      })
      return
    }

    if (event.type === 'tool/result') {
      const callId = String(event.data?.callId ?? event.data?.id ?? '')
      const pending = callId ? this.activeToolSpan.get(callId) : null
      if (callId) this.activeToolSpan.delete(callId)
      const toolName = pending?.toolName ?? String(event.data?.name ?? 'unknown_tool')
      const rawOutput = event.data?.output ?? event.data?.result ?? event.data?.content
      const outputText = typeof rawOutput === 'string'
        ? rawOutput
        : (extractTextFromBlocks(rawOutput) || safeSummarize(rawOutput, 500))
      const isErr = Boolean(
        event.data?.isError
        || event.data?.error
        || (rawOutput && typeof rawOutput === 'object' && rawOutput.ok === false),
      )

      // 若是受理 Agent 调用 task_dispatch，把新建 taskId 绑到同一根 traceId
      if (toolName === 'task_dispatch' && !isErr) {
        const parsedTaskId = (rawOutput && typeof rawOutput === 'object' && (rawOutput.taskId || rawOutput.task?.id))
          || (outputText.match(/"(?:taskId|id)"\s*:\s*"([^"]+)"/)?.[1] ?? '')
        if (parsedTaskId) {
          this.taskToTrace.set(String(parsedTaskId), traceId)
          this.sessionToTrace.set(`walnut-task-${parsedTaskId}`, traceId)
          this.store.upsertTrace({ traceId, taskId: String(parsedTaskId) })
        }
      }

      let status = isErr ? 'error' : 'ok'
      if (toolName.startsWith('phone_')) {
        status = classifyPhoneVerification(toolName, outputText, !isErr)
      }
      const errMsg = isErr ? safeSummarize(event.data?.error ?? outputText, 300) : ''

      if (pending?.spanId) {
        this.store.finishTraceSpan(pending.spanId, {
          status,
          errorCode: isErr ? 'TOOL_ERROR' : (status === 'dispatched_unverified' ? 'UNVERIFIED_DISPATCH' : ''),
          errorMessage: errMsg,
          outputSummary: outputText.slice(0, 500),
        })
      } else {
        this.store.addTraceSpan({
          spanId: genId('sp-tool'),
          traceId,
          parentSpanId: this.activeTurnSpan.get(sessionId) ?? '',
          actor: classifyToolActor(toolName),
          kind: 'tool_call',
          name: toolName,
          sessionId,
          sessionSeq: seq,
          taskId,
          callId,
          status,
          errorCode: isErr ? 'TOOL_ERROR' : '',
          errorMessage: errMsg,
          outputSummary: outputText.slice(0, 500),
          endedAt: Date.now(),
        })
      }
      return
    }

    if (event.type === 'compaction/start') {
      const spanId = genId('sp-cmp')
      this.activeCompactionSpan.set(sessionId, spanId)
      this.store.addTraceSpan({
        spanId,
        traceId,
        actor,
        kind: 'compaction',
        name: 'compaction',
        sessionId,
        sessionSeq: seq,
        taskId,
        status: 'running',
      })
      return
    }

    if (event.type === 'compaction/end') {
      const spanId = this.activeCompactionSpan.get(sessionId)
      this.activeCompactionSpan.delete(sessionId)
      if (spanId) {
        this.store.finishTraceSpan(spanId, { status: 'ok', outputSummary: safeSummarize(event.data, 300) })
      }
    }
  }

  #onTaskUpdated(payload) {
    const task = payload?.task
    if (!task?.id) return
    const taskId = String(task.id)
    const traceId = this.getOrCreateTraceId({
      taskId,
      channelId: String(task.channelId ?? ''),
      rootKind: 'task',
      title: String(task.title ?? ''),
    })

    const state = String(task.status ?? '')
    const isTerminal = state === 'ready' || state === 'failed' || state === 'canceled'
    const isErr = state === 'failed'

    // 检测假完成：任务标为 ready，但 trace 中存在 dispatched_unverified 手机动作且后续无成功核验
    let unverifiedAnomaly = null
    if (state === 'ready') {
      const trace = this.store.getTrace(traceId)
      const spans = trace?.spans ?? []
      let lastUnverified = null
      let verifiedAfter = false
      for (const sp of spans) {
        if (sp.status === 'dispatched_unverified') {
          lastUnverified = sp
          verifiedAfter = false
        } else if (lastUnverified && PHONE_VERIFY_TOOLS.has(sp.name) && sp.status === 'ok') {
          verifiedAfter = true
        }
      }
      if (lastUnverified && !verifiedAfter) {
        unverifiedAnomaly = `任务汇报已完成，但手机动作 ${lastUnverified.name} 未经核验（${lastUnverified.outputSummary || lastUnverified.errorCode || 'dispatched_unverified'}）`
        this.store.addTraceSpan({
          spanId: genId('sp-anom'),
          traceId,
          actor: 'worker',
          kind: 'anomaly',
          name: 'unverified_completion',
          taskId,
          status: 'dispatched_unverified',
          errorCode: 'UNVERIFIED_COMPLETION',
          errorMessage: unverifiedAnomaly,
          evidence: {
            unverifiedSpanId: lastUnverified.spanId,
            unverifiedTool: lastUnverified.name,
            taskStatus: state,
          },
          endedAt: Date.now(),
        })
      }
    }

    if (isTerminal) {
      this.store.addTraceSpan({
        spanId: genId('sp-task'),
        traceId,
        actor: 'worker',
        kind: 'task_report',
        name: `task:${state}`,
        taskId,
        status: isErr ? 'error' : (unverifiedAnomaly ? 'dispatched_unverified' : 'ok'),
        errorCode: isErr ? 'TASK_FAILED' : (unverifiedAnomaly ? 'UNVERIFIED_COMPLETION' : ''),
        errorMessage: isErr ? safeSummarize(task.summary || task.lastMessage, 300) : (unverifiedAnomaly || ''),
        outputSummary: safeSummarize(task.summary || task.lastMessage, 400),
        endedAt: Date.now(),
      })
      this.store.upsertTrace({
        traceId,
        taskId,
        status: isErr ? 'error' : (unverifiedAnomaly ? 'anomaly' : 'ok'),
        hasError: isErr,
        hasAnomaly: Boolean(unverifiedAnomaly),
        errorSummary: isErr ? safeSummarize(task.summary || task.lastMessage, 200) : (unverifiedAnomaly || ''),
        endedAt: Date.now(),
      })
    }
  }

  #onChannelTurn(payload) {
    if (!payload || payload.status !== 'error') return
    const channelId = String(payload.channelId ?? '')
    this.recordErrorSpan({
      traceId: payload.traceId ?? '',
      actor: 'ui',
      kind: 'ui_error',
      name: 'channel_turn_error',
      channelId,
      errorCode: String(payload.errorCode ?? 'TURN_ERROR'),
      errorMessage: String(payload.error || payload.userMessage || '前端对话回合错误'),
      evidence: {
        retryable: payload.retryable,
        actionHint: payload.actionHint,
      },
    })
  }
}

export function apply(ctx, options = {}) {
  const recorder = new WalnutTraceRecorder(ctx, options.store)
  recorder.start()
  ctx.on('dispose', () => recorder.dispose())
  return recorder
}
