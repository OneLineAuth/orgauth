<script setup lang="ts">
/**
 * 岗位管理（v1.6 / ADR-019）
 *
 * 岗位是角色的第三种载体：给岗位配一次角色，任何担任该岗位的人自动获得，
 * 换人不需要重配。本页只维护岗位主数据与停用守卫，不在这里配角色
 * （角色侧在「角色权限 → 已分配岗位」页签）。
 *
 * 三个必须讲清楚的设计点：
 *  1. 停用是阻断式的（P1）：在岗人数 > 0 时后端返回 409 + 人数，前端必须把 N 显示出来；
 *  2. 影响预览固定三个数「在岗 N / 跨隔离单元 M / 空岗位 K」，并逐条解释含义；
 *  3. job_family 只读展示，不参与任何判定（I2：给机制不给语义）。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createPosition,
  disablePosition,
  getOrgTree,
  getPositionImpact,
  getUnassignedAssignments,
  listManagedPositions,
  updatePosition
} from '@/api'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import { useAuthStore } from '@/stores/auth'
import { useOrgTreeStore } from '@/stores/orgTree'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { PERMISSIONS } from '@/auth/permissions'
import { formatDate } from '@/utils/datetime'
import { formatErrorDetail, isAbortError } from '@/utils/error'
import type {
  ManagedPosition,
  OrgTreeNode,
  PositionImpact,
  UnassignedAssignmentsView
} from '@/types'

const auth = useAuthStore()
const orgStore = useOrgTreeStore()
const tm = useTimeMachineStore()

const rows = ref<ManagedPosition[]>([])
const orgNodes = ref<OrgTreeNode[]>([])
const loading = ref(false)
const error = ref('')
const keyword = ref('')
const orgFilter = ref('')
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)

const canWrite = computed(() => auth.can(PERMISSIONS.ROLE_UPDATE) && !tm.readOnly)

const orgOptions = computed(() =>
  [...orgNodes.value]
    .sort((a, b) => a.depth - b.depth)
    .map((n) => ({
      value: n.org_unit_id,
      label: `${'　'.repeat(Math.max(0, n.depth - 1))}${n.org_name}`
    }))
)

function orgName(id: string | null): string {
  if (!id) return '—'
  return orgNodes.value.find((n) => n.org_unit_id === id)?.org_name ?? id
}

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    const [pageData, tree] = await Promise.all([
      listManagedPositions({
        keyword: keyword.value.trim(),
        orgUnitId: orgFilter.value,
        page: page.value,
        size: pageSize.value
      }),
      viewCode ? getOrgTree({ view_code: viewCode }) : Promise.resolve(null)
    ])
    rows.value = pageData.items ?? []
    total.value = Number(pageData.total) || 0
    if (rows.value.length === 0 && page.value > 1) {
      page.value = 1
      await load()
      return
    }
    orgNodes.value = tree?.nodes ?? []
  } catch (e) {
    // 拖动时间轴会主动中断上一个请求；中断不是错误，绝不能显示成"网络异常"。
    if (isAbortError(e)) return
    error.value = formatErrorDetail(e, '岗位加载失败')
    rows.value = []
    total.value = 0
  } finally {
    loading.value = false
  }
}

function onSearch(): void {
  page.value = 1
  void load()
}

function onPageChange(current: number): void {
  page.value = current
  void load()
}

function onPageSizeChange(size: number): void {
  pageSize.value = size
  page.value = 1
  void load()
}

// ---------------------------------------------------------------- 新建 / 编辑
const formVisible = ref(false)
const saving = ref(false)
const editMode = ref(false)
const form = reactive({
  position_id: '',
  org_unit_id: '',
  position_code: '',
  position_name: '',
  job_family: ''
})

function openCreate(): void {
  editMode.value = false
  form.position_id = ''
  form.org_unit_id = orgFilter.value || ''
  form.position_code = ''
  form.position_name = ''
  form.job_family = ''
  formVisible.value = true
}

function openEdit(row: ManagedPosition): void {
  editMode.value = true
  form.position_id = row.position_id
  form.org_unit_id = row.org_unit_id
  form.position_code = row.position_code
  form.position_name = row.position_name
  form.job_family = row.job_family ?? ''
  formVisible.value = true
}

async function submit(): Promise<void> {
  if (!form.org_unit_id) {
    ElMessage.warning('请选择所属组织')
    return
  }
  if (!form.position_code.trim()) {
    ElMessage.warning('岗位编码必填')
    return
  }
  if (!form.position_name.trim()) {
    ElMessage.warning('岗位名称必填')
    return
  }
  saving.value = true
  try {
    if (editMode.value) {
      await updatePosition(form.position_id, {
        // 编码与所属组织写入即锁定：原样回传，改值会被后端 400。
        org_unit_id: form.org_unit_id,
        position_code: form.position_code.trim(),
        position_name: form.position_name.trim(),
        job_family: form.job_family.trim() || undefined
      })
      ElMessage.success('岗位已更新')
    } else {
      await createPosition({
        org_unit_id: form.org_unit_id,
        position_code: form.position_code.trim(),
        position_name: form.position_name.trim(),
        job_family: form.job_family.trim() || undefined
      })
      ElMessage.success('岗位已创建')
    }
    formVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '保存失败')
  } finally {
    saving.value = false
  }
}

// ---------------------------------------------------------------- 停用（阻断式）
async function onDisable(row: ManagedPosition): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认停用岗位「${row.position_name}」？停用后该岗位不能再任职、也不能再被分配角色。`,
      '停用岗位',
      { type: 'warning', confirmButtonText: '停用', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await disablePosition(row.position_id)
    ElMessage.success(`岗位「${row.position_name}」已停用`)
    await load()
  } catch (e) {
    const err = e as Error & {
      code?: string
      data?: { active_assignment_count?: number; role_assignment_count?: number }
    }
    const inPost = Number(err.data?.active_assignment_count) || 0
    const roleCount = Number(err.data?.role_assignment_count) || 0
    if (inPost > 0) {
      // P1：后端 409 返回在岗人数，前端必须显示 N，而不是笼统的"操作失败"。
      await ElMessageBox.alert(
        `该岗位下有 ${inPost} 人在岗，请先调岗再停用。`,
        '停用被拒绝（409）',
        { type: 'warning', confirmButtonText: '知道了' }
      )
      return
    }
    if (roleCount > 0 || err.code === 'TS-ORG-1009') {
      await ElMessageBox.alert(
        `该岗位仍挂着 ${roleCount || '若干'} 条角色授权，请先到「角色权限 → 已分配岗位」回收后再停用。`,
        '停用被拒绝（409）',
        { type: 'warning', confirmButtonText: '知道了' }
      )
      return
    }
    ElMessage.error(err.message || '停用失败')
  }
}

// ---------------------------------------------------------------- 影响预览
const impactVisible = ref(false)
const impactLoading = ref(false)
const impactError = ref('')
const impact = ref<PositionImpact | null>(null)
const impactTarget = ref<ManagedPosition | null>(null)

async function openImpact(row: ManagedPosition): Promise<void> {
  impactTarget.value = row
  impact.value = null
  impactError.value = ''
  impactVisible.value = true
  impactLoading.value = true
  try {
    impact.value = await getPositionImpact(row.position_id)
  } catch (e) {
    impactError.value = (e as Error).message || '影响预览加载失败'
  } finally {
    impactLoading.value = false
  }
}

// ---------------------------------------------------------------- 无岗位任职（验收 #14）
/**
 * 空岗位 = 无岗位授权来源：这些人不会因为「岗位配了角色」而获得任何权限，
 * 也不继承组织/上级岗位。清单只读，用来回答「有多少人处在这个状态」。
 */
const unassigned = ref<UnassignedAssignmentsView | null>(null)
const unassignedLoading = ref(false)
const unassignedError = ref('')
const unassignedVisible = ref(false)

async function loadUnassigned(): Promise<void> {
  unassignedLoading.value = true
  unassignedError.value = ''
  try {
    unassigned.value = await getUnassignedAssignments()
  } catch (e) {
    unassignedError.value = formatErrorDetail(e, '无岗位任职清单加载失败')
  } finally {
    unassignedLoading.value = false
  }
}

function openUnassigned(): void {
  unassignedVisible.value = true
  if (!unassigned.value && !unassignedLoading.value) void loadUnassigned()
}

onMounted(() => {
  void load()
  void loadUnassigned()
})

/** 时点变化后重拉岗位列表（后端按 position.valid_from/valid_to 过滤）。 */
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
        <h1 class="page__title">岗位管理</h1>
        <div class="page__desc">
          岗位主数据 · 角色可挂到岗位上，换人不用重配
          <span class="page__desc-sep">·</span>
          <span v-if="tm.readOnly" class="time-point--history">
            岗位与在岗人数按<strong>{{ tm.committedAsOf }} 时点</strong>回溯；历史时点下本页只读
          </span>
          <span v-else>{{ tm.committedAsOf }} 时点（实时）</span>
          <span v-if="tm.readOnly" class="readonly-tag">只读</span>
        </div>
      </div>
      <div class="page__actions">
        <el-tooltip
          :content="canWrite ? '新建岗位' : '缺少 role:update 或当前为只读模式'"
          placement="bottom"
        >
          <span>
            <el-button size="small" type="primary" :disabled="!canWrite" @click="openCreate">
              + 新建岗位
            </el-button>
          </span>
        </el-tooltip>
      </div>
    </div>

    <PageIntro>
      <template #problem>
        谁在什么岗位上、这个岗位会不会自动带权限；停用岗位时又有多少人还在岗。
      </template>
      <template #concept>
        岗位是角色的载体，不是"权限模板"：岗位不携带数据范围、不携带穿透，也不继承上级岗位；
        范围仍只来自角色策略。
      </template>
      <template #caution>
        停用采用阻断式：仍有在岗人员时后端返回 409 并给出人数，必须先调岗再停用；
        岗位停用后不能再任职、也不能再分配角色。job_family 只展示，不参与判定。
      </template>
    </PageIntro>

    <div class="unassigned-card" role="button" tabindex="0" @click="openUnassigned">
      <div class="unassigned-card__main">
        <div class="unassigned-card__title">
          无岗位任职
          <span class="unassigned-card__count">
            {{ unassigned ? unassigned.total : unassignedLoading ? '…' : '—' }} 人
          </span>
        </div>
        <div class="unassigned-card__desc">
          这些人的当前任职 <code>position_id</code> 为空：没有岗位授权来源，不继承组织、不继承上级岗位。
          岗位配了角色也不会惠及他们。
          <span v-if="tm.readOnly" class="time-point--history">
            该清单为当前状态，不随时点回溯
          </span>
        </div>
      </div>
      <div class="unassigned-card__action">
        <span v-if="unassignedError" class="unassigned-card__error">{{ unassignedError }}</span>
        <el-button size="small" type="primary" plain @click.stop="openUnassigned">
          查看清单
        </el-button>
      </div>
    </div>

    <div class="page__body">
      <div class="card position-card">
        <div class="table-toolbar">
          <el-input
            v-model="keyword"
            size="small"
            placeholder="搜索岗位编码 / 名称"
            clearable
            style="width: 220px"
            @keyup.enter="onSearch"
            @clear="onSearch"
          />
          <el-select
            v-model="orgFilter"
            size="small"
            clearable
            filterable
            placeholder="所属组织"
            style="width: 220px"
            @change="onSearch"
          >
            <el-option v-for="o in orgOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <el-button size="small" @click="onSearch">搜索</el-button>
          <span class="table-toolbar__spacer" />
          <span class="table-toolbar__hint">共 {{ total }} 个岗位</span>
        </div>

        <div v-if="loading" class="skeleton-list">
          <div v-for="i in 5" :key="i" class="skeleton-row skeleton-shimmer" />
        </div>

        <div v-else-if="error" class="state-block state-block--error">
          <div class="state-block__title">岗位加载失败</div>
          <div class="state-block__desc">{{ error }}</div>
          <el-button size="small" @click="load">重试</el-button>
        </div>

        <EmptyState
          v-else-if="rows.length === 0"
          title="还没有岗位"
          reason="岗位表为空时，所有任职都是“空岗位”，不会获得任何岗位授权。"
          next="点右上角「+ 新建岗位」建立第一个岗位；也可以在「批量导入 → 岗位」用 CSV 导入。"
        />

        <table v-else class="data-table">
          <thead>
            <tr>
              <th>岗位编码</th>
              <th>岗位名称</th>
              <th>所属组织</th>
              <th>在岗人数</th>
              <th>状态</th>
              <th style="width: 220px">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in rows" :key="r.position_id">
              <td><code>{{ r.position_code }}</code></td>
              <td>
                <strong>{{ r.position_name }}</strong>
                <span v-if="r.job_family" class="position-family">{{ r.job_family }}</span>
              </td>
              <td>{{ r.org_unit_name || orgName(r.org_unit_id) }}</td>
              <td>
                <span :class="r.in_post_count > 0 ? 'position-inpost' : 'position-zero'">
                  {{ r.in_post_count }}
                </span>
              </td>
              <td>
                <span class="badge" :class="r.active ? 'badge--green' : 'badge--gray'">
                  {{ r.active ? '启用' : '停用' }}
                </span>
              </td>
              <td>
                <el-button size="small" link type="primary" @click="openImpact(r)">
                  影响预览
                </el-button>
                <el-button
                  size="small"
                  link
                  type="primary"
                  :disabled="!canWrite"
                  @click="openEdit(r)"
                >
                  编辑
                </el-button>
                <el-button
                  size="small"
                  link
                  type="danger"
                  :disabled="!canWrite || !r.active"
                  @click="onDisable(r)"
                >
                  停用
                </el-button>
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

    <el-dialog
      v-model="formVisible"
      :title="editMode ? '编辑岗位' : '新建岗位'"
      width="520px"
      append-to-body
    >
      <el-form label-width="96px">
        <el-form-item label="所属组织" required>
          <el-select
            v-model="form.org_unit_id"
            filterable
            :disabled="editMode"
            placeholder="岗位挂在哪个组织下"
            style="width: 100%"
          >
            <el-option v-for="o in orgOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <div v-if="editMode" class="position-form-hint">
            所属组织写入即锁定；调整归属须走组织变更工单。
          </div>
        </el-form-item>
        <el-form-item label="岗位编码" required>
          <el-input
            v-model="form.position_code"
            maxlength="64"
            :disabled="editMode"
            placeholder="如 POS-PLANTA-MANAGER；租户内唯一、永不复用"
          />
          <div v-if="editMode" class="position-form-hint">编码写入即锁定，不能修改。</div>
        </el-form-item>
        <el-form-item label="岗位名称" required>
          <el-input
            v-model="form.position_name"
            maxlength="200"
            placeholder="如：电厂A-厂长"
          />
        </el-form-item>
        <el-form-item label="岗位序列">
          <el-input
            v-model="form.job_family"
            maxlength="64"
            placeholder="如：管理序列 / 技术序列（只读展示，不参与判定）"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="formVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="saving" @click="submit">
          {{ editMode ? '保存' : '创建' }}
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="impactVisible" title="岗位影响预览" width="640px" append-to-body>
      <div v-if="impactTarget" class="impact-lead">
        {{ impactTarget.position_name }}（{{ impactTarget.position_code }}）·
        {{ impactTarget.org_unit_name || orgName(impactTarget.org_unit_id) }}
      </div>
      <div v-if="impactLoading" class="impact-loading">正在计算影响面…</div>
      <el-alert
        v-else-if="impactError"
        type="error"
        :closable="false"
        show-icon
        :title="impactError"
      />
      <div v-else-if="impact" class="impact">
        <div class="impact__grid">
          <div class="impact__metric">
            <div class="impact__label">在岗 N</div>
            <div class="impact__value">{{ impact.in_post_count }}</div>
            <div class="impact__hint">
              当前挂在该岗位上的任职人数。岗位配了角色后，这些人可能获得授权（还要过隔离闸门）。
            </div>
          </div>
          <div class="impact__metric">
            <div class="impact__label">跨隔离单元 M</div>
            <div class="impact__value">{{ impact.cross_unit_count }}</div>
            <div class="impact__hint">
              其中任职组织与岗位所属组织不在同一隔离单元的人数。岗位不提供穿透：这部分人跨单元仍会被拒，
              除非另有穿透授权。
            </div>
          </div>
          <div class="impact__metric">
            <div class="impact__label">空岗位 K</div>
            <div class="impact__value">{{ impact.empty_post_count }}</div>
            <div class="impact__hint">
              同组织下 position_id 为空的在岗人数。空岗位 = 无岗位授权来源，不继承组织、不继承上级岗位、
              也不猜同名文本。
            </div>
          </div>
        </div>
        <div class="impact__extra">
          该岗位当前有
          <strong>{{ impact.role_assignment_count }}</strong>
          条 POSITION 角色授权（停用时若有授权会被 409 阻断，需先回收）。
        </div>
      </div>
      <template #footer>
        <el-button size="small" @click="impactVisible = false">关闭</el-button>
      </template>
    </el-dialog>
    <el-dialog
      v-model="unassignedVisible"
      title="无岗位在岗任职清单"
      width="760px"
      append-to-body
    >
      <div class="unassigned-dialog__lead">
        当前共 <strong>{{ unassigned?.total ?? 0 }}</strong> 人在岗但
        <code>position_id</code> 为空。清单只读；补岗位必须走「人员管理 → 调岗/任职变更」，
        不能在这里原地改岗位。
      </div>
      <div v-if="unassignedLoading" class="impact-loading">正在加载清单…</div>
      <el-alert
        v-else-if="unassignedError"
        type="error"
        :closable="false"
        show-icon
        :title="unassignedError"
      />
      <EmptyState
        v-else-if="!unassigned || unassigned.items.length === 0"
        title="没有无岗位在岗任职"
        reason="当前所有在岗任职都填了岗位，或还没有在岗任职。"
        next="无需处理；新入职时岗位留空会重新出现在这里。"
      />
      <table v-else class="data-table">
        <thead>
          <tr>
            <th>姓名</th>
            <th>人员 ID</th>
            <th>任职组织</th>
            <th style="width: 140px">任职生效</th>
            <th>任职 ID</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in unassigned.items" :key="row.assignment_id">
            <td>{{ row.party_name || '—' }}</td>
            <td><code>{{ row.party_id }}</code></td>
            <td>{{ row.org_unit_name || orgName(row.org_unit_id) }}</td>
            <td>{{ formatDate(row.valid_from) }}</td>
            <td><code>{{ row.assignment_id }}</code></td>
          </tr>
        </tbody>
      </table>
      <template #footer>
        <el-button size="small" :loading="unassignedLoading" @click="loadUnassigned">刷新</el-button>
        <el-button size="small" @click="unassignedVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped lang="scss">
.unassigned-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 16px;
  padding: 14px 16px;
  border: 1px solid #dbeafe;
  border-radius: 10px;
  background: #f8fbff;
  cursor: pointer;

  &:hover {
    border-color: #93c5fd;
  }
}

.unassigned-card__title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  font-weight: 600;
  color: #1e3a8a;
}

.unassigned-card__count {
  padding: 1px 8px;
  border-radius: 999px;
  background: #dbeafe;
  color: #1d4ed8;
  font-size: 12px;
  font-weight: 600;
}

.unassigned-card__desc {
  margin-top: 4px;
  max-width: 760px;
  font-size: 12px;
  line-height: 1.6;
  color: #64748b;
}

.unassigned-card__action {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: none;
}

.unassigned-card__error {
  color: #b91c1c;
  font-size: 12px;
}

.unassigned-dialog__lead {
  margin-bottom: 12px;
  font-size: 13px;
  line-height: 1.7;
  color: #4b5563;
}

.position-card {
  padding: 16px;
}

.position-family {
  margin-left: 8px;
  padding: 1px 6px;
  border-radius: 4px;
  background: #f1f5f9;
  color: #64748b;
  font-size: 11px;
}

.position-inpost {
  color: #92400e;
  font-weight: 600;
}

.position-zero {
  color: #9ca3af;
}

.position-form-hint {
  margin-top: 4px;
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

.impact-lead {
  margin-bottom: 12px;
  color: #4b5563;
  font-size: 13px;
}

.impact-loading {
  padding: 20px 0;
  color: #6b7280;
  font-size: 13px;
}

.impact__grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 12px;
}

.impact__metric {
  padding: 14px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  background: #f8fafc;
}

.impact__label {
  font-size: 12px;
  color: #6b7280;
}

.impact__value {
  margin: 6px 0;
  font-size: 28px;
  font-weight: 700;
  color: #1d4ed8;
}

.impact__hint {
  font-size: 12px;
  line-height: 1.6;
  color: #6b7280;
}

.impact__extra {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 6px;
  background: #fffbeb;
  color: #92400e;
  font-size: 12px;
}
</style>
