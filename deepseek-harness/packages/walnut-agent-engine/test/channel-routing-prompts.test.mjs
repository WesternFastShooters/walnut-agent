import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

import { WORKER_RULES_PROMPT } from '../src/index.mjs'
import { ConnectorCatalog } from '../src/plugins/connectors/catalog.mjs'
import { registerConnectorTools } from '../src/plugins/connectors/tools.mjs'

const __dirname = resolve(fileURLToPath(import.meta.url), '..', '..')

function collectConnectorTools() {
  const tools = new Map()
  const sections = []
  const ctx = {
    systemPrompt: {
      section: (s) => {
        sections.push(s)
        return () => {}
      },
    },
    tools: {
      register: (tool) => {
        tools.set(tool.name, tool)
        return () => {}
      },
    },
  }
  registerConnectorTools(ctx, {
    store: null,
    catalog: new ConnectorCatalog(),
    mcpRuntime: {},
  })
  return { tools, sections }
}

test('后台通道优先级：外部应用或云端服务先用 MCP 连接器 / 沙箱命令行，都没有才回落 Phone Use', () => {
  const skill = readFileSync(resolve(__dirname, 'skills', 'phone-app-routing', 'SKILL.md'), 'utf8')
  for (const text of [skill, WORKER_RULES_PROMPT]) {
    assert.match(text, /app_prepare/)
    assert.match(text, /sandbox_exec/)
    assert.match(text, /allow_network: true/)
    assert.match(text, /Phone Use/)
    assert.match(text, /回落/)
  }
  // 通道顺序：MCP 连接器 → 沙箱命令行 → Phone Use
  assert.ok(skill.indexOf('app_prepare') < skill.indexOf('sandbox_exec'))
  assert.ok(skill.indexOf('sandbox_exec') < skill.lastIndexOf('回落 Phone Use'))
  assert.ok(skill.includes('lark-cli'))
  assert.ok(skill.includes('gh'))
})

test('连接器提示统一 CLI 走 sandbox_exec，不再自相矛盾地禁止在 sandbox_exec 中运行命令行', async () => {
  const catalog = new ConnectorCatalog()
  const indexPrompt = catalog.formatIndexPrompt()
  assert.equal(indexPrompt.includes('严禁在 `sandbox_exec` 中搜索或直调外部应用命令行'), false)
  assert.match(indexPrompt, /app_prepare/)
  assert.match(indexPrompt, /sandbox_exec/)
  assert.match(indexPrompt, /allow_network: true/)

  const { tools } = collectConnectorTools()
  const prepare = tools.get('app_prepare')
  assert.ok(prepare)
  assert.equal(prepare.description.includes('严禁在 sandbox_exec 中搜索或直调外部命令行'), false)
  assert.match(prepare.description, /必须先调用/)

  const cliExec = tools.get('app_cli_exec')
  assert.ok(cliExec)
  assert.match(cliExec.description, /sandbox_exec/)
  assert.doesNotMatch(cliExec.description, /已完成装配.*命令行/)
  const result = await cliExec.execute({ app_id: 'feishu', argv: ['--version'] }, {})
  assert.equal(result.ok, false)
  assert.match(result.stderr, /sandbox_exec/)
  assert.match(result.stderr, /allow_network: true/)
  const rendered = cliExec.output.render({}, result).map((b) => b.text).join('')
  assert.match(rendered, /sandbox_exec/)
})
