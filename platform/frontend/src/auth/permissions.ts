/**
 * 权限点常量
 *
 * ⚠️ 契约 §1 只给了示例 `permissions: ["org:read", ...]`，**完整码表尚未冻结**。
 *    以下编码为前端提议（与资源目录的 resource_code:action 命名保持一致），
 *    联调时必须与 `/auth/me` 实际返回逐条核对；不一致表现为"按钮永远禁用"。
 *    缺口登记：G-19。
 */
export const PERMISSIONS = {
  ORG_READ: 'org:read',
  ORG_CREATE: 'org:create',
  ORG_UPDATE: 'org:update',
  ORG_FREEZE: 'org:freeze',
  ORG_DISSOLVE: 'org:dissolve',
  CHANGE_CREATE: 'change:create',
  CHANGE_EXECUTE: 'change:execute',
  ROLE_UPDATE: 'role:update',
  RESOURCE_REGISTER: 'resource:register',
  AUDIT_READ: 'audit:read'
} as const

export type PermissionCode = (typeof PERMISSIONS)[keyof typeof PERMISSIONS] | string

/**
 * 写操作通用判定：只读模式或缺少权限都不允许。
 *
 * 只读文案固定成「历史时点只读，请先回到今天」：用户看到禁用按钮时，
 * 必须知道**为什么**不能改、以及**怎么恢复**。未来时点同样只读，
 * 但用"历史时点"这个统一说法更容易被理解（且与顶部横幅一致）。
 */
export function denyReason(
  readOnly: boolean,
  allowed: boolean,
  permission: string,
  readOnlyText = '历史时点只读，请先回到今天'
): string {
  if (readOnly) return readOnlyText
  if (!allowed) return `缺少权限 ${permission}（或权限尚未加载）`
  return ''
}
