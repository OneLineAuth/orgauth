<script setup lang="ts">
/**
 * TimeMachine —— 全局时间轴（右上角常驻）
 *
 * 交互契约（架构 v1.3 §七-1）：
 *  - 拖动切换时点；历史/未来模式全站只读，并显示醒目警告条；
 *  - 拖动中只更新草稿并即时改变滑块与文案，防抖 300ms 后才发请求（防抖逻辑在 store）；
 *  - 松手（@change）立刻 commit，不等防抖计时器；
 *  - 只读提示条通过 Teleport 挂到 App 顶部的 #orgauth-banner-host，
 *    这样它出现在页面最上方而不是被 header 的 flex 布局挤成一行小字。
 *
 * 为什么组件不自己防抖：见 stores/timeMachine.ts 文件头（全局唯一时间源）。
 */
import { computed, onBeforeUnmount, ref } from 'vue'
import dayjs from 'dayjs'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { DATE_FMT, TIMELINE_MAX, TIMELINE_MIN } from '@/utils/date'

const tm = useTimeMachineStore()

/**
 * 默认收起（2026-11-06 用户反馈）。
 *
 * 收起时只留一个紧凑胶囊（时光机 + 模式 + 当前日期），点开才显示滑块与快捷按钮。
 * 这样做的另一个好处：面板用 v-show 而不是 v-if，避免"拖动时反复卸载重建
 * 内部组件"——之前的 `Cannot set properties of null (setting '__vnode')`
 * 就是更新期组件被卸载引发的。
 */
const collapsed = ref(true)

const TOTAL_DAYS = dayjs(TIMELINE_MAX).diff(dayjs(TIMELINE_MIN), 'day')

/** 滑块位置 = 距起点天数（滑块用整数，避免小数抖动） */
const sliderValue = computed(() => dayjs(tm.draftAsOf).diff(dayjs(TIMELINE_MIN), 'day'))

const modeLabel = computed(() => {
  if (tm.mode === 'HISTORY') return '历史'
  if (tm.mode === 'FUTURE') return '未来'
  return '实时'
})

const lastLoadedText = computed(() => {
  if (!tm.lastLoadedAt) return ''
  return dayjs(tm.lastLoadedAt).format('HH:mm:ss')
})

/**
 * 认知时点 = 今天的"默认态"。
 *
 * 双时态里 as_known_at 缺省就是"现在"（我们此刻的记录）；只有审计举证场景
 * 才需要把它拨回过去，回答"当时系统里以为是这样"。UI 用显式开关，
 * 避免用户误以为"改日期"会同时改变两个轴。
 */
const knownAtActive = computed(() => tm.asKnownAt !== tm.today)

function onToggleKnownAt(on: boolean): void {
  if (!on) tm.setAsKnownAt(tm.today)
  else if (tm.asKnownAt > tm.draftAsOf) tm.setAsKnownAt(tm.draftAsOf)
}

function onPickKnownAt(v: string | null): void {
  if (!v) return
  tm.setAsKnownAt(v)
}

function onSlideInput(v: number | number[]): void {
  const days = Array.isArray(v) ? v[0] : v
  const date = dayjs(TIMELINE_MIN).add(days, 'day').format(DATE_FMT)
  tm.setDraftAsOf(date)
}

/** 松手：立刻落定，避免"手已经松了还在等 300ms" */
function onSlideEnd(): void {
  tm.commitNow()
}

function onPickDate(v: string | null): void {
  if (!v) return
  tm.goto(v)
}

/** 限制可选区间，避免用户拖到没数据的年份 */
function disabledDate(d: Date): boolean {
  const t = d.getTime()
  return t < new Date(TIMELINE_MIN).getTime() || t > new Date(TIMELINE_MAX).getTime()
}

/**
 * 认知时点不能晚于「今天」，也不该晚于业务时点：
 * "我们当时记录了什么"只能发生在业务事实之后或同一刻（as_known_at ≥ as_of 才是常识），
 * 早于 as_of 的认知在审计上无意义，且后端会按 fail-closed 拒绝。
 */
function disabledKnownAt(d: Date): boolean {
  const t = d.getTime()
  const min = new Date(TIMELINE_MIN).getTime()
  const max = new Date(tm.draftAsOf).getTime()
  return t < min || t > Math.min(max, new Date(tm.today).getTime())
}

onBeforeUnmount(() => {
  // 不动 store 的全局状态，只确保本组件相关的一次性回调不会泄漏
  tm.abortInflight()
})
</script>

<template>
  <!--
    历史/未来警告条已移到 App.vue 直接渲染（读同一个 store）。
    原因：Teleport 到 #orgauth-banner-host 在"模式切换 + 组件高频更新"时会触发
    `Cannot set properties of null (setting '__vnode')` —— 更新期 Teleport 子树
    被重新挂载而宿主 vnode 已失效。横幅本来就是外壳的一部分，没必要跨组件搬运。
  -->
  <div class="tm" :class="{ 'tm--collapsed': collapsed }">
    <!-- 收起态：一行紧凑信息 + 展开按钮 -->
    <button class="tm__toggle" type="button" @click="collapsed = !collapsed">
      <span class="tm__title">时光机</span>
      <span class="tm__mode" :class="`is-${tm.mode.toLowerCase()}`">{{ modeLabel }}</span>
      <span class="tm__pill-date">{{ tm.draftAsOf }}</span>
      <span v-if="knownAtActive" class="tm__pill-known" title="认知时点 as_known_at：当时记录">
        记录于 {{ tm.asKnownAt }}
      </span>
      <span class="tm__chevron">{{ collapsed ? '▾' : '▴' }}</span>
    </button>

    <!--
      展开态用 v-if 而不是 v-show：
      Element Plus 的 slider / date-picker 在 display:none 的容器里初始化时，
      内部 popper 拿不到挂载点，展开瞬间会抛
      `Cannot set properties of null (setting '__vnode')`（2026-11-06 用户实测）。
      每次展开重建一次的开销远小于一个难查的运行时异常。
    -->
    <div v-if="!collapsed" class="tm__body">
      <!-- 语义说明：这两个日期不是"同一件事的两种写法"，必须讲清区别 -->
      <div class="tm__semantics">
        <div class="tm__semantics-row">
          <span class="tm__semantics-tag">as_of</span>
          <span><b>当时事实</b>：组织树 / 部门详情 / 任职 / 判定，都返回该日期<b>生效</b>的状态</span>
        </div>
        <div class="tm__semantics-row">
          <span class="tm__semantics-tag tm__semantics-tag--known">as_known_at</span>
          <span><b>当时记录</b>：截至该日系统<b>已知</b>的信息，用于审计举证「当时我们以为是这样」</span>
        </div>
      </div>

      <div class="tm__controls">
        <span class="tm__label">业务时点 as_of</span>
        <el-slider
          class="tm__slider"
          :model-value="sliderValue"
          :min="0"
          :max="TOTAL_DAYS"
          :step="1"
          :show-tooltip="false"
          @input="onSlideInput"
          @change="onSlideEnd"
        />

        <el-date-picker
          class="tm__date"
          :model-value="tm.draftAsOf"
          type="date"
          size="small"
          value-format="YYYY-MM-DD"
          :clearable="false"
          :disabled-date="disabledDate"
          @update:model-value="onPickDate"
        />

        <div class="tm__quick">
          <el-button size="small" text @click="tm.shiftDays(-1)">‹ 日</el-button>
          <el-button size="small" text @click="tm.shiftMonths(-1)">‹ 月</el-button>
          <el-button size="small" text @click="tm.shiftMonths(1)">月 ›</el-button>
          <el-button size="small" :disabled="!tm.readOnly" @click="tm.resetToToday()">回到今天</el-button>
        </div>

        <span v-if="tm.pendingCommit" class="tm__hint">松开生效…</span>
        <span v-else-if="tm.loading" class="tm__hint">加载中…</span>
        <span v-else-if="lastLoadedText" class="tm__stamp">数据截至 {{ lastLoadedText }}</span>
      </div>

      <!-- 认知时点：默认＝今天；只有审计举证才需要回拨 -->
      <div class="tm__known">
        <el-checkbox
          :model-value="knownAtActive"
          size="small"
          @update:model-value="onToggleKnownAt($event as boolean)"
        >
          审计视角：同时指定认知时点 as_known_at
        </el-checkbox>
        <el-date-picker
          v-if="knownAtActive"
          class="tm__date"
          :model-value="tm.asKnownAt"
          type="date"
          size="small"
          value-format="YYYY-MM-DD"
          :clearable="false"
          :disabled-date="disabledKnownAt"
          @update:model-value="onPickKnownAt"
        />
        <span v-else class="tm__known-hint">当前按「今天的认知」查看（默认）</span>
      </div>
      <div v-if="knownAtActive" class="tm__known-tip">
        业务时点 {{ tm.committedAsOf }}（当时事实）· 认知时点 {{ tm.asKnownAt }}（当时记录）
      </div>
    </div>
  </div>
</template>

<style scoped lang="scss">
.tm {
  position: relative;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 3px 10px;
  background: #f8fafc;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  min-height: 34px;
}

.tm__toggle {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 2px 4px;
  background: transparent;
  border: 0;
  cursor: pointer;
  color: inherit;
  font: inherit;

  &:hover .tm__title {
    color: #1d4ed8;
  }
}

.tm__pill-date {
  font-size: 12px;
  color: #374151;
  font-variant-numeric: tabular-nums;
}

.tm__chevron {
  font-size: 10px;
  color: #9ca3af;
}

/* 展开面板改为浮层（绝对定位）：
   之前它是普通 flex 子项，展开时会把 header 撑宽、挤动导航与用户区（用户反馈"页面被撑开"）。
   浮层不影响父容器尺寸，展开/收起时其他元素纹丝不动。 */
.tm__body {
  position: absolute;
  top: calc(100% + 6px);
  right: 0;
  z-index: 30;
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 560px;
  padding: 10px 14px;
  background: #fff;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  box-shadow: 0 8px 24px rgba(15, 23, 42, 0.10);
  white-space: normal;
}

.tm__controls {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  white-space: nowrap;
}

.tm__label {
  font-size: 12px;
  color: #6b7280;
  flex: none;
}

/* 语义说明：把 as_of / as_known_at 的区别写在界面上，而不是只写在文档里 */
.tm__semantics {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  font-size: 12px;
  color: #334155;
  line-height: 1.45;
}

.tm__semantics-row {
  display: flex;
  align-items: baseline;
  gap: 6px;
}

.tm__semantics-tag {
  flex: none;
  padding: 0 6px;
  border-radius: 4px;
  background: #dbeafe;
  color: #1d4ed8;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  line-height: 18px;
}

.tm__semantics-tag--known {
  background: #fef3c7;
  color: #92400e;
}

.tm__known {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: #475569;
}

.tm__known-hint {
  color: #94a3b8;
}

.tm__known-tip {
  font-size: 12px;
  color: #92400e;
  background: #fffbeb;
  border: 1px dashed #fcd34d;
  border-radius: 4px;
  padding: 4px 8px;
}

.tm__pill-known {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 999px;
  background: #fef3c7;
  color: #92400e;
}

.tm__title {
  font-size: 12px;
  color: #6b7280;
}

.tm__mode {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 999px;
  &.is-live {
    background: #dcfce7;
    color: #166534;
  }
  &.is-history {
    background: #fef3c7;
    color: #92400e;
  }
  &.is-future {
    background: #e0e7ff;
    color: #3730a3;
  }
}

.tm__slider {
  width: 160px;
}

.tm__date {
  width: 132px;
}

.tm__quick {
  display: flex;
  gap: 2px;
}

.tm__hint {
  font-size: 12px;
  color: #2563eb;
  min-width: 64px;
}

.tm__stamp {
  font-size: 11px;
  color: #9ca3af;
  min-width: 64px;
}

.tm-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 16px;
  background: repeating-linear-gradient(135deg, #fef3c7, #fef3c7 12px, #fde68a 12px, #fde68a 24px);
  border-bottom: 1px solid #f59e0b;
  color: #78350f;
  font-size: 13px;
}

.tm-banner__icon {
  font-size: 14px;
}

.tm-banner__text {
  flex: 0 1 auto;
}

.tm-banner__spacer {
  flex: 1;
}

.tm-banner__btn {
  flex: none;
  padding: 2px 10px;
  font-size: 12px;
  background: #fff;
  border: 1px solid #d97706;
  color: #92400e;
  border-radius: 4px;
  cursor: pointer;
}
</style>
