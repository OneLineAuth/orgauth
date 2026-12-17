/**
 * 通用类型与错误结构
 *
 * 唯一来源：《OrgAuth P0 接口契约 v1.0》(platform/docs/契约/P0接口契约_v1.0.md)
 *  - §0.1 响应信封 { code, message, data, trace_id }；分页 { items, total, page, size }
 *  - §0.2 时间 ISO-8601 带时区；**tenant_id 不由前端传**（从 token 解析）
 *  - §0.3 错误码分段：TS-AUTH / TS-ORG / TS-ASG / TS-AUTHZ / TS-CNG / TS-INT
 */

/** 日期（不含时间），'YYYY-MM-DD'，用于 as_of / as_known_at / effect_date */
export type ISODate = string

/** 带时区的日期时间，ISO 8601，例如 '2026-11-06T10:00:00+08:00' */
export type ISODateTime = string

/** 组织单元主键 */
export type OrgUnitId = string

/** 自然人 / 人员 party_id */
export type PartyId = string

/** 租户。**只在响应中出现**，请求体禁止携带（契约 §0.2） */
export type TenantId = string

/** 统一响应信封（契约 §0.1） */
export interface ApiEnvelope<T> {
  code: string
  message: string
  data: T
  trace_id?: string
}

export interface PageQuery {
  page?: number
  /** 契约字段名是 size，不是 page_size */
  size?: number
}

export interface PageResult<T> {
  items: T[]
  total: number
  page: number
  size: number
}

/**
 * 错误体（契约 §0.3 + §3/§5 的 data 补充字段）。
 * 后端把业务细节放在信封的 data 里，前端归一化后取值。
 */
export interface ApiErrorBody {
  code: string
  message: string
  trace_id?: string
  /** TS-CNG-409：冲突的变更单号（契约 §5） */
  conflict_change_no?: string
  conflict_operator?: string
  /** TS-ORG-409：编码重复 */
  conflict_field?: string
  existing_org_name?: string
  details?: Record<string, unknown>
}

/** 前端归一化后的错误对象：所有 api 层异常都会被转成它 */
export interface NormalizedError {
  code: string
  message: string
  trace_id?: string
  httpStatus?: number
  /** 是否可重试：网络错误 / 5xx / 429 可重试 */
  retriable: boolean
  raw?: unknown
}

/**
 * 契约未冻结占位（契约 §8）。
 *
 * 用法：未冻结接口的返回类型写成 `PendingContract<T>`，调用方**必须先判断 `__pending`**，
 * 禁止直接取业务字段，也禁止用 `any` 绕过——这样一旦后端冻结契约，
 * TypeScript 会在每个调用点报错，逼着我们把类型改回来，而不是悄悄传 undefined。
 */
export interface PendingContract<T> {
  readonly __pending: true
  /** 缺口编号，如 'B-08' */
  readonly __gap: string
  /** 该接口在哪份文档的哪一节被列为未冻结 */
  readonly __hint: string
  /** 期望形态，仅供工具/注释参考，**运行时一定不存在** */
  readonly __shape?: T
}

export function isPending(v: unknown): v is PendingContract<unknown> {
  return typeof v === 'object' && v !== null && (v as { __pending?: boolean }).__pending === true
}

/**
 * 组织视图编码（契约 §2）。
 *
 * **不预设枚举**：视图由后端 `org_view_definition` 配置，接口 `GET /api/v1/org-views`
 * 返回 `view_code + view_name`。前端只用字符串，不再写死 ADMIN / FUNCTIONAL / VIRTUAL，
 * 也不维护「编码 → 中文标签」映射。
 */
export type ViewCode = string
