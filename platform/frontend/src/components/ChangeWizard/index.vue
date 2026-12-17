<script setup lang="ts">
/**
 * ChangeWizard —— 变更四步向导 + 影响预览面板
 *
 * 契约依据：
 *  - §4 预览请求 `{ change_type, target_org_unit_id, sources[], effect_date, member_plan[] }`
 *    响应 `{ blockings, warnings, infos, summary, items }`；
 *  - §5 **提交 ≠ 执行**：本组件只做到 `POST /org-changes`（DRAFT → PENDING），
 *    执行按钮在变更列表（ChangeView），绝不在向导里出现"开始执行"。
 *
 * 面板按 B3 §4 五段组织：
 *  ① 摘要  ② 阻断（不可勾选，只给 fix_hint）③ 警告（逐条"我已知悉"）
 *  ④ 明细（5 Tab，`after_state` 是对象，渲染成 key:value）
 *  ⑤ 提交确认（汇总数字 + 提交须知）；执行计划由后端在 execute 时返回，不在前端承诺
 */
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { AssignmentStrategy, ChangeEntityType, ChangeType, OrgTreeNode } from '@/types'
import {
  ASSIGNMENT_STRATEGY_LABEL,
  CHANGE_TYPE_LABEL,
  ENTITY_TYPE_LABEL,
  ITEM_ACTION_LABEL
} from '@/types'
import { useChangeWizardStore, renderAfterState } from '@/stores/changeWizard'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { useAuthStore } from '@/stores/auth'
import { PERMISSIONS, denyReason } from '@/auth/permissions'
import { downloadCsv, safeFileName } from '@/utils/export'
import { formatDate } from '@/utils/datetime'
import OrgTree from '@/components/OrgTree/index.vue'

const w = useChangeWizardStore()
const tm = useTimeMachineStore()
const auth = useAuthStore()

/** 统一时间展示：业务时点只到日，避免 "as_of 2026-11-18" 这类内部字段名出现在界面 */
const fmtDate = (value?: string | null): string => formatDate(value)

const emit = defineEmits<{
  (
    e: 'submitted',
    payload: { changeId: string; changeNo: string; changeType: ChangeType; effectDate: string }
  ): void
  (e: 'open-change', changeNo: string): void
  (e: 'cancel'): void
}>()

const STEPS = [
  { step: 1 as const, title: '选择类型', desc: '拆 / 合 / 撤 / 搬迁' },
  { step: 2 as const, title: '选择源', desc: '被变更的部门' },
  { step: 3 as const, title: '目标与策略', desc: '载体 + 迁移目标' },
  { step: 4 as const, title: '影响预览', desc: '阻断清零后提交' }
]

const TYPE_DESC: Record<ChangeType, string> = {
  SPLIT: '一个部门拆成 2 个以上，人员按策略迁往不同目标',
  MERGE: '多个部门合并为 1 个，必须同法人，被撤部门不能有在职人员',
  DISSOLVE: '撤销部门：必须无在职人员、无子部门、无未结业务',
  LEVEL_CHANGE: '层级升降（如三级升二级），只影响路径与汇报线',
  MOVE: '整棵子树搬迁到新上级或新法人，需防环路校验'
}

const TYPE_KEYS = (Object.keys(CHANGE_TYPE_LABEL) as Array<ChangeType | 'ROLLBACK'>)
  // 回滚是后端生成的工单类型，不能作为"发起新变更"的选项
  .filter((k): k is ChangeType => k !== 'ROLLBACK')
const TAB_KEYS: ChangeEntityType[] = ['ASSIGNMENT', 'REPORTING', 'ROLE', 'SCOPE_POLICY', 'POSITION']
const STRATEGIES = Object.keys(ASSIGNMENT_STRATEGY_LABEL) as AssignmentStrategy[]

const activeTab = ref<ChangeEntityType>('ASSIGNMENT')
const tabKeyword = ref('')
const busy = ref(false)

const summaryCards = computed(() => {
  const s = w.summary
  if (!s) return []
  return [
    { key: 'people', label: '受影响人数', value: s.affected_people, tone: 'normal' },
    { key: 'roles', label: '会失去权限的角色', value: s.roles_lost, tone: 'danger' },
    { key: 'reporting', label: '待重排汇报线', value: s.reporting_pending, tone: 'warn' },
    { key: 'orphan', label: '失效数据范围', value: s.orphan_policies, tone: 'warn' },
    { key: 'block', label: '阻断项', value: s.blocking_count, tone: s.blocking_count > 0 ? 'danger' : 'ok' },
    { key: 'cost', label: '预计耗时', value: `${(s.estimated_ms / 1000).toFixed(1)}s`, tone: 'normal' }
  ]
})

const tabItems = computed(() =>
  (w.itemsByType[activeTab.value] ?? []).filter((i) => {
    const kw = tabKeyword.value.trim().toLowerCase()
    if (!kw) return true
    return (
      i.display_name.toLowerCase().includes(kw) ||
      i.reason.toLowerCase().includes(kw) ||
      i.entity_id.toLowerCase().includes(kw)
    )
  })
)

const selectableCount = computed(
  () => (w.itemsByType[activeTab.value] ?? []).filter((i) => i.blocking_level !== 'BLOCK').length
)
const isAllSelected = computed(
  () => selectableCount.value > 0 && w.selectedCountOf(activeTab.value) === selectableCount.value
)

const canCreate = computed(() => auth.can(PERMISSIONS.CHANGE_CREATE))
const submitBlockReason = computed(() => {
  const denied = denyReason(tm.readOnly, canCreate.value, PERMISSIONS.CHANGE_CREATE)
  if (denied) return denied
  if (w.previewState === 'loading') return '影响预览计算中…'
  if (w.previewState === 'idle') return '请先完成影响预览'
  if (w.previewState === 'error') return '预览失败，请重试'
  if (w.blockings.length > 0) return `存在 ${w.blockings.length} 条阻断项，修复后才能提交`
  if (w.hasUnackedWarning) return '请逐条勾选「我已知悉」警告项'
  if (w.hasSelectableItems && w.selectedCount === 0) return '至少勾选一行影响明细'
  return ''
})

const sourceTitle = computed(() => (w.isMoveLike ? '被搬迁/调整部门' : '源组织'))
const sourceHint = computed(() => {
  if (w.isMerge) return '合并：选择 2 个以上部门'
  if (w.isMoveLike) return '搬迁/层级调整：只选 1 个部门，下一步再选新父部门'
  return '拆分/撤销：只选 1 个部门'
})
const moveNewParentId = computed(() => w.sources[0]?.target_id || '')

const sourceName = (id: string) => {
  const node = w.sources.find((s) => s.org_unit_id === id)
  return node ? id : id
}

const carrierName = computed(() => orgLabel(w.targetOrgUnitId))
function orgLabel(id?: string): string {
  if (!id) return '—'
  return id
}

// ---------------------------------------------------------------- 交互
function selectType(t: ChangeType): void {
  w.setChangeType(t)
}

function onSourceSelect(node: OrgTreeNode): void {
  if (node.lifecycle_status !== 'NORMAL') {
    ElMessage.warning(`${node.org_name} 已冻结/撤销，不能作为变更源`)
    return
  }
  w.addSource(node.org_unit_id)
}

function next(): void {
  if (w.step === 3) {
    if (!w.goNext()) {
      ElMessage.warning(w.stepErrors[0] || '请先完成当前步骤')
      return
    }
    activeTab.value = 'ASSIGNMENT'
    void w.runPreview()
    return
  }
  if (!w.goNext()) ElMessage.warning(w.stepErrors[0] || '请先完成当前步骤')
}

function back(): void {
  if (w.step === 1) {
    emit('cancel')
    return
  }
  w.goBack()
}

/** 重置整张表单（含草稿），用于“选错了/想重新来” */
async function resetWizard(): Promise<void> {
  try {
    await ElMessageBox.confirm(
      '重置会清空当前变更类型、源/目标、影响预览和已勾选明细，是否继续？',
      '重置表单',
      { type: 'warning', confirmButtonText: '重置', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  w.reset()
  activeTab.value = 'ASSIGNMENT'
  tabKeyword.value = ''
  pickerVisible.value = false
  ElMessage.success('表单已重置')
}

function onTargetPicked(orgUnitId: string): void {
  const sourceId = pickerFor.value
  if (!sourceId) return
  w.setSourceTarget(sourceId, orgUnitId)
  pickerVisible.value = false
}

function onCarrierPicked(orgUnitId: string): void {
  w.targetOrgUnitId = orgUnitId
  pickerFor.value = ''
  pickerVisible.value = false
}

const pickerVisible = ref(false)
const pickerFor = ref<string>('')

function openPicker(sourceId: string): void {
  pickerFor.value = sourceId
  pickerVisible.value = true
}

function openCarrierPicker(): void {
  pickerFor.value = ''
  pickerVisible.value = true
}

function onPickerSelect(node: OrgTreeNode): void {
  if (pickerFor.value) onTargetPicked(node.org_unit_id)
  else onCarrierPicked(node.org_unit_id)
}

function onStrategyChange(orgUnitId: string, v: string): void {
  w.setStrategy(orgUnitId, v as AssignmentStrategy)
}

function switchTab(t: ChangeEntityType): void {
  activeTab.value = t
  tabKeyword.value = ''
}

function exportCurrent(): void {
  const rows = tabItems.value
  if (!rows.length) {
    ElMessage.info('当前分组没有可导出的明细')
    return
  }
  const name = safeFileName(`影响明细_${ENTITY_TYPE_LABEL[activeTab.value]}_${w.changeType ?? 'preview'}`)
  downloadCsv(name, rows, [
    { key: 'entity_type', label: '实体类型', getter: (r) => ENTITY_TYPE_LABEL[r.entity_type] },
    { key: 'entity_id', label: '实体ID' },
    { key: 'display_name', label: '名称' },
    { key: 'action', label: '处置动作', getter: (r) => ITEM_ACTION_LABEL[r.action] },
    { key: 'selected', label: '是否勾选', getter: (r) => (w.isSelected(r) ? '是' : '否') },
    { key: 'blocking_level', label: '级别' },
    { key: 'reason', label: '原因' },
    { key: 'after_state', label: '变更后', getter: (r) => renderAfterState(r.after_state) }
  ])
}

async function doSubmit(): Promise<void> {
  if (submitBlockReason.value) {
    ElMessage.warning(submitBlockReason.value)
    return
  }
  busy.value = true
  try {
    const ok = await w.submit()
    if (ok && w.submitResult) {
      ElMessage.success(`已提交，单号 ${w.submitResult.change_no}，当前状态：待确认`)
      emit('submitted', {
        changeId: w.submitResult.change_id,
        changeNo: w.submitResult.change_no,
        changeType: (w.changeType ?? 'MERGE') as ChangeType,
        effectDate: w.effectDate
      })
    } else {
      ElMessage.error(w.submitError || '提交失败')
    }
  } finally {
    busy.value = false
  }
}

function openConflict(): void {
  if (w.conflictChangeNo) emit('open-change', w.conflictChangeNo)
}

onMounted(() => {
  const restored = w.restore()
  if (restored && w.step === 4) {
    if (!w.preview) void w.runPreview()
    return
  }
  if (restored) ElMessage.info('已恢复上次未完成的变更草稿')
})
</script>

<template>
  <div class="wizard">
    <ol class="wizard__steps">
      <li
        v-for="s in STEPS"
        :key="s.step"
        class="wizard__step"
        :class="{ 'is-active': w.step === s.step, 'is-done': w.step > s.step, 'is-locked': s.step > w.maxVisited }"
        @click="w.goToStep(s.step)"
      >
        <span class="wizard__step-no">{{ s.step }}</span>
        <span class="wizard__step-text">
          <strong>{{ s.title }}</strong>
          <small>{{ s.desc }}</small>
        </span>
      </li>
    </ol>

    <div class="wizard__body">
      <!-- ============================ 1. 类型 ============================ -->
      <section v-if="w.step === 1" class="pane">
        <h3 class="pane__title">这次要做什么变更？</h3>
        <p class="pane__hint">
          类型决定后续必填项与后端校验（R01–R16）。提交后不可改，只能撤回重发。
        </p>
        <div class="type-grid">
          <button
            v-for="t in TYPE_KEYS"
            :key="t"
            class="type-card"
            :class="{ 'is-active': w.changeType === t }"
            @click="selectType(t)"
          >
            <span class="type-card__name">{{ CHANGE_TYPE_LABEL[t] }}</span>
            <span class="type-card__code">{{ t }}</span>
            <span class="type-card__desc">{{ TYPE_DESC[t] }}</span>
          </button>
        </div>

        <div class="form-row">
          <label>生效日期</label>
          <el-date-picker
            v-model="w.effectDate"
            type="date"
            value-format="YYYY-MM-DD"
            size="small"
            :clearable="false"
          />
          <span class="form-row__hint">
            双时态写入：新记录 valid_from=生效日期，旧记录 valid_to=生效日期（闭开区间）
          </span>
        </div>
      </section>

      <!-- ============================ 2. 源 ============================ -->
      <section v-else-if="w.step === 2" class="pane pane--split">
        <div class="pane__tree">
          <OrgTree height="440px" :lazy="true" @select="onSourceSelect" />
        </div>
        <div class="pane__side">
          <h3 class="pane__title">
            {{ sourceTitle }}
            <span class="pane__badge">{{ w.isMerge ? '可多选' : '单选' }}</span>
          </h3>
          <p class="pane__hint">{{ sourceHint }}</p>
          <div class="chips">
            <span v-for="s in w.sources" :key="s.org_unit_id" class="chip">
              {{ s.org_unit_id }}
              <i class="chip__x" @click="w.removeSource(s.org_unit_id)">×</i>
            </span>
            <span v-if="w.sources.length === 0" class="chips__empty">尚未选择</span>
          </div>
          <el-alert
            v-if="w.sources.length"
            type="info"
            :closable="false"
            show-icon
            title="变更会占用该部门锁：同一部门同时只能有一个待确认、执行中或失败的变更"
          />
        </div>
      </section>

      <!-- ============================ 3. 目标与策略 ============================ -->
      <section v-else-if="w.step === 3" class="pane">
        <h3 class="pane__title">{{ w.isMoveLike ? '新父部门' : '载体部门与迁移目标' }}</h3>
        <p class="pane__hint">
          <template v-if="w.isMoveLike">
            选择「{{ w.targetOrgUnitId || '被调整部门' }}」的新上级。搬迁只改组织位置，
            <b>不迁移人员</b>；他们的数据范围会随新 path 变化。
          </template>
          <template v-else>
            载体部门（<code>target_org_unit_id</code>）是保留下来承接结构的那一个；
            每个源再各自指定迁移目标与人员策略。
          </template>
        </p>

        <div v-if="!w.isMoveLike" class="form-row">
          <label>载体部门</label>
          <el-input
            v-model="w.targetOrgUnitId"
            size="small"
            placeholder="选择保留的部门"
            style="width: 220px"
          />
          <el-button size="small" @click="openCarrierPicker">从组织树选择</el-button>
          <span class="form-row__hint">{{ carrierName }}</span>
        </div>

        <div v-for="s in w.sources" :key="s.org_unit_id" class="target-card">
          <div class="target-card__head">
            <span class="target-card__index">
              {{ w.isMoveLike ? '被调整：' : '源：' }}{{ sourceName(s.org_unit_id) }}
            </span>
          </div>
          <div class="target-card__grid">
            <div v-if="!w.isMoveLike" class="field">
              <span class="field__label">人员策略</span>
              <el-select
                :model-value="s.strategy"
                size="small"
                @update:model-value="(v: string) => onStrategyChange(s.org_unit_id, v)"
              >
                <el-option
                  v-for="st in STRATEGIES"
                  :key="st"
                  :label="ASSIGNMENT_STRATEGY_LABEL[st]"
                  :value="st"
                />
              </el-select>
            </div>
            <div class="field">
              <span class="field__label">{{ w.isMoveLike ? '新父部门' : '迁移目标' }}</span>
              <el-input
                :model-value="s.target_id || ''"
                size="small"
                :placeholder="w.isMoveLike ? '选择新的上级部门' : '选择目标部门'"
                @update:model-value="(v: string) => w.setSourceTarget(s.org_unit_id, v)"
              />
            </div>
            <el-button size="small" style="align-self: end" @click="openPicker(s.org_unit_id)">
              选择
            </el-button>
          </div>
          <div v-if="!w.isMoveLike && s.strategy === 'RATIO_HINT'" class="target-card__warn">
            比例只是解释规模，系统永不按比例自动分配；执行前必须改为逐人勾选
          </div>
          <div v-if="!w.isMoveLike && s.strategy === 'MANUAL_LATER'" class="target-card__warn">
            该策略会生成「待处理的任职迁移」待办，且该部门不可撤销（仍有在职人员）
          </div>
        </div>

        <el-alert
          v-if="w.isLevelChange"
          type="warning"
          :closable="false"
          show-icon
          title="层级调整一次只能升/降一级（R17）；跨级调整请改用「搬迁」"
        />

        <el-alert
          v-if="w.isDissolve"
          type="info"
          :closable="false"
          show-icon
          title="撤销不产生新的承载部门；若仍有在职人员，提交时会被 R03 阻断"
        />
      </section>

      <!-- ============================ 4. 影响预览 ============================ -->
      <section v-else class="pane pane--preview">
        <div v-if="w.previewState === 'loading'" class="preview-loading">
          <el-skeleton :rows="6" animated />
        </div>
        <div v-else-if="w.previewState === 'error'" class="state-block state-block--error">
          <div class="state-block__title">影响预览计算失败</div>
          <div class="state-block__desc">{{ w.previewError }}</div>
          <el-button size="small" @click="w.runPreview()">重试</el-button>
        </div>

        <template v-else-if="w.preview">
          <!-- ① 摘要 -->
          <div class="seg">
            <div class="seg__title">① 变更摘要</div>
            <div class="summary-grid">
              <div><span>变更类型</span><b>{{ w.changeType ? CHANGE_TYPE_LABEL[w.changeType] : '—' }}</b></div>
              <div><span>生效日期</span><b>{{ w.effectDate }}</b></div>
              <div>
                <span>{{ w.isMoveLike ? '被搬迁/调整部门' : '载体部门' }}</span>
                <b>{{ w.targetOrgUnitId || '—' }}</b>
              </div>
              <div v-if="w.isMoveLike">
                <span>新父部门</span>
                <b>{{ moveNewParentId || '—' }}</b>
              </div>
              <div v-else>
                <span>源 → 目标</span>
                <b>
                  {{ w.sources.map((s) => s.org_unit_id).join('、') }} →
                  {{ w.sources.map((s) => s.target_id || '（待分配）').join('、') }}
                </b>
              </div>
              <div><span>业务时点</span><b>{{ fmtDate(tm.committedAsOf) }}（认知时点 {{ fmtDate(tm.asKnownAt) }}）</b></div>
              <div><span>预览状态</span><b>只读 · 幂等 · 未落库</b></div>
            </div>
          </div>

          <!-- ② 阻断 -->
          <div class="seg">
            <div class="seg__title">
              ② 阻断项
              <span class="seg__count" :class="{ 'is-zero': w.blockings.length === 0 }">
                {{ w.blockings.length }}
              </span>
            </div>
            <div v-if="w.blockings.length === 0" class="seg__ok">没有阻断项</div>
            <ul v-else class="issue-list">
              <li v-for="i in w.blockings" :key="i.code + i.message" class="issue issue--block">
                <span class="issue__rule">{{ i.code }}</span>
                <div class="issue__main">
                  <div class="issue__msg">{{ i.message }}</div>
                  <div v-if="i.fix_hint" class="issue__fix">怎么修：{{ i.fix_hint }}</div>
                </div>
                <span class="issue__lock">不可勾选</span>
              </li>
            </ul>
          </div>

          <!-- ③ 警告 -->
          <div class="seg">
            <div class="seg__title">
              ③ 警告项
              <span class="seg__count">{{ w.warnings.length }}</span>
              <el-button
                v-if="w.warnings.length"
                size="small"
                text
                type="primary"
                @click="w.acknowledgeAllWarnings()"
              >
                全部知悉
              </el-button>
            </div>
            <div v-if="w.warnings.length === 0" class="seg__ok">没有警告项</div>
            <ul v-else class="issue-list">
              <li v-for="i in w.warnings" :key="i.code + i.message" class="issue issue--warn">
                <span class="issue__rule">{{ i.code }}</span>
                <div class="issue__main">
                  <div class="issue__msg">{{ i.message }}</div>
                  <div v-if="i.fix_hint" class="issue__fix">建议：{{ i.fix_hint }}</div>
                </div>
                <el-checkbox
                  :model-value="w.isAcknowledged(i.code)"
                  @change="(v: boolean | string | number) => w.acknowledge(i.code, Boolean(v))"
                >
                  我已知悉
                </el-checkbox>
              </li>
            </ul>
          </div>

          <div v-if="w.infos.length" class="seg">
            <div class="seg__title">提示（INFO）</div>
            <ul class="info-list">
              <li v-for="i in w.infos" :key="i.code + i.message">
                <span class="issue__rule">{{ i.code }}</span>{{ i.message }}
              </li>
            </ul>
          </div>

          <!-- ④ 明细 -->
          <div class="seg">
            <div class="seg__title">
              ④ 影响明细
              <span class="seg__sub">共 {{ w.items.length }} 行，已勾选 {{ w.selectedCount }} 行</span>
              <span class="seg__spacer" />
              <el-input
                v-model="tabKeyword"
                size="small"
                placeholder="搜索名称/原因/ID"
                clearable
                style="width: 180px"
              />
              <el-button size="small" @click="exportCurrent">导出本组 CSV</el-button>
            </div>

            <div class="tabs">
              <button
                v-for="t in TAB_KEYS"
                :key="t"
                class="tabs__item"
                :class="{ 'is-active': activeTab === t }"
                @click="switchTab(t)"
              >
                {{ ENTITY_TYPE_LABEL[t] }}
                <span class="tabs__count">{{ (w.itemsByType[t] ?? []).length }}</span>
              </button>
            </div>

            <div class="tab-toolbar">
              <el-checkbox
                :model-value="isAllSelected"
                :disabled="selectableCount === 0"
                @change="(v: boolean | string | number) => w.selectAllOfType(activeTab, Boolean(v))"
              >
                全选本组
              </el-checkbox>
              <span class="tab-toolbar__hint">
                未勾选 = 本次不处理；若原部门将被撤销，未勾选的人会变成阻断项
              </span>
            </div>

            <div class="table-wrap">
              <table class="impact-table">
                <thead>
                  <tr>
                    <th class="col-check" />
                    <th>名称</th>
                    <th class="col-action">处置</th>
                    <th class="col-level">级别</th>
                    <th>原因</th>
                    <th>变更后</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="it in tabItems"
                    :key="it.item_id"
                    :class="`row--${it.blocking_level.toLowerCase()}`"
                  >
                    <td class="col-check">
                      <el-checkbox
                        v-if="it.blocking_level !== 'BLOCK'"
                        :model-value="w.isSelected(it)"
                        @change="() => w.toggleItem(it)"
                      />
                      <span v-else class="row-lock" title="阻断项不可勾选">🔒</span>
                    </td>
                    <td class="cell-name">
                      <div>{{ it.display_name }}</div>
                      <small>{{ it.entity_id }}</small>
                    </td>
                    <td class="col-action">
                      <span class="tag" :class="`tag--${it.action.toLowerCase()}`">
                        {{ ITEM_ACTION_LABEL[it.action] }}
                      </span>
                    </td>
                    <td class="col-level">
                      <span class="level" :class="`level--${it.blocking_level.toLowerCase()}`">
                        {{ it.blocking_level }}
                      </span>
                    </td>
                    <td>{{ it.reason }}</td>
                    <td class="cell-after">{{ renderAfterState(it.after_state) }}</td>
                  </tr>
                  <tr v-if="tabItems.length === 0">
                    <td colspan="6" class="table-empty">该分组没有明细</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <!-- ⑤ 提交确认 -->
          <div class="seg">
            <div class="seg__title">⑤ 提交确认</div>
            <div class="summary-cards">
              <div v-for="c in summaryCards" :key="c.key" class="stat" :class="`stat--${c.tone}`">
                <div class="stat__value">{{ c.value }}</div>
                <div class="stat__label">{{ c.label }}</div>
              </div>
            </div>
            <p class="plan-note">
              提交后进入 <b>待确认</b> 并占用该部门的变更锁；
              <b>执行是另一个动作</b>，需在「变更记录」中由有变更执行权限的人发起。
              提交与执行不合并，避免"算完即生效"。
            </p>

            <el-alert
              v-if="w.conflictChangeNo"
              type="error"
              :closable="false"
              show-icon
              :title="`提交冲突：该部门已有进行中的变更（${w.conflictChangeNo}）`"
            >
              <el-button size="small" type="primary" link @click="openConflict">
                去处理该变更 →
              </el-button>
            </el-alert>
          </div>
        </template>
      </section>
    </div>

    <!-- 目标/载体选择器：复用虚拟滚动树 -->
    <el-dialog
      v-model="pickerVisible"
      :title="pickerFor ? '选择迁移目标' : '选择载体部门'"
      width="520px"
      append-to-body
    >
      <div class="picker">
        <OrgTree height="400px" :lazy="true" @select="onPickerSelect" />
      </div>
    </el-dialog>

    <footer class="wizard__footer">
      <el-button size="small" @click="back">{{ w.step === 1 ? '取消' : '上一步' }}</el-button>
      <el-button size="small" @click="resetWizard">重置</el-button>
      <span class="wizard__spacer" />
      <span v-if="tm.readOnly" class="wizard__readonly">历史/未来模式 · 只读</span>
      <el-button
        v-if="w.step < 4"
        size="small"
        type="primary"
        :disabled="!w.canGoNext"
        @click="next"
      >
        {{ w.step === 3 ? '计算影响' : '下一步' }}
      </el-button>
      <template v-else>
        <el-button size="small" :disabled="w.previewState === 'loading'" @click="w.runPreview()">
          重新预览
        </el-button>
        <el-tooltip :content="submitBlockReason || '提交后进入待确认，占锁等待执行'" placement="top">
          <span>
            <el-button
              size="small"
              type="primary"
              :disabled="!!submitBlockReason"
              :loading="busy || w.submitting"
              @click="doSubmit"
            >
              提交（进入待确认）
            </el-button>
          </span>
        </el-tooltip>
      </template>
    </footer>
  </div>
</template>

<style scoped lang="scss">
.wizard {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: #fff;
}

.wizard__steps {
  display: flex;
  gap: 8px;
  padding: 12px 16px;
  border-bottom: 1px solid #e5e7eb;
  list-style: none;
  margin: 0;
}

.wizard__step {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-radius: 6px;
  cursor: pointer;
  color: #6b7280;
  border: 1px solid transparent;

  &.is-active {
    background: #eff6ff;
    border-color: #bfdbfe;
    color: #1d4ed8;
  }
  &.is-done {
    color: #166534;
  }
  &.is-locked {
    cursor: not-allowed;
    opacity: 0.5;
  }
}

.wizard__step-no {
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: #e5e7eb;
  color: #374151;
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  justify-content: center;

  .is-active & {
    background: #2563eb;
    color: #fff;
  }
  .is-done & {
    background: #16a34a;
    color: #fff;
  }
}

.wizard__step-text {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
  small {
    color: #9ca3af;
    font-size: 11px;
  }
}

.wizard__body {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.pane {
  padding: 20px 24px;
  &--split {
    display: grid;
    grid-template-columns: 320px 1fr;
    gap: 24px;
  }
  &--preview {
    display: flex;
    flex-direction: column;
    gap: 14px;
  }
}

.pane__title {
  margin: 0 0 6px;
  font-size: 15px;
  color: #111827;
  display: flex;
  align-items: center;
  gap: 8px;
}

.pane__badge {
  font-size: 11px;
  background: #eef2ff;
  color: #4338ca;
  padding: 1px 6px;
  border-radius: 4px;
}

.pane__hint {
  margin: 0 0 14px;
  font-size: 12px;
  color: #6b7280;
  line-height: 1.7;
}

.pane__tree {
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  overflow: hidden;
}

.type-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 12px;
  margin-bottom: 20px;
}

.type-card {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 14px;
  text-align: left;
  background: #fff;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  cursor: pointer;
  transition: all 0.15s;

  &:hover {
    border-color: #93c5fd;
  }
  &.is-active {
    border-color: #2563eb;
    background: #eff6ff;
    box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.12);
  }
}

.type-card__name {
  font-size: 14px;
  font-weight: 600;
  color: #111827;
}
.type-card__code {
  font-size: 11px;
  color: #9ca3af;
  font-family: ui-monospace, monospace;
}
.type-card__desc {
  font-size: 12px;
  color: #6b7280;
  line-height: 1.5;
}

.form-row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 14px;
  font-size: 13px;

  label {
    width: 108px;
    color: #4b5563;
    flex: none;
  }
}

.form-row__hint {
  font-size: 11px;
  color: #9ca3af;
}

.chips {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}

.chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  background: #eff6ff;
  color: #1d4ed8;
  border-radius: 4px;
  font-size: 12px;
}

.chip__x {
  cursor: pointer;
  font-style: normal;
  color: #60a5fa;
}

.chips__empty {
  font-size: 12px;
  color: #9ca3af;
}

.target-card {
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 12px;
  margin-bottom: 12px;
}

.target-card__head {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
}

.target-card__index {
  font-size: 13px;
  font-weight: 600;
  color: #374151;
}

.target-card__grid {
  display: grid;
  grid-template-columns: 260px 1fr auto;
  gap: 12px;
  align-items: end;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.field__label {
  font-size: 11px;
  color: #6b7280;
}

.target-card__warn {
  margin-top: 8px;
  font-size: 11px;
  color: #92400e;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 4px;
  padding: 4px 8px;
}

.seg {
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 12px 14px;
}

.seg__title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
  color: #111827;
  margin-bottom: 10px;
}

.seg__count {
  font-size: 11px;
  background: #fee2e2;
  color: #991b1b;
  padding: 1px 7px;
  border-radius: 999px;

  &.is-zero {
    background: #dcfce7;
    color: #166534;
  }
}

.seg__sub {
  font-size: 11px;
  font-weight: 400;
  color: #6b7280;
}

.seg__spacer {
  flex: 1;
}

.seg__ok {
  font-size: 12px;
  color: #16a34a;
}

.summary-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(240px, 1fr));
  gap: 10px 16px;
  font-size: 12px;

  span {
    color: #6b7280;
    margin-right: 8px;
  }
  b {
    color: #111827;
    font-weight: 500;
  }
}

.issue-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.issue {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px;
  border-radius: 6px;
  font-size: 12px;

  &--block {
    background: #fef2f2;
    border: 1px solid #fecaca;
  }
  &--warn {
    background: #fffbeb;
    border: 1px solid #fde68a;
  }
}

.issue__rule {
  flex: none;
  font-family: ui-monospace, monospace;
  font-size: 11px;
  background: rgba(0, 0, 0, 0.06);
  padding: 1px 5px;
  border-radius: 3px;
  color: #374151;
}

.issue__main {
  flex: 1;
  min-width: 0;
}

.issue__msg {
  color: #111827;
  font-weight: 500;
  line-height: 1.5;
}

.issue__fix {
  color: #6b7280;
  margin-top: 3px;
  line-height: 1.5;
}

.issue__lock {
  flex: none;
  font-size: 11px;
  color: #b91c1c;
}

.info-list {
  margin: 0;
  padding: 0;
  list-style: none;
  font-size: 12px;
  color: #4b5563;

  li {
    display: flex;
    gap: 8px;
    padding: 4px 0;
  }
}

.summary-cards {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 10px;
}

.stat {
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 10px 12px;
  background: #fff;

  &--danger {
    background: #fef2f2;
    border-color: #fecaca;
  }
  &--warn {
    background: #fffbeb;
    border-color: #fde68a;
  }
  &--ok {
    background: #f0fdf4;
    border-color: #bbf7d0;
  }
}

.stat__value {
  font-size: 24px;
  font-weight: 700;
  color: #111827;
  line-height: 1.1;

  .stat--danger & {
    color: #b91c1c;
  }
}

.stat__label {
  margin-top: 4px;
  font-size: 11px;
  color: #6b7280;
}

.plan-note {
  margin: 12px 0 8px;
  font-size: 12px;
  color: #6b7280;
  line-height: 1.7;
}

.tabs {
  display: flex;
  gap: 2px;
  border-bottom: 1px solid #e5e7eb;
  margin-bottom: 8px;
}

.tabs__item {
  padding: 8px 12px;
  font-size: 13px;
  background: transparent;
  border: none;
  border-bottom: 2px solid transparent;
  cursor: pointer;
  color: #6b7280;

  &.is-active {
    color: #2563eb;
    border-bottom-color: #2563eb;
    font-weight: 500;
  }
}

.tabs__count {
  font-size: 11px;
  color: #9ca3af;
  margin-left: 4px;
}

.tab-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 6px;
}

.tab-toolbar__hint {
  font-size: 11px;
  color: #9ca3af;
}

.table-wrap {
  max-height: 320px;
  overflow: auto;
  border: 1px solid #eef0f3;
  border-radius: 6px;
}

.impact-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;

  th {
    position: sticky;
    top: 0;
    z-index: 1;
    background: #f9fafb;
    color: #6b7280;
    font-weight: 500;
    text-align: left;
    padding: 8px;
    border-bottom: 1px solid #e5e7eb;
    white-space: nowrap;
  }

  td {
    padding: 8px;
    border-bottom: 1px solid #f3f4f6;
    vertical-align: top;
    color: #374151;
  }

  .col-check {
    width: 36px;
    text-align: center;
  }
  .col-action {
    width: 84px;
  }
  .col-level {
    width: 72px;
  }
}

.cell-name {
  min-width: 180px;
  small {
    color: #9ca3af;
    font-size: 11px;
  }
}

.cell-after {
  color: #1d4ed8;
}

.row--block {
  background: #fff7f7;
}

.row-lock {
  font-size: 11px;
}

.tag {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 4px;
  background: #f3f4f6;
  color: #4b5563;

  &--migrate {
    background: #dbeafe;
    color: #1e40af;
  }
  &--rebuild {
    background: #ede9fe;
    color: #5b21b6;
  }
  &--invalidate {
    background: #fee2e2;
    color: #991b1b;
  }
  &--keep {
    background: #f3f4f6;
    color: #4b5563;
  }
  &--close {
    background: #fef3c7;
    color: #92400e;
  }
}

.level {
  font-size: 11px;
  font-weight: 600;

  &--block {
    color: #b91c1c;
  }
  &--warn {
    color: #b45309;
  }
  &--info {
    color: #6b7280;
  }
}

.table-empty {
  text-align: center;
  color: #9ca3af;
  padding: 24px 0 !important;
}

.wizard__footer {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 16px;
  border-top: 1px solid #e5e7eb;
  background: #fff;
}

.wizard__spacer {
  flex: 1;
}

.wizard__readonly {
  font-size: 12px;
  color: #92400e;
  background: #fef3c7;
  padding: 2px 8px;
  border-radius: 4px;
}

.preview-loading {
  padding: 24px;
}

.picker {
  height: 400px;
  border: 1px solid #e5e7eb;
  border-radius: 6px;
  overflow: hidden;
}
</style>
