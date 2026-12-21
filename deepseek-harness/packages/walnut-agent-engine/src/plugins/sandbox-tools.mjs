import { defineTool } from '@deepseek-ai/dsh-tools'
import {
  DEFAULT_EXEC_TIMEOUT_MS,
  MAX_EXEC_TIMEOUT_MS,
  normalizeSandboxRelativePath,
} from '../sandbox/sandbox-bridge-client.mjs'

export const WORKER_SANDBOX_TOOLS = [
  'sandbox_exec',
  'sandbox_read_file',
  'sandbox_write_file',
  'sandbox_list_files',
  'sandbox_export_file',
  'sandbox_status',
]

export const WORKER_SANDBOX_PROMPT = [
  '## 隔离 Linux 沙箱工作区（`/work`）',
  '- 你拥有当前任务专属的隔离 Linux 沙箱环境（Android 本机 Alpine 3.22.7 + PRoot，预装 Python 3、Node.js、npm、pip、Pillow、pypdf、poppler-utils、curl、jq、zip/unzip、git 等常用工具）。',
  '- 所有文件读写与命令执行均限定在本任务独立的 `/work` 目录内；同一任务派生的子 Agent 与你共享同一个 `/work`，可直接协作产出和读取中间文件。',
  '- `sandbox_exec` 默认断网（`allow_network: false`）；仅当任务确实需要联网请求（如下载公开数据、调用外部 API）时再显式开启 `allow_network: true`。',
  '- 生成给用户的交付物（表格、PDF、脚本、图片、音频等）写到 `/work/` 后，调用 `sandbox_export_file` 导出到手机 `Download/Walnut/` 目录，并将返回的真实 `uri`（如 `content://...` 或 `file://...`）填入 `task_report` 的 `artifacts` 列表，方便用户直接点击打开或转发分享。',
].join('\n')

function textResult(text) {
  return [{ type: 'text', text }]
}

function formatExecText(res) {
  const parts = []
  parts.push(`exitCode=${res.exitCode} | durationMs=${res.durationMs} | timedOut=${res.timedOut} | network=${res.network ? 'on' : 'off'}`)
  if (res.stdout) parts.push(`--- stdout ---\n${res.stdout}`)
  if (res.stderr) parts.push(`--- stderr ---\n${res.stderr}`)
  if (!res.stdout && !res.stderr) parts.push('(no output)')
  return parts.join('\n')
}

function isProviderConfigured(provider) {
  return Boolean(provider) && (typeof provider.isConfigured !== 'function' || provider.isConfigured())
}

function resolveSandboxErrorCode(err, fallbackCode) {
  if (typeof err?.code === 'string' && err.code) {
    return err.code
  }
  const msg = String(err?.message ?? err ?? '')
  if (/fetch failed|ECONNREFUSED|ENOTFOUND|ECONNRESET|ETIMEDOUT|not configured|unavailable/i.test(msg)) {
    return 'sandbox_unavailable'
  }
  return fallbackCode
}

const SANDBOX_UNAVAILABLE_MESSAGE = 'Linux sandbox is unavailable'

/**
 * Registers Worker-ONLY Linux sandbox tools strictly inside a Worker or Subagent's scoped `agentCtx`.
 * Fail-closed (aligned with Mika SandboxCapability): when `provider` is null or unconfigured,
 * registers zero sandbox tools and returns `false`.
 * NEVER registered on the root Frontdesk `ctx.tools`!
 */
export function registerWorkerSandboxTools(
  agentCtx,
  {
    task = null,
    workspaceKey = null,
    provider,
    includePrompt = true,
    onExportFile = null,
    traceRecorder = null,
  },
) {
  if (!isProviderConfigured(provider)) {
    return false
  }
  const effectiveWorkspaceKey = String(workspaceKey ?? task?.id ?? 'default').trim() || 'default'

  const registerOnce = (definition) => {
    if (agentCtx.tools.get(definition.name)) return
    agentCtx.tools.register(definition)
  }

  registerOnce(defineTool({
    name: 'sandbox_exec',
    description:
      '在当前任务隔离的 Linux 沙箱（/work）中执行 shell/python3/node 命令。默认断网（allow_network=false），默认超时 30 秒（上限 120 秒）。',
    parameters: {
      command: {
        type: 'string',
        required: true,
        description: '要执行的 shell 命令（经 /bin/sh -c 执行，可使用 python3、node、jq、git 等）',
      },
      timeout_ms: {
        type: 'integer',
        description: `可选：超时毫秒数（默认 ${DEFAULT_EXEC_TIMEOUT_MS}，最大 ${MAX_EXEC_TIMEOUT_MS}）`,
      },
      allow_network: {
        type: 'boolean',
        description: '可选：是否允许本次命令联网（默认 false，离线隔离）',
      },
      cwd: {
        type: 'string',
        description: '可选：相对于 /work 的子目录路径（默认 /work）',
      },
      env: {
        type: 'object',
        additionalProperties: true,
        description: '可选：附加环境变量键值对（不可覆盖系统保留变量）',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          exitCode: { type: 'integer', required: true },
          stdout: { type: 'string', required: true },
          stderr: { type: 'string', required: true },
          timedOut: { type: 'boolean', required: true },
          durationMs: { type: 'integer', required: true },
          network: { type: 'boolean', required: true },
          workspaceKey: { type: 'string', required: true },
          error: { type: 'string' },
        },
      },
      render: (_args, value) => textResult(
        value.error ? `sandbox_exec 失败 (${value.error}): ${value.stderr || value.stdout}` : formatExecText(value),
      ),
    },
    async execute(args, exec) {
      const startedAt = Date.now()
      const taskId = String(task?.id ?? '')
      const callId = String(exec?.callId ?? '')
      if (!isProviderConfigured(provider)) {
        traceRecorder?.recordBridgeSpan({
          taskId,
          callId,
          actor: 'sandbox',
          kind: 'sandbox_bridge',
          name: 'sandbox_exec',
          status: 'error',
          errorCode: 'sandbox_unavailable',
          errorMessage: SANDBOX_UNAVAILABLE_MESSAGE,
          inputSummary: String(args.command ?? '').slice(0, 300),
          startedAt,
          endedAt: Date.now(),
        })
        return {
          ok: false,
          exitCode: 1,
          stdout: '',
          stderr: SANDBOX_UNAVAILABLE_MESSAGE,
          timedOut: false,
          durationMs: 0,
          network: Boolean(args.allow_network ?? false),
          workspaceKey: effectiveWorkspaceKey,
          error: 'sandbox_unavailable',
        }
      }
      try {
        if (args.cwd) {
          normalizeSandboxRelativePath(args.cwd, { allowRoot: true })
        }
        const res = await provider.exec(effectiveWorkspaceKey, {
          command: String(args.command ?? ''),
          timeoutMs: args.timeout_ms ?? DEFAULT_EXEC_TIMEOUT_MS,
          allowNetwork: Boolean(args.allow_network ?? false),
          cwd: args.cwd ?? null,
          env: args.env ?? {},
          signal: exec?.signal,
        })
        const out = {
          ok: Boolean(res.ok),
          exitCode: Math.trunc(Number(res.exitCode ?? (res.ok ? 0 : 1))),
          stdout: String(res.stdout ?? ''),
          stderr: String(res.stderr ?? ''),
          timedOut: Boolean(res.timedOut),
          durationMs: Math.max(0, Math.trunc(Number(res.durationMs ?? 0))),
          network: Boolean(res.network ?? args.allow_network ?? false),
          workspaceKey: String(res.workspaceKey ?? effectiveWorkspaceKey),
        }
        traceRecorder?.recordBridgeSpan({
          taskId,
          callId,
          actor: 'sandbox',
          kind: 'sandbox_bridge',
          name: 'sandbox_exec',
          status: out.ok ? 'ok' : 'error',
          errorCode: out.ok ? '' : (out.timedOut ? 'SANDBOX_TIMEOUT' : `EXIT_${out.exitCode}`),
          errorMessage: out.ok ? '' : (out.stderr || out.stdout || `exitCode=${out.exitCode}`).slice(0, 300),
          inputSummary: String(args.command ?? '').slice(0, 300),
          outputSummary: (out.stdout || out.stderr || '').slice(0, 300),
          evidence: {
            exitCode: out.exitCode,
            timedOut: out.timedOut,
            durationMs: out.durationMs,
            network: out.network,
            workspaceKey: out.workspaceKey,
          },
          startedAt,
          endedAt: Date.now(),
        })
        return out
      } catch (err) {
        const errorCode = resolveSandboxErrorCode(err, 'sandbox_exec_error')
        traceRecorder?.recordBridgeSpan({
          taskId,
          callId,
          actor: 'sandbox',
          kind: 'sandbox_bridge',
          name: 'sandbox_exec',
          status: 'error',
          errorCode,
          errorMessage: String(err?.message ?? err).slice(0, 300),
          inputSummary: String(args.command ?? '').slice(0, 300),
          evidence: { workspaceKey: effectiveWorkspaceKey },
          startedAt,
          endedAt: Date.now(),
        })
        return {
          ok: false,
          exitCode: 1,
          stdout: '',
          stderr: String(err?.message ?? err),
          timedOut: false,
          durationMs: 0,
          network: Boolean(args.allow_network ?? false),
          workspaceKey: effectiveWorkspaceKey,
          error: errorCode,
        }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'sandbox_read_file',
    description: '只读读取当前任务 /work 沙箱目录内的文本文件（严格禁止越界访问 /work 之外的路径）。',
    parameters: {
      path: {
        type: 'string',
        required: true,
        description: '相对于 /work 或以 /work/ 开头的路径',
      },
      offset_lines: {
        type: 'integer',
        description: '可选：起始行号（从 1 开始，默认 1）',
      },
      limit_lines: {
        type: 'integer',
        description: '可选：最多读取行数（默认 500，最大 2000）',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          path: { type: 'string', required: true },
          content: { type: 'string', required: true },
          totalLines: { type: 'integer', required: true },
          startLine: { type: 'integer', required: true },
          returnedLines: { type: 'integer', required: true },
          truncated: { type: 'boolean', required: true },
          bytes: { type: 'integer', required: true },
          workspaceKey: { type: 'string', required: true },
          error: { type: 'string' },
        },
      },
      render: (_args, value) => textResult(
        value.ok
          ? `[${value.path} | lines ${value.startLine}-${value.startLine + Math.max(0, value.returnedLines - 1)} of ${value.totalLines}]\n${value.content}`
          : `sandbox_read_file 失败 (${value.error || 'error'}): ${value.content}`,
      ),
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      if (!isProviderConfigured(provider)) {
        return {
          ok: false,
          path: String(args.path ?? ''),
          content: SANDBOX_UNAVAILABLE_MESSAGE,
          totalLines: 0,
          startLine: 1,
          returnedLines: 0,
          truncated: false,
          bytes: 0,
          workspaceKey: effectiveWorkspaceKey,
          error: 'sandbox_unavailable',
        }
      }
      try {
        const res = await provider.readFile(effectiveWorkspaceKey, String(args.path ?? ''), {
          offsetLines: args.offset_lines ?? 1,
          limitLines: args.limit_lines ?? 500,
          signal: exec?.signal,
        })
        if (!res.ok) {
          return {
            ok: false,
            path: String(res.path ?? args.path ?? ''),
            content: String(res.message ?? res.error ?? 'read failed'),
            totalLines: 0,
            startLine: 1,
            returnedLines: 0,
            truncated: false,
            bytes: 0,
            workspaceKey: effectiveWorkspaceKey,
            error: String(res.error ?? 'read_failed'),
          }
        }
        return {
          ok: true,
          path: res.path,
          content: res.content,
          totalLines: res.totalLines,
          startLine: res.startLine,
          returnedLines: res.returnedLines,
          truncated: Boolean(res.truncated),
          bytes: res.bytes,
          workspaceKey: effectiveWorkspaceKey,
        }
      } catch (err) {
        return {
          ok: false,
          path: String(args.path ?? ''),
          content: String(err?.message ?? err),
          totalLines: 0,
          startLine: 1,
          returnedLines: 0,
          truncated: false,
          bytes: 0,
          workspaceKey: effectiveWorkspaceKey,
          error: resolveSandboxErrorCode(err, 'read_failed'),
        }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'sandbox_write_file',
    description: '在当前任务 /work 沙箱目录内写入或追加文本文件（自动建父目录，严格禁止越界或符号链接逃逸）。',
    parameters: {
      path: {
        type: 'string',
        required: true,
        description: '相对于 /work 或以 /work/ 开头的路径',
      },
      content: {
        type: 'string',
        required: true,
        description: '要写入的 UTF-8 文本内容',
      },
      append: {
        type: 'boolean',
        description: '可选：是否追加写入（默认 false，覆盖写入）',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          path: { type: 'string', required: true },
          bytes: { type: 'integer', required: true },
          appended: { type: 'boolean', required: true },
          workspaceKey: { type: 'string', required: true },
          error: { type: 'string' },
          message: { type: 'string' },
        },
      },
      render: (_args, value) => textResult(
        value.ok
          ? `已${value.appended ? '追加' : '写入'} ${value.path}（${value.bytes} 字节）`
          : `sandbox_write_file 失败 (${value.error || 'error'}): ${value.message || ''}`,
      ),
    },
    async execute(args, exec) {
      if (!isProviderConfigured(provider)) {
        return {
          ok: false,
          path: String(args.path ?? ''),
          bytes: 0,
          appended: Boolean(args.append),
          workspaceKey: effectiveWorkspaceKey,
          error: 'sandbox_unavailable',
          message: SANDBOX_UNAVAILABLE_MESSAGE,
        }
      }
      try {
        const res = await provider.writeFile(
          effectiveWorkspaceKey,
          String(args.path ?? ''),
          String(args.content ?? ''),
          { append: Boolean(args.append), signal: exec?.signal },
        )
        if (!res.ok) {
          return {
            ok: false,
            path: String(res.path ?? args.path ?? ''),
            bytes: 0,
            appended: Boolean(args.append),
            workspaceKey: effectiveWorkspaceKey,
            error: String(res.error ?? 'write_failed'),
            message: String(res.message ?? 'write failed'),
          }
        }
        return {
          ok: true,
          path: res.path,
          bytes: res.bytes,
          appended: Boolean(res.appended),
          workspaceKey: effectiveWorkspaceKey,
        }
      } catch (err) {
        return {
          ok: false,
          path: String(args.path ?? ''),
          bytes: 0,
          appended: Boolean(args.append),
          workspaceKey: effectiveWorkspaceKey,
          error: resolveSandboxErrorCode(err, 'write_failed'),
          message: String(err?.message ?? err),
        }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'sandbox_list_files',
    description: '列出当前任务 /work 沙箱目录内的文件与子目录（严格限定在 /work 内）。',
    parameters: {
      path: {
        type: 'string',
        description: '可选：相对于 /work 的子目录路径（默认 /work）',
      },
      recursive: {
        type: 'boolean',
        description: '可选：是否递归列出子目录（默认 false）',
      },
      max_entries: {
        type: 'integer',
        description: '可选：最多返回条目数（默认 200，最大 1000）',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          path: { type: 'string', required: true },
          entries: {
            type: 'array',
            required: true,
            items: {
              type: 'object',
              additionalProperties: false,
              properties: {
                path: { type: 'string', required: true },
                name: { type: 'string', required: true },
                kind: { type: 'string', required: true },
                size: { type: 'integer', required: true },
              },
            },
          },
          truncated: { type: 'boolean', required: true },
          workspaceKey: { type: 'string', required: true },
          error: { type: 'string' },
          message: { type: 'string' },
        },
      },
      render: (_args, value) => {
        if (!value.ok) {
          return textResult(`sandbox_list_files 失败 (${value.error || 'error'}): ${value.message || ''}`)
        }
        if (value.entries.length === 0) {
          return textResult(`${value.path} 为空目录。`)
        }
        const lines = value.entries.map((e) => `${e.kind === 'dir' ? '[dir] ' : ''}${e.path}${e.kind === 'file' ? ` (${e.size} B)` : ''}`)
        if (value.truncated) lines.push('... (truncated)')
        return textResult(lines.join('\n'))
      },
    },
    isConcurrencySafe: () => true,
    async execute(args, exec) {
      if (!isProviderConfigured(provider)) {
        return {
          ok: false,
          path: String(args.path || '/work'),
          entries: [],
          truncated: false,
          workspaceKey: effectiveWorkspaceKey,
          error: 'sandbox_unavailable',
          message: SANDBOX_UNAVAILABLE_MESSAGE,
        }
      }
      try {
        const res = await provider.listFiles(effectiveWorkspaceKey, String(args.path ?? ''), {
          recursive: Boolean(args.recursive),
          maxEntries: args.max_entries ?? 200,
          signal: exec?.signal,
        })
        if (!res.ok) {
          return {
            ok: false,
            path: String(args.path || '/work'),
            entries: [],
            truncated: false,
            workspaceKey: effectiveWorkspaceKey,
            error: String(res.error ?? 'list_failed'),
            message: String(res.message ?? 'list failed'),
          }
        }
        return {
          ok: true,
          path: res.path,
          entries: res.entries,
          truncated: Boolean(res.truncated),
          workspaceKey: effectiveWorkspaceKey,
        }
      } catch (err) {
        return {
          ok: false,
          path: String(args.path || '/work'),
          entries: [],
          truncated: false,
          workspaceKey: effectiveWorkspaceKey,
          error: resolveSandboxErrorCode(err, 'list_failed'),
          message: String(err?.message ?? err),
        }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'sandbox_export_file',
    description: '将 /work 中生成的文件导出到手机 Download/Walnut/ 目录，供用户直接查看、打开或分享（单文件 ≤ 100 MB）。',
    parameters: {
      path: {
        type: 'string',
        required: true,
        description: '相对于 /work 或以 /work/ 开头的待导出文件路径',
      },
      name: {
        type: 'string',
        description: '可选：导出后的纯文件名（不含斜杠，默认沿用原文件名）',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          savedAs: { type: 'string', required: true },
          name: { type: 'string', required: true },
          size: { type: 'integer', required: true },
          uri: { type: 'string', required: true },
          sha256: { type: 'string', required: true },
          workspaceKey: { type: 'string', required: true },
          error: { type: 'string' },
          message: { type: 'string' },
        },
      },
      render: (_args, value) => textResult(
        value.ok
          ? `已导出到 ${value.savedAs}（${value.size} 字节${value.uri ? `，uri=${value.uri}` : ''}，sha256=${value.sha256.slice(0, 12)}…）`
          : `sandbox_export_file 失败 (${value.error || 'error'}): ${value.message || ''}`,
      ),
    },
    async execute(args, exec) {
      if (!isProviderConfigured(provider)) {
        return {
          ok: false,
          savedAs: '',
          name: '',
          size: 0,
          uri: '',
          sha256: '',
          workspaceKey: effectiveWorkspaceKey,
          error: 'sandbox_unavailable',
          message: SANDBOX_UNAVAILABLE_MESSAGE,
        }
      }
      try {
        const cleanRel = normalizeSandboxRelativePath(String(args.path ?? ''), { allowRoot: false })
        const res = await provider.exportFile(effectiveWorkspaceKey, cleanRel, {
          name: args.name ?? null,
          signal: exec?.signal,
        })
        const out = {
          ok: Boolean(res.ok !== false),
          savedAs: String(res.savedAs ?? `Download/Walnut/${res.name ?? ''}`),
          name: String(res.name ?? ''),
          size: Math.max(0, Math.trunc(Number(res.size ?? 0))),
          uri: String(res.uri ?? ''),
          sha256: String(res.sha256 ?? ''),
          workspaceKey: String(res.workspaceKey ?? effectiveWorkspaceKey),
        }
        if (out.ok && out.uri && typeof onExportFile === 'function') {
          try {
            onExportFile({ ...out, path: cleanRel })
          } catch {
            // Ignore export tracking callback errors
          }
        }
        return out
      } catch (err) {
        return {
          ok: false,
          savedAs: '',
          name: '',
          size: 0,
          uri: '',
          sha256: '',
          workspaceKey: effectiveWorkspaceKey,
          error: resolveSandboxErrorCode(err, 'export_failed'),
          message: String(err?.message ?? err),
        }
      }
    },
  }))

  registerOnce(defineTool({
    name: 'sandbox_status',
    description: '查看当前 Linux 沙箱运行环境状态（宿主类型 android-mika-linux、Alpine 版本、Python/Node 可用性与工作区占用）。',
    parameters: {},
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean', required: true },
          kind: { type: 'string', required: true },
          state: { type: 'string', required: true },
          ready: { type: 'boolean', required: true },
          workspaceKey: { type: 'string', required: true },
          text: { type: 'string', required: true },
          error: { type: 'string' },
        },
      },
      render: (_args, value) => textResult(value.text),
    },
    isConcurrencySafe: () => true,
    async execute(_args, exec) {
      if (!isProviderConfigured(provider)) {
        return {
          ok: false,
          kind: String(provider.kind ?? 'unknown'),
          state: 'unavailable',
          ready: false,
          workspaceKey: effectiveWorkspaceKey,
          text: `查询沙箱状态失败 (sandbox_unavailable)：${SANDBOX_UNAVAILABLE_MESSAGE}`,
          error: 'sandbox_unavailable',
        }
      }
      try {
        const st = await provider.status({ signal: exec?.signal })
        const summary = {
          kind: st.kind ?? provider.kind ?? 'unknown',
          state: st.state ?? (st.ready ? 'ready' : 'unknown'),
          ready: Boolean(st.ready),
          alpineVersion: st.alpineVersion ?? null,
          runtimeVersion: st.runtimeVersion ?? null,
          defaultNetwork: Boolean(st.defaultNetwork ?? false),
          tools: st.tools ?? {},
          workspaceKey: effectiveWorkspaceKey,
          ...(st.runtimeBytes !== undefined ? { runtimeBytes: st.runtimeBytes } : {}),
          ...(st.workspacesTotalBytes !== undefined ? { workspacesTotalBytes: st.workspacesTotalBytes } : {}),
          ...(st.freeBytes !== undefined ? { freeBytes: st.freeBytes } : {}),
          ...(st.reason ? { reason: st.reason } : {}),
        }
        return {
          ok: true,
          kind: String(summary.kind),
          state: String(summary.state),
          ready: summary.ready,
          workspaceKey: effectiveWorkspaceKey,
          text: JSON.stringify(summary),
        }
      } catch (err) {
        const errorCode = resolveSandboxErrorCode(err, 'sandbox_unavailable')
        return {
          ok: false,
          kind: String(provider.kind ?? 'unknown'),
          state: errorCode === 'sandbox_unavailable' ? 'unavailable' : 'error',
          ready: false,
          workspaceKey: effectiveWorkspaceKey,
          text: `查询沙箱状态失败 (${errorCode})：${err?.message ?? err}`,
          error: errorCode,
        }
      }
    },
  }))

  if (includePrompt && agentCtx.systemPrompt) {
    agentCtx.systemPrompt.section({
      name: 'walnut:sandbox-rules',
      order: 120,
      interpolate: false,
      text: `${WORKER_SANDBOX_PROMPT}\n- 当前任务工作区标识：\`${effectiveWorkspaceKey}\`（沙箱内挂载路径：\`/work\`）。`,
    })
  }
  return true
}
