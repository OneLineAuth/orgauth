/**
 * 变更向导 Store —— 四步向导的状态机
 *
 * 契约约束（§4、§5 / 裁决 Q7）：
 *  - 第 4 步只做**提交**（DRAFT → PENDING），不提供"执行"；执行在变更列表里做；
 *  - 预览请求字段：change_type / target_org_unit_id / sources[] / effect_date / member_plan[]；
 *  - 预览响应：blockings / warnings / infos / summary / items，行字段固定 8 个（+item_id）；
 *  - 请求体不带 tenant_id（契约 §0.2）。
 *
 * 状态机：TYPE → SOURCE → TARGET → PREVIEW →（提交）PENDING
 */
import { computed, reactive, ref } from 'vue'
import { defineStore } from 'pinia'
import dayjs from 'dayjs'
import type {
  AssignmentStrategy,
  BlockingLevel,
  ChangeEntityType,
  ChangeImpactItem,
  ChangeIssue,
  ChangeMemberPlanItem,
  ChangePreviewRequest,
  ChangePreviewResult,
  ChangeSourceInput,
  ChangeSubmitRequest,
  ChangeSubmitResponse,
  ChangeType
} from '@/types'
import { previewChange, submitChange } from '@/api/change'
import { useTimeMachineStore } from './timeMachine'

export type WizardStep = 1 | 2 | 3 | 4
export type PreviewState = 'idle' | 'loading' | 'ready' | 'error'

export const WIZARD_STEPS = [
  { step: 1 as WizardStep, key: 'type', title: '选择变更类型' },
  { step: 2 as WizardStep, key: 'source', title: '选择源组织' },
  { step: 3 as WizardStep, key: 'target', title: '选择目标与策略' },
  { step: 4 as WizardStep, key: 'preview', title: '影响预览与提交' }
]

const DRAFT_KEY = 'orgauth.change-wizard.draft'

export function itemKey(item: ChangeImpactItem): string {
  return item.item_id || `${item.entity_type}:${item.entity_id}`
}

/** 供 UI 展示 after_state 对象 */
export function renderAfterState(after: ChangeImpactItem['after_state']): string {
  const entries = Object.entries(after ?? {})
  if (!entries.length) return '—'
  return entries
    .map(([k, v]) => (v === null || v === '' ? `${k}: 空` : `${k}: ${String(v)}`))
    .join('；')
}

export function levelLabel(level: BlockingLevel): string {
  return level === 'BLOCK' ? '阻断' : level === 'WARN' ? '警告' : '提示'
}

export const useChangeWizardStore = defineStore('changeWizard', () => {
  const tm = useTimeMachineStore()

  const step = ref<WizardStep>(1)
  const maxVisited = ref<WizardStep>(1)

  const changeType = ref<ChangeType | null>(null)
  const effectDate = ref<string>(dayjs().add(1, 'day').format('YYYY-MM-DD'))
  /** 契约 §4：载体部门（MERGE 保留的那个 / SPLIT 的源 / MOVE 的子树根） */
  const targetOrgUnitId = ref<string>('')
  /** 契约 §4：sources[]，每项带策略与目标 */
  const sources = ref<ChangeSourceInput[]>([])
  const memberPlan = reactive<ChangeMemberPlanItem[]>([])
  const description = ref('')

  const preview = ref<ChangePreviewResult | null>(null)
  const previewState = ref<PreviewState>('idle')
  const previewError = ref<string | null>(null)

  /** 勾选覆盖：item_id → boolean（与后端默认 selected 分离） */
  const selection = ref<Record<string, boolean>>({})
  /** 已勾选"我已知悉"的 WARN 规则编号 */
  const acknowledged = ref<string[]>([])

  const submitting = ref(false)
  const submitResult = ref<ChangeSubmitResponse | null>(null)
  const submitError = ref<string | null>(null)
  /** 提交时撞到 409 的冲突单号（契约 §5：要能跳去处理） */
  const conflictChangeNo = ref<string | null>(null)

  // ---------------------------------------------------------------- 派生
  const isMerge = computed(() => changeType.value === 'MERGE')
  const isDissolve = computed(() => changeType.value === 'DISSOLVE')
  /**
   * MOVE / LEVEL_CHANGE 的"方向"与 MERGE/SPLIT 相反：
   * 后端契约 target_org_unit_id = 被搬节点，sources[0] = 新父部门；
   * 而向导里用户先选"被搬节点"，再选"新父部门"。两者在这里显式转换，
   * 不能让 UI 的命名直接决定请求体（否则会搬错方向且 200）。
   */
  const isMoveLike = computed(
    () => changeType.value === 'MOVE' || changeType.value === 'LEVEL_CHANGE'
  )
  const isLevelChange = computed(() => changeType.value === 'LEVEL_CHANGE')
  /** 预览有可勾选明细吗？结构类变更（MOVE/LEVEL_CHANGE）通常没有，不能因此禁止提交。 */
  const hasSelectableItems = computed(() =>
    items.value.some((i) => i.blocking_level !== 'BLOCK')
  )

  const blockings = computed<ChangeIssue[]>(() => preview.value?.blockings ?? [])
  const warnings = computed<ChangeIssue[]>(() => preview.value?.warnings ?? [])
  const infos = computed<ChangeIssue[]>(() => preview.value?.infos ?? [])
  const summary = computed(() => preview.value?.summary ?? null)

  const items = computed<ChangeImpactItem[]>(() => preview.value?.items ?? [])

  const itemsByType = computed<Record<ChangeEntityType, ChangeImpactItem[]>>(() => {
    const groups: Record<ChangeEntityType, ChangeImpactItem[]> = {
      ASSIGNMENT: [],
      REPORTING: [],
      ROLE: [],
      SCOPE_POLICY: [],
      POSITION: []
    }
    for (const it of items.value) groups[it.entity_type]?.push(it)
    return groups
  })

  function isSelected(item: ChangeImpactItem): boolean {
    return selection.value[itemKey(item)] ?? item.selected
  }

  const selectedItems = computed(() =>
    items.value.filter((i) => isSelected(i) && i.blocking_level !== 'BLOCK')
  )
  const selectedCount = computed(() => selectedItems.value.length)

  function selectedCountOf(type: ChangeEntityType): number {
    return itemsByType.value[type].filter((i) => isSelected(i) && i.blocking_level !== 'BLOCK').length
  }

  const hasUnackedWarning = computed(() =>
    warnings.value.some((w) => !acknowledged.value.includes(w.code))
  )

  /** 提交闸门：阻断清零 + 警告全部知悉 + 有明细时必须至少勾一行（结构变更可为 0 行） */
  const canSubmit = computed(
    () =>
      previewState.value === 'ready' &&
      preview.value !== null &&
      blockings.value.length === 0 &&
      !hasUnackedWarning.value &&
      (!hasSelectableItems.value || selectedCount.value > 0) &&
      !submitting.value
  )

  // ---------------------------------------------------------------- 勾选
  function toggleItem(item: ChangeImpactItem): void {
    if (item.blocking_level === 'BLOCK') return
    selection.value = { ...selection.value, [itemKey(item)]: !isSelected(item) }
  }

  function selectAllOfType(type: ChangeEntityType, value: boolean): void {
    const next = { ...selection.value }
    for (const it of itemsByType.value[type]) {
      if (it.blocking_level === 'BLOCK') continue
      next[itemKey(it)] = value
    }
    selection.value = next
  }

  function resetSelection(): void {
    const next: Record<string, boolean> = {}
    for (const it of preview.value?.items ?? []) next[itemKey(it)] = it.selected
    selection.value = next
  }

  // ---------------------------------------------------------------- 知悉
  function acknowledge(code: string, value = true): void {
    const set = new Set(acknowledged.value)
    if (value) set.add(code)
    else set.delete(code)
    acknowledged.value = [...set]
  }

  function acknowledgeAllWarnings(): void {
    acknowledged.value = warnings.value.map((w) => w.code)
  }

  const isAcknowledged = (code: string): boolean => acknowledged.value.includes(code)

  // ---------------------------------------------------------------- 源/目标
  function setChangeType(t: ChangeType): void {
    if (changeType.value === t) return
    changeType.value = t
    // 类型变了，源/目标/预览全部作废——否则会拿 SPLIT 的预览去提交 MERGE
    sources.value = []
    targetOrgUnitId.value = ''
    preview.value = null
    previewState.value = 'idle'
  }

  function addSource(orgUnitId: string): void {
    if (sources.value.some((s) => s.org_unit_id === orgUnitId)) {
      removeSource(orgUnitId)
      return
    }
    if (!isMerge.value) sources.value = []
    sources.value.push({ org_unit_id: orgUnitId, strategy: 'ALL_INHERIT', target_id: undefined })
    if (!targetOrgUnitId.value) targetOrgUnitId.value = orgUnitId
  }

  function removeSource(orgUnitId: string): void {
    sources.value = sources.value.filter((s) => s.org_unit_id !== orgUnitId)
    if (targetOrgUnitId.value === orgUnitId) targetOrgUnitId.value = sources.value[0]?.org_unit_id ?? ''
  }

  function setStrategy(orgUnitId: string, strategy: AssignmentStrategy): void {
    const s = sources.value.find((x) => x.org_unit_id === orgUnitId)
    if (s) s.strategy = strategy
  }

  function setSourceTarget(orgUnitId: string, targetId: string): void {
    const s = sources.value.find((x) => x.org_unit_id === orgUnitId)
    if (s) s.target_id = targetId
  }

  // ---------------------------------------------------------------- 步骤守卫
  const stepErrors = computed<string[]>(() => {
    const errs: string[] = []
    if (step.value === 1 && !changeType.value) errs.push('请选择变更类型')
    if (step.value === 2) {
      if (sources.value.length === 0) errs.push('请至少选择一个源组织')
      if (isMerge.value && sources.value.length < 2) errs.push('合并至少需要 2 个源组织')
      if (!isMerge.value && sources.value.length > 1) {
        errs.push('拆分/撤销/搬迁/层级调整只能有 1 个源组织')
      }
    }
    if (step.value === 3) {
      // MOVE / LEVEL_CHANGE 不用"载体部门"（targetOrgUnitId 在向导里只是被搬节点，自动带出）；
      // 真正必填的是 sources[0].target_id = 新父部门。
      if (isMoveLike.value) {
        if (!sources.value[0]?.target_id) errs.push('请指定新父部门')
      } else {
        if (!targetOrgUnitId.value) errs.push('请指定载体部门（target_org_unit_id）')
        for (const s of sources.value) {
          if (s.strategy !== 'MANUAL_LATER' && !s.target_id) {
            errs.push(`源 ${s.org_unit_id} 未指定迁移目标`)
          }
        }
      }
    }
    return errs
  })

  const canGoNext = computed(() => {
    if (step.value >= 4) return canSubmit.value
    return stepErrors.value.length === 0
  })

  function goNext(): boolean {
    if (!canGoNext.value) return false
    if (step.value < 4) {
      step.value = (step.value + 1) as WizardStep
      maxVisited.value = Math.max(maxVisited.value, step.value) as WizardStep
    }
    return true
  }

  function goBack(): void {
    if (step.value > 1) step.value = (step.value - 1) as WizardStep
  }

  function goToStep(target: WizardStep): boolean {
    if (target > maxVisited.value) return false
    step.value = target
    return true
  }

  // ---------------------------------------------------------------- 预览
  function buildPreviewRequest(): ChangePreviewRequest {
    if (!changeType.value) throw new Error('未选择变更类型')
    // MOVE / LEVEL_CHANGE：把向导里的(节点, 新父)转成后端的(target=节点, sources=[新父])。
    // 这一步不做，前端看起来"选对了"，后端会把新父当被搬节点，搬出一棵错误的子树。
    if (isMoveLike.value) {
      const moved = sources.value[0]
      const newParentId = moved?.target_id
      if (!moved) throw new Error('未选择被搬迁/调整的部门')
      if (!newParentId) throw new Error('未指定新父部门')
      return {
        change_type: changeType.value,
        target_org_unit_id: moved.org_unit_id,
        sources: [{ org_unit_id: newParentId, strategy: 'ALL_INHERIT' }],
        effect_date: effectDate.value,
        member_plan: []
      }
    }
    return {
      change_type: changeType.value,
      target_org_unit_id: targetOrgUnitId.value,
      sources: sources.value.map((s) => ({ ...s })),
      effect_date: effectDate.value,
      member_plan: [...memberPlan]
    }
  }

  /** 预览走 timeMachine.load：统一取消 / 骨架 / epoch 防旧响应回写 */
  async function runPreview(): Promise<void> {
    previewState.value = 'loading'
    previewError.value = null

    const result = await tm.load(async (_ctx, signal) => previewChange(buildPreviewRequest(), signal))

    if (!result) {
      if (tm.error) {
        previewState.value = 'error'
        previewError.value = tm.error.message
      }
      return
    }
    preview.value = result
    previewState.value = 'ready'
    resetSelection()
    // 条件变了 → 之前的"已悉知"失效
    acknowledged.value = []
  }

  /** 提交（只到 PENDING，绝不在这里执行） */
  async function submit(): Promise<boolean> {
    if (!canSubmit.value) return false
    submitting.value = true
    submitError.value = null
    conflictChangeNo.value = null
    try {
      const payload: ChangeSubmitRequest = {
        ...buildPreviewRequest(),
        items: selectedItems.value,
        acknowledged_codes: acknowledged.value
      }
      const resp = await submitChange(payload)
      submitResult.value = resp
      return true
    } catch (e) {
      submitError.value = (e as Error).message || '提交失败'
      const no = (e as { conflictChangeNo?: string }).conflictChangeNo
      if (no) conflictChangeNo.value = no
      return false
    } finally {
      submitting.value = false
    }
  }

  // ---------------------------------------------------------------- 草稿
  function persist(): void {
    try {
      sessionStorage.setItem(
        DRAFT_KEY,
        JSON.stringify({
          step: step.value,
          maxVisited: maxVisited.value,
          changeType: changeType.value,
          effectDate: effectDate.value,
          targetOrgUnitId: targetOrgUnitId.value,
          sources: sources.value,
          description: description.value
        })
      )
    } catch {
      /* ignore */
    }
  }

  function restore(): boolean {
    try {
      const raw = sessionStorage.getItem(DRAFT_KEY)
      if (!raw) return false
      const d = JSON.parse(raw) as Record<string, unknown>
      changeType.value = (d.changeType as ChangeType) ?? null
      effectDate.value = (d.effectDate as string) ?? effectDate.value
      targetOrgUnitId.value = (d.targetOrgUnitId as string) ?? ''
      sources.value = (d.sources as ChangeSourceInput[]) ?? []
      description.value = (d.description as string) ?? ''
      step.value = Math.min(Number(d.step) || 1, 4) as WizardStep
      maxVisited.value = Math.min(Number(d.maxVisited) || 1, 4) as WizardStep
      return true
    } catch {
      return false
    }
  }

  function clearDraft(): void {
    try {
      sessionStorage.removeItem(DRAFT_KEY)
    } catch {
      /* ignore */
    }
  }

  function reset(): void {
    step.value = 1
    maxVisited.value = 1
    changeType.value = null
    targetOrgUnitId.value = ''
    sources.value = []
    memberPlan.length = 0
    description.value = ''
    preview.value = null
    previewState.value = 'idle'
    previewError.value = null
    selection.value = {}
    acknowledged.value = []
    submitting.value = false
    submitResult.value = null
    submitError.value = null
    conflictChangeNo.value = null
    clearDraft()
  }

  return {
    // state
    step,
    maxVisited,
    changeType,
    effectDate,
    targetOrgUnitId,
    sources,
    memberPlan,
    description,
    preview,
    previewState,
    previewError,
    selection,
    acknowledged,
    submitting,
    submitResult,
    submitError,
    conflictChangeNo,
    // derived
    isMerge,
    isDissolve,
    isMoveLike,
    isLevelChange,
    hasSelectableItems,
    blockings,
    warnings,
    infos,
    summary,
    items,
    itemsByType,
    selectedItems,
    selectedCount,
    hasUnackedWarning,
    canSubmit,
    canGoNext,
    stepErrors,
    // actions
    isSelected,
    toggleItem,
    selectAllOfType,
    selectedCountOf,
    resetSelection,
    acknowledge,
    acknowledgeAllWarnings,
    isAcknowledged,
    setChangeType,
    addSource,
    removeSource,
    setStrategy,
    setSourceTarget,
    goNext,
    goBack,
    goToStep,
    buildPreviewRequest,
    runPreview,
    submit,
    persist,
    restore,
    clearDraft,
    reset
  }
})
