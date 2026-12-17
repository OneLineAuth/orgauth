/**
 * 角色与权限域类型
 *
 * 冻结来源：契约 §6 `GET /api/v1/roles/{id}/permissions`
 * 未冻结：角色列表（B-05，契约 §8）
 *
 * 功能权限（RBAC）与数据权限（ABAC）严格分离：前者是"能不能点"，后者是"能看哪些行"。
 */
import type { OrgUnitId } from './common'

/**
 * 数据范围类型（B3 §3.4；契约字段名是 scope_rule_type）
 *
 * ADR-016 D10 新增机制值 `COLLECTION`：`rule_value={"collection_id": "..."}`
 * （集合版本由判定时的 `collection_id@version` 决定，策略里不固化版本）。
 */
export type ScopeRuleType = 'ORG_TREE' | 'SELF' | 'ALL' | 'CUSTOM_EXPRESSION' | 'COLLECTION'

export const DATA_SCOPE_LABEL: Record<ScopeRuleType, string> = {
  ORG_TREE: '本组织及下级',
  SELF: '仅本人',
  ALL: '全部',
  CUSTOM_EXPRESSION: '自定义表达式',
  COLLECTION: '集合'
}

/** 契约 §6：permissions 元素 */
export interface PermissionBinding {
  permission_code: string
  /** 权限中文名；后端新增字段，缺失时只按编码搜索 */
  permission_name?: string | null
  granted: boolean
}

/**
 * 契约 §6：scope_policies 元素。
 * `orphaned: true` 表示指向节点已被撤销 —— 前端必须显红并阻止保存（B3 §3.4 / R08）。
 */
export interface ScopePolicy {
  policy_id: string
  scope_rule_type: ScopeRuleType
  view_code: string | null
  /** 为 null 表示该策略作用于整个角色，而非单个动作 */
  permission_code: string | null
  /** ORG_TREE 时为 { org_unit_id: 'OU-A' }；CUSTOM_EXPRESSION 时为 { expression: '...' }；COLLECTION 时为 { collection_id: 'COL-1' } */
  rule_value: Record<string, string | number | boolean | null>
  status: 'ACTIVE' | 'DISABLED' | string
  orphaned: boolean
}

/** 契约 §6 响应 */
export interface RolePermissionResponse {
  role_code: string
  permissions: PermissionBinding[]
  scope_policies: ScopePolicy[]
}

/** 角色数据范围类型（后端 ck_role_scope_type） */
export type RoleScopeType = 'GLOBAL' | 'ORG' | 'VIRTUAL_ORG'

export const ROLE_SCOPE_LABEL: Record<RoleScopeType, string> = {
  GLOBAL: '全局',
  ORG: '组织',
  VIRTUAL_ORG: '虚拟组织'
}

/** 角色列表项（`GET /api/v1/roles`，契约 V1.0-role-lifecycle） */
export interface RoleSummary {
  role_code: string
  role_name: string
  scope_type: RoleScopeType | string
  is_active: boolean
}

/** 角色详情（`GET /api/v1/roles/{roleCode}`）：页签角标取 assignment_count */
export interface RoleDetail {
  role_code: string
  role_name: string
  scope_type: RoleScopeType | string
  is_active: boolean
  permission_count: number
  assignment_count: number
}

/** 新建角色请求体（`POST /api/v1/roles`） */
export interface RoleCreateInput {
  role_code: string
  role_name: string
  scope_type: RoleScopeType
}

/** 新建角色结果：permission_count 恒为 0（不自动授权） */
export interface RoleCreateResult {
  role_code: string
  role_name: string
  scope_type: RoleScopeType | string
  is_active: boolean
  permission_count: number
  scope_policy_count: number
}

/** 复制角色请求体：源角色在路径里，body 只给新编码/名称 */
export interface RoleDuplicateInput {
  role_code: string
  role_name: string
}

/** 复制角色结果：计数为实际复制的当前生效权限与范围策略数 */
export interface RoleDuplicateResult {
  role_code: string
  role_name: string
  scope_type: RoleScopeType | string
  source_role_code: string
  permission_count: number
  scope_policy_count: number
}

/** 组织树里展示策略指向节点时可用的最小信息（来自 org-tree，不额外请求） */
export interface ScopeTargetRef {
  org_unit_id: OrgUnitId
  org_name: string
}

/**
 * 角色影响预览（A6，`GET /roles/{roleCode}/impact`）。
 *
 * 只读计数，不递增 policy_version。人数在快照缺失时后端给 null，
 * 前端必须显示“未提供”，不能自行当成 0；降级原因在 limitations 里。
 */
/**
 * 角色分配的载体类型。
 *
 * POSITION 是 v1.6 / ADR-019 新增的机制值：给岗位配一次角色，任何担任该岗位的人自动获得；
 * 授权事实仍在 role_assignment，不建独立表。
 */
export type RoleAssignmentCarrierType = 'ASSIGNMENT' | 'ORG_MEMBERSHIP' | 'POSITION'

export type RoleAssignmentStatus = 'EFFECTIVE' | 'PENDING' | 'EXPIRED'

/** `GET /roles/{roleCode}/assignments` 的 items 元素 */
export interface RoleAssignmentItem {
  assignment_id: string
  role_code: string
  carrier_type: RoleAssignmentCarrierType | string
  carrier_id: string
  party_id?: string | null
  party_name?: string | null
  org_unit_id?: string | null
  org_unit_name?: string | null
  /** POSITION 载体的岗位编码（ADR-013 R10 管理侧只读）；缺失时显示岗位 ID */
  position_code?: string | null
  /** 可选：部分后端版本会带岗位名；缺失时仍显示任职 ID */
  position_name?: string | null
  effective_from?: string | null
  effective_to?: string | null
  status: RoleAssignmentStatus | string
  created_at?: string | null
}

/** 回收结果：闭合关系而非删除；policy_version 是本次写入后的租户策略版本 */
export interface RoleAssignmentRevokeResult {
  assignment_id: string
  closed_at: string
  policy_version: number
  already_closed?: boolean
}

/** `GET /parties/{id}/assignments` 的 items 元素（分配时选任职） */
export interface PartyAssignmentItem {
  assignment_id: string
  org_unit_id: string
  org_unit_name?: string | null
  position_name?: string | null
  valid_from?: string | null
  valid_to?: string | null
  status: 'ACTIVE' | 'ENDED' | string
}

/** 分配角色请求体：字段名必须与后端 AssignRoleRequest 一致（snake_case） */
export interface RoleAssignInput {
  carrier_type: RoleAssignmentCarrierType
  carrier_id: string
  effective_from?: string
  /**
   * POSITION 载体的大规模在岗二次确认标记（后端在岗 ≥100 时缺省会 409 TS-ROLE-1003）。
   * 只有前端已展示影响预览并由用户确认后才传 true。
   */
  confirmed?: boolean
}

export interface RoleImpact {
  role_code?: string
  assigned_person_count: number | null
  scope_org_node_count: number | null
  permission_count: number | null
  scope_orphaned_count: number | null
  limitations?: string[] | null
}
