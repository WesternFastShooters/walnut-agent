import { defineTool } from '@deepseek-ai/dsh-tools'
import { EVERYTHING_CHANNEL_ID } from '../store/walnut-store.mjs'

export const name = 'walnut-recall-tools'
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
 * 核桃 Agent（Walnut Agent）受理 Agent 极简工具集：
 * 只给“查历史原话 / 读原话上下文 / 读摘要全文 / 读写核心记忆 / 查 Todo 状态”这几把轻工具，
 * 绝不给受理 Agent 装重型执行工具。
 */
export function apply(ctx, config) {
  const store = config?.store
  if (!store) {
    throw new Error('walnut-recall-tools requires { store }')
  }

  ctx.tools.register(defineTool({
    name: 'recall_messages',
    description: '按关键词和/或日期范围搜索本地 SQLite 持久化聊天记录。在子频道调用时默认只搜本频道；在 Everything 调用时默认跨全频道搜索。传入 from_date / to_date 时可省略 query 做日期范围浏览。',
    parameters: {
      query: { type: 'string', description: '可选：检索关键词（支持空格分隔多个词）；若传了 from_date 或 to_date 可省略' },
      channel_id: { type: 'string', description: '可选，限定频道 ID（仅在 Everything 频道可指定其他子频道）' },
      from_date: { type: 'string', description: '可选，起始日期或时间戳（如 2026-05-01、ISO 时间或毫秒时间戳）' },
      to_date: { type: 'string', description: '可选，结束日期或时间戳（如 2026-05-07、ISO 时间或毫秒时间戳）' },
      limit: { type: 'integer', description: '返回条数上限（默认 8，最大 30）' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          scope: { type: 'string', required: true },
          matches: {
            type: 'array',
            required: true,
            items: {
              type: 'object',
              additionalProperties: false,
              properties: {
                id: { type: 'integer', required: true },
                channelId: { type: 'string', required: true },
                channelName: { type: 'string', required: true },
                role: { type: 'string', required: true },
                content: { type: 'string', required: true },
                createdAt: { type: 'integer', required: true },
              },
            },
          },
        },
      },
      render: (_args, value) => {
        if (value.matches.length === 0) {
          return textResult(`在范围「${value.scope}」内未找到匹配的聊天记录。`)
        }
        const lines = value.matches.map((m) =>
          `[#${m.id} | ${m.channelName} | ${m.role}] ${m.content}`
        )
        return textResult(`命中 ${value.matches.length} 条记录（范围：${value.scope}）：\n${lines.join('\n')}`)
      },
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      const callerChannel = resolveCallerChannel(store, exec)
      const isEverything = callerChannel.id === EVERYTHING_CHANNEL_ID
      const effectiveChannelId = isEverything
        ? (args.channel_id?.trim() || null)
        : callerChannel.id

      const matches = store.searchMessages({
        query: args.query ?? '',
        channelId: effectiveChannelId,
        fromDate: args.from_date ?? null,
        toDate: args.to_date ?? null,
        limit: Math.min(30, Math.max(1, args.limit ?? 8)),
      })

      return {
        scope: effectiveChannelId ?? 'all-channels',
        matches,
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'read_message_context',
    description: '读取指定消息 ID 的全文及其在同频道内前后若干条上下文原话，用于在召回后看清完整语境。',
    parameters: {
      message_id: { type: 'integer', description: '目标消息 ID', required: true },
      around: { type: 'integer', description: '前后各带几条消息（默认 2，最大 8）' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          found: { type: 'boolean', required: true },
          channelName: { type: 'string' },
          messages: {
            type: 'array',
            required: true,
            items: {
              type: 'object',
              additionalProperties: false,
              properties: {
                id: { type: 'integer', required: true },
                role: { type: 'string', required: true },
                content: { type: 'string', required: true },
                createdAt: { type: 'integer', required: true },
              },
            },
          },
        },
      },
      render: (_args, value) => {
        if (!value.found) return textResult('未找到该消息，或当前子频道无权跨频道读取。')
        const lines = value.messages.map((m) => `[#${m.id} | ${m.role}] ${m.content}`)
        return textResult(`频道「${value.channelName}」上下文：\n${lines.join('\n')}`)
      },
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      const callerChannel = resolveCallerChannel(store, exec)
      const isEverything = callerChannel.id === EVERYTHING_CHANNEL_ID
      const around = Math.min(8, Math.max(0, args.around ?? 2))
      const ctxData = store.getMessageWithContext(args.message_id, { around })

      if (!ctxData) return { found: false, messages: [] }
      if (!isEverything && ctxData.target.channelId !== callerChannel.id) {
        return { found: false, messages: [] }
      }

      return {
        found: true,
        channelName: ctxData.target.channelName,
        messages: ctxData.messages.map(({ id, role, content, createdAt }) => ({
          id,
          role,
          content,
          createdAt,
        })),
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'read_summary',
    description: '根据摘要 ID 或标题读取某份动态摘要卡片的完整正文。',
    parameters: {
      id_or_title: { type: 'string', description: '摘要 ID 或准确标题', required: true },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          found: { type: 'boolean', required: true },
          id: { type: 'string' },
          title: { type: 'string' },
          content: { type: 'string' },
          pinned: { type: 'boolean' },
          updatedAt: { type: 'integer' },
        },
      },
      render: (_args, value) => {
        if (!value.found) return textResult('未找到对应的动态摘要。')
        return textResult(`# ${value.title} [${value.id}]\n\n${value.content || '（暂无正文）'}`)
      },
    },
    isConcurrencySafe: () => true,
    async execute(args) {
      const summary = store.getSummary(args.id_or_title)
      if (!summary) return { found: false }
      return {
        found: true,
        id: summary.id,
        title: summary.title,
        content: summary.content,
        pinned: summary.pinned,
        updatedAt: summary.updatedAt,
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'search_summaries',
    description: '按关键词检索全部动态摘要卡片（包含建窗静态快照 Top-N 之外的较早摘要），匹配标题与正文并返回卡片 ID、标题与摘录；需要完整正文请再调 read_summary。',
    parameters: {
      query: { type: 'string', description: '检索关键词（支持空格分隔多个词）', required: true },
      limit: { type: 'integer', description: '返回条数上限（默认 10，最大 30）' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          matches: {
            type: 'array',
            required: true,
            items: {
              type: 'object',
              additionalProperties: false,
              properties: {
                id: { type: 'string', required: true },
                channelId: { type: 'string' },
                title: { type: 'string', required: true },
                pinned: { type: 'boolean', required: true },
                snippet: { type: 'string', required: true },
                updatedAt: { type: 'integer', required: true },
              },
            },
          },
        },
      },
      render: (_args, value) => {
        if (value.matches.length === 0) {
          return textResult('未找到匹配的动态摘要卡片。')
        }
        const lines = value.matches.map((s) =>
          `- [${s.id}] ${s.pinned ? '📌 ' : ''}${s.title}${s.snippet ? ` — ${s.snippet}` : ''}`
        )
        return textResult(`命中 ${value.matches.length} 张摘要卡片：\n${lines.join('\n')}`)
      },
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      const callerChannel = resolveCallerChannel(store, exec)
      const isEverything = callerChannel.id === EVERYTHING_CHANNEL_ID
      const rows = store.searchSummaries({
        query: args.query,
        channelId: isEverything ? null : callerChannel.id,
        limit: Math.min(30, Math.max(1, args.limit ?? 10)),
      })
      return {
        matches: rows.map((s) => ({
          id: s.id,
          ...(s.channelId ? { channelId: s.channelId } : {}),
          title: s.title,
          pinned: s.pinned,
          snippet: String(s.content ?? '').replace(/\s+/g, ' ').trim().slice(0, 120),
          updatedAt: s.updatedAt,
        })),
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'remember_fact',
    description: '记录一条关于用户的长期核心事实/偏好（scope=memory），或当用户明确要求调整角色、语气、称呼、语言或表达方式时立刻写入相处笔记（scope=rapport）。',
    parameters: {
      content: { type: 'string', description: '简洁的一句话事实、偏好或相处/表达要求', required: true },
      scope: {
        type: 'string',
        enum: ['memory', 'rapport'],
        description: '默认 memory（生活事实/偏好）；用户明确调整你说话风格/角色/语言/表达方式时传 rapport',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          status: { type: 'string', enum: ['added', 'duplicate', 'full', 'updated'], required: true },
          id: { type: 'integer' },
          version: { type: 'integer' },
          message: { type: 'string', required: true },
        },
      },
      render: (_args, value) => textResult(value.message),
    },
    async execute(args) {
      if (args.scope === 'rapport') {
        const updated = store.appendUserRapportDirective(args.content)
        return {
          status: 'updated',
          version: updated.version,
          message: `已更新相处笔记（v${updated.version}）：${args.content}`,
        }
      }
      const res = store.addMemory(args.content)
      if (res.status === 'duplicate') {
        return {
          status: 'duplicate',
          id: res.memory.id,
          message: `核心记忆中已有相同条目 [#${res.memory.id}]。`,
        }
      }
      if (res.status === 'full') {
        return {
          status: 'full',
          message: `核心记忆已达上限（${res.currentChars}/${res.maxChars} 字），请先用 forget_fact 清理过时条目后再记。`,
        }
      }
      return {
        status: 'added',
        id: res.memory.id,
        message: `已写入长期核心记忆 [#${res.memory.id}]：${res.memory.content}`,
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'forget_fact',
    description: '按编号删除一条过时或用户要求遗忘的长期核心记忆。',
    parameters: {
      id: { type: 'integer', description: '记忆编号（核心记忆列表中的 #id）', required: true },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          removed: { type: 'boolean', required: true },
        },
      },
      render: (args, value) => textResult(value.removed ? `已删除核心记忆 [#${args.id}]。` : `未找到编号为 #${args.id} 的核心记忆。`),
    },
    async execute(args) {
      return { removed: store.removeMemory(args.id) }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'list_tasks',
    description: '查看后台 Worker 任务台账（进行中、等你确认、待查看或近期已结束的任务），用于回答用户对后台进度的询问。',
    parameters: {
      status: {
        type: 'string',
        enum: ['all', 'queued', 'working', 'needs_input', 'ready', 'failed', 'stopped'],
        description: '按状态筛选（默认 all）',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          tasks: {
            type: 'array',
            required: true,
            items: {
              type: 'object',
              additionalProperties: false,
              properties: {
                id: { type: 'string', required: true },
                channelId: { type: 'string', required: true },
                title: { type: 'string', required: true },
                status: { type: 'string', required: true },
                latestReport: { type: 'string', required: true },
                updatedAt: { type: 'integer', required: true },
              },
            },
          },
        },
      },
      render: (_args, value) => {
        if (value.tasks.length === 0) return textResult('当前没有符合条件的后台任务。')
        const lines = value.tasks.map((t) =>
          `- [${t.id}] (${t.status}) ${t.title}${t.latestReport ? `：${t.latestReport}` : ''}`
        )
        return textResult(lines.join('\n'))
      },
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      const callerChannel = resolveCallerChannel(store, exec)
      const isEverything = callerChannel.id === EVERYTHING_CHANNEL_ID
      const statuses = args.status && args.status !== 'all' ? [args.status] : null
      const tasks = store.listTasks({
        channelId: isEverything ? null : callerChannel.id,
        statuses,
        limit: 30,
      })
      return {
        tasks: tasks.map(({ id, channelId, title, status, latestReport, updatedAt }) => ({
          id,
          channelId,
          title,
          status,
          latestReport,
          updatedAt,
        })),
      }
    },
  }))
}
