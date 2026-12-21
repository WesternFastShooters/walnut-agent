import { classifySkillAudience, isSkillVisibleTo } from './rules.mjs'

/**
 * 前后台 Skill 严格隔离：
 * - DSH 的技能目录（catalog）、`skill` 工具、`/name` 手势三条入口都经由 `ctx.skills.snapshot/list/get`，
 *   并把「当前 Agent」作为 `scope` 传进来；
 * - 这里只在这一处按 Agent 身份过滤：前台受理 Agent 只看得到 `frontdesk-*` 表达/讲解/受理类技能，
 *   后台 Worker / Subagent 只看得到执行/手机操作类技能（含 `learned-*`）；
 * - 不带 scope 的全局读取（排障 / UI 统计）不过滤。
 * 过滤是确定性的（同样的技能集合 → 同样的目录摘要），所以目录消息只在技能真的变化时才追加一次，
 * 前台前缀 KV Cache 不受影响。
 */

export function resolveAgentAudience(scope) {
  if (!scope || typeof scope !== 'object') return null
  const id = String(scope.id ?? scope.session?.id ?? '')
  if (!id) return null
  if (id.startsWith('walnut-task-') || id.startsWith('walnut-sub-')) return 'worker'
  if (scope.session?.header?.origin === 'subagent') return 'worker'
  return 'frontdesk'
}

export function filterSkillsForAudience(skills, audience) {
  if (!audience) return skills
  return (skills ?? []).filter((skill) => isSkillVisibleTo(skill, audience))
}

const INSTALLED = Symbol.for('walnut.skillAudienceFilter')

export function installSkillAudienceFilter(skills) {
  if (!skills || skills[INSTALLED]) return false
  const origSnapshot = typeof skills.snapshot === 'function' ? skills.snapshot : null
  const origList = typeof skills.list === 'function' ? skills.list : null
  const origGet = typeof skills.get === 'function' ? skills.get : null

  if (origSnapshot) {
    skills.snapshot = async function patchedSnapshot(options = {}) {
      const result = await origSnapshot.call(this, options)
      const audience = resolveAgentAudience(options?.scope)
      if (!audience || !result) return result
      return { ...result, skills: filterSkillsForAudience(result.skills, audience) }
    }
  }
  if (origList) {
    skills.list = async function patchedList(options = {}) {
      const result = await origList.call(this, options)
      return filterSkillsForAudience(result, resolveAgentAudience(options?.scope))
    }
  }
  if (origGet) {
    skills.get = async function patchedGet(name, options = {}) {
      const audience = resolveAgentAudience(options?.scope)
      if (audience && classifySkillAudience(name) !== audience) return undefined
      return origGet.call(this, name, options)
    }
  }
  try {
    Object.defineProperty(skills, INSTALLED, { value: true, enumerable: false })
  } catch {}
  return true
}
