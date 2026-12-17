/**
 * 认证 API（契约 §1）
 *
 * 只负责「拿当前用户」；换 token 属于 IdP 的职责，见 src/auth/idp.ts。
 */
import type {
  ActAsCandidatesResponse,
  ActAsSwitchResponse,
  MeResponse
} from '@/types'
import { API, touchEndpoint } from './endpoints'
import { request } from './http'

/**
 * 当前用户与权限上下文。
 * 这是登录后第一跳：菜单、按钮、视图都依赖它。
 * `policy_version` 必须缓存下来（SDK 对账与权限刷新判断都用）。
 */
export function getMe(signal?: AbortSignal): Promise<MeResponse> {
  const def = touchEndpoint('authMe')
  return request<MeResponse>({ url: def.path, method: def.method, signal })
}

export interface LocalLoginResponse {
  access_token: string
  token_type: string
  expires_in: number
  tenant_id: string
  party_id: string
  role: string
}

/** 本地管理员 fallback 登录（仅后端 mode=local 时可用）。 */
export function loginLocal(username: string, password: string): Promise<LocalLoginResponse> {
  const def = touchEndpoint('authLogin')
  return request<LocalLoginResponse>({
    url: def.path,
    method: def.method,
    data: { username, password }
  })
}

/** 演示环境一键登录：仅当后端开启 AND 本地管理员凭据齐备时可用。 */
export function loginDemo(): Promise<LocalLoginResponse> {
  const def = touchEndpoint('authDemoLogin')
  return request<LocalLoginResponse>({ url: def.path, method: def.method })
}

/** 身份切换选择器数据；开关关闭时 enabled=false。 */
export function getActAsCandidates(): Promise<ActAsCandidatesResponse> {
  const def = touchEndpoint('actAsCandidates')
  return request<ActAsCandidatesResponse>({ url: def.path, method: def.method })
}

/** 切换到目标人员（由后端写 ENTER 审计）。 */
export function enterActAs(partyId: string): Promise<ActAsSwitchResponse> {
  const def = touchEndpoint('actAsEnter')
  return request<ActAsSwitchResponse>({
    url: def.path,
    method: def.method,
    data: { party_id: partyId }
  })
}

/** 回到管理员（由后端写 EXIT 审计）。 */
export function exitActAs(fromPartyId: string): Promise<ActAsSwitchResponse> {
  const def = touchEndpoint('actAsExit')
  return request<ActAsSwitchResponse>({
    url: def.path,
    method: def.method,
    params: fromPartyId ? { from_party_id: fromPartyId } : {}
  })
}
