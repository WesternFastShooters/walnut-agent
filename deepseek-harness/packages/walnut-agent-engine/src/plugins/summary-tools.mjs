import { defineTool } from '@deepseek-ai/dsh-tools'
import { EVERYTHING_CHANNEL_ID } from '../store/walnut-store.mjs'

export const name = 'walnut-summary-tools'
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
 * 触发时机 1（显式触发）：用户亲口说“把这个做成摘要 / 更新到某摘要”时，
 * 受理 Agent 直接调用 upsert_summary 写入纯 Markdown 活摘要卡片。
 */
export function apply(ctx, config) {
  const store = config?.store
  if (!store) {
    throw new Error('walnut-summary-tools requires { store }')
  }

  ctx.tools.register(defineTool({
    name: 'upsert_summary',
    description: '当用户明确要求将某件事整理成动态摘要卡片，或更新某张已有摘要卡片时调用。正文使用简洁的纯 Markdown（支持 > 结论块、## 小标题、- 列表、- [ ] 待办）。',
    parameters: {
      id: { type: 'string', description: '可选：更新已有卡片时传入其 ID；新建时省略' },
      title: { type: 'string', description: '精炼的主题标题（4~16字）', required: true },
      content: { type: 'string', description: '完整的纯 Markdown 摘要正文', required: true },
      pinned: { type: 'boolean', description: '可选：是否置顶' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          id: { type: 'string', required: true },
          title: { type: 'string', required: true },
          pinned: { type: 'boolean', required: true },
        },
      },
      render: (_args, value) => textResult(`已保存动态摘要「${value.title}」[${value.id}]。`),
    },
    async execute(args, exec) {
      const callerChannel = resolveCallerChannel(store, exec)
      const existing = (args.id && store.getSummary(args.id)) || store.getSummary(args.title)
      const summary = store.upsertSummary({
        id: existing?.id ?? args.id,
        channelId: existing?.channelId ?? callerChannel.id,
        title: args.title,
        content: args.content,
        pinned: args.pinned,
        updatedBy: 'agent',
      })
      ctx.emit('walnut/summary-updated', {
        action: existing ? 'update' : 'create',
        summary,
      })
      return {
        id: summary.id,
        title: summary.title,
        pinned: summary.pinned,
      }
    },
  }))
}
