/**
 * 全局时间轴 Store —— 全站唯一的时间事实源
 *
 * 设计取舍（每一条都是为了不出现"两个时间"）：
 *
 * 1) 双状态：draft / committed
 *    - draftAsOf  ：滑块位置，随 pointermove 立即变化，**不发请求**；
 *    - committedAsOf：防抖 300ms 后的落定值，所有接口与列表都以它为准。
 *    只读判定用 draft 而不是 committed —— 用户一旦把滑块拖进历史，
 *    哪怕 300ms 请求还没回来，界面必须**立刻锁定**（宁可我多点一次，也不能改到历史）。
 *
 * 2) 防抖放在 store，不放组件
 *    时间轴是全局的，多个页面/组件都可能触发时间变更（滑块、面包屑、URL、时间轴面板）。
 *    防抖若放组件，就会出现"两个组件各自 300ms，合起来打两次请求"。
 *    放 store 后：同一时间窗内只有一次 commit，且 cancel/flush 只有一份实现。
 *
 * 3) 取消用 AbortController + epoch 双保险
 *    只 abort 不够：被 abort 的旧请求可能在 abort 之后才 reject，
 *    而新请求可能先返回，此时旧数据若仍写进组件就会"回退时间"。
 *    因此每次 load 递增 epoch，只有 epoch 最新的响应才允许落地。
 *
 * 4) 骨架屏不是 loading 的别名
 *    loading 立刻置 true（驱动按钮转圈），骨架屏延迟 120ms 才出现、至少停留 200ms，
 *    否则拖滑块时骨架屏会疯狂闪烁，比空白更难受。
 */
import { computed, ref, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import dayjs from 'dayjs'
import type { AuthzContext, ISODate, NormalizedError } from '@/types'
import { TIMELINE_MAX, TIMELINE_MIN, clampToTimeline, formatDate, todayISO } from '@/utils/date'
import { debounce } from '@/utils/debounce'
import { isAbortError, normalizeError } from '@/utils/error'

/** 时间轴所处模式 */
export type TimeMode = 'LIVE' | 'HISTORY' | 'FUTURE'

export const TIME_DEBOUNCE_MS = 300
const SKELETON_DELAY_MS = 120
const SKELETON_MIN_MS = 200

/** 模块加载时冻结"今天"，避免用户挂机跨天后基准漂移 */
const FROZEN_TODAY = todayISO()

export const useTimeMachineStore = defineStore('timeMachine', () => {
  // ---------------------------------------------------------------- 状态
  /** 滑块草稿值（立即变化） */
  const draftAsOf = ref<ISODate>(FROZEN_TODAY)
  /** 已提交值（驱动请求） */
  const committedAsOf = ref<ISODate>(FROZEN_TODAY)
  /** 认知时间：截至哪天我们"已经知道" —— 补录/回溯场景才需要改 */
  const asKnownAt = ref<ISODate>(FROZEN_TODAY)

  /** 请求中（驱动按钮 loading） */
  const loading = ref(false)
  /** 骨架屏可见 */
  const skeleton = ref(false)
  /** 最近一次加载错误 */
  const error = ref<NormalizedError | null>(null)
  /** 最近一次成功加载的时间戳，用于"数据缓存于 xx 秒前"提示 */
  const lastLoadedAt = ref(0)
  /** 已提交上下文的版本号：视图 watch 它来重拉数据 */
  const contextVersion = ref(0)
  /** 是否有未落定的防抖（滑块还在拖） */
  const pendingCommit = ref(false)

  const inflight = shallowRef<AbortController | null>(null)
  let epoch = 0
  let skeletonTimer: ReturnType<typeof setTimeout> | null = null
  let skeletonShownAt = 0

  // ---------------------------------------------------------------- 派生
  const today = computed(() => FROZEN_TODAY)

  /** 模式按草稿判断，保证只读立即生效 */
  const mode = computed<TimeMode>(() => {
    const d = draftAsOf.value
    if (d < FROZEN_TODAY) return 'HISTORY'
    if (d > FROZEN_TODAY) return 'FUTURE'
    return 'LIVE'
  })

  const committedMode = computed<TimeMode>(() => {
    const d = committedAsOf.value
    if (d < FROZEN_TODAY) return 'HISTORY'
    if (d > FROZEN_TODAY) return 'FUTURE'
    return 'LIVE'
  })

  /**
   * 全站只读开关。基于 draft —— 见文件头注释 1)。
   * 所有"写"按钮都应该是 :disabled={readOnly}，并且**不能**通过 CSS pointer-events 隐藏，
   * 否则键盘/回车仍可触发（原型里正是用 pointer-events 实现的，属于缺陷）。
   */
  const readOnly = computed(() => mode.value !== 'LIVE')

  const isHistory = computed(() => mode.value === 'HISTORY')
  const isFuture = computed(() => mode.value === 'FUTURE')

  /** 已提交给后端的判定上下文 */
  const context = computed<AuthzContext>(() => ({
    as_of: committedAsOf.value,
    as_known_at: asKnownAt.value
  }))

  /** 已提交 + 视图组合成请求可用的 key，供缓存/去重 */
  const contextKey = computed(
    () => `${context.value.as_of}@${context.value.as_known_at}#${contextVersion.value}`
  )

  /**
   * 顶部警告条文案。
   *
   * 2026-11-19：必须显式写出「当前为历史时点：YYYY-MM-DD（as_of）」——
   * 用户选完时间后最常见的问题是"到底生效没有"。只写"历史模式"不含具体日期，
   * 无法与刚选的那天对上。as_known_at 非默认值时一并展示，否则用户会以为
   * "当时记录"也在生效。
   */
  const bannerText = computed(() => {
    const known = asKnownAt.value !== FROZEN_TODAY
    const knownText = known
      ? `；认知时点 ${formatDate(asKnownAt.value)}（as_known_at，当时记录）`
      : ''
    if (mode.value === 'HISTORY') {
      return `当前为历史时点：${formatDate(draftAsOf.value)}（as_of）${knownText}。页面只读，请先「回到今天」再修改。`
    }
    if (mode.value === 'FUTURE') {
      return `当前为未来时点：${formatDate(draftAsOf.value)}（as_of）${knownText}。页面只读，请先「回到今天」再修改。`
    }
    return ''
  })

  /** 滑块百分比，供轨道染色 */
  const progress = computed(() => {
    const min = dayjs(TIMELINE_MIN).valueOf()
    const max = dayjs(TIMELINE_MAX).valueOf()
    const cur = dayjs(draftAsOf.value).valueOf()
    if (max === min) return 0
    return Math.min(100, Math.max(0, ((cur - min) / (max - min)) * 100))
  })

  // ---------------------------------------------------------------- 骨架屏
  function scheduleSkeleton(): void {
    clearSkeletonTimer()
    skeletonTimer = setTimeout(() => {
      skeleton.value = true
      skeletonShownAt = Date.now()
    }, SKELETON_DELAY_MS)
  }

  function clearSkeletonTimer(): void {
    if (skeletonTimer) {
      clearTimeout(skeletonTimer)
      skeletonTimer = null
    }
  }

  function finishSkeleton(): void {
    clearSkeletonTimer()
    if (!skeleton.value) return
    const elapsed = Date.now() - skeletonShownAt
    const wait = Math.max(0, SKELETON_MIN_MS - elapsed)
    setTimeout(() => {
      skeleton.value = false
    }, wait)
  }

  // ---------------------------------------------------------------- 请求编排
  /** 取消当前在途请求（时间轴变更、组件卸载都要调） */
  function abortInflight(): void {
    if (inflight.value) {
      inflight.value.abort()
      inflight.value = null
    }
  }

  /**
   * 以当前时间上下文执行一次可取消的加载。
   * 组件只负责提供 loader，防抖/取消/骨架/错误全部由 store 统一处理。
   *
   * @returns 成功返回数据；被取消或被更新的一次请求取代时返回 null
   */
  async function load<T>(
    loader: (ctx: AuthzContext, signal: AbortSignal) => Promise<T>
  ): Promise<T | null> {
    abortInflight()
    const controller = new AbortController()
    inflight.value = controller
    const myEpoch = ++epoch

    loading.value = true
    error.value = null
    scheduleSkeleton()

    try {
      const data = await loader(context.value, controller.signal)
      if (myEpoch !== epoch) return null // 已被更新的请求取代，丢弃
      lastLoadedAt.value = Date.now()
      return data
    } catch (e) {
      if (myEpoch === epoch && !isAbortError(e)) {
        error.value = normalizeError(e)
      }
      return null
    } finally {
      if (myEpoch === epoch) {
        loading.value = false
        inflight.value = null
        finishSkeleton()
      }
    }
  }

  /** 手动重试：保留当前上下文，重跑 loader（错误态"重试"按钮用） */
  async function retry<T>(loader: (ctx: AuthzContext, signal: AbortSignal) => Promise<T>) {
    return load(loader)
  }

  // ---------------------------------------------------------------- 提交（防抖落定）
  function applyCommit(value: ISODate): void {
    pendingCommit.value = false
    if (value === committedAsOf.value) return

    committedAsOf.value = value
    // as_known_at 不随 as_of 自动变化：它表示"我们站在哪一刻看过去"，
    // 默认就是今天。只有补录/回溯审计场景才通过 setAsKnownAt 显式改。
    // 但业务时点被拖到认知时点之后时必须把认知时点一起顶上去，
    // 否则会发出 as_known_at < as_of 的非法组合（后端 400）。
    if (asKnownAt.value < value) asKnownAt.value = value
    // 注意：UI 权限来自 /auth/me（契约 §1，不区分时点），因此时点切换不需要清权限缓存；
    // 但与数据相关的缓存/请求必须失效，由 contextVersion 驱动。
    contextVersion.value += 1
  }

  const debouncedCommit = debounce((v: ISODate) => applyCommit(v), TIME_DEBOUNCE_MS)

  /** 滑块 input：只改草稿，不请求；只读立即生效 */
  function setDraftAsOf(value: ISODate): void {
    const next = clampToTimeline(value)
    if (!next) return
    if (next === draftAsOf.value) return
    draftAsOf.value = next
    pendingCommit.value = true
    debouncedCommit(next)
  }

  /** 滑块 change / pointerup：立刻落定，不等 300ms */
  function commitNow(): void {
    debouncedCommit.flush()
    // flush 只会在有挂起调用时触发；手动再兜一次，保证一定落定
    if (pendingCommit.value || committedAsOf.value !== draftAsOf.value) {
      applyCommit(draftAsOf.value)
    }
  }

  /** 精确跳转（日期选择器 / URL 直达） */
  function goto(value: ISODate, immediate = true): void {
    setDraftAsOf(value)
    if (immediate) commitNow()
  }

  function shiftDays(days: number): void {
    goto(dayjs(draftAsOf.value).add(days, 'day').format('YYYY-MM-DD'))
  }

  function shiftMonths(months: number): void {
    goto(dayjs(draftAsOf.value).add(months, 'month').format('YYYY-MM-DD'))
  }

  /** 回到今天：必须同步重置 as_known_at，否则会残留"过去的知识" */
  function resetToToday(): void {
    const wasHistorical = committedAsOf.value !== FROZEN_TODAY
    debouncedCommit.cancel()
    pendingCommit.value = false
    draftAsOf.value = FROZEN_TODAY
    asKnownAt.value = FROZEN_TODAY
    applyCommit(FROZEN_TODAY)
    // 本来就在今天：applyCommit 会提前 return，此时仍需让视图重拉一次（用户点了"回到今天"就是要刷新）
    if (!wasHistorical) {
      contextVersion.value += 1
    }
  }

  /**
   * 高级：修改认知时间（仅"补录/回溯审计"场景暴露入口）。
   *
   * 约束（与后端 TemporalQuery 一致）：
   *  - 不能晚于今天（"当时记录"不可能来自未来）；
   *  - 不能早于业务时点（先有事实、后有记录；早于 as_of 的认知没有业务含义）。
   * 违规值直接夹到合法区间，而不是发一个必然 400 的请求。
   */
  function setAsKnownAt(value: ISODate): void {
    const clamped = clampToTimeline(value)
    if (!clamped) return
    let next = clamped
    if (next > FROZEN_TODAY) next = FROZEN_TODAY
    if (next < committedAsOf.value) next = committedAsOf.value
    if (next === asKnownAt.value) return
    asKnownAt.value = next
    contextVersion.value += 1
  }

  /** 组件卸载 / 路由切换时调用，避免定时器泄漏与幽灵请求 */
  function dispose(): void {
    debouncedCommit.cancel()
    pendingCommit.value = false
    abortInflight()
    clearSkeletonTimer()
    skeleton.value = false
    loading.value = false
  }

  return {
    // 状态
    draftAsOf,
    committedAsOf,
    asKnownAt,
    loading,
    skeleton,
    error,
    lastLoadedAt,
    contextVersion,
    pendingCommit,
    // 派生
    today,
    mode,
    committedMode,
    readOnly,
    isHistory,
    isFuture,
    context,
    contextKey,
    bannerText,
    progress,
    timelineMin: TIMELINE_MIN,
    timelineMax: TIMELINE_MAX,
    // 动作
    setDraftAsOf,
    commitNow,
    goto,
    shiftDays,
    shiftMonths,
    resetToToday,
    setAsKnownAt,
    load,
    retry,
    abortInflight,
    dispose
  }
})
