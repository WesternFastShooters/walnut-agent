import { BasicCompactionEngine } from '@deepseek-ai/dsh-compaction-basic'
import { BlockAssembler, LlmError, contentHasImage } from '@deepseek-ai/dsh-llm'

/**
 * 个人助手专用的 DSH 自动压缩指令（替代默认面向编程助手的提示词）。
 * 作为最后一条 user 消息追加在原会话前缀后发送，复用 Provider 的 KV Cache。
 */
export const WALNUT_COMPACTION_INSTRUCTION = [
  '你现在是个人生活助手的上下文压缩引擎。请将上方历史对话浓缩为一份结构化检查点，让后续轮次在无缝衔接的同时不丢失关键事实、偏好与未完成事项。',
  '',
  '请严格按以下 Markdown 章节顺序输出，使用简短要点而非长段散文；无内容的章节写「（无）」，不要省略章节：',
  '',
  '## 用户目标与背景',
  '- [用户正在推进的核心事项、诉求与目标变化；关键原话可摘录]',
  '',
  '## 偏好、规矩与纠正',
  '- [用户明确表达的风格要求、长期规矩，以及对助手的每一次纠正]',
  '',
  '## 已完成事项与结论',
  '- [已经敲定的决定、给出的关键答案、派发或完成的后台任务与具体结果]',
  '',
  '## 重要事实与细节',
  '- [后续可能需要引用的准确人名、时间、金额、路径、频道、摘要标题等]',
  '',
  '## 未完成与待跟进',
  '- [还没做完的事、正在跑的后台任务、约定好要跟进的承诺或待确认问题]',
  '',
  '## 当前焦点与下一步',
  '- [压缩前正在讨论的焦点与紧接着要做的下一步]',
  '',
  '规则：',
  '- 使用用户对话所用的语言（默认中文），保留准确数字、日期、专有名词与原话要点。',
  '- 只记录结论与事实，不记录寒暄，不提及“压缩”或本指令本身。',
  '- 不要调用任何工具，只输出检查点正文。',
  '- 如果上文已包含 <compacted-summary> 旧检查点，请保留仍有效的内容、剔除过时项，并与最新进展合并成一份统一检查点。',
].join('\n')

function headroomFor(windowTokens, reservedOutputTokens) {
  const usable = Math.max(0, windowTokens - reservedOutputTokens)
  return Math.min(65_536, Math.max(8_192, Math.floor(usable / 4)))
}

function summaryCap(headroomTokens, reservedOutputTokens) {
  const maxByHeadroom = Math.max(1_024, Math.floor(headroomTokens / 2))
  return reservedOutputTokens > 0 ? Math.min(reservedOutputTokens, maxByHeadroom) : maxByHeadroom
}

function sameRoute(a, b) {
  return a.provider === b.provider && a.model === b.model
}

function targetOf(agent) {
  const routed = agent.session.requestHeader()?.config
  if (routed?.provider && routed?.model) {
    return { provider: routed.provider, model: routed.model }
  }
  const o = agent.options
  return o?.provider && o?.model ? { provider: o.provider, model: o.model } : undefined
}

/**
 * 核桃 Agent（Walnut Agent）上下文自动压缩引擎：
 * 复用 DSH 原生 BasicCompactionEngine 的全部触发/检查点/溢出重试逻辑，
 * 仅做两处适配：
 * 1. 按模型实际窗口动态计算预留空间（修复 128k 模型默认 30k 就过早压缩的问题）；
 * 2. 压缩提示词改为个人助手语义。
 */
export class WalnutCompactionEngine extends BasicCompactionEngine {
  async tuneRoute(agent, signal) {
    const target = targetOf(agent)
    if (!target) return
    const info = await this.ctx.llm.resolveModelInfo(target.provider, target.model, signal)
    const contextWindow = info?.context?.contextWindow
    if (!Number.isInteger(contextWindow) || contextWindow <= 0) return

    const reserved = agent.session.requestHeader()?.config.maxTokens ?? info.defaultMaxTokens ?? 0
    const headroomTokens = headroomFor(contextWindow, reserved)
    const maxTokens = summaryCap(headroomTokens, reserved)

    const current = this.config.modelPolicies.find((p) => sameRoute(p, target))
    if (current && current.headroomTokens === headroomTokens && current.maxTokens === maxTokens) {
      return
    }
    const policy = Object.freeze({ ...current, ...target, headroomTokens, maxTokens })
    this.config = Object.freeze({
      ...this.config,
      modelPolicies: Object.freeze([
        ...this.config.modelPolicies.filter((p) => !sameRoute(p, target)),
        policy,
      ]),
    })
  }

  async safeTune(agent, signal) {
    try {
      await this.tuneRoute(agent, signal)
    } catch (err) {
      if (!signal?.aborted) {
        this.ctx.logger?.warn?.(`walnut-compaction: 无法按模型动态调整压缩线: ${err?.message ?? err}`)
      }
    }
  }

  async compactIfNeeded(agent, trigger, signal) {
    await this.safeTune(agent, signal)
    return super.compactIfNeeded(agent, trigger, signal)
  }

  async summarize(input, agent, signal) {
    await this.safeTune(agent, signal)
    const target = targetOf(agent)
    const policy = target ? this.config.modelPolicies.find((p) => sameRoute(p, target)) : undefined
    const configuredProvider = policy?.summarizationProvider || this.config.summarizationProvider
    const configuredModel = policy?.summarizationModel || this.config.summarizationModel
    const route = configuredProvider && configuredModel
      ? { provider: configuredProvider, model: configuredModel }
      : target
    if (!route) {
      throw new Error('no provider/model available for summarization')
    }

    const maxTokens = policy?.maxTokens ?? this.config.maxTokens
    const assembler = new BlockAssembler()
    const options = {
      provider: route.provider,
      model: route.model,
      messages: [
        ...input.messages,
        {
          role: 'user',
          content: [{ type: 'text', text: WALNUT_COMPACTION_INSTRUCTION }],
        },
      ],
      toolHistory: agent.session.toolHistory(),
      ...(input.tools === undefined ? {} : { tools: [...input.tools] }),
      maxTokens,
      sessionId: agent.session.id,
      purpose: 'compaction',
      ...(signal === undefined ? {} : { signal }),
    }

    for await (const chunk of this.ctx.llm.stream(options)) {
      assembler.push(chunk)
    }

    const finish = assembler.finish
    if (finish?.kind === 'error' || finish?.kind === 'aborted') {
      throw LlmError.fromFailure(finish.failure)
    }
    if (finish?.kind === 'max-tokens') {
      const error = new Error('summarization truncated at the token cap')
      error.code = 'MAX_TOKENS'
      throw error
    }

    const rawOutput = assembler.blocks()
    if (contentHasImage(rawOutput)) {
      throw new LlmError('compaction summary cannot contain image output', 'UNSUPPORTED_CONTENT')
    }
    const summary = rawOutput.filter((b) => b.type === 'text')
    if (!summary.some((b) => b.text.trim().length > 0)) {
      throw new Error('summarization produced no text summary content')
    }

    return {
      summary,
      rawOutput,
      llmStreamCall: true,
      provider: route.provider,
      model: route.model,
      ...(maxTokens === undefined ? {} : { maxTokens }),
      ...(assembler.usage === undefined ? {} : { usage: assembler.usage }),
    }
  }
}

export default WalnutCompactionEngine
