/** 运维指标接口支持的统计窗口 */
export type OpsMetricsWindow = '1h' | '24h' | '7d'

/** 决策路径分布：FAST / TEMPORAL / unknown 三者之和应等于 decision_count */
export interface DecisionPathSplit {
  fast: number
  temporal: number
  unknown: number
}

/**
 * GET /api/v1/insights/metrics 的 data
 *
 * - deny_rate 是 DENY 占比（0–100，一位小数），DENY 是正常判定，不是错误率
 * - latency_p95_ms 无样本时为 null，前端必须显示“无样本”
 * - stale_changes 当前恒为 null，且列入 unavailable_metrics，前端不得补 0
 */
export interface OpsMetrics {
  window: string
  decision_count: number
  null_client_decision_count: number
  deny_rate: number
  latency_p95_ms: number | null
  decision_path_split: DecisionPathSplit
  stale_changes: number | null
  orphan_policies: number
  generated_at: string
  unavailable_metrics: string[]
  note: string
}

export interface PermissionHealthCounts {
  role_count: number
  permission_count: number
  assignment_count: number
  scope_policy_count: number
}

export interface OrphanedPolicy {
  role_code: string
  role_name: string
  policy_name: string
  org_unit_id?: string | null
}

export interface AllScopeRole {
  role_code: string
  role_name: string
  policy_name: string
}

export interface UnusedRole {
  role_code: string
  role_name: string
}

export interface DeniedGroup {
  party_id?: string
  action?: string
  count: number
}

export interface PermissionHealth {
  counts: PermissionHealthCounts
  orphaned_policies: OrphanedPolicy[]
  all_scope_roles: AllScopeRole[]
  unused_roles: UnusedRole[]
  decision_window_days: number
  decisions: {
    allow: number
    deny: number
    total: number
    deny_rate: number
    top_denied_parties: DeniedGroup[]
    top_denied_actions: DeniedGroup[]
  }
}
