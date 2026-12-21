import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import { createWalnutRuntime, EVERYTHING_CHANNEL_ID } from '../src/index.mjs'
import { DAY_MS } from '../src/rsi/rules.mjs'

function textChunks(text) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens: 10, outputTokens: 10 } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

function toolCallChunks(calls) {
  const chunks = []
  calls.forEach((call, index) => {
    const raw = JSON.stringify(call.args ?? {})
    chunks.push({ type: 'block-start', index, blockType: 'tool-call' })
    chunks.push({ type: 'tool-call-delta', index, id: call.id, name: call.name, argumentsDelta: raw })
    chunks.push({
      type: 'block-end',
      index,
      block: { type: 'tool-call', id: call.id, name: call.name, arguments: raw },
    })
  })
  chunks.push({ type: 'usage', usage: { inputTokens: 120, outputTokens: 30 } })
  chunks.push({ type: 'finish', reason: { kind: 'tool-calls' } })
  return chunks
}

class ScriptedAdapter extends LlmAdapter {
  constructor(handler) {
    super()
    this.handler = handler
    this.requests = []
  }

  async resolveModel(provider, model) {
    return { provider, id: model, name: model, context: { contextWindow: 128_000 }, defaultMaxTokens: 8_000 }
  }

  async *stream(options) {
    this.requests.push(options)
    for (const chunk of await this.handler(options, this.requests.length)) yield chunk
  }
}

function systemText(options) {
  const system = options.messages.find((message) => message.role === 'system')
  return system?.content?.map((block) => block.text).join('') ?? ''
}

test('注入：前台与后台都按「长期偏好 / 事实 / 近期状态（附到期日）」分组，后台追加 App 注意事项', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-inject-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      idleCutMs: 0,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    const { store, channels, workers } = ctx.walnut

    store.insertMemoryRow({ content: '回答先给结论', kind: 'preference', source: 'user' })
    store.insertMemoryRow({ content: '主人养了一只橘猫', kind: 'fact', source: 'user' })
    store.insertMemoryRow({
      content: '这两天上火，吃清淡一点',
      kind: 'state',
      source: 'dream',
      expiresAt: Date.now() + 2 * DAY_MS,
      evidenceCount: 1,
      firstEvidenceAt: Date.now(),
      lastEvidenceAt: Date.now(),
    })
    // 过期状态不允许进 Prompt
    const expired = store.insertMemoryRow({
      content: '昨天想早点睡',
      kind: 'state',
      source: 'dream',
      expiresAt: Date.now() - 1000,
      evidenceCount: 1,
    })
    store.upsertAppNote({ app: '美团', body: '- 下单前有弹窗要关掉', status: 'trial' })

    const adapter = new ScriptedAdapter((options) => {
      const sid = String(options.sessionId ?? '')
      if (sid.startsWith('walnut-task-')) {
        const toolResults = options.messages.filter((message) => message.role === 'tool').length
        if (toolResults === 0) {
          return toolCallChunks([{ id: 'r1', name: 'task_report', args: { state: 'ready', message: '做完了' } }])
        }
        return textChunks('done')
      }
      const hasTool = options.messages.some((message) => message.role === 'tool')
      if (!hasTool) {
        return toolCallChunks([{
          id: 'd1',
          name: 'task_dispatch',
          args: { title: '点一份粥', origin_message: '帮我点一份清淡的粥' },
        }])
      }
      return textChunks('好，已交给后台处理。')
    })
    ctx.llm.registerAdapter(['mock'], adapter)

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我点一份清淡的粥')
    const [task] = store.listTasks()
    const settled = await workers.whenTaskSettled(task.id)
    assert.equal(settled.status, 'ready')

    const frontdeskRequest = adapter.requests.find((request) => !String(request.sessionId ?? '').startsWith('walnut-task-'))
    const frontdeskSystem = systemText(frontdeskRequest)
    assert.ok(frontdeskSystem.includes('【长期偏好】'), '前台记忆要给偏好分组')
    assert.ok(frontdeskSystem.includes('【事实】'))
    assert.ok(frontdeskSystem.includes('【近期状态】'))
    assert.ok(frontdeskSystem.includes('到期'), '近期状态要附到期日')
    assert.ok(!frontdeskSystem.includes('昨天想早点睡'), '过期条目绝不注入')

    const workerRequest = adapter.requests.find((request) => String(request.sessionId ?? '').startsWith('walnut-task-'))
    const workerSystem = systemText(workerRequest)
    assert.ok(workerSystem.includes('关于你的主人（分组记忆）'))
    assert.ok(workerSystem.includes('App 注意事项'))
    assert.ok(workerSystem.includes('下单前有弹窗要关掉'))

    // 过期条目被清理后不再占用注入预算
    const purged = store.purgeExpiredStateMemories()
    assert.equal(purged, 1)
    assert.ok(!store.formatCoreMemory().includes('昨天想早点睡'))
    assert.ok(store.getMemory(expired.id) === null)
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test('学到的技能写进技能目录后，无需重启即可被发现', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-rsi-skilldiscover-'))
  let ctx
  try {
    ctx = await createWalnutRuntime({
      dbPath: join(dir, 'walnut.db'),
      sessionsDir: join(dir, 'sessions'),
      dataDir: dir,
      enableDeepseekProvider: false,
      autoOrganizeSummaries: false,
      agentOptions: { provider: 'mock', model: 'mock-v1' },
    })
    ctx.llm.registerAdapter(['mock'], new ScriptedAdapter(() => textChunks('ok')))

    const skillsRoot = join(dir, 'skills')
    mkdirSync(skillsRoot, { recursive: true })
    writeFileSync(join(skillsRoot, 'learned-meituan.md'), [
      '---',
      'name: learned-meituan',
      'title: 美团下单',
      'description: 美团下单流程：首页搜索进入；办成标准：出现待支付。',
      'status: trial',
      'source: rsi',
      '---',
      '',
      '## 入口',
      '首页搜索',
    ].join('\n'))

    let names = []
    for (let i = 0; i < 40; i++) {
      names = (await ctx.skills.list()).map((skill) => skill.name)
      if (names.includes('learned-meituan')) break
      await new Promise((resolve) => setTimeout(resolve, 50))
    }
    assert.ok(names.includes('learned-meituan'), `学到的技能应立即可见，实际：${names.join(',')}`)
  } finally {
    await ctx?.walnut?.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})
