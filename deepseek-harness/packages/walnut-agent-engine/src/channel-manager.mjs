import {
  createAssistantMessage,
  createSystemMessage,
  createUserMessage,
} from '@deepseek-ai/dsh-llm'
import { renderPrompt } from '@deepseek-ai/dsh-system-prompt'
import { EVERYTHING_CHANNEL_ID } from './store/walnut-store.mjs'
import {
  buildVolatileTailContext,
  createWindowSnapshotRegistry,
  DEFAULT_MAX_ACTIVE_SUMMARY_TITLES,
} from './plugins/channel-context.mjs'
import { inspectImageHeader } from './plugins/local-attachments.mjs'
import { FRONTDESK_PHONE_TOOLS, WORKER_PHONE_TOOLS } from './plugins/phone-tools.mjs'
import { WORKER_SANDBOX_TOOLS } from './plugins/sandbox-tools.mjs'
import { WORKER_CONNECTOR_TOOLS } from './plugins/connectors/index.mjs'
import { formatUserFacingLlmError } from './error-messages.mjs'

export const DEFAULT_LOW_WATERMARK_TOKENS = 8_000
export const DEFAULT_HIGH_WATERMARK_TOKENS = 16_000
export const DEFAULT_IDLE_CUT_MS = 30 * 60 * 1000
export const DEFAULT_TOPIC_GAP_MS = 10 * 60 * 1000
export const DEFAULT_HANDBACK_DEDUP_MS = 30 * 1000
export const DEFAULT_FRONTDESK_TOOL_BUDGET_MS = 2_000
export const DEFAULT_FRONTDESK_MAX_TOOL_STEPS = 2

const FRONTDESK_PHONE_TOOL_SET = new Set(FRONTDESK_PHONE_TOOLS)
const WORKER_ONLY_PHONE_TOOLS = WORKER_PHONE_TOOLS.filter((name) => !FRONTDESK_PHONE_TOOL_SET.has(name))

const FRONTDESK_BUDGET_EXEMPT_TOOLS = new Set([
  'task_dispatch',
  'task_message',
  'task_stop',
  'skill',
])

/**
 * 前台受理 Agent 黑名单剔除清单（4 类重型/独占能力）：
 * 1) Phone Use 手机屏幕操控类（仅放行 4 把纯只读传感器，其余物理隔离在 Worker）；
 * 2) MCP 外部工具与 MCP 资源工具（动态匹配 `mcp__*` + 3 把资源工具）；
 * 3) 沙盒与代码/文件重处理（WORKER_SANDBOX_TOOLS）；
 * 4) 后台长任务编排工具（subagent / goal / todo_write / exit_plan_mode）。
 * 其余轻量工具（记忆、摘要、历史检索、快速联网 web_search/web_fetch、轻量定时 schedule_*、只读手机感知）
 * 默认对前台开放，并由 2s / 2步硬预算兜底超时自动转后台。
 */
export const FRONTDESK_DENIED_TOOLS = [
  ...WORKER_ONLY_PHONE_TOOLS,
  ...WORKER_SANDBOX_TOOLS,
  ...WORKER_CONNECTOR_TOOLS,
  'list_mcp_resources',
  'list_mcp_resource_templates',
  'read_mcp_resource',
  'subagent',
  'subagent_fork',
  'list_agents',
  'wait_agent',
  'send_message',
  'interrupt_agent',
  'todo_write',
  'create_goal',
  'edit_goal',
  'update_goal',
  'get_goal',
  'pause_goal',
  'resume_goal',
  'complete_goal',
  'clear_goal',
  'exit_plan_mode',
]

const FRONTDESK_DENIED_TOOL_SET = new Set(FRONTDESK_DENIED_TOOLS)

export function isFrontdeskDeniedTool(toolName) {
  const n = String(toolName ?? '')
  return FRONTDESK_DENIED_TOOL_SET.has(n) || n.startsWith('mcp__') || n.endsWith('_goal')
}

/**
 * 兼容导出：历史白名单列表（当前已切换为黑名单模式 `FRONTDESK_DENIED_TOOLS`）。
 */
export const FRONTDESK_ALLOWED_TOOLS = [
  'forget_fact',
  'list_tasks',
  'read_message_context',
  'read_summary',
  'recall_messages',
  'remember_fact',
  'search_summaries',
  'skill',
  'task_dispatch',
  'task_message',
  'task_stop',
  'upsert_summary',
  'web_search',
  'web_fetch',
  'schedule_create',
  'schedule_list',
  'schedule_view',
  'schedule_edit',
  ...FRONTDESK_PHONE_TOOLS,
]

export function isWorkerOnlyPromptSection(sectionName) {
  const n = String(sectionName ?? '')
  return (
    n === 'mcp-resource-servers'
    || n.startsWith('mcp:')
    || n.startsWith('tool:subagent')
    || n === 'tool:goal'
    || n === 'tools:sdk'
    || n === 'tools:ptc-only'
    || n === 'walnut:sandbox-rules'
    || n === 'walnut:connector-index'
    || n.startsWith('plan:')
  )
}

function extractTextFromBlocks(blocks) {
  if (!Array.isArray(blocks)) return ''
  return blocks
    .filter((b) => b && b.type === 'text' && typeof b.text === 'string')
    .map((b) => b.text)
    .join('')
    .trim()
}

export function normalizeMessageSegments(rawSegments) {
  if (!Array.isArray(rawSegments)) return []
  const out = []
  for (const seg of rawSegments) {
    if (!seg || typeof seg !== 'object') continue
    const type = String(seg.type ?? '').trim().toLowerCase()
    if (type === 'text') {
      const text = String(seg.text ?? '')
      if (text.length > 0) {
        out.push({ type: 'text', text })
      }
    } else if (type === 'image') {
      const item = { type: 'image' }
      if (seg.id !== undefined && seg.id !== null && String(seg.id).trim()) item.id = String(seg.id).trim()
      if (seg.uri !== undefined && seg.uri !== null && String(seg.uri).trim()) item.uri = String(seg.uri).trim()
      if (seg.mimeType !== undefined && seg.mimeType !== null && String(seg.mimeType).trim()) {
        item.mimeType = String(seg.mimeType).trim()
      }
      if (seg.label !== undefined && seg.label !== null && String(seg.label).trim()) {
        item.label = String(seg.label).trim()
      }
      if (Number.isFinite(Number(seg.width)) && Number(seg.width) > 0) item.width = Math.trunc(Number(seg.width))
      if (Number.isFinite(Number(seg.height)) && Number(seg.height) > 0) item.height = Math.trunc(Number(seg.height))
      if (typeof seg.dataBase64 === 'string' && seg.dataBase64.length > 0) {
        item.dataBase64 = seg.dataBase64
      }
      out.push(item)
    } else if (type === 'file') {
      const item = { type: 'file' }
      if (seg.id !== undefined && seg.id !== null && String(seg.id).trim()) item.id = String(seg.id).trim()
      if (seg.uri !== undefined && seg.uri !== null && String(seg.uri).trim()) item.uri = String(seg.uri).trim()
      if (seg.name !== undefined && seg.name !== null && String(seg.name).trim()) {
        item.name = String(seg.name).trim()
      }
      if (seg.mimeType !== undefined && seg.mimeType !== null && String(seg.mimeType).trim()) {
        item.mimeType = String(seg.mimeType).trim()
      }
      if (Number.isFinite(Number(seg.sizeBytes)) && Number(seg.sizeBytes) >= 0) {
        item.sizeBytes = Math.trunc(Number(seg.sizeBytes))
      }
      if (typeof seg.dataBase64 === 'string' && seg.dataBase64.length > 0) {
        item.dataBase64 = seg.dataBase64
      }
      if (typeof seg.attachmentId === 'string' && seg.attachmentId.trim()) {
        item.attachmentId = seg.attachmentId.trim()
      }
      if (typeof seg.storedPath === 'string' && seg.storedPath.trim()) {
        item.storedPath = seg.storedPath.trim()
      }
      out.push(item)
    }
  }
  return out
}

export function synthesizeSegmentsContent(segments) {
  if (!Array.isArray(segments) || segments.length === 0) return ''
  const parts = []
  for (const seg of segments) {
    if (!seg) continue
    if (seg.type === 'text') {
      parts.push(String(seg.text ?? ''))
    } else if (seg.type === 'image') {
      parts.push(`[图片: ${seg.label || '图片'}]`)
    } else if (seg.type === 'file') {
      parts.push(`[文件: ${seg.name || '文件'}]`)
    }
  }
  return parts.join('').trim()
}

const SUPPORTED_INLINE_IMAGE_MIMES = new Set(['image/png', 'image/jpeg', 'image/webp', 'image/gif'])
const MAX_INLINE_TEXT_FILE_CHARS = 24_000
const MAX_QUOTED_MESSAGE_CHARS = 4_000

function normalizeReplyToMessageId(raw) {
  if (raw === null || raw === undefined || raw === '') return null
  const num = Number(raw)
  if (!Number.isFinite(num)) return null
  const id = Math.trunc(num)
  return id > 0 ? id : null
}

function describeQuotedSender(message) {
  if (message.role === 'user') return '用户'
  if (message.role === 'assistant') {
    const taskTitle = String(message.meta?.taskTitle ?? '').trim()
    const fromTask = message.meta?.fromTaskId ?? null
    if (fromTask || taskTitle) {
      return `助手（后台任务${taskTitle ? `「${taskTitle}」` : ''}发回的消息）`
    }
    return '助手'
  }
  if (message.role === 'system') return '系统'
  return String(message.role || '未知')
}

/**
 * 把被引用消息拼成模型可见的引用上下文；引用正文过长时截断，附件以占位符/文件清单保留。
 */
function formatQuotedMessageContext(message, { maxChars = MAX_QUOTED_MESSAGE_CHARS } = {}) {
  if (!message) return ''
  const rawBody = String(message.content ?? '').trim()
  const body = rawBody.length > maxChars
    ? `${rawBody.slice(0, maxChars)}\n…（引用内容已截断，仅保留前 ${maxChars} 字符）`
    : rawBody
  const artifacts = Array.isArray(message.meta?.artifacts)
    ? message.meta.artifacts.filter(Boolean).map(String)
    : []
  const lines = [
    '<walnut-quote-context>',
    '[引用上下文：以下是用户引用的历史消息，不是你本轮要回答的新消息；用户本轮的新消息在引用上下文之后。]',
    `[被引用消息 ID：${message.id}，发送者：${describeQuotedSender(message)}]`,
    '[被引用消息正文]',
    body || '（无文本内容）',
  ]
  if (artifacts.length > 0) {
    lines.push(`[附带文件：${artifacts.join('、')}]`)
  }
  lines.push('</walnut-quote-context>')
  return lines.join('\n')
}
const TEXT_FILE_EXTENSIONS = new Set([
  '.txt', '.md', '.markdown', '.json', '.jsonl', '.csv', '.tsv', '.xml', '.yaml', '.yml',
  '.toml', '.ini', '.cfg', '.conf', '.env', '.log', '.html', '.htm', '.css', '.scss',
  '.js', '.mjs', '.cjs', '.ts', '.tsx', '.jsx', '.py', '.kt', '.kts', '.java', '.go',
  '.rs', '.c', '.h', '.cpp', '.hpp', '.cs', '.rb', '.php', '.sh', '.bash', '.zsh',
  '.sql', '.gradle', '.properties', '.svg', '.diff', '.patch',
])
const TEXT_MIME_EXACT = new Set([
  'application/json',
  'application/xml',
  'application/javascript',
  'application/x-javascript',
  'application/typescript',
  'application/x-yaml',
  'application/yaml',
  'application/toml',
  'application/sql',
  'application/x-sh',
  'application/csv',
  'text/csv',
])

function decodeBase64Payload(rawValue, fallbackMime = '') {
  const raw = String(rawValue ?? '').trim()
  const match = /^data:([^;,]+);base64,(.+)$/s.exec(raw)
  const declared = (match ? match[1] : fallbackMime)?.trim().toLowerCase() || ''
  const base64Body = (match ? match[2] : raw).replace(/\s+/g, '')
  const buf = Buffer.from(base64Body, 'base64')
  const bytes = new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength)
  return { bytes, declared }
}

function decodeInlineImageSegment(seg) {
  const { bytes, declared } = decodeBase64Payload(seg.dataBase64, seg.mimeType)
  const normalizedDeclared = declared === 'image/jpg' ? 'image/jpeg' : declared
  const detected = inspectImageHeader(bytes)
  // 优先信任真实文件头探针结果，避免前端 MIME 声明与实际字节不符触发 IMAGE_TYPE_MISMATCH
  const mediaType = detected?.mediaType
    ?? (SUPPORTED_INLINE_IMAGE_MIMES.has(normalizedDeclared) ? normalizedDeclared : 'image/jpeg')
  return { bytes, mediaType }
}

function getFileExtension(name) {
  const str = String(name ?? '').trim().toLowerCase()
  const dot = str.lastIndexOf('.')
  return dot > 0 ? str.slice(dot) : ''
}

function looksLikeUtf8Text(bytes) {
  if (!(bytes instanceof Uint8Array) || bytes.byteLength === 0) return true
  const sampleLen = Math.min(bytes.byteLength, 4096)
  let suspicious = 0
  for (let i = 0; i < sampleLen; i++) {
    const b = bytes[i]
    if (b === 0) return false
    if (b < 0x09 || (b > 0x0d && b < 0x20 && b !== 0x1b)) {
      suspicious++
    }
  }
  return suspicious / sampleLen < 0.05
}

function isReadableTextFile(name, mimeType, bytes) {
  const mime = String(mimeType ?? '').trim().toLowerCase()
  const ext = getFileExtension(name)
  if (mime.startsWith('text/') || TEXT_MIME_EXACT.has(mime) || mime.endsWith('+json') || mime.endsWith('+xml')) {
    return looksLikeUtf8Text(bytes)
  }
  if (TEXT_FILE_EXTENSIONS.has(ext)) {
    return looksLikeUtf8Text(bytes)
  }
  if ((!mime || mime === 'application/octet-stream') && bytes.byteLength <= 512 * 1024) {
    return looksLikeUtf8Text(bytes)
  }
  return false
}

function formatByteSize(sizeBytes) {
  const n = Number(sizeBytes ?? 0)
  if (!Number.isFinite(n) || n < 0) return '0 B'
  if (n < 1024) return `${Math.trunc(n)} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / (1024 * 1024)).toFixed(2)} MB`
}

function attachmentSaveError(message, cause = null) {
  const err = new Error(message)
  err.statusCode = 422
  err.code = 'ATTACHMENT_SAVE_FAILED'
  if (cause) err.cause = cause
  return err
}

async function buildDshContentBlocks(ctx, segments, cleanText, liveTail, quoteContext = '') {
  const blocks = []
  const persistedSegments = []
  const attachments = typeof ctx?.get === 'function' ? ctx.get('attachments') : null
  if (Array.isArray(segments) && segments.length > 0) {
    for (const seg of segments) {
      if (seg.type === 'text') {
        if (seg.text) blocks.push({ type: 'text', text: seg.text })
        persistedSegments.push(seg)
      } else if (seg.type === 'image') {
        const { dataBase64: _dropBase64, ...metaSeg } = seg
        if (typeof seg.dataBase64 === 'string' && seg.dataBase64.length > 0) {
          if (!attachments || typeof attachments.saveImage !== 'function') {
            throw attachmentSaveError('Attachment image store is unavailable')
          }
          try {
            const { bytes, mediaType } = decodeInlineImageSegment(seg)
            if (bytes.byteLength === 0) {
              throw attachmentSaveError(`Empty image payload for "${seg.label || 'image'}"`)
            }
            const saved = await attachments.saveImage({
              data: bytes,
              mediaType,
              ...(seg.label ? { name: seg.label } : {}),
              ...(seg.width ? { widthHint: seg.width } : {}),
              ...(seg.height ? { heightHint: seg.height } : {}),
            })
            blocks.push({ type: 'image', attachment: saved })
            persistedSegments.push({
              ...metaSeg,
              mimeType: saved.mediaType,
              width: saved.width,
              height: saved.height,
              attachmentId: saved.attachmentId,
            })
          } catch (err) {
            if (err?.code === 'ATTACHMENT_SAVE_FAILED') throw err
            throw attachmentSaveError(`Failed to save image "${seg.label || 'image'}": ${err?.message ?? err}`, err)
          }
        } else {
          blocks.push({ type: 'text', text: `[图片: ${seg.label || '图片'}]` })
          persistedSegments.push(metaSeg)
        }
      } else if (seg.type === 'file') {
        const { dataBase64: _dropBase64, ...metaSeg } = seg
        if (typeof seg.dataBase64 === 'string' && seg.dataBase64.length > 0) {
          let bytes
          let fileName
          let mimeType
          let savedFile = null
          let hostPath = null
          try {
            const decoded = decodeBase64Payload(seg.dataBase64, seg.mimeType)
            bytes = decoded.bytes
            if (bytes.byteLength === 0) {
              throw attachmentSaveError(`Empty file payload for "${seg.name || 'file'}"`)
            }
            fileName = seg.name || 'file'
            mimeType = decoded.declared || seg.mimeType || 'application/octet-stream'
            if (attachments && typeof attachments.saveFile === 'function') {
              savedFile = await attachments.saveFile({ data: bytes, name: fileName })
              if (typeof attachments.fileHostPath === 'function') {
                hostPath = attachments.fileHostPath(savedFile)
              }
            }
          } catch (err) {
            if (err?.code === 'ATTACHMENT_SAVE_FAILED') throw err
            throw attachmentSaveError(`Failed to save file "${seg.name || 'file'}": ${err?.message ?? err}`, err)
          }

          const persistedFileSeg = {
            ...metaSeg,
            mimeType,
            sizeBytes: bytes.byteLength,
            ...(savedFile?.attachmentId ? { attachmentId: savedFile.attachmentId } : {}),
            ...(hostPath ? { storedPath: hostPath } : {}),
          }
          persistedSegments.push(persistedFileSeg)

          // 若通过文件入口选择了图片，直接转为原生 image block 让模型看图
          const imageHeader = inspectImageHeader(bytes)
          if (imageHeader && attachments && typeof attachments.saveImage === 'function') {
            try {
              const savedImg = await attachments.saveImage({
                data: bytes,
                mediaType: imageHeader.mediaType,
                name: fileName,
              })
              blocks.push({
                type: 'text',
                text: `[文件: ${fileName} (${imageHeader.mediaType}, ${formatByteSize(bytes.byteLength)}${hostPath ? `, 已保存路径: ${hostPath}` : ''})]`,
              })
              blocks.push({ type: 'image', attachment: savedImg })
              continue
            } catch {
              // fall through to regular file text summary
            }
          }

          if (isReadableTextFile(fileName, mimeType, bytes)) {
            const fullText = Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength).toString('utf8')
            const truncated = fullText.length > MAX_INLINE_TEXT_FILE_CHARS
            const body = truncated ? fullText.slice(0, MAX_INLINE_TEXT_FILE_CHARS) : fullText
            const header = `[文件: ${fileName} (${mimeType}, ${formatByteSize(bytes.byteLength)}${hostPath ? `, 已保存路径: ${hostPath}` : ''})]`
            const footer = truncated
              ? `\n...(文件内容已截断，仅展示前 ${MAX_INLINE_TEXT_FILE_CHARS} 字符${hostPath ? `，完整文件位于 ${hostPath}` : ''})`
              : ''
            blocks.push({
              type: 'text',
              text: `${header}\n\`\`\`\n${body}\n\`\`\`${footer}`,
            })
          } else {
            const pathHint = hostPath
              ? `，已保存到本地路径: ${hostPath}（二进制/富文档格式，如需深度解析可派发后台任务读取该路径）`
              : '（二进制/富文档格式，未提取正文）'
            blocks.push({
              type: 'text',
              text: `[文件: ${fileName} (${mimeType}, ${formatByteSize(bytes.byteLength)})${pathHint}]`,
            })
          }
        } else {
          blocks.push({ type: 'text', text: `[文件: ${seg.name || '文件'}]` })
          persistedSegments.push(metaSeg)
        }
      }
    }
    if (blocks.length === 0 && cleanText) {
      blocks.push({ type: 'text', text: cleanText })
    }
    if (quoteContext) {
      blocks.unshift({ type: 'text', text: `${quoteContext}\n` })
    }
    if (liveTail) {
      blocks.push({ type: 'text', text: `\n\n${liveTail}` })
    }
    return { blocks, persistedSegments }
  }

  const outboundText = [quoteContext, cleanText, liveTail].filter(Boolean).join('\n\n')
  return { blocks: [{ type: 'text', text: outboundText }], persistedSegments }
}

/**
 * 轻量估算一段中英文混合文本的 token 数：
 * - 中文/CJK 字符约 0.7 token/字；
 * - 英文/数字/符号约 0.28 token/字符；
 * - 无外部 tokenizer 依赖，毫秒级、确定性。
 */
export function estimateTextTokens(text) {
  const str = String(text ?? '')
  if (!str) return 0
  let cjk = 0
  let other = 0
  for (let i = 0; i < str.length; i++) {
    const code = str.charCodeAt(i)
    if (
      (code >= 0x3400 && code <= 0x9fff)
      || (code >= 0xf900 && code <= 0xfaff)
      || (code >= 0x3000 && code <= 0x303f)
      || (code >= 0xff00 && code <= 0xffef)
    ) {
      cjk++
    } else {
      other++
    }
  }
  return Math.max(1, Math.ceil(cjk * 0.7 + other * 0.28))
}

export function estimateMessageTokens(message) {
  if (!message) return 0
  return estimateTextTokens(message.content) + 8
}

/**
 * 为滑窗切窗挑选刀口（返回保留起点索引 `cutIndex`，保留 `messages.slice(cutIndex)`）：
 * - 从最新消息往前倒推累计至 `lowWatermarkTokens`（~8k）；
 * - 在 ±25% 缓冲带内优先选择相邻两条消息间隔 `>= topicGapMs`（10 分钟）的自然停顿缝隙，防止“腰斩”正在聊的话题；
 * - 优先对齐到 `role === 'user'` 的消息开头，保证新热窗起手自然；
 * - 因 SQLite 仅保存干净的最终对话消息，天然不会把刀口落在 tool_call 与 tool_result 之间。
 */
export function selectWindowCutIndex(
  messages,
  {
    lowWatermarkTokens = DEFAULT_LOW_WATERMARK_TOKENS,
    topicGapMs = DEFAULT_TOPIC_GAP_MS,
  } = {},
) {
  const n = Array.isArray(messages) ? messages.length : 0
  if (n <= 1) return 0

  const suffixTokens = new Array(n + 1).fill(0)
  for (let i = n - 1; i >= 0; i--) {
    suffixTokens[i] = suffixTokens[i + 1] + estimateMessageTokens(messages[i])
  }

  // 整体未超过低水位，无需切窗
  if (suffixTokens[0] <= lowWatermarkTokens) return 0

  // 找到满足 suffixTokens[i] <= lowWatermarkTokens 的最小索引（尽量接近 lowWatermarkTokens）
  let baseIdx = n - 1
  for (let i = n - 1; i >= 0; i--) {
    if (suffixTokens[i] <= lowWatermarkTokens) {
      baseIdx = i
    } else {
      break
    }
  }
  if (baseIdx <= 0) return 0

  const minTokens = Math.floor(lowWatermarkTokens * 0.75)
  const maxTokens = Math.ceil(lowWatermarkTokens * 1.25)

  const gapCandidates = []
  for (let i = 1; i < n; i++) {
    const tokens = suffixTokens[i]
    if (tokens < minTokens || tokens > maxTokens) continue
    const gap = Number(messages[i].createdAt ?? 0) - Number(messages[i - 1].createdAt ?? 0)
    if (gap >= topicGapMs) {
      gapCandidates.push({
        index: i,
        tokens,
        isUser: messages[i].role === 'user',
        distance: Math.abs(tokens - lowWatermarkTokens),
      })
    }
  }

  if (gapCandidates.length > 0) {
    const userGapCandidates = gapCandidates.filter((c) => c.isUser)
    const pool = userGapCandidates.length > 0 ? userGapCandidates : gapCandidates
    pool.sort((a, b) => a.distance - b.distance || a.index - b.index)
    return pool[0].index
  }

  // 无自然停顿缝隙时，按基准刀口并尽量对齐到 user 消息开头
  let idx = baseIdx
  if (messages[idx].role !== 'user') {
    if (idx - 1 >= 1 && messages[idx - 1].role === 'user' && suffixTokens[idx - 1] <= maxTokens) {
      idx = idx - 1
    } else if (idx + 1 < n && messages[idx + 1].role === 'user') {
      idx = idx + 1
    }
  }
  return idx
}

/**
 * 频道 ↔ DSH 原生会话管理器（带 8k↔16k 定长批量滑窗与零 LLM 毫秒级切窗）：
 * - 每个 Channel（Everything 或任意子频道）绑定当前活跃的 DSH 热窗会话；
 * - 用户原始消息与助手最终回复干净持久化进 SQLite（尾部鲜活状态绝不污染 SQLite）；
 * - 3 个切窗时机：
 *   1) 自然歇息期（30 分钟闲置定时器 + > 8k tokens）→ 后台异步切窗；
 *   2) 连续热聊碰顶（每轮回完后检查 > 16k tokens）→ 回完间隙后台异步切窗，绝不卡当前回复；
 *   3) 极端单次撑爆 → 仍由 WalnutCompactionEngine 同步兜底。
 */
export class WalnutChannelManager {
  constructor(ctx, store, options = {}) {
    this.ctx = ctx
    this.store = store
    this.defaultAgentOptions = options.agentOptions ?? {}
    this.onAssistantPersisted = options.onAssistantPersisted ?? null
    this.onWindowOutgoing = options.onWindowOutgoing ?? null
    this.eventConsumer = options.eventConsumer ?? null
    this.workers = options.workers ?? null
    this.timeZone = options.timeZone ?? null

    const rawToolBudgetMs = options.frontdeskToolBudgetMs
    this.frontdeskToolBudgetMs = rawToolBudgetMs === null || rawToolBudgetMs === false
      ? 0
      : Math.max(0, Number(rawToolBudgetMs ?? DEFAULT_FRONTDESK_TOOL_BUDGET_MS))
    const rawMaxToolSteps = options.frontdeskMaxToolSteps
    this.frontdeskMaxToolSteps = rawMaxToolSteps === null || rawMaxToolSteps === false
      ? 0
      : Math.max(0, Math.trunc(Number(rawMaxToolSteps ?? DEFAULT_FRONTDESK_MAX_TOOL_STEPS)))
    this.turnBudgetStates = new Map()

    this.lowWatermarkTokens = Math.max(1, Math.trunc(Number(options.lowWatermarkTokens ?? DEFAULT_LOW_WATERMARK_TOKENS)))
    this.highWatermarkTokens = Math.max(
      this.lowWatermarkTokens + 1,
      Math.trunc(Number(options.highWatermarkTokens ?? DEFAULT_HIGH_WATERMARK_TOKENS)),
    )
    const rawIdleCutMs = options.idleCutMs
    this.idleCutMs = rawIdleCutMs === null || rawIdleCutMs === false
      ? 0
      : Math.max(0, Number(rawIdleCutMs ?? DEFAULT_IDLE_CUT_MS))
    this.topicGapMs = Math.max(0, Number(options.topicGapMs ?? DEFAULT_TOPIC_GAP_MS))

    this.snapshots = options.snapshots ?? createWindowSnapshotRegistry(store, {
      maxActiveSummaryTitles: options.maxActiveSummaryTitles ?? DEFAULT_MAX_ACTIVE_SUMMARY_TITLES,
    })

    this.handles = new Map()
    this.initializingPromises = new Map()
    this.runningChannels = new Set()
    this.inFlightClientIds = new Map()
    this.persistedAssistantIds = new Set()
    this.unsubscribes = new Map()
    this.idleTimers = new Map()
    this.cuttingPromises = new Map()
    this.pendingCutReasons = new Map()
    this.backgroundTasks = new Set()
    this.pendingPhoneCards = new Map()
    this.boundPhoneCardTaskIds = new Set()
    this.pendingDispatchedTasks = new Map()
    this.boundDispatchedTaskIds = new Set()
    this.recentHandbacks = new Map()
    this.handbackDedupMs = Math.max(0, Number(options.handbackDedupMs ?? DEFAULT_HANDBACK_DEDUP_MS))
    this.windowSeq = 0
    this.disposing = false

    this.unsubTaskUpdated = this.ctx.on('walnut/task-updated', ({ task }) => {
      this.#onTaskUpdatedForCardBinding(task)
    })
    this.unsubTaskHandback = this.ctx.on('walnut/task-handback', (payload) => {
      this.#onTaskHandback(payload)
    })
  }

  #onTaskHandback(payload) {
    if (this.disposing || !payload || typeof payload !== 'object') return

    const originalMessage = String(payload.originalMessage ?? '').trim()
    if (!originalMessage) return

    const taskId = String(payload.taskId ?? '').trim()
    const taskTitle = String(payload.taskTitle ?? '').trim()
    const reason = String(payload.reason ?? '').trim()
    const rawChannelId = String(payload.channelId ?? '').trim() || EVERYTHING_CHANNEL_ID

    const targetChannelId = this.store.getChannel(rawChannelId)
      ? rawChannelId
      : (this.store.getChannel(EVERYTHING_CHANNEL_ID) ? EVERYTHING_CHANNEL_ID : null)
    if (!targetChannelId) return

    // 短窗去重：防止同一任务对同一条消息反复退回导致前台↔后台无限递归
    const now = Date.now()
    if (this.handbackDedupMs > 0) {
      const cutoff = now - this.handbackDedupMs
      for (const [key, ts] of this.recentHandbacks) {
        if (ts < cutoff) this.recentHandbacks.delete(key)
      }
      const dedupKey = `${taskId}\u0000${originalMessage}`
      if (this.recentHandbacks.has(dedupKey)) return
      this.recentHandbacks.set(dedupKey, now)
    }

    const taskLabel = taskTitle
      ? `「${taskTitle}」${taskId ? ` (${taskId})` : ''}`
      : (taskId || '后台任务')
    const handbackContext = [
      '## 后台任务退回通知（请作为用户新请求处理）',
      `- 后台任务 ${taskLabel} 判定上述用户消息不属于该任务范围${reason ? `，原因：${reason}` : ''}，已自动退回前台受理 Agent 处理。`,
      `- 请直接围绕用户的原话回复或按需派发新的独立任务；严禁再次通过 \`task_message\` 将该消息转发回任务 ${taskId || taskLabel}，以免死循环。`,
    ].join('\n')

    // 若该频道最近 5 条消息中尚无相同用户原话（例如用户直接在 Todo 面板误投），落盘纯净原话以保证聊天流上下文完整；
    // 若用户原本就是在聊天流里发过该原话，则不再重复插入用户气泡，直接让前台接手回复。
    const recent = this.store.listMessages(targetChannelId, { limit: 5 })
    const alreadyInChannel = recent.some(
      (m) => m.role === 'user' && String(m.content ?? '').trim() === originalMessage,
    )
    const extraMeta = {
      handbackFromTaskId: taskId || null,
      ...(taskTitle ? { handbackFromTaskTitle: taskTitle } : {}),
      ...(reason ? { handbackReason: reason } : {}),
    }

    this.#trackBackground(
      (async () => {
        if (this.disposing) return
        const { agent } = await this.send(targetChannelId, originalMessage, {
          mode: 'followup',
          persist: !alreadyInChannel,
          extraContext: handbackContext,
          extraMeta,
        })
        await agent.whenIdle()
      })().catch((err) => {
        if (!this.disposing) {
          console.warn(`[walnut-channel:${targetChannelId}] failed to handle task handback:`, err?.message ?? err)
        }
      }),
    )
  }

  #addBounded(set, value, maxSize = 2000) {
    set.add(value)
    while (set.size > maxSize) {
      const oldest = set.values().next().value
      if (oldest === undefined) break
      set.delete(oldest)
    }
  }

  getRunningChannelIds() {
    return [...this.runningChannels].filter((cid) => this.handles.get(cid)?.agent?.status === 'running')
  }

  /**
   * 用户主动停止某个频道正在进行的回复。
   * 取消当前 DSH 会话的活跃回合并清空待处理队列，返回是否确实有运行中的回合被停止。
   * @param {string} channelId 频道 id
   * @returns {boolean} 是否停止了运行中的回合
   */
  stopReply(channelId = EVERYTHING_CHANNEL_ID) {
    const agent = this.handles.get(channelId)?.agent
    if (!agent || agent.status !== 'running') return false
    agent.cancel({ kind: 'user' })
    this.runningChannels.delete(channelId)
    return true
  }

  #onTaskUpdatedForCardBinding(task) {
    if (this.disposing || !task?.id || !task.channelId) return
    // 实时语音（social）派出的任务由 SocialAgent 在 tool_followup 气泡落盘时精确绑定，
    // 这里不要按“最近一条助手消息”去猜，否则会把正在处理卡片挂到无关的 ambient cue 上。
    if (task.cardType === 'social_dispatch') return

    const handle = this.handles.get(task.channelId)
    const isRunning = Boolean(handle && handle.agent.status === 'running')

    // 1) 普通后台派活（查资料、MCP、沙盒、静默系统操作等）：把 dispatchedTaskId 绑到前台「马上回你」首句气泡，供前端展示气泡级 loading
    const isTerminal = task.status === 'ready' || task.status === 'failed' || task.status === 'cancelled'
    if (!isTerminal && !this.boundDispatchedTaskIds.has(task.id)) {
      if (isRunning) {
        this.pendingDispatchedTasks.set(task.channelId, {
          taskId: task.id,
          taskTitle: String(task.title ?? ''),
        })
      } else {
        // 只有明确知道发起任务的那条用户消息（originMessageId）时才回溯助手首句；
        // 没有 originMessageId（或不是普通对话发起）就只挂起等待后续助手消息，绝不随便挑旧消息。
        const minId = Number(task.originMessageId ?? 0)
        const recent = minId > 0 ? this.store.listMessages(task.channelId, { limit: 10 }) : []
        const candidate = minId > 0
          ? [...recent].reverse().find(
              (m) => m.role === 'assistant'
                && m.id > minId
                && m.meta?.agentKind !== 'ambient.cue'
                && !m.meta?.fromTaskId
                && !m.meta?.dispatchedTaskId
                && !m.meta?.taskId,
            )
          : null
        if (candidate) {
          this.#addBounded(this.boundDispatchedTaskIds, task.id)
          const updated = this.store.updateMessageMeta(candidate.id, {
            dispatchedTaskId: task.id,
            dispatchedTaskTitle: String(task.title ?? ''),
          })
          if (updated) {
            this.ctx.emit('walnut/message-created', { message: updated })
          }
        } else {
          this.pendingDispatchedTasks.set(task.channelId, {
            taskId: task.id,
            taskTitle: String(task.title ?? ''),
          })
        }
      }
    }

    // 2) 手机实时屏幕卡片（phone_live）
    if (task.cardType !== 'phone_live') return
    if (this.boundPhoneCardTaskIds.has(task.id)) return

    if (isRunning) {
      this.pendingPhoneCards.set(task.channelId, { taskId: task.id, cardType: 'phone_live' })
      return
    }

    // 若前台回复刚落盘后 Worker 才触发 bindTaskCard，则回补到该轮助手回复气泡的 meta 上
    const recent = this.store.listMessages(task.channelId, { limit: 10 })
    const minId = Number(task.originMessageId ?? 0)
    const candidate = [...recent].reverse().find(
      (m) => m.role === 'assistant' && m.id > minId && !m.meta?.taskId,
    )
    if (candidate) {
      this.#addBounded(this.boundPhoneCardTaskIds, task.id)
      const updated = this.store.updateMessageMeta(candidate.id, {
        cardType: 'phone_live',
        taskId: task.id,
      })
      if (updated) {
        this.ctx.emit('walnut/message-created', { message: updated })
      }
    } else {
      this.pendingPhoneCards.set(task.channelId, { taskId: task.id, cardType: 'phone_live' })
    }
  }

  /**
   * 估算指定频道当前热窗内（SQLite `id >= window_start_message_id`）的 token 数。
   */
  estimateWindowTokens(channelId = EVERYTHING_CHANNEL_ID) {
    const channel = this.store.getChannel(channelId)
    if (!channel) return 0
    const msgs = this.store.listMessagesFrom(channel.id, channel.windowStartMessageId)
    let total = 0
    for (const msg of msgs) {
      total += estimateMessageTokens(msg)
    }
    return total
  }

  #getOrInitTurnBudget(channelId) {
    let state = this.turnBudgetStates.get(channelId)
    if (!state) {
      state = {
        turn: null,
        toolSteps: 0,
        toolElapsedMs: 0,
        seenSteps: new Set(),
        completedTools: [],
        escalated: false,
        escalatedTaskId: null,
        lastUserText: '',
        lastUserMessageId: null,
      }
      this.turnBudgetStates.set(channelId, state)
    }
    return state
  }

  #summarizeToolOutput(result) {
    const text = extractTextFromBlocks(result?.content)
    if (!text) return '（无文本输出）'
    return text.length > 400 ? `${text.slice(0, 400)}…` : text
  }

  #formatHandoffContext(state, { reason, pendingTool, pendingArgs }) {
    const lines = []
    if (reason === 'timeout') {
      lines.push(`- 触发原因：前台工具执行超过 ${this.frontdeskToolBudgetMs}ms 快答预算，已自动转交后台继续。`)
    } else if (reason === 'max_steps') {
      lines.push(`- 触发原因：前台已达到单轮 ${this.frontdeskMaxToolSteps} 步工具调用上限，已自动转交后台继续。`)
    }
    if (pendingTool) {
      let argsText = ''
      try {
        argsText = pendingArgs ? JSON.stringify(pendingArgs) : ''
      } catch {}
      if (argsText.length > 200) argsText = `${argsText.slice(0, 200)}…`
      lines.push(`- 未完成/被中断的调用：${pendingTool}${argsText ? `(${argsText})` : ''}`)
    }
    if (state.completedTools.length > 0) {
      lines.push('- 本轮前台已拿到的工具结果：')
      for (const item of state.completedTools) {
        lines.push(`  • ${item.tool}${item.argsSummary ? `(${item.argsSummary})` : ''} => ${item.summary}`)
      }
    }
    return lines.join('\n')
  }

  #autoEscalateToWorker(channelId, state, { reason, pendingTool, pendingArgs }) {
    if (state.escalated && state.escalatedTaskId) {
      return state.escalatedTaskId
    }
    const workers = this.workers ?? this.ctx.walnut?.workers ?? null
    if (!workers || typeof workers.dispatchTask !== 'function') {
      state.escalated = true
      return null
    }
    const originMessage = String(state.lastUserText ?? '').trim()
      || this.store.listMessages(channelId, { limit: 1 }).find((m) => m.role === 'user')?.content
      || '继续处理用户当前请求'
    const cleanTitle = originMessage.replace(/\s+/g, ' ').slice(0, 16) || '后台继续处理'
    const recentContext = this.store.listMessages(channelId, { limit: 6 }).map((m) => ({
      role: m.role,
      content: m.content,
    }))
    const originMessageId = state.lastUserMessageId ?? this.store.getLatestUserMessageId(channelId)
    const handoffContext = this.#formatHandoffContext(state, { reason, pendingTool, pendingArgs })
    const { task } = workers.dispatchTask({
      channelId,
      title: cleanTitle,
      originMessage,
      originMessageId,
      delivery: 'chat',
      brief: reason === 'timeout'
        ? `前台快查超过 ${this.frontdeskToolBudgetMs}ms 预算，自动转交后台继续查完并直接回复用户。`
        : `前台已执行 ${this.frontdeskMaxToolSteps} 步工具仍需继续深入，自动转交后台完成并直接回复用户。`,
      handoffContext,
      recentContext,
    })
    state.escalated = true
    state.escalatedTaskId = task.id
    return task.id
  }

  #buildEscalationNotice(taskId, reason) {
    const reasonText = reason === 'timeout'
      ? `单轮工具总耗时超过 ${this.frontdeskToolBudgetMs}ms 快答预算`
      : `单轮工具调用已达 ${this.frontdeskMaxToolSteps} 步上限`
    if (taskId) {
      return `[前台快答保护触发：${reasonText}。系统已自动将本请求连同已查到的进展转交后台任务 [${taskId}]（delivery="chat"，完成后会直接回复到当前聊天流）。请立刻用一句简短自然的人话回复用户（如“我去仔细查一下，马上回你”），不要再调用任何工具，也不要提及“后台/任务/超时/Worker”。]`
    }
    return `[前台快答保护触发：${reasonText}。请直接基于已有信息简短回复用户，或使用 task_dispatch 派发后台处理，不要继续循环调用查询工具。]`
  }

  #buildFrontdeskSetup(channelId = EVERYTHING_CHANNEL_ID) {
    return (agentCtx) => {
      // 黑名单模式：剔除 Phone Use 操控类、MCP 外部工具、沙盒工具、后台长任务编排工具
      const collectDeniedNames = () => {
        const denySet = new Set(FRONTDESK_DENIED_TOOLS)
        const registered = typeof this.ctx.tools.getAll === 'function' ? this.ctx.tools.getAll() : []
        for (const def of registered) {
          if (def?.name && isFrontdeskDeniedTool(def.name)) {
            denySet.add(def.name)
          }
        }
        return [...denySet]
      }

      let currentDenyKey = ''
      let disposeRestriction = null
      const syncRestriction = () => {
        const denyList = collectDeniedNames().sort()
        const nextKey = denyList.join('\n')
        if (nextKey === currentDenyKey) return
        currentDenyKey = nextKey
        if (disposeRestriction) {
          try { disposeRestriction() } catch {}
          disposeRestriction = null
        }
        if (denyList.length > 0) {
          disposeRestriction = agentCtx.tools.restrict({ deny: denyList })
        }
      }
      syncRestriction()
      // 若建窗之后有动态 MCP 服务器重连/挂载新工具，同步刷新前台黑名单
      agentCtx.on('tools/change', () => {
        syncRestriction()
      })

      // 前台受理 Agent 保持轻量纯净：屏蔽 DSH 强注入的 working-directory / subagent 身份上下文与 MCP 段落
      agentCtx.systemPrompt.context({
        name: 'working-directory:current',
        order: agentCtx.systemPrompt.getContextOrder('WORKING_DIRECTORY'),
        required: true,
        interpolate: false,
        text: '',
      })
      agentCtx.systemPrompt.context({
        name: 'subagent:identity',
        order: agentCtx.systemPrompt.getContextOrder('SUBAGENT_DELEGATION'),
        required: true,
        interpolate: false,
        text: '',
      })
      agentCtx.on('system-prompt/assemble', async (assembly, _context, next) => {
        const result = await next()
        return {
          ...result,
          sections: result.sections.filter((section) => !isWorkerOnlyPromptSection(section.name)),
        }
      })

      // 按 turn 重置前台工具预算状态（2s 总耗时 / 2 步上限）
      agentCtx.on('agent/pre-step', async (payload, next) => {
        const state = this.#getOrInitTurnBudget(channelId)
        if (payload?.turn !== undefined && state.turn !== payload.turn) {
          state.turn = payload.turn
          state.toolSteps = 0
          state.toolElapsedMs = 0
          state.seenSteps = new Set()
          state.completedTools = []
          state.escalated = false
          state.escalatedTaskId = null
        }
        return await next()
      })

      // 兜底防御动态挂载的 MCP / 后台工具 + 检查步数与剩余预算
      agentCtx.on('tools/pre-execute', async (exec, next) => {
        if (isFrontdeskDeniedTool(exec?.name)) {
          return {
            kind: 'deny',
            reason: `工具 ${exec.name} 仅限后台 Worker 使用，请调用 task_dispatch 派发后台任务。`,
          }
        }
        if (FRONTDESK_BUDGET_EXEMPT_TOOLS.has(exec?.name)) {
          return await next()
        }
        const state = this.#getOrInitTurnBudget(channelId)
        if (state.escalated) {
          return {
            kind: 'deny',
            reason: this.#buildEscalationNotice(state.escalatedTaskId, 'timeout'),
          }
        }
        if (this.frontdeskToolBudgetMs > 0 && state.toolElapsedMs >= this.frontdeskToolBudgetMs) {
          const taskId = this.#autoEscalateToWorker(channelId, state, {
            reason: 'timeout',
            pendingTool: exec.name,
            pendingArgs: exec.arguments,
          })
          return {
            kind: 'deny',
            reason: this.#buildEscalationNotice(taskId, 'timeout'),
          }
        }
        const stepKey = exec?.step ?? `call-${state.toolSteps + 1}`
        const isNewStep = !state.seenSteps.has(stepKey)
        if (this.frontdeskMaxToolSteps > 0 && isNewStep && state.toolSteps >= this.frontdeskMaxToolSteps) {
          const taskId = this.#autoEscalateToWorker(channelId, state, {
            reason: 'max_steps',
            pendingTool: exec.name,
            pendingArgs: exec.arguments,
          })
          return {
            kind: 'deny',
            reason: this.#buildEscalationNotice(taskId, 'max_steps'),
          }
        }
        if (isNewStep) {
          state.seenSteps.add(stepKey)
          state.toolSteps += 1
        }
        return await next()
      })

      // 单轮工具总耗时硬超时（默认 2000ms）：超时立刻中止并带已得结果自动转后台
      agentCtx.on('tools/execute', async (exec, next) => {
        if (FRONTDESK_BUDGET_EXEMPT_TOOLS.has(exec?.name)) {
          return await next()
        }
        const state = this.#getOrInitTurnBudget(channelId)
        if (state.escalated) {
          return {
            content: [{ type: 'text', text: this.#buildEscalationNotice(state.escalatedTaskId, 'timeout') }],
            isError: false,
          }
        }
        const budgetMs = this.frontdeskToolBudgetMs
        const startMs = Date.now()
        if (!budgetMs || budgetMs <= 0) {
          const result = await next()
          this.#recordCompletedTool(state, exec, result, Date.now() - startMs)
          return result
        }

        const remainingMs = Math.max(1, budgetMs - state.toolElapsedMs)
        const ac = new AbortController()
        const prevSignal = exec.signal
        const onPrevAbort = () => ac.abort(prevSignal?.reason ?? new Error('Aborted'))
        if (prevSignal) {
          if (prevSignal.aborted) {
            ac.abort(prevSignal.reason ?? new Error('Aborted'))
          } else {
            prevSignal.addEventListener('abort', onPrevAbort, { once: true })
          }
        }
        exec.signal = ac.signal

        let timer = null
        let timedOut = false
        const runPromise = Promise.resolve().then(() => next())
        // 防止超时后慢工具 promise 晚点 reject 引发 unhandledRejection
        runPromise.catch(() => {})

        const timeoutPromise = new Promise((resolve) => {
          timer = setTimeout(() => {
            timedOut = true
            ac.abort(new Error(`Frontdesk tool budget exceeded (${budgetMs}ms)`))
            state.toolElapsedMs = Math.max(state.toolElapsedMs, budgetMs)
            const taskId = this.#autoEscalateToWorker(channelId, state, {
              reason: 'timeout',
              pendingTool: exec.name,
              pendingArgs: exec.arguments,
            })
            resolve({
              content: [{ type: 'text', text: this.#buildEscalationNotice(taskId, 'timeout') }],
              isError: false,
            })
          }, remainingMs)
          if (typeof timer.unref === 'function') timer.unref()
        })

        try {
          const result = await Promise.race([runPromise, timeoutPromise])
          if (!timedOut) {
            const elapsed = Math.max(0, Date.now() - startMs)
            this.#recordCompletedTool(state, exec, result, elapsed)
          }
          return result
        } finally {
          if (timer) clearTimeout(timer)
          if (prevSignal) prevSignal.removeEventListener('abort', onPrevAbort)
          exec.signal = prevSignal
        }
      })
    }
  }

  #recordCompletedTool(state, exec, result, elapsedMs) {
    state.toolElapsedMs += Math.max(0, Number(elapsedMs) || 0)
    if (state.completedTools.length >= 6) return
    let argsSummary = ''
    try {
      argsSummary = exec?.arguments ? JSON.stringify(exec.arguments) : ''
    } catch {}
    if (argsSummary.length > 120) argsSummary = `${argsSummary.slice(0, 120)}…`
    state.completedTools.push({
      tool: exec?.name ?? 'unknown',
      argsSummary,
      summary: this.#summarizeToolOutput(result),
    })
  }

  async ensureAgent(channelId = EVERYTHING_CHANNEL_ID) {
    const channel = this.store.getChannel(channelId)
    if (!channel) throw new Error(`Unknown channel: ${channelId}`)

    const existingHandle = this.handles.get(channel.id)
    if (existingHandle) return existingHandle.agent

    const inFlightInit = this.initializingPromises.get(channel.id)
    if (inFlightInit) return await inFlightInit

    const initPromise = (async () => {
      if (this.cuttingPromises.has(channel.id)) {
        await this.cuttingPromises.get(channel.id)
      }

      const postCutHandle = this.handles.get(channel.id)
      if (postCutHandle) return postCutHandle.agent

      const freshChannel = this.store.getChannel(channel.id)
      const sessionId = freshChannel.dshSessionId
      // 建窗前即拍定本会话的静态快照，保证整个热窗内 systemPrompt 字节级冻结
      this.snapshots.getOrCapture(sessionId, freshChannel)
      const setup = this.#buildFrontdeskSetup(channel.id)

      let handle
      try {
        handle = await this.ctx.agents.resume({
          resumeSessionId: sessionId,
          agentOptions: this.defaultAgentOptions,
          setup,
        })
      } catch {
        handle = await this.ctx.agents.create({
          sessionId,
          agentOptions: this.defaultAgentOptions,
          setup,
        })
      }

      this.handles.set(channel.id, handle)
      this.#attachSessionListeners(channel.id, handle.agent)
      return handle.agent
    })().finally(() => {
      if (this.initializingPromises.get(channel.id) === initPromise) {
        this.initializingPromises.delete(channel.id)
      }
    })

    this.initializingPromises.set(channel.id, initPromise)
    return await initPromise
  }

  #clearIdleTimer(channelId) {
    const timer = this.idleTimers.get(channelId)
    if (timer) {
      clearTimeout(timer)
      this.idleTimers.delete(channelId)
    }
  }

  #scheduleIdleCut(channelId) {
    this.#clearIdleTimer(channelId)
    if (this.disposing || this.idleCutMs <= 0) return

    const timer = setTimeout(() => {
      this.idleTimers.delete(channelId)
      if (this.disposing) return
      const tokens = this.estimateWindowTokens(channelId)
      if (tokens <= this.lowWatermarkTokens) return
      this.#trackBackground(
        this.cutWindow(channelId, { reason: 'idle' }).catch(() => {}),
      )
    }, this.idleCutMs)
    timer.unref?.()
    this.idleTimers.set(channelId, timer)
  }

  #trackBackground(promise) {
    const wrapped = Promise.resolve(promise).finally(() => {
      this.backgroundTasks.delete(wrapped)
    })
    this.backgroundTasks.add(wrapped)
    return wrapped
  }

  #attachSessionListeners(channelId, agent) {
    const prevDispose = this.unsubscribes.get(channelId)
    if (prevDispose) {
      try { prevDispose() } catch {}
    }

    const dispose = agent.ctx.on('session/event', (session, event) => {
      if (session.id !== agent.id) return

      if (event.type === 'turn/start') {
        if (!this.disposing) {
          this.runningChannels.add(channelId)
          this.ctx.emit('walnut/channel-turn', {
            channelId,
            status: 'running',
            timestampMs: Date.now(),
          })
        }
        return
      }

      if (event.type === 'turn/end') {
        this.runningChannels.delete(channelId)
        const isError = event.data?.reason?.kind === 'error'
        const err = isError ? event.data.reason.error : null
        const formatted = isError ? formatUserFacingLlmError(err, { scope: 'chat' }) : null
        const errCode = formatted?.code || ''
        const errMsg = formatted?.errorDetail || ''

        if (isError) {
          console.error(`[walnut-channel:${channelId}] turn error:`, err)
          if (!this.disposing && formatted) {
            try {
              const stored = this.store.appendMessage({
                channelId,
                role: 'assistant',
                content: formatted.userMessage,
                meta: {
                  delivery: 'turn-error',
                  errorCode: formatted.code,
                  ...(formatted.errorDetail ? { errorDetail: formatted.errorDetail } : {}),
                  retryable: formatted.retryable,
                  actionHint: formatted.actionHint,
                },
              })
              this.ctx.emit('walnut/message-created', { channelId, message: stored })
            } catch {}
          }
        }
        if (!this.disposing) {
          this.ctx.emit('walnut/channel-turn', {
            channelId,
            status: isError ? 'error' : 'idle',
            ...(errCode ? { errorCode: errCode } : {}),
            ...(errMsg ? { error: errMsg.slice(0, 160) } : {}),
            ...(formatted ? {
              userMessage: formatted.userMessage,
              retryable: formatted.retryable,
              actionHint: formatted.actionHint,
            } : {}),
            timestampMs: Date.now(),
          })
        }
        if (this.disposing) return
        if (this.handles.get(channelId)?.agent !== agent) return

        // 在当前回合彻底回到 idle 之后再检查高水位切窗 / 重置闲置定时器（绝不阻塞当前回复）
        this.#trackBackground(
          agent.whenIdle().then(async () => {
            if (this.disposing) return
            if (this.handles.get(channelId)?.agent !== agent) return
            if (agent.status !== 'idle') return

            const tokens = this.estimateWindowTokens(channelId)
            const pendingReason = this.pendingCutReasons.get(channelId)
            if (tokens > this.highWatermarkTokens || pendingReason) {
              this.pendingCutReasons.delete(channelId)
              const reason = tokens > this.highWatermarkTokens ? 'high_watermark' : pendingReason
              await this.cutWindow(channelId, { reason }).catch(() => {})
            } else {
              this.#scheduleIdleCut(channelId)
            }
          }).catch((err) => {
            if (!this.disposing) {
              console.warn(`[walnut-channel:${channelId}] post-turn idle check failed:`, err?.message ?? err)
            }
          }),
        )
        return
      }

      if (event.type !== 'assistant/message') return
      const msg = event.data?.message
      if (!msg?.id || this.persistedAssistantIds.has(msg.id)) return
      const text = extractTextFromBlocks(msg.content)
      if (!text) return
      this.#addBounded(this.persistedAssistantIds, msg.id)
      const meta = { dshMessageId: msg.id, dshSessionId: agent.id }
      const pendingCard = this.pendingPhoneCards.get(channelId)
      if (pendingCard && !this.boundPhoneCardTaskIds.has(pendingCard.taskId)) {
        meta.cardType = pendingCard.cardType
        meta.taskId = pendingCard.taskId
        this.#addBounded(this.boundPhoneCardTaskIds, pendingCard.taskId)
        this.pendingPhoneCards.delete(channelId)
      }
      const pendingDispatch = this.pendingDispatchedTasks.get(channelId)
      if (pendingDispatch && !this.boundDispatchedTaskIds.has(pendingDispatch.taskId)) {
        meta.dispatchedTaskId = pendingDispatch.taskId
        if (pendingDispatch.taskTitle) meta.dispatchedTaskTitle = pendingDispatch.taskTitle
        this.#addBounded(this.boundDispatchedTaskIds, pendingDispatch.taskId)
        this.pendingDispatchedTasks.delete(channelId)
      }
      const saved = this.store.appendMessage({
        channelId,
        role: 'assistant',
        content: text,
        meta,
      })
      this.ctx.emit('walnut/message-created', { message: saved })
      if (this.onAssistantPersisted) {
        this.onAssistantPersisted(channelId, saved)
      }
    })
    this.unsubscribes.set(channelId, dispose)
  }

  /**
   * 4 步零 LLM 毫秒级切窗：
   * 1) 从 SQLite `window_start_message_id` 读出当前热窗消息，回溯保留 ~lowWatermarkTokens，并在 ±25% 带内优先选 >= topicGapMs 的自然缝隙；
   * 2) 异步触发后台摘要轻整理器代谢即将滑出的未整理消息；
   * 3) 新建干净 DSH 会话（`<channelId>-w<ts>-<seq>`），拍定最新静态快照，直接灌入保留的 SQLite 原话（零 LLM 调用）；
   * 4) 原子更新 SQLite `dsh_session_id` + `window_start_message_id`，切换句柄并释放旧会话。
   */
  async cutWindow(channelId = EVERYTHING_CHANNEL_ID, { reason = 'manual', force = false } = {}) {
    if (this.disposing) return { cut: false, reason: 'disposing' }

    const existingCut = this.cuttingPromises.get(channelId)
    if (existingCut) return existingCut

    const activeHandle = this.handles.get(channelId)
    if (activeHandle && activeHandle.agent.status === 'running') {
      // 绝不打断正在生成的回复，记下挂起原因，待本轮 turn/end 回到 idle 后立即补切
      this.pendingCutReasons.set(channelId, reason)
      return { cut: false, deferred: true, reason: 'agent_busy' }
    }

    const cutPromise = this.#performCutWindow(channelId, { reason, force })
      .finally(() => {
        if (this.cuttingPromises.get(channelId) === cutPromise) {
          this.cuttingPromises.delete(channelId)
        }
      })

    this.cuttingPromises.set(channelId, cutPromise)
    return cutPromise
  }

  async #performCutWindow(channelId, { reason, force }) {
    const channel = this.store.getChannel(channelId)
    if (!channel) throw new Error(`Unknown channel: ${channelId}`)

    // Step 1: SQLite 读热窗并计算自然刀口
    const messages = this.store.listMessagesFrom(channel.id, channel.windowStartMessageId)
    let totalTokens = 0
    for (const msg of messages) totalTokens += estimateMessageTokens(msg)

    if (!force) {
      const minThreshold = reason === 'high_watermark'
        ? this.highWatermarkTokens
        : this.lowWatermarkTokens
      if (totalTokens <= minThreshold) {
        return { cut: false, reason: 'below_threshold', totalTokens }
      }
    }

    const cutIndex = selectWindowCutIndex(messages, {
      lowWatermarkTokens: this.lowWatermarkTokens,
      topicGapMs: this.topicGapMs,
    })
    if (cutIndex <= 0) {
      return { cut: false, reason: 'nothing_to_drop', totalTokens }
    }

    const retained = messages.slice(cutIndex)
    const droppedCount = cutIndex
    const newWindowStartId = retained[0].id
    let retainedTokens = 0
    for (const msg of retained) retainedTokens += estimateMessageTokens(msg)

    // Step 2: 异步触发后台摘要整理（不阻塞切窗）
    if (this.onWindowOutgoing) {
      void Promise.resolve(
        this.onWindowOutgoing(channel.id, { droppedCount, newWindowStartId, reason }),
      ).catch(() => {})
    }

    // Step 3: 拍定最新静态快照，用合法的 DSH v4 seed 创建全新会话并零 LLM 灌入保留原话
    const oldSessionId = channel.dshSessionId
    const newSessionId = `${channel.id}-w${Date.now()}-${++this.windowSeq}`
    this.snapshots.capture(newSessionId, channel)

    let newHandle
    try {
      const existingScope = this.handles.get(channel.id)?.agent
      const rawAssembly = await this.ctx.systemPrompt.assemble({
        ...(existingScope ? { scope: existingScope } : {}),
        walnutSessionId: newSessionId,
      })
      const assembly = existingScope
        ? rawAssembly
        : {
            ...rawAssembly,
            sections: rawAssembly.sections.filter((section) => !isWorkerOnlyPromptSection(section.name)),
          }
      const renderedSystemPrompt = renderPrompt(assembly)

      const seedProvider = this.defaultAgentOptions.provider ?? 'walnut'
      const seedModel = this.defaultAgentOptions.model ?? 'walnut'
      const seed = []
      const now = Date.now()
      let seq = 0
      const pushEvent = (type, data, extra = {}) => {
        seed.push({ type, seq: seq++, time: now, data, ...extra })
      }

      // 将保留的历史消息按合法的 DSH v4 turn/step 边界封装为 seed（重启后可 100% 原生 resume）
      pushEvent('turn/start', { turn: 1 })
      let step = 1
      let stepOpen = false
      const openStep = () => {
        if (!stepOpen) {
          pushEvent('step/start', { turn: 1, step })
          stepOpen = true
        }
      }
      const closeStep = () => {
        if (stepOpen) {
          pushEvent('step/end', { turn: 1, step })
          stepOpen = false
          step++
        }
      }

      openStep()
      pushEvent(
        'system/message',
        { turn: 1, step, message: createSystemMessage(renderedSystemPrompt) },
        { surfaceOp: 'append' },
      )

      for (const msg of retained) {
        if (msg.role === 'user') {
          openStep()
          const userMsg = createUserMessage({
            content: [{ type: 'text', text: msg.content }],
            source: { kind: 'user' },
          })
          pushEvent('user/message', userMsg, { surfaceOp: 'append' })
        } else if (msg.role === 'assistant') {
          if (msg.meta?.delivery === 'turn-error') continue
          openStep()
          const assistantMsg = createAssistantMessage({
            content: [{ type: 'text', text: msg.content }],
            source: { provider: seedProvider, model: seedModel },
          })
          this.#addBounded(this.persistedAssistantIds, assistantMsg.id)
          pushEvent(
            'assistant/message',
            { turn: 1, step, message: assistantMsg, stream: [] },
            { surfaceOp: 'append' },
          )
          closeStep()
        }
      }

      closeStep()
      pushEvent('turn/end', { turn: 1, reason: { kind: 'completed' } })

      newHandle = await this.ctx.agents.create({
        sessionId: newSessionId,
        seed,
        agentOptions: this.defaultAgentOptions,
        setup: this.#buildFrontdeskSetup(),
      })
    } catch (err) {
      this.snapshots.delete(newSessionId)
      if (newHandle) {
        try { await newHandle.dispose() } catch {}
      }
      throw err
    }

    // Step 4: 原子更新 SQLite 游标与会话 ID，切换活跃句柄并优雅清理旧会话
    this.store.updateChannelWindow(channel.id, {
      dshSessionId: newSessionId,
      windowStartMessageId: newWindowStartId,
    })

    const oldHandle = this.handles.get(channel.id)
    this.handles.set(channel.id, newHandle)
    this.#attachSessionListeners(channel.id, newHandle.agent)
    this.#clearIdleTimer(channel.id)
    this.snapshots.delete(oldSessionId)

    if (oldHandle && oldHandle !== newHandle) {
      try {
        await oldHandle.dispose()
      } catch {}
    }

    const result = {
      cut: true,
      channelId: channel.id,
      reason,
      oldSessionId,
      newSessionId,
      droppedCount,
      retainedCount: retained.length,
      windowStartMessageId: newWindowStartId,
      previousTokens: totalTokens,
      retainedTokens,
    }
    this.ctx.emit('walnut/window-cut', result)
    return result
  }

  /**
   * 等待已排队的后台切窗任务完成（主要用于测试或优雅停机前排空）。
   */
  async waitForPendingCuts(channelId = null) {
    if (channelId && this.cuttingPromises.has(channelId)) {
      await this.cuttingPromises.get(channelId)
    }
    while (this.backgroundTasks.size > 0) {
      await Promise.allSettled([...this.backgroundTasks])
    }
    if (channelId && this.cuttingPromises.has(channelId)) {
      await this.cuttingPromises.get(channelId)
    }
  }

  /**
   * 发送一条消息到指定频道：
   * - mode: 'followup'（默认，常规聊天回合）| 'steer'（运行中插话纠偏）| 'inject'（静默注入背景，不唤醒模型）
   * - SQLite 中始终写入纯净的用户原话；活跃任务与窗内摘要增量仅附挂在发给 DSH 的消息尾部。
   */
  setEventConsumer(consumer) {
    this.eventConsumer = consumer ?? null
  }

  /**
   * 挂上前台「当场纠偏」教练：用户每发一句，在组装本轮尾部上下文之前同步过一遍，
   * 纠偏写库后本轮就能从尾部增量里看到（不动前缀 SystemPrompt，不击穿 KV Cache）。
   */
  setConversationCoach(coach) {
    this.conversationCoach = coach ?? null
  }

  async send(
    channelId = EVERYTHING_CHANNEL_ID,
    text,
    {
      mode = 'followup',
      persist = true,
      segments = null,
      replyToMessageId = null,
      clientMessageId = null,
      extraContext = '',
      extraMeta = null,
    } = {},
  ) {
    const normalizedSegments = normalizeMessageSegments(segments)
    const synthesized = normalizedSegments.length > 0 ? synthesizeSegmentsContent(normalizedSegments) : ''
    const cleanText = synthesized || String(text ?? '').trim()
    if (!cleanText) throw new Error('Message text cannot be empty')

    const cleanClientId = clientMessageId !== null && clientMessageId !== undefined
      ? (String(clientMessageId).trim().slice(0, 128) || null)
      : null

    if (persist && mode !== 'inject' && cleanClientId) {
      const existing = this.store.getMessageByClientId(channelId, cleanClientId)
      if (existing) {
        return {
          agent: this.handles.get(channelId)?.agent ?? null,
          dshMessage: null,
          persisted: existing,
          deduplicated: true,
        }
      }
      const inFlightKey = `${channelId}\u0000${cleanClientId}`
      const inFlight = this.inFlightClientIds.get(inFlightKey)
      if (inFlight) {
        const prev = await inFlight
        return { ...prev, deduplicated: true }
      }
      const sendPromise = this.#executeSend(channelId, cleanText, {
        mode,
        persist,
        normalizedSegments,
        replyToMessageId,
        cleanClientId,
        extraContext,
        extraMeta,
      }).finally(() => {
        if (this.inFlightClientIds.get(inFlightKey) === sendPromise) {
          this.inFlightClientIds.delete(inFlightKey)
        }
      })
      this.inFlightClientIds.set(inFlightKey, sendPromise)
      return await sendPromise
    }

    return await this.#executeSend(channelId, cleanText, {
      mode,
      persist,
      normalizedSegments,
      replyToMessageId,
      cleanClientId,
      extraContext,
      extraMeta,
    })
  }

  async #executeSend(
    channelId,
    cleanText,
    {
      mode,
      persist,
      normalizedSegments,
      replyToMessageId,
      cleanClientId,
      extraContext,
      extraMeta,
    },
  ) {
    // 用户开始发言，先清掉闲置切窗定时器
    this.#clearIdleTimer(channelId)

    const agent = await this.ensureAgent(channelId)
    const channel = this.store.getChannel(channelId)
    const snapshot = this.snapshots.getOrCapture(agent.id, channel)

    let liveTail = ''
    if (mode !== 'inject') {
      // 先过一遍「当场纠偏」：只对真实用户发言（落盘的）生效，旁听合成提示（persist=false）不算
      let coachContext = ''
      if (persist && this.conversationCoach) {
        try {
          coachContext = this.conversationCoach.observeUserTurn(channelId, cleanText)?.extraContext ?? ''
        } catch (err) {
          console.warn(`[walnut-channel:${channelId}] conversation coach failed:`, err?.message ?? err)
        }
      }
      liveTail = buildVolatileTailContext(this.store, channel, snapshot, { timeZone: this.timeZone }) || ''
      if (coachContext) {
        liveTail = liveTail
          ? liveTail.replace(/\n<\/walnut-live-context>$/, `\n${coachContext}\n</walnut-live-context>`)
          : ['<walnut-live-context>', '[当前实时状态（仅供本轮参考，勿向用户原样复读标签）]', coachContext, '</walnut-live-context>'].join('\n')
      }
      const cleanExtraContext = String(extraContext ?? '').trim()
      if (cleanExtraContext) {
        liveTail = liveTail ? `${liveTail}\n\n${cleanExtraContext}` : cleanExtraContext
      }
    }

    const quotedMessageId = normalizeReplyToMessageId(replyToMessageId)
    let quoteContext = ''
    if (quotedMessageId !== null) {
      const quoted = this.store.getMessageById(quotedMessageId)
      if (quoted && quoted.channelId === channelId) {
        quoteContext = formatQuotedMessageContext(quoted)
      }
    }

    const { blocks: contentBlocks, persistedSegments } = await buildDshContentBlocks(
      this.ctx,
      normalizedSegments,
      cleanText,
      liveTail,
      quoteContext,
    )
    const userMsg = createUserMessage({
      content: contentBlocks,
      source: { kind: 'user' },
    })

    let persisted = null
    if (persist && mode !== 'inject') {
      const meta = {
        ...(extraMeta && typeof extraMeta === 'object' ? extraMeta : {}),
        dshMessageId: userMsg.id,
        mode,
      }
      if (persistedSegments.length > 0) {
        meta.segments = persistedSegments
      }
      if (quotedMessageId !== null) {
        meta.replyToMessageId = quotedMessageId
      }
      persisted = this.store.appendMessage({
        channelId,
        role: 'user',
        content: cleanText,
        meta,
        clientMessageId: cleanClientId,
      })
    }

    try {
      if (mode === 'steer') {
        agent.steer(userMsg)
      } else if (mode === 'inject') {
        agent.inject(userMsg)
      } else {
        agent.followup(userMsg)
      }
    } catch (err) {
      if (persisted) {
        try { this.store.deleteMessageById(persisted.id) } catch {}
      }
      throw err
    }

    if (persisted) {
      this.ctx.emit('walnut/message-created', { message: persisted })
    }
    if (mode !== 'inject') {
      const budgetState = this.#getOrInitTurnBudget(channelId)
      budgetState.lastUserText = cleanText
      budgetState.lastUserMessageId = persisted?.id ?? this.store.getLatestUserMessageId(channelId)
    }

    return { agent, dshMessage: userMsg, persisted, deduplicated: false }
  }

  /**
   * 将后台任务的关键节点汇报（needs_input / ready / failed）直接写回原频道聊天流：
   * 1) 持久化进 SQLite messages（附带 replyToMessageId / fromTaskId / taskTitle / delivery / taskState 元数据）；
   * 2) 广播 walnut/message-created 供 SSE 实时推气泡；
   * 3) 若该频道当前有活跃 DSH 会话，静默 inject 进上下文让前台知情（用户后续直接回复拍板时可正确 task_message 转交），绝不唤醒重复回复。
   */
  deliverTaskMessage(
    channelId = EVERYTHING_CHANNEL_ID,
    content,
    { replyToMessageId = null, fromTaskId, taskTitle = '', delivery = 'chat', taskState = null, actionHint = null, artifacts = [] } = {},
  ) {
    const cleanText = String(content ?? '').trim()
    if (!cleanText) throw new Error('Delivered message text cannot be empty')

    const targetChannelId = this.store.getChannel(channelId)
      ? channelId
      : (this.store.getChannel(EVERYTHING_CHANNEL_ID) ? EVERYTHING_CHANNEL_ID : channelId)

    const cleanArtifacts = Array.isArray(artifacts) ? artifacts.filter(Boolean).map(String) : []
    const cleanState = taskState ? String(taskState).trim() : null
    const cleanActionHint = actionHint ? String(actionHint).trim() : null
    const saved = this.store.appendMessage({
      channelId: targetChannelId,
      role: 'assistant',
      content: cleanText,
      meta: {
        replyToMessageId: replyToMessageId ?? null,
        fromTaskId: fromTaskId ?? null,
        taskTitle: String(taskTitle ?? ''),
        delivery,
        ...(cleanState ? { taskState: cleanState } : {}),
        ...(cleanActionHint ? { actionHint: cleanActionHint } : {}),
        ...(cleanArtifacts.length > 0 ? { artifacts: cleanArtifacts } : {}),
      },
    })
    this.ctx.emit('walnut/message-created', { message: saved })

    const liveHandle = this.handles.get(targetChannelId)
    let injected = false
    if (liveHandle && !this.disposing) {
      const label = `后台任务「${taskTitle || fromTaskId || '任务'}」(${fromTaskId ?? ''})`
      const header = cleanState === 'needs_input'
        ? `[${label} 已向本频道发起请示等待用户回复（若用户接下来直接回复拍板，请调用 task_message(task_id="${fromTaskId ?? ''}") 转交给该任务），以下为已发出的内容，无需重复回答]`
        : cleanState === 'failed'
          ? `[${label} 执行失败并已通知本频道，以下为已发出的内容，无需重复回答]`
          : `[${label} 已直接回复本频道，以下为已发出的内容，无需重复回答]`
      const doInject = () => {
        if (this.disposing) return false
        if (this.handles.get(targetChannelId) !== liveHandle) return false
        try {
          liveHandle.agent.inject(createUserMessage({
            content: [{
              type: 'text',
              text: `${header}\n${cleanText}`,
            }],
            source: { kind: 'user' },
          }))
          return true
        } catch {
          return false
        }
      }
      if (liveHandle.agent.status === 'running') {
        // 前台正在本轮生成中：等回到 idle 后再静默 inject，绝不在活跃回合中途触发多余 step
        this.#trackBackground(
          liveHandle.agent.whenIdle().then(() => {
            doInject()
          }).catch(() => {}),
        )
        injected = true
      } else {
        injected = doInject()
      }
    }

    return { message: saved, injected }
  }

  /**
   * 发送一条常规用户消息并等待本轮（及中间 tool call / 压缩）彻底结束，返回最新持久化的助手回复。
   * 注意：高水位切窗在后台异步执行，绝不阻塞本方法返回。
   */
  async sendAndWait(channelId = EVERYTHING_CHANNEL_ID, text, options = {}) {
    const beforeIds = new Set(
      this.store.listMessages(channelId, { limit: 20 }).map((m) => m.id),
    )
    const { agent, persisted } = await this.send(channelId, text, options)
    await agent.whenIdle()

    const after = this.store.listMessages(channelId, { limit: 20 })
    const replies = after.filter(
      (m) => m.role === 'assistant' && !beforeIds.has(m.id) && m.meta?.delivery !== 'turn-error',
    )
    return {
      userMessage: persisted,
      replies,
      latestReply: replies[replies.length - 1] ?? null,
    }
  }

  async disposeAll() {
    this.disposing = true

    if (this.unsubTaskUpdated) {
      try { this.unsubTaskUpdated() } catch {}
      this.unsubTaskUpdated = null
    }
    if (this.unsubTaskHandback) {
      try { this.unsubTaskHandback() } catch {}
      this.unsubTaskHandback = null
    }
    this.pendingPhoneCards.clear()
    this.pendingDispatchedTasks.clear()
    this.recentHandbacks.clear()
    this.runningChannels.clear()
    this.initializingPromises.clear()
    this.inFlightClientIds.clear()

    for (const timer of this.idleTimers.values()) {
      clearTimeout(timer)
    }
    this.idleTimers.clear()
    this.pendingCutReasons.clear()

    if (this.cuttingPromises.size > 0) {
      await Promise.allSettled([...this.cuttingPromises.values()])
    }
    if (this.backgroundTasks.size > 0) {
      await Promise.allSettled([...this.backgroundTasks])
    }

    for (const dispose of this.unsubscribes.values()) {
      try { dispose() } catch {}
    }
    this.unsubscribes.clear()

    const handles = [...this.handles.values()]
    this.handles.clear()
    this.snapshots.clear()
    await Promise.all(handles.map((h) => h.dispose()))
  }
}
