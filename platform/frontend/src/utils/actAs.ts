/**
 * 管理员代看（X-Act-As）的请求头决策。
 *
 * 契约：/check 的 subject.party_id 必须由令牌主体代表；管理员要看别人，
 * 必须显式声明 X-Act-As，否则后端 403（TS-AUTH-1002）。
 *
 * 这里只做一件事：被检查人 ≠ 当前登录人时返回其 party_id；相同则返回 undefined
 * （沿用会话：管理员已切换到该人员代看时，会话头必须保留）。
 *
 * 权限检查、人员管理的代看、批量检查都调用本函数，禁止各页面自己拼头。
 */
export function actAsPartyIdFor(targetPartyId: string, currentPartyId: string): string | undefined {
  const target = targetPartyId.trim()
  if (!target) return undefined
  if (target === currentPartyId.trim()) return undefined
  return target
}
