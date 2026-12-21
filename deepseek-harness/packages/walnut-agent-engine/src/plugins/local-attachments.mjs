/**
 * Zero-native-dependency DSH 0.3.x AttachmentStore for Walnut (`ctx.attachments`).
 *
 * Runs identically on macOS and Android arm64 Node (no `sharp`, no `link(2)` hardlinks
 * that Android untrusted_app SELinux rejects). Persists content-addressed images and
 * verbatim files under `<dataDir>/attachments/v1/{images,files}/`.
 */

import { Buffer } from 'node:buffer'
import { createHash, randomUUID } from 'node:crypto'
import { constants, createReadStream } from 'node:fs'
import { mkdir, open, readFile, rename, stat, unlink } from 'node:fs/promises'
import { dirname, join, resolve } from 'node:path'
import {
  AttachmentError,
  AttachmentId,
  AttachmentStore,
  ImageVariantId,
} from '@deepseek-ai/dsh-attachment'

export const DEFAULT_MAX_IMAGE_BYTES = 50 * 1024 * 1024
export const DEFAULT_MAX_IMAGES_PER_MESSAGE = 20
export const DEFAULT_MAX_MESSAGE_IMAGE_BYTES = 200 * 1024 * 1024
export const DEFAULT_MAX_IMAGE_PIXELS = 64_000_000
export const DEFAULT_MAX_IMAGE_DIMENSION = 65_535
export const SUPPORTED_IMAGE_MEDIA_TYPES = Object.freeze([
  'image/png',
  'image/jpeg',
  'image/webp',
  'image/gif',
])

const SHA256_ID_PATTERN = /^sha256:([a-f0-9]{64})$/
const WINDOWS_DEVICE_NAME = /^(?:con|prn|aux|nul|com[1-9]|lpt[1-9])$/iu
const REQUEST_IMAGE_TRANSFORM_VERSION = 'walnut-passthrough-v1'

function sha256Hex(data) {
  return createHash('sha256').update(data).digest('hex')
}

async function digestFileHex(path) {
  const hash = createHash('sha256')
  for await (const chunk of createReadStream(path)) {
    hash.update(chunk)
  }
  return hash.digest('hex')
}

function toUint8Array(data) {
  if (data instanceof Uint8Array) {
    return new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
  }
  throw new AttachmentError('Attachment data must be a Uint8Array.', 'INVALID_IMAGE')
}

function sanitizeImageDisplayName(value) {
  if (value === undefined || value === null) return undefined
  const str = String(value)
  const leaf = str.slice(Math.max(str.lastIndexOf('/'), str.lastIndexOf('\\')) + 1)
  const clean = leaf.replace(/[\u0000-\u001f\u007f]/g, '').trim().slice(0, 255)
  return clean === '' ? undefined : clean
}

function isWindowsDeviceName(name) {
  const dot = name.indexOf('.')
  const stem = (dot < 0 ? name : name.slice(0, dot)).replace(/[. ]+$/u, '')
  return WINDOWS_DEVICE_NAME.test(stem)
}

function utf8Prefix(value, maxBytes) {
  let bytes = 0
  let prefix = ''
  for (const ch of Buffer.from(value).toString('utf8')) {
    const chBytes = Buffer.byteLength(ch)
    if (bytes + chBytes > maxBytes) break
    prefix += ch
    bytes += chBytes
  }
  return prefix
}

export function sanitizeFileLeafName(value) {
  if (value === undefined || value === null) return 'file'
  const str = String(value)
  const leaf = str.slice(Math.max(str.lastIndexOf('/'), str.lastIndexOf('\\')) + 1)
  let clean = leaf
    .replace(/[\u0000-\u001f\u007f]/g, '')
    .replace(/[<>:"|?*]/g, '_')
    .trim()
    .replace(/[. ]+$/u, '')
  if (isWindowsDeviceName(clean)) clean = `_${clean}`
  clean = utf8Prefix(clean, 255).replace(/[. ]+$/u, '')
  return clean === '' || clean === '.' || clean === '..' ? 'file' : clean
}

function ensureImageRefId(ref) {
  const match = SHA256_ID_PATTERN.exec(String(ref?.attachmentId ?? ''))
  if (!match?.[1]) {
    throw new AttachmentError('Attachment reference is invalid.', 'INVALID_ATTACHMENT_REF')
  }
  return match[1]
}

function ensureFileRefId(ref) {
  const match = SHA256_ID_PATTERN.exec(String(ref?.attachmentId ?? ''))
  if (!match?.[1] || typeof ref?.name !== 'string' || ref.name !== sanitizeFileLeafName(ref.name)) {
    throw new AttachmentError('File attachment reference is invalid.', 'INVALID_ATTACHMENT_REF')
  }
  return match[1]
}

function readUInt16BE(bytes, offset) {
  return (bytes[offset] << 8) | bytes[offset + 1]
}

function readUInt16LE(bytes, offset) {
  return bytes[offset] | (bytes[offset + 1] << 8)
}

function readUInt24LE(bytes, offset) {
  return bytes[offset] | (bytes[offset + 1] << 8) | (bytes[offset + 2] << 16)
}

function readUInt32BE(bytes, offset) {
  return (
    ((bytes[offset] << 24) >>> 0)
    + (bytes[offset + 1] << 16)
    + (bytes[offset + 2] << 8)
    + bytes[offset + 3]
  )
}

function readUInt32LE(bytes, offset) {
  return (
    bytes[offset]
    + (bytes[offset + 1] << 8)
    + (bytes[offset + 2] << 16)
    + ((bytes[offset + 3] << 24) >>> 0)
  )
}

function asciiAt(bytes, offset, length) {
  let out = ''
  for (let i = 0; i < length; i++) {
    out += String.fromCharCode(bytes[offset + i])
  }
  return out
}

function isJpegSofMarker(marker) {
  return (
    (marker >= 0xc0 && marker <= 0xc3)
    || (marker >= 0xc5 && marker <= 0xc7)
    || (marker >= 0xc9 && marker <= 0xcb)
    || (marker >= 0xcd && marker <= 0xcf)
  )
}

function pngHasTrnsChunk(bytes) {
  let pos = 8
  while (pos + 8 <= bytes.byteLength) {
    const chunkLen = readUInt32BE(bytes, pos)
    const chunkType = asciiAt(bytes, pos + 4, 4)
    if (chunkType === 'tRNS') return true
    if (chunkType === 'IDAT' || chunkType === 'IEND') return false
    const next = pos + 12 + chunkLen
    if (next <= pos || next > bytes.byteLength) return false
    pos = next
  }
  return false
}

/**
 * Pure-JS raster image header probe (PNG / JPEG / GIF / WebP).
 * Parses true pixel dimensions from IHDR / SOF / GIF / VP8 / VP8L / VP8X headers,
 * falling back cleanly (`hasDimensions: false`) when a valid container omits frame dimensions.
 */
export function inspectImageHeader(bytes) {
  if (!(bytes instanceof Uint8Array) || bytes.byteLength < 4) return null

  // PNG: 89 50 4E 47 0D 0A 1A 0A
  if (
    bytes.byteLength >= 8
    && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47
    && bytes[4] === 0x0d && bytes[5] === 0x0a && bytes[6] === 0x1a && bytes[7] === 0x0a
  ) {
    if (bytes.byteLength >= 26 && asciiAt(bytes, 12, 4) === 'IHDR') {
      const width = readUInt32BE(bytes, 16)
      const height = readUInt32BE(bytes, 20)
      const colorType = bytes[25]
      const hasAlpha = colorType === 4 || colorType === 6 || (colorType === 3 && pngHasTrnsChunk(bytes))
      if (width > 0 && height > 0) {
        return { mediaType: 'image/png', width, height, hasAlpha, hasDimensions: true }
      }
    }
    return { mediaType: 'image/png', width: null, height: null, hasAlpha: false, hasDimensions: false }
  }

  // GIF: GIF87a or GIF89a
  if (bytes.byteLength >= 10) {
    const sig = asciiAt(bytes, 0, 6)
    if (sig === 'GIF87a' || sig === 'GIF89a') {
      const width = readUInt16LE(bytes, 6)
      const height = readUInt16LE(bytes, 8)
      if (width > 0 && height > 0) {
        return { mediaType: 'image/gif', width, height, hasAlpha: true, hasDimensions: true }
      }
      return { mediaType: 'image/gif', width: null, height: null, hasAlpha: true, hasDimensions: false }
    }
  }

  // WebP: RIFF....WEBP
  if (
    bytes.byteLength >= 16
    && asciiAt(bytes, 0, 4) === 'RIFF'
    && asciiAt(bytes, 8, 4) === 'WEBP'
  ) {
    const chunk = asciiAt(bytes, 12, 4)
    if (chunk === 'VP8 ' && bytes.byteLength >= 30) {
      if (bytes[23] === 0x9d && bytes[24] === 0x01 && bytes[25] === 0x2a) {
        const width = readUInt16LE(bytes, 26) & 0x3fff
        const height = readUInt16LE(bytes, 28) & 0x3fff
        if (width > 0 && height > 0) {
          return { mediaType: 'image/webp', width, height, hasAlpha: false, hasDimensions: true }
        }
      }
    } else if (chunk === 'VP8L' && bytes.byteLength >= 25 && bytes[20] === 0x2f) {
      const bits = readUInt32LE(bytes, 21)
      const width = (bits & 0x3fff) + 1
      const height = ((bits >>> 14) & 0x3fff) + 1
      const hasAlpha = ((bits >>> 28) & 1) === 1
      if (width > 0 && height > 0) {
        return { mediaType: 'image/webp', width, height, hasAlpha, hasDimensions: true }
      }
    } else if (chunk === 'VP8X' && bytes.byteLength >= 30) {
      const flags = bytes[20]
      const hasAlpha = (flags & 0x10) !== 0
      const width = readUInt24LE(bytes, 24) + 1
      const height = readUInt24LE(bytes, 27) + 1
      if (width > 0 && height > 0) {
        return { mediaType: 'image/webp', width, height, hasAlpha, hasDimensions: true }
      }
    }
    return { mediaType: 'image/webp', width: null, height: null, hasAlpha: false, hasDimensions: false }
  }

  // JPEG: FF D8
  if (bytes[0] === 0xff && bytes[1] === 0xd8) {
    let pos = 2
    while (pos < bytes.byteLength) {
      // Find next 0xFF marker prefix
      while (pos < bytes.byteLength && bytes[pos] !== 0xff) pos++
      if (pos >= bytes.byteLength) break
      while (pos < bytes.byteLength && bytes[pos] === 0xff) pos++
      if (pos >= bytes.byteLength) break
      const marker = bytes[pos++]
      // Standalone markers without length
      if (marker === 0x00 || marker === 0x01 || (marker >= 0xd0 && marker <= 0xd8)) continue
      // EOI or SOS (scan payload begins)
      if (marker === 0xd9 || marker === 0xda) break
      if (pos + 2 > bytes.byteLength) break
      const segLen = readUInt16BE(bytes, pos)
      if (segLen < 2 || pos + segLen > bytes.byteLength) break
      if (isJpegSofMarker(marker) && segLen >= 7) {
        const height = readUInt16BE(bytes, pos + 3)
        const width = readUInt16BE(bytes, pos + 5)
        if (width > 0 && height > 0) {
          return { mediaType: 'image/jpeg', width, height, hasAlpha: false, hasDimensions: true }
        }
      }
      pos += segLen
    }
    return { mediaType: 'image/jpeg', width: null, height: null, hasAlpha: false, hasDimensions: false }
  }

  return null
}

function checkedPositiveInt(value, label) {
  if (!Number.isSafeInteger(value) || value <= 0) {
    throw new AttachmentError(`${label} must be a positive integer.`, 'INVALID_ATTACHMENT_REF')
  }
  return value
}

function validateRequestTarget(target) {
  if (!target || typeof target !== 'object') {
    throw new AttachmentError('Image request target is invalid.', 'INVALID_ATTACHMENT_REF')
  }
  checkedPositiveInt(target.width, 'Image request width')
  checkedPositiveInt(target.height, 'Image request height')
  checkedPositiveInt(target.maxImageBytes, 'Image request maxImageBytes')
  checkedPositiveInt(target.imageTargetBytes, 'Image request imageTargetBytes')
  if (target.imageTargetBytes > target.maxImageBytes) {
    throw new AttachmentError('Image request imageTargetBytes must not exceed maxImageBytes.', 'INVALID_ATTACHMENT_REF')
  }
}

async function removeQuietly(path) {
  await unlink(path).catch((err) => {
    if (err?.code !== 'ENOENT') throw err
  })
}

async function publishAtomicBytes(root, targetPath, data, expectedSha256) {
  const stagingDir = join(root, 'tmp')
  const targetDir = dirname(targetPath)
  await mkdir(stagingDir, { recursive: true, mode: 0o700 })
  await mkdir(targetDir, { recursive: true, mode: 0o700 })

  // Fast content-addressed deduplication check
  try {
    const existingStat = await stat(targetPath)
    if (existingStat.isFile()) {
      const existingDigest = await digestFileHex(targetPath)
      if (existingDigest === expectedSha256 && existingStat.size === data.byteLength) {
        return
      }
      throw new AttachmentError('Stored attachment failed integrity verification.', 'ATTACHMENT_CORRUPT')
    }
  } catch (err) {
    if (err instanceof AttachmentError) throw err
    if (err?.code !== 'ENOENT') {
      throw new AttachmentError('Unable to inspect attachment storage.', 'ATTACHMENT_WRITE_FAILED', { cause: err })
    }
  }

  const tmpPath = join(stagingDir, `${expectedSha256.slice(0, 16)}-${randomUUID()}.tmp`)
  let handle
  try {
    handle = await open(tmpPath, constants.O_CREAT | constants.O_EXCL | constants.O_WRONLY, 0o600)
    await handle.writeFile(data)
    await handle.sync()
    await handle.close()
    handle = undefined
    await rename(tmpPath, targetPath)
  } catch (err) {
    if (handle !== undefined) await handle.close().catch(() => {})
    await removeQuietly(tmpPath).catch(() => {})
    if (err instanceof AttachmentError) throw err
    throw new AttachmentError('Unable to persist attachment.', 'ATTACHMENT_WRITE_FAILED', { cause: err })
  }
}

async function publishAtomicStream(root, dataIterable, targetFor, signal) {
  signal?.throwIfAborted()
  const stagingDir = join(root, 'tmp')
  await mkdir(stagingDir, { recursive: true, mode: 0o700 })
  const tmpPath = join(stagingDir, `stream-${randomUUID()}.tmp`)

  let handle
  let sha256
  let bytes = 0
  try {
    handle = await open(tmpPath, constants.O_CREAT | constants.O_EXCL | constants.O_WRONLY, 0o600)
    const hash = createHash('sha256')
    for await (const chunk of dataIterable) {
      signal?.throwIfAborted()
      const view = toUint8Array(chunk)
      if (view.byteLength > 0) {
        await handle.writeFile(view)
        hash.update(view)
        bytes += view.byteLength
      }
    }
    signal?.throwIfAborted()
    await handle.sync()
    await handle.close()
    handle = undefined
    sha256 = hash.digest('hex')

    const targetPath = targetFor(sha256, bytes)
    await mkdir(dirname(targetPath), { recursive: true, mode: 0o700 })
    await rename(tmpPath, targetPath)
    return { sha256, bytes }
  } catch (err) {
    if (handle !== undefined) await handle.close().catch(() => {})
    await removeQuietly(tmpPath).catch(() => {})
    if (err instanceof AttachmentError || signal?.aborted === true) throw err
    throw new AttachmentError('Unable to persist streamed attachment.', 'ATTACHMENT_WRITE_FAILED', { cause: err })
  }
}

/**
 * Pure-JS local durable DSH AttachmentStore (`ctx.attachments`).
 */
export class WalnutLocalAttachments extends AttachmentStore {
  constructor(ctx, config = {}) {
    super(ctx)
    const dataDir = resolve(config.dataDir ?? '.walnut-agent')
    this.root = resolve(config.root ?? join(dataDir, 'attachments', 'v1'))
    this.imageLimits = Object.freeze({
      maxImageBytes: config.maxImageBytes ?? DEFAULT_MAX_IMAGE_BYTES,
      maxImagesPerMessage: config.maxImagesPerMessage ?? DEFAULT_MAX_IMAGES_PER_MESSAGE,
      maxMessageImageBytes: config.maxMessageImageBytes ?? DEFAULT_MAX_MESSAGE_IMAGE_BYTES,
      maxImagePixels: config.maxImagePixels ?? DEFAULT_MAX_IMAGE_PIXELS,
      maxImageDimension: config.maxImageDimension ?? DEFAULT_MAX_IMAGE_DIMENSION,
      mediaTypes: SUPPORTED_IMAGE_MEDIA_TYPES,
    })
  }

  /** Alias matching consumers that inspect `store.limits`. */
  get limits() {
    return this.imageLimits
  }

  _validateAndPrepareImage(input) {
    const data = toUint8Array(input?.data)
    if (data.byteLength === 0) {
      throw new AttachmentError('Image is empty.', 'INVALID_IMAGE')
    }
    if (data.byteLength > this.imageLimits.maxImageBytes) {
      throw new AttachmentError('Image exceeds the configured byte limit.', 'IMAGE_TOO_LARGE')
    }
    const declaredMediaType = input?.mediaType
    if (declaredMediaType !== undefined && !this.imageLimits.mediaTypes.includes(declaredMediaType)) {
      throw new AttachmentError(`Image type ${declaredMediaType} is not accepted by this deployment.`, 'UNSUPPORTED_IMAGE_TYPE')
    }

    const header = inspectImageHeader(data)
    if (!header) {
      throw new AttachmentError('Image bytes are not a supported PNG, JPEG, GIF, or WebP raster.', 'INVALID_IMAGE')
    }
    if (declaredMediaType !== undefined && header.mediaType !== declaredMediaType) {
      throw new AttachmentError('Declared image type does not match its bytes.', 'IMAGE_TYPE_MISMATCH')
    }

    const hintW = Number.isSafeInteger(input?.widthHint) && input.widthHint > 0 ? input.widthHint : 1
    const hintH = Number.isSafeInteger(input?.heightHint) && input.heightHint > 0 ? input.heightHint : 1
    const width = header.hasDimensions ? header.width : hintW
    const height = header.hasDimensions ? header.height : hintH

    if (width > this.imageLimits.maxImageDimension || height > this.imageLimits.maxImageDimension) {
      throw new AttachmentError('Image dimensions exceed the configured per-side limit.', 'IMAGE_DIMENSION_TOO_LARGE')
    }
    if (width * height > this.imageLimits.maxImagePixels) {
      throw new AttachmentError('Image pixel count exceeds the configured limit.', 'IMAGE_TOO_MANY_PIXELS')
    }

    const sha256 = sha256Hex(data)
    const name = sanitizeImageDisplayName(input?.name)
    const ref = {
      attachmentId: AttachmentId(`sha256:${sha256}`),
      mediaType: header.mediaType,
      bytes: data.byteLength,
      width,
      height,
      ...(name !== undefined ? { name } : {}),
    }
    return { data, sha256, ref, hasAlpha: header.hasAlpha }
  }

  async validateImage(input) {
    this._validateAndPrepareImage(input)
  }

  async saveImage(input) {
    const { data, sha256, ref } = this._validateAndPrepareImage(input)
    await publishAtomicBytes(this.root, this.imageHostPath(ref), data, sha256)
    return ref
  }

  imageHostPath(ref) {
    const sha256 = ensureImageRefId(ref)
    return join(this.root, 'images', sha256.slice(0, 2), sha256)
  }

  async readImage(ref, signal) {
    signal?.throwIfAborted()
    const sha256 = ensureImageRefId(ref)
    const hostPath = this.imageHostPath(ref)
    let data
    try {
      data = new Uint8Array(await readFile(hostPath, { signal }))
    } catch (err) {
      signal?.throwIfAborted()
      if (err?.code === 'ENOENT') {
        throw new AttachmentError('Attachment object is missing.', 'ATTACHMENT_NOT_FOUND')
      }
      throw new AttachmentError('Unable to read image attachment.', 'ATTACHMENT_READ_FAILED', { cause: err })
    }
    signal?.throwIfAborted()
    if (sha256Hex(data) !== sha256 || data.byteLength !== ref.bytes) {
      throw new AttachmentError('Stored attachment failed integrity verification.', 'ATTACHMENT_CORRUPT')
    }
    const header = inspectImageHeader(data)
    if (!header || header.mediaType !== ref.mediaType) {
      throw new AttachmentError('Stored attachment metadata does not match its reference.', 'ATTACHMENT_CORRUPT')
    }
    if (header.hasDimensions && (header.width !== ref.width || header.height !== ref.height)) {
      throw new AttachmentError('Stored attachment dimensions do not match its reference.', 'ATTACHMENT_CORRUPT')
    }
    if (!Number.isSafeInteger(ref.width) || ref.width <= 0 || !Number.isSafeInteger(ref.height) || ref.height <= 0) {
      throw new AttachmentError('Attachment reference has invalid dimensions.', 'INVALID_ATTACHMENT_REF')
    }
    return { ref, data }
  }

  async readImageRequest(ref, target, signal) {
    signal?.throwIfAborted()
    validateRequestTarget(target)
    const stored = await this.readImage(ref, signal)
    signal?.throwIfAborted()
    if (stored.data.byteLength > target.maxImageBytes) {
      throw new AttachmentError(
        `Image (${stored.data.byteLength} bytes) exceeds the ${target.maxImageBytes}-byte request limit.`,
        'IMAGE_REQUEST_TOO_LARGE',
      )
    }
    const header = inspectImageHeader(stored.data)
    const descriptor = JSON.stringify({
      transformVersion: REQUEST_IMAGE_TRANSFORM_VERSION,
      attachmentId: stored.ref.attachmentId,
      targetWidth: target.width,
      targetHeight: target.height,
      maxImageBytes: target.maxImageBytes,
      imageTargetBytes: target.imageTargetBytes,
    })
    const variantId = ImageVariantId(`sha256:${sha256Hex(descriptor)}`)
    return {
      variantId,
      attachment: stored.ref,
      data: stored.data,
      mediaType: stored.ref.mediaType,
      bytes: stored.data.byteLength,
      width: stored.ref.width,
      height: stored.ref.height,
      depth: 'uchar',
      space: 'srgb',
      hasAlpha: Boolean(header?.hasAlpha),
    }
  }

  fileHostPath(ref) {
    const sha256 = ensureFileRefId(ref)
    return join(this.root, 'files', sha256.slice(0, 2), sha256, ref.name)
  }

  async saveFile(input) {
    const data = toUint8Array(input?.data)
    const sha256 = sha256Hex(data)
    const ref = {
      attachmentId: AttachmentId(`sha256:${sha256}`),
      name: sanitizeFileLeafName(input?.name),
      bytes: data.byteLength,
    }
    await publishAtomicBytes(this.root, this.fileHostPath(ref), data, sha256)
    return ref
  }

  async saveFileStream(input) {
    if (!input || !input.data) {
      throw new AttachmentError('Streamed file input is invalid.', 'ATTACHMENT_WRITE_FAILED')
    }
    const name = sanitizeFileLeafName(input.name)
    const stored = await publishAtomicStream(
      this.root,
      input.data,
      (sha256) => join(this.root, 'files', sha256.slice(0, 2), sha256, name),
      input.signal,
    )
    input.signal?.throwIfAborted()
    return {
      attachmentId: AttachmentId(`sha256:${stored.sha256}`),
      name,
      bytes: stored.bytes,
    }
  }

  async *readFileStream(ref, signal) {
    signal?.throwIfAborted()
    const sha256 = ensureFileRefId(ref)
    const hostPath = this.fileHostPath(ref)
    const stream = createReadStream(hostPath, {
      highWaterMark: 1 << 16,
      ...(signal === undefined ? {} : { signal }),
    })
    const hash = createHash('sha256')
    let bytes = 0
    try {
      for await (const chunk of stream) {
        signal?.throwIfAborted()
        hash.update(chunk)
        bytes += chunk.byteLength
        yield new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength)
      }
    } catch (err) {
      signal?.throwIfAborted()
      if (err?.code === 'ENOENT') {
        throw new AttachmentError('File attachment object is missing.', 'ATTACHMENT_NOT_FOUND')
      }
      throw new AttachmentError('Unable to read file attachment.', 'ATTACHMENT_READ_FAILED', { cause: err })
    } finally {
      stream.destroy()
    }
    signal?.throwIfAborted()
    if (bytes !== ref.bytes || hash.digest('hex') !== sha256) {
      throw new AttachmentError('Stored file attachment failed integrity verification.', 'ATTACHMENT_CORRUPT')
    }
  }
}

export default WalnutLocalAttachments
