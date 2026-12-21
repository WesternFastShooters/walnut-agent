import { existsSync, mkdirSync, readFileSync } from 'node:fs'
import { delimiter, dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

import { Context } from '@deepseek-ai/cordis'
import LlmRuntime from '@deepseek-ai/dsh-llm'
import * as llmDeepseek from '@deepseek-ai/dsh-llm-deepseek-api-key'
import * as llmRetry from '@deepseek-ai/dsh-llm-retry'
import DeepSeekAuth from '@deepseek-ai/dsh-deepseek-auth'
import AuthorizationService from '@deepseek-ai/dsh-authorization'
import Storage from '@deepseek-ai/dsh-storage'
import * as storageSqlite from '@deepseek-ai/dsh-storage-sqlite'
import * as storageDomain from '@deepseek-ai/dsh-storage-domain'
import LocalFileSystem from '@deepseek-ai/dsh-fs-local'
import LocalSubprocessRuntime from '@deepseek-ai/dsh-subprocess-local'
import LocalSandboxProvider from '@deepseek-ai/dsh-sandbox-local'
import SandboxPolicyService from '@deepseek-ai/dsh-sandbox-policy'
import LocalSpillStore from '@deepseek-ai/dsh-spill-local'
import * as spillPolicy from '@deepseek-ai/dsh-spill-policy'
import NodePtcRuntime from '@deepseek-ai/dsh-ptc-runtime-node'
import WorkingDirectoryService from '@deepseek-ai/dsh-working-directory'
import SessionStore from '@deepseek-ai/dsh-session-store'
import PersistedSessionDataService from '@deepseek-ai/dsh-session-data-persisted'
import SessionProjectionRegistry from '@deepseek-ai/dsh-session-projection'
import * as sessionPersistence from '@deepseek-ai/dsh-session-persistence-jsonl'
import SessionQueryEngine from '@deepseek-ai/dsh-session-query'
import * as sessionCheckpointPolicy from '@deepseek-ai/dsh-session-checkpoint-policy'
import TokenMeter from '@deepseek-ai/dsh-token-meter'
import ToolResultPruner from '@deepseek-ai/dsh-compaction-tool-result-pruner'
import SystemPrompt from '@deepseek-ai/dsh-system-prompt'
import ToolsService from '@deepseek-ai/dsh-tools'
import * as toolRegistryNative from '@deepseek-ai/dsh-tool-registry-native'
import AgentRegistry from '@deepseek-ai/dsh-agent'
import AgentLoop from '@deepseek-ai/dsh-agent-loop'
import SkillRegistry from '@deepseek-ai/dsh-skill'
import * as skillFilesystem from '@deepseek-ai/dsh-skill-filesystem'
import * as toolSkill from '@deepseek-ai/dsh-tool-skill'
import McpResourceRuntime from '@deepseek-ai/dsh-mcp-resources'
import * as mcpClient from '@deepseek-ai/dsh-mcp-client'
import SubagentRuntime from '@deepseek-ai/dsh-subagent'
import * as subagentSpawnInProcess from '@deepseek-ai/dsh-subagent-spawn-in-process'
import * as subagentForkInProcess from '@deepseek-ai/dsh-subagent-fork-in-process'
import * as toolSubagent from '@deepseek-ai/dsh-tool-subagent'
import * as toolSubagentControl from '@deepseek-ai/dsh-tool-subagent-control'
import ApprovalService from '@deepseek-ai/dsh-user-approval'
import UserQuestionService from '@deepseek-ai/dsh-user-questions'
import GoalService from '@deepseek-ai/dsh-goal'
import * as goalRoundDriver from '@deepseek-ai/dsh-goal-round-driver'
import * as toolGoal from '@deepseek-ai/dsh-tool-goal'
import PlanModeController from '@deepseek-ai/dsh-plan-mode'
import * as toolTodo from '@deepseek-ai/dsh-tool-todo'
import ScheduleService from '@deepseek-ai/dsh-schedule'
import * as toolSchedule from '@deepseek-ai/dsh-tool-schedule'
import WebRuntime from '@deepseek-ai/dsh-web'
import * as webFetchHttp from '@deepseek-ai/dsh-web-fetch-http'
import * as webSearchDeepseek from '@deepseek-ai/dsh-web-search-deepseek'
import * as toolWeb from '@deepseek-ai/dsh-tool-web'
import * as timeContext from '@deepseek-ai/dsh-time-context'
import * as repeatToolReminder from '@deepseek-ai/dsh-repeat-tool-reminder'
import * as timeoutPolicy from '@deepseek-ai/dsh-tool-call-timeout-policy'

import { WalnutStore, EVERYTHING_CHANNEL_ID } from './store/walnut-store.mjs'
import { WalnutChannelManager } from './channel-manager.mjs'
import { WalnutWorkerManager } from './worker-manager.mjs'
import { WalnutSummaryOrganizer } from './summary-organizer.mjs'
import WalnutCompactionEngine from './plugins/compaction.mjs'
import WalnutLocalAttachments from './plugins/local-attachments.mjs'
import * as walnutChannelContext from './plugins/channel-context.mjs'
import * as walnutRecallTools from './plugins/recall-tools.mjs'
import * as walnutTaskTools from './plugins/task-tools.mjs'
import * as walnutSummaryTools from './plugins/summary-tools.mjs'
import * as walnutEventHub from './plugins/event-hub.mjs'
import { WalnutEventHub } from './plugins/event-hub.mjs'
import { WalnutEventConsumer } from './plugins/event-consumer.mjs'
import { WalnutSocialAgent } from './social-agent.mjs'
import * as walnutFreeWebSearch from './plugins/free-web-search.mjs'
import * as walnutPhoneTools from './plugins/phone-tools.mjs'
import { registerWorkerPhoneTools } from './plugins/phone-tools.mjs'
import * as walnutApprovalBridge from './plugins/approval-bridge.mjs'
import { WalnutApprovalHub } from './plugins/approval-bridge.mjs'
import { PhoneBridgeClient } from './phone/phone-bridge-client.mjs'
import { PhoneLiveHub } from './phone/phone-live-hub.mjs'
import { createSandboxProvider } from './sandbox/sandbox-bridge-client.mjs'
import { registerWorkerSandboxTools } from './plugins/sandbox-tools.mjs'
import { WalnutReviewWorker } from './rsi/review-worker.mjs'
import { WalnutDreamWorker } from './rsi/dream-worker.mjs'
import { WalnutDreamScheduler } from './rsi/dream-scheduler.mjs'
import { WalnutRollbackMonitor } from './rsi/rollback-monitor.mjs'
import { WalnutConversationCoach } from './rsi/conversation-coach.mjs'
import { installSkillAudienceFilter, resolveAgentAudience } from './rsi/skill-audience.mjs'
import { WalnutUsageTracker, attachUsageGuard } from './plugins/usage-tracker.mjs'
import { WalnutTraceRecorder } from './plugins/trace-recorder.mjs'
import { WalnutCredentialProvider } from './plugins/connectors/credential-store.mjs'
import { WalnutWebServerAdapter } from './plugins/connectors/webserver-adapter.mjs'
import * as walnutConnectors from './plugins/connectors/index.mjs'
import { WORKER_CONNECTOR_TOOLS } from './plugins/connectors/index.mjs'

export { WORKER_CONNECTOR_TOOLS } from './plugins/connectors/index.mjs'
export { WalnutUsageTracker, attachUsageGuard, extractUsageTotalTokens, extractUsageBreakdown, localDateKey } from './plugins/usage-tracker.mjs'

export {
  WalnutEventConsumer,
  AMBIENT_MODES,
  formatEventLine,
  formatEventsForPrompt,
} from './plugins/event-consumer.mjs'
export { WalnutStore, EVERYTHING_CHANNEL_ID } from './store/walnut-store.mjs'
export {
  WalnutChannelManager,
  FRONTDESK_ALLOWED_TOOLS,
  FRONTDESK_DENIED_TOOLS,
  isFrontdeskDeniedTool,
  isWorkerOnlyPromptSection,
  normalizeMessageSegments,
  synthesizeSegmentsContent,
  estimateTextTokens,
  estimateMessageTokens,
  selectWindowCutIndex,
  DEFAULT_LOW_WATERMARK_TOKENS,
  DEFAULT_HIGH_WATERMARK_TOKENS,
  DEFAULT_IDLE_CUT_MS,
  DEFAULT_TOPIC_GAP_MS,
  DEFAULT_FRONTDESK_TOOL_BUDGET_MS,
  DEFAULT_FRONTDESK_MAX_TOOL_STEPS,
} from './channel-manager.mjs'
export {
  WalnutWorkerManager,
  DEFAULT_SUBAGENT_TIMEOUT_MS,
  DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK,
  DEFAULT_MAX_CONCURRENT_SUBAGENTS_GLOBAL,
  FRONTDESK_ONLY_TOOLS,
  DSH_SUBAGENT_TOOLS,
  WORKER_COORDINATION_TOOLS,
  WORKER_DENIED_TOOLS,
  SUBAGENT_DENIED_TOOLS,
  WORKER_RULES_PROMPT,
  SUBAGENT_RULES_PROMPT,
} from './worker-manager.mjs'
export { WalnutSummaryOrganizer, DEFAULT_MAX_CATALOG_TITLES } from './summary-organizer.mjs'
export { WalnutCompactionEngine, WALNUT_COMPACTION_INSTRUCTION } from './plugins/compaction.mjs'
export { WalnutLocalAttachments, inspectImageHeader } from './plugins/local-attachments.mjs'
export {
  createWindowSnapshotRegistry,
  captureChannelSnapshot,
  buildVolatileTailContext,
  formatFrontdeskLocalTime,
  DEFAULT_MAX_ACTIVE_SUMMARY_TITLES,
} from './plugins/channel-context.mjs'
export { PhoneBridgeClient } from './phone/phone-bridge-client.mjs'
export { PhoneLiveHub } from './phone/phone-live-hub.mjs'
export { WalnutReviewWorker } from './rsi/review-worker.mjs'
export { WalnutDreamWorker, DREAM_PHASES } from './rsi/dream-worker.mjs'
export { WalnutDreamScheduler } from './rsi/dream-scheduler.mjs'
export { WalnutRollbackMonitor, listLearnedSkillFiles } from './rsi/rollback-monitor.mjs'
export {
  WalnutConversationCoach,
  DISPATCH_NOTE_KEY,
  PROACTIVE_POLICY_KEY,
} from './rsi/conversation-coach.mjs'
export {
  installSkillAudienceFilter,
  resolveAgentAudience,
  filterSkillsForAudience,
} from './rsi/skill-audience.mjs'
export * as rsiRules from './rsi/rules.mjs'
export {
  FRONTDESK_PHONE_TOOLS,
  WORKER_PHONE_TOOLS,
  DEFAULT_FRONTDESK_PHONE_TIMEOUT_MS,
  registerWorkerPhoneTools,
} from './plugins/phone-tools.mjs'
export {
  WalnutApprovalHub,
  DEFAULT_APPROVAL_TIMEOUT_MS,
} from './plugins/approval-bridge.mjs'
export {
  WalnutEventHub,
  ALLOWED_EVENT_KINDS,
  isVerificationCodeSms,
  isMarketingSms,
} from './plugins/event-hub.mjs'
export {
  AndroidMikaSandboxProvider,
  createSandboxProvider,
  assertValidSandboxProvider,
  normalizeSandboxRelativePath,
  sanitizeWorkspaceDirName,
  SandboxPathError,
  SandboxUnavailableError,
  SANDBOX_WORK_ROOT,
  SANDBOX_PROVIDER_KINDS,
} from './sandbox/sandbox-bridge-client.mjs'
export {
  WORKER_SANDBOX_TOOLS,
  WORKER_SANDBOX_PROMPT,
  registerWorkerSandboxTools,
} from './plugins/sandbox-tools.mjs'

function splitDirList(raw) {
  if (Array.isArray(raw)) {
    return raw.flatMap((item) => splitDirList(item))
  }
  if (typeof raw !== 'string') return []
  const trimmed = raw.trim()
  if (!trimmed) return []
  const sep = trimmed.includes(delimiter) ? delimiter : ','
  return trimmed
    .split(sep)
    .map((s) => s.trim())
    .filter(Boolean)
}

export const BUILTIN_SKILLS_DIR = resolve(dirname(fileURLToPath(import.meta.url)), '..', 'skills')

export function resolveBundledSkillDir(options = {}) {
  if (options.bundledSkillDir !== undefined) {
    return options.bundledSkillDir ? resolve(options.bundledSkillDir) : undefined
  }
  if (options.includeBuiltinSkills === true) {
    return BUILTIN_SKILLS_DIR
  }
  if (options.includeBuiltinSkills === false) {
    return undefined
  }
  if (options.skillDirs !== undefined) {
    return undefined
  }
  return BUILTIN_SKILLS_DIR
}

export function resolveSkillDirs(options = {}, dataDir = resolve('.walnut-agent')) {
  const raw = options.skillDirs !== undefined
    ? options.skillDirs
    : (process.env.WALNUT_SKILLS_DIRS !== undefined ? process.env.WALNUT_SKILLS_DIRS : [resolve(dataDir, 'skills')])
  const seen = new Set()
  const out = []
  for (const dir of splitDirList(raw)) {
    const abs = resolve(dir)
    if (!seen.has(abs)) {
      seen.add(abs)
      out.push(abs)
    }
  }
  return out
}

const MCP_SERVER_NAME_PATTERN = /^[A-Za-z0-9_-]{1,32}$/

function normalizeOneMcpServer(serverName, entry) {
  if (!entry || typeof entry !== 'object') return null
  if (entry.disabled === true || entry.enabled === false) return null

  const cleanName = String(entry.serverName ?? serverName ?? '').trim()
  if (!cleanName || !MCP_SERVER_NAME_PATTERN.test(cleanName)) {
    return null
  }

  const transport = entry.transport
    ?? (typeof entry.url === 'string' && entry.url.trim() ? 'streamable-http' : (typeof entry.command === 'string' && entry.command.trim() ? 'stdio' : null))

  if (transport === 'stdio') {
    if (typeof entry.command !== 'string' || !entry.command.trim()) return null
    const cfg = {
      transport: 'stdio',
      serverName: cleanName,
      command: entry.command.trim(),
      args: Array.isArray(entry.args) ? entry.args.map(String) : [],
      env: entry.env && typeof entry.env === 'object' ? Object.fromEntries(Object.entries(entry.env).map(([k, v]) => [k, String(v)])) : {},
    }
    if (typeof entry.cwd === 'string') cfg.cwd = entry.cwd
    if (entry.toolCallTimeoutMs !== undefined) cfg.toolCallTimeoutMs = Number(entry.toolCallTimeoutMs)
    if (entry.startupTimeoutMs !== undefined) cfg.startupTimeoutMs = Number(entry.startupTimeoutMs)
    if (entry.closeTimeoutMs !== undefined) cfg.closeTimeoutMs = Number(entry.closeTimeoutMs)
    if (entry.expandTemplates !== undefined) cfg.expandTemplates = Boolean(entry.expandTemplates)
    if (entry.failOnStartupError !== undefined) cfg.failOnStartupError = Boolean(entry.failOnStartupError)
    if (entry.maxInstructionBytes !== undefined) cfg.maxInstructionBytes = Number(entry.maxInstructionBytes)
    if (entry.reconnect && typeof entry.reconnect === 'object') cfg.reconnect = entry.reconnect
    return cfg
  }

  if (transport === 'streamable-http') {
    if (typeof entry.url !== 'string' || !entry.url.trim()) return null
    const cfg = {
      transport: 'streamable-http',
      serverName: cleanName,
      url: entry.url.trim(),
      headers: entry.headers && typeof entry.headers === 'object' ? Object.fromEntries(Object.entries(entry.headers).map(([k, v]) => [k, String(v)])) : {},
    }
    if (entry.toolCallTimeoutMs !== undefined) cfg.toolCallTimeoutMs = Number(entry.toolCallTimeoutMs)
    if (entry.startupTimeoutMs !== undefined) cfg.startupTimeoutMs = Number(entry.startupTimeoutMs)
    if (entry.closeTimeoutMs !== undefined) cfg.closeTimeoutMs = Number(entry.closeTimeoutMs)
    if (entry.expandTemplates !== undefined) cfg.expandTemplates = Boolean(entry.expandTemplates)
    if (entry.failOnStartupError !== undefined) cfg.failOnStartupError = Boolean(entry.failOnStartupError)
    if (entry.maxInstructionBytes !== undefined) cfg.maxInstructionBytes = Number(entry.maxInstructionBytes)
    if (entry.reconnect && typeof entry.reconnect === 'object') cfg.reconnect = entry.reconnect
    return cfg
  }

  return null
}

function normalizeMcpServerCollection(raw) {
  if (!raw) return []
  const unwrapped = (!Array.isArray(raw) && typeof raw === 'object' && raw.mcpServers && typeof raw.mcpServers === 'object')
    ? raw.mcpServers
    : raw

  const out = []
  const seen = new Set()
  const pushNormalized = (name, entry) => {
    const cfg = normalizeOneMcpServer(name, entry)
    if (!cfg || seen.has(cfg.serverName)) return
    seen.add(cfg.serverName)
    out.push(cfg)
  }

  if (Array.isArray(unwrapped)) {
    for (const item of unwrapped) {
      pushNormalized(item?.serverName ?? item?.name, item)
    }
  } else if (typeof unwrapped === 'object') {
    for (const [key, value] of Object.entries(unwrapped)) {
      pushNormalized(key, value)
    }
  }
  return out
}

export function resolveMcpServerConfigs(options = {}, dataDir = resolve('.walnut-agent')) {
  if (options.mcpServers !== undefined) {
    return {
      configPath: null,
      servers: normalizeMcpServerCollection(options.mcpServers),
    }
  }

  const explicitPath = options.mcpConfigPath ?? process.env.WALNUT_MCP_CONFIG
  const candidatePath = explicitPath ? resolve(explicitPath) : resolve(dataDir, 'mcp.json')
  if (!existsSync(candidatePath)) {
    return { configPath: explicitPath ? candidatePath : null, servers: [] }
  }

  try {
    const raw = JSON.parse(readFileSync(candidatePath, 'utf8'))
    return {
      configPath: candidatePath,
      servers: normalizeMcpServerCollection(raw),
    }
  } catch (err) {
    console.warn(`[walnut-agent-engine] Failed to parse MCP config at ${candidatePath}: ${err?.message ?? err}`)
    return { configPath: candidatePath, servers: [] }
  }
}

export async function createWalnutRuntime(options = {}) {
  const ctx = new Context()
  const dbPath = options.dbPath ?? './.walnut-agent/walnut.db'
  const sessionsDir = options.sessionsDir ?? './.walnut-agent/sessions'
  const dataDir = options.dataDir
    ? resolve(options.dataDir)
    : (dbPath && dbPath !== ':memory:' ? dirname(resolve(dbPath)) : resolve('.walnut-agent'))
  const workingDirectory = resolve(options.workingDirectory ?? process.cwd())
  const skillDirs = resolveSkillDirs(options, dataDir)
  const bundledSkillDir = resolveBundledSkillDir(options)
  const mcpConfig = resolveMcpServerConfigs(options, dataDir)
  const personaPrefix = options.personaPrefix ?? '你是用户的随身个人生活助手。'
  const rsiOptions = options.rsi === false ? { enabled: false } : { ...(options.rsi ?? {}) }
  const rsiEnabled = options.rsi !== false && rsiOptions.enabled !== false
  const store = options.store ?? new WalnutStore(dbPath)
  const ownsStore = !options.store
  const dshStoragePath = options.dshStoragePath
    ?? (dbPath === ':memory:' ? ':memory:' : resolve(dataDir, 'dsh-storage.db'))
  const spillRoot = options.spillRoot ?? resolve(dataDir, 'spill')
  const attachmentsRoot = options.attachmentsRoot ?? resolve(dataDir, 'attachments', 'v1')

  // Stage 0: 存储与附件底座（优先于 LlmRuntime / ToolsService / McpResourceRuntime / AgentRegistry 就绪）
  await Promise.all([
    ctx.plugin(Storage),
    ctx.plugin(LocalSpillStore, { root: spillRoot }),
    ctx.plugin(WalnutLocalAttachments, {
      dataDir,
      root: attachmentsRoot,
      ...(options.attachments ?? {}),
    }),
  ].map((f) => f.await()))

  // Stage 1: 无跨服务依赖的基础底座
  const phoneBridge = options.phoneBridge ?? new PhoneBridgeClient({
    ...(options.phone ?? {}),
    ...(options.phoneBridgeUrl !== undefined ? { url: options.phoneBridgeUrl } : {}),
    ...(options.phoneBridgeToken !== undefined ? { token: options.phoneBridgeToken } : {}),
  })

  const connectorsOpts = options.connectors ?? {}
  const connectorsMemoryOnly = connectorsOpts.memoryOnly
    ?? (dbPath === ':memory:' && !options.dataDir)
    ?? false
  const stage1 = [
    ctx.plugin(WalnutCredentialProvider, {
      dataDir,
      phoneBridge,
      memoryOnly: connectorsMemoryOnly || (!phoneBridge.isConfigured() && !connectorsOpts.localKey),
      ...(connectorsOpts.localKey !== undefined ? { localKey: connectorsOpts.localKey } : {}),
      ...(connectorsOpts.vaultPath !== undefined ? { vaultPath: connectorsOpts.vaultPath } : {}),
      ...(connectorsOpts.env !== undefined ? { env: connectorsOpts.env } : {}),
    }),
    ctx.plugin(LlmRuntime),
    ctx.plugin(DeepSeekAuth),
    ctx.plugin(LocalFileSystem),
    ctx.plugin(LocalSubprocessRuntime),
    ctx.plugin(LocalSandboxProvider),
    ctx.plugin(SessionStore),
    ctx.plugin(PersistedSessionDataService),
    ctx.plugin(sessionPersistence, { root: sessionsDir, compression: 'none' }),
    ctx.plugin(SkillRegistry),
    // 抓取固定用免费 HTTP 后端：避免与 DeepSeek Fetch API 同时可用时出现 WEB_PROVIDER_AMBIGUOUS
    ctx.plugin(WebRuntime, {
      fetchProvider: options.webFetchProvider ?? 'http',
      // 搜索：先由当前模型路由声明自己的原生搜索（nativeSearchFor），没有就落到免费搜索
      fallbackSearchProvider: options.webFallbackSearchProvider ?? 'free-search',
    }),
    ctx.plugin(UserQuestionService),
  ]
  await Promise.all(stage1.map((f) => f.await()))

  // 前后台 Skill 严格隔离：目录 / skill 工具 / `/name` 手势都按当前 Agent 身份过滤
  // （前台只见 frontdesk-* 表达类，后台只见执行/手机操作类，含 learned-*）
  installSkillAudienceFilter(ctx.skills)

  const usageTracker = options.usageTracker ?? new WalnutUsageTracker({
    dataDir,
    memoryOnly: options.usage?.memoryOnly ?? (dbPath === ':memory:' && !options.dataDir),
    ...(options.usage ?? {}),
  })
  const disposeUsageGuard = attachUsageGuard(ctx, usageTracker)

  // RSI 会往技能根目录写学到的技能：目录必须在技能发现之前就存在，否则 watcher 挂不上，
  // 全新安装后做梦学到的技能要重启才能被发现
  if (rsiEnabled && (options.dataDir || dbPath !== ':memory:')) {
    const earlySkillsRoot = rsiOptions.skillsRoot ?? skillDirs[0] ?? resolve(dataDir, 'skills')
    try { mkdirSync(earlySkillsRoot, { recursive: true }) } catch {}
  }

  // Stage 2: 投影注册表 / 存储后端 / 授权与本地回调适配 / LLM 路由 / Web 后端 / 本地技能发现
  const stage2 = [
    ctx.plugin(AuthorizationService),
    ctx.plugin(WalnutWebServerAdapter, {
      ...(connectorsOpts.origin !== undefined ? { origin: connectorsOpts.origin } : {}),
      ...(connectorsOpts.returnUrl !== undefined ? { returnUrl: connectorsOpts.returnUrl } : {}),
      ...(connectorsOpts.redirectOnSuccess !== undefined ? { redirectOnSuccess: connectorsOpts.redirectOnSuccess } : {}),
    }),
    ctx.plugin(storageSqlite, { path: dshStoragePath }),
    ctx.plugin(SessionProjectionRegistry),
    ...(options.enableDeepseekProvider !== false
      ? [
          ctx.plugin(llmDeepseek, { apiKeyEnv: options.apiKeyEnv ?? 'DEEPSEEK_API_KEY' }),
          // DeepSeek 官方 API 原生搜索（Anthropic 兼容 Messages + web_search_20250305，按 token 计费、无按次搜索费）
          ctx.plugin(webSearchDeepseek, { apiKeyEnv: options.apiKeyEnv ?? 'DEEPSEEK_API_KEY' }),
        ]
      : []),
    ctx.plugin(webFetchHttp, options.webFetchHttp ?? {}),
    // 没有原生搜索提供方时（例如切到其他模型）自动回退到免费搜索
    ctx.plugin(walnutFreeWebSearch, options.freeWebSearch ?? {}),
    ctx.plugin(skillFilesystem, {
      customSkillDirs: skillDirs,
      ...(bundledSkillDir !== undefined ? { bundledSkillDir } : {}),
      includeDefaultRoots: options.includeDefaultSkillRoots ?? false,
      // RSI 会往技能目录里写学到的技能；没有 watcher 时新技能要重启才能被发现
      watch: options.watchSkills ?? rsiEnabled,
    }),
  ]
  await Promise.all(stage2.map((f) => f.await()))

  // Stage 3: 依赖投影与存储域的核心服务
  const stage3 = [
    ctx.plugin(storageDomain, { backend: 'sqlite' }),
    ctx.plugin(SystemPrompt, {
      includeHarnessIdentity: false,
      includeRuntimeContext: false,
      personaPrefix,
    }),
    ctx.plugin(TokenMeter),
    ctx.plugin(AgentRegistry),
    ctx.plugin(WorkingDirectoryService, { defaultDirectory: workingDirectory }),
    ctx.plugin(ApprovalService, { policy: options.approvalPolicy ?? 'ask' }),
    ctx.plugin(SandboxPolicyService, {
      mode: options.sandboxMode ?? 'danger-full-access',
      workspaceRoot: workingDirectory,
    }),
    ctx.plugin(SessionQueryEngine),
  ]
  await Promise.all(stage3.map((f) => f.await()))

  const windowOpts = options.window ?? {}
  const maxActiveSummaryTitles =
    options.maxActiveSummaryTitles ?? windowOpts.maxActiveSummaryTitles ?? walnutChannelContext.DEFAULT_MAX_ACTIVE_SUMMARY_TITLES
  const windowSnapshots = walnutChannelContext.createWindowSnapshotRegistry(store, {
    maxActiveSummaryTitles,
  })

  const sandboxWorkspacesDir = options.sandboxWorkspacesDir
    ?? process.env.WALNUT_SANDBOX_WORKSPACES_DIR
    ?? resolve(dataDir, 'sandbox', 'workspaces')
  const sandboxProvider = createSandboxProvider({
    sandboxProvider: options.sandboxProvider,
    url: options.sandboxBridgeUrl !== undefined
      ? options.sandboxBridgeUrl
      : (options.phoneBridgeUrl !== undefined ? options.phoneBridgeUrl : phoneBridge.baseUrl),
    token: options.sandboxBridgeToken !== undefined
      ? options.sandboxBridgeToken
      : (options.phoneBridgeToken !== undefined ? options.phoneBridgeToken : phoneBridge.token),
    fetchImpl: options.sandboxFetchImpl ?? phoneBridge.fetchImpl,
    workspacesDir: sandboxWorkspacesDir,
  })

  const phoneLiveHub = new PhoneLiveHub(ctx, {
    bridge: phoneBridge,
    store,
    statePollIntervalMs: options.phoneStatePollIntervalMs,
  })

  const approvalHub = new WalnutApprovalHub(ctx, store, {
    timeoutMs: options.approvalTimeoutMs,
  })

  const eventHub = new WalnutEventHub(ctx, { ...(options.events ?? {}), store })
  const traceRecorder = new WalnutTraceRecorder(ctx, store).start()

  const connectorsRef = {
    catalog: null,
    authHub: null,
    mcpRuntime: null,
    actionGuard: null,
  }

  const userDecorateWorker = options.decorateWorker ?? null
  const composedDecorateWorker = async (agentCtx, info) => {
    const workerAgentId = info.task?.id ? `walnut-task-${info.task.id}` : ''
    if (workerAgentId && connectorsRef.mcpRuntime) {
      connectorsRef.mcpRuntime.attachAgentScopeGuard(agentCtx, workerAgentId)
    }
    const workspaceKey = info.workspaceKey ?? info.task?.id ?? 'default'
    if (options.enableWorkerSandbox !== false && sandboxProvider) {
      registerWorkerSandboxTools(agentCtx, {
        task: info.task,
        workspaceKey,
        provider: sandboxProvider,
        traceRecorder,
        onExportFile: (exported) => info.manager?.registerExportedArtifact?.(info.task?.id, exported),
      })
    }
    const canSpawnPhoneSubagent = options.enablePhoneTaskSubagent !== false
      && typeof info.manager?.runPhoneOperatorSubagent === 'function'
    registerWorkerPhoneTools(agentCtx, {
      task: info.task,
      bridge: phoneBridge,
      liveHub: phoneLiveHub,
      store,
      traceRecorder,
      includePhoneTask: true,
      runPhoneSubagent: canSpawnPhoneSubagent
        ? ({ goal, hint, timeoutMs }, signal) => info.manager.runPhoneOperatorSubagent(
            info.task,
            { goal, hint, timeoutMs },
            signal,
            {
              setupPhoneTools: (subAgentCtx, subInfo) => {
                registerWorkerPhoneTools(subAgentCtx, {
                  task: subInfo.task,
                  bridge: phoneBridge,
                  liveHub: phoneLiveHub,
                  store,
                  traceRecorder,
                  includePhoneTask: false,
                  runPhoneSubagent: null,
                })
              },
            },
          )
        : null,
    })
    if (userDecorateWorker) {
      await userDecorateWorker(agentCtx, info)
    }
  }

  const userDecorateSubagent = options.decorateSubagent ?? null
  const composedDecorateSubagent = async (subAgentCtx, info) => {
    const subAgentId = String(info.subagentSessionId ?? '')
    if (subAgentId && connectorsRef.mcpRuntime) {
      connectorsRef.mcpRuntime.attachAgentScopeGuard(subAgentCtx, subAgentId)
    }
    const workspaceKey = info.workspaceKey ?? info.task?.id ?? 'default'
    if (options.enableWorkerSandbox !== false && sandboxProvider) {
      registerWorkerSandboxTools(subAgentCtx, {
        task: info.task,
        workspaceKey,
        provider: sandboxProvider,
        traceRecorder,
        onExportFile: (exported) => info.manager?.registerExportedArtifact?.(info.task?.id, exported),
      })
    }
    if (options.enableSubagentPhoneTools) {
      registerWorkerPhoneTools(subAgentCtx, {
        task: info.task,
        bridge: phoneBridge,
        liveHub: phoneLiveHub,
        store,
        traceRecorder,
        includePhoneTask: false,
        runPhoneSubagent: null,
      })
    }
    if (userDecorateSubagent) {
      await userDecorateSubagent(subAgentCtx, info)
    }
  }

  const workers = new WalnutWorkerManager(ctx, store, {
    maxConcurrent: options.maxConcurrentWorkers ?? 20,
    maxConcurrentSubagentsPerTask: options.maxConcurrentSubagentsPerTask,
    maxConcurrentSubagentsGlobal: options.maxConcurrentSubagentsGlobal,
    agentOptions: options.agentOptions ?? {},
    workerAgentOptions: options.workerAgentOptions,
    subagentAgentOptions: options.subagentAgentOptions,
    subagentTimeoutMs: options.subagentTimeoutMs,
    enableCodeMode: options.enableCodeMode !== false,
    onChatDelivery: options.onChatDelivery,
    decorateWorker: composedDecorateWorker,
    decorateSubagent: composedDecorateSubagent,
    traceRecorder,
  })

  const summaries = new WalnutSummaryOrganizer(ctx, store, {
    minNewMessages: options.summaryMinNewMessages ?? 4,
    maxCatalogTitles: options.summaryMaxCatalogTitles,
    route: options.summaryRoute ?? options.agentOptions ?? null,
  })

  // RSI（静默自进化）：复盘只写草稿，做梦才写正式库；两者默认跟随主路由，可用 options.rsi.route 单独指定
  const rsiRoute = rsiOptions.route ?? options.agentOptions ?? null
  const rsiSkillsRoot = rsiOptions.skillsRoot ?? skillDirs[0] ?? resolve(dataDir, 'skills')
  const reviewWorker = new WalnutReviewWorker(ctx, store, {
    route: rsiRoute,
    enabled: rsiEnabled,
    ...(rsiOptions.review ?? {}),
  })
  const dreamWorker = new WalnutDreamWorker(ctx, store, {
    route: rsiRoute,
    skillsRoot: rsiSkillsRoot,
    dryRun: rsiOptions.dryRun === true,
    reviewWorker,
    ...(rsiOptions.dream ?? {}),
  })
  const rollbackMonitor = new WalnutRollbackMonitor(ctx, store, {
    skillsRoot: rsiSkillsRoot,
    ...(rsiOptions.rollback ?? {}),
  })
  const dreamScheduler = new WalnutDreamScheduler(ctx, store, {
    enabled: rsiEnabled,
    dreamWorker,
    rollbackMonitor,
    route: rsiRoute,
    deviceStateProvider: async () => {
      const state = await phoneBridge.getDeviceState()
      return state ?? null
    },
    ...(rsiOptions.schedule ?? {}),
    ...(rsiOptions.window ? { window: rsiOptions.window } : {}),
  })

  // Stage 4: 工具服务 / PTC 运行时 / 压缩与裁剪 / 重试 / Subagent / Goal / Schedule / Time / Repeat Guard
  const stage4 = [
    ctx.plugin(ToolsService),
    ctx.plugin(NodePtcRuntime, {
      executionMode: options.ptcExecutionMode ?? 'per-call',
      ...(options.ptc ?? {}),
    }),
    ctx.plugin(ToolResultPruner, options.toolResultPruner ?? {}),
    ctx.plugin(WalnutCompactionEngine, options.compaction ?? {}),
    ctx.plugin(llmRetry),
    ctx.plugin(SubagentRuntime, {
      maxDepth: options.subagentMaxDepth ?? 1,
      maxActiveSubagents: options.maxActiveSubagents ?? 8,
    }),
    ctx.plugin(GoalService, options.goal ?? {}),
    ctx.plugin(ScheduleService, options.schedule ?? {}),
    ctx.plugin(timeContext, {
      refreshIntervalMs: options.timeContextRefreshIntervalMs ?? 600_000,
      ...(options.timeZone ? { timeZone: options.timeZone } : {}),
    }),
    ctx.plugin(repeatToolReminder, options.repeatToolReminder ?? {}),
  ]
  await Promise.all(stage4.map((f) => f.await()))

  // Frontdesk 纯净：只剥离 time-context（每 10 分钟跳变一次，会反复追加消息）。
  // skill-catalog / skill-invocation 已对前台开放：目录经受众过滤后只包含 frontdesk-* 技能，摘要稳定，
  // 只在技能真的变化时以尾部消息追加一次，不动前缀 SystemPrompt，前台 KV Cache 保持稳定。
  const FRONTDESK_STRIPPED_SOURCE_KINDS = new Set([
    'time-context',
  ])
  ctx.on('agent/pre-step', async (payload, next) => {
    const decision = await next()
    if (decision.kind !== 'enter') return decision
    const sessionId = String(payload.agent?.id ?? '')
    const isWorkerOrSubagent =
      sessionId.startsWith('walnut-task-')
      || sessionId.startsWith('walnut-sub-')
      || payload.agent?.session?.header?.origin === 'subagent'
    if (isWorkerOrSubagent) {
      return decision
    }
    let messages = decision.messages
    if (messages.some((m) => FRONTDESK_STRIPPED_SOURCE_KINDS.has(m?.source?.kind))) {
      messages = messages.filter((m) => !FRONTDESK_STRIPPED_SOURCE_KINDS.has(m?.source?.kind))
    }
    // 前台技能目录（只含 frontdesk-*）挪到本批用户原话之前：用户这句话始终是最后一条，
    // 目录作为背景只在首次/技能变化时落一次历史，之后每轮都不再追加
    if (messages.some((m) => m?.source?.kind === 'skill-catalog')) {
      const catalogs = messages.filter((m) => m?.source?.kind === 'skill-catalog')
      const rest = messages.filter((m) => m?.source?.kind !== 'skill-catalog')
      messages = [...catalogs, ...rest]
    }
    if (messages === decision.messages) return decision
    return { ...decision, messages }
  }, { prepend: true })

  // Stage 5: Native 工具根注册表 / 循环引擎 / Guard / Spill / Worker 专属官方工具 / 核桃 Agent自有插件
  const stage5 = [
    ctx.plugin(toolRegistryNative),
    ctx.plugin(sessionCheckpointPolicy),
    ctx.plugin(AgentLoop, {
      maxParallelToolCalls: options.maxParallelToolCalls ?? 1_000_000,
    }),
    ctx.plugin(goalRoundDriver),
    ctx.plugin(PlanModeController, {
      section:
        'Plan mode is active. Explore, verify constraints, and produce a concise, concrete execution plan before making external side effects. Call `exit_plan_mode` when the plan is ready.',
      ...(options.planMode ?? {}),
    }),
    ctx.plugin(timeoutPolicy),
    ctx.plugin(spillPolicy, options.spillPolicy ?? {}),
    ctx.plugin(McpResourceRuntime),
    ctx.plugin(mcpClient.McpClientHost),
    ctx.plugin(toolSkill),
    ctx.plugin(toolGoal, options.toolGoal ?? {}),
    ctx.plugin(toolTodo, {
      allowParallelInProgress: true,
      ...(options.toolTodo ?? {}),
    }),
    ctx.plugin(toolSchedule),
    ctx.plugin(toolWeb, options.toolWeb ?? {}),
    ctx.plugin(subagentSpawnInProcess),
    ctx.plugin(subagentForkInProcess),
    ctx.plugin(walnutChannelContext, {
      store,
      snapshots: windowSnapshots,
      maxActiveSummaryTitles,
    }),
    ctx.plugin(walnutRecallTools, { store }),
    ctx.plugin(walnutTaskTools, { store, workers }),
    ctx.plugin(walnutSummaryTools, { store }),
    ctx.plugin(walnutPhoneTools, {
      bridge: phoneBridge,
      traceRecorder,
      frontdeskTimeoutMs: options.frontdeskPhoneTimeoutMs,
    }),
    ctx.plugin(walnutEventHub, { hub: eventHub }),
    ctx.plugin(walnutApprovalBridge, { hub: approvalHub }),
  ]
  await Promise.all(stage5.map((f) => f.await()))

  // Stage 6: 官方 DSH Subagent 委派与控制工具 + 核桃 Agent应用联动插件 + 已配置的 MCP 客户端实例
  const stage6 = [
    ctx.plugin(walnutConnectors, {
      store,
      phoneBridge,
      dataDir: connectorsMemoryOnly ? null : dataDir,
      ...(connectorsOpts.catalog !== undefined ? { catalog: connectorsOpts.catalog } : {}),
      ...(connectorsOpts.connectTimeoutMs !== undefined ? { connectTimeoutMs: connectorsOpts.connectTimeoutMs } : {}),
      ...(connectorsOpts.maxConsecutiveFailures !== undefined ? { maxConsecutiveFailures: connectorsOpts.maxConsecutiveFailures } : {}),
      ...(connectorsOpts.userActionTimeoutMs !== undefined ? { userActionTimeoutMs: connectorsOpts.userActionTimeoutMs } : {}),
      ...(connectorsOpts.connectWaitMs !== undefined ? { connectWaitMs: connectorsOpts.connectWaitMs } : {}),
      ...(connectorsOpts.allowLoopbackAuthForTests !== undefined ? { allowLoopbackAuthForTests: connectorsOpts.allowLoopbackAuthForTests } : {}),
      onReady: (handles) => {
        connectorsRef.catalog = handles.catalog
        connectorsRef.authHub = handles.authHub
        connectorsRef.mcpRuntime = handles.mcpRuntime
        connectorsRef.actionGuard = handles.actionGuard
      },
    }),
    ctx.plugin(toolSubagent, {
      provider: 'spawn',
      toolName: 'subagent',
    }),
    ctx.plugin(toolSubagent, {
      provider: 'fork',
      toolName: 'subagent_fork',
    }),
    ctx.plugin(toolSubagentControl, {
      interrupt: true,
    }),
  ]

  const mcpEntries = []
  const mcpReadyPromises = []
  for (const serverCfg of mcpConfig.servers) {
    const validated = ctx.mcpClientHost.validate(serverCfg, ['mcpServers', serverCfg.serverName])
    const instance = ctx.mcpClientHost.mount(validated)
    const entry = {
      serverName: serverCfg.serverName,
      transport: serverCfg.transport,
      instance,
      statusHandle: null,
    }
    mcpEntries.push(entry)
    mcpReadyPromises.push(
      instance.ready.then((handle) => {
        entry.statusHandle = handle
      }),
    )
  }
  await Promise.all([...stage6.map((f) => f.await()), ...mcpReadyPromises])

  if (options.autoOrganizeSummaries !== false) {
    summaries.attachAutoListeners()
  }

  if (rsiEnabled) {
    reviewWorker.attach()
    dreamScheduler.start()
    // 做梦 / 回滚改了技能文件后立刻刷新技能目录缓存（不依赖文件 watcher 的时序）
    const refreshSkills = () => {
      try { ctx.skills.invalidateCache?.() } catch {}
    }
    ctx.on('walnut/rsi-dream-finished', refreshSkills)
    ctx.on('walnut/rsi-rollback', refreshSkills)
  }

  const conversationCoach = new WalnutConversationCoach(ctx, store, {
    reviewWorker,
    enabled: rsiEnabled,
    ...(rsiOptions.coach ?? {}),
  })
  if (rsiEnabled) conversationCoach.attach()

  const channels = new WalnutChannelManager(ctx, store, {
    agentOptions: options.agentOptions ?? {},
    snapshots: windowSnapshots,
    workers,
    timeZone: options.timeZone ?? null,
    frontdeskToolBudgetMs: options.frontdeskToolBudgetMs,
    frontdeskMaxToolSteps: options.frontdeskMaxToolSteps,
    lowWatermarkTokens: options.lowWatermarkTokens ?? windowOpts.lowWatermarkTokens,
    highWatermarkTokens: options.highWatermarkTokens ?? windowOpts.highWatermarkTokens,
    idleCutMs: options.idleCutMs !== undefined ? options.idleCutMs : windowOpts.idleCutMs,
    topicGapMs: options.topicGapMs ?? windowOpts.topicGapMs,
    maxActiveSummaryTitles,
    onAssistantPersisted: options.autoOrganizeSummaries === false
      ? null
      : (channelId) => {
          void summaries.maybeOrganizeChannel(channelId).catch(() => {})
        },
    onWindowOutgoing: options.autoOrganizeSummaries === false
      ? null
      : (channelId) => {
          void summaries.maybeOrganizeChannel(channelId, { force: true }).catch(() => {})
        },
  })

  if (!options.onChatDelivery) {
    workers.setChatDeliveryHandler((task, payload) => {
      channels.deliverTaskMessage(task.channelId, payload.text, {
        replyToMessageId: task.originMessageId ?? null,
        fromTaskId: task.id,
        taskTitle: task.title,
        delivery: 'chat',
        taskState: payload.state ?? null,
        actionHint: payload.actionHint ?? null,
        artifacts: payload.artifacts ?? [],
      })
    })
  }

  const eventConsumer = new WalnutEventConsumer(ctx, {
    store,
    channels,
    summaryOrganizer: options.autoOrganizeSummaries === false ? null : summaries,
    eventHub,
    lifeObserver: rsiEnabled ? conversationCoach : null,
    ...(options.ambient ?? {}),
  })
  if (options.ambient?.restoreOnStartup !== false) {
    eventConsumer.restorePendingFromStore()
  }
  channels.setEventConsumer(eventConsumer)
  const social = new WalnutSocialAgent(ctx, {
    store,
    channels,
    workers,
    eventHub,
    eventConsumer,
    channelId: options.social?.channelId ?? EVERYTHING_CHANNEL_ID,
    mode: options.social?.mode ?? null,
    qwen: options.social?.qwen,
    doubao: options.social?.doubao,
    provider: options.social?.provider,
    config: options.social?.config,
    env: options.social?.env ?? process.env,
    fetchImpl: options.social?.fetchImpl,
    qwenClientFactory: options.social?.qwenClientFactory,
    doubaoClientFactory: options.social?.doubaoClientFactory,
    traceRecorder,
    autoRestore: options.social?.restoreOnStartup !== false,
  })
  if (rsiEnabled) channels.setConversationCoach(conversationCoach)

  // Schedule 唤醒与管理桥接：
  // 1) 将 schedule 目标 sessionId 映射到对应的 Walnut 频道（支持切窗后的历史 sessionId、Worker 任务 sessionId 及新建目标兜底）
  // 2) 通过 channels.ensureAgent 唤醒频道 Agent，复用其 session/event 监听器，使到点回复自动落库并推 SSE 到手机
  const resolveChannelIdForScheduleSession = (sessionId) => {
    const raw = String(sessionId ?? '').trim()
    if (!raw) return EVERYTHING_CHANNEL_ID
    const allChannels = store.listChannels()
    const exactChannel = allChannels.find((ch) => ch.dshSessionId === raw)
    if (exactChannel) return exactChannel.id
    if (raw.startsWith('walnut-ch-')) {
      const rest = raw.slice('walnut-ch-'.length)
      const byPrefix = allChannels.find((ch) =>
        ch.id === rest || rest.startsWith(`${ch.id}-w`) || ch.dshSessionId.startsWith(`walnut-ch-${ch.id}`),
      )
      if (byPrefix) return byPrefix.id
    }
    if (raw.startsWith('walnut-task-')) {
      const taskId = raw.slice('walnut-task-'.length)
      const task = store.getTask(taskId)
      if (task?.channelId && store.getChannel(task.channelId)) {
        return task.channelId
      }
    }
    return EVERYTHING_CHANNEL_ID
  }

  const resolveScheduleAgent = async (sessionId) => {
    const channelId = resolveChannelIdForScheduleSession(sessionId)
    return channels.ensureAgent(channelId)
  }

  const enrichScheduleEntry = (entry) => {
    if (!entry || typeof entry !== 'object') return entry
    const targetSessionId =
      entry.target?.kind === 'session' || entry.target?.kind === 'new_once'
        ? entry.target.sessionId
        : (entry.lastDelivery?.targetSessionId ?? entry.involvedSessionIds?.[0] ?? null)
    const channelId = resolveChannelIdForScheduleSession(targetSessionId)
    const channel = store.getChannel(channelId)
    return {
      ...entry,
      channelId,
      channelName: channel?.name ?? '',
    }
  }

  const disposeScheduleResolver = ctx.on('schedule/resolve-agent', async (sessionId) => {
    return await resolveScheduleAgent(sessionId)
  })
  if (typeof ctx.provide === 'function') {
    ctx.provide('sessionController', {
      async create(spec = {}) {
        const channelId = resolveChannelIdForScheduleSession(spec.sessionId)
        await channels.ensureAgent(channelId)
        return { sessionId: spec.sessionId }
      },
      async resolveAgent(sessionId) {
        try {
          const agent = await resolveScheduleAgent(sessionId)
          return { agent }
        } catch (error) {
          return { error }
        }
      },
    })
  }

  const schedules = {
    async catalog({ channelId = null } = {}) {
      const entries = (await ctx.schedule.catalog()).map(enrichScheduleEntry)
      if (!channelId || channelId === EVERYTHING_CHANNEL_ID) return entries
      return entries.filter((item) => item.channelId === channelId)
    },
    async list(request = {}) {
      const res = await ctx.schedule.list(request)
      return { ...res, items: (res.items ?? []).map(enrichScheduleEntry) }
    },
    async view(id) {
      const res = await ctx.schedule.view({ id })
      if (res && 'code' in res) return res
      return enrichScheduleEntry(res)
    },
    async create(request) {
      const res = await ctx.schedule.create(request)
      return enrichScheduleEntry(res)
    },
    async pause(id) {
      const res = await ctx.schedule.edit({ id, action: 'update', patch: { active: false } })
      if (res && 'code' in res) return res
      return enrichScheduleEntry(res)
    },
    async resume(id) {
      const res = await ctx.schedule.edit({ id, action: 'update', patch: { active: true } })
      if (res && 'code' in res) return res
      return enrichScheduleEntry(res)
    },
    async update(id, patch, expectedUpdatedAt) {
      const res = await ctx.schedule.edit({
        id,
        action: 'update',
        patch,
        ...(expectedUpdatedAt !== undefined ? { expectedUpdatedAt } : {}),
      })
      if (res && 'code' in res) return res
      return enrichScheduleEntry(res)
    },
    async delete(id, expectedUpdatedAt) {
      return ctx.schedule.edit({
        id,
        action: 'delete',
        ...(expectedUpdatedAt !== undefined ? { expectedUpdatedAt } : {}),
      })
    },
    async run(id) {
      const res = await ctx.schedule.run({ id })
      if (res && 'code' in res) return res
      return enrichScheduleEntry(res)
    },
    async history(id, { limit = 20, cursor } = {}) {
      return ctx.schedule.history({
        id,
        limit,
        ...(cursor !== undefined ? { cursor } : {}),
      })
    },
    async deleteInactive() {
      return ctx.schedule.deleteInactive()
    },
  }

  ctx.walnut = {
    store,
    channels,
    workers,
    summaries,
    schedules,
    approvals: approvalHub,
    connectors: connectorsRef,
    webServer: ctx.get('webServer'),
    events: eventHub,
    ambient: eventConsumer,
    social,
    usage: usageTracker,
    traces: traceRecorder,
    skills: {
      dirs: skillDirs,
      bundledDir: bundledSkillDir ?? null,
      list: (opts) => ctx.skills.list(opts),
      get: (name, opts) => ctx.skills.get(name, opts),
      count: async () => (await ctx.skills.list()).length,
      /** 按受众查看：'frontdesk' | 'worker'（排障 / UI 用）。 */
      listFor: async (audience) => {
        const fake = audience === 'worker' ? { id: 'walnut-task-inspect' } : { id: 'walnut-ch-inspect' }
        return ctx.skills.list({ scope: fake })
      },
      audienceOf: resolveAgentAudience,
    },
    mcp: {
      configPath: mcpConfig.configPath,
      servers: () => mcpEntries.map((entry) => {
        const current = entry.statusHandle?.current()
        return {
          name: entry.serverName,
          transport: entry.transport,
          state: current?.state ?? 'unknown',
          connected: current?.state === 'connected',
          toolCount: current?.state === 'connected' ? current.toolCount : 0,
        }
      }),
    },
    phone: {
      bridge: phoneBridge,
      liveHub: phoneLiveHub,
    },
    rsi: {
      enabled: rsiEnabled,
      reviewWorker,
      dreamWorker,
      scheduler: dreamScheduler,
      monitor: rollbackMonitor,
      coach: conversationCoach,
      skillsRoot: rsiSkillsRoot,
      /** 立即做一次梦（排障/手动触发用），不受窗口限制。 */
      dreamNow: (opts = {}) => dreamScheduler.tick({ force: true, ...opts }),
      /** 主动提醒反馈（通知按钮 / 划掉 / API）。outcome: adopted | ignored | annoyed */
      proactiveFeedback: (cueId, outcome) => conversationCoach.recordProactiveFeedback(cueId, outcome),
      status: () => ({
        lastDecision: dreamScheduler.lastDecision,
        runs: store.listRsiRuns({ limit: 5 }),
        memories: store.formatCoreMemory(),
        appNotes: store.formatAppNotes(1500),
        skills: store.listSkillRecords(),
        pendingDrafts: store.listRsiDrafts({ status: 'pending', limit: 50 }).length,
        lifeThreads: store.listActiveLifeThreads(),
        rapport: store.formatRapportNote(),
        dispatchPlaybook: store.formatRsiNote('dispatch'),
        proactivePolicy: conversationCoach.getProactivePolicy(),
      }),
    },
    sandbox: {
      provider: sandboxProvider,
    },
    EVERYTHING_CHANNEL_ID,
    async dispose() {
      try { disposeUsageGuard() } catch {}
      try { disposeScheduleResolver() } catch {}
      try { await social.dispose() } catch {}
      eventConsumer.dispose()
      eventHub.dispose()
      approvalHub.dispose()
      phoneLiveHub.dispose()
      summaries.dispose()
      reviewWorker.dispose()
      conversationCoach.dispose()
      dreamScheduler.dispose()
      await workers.disposeAll()
      traceRecorder.dispose()
      await channels.disposeAll()
      await ctx.fiber.dispose()
      if (ownsStore) store.close()
    },
  }

  return ctx
}
