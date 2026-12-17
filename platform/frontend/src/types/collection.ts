/**
 * 集合型授权对象（ADR-016）
 *
 * 硬约束：
 *  - 集合**没有** type / kind / category 字段，也没有父集合（D1）；
 *    前端不得在新建表单里出现"类型/分类"，否则等于把客户语义塞回内核。
 *  - 判定路径只认 `collection_id@version`；成员 id 集只能通过展开接口拿（D6）。
 *  - `filtered_out_count` 缺失表示"中心没给"，**不是 0**（R1 / SDK 3.0）。
 */

/** 集合列表行 / 详情主体（结构恒与类型无关） */
export interface CollectionSummary {
  collection_id: string
  collection_code: string
  collection_name: string
  /** 判定使用的版本；0 表示尚未物化，命中即 DENY（COLLECTION_EMPTY） */
  current_version: number
  /** 当前版本的去重成员数 */
  member_count: number
  /** 后端 wire 字段为 active（非 is_active） */
  active: boolean
  /** 兼容旧字段；新接口统一用 active */
  is_active?: boolean
  updated_at?: string | null
}

/** `GET /api/v1/collections/{id}`：在列表字段之上补审计与（可选）过滤计数 */
export interface CollectionDetail extends CollectionSummary {
  created_at?: string | null
  created_by?: string | null
  updated_by?: string | null
  /** 按当前主体可见单元过滤掉的成员数；缺失 = 未知，不能补 0 */
  filtered_out_count?: number | null
  reason?: string | null
}

/** `GET /api/v1/collections` 的 data；后端若直接返回数组，API 层会归一化 */
export interface CollectionListResult {
  items: CollectionSummary[]
  total?: number
  page?: number
  size?: number
}

/** `POST /api/v1/collections` 入参：只有编码 + 名称（ADR-016 D1） */
export interface CollectionCreatePayload {
  collection_code: string
  collection_name: string
}

/**
 * `GET /api/v1/collections/{id}/members?version=` 响应（对齐 SDK 3.0 的展开契约）。
 * `empty=true` 是硬信号：空集 ≠ 不过滤。
 */
/**
 * `POST /api/v1/collections/{id}/members` 入参。
 * 后端只接受 add/remove 两个字段；两者不能同时为空，否则 400 TS-COM-9001。
 */
export interface CollectionMemberChangePayload {
  add: string[]
  remove: string[]
}

/** 成员变更结果：新版本 / 新成员数由后端同事务物化后返回 */
export interface CollectionMemberChangeResult {
  collection_id: string
  collection_version: number
  member_count: number
  added: number
  removed: number
  snapshot_status?: string | null
}

export interface CollectionMemberExpansion {
  collection_id: string
  collection_version: number
  member_count?: number | null
  visible_count?: number | null
  filtered_out_count?: number | null
  org_unit_ids: string[]
  /**
   * id + org name (display only). Backend fills it via the org internal names API;
   * null/absent means "name unavailable" -> UI falls back to the code.
   */
  members?: CollectionMemberItem[] | null
  empty?: boolean
  degraded?: boolean
  isolation_unit_id?: string | null
  view_id?: string | null
  reason?: string | null
}

/** One expanded collection member: id is authoritative, name is display-only. */
export interface CollectionMemberItem {
  org_unit_id: string
  org_unit_name?: string | null
}
