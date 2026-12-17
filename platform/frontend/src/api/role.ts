/**
 * 角色与权限 API
 *
 * 已冻结：契约 §6 `GET /roles/{id}/permissions`（功能权限 + 数据范围）
 * 角色管理：列表 / 创建 / 复制（后端已实现，contract V1.0-role-lifecycle）
 */
import type {
  PageResult,
  RoleAssignInput,
  RoleAssignmentItem,
  RoleAssignmentRevokeResult,
  RoleCreateInput,
  RoleCreateResult,
  RoleDetail,
  RoleDuplicateInput,
  RoleDuplicateResult,
  RoleImpact,
  RolePermissionResponse,
  RoleSummary
} from '@/types'
import { API, fillPath, touchEndpoint } from './endpoints'
import { request } from './http'
import { withTimeParams } from '@/utils/timeParams'

export interface RoleListQuery {
  keyword?: string
  /** 只看启用角色；查询参数名为 active_only */
  activeOnly?: boolean
  page?: number
  size?: number
}

/** 租户内角色列表（不再是“我的角色”） */
export function getRoles(query: RoleListQuery = {}): Promise<PageResult<RoleSummary>> {
  const def = touchEndpoint('roleList')
  return request<PageResult<RoleSummary>>({
    url: def.path,
    method: def.method,
    params: {
      keyword: query.keyword || undefined,
      active_only: query.activeOnly === true ? true : undefined,
      page: query.page,
      size: query.size
    }
  })
}

/**
 * 新建角色：默认启用，不自动授予权限。
 * 编码重复返回 409 TS-ROLE-1002，冲突编码在 `error.data.existing_code`。
 */
export function createRole(input: RoleCreateInput): Promise<RoleCreateResult> {
  const def = touchEndpoint('roleCreate')
  return request<RoleCreateResult>({
    url: def.path,
    method: def.method,
    data: input
  })
}

/**
 * 复制角色：只复制源角色当前生效的权限与范围策略，不复制分配关系。
 * 新编码重复同样返回 409 TS-ROLE-1002。
 */
export function duplicateRole(
  sourceRoleCode: string,
  input: RoleDuplicateInput
): Promise<RoleDuplicateResult> {
  const def = touchEndpoint('roleDuplicate')
  return request<RoleDuplicateResult>({
    url: fillPath(def.path, { roleCode: sourceRoleCode }),
    method: def.method,
    data: input
  })
}

/**
 * 功能权限树 + 数据范围策略。
 * @param roleIdOrCode 后端按 role_code 匹配；契约路径参数名仍为 id
 */
export function getRolePermission(
  roleIdOrCode: string,
  signal?: AbortSignal
): Promise<RolePermissionResponse> {
  const def = touchEndpoint('rolePermission')
  return request<RolePermissionResponse>({
    url: fillPath(def.path, { id: roleIdOrCode }),
    method: def.method,
    signal
  })
}

/**
 * 角色详情：基础字段 + permission_count / assignment_count。
 * 「已分配人员」页签角标取 assignment_count，加载前显示“—”。
 */
export function getRoleDetail(roleCode: string): Promise<RoleDetail> {
  const def = touchEndpoint('roleStatus')
  return request<RoleDetail>({
    url: fillPath(def.path, { roleCode }),
    method: def.method
  })
}

/**
 * 角色影响预览（A6）：保存配置前确认“会波及多少人/节点/权限”。
 * 只读接口；四个指标可能为 null（快照不完整），由 limitations 说明原因。
 */
export function getRoleImpact(roleCode: string, signal?: AbortSignal): Promise<RoleImpact> {
  const def = touchEndpoint('roleImpact')
  return request<RoleImpact>({
    url: fillPath(def.path, { roleCode }),
    method: def.method,
    signal
  })
}

/**
 * 授予角色一个功能权限（2026-11-06 后端已实现；契约 §6 的写侧仍待正式冻结）。
 *
 * 后端会在同一事务里递增 tenant.policy_version —— 前端不需要也不应该自己维护版本号。
 */
export function grantRolePermission(
  roleCode: string,
  permissionCode: string,
  effectiveFrom?: string
): Promise<{ role_permission_id: string }> {
  return request<{ role_permission_id: string }>({
    url: `/api/v1/roles/${encodeURIComponent(roleCode)}/permissions`,
    method: 'POST',
    data: { permission_code: permissionCode, effective_from: effectiveFrom }
  })
}

/**
 * 回收角色权限：后端做的是"闭合时态关系"，不是物理删除，历史可追溯。
 */
export function revokeRolePermission(
  roleCode: string,
  permissionCode: string
): Promise<{ revoked: string }> {
  return request<{ revoked: string }>({
    url: `/api/v1/roles/${encodeURIComponent(roleCode)}/permissions/${encodeURIComponent(permissionCode)}`,
    method: 'DELETE'
  })
}

export interface RoleAssignmentQuery {
  page?: number
  size?: number
  /** 是否包含已回收/失效的历史分配；默认 false（只看当前有效） */
  includeHistory?: boolean
  /** 按载体过滤；「已分配岗位」页签传 POSITION */
  carrierType?: 'ASSIGNMENT' | 'ORG_MEMBERSHIP' | 'POSITION'
}

/**
 * 角色已分配人员（分页）。
 *
 * 后端字段：assignment_id / carrier_type / carrier_id / party_name / org_unit_name /
 * effective_from / effective_to / status。角色不分配给人不会生效。
 */
export function getRoleAssignments(
  roleCode: string,
  query: RoleAssignmentQuery = {},
  signal?: AbortSignal
): Promise<PageResult<RoleAssignmentItem>> {
  const def = touchEndpoint('roleAssignments')
  return request<PageResult<RoleAssignmentItem>>({
    url: fillPath(def.path, { roleCode }),
    method: def.method,
    params: withTimeParams({
      page: query.page ?? 1,
      size: query.size ?? 20,
      includeHistory: query.includeHistory === true ? true : false,
      carrier_type: query.carrierType
    }),
    signal
  })
}

/**
 * 分配角色给载体（ASSIGNMENT / ORG_MEMBERSHIP）。
 *
 * 请求体字段名与后端 AssignRoleRequest 完全一致：carrier_type / carrier_id / effective_from。
 * 后端在同一事务里递增 tenant.policy_version。
 */
export function assignRole(
  roleCode: string,
  input: RoleAssignInput
): Promise<{ role_assignment_id: string; role_code: string }> {
  return request<{ role_assignment_id: string; role_code: string }>({
    url: `/api/v1/roles/${encodeURIComponent(roleCode)}/assignments`,
    method: 'POST',
    data: {
      carrier_type: input.carrier_type,
      carrier_id: input.carrier_id,
      effective_from: input.effective_from,
      confirmed: input.confirmed === true ? true : undefined
    }
  })
}

/**
 * 回收角色分配：闭合关系，不物理删除，历史仍可查。
 * 已闭合时后端返回 200 且 already_closed=true，不能当错误。
 */
export function revokeRoleAssignment(
  roleCode: string,
  assignmentId: string
): Promise<RoleAssignmentRevokeResult> {
  const def = touchEndpoint('roleAssignmentRevoke')
  return request<RoleAssignmentRevokeResult>({
    url: fillPath(def.path, { roleCode, assignmentId }),
    method: def.method
  })
}

export { API as ROLE_ENDPOINTS }
