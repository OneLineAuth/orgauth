<script setup lang="ts">
/**
 * 运维指标：只读可视化 GET /api/v1/insights/metrics。
 *
 * 三条硬口径（接口文档已冻结，前端不得改写）：
 * 1. DENY 是正常判定，不是错误率；
 * 2. latency_p95_ms = null 表示无样本，不显示 0ms；
 * 3. stale_changes 恒为 null 且出现在 unavailable_metrics，必须显式展示“不可用”，不补 0。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getOpsMetrics } from '@/api'
import type { OpsMetrics, OpsMetricsWindow } from '@/types'
import { formatDateTime } from '@/utils/datetime'
import { formatCount, formatLatencyP95, formatPercent } from '@/utils/format'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'

const AUTO_REFRESH_MS = 60_000

const WINDOW_OPTIONS: { label: string; value: OpsMetricsWindow }[] = [
  { label: '1h', value: '1h' },
  { label: '24h', value: '24h' },
  { label: '7d', value: '7d' }
]

const timeWindow = ref<OpsMetricsWindow>('24h')
const autoRefresh = ref(false)
const loading = ref(false)
const error = ref<string | null>(null)
const metrics = ref<OpsMetrics | null>(null)

/** note 默认展开，保证口径全文可见；用户可折叠 */
const noteOpen = ref<string[]>(['note'])

let timer: number | null = null

const generatedAtText = computed(() =>
  metrics.value ? formatDateTime(metrics.value.generated_at) : '—'
)

/** decision_count=0：不渲染一排 0 值卡片 */
const isEmpty = computed(() => metrics.value?.decision_count === 0)

/** P95 缺失（null，或者字段未下发）时都必须显示“无样本”，不能落到 0 */
const p95Missing = computed(() => {
  const value = metrics.value?.latency_p95_ms
  return value === null || value === undefined
})

const pathSplit = computed(() => {
  const split = metrics.value?.decision_path_split
  return {
    fast: split?.fast ?? 0,
    temporal: split?.temporal ?? 0,
    unknown: split?.unknown ?? 0
  }
})

const pathTotal = computed(
  () => pathSplit.value.fast + pathSplit.value.temporal + pathSplit.value.unknown
)

/** 三项之和必须等于总量；不等即数据异常，页面要明示而不是静默 */
const pathMismatch = computed(() => {
  if (!metrics.value || metrics.value.decision_count === 0) return false
  return pathTotal.value !== metrics.value.decision_count
})

const pathRows = computed(() => {
  const total = pathTotal.value
  return [
    { key: 'fast', label: 'FAST（当前态快照）', value: pathSplit.value.fast },
    { key: 'temporal', label: 'TEMPORAL（时态回源）', value: pathSplit.value.temporal },
    { key: 'unknown', label: 'unknown（V22 前历史行）', value: pathSplit.value.unknown }
  ].map((row) => ({
    ...row,
    percent: total > 0 ? (row.value / total) * 100 : 0,
    percentText: total > 0 ? formatPercent((row.value / total) * 100) : '不可用'
  }))
})

/**
 * 不可用指标：以 unavailable_metrics 为准；stale_changes 为 null 也按不可用展示。
 * 不显示 0、不显示 “-”，避免把“未采集”误读成“没有问题”。
 */
const unavailableCards = computed(() => {
  const data = metrics.value
  if (!data) return []
  const names = new Set<string>(data.unavailable_metrics ?? [])
  if (data.stale_changes === null || data.stale_changes === undefined) {
    names.add('stale_changes')
  }
  return [...names].map((name) => ({
    name,
    label: name === 'stale_changes' ? '超 24h 未物化变更（stale_changes）' : name,
    hint:
      name === 'stale_changes'
        ? '该项需运维侧采集，见 platform/ops/metrics.sql'
        : '接口未提供该指标，需运维侧采集；不以 0 或 “-” 代替'
  }))
})

async function load(showSuccess = false): Promise<void> {
  if (loading.value) return
  loading.value = true
  error.value = null
  try {
    metrics.value = await getOpsMetrics(timeWindow.value)
    if (showSuccess) ElMessage.success('运维指标已刷新')
  } catch (e) {
    error.value = (e as Error).message || '加载运维指标失败'
    ElMessage.error(error.value)
  } finally {
    loading.value = false
  }
}

function clearTimer(): void {
  if (timer !== null) {
    window.clearInterval(timer)
    timer = null
  }
}

watch(timeWindow, () => {
  void load()
})

watch(autoRefresh, (enabled) => {
  clearTimer()
  if (!enabled) return
  timer = window.setInterval(() => {
    // 标签页不可见时不打接口，避免后台空转；回到前台后等下一个周期
    if (document.visibilityState === 'visible') void load()
  }, AUTO_REFRESH_MS)
})

onMounted(() => {
  void load()
})

onBeforeUnmount(clearTimer)
</script>

<template>
  <section class="page ops-metrics">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">运维指标</h1>
        <TimeScopeNotice />
        <div class="page__desc">
          授权判定量、DENY 占比、P95 延迟与决策路径；只读接口，不修改任何配置
        </div>
      </div>
      <div class="page__actions ops-toolbar">
        <el-radio-group v-model="timeWindow" size="small">
          <el-radio-button v-for="o in WINDOW_OPTIONS" :key="o.value" :value="o.value">
            {{ o.label }}
          </el-radio-button>
        </el-radio-group>
        <label class="ops-toolbar__auto">
          <el-switch v-model="autoRefresh" size="small" />
          <span>自动刷新（60s）</span>
        </label>
        <el-button size="small" :loading="loading" @click="load(true)">手动刷新</el-button>
      </div>
    </div>

    <div v-loading="loading" class="page__body">
      <div v-if="error && !metrics" class="card ops-error">
        <div>{{ error }}</div>
        <el-button size="small" @click="load()">重试</el-button>
      </div>

      <template v-else-if="metrics">
        <div v-if="error" class="ops-error-banner">
          {{ error }}（当前展示上次成功加载的数据）
        </div>

        <div class="card ops-meta">
          <div class="ops-meta__line">
            <span>统计窗口：<b>{{ metrics.window }}</b></span>
            <span>生成时间：<b>{{ generatedAtText }}</b></span>
            <span class="ops-meta__hint">
              generated_at 由接口返回；关闭自动刷新后仅手动刷新会更新
            </span>
          </div>
          <el-collapse v-if="metrics.note" v-model="noteOpen" class="ops-note">
            <el-collapse-item name="note" title="口径说明（note 全文）">
              <p class="ops-note__text">{{ metrics.note }}</p>
            </el-collapse-item>
          </el-collapse>
        </div>

        <div v-if="isEmpty" class="card ops-empty">
          <div class="ops-empty__title">该时间窗内暂无判定记录</div>
          <div class="ops-empty__desc">
            为避免误导，此状态下不展示一排 0 值指标。可切换更长时间窗，或确认调用方是否已接入。
          </div>
        </div>

        <div v-else class="ops-grid">
          <div class="card ops-card">
            <div class="ops-card__label">判定量</div>
            <div class="ops-card__value">{{ formatCount(metrics.decision_count) }}</div>
            <div class="ops-card__hint">窗口内全部判定（已排除 SANDBOX）</div>
            <div v-if="metrics.null_client_decision_count > 0" class="ops-card__sub">
              其中未登记调用方（client_id 为空）{{ formatCount(metrics.null_client_decision_count) }} 条
            </div>
          </div>

          <div class="card ops-card">
            <div class="ops-card__label">DENY 占比</div>
            <div class="ops-card__value">{{ formatPercent(metrics.deny_rate) }}</div>
            <div class="ops-card__warning">DENY 是正常判定，不是错误率</div>
            <div class="ops-card__hint">fail-closed 拦截生效；5xx 需另查网关日志</div>
          </div>

          <div class="card ops-card">
            <div class="ops-card__label">P95 延迟</div>
            <div class="ops-card__value" :class="{ 'ops-card__value--muted': p95Missing }">
              {{ formatLatencyP95(metrics.latency_p95_ms) }}
            </div>
            <div class="ops-card__hint">
              {{
                p95Missing
                  ? '该窗口内延迟直方图无样本，不代表 0ms'
                  : 'percentile_cont(0.95)，单位毫秒'
              }}
            </div>
          </div>

          <div class="card ops-card ops-card--path">
            <div class="ops-card__label">决策路径分布</div>
            <div v-for="row in pathRows" :key="row.key" class="ops-path-row">
              <div class="ops-path-row__head">
                <span>{{ row.label }}</span>
                <span class="ops-path-row__value">
                  {{ formatCount(row.value) }}
                  <span class="ops-path-row__pct">{{ row.percentText }}</span>
                </span>
              </div>
              <div class="ops-path-bar">
                <div
                  class="ops-path-bar__fill"
                  :class="`ops-path-bar__fill--${row.key}`"
                  :style="{ width: `${row.percent}%` }"
                />
              </div>
            </div>
            <div class="ops-path-sum" :class="{ 'is-warn': pathMismatch }">
              <span>三项合计 {{ formatCount(pathTotal) }} / 判定量 {{ formatCount(metrics.decision_count) }}</span>
              <span v-if="pathMismatch" class="ops-path-sum__flag">⚠ 数据异常：三者之和与总量不一致</span>
              <span v-else class="ops-path-sum__ok">✓ 三者之和与总量一致</span>
            </div>
          </div>

          <div class="card ops-card">
            <div class="ops-card__label">孤儿策略数</div>
            <div class="ops-card__value">{{ formatCount(metrics.orphan_policies) }}</div>
            <div class="ops-card__hint">
              指向已撤销 / 不存在组织的 ORG_TREE 范围策略（按策略去重）
            </div>
          </div>
        </div>

        <div v-if="unavailableCards.length" class="ops-unavailable">
          <div class="ops-section-title">不可用指标</div>
          <div class="ops-grid ops-grid--unavailable">
            <div v-for="card in unavailableCards" :key="card.name" class="card ops-unavailable__card">
              <div class="ops-card__label">{{ card.label }}</div>
              <div class="ops-unavailable__value">不可用</div>
              <div class="ops-unavailable__hint">{{ card.hint }}</div>
            </div>
          </div>
        </div>
      </template>
    </div>
  </section>
</template>

<style scoped lang="scss">
.ops-toolbar {
  flex-wrap: wrap;
  align-items: center;
}

.ops-toolbar__auto {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: #4b5563;
  cursor: pointer;
  user-select: none;
}

.ops-meta {
  padding: 12px 16px;
  margin-bottom: 14px;
}

.ops-meta__line {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 6px 20px;
  font-size: 12px;
  color: #6b7280;

  b {
    color: #111827;
    font-weight: 600;
  }
}

.ops-meta__hint {
  color: #9ca3af;
}

.ops-note {
  margin-top: 8px;
  border-top: 1px dashed #eef0f3;

  :deep(.el-collapse) {
    border: none;
  }

  :deep(.el-collapse-item__header) {
    height: 32px;
    line-height: 32px;
    font-size: 12px;
    color: #1d4ed8;
    background: transparent;
    border-bottom: none;
  }

  :deep(.el-collapse-item__wrap) {
    border-bottom: none;
    background: transparent;
  }

  :deep(.el-collapse-item__content) {
    padding-bottom: 0;
  }
}

.ops-note__text {
  margin: 0;
  font-size: 12px;
  line-height: 1.7;
  color: #4b5563;
  white-space: pre-wrap;
  word-break: break-word;
}

.ops-grid {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.ops-grid--unavailable {
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  margin-bottom: 0;
}

.ops-card {
  padding: 16px;
  min-width: 0;
}

.ops-card--path {
  grid-column: span 2;
}

.ops-card__label {
  font-size: 12px;
  color: #6b7280;
}

.ops-card__value {
  margin-top: 6px;
  font-size: 30px;
  font-weight: 700;
  line-height: 1.15;
  color: #111827;
  font-variant-numeric: tabular-nums;
}

.ops-card__value--muted {
  font-size: 22px;
  color: #6b7280;
}

.ops-card__hint {
  margin-top: 6px;
  font-size: 11px;
  line-height: 1.5;
  color: #9ca3af;
}

.ops-card__sub {
  margin-top: 4px;
  font-size: 11px;
  line-height: 1.5;
  color: #b45309;
}

.ops-card__warning {
  margin-top: 8px;
  padding: 4px 7px;
  font-size: 12px;
  line-height: 1.45;
  color: #92400e;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 4px;
}

.ops-path-row + .ops-path-row {
  margin-top: 10px;
}

.ops-path-row__head {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  font-size: 12px;
  color: #4b5563;
}

.ops-path-row__value {
  font-variant-numeric: tabular-nums;
  color: #111827;
  white-space: nowrap;
}

.ops-path-row__pct {
  margin-left: 6px;
  color: #9ca3af;
}

.ops-path-bar {
  margin-top: 4px;
  height: 6px;
  background: #f3f4f6;
  border-radius: 999px;
  overflow: hidden;
}

.ops-path-bar__fill {
  height: 100%;
  border-radius: 999px;
  transition: width 0.25s;

  &--fast {
    background: #2563eb;
  }

  &--temporal {
    background: #f59e0b;
  }

  &--unknown {
    background: #9ca3af;
  }
}

.ops-path-sum {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 6px;
  margin-top: 12px;
  padding-top: 8px;
  border-top: 1px dashed #eef0f3;
  font-size: 11px;
  color: #6b7280;
}

.ops-path-sum__ok {
  color: #15803d;
}

.ops-path-sum.is-warn {
  color: #b91c1c;
}

.ops-path-sum__flag {
  color: #b91c1c;
  font-weight: 600;
}

.ops-section-title {
  margin-bottom: 8px;
  font-size: 13px;
  font-weight: 600;
  color: #374151;
}

.ops-unavailable__card {
  padding: 16px;
  background: #f3f4f6;
  border: 1px dashed #d1d5db;
  box-shadow: none;
}

.ops-unavailable__value {
  margin-top: 6px;
  font-size: 20px;
  font-weight: 600;
  color: #4b5563;
}

.ops-unavailable__hint {
  margin-top: 6px;
  font-size: 12px;
  line-height: 1.5;
  color: #6b7280;
  word-break: break-word;
}

.ops-empty {
  padding: 36px 24px;
  text-align: center;
  margin-bottom: 16px;
}

.ops-empty__title {
  font-size: 15px;
  font-weight: 600;
  color: #374151;
}

.ops-empty__desc {
  margin-top: 8px;
  font-size: 12px;
  line-height: 1.6;
  color: #9ca3af;
}

.ops-error {
  padding: 16px;
  color: #b91c1c;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.ops-error-banner {
  margin-bottom: 12px;
  padding: 8px 12px;
  font-size: 12px;
  color: #92400e;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 6px;
}

@media (max-width: 1280px) {
  .ops-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 860px) {
  .ops-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .ops-card--path {
    grid-column: span 2;
  }
}
</style>
