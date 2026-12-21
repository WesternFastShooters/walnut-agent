import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { credentialKey } from '@deepseek-ai/dsh-credentials'

const DEFAULT_CONNECT_WAIT_MS = 15_000

function safeReadInstalled(filePath) {
  if (!filePath || !existsSync(filePath)) return { apps: {} }
  try {
    const parsed = JSON.parse(readFileSync(filePath, 'utf8'))
    if (parsed && typeof parsed === 'object' && parsed.apps && typeof parsed.apps === 'object') {
      return parsed
    }
  } catch {}
  return { apps: {} }
}

/**
 * 核桃 Agent（Walnut Agent）运行时 MCP 管理器：
 * - 运行时按需校验并挂载远程 MCP（强制 `toolLoading: 'on-demand'`，不污染前台和无关任务）；
 * - 对接 DSH 原生 `ctx.mcpClientHost.authorization(validatedConfig, onChanged)` 与 `WalnutAuthHub`；
 * - 维护每个 Worker/Subagent 会话已解锁的应用集合 `unlockedApps`，通知宿主刷新精确工具黑名单；
 * - 持久化非敏感安装状态于 `<dataDir>/connectors/installed.json`。
 */
export class WalnutMcpRuntime {
  constructor(ctx, { catalog, authHub, dataDir = null, connectWaitMs = DEFAULT_CONNECT_WAIT_MS } = {}) {
    this.ctx = ctx
    this.catalog = catalog
    this.authHub = authHub
    this.connectWaitMs = Math.max(500, Math.trunc(Number(connectWaitMs ?? DEFAULT_CONNECT_WAIT_MS)))
    this.installedPath = dataDir ? join(resolve(dataDir), 'connectors', 'installed.json') : null
    this.installed = safeReadInstalled(this.installedPath)

    /** @type {Map<string, { appId: string, config: any, instance: any, statusHandle: any }>} */
    this.mounted = new Map()
    /** @type {Map<string, Promise<any>>} */
    this.mounting = new Map()
    /** @type {Map<string, Set<string>>} agentId -> Set<appId> */
    this.unlockedByAgent = new Map()
    /** @type {Set<(agentId: string, appId: string) => void>} */
    this.unlockListeners = new Set()
    /** @type {Map<string, any>} appId -> active McpOAuthAuthorization owner */
    this.activeOwners = new Map()
    this.disposing = false
  }

  #persistInstalled() {
    if (!this.installedPath) return
    mkdirSync(dirname(this.installedPath), { recursive: true })
    const tmp = `${this.installedPath}.tmp-${process.pid}-${Date.now()}`
    writeFileSync(tmp, JSON.stringify(this.installed, null, 2), 'utf8')
    renameSync(tmp, this.installedPath)
  }

  onUnlock(listener) {
    this.unlockListeners.add(listener)
    return () => this.unlockListeners.delete(listener)
  }

  unlockApp(agentId, appId) {
    const aid = String(agentId ?? '')
    const app = String(appId ?? '')
    if (!aid || !app) return
    let set = this.unlockedByAgent.get(aid)
    if (!set) {
      set = new Set()
      this.unlockedByAgent.set(aid, set)
    }
    if (set.has(app)) return
    set.add(app)
    for (const listener of this.unlockListeners) {
      try { listener(aid, app) } catch {}
    }
  }

  isAppUnlocked(agentId, appId) {
    return this.unlockedByAgent.get(String(agentId ?? ''))?.has(String(appId ?? '')) ?? false
  }

  getUnlockedApps(agentId) {
    return new Set(this.unlockedByAgent.get(String(agentId ?? '')) ?? [])
  }

  isManagedServer(appId) {
    const clean = String(appId ?? '').trim().toLowerCase()
    return this.mounted.has(clean) || Boolean(this.catalog.get(clean)?.mcp)
  }

  /**
   * 为单个 Worker / Subagent 会话挂载动态 MCP 按需隔离：
   * - 任何被 `walnut-connectors` 托管且尚未被该会话 `app_prepare` 解锁的 `mcp__<appId>__*` 工具一律精确 deny；
   * - 同步在 `system-prompt/assemble` 过滤未解锁的 `mcp:<appId>*` 段落；
   * - 监听 `tools/change` 与 `onUnlock`，解锁后立即放行，不污染其他并发 Worker。
   */
  attachAgentScopeGuard(agentCtx, agentId) {
    const cleanAgentId = String(agentId ?? '')
    if (!cleanAgentId || !agentCtx?.tools) return () => {}

    let disposeRestriction = null
    let currentDenyKey = ''

    const syncRestriction = () => {
      const unlocked = this.getUnlockedApps(cleanAgentId)
      const allTools = typeof this.ctx.tools?.getAll === 'function' ? this.ctx.tools.getAll() : []
      const denyList = []
      for (const tool of allTools) {
        const name = String(tool?.name ?? '')
        if (!name.startsWith('mcp__')) continue
        const rest = name.slice('mcp__'.length)
        const sep = rest.indexOf('__')
        if (sep <= 0) continue
        const appId = rest.slice(0, sep)
        if (!this.isManagedServer(appId)) continue
        if (!unlocked.has(appId)) {
          denyList.push(name)
        }
      }
      denyList.sort()
      const nextKey = denyList.join('\u0000')
      if (nextKey === currentDenyKey) return
      currentDenyKey = nextKey
      if (disposeRestriction) {
        try { disposeRestriction() } catch {}
        disposeRestriction = null
      }
      if (denyList.length > 0) {
        disposeRestriction = agentCtx.tools.restrict({ deny: denyList })
      }
    }

    syncRestriction()
    const unsubTools = agentCtx.on('tools/change', () => syncRestriction())
    const unsubUnlock = this.onUnlock((unlockedAgentId) => {
      if (unlockedAgentId === cleanAgentId) {
        syncRestriction()
      }
    })
    const unsubPrompt = agentCtx.on('system-prompt/assemble', async (_assembly, _context, next) => {
      const result = await next()
      const unlocked = this.getUnlockedApps(cleanAgentId)
      return {
        ...result,
        sections: result.sections.filter((section) => {
          const name = String(section?.name ?? '')
          if (!name.startsWith('mcp:')) return true
          const rest = name.slice('mcp:'.length)
          const colon = rest.indexOf(':')
          const appId = colon === -1 ? rest : rest.slice(0, colon)
          if (!this.isManagedServer(appId)) return true
          return unlocked.has(appId)
        }),
      }
    })

    const cleanup = () => {
      if (disposeRestriction) {
        try { disposeRestriction() } catch {}
        disposeRestriction = null
      }
      try { unsubTools?.() } catch {}
      try { unsubUnlock?.() } catch {}
      try { unsubPrompt?.() } catch {}
    }
    agentCtx.effect?.(() => cleanup, 'walnut-connector-scope-guard')
    return cleanup
  }

  clearAgent(agentId) {
    this.unlockedByAgent.delete(String(agentId ?? ''))
  }

  getAccountMeta(appId) {
    return this.installed.apps?.[appId]?.account ?? null
  }

  async setAccountMeta(appId, account) {
    if (!this.installed.apps[appId]) {
      this.installed.apps[appId] = { appId, installedAt: Date.now() }
    }
    this.installed.apps[appId].account = account ?? null
    this.#persistInstalled()
    try {
      const metaKey = credentialKey('walnut-connectors', appId)
      await this.ctx.credentials.modifyRecord(metaKey, async () => ({
        kind: 'grant',
        payload: { appId, account: account ?? null, updatedAt: Date.now() },
      }))
    } catch {}
  }

  #buildMcpConfig(appEntry) {
    const mcp = appEntry?.mcp
    if (!mcp || mcp.transport !== 'streamable-http' || !mcp.url) {
      throw new Error(`Connector "${appEntry?.id}" is missing valid streamable-http MCP configuration`)
    }
    const input = {
      transport: 'streamable-http',
      serverName: appEntry.id,
      url: mcp.url,
      toolLoading: 'on-demand',
      startupTimeoutMs: mcp.startupTimeoutMs ?? 15_000,
      ...(mcp.headers ? { headers: mcp.headers } : {}),
      ...(mcp.oauth
        ? {
            oauth: {
              credentialKey: mcp.oauth.credentialKey ?? `mcp-client/${appEntry.id}`,
              ...(mcp.oauth.clientId ? { clientId: mcp.oauth.clientId } : {}),
              ...(mcp.oauth.scope ? { scope: mcp.oauth.scope } : {}),
              ...(mcp.oauth.requestTimeoutMs ? { requestTimeoutMs: mcp.oauth.requestTimeoutMs } : {}),
              ...(mcp.oauth.authorizationTimeoutMs ? { authorizationTimeoutMs: mcp.oauth.authorizationTimeoutMs } : {}),
            },
          }
        : {}),
    }
    return this.ctx.mcpClientHost.validate(input, ['connectors', appEntry.id])
  }

  async ensureMounted(appEntry) {
    const existing = this.mounted.get(appEntry.id)
    if (existing) return existing
    const inFlight = this.mounting.get(appEntry.id)
    if (inFlight) return inFlight

    const promise = (async () => {
      const config = this.#buildMcpConfig(appEntry)
      const instance = this.ctx.mcpClientHost.mount(config)
      const statusHandle = await instance.ready
      const record = { appId: appEntry.id, config, instance, statusHandle }
      this.mounted.set(appEntry.id, record)
      if (!this.installed.apps[appEntry.id]) {
        this.installed.apps[appEntry.id] = { appId: appEntry.id, installedAt: Date.now(), account: null }
        this.#persistInstalled()
      }
      return record
    })()

    this.mounting.set(appEntry.id, promise)
    try {
      return await promise
    } finally {
      if (this.mounting.get(appEntry.id) === promise) {
        this.mounting.delete(appEntry.id)
      }
    }
  }

  #waitForState(statusHandle, predicate, timeoutMs, signal) {
    const current = statusHandle.current()
    if (predicate(current)) return Promise.resolve(current)
    return new Promise((resolveState) => {
      let done = false
      let timer = null
      const finish = (state) => {
        if (done) return
        done = true
        if (timer) clearTimeout(timer)
        try { unsub() } catch {}
        if (signal) {
          try { signal.removeEventListener('abort', onAbort) } catch {}
        }
        resolveState(state)
      }
      const onAbort = () => finish(statusHandle.current())
      const unsub = statusHandle.onChange((next) => {
        if (predicate(next)) finish(next)
      })
      if (signal) {
        if (signal.aborted) {
          finish(statusHandle.current())
          return
        }
        signal.addEventListener('abort', onAbort, { once: true })
      }
      timer = setTimeout(() => finish(statusHandle.current()), timeoutMs)
      timer.unref?.()
    })
  }

  #listServerTools(appId) {
    const prefix = `mcp__${appId}__`
    const loaderTool = `${prefix}load_tools`
    const allTools = typeof this.ctx.tools?.getAll === 'function' ? this.ctx.tools.getAll() : []
    const registered = allTools
      .map((t) => t?.name)
      .filter((n) => typeof n === 'string' && n.startsWith(prefix))
    return {
      loaderTool,
      hasLoader: registered.includes(loaderTool),
      registeredTools: registered,
    }
  }

  async ensureReady(appEntry, { agentId, taskId = null, channelId = null, purpose = '', signal = null } = {}) {
    const mounted = await this.ensureMounted(appEntry)
    let state = await this.#waitForState(
      mounted.statusHandle,
      (s) => s.state === 'connected' || s.state === 'waiting-authorization' || s.state === 'failed' || s.state === 'closed',
      this.connectWaitMs,
      signal,
    )

    if (state.state === 'waiting-authorization' && mounted.config.oauth) {
      const authOutcome = await this.#authorizeOAuth(appEntry, mounted.config, {
        taskId,
        channelId,
        purpose,
        signal,
      })
      if (authOutcome.status !== 'connected') {
        return {
          ok: false,
          status: authOutcome.status,
          appId: appEntry.id,
          fallback: appEntry.fallback ?? 'web_search',
          reason: authOutcome.reason || `authorization_${authOutcome.status}`,
        }
      }
      // 凭据入库后 mcp-client 会自动重连，等待其进入 connected
      state = await this.#waitForState(
        mounted.statusHandle,
        (s) => s.state === 'connected' || s.state === 'failed' || s.state === 'closed',
        this.connectWaitMs,
        signal,
      )
    }

    if (state.state !== 'connected') {
      return {
        ok: false,
        status: 'failed',
        appId: appEntry.id,
        fallback: appEntry.fallback ?? 'web_search',
        reason: state.lastError || `mcp_state_${state.state}`,
      }
    }

    if (agentId) {
      this.unlockApp(agentId, appEntry.id)
    }
    const { loaderTool, hasLoader, registeredTools } = this.#listServerTools(appEntry.id)
    const account = this.getAccountMeta(appEntry.id)
    return {
      ok: true,
      status: 'ready',
      mode: 'mcp',
      appId: appEntry.id,
      ...(account?.label ? { accountLabel: account.label } : {}),
      loaderTool: hasLoader ? loaderTool : undefined,
      availableTools: registeredTools,
      usageHint: hasLoader
        ? `已连上 ${this.catalog.displayName(appEntry, 'zh')}。先调用 ${loaderTool} 按需加载所需工具，再直接调用对应工具。`
        : `已连上 ${this.catalog.displayName(appEntry, 'zh')}，可直接调用其已注册工具。`,
    }
  }

  async #authorizeOAuth(appEntry, validatedConfig, { taskId, channelId, purpose, signal }) {
    return this.authHub.runExclusive({
      appId: appEntry.id,
      taskId,
      channelId,
      purpose: purpose || `用来继续你在 ${this.catalog.displayName(appEntry, 'zh')} 的操作`,
      signal,
      driver: (controls) => new Promise((resolveDriver) => {
        let settled = false
        let publishedUrl = false
        let owner = null
        let activeAttemptId = null

        const done = (outcome) => {
          if (settled) return
          settled = true
          if (this.activeOwners.get(appEntry.id) === owner) {
            this.activeOwners.delete(appEntry.id)
          }
          void owner?.dispose?.().catch(() => {})
          resolveDriver(outcome)
        }

        const handleView = () => {
          if (settled || !owner) return
          const view = owner.current()
          if (!view) return
          activeAttemptId = view.id
          if (view.phase === 'waiting-browser' && view.authorizationUrl && !publishedUrl) {
            publishedUrl = true
            const allowed = controls.publishUrl(view.authorizationUrl, null)
            if (!allowed) {
              done({ status: 'failed', reason: 'disallowed_auth_url' })
            }
            return
          }
          if (view.phase === 'authorized') {
            done({ status: 'connected' })
            return
          }
          if (view.phase === 'cancelled') {
            done({ status: 'cancelled', reason: 'oauth_cancelled' })
            return
          }
          if (view.phase === 'failed') {
            done({ status: 'failed', reason: view.lastError || 'oauth_failed' })
          }
        }

        owner = this.ctx.mcpClientHost.authorization(validatedConfig, handleView)
        this.activeOwners.set(appEntry.id, owner)

        controls.setCancelHandler(async () => {
          try {
            if (activeAttemptId) {
              await owner.cancel(activeAttemptId)
            } else {
              owner.retire()
            }
          } catch {}
        })

        owner.start().then(
          (view) => {
            activeAttemptId = view.id
            handleView()
          },
          (err) => {
            done({ status: 'failed', reason: String(err?.message ?? err) })
          },
        )
      }),
    })
  }

  async isConnected(appId) {
    const mounted = this.mounted.get(appId)
    if (mounted?.statusHandle?.current()?.state === 'connected') return true
    const app = this.catalog.get(appId)
    const credKeyStr = app?.mcp?.oauth?.credentialKey ?? `mcp-client/${appId}`
    try {
      const record = await this.ctx.credentials.readRecord(credKeyStr)
      return Boolean(record)
    } catch {
      return false
    }
  }

  async disconnect(appId) {
    const cleanId = String(appId ?? '').trim().toLowerCase()
    const owner = this.activeOwners.get(cleanId)
    if (owner) {
      this.activeOwners.delete(cleanId)
      try { await owner.dispose() } catch {}
    }
    const mounted = this.mounted.get(cleanId)
    if (mounted) {
      this.mounted.delete(cleanId)
      try { await mounted.instance.dispose() } catch {}
    }

    for (const set of this.unlockedByAgent.values()) {
      set.delete(cleanId)
    }

    // 清理该应用相关的全部凭据记录（主令牌 + 动态注册客户端记录 + 账号元数据）
    const app = this.catalog.get(cleanId)
    const baseKey = app?.mcp?.oauth?.credentialKey ?? `mcp-client/${cleanId}`
    const clientPrefix = `${baseKey}-client-`
    const metaKey = `walnut-connectors/${cleanId}`
    try {
      const records = await this.ctx.credentials.listRecords()
      for (const entry of records) {
        const k = String(entry.key)
        if (k === baseKey || k.startsWith(clientPrefix) || k === metaKey) {
          await this.ctx.credentials.deleteRecord(entry.key)
        }
      }
    } catch {}

    if (this.installed.apps[cleanId]) {
      delete this.installed.apps[cleanId]
      this.#persistInstalled()
    }
    return { ok: true, appId: cleanId, revokedRemote: false }
  }

  async dispose() {
    this.disposing = true
    for (const owner of [...this.activeOwners.values()]) {
      try { await owner.dispose() } catch {}
    }
    this.activeOwners.clear()
    for (const record of [...this.mounted.values()]) {
      try { await record.instance.dispose() } catch {}
    }
    this.mounted.clear()
    this.unlockedByAgent.clear()
    this.unlockListeners.clear()
  }
}
