/**
 * 组织域 API（契约 §2、§3）
 *
 * 注意 §3 的写约束：
 *  - org_code 不可改（前端置灰 + 后端拒绝）
 *  - org_nature 走变更工单，不在 PUT 里
 *  - 409 时返回 conflict_field / existing_org_name，前端做表单内联提示
 */
import type {
  OrgAssignmentCountsView,
  OrgAssignmentItem,
  OrgAssignmentsView,
  OrgTreeQuery,
  OrgTreeResponse,
  OrgUnitCreatePayload,
  OrgUnitDetail,
  OrgUnitId,
  OrgUnitUpdatePayload,
  OrgView,
  OrgViewCreatePayload,
  OrgViewUpdatePayload
} from '@/types'
import type { TimeParams } from '@/utils/timeParams'
import { currentTimeParams } from '@/utils/timeParams'
import { fillPath, touchEndpoint } from './endpoints'
import { request } from './http'

/** 视图列表：组织树下拉、组织变更、批量导入共用的唯一数据源。 */
export function listOrgViews(activeOnly = false, signal?: AbortSignal): Promise<OrgView[]> {
  const def = touchEndpoint('orgViewList')
  return request<OrgView[]>({
    url: def.path,
    method: def.method,
    params: activeOnly ? { active_only: true } : {},
    signal
  })
}

export function createOrgView(
  payload: OrgViewCreatePayload,
  signal?: AbortSignal
): Promise<OrgView> {
  const def = touchEndpoint('orgViewCreate')
  return request<OrgView>({
    url: def.path,
    method: def.method,
    data: payload,
    signal
  })
}

export function updateOrgView(
  viewCode: string,
  payload: OrgViewUpdatePayload,
  signal?: AbortSignal
): Promise<OrgView> {
  const def = touchEndpoint('orgViewUpdate')
  return request<OrgView>({
    url: fillPath(def.path, { viewCode }),
    method: def.method,
    data: payload,
    signal
  })
}

/**
 * 组织树：返回**扁平节点列表**，前端按 parent_id 建树。
 * @param signal 由 timeMachine store 统一发放：时点再变时立刻取消，避免旧数据覆盖新数据
 */
export function getOrgTree(query: OrgTreeQuery, signal?: AbortSignal): Promise<OrgTreeResponse> {
  const def = touchEndpoint('orgTree')
  // 时点兜底只在这里做一次：调用方漏传时自动取时光机的 committed 值。
  // 这样"某个页面忘了传 as_of"在运行时也不会退化成"永远看今天"。
  const time = currentTimeParams()
  return request<OrgTreeResponse>({
    url: def.path,
    method: def.method,
    params: {
      view_code: query.view_code,
      ...(query.parent_id ? { parent_id: query.parent_id } : {}),
      ...(query.keyword ? { keyword: query.keyword } : {}),
      ...(query.depth ? { depth: query.depth } : {}),
      as_of: query.as_of ?? time.as_of,
      as_known_at: query.as_known_at ?? time.as_known_at
    },
    signal
  })
}

/** 组织详情：负责人 + 多段任职摘要 + 矩阵汇报关系（只读） */
export function getOrgUnit(
  id: OrgUnitId,
  time: TimeParams = currentTimeParams(),
  signal?: AbortSignal
): Promise<OrgUnitDetail> {
  const def = touchEndpoint('orgUnitGet')
  return request<OrgUnitDetail>({
    url: fillPath(def.path, { id }),
    method: def.method,
    // 详情同样按业务时点/认知时点取版本：只读当前版本会让历史时点的详情与左树不一致
    params: { as_of: time.as_of, as_known_at: time.as_known_at },
    signal
  })
}

/**
 * 组织下当前任职（`GET /api/v1/org-assignments`，authz 域）。
 *
 * 为什么不在 `GET /org-units/{id}` 里带 assignments：任职快照属于 authz 域，
 * org 服务不得直接读 `orgauth_authz` schema，因此由 authz 单独提供该查询。
 */
export async function getOrgAssignments(
  orgUnitId: OrgUnitId,
  time: TimeParams = currentTimeParams(),
  signal?: AbortSignal
): Promise<OrgAssignmentItem[]> {
  const def = touchEndpoint('orgAssignments')
  const data = await request<OrgAssignmentsView | OrgAssignmentItem[]>({
    url: def.path,
    method: def.method,
    // 该接口当前只声明了 as_of；as_known_at 一并携带，避免审计视角下前端少传一个维度。
    params: { org_unit_id: orgUnitId, as_of: time.as_of, as_known_at: time.as_known_at },
    signal
  })
  if (Array.isArray(data)) return data
  return data?.items ?? []
}

/**
 * 批量在职人数（`GET /api/v1/org-assignments/count`，authz 域）。
 *
 * 列表页一次问当前页所有节点，避免 N 次请求。返回的映射对每个传入 id 都有值，
 * 无任职为 0 —— 调用方拿不到 key 时按 0 处理，绝不显示空白。
 *
 * 后端对单次 id 数有上限（200），这里按 200 分批再合并：组织树的某一层超过上限时
 * 不应该整列变 0（那会被误读成"没人"）。
 */
const COUNT_BATCH_SIZE = 200

export async function getOrgAssignmentCounts(
  orgUnitIds: OrgUnitId[],
  time: TimeParams = currentTimeParams(),
  signal?: AbortSignal
): Promise<Record<string, number>> {
  const ids = Array.from(new Set(orgUnitIds.map((id) => String(id)).filter((id) => id.trim() !== '')))
  if (ids.length === 0) return {}
  const def = touchEndpoint('orgAssignmentCounts')
  const counts: Record<string, number> = {}
  for (let i = 0; i < ids.length; i += COUNT_BATCH_SIZE) {
    const batch = ids.slice(i, i + COUNT_BATCH_SIZE)
    const data = await request<OrgAssignmentCountsView | null>({
      url: def.path,
      method: def.method,
      params: {
        org_unit_ids: batch.join(','),
        as_of: time.as_of,
        as_known_at: time.as_known_at
      },
      signal
    })
    for (const id of batch) {
      const n = data?.counts?.[id]
      counts[id] = typeof n === 'number' && Number.isFinite(n) ? n : 0
    }
  }
  return counts
}

export function createOrgUnit(
  payload: OrgUnitCreatePayload,
  signal?: AbortSignal
): Promise<{ org_unit_id: OrgUnitId }> {
  const def = touchEndpoint('orgUnitCreate')
  return request<{ org_unit_id: OrgUnitId }>({
    url: def.path,
    method: def.method,
    data: payload,
    signal
  })
}

export function updateOrgUnit(
  id: OrgUnitId,
  payload: OrgUnitUpdatePayload,
  signal?: AbortSignal
): Promise<void> {
  const def = touchEndpoint('orgUnitUpdate')
  return request<void>({
    url: fillPath(def.path, { id }),
    method: def.method,
    data: payload,
    signal
  })
}
