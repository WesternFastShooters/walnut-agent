import { defineTool } from '@deepseek-ai/dsh-tools'

export const WORKER_CONNECTOR_TOOLS = [
  'app_prepare',
  'app_cli_exec',
  'app_account',
  'app_disconnect',
  'app_request_user_step',
  'app_confirm_user_step',
]

function textResult(text) {
  return [{ type: 'text', text }]
}

function resolveTaskContext(store, exec) {
  const agentId = String(exec?.agent?.id ?? '')
  let taskId = null
  let channelId = null
  if (agentId.startsWith('walnut-task-')) {
    const candidate = agentId.slice('walnut-task-'.length)
    const task = store?.getTask?.(candidate)
    taskId = task ? task.id : candidate
    channelId = task?.channelId ?? null
  } else {
    const parentSession = String(exec?.agent?.session?.header?.parentSession ?? '')
    if (parentSession.startsWith('walnut-task-')) {
      const candidate = parentSession.slice('walnut-task-'.length)
      const task = store?.getTask?.(candidate)
      taskId = task ? task.id : candidate
      channelId = task?.channelId ?? null
    }
  }
  return { agentId, taskId, channelId }
}

export function registerConnectorTools(ctx, { store, catalog, mcpRuntime, authHub = null }) {
  const disposers = []

  // 给后台 Worker 注入极短的联动索引（前台由 channel-manager.mjs 的 isWorkerOnlyPromptSection 过滤）
  if (ctx.systemPrompt && typeof ctx.systemPrompt.section === 'function') {
    const disposePrompt = ctx.systemPrompt.section({
      name: 'walnut:connector-index',
      order: 165,
      interpolate: false,
      text: () => catalog.formatIndexPrompt(),
    })
    if (typeof disposePrompt === 'function') disposers.push(disposePrompt)
  }

  disposers.push(ctx.tools.register(defineTool({
    name: 'app_prepare',
    description: '准备并连接一个外部应用（自动安装/挂载并在需要时向用户展示登录卡片）。已配好的 MCP 连接器使用前必须先调用此工具装配。',
    parameters: {
      app_id: {
        type: 'string',
        required: true,
        description: '应用标识或名称，如 canva、feishu、github、figma',
      },
      need: {
        type: 'string',
        description: '可选：用一句通俗中文说明本次使用该应用的目的（会展示给用户，如“用来帮你做读书会海报”）',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          status: { type: 'string', required: true },
          mode: { type: 'string' },
          appId: { type: 'string', required: true },
          accountLabel: { type: 'string' },
          loaderTool: { type: 'string' },
          availableTools: { type: 'array', items: { type: 'string' } },
          execTool: { type: 'string' },
          skillName: { type: 'string' },
          usageHint: { type: 'string' },
          fallback: { type: 'string' },
          reason: { type: 'string' },
        },
      },
      render: (_args, value) => {
        if (value.ok) {
          return textResult(value.usageHint || `应用 ${value.appId} 已就绪（模式：${value.mode}）。`)
        }
        return textResult(
          `应用 ${value.appId} 未能连接（状态：${value.status}${value.reason ? `，原因：${value.reason}` : ''}）。`
          + (value.fallback ? `建议改用兜底方式：${value.fallback}。` : ''),
        )
      },
    },
    async execute(args, exec) {
      const rawId = String(args.app_id ?? '').trim()
      const appEntry = catalog.get(rawId) ?? catalog.resolveByName(rawId)
      if (!appEntry) {
        return {
          ok: false,
          status: 'unsupported',
          appId: rawId || 'unknown',
          fallback: 'phone',
          reason: 'app_not_in_catalog',
        }
      }

      const { agentId, taskId, channelId } = resolveTaskContext(store, exec)

      if (appEntry.channel === 'A' || (appEntry.channel === 'B' && appEntry.mcp)) {
        return mcpRuntime.ensureReady(appEntry, {
          agentId,
          taskId,
          channelId,
          purpose: args.need ? String(args.need) : '',
          signal: exec?.signal,
        })
      }

      if (appEntry.channel === 'C' || appEntry.channel === 'D') {
        return {
          ok: false,
          status: 'unsupported',
          appId: appEntry.id,
          fallback: appEntry.fallback ?? 'phone',
          reason: 'cli_runtime_not_enabled_yet',
        }
      }

      return {
        ok: false,
        status: 'unsupported',
        appId: appEntry.id,
        fallback: appEntry.fallback ?? 'phone',
        reason: 'channel_not_supported_yet',
      }
    },
  })))

  disposers.push(ctx.tools.register(defineTool({
    name: 'app_cli_exec',
    description: '已停用：请改用 `sandbox_exec` 在沙箱里直接运行已装好的命令行工具（需要联网时传 `allow_network: true`）。',
    parameters: {
      app_id: { type: 'string', required: true, description: '应用标识（如 feishu、github）' },
      argv: { type: 'array', items: { type: 'string' }, required: true, description: '命令参数数组' },
      timeout_ms: { type: 'integer', description: '可选：执行超时毫秒数' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          exitCode: { type: 'integer', required: true },
          stdout: { type: 'string', required: true },
          stderr: { type: 'string', required: true },
          timedOut: { type: 'boolean', required: true },
          error: { type: 'string' },
        },
      },
      render: (_args, value) => textResult(value.error ? `app_cli_exec 已停用: ${value.stderr || value.error}` : value.stdout || '(空输出)'),
    },
    async execute(args) {
      return {
        ok: false,
        exitCode: 1,
        stdout: '',
        stderr: `app_cli_exec 已停用（应用 ${String(args.app_id ?? '')}）。请改用 sandbox_exec 在沙箱里运行已装好的命令行工具（如 lark-cli、gh），需要联网时传 allow_network: true；沙箱里没有可用命令行工具时再按手机控制处理。`,
        timedOut: false,
        error: 'cli_runtime_not_enabled_yet',
      }
    },
  })))

  disposers.push(ctx.tools.register(defineTool({
    name: 'app_account',
    description: '查询某个外部应用当前的连接状态与已登录账号信息（用于回答“我 XX 登的哪个号”）。',
    parameters: {
      app_id: { type: 'string', required: true, description: '应用标识或名称' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          connected: { type: 'boolean', required: true },
          appId: { type: 'string', required: true },
          accountLabel: { type: 'string' },
          email: { type: 'string' },
        },
      },
      render: (_args, value) => {
        if (!value.connected) return textResult(`目前尚未连接 ${value.appId}。`)
        const who = value.accountLabel || value.email
        return textResult(who ? `当前已连接 ${value.appId}（账号：${who}）。` : `当前已连接 ${value.appId}（平台未提供账号名）。`)
      },
    },
    async execute(args) {
      const rawId = String(args.app_id ?? '').trim()
      const appEntry = catalog.get(rawId) ?? catalog.resolveByName(rawId)
      const appId = appEntry?.id ?? rawId
      const connected = await mcpRuntime.isConnected(appId)
      const account = mcpRuntime.getAccountMeta(appId)
      return {
        connected,
        appId,
        ...(account?.label ? { accountLabel: String(account.label) } : {}),
        ...(account?.email ? { email: String(account.email) } : {}),
      }
    },
  })))

  disposers.push(ctx.tools.register(defineTool({
    name: 'app_disconnect',
    description: '断开并退出某个外部应用的登录（清除本地凭据并卸载其运行时工具，用于响应用户“退出 XX 登录”）。',
    parameters: {
      app_id: { type: 'string', required: true, description: '应用标识或名称' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          appId: { type: 'string', required: true },
          revokedRemote: { type: 'boolean', required: true },
        },
      },
      render: (_args, value) => textResult(`已退出并断开 ${value.appId} 的登录态。`),
    },
    async execute(args) {
      const rawId = String(args.app_id ?? '').trim()
      const appEntry = catalog.get(rawId) ?? catalog.resolveByName(rawId)
      const appId = appEntry?.id ?? rawId
      return mcpRuntime.disconnect(appId)
    },
  })))

  disposers.push(ctx.tools.register(defineTool({
    name: 'app_request_user_step',
    description: '当连接某个外部应用必须由用户本人去外部控制台/网页操作（例如在 Google Cloud 创建 OAuth 客户端）时，在聊天里展示一张“需要你来做”的操作卡片（说明 + 跳转按钮），并等待用户回复。卡片链接必须来自目录允许的官方域名。',
    parameters: {
      app_id: { type: 'string', required: true, description: '应用标识或名称（如 google-drive）' },
      purpose: { type: 'string', required: true, description: '用一句通俗中文说明为什么要用户做这一步（展示在卡片里）' },
      instruction: { type: 'string', required: true, description: '告诉用户具体要做什么：分步骤、通俗中文、不要出现内部工具名或参数' },
      url: { type: 'string', required: true, description: '卡片主按钮跳转的配置页面链接（必须是该应用允许的官方域名）' },
      title: { type: 'string', description: '可选：卡片标题（默认“需要你帮忙配一下 X”）' },
      action_label: { type: 'string', description: '可选：主按钮文字（默认“去配置”）' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          status: { type: 'string', required: true },
          appId: { type: 'string', required: true },
          cardId: { type: 'string' },
          reason: { type: 'string' },
        },
      },
      render: (_args, value) => {
        if (value.ok) {
          return textResult(
            `已在聊天里向用户展示操作卡片（cardId：${value.cardId}）。请立刻调用 task_report(state="needs_input") 用一句大白话告诉用户：按卡片里的步骤操作，办好后回你一句“好了”，然后结束本轮等待用户。`
            + `用户回复后，先自己复查配置是否真的生效：已生效就调用 app_confirm_user_step(card_id="${value.cardId}") 关掉卡片并继续原任务；没生效就说明还差哪一步，必要时再次调用本工具更新卡片。`,
          )
        }
        return textResult(`未能展示操作卡片（原因：${value.reason || 'unknown'}）。不要自行编造链接；请改用其他办法或如实告诉用户。`)
      },
    },
    async execute(args, exec) {
      const rawId = String(args.app_id ?? '').trim()
      const appEntry = catalog.get(rawId) ?? catalog.resolveByName(rawId)
      if (!appEntry) {
        return { ok: false, status: 'failed', appId: rawId || 'unknown', reason: 'app_not_in_catalog' }
      }
      if (!authHub || typeof authHub.requestUserAction !== 'function') {
        return { ok: false, status: 'failed', appId: appEntry.id, reason: 'auth_hub_unavailable' }
      }
      const { taskId, channelId } = resolveTaskContext(store, exec)
      const res = authHub.requestUserAction({
        appId: appEntry.id,
        taskId,
        channelId,
        title: args.title ? String(args.title) : '',
        purpose: String(args.purpose ?? ''),
        instruction: String(args.instruction ?? ''),
        url: String(args.url ?? ''),
        actionLabel: args.action_label ? String(args.action_label) : '',
      })
      if (!res.ok) {
        return { ok: false, status: 'failed', appId: appEntry.id, reason: res.reason }
      }
      return { ok: true, status: 'awaiting_user', appId: appEntry.id, cardId: res.card.id }
    },
  })))

  disposers.push(ctx.tools.register(defineTool({
    name: 'app_confirm_user_step',
    description: '用户回复“好了”后，先用工具复查配置确实生效，再调用本工具把对应的“需要你来做”操作卡片标记为已完成，然后继续原任务。',
    parameters: {
      card_id: { type: 'string', required: true, description: '之前 app_request_user_step 返回的卡片 ID' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          status: { type: 'string', required: true },
          appId: { type: 'string', required: true },
          reason: { type: 'string' },
        },
      },
      render: (_args, value) => textResult(
        value.ok
          ? '已把用户操作卡片标记为完成，请继续完成原任务。'
          : `未能标记操作卡片完成（原因：${value.reason || 'unknown'}）。`,
      ),
    },
    async execute(args, exec) {
      const cardId = String(args.card_id ?? '').trim()
      if (!authHub || typeof authHub.completeUserAction !== 'function') {
        return { ok: false, status: 'failed', appId: 'unknown', reason: 'auth_hub_unavailable' }
      }
      const { taskId } = resolveTaskContext(store, exec)
      const res = authHub.completeUserAction(cardId, { taskId })
      if (!res.ok) {
        return { ok: false, status: 'failed', appId: 'unknown', reason: res.reason }
      }
      return { ok: true, status: 'completed', appId: res.card.appId }
    },
  })))

  return () => {
    for (const dispose of disposers) {
      try { dispose() } catch {}
    }
  }
}
