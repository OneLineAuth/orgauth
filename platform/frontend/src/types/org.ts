/**
 * 组织域类型
 *
 * 唯一来源：契约 §2（OrgTreeNode 12 个字段，已冻结）、§3（组织详情/新建/修改）
 *
 * ⚠️ 关键差异（相对第一版骨架）：
 *  - 树是**扁平节点列表**，不是嵌套 children；建树由前端按 parent_id 完成；
 *  - 懒加载判断用 `has_children`，**不许**用 `position_count > 0` 或 `child_count` 去猜；
 *  - 历史/计划态由后端给 `is_readonly`，前端不自行推断。
 */
import type { ISODate, OrgUnitId, PartyId, TenantId, ViewCode } from './common'

export type OrgNature = 'EMPLOYMENT' | 'VIRTUAL' | 'HYBRID'
export type LifecycleStatus = 'NORMAL' | 'FROZEN' | 'DISSOLVED'
/** 记录状态：PLANNED=未来生效、ACTIVE=当前有效、SUPERSEDED=已被后续版本取代 */
export type RecordStatus = 'PLANNED' | 'ACTIVE' | 'SUPERSEDED'

/** 成员载体：与 DDL 的 membership_carrier CHECK 一致 */
export type MembershipCarrier = 'ASSIGNMENT' | 'ORG_MEMBERSHIP' | 'BOTH'

/**
 * 架构视图（`GET /api/v1/org-views`）。
 *
 * 下拉框、组织树查询、变更/导入视图选择一律读这里的 `view_code + view_name`；
 * 前端不维护编码枚举或标签映射。
 */
export interface OrgView {
  view_code: ViewCode
  view_name: string
  is_active: boolean
  allowed_org_natures: OrgNature[]
  membership_carrier: MembershipCarrier
  participates_in_legal_reporting: boolean
}

export interface OrgViewCreatePayload {
  view_code: string
  view_name: string
  allowed_org_natures?: OrgNature[]
  membership_carrier?: MembershipCarrier
  participates_in_legal_reporting?: boolean
  is_active?: boolean
}

/** view_code 不可改，只提交要修改的字段。 */
export interface OrgViewUpdatePayload {
  view_name?: string
  allowed_org_natures?: OrgNature[]
  membership_carrier?: MembershipCarrier
  participates_in_legal_reporting?: boolean
  is_active?: boolean
}

/** 契约 §2 冻结的 12 个字段，字段名不可改 */
export interface OrgTreeNode {
  org_unit_id: OrgUnitId
  org_code: string
  org_name: string
  org_nature: OrgNature
  lifecycle_status: LifecycleStatus
  record_status: RecordStatus
  parent_id: OrgUnitId | null
  depth: number
  has_children: boolean
  position_count: number
  legal_entity_name: string | null
  /** 历史态/计划态为 true，前端据此禁用操作 */
  is_readonly: boolean
}

/** 契约 §2 查询参数 */
export interface OrgTreeQuery {
  view_code: ViewCode
  parent_id?: OrgUnitId
  /** 关键字筛选：后端返回匹配节点 + 完整祖先链，不拉全量树。 */
  keyword?: string
  /** 默认 1，最大 3（后端限制，防一次拉全表） */
  depth?: 1 | 2 | 3
  /**
   * 时点参数由 API 层统一补齐（`api/org.ts` 调 utils/timeParams 从时光机 store 取），
   * 调用方显式传值时以传入值为准（沙箱等"按任意时点试算"场景用）。
   * 参数名固定 snake_case：as_of / as_known_at。
   */
  as_of?: ISODate
  as_known_at?: ISODate
}

/** 契约 §2 响应 */
export interface OrgTreeResponse {
  nodes: OrgTreeNode[]
  as_of: ISODate
  as_known_at: ISODate
  /** 策略版本号，前端缓存与 SDK 对账都用它（契约 §1 备注） */
  policy_version: number
}

// ---------------------------------------------------------------------------
// 组织详情（契约 §3：详情 + 负责人 + 多段任职摘要 + 矩阵汇报关系，只读）
// 契约未逐条列字段名，以下与 DDL 对齐，待后端 Swagger 确认
// ---------------------------------------------------------------------------

export interface AssignmentBrief {
  assignment_id: string
  party_id: PartyId
  party_name: string
  position_name?: string | null
  /** 是否主任职；同一时段只能有一个 true（GiST 兜底） */
  is_primary: boolean
  valid_from: ISODate
  valid_to: ISODate | null
}

export type ReportingType = 'SOLID' | 'DOTTED_FUNCTIONAL' | 'MATRIX'

/**
 * 组织下当前任职（`GET /api/v1/org-assignments?org_unit_id=&as_of=`）。
 *
 * 数据来自 authz 域的任职快照，org 服务不跨 schema 直读；
 * 快照只镜像 position_id，岗位名由后端按 ADR-013 R10 在管理侧只读补齐；
 * 空岗位时 position_id / position_name 均为 null（前端显示「未设岗位」，不伪造）。
 */
export interface OrgAssignmentItem {
  assignment_id: string
  party_id: PartyId
  party_name: string | null
  /** 空岗位授权时为 null */
  position_id?: string | null
  position_name: string | null
  is_primary: boolean
  valid_from: string
  valid_to: string | null
  /** 保留字段：当前接口只返回该时点仍有效的任职（恒为 ACTIVE） */
  status?: 'ACTIVE' | 'ENDED'
}

export interface OrgAssignmentsView {
  items: OrgAssignmentItem[]
}

/**
 * 批量在职人数（`GET /api/v1/org-assignments/count?org_unit_ids=a,b`）。
 *
 * `counts` 对传入的每个 id 都有值：无任职的组织返回 0（不是缺 key），
 * 因此列表列可以直接 `counts[id] ?? 0`，不会出现空白单元格。
 */
export interface OrgAssignmentCountsView {
  counts: Record<string, number>
}

/** 矩阵汇报关系：v1.0 只读展示，编辑推 v1.1（G-13） */
export interface ReportingRelation {
  relationship_id: string
  relationship_type: ReportingType
  subordinate_party_id: PartyId
  subordinate_name: string
  superior_party_id: PartyId
  superior_name: string
  is_primary?: boolean
}

export interface OrgUnitLeader {
  party_id: PartyId
  party_name: string
  position_name?: string | null
}

export interface OrgUnitDetail {
  org_unit_id: OrgUnitId
  tenant_id: TenantId
  org_code: string
  org_name: string
  org_nature: OrgNature
  lifecycle_status: LifecycleStatus
  record_status: RecordStatus
  parent_id: OrgUnitId | null
  depth: number
  /** ltree 路径，只读展示 */
  path?: string
  position_count: number
  /** 在职人数：来自 authz 的当前有效任职数（详情单独查一次，列表批量查） */
  headcount?: number
  legal_entity_id?: string | null
  legal_entity_name?: string | null
  leader?: OrgUnitLeader | null
  assignments?: AssignmentBrief[]
  reporting?: ReportingRelation[]
  valid_from?: ISODate
  valid_to?: ISODate | null
  is_readonly: boolean
  ext?: Record<string, unknown>
}

/** 契约 §3 POST 建部门 */
export interface OrgUnitCreatePayload {
  org_code: string
  org_name: string
  org_nature: OrgNature
  parent_id: OrgUnitId | null
  view_code: ViewCode
  legal_entity_id?: string
  /** 不传则后端取当前时点 */
  effect_date?: ISODate
  ext?: Record<string, unknown>
}

/**
 * 契约 §3 PUT 改部门：**只允许改 org_name / ext**
 * org_code 不可改（前端置灰、后端拒绝）；
 * org_nature 与 legal_entity_id 都走变更工单——法人归属变更涉及发薪主体，属组织调整而非普通编辑，
 * 因此请求体里**不提供** legal_entity_id 字段，界面引导到"发起变更"。
 */
export interface OrgUnitUpdatePayload {
  org_name?: string
  ext?: Record<string, unknown>
}
