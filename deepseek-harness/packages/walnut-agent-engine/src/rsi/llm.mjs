import { BlockAssembler } from '@deepseek-ai/dsh-llm'

/**
 * 宽松解析模型返回的 JSON：允许 ```json 包裹、前后夹带解释文字。
 * 解析失败返回 null，调用方一律按“整批丢弃”处理。
 */
export function parseJsonLoose(raw) {
  const cleaned = String(raw ?? '')
    .trim()
    .replace(/^```(?:json)?\s*/i, '')
    .replace(/\s*```$/i, '')
    .trim()
  if (!cleaned) return null
  const start = cleaned.indexOf('{')
  const end = cleaned.lastIndexOf('}')
  if (start < 0 || end <= start) return null
  try {
    return JSON.parse(cleaned.slice(start, end + 1))
  } catch {
    return null
  }
}

export function resolveRsiRoute(route) {
  if (route?.provider && route?.model) return { provider: route.provider, model: route.model }
  return null
}

/**
 * RSI 专用的最小模型调用：一次调用、纯文本入、宽松 JSON 出。
 * 没配置路由或调用失败时返回 null，绝不抛出影响主流程。
 */
export async function callRsiModel(ctx, { route, systemPrompt, userPrompt, maxTokens = 1200, purpose = 'rsi', signal = null }) {
  const resolved = resolveRsiRoute(route)
  if (!resolved) return null
  try {
    const assembler = new BlockAssembler()
    const stream = ctx.llm.stream({
      provider: resolved.provider,
      model: resolved.model,
      messages: [
        { role: 'system', content: [{ type: 'text', text: systemPrompt }] },
        { role: 'user', content: [{ type: 'text', text: userPrompt }] },
      ],
      maxTokens,
      purpose,
      ...(signal ? { signal } : {}),
    })
    for await (const chunk of stream) {
      assembler.push(chunk)
    }
    const text = assembler.blocks()
      .filter((block) => block.type === 'text')
      .map((block) => block.text)
      .join('')
      .trim()
    return text
  } catch {
    return null
  }
}

export async function callRsiModelJson(ctx, options) {
  const text = await callRsiModel(ctx, options)
  if (!text) return null
  return parseJsonLoose(text)
}
