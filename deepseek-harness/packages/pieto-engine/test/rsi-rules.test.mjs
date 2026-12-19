import test from 'node:test'
import assert from 'node:assert/strict'

import {
  accumulateEvidence,
  classifyMemoryKind,
  clampStateTtl,
  DAY_MS,
  decorateSkillBody,
  DEFAULT_STATE_TTL_MS,
  evidenceSimilarity,
  groupAppLessons,
  isCorrectionUtterance,
  isMemoryExpired,
  isSameEvidence,
  isWithinDreamWindow,
  MAX_STATE_TTL_MS,
  mergeAppLessons,
  normalizeMemoryText,
  normalizeSkillOutcome,
  promotedKind,
  renderSkillMarkdown,
  sanitizeText,
  shouldArchiveSkill,
  shouldDream,
  shouldPromoteToLongTerm,
  shouldRollback,
  skillFolderName,
  transitionSkillStatus,
  TRIAL_SKILL_NOTICE,
  validateConflictIds,
  validateDreamOps,
  validateReviewOutput,
} from '../src/rsi/rules.mjs'

test('记忆归一化与证据比对：同义句归一后仍能认出是同一条', () => {
  assert.equal(normalizeMemoryText('少吃辛辣，清淡一点。'), '少吃辛辣清淡一点')
  assert.ok(evidenceSimilarity('这两天上火，吃清淡一点', '这两天上火，吃清淡一点') === 1)
  assert.ok(isSameEvidence('最近胃不好，尽量清淡', '最近胃不好，尽量清淡些'))
  assert.ok(!isSameEvidence('最近胃不好，尽量清淡', '周末去看电影'))
})

test('一次性要求只能是短期状态；说得绝对才算长期偏好', () => {
  assert.equal(classifyMemoryKind({ text: '这两天上火，吃清淡一点' }), 'state')
  assert.equal(classifyMemoryKind({ text: '我今天要早睡' }), 'state')
  assert.equal(classifyMemoryKind({ text: '以后回答都先给结论' }), 'preference')
  assert.equal(classifyMemoryKind({ text: '我习惯用中文' }), 'preference')
  assert.equal(classifyMemoryKind({ text: '用户养了一只猫', hintKind: 'fact' }), 'fact')
  assert.equal(classifyMemoryKind({ text: '用户养了一只猫', hintKind: 'fact', longTermHint: false }), 'state')
})

test('短期状态 TTL 有默认值与硬上限', () => {
  assert.equal(clampStateTtl(undefined), DEFAULT_STATE_TTL_MS)
  assert.equal(clampStateTtl(30 * DAY_MS), MAX_STATE_TTL_MS)
  assert.equal(clampStateTtl(-5), DEFAULT_STATE_TTL_MS)
})

test('证据门槛：≥3 次且跨 ≥2 天才允许升级为长期记忆', () => {
  const start = Date.parse('2026-01-01T10:00:00Z')
  let evidence = { evidenceCount: 0, firstEvidenceAt: null, lastEvidenceAt: null }
  evidence = accumulateEvidence(evidence, start)
  assert.equal(evidence.evidenceCount, 1)
  assert.equal(shouldPromoteToLongTerm(evidence), false)
  evidence = accumulateEvidence(evidence, start + 6 * 60 * 60 * 1000)
  assert.equal(evidence.evidenceCount, 2)
  assert.equal(shouldPromoteToLongTerm(evidence), false)
  // 第 3 次仍在同一天：次数够了但跨度不够
  evidence = accumulateEvidence(evidence, start + 8 * 60 * 60 * 1000)
  assert.equal(evidence.evidenceCount, 3)
  assert.equal(shouldPromoteToLongTerm(evidence), false)
  evidence = accumulateEvidence(evidence, start + 2 * DAY_MS)
  assert.equal(shouldPromoteToLongTerm(evidence), true)
  assert.equal(promotedKind('state'), 'preference')
  assert.equal(promotedKind('fact'), 'fact')
})

test('到期判断与敏感信息脱敏', () => {
  const now = Date.parse('2026-01-10T00:00:00Z')
  assert.equal(isMemoryExpired({ expiresAt: now - 1 }, now), true)
  assert.equal(isMemoryExpired({ expiresAt: now + 1000 }, now), false)
  assert.equal(isMemoryExpired({ expiresAt: null }, now), false)

  assert.equal(sanitizeText('我的手机号是 13800138000'), '我的手机号是 <已脱敏>')
  assert.equal(sanitizeText('邮箱 a.b@example.com'), '邮箱 <已脱敏>')
  assert.ok(sanitizeText('长'.repeat(300), { maxChars: 20 }).length <= 21)
})

test('纠正类话术识别', () => {
  assert.equal(isCorrectionUtterance('不对，我要的是明天的'), true)
  assert.equal(isCorrectionUtterance('重新来一遍'), true)
  assert.equal(isCorrectionUtterance('帮我查下明天天气'), false)
})

test('技能状态流转：试用→转正→（最近 3 次里 2 次失败）停用→按时间归档', () => {
  const now = Date.parse('2026-02-01T00:00:00Z')
  assert.equal(normalizeSkillOutcome('timeout'), null)
  assert.equal(normalizeSkillOutcome('用户取消'), null)

  let record = { status: 'trial', successCount: 0, failCount: 0, outcomes: [], lastOutcomeAt: null, archivedAt: null }
  let next = transitionSkillStatus(record, 'ok', now)
  assert.equal(next.status, 'active')
  assert.equal(next.successCount, 1)

  record = { status: 'trial', successCount: 0, failCount: 0, outcomes: [], lastOutcomeAt: null, archivedAt: null }
  next = transitionSkillStatus(record, 'failed', now)
  assert.equal(next.status, 'trial')
  record = { ...record, ...next }
  next = transitionSkillStatus(record, 'ok', now + 1000)
  assert.equal(next.status, 'trial', '一次成功一次失败：最近 3 次里失败只有 1 次，仍留在试用')
  record = { ...record, ...next }
  next = transitionSkillStatus(record, 'failed', now + 2000)
  assert.equal(next.status, 'paused')

  // 超时/网络/取消不算不灵：直接忽略，不推进任何计数
  const ignored = transitionSkillStatus({ ...record, status: 'active' }, 'timeout', now + 3000)
  assert.equal(ignored.status, 'active')

  // 停用超过 14 天 → 归档
  assert.equal(shouldArchiveSkill({ status: 'paused', archivedAt: now, lastOutcomeAt: now }, now + 15 * DAY_MS), true)
  assert.equal(shouldArchiveSkill({ status: 'paused', archivedAt: now, lastOutcomeAt: now }, now + 13 * DAY_MS), false)
  // 60 天没用过 → 归档
  assert.equal(shouldArchiveSkill({ status: 'active', archivedAt: null, lastOutcomeAt: now }, now + 61 * DAY_MS), true)
})

test('技能五段式正文与试用提示', () => {
  const markdown = renderSkillMarkdown({
    name: '美团下单',
    app: '美团',
    status: 'trial',
    sections: {
      entry: '从首页搜索框进入',
      steps: '1. 搜索\n2. 选择门店\n3. 提交订单',
      pitfalls: '下单前有弹窗要关掉',
      done: '订单页出现「待支付」',
      stop: '需要付款时停下交给用户',
    },
  })
  assert.ok(markdown.includes('## 入口'))
  assert.ok(markdown.includes('## 容易出错的地方'))
  assert.ok(markdown.includes('## 怎样算办成'))
  assert.ok(markdown.includes('## 什么时候停下交给你'))
  assert.ok(markdown.includes(TRIAL_SKILL_NOTICE))
  assert.equal(skillFolderName('Meituan 下单 Verify'), 'learned-meituan-verify')
  assert.match(skillFolderName('美团下单'), /^learned-[a-z0-9]{4,10}$/)
  assert.ok(decorateSkillBody('正文', 'active').includes('正文'))
  assert.ok(!decorateSkillBody('正文', 'active').includes(TRIAL_SKILL_NOTICE))
})

test('App 教训合并去重', () => {
  const body = mergeAppLessons('- 下单前有弹窗要关掉', ['收货地址要检查', '下单前有弹窗要关掉'])
  assert.equal(body.split('\n').length, 2)
  const grouped = groupAppLessons([
    { app: '美团', lesson: 'A' },
    { app: '美团', lesson: 'B' },
    { app: '支付宝', lesson: 'C' },
  ])
  assert.deepEqual([...grouped.get('美团')], ['A', 'B'])
})

test('做梦窗口：普通窗口与跨零点窗口都能判对', () => {
  const at = (hour) => new Date(2026, 2, 1, hour, 30, 0).getTime()
  assert.equal(isWithinDreamWindow(at(3), { startHour: 0, endHour: 8 }), true)
  assert.equal(isWithinDreamWindow(at(9), { startHour: 0, endHour: 8 }), false)
  assert.equal(isWithinDreamWindow(at(23), { startHour: 23, endHour: 7 }), true)
  assert.equal(isWithinDreamWindow(at(6), { startHour: 23, endHour: 7 }), true)
  assert.equal(isWithinDreamWindow(at(12), { startHour: 23, endHour: 7 }), false)
})

test('开跑条件：窗口/充电/息屏/闲置/网络/无活跃任务/今天没做过 必须全部满足', () => {
  const now = new Date(2026, 2, 1, 3, 0, 0).getTime()
  const idleState = { charging: true, screenOn: false, network: true, idle: true }

  assert.equal(shouldDream({ now, deviceState: idleState }).go, true)

  const base = { now, deviceState: idleState }
  assert.equal(shouldDream({ ...base, deviceState: null }).go, false)
  assert.equal(shouldDream({ ...base, deviceState: null }).reason, 'no-device-state')
  assert.equal(shouldDream({ ...base, deviceState: { ...idleState, charging: false } }).reason, 'not-charging')
  assert.equal(shouldDream({ ...base, deviceState: { ...idleState, screenOn: true } }).reason, 'screen-on')
  assert.equal(shouldDream({ ...base, deviceState: { ...idleState, network: false } }).reason, 'offline')
  assert.equal(shouldDream({ ...base, deviceState: { ...idleState, idle: false, lastInteractionAt: now - 1000 } }).reason, 'not-idle')
  assert.equal(shouldDream({ ...base, hasActiveWork: true }).reason, 'active-work')
  assert.equal(shouldDream({ ...base, lastDreamDayKey: '2026-3-1' }).reason, 'already-dreamed-today')

  const daytime = new Date(2026, 2, 1, 14, 0, 0).getTime()
  assert.equal(shouldDream({ now: daytime, deviceState: idleState }).reason, 'outside-window')

  // 48 小时兜底：只放宽时间窗口，仍需真实设备状态 + 充电 + 有网 + 闲置
  const lastDream = daytime - 49 * 60 * 60 * 1000
  assert.equal(shouldDream({ now: daytime, deviceState: idleState, lastDreamFinishedAt: lastDream }).reason, 'fallback-48h')
  assert.equal(shouldDream({ now: daytime, deviceState: null, lastDreamFinishedAt: lastDream }).go, false)
  assert.equal(shouldDream({ now: daytime, deviceState: null, lastDreamFinishedAt: lastDream }).reason, 'no-device-state')
  assert.equal(
    shouldDream({
      now: daytime,
      deviceState: { ...idleState, network: false },
      lastDreamFinishedAt: lastDream,
    }).go,
    false,
  )
  assert.equal(
    shouldDream({
      now: daytime,
      deviceState: { ...idleState, network: false },
      lastDreamFinishedAt: lastDream,
    }).reason,
    'offline',
  )
  assert.equal(
    shouldDream({
      now: daytime,
      deviceState: { ...idleState, charging: false },
      lastDreamFinishedAt: lastDream,
    }).reason,
    'fallback-not-ready',
  )
})

test('回滚判定：样本 ≥5 且信号上升超过 50% 才算学歪', () => {
  assert.deepEqual(shouldRollback({ currentTasks: 4, currentSignals: 8 }).rollback, false)
  const rose = shouldRollback({ baselineTasks: 10, baselineSignals: 4, currentTasks: 6, currentSignals: 6 })
  assert.equal(rose.rollback, true)
  assert.ok(Math.abs(rose.baselineRate - 0.4) < 1e-9)
  assert.equal(shouldRollback({ baselineTasks: 10, baselineSignals: 4, currentTasks: 6, currentSignals: 3 }).rollback, false)
  assert.equal(shouldRollback({ baselineTasks: 10, baselineSignals: 0, currentTasks: 6, currentSignals: 0 }).rollback, false)
})

test('复盘输出校验：不合格整批丢弃，垃圾字段被剔除', () => {
  assert.equal(validateReviewOutput(null), null)
  assert.equal(validateReviewOutput({ memory_hints: [] }), null)

  const parsed = validateReviewOutput({
    memory_hints: [
      { text: '这两天上火，吃清淡一点', kind: 'state', long_term: false },
      { text: '   ' },
    ],
    skill_candidate: { name: '美团下单', sections: { entry: '首页搜索', steps: '1. 搜索' } },
    app_lessons: [{ app: '美团', lesson: '下单前有弹窗要关掉' }, { app: '', lesson: 'x' }],
    skill_outcomes: [{ name: 'learned-美团下单', outcome: 'failed' }, { name: 'x', outcome: 'timeout' }],
  })
  assert.equal(parsed.memoryHints.length, 1)
  assert.equal(parsed.memoryHints[0].kind, 'state')
  assert.equal(parsed.skillCandidate.name, '美团下单')
  assert.equal(parsed.appLessons.length, 1)
  assert.deepEqual(parsed.skillOutcomes, [{ name: 'learned-美团下单', outcome: 'failed' }])
})

test('做梦操作校验与冲突 id 白名单', () => {
  const ops = validateDreamOps({
    ops: [
      { action: 'add', text: '主人喜欢先看结论', kind: 'preference' },
      { action: 'explode', text: 'x' },
      { action: 'archive', id: 3 },
    ],
  })
  assert.deepEqual(ops.map((op) => op.action), ['add', 'archive'])
  assert.deepEqual(validateConflictIds({ conflicting_ids: [1, 2, 'x'] }, [1]), [1])
})
