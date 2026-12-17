/**
 * 岗位管理 API（v1.6 / ADR-019）
 *
 * 写入类接口与角色管理共用 `role:update` 权限码：岗位的增改停会改变"谁能自动获得权限"，
 * 与角色分配同属高风险写操作，不另造权限码，避免出现半套可维护的岗位。
 */
import type {
  PageResult,
  PositionCreateInput,
  PositionImpact,
  ManagedPosition,
  PositionPageQuery,
  PositionUpdateInput,
  UnassignedAssignmentsView
} from '@/types'
import { API, fillPath, touchEndpoint } from './endpoints'
import { request } from './http'
import { withTimeParams } from '@/utils/timeParams'

/**
 * 岗位列表（管理端）。
 *
 * 时点参数统一从 `utils/timeParams` 取：历史时点下按 position.valid_from/valid_to
 * 返回"那时存在的岗位"，不传时点的调用行为不变。
 */
export function listManagedPositions(
  query: PositionPageQuery = {}
): Promise<PageResult<ManagedPosition>> {
  const def = touchEndpoint('positionAdminList')
  return request<PageResult<ManagedPosition>>({
    url: def.path,
    method: def.method,
    params: withTimeParams({
      keyword: query.keyword || undefined,
      org_unit_id: query.orgUnitId || undefined,
      active_only: query.activeOnly === true ? true : undefined,
      page: query.page ?? 1,
      size: query.size ?? 20
    })
  })
}

/** 入职 / 调岗 / 岗位授权弹窗的岗位下拉：只返回启用中岗位，按组织过滤。 */
export function listEnabledPositions(orgUnitId?: string): Promise<ManagedPosition[]> {
  const def = touchEndpoint('positionAdminEnabled')
  return request<ManagedPosition[]>({
    url: def.path,
    method: def.method,
    params: { org_unit_id: orgUnitId || undefined }
  })
}

export function getPositionImpact(positionId: string): Promise<PositionImpact> {
  const def = touchEndpoint('positionAdminImpact')
  return request<PositionImpact>({
    url: fillPath(def.path, { positionId }),
    method: def.method
  })
}

/**
 * 「无岗位在岗任职」清单（只读）。
 *
 * 回答「有多少人没有岗位来源」。只读，沿用岗位管理现有读权限；
 * 不提供在清单里原地补岗位的入口——补岗位必须走调岗/任职变更。
 */
export function getUnassignedAssignments(): Promise<UnassignedAssignmentsView> {
  const def = touchEndpoint('positionAdminUnassigned')
  return request<UnassignedAssignmentsView>({ url: def.path, method: def.method })
}

export function createPosition(input: PositionCreateInput): Promise<ManagedPosition> {
  const def = touchEndpoint('positionAdminCreate')
  return request<ManagedPosition>({ url: def.path, method: def.method, data: input })
}

export function updatePosition(
  positionId: string,
  input: PositionUpdateInput
): Promise<ManagedPosition> {
  const def = touchEndpoint('positionAdminUpdate')
  return request<ManagedPosition>({
    url: fillPath(def.path, { positionId }),
    method: def.method,
    data: input
  })
}

/**
 * 停用岗位（阻断式，P1）。
 *
 * 有在岗任职时后端返回 409 `TS-ORG-1008`，`error.data.active_assignment_count` 是人数；
 * 前端必须展示"该岗位下有 N 人在岗，请先调岗再停用"，不能只弹"操作失败"。
 * `force=true` 只允许在有二次确认时传，且只绕过在岗阻断。
 */
export function disablePosition(
  positionId: string,
  force = false
): Promise<ManagedPosition> {
  const def = touchEndpoint('positionAdminDisable')
  return request<ManagedPosition>({
    url: fillPath(def.path, { positionId }),
    method: def.method,
    data: { force }
  })
}
