import type { OrgUnitId } from '@/types'
import { touchEndpoint } from './endpoints'
import { request } from './http'

export interface VisibleOrgsResult {
  view_code: string
  org_unit_ids: OrgUnitId[]
  count: number
  reason: string
}

/** 我的可见组织：业务视图只读，不经过管理员范围配置页。 */
export function getVisibleOrgs(
  partyId: string,
  action: string,
  viewCode: string
): Promise<VisibleOrgsResult> {
  const def = touchEndpoint('visibleOrgs')
  return request<VisibleOrgsResult>({
    url: def.path,
    method: def.method,
    params: { party_id: partyId, action, view_code: viewCode }
  })
}
