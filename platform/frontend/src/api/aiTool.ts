/**
 * 工具网关 facade（契约 §9.1）：一次调用 = check → consume → 执行 → 落账。
 *
 * 三条与调用方有关的约定（写在这里，避免各页面各拼一套）：
 *  1. `request_id` **由调用方生成**，且重试**必须复用同一个**——网关不会替你生成；
 *     每次点击都换新键 = 幂等失效（额度扣两次、副作用发生两次）。
 *  2. 执行前**不要再调一次 `/check`**：网关内部就是 `/check → consume → 执行 → 落账`，
 *     多调一次只会让决策日志出现两条判定。
 *  3. `DENY` / `REQUIRE_APPROVAL` 也回 HTTP 200，结论在 `data.decision` 里；
 *     只有网关自己的失败（`TOOL_` 前缀）和上游 409/400 才走异常分支。
 */
import type { ToolInvokeResult } from '@/types'
import { fillPath, touchEndpoint } from './endpoints'
import { request, type RequestOptions } from './http'

export interface ToolInvokeBody {
  /** 调用方生成；重试复用同一个（契约 §9.1 H2） */
  request_id: string
  subject: { party_id?: string; agent_id?: string | null }
  action_code: string
  /**
   * 工具入参。网关会把它原样作为 `/check` 的 `resource.context_attributes`，
   * 因此资源归属（`org_id`）与参数约束涉及的参数都必须在这里给出，否则判定 fail-closed。
   */
  input?: Record<string, unknown>
}

export interface ToolInvokeOptions {
  signal?: AbortSignal
  /** 与权限检查同一来源的代看身份（被代理执行人 ≠ 当前登录人时显式声明） */
  actAsPartyId?: string
}

export function invokeTool(
  tool: string,
  body: ToolInvokeBody,
  options: ToolInvokeOptions = {}
): Promise<ToolInvokeResult> {
  const def = touchEndpoint('aiToolInvoke')
  const opts: RequestOptions = {
    url: fillPath(def.path, { tool }),
    method: def.method,
    data: body,
    signal: options.signal,
    actAsPartyId: options.actAsPartyId,
    // 判定/扣减失败的 reason 要在页内原样展示，不能把整页替换成「无权限」
    forbiddenRedirect: false
  }
  return request<ToolInvokeResult>(opts)
}
