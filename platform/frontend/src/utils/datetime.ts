/**
 * 时间展示工具（全站唯一口径）
 *
 * 后端返回的时间可能是：
 *  - 纯日期 `YYYY-MM-DD`（as_of / effect_date）
 *  - 带时区 ISO 8601（`2026-01-01T00:00:00Z`，日志、任职、版本时间）
 *  - `null` / 空字符串（表示"至今"或未提供）
 *
 * 展示规则：
 *  - 日期一律 `YYYY-MM-DD`，按**浏览器本地时区**换算后再取日期，
 *    避免直接截取 ISO 字符串导致"东八区凌晨"显示成前一天；
 *  - 时间段统一 `开始 ~ 结束`，没有结束时间显示 `开始 至今`；
 *  - 缺失值显示 `—`，不显示 `null` / `Invalid Date`。
 */
import dayjs from 'dayjs'

export const DATE_FMT = 'YYYY-MM-DD'
export const DATETIME_FMT = 'YYYY-MM-DD HH:mm:ss'

/** 后端用 infinity 表示"至今"；不同驱动可能序列化成极大年份 */
const ONGOING_MIN_YEAR = 9000

function isOngoing(value?: string | null): boolean {
  if (!value) return true
  const raw = value.trim()
  if (!raw || raw === 'infinity' || raw === '-infinity') return true
  const parsed = dayjs(raw)
  return !parsed.isValid() || parsed.year() >= ONGOING_MIN_YEAR
}

function parse(value: string): dayjs.Dayjs | null {
  const parsed = dayjs(value)
  return parsed.isValid() ? parsed : null
}

/** ISO / 日期 → 本地时区 `YYYY-MM-DD`；缺失或非法返回 `—` */
export function formatDate(value?: string | null): string {
  if (!value) return '—'
  const parsed = parse(value)
  return parsed ? parsed.format(DATE_FMT) : '—'
}

/** ISO / 日期 → 本地时区 `YYYY-MM-DD HH:mm:ss`；缺失或非法返回 `—` */
export function formatDateTime(value?: string | null): string {
  if (!value) return '—'
  const parsed = parse(value)
  return parsed ? parsed.format(DATETIME_FMT) : '—'
}

/**
 * 时间段展示：
 *  - 有开始、无结束 → `2026-01-01 至今`
 *  - 两端都有       → `2026-01-01 ~ 2026-03-31`
 *  - 开始缺失       → `—`
 */
export function formatDateRange(from?: string | null, to?: string | null): string {
  const start = formatDate(from)
  if (start === '—') return '—'
  if (isOngoing(to)) return `${start} 至今`
  return `${start} ~ ${formatDate(to)}`
}
