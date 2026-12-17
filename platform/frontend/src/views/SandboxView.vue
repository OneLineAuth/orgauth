<script setup lang="ts">
/**
 * 权限检查 2.0：从“填 ID”改成“搜人 → 选资源 → 一句话结论 + 结论路径”。
 *
 * 仍然只调用 /check，不新增第二套权限判断。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  check,
  getOrgTree,
  getPartyAssignments,
  getResourceDetail,
  invokeTool,
  listPersonsPage,
  listResources
} from '@/api'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import TermTooltip from '@/components/Guidance/TermTooltip.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import { useAuthStore } from '@/stores/auth'
import { useOrgTreeStore } from '@/stores/orgTree'
import {
  isAllScope,
  type CheckRequest,
  type CheckResponse,
  type PartyAssignmentItem,
  type PersonRow,
  type ResourceActionItem,
  type ResourceListItem,
  type ToolInvokeResult
} from '@/types'
import type { OrgTreeNode } from '@/types'
import {
  hasUnknownRowFilterOp,
  isKnownRowFilterOp,
  rowFilterOpLabel,
  rowFilterOpMeaning
} from '@/utils/rowFilter'
import { formatErrorDetail } from '@/utils/error'
import { currentTimeParams } from '@/utils/timeParams'
import { actAsPartyIdFor } from '@/utils/actAs'
import { getActAsPartyId } from '@/utils/token'

const auth = useAuthStore()
const orgStore = useOrgTreeStore()

const PICKER_PAGE_SIZE = 50

/**
 * 演练台固定的演示工具（与 `tool_registry.tool_name` 一致，契约 §9.1）。
 *
 * 不让用户在页面上手填任意工具名：网关只执行「目录里已登记 + 有处理器」的工具，
 * 手填一个不存在的名字只会得到 404 TOOL_NOT_REGISTERED，看起来像权限问题。
 */
const DEMO_TOOL = 'mail.send'

const people = ref<PersonRow[]>([])
const peopleLoading = ref(false)
/** 已出现过的候选（远程搜索会换掉 options，但已选人员的姓名要能一直显示） */
const knownPeople = ref<Record<string, PersonRow>>({})
const orgs = ref<OrgTreeNode[]>([])
const loading = ref(false)
const running = ref(false)
const result = ref<CheckResponse | null>(null)
const lastRequest = ref<CheckRequest | null>(null)
/** 实际发出的 X-Act-As（页面技术细节里展示，便于和抓包对照）；空表示没有该头 */
const lastActAs = ref('')
const error = ref<string | null>(null)

/** 当前登录身份（管理员代看生效时是目标人员，来自 /auth/me） */
const currentPartyId = computed(() => auth.me?.party_id ?? '')

/** 资源目录：对象来自后端注册的资源类型，禁止前端硬编码业务对象 */
const resources = ref<ResourceListItem[]>([])
const resourcesLoading = ref(false)
const resourceError = ref('')

/** 动作选项只来自「所选对象」的资源详情；value 是权限编码 */
const actionOptions = ref<{ value: string; label: string; disabled: boolean }[]>([])
const actionsLoading = ref(false)
const actionError = ref('')

const form = reactive({
  partyId: auth.me?.party_id ?? '',
  actingAssignmentId: '',
  action: '',
  resourceType: '',
  resourceId: '',
  orgId: '',
  ownerPartyId: '',
  useAsOf: false,
  asOf: new Date().toISOString().slice(0, 10),
  asKnownAt: new Date().toISOString().slice(0, 10),
  /*
   * Agent 与委托：Agent 模式。
   * 勾上后 subject 带 agent_id（+ 可选 on_behalf_of），后端走 Agent 分支：
   * 权限取「Agent 与委托人的交集」，额度归 agent_id。
   */
  agentMode: false,
  agentId: '',
  onBehalfOf: '',
  /*
   * 四步编排：工具入参。
   * 它同时是 `/check` 的参数约束输入（网关内部把 input 当成 resource.context_attributes），
   * 以及执行时交给工具的参数——两处必须是同一份，否则会出现"判定用的参数"与"执行用的参数"不一致。
   */
  toolTo: 'alice@company.com',
  toolSubject: '演示邮件'
})

/** 对象选项只取已启用资源类型 */
const resourceOptions = computed(() =>
  resources.value
    .filter((r) => r.is_active)
    .map((r) => ({ value: r.resource_code, label: r.resource_name || r.resource_code }))
)

/** 预设对象：从资源目录里取前三个（不再硬编码 contract/employee 这类不存在的对象） */
const resourcePresets = computed(() =>
  resourceOptions.value.slice(0, 3).map((r) => ({
    label: r.label,
    type: r.value,
    id: ''
  }))
)

const selectedPerson = computed(
  () => knownPeople.value[form.partyId] ?? people.value.find((p) => p.party_id === form.partyId) ?? null
)

/*
 * 任职会话（v1.6 / ADR-019，验收 #23）
 *
 * 同一个人可能有多条在岗任职（演示里张伟同时任"集团燃料部主任"和"电厂A-厂长"）。
 * 判定必须明确"用哪条任职"，否则后端会按 0/≥2 条直接 400 TS-AUTHZ-1005。
 * 这里让用户选任职，并把「当前岗位」显示出来；切换任职后给出"当前岗位变了"提示。
 */
const assignments = ref<PartyAssignmentItem[]>([])
const assignmentsLoading = ref(false)
const assignmentsError = ref('')
/** 切换任职前的岗位名，用于显示"当前岗位变了"；null 表示首次选择。 */
const previousPositionName = ref<string | null>(null)
const positionChangedNotice = ref('')

const activeAssignments = computed(() =>
  assignments.value.filter((a) => a.status === 'ACTIVE')
)

const selectedAssignment = computed(
  () => assignments.value.find((a) => a.assignment_id === form.actingAssignmentId) ?? null
)

function assignmentOrgLabel(item: PartyAssignmentItem): string {
  if (item.org_unit_name) return item.org_unit_name
  return orgs.value.find((o) => o.org_unit_id === item.org_unit_id)?.org_name || item.org_unit_id
}

function assignmentPositionLabel(item: PartyAssignmentItem): string {
  return item.position_name || '未设岗位'
}

function assignmentLabel(item: PartyAssignmentItem): string {
  return `${assignmentOrgLabel(item)} · ${assignmentPositionLabel(item)} · ${
    item.status === 'ACTIVE' ? '在岗' : '已结束'
  }`
}

const currentPositionText = computed(() => {
  if (!selectedAssignment.value) return ''
  return assignmentPositionLabel(selectedAssignment.value)
})

async function loadAssignments(partyId: string): Promise<void> {
  assignments.value = []
  assignmentsError.value = ''
  previousPositionName.value = null
  positionChangedNotice.value = ''
  if (!partyId) return
  assignmentsLoading.value = true
  try {
    assignments.value = await getPartyAssignments(partyId)
    const active = activeAssignments.value
    // 只有一条在岗任职时直接选中（绝大多数人）；多任职时不替用户选，避免"选错任职"。
    if (active.length === 1) {
      form.actingAssignmentId = active[0].assignment_id
      previousPositionName.value = assignmentPositionLabel(active[0])
    } else {
      form.actingAssignmentId = ''
    }
  } catch (e) {
    assignmentsError.value = (e as Error).message || '任职加载失败'
  } finally {
    assignmentsLoading.value = false
  }
}

/** 切换任职：记录岗位变化并在页面明示，避免"以为还是原来那个岗位"。 */
function onAssignmentChange(assignmentId: string): void {
  const next = assignments.value.find((a) => a.assignment_id === assignmentId)
  if (!next) {
    positionChangedNotice.value = ''
    previousPositionName.value = null
    return
  }
  const nextName = assignmentPositionLabel(next)
  if (previousPositionName.value && previousPositionName.value !== nextName) {
    positionChangedNotice.value = `当前岗位变了：${previousPositionName.value} → ${nextName}（判定将按新任职重算）`
  } else {
    positionChangedNotice.value = ''
  }
  previousPositionName.value = nextName
}
const selectedOrg = computed(() => orgs.value.find((o) => o.org_unit_id === form.orgId) ?? null)

/**
 * 组织对象的「对象编号」就是组织编码（`OC-…`），不是 org_unit_id，也不是资源目录里的类型编码 `org`。
 * 它由「所属部门组织」决定，因此对组织对象只读、随部门联动——否则会出现
 * "部门选了电厂B、编号还停在电厂A"的错位，用户会以为系统里有个不存在的对象。
 */
const isOrgResource = computed(() => form.resourceType === 'org')

/**
 * 工具对象：类型编码固定为 `tool`（AI 演示 seed 的资源目录），编号固定为演示工具名。
 * 让编号自动带出、不可编辑，是为了保证「判定用的资源 id」与「真正被调用的工具」是同一个。
 */
const isToolResource = computed(() => form.resourceType === 'tool')
const isToolAction = computed(() => form.action.startsWith('tool:'))
const resourceIdPlaceholder = computed(() =>
  isOrgResource.value
    ? '自动取「所属部门组织」的组织编码'
    : isToolResource.value
      ? '自动取演示工具名 mail.send'
      : '对象编号，如 ORD-1'
)

/** 切换「所属部门组织」时同步组织对象的编号（其它对象类型不动）。 */
function onOrgChange(): void {
  if (!isOrgResource.value) return
  form.resourceId = selectedOrg.value?.org_code ?? ''
}

/**
 * 动作与对象联动：没选对象不能选动作；选了对象也只能选该对象下的动作，
 * 因此 action 的前缀天然等于 resourceType（提交前还会再校验一次）。
 */
const canRun = computed(
  () => !!form.partyId && !!form.resourceType && !!form.action && !!form.orgId && !!form.resourceId
)

const orgOptions = computed(() =>
  [...orgs.value]
    .sort((a, b) => a.depth - b.depth)
    .map((o) => ({
      value: o.org_unit_id,
      label: `${'　'.repeat(Math.max(0, o.depth - 1))}${o.org_name}（${o.org_code}）`
    }))
)

const personName = computed(() => selectedPerson.value?.name || form.partyId)
const orgName = computed(() => selectedOrg.value?.org_name || form.orgId)
const actionLabel = computed(() => {
  const matched = actionOptions.value.find((a) => a.value === form.action)
  if (matched) return matched.label
  const verb = form.action.split(':')[1] || form.action
  const map: Record<string, string> = {
    read: '查看', create: '新建', update: '修改', delete: '删除', execute: '执行',
    register: '注册', freeze: '冻结', dissolve: '撤销'
  }
  return map[verb] || verb
})
const resourceLabel = computed(
  () => resourceOptions.value.find((r) => r.value === form.resourceType)?.label || form.resourceType
)

/** 权限编码形如 order:delete，前缀即对象编码；提交时与所选对象比对 */
function resourceOfAction(action: string): string {
  if (!action || !action.includes(':')) return ''
  return action.slice(0, action.indexOf(':'))
}

/** 远程搜索人员：5000 人下不能一次拉全量，输入关键词只查一页 */
async function loadPeople(keyword = ''): Promise<void> {
  peopleLoading.value = true
  try {
    const page = await listPersonsPage({ keyword, page: 1, size: PICKER_PAGE_SIZE })
    people.value = page.items ?? []
    const known = { ...knownPeople.value }
    for (const p of people.value) known[p.party_id] = p
    knownPeople.value = known
  } catch (e) {
    people.value = []
    ElMessage.error((e as Error).message || '人员加载失败')
  } finally {
    peopleLoading.value = false
  }
}

/** 对象选项来自资源目录（已启用资源类型） */
async function loadResources(): Promise<void> {
  resourcesLoading.value = true
  resourceError.value = ''
  try {
    const res = await listResources({ page: 1, size: 100 })
    resources.value = res.items ?? []
  } catch (e) {
    resources.value = []
    resourceError.value = (e as Error).message || '资源目录加载失败'
  } finally {
    resourcesLoading.value = false
  }
}

/** 动作选项只来自「所选对象」的资源详情；切换对象时丢弃过期响应 */
async function loadActions(resourceCode: string): Promise<void> {
  actionOptions.value = []
  actionError.value = ''
  if (!resourceCode) return
  actionsLoading.value = true
  try {
    const detail = await getResourceDetail(resourceCode)
    if (form.resourceType !== resourceCode) return
    actionOptions.value = (detail.actions ?? []).map((a: ResourceActionItem) => ({
      value: a.permission_code,
      label: a.action_name || a.permission_code,
      disabled: !a.enabled
    }))
  } catch (e) {
    if (form.resourceType !== resourceCode) return
    actionOptions.value = []
    actionError.value = (e as Error).message || '该对象的动作加载失败'
  } finally {
    if (form.resourceType === resourceCode) actionsLoading.value = false
  }
}

/**
 * 切换对象：清空已选动作，再按新对象拉动作；对象编号按对象类型重填。
 * 返回 Promise，方便预设按钮 await 后再自动选中第一个可用动作。
 */
async function onResourceChange(value: string): Promise<void> {
  form.action = ''
  form.resourceId = ''
  actionOptions.value = []
  actionError.value = ''
  if (!value) return
  if (value === 'org') {
    form.resourceId = selectedOrg.value?.org_code ?? ''
  } else if (value === 'tool') {
    // 工具对象没有"任意编号"：编号就是工具名，必须与 tool_registry / 处理器一致
    form.resourceId = DEMO_TOOL
  } else {
    // 非组织对象没有天然编码：给一个可改的示例编号，避免"选了对象却开不了检查"
    form.resourceId = `${value.toUpperCase()}-1`
  }
  await loadActions(value)
}

async function loadBase(): Promise<void> {
  loading.value = true
  try {
    await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    const [tree] = await Promise.all([
      // 组织选择器与组织架构页共用同一个时点来源；此前这里没传 as_of，
      // 时光机拖到历史后沙箱选组织仍按今天，导致"同一时点判定/组织不一致"。
      viewCode
        ? getOrgTree({ view_code: viewCode, ...currentTimeParams() })
        : Promise.resolve(null),
      loadPeople(''),
      loadResources()
    ])
    orgs.value = tree?.nodes ?? []
    const current = people.value.find((p) => p.party_id === form.partyId)
    if (current) {
      if (!form.orgId && current.primary_org_unit_id) form.orgId = current.primary_org_unit_id
      if (!form.ownerPartyId) form.ownerPartyId = current.party_id
      if (!form.resourceType && resourceOptions.value.length) {
        onResourceChange(resourceOptions.value[0].value)
      }
      void loadAssignments(form.partyId)
    } else if (!form.partyId && people.value[0]) {
      selectPerson(people.value[0].party_id)
    } else if (form.partyId) {
      // 默认主体来自登录态 / 代看身份：同样要加载其任职，避免多任职时 1005。
      void loadAssignments(form.partyId)
    }
  } catch (e) {
    ElMessage.error((e as Error).message || '加载人员/组织失败')
  } finally {
    loading.value = false
  }
}

function selectPerson(partyId: string): void {
  form.partyId = partyId
  const p = knownPeople.value[partyId] ?? people.value.find((x) => x.party_id === partyId)
  if (p?.primary_org_unit_id) form.orgId = p.primary_org_unit_id
  if (p) form.ownerPartyId = p.party_id
  if (form.resourceType === 'org') {
    form.resourceId = orgs.value.find((o) => o.org_unit_id === form.orgId)?.org_code ?? ''
  }
  void loadAssignments(partyId)
}

/**
 * 预设对象按钮：必须先把 v-model 的对象改掉，否则「对象」下拉不会切换，
 * 而且 loadActions 里的过期响应判断会直接把结果丢掉（缺陷 4 的根因）。
 * 选中对象后按该对象刷新动作，并默认选中第一个可用动作。
 */
async function usePreset(index: number): Promise<void> {
  const p = resourcePresets.value[index]
  if (!p) return
  form.resourceType = p.type
  await onResourceChange(p.type)
  const firstEnabled = actionOptions.value.find((a) => !a.disabled)
  form.action = firstEnabled?.value ?? ''
}

const verdictSentence = computed(() => {
  if (!result.value) return ''
  const who = `${personName.value} ${actionLabel.value}${resourceLabel.value}「${form.resourceId}」`
  if (result.value.decision === 'ALLOW') return `${personName.value} 可以 ${actionLabel.value}${resourceLabel.value}「${form.resourceId}」`
  // 契约 §5.2：REQUIRE_APPROVAL 不是"无权"，而是"等人点头"；未知值按 DENY 处理
  if (result.value.decision === 'REQUIRE_APPROVAL') return `${who} 需要人工审批后才能执行`
  return `${personName.value} 不可以 ${actionLabel.value}${resourceLabel.value}「${form.resourceId}」`
})

const businessReason = computed(() => {
  const reason = result.value?.reason || ''
  if (!reason) return '未返回结论原因'
  if (reason.includes('NO_ROLE') || reason.includes('NO_POLICY')) return '没有命中任何角色或授权策略'
  if (reason.includes('SELF_ATTR_MISSING')) return '资源缺少数据归属人（owner_party_id），无法判断 SELF 策略'
  if (reason.includes('RESOURCE_ATTR_MISSING')) return '资源缺少 org_id，按 fail-closed 拒绝'
  if (reason.includes('DENY')) return '命中了显式拒绝规则'
  if (reason.includes('Role:')) return `角色 ${reason.replace(/^.*Role:/, '').replace(/ -> /g, '；')}`
  return reason
})

/** 结论的中文标签：三态（未知值按 DENY） */
const verdictLabel = computed(() => {
  const d = result.value?.decision
  if (d === 'ALLOW') return '允许'
  if (d === 'REQUIRE_APPROVAL') return '待审批'
  return '不允许'
})

/** 结论配色：ALLOW 绿、REQUIRE_APPROVAL 黄（不是拒绝）、其余红 */
const verdictClass = computed(() => {
  const d = result.value?.decision
  if (d === 'ALLOW') return 'is-allow'
  if (d === 'REQUIRE_APPROVAL') return 'is-hold'
  return 'is-deny'
})

const pathSteps = computed(() => {
  if (!result.value) return []
  return [
    { title: '人员', value: personName.value },
    { title: '角色与授权', value: businessReason.value },
    { title: '所属部门', value: orgName.value },
    { title: '结论', value: verdictLabel.value }
  ]
})

const filterSummary = computed(() => {
  if (!result.value) return ''
  const filters = result.value.row_filters ?? []
  if (hasUnknownRowFilterOp(filters)) return '存在无法识别的数据范围规则，已按拒绝处理'
  if (filters.length === 0) return '本次结论不需要行级过滤'
  if (isAllScope(filters)) return '可见全部数据'
  return `能看到符合 ${filters.length} 条数据范围规则的内容`
})

/** 参数约束：参数约束（同参数多条 = AND；`IN` 内部 = OR） */
const paramConstraintRows = computed(() =>
  (result.value?.param_constraints ?? []).map((c) => ({
    param: c.param,
    op: c.op,
    value: Array.isArray(c.value) ? c.value.join(' / ') : String(c.value)
  }))
)

/** 配额：配额快照。**仅 Agent 分支**出现，普通请求没有该键（契约 §5.4.11） */
const quotaView = computed(() => {
  const q = result.value?.quota
  if (!q) return null
  return {
    remaining: q.remaining,
    limit: q.limit,
    windowKind: q.window_kind ?? '',
    windowEnd: q.window_end,
    wouldExceed: q.would_exceed
  }
})

/** 审批闸门：审批工单（只在 REQUIRE_APPROVAL 时出现） */
const approvalView = computed(() => {
  const id = result.value?.approval_ticket_id
  if (!id) return null
  return { ticketId: id, expiresAt: result.value?.approval_expires_at ?? '—' }
})

// ==================================================================================
// 四步编排：执行与重放（契约 §9.1）
// ==================================================================================

const execution = ref<ToolInvokeResult | null>(null)
const executionError = ref('')
const executionErrorMeta = ref('')
const executionLoading = ref(false)

/**
 * 首次执行的 `remaining_after`。
 *
 * 正常情况下用不上：T1 之后，网关重放时会从首次 `quota_consume` 流水回带 `remaining_after`
 * （与首次回包逐字段一致，契约 §5.4.6）。这里只兜底"老中心 / 流水缺失"导致的 null——
 * 重放时若确实没拿到数字，就明确标注"首次 X，本次未再扣减"，绝不把首次的值伪装成本次回包的值。
 */
const firstRemainingAfter = ref<number | null>(null)

/** 扣减一行的 remaining 文案：本次值 > 重放时标注"首次" > 未知 */
const remainingAfterText = computed(() => {
  const current = execution.value?.remaining_after
  if (typeof current === 'number') return String(current)
  if (execution.value?.replayed && firstRemainingAfter.value !== null) {
    return `—（首次 ${firstRemainingAfter.value}，本次未再扣减）`
  }
  return '—'
})

/**
 * 本次演练的 `request_id`。
 *
 * **只在首次点「执行一次」时生成一次**，之后重放复用同一个——每次点击都 `randomUUID()`
 * 会让重放永远 `replayed=false`，而且看起来完全正常（本步最隐蔽的坑）。
 * 重新「开始检查」= 一次新的逻辑调用，所以在那时清空；不写 localStorage（它属于这次调用，
 * 不属于"用户偏好"）。
 */
const requestId = ref('')

/**
 * 本次判定所用的输入快照（subject / 资源 / 动作 / 参数 / 时点）。
 *
 * 执行必须建立在"同一次判定"上：改完人员、Agent 或工具参数却不重新检查就点执行，
 * 会出现"判定用的是 A 参数、执行用的是 B 参数"，或者同一个 request_id 重放出旧结果。
 * 因此只要输入变了，就要求先重新「开始检查」。
 */
const checkedSignature = ref<string | null>(null)
const inputsChanged = computed(
  () =>
    isToolAction.value &&
    checkedSignature.value !== null &&
    checkedSignature.value !== JSON.stringify(buildRequest())
)

/** 只有 ALLOW + 工具对象 + 工具动作才可能出现执行入口（DENY / 待审批连按钮都不渲染） */
const showExecute = computed(
  () =>
    result.value?.decision === 'ALLOW' &&
    isToolResource.value &&
    isToolAction.value &&
    !inputsChanged.value
)

/** 工具入参：同一份同时用于判定（参数约束）与执行，避免"判定的参数"和"执行的参数"不一致 */
function toolInput(): Record<string, unknown> {
  return {
    to: form.toolTo.trim(),
    subject: form.toolSubject.trim(),
    // 网关把 input 原样作为 /check 的 context_attributes；缺 org_id 会被 fail-closed 拒
    // （TS-AUTHZ-1001）。它是资源归属，不是业务参数，演示处理器会忽略它。
    org_id: form.orgId.trim()
  }
}

const toolInputPreview = computed(() => JSON.stringify(toolInput()))

/** 工具返回值（demo 处理器返回 `result.seq`）；重放时是台账里的首次结果 */
const executionToolResult = computed(() => {
  const r = execution.value
  if (!r) return ''
  if (r.result !== undefined) return JSON.stringify(r.result)
  const extra: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(r)) {
    if (!['decision', 'reason', 'used_after', 'remaining_after', 'replayed'].includes(k)) extra[k] = v
  }
  return JSON.stringify(extra)
})

/** 128bit 随机幂等键；非安全上下文下也有兜底（不能因为取不到 crypto 就退回"每次新键"） */
function newRequestId(): string {
  const c = globalThis.crypto as Crypto | undefined
  if (c && typeof c.randomUUID === 'function') return c.randomUUID()
  if (c && typeof c.getRandomValues === 'function') {
    const bytes = new Uint8Array(16)
    c.getRandomValues(bytes)
    return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
  }
  return `req-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

/** 契约 §7.1：`reason` 原样展示（`TOOL_` 前缀不翻译成"友好提示"） */
function reasonOfToolError(e: unknown): string {
  const data = (e as { data?: unknown }).data
  if (data && typeof data === 'object' && typeof (data as { reason?: unknown }).reason === 'string') {
    return (data as { reason: string }).reason
  }
  return formatErrorDetail(e, '执行失败')
}

function metaOfToolError(e: unknown): string {
  const err = (e ?? {}) as { code?: string; httpStatus?: number; trace_id?: string }
  const parts: string[] = []
  if (err.httpStatus) parts.push(`HTTP ${err.httpStatus}`)
  if (err.code) parts.push(`错误码 ${err.code}`)
  if (err.trace_id) parts.push(`trace_id=${err.trace_id}`)
  return parts.join(' · ')
}

async function copyRequestId(): Promise<void> {
  if (!requestId.value) return
  try {
    await navigator.clipboard.writeText(requestId.value)
    ElMessage.success('request_id 已复制')
  } catch {
    ElMessage.warning('复制失败，请手动选中复制')
  }
}

/**
 * 执行一次：真正的「check → consume → 执行 → 落账」由网关内部完成，前端不再调 /check。
 *
 * 同一个 `request_id` 再点一次就是**重放**：额度不变、副作用不再发生、返回首次结果。
 * 失败时**不自动重试**：409 `TOOL_EXECUTION_IN_DOUBT` / `ALREADY_FAILED` 重发会重复扣减。
 */
async function executeOnce(): Promise<void> {
  if (!showExecute.value || executionLoading.value) return
  if (!requestId.value) requestId.value = newRequestId()
  executionLoading.value = true
  executionError.value = ''
  executionErrorMeta.value = ''
  try {
    const res = await invokeTool(
      DEMO_TOOL,
      {
        request_id: requestId.value,
        // subject 必须与左侧判定同一来源（party_id / agent_id 规则与 buildRequest 完全一致），
        // 否则会出现"判定用了 Agent、执行用了另一个人"。
        subject: {
          party_id: form.partyId.trim(),
          agent_id: form.agentMode ? form.agentId.trim() || form.partyId.trim() : null
        },
        action_code: form.action.trim(),
        input: toolInput()
      },
      { actAsPartyId: actAsPartyIdFor(form.partyId, currentPartyId.value) }
    )
    execution.value = res
    if (res.decision === 'ALLOW' && !res.replayed && typeof res.remaining_after === 'number') {
      firstRemainingAfter.value = res.remaining_after
    }
  } catch (e) {
    execution.value = null
    executionError.value = reasonOfToolError(e)
    executionErrorMeta.value = metaOfToolError(e)
  } finally {
    executionLoading.value = false
  }
}

/** 计数缺失是"中心没给"，不是 0；只有拿得到数字才参与展示 */
function countOrNull(value: number | null | undefined): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null
}

/**
 * 集合范围一行：可见 X / 上报 Y / 被隔离过滤 Z。
 * 缺 collection_scope 或任一计数缺失时整行不显示（绝不补 0 冒充"过滤了 0 个"）。
 */
const collectionScopeLine = computed(() => {
  const scope = result.value?.collection_scope
  if (!scope) return ''
  const reported = countOrNull(scope.reported_count)
  const visible = countOrNull(scope.visible_count)
  const filtered = countOrNull(scope.filtered_out_count)
  if (reported === null || visible === null || filtered === null) return ''
  return `集合范围：可见 ${visible} / 上报 ${reported} / 被隔离过滤 ${filtered}`
})

function buildRequest(): CheckRequest {
  const attrs: Record<string, string> = { org_id: form.orgId.trim() }
  if (form.ownerPartyId.trim()) attrs.owner_party_id = form.ownerPartyId.trim()
  // 参数约束：参数约束按 resource.context_attributes 校验；这里与 toolInput() 是同一份参数，
  // 否则会出现"判定用的参数"和"执行的参数"不是一组，判定结论无法证明执行会被放行。
  if (isToolAction.value) {
    attrs.to = form.toolTo.trim()
    attrs.subject = form.toolSubject.trim()
  }
  const req: CheckRequest = {
    // 契约 v2.0：subject 是唯一身份入口；多任职必须带 acting_assignment_id。
    subject: {
      party_id: form.partyId.trim(),
      /*
       * Agent 模式下 `acting_assignment_id` 指的是 **Agent 自己的**任职（服务端
       * `resolveAgentSubject(agent_id, acting_assignment_id)`），不是被代声明人的任职。
       * 传上面选的「张伟的任职」会被 400 NOT_OWNED 拒掉；这里不传，让服务端取 Agent 的唯一有效任职。
       * 被代声明人用哪条任职，由委托链 `agent_delegation.acting_assignment_id` 决定。
       */
      acting_assignment_id: form.agentMode ? null : form.actingAssignmentId || null,
      // Agent 与委托：Agent 模式。on_behalf_of 只有在带 agent_id 时才会被后端接受。
      agent_id: form.agentMode ? form.agentId.trim() || form.partyId.trim() : null,
      on_behalf_of: form.agentMode ? form.onBehalfOf.trim() || null : null
    },
    action: form.action.trim(),
    resource: { type: form.resourceType.trim() || 'unknown', id: form.resourceId.trim() || 'unknown', context_attributes: attrs }
  }
  if (form.useAsOf) {
    req.context = {
      as_of: new Date(`${form.asOf}T00:00:00Z`).toISOString(),
      as_known_at: new Date(`${form.asKnownAt}T00:00:00Z`).toISOString()
    }
  }
  return req
}

async function run(): Promise<void> {
  if (!form.resourceType) {
    ElMessage.warning('请先选择要检查的对象（资源）')
    return
  }
  if (!form.action) {
    ElMessage.warning('请选择该对象下的动作')
    return
  }
  if (!form.agentMode && activeAssignments.value.length > 1 && !form.actingAssignmentId) {
    ElMessage.warning('该人员有多条在岗任职，请先选择以哪条任职判定')
    return
  }
  // 动作必须属于当前对象：权限编码前缀即对象编码，不一致的组合不提交
  const actionResource = resourceOfAction(form.action)
  if (actionResource && actionResource !== form.resourceType) {
    ElMessage.warning('所选动作不属于当前对象，请重新选择')
    return
  }
  if (!canRun.value) {
    ElMessage.warning('请先选择人员、资源编号和组织')
    return
  }
  running.value = true
  error.value = null
  result.value = null
  // 重新判定 = 一次新的逻辑调用：清空上一次的执行结果与 request_id。
  // 注意清空点在「开始检查」，不在「执行一次」的点击里——那样就变成每次点击换新键了。
  execution.value = null
  executionError.value = ''
  executionErrorMeta.value = ''
  firstRemainingAfter.value = null
  requestId.value = ''
  const req = buildRequest()
  lastRequest.value = req
  // 记下这次判定用的输入；执行前会再比一次，输入变了就要求重新判定
  checkedSignature.value = JSON.stringify(req)
  /*
   * 代看：被检查人不是当前登录人时必须显式带 X-Act-As。
   * 漏带时后端按契约返回 403（令牌主体无法代表 subject），不是权限判定结果。
   * 同一个人时不覆盖会话头（管理员已切换到该人员代看的情况仍要保留）。
   */
  const actAsPartyId = actAsPartyIdFor(form.partyId, currentPartyId.value)
  lastActAs.value = actAsPartyId || getActAsPartyId()
  try {
    result.value = await check(req, { actAsPartyId })
  } catch (e) {
    const status = (e as { httpStatus?: number }).httpStatus
    if (status === 403) {
      // 页内提示，绝不跳整页 403：页面其它字段和按钮仍要可用。
      error.value = `无权代看该人员，请联系管理员授予代看权限。${formatErrorDetail(e, '')}`
    } else {
      error.value = formatErrorDetail(e, '判定请求失败')
    }
  } finally {
    running.value = false
  }
}

onMounted(loadBase)
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">AI 沙箱试算</h1>
        <div class="page__desc">选一个人或一个 AI 工具，试算“能不能、为什么、能看到哪些数据”；AI 调工具也在这里验</div>
      </div>
    </div>

    <PageIntro>
      <template #problem>
        在真正改权限之前，试一次“某人能不能对某个对象做某件事”，并看看能看到哪些数据。AI 要调用某个工具（如发邮件）时，也在这里试算：会不会被拦、要不要审批、配额够不够。
      </template>
      <template #concept>
        结果会给出允许或不允许、原因，以及能看哪些数据。同一个人的授权维度
        <TermTooltip
          term="授权维度（口径）"
          definition="用哪个视角来看一个人的可及范围；不同口径是投影关系，不能简单取并集。"
          example="同一个人，法人口径只覆盖自己所在电厂；板块口径覆盖板块内节点，但不因此扩大法人口径。"
        />
        不同，范围也不同。判定还会给出字段策略
        <TermTooltip
          term="字段策略"
          definition="判定结果里的字段级建议：这个字段该给、该脱敏还是不该给；平台只给策略，脱敏在业务系统或网关做。"
          example="同一条人员记录，薪酬字段对普通主管返回“不给”，对 HR 返回“可见”。"
        />
        ；平台只给建议，脱敏由业务系统或网关完成。
      </template>
      <template #caution>
        这里只查询、不改权限；没配策略按拒绝处理。空的数据范围只表示“本次不需要过滤”，不是“全量可见”。
      </template>
    </PageIntro>

    <div class="page__body sandbox" v-loading="loading">
      <div class="card">
        <div class="card__title">1. 选择人员和使用场景</div>

        <div class="field">
          <label>人员 <em>*</em></label>
          <el-select
            v-model="form.partyId"
            filterable
            remote
            :remote-method="loadPeople"
            :loading="peopleLoading"
            placeholder="输入姓名或工号搜索"
            style="width: 100%"
            @change="selectPerson"
          >
            <el-option
              v-for="p in people"
              :key="p.party_id"
              :label="`${p.name}（${p.party_code}）`"
              :value="p.party_id"
            />
          </el-select>
          <div class="field__hint">按姓名/工号远程搜索（只查一页，不拉全量）；系统自动带出主职组织。</div>
        </div>

        <div class="field">
          <label>以哪条任职判定（多任职必选）</label>
          <el-select
            v-model="form.actingAssignmentId"
            filterable
            :loading="assignmentsLoading"
            :disabled="!form.partyId || assignmentsLoading"
            :placeholder="
              assignmentsLoading
                ? '正在加载任职…'
                : activeAssignments.length > 1
                  ? '该人员有多条在岗任职，请选择'
                  : '当前唯一在岗任职（自动选择）'
            "
            style="width: 100%"
            @change="onAssignmentChange"
          >
            <el-option
              v-for="a in activeAssignments"
              :key="a.assignment_id"
              :label="assignmentLabel(a)"
              :value="a.assignment_id"
            />
          </el-select>
          <div v-if="assignmentsError" class="field__hint field__hint--error">
            任职加载失败：{{ assignmentsError }}；多任职时不选任职会被后端 400（1005）
          </div>
          <div v-else-if="!assignmentsLoading && form.partyId && activeAssignments.length === 0" class="field__hint">
            该人员当前没有在岗任职，/check 会按无授权处理。
          </div>
          <div v-else class="field__hint">
            当前岗位：
            <strong>{{ currentPositionText || '—' }}</strong>
            <span v-if="selectedAssignment">（任职 {{ selectedAssignment.assignment_id }}）</span>
            ；切换任职会改变判定依据。
          </div>
          <div v-if="positionChangedNotice" class="position-changed">
            {{ positionChangedNotice }}
          </div>
          <div v-if="form.agentMode" class="field__hint field__hint--muted">
            Agent 模式下判定按 <b>Agent 自己的任职</b>进行：这里选的人员任职不进入请求，
            被代声明人用哪条任职由委托链决定。
          </div>
        </div>

        <div class="field">
          <label>
            Agent 代声明
            <el-switch v-model="form.agentMode" size="small" style="margin-left: 8px" />
          </label>
          <template v-if="form.agentMode">
            <el-input
              v-model="form.agentId"
              placeholder="Agent 主体 ID（留空则与上面的人员相同）"
              clearable
              style="width: 100%"
            />
            <el-input
              v-model="form.onBehalfOf"
              placeholder="委托人 ID（被代声明的人，可留空）"
              clearable
              style="width: 100%; margin-top: 8px"
            />
            <div class="field__hint">
              走 Agent 分支：权限取「Agent 与委托人的交集」，只会更严；额度按 Agent 计。
            </div>
          </template>
          <div v-else class="field__hint">
            关闭时按普通主体判定（无 agent_id）：配额校验仍按动作生效，但响应不回配额快照。
          </div>
        </div>

        <div class="field">
          <label>要检查的对象 <em>*</em></label>
          <div class="preset-row">
            <el-button
              v-for="(p, i) in resourcePresets"
              :key="p.type"
              size="small"
              :type="form.resourceType === p.type ? 'primary' : 'default'"
              @click="usePreset(i)"
            >
              {{ p.label }}
            </el-button>
          </div>
          <div class="field-row" style="margin-top: 8px">
            <div>
              <label class="sub-label">对象类型</label>
              <el-select
                v-model="form.resourceType"
                filterable
                :loading="resourcesLoading"
                :placeholder="resourceOptions.length ? '先选择对象类型' : '暂无可用对象'"
                style="width: 100%"
                @change="onResourceChange"
              >
                <el-option v-for="r in resourceOptions" :key="r.value" :label="r.label" :value="r.value" />
              </el-select>
            </div>
            <div>
              <label class="sub-label">
                对象编号
                <span v-if="isOrgResource" class="sub-label__tag">随所属部门自动带出</span>
                <span v-else-if="isToolResource" class="sub-label__tag">演示工具固定为 mail.send</span>
              </label>
              <el-input
                v-model="form.resourceId"
                :readonly="isOrgResource || isToolResource"
                :placeholder="resourceIdPlaceholder"
              />
            </div>
          </div>
          <div v-if="resourceError" class="field__hint field__hint--error">
            对象加载失败：{{ resourceError }}
          </div>
          <div v-else-if="!resourcesLoading && !resourceOptions.length" class="field__hint">
            还没有可用对象，请先到「资源目录」注册
          </div>
          <div v-else class="field__hint">
            对象类型来自「资源目录」，选了类型，下面的动作才会按它列出。
            <template v-if="isOrgResource">
              <br />
              组织对象的编号就是<b>组织编码</b>（如 <code>OC-PLANTB</code>），取「所属部门组织」并随它自动更新，不用手填。
            </template>
            <template v-else-if="isToolResource">
              <br />
              工具对象固定演示 <code>mail.send</code>：它必须与 <code>tool_registry.tool_name</code>
              及处理器一致，手填别的名字执行只会返回 404 TOOL_NOT_REGISTERED。
            </template>
            <template v-else>
              其它对象没有天然编码，编号只是"你要检查的那个对象"，可自行填写。
            </template>
          </div>
        </div>

        <div class="field">
          <label>要做什么 <em>*</em></label>
          <el-select
            v-model="form.action"
            filterable
            :loading="actionsLoading"
            :disabled="!form.resourceType || !actionOptions.length"
            :placeholder="form.resourceType ? '选择该对象下的动作' : '请先选择对象'"
            style="width: 100%"
          >
            <el-option
              v-for="a in actionOptions"
              :key="a.value"
              :label="a.label"
              :value="a.value"
              :disabled="a.disabled"
            />
          </el-select>
          <div v-if="!form.resourceType" class="field__hint field__hint--muted">请先选择对象，动作会按该对象自动列出</div>
          <div v-else-if="actionError" class="field__hint field__hint--error">动作加载失败：{{ actionError }}</div>
          <div v-else-if="!actionsLoading && form.resourceType && !actionOptions.length" class="field__hint">
            该对象下还没有动作，请先到「资源目录」追加动作
          </div>
          <div v-else class="field__hint">
            动作来自该对象（{{ resourceLabel }}）的动作清单，提交时 action 与对象必须一致。
          </div>
        </div>

        <div class="field">
          <label>所属部门组织 <em>*</em></label>
          <el-select v-model="form.orgId" filterable style="width: 100%" @change="onOrgChange">
            <el-option v-for="o in orgOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <div class="field__hint">
            从人员主职自动带出；也可手动改，用于模拟“资源在别的部门”——隔离判定看的是这里。
          </div>
        </div>

        <!-- 四步编排：工具入参。判定（参数约束）与执行用的是同一份，不做两份表单 -->
        <div v-if="isToolAction" class="field">
          <label>AI 工具参数（判定与执行共用同一份）</label>
          <div class="field-row">
            <div>
              <label class="sub-label">收件人 to</label>
              <el-input v-model="form.toolTo" placeholder="alice@company.com" />
            </div>
            <div>
              <label class="sub-label">主题 subject</label>
              <el-input v-model="form.toolSubject" placeholder="演示邮件" />
            </div>
          </div>
          <div class="field__hint">
            参数约束挂在范围策略上（演示为 <code>to PREFIX "alice@"</code>）：值不在范围内会被判
            <code>PARAM_CONSTRAINT_VIOLATED</code>，没传会被判 <code>PARAM_MISSING</code>。
          </div>
        </div>

        <div class="field">
          <label>数据归属人（仅本人可见时需要）</label>
          <el-input v-model="form.ownerPartyId" placeholder="通常等于选中的本人" />
        </div>

        <div class="field">
          <el-checkbox v-model="form.useAsOf">按历史时间检查</el-checkbox>
          <TermTooltip
            term="双时态"
            definition="同时记录“业务上什么时候生效”和“系统里什么时候被记下来”。"
            example="调岗 2025-03-16 生效，2025-03-20 才补录；两个时间都能查。"
          />
          <div class="field__hint">
            as_of = 当时事实（那一天生效的组织/任职/授权）；as_known_at = 当时记录（截至那天系统已知的信息）。
            两者可不同：先发生、后补录时，as_known_at 晚于 as_of。
          </div>
        </div>
        <div v-if="form.useAsOf" class="field-row">
          <div class="field">
            <label>业务生效日期（as_of）</label>
            <el-date-picker v-model="form.asOf" type="date" value-format="YYYY-MM-DD" :clearable="false" style="width: 100%" />
          </div>
          <div class="field">
            <label>系统记录日期（as_known_at）</label>
            <el-date-picker v-model="form.asKnownAt" type="date" value-format="YYYY-MM-DD" :clearable="false" style="width: 100%" />
          </div>
        </div>

        <div class="card__actions">
          <el-button type="primary" :loading="running" :disabled="!canRun" @click="run">开始检查</el-button>
        </div>
      </div>

      <div class="card">
        <div class="card__title">2. 检查结果</div>

        <div v-if="error" class="state-block state-block--error">
          <div class="state-block__title">调用失败</div>
          <div class="state-block__desc">{{ error }}</div>
        </div>

        <EmptyState
          v-else-if="!result"
          title="还没有开始检查"
          reason="右侧还没有结果，因为你还没有选好人员、对象并点「开始检查」。"
          next="在左边选人员、要检查的对象和要做什么，然后点「开始检查」。"
        />

        <template v-else>
          <div class="verdict" :class="verdictClass">
            <span class="verdict__sentence">{{ verdictSentence }}</span>
          </div>

          <div class="why-block">
            <div class="why-block__label">为什么</div>
            <div class="why-block__text">{{ businessReason }}</div>
          </div>

          <div class="path">
            <div v-for="(s, i) in pathSteps" :key="i" class="path__step">
              <div class="path__index">{{ i + 1 }}</div>
              <div class="path__body">
                <div class="path__title">{{ s.title }}</div>
                <div class="path__value">{{ s.value }}</div>
              </div>
            </div>
          </div>

          <!-- 参数约束：参数约束（同参数多条 = AND；IN 内部 = OR） -->
          <div v-if="paramConstraintRows.length" class="ai-block">
            <div class="ai-block__title">工具参数约束（这次调用允许的参数范围）</div>
            <div v-for="(c, i) in paramConstraintRows" :key="i" class="ai-block__row">
              <code>{{ c.param }}</code> {{ c.op }} <code>{{ c.value }}</code>
            </div>
            <div class="ai-block__hint">同参数多条为「同时满足」；调用方传入的参数必须落在范围内，否则判定为 DENY。</div>
          </div>

          <!-- 配额：配额（仅 Agent 分支出现；普通请求没有该键） -->
          <div v-if="quotaView" class="ai-block">
            <div class="ai-block__title">配额（只读快照，实际扣减以 consume 为准）</div>
            <div class="ai-block__row">
              剩余 <strong>{{ quotaView.remaining }}</strong> / 上限 {{ quotaView.limit }}
              <span v-if="quotaView.wouldExceed"> · 本窗口已用尽</span>
            </div>
            <div class="ai-block__row">
              窗口 {{ quotaView.windowKind || '—' }}，到 {{ quotaView.windowEnd }} 重置
            </div>
            <div class="ai-block__hint">remaining 会随别人并发扣减变化；它只是预测，不是预占。</div>
          </div>

          <!-- 审批闸门：审批工单 -->
          <div v-if="approvalView" class="ai-block ai-block--warn">
            <div class="ai-block__title">需要人工审批（这件事需要人点头，不是无权）</div>
            <div class="ai-block__row">工单号 <code>{{ approvalView.ticketId }}</code></div>
            <div class="ai-block__row">有效期至 {{ approvalView.expiresAt }}</div>
            <div class="ai-block__hint">批准后请重新检查同一个人、同一个对象、同一组参数；结论会变成「允许」。</div>
          </div>

          <!-- 四步编排：执行与重放。DENY / 待审批时按钮不渲染（不是置灰） -->
          <div v-if="showExecute" class="ai-block ai-block--exec">
            <div class="ai-block__title">执行一次（会真的扣减额度并产生副作用）</div>
            <div class="ai-block__row">
              工具 <code>{{ DEMO_TOOL }}</code>，参数 <code>{{ toolInputPreview }}</code>
            </div>
            <div class="exec-row">
              <el-button type="primary" :loading="executionLoading" @click="executeOnce">
                {{ requestId ? '同一 request_id 再执行一次' : '执行一次' }}
              </el-button>
              <span v-if="requestId" class="exec-id">
                request_id <code>{{ requestId }}</code>
                <el-button link type="primary" size="small" @click="copyRequestId">复制</el-button>
              </span>
            </div>
            <div class="ai-block__hint">
              request_id 只在首次点击时生成一次；「再执行一次」复用它 → 网关回放首次结果，
              额度不再扣减、副作用不再发生。
            </div>
          </div>
          <div v-else-if="inputsChanged" class="ai-block ai-block--warn">
            <div class="ai-block__title">左侧输入改过了，请重新「开始检查」再执行</div>
            <div class="ai-block__hint">
              执行必须用与判定完全相同的人员 / Agent / 参数；否则「判定通过」证明不了「这次执行会通过」，
              同一个 request_id 还会重放出上一次的结果。
            </div>
          </div>
          <div v-else-if="result.decision === 'REQUIRE_APPROVAL'" class="ai-block ai-block--warn">
            <div class="ai-block__title">需要审批，批准后重新检查即可执行</div>
            <div class="ai-block__hint">审批通过前不提供执行入口（不是把按钮置灰）。</div>
          </div>

          <div v-if="executionError" class="state-block state-block--error exec-result">
            <div class="state-block__title">执行失败（未自动重试）</div>
            <div class="state-block__desc exec-reason">{{ executionError }}</div>
            <div v-if="executionErrorMeta" class="ai-block__hint">{{ executionErrorMeta }}</div>
          </div>
          <div
            v-else-if="execution"
            class="ai-block ai-block--exec-result"
            :class="{ 'is-replayed': execution.replayed }"
          >
            <div class="ai-block__title">
              执行结果
              <span v-if="execution.replayed" class="exec-badge">重放</span>
            </div>
            <template v-if="execution.decision === 'ALLOW'">
              <div class="ai-block__row">
                扣减：used_after={{ execution.used_after ?? '—' }}　remaining_after={{ remainingAfterText }}
              </div>
              <div class="ai-block__row">重放：{{ execution.replayed ? '是' : '否' }}</div>
              <div class="ai-block__row">工具返回：<code class="exec-json">{{ executionToolResult }}</code></div>
            </template>
            <template v-else>
              <div class="ai-block__row">判定：{{ execution.decision }}（未执行）</div>
              <div class="ai-block__row exec-reason">原因：{{ execution.reason || '—' }}</div>
            </template>
            <div v-if="execution.replayed" class="exec-alert">
              未再次执行，返回的是首次结果：额度没有第二次扣减，副作用也没有第二次发生。
            </div>
            <div v-else-if="execution.decision === 'ALLOW' && execution.remaining_after === null" class="ai-block__hint">
              回包未带 remaining_after（首次执行以 used_after 为准，不补 0）。
            </div>
          </div>

          <dl class="kv">
            <dt>能看的数据范围</dt>
            <dd>{{ filterSummary }}</dd>
            <dt>权限版本</dt>
            <dd>{{ result.policy_version ?? '—' }}</dd>
            <dt>判定任职 / 岗位</dt>
            <dd>
              {{ result.subject_context?.assignment_id || '—' }}
              ·
              {{ result.subject_context?.position_id || '无岗位来源' }}
            </dd>
            <dt>授权来源</dt>
            <dd>
              <span v-if="result.grant_sources?.length">
                {{ result.grant_sources.join(' + ') }}
              </span>
              <span v-else>—（未命中任何来源）</span>
            </dd>
          </dl>

          <div v-if="collectionScopeLine" class="collection-scope">
            <div class="collection-scope__line">
              {{ collectionScopeLine }}
              <TermTooltip
                term="上报 / 可见 / 被隔离过滤"
                definition="上报=集合成员总数；可见=当前身份所属隔离单元内可见的成员；被隔离过滤=属于其它隔离单元的成员（预期行为）。"
                example="集合里有 7 个成员，你的身份在电厂A隔离单元，其中 3 个可见、4 个属于其它单元被过滤——过滤是隔离策略生效，不是数据丢失。"
              />
            </div>
            <div class="collection-scope__hint">
              上报=集合成员总数；可见=当前身份所属隔离单元内可见的成员；被隔离过滤=属于其它隔离单元的成员（预期行为）
            </div>
          </div>

          <div v-if="result.row_filters?.length" class="scope-block">
            <div class="scope-block__title">这条“能看哪些数据”怎么理解</div>
            <table class="data-table">
              <thead>
                <tr><th>数据字段</th><th>规则</th><th>说明</th></tr>
              </thead>
              <tbody>
                <tr v-for="(f, i) in result.row_filters" :key="i">
                  <td>{{ f.field === 'org_path' ? '部门范围' : f.field }}</td>
                  <td>
                    <span :class="{ 'op-unknown': !isKnownRowFilterOp(String(f.op)) }">
                      {{ rowFilterOpLabel(f) }}
                    </span>
                  </td>
                  <td>{{ rowFilterOpMeaning(f) }}</td>
                </tr>
              </tbody>
            </table>
          </div>

          <details class="raw">
            <summary>技术细节（请求 / 原始 reason）</summary>
            <div class="raw__reason">{{ result.reason }}</div>
            <div class="raw__reason">X-Act-As: {{ lastActAs || '（未携带）' }}</div>
            <pre>{{ JSON.stringify(lastRequest, null, 2) }}</pre>
          </details>
        </template>
      </div>
    </div>
  </section>
</template>

<style scoped lang="scss">
.sandbox {
  display: grid;
  grid-template-columns: minmax(380px, 1fr) minmax(440px, 1.1fr);
  gap: 16px;
  align-items: start;
  overflow: auto;
}

.sandbox .card {
  padding: 16px;
}

.card__title {
  font-size: 14px;
  font-weight: 600;
  color: #111827;
  margin-bottom: 14px;
}

.card__actions {
  margin-top: 16px;
}

.field {
  margin-bottom: 12px;

  label {
    display: block;
    font-size: 12px;
    color: #4b5563;
    margin-bottom: 4px;

    em {
      color: #dc2626;
      font-style: normal;
    }
  }
}

.field__hint {
  margin-top: 4px;
  font-size: 11px;
  color: #9ca3af;
  line-height: 1.5;
}

.field__hint--error {
  color: #b91c1c;
}

.field__hint--muted {
  color: #b45309;
}

/* 对象类型 / 对象编号 的子标签：父级「要检查的对象」下面再分两栏，避免两个输入框无标题 */
.sub-label {
  display: block;
  margin-bottom: 4px;
  font-size: 12px;
  color: #4b5563;
}

.sub-label__tag {
  margin-left: 6px;
  padding: 0 6px;
  border-radius: 3px;
  background: #eff6ff;
  color: #2563eb;
  font-size: 11px;
  font-weight: 400;
}

.position-changed {
  margin-top: 6px;
  padding: 6px 10px;
  border: 1px solid #fde68a;
  border-radius: 6px;
  background: #fffbeb;
  color: #92400e;
  font-size: 12px;
}

.field-row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

.preset-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.verdict {
  padding: 14px;
  border-radius: 8px;
  margin-bottom: 12px;

  &.is-allow {
    background: #f0fdf4;
    border: 1px solid #bbf7d0;
  }

  &.is-deny {
    background: #fef2f2;
    border: 1px solid #fecaca;
  }

  /* REQUIRE_APPROVAL：不是拒绝，用黄色区分 */
  &.is-hold {
    background: #fffbeb;
    border: 1px solid #fcd34d;
  }
}

.verdict__decision {
  display: inline-block;
  font-size: 14px;
  font-weight: 700;
  margin-right: 10px;

  .is-allow & {
    color: #15803d;
  }

  .is-deny & {
    color: #b91c1c;
  }
}

.verdict__sentence {
  font-size: 15px;
  font-weight: 600;
  color: #111827;
}

.why-block {
  padding: 10px 12px;
  background: #f8fafc;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  margin-bottom: 14px;
}

.why-block__label {
  font-size: 11px;
  color: #6b7280;
  margin-bottom: 3px;
}

.why-block__text {
  font-size: 13px;
  color: #111827;
  line-height: 1.6;
}

.path {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-bottom: 14px;
}

.path__step {
  display: flex;
  gap: 10px;
}

.path__index {
  flex: 0 0 22px;
  height: 22px;
  border-radius: 11px;
  background: #eff6ff;
  color: #2563eb;
  font-size: 12px;
  line-height: 22px;
  text-align: center;
}

.path__title {
  font-size: 11px;
  color: #6b7280;
}

.path__value {
  font-size: 12px;
  color: #111827;
  line-height: 1.6;
}

.kv {
  display: grid;
  grid-template-columns: 84px 1fr;
  gap: 6px 10px;
  font-size: 12px;
  margin: 0 0 12px;

  dt {
    color: #6b7280;
  }

  dd {
    margin: 0;
    color: #111827;
  }
}

.collection-scope {
  padding: 8px 12px;
  background: #eff6ff;
  border: 1px solid #bfdbfe;
  border-radius: 8px;
  color: #1e40af;
  font-size: 12px;
  margin-bottom: 12px;
}

.collection-scope__line {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.collection-scope__hint {
  margin-top: 4px;
  font-size: 11px;
  line-height: 1.5;
  color: #3b82f6;
}

.op-unknown {
  color: #b91c1c;
  font-weight: 600;
}

.scope-block {
  padding: 10px 12px;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 8px;
  margin-bottom: 12px;
}

.scope-block__title {
  font-size: 12px;
  font-weight: 600;
  color: #92400e;
  margin-bottom: 6px;
}

.scope-block .data-table {
  margin-top: 4px;
}

.raw {
  margin-top: 12px;
  font-size: 12px;

  summary {
    cursor: pointer;
    color: #2563eb;
  }
}

.raw__reason {
  margin-top: 8px;
  color: #374151;
  word-break: break-word;
}

.raw pre {
  margin-top: 8px;
  padding: 10px;
  background: #f8fafc;
  border: 1px solid #e5e7eb;
  border-radius: 6px;
  overflow: auto;
  font-size: 11px;
}

/* AI 演练台：参数约束 / 配额 / 审批 三块（参数约束能力–4 的可见能力） */
.ai-block {
  margin: 14px 0;
  padding: 10px 12px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  background: #fafafa;
}
.ai-block--warn {
  border-color: #fcd34d;
  background: #fffbeb;
}
.ai-block__title {
  font-size: 13px;
  font-weight: 600;
  color: #374151;
  margin-bottom: 6px;
}
.ai-block__row {
  font-size: 13px;
  line-height: 1.75;
  color: #111827;
}
.ai-block__hint {
  margin-top: 6px;
  font-size: 12px;
  color: #9ca3af;
}

/* 四步编排：执行与重放 */
.ai-block--exec {
  border-color: #bfdbfe;
  background: #f8fbff;
}
.exec-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 8px;
}
.exec-id {
  font-size: 12px;
  color: #4b5563;

  code {
    margin: 0 4px;
    word-break: break-all;
  }
}
.exec-result {
  margin: 14px 0;
}
.exec-reason {
  word-break: break-word;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
.ai-block--exec-result {
  border-color: #bbf7d0;
  background: #f0fdf4;

  &.is-replayed {
    border-color: #fcd34d;
    background: #fffbeb;
  }
}
.exec-badge {
  margin-left: 6px;
  padding: 0 6px;
  border-radius: 3px;
  background: #fef3c7;
  color: #92400e;
  font-size: 11px;
  font-weight: 500;
}
.exec-alert {
  margin-top: 8px;
  padding: 8px 10px;
  border: 1px solid #fdba74;
  border-radius: 6px;
  background: #fff7ed;
  color: #9a3412;
  font-size: 12px;
  font-weight: 600;
  line-height: 1.6;
}
.exec-json {
  white-space: pre-wrap;
  word-break: break-all;
}
</style>