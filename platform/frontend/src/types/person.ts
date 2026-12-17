export interface PersonRow {
  party_id: string
  party_code: string
  name: string
  active: boolean
  primary_assignment_id: string | null
  primary_org_unit_id: string | null
  /**
   * 主部门名称（后端 ADR-013 R13 只读补齐）。
   * 前端**不再**用“当前视图组织树”反查名称：切到其它/空视图时树里没有该节点，
   * 会回落显示 OU-PLANTA-FUEL 这类编码。只有拿不到名称时才回退 id。
   */
  primary_org_unit_name?: string | null
  primary_assignment_type: string | null
  /** 当前主职岗位 ID（可空 = 无岗位授权来源）；显示名称用 primary_position_name */
  primary_position_id?: string | null
  primary_position_name?: string | null
  /** 当前有效任职条数（含兼职；空岗位也算一条）。列名「当前任职」取这个值。 */
  active_assignment_count: number
  /** 全部已开始的任职条数（含已结束，按 assignment 去重）；任职历史弹窗「共 N 条」用。 */
  assignment_history_count: number
}

export interface CreatePersonPayload {
  party_code: string
  name: string
  org_unit_id?: string
  position_id?: string
  assignment_type?: string
  effective_from?: string
}

export interface UpdatePersonPayload {
  name: string
}

/**
 * 调岗请求：目标组织 + 岗位 ID + 生效日；keep_old_assignment=true 表示兼职而非调岗。
 *
 * ADR-019 T3 / G12：v1.6 起只收 `position_id`；旧字段 `position_name` 传了会被后端 400
 * 拒绝（自由文本不能再写进 assignment.position_id）。
 */
export interface TransferPersonPayload {
  target_org_unit_id: string
  position_id?: string
  effective_date?: string
  keep_old_assignment?: boolean
}

export interface PersonTransferResult {
  person: PersonRow
  from_assignment_id: string | null
  from_org_unit_id: string | null
  to_assignment_id: string
  to_org_unit_id: string
  effective_date: string
  keep_old_assignment: boolean
  /** false 表示 assign 已提交、但 authz 快照回填失败；/check 可能尚未按新任职判定 */
  authz_snapshot_synced: boolean
}
