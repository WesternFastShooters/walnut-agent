import test from 'node:test'
import assert from 'node:assert/strict'

import { Context } from '@deepseek-ai/cordis'
import WebRuntime from '@deepseek-ai/dsh-web'
import {
  decodeHtmlEntities,
  parseBaiduResults,
  parseBingRssResults,
  parseSearxngResults,
} from '../src/plugins/free-web-search.mjs'

test('free-web-search: decodeHtmlEntities handles named and numeric entities', () => {
  assert.equal(decodeHtmlEntities('a &amp; b &#20320; &#x597d;'), 'a & b 你 好')
})

test('free-web-search: parseBaiduResults extracts mobile c-result entries with real URLs and snippets', () => {
  const html = `
    <div data-log='{"mu":"https:\\/\\/example.com\\/a\\/b?x=1&amp;y=2"}'>
      <div class="c-result-content">
        <h3 class="cosc-title"><em>蓝精灵</em>的主要成分</h3>
        <div><!--s-data:{"summaryData":{"generalLines":[{"text":"主要成分为<em>氟硝西泮</em>，分子式为C16H12FN3O3"}]}}--></div>
      </div>
    </div>
    <div data-log='{"mu":"https://m.baidu.com/bh/m/detail/aiar_123"}'>
      <div class="c-result-content"><h3>百度健康AI</h3><div>忽略</div></div>
    </div>
    <div data-log='{"mu":"https://example.com/a/b?x=1&amp;y=2"}'>
      <div class="c-result-content"><h3>重复来源</h3><div>重复</div></div>
    </div>
    <div data-log='{"mu":"https://example.com/c"}'>
      <div class="c-result-content">
        <h3>第二个来源</h3>
        <div><!--s-data:{"generalLines":[{"text":"第二段摘要内容，足够长。"}]}--></div>
      </div>
    </div>
  `
  const sources = parseBaiduResults(html, 8)
  assert.equal(sources.length, 2)
  assert.equal(sources[0].url, 'https://example.com/a/b?x=1&y=2')
  assert.equal(sources[0].title, '蓝精灵 的主要成分')
  assert.match(sources[0].snippet, /氟硝西泮/)
  assert.match(sources[0].snippet, /C16H12FN3O3/)
  assert.equal(sources[1].url, 'https://example.com/c')
  assert.match(sources[1].snippet, /第二段摘要/)
})

test('free-web-search: parseBingRssResults and parseSearxngResults normalize sources', () => {
  const xml = `<rss><channel><item><title>标题 &amp; 测试</title><link>https://example.org/1</link>
    <description>&lt;b&gt;摘要&lt;/b&gt;内容</description></item><item><title>二</title>
    <link>https://example.org/1</link><description>dup</description></item></channel></rss>`
  const bing = parseBingRssResults(xml, 5)
  assert.equal(bing.length, 1)
  assert.equal(bing[0].title, '标题 & 测试')
  assert.equal(bing[0].snippet, '摘要 内容')

  const searx = parseSearxngResults({
    results: [
      { url: 'https://example.net/a', title: 'A', content: '摘要 A' },
      { url: 'not-a-url', title: 'bad', content: '' },
    ],
  }, 5)
  assert.equal(searx.length, 1)
  assert.equal(searx[0].url, 'https://example.net/a')
  assert.equal(searx[0].snippet, '摘要 A')
})

test('web provider selection: model-declared native search wins over free fallback, any model route works', async () => {
  const ctx = new Context()
  await ctx.plugin(WebRuntime, { fallbackSearchProvider: 'free-search' })
  const web = ctx.web
  const make = (id, content, extra = {}) => ({
    id,
    available: () => true,
    search: async () => ({ content, sources: [], truncated: false }),
    ...extra,
  })
  web.registerSearchProvider(make('free-search', 'free'))
  web.registerSearchProvider(make('gpt-native', 'gpt-native', { nativeSearchFor: ['openai'] }))
  web.registerSearchProvider(make('gemini-native', 'gemini-native', { nativeSearchFor: ['gemini'] }))

  // 模型声明了原生搜索 → 用原生
  assert.equal((await web.search({ query: 'q', llmProvider: 'openai' })).content, 'gpt-native')
  assert.equal((await web.search({ query: 'q', llmProvider: 'gemini' })).content, 'gemini-native')
  // 模型没有原生搜索 → 自动回退免费搜索
  assert.equal((await web.search({ query: 'q', llmProvider: 'other-model' })).content, 'free')
  assert.equal((await web.search({ query: 'q' })).content, 'free')
})
