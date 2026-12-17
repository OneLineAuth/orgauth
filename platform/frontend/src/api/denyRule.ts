import type { DenyRule, DenyRulePayload } from '@/types'
import { fillPath, touchEndpoint } from './endpoints'
import { request } from './http'

export function listDenyRules(limit = 100): Promise<DenyRule[]> {
  const def = touchEndpoint('denyRuleList')
  return request<DenyRule[]>({ url: def.path, method: def.method, params: { limit } })
}

export function createDenyRule(payload: DenyRulePayload): Promise<DenyRule> {
  const def = touchEndpoint('denyRuleCreate')
  return request<DenyRule>({ url: def.path, method: def.method, data: payload })
}

export function updateDenyRule(denyId: string, payload: DenyRulePayload): Promise<DenyRule> {
  const def = touchEndpoint('denyRuleUpdate')
  return request<DenyRule>({
    url: fillPath(def.path, { id: denyId }),
    method: def.method,
    data: payload
  })
}

/** 停用（软删除）：后端只置 is_active=false，判定立即不再命中；不做物理删除 */
export function deactivateDenyRule(denyId: string): Promise<DenyRule> {
  const def = touchEndpoint('denyRuleDeactivate')
  return request<DenyRule>({
    url: fillPath(def.path, { id: denyId }),
    method: def.method
  })
}
