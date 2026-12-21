import { existsSync, readFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = dirname(fileURLToPath(import.meta.url))
const DEFAULT_CATALOG_PATH = join(__dirname, 'default-catalog.json')

const APP_ID_PATTERN = /^[a-z][a-z0-9-]{0,31}$/

function normalizeHost(rawHost) {
  return String(rawHost ?? '').trim().toLowerCase().replace(/\.+$/, '')
}

function matchesHostPattern(host, pattern) {
  const cleanHost = normalizeHost(host)
  const cleanPattern = normalizeHost(pattern)
  if (!cleanHost || !cleanPattern || cleanPattern === '*') return false
  if (cleanPattern.startsWith('*.')) {
    const suffix = cleanPattern.slice(2)
    return cleanHost.endsWith(`.${suffix}`) && cleanHost.length > suffix.length + 1
  }
  return cleanHost === cleanPattern
}

function loadJsonFile(filePath) {
  const raw = readFileSync(filePath, 'utf8')
  const parsed = JSON.parse(raw)
  if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.apps)) {
    throw new Error(`Invalid connector catalog at ${filePath}`)
  }
  return parsed
}

export class ConnectorCatalog {
  /**
   * @param {{ dataDir?: string, catalog?: object, allowLoopbackAuthForTests?: boolean }} [options]
   */
  constructor(options = {}) {
    this.dataDir = options.dataDir ? resolve(options.dataDir) : null
    this.allowLoopbackAuthForTests = Boolean(options.allowLoopbackAuthForTests)
    /** @type {Map<string, any>} */
    this.apps = new Map()
    /** @type {Map<string, string>} */
    this.aliasMap = new Map()
    /** @type {Record<string, string[]>} */
    this.revokedVersions = {}
    this.schemaVersion = 1

    const initial = options.catalog ?? loadJsonFile(DEFAULT_CATALOG_PATH)
    this.#applyCatalog(initial)

    if (!options.catalog && this.dataDir) {
      const overridePath = join(this.dataDir, 'connectors', 'catalog.json')
      if (existsSync(overridePath)) {
        try {
          const override = loadJsonFile(overridePath)
          this.#applyCatalog(override)
        } catch {
          // 保留内置默认清单，避免损坏的本地覆盖文件阻断启动
        }
      }
    }
  }

  #applyCatalog(doc) {
    this.schemaVersion = Number(doc.schemaVersion ?? 1)
    this.revokedVersions = doc.revokedVersions && typeof doc.revokedVersions === 'object'
      ? { ...doc.revokedVersions }
      : {}
    this.apps.clear()
    this.aliasMap.clear()

    for (const app of doc.apps ?? []) {
      const id = String(app?.id ?? '').trim().toLowerCase()
      if (!APP_ID_PATTERN.test(id)) continue
      const normalized = { ...app, id }
      this.apps.set(id, normalized)
      this.aliasMap.set(id, id)
      for (const alias of app.aliases ?? []) {
        const key = String(alias ?? '').trim().toLowerCase()
        if (key) this.aliasMap.set(key, id)
      }
      if (app.displayName && typeof app.displayName === 'object') {
        for (const label of Object.values(app.displayName)) {
          const key = String(label ?? '').trim().toLowerCase()
          if (key) this.aliasMap.set(key, id)
        }
      }
    }
  }

  get(appId) {
    const key = String(appId ?? '').trim().toLowerCase()
    const resolved = this.aliasMap.get(key) ?? key
    return this.apps.get(resolved) ?? null
  }

  resolveByName(text) {
    const clean = String(text ?? '').trim().toLowerCase()
    if (!clean) return null
    const exact = this.aliasMap.get(clean)
    if (exact) return this.apps.get(exact) ?? null
    for (const [alias, id] of this.aliasMap.entries()) {
      if (alias.length >= 2 && clean.includes(alias)) {
        return this.apps.get(id) ?? null
      }
    }
    return null
  }

  list() {
    return [...this.apps.values()]
  }

  displayName(appOrId, locale = 'zh') {
    const app = typeof appOrId === 'string' ? this.get(appOrId) : appOrId
    if (!app) return String(appOrId ?? '')
    const map = app.displayName
    if (typeof map === 'string') return map
    return map?.[locale] ?? map?.zh ?? map?.en ?? app.id
  }

  isVersionRevoked(appId, version) {
    const list = this.revokedVersions?.[appId]
    return Array.isArray(list) && list.includes(String(version ?? ''))
  }

  /**
   * 强校验授权链接，防止恶意内容注入钓鱼链接：
   * 仅放行 https: 且主机在清单 allowedAuthHosts 白名单内（测试模式允许显式白名单的 127.0.0.1）。
   */
  isAuthUrlAllowed(appId, rawUrl) {
    const app = this.get(appId)
    if (!app) return false
    let parsed
    try {
      parsed = new URL(String(rawUrl ?? ''))
    } catch {
      return false
    }
    if (parsed.username || parsed.password) return false
    const allowedHosts = [
      ...(app.mcp?.oauth?.allowedAuthHosts ?? []),
      ...(app.cli?.auth?.allowedAuthHosts ?? []),
      ...(app.setup?.allowedHosts ?? []),
    ]
    if (allowedHosts.length === 0) return false
    const isHttps = parsed.protocol === 'https:'
    const isAllowedTestLoopback = this.allowLoopbackAuthForTests
      && parsed.protocol === 'http:'
      && (parsed.hostname === '127.0.0.1' || parsed.hostname === 'localhost')
    if (!isHttps && !isAllowedTestLoopback) return false
    return allowedHosts.some((pattern) => matchesHostPattern(parsed.hostname, pattern))
  }

  formatIndexPrompt() {
    const lines = [
      '可按需装配的外部应用（已配好 MCP 连接器的优先调用 `app_prepare` 装配后使用；沙箱里已装好的命令行工具直接调用 `sandbox_exec` 运行，需要联网时传 `allow_network: true`；两者都没有或都用不了才回落手机控制）：',
    ]
    for (const app of this.apps.values()) {
      const name = this.displayName(app, 'zh')
      const summary = app.summary?.zh ?? app.summary?.en ?? ''
      lines.push(`- ${app.id} (${name}): ${summary}`)
    }
    lines.push('（清单外纯手机应用如微信、同花顺、东方证券等直接按手机控制规则处理，不要调用 `app_prepare`。）')
    lines.push('（若某个应用的连接必须由用户本人去外部控制台配置（例如创建 OAuth 客户端），先调用 `app_request_user_step` 在聊天里出卡并给出跳转链接；用户回复后先复查是否已配好，确认完成再调用 `app_confirm_user_step` 关掉卡片并继续任务。）')
    return lines.join('\n')
  }
}
