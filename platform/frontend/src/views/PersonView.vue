<script setup lang="ts">
/**
 * 人员管理（V1.0）
 *
 * “入、转、调、离”四类操作在本页收口：
 *  - 入职 / 改名 / 离职；
 *  - 调岗：一个弹窗 + 一个编排接口，后端同事务结束旧主职、新建任职，
 *    并同步回填 authz 快照，保证 /check 立即按新任职判定。
 *
 * 调岗语义上仍然是“旧任职结束 + 新任职开始”，两条记录都保留（双时态），
 * 而不是把 org_unit_id 原地改掉——后者会让历史任职从时间轴上消失。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createPerson,
  getOrgTree,
  getPartyAssignments,
  listEnabledPositions,
  listPersonsPage,
  offboardPerson,
  transferPerson,
  updatePerson
} from '@/api'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import OrgTreeSelect from '@/components/OrgTree/OrgTreeSelect.vue'
import TermTooltip from '@/components/Guidance/TermTooltip.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import type { ManagedPosition, OrgTreeNode, PartyAssignmentItem, PersonRow } from '@/types'
import { useAuthStore } from '@/stores/auth'
import { useOrgTreeStore } from '@/stores/orgTree'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { PERMISSIONS, denyReason } from '@/auth/permissions'
import { todayISO } from '@/utils/date'
import { formatDateRange } from '@/utils/datetime'
import { formatErrorDetail } from '@/utils/error'
import { assignmentTimeParams } from '@/utils/timeParams'

const auth = useAuthStore()
const orgStore = useOrgTreeStore()
const tm = useTimeMachineStore()

const rows = ref<PersonRow[]>([])
const orgNodes = ref<OrgTreeNode[]>([])
const loading = ref(false)
const error = ref<string | null>(null)
const keyword = ref('')

/**
 * 真分页：每页条数与总数都来自后端（`{items,total,page,size}`），
 * 页面只持有一页数据，5000 人时首页也只取 20 条。
 */
const pageSize = ref(20)
const total = ref(0)
const page = ref(1)
const pagedRows = computed(() => rows.value)

const createVisible = ref(false)
const editVisible = ref(false)
const saving = ref(false)
const editTarget = ref<PersonRow | null>(null)
const editName = ref('')

const form = reactive({
  party_code: '',
  name: '',
  org_unit_id: '',
  position_id: ''
})

/**
 * ADR-019：岗位是「按组织过滤的下拉」，不再自由文本。
 * 入职/调岗都复用同一个加载函数；组织切换后旧岗位立即清空，避免把 A 厂岗位挂到 B 厂任职上
 * （后端写入侧守卫也会以"岗位所属组织与任职组织不一致" 400 兜底）。
 */
const createPositions = ref<ManagedPosition[]>([])
const createPositionsLoading = ref(false)
const transferPositions = ref<ManagedPosition[]>([])
const transferPositionsLoading = ref(false)

async function loadPositions(
  orgUnitId: string,
  target: typeof createPositions,
  loading: typeof createPositionsLoading
): Promise<void> {
  target.value = []
  if (!orgUnitId) return
  loading.value = true
  try {
    target.value = await listEnabledPositions(orgUnitId)
  } catch {
    target.value = []
  } finally {
    loading.value = false
  }
}

function onFormOrgChange(): void {
  form.position_id = ''
  void loadPositions(form.org_unit_id, createPositions, createPositionsLoading)
}

function onTransferOrgChange(): void {
  transferForm.position_id = ''
  void loadPositions(
    transferForm.target_org_unit_id,
    transferPositions,
    transferPositionsLoading
  )
}

// ---------------------------------------------------------------- 调岗
const transferVisible = ref(false)
const transferSaving = ref(false)
const transferTarget = ref<PersonRow | null>(null)
const transferForm = reactive({
  target_org_unit_id: '',
  position_id: '',
  effective_date: todayISO(),
  keep_old_assignment: false
})
const transferFromOrg = computed(() =>
  transferTarget.value
    ? orgCellName(transferTarget.value.primary_org_unit_id, transferTarget.value.primary_org_unit_name)
    : '—'
)
/** 调岗目标不能是当前主部门：同组织调动通常没有业务意义，也容易让人误以为"改个名字"。 */
const transferExcludeIds = computed(() =>
  transferTarget.value?.primary_org_unit_id ? [transferTarget.value.primary_org_unit_id] : []
)

/**
 * 写权限必须叠加"非历史时点"：历史/未来时点全站只读。
 * 早期只判断 auth.can(...)，历史时点下按钮仍可点，属于契约违规（写接口本不该被调用）。
 */
const canCreate = computed(() => !tm.readOnly && auth.can(PERMISSIONS.ORG_CREATE))
const canManage = computed(() => !tm.readOnly && auth.can(PERMISSIONS.ORG_UPDATE))
const writeDeniedReason = computed(() => denyReason(tm.readOnly, auth.can(PERMISSIONS.ORG_UPDATE), PERMISSIONS.ORG_UPDATE))


const orgOptions = computed(() =>
  [...orgNodes.value]
    .sort((a, b) => a.depth - b.depth)
    .map((n) => ({
      value: n.org_unit_id,
      label: `${'　'.repeat(Math.max(0, n.depth - 1))}${n.org_name}`
    }))
)

function orgName(id: string | null): string {
  if (!id) return '未任职'
  return orgNodes.value.find((n) => n.org_unit_id === id)?.org_name ?? id
}

/**
 * 组织显示名称：**后端返回的名称优先**。
 *
 * 2026-11-19 修复（虚机实测）：原先“主要部门”和“任职历史”都靠 `orgName()` 在
 * 「当前视图的组织树」里反查；切到 FUNCTIONAL / 新建空视图时树里没有这些节点，
 * 就会回落显示 `OU-PLANTA-FUEL` / `OU-PLANTB-MAINT` 这类编码。
 * 现在名称由后端（ADR-013 R12/R13）补齐；真的拿不到时才回退 id，并用 title 说明原因。
 */
function orgCellName(id: string | null, name?: string | null): string {
  if (name) return name
  if (id) return id
  return '未任职'
}

/** 有名称时把编码作为次要信息悬浮提示；只有编码时明确告知“当前视图没有名称”。 */
function orgCellTitle(id: string | null, name?: string | null): string {
  if (!id) return '该人员当前没有主职任职'
  if (name) return `${name}（${id}）`
  return `后端未返回组织名称，回退显示组织 ID：${id}`
}

async function load(): Promise<void> {
  loading.value = true
  error.value = null
  try {
    // 组织选项的视图来自 org_view_definition；没有启用视图时只展示人员，不发 org-tree。
    await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    const [peoplePage, tree] = await Promise.all([
      listPersonsPage({
        keyword: keyword.value.trim(),
        page: page.value,
        size: pageSize.value
      }),
      viewCode ? getOrgTree({ view_code: viewCode }) : Promise.resolve(null)
    ])
    rows.value = peoplePage.items ?? []
    total.value = Number(peoplePage.total) || 0
    // 后端会回显归一后的 page：删到空页时后端可能早就没有这一页，回到第 1 页重取
    if (rows.value.length === 0 && page.value > 1) {
      page.value = 1
      await load()
      return
    }
    orgNodes.value = tree?.nodes ?? []
  } catch (e) {
    error.value = formatErrorDetail(e, '人员加载失败')
    rows.value = []
    total.value = 0
  } finally {
    loading.value = false
  }
}

/** 翻页：只请求当前页（服务端分页），不再重新拉全量 */
function onPageChange(current: number): void {
  page.value = current
  void load()
}

/** 改每页条数属于"新列表"，回到第 1 页重取 */
function onPageSizeChange(size: number): void {
  pageSize.value = size
  page.value = 1
  void load()
}

/** 搜索是"新列表"，必须回到第 1 页，否则会停在旧页码的空白页 */
function search(): void {
  page.value = 1
  void load()
}

function openCreate(): void {
  form.party_code = autoPersonCode()
  form.name = ''
  form.org_unit_id = ''
  form.position_id = ''
  createPositions.value = []
  createVisible.value = true
}

function autoPersonCode(): string {
  const date = todayISO().replace(/-/g, '')
  const used = new Set(rows.value.map((r) => r.party_code))
  for (let i = 1; i < 1000; i++) {
    const code = `EMP-${date}-${String(i).padStart(3, '0')}`
    if (!used.has(code)) return code
  }
  return `EMP-${Date.now()}`
}

async function submitCreate(): Promise<void> {
  if (!form.party_code.trim() || !form.name.trim()) {
    ElMessage.warning('工号和姓名必填')
    return
  }
  if (rows.value.some((r) => r.party_code === form.party_code.trim())) {
    ElMessage.warning('工号已存在，请换一个')
    return
  }
  const sameName = rows.value.filter((r) => r.name === form.name.trim())
  if (sameName.length) {
    try {
      await ElMessageBox.confirm(
        `已有 ${sameName.length} 位同名人员，确认不是重复建档吗？`,
        '同名人员提醒',
        { type: 'warning', confirmButtonText: '继续创建', cancelButtonText: '再检查一下' }
      )
    } catch {
      return
    }
  }
  saving.value = true
  try {
    await createPerson({
      party_code: form.party_code.trim(),
      name: form.name.trim(),
      org_unit_id: form.org_unit_id || undefined,
      // ADR-019 T3：只传 position_id；空 = 无岗位授权来源（零隐式继承）
      position_id: form.position_id || undefined,
      assignment_type: form.org_unit_id ? 'PRIMARY' : undefined
    })
    ElMessage.success('人员已创建')
    createVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '创建失败')
  } finally {
    saving.value = false
  }
}

function openEdit(row: PersonRow): void {
  editTarget.value = row
  editName.value = row.name
  editVisible.value = true
}

async function submitEdit(): Promise<void> {
  if (!editTarget.value || !editName.value.trim()) return
  saving.value = true
  try {
    await updatePerson(editTarget.value.party_id, { name: editName.value.trim() })
    ElMessage.success('姓名已更新')
    editVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '更新失败')
  } finally {
    saving.value = false
  }
}

function openTransfer(row: PersonRow): void {
  transferTarget.value = row
  transferForm.target_org_unit_id = ''
  transferForm.position_id = ''
  transferPositions.value = []
  transferForm.effective_date = todayISO()
  transferForm.keep_old_assignment = false
  transferVisible.value = true
}

async function submitTransfer(): Promise<void> {
  if (!transferTarget.value) return
  if (!transferForm.target_org_unit_id) {
    ElMessage.warning('请选择新部门')
    return
  }
  if (!transferForm.effective_date) {
    ElMessage.warning('请选择生效日期')
    return
  }
  transferSaving.value = true
  try {
    const result = await transferPerson(transferTarget.value.party_id, {
      target_org_unit_id: transferForm.target_org_unit_id,
      position_id: transferForm.position_id || undefined,
      effective_date: transferForm.effective_date,
      keep_old_assignment: transferForm.keep_old_assignment
    })
    transferVisible.value = false
    if (result.authz_snapshot_synced) {
      ElMessage.success(
        transferForm.keep_old_assignment
          ? '已新增兼职任职，旧主职保留'
          : '调岗已生效，旧任职已结束，权限已按新任职重算'
      )
    } else {
      ElMessage.warning(
        '调岗已提交，但 authz 快照回填失败；/check 可能仍按旧任职判定，请重跑快照回填。'
      )
    }
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '调岗失败')
  } finally {
    transferSaving.value = false
  }
}

async function offboard(row: PersonRow): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认 ${row.name} 离职？会结束其全部当前任职并停用人员档案，历史版本保留。`,
      '人员离职',
      { type: 'warning', confirmButtonText: '确认离职', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await offboardPerson(row.party_id)
    ElMessage.success('已办理离职')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '离职办理失败')
  }
}

// ---------------------------------------------------------------- 任职历史（验收 #22）
/**
 * 人员任职历史（含已结束）：只读，复用 GET /parties/{id}/assignments。
 * 调岗后旧任职只闭合、不删除，所以这里能看到「旧任职仍可见为历史」。
 *
 * 2026-11-19 修复：早期这里**不传 asOf**，即使顶部时光机显示"历史时点"，
 * 任职历史弹窗拿到的仍是"今天"的任职 —— 用户选完时间完全没生效（真 bug）。
 * 现在显式传 as_of，并让弹窗标题带上时点，避免"看的是哪一天"靠猜。
 */
const historyVisible = ref(false)
const historyLoading = ref(false)
const historyError = ref('')
const historyTarget = ref<PersonRow | null>(null)
const historyItems = ref<PartyAssignmentItem[]>([])
/** 「共 N 条（当前生效 M 条）」：M 按弹窗当前时点判定的 ACTIVE 条数。 */
const historyActiveCount = computed(
  () => historyItems.value.filter((i) => i.status === 'ACTIVE').length
)

async function openHistory(row: PersonRow): Promise<void> {
  historyTarget.value = row
  historyItems.value = []
  historyError.value = ''
  historyVisible.value = true
  historyLoading.value = true
  try {
    // 传业务时点：历史时点下返回"那天生效"的任职（未开始的任职不会出现，已结束的标 ENDED）
    // 任职列表参数名是 asOf（authz 契约），映射统一收在 utils/timeParams，
    // 值仍是时光机 store 的 committed as_of，因此与组织树是同一个时点。
    historyItems.value = await getPartyAssignments(
      row.party_id,
      assignmentTimeParams().asOf
    )
  } catch (e) {
    historyError.value = formatErrorDetail(e, '任职历史加载失败')
  } finally {
    historyLoading.value = false
  }
}

onMounted(load)

/**
 * 时光机落定（committedAsOf / as_known_at 变化）后必须重拉：
 * 2026-11-19 虚机实测，切到 2021 后组织树已变、人员列表仍是今天 14 人。
 */
watch(
  () => tm.contextKey,
  () => {
    page.value = 1
    void load()
  }
)
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">
          人员管理
          <TermTooltip
            term="任职"
            definition="一个人在某段时间、某个组织里担任某个岗位；有开始和结束时间，一人可有多条。"
            example="张伟在 2024-01 至 2025-03 担任某电厂燃料部主任，不是“他属于燃料部”。"
          />
        </h1>
        <div class="page__desc">
          人员档案 + 当前主职
          <span class="page__desc-sep">·</span>
          <span :class="{ 'time-point--history': tm.readOnly }">
            {{ tm.committedAsOf }} 时点{{ tm.readOnly ? '（历史）' : '（实时）' }}
          </span>
          <span v-if="tm.readOnly" class="page__desc-hint">
            列表与「任职历史」都按该时点回溯：当时没有任职的人不会出现
          </span>
          <span v-if="tm.readOnly" class="readonly-tag">只读</span>
        </div>
      </div>
      <div class="page__actions">
        <el-tooltip :content="canCreate ? '新建人员档案' : writeDeniedReason" placement="bottom">
          <span>
            <el-button size="small" type="primary" :disabled="!canCreate" @click="openCreate">
              + 新增人员
            </el-button>
          </span>
        </el-tooltip>
      </div>
    </div>

    <PageIntro>
      <template #problem>
        查一个人有哪些任职、每段任职从什么时候到什么时候，以及他现在的主要部门。
      </template>
      <template #concept>
        系统记的是“某人在某段时间担任某岗位、隶属某组织”，不是“他属于某部门”；一个人可以同时有多条任职。
      </template>
      <template #caution>
        新增、改名、调岗、离职都在本页完成。调岗会结束旧主职并新建任职，两条记录都保留；旧部门上的角色授权随旧任职失效，/check 会立即按新任职判定。
      </template>
    </PageIntro>

    <div class="page__body">
      <el-alert
        class="page__alert"
        type="info"
        :closable="false"
        show-icon
        title="入、转、调、离都在本页完成"
        description="调岗 = 在同一次事务里「结束旧主职 + 新建目标部门任职」，两条记录都保留（历史可查）；提交后同步回填 authz 快照，原部门权限通常立即失效。保留旧任职即视为兼职。"
      />

      <div class="card person-card">
        <div class="table-toolbar">
          <el-input
            v-model="keyword"
            size="small"
            placeholder="搜索姓名 / 工号"
            clearable
            style="width: 240px"
            @keyup.enter="search"
            @clear="search"
          />
          <el-button size="small" @click="search">搜索</el-button>
          <span class="table-toolbar__spacer" />
          <span class="table-toolbar__hint">共 {{ total }} 人（服务端分页，每页 {{ pageSize }} 条）</span>
        </div>

        <div v-if="loading" class="skeleton-list">
          <div v-for="i in 5" :key="i" class="skeleton-row skeleton-shimmer" />
        </div>

        <div v-else-if="error" class="state-block state-block--error">
          <div class="state-block__title">人员加载失败</div>
          <div class="state-block__desc">{{ error }}</div>
          <el-button size="small" @click="load">重试</el-button>
        </div>

        <EmptyState
          v-else-if="rows.length === 0"
          title="还没有人员"
          reason="可能还没有建立人员档案，或搜索的姓名/工号没有命中。"
          next="点右上角「+ 新增人员」建立第一份档案；已有档案时先清空搜索再查。"
        />

        <table v-else class="data-table">
          <thead>
            <tr>
              <th>姓名</th>
              <th>工号</th>
              <th>状态</th>
              <th>主要部门</th>
              <th>岗位</th>
              <th
                title="当前有效的任职条数（含兼职）。空岗位也算一条；历史任职请点行内【任职历史】"
              >
                当前任职
              </th>
              <th style="width: 250px">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in pagedRows" :key="r.party_id">
              <td><strong>{{ r.name }}</strong></td>
              <td><code>{{ r.party_code }}</code></td>
              <td>
                <span class="badge" :class="r.active ? 'badge--green' : 'badge--gray'">
                  {{ r.active ? '在职' : '已离职' }}
                </span>
              </td>
              <td>
                <span
                  class="org-cell"
                  :title="orgCellTitle(r.primary_org_unit_id, r.primary_org_unit_name)"
                >
                  <span
                    class="org-cell__name"
                    :class="{ 'org-cell__name--fallback': !r.primary_org_unit_name }"
                  >
                    {{ orgCellName(r.primary_org_unit_id, r.primary_org_unit_name) }}
                  </span>
                  <span
                    v-if="r.primary_org_unit_name && r.primary_org_unit_id"
                    class="org-cell__code"
                  >
                    {{ r.primary_org_unit_id }}
                  </span>
                </span>
              </td>
              <td>
                <span v-if="r.primary_position_name">{{ r.primary_position_name }}</span>
                <span v-else class="position-empty" title="空岗位 = 无岗位授权来源，不继承组织或上级岗位">
                  未设岗位
                </span>
              </td>
              <td
                :title="`当前有效 ${r.active_assignment_count} 条 · 全部任职共 ${r.assignment_history_count} 条（含已结束）`"
              >
                {{ r.active_assignment_count }}
              </td>
              <td>
                <el-button size="small" link type="primary" @click="openHistory(r)">
                  任职历史
                </el-button>
                <el-tooltip
                  :content="canManage ? '结束旧主职并到新部门任职' : writeDeniedReason"
                  placement="top"
                >
                  <span>
                    <el-button
                      size="small"
                      link
                      type="primary"
                      :disabled="!canManage || !r.active"
                      @click="openTransfer(r)"
                    >
                      调岗
                    </el-button>
                  </span>
                </el-tooltip>
                <el-tooltip :content="canManage ? '修改姓名' : writeDeniedReason" placement="top">
                  <span>
                    <el-button size="small" link type="primary" :disabled="!canManage" @click="openEdit(r)">
                      编辑
                    </el-button>
                  </span>
                </el-tooltip>
                <el-tooltip :content="canManage ? '结束全部任职并停用' : writeDeniedReason" placement="top">
                  <span>
                    <el-button
                      size="small"
                      link
                      type="danger"
                      :disabled="!canManage || !r.active"
                      @click="offboard(r)"
                    >
                      离职
                    </el-button>
                  </span>
                </el-tooltip>
              </td>
            </tr>
          </tbody>
        </table>

        <PagerBar
          :page="page"
          :total="total"
          :size="pageSize"
          @update:page="onPageChange"
          @update:size="onPageSizeChange"
        />
      </div>
    </div>

    <el-dialog v-model="createVisible" title="新增人员" width="520px" append-to-body>
      <el-form label-width="96px">
        <el-form-item label="工号" required>
          <el-input v-model="form.party_code" maxlength="64" placeholder="系统已生成，可修改" />
          <div class="person-form-hint">默认按入职日期自动生成；如公司有工号规则，直接改这里。</div>
        </el-form-item>
        <el-form-item label="姓名" required>
          <el-input v-model="form.name" maxlength="200" placeholder="真实姓名" />
        </el-form-item>
        <el-form-item label="主职部门">
          <el-select
            v-model="form.org_unit_id"
            clearable
            placeholder="可不选，先建档案"
            style="width: 100%"
            @change="onFormOrgChange"
          >
            <el-option v-for="o in orgOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="岗位">
          <el-select
            v-model="form.position_id"
            clearable
            filterable
            :loading="createPositionsLoading"
            :disabled="!form.org_unit_id"
            :placeholder="form.org_unit_id ? '不选 = 空岗位（无岗位授权来源）' : '先选主职部门'"
            style="width: 100%"
          >
            <el-option
              v-for="p in createPositions"
              :key="p.position_id"
              :label="`${p.position_name}（${p.position_code}）`"
              :value="p.position_id"
            />
          </el-select>
          <div class="person-form-hint">
            岗位只来自所选部门下启用中的岗位；留空表示「空岗位」，不继承组织、也不继承上级岗位。
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="createVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="saving" @click="submitCreate">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="editVisible" title="编辑人员" width="440px" append-to-body>
      <el-form label-width="72px">
        <el-form-item label="姓名" required>
          <el-input v-model="editName" maxlength="200" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="editVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="saving" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="historyVisible"
      :title="`任职历史 · ${tm.committedAsOf} 时点`"
      width="720px"
      append-to-body
    >
      <div v-if="historyTarget" class="history-person">
        <strong>{{ historyTarget.name }}</strong>
        <span>{{ historyTarget.party_code }}</span>
        <span class="history-person__count">
          共 {{ historyItems.length }} 条（当前生效 {{ historyActiveCount }} 条）
        </span>
        <span class="history-person__hint">
          含已结束任职；状态按 {{ tm.committedAsOf }} 时点判定（as_of 当时事实）
        </span>
      </div>
      <div v-if="historyLoading" class="history-empty">正在加载任职历史…</div>
      <el-alert
        v-else-if="historyError"
        type="error"
        :closable="false"
        show-icon
        :title="historyError"
      />
      <div v-else-if="historyItems.length === 0" class="history-empty">
        该人员还没有任何任职记录。
      </div>
      <table v-else class="data-table history-table">
        <thead>
          <tr>
            <th>组织</th>
            <th>岗位</th>
            <th style="width: 220px">任职期间</th>
            <th style="width: 90px">状态</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in historyItems" :key="item.assignment_id">
            <td>
              <span
                class="org-cell"
                :title="orgCellTitle(item.org_unit_id, item.org_unit_name)"
              >
                <span
                  class="org-cell__name"
                  :class="{ 'org-cell__name--fallback': !item.org_unit_name }"
                >
                  {{ orgCellName(item.org_unit_id, item.org_unit_name) }}
                </span>
                <span v-if="item.org_unit_name && item.org_unit_id" class="org-cell__code">
                  {{ item.org_unit_id }}
                </span>
              </span>
            </td>
            <td>
              <span v-if="item.position_name">{{ item.position_name }}</span>
              <span v-else class="position-empty">未设岗位（无岗位授权来源）</span>
            </td>
            <td>{{ formatDateRange(item.valid_from, item.valid_to) }}</td>
            <td>
              <span class="badge" :class="item.status === 'ACTIVE' ? 'badge--green' : 'badge--gray'">
                {{ item.status === 'ACTIVE' ? '生效中' : '已结束' }}
              </span>
            </td>
          </tr>
        </tbody>
      </table>
      <template #footer>
        <el-button size="small" @click="historyVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="transferVisible" title="调岗" width="560px" append-to-body>
      <div v-if="transferTarget" class="transfer-person">
        <span class="transfer-person__name">{{ transferTarget.name }}</span>
        <span class="transfer-person__code">{{ transferTarget.party_code }}</span>
        <span class="transfer-person__flow">
          当前主职：{{ transferFromOrg }}
          <span class="transfer-person__arrow" aria-hidden="true">→</span>
          {{ transferForm.target_org_unit_id ? orgName(transferForm.target_org_unit_id) : '新部门待选' }}
        </span>
      </div>

      <el-alert
        class="transfer-alert"
        type="warning"
        :closable="false"
        show-icon
        title="调岗会改变权限归属，不是改一个部门字段"
        :description="transferForm.keep_old_assignment
          ? '保留旧任职 = 兼职：旧主职不结束，新任职以「兼任」存在，原部门权限不会自动回收。'
          : '旧主职在生效日结束（历史行保留），新任职在目标部门开始；旧任职上的角色授权随之失效，/check 立即按新任职判定。'"
      />

      <el-form label-width="96px" class="transfer-form">
        <el-form-item label="当前主职">
          <span class="transfer-form__readonly">{{ transferFromOrg }}</span>
        </el-form-item>
        <el-form-item label="新部门" required>
          <OrgTreeSelect
            v-model="transferForm.target_org_unit_id"
            :view-code="orgStore.viewCode"
            :exclude-ids="transferExcludeIds"
            placeholder="从组织树选择目标部门"
            @change="onTransferOrgChange"
          />
        </el-form-item>
        <el-form-item label="新岗位">
          <el-select
            v-model="transferForm.position_id"
            clearable
            filterable
            :loading="transferPositionsLoading"
            :disabled="!transferForm.target_org_unit_id"
            :placeholder="
              transferForm.target_org_unit_id
                ? '不选 = 空岗位（无岗位授权来源）'
                : '请先选择新部门'
            "
            style="width: 100%"
          >
            <el-option
              v-for="p in transferPositions"
              :key="p.position_id"
              :label="`${p.position_name}（${p.position_code}）`"
              :value="p.position_id"
            />
          </el-select>
          <div class="transfer-form__hint">
            岗位下拉按新部门过滤；提交的是 position_id，岗位名称不会再写进任职。
          </div>
        </el-form-item>
        <el-form-item label="生效日期" required>
          <el-date-picker
            v-model="transferForm.effective_date"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="默认今天"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="保留旧任职">
          <el-switch v-model="transferForm.keep_old_assignment" />
          <span class="transfer-form__hint">
            开启后按「兼职」处理：不结束旧主职，新任职为兼任。
          </span>
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button size="small" @click="transferVisible = false">取消</el-button>
        <el-button
          size="small"
          type="primary"
          :loading="transferSaving"
          @click="submitTransfer"
        >
          {{ transferForm.keep_old_assignment ? '新增兼职任职' : '确认调岗' }}
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped lang="scss">
.page__desc-sep {
  margin: 0 6px;
  color: #d1d5db;
}

.page__alert {
  margin-bottom: 16px;
}

.person-card {
  padding: 16px;
}

.person-form-hint {
  margin-top: 4px;
  font-size: 12px;
  color: #9ca3af;
}

.position-empty {
  color: #9ca3af;
  font-size: 12px;
}

.history-person {
  display: flex;
  align-items: baseline;
  gap: 10px;
  margin-bottom: 12px;
  font-size: 13px;
  color: #4b5563;
}

.history-person__count {
  padding: 1px 8px;
  border-radius: 999px;
  background: #eff6ff;
  color: #1d4ed8;
  font-size: 11px;
  white-space: nowrap;
}

.history-person__hint {
  margin-left: auto;
  font-size: 11px;
  color: #9ca3af;
}

/* 组织列：名称是主信息，编码只作小字；回退到 id 时给出明显样式与 title 说明。 */
.org-cell {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.org-cell__name {
  color: #111827;
}

.org-cell__name--fallback {
  color: #b45309;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
}

.org-cell__code {
  color: #9ca3af;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 10px;
  line-height: 1.3;
}

.history-empty {
  padding: 24px 0;
  text-align: center;
  color: #9ca3af;
  font-size: 13px;
}

.history-table {
  width: 100%;
}

.transfer-person {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;
  padding: 10px 12px;
  border-radius: 6px;
  background: #f8fafc;
  font-size: 13px;
}

.transfer-person__name {
  font-weight: 600;
  color: #111827;
}

.transfer-person__code {
  color: #6b7280;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
}

.transfer-person__flow {
  margin-left: auto;
  color: #4b5563;
  font-size: 12px;
}

.transfer-person__arrow {
  margin: 0 6px;
  color: #1d4ed8;
  font-weight: 600;
}

.transfer-alert {
  margin-bottom: 16px;
}

.transfer-form__readonly {
  color: #4b5563;
}

.transfer-form__hint {
  margin-left: 10px;
  font-size: 12px;
  color: #9ca3af;
}

.table-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}

.table-toolbar__spacer {
  flex: 1;
}

.table-toolbar__hint {
  font-size: 12px;
  color: #6b7280;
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
</style>
