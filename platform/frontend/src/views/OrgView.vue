<script setup lang="ts">
/**
 * 组织架构页（对应原型第 1 页）
 *
 * 契约 §2：树是扁平节点列表；§3：详情含负责人 / 多段任职摘要 / 矩阵汇报关系（v1.0 只读）。
 * 设计决策：树只做导航，列表直接读 store 里已加载的 children —— 不为表格再打一次接口。
 */
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import OrgTree from '@/components/OrgTree/index.vue'
import OrgTreeSelect from '@/components/OrgTree/OrgTreeSelect.vue'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import TermTooltip from '@/components/Guidance/TermTooltip.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import { useOrgTreeStore } from '@/stores/orgTree'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { useAuthStore } from '@/stores/auth'
import {
  createOrgUnit,
  createOrgView,
  getOrgAssignmentCounts,
  getOrgAssignments,
  getOrgUnit,
  updateOrgView
} from '@/api'
import { PERMISSIONS, denyReason } from '@/auth/permissions'
import { isAbortError } from '@/utils/error'
import { formatDateRange } from '@/utils/datetime'
import { todayISO } from '@/utils/date'
import { currentTimeParams } from '@/utils/timeParams'
import type {
  MembershipCarrier,
  OrgAssignmentItem,
  OrgNature,
  OrgTreeNode,
  OrgUnitDetail,
  OrgView,
  ReportingType,
  ViewCode
} from '@/types'

const orgStore = useOrgTreeStore()
const tm = useTimeMachineStore()
const auth = useAuthStore()

const natureText: Record<string, string> = {
  EMPLOYMENT: '实际部门',
  VIRTUAL: '虚拟团队',
  HYBRID: '混合部门'
}
const recordText: Record<string, string> = {
  ACTIVE: '当前有效',
  PLANNED: '未来生效',
  SUPERSEDED: '历史版本'
}

const selectedId = ref<string | null>(null)
/** 左侧组织树是否收起（用户反馈：列表区被树挤窄，需要能收） */
const sidebarCollapsed = ref(false)
const keyword = ref('')

const detailVisible = ref(false)
const detail = ref<OrgUnitDetail | null>(null)
/** 当前组织在时点上的任职：来自 authz 的 GET /api/v1/org-assignments（不在 org 详情里） */
const detailAssignments = ref<OrgAssignmentItem[]>([])
const detailLoading = ref(false)
const detailError = ref<string | null>(null)
let detailCtrl: AbortController | null = null

const breadcrumb = computed(() => orgStore.breadcrumb(selectedId.value))

const rows = computed<OrgTreeNode[]>(() => {
  const list = orgStore.childrenOf(selectedId.value)
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return list
  return list.filter(
    (n) => n.org_name.toLowerCase().includes(kw) || n.org_code.toLowerCase().includes(kw)
  )
})

// ---------------------------------------------------------------------------
// 在职人数：authz 的批量计数接口（org 不跨 schema 读任职快照）
//
// 列表一次问「当前页所有节点」，不按行发 N 个请求；详情只查单个节点。
// 结果对每个 id 都有值，取不到时按 0 显示 —— 这个列不允许出现空白单元格。
// ---------------------------------------------------------------------------
const headcounts = ref<Record<string, number>>({})
const headcountLoading = ref(false)
let headcountCtrl: AbortController | null = null

/** 0 是有效值：undefined（还没查到）也按 0 显示，避免列里出现空串。 */
function headcountOf(orgUnitId: string): number {
  return headcounts.value[orgUnitId] ?? 0
}

async function loadHeadcounts(ids: string[]): Promise<void> {
  headcountCtrl?.abort()
  if (ids.length === 0) {
    headcounts.value = {}
    return
  }
  const ctrl = new AbortController()
  headcountCtrl = ctrl
  headcountLoading.value = true
  try {
    const counts = await getOrgAssignmentCounts(ids, currentTimeParams(), ctrl.signal)
    if (headcountCtrl === ctrl) headcounts.value = counts
  } catch (e) {
    // 计数失败不拖垮列表：退回 0，页头仍可正常查看组织
    if (!isAbortError(e) && headcountCtrl === ctrl) headcounts.value = {}
  } finally {
    if (headcountCtrl === ctrl) headcountLoading.value = false
  }
}

// 行集合或时点变化 → 重新批量计数（immediate：首屏也要有值）
// 同时监听 as_known_at：审计视角切换后，人数也必须按"当时记录"重算。
watch(
  () =>
    `${tm.committedAsOf}|${tm.asKnownAt}|${rows.value.map((n) => n.org_unit_id).join(',')}`,
  () => {
    void loadHeadcounts(rows.value.map((n) => n.org_unit_id))
  },
  { immediate: true }
)

const currentName = computed(() =>
  selectedId.value ? orgStore.findNode(selectedId.value)?.org_name ?? '—' : '全部'
)

/** 页头展示视图显示名（来自后端 view_name），不展示编码，也不写死标签。 */
const currentViewName = computed(() => {
  const current = orgStore.views.find((v) => v.view_code === orgStore.viewCode)
  return current?.view_name || orgStore.viewCode || '—'
})

// ---------------------------------------------------------------------------
// 视图管理：新建 / 启停。下拉框与组织树查询共用同一份 org_view_definition。
// ---------------------------------------------------------------------------
const viewManageVisible = ref(false)
const viewSaving = ref(false)
const viewSubmitError = ref('')
const viewSubmitField = ref('')
const viewForm = reactive({
  view_code: '',
  view_name: '',
  allowed_org_natures: ['EMPLOYMENT'] as OrgNature[],
  membership_carrier: 'ASSIGNMENT' as MembershipCarrier,
  participates_in_legal_reporting: false
})
const viewCodeError = computed(() => {
  const code = viewForm.view_code.trim()
  if (!code) return '视图编码必填'
  if (code.length > 32) return '视图编码最长 32 个字符'
  if (!/^[A-Z][A-Z0-9_]*$/.test(code)) {
    return '格式：大写字母开头，只能包含大写字母、数字、下划线，例如 PROJECT'
  }
  return ''
})
const viewFormValid = computed(
  () => !viewCodeError.value && !!viewForm.view_name.trim() && !viewSaving.value
)

function openViewManage(): void {
  viewForm.view_code = ''
  viewForm.view_name = ''
  viewForm.allowed_org_natures = ['EMPLOYMENT']
  viewForm.membership_carrier = 'ASSIGNMENT'
  viewForm.participates_in_legal_reporting = false
  viewSubmitError.value = ''
  viewSubmitField.value = ''
  viewManageVisible.value = true
}

async function submitView(): Promise<void> {
  if (viewCodeError.value) {
    ElMessage.warning(viewCodeError.value)
    return
  }
  if (!viewForm.view_name.trim()) {
    ElMessage.warning('请填写视图名称')
    return
  }
  viewSaving.value = true
  viewSubmitError.value = ''
  viewSubmitField.value = ''
  try {
    const created = await createOrgView({
      view_code: viewForm.view_code.trim(),
      view_name: viewForm.view_name.trim(),
      allowed_org_natures: viewForm.allowed_org_natures,
      membership_carrier: viewForm.membership_carrier,
      participates_in_legal_reporting: viewForm.participates_in_legal_reporting,
      is_active: true
    })
    await orgStore.reloadViews(created.view_code)
    selectedId.value = null
    await orgStore.load(created.view_code, true)
    viewManageVisible.value = false
    ElMessage.success(`视图「${created.view_name}」已创建`)
  } catch (e) {
    // 不吞后端 message：原样展示，并尽量把错误字段带回输入框高亮。
    const err = e as Error & { data?: { invalid_fields?: string[] } }
    viewSubmitError.value = err.message || '新建视图失败'
    viewSubmitField.value = err.data?.invalid_fields?.[0] || ''
    ElMessage.error(viewSubmitError.value)
  } finally {
    viewSaving.value = false
  }
}

async function toggleView(view: OrgView): Promise<void> {
  try {
    await updateOrgView(view.view_code, { is_active: !view.is_active })
    await orgStore.reloadViews(orgStore.viewCode)
    selectedId.value = null
    await orgStore.load(orgStore.viewCode, true)
    ElMessage.success(view.is_active ? `视图「${view.view_name}」已停用` : `视图「${view.view_name}」已启用`)
  } catch (e) {
    ElMessage.error((e as Error).message || '更新视图失败')
  }
}

const createReason = computed(
  () => denyReason(tm.readOnly, auth.can(PERMISSIONS.ORG_CREATE), PERMISSIONS.ORG_CREATE)
)

// 新建部门：HR 只填名称/上级/类型/生效日；编码默认自动生成，放“高级信息”。
const createVisible = ref(false)
const creating = ref(false)
const advancedOpen = ref(false)
const createError = ref('')
const createForm = reactive({
  org_name: '',
  parent_id: '',
  org_nature: 'EMPLOYMENT',
  org_code: '',
  effect_date: todayISO()
})

function autoCode(): string {
  return `DEPT-${Date.now().toString().slice(-6)}`
}

function openCreate(): void {
  createError.value = ''
  createForm.org_name = ''
  createForm.parent_id = selectedId.value ?? ''
  createForm.org_nature = 'EMPLOYMENT'
  createForm.org_code = autoCode()
  createForm.effect_date = todayISO()
  advancedOpen.value = false
  createVisible.value = true
}

async function submitCreate(): Promise<void> {
  const currentView = orgStore.viewCode
  if (!currentView) {
    ElMessage.warning('该租户还没有配置组织视图，无法新建部门')
    return
  }
  if (!createForm.org_name.trim()) {
    ElMessage.warning('请填写部门名称')
    return
  }
  const duplicate = orgStore.nodes.find(
    (n) => n.org_name === createForm.org_name.trim() && n.parent_id === (createForm.parent_id || null)
  )
  if (duplicate) {
    ElMessage.warning('同级下已有同名部门，请确认是否重复')
    return
  }
  creating.value = true
  createError.value = ''
  try {
    await createOrgUnit({
      org_code: createForm.org_code.trim() || autoCode(),
      org_name: createForm.org_name.trim(),
      org_nature: createForm.org_nature as 'EMPLOYMENT' | 'VIRTUAL' | 'HYBRID',
      parent_id: createForm.parent_id || null,
      view_code: currentView,
      effect_date: createForm.effect_date
    })
    ElMessage.success('部门已创建')
    createVisible.value = false
    await orgStore.load(undefined, true)
  } catch (e) {
    // 后端 message 原样落弹窗内联区：用户能看到“当前值/期望格式”，而不是只看到字段名。
    createError.value = (e as Error).message || '创建部门失败'
    ElMessage.error(createError.value)
  } finally {
    creating.value = false
  }
}

function selectNode(node: OrgTreeNode): void {
  selectedId.value = node.org_unit_id
}

function onViewChange(v: ViewCode): void {
  orgStore.viewCode = v
  selectedId.value = null
}

/** 详情走独立 AbortController：不复用 timeMachine.load（单通道会取消主树请求） */
async function fetchDetail(id: string): Promise<void> {
  detailCtrl?.abort()
  const ctrl = new AbortController()
  detailCtrl = ctrl
  detailLoading.value = true
  detailError.value = null
  detailAssignments.value = []
  try {
    // 详情与左树/列表共用同一个时点参数：历史时点下不能看到"今天的部门详情"。
    const time = currentTimeParams()
    // 任职由 authz 单独提供：org 详情接口不返回 assignments（跨域边界）。
    // 在职人数用同一接口的单节点查询（列表是批量，详情是单节点）。
    const [unit, assignments, counts] = await Promise.all([
      getOrgUnit(id, time, ctrl.signal),
      // 任职查询失败不拖垮部门详情：列表退回空态，页头仍可查看组织本身
      getOrgAssignments(id, time, ctrl.signal).catch(() => [] as OrgAssignmentItem[]),
      // 计数失败同样不拖垮详情；缺值按 0 显示（与列表一致）
      getOrgAssignmentCounts([id], time, ctrl.signal).catch(
        () => ({}) as Record<string, number>
      )
    ])
    detail.value = { ...unit, headcount: counts[id] ?? 0 }
    detailAssignments.value = assignments
  } catch (e) {
    if (!isAbortError(e)) detailError.value = (e as Error).message
  } finally {
    if (detailCtrl === ctrl) detailLoading.value = false
  }
}

async function openDetail(node: OrgTreeNode): Promise<void> {
  detailVisible.value = true
  await fetchDetail(node.org_unit_id)
}

const statusText: Record<string, string> = { NORMAL: '正常', FROZEN: '冻结', DISSOLVED: '已撤销' }
const statusClass: Record<string, string> = {
  NORMAL: 'badge--green',
  FROZEN: 'badge--amber',
  DISSOLVED: 'badge--gray'
}
const reportingLabel: Record<ReportingType, string> = {
  SOLID: '实线',
  DOTTED_FUNCTIONAL: '虚线（条线）',
  MATRIX: '矩阵'
}

onBeforeUnmount(() => detailCtrl?.abort())
</script>

<template>
  <div class="orgpage" :class="{ 'orgpage--collapsed': sidebarCollapsed }">
    <aside class="orgpage__side">
      <!-- 收起时用 visibility + 0 宽彻底隐藏树内容：只留一条窄轨和展开按钮，
           不再出现被裁剪的半个节点名/工具栏（用户反馈的"残留一个字"） -->
      <div class="orgpage__tree">
        <OrgTree
          :view-code="orgStore.viewCode"
          :selected-id="selectedId"
          height="100%"
          @select="selectNode"
          @update:view-code="onViewChange"
        />
      </div>

      <!-- 收起/展开放在侧栏底部（用户反馈：浮在右边缘的按钮碍事） -->
      <button
        class="orgpage__collapse"
        type="button"
        :aria-label="sidebarCollapsed ? '展开组织树' : '收起组织树'"
        :aria-expanded="!sidebarCollapsed"
        :title="sidebarCollapsed ? '展开组织树' : '收起组织树'"
        @click="sidebarCollapsed = !sidebarCollapsed"
      >
        <span v-if="sidebarCollapsed" class="orgpage__collapse-icon">»</span>
        <span v-else class="orgpage__collapse-text">« 收起</span>
      </button>
    </aside>

    <section class="page">
      <div class="page__header">
        <div class="page__heading">
          <h1 class="page__title">
            部门管理
            <TermTooltip
              term="组织节点"
              definition="一个可以被授权的单位，可以是集团、电厂、部门、车间、班组或虚拟团队。"
              example="某电厂·燃料部是一个组织节点；权限可以挂在它身上。"
            />
          </h1>
          <div class="page__desc">
            <template v-if="breadcrumb.length">
              <span v-for="(b, i) in breadcrumb" :key="b.org_unit_id">
                <a class="crumb" @click="selectedId = b.org_unit_id">{{ b.org_name }}</a>
                <span v-if="i < breadcrumb.length - 1" class="crumb__sep">/</span>
              </span>
            </template>
            <template v-else>未选择节点时展示根节点下的部门</template>
            <span class="page__desc-sep">·</span>
            {{ tm.committedAsOf }} 时点 · 视图 {{ currentViewName }} · 权限版本
            {{ orgStore.policyVersion }}
            <span v-if="tm.readOnly" class="readonly-tag">只读</span>
          </div>
        </div>
        <div class="page__actions">
          <el-button size="small" @click="openViewManage">视图管理</el-button>
          <el-tooltip :content="createReason || '新建部门（需后端就绪）'" placement="bottom">
            <span>
              <el-button
                size="small"
                type="primary"
                :disabled="!!createReason || !orgStore.hasViews"
                @click="openCreate"
              >
                + 新建部门
              </el-button>
            </span>
          </el-tooltip>
        </div>
      </div>

      <PageIntro>
        <template #problem>
          解决“组织长什么样、权限挂在哪个单位上”。调岗、拆分或合并后，各系统不用再各自维护一份部门表。
        </template>
        <template #concept>
          页面里的每个组织节点都是可以被授权的单位（集团、电厂、部门、班组或虚拟团队）；每个节点还归属一个
          <TermTooltip
            term="隔离单元"
            definition="决定“谁能看见谁”的硬边界，不是权限。越界默认拒绝，穿透需要单独授权并留痕。"
            example="A 厂的人默认看不到 B 厂的数据，哪怕他有查看权限。"
          />，决定谁能看见谁。
        </template>
        <template #caution>
          组织节点不是通讯录里的一行字；组织树会随时间点变化，操作前先确认页头时点，历史时点下只能查看。
        </template>
      </PageIntro>

      <div class="page__body">
        <div class="card org-table-card">
        <div class="table-toolbar">
          <span class="table-toolbar__title">{{ currentName }} 的下级部门</span>
          <el-input
            v-model="keyword"
            size="small"
            placeholder="搜索名称/编码"
            clearable
            style="width: 200px; margin-left: auto"
          />
        </div>

        <div v-if="tm.skeleton" class="skeleton-list">
          <div v-for="i in 5" :key="i" class="skeleton-row skeleton-shimmer" />
        </div>

        <div v-else-if="orgStore.error" class="state-block state-block--error">
          <div class="state-block__title">部门列表加载失败</div>
          <div class="state-block__desc">{{ orgStore.error }}</div>
          <el-button size="small" @click="orgStore.load(undefined, true)">重试</el-button>
        </div>

        <EmptyState
          v-else-if="rows.length === 0"
          title="这个节点下还没有下级部门"
          reason="可能是当前时点该节点刚创建、还没有下级，或者搜索关键词把结果过滤掉了。"
          next="先确认页头时点；需要新建时点右上角「+ 新建部门」，或换个关键词再查。"
        />

        <table v-else class="data-table">
          <thead>
            <tr>
              <th>部门名称</th>
              <th>编码</th>
              <th>部门类型</th>
              <th>状态</th>
              <th :title="headcountLoading ? '正在加载在职人数…' : '当前有效任职数'">在职人数</th>
              <th>法人</th>
              <th style="width: 120px">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="n in rows" :key="n.org_unit_id">
              <td>
                <a class="link" @click="selectNode(n)">{{ n.org_name }}</a>
                <span v-if="n.record_status === 'PLANNED'" class="badge badge--gray">计划态</span>
                <span v-if="n.is_readonly" class="readonly-tag">只读</span>
              </td>
              <td>{{ n.org_code }}</td>
              <td><span class="badge badge--blue">{{ natureText[n.org_nature] || n.org_nature }}</span></td>
              <td>
                <span class="badge" :class="statusClass[n.lifecycle_status]">
                  {{ statusText[n.lifecycle_status] }}
                </span>
              </td>
              <td>{{ headcountOf(n.org_unit_id) }}</td>
              <td>{{ n.legal_entity_name || '—' }}</td>
              <td>
                <a class="link" @click="openDetail(n)">详情</a>
                <el-tooltip
                  :content="
                    n.is_readonly
                      ? '该节点在当前时点为只读'
                      : createReason || '编辑（仅允许改名称、法人、扩展信息）'
                  "
                  placement="top"
                >
                  <span class="link link--muted">编辑</span>
                </el-tooltip>
              </td>
            </tr>
          </tbody>
        </table>
        </div>
      </div>
    </section>

    <!-- 详情：矩阵汇报关系 v1.0 只读（编辑推 v1.1，G-13） -->
    <el-dialog v-model="createVisible" title="新建部门" width="540px">
      <el-alert
        v-if="createError"
        class="org-form-alert"
        type="error"
        :closable="true"
        show-icon
        :title="createError"
        @close="createError = ''"
      />
      <el-form label-width="96px" label-position="left">
        <el-form-item label="部门名称" required>
          <el-input v-model="createForm.org_name" maxlength="200" placeholder="例如 华东销售部" />
        </el-form-item>
        <el-form-item label="上级部门">
          <OrgTreeSelect
            v-model="createForm.parent_id"
            :view-code="orgStore.viewCode"
            placeholder="不选 = 顶级部门"
          />
        </el-form-item>
        <el-form-item label="部门类型">
          <el-select v-model="createForm.org_nature" style="width: 100%">
            <el-option label="实际部门" value="EMPLOYMENT" />
            <el-option label="虚拟团队" value="VIRTUAL" />
            <el-option label="混合部门" value="HYBRID" />
          </el-select>
        </el-form-item>
        <el-form-item label="生效日期">
          <el-date-picker v-model="createForm.effect_date" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-collapse v-model="advancedOpen">
          <el-collapse-item title="高级信息（编码由系统自动生成）" name="advanced">
            <el-form-item label="部门编码">
              <el-input v-model="createForm.org_code" placeholder="自动生成，可修改" />
            </el-form-item>
            <div class="org-form-hint">编码创建后不可修改；如无特殊要求，保持自动生成即可。</div>
          </el-collapse-item>
        </el-collapse>
      </el-form>
      <template #footer>
        <el-button size="small" @click="createVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="creating" @click="submitCreate">创建部门</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="detailVisible" title="部门详情" size="560px">
      <div v-if="detailLoading" class="skeleton-list">
        <div v-for="i in 6" :key="i" class="skeleton-row skeleton-shimmer" />
      </div>
      <div v-else-if="detailError" class="state-block state-block--error">
        <div class="state-block__title">详情加载失败</div>
        <div class="state-block__desc">{{ detailError }}</div>
        <el-button size="small" @click="selectedId && fetchDetail(selectedId)">重试</el-button>
      </div>
      <template v-else-if="detail">
        <el-descriptions :column="1" size="small" border>
          <el-descriptions-item label="名称">{{ detail.org_name }}</el-descriptions-item>
          <el-descriptions-item label="编码">{{ detail.org_code }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            {{ statusText[detail.lifecycle_status] }} · {{ recordText[detail.record_status] || detail.record_status }}
          </el-descriptions-item>
          <el-descriptions-item label="部门类型">{{ natureText[detail.org_nature] || detail.org_nature }}</el-descriptions-item>
          <el-descriptions-item label="层级路径">
            <code>{{ detail.path || '—' }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="法人">{{ detail.legal_entity_name || '—' }}</el-descriptions-item>
          <el-descriptions-item label="负责人">
            {{ detail.leader ? `${detail.leader.party_name}（${detail.leader.party_id}）` : '未指定' }}
          </el-descriptions-item>
          <el-descriptions-item label="在职人数">{{ detail.headcount ?? 0 }}</el-descriptions-item>
          <el-descriptions-item label="生效区间">
            {{ formatDateRange(detail.valid_from, detail.valid_to) }}
          </el-descriptions-item>
        </el-descriptions>

        <h4 class="drawer__section">多段任职（只读）</h4>
        <table class="mini-table">
          <thead>
            <tr><th>人员</th><th>岗位</th><th>主任职</th><th>生效区间</th></tr>
          </thead>
          <tbody>
            <tr v-for="a in detailAssignments" :key="a.assignment_id">
              <td>{{ a.party_name || a.party_id }}</td>
              <td>{{ a.position_name || '未设岗位' }}</td>
              <td>{{ a.is_primary ? '是' : '' }}</td>
              <td>{{ formatDateRange(a.valid_from, a.valid_to) }}</td>
            </tr>
            <tr v-if="!detailAssignments.length">
              <td colspan="4" class="mini-table__empty">暂无任职记录</td>
            </tr>
          </tbody>
        </table>

        <h4 class="drawer__section">矩阵汇报关系（只读）</h4>
        <table class="mini-table">
          <thead>
            <tr><th>关系类型</th><th>下级</th><th>上级</th></tr>
          </thead>
          <tbody>
            <tr v-for="r in detail.reporting || []" :key="r.relationship_id">
              <td>
                <span class="badge" :class="r.relationship_type === 'SOLID' ? 'badge--green' : 'badge--amber'">
                  {{ reportingLabel[r.relationship_type] }}
                </span>
              </td>
              <td>{{ r.subordinate_name }}</td>
              <td>{{ r.superior_name }}</td>
            </tr>
            <tr v-if="!(detail.reporting || []).length">
              <td colspan="3" class="mini-table__empty">无汇报关系</td>
            </tr>
          </tbody>
        </table>

        <el-alert
          class="drawer__note"
          type="info"
          :closable="false"
          show-icon
          title="矩阵汇报关系本期只读：编辑将在后续版本通过独立的汇报线工单完成"
        />
      </template>
    </el-drawer>

    <!-- 视图管理：视图编码 + 显示名 + 启停。下拉框与组织树都从这里取数，不在前端写死。 -->
    <el-dialog v-model="viewManageVisible" title="组织视图管理" width="720px">
      <div class="view-manage__hint">
        视图编码创建后不可修改；停用仍有组织节点的视图会被拒绝，避免组织树静默变空。
        历史遗留的非法编码（如中文）可用 <code>sql/repair-invalid-view-code.sql</code> 修复后再刷新。
      </div>
      <table class="mini-table">
        <thead>
          <tr><th>显示名</th><th>编码</th><th>允许的组织性质</th><th>状态</th><th style="width: 88px">操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="v in orgStore.views" :key="v.view_code">
            <td>{{ v.view_name }}</td>
            <td><code>{{ v.view_code }}</code></td>
            <td>{{ (v.allowed_org_natures || []).map((n) => natureText[n] || n).join('、') || '—' }}</td>
            <td>
              <span class="badge" :class="v.is_active ? 'badge--green' : 'badge--gray'">
                {{ v.is_active ? '启用' : '已停用' }}
              </span>
            </td>
            <td>
              <a class="link" @click="toggleView(v)">{{ v.is_active ? '停用' : '启用' }}</a>
            </td>
          </tr>
          <tr v-if="!orgStore.views.length">
            <td colspan="5" class="mini-table__empty">还没有配置任何组织视图</td>
          </tr>
        </tbody>
      </table>

      <h4 class="drawer__section">新建视图</h4>
      <el-alert
        v-if="viewSubmitError"
        class="org-form-alert"
        type="error"
        :closable="true"
        show-icon
        :title="viewSubmitError"
        @close="viewSubmitError = ''"
      />
      <el-form label-width="128px" label-position="left">
        <el-form-item
          label="视图编码"
          required
          :error="viewCodeError || undefined"
          :class="{ 'org-form-item--error': viewSubmitField === 'view_code' }"
        >
          <el-input
            v-model="viewForm.view_code"
            placeholder="例如 PROJECT"
            maxlength="32"
            show-word-limit
            :class="{ 'is-invalid': !!viewCodeError }"
          />
          <div v-if="!viewCodeError" class="org-form-hint">
            大写字母开头，只能包含大写字母、数字、下划线，例如 PROJECT。
          </div>
        </el-form-item>
        <el-form-item label="视图名称" required>
          <el-input v-model="viewForm.view_name" placeholder="例如 项目矩阵架构" maxlength="200" />
        </el-form-item>
        <el-form-item label="允许的组织性质">
          <el-select v-model="viewForm.allowed_org_natures" multiple style="width: 100%">
            <el-option label="实际部门" value="EMPLOYMENT" />
            <el-option label="虚拟团队" value="VIRTUAL" />
            <el-option label="混合部门" value="HYBRID" />
          </el-select>
        </el-form-item>
        <el-form-item label="成员载体">
          <el-select v-model="viewForm.membership_carrier" style="width: 100%">
            <el-option label="任职（ASSIGNMENT）" value="ASSIGNMENT" />
            <el-option label="虚拟成员（ORG_MEMBERSHIP）" value="ORG_MEMBERSHIP" />
            <el-option label="两者皆可（BOTH）" value="BOTH" />
          </el-select>
        </el-form-item>
        <el-form-item label="参与法人合并报表">
          <el-switch v-model="viewForm.participates_in_legal_reporting" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="viewManageVisible = false">关闭</el-button>
        <el-button
          size="small"
          type="primary"
          :loading="viewSaving"
          :disabled="!viewFormValid"
          @click="submitView"
        >
          创建视图
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped lang="scss">
.orgpage {
  display: flex;
  flex: 1;
  min-height: 0;
}

.orgpage__side {
  width: var(--orgauth-sidebar-w);
  flex: none;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: #fff;
  border-right: 1px solid #e5e7eb;
  overflow: hidden;
  transition: width 0.18s ease;
}

.orgpage__tree {
  flex: 1;
  min-height: 0;
  display: flex;
}

/* 收起后只留一条窄轨，窄轨上那个按钮负责展开 */
.orgpage--collapsed .orgpage__side {
  width: 28px;
}

/*
 * 折叠态：树内容必须"不参与绘制"。
 * 只靠外层 width + overflow 裁剪仍会漏出半个节点名/工具栏，因此：
 *   - flex-basis/width 归零，避免占据 28px 轨道；
 *   - visibility: hidden 保证任何文字、图标、边框都不再绘制；
 *   - 不使用 display:none（Element Plus 的 select 在隐藏-恢复时会抛 vnode 异常）。
 */
.orgpage--collapsed .orgpage__tree {
  flex: 0 0 0;
  width: 0;
  min-width: 0;
  overflow: hidden;
  visibility: hidden;
  pointer-events: none;
}

.orgpage__collapse {
  flex: none;
  height: 28px;
  padding: 0;
  border: 0;
  border-top: 1px solid #eef0f3;
  background: #fafbfc;
  color: #6b7280;
  font-size: 12px;
  line-height: 26px;
  cursor: pointer;
  overflow: hidden;
  white-space: nowrap;

  &:hover {
    color: #1d4ed8;
    background: #f1f5f9;
  }
}

.orgpage--collapsed .orgpage__collapse {
  height: 100%;
  border-top: 0;
  font-size: 14px;
  line-height: 1;
}

.orgpage__collapse-icon {
  display: block;
  width: 100%;
  text-align: center;
}

.orgpage__collapse-text {
  display: block;
  width: 100%;
  text-align: center;
}

.page__desc-sep {
  margin: 0 6px;
  color: #d1d5db;
}

.crumb {
  color: #2563eb;
  cursor: pointer;
}

.crumb__sep {
  margin: 0 4px;
  color: #9ca3af;
}

.table-toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
}

/* 表格区必须有白色卡片底：否则 .data-table 直接落在灰页面上，
   表头浅灰与页面背景糊在一起（用户 2026-11-10 反馈）。与角色权限页 .card 一致。 */
.org-table-card {
  padding: 16px;
}

.org-form-hint {
  color: #9ca3af;
  font-size: 12px;
  padding-left: 96px;
}

.org-form-hint--error {
  color: #dc2626;
}

.org-form-alert {
  margin-bottom: 12px;
}

.org-form-item--error :deep(.el-input__wrapper),
.org-form-item--error :deep(.el-input__wrapper.is-focus) {
  box-shadow: 0 0 0 1px #dc2626 inset;
}

:deep(.el-input.is-invalid .el-input__wrapper) {
  box-shadow: 0 0 0 1px #dc2626 inset;
}

.view-manage__hint {
  margin-bottom: 12px;
  color: #6b7280;
  font-size: 12px;
  line-height: 1.6;
}

.table-toolbar__title {
  font-size: 13px;
  color: #4b5563;
}

.link {
  color: #2563eb;
  cursor: pointer;
  margin-right: 12px;
}

.link--muted {
  color: #9ca3af;
  cursor: not-allowed;
}

.skeleton-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.skeleton-row {
  height: 14px;
  border-radius: 4px;
}

.drawer__section {
  margin: 18px 0 8px;
  font-size: 13px;
  color: #374151;
}

.mini-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;

  th,
  td {
    padding: 6px 8px;
    border-bottom: 1px solid #f3f4f6;
    text-align: left;
  }

  th {
    color: #6b7280;
    font-weight: 500;
    background: #f9fafb;
  }
}

.mini-table__empty {
  text-align: center;
  color: #9ca3af;
  padding: 12px 0;
}

.drawer__note {
  margin-top: 16px;
}
</style>
