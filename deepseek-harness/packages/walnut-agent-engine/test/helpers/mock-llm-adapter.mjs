import { LlmAdapter } from '@deepseek-ai/dsh-llm'

/**
 * Test-only mock LLM adapter isolated under `test/helpers/` (never shipped in production runtime).
 */
export class TestMockLlmAdapter extends LlmAdapter {
  async resolveModel(provider, model) {
    return {
      provider,
      id: model,
      name: model,
      context: { contextWindow: 128_000 },
      defaultMaxTokens: 32_000,
    }
  }

  async *stream(options) {
    const yieldText = function* (text) {
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, text }
      yield { type: 'block-end', index: 0, block: { type: 'text', text } }
      yield { type: 'usage', usage: { inputTokens: 120, outputTokens: 40 } }
      yield { type: 'finish', reason: { kind: 'stop' } }
    }

    const yieldTool = function* (id, name, argsObj) {
      const raw = JSON.stringify(argsObj)
      yield { type: 'block-start', index: 0, blockType: 'tool-call' }
      yield { type: 'tool-call-delta', index: 0, id, name, argumentsDelta: raw }
      yield { type: 'block-end', index: 0, block: { type: 'tool-call', id, name, arguments: raw } }
      yield { type: 'usage', usage: { inputTokens: 140, outputTokens: 35 } }
      yield { type: 'finish', reason: { kind: 'tool-calls' } }
    }

    // 0. RSI requests in test mock mode consume zero quota
    const purpose = String(options.purpose ?? '')
    if (purpose === 'rsi' || purpose.startsWith('rsi-')) {
      const text = '{}'
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, text }
      yield { type: 'block-end', index: 0, block: { type: 'text', text } }
      yield { type: 'usage', usage: { inputTokens: 0, outputTokens: 0 } }
      yield { type: 'finish', reason: { kind: 'stop' } }
      return
    }

    // 1. Summary organizer response
    if (options.purpose === 'summary-organizer') {
      const all = options.messages.map((m) => m.content.map((b) => b.text).join('')).join('\n')
      if (all.includes('## 目标卡片当前正文')) {
        const titleMatch = all.match(/- 当前标题：(.+)/)
        const existingTitle = titleMatch ? titleMatch[1].trim() : '动态摘要'
        yield* yieldText(JSON.stringify({
          title: existingTitle,
          content: `> 已由后台轻整理器合并更新（测试桩）。\n\n## 核心要点\n- 已融合最新进展与原有记录\n- [ ] 待进一步确认细节`,
        }))
        return
      }
      if (all.includes('云南') || all.includes('凳子') || all.includes('评审')) {
        const title = all.includes('云南') ? '云南旅游计划' : all.includes('凳子') ? '买凳子决策' : '产品评审要点'
        yield* yieldText(JSON.stringify({
          action: 'create',
          title,
          content: `> 已由后台轻整理器自动沉淀（测试桩）。\n\n## 核心要点\n- 基于近期多轮对话整理\n- [ ] 待进一步确认细节`,
        }))
        return
      }
      yield* yieldText(JSON.stringify({ action: 'ignore' }))
      return
    }

    // 2. Temporary subagent session
    const isSubagent = String(options.sessionId ?? '').startsWith('walnut-sub-')
    if (isSubagent) {
      const lastUser = [...options.messages].reverse().find((m) => m.role === 'user')
      const goalText = lastUser?.content?.map((b) => b.text).join('') ?? ''
      yield* yieldText(`子任务已完成（测试桩）：${goalText.slice(0, 80)}`)
      return
    }

    // 3. Background Worker session
    const isWorker = String(options.sessionId ?? '').startsWith('walnut-task-')
    if (isWorker) {
      const toolResults = options.messages.filter((m) => m.role === 'tool').length
      const userAll = options.messages
        .filter((m) => m.role === 'user')
        .map((m) => m.content.map((b) => b.text).join(''))
        .join('\n')

      // 3a. 用户操作卡闭环测试场景（仅由测试消息中的 [E2E_USER_STEP] 标记触发）
      if (userAll.includes('[E2E_USER_STEP]')) {
        if (userAll.includes('[用户补充/回答]')) {
          const cardMatch = JSON.stringify(options.messages).match(/conn-\d+-\d+/)
          if (toolResults <= 2) {
            yield* yieldTool(`mock_confirm_${Date.now()}`, 'app_confirm_user_step', {
              card_id: cardMatch ? cardMatch[0] : 'conn-missing',
            })
            return
          }
          if (toolResults === 3) {
            yield* yieldTool(`mock_rep_${Date.now()}`, 'task_report', {
              state: 'ready',
              message: '复查通过，配置已生效，继续完成原任务。',
            })
            return
          }
          yield* yieldText('任务已汇报。')
          return
        }
        if (toolResults === 0) {
          yield* yieldTool(`mock_ask_${Date.now()}`, 'app_request_user_step', {
            app_id: 'demo-drive',
            purpose: '需要连上你的 Google Drive 才能查看文件',
            instruction: '1. 打开 Google Cloud 控制台\n2. 创建 OAuth 客户端并下载密钥',
            url: 'https://console.example.com/apis/credentials',
          })
          return
        }
        if (toolResults === 1) {
          yield* yieldTool(`mock_rep_${Date.now()}`, 'task_report', {
            state: 'needs_input',
            message: '需要你按卡片里的步骤配一下 Google Drive。',
            question: '配好后回我一句“好了”就行。',
          })
          return
        }
        yield* yieldText('已等待用户处理。')
        return
      }
      if (toolResults === 0 && !userAll.includes('[用户补充/回答]')) {
        yield* yieldTool(`mock_rep_${Date.now()}`, 'task_report', {
          state: 'ready',
          message: '后台 Worker 已完成测试执行。',
          summary: '这是通过后台独立 Worker 会话跑完并直推 Todo 的端到端链路验证。',
        })
        return
      }
      if (userAll.includes('[用户补充/回答]') && toolResults <= 1) {
        yield* yieldTool(`mock_rep_${Date.now()}`, 'task_report', {
          state: 'ready',
          message: '收到你在 Todo 的补充，已按新要求更新完成。',
        })
        return
      }
      yield* yieldText('任务已汇报。')
      return
    }

    // 4. Reception agent session
    const hasToolResult = options.messages.some((m) => m.role === 'tool')
    const lastUser = [...options.messages].reverse().find((m) => m.role === 'user')
    const rawUserText = lastUser?.content?.map((b) => b.type === 'image' ? `[图片: ${b.attachment?.name || 'image'}]` : (b.text ?? '')).join('') ?? ''
    const userText = rawUserText.replace(/\n*<walnut-live-context>[\s\S]*?<\/walnut-live-context>\s*$/g, '').trim()

    if (!hasToolResult && /后台|调研|帮我查|整理一份/.test(userText)) {
      yield* yieldTool(`mock_disp_${Date.now()}`, 'task_dispatch', {
        title: userText.replace(/^帮我/, '').slice(0, 14) || '后台任务',
        origin_message: userText,
        brief: '用户通过聊天派发的后台任务',
      })
      return
    }
    if (hasToolResult) {
      yield* yieldText('好，已派给后台 Worker 处理，好了直接去右上角 Todo 亮灯提醒你验收。')
      return
    }

    yield* yieldText(`已由本地运行时收到并落盘：「${userText}」。`)
  }
}

export function withMockLlmServerOptions(overrides = {}) {
  const agentOptions = overrides.agentOptions ?? { provider: 'test-mock', model: 'test-mock' }
  const workerAgentOptions = overrides.workerAgentOptions ?? agentOptions
  const allowUnauthenticated =
    overrides.allowUnauthenticated === undefined && overrides.apiToken === undefined
      ? { allowUnauthenticated: true }
      : {}
  return {
    agentOptions,
    workerAgentOptions,
    llmAdapter: overrides.llmAdapter ?? new TestMockLlmAdapter(),
    ...allowUnauthenticated,
    ...overrides,
  }
}
