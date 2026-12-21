import { createCipheriv, createDecipheriv, randomBytes } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { CredentialProvider, parseCredentialKey } from '@deepseek-ai/dsh-credentials'

const VAULT_VERSION = 1

function maskSecret(value) {
  const str = String(value ?? '')
  if (str.length <= 4) return '****'
  if (str.length <= 10) return `${str.slice(0, 2)}****${str.slice(-2)}`
  return `${str.slice(0, 4)}****${str.slice(-4)}`
}

function emptyVaultData() {
  return { version: VAULT_VERSION, refs: {}, records: {} }
}

function cloneJson(value) {
  return value === undefined ? undefined : JSON.parse(JSON.stringify(value))
}

function encryptWithLocalKey(plaintext, keyBuf) {
  const iv = randomBytes(12)
  const cipher = createCipheriv('aes-256-gcm', keyBuf, iv)
  const encrypted = Buffer.concat([cipher.update(plaintext, 'utf8'), cipher.final()])
  const tag = cipher.getAuthTag()
  return {
    version: VAULT_VERSION,
    iv: iv.toString('base64'),
    ciphertext: encrypted.toString('base64'),
    tag: tag.toString('base64'),
  }
}

function decryptWithLocalKey(bundle, keyBuf) {
  const iv = Buffer.from(String(bundle.iv ?? ''), 'base64')
  const ciphertext = Buffer.from(String(bundle.ciphertext ?? ''), 'base64')
  const tag = Buffer.from(String(bundle.tag ?? ''), 'base64')
  const decipher = createDecipheriv('aes-256-gcm', keyBuf, iv)
  decipher.setAuthTag(tag)
  return Buffer.concat([decipher.update(ciphertext), decipher.final()]).toString('utf8')
}

/**
 * 核桃 Agent（Walnut Agent）本地加密凭据提供方（实现 DSH `ctx.credentials`）：
 * - Reference 一侧（如 DEEPSEEK_API_KEY）：优先读本地加密库，未存时自动回退 `process.env`，绝不破坏现有聊天与搜索；
 * - Record 一侧（如 `mcp-client/canva`）：原样透传 `GrantRecord.payload`（保留 DSH MCP OAuth 的 Zod 结构）；
 * - 写操作走串行队列，落盘提交后严格调用 `this.notifyUpdated` / `this.notifyRecordUpdated`；
 * - 生产环境通过 Android PhoneBridgeServer 调用不可导出 Keystore 密钥加解密；无可用密钥后端时对持久化写 fail-closed。
 */
export class WalnutCredentialProvider extends CredentialProvider {
  constructor(ctx, config = {}) {
    super(ctx)
    this.dataDir = config.dataDir ? resolve(config.dataDir) : null
    this.vaultPath = config.vaultPath
      ? resolve(config.vaultPath)
      : (this.dataDir ? join(this.dataDir, 'connectors', 'vault.enc.json') : null)
    this.phoneBridge = config.phoneBridge ?? null
    this.memoryOnly = Boolean(config.memoryOnly || !this.vaultPath)
    this.localKey = config.localKey
      ? (Buffer.isBuffer(config.localKey) ? config.localKey : Buffer.from(String(config.localKey), 'hex'))
      : null
    this.envSource = config.env ?? process.env

    if (this.localKey && this.localKey.length !== 32) {
      throw new Error('WalnutCredentialProvider localKey must be 32 bytes (AES-256)')
    }

    /** @type {{ version: number, refs: Record<string, string>, records: Record<string, any> } | null} */
    this.cache = this.memoryOnly ? emptyVaultData() : null
    this.queue = Promise.resolve()
  }

  _canUseAndroidVault() {
    return Boolean(
      this.phoneBridge
      && typeof this.phoneBridge.isConfigured === 'function'
      && this.phoneBridge.isConfigured()
      && typeof this.phoneBridge.vaultEncrypt === 'function'
      && typeof this.phoneBridge.vaultDecrypt === 'function',
    )
  }

  _assertCryptoAvailable() {
    if (this.memoryOnly) return
    if (this._canUseAndroidVault() || this.localKey) return
    throw new Error('WalnutCredentialProvider: no Keystore bridge or local AES-256 key configured (fail-closed)')
  }

  _enqueue(work) {
    const run = this.queue.then(work, work)
    this.queue = run.then(() => undefined, () => undefined)
    return run
  }

  async _loadData() {
    if (this.cache) return this.cache
    if (this.memoryOnly || !this.vaultPath) {
      this.cache = emptyVaultData()
      return this.cache
    }
    if (!existsSync(this.vaultPath)) {
      this.cache = emptyVaultData()
      return this.cache
    }
    this._assertCryptoAvailable()
    const raw = readFileSync(this.vaultPath, 'utf8')
    const bundle = JSON.parse(raw)
    const plaintext = this._canUseAndroidVault()
      ? await this.phoneBridge.vaultDecrypt(bundle)
      : decryptWithLocalKey(bundle, this.localKey)
    const parsed = JSON.parse(plaintext)
    this.cache = {
      version: VAULT_VERSION,
      refs: parsed?.refs && typeof parsed.refs === 'object' ? { ...parsed.refs } : {},
      records: parsed?.records && typeof parsed.records === 'object' ? { ...parsed.records } : {},
    }
    return this.cache
  }

  async _saveData(data) {
    this.cache = data
    if (this.memoryOnly || !this.vaultPath) return
    this._assertCryptoAvailable()
    const plaintext = JSON.stringify(data)
    const bundle = this._canUseAndroidVault()
      ? await this.phoneBridge.vaultEncrypt(plaintext)
      : encryptWithLocalKey(plaintext, this.localKey)
    mkdirSync(dirname(this.vaultPath), { recursive: true })
    const tmpPath = `${this.vaultPath}.tmp-${process.pid}-${Date.now()}`
    writeFileSync(tmpPath, JSON.stringify(bundle, null, 2), { mode: 0o600 })
    renameSync(tmpPath, this.vaultPath)
  }

  _isWritable() {
    return this.memoryOnly || this._canUseAndroidVault() || Boolean(this.localKey)
  }

  async resolve(ref) {
    const data = await this._enqueue(() => this._loadData())
    const stored = data.refs[ref]
    if (typeof stored === 'string' && stored.length > 0) {
      return { value: stored, source: 'vault' }
    }
    const envVal = this.envSource?.[ref]
    if (typeof envVal === 'string' && envVal.length > 0) {
      return { value: envVal, source: 'env' }
    }
    return undefined
  }

  async describe(ref) {
    const resolved = await this.resolve(ref)
    if (!resolved) {
      return {
        configured: false,
        writable: this._isWritable(),
      }
    }
    return {
      configured: true,
      source: resolved.source,
      writable: this._isWritable(),
      masked: maskSecret(resolved.value),
    }
  }

  async set(ref, value) {
    const str = String(value ?? '')
    if (!str) {
      throw new Error(`Credential value for "${ref}" must be non-empty; use unset() instead`)
    }
    await this._enqueue(async () => {
      const data = await this._loadData()
      const next = {
        ...data,
        refs: { ...data.refs, [ref]: str },
      }
      await this._saveData(next)
    })
    this.notifyUpdated(ref)
  }

  async unset(ref) {
    let changed = false
    await this._enqueue(async () => {
      const data = await this._loadData()
      if (!(ref in data.refs)) return
      const nextRefs = { ...data.refs }
      delete nextRefs[ref]
      await this._saveData({ ...data, refs: nextRefs })
      changed = true
    })
    if (changed) {
      this.notifyUpdated(ref)
    }
  }

  async readRecord(key) {
    const data = await this._enqueue(() => this._loadData())
    const record = data.records[key]
    return record === undefined ? undefined : cloneJson(record)
  }

  async describeRecord(key) {
    const record = await this.readRecord(key)
    if (!record) {
      return {
        configured: false,
        writable: this._isWritable(),
      }
    }
    return {
      configured: true,
      kind: record.kind,
      writable: this._isWritable(),
    }
  }

  async listRecords() {
    const data = await this._enqueue(() => this._loadData())
    const entries = []
    for (const [rawKey, record] of Object.entries(data.records)) {
      if (!record || typeof record !== 'object' || !record.kind) continue
      try {
        entries.push({
          key: parseCredentialKey(rawKey),
          kind: record.kind,
        })
      } catch {
        // 忽略无效键
      }
    }
    return entries
  }

  async modifyRecord(key, mutate) {
    let written = false
    let finalRecord
    await this._enqueue(async () => {
      const data = await this._loadData()
      const current = data.records[key] === undefined ? undefined : cloneJson(data.records[key])
      const replacement = await mutate(current)
      if (replacement === undefined) {
        finalRecord = current
        return
      }
      const cloned = cloneJson(replacement)
      const next = {
        ...data,
        records: { ...data.records, [key]: cloned },
      }
      await this._saveData(next)
      finalRecord = cloneJson(cloned)
      written = true
    })
    if (written) {
      this.notifyRecordUpdated(key)
    }
    return finalRecord
  }

  async deleteRecord(key) {
    let removed = false
    await this._enqueue(async () => {
      const data = await this._loadData()
      if (!(key in data.records)) return
      const nextRecords = { ...data.records }
      delete nextRecords[key]
      await this._saveData({ ...data, records: nextRecords })
      removed = true
    })
    if (removed) {
      this.notifyRecordUpdated(key)
    }
  }
}

export const name = 'walnut-credentials-store'

export function apply(ctx, config) {
  return new WalnutCredentialProvider(ctx, config)
}
