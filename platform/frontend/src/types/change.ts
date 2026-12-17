/**
 * 变更域类型
 *
 * 冻结来源：契约 §4（预览请求/响应）、§5（提交与执行是两个动作）、
 *           B3 §4（面板五段）、§5（R01–R16）、§6（状态机）
 *
 * ⚠️ 与第一版骨架的关键差异：
 *  1) **提交 ≠ 执行**（契约 §5 / 裁决 Q7）：
 *       POST /org-changes                  → DRAFT → PENDING
 *       POST /org-changes/{id}/execute     → PENDING → EXECUTING → EFFECTIVE
 *     向导只负责"提交到待确认"，执行在变更列表里做，禁止在向导里写"开始执行"。
 *  2) 预览响应用 `blockings / warnings / infos / summary / items` 五段；
 *     行字段固定 8 个，`after_state` 是**对象**（如 `{ org_name: 'B部门' }`）不是字符串。
 *  3) 请求体没有 tenant_id（契约 §0.2），也没有自定义的 migration 对象；
 *     人员策略挂在 `sources[].strategy` 上。
 */
import type { ISODate, OrgUnitId, PartyId } from './common'

/** B3 §1 适用范围。RENAME 无结构影响，走普通编辑 */
export type ChangeType = 'SPLIT' | 'MERGE' | 'DISSOLVE' | 'LEVEL_CHANGE' | 'MOVE'

export const CHANGE_TYPE_LABEL: Record<ChangeType | 'ROLLBACK', string> = {
  SPLIT: '拆分',
  MERGE: '合并',
  DISSOLVE: '撤销',
  LEVEL_CHANGE: '层级调整',
  MOVE: '搬迁',
  ROLLBACK: '回滚'
}

/** B3 §6.1 状态机 */
export type ChangeStatus =
  | 'DRAFT'
  | 'PENDING'
  | 'EXECUTING'
  | 'EFFECTIVE'
  | 'REJECTED'
  | 'CANCELLED'
  | 'FAILED'
  | 'ROLLED_BACK'

export const CHANGE_STATUS_LABEL: Record<ChangeStatus, string> = {
  DRAFT: '草稿',
  PENDING: '待确认',
  EXECUTING: '执行中',
  EFFECTIVE: '已生效',
  REJECTED: '已驳回',
  CANCELLED: '已取消',
  FAILED: '执行失败',
  ROLLED_BACK: '已回滚'
}

/** 占锁状态：PENDING/EXECUTING/FAILED 阻止同部门新变更（B3 §6.1） */
export const CHANGE_STATUS_LOCKING: ChangeStatus[] = ['PENDING', 'EXECUTING', 'FAILED']

/**
 * 状态机允许的迁移（B3 §6.1）。
 * 前端只用于按钮可用性，**最终裁决在后端**——前端不是并发防线。
 */
export const CHANGE_STATUS_TRANSITIONS: Record<ChangeStatus, ChangeStatus[]> = {
  DRAFT: ['PENDING', 'CANCELLED'],
  PENDING: ['EXECUTING', 'REJECTED', 'CANCELLED'],
  EXECUTING: ['EFFECTIVE', 'FAILED'],
  EFFECTIVE: ['ROLLED_BACK'],
  REJECTED: [],
  CANCELLED: [],
  FAILED: ['EXECUTING', 'ROLLED_BACK'],
  ROLLED_BACK: []
}

/** B3 §3.1 人员迁移四策略，挂在 sources[].strategy 上（契约 §4 请求示例） */
export type AssignmentStrategy = 'ALL_INHERIT' | 'LIST_PICK' | 'RATIO_HINT' | 'MANUAL_LATER'

export const ASSIGNMENT_STRATEGY_LABEL: Record<AssignmentStrategy, string> = {
  ALL_INHERIT: '整体继承到指定目标（默认）',
  LIST_PICK: '逐人勾选目标',
  RATIO_HINT: '按比例给建议（不自动执行）',
  MANUAL_LATER: '暂留待分配池'
}

/** 契约 §4：每个源部门一条，带策略与目标 */
export interface ChangeSourceInput {
  org_unit_id: OrgUnitId
  strategy: AssignmentStrategy
  /**
   * 该源迁移到哪个目标；MANUAL_LATER 时可为空。
   * MOVE / LEVEL_CHANGE 时语义不同：org_unit_id 是"新父部门"，target_id 不参与请求
   * （后端要求 target_org_unit_id = 被搬节点，sources[0] = 新父）。
   */
  target_id?: OrgUnitId
}

/** 契约 §4：member_plan 为逐人指定的补充计划（LIST_PICK 时使用） */
export interface ChangeMemberPlanItem {
  party_id: PartyId
  target_id: OrgUnitId
}

/**
 * 预览请求（契约 §4）。租户从 token 解析，请求体不带 tenant_id。
 * 预览只读、幂等、不落库，可以反复调。
 */
export interface ChangePreviewRequest {
  change_type: ChangeType
  /**
   * 载体部门：MERGE 保留的那个 / SPLIT 的源 / **MOVE 与 LEVEL_CHANGE 的被搬节点**。
   * 注意 MOVE/LEVEL_CHANGE 的新父部门放在 sources[0].org_unit_id，不在本字段。
   */
  target_org_unit_id: OrgUnitId
  sources: ChangeSourceInput[]
  effect_date: ISODate
  member_plan: ChangeMemberPlanItem[]
}

/** B3 §4.2：明细行 8 个字段（item_id 为契约新增第 9 个，用于勾选与去重） */
export type ChangeEntityType = 'ASSIGNMENT' | 'REPORTING' | 'ROLE' | 'SCOPE_POLICY' | 'POSITION'

export const ENTITY_TYPE_LABEL: Record<ChangeEntityType, string> = {
  ASSIGNMENT: '人员',
  REPORTING: '汇报线',
  ROLE: '角色',
  SCOPE_POLICY: '范围策略',
  POSITION: '岗位与法人'
}

export type ChangeItemAction = 'MIGRATE' | 'CLOSE' | 'REBUILD' | 'INVALIDATE' | 'KEEP'

export const ITEM_ACTION_LABEL: Record<ChangeItemAction, string> = {
  MIGRATE: '迁移',
  CLOSE: '闭合旧段',
  REBUILD: '重建',
  INVALIDATE: '失效',
  KEEP: '保留'
}

export type BlockingLevel = 'BLOCK' | 'WARN' | 'INFO'

/** B3 §5 规则编号（契约里字段名是 code，取值为 R01–R16） */
export type ChangeRuleCode =
  | 'R01'
  | 'R02'
  | 'R03'
  | 'R04'
  | 'R05'
  | 'R06'
  | 'R07'
  | 'R08'
  | 'R09'
  | 'R10'
  | 'R11'
  | 'R12'
  | 'R13'
  | 'R14'
  | 'R15'
  | 'R16'

/** 契约 §4：blockings / warnings / infos 三数组的元素 */
export interface ChangeIssue {
  code: string
  level: BlockingLevel
  message: string
  /** 怎么修；BLOCK 必须给，否则 HR 只能干瞪眼 */
  fix_hint?: string
  /** 契约示例中 warnings 带此字段；前端不自行推断 */
  acknowledged?: boolean
}

/** 契约 §4 明细行 */
export interface ChangeImpactItem {
  item_id: string
  entity_type: ChangeEntityType
  entity_id: string
  display_name: string
  action: ChangeItemAction
  selected: boolean
  blocking_level: BlockingLevel
  reason: string
  /** 契约示例：{ "org_name": "B部门" }。渲染时按 key-value 平铺展示 */
  after_state: Record<string, string | number | boolean | null>
}

/** 契约 §4 汇总（字段名以契约 §4 示例为准） */
export interface ChangePreviewSummary {
  affected_people: number
  /** 会失去权限的角色数 —— 业务方唯一真正在意的数字 */
  roles_lost: number
  reporting_pending: number
  orphan_policies: number
  blocking_count: number
  estimated_ms: number
}

/** 契约 §4 响应：五段 */
export interface ChangePreviewResult {
  blockings: ChangeIssue[]
  warnings: ChangeIssue[]
  infos: ChangeIssue[]
  summary: ChangePreviewSummary
  items: ChangeImpactItem[]
}

/**
 * 提交请求（契约 §5，`POST /api/v1/org-changes`）。
 * 契约未逐字给出请求体；这里按"预览参数 + 勾选结果 + 知悉回执"最小化声明，
 * 若后端 Swagger 不同，只改本文件与 api/change.ts。
 */
export interface ChangeSubmitRequest {
  change_type: ChangeType
  target_org_unit_id: OrgUnitId
  sources: ChangeSourceInput[]
  effect_date: ISODate
  member_plan: ChangeMemberPlanItem[]
  /** 只提交被勾选的行；未勾选=本次不处理 */
  items: ChangeImpactItem[]
  /** 已勾选"我已知悉"的规则编号（契约 warnings 元素带 acknowledged 字段） */
  acknowledged_codes: string[]
}

export interface ChangeSubmitResponse {
  change_id: string
  change_no: string
  /** 提交后必然是 PENDING（契约 §5） */
  status: ChangeStatus
}

/** 执行请求/响应（契约 §5，`POST /api/v1/org-changes/{id}/execute`） */
export interface ChangeExecuteResponse {
  change_id: string
  change_no: string
  status: ChangeStatus
}

/**
 * 变更记录行 —— **契约 §8 明确未冻结**（列表/详情）。
 * 这些字段仅供列表渲染占位，接口返回类型必须是 PendingContract，不得当作契约使用。
 */
export interface ChangeEventRowProvisional {
  change_id: string
  change_no: string
  change_type: ChangeType | 'ROLLBACK'
  effect_date: ISODate
  status: ChangeStatus
  operator_name: string
  description?: string
  target_org_unit_id?: string
  target_org_name?: string | null
}

/** 详情：映射（契约 `变更详情与执行日志_契约_v1.0.md` §4） */
export interface ChangeDetailMapping {
  entity_type: string
  source_id: string
  target_id: string
  source_name?: string | null
  target_name?: string | null
}

/** 详情：影响明细 */
export interface ChangeDetailImpactItem {
  item_id: string
  entity_type: ChangeEntityType
  entity_id: string
  action: ChangeItemAction
  selected: boolean
  blocking_level: BlockingLevel
  reason?: string | null
  after_state: Record<string, unknown>
}

/** 详情：执行日志 */
export interface ChangeDetailLog {
  log_id: string
  step: string
  level: 'INFO' | 'WARN' | 'ERROR'
  message?: string | null
  detail: Record<string, unknown>
  actor_id: string
  created_at: string
  /** EXECUTION_LOG = G-18 步骤；AUDIT_LOG = audit_log 合并 */
  source?: 'EXECUTION_LOG' | 'AUDIT_LOG'
}

/** 详情响应（G-18） */
export interface ChangeDetail {
  change_id: string
  change_no: string
  change_type: ChangeType | 'ROLLBACK'
  status: ChangeStatus
  target_org_unit_id: string
  target_org_name?: string | null
  effect_date: ISODate
  operator_id: string
  operator_name?: string | null
  parent_change_id?: string | null
  created_at?: string | null
  executed_at?: string | null
  materialized_at?: string | null
  mappings: ChangeDetailMapping[]
  impact_items: ChangeDetailImpactItem[]
  logs: ChangeDetailLog[]
  logs_available: boolean
}

/** 24h 未物化告警项（物化可靠性） */
export interface ChangeStaleItem {
  change_id: string
  change_no: string
  change_type: string
  target_org_unit_id: string
  target_org_name?: string | null
  effect_date: string
  executed_at?: string | null
  materializing_at?: string | null
  hours_overdue: number
}

export interface ChangeRetryResult {
  change_id: string
  change_type: string
  materialized: boolean
}
