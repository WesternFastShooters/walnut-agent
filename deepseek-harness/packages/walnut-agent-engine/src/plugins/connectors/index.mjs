import { ConnectorCatalog } from './catalog.mjs'
import { WalnutAuthHub } from './auth-hub.mjs'
import { WalnutMcpRuntime } from './mcp-runtime.mjs'
import { attachConnectorActionGuard } from './action-guard.mjs'
import { registerConnectorTools, WORKER_CONNECTOR_TOOLS } from './tools.mjs'

export { ConnectorCatalog } from './catalog.mjs'
export { WalnutCredentialProvider } from './credential-store.mjs'
export { WalnutWebServerAdapter } from './webserver-adapter.mjs'
export { WalnutAuthHub, DEFAULT_CONNECT_TIMEOUT_MS, MAX_CONSECUTIVE_CONNECT_FAILURES, DEFAULT_USER_ACTION_TIMEOUT_MS } from './auth-hub.mjs'
export { WalnutMcpRuntime } from './mcp-runtime.mjs'
export { attachConnectorActionGuard } from './action-guard.mjs'
export { WORKER_CONNECTOR_TOOLS } from './tools.mjs'

export const name = 'walnut-connectors'
export const inject = ['credentials', 'authorization', 'tools', 'mcpClientHost', 'approval', 'systemPrompt']

export function apply(ctx, config = {}) {
  const catalog = config.catalog ?? new ConnectorCatalog({
    dataDir: config.dataDir,
    allowLoopbackAuthForTests: config.allowLoopbackAuthForTests,
  })
  const authHub = config.authHub ?? new WalnutAuthHub(ctx, catalog, {
    timeoutMs: config.connectTimeoutMs,
    maxConsecutiveFailures: config.maxConsecutiveFailures,
    userActionTimeoutMs: config.userActionTimeoutMs,
  })
  const mcpRuntime = config.mcpRuntime ?? new WalnutMcpRuntime(ctx, {
    catalog,
    authHub,
    dataDir: config.dataDir,
    connectWaitMs: config.connectWaitMs,
  })
  const actionGuard = attachConnectorActionGuard(ctx, {
    catalog,
    mcpRuntime,
    phoneBridge: config.phoneBridge,
  })
  const disposeTools = registerConnectorTools(ctx, {
    store: config.store,
    catalog,
    mcpRuntime,
    authHub,
  })

  if (typeof config.onReady === 'function') {
    config.onReady({ catalog, authHub, mcpRuntime, actionGuard })
  }

  ctx.effect(() => () => {
    try { disposeTools() } catch {}
    try { actionGuard.dispose() } catch {}
    try { authHub.dispose() } catch {}
    void mcpRuntime.dispose().catch(() => {})
  }, 'walnut-connectors')
}
