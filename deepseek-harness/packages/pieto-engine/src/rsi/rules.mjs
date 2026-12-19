/**
 * RSI 纯规则层：所有“该不该升级 / 该不该过期 / 该不该停用 / 该不该开跑 / 该不该回滚”
 * 的判定都写成无副作用纯函数，由代码控性，不信任模型自述。
 * 本文件不 import 任何运行时模块，保证可单独单测。
 */

export const MEMORY_KINDS = ['preference', 'fact', 'state']

export const DAY_MS = 24 * 60 * 60 * 1000

/** 短期状态默认有效期 3 天，最长 7 天。 */
export const DEFAULT_STATE_TTL_MS = 3 * DAY_MS
export const MAX_STATE_TTL_MS = 7 * DAY_MS

/** 升级为长期记忆：同一条证据出现 ≥3 次，且跨 ≥2 天。 */
export const PROMOTE_EVIDENCE_COUNT = 3
export const PROMOTE_MIN_DAYS = 2

/** 技能：试用 → 办成 1 次转正；最近 3 次里 2 次不灵 → 停用；停用 >14 天真归档 / 60 天未用过归档。 */
export const SKILL_OUTCOME_WINDOW = 3
export const SKILL_PROMOTE_SUCCESSES = 1
export const SKILL_PAUSE_FAILS = 2
export const SKILL_PAUSE_ARCHIVE_DAYS = 14
export const SKILL_IDLE_ARCHIVE_DAYS = 60

/** 做梦窗口与条件。 */
export const DEFAULT_DREAM_WINDOW = { startHour: 0, endHour: 8 }
export const DREAM_IDLE_MS = 30 * 60 * 1000
export const DREAM_FALLBACK_AFTER_MS = 48 * 60 * 60 * 1000
export const DREAM_CHECK_INTERVAL_MS = 10 * 60 * 1000

/** 自动回滚：观察 3 天，对比前 7 天；样本 ≥5 个任务且信号上升 >50% 判定学歪。 */
export const ROLLBACK_OBSERVE_MS = 3 * DAY_MS
export const ROLLBACK_BASELINE_MS = 7 * DAY_MS
export const ROLLBACK_MIN_TASKS = 5
export const ROLLBACK_RISE_RATIO = 0.5

/** 草稿条数与文字上限，防止模型灌垃圾。 */
export const MAX_DRAFT_ITEMS = 8
export const MAX_MEMORY_HINT_CHARS = 120
export const MAX_SKILL_NAME_CHARS = 40
export const MAX_APP_LESSON_CHARS = 160

/** 输入文字/屏幕全文一律不落库，这里只做敏感信息兜底过滤。 */
const SENSITIVE_PATTERNS = [
  /\b\d{17}[\dXx]\b/g, // 身份证
  /\b\d{16,19}\b/g, // 银行卡
  /\b1[3-9]\d{9}\b/g, // 手机号
  /\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/g, // 邮箱
  /(?:密码|口令|验证码|password|passwd|token|api[_-]?key)\s*[:：=]?\s*\S{3,}/gi,
]

/** 纠正类话术：用于隐式反馈信号。 */
const CORRECTION_PATTERNS = [
  /不对/,
  /不是这个/,
  /不是我要/,
  /重新来/,
  /重来/,
  /错了/,
  /搞错/,
  /没按要求/,
  /我说的是/,
  /你弄错/,
  /再改一下/,
]

const ONE_OFF_PATTERNS = [
  /这次/,
  /今天/,
  /今晚/,
  /明天/,
  /这两天/,
  /最近/,
  /暂时/,
  /先/,
  /本次/,
  /这一个?次/,
]

const LONG_TERM_PATTERNS = [
  /以后/,
  /每次/,
  /一律/,
  /永远/,
  /总是/,
  /一直/,
  /长期/,
  /默认/,
  /记住/,
  /我喜欢/,
  /我习惯/,
  /我不喜欢/,
  /我对.*过敏/,
]

/**
 * 记忆文本归一化：去标点、去空白、转小写，作为“同一条证据”的签名。
 */
export function normalizeMemoryText(text) {
  return String(text ?? '')
    .toLowerCase()
    .replace(/[\s\u3000]+/g, '')
    .replace(/[，。！？、；：""''《》（）()【】\[\]{}<>~`!@#$%^&*_+=|\\/?.,;:'"-]/g, '')
    .trim()
}

function bigrams(text) {
  const chars = [...String(text ?? '')]
  if (chars.length < 2) return chars
  const out = []
  for (let i = 0; i < chars.length - 1; i++) out.push(chars[i] + chars[i + 1])
  return out
}

/**
 * 两条证据是不是“同一条”：字符二元组重合度（无向量模型时的可用近似）。
 * 返回 0~1。
 */
export function evidenceSimilarity(left, right) {
  const a = normalizeMemoryText(left)
  const b = normalizeMemoryText(right)
  if (!a || !b) return 0
  if (a === b) return 1
  const ga = bigrams(a)
  const gb = bigrams(b)
  if (ga.length === 0 || gb.length === 0) return 0
  const counts = new Map()
  for (const g of ga) counts.set(g, (counts.get(g) ?? 0) + 1)
  let overlap = 0
  for (const g of gb) {
    const n = counts.get(g) ?? 0
    if (n > 0) {
      overlap += 1
      counts.set(g, n - 1)
    }
  }
  const dice = (2 * overlap) / (ga.length + gb.length)
  // 短文本容易误判，用覆盖率再折一次
  const coverage = overlap / Math.min(ga.length, gb.length)
  return Math.min(1, (dice + coverage) / 2)
}

export function isSameEvidence(left, right, { threshold = 0.72 } = {}) {
  return evidenceSimilarity(left, right) >= threshold
}

/** 命中纠正类话术 → true。 */
export function isCorrectionUtterance(text) {
  const raw = String(text ?? '')
  if (!raw.trim()) return false
  return CORRECTION_PATTERNS.some((re) => re.test(raw))
}

/** 去掉敏感信息，并压到长度上限。 */
export function sanitizeText(text, { maxChars = MAX_MEMORY_HINT_CHARS } = {}) {
  let out = String(text ?? '').replace(/[\u0000-\u001f\u007f]/g, ' ').trim()
  for (const re of SENSITIVE_PATTERNS) {
    out = out.replace(re, '<已脱敏>')
  }
  out = out.replace(/\s{2,}/g, ' ').trim()
  if (out.length > maxChars) out = `${out.slice(0, maxChars)}…`
  return out
}

/** 一次性的还是可能长期有效：先看模型提示，再用话术兜底。 */
export function classifyMemoryKind({ text, hintKind, longTermHint } = {}) {
  const raw = String(text ?? '')
  if (hintKind && MEMORY_KINDS.includes(hintKind)) {
    if (hintKind === 'state') return 'state'
    return longTermHint === false ? 'state' : hintKind
  }
  // 长期话术优先：「以后每次都先给结论」里的「先」不该被当成一次性
  if (LONG_TERM_PATTERNS.some((re) => re.test(raw))) return 'preference'
  if (ONE_OFF_PATTERNS.some((re) => re.test(raw))) return 'state'
  return longTermHint === false ? 'state' : 'fact'
}

export function clampStateTtl(ttlMs) {
  const value = Number(ttlMs)
  if (!Number.isFinite(value) || value <= 0) return DEFAULT_STATE_TTL_MS
  return Math.min(MAX_STATE_TTL_MS, Math.max(60_000, Math.trunc(value)))
}

export function isMemoryExpired(memory, now = Date.now()) {
  if (!memory) return true
  if (memory.expiresAt === null || memory.expiresAt === undefined) return false
  return Number(memory.expiresAt) <= Number(now)
}

/**
 * 证据累计：同一条证据再次出现时，只累加计数与时间跨度，不动原文。
 */
export function accumulateEvidence(existing, now = Date.now()) {
  const count = Math.max(0, Math.trunc(Number(existing?.evidenceCount ?? 0))) + 1
  const first = existing?.firstEvidenceAt ?? now
  const last = now
  return { evidenceCount: count, firstEvidenceAt: first, lastEvidenceAt: last }
}

/** 升级门槛：≥3 次且跨 ≥2 天（由代码算，不看模型怎么说）。 */
export function shouldPromoteToLongTerm({ evidenceCount, firstEvidenceAt, lastEvidenceAt } = {}, { minCount = PROMOTE_EVIDENCE_COUNT, minDays = PROMOTE_MIN_DAYS } = {}) {
  const count = Math.trunc(Number(evidenceCount ?? 0))
  if (count < minCount) return false
  const first = Number(firstEvidenceAt ?? 0)
  const last = Number(lastEvidenceAt ?? 0)
  if (!first || !last) return false
  return last - first >= (minDays - 1) * DAY_MS
}

/** 升级后的记忆类型：偏好/事实保持，状态升级成偏好。 */
export function promotedKind(kind) {
  return kind === 'state' ? 'preference' : (MEMORY_KINDS.includes(kind) ? kind : 'fact')
}

/**
 * 技能结果判定：按 Mika 口径，模型出错、断网、步数/预算耗尽、用户取消不算技能不灵。
 * 输入的原始 outcome 只信任 'ok' / 'failed' 两种，其余一律忽略。
 */
export function normalizeSkillOutcome(outcome) {
  const raw = String(outcome ?? '').trim().toLowerCase()
  if (['ok', 'succeeded', 'success', 'done'].includes(raw)) return 'ok'
  if (['failed', 'fail', 'broken'].includes(raw)) return 'failed'
  return null
}

/**
 * 技能状态流转（纯函数）：
 * trial + 成功 1 次 → active；trial/active 最近 3 次里 2 次失败 → paused；
 * paused 超过 14 天或 60 天没再用过 → archived。
 */
export function transitionSkillStatus(record, outcome, now = Date.now()) {
  const status = record?.status ?? 'trial'
  const normalized = normalizeSkillOutcome(outcome)
  const outcomes = Array.isArray(record?.outcomes) ? [...record.outcomes] : []
  const successCount = Math.max(0, Math.trunc(Number(record?.successCount ?? 0)))
  const failCount = Math.max(0, Math.trunc(Number(record?.failCount ?? 0)))

  if (!normalized) {
    return {
      status: archiveIfIdle(status, record, now),
      outcomes,
      successCount,
      failCount,
      lastOutcomeAt: record?.lastOutcomeAt ?? null,
      archivedAt: record?.archivedAt ?? null,
    }
  }

  outcomes.push({ outcome: normalized, at: now })
  while (outcomes.length > SKILL_OUTCOME_WINDOW) outcomes.shift()

  const nextSuccess = successCount + (normalized === 'ok' ? 1 : 0)
  const nextFail = failCount + (normalized === 'failed' ? 1 : 0)

  let nextStatus = status
  if (normalized === 'failed') {
    const recentFails = outcomes.filter((item) => item.outcome === 'failed').length
    if (recentFails >= SKILL_PAUSE_FAILS) nextStatus = 'paused'
  } else if (normalized === 'ok') {
    // 试用期一次干净的成功就转正；刚失败过的不算干净
    const recentFails = outcomes.filter((item) => item.outcome === 'failed').length
    if (status === 'trial' && nextSuccess >= SKILL_PROMOTE_SUCCESSES && recentFails === 0) {
      nextStatus = 'active'
    } else if (status === 'paused') {
      nextStatus = 'trial'
    }
  }

  let archivedAt = record?.archivedAt ?? null
  if (nextStatus === 'paused') {
    archivedAt = null
  }
  return {
    status: nextStatus,
    outcomes,
    successCount: nextSuccess,
    failCount: nextFail,
    lastOutcomeAt: now,
    archivedAt,
  }
}

function archiveIfIdle(status, record, now) {
  if (status === 'archived') return 'archived'
  const archivedAt = Number(record?.archivedAt ?? 0)
  if (status === 'paused' && archivedAt > 0 && now - archivedAt >= SKILL_PAUSE_ARCHIVE_DAYS * DAY_MS) {
    return 'archived'
  }
  const lastUsed = Number(record?.lastOutcomeAt ?? record?.updatedAt ?? 0)
  if (lastUsed > 0 && now - lastUsed >= SKILL_IDLE_ARCHIVE_DAYS * DAY_MS) return 'archived'
  return status
}

/** 到点该归档的技能（没有新结果也能靠时间推进）。 */
export function shouldArchiveSkill(record, now = Date.now()) {
  if (!record || record.status === 'archived') return false
  const archivedAt = Number(record.archivedAt ?? 0)
  if (record.status === 'paused' && archivedAt > 0 && now - archivedAt >= SKILL_PAUSE_ARCHIVE_DAYS * DAY_MS) {
    return true
  }
  if (record.status === 'paused' && archivedAt === 0) {
    // 刚停用：把停用时刻记为 archivedAt 之外的时间点由调用方维护
    return false
  }
  const lastUsed = Number(record.lastOutcomeAt ?? record.updatedAt ?? 0)
  return lastUsed > 0 && now - lastUsed >= SKILL_IDLE_ARCHIVE_DAYS * DAY_MS
}

/** 试用中的技能正文前缀提示。 */
export const TRIAL_SKILL_NOTICE = '> 试用中，执行时多核对。'

export function decorateSkillBody(body, status) {
  const text = String(body ?? '')
  if (status !== 'trial') return text
  if (text.includes(TRIAL_SKILL_NOTICE)) return text
  // 试用提示必须放在 YAML frontmatter 之后：放在最前面会让技能发现判定「缺 frontmatter」而整条丢弃
  const fm = text.match(/^---\n[\s\S]*?\n---\n/)
  if (fm) {
    const rest = text.slice(fm[0].length).replace(/^\n+/, '')
    return `${fm[0]}\n${TRIAL_SKILL_NOTICE}\n\n${rest}`
  }
  return `${TRIAL_SKILL_NOTICE}\n\n${text}`
}

/**
 * 做梦窗口判定（只看时钟，不看设备）。跨零点窗口（如 23→7）也能正确处理。
 */
export function isWithinDreamWindow(now, { startHour = 0, endHour = 8, timeZone = null } = {}) {
  const hour = localHour(now, timeZone)
  const start = Math.max(0, Math.min(23, Math.trunc(Number(startHour) ?? 0)))
  const end = Math.max(0, Math.min(24, Math.trunc(Number(endHour) ?? 8)))
  if (start === end) return true
  if (start < end) return hour >= start && hour < end
  return hour >= start || hour < end
}

export function localHour(now, timeZone = null) {
  const date = new Date(Number(now))
  if (!timeZone) return date.getHours()
  try {
    const fmt = new Intl.DateTimeFormat('en-US', { hour: 'numeric', hour12: false, timeZone })
    const parsed = Number(fmt.format(date))
    return Number.isFinite(parsed) ? parsed % 24 : date.getHours()
  } catch {
    return date.getHours()
  }
}

export function localDayKey(now, timeZone = null) {
  const date = new Date(Number(now))
  if (!timeZone) {
    return `${date.getFullYear()}-${date.getMonth() + 1}-${date.getDate()}`
  }
  try {
    return new Intl.DateTimeFormat('en-CA', { timeZone, year: 'numeric', month: '2-digit', day: '2-digit' }).format(date)
  } catch {
    return `${date.getFullYear()}-${date.getMonth() + 1}-${date.getDate()}`
  }
}

/**
 * 做梦开跑判定：窗口 + 充电 + 息屏 + 闲置 + 有网 + 无活跃任务 + 今天没做过。
 * 48 小时兜底：只放宽时间窗口，仍需「拿到真实设备状态 + 充电 + 有网 + 闲置」。
 */
export function shouldDream({
  now = Date.now(),
  deviceState = null,
  hasActiveWork = false,
  lastDreamFinishedAt = null,
  lastDreamDayKey = null,
  window = DEFAULT_DREAM_WINDOW,
  idleMs = DREAM_IDLE_MS,
  fallbackAfterMs = DREAM_FALLBACK_AFTER_MS,
} = {}) {
  if (hasActiveWork) return { go: false, reason: 'active-work' }

  // 从没做过梦（没有结束时间）时不算“超过 48 小时”，否则装好当晚之前就会在白天乱跑
  const hasLastDream = Number(lastDreamFinishedAt ?? 0) > 0
  const sinceLast = hasLastDream ? Number(now) - Number(lastDreamFinishedAt) : 0
  const fallback = hasLastDream && sinceLast >= fallbackAfterMs

  const idleOk = deviceState?.idle === true
    || (Number(deviceState?.lastInteractionAt ?? 0) > 0
      && Number(now) - Number(deviceState.lastInteractionAt) >= idleMs)

  if (fallback) {
    // 兜底只放宽“时间窗口/今天没做过/息屏”，真实设备状态、联网、充电与闲置仍然要满足
    if (!deviceState || deviceState.degraded === true) return { go: false, reason: 'no-device-state' }
    if (deviceState.network === false) return { go: false, reason: 'offline' }
    if (deviceState.charging !== true || !idleOk) return { go: false, reason: 'fallback-not-ready' }
    return { go: true, reason: 'fallback-48h' }
  }

  const inWindow = isWithinDreamWindow(now, window)
  if (!inWindow) return { go: false, reason: 'outside-window' }
  if (lastDreamDayKey && lastDreamDayKey === localDayKey(now, window.timeZone)) {
    return { go: false, reason: 'already-dreamed-today' }
  }
  if (!deviceState || deviceState.degraded === true) return { go: false, reason: 'no-device-state' }
  if (deviceState.charging !== true) return { go: false, reason: 'not-charging' }
  if (deviceState.screenOn === true) return { go: false, reason: 'screen-on' }
  if (deviceState.network === false) return { go: false, reason: 'offline' }
  if (!idleOk) return { go: false, reason: 'not-idle' }
  return { go: true, reason: 'scheduled' }
}

/**
 * 回滚判定：样本 ≥5 个任务、信号上升超过 50%。
 * 输入是两台账：做梦前 7 天的（基线）与做梦后 3 天的（观察）。
 */
export function shouldRollback({
  baselineTasks = 0,
  baselineSignals = 0,
  currentTasks = 0,
  currentSignals = 0,
  minTasks = ROLLBACK_MIN_TASKS,
  riseRatio = ROLLBACK_RISE_RATIO,
} = {}) {
  if (currentTasks < minTasks) return { rollback: false, reason: 'insufficient-sample' }
  const baselineRate = baselineTasks > 0 ? baselineSignals / baselineTasks : 0
  const currentRate = currentTasks > 0 ? currentSignals / currentTasks : 0
  if (baselineTasks === 0) {
    // 没有基线时，只有信号确实出现才值得怀疑
    return currentRate > 0
      ? { rollback: true, reason: 'no-baseline-signals-rose', baselineRate, currentRate }
      : { rollback: false, reason: 'no-baseline-no-signal', baselineRate, currentRate }
  }
  if (currentRate > baselineRate * (1 + riseRatio)) {
    return { rollback: true, reason: 'signals-rose', baselineRate, currentRate }
  }
  return { rollback: false, reason: 'signals-stable', baselineRate, currentRate }
}

/**
 * 复盘模型输出的结构校验：不合格就整批丢弃（返回 null），绝不半信半疑写进库。
 */
export function validateReviewOutput(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const memoryHints = []
  for (const item of Array.isArray(raw.memory_hints) ? raw.memory_hints : []) {
    if (!item || typeof item !== 'object') continue
    const text = sanitizeText(item.text ?? item.content ?? '', { maxChars: MAX_MEMORY_HINT_CHARS })
    if (!text || text === '…') continue
    const hintKind = MEMORY_KINDS.includes(item.kind) ? item.kind : null
    memoryHints.push({
      text,
      kind: classifyMemoryKind({ text, hintKind, longTermHint: item.long_term === false ? false : undefined }),
      longTerm: item.long_term === true,
      ttlDays: item.ttl_days === undefined ? null : Math.trunc(Number(item.ttl_days) || 0) || null,
    })
    if (memoryHints.length >= MAX_DRAFT_ITEMS) break
  }

  let skillCandidate = null
  if (raw.skill_candidate && typeof raw.skill_candidate === 'object' && !Array.isArray(raw.skill_candidate)) {
    const name = sanitizeText(raw.skill_candidate.name ?? '', { maxChars: MAX_SKILL_NAME_CHARS })
    const sections = raw.skill_candidate.sections ?? {}
    const pick = (value, max = 1200) => sanitizeText(value ?? '', { maxChars: max })
    const body = {
      entry: pick(sections.entry),
      steps: pick(sections.steps, 2000),
      pitfalls: pick(sections.pitfalls),
      done: pick(sections.done),
      stop: pick(sections.stop),
    }
    const hasContent = Object.values(body).some((value) => value.length > 0)
    if (name && hasContent) {
      skillCandidate = { name, app: sanitizeText(raw.skill_candidate.app ?? '', { maxChars: 40 }), sections: body }
    }
  }

  const appLessons = []
  for (const item of Array.isArray(raw.app_lessons) ? raw.app_lessons : []) {
    if (!item || typeof item !== 'object') continue
    const app = sanitizeText(item.app ?? '', { maxChars: 40 })
    const lesson = sanitizeText(item.lesson ?? item.text ?? '', { maxChars: MAX_APP_LESSON_CHARS })
    if (!app || !lesson) continue
    appLessons.push({ app, lesson })
    if (appLessons.length >= MAX_DRAFT_ITEMS) break
  }

  const skillOutcomes = []
  for (const item of Array.isArray(raw.skill_outcomes) ? raw.skill_outcomes : []) {
    if (!item || typeof item !== 'object') continue
    const name = sanitizeText(item.name ?? item.skill ?? '', { maxChars: MAX_SKILL_NAME_CHARS })
    const outcome = normalizeSkillOutcome(item.outcome ?? item.result)
    if (!name || !outcome) continue
    skillOutcomes.push({ name, outcome })
    if (skillOutcomes.length >= MAX_DRAFT_ITEMS) break
  }

  if (memoryHints.length === 0 && !skillCandidate && appLessons.length === 0 && skillOutcomes.length === 0) {
    return null
  }
  return { memoryHints, skillCandidate, appLessons, skillOutcomes }
}

/**
 * 做梦模型输出校验：只认增 / 改 / 合并 / 归档四类操作，其余丢弃。
 */
export function validateDreamOps(raw, { maxOps = 40 } = {}) {
  if (!raw || typeof raw !== 'object') return null
  const ops = []
  for (const item of Array.isArray(raw.ops) ? raw.ops : []) {
    if (!item || typeof item !== 'object') continue
    const action = String(item.action ?? '').trim()
    if (!['add', 'update', 'merge', 'archive', 'keep'].includes(action)) continue
    const text = sanitizeText(item.text ?? '', { maxChars: MAX_MEMORY_HINT_CHARS })
    if (action !== 'archive' && action !== 'keep' && !text) continue
    ops.push({
      action,
      id: item.id === undefined || item.id === null ? null : Math.trunc(Number(item.id)),
      ids: Array.isArray(item.ids) ? item.ids.map((id) => Math.trunc(Number(id))).filter(Number.isFinite) : [],
      text,
      kind: MEMORY_KINDS.includes(item.kind) ? item.kind : null,
      ttlDays: item.ttl_days === undefined ? null : Math.trunc(Number(item.ttl_days) || 0) || null,
      reason: sanitizeText(item.reason ?? '', { maxChars: 120 }),
    })
    if (ops.length >= maxOps) break
  }
  return ops
}

/**
 * 技能名归一化成技能 id / 文件名。
 * DSH 的技能名必须是 `[a-z0-9-]`，中文名的技能保留可读标题在 frontmatter，
 * 文件名退化成语义哈希，保证既不撞车也不被技能发现丢弃。
 */
export function skillFolderName(name) {
  const raw = String(name ?? '').trim().toLowerCase().replace(/^learned[-_]/, '')
  if (!raw) return ''
  const ascii = raw
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 40)
  if (ascii.length >= 2) return `learned-${ascii}`
  // 全中文等情况：用稳定哈希兜底
  let hash = 5381
  for (const char of raw) hash = ((hash * 33) ^ char.codePointAt(0)) >>> 0
  return `learned-${hash.toString(36).slice(0, 8)}`
}

/** 把复盘给的若干条 App 教训合并成一份正文。 */
export function mergeAppLessons(existingBody, lessons) {
  const lines = new Set()
  for (const line of String(existingBody ?? '').split('\n')) {
    const trimmed = line.replace(/^[-*]\s*/, '').trim()
    if (trimmed) lines.add(trimmed)
  }
  for (const lesson of lessons ?? []) {
    const trimmed = sanitizeText(lesson, { maxChars: MAX_APP_LESSON_CHARS })
    if (trimmed) lines.add(trimmed)
  }
  return [...lines].map((line) => `- ${line}`).join('\n')
}

/** 按 App 聚合草稿里的 lessons。 */
export function groupAppLessons(items) {
  const map = new Map()
  for (const item of items ?? []) {
    const app = String(item?.app ?? '').trim()
    const lesson = String(item?.lesson ?? '').trim()
    if (!app || !lesson) continue
    if (!map.has(app)) map.set(app, [])
    map.get(app).push(lesson)
  }
  return map
}

/**
 * 技能正文五段式渲染（入口 / 步骤 / 容易出错的地方 / 怎样算办成 / 什么时候停下交给你）。
 */
export function renderSkillMarkdown({ name, app = '', status = 'trial', sections = {}, createdAt = new Date(), origin = '' }) {
  const title = String(name ?? '未命名技能').trim()
  const parts = [
    '---',
    `name: ${skillFolderName(title) || 'learned-skill'}`,
    `title: ${title}`,
    `status: ${status}`,
    `source: rsi`,
    `created_at: ${new Date(createdAt).toISOString()}`,
  ]
  // DSH 技能发现要求 frontmatter 必须有 description，否则整条技能会被丢弃
  const description = [sections.entry, sections.done ? `办成标准：${sections.done}` : '']
    .filter(Boolean)
    .join('；')
    .slice(0, 200)
  if (description) parts.push(`description: ${description}`)
  if (app) parts.push(`app: ${app}`)
  if (origin) parts.push(`origin: ${origin}`)
  parts.push('---', '')
  const section = (heading, value) => {
    if (!value) return
    parts.push(`## ${heading}`, String(value).trim(), '')
  }
  section('入口', sections.entry)
  section('步骤', sections.steps)
  section('容易出错的地方', sections.pitfalls)
  section('怎样算办成', sections.done)
  section('什么时候停下交给你', sections.stop)
  if (origin === 'handoff-demo') {
    section('来源', '用户中途亲手接管示范后办成；示范过的那一段优先照用户的做法来，拿不准就再交给用户。')
  }
  section('个人条件', '执行前先对照任务里「自动带入的个人条件」（忌口、出行偏好、常用 App 等），选项与之冲突时以个人条件为准。')
  const body = parts.join('\n')
  return decorateSkillBody(body, status)
}

/** 离线验收：判断新写入的条目是否跟用户明确说过的话冲突（模型给 ids，代码只做白名单过滤）。 */
export function validateConflictIds(raw, allowedIds) {
  const allowed = new Set((allowedIds ?? []).map((id) => Number(id)))
  const out = []
  for (const id of Array.isArray(raw?.conflicting_ids) ? raw.conflicting_ids : []) {
    const num = Number(id)
    if (allowed.has(num) && !out.includes(num)) out.push(num)
  }
  return out
}

/** 敏感词兜底：Skill 正文里不允许出现明文手机号/邮箱/身份证。 */
export function containsSensitiveText(text) {
  for (const re of SENSITIVE_PATTERNS) {
    re.lastIndex = 0
    if (re.test(String(text ?? ''))) return true
  }
  return false
}

/** 做梦学到的前台表达类技能文件名：`frontdesk-learned-xxx`（前缀即受众，前台可见、后台不可见）。 */
export function frontdeskSkillFolderName(name) {
  const base = skillFolderName(String(name ?? '').replace(/^frontdesk[-_](learned[-_])?/i, ''))
  if (!base) return ''
  return `frontdesk-${base}`
}

/** 校验夜间「相处磨合」阶段的输出：只允许合法更新，脱敏并严格限长。 */
export function validateRapportOutput(raw, { maxChars = 600 } = {}) {
  if (!raw || typeof raw !== 'object') return null
  if (raw.changed === false) return { changed: false, body: '' }
  const text = sanitizeText(raw.body ?? '', { maxChars })
  if (!text) return null
  return { changed: true, body: text }
}

// =============================================================================
// 前后台 Skill 受众隔离
// =============================================================================

/**
 * 约定：技能名以 `frontdesk-` 开头的是「前台表达/讲解/呈现/受理决策类」技能，只给前台受理 Agent；
 * 其余（含 `learned-*` 手机操作技能、`phone-app-routing` 等）一律是后台执行类技能，只给 Worker / Subagent。
 */
export const FRONTDESK_SKILL_PREFIX = 'frontdesk-'
export const SKILL_AUDIENCES = Object.freeze(['frontdesk', 'worker'])

export function classifySkillAudience(skillOrName) {
  const name = typeof skillOrName === 'string' ? skillOrName : String(skillOrName?.name ?? '')
  return name.startsWith(FRONTDESK_SKILL_PREFIX) ? 'frontdesk' : 'worker'
}

export function isSkillVisibleTo(skillOrName, audience) {
  if (audience !== 'frontdesk' && audience !== 'worker') return true
  return classifySkillAudience(skillOrName) === audience
}

/** 学到的技能文件（前台 + 后台）在技能根目录里的文件名判定。 */
export function isLearnedSkillFileName(fileName) {
  const name = String(fileName ?? '')
  if (!name.endsWith('.md')) return false
  return name.startsWith('learned-') || name.startsWith('frontdesk-learned-')
}

// =============================================================================
// 前台表达纠偏（当场生效）
// =============================================================================

const COMM_COMPLAINT_RULES = [
  { tag: 'too_abstract', re: /听不懂|看不懂|没听懂|没看懂|太抽象|好抽象|一头雾水|懵了|绕晕|云里雾里|什么鬼|看不明白|听不明白|不明白你/ },
  { tag: 'jargon', re: /掉书袋|别拽|术语|太专业|说人话|讲人话|大白话|别整那些|学术腔|太书面/ },
  { tag: 'too_long', re: /太长|好长|啰嗦|罗嗦|废话|简短点|说重点|长话短说|太多了/ },
  { tag: 'want_visual', re: /画(个|张)?图|用图|图解|画出来|可视化|示意图|流程图|做个页面|交互/ },
  { tag: 'want_example', re: /举(个)?例子?|打个比方|比喻一下|举例/ },
  { tag: 'tone', re: /别这么(说话|严肃|客气)|别装|太官方|太生硬|别说教|别教育我/ },
]
const COMM_REPHRASE_RE = /换(个|种)?(说法|讲法|方式)|重新讲|再讲一遍|简单点|通俗点|浅显点|讲简单/
const COMM_PRAISE_RE = /(懂了|秒懂|明白了|清楚多了|这下懂|终于懂|好懂|讲得(好|清楚|明白)|这样讲(好|很好|挺好|就对了)|就这样讲|以后都这样|这个比喻好|图很清楚|这个图好)/
const COMM_LONG_TERM_RE = /以后|下次|每次|一直|总是|老是|又|还是这样|别再/

/**
 * 识别用户对「刚才那段讲法」的当场反馈（纯规则，零模型调用，可在回复前同步判定）。
 * 返回 { polarity: 'complaint' | 'praise' | null, tags, longTerm }。
 */
export function detectCommunicationFeedback(text) {
  const raw = String(text ?? '').trim()
  if (!raw || raw.length > 200) return { polarity: null, tags: [], longTerm: false }
  const tags = COMM_COMPLAINT_RULES.filter((rule) => rule.re.test(raw)).map((rule) => rule.tag)
  if (tags.length === 0 && COMM_REPHRASE_RE.test(raw)) tags.push('too_abstract')
  const longTerm = COMM_LONG_TERM_RE.test(raw)
  if (tags.length > 0) return { polarity: 'complaint', tags: [...new Set(tags)], longTerm }
  if (COMM_PRAISE_RE.test(raw) && !/不懂|没懂|不明白/.test(raw)) return { polarity: 'praise', tags: [], longTerm }
  return { polarity: null, tags: [], longTerm: false }
}

const COMPLAINT_DIRECTIVES = {
  too_abstract: '讲知识时先用他熟悉的生活例子打比方，再一步步引到概念；不要一上来就给定义',
  jargon: '少用专业术语；非用不可时紧跟一句大白话解释，绝不掉书袋',
  too_long: '先一句话给结论，再给最多 3 条要点，能短就短',
  want_visual: '结构/流程/关系类内容优先用 ```mermaid 图解或 ```html 交互小页面呈现，再配一句话说明',
  want_example: '每个抽象点都配一个具体例子',
  tone: '语气像熟人聊天，别说教、别打官腔',
}

/** 把吐槽翻译成一条「以后就这么讲」的相处要求（确定性模板，保证当场就能写库生效）。 */
export function buildCommunicationDirective(feedback, { assistantText = '' } = {}) {
  if (!feedback || !feedback.polarity) return ''
  if (feedback.polarity === 'complaint') {
    const parts = (feedback.tags ?? []).map((tag) => COMPLAINT_DIRECTIVES[tag]).filter(Boolean)
    return sanitizeText(parts.join('；'), { maxChars: 150 })
  }
  const styles = describeExplanationStyle(assistantText)
  if (styles.length === 0) return ''
  return sanitizeText(`他明确认可这种讲法，继续保持：${styles.join('、')}`, { maxChars: 150 })
}

const STYLE_LABELS = {
  diagram: '用 mermaid 图解',
  html: '用交互式 HTML 小页面演示',
  analogy: '用生活中的比方嫁接新概念',
  steps: '分步骤一步步讲',
  example: '先举具体例子',
  short: '结论先行、短句',
}

/** 粗粒度识别一段助手回复用了哪些讲法（用于「被夸了就记住这种讲法」）。 */
export function describeExplanationStyle(assistantText) {
  const text = String(assistantText ?? '')
  if (!text.trim()) return []
  const out = []
  if (/```mermaid/i.test(text)) out.push(STYLE_LABELS.diagram)
  if (/```(html|html-widget|generative-ui)/i.test(text)) out.push(STYLE_LABELS.html)
  if (/就像|好比|好像|相当于|打个比方|比如说你/.test(text)) out.push(STYLE_LABELS.analogy)
  if (/(第一步|第二步|^\s*1[.、]\s)/m.test(text)) out.push(STYLE_LABELS.steps)
  if (/举个例子|例如|比如/.test(text) && !out.includes(STYLE_LABELS.analogy)) out.push(STYLE_LABELS.example)
  if (out.length === 0 && text.length <= 120) out.push(STYLE_LABELS.short)
  return out
}

// =============================================================================
// 受理 / 派活分寸
// =============================================================================

const OVER_DISPATCH_RE = /(直接(说|告诉我|回答|讲)就(行|好|可以)|不用派|别派|不需要后台|干嘛(要)?派|怎么又(去)?派|这点小事|你直接答)/
const UNDER_DISPATCH_RE = /(你(去|帮我)(弄|办|操作|搞定|点)|直接帮我(弄|办|操作|下单|订)|你怎么不(去)?(做|办|弄)|动手啊|别光说)/
const MISSING_CONTEXT_RE = /(我(不是|早就|之前|都)(说|讲|告诉)过|你忘了我|都说了我|我说过我|又忘了|记不住吗)/

/** 识别用户对「直接答 vs 派后台 / 派活漏了条件」的负反馈。 */
export function detectDispatchFeedback(text) {
  const raw = String(text ?? '').trim()
  if (!raw || raw.length > 200) return { kind: null }
  if (MISSING_CONTEXT_RE.test(raw)) return { kind: 'missing_context' }
  if (OVER_DISPATCH_RE.test(raw)) return { kind: 'over_dispatch' }
  if (UNDER_DISPATCH_RE.test(raw)) return { kind: 'under_dispatch' }
  return { kind: null }
}

export function buildDispatchDirective(kind, { text = '', topic = '' } = {}) {
  const about = sanitizeText(topic || '', { maxChars: 40 })
  const scope = about ? `（如「${about}」这类）` : ''
  if (kind === 'over_dispatch') return `简单问答${scope}直接在聊天里答，不要派后台`
  if (kind === 'under_dispatch') return `他要的是「动手办成」${scope}，别光给建议，果断 task_dispatch 派后台去办`
  if (kind === 'missing_context') {
    const said = sanitizeText(String(text ?? '').replace(MISSING_CONTEXT_RE, '').replace(/^[，,。！!\s]+/, ''), { maxChars: 60 })
    return said
      ? `派活和回答前先对照他说过的条件：${said}`
      : '派活和回答前先对照记忆里他说过的个人条件，写进 brief'
  }
  return ''
}

// =============================================================================
// 个人条件稳定带入（派活 / 手机技能执行）
// =============================================================================

export const PERSONAL_DOMAINS = Object.freeze({
  food: { task: /吃|外卖|点餐|餐厅|饭|奶茶|咖啡|美团|饿了么|订餐|菜|早餐|午餐|晚餐|夜宵/, memory: /吃|忌口|过敏|口味|辣|素|清淡|海鲜|香菜|奶|糖|餐|饮食|咖啡|茶/ },
  travel: { task: /打车|叫车|滴滴|出行|机票|航班|火车|高铁|酒店|导航|地图|行程|旅游|出差|订票/, memory: /打车|专车|快车|拼车|座位|靠窗|过道|航司|酒店|出行|晕车|高铁|飞机|里程|会员/ },
  shopping: { task: /买|购物|下单|淘宝|京东|拼多多|快递|收货/, memory: /尺码|品牌|收货|快递|预算|不买|喜欢的牌子|颜色/ },
  schedule: { task: /闹钟|日程|日历|会议|提醒|约/, memory: /起床|作息|上班|会议|周末|不要打扰|勿扰|午休/ },
  apps: { task: /app|App|应用|打开|手机/, memory: /常用|习惯用|用.*(app|App|应用)|默认用/ },
})

/**
 * 从长期记忆里挑出跟本次诉求相关的个人条件（忌口、出行偏好、常用 App 等）。
 * 纯函数：输入记忆数组 + 诉求文本，输出要带入后台的条目（最多 max 条）。
 */
export function selectRelevantPersonalConditions(memories, text, { max = 6 } = {}) {
  const raw = String(text ?? '')
  const domains = Object.entries(PERSONAL_DOMAINS).filter(([, d]) => d.task.test(raw))
  const picked = []
  for (const memory of memories ?? []) {
    if (!memory || !memory.content) continue
    if (memory.status && memory.status !== 'active') continue
    const content = String(memory.content)
    const longTermPref = ['preference', 'habit'].includes(memory.kind)
    const domainHit = domains.some(([, d]) => d.memory.test(content))
    if (domainHit || (longTermPref && /过敏|忌口|不吃|不能/.test(content))) {
      picked.push(memory)
    }
    if (picked.length >= max) break
  }
  return picked
}

export function formatPersonalConditions(memories) {
  if (!Array.isArray(memories) || memories.length === 0) return ''
  return memories.map((m) => `- ${sanitizeText(m.content, { maxChars: MAX_MEMORY_HINT_CHARS })}`).join('\n')
}

// =============================================================================
// 人工接管示范 → 技能提炼门槛
// =============================================================================

/**
 * 技能候选是否收：
 * - 全自动办成且手机步骤 ≥3（原规则）；
 * - 或用户中途人工接管示范、最终仍然办成（接管 ≥1 次，且示范 + 自动步骤合计 ≥2）——这是最高价值的教学样本。
 */
export function shouldAcceptSkillCandidate({ status, phoneSteps = 0, handoffCount = 0, demoCount = 0 } = {}) {
  if (status !== 'ready') return { accept: false, source: null }
  const steps = Math.max(0, Number(phoneSteps) || 0)
  if (Number(handoffCount) > 0 && steps + Math.max(0, Number(demoCount) || 0) >= 2) {
    return { accept: true, source: 'handoff-demo' }
  }
  if (steps >= 3) return { accept: true, source: 'auto' }
  return { accept: false, source: null }
}

// =============================================================================
// 阶段性生活主线（有时效，到期自动归档）
// =============================================================================

export const DEFAULT_LIFE_THREAD_DAYS = 14
export const MAX_LIFE_THREAD_DAYS = 90

const LIFE_SCOPE_RULES = [
  { re: /今天|今晚/, days: 1 },
  { re: /明天|后天/, days: 3 },
  { re: /这周|本周|这个星期|这礼拜|周末/, days: 7 },
  { re: /下周|下个星期|下礼拜/, days: 14 },
  { re: /这个月|本月|月底|这几周/, days: 30 },
  { re: /下个?月/, days: 45 },
  { re: /今年|年底|这学期|这半年/, days: 90 },
  { re: /最近|这段时间|这阵子|近期/, days: 14 },
]
const LIFE_ACTIVITY_RE = /准备|在找|要去|去(趟)?[\u4e00-\u9fa5A-Za-z]{1,6}(玩|旅游|出差|旅行)|出差|旅游|旅行|面试|考试|搬家|装修|减肥|健身|备考|备婚|结婚|生孩子|怀孕|住院|养病|找工作|跳槽|实习|毕业|开学|报名|复习|冲刺|上火|感冒|生病/
const LIFE_PLAN_RE = /在|要|打算|计划|准备|得|会/

/**
 * 从一句生活化的话里识别「阶段性生活主线」（这周在准备面试 / 下月去日本）。
 * 返回 { title, horizonDays, expiresAt } 或 null。纯规则，保证没有模型也能接进记忆闭环。
 */
export function extractLifeThreadCandidate(text, now = Date.now()) {
  const raw = String(text ?? '').trim()
  if (!raw || raw.length > 160) return null
  if (/[?？吗]$/.test(raw) && !/我/.test(raw)) return null
  if (!LIFE_ACTIVITY_RE.test(raw) || !LIFE_PLAN_RE.test(raw)) return null
  const scope = LIFE_SCOPE_RULES.find((rule) => rule.re.test(raw))
  if (!scope) return null
  const sentence = raw.split(/[。！!；;\n]/).find((part) => LIFE_ACTIVITY_RE.test(part)) ?? raw
  const title = sanitizeText(sentence.replace(/^(我|嗯|哎|唉|对了|另外)[，,\s]*/, '').trim(), { maxChars: 40 })
  if (!title) return null
  const horizonDays = clampLifeThreadDays(scope.days)
  return { title, horizonDays, expiresAt: Number(now) + horizonDays * DAY_MS }
}

export function clampLifeThreadDays(days) {
  const value = Math.trunc(Number(days))
  if (!Number.isFinite(value) || value <= 0) return DEFAULT_LIFE_THREAD_DAYS
  return Math.min(MAX_LIFE_THREAD_DAYS, Math.max(1, value))
}

export function isLifeThreadExpired(thread, now = Date.now()) {
  if (!thread) return true
  if (thread.expiresAt === null || thread.expiresAt === undefined) return false
  return Number(thread.expiresAt) <= Number(now)
}

// =============================================================================
// 主动关怀 / 提醒的「采纳 / 忽略 / 嫌烦」收敛
// =============================================================================

export const PROACTIVE_OUTCOMES = Object.freeze(['adopted', 'ignored', 'annoyed'])
export const PROACTIVE_IGNORE_AFTER_MS = 30 * 60 * 1000
export const PROACTIVE_REPLY_WINDOW_MS = 10 * 60 * 1000

const PROACTIVE_ANNOYED_RE = /(别烦|好烦|烦死|烦不烦|很烦|真烦|别吵|吵死|闭嘴|安静点|别老(是)?(提醒|弹|发|说|打扰)|不用(你)?提醒|少(打扰|说话|提醒)|别打扰|别(再)?推送|别(再)?弹|别多管|多管闲事|没问你)/

export function detectProactiveFeedback(text) {
  const raw = String(text ?? '').trim()
  if (!raw) return null
  return PROACTIVE_ANNOYED_RE.test(raw) ? 'annoyed' : null
}

export function normalizeProactiveOutcome(value) {
  const raw = String(value ?? '').trim().toLowerCase()
  if (['adopted', 'adopt', 'useful', 'helpful', 'accepted', 'clicked', 'opened'].includes(raw)) return 'adopted'
  if (['ignored', 'ignore', 'dismissed', 'swiped', 'expired'].includes(raw)) return 'ignored'
  if (['annoyed', 'annoying', 'mute', 'stop', 'disliked'].includes(raw)) return 'annoyed'
  return null
}

/**
 * 由最近 14 天的主动触达结果算出「何时该开口、何时该闭嘴」（纯函数，可单测）：
 * - 3 天内明确嫌烦 → muted（静音到嫌烦后 24h）；
 * - 样本 ≥4 且忽略+嫌烦占比 ≥60% → quiet（最少间隔 2 小时，且只在高优先级时弹通知）；
 * - 采纳率 ≥50%（样本 ≥3）→ engaged（最少间隔 5 分钟）；
 * - 其余 normal（最少间隔 20 分钟）。
 * 同时学出「安静时段」：某个小时累计 ≥2 次忽略/嫌烦且从未被采纳。
 */
export function computeProactivePolicy(events, now = Date.now(), { windowMs = 14 * DAY_MS, timeZone = null } = {}) {
  const since = Number(now) - windowMs
  const recent = (events ?? []).filter((ev) => Number(ev?.createdAt ?? 0) >= since && PROACTIVE_OUTCOMES.includes(ev?.outcome))
  const adopted = recent.filter((ev) => ev.outcome === 'adopted').length
  const ignored = recent.filter((ev) => ev.outcome === 'ignored').length
  const annoyedEvents = recent.filter((ev) => ev.outcome === 'annoyed')
  const total = recent.length

  const hourStats = new Map()
  for (const ev of recent) {
    const hour = localHour(ev.createdAt, timeZone)
    const stat = hourStats.get(hour) ?? { neg: 0, pos: 0 }
    if (ev.outcome === 'adopted') stat.pos += 1
    else stat.neg += 1
    hourStats.set(hour, stat)
  }
  const quietHours = [...hourStats.entries()]
    .filter(([, stat]) => stat.neg >= 2 && stat.pos === 0)
    .map(([hour]) => hour)
    .sort((a, b) => a - b)

  const stats = { total, adopted, ignored, annoyed: annoyedEvents.length }
  const lastAnnoyedAt = annoyedEvents.reduce((max, ev) => Math.max(max, Number(ev.resolvedAt ?? ev.createdAt ?? 0)), 0)
  if (lastAnnoyedAt > 0 && Number(now) - lastAnnoyedAt < 3 * DAY_MS) {
    return { level: 'muted', minIntervalMs: 6 * 60 * 60 * 1000, mutedUntil: lastAnnoyedAt + DAY_MS, quietHours, stats }
  }
  if (total >= 4 && (ignored + annoyedEvents.length) / total >= 0.6) {
    return { level: 'quiet', minIntervalMs: 2 * 60 * 60 * 1000, mutedUntil: null, quietHours, stats }
  }
  if (total >= 3 && adopted / total >= 0.5) {
    return { level: 'engaged', minIntervalMs: 5 * 60 * 1000, mutedUntil: null, quietHours, stats }
  }
  return { level: 'normal', minIntervalMs: 20 * 60 * 1000, mutedUntil: null, quietHours, stats }
}

/**
 * 这一次主动触达要不要真的弹出来打扰用户。
 */
export function decideProactiveDelivery(policy, { now = Date.now(), lastNotifiedAt = 0, priority = 'normal', timeZone = null } = {}) {
  const p = policy ?? { level: 'normal', minIntervalMs: 20 * 60 * 1000, quietHours: [] }
  if (p.level === 'muted' && (!p.mutedUntil || Number(now) < Number(p.mutedUntil))) return { notify: false, reason: 'muted' }
  if (Array.isArray(p.quietHours) && p.quietHours.includes(localHour(now, timeZone))) return { notify: false, reason: 'quiet-hour' }
  if (p.level === 'quiet' && priority !== 'urgent') return { notify: false, reason: 'quiet-level' }
  const gap = Number(now) - Number(lastNotifiedAt ?? 0)
  if (Number(lastNotifiedAt) > 0 && gap < Number(p.minIntervalMs ?? 0)) return { notify: false, reason: 'too-soon' }
  return { notify: true, reason: p.level }
}

export function formatProactivePolicyHint(policy) {
  if (!policy) return ''
  if (policy.level === 'muted') return '用户最近明确嫌主动提醒烦：除非他叫你，否则闭嘴；必须开口时只说 1 句。'
  if (policy.level === 'quiet') return '用户最近大多忽略主动提醒：只在真正要紧时开口，1 句以内。'
  if (policy.level === 'engaged') return '用户经常采纳主动提醒：可以适度主动，但仍保持简短。'
  return ''
}

// =============================================================================
// 负反馈信号口径（自动回滚只看负信号，夸奖/采纳不算）
// =============================================================================

export const NEGATIVE_SIGNAL_KINDS = Object.freeze([
  'correction',
  'repeat',
  'interrupt',
  'communication_complaint',
  'dispatch_feedback',
  'proactive_annoyed',
  'proactive_ignored',
])

// =============================================================================
// 前台对话复盘 / 做梦产出的校验
// =============================================================================

function pickText(value, max) {
  return sanitizeText(value ?? '', { maxChars: max })
}

/** 前台纯聊天 / 旁听复盘输出校验：不合格整批丢弃。 */
export function validateConversationReviewOutput(raw, now = Date.now()) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const memoryHints = []
  for (const item of Array.isArray(raw.memory_hints) ? raw.memory_hints : []) {
    if (!item || typeof item !== 'object') continue
    const text = pickText(item.text ?? item.content, MAX_MEMORY_HINT_CHARS)
    if (!text || text === '…') continue
    const hintKind = MEMORY_KINDS.includes(item.kind) ? item.kind : null
    memoryHints.push({
      text,
      kind: classifyMemoryKind({ text, hintKind, longTermHint: item.long_term === false ? false : undefined }),
      longTerm: item.long_term === true,
      ttlDays: item.ttl_days === undefined ? null : Math.trunc(Number(item.ttl_days) || 0) || null,
    })
    if (memoryHints.length >= MAX_DRAFT_ITEMS) break
  }
  const lifeThreads = []
  for (const item of Array.isArray(raw.life_threads) ? raw.life_threads : []) {
    if (!item || typeof item !== 'object') continue
    const title = pickText(item.title ?? item.text, 40)
    if (!title) continue
    const horizonDays = clampLifeThreadDays(item.horizon_days ?? item.days)
    lifeThreads.push({ title, detail: pickText(item.detail, 120), horizonDays, expiresAt: Number(now) + horizonDays * DAY_MS })
    if (lifeThreads.length >= MAX_DRAFT_ITEMS) break
  }
  let expressionSkill = null
  const es = raw.expression_skill
  if (es && typeof es === 'object' && !Array.isArray(es)) {
    const name = pickText(es.name, MAX_SKILL_NAME_CHARS)
    const sections = {
      when: pickText(es.when, 300),
      do: pickText(es.do, 800),
      avoid: pickText(es.avoid, 400),
      example: pickText(es.example, 600),
    }
    if (name && (sections.when || sections.do)) expressionSkill = { name, sections }
  }
  const dispatchLessons = []
  for (const item of Array.isArray(raw.dispatch_lessons) ? raw.dispatch_lessons : []) {
    if (!item || typeof item !== 'object') continue
    const lesson = pickText(item.lesson ?? item.text, 120)
    const kind = ['over_dispatch', 'under_dispatch', 'missing_context'].includes(item.kind) ? item.kind : 'general'
    if (!lesson) continue
    dispatchLessons.push({ kind, lesson })
    if (dispatchLessons.length >= MAX_DRAFT_ITEMS) break
  }
  if (memoryHints.length === 0 && lifeThreads.length === 0 && !expressionSkill && dispatchLessons.length === 0) return null
  return { memoryHints, lifeThreads, expressionSkill, dispatchLessons }
}

/** 做梦「前台技能」步骤的模型输出校验。 */
export function validateFrontdeskSkillOutput(raw, { maxSkills = 3 } = {}) {
  if (!raw || typeof raw !== 'object') return null
  const skills = []
  for (const item of Array.isArray(raw.skills) ? raw.skills : []) {
    if (!item || typeof item !== 'object') continue
    const name = pickText(item.name, MAX_SKILL_NAME_CHARS)
    const sections = {
      when: pickText(item.when, 300),
      do: pickText(item.do, 1000),
      avoid: pickText(item.avoid, 400),
      example: pickText(item.example, 600),
    }
    if (!name || (!sections.when && !sections.do)) continue
    skills.push({ name, sections })
    if (skills.length >= maxSkills) break
  }
  const playbook = pickText(raw.dispatch_playbook ?? '', 400)
  return { skills, playbook }
}

/** 前台表达类技能正文四段式（什么时候用 / 怎么讲 / 别这样 / 对照例子）。 */
export function renderFrontdeskSkillMarkdown({ name, status = 'trial', sections = {}, createdAt = new Date() }) {
  const title = String(name ?? '前台表达技能').trim()
  const folder = frontdeskSkillFolderName(title) || 'frontdesk-learned-skill'
  const description = [sections.when, sections.do].filter(Boolean).join('；').replace(/\s+/g, ' ').slice(0, 200)
  const parts = [
    '---',
    `name: ${folder}`,
    `title: ${JSON.stringify(title)}`,
    `status: ${status}`,
    'audience: frontdesk',
    'source: rsi',
    `created_at: ${new Date(createdAt).toISOString()}`,
    `description: ${JSON.stringify(description || '前台表达方式技能')}`,
    '---',
    '',
  ]
  const section = (heading, value) => {
    if (!value) return
    parts.push(`## ${heading}`, String(value).trim(), '')
  }
  section('什么时候用', sections.when)
  section('怎么讲', sections.do)
  section('别这样', sections.avoid)
  section('对照例子', sections.example)
  return decorateSkillBody(parts.join('\n'), status)
}
