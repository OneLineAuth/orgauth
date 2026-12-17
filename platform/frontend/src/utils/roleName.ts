/**
 * 角色显示名。
 *
 * 规则（2026-11-18 全中文化）：
 *  - `role_name` 已是中文 → 直接用（数据可配优先）；
 *  - `role_name` 为空、等于编码，或仍是英文占位 → 用编码对应的中文名，并按
 *    「部门经理（DEPT_MANAGER）」形式保留编码，方便排查与对接；
 *  - 没有中文名可配的未知编码 → 至少显示编码，不显示空白。
 *
 * 编码本身是契约的一部分，**不翻译**。
 */
const ROLE_NAME_BY_CODE: Record<string, string> = {
  DEPT_MANAGER: '部门经理',
  GROUP_ADMIN: '集团管理员',
  PLANT_MANAGER: '厂长',
  SECTOR_LEAD: '板块负责人',
  AUDITOR: '审计员',
  SYS_ADMIN: '系统管理员',
  HR_BP: 'HR 业务伙伴',
  VIRTUAL_CHAIR: '虚拟组织主席',
  RND_MANAGER: '研发经理',
  ORG_VIEWER: '组织查看员'
}

const CJK = /[\u3400-\u9fff]/

export function roleDisplayName(role: {
  role_code: string
  role_name?: string | null
}): string {
  const code = (role.role_code || '').trim()
  const name = (role.role_name || '').trim()
  if (name && name !== code && CJK.test(name)) return name

  const zh = ROLE_NAME_BY_CODE[code]
  if (zh) return `${zh}（${code}）`
  return name || code || '未命名角色'
}
