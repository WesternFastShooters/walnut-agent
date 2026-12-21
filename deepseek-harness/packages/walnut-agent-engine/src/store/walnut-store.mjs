import { createHash, randomBytes } from 'node:crypto'
import { mkdirSync } from 'node:fs'
import { dirname } from 'node:path'
import { DatabaseSync } from 'node:sqlite'

import { isSameEvidence, MEMORY_KINDS, normalizeMemoryText } from '../rsi/rules.mjs'

export const EVERYTHING_CHANNEL_ID = 'everything'
export const DEFAULT_CORE_MEMORY_CHAR_LIMIT = 4000
export const DEFAULT_RAPPORT_CHAR_LIMIT = 600
export const USER_MEMORY_KINDS = Object.freeze(['fact', 'preference', 'habit', 'person', 'recent_state'])
const ALLOWED_MEMORY_KINDS = new Set([...MEMORY_KINDS, ...USER_MEMORY_KINDS])

const SCHEMA_SQL = `
PRAGMA journal_mode = WAL;
PRAGMA busy_timeout = 5000;
PRAGMA synchronous = NORMAL;
PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS channels (
  id TEXT PRIMARY KEY,
  name TEXT NOT NULL,
  description TEXT NOT NULL DEFAULT '',
  parent_id TEXT REFERENCES channels(id) ON DELETE CASCADE,
  dsh_session_id TEXT NOT NULL UNIQUE,
  window_start_message_id INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS messages (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  channel_id TEXT NOT NULL REFERENCES channels(id) ON DELETE CASCADE,
  role TEXT NOT NULL CHECK (role IN ('user', 'assistant', 'system')),
  content TEXT NOT NULL,
  meta TEXT,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_messages_channel_id
  ON messages (channel_id, id DESC);

CREATE TABLE IF NOT EXISTS memories (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  content TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS summaries (
  id TEXT PRIMARY KEY,
  channel_id TEXT REFERENCES channels(id) ON DELETE SET NULL,
  title TEXT NOT NULL,
  content TEXT NOT NULL DEFAULT '',
  pinned INTEGER NOT NULL DEFAULT 0,
  updated_by TEXT NOT NULL DEFAULT 'agent' CHECK (updated_by IN ('user', 'agent')),
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_summaries_updated
  ON summaries (pinned DESC, updated_at DESC);

CREATE TABLE IF NOT EXISTS summary_cursors (
  channel_id TEXT PRIMARY KEY REFERENCES channels(id) ON DELETE CASCADE,
  last_message_id INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS tasks (
  id TEXT PRIMARY KEY,
  channel_id TEXT NOT NULL REFERENCES channels(id) ON DELETE CASCADE,
  title TEXT NOT NULL,
  brief TEXT NOT NULL DEFAULT '',
  origin_message TEXT NOT NULL DEFAULT '',
  origin_message_id INTEGER,
  delivery TEXT NOT NULL DEFAULT 'todo'
    CHECK (delivery IN ('todo', 'chat')),
  card_type TEXT,
  status TEXT NOT NULL DEFAULT 'working'
    CHECK (status IN ('queued', 'working', 'needs_input', 'ready', 'failed', 'stopped')),
  latest_report TEXT NOT NULL DEFAULT '',
  question TEXT,
  artifacts TEXT NOT NULL DEFAULT '[]',
  checklist TEXT NOT NULL DEFAULT '[]',
  runs_count INTEGER NOT NULL DEFAULT 0,
  dsh_session_id TEXT,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_tasks_status_updated
  ON tasks (status, updated_at DESC);

CREATE TABLE IF NOT EXISTS task_reports (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  task_id TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
  state TEXT NOT NULL CHECK (state IN ('progress', 'needs_input', 'ready', 'failed')),
  message TEXT NOT NULL DEFAULT '',
  summary TEXT NOT NULL DEFAULT '',
  question TEXT,
  artifacts TEXT NOT NULL DEFAULT '[]',
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_task_reports_task
  ON task_reports (task_id, id DESC);

-- ---------------------------------------------------------------------------
-- RSI（静默自进化）：草稿本 / 隐式信号 / 手机轨迹 / 技能与 App 记录 / 快照 / 运行断点
-- ---------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS rsi_drafts (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  task_id TEXT,
  channel_id TEXT,
  kind TEXT NOT NULL,
  payload TEXT NOT NULL DEFAULT '{}',
  status TEXT NOT NULL DEFAULT 'pending',
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rsi_drafts_status
  ON rsi_drafts (status, id ASC);

CREATE TABLE IF NOT EXISTS rsi_signals (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  kind TEXT NOT NULL,
  task_id TEXT,
  channel_id TEXT,
  detail TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rsi_signals_created
  ON rsi_signals (created_at DESC);

CREATE TABLE IF NOT EXISTS phone_traces (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  task_id TEXT,
  tool TEXT NOT NULL,
  app_name TEXT NOT NULL DEFAULT '',
  target TEXT NOT NULL DEFAULT '',
  ok INTEGER NOT NULL DEFAULT 1,
  error_code TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_phone_traces_task
  ON phone_traces (task_id, id ASC);

CREATE TABLE IF NOT EXISTS skill_records (
  name TEXT PRIMARY KEY,
  path TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'trial',
  success_count INTEGER NOT NULL DEFAULT 0,
  fail_count INTEGER NOT NULL DEFAULT 0,
  outcomes TEXT NOT NULL DEFAULT '[]',
  last_outcome_at INTEGER,
  archived_at INTEGER,
  rsi_run_id INTEGER,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS app_notes (
  app TEXT PRIMARY KEY,
  body TEXT NOT NULL DEFAULT '',
  previous_body TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'trial',
  success_count INTEGER NOT NULL DEFAULT 0,
  fail_count INTEGER NOT NULL DEFAULT 0,
  archived_at INTEGER,
  rsi_run_id INTEGER,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS rsi_snapshots (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  run_id INTEGER NOT NULL,
  payload TEXT NOT NULL DEFAULT '{}',
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rsi_snapshots_run
  ON rsi_snapshots (run_id);

CREATE TABLE IF NOT EXISTS rsi_runs (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  trigger TEXT NOT NULL DEFAULT 'schedule',
  phase TEXT NOT NULL DEFAULT 'snapshot',
  status TEXT NOT NULL DEFAULT 'running',
  rollback_status TEXT NOT NULL DEFAULT 'none',
  notes TEXT NOT NULL DEFAULT '{}',
  started_at INTEGER NOT NULL,
  finished_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_rsi_runs_started
  ON rsi_runs (started_at DESC);

CREATE TABLE IF NOT EXISTS rapport_note (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  body TEXT NOT NULL DEFAULT '',
  user_directives TEXT NOT NULL DEFAULT '',
  version INTEGER NOT NULL DEFAULT 0,
  source TEXT NOT NULL DEFAULT 'dream' CHECK (source IN ('user', 'dream')),
  rsi_run_id INTEGER,
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS ambient_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  event_id TEXT NOT NULL,
  kind TEXT NOT NULL,
  source TEXT NOT NULL DEFAULT '',
  speaker TEXT NOT NULL DEFAULT 'unknown',
  text TEXT NOT NULL DEFAULT '',
  metadata TEXT NOT NULL DEFAULT '{}',
  timestamp_ms INTEGER NOT NULL,
  consumed_by TEXT,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_ambient_events_ts
  ON ambient_events (timestamp_ms DESC);

-- 阶段性生活主线（有时效，到期自动归档）
CREATE TABLE IF NOT EXISTS life_threads (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  title TEXT NOT NULL,
  detail TEXT NOT NULL DEFAULT '',
  source TEXT NOT NULL DEFAULT 'chat',
  status TEXT NOT NULL DEFAULT 'active',
  evidence_count INTEGER NOT NULL DEFAULT 1,
  expires_at INTEGER,
  rsi_run_id INTEGER,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_life_threads_status
  ON life_threads (status, expires_at);

-- 前台受理分寸 / 主动开口分寸等「可立即生效 + 夜间整理」的小笔记（与 rapport_note 同构，按 key 区分）
CREATE TABLE IF NOT EXISTS rsi_notes (
  key TEXT PRIMARY KEY,
  body TEXT NOT NULL DEFAULT '',
  user_directives TEXT NOT NULL DEFAULT '',
  version INTEGER NOT NULL DEFAULT 0,
  source TEXT NOT NULL DEFAULT 'dream',
  rsi_run_id INTEGER,
  updated_at INTEGER NOT NULL
);

-- 主动触达台账：每次主动开口及用户的采纳 / 忽略 / 嫌烦结果
CREATE TABLE IF NOT EXISTS proactive_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  cue_id TEXT NOT NULL UNIQUE,
  channel_id TEXT,
  message_id INTEGER,
  trigger TEXT NOT NULL DEFAULT '',
  headline TEXT NOT NULL DEFAULT '',
  notified INTEGER NOT NULL DEFAULT 1,
  outcome TEXT,
  resolved_at INTEGER,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_proactive_events_created
  ON proactive_events (created_at DESC);

CREATE TABLE IF NOT EXISTS rsi_kv (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL DEFAULT '',
  rsi_run_id INTEGER,
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS traces (
  trace_id TEXT PRIMARY KEY,
  root_kind TEXT NOT NULL DEFAULT 'chat',
  channel_id TEXT NOT NULL DEFAULT '',
  task_id TEXT NOT NULL DEFAULT '',
  session_id TEXT NOT NULL DEFAULT '',
  title TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'running',
  has_error INTEGER NOT NULL DEFAULT 0,
  has_anomaly INTEGER NOT NULL DEFAULT 0,
  error_summary TEXT NOT NULL DEFAULT '',
  started_at INTEGER NOT NULL,
  ended_at INTEGER,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_traces_updated
  ON traces (updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_traces_task
  ON traces (task_id, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_traces_flags
  ON traces (has_error, has_anomaly, updated_at DESC);

CREATE TABLE IF NOT EXISTS trace_spans (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  span_id TEXT NOT NULL UNIQUE,
  trace_id TEXT NOT NULL,
  parent_span_id TEXT NOT NULL DEFAULT '',
  actor TEXT NOT NULL DEFAULT 'agent',
  kind TEXT NOT NULL DEFAULT 'event',
  name TEXT NOT NULL DEFAULT '',
  session_id TEXT NOT NULL DEFAULT '',
  session_seq INTEGER,
  task_id TEXT NOT NULL DEFAULT '',
  call_id TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'running',
  error_code TEXT NOT NULL DEFAULT '',
  error_message TEXT NOT NULL DEFAULT '',
  input_summary TEXT NOT NULL DEFAULT '',
  output_summary TEXT NOT NULL DEFAULT '',
  evidence_json TEXT NOT NULL DEFAULT '{}',
  started_at INTEGER NOT NULL,
  ended_at INTEGER,
  duration_ms INTEGER
);

CREATE INDEX IF NOT EXISTS idx_trace_spans_trace
  ON trace_spans (trace_id, id ASC);

CREATE INDEX IF NOT EXISTS idx_trace_spans_call
  ON trace_spans (call_id);

CREATE INDEX IF NOT EXISTS idx_trace_spans_task
  ON trace_spans (task_id, id ASC);

CREATE TABLE IF NOT EXISTS social_sessions (
  id TEXT PRIMARY KEY,
  channel_id TEXT NOT NULL,
  mode TEXT NOT NULL DEFAULT 'passive',
  status TEXT NOT NULL DEFAULT 'active',
  scene_card TEXT NOT NULL DEFAULT '',
  summary TEXT NOT NULL DEFAULT '',
  summary_cursor_turn_id INTEGER NOT NULL DEFAULT 0,
  handoff_summary TEXT NOT NULL DEFAULT '',
  started_at INTEGER NOT NULL,
  ended_at INTEGER
);

CREATE TABLE IF NOT EXISTS social_turns (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  session_id TEXT NOT NULL,
  speaker_kind TEXT NOT NULL,
  speaker_label TEXT,
  speaker_note TEXT,
  text TEXT NOT NULL,
  origin TEXT NOT NULL,
  chat_message_id INTEGER,
  started_ms INTEGER,
  ended_ms INTEGER,
  created_at INTEGER NOT NULL,
  FOREIGN KEY(session_id) REFERENCES social_sessions(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_social_turns_session
  ON social_turns (session_id, id);

CREATE TABLE IF NOT EXISTS consents (
  key TEXT PRIMARY KEY,
  version INTEGER NOT NULL,
  granted INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
`

function safeJsonParse(raw, fallback = null) {
  if (raw === null || raw === undefined || raw === '') return fallback
  try {
    const parsed = JSON.parse(raw)
    return parsed === undefined ? fallback : parsed
  } catch {
    return fallback
  }
}

function slugifyId(prefix, raw) {
  const clean = String(raw ?? '')
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 32)
  const suffix = randomBytes(4).toString('hex')
  return clean ? `${prefix}-${clean}-${suffix}` : `${prefix}-${suffix}`
}

function sanitizeAsciiSessionPart(raw) {
  const str = String(raw ?? '').trim()
  if (/^[A-Za-z0-9_-]+$/.test(str)) return str
  const ascii = str
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 24)
  const hash = createHash('sha256').update(str).digest('hex').slice(0, 8)
  return ascii ? `${ascii}-${hash}` : hash
}

const NON_PRINTABLE_ASCII_RE = /[^\x21-\x7E]/

function formatMemoryDate(ts) {
  const d = new Date(Number(ts))
  const mm = String(d.getMonth() + 1).padStart(2, '0')
  const dd = String(d.getDate()).padStart(2, '0')
  return `${mm}-${dd}`
}

function parseDateBound(input, { endOfDay = false } = {}) {
  if (input === null || input === undefined || input === '') return null
  if (typeof input === 'number') {
    return Number.isFinite(input) ? Math.trunc(input) : null
  }
  const raw = String(input).trim()
  if (!raw) return null
  if (/^\d+$/.test(raw)) {
    const num = Number(raw)
    return Number.isSafeInteger(num) ? num : null
  }
  const dateOnly = raw.match(/^(\d{4})-(\d{2})-(\d{2})$/)
  if (dateOnly) {
    const [, y, m, d] = dateOnly
    return endOfDay
      ? Date.UTC(Number(y), Number(m) - 1, Number(d), 23, 59, 59, 999)
      : Date.UTC(Number(y), Number(m) - 1, Number(d), 0, 0, 0, 0)
  }
  const parsed = Date.parse(raw)
  return Number.isNaN(parsed) ? null : parsed
}

/**
 * 核桃 Agent（Walnut Agent）本地 SQLite 持久化层（Node 原生 node:sqlite）。
 *
 * - 全频道聊天记录统一落在单张 messages 表，按 channel_id 严格隔离 UI 展示；
 * - Everything 频道具备跨频道搜索能力，子频道默认只搜本频道；
 * - 同时承载长期核心记忆（memories，向后兼容）、动态摘要（summaries）与后台任务台账（tasks）。
 */
function encodeCursor(value) {
  return Buffer.from(JSON.stringify(value)).toString('base64url')
}

function decodeCursor(cursor) {
  if (!cursor) return null
  try {
    const parsed = JSON.parse(Buffer.from(String(cursor), 'base64url').toString('utf8'))
    return Array.isArray(parsed) ? parsed : null
  } catch {
    return null
  }
}

export class WalnutStore {
  constructor(dbPath = './.walnut-agent/walnut.db') {
    this.dbPath = dbPath
    if (dbPath !== ':memory:') {
      mkdirSync(dirname(dbPath), { recursive: true })
    }
    this.db = new DatabaseSync(dbPath)
    this.db.exec(SCHEMA_SQL)
    this.#runMigrations()
    this.#ensureRootChannel()
    this.repairDispatchedTaskBindings()
    this.pruneOldLogs()
  }

  /**
   * 修复历史消息里错误的「正在处理」卡片绑定。
   * 实时语音（social_dispatch）任务的卡片只能绑定到任务创建前后紧邻的 tool_followup 气泡；
   * 旧版本按“最近一条助手消息”猜测，会把卡片挂到无关的主动提词气泡上。
   */
  repairDispatchedTaskBindings() {
    const tasks = this.db.prepare(`
      SELECT id, channel_id AS channelId, title, card_type AS cardType, created_at AS createdAt
      FROM tasks
    `).all()
    if (tasks.length === 0) return { cleared: 0, assigned: 0 }

    const taskById = new Map(tasks.map((task) => [String(task.id), task]))
    const rows = this.db.prepare(`
      SELECT id, channel_id AS channelId, role, meta, created_at AS createdAt
      FROM messages
      WHERE meta LIKE '%dispatchedTaskId%'
    `).all().map((row) => ({
      id: Number(row.id),
      channelId: String(row.channelId),
      role: String(row.role),
      meta: safeJsonParse(row.meta, null) ?? {},
      createdAt: Number(row.createdAt),
    }))

    const isPlausibleTime = (message, task) =>
      message.createdAt >= task.createdAt - 60_000 && message.createdAt <= task.createdAt + 60_000
    const isSocialFollowup = (message, task) =>
      task.cardType === 'social_dispatch'
      && message.meta?.agentKind === 'ambient.cue'
      && message.meta?.triggerReason === 'tool_followup'

    const writeMeta = (message, meta) => {
      this.db.prepare('UPDATE messages SET meta = ? WHERE id = ?').run(JSON.stringify(meta), message.id)
      message.meta = meta
    }
    const clearBinding = (message) => {
      const { dispatchedTaskId, dispatchedTaskTitle, ...rest } = message.meta ?? {}
      writeMeta(message, rest)
    }

    let cleared = 0
    const boundTaskIds = new Set()
    // 先清理不合法的绑定：先到先得，按消息时间顺序保留最贴近任务创建时刻的一条。
    rows.sort((a, b) => a.createdAt - b.createdAt || a.id - b.id)
    for (const message of rows) {
      const taskId = String(message.meta?.dispatchedTaskId ?? '')
      const task = taskById.get(taskId)
      const valid = Boolean(task)
        && message.role === 'assistant'
        && message.channelId === task.channelId
        && isPlausibleTime(message, task)
        && !boundTaskIds.has(taskId)
        && (task.cardType !== 'social_dispatch' || isSocialFollowup(message, task))
      if (valid) {
        boundTaskIds.add(taskId)
        continue
      }
      clearBinding(message)
      cleared += 1
    }

    // 再给没有有效绑定的实时语音任务补绑到紧邻的 tool_followup 气泡。
    const candidates = this.db.prepare(`
      SELECT id, channel_id AS channelId, role, meta, created_at AS createdAt
      FROM messages
      WHERE role = 'assistant' AND meta LIKE '%"tool_followup"%'
    `).all().map((row) => ({
      id: Number(row.id),
      channelId: String(row.channelId),
      role: String(row.role),
      meta: safeJsonParse(row.meta, null) ?? {},
      createdAt: Number(row.createdAt),
    })).filter((message) =>
      message.meta?.agentKind === 'ambient.cue'
      && message.meta?.triggerReason === 'tool_followup'
      && !message.meta?.dispatchedTaskId
      && !message.meta?.fromTaskId)

    let assigned = 0
    const socialTasks = tasks
      .filter((task) => task.cardType === 'social_dispatch' && !boundTaskIds.has(String(task.id)))
      .map((task) => ({ ...task, createdAt: Number(task.createdAt) }))
      .sort((a, b) => b.createdAt - a.createdAt)
    for (const task of socialTasks) {
      let best = null
      let bestDistance = Infinity
      for (const message of candidates) {
        if (message.meta?.dispatchedTaskId) continue
        if (message.channelId !== task.channelId) continue
        if (!isPlausibleTime(message, task)) continue
        const distance = Math.abs(message.createdAt - task.createdAt)
        if (distance < bestDistance) {
          best = message
          bestDistance = distance
        }
      }
      if (!best) continue
      writeMeta(best, {
        ...best.meta,
        dispatchedTaskId: String(task.id),
        dispatchedTaskTitle: String(task.title ?? ''),
      })
      boundTaskIds.add(String(task.id))
      assigned += 1
    }
    return { cleared, assigned }
  }

  /**
   * 对高频增长的日志/快照表执行安全上限修剪，仅删除超出最新 N 条的旧记录，
   * 不影响近期数据、pending 草稿或正式记忆/技能。
   */
  pruneOldLogs({
    ambientEvents = 2000,
    phoneTraces = 1000,
    rsiSignals = 1000,
    rsiDrafts = 500,
    rsiSnapshots = 30,
    traces = 500,
  } = {}) {
    const pruneById = (table, keep) => {
      const limit = Math.max(1, Math.trunc(Number(keep) || 1))
      const res = this.db.prepare(`
        DELETE FROM ${table}
        WHERE id NOT IN (
          SELECT id FROM ${table} ORDER BY id DESC LIMIT ?
        )
      `).run(limit)
      return Number(res.changes ?? 0)
    }

    const traceLimit = Math.max(1, Math.trunc(Number(traces) || 1))
    const traceRes = this.db.prepare(`
      DELETE FROM traces
      WHERE trace_id NOT IN (
        SELECT trace_id FROM traces ORDER BY updated_at DESC LIMIT ?
      )
    `).run(traceLimit)
    const spanRes = this.db.prepare(`
      DELETE FROM trace_spans
      WHERE trace_id NOT IN (SELECT trace_id FROM traces)
    `).run()

    const draftLimit = Math.max(1, Math.trunc(Number(rsiDrafts) || 1))
    const draftRes = this.db.prepare(`
      DELETE FROM rsi_drafts
      WHERE status != 'pending'
        AND id NOT IN (
          SELECT id FROM rsi_drafts
          WHERE status != 'pending'
          ORDER BY id DESC
          LIMIT ?
        )
    `).run(draftLimit)

    return {
      ambientEvents: pruneById('ambient_events', ambientEvents),
      phoneTraces: pruneById('phone_traces', phoneTraces),
      rsiSignals: pruneById('rsi_signals', rsiSignals),
      rsiDrafts: Number(draftRes.changes ?? 0),
      rsiSnapshots: pruneById('rsi_snapshots', rsiSnapshots),
      traces: Number(traceRes.changes ?? 0),
      traceSpans: Number(spanRes.changes ?? 0),
    }
  }

  #runMigrations() {
    const channelCols = this.db.prepare(`PRAGMA table_info(channels)`).all()
    if (!channelCols.some((c) => c.name === 'window_start_message_id')) {
      this.db.exec(`ALTER TABLE channels ADD COLUMN window_start_message_id INTEGER NOT NULL DEFAULT 0`)
    }

    const taskCols = this.db.prepare(`PRAGMA table_info(tasks)`).all()
    if (!taskCols.some((c) => c.name === 'delivery')) {
      this.db.exec(`ALTER TABLE tasks ADD COLUMN delivery TEXT NOT NULL DEFAULT 'todo'`)
    }
    if (!taskCols.some((c) => c.name === 'origin_message_id')) {
      this.db.exec(`ALTER TABLE tasks ADD COLUMN origin_message_id INTEGER`)
    }
    if (!taskCols.some((c) => c.name === 'card_type')) {
      this.db.exec(`ALTER TABLE tasks ADD COLUMN card_type TEXT`)
    }
    if (!taskCols.some((c) => c.name === 'checklist')) {
      this.db.exec(`ALTER TABLE tasks ADD COLUMN checklist TEXT NOT NULL DEFAULT '[]'`)
    }

    // RSI：分层记忆字段（不删列、只加列，兼容旧库）
    const memCols = this.db.prepare(`PRAGMA table_info(memories)`).all()
    const addMemCol = (name, ddl) => {
      if (!memCols.some((c) => c.name === name)) {
        this.db.exec(`ALTER TABLE memories ADD COLUMN ${ddl}`)
      }
    }
    addMemCol('kind', `kind TEXT NOT NULL DEFAULT 'fact'`)
    addMemCol('source', `source TEXT NOT NULL DEFAULT 'user'`)
    addMemCol('expires_at', 'expires_at INTEGER')
    addMemCol('evidence_count', 'evidence_count INTEGER NOT NULL DEFAULT 0')
    addMemCol('first_evidence_at', 'first_evidence_at INTEGER')
    addMemCol('last_evidence_at', 'last_evidence_at INTEGER')
    addMemCol('status', `status TEXT NOT NULL DEFAULT 'active'`)
    addMemCol('signature', 'signature TEXT')
    addMemCol('rsi_run_id', 'rsi_run_id INTEGER')
    this.db.exec(`CREATE INDEX IF NOT EXISTS idx_memories_status ON memories (status, kind)`)

    const appNoteCols = this.db.prepare(`PRAGMA table_info(app_notes)`).all()
    if (!appNoteCols.some((c) => c.name === 'previous_body')) {
      this.db.exec(`ALTER TABLE app_notes ADD COLUMN previous_body TEXT NOT NULL DEFAULT ''`)
    }

    // 为旧库存量记忆补齐签名，便于证据计数归并
    const unsigned = this.db.prepare(`SELECT id, content FROM memories WHERE signature IS NULL`).all()
    if (unsigned.length > 0) {
      const patch = this.db.prepare(`UPDATE memories SET signature = ? WHERE id = ?`)
      for (const row of unsigned) patch.run(normalizeMemoryText(row.content), row.id)
    }

    // 迁移历史非 ASCII dsh_session_id（避免 HTTP Header x-deepseek-harness-session-id 触发 ByteString 错误）
    const legacyChannels = this.db.prepare(`SELECT id, dsh_session_id AS dshSessionId FROM channels`).all()
    if (legacyChannels.some((r) => NON_PRINTABLE_ASCII_RE.test(String(r.dshSessionId ?? '')))) {
      const patchChannel = this.db.prepare(`UPDATE channels SET dsh_session_id = ? WHERE id = ?`)
      for (const row of legacyChannels) {
        if (NON_PRINTABLE_ASCII_RE.test(String(row.dshSessionId ?? ''))) {
          patchChannel.run(`walnut-ch-${sanitizeAsciiSessionPart(row.id)}`, row.id)
        }
      }
    }
    const legacyTasks = this.db.prepare(`SELECT id, dsh_session_id AS dshSessionId FROM tasks`).all()
    if (legacyTasks.some((r) => NON_PRINTABLE_ASCII_RE.test(String(r.dshSessionId ?? '')))) {
      const patchTask = this.db.prepare(`UPDATE tasks SET dsh_session_id = ? WHERE id = ?`)
      for (const row of legacyTasks) {
        if (NON_PRINTABLE_ASCII_RE.test(String(row.dshSessionId ?? ''))) {
          patchTask.run(`walnut-task-${sanitizeAsciiSessionPart(row.id)}`, row.id)
        }
      }
    }

    const msgCols = this.db.prepare(`PRAGMA table_info(messages)`).all()
    if (!msgCols.some((c) => c.name === 'client_message_id')) {
      this.db.exec(`ALTER TABLE messages ADD COLUMN client_message_id TEXT`)
    }
    this.db.exec(`
      CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_channel_client_id
        ON messages (channel_id, client_message_id)
        WHERE client_message_id IS NOT NULL
    `)
  }

  #ensureRootChannel() {
    const existing = this.getChannel(EVERYTHING_CHANNEL_ID)
    if (existing) return
    const now = Date.now()
    this.db.prepare(`
      INSERT INTO channels (id, name, description, parent_id, dsh_session_id, created_at, updated_at)
      VALUES (?, ?, ?, NULL, ?, ?, ?)
    `).run(
      EVERYTHING_CHANNEL_ID,
      'Everything',
      '全局大厅：平时随口聊、跨频道统筹的唯一默认入口。',
      `walnut-ch-${EVERYTHING_CHANNEL_ID}`,
      now,
      now,
    )
  }

  close() {
    try {
      this.db.exec('PRAGMA wal_checkpoint(TRUNCATE)')
    } catch {}
    this.db.close()
  }

  // ---------------------------------------------------------------------------
  // Channels
  // ---------------------------------------------------------------------------

  listChannels() {
    return this.db.prepare(`
      SELECT id, name, description, parent_id AS parentId, dsh_session_id AS dshSessionId,
             window_start_message_id AS windowStartMessageId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM channels
      ORDER BY CASE WHEN id = ? THEN 0 ELSE 1 END, created_at ASC
    `).all(EVERYTHING_CHANNEL_ID)
  }

  getChannel(channelId) {
    return this.db.prepare(`
      SELECT id, name, description, parent_id AS parentId, dsh_session_id AS dshSessionId,
             window_start_message_id AS windowStartMessageId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM channels
      WHERE id = ?
    `).get(channelId) ?? null
  }

  getChannelBySessionId(sessionId) {
    return this.db.prepare(`
      SELECT id, name, description, parent_id AS parentId, dsh_session_id AS dshSessionId,
             window_start_message_id AS windowStartMessageId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM channels
      WHERE dsh_session_id = ?
    `).get(sessionId) ?? null
  }

  updateChannelWindow(channelId, { dshSessionId, windowStartMessageId } = {}) {
    const existing = this.getChannel(channelId)
    if (!existing) throw new Error(`Unknown channel: ${channelId}`)
    const nextSessionId = dshSessionId !== undefined ? String(dshSessionId).trim() : existing.dshSessionId
    if (!nextSessionId) throw new Error('dshSessionId cannot be empty')
    const nextStartId = windowStartMessageId !== undefined
      ? Math.max(0, Math.trunc(Number(windowStartMessageId) || 0))
      : existing.windowStartMessageId
    const now = Date.now()
    this.db.prepare(`
      UPDATE channels
      SET dsh_session_id = ?, window_start_message_id = ?, updated_at = ?
      WHERE id = ?
    `).run(nextSessionId, nextStartId, now, channelId)
    return this.getChannel(channelId)
  }

  createSubChannel({ id, name, description = '' }) {
    const trimmedName = String(name ?? '').trim()
    if (!trimmedName) throw new Error('Sub-channel name is required')
    const channelId = id ? String(id).trim() : slugifyId('ch', trimmedName)
    if (channelId === EVERYTHING_CHANNEL_ID) {
      throw new Error('Cannot recreate root channel "everything"')
    }
    const now = Date.now()
    const dshSessionId = `walnut-ch-${sanitizeAsciiSessionPart(channelId)}`
    this.db.prepare(`
      INSERT INTO channels (id, name, description, parent_id, dsh_session_id, created_at, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?)
    `).run(channelId, trimmedName, String(description).trim(), EVERYTHING_CHANNEL_ID, dshSessionId, now, now)
    return this.getChannel(channelId)
  }

  // ---------------------------------------------------------------------------
  // Messages (Single shared table, strict channel_id UI isolation)
  // ---------------------------------------------------------------------------

  appendMessage({
    channelId = EVERYTHING_CHANNEL_ID,
    role,
    content,
    meta = null,
    createdAt = Date.now(),
    clientMessageId = null,
  }) {
    const channel = this.getChannel(channelId)
    if (!channel) throw new Error(`Unknown channel: ${channelId}`)
    const text = String(content ?? '')
    const metaJson = meta === null || meta === undefined ? null : JSON.stringify(meta)
    const rawClientId = clientMessageId !== null && clientMessageId !== undefined
      ? String(clientMessageId).trim().slice(0, 128)
      : ''
    const cleanClientId = rawClientId || null

    if (cleanClientId) {
      const existing = this.getMessageByClientId(channelId, cleanClientId)
      if (existing) return existing
    }

    const manageTx = !this.db.isTransaction
    if (manageTx) this.db.exec('BEGIN IMMEDIATE')
    try {
      const result = this.db.prepare(`
        INSERT INTO messages (channel_id, role, content, meta, created_at, client_message_id)
        VALUES (?, ?, ?, ?, ?, ?)
      `).run(channelId, role, text, metaJson, createdAt, cleanClientId)
      this.db.prepare(`UPDATE channels SET updated_at = ? WHERE id = ?`).run(createdAt, channelId)
      if (manageTx) this.db.exec('COMMIT')
      return this.getMessageById(Number(result.lastInsertRowid))
    } catch (err) {
      if (manageTx) {
        try { this.db.exec('ROLLBACK') } catch {}
      }
      if (cleanClientId && /UNIQUE/i.test(String(err?.errstr ?? err?.message ?? ''))) {
        const deduped = this.getMessageByClientId(channelId, cleanClientId)
        if (deduped) return deduped
      }
      throw err
    }
  }

  getMessageById(id) {
    const row = this.db.prepare(`
      SELECT m.id, m.channel_id AS channelId, c.name AS channelName,
             m.role, m.content, m.meta, m.created_at AS createdAt
      FROM messages m
      JOIN channels c ON c.id = m.channel_id
      WHERE m.id = ?
    `).get(id)
    if (!row) return null
    return { ...row, meta: safeJsonParse(row.meta, null) }
  }

  getMessageByClientId(channelId, clientMessageId) {
    const cleanId = String(clientMessageId ?? '').trim().slice(0, 128)
    if (!cleanId) return null
    const row = this.db.prepare(`
      SELECT m.id, m.channel_id AS channelId, c.name AS channelName,
             m.role, m.content, m.meta, m.created_at AS createdAt
      FROM messages m
      JOIN channels c ON c.id = m.channel_id
      WHERE m.channel_id = ? AND m.client_message_id = ?
      LIMIT 1
    `).get(channelId, cleanId)
    if (!row) return null
    return { ...row, meta: safeJsonParse(row.meta, null) }
  }

  deleteMessageById(id) {
    const numId = Number(id)
    if (!Number.isFinite(numId)) return false
    const res = this.db.prepare(`DELETE FROM messages WHERE id = ?`).run(Math.trunc(numId))
    return Number(res.changes ?? 0) > 0
  }

  updateMessageMeta(id, metaPatch = {}) {
    const existing = this.getMessageById(Number(id))
    if (!existing) return null
    const merged = { ...(existing.meta ?? {}), ...(metaPatch ?? {}) }
    this.db.prepare(`
      UPDATE messages
      SET meta = ?
      WHERE id = ?
    `).run(JSON.stringify(merged), existing.id)
    return this.getMessageById(existing.id)
  }

  getLatestUserMessageId(channelId = EVERYTHING_CHANNEL_ID) {
    const row = this.db.prepare(`
      SELECT id
      FROM messages
      WHERE channel_id = ? AND role = 'user'
      ORDER BY id DESC
      LIMIT 1
    `).get(channelId)
    return row ? Number(row.id) : null
  }

  /**
   * 严格按 channel_id 分页读取气泡（支持游标分页，返回按时间正序排列）。
   * 子频道消息绝不混进 Everything，Everything 也不混进子频道。
   */
  listMessages(channelId = EVERYTHING_CHANNEL_ID, { beforeId = null, limit = 50 } = {}) {
    const safeLimit = Math.max(1, Math.min(200, Number(limit) || 50))
    const rows = beforeId === null || beforeId === undefined
      ? this.db.prepare(`
          SELECT id, channel_id AS channelId, role, content, meta, created_at AS createdAt
          FROM messages
          WHERE channel_id = ?
          ORDER BY id DESC
          LIMIT ?
        `).all(channelId, safeLimit)
      : this.db.prepare(`
          SELECT id, channel_id AS channelId, role, content, meta, created_at AS createdAt
          FROM messages
          WHERE channel_id = ? AND id < ?
          ORDER BY id DESC
          LIMIT ?
        `).all(channelId, Number(beforeId), safeLimit)

    return rows.reverse().map((row) => ({
      ...row,
      meta: safeJsonParse(row.meta, null),
    }))
  }

  /**
   * 读取某频道从指定 messageId（含）起的所有消息，按时间正序排列，用于滑窗定界与重建热窗。
   */
  listMessagesFrom(channelId = EVERYTHING_CHANNEL_ID, fromMessageId = 0, { limit = null } = {}) {
    const startId = Math.max(0, Math.trunc(Number(fromMessageId) || 0))
    const rows = limit !== null && limit !== undefined && Number(limit) > 0
      ? this.db.prepare(`
          SELECT id, channel_id AS channelId, role, content, meta, created_at AS createdAt
          FROM messages
          WHERE channel_id = ? AND id >= ?
          ORDER BY id ASC
          LIMIT ?
        `).all(channelId, startId, Math.trunc(Number(limit)))
      : this.db.prepare(`
          SELECT id, channel_id AS channelId, role, content, meta, created_at AS createdAt
          FROM messages
          WHERE channel_id = ? AND id >= ?
          ORDER BY id ASC
        `).all(channelId, startId)

    return rows.map((row) => ({
      ...row,
      meta: safeJsonParse(row.meta, null),
    }))
  }

  /**
   * 检索历史原话：
   * - 传 channelId 时仅搜该频道（子频道局部眼罩）；
   * - 不传 channelId 时跨全频道搜索（Everything 全局视野）；
   * - 支持可选 fromDate / toDate（YYYY-MM-DD、ISO 时间或毫秒时间戳），提供日期时可省略 query 做日期范围浏览。
   */
  searchMessages({ query = '', channelId = null, fromDate = null, toDate = null, limit = 10 } = {}) {
    const terms = String(query ?? '')
      .trim()
      .split(/\s+/)
      .filter(Boolean)
    const fromTs = parseDateBound(fromDate, { endOfDay: false })
    const toTs = parseDateBound(toDate, { endOfDay: true })
    if (terms.length === 0 && fromTs === null && toTs === null) return []

    const safeLimit = Math.max(1, Math.min(50, Number(limit) || 10))
    const whereParts = []
    const params = []

    if (channelId) {
      whereParts.push('m.channel_id = ?')
      params.push(channelId)
    }
    if (fromTs !== null) {
      whereParts.push('m.created_at >= ?')
      params.push(fromTs)
    }
    if (toTs !== null) {
      whereParts.push('m.created_at <= ?')
      params.push(toTs)
    }
    for (const term of terms) {
      whereParts.push('m.content LIKE ?')
      params.push(`%${term}%`)
    }
    params.push(safeLimit)

    const rows = this.db.prepare(`
      SELECT m.id, m.channel_id AS channelId, c.name AS channelName,
             m.role, m.content, m.created_at AS createdAt
      FROM messages m
      JOIN channels c ON c.id = m.channel_id
      WHERE ${whereParts.join(' AND ')}
      ORDER BY m.id DESC
      LIMIT ?
    `).all(...params)

    return rows
  }

  /** 最近一段时间内用户说过的话（跨频道，做梦离线验收用）。 */
  listRecentUserMessages({ since = 0, limit = 30 } = {}) {
    return this.db.prepare(`
      SELECT id, channel_id AS channelId, content, created_at AS createdAt
      FROM messages
      WHERE role = 'user' AND created_at >= ?
      ORDER BY id DESC
      LIMIT ?
    `).all(Number(since), Math.max(1, Math.min(200, Number(limit) || 30))).reverse()
  }

  /** 最近一段时间的真实多轮对话（user + assistant，夜间相处磨合用）。 */
  listRecentMessages({ since = 0, limit = 60 } = {}) {
    return this.db.prepare(`
      SELECT id, channel_id AS channelId, role, content, created_at AS createdAt
      FROM messages
      WHERE role IN ('user', 'assistant') AND created_at >= ?
      ORDER BY id DESC
      LIMIT ?
    `).all(Number(since), Math.max(1, Math.min(200, Number(limit) || 60))).reverse()
  }

  /**
   * 读指定消息及其同频道内前后各 around 条上下文原话。
   */
  getMessageWithContext(messageId, { around = 2 } = {}) {
    const target = this.getMessageById(Number(messageId))
    if (!target) return null
    const safeAround = Math.max(0, Math.min(10, Number(around) || 0))

    const before = safeAround > 0
      ? this.db.prepare(`
          SELECT id, channel_id AS channelId, role, content, created_at AS createdAt
          FROM messages
          WHERE channel_id = ? AND id < ?
          ORDER BY id DESC
          LIMIT ?
        `).all(target.channelId, target.id, safeAround).reverse()
      : []

    const after = safeAround > 0
      ? this.db.prepare(`
          SELECT id, channel_id AS channelId, role, content, created_at AS createdAt
          FROM messages
          WHERE channel_id = ? AND id > ?
          ORDER BY id ASC
          LIMIT ?
        `).all(target.channelId, target.id, safeAround)
      : []

    return {
      target,
      messages: [
        ...before,
        {
          id: target.id,
          channelId: target.channelId,
          role: target.role,
          content: target.content,
          createdAt: target.createdAt,
        },
        ...after,
      ],
    }
  }

  // ---------------------------------------------------------------------------
  // Memories（分层：长期偏好 / 事实 / 带到期日的近期状态）
  // ---------------------------------------------------------------------------

  #hydrateMemory(row) {
    if (!row) return null
    return {
      ...row,
      kind: ALLOWED_MEMORY_KINDS.has(row.kind) ? row.kind : 'fact',
      status: row.status ?? 'active',
      evidenceCount: Number(row.evidenceCount ?? 0),
      firstEvidenceAt: row.firstEvidenceAt === null || row.firstEvidenceAt === undefined ? null : Number(row.firstEvidenceAt),
      lastEvidenceAt: row.lastEvidenceAt === null || row.lastEvidenceAt === undefined ? null : Number(row.lastEvidenceAt),
      expiresAt: row.expiresAt === null || row.expiresAt === undefined ? null : Number(row.expiresAt),
      rsiRunId: row.rsiRunId === null || row.rsiRunId === undefined ? null : Number(row.rsiRunId),
    }
  }

  listMemories({ status = null } = {}) {
    const rows = status
      ? this.db.prepare(`
          SELECT id, content, kind, source, expires_at AS expiresAt, evidence_count AS evidenceCount,
                 first_evidence_at AS firstEvidenceAt, last_evidence_at AS lastEvidenceAt,
                 status, signature, rsi_run_id AS rsiRunId,
                 created_at AS createdAt, updated_at AS updatedAt
          FROM memories
          WHERE status = ?
          ORDER BY id ASC
        `).all(status)
      : this.db.prepare(`
          SELECT id, content, kind, source, expires_at AS expiresAt, evidence_count AS evidenceCount,
                 first_evidence_at AS firstEvidenceAt, last_evidence_at AS lastEvidenceAt,
                 status, signature, rsi_run_id AS rsiRunId,
                 created_at AS createdAt, updated_at AS updatedAt
          FROM memories
          ORDER BY id ASC
        `).all()
    return rows.map((row) => this.#hydrateMemory(row))
  }

  listMemoriesPage({ status = null, limit = 50, cursor = null } = {}) {
    const safeLimit = Math.max(1, Math.min(200, Math.trunc(Number(limit) || 50)))
    const whereParts = []
    const params = []
    if (status) {
      whereParts.push('status = ?')
      params.push(status)
    }
    const decoded = decodeCursor(cursor)
    if (decoded) {
      whereParts.push('id > ?')
      params.push(Number(decoded[0]))
    }
    params.push(safeLimit + 1)
    const rows = this.db.prepare(`
      SELECT id, content, kind, source, expires_at AS expiresAt, evidence_count AS evidenceCount,
             first_evidence_at AS firstEvidenceAt, last_evidence_at AS lastEvidenceAt,
             status, signature, rsi_run_id AS rsiRunId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM memories
      ${whereParts.length ? `WHERE ${whereParts.join(' AND ')}` : ''}
      ORDER BY id ASC
      LIMIT ?
    `).all(...params)
    const hasMore = rows.length > safeLimit
    const items = rows.slice(0, safeLimit).map((row) => this.#hydrateMemory(row))
    const last = items.at(-1)
    return { items, nextCursor: hasMore && last ? encodeCursor([last.id]) : null }
  }

  getMemory(id) {
    const row = this.db.prepare(`
      SELECT id, content, kind, source, expires_at AS expiresAt, evidence_count AS evidenceCount,
             first_evidence_at AS firstEvidenceAt, last_evidence_at AS lastEvidenceAt,
             status, signature, rsi_run_id AS rsiRunId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM memories WHERE id = ?
    `).get(Number(id))
    return this.#hydrateMemory(row)
  }

  findMemoryBySignature(signature, { kind = null } = {}) {
    const sig = String(signature ?? '').trim()
    if (!sig) return null
    const row = kind
      ? this.db.prepare(`
          SELECT id, content, kind, source, expires_at AS expiresAt, evidence_count AS evidenceCount,
                 first_evidence_at AS firstEvidenceAt, last_evidence_at AS lastEvidenceAt,
                 status, signature, rsi_run_id AS rsiRunId,
                 created_at AS createdAt, updated_at AS updatedAt
          FROM memories WHERE signature = ? AND kind = ? LIMIT 1
        `).get(sig, kind)
      : this.db.prepare(`
          SELECT id, content, kind, source, expires_at AS expiresAt, evidence_count AS evidenceCount,
                 first_evidence_at AS firstEvidenceAt, last_evidence_at AS lastEvidenceAt,
                 status, signature, rsi_run_id AS rsiRunId,
                 created_at AS createdAt, updated_at AS updatedAt
          FROM memories WHERE signature = ? LIMIT 1
        `).get(sig)
    return this.#hydrateMemory(row)
  }

  insertMemoryRow({
    content,
    kind = 'fact',
    source = 'user',
    expiresAt = null,
    evidenceCount = 0,
    firstEvidenceAt = null,
    lastEvidenceAt = null,
    signature = null,
    rsiRunId = null,
    createdAt = Date.now(),
  }) {
    const text = String(content ?? '').trim()
    if (!text) throw new Error('Memory content cannot be empty')
    const normalizedKind = ALLOWED_MEMORY_KINDS.has(kind) ? kind : 'fact'
    const result = this.db.prepare(`
      INSERT INTO memories (
        content, kind, source, expires_at, evidence_count, first_evidence_at, last_evidence_at,
        status, signature, rsi_run_id, created_at, updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, 'active', ?, ?, ?, ?)
    `).run(
      text,
      normalizedKind,
      String(source ?? 'user'),
      expiresAt === null || expiresAt === undefined ? null : Math.trunc(Number(expiresAt)),
      Math.max(0, Math.trunc(Number(evidenceCount) || 0)),
      firstEvidenceAt === null || firstEvidenceAt === undefined ? null : Math.trunc(Number(firstEvidenceAt)),
      lastEvidenceAt === null || lastEvidenceAt === undefined ? null : Math.trunc(Number(lastEvidenceAt)),
      signature ?? normalizeMemoryText(text),
      rsiRunId === null || rsiRunId === undefined ? null : Math.trunc(Number(rsiRunId)),
      createdAt,
      createdAt,
    )
    return this.getMemory(Number(result.lastInsertRowid))
  }

  updateMemory(id, patch = {}) {
    const existing = this.getMemory(id)
    if (!existing) return null
    const next = {
      content: patch.content === undefined ? existing.content : String(patch.content).trim() || existing.content,
      kind: patch.kind === undefined ? existing.kind : (ALLOWED_MEMORY_KINDS.has(patch.kind) ? patch.kind : existing.kind),
      source: patch.source === undefined ? existing.source : String(patch.source),
      expiresAt: patch.expiresAt === undefined ? existing.expiresAt : patch.expiresAt,
      evidenceCount: patch.evidenceCount === undefined ? existing.evidenceCount : Math.max(0, Math.trunc(Number(patch.evidenceCount) || 0)),
      firstEvidenceAt: patch.firstEvidenceAt === undefined ? existing.firstEvidenceAt : patch.firstEvidenceAt,
      lastEvidenceAt: patch.lastEvidenceAt === undefined ? existing.lastEvidenceAt : patch.lastEvidenceAt,
      status: patch.status === undefined ? existing.status : String(patch.status),
      signature: patch.signature === undefined
        ? normalizeMemoryText(patch.content === undefined ? existing.content : patch.content)
        : patch.signature,
      rsiRunId: patch.rsiRunId === undefined ? existing.rsiRunId : patch.rsiRunId,
    }
    this.db.prepare(`
      UPDATE memories
      SET content = ?, kind = ?, source = ?, expires_at = ?, evidence_count = ?, first_evidence_at = ?,
          last_evidence_at = ?, status = ?, signature = ?, rsi_run_id = ?, updated_at = ?
      WHERE id = ?
    `).run(
      next.content,
      next.kind,
      next.source,
      next.expiresAt === null || next.expiresAt === undefined ? null : Math.trunc(Number(next.expiresAt)),
      next.evidenceCount,
      next.firstEvidenceAt === null || next.firstEvidenceAt === undefined ? null : Math.trunc(Number(next.firstEvidenceAt)),
      next.lastEvidenceAt === null || next.lastEvidenceAt === undefined ? null : Math.trunc(Number(next.lastEvidenceAt)),
      next.status,
      next.signature ?? null,
      next.rsiRunId === null || next.rsiRunId === undefined ? null : Math.trunc(Number(next.rsiRunId)),
      Date.now(),
      existing.id,
    )
    return this.getMemory(existing.id)
  }

  /**
   * 用户亲口说的记忆：立即生效、标记 source='user'，做梦时只做标记不自动删除。
   */
  addMemory(content, { kind = 'fact', maxChars = DEFAULT_CORE_MEMORY_CHAR_LIMIT } = {}) {
    const text = String(content ?? '').trim()
    if (!text) throw new Error('Memory content cannot be empty')
    const normalizedKind = USER_MEMORY_KINDS.includes(kind) ? kind : 'fact'
    const existing = this.listMemories()
    const duplicate = existing.find((m) => m.content === text)
    if (duplicate) return { status: 'duplicate', memory: duplicate }

    const currentChars = existing.reduce((sum, m) => sum + m.content.length + 4, 0)
    if (currentChars + text.length + 4 > maxChars) {
      return {
        status: 'full',
        currentChars,
        maxChars,
        memory: null,
      }
    }

    const now = Date.now()
    const memory = this.insertMemoryRow({
      content: text,
      kind: normalizedKind,
      source: 'user',
      createdAt: now,
    })
    return { status: 'added', memory }
  }

  removeMemory(id) {
    const result = this.db.prepare(`DELETE FROM memories WHERE id = ?`).run(Number(id))
    return result.changes > 0
  }

  /** 清理已到期的近期状态（做梦阶段执行，也可单独调用）。 */
  purgeExpiredStateMemories(now = Date.now()) {
    const result = this.db.prepare(`
      DELETE FROM memories
      WHERE kind = 'state' AND expires_at IS NOT NULL AND expires_at <= ?
    `).run(Number(now))
    return Number(result.changes ?? 0)
  }

  listActiveMemories(now = Date.now()) {
    return this.listMemories({ status: 'active' }).filter(
      (m) => m.expiresAt === null || m.expiresAt > now,
    )
  }

  formatCoreMemory(maxChars = DEFAULT_CORE_MEMORY_CHAR_LIMIT) {
    const rows = this.listActiveMemories()
    if (rows.length === 0) return '（暂无已记录的长期核心记忆）'

    const groups = [
      { kinds: ['preference', 'habit'], title: '长期偏好' },
      { kinds: ['fact', 'person'], title: '事实' },
      { kinds: ['state', 'recent_state'], title: '近期状态' },
    ]
    const lines = []
    let used = 0
    const pushLine = (line) => {
      if (used + line.length + 1 > maxChars) return false
      lines.push(line)
      used += line.length + 1
      return true
    }

    for (const group of groups) {
      const items = rows.filter((m) => group.kinds.includes(m.kind))
      if (items.length === 0) continue
      if (!pushLine(`【${group.title}】`)) break
      for (const row of items) {
        const expiry = (row.kind === 'state' || row.kind === 'recent_state') && row.expiresAt
          ? `（到期 ${formatMemoryDate(row.expiresAt)}）`
          : ''
        if (!pushLine(`- [#${row.id}] ${row.content}${expiry}`)) break
      }
    }
    return lines.length > 0 ? lines.join('\n') : '（暂无已记录的长期核心记忆）'
  }

  // ---------------------------------------------------------------------------
  // RSI: 草稿本 / 隐式信号 / 手机轨迹
  // ---------------------------------------------------------------------------

  addRsiDraft({ taskId = null, channelId = null, kind, payload, status = 'pending' }) {
    const cleanKind = String(kind ?? '').trim()
    if (!cleanKind) throw new Error('Draft kind is required')
    const result = this.db.prepare(`
      INSERT INTO rsi_drafts (task_id, channel_id, kind, payload, status, created_at)
      VALUES (?, ?, ?, ?, ?, ?)
    `).run(
      taskId === null || taskId === undefined ? null : String(taskId),
      channelId === null || channelId === undefined ? null : String(channelId),
      cleanKind,
      JSON.stringify(payload ?? {}),
      status,
      Date.now(),
    )
    return Number(result.lastInsertRowid)
  }

  listRsiDrafts({ status = 'pending', limit = 200 } = {}) {
    const rows = this.db.prepare(`
      SELECT id, task_id AS taskId, channel_id AS channelId, kind, payload, status, created_at AS createdAt
      FROM rsi_drafts
      WHERE status = ?
      ORDER BY id ASC
      LIMIT ?
    `).all(status, Math.max(1, Math.min(2000, Number(limit) || 200)))
    return rows.map((row) => ({
      ...row,
      payload: safeJsonParse(row.payload, {}),
    }))
  }

  markRsiDrafts(ids, status = 'consumed') {
    const list = [...new Set((ids ?? []).map((id) => Number(id)).filter((id) => Number.isFinite(id)))]
    if (list.length === 0) return 0
    const stmt = this.db.prepare(`UPDATE rsi_drafts SET status = ? WHERE id = ?`)
    let changed = 0
    for (const id of list) changed += Number(stmt.run(status, id).changes ?? 0)
    return changed
  }

  addRsiSignal({ kind, taskId = null, channelId = null, detail = '', createdAt = Date.now() }) {
    const cleanKind = String(kind ?? '').trim()
    if (!cleanKind) throw new Error('Signal kind is required')
    const result = this.db.prepare(`
      INSERT INTO rsi_signals (kind, task_id, channel_id, detail, created_at)
      VALUES (?, ?, ?, ?, ?)
    `).run(
      cleanKind,
      taskId === null || taskId === undefined ? null : String(taskId),
      channelId === null || channelId === undefined ? null : String(channelId),
      String(detail ?? '').slice(0, 500),
      createdAt,
    )
    return Number(result.lastInsertRowid)
  }

  listRsiSignals({ from = 0, to = Date.now() + 1, limit = 5000 } = {}) {
    return this.db.prepare(`
      SELECT id, kind, task_id AS taskId, channel_id AS channelId, detail, created_at AS createdAt
      FROM rsi_signals
      WHERE created_at >= ? AND created_at < ?
      ORDER BY id ASC
      LIMIT ?
    `).all(Number(from), Number(to), Math.max(1, Math.min(50000, Number(limit) || 5000)))
  }

  countRsiSignals({ from, to, kinds = null }) {
    const list = Array.isArray(kinds) ? kinds.map(String).filter(Boolean) : null
    if (list && list.length > 0) {
      const placeholders = list.map(() => '?').join(', ')
      const row = this.db.prepare(`
        SELECT COUNT(*) AS cnt FROM rsi_signals WHERE created_at >= ? AND created_at < ? AND kind IN (${placeholders})
      `).get(Number(from), Number(to), ...list)
      return Number(row?.cnt ?? 0)
    }
    const row = this.db.prepare(`
      SELECT COUNT(*) AS cnt FROM rsi_signals WHERE created_at >= ? AND created_at < ?
    `).get(Number(from), Number(to))
    return Number(row?.cnt ?? 0)
  }

  /** 一段时间内用户在前台说话的次数（回滚监控把前台互动也算进样本）。 */
  countUserMessages({ from, to }) {
    const row = this.db.prepare(`
      SELECT COUNT(*) AS cnt FROM messages WHERE role = 'user' AND created_at >= ? AND created_at < ?
    `).get(Number(from), Number(to))
    return Number(row?.cnt ?? 0)
  }

  addPhoneTrace({ taskId = null, tool, appName = '', target = '', ok = true, errorCode = '', createdAt = Date.now() }) {
    const cleanTool = String(tool ?? '').trim()
    if (!cleanTool) return null
    const result = this.db.prepare(`
      INSERT INTO phone_traces (task_id, tool, app_name, target, ok, error_code, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?)
    `).run(
      taskId === null || taskId === undefined ? null : String(taskId),
      cleanTool,
      String(appName ?? '').slice(0, 80),
      String(target ?? '').slice(0, 160),
      ok ? 1 : 0,
      String(errorCode ?? '').slice(0, 120),
      createdAt,
    )
    return Number(result.lastInsertRowid)
  }

  listPhoneTraces(taskId, { limit = 200 } = {}) {
    const rows = taskId
      ? this.db.prepare(`
          SELECT id, task_id AS taskId, tool, app_name AS appName, target, ok, error_code AS errorCode,
                 created_at AS createdAt
          FROM phone_traces WHERE task_id = ? ORDER BY id ASC LIMIT ?
        `).all(String(taskId), Math.max(1, Math.min(2000, Number(limit) || 200)))
      : this.db.prepare(`
          SELECT id, task_id AS taskId, tool, app_name AS appName, target, ok, error_code AS errorCode,
                 created_at AS createdAt
          FROM phone_traces ORDER BY id DESC LIMIT ?
        `).all(Math.max(1, Math.min(2000, Number(limit) || 200)))
    return rows.map((row) => ({ ...row, ok: Boolean(row.ok) }))
  }

  countPhoneSteps(taskId) {
    const row = this.db.prepare(`SELECT COUNT(*) AS cnt FROM phone_traces WHERE task_id = ?`).get(String(taskId))
    return Number(row?.cnt ?? 0)
  }

  // ---------------------------------------------------------------------------
  // 全链路 Agent / Phone / Sandbox / UI Trace 持久化
  // ---------------------------------------------------------------------------

  upsertTrace({
    traceId,
    rootKind = 'chat',
    channelId = '',
    taskId = '',
    sessionId = '',
    title = '',
    status = 'running',
    hasError = false,
    hasAnomaly = false,
    errorSummary = '',
    startedAt = Date.now(),
    endedAt = null,
    updatedAt = Date.now(),
  }) {
    const cleanId = String(traceId ?? '').trim()
    if (!cleanId) return null
    const existing = this.db.prepare(`SELECT * FROM traces WHERE trace_id = ?`).get(cleanId)
    if (!existing) {
      this.db.prepare(`
        INSERT INTO traces (
          trace_id, root_kind, channel_id, task_id, session_id, title,
          status, has_error, has_anomaly, error_summary, started_at, ended_at, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      `).run(
        cleanId,
        String(rootKind ?? 'chat').slice(0, 32),
        String(channelId ?? '').slice(0, 120),
        String(taskId ?? '').slice(0, 120),
        String(sessionId ?? '').slice(0, 160),
        String(title ?? '').slice(0, 200),
        String(status ?? 'running').slice(0, 32),
        hasError ? 1 : 0,
        hasAnomaly ? 1 : 0,
        String(errorSummary ?? '').slice(0, 320),
        Number(startedAt) || Date.now(),
        endedAt == null ? null : Number(endedAt),
        Number(updatedAt) || Date.now(),
      )
      return cleanId
    }

    const nextChannel = String(channelId ?? '').trim() || existing.channel_id
    const nextTask = String(taskId ?? '').trim() || existing.task_id
    const nextSession = String(sessionId ?? '').trim() || existing.session_id
    const nextTitle = String(title ?? '').trim() || existing.title
    const nextHasError = existing.has_error || (hasError ? 1 : 0)
    const nextHasAnomaly = existing.has_anomaly || (hasAnomaly ? 1 : 0)
    const nextErrorSummary = String(errorSummary ?? '').trim() || existing.error_summary
    let nextStatus = String(status ?? existing.status).slice(0, 32)
    if (nextHasError && nextStatus === 'ok') nextStatus = 'error'
    else if (nextHasAnomaly && nextStatus === 'ok') nextStatus = 'anomaly'

    this.db.prepare(`
      UPDATE traces
      SET channel_id = ?, task_id = ?, session_id = ?, title = ?,
          status = ?, has_error = ?, has_anomaly = ?, error_summary = ?,
          ended_at = COALESCE(?, ended_at), updated_at = ?
      WHERE trace_id = ?
    `).run(
      String(nextChannel).slice(0, 120),
      String(nextTask).slice(0, 120),
      String(nextSession).slice(0, 160),
      String(nextTitle).slice(0, 200),
      nextStatus,
      nextHasError ? 1 : 0,
      nextHasAnomaly ? 1 : 0,
      String(nextErrorSummary).slice(0, 320),
      endedAt == null ? null : Number(endedAt),
      Number(updatedAt) || Date.now(),
      cleanId,
    )
    return cleanId
  }

  addTraceSpan({
    spanId,
    traceId,
    parentSpanId = '',
    actor = 'agent',
    kind = 'event',
    name = '',
    sessionId = '',
    sessionSeq = null,
    taskId = '',
    callId = '',
    status = 'running',
    errorCode = '',
    errorMessage = '',
    inputSummary = '',
    outputSummary = '',
    evidence = null,
    startedAt = Date.now(),
    endedAt = null,
    durationMs = null,
  }) {
    const cleanSpanId = String(spanId ?? '').trim()
    const cleanTraceId = String(traceId ?? '').trim()
    if (!cleanSpanId || !cleanTraceId) return null

    const now = Number(startedAt) || Date.now()
    const endTs = endedAt == null ? null : Number(endedAt)
    const dur = durationMs != null
      ? Math.max(0, Math.trunc(Number(durationMs)))
      : (endTs != null ? Math.max(0, endTs - now) : null)
    const evidenceStr = typeof evidence === 'string'
      ? evidence.slice(0, 4000)
      : JSON.stringify(evidence ?? {}).slice(0, 4000)

    this.db.prepare(`
      INSERT OR REPLACE INTO trace_spans (
        span_id, trace_id, parent_span_id, actor, kind, name,
        session_id, session_seq, task_id, call_id, status,
        error_code, error_message, input_summary, output_summary,
        evidence_json, started_at, ended_at, duration_ms
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(
      cleanSpanId,
      cleanTraceId,
      String(parentSpanId ?? '').slice(0, 120),
      String(actor ?? 'agent').slice(0, 32),
      String(kind ?? 'event').slice(0, 40),
      String(name ?? '').slice(0, 120),
      String(sessionId ?? '').slice(0, 160),
      sessionSeq == null ? null : Number(sessionSeq),
      String(taskId ?? '').slice(0, 120),
      String(callId ?? '').slice(0, 120),
      String(status ?? 'running').slice(0, 32),
      String(errorCode ?? '').slice(0, 80),
      String(errorMessage ?? '').slice(0, 400),
      String(inputSummary ?? '').slice(0, 600),
      String(outputSummary ?? '').slice(0, 600),
      evidenceStr,
      now,
      endTs,
      dur,
    )

    const isError = status === 'error' || status === 'blocked'
    const isAnomaly = status === 'dispatched_unverified' || kind === 'anomaly'
    this.upsertTrace({
      traceId: cleanTraceId,
      taskId,
      sessionId,
      hasError: isError,
      hasAnomaly: isAnomaly,
      errorSummary: isError || isAnomaly ? (errorMessage || errorCode || `${actor}:${name}:${status}`) : '',
      updatedAt: endTs ?? now,
    })
    return cleanSpanId
  }

  finishTraceSpan(spanId, {
    status = 'ok',
    errorCode = '',
    errorMessage = '',
    outputSummary = '',
    evidence = null,
    endedAt = Date.now(),
  } = {}) {
    const cleanSpanId = String(spanId ?? '').trim()
    if (!cleanSpanId) return false
    const existing = this.db.prepare(`SELECT * FROM trace_spans WHERE span_id = ?`).get(cleanSpanId)
    if (!existing) return false

    const endTs = Number(endedAt) || Date.now()
    const dur = Math.max(0, endTs - Number(existing.started_at || endTs))
    let nextEvidenceStr = existing.evidence_json || '{}'
    if (evidence && typeof evidence === 'object') {
      const merged = { ...(safeJsonParse(existing.evidence_json, {}) || {}), ...evidence }
      nextEvidenceStr = JSON.stringify(merged).slice(0, 4000)
    } else if (typeof evidence === 'string' && evidence.trim()) {
      nextEvidenceStr = evidence.slice(0, 4000)
    }

    this.db.prepare(`
      UPDATE trace_spans
      SET status = ?,
          error_code = COALESCE(NULLIF(?, ''), error_code),
          error_message = COALESCE(NULLIF(?, ''), error_message),
          output_summary = COALESCE(NULLIF(?, ''), output_summary),
          evidence_json = ?,
          ended_at = ?,
          duration_ms = ?
      WHERE span_id = ?
    `).run(
      String(status ?? 'ok').slice(0, 32),
      String(errorCode ?? '').slice(0, 80),
      String(errorMessage ?? '').slice(0, 400),
      String(outputSummary ?? '').slice(0, 600),
      nextEvidenceStr,
      endTs,
      dur,
      cleanSpanId,
    )

    const isError = status === 'error' || status === 'blocked'
    const isAnomaly = status === 'dispatched_unverified' || existing.kind === 'anomaly'
    this.upsertTrace({
      traceId: existing.trace_id,
      hasError: isError,
      hasAnomaly: isAnomaly,
      errorSummary: isError || isAnomaly ? (errorMessage || errorCode || `${existing.actor}:${existing.name}:${status}`) : '',
      updatedAt: endTs,
    })
    return true
  }

  listTraces({
    limit = 50,
    status = '',
    hasError = null,
    hasAnomaly = null,
    taskId = '',
    channelId = '',
    rootKind = '',
  } = {}) {
    const where = []
    const params = []
    if (status) {
      where.push('status = ?')
      params.push(String(status))
    }
    if (hasError === true) where.push('has_error = 1')
    else if (hasError === false) where.push('has_error = 0')
    if (hasAnomaly === true) where.push('has_anomaly = 1')
    else if (hasAnomaly === false) where.push('has_anomaly = 0')
    if (taskId) {
      where.push('task_id = ?')
      params.push(String(taskId))
    }
    if (channelId) {
      where.push('channel_id = ?')
      params.push(String(channelId))
    }
    if (rootKind) {
      where.push('root_kind = ?')
      params.push(String(rootKind))
    }
    const whereSql = where.length > 0 ? `WHERE ${where.join(' AND ')}` : ''
    const capped = Math.max(1, Math.min(500, Number(limit) || 50))
    const rows = this.db.prepare(`
      SELECT trace_id AS traceId, root_kind AS rootKind, channel_id AS channelId,
             task_id AS taskId, session_id AS sessionId, title, status,
             has_error AS hasError, has_anomaly AS hasAnomaly,
             error_summary AS errorSummary, started_at AS startedAt,
             ended_at AS endedAt, updated_at AS updatedAt,
             (SELECT COUNT(*) FROM trace_spans s WHERE s.trace_id = traces.trace_id) AS spanCount
      FROM traces
      ${whereSql}
      ORDER BY updated_at DESC
      LIMIT ?
    `).all(...params, capped)
    return rows.map((r) => ({
      ...r,
      hasError: Boolean(r.hasError),
      hasAnomaly: Boolean(r.hasAnomaly),
    }))
  }

  getTrace(traceId) {
    const cleanId = String(traceId ?? '').trim()
    if (!cleanId) return null
    const row = this.db.prepare(`
      SELECT trace_id AS traceId, root_kind AS rootKind, channel_id AS channelId,
             task_id AS taskId, session_id AS sessionId, title, status,
             has_error AS hasError, has_anomaly AS hasAnomaly,
             error_summary AS errorSummary, started_at AS startedAt,
             ended_at AS endedAt, updated_at AS updatedAt
      FROM traces WHERE trace_id = ?
    `).get(cleanId)
    if (!row) return null
    const spans = this.db.prepare(`
      SELECT id, span_id AS spanId, trace_id AS traceId, parent_span_id AS parentSpanId,
             actor, kind, name, session_id AS sessionId, session_seq AS sessionSeq,
             task_id AS taskId, call_id AS callId, status, error_code AS errorCode,
             error_message AS errorMessage, input_summary AS inputSummary,
             output_summary AS outputSummary, evidence_json AS evidenceJson,
             started_at AS startedAt, ended_at AS endedAt, duration_ms AS durationMs
      FROM trace_spans WHERE trace_id = ? ORDER BY id ASC
    `).all(cleanId).map((s) => ({
      ...s,
      evidence: safeJsonParse(s.evidenceJson, {}),
    }))
    return {
      ...row,
      hasError: Boolean(row.hasError),
      hasAnomaly: Boolean(row.hasAnomaly),
      spans,
    }
  }

  getTraceByTaskId(taskId) {
    const cleanTaskId = String(taskId ?? '').trim()
    if (!cleanTaskId) return null
    const row = this.db.prepare(`
      SELECT trace_id AS traceId FROM traces WHERE task_id = ? ORDER BY updated_at DESC LIMIT 1
    `).get(cleanTaskId)
    return row ? this.getTrace(row.traceId) : null
  }

  // ---------------------------------------------------------------------------
  // RSI: 技能记录 / App 注意事项
  // ---------------------------------------------------------------------------

  upsertSkillRecord({
    name,
    path = '',
    status = 'trial',
    successCount = 0,
    failCount = 0,
    outcomes = [],
    lastOutcomeAt = null,
    archivedAt = null,
    rsiRunId = null,
  }) {
    const cleanName = String(name ?? '').trim()
    if (!cleanName) throw new Error('Skill name is required')
    const now = Date.now()
    const existing = this.getSkillRecord(cleanName)
    this.db.prepare(`
      INSERT INTO skill_records (
        name, path, status, success_count, fail_count, outcomes, last_outcome_at, archived_at, rsi_run_id,
        created_at, updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(name) DO UPDATE SET
        path = excluded.path,
        status = excluded.status,
        success_count = excluded.success_count,
        fail_count = excluded.fail_count,
        outcomes = excluded.outcomes,
        last_outcome_at = excluded.last_outcome_at,
        archived_at = excluded.archived_at,
        rsi_run_id = excluded.rsi_run_id,
        updated_at = excluded.updated_at
    `).run(
      cleanName,
      String(path ?? ''),
      String(status ?? 'trial'),
      Math.max(0, Math.trunc(Number(successCount) || 0)),
      Math.max(0, Math.trunc(Number(failCount) || 0)),
      JSON.stringify(Array.isArray(outcomes) ? outcomes : []),
      lastOutcomeAt === null || lastOutcomeAt === undefined ? null : Math.trunc(Number(lastOutcomeAt)),
      archivedAt === null || archivedAt === undefined ? null : Math.trunc(Number(archivedAt)),
      rsiRunId === null || rsiRunId === undefined ? null : Math.trunc(Number(rsiRunId)),
      existing?.createdAt ?? now,
      now,
    )
    return this.getSkillRecord(cleanName)
  }

  #hydrateSkillRecord(row) {
    if (!row) return null
    return {
      ...row,
      outcomes: safeJsonParse(row.outcomes, []),
      successCount: Number(row.successCount ?? 0),
      failCount: Number(row.failCount ?? 0),
      archivedAt: row.archivedAt === null || row.archivedAt === undefined ? null : Number(row.archivedAt),
      lastOutcomeAt: row.lastOutcomeAt === null || row.lastOutcomeAt === undefined ? null : Number(row.lastOutcomeAt),
      rsiRunId: row.rsiRunId === null || row.rsiRunId === undefined ? null : Number(row.rsiRunId),
    }
  }

  getSkillRecord(name) {
    const row = this.db.prepare(`
      SELECT name, path, status, success_count AS successCount, fail_count AS failCount, outcomes,
             last_outcome_at AS lastOutcomeAt, archived_at AS archivedAt, rsi_run_id AS rsiRunId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM skill_records WHERE name = ?
    `).get(String(name ?? '').trim())
    return this.#hydrateSkillRecord(row)
  }

  listSkillRecords({ status = null } = {}) {
    const rows = status
      ? this.db.prepare(`
          SELECT name, path, status, success_count AS successCount, fail_count AS failCount, outcomes,
                 last_outcome_at AS lastOutcomeAt, archived_at AS archivedAt, rsi_run_id AS rsiRunId,
                 created_at AS createdAt, updated_at AS updatedAt
          FROM skill_records WHERE status = ? ORDER BY updated_at DESC
        `).all(String(status))
      : this.db.prepare(`
          SELECT name, path, status, success_count AS successCount, fail_count AS failCount, outcomes,
                 last_outcome_at AS lastOutcomeAt, archived_at AS archivedAt, rsi_run_id AS rsiRunId,
                 created_at AS createdAt, updated_at AS updatedAt
          FROM skill_records ORDER BY updated_at DESC
        `).all()
    return rows.map((row) => this.#hydrateSkillRecord(row))
  }

  upsertAppNote({ app, body = '', previousBody = '', status = 'trial', successCount = 0, failCount = 0, archivedAt = null, rsiRunId = null }) {
    const cleanApp = String(app ?? '').trim()
    if (!cleanApp) throw new Error('App name is required')
    const now = Date.now()
    const existing = this.getAppNote(cleanApp)
    this.db.prepare(`
      INSERT INTO app_notes (app, body, previous_body, status, success_count, fail_count, archived_at, rsi_run_id, created_at, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(app) DO UPDATE SET
        body = excluded.body,
        previous_body = excluded.previous_body,
        status = excluded.status,
        success_count = excluded.success_count,
        fail_count = excluded.fail_count,
        archived_at = excluded.archived_at,
        rsi_run_id = excluded.rsi_run_id,
        updated_at = excluded.updated_at
    `).run(
      cleanApp,
      String(body ?? ''),
      String(previousBody ?? ''),
      String(status ?? 'trial'),
      Math.max(0, Math.trunc(Number(successCount) || 0)),
      Math.max(0, Math.trunc(Number(failCount) || 0)),
      archivedAt === null || archivedAt === undefined ? null : Math.trunc(Number(archivedAt)),
      rsiRunId === null || rsiRunId === undefined ? null : Math.trunc(Number(rsiRunId)),
      existing?.createdAt ?? now,
      now,
    )
    return this.getAppNote(cleanApp)
  }

  getAppNote(app) {
    const row = this.db.prepare(`
      SELECT app, body, previous_body AS previousBody, status, success_count AS successCount, fail_count AS failCount,
             archived_at AS archivedAt, rsi_run_id AS rsiRunId, created_at AS createdAt, updated_at AS updatedAt
      FROM app_notes WHERE app = ?
    `).get(String(app ?? '').trim())
    if (!row) return null
    return {
      ...row,
      successCount: Number(row.successCount ?? 0),
      failCount: Number(row.failCount ?? 0),
      archivedAt: row.archivedAt === null || row.archivedAt === undefined ? null : Number(row.archivedAt),
      rsiRunId: row.rsiRunId === null || row.rsiRunId === undefined ? null : Number(row.rsiRunId),
    }
  }

  listAppNotes({ status = null } = {}) {
    const rows = status
      ? this.db.prepare(`
          SELECT app, body, previous_body AS previousBody, status, success_count AS successCount, fail_count AS failCount,
                 archived_at AS archivedAt, rsi_run_id AS rsiRunId, created_at AS createdAt, updated_at AS updatedAt
          FROM app_notes WHERE status = ? ORDER BY updated_at DESC
        `).all(String(status))
      : this.db.prepare(`
          SELECT app, body, previous_body AS previousBody, status, success_count AS successCount, fail_count AS failCount,
                 archived_at AS archivedAt, rsi_run_id AS rsiRunId, created_at AS createdAt, updated_at AS updatedAt
          FROM app_notes ORDER BY updated_at DESC
        `).all()
    return rows.map((row) => ({
      ...row,
      successCount: Number(row.successCount ?? 0),
      failCount: Number(row.failCount ?? 0),
    }))
  }

  /** 注入用：优先取转正版，没有转正版就用试用版；全部为已归档时返回空。 */
  pickAppNotes(now = Date.now()) {
    const rows = this.listAppNotes().filter((row) => row.status !== 'archived' || row.archivedAt === null)
    const byApp = new Map()
    for (const row of rows) {
      const existing = byApp.get(row.app)
      if (!existing || (row.status === 'active' && existing.status !== 'active')) {
        byApp.set(row.app, row)
      }
    }
    return [...byApp.values()].filter((row) => row.status !== 'archived')
  }

  formatAppNotes(maxChars = 1500, now = Date.now()) {
    const notes = this.pickAppNotes(now)
    if (notes.length === 0) return ''
    const lines = []
    let used = 0
    for (const note of notes) {
      const tag = note.status === 'trial' ? '（试用）' : ''
      const line = `- 【${note.app}】${tag}${note.body}`
      if (used + line.length + 1 > maxChars) break
      lines.push(line)
      used += line.length + 1
    }
    return lines.join('\n')
  }

  // ---------------------------------------------------------------------------
  // RSI: 运行断点 / 快照 / 回滚
  // ---------------------------------------------------------------------------

  createRsiRun({ trigger = 'schedule', phase = 'snapshot', notes = {} } = {}) {
    const now = Date.now()
    const result = this.db.prepare(`
      INSERT INTO rsi_runs (trigger, phase, status, rollback_status, notes, started_at)
      VALUES (?, ?, 'running', 'none', ?, ?)
    `).run(String(trigger), String(phase), JSON.stringify(notes ?? {}), now)
    return this.getRsiRun(Number(result.lastInsertRowid))
  }

  getRsiRun(id) {
    const row = this.db.prepare(`
      SELECT id, trigger, phase, status, rollback_status AS rollbackStatus, notes, started_at AS startedAt,
             finished_at AS finishedAt
      FROM rsi_runs WHERE id = ?
    `).get(Number(id))
    if (!row) return null
    return {
      ...row,
      notes: safeJsonParse(row.notes, {}),
      finishedAt: row.finishedAt === null || row.finishedAt === undefined ? null : Number(row.finishedAt),
    }
  }

  updateRsiRun(id, { phase, status, rollbackStatus, notes, finishedAt } = {}) {
    const existing = this.getRsiRun(id)
    if (!existing) return null
    const mergedNotes = notes === undefined ? existing.notes : { ...existing.notes, ...(notes ?? {}) }
    this.db.prepare(`
      UPDATE rsi_runs SET phase = ?, status = ?, rollback_status = ?, notes = ?, finished_at = ? WHERE id = ?
    `).run(
      phase ?? existing.phase,
      status ?? existing.status,
      rollbackStatus ?? existing.rollbackStatus,
      JSON.stringify(mergedNotes),
      finishedAt === undefined ? existing.finishedAt : finishedAt,
      existing.id,
    )
    return this.getRsiRun(existing.id)
  }

  listRsiRuns({ limit = 20 } = {}) {
    const rows = this.db.prepare(`
      SELECT id, trigger, phase, status, rollback_status AS rollbackStatus, notes, started_at AS startedAt,
             finished_at AS finishedAt
      FROM rsi_runs ORDER BY id DESC LIMIT ?
    `).all(Math.max(1, Math.min(200, Number(limit) || 20)))
    return rows.map((row) => ({
      ...row,
      notes: safeJsonParse(row.notes, {}),
      finishedAt: row.finishedAt === null || row.finishedAt === undefined ? null : Number(row.finishedAt),
    }))
  }

  getLastDreamRun({ statuses = ['done', 'paused'] } = {}) {
    const placeholders = statuses.map(() => '?').join(', ')
    const row = this.db.prepare(`
      SELECT id, trigger, phase, status, rollback_status AS rollbackStatus, notes, started_at AS startedAt,
             finished_at AS finishedAt
      FROM rsi_runs WHERE status IN (${placeholders}) ORDER BY id DESC LIMIT 1
    `).get(...statuses)
    if (!row) return null
    return {
      ...row,
      notes: safeJsonParse(row.notes, {}),
      finishedAt: row.finishedAt === null || row.finishedAt === undefined ? null : Number(row.finishedAt),
    }
  }

  createRsiSnapshot({ runId, payload }) {
    const result = this.db.prepare(`
      INSERT INTO rsi_snapshots (run_id, payload, created_at) VALUES (?, ?, ?)
    `).run(Number(runId), JSON.stringify(payload ?? {}), Date.now())
    return Number(result.lastInsertRowid)
  }

  getRsiSnapshot(runId) {
    const row = this.db.prepare(`
      SELECT id, run_id AS runId, payload, created_at AS createdAt
      FROM rsi_snapshots WHERE run_id = ? ORDER BY id DESC LIMIT 1
    `).get(Number(runId))
    if (!row) return null
    return { ...row, payload: safeJsonParse(row.payload, {}) }
  }

  /** 该次运行真正改动过的条目（回滚范围，只撤这一次做梦改的东西）。 */
  listRunTouchedMemories(runId) {
    return this.listMemories().filter((m) => m.rsiRunId === Number(runId))
  }

  /**
   * 回滚一次运行：凡是被该 run 打过 rsi_run_id 标记的行，若快照里存在则恢复原样，否则删除。
   * 用户手动修改过的行（rsi_run_id 未指向该 run）完全不动。
   */
  rollbackRun(runId, payload) {
    const id = Number(runId)
    const snap = payload ?? this.getRsiSnapshot(id)?.payload ?? null
    if (!snap) return { restored: 0, deleted: 0, skipped: true }

    const snapMemories = new Map((snap.memories ?? []).map((m) => [Number(m.id), m]))
    const snapAppNotes = new Map((snap.appNotes ?? []).map((a) => [String(a.app), a]))
    const snapSkills = new Map((snap.skillRecords ?? []).map((s) => [String(s.name), s]))

    let restored = 0
    let deleted = 0

    for (const memory of this.listRunTouchedMemories(id)) {
      const origin = snapMemories.get(Number(memory.id))
      if (origin) {
        this.updateMemory(memory.id, {
          content: origin.content,
          kind: origin.kind,
          source: origin.source,
          expiresAt: origin.expiresAt ?? null,
          evidenceCount: origin.evidenceCount ?? 0,
          firstEvidenceAt: origin.firstEvidenceAt ?? null,
          lastEvidenceAt: origin.lastEvidenceAt ?? null,
          status: origin.status ?? 'active',
          signature: origin.signature ?? null,
          rsiRunId: null,
        })
        restored += 1
      } else {
        this.removeMemory(memory.id)
        deleted += 1
      }
    }

    for (const note of this.listAppNotes()) {
      if (Number(note.rsiRunId ?? -1) !== id) continue
      const origin = snapAppNotes.get(String(note.app))
      if (origin) {
        this.upsertAppNote({ ...origin, rsiRunId: null })
        restored += 1
      } else {
        this.db.prepare(`DELETE FROM app_notes WHERE app = ?`).run(String(note.app))
        deleted += 1
      }
    }

    for (const skill of this.listSkillRecords()) {
      if (Number(skill.rsiRunId ?? -1) !== id) continue
      const origin = snapSkills.get(String(skill.name))
      if (origin) {
        this.upsertSkillRecord({ ...origin, rsiRunId: null })
        restored += 1
      } else {
        this.db.prepare(`DELETE FROM skill_records WHERE name = ?`).run(String(skill.name))
        deleted += 1
      }
    }

    // 相处笔记：只有最后一次是被该 run 改过时才滚回快照，同时版本号 +1 让热窗尾插无感切回
    const currentRapport = this.getRapportNote()
    if (Number(currentRapport.rsiRunId ?? -1) === id) {
      const origin = snap.rapportNote ?? null
      const nextVersion = Math.max(currentRapport.version, Number(origin?.version ?? 0)) + 1
      const now = Date.now()
      this.db.prepare(`
        INSERT INTO rapport_note (id, body, user_directives, version, source, rsi_run_id, updated_at)
        VALUES (1, ?, ?, ?, ?, NULL, ?)
        ON CONFLICT(id) DO UPDATE SET
          body = excluded.body,
          user_directives = excluded.user_directives,
          version = excluded.version,
          source = excluded.source,
          rsi_run_id = NULL,
          updated_at = excluded.updated_at
      `).run(
        String(origin?.body ?? ''),
        String(origin?.userDirectives ?? ''),
        nextVersion,
        origin?.source === 'user' ? 'user' : 'dream',
        now,
      )
      restored += 1
    }

    // 生活主线：只撤该 run 改过的行
    const snapThreads = new Map((snap.lifeThreads ?? []).map((t) => [Number(t.id), t]))
    for (const thread of this.listLifeThreads()) {
      if (Number(thread.rsiRunId ?? -1) !== id) continue
      const origin = snapThreads.get(Number(thread.id))
      if (origin) {
        this.db.prepare(`
          UPDATE life_threads SET title = ?, detail = ?, source = ?, status = ?, evidence_count = ?, expires_at = ?,
                 rsi_run_id = NULL, updated_at = ? WHERE id = ?
        `).run(
          String(origin.title ?? thread.title),
          String(origin.detail ?? ''),
          String(origin.source ?? 'chat'),
          String(origin.status ?? 'active'),
          Math.max(1, Math.trunc(Number(origin.evidenceCount ?? 1))),
          origin.expiresAt === null || origin.expiresAt === undefined ? null : Math.trunc(Number(origin.expiresAt)),
          Date.now(),
          thread.id,
        )
        restored += 1
      } else {
        this.db.prepare(`DELETE FROM life_threads WHERE id = ?`).run(thread.id)
        deleted += 1
      }
    }

    // 前台受理分寸等小笔记：最后一次由该 run 改写的才滚回，版本号 +1 让热窗尾插无感切回
    const snapNotes = snap.rsiNotes ?? {}
    for (const note of this.listRsiNotes()) {
      if (Number(note.rsiRunId ?? -1) !== id) continue
      const origin = snapNotes[note.key] ?? null
      this.#writeRsiNote(note.key, {
        body: String(origin?.body ?? ''),
        userDirectives: String(origin?.userDirectives ?? note.userDirectives ?? ''),
        version: Math.max(note.version, Number(origin?.version ?? 0)) + 1,
        source: origin?.source === 'user' ? 'user' : 'dream',
        rsiRunId: null,
      })
      restored += 1
    }

    // 主动开口策略等 kv：只撤该 run 写入的键
    const snapKv = snap.rsiKv ?? {}
    for (const row of this.db.prepare(`SELECT key, rsi_run_id AS rsiRunId FROM rsi_kv`).all()) {
      if (Number(row.rsiRunId ?? -1) !== id) continue
      if (Object.prototype.hasOwnProperty.call(snapKv, row.key)) {
        this.setKv(row.key, snapKv[row.key], { rsiRunId: null })
        restored += 1
      } else {
        this.db.prepare(`DELETE FROM rsi_kv WHERE key = ?`).run(row.key)
        deleted += 1
      }
    }

    return { restored, deleted, skipped: false, skillFiles: snap.skillFiles ?? [] }
  }

  // ---------------------------------------------------------------------------
  // Rapport Note（自由演化的「怎么和这个人相处」笔记，单行唯一生效 + 版本号保缓存）
  // ---------------------------------------------------------------------------

  getRapportNote() {
    const row = this.db.prepare(`
      SELECT body, user_directives AS userDirectives, version, source,
             rsi_run_id AS rsiRunId, updated_at AS updatedAt
      FROM rapport_note WHERE id = 1
    `).get()
    if (!row) {
      return {
        body: '',
        userDirectives: '',
        version: 0,
        source: 'dream',
        rsiRunId: null,
        updatedAt: 0,
      }
    }
    return {
      body: String(row.body ?? ''),
      userDirectives: String(row.userDirectives ?? ''),
      version: Number(row.version ?? 0),
      source: row.source === 'user' ? 'user' : 'dream',
      rsiRunId: row.rsiRunId === null || row.rsiRunId === undefined ? null : Number(row.rsiRunId),
      updatedAt: Number(row.updatedAt ?? 0),
    }
  }

  saveRapportNote({
    body,
    userDirectives,
    source = 'dream',
    rsiRunId = null,
    maxChars = DEFAULT_RAPPORT_CHAR_LIMIT,
  } = {}) {
    const existing = this.getRapportNote()
    const cleanBody = body === undefined ? existing.body : String(body ?? '').trim().slice(0, maxChars)
    const cleanDirectives = userDirectives === undefined
      ? existing.userDirectives
      : String(userDirectives ?? '').trim().slice(0, Math.min(300, maxChars))
    const nextVersion = existing.version + 1
    const safeSource = source === 'user' ? 'user' : 'dream'
    const now = Date.now()
    this.db.prepare(`
      INSERT INTO rapport_note (id, body, user_directives, version, source, rsi_run_id, updated_at)
      VALUES (1, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(id) DO UPDATE SET
        body = excluded.body,
        user_directives = excluded.user_directives,
        version = excluded.version,
        source = excluded.source,
        rsi_run_id = excluded.rsi_run_id,
        updated_at = excluded.updated_at
    `).run(cleanBody, cleanDirectives, nextVersion, safeSource, rsiRunId ?? null, now)
    return this.getRapportNote()
  }

  /** 快通道：用户在聊天中明确调整相处/表达方式时立刻落盘，版本号 +1，绝不推翻之前已定的其他底线。 */
  appendUserRapportDirective(directive, { maxChars = DEFAULT_RAPPORT_CHAR_LIMIT } = {}) {
    const line = String(directive ?? '').trim().replace(/\s+/g, ' ').slice(0, 160)
    if (!line) throw new Error('Rapport directive cannot be empty')
    const existing = this.getRapportNote()
    const lines = existing.userDirectives
      ? existing.userDirectives.split('\n').map((s) => s.trim()).filter(Boolean)
      : []
    const dedup = lines.filter((s) => s !== line)
    dedup.push(line)
    // 保留最新的若干条，控制在 300 字内
    while (dedup.join('\n').length > Math.min(300, maxChars) && dedup.length > 1) {
      dedup.shift()
    }
    return this.saveRapportNote({
      body: existing.body,
      userDirectives: dedup.join('\n'),
      source: 'user',
      rsiRunId: null,
      maxChars,
    })
  }

  formatRapportNote(maxChars = DEFAULT_RAPPORT_CHAR_LIMIT) {
    const note = this.getRapportNote()
    const parts = []
    if (note.userDirectives.trim()) {
      parts.push('【用户亲口定下的要求（必须遵守）】', note.userDirectives.trim())
    }
    if (note.body.trim()) {
      parts.push('【长期相处磨合出的理解与对照片段】', note.body.trim())
    }
    if (parts.length === 0) return ''
    return parts.join('\n').slice(0, maxChars)
  }

  // ---------------------------------------------------------------------------
  // RSI notes（前台受理分寸等：用户反馈当场生效 + 做梦整理，版本号保 KV Cache）
  // ---------------------------------------------------------------------------

  #writeRsiNote(key, { body, userDirectives, version, source, rsiRunId }) {
    this.db.prepare(`
      INSERT INTO rsi_notes (key, body, user_directives, version, source, rsi_run_id, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(key) DO UPDATE SET
        body = excluded.body,
        user_directives = excluded.user_directives,
        version = excluded.version,
        source = excluded.source,
        rsi_run_id = excluded.rsi_run_id,
        updated_at = excluded.updated_at
    `).run(
      String(key),
      String(body ?? ''),
      String(userDirectives ?? ''),
      Math.max(0, Math.trunc(Number(version) || 0)),
      source === 'user' ? 'user' : 'dream',
      rsiRunId === null || rsiRunId === undefined ? null : Math.trunc(Number(rsiRunId)),
      Date.now(),
    )
  }

  getRsiNote(key) {
    const row = this.db.prepare(`
      SELECT key, body, user_directives AS userDirectives, version, source, rsi_run_id AS rsiRunId, updated_at AS updatedAt
      FROM rsi_notes WHERE key = ?
    `).get(String(key))
    if (!row) {
      return { key: String(key), body: '', userDirectives: '', version: 0, source: 'dream', rsiRunId: null, updatedAt: 0 }
    }
    return {
      key: row.key,
      body: String(row.body ?? ''),
      userDirectives: String(row.userDirectives ?? ''),
      version: Number(row.version ?? 0),
      source: row.source === 'user' ? 'user' : 'dream',
      rsiRunId: row.rsiRunId === null || row.rsiRunId === undefined ? null : Number(row.rsiRunId),
      updatedAt: Number(row.updatedAt ?? 0),
    }
  }

  listRsiNotes() {
    return this.db.prepare(`SELECT key FROM rsi_notes ORDER BY key ASC`).all().map((row) => this.getRsiNote(row.key))
  }

  saveRsiNote(key, { body, userDirectives, source = 'dream', rsiRunId = null, maxChars = DEFAULT_RAPPORT_CHAR_LIMIT } = {}) {
    const existing = this.getRsiNote(key)
    this.#writeRsiNote(key, {
      body: body === undefined ? existing.body : String(body ?? '').trim().slice(0, maxChars),
      userDirectives: userDirectives === undefined ? existing.userDirectives : String(userDirectives ?? '').trim().slice(0, 400),
      version: existing.version + 1,
      source,
      rsiRunId,
    })
    return this.getRsiNote(key)
  }

  /** 快通道：用户当场反馈立即写入一条规则（去重、保留最新若干条），版本号 +1。 */
  appendRsiNoteDirective(key, directive) {
    const line = String(directive ?? '').trim().replace(/\s+/g, ' ').slice(0, 160)
    if (!line) throw new Error('Directive cannot be empty')
    const existing = this.getRsiNote(key)
    const lines = existing.userDirectives
      ? existing.userDirectives.split('\n').map((s) => s.trim()).filter(Boolean)
      : []
    const dedup = lines.filter((s) => s !== line)
    dedup.push(line)
    while (dedup.join('\n').length > 400 && dedup.length > 1) dedup.shift()
    return this.saveRsiNote(key, { userDirectives: dedup.join('\n'), source: 'user', rsiRunId: null })
  }

  formatRsiNote(key, maxChars = DEFAULT_RAPPORT_CHAR_LIMIT) {
    const note = this.getRsiNote(key)
    const parts = []
    if (note.userDirectives.trim()) parts.push('【他当场纠正过的（必须遵守）】', note.userDirectives.trim())
    if (note.body.trim()) parts.push('【夜间整理出的经验】', note.body.trim())
    if (parts.length === 0) return ''
    return parts.join('\n').slice(0, maxChars)
  }

  // ---------------------------------------------------------------------------
  // RSI kv（游标 / 策略 / 版本号）
  // ---------------------------------------------------------------------------

  getKv(key, fallback = null) {
    const row = this.db.prepare(`SELECT value FROM rsi_kv WHERE key = ?`).get(String(key))
    if (!row) return fallback
    return safeJsonParse(row.value, fallback)
  }

  setKv(key, value, { rsiRunId = null } = {}) {
    this.db.prepare(`
      INSERT INTO rsi_kv (key, value, rsi_run_id, updated_at) VALUES (?, ?, ?, ?)
      ON CONFLICT(key) DO UPDATE SET value = excluded.value, rsi_run_id = excluded.rsi_run_id, updated_at = excluded.updated_at
    `).run(
      String(key),
      JSON.stringify(value ?? null),
      rsiRunId === null || rsiRunId === undefined ? null : Math.trunc(Number(rsiRunId)),
      Date.now(),
    )
    return value
  }

  listKv() {
    const out = {}
    for (const row of this.db.prepare(`SELECT key, value FROM rsi_kv`).all()) {
      out[row.key] = safeJsonParse(row.value, null)
    }
    return out
  }

  // ---------------------------------------------------------------------------
  // 阶段性生活主线
  // ---------------------------------------------------------------------------

  #hydrateLifeThread(row) {
    if (!row) return null
    return {
      ...row,
      evidenceCount: Number(row.evidenceCount ?? 1),
      expiresAt: row.expiresAt === null || row.expiresAt === undefined ? null : Number(row.expiresAt),
      rsiRunId: row.rsiRunId === null || row.rsiRunId === undefined ? null : Number(row.rsiRunId),
    }
  }

  listLifeThreads({ status = null } = {}) {
    const sql = `
      SELECT id, title, detail, source, status, evidence_count AS evidenceCount, expires_at AS expiresAt,
             rsi_run_id AS rsiRunId, created_at AS createdAt, updated_at AS updatedAt
      FROM life_threads ${status ? 'WHERE status = ?' : ''} ORDER BY id ASC
    `
    const rows = status ? this.db.prepare(sql).all(String(status)) : this.db.prepare(sql).all()
    return rows.map((row) => this.#hydrateLifeThread(row))
  }

  getLifeThread(id) {
    return this.#hydrateLifeThread(this.db.prepare(`
      SELECT id, title, detail, source, status, evidence_count AS evidenceCount, expires_at AS expiresAt,
             rsi_run_id AS rsiRunId, created_at AS createdAt, updated_at AS updatedAt
      FROM life_threads WHERE id = ?
    `).get(Number(id)))
  }

  listActiveLifeThreads(now = Date.now()) {
    return this.listLifeThreads({ status: 'active' }).filter((t) => t.expiresAt === null || t.expiresAt > now)
  }

  #bumpLifeThreadVersion() {
    const next = Number(this.getKv('life_threads_version', 0) ?? 0) + 1
    this.db.prepare(`
      INSERT INTO rsi_kv (key, value, rsi_run_id, updated_at) VALUES ('life_threads_version', ?, NULL, ?)
      ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at
    `).run(JSON.stringify(next), Date.now())
    return next
  }

  getLifeThreadsVersion() {
    return Number(this.getKv('life_threads_version', 0) ?? 0)
  }

  /**
   * 新增或合并一条生活主线：同一件事（标题相似）只累加证据、顺延到期日，不重复建行。
   */
  upsertLifeThread({ title, detail = '', expiresAt = null, source = 'chat', rsiRunId = null, now = Date.now() }) {
    const cleanTitle = String(title ?? '').trim().slice(0, 60)
    if (!cleanTitle) throw new Error('Life thread title is required')
    const existing = this.listActiveLifeThreads(now).find((t) => isSameEvidence(t.title, cleanTitle, { threshold: 0.6 }))
    if (existing) {
      const nextExpires = expiresAt === null || existing.expiresAt === null
        ? null
        : Math.max(Number(existing.expiresAt), Number(expiresAt))
      this.db.prepare(`
        UPDATE life_threads SET detail = ?, evidence_count = ?, expires_at = ?, rsi_run_id = ?, updated_at = ? WHERE id = ?
      `).run(
        String(detail || existing.detail || '').slice(0, 200),
        existing.evidenceCount + 1,
        nextExpires,
        rsiRunId === null || rsiRunId === undefined ? existing.rsiRunId : Math.trunc(Number(rsiRunId)),
        now,
        existing.id,
      )
      this.#bumpLifeThreadVersion()
      return { status: 'merged', thread: this.getLifeThread(existing.id) }
    }
    const result = this.db.prepare(`
      INSERT INTO life_threads (title, detail, source, status, evidence_count, expires_at, rsi_run_id, created_at, updated_at)
      VALUES (?, ?, ?, 'active', 1, ?, ?, ?, ?)
    `).run(
      cleanTitle,
      String(detail ?? '').slice(0, 200),
      String(source ?? 'chat'),
      expiresAt === null || expiresAt === undefined ? null : Math.trunc(Number(expiresAt)),
      rsiRunId === null || rsiRunId === undefined ? null : Math.trunc(Number(rsiRunId)),
      now,
      now,
    )
    this.#bumpLifeThreadVersion()
    return { status: 'added', thread: this.getLifeThread(Number(result.lastInsertRowid)) }
  }

  updateLifeThread(id, { title, detail, status, expiresAt, rsiRunId } = {}) {
    const existing = this.getLifeThread(id)
    if (!existing) return null
    this.db.prepare(`
      UPDATE life_threads SET title = ?, detail = ?, status = ?, expires_at = ?, rsi_run_id = ?, updated_at = ? WHERE id = ?
    `).run(
      title === undefined ? existing.title : String(title).slice(0, 60),
      detail === undefined ? existing.detail : String(detail).slice(0, 200),
      status === undefined ? existing.status : String(status),
      expiresAt === undefined ? existing.expiresAt : (expiresAt === null ? null : Math.trunc(Number(expiresAt))),
      rsiRunId === undefined ? existing.rsiRunId : (rsiRunId === null ? null : Math.trunc(Number(rsiRunId))),
      Date.now(),
      existing.id,
    )
    this.#bumpLifeThreadVersion()
    return this.getLifeThread(existing.id)
  }

  /** 到期的主线自动归档（标记 archived，不物理删除）。 */
  archiveExpiredLifeThreads(now = Date.now(), { rsiRunId = null } = {}) {
    const expired = this.listLifeThreads({ status: 'active' }).filter((t) => t.expiresAt !== null && t.expiresAt <= now)
    for (const thread of expired) {
      this.db.prepare(`UPDATE life_threads SET status = 'archived', rsi_run_id = ?, updated_at = ? WHERE id = ?`).run(
        rsiRunId === null || rsiRunId === undefined ? thread.rsiRunId : Math.trunc(Number(rsiRunId)),
        now,
        thread.id,
      )
    }
    if (expired.length > 0) this.#bumpLifeThreadVersion()
    return expired.map((t) => t.id)
  }

  formatLifeThreads(now = Date.now(), maxChars = 800) {
    const rows = this.listActiveLifeThreads(now)
    if (rows.length === 0) return ''
    const lines = []
    let used = 0
    for (const row of rows) {
      const until = row.expiresAt ? `（约到 ${formatMemoryDate(row.expiresAt)}）` : ''
      const line = `- [主线#${row.id}] ${row.title}${row.detail ? `：${row.detail}` : ''}${until}`
      if (used + line.length + 1 > maxChars) break
      lines.push(line)
      used += line.length + 1
    }
    return lines.join('\n')
  }

  // ---------------------------------------------------------------------------
  // 主动触达台账
  // ---------------------------------------------------------------------------

  #hydrateProactive(row) {
    if (!row) return null
    return {
      ...row,
      notified: Boolean(row.notified),
      messageId: row.messageId === null || row.messageId === undefined ? null : Number(row.messageId),
      resolvedAt: row.resolvedAt === null || row.resolvedAt === undefined ? null : Number(row.resolvedAt),
    }
  }

  recordProactiveEvent({ cueId, channelId = null, messageId = null, trigger = '', headline = '', notified = true, createdAt = Date.now() }) {
    const id = String(cueId ?? '').trim()
    if (!id) throw new Error('cueId is required')
    this.db.prepare(`
      INSERT INTO proactive_events (cue_id, channel_id, message_id, trigger, headline, notified, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(cue_id) DO NOTHING
    `).run(
      id,
      channelId === null || channelId === undefined ? null : String(channelId),
      messageId === null || messageId === undefined ? null : Math.trunc(Number(messageId)),
      String(trigger ?? ''),
      String(headline ?? '').slice(0, 120),
      notified ? 1 : 0,
      createdAt,
    )
    return this.getProactiveEvent(id)
  }

  getProactiveEvent(cueId) {
    return this.#hydrateProactive(this.db.prepare(`
      SELECT id, cue_id AS cueId, channel_id AS channelId, message_id AS messageId, trigger, headline, notified,
             outcome, resolved_at AS resolvedAt, created_at AS createdAt
      FROM proactive_events WHERE cue_id = ? OR (message_id IS NOT NULL AND CAST(message_id AS TEXT) = ?)
      ORDER BY id DESC LIMIT 1
    `).get(String(cueId ?? ''), String(cueId ?? '')))
  }

  listProactiveEvents({ since = 0, limit = 500 } = {}) {
    return this.db.prepare(`
      SELECT id, cue_id AS cueId, channel_id AS channelId, message_id AS messageId, trigger, headline, notified,
             outcome, resolved_at AS resolvedAt, created_at AS createdAt
      FROM proactive_events WHERE created_at >= ? ORDER BY id DESC LIMIT ?
    `).all(Number(since), Math.max(1, Math.min(5000, Number(limit) || 500))).map((row) => this.#hydrateProactive(row))
  }

  /** 结算一次主动触达：已有结果时只允许「嫌烦」覆盖（更强的负信号）。 */
  resolveProactiveEvent(cueId, outcome, { now = Date.now() } = {}) {
    const existing = this.getProactiveEvent(cueId)
    if (!existing) return null
    if (existing.outcome && existing.outcome !== 'ignored' && outcome !== 'annoyed') return existing
    this.db.prepare(`UPDATE proactive_events SET outcome = ?, resolved_at = ? WHERE id = ?`).run(String(outcome), now, existing.id)
    return this.getProactiveEvent(existing.cueId)
  }

  latestUnresolvedProactiveEvent({ channelId = null, withinMs = 10 * 60 * 1000, now = Date.now() } = {}) {
    const row = channelId
      ? this.db.prepare(`
          SELECT cue_id AS cueId FROM proactive_events
          WHERE outcome IS NULL AND created_at >= ? AND (channel_id = ? OR channel_id IS NULL)
          ORDER BY id DESC LIMIT 1
        `).get(Number(now) - withinMs, String(channelId))
      : this.db.prepare(`
          SELECT cue_id AS cueId FROM proactive_events WHERE outcome IS NULL AND created_at >= ? ORDER BY id DESC LIMIT 1
        `).get(Number(now) - withinMs)
    return row ? this.getProactiveEvent(row.cueId) : null
  }

  /** 超过时限没人理的主动触达记为「忽略」。 */
  sweepIgnoredProactiveEvents({ now = Date.now(), afterMs = 30 * 60 * 1000 } = {}) {
    const rows = this.db.prepare(`
      SELECT cue_id AS cueId, channel_id AS channelId FROM proactive_events WHERE outcome IS NULL AND created_at <= ?
    `).all(Number(now) - afterMs)
    for (const row of rows) {
      this.db.prepare(`UPDATE proactive_events SET outcome = 'ignored', resolved_at = ? WHERE cue_id = ?`).run(now, row.cueId)
    }
    return rows
  }

  // ---------------------------------------------------------------------------
  // Living Summaries (Markdown cards + organizer cursors)
  // ---------------------------------------------------------------------------

  upsertSummary({
    id,
    channelId = EVERYTHING_CHANNEL_ID,
    title,
    content = '',
    pinned,
    updatedBy = 'agent',
  }) {
    const trimmedTitle = String(title ?? '').trim()
    if (!trimmedTitle) throw new Error('Summary title is required')
    const now = Date.now()
    const summaryId = id ? String(id).trim() : slugifyId('sum', trimmedTitle)
    const existing = this.getSummary(summaryId)
    if (existing) {
      const nextPinned = pinned === undefined ? existing.pinned : Boolean(pinned)
      this.db.prepare(`
        UPDATE summaries
        SET channel_id = ?, title = ?, content = ?, pinned = ?, updated_by = ?, updated_at = ?
        WHERE id = ?
      `).run(channelId ?? existing.channelId, trimmedTitle, String(content), nextPinned ? 1 : 0, updatedBy, now, summaryId)
    } else {
      this.db.prepare(`
        INSERT INTO summaries (id, channel_id, title, content, pinned, updated_by, created_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
      `).run(summaryId, channelId, trimmedTitle, String(content), pinned ? 1 : 0, updatedBy, now, now)
    }
    return this.getSummary(summaryId)
  }

  deleteSummary(id) {
    const result = this.db.prepare(`DELETE FROM summaries WHERE id = ?`).run(String(id))
    return result.changes > 0
  }

  getSummary(idOrTitle) {
    const key = String(idOrTitle ?? '').trim()
    if (!key) return null
    const row = this.db.prepare(`
      SELECT id, channel_id AS channelId, title, content, pinned,
             updated_by AS updatedBy, created_at AS createdAt, updated_at AS updatedAt
      FROM summaries
      WHERE id = ? OR title = ?
      LIMIT 1
    `).get(key, key)
    if (!row) return null
    return { ...row, pinned: Boolean(row.pinned) }
  }

  listSummaryTitles({ channelId = null, limit = 200 } = {}) {
    const safeLimit = limit === null ? null : Math.max(1, Math.min(2000, Math.trunc(Number(limit) || 200)))
    const limitClause = safeLimit === null ? '' : 'LIMIT ?'
    const rows = channelId
      ? this.db.prepare(`
          SELECT id, channel_id AS channelId, title, pinned, updated_by AS updatedBy, updated_at AS updatedAt
          FROM summaries
          WHERE channel_id = ? OR channel_id IS NULL
          ORDER BY pinned DESC, updated_at DESC
          ${limitClause}
        `).all(...(safeLimit === null ? [channelId] : [channelId, safeLimit]))
      : this.db.prepare(`
          SELECT id, channel_id AS channelId, title, pinned, updated_by AS updatedBy, updated_at AS updatedAt
          FROM summaries
          ORDER BY pinned DESC, updated_at DESC
          ${limitClause}
        `).all(...(safeLimit === null ? [] : [safeLimit]))
    return rows.map((row) => ({ ...row, pinned: Boolean(row.pinned) }))
  }

  /**
   * 有界摘要标题目录：返回全部置顶摘要 + 最近更新的 Top-N 非置顶摘要（绝不加载正文）。
   */
  listSummaryCatalog({ channelId = null, maxActive = 20 } = {}) {
    const safeMaxActive = Math.max(0, Math.trunc(Number(maxActive ?? 20)))
    const allTitles = this.listSummaryTitles({ channelId })
    const pinned = []
    const active = []
    for (const item of allTitles) {
      if (item.pinned) pinned.push(item)
      else active.push(item)
    }
    const keptActive = active.slice(0, safeMaxActive)
    const omittedCount = Math.max(0, active.length - keptActive.length)
    return {
      items: [...pinned, ...keptActive],
      pinnedCount: pinned.length,
      activeCount: keptActive.length,
      totalCount: allTitles.length,
      omittedCount,
    }
  }

  /**
   * 按关键词检索全部摘要卡片（覆盖标题与正文，可触达建窗快照 Top-N 之外的较早卡片）。
   */
  searchSummaries({ query, channelId = null, limit = 10 } = {}) {
    const terms = String(query ?? '')
      .trim()
      .split(/\s+/)
      .filter(Boolean)
    if (terms.length === 0) return []

    const safeLimit = Math.max(1, Math.min(30, Number(limit) || 10))
    const whereParts = []
    const params = []

    if (channelId) {
      whereParts.push('(channel_id = ? OR channel_id IS NULL)')
      params.push(channelId)
    }
    for (const term of terms) {
      whereParts.push('(title LIKE ? OR content LIKE ?)')
      params.push(`%${term}%`, `%${term}%`)
    }
    params.push(safeLimit)

    const rows = this.db.prepare(`
      SELECT id, channel_id AS channelId, title, content, pinned,
             updated_by AS updatedBy, created_at AS createdAt, updated_at AS updatedAt
      FROM summaries
      WHERE ${whereParts.join(' AND ')}
      ORDER BY pinned DESC, updated_at DESC
      LIMIT ?
    `).all(...params)

    return rows.map((row) => ({ ...row, pinned: Boolean(row.pinned) }))
  }

  listSummaries({ channelId = null, limit = 200 } = {}) {
    const safeLimit = limit === null ? null : Math.max(1, Math.min(2000, Math.trunc(Number(limit) || 200)))
    const limitClause = safeLimit === null ? '' : 'LIMIT ?'
    const rows = channelId
      ? this.db.prepare(`
          SELECT id, channel_id AS channelId, title, content, pinned,
                 updated_by AS updatedBy, created_at AS createdAt, updated_at AS updatedAt
          FROM summaries
          WHERE channel_id = ? OR channel_id IS NULL
          ORDER BY pinned DESC, updated_at DESC
          ${limitClause}
        `).all(...(safeLimit === null ? [channelId] : [channelId, safeLimit]))
      : this.db.prepare(`
          SELECT id, channel_id AS channelId, title, content, pinned,
                 updated_by AS updatedBy, created_at AS createdAt, updated_at AS updatedAt
          FROM summaries
          ORDER BY pinned DESC, updated_at DESC
          ${limitClause}
        `).all(...(safeLimit === null ? [] : [safeLimit]))
    return rows.map((row) => ({ ...row, pinned: Boolean(row.pinned) }))
  }

  listSummariesPage({ channelId = null, limit = 20, cursor = null } = {}) {
    const safeLimit = Math.max(1, Math.min(100, Math.trunc(Number(limit) || 20)))
    const whereParts = []
    const params = []
    if (channelId) {
      whereParts.push('(channel_id = ? OR channel_id IS NULL)')
      params.push(channelId)
    }
    const decoded = decodeCursor(cursor)
    if (decoded) {
      const [pinned, updatedAt, id] = decoded
      whereParts.push('(pinned < ? OR (pinned = ? AND (updated_at < ? OR (updated_at = ? AND id < ?))))')
      params.push(Number(pinned), Number(pinned), Number(updatedAt), Number(updatedAt), String(id))
    }
    params.push(safeLimit + 1)
    const rows = this.db.prepare(`
      SELECT id, channel_id AS channelId, title, content, pinned,
             updated_by AS updatedBy, created_at AS createdAt, updated_at AS updatedAt
      FROM summaries
      ${whereParts.length ? `WHERE ${whereParts.join(' AND ')}` : ''}
      ORDER BY pinned DESC, updated_at DESC, id DESC
      LIMIT ?
    `).all(...params)
    const hasMore = rows.length > safeLimit
    const items = rows.slice(0, safeLimit).map((row) => ({ ...row, pinned: Boolean(row.pinned) }))
    const last = items.at(-1)
    return {
      items,
      nextCursor: hasMore && last ? encodeCursor([last.pinned ? 1 : 0, last.updatedAt, last.id]) : null,
    }
  }

  getSummaryCursor(channelId) {
    const row = this.db.prepare(`
      SELECT last_message_id AS lastMessageId
      FROM summary_cursors
      WHERE channel_id = ?
    `).get(channelId)
    return Number(row?.lastMessageId ?? 0)
  }

  setSummaryCursor(channelId, lastMessageId) {
    const now = Date.now()
    this.db.prepare(`
      INSERT INTO summary_cursors (channel_id, last_message_id, updated_at)
      VALUES (?, ?, ?)
      ON CONFLICT(channel_id) DO UPDATE SET last_message_id = excluded.last_message_id, updated_at = excluded.updated_at
    `).run(channelId, Number(lastMessageId), now)
  }

  listMessagesAfter(channelId, afterId = 0, { limit = 40 } = {}) {
    return this.db.prepare(`
      SELECT id, channel_id AS channelId, role, content, created_at AS createdAt
      FROM messages
      WHERE channel_id = ? AND id > ?
      ORDER BY id ASC
      LIMIT ?
    `).all(channelId, Number(afterId), Math.max(1, Math.min(100, Number(limit) || 40)))
  }

  // ---------------------------------------------------------------------------
  // Background Worker Tasks (Todo ledger + structured reports)
  // ---------------------------------------------------------------------------

  #hydrateTask(row) {
    if (!row) return null
    const checklist = safeJsonParse(row.checklist, [])
    return {
      ...row,
      delivery: row.delivery === 'chat' ? 'chat' : 'todo',
      cardType: row.cardType ? String(row.cardType) : null,
      originMessageId: row.originMessageId !== null && row.originMessageId !== undefined
        ? Number(row.originMessageId)
        : null,
      question: safeJsonParse(row.question, null),
      artifacts: safeJsonParse(row.artifacts, []),
      checklist,
      todos: checklist,
    }
  }

  createTask({
    id,
    channelId = EVERYTHING_CHANNEL_ID,
    title,
    brief = '',
    originMessage = '',
    originMessageId = null,
    delivery = 'todo',
    cardType = null,
    status = 'queued',
  }) {
    const trimmedTitle = String(title ?? '').trim()
    if (!trimmedTitle) throw new Error('Task title is required')
    const taskId = id ? String(id).trim() : slugifyId('task', trimmedTitle)
    const normalizedDelivery = delivery === 'chat' ? 'chat' : 'todo'
    const normalizedCardType = cardType ? String(cardType).trim() : null
    const normalizedOriginMsgId = originMessageId !== null && originMessageId !== undefined && Number.isFinite(Number(originMessageId))
      ? Math.trunc(Number(originMessageId))
      : null
    const now = Date.now()
    const dshSessionId = `walnut-task-${sanitizeAsciiSessionPart(taskId)}`
    this.db.prepare(`
      INSERT INTO tasks (
        id, channel_id, title, brief, origin_message, origin_message_id, delivery, card_type, status,
        latest_report, question, artifacts, runs_count, dsh_session_id,
        created_at, updated_at
      )
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, '', NULL, '[]', 0, ?, ?, ?)
    `).run(
      taskId,
      channelId,
      trimmedTitle,
      String(brief),
      String(originMessage),
      normalizedOriginMsgId,
      normalizedDelivery,
      normalizedCardType,
      status,
      dshSessionId,
      now,
      now,
    )
    return this.getTask(taskId)
  }

  getTask(taskId) {
    const row = this.db.prepare(`
      SELECT id, channel_id AS channelId, title, brief, origin_message AS originMessage,
             origin_message_id AS originMessageId, delivery, card_type AS cardType,
             status, latest_report AS latestReport, question, artifacts, checklist,
             runs_count AS runsCount, dsh_session_id AS dshSessionId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM tasks
      WHERE id = ?
    `).get(taskId)
    return this.#hydrateTask(row)
  }

  updateTask(taskId, { status, latestReport, question, artifacts, checklist, cardType, incrementRuns = false } = {}) {
    const existing = this.getTask(taskId)
    if (!existing) throw new Error(`Unknown task: ${taskId}`)
    const now = Date.now()
    const nextQuestion = question === undefined ? existing.question : question
    const nextArtifacts = artifacts === undefined ? existing.artifacts : artifacts
    const nextChecklist = checklist === undefined ? existing.checklist : checklist
    const nextCardType = cardType === undefined ? existing.cardType : (cardType ? String(cardType).trim() : null)
    const nextRuns = existing.runsCount + (incrementRuns ? 1 : 0)

    this.db.prepare(`
      UPDATE tasks
      SET status = ?, latest_report = ?, question = ?, artifacts = ?, checklist = ?, card_type = ?, runs_count = ?, updated_at = ?
      WHERE id = ?
    `).run(
      status ?? existing.status,
      latestReport ?? existing.latestReport,
      nextQuestion ? JSON.stringify(nextQuestion) : null,
      JSON.stringify(nextArtifacts ?? []),
      JSON.stringify(Array.isArray(nextChecklist) ? nextChecklist : []),
      nextCardType,
      nextRuns,
      now,
      taskId,
    )
    return this.getTask(taskId)
  }

  recordTaskReport(taskId, { state, message = '', summary = '', question = null, artifacts = [] }) {
    const existing = this.getTask(taskId)
    if (!existing) throw new Error(`Unknown task: ${taskId}`)
    const now = Date.now()
    const cleanMessage = String(message ?? '').trim()
    const cleanSummary = String(summary ?? '').trim()
    const cleanArtifacts = Array.isArray(artifacts) ? artifacts.map(String) : []

    this.db.prepare(`
      INSERT INTO task_reports (task_id, state, message, summary, question, artifacts, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?)
    `).run(
      taskId,
      state,
      cleanMessage,
      cleanSummary,
      question ? JSON.stringify(question) : null,
      JSON.stringify(cleanArtifacts),
      now,
    )

    // 状态流转：
    // - needs_input 且没有 defaultOption → 停下等人确认 (needs_input)
    // - needs_input 且带有 defaultOption → 保持 working，同时挂出问题
    // - progress → 保持 working，内部静默记录进展
    // - ready / failed → 对应终态并清空待回答问题
    let nextStatus = existing.status
    let nextQuestion = existing.question
    if (state === 'ready') {
      nextStatus = 'ready'
      nextQuestion = null
    } else if (state === 'failed') {
      nextStatus = 'failed'
      nextQuestion = null
    } else if (state === 'needs_input') {
      nextQuestion = question
      nextStatus = question?.defaultOption ? 'working' : 'needs_input'
    } else if (state === 'progress') {
      if (existing.status === 'queued') nextStatus = 'working'
    }

    const mergedArtifacts = cleanArtifacts.length > 0
      ? [...new Set([...existing.artifacts, ...cleanArtifacts])]
      : existing.artifacts

    return this.updateTask(taskId, {
      status: nextStatus,
      latestReport: cleanMessage || existing.latestReport,
      question: nextQuestion,
      artifacts: mergedArtifacts,
    })
  }

  listTaskReports(taskId, { limit = 20 } = {}) {
    const rows = this.db.prepare(`
      SELECT id, task_id AS taskId, state, message, summary, question, artifacts, created_at AS createdAt
      FROM task_reports
      WHERE task_id = ?
      ORDER BY id DESC
      LIMIT ?
    `).all(taskId, Math.max(1, Math.min(100, Number(limit) || 20)))
    return rows.reverse().map((row) => ({
      ...row,
      question: safeJsonParse(row.question, null),
      artifacts: safeJsonParse(row.artifacts, []),
    }))
  }

  getAttentionCount({ channelId = null } = {}) {
    const row = channelId
      ? this.db.prepare(`
          SELECT COUNT(*) AS cnt
          FROM tasks
          WHERE channel_id = ?
            AND (status IN ('needs_input', 'ready', 'failed') OR (status = 'working' AND question IS NOT NULL))
        `).get(channelId)
      : this.db.prepare(`
          SELECT COUNT(*) AS cnt
          FROM tasks
          WHERE status IN ('needs_input', 'ready', 'failed')
             OR (status = 'working' AND question IS NOT NULL)
        `).get()
    return Number(row?.cnt ?? 0)
  }

  listTasksPage({ channelId = null, statuses = null, limit = 20, cursor = null } = {}) {
    const safeLimit = Math.max(1, Math.min(100, Math.trunc(Number(limit) || 20)))
    const where = []
    const params = []
    if (channelId) {
      where.push('channel_id = ?')
      params.push(channelId)
    }
    if (Array.isArray(statuses) && statuses.length > 0) {
      where.push(`status IN (${statuses.map(() => '?').join(', ')})`)
      params.push(...statuses)
    }
    const decoded = decodeCursor(cursor)
    if (decoded) {
      where.push('(updated_at < ? OR (updated_at = ? AND id < ?))')
      params.push(Number(decoded[0]), Number(decoded[0]), String(decoded[1]))
    }
    params.push(safeLimit + 1)
    const sql = `
      SELECT id, channel_id AS channelId, title, brief, origin_message AS originMessage,
             origin_message_id AS originMessageId, delivery, card_type AS cardType,
             status, latest_report AS latestReport, question, artifacts, checklist,
             runs_count AS runsCount, dsh_session_id AS dshSessionId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM tasks
      ${where.length ? `WHERE ${where.join(' AND ')}` : ''}
      ORDER BY updated_at DESC, id DESC
      LIMIT ?
    `
    const rows = this.db.prepare(sql).all(...params)
    const hasMore = rows.length > safeLimit
    const items = rows.slice(0, safeLimit).map((row) => this.#hydrateTask(row))
    const last = items.at(-1)
    return { items, nextCursor: hasMore && last ? encodeCursor([last.updatedAt, last.id]) : null }
  }

  listTasks({ channelId = null, statuses = null, limit = 30 } = {}) {
    const where = []
    const params = []
    if (channelId) {
      where.push('channel_id = ?')
      params.push(channelId)
    }
    if (Array.isArray(statuses) && statuses.length > 0) {
      where.push(`status IN (${statuses.map(() => '?').join(', ')})`)
      params.push(...statuses)
    }
    params.push(Math.max(1, Math.min(100, Number(limit) || 30)))

    const sql = `
      SELECT id, channel_id AS channelId, title, brief, origin_message AS originMessage,
             origin_message_id AS originMessageId, delivery, card_type AS cardType,
             status, latest_report AS latestReport, question, artifacts, checklist,
             runs_count AS runsCount, dsh_session_id AS dshSessionId,
             created_at AS createdAt, updated_at AS updatedAt
      FROM tasks
      ${where.length ? `WHERE ${where.join(' AND ')}` : ''}
      ORDER BY updated_at DESC
      LIMIT ?
    `
    return this.db.prepare(sql).all(...params).map((row) => this.#hydrateTask(row))
  }

  // ---------------------------------------------------------------------------
  // Ambient / External Event Cold Log
  // ---------------------------------------------------------------------------

  appendAmbientEvent(ev) {
    if (!ev || typeof ev !== 'object') return null
    const now = Date.now()
    const eventId = String(ev.id ?? `ev-${now}`)
    const kind = String(ev.kind ?? 'ambient_speech')
    const source = String(ev.source ?? ev.packageName ?? ev.sender ?? '')
    const speaker = String(ev.speaker ?? 'unknown')
    const text = String(ev.text ?? ev.body ?? ev.title ?? '').trim()
    const timestampMs = Number.isFinite(Number(ev.timestampMs)) ? Math.trunc(Number(ev.timestampMs)) : now
    const metadata = JSON.stringify({
      ...(ev.appName ? { appName: ev.appName } : {}),
      ...(ev.title ? { title: ev.title } : {}),
      ...(ev.sender ? { sender: ev.sender } : {}),
      ...(ev.sessionId ? { sessionId: ev.sessionId } : {}),
      ...(ev.durationMs ? { durationMs: ev.durationMs } : {}),
      ...(ev.confidence !== undefined ? { confidence: ev.confidence } : {}),
      ...(ev.speakerLabel ? { speakerLabel: ev.speakerLabel } : {}),
      ...(ev.speakerNote ? { speakerNote: ev.speakerNote } : {}),
      ...(ev.speakerScore !== undefined && ev.speakerScore !== null ? { speakerScore: ev.speakerScore } : {}),
      ...(ev.clientEventId ? { clientEventId: ev.clientEventId } : {}),
      ...(ev.allowLongTermMemory === false ? { allowLongTermMemory: false } : {}),
    })
    const res = this.db.prepare(`
      INSERT INTO ambient_events (event_id, kind, source, speaker, text, metadata, timestamp_ms, consumed_by, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?)
    `).run(eventId, kind, source, speaker, text, metadata, timestampMs, now)
    return {
      rowId: Number(res.lastInsertRowid),
      eventId,
      kind,
      source,
      speaker,
      text,
      timestampMs,
      createdAt: now,
    }
  }

  markAmbientEventsConsumed(eventIds, consumedBy) {
    if (!Array.isArray(eventIds) || eventIds.length === 0) return 0
    const cleanIds = eventIds.map((id) => String(id ?? '').trim()).filter(Boolean)
    if (cleanIds.length === 0) return 0
    const placeholders = cleanIds.map(() => '?').join(', ')
    const info = this.db.prepare(`
      UPDATE ambient_events
      SET consumed_by = ?
      WHERE event_id IN (${placeholders})
    `).run(String(consumedBy ?? 'consumed'), ...cleanIds)
    return Number(info.changes ?? 0)
  }

  listAmbientEvents({ limit = 50, sinceMs = null, unconsumedOnly = false, kind = null } = {}) {
    const where = []
    const params = []
    if (Number.isFinite(Number(sinceMs))) {
      where.push('timestamp_ms >= ?')
      params.push(Math.trunc(Number(sinceMs)))
    }
    if (unconsumedOnly) {
      where.push('consumed_by IS NULL')
    }
    if (kind) {
      where.push('kind = ?')
      params.push(String(kind))
    }
    params.push(Math.max(1, Math.min(200, Number(limit) || 50)))
    const rows = this.db.prepare(`
      SELECT id, event_id AS eventId, kind, source, speaker, text, metadata,
             timestamp_ms AS timestampMs, consumed_by AS consumedBy, created_at AS createdAt
      FROM ambient_events
      ${where.length ? `WHERE ${where.join(' AND ')}` : ''}
      ORDER BY timestamp_ms DESC, id DESC
      LIMIT ?
    `).all(...params)
    return rows.reverse().map((r) => ({
      ...r,
      metadata: safeJsonParse(r.metadata, {}),
    }))
  }
  // ---------------------------------------------------------------------------
  // Social Agent（社交前台会话、逐轮记录、授权）
  // ---------------------------------------------------------------------------

  getConsent(key) {
    const row = this.db.prepare(`
      SELECT key, version, granted, updated_at AS updatedAt FROM consents WHERE key = ?
    `).get(String(key))
    if (!row) return null
    return { key: row.key, version: Number(row.version), granted: Boolean(row.granted), updatedAt: Number(row.updatedAt) }
  }

  setConsent(key, version, granted, now = Date.now()) {
    const v = Math.max(1, Math.trunc(Number(version) || 1))
    this.db.prepare(`
      INSERT INTO consents (key, version, granted, updated_at) VALUES (?, ?, ?, ?)
      ON CONFLICT(key) DO UPDATE SET version = excluded.version, granted = excluded.granted, updated_at = excluded.updated_at
    `).run(String(key), v, granted ? 1 : 0, Math.trunc(Number(now) || Date.now()))
    return this.getConsent(key)
  }

  listConsents() {
    return this.db.prepare(`
      SELECT key, version, granted, updated_at AS updatedAt FROM consents ORDER BY key ASC
    `).all().map((row) => ({
      key: row.key,
      version: Number(row.version),
      granted: Boolean(row.granted),
      updatedAt: Number(row.updatedAt),
    }))
  }

  createSocialSession({ id, channelId = EVERYTHING_CHANNEL_ID, mode = 'passive', sceneCard = '', summary = '' } = {}) {
    const now = Date.now()
    const sessionId = String(id ?? `social-${now.toString(36)}-${Math.random().toString(36).slice(2, 8)}`)
    this.db.prepare(`
      INSERT INTO social_sessions (id, channel_id, mode, status, scene_card, summary, summary_cursor_turn_id, handoff_summary, started_at, ended_at)
      VALUES (?, ?, ?, 'active', ?, ?, 0, '', ?, NULL)
    `).run(sessionId, String(channelId), String(mode), String(sceneCard ?? ''), String(summary ?? ''), now)
    return this.getSocialSession(sessionId)
  }

  getSocialSession(id) {
    if (!id) return null
    const row = this.db.prepare(`
      SELECT id, channel_id AS channelId, mode, status, scene_card AS sceneCard, summary,
             summary_cursor_turn_id AS summaryCursorTurnId, handoff_summary AS handoffSummary,
             started_at AS startedAt, ended_at AS endedAt
      FROM social_sessions WHERE id = ?
    `).get(String(id))
    if (!row) return null
    return {
      ...row,
      summaryCursorTurnId: Number(row.summaryCursorTurnId ?? 0),
      startedAt: Number(row.startedAt),
      endedAt: row.endedAt === null || row.endedAt === undefined ? null : Number(row.endedAt),
    }
  }

  getLatestSocialSession(channelId = EVERYTHING_CHANNEL_ID, { activeOnly = false } = {}) {
    const rows = activeOnly
      ? this.db.prepare(`
          SELECT id FROM social_sessions WHERE channel_id = ? AND status = 'active' ORDER BY started_at DESC, rowid DESC LIMIT 1
        `).all(String(channelId))
      : this.db.prepare(`
          SELECT id FROM social_sessions WHERE channel_id = ? ORDER BY started_at DESC, rowid DESC LIMIT 1
        `).all(String(channelId))
    return rows.length > 0 ? this.getSocialSession(rows[0].id) : null
  }

  updateSocialSession(id, patch = {}) {
    const current = this.getSocialSession(id)
    if (!current) return null
    const next = {
      mode: patch.mode !== undefined ? String(patch.mode) : current.mode,
      status: patch.status !== undefined ? String(patch.status) : current.status,
      sceneCard: patch.sceneCard !== undefined ? String(patch.sceneCard) : current.sceneCard,
      summary: patch.summary !== undefined ? String(patch.summary) : current.summary,
      summaryCursorTurnId: patch.summaryCursorTurnId !== undefined
        ? Math.max(0, Math.trunc(Number(patch.summaryCursorTurnId) || 0))
        : current.summaryCursorTurnId,
      handoffSummary: patch.handoffSummary !== undefined ? String(patch.handoffSummary) : current.handoffSummary,
      endedAt: patch.endedAt !== undefined ? patch.endedAt : current.endedAt,
    }
    this.db.prepare(`
      UPDATE social_sessions
      SET mode = ?, status = ?, scene_card = ?, summary = ?, summary_cursor_turn_id = ?, handoff_summary = ?, ended_at = ?
      WHERE id = ?
    `).run(next.mode, next.status, next.sceneCard, next.summary, next.summaryCursorTurnId, next.handoffSummary, next.endedAt, String(id))
    return this.getSocialSession(id)
  }

  appendSocialTurn({
    sessionId,
    speakerKind = 'other',
    speakerLabel = null,
    speakerNote = null,
    text,
    origin = 'ambient_local_asr',
    chatMessageId = null,
    startedMs = null,
    endedMs = null,
  } = {}) {
    const session = this.getSocialSession(sessionId)
    if (!session) return null
    const cleanText = String(text ?? '').trim()
    if (!cleanText) return null
    const now = Date.now()
    const res = this.db.prepare(`
      INSERT INTO social_turns (session_id, speaker_kind, speaker_label, speaker_note, text, origin, chat_message_id, started_ms, ended_ms, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(
      String(sessionId),
      String(speakerKind || 'other'),
      speakerLabel === null || speakerLabel === undefined ? null : String(speakerLabel).slice(0, 64),
      speakerNote === null || speakerNote === undefined ? null : String(speakerNote).slice(0, 128),
      cleanText,
      String(origin || 'ambient_local_asr'),
      chatMessageId === null || chatMessageId === undefined ? null : Math.trunc(Number(chatMessageId)),
      startedMs === null || startedMs === undefined ? null : Math.trunc(Number(startedMs)),
      endedMs === null || endedMs === undefined ? null : Math.trunc(Number(endedMs)),
      now,
    )
    const row = this.db.prepare(`
      SELECT id, session_id AS sessionId, speaker_kind AS speakerKind, speaker_label AS speakerLabel,
             speaker_note AS speakerNote, text, origin, chat_message_id AS chatMessageId,
             started_ms AS startedMs, ended_ms AS endedMs, created_at AS createdAt
      FROM social_turns WHERE id = ?
    `).get(Number(res.lastInsertRowid))
    return row ?? null
  }

  listSocialTurns(sessionId, { afterId = null, limit = 50, desc = false } = {}) {
    if (!sessionId) return []
    const where = ['session_id = ?']
    const params = [String(sessionId)]
    if (afterId !== null && afterId !== undefined && Number.isFinite(Number(afterId))) {
      where.push('id > ?')
      params.push(Math.trunc(Number(afterId)))
    }
    const safeLimit = Math.max(1, Math.min(500, Math.trunc(Number(limit) || 50)))
    params.push(safeLimit)
    const rows = this.db.prepare(`
      SELECT id, session_id AS sessionId, speaker_kind AS speakerKind, speaker_label AS speakerLabel,
             speaker_note AS speakerNote, text, origin, chat_message_id AS chatMessageId,
             started_ms AS startedMs, ended_ms AS endedMs, created_at AS createdAt
      FROM social_turns
      WHERE ${where.join(' AND ')}
      ORDER BY id ${desc ? 'DESC' : 'ASC'}
      LIMIT ?
    `).all(...params)
    return desc ? rows : rows
  }

  listRecentSocialTurns(sessionId, limit = 10) {
    const rows = this.listSocialTurns(sessionId, { limit, desc: true })
    return rows.reverse()
  }

  getLatestHandoffSummary(channelId = EVERYTHING_CHANNEL_ID) {
    const row = this.db.prepare(`
      SELECT handoff_summary AS handoffSummary, ended_at AS endedAt FROM social_sessions
      WHERE channel_id = ? AND handoff_summary <> ''
      ORDER BY ended_at DESC, started_at DESC, rowid DESC LIMIT 1
    `).get(String(channelId))
    return row ? String(row.handoffSummary ?? '') : ''
  }
}
