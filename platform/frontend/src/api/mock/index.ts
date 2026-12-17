/**
 * 开发期 Mock（VITE_ENABLE_MOCK=true 时启用）
 *
 * 只实现**已冻结**契约（§1–§7）的假数据；未冻结接口（§8）走 PendingContract，不在这里造数据。
 * 一旦后端 Swagger 就绪即整体删除。
 */
import type {
  ChangeExecuteResponse,
  ChangeImpactItem,
  ChangeIssue,
  ChangePreviewResult,
  ChangeSubmitResponse,
  CheckRequest,
  CheckResponse,
  MeResponse,
  OrgTreeNode,
  OrgTreeResponse,
  OrgUnitDetail,
  RolePermissionResponse
} from '@/types'

export const NOT_MATCHED = Symbol('mock-not-matched')

export function isMockEnabled(): boolean {
  return String(import.meta.env.VITE_ENABLE_MOCK) === 'true'
}

function abortError(): Error {
  const e = new Error('request aborted') as Error & { code: string }
  e.code = 'ERR_CANCELED'
  return e
}

/** 带取消支持的延时：时间轴连续拖动时，旧请求必须能被打断 */
function delay(ms: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) return reject(abortError())
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    function onAbort() {
      clearTimeout(timer)
      reject(abortError())
    }
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

// ---------------------------------------------------------------------------
// 契约 §2 组织树：扁平节点列表（12 字段）
// ---------------------------------------------------------------------------
const n = (
  id: string,
  parent: string | null,
  name: string,
  code: string,
  depth: number,
  opts: Partial<OrgTreeNode> = {}
): OrgTreeNode => ({
  org_unit_id: id,
  org_code: code,
  org_name: name,
  org_nature: 'EMPLOYMENT',
  lifecycle_status: 'NORMAL',
  record_status: 'ACTIVE',
  parent_id: parent,
  depth,
  has_children: false,
  position_count: 0,
  legal_entity_name: '示例科技有限公司',
  is_readonly: false,
  ...opts
})

const ORG_NODES: OrgTreeNode[] = [
  n('OU-HQ', null, '集团总部', 'OU-HQ', 0, { has_children: true, position_count: 42 }),
  n('OU-A', 'OU-HQ', '子公司A', 'OU-A', 1, { has_children: true, position_count: 96 }),
  n('OU-A-1', 'OU-A', 'A部门', 'OU-A-1', 2, { has_children: true, position_count: 30 }),
  n('OU-A-1-1', 'OU-A-1', 'A部门一组', 'OU-A-1-1', 3, { position_count: 12 }),
  n('OU-A-2', 'OU-A', 'B部门', 'OU-A-2', 2, { position_count: 22 }),
  n('OU-A-3', 'OU-A', 'C部门（已撤销）', 'OU-A-3', 2, {
    lifecycle_status: 'DISSOLVED',
    record_status: 'SUPERSEDED',
    position_count: 0
  }),
  n('OU-A-4', 'OU-A', '老项目组（冻结）', 'OU-A-4', 2, { lifecycle_status: 'FROZEN', position_count: 6 }),
  n('OU-B', 'OU-HQ', '子公司B', 'OU-B', 1, { has_children: true, position_count: 51 }),
  n('OU-B-1', 'OU-B', '交付部', 'OU-B-1', 2, { position_count: 28 }),
  n('OU-B-2', 'OU-B', '研发部', 'OU-B-2', 2, { position_count: 23 }),
  n('OU-V', null, '虚拟组织域', 'OU-V', 0, {
    org_nature: 'VIRTUAL',
    has_children: true,
    position_count: 0,
    legal_entity_name: null
  }),
  n('OU-V-1', 'OU-V', 'XX 委员会', 'OU-V-1', 1, {
    org_nature: 'VIRTUAL',
    position_count: 0,
    legal_entity_name: null
  })
]

// ---------------------------------------------------------------------------
// 契约 §4 预览：五段响应
// ---------------------------------------------------------------------------
const MOCK_ITEMS: ChangeImpactItem[] = [
  {
    item_id: 'I-1',
    entity_type: 'ASSIGNMENT',
    entity_id: 'AS-1001',
    display_name: '张三（P-001）· A部门-部门负责人',
    action: 'MIGRATE',
    selected: true,
    blocking_level: 'INFO',
    reason: '随 A 部门撤销并入交付部',
    after_state: { org_name: '交付部', position_name: '部门负责人' }
  },
  {
    item_id: 'I-2',
    entity_type: 'ASSIGNMENT',
    entity_id: 'AS-1002',
    display_name: '李四（P-002）· A部门-专员',
    action: 'MIGRATE',
    selected: true,
    blocking_level: 'INFO',
    reason: '随 A 部门撤销并入交付部',
    after_state: { org_name: '交付部', position_name: null }
  },
  {
    item_id: 'I-3',
    entity_type: 'REPORTING',
    entity_id: 'RR-2001',
    display_name: '张三 → 李四（虚线/条线）',
    action: 'KEEP',
    selected: true,
    blocking_level: 'WARN',
    reason: '条线汇报不自动重排，保持原样可能指向旧组织',
    after_state: { note: '保留，需人工重排' }
  },
  {
    item_id: 'I-4',
    entity_type: 'ROLE',
    entity_id: 'RA-3001',
    display_name: '部门负责人 · 张三',
    action: 'REBUILD',
    selected: true,
    blocking_level: 'INFO',
    reason: '任职换新，角色在新 assignment 上克隆重建',
    after_state: { carrier: '新 assignment', valid_from: '生效日' }
  },
  {
    item_id: 'I-5',
    entity_type: 'SCOPE_POLICY',
    entity_id: 'SP-4001',
    display_name: '订单 · 本组织及下级（A部门）',
    action: 'INVALIDATE',
    selected: true,
    blocking_level: 'BLOCK',
    reason: '数据范围指向被撤销节点',
    after_state: { status: 'ORPHANED' }
  },
  {
    item_id: 'I-6',
    entity_type: 'POSITION',
    entity_id: 'PS-5001',
    display_name: '交付部 · 专员岗',
    action: 'MIGRATE',
    selected: true,
    blocking_level: 'INFO',
    reason: '岗位归属随组织走',
    after_state: { org_name: '交付部' }
  }
]

function buildPreview(body: { change_type?: string; sources?: unknown[] }): ChangePreviewResult {
  const isDissolve = body?.change_type === 'DISSOLVE'

  const blockings: ChangeIssue[] = isDissolve
    ? [
        {
          code: 'R03',
          level: 'BLOCK',
          message: '该部门仍有 30 人在职，只能“冻结”，不能“撤销”',
          fix_hint: '先完成人员迁移，或把变更类型改为冻结'
        },
        {
          code: 'R05',
          level: 'BLOCK',
          message: '该部门有一个进行中的变更（单号 CHG-2024-0031），请先处理',
          fix_hint: '联系发起人撤回，或等待其生效'
        }
      ]
    : [
        {
          code: 'R08',
          level: 'BLOCK',
          message: '有 1 条数据范围策略指向该部门，请先重新指定',
          fix_hint: '到角色权限页把该策略改指向或停用'
        }
      ]

  const warnings: ChangeIssue[] = isDissolve
    ? [
        {
          code: 'R13',
          level: 'WARN',
          message: '有 7 条条线汇报需人工重排，未处理将保持原样',
          fix_hint: '迁移后到人员档案重挂',
          acknowledged: false
        },
        {
          code: 'R12',
          level: 'WARN',
          message: '一次变更影响 320 人，建议拆成多批执行',
          fix_hint: '按子部门拆分为多次变更，单批不超过 200 人',
          acknowledged: false
        }
      ]
    : [
        {
          code: 'R11',
          level: 'WARN',
          message: '涉及发薪主体变更，需 HR + 财务双确认',
          fix_hint: '先取得财务书面确认',
          acknowledged: false
        }
      ]

  const infos: ChangeIssue[] = isDissolve
    ? [{ code: 'R14', level: 'INFO', message: '目标部门编制 50，迁入后 58，超出 8 人' }]
    : [{ code: 'R15', level: 'INFO', message: '3 人的岗位在目标部门无对应，将置空待分配' }]

  return {
    blockings,
    warnings,
    infos,
    summary: {
      affected_people: isDissolve ? 30 : 12,
      roles_lost: 12,
      reporting_pending: 7,
      orphan_policies: 1,
      blocking_count: blockings.length,
      estimated_ms: 8000
    },
    items: MOCK_ITEMS.map((i) => ({ ...i }))
  }
}

const ME: MeResponse = {
  party_id: 'P-001',
  party_name: '张三',
  tenant_id: 'T001',
  roles: [
    { role_code: 'DEPT_MANAGER', role_name: '部门负责人' },
    { role_code: 'HR_ADMIN', role_name: 'HR 管理员' }
  ],
  permissions: [
    'org:read',
    'org:create',
    'org:update',
    'org:freeze',
    'org:dissolve',
    'change:create',
    'change:execute',
    'role:update',
    'resource:register',
    'audit:read'
  ],
  views: [
    { view_code: 'ADMIN', view_name: '行政架构' },
    { view_code: 'FUNCTIONAL', view_name: '管理架构' },
    { view_code: 'VIRTUAL', view_name: '虚拟架构' }
  ],
  policy_version: 12,
  as_of_mode_allowed: true
}

const ROLE_PERMISSIONS: RolePermissionResponse = {
  role_code: 'DEPT_MANAGER',
  permissions: [
    { permission_code: 'order:read', granted: true },
    { permission_code: 'order:create', granted: true },
    { permission_code: 'order:delete', granted: false },
    { permission_code: 'user_profile:read', granted: true },
    { permission_code: 'org:read', granted: true }
  ],
  scope_policies: [
    {
      policy_id: 'SP-1',
      scope_rule_type: 'ORG_TREE',
      view_code: 'ADMIN',
      permission_code: 'order:read',
      rule_value: { org_unit_id: 'OU-A' },
      status: 'ACTIVE',
      orphaned: false
    },
    {
      policy_id: 'SP-2',
      scope_rule_type: 'SELF',
      view_code: null,
      permission_code: null,
      rule_value: {},
      status: 'ACTIVE',
      orphaned: false
    },
    {
      policy_id: 'SP-3',
      scope_rule_type: 'ORG_TREE',
      view_code: 'FUNCTIONAL',
      permission_code: 'user_profile:read',
      rule_value: { org_unit_id: 'OU-A-3' },
      status: 'ACTIVE',
      orphaned: true
    }
  ]
}

/**
 * @returns 命中则返回 data 部分（信封由 http.ts 解包，mock 直接给 data）
 */
export async function mockRequest(
  method: string,
  url: string,
  payload?: unknown,
  signal?: AbortSignal
): Promise<unknown | typeof NOT_MATCHED> {
  const path = url.split('?')[0]

  if (method === 'GET' && path === '/api/v1/auth/me') {
    await delay(120, signal)
    return ME
  }

  if (method === 'GET' && path === '/api/v1/org-tree') {
    await delay(280, signal)
    // 支持 parent_id/depth 的简化版：depth=1 且不传 parent_id 时只给根
    const resp: OrgTreeResponse = {
      nodes: ORG_NODES,
      as_of: '2026-11-06',
      as_known_at: '2026-11-06',
      policy_version: 12
    }
    return resp
  }

  if (method === 'GET' && path.startsWith('/api/v1/org-units/')) {
    await delay(200, signal)
    const id = decodeURIComponent(path.split('/').pop() || '')
    const node = ORG_NODES.find((x) => x.org_unit_id === id)
    if (!node) throw Object.assign(new Error('组织不存在'), { code: 'TS-ORG-404' })
    const detail: OrgUnitDetail = {
      ...node,
      tenant_id: 'T001',
      path: 'OU-HQ.OU-A.OU-A-1',
      legal_entity_id: 'LE-1',
      leader: { party_id: 'P-001', party_name: '张三', position_name: '部门负责人' },
      assignments: [
        {
          assignment_id: 'AS-1001',
          party_id: 'P-001',
          party_name: '张三',
          position_name: '部门负责人',
          is_primary: true,
          valid_from: '2024-06-01',
          valid_to: null
        },
        {
          assignment_id: 'AS-0900',
          party_id: 'P-003',
          party_name: '王五',
          position_name: '专员',
          is_primary: true,
          valid_from: '2023-01-01',
          valid_to: '2024-05-31'
        }
      ],
      reporting: [
        {
          relationship_id: 'RR-1',
          relationship_type: 'SOLID',
          subordinate_party_id: 'P-002',
          subordinate_name: '李四',
          superior_party_id: 'P-001',
          superior_name: '张三',
          is_primary: true
        },
        {
          relationship_id: 'RR-2',
          relationship_type: 'DOTTED_FUNCTIONAL',
          subordinate_party_id: 'P-002',
          subordinate_name: '李四',
          superior_party_id: 'P-004',
          superior_name: '赵六'
        }
      ],
      valid_from: '2020-01-01',
      valid_to: null
    }
    return detail
  }

  if (method === 'POST' && path === '/api/v1/org-units') {
    await delay(300, signal)
    return { org_unit_id: 'OU-NEW-1' }
  }

  if (method === 'PUT' && path.startsWith('/api/v1/org-units/')) {
    await delay(300, signal)
    return undefined
  }

  if (method === 'POST' && path === '/api/v1/check') {
    await delay(60, signal)
    const req = payload as CheckRequest
    const partyId = req?.subject?.party_id ?? req?.principal?.party_id
    const ok = partyId === 'P-001'
    const resp: CheckResponse = {
      decision: ok ? 'ALLOW' : 'DENY',
      // 契约 §7：空数组 = 不需要行级过滤；"全量可见"必须显式 ALL
      row_filters: ok ? [{ field: 'org_path', op: 'UNDER', value: 'OU-HQ.OU-A' }] : [],
      reason: ok ? 'Role:Manager -> scope:ORG_TREE' : '未命中任何角色或策略',
      subject_context: {
        assignment_id: req?.subject?.acting_assignment_id ?? null,
        position_id: null
      },
      grant_sources: ok ? ['ASSIGNMENT'] : []
    }
    return resp
  }

  if (method === 'POST' && path === '/api/v1/org-changes/preview') {
    await delay(520, signal)
    return buildPreview((payload ?? {}) as { change_type?: string })
  }

  if (method === 'POST' && path === '/api/v1/org-changes') {
    await delay(700, signal)
    const resp: ChangeSubmitResponse = {
      change_id: 'CHG-2026-0001',
      change_no: 'CHG-2026-0001',
      // 提交只到 PENDING，绝不返回 EFFECTIVE（契约 §5）
      status: 'PENDING'
    }
    return resp
  }

  const execMatch = path.match(/^\/api\/v1\/org-changes\/([^/]+)\/execute$/)
  if (method === 'POST' && execMatch) {
    await delay(900, signal)
    const resp: ChangeExecuteResponse = {
      change_id: decodeURIComponent(execMatch[1]),
      change_no: 'CHG-2026-0001',
      status: 'EXECUTING'
    }
    return resp
  }

  const permMatch = path.match(/^\/api\/v1\/roles\/([^/]+)\/permissions$/)
  if (method === 'GET' && permMatch) {
    await delay(200, signal)
    return ROLE_PERMISSIONS
  }

  return NOT_MATCHED
}
