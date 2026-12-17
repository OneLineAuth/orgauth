/**
 * 鉴权引擎 /check 契约类型
 *
 * 来源：架构 v1.3 §6.1 + 契约 §7（row_filters 裁决）
 *
 * ⚠️ 契约 §7 明确：`/check` 是**外部契约，非前端使用**。
 *    控制台「按钮能不能点」应以 `/auth/me` 的 permissions 为准（契约 §1），
 *    本文件仅供「权限沙箱模拟器」（B-14，未冻结）与联调调试使用。
 */
import type { PartyId } from './common'

/**
 * 判定时点上下文（双时间轴）
 * as_of       ：业务时间——"哪一天的组织形态"
 * as_known_at ：认知时间——"截至哪一天我们已知的信息"
 */
export interface AuthzContext {
  as_of: string
  as_known_at: string
}

export interface CheckPrincipal {
  party_id: PartyId
}

/**
 * 判定主体（契约 v2.0）：人 + 可选任职会话。
 *
 * `acting_assignment_id` 是多任职人员的必须项：不传时后端只接受"该时点恰好 1 条任职"，
 * 0 条或 ≥2 条返回 400 TS-AUTHZ-1005。切换它就能演示"同一个人、不同岗位、判定不同"。
 */
export interface CheckSubject {
  party_id: PartyId
  acting_assignment_id?: string | null
  /**
   * Agent 与委托：Agent 主体。存在即走 Agent 分支（权限取 Agent 与委托人的交集）。
   * `party_id` 仍是调用方（服务账号），额度与审计归 `agent_id`。
   */
  agent_id?: string | null
  /**
   * Agent 与委托：委托人（被代声明的人）。只有带 `agent_id` 时才有意义；
   * 只传 `on_behalf_of` 不带 `agent_id` 会被后端 400 拒绝。
   */
  on_behalf_of?: string | null
}

/** 参数约束：工具参数约束（`EQ` / `IN` / `PREFIX` / `SUFFIX`） */
export interface ParamConstraint {
  param: string
  op: string
  value: string | string[]
}

/** 配额：配额快照。只读结论，扣减以 `consume` 为准 */
export interface QuotaInfo {
  remaining: number
  would_exceed: boolean
  limit: number
  window_end: string
  /** v2.8：与 `window_end` 同源，可由它自证判定用的是哪个窗口 */
  window_kind?: string
}

/** 字段级访问（v1.3 S3）：FULL / MASKED / HIDDEN */
export interface FieldAccessEntry {
  field: string
  access: 'FULL' | 'MASKED' | 'HIDDEN' | string
}

export interface FieldPolicy {
  mode: string
  fields: FieldAccessEntry[]
  uncovered?: 'FULL' | 'MASKED' | 'HIDDEN' | string | null
}

export interface CheckResource {
  type: string
  id: string
  /**
   * 资源归属属性。SELF 范围必须带 owner_party_id，
   * 缺失返回 decision=DENY, reason=SELF_ATTR_MISSING（契约 §7）。
   */
  context_attributes: Record<string, string | number | boolean>
}

/**
 * 请求体**没有 tenant_id**：租户从 token 解析（契约 §0.2）。
 * 这是 v1.3 §6.1 示例里唯一需要按契约修正的字段。
 */
export interface CheckRequest {
  /**
   * 契约 v2.0 身份入口：人 + 可选任职。
   * 与 `principal` 二选一；同时出现后端按 400 拒绝。
   */
  subject?: CheckSubject
  /** v1 过渡字段；新代码使用 `subject`，仅在需要兼容旧接口时使用 */
  principal?: CheckPrincipal
  /** '<resource_code>:<action>' */
  action: string
  resource: CheckResource
  /**
   * 时间轴上下文，可省略：省略时后端按"当前时点 + 当前认知"判定。
   * 只传 as_known_at 而不传 as_of 会被后端拒绝（没有业务含义）。
   */
  context?: AuthzContext
}

/**
 * 判定结论（契约 §5）。
 *
 * `REQUIRE_APPROVAL`（v2.3）不是"无权"，而是"这件事需要人点头"——调用方**不得执行**，
 * 但也不该把它展示成拒绝。前端遇到**未知值**一律按 `DENY` 处理（契约 §5.2 向前兼容铁律）。
 */
export type AuthzDecision = 'ALLOW' | 'DENY' | 'REQUIRE_APPROVAL'

/**
 * 契约 §7 / ADR-015 D8 / ADR-016 D6：op 只允许这六种，禁止自造。
 *
 * ⚠️ 前端消费时**必须**按「白名单」判断：未知 op 一律按拒绝处理，
 *    不得降级成 `ALL`（ADR-016 §6 硬规则②）。展示逻辑见 `@/utils/rowFilter`。
 */
export type RowFilterOp = 'ALL' | 'IN' | 'UNDER' | 'EQ' | 'ISOLATION' | 'COLLECTION'

/**
 * 行级过滤条件。
 * - `ALL` 固定写法：`{ field: '*', op: 'ALL', value: null }`（表示"全量可见"）
 * - **空数组只表示"不需要行级过滤"，不是"不限制"**（契约 §7）
 */
export interface RowFilter {
  field: string
  op: RowFilterOp
  value: string | null
}

/**
 * `collection_scope.collections[]` 的逐集合明细（ADR-016 D6 / SDK 3.0）。
 * 计数缺失表示"中心没给"，**不是 0**（前端不得补 0）。
 */
export interface CollectionRef {
  collection_id: string
  collection_version: number
  reported_count?: number | null
  visible_count?: number | null
  filtered_out_count?: number | null
}

/**
 * 集合范围汇总（ADR-016 D4/R1）。
 *
 * - `reported_count`     命中的集合上报成员总数（去重后）
 * - `visible_count`      按主体可见单元过滤后仍可见的成员数
 * - `filtered_out_count` 被隔离闸门（及视图）过滤掉的成员数
 *
 * 字段全部可选：老中心不返回该对象，或只返回部分字段；缺字段 = 未知，不显示 0。
 */
export interface CollectionScope {
  reported_count?: number | null
  visible_count?: number | null
  filtered_out_count?: number | null
  collections?: CollectionRef[]
}

export interface CheckResponse {
  decision: AuthzDecision
  /** 空数组 = 本次判定不需要行级过滤；不是"无限制" */
  row_filters: RowFilter[]
  /** 判定依据的人话说明，用于沙箱展示，如 'Role:Manager -> scope:ORG_TREE' */
  reason: string
  /**
   * 集合范围汇总。ADR-016 起后端在命中集合策略时回带；
   * 老中心不返回（可选），前端需按"缺字段"处理而非补 0。
   */
  collection_scope?: CollectionScope | null
  /**
   * 租户策略版本号（B8）。后端 2026-11-06 起回带；老版本可能没有，故可选。
   * SDK 的本地快照与缓存失效都以它为键。
   */
  policy_version?: string
  /**
   * v1.6 / ADR-019：本轮判定的任职会话。`position_id` 为空 = 该任职无岗位来源；
   * 它回答"这次是按哪条任职、哪个岗位判的"，也是演示"当前岗位变了"的举证字段。
   */
  subject_context?: {
    assignment_id?: string | null
    legal_entity_id?: string | null
    org_unit_id?: string | null
    position_id?: string | null
  } | null
  /**
   * v1.6 / ADR-019：本轮命中的授权来源，如 `["ASSIGNMENT"]`、`["ASSIGNMENT","POSITION"]`。
   * 空/缺失表示没有命中任何来源（DENY）。
   */
  grant_sources?: string[] | null

  /* ---- 以下为 Agent 与委托–4 的增量字段（契约 v2.0–v2.8），前端按"可选"处理 ---- */

  /** ALLOW 必填：本次判定读取的范围策略内容指纹（`sha256:<hex>`），用于回放/对账 */
  scope_policy_hash?: string | null
  /** 判定路径：传了时点参数走 TEMPORAL，否则 FAST */
  decision_path?: string | null
  deny_not_time_aware?: boolean
  /** TEMPORAL 且含 `UNDER` → false（"判定当时的组织路径"不可用当前快照展开） */
  row_filter_expandable?: boolean
  /** 字段级访问（早期版本 既有能力，前端此前未消费） */
  field_policy?: FieldPolicy | null
  /** 参数约束能力：工具参数约束；DENY 时为 `[]`，两侧原始约束只进决策日志 */
  param_constraints?: ParamConstraint[] | null
  /** 配额能力：配额快照；**仅 Agent 分支**出现，普通请求没有该键 */
  quota?: QuotaInfo | null
  /** 参数约束能力/3：参数约束能力未装配时的降级标记 */
  degraded?: string[] | null
  /** 审批能力：`REQUIRE_APPROVAL` 时的工单号与过期时间 */
  approval_ticket_id?: string | null
  approval_expires_at?: string | null
}

/**
 * 工具网关回包（契约 §9.1，`POST /api/v1/ai/tools/{tool}/invoke` 的 `data`）。
 *
 * 与 `/check` 的 `CheckResponse` **是两个东西**，不要混用：这里多出的是"执行过一次"的
 * 结果（`used_after` / `replayed` / 工具返回值），少掉的是判定依据。
 *
 * `used_after` / `remaining_after` 允许为 null：正常情况下网关每次都会回带（T1 后
 * 重放的 `remaining_after` 取首次 `quota_consume` 流水，与首次回包逐字段一致）；
 * 只有老中心或流水缺失时才可能缺字段。页面必须把 null 显示成"—"，不能补 0（那会伪造"额度扣光了"）。
 */
export interface ToolInvokeResult {
  decision: AuthzDecision | string
  /** DENY / REQUIRE_APPROVAL 时为上游原样 reason，前端不得改写 */
  reason?: string
  used_after: number | null
  remaining_after: number | null
  replayed: boolean
  /** 工具返回值与网关附加字段（demo 处理器返回 `result.seq`） */
  [k: string]: unknown
}

/** 是否"全量可见"：只有显式 ALL 才算，空数组不算 */
export function isAllScope(filters: RowFilter[]): boolean {
  return filters.some((f) => f.op === 'ALL')
}
