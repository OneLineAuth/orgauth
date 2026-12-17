<script setup lang="ts">
/**
 * 变更记录页（对应原型第 5 页）+ 向导入口 + 执行动作
 *
 * 契约边界（§5 / §8）：
 *  - 已冻结：`POST /org-changes`（提交 → PENDING）、`POST /org-changes/{id}/execute`（执行）；
 *  - 未冻结：变更列表/详情（B-08）→ 列表接口返回 PendingContract。
 *    因此"历史变更"区域显示契约未冻结提示；**本次会话内提交的单据**在本地列表维护，
 *    用于演示"提交 → 待确认 → 执行"的真实两段式流程（不伪造服务端数据）。
 */
import { computed, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import ChangeWizard from '@/components/ChangeWizard/index.vue'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import { executeChange, getChangeDetail, listChanges, listStaleChanges, retryMaterialize, rollbackChange } from '@/api'
import { CHANGE_STATUS_LABEL, CHANGE_TYPE_LABEL } from '@/types'
import type {
  ChangeDetail,
  ChangeEventRowProvisional,
  ChangeStaleItem,
  ChangeStatus,
  ChangeType
} from '@/types'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { useAuthStore } from '@/stores/auth'
import { PERMISSIONS, denyReason } from '@/auth/permissions'
import { formatDate, formatDateTime } from '@/utils/datetime'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'

const tm = useTimeMachineStore()
const auth = useAuthStore()

/** 本次会话提交的变更（服务端列表契约未冻结前的可视载体） */
const sessionRows = ref<ChangeEventRowProvisional[]>([])
const listLoading = ref(false)
const keyword = ref('')
const filterStatus = ref<ChangeStatus | ''>('')
const wizardVisible = ref(false)
const executingId = ref<string | null>(null)

/** 变更列表由后端分页（page/size）；每页条数可选 10/20/50，total 必须取后端返回值 */
const pageSize = ref(20)
const page = ref(1)
const total = ref(0)

/** 详情抽屉（G-18）：header + 影响明细 + 执行日志 */
const detailVisible = ref(false)
const detailLoading = ref(false)
const detailError = ref<string | null>(null)
const detail = ref<ChangeDetail | null>(null)
const retryingMaterialize = ref(false)
const staleChanges = ref<ChangeStaleItem[]>([])

const statusKeys: ChangeStatus[] = [
  'DRAFT',
  'PENDING',
  'EXECUTING',
  'EFFECTIVE',
  'REJECTED',
  'CANCELLED',
  'FAILED',
  'ROLLED_BACK'
]

const rows = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return sessionRows.value.filter((r) => {
    if (filterStatus.value && r.status !== filterStatus.value) return false
    if (!kw) return true
    return r.change_no.toLowerCase().includes(kw) || (r.description ?? '').toLowerCase().includes(kw)
  })
})

const createReason = computed(
  () => denyReason(tm.readOnly, auth.can(PERMISSIONS.CHANGE_CREATE), PERMISSIONS.CHANGE_CREATE)
)
const executeReason = computed(
  () => denyReason(tm.readOnly, auth.can(PERMISSIONS.CHANGE_EXECUTE), PERMISSIONS.CHANGE_EXECUTE)
)

async function loadList(): Promise<void> {
  listLoading.value = true
  try {
    // 服务端列表（已冻结）：刷新后历史工单仍可见
    const res = await listChanges({
      status: filterStatus.value || undefined,
      page: page.value,
      size: pageSize.value
    })
    sessionRows.value = res.items
    total.value = Number(res.total) || 0
    if (res.page) page.value = Number(res.page)
  } catch (e) {
    // 列表接口失败不应阻塞整个页面：保留已有数据，只提示
    ElMessage.error((e as Error).message || '变更列表加载失败')
  } finally {
    listLoading.value = false
  }
}

function onPageChange(next: number): void {
  page.value = next
  void loadList()
}

function onPageSizeChange(size: number): void {
  pageSize.value = size
  page.value = 1
  void loadList()
}

/** 状态筛选是"新列表"，必须回第 1 页，否则会停在旧页码的空白页 */
function onStatusChange(): void {
  page.value = 1
  void loadList()
}

function openWizard(): void {
  if (createReason.value) return
  wizardVisible.value = true
}

function onSubmitted(payload: {
  changeId: string
  changeNo: string
  changeType: ChangeEventRowProvisional['change_type']
  effectDate: string
}): void {
  wizardVisible.value = false
  // 提交只到待确认；列表自动切到"待确认"，避免用户以为已经生效
  sessionRows.value.unshift({
    change_id: payload.changeId,
    change_no: payload.changeNo,
    change_type: payload.changeType,
    effect_date: payload.effectDate,
    status: 'PENDING',
    operator_name: auth.displayName || '当前用户'
  })
  filterStatus.value = 'PENDING'
  page.value = 1
  void loadList()
  ElMessage.success(`变更 ${payload.changeNo} 已提交，状态：待确认。执行需再次确认`)
}

async function onExecute(row: ChangeEventRowProvisional): Promise<void> {  if (executeReason.value) {
    ElMessage.warning(executeReason.value)
    return
  }
  try {
    await ElMessageBox.confirm(
      `确认执行变更 ${row.change_no}？\n执行会写入正式数据并生成新的时态段，失败会进入「执行失败」状态并仍占用该部门锁。`,
      '执行变更',
      { type: 'warning', confirmButtonText: '确认执行', cancelButtonText: '取消' }
    )
  } catch {
    return
  }

  executingId.value = row.change_id
  try {
    const resp = await executeChange(row.change_id)
    const target = sessionRows.value.find((r) => r.change_id === row.change_id)
    if (target) target.status = resp.status
    ElMessage.success(`已开始执行（状态：${CHANGE_STATUS_LABEL[resp.status]}）`)
    void loadList()
  } catch (e) {
    ElMessage.error((e as Error).message || '执行失败')
  } finally {
    executingId.value = null
  }
}

/**
 * 只有 EFFECTIVE 的撤销/合并才能回滚。
 *
 * 注意这不是"改回原状"，而是**生成一张新工单**（契约 §12）：
 * 原单保持 EFFECTIVE，回滚单通过 parent_change_id 指回它 —— 这样
 * "曾经生效过"和"后来被回滚了"两段历史都在。
 */
function canRollback(row: ChangeEventRowProvisional): boolean {
  const rollbackable: Array<ChangeType | 'ROLLBACK'> = ['DISSOLVE', 'MERGE', 'MOVE', 'LEVEL_CHANGE', 'SPLIT']
  return row.status === 'EFFECTIVE' && rollbackable.includes(row.change_type)
}

async function onRollback(row: ChangeEventRowProvisional): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认回滚变更 ${row.change_no}？\n\n` +
        '这会生成一张新的回滚工单（原单状态保持 EFFECTIVE 不变），\n' +
        '生成后还需要再执行一次才会真正生效。',
      '回滚变更',
      { type: 'warning', confirmButtonText: '生成回滚单', cancelButtonText: '取消' }
    )
    const resp = await rollbackChange(row.change_id)
    // 回滚单是 PENDING，直接放进本会话列表，方便立刻执行
    sessionRows.value = [
      {
        ...row,
        change_id: resp.change_id,
        change_no: resp.change_no,
        change_type: 'ROLLBACK' as typeof row.change_type,
        status: 'PENDING' as ChangeStatus,
        description: `回滚 ${row.change_no}`
      },
      ...sessionRows.value
    ]
    ElMessage.success(`已生成回滚工单 ${resp.change_no}（待确认），请点「执行」使其生效`)
    void loadList()
  } catch (e) {
    if (e === 'cancel' || e === 'close') return
    ElMessage.error((e as Error).message || '生成回滚单失败')
  }
}

async function viewDetail(row: ChangeEventRowProvisional): Promise<void> {
  detailVisible.value = true
  detailLoading.value = true
  detailError.value = null
  detail.value = null
  try {
    detail.value = await getChangeDetail(row.change_id)
  } catch (e) {
    detailError.value = (e as Error).message || '变更详情加载失败'
  } finally {
    detailLoading.value = false
  }
}

async function loadStale(): Promise<void> {
  try {
    staleChanges.value = await listStaleChanges(24)
  } catch {
    // 告警是辅助信息，失败不阻塞主流程
    staleChanges.value = []
  }
}

async function onRetryMaterialize(): Promise<void> {
  if (!detail.value || retryingMaterialize.value) return
  retryingMaterialize.value = true
  try {
    await retryMaterialize(detail.value.change_id)
    ElMessage.success('物化重试完成，正在刷新')
    const id = detail.value.change_id
    const row = sessionRows.value.find((r) => r.change_id === id)
    if (row) await viewDetail(row)
    await loadList()
    await loadStale()
  } catch (e) {
    ElMessage.error((e as Error).message || '物化重试失败')
  } finally {
    retryingMaterialize.value = false
  }
}

function logType(level: ChangeDetail['logs'][number]['level']): 'primary' | 'warning' | 'danger' {
  return level === 'ERROR' ? 'danger' : level === 'WARN' ? 'warning' : 'primary'
}

function onOpenChange(no: string): void {
  keyword.value = no
  ElMessage.info(`已按单号 ${no} 过滤；变更详情待后端接口就绪后可直达`)
}

const statusClass = (s: ChangeStatus) =>
  s === 'EFFECTIVE'
    ? 'badge--green'
    : s === 'PENDING'
      ? 'badge--amber'
      : s === 'EXECUTING'
        ? 'badge--blue'
        : s === 'FAILED'
          ? 'badge--red'
          : 'badge--gray'

void loadList()
void loadStale()
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">变更记录与工单</h1>
        <TimeScopeNotice />
        <div class="page__desc">
          拆/合/撤/搬迁均受管控；同一部门同时只能有一个进行中的变更。
          <strong>提交与执行是两个动作</strong>：提交后进入待确认，执行才写入正式数据
          <span v-if="tm.readOnly" class="readonly-tag">只读</span>
        </div>
      </div>
      <div class="page__actions">
        <el-tooltip :content="createReason || '进入四步向导'" placement="bottom">
          <span>
            <el-button size="small" type="primary" :disabled="!!createReason" @click="openWizard">
              + 发起新变更
            </el-button>
          </span>
        </el-tooltip>
      </div>
    </div>

    <PageIntro>
      <template #problem>
        解决拆分、合并、撤销、迁移和升降级怎么安全落地，并让各系统的权限跟着一起变。
      </template>
      <template #concept>
        每张变更先提交、再执行：提交后是“待确认”，执行才写入正式数据；生效日期决定从哪天开始算。
      </template>
      <template #caution>
        同一部门同时只能有一个进行中的变更；执行失败会保留工单。回滚是生成一张新工单，不是把原单改回去。
      </template>
    </PageIntro>

    <div class="page__body">
      <el-alert
        v-if="staleChanges.length"
        class="page__alert"
        type="error"
        :closable="false"
        show-icon
        :title="`有 ${staleChanges.length} 张工单超过 24h 未物化`"
        :description="staleChanges.slice(0, 5).map((s) => `${s.change_no}（${s.hours_overdue}h）`).join('、')"
      />

      <div class="card change-table-card">
      <div class="table-toolbar">
        <el-input v-model="keyword" size="small" placeholder="搜索单号/说明" clearable style="width: 220px" />
        <el-select v-model="filterStatus" size="small" placeholder="全部状态" clearable style="width: 150px" @change="onStatusChange">
          <el-option
            v-for="s in statusKeys"
            :key="s"
            :label="CHANGE_STATUS_LABEL[s]"
            :value="s"
          />
        </el-select>
        <span class="table-toolbar__spacer" />
        <span class="table-toolbar__hint">共 {{ total }} 张工单</span>
      </div>

      <div v-if="listLoading" class="skeleton-list">
        <div v-for="i in 4" :key="i" class="skeleton-row skeleton-shimmer" />
      </div>

      <EmptyState
        v-else-if="rows.length === 0"
        :title="filterStatus === 'PENDING' ? '没有待确认的变更' : '还没有变更记录'"
        :reason="
          filterStatus === 'PENDING'
            ? '当前没有已提交、但还没执行的变更。'
            : '可能还没有提交过变更，或筛选条件把记录过滤掉了。'
        "
        :next="
          filterStatus === 'PENDING'
            ? '点右上角「发起新变更」；提交后会出现在这里，执行前还可以检查影响面。'
            : '点右上角「发起新变更」，系统会先算影响面再让你提交；提交后还要执行才会生效。'
        "
      >
        <el-button v-if="!createReason" size="small" type="primary" @click="openWizard">
          发起第一个变更
        </el-button>
      </EmptyState>

      <table v-else class="data-table">
        <thead>
          <tr>
            <th>单号</th>
            <th>类型</th>
            <th>生效日期</th>
            <th>状态</th>
            <th>提交人</th>
            <th style="width: 190px">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="r in rows" :key="r.change_id">
            <td><code>{{ r.change_no }}</code></td>
            <td><span class="badge badge--blue">{{ CHANGE_TYPE_LABEL[r.change_type] }}</span></td>
            <td>{{ formatDate(r.effect_date) }}</td>
            <td>
              <span class="badge" :class="statusClass(r.status)">
                {{ CHANGE_STATUS_LABEL[r.status] }}
              </span>
            </td>
            <td>{{ r.operator_name }}</td>
            <td>
              <!-- 执行只在 PENDING 且非执行中时可见；提交人不能"顺手"执行 -->
              <el-tooltip
                v-if="r.status === 'PENDING'"
                :content="executeReason || '执行会写入正式数据，需二次确认'"
                placement="top"
              >
                <span>
                  <el-button
                    size="small"
                    type="primary"
                    link
                    :disabled="!!executeReason"
                    :loading="executingId === r.change_id"
                    @click="onExecute(r)"
                  >
                    执行
                  </el-button>
                </span>
              </el-tooltip>
              <!-- 回滚只对 EFFECTIVE 的撤销/合并可见：回滚是一次新工单，不是改原单 -->
              <el-tooltip
                v-if="canRollback(r)"
                content="生成一张回滚工单（原变更保持不变），生成后需再执行"
                placement="top"
              >
                <span>
                  <el-button size="small" link type="warning" @click="onRollback(r)">回滚</el-button>
                </span>
              </el-tooltip>
              <el-button size="small" link @click="viewDetail(r)">详情</el-button>
            </td>
          </tr>
        </tbody>
      </table>

      <PagerBar
        v-model:page="page"
        :total="total"
        :size="pageSize"
        @update:size="onPageSizeChange"
      />

      <el-alert
        class="page__alert"
        type="info"
        :closable="false"
        show-icon
        title="详情可查看单号、影响明细与执行日志"
        description="执行日志为追加写；创建于日志表上线前的旧工单会提示「无法回溯步骤」，不会伪造时间线。"
      />
      </div>
    </div>

    <el-drawer v-model="detailVisible" title="变更详情" size="600px" destroy-on-close>
      <div v-if="detailLoading" class="detail-loading">
        <el-skeleton :rows="8" animated />
      </div>
      <el-alert
        v-else-if="detailError"
        type="error"
        :closable="false"
        show-icon
        :title="detailError"
      />
      <template v-else-if="detail">
        <div class="detail-grid">
          <div><span>单号</span><b><code>{{ detail.change_no }}</code></b></div>
          <div><span>类型</span><b>{{ CHANGE_TYPE_LABEL[detail.change_type] }}</b></div>
          <div><span>状态</span><b>{{ CHANGE_STATUS_LABEL[detail.status] }}</b></div>
          <div><span>生效日期</span><b>{{ formatDate(detail.effect_date) }}</b></div>
          <div><span>目标部门</span><b>{{ detail.target_org_name || detail.target_org_unit_id }}</b></div>
          <div><span>操作人</span><b>{{ detail.operator_name || detail.operator_id }}</b></div>
          <div><span>提交时间</span><b>{{ formatDateTime(detail.created_at) }}</b></div>
          <div><span>执行时间</span><b>{{ formatDateTime(detail.executed_at) }}</b></div>
          <div><span>物化时间</span><b>{{ formatDateTime(detail.materialized_at) }}</b></div>
          <div v-if="detail.parent_change_id"><span>原工单</span><b>{{ detail.parent_change_id }}</b></div>
        </div>

        <div v-if="detail.status === 'EFFECTIVE' && !detail.materialized_at" class="detail-retry">
          <span>该工单已生效但尚未物化。若自动物化失败，可手动重试。</span>
          <el-button size="small" type="primary" :loading="retryingMaterialize" @click="onRetryMaterialize">
            重试物化
          </el-button>
        </div>

        <h4 class="detail-title">映射（{{ detail.mappings.length }}）</h4>
        <table v-if="detail.mappings.length" class="detail-table">
          <thead><tr><th>来源</th><th>目标</th></tr></thead>
          <tbody>
            <tr v-for="m in detail.mappings" :key="m.entity_type + m.source_id + m.target_id">
              <td>{{ m.source_name || m.source_id }}</td>
              <td>{{ m.target_name || m.target_id }}</td>
            </tr>
          </tbody>
        </table>
        <div v-else class="detail-empty">没有映射（撤销类变更通常没有）</div>

        <h4 class="detail-title">影响明细（{{ detail.impact_items.length }}）</h4>
        <table v-if="detail.impact_items.length" class="detail-table">
          <thead><tr><th>实体</th><th>动作</th><th>原因</th></tr></thead>
          <tbody>
            <tr v-for="i in detail.impact_items" :key="i.item_id">
              <td>{{ i.entity_type }} / {{ i.entity_id }}</td>
              <td>{{ i.action }}</td>
              <td>{{ i.reason || '—' }}</td>
            </tr>
          </tbody>
        </table>
        <div v-else class="detail-empty">没有影响明细</div>

        <h4 class="detail-title">执行日志（{{ detail.logs.length }}）</h4>
        <el-alert
          v-if="!detail.logs_available"
          type="info"
          :closable="false"
          show-icon
          title="该工单创建于执行日志上线前，无法回溯步骤"
          description="不会用提交/生效时间戳伪造步骤；此处为空是预期行为。"
        />
        <el-timeline v-else-if="detail.logs.length" class="detail-logs">
          <el-timeline-item
            v-for="l in detail.logs"
            :key="l.log_id"
            :timestamp="formatDateTime(l.created_at)"
            :type="logType(l.level)"
          >
            <div class="detail-log__head">
              <b>{{ l.step }}</b>
              <el-tag v-if="l.source === 'AUDIT_LOG'" size="small" type="info">审计</el-tag>
              <span>{{ l.actor_id }}</span>
            </div>
            <div class="detail-log__msg">{{ l.message || '—' }}</div>
            <pre v-if="Object.keys(l.detail || {}).length" class="detail-log__detail">{{
              JSON.stringify(l.detail, null, 2)
            }}</pre>
          </el-timeline-item>
        </el-timeline>
        <div v-else class="detail-empty">暂无日志</div>
      </template>
    </el-drawer>

    <el-dialog
      v-model="wizardVisible"
      title="发起组织变更"
      fullscreen
      :close-on-click-modal="false"
      destroy-on-close
    >
      <ChangeWizard @submitted="onSubmitted" @open-change="onOpenChange" @cancel="wizardVisible = false" />
    </el-dialog>
  </section>
</template>

<style scoped lang="scss">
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
  font-size: 11px;
  color: #9ca3af;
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

.page__alert {
  margin-bottom: 14px;
}

.detail-loading {
  padding: 8px;
}

/* 表格区统一白色卡片，与组织架构 / 角色权限页一致 */
.change-table-card {
  padding: 16px;
}

.detail-retry {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 12px;
  padding: 10px 12px;
  border: 1px solid #fde68a;
  border-radius: 6px;
  background: #fffbeb;
  color: #92400e;
  font-size: 12px;
}

.detail-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px 18px;
  margin-bottom: 16px;
}

.detail-grid span {
  display: block;
  font-size: 11px;
  color: #9ca3af;
}

.detail-grid b {
  font-size: 13px;
  color: #111827;
}

.detail-title {
  margin: 18px 0 8px;
  font-size: 13px;
  color: #374151;
}

.detail-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}

.detail-table th,
.detail-table td {
  text-align: left;
  padding: 6px 8px;
  border-bottom: 1px solid #f3f4f6;
}

.detail-empty {
  font-size: 12px;
  color: #9ca3af;
  padding: 8px 0;
}

.detail-logs {
  padding-left: 4px;
}

.detail-log__head {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  color: #374151;
}

.detail-log__msg {
  font-size: 12px;
  color: #4b5563;
  margin-top: 2px;
}

.detail-log__detail {
  font-size: 11px;
  background: #f9fafb;
  padding: 6px 8px;
  border-radius: 4px;
  overflow-x: auto;
}
</style>
