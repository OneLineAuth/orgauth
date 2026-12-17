/**
 * 指标数字格式化（全站唯一口径）
 *
 * 原则：**宁可显示“不可用”，也不补 0 或猜测值**。
 * - 计数：千分位；缺失/非有限值 → 不可用
 * - 百分比：默认 1 位小数（与 deny_rate 接口口径一致）
 * - P95：null 表示“无样本”，绝不能显示成 0ms
 */
const countFormatter = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 0 })

const latencyFormatter = new Intl.NumberFormat('zh-CN', {
  minimumFractionDigits: 0,
  maximumFractionDigits: 2
})

/** 计数：12345 → 12,345；null / NaN → 不可用 */
export function formatCount(value: number | null | undefined): string {
  if (typeof value !== 'number' || !Number.isFinite(value)) return '不可用'
  return countFormatter.format(value)
}

/** 百分比：12.5 → 12.5%；value 已是 0–100 的百分数，不再 ×100 */
export function formatPercent(value: number | null | undefined, digits = 1): string {
  if (typeof value !== 'number' || !Number.isFinite(value)) return '不可用'
  return `${value.toFixed(digits)}%`
}

/** 延迟：57.25 → 57.25 ms；null → 无样本（不显示 0ms） */
export function formatLatencyP95(value: number | null | undefined): string {
  if (value === null || value === undefined) return '无样本'
  if (!Number.isFinite(value)) return '不可用'
  return `${latencyFormatter.format(value)} ms`
}
