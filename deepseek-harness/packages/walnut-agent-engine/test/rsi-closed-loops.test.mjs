import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

import { LlmAdapter } from '@deepseek-ai/dsh-llm'
import {
  captureChannelSnapshot,
  createWalnutRuntime,
  EVERYTHING_CHANNEL_ID,
  WalnutRollbackMonitor,
  PROACTIVE_POLICY_KEY,
  rsiRules,
} from '../src/index.mjs'
import { startWalnutServer } from '../src/server.mjs'
import { withMockLlmServerOptions } from './helpers/mock-llm-adapter.mjs'
import { handoffDemoTarget } from '../src/plugins/phone-tools.mjs'

const {
  buildCommunicationDirective,
  buildDispatchDirective,
  classifySkillAudience,
  computeProactivePolicy,
  decideProactiveDelivery,
  describeExplanationStyle,
  detectCommunicationFeedback,
  detectDispatchFeedback,
  detectProactiveFeedback,
  extractLifeThreadCandidate,
  frontdeskSkillFolderName,
  isLearnedSkillFileName,
  isSkillVisibleTo,
  renderFrontdeskSkillMarkdown,
  renderSkillMarkdown,
  selectRelevantPersonalConditions,
  shouldAcceptSkillCandidate,
  validateConversationReviewOutput,
  DAY_MS,
} = rsiRules

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

function textChunks(text) {
  return [
    { type: 'block-start', index: 0, blockType: 'text' },
    { type: 'text-delta', index: 0, text },
    { type: 'block-end', index: 0, block: { type: 'text', text } },
    { type: 'usage', usage: { inputTokens: 10, outputTokens: 10 } },
    { type: 'finish', reason: { kind: 'stop' } },
  ]
}

function toolChunks(calls) {
  const chunks = []
  calls.forEach((call, index) => {
    const raw = JSON.stringify(call.args ?? {})
    chunks.push({ type: 'block-start', index, blockType: 'tool-call' })
    chunks.push({ type: 'tool-call-delta', index, id: call.id, name: call.name, argumentsDelta: raw })
    chunks.push({ type: 'block-end', index, block: { type: 'tool-call', id: call.id, name: call.name, arguments: raw } })
  })
  chunks.push({ type: 'usage', usage: { inputTokens: 10, outputTokens: 10 } })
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

const blockText = (m) => (m.content ?? []).map((b) => b.text ?? '').join('')
const userTexts = (options) => options.messages.filter((m) => m.role === 'user').map(blockText)
const lastUserText = (options) => userTexts(options).at(-1) ?? ''
const toolTexts = (options) => options.messages.filter((m) => m.role === 'tool').map(blockText)
const systemText = (options) => options.messages.filter((m) => m.role === 'system').map(blockText).join('\n')
const lastIsTool = (options) => options.messages.at(-1)?.role === 'tool'
const sessionOf = (options) => String(options.sessionId ?? '')
const isRsi = (options) => String(options.purpose ?? '').startsWith('rsi')
const isWorker = (options) => sessionOf(options).startsWith('walnut-task-')
const isSub = (options) => sessionOf(options).startsWith('walnut-sub-')
const isFrontdesk = (options) => !isRsi(options) && !isWorker(options) && !isSub(options) && options.purpose !== 'summary-organizer'

async function makeRuntime(dir, extra = {}) {
  return createWalnutRuntime({
    dbPath: join(dir, 'walnut.db'),
    sessionsDir: join(dir, 'sessions'),
    dataDir: dir,
    enableDeepseekProvider: false,
    autoOrganizeSummaries: false,
    idleCutMs: 0,
    agentOptions: { provider: 'mock', model: 'mock-v1' },
    rsi: { review: { retryDelayMs: 1000 }, ...(extra.rsi ?? {}) },
    ...Object.fromEntries(Object.entries(extra).filter(([k]) => k !== 'rsi')),
  })
}

async function waitFor(check, { timeoutMs = 4000, stepMs = 50 } = {}) {
  const start = Date.now()
  while (Date.now() - start < timeoutMs) {
    const value = await check()
    if (value) return value
    await new Promise((r) => setTimeout(r, stepMs))
  }
  return await check()
}

// ===========================================================================
// 单元：纯规则
// ===========================================================================

test('规则·前后台 Skill 受众分类：frontdesk-* 只给前台，其余（含 learned-*）只给后台', () => {
  assert.equal(classifySkillAudience('frontdesk-plain-explainer'), 'frontdesk')
  assert.equal(classifySkillAudience('frontdesk-learned-too-abstract'), 'frontdesk')
  assert.equal(classifySkillAudience('learned-meituan-order'), 'worker')
  assert.equal(classifySkillAudience({ name: 'phone-app-routing' }), 'worker')
  assert.equal(isSkillVisibleTo('learned-x', 'frontdesk'), false)
  assert.equal(isSkillVisibleTo('frontdesk-x', 'worker'), false)
  assert.equal(isSkillVisibleTo('anything', null), true)
  assert.equal(isLearnedSkillFileName('frontdesk-learned-a.md'), true)
  assert.equal(isLearnedSkillFileName('learned-a.md'), true)
  assert.equal(isLearnedSkillFileName('frontdesk-plain-explainer'), false)
  assert.equal(frontdeskSkillFolderName('too abstract'), 'frontdesk-learned-too-abstract')
  assert.match(frontdeskSkillFolderName('高中生讲抽象代数'), /^frontdesk-learned-[a-z0-9]+$/)
  const md = renderFrontdeskSkillMarkdown({ name: '先打比方', sections: { when: '讲概念: 时', do: '用魔方打比方' } })
  assert.match(md, /^name: frontdesk-learned-/m)
  assert.match(md, /audience: frontdesk/)
  assert.match(md, /description: ".*讲概念: 时/)
  assert.match(md, /试用中/)
  assert.ok(md.startsWith('---\n'), '试用提示不能挡在 frontmatter 前面，否则技能发现会丢弃整条技能')
  assert.ok(renderSkillMarkdown({ name: 'abc def', sections: { entry: 'x' } }).startsWith('---\n'))
})

test('规则·当场纠偏识别：听不懂/掉书袋/画图 → 吐槽；秒懂/这个比喻好 → 认可，并翻译成可执行的相处要求', () => {
  const c = detectCommunicationFeedback('听不懂，别掉书袋，以后讲人话')
  assert.equal(c.polarity, 'complaint')
  assert.deepEqual(c.tags.sort(), ['jargon', 'too_abstract'])
  assert.equal(c.longTerm, true)
  const directive = buildCommunicationDirective(c)
  assert.match(directive, /打比方/)
  assert.match(directive, /大白话/)
  assert.equal(detectCommunicationFeedback('能不能画个图讲').tags.includes('want_visual'), true)
  assert.equal(detectCommunicationFeedback('换个说法').polarity, 'complaint')
  const p = detectCommunicationFeedback('懂了，这个比喻好')
  assert.equal(p.polarity, 'praise')
  assert.match(buildCommunicationDirective(p, { assistantText: '群就像魔方的转法\n```mermaid\nflowchart TD\nA-->B\n```' }), /mermaid 图解.*比方/)
  assert.equal(detectCommunicationFeedback('今天吃什么好').polarity, null)
  assert.deepEqual(describeExplanationStyle(''), [])
})

test('规则·受理分寸负反馈：派多了 / 派少了 / 漏了个人条件', () => {
  assert.equal(detectDispatchFeedback('这种你直接告诉我就行，不用派').kind, 'over_dispatch')
  assert.equal(detectDispatchFeedback('你倒是直接帮我下单啊').kind, 'under_dispatch')
  assert.equal(detectDispatchFeedback('我不是说过我不吃香菜吗').kind, 'missing_context')
  assert.equal(detectDispatchFeedback('今天心情不错').kind, null)
  assert.match(buildDispatchDirective('over_dispatch', { topic: '查天气' }), /直接在聊天里答.*查天气|查天气.*直接在聊天里答/)
  assert.match(buildDispatchDirective('missing_context', { text: '我不是说过我不吃香菜吗' }), /不吃香菜/)
})

test('规则·阶段性生活主线：带时效的计划识别 + 到期判定', () => {
  const now = Date.UTC(2026, 11, 16, 10)
  const a = extractLifeThreadCandidate('这周我在准备字节的面试，有点紧张', now)
  assert.ok(a)
  assert.match(a.title, /面试/)
  assert.equal(a.horizonDays, 7)
  const b = extractLifeThreadCandidate('下个月要去日本旅游', now)
  assert.equal(b.horizonDays, 45)
  assert.equal(extractLifeThreadCandidate('今天天气怎么样？', now), null)
  assert.equal(extractLifeThreadCandidate('我喜欢吃辣', now), null)
  assert.equal(rsiRules.isLifeThreadExpired({ expiresAt: now - 1 }, now), true)
  assert.equal(rsiRules.isLifeThreadExpired({ expiresAt: null }, now), false)
})

test('规则·个人条件挑选 + 人工接管示范收技能门槛', () => {
  const memories = [
    { content: '我不吃香菜', kind: 'preference', status: 'active' },
    { content: '打车只坐专车', kind: 'preference', status: 'active' },
    { content: '喜欢蓝色', kind: 'preference', status: 'active' },
    { content: '对花生过敏', kind: 'fact', status: 'active' },
  ]
  const food = selectRelevantPersonalConditions(memories, '帮我点个外卖').map((m) => m.content)
  assert.ok(food.includes('我不吃香菜'))
  assert.ok(food.includes('对花生过敏'))
  assert.ok(!food.includes('打车只坐专车'))
  const ride = selectRelevantPersonalConditions(memories, '帮我打车去机场').map((m) => m.content)
  assert.ok(ride.includes('打车只坐专车'))
  assert.ok(!ride.includes('喜欢蓝色'))

  assert.deepEqual(shouldAcceptSkillCandidate({ status: 'ready', phoneSteps: 3 }), { accept: true, source: 'auto' })
  assert.deepEqual(shouldAcceptSkillCandidate({ status: 'ready', phoneSteps: 2 }), { accept: false, source: null })
  assert.deepEqual(shouldAcceptSkillCandidate({ status: 'ready', phoneSteps: 1, handoffCount: 1, demoCount: 1 }), { accept: true, source: 'handoff-demo' })
  assert.deepEqual(shouldAcceptSkillCandidate({ status: 'failed', phoneSteps: 9, handoffCount: 1, demoCount: 1 }), { accept: false, source: null })
  const md = renderSkillMarkdown({ name: 'meituan takeout', app: '美团', origin: 'handoff-demo', sections: { entry: '打开美团', steps: '1. 搜索' } })
  assert.match(md, /origin: handoff-demo/)
  assert.match(md, /亲手接管示范/)
  assert.match(md, /自动带入的个人条件/)
  assert.equal(handoffDemoTarget({ reason: '选口味' }, '用户已接管完成（备注：口味选了微辣）'), '接管原因：选口味；用户备注：口味选了微辣')
  assert.match(handoffDemoTarget({ reason: '输入验证码 123456' }, ''), /<已脱敏>/)
})

test('规则·主动开口分寸收敛：嫌烦→闭嘴，常被忽略→少开口，常被采纳→可主动', () => {
  const now = Date.UTC(2026, 11, 16, 12)
  const ev = (outcome, agoMs, extra = {}) => ({ outcome, createdAt: now - agoMs, resolvedAt: now - agoMs + 1000, ...extra })
  const muted = computeProactivePolicy([ev('annoyed', 60_000)], now)
  assert.equal(muted.level, 'muted')
  assert.equal(decideProactiveDelivery(muted, { now }).notify, false)

  const quiet = computeProactivePolicy([ev('ignored', 1e6), ev('ignored', 2e6), ev('ignored', 3e6), ev('adopted', 4e6)], now)
  assert.equal(quiet.level, 'quiet')
  assert.equal(decideProactiveDelivery(quiet, { now }).notify, false)
  assert.equal(decideProactiveDelivery(quiet, { now, priority: 'urgent' }).notify, true)

  const engaged = computeProactivePolicy([ev('adopted', 1e6), ev('adopted', 2e6), ev('ignored', 3e6)], now)
  assert.equal(engaged.level, 'engaged')
  assert.equal(decideProactiveDelivery(engaged, { now, lastNotifiedAt: now - 60_000 }).reason, 'too-soon')
  assert.equal(decideProactiveDelivery(engaged, { now, lastNotifiedAt: now - 10 * 60_000 }).notify, true)

  assert.equal(computeProactivePolicy([ev('annoyed', 5 * DAY_MS)], now).level, 'normal')
  assert.equal(detectProactiveFeedback('别烦我，烦死了'), 'annoyed')
  assert.equal(detectProactiveFeedback('好的谢谢'), null)
  assert.equal(rsiRules.normalizeProactiveOutcome('useful'), 'adopted')
  assert.equal(rsiRules.normalizeProactiveOutcome('dismissed'), 'ignored')
  assert.equal(rsiRules.normalizeProactiveOutcome('bogus'), null)

  const parsed = validateConversationReviewOutput({
    life_threads: [{ title: '准备去日本', horizon_days: 400 }],
    expression_skill: { name: '先打比方', when: '讲概念时', do: '用魔方' },
    dispatch_lessons: [{ kind: 'over_dispatch', lesson: '天气直接答' }],
  }, now)
  assert.equal(parsed.lifeThreads[0].horizonDays, 90)
  assert.equal(parsed.expressionSkill.name, '先打比方')
  assert.equal(parsed.dispatchLessons[0].kind, 'over_dispatch')
  assert.equal(validateConversationReviewOutput({}, now), null)
})

// ===========================================================================
// 闭环 1：前台开放 Skill + 前后台严格隔离 + KV Cache 稳定
// ===========================================================================

test('闭环1·前台真实发现并调用 frontdesk-* 技能；learned-* / phone-app-routing 前台不可见不可载；后台反之；目录只落一次、systemPrompt 字节不变', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-loop1-'))
  let ctx
  try {
    mkdirSync(join(dir, 'skills'), { recursive: true })
    writeFileSync(join(dir, 'skills', 'learned-meituan-order.md'), renderSkillMarkdown({
      name: 'meituan order',
      app: '美团',
      status: 'active',
      sections: { entry: '首页搜索', steps: '1. 搜索\n2. 下单', done: '出现待支付' },
    }))
    ctx = await makeRuntime(dir)
    const fdRequests = []
    let workerCatalog = ''
    const adapter = new ScriptedAdapter((options) => {
      if (isRsi(options)) return textChunks('{}')
      if (isWorker(options)) {
        workerCatalog = userTexts(options).filter((t) => t.includes('<available_skills>')).join('\n')
        if (lastIsTool(options)) return textChunks('done')
        return toolChunks([{ id: `rep-${Date.now()}`, name: 'task_report', args: { state: 'ready', message: '完成' } }])
      }
      if (!isFrontdesk(options)) return textChunks('ok')
      fdRequests.push(options)
      const tools = toolTexts(options)
      const user = lastUserText(options)
      if (!lastIsTool(options) && user.includes('群论')) {
        return toolChunks([{ id: 'fd-skill-1', name: 'skill', args: { name: 'frontdesk-plain-explainer' } }])
      }
      if (!lastIsTool(options) && user.includes('偷看')) {
        return toolChunks([{ id: 'fd-skill-2', name: 'skill', args: { name: 'learned-meituan-order' } }])
      }
      if (lastIsTool(options)) return textChunks(`讲解完毕：${tools.at(-1).slice(0, 60)}`)
      return textChunks('好的')
    })
    ctx.llm.registerAdapter(['mock'], adapter)
    const { channels } = ctx.walnut

    const t1 = await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '给我讲讲什么是群论')
    const first = fdRequests[0]
    assert.ok(first.tools.map((t) => t.name).includes('skill'), '前台必须拿到 skill 工具')
    const catalog = userTexts(first).find((t) => t.includes('<available_skills>')) ?? ''
    assert.match(catalog, /frontdesk-plain-explainer/)
    assert.match(catalog, /frontdesk-visual-explainer/)
    assert.match(catalog, /frontdesk-dispatch-judgement/)
    assert.doesNotMatch(catalog, /learned-meituan-order/, '前台目录绝不混入后台 learned-* 手机技能')
    assert.doesNotMatch(catalog, /phone-app-routing/, '前台目录绝不混入后台执行类技能')
    assert.match(lastUserText(first), /群论/, '用户原话必须是本轮最后一条消息（目录在前）')
    const loaded = toolTexts(fdRequests[1]).join('\n')
    assert.match(loaded, /看人下菜/, '前台真实加载到 frontdesk-plain-explainer 正文')
    assert.match(t1.latestReply.content, /讲解完毕/)

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '偷看一下后台的美团技能')
    const denied = toolTexts(fdRequests.at(-1)).join('\n')
    assert.match(denied, /unknown or no longer available|SKILL_NOT_FOUND/, '前台加载后台技能必须失败')

    // KV Cache：同一热窗内 systemPrompt 字节级不变，目录消息只落一次历史
    const sys0 = systemText(fdRequests[0])
    for (const req of fdRequests) assert.equal(systemText(req), sys0)
    const lastReq = fdRequests.at(-1)
    assert.equal(userTexts(lastReq).filter((t) => t.includes('<available_skills>')).length, 1, '目录不随轮次重复追加')

    // 后台 Worker：看得到 learned-* 与 phone-app-routing，看不到 frontdesk-*
    const { task } = ctx.walnut.workers.dispatchTask({ channelId: EVERYTHING_CHANNEL_ID, title: '测试后台技能', originMessage: '帮我下个单' })
    await ctx.walnut.workers.whenTaskSettled(task.id)
    assert.match(workerCatalog, /learned-meituan-order/)
    assert.match(workerCatalog, /phone-app-routing/)
    assert.doesNotMatch(workerCatalog, /frontdesk-/, '后台目录绝不混入前台表达类技能')

    const fdList = (await ctx.walnut.skills.listFor('frontdesk')).map((s) => s.name)
    const wList = (await ctx.walnut.skills.listFor('worker')).map((s) => s.name)
    assert.ok(fdList.every((n) => n.startsWith('frontdesk-')))
    assert.ok(wList.every((n) => !n.startsWith('frontdesk-')))
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

// ===========================================================================
// 闭环 2：当场纠错即时生效 → 复盘 → 做梦沉淀前台表达技能 → 回滚
// ===========================================================================

test('闭环2·"听不懂/别掉书袋"当场写入相处要求并在本轮尾部生效；复盘出表达技能候选；做梦沉淀 frontdesk-learned-*（前台可见、后台不可见）；学歪自动回滚', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-loop2-'))
  let ctx
  try {
    ctx = await makeRuntime(dir)
    const fdRequests = []
    const adapter = new ScriptedAdapter((options) => {
      if (options.purpose === 'rsi-review-conversation') {
        return textChunks(JSON.stringify({
          memory_hints: [{ text: '用户是高中生', kind: 'fact', long_term: true }],
          expression_skill: { name: '高中生讲抽象代数', when: '给他讲数学概念时', do: '先用魔方打比方再引出定义', avoid: '直接给定义', example: '群→魔方转法' },
          life_threads: [],
          dispatch_lessons: [],
        }))
      }
      if (isRsi(options)) return textChunks('{}')
      if (isFrontdesk(options)) {
        fdRequests.push(options)
        return textChunks('群是满足结合律、有单位元和逆元的代数结构。')
      }
      return textChunks('ok')
    })
    ctx.llm.registerAdapter(['mock'], adapter)
    const { channels, store } = ctx.walnut

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '给我讲讲什么是群论，我高二')
    assert.equal(store.getRapportNote().userDirectives, '')

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '听不懂，别掉书袋，讲人话')
    const wire = lastUserText(fdRequests.at(-1))
    assert.match(wire, /他刚刚在纠正你的讲法/, '纠偏必须在当前这一轮的尾部就生效')
    assert.match(wire, /大白话/)
    assert.match(wire, /frontdesk-plain-explainer/)
    assert.match(store.getRapportNote().userDirectives, /少用专业术语/, '相处要求即时落库（不等半夜）')
    assert.equal(store.listRsiSignals().filter((s) => s.kind === 'communication_complaint').length, 1)

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '还是太抽象了，看不懂')
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '懂了，这个比喻好')
    assert.equal(store.listRsiSignals().filter((s) => s.kind === 'communication_praise').length, 1)
    // 下一轮（未切窗）尾部带上最新相处方式，前缀不变
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '那子群呢')
    assert.match(lastUserText(fdRequests.at(-1)), /最新相处方式/)
    assert.equal(systemText(fdRequests.at(-1)), systemText(fdRequests[0]))

    // 纯前台对话复盘（打破仅后台任务结束才复盘）
    await ctx.walnut.rsi.reviewWorker.reviewConversation(EVERYTHING_CHANNEL_ID, { force: true })
    const drafts = store.listRsiDrafts({ status: 'pending' })
    assert.ok(drafts.some((d) => d.kind === 'conversation_feedback'))
    assert.ok(drafts.some((d) => d.kind === 'expression_skill_candidate'))

    // 夜间做梦：不受 phoneSteps 限制，沉淀成前台表达类技能
    const result = await ctx.walnut.rsi.dreamNow()
    assert.equal(result.status, 'done')
    const records = store.listSkillRecords().map((r) => r.name)
    assert.ok(records.includes('frontdesk-learned-too-abstract'), '同类吐槽 ≥2 次沉淀为模板技能')
    assert.ok(records.some((n) => n.startsWith('frontdesk-learned-') && n !== 'frontdesk-learned-too-abstract'), '复盘候选落成技能')
    const skillFile = join(dir, 'skills', 'frontdesk-learned-too-abstract.md')
    assert.ok(existsSync(skillFile))
    assert.match(readFileSync(skillFile, 'utf8'), /audience: frontdesk/)

    const fdAgent = await channels.ensureAgent(EVERYTHING_CHANNEL_ID)
    const visible = await waitFor(async () => {
      const names = (await ctx.skills.list({ scope: fdAgent })).map((s) => s.name)
      return names.includes('frontdesk-learned-too-abstract') ? names : null
    })
    assert.ok(visible, '前台能发现做梦学到的表达技能')
    const workerNames = (await ctx.skills.list({ scope: { id: 'walnut-task-x' } })).map((s) => s.name)
    assert.ok(!workerNames.some((n) => n.startsWith('frontdesk-')), '后台看不到前台表达技能')

    // 学歪自动回滚：负反馈信号陡升 → 撤回这次做梦写的前台技能文件与记录
    const run = store.getRsiRun(result.runId)
    const finish = Number(run.finishedAt)
    store.createTask({ id: 'rb-1', channelId: EVERYTHING_CHANNEL_ID, title: '样本1', status: 'ready' })
    store.createTask({ id: 'rb-2', channelId: EVERYTHING_CHANNEL_ID, title: '样本2', status: 'ready' })
    for (let i = 0; i < 20; i++) store.addRsiSignal({ kind: 'communication_complaint', createdAt: finish + 10 + i })
    for (let i = 0; i < 30; i++) store.addRsiSignal({ kind: 'communication_praise', createdAt: finish + 10 + i })
    const monitor = new WalnutRollbackMonitor(ctx, store, { skillsRoot: join(dir, 'skills'), observeMs: 60_000, minTasks: 1 })
    const evaluated = await monitor.maybeEvaluate({ now: finish + 60_000 })
    assert.equal(evaluated[0].rolledBack, true)
    assert.equal(store.getRsiRun(result.runId).rollbackStatus, 'rolled-back')
    assert.equal(existsSync(skillFile), false, '回滚删除这次做梦新建的前台技能文件')
    assert.equal(store.getSkillRecord('frontdesk-learned-too-abstract'), null)
    assert.match(store.getRapportNote().userDirectives, /少用专业术语/, '用户亲口定下的要求不随回滚丢失')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

// ===========================================================================
// 闭环 3：纯聊天 + 旁听 + 手机事件 → 记忆与阶段性生活主线（到期归档）
// ===========================================================================

test('闭环3·纯聊天即时记下"这周准备面试"并在尾部带入；旁听"下个月去日本"进主线与复盘草稿；做梦整理记忆、过期主线自动归档；新窗快照自然带入背景', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-loop3-'))
  let ctx
  try {
    ctx = await makeRuntime(dir)
    const fdRequests = []
    const adapter = new ScriptedAdapter((options) => {
      if (options.purpose === 'rsi-review-ambient') {
        return textChunks(JSON.stringify({
          memory_hints: [{ text: '用户在学日语', kind: 'fact', long_term: true }],
          life_threads: [{ title: '准备日本旅行', detail: '下月出发，要办签证', horizon_days: 40 }],
        }))
      }
      if (options.purpose === 'rsi-dream-memory') {
        return textChunks(JSON.stringify({ ops: [{ action: 'add', text: '用户在学日语', kind: 'fact', reason: '旁听' }] }))
      }
      if (isRsi(options)) return textChunks('{}')
      if (isFrontdesk(options)) fdRequests.push(options)
      return textChunks('嗯嗯')
    })
    ctx.llm.registerAdapter(['mock'], adapter)
    const { channels, store, ambient } = ctx.walnut

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '这周我在准备字节的面试，有点紧张')
    const threads = store.listActiveLifeThreads()
    assert.equal(threads.length, 1)
    assert.match(threads[0].title, /面试/)
    assert.equal(threads[0].source, 'chat')
    assert.ok(threads[0].expiresAt > Date.now() + 6 * DAY_MS && threads[0].expiresAt <= Date.now() + 7 * DAY_MS + 1000)

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '随便聊聊')
    const wire = lastUserText(fdRequests.at(-1))
    assert.match(wire, /生活主线/)
    assert.match(wire, /面试/)

    // 旁听（passive）+ 系统通知事件
    ctx.emit('walnut/events-batch', {
      events: [
        { id: 'ev-1', kind: 'ambient_speech', speaker: 'user', text: '下个月我要去日本玩一周', timestampMs: Date.now(), allowLongTermMemory: true },
        { id: 'ev-2', kind: 'notification', appName: '日历', title: '提醒', text: '周五下午体检', timestampMs: Date.now(), allowLongTermMemory: true },
      ],
    })
    const flushed = await ambient.flushBucket('test')
    assert.equal(flushed.route, 'summary')
    assert.equal(flushed.lifeThreads.length, 1, '旁听里的阶段性主线被确定性捕获')
    assert.ok(store.listActiveLifeThreads().some((t) => /日本/.test(t.title) && t.source === 'ambient'))
    await waitFor(() => store.listRsiDrafts({ status: 'pending' }).some((d) => d.kind === 'life_thread_hints'))
    assert.ok(store.listRsiDrafts({ status: 'pending' }).some((d) => d.kind === 'life_thread_hints'), '旁听复盘写入主线草稿')
    assert.ok(store.listRsiDrafts({ status: 'pending' }).some((d) => d.kind === 'memory_hints' && d.payload?.source === 'ambient'))

    // 一条已过期的主线
    const stale = store.upsertLifeThread({ title: '上周的期末考试', expiresAt: Date.now() - 1000, source: 'chat' }).thread

    const result = await ctx.walnut.rsi.dreamNow()
    assert.equal(result.status, 'done')
    assert.equal(store.getLifeThread(stale.id).status, 'archived', '到期主线自动归档')
    assert.ok(store.listActiveLifeThreads().some((t) => t.title === '准备日本旅行'), '复盘草稿主线在做梦时并入正式库')
    assert.ok(store.listActiveMemories().some((m) => m.content === '用户在学日语'), '旁听事实进入记忆')

    const snap = captureChannelSnapshot(store, store.getChannel(EVERYTHING_CHANNEL_ID))
    assert.match(snap.text, /他最近的生活主线/)
    assert.match(snap.text, /面试/)
    assert.match(snap.text, /日本/)
    assert.doesNotMatch(snap.text, /期末考试/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

// ===========================================================================
// 闭环 4 + 5b：受理分寸进化 + 派活自动带入个人条件
// ===========================================================================

test('闭环4·派活自动带入忌口；"直接说就行"/"我不是说过"即时写进受理分寸并本轮生效；做梦沉淀受理规则 + 前台受理技能，新窗快照带入', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-loop4-'))
  let ctx
  try {
    ctx = await makeRuntime(dir)
    const fdRequests = []
    let workerInitial = ''
    const adapter = new ScriptedAdapter((options) => {
      if (options.purpose === 'rsi-dream-frontdesk-skills') {
        return textChunks(JSON.stringify({
          skills: [{ name: '小事直答', when: '他问天气汇率这类简单事实时', do: '直接一句话答', avoid: '派后台' }],
          dispatch_playbook: '- 天气、汇率这类直接答\n- 点外卖一定带上忌口',
        }))
      }
      if (isRsi(options)) return textChunks('{}')
      if (isWorker(options)) {
        if (!workerInitial) workerInitial = userTexts(options).filter((t) => !t.includes('<available_skills>')).join('\n')
        if (lastIsTool(options)) return textChunks('done')
        return toolChunks([{ id: `rep-${Date.now()}`, name: 'task_report', args: { state: 'ready', message: '已下单' } }])
      }
      if (!isFrontdesk(options)) return textChunks('ok')
      fdRequests.push(options)
      const tools = toolTexts(options)
      if (!lastIsTool(options) && lastUserText(options).includes('外卖')) {
        return toolChunks([{ id: 'disp-1', name: 'task_dispatch', args: { title: '点外卖', origin_message: '帮我点个外卖当午饭' } }])
      }
      if (lastIsTool(options)) return textChunks(`已派出。${tools.at(-1)}`)
      return textChunks('好的')
    })
    ctx.llm.registerAdapter(['mock'], adapter)
    const { channels, store, workers } = ctx.walnut
    store.addMemory('我不吃香菜', { kind: 'preference' })
    store.addMemory('打车只坐专车', { kind: 'preference' })

    const t1 = await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '帮我点个外卖当午饭')
    assert.match(t1.latestReply.content, /已自动带入个人条件：我不吃香菜/)
    const task = store.listTasks({ limit: 1 })[0]
    await workers.whenTaskSettled(task.id)
    assert.match(workerInitial, /自动带入的个人条件/)
    assert.match(workerInitial, /我不吃香菜/)
    assert.doesNotMatch(workerInitial, /打车只坐专车/, '只带入跟本次诉求相关的条件')

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '这种小事你直接告诉我就行，不用派后台')
    assert.match(lastUserText(fdRequests.at(-1)), /受理\/派活方式有意见/)
    assert.match(store.getRsiNote('dispatch').userDirectives, /直接在聊天里答/)
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '我不是说过我不吃香菜吗')
    assert.match(store.getRsiNote('dispatch').userDirectives, /不吃香菜/)
    assert.equal(store.listRsiSignals().filter((s) => s.kind === 'dispatch_feedback').length, 2)
    const pending = store.listRsiDrafts({ status: 'pending' })
    assert.ok(pending.some((d) => d.kind === 'dispatch_lessons'))
    assert.ok(pending.some((d) => d.kind === 'memory_hints' && /香菜/.test(JSON.stringify(d.payload))))
    // 下一轮尾部带上最新受理分寸（前缀不动）
    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '明天几度')
    assert.match(lastUserText(fdRequests.at(-1)), /最新受理与派活分寸/)
    assert.equal(systemText(fdRequests.at(-1)), systemText(fdRequests[0]))

    const result = await ctx.walnut.rsi.dreamNow()
    assert.equal(result.status, 'done')
    const note = store.getRsiNote('dispatch')
    assert.match(note.body, /天气、汇率这类直接答/)
    assert.equal(note.rsiRunId, result.runId)
    assert.ok(existsSync(join(dir, 'skills', 'frontdesk-learned-dispatch-playbook.md')))
    assert.ok(store.listSkillRecords().some((r) => r.name.startsWith('frontdesk-learned-') && r.name !== 'frontdesk-learned-dispatch-playbook'), '模型整理出的前台受理技能落盘')
    const snap = captureChannelSnapshot(store, store.getChannel(EVERYTHING_CHANNEL_ID))
    assert.match(snap.text, /受理与派活分寸/)
    assert.match(snap.text, /天气、汇率/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

// ===========================================================================
// 闭环 5：人工接管示范 → 技能提炼；手机子 Agent 稳定带入个人偏好
// ===========================================================================

test('闭环5·用户中途人工接管示范并办成 → 复盘收技能候选（不足 3 步也收）→ 做梦写出 learned-*（标注示范来源）；手机操作子 Agent 带入忌口与 App 注意事项', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-loop5-'))
  let ctx
  try {
    const fakeBridge = {
      baseUrl: 'http://127.0.0.1:18999',
      token: 't',
      fetchImpl: undefined,
      isConfigured: () => true,
      getDeviceState: async () => null,
      callTool: async ({ tool }) => (tool === 'phone_handoff'
        ? { ok: true, text: '用户已接管完成（备注：口味选了微辣）', appName: '美团' }
        : { ok: true, text: `ok:${tool}`, appName: '美团' }),
    }
    ctx = await makeRuntime(dir, { phoneBridge: fakeBridge, enableWorkerSandbox: false })
    let subSystem = ''
    const adapter = new ScriptedAdapter((options) => {
      if (options.purpose === 'rsi-review') {
        return textChunks(JSON.stringify({
          memory_hints: [],
          skill_candidate: { name: 'meituan takeout', app: '美团', sections: { entry: '打开美团', steps: '1. 搜索店铺\n2. 口味这一步照用户的做法选', done: '出现待支付' } },
          app_lessons: [],
          skill_outcomes: [],
        }))
      }
      if (isRsi(options)) return textChunks('{}')
      if (isSub(options)) {
        subSystem = systemText(options)
        return textChunks('已打开美团首页')
      }
      if (isWorker(options)) {
        const n = toolTexts(options).length
        if (n === 0) return toolChunks([{ id: 'w1', name: 'phone_open', args: { app: '美团' } }])
        if (n === 1) return toolChunks([{ id: 'w2', name: 'phone_handoff', args: { reason: '需要你选一下口味' } }])
        if (n === 2) return toolChunks([{ id: 'w3', name: 'task_report', args: { state: 'ready', message: '已下单' } }])
        return textChunks('done')
      }
      return textChunks('ok')
    })
    ctx.llm.registerAdapter(['mock'], adapter)
    const { store, workers } = ctx.walnut
    store.addMemory('我不吃香菜', { kind: 'preference' })
    store.upsertAppNote({ app: '美团', body: '- 下单前先关掉红包弹窗', status: 'active' })

    const { task } = workers.dispatchTask({ channelId: EVERYTHING_CHANNEL_ID, title: '美团点外卖', originMessage: '帮我在美团点一份牛肉面外卖' })
    const settled = await workers.whenTaskSettled(task.id)
    assert.equal(settled.status, 'ready')
    const traces = store.listPhoneTraces(task.id)
    assert.deepEqual(traces.map((t) => t.tool), ['phone_open', 'phone_handoff', 'user_demo'])
    assert.match(traces[2].target, /口味选了微辣/)

    await waitFor(() => store.listRsiDrafts({ status: 'pending' }).some((d) => d.kind === 'skill_candidate'))
    await ctx.walnut.rsi.reviewWorker.drainNow()
    const candidate = store.listRsiDrafts({ status: 'pending' }).find((d) => d.kind === 'skill_candidate')
    assert.ok(candidate, '人工接管示范后办成：即使自动步骤只有 1 步也收技能候选')
    assert.equal(candidate.payload.origin, 'handoff-demo')

    const result = await ctx.walnut.rsi.dreamNow()
    assert.equal(result.status, 'done')
    const file = join(dir, 'skills', 'learned-meituan-takeout.md')
    assert.ok(existsSync(file))
    const body = readFileSync(file, 'utf8')
    assert.match(body, /origin: handoff-demo/)
    assert.match(body, /亲手接管示范/)
    assert.match(body, /自动带入的个人条件/)

    // 手机操作子 Agent：个人条件 + App 注意事项稳定带入
    const out = await workers.runPhoneOperatorSubagent(store.getTask(task.id), { goal: '在美团点一份牛肉面' }, null, {})
    assert.equal(out.ok, true)
    assert.match(subSystem, /个人条件/)
    assert.match(subSystem, /我不吃香菜/)
    assert.match(subSystem, /红包弹窗/)
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

// ===========================================================================
// 闭环 6：主动提醒「采纳 / 忽略 / 嫌烦」→ 主动开口策略收敛（含做梦与回滚、HTTP 反馈）
// ===========================================================================

test('闭环6·主动提醒被骂"别烦" → 当场静音、下一次不再弹通知；采纳/忽略也计入；做梦重算策略且可回滚；HTTP 反馈接口', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'walnut-loop6-'))
  let ctx
  let srv
  try {
    ctx = await makeRuntime(dir)
    const fdRequests = []
    const adapter = new ScriptedAdapter((options) => {
      if (isRsi(options)) return textChunks('{}')
      if (isFrontdesk(options)) {
        fdRequests.push(options)
        return textChunks('你就说：我们下周一前给方案。')
      }
      return textChunks('ok')
    })
    ctx.llm.registerAdapter(['mock'], adapter)
    const { store, ambient, channels, rsi } = ctx.walnut
    ambient.updateConfig({ mode: 'tactical' })

    const nextCue = () => new Promise((resolve) => {
      const off = ctx.on('walnut/ambient-cue', (cue) => { off(); resolve(cue) })
    })
    let cueP = nextCue()
    ctx.emit('walnut/events-batch', { events: [{ id: 'o1', kind: 'ambient_speech', speaker: 'other', text: '你们到底什么时候给方案', timestampMs: Date.now() }] })
    const cue1 = await cueP
    assert.ok(cue1.id)
    assert.equal(cue1.notify, true)
    assert.equal(store.getProactiveEvent(cue1.id).outcome, null)

    await channels.sendAndWait(EVERYTHING_CHANNEL_ID, '别烦我，烦死了')
    assert.equal(store.getProactiveEvent(cue1.id).outcome, 'annoyed')
    assert.equal(rsi.coach.getProactivePolicy().level, 'muted', '嫌烦当场收敛为静音')
    assert.match(lastUserText(fdRequests.at(-1)), /嫌你主动打扰/)
    assert.equal(store.listRsiSignals().filter((s) => s.kind === 'proactive_annoyed').length, 1)

    cueP = nextCue()
    ctx.emit('walnut/events-batch', { events: [{ id: 'o2', kind: 'ambient_speech', speaker: 'other', text: '那价格能不能再降', timestampMs: Date.now() }] })
    const cue2 = await cueP
    assert.equal(cue2.notify, false, '静音期内主动触达不再弹系统通知')
    assert.equal(cue2.notifyReason, 'muted')
    assert.equal(store.getProactiveEvent(cue2.id).notified, false)

    // 采纳 + 忽略（划走/超时）
    store.recordProactiveEvent({ cueId: 'cue-adopt', channelId: EVERYTHING_CHANNEL_ID, trigger: 'tactical', headline: 'x' })
    assert.equal(rsi.proactiveFeedback('cue-adopt', 'useful').outcome, 'adopted')
    store.recordProactiveEvent({ cueId: 'cue-old', channelId: EVERYTHING_CHANNEL_ID, trigger: 'tactical', headline: 'y', createdAt: Date.now() - 2 * 60 * 60 * 1000 })
    assert.equal(rsi.coach.sweepIgnored(), 1, '超过 30 分钟没理的记为忽略（刚发生的静音期那条还在观察窗口内）')
    assert.equal(store.getProactiveEvent('cue-old').outcome, 'ignored')
    assert.ok(store.listRsiSignals().some((s) => s.kind === 'proactive_ignored'))
    assert.ok(store.listRsiSignals().some((s) => s.kind === 'proactive_adopted'))

    // 做梦重算策略（带 run 标记）→ 回滚恢复做梦前的策略
    const before = store.getKv(PROACTIVE_POLICY_KEY)
    const result = await rsi.dreamNow()
    assert.equal(result.status, 'done')
    const dreamed = store.getKv(PROACTIVE_POLICY_KEY)
    assert.equal(dreamed.level, 'muted')
    assert.notEqual(dreamed.computedAt, before.computedAt)
    const finish = Number(store.getRsiRun(result.runId).finishedAt)
    store.createTask({ id: 'rb6', channelId: EVERYTHING_CHANNEL_ID, title: 's', status: 'ready' })
    for (let i = 0; i < 12; i++) store.addRsiSignal({ kind: 'proactive_annoyed', createdAt: finish + 5 + i })
    const monitor = new WalnutRollbackMonitor(ctx, store, { skillsRoot: join(dir, 'skills'), observeMs: 60_000, minTasks: 1 })
    const evaluated = await monitor.maybeEvaluate({ now: finish + 60_000 })
    assert.equal(evaluated[0].rolledBack, true)
    assert.equal(store.getKv(PROACTIVE_POLICY_KEY).computedAt, before.computedAt, '回滚把主动策略恢复成做梦前的版本')
  } finally {
    if (ctx) await ctx.walnut.dispose()
    rmSync(dir, { recursive: true, force: true })
  }

  // HTTP 反馈接口
  const dir2 = mkdtempSync(join(tmpdir(), 'walnut-loop6-http-'))
  try {
    srv = await startWalnutServer(withMockLlmServerOptions({
      host: '127.0.0.1',
      port: 0,
      dbPath: join(dir2, 'walnut.db'),
      sessionsDir: join(dir2, 'sessions'),
    }))
    srv.ctx.walnut.store.recordProactiveEvent({ cueId: 'cue-api', channelId: EVERYTHING_CHANNEL_ID, trigger: 'tactical', headline: 'h' })
    const res = await fetch(`${srv.url}/api/proactive/feedback`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ cueId: 'cue-api', outcome: 'annoyed' }),
    })
    assert.equal(res.status, 200)
    const body = await res.json()
    assert.equal(body.outcome, 'annoyed')
    assert.equal(body.policy.level, 'muted')
    const bad = await fetch(`${srv.url}/api/proactive/feedback`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ cueId: 'nope', outcome: 'annoyed' }),
    })
    assert.equal(bad.status, 404)
    const status = await fetch(`${srv.url}/api/rsi/status`).then((r) => r.json())
    assert.equal(status.proactivePolicy.level, 'muted')
    assert.ok(Array.isArray(status.lifeThreads))
  } finally {
    if (srv) await srv.close()
    rmSync(dir2, { recursive: true, force: true })
  }
})
