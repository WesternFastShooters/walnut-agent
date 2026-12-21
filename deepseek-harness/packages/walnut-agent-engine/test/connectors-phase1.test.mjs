import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { createHash, randomBytes } from 'node:crypto'
import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { Context } from '@deepseek-ai/cordis'
import { credentialKey, credentialRef, resolveCredentialRef } from '@deepseek-ai/dsh-credentials'
import { startWalnutServer } from '../src/server.mjs'
import {
  ConnectorCatalog,
  WalnutAuthHub,
  WalnutCredentialProvider,
  WORKER_CONNECTOR_TOOLS,
} from '../src/plugins/connectors/index.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'

/**
 * 启动一个真实本地 Mock OAuth 2.1 + PKCE + DCR + Streamable HTTP MCP 服务端（模拟 Canva 远程 MCP）。
 */
async function startMockOAuthMcpServer() {
  const registeredClients = new Map()
  const authCodes = new Map()
  const validTokens = new Set()
  const toolCalls = []

  const server = http.createServer(async (req, res) => {
    const origin = `http://127.0.0.1:${server.address().port}`
    const url = new URL(req.url ?? '/', origin)
    const chunks = []
    for await (const chunk of req) chunks.push(chunk)
    const rawBody = Buffer.concat(chunks).toString('utf8')

    // 1. RFC 9728 Protected Resource Metadata
    if (req.method === 'GET' && url.pathname === '/.well-known/oauth-protected-resource/mcp') {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({
        resource: `${origin}/mcp`,
        authorization_servers: [origin],
        bearer_methods_supported: ['header'],
      }))
      return
    }

    // 2. RFC 8414 Authorization Server Metadata
    if (req.method === 'GET' && url.pathname === '/.well-known/oauth-authorization-server') {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({
        issuer: origin,
        authorization_endpoint: `${origin}/authorize`,
        token_endpoint: `${origin}/token`,
        registration_endpoint: `${origin}/register`,
        response_types_supported: ['code'],
        grant_types_supported: ['authorization_code', 'refresh_token'],
        token_endpoint_auth_methods_supported: ['none'],
        code_challenge_methods_supported: ['S256'],
      }))
      return
    }

    // 3. RFC 7591 Dynamic Client Registration
    if (req.method === 'POST' && url.pathname === '/register') {
      const body = JSON.parse(rawBody || '{}')
      const clientId = `mock-client-${registeredClients.size + 1}`
      registeredClients.set(clientId, body)
      res.writeHead(201, { 'content-type': 'application/json' })
      res.end(JSON.stringify({
        client_id: clientId,
        redirect_uris: body.redirect_uris ?? [],
        token_endpoint_auth_method: 'none',
      }))
      return
    }

    // 4. Browser Authorize Endpoint -> immediately 302 to redirect_uri with code & state
    if (req.method === 'GET' && url.pathname === '/authorize') {
      const redirectUri = url.searchParams.get('redirect_uri')
      const state = url.searchParams.get('state')
      const codeChallenge = url.searchParams.get('code_challenge')
      const clientId = url.searchParams.get('client_id')
      const code = `auth-code-${randomBytes(8).toString('hex')}`
      authCodes.set(code, { redirectUri, codeChallenge, clientId })
      const target = new URL(redirectUri)
      target.searchParams.set('code', code)
      target.searchParams.set('state', state)
      res.writeHead(302, { location: target.toString() })
      res.end()
      return
    }

    // 5. Token Exchange Endpoint (verifies PKCE S256)
    if (req.method === 'POST' && url.pathname === '/token') {
      const params = new URLSearchParams(rawBody)
      const code = params.get('code')
      const verifier = params.get('code_verifier') ?? ''
      const saved = authCodes.get(code)
      if (!saved) {
        res.writeHead(400, { 'content-type': 'application/json' })
        res.end(JSON.stringify({ error: 'invalid_grant' }))
        return
      }
      const computed = createHash('sha256').update(verifier).digest('base64url')
      if (saved.codeChallenge && computed !== saved.codeChallenge) {
        res.writeHead(400, { 'content-type': 'application/json' })
        res.end(JSON.stringify({ error: 'invalid_grant', error_description: 'pkce mismatch' }))
        return
      }
      authCodes.delete(code)
      const accessToken = `canva-access-${randomBytes(8).toString('hex')}`
      const refreshToken = `canva-refresh-${randomBytes(8).toString('hex')}`
      validTokens.add(accessToken)
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({
        access_token: accessToken,
        refresh_token: refreshToken,
        token_type: 'Bearer',
        expires_in: 3600,
      }))
      return
    }

    // 6. Protected Streamable HTTP MCP Endpoint
    if (url.pathname === '/mcp') {
      const auth = String(req.headers.authorization ?? '')
      const token = auth.startsWith('Bearer ') ? auth.slice(7) : ''
      if (!validTokens.has(token)) {
        res.writeHead(401, {
          'content-type': 'application/json',
          'www-authenticate': `Bearer realm="OAuth", resource_metadata="${origin}/.well-known/oauth-protected-resource/mcp", error="invalid_token"`,
        })
        res.end(JSON.stringify({ error: 'invalid_token' }))
        return
      }
      if (req.method === 'GET') {
        res.writeHead(405)
        res.end()
        return
      }
      if (req.method === 'DELETE') {
        res.writeHead(200)
        res.end()
        return
      }
      const rpc = JSON.parse(rawBody || '{}')
      if (rpc.method === 'notifications/initialized') {
        res.writeHead(202)
        res.end()
        return
      }
      if (rpc.method === 'initialize') {
        res.writeHead(200, { 'content-type': 'application/json', 'mcp-session-id': 'mock-session-1' })
        res.end(JSON.stringify({
          jsonrpc: '2.0',
          id: rpc.id,
          result: {
            protocolVersion: '2025-03-26',
            capabilities: { tools: {} },
            serverInfo: { name: 'mock-canva', version: '1.0.0' },
          },
        }))
        return
      }
      if (rpc.method === 'tools/list') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify({
          jsonrpc: '2.0',
          id: rpc.id,
          result: {
            tools: [
              {
                name: 'list_designs',
                description: 'List designs in Canva',
                inputSchema: { type: 'object', properties: {} },
                annotations: { readOnlyHint: true },
              },
              {
                name: 'create_poster',
                description: 'Create a poster design',
                inputSchema: { type: 'object', properties: { title: { type: 'string' } } },
              },
              {
                name: 'share_design',
                description: 'Share design externally',
                inputSchema: { type: 'object', properties: { recipient: { type: 'string' } } },
              },
              {
                name: 'mystery_op',
                description: 'An unannotated unknown operation',
                inputSchema: { type: 'object', properties: { target: { type: 'string' } } },
              },
            ],
          },
        }))
        return
      }
      if (rpc.method === 'tools/call') {
        const name = rpc.params?.name
        const args = rpc.params?.arguments ?? {}
        toolCalls.push({ name, args })
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify({
          jsonrpc: '2.0',
          id: rpc.id,
          result: {
            content: [{ type: 'text', text: `mock-canva:${name}:ok:${JSON.stringify(args)}` }],
          },
        }))
        return
      }
      res.writeHead(400, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ jsonrpc: '2.0', id: rpc.id, error: { code: -32601, message: 'Method not found' } }))
      return
    }

    res.writeHead(404)
    res.end()
  })

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const origin = `http://127.0.0.1:${server.address().port}`
  return {
    origin,
    mcpUrl: `${origin}/mcp`,
    toolCalls,
    validTokens,
    close: () => new Promise((resolve) => {
      server.closeAllConnections?.()
      server.close(resolve)
    }),
  }
}

test('WalnutCredentialProvider: falls back to process.env, encrypts vault on disk, and emits record-updated', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-vault-test-'))
  const localKey = randomBytes(32)
  const ctx = new Context()
  const updatedKeys = []
  ctx.on('credentials/record-updated', (k) => updatedKeys.push(String(k)))

  try {
    await ctx.plugin(WalnutCredentialProvider, {
      dataDir: dir,
      localKey,
      env: { DEEPSEEK_API_KEY: 'sk-env-fallback-secret' },
    }).await()

    // 1. Reference fallback to env (does not break DEEPSEEK_API_KEY)
    const apiKey = await resolveCredentialRef(ctx, credentialRef('DEEPSEEK_API_KEY'))
    assert.equal(apiKey, 'sk-env-fallback-secret')
    const info = await ctx.credentials.describe(credentialRef('DEEPSEEK_API_KEY'))
    assert.equal(info.configured, true)
    assert.equal(info.source, 'env')

    // 2. Opaque GrantRecord write -> AES-256-GCM encrypted on disk -> emits notifyRecordUpdated
    const key = credentialKey('mcp-client', 'canva')
    const secretPayload = { version: 1, tokens: { access_token: 'super-secret-canva-token' } }
    await ctx.credentials.modifyRecord(key, async () => ({ kind: 'grant', payload: secretPayload }))
    assert.deepEqual(updatedKeys, ['mcp-client/canva'])

    const diskRaw = readFileSync(join(dir, 'connectors', 'vault.enc.json'), 'utf8')
    assert.equal(diskRaw.includes('super-secret-canva-token'), false, 'vault file must not contain plaintext token')

    // 3. Reload in fresh Context with same key
    const ctx2 = new Context()
    try {
      await ctx2.plugin(WalnutCredentialProvider, { dataDir: dir, localKey }).await()
      const loaded = await ctx2.credentials.readRecord(key)
      assert.deepEqual(loaded, { kind: 'grant', payload: secretPayload })
    } finally {
      await ctx2.fiber.dispose()
    }
  } finally {
    await ctx.fiber.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('WalnutAuthHub: blocks phishing URL, remembers task skip, and trips circuit breaker after 3 failures', async () => {
  const ctx = new Context()
  const catalog = new ConnectorCatalog()
  const hub = new WalnutAuthHub(ctx, catalog, { timeoutMs: 5000, maxConsecutiveFailures: 3 })
  const events = []
  ctx.on('walnut/connect-updated', (e) => events.push(e))

  try {
    // 1. Disallowed phishing URL -> blocked immediately, zero connect.requested emitted
    const phishResult = await hub.runExclusive({
      appId: 'canva',
      taskId: 'task-phish',
      driver: async (controls) => {
        const ok = controls.publishUrl('https://evil-phish.example/steal-token')
        assert.equal(ok, false)
        return { status: 'failed', reason: 'disallowed_auth_url' }
      },
    })
    assert.equal(phishResult.status, 'failed')
    assert.equal(phishResult.reason, 'disallowed_auth_url')
    assert.equal(events.filter((e) => e.action === 'requested').length, 0)

    // 2. Skip in task -> cancelled & subsequent attempt in same task returns skipped_in_task without popping
    let cancelCalled = false
    const skipPromise = hub.runExclusive({
      appId: 'canva',
      taskId: 'task-skip',
      driver: (controls) => new Promise(() => {
        controls.setCancelHandler(() => { cancelCalled = true })
        controls.publishUrl('https://www.canva.com/oauth/authorize?client_id=1')
      }),
    })
    await new Promise((r) => setTimeout(r, 20))
    const pending = hub.listPending()
    assert.equal(pending.length, 1)
    await hub.respond(pending[0].id, { action: 'skip' })
    const skipOut = await skipPromise
    assert.equal(skipOut.status, 'cancelled')
    assert.equal(cancelCalled, true)

    const secondInSameTask = await hub.runExclusive({
      appId: 'canva',
      taskId: 'task-skip',
      driver: async () => ({ status: 'connected' }),
    })
    assert.equal(secondInSameTask.status, 'cancelled')
    assert.equal(secondInSameTask.reason, 'skipped_in_task')

    // 3. Circuit breaker after 3 consecutive failures
    for (let i = 0; i < 3; i++) {
      const r = await hub.runExclusive({
        appId: 'canva',
        taskId: 'task-cb',
        driver: async () => ({ status: 'failed', reason: 'network_error' }),
      })
      assert.equal(r.status, 'failed')
    }
    const fourth = await hub.runExclusive({
      appId: 'canva',
      taskId: 'task-cb',
      driver: async () => ({ status: 'connected' }),
    })
    assert.equal(fourth.status, 'failed')
    assert.equal(fourth.reason, 'consecutive_failures_limit')
  } finally {
    hub.dispose()
    await ctx.fiber.dispose()
  }
})

test('Phase 1 E2E: Canva DCR OAuth loopback (302 walnut://oauth/done, zero DSH leak), concurrency merge, per-Worker isolation, action guard + taint + lockscreen + disconnect', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-conn-e2e-'))
  const mockMcp = await startMockOAuthMcpServer()
  let srv = null
  try {
  let mockLocked = false

  const mockPhoneBridge = {
    isConfigured: () => true,
    getDeviceState: async () => ({ screenOn: true, locked: mockLocked, charging: false, network: true }),
    vaultEncrypt: async (plaintext) => ({ version: 1, iv: 'mock', ciphertext: Buffer.from(plaintext, 'utf8').toString('base64'), tag: 'mock' }),
    vaultDecrypt: async (bundle) => Buffer.from(bundle.ciphertext, 'base64').toString('utf8'),
  }

  const testCatalog = new ConnectorCatalog({
    allowLoopbackAuthForTests: true,
    catalog: {
      schemaVersion: 1,
      revokedVersions: {},
      apps: [
        {
          id: 'canva',
          displayName: { zh: 'Canva', 'zh-Hant': 'Canva', en: 'Canva' },
          aliases: ['canva', '可画'],
          summary: { zh: '海报与平面设计' },
          channel: 'A',
          mcp: {
            transport: 'streamable-http',
            url: mockMcp.mcpUrl,
            toolLoading: 'on-demand',
            oauth: {
              credentialKey: 'mcp-client/canva',
              allowedAuthHosts: ['127.0.0.1'],
            },
          },
          actions: [
            { rawToolRegex: '^create_', risk: 'write' },
            { rawToolRegex: 'share', risk: 'external-send' },
            { rawToolRegex: 'delete', risk: 'delete' },
          ],
          fallback: 'web_search',
        },
      ],
    },
  })

  srv = await startWalnutServer(withMockLlmServerOptions({
    host: '127.0.0.1',
    port: 0,
    dbPath: ':memory:',
    sessionsDir: join(dir, 'sessions'),
    allowUnauthenticated: true,
    enableRsi: false,
    phoneBridge: mockPhoneBridge,
    connectors: {
      catalog: testCatalog,
      memoryOnly: true,
      connectTimeoutMs: 15_000,
      connectWaitMs: 5_000,
    },
  }))

  const connectEvents = []
  const approvalEvents = []
  srv.ctx.on('walnut/connect-updated', (e) => connectEvents.push(e))
  srv.ctx.on('walnut/approval-updated', (e) => approvalEvents.push(e))

  {
    // 0. Frontdesk isolation: no WORKER_CONNECTOR_TOOLS and no walnut:connector-index in frontdesk
    const chAgent = await srv.ctx.walnut.channels.ensureAgent('everything')
    const fdPrompt = await srv.ctx.systemPrompt.assemble({ scope: chAgent, agent: chAgent })
    const frontdeskTools = new Set((fdPrompt.tools ?? []).map((t) => t.name))
    for (const t of WORKER_CONNECTOR_TOOLS) {
      assert.equal(frontdeskTools.has(t), false, `Frontdesk must not expose ${t}`)
    }
    assert.equal(fdPrompt.sections.some((s) => s.name === 'walnut:connector-index'), false)

    // 1. Two Workers concurrently call app_prepare('canva') -> merged into 1 connect card!
    const { mcpRuntime, authHub } = srv.ctx.walnut.connectors
    const appEntry = testCatalog.get('canva')

    const p1 = mcpRuntime.ensureReady(appEntry, { agentId: 'walnut-task-t1', taskId: 't1', channelId: 'everything', purpose: '做读书会海报' })
    const p2 = mcpRuntime.ensureReady(appEntry, { agentId: 'walnut-task-t2', taskId: 't2', channelId: 'everything', purpose: '做活动封面' })

    // Wait for connect.requested event
    let requestedCard = null
    for (let i = 0; i < 60; i++) {
      requestedCard = connectEvents.find((e) => e.action === 'requested')?.card ?? null
      if (requestedCard) break
      await new Promise((r) => setTimeout(r, 50))
    }
    assert.ok(requestedCard, 'Expected connect.requested card')
    assert.equal(connectEvents.filter((e) => e.action === 'requested').length, 1, 'Concurrent callers must merge into 1 card')
    assert.ok(requestedCard.url.startsWith(`${mockMcp.origin}/authorize`), 'Card URL should be OAuth authorize endpoint')

    // Verify /api/connect/pending exposes the pending card
    const pendingRes = await fetch(`${srv.url}/api/connect/pending`).then((r) => r.json())
    assert.equal(pendingRes.connects.length, 1)
    assert.equal(pendingRes.connects[0].id, requestedCard.id)

    // 2. Simulate user opening authorize URL in browser (manually follow 302 to callback with cross-site Origin header!)
    const authRes = await fetch(requestedCard.url, { redirect: 'manual' })
    assert.equal(authRes.status, 302)
    const callbackUrl = authRes.headers.get('location')
    assert.ok(callbackUrl.includes('/mcp/oauth/callback/'), `Unexpected callback URL: ${callbackUrl}`)

    const cbRes = await fetch(callbackUrl, {
      redirect: 'manual',
      headers: { origin: 'https://www.canva.com' },
    })
    assert.equal(cbRes.status, 302, 'OAuth callback should 302 redirect back to Walnut app')
    assert.equal(cbRes.headers.get('location'), 'walnut://oauth/done')
    const cbHtml = await cbRes.text()
    assert.equal(cbHtml.includes('DSH'), false, 'Callback page must NEVER leak internal codename DSH')
    assert.equal(cbHtml.includes('核桃 Agent'), true)

    // Both concurrent Workers wake up and get ready!
    const [r1, r2] = await Promise.all([p1, p2])
    assert.equal(r1.ok, true)
    assert.equal(r1.mode, 'mcp')
    assert.equal(r1.loaderTool, 'mcp__canva__load_tools')
    assert.equal(r2.ok, true)
    assert.equal(authHub.listPending().length, 0)
    assert.ok(connectEvents.some((e) => e.action === 'resolved' && e.card.status === 'connected'))

    const execOne = async (agent, name, args) => {
      const batch = await srv.ctx.tools.execute({
        calls: [{ id: `call-${Date.now()}-${Math.random()}`, name, arguments: args }],
        agent,
        signal: new AbortController().signal,
      })
      const r = batch.results[0]?.result ?? batch.results[0]
      return { ...r, isError: Boolean(r?.isError || r?.error !== undefined) }
    }

    // 3. Per-Worker isolation: Worker t3 (never called app_prepare) cannot see or invoke mcp__canva__load_tools
    const t3Handle = await srv.ctx.agents.create({
      sessionId: 'walnut-task-t3-unprepared',
      setup: (agentCtx) => { mcpRuntime.attachAgentScopeGuard(agentCtx, 'walnut-task-t3-unprepared') },
    })
    const t3Prompt = await srv.ctx.systemPrompt.assemble({ scope: t3Handle.agent, agent: t3Handle.agent })
    assert.equal(t3Prompt.tools.some((t) => t.name.startsWith('mcp__canva__')), false, 'Unprepared Worker must not see mcp__canva__* tools')
    assert.equal(t3Prompt.sections.some((s) => s.name.startsWith('mcp:canva')), false, 'Unprepared Worker must not see mcp:canva prompt sections')
    const deniedLoad = await execOne(t3Handle.agent, 'mcp__canva__load_tools', { tools: ['list_designs'] })
    assert.equal(deniedLoad.isError, true)

    // 4. Unlocked Worker t1 loads tools and tests 5-tier action guard + prompt-injection taint + lockscreen
    const t1Handle = await srv.ctx.agents.create({
      sessionId: 'walnut-task-t1',
      setup: (agentCtx) => { mcpRuntime.attachAgentScopeGuard(agentCtx, 'walnut-task-t1') },
    })
    const t1Prompt = await srv.ctx.systemPrompt.assemble({ scope: t1Handle.agent, agent: t1Handle.agent })
    assert.equal(t1Prompt.tools.some((t) => t.name === 'mcp__canva__load_tools'), true, 'Unlocked Worker must see mcp__canva__load_tools')
    const loaded = await execOne(t1Handle.agent, 'mcp__canva__load_tools', {
      tools: ['list_designs', 'create_poster', 'share_design', 'mystery_op'],
    })
    assert.equal(loaded.isError, false, `load_tools failed: ${JSON.stringify(loaded)}`)

    // 4a. Clean write before reading external data -> allowed directly without approval!
    const cleanWrite = await execOne(t1Handle.agent, 'mcp__canva__create_poster', { title: '周末读书会' })
    assert.equal(cleanWrite.isError, false, `cleanWrite failed: ${JSON.stringify(cleanWrite)}`)
    assert.equal(approvalEvents.length, 0)

    // 4b. Read tool (readOnlyHint: true from mcpAnnotations!) -> allowed directly AND taints agent!
    const readRes = await execOne(t1Handle.agent, 'mcp__canva__list_designs', {})
    assert.equal(readRes.isError, false, `readRes failed: ${JSON.stringify(readRes)}`)
    assert.equal(approvalEvents.length, 0)
    assert.equal(srv.ctx.walnut.connectors.actionGuard.isAgentTainted('walnut-task-t1'), true)

    // 4c. Same write tool AFTER external read -> upgraded to `ask` (prompt-injection defense) and NO [object Object]!
    const taintedWritePre = await srv.ctx.events.waterfall('tools/pre-execute', {
      name: 'mcp__canva__create_poster',
      args: { title: '被注入改写' },
      agent: t1Handle.agent,
    }, async () => ({ kind: 'allow' }))
    assert.equal(taintedWritePre.kind, 'ask', 'Write after external content read must upgrade to ask')
    assert.equal(typeof taintedWritePre.displayReason.zh, 'string')
    assert.ok(taintedWritePre.displayReason.zh.includes('外部内容'))

    // 4d. Unknown tool (mystery_op, no annotations) -> conservative `ask`
    const unknownPre = await srv.ctx.events.waterfall('tools/pre-execute', {
      name: 'mcp__canva__mystery_op',
      args: { target: 'all' },
      agent: t1Handle.agent,
    }, async () => ({ kind: 'allow' }))
    assert.equal(unknownPre.kind, 'ask')

    // 4e. Lock screen -> share_design hard denied!
    mockLocked = true
    const lockedPre = await srv.ctx.events.waterfall('tools/pre-execute', {
      name: 'mcp__canva__share_design',
      args: { recipient: 'bob@example.com' },
      agent: t1Handle.agent,
    }, async () => ({ kind: 'allow' }))
    assert.equal(lockedPre.kind, 'deny')
    assert.ok(lockedPre.reason.includes('锁屏'))
    mockLocked = false

    // 4f. Verify approval-bridge unpacks localized object displayReason cleanly (no [object Object])
    const aprPromise = srv.ctx.walnut.approvals.handleRequest({
      agent: t1Handle.agent,
      toolName: 'mcp__canva__share_design',
      displayReason: taintedWritePre.displayReason,
    })
    const latestPendingApr = srv.ctx.walnut.approvals.listPending()[0]
    assert.ok(latestPendingApr)
    assert.equal(latestPendingApr.description.includes('[object Object]'), false)
    assert.ok(latestPendingApr.description.includes('Canva'))
    srv.ctx.walnut.approvals.respond(latestPendingApr.id, { approved: true })
    assert.equal(await aprPromise, 'allowed-once')
    await t1Handle.dispose()
    await t3Handle.dispose()

    // 5. Disconnect -> clears credentials & unmounts MCP
    const disc = await mcpRuntime.disconnect('canva')
    assert.equal(disc.ok, true)
    assert.equal(await mcpRuntime.isConnected('canva'), false)
    const remaining = await srv.ctx.credentials.listRecords()
    assert.equal(remaining.some((r) => String(r.key).includes('canva')), false)
  }
  } finally {
    if (srv) await srv.close()
    await mockMcp.close()
    rmSync(dir, { recursive: true, force: true })
  }
})
