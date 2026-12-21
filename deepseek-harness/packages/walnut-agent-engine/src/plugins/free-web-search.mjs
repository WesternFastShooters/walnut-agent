/**
 * 免费网页搜索回退提供方（`ctx.web` 的 `free-search`）。
 *
 * 优先级：已配置 SearXNG 实例（`WALNUT_SEARXNG_URL`）→ 百度 HTML 搜索（中文）→ Bing RSS。
 * 全部免 API Key。仅在模型路由没有可用的原生搜索提供方时被 `ctx.web` 选中。
 */

export const name = 'walnut-free-web-search'
export const inject = ['web']

export const FREE_SEARCH_PROVIDER_ID = 'free-search'

const DESKTOP_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
// 百度桌面 UA 容易返回 3KB 的反爬空页，移动 UA 返回完整结果页
const MOBILE_UA = 'Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36'
const SEARCH_TIMEOUT_MS = 12000

const HTML_ENTITIES = {
  amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ',
}

/** 解码搜索页里常见的 HTML 实体与数字实体。 */
export function decodeHtmlEntities(input) {
  return String(input ?? '').replace(/&(#x?[0-9a-fA-F]+|[a-zA-Z]+);/g, (match, body) => {
    if (body[0] === '#') {
      const code = body[1] === 'x' || body[1] === 'X' ? parseInt(body.slice(2), 16) : parseInt(body.slice(1), 10)
      return Number.isFinite(code) && code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : match
    }
    const lower = body.toLowerCase()
    return Object.hasOwn(HTML_ENTITIES, lower) ? HTML_ENTITIES[lower] : match
  })
}

function stripTags(input) {
  let text = String(input ?? '').replace(/<[^>]*>/g, ' ')
  text = decodeHtmlEntities(text).replace(/<[^>]*>/g, ' ')
  return text.replace(/\s+/g, ' ').trim()
}

function clampText(text, limit) {
  const s = String(text ?? '').trim()
  return s.length > limit ? `${s.slice(0, limit)}…` : s
}

/** 去掉摘要里可能残留的标签/属性片段；宁可没有摘要也不把 HTML 塞给模型。 */
function safeSnippet(raw) {
  let text = stripTags(raw ?? '')
  const junk = text.search(/<[a-zA-Z!/]|data-noblank|data-module|data-click|href=|class=/)
  if (junk >= 0) text = text.slice(0, junk)
  return clampText(text.replace(/^[：:，,。\s-]+/, ''), 220)
}

function cleanBaiduSnippet(raw) {
  const source = String(raw ?? '')
  // 移动版结果页把摘要放在 HTML 注释里的 s-data JSON：`"text":"..."`。
  const texts = []
  for (const match of source.matchAll(/"text":"((?:\\.|[^"\\])*)"/g)) {
    try {
      const decoded = JSON.parse(`"${match[1]}"`)
      const text = stripTags(decoded)
      if (text.length >= 4) texts.push(text)
    } catch (_badJsonString) {
      const fallback = stripTags(match[1])
      if (fallback.length >= 4) texts.push(fallback)
    }
  }
  if (texts.length > 0) {
    return clampText(texts.join(' ').replace(/^[：:，,。\s]+/, ''), 220)
  }
  let text = source
    .replace(/<script[\s\S]*?<\/script>/gi, ' ')
    .replace(/<style[\s\S]*?<\/style>/gi, ' ')
    .replace(/<!--[\s\S]*?-->/g, ' ')
  text = stripTags(text)
  const cut = text.search(/\}\s*\]|\]\s*,\s*"|"src":|"clamp"|not_struct|百度快照|查看更多|查看全部/)
  if (cut > 20) text = text.slice(0, cut)
  return clampText(text.replace(/^[：:，,。\s]+/, ''), 220)
}

/**
 * 解析百度搜索结果页 HTML，抽出真实跳转地址、标题与摘要。
 * 兼容移动版结果页（`m.baidu.com`，每个结果是一个 `c-result-content` 块）
 * 与桌面版结果页（`div.result` + `mu` 属性）。
 */
export function parseBaiduResults(html, maxResults = 8) {
  const source = String(html ?? '')
  const blocks = [...source.matchAll(/<div[^>]*class="c-result-content"/g)]
  const sources = []
  const seen = new Set()
  if (blocks.length > 0) {
    for (let i = 0; i < blocks.length && sources.length < maxResults; i++) {
      const start = blocks[i].index
      const end = i + 1 < blocks.length ? blocks[i + 1].index : Math.min(source.length, start + 30000)
      const block = source.slice(start, Math.min(end, start + 30000))
      const prefix = source.slice(Math.max(0, start - 4000), start)
      const logs = [...prefix.matchAll(/data-log='([^']+)'/g)]
      let url = ''
      for (let j = logs.length - 1; j >= 0; j--) {
        const raw = decodeHtmlEntities(logs[j][1])
        const mu = raw.match(/"mu"\s*:\s*"([^"]*)"/)
        if (mu && mu[1]) { url = mu[1].replace(/\\\//g, '/'); break }
      }
      if (!url) {
        const direct = block.match(/rl-link-data-url="([^"]+)"/)
        if (direct) url = decodeHtmlEntities(direct[1])
      }
      if (!/^https?:\/\//i.test(url) || seen.has(url)) continue
      if (/\/\/m\.baidu\.com\/bh\/m\/detail\//i.test(url) || /\/\/www\.baidu\.com\/link\?/i.test(url)) continue
      const titleMatch = block.match(/<h3[^>]*>([\s\S]*?)<\/h3>/)
      if (!titleMatch) continue
      const title = stripTags(titleMatch[1])
      if (!title) continue
      const afterTitle = block.slice((titleMatch.index ?? 0) + titleMatch[0].length)
      const snippet = safeSnippet(cleanBaiduSnippet(afterTitle.slice(0, 2500)))
      seen.add(url)
      sources.push({
        url,
        title: clampText(title, 120),
        ...(snippet ? { snippet, summary: snippet } : {}),
      })
    }
    return sources
  }
  const starts = [...source.matchAll(/<div[^>]*class="[^"]*\bresult\b[^"]*"[^>]*>/g)]
  for (let i = 0; i < starts.length && sources.length < maxResults; i++) {
    const openTag = starts[i][0]
    const start = starts[i].index
    const end = i + 1 < starts.length ? starts[i + 1].index : Math.min(source.length, start + 30000)
    const block = source.slice(start, Math.min(end, start + 30000))
    const muMatch = openTag.match(/\bmu="([^"]+)"/) ?? block.slice(0, 1500).match(/\bmu="([^"]+)"/)
    const titleMatch = block.match(/<h3[^>]*>([\s\S]*?)<\/h3>/)
    if (!muMatch || !titleMatch) continue
    const url = decodeHtmlEntities(muMatch[1])
    if (!/^https?:\/\//i.test(url) || seen.has(url)) continue
    const title = stripTags(titleMatch[1])
    if (!title) continue
    const afterTitle = block.slice((titleMatch.index ?? 0) + titleMatch[0].length)
    const snippet = safeSnippet(cleanBaiduSnippet(afterTitle.slice(0, 2500)))
    seen.add(url)
    sources.push({
      url,
      title: clampText(title, 120),
      ...(snippet ? { snippet, summary: snippet } : {}),
    })
  }
  return sources
}

/** 解析 Bing RSS 搜索结果 XML。 */
export function parseBingRssResults(xml, maxResults = 8) {
  const items = [...String(xml ?? '').matchAll(/<item>([\s\S]*?)<\/item>/g)]
  const sources = []
  const seen = new Set()
  for (const item of items) {
    if (sources.length >= maxResults) break
    const block = item[1]
    const link = block.match(/<link>([\s\S]*?)<\/link>/)?.[1]
    const title = block.match(/<title>([\s\S]*?)<\/title>/)?.[1]
    const description = block.match(/<description>([\s\S]*?)<\/description>/)?.[1]
    if (!link || !title) continue
    const url = decodeHtmlEntities(link).trim()
    if (!/^https?:\/\//i.test(url) || seen.has(url)) continue
    seen.add(url)
    const snippet = safeSnippet(description ?? '')
    sources.push({
      url,
      title: clampText(stripTags(title), 120),
      ...(snippet ? { snippet, summary: snippet } : {}),
    })
  }
  return sources
}

/** 解析 SearXNG JSON 响应。 */
export function parseSearxngResults(payload, maxResults = 8) {
  const results = Array.isArray(payload?.results) ? payload.results : []
  const sources = []
  const seen = new Set()
  for (const item of results) {
    if (sources.length >= maxResults) break
    const url = typeof item?.url === 'string' ? item.url.trim() : ''
    if (!/^https?:\/\//i.test(url) || seen.has(url)) continue
    seen.add(url)
    const title = stripTags(item.title ?? '') || url
    const snippet = safeSnippet(item.content ?? '')
    sources.push({
      url,
      title: clampText(title, 120),
      ...(snippet ? { snippet, summary: snippet } : {}),
    })
  }
  return sources
}

function timeoutSignal(signal) {
  const timeout = AbortSignal.timeout(SEARCH_TIMEOUT_MS)
  return signal ? AbortSignal.any([signal, timeout]) : timeout
}

async function fetchText(url, { signal, headers = {}, method = 'GET', body, userAgent = DESKTOP_UA } = {}) {
  const res = await fetch(url, {
    method,
    ...(body ? { body } : {}),
    headers: {
      'User-Agent': userAgent,
      'Accept-Language': 'zh-CN,zh;q=0.9,en;q=0.8',
      ...headers,
    },
    signal: timeoutSignal(signal),
  })
  if (!res.ok) throw new Error(`HTTP ${res.status}`)
  return await res.text()
}

async function searchSearxng(query, maxResults, baseUrl, signal) {
  const url = new URL('/search', baseUrl.endsWith('/') ? baseUrl : `${baseUrl}/`)
  url.searchParams.set('q', query)
  url.searchParams.set('format', 'json')
  url.searchParams.set('language', 'zh-CN')
  const text = await fetchText(url.toString(), { signal, headers: { Accept: 'application/json' } })
  return parseSearxngResults(JSON.parse(text), maxResults)
}

async function searchBaidu(query, maxResults, signal) {
  const url = `https://m.baidu.com/s?word=${encodeURIComponent(query)}`
  const html = await fetchText(url, { signal, userAgent: MOBILE_UA, headers: { Accept: 'text/html,application/xhtml+xml' } })
  return parseBaiduResults(html, maxResults)
}

async function searchBingRss(query, maxResults, signal) {
  const url = `https://www.bing.com/search?format=rss&count=${Math.min(Math.max(maxResults, 1), 20)}&q=${encodeURIComponent(query)}`
  const xml = await fetchText(url, { signal, headers: { Accept: 'application/rss+xml,application/xml,text/xml' } })
  return parseBingRssResults(xml, maxResults)
}

/**
 * 执行一次免费搜索。各后端失败时继续尝试下一个，全部失败才抛错。
 * @param {string} query - 搜索词。
 * @param {{ maxResults?: number, signal?: AbortSignal, searxngUrl?: string }} [options]
 * @returns {Promise<{ sources: Array<{url: string, title: string, snippet?: string, summary?: string}>, truncated: boolean }>}
 */
export async function runFreeWebSearch(query, options = {}) {
  const maxResults = Math.max(1, Math.min(options.maxResults ?? 8, 20))
  const searxngUrl = (options.searxngUrl ?? process.env.WALNUT_SEARXNG_URL ?? process.env.SEARXNG_URL ?? '').trim()
  const hasCjk = /[\u3400-\u9fff]/.test(query)
  const attempts = []
  if (searxngUrl) attempts.push(() => searchSearxng(query, maxResults, searxngUrl, options.signal))
  if (hasCjk) {
    attempts.push(() => searchBaidu(query, maxResults, options.signal))
    attempts.push(() => searchBingRss(query, maxResults, options.signal))
  } else {
    attempts.push(() => searchBingRss(query, maxResults, options.signal))
    attempts.push(() => searchBaidu(query, maxResults, options.signal))
  }
  const failures = []
  for (const attempt of attempts) {
    try {
      const sources = await attempt()
      if (sources.length > 0) return { sources, truncated: false }
      failures.push('no results')
    } catch (error) {
      failures.push(error instanceof Error ? error.message : String(error))
    }
  }
  throw new Error(`free web search failed for all backends: ${failures.join('; ')}`)
}

export function apply(ctx, config = {}) {
  const searxngUrl = typeof config.searxngUrl === 'string' ? config.searxngUrl : undefined
  const provider = {
    id: FREE_SEARCH_PROVIDER_ID,
    title: '免费网页搜索',
    description: {
      en: 'Free keyless web search fallback (Baidu / Bing RSS / optional SearXNG). Used when no model-native search is available.',
      zh: '免密钥的免费网页搜索回退（百度 / Bing RSS / 可选 SearXNG），仅在模型没有原生搜索能力时使用。',
    },
    available: () => true,
    async search(request, signal) {
      const result = await runFreeWebSearch(request.query, {
        maxResults: request.maxResults ?? 8,
        signal,
        ...(searxngUrl ? { searxngUrl } : {}),
      })
      return { sources: result.sources, truncated: false }
    },
  }
  ctx.web.registerSearchProvider(provider)
  return provider
}
