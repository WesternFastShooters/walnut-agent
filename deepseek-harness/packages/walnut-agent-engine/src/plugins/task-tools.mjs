import { defineTool } from '@deepseek-ai/dsh-tools'
import { EVERYTHING_CHANNEL_ID } from '../store/walnut-store.mjs'
import { selectRelevantPersonalConditions } from '../rsi/rules.mjs'

export const name = 'walnut-task-tools'
export const inject = ['tools']

function textResult(text) {
  return [{ type: 'text', text }]
}

function resolveCallerChannel(store, exec) {
  const sessionId = exec?.agent?.id ?? exec?.caller?.id
  if (sessionId) {
    const matched = store.getChannelBySessionId(sessionId)
    if (matched) return matched
  }
  return store.getChannel(EVERYTHING_CHANNEL_ID)
}

/**
 * 受理 Agent 专属的后台任务派发与路由工具（Worker 作用域内会被 restrict 屏蔽）：
 * - task_dispatch：派新后台任务（自动带上原频道最近几句对话 + 保留用户原话）
 * - task_message：用户嘴上点名某个已有任务时，把补充说明直转给对应 Worker
 * - task_stop：用户明确要求停止某个后台任务
 */
export function apply(ctx, config) {
  const store = config?.store
  const workers = config?.workers
  if (!store || !workers) {
    throw new Error('walnut-task-tools requires { store, workers }')
  }

  ctx.tools.register(defineTool({
    name: 'task_dispatch',
    description: '将需要多步执行、调研、整理长内容、深度推演或用户明确要求后台处理的工作派发给独立 Worker Agent。原样传递用户诉求（origin_message），不要自己替 Worker 拆详细执行计划。',
    parameters: {
      title: { type: 'string', description: '简短的任务标题（4~16字，展示在 Todo 列表里）', required: true },
      origin_message: { type: 'string', description: '用户的原始诉求原话（尽量原样保留，不要篡改或过度扩写）', required: true },
      brief: { type: 'string', description: '可选：简短的补充上下文或明确约束（≤200字）' },
      handoff_context: { type: 'string', description: '可选：前台本轮已经查到的事实或工具结果摘要，供 Worker 直接复用避免重复查询' },
      delivery: {
        type: 'string',
        enum: ['todo', 'chat'],
        description: '可选：交付方式（默认 todo）。chat 用于纯深度思考/概念讨论，完成后直接回复回主聊天流并同步留档 Todo；todo 用于办事、调研、工程与交付物，完成后静默亮灯 Todo 不刷屏聊天。',
      },
      card_type: {
        type: 'string',
        enum: ['phone_live'],
        description: '可选：内嵌到聊天气泡的实时卡片类型；涉及手机自动操作任务时填 phone_live，也可留空由 Worker 首次操作屏幕时自动绑定。',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          taskId: { type: 'string', required: true },
          title: { type: 'string', required: true },
          status: { type: 'string', required: true },
          delivery: { type: 'string', required: true },
          cardType: { type: 'string' },
          personalConditions: { type: 'array', items: { type: 'string' } },
        },
      },
      render: (_args, value) => textResult(
        (value.delivery === 'chat'
          ? `已派发后台深度任务「${value.title}」[${value.taskId}]（当前状态：${value.status}，交付方式：chat）。完成后将直接回复到当前聊天流，并在 Todo 留档。`
          : `已派发后台任务「${value.title}」[${value.taskId}]（当前状态：${value.status}）。完成后将直接在 Todo 提醒用户验收。`)
        + (value.personalConditions?.length ? `\n已自动带入个人条件：${value.personalConditions.join('；')}` : ''),
      ),
    },
    async execute(args, exec) {
      const callerChannel = resolveCallerChannel(store, exec)
      const recentContext = store.listMessages(callerChannel.id, { limit: 6 }).map((m) => ({
        role: m.role,
        content: m.content,
      }))
      const originMessageId = store.getLatestUserMessageId(callerChannel.id)
      const delivery = args.delivery === 'chat' ? 'chat' : 'todo'
      const cardType = args.card_type ? String(args.card_type).trim() : null
      // 派活时自动带入隐含个人条件（忌口 / 出行偏好 / 常用 App 等），由代码从记忆里挑，不靠前台模型想起来
      let personalConditions = []
      try {
        personalConditions = selectRelevantPersonalConditions(
          store.listActiveMemories(),
          `${args.origin_message ?? ''}\n${args.brief ?? ''}\n${args.title ?? ''}`,
        ).map((m) => m.content)
      } catch {}
      const { task } = workers.dispatchTask({
        channelId: callerChannel.id,
        title: args.title,
        originMessage: args.origin_message,
        originMessageId,
        delivery,
        cardType,
        brief: args.brief ?? '',
        handoffContext: args.handoff_context ?? '',
        recentContext,
        personalConditions,
      })
      return {
        taskId: task.id,
        title: task.title,
        status: task.status,
        delivery: task.delivery,
        ...(task.cardType ? { cardType: task.cardType } : {}),
        ...(personalConditions.length > 0 ? { personalConditions } : {}),
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'task_message',
    description: '当用户在聊天中明确点名某个已有后台任务并补充要求、回答问题或要求返工时，将消息直接转发给该任务对应的 Worker 会话。',
    parameters: {
      task_id: { type: 'string', description: '目标任务 ID（可先通过 list_tasks 确认）', required: true },
      text: { type: 'string', description: '要转交给该 Worker 的用户原话或补充要求', required: true },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          taskId: { type: 'string', required: true },
          status: { type: 'string', required: true },
          steered: { type: 'boolean', required: true },
        },
      },
      render: (_args, value) => textResult(
        value.steered
          ? `已将补充内容直接注入正在运行中的任务 [${value.taskId}]。`
          : `已将消息转交并重新唤醒任务 [${value.taskId}]（当前状态：${value.status}）。`
      ),
    },
    async execute(args) {
      const res = workers.replyToTask(args.task_id, args.text)
      return {
        ok: true,
        taskId: res.task.id,
        status: res.task.status,
        steered: res.steered,
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'task_stop',
    description: '当用户明确要求取消或停止某个正在运行/等待中的后台任务时调用。',
    parameters: {
      task_id: { type: 'string', description: '要停止的任务 ID', required: true },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          taskId: { type: 'string', required: true },
          status: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(`已停止后台任务 [${value.taskId}]。`),
    },
    async execute(args) {
      const task = await workers.stopTask(args.task_id)
      return { taskId: task.id, status: task.status }
    },
  }))
}
