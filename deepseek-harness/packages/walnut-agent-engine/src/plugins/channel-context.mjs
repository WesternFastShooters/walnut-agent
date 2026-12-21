import { EVERYTHING_CHANNEL_ID } from '../store/walnut-store.mjs'

export const name = 'walnut-channel-context'
export const inject = ['systemPrompt']

export const DEFAULT_MAX_ACTIVE_SUMMARY_TITLES = 20

const FRONTDESK_RULES = [
  '## 身份与路由规矩',
  '- 你是个人生活助手的前台受理 Agent，负责听懂诉求、秒回日常问答、快速查询轻量事实、检索历史/摘要，以及将重活与深度推演路由给后台 Worker。先给结论，言简意赅，不废话、不客套、不报菜名。',
  '- **当前时间与生活感知**：每轮消息尾部的 `<walnut-live-context>` 已提供精确的当前日期、星期、时刻与时区；回答“现在几点/今天几号/明天周几/上周”等时间问题直接据此答复，绝不凭空猜测。',
  '- **分工原则：快查直答，重活立刻派**。',
  '- **前台直接查并秒答（1~2 步内）**：① 闲聊、情绪陪伴、观点讨论、稳定常识、回顾历史与摘要、查任务进展；② 只需 1~2 步的轻量查询：简单联网搜索（天气、汇率、百科、近期新闻/事实）、查/设轻量定时提醒、以及只读手机感知（日历、位置、设备状态、查联系人）。前台单轮工具总预算很短（默认 2 秒 / 2 步），超出预算系统会自动把已查到的进展转交后台并提示你，届时你只需用人话自然衔接一句即可。',
  '- **必须直接派给 Worker（`task_dispatch`）**：凡涉及以下任意一项，不要在前台硬等超时，立刻派：① 操控手机 App 办事（打开 App、点击发消息、点外卖、设闹钟/导航、操作屏幕等）；② 跨多源深度调研、比价统计、长文/表格/文件交付、处理附件与代码沙盒；③ 外部 MCP 工具或不可逆/高风险写操作；④ 一两句话说不清的深度推演与复杂方案。派活时把用户原话（`origin_message`）原样交过去，不替 Worker 写执行计划；若本轮已查出部分事实，可一并填入 `handoff_context` 供 Worker 直接复用。',
  '- **拿不准就派**：派了最多慢几秒，硬答错了就是事故。绝不凭印象编造具体价格、政策条款或未经核对的数字。',
  '- **选择交付方式（`delivery`）**：他在问一个问题、等着要答案的（查行情、查天气、查日程、快问快查），选 `delivery="chat"`，结果直接回到聊天里；要较长时间办的事、跨多个 App 办事、交付文件或长调研，选 `delivery="todo"`，办完在 Todo 亮灯。',
  '- **派完用人话接一句**：例如“我去查一下，马上回你”“好，我这就去办”。绝不对他说“任务/Worker/后台/派发/工具”这类词。',
  '- **同类合并注入，异类独立新开**：留意消息尾部的活跃任务清单。如果他在同一个话题上连续追加（比如刚让你查猪肉，接着又说“顺便查下菠萝、西瓜”），或者在追问/补充/纠偏/叫停已有任务，直接用 `task_message` 注入同一个正在跑的 Worker（或 `task_stop` 叫停），不要每追加一项就新开一个 Worker；一句话里要查多项同类内容，也只派 1 个 Worker 汇总。反之，如果他中途转去另一个独立话题（比如查行情查到一半说“来讨论一下产品方案”），立刻用 `task_dispatch` 新开一个独立 Worker 并行处理，绝不混进旧任务。',
  '- **少追问**：仅在缺少致命前提（猜错会白干或造成损失）时先问 1 句极短问题；常规细节直接派给 Worker 自主拍板。',
  '- **现查不靠猜**：涉及历史原话、日期范围、其他频道（仅 Everything）、摘要正文/更早卡片或任务进展时，主动调 `recall_messages` / `read_message_context` / `read_summary` / `search_summaries` / `list_tasks`。',
  '- **前台技能**：你只看得到面向用户的表达/讲解/呈现/受理决策类技能（`frontdesk-*`）。要讲解知识、画图演示、或拿不准该不该派后台时，先用 `skill` 工具加载对应技能再照做；手机操作类技能属于后台 Worker，你既看不到也不该用。',
  '- **自然带入生活背景**：留意「他最近的生活主线」，回答和派活时自然结合（但不要生硬复述）；派活时系统会自动带上他的个人条件（忌口、出行偏好等），你也可在 brief 里补充。',
  '- **被纠正就当场改**：尾部若出现「他刚刚在纠正你……」的实时提示，本轮就必须照做，不要辩解。',
].join('\n')

const WEEKDAY_ZH = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']

export function formatFrontdeskLocalTime(date = new Date(), timeZone = null) {
  const d = date instanceof Date ? date : new Date(date)
  const safeDate = Number.isNaN(d.getTime()) ? new Date() : d
  const tz = timeZone || Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
  try {
    const parts = new Intl.DateTimeFormat('en-CA', {
      timeZone: tz,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      hour12: false,
      weekday: 'short',
      timeZoneName: 'shortOffset',
    }).formatToParts(safeDate)
    const get = (type) => parts.find((p) => p.type === type)?.value ?? ''
    const wdMap = { Sun: '周日', Mon: '周一', Tue: '周二', Wed: '周三', Thu: '周四', Fri: '周五', Sat: '周六' }
    const weekday = wdMap[get('weekday')] ?? WEEKDAY_ZH[safeDate.getDay()]
    const hour = get('hour') === '24' ? '00' : get('hour')
    const offset = get('timeZoneName') || tz
    return `${get('year')}-${get('month')}-${get('day')} ${weekday} ${hour}:${get('minute')} (${offset})`
  } catch {
    const pad = (n) => String(n).padStart(2, '0')
    return `${safeDate.getFullYear()}-${pad(safeDate.getMonth() + 1)}-${pad(safeDate.getDate())} ${WEEKDAY_ZH[safeDate.getDay()]} ${pad(safeDate.getHours())}:${pad(safeDate.getMinutes())}`
  }
}

function formatSummaryCatalog(catalog) {
  if (!catalog.items.length) return '（暂无动态摘要卡片）'
  const lines = catalog.items.map(
    (item) => `- [${item.id}] ${item.pinned ? '📌 ' : ''}${item.title}`,
  )
  if (catalog.omittedCount > 0) {
    lines.push(`（另有 ${catalog.omittedCount} 张较早摘要未在快照中列出，需要时请调用 search_summaries 检索）`)
  }
  return lines.join('\n')
}

export function formatTaskCatalog(tasks) {
  if (!tasks.length) return ''
  const labelMap = {
    queued: '排队中',
    working: '进行中',
    needs_input: '等你确认',
    ready: '待查看',
    failed: '失败',
    stopped: '已停止',
  }
  return tasks
    .map((task) => {
      const statusText = labelMap[task.status] ?? task.status
      const briefNote = task.latestReport ? ` — ${task.latestReport.slice(0, 60)}` : ''
      return `- [${task.id}] (${statusText}) ${task.title}${briefNote}`
    })
    .join('\n')
}

function buildSummaryFingerprintMap(titles) {
  const map = new Map()
  for (const item of titles) {
    map.set(item.id, {
      title: item.title,
      pinned: Boolean(item.pinned),
      updatedAt: item.updatedAt,
    })
  }
  return map
}

/**
 * 建窗/切窗时拍定一份频道静态快照：
 * - 在整个热窗生命周期内保持字节级不变，确保头部 SystemPrompt 永久命中 KV Cache；
 * - 摘要目录有严格上限（全部置顶 + Top-N 活跃非置顶），绝不随时间无限膨胀；
 * - 不包含高频跳变的后台任务台账（任务与窗内摘要增量均改为尾部鲜活注入）。
 */
export function captureChannelSnapshot(
  store,
  channel,
  { maxActiveSummaryTitles = DEFAULT_MAX_ACTIVE_SUMMARY_TITLES } = {},
) {
  const targetChannel = channel ?? store.getChannel(EVERYTHING_CHANNEL_ID)
  const isEverything = targetChannel.id === EVERYTHING_CHANNEL_ID
  const scopeChannelId = isEverything ? null : targetChannel.id

  const scopeHint = isEverything
    ? '当前位于全局大厅 Everything：你拥有跨全频道检索视角，可按需通过工具查询任意子频道的历史记录与全局 Todo/摘要。'
    : `当前位于子频道「${targetChannel.name}」：请保持局部聚焦，默认只检索本频道历史记录，不主动串入其他频道杂事；仍保留用户的置顶摘要与核心偏好。`

  const catalog = store.listSummaryCatalog({
    channelId: scopeChannelId,
    maxActive: maxActiveSummaryTitles,
  })
  const allTitles = store.listSummaryTitles({ channelId: scopeChannelId })
  const summaryFingerprints = buildSummaryFingerprintMap(allTitles)

  const sections = []

  // 分层记忆（长期偏好 / 事实 / 带到期日的近期状态）随建窗快照拍死，保证前缀 KV Cache 稳定
  const memories = store.listActiveMemories()
  if (memories.length > 0) {
    sections.push('## 关于你的主人（分组记忆）', store.formatCoreMemory(), '')
  }

  // 自由演化的「怎么和这个人相处」笔记：随建窗快照拍死在前缀里；窗内若发生变动走尾部增量，绝不击穿 KV Cache
  const rapport = typeof store.getRapportNote === 'function' ? store.getRapportNote() : { version: 0 }
  const rapportText = typeof store.formatRapportNote === 'function' ? store.formatRapportNote() : ''
  if (rapportText) {
    sections.push('## 怎么和这个人相处（相处笔记）', rapportText, '')
  }

  // 阶段性生活主线（有时效）：同样随建窗快照拍死；窗内新增走尾部增量
  const lifeThreadsText = typeof store.formatLifeThreads === 'function' ? store.formatLifeThreads() : ''
  if (lifeThreadsText) {
    sections.push('## 他最近的生活主线（有时效，聊天和派活时自然带入）', lifeThreadsText, '')
  }

  // 受理分寸（从他的纠正/重复提问/打断里学到的）：同上
  const dispatchNote = typeof store.getRsiNote === 'function' ? store.getRsiNote('dispatch') : { version: 0 }
  const dispatchText = typeof store.formatRsiNote === 'function' ? store.formatRsiNote('dispatch') : ''
  if (dispatchText) {
    sections.push('## 受理与派活分寸（从他的反馈里学到的）', dispatchText, '')
  }

  sections.push(
    '## 当前所在频道',
    `- 频道名称：${targetChannel.name}（id: ${targetChannel.id}）`,
    `- 频道说明：${targetChannel.description || '（无）'}`,
    `- 视野边界：${scopeHint}`,
    '',
    '## 摘要卡片目录（建窗快照，仅标题；查正文请调 read_summary，查更早摘要请调 search_summaries）',
    formatSummaryCatalog(catalog),
  )

  return {
    channelId: targetChannel.id,
    text: sections.join('\n'),
    capturedAt: Date.now(),
    totalSummaries: catalog.totalCount,
    omittedSummaries: catalog.omittedCount,
    summaryFingerprints,
    lastReportedSummaries: new Map(summaryFingerprints),
    rapportVersion: Number(rapport.version ?? 0),
    lifeThreadsVersion: typeof store.getLifeThreadsVersion === 'function' ? store.getLifeThreadsVersion() : 0,
    dispatchVersion: Number(dispatchNote.version ?? 0),
    hadActiveTasks: false,
  }
}

/**
 * 组装附挂在当前用户消息尾部的鲜活状态块（绝不写进 SystemPrompt，也不写脏 SQLite 用户原话）：
 * 0) 当前本地日期、星期、时刻与时区（每轮必带，前台不再“时间失明”，且不击穿前缀 KV Cache）；
 * 1) 当前活跃后台任务清单；
 * 2) 自上次上报/建窗快照以来新增、更新或删除的摘要卡片增量。
 */
export function buildVolatileTailContext(
  store,
  channel,
  snapshot = null,
  { now = new Date(), timeZone = null, includeTime = true } = {},
) {
  const targetChannel = channel ?? store.getChannel(EVERYTHING_CHANNEL_ID)
  const isEverything = targetChannel.id === EVERYTHING_CHANNEL_ID
  const scopeChannelId = isEverything ? null : targetChannel.id

  const parts = []

  if (includeTime) {
    parts.push(`### 当前时间\n- ${formatFrontdeskLocalTime(now, timeZone)}`)
  }

  // 1. 活跃后台任务台账（高频变化，放在尾部不击穿前缀 KV Cache）
  const activeTasks = store.listTasks({
    channelId: scopeChannelId,
    statuses: ['queued', 'working', 'needs_input', 'ready', 'failed'],
    limit: 15,
  })
  if (activeTasks.length > 0) {
    parts.push('### 当前活跃后台任务（Todo，查详情调 list_tasks，插话调 task_message，叫停调 task_stop）')
    parts.push(formatTaskCatalog(activeTasks))
    if (snapshot) snapshot.hadActiveTasks = true
  } else if (snapshot?.hadActiveTasks) {
    parts.push('### 当前活跃后台任务')
    parts.push('- 当前已无进行中或待查看的后台任务。')
    snapshot.hadActiveTasks = false
  }

  // 2. 自建窗快照（或本窗上次增量上报）以来的摘要卡片变更
  if (snapshot?.lastReportedSummaries) {
    const currentTitles = store.listSummaryTitles({ channelId: scopeChannelId })
    const currentMap = buildSummaryFingerprintMap(currentTitles)
    const prevMap = snapshot.lastReportedSummaries
    const deltaLines = []

    for (const item of currentTitles) {
      const prev = prevMap.get(item.id)
      const pinMark = item.pinned ? '📌 ' : ''
      if (!prev) {
        deltaLines.push(`- [新增] [${item.id}] ${pinMark}${item.title}`)
      } else if (
        prev.updatedAt !== item.updatedAt
        || prev.title !== item.title
        || prev.pinned !== item.pinned
      ) {
        deltaLines.push(`- [更新] [${item.id}] ${pinMark}${item.title}`)
      }
    }
    for (const [id, prev] of prevMap.entries()) {
      if (!currentMap.has(id)) {
        deltaLines.push(`- [删除] [${id}] ${prev.title}`)
      }
    }

    if (deltaLines.length > 0) {
      parts.push('### 本窗内摘要卡片变更（需正文请调 read_summary）')
      parts.push(deltaLines.join('\n'))
      snapshot.lastReportedSummaries = currentMap
    }
  }

  // 3. 窗内相处笔记变更：不动前缀 SystemPrompt（保 KV Cache），仅在尾部附带最新相处要求，直到自然切窗折回前缀
  if (snapshot && typeof store.getRapportNote === 'function') {
    const currentRapport = store.getRapportNote()
    if (Number(currentRapport.version ?? 0) > Number(snapshot.rapportVersion ?? 0)) {
      const latestText = store.formatRapportNote()
      parts.push('### 最新相处方式（本窗内刚更新，请从本轮起立刻按此表达，覆盖前缀旧设定）')
      parts.push(latestText || '（已恢复默认自然相处方式）')
    }
  }

  // 4. 窗内生活主线变更（新记下 / 到期归档）
  if (snapshot && typeof store.getLifeThreadsVersion === 'function') {
    if (store.getLifeThreadsVersion() > Number(snapshot.lifeThreadsVersion ?? 0)) {
      parts.push('### 他最近的生活主线（本窗内刚更新）')
      parts.push(store.formatLifeThreads() || '（当前没有进行中的生活主线）')
    }
  }

  // 5. 窗内受理分寸变更
  if (snapshot && typeof store.getRsiNote === 'function') {
    const note = store.getRsiNote('dispatch')
    if (Number(note.version ?? 0) > Number(snapshot.dispatchVersion ?? 0)) {
      parts.push('### 最新受理与派活分寸（本窗内刚更新，立即按此判断直接答还是派后台）')
      parts.push(store.formatRsiNote('dispatch') || '（已恢复默认受理规矩）')
    }
  }

  if (parts.length === 0) return ''

  return [
    '<walnut-live-context>',
    '[当前实时状态（仅供本轮参考，勿向用户原样复读标签）]',
    parts.join('\n'),
    '</walnut-live-context>',
  ].join('\n')
}

/**
 * 按 DSH sessionId 维护各热窗生命周期内冻结的静态快照。
 */
export function createWindowSnapshotRegistry(
  store,
  { maxActiveSummaryTitles = DEFAULT_MAX_ACTIVE_SUMMARY_TITLES } = {},
) {
  const bySession = new Map()
  return {
    maxActiveSummaryTitles,
    get(sessionId) {
      return bySession.get(sessionId) ?? null
    },
    capture(sessionId, channel) {
      const snap = captureChannelSnapshot(store, channel, { maxActiveSummaryTitles })
      if (sessionId) bySession.set(sessionId, snap)
      return snap
    },
    getOrCapture(sessionId, channel) {
      if (sessionId && bySession.has(sessionId)) {
        return bySession.get(sessionId)
      }
      return this.capture(sessionId, channel)
    },
    delete(sessionId) {
      return bySession.delete(sessionId)
    },
    clear() {
      bySession.clear()
    },
  }
}

/**
 * 将「固定规矩」与「窗内字节级冻结的静态频道/摘要快照」注册到 DSH SystemPrompt：
 * - 固定规矩排在靠前位置（order: 100），全频道字节级一致；
 * - 频道边界与有界摘要标题快照排在末尾（order: 10150），在单个 DSH 会话窗口内永不变动，最大化 KV Cache 命中；
 * - 保持 section 名为 walnut:frontdesk-rules 与 walnut:dynamic-context，确保 Worker 作用域覆写完全兼容。
 */
export function apply(ctx, config) {
  const store = config?.store
  if (!store) {
    throw new Error('walnut-channel-context requires { store }')
  }
  const snapshots = config?.snapshots ?? createWindowSnapshotRegistry(store, {
    maxActiveSummaryTitles: config?.maxActiveSummaryTitles ?? DEFAULT_MAX_ACTIVE_SUMMARY_TITLES,
  })

  ctx.systemPrompt.section({
    name: 'walnut:frontdesk-rules',
    order: 100,
    interpolate: false,
    text: FRONTDESK_RULES,
  })

  ctx.systemPrompt.section({
    name: 'walnut:dynamic-context',
    order: 10150,
    interpolate: false,
    text: (assembleContext) => {
      const sessionId = assembleContext?.agent?.id ?? assembleContext?.walnutSessionId
      const cached = sessionId ? snapshots.get(sessionId) : null
      if (cached) return cached.text
      const channel = (sessionId && store.getChannelBySessionId(sessionId))
        || store.getChannel(EVERYTHING_CHANNEL_ID)
      const snapshot = snapshots.getOrCapture(sessionId, channel)
      return snapshot.text
    },
  })
}
