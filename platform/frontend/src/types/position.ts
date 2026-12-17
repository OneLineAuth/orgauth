/**
 * 岗位（org 域主数据，ADR-019 v1.6 管理端）
 *
 * 岗位只是角色的一种载体：给岗位配一次角色，任何人担任该岗位即自动获得。
 * `job_family` 仅展示，绝不参与判定（ADR-019 §9 / I2：给机制不给语义）。
 */
export interface ManagedPosition {
  position_id: string
  position_code: string
  position_name: string
  org_unit_id: string
  org_unit_name?: string | null
  job_family?: string | null
  active: boolean
  /** 当前在岗任职人数（服务端计数，空岗位为 0） */
  in_post_count: number
}

export interface PositionImpact {
  position_id: string
  position_code: string
  position_name: string
  org_unit_id: string
  /** 在岗 N 人：挂在该岗位上的当前任职人数，是岗位授权可能生效的上限 */
  in_post_count: number
  /** 跨隔离单元 M 人：任职组织与岗位所属组织不在同一隔离单元；岗位不提供穿透 */
  cross_unit_count: number
  /** 空岗位 K 人：同组织下 position_id 为空的当前任职人数（无岗位授权来源） */
  empty_post_count: number
  /** 该岗位当前 POSITION 授权热行数 */
  role_assignment_count: number
}

export interface PositionCreateInput {
  org_unit_id: string
  position_code: string
  position_name: string
  job_family?: string
}

export interface PositionUpdateInput {
  /** 写入即锁定：只读回传，传不同值会被后端 400 */
  org_unit_id?: string
  position_code?: string
  position_name: string
  job_family?: string
}

export interface PositionPageQuery {
  keyword?: string
  orgUnitId?: string
  activeOnly?: boolean
  page?: number
  size?: number
}

/**
 * 「无岗位在岗任职」清单（仅只读）。
 *
 * position_id 为空 = 无岗位授权来源：不继承组织、不继承上级岗位、不猜同名文本。
 * 清单用来回答「有多少人处在这个状态」，名称缺失时为 null，前端不得伪造。
 */
export interface UnassignedAssignment {
  assignment_id: string
  party_id: string
  party_name?: string | null
  org_unit_id: string
  org_unit_name?: string | null
  valid_from?: string | null
}

export interface UnassignedAssignmentsView {
  total: number
  items: UnassignedAssignment[]
}
