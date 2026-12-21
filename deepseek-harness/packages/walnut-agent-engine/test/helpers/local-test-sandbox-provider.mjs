import { createHash } from 'node:crypto'
import { spawn } from 'node:child_process'
import {
  appendFileSync,
  copyFileSync,
  existsSync,
  lstatSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import { basename, dirname, extname, join, resolve } from 'node:path'

import {
  DEFAULT_EXEC_TIMEOUT_MS,
  MAX_EXEC_TIMEOUT_MS,
  MAX_EXPORT_BYTES,
  MAX_OUTPUT_BYTES,
  MIN_EXEC_TIMEOUT_MS,
  SANDBOX_WORK_ROOT,
  SandboxPathError,
  isPlainFileName,
  normalizeSandboxRelativePath,
  resolveSafeHostPath,
  sanitizeWorkspaceDirName,
} from '../../src/sandbox/sandbox-bridge-client.mjs'

const ENV_NAME_RE = /^[A-Za-z_][A-Za-z0-9_]*$/
const RESERVED_ENV_NAMES = new Set([
  'PROOT_LOADER', 'PROOT_TMP_DIR', 'HOME', 'PATH', 'LANG', 'TMPDIR', 'TZ',
  'WALNUT_WORKSPACE', 'TERM', 'HISTFILE',
  'http_proxy', 'https_proxy', 'all_proxy', 'no_proxy',
  'HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'NO_PROXY',
])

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

function allocateUniqueExportPath(exportsDir, fileName) {
  mkdirSync(exportsDir, { recursive: true })
  const ext = extname(fileName)
  const stem = ext ? fileName.slice(0, -ext.length) : fileName
  let candidate = join(exportsDir, fileName)
  let n = 2
  while (existsSync(candidate) && n < 1000) {
    candidate = join(exportsDir, `${stem} (${n})${ext}`)
    n++
  }
  return candidate
}

/**
 * Test-only local filesystem sandbox double, injected explicitly via `options.sandboxProvider`
 * in unit tests. Never shipped or selected by production code.
 */
export class LocalTestSandboxProvider {
  constructor(options = {}) {
    this.kind = options.kind ?? 'test-local'
    this.workspacesDir = resolve(
      options.workspacesDir ?? join(tmpdir(), 'walnut-test-sandbox', 'workspaces'),
    )
    this.exportsDir = resolve(
      options.exportsDir ?? join(dirname(this.workspacesDir), 'exports'),
    )
  }

  async status() {
    mkdirSync(this.workspacesDir, { recursive: true })
    const dirs = readdirSync(this.workspacesDir, { withFileTypes: true }).filter((d) => d.isDirectory())
    return {
      ok: true,
      kind: this.kind,
      state: 'ready',
      ready: true,
      alpineVersion: null,
      runtimeVersion: `test-local-${process.platform}-${process.arch}`,
      defaultNetwork: false,
      workspacesDir: this.workspacesDir,
      exportsDir: this.exportsDir,
      workspaceCount: dirs.length,
      tools: {
        sh: true,
        node: true,
        python3: existsSync('/usr/bin/python3') || existsSync('/opt/homebrew/bin/python3'),
      },
    }
  }

  async prepare() {
    mkdirSync(this.workspacesDir, { recursive: true })
    mkdirSync(this.exportsDir, { recursive: true })
    return this.status()
  }

  async ensureWorkspace(workspaceKey) {
    const key = String(workspaceKey ?? '').trim() || 'default'
    const sanitizedKey = sanitizeWorkspaceDirName(key)
    const hostPath = join(this.workspacesDir, sanitizedKey, 'work')
    mkdirSync(hostPath, { recursive: true })
    return {
      workspaceKey: key,
      sanitizedKey,
      hostPath,
      sandboxPath: SANDBOX_WORK_ROOT,
      bytes: 0,
    }
  }

  async exec(workspaceKey, { command, timeoutMs, allowNetwork = false, cwd = null, env = {}, signal } = {}) {
    const key = String(workspaceKey ?? '').trim() || 'default'
    const cmd = String(command ?? '')
    if (!cmd.trim()) {
      throw new Error('command is required')
    }
    const ws = await this.ensureWorkspace(key)
    const cleanCwd = cwd ? normalizeSandboxRelativePath(cwd, { allowRoot: true }) : ''
    const { targetPath: execCwd } = resolveSafeHostPath(ws.hostPath, cleanCwd, {
      createParentDirs: true,
      rejectSymlinkLeaf: true,
    })
    mkdirSync(execCwd, { recursive: true })

    const cleanTimeoutMs = clampTimeoutMs(timeoutMs)
    const cleanEnv = {
      PATH: process.env.PATH || '/usr/local/bin:/usr/bin:/bin',
      HOME: ws.hostPath,
      TMPDIR: ws.hostPath,
      LANG: 'C.UTF-8',
      WALNUT_WORKSPACE: key,
      WALNUT_SANDBOX_NETWORK: allowNetwork ? 'on' : 'off',
      ...sanitizeExtraEnv(env),
    }

    const startedAt = Date.now()
    return new Promise((resolvePromise) => {
      const child = spawn('/bin/sh', ['-c', cmd], {
        cwd: execCwd,
        env: cleanEnv,
        stdio: ['ignore', 'pipe', 'pipe'],
      })

      const outChunks = []
      const errChunks = []
      let outLen = 0
      let errLen = 0
      let droppedBytes = 0
      let timedOut = false
      let killed = false
      let killEscalation = null

      const stopChild = () => {
        if (killed) return
        killed = true
        try { child.kill('SIGTERM') } catch {}
        killEscalation = setTimeout(() => {
          try { child.kill('SIGKILL') } catch {}
        }, 2000)
        killEscalation.unref?.()
      }

      const timer = setTimeout(() => {
        timedOut = true
        stopChild()
      }, cleanTimeoutMs)
      timer.unref?.()

      const onAbort = () => stopChild()
      if (signal) {
        if (signal.aborted) onAbort()
        else signal.addEventListener('abort', onAbort, { once: true })
      }

      child.stdout?.on('data', (chunk) => {
        const room = MAX_OUTPUT_BYTES - outLen
        if (room > 0) {
          const take = chunk.length <= room ? chunk : chunk.subarray(0, room)
          outChunks.push(take)
          outLen += take.length
        }
        if (chunk.length > room) droppedBytes += chunk.length - Math.max(room, 0)
      })

      child.stderr?.on('data', (chunk) => {
        const room = MAX_OUTPUT_BYTES - errLen
        if (room > 0) {
          const take = chunk.length <= room ? chunk : chunk.subarray(0, room)
          errChunks.push(take)
          errLen += take.length
        }
        if (chunk.length > room) droppedBytes += chunk.length - Math.max(room, 0)
      })

      const finish = (exitCode, termSignal) => {
        clearTimeout(timer)
        if (killEscalation) clearTimeout(killEscalation)
        if (signal) {
          try { signal.removeEventListener('abort', onAbort) } catch {}
        }
        const durationMs = Date.now() - startedAt
        const stdout = Buffer.concat(outChunks).toString('utf8')
        const stderr = Buffer.concat(errChunks).toString('utf8')
        const code = timedOut
          ? 124
          : (typeof exitCode === 'number' ? exitCode : (termSignal ? 128 : 1))
        resolvePromise({
          ok: code === 0 && !timedOut,
          exitCode: code,
          stdout,
          stderr,
          output: stdout && stderr ? `${stdout}\n${stderr}` : (stdout || stderr),
          timedOut,
          killedBySystem: !timedOut && termSignal === 'SIGKILL',
          durationMs,
          droppedBytes,
          network: Boolean(allowNetwork),
          workspaceKey: key,
        })
      }

      child.on('error', (err) => {
        errChunks.push(Buffer.from(String(err?.message ?? err), 'utf8'))
        finish(125, null)
      })
      child.on('close', (code, termSignal) => finish(code, termSignal))
    })
  }

  async exportFile(workspaceKey, relativePath, { name = null } = {}) {
    const key = String(workspaceKey ?? '').trim() || 'default'
    const cleanRel = normalizeSandboxRelativePath(relativePath, { allowRoot: false })
    const ws = await this.ensureWorkspace(key)
    const { targetPath } = resolveSafeHostPath(ws.hostPath, cleanRel, { rejectSymlinkLeaf: true })

    if (!existsSync(targetPath)) {
      const err = new Error(`/work/${cleanRel} does not exist`)
      err.code = 'file_not_found'
      throw err
    }
    const st = lstatSync(targetPath)
    if (!st.isFile()) {
      const err = new Error(`/work/${cleanRel} is not a regular file`)
      err.code = 'not_a_file'
      throw err
    }
    if (st.size > MAX_EXPORT_BYTES) {
      const err = new Error(`/work/${cleanRel} exceeds 100 MB export limit`)
      err.code = 'file_too_large'
      throw err
    }

    const requestedName = (name && String(name).trim()) || basename(targetPath)
    if (!isPlainFileName(requestedName)) {
      throw new SandboxPathError('Export name must be a plain file name without path separators or control characters')
    }

    const destPath = allocateUniqueExportPath(this.exportsDir, requestedName)
    copyFileSync(targetPath, destPath)
    const sha256 = createHash('sha256').update(readFileSync(destPath)).digest('hex')
    const actualName = basename(destPath)
    return {
      ok: true,
      name: actualName,
      size: st.size,
      savedAs: `Download/Walnut/${actualName}`,
      uri: `file://${destPath}`,
      hostExportPath: destPath,
      sha256,
      workspaceKey: key,
    }
  }

  async cleanupWorkspace(workspaceKey) {
    const key = String(workspaceKey ?? '').trim() || 'default'
    const dir = join(this.workspacesDir, sanitizeWorkspaceDirName(key))
    rmSync(dir, { recursive: true, force: true })
    return { ok: true, workspaceKey: key, cleaned: true }
  }

  async readFile(workspaceKey, relativePath, { offsetLines = 1, limitLines = 500 } = {}) {
    const rel = normalizeSandboxRelativePath(relativePath, { allowRoot: false })
    const ws = await this.ensureWorkspace(workspaceKey)
    const { targetPath } = resolveSafeHostPath(ws.hostPath, rel, { rejectSymlinkLeaf: true })
    if (!existsSync(targetPath)) {
      return { ok: false, error: 'file_not_found', message: `/work/${rel} does not exist`, path: `/work/${rel}` }
    }
    const st = lstatSync(targetPath)
    if (!st.isFile()) {
      return { ok: false, error: 'not_a_file', message: `/work/${rel} is not a regular file`, path: `/work/${rel}` }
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

  async writeFile(workspaceKey, relativePath, content, { append = false } = {}) {
    const rel = normalizeSandboxRelativePath(relativePath, { allowRoot: false })
    const ws = await this.ensureWorkspace(workspaceKey)
    const { targetPath } = resolveSafeHostPath(ws.hostPath, rel, { createParentDirs: true, rejectSymlinkLeaf: true })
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
    return {
      ok: true,
      path: `/work/${rel}`,
      bytes: statSync(targetPath).size,
      appended: Boolean(append),
    }
  }

  async listFiles(workspaceKey, relativePath = '', { recursive = false, maxEntries = 200 } = {}) {
    const rel = normalizeSandboxRelativePath(relativePath || '.', { allowRoot: true })
    const ws = await this.ensureWorkspace(workspaceKey)
    const { targetPath } = resolveSafeHostPath(ws.hostPath, rel, { rejectSymlinkLeaf: true })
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
      for (const name of readdirSync(dirPath).sort()) {
        if (entries.length >= cap) {
          truncated = true
          return
        }
        const full = join(dirPath, name)
        const entryRel = relPrefix ? `${relPrefix}/${name}` : name
        const entryStat = lstatSync(full)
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
}
