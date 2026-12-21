import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { createWalnutRuntime, EVERYTHING_CHANNEL_ID } from '../src/index.mjs'
import { startWalnutServer } from '../src/server.mjs'

class CaptureSegmentsAdapter extends LlmAdapter {
  constructor() {
    super()
    this.capturedUserBlocks = []
    this.phoneDispatched = false
  }

  async resolveModel(provider, model) {
    return {
      provider,
      id: model,
      name: model,
      context: { contextWindow: 128_000 },
      defaultMaxTokens: 32_000,
    }
  }

  async *stream(options) {
    const yieldText = function* (text) {
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, text }
      yield { type: 'block-end', index: 0, block: { type: 'text', text } }
      yield { type: 'usage', usage: { inputTokens: 80, outputTokens: 20 } }
      yield { type: 'finish', reason: { kind: 'stop' } }
    }

    const yieldTool = function* (id, name, argsObj) {
      const raw = JSON.stringify(argsObj)
      yield { type: 'block-start', index: 0, blockType: 'tool-call' }
      yield { type: 'tool-call-delta', index: 0, id, name, argumentsDelta: raw }
      yield { type: 'block-end', index: 0, block: { type: 'tool-call', id, name, arguments: raw } }
      yield { type: 'usage', usage: { inputTokens: 80, outputTokens: 25 } }
      yield { type: 'finish', reason: { kind: 'tool-calls' } }
    }

    if (String(options.sessionId ?? '').startsWith('walnut-task-')) {
      const hasToolResult = options.messages.some((m) => m.role === 'tool')
      if (!hasToolResult) {
        yield* yieldTool('rep_phone_1', 'task_report', {
          state: 'ready',
          message: '手机操作已完成',
        })
        return
      }
      yield* yieldText('已汇报')
      return
    }

    const lastUser = [...options.messages].reverse().find((m) => m.role === 'user')
    const blocks = Array.isArray(lastUser?.content) ? lastUser.content : []
    this.capturedUserBlocks.push(blocks)
    const joined = blocks.map((b) => b.text ?? '').join('')
    const hasToolResult = options.messages.some((m) => m.role === 'tool')

    if (!hasToolResult && joined.includes('帮我点外卖')) {
      this.phoneDispatched = true
      yield* yieldTool('disp_phone_1', 'task_dispatch', {
        title: '美团点外卖',
        origin_message: '帮我点外卖',
        card_type: 'phone_live',
      })
      return
    }

    if (hasToolResult && this.phoneDispatched) {
      this.phoneDispatched = false
      yield* yieldText('好，正在帮你打开美团点外卖，实时画面看下面卡片。')
      return
    }

    yield* yieldText(`已收到：${joined.slice(0, 60)}`)
  }
}

test('Ordered segments[] persistence, recall search, exact DSH block ordering & quote meta via HTTP/SSE', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-segments-test-'))
  let srv
  try {
    srv = await startWalnutServer({
      host: '127.0.0.1',
      port: 0,
      allowUnauthenticated: true,
      agentOptions: { provider: 'mock-cap', model: 'mock-cap' },
      workerAgentOptions: { provider: 'mock-cap', model: 'mock-cap' },
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      autoOrganizeSummaries: false,
    })

    // Register capturing adapter for mock-cap
    const adapter = new CaptureSegmentsAdapter()
    srv.ctx.llm.registerAdapter(['mock-cap'], adapter)

    // Subscribe to SSE message.created
    const sseEvents = []
    const ac = new AbortController()
    const sseRes = await fetch(`${srv.url}/api/events`, { signal: ac.signal })
    const sseReader = sseRes.body.getReader()
    const decoder = new TextDecoder()
    const readLoop = (async () => {
      let buf = ''
      try {
        while (true) {
          const { value, done } = await sseReader.read()
          if (done) break
          buf += decoder.decode(value, { stream: true })
          const parts = buf.split('\n\n')
          buf = parts.pop() ?? ''
          for (const frame of parts) {
            const eventLine = frame.split('\n').find((l) => l.startsWith('event:'))
            const dataLine = frame.split('\n').find((l) => l.startsWith('data:'))
            if (eventLine && dataLine) {
              sseEvents.push({
                event: eventLine.replace('event:', '').trim(),
                data: JSON.parse(dataLine.replace('data:', '').trim()),
              })
            }
          }
        }
      } catch {}
    })()

    // 1. Send ordered inline segments with quoteMessageId
    const segments = [
      { type: 'text', text: '你看这个' },
      { type: 'image', id: 'img-1', uri: 'content://media/1', mimeType: 'image/png', label: '账单截图', width: 1080, height: 1920 },
      { type: 'text', text: '，和' },
      { type: 'file', id: 'file-1', uri: 'content://docs/2', name: 'Q4预算.pdf', mimeType: 'application/pdf', sizeBytes: 245760 },
      { type: 'text', text: '对比一下' },
    ]
    const postRes = await fetch(`${srv.url}/api/channels/everything/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        text: '',
        segments,
        quoteMessageId: 1,
      }),
    })
    assert.equal(postRes.status, 202)
    const { userMessage } = await postRes.json()

    assert.equal(userMessage.content, '你看这个[图片: 账单截图]，和[文件: Q4预算.pdf]对比一下')
    assert.equal(userMessage.meta.replyToMessageId, 1)
    assert.equal(userMessage.meta.segments.length, 5)
    assert.deepEqual(
      userMessage.meta.segments.map((s) => s.type),
      ['text', 'image', 'text', 'file', 'text'],
    )
    assert.equal(userMessage.meta.segments[1].label, '账单截图')
    assert.equal(userMessage.meta.segments[3].name, 'Q4预算.pdf')

    // Wait for assistant reply
    let msgs = []
    for (let i = 0; i < 30; i++) {
      await new Promise((r) => setTimeout(r, 40))
      msgs = (await fetch(`${srv.url}/api/channels/everything/messages`).then((r) => r.json())).messages
      if (msgs.some((m) => m.id > userMessage.id && m.role === 'assistant')) break
    }

    // Verify DSH received exact inline order as safe text blocks
    assert.ok(adapter.capturedUserBlocks.length >= 1)
    const firstTurnBlocks = adapter.capturedUserBlocks[0]
    assert.deepEqual(
      firstTurnBlocks.slice(0, 5).map((b) => b.text),
      ['你看这个', '[图片: 账单截图]', '，和', '[文件: Q4预算.pdf]', '对比一下'],
    )

    // Verify SQLite search finds synthesized inline media content
    const searchRes = await fetch(`${srv.url}/api/messages/search?q=${encodeURIComponent('Q4预算.pdf')}`).then((r) => r.json())
    assert.ok(searchRes.matches.some((m) => m.id === userMessage.id))

    // Verify channel messages endpoint includes meta.segments and replyToMessageId
    const msgPage = await fetch(`${srv.url}/api/channels/everything/messages?limit=50`).then((r) => r.json())
    const bootUserMsg = msgPage.messages.find((m) => m.id === userMessage.id)
    assert.ok(bootUserMsg)
    assert.equal(bootUserMsg.meta.segments.length, 5)
    assert.equal(bootUserMsg.meta.replyToMessageId, 1)

    // Verify SSE message.created included meta.segments
    const sseUserMsg = sseEvents.find((e) => e.event === 'message.created' && e.data?.message?.id === userMessage.id)
    assert.ok(sseUserMsg)
    assert.equal(sseUserMsg.data.message.meta.segments.length, 5)

    // 2. Verify pure-text request remains 100% backward compatible
    const plainRes = await fetch(`${srv.url}/api/channels/everything/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: '纯文本消息测试' }),
    })
    assert.equal(plainRes.status, 202)
    const plainData = await plainRes.json()
    assert.equal(plainData.userMessage.content, '纯文本消息测试')
    assert.equal(plainData.userMessage.meta.segments, undefined)

    ac.abort()
    await readLoop
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('phone_live bubble binding attaches cardType & taskId onto persisted assistant reply meta', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-phone-card-bind-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      agentOptions: { provider: 'mock', model: 'mock-frontdesk' },
      autoOrganizeSummaries: false,
    })
    const adapter = new CaptureSegmentsAdapter()
    ctx.llm.registerAdapter(['mock'], adapter)

    const { latestReply } = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我点外卖')
    assert.ok(latestReply, 'Expected assistant reply to be persisted')
    assert.equal(latestReply.meta?.cardType, 'phone_live')
    assert.ok(typeof latestReply.meta?.taskId === 'string' && latestReply.meta.taskId.length > 0)

    const task = ctx.walnut.store.getTask(latestReply.meta.taskId)
    assert.ok(task)
    assert.equal(task.cardType, 'phone_live')

    // Verify persisted in SQLite
    const reloaded = ctx.walnut.store.getMessageById(latestReply.id)
    assert.equal(reloaded.meta?.cardType, 'phone_live')
    assert.equal(reloaded.meta?.taskId, task.id)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

// 1x1 red PNG
const TINY_PNG_BASE64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=='

test('End-to-end image, text file, binary file & image-as-file upload with base64 -> DSH blocks & disk persistence', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-media-e2e-'))
  let srv
  try {
    srv = await startWalnutServer({
      host: '127.0.0.1',
      port: 0,
      allowUnauthenticated: true,
      agentOptions: { provider: 'mock-cap', model: 'mock-cap' },
      workerAgentOptions: { provider: 'mock-cap', model: 'mock-cap' },
      dataDir: dir,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      autoOrganizeSummaries: false,
    })

    const adapter = new CaptureSegmentsAdapter()
    srv.ctx.llm.registerAdapter(['mock-cap'], adapter)

    const mdContent = '# 会议纪要\n- 决定下周上线多模态附件闭环\n'
    const mdBase64 = Buffer.from(mdContent, 'utf8').toString('base64')
    const pdfBytes = Buffer.from('%PDF-1.4\n%fake-binary-\x00\x01\x02\x03\n%%EOF', 'binary')
    const pdfBase64 = pdfBytes.toString('base64')

    const postRes = await fetch(`${srv.url}/api/channels/everything/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        text: '',
        segments: [
          { type: 'text', text: '帮我看一下这些附件：' },
          {
            type: 'image',
            id: 'img-real-1',
            uri: 'content://media/photo_1',
            mimeType: 'image/jpeg', // 故意错报 mimeType，验证后端以真实 PNG 头为准不抛 IMAGE_TYPE_MISMATCH
            label: '现场照片',
            width: 1,
            height: 1,
            dataBase64: TINY_PNG_BASE64,
          },
          {
            type: 'file',
            id: 'file-md-1',
            uri: 'content://docs/notes.md',
            name: 'notes.md',
            mimeType: 'text/markdown',
            sizeBytes: Buffer.byteLength(mdContent, 'utf8'),
            dataBase64: mdBase64,
          },
          {
            type: 'file',
            id: 'file-pdf-1',
            uri: 'content://docs/report.pdf',
            name: 'report.pdf',
            mimeType: 'application/pdf',
            sizeBytes: pdfBytes.byteLength,
            dataBase64: pdfBase64,
          },
          {
            type: 'file',
            id: 'file-img-1',
            uri: 'content://docs/diagram.png',
            name: 'diagram.png',
            mimeType: 'image/png',
            sizeBytes: Buffer.from(TINY_PNG_BASE64, 'base64').byteLength,
            dataBase64: TINY_PNG_BASE64,
          },
        ],
      }),
    })
    assert.equal(postRes.status, 202)
    const { userMessage } = await postRes.json()

    // 1. SQLite 持久化元数据应剥离大体积 dataBase64，但保留 attachmentId / storedPath
    assert.equal(userMessage.meta.segments.length, 5)
    assert.equal(userMessage.meta.segments[1].dataBase64, undefined)
    assert.ok(String(userMessage.meta.segments[1].attachmentId).startsWith('sha256:'))
    assert.equal(userMessage.meta.segments[1].mimeType, 'image/png')

    assert.equal(userMessage.meta.segments[2].dataBase64, undefined)
    assert.ok(String(userMessage.meta.segments[2].attachmentId).startsWith('sha256:'))
    assert.ok(existsSync(userMessage.meta.segments[2].storedPath))
    assert.equal(readFileSync(userMessage.meta.segments[2].storedPath, 'utf8'), mdContent)

    assert.equal(userMessage.meta.segments[3].dataBase64, undefined)
    assert.ok(existsSync(userMessage.meta.segments[3].storedPath))
    assert.deepEqual(readFileSync(userMessage.meta.segments[3].storedPath), pdfBytes)

    // Wait for assistant reply so adapter has captured blocks
    for (let i = 0; i < 30; i++) {
      await new Promise((r) => setTimeout(r, 40))
      if (adapter.capturedUserBlocks.length >= 1) break
    }
    assert.ok(adapter.capturedUserBlocks.length >= 1)
    const blocks = adapter.capturedUserBlocks[0]

    // 2. DSH 收到真正的 image block（拍照/相册图 + 文件入口选的 PNG 图 = 2 张）
    const imageBlocks = blocks.filter((b) => b.type === 'image')
    assert.equal(imageBlocks.length, 2)
    assert.equal(imageBlocks[0].attachment.mediaType, 'image/png')
    assert.equal(imageBlocks[1].attachment.mediaType, 'image/png')

    // 3. DSH 收到文本文件的完整正文与落盘路径
    const allText = blocks.filter((b) => b.type === 'text').map((b) => b.text).join('\n')
    assert.ok(allText.includes('决定下周上线多模态附件闭环'), 'Expected text file content in model blocks')
    assert.ok(allText.includes(userMessage.meta.segments[2].storedPath), 'Expected text file stored path in model blocks')

    // 4. DSH 收到二进制文件的元信息与落盘路径
    assert.ok(allText.includes('report.pdf'), 'Expected pdf filename in model blocks')
    assert.ok(allText.includes(userMessage.meta.segments[3].storedPath), 'Expected pdf stored path in model blocks')
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Quoted message context reaches model blocks with sender role while persisted user content stays clean', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-quote-context-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      enableDeepseekProvider: false,
      agentOptions: { provider: 'mock', model: 'mock-frontdesk' },
      autoOrganizeSummaries: false,
    })
    const adapter = new CaptureSegmentsAdapter()
    ctx.llm.registerAdapter(['mock'], adapter)
    const latestModelText = () =>
      adapter.capturedUserBlocks.at(-1).map((b) => b.text ?? '').join('')

    const first = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '今天午饭吃什么')
    assert.ok(first.latestReply)
    const firstUser = first.userMessage
    const firstReply = first.latestReply

    // 1. 引用助手回复：模型看到引用上下文（角色=助手 + 回复正文），且排在用户新消息之前
    const second = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我展开说说', {
      replyToMessageId: firstReply.id,
    })
    assert.equal(second.userMessage.content, '帮我展开说说')
    assert.equal(second.userMessage.meta.replyToMessageId, firstReply.id)
    const secondText = latestModelText()
    assert.ok(secondText.includes('<walnut-quote-context>'))
    assert.ok(secondText.includes(`[被引用消息 ID：${firstReply.id}，发送者：助手]`))
    assert.ok(secondText.includes(firstReply.content))
    assert.ok(secondText.includes('帮我展开说说'))
    assert.ok(secondText.indexOf('<walnut-quote-context>') < secondText.indexOf('帮我展开说说'))
    assert.ok(secondText.indexOf(firstReply.content) < secondText.indexOf('帮我展开说说'))

    // 2. 引用用户消息：角色标注为用户，并带上原话
    const third = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '这条是我刚才说的', {
      replyToMessageId: firstUser.id,
    })
    assert.equal(third.userMessage.content, '这条是我刚才说的')
    assert.equal(third.userMessage.meta.replyToMessageId, firstUser.id)
    const thirdText = latestModelText()
    assert.ok(thirdText.includes(`[被引用消息 ID：${firstUser.id}，发送者：用户]`))
    assert.ok(thirdText.includes('今天午饭吃什么'))

    // 3. 引用任务发回的助手气泡：角色仍是助手，并标明来源任务
    const taskBubble = ctx.walnut.store.appendMessage({
      channelId: EVERYTHING_CHANNEL_ID,
      role: 'assistant',
      content: '明天晴，最高 25 度',
      meta: { fromTaskId: 'task-weather-1', taskTitle: '查天气', delivery: 'chat' },
    })
    const fourth = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '那后天呢', {
      replyToMessageId: taskBubble.id,
    })
    assert.equal(fourth.userMessage.content, '那后天呢')
    const fourthText = latestModelText()
    assert.ok(fourthText.includes('发送者：助手（后台任务「查天气」发回的消息）'))
    assert.ok(fourthText.includes('明天晴，最高 25 度'))

    // 4. 不带引用：模型内容与原来一致，没有引用上下文块
    const plain = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '今天天气如何')
    assert.equal(plain.userMessage.content, '今天天气如何')
    const plainText = latestModelText()
    assert.ok(plainText.startsWith('今天天气如何'))
    assert.ok(!plainText.includes('<walnut-quote-context>'))

    // 5. 被引用 ID 不存在或非法：正常发送，不附带引用上下文
    const missing = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '引用不存在的消息', {
      replyToMessageId: 999999,
    })
    assert.equal(missing.userMessage.content, '引用不存在的消息')
    assert.equal(missing.userMessage.meta.replyToMessageId, 999999)
    const missingText = latestModelText()
    assert.ok(missingText.startsWith('引用不存在的消息'))
    assert.ok(!missingText.includes('<walnut-quote-context>'))

    const invalid = await ctx.walnut.channels.sendAndWait(EVERYTHING_CHANNEL_ID, '非法引用 ID', {
      replyToMessageId: 'not-an-id',
    })
    assert.equal(invalid.userMessage.content, '非法引用 ID')
    assert.equal(invalid.userMessage.meta.replyToMessageId, undefined)
    const invalidText = latestModelText()
    assert.ok(invalidText.startsWith('非法引用 ID'))
    assert.ok(!invalidText.includes('<walnut-quote-context>'))
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('HTTP POST quoteMessageId delivers quoted assistant message content to model blocks', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-quote-http-'))
  let srv
  try {
    srv = await startWalnutServer({
      host: '127.0.0.1',
      port: 0,
      allowUnauthenticated: true,
      agentOptions: { provider: 'mock-cap', model: 'mock-cap' },
      workerAgentOptions: { provider: 'mock-cap', model: 'mock-cap' },
      dataDir: dir,
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      autoOrganizeSummaries: false,
    })
    const adapter = new CaptureSegmentsAdapter()
    srv.ctx.llm.registerAdapter(['mock-cap'], adapter)

    const post = (body) => fetch(`${srv.url}/api/channels/everything/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    })
    const waitReplyAfter = async (id) => {
      for (let i = 0; i < 40; i++) {
        await new Promise((r) => setTimeout(r, 40))
        const msgs = (await fetch(`${srv.url}/api/channels/everything/messages`).then((r) => r.json())).messages
        const reply = msgs.find((m) => m.id > id && m.role === 'assistant')
        if (reply) return reply
      }
      throw new Error('Timed out waiting for assistant reply')
    }

    const firstRes = await post({ text: '把明天的会议改到下午三点' })
    assert.equal(firstRes.status, 202)
    const { userMessage: firstUserMessage } = await firstRes.json()
    const firstReply = await waitReplyAfter(firstUserMessage.id)

    const secondRes = await post({ text: '这个时间不行，改到四点吧', quoteMessageId: firstReply.id })
    assert.equal(secondRes.status, 202)
    const { userMessage: secondUserMessage } = await secondRes.json()
    assert.equal(secondUserMessage.content, '这个时间不行，改到四点吧')
    assert.equal(secondUserMessage.meta.replyToMessageId, firstReply.id)
    await waitReplyAfter(secondUserMessage.id)

    assert.ok(adapter.capturedUserBlocks.length >= 2)
    const secondText = adapter.capturedUserBlocks.at(-1).map((b) => b.text ?? '').join('')
    assert.ok(secondText.includes(`[被引用消息 ID：${firstReply.id}，发送者：助手]`))
    assert.ok(secondText.includes(firstReply.content))
    assert.ok(secondText.includes('这个时间不行，改到四点吧'))
  } finally {
    if (srv) await srv.close()
    rmSync(dir, { recursive: true, force: true })
  }
})
