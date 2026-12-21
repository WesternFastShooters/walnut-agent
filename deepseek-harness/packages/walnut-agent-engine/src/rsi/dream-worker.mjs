import { existsSync, mkdirSync, readFileSync, readdirSync, renameSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

import { callRsiModelJson } from './llm.mjs'
import {
  accumulateEvidence,
  classifyMemoryKind,
  clampStateTtl,
  DEFAULT_STATE_TTL_MS,
  frontdeskSkillFolderName,
  groupAppLessons,
  isLearnedSkillFileName,
  isSameEvidence,
  MAX_STATE_TTL_MS,
  mergeAppLessons,
  promotedKind,
  renderFrontdeskSkillMarkdown,
  renderSkillMarkdown,
  sanitizeText,
  shouldArchiveSkill,
  shouldPromoteToLongTerm,
  skillFolderName,
  transitionSkillStatus,
  TRIAL_SKILL_NOTICE,
  validateConflictIds,
  validateDreamOps,
  validateFrontdeskSkillOutput,
  validateRapportOutput,
} from './rules.mjs'
import { DISPATCH_NOTE_KEY, PROACTIVE_POLICY_KEY } from './conversation-coach.mjs'
import { computeProactivePolicy, PROACTIVE_IGNORE_AFTER_MS } from './rules.mjs'

export const DREAM_PHASES = [
  'snapshot',
  'conversations',
  'memory',
  'rapport',
  'life-threads',
  'skills',
  'frontdesk-skills',
  'playbook',
  'app-notes',
  'proactive',
  'verify',
  'commit',
]

const COMPLAINT_TAG_SKILLS = {
  too_abstract: {
    name: '先打比方再讲概念',
    when: '讲解任何他不熟悉的知识/概念时（他之前不止一次说过听不懂、太抽象）',
    do: '1. 先问自己：他生活里哪个东西跟它最像？\n2. 用那个东西打比方讲清「它干嘛用」\n3. 再一步步引到正式说法，每步只加一个新词\n4. 最后用一句话问他懂没懂',
    avoid: '一上来给定义、连续拋术语、用他没学过的知识解释新知识',
  },
  jargon: {
    name: '术语必须配大白话',
    when: '回答里不得不出现专业名词时',
    do: '每个术语后面紧跟括号里的大白话；能不用就不用',
    avoid: '掉书袋、引经据典、说教',
  },
  too_long: {
    name: '一句结论加三条要点',
    when: '任何普通问答',
    do: '先一句话结论，再最多 3 条要点；他要细节再展开',
    avoid: '铺垫背景、重复问题、大段长文',
  },
  want_visual: {
    name: '结构类内容画出来',
    when: '讲流程、层级、对比、因果关系、公式推导时',
    do: '用 ```mermaid 画流程/关系图，或用 ```html 做一个能点的小演示；图下面只配一句话说明',
    avoid: '纯文字硬描述空间结构',
  },
  want_example: {
    name: '抽象点配具体例子',
    when: '讲任何规则、原理、结论时',
    do: '每个抽象点配一个他生活里的具体例子',
    avoid: '只讲道理不举例',
  },
  tone: {
    name: '像熟人一样聊',
    when: '所有对话',
    do: '语气轻松、直接，像熟人聊天',
    avoid: '打官腔、说教、客套话',
  },
}

const FRONTDESK_SKILL_SYSTEM_PROMPT = [
  '你是个人生活助手的「做梦 Worker」前台技能整理步骤。',
  '任务：把白天用户对「讲法」的吐槽/认可、对「受理派活」的意见，整理成可复用的前台表达类技能和一段受理分寸规则。',
  '',
  '要求：',
  '1. 只输出严格 JSON：{"skills":[{"name":"4~14字","when":"什么时候用","do":"怎么讲（具体步骤）","avoid":"别这样","example":"聊僵了→聊顺了的对照"}],"dispatch_playbook":"若干条受理分寸规则，每条一行"}',
  '2. 技能只管「怎么跟这个人讲/怎么呈现/怎么受理」，绝不写手机操作步骤。',
  '3. 已有同类技能时沿用它的 name 做迭代修订，而不是再建一个。',
  '4. 没有值得沉淀的就返回 {"skills":[],"dispatch_playbook":""}。',
  '5. 不写任何隐私（姓名、电话、地址）。',
].join('\n')

const MEMORY_SYSTEM_PROMPT = [
  '你是个人生活助手的「做梦 Worker」记忆整合步骤。夜里把草稿洗进正式记忆。',
  '',
  '规则（必须遵守）：',
  '1. 只输出严格 JSON，不要解释、不要代码块。',
  '2. 一次性要求只能记成短期状态（kind="state" 并给 ttl_days），不能升级成长期偏好。',
  '3. 长期偏好/事实必须已经有 ≥3 次证据、且跨 ≥2 天；证据不足的请先写成 state。',
  '4. 合并同义条目时用 merge，把 ids 列全，text 给合并后的最终文本。',
  '5. 明显过期或与用户最新说法冲突的用 archive，不要直接删。',
  '6. 没有该动的就返回 {"ops":[]}。',
  '',
  '输出结构：',
  '{"ops":[{"action":"add|update|merge|archive|keep","id":1,"ids":[1,2],"text":"最终文本","kind":"preference|fact|state","ttl_days":3,"reason":"一句话理由"}]}',
].join('\n')

const VERIFY_SYSTEM_PROMPT = [
  '你是个人生活助手的「做梦 Worker」离线验收步骤。',
  '任务：检查本次夜里新写入的记忆与技能，是否跟用户最近明确说过的话冲突。',
  '只输出严格 JSON：{"conflicting_ids":[数字...]}。没有冲突就返回 {"conflicting_ids":[]}。',
  '只允许从「候选 id 列表」里选，不要编造 id。',
].join('\n')

const RAPPORT_SYSTEM_PROMPT = [
  '你是个人生活助手的「做梦 Worker」相处磨合步骤。',
  'Walnut 是陪伴眼前这个具体用户的个人生活助手——终极目标是看人下菜：摸清他的认知储备、说话习惯和隐性情绪需求，用他已经懂的东西去嫁接新知识，在解决问题的同时给对情绪价值，让每次聊天都轻松、开心、醍醐灌顶。',
  '',
  '任务：像旁观者一样阅读「近期真实对话」和「旧的相处笔记」，体察：',
  '- 这是一个什么样的人？他熟悉什么领域/参照物、哪些讲法会让他听不懂或觉得累？',
  '- 今天哪几句明显把他聊僵了/聊烦了（哪怕他没明说），哪几句让他明显舒服或秒懂？',
  '- 他需要什么样的情绪价值、节奏和相处方式？',
  '',
  '要求：',
  '1. 只输出严格 JSON，不要解释、不要代码块：{"changed":true|false,"body":"更新后的自由相处笔记"}。',
  '2. 笔记是完全开放的自由文本（总长不超过 450 字），可包含对他的理解 + 2~3 条极短的「聊僵了 → 聊顺了」真实对照片段。',
  '3. 绝不推翻「用户亲口定下的要求」；如果今天对话太少或没有新体悟，返回 {"changed":false,"body":""}。',
  '4. 绝不写具体隐私（手机号、邮箱、身份证、真实姓名、详细地址）。',
].join('\n')

function formatMemoryLine(memory) {
  const evidence = memory.evidenceCount > 0 ? `证据${memory.evidenceCount}` : '证据0'
  const expiry = memory.expiresAt ? `到期${new Date(memory.expiresAt).toISOString().slice(0, 10)}` : '长期'
  const source = memory.source === 'user' ? '用户亲口' : '学习'
  return `- [#${memory.id}] (${memory.kind}/${evidence}/${expiry}/${source}) ${memory.content}`
}

/**
 * 做梦 Worker（夜间慢循环）：快照 → 记忆整合 → 技能整理 → App 注意事项 → 离线验收 → 提交。
 * 每个阶段都把断点写进 rsi_runs.phase，被打断后从断点续跑。
 * 只有这里能写正式库。
 */
export class WalnutDreamWorker {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.route = options.route ?? options.agentOptions ?? null
    this.skillsRoot = options.skillsRoot ?? null
    this.dryRun = options.dryRun === true
    this.maxTokens = Math.max(600, Number(options.maxTokens ?? 1600))
    this.stateTtlMs = clampStateTtl(options.stateTtlMs ?? DEFAULT_STATE_TTL_MS)
    this.log = typeof options.log === 'function' ? options.log : () => {}
    this.reviewWorker = options.reviewWorker ?? null
  }

  /**
   * 纯聊天补复盘：白天没触发复盘的频道（没有明确纠偏/认可），夜里统一从游标处补跑一遍，
   * 产出的记忆 / 生活主线 / 表达技能 / 受理教训草稿在本次做梦的后续阶段直接消化。
   */
  async #phaseConversations(runId, signal) {
    if (!this.reviewWorker || typeof this.reviewWorker.reviewConversation !== 'function') return
    for (const channel of this.store.listChannels()) {
      this.#assertNotAborted(signal)
      try {
        await this.reviewWorker.reviewConversation(channel.id)
      } catch {}
    }
  }

  #assertNotAborted(signal) {
    if (signal?.aborted) {
      const err = new Error('dream-aborted')
      err.name = 'AbortError'
      throw err
    }
  }

  #restoreCollected(runId) {
    const saved = this.store.getRsiRun(runId)?.notes?.collected ?? {}
    return {
      memoryIds: Array.isArray(saved.memoryIds) ? [...saved.memoryIds] : [],
      skillNames: Array.isArray(saved.skillNames) ? [...saved.skillNames] : [],
      appNames: Array.isArray(saved.appNames) ? [...saved.appNames] : [],
      draftIds: Array.isArray(saved.draftIds) ? [...saved.draftIds] : [],
      retainedDraftIds: Array.isArray(saved.retainedDraftIds) ? [...saved.retainedDraftIds] : [],
      reverted: Array.isArray(saved.reverted) ? [...saved.reverted] : [],
      rapportUpdated: saved.rapportUpdated === true,
      memorySkippedReason: typeof saved.memorySkippedReason === 'string' ? saved.memorySkippedReason : null,
      lifeThreadIds: Array.isArray(saved.lifeThreadIds) ? [...saved.lifeThreadIds] : [],
      frontdeskSkills: Array.isArray(saved.frontdeskSkills) ? [...saved.frontdeskSkills] : [],
      playbookUpdated: saved.playbookUpdated === true,
      proactivePolicy: saved.proactivePolicy ?? null,
    }
  }

  #snapshotCollected(collected) {
    return {
      memoryIds: [...new Set(collected.memoryIds)],
      skillNames: [...new Set(collected.skillNames)],
      appNames: [...new Set(collected.appNames)],
      draftIds: [...new Set(collected.draftIds)],
      retainedDraftIds: [...new Set(collected.retainedDraftIds ?? [])],
      reverted: [...new Set(collected.reverted)],
      rapportUpdated: collected.rapportUpdated === true,
      ...(collected.memorySkippedReason ? { memorySkippedReason: collected.memorySkippedReason } : {}),
      lifeThreadIds: [...new Set(collected.lifeThreadIds ?? [])],
      frontdeskSkills: [...new Set(collected.frontdeskSkills ?? [])],
      playbookUpdated: collected.playbookUpdated === true,
      proactivePolicy: collected.proactivePolicy ?? null,
    }
  }

  async run({ run, signal = null, resumeFrom = 'snapshot' } = {}) {
    const runRecord = run ?? this.store.createRsiRun({ trigger: 'schedule' })
    const runId = runRecord.id
    const startIndex = Math.max(0, DREAM_PHASES.indexOf(resumeFrom))
    const collected = this.#restoreCollected(runId)

    this.store.updateRsiRun(runId, { status: 'running' })

    for (let i = startIndex; i < DREAM_PHASES.length; i++) {
      const phase = DREAM_PHASES[i]
      try {
        // 阶段之间也要能被打断：打断就保存断点，下次从这一阶段续跑
        this.#assertNotAborted(signal)
        if (phase === 'snapshot') await this.#phaseSnapshot(runId)
        else if (phase === 'conversations') await this.#phaseConversations(runId, signal)
        else if (phase === 'memory') await this.#phaseMemory(runId, collected, signal)
        else if (phase === 'rapport') await this.#phaseRapport(runId, collected, signal)
        else if (phase === 'life-threads') await this.#phaseLifeThreads(runId, collected)
        else if (phase === 'skills') await this.#phaseSkills(runId, collected, signal)
        else if (phase === 'frontdesk-skills') await this.#phaseFrontdeskSkills(runId, collected, signal)
        else if (phase === 'playbook') await this.#phasePlaybook(runId, collected)
        else if (phase === 'app-notes') await this.#phaseAppNotes(runId, collected)
        else if (phase === 'proactive') await this.#phaseProactive(runId, collected)
        else if (phase === 'verify') await this.#phaseVerify(runId, collected, signal)
        else if (phase === 'commit') await this.#phaseCommit(runId, collected)
      } catch (error) {
        if (error?.name === 'AbortError') {
          this.store.updateRsiRun(runId, {
            status: 'paused',
            phase,
            notes: { collected: this.#snapshotCollected(collected) },
          })
          return { runId, status: 'paused', phase, collected }
        }
        this.store.updateRsiRun(runId, {
          status: 'failed',
          phase,
          finishedAt: Date.now(),
          notes: {
            error: String(error?.message ?? error),
            collected: this.#snapshotCollected(collected),
          },
        })
        return { runId, status: 'failed', phase, collected }
      }
      const next = DREAM_PHASES[i + 1]
      this.store.updateRsiRun(runId, {
        phase: next ?? 'commit',
        notes: { collected: this.#snapshotCollected(collected) },
      })
    }

    const finished = this.store.getRsiRun(runId)
    return { runId, status: finished?.status ?? 'done', phase: finished?.phase ?? 'commit', collected }
  }

  // ---------------------------------------------------------------- snapshot
  async #phaseSnapshot(runId) {
    const existing = this.store.getRsiSnapshot(runId)
    if (existing) return
    const payload = {
      createdAt: Date.now(),
      memories: this.store.listMemories(),
      appNotes: this.store.listAppNotes(),
      skillRecords: this.store.listSkillRecords(),
      skillFiles: this.#readLearnedSkillFiles(),
      rapportNote: typeof this.store.getRapportNote === 'function' ? this.store.getRapportNote() : null,
      lifeThreads: typeof this.store.listLifeThreads === 'function' ? this.store.listLifeThreads() : [],
      rsiNotes: typeof this.store.listRsiNotes === 'function'
        ? Object.fromEntries(this.store.listRsiNotes().map((note) => [note.key, note]))
        : {},
      rsiKv: typeof this.store.listKv === 'function' ? this.store.listKv() : {},
    }
    if (this.dryRun) return
    this.store.createRsiSnapshot({ runId, payload })
  }

  /**
   * 学到的技能以扁平文件落在技能根目录（`learned-xxx.md`）：
   * DSH 的技能发现只扫根目录一层，且文件级变化才在 watcher 覆盖范围内，
   * 所以不用 `learned/<name>/SKILL.md` 的二级目录。
   */
  #learnedSkillFiles() {
    if (!this.skillsRoot || !existsSync(this.skillsRoot)) return []
    try {
      return readdirSync(this.skillsRoot)
        .filter((name) => isLearnedSkillFileName(name))
        .map((name) => join(this.skillsRoot, name))
        .filter((path) => existsSync(path) && statSync(path).isFile())
    } catch {
      return []
    }
  }

  #readLearnedSkillFiles() {
    return this.#learnedSkillFiles().map((path) => ({
      path,
      content: readFileSync(path, 'utf8'),
    }))
  }

  #archivePath(filePath) {
    if (!this.skillsRoot) return null
    const dir = join(this.skillsRoot, '.archive')
    mkdirSync(dir, { recursive: true })
    const name = filePath.split('/').pop() ?? 'skill.md'
    return join(dir, `${Date.now()}-${name}`)
  }

  #archiveSkillFile(filePath) {
    if (!filePath || !existsSync(filePath)) return
    const target = this.#archivePath(filePath)
    if (!target) return
    try {
      renameSync(filePath, target)
    } catch {
      try {
        writeFileSync(target, readFileSync(filePath, 'utf8'))
        rmSync(filePath, { force: true })
      } catch {}
    }
  }

  // ------------------------------------------------------------------ memory
  async #phaseMemory(runId, collected, signal) {
    const drafts = this.store.listRsiDrafts({ status: 'pending' })
    const hintDrafts = drafts.filter((draft) => draft.kind === 'memory_hints')
    const hints = hintDrafts.flatMap((draft) => draft.payload?.hints ?? [])
    const now = Date.now()

    // 到期的短期状态先清掉，避免污染后续判断
    if (!this.dryRun) this.store.purgeExpiredStateMemories(now)

    if (hints.length === 0) {
      collected.draftIds.push(...hintDrafts.map((draft) => draft.id))
      return
    }

    const memories = this.store.listActiveMemories(now)
    const summaries = this.store.listSummaries().slice(0, 8)

    const userPrompt = [
      '## 现有记忆',
      memories.length > 0 ? memories.map(formatMemoryLine).join('\n') : '（暂无）',
      '',
      '## 最近更新的摘要卡（仅作背景，不要改写）',
      summaries.length > 0
        ? summaries.map((card) => `- [${card.id}] ${card.title}`).join('\n')
        : '（暂无）',
      '',
      '## 本次草稿本里的新线索',
      hints.map((hint) => `- ${hint.text}（模型判断：${hint.longTerm ? '可能长期' : '一次性'}，kind=${hint.kind}）`).join('\n'),
      '',
      '请输出 ops JSON。',
    ].join('\n')

    this.#assertNotAborted(signal)
    const raw = await callRsiModelJson(this.ctx, {
      route: this.route,
      systemPrompt: MEMORY_SYSTEM_PROMPT,
      userPrompt,
      maxTokens: this.maxTokens,
      purpose: 'rsi-dream-memory',
      signal,
    })
    const ops = validateDreamOps(raw)
    if (ops === null) {
      collected.retainedDraftIds.push(...hintDrafts.map((draft) => draft.id))
      collected.memorySkippedReason = 'model_call_failed'
      this.log('[rsi-dream] memory phase skipped: model returned null/invalid JSON; keeping drafts pending for retry')
      return
    }

    collected.draftIds.push(...hintDrafts.map((draft) => draft.id))

    for (const op of ops) {
      this.#assertNotAborted(signal)
      this.#applyMemoryOp(op, { runId, collected, now })
    }
  }

  /** 到点该归档的技能（停用超 14 天 / 60 天没用过）：状态归档 + 文件挪进 .archive。 */
  #archiveSkillsByTime(now) {
    const archived = []
    for (const record of this.store.listSkillRecords()) {
      if (!shouldArchiveSkill(record, now)) continue
      if (!this.dryRun) {
        this.#archiveSkillFile(record.path)
        this.store.upsertSkillRecord({
          ...record,
          status: 'archived',
          archivedAt: now,
        })
      }
      archived.push(record.name)
    }
    return archived
  }

  #findSimilarMemory(text, now) {
    const target = String(text ?? '')
    const candidates = this.store.listActiveMemories(now)
    let best = null
    let bestScore = 0
    for (const memory of candidates) {
      if (isSameEvidence(memory.content, target)) {
        const score = memory.evidenceCount
        if (score >= bestScore) {
          best = memory
          bestScore = score
        }
      }
    }
    return best
  }

  #applyMemoryOp(op, { runId, collected, now }) {
    const action = String(op.action ?? '').trim()
    if (!['add', 'update', 'merge', 'archive'].includes(action)) return

    if (action === 'archive') {
      const ids = op.id ? [op.id] : op.ids
      for (const id of ids) {
        const memory = this.store.getMemory(id)
        if (!memory) continue
        // 用户亲口说的只做标记（归档），永不物理删除
        this.store.updateMemory(id, { status: 'archived', rsiRunId: runId })
        collected.memoryIds.push(id)
      }
      return
    }

    if (action === 'merge' || action === 'update') {
      const ids = op.ids.length > 0 ? op.ids : (op.id ? [op.id] : [])
      if (ids.length === 0) return
      const primary = this.store.getMemory(ids[0])
      if (!primary) return
      const text = op.text || primary.content
      const kind = op.kind && primary.source !== 'user' ? op.kind : primary.kind
      const patch = { content: text, rsiRunId: runId }
      if (kind !== primary.kind) patch.kind = kind
      if (kind === 'state') {
        patch.expiresAt = now + clampStateTtl(op.ttlDays ? op.ttlDays * 24 * 60 * 60 * 1000 : this.stateTtlMs)
      } else if (primary.expiresAt) {
        patch.expiresAt = null
      }
      this.store.updateMemory(primary.id, patch)
      collected.memoryIds.push(primary.id)
      for (const id of ids.slice(1)) {
        const other = this.store.getMemory(id)
        if (!other) continue
        const evidence = Math.max(primary.evidenceCount, other.evidenceCount)
        this.store.updateMemory(primary.id, { evidenceCount: evidence, rsiRunId: runId })
        this.store.updateMemory(id, { status: 'archived', rsiRunId: runId })
        collected.memoryIds.push(id)
      }
      return
    }

    // add
    const text = sanitizeText(op.text ?? '', { maxChars: 120 })
    if (!text) return
    const existing = this.#findSimilarMemory(text, now)
    if (existing) {
      const evidence = accumulateEvidence(existing, now)
      const promote = shouldPromoteToLongTerm(evidence)
      const patch = {
        ...evidence,
        rsiRunId: runId,
      }
      if (existing.source !== 'user') {
        if (promote) {
          patch.kind = promotedKind(existing.kind)
          patch.expiresAt = null
        } else if (existing.kind !== 'state') {
          patch.kind = 'state'
          patch.expiresAt = now + clampStateTtl(op.ttlDays ? op.ttlDays * 24 * 60 * 60 * 1000 : this.stateTtlMs)
        } else {
          patch.expiresAt = Math.min(
            now + MAX_STATE_TTL_MS,
            Math.max(Number(existing.expiresAt ?? 0), now + this.stateTtlMs),
          )
        }
      }
      this.store.updateMemory(existing.id, patch)
      collected.memoryIds.push(existing.id)
      return
    }

    const kind = classifyMemoryKind({
      text,
      hintKind: op.kind,
      longTermHint: op.kind === 'state' ? false : undefined,
    })
    // 证据只有 1 次：一律先写成带到期日的短期状态，等够 3 次跨 2 天才升级
    const record = this.store.insertMemoryRow({
      content: text,
      kind: 'state',
      source: 'dream',
      expiresAt: now + clampStateTtl(op.ttlDays ? op.ttlDays * 24 * 60 * 60 * 1000 : (kind === 'state' ? this.stateTtlMs : this.stateTtlMs)),
      evidenceCount: 1,
      firstEvidenceAt: now,
      lastEvidenceAt: now,
      rsiRunId: runId,
    })
    collected.memoryIds.push(record.id)
  }

  // ----------------------------------------------------------------- rapport
  async #phaseRapport(runId, collected, signal) {
    if (typeof this.store.listRecentMessages !== 'function' || typeof this.store.getRapportNote !== 'function') return
    const now = Date.now()
    const lastDone = this.store.getLastDreamRun({ statuses: ['done'] })
    const since = lastDone?.finishedAt
      ? Math.max(now - 7 * 24 * 60 * 60 * 1000, Number(lastDone.finishedAt))
      : now - 24 * 60 * 60 * 1000
    const recent = this.store.listRecentMessages({ since, limit: 40 })
    const userTurns = recent.filter((m) => m.role === 'user').length
    if (userTurns < 2) return

    const current = this.store.getRapportNote()
    const transcript = recent
      .map((m) => `[${m.role === 'user' ? '用户' : 'Walnut'}] ${sanitizeText(m.content, { maxChars: 160 })}`)
      .join('\n')

    const userPrompt = [
      '## 用户亲口定下的要求（只能遵守，绝不推翻）',
      current.userDirectives || '（暂无）',
      '',
      '## 旧的相处笔记',
      current.body || '（暂无，这是第一次整理）',
      '',
      '## 近期真实对话切片',
      transcript,
      '',
      '请输出 JSON：{"changed":true|false,"body":"..."}',
    ].join('\n')

    this.#assertNotAborted(signal)
    const raw = await callRsiModelJson(this.ctx, {
      route: this.route,
      systemPrompt: RAPPORT_SYSTEM_PROMPT,
      userPrompt,
      maxTokens: this.maxTokens,
      purpose: 'rsi-dream-rapport',
      signal,
    })
    const parsed = validateRapportOutput(raw, { maxChars: 500 })
    if (!parsed || !parsed.changed || !parsed.body) return
    if (parsed.body === current.body) return

    if (!this.dryRun) {
      this.store.saveRapportNote({
        body: parsed.body,
        userDirectives: current.userDirectives,
        source: 'dream',
        rsiRunId: runId,
      })
    }
    collected.rapportUpdated = true
  }

  // ------------------------------------------------------------------ skills
  async #phaseSkills(runId, collected, signal) {
    if (!this.skillsRoot) return
    const drafts = this.store.listRsiDrafts({ status: 'pending' })
    const candidateDrafts = drafts.filter((draft) => draft.kind === 'skill_candidate')
    const outcomeDrafts = drafts.filter((draft) => draft.kind === 'skill_outcomes')
    collected.draftIds.push(...candidateDrafts.map((draft) => draft.id))
    collected.draftIds.push(...outcomeDrafts.map((draft) => draft.id))

    // 1) 先处理结果回流（转正 / 停用 / 归档）
    for (const draft of outcomeDrafts) {
      for (const outcome of draft.payload?.outcomes ?? []) {
        this.#assertNotAborted(signal)
        const folder = skillFolderName(outcome.name)
        if (!folder) continue
        const record = this.store.getSkillRecord(folder)
        if (!record) continue
        const transition = transitionSkillStatus(record, outcome.outcome, Date.now())
        if (transition.status === 'archived' && record.status !== 'archived') {
          this.#archiveSkillFile(record.path)
        }
        this.store.upsertSkillRecord({
          ...record,
          ...transition,
          status: transition.status,
          archivedAt: transition.status === 'paused'
            ? (record.archivedAt ?? record.lastOutcomeAt ?? Date.now())
            : (transition.status === 'archived' ? Date.now() : null),
          rsiRunId: runId,
        })
        collected.skillNames.push(folder)
        this.#syncSkillFrontmatter(record.path, transition.status)
      }
    }

    // 2) 到点归档的旧技能先收起来
    collected.skillNames.push(...this.#archiveSkillsByTime(Date.now()))

    // 3) 起草或修订技能（同 App、同类诉求合并）
    const byFolder = new Map()
    for (const draft of candidateDrafts) {
      const payload = draft.payload ?? {}
      const folder = skillFolderName(payload.name)
      if (!folder) continue
      const existing = byFolder.get(folder)
      if (!existing || (payload.sections?.steps ?? '').length > (existing.sections?.steps ?? '').length) {
        byFolder.set(folder, payload)
      }
    }

    for (const [folder, payload] of byFolder) {
      this.#assertNotAborted(signal)
      const existing = this.store.getSkillRecord(folder)
      const target = join(this.skillsRoot, `${folder}.md`)
      if (existing?.path && existsSync(existing.path)) {
        this.#archiveSkillFile(existing.path)
      }
      const status = existing && existing.status !== 'archived' ? existing.status : 'trial'
      const markdown = renderSkillMarkdown({
        name: payload.name,
        app: payload.app ?? '',
        status,
        sections: payload.sections ?? {},
        origin: payload.origin === 'handoff-demo' ? 'handoff-demo' : '',
      })
      if (!this.dryRun) {
        mkdirSync(this.skillsRoot, { recursive: true })
        writeFileSync(target, markdown)
      }
      this.store.upsertSkillRecord({
        name: folder,
        path: target,
        status,
        successCount: existing?.successCount ?? 0,
        failCount: existing?.failCount ?? 0,
        outcomes: existing?.outcomes ?? [],
        lastOutcomeAt: existing?.lastOutcomeAt ?? null,
        archivedAt: null,
        rsiRunId: runId,
      })
      collected.skillNames.push(folder)
    }
  }

  /** 状态变化时同步技能文件：frontmatter 的 status，以及试用提示（转正后要撤掉）。 */
  #syncSkillFrontmatter(filePath, status) {
    if (this.dryRun || !filePath || !existsSync(filePath)) return
    try {
      const content = readFileSync(filePath, 'utf8')
      let next = content.replace(/^status:\s*\S+$/m, `status: ${status}`)
      if (status !== 'trial') {
        next = next.replace(`${TRIAL_SKILL_NOTICE}\n\n`, '').replace(`${TRIAL_SKILL_NOTICE}\n`, '')
      }
      if (next !== content) writeFileSync(filePath, next)
    } catch {}
  }

  // ------------------------------------------------------------- life threads
  /** 生活主线：到期的归档；复盘草稿里的新主线合并进正式库（同一件事只累加证据、顺延到期）。 */
  async #phaseLifeThreads(runId, collected) {
    if (typeof this.store.upsertLifeThread !== 'function') return
    const now = Date.now()
    const drafts = this.store.listRsiDrafts({ status: 'pending' }).filter((draft) => draft.kind === 'life_thread_hints')
    collected.draftIds.push(...drafts.map((draft) => draft.id))
    if (this.dryRun) return
    collected.lifeThreadIds.push(...this.store.archiveExpiredLifeThreads(now, { rsiRunId: runId }))
    for (const draft of drafts) {
      for (const thread of draft.payload?.threads ?? []) {
        const title = sanitizeText(thread.title ?? '', { maxChars: 40 })
        if (!title) continue
        const expiresAt = Number(thread.expiresAt) > now ? Number(thread.expiresAt) : now + (Number(thread.horizonDays) || 14) * 24 * 60 * 60 * 1000
        const res = this.store.upsertLifeThread({
          title,
          detail: sanitizeText(thread.detail ?? '', { maxChars: 120 }),
          expiresAt,
          source: draft.payload?.source === 'ambient' ? 'ambient' : 'dream',
          rsiRunId: runId,
          now,
        })
        if (res?.thread?.id) collected.lifeThreadIds.push(res.thread.id)
      }
    }
  }

  // -------------------------------------------------------- frontdesk skills
  #listFrontdeskLearnedRecords() {
    return this.store.listSkillRecords().filter((record) => String(record.name).startsWith('frontdesk-learned-'))
  }

  #writeFrontdeskSkill(runId, collected, { name, sections, folderOverride = null }) {
    const folder = folderOverride || frontdeskSkillFolderName(name)
    if (!folder || !this.skillsRoot) return null
    const existing = this.store.getSkillRecord(folder)
    const target = join(this.skillsRoot, `${folder}.md`)
    if (existing?.path && existsSync(existing.path)) this.#archiveSkillFile(existing.path)
    const status = existing && existing.status !== 'archived' ? existing.status : 'trial'
    const markdown = renderFrontdeskSkillMarkdown({ name, status, sections }).replace(/^name: .*$/m, `name: ${folder}`)
    if (!this.dryRun) {
      mkdirSync(this.skillsRoot, { recursive: true })
      writeFileSync(target, markdown)
      this.store.upsertSkillRecord({
        name: folder,
        path: target,
        status,
        successCount: existing?.successCount ?? 0,
        failCount: existing?.failCount ?? 0,
        outcomes: existing?.outcomes ?? [],
        lastOutcomeAt: existing?.lastOutcomeAt ?? null,
        archivedAt: null,
        rsiRunId: runId,
      })
    }
    collected.skillNames.push(folder)
    collected.frontdeskSkills.push(folder)
    return folder
  }

  /**
   * 前台表达类技能：白天的吐槽/认可与复盘候选 → `frontdesk-learned-*.md`（不受手机步骤限制）。
   * 有模型时让模型合并/迭代；模型不可用时走确定性兜底：复盘候选直接落盘，同一类吐槽 ≥2 次套模板成技能。
   * 同时做结果回流：被夸 → 试用中的前台技能转正；同类又被吐槽 → 记一次不灵（两次停用）。
   */
  async #phaseFrontdeskSkills(runId, collected, signal) {
    if (!this.skillsRoot) return
    const drafts = this.store.listRsiDrafts({ status: 'pending' })
    const feedbackDrafts = drafts.filter((draft) => draft.kind === 'conversation_feedback')
    const candidateDrafts = drafts.filter((draft) => draft.kind === 'expression_skill_candidate')
    const lessonDrafts = drafts.filter((draft) => draft.kind === 'dispatch_lessons')
    collected.draftIds.push(...feedbackDrafts.map((d) => d.id), ...candidateDrafts.map((d) => d.id))
    if (feedbackDrafts.length === 0 && candidateDrafts.length === 0 && lessonDrafts.length === 0) return

    const runStartedAt = this.store.getRsiRun(runId)?.startedAt ?? Date.now()
    const tagCounts = new Map()
    let praiseCount = 0
    for (const draft of feedbackDrafts) {
      const payload = draft.payload ?? {}
      if (payload.polarity === 'praise') praiseCount += 1
      for (const tag of payload.tags ?? []) tagCounts.set(tag, (tagCounts.get(tag) ?? 0) + 1)
    }

    // 1) 结果回流
    const existingRecords = this.#listFrontdeskLearnedRecords()
    for (const record of existingRecords) {
      if (Number(record.createdAt ?? 0) >= runStartedAt) continue
      const tag = Object.keys(COMPLAINT_TAG_SKILLS).find((key) => record.name === frontdeskSkillFolderName(key.replace(/_/g, '-')))
      let outcome = null
      if (tag && (tagCounts.get(tag) ?? 0) > 0) outcome = 'failed'
      else if (praiseCount > 0 && record.status === 'trial') outcome = 'ok'
      if (!outcome) continue
      const transition = transitionSkillStatus(record, outcome, Date.now())
      if (!this.dryRun) {
        this.store.upsertSkillRecord({
          ...record,
          ...transition,
          archivedAt: transition.status === 'paused' ? (record.archivedAt ?? Date.now()) : null,
          rsiRunId: runId,
        })
        this.#syncSkillFrontmatter(record.path, transition.status)
      }
      collected.skillNames.push(record.name)
    }

    // 2) 模型整理（可选）
    const feedbackText = feedbackDrafts.map((draft) => {
      const p = draft.payload ?? {}
      return `- [${p.polarity === 'praise' ? '认可' : '吐槽'}${p.tags?.length ? `:${p.tags.join(',')}` : ''}] 用户：${p.userText ?? ''}｜当时的讲法：${p.assistantExcerpt ?? ''}`
    })
    const candidateText = candidateDrafts.map((draft) => {
      const p = draft.payload ?? {}
      return `- ${p.name}：何时=${p.sections?.when ?? ''}；怎么讲=${p.sections?.do ?? ''}；别这样=${p.sections?.avoid ?? ''}`
    })
    const lessonText = lessonDrafts.flatMap((draft) => (draft.payload?.lessons ?? []).map((l) => `- [${l.kind}] ${l.lesson}`))
    const existingText = existingRecords
      .filter((record) => record.status !== 'archived' && record.path && existsSync(record.path))
      .map((record) => `### ${record.name}\n${readFileSync(record.path, 'utf8').slice(0, 600)}`)

    this.#assertNotAborted(signal)
    const raw = await callRsiModelJson(this.ctx, {
      route: this.route,
      systemPrompt: FRONTDESK_SKILL_SYSTEM_PROMPT,
      userPrompt: [
        '## 白天的表达反馈',
        feedbackText.length > 0 ? feedbackText.join('\n') : '（无）',
        '',
        '## 复盘给出的表达技能候选',
        candidateText.length > 0 ? candidateText.join('\n') : '（无）',
        '',
        '## 受理/派活教训',
        lessonText.length > 0 ? lessonText.join('\n') : '（无）',
        '',
        '## 已有的前台学习技能（同类请迭代修订）',
        existingText.length > 0 ? existingText.join('\n\n') : '（暂无）',
        '',
        '请输出 JSON。',
      ].join('\n'),
      maxTokens: this.maxTokens,
      purpose: 'rsi-dream-frontdesk-skills',
      signal,
    })
    const parsed = validateFrontdeskSkillOutput(raw)
    if (parsed?.playbook) collected.modelPlaybook = parsed.playbook
    const written = new Set()
    for (const skill of parsed?.skills ?? []) {
      this.#assertNotAborted(signal)
      const folder = this.#writeFrontdeskSkill(runId, collected, skill)
      if (folder) written.add(folder)
    }

    // 3) 确定性兜底：模型没产出时，复盘候选直接落盘；同类吐槽 ≥2 次套模板
    if (written.size === 0) {
      for (const draft of candidateDrafts) {
        const p = draft.payload ?? {}
        if (!p.name) continue
        const folder = this.#writeFrontdeskSkill(runId, collected, { name: p.name, sections: p.sections ?? {} })
        if (folder) written.add(folder)
      }
      for (const [tag, count] of tagCounts) {
        if (count < 2) continue
        const template = COMPLAINT_TAG_SKILLS[tag]
        if (!template) continue
        const examples = feedbackDrafts
          .filter((draft) => (draft.payload?.tags ?? []).includes(tag))
          .slice(-2)
          .map((draft) => `他说过：「${draft.payload?.userText ?? ''}」`)
          .join('\n')
        const folder = this.#writeFrontdeskSkill(runId, collected, {
          name: template.name,
          sections: { when: template.when, do: template.do, avoid: template.avoid, example: examples },
          folderOverride: frontdeskSkillFolderName(tag.replace(/_/g, '-')),
        })
        if (folder) written.add(folder)
      }
    }
  }

  // ---------------------------------------------------------------- playbook
  /** 受理分寸：派活教训 → 「受理分寸」笔记正文（当场纠正的那几条用户原话永不推翻），教训 ≥2 条时同时沉淀成前台技能。 */
  async #phasePlaybook(runId, collected) {
    if (typeof this.store.saveRsiNote !== 'function') return
    const drafts = this.store.listRsiDrafts({ status: 'pending' }).filter((draft) => draft.kind === 'dispatch_lessons')
    collected.draftIds.push(...drafts.map((draft) => draft.id))
    if (drafts.length === 0 && !collected.modelPlaybook) return
    const current = this.store.getRsiNote(DISPATCH_NOTE_KEY)
    const lines = new Set(String(current.body ?? '').split('\n').map((s) => s.replace(/^[-*]\s*/, '').trim()).filter(Boolean))
    if (collected.modelPlaybook) {
      for (const line of String(collected.modelPlaybook).split('\n')) {
        const clean = sanitizeText(line.replace(/^[-*\d.、\s]+/, ''), { maxChars: 100 })
        if (clean) lines.add(clean)
      }
    }
    const lessons = drafts.flatMap((draft) => draft.payload?.lessons ?? [])
    for (const lesson of lessons) {
      const clean = sanitizeText(lesson.lesson ?? '', { maxChars: 100 })
      if (clean) lines.add(clean)
    }
    const merged = [...lines]
    const kept = []
    for (const line of merged) {
      if (kept.some((other) => isSameEvidence(other, line, { threshold: 0.8 }))) continue
      kept.push(line)
    }
    const body = kept.slice(-8).map((line) => `- ${line}`).join('\n')
    if (body && body !== current.body && !this.dryRun) {
      this.store.saveRsiNote(DISPATCH_NOTE_KEY, { body, source: 'dream', rsiRunId: runId })
      collected.playbookUpdated = true
    }
    if (kept.length >= 2 && this.skillsRoot) {
      this.#writeFrontdeskSkill(runId, collected, {
        name: '他的受理派活分寸',
        sections: {
          when: '每次决定「直接在聊天里答」还是「派给后台 Worker」之前，以及写 task_dispatch 的 brief 时',
          do: kept.slice(-8).map((line, i) => `${i + 1}. ${line}`).join('\n'),
          avoid: '简单问答也派后台；该动手的事只给建议；派活时漏掉他说过的个人条件',
          example: '',
        },
        folderOverride: 'frontdesk-learned-dispatch-playbook',
      })
    }
  }

  // --------------------------------------------------------------- proactive
  /** 主动开口分寸：未结算的记为忽略，再按 14 天采纳/忽略/嫌烦重算策略（策略带 run 标记，可回滚）。 */
  async #phaseProactive(runId, collected) {
    if (typeof this.store.listProactiveEvents !== 'function') return
    const now = Date.now()
    const drafts = this.store.listRsiDrafts({ status: 'pending' }).filter((draft) => draft.kind === 'proactive_feedback')
    collected.draftIds.push(...drafts.map((draft) => draft.id))
    if (this.dryRun) return
    const swept = this.store.sweepIgnoredProactiveEvents({ now, afterMs: PROACTIVE_IGNORE_AFTER_MS })
    for (const row of swept) {
      try {
        this.store.addRsiSignal({ kind: 'proactive_ignored', channelId: row.channelId, detail: row.cueId })
      } catch {}
    }
    const events = this.store.listProactiveEvents({ since: now - 14 * 24 * 60 * 60 * 1000, limit: 1000 })
    if (events.length === 0 && !this.store.getKv(PROACTIVE_POLICY_KEY, null)) return
    const policy = { ...computeProactivePolicy(events, now), computedAt: now }
    this.store.setKv(PROACTIVE_POLICY_KEY, policy, { rsiRunId: runId })
    collected.proactivePolicy = policy
  }

  // --------------------------------------------------------------- app notes
  async #phaseAppNotes(runId, collected) {
    const drafts = this.store.listRsiDrafts({ status: 'pending' })
    const lessonDrafts = drafts.filter((draft) => draft.kind === 'app_lessons')
    collected.draftIds.push(...lessonDrafts.map((draft) => draft.id))
    const lessons = lessonDrafts.flatMap((draft) => draft.payload?.lessons ?? [])
    const grouped = groupAppLessons(lessons)
    const now = Date.now()
    const since = now - 7 * 24 * 60 * 60 * 1000

    // 1) 先验收「之前轮次」留下的试用版：只看写入试用版之后的真实运行轨迹，绝不拿旧记录给自己背书
    const allTraces = this.store.listPhoneTraces(null, { limit: 400 })
    for (const note of this.store.listAppNotes({ status: 'trial' })) {
      if (note.rsiRunId === runId) continue
      const after = Math.max(since, Number(note.updatedAt ?? 0))
      const traces = allTraces.filter((trace) => trace.appName === note.app && trace.createdAt > after)
      const okCount = traces.filter((trace) => trace.ok).length
      const failCount = traces.filter((trace) => !trace.ok).length
      if (okCount > 0) {
        this.store.upsertAppNote({
          ...note,
          status: 'active',
          successCount: (note.successCount ?? 0) + okCount,
          previousBody: '',
          rsiRunId: runId,
        })
        collected.appNames.push(note.app)
      } else if (failCount >= 2 && note.previousBody) {
        this.store.upsertAppNote({
          ...note,
          body: note.previousBody,
          status: 'active',
          failCount: (note.failCount ?? 0) + failCount,
          previousBody: '',
          rsiRunId: runId,
        })
        collected.appNames.push(note.app)
      }
    }

    // 2) 再把本轮新教训合并写入试用版，留待接下来白天真实试用
    for (const [app, items] of grouped) {
      const existing = this.store.getAppNote(app)
      const base = existing && existing.status !== 'archived'
        ? existing.body
        : (existing?.previousBody ?? '')
      const body = mergeAppLessons(base, items)
      this.store.upsertAppNote({
        app,
        body,
        status: 'trial',
        previousBody: existing?.status === 'active' ? existing.body : (existing?.previousBody ?? ''),
        successCount: existing?.successCount ?? 0,
        failCount: existing?.failCount ?? 0,
        archivedAt: null,
        rsiRunId: runId,
      })
      collected.appNames.push(app)
    }
  }

  // ------------------------------------------------------------------ verify
  async #phaseVerify(runId, collected, signal) {
    const ids = [...new Set(collected.memoryIds)]
    if (ids.length === 0) return
    const since = Date.now() - 7 * 24 * 60 * 60 * 1000
    const ctxText = this.store.listRecentUserMessages({ since, limit: 20 })
      .map((message) => `- ${sanitizeText(message.content, { maxChars: 120 })}`)
      .join('\n')

    const newItems = ids
      .map((id) => this.store.getMemory(id))
      .filter(Boolean)
      .filter((memory) => memory.rsiRunId === runId)
    if (newItems.length === 0) return

    const userPrompt = [
      '## 候选新写入的记忆（只能从这些 id 里选冲突项）',
      newItems.map((memory) => `- [#${memory.id}] ${memory.content}`).join('\n'),
      '',
      '## 用户最近明确说过的话',
      ctxText || '（最近没有说话）',
      '',
      '请输出 {"conflicting_ids":[...]}',
    ].join('\n')

    this.#assertNotAborted(signal)
    const raw = await callRsiModelJson(this.ctx, {
      route: this.route,
      systemPrompt: VERIFY_SYSTEM_PROMPT,
      userPrompt,
      maxTokens: 400,
      purpose: 'rsi-dream-verify',
      signal,
    })
    const conflicts = validateConflictIds(raw, newItems.map((memory) => memory.id))
    if (conflicts.length === 0) return

    const snapshot = this.store.getRsiSnapshot(runId)?.payload ?? null
    const originMap = new Map((snapshot?.memories ?? []).map((memory) => [Number(memory.id), memory]))
    for (const id of conflicts) {
      const origin = originMap.get(Number(id))
      if (origin) {
        this.store.updateMemory(id, {
          content: origin.content,
          kind: origin.kind,
          source: origin.source,
          expiresAt: origin.expiresAt ?? null,
          evidenceCount: origin.evidenceCount ?? 0,
          firstEvidenceAt: origin.firstEvidenceAt ?? null,
          lastEvidenceAt: origin.lastEvidenceAt ?? null,
          status: origin.status ?? 'active',
          rsiRunId: null,
        })
      } else {
        this.store.removeMemory(id)
      }
      collected.reverted.push(id)
    }
  }

  // ------------------------------------------------------------------ commit
  async #phaseCommit(runId, collected) {
    const now = Date.now()
    if (!this.dryRun) {
      // 跳过阶段续跑时，之前阶段收集过的草稿 id 不在本轮内存里：补上本轮开始前的所有待处理草稿（排除因模型失败保留重试的草稿）
      const retainedSet = new Set(collected.retainedDraftIds ?? [])
      const runStartedAt = this.store.getRsiRun(runId)?.startedAt ?? now
      const pendingIds = this.store.listRsiDrafts({ status: 'pending', limit: 2000 })
        .filter((draft) => draft.createdAt <= runStartedAt && !retainedSet.has(draft.id))
        .map((draft) => draft.id)
      const toConsume = [...collected.draftIds, ...pendingIds].filter((id) => !retainedSet.has(id))
      this.store.markRsiDrafts(toConsume, 'consumed')
      this.store.updateRsiRun(runId, {
        status: 'done',
        phase: 'commit',
        rollbackStatus: 'pending',
        finishedAt: now,
        notes: {
          memories: [...new Set(collected.memoryIds)],
          skills: [...new Set(collected.skillNames)],
          appNotes: [...new Set(collected.appNames)],
          reverted: collected.reverted,
          lifeThreads: [...new Set(collected.lifeThreadIds ?? [])],
          frontdeskSkills: [...new Set(collected.frontdeskSkills ?? [])],
          playbookUpdated: collected.playbookUpdated === true,
          proactiveLevel: collected.proactivePolicy?.level ?? null,
          ...(collected.memorySkippedReason ? { memorySkippedReason: collected.memorySkippedReason } : {}),
          dryRun: false,
        },
      })
    } else {
      this.store.updateRsiRun(runId, {
        status: 'done',
        phase: 'commit',
        rollbackStatus: 'none',
        finishedAt: now,
        notes: { dryRun: true },
      })
    }
    try {
      this.ctx.emit('walnut/rsi-dream-finished', {
        runId,
        memories: [...new Set(collected.memoryIds)],
        skills: [...new Set(collected.skillNames)],
        appNotes: [...new Set(collected.appNames)],
        reverted: collected.reverted,
        lifeThreads: [...new Set(collected.lifeThreadIds ?? [])],
        frontdeskSkills: [...new Set(collected.frontdeskSkills ?? [])],
        proactiveLevel: collected.proactivePolicy?.level ?? null,
        dryRun: this.dryRun,
        timestamp: now,
      })
    } catch {}
  }
}
