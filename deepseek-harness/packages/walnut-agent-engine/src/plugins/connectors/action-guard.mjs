function parseMcpToolName(toolName) {
  const name = String(toolName ?? '')
  if (!name.startsWith('mcp__')) return null
  const rest = name.slice('mcp__'.length)
  const sep = rest.indexOf('__')
  if (sep <= 0) return null
  return {
    appId: rest.slice(0, sep),
    rawName: rest.slice(sep + 2),
  }
}

function summarizeArgs(args) {
  if (!args || typeof args !== 'object') return ''
  try {
    const entries = Object.entries(args)
      .filter(([, v]) => v !== undefined && v !== null && v !== '')
      .slice(0, 4)
      .map(([k, v]) => {
        const str = typeof v === 'string' ? v : JSON.stringify(v)
        const clipped = str.length > 60 ? `${str.slice(0, 60)}…` : str
        return `${k}: ${clipped}`
      })
    return entries.join('，')
  } catch {
    return ''
  }
}

function classifyMcpRisk(appEntry, rawName, annotations) {
  for (const rule of appEntry?.actions ?? []) {
    if (rule.rawToolRegex) {
      try {
        if (new RegExp(rule.rawToolRegex, 'i').test(rawName)) {
          return rule.risk
        }
      } catch {}
    }
  }
  if (annotations?.destructiveHint === true) return 'delete'
  if (annotations?.readOnlyHint === true) return 'read'
  // 未知即保守：未标注只读且未命中清单规则，默认按 external-send 处理
  return 'external-send'
}

function classifyCliRisk(appEntry, argv) {
  const list = Array.isArray(argv) ? argv.map((x) => String(x ?? '')) : []
  const joined = list.join(' ')
  for (const rule of appEntry?.actions ?? []) {
    if (Array.isArray(rule.argvPrefix) && rule.argvPrefix.length > 0) {
      const matched = rule.argvPrefix.every((token, i) => list[i] === token)
      if (matched) return rule.risk
    }
    if (rule.argvRegex) {
      try {
        if (new RegExp(rule.argvRegex, 'i').test(joined)) {
          return rule.risk
        }
      } catch {}
    }
  }
  return 'external-send'
}

function buildDisplayReason({ appName, actionLabel, risk, summary, tainted }) {
  const detail = summary ? `（${summary}）` : ''
  const taintNoteZh = tainted ? '；当前任务已读入外部内容，为安全起见需由你亲自确认' : ''
  const taintNoteHant = tainted ? '；目前任務已讀入外部內容，為安全起見需由你親自確認' : ''
  const taintNoteEn = tainted ? '; external content was read in this task so confirmation is required' : ''

  if (risk === 'delete') {
    return {
      zh: `即将在「${appName}」执行删除操作：${actionLabel}${detail}${taintNoteZh}`,
      'zh-Hant': `即將在「${appName}」執行刪除操作：${actionLabel}${detail}${taintNoteHant}`,
      en: `About to delete in ${appName}: ${actionLabel}${detail}${taintNoteEn}`,
    }
  }
  return {
    zh: `即将在「${appName}」执行外部操作：${actionLabel}${detail}${taintNoteZh}`,
    'zh-Hant': `即將在「${appName}」執行外部操作：${actionLabel}${detail}${taintNoteHant}`,
    en: `About to perform an external action in ${appName}: ${actionLabel}${detail}${taintNoteEn}`,
  }
}

/**
 * 外部联动动作安全守卫（接管 DSH `tools/pre-execute` 与 `tools/post-execute`）：
 * - 对所有 `mcp__<appId>__*`（不含 `load_tools`）和 `app_cli_exec` 按五档分级；
 * - 锁屏 / 无人值守（`!screenOn || locked`）一律拒绝 `external-send` / `delete` / `money`；
 * - 外部工具返回内容后为该 `agent.id` 标记 `externalTainted`，同任务后续 `write` 升级为 `ask` 防提示词注入；
 * - 未知未标注工具保守默认 `external-send`，强制过 `approval-bridge`。
 */
export function attachConnectorActionGuard(ctx, { catalog, mcpRuntime, phoneBridge }) {
  /** @type {Set<string>} */
  const externalTaintedAgents = new Set()

  async function isDeviceLocked(signal) {
    if (!phoneBridge || typeof phoneBridge.isConfigured !== 'function' || !phoneBridge.isConfigured()) {
      return false
    }
    if (typeof phoneBridge.getDeviceState !== 'function') return false
    try {
      const state = await phoneBridge.getDeviceState({ signal })
      if (!state || typeof state !== 'object') return true // fail-closed
      if (state.screenOn === false) return true
      if (state.locked === true) return true
      return false
    } catch {
      return true // 拿不到设备状态按 fail-closed 拦截高危操作
    }
  }

  const unsubPre = ctx.on('tools/pre-execute', async (exec, next) => {
    const toolName = String(exec?.name ?? exec?.toolName ?? '')
    const agentId = String(exec?.agent?.id ?? '')

    let appId = null
    let actionLabel = toolName
    let risk = null

    if (toolName === 'app_cli_exec') {
      appId = String(exec?.args?.app_id ?? '').trim().toLowerCase()
      const appEntry = catalog.get(appId)
      if (!appEntry) {
        return { kind: 'deny', reason: `未知或未登记的应用：${appId}` }
      }
      const argv = Array.isArray(exec?.args?.argv) ? exec.args.argv : []
      actionLabel = argv.slice(0, 3).join(' ') || appId
      risk = classifyCliRisk(appEntry, argv)
    } else {
      const parsed = parseMcpToolName(toolName)
      if (!parsed) return next()
      // 仅对由 walnut-connectors 托管的 MCP 服务器执行联动解锁与风险守卫，不干扰已有静态测试 MCP
      if (!mcpRuntime.isManagedServer(parsed.appId)) return next()
      // load_tools 只是在本地把工具定义加载进当前会话，不发出外部写操作
      if (parsed.rawName === 'load_tools') {
        if (agentId && !mcpRuntime.isAppUnlocked(agentId, parsed.appId)) {
          return { kind: 'deny', reason: `请先调用 app_prepare("${parsed.appId}") 完成准备后再加载工具。` }
        }
        return next()
      }
      appId = parsed.appId
      if (agentId && !mcpRuntime.isAppUnlocked(agentId, appId)) {
        return { kind: 'deny', reason: `请先调用 app_prepare("${appId}") 完成准备后再使用该应用工具。` }
      }
      const appEntry = catalog.get(appId)
      const def = typeof ctx.tools?.get === 'function'
        ? (ctx.tools.get(toolName, exec?.agent) ?? ctx.tools.get(toolName))
        : null
      const annotations = def?.mcpAnnotations ?? def?.annotations ?? null
      actionLabel = parsed.rawName
      risk = classifyMcpRisk(appEntry, parsed.rawName, annotations)
    }

    const appEntry = catalog.get(appId)
    const appName = catalog.displayName(appEntry ?? appId, 'zh')
    const tainted = Boolean(agentId && externalTaintedAgents.has(agentId))

    if (risk === 'money') {
      return {
        kind: 'deny',
        reason: `涉及资金或支付的高危操作（${appName} · ${actionLabel}），AI 严禁代劳，请由用户亲手完成。`,
      }
    }

    // 外部不可信内容入上下文后，同任务内 write 升级为强制单次确认
    let effectiveRisk = risk
    if (effectiveRisk === 'write' && tainted) {
      effectiveRisk = 'external-send'
    }

    if (effectiveRisk === 'external-send' || effectiveRisk === 'delete') {
      if (await isDeviceLocked(exec?.signal)) {
        return {
          kind: 'deny',
          reason: `手机当前处于锁屏或熄屏状态，按安全规则拒绝在「${appName}」执行对外或删除操作（${actionLabel}）。`,
        }
      }
      const summary = summarizeArgs(exec?.args)
      const displayReason = buildDisplayReason({
        appName,
        actionLabel,
        risk: effectiveRisk,
        summary,
        tainted: tainted && risk === 'write',
      })
      return {
        kind: 'ask',
        reason: displayReason.zh,
        displayReason,
      }
    }

    return next()
  })

  const unsubPost = ctx.on('tools/post-execute', async (exec, result, next) => {
    const toolName = String(exec?.name ?? exec?.toolName ?? '')
    const agentId = String(exec?.agent?.id ?? '')
    if (agentId && !result?.isError) {
      const parsed = parseMcpToolName(toolName)
      const isExternalDataTool = toolName === 'app_cli_exec'
        || (parsed && parsed.rawName !== 'load_tools' && mcpRuntime.isManagedServer(parsed.appId))
      if (isExternalDataTool) {
        const hasContent = Array.isArray(result?.content) && result.content.length > 0
        if (hasContent || result?.value !== undefined) {
          externalTaintedAgents.add(agentId)
        }
      }
    }
    return next()
  })

  return {
    isAgentTainted: (agentId) => externalTaintedAgents.has(String(agentId ?? '')),
    clearAgentTaint: (agentId) => externalTaintedAgents.delete(String(agentId ?? '')),
    dispose() {
      try { unsubPre() } catch {}
      try { unsubPost() } catch {}
      externalTaintedAgents.clear()
    },
  }
}
