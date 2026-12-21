import { defineTool } from '@deepseek-ai/dsh-tools'
import { classifyPhoneVerification } from './trace-recorder.mjs'

export const name = 'walnut-phone-tools'
export const inject = ['tools']

export const DEFAULT_FRONTDESK_PHONE_TIMEOUT_MS = 1500

export const FRONTDESK_PHONE_TOOLS = [
  'phone_calendar_list',
  'phone_location',
  'phone_system_state',
  'phone_contacts_search',
]

export const WORKER_PHONE_TOOLS = [
  'phone_intent',
  'phone_calendar_list',
  'phone_sms_list',
  'phone_contacts_search',
  'phone_call_log',
  'phone_location',
  'phone_system_state',
  'phone_recorder',
  'phone_apps',
  'phone_open',
  'phone_screen',
  'phone_collect',
  'phone_tap',
  'phone_type',
  'phone_scroll',
  'phone_key',
  'phone_tap_xy',
  'phone_run',
  'phone_handoff',
  'phone_clipboard',
  'phone_notify',
  'phone_android_shell',
  'phone_task',
  'phone_photos_recent',
  'phone_photo_view',
]

const SCREEN_LOCK_TOOLS = new Set([
  'phone_open',
  'phone_screen',
  'phone_collect',
  'phone_tap',
  'phone_type',
  'phone_scroll',
  'phone_key',
  'phone_tap_xy',
  'phone_run',
  'phone_handoff',
])

const UNCONFIGURED_MSG =
  '当前未连接 Android 手机桥接服务（WALNUT_PHONE_BRIDGE_URL 未配置）。请确认在 Android 端 Walnut 服务内运行，或正确配置本地桥接后再试。'

function textResult(text) {
  return [{ type: 'text', text }]
}

function summarizeAction(tool, args = {}) {
  switch (tool) {
    case 'phone_apps':
      return args.query ? `查询应用：${args.query}` : '列出已安装应用'
    case 'phone_open':
      return args.url ? `打开链接：${args.url}` : `打开应用：${args.app ?? ''}`
    case 'phone_screen':
      return args.image ? '读取屏幕并截图' : '读取当前屏幕'
    case 'phone_collect':
      return `自动翻页收集列表 #${args.list ?? ''}`
    case 'phone_tap':
      return `${args.long ? '长按' : '点击'} ${args.text || (args.id !== undefined ? `#${args.id}` : '目标')}`
    case 'phone_type':
      return `输入文本到 ${args.target_text || (args.id !== undefined ? `#${args.id}` : '输入框')}`
    case 'phone_scroll':
      return `向${args.direction ?? 'down'}滚动屏幕`
    case 'phone_key':
      return `按键：${args.key ?? ''}`
    case 'phone_tap_xy': {
      const act = args.action ?? 'tap'
      return act === 'swipe'
        ? `坐标滑动 (${args.x},${args.y})→(${args.x2},${args.y2})`
        : `坐标${act === 'long' ? '长按' : '点击'} (${args.x},${args.y})`
    }
    case 'phone_run':
      return `执行多步计划（${Array.isArray(args.steps) ? args.steps.length : 0} 步）`
    case 'phone_handoff':
      return `等待用户人工接管：${args.reason ?? ''}`
    case 'phone_clipboard':
      return args.set !== undefined ? '写入手机剪贴板' : '读取手机剪贴板'
    case 'phone_notify':
      return `发送手机通知：${args.title ?? ''}`
    case 'phone_android_shell': {
      const cmd = String(args.command ?? '').trim().replace(/\s+/g, ' ')
      return `执行 Android Shell：${cmd.length > 40 ? `${cmd.slice(0, 40)}…` : cmd}`
    }
    case 'phone_task': {
      const g = String(args.goal ?? '').trim().replace(/\s+/g, ' ')
      return `委派手机操作子任务：${g.length > 40 ? `${g.slice(0, 40)}…` : g}`
    }
    case 'phone_photos_recent':
      return `查看最近相册照片（最多 ${args.limit ?? 20} 张）`
    case 'phone_photo_view':
      return `查看相册照片 #${args.id ?? ''}`
    case 'phone_sms_list':
      return args.query ? `查询短信：${args.query}` : '查看最近短信（只读）'
    case 'phone_contacts_search':
      return args.query ? `查询通讯录：${args.query}` : '查询通讯录（只读）'
    case 'phone_call_log':
      return args.missed_only ? '查看未接来电（只读）' : (args.query ? `查询通话记录：${args.query}` : '查看近期通话记录（只读）')
    case 'phone_location':
      return '查询当前位置（按需只读）'
    case 'phone_system_state':
      return args.action === 'set_dnd'
        ? `${args.dnd_enabled ? '开启' : '关闭'}勿扰模式`
        : args.action === 'open_settings'
          ? `打开系统设置：${args.target ?? ''}`
          : '查询系统状态（电量/勿扰/蓝牙/Wi-Fi）'
    case 'phone_recorder':
      return args.action === 'open_record' ? '拉起录音机界面' : '查看最近录音列表（只读）'
    default:
      return tool
  }
}

function normalizeToolResponse(raw) {
  if (!raw || typeof raw !== 'object') {
    return {
      ok: true,
      text: String(raw ?? ''),
      screenId: '',
      appName: '',
      packageName: '',
      frameSeq: 0,
      screenMode: 'main',
      pendingPrompt: null,
      handoffReason: null,
      status: null,
      imageBase64: null,
      imageMime: null,
    }
  }
  const ok = raw.ok !== false
  const text = typeof raw.text === 'string' && raw.text
    ? raw.text
    : typeof raw.screenText === 'string' && raw.screenText
      ? raw.screenText
      : typeof raw.message === 'string' && raw.message
        ? raw.message
        : raw.error
          ? String(raw.error)
          : JSON.stringify(raw)
  const imageBase64 = typeof raw.imageBase64 === 'string' && raw.imageBase64.length > 0
    ? raw.imageBase64
    : null
  const imageMime = imageBase64
    ? String(raw.imageMime ?? 'image/jpeg')
    : null
  return {
    ok,
    text,
    screenId: String(raw.screenId ?? raw.screen ?? ''),
    appName: String(raw.appName ?? ''),
    packageName: String(raw.packageName ?? ''),
    frameSeq: Number.isFinite(Number(raw.frameSeq)) ? Math.trunc(Number(raw.frameSeq)) : 0,
    screenMode: raw.screenMode === 'virtual' ? 'virtual' : 'main',
    pendingPrompt: raw.pendingPrompt ?? raw.pendingConfirmation ?? null,
    handoffReason: raw.handoffReason ?? null,
    status: raw.status ?? null,
    imageBase64,
    imageMime,
  }
}

const IMAGE_ATTACHMENT_SCHEMA = {
  type: 'object',
  additionalProperties: false,
  properties: {
    attachmentId: { type: 'string', required: true },
    mediaType: { type: 'string', required: true },
    bytes: { type: 'integer', required: true },
    width: { type: 'integer', required: true },
    height: { type: 'integer', required: true },
    name: { type: 'string' },
  },
}

function renderTextAndOptionalImage(text, ok, image) {
  const blocks = [{ type: 'text', text }]
  if (ok && image) {
    blocks.push({
      type: 'image',
      attachment: {
        attachmentId: image.attachmentId,
        mediaType: image.mediaType,
        bytes: image.bytes,
        width: image.width,
        height: image.height,
        ...(image.name ? { name: image.name } : {}),
      },
    })
  }
  return blocks
}

const STANDARD_PHONE_OUTPUT = {
  schema: {
    type: 'object',
    additionalProperties: false,
    properties: {
      ok: { type: 'boolean', required: true },
      text: { type: 'string', required: true },
      screenId: { type: 'string', required: true },
      appName: { type: 'string', required: true },
      frameSeq: { type: 'integer', required: true },
      hasImage: { type: 'boolean' },
    },
  },
  render: (_args, value) => textResult(value.text),
}

const PHONE_SCREEN_OUTPUT = {
  schema: {
    type: 'object',
    additionalProperties: false,
    properties: {
      ok: { type: 'boolean', required: true },
      text: { type: 'string', required: true },
      screenId: { type: 'string', required: true },
      appName: { type: 'string', required: true },
      frameSeq: { type: 'integer', required: true },
      hasImage: { type: 'boolean' },
      image: IMAGE_ATTACHMENT_SCHEMA,
    },
  },
  render: (_args, value) => renderTextAndOptionalImage(value.text, value.ok, value.image),
}

const PHOTO_VIEW_OUTPUT = {
  schema: {
    type: 'object',
    additionalProperties: false,
    properties: {
      ok: { type: 'boolean', required: true },
      text: { type: 'string', required: true },
      photoId: { type: 'string', required: true },
      errorCode: { type: 'string' },
      image: IMAGE_ATTACHMENT_SCHEMA,
    },
  },
  render: (_args, value) => renderTextAndOptionalImage(value.text, value.ok, value.image),
}

const PHONE_TASK_OUTPUT = {
  schema: {
    type: 'object',
    additionalProperties: false,
    properties: {
      ok: { type: 'boolean', required: true },
      text: { type: 'string', required: true },
      sessionId: { type: 'string', required: true },
      errorCode: { type: 'string' },
    },
  },
  render: (_args, value) => textResult(value.text),
}

function tryParseJsonObject(text) {
  if (typeof text !== 'string' || !text.trim().startsWith('{')) return null
  try {
    const parsed = JSON.parse(text)
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : null
  } catch {
    return null
  }
}

function stripDataUrlPrefix(rawBase64, fallbackMime) {
  const str = String(rawBase64 ?? '').trim()
  const match = /^data:(image\/[a-zA-Z0-9.+-]+);base64,(.+)$/s.exec(str)
  if (match) {
    return { mime: match[1].toLowerCase(), base64: match[2].trim() }
  }
  return { mime: fallbackMime, base64: str }
}

async function saveVisionImageAttachment(agentCtx, { imageBase64, imageMime, widthHint, heightHint, name }) {
  if (!imageBase64) return null
  const { mime, base64 } = stripDataUrlPrefix(imageBase64, imageMime)
  const buf = Buffer.from(base64, 'base64')
  if (!buf || buf.length === 0) {
    throw new Error('图像内容为空或 Base64 无效')
  }

  const normalizedMime = mime === 'image/jpg' ? 'image/jpeg' : mime
  const mediaType = ['image/jpeg', 'image/png', 'image/webp', 'image/gif'].includes(normalizedMime)
    ? normalizedMime
    : 'image/jpeg'

  const attachments = typeof agentCtx?.get === 'function' ? agentCtx.get('attachments') : null
  if (!attachments || typeof attachments.saveImage !== 'function') {
    throw new Error('AttachmentStore（ctx.attachments）未挂载，无法持久化视觉图片')
  }

  const wHint = Number.isFinite(Number(widthHint)) && Math.trunc(Number(widthHint)) > 0
    ? Math.trunc(Number(widthHint))
    : undefined
  const hHint = Number.isFinite(Number(heightHint)) && Math.trunc(Number(heightHint)) > 0
    ? Math.trunc(Number(heightHint))
    : undefined

  const saved = await attachments.saveImage({
    data: new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength),
    mediaType,
    ...(name ? { name } : {}),
    ...(wHint ? { widthHint: wHint } : {}),
    ...(hHint ? { heightHint: hHint } : {}),
  })
  if (!saved?.attachmentId) {
    throw new Error('AttachmentStore.saveImage 未返回有效 attachmentId')
  }

  return {
    attachmentId: String(saved.attachmentId),
    mediaType: String(saved.mediaType),
    bytes: Math.trunc(Number(saved.bytes)),
    width: Math.trunc(Number(saved.width)),
    height: Math.trunc(Number(saved.height)),
    ...(saved.name ? { name: String(saved.name) } : {}),
  }
}

export function traceTarget(tool, args = {}) {
  const pick = (value) => (value === undefined || value === null ? '' : String(value).trim().slice(0, 80))
  switch (tool) {
    case 'phone_tap':
      return pick(args.text || (args.id !== undefined ? `#${args.id}` : ''))
    case 'phone_screen':
    case 'phone_collect':
      return pick(args.list !== undefined ? `list#${args.list}` : '')
    case 'phone_open':
      return pick(args.app || '')
    case 'phone_scroll':
      return pick(args.direction ?? 'down')
    case 'phone_key':
      return pick(args.key ?? '')
    case 'phone_intent':
      return pick(args.kind ?? '')
    case 'phone_system_state':
      return pick(args.action ?? '')
    default:
      // 绝不记输入文字与屏幕全文，只留工具名
      return ''
  }
}

/**
 * 人工接管示范的轨迹摘要：只留「为什么交给用户」与用户的备注（端侧回传的「备注：…」），
 * 经过脱敏与限长；绝不记屏幕全文。
 */
export function handoffDemoTarget(args = {}, resultText = '') {
  const reason = String(args?.reason ?? '').trim().slice(0, 60)
  const noteMatch = String(resultText ?? '').match(/备注[：:]\s*([^）)\n]{1,80})/)
  const note = noteMatch ? noteMatch[1].trim() : ''
  const raw = [reason ? `接管原因：${reason}` : '', note ? `用户备注：${note}` : ''].filter(Boolean).join('；')
  return raw
    .replace(/\b\d{6,}\b/g, '<已脱敏>')
    .replace(/(密码|验证码|password)\s*[:：=]?\s*\S+/gi, '$1<已脱敏>')
    .slice(0, 150)
}

function shortErrorSummary(text) {
  const line = String(text ?? '')
    .split(/\r?\n/)
    .map((l) => l.trim())
    .find(Boolean)
  if (!line) return '操作失败'
  return line.length > 60 ? `${line.slice(0, 60)}…` : line
}

async function runWorkerPhoneTool({ agentCtx, tool, args, task, bridge, liveHub, signal, cachePreview = true, attachImage = false, store = null, traceRecorder = null, callId = '' }) {
  const taskId = task?.id
  const startedAt = Date.now()
  const activeTraceId = traceRecorder?.getActiveTraceId({ taskId }) || ''
  if (!bridge?.isConfigured()) {
    traceRecorder?.recordBridgeSpan({
      traceId: activeTraceId,
      taskId: taskId ?? '',
      callId,
      actor: 'phone',
      kind: 'phone_bridge',
      name: tool,
      status: 'error',
      errorCode: 'PHONE_BRIDGE_UNCONFIGURED',
      errorMessage: UNCONFIGURED_MSG,
      inputSummary: traceTarget(tool, args),
      startedAt,
      endedAt: Date.now(),
    })
    return {
      ok: false,
      text: UNCONFIGURED_MSG,
      screenId: '',
      appName: '',
      frameSeq: 0,
    }
  }

  const summary = summarizeAction(tool, args)
  const needsLiveScreenCard = SCREEN_LOCK_TOOLS.has(tool)
  if (liveHub && taskId && needsLiveScreenCard) {
    liveHub.bindTaskCard(taskId)
  }

  if (liveHub && taskId && needsLiveScreenCard) {
    await liveHub.acquireMainScreen(taskId, signal)
  }

  let step = null
  let stopPolling = () => {}

  if (liveHub && taskId && needsLiveScreenCard) {
    liveHub.updateState(taskId, {
      status: tool === 'phone_handoff' ? 'handoff' : 'running',
      currentAction: summary,
      ...(tool === 'phone_handoff' ? { handoffReason: String(args.reason ?? '') } : {}),
    })
    step = liveHub.appendStep(taskId, { tool, summary, status: 'running' })
    stopPolling = liveHub.startToolStatePolling(taskId)
  }

  try {
    const raw = await bridge.callTool({
      taskId,
      tool,
      args,
      traceId: activeTraceId,
      callId,
      signal,
    })
    const normalized = normalizeToolResponse(raw)
    const bridgeEvidence = (raw && typeof raw === 'object' && raw.traceEvidence && typeof raw.traceEvidence === 'object')
      ? raw.traceEvidence
      : {}

    // Never leak imageBase64 into SSE phone.state; decode into binary preview cache only for screen tools.
    if (cachePreview && liveHub && taskId && normalized.imageBase64) {
      try {
        const buf = Buffer.from(normalized.imageBase64, 'base64')
        if (buf.length > 0) {
          liveHub.cacheFrame(taskId, {
            buffer: buf,
            contentType: normalized.imageMime || 'image/jpeg',
            frameSeq: normalized.frameSeq,
          })
        }
      } catch {}
    }

    if (liveHub && taskId) {
      const errorHint = !normalized.ok ? shortErrorSummary(normalized.text) : ''
      if (step) {
        liveHub.finishStep(taskId, step.id, {
          status: normalized.ok ? 'done' : 'failed',
          ...(!normalized.ok ? { summary: `${summary} · ${errorHint}` } : {}),
        })
      }
      liveHub.updateState(taskId, {
        status: normalized.pendingPrompt
          ? 'confirm'
          : normalized.handoffReason
            ? 'handoff'
            : 'running',
        screenMode: normalized.screenMode,
        ...(normalized.appName ? { appName: normalized.appName } : {}),
        ...(normalized.packageName ? { packageName: normalized.packageName } : {}),
        currentAction: normalized.ok ? summary : errorHint,
        ...(normalized.frameSeq > 0 ? { frameSeq: normalized.frameSeq } : {}),
        pendingPrompt: normalized.pendingPrompt,
        handoffReason: normalized.handoffReason,
      })
    }

    const out = {
      ok: normalized.ok,
      text: normalized.text,
      screenId: normalized.screenId,
      appName: normalized.appName,
      frameSeq: normalized.frameSeq,
    }
    if (traceRecorder) {
      try {
        const verificationStatus = classifyPhoneVerification(tool, normalized.text, normalized.ok, bridgeEvidence)
        traceRecorder.recordBridgeSpan({
          traceId: activeTraceId,
          taskId: taskId ?? '',
          callId,
          actor: 'phone',
          kind: 'phone_bridge',
          name: tool,
          status: verificationStatus,
          errorCode: !normalized.ok
            ? 'PHONE_TOOL_ERROR'
            : (verificationStatus === 'dispatched_unverified' ? 'UNVERIFIED_DISPATCH' : ''),
          errorMessage: !normalized.ok
            ? String(normalized.text ?? '').slice(0, 300)
            : (verificationStatus === 'dispatched_unverified' ? `手机动作 ${tool} 已发出但未经核验` : ''),
          inputSummary: traceTarget(tool, args),
          outputSummary: String(normalized.text ?? '').slice(0, 400),
          evidence: {
            ...bridgeEvidence,
            appName: normalized.appName || bridgeEvidence.appName || '',
            packageName: normalized.packageName || bridgeEvidence.packageName || '',
            screenMode: normalized.screenMode || bridgeEvidence.screenMode || '',
            screenId: normalized.screenId || '',
            frameSeq: normalized.frameSeq || 0,
            hasImage: Boolean(normalized.imageBase64),
          },
          startedAt,
          endedAt: Date.now(),
        })
      } catch {}
    }
    if (store) {
      try {
        store.addPhoneTrace({
          taskId: taskId ?? null,
          tool,
          appName: normalized.appName ?? '',
          target: traceTarget(tool, args),
          ok: normalized.ok,
          errorCode: normalized.ok ? '' : String(normalized.text ?? '').slice(0, 60),
        })
        // 人工接管并点「继续」= 用户亲手示范了一段：记一条教学样本轨迹，复盘时可据此把「接管后办成」提炼成技能
        if (tool === 'phone_handoff' && normalized.ok) {
          store.addPhoneTrace({
            taskId: taskId ?? null,
            tool: 'user_demo',
            appName: normalized.appName ?? '',
            target: handoffDemoTarget(args, normalized.text),
            ok: true,
          })
        }
      } catch {}
    }
    if (normalized.imageBase64) {
      out.hasImage = true
      if (attachImage && Boolean(args?.image) && normalized.ok) {
        const ext = normalized.imageMime === 'image/png'
          ? 'png'
          : normalized.imageMime === 'image/webp'
            ? 'webp'
            : normalized.imageMime === 'image/gif'
              ? 'gif'
              : 'jpg'
        const shotName = `screen-${normalized.screenId || normalized.frameSeq || 'capture'}.${ext}`
        out.image = await saveVisionImageAttachment(agentCtx, {
          imageBase64: normalized.imageBase64,
          imageMime: normalized.imageMime,
          name: shotName,
        })
      }
    }
    return out
  } catch (err) {
    const errMsg = err?.message ?? String(err)
    if (liveHub && taskId) {
      if (step) {
        liveHub.finishStep(taskId, step.id, {
          status: err?.name === 'AbortError' ? 'canceled' : 'failed',
        })
      }
      liveHub.updateState(taskId, {
        currentAction: '',
        pendingPrompt: null,
        handoffReason: null,
      })
    }
    if (traceRecorder) {
      try {
        traceRecorder.recordBridgeSpan({
          traceId: activeTraceId,
          taskId: taskId ?? '',
          callId,
          actor: 'phone',
          kind: 'phone_bridge',
          name: tool,
          status: err?.name === 'AbortError' ? 'canceled' : 'error',
          errorCode: err?.name === 'AbortError' ? 'ABORTED' : 'PHONE_BRIDGE_EXCEPTION',
          errorMessage: String(errMsg).slice(0, 300),
          inputSummary: traceTarget(tool, args),
          startedAt,
          endedAt: Date.now(),
        })
      } catch {}
    }
    if (store) {
      try {
        store.addPhoneTrace({
          taskId: taskId ?? null,
          tool,
          appName: '',
          target: traceTarget(tool, args),
          ok: false,
          errorCode: err?.name === 'AbortError' ? 'aborted' : String(errMsg).slice(0, 60),
        })
      } catch {}
    }
    return {
      ok: false,
      text: `手机操作 ${tool} 失败：${errMsg}`,
      screenId: '',
      appName: '',
      frameSeq: 0,
    }
  } finally {
    stopPolling()
  }
}

function buildFrontdeskSignal(callerSignal, timeoutMs = DEFAULT_FRONTDESK_PHONE_TIMEOUT_MS) {
  const ms = Number(timeoutMs)
  if (!Number.isFinite(ms) || ms <= 0) {
    return { signal: callerSignal, dispose() {} }
  }
  const ac = new AbortController()
  const timer = setTimeout(() => {
    ac.abort(new Error(`前台手机只读查询超时（>${ms}ms）`))
  }, ms)
  if (typeof timer.unref === 'function') timer.unref()

  const onCallerAbort = () => ac.abort(callerSignal?.reason ?? new Error('Aborted'))
  if (callerSignal) {
    if (callerSignal.aborted) {
      clearTimeout(timer)
      ac.abort(callerSignal.reason ?? new Error('Aborted'))
    } else {
      callerSignal.addEventListener('abort', onCallerAbort, { once: true })
    }
  }
  return {
    signal: ac.signal,
    dispose() {
      clearTimeout(timer)
      if (callerSignal) callerSignal.removeEventListener('abort', onCallerAbort)
    },
  }
}

/**
 * 前台与后台手机工具分层：
 * - 根作用域（前台可见）：仅注册 4 把纯只读、无屏幕锁、带 1.5s 短超时的手机感知工具
 *   （phone_calendar_list / phone_location / phone_system_state(仅get) / phone_contacts_search）；
 * - 后台 Worker 作用域：通过 `registerWorkerPhoneTools` 覆写并补齐全部 24 把手机操控与读写工具，
 *   保持屏幕操控（Phone Use）与前台物理隔离。
 */
export function apply(ctx, config) {
  const bridge = config?.bridge
  if (!bridge) {
    throw new Error('walnut-phone-tools requires { bridge }')
  }
  const timeoutMs = config?.frontdeskTimeoutMs ?? DEFAULT_FRONTDESK_PHONE_TIMEOUT_MS

  const callReadOnly = async (tool, args, exec, failPrefix) => {
    if (!bridge?.isConfigured()) {
      return { ok: false, text: UNCONFIGURED_MSG }
    }
    const fused = buildFrontdeskSignal(exec?.signal, timeoutMs)
    try {
      const raw = await bridge.callTool({
        tool,
        args,
        signal: fused.signal,
      })
      const normalized = normalizeToolResponse(raw)
      return { ok: normalized.ok, text: normalized.text }
    } catch (err) {
      return { ok: false, text: `${failPrefix}：${err?.message ?? String(err)}` }
    } finally {
      fused.dispose()
    }
  }

  ctx.tools.register(defineTool({
    name: 'phone_calendar_list',
    description: '按手机时区只读查询 Android 本地日历日程（展开重复事件，不接管屏幕）。',
    parameters: {
      start_date: { type: 'string', description: '起始日期（含，YYYY-MM-DD），默认今天开始' },
      end_date: { type: 'string', description: '结束日期（不含，YYYY-MM-DD），默认未来 7 天' },
      limit: { type: 'integer', description: '可选：最多返回条数' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    execute: (args, exec) => callReadOnly('phone_calendar_list', args, exec, '读取手机日历失败'),
  }))

  ctx.tools.register(defineTool({
    name: 'phone_contacts_search',
    description: '只读查询手机通讯录（按姓名或号码查找真人映射，严禁修改通讯录）。',
    parameters: {
      query: { type: 'string', required: true, description: '联系人姓名或电话号码关键词' },
      limit: { type: 'integer', description: '最多返回条数（1~50），默认 20' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    execute: (args, exec) => callReadOnly('phone_contacts_search', args, exec, '查询通讯录失败'),
  }))

  ctx.tools.register(defineTool({
    name: 'phone_location',
    description: '按需单次只读查询手机当前位置（不跑后台轨迹，不修改系统定位开关）。',
    parameters: {},
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    execute: (args, exec) => callReadOnly('phone_location', args, exec, '获取当前位置失败'),
  }))

  ctx.tools.register(defineTool({
    name: 'phone_system_state',
    description: '只读查询手机当前系统状态（电量/勿扰/蓝牙/Wi-Fi）；如需修改勿扰或打开设置页请派发后台任务。',
    parameters: {
      action: {
        type: 'string',
        enum: ['get'],
        description: '仅支持 get（只读查询当前手机状态）',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    execute: (args, exec) => callReadOnly('phone_system_state', { action: 'get' }, exec, '查询手机状态失败'),
  }))
}

const SELECTOR_OR_STRING_SCHEMA = {
  oneOf: [
    { type: 'string' },
    { type: 'object', additionalProperties: true },
  ],
}

const CONDITION_OR_STRING_SCHEMA = {
  oneOf: [
    { type: 'string' },
    { type: 'object', additionalProperties: true },
  ],
}

/**
 * 仅向 Worker（及可选 Subagent）作用域注入完整 19 把 DSH-Go 手机工具集（物理隔离 Frontdesk）。
 * 工具 Schema 固定不变以最大化 KV Cache 命中率。
 * 当 `includePhoneTask` 为 false（如在 phone_task 子 Agent 内部）时，绝不注册 `phone_task`，杜绝递归。
 */
export function registerWorkerPhoneTools(
  agentCtx,
  {
    task,
    bridge,
    liveHub,
    runPhoneSubagent = null,
    includePhoneTask = true,
    store = null,
    traceRecorder = null,
  },
) {
  const registeredNames = new Set()
  const registerOnce = (definition) => {
    if (registeredNames.has(definition.name)) return
    registeredNames.add(definition.name)
    agentCtx.tools.register(definition)
  }

  const execWith = (toolName, opts = {}) => async (args, exec) => runWorkerPhoneTool({
    agentCtx,
    tool: toolName,
    args,
    task,
    bridge,
    liveHub,
    store,
    traceRecorder,
    callId: String(exec?.callId ?? ''),
    signal: exec?.signal,
    ...opts,
  })

  registerOnce(defineTool({
    name: 'phone_intent',
    description: '用系统意图把事务交给处理应用（不接管屏幕、立即返回）：设闹钟(alarm)、关闹钟(alarm_dismiss)、闹钟贪睡(alarm_snooze)、看闹钟列表(alarms_show)、设倒计时(timer)、取消倒计时(timer_dismiss)、看计时器列表(timers_show)、新建日程(calendar，有写权限时静默落盘)、拨号盘(dial)、短信草稿(sms_draft)、邮件草稿(email_draft)、新建联系人(contact_insert)、分享(share)、导航(navigate)或打开系统设置页(settings)。',
    parameters: {
      kind: {
        type: 'string',
        enum: [
          'alarm', 'alarm_dismiss', 'alarm_snooze', 'alarms_show',
          'timer', 'timer_dismiss', 'timers_show',
          'calendar', 'dial', 'sms_draft', 'email_draft', 'contact_insert', 'share', 'navigate', 'settings',
        ],
        description: 'Intent 类型：alarm / alarm_dismiss / alarm_snooze / alarms_show / timer / timer_dismiss / timers_show / calendar / dial / sms_draft / email_draft / contact_insert / share / navigate / settings',
        required: true,
      },
      hour: { type: 'integer', description: '闹钟小时（0~23，alarm / alarm_dismiss）' },
      minute: { type: 'integer', description: '闹钟分钟（0~59，alarm / alarm_dismiss）' },
      days: {
        type: 'array',
        items: { type: 'integer' },
        description: '重复的星期（1=周一 … 7=周日；省略只响一次）',
      },
      search_mode: {
        type: 'string',
        enum: ['all', 'next', 'time', 'label'],
        description: '关闭闹钟匹配模式（alarm_dismiss）：all / next / time / label',
      },
      snooze_minutes: { type: 'integer', description: '贪睡分钟数（1~60，alarm_snooze）' },
      seconds: { type: 'integer', description: '倒计时秒数（1~86400，timer）' },
      message: { type: 'string', description: '闹钟 / 计时器标签' },
      title: { type: 'string', description: '日程标题（或兼容闹钟/分享标题）' },
      begin: { type: 'string', description: '日程开始时间（如 2026-10-24T19:00；全天写 2026-10-24）' },
      end: { type: 'string', description: '日程结束时间（省略 = 开始后 1 小时）' },
      all_day: { type: 'boolean', description: '是否全天日程（calendar）' },
      location: { type: 'string', description: '日程地点（calendar）' },
      description: { type: 'string', description: '日程备注（calendar）' },
      number: { type: 'string', description: '电话号码（dial / sms_draft / contact_insert）' },
      phone: { type: 'string', description: '电话号码别名（兼容 number）' },
      text: { type: 'string', description: '文字内容（sms_draft / email_draft / share）' },
      body: { type: 'string', description: '邮件正文别名（兼容 email_draft 的 text）' },
      to: { type: 'string', description: '邮件收件人邮箱，多个用逗号分隔（email_draft）' },
      cc: { type: 'string', description: '邮件抄送邮箱，多个用逗号分隔（email_draft）' },
      subject: { type: 'string', description: '邮件主题（email_draft）' },
      name: { type: 'string', description: '联系人姓名（contact_insert）' },
      email: { type: 'string', description: '联系人邮箱（contact_insert）' },
      company: { type: 'string', description: '联系人公司（contact_insert）' },
      notes: { type: 'string', description: '联系人备注（contact_insert）' },
      app: { type: 'string', description: '分享目标应用，或 settings:app_notifications 指定应用' },
      destination: { type: 'string', description: '导航目的地名称或地址（navigate）' },
      lat: { type: 'number', description: '导航纬度 GCJ-02（navigate）' },
      lng: { type: 'number', description: '导航经度 GCJ-02（navigate）' },
      mode: {
        type: 'string',
        enum: ['drive', 'transit', 'walk', 'ride'],
        description: '导航出行方式，默认 drive',
      },
      map: {
        type: 'string',
        enum: ['amap', 'baidu'],
        description: '地图偏好，默认先高德再百度',
      },
      page: {
        type: 'string',
        enum: [
          'home', 'wifi', 'bluetooth', 'mobile_network', 'airplane', 'display', 'sound',
          'battery', 'location', 'date', 'language', 'storage', 'nfc', 'app_notifications',
        ],
        description: '系统设置页（settings）',
      },
      setting: { type: 'string', description: '系统设置子项别名（兼容 page）' },
      start_time: { type: 'string', description: '日程开始时间别名（兼容 begin）' },
      end_time: { type: 'string', description: '日程结束时间别名（兼容 end）' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      if (!bridge?.isConfigured()) {
        return { ok: false, text: UNCONFIGURED_MSG }
      }
      try {
        const raw = await bridge.callTool({
          taskId: task?.id,
          tool: 'phone_intent',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        return { ok: normalized.ok, text: normalized.text }
      } catch (err) {
        return { ok: false, text: `执行手机 Intent（${args.kind}）失败：${err?.message ?? String(err)}` }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'phone_calendar_list',
    description: '按手机时区只读查询 Android 本地日历日程（展开重复事件，不接管屏幕）。',
    parameters: {
      start_date: { type: 'string', description: '起始日期（含，YYYY-MM-DD），默认今天开始' },
      end_date: { type: 'string', description: '结束日期（不含，YYYY-MM-DD），默认未来 7 天' },
      limit: { type: 'integer', description: '可选：最多返回条数' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      if (!bridge?.isConfigured()) {
        return { ok: false, text: UNCONFIGURED_MSG }
      }
      try {
        const raw = await bridge.callTool({
          taskId: task?.id,
          tool: 'phone_calendar_list',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        return { ok: normalized.ok, text: normalized.text }
      } catch (err) {
        return { ok: false, text: `读取手机日历失败：${err?.message ?? String(err)}` }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'phone_sms_list',
    description: '只读查询手机近期收件箱短信（严禁发短信或修改/删除；默认过滤营销短信，返回中标记的验证码严禁写入长期记忆）。',
    parameters: {
      query: { type: 'string', description: '可选：按发信人或正文关键词筛选' },
      limit: { type: 'integer', description: '最多返回条数（1~50），默认 20' },
      since_hours: { type: 'integer', description: '回溯小时数（1~720），默认 72' },
      include_marketing: { type: 'boolean', description: '是否包含营销广告短信，默认 false（过滤）' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      if (!bridge?.isConfigured()) {
        return { ok: false, text: UNCONFIGURED_MSG }
      }
      try {
        const raw = await bridge.callTool({
          taskId: task?.id,
          tool: 'phone_sms_list',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        return { ok: normalized.ok, text: normalized.text }
      } catch (err) {
        return { ok: false, text: `读取短信失败：${err?.message ?? String(err)}` }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'phone_contacts_search',
    description: '只读查询手机通讯录（按姓名或号码查找真人映射，严禁修改通讯录）。',
    parameters: {
      query: { type: 'string', required: true, description: '联系人姓名或电话号码关键词' },
      limit: { type: 'integer', description: '最多返回条数（1~50），默认 20' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      if (!bridge?.isConfigured()) {
        return { ok: false, text: UNCONFIGURED_MSG }
      }
      try {
        const raw = await bridge.callTool({
          taskId: task?.id,
          tool: 'phone_contacts_search',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        return { ok: normalized.ok, text: normalized.text }
      } catch (err) {
        return { ok: false, text: `查询通讯录失败：${err?.message ?? String(err)}` }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'phone_call_log',
    description: '只读查询手机近期通话记录或未接来电（严禁主动拨号、修改或删除通话记录）。',
    parameters: {
      query: { type: 'string', description: '可选：按联系人姓名或电话号码筛选' },
      missed_only: { type: 'boolean', description: '是否仅看未接来电，默认 false' },
      limit: { type: 'integer', description: '最多返回条数（1~50），默认 20' },
      since_hours: { type: 'integer', description: '回溯小时数（1~720），默认 72' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      if (!bridge?.isConfigured()) {
        return { ok: false, text: UNCONFIGURED_MSG }
      }
      try {
        const raw = await bridge.callTool({
          taskId: task?.id,
          tool: 'phone_call_log',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        return { ok: normalized.ok, text: normalized.text }
      } catch (err) {
        return { ok: false, text: `读取通话记录失败：${err?.message ?? String(err)}` }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'phone_location',
    description: '按需单次只读查询手机当前位置（不跑后台轨迹，不修改系统定位开关）。',
    parameters: {},
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      if (!bridge?.isConfigured()) {
        return { ok: false, text: UNCONFIGURED_MSG }
      }
      try {
        const raw = await bridge.callTool({
          taskId: task?.id,
          tool: 'phone_location',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        return { ok: normalized.ok, text: normalized.text }
      } catch (err) {
        return { ok: false, text: `获取当前位置失败：${err?.message ?? String(err)}` }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'phone_system_state',
    description: '查询手机系统状态（电量/勿扰/蓝牙/Wi-Fi）或按用户指令切换勿扰模式 / 跳转对应系统设置页。',
    parameters: {
      action: {
        type: 'string',
        enum: ['get', 'set_dnd', 'open_settings'],
        description: '操作类型：get(查询状态，默认) / set_dnd(开关勿扰) / open_settings(跳转设置页)',
      },
      dnd_enabled: {
        type: 'boolean',
        description: '仅 action=set_dnd 时必填：true 开启勿扰，false 关闭勿扰',
      },
      target: {
        type: 'string',
        enum: ['dnd', 'wifi', 'bluetooth', 'battery', 'location', 'sound'],
        description: '仅 action=open_settings 时使用：目标系统设置页',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: (args) => !args?.action || args.action === 'get',
    async execute(args, exec) {
      if (!bridge?.isConfigured()) {
        return { ok: false, text: UNCONFIGURED_MSG }
      }
      try {
        const raw = await bridge.callTool({
          taskId: task?.id,
          tool: 'phone_system_state',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        return { ok: normalized.ok, text: normalized.text }
      } catch (err) {
        return { ok: false, text: `查询/控制系统状态失败：${err?.message ?? String(err)}` }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'phone_recorder',
    description: '只读列出最近录音文件（list），或在用户明确要求时拉起可见录音机界面（open_record，必须设 user_requested=true）；严禁后台静默偷录与删除录音。',
    parameters: {
      action: {
        type: 'string',
        enum: ['list', 'open_record'],
        description: '操作类型：list(只读列最近录音，默认) / open_record(拉起可见录音机界面)',
      },
      limit: {
        type: 'integer',
        description: '仅 action=list：最多返回条数（1~50），默认 15',
      },
      user_requested: {
        type: 'boolean',
        description: '仅 action=open_record：必须为 true 以确认用户明确要求开始录音',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          text: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: (args) => !args?.action || args.action === 'list',
    async execute(args, exec) {
      if (!bridge?.isConfigured()) {
        return { ok: false, text: UNCONFIGURED_MSG }
      }
      try {
        const raw = await bridge.callTool({
          taskId: task?.id,
          tool: 'phone_recorder',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        return { ok: normalized.ok, text: normalized.text }
      } catch (err) {
        return { ok: false, text: `执行录音机工具失败：${err?.message ?? String(err)}` }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'phone_apps',
    description: '列出这台手机上可打开的应用（名称 · 包名），支持按关键词筛选。',
    parameters: {
      query: { type: 'string', description: '按应用名或包名关键词筛选，可省略' },
    },
    output: STANDARD_PHONE_OUTPUT,
    isConcurrencySafe: () => true,
    execute: execWith('phone_apps'),
  }))

  registerOnce(defineTool({
    name: 'phone_open',
    description: '尝试打开指定手机应用或链接 URL（app 或 url 二选一）；当后台虚拟屏就绪时默认在后台虚拟屏打开目标 App（不抢占用户当前屏幕），可读取时返回新屏幕。',
    parameters: {
      app: { type: 'string', description: '包名或应用名（与 url 二选一）' },
      url: { type: 'string', description: '网址或深链 URL（与 app 二选一）' },
      background: { type: 'boolean', description: '是否在后台虚拟屏打开（后台虚拟屏就绪时默认 true，不打扰主屏）' },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_open'),
  }))

  registerOnce(defineTool({
    name: 'phone_screen',
    description: '读取当前手机屏幕的紧凑编号结构（每行一个元素，[编号] 只在本屏有效）；支持附坐标(detail)、请求带编号截图与本地 OCR(image)及读取后台屏(background)。',
    parameters: {
      detail: {
        oneOf: [
          { type: 'boolean' },
          { type: 'string', enum: ['compact', 'full'] },
        ],
        description: '是否附上元素坐标（true / "full" 附坐标；false / "compact" 默认精简）',
      },
      image: {
        type: 'boolean',
        description: '请求附带截图（可能因安全窗口或能力限制省略；可用于后续 phone_tap_xy 坐标定位）',
      },
      background: {
        type: 'boolean',
        description: '读取后台屏（后台虚拟屏就绪时默认 true，不打扰主屏）',
      },
      capture_frame: {
        type: 'boolean',
        description: '可选：是否刷新实时预览卡片画面（默认 true）',
      },
    },
    output: PHONE_SCREEN_OUTPUT,
    execute: execWith('phone_screen', { attachImage: true }),
  }))

  registerOnce(defineTool({
    name: 'phone_collect',
    description: '只读：自动滚动指定列表收集全部条目（按文字去重），读长列表只用这一次。',
    parameters: {
      screen: { type: 'string', required: true, description: '屏幕号（如 s7 或 b3），取自最近一次返回的屏幕' },
      list: { type: 'integer', required: true, description: '列表元素编号（来自 phone_screen 的 [id]）' },
      max_pages: { type: 'integer', description: '最多翻几页（1~30），默认 10' },
      until: { type: 'string', description: '出现这段文字即停止翻页' },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_collect'),
  }))

  registerOnce(defineTool({
    name: 'phone_tap',
    description: '点击或长按屏幕上的目标元素（支持按编号 id 或可见文字 text 定位），返回新屏幕。敏感按钮或首次操作该 App 将自动请用户确认。',
    parameters: {
      screen: { type: 'string', description: '屏幕号（如 s7 / b3），取自最近一次返回的屏幕' },
      id: { type: 'integer', description: '目标元素编号（来自 phone_screen 的 [id]）' },
      text: { type: 'string', description: '目标可见文字精确匹配（与 id 二选一）' },
      long: { type: 'boolean', description: '是否长按（默认 false）' },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_tap'),
  }))

  registerOnce(defineTool({
    name: 'phone_type',
    description: '在输入框输入文字（替换原内容），返回回读和新屏幕。submit:true 后按回车/发送；密码、验证码、支付框默认拒绝，被拒绝请调用 phone_handoff。',
    parameters: {
      screen: { type: 'string', description: '屏幕号（如 s7 / b3）' },
      id: { type: 'integer', description: '目标输入框元素编号' },
      target_text: { type: 'string', description: '按提示文案或标签精确匹配输入框（与 id 二选一）' },
      text: { type: 'string', description: '要输入的文本内容', required: true },
      submit: { type: 'boolean', description: '输入后是否提交 / 按回车（默认 false）' },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_type'),
  }))

  registerOnce(defineTool({
    name: 'phone_scroll',
    description: '在当前屏幕或指定可滚动列表内滚动，返回新屏幕。id 省略时滚主列表。',
    parameters: {
      screen: { type: 'string', description: '屏幕号（如 s7 / b3）' },
      id: { type: 'integer', description: '列表元素编号，可省略' },
      text: { type: 'string', description: '按可见文字定位列表，可省略' },
      direction: {
        type: 'string',
        enum: ['up', 'down', 'left', 'right'],
        description: '滚动方向：up / down / left / right',
        required: true,
      },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_scroll'),
  }))

  registerOnce(defineTool({
    name: 'phone_key',
    description: '发送 Android 系统全局导航键（back / home / recents / notifications），返回新屏幕。',
    parameters: {
      key: {
        type: 'string',
        enum: ['back', 'home', 'recents', 'notifications'],
        description: '系统按键：back / home / recents / notifications',
        required: true,
      },
      screen: { type: 'string', description: '屏幕号；省略时作用于主屏' },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_key'),
  }))

  registerOnce(defineTool({
    name: 'phone_tap_xy',
    description: '按本任务最近一次实际返回截图的像素坐标执行 tap / long / swipe，仅在元素树中找不到目标时作为兜底使用；受图龄与上下文核验以及安全确认约束。',
    parameters: {
      observation: { type: 'string', required: true, description: '本任务最近一次实际返回截图的屏幕号（如 s7 或 b3）' },
      x: { type: 'integer', required: true, description: '横坐标（原截图像素，从 0 开始）' },
      y: { type: 'integer', required: true, description: '纵坐标（原截图像素，从 0 开始）' },
      action: {
        type: 'string',
        enum: ['tap', 'long', 'swipe'],
        description: '操作类型，省略为 tap；long 长按；swipe 滑动',
      },
      x2: { type: 'integer', description: '仅 swipe：终点横坐标（原截图像素）' },
      y2: { type: 'integer', description: '仅 swipe：终点纵坐标（原截图像素）' },
      duration_ms: { type: 'integer', description: '仅 swipe：时长 100~2000 毫秒，默认 400' },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_tap_xy'),
  }))

  registerOnce(defineTool({
    name: 'phone_run',
    description: '在手机本地顺序执行确定性多步计划（PhonePlan，最多 30 步，尽量带 expect），减少模型往返延迟；遇到敏感确认、人工接管或失败会立即停下并返回最新屏幕。',
    parameters: {
      screen: {
        type: 'string',
        enum: ['main', 'background'],
        description: '执行计划的屏幕；后台虚拟屏就绪时默认 background，否则为 main',
      },
      steps: {
        type: 'array',
        required: true,
        description: '按顺序执行的步骤列表（do: open/tap/type/scroll/key/wait/collect/read）',
        items: {
          type: 'object',
          additionalProperties: true,
          properties: {
            do: {
              type: 'string',
              enum: ['open', 'tap', 'type', 'scroll', 'key', 'wait', 'collect', 'read'],
              required: true,
              description: '步骤动作类型',
            },
            app: { type: 'string', description: 'open 动作的目标应用名或包名' },
            url: { type: 'string', description: 'open 动作的目标 URL' },
            on: {
              ...SELECTOR_OR_STRING_SCHEMA,
              description: '目标选择器：{text/desc/view_id/role/in/index} 或 {screen,id}，亦兼容简写文本',
            },
            long: { type: 'boolean', description: 'tap 动作是否长按' },
            text: { type: 'string', description: 'type 动作要输入的文本' },
            submit: { type: 'boolean', description: 'type 动作是否提交' },
            dir: { type: 'string', enum: ['up', 'down', 'left', 'right'], description: 'scroll 动作方向' },
            key: { type: 'string', enum: ['back', 'home', 'recents', 'notifications'], description: 'key 动作按键' },
            max_pages: { type: 'integer', description: 'collect 动作最多翻页数（1~30）' },
            until: {
              ...CONDITION_OR_STRING_SCHEMA,
              description: 'wait 条件（{exists/gone/app/changed/text_equals/any/all} 或文本）或 collect 停止文字',
            },
            expect: {
              ...CONDITION_OR_STRING_SCHEMA,
              description: '步骤完成后的期望条件（{exists/gone/app/changed/text_equals/any/all} 或文本）',
            },
            optional: { type: 'boolean', description: '为 true 时仅跳过缺失目标而不中断后续步骤' },
            timeout_ms: { type: 'integer', description: '单步等待超时毫秒数（1~60000）' },
          },
        },
      },
      timeout_ms: {
        type: 'integer',
        description: '可选：整段计划总超时毫秒数',
      },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_run'),
  }))

  registerOnce(defineTool({
    name: 'phone_handoff',
    description: '把手机交给用户完成登录、验证码、支付密码或没把握的步骤；等用户点击「继续」或「停止」，最长 10 分钟。',
    parameters: {
      reason: {
        type: 'string',
        description: '简明说明需要用户人工操作的内容（一句话）',
        required: true,
      },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_handoff'),
  }))

  registerOnce(defineTool({
    name: 'phone_clipboard',
    description: '读写手机剪贴板：set 写入文字；get:true 读取（Android 系统仅允许前台应用读取剪贴板）。',
    parameters: {
      set: { type: 'string', description: '要写入剪贴板的文字' },
      get: { type: 'boolean', description: '是否读取剪贴板' },
    },
    output: STANDARD_PHONE_OUTPUT,
    isConcurrencySafe: () => true,
    execute: execWith('phone_clipboard'),
  }))

  registerOnce(defineTool({
    name: 'phone_notify',
    description: '给用户发一条本地手机通知。',
    parameters: {
      title: { type: 'string', required: true, description: '通知标题' },
      text: { type: 'string', required: true, description: '通知正文' },
    },
    output: STANDARD_PHONE_OUTPUT,
    isConcurrencySafe: () => true,
    execute: execWith('phone_notify'),
  }))

  registerOnce(defineTool({
    name: 'phone_android_shell',
    description: '在本机 Android 执行一次非交互 sh 命令（不是 Ubuntu bash），需用户单独开启并选择 Shizuku 或自连 ADB。每条命令均需原生确认，不继承屏幕免确认；超时或取消不撤销已产生副作用，结果不明不可自动重试或切通道重放。',
    parameters: {
      command: {
        type: 'string',
        required: true,
        description: '完整 Android sh 命令，UTF-8 最多 2048 字节；不带 adb shell 前缀',
      },
      timeout_ms: {
        type: 'integer',
        description: '执行超时毫秒（100~60000），默认 30000',
      },
    },
    output: STANDARD_PHONE_OUTPUT,
    execute: execWith('phone_android_shell', { cachePreview: false }),
  }))

  registerOnce(defineTool({
    name: 'phone_photos_recent',
    description: '列出手机相册里最近的照片（按时间倒序）：编号、文件名、拍摄时间、相册名与尺寸。想帮用户找照片或看相册时先调用本工具获取编号。',
    parameters: {
      limit: {
        type: 'integer',
        description: '最多返回几张最近照片（1~50），默认 20',
      },
    },
    output: STANDARD_PHONE_OUTPUT,
    isConcurrencySafe: () => true,
    execute: execWith('phone_photos_recent', { cachePreview: false }),
  }))

  registerOnce(defineTool({
    name: 'phone_photo_view',
    description: '按编号读取手机相册中的一张照片，返回干净元数据与多模态图像内容块。id 必须取自 phone_photos_recent；question 可写想重点观察的内容。',
    parameters: {
      id: {
        type: 'string',
        required: true,
        description: 'phone_photos_recent 返回的纯数字照片编号',
      },
      question: {
        type: 'string',
        description: '可选：想从照片里看什么（例如「这是在哪拍的」）',
      },
      max_edge: {
        type: 'integer',
        description: '可选：长边缩放上限像素（64~2048），默认 1280',
      },
    },
    output: PHOTO_VIEW_OUTPUT,
    isConcurrencySafe: () => true,
    execute: async (args, exec) => {
      const photoId = String(args?.id ?? '').trim()
      if (!bridge?.isConfigured()) {
        return {
          ok: false,
          text: UNCONFIGURED_MSG,
          photoId,
          errorCode: 'bridge_unconfigured',
        }
      }

      const taskId = task?.id
      const summary = summarizeAction('phone_photo_view', args)
      let step = null
      if (liveHub && taskId && liveHub.getState(taskId)) {
        step = liveHub.appendStep(taskId, { tool: 'phone_photo_view', summary, status: 'running' })
      }

      try {
        const raw = await bridge.callTool({
          taskId,
          tool: 'phone_photo_view',
          args,
          signal: exec?.signal,
        })
        const normalized = normalizeToolResponse(raw)
        const meta = tryParseJsonObject(normalized.text)
        const question = typeof args?.question === 'string' ? args.question.trim() : ''

        let text
        if (normalized.ok && meta) {
          const lines = [
            `照片 #${meta.id ?? photoId}`,
            meta.name ? `文件名：${meta.name}` : null,
            meta.album ? `相册：${meta.album}` : null,
            meta.taken_at ? `拍摄时间：${meta.taken_at}` : null,
            (meta.width && meta.height) ? `尺寸：${meta.width}×${meta.height}` : null,
            question ? `关注问题：${question}` : null,
          ].filter(Boolean)
          text = lines.join('\n')
        } else {
          text = question && normalized.ok
            ? `${normalized.text}\n关注问题：${question}`
            : normalized.text
        }

        let image = null
        if (normalized.ok && normalized.imageBase64) {
          const fileName = typeof meta?.name === 'string' && meta.name.trim()
            ? meta.name.trim()
            : `photo-${photoId || 'image'}.jpg`
          try {
            image = await saveVisionImageAttachment(agentCtx, {
              imageBase64: normalized.imageBase64,
              imageMime: normalized.imageMime,
              widthHint: meta?.width,
              heightHint: meta?.height,
              name: fileName,
            })
          } catch (saveErr) {
            if (liveHub && taskId && step) {
              liveHub.finishStep(taskId, step.id, { status: 'failed' })
            }
            return {
              ok: false,
              text: `保存相册照片附件失败：${saveErr?.message ?? String(saveErr)}`,
              photoId: String(meta?.id ?? photoId),
              errorCode: 'attachment_save_failed',
            }
          }
        }

        if (liveHub && taskId && step) {
          liveHub.finishStep(taskId, step.id, { status: normalized.ok ? 'done' : 'failed' })
        }

        const out = {
          ok: normalized.ok,
          text,
          photoId: String(meta?.id ?? photoId),
        }
        if (!normalized.ok) {
          out.errorCode = String(raw?.error ?? meta?.code ?? 'photo_view_failed')
        }
        if (image) {
          out.image = image
        }
        return out
      } catch (err) {
        if (liveHub && taskId && step) {
          liveHub.finishStep(taskId, step.id, {
            status: err?.name === 'AbortError' ? 'canceled' : 'failed',
          })
        }
        return {
          ok: false,
          text: `读取相册照片失败：${err?.message ?? String(err)}`,
          photoId,
          errorCode: 'photo_view_error',
        }
      }
    },
  }))

  if (includePhoneTask !== false) {
    registerOnce(defineTool({
      name: 'phone_task',
      description: '连续操作多个手机界面时委派给专职手机操作子 Agent 完成，只需提供目标（goal）与可选提示（hint）；简单单步操作直接用对应 phone_* 工具。子 Agent 会复用当前任务的实时画面与确认卡，完成后返回精炼结论。',
      parameters: {
        goal: {
          type: 'string',
          required: true,
          description: '要在手机上完成的明确任务目标',
        },
        hint: {
          type: 'string',
          description: '可选的操作提示、偏好或上下文线索',
        },
      },
      output: PHONE_TASK_OUTPUT,
      execute: async (args, exec) => {
        const goal = String(args?.goal ?? '').trim()
        const hint = String(args?.hint ?? '').trim()
        if (!goal) {
          return {
            ok: false,
            text: 'phone_task 缺少必填参数 goal。',
            sessionId: '',
            errorCode: 'invalid_arguments',
          }
        }
        if (!bridge?.isConfigured()) {
          return {
            ok: false,
            text: UNCONFIGURED_MSG,
            sessionId: '',
            errorCode: 'bridge_unconfigured',
          }
        }
        if (typeof runPhoneSubagent !== 'function') {
          return {
            ok: false,
            text: '当前上下文无法派生手机操作子 Agent（已达子 Agent 深度上限或运行环境未启用子 Agent 委派），请直接使用单步 phone_* 工具继续。',
            sessionId: '',
            errorCode: 'subagent_unavailable',
          }
        }

        const taskId = task?.id
        if (liveHub && taskId) {
          liveHub.bindTaskCard(taskId)
        }
        const summary = summarizeAction('phone_task', args)
        let step = null
        if (liveHub && taskId) {
          step = liveHub.appendStep(taskId, { tool: 'phone_task', summary, status: 'running' })
        }

        try {
          const result = await runPhoneSubagent({ goal, hint }, exec?.signal)
          const ok = Boolean(result?.ok)
          const text = String(result?.output ?? result?.text ?? (ok ? '手机操作子任务已完成。' : '手机操作子任务未完成。'))
          const sessionId = String(result?.sessionId ?? '')
          const errorCode = ok
            ? undefined
            : String(result?.errorCode ?? (result?.timedOut ? 'timeout' : result?.canceled ? 'canceled' : 'subagent_failed'))
          if (liveHub && taskId && step) {
            liveHub.finishStep(taskId, step.id, {
              status: ok ? 'done' : result?.canceled ? 'canceled' : 'failed',
            })
          }
          return {
            ok,
            text,
            sessionId,
            ...(errorCode ? { errorCode } : {}),
          }
        } catch (err) {
          if (liveHub && taskId && step) {
            liveHub.finishStep(taskId, step.id, {
              status: err?.name === 'AbortError' ? 'canceled' : 'failed',
            })
          }
          return {
            ok: false,
            text: `派生手机操作子 Agent 失败：${err?.message ?? String(err)}`,
            sessionId: '',
            errorCode: 'subagent_error',
          }
        }
      },
    }))
  }
}
