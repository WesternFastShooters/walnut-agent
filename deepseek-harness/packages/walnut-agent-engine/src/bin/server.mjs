#!/usr/bin/env node
import { mkdirSync } from 'node:fs'
import { enableCompileCache, flushCompileCache } from 'node:module'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const repoRoot = resolve(here, '../../../..')
const initialDataDir = process.env.WALNUT_DATA_DIR ?? resolve(repoRoot, '.walnut-agent')
try {
  const cacheDir = resolve(initialDataDir, 'node-compile-cache')
  mkdirSync(cacheDir, { recursive: true })
  enableCompileCache(cacheDir)
} catch {
  // Compile cache is optional; ignore filesystem or runtime limitations.
}

const { loadDotEnv, startWalnutServer } = await import('../server.mjs')

process.on('uncaughtException', (err, origin) => {
  console.error(`[walnut-runtime] uncaughtException (${origin}):`, err?.stack ?? err)
})
process.on('unhandledRejection', (reason) => {
  console.error('[walnut-runtime] unhandledRejection:', reason?.stack ?? reason)
})

loadDotEnv([
  resolve(repoRoot, '.env'),
  resolve(process.cwd(), '.env'),
])

const dataDir = process.env.WALNUT_DATA_DIR ?? resolve(repoRoot, '.walnut-agent')
let handle
try {
  handle = await startWalnutServer({
    dbPath: process.env.WALNUT_DB_PATH ?? resolve(dataDir, 'walnut.db'),
    sessionsDir: process.env.WALNUT_SESSIONS_DIR ?? resolve(dataDir, 'sessions'),
  })
} catch (err) {
  console.error('[walnut-runtime] failed to start:', err?.stack ?? err)
  process.exit(1)
}

// Flush compiled bytecode right after boot so an Android force-stop (no exit event) does not lose the cache.
try { flushCompileCache?.() } catch { /* optional */ }

console.log(`[walnut-runtime] listening on ${handle.url} (mode=${handle.mode})`)

let shuttingDown = false
const shutdown = async (reason = 'signal') => {
  if (shuttingDown) return
  shuttingDown = true
  console.log(`[walnut-runtime] shutting down (${reason})...`)
  try { flushCompileCache?.() } catch { /* optional */ }
  try {
    await handle.close()
  } catch (err) {
    console.error('[walnut-runtime] error during shutdown:', err)
  }
  process.exit(0)
}
process.on('SIGINT', () => { void shutdown('SIGINT') })
process.on('SIGTERM', () => { void shutdown('SIGTERM') })

// Watch parent process liveness via stdin pipe when spawned by Android WalnutRuntimeService.
// If the parent JVM is killed (OOM/SIGKILL/crash), the kernel closes stdin immediately -> graceful exit.
if (process.env.WALNUT_WATCH_PARENT_STDIN === '1') {
  process.stdin.resume()
  process.stdin.on('end', () => { void shutdown('parent-stdin-end') })
  process.stdin.on('close', () => { void shutdown('parent-stdin-close') })
}
