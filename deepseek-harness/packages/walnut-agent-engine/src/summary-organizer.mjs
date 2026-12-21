import { BlockAssembler } from '@deepseek-ai/dsh-llm'
import { EVERYTHING_CHANNEL_ID } from './store/walnut-store.mjs'

export const DEFAULT_MAX_CATALOG_TITLES = 30

const MARKDOWN_FORMAT_RULES = [
  'Markdown 正文规范（简洁、适合移动端块级阅读，只使用这 5 种语法）：',
  '- `> 一句话核心结论`（顶部高亮结论块）',
  '- `## 小标题`',
  '- `- 要点条目`',
  '- `- [ ] 未完成待办` / `- [x] 已完成待办`',
  '- 普通短段落',
].join('\n')

const TRIAGE_SYSTEM_PROMPT = [
  '你是个人生活助手的后台「动态摘要轻整理器（步骤 1：标题分流）」。你的工作是根据「已有摘要标题目录（仅标题，不含正文）」与本次新增内容，判断是否值得沉淀或更新为一张摘要卡片。',
  '',
  '严格遵守以下判断标准（宁缺毋滥，防卡片爆炸）：',
  '1. 【ignore（忽略）】：一次性查天气/问答、寒暄、尚未展开的碎念、纯过程废话 → 绝不建卡，直接返回 ignore。',
  '2. 【update（更新已有卡）】：如果新增内容与「已有摘要标题目录」中某张卡片属于同一主题，优先选 update，填入目标 target_id 与本次需要融合的新进展摘要 notes（本步骤不提供旧正文，切勿臆造或省略旧内容，也不要输出 content 字段，系统会在下一步自动调取该卡全文做定向合并）。',
  '3. 【create（新建卡）】：仅当同一个主题展开了多轮讨论、明确表达了偏好/决策/进度（如买凳子拍板、云南旅游计划、租房合同条款、项目定稿）或后台任务交付了值得长期翻看的成果，且目录中没有同主题卡时，才选 create 并直接输出纯 Markdown 正文。',
  '',
  MARKDOWN_FORMAT_RULES,
  '',
  '只输出严格 JSON，不要包裹任何额外说明文字：',
  '- 忽略：{"action":"ignore"}',
  '- 更新已有卡：{"action":"update","target_id":"已有id","title":"可选：沿用或微调标题","notes":"本次新增的事实/决策/待办要点"}',
  '- 新建卡：{"action":"create","title":"4~14字精炼标题","content":"纯Markdown正文"}',
].join('\n')

const MERGE_SYSTEM_PROMPT = [
  '你是个人生活助手的后台「动态摘要轻整理器（步骤 2：单卡定向合并）」。',
  '请将「本次新增进展」精准合并到「目标卡片当前正文」中：',
  '- 淘汰明确被新结论推翻的过时旧结论；',
  '- 务必保留卡片中仍然有效的背景、约束与用户手写的关键条目/待办；',
  '- 不要编造未出现的事实，保持简洁清晰。',
  '',
  MARKDOWN_FORMAT_RULES,
  '',
  '只输出严格 JSON，不要包裹任何额外说明文字：',
  '{"title":"4~14字精炼标题（通常沿用原标题）","content":"合并后的完整纯Markdown正文"}',
].join('\n')

function parseOrganizerJson(raw) {
  const cleaned = String(raw ?? '')
    .trim()
    .replace(/^```(?:json)?\s*/i, '')
    .replace(/\s*```$/i, '')
    .trim()
  const start = cleaned.indexOf('{')
  const end = cleaned.lastIndexOf('}')
  if (start < 0 || end <= start) return null
  try {
    return JSON.parse(cleaned.slice(start, end + 1))
  } catch {
    return null
  }
}

function formatTitleCatalog(catalog) {
  if (!catalog.items.length) return '（暂无已有摘要）'
  const lines = catalog.items.map(
    (s) => `- [${s.id}] ${s.pinned ? '📌 ' : ''}${s.title}`,
  )
  if (catalog.omittedCount > 0) {
    lines.push(`（另有 ${catalog.omittedCount} 张更早摘要未在此列出）`)
  }
  return lines.join('\n')
}

/**
 * 核桃 Agent（Walnut Agent）无状态动态摘要轻整理器（两步可扩展架构）：
 * - Step 1（纯标题分流）：仅传入置顶 + Top-N 活跃标题目录（绝不塞全量正文），上下文 O(1) 有界；
 * - Step 2（单卡定向合并）：仅在 Step 1 选 update 时，按 target_id 单独读取该卡正文做一次轻合并；
 * - 3 种触发入口：
 *   1) 显式触发（用户亲口说记成摘要 / 手动建改）；
 *   2) 后台 Worker 交付 ready 成果时；
 *   3) 频道新聊满 minNewMessages 条消息或滑窗切窗时攒批判断。
 */
export class WalnutSummaryOrganizer {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.minNewMessages = Math.max(2, Number(options.minNewMessages ?? 4))
    this.maxCatalogTitles = Math.max(1, Math.trunc(Number(options.maxCatalogTitles ?? DEFAULT_MAX_CATALOG_TITLES)))
    this.route = options.route ?? options.agentOptions ?? null
    this.inFlightChannels = new Set()
    this.unsubscribes = []
  }

  attachAutoListeners() {
    // 触发时机 2：后台 Worker 交付 ready 成果时自动触发轻整理
    const offTask = this.ctx.on('walnut/task-updated', ({ task }) => {
      if (!task || task.status !== 'ready') return
      void this.organizeFromTaskReady(task).catch(() => {})
    })
    this.unsubscribes.push(offTask)
  }

  dispose() {
    for (const off of this.unsubscribes.splice(0)) {
      try { off() } catch {}
    }
  }

  #resolveRoute() {
    if (this.route?.provider && this.route?.model) {
      return { provider: this.route.provider, model: this.route.model }
    }
    return null
  }

  async #callLightweightModel(systemPrompt, userPrompt) {
    const route = this.#resolveRoute()
    if (!route) return { ok: false, reason: 'no_route', data: null }

    const assembler = new BlockAssembler()
    try {
      const stream = this.ctx.llm.stream({
        provider: route.provider,
        model: route.model,
        messages: [
          { role: 'system', content: [{ type: 'text', text: systemPrompt }] },
          { role: 'user', content: [{ type: 'text', text: userPrompt }] },
        ],
        maxTokens: 1200,
        purpose: 'summary-organizer',
      })
      for await (const chunk of stream) {
        assembler.push(chunk)
      }
    } catch (err) {
      return { ok: false, reason: 'error', error: err, data: null }
    }

    const finish = assembler.finish
    if (finish?.kind === 'error' || finish?.kind === 'aborted') {
      return {
        ok: false,
        reason: finish.kind,
        error: finish.failure ?? new Error(`summary-organizer llm finished with ${finish.kind}`),
        data: null,
      }
    }

    const text = assembler.blocks()
      .filter((b) => b.type === 'text')
      .map((b) => b.text)
      .join('')
      .trim()
    const parsed = parseOrganizerJson(text)
    if (!parsed) {
      return {
        ok: false,
        reason: 'invalid_json',
        error: new Error('summary-organizer returned invalid JSON'),
        data: null,
      }
    }
    return { ok: true, data: parsed }
  }

  async #mergeIntoTarget(existing, sourceBlock, triage) {
    const notes = String(triage?.notes ?? triage?.reason ?? '').trim()
    const mergePrompt = [
      '## 目标卡片信息',
      `- ID：${existing.id}`,
      `- 当前标题：${existing.title}`,
      ...(triage?.title && String(triage.title).trim() !== existing.title
        ? [`- 建议标题：${String(triage.title).trim()}`]
        : []),
      '',
      '## 目标卡片当前正文',
      existing.content || '（暂无正文）',
      '',
      ...(notes ? ['## 分流要点备注', notes, ''] : []),
      '## 本次新增内容',
      sourceBlock,
    ].join('\n')

    return this.#callLightweightModel(MERGE_SYSTEM_PROMPT, mergePrompt)
  }

  async #applyTwoStepDecision(triage, channelId, sourceBlock) {
    if (!triage || triage.action === 'ignore' || triage.action === 'noop') {
      return { action: 'ignore', summary: null }
    }

    if (triage.action === 'update') {
      const targetKey = String(triage.target_id ?? '').trim()
      const triageTitle = String(triage.title ?? '').trim()
      const existing = (targetKey && this.store.getSummary(targetKey))
        || (triageTitle && this.store.getSummary(triageTitle))

      if (existing) {
        const directContent = String(triage.content ?? '').trim()
        let nextTitle = triageTitle || existing.title
        let nextContent = directContent

        // Step 2: 仅当 Step 1 未直接返回合并正文（标准两步流）或明确要求合并时，单独加载该卡正文发起合并
        if (!nextContent || triage.needs_merge === true) {
          const mergedRes = await this.#mergeIntoTarget(existing, sourceBlock, triage)
          if (!mergedRes.ok) {
            return { action: 'error', reason: mergedRes.reason, summary: null }
          }
          const merged = mergedRes.data
          nextTitle = String(merged?.title ?? nextTitle).trim() || existing.title
          nextContent = String(merged?.content ?? '').trim()
        }

        if (!nextContent) {
          return { action: 'ignore', summary: null }
        }

        const updated = this.store.upsertSummary({
          id: existing.id,
          channelId: existing.channelId,
          title: nextTitle,
          content: nextContent,
          pinned: existing.pinned,
          updatedBy: 'agent',
        })
        this.ctx.emit('walnut/summary-updated', { action: 'update', summary: updated })
        return { action: 'update', summary: updated }
      }
    }

    // create（或 update 目标不存在但携带了完整 title+content 的降级）
    const title = String(triage.title ?? '').trim()
    const content = String(triage.content ?? '').trim()
    if (!title || !content) {
      return { action: 'ignore', summary: null }
    }

    const created = this.store.upsertSummary({
      channelId,
      title,
      content,
      pinned: false,
      updatedBy: 'agent',
    })
    this.ctx.emit('walnut/summary-updated', { action: 'create', summary: created })
    return { action: 'create', summary: created }
  }

  /**
   * 触发时机 3：频道新消息攒满门槛（或滑窗强制触发）后，两步判断是否沉淀/更新摘要。
   */
  async maybeOrganizeChannel(channelId = EVERYTHING_CHANNEL_ID, { force = false } = {}) {
    if (this.inFlightChannels.has(channelId)) {
      return { action: 'busy', summary: null }
    }

    const cursor = this.store.getSummaryCursor(channelId)
    const fresh = this.store.listMessagesAfter(channelId, cursor, { limit: 30 })
    if (!force && fresh.length < this.minNewMessages) {
      return { action: 'skipped_threshold', count: fresh.length, summary: null }
    }
    if (fresh.length === 0) {
      return { action: 'empty', summary: null }
    }

    this.inFlightChannels.add(channelId)
    try {
      // Step 1: 仅加载置顶 + Top-N 活跃标题（绝不加载任何旧卡片正文）
      const catalog = this.store.listSummaryCatalog({ maxActive: this.maxCatalogTitles })
      const catalogText = formatTitleCatalog(catalog)
      const transcript = fresh
        .map((m) => `[#${m.id} | ${m.role}] ${m.content}`)
        .join('\n')

      const triagePrompt = [
        `## 来源频道：${channelId}`,
        '',
        '## 已有摘要标题目录（仅标题，不含正文）',
        catalogText,
        '',
        '## 本次新增对话',
        transcript,
      ].join('\n')

      const triageRes = await this.#callLightweightModel(TRIAGE_SYSTEM_PROMPT, triagePrompt)
      if (!triageRes.ok) {
        // 模型调用失败（断网/报错/中止）绝不推进游标，保留留待下次重试
        return { action: 'error', reason: triageRes.reason, summary: null }
      }
      const decision = await this.#applyTwoStepDecision(triageRes.data, channelId, transcript)
      if (decision.action !== 'error') {
        // 仅在模型正常返回 ignore/noop 或成功完成创建/更新后才推进游标
        this.store.setSummaryCursor(channelId, fresh[fresh.length - 1].id)
      }
      return decision
    } finally {
      this.inFlightChannels.delete(channelId)
    }
  }

  /**
   * 触发时机 2：后台 Worker 交付 ready 成果后，两步自动沉淀或合并进摘要卡。
   */
  async organizeFromTaskReady(task) {
    const catalog = this.store.listSummaryCatalog({ maxActive: this.maxCatalogTitles })
    const catalogText = formatTitleCatalog(catalog)

    const reports = this.store.listTaskReports(task.id, { limit: 5 })
    const lastReport = reports[reports.length - 1]
    const taskBlock = [
      `## 来源：后台任务已完成（频道：${task.channelId}）`,
      `- 任务标题：${task.title}`,
      `- 原始诉求：${task.originMessage || task.brief}`,
      `- 交付结论：${task.latestReport}`,
      ...(lastReport?.summary ? [`- 详细成果：\n${lastReport.summary}`] : []),
    ].join('\n')

    const triagePrompt = [
      taskBlock,
      '',
      '## 已有摘要标题目录（仅标题，不含正文）',
      catalogText,
    ].join('\n')

    const triageRes = await this.#callLightweightModel(TRIAGE_SYSTEM_PROMPT, triagePrompt)
    if (!triageRes.ok) {
      return { action: 'error', reason: triageRes.reason, summary: null }
    }
    return await this.#applyTwoStepDecision(triageRes.data, task.channelId, taskBlock)
  }

  /**
   * 触发时机 3：事件监听（听你所听 / 短信 / 通知）日常旁听攒满后，静默沉淀或合并进活摘要。
   */
  async organizeFromEvents(events, channelId = EVERYTHING_CHANNEL_ID) {
    if (!Array.isArray(events) || events.length === 0) return { action: 'ignore', reason: 'empty' }
    const catalog = this.store.listSummaryCatalog({ maxActive: this.maxCatalogTitles })
    const catalogText = formatTitleCatalog(catalog)

    const lines = events.map((ev) => {
      if (ev.kind === 'ambient_speech') {
        const who = ev.speaker === 'user'
          ? '用户'
          : ev.speaker === 'known'
            ? (ev.speakerLabel
                ? (ev.speakerNote ? `${ev.speakerLabel}（${ev.speakerNote}）` : ev.speakerLabel)
                : '熟人')
            : ev.speaker === 'other'
              ? (ev.speakerLabel && /^[A-Z]$/.test(ev.speakerLabel) ? `旁人${ev.speakerLabel}` : '对方/旁人')
              : '环境人声'
        return `[听觉·${who}] ${ev.text}`
      }
      if (ev.kind === 'sms') return `[短信·${ev.sender || '未知'}] ${ev.body}`
      if (ev.kind === 'notification') return `[通知·${ev.appName || ev.packageName}] ${ev.title ? `${ev.title}：` : ''}${ev.text}`
      return `[事件] ${ev.text || ev.body || ''}`
    })
    const eventsBlock = [
      `## 来源：外部事件旁听汇总（频道：${channelId}）`,
      ...lines,
    ].join('\n')

    const triagePrompt = [
      eventsBlock,
      '',
      '## 已有摘要标题目录（仅标题，不含正文）',
      catalogText,
    ].join('\n')

    const triageRes = await this.#callLightweightModel(TRIAGE_SYSTEM_PROMPT, triagePrompt)
    if (!triageRes.ok) {
      return { action: 'error', reason: triageRes.reason, summary: null }
    }
    return await this.#applyTwoStepDecision(triageRes.data, channelId, eventsBlock)
  }
}
