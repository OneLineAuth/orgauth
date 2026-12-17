<script setup lang="ts">
/**
 * 角色与权限页（对应原型第 3 页）
 *
 * 契约 §6 已冻结：`GET /roles/{id}/permissions` 返回 permissions[] + scope_policies[]。
 * 角色清单来自 `GET /api/v1/roles`（租户内全量角色，不再是“我的角色”）。
 * 新建 / 复制走 V1.0-role-lifecycle；编码重复返回 409 TS-ROLE-1002，在弹窗内联提示。
 *
 * 能看哪些数据的 `orphaned: true` 必须显红并阻止保存（B3 §3.4 / R08）——这是原型的空缺（G-02）。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  assignRole,
  createRole,
  duplicateRole,
  getOrgTree,
  getPartyAssignments,
  getPositionImpact,
  getRoleAssignments,
  listEnabledPositions,
  getRoleDetail,
  getRoleImpact,
  getRolePermission,
  getRoles,
  grantRolePermission,
  listPersonsPage,
  revokeRoleAssignment,
  revokeRolePermission
} from '@/api'
import { useAuthStore } from '@/stores/auth'
import { roleDisplayName } from '@/utils/roleName'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { useOrgTreeStore } from '@/stores/orgTree'
import { useUiConfigStore } from '@/stores/uiConfig'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'
import { PERMISSIONS } from '@/auth/permissions'
import { ExtensionSlot, detailTabContributions, fieldRendererComponent } from '@/extensions'
import type {
  ManagedPosition,
  OrgTreeNode,
  PartyAssignmentItem,
  PersonRow,
  PositionImpact,
  RoleAssignmentItem,
  RoleDetail,
  RoleImpact,
  RolePermissionResponse,
  RoleScopeType,
  RoleSummary,
  ScopePolicy,
  ScopeRuleType
} from '@/types'
import { DATA_SCOPE_LABEL, ROLE_SCOPE_LABEL } from '@/types'
import { formatDate } from '@/utils/datetime'
import { formatErrorDetail, isAbortError, isRetriableError } from '@/utils/error'

/** 与后端 RoleLifecycleAppService.ROLE_CODE_PATTERN 保持同一条规则 */
const ROLE_CODE_PATTERN = /^[A-Z][A-Z0-9_]*$/
const ROLE_CODE_MAX = 64
const ROLE_NAME_MAX = 200

const auth = useAuthStore()
const tm = useTimeMachineStore()
const orgStore = useOrgTreeStore()
/** v1.5 P3 档 1：字段标签 / 列显隐 / 字典全部来自后端配置包 */
const ui = useUiConfigStore()

/**
 * v1.5 P3 命名插槽：
 *  - list.actions → 页面操作区（由 ExtensionSlot 渲染）
 *  - detail.tabs  → 页签按钮与面板由本页渲染，内容来自扩展
 *  - field.renderer → scope_type 单元格可由扩展替换
 */
const extensionTabs = computed(() => detailTabContributions('role'))
const activeExtensionTab = computed(() =>
  extensionTabs.value.find((tab) => tab.id === activeTab.value)
)
const scopeRenderer = fieldRendererComponent('role', 'scope_type')
const listActionProps = computed<Record<string, unknown>>(() => ({
  page: 'role',
  roleCode: activeRoleCode.value,
  roles: roles.value,
  reload: () => loadRoles()
}))

const activeRoleCode = ref('')
const activeTab = ref('function')
const binding = ref<RolePermissionResponse | null>(null)
const roleDetail = ref<RoleDetail | null>(null)
const roleDetailLoading = ref(false)
const loading = ref(false)
const error = ref<string | null>(null)

/**
 * 编辑态：本地草稿里保存"已勾选的权限码"。
 *
 * 为什么不在模板上直接改 `p.granted`：那样原始数据被就地污染，
 * 用户勾了又取消时无法判断"到底改没改"，保存按钮也没法正确地禁用。
 * 草稿 + 原值比对（diff）是唯一能准确算出"授予什么、回收什么"的做法。
 */
const draft = ref<Set<string>>(new Set())
const saving = ref(false)

/**
 * A6 保存前影响预览弹窗。
 *
 * 点击「保存配置」只打开弹窗并拉取只读影响面；用户点「确认保存」才真正发授予/回收请求，
 * 点「取消」或关闭弹窗不会产生任何写请求。
 */
const impactVisible = ref(false)
const impactLoading = ref(false)
const impactError = ref<string | null>(null)
const impact = ref<RoleImpact | null>(null)
const impactLimitations = computed(() => impact.value?.limitations ?? [])
let impactRequestSeq = 0

// ---------------------------------------------------------------- 角色列表
const roles = ref<RoleSummary[]>([])
const rolesLoading = ref(false)
const rolesError = ref('')
const rolesTotal = ref(0)

/**
 * 当前角色的展示名：`板块负责人（SECTOR_LEAD）`。
 *
 * 编码是契约的一部分不能丢，但只显示编码用户看不懂（2026-11-19 反馈：
 * 「分配角色给人员」弹窗只显示 SECTOR_LEAD）。统一复用 utils/roleName，
 * 不在本页另写映射，避免与角色列表出现两套名称。
 */
const activeRoleDisplay = computed(() =>
  roleDisplayName({
    role_code: activeRoleCode.value,
    role_name: roles.value.find((r) => r.role_code === activeRoleCode.value)?.role_name
  })
)

// ---------------------------------------------------------------- 角色 → 人
/**
 * 后端契约（V1.0-role-assignment）：
 *  - GET  /roles/{roleCode}/assignments?page=&size=&includeHistory=
 *  - POST /roles/{roleCode}/assignments  body: carrier_type / carrier_id / effective_from
 *  - DELETE /roles/{roleCode}/assignments/{assignmentId}（闭合，幂等）
 *
 * 角色只配权限/范围还不够：不分配到具体任职上，角色不会参与判定。
 */
const assignmentPageSize = ref(20)
const assignmentItems = ref<RoleAssignmentItem[]>([])
const assignmentTotal = ref(0)
const assignmentPage = ref(1)
const assignmentLoading = ref(false)
const assignmentError = ref('')
const assignmentIncludeHistory = ref(false)

/**
 * 请求序号（2026-11-19 修复"已分配岗位偶发加载失败"）。
 *
 * 快速切页签/切角色时，同一个列表可能并发多个请求：先发的失败、后发的成功。
 * 旧实现无序号，**任何**一次失败都会把 items 清空并写入错误态 —— 即使更新的请求
 * 已经成功，界面仍停在"加载失败"，只能刷新恢复。现在只有最新一次请求能写状态。
 */
let assignmentSeq = 0
let positionAssignmentsSeq = 0

/**
 * 只读列表的统一取数：传输层失败 / 5xx / 429 自动重试一次（200ms 退避）。
 *
 * 列表是幂等只读请求，重试不会产生副作用；而"偶发网络异常"往往一次重试即恢复。
 * 业务错误（400/403/404/409）**不重试**，直接带着错误码与 trace_id 展示。
 */
async function loadAssignmentsOnce(
  roleCode: string,
  query: Parameters<typeof getRoleAssignments>[1]
): Promise<Awaited<ReturnType<typeof getRoleAssignments>>> {
  try {
    return await getRoleAssignments(roleCode, query)
  } catch (e) {
    if (!isRetriableError(e)) throw e
    await new Promise((resolve) => setTimeout(resolve, 200))
    return await getRoleAssignments(roleCode, query)
  }
}

const ASSIGNMENT_STATUS_LABEL: Record<string, string> = {
  EFFECTIVE: '生效中',
  PENDING: '未生效',
  EXPIRED: '已失效'
}

function assignmentStatusLabel(status: string): string {
  return ASSIGNMENT_STATUS_LABEL[status] || status || '—'
}

function assignmentStatusClass(status: string): string {
  if (status === 'EFFECTIVE') return 'badge--green'
  if (status === 'PENDING') return 'badge--amber'
  return 'badge--gray'
}

/**
 * 任职（岗位）列：ASSIGNMENT 以真实岗位名优先；没有岗位时明确写“未设岗位”，
 * 而不是把“任职 <id>”当岗位名，也不出现“—”。
 */
function assignmentPosition(row: RoleAssignmentItem): string {
  if (row.position_name) return row.position_name
  return row.carrier_type === 'ASSIGNMENT' ? '未设岗位' : '虚拟成员'
}

function assignmentOrg(row: RoleAssignmentItem): string {
  return row.org_unit_name || row.org_unit_id || '未归属组织'
}

/**
 * 人员列：优先姓名，其次 party_id；连 party_id 都没有时回落到载体，
 * 保证每一行都能看出“这条分配挂在哪”，不再出现纯占位“—”。
 */
function assignmentPerson(row: RoleAssignmentItem): string {
  return row.party_name || row.party_id || `未解析人员（${row.carrier_id}）`
}

function canRevokeAssignment(row: RoleAssignmentItem): boolean {
  return canEdit.value && row.status === 'EFFECTIVE' && !row.effective_to
}

async function loadAssignments(page = assignmentPage.value): Promise<void> {
  if (!activeRoleCode.value) return
  const seq = ++assignmentSeq
  const targetPage = Math.max(1, page)
  assignmentLoading.value = true
  assignmentError.value = ''
  try {
    const res = await loadAssignmentsOnce(activeRoleCode.value, {
      page: targetPage,
      size: assignmentPageSize.value,
      includeHistory: assignmentIncludeHistory.value,
      // 与「已分配岗位」彻底分开：人员页签只认 ASSIGNMENT，POSITION 不进这个列表
      carrierType: 'ASSIGNMENT'
    })
    // 已被更新的请求取代：丢弃，避免"旧的慢响应覆盖新结果"
    if (seq !== assignmentSeq) return
    assignmentItems.value = res.items ?? []
    assignmentTotal.value = Number(res.total) || 0
    assignmentPage.value = Number(res.page) || targetPage
  } catch (e) {
    if (seq !== assignmentSeq) return
    assignmentItems.value = []
    assignmentTotal.value = 0
    if (isAbortError(e)) return
    assignmentError.value = formatErrorDetail(e, '已分配人员加载失败')
  } finally {
    if (seq === assignmentSeq) assignmentLoading.value = false
  }
}

/*
 * 已分配岗位（ADR-019 v1.6）
 *
 * 与「已分配人员」并列，但载体过滤为 POSITION：列表展示岗位 ID + 名称 + 在岗人数，
 * 分配时只收岗位（carrier_id=position_id），不再让人从"任职"里绕。
 */
const positionAssignments = ref<RoleAssignmentItem[]>([])
const positionAssignmentsTotal = ref(0)
const positionAssignmentsPage = ref(1)
const positionAssignmentsPageSize = ref(20)
const positionAssignmentsLoading = ref(false)
const positionAssignmentsError = ref('')
const positionIncludeHistory = ref(false)

async function loadPositionAssignments(pageNo = positionAssignmentsPage.value): Promise<void> {
  if (!activeRoleCode.value) return
  const seq = ++positionAssignmentsSeq
  const targetPage = Math.max(1, pageNo)
  positionAssignmentsLoading.value = true
  positionAssignmentsError.value = ''
  try {
    const res = await loadAssignmentsOnce(activeRoleCode.value, {
      page: targetPage,
      size: positionAssignmentsPageSize.value,
      includeHistory: positionIncludeHistory.value,
      carrierType: 'POSITION'
    })
    if (seq !== positionAssignmentsSeq) return
    positionAssignments.value = res.items ?? []
    positionAssignmentsTotal.value = Number(res.total) || 0
    positionAssignmentsPage.value = Number(res.page) || targetPage
    void loadPositionImpacts(positionAssignments.value)
  } catch (e) {
    if (seq !== positionAssignmentsSeq) return
    positionAssignments.value = []
    positionAssignmentsTotal.value = 0
    if (isAbortError(e)) return
    positionAssignmentsError.value = formatErrorDetail(e, '已分配岗位加载失败')
  } finally {
    if (seq === positionAssignmentsSeq) positionAssignmentsLoading.value = false
  }
}

function onPositionAssignmentPageChange(pageNo: number): void {
  void loadPositionAssignments(pageNo)
}

/**
 * 「已分配岗位」附近的 impact 三数（验收 #21）。
 *
 * 每个 POSITION 行都直接展示「在岗 N / 跨单元 M / 空岗位 K」——只读、按需批量拉取。
 * 只对本页出现过的岗位请求一次；失败不阻断列表，单元格显示「—」，不补 0。
 */
const positionImpacts = ref<Record<string, PositionImpact>>({})
const positionImpactsLoading = ref<Record<string, boolean>>({})

async function loadPositionImpacts(rows: RoleAssignmentItem[]): Promise<void> {
  const ids = [
    ...new Set(
      rows
        .filter((row) => row.carrier_type === 'POSITION' && row.carrier_id)
        .map((row) => row.carrier_id)
    )
  ]
  await Promise.all(
    ids.map(async (id) => {
      if (positionImpacts.value[id] || positionImpactsLoading.value[id]) return
      positionImpactsLoading.value = { ...positionImpactsLoading.value, [id]: true }
      try {
        const impact = await getPositionImpact(id)
        positionImpacts.value = { ...positionImpacts.value, [id]: impact }
      } catch {
        // 单个岗位影响面失败不影响分配列表；单元格显示「—」而不是编造 0
      } finally {
        positionImpactsLoading.value = { ...positionImpactsLoading.value, [id]: false }
      }
    })
  )
}

function positionImpactOf(row: RoleAssignmentItem): PositionImpact | null {
  return positionImpacts.value[row.carrier_id] ?? null
}

function positionImpactSummary(row: RoleAssignmentItem): string {
  const impact = positionImpactOf(row)
  if (!impact) {
    return positionImpactsLoading.value[row.carrier_id] ? '影响面计算中…' : '影响面待加载'
  }
  return `在岗 ${impact.in_post_count} · 跨单元 ${impact.cross_unit_count} · 空岗位 ${impact.empty_post_count}`
}

function onPositionAssignmentPageSizeChange(size: number): void {
  positionAssignmentsPageSize.value = size
  positionAssignmentsPage.value = 1
  void loadPositionAssignments(1)
}

function onPositionIncludeHistoryChange(): void {
  positionAssignmentsPage.value = 1
  void loadPositionAssignments(1)
}

/** 岗位列：名称优先；没有名称时显示 ID，绝不把 job_family / 编码伪装成名称 */
function positionAssignmentLabel(row: RoleAssignmentItem): string {
  return row.position_name || `岗位 ${row.carrier_id}`
}

/** 岗位编码：岗位主数据的 position_code；缺失时保留 ID，不伪造编码 */
function positionAssignmentCode(row: RoleAssignmentItem): string {
  return row.position_code || row.carrier_id || '—'
}

/** 所属组织：R10 只读投影给出的 org_unit_id；名称快照不在 authz，如实显示 ID */
function positionAssignmentOrg(row: RoleAssignmentItem): string {
  return row.org_unit_name || row.org_unit_id || '—'
}

const positionAssignVisible = ref(false)
const positionAssignSaving = ref(false)
const positionAssignError = ref('')
const positionOrgNodes = ref<OrgTreeNode[]>([])
const positionOptions = ref<ManagedPosition[]>([])
const positionOptionsLoading = ref(false)
const positionAssignForm = reactive<{
  org_unit_id: string
  position_id: string
  effective_from: string
}>({
  org_unit_id: '',
  position_id: '',
  effective_from: ''
})

/** 分配岗位弹窗里的影响预览（验收 #17/#21）：三数 + 保存前二次确认。 */
const positionAssignImpact = ref<PositionImpact | null>(null)
const positionAssignImpactLoading = ref(false)
const positionAssignImpactError = ref('')

const positionOrgOptions = computed(() =>
  [...positionOrgNodes.value]
    .sort((a, b) => a.depth - b.depth)
    .map((n) => ({
      value: n.org_unit_id,
      label: `${'　'.repeat(Math.max(0, n.depth - 1))}${n.org_name}`
    }))
)

async function loadPositionOrgOptions(): Promise<void> {
  if (positionOrgNodes.value.length) return
  try {
    // 复用组织树做"按组织过滤"，不新造组织接口。
    const view = await orgStore.ensureView()
    if (!view || !orgStore.viewCode) return
    positionOrgNodes.value = (await getOrgTree({ view_code: orgStore.viewCode })).nodes
  } catch {
    positionOrgNodes.value = []
  }
}

async function loadPositionOptions(orgUnitId: string): Promise<void> {
  positionOptions.value = []
  if (!orgUnitId) return
  positionOptionsLoading.value = true
  try {
    positionOptions.value = await listEnabledPositions(orgUnitId)
  } catch (e) {
    positionAssignError.value = errorText(e, '岗位候选加载失败')
  } finally {
    positionOptionsLoading.value = false
  }
}

async function openPositionAssign(): Promise<void> {
  if (!canEdit.value || !activeRoleCode.value) return
  positionAssignForm.org_unit_id = ''
  positionAssignForm.position_id = ''
  positionAssignForm.effective_from = new Date().toISOString()
  positionAssignError.value = ''
  positionOptions.value = []
  positionAssignImpact.value = null
  positionAssignImpactError.value = ''
  positionAssignVisible.value = true
  await loadPositionOrgOptions()
}

async function onPositionOrgChange(orgUnitId: string): Promise<void> {
  positionAssignForm.position_id = ''
  positionAssignImpact.value = null
  positionAssignImpactError.value = ''
  await loadPositionOptions(orgUnitId)
}

/** 选中岗位后立即拉影响预览：在岗 N / 跨单元 M / 空岗位 K。 */
async function onPositionSelected(positionId: string): Promise<void> {
  positionAssignImpact.value = null
  positionAssignImpactError.value = ''
  if (!positionId) return
  positionAssignImpactLoading.value = true
  try {
    positionAssignImpact.value = await getPositionImpact(positionId)
  } catch (e) {
    positionAssignImpactError.value = errorText(e, '影响预览加载失败')
  } finally {
    positionAssignImpactLoading.value = false
  }
}

/**
 * 保存前二次确认（验收 #17/#21）。
 *
 * 先展示三数，再让用户显式确认；确认后才带 confirmed=true 调后端。
 * 后端在岗 ≥100 且没有 confirmed 时返回 409 TS-ROLE-1003，这里也兜底提示。
 */
async function submitPositionAssign(): Promise<void> {
  positionAssignError.value = ''
  if (!positionAssignForm.position_id) {
    positionAssignError.value = '请选择岗位；岗位授权按岗位授予，不按个人授予'
    return
  }
  if (!positionAssignForm.effective_from) {
    positionAssignError.value = '请选择生效时间'
    return
  }
  if (!activeRoleCode.value) return
  if (!positionAssignImpact.value) {
    positionAssignError.value = '请先等影响预览加载完成：分配前必须知道会影响多少在岗人员'
    return
  }
  const impact = positionAssignImpact.value
  const target = positionOptions.value.find(
    (p) => p.position_id === positionAssignForm.position_id
  )
  const positionLabel = target?.position_name || positionAssignForm.position_id
  try {
    await ElMessageBox.confirm(
      `即将把角色「${activeRoleDisplay.value}」分配给岗位「${positionLabel}」。\n` +
        `影响面：在岗 ${impact.in_post_count} 人 / 跨隔离单元 ${impact.cross_unit_count} 人 / ` +
        `空岗位 ${impact.empty_post_count} 人。\n` +
        '保存后该岗位现任者会立即获得该角色；原任职者调岗后自动失去。',
      '二次确认：分配岗位',
      { type: 'warning', confirmButtonText: '确认分配', cancelButtonText: '再想想' }
    )
  } catch {
    return
  }
  positionAssignSaving.value = true
  try {
    await assignRole(activeRoleCode.value, {
      carrier_type: 'POSITION',
      carrier_id: positionAssignForm.position_id,
      effective_from: positionAssignForm.effective_from,
      confirmed: true
    })
    positionAssignVisible.value = false
    positionAssignmentsPage.value = 1
    await loadPositionAssignments(1)
    await loadRoleDetail(activeRoleCode.value)
    const version = await refreshPolicyVersion()
    const versionText = version > 0 ? `v${version}` : '以最新 /auth/me 为准'
    ElMessage.success(
      `已把角色分配给岗位「${positionLabel}」；` +
        `该岗位现任者将自动获得授权。策略版本已变更为 ${versionText}。`
    )
  } catch (e) {
    const err = e as Error & { code?: string; data?: { in_post_count?: number } }
    if (err.code === 'TS-ROLE-1003') {
      positionAssignError.value =
        `该岗位当前在岗 ${err.data?.in_post_count ?? impact.in_post_count} 人，` +
        '后端要求二次确认；请重新打开弹窗、确认影响预览后再保存。'
    } else {
      positionAssignError.value = errorText(e, '岗位分配失败')
    }
  } finally {
    positionAssignSaving.value = false
  }
}

async function onRevokePositionAssignment(row: RoleAssignmentItem): Promise<void> {
  if (!activeRoleCode.value || !canRevokeAssignment(row)) return
  try {
    await ElMessageBox.confirm(
      `确认回收岗位「${positionAssignmentLabel(row)}」上的角色授权？回收后该岗位现任者立即失去该授权，历史仍可查。`,
      '回收岗位授权',
      { type: 'warning', confirmButtonText: '回收', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    const res = await revokeRoleAssignment(activeRoleCode.value, row.assignment_id)
    await loadPositionAssignments(positionAssignmentsPage.value)
    await loadRoleDetail(activeRoleCode.value)
    const version =
      res.policy_version && res.policy_version > 0
        ? res.policy_version
        : await refreshPolicyVersion()
    ElMessage.success(
      `${res.already_closed ? '该分配此前已闭合（幂等成功）' : '已回收'}；` +
        `策略版本 ${version > 0 ? `v${version}` : '以 /auth/me 为准'}。`
    )
  } catch (e) {
    ElMessage.error(errorText(e, '回收失败'))
  }
}

function selectTab(tab: string): void {
  activeTab.value = tab
  if (tab === 'assignments' && activeRoleCode.value) {
    void loadAssignments(assignmentPage.value)
  }
  if (tab === 'positions' && activeRoleCode.value) {
    void loadPositionAssignments(positionAssignmentsPage.value)
  }
}

function onAssignmentPageChange(page: number): void {
  void loadAssignments(page)
}

function onAssignmentPageSizeChange(size: number): void {
  assignmentPageSize.value = size
  assignmentPage.value = 1
  void loadAssignments(1)
}

function onIncludeHistoryChange(): void {
  assignmentPage.value = 1
  void loadAssignments(1)
}

/** 分配成功后统一刷新：以 /auth/me 的 policy_version 为准，不自己编版本号 */
async function refreshPolicyVersion(fallback?: number): Promise<number> {
  const ok = await auth.fetchMe()
  if (ok) return auth.policyVersion
  return fallback && fallback > 0 ? fallback : 0
}

const assignVisible = ref(false)
const assignSaving = ref(false)
const assignError = ref('')
const assignPersons = ref<PersonRow[]>([])
const assignPersonsLoading = ref(false)
const assignPartyAssignments = ref<PartyAssignmentItem[]>([])
const assignPartyAssignmentsLoading = ref(false)
const assignPartyAssignmentsError = ref('')
const assignForm = reactive<{
  party_id: string
  assignment_id: string
  effective_from: string
}>({
  party_id: '',
  assignment_id: '',
  effective_from: ''
})

const selectedPerson = computed(
  () => assignPersons.value.find((p) => p.party_id === assignForm.party_id) ?? null
)

/** 当前页已存在且仍生效的载体：用于在选项里标“已分配”（后端仍会兜底 400） */
const assignedCarrierIds = computed(
  () =>
    new Set(
      assignmentItems.value
        .filter((x) => x.status === 'EFFECTIVE' && !x.effective_to)
        .map((x) => x.carrier_id)
    )
)

function isAlreadyAssigned(assignmentId: string): boolean {
  return assignedCarrierIds.value.has(assignmentId)
}

function assignmentOptionLabel(a: PartyAssignmentItem): string {
  const org = a.org_unit_name || a.org_unit_id
  const pos = a.position_name || '未设岗位'
  const status = a.status === 'ENDED' ? '已结束' : '有效'
  return `${org} · ${pos} · ${status}`
}

async function openAssign(): Promise<void> {
  if (!canEdit.value || !activeRoleCode.value) return
  assignForm.party_id = ''
  assignForm.assignment_id = ''
  // 默认当前时间；后端 Instant 接受带时区 ISO
  assignForm.effective_from = new Date().toISOString()
  assignError.value = ''
  assignPartyAssignments.value = []
  assignPartyAssignmentsError.value = ''
  assignVisible.value = true
  await searchAssignPersons('')
}

/** 人员候选远程搜索：只取一页，5000 人下不拉全量（分页在服务端） */
async function searchAssignPersons(keyword = ''): Promise<void> {
  assignPersonsLoading.value = true
  try {
    const page = await listPersonsPage({ keyword, page: 1, size: 50 })
    assignPersons.value = page.items ?? []
  } catch (e) {
    assignPersons.value = []
    assignError.value = errorText(e, '人员列表加载失败')
  } finally {
    assignPersonsLoading.value = false
  }
}

async function onAssignPersonChange(partyId: string): Promise<void> {
  assignForm.assignment_id = ''
  assignPartyAssignments.value = []
  assignPartyAssignmentsError.value = ''
  if (!partyId) return
  assignPartyAssignmentsLoading.value = true
  try {
    assignPartyAssignments.value = await getPartyAssignments(partyId)
  } catch (e) {
    assignPartyAssignmentsError.value = errorText(e, '该人员的任职加载失败')
  } finally {
    assignPartyAssignmentsLoading.value = false
  }
}

async function submitAssign(): Promise<void> {
  assignError.value = ''
  if (!assignForm.party_id) {
    assignError.value = '请先选择人员'
    return
  }
  if (!assignForm.assignment_id) {
    assignError.value = '请选择该人员的任职；carrier_id 必须是具体任职 ID'
    return
  }
  if (!assignForm.effective_from) {
    assignError.value = '请选择生效时间'
    return
  }
  if (!activeRoleCode.value) return

  assignSaving.value = true
  try {
    await assignRole(activeRoleCode.value, {
      carrier_type: 'ASSIGNMENT',
      carrier_id: assignForm.assignment_id,
      effective_from: assignForm.effective_from
    })
    assignVisible.value = false

    const personName = selectedPerson.value?.name || assignForm.party_id
    const assignment = assignPartyAssignments.value.find(
      (a) => a.assignment_id === assignForm.assignment_id
    )
    const org = assignment?.org_unit_name || assignment?.org_unit_id || assignForm.assignment_id

    assignmentPage.value = 1
    await loadAssignments(1)
    await loadRoleDetail(activeRoleCode.value)
    const version = await refreshPolicyVersion()
    const versionText = version > 0 ? `v${version}` : '以最新 /auth/me 为准'

    const totalText = assignmentError.value
      ? '已分配（列表刷新失败，请点「刷新」确认人数）'
      : `已分配 ${assignmentTotal.value} 人`
    ElMessage.success(
      `${totalText}：${personName} → ${org}。策略版本已变更为 ${versionText}；请到「AI 沙箱试算」试一次判定。`
    )
  } catch (e) {
    assignError.value = errorText(e, '分配失败')
  } finally {
    assignSaving.value = false
  }
}

async function onRevokeAssignment(row: RoleAssignmentItem): Promise<void> {
  if (!activeRoleCode.value || !canRevokeAssignment(row)) return
  try {
    await ElMessageBox.confirm(
      `确认回收「${assignmentPerson(row)} → ${assignmentOrg(row)}」的角色分配？回收后该授权立即失效，但历史仍可查。`,
      '回收角色分配',
      {
        type: 'warning',
        confirmButtonText: '回收',
        cancelButtonText: '取消'
      }
    )
  } catch {
    return
  }

  try {
    const res = await revokeRoleAssignment(activeRoleCode.value, row.assignment_id)
    await loadAssignments(assignmentPage.value)
    await loadRoleDetail(activeRoleCode.value)
    const version =
      res.policy_version && res.policy_version > 0
        ? res.policy_version
        : await refreshPolicyVersion()
    const versionText = version > 0 ? `v${version}` : '以最新 /auth/me 为准'
    const totalText = assignmentError.value
      ? '列表刷新失败，请点「刷新」确认人数'
      : `当前已分配 ${assignmentTotal.value} 人`
    ElMessage.success(
      `${res.already_closed ? '该分配此前已闭合（幂等成功）' : '已回收'}：${totalText}。策略版本已变更为 ${versionText}；请到「AI 沙箱试算」试一次判定。`
    )
  } catch (e) {
    ElMessage.error(errorText(e, '回收失败'))
  }
}

const grantedCount = computed(
  () => (binding.value?.permissions ?? []).filter((p) => p.granted).length
)

/**
 * 「已分配人员」角标：取 ASSIGNMENT 过滤后的分页 total，和岗位页签各算各的。
 * 加载前显示“—”，不能用角色详情里的全量 assignment_count（那会把 POSITION 算进来）。
 */
const assignmentCountText = computed(() =>
  assignmentLoading.value ? '—' : String(assignmentTotal.value)
)

/** 「能做什么」页签的搜索 + 已授/未授筛选 */
type PermissionFilter = 'all' | 'granted' | 'ungranted'
const permissionKeyword = ref('')
const permissionFilter = ref<PermissionFilter>('all')

const filteredPermissions = computed(() => {
  const keyword = permissionKeyword.value.trim().toLowerCase()
  return (binding.value?.permissions ?? []).filter((p) => {
    if (permissionFilter.value === 'granted' && !isGranted(p.permission_code)) return false
    if (permissionFilter.value === 'ungranted' && isGranted(p.permission_code)) return false
    if (!keyword) return true
    const code = p.permission_code.toLowerCase()
    const name = (p.permission_name ?? '').toLowerCase()
    return code.includes(keyword) || name.includes(keyword)
  })
})

/** 「权限概览」列表默认 20 条/页；权限点通常上百条，不分页会拖成长页 */
const permissionPageSize = ref(20)
const permissionPage = ref(1)
const pagedPermissions = computed(() => {
  const start = (permissionPage.value - 1) * permissionPageSize.value
  return filteredPermissions.value.slice(start, start + permissionPageSize.value)
})

function onPermissionPageSizeChange(size: number): void {
  permissionPageSize.value = size
  permissionPage.value = 1
}
watch([permissionKeyword, permissionFilter, () => binding.value?.role_code], () => {
  permissionPage.value = 1
})

async function loadRoleDetail(roleCode: string): Promise<void> {
  if (!roleCode) {
    roleDetail.value = null
    return
  }
  roleDetailLoading.value = true
  try {
    roleDetail.value = await getRoleDetail(roleCode)
  } catch {
    // 详情只影响角标人数，失败时保留“—”而不是清空整个页面
    roleDetail.value = null
  } finally {
    roleDetailLoading.value = false
  }
}
const orphanedPolicies = computed(() =>
  (binding.value?.scope_policies ?? []).filter((p) => p.orphaned)
)
const hasOrphaned = computed(() => orphanedPolicies.value.length > 0)

const canEdit = computed(() => !tm.readOnly && auth.can(PERMISSIONS.ROLE_UPDATE))

/** 原始已授予集合（来自后端） */
const originalGranted = computed(
  () => new Set((binding.value?.permissions ?? []).filter((p) => p.granted).map((p) => p.permission_code))
)

const dirty = computed(() => {
  if (!binding.value) return false
  const orig = originalGranted.value
  if (orig.size !== draft.value.size) return true
  for (const code of draft.value) {
    if (!orig.has(code)) return true
  }
  return false
})

function isGranted(code: string): boolean {
  return draft.value.has(code)
}

function toggle(code: string): void {
  if (!canEdit.value) return
  const next = new Set(draft.value)
  if (next.has(code)) next.delete(code)
  else next.add(code)
  draft.value = next
}

/**
 * 点击「保存配置」：先打开 A6 影响预览弹窗，确认前不写任何数据。
 * 这是 A6 弹窗的唯一触发点。
 */
function openImpactDialog(): void {
  if (saving.value || !canEdit.value || hasOrphaned.value || !dirty.value || !activeRoleCode.value) {
    return
  }
  impactVisible.value = true
  void loadImpact(activeRoleCode.value)
}

/** 拉取影响面；用序号丢弃关闭弹窗后才返回的旧响应 */
async function loadImpact(roleCode: string): Promise<void> {
  const seq = ++impactRequestSeq
  impactLoading.value = true
  impactError.value = null
  impact.value = null
  try {
    const result = await getRoleImpact(roleCode)
    if (seq === impactRequestSeq) impact.value = result
  } catch (e) {
    if (seq === impactRequestSeq) impactError.value = (e as Error).message || '影响预览加载失败'
  } finally {
    if (seq === impactRequestSeq) impactLoading.value = false
  }
}

function retryImpact(): void {
  if (activeRoleCode.value) void loadImpact(activeRoleCode.value)
}

/** 关窗清理：取消保存，不产生写请求 */
function onImpactClosed(): void {
  impactRequestSeq++
  impactVisible.value = false
  impactLoading.value = false
  impact.value = null
  impactError.value = null
}

/** 影响指标：后端可能返回 null（快照缺失），必须显示“未提供”而不是 0 */
function impactValue(v: number | null | undefined): string {
  return v === null || v === undefined ? '未提供' : String(v)
}

/** 确认后才真正保存：算出 diff，逐条授予 / 回收。后端每次写入都会递增 policy_version。 */
async function save(): Promise<boolean> {
  const current = binding.value
  if (!current || !dirty.value) return false
  saving.value = true
  try {
    const orig = originalGranted.value
    const toGrant = [...draft.value].filter((c) => !orig.has(c))
    const toRevoke = [...orig].filter((c) => !draft.value.has(c))

    for (const code of toGrant) {
      await grantRolePermission(current.role_code, code)
    }
    for (const code of toRevoke) {
      await revokeRolePermission(current.role_code, code)
    }

    const version = await refreshPolicyVersion()
    const versionText = version > 0 ? `v${version}` : '以最新 /auth/me 为准'
    ElMessage.success(
      `已保存：授予 ${toGrant.length} 项，回收 ${toRevoke.length} 项。策略版本已变更为 ${versionText}；请到「AI 沙箱试算」试一次判定。`
    )
    await load()
    return true
  } catch (e) {
    ElMessage.error((e as Error).message)
    return false
  } finally {
    saving.value = false
  }
}

/** 弹窗确认：保存成功才关闭；失败保留弹窗，用户可重试或取消 */
async function confirmSave(): Promise<void> {
  if (saving.value) return
  const ok = await save()
  if (ok) impactVisible.value = false
}

const saveReason = computed(() => {
  if (tm.readOnly) return '历史时点只读，请先回到今天'
  if (hasOrphaned.value) return '存在 ORPHANED 策略，必须先重新指定指向节点'
  if (!auth.can(PERMISSIONS.ROLE_UPDATE)) return `缺少权限 ${PERMISSIONS.ROLE_UPDATE}`
  if (!binding.value) return '尚未加载角色权限'
  if (!dirty.value) return '没有改动'
  return '保存改动（授予/回收会即时递增策略版本）'
})

async function load(): Promise<void> {
  if (!activeRoleCode.value) return
  loading.value = true
  error.value = null
  permissionKeyword.value = ''
  permissionFilter.value = 'all'
  roleDetail.value = null
  try {
    // 后端路径参数按 role_code 实现；契约字段名仍为 {id}
    binding.value = await getRolePermission(activeRoleCode.value)
    // 载入后把草稿重置为后端真值：避免切换角色时把上一个角色的勾选带过来
    draft.value = new Set(originalGranted.value)
    // 角标人数来自角色详情；与权限配置并行加载，失败不阻断主面板
    void loadRoleDetail(activeRoleCode.value)
    // 两个页签角标各取自己的过滤后 total：角色切换时两个列表都拉一次，
    // 不拿角色详情的全量 assignment_count 充当「已分配人员」角标（会混入 POSITION）。
    assignmentPage.value = 1
    positionAssignmentsPage.value = 1
    void loadAssignments(1)
    void loadPositionAssignments(1)
  } catch (e) {
    error.value = rolePermissionError(e)
  } finally {
    loading.value = false
  }
}

/**
 * 拉取角色列表并自动选中：优先 selectedCode（新建/复制后选中新角色），
 * 否则保留当前选中角色，最后回退到第一条。
 */
async function loadRoles(selectedCode?: string): Promise<void> {
  rolesLoading.value = true
  rolesError.value = ''
  try {
    const res = await getRoles({ page: 1, size: 100 })
    roles.value = res.items ?? []
    rolesTotal.value = Number(res.total) || 0

    const wanted = selectedCode || activeRoleCode.value
    const next =
      roles.value.find((r) => r.role_code === wanted) ??
      roles.value.find((r) => r.role_code === activeRoleCode.value) ??
      roles.value[0]

    if (next) {
      activeRoleCode.value = next.role_code
      await load()
    } else {
      activeRoleCode.value = ''
      binding.value = null
      roleDetail.value = null
      draft.value = new Set()
      assignmentItems.value = []
      assignmentTotal.value = 0
    }
  } catch (e) {
    roles.value = []
    rolesTotal.value = 0
    rolesError.value = errorText(e, '角色列表加载失败')
  } finally {
    rolesLoading.value = false
  }
}

function selectRole(code: string): void {
  if (code === activeRoleCode.value) return
  activeRoleCode.value = code
  assignmentPage.value = 1
  assignmentItems.value = []
  assignmentTotal.value = 0
  void load()
}

function scopeLabel(scopeType: string): string {
  // 字典项优先；未配置时回落到改造前的中文映射
  return ui.dictLabel(
    'role',
    'role_scope_type',
    scopeType,
    ROLE_SCOPE_LABEL[scopeType as RoleScopeType] || scopeType
  )
}

/** 数据范围类型的展示文案：同样来自后端字典，缺省回落内置映射 */
function dataScopeLabel(scopeType: ScopeRuleType): string {
  return ui.dictLabel('role', 'data_scope', scopeType, DATA_SCOPE_LABEL[scopeType] || scopeType)
}

/**
 * 统一失败文案：**不再把所有失败都说成"网络异常"**。
 *
 * formatErrorDetail 会把「HTTP 状态码 / 业务错误码 / trace_id」一并带出来，
 * 例如：`服务内部错误（HTTP 500，错误码 TS-COM-1001，trace_id=abc）`。
 * 用户据此能判断是网络、是参数、还是平台缺陷，也能把 trace_id 直接报给运维。
 */
function errorText(e: unknown, fallback: string): string {
  return formatErrorDetail(e, fallback)
}

/**
 * 角色权限/范围加载失败：必须与「空策略」区分开，展示 HTTP 状态码、错误码与 trace_id。
 * 空 = 该角色确实没有策略（fail-closed）；失败 = 请求没拿到数据，不能显示成空态。
 */
function rolePermissionError(e: unknown): string {
  return formatErrorDetail(e, '权限加载失败')
}

/**
 * 新建 / 复制的写入错误：409 一律内联提示，文案必须带冲突编码。
 * 后端 data.existing_code 是权威来源；缺失时回退到表单里填的编码。
 */
function roleWriteError(e: unknown, fallbackCode: string): string {
  const httpStatus = (e as { httpStatus?: number }).httpStatus
  if (httpStatus === 409) {
    const data = (e as { data?: { existing_code?: unknown } }).data
    const existing = typeof data?.existing_code === 'string' ? data.existing_code : ''
    const conflictCode = (existing || fallbackCode).trim()
    return `角色编码「${conflictCode}」已存在，请换一个编码`
  }
  return errorText(e, '操作失败')
}

function codeErrorOf(raw: string): string {
  const code = raw.trim()
  if (!code) return '角色编码必填'
  if (code.length > ROLE_CODE_MAX) return `角色编码不超过 ${ROLE_CODE_MAX} 个字符`
  if (!ROLE_CODE_PATTERN.test(code)) return '需大写字母开头，仅含大写字母、数字、下划线'
  return ''
}

function nameErrorOf(raw: string): string {
  const name = raw.trim()
  if (!name) return '角色名称必填'
  if (name.length > ROLE_NAME_MAX) return `角色名称不超过 ${ROLE_NAME_MAX} 个字符`
  return ''
}

// ---------------------------------------------------------------- 新建角色
const SCOPE_OPTIONS: Array<{ value: RoleScopeType; label: string }> = [
  { value: 'GLOBAL', label: 'GLOBAL · 全局' },
  { value: 'ORG', label: 'ORG · 组织' },
  { value: 'VIRTUAL_ORG', label: 'VIRTUAL_ORG · 虚拟组织' }
]

/** 范围类型字典由后端配置包提供；未配置时回落到出厂项（缺省视觉与改造前一致） */
const scopeOptions = computed(() => {
  const dict = ui.dict('role', 'role_scope_type')
  return dict.length > 0
    ? dict.map((item) => ({ value: item.value as RoleScopeType, label: item.label }))
    : SCOPE_OPTIONS
})

const createVisible = ref(false)
const creating = ref(false)
const createAttempted = ref(false)
const createError = ref('')
const createForm = reactive<{ role_code: string; role_name: string; scope_type: RoleScopeType }>({
  role_code: '',
  role_name: '',
  scope_type: 'ORG'
})

const createCodeError = computed(() => codeErrorOf(createForm.role_code))
const createNameError = computed(() => nameErrorOf(createForm.role_name))
const canCreate = computed(() => !tm.readOnly && auth.can(PERMISSIONS.ROLE_UPDATE))
const createDeniedReason = computed(() => {
  if (tm.readOnly) return '历史时点只读，请先回到今天（不能新建角色）'
  if (!auth.can(PERMISSIONS.ROLE_UPDATE)) return `缺少权限 ${PERMISSIONS.ROLE_UPDATE}`
  return ''
})

function openCreate(): void {
  if (!canCreate.value) return
  createForm.role_code = ''
  createForm.role_name = ''
  createForm.scope_type = 'ORG'
  createAttempted.value = false
  createError.value = ''
  createVisible.value = true
}

async function submitCreate(): Promise<void> {
  createAttempted.value = true
  createError.value = ''
  const firstError = createCodeError.value || createNameError.value
  if (firstError) {
    createError.value = firstError
    return
  }
  creating.value = true
  try {
    const res = await createRole({
      role_code: createForm.role_code.trim(),
      role_name: createForm.role_name.trim(),
      scope_type: createForm.scope_type
    })
    createVisible.value = false
    ElMessage.success(`角色 ${res.role_code} 已创建`)
    await loadRoles(res.role_code)
  } catch (e) {
    createError.value = roleWriteError(e, createForm.role_code)
  } finally {
    creating.value = false
  }
}

// ---------------------------------------------------------------- 复制角色
const duplicateVisible = ref(false)
const duplicating = ref(false)
const duplicateAttempted = ref(false)
const duplicateError = ref('')
const duplicateSource = ref<RoleSummary | null>(null)
const duplicateForm = reactive<{ role_code: string; role_name: string }>({
  role_code: '',
  role_name: ''
})

const duplicateCodeError = computed(() => {
  const base = codeErrorOf(duplicateForm.role_code)
  if (base) return base
  if (duplicateSource.value && duplicateForm.role_code.trim() === duplicateSource.value.role_code) {
    return '新角色编码不能与源角色编码相同'
  }
  return ''
})
const duplicateNameError = computed(() => nameErrorOf(duplicateForm.role_name))

function nextCopyCode(sourceCode: string): string {
  const base = `${sourceCode}_COPY`
  if (!roles.value.some((r) => r.role_code === base)) return base
  for (let i = 2; i < 100; i++) {
    const candidate = `${base}${i}`
    if (!roles.value.some((r) => r.role_code === candidate)) return candidate
  }
  return base
}

function openDuplicate(row: RoleSummary): void {
  if (!canCreate.value) return
  duplicateSource.value = row
  duplicateForm.role_code = nextCopyCode(row.role_code)
  duplicateForm.role_name = `${row.role_name} 副本`.slice(0, ROLE_NAME_MAX)
  duplicateAttempted.value = false
  duplicateError.value = ''
  duplicateVisible.value = true
}

async function submitDuplicate(): Promise<void> {
  duplicateAttempted.value = true
  duplicateError.value = ''
  const source = duplicateSource.value
  if (!source) return
  const firstError = duplicateCodeError.value || duplicateNameError.value
  if (firstError) {
    duplicateError.value = firstError
    return
  }
  duplicating.value = true
  try {
    const res = await duplicateRole(source.role_code, {
      role_code: duplicateForm.role_code.trim(),
      role_name: duplicateForm.role_name.trim()
    })
    duplicateVisible.value = false
    ElMessage.success(
      `已复制 ${res.source_role_code} → ${res.role_code}（权限 ${res.permission_count}、范围策略 ${res.scope_policy_count}）`
    )
    await loadRoles(res.role_code)
  } catch (e) {
    duplicateError.value = roleWriteError(e, duplicateForm.role_code)
  } finally {
    duplicating.value = false
  }
}

function policyTarget(p: ScopePolicy): string {
  if (p.scope_rule_type === 'COLLECTION') {
    // 集合策略只存 collection_id；实际生效版本由判定时的 current_version 决定
    const collectionId = p.rule_value?.collection_id
    return typeof collectionId === 'string' && collectionId
      ? `集合 ${collectionId}（按当前版本解析）`
      : '集合（未指定 collection_id，判定会按拒绝处理）'
  }
  if (p.scope_rule_type !== 'ORG_TREE') return '—'
  const v = p.rule_value?.org_unit_id
  return typeof v === 'string' ? v : '未指定'
}

onMounted(() => {
  void loadRoles()
})

/**
 * 时点落定后重拉"已分配人员/岗位"：这两个页签现在支持 as_of，
 * 角色定义与权限配置仍为当前状态（见页头说明 + 页签内徽章）。
 */
watch(
  () => tm.contextKey,
  () => {
    if (!activeRoleCode.value) return
    if (activeTab.value === 'assignments') void loadAssignments(1)
    if (activeTab.value === 'positions') void loadPositionAssignments(1)
  }
)
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">角色与权限</h1>
        <div class="page__desc">
          角色决定“能做什么”，数据范围决定“能看哪些部门/人员”
          <span class="page__desc-sep">·</span>
          <span v-if="tm.readOnly" class="time-point--history">
            「已分配人员/岗位」按<strong>{{ tm.committedAsOf }} 时点</strong>回溯；
            角色定义与权限配置为<strong>当前状态，不受时光机影响</strong>（本页只读）
          </span>
          <span v-else>{{ tm.committedAsOf }} 时点（实时）</span>
          <span v-if="tm.readOnly" class="readonly-tag">只读</span>
        </div>
      </div>
      <div class="page__actions">
        <el-tooltip :content="createDeniedReason" placement="bottom" :disabled="!createDeniedReason">
          <span>
            <el-button size="small" :disabled="!canCreate" @click="openCreate">新建角色</el-button>
          </span>
        </el-tooltip>
        <el-tooltip :content="saveReason" placement="bottom">
          <span>
            <el-button
              size="small"
              type="primary"
              :disabled="!canEdit || hasOrphaned || !dirty"
              :loading="saving"
              @click="openImpactDialog"
            >
              保存配置
            </el-button>
          </span>
        </el-tooltip>

        <!-- v1.5 P3 命名插槽：list.actions（扩展只能在操作区追加按钮） -->
        <ExtensionSlot name="list.actions" page="role" :slot-props="listActionProps" />
      </div>
    </div>

    <PageIntro>
      <template #problem>
        把“能做什么”和“能看哪些数据”配置到角色上，再把角色分配给人。
      </template>
      <template #concept>
        左边选角色：“能做什么”管功能，“能看哪些数据”管范围；两者分开判断，缺一不可。
      </template>
      <template #caution>
        没有数据范围规则不等于全量可见；指向已撤销组织的规则会标红并阻止保存。角色不分配给人不会生效；
        分配/回收会递增策略版本，但物化/快照有延迟，以「AI 沙箱试算」实测为准。
      </template>
    </PageIntro>

    <div class="page__body rolepage">
      <div class="card rolelist">
        <div class="rolelist__title">角色列表</div>

        <div v-if="rolesLoading" class="skeleton-list">
          <div v-for="i in 4" :key="i" class="skeleton-row skeleton-shimmer" />
        </div>

        <div v-else-if="rolesError" class="state-block state-block--error">
          <div class="state-block__title">角色列表加载失败</div>
          <div class="state-block__desc">{{ rolesError }}</div>
          <el-button size="small" @click="loadRoles()">重试</el-button>
        </div>

        <EmptyState
          v-else-if="roles.length === 0"
          title="还没有角色"
          reason="租户内还没有定义角色。"
          next="点右上角「新建角色」。新建角色不会自动授权，创建后还要勾选“能做什么”和“能看哪些数据”。"
        />

        <ul v-else class="rolelist__items">
          <li
            v-for="r in roles"
            :key="r.role_code"
            class="rolelist__item"
            :class="{ 'is-active': r.role_code === activeRoleCode }"
            @click="selectRole(r.role_code)"
          >
            <div class="rolelist__main">
              <span>{{ roleDisplayName(r) }}</span>
              <small v-if="ui.columnVisible('role', 'role_code')">{{ r.role_code }}</small>
            </div>
            <div class="rolelist__meta">
              <!-- v1.5 P3：列显隐由后端配置决定；field.renderer 插槽可替换单元格 -->
              <span v-if="ui.columnVisible('role', 'scope_type')" class="rolelist__scope">
                <component v-if="scopeRenderer" :is="scopeRenderer" :value="r.scope_type" :row="r" />
                <template v-else>{{ scopeLabel(r.scope_type) }}</template>
              </span>
              <span
                v-if="ui.columnVisible('role', 'is_active') && !r.is_active"
                class="badge badge--gray"
              >
                已停用
              </span>
              <el-button
                link
                type="primary"
                size="small"
                :disabled="!canCreate"
                @click.stop="openDuplicate(r)"
              >
                复制
              </el-button>
            </div>
          </li>
        </ul>
        <div class="rolelist__note">
          共 {{ rolesTotal }} 个角色；复制会带上源角色当前生效的权限与范围策略，不复制分配关系。
        </div>
      </div>

      <div class="card rolepanel">
        <div class="tabs">
          <button
            class="tabs__item"
            :class="{ 'is-active': activeTab === 'function' }"
            @click="selectTab('function')"
          >
            能做什么
          </button>
          <button
            class="tabs__item"
            :class="{ 'is-active': activeTab === 'data' }"
            @click="selectTab('data')"
          >
            能看哪些数据
            <span v-if="hasOrphaned" class="tabs__warn">{{ orphanedPolicies.length }}</span>
          </button>
          <button
            class="tabs__item"
            :class="{ 'is-active': activeTab === 'assignments' }"
            @click="selectTab('assignments')"
          >
            已分配人员
            <span class="tabs__count" :title="roleDetailLoading ? '正在加载角色详情' : ''">
              {{ assignmentCountText }}
            </span>
          </button>
          <button
            class="tabs__item"
            :class="{ 'is-active': activeTab === 'positions' }"
            @click="selectTab('positions')"
          >
            已分配岗位
            <span class="tabs__count" title="仅 POSITION 载体">
              {{ positionAssignmentsTotal }}
            </span>
          </button>

          <!-- v1.5 P3 命名插槽：detail.tabs（平台渲染页签按钮，扩展只提供标题与内容） -->
          <button
            v-for="tab in extensionTabs"
            :key="tab.id"
            class="tabs__item"
            :class="{ 'is-active': activeTab === tab.id }"
            :data-extension-tab="tab.id"
            @click="selectTab(tab.id)"
          >
            {{ tab.label }}
          </button>

          <span class="tabs__spacer" />
          <span v-if="binding" class="tabs__role">{{ activeRoleDisplay }}</span>
        </div>
        <TimeScopeNotice v-if="activeTab === 'function' || activeTab === 'data'" />

        <div v-if="loading" class="panel">
          <div class="skeleton-list">
            <div v-for="i in 5" :key="i" class="skeleton-row skeleton-shimmer" />
          </div>
        </div>

        <div v-else-if="error" class="state-block state-block--error">
          <div class="state-block__title">权限加载失败（不是“没有策略”）</div>
          <div class="state-block__desc">{{ error }}</div>
          <el-button size="small" @click="load">重试</el-button>
        </div>

        <template v-else-if="binding">
          <!-- 能做什么 -->
          <div v-if="activeTab === 'function'" class="panel">
            <div class="tab-intro">
              「能做什么」是功能权限（RBAC）：只决定页面/按钮能不能点，不决定能看到哪些数据行。
            </div>
            <div class="panel__head panel__head--stack">
              <div class="panel__head-line">
                <span>已授 {{ grantedCount }} / 共 {{ binding.permissions.length }}</span>
                <span class="panel__hint">能做什么只决定"能不能点"，不决定"能看哪些行"</span>
              </div>
              <div class="permission-toolbar">
                <el-input
                  v-model="permissionKeyword"
                  size="small"
                  clearable
                  placeholder="按权限编码/名称搜索"
                  style="width: 260px"
                />
                <el-radio-group v-model="permissionFilter" size="small">
                  <el-radio-button label="all">全部</el-radio-button>
                  <el-radio-button label="granted">已授</el-radio-button>
                  <el-radio-button label="ungranted">未授</el-radio-button>
                </el-radio-group>
                <span class="panel__hint">筛选后 {{ filteredPermissions.length }} 项</span>
              </div>
            </div>
            <table class="mini-table">
              <thead>
                <tr><th>权限项</th><th style="width: 90px">是否授予</th></tr>
              </thead>
              <tbody>
                <tr v-for="p in pagedPermissions" :key="p.permission_code">
                  <td>
                    <code>{{ p.permission_code }}</code>
                    <div v-if="p.permission_name" class="permission-name">
                      {{ p.permission_name }}
                    </div>
                  </td>
                  <td>
                    <span v-if="!canEdit" class="badge" :class="isGranted(p.permission_code) ? 'badge--green' : 'badge--gray'">
                      {{ isGranted(p.permission_code) ? '已授予' : '未授予' }}
                    </span>
                    <el-checkbox
                      v-else
                      :model-value="isGranted(p.permission_code)"
                      @change="() => toggle(p.permission_code)"
                    >
                      {{ isGranted(p.permission_code) ? '已授予' : '未授予' }}
                    </el-checkbox>
                  </td>
                </tr>
                <tr v-if="!binding.permissions.length">
                  <td colspan="2" class="mini-table__empty">该角色没有能做什么</td>
                </tr>
                <tr v-else-if="!filteredPermissions.length">
                  <td colspan="2" class="mini-table__empty">没有匹配的权限项</td>
                </tr>
              </tbody>
            </table>

            <PagerBar
              v-model:page="permissionPage"
              :total="filteredPermissions.length"
              :size="permissionPageSize"
              @update:size="onPermissionPageSizeChange"
            />
          </div>

          <!-- 能看哪些数据 -->
          <div v-else-if="activeTab === 'data'" class="panel">
            <div class="tab-intro">
              「能看哪些数据」是数据范围（ABAC）：控制可访问的部门/人员范围；没有策略等于看不到任何行（fail-closed），不是全量可见。
            </div>
            <div class="panel__head">
              <span>能看哪些部门/人员</span>
              <span class="panel__hint">
                多视图并集解析；指向已撤销节点的规则会被标记并阻断相关变更
              </span>
            </div>

            <el-alert
              v-if="hasOrphaned"
              type="error"
              :closable="false"
              show-icon
              :title="`有 ${orphanedPolicies.length} 条策略指向已撤销节点，保存已被阻止`"
              description="必须先把这些策略重新指向有效节点或停用，否则会留下「幽灵权限」。"
            />

            <div class="scope-list">
              <div
                v-for="p in binding.scope_policies"
                :key="p.policy_id"
                class="scope-card"
                :class="{ 'is-orphaned': p.orphaned }"
              >
                <div class="scope-card__head">
                  <span class="scope-card__type">{{ dataScopeLabel(p.scope_rule_type) }}</span>
                  <code class="scope-card__code">{{ p.scope_rule_type }}</code>
                  <span v-if="p.orphaned" class="badge badge--red">规则失效</span>
                  <span v-else class="badge" :class="p.status === 'ACTIVE' ? 'badge--green' : 'badge--gray'">
                    {{ p.status }}
                  </span>
                  <span class="scope-card__spacer" />
                  <span class="scope-card__id">{{ p.policy_id }}</span>
                </div>
                <div class="scope-card__grid">
                  <div><span>视图</span><b>{{ p.view_code || '全部' }}</b></div>
                  <div><span>作用动作</span><b>{{ p.permission_code || '整个角色' }}</b></div>
                  <div><span>指向节点</span><b>{{ policyTarget(p) }}</b></div>
                </div>
                <div v-if="p.orphaned" class="scope-card__warn">
                  指向节点已撤销：该策略当前不会命中任何数据，属于"静默失效"，必须人工处理
                </div>
              </div>

              <div v-if="!binding.scope_policies.length" class="state-block state-block--empty">
                <div class="state-block__title">该角色还未配置数据范围策略</div>
                <div class="state-block__desc">
                  按 fail-closed，持有该角色的人<b>看不到任何行</b>（不是“全部可见”）。
                  请到「角色权限 → 能看哪些数据」新增范围策略。
                </div>
              </div>
            </div>

            <div class="scope-hint">
              <strong>数据范围说明：</strong>
              行级过滤规则为空只表示“不需要行级过滤”，<b>不等于</b>“不限制可见范围”；
              “全量可见”必须由后端显式声明。
            </div>
          </div>

          <!-- 角色 → 人：分配 / 回收 -->
          <div v-else-if="activeTab === 'assignments'" class="panel">
            <div class="tab-intro">
              「已分配人员」是角色落到具体任职上的授权关系；角色不分配给人不会生效，回收后该授权立即失效但历史可查。
            </div>
            <div class="panel__head">
              <span>已分配 {{ assignmentTotal }} 人</span>
              <span class="panel__hint">
                分配对象是具体任职，不是“岗位模板”
              </span>
            </div>

            <el-alert
              class="assignment-alert"
              type="info"
              :closable="false"
              show-icon
              title="分配/回收是授权关系变更，不承诺立即同步到所有业务系统"
              description="后端每次写入都会递增 policy_version，但下游 SDK/快照与物化有延迟。请到「AI 沙箱试算」用该角色试一次判定。"
            />

            <div class="assignment-toolbar">
              <el-tooltip
                :content="canEdit ? '' : '历史时点只读，请先回到今天；或缺少 role:update 权限'"
                placement="bottom"
                :disabled="canEdit"
              >
                <span>
                  <el-button size="small" type="primary" :disabled="!canEdit" @click="openAssign">
                    分配人员
                  </el-button>
                </span>
              </el-tooltip>
              <el-switch
                v-model="assignmentIncludeHistory"
                size="small"
                active-text="含已回收"
                @change="onIncludeHistoryChange"
              />
              <el-button
                size="small"
                :loading="assignmentLoading"
                @click="loadAssignments(assignmentPage)"
              >
                刷新
              </el-button>
              <router-link class="assignment-verify-link" to="/sandbox">
                去「AI 沙箱试算」试一次判定
              </router-link>
            </div>

            <div v-if="assignmentLoading" class="skeleton-list">
              <div v-for="i in 3" :key="i" class="skeleton-row skeleton-shimmer" />
            </div>

            <div v-else-if="assignmentError" class="state-block state-block--error">
              <div class="state-block__title">已分配人员加载失败</div>
              <div class="state-block__desc">{{ assignmentError }}</div>
              <el-button size="small" @click="loadAssignments(assignmentPage)">重试</el-button>
            </div>

            <template v-else-if="assignmentItems.length">
              <table class="mini-table assignment-table">
                <thead>
                  <tr>
                    <th>人员</th>
                    <th>任职（岗位）</th>
                    <th>所属组织</th>
                    <th style="width: 150px">生效时间</th>
                    <th style="width: 90px">状态</th>
                    <th style="width: 70px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in assignmentItems" :key="row.assignment_id">
                    <td>
                      <div class="assignment-person">{{ assignmentPerson(row) }}</div>
                      <div class="assignment-sub">
                        {{ row.party_id || row.carrier_id }}
                      </div>
                    </td>
                    <td>
                      <div>{{ assignmentPosition(row) }}</div>
                      <div class="assignment-sub">
                        {{ row.carrier_type }}:{{ row.carrier_id }}
                      </div>
                    </td>
                    <td>{{ assignmentOrg(row) }}</td>
                    <td>{{ formatDate(row.effective_from) }}</td>
                    <td>
                      <span class="badge" :class="assignmentStatusClass(row.status)">
                        {{ assignmentStatusLabel(row.status) }}
                      </span>
                    </td>
                    <td>
                      <el-tooltip
                        :content="
                          canRevokeAssignment(row)
                            ? ''
                            : canEdit
                              ? '仅当前生效的分配可回收'
                              : '历史时点只读，请先回到今天；或缺少 role:update 权限'
                        "
                        placement="top"
                        :disabled="canRevokeAssignment(row)"
                      >
                        <span>
                          <el-button
                            link
                            type="danger"
                            size="small"
                            :disabled="!canRevokeAssignment(row)"
                            @click="onRevokeAssignment(row)"
                          >
                            回收
                          </el-button>
                        </span>
                      </el-tooltip>
                    </td>
                  </tr>
                </tbody>
              </table>

              <PagerBar
                :page="assignmentPage"
                :total="assignmentTotal"
                :size="assignmentPageSize"
                @update:page="onAssignmentPageChange"
                @update:size="onAssignmentPageSizeChange"
              />
            </template>

            <EmptyState
              v-else
              title="该角色还没有分配给任何人——角色不分配给人不会生效"
              reason="角色只配置了“能做什么/能看哪些数据”，但还没有落到具体任职上；不分配就不会参与判定。"
              next="点「分配人员」选择人员和其任职，提交后策略版本会递增；再到「AI 沙箱试算」验证一次判定。"
            >
              <el-button
                size="small"
                type="primary"
                :disabled="!canEdit"
                @click="openAssign"
              >
                分配人员
              </el-button>
            </EmptyState>
          </div>

          <div v-else-if="activeTab === 'positions'" class="panel">
            <div class="tab-intro">
              「已分配岗位」是角色落到岗位上的授权关系：给岗位配一次，任何担任该岗位的人自动获得；
              换人不需要重配。岗位只是载体，不携带数据范围、也不提供穿透（ADR-019）。
            </div>
            <div class="panel__head">
              <span>已分配 {{ positionAssignmentsTotal }} 个岗位</span>
              <span class="panel__hint">carrier_type = POSITION · carrier_id = position_id</span>
            </div>

            <el-alert
              class="assignment-alert"
              type="info"
              :closable="false"
              show-icon
              title="岗位授权立即影响该岗位的现任者"
              description="保存/回收都会递增 policy_version；判定每次实时读 role_assignment。原任职者调岗后因不再在岗而自动失去，新人接任后自动获得。"
            />

            <div class="assignment-toolbar">
              <el-tooltip
                :content="canEdit ? '' : '历史时点只读，请先回到今天；或缺少 role:update 权限'"
                placement="bottom"
                :disabled="canEdit"
              >
                <span>
                  <el-button
                    size="small"
                    type="primary"
                    :disabled="!canEdit"
                    @click="openPositionAssign"
                  >
                    分配岗位
                  </el-button>
                </span>
              </el-tooltip>
              <el-switch
                v-model="positionIncludeHistory"
                size="small"
                active-text="含已回收"
                @change="onPositionIncludeHistoryChange"
              />
              <el-button
                size="small"
                :loading="positionAssignmentsLoading"
                @click="loadPositionAssignments(positionAssignmentsPage)"
              >
                刷新
              </el-button>
              <router-link class="assignment-verify-link" to="/sandbox">
                去「AI 沙箱试算」试一次判定
              </router-link>
            </div>

            <div v-if="positionAssignmentsLoading" class="skeleton-list">
              <div v-for="i in 3" :key="i" class="skeleton-row skeleton-shimmer" />
            </div>

            <div v-else-if="positionAssignmentsError" class="state-block state-block--error">
              <div class="state-block__title">已分配岗位加载失败</div>
              <div class="state-block__desc">{{ positionAssignmentsError }}</div>
              <el-button size="small" @click="loadPositionAssignments(positionAssignmentsPage)">
                重试
              </el-button>
            </div>

            <template v-else-if="positionAssignments.length">
              <table class="mini-table assignment-table">
                <thead>
                  <tr>
                    <th>岗位编码</th>
                    <th>岗位名</th>
                    <th>所属组织</th>
                    <th style="width: 150px">生效时间</th>
                    <th style="width: 90px">状态</th>
                    <th style="width: 70px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in positionAssignments" :key="row.assignment_id">
                    <td><code>{{ positionAssignmentCode(row) }}</code></td>
                    <td>
                      <div class="assignment-person">{{ positionAssignmentLabel(row) }}</div>
                      <div class="assignment-sub">position_id: {{ row.carrier_id }}</div>
                      <div class="position-impact-line">{{ positionImpactSummary(row) }}</div>
                    </td>
                    <td>{{ positionAssignmentOrg(row) }}</td>
                    <td>{{ formatDate(row.effective_from) }}</td>
                    <td>
                      <span class="badge" :class="assignmentStatusClass(row.status)">
                        {{ assignmentStatusLabel(row.status) }}
                      </span>
                    </td>
                    <td>
                      <el-button
                        link
                        type="danger"
                        size="small"
                        :disabled="!canRevokeAssignment(row)"
                        @click="onRevokePositionAssignment(row)"
                      >
                        回收
                      </el-button>
                    </td>
                  </tr>
                </tbody>
              </table>

              <PagerBar
                :page="positionAssignmentsPage"
                :total="positionAssignmentsTotal"
                :size="positionAssignmentsPageSize"
                @update:page="onPositionAssignmentPageChange"
                @update:size="onPositionAssignmentPageSizeChange"
              />
            </template>

            <EmptyState
              v-else
              title="该角色还没有分配给任何岗位"
              reason="岗位授权不是给岗位发权限，而是给岗位配角色；不配就不会参与判定。"
              next="点「分配岗位」先选组织、再选岗位；保存后该岗位现任者即获得该角色。"
            >
              <el-button size="small" type="primary" :disabled="!canEdit" @click="openPositionAssign">
                分配岗位
              </el-button>
            </EmptyState>
          </div>

          <!-- v1.5 P3 命名插槽：detail.tabs 的扩展页签内容 -->
          <div
            v-else-if="activeExtensionTab"
            class="panel"
            :data-extension-panel="activeExtensionTab.id"
          >
            <div class="tab-intro">
              「{{ activeExtensionTab.label }}」是示例扩展贡献的页签，用于演示 ISV 二开扩展点；不属于平台内置功能，默认不加载。
            </div>
            <component
              :is="activeExtensionTab.component"
              :role-code="activeRoleCode"
              :binding="binding"
            />
          </div>
        </template>

        <EmptyState
          v-else
          title="请选择左侧角色"
          reason="左侧还没有可选角色，或当前角色权限没有加载出来。"
          next="先新建角色，或在左侧点一个角色查看它“能做什么、能看哪些数据”。"
        />
      </div>
    </div>

    <!-- 新建角色 -->
    <el-dialog
      v-model="createVisible"
      title="新建角色"
      width="520px"
      :close-on-click-modal="!creating"
      :close-on-press-escape="!creating"
      :show-close="!creating"
    >
      <el-alert
        v-if="createError"
        class="dialog__error"
        type="error"
        :closable="false"
        show-icon
        :title="createError"
      />
      <el-form label-width="96px" label-position="left">
        <el-form-item
          :label="ui.fieldLabel('role', 'role_code', '角色编码')"
          required
          :error="createAttempted ? createCodeError : ''"
        >
          <el-input
            v-model="createForm.role_code"
            :maxlength="ROLE_CODE_MAX"
            :disabled="creating"
            placeholder="如 DEPT_MANAGER"
          />
        </el-form-item>
        <el-form-item
          :label="ui.fieldLabel('role', 'role_name', '角色名称')"
          required
          :error="createAttempted ? createNameError : ''"
        >
          <el-input
            v-model="createForm.role_name"
            :maxlength="ROLE_NAME_MAX"
            :disabled="creating"
            placeholder="如 部门负责人"
          />
        </el-form-item>
        <el-form-item :label="ui.fieldLabel('role', 'scope_type', '范围类型')" required>
          <el-select v-model="createForm.scope_type" :disabled="creating" style="width: 100%">
            <el-option
              v-for="opt in scopeOptions"
              :key="opt.value"
              :label="opt.label"
              :value="opt.value"
            />
          </el-select>
        </el-form-item>
      </el-form>
      <div class="dialog__hint">
        编码规则 <code>^[A-Z][A-Z0-9_]*$</code>（大写字母开头，仅含大写字母、数字、下划线）；新建角色不自动授予权限。
      </div>
      <template #footer>
        <el-button size="small" :disabled="creating" @click="createVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="creating" @click="submitCreate">
          创建
        </el-button>
      </template>
    </el-dialog>

    <!-- 复制角色 -->
    <el-dialog
      v-model="duplicateVisible"
      title="复制角色"
      width="520px"
      :close-on-click-modal="!duplicating"
      :close-on-press-escape="!duplicating"
      :show-close="!duplicating"
    >
      <el-alert
        v-if="duplicateError"
        class="dialog__error"
        type="error"
        :closable="false"
        show-icon
        :title="duplicateError"
      />
      <p v-if="duplicateSource" class="dialog__source">
        源角色：<strong>{{ roleDisplayName(duplicateSource) }}</strong>
        <span>（{{ scopeLabel(duplicateSource.scope_type) }}）</span>
      </p>
      <el-form label-width="96px" label-position="left">
        <el-form-item
          :label="ui.fieldLabel('role', 'role_code', '新角色编码')"
          required
          :error="duplicateAttempted ? duplicateCodeError : ''"
        >
          <el-input
            v-model="duplicateForm.role_code"
            :maxlength="ROLE_CODE_MAX"
            :disabled="duplicating"
          />
        </el-form-item>
        <el-form-item
          :label="ui.fieldLabel('role', 'role_name', '新角色名称')"
          required
          :error="duplicateAttempted ? duplicateNameError : ''"
        >
          <el-input
            v-model="duplicateForm.role_name"
            :maxlength="ROLE_NAME_MAX"
            :disabled="duplicating"
          />
        </el-form-item>
      </el-form>
      <div class="dialog__hint">
        只复制源角色当前生效的权限与范围策略；历史版本与角色分配关系不会复制。
      </div>
      <template #footer>
        <el-button size="small" :disabled="duplicating" @click="duplicateVisible = false">
          取消
        </el-button>
        <el-button size="small" type="primary" :loading="duplicating" @click="submitDuplicate">
          复制
        </el-button>
      </template>
    </el-dialog>

    <!-- 角色 → 人：分配。请求体字段严格按后端 AssignRoleRequest -->
    <el-dialog
      v-model="assignVisible"
      title="分配角色给人员"
      width="580px"
      :close-on-click-modal="!assignSaving"
      :close-on-press-escape="!assignSaving"
      :show-close="!assignSaving"
    >
      <el-alert
        v-if="assignError"
        class="dialog__error"
        type="error"
        :closable="false"
        show-icon
        :title="assignError"
      />

      <el-form label-width="96px" label-position="left">
        <el-form-item label="角色">
          <span class="assignment-person">{{ activeRoleDisplay }}</span>
        </el-form-item>

        <el-form-item label="人员" required>
          <el-select
            v-model="assignForm.party_id"
            filterable
            clearable
            remote
            :remote-method="searchAssignPersons"
            :loading="assignPersonsLoading"
            :disabled="assignSaving"
            placeholder="搜索并选择人员"
            style="width: 100%"
            @change="onAssignPersonChange"
          >
            <el-option
              v-for="p in assignPersons"
              :key="p.party_id"
              :label="`${p.name}（${p.party_code}）`"
              :value="p.party_id"
              :disabled="!p.active"
            />
          </el-select>
          <div v-if="assignPersonsLoading" class="dialog__hint">人员加载中…</div>
        </el-form-item>

        <el-form-item label="任职" required>
          <el-select
            v-model="assignForm.assignment_id"
            :loading="assignPartyAssignmentsLoading"
            :disabled="assignSaving || !assignForm.party_id"
            placeholder="选择该人员的任职"
            style="width: 100%"
          >
            <el-option
              v-for="a in assignPartyAssignments"
              :key="a.assignment_id"
              :label="`${assignmentOptionLabel(a)}${isAlreadyAssigned(a.assignment_id) ? '（已分配）' : ''}`"
              :value="a.assignment_id"
              :disabled="a.status !== 'ACTIVE' || isAlreadyAssigned(a.assignment_id)"
            />
          </el-select>
          <div v-if="assignPartyAssignmentsError" class="assignment-inline-error">
            {{ assignPartyAssignmentsError }}
          </div>
          <div
            v-else-if="
              assignForm.party_id &&
              !assignPartyAssignmentsLoading &&
              assignPartyAssignments.length === 0
            "
            class="dialog__hint"
          >
            该人员没有可用任职。请先在人员管理/组织变更中建立任职，再回来分配角色。
          </div>
          <div v-else class="dialog__hint">
            这里选的是“具体任职”（assignment），不是岗位；carrier_id 就是任职 ID。
          </div>
        </el-form-item>

        <el-form-item label="生效时间" required>
          <el-date-picker
            v-model="assignForm.effective_from"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ssZ"
            placeholder="选择生效时间"
            :disabled="assignSaving"
            style="width: 100%"
          />
        </el-form-item>
      </el-form>

      <div class="dialog__hint">
        请求体：<code>carrier_type=ASSIGNMENT</code>、<code>carrier_id=任职 ID</code>、
        <code>effective_from=生效时间</code>。分配只是建立授权关系，不承诺“立即生效到所有系统”；
        写操作会递增 policy_version，物化/快照同步有延迟，提交后请到「AI 沙箱试算」验证。
      </div>

      <template #footer>
        <el-button size="small" :disabled="assignSaving" @click="assignVisible = false">
          取消
        </el-button>
        <el-button size="small" type="primary" :loading="assignSaving" @click="submitAssign">
          确认分配
        </el-button>
      </template>
    </el-dialog>

    <!-- ADR-019：把角色分配给岗位（POSITION 载体） -->
    <el-dialog
      v-model="positionAssignVisible"
      title="分配岗位"
      width="560px"
      :close-on-click-modal="!positionAssignSaving"
      :close-on-press-escape="!positionAssignSaving"
      :show-close="!positionAssignSaving"
      append-to-body
    >
      <el-alert
        v-if="positionAssignError"
        class="assign-error"
        type="error"
        :closable="false"
        show-icon
        :title="positionAssignError"
      />
      <el-form label-width="96px" label-position="left">
        <el-form-item label="所属组织" required>
          <el-select
            v-model="positionAssignForm.org_unit_id"
            filterable
            placeholder="先选组织，再选岗位"
            style="width: 100%"
            :disabled="positionAssignSaving"
            @change="onPositionOrgChange"
          >
            <el-option
              v-for="o in positionOrgOptions"
              :key="o.value"
              :label="o.label"
              :value="o.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="岗位" required>
          <el-select
            v-model="positionAssignForm.position_id"
            filterable
            :loading="positionOptionsLoading"
            :disabled="!positionAssignForm.org_unit_id || positionAssignSaving"
            :placeholder="positionAssignForm.org_unit_id ? '只显示该组织下启用中的岗位' : '请先选择组织'"
            style="width: 100%"
            @change="onPositionSelected"
          >
            <el-option
              v-for="p in positionOptions"
              :key="p.position_id"
              :label="`${p.position_name}（${p.position_code}）· 在岗 ${p.in_post_count} 人`"
              :value="p.position_id"
            />
          </el-select>
          <div v-if="positionAssignForm.org_unit_id && !positionOptionsLoading && positionOptions.length === 0" class="dialog__hint">
            该组织下没有启用中的岗位；请先到「岗位管理」新建，或换一个组织。
          </div>
          <div v-if="positionAssignImpactLoading" class="dialog__hint">正在计算影响面…</div>
          <div v-else-if="positionAssignImpactError" class="assignment-inline-error">
            影响预览加载失败：{{ positionAssignImpactError }}（无法确认影响面时不允许保存）
          </div>
          <div v-else-if="positionAssignImpact" class="position-impact-preview">
            <div class="position-impact-preview__title">保存前影响预览（只读）</div>
            <div class="position-impact-preview__grid">
              <div>
                <span>在岗 N</span>
                <b>{{ positionAssignImpact.in_post_count }}</b>
              </div>
              <div>
                <span>跨隔离单元 M</span>
                <b>{{ positionAssignImpact.cross_unit_count }}</b>
              </div>
              <div>
                <span>空岗位 K</span>
                <b>{{ positionAssignImpact.empty_post_count }}</b>
              </div>
            </div>
            <div class="position-impact-preview__hint">
              在岗 = 可能因此获得授权的人数；跨单元 = 其中仍会被隔离闸门收紧的人数；
              空岗位 = 同组织下没有岗位来源的人数。保存前会再要求一次确认。
            </div>
          </div>
        </el-form-item>
        <el-form-item label="生效时间" required>
          <el-date-picker
            v-model="positionAssignForm.effective_from"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ss.SSSZ"
            placeholder="默认当前时间"
            style="width: 100%"
            :disabled="positionAssignSaving"
          />
        </el-form-item>
      </el-form>
      <div class="assign-request-hint">
        请求体：<code>carrier_type=POSITION</code>、<code>carrier_id=岗位 ID</code>；
        该岗位现任者会在判定时自动获得该角色，无需逐人分配。
      </div>
      <template #footer>
        <el-button size="small" :disabled="positionAssignSaving" @click="positionAssignVisible = false">
          取消
        </el-button>
        <el-button
          size="small"
          type="primary"
          :loading="positionAssignSaving"
          @click="submitPositionAssign"
        >
          确认分配
        </el-button>
      </template>
    </el-dialog>

    <!-- A6：保存前影响预览。确认才保存，取消/关闭不发任何写请求 -->
    <el-dialog
      v-model="impactVisible"
      title="保存前影响预览"
      width="520px"
      :close-on-click-modal="!saving"
      :close-on-press-escape="!saving"
      :show-close="!saving"
      @closed="onImpactClosed"
    >
      <div class="impact">
        <p class="impact__lead">
          保存后，下面这些范围会立即受角色 <code>{{ activeRoleCode }}</code> 的权限配置影响：
        </p>

        <div v-if="impactLoading" class="impact__loading">
          <el-skeleton :rows="3" animated />
        </div>

        <template v-else-if="impact">
          <div class="impact__grid">
            <div class="impact__metric">
              <div class="impact__label">影响人数</div>
              <div class="impact__value">{{ impactValue(impact.assigned_person_count) }}</div>
              <div class="impact__hint">当前持有该角色的人数</div>
            </div>
            <div class="impact__metric">
              <div class="impact__label">覆盖组织节点</div>
              <div class="impact__value">{{ impactValue(impact.scope_org_node_count) }}</div>
              <div class="impact__hint">数据范围覆盖的节点数</div>
            </div>
            <div class="impact__metric">
              <div class="impact__label">涉及权限点</div>
              <div class="impact__value">{{ impactValue(impact.permission_count) }}</div>
              <div class="impact__hint">当前有效权限数量</div>
            </div>
            <div class="impact__metric" :class="{ 'is-risk': (impact.scope_orphaned_count ?? 0) > 0 }">
              <div class="impact__label">失效范围策略</div>
              <div class="impact__value">{{ impactValue(impact.scope_orphaned_count) }}</div>
              <div class="impact__hint">指向已撤销组织的策略数</div>
            </div>
          </div>
        </template>

        <div v-if="impactError" class="impact__error">
          <el-alert
            type="warning"
            :closable="false"
            show-icon
            title="影响预览加载失败"
            :description="impactError"
          />
          <el-button class="impact__retry" size="small" @click="retryImpact">重试</el-button>
        </div>

        <div v-if="impactLimitations.length" class="impact__limitations">
          <div class="impact__limitations-title">数据口径限制</div>
          <ul>
            <li v-for="(item, i) in impactLimitations" :key="i">{{ item }}</li>
          </ul>
        </div>
      </div>

      <template #footer>
        <el-button size="small" :disabled="saving" @click="impactVisible = false">取消</el-button>
        <el-button
          size="small"
          type="primary"
          :loading="saving"
          :disabled="impactLoading"
          @click="confirmSave"
        >
          确认保存
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped lang="scss">
.rolepage {
  display: grid;
  /* 角色名列不再截断：给左栏足够的宽度，超长时换行而不是省略成 "Departme..." */
  grid-template-columns: minmax(300px, 340px) minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

.rolelist {
  padding: 12px;
}

.rolelist__title {
  font-size: 12px;
  color: #6b7280;
  margin-bottom: 10px;

  span {
    color: #9ca3af;
  }
}

.rolelist__items {
  list-style: none;
  margin: 0;
  padding: 0;
}

.rolelist__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  cursor: pointer;
  font-size: 13px;

  &:hover {
    background: #f8fafc;
  }

  &.is-active {
    background: #eff6ff;
    color: #1d4ed8;
    font-weight: 500;
  }
}

.rolelist__main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1 1 auto;

  /* 完整显示角色名与 code：允许换行，绝不 ellipsis 成 "Departme..." */
  span,
  small {
    white-space: normal;
    overflow: visible;
    text-overflow: clip;
    overflow-wrap: anywhere;
    word-break: break-word;
    line-height: 1.4;
  }

  small {
    color: #9ca3af;
    font-size: 11px;
    font-family: ui-monospace, monospace;
  }
}

.rolelist__meta {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.rolelist__scope {
  font-size: 11px;
  color: #6b7280;
  background: #f3f4f6;
  border-radius: 4px;
  padding: 1px 6px;
}

.rolelist__note {
  margin-top: 12px;
  font-size: 11px;
  color: #9ca3af;
  line-height: 1.6;
}

.rolepanel {
  min-height: 460px;
}

.tabs {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 0 16px;
  border-bottom: 1px solid #e5e7eb;
}

.tabs__item {
  padding: 12px 14px;
  background: none;
  border: none;
  border-bottom: 2px solid transparent;
  cursor: pointer;
  color: #6b7280;
  font-size: 13px;

  &.is-active {
    color: #2563eb;
    border-bottom-color: #2563eb;
    font-weight: 500;
  }
}

.tabs__warn {
  margin-left: 4px;
  font-size: 11px;
  background: #fee2e2;
  color: #991b1b;
  border-radius: 999px;
  padding: 0 5px;
}

.tabs__count {
  margin-left: 4px;
  font-size: 11px;
  background: #e0f2fe;
  color: #0369a1;
  border-radius: 999px;
  padding: 0 5px;
}

.tabs__spacer {
  flex: 1;
}

.tabs__role {
  font-size: 12px;
  color: #9ca3af;
}

.panel {
  padding: 16px;
}

.tab-intro {
  margin-bottom: 12px;
  padding: 8px 12px;
  background: #f8fafc;
  border: 1px solid #eef0f3;
  border-radius: 6px;
  font-size: 12px;
  line-height: 1.6;
  color: #4b5563;
}

.panel__head {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-bottom: 12px;
  font-size: 13px;
  color: #374151;
}

.panel__head--stack {
  flex-direction: column;
  align-items: stretch;
  gap: 8px;
}

.panel__head-line {
  display: flex;
  align-items: baseline;
  gap: 12px;
}

.permission-toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.permission-name {
  margin-top: 2px;
  font-size: 11px;
  color: #6b7280;
}

.panel__hint {
  font-size: 11px;
  color: #9ca3af;
}

.mini-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;

  th,
  td {
    padding: 8px 10px;
    border-bottom: 1px solid #f3f4f6;
    text-align: left;
  }

  th {
    color: #6b7280;
    font-weight: 500;
    background: #f9fafb;
  }

  code {
    font-family: ui-monospace, monospace;
  }
}

.mini-table__empty {
  text-align: center;
  color: #9ca3af;
  padding: 16px 0;
}

.assignment-alert {
  margin-bottom: 12px;
}

.assignment-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.assignment-verify-link {
  margin-left: auto;
  color: #2563eb;
  font-size: 12px;
  text-decoration: underline;
}

.assignment-table {
  td {
    vertical-align: top;
  }
}

.assignment-person {
  font-weight: 500;
  color: #111827;
}

.assignment-sub {
  margin-top: 2px;
  font-size: 11px;
  color: #9ca3af;
  font-family: ui-monospace, monospace;
}

.assignment-inline-error {
  margin-top: 4px;
  font-size: 12px;
  color: #b91c1c;
}

.position-impact-line {
  margin-top: 4px;
  font-size: 11px;
  color: #1d4ed8;
}

.position-impact-preview {
  margin-top: 8px;
  padding: 10px 12px;
  border: 1px solid #bfdbfe;
  border-radius: 8px;
  background: #f8fbff;
}

.position-impact-preview__title {
  font-size: 12px;
  font-weight: 600;
  color: #1e3a8a;
}

.position-impact-preview__grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 10px;
  margin: 8px 0;

  div {
    display: flex;
    flex-direction: column;
    gap: 2px;
    padding: 8px 10px;
    border-radius: 6px;
    background: #eff6ff;
  }

  span {
    font-size: 11px;
    color: #6b7280;
  }

  b {
    font-size: 20px;
    color: #1d4ed8;
  }
}

.position-impact-preview__hint {
  font-size: 11px;
  line-height: 1.6;
  color: #64748b;
}

.assignment-pagination {
  margin-top: 12px;
  justify-content: flex-end;
}

.scope-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-top: 12px;
}

.scope-card {
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 12px;

  &.is-orphaned {
    border-color: #fecaca;
    background: #fef2f2;
  }
}

.scope-card__head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.scope-card__type {
  font-size: 13px;
  font-weight: 600;
  color: #111827;
}

.scope-card__code {
  font-size: 11px;
  color: #9ca3af;
}

.scope-card__spacer {
  flex: 1;
}

.scope-card__id {
  font-size: 11px;
  color: #9ca3af;
}

.scope-card__grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(180px, 1fr));
  gap: 6px;
  font-size: 12px;

  span {
    color: #6b7280;
    margin-right: 6px;
  }

  b {
    font-weight: 500;
    color: #111827;
  }
}

.scope-card__warn {
  margin-top: 8px;
  font-size: 11px;
  color: #b91c1c;
}

.scope-hint {
  margin-top: 14px;
  padding: 10px 12px;
  font-size: 11px;
  line-height: 1.7;
  color: #6b7280;
  background: #f9fafb;
  border: 1px solid #eef0f3;
  border-radius: 6px;

  code {
    font-family: ui-monospace, monospace;
    background: rgba(0, 0, 0, 0.05);
    padding: 1px 4px;
    border-radius: 3px;
  }
}

.skeleton-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.skeleton-row {
  height: 12px;
  border-radius: 4px;
}

/* 新建 / 复制角色弹窗 */
.dialog__error {
  margin-bottom: 12px;
}

.dialog__source {
  margin: 0 0 12px;
  font-size: 13px;
  color: #4b5563;

  code {
    font-family: ui-monospace, monospace;
    background: rgba(0, 0, 0, 0.05);
    padding: 1px 4px;
    border-radius: 3px;
  }

  span {
    color: #9ca3af;
    font-size: 12px;
  }
}

.dialog__hint {
  margin-top: 4px;
  font-size: 11px;
  line-height: 1.7;
  color: #9ca3af;

  code {
    font-family: ui-monospace, monospace;
    background: rgba(0, 0, 0, 0.05);
    padding: 1px 4px;
    border-radius: 3px;
  }
}

.assign-request-hint {
  margin-top: 6px;
  padding: 8px 10px;
  border-radius: 6px;
  background: #f8fafc;
  color: #6b7280;
  font-size: 11px;
  line-height: 1.7;

  code {
    font-family: ui-monospace, monospace;
    background: rgba(0, 0, 0, 0.05);
    padding: 1px 4px;
    border-radius: 3px;
  }
}

/* A6 影响预览弹窗 */
.impact__lead {
  margin: 0 0 14px;
  font-size: 13px;
  line-height: 1.6;
  color: #4b5563;

  code {
    font-family: ui-monospace, monospace;
    background: rgba(0, 0, 0, 0.05);
    padding: 1px 4px;
    border-radius: 3px;
  }
}

.impact__loading {
  padding: 8px 0 4px;
}

.impact__grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}

.impact__metric {
  padding: 12px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  background: #f9fafb;

  &.is-risk {
    border-color: #fecaca;
    background: #fef2f2;

    .impact__value {
      color: #b91c1c;
    }
  }
}

.impact__label {
  font-size: 12px;
  color: #6b7280;
}

.impact__value {
  margin-top: 4px;
  font-size: 22px;
  font-weight: 700;
  color: #111827;
}

.impact__hint {
  margin-top: 4px;
  font-size: 11px;
  color: #9ca3af;
}

.impact__error {
  margin-top: 12px;
}

.impact__retry {
  margin-top: 8px;
}

.impact__limitations {
  margin-top: 14px;
  padding: 10px 12px;
  border: 1px solid #fde68a;
  background: #fffbeb;
  border-radius: 6px;
  font-size: 11px;
  line-height: 1.7;
  color: #92400e;
}

.impact__limitations-title {
  font-weight: 600;
  margin-bottom: 4px;
}

.impact__limitations ul {
  margin: 0;
  padding-left: 18px;
}
</style>
