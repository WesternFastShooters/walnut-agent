import { createHash } from 'node:crypto'
import {
  existsSync,
  lstatSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  realpathSync,
  statSync,
  writeFileSync,
  appendFileSync,
} from 'node:fs'
import { join, resolve, sep } from 'node:path'

export const SANDBOX_WORK_ROOT = '/work'
export const DEFAULT_EXEC_TIMEOUT_MS = 30_000
export const MAX_EXEC_TIMEOUT_MS = 120_000
export const MIN_EXEC_TIMEOUT_MS = 1_000
export const MAX_OUTPUT_BYTES = 1024 * 1024
export const MAX_EXPORT_BYTES = 100 * 1024 * 1024
export const SANDBOX_PROVIDER_KINDS = ['android-mika-linux']

const SAFE_WORKSPACE_ID_RE = /^[A-Za-z0-9_-]{1,100}$/
const PROJECT_ID_RE = /^[A-Za-z0-9_-]{1,80}$/
const ENV_NAME_RE = /^[A-Za-z_][A-Za-z0-9_]*$/
const RESERVED_ENV_NAMES = new Set([
  'PROOT_LOADER', 'PROOT_TMP_DIR', 'HOME', 'PATH', 'LANG', 'TMPDIR', 'TZ',
  'WALNUT_WORKSPACE', 'TERM', 'HISTFILE',
  'http_proxy', 'https_proxy', 'all_proxy', 'no_proxy',
  'HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'NO_PROXY',
])

/** Deterministic, path-traversal-proof workspace directory name (mirrors Android WorkspaceKey.sanitizeDirName). */
export function sanitizeWorkspaceDirName(rawKey) {
  const trimmed = String(rawKey ?? '').trim() || 'default'
  if (trimmed.startsWith('p:')) {
    const id = trimmed.slice(2)
    if (PROJECT_ID_RE.test(id)) return `p-${id}`
  }
  if (SAFE_WORKSPACE_ID_RE.test(trimmed)) {
    if (trimmed.startsWith('p-') || trimmed.startsWith('h-')) return `t-${trimmed}`
    return trimmed
  }
  const hash = createHash('sha256').update(trimmed, 'utf8').digest('hex').slice(0, 32)
  return `h-${hash}`
}

/**
 * Validates and normalizes a sandbox path relative to `/work`.
 * Accepts relative paths (`foo/bar.py`, `./out.csv`, `.`) or `/work/...`.
 * Rejects empty strings (unless allowRoot), NUL bytes, `..` traversal above `/work`, and paths outside `/work`.
 */
export function normalizeSandboxRelativePath(rawPath, { allowRoot = false } = {}) {
  const input = String(rawPath ?? '').trim()
  if (input.includes('\u0000')) {
    throw new SandboxPathError('Path cannot contain NUL bytes')
  }
  if (!input || input === '.' || input === './' || input === SANDBOX_WORK_ROOT || input === `${SANDBOX_WORK_ROOT}/`) {
    if (allowRoot) return ''
    throw new SandboxPathError('Path must point to a file inside /work')
  }

  let candidate = input
  if (candidate.startsWith('/')) {
    if (candidate !== SANDBOX_WORK_ROOT && !candidate.startsWith(`${SANDBOX_WORK_ROOT}/`)) {
      throw new SandboxPathError(`Path escapes /work: ${input}`)
    }
    candidate = candidate.slice(SANDBOX_WORK_ROOT.length)
  }

  const stack = []
  for (const rawSeg of candidate.split('/')) {
    if (!rawSeg || rawSeg === '.') continue
    if (rawSeg === '..') {
      if (stack.length === 0) {
        throw new SandboxPathError(`Path escapes /work: ${input}`)
      }
      stack.pop()
      continue
    }
    if (rawSeg.includes('\\')) {
      throw new SandboxPathError(`Backslashes are not allowed in sandbox paths: ${input}`)
    }
    stack.push(rawSeg)
  }

  if (stack.length === 0 && !allowRoot) {
    throw new SandboxPathError('Path must point to a file inside /work')
  }
  return stack.join('/')
}

export function isPlainFileName(name) {
  const s = String(name ?? '')
  if (!s || s === '.' || s === '..' || s.includes('/') || s.includes('\\')) return false
  for (let i = 0; i < s.length; i++) {
    const code = s.charCodeAt(i)
    if (code < 0x20 || code === 0x7f || code === 0x2028 || code === 0x2029) return false
  }
  return true
}

export class SandboxPathError extends Error {
  constructor(message) {
    super(message)
    this.name = 'SandboxPathError'
    this.code = 'path_outside_workspace'
  }
}

export class SandboxUnavailableError extends Error {
  constructor(message = 'Linux sandbox is unavailable', { recoverable = false } = {}) {
    super(message)
    this.name = 'SandboxUnavailableError'
    this.code = 'sandbox_unavailable'
    this.recoverable = Boolean(recoverable)
  }
}

function isInsideRealRoot(targetReal, rootReal) {
  return targetReal === rootReal || targetReal.startsWith(rootReal.endsWith(sep) ? rootReal : `${rootReal}${sep}`)
}

/**
 * Resolves [relativePath] under [workRoot] while verifying no existing path segment
 * or symlink escapes [workRoot].
 */
export function resolveSafeHostPath(workRoot, relativePath, { createParentDirs = false, rejectSymlinkLeaf = true } = {}) {
  mkdirSync(workRoot, { recursive: true })
  const rootReal = realpathSync(workRoot)
  if (!relativePath) return { rootReal, targetPath: rootReal, relativePath: '' }

  const segs = relativePath.split('/').filter(Boolean)
  let cur = rootReal
  for (let i = 0; i < segs.length; i++) {
    const seg = segs[i]
    const isLeaf = i === segs.length - 1
    const next = join(cur, seg)
    let st = null
    try {
      st = lstatSync(next)
    } catch {
      st = null
    }
    if (st) {
      if (st.isSymbolicLink()) {
        if (rejectSymlinkLeaf && isLeaf) {
          throw new SandboxPathError(`Symlinks are not allowed at ${relativePath}`)
        }
        let resolved
        try {
          resolved = realpathSync(next)
        } catch {
          throw new SandboxPathError(`Dangling symlink refused at ${relativePath}`)
        }
        if (!isInsideRealRoot(resolved, rootReal)) {
          throw new SandboxPathError(`Symlink escapes /work at ${relativePath}`)
        }
        cur = resolved
      } else {
        cur = next
      }
    } else {
      if (!isLeaf && createParentDirs) {
        mkdirSync(next, { recursive: true })
      }
      cur = next
    }
  }

  const normalized = resolve(cur)
  if (!isInsideRealRoot(normalized, rootReal)) {
    throw new SandboxPathError(`Path escapes /work: ${relativePath}`)
  }
  return { rootReal, targetPath: normalized, relativePath }
}

function sanitizeExtraEnv(rawEnv) {
  if (!rawEnv || typeof rawEnv !== 'object') return {}
  const out = {}
  for (const [key, val] of Object.entries(rawEnv)) {
    if (!ENV_NAME_RE.test(key) || RESERVED_ENV_NAMES.has(key)) continue
    const strVal = String(val ?? '')
    if (strVal.includes('\u0000')) continue
    out[key] = strVal
  }
  return out
}

function clampTimeoutMs(raw) {
  const n = Number(raw)
  if (!Number.isFinite(n) || n <= 0) return DEFAULT_EXEC_TIMEOUT_MS
  return Math.max(MIN_EXEC_TIMEOUT_MS, Math.min(MAX_EXEC_TIMEOUT_MS, Math.trunc(n)))
}

function combineSignal(userSignal, timeoutMs) {
  const signals = []
  if (userSignal) signals.push(userSignal)
  if (timeoutMs && Number.isFinite(timeoutMs) && timeoutMs > 0 && typeof AbortSignal?.timeout === 'function') {
    signals.push(AbortSignal.timeout(timeoutMs))
  }
  if (signals.length === 0) return undefined
  if (signals.length === 1) return signals[0]
  if (typeof AbortSignal?.any === 'function') return AbortSignal.any(signals)
  return userSignal
}

/**
 * Host-filesystem helpers over a resolved Android PRoot `/work` directory.
 * Android Node shares app filesDir with PRoot `/work`.
 */
async function resolveWorkspaceRoot(provider, workspaceKey, signal) {
  const ws = await provider.ensureWorkspace(workspaceKey, { signal })
  if (!ws?.hostPath || typeof ws.hostPath !== 'string' || !ws.hostPath.trim()) {
    throw new SandboxUnavailableError('Sandbox workspace hostPath is unavailable', { recoverable: false })
  }
  return ws.hostPath
}

async function readWorkspaceFile(provider, workspaceKey, rawPath, { offsetLines = 1, limitLines = 500, signal } = {}) {
  const rel = normalizeSandboxRelativePath(rawPath, { allowRoot: false })
  const hostPath = await resolveWorkspaceRoot(provider, workspaceKey, signal)
  const { targetPath } = resolveSafeHostPath(hostPath, rel, { rejectSymlinkLeaf: true })
  if (!existsSync(targetPath)) {
    return { ok: false, error: 'file_not_found', message: `/work/${rel} does not exist`, path: `/work/${rel}` }
  }
  const st = lstatSync(targetPath)
  if (!st.isFile()) {
    return { ok: false, error: 'not_a_file', message: `/work/${rel} is not a regular file`, path: `/work/${rel}` }
  }
  if (st.size > MAX_OUTPUT_BYTES) {
    return {
      ok: false,
      error: 'file_too_large',
      message: `/work/${rel} is ${st.size} bytes (exceeds ${MAX_OUTPUT_BYTES} byte read limit)`,
      path: `/work/${rel}`,
    }
  }
  const fullText = readFileSync(targetPath, 'utf8')
  const lines = fullText.split(/\r?\n/)
  const startIdx = Math.max(0, Math.trunc(Number(offsetLines || 1)) - 1)
  const limit = Math.max(1, Math.min(2000, Math.trunc(Number(limitLines || 500))))
  const sliced = lines.slice(startIdx, startIdx + limit)
  return {
    ok: true,
    path: `/work/${rel}`,
    totalLines: lines.length,
    startLine: startIdx + 1,
    returnedLines: sliced.length,
    truncated: startIdx + sliced.length < lines.length,
    bytes: st.size,
    content: sliced.join('\n'),
  }
}

async function writeWorkspaceFile(provider, workspaceKey, rawPath, content, { append = false, signal } = {}) {
  const rel = normalizeSandboxRelativePath(rawPath, { allowRoot: false })
  const hostPath = await resolveWorkspaceRoot(provider, workspaceKey, signal)
  const { targetPath } = resolveSafeHostPath(hostPath, rel, { createParentDirs: true, rejectSymlinkLeaf: true })
  if (existsSync(targetPath)) {
    const st = lstatSync(targetPath)
    if (!st.isFile()) {
      return { ok: false, error: 'not_a_file', message: `/work/${rel} is not a regular file`, path: `/work/${rel}` }
    }
  }
  const text = String(content ?? '')
  if (append) {
    appendFileSync(targetPath, text, 'utf8')
  } else {
    writeFileSync(targetPath, text, 'utf8')
  }
  const finalSize = statSync(targetPath).size
  return {
    ok: true,
    path: `/work/${rel}`,
    bytes: finalSize,
    appended: Boolean(append),
  }
}

async function listWorkspaceFiles(provider, workspaceKey, rawPath = '', { recursive = false, maxEntries = 200, signal } = {}) {
  const rel = normalizeSandboxRelativePath(rawPath || '.', { allowRoot: true })
  const hostPath = await resolveWorkspaceRoot(provider, workspaceKey, signal)
  const { targetPath } = resolveSafeHostPath(hostPath, rel, { rejectSymlinkLeaf: true })
  if (!existsSync(targetPath)) {
    return { ok: true, path: rel ? `/work/${rel}` : '/work', entries: [], truncated: false }
  }
  const st = lstatSync(targetPath)
  if (!st.isDirectory()) {
    return { ok: false, error: 'not_a_directory', message: `${rel ? `/work/${rel}` : '/work'} is not a directory`, entries: [], truncated: false }
  }
  const cap = Math.max(1, Math.min(1000, Math.trunc(Number(maxEntries || 200))))
  const entries = []
  let truncated = false

  const walk = (dirPath, relPrefix) => {
    const names = readdirSync(dirPath).sort()
    for (const name of names) {
      if (entries.length >= cap) {
        truncated = true
        return
      }
      const full = join(dirPath, name)
      const entryRel = relPrefix ? `${relPrefix}/${name}` : name
      let entryStat
      try {
        entryStat = lstatSync(full)
      } catch {
        continue
      }
      const kind = entryStat.isSymbolicLink()
        ? 'symlink'
        : entryStat.isDirectory()
          ? 'dir'
          : entryStat.isFile()
            ? 'file'
            : 'other'
      entries.push({
        path: `/work/${entryRel}`,
        name,
        kind,
        size: kind === 'file' ? entryStat.size : 0,
      })
      if (recursive && kind === 'dir') {
        walk(full, entryRel)
      }
    }
  }

  walk(targetPath, rel)
  return {
    ok: true,
    path: rel ? `/work/${rel}` : '/work',
    entries,
    truncated,
  }
}

/**
 * P0 Android on-device Mika Linux Sandbox provider (Alpine 3.22.7 + PRoot + mikarun).
 * Reuses the existing authenticated local bridge (`WALNUT_PHONE_BRIDGE_URL` + `WALNUT_PHONE_BRIDGE_TOKEN`).
 */
export class AndroidMikaSandboxProvider {
  constructor(options = {}) {
    const rawUrl = options.url !== undefined ? options.url : process.env.WALNUT_PHONE_BRIDGE_URL
    const rawToken = options.token !== undefined ? options.token : process.env.WALNUT_PHONE_BRIDGE_TOKEN
    this.kind = 'android-mika-linux'
    this.baseUrl = rawUrl ? String(rawUrl).trim().replace(/\/+$/, '') : ''
    this.token = rawToken ? String(rawToken).trim() : ''
    this.fetchImpl = options.fetchImpl ?? globalThis.fetch
    this.workspacesBaseDir = options.workspacesDir
      ?? process.env.WALNUT_SANDBOX_WORKSPACES_DIR
      ?? ''
    this.workspaceCache = new Map()
  }

  isConfigured() {
    return Boolean(this.baseUrl)
  }

  #headers(extra = {}) {
    const headers = { ...extra }
    if (this.token) headers.Authorization = `Bearer ${this.token}`
    return headers
  }

  async #requestJson(method, path, { body, signal, timeoutMs = 30_000 } = {}) {
    if (!this.isConfigured()) {
      throw new SandboxUnavailableError(
        'Android Sandbox Bridge is not configured (missing WALNUT_PHONE_BRIDGE_URL)',
        { recoverable: false },
      )
    }
    if (typeof this.fetchImpl !== 'function') {
      throw new SandboxUnavailableError('Android Sandbox Bridge fetch implementation is unavailable', {
        recoverable: false,
      })
    }
    const init = {
      method,
      headers: this.#headers(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
      signal: combineSignal(signal, timeoutMs),
    }
    if (body !== undefined) {
      init.body = JSON.stringify(body)
    }
    let res
    try {
      res = await this.fetchImpl(`${this.baseUrl}${path}`, init)
    } catch (err) {
      if (err?.name === 'AbortError') throw err
      throw new SandboxUnavailableError(
        `Android Sandbox Bridge is unreachable: ${err?.message ?? err}`,
        { recoverable: true },
      )
    }
    const rawText = await res.text()
    let parsed = null
    if (rawText) {
      try {
        parsed = JSON.parse(rawText)
      } catch {
        parsed = { ok: res.ok, text: rawText }
      }
    }
    if (!res.ok) {
      const msg = parsed?.message || parsed?.error || `Sandbox Bridge HTTP ${res.status}`
      const err = new Error(msg)
      err.status = res.status
      err.code = parsed?.error || 'bridge_error'
      err.payload = parsed
      throw err
    }
    return parsed ?? { ok: true }
  }

  async status({ signal } = {}) {
    const res = await this.#requestJson('GET', '/sandbox/status', { signal, timeoutMs: 10_000 })
    return { kind: this.kind, ...res }
  }

  async prepare({ waitMs = 0, signal } = {}) {
    return this.#requestJson('POST', '/sandbox/prepare', {
      body: { waitMs },
      signal,
      timeoutMs: Math.max(15_000, waitMs + 10_000),
    })
  }

  async ensureWorkspace(workspaceKey, { signal } = {}) {
    const key = String(workspaceKey ?? '').trim() || 'default'
    const cached = this.workspaceCache.get(key)
    if (cached && existsSync(cached.hostPath)) return cached
    const res = await this.#requestJson(
      'GET',
      `/sandbox/workspace?key=${encodeURIComponent(key)}`,
      { signal, timeoutMs: 10_000 },
    )
    const hostPath = res.hostPath || (
      this.workspacesBaseDir
        ? join(this.workspacesBaseDir, sanitizeWorkspaceDirName(key), 'work')
        : ''
    )
    const info = {
      workspaceKey: res.workspaceKey || key,
      sanitizedKey: res.sanitizedKey || sanitizeWorkspaceDirName(key),
      hostPath,
      sandboxPath: res.sandboxPath || SANDBOX_WORK_ROOT,
      bytes: Number(res.bytes ?? 0),
    }
    if (hostPath) this.workspaceCache.set(key, info)
    return info
  }

  async exec(workspaceKey, { command, timeoutMs, allowNetwork = false, cwd = null, env = {}, signal } = {}) {
    const key = String(workspaceKey ?? '').trim() || 'default'
    const cmd = String(command ?? '')
    if (!cmd.trim()) {
      throw new Error('command is required')
    }
    const cleanTimeoutMs = clampTimeoutMs(timeoutMs)
    const cleanCwd = cwd ? normalizeSandboxRelativePath(cwd, { allowRoot: true }) : ''
    const cleanEnv = sanitizeExtraEnv(env)
    return this.#requestJson('POST', '/sandbox/exec', {
      body: {
        workspaceKey: key,
        command: cmd,
        timeoutMs: cleanTimeoutMs,
        allowNetwork: Boolean(allowNetwork),
        ...(cleanCwd ? { cwd: cleanCwd } : {}),
        ...(Object.keys(cleanEnv).length > 0 ? { env: cleanEnv } : {}),
      },
      signal,
      timeoutMs: cleanTimeoutMs + 30_000,
    })
  }

  async exportFile(workspaceKey, relativePath, { name = null, signal } = {}) {
    const key = String(workspaceKey ?? '').trim() || 'default'
    const cleanRel = normalizeSandboxRelativePath(relativePath, { allowRoot: false })
    if (name !== null && name !== undefined && String(name).trim() && !isPlainFileName(String(name).trim())) {
      throw new SandboxPathError('Export name must be a plain file name without path separators or control characters')
    }
    return this.#requestJson('POST', '/sandbox/export', {
      body: {
        workspaceKey: key,
        relativePath: cleanRel,
        ...(name ? { name: String(name).trim() } : {}),
      },
      signal,
      timeoutMs: 60_000,
    })
  }

  async cleanupWorkspace(workspaceKey, { signal } = {}) {
    const key = String(workspaceKey ?? '').trim() || 'default'
    this.workspaceCache.delete(key)
    return this.#requestJson('POST', '/sandbox/cleanup', {
      body: { workspaceKey: key },
      signal,
      timeoutMs: 30_000,
    })
  }

  async readFile(workspaceKey, relativePath, opts = {}) {
    return readWorkspaceFile(this, workspaceKey, relativePath, opts)
  }

  async writeFile(workspaceKey, relativePath, content, opts = {}) {
    return writeWorkspaceFile(this, workspaceKey, relativePath, content, opts)
  }

  async listFiles(workspaceKey, relativePath = '', opts = {}) {
    return listWorkspaceFiles(this, workspaceKey, relativePath, opts)
  }
}

export function assertValidSandboxProvider(provider) {
  if (!provider || typeof provider !== 'object') {
    throw new Error('sandboxProvider must be an object')
  }
  for (const method of ['status', 'ensureWorkspace', 'exec', 'exportFile']) {
    if (typeof provider[method] !== 'function') {
      throw new Error(`sandboxProvider is missing required method: ${method}()`)
    }
  }
  return provider
}

/**
 * Execution-host factory (fail-closed, aligned with Mika SandboxCapability):
 * - If a custom `sandboxProvider` is supplied (e.g. in tests), validate and return it.
 * - Else if Android local bridge URL is configured (`WALNUT_PHONE_BRIDGE_URL` or `options.url`),
 *   return `AndroidMikaSandboxProvider`.
 * - Else return `null` (fail-closed: never fall back to host `/bin/sh`).
 */
export function createSandboxProvider(options = {}) {
  if (options.sandboxProvider !== undefined && options.sandboxProvider !== null) {
    return assertValidSandboxProvider(options.sandboxProvider)
  }
  const androidProvider = new AndroidMikaSandboxProvider({
    url: options.url,
    token: options.token,
    fetchImpl: options.fetchImpl,
    workspacesDir: options.workspacesDir,
  })
  if (androidProvider.isConfigured()) {
    return androidProvider
  }
  return null
}
