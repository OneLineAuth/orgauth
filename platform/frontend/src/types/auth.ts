/**
 * 认证与当前用户类型
 *
 * 冻结来源：契约 §1 `GET /api/v1/auth/me`
 * 登录流程（OIDC 授权码模式）不在契约里——客户 IdP 待确认，见 auth/idp.ts 的 IdpAdapter。
 */
import type { PartyId, TenantId, ViewCode } from './common'

export interface AuthRole {
  role_code: string
  role_name: string
}

export interface AuthView {
  view_code: ViewCode
  view_name: string
}

/** 契约 §1 响应 */
export interface MeResponse {
  party_id: PartyId
  party_name: string
  tenant_id: TenantId
  roles: AuthRole[]
  /** 形如 'org:read'；控制台按钮可见性以此为准（不是 /check） */
  permissions: string[]
  views: AuthView[]
  /** 策略版本；前端缓存与 SDK 对账都用它 */
  policy_version: number
  /**
   * 当前最新策略版本（S5 决议）。缓存失效判断以它为准；
   * 过渡期后端可能未返回，前端回退到 policy_version。
   */
  current_policy_version?: number
  /** 是否允许使用历史/未来时点模式（越权穿越的开关） */
  as_of_mode_allowed: boolean
  /**
   * 管理员代看：非空表示当前 party_id/roles/permissions 是目标人员的真实身份，
   * 管理员原身份仅用于回显与「回到管理员」。
   */
  act_as?: ActAsInfo | null
}

/** 管理员代看回显（契约扩展：X-Act-As） */
export interface ActAsInfo {
  admin_party_id: string
  admin_party_name: string
  party_id: string
  party_name: string
  primary_org_unit_id: string | null
}

/** 代看选择器候选（T-DEMO 人员 + 主部门 + 任职数） */
export interface ActAsCandidate {
  party_id: string
  party_name: string
  primary_org_unit_id: string | null
  assignment_count: number
}

export interface ActAsCandidatesResponse {
  enabled: boolean
  candidates: ActAsCandidate[]
  admin_party_id: string
  acting_party_id: string | null
}

export interface ActAsSwitchResponse {
  enabled: boolean
  admin_party_id: string
  party_id: string
  party_name: string
  primary_org_unit_id: string | null
  assignment_count: number
}

/** 令牌集（OIDC 授权码交换结果） */
export interface TokenSet {
  access_token: string
  /** 秒；用于静默刷新调度 */
  expires_in: number
  refresh_token?: string
  token_type?: string
  scope?: string
  /** 本地计算：绝对过期时间戳（ms） */
  expires_at?: number
  id_token?: string
}

export type AuthStatus = 'unknown' | 'anonymous' | 'authenticated'
