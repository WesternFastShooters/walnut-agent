import { createUserMessage } from '@deepseek-ai/dsh-llm'
import { defineTool, projectToolSchema } from '@deepseek-ai/dsh-tools'
import { PtcToolRegistry, renderToolsSdk } from '@deepseek-ai/dsh-tool-registry-ptc'
import { EVERYTHING_CHANNEL_ID } from './store/walnut-store.mjs'
import { formatPersonalConditions, selectRelevantPersonalConditions } from './rsi/rules.mjs'
import { formatUserFacingLlmError } from './error-messages.mjs'

export const DEFAULT_SUBAGENT_TIMEOUT_MS = 5 * 60 * 1000
export const DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK = 4
export const DEFAULT_MAX_CONCURRENT_SUBAGENTS_GLOBAL = 8

function normalizePositiveLimit(value, fallback) {
  if (value === undefined || value === null) return fallback
  const num = Math.trunc(Number(value))
  if (!Number.isFinite(num)) return fallback
  return Math.max(1, num)
}

export const FRONTDESK_ONLY_TOOLS = [
  'task_dispatch',
  'task_message',
  'task_stop',
  'upsert_summary',
]

export const DSH_SUBAGENT_TOOLS = [
  'subagent',
  'subagent_fork',
  'list_agents',
  'wait_agent',
  'send_message',
  'interrupt_agent',
]

export const WORKER_DENIED_TOOLS = [
  ...FRONTDESK_ONLY_TOOLS,
  ...DSH_SUBAGENT_TOOLS,
]

export const WORKER_COORDINATION_TOOLS = [
  'todo_write',
  'create_goal',
  'edit_goal',
  'get_goal',
  'pause_goal',
  'resume_goal',
  'complete_goal',
  'clear_goal',
  'exit_plan_mode',
  'schedule_create',
  'schedule_list',
  'schedule_view',
  'schedule_edit',
]

export const SUBAGENT_DENIED_TOOLS = [
  ...FRONTDESK_ONLY_TOOLS,
  ...DSH_SUBAGENT_TOOLS,
  ...WORKER_COORDINATION_TOOLS,
  'remember_fact',
  'forget_fact',
]

export const WORKER_RULES_PROMPT = [
  '## 后台项目经理型 Worker 执行规矩',
  '- 你是个人生活助手的后台项目经理（Project-Manager Worker），正在独立会话中全权负责完成一项用户交办的任务。',
  '- 你自主决定实现方案与执行路径，无需向前台或用户请示常规细节（结构、措辞、拆分方式、检索策略等），并在最终交付里简明交代关键取舍。',
  '- 遇到需要多路并发探索、对照调研、反方审查或可能产生大量中间噪声的工作，主动调用 `spawn_subagent` 派给一次性临时子 Agent 并行完成（受并发上限自动排队调度，用完即毁），保持你自己主上下文干净聚焦。',
  '- 涉及任何手机应用读取、查询或跨应用操作时，先通过 `skill` 工具加载并严格遵循 `phone-app-routing` skill（原生应用优先走原生工具；外部应用或云端服务先看可用通道：配好的 MCP 连接器用 `app_prepare`，沙箱里装好的命令行工具如 lark-cli、gh 用 `sandbox_exec` 运行并在需要联网时开 `allow_network: true`；两者都没有或都用不了才回落 Phone Use 控手机；严守只读与金融禁区红线）。',
  '- **网页信息检索路由（按优先级，不要跳级）**：① 先调用 `web_search`——系统会自动检查当前模型有没有原生搜索能力（例如 DeepSeek 官方 API 原生搜索；以后接入其他模型也按该模型自己的搜索能力判断），有就用模型原生搜索；② 当前模型没有原生搜索能力时，系统自动改用免费网页搜索；③ 只有前两步都不可用或报错，或页面必须登录、点击、验证码才能看到内容时，才用 Phone Use 打开手机浏览器（Chrome 或系统浏览器）。需要看网页正文时调用 `web_fetch`（免费 HTTP 抓取），不要用 `sandbox_exec` 的 curl/wget 去抓公开网页；某一步报错就立即换下一级，不要反复重试同一条路。',
  '- **检索效率**：常见事实查询通常 1~3 次 `web_search` 加最多 2~3 次 `web_fetch` 就足够；不要换着说法重复搜同一件事，也不要为了抄全原文反复抓很多页面。拿到足以回答问题的权威来源后立刻 `task_report(state="ready")` 给出结论和来源链接，尽量在 30~60 秒内完成；确实需要更多来源时再少量补充。',
  '- 只有在缺少只有用户才掌握的关键信息（账号/隐私偏好/不可替代的拍板）、或将执行不可撤回的高风险外部动作时，才通过 `task_report(state="needs_input")` 提 1 个具体问题；若有稳妥默认方案，填上 `default_option` 并继续推进剩余工作。',
  '- 如果用户在后续补充里发的其实是一个与当前任务无关的新诉求，调用 `hand_back` 将原话退回前台受理 Agent 处理，避免污染当前任务。',
  '- 每次结束一轮工作前，必须调用 `task_report` 汇报明确状态（`ready` / `needs_input` / `failed` / `progress`）。只输出普通文本不调 `task_report` 不会通知到用户。',
  '- **原生闹钟/倒计时铁律**：设闹钟或倒计时一律直接调用 `phone_intent(kind="alarm" / "timer")` 1 秒静默完成，**严禁打开时钟 App 点屏或划时间滚轮**；只要回执提示已静默保存/已核验生效，直接调用 `task_report(state="ready")` 用一句大白话结束任务，不要再去打开时钟核对。',
  '- **面向用户的表达铁律**：`message` 直接发到用户主聊天流，必须用 1~2 句普通人一眼看懂的大白话说清结果（例如“今晚 22:00 的闹钟设好了。”），**严禁出现任何工具名（如 `phone_intent`）、代码参数、虚拟屏/Shell、或内部排障过程**；完整记录仅放 `summary` 留档。',
  '- **完成判据铁律**：只有明确看到目标状态、或工具回执明确说明“已核验生效”才算完成（`ready`）。仅发出指令但未能核验生效时，严禁报 `ready` 假装已完成，必须改报 `needs_input` 并用一句大白话告诉用户怎么点一下确认。',
].join('\n')

export const SUBAGENT_RULES_PROMPT = [
  '## 一次性临时子 Agent 执行规矩',
  '- 你是被后台 Worker 临时拉起的专项子 Agent，只负责高质量完成本次分配给你的单一子目标。',
  '- 你处于三层架构的最底层：不能再派生子 Agent，不能派发任务，也不能直接联系用户或操作 Todo。',
  '- 直接面向父级 Worker 输出精炼、结构化、带关键依据的最终结论，不要寒暄废话。',
].join('\n')

export const PHONE_OPERATOR_SUBAGENT_PROMPT = [
  '## 手机操作专项子 Agent 执行规矩',
  '- 你是被父级 Worker 委派的专职手机操作员，负责在 Android 设备上通过 `phone_*` 工具连续完成一个明确的多界面目标。',
  '- 涉及手机应用控制时，先通过 `skill` 工具加载并严格遵循 `phone-app-routing` skill（原生优先走原生工具、严守只读与金融禁区红线）。',
  '- 操作前先观察当前屏幕（`phone_screen`）或直接打开目标应用（`phone_open`）；遇到连续可预见的点击/输入/等待流程，优先打包成 `phone_run` 多步计划以减少往返。',
  '- 严禁盲目重复结果不明的操作；遇到密码、验证码、支付授权或无法确认的敏感步骤时，立即调用 `phone_handoff` 交给用户，或如实停下回报。',
  '- 你处于三层最底层：不能再派生子 Agent（没有 `phone_task` 或 `spawn_subagent`），不能派发任务，也不能操作 Todo。',
  '- 完成后直接向父级 Worker 输出精炼、基于屏幕事实的最终报告（做了什么、当前停在哪个页面、关键结果或阻塞原因）。',
].join('\n')

const MISSING_REPORT_NUDGE =
  '你刚结束本轮思考，但没有调用 task_report 汇报状态。请立刻调用 task_report（state 为 ready / needs_input / failed 之一）给出明确结果。'

const RESTART_RECOVERY_NOTE =
  '应用在你执行此任务中途重启了。在重复任何外部动作（发消息、修改数据、调用外部接口等）之前，先核对之前已做的进展与当前状态，然后继续完成任务并用 task_report 汇报。'

const USER_RESUME_NOTE =
  '[用户恢复任务]\n用户之前手动停止了此任务，现在要求继续完成。在重复任何外部动作（发消息、修改数据、调用外部接口等）之前，先核对之前已做的进展与当前状态，然后从中断处继续完成任务并用 task_report 汇报。'

function textResult(text) {
  return [{ type: 'text', text }]
}

function extractTextFromBlocks(blocks) {
  if (!Array.isArray(blocks)) return ''
  return blocks
    .filter((b) => b && b.type === 'text' && typeof b.text === 'string')
    .map((b) => b.text)
    .join('')
    .trim()
}

const CHAT_DELIVERY_STATES = new Set(['ready', 'needs_input', 'failed'])

const INTERNAL_TRACE_LEAK_RE = /(phone_(?:intent|screen|open|tap|type|scroll|run|collect|handoff|android_shell|apps|notify|clipboard|calendar_list|photos_recent|photo_view|sms_list|contacts_search|location|system_state)|sandbox_(?:exec|read_file|write_file|list_files|export_file|status)|虚拟屏助手|Shell\s*未启动|返回提示["“]|调用\s*phone_|调用\s*sandbox_)/i

function formatChatDeliveryText(message, summary) {
  const m = String(message ?? '').trim()
  const s = String(summary ?? '').trim()
  if (!s) return m
  if (!m) return s
  // 严禁把包含内部工具名/参数/排障过程的工程日志拼进主聊天流
  if (INTERNAL_TRACE_LEAK_RE.test(s)) return m
  if (s.includes(m)) return s
  if (m.includes(s)) return m
  return `${m}\n\n${s}`
}

function formatNeedsInputDeliveryText(message, question) {
  const m = String(message ?? '').trim()
  const q = String(question?.text ?? '').trim()
  const options = Array.isArray(question?.options)
    ? question.options.map((o) => String(o ?? '').trim()).filter(Boolean)
    : []
  const defaultOpt = String(question?.defaultOption ?? '').trim()

  let lead = ''
  if (m && q) {
    if (q.includes(m)) lead = q
    else if (m.includes(q)) lead = m
    else lead = `${m}\n\n${q}`
  } else {
    lead = q || m
  }

  const parts = []
  if (lead) parts.push(lead)
  if (options.length > 0) {
    parts.push(`可选方案：\n${options.map((opt, idx) => `${idx + 1}. ${opt}`).join('\n')}`)
  }
  if (defaultOpt && !lead.includes(defaultOpt)) {
    parts.push(`（若暂不方便回复，默认按「${defaultOpt}」继续）`)
  }
  return parts.join('\n\n')
}

const PHONE_CONTROL_SETUP_RE = /(跨应用操作|手机操控|虚拟屏|Shizuku|无障碍服务|屏幕助手)/i

function inferTaskActionHint(state, text, summary = '') {
  if (state !== 'needs_input' && state !== 'failed') return null
  const combined = `${text ?? ''}\n${summary ?? ''}`
  if (PHONE_CONTROL_SETUP_RE.test(combined)) return 'open_phone_control'
  return null
}

function formatTaskDeliveryText(state, { message = '', summary = '', question = null } = {}) {
  if (state === 'needs_input') {
    return formatNeedsInputDeliveryText(message, question)
  }
  return formatChatDeliveryText(message, summary)
}

/**
 * 核桃 Agent（Walnut Agent）后台 Worker 编排器（三层架构：Frontdesk → Project-Manager Worker → Ephemeral Subagent）：
 * - 每个任务独享一条 DSH 会话（walnut-task-<id>），彻底隔离前台上下文；
 * - 独立并发槽（默认 20 个常规后台槽 + 1 个用户人工唤醒专属槽），绝不阻塞聊天通道；
 * - Worker 通过专属 task_report 做结构化汇报：
 *   - progress（中间干活过程）：仅静默更新 Todo 台账，不打扰主聊天流；
 *   - needs_input / ready / failed（需要用户拍板、已完成、或失败）：无论 delivery 为 chat 还是 todo，均主动发回原频道聊天流（落盘 + SSE + 静默 inject），并同步在 Todo 留档；
 * - Worker 拥有受并发上限排队调度的 spawn_subagent（严格三层封顶、超时保护、父停级联取消、用完即毁）与 hand_back；
 * - 通过 decorateWorker / decorateSubagent 预留可插拔执行环境挂点（供未来本地/云端沙箱接入）。
 */
export class WalnutWorkerManager {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.maxConcurrent = Math.max(1, Number(options.maxConcurrent ?? 20))
    this.maxConcurrentSubagentsPerTask = normalizePositiveLimit(
      options.maxConcurrentSubagentsPerTask,
      DEFAULT_MAX_CONCURRENT_SUBAGENTS_PER_TASK,
    )
    this.maxConcurrentSubagentsGlobal = normalizePositiveLimit(
      options.maxConcurrentSubagentsGlobal,
      DEFAULT_MAX_CONCURRENT_SUBAGENTS_GLOBAL,
    )
    this.workerAgentOptions = options.workerAgentOptions ?? options.agentOptions ?? {}
    this.subagentAgentOptions = options.subagentAgentOptions ?? this.workerAgentOptions
    this.subagentTimeoutMs = Math.max(
      10,
      Math.trunc(Number(options.subagentTimeoutMs ?? DEFAULT_SUBAGENT_TIMEOUT_MS)),
    )
    this.onChatDelivery = options.onChatDelivery ?? null
    this.decorateWorker = options.decorateWorker ?? null
    this.decorateSubagent = options.decorateSubagent ?? null
    this.traceRecorder = options.traceRecorder ?? null
    this.enableCodeMode = options.enableCodeMode !== false

    /** @type {Map<string, import('@deepseek-ai/dsh-agent').AgentHandle>} */
    this.handles = new Map()
    /** @type {Map<string, Promise<void>>} */
    this.disposingHandles = new Map()
    /** @type {Map<string, Set<{ sessionId: string, cancel: (cause: any) => void }>>} */
    this.activeSubagents = new Map()
    this.activeSubagentGlobalCount = 0
    /** @type {Map<string, number>} */
    this.activeSubagentTaskCounts = new Map()
    /** @type {Array<{ taskId: string, isAborted: () => boolean, grant: () => boolean, cancel: () => void }>} */
    this.subagentWaitQueue = []
    /** @type {Set<string>} */
    this.stoppingTasks = new Set()
    /** @type {Set<string>} */
    this.activeRegular = new Set()
    /** @type {Set<string>} */
    this.activeHuman = new Set()
    /** @type {Array<{ taskId: string, text: string, priority: 'human' | 'launch' | 'recover', resolve: Function, reject: Function }>} */
    this.queue = []
    /** @type {Map<string, Promise<any>>} */
    this.runningPromises = new Map()
    /** @type {Map<string, boolean>} */
    this.reportedInRun = new Map()
    /** @type {Map<string, Map<string, string>>} */
    this.exportedArtifacts = new Map()
    this.subagentSeq = 0
    this.disposing = false

    // 对官方 DSH subagent/subagent_fork 派生出的子 Agent 同样强制执行严格三层封顶
    this.unsubAgentCreated = this.ctx.on('agent/created', ({ agent }) => {
      if (this.disposing) return
      const origin = agent?.session?.header?.origin
      if (origin !== 'subagent') return
      if (String(agent.id ?? '').startsWith('walnut-sub-')) return

      const denyList = SUBAGENT_DENIED_TOOLS.filter((name) => Boolean(this.ctx.tools.get(name)))
      if (denyList.length > 0) {
        agent.ctx.tools.restrict({ deny: denyList })
      }
      agent.ctx.systemPrompt.section({
        name: 'walnut:frontdesk-rules',
        order: 100,
        interpolate: false,
        text: SUBAGENT_RULES_PROMPT,
      })

      const parentSession = String(agent?.session?.header?.parentSession ?? '')
      if (parentSession.startsWith('walnut-task-') && this.decorateSubagent) {
        const parentTaskId = parentSession.slice('walnut-task-'.length)
        const parentTask = this.store.getTask(parentTaskId) ?? { id: parentTaskId, title: '' }
        void Promise.resolve(this.decorateSubagent(agent.ctx, {
          task: parentTask,
          workspaceKey: parentTaskId,
          role: '子助手',
          goal: '',
          subagentSessionId: String(agent.id ?? ''),
          manager: this,
        })).catch(() => {})
      }
    })

    // 将 Worker 会话内的 DSH todo/write 内部进度清单实时投影到 tasks.checklist 与 SSE task.updated
    this.unsubTodoEvents = this.ctx.on('session/event', (session, event) => {
      if (this.disposing) return
      if (event?.type !== 'todo/write') return
      const sessionId = String(session?.id ?? '')
      if (!sessionId.startsWith('walnut-task-')) return
      const taskId = sessionId.slice('walnut-task-'.length)
      const existing = this.store.getTask(taskId)
      if (!existing) return
      const rawTodos = Array.isArray(event.data?.todos) ? event.data.todos : []
      const checklist = rawTodos.map((item) => ({
        content: String(item?.content ?? ''),
        status: String(item?.status ?? 'pending'),
      }))
      const updated = this.store.updateTask(taskId, { checklist })
      this.#notifyTaskUpdated(updated)
    })
  }

  setChatDeliveryHandler(handler) {
    this.onChatDelivery = handler ?? null
  }

  #notifyTaskUpdated(task) {
    const attentionCount = this.store.getAttentionCount()
    this.ctx.emit('walnut/task-updated', { task, attentionCount })
    return { task, attentionCount }
  }

  registerExportedArtifact(taskId, { uri, savedAs = '', name = '', path = '' } = {}) {
    const cleanTaskId = String(taskId ?? '').trim()
    const cleanUri = String(uri ?? '').trim()
    if (!cleanTaskId || !cleanUri) return
    let map = this.exportedArtifacts.get(cleanTaskId)
    if (!map) {
      map = new Map()
      this.exportedArtifacts.set(cleanTaskId, map)
    }
    const aliases = [
      String(savedAs ?? '').trim(),
      String(name ?? '').trim(),
      String(path ?? '').trim(),
      path ? `/work/${String(path).replace(/^\/+/, '')}` : '',
    ].filter(Boolean)
    for (const alias of aliases) {
      map.set(alias, cleanUri)
    }
  }

  #resolveTaskArtifacts(taskId, artifacts) {
    if (!Array.isArray(artifacts) || artifacts.length === 0) return []
    const aliasMap = this.exportedArtifacts.get(String(taskId ?? '').trim())
    const resolved = []
    for (const raw of artifacts) {
      const item = String(raw ?? '').trim()
      if (!item) continue
      if (/^(content|file|https?):\/\//i.test(item)) {
        resolved.push(item)
        continue
      }
      const mapped = aliasMap?.get(item)
        ?? aliasMap?.get(item.replace(/^\/+/, ''))
        ?? aliasMap?.get(item.split('/').pop() || '')
      resolved.push(mapped || item)
    }
    return [...new Set(resolved)]
  }

  async #deliverTaskReportToChat(task, { state, message = '', summary = '', question = null, artifacts = [] }) {
    if (!CHAT_DELIVERY_STATES.has(state) || !this.onChatDelivery || this.disposing) {
      return false
    }
    const deliveryText = formatTaskDeliveryText(state, { message, summary, question })
    if (!deliveryText) return false
    const actionHint = inferTaskActionHint(state, deliveryText, summary)
    try {
      await this.onChatDelivery(task, {
        state,
        text: deliveryText,
        message: String(message ?? '').trim(),
        summary: String(summary ?? '').trim(),
        question: question ?? null,
        artifacts: Array.isArray(artifacts) ? artifacts.map(String) : [],
        ...(actionHint ? { actionHint } : {}),
      })
      return true
    } catch (err) {
      console.warn(`[walnut-worker:${task?.id ?? 'unknown'}] onChatDelivery failed:`, err?.message ?? err)
      return false
    }
  }

  #registerActiveSubagent(taskId, entry) {
    let set = this.activeSubagents.get(taskId)
    if (!set) {
      set = new Set()
      this.activeSubagents.set(taskId, set)
    }
    set.add(entry)
  }

  #unregisterActiveSubagent(taskId, entry) {
    const set = this.activeSubagents.get(taskId)
    if (!set) return
    set.delete(entry)
    if (set.size === 0) this.activeSubagents.delete(taskId)
  }

  #cancelSubagentsForTask(taskId, cause = { kind: 'parent' }) {
    for (const waiter of this.subagentWaitQueue.filter((w) => w.taskId === taskId)) {
      try {
        waiter.cancel()
      } catch {}
    }
    const set = this.activeSubagents.get(taskId)
    if (!set) return
    for (const entry of [...set]) {
      try {
        entry.cancel(cause)
      } catch {}
    }
  }

  #canStartSubagent(taskId) {
    if (this.disposing || this.stoppingTasks.has(taskId)) return false
    if (this.activeSubagentGlobalCount >= this.maxConcurrentSubagentsGlobal) return false
    const taskCount = this.activeSubagentTaskCounts.get(taskId) ?? 0
    if (taskCount >= this.maxConcurrentSubagentsPerTask) return false
    return true
  }

  #takeSubagentSlot(taskId) {
    this.activeSubagentGlobalCount += 1
    this.activeSubagentTaskCounts.set(taskId, (this.activeSubagentTaskCounts.get(taskId) ?? 0) + 1)
  }

  #releaseSubagentSlot(taskId) {
    this.activeSubagentGlobalCount = Math.max(0, this.activeSubagentGlobalCount - 1)
    const prev = this.activeSubagentTaskCounts.get(taskId) ?? 0
    if (prev <= 1) {
      this.activeSubagentTaskCounts.delete(taskId)
    } else {
      this.activeSubagentTaskCounts.set(taskId, prev - 1)
    }
    this.#drainSubagentQueue()
  }

  #drainSubagentQueue() {
    for (let i = 0; i < this.subagentWaitQueue.length; ) {
      const waiter = this.subagentWaitQueue[i]
      if (waiter.isAborted()) {
        waiter.cancel()
        continue
      }
      if (!this.#canStartSubagent(waiter.taskId)) {
        i++
        continue
      }
      waiter.grant()
    }
  }

  #isSubagentCanceled(taskId, parentSignal, taskSnapshot = null) {
    const latestTask = this.store.getTask(taskId) ?? taskSnapshot
    return (
      this.disposing
      || this.stoppingTasks.has(taskId)
      || Boolean(parentSignal?.aborted)
      || latestTask?.status === 'stopped'
    )
  }

  #acquireSubagentSlot(taskId, parentSignal, taskSnapshot = null) {
    if (this.#isSubagentCanceled(taskId, parentSignal, taskSnapshot)) {
      return Promise.resolve(false)
    }

    return new Promise((resolve) => {
      let settled = false
      const cleanup = () => {
        if (parentSignal) {
          try { parentSignal.removeEventListener('abort', onAbort) } catch {}
        }
      }
      const finish = (acquired) => {
        if (settled) return
        settled = true
        const idx = this.subagentWaitQueue.indexOf(waiter)
        if (idx !== -1) this.subagentWaitQueue.splice(idx, 1)
        cleanup()
        resolve(acquired)
      }
      const onAbort = () => finish(false)

      const waiter = {
        taskId,
        isAborted: () => this.#isSubagentCanceled(taskId, parentSignal, taskSnapshot),
        grant: () => {
          if (settled) return false
          this.#takeSubagentSlot(taskId)
          finish(true)
          return true
        },
        cancel: () => finish(false),
      }

      if (parentSignal) {
        parentSignal.addEventListener('abort', onAbort, { once: true })
      }
      this.subagentWaitQueue.push(waiter)
      this.#drainSubagentQueue()
    })
  }

  #suppressDshSubagentPrompt(agentCtx) {
    agentCtx.systemPrompt.context({
      name: 'subagent:identity',
      order: agentCtx.systemPrompt.getContextOrder('SUBAGENT_DELEGATION'),
      required: true,
      interpolate: false,
      text: '',
    })
    agentCtx.on('system-prompt/assemble', async (assembly, _context, next) => {
      const result = await next()
      return {
        ...result,
        sections: (result.sections ?? []).filter(
          (section) => !String(section?.name ?? '').startsWith('tool:subagent'),
        ),
        contexts: (result.contexts ?? []).filter((entry) => {
          const name = String(entry?.name ?? '')
          return name !== 'subagent:identity' && !name.startsWith('tool:subagent')
        }),
      }
    })
  }

  /**
   * 受理 Agent 派发新后台任务：
   * 立即落盘 SQLite（状态 queued）并异步排进 Worker 槽执行，受理 Agent 立刻返回给用户。
   */
  dispatchTask({
    id,
    channelId = EVERYTHING_CHANNEL_ID,
    title,
    brief = '',
    originMessage = '',
    originMessageId = null,
    delivery = 'todo',
    cardType = null,
    recentContext = [],
    personalConditions = null,
    handoffContext = '',
  }) {
    const task = this.store.createTask({
      id,
      channelId,
      title,
      brief,
      originMessage,
      originMessageId,
      delivery,
      cardType,
      status: 'queued',
    })
    this.traceRecorder?.bindTaskToTrace(task.id, '', { channelId, title })
    this.#notifyTaskUpdated(task)

    const conditions = Array.isArray(personalConditions)
      ? personalConditions.map(String).filter(Boolean)
      : this.#selectPersonalConditions(`${originMessage}\n${brief}\n${title}`)
    const initialPrompt = this.#buildInitialPrompt(task, recentContext, conditions, handoffContext)
    const runPromise = this.#enqueue(task.id, initialPrompt, 'launch')
    return { task, done: runPromise }
  }

  /** 从长期记忆里挑出跟这件事相关的个人条件（纯代码挑选，保证派活 / 手机技能执行时稳定带入）。 */
  #selectPersonalConditions(text) {
    try {
      return selectRelevantPersonalConditions(this.store.listActiveMemories(), text).map((m) => m.content)
    } catch {
      return []
    }
  }

  /**
   * 用户直接在 Todo 面板回答问题 / 追问返工，或受理 Agent 通过 task_message 转交补充指令：
   * 绕过受理 Agent，直达该任务自己的 Worker 会话！
   * - 如果 Worker 正在运行，直接 steer 注入下一步；
   * - 如果 Worker 已空闲/等待确认/已完成/失败，走人工专属插队槽重新唤醒。
   */
  replyToTask(taskId, text) {
    const cleanText = String(text ?? '').trim()
    if (!cleanText) throw new Error('Reply text cannot be empty')

    const task = this.store.getTask(taskId)
    if (!task) throw new Error(`Unknown task: ${taskId}`)
    if (task.status === 'stopped') {
      throw new Error(`Task ${taskId} is stopped and cannot be continued`)
    }

    const updated = this.store.updateTask(taskId, {
      status: 'working',
      question: null,
    })
    this.#notifyTaskUpdated(updated)

    // 如果该任务当前正占着槽在跑，直接 steer 进去，不等当前轮结束
    const liveHandle = this.handles.get(taskId)
    if (liveHandle && (this.activeRegular.has(taskId) || this.activeHuman.has(taskId))) {
      liveHandle.agent.steer(createUserMessage({
        content: [{ type: 'text', text: `[用户补充/回答]\n${cleanText}` }],
        source: { kind: 'user' },
      }))
      return {
        task: updated,
        steered: true,
        done: this.runningPromises.get(taskId) ?? Promise.resolve(updated),
      }
    }

    const done = this.#enqueue(taskId, `[用户补充/回答]\n${cleanText}`, 'human')
    return { task: updated, steered: false, done }
  }

  /**
   * 用户恢复已停止的任务：沿用原 Worker 会话从中断处继续执行。
   * 只有 stopped 状态可以恢复；其他状态请使用 replyToTask 补充指令。
   */
  resumeTask(taskId) {
    const task = this.store.getTask(taskId)
    if (!task) throw new Error(`Unknown task: ${taskId}`)
    if (task.status !== 'stopped') {
      throw new Error(`Task ${taskId} is not stopped and cannot be resumed`)
    }

    const updated = this.store.updateTask(taskId, {
      status: 'working',
      question: null,
    })
    this.#notifyTaskUpdated(updated)

    const done = this.#enqueue(taskId, USER_RESUME_NOTE, 'human')
    return { task: updated, done }
  }

  /**
   * 用户手动停止任务：清排队、级联取消其活跃子 Agent、取消正在跑的 DSH 会话并标为 stopped。
   */
  async stopTask(taskId) {
    const task = this.store.getTask(taskId)
    if (!task) throw new Error(`Unknown task: ${taskId}`)

    this.stoppingTasks.add(taskId)
    try {
      // 移除排队中的项
      for (let i = this.queue.length - 1; i >= 0; i--) {
        if (this.queue[i].taskId === taskId) {
          const [removed] = this.queue.splice(i, 1)
          removed.resolve(this.store.getTask(taskId))
        }
      }

      // 级联取消该 Worker 正在运行及排队中的所有临时子 Agent
      this.#cancelSubagentsForTask(taskId, { kind: 'parent' })

      const handle = this.handles.get(taskId)
      if (handle) {
        try {
          handle.agent.cancel({ kind: 'user' })
        } catch {}
      }

      const stopped = this.store.updateTask(taskId, {
        status: 'stopped',
        question: null,
      })
      try {
        // 隐式反馈：用户打断任务是后续回滚判断的依据之一
        this.store.addRsiSignal({
          kind: 'interrupt',
          taskId,
          channelId: task.channelId,
          detail: '用户手动停止任务',
        })
      } catch {}
      this.#notifyTaskUpdated(stopped)

      if (handle) {
        this.handles.delete(taskId)
        if (this.ctx.subagents) {
          try {
            await this.ctx.subagents.drainDescendants([handle.agent])
          } catch {}
        }
        try {
          await handle.dispose()
        } catch {}
      }
      this.activeRegular.delete(taskId)
      this.activeHuman.delete(taskId)
      this.#drainQueue()
      return stopped
    } finally {
      this.stoppingTasks.delete(taskId)
    }
  }

  /**
   * 应用重启后的中断恢复：
   * 找出上次进程退出前仍停在 working/queued 的任务，逐个排队续跑并注入恢复提示。
   */
  recoverInterruptedTasks({ maxAgeMs = 30 * 60 * 1000 } = {}) {
    const interrupted = this.store.listTasks({ statuses: ['working', 'queued'], limit: 50 })
    const now = Date.now()
    const jobs = []
    for (const task of interrupted.reverse()) {
      if (this.activeRegular.has(task.id) || this.activeHuman.has(task.id)) continue
      const updatedAt = Number(task.updatedAt ?? task.createdAt ?? 0)
      if (updatedAt > 0 && now - updatedAt > maxAgeMs) {
        const expired = this.store.recordTaskReport(task.id, {
          state: 'failed',
          message: '该任务因中断时间过长已自动结束，如需继续请重新告诉我。',
        })
        this.#notifyTaskUpdated(expired)
        continue
      }
      const done = this.#enqueue(task.id, RESTART_RECOVERY_NOTE, 'recover')
      jobs.push({ taskId: task.id, done })
    }
    return jobs
  }

  /** 等待当前指定任务执行完毕，方便测试与关闭前排空。 */
  async whenTaskSettled(taskId) {
    const pending = this.runningPromises.get(taskId)
    if (pending) await pending
    return this.store.getTask(taskId)
  }

  async disposeAll() {
    this.disposing = true
    if (this.unsubAgentCreated) {
      try { this.unsubAgentCreated() } catch {}
      this.unsubAgentCreated = null
    }
    if (this.unsubTodoEvents) {
      try { this.unsubTodoEvents() } catch {}
      this.unsubTodoEvents = null
    }
    for (const item of this.queue.splice(0)) {
      item.resolve(this.store.getTask(item.taskId))
    }
    for (const waiter of this.subagentWaitQueue.splice(0)) {
      try { waiter.cancel() } catch {}
    }
    for (const taskId of [...this.activeSubagents.keys()]) {
      this.#cancelSubagentsForTask(taskId, { kind: 'disposed' })
    }
    const handles = [...this.handles.values()]
    this.handles.clear()
    if (this.ctx.subagents && handles.length > 0) {
      try {
        await this.ctx.subagents.drainDescendants(handles.map((h) => h.agent))
      } catch {}
    }
    await Promise.all(handles.map(async (h) => {
      try { h.agent.cancel({ kind: 'disposed' }) } catch {}
      try { await h.dispose() } catch {}
    }))
    if (this.disposingHandles.size > 0) {
      await Promise.all([...this.disposingHandles.values()])
      this.disposingHandles.clear()
    }
    this.activeSubagents.clear()
    this.activeSubagentGlobalCount = 0
    this.activeSubagentTaskCounts.clear()
    this.stoppingTasks.clear()
    this.activeRegular.clear()
    this.activeHuman.clear()
    this.runningPromises.clear()
  }

  // ---------------------------------------------------------------------------
  // Internal scheduling, worker setup & ephemeral subagent execution
  // ---------------------------------------------------------------------------

  #buildInitialPrompt(task, recentContext, personalConditions = [], handoffContext = '') {
    const lines = [
      `# 后台任务：${task.title}`,
      '',
      '## 用户原始诉求（原话，请以此为准）',
      task.originMessage || task.brief || task.title,
    ]
    if (task.brief && task.brief !== task.originMessage) {
      lines.push('', '## 派发背景说明', task.brief)
    }
    const cleanHandoff = String(handoffContext ?? '').trim()
    if (cleanHandoff) {
      lines.push(
        '',
        '## 前台已完成的进展与工具结果（请直接复用，勿重复执行已完成步骤）',
        cleanHandoff,
      )
    }
    if (Array.isArray(personalConditions) && personalConditions.length > 0) {
      lines.push(
        '',
        '## 自动带入的个人条件（来自长期记忆；执行和选择选项时必须遵守，委派 phone_task 时也要写进 hint）',
        formatPersonalConditions(personalConditions.map((content) => ({ content }))),
      )
    }
    if (task.delivery === 'chat') {
      lines.push(
        '',
        '## 交付方式提示',
        '本任务以 `delivery="chat"` 派发：当你调用 `task_report(state="ready")` 时，结果会直接发回原频道主聊天流并同步留档 Todo。请在 `message`/`summary` 中写出用户可直接阅读的清晰结论。',
      )
    }
    if (Array.isArray(recentContext) && recentContext.length > 0) {
      lines.push('', '## 发起频道的近期对话参考')
      for (const msg of recentContext) {
        lines.push(`- [${msg.role}] ${msg.content}`)
      }
    }
    lines.push('', '请开始独立完成该任务，必要时可通过 spawn_subagent 并行拆分，并在结束或需要用户确认时调用 task_report 汇报。')
    return lines.join('\n')
  }

  #enqueue(taskId, text, priority) {
    return new Promise((resolve, reject) => {
      const entry = { taskId, text, priority, resolve, reject }
      if (priority === 'human') {
        // 人工回答/追问永远排在普通新任务前面
        const firstNonHuman = this.queue.findIndex((q) => q.priority !== 'human')
        if (firstNonHuman === -1) this.queue.push(entry)
        else this.queue.splice(firstNonHuman, 0, entry)
      } else {
        this.queue.push(entry)
      }
      this.#drainQueue()
    })
  }

  #canTakeSlot(entry) {
    if (this.activeRegular.has(entry.taskId) || this.activeHuman.has(entry.taskId)) {
      return null
    }
    if (this.activeRegular.size < this.maxConcurrent) {
      return 'regular'
    }
    // 人工唤醒专属 +1 槽：常规槽满时仍允许用户回复插队执行
    if (entry.priority === 'human' && this.activeHuman.size < 1) {
      return 'human'
    }
    return null
  }

  #drainQueue() {
    if (this.disposing) return
    for (let i = 0; i < this.queue.length; ) {
      const entry = this.queue[i]
      const slotKind = this.#canTakeSlot(entry)
      if (!slotKind) {
        i++
        continue
      }
      this.queue.splice(i, 1)
      if (slotKind === 'human') this.activeHuman.add(entry.taskId)
      else this.activeRegular.add(entry.taskId)

      const p = this.#executeRun(entry).then(
        (task) => {
          this.activeRegular.delete(entry.taskId)
          this.activeHuman.delete(entry.taskId)
          if (this.runningPromises.get(entry.taskId) === p) {
            this.runningPromises.delete(entry.taskId)
          }
          this.#drainQueue()
          entry.resolve(task)
          return task
        },
        (err) => {
          this.activeRegular.delete(entry.taskId)
          this.activeHuman.delete(entry.taskId)
          if (this.runningPromises.get(entry.taskId) === p) {
            this.runningPromises.delete(entry.taskId)
          }
          this.#drainQueue()
          entry.reject(err)
        },
      )

      this.runningPromises.set(entry.taskId, p)
    }
  }

  async runPhoneOperatorSubagent(
    task,
    { goal, hint = '', timeoutMs } = {},
    parentSignal = null,
    { setupPhoneTools } = {},
  ) {
    const cleanGoal = String(goal ?? '').trim()
    const cleanHint = String(hint ?? '').trim()
    if (!cleanGoal) {
      return {
        ok: false,
        role: '手机操作专家',
        sessionId: '',
        output: 'phone_task 缺少必填参数 goal。',
        errorCode: 'invalid_arguments',
        timedOut: false,
        canceled: false,
      }
    }
    return this.#runEphemeralSubagent(
      task,
      {
        role: '手机操作专家',
        goal: cleanHint ? `${cleanGoal}\n\n操作提示：${cleanHint}` : cleanGoal,
        timeoutMs,
        rulesPrompt: PHONE_OPERATOR_SUBAGENT_PROMPT,
        extraSetup: setupPhoneTools,
        personalContext: this.#buildPhonePersonalContext(task, `${cleanGoal}\n${cleanHint}`),
      },
      parentSignal,
    )
  }

  /** 手机操作子 Agent 也必须看得到个人条件与 App 注意事项，否则学到的手机技能会和个人偏好脱节。 */
  #buildPhonePersonalContext(task, text) {
    const latest = this.store.getTask(task.id) ?? task
    const conditions = this.#selectPersonalConditions(`${latest.originMessage ?? ''}\n${latest.title ?? ''}\n${text}`)
    let appNotes = ''
    try {
      appNotes = this.store.formatAppNotes(1000)
    } catch {}
    const lines = []
    if (conditions.length > 0) {
      lines.push('## 个人条件（来自用户长期记忆，选项与之冲突时以此为准）', formatPersonalConditions(conditions.map((content) => ({ content }))))
    }
    if (appNotes) {
      lines.push('## App 注意事项（夜里学到的坑，照做）', appNotes)
    }
    return lines.join('\n')
  }

  async #runEphemeralSubagent(task, { role, goal, timeoutMs, rulesPrompt, extraSetup, personalContext = '' }, parentSignal) {
    const cleanRole = String(role ?? '').trim() || '专项子助手'
    const cleanGoal = String(goal ?? '').trim()
    const taskKey = String(task?.id ?? '').trim() || 'task'
    const safeTaskPart = taskKey.replace(/[^A-Za-z0-9_-]+/g, '') || 'task'
    const subSessionId = `walnut-sub-${safeTaskPart}-${++this.subagentSeq}`
    const notStartedCanceledResult = () => ({
      ok: false,
      role: cleanRole,
      sessionId: subSessionId,
      output: '父任务已停止或取消，子任务未启动。',
      timedOut: false,
      canceled: true,
    })

    const latestTask = this.store.getTask(taskKey) ?? task
    if (this.#isSubagentCanceled(taskKey, parentSignal, latestTask)) {
      return notStartedCanceledResult()
    }

    const acquired = await this.#acquireSubagentSlot(taskKey, parentSignal, latestTask)
    if (!acquired) {
      return notStartedCanceledResult()
    }

    const effectiveTimeoutMs = Math.max(
      10,
      Math.trunc(Number(timeoutMs ?? this.subagentTimeoutMs)),
    )

    let subHandle = null
    let latestAssistantText = ''
    let lastError = null
    let timedOut = false
    let canceled = false
    let timer = null
    let unsub = null
    let activeEntry = null
    let onParentAbort = null

    try {
      const latestAfterAcquire = this.store.getTask(taskKey) ?? latestTask
      if (this.#isSubagentCanceled(taskKey, parentSignal, latestAfterAcquire)) {
        return notStartedCanceledResult()
      }

      const subSetup = async (subAgentCtx) => {
        // 严格三层封顶：屏蔽前台派活/写摘要/改记忆工具，且绝不注册 spawn_subagent / task_report / hand_back
        subAgentCtx.tools.restrict({ deny: SUBAGENT_DENIED_TOOLS })
        this.#suppressDshSubagentPrompt(subAgentCtx)

        subAgentCtx.systemPrompt.section({
          name: 'walnut:frontdesk-rules',
          order: 100,
          interpolate: false,
          text: rulesPrompt || SUBAGENT_RULES_PROMPT,
        })

        subAgentCtx.systemPrompt.section({
          name: 'walnut:dynamic-context',
          order: 10150,
          interpolate: false,
          text: [
            '## 当前一次性子任务',
            `- 扮演角色：${cleanRole}`,
            `- 所属父任务：${latestAfterAcquire.title} (${latestAfterAcquire.id})`,
            `- 子目标：${cleanGoal}`,
            ...(personalContext ? ['', personalContext] : []),
          ].join('\n'),
        })

        if (this.decorateSubagent) {
          await this.decorateSubagent(subAgentCtx, {
            task: latestAfterAcquire,
            workspaceKey: latestAfterAcquire.id,
            role: cleanRole,
            goal: cleanGoal,
            subagentSessionId: subSessionId,
            manager: this,
          })
        }
        if (typeof extraSetup === 'function') {
          await extraSetup(subAgentCtx, {
            task: latestAfterAcquire,
            workspaceKey: latestAfterAcquire.id,
            role: cleanRole,
            goal: cleanGoal,
            subagentSessionId: subSessionId,
            manager: this,
          })
        }
      }

      // 通过根 ctx.agents.create 创建独立子会话，物理上不继承 Worker 作用域专属工具
      subHandle = await this.ctx.agents.create({
        sessionId: subSessionId,
        meta: {
          origin: 'subagent',
          parentSession: latestAfterAcquire.dshSessionId,
          delegationDepth: 1,
        },
        agentOptions: this.subagentAgentOptions,
        setup: subSetup,
      })

      let resolveInterrupt
      const interruptPromise = new Promise((r) => {
        resolveInterrupt = r
      })

      const cancelSubagent = (cause) => {
        if (cause?.kind === 'hook' && cause?.reason === 'timeout') {
          timedOut = true
        } else {
          canceled = true
        }
        try {
          subHandle.agent.cancel(cause)
        } catch {}
        resolveInterrupt()
      }

      activeEntry = {
        sessionId: subSessionId,
        cancel: cancelSubagent,
      }
      this.#registerActiveSubagent(taskKey, activeEntry)

      onParentAbort = () => {
        cancelSubagent({ kind: 'parent' })
      }
      if (parentSignal) {
        if (parentSignal.aborted) {
          onParentAbort()
        } else {
          parentSignal.addEventListener('abort', onParentAbort, { once: true })
        }
      }

      unsub = subHandle.agent.ctx.on('session/event', (session, event) => {
        if (session.id !== subHandle.agent.id) return
        if (event.type === 'assistant/message') {
          const text = extractTextFromBlocks(event.data?.message?.content)
          if (text) latestAssistantText = text
        } else if (event.type === 'turn/end' && event.data?.reason?.kind === 'error') {
          lastError = event.data.reason.error
        }
      })

      if (!canceled) {
        timer = setTimeout(() => {
          cancelSubagent({ kind: 'hook', reason: 'timeout' })
        }, effectiveTimeoutMs)
        timer.unref?.()

        const promptText = [
          `角色：${cleanRole}`,
          '',
          '请完成以下子目标并直接给出精炼、可直接复用的结论：',
          cleanGoal,
        ].join('\n')

        subHandle.agent.followup(createUserMessage({
          content: [{ type: 'text', text: promptText }],
          source: { kind: 'user' },
        }))

        await Promise.race([subHandle.agent.whenIdle(), interruptPromise])
      }
    } finally {
      if (timer) clearTimeout(timer)
      if (parentSignal && onParentAbort) {
        try { parentSignal.removeEventListener('abort', onParentAbort) } catch {}
      }
      if (unsub) {
        try { unsub() } catch {}
      }
      if (activeEntry) {
        this.#unregisterActiveSubagent(taskKey, activeEntry)
      }
      if (subHandle) {
        try {
          await subHandle.dispose()
        } catch {}
      }
      this.#releaseSubagentSlot(taskKey)
    }

    if (timedOut) {
      return {
        ok: false,
        role: cleanRole,
        sessionId: subSessionId,
        output: latestAssistantText
          ? `[已超时中止（>${effectiveTimeoutMs}ms），以下为超时前已产出的部分结果]\n${latestAssistantText}`
          : `子任务「${cleanRole}」超过 ${effectiveTimeoutMs}ms 未完成，已自动中止并回收。`,
        timedOut: true,
        canceled: false,
      }
    }
    if (canceled) {
      return {
        ok: false,
        role: cleanRole,
        sessionId: subSessionId,
        output: `子任务「${cleanRole}」随父任务停止而取消。`,
        timedOut: false,
        canceled: true,
      }
    }
    if (lastError) {
      return {
        ok: false,
        role: cleanRole,
        sessionId: subSessionId,
        output: `子任务「${cleanRole}」执行出错：${lastError?.message ?? String(lastError)}`,
        timedOut: false,
        canceled: false,
      }
    }
    return {
      ok: true,
      role: cleanRole,
      sessionId: subSessionId,
      output: latestAssistantText || '（子任务已完成，未返回文本内容）',
      timedOut: false,
      canceled: false,
    }
  }

  async #ensureWorkerAgent(task) {
    const pendingDispose = this.disposingHandles.get(task.id)
    if (pendingDispose) await pendingDispose

    const existing = this.handles.get(task.id)
    if (existing) return existing.agent

    const setup = async (agentCtx) => {
      // 1. 屏蔽受理 Agent 专属派活工具与 DSH 原生 subagent 工具群（Worker 统一只保留 spawn_subagent / phone_task）
      agentCtx.tools.restrict({ deny: WORKER_DENIED_TOOLS })
      this.#suppressDshSubagentPrompt(agentCtx)

      // 2. 用项目经理型 Worker 专属提示词覆盖全局受理 Agent 的前/后两段提示词
      agentCtx.systemPrompt.section({
        name: 'walnut:frontdesk-rules',
        order: 100,
        interpolate: false,
        text: WORKER_RULES_PROMPT,
      })

      agentCtx.systemPrompt.section({
        name: 'walnut:dynamic-context',
        order: 10150,
        interpolate: false,
        text: () => {
          const latest = this.store.getTask(task.id) ?? task
          const coreMemory = this.store.formatCoreMemory()
          const rapportNote = typeof this.store.formatRapportNote === 'function' ? this.store.formatRapportNote() : ''
          const appNotes = this.store.formatAppNotes(1500)
          const lifeThreads = typeof this.store.formatLifeThreads === 'function' ? this.store.formatLifeThreads() : ''
          const personal = this.#selectPersonalConditions(`${latest.originMessage ?? ''}\n${latest.title ?? ''}\n${latest.brief ?? ''}`)
          return [
            '## 关于你的主人（分组记忆）',
            coreMemory,
            '',
            ...(personal.length > 0
              ? ['## 本任务必须带入的个人条件（从记忆里自动挑出；用学到的手机技能时也要照此选）', formatPersonalConditions(personal.map((content) => ({ content }))), '']
              : []),
            ...(lifeThreads ? ['## 他最近的生活主线（有时效）', lifeThreads, ''] : []),
            ...(rapportNote ? ['## 怎么和这个人相处（汇报与提问请贴合此风格）', rapportNote, ''] : []),
            ...(appNotes ? ['## App 注意事项（夜里学到的坑，照做）', appNotes, ''] : []),
            '## 当前执行的后台任务',
            `- 任务 ID：${latest.id}`,
            `- 任务标题：${latest.title}`,
            `- 发起频道：${latest.channelId}`,
            `- 交付方式：${latest.delivery}`,
            `- 当前状态：${latest.status}`,
          ].join('\n')
        },
      })

      // 4. 仅在当前 Worker 作用域内注册结构化汇报工具 task_report
      agentCtx.tools.register(defineTool({
        name: 'task_report',
        description: '向宿主和用户汇报当前后台任务的状态。完成（ready）、需要用户拍板（needs_input）、失败（failed）或记录内部进展（progress）时必须调用。',
        parameters: {
          state: {
            type: 'string',
            enum: ['progress', 'needs_input', 'ready', 'failed'],
            description: '任务状态：progress(内部进展) / needs_input(需用户回答) / ready(已完成待验收) / failed(失败)',
            required: true,
          },
          message: {
            type: 'string',
            description: '面向用户的一两句简明结论或状态说明（≤300字）',
            required: true,
          },
          summary: {
            type: 'string',
            description: '可选：详细执行摘要、证据或交付正文',
          },
          question: {
            type: 'string',
            description: '当 state=needs_input 时必填：要问用户的 1 个具体问题',
          },
          options: {
            type: 'array',
            items: { type: 'string' },
            description: '可选：供用户快速选择的选项列表',
          },
          default_option: {
            type: 'string',
            description: '可选：若问题有稳妥默认方案可填写，填了之后任务可继续推进无需死等',
          },
          artifacts: {
            type: 'array',
            items: { type: 'string' },
            description: '可选：交付产物真实 URI 列表（优先填写 sandbox_export_file 返回的 uri，如 content://... 或 file://...）',
          },
        },
        output: {
          schema: {
            type: 'object',
            additionalProperties: false,
            properties: {
              ok: { type: 'boolean', required: true },
              status: { type: 'string', required: true },
              keepWorking: { type: 'boolean', required: true },
              deliveredToChat: { type: 'boolean', required: true },
            },
          },
          render: (_args, value) => {
            if (value.deliveredToChat) {
              return textResult(
                value.keepWorking
                  ? `已记录汇报（状态：${value.status}），内容已同步发回原频道聊天流并留档 Todo，可继续执行不依赖回答的剩余工作。`
                  : `已记录汇报（状态：${value.status}），内容已直接发回原频道聊天流并同步留档 Todo，可以结束本轮。`,
              )
            }
            return textResult(
              value.keepWorking
                ? `已记录汇报（状态：${value.status}），可继续执行不依赖回答的剩余工作。`
                : `已记录汇报（状态：${value.status}），可以结束本轮。`,
            )
          },
        },
        execute: async (args) => {
          const current = this.store.getTask(task.id)
          if (!current || current.status === 'stopped') {
            return { ok: false, status: 'stopped', keepWorking: false, deliveredToChat: false }
          }

          const questionObj = args.state === 'needs_input' && args.question
            ? {
                text: String(args.question).trim(),
                options: Array.isArray(args.options) ? args.options.map(String) : [],
                defaultOption: args.default_option ? String(args.default_option).trim() : null,
              }
            : null

          const effectiveState = args.state
          const effectiveMessage = args.message
          const effectiveQuestion = questionObj

          // 只有非 progress 的汇报（ready / failed / needs_input）才算本轮已给出有效结果，
          // 防止 Worker 仅报一次 progress 后结束却跳过兜底转 failed 而永久卡死在 working。
          if (effectiveState !== 'progress') {
            this.reportedInRun.set(task.id, true)
          }
          const resolvedArtifacts = this.#resolveTaskArtifacts(task.id, args.artifacts ?? [])
          const updated = this.store.recordTaskReport(task.id, {
            state: effectiveState,
            message: effectiveMessage,
            summary: args.summary ?? '',
            question: effectiveQuestion,
            artifacts: resolvedArtifacts,
          })
          this.#notifyTaskUpdated(updated)

          const deliveredToChat = await this.#deliverTaskReportToChat(updated, {
            state: effectiveState,
            message: effectiveMessage,
            summary: args.summary ?? '',
            question: effectiveQuestion,
            artifacts: resolvedArtifacts,
          })

          const keepWorking = effectiveState === 'progress'
            || (effectiveState === 'needs_input' && Boolean(effectiveQuestion?.defaultOption))
          return { ok: true, status: updated.status, keepWorking, deliveredToChat }
        },
      }))

      // 5. 仅在当前 Worker 作用域内注册带并发上限排队调度的临时子 Agent 工具 spawn_subagent
      agentCtx.tools.register(defineTool({
        name: 'spawn_subagent',
        description: `派生一个一次性临时子 Agent 并行完成独立子目标（单任务并发上限 ${this.maxConcurrentSubagentsPerTask}、全局并发上限 ${this.maxConcurrentSubagentsGlobal}，超出部分自动排队调度，受总超时保护，结束后立即销毁）。子 Agent 处于三层最底层，不能再派生子 Agent 或汇报 Todo。`,
        parameters: {
          role: {
            type: 'string',
            description: '临时子 Agent 的角色定位（如“资料调研员”“反方审查员”“方案对比员”）',
            required: true,
          },
          goal: {
            type: 'string',
            description: '清晰、自包含的子任务目标与期望输出格式',
            required: true,
          },
          timeout_ms: {
            type: 'integer',
            description: '可选：单次子任务超时毫秒数（默认使用运行时 subagentTimeoutMs，默认 5 分钟）',
          },
        },
        output: {
          schema: {
            type: 'object',
            additionalProperties: false,
            properties: {
              ok: { type: 'boolean', required: true },
              role: { type: 'string', required: true },
              sessionId: { type: 'string', required: true },
              output: { type: 'string', required: true },
              timedOut: { type: 'boolean', required: true },
              canceled: { type: 'boolean', required: true },
            },
          },
          render: (_args, value) => textResult(
            `[Subagent: ${value.role} | ${value.ok ? 'OK' : value.timedOut ? 'TIMEOUT' : value.canceled ? 'CANCELED' : 'ERROR'}]\n${value.output}`,
          ),
        },
        isConcurrencySafe: () => true,
        execute: async (args, exec) => {
          return this.#runEphemeralSubagent(
            task,
            {
              role: args.role,
              goal: args.goal,
              timeoutMs: args.timeout_ms,
            },
            exec?.signal,
          )
        },
      }))

      // 6. 仅在当前 Worker 作用域内注册越界追问退回工具 hand_back
      agentCtx.tools.register(defineTool({
        name: 'hand_back',
        description: '当收到的用户补充消息实际属于与当前任务无关的新诉求时，将其原话退回前台受理 Agent 处理，避免污染当前 Worker 会话。',
        parameters: {
          reason: {
            type: 'string',
            description: '简要说明为什么该消息不属于当前任务',
            required: true,
          },
          original_message: {
            type: 'string',
            description: '需要退回前台处理的用户原话',
            required: true,
          },
        },
        output: {
          schema: {
            type: 'object',
            additionalProperties: false,
            properties: {
              ok: { type: 'boolean', required: true },
              taskId: { type: 'string', required: true },
              reason: { type: 'string', required: true },
            },
          },
          render: (_args, value) => textResult(
            `已将越界消息退回前台受理 Agent（原因：${value.reason}）。如当前任务本身已有明确状态，请记得调用 task_report 更新。`,
          ),
        },
        execute: async (args) => {
          const latest = this.store.getTask(task.id) ?? task
          const cleanReason = String(args.reason ?? '').trim()
          const cleanOriginal = String(args.original_message ?? '').trim()

          this.store.recordTaskReport(task.id, {
            state: 'progress',
            message: `已退回前台处理：${cleanReason}`,
            summary: cleanOriginal ? `退回原话：${cleanOriginal}` : '',
          })

          this.ctx.emit('walnut/task-handback', {
            taskId: latest.id,
            channelId: latest.channelId,
            taskTitle: latest.title,
            reason: cleanReason,
            originalMessage: cleanOriginal,
            timestamp: Date.now(),
          })

          return {
            ok: true,
            taskId: latest.id,
            reason: cleanReason,
          }
        },
      }))

      // 7. 挂载 Worker 隔离执行环境（P0 本机 Mika Linux 沙箱 / 未来 P1/P2 远程 VPS 沙箱 + 手机工具）
      if (this.decorateWorker) {
        await this.decorateWorker(agentCtx, { task, workspaceKey: task.id, manager: this })
      }

      // 8. Worker 原生内置 Code Mode（run_code 与常规工具并存，无需切换模式）
      const ptcRuntime = this.ctx.get('ptcRuntime')
      if (this.enableCodeMode && ptcRuntime) {
        const ptc = new PtcToolRegistry(agentCtx, {
          name: 'run_code',
          runtime: ptcRuntime,
          description:
            'Run a TypeScript/JavaScript program in an isolated Node process with typed `tools.<name>(args)` bindings for your available tools. '
            + 'Use `run_code` to batch tool calls, transform/filter large outputs, or run scripted loops without extra model turns. '
            + 'All normal tools remain directly callable alongside `run_code`.',
        })
        ptc.include({
          get: (name, scope) => {
            if (name === 'run_code') return undefined
            return agentCtx.tools.get(name, scope ?? agentCtx)
          },
          getAll: (scope) =>
            agentCtx.tools.getAll(scope ?? agentCtx).filter((tool) => tool.name !== 'run_code'),
        })
        agentCtx.tools.include(ptc)
        agentCtx.systemPrompt.section({
          name: 'tools:sdk',
          order: agentCtx.systemPrompt.getSectionOrder('TOOLS_SDK'),
          interpolate: false,
          text: ({ toolStep, agent }) => {
            if (toolStep !== undefined) {
              return ptc.declaredBy(toolStep) ? ptc.renderSdk(toolStep) : ''
            }
            const scope = agent ?? agentCtx
            const bindings = ptc.bindings(scope)
            if (bindings.length === 0) return ''
            return renderToolsSdk(
              bindings.map((definition) => ({
                ...projectToolSchema(definition, false),
                output: definition.output.schema,
              })),
              ptcRuntime.programFormat,
            )
          },
        })
      }
    }

    let handle
    try {
      handle = await this.ctx.agents.resume({
        resumeSessionId: task.dshSessionId,
        agentOptions: this.workerAgentOptions,
        setup,
      })
    } catch {
      handle = await this.ctx.agents.create({
        sessionId: task.dshSessionId,
        agentOptions: this.workerAgentOptions,
        setup,
      })
    }

    this.handles.set(task.id, handle)
    return handle.agent
  }

  async #waitForAgentAndTree(agent) {
    while (!this.disposing) {
      await agent.whenIdle()
      if (this.disposing || !this.ctx.subagents) break
      const joined = await this.ctx.subagents.waitForTreeWork(agent)
      if (!joined) break
    }
  }

  #releaseTaskHandle(taskId) {
    const handle = this.handles.get(taskId)
    if (!handle) return
    this.handles.delete(taskId)
    const disposePromise = Promise.resolve()
      .then(async () => {
        if (this.ctx.subagents) {
          try {
            await this.ctx.subagents.drainDescendants([handle.agent])
          } catch {}
        }
        try {
          await handle.dispose()
        } catch {}
      })
      .catch(() => {})
      .finally(() => {
        if (this.disposingHandles.get(taskId) === disposePromise) {
          this.disposingHandles.delete(taskId)
        }
      })
    this.disposingHandles.set(taskId, disposePromise)
  }

  async #executeRun(entry) {
    const task = this.store.getTask(entry.taskId)
    if (!task || task.status === 'stopped') return task

    const working = this.store.updateTask(task.id, {
      status: 'working',
      incrementRuns: true,
    })
    this.#notifyTaskUpdated(working)
    this.reportedInRun.set(task.id, false)

    let lastTurnError = null
    let unsubSession = null
    try {
      const agent = await this.#ensureWorkerAgent(working)
      unsubSession = agent.ctx.on('session/event', (session, event) => {
        if (session.id !== agent.id) return
        if (event.type === 'turn/end' && event.data?.reason?.kind === 'error') {
          lastTurnError = event.data.reason.error ?? new Error('Worker LLM turn error')
        }
      })

      agent.followup(createUserMessage({
        content: [{ type: 'text', text: entry.text }],
        source: { kind: 'user' },
      }))
      await this.#waitForAgentAndTree(agent)

      let latest = this.store.getTask(task.id)

      // 遇到 LLM 异常导致 turn/end 错误态且任务仍为 working → 标为 failed 并回报清晰原因
      if (lastTurnError && latest && latest.status === 'working' && !this.disposing) {
        const formatted = formatUserFacingLlmError(lastTurnError, { scope: 'worker' })
        const failMessage = formatted.userMessage
        latest = this.store.recordTaskReport(task.id, {
          state: 'failed',
          message: failMessage,
        })
        this.#notifyTaskUpdated(latest)
        await this.#deliverTaskReportToChat(latest, { state: 'failed', message: failMessage })
        return latest
      }

      // 若 Worker 跑完忘了调用 task_report（或只报过 progress 未给终态），催促一次
      if (latest && latest.status === 'working' && !this.reportedInRun.get(task.id) && !this.disposing) {
        lastTurnError = null
        agent.followup(createUserMessage({
          content: [{ type: 'text', text: MISSING_REPORT_NUDGE }],
          source: { kind: 'user' },
        }))
        await this.#waitForAgentAndTree(agent)
        latest = this.store.getTask(task.id)
      }

      if (lastTurnError && latest && latest.status === 'working' && !this.disposing) {
        const formatted = formatUserFacingLlmError(lastTurnError, { scope: 'worker' })
        const failMessage = formatted.userMessage
        latest = this.store.recordTaskReport(task.id, {
          state: 'failed',
          message: failMessage,
        })
        this.#notifyTaskUpdated(latest)
        await this.#deliverTaskReportToChat(latest, { state: 'failed', message: failMessage })
        return latest
      }

      // 催促一次仍未汇报且未停止 → 兜底标为失败，避免任务永远假装“进行中”
      if (latest && latest.status === 'working' && !this.reportedInRun.get(task.id) && !this.disposing) {
        const failMessage = '后台任务结束了思考，但未返回明确结果。'
        latest = this.store.recordTaskReport(task.id, {
          state: 'failed',
          message: failMessage,
        })
        this.#notifyTaskUpdated(latest)
        await this.#deliverTaskReportToChat(latest, { state: 'failed', message: failMessage })
      }

      return latest
    } catch (err) {
      const current = this.store.getTask(task.id)
      if (!current || current.status === 'stopped' || current.status === 'ready' || current.status === 'failed') {
        return current
      }
      const failMessage = `后台任务执行出错：${err?.message ?? String(err)}`
      const failed = this.store.recordTaskReport(task.id, {
        state: 'failed',
        message: failMessage,
      })
      this.#notifyTaskUpdated(failed)
      await this.#deliverTaskReportToChat(failed, { state: 'failed', message: failMessage })
      return failed
    } finally {
      if (unsubSession) {
        try { unsubSession() } catch {}
      }
      this.reportedInRun.delete(task.id)
      const finalTask = this.store.getTask(task.id)
      if (
        !this.disposing
        && finalTask
        && (finalTask.status === 'ready' || finalTask.status === 'failed' || finalTask.status === 'stopped')
      ) {
        this.#releaseTaskHandle(task.id)
      }
    }
  }
}
