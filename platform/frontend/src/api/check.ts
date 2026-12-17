/**
 * 鉴权引擎 API —— 仅用于沙箱模拟器与联调调试
 *
 * 契约 §7 明确：`/check` 是**外部契约，非前端使用**。
 * 控制台的按钮可见性以 `/auth/me` 的 permissions 为准（见 stores/auth.ts），
 * 不在这里维护第二套权限判断，否则前后端会出现两套权限事实。
 */
import type { CheckRequest, CheckResponse } from '@/types'
import { API, touchEndpoint } from './endpoints'
import { request } from './http'

export interface CheckOptions {
  signal?: AbortSignal
  /**
   * 被检查人 ≠ 当前登录人时必须显式声明，服务端据此校验"管理员代看"边界。
   *
   * 权限检查页、人员管理的代看、批量检查都走这一个入口，不要在页面里各拼各的头：
   * 漏带会被后端按契约 403（且不应触发整页 403）；错带成当前登录人则等于冒用。
   */
  actAsPartyId?: string
}

/** 直接判定（权限沙箱/调试）。请求体不带 tenant_id —— 租户从 token 解析 */
export function check(req: CheckRequest, options: CheckOptions = {}): Promise<CheckResponse> {
  const def = touchEndpoint('check')
  return request<CheckResponse>({
    url: def.path,
    method: def.method,
    data: req,
    signal: options.signal,
    // 代看必须由调用方显式声明；不声明时沿用会话（管理员已切换代看）。
    actAsPartyId: options.actAsPartyId,
    // 403 由页面就地展示原因，不能跳整页「无权限」，否则页面其它部分全没了。
    forbiddenRedirect: false
  })
}
