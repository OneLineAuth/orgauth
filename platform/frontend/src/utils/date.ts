/**
 * 日期工具
 *
 * 全站时点只允许两种形态：
 *  - ISODate      'YYYY-MM-DD'（as_of / as_known_at / effect_date 一律用它）
 *  - ISODateTime  带时区 ISO 8601（日志、创建时间等展示用）
 * 展示统一走 utils/datetime.ts（按浏览器本地时区换算），本文件不再重复实现格式化。
 */
import dayjs from 'dayjs'
import customParseFormat from 'dayjs/plugin/customParseFormat'
import isSameOrBefore from 'dayjs/plugin/isSameOrBefore'
import isSameOrAfter from 'dayjs/plugin/isSameOrAfter'
import { DATE_FMT } from './datetime'

dayjs.extend(customParseFormat)
dayjs.extend(isSameOrBefore)
dayjs.extend(isSameOrAfter)

export { DATE_FMT, DATETIME_FMT, formatDate, formatDateTime } from './datetime'

/** 时间轴可选范围（按日粒度） */
export const TIMELINE_MIN = '2020-01-01'
/**
 * 时间轴上限 = 今天。
 *
 * 为什么不允许未来：`as_of` 指向未来在业务上没有含义，而 `as_known_at` 指向未来会被
 * 后端直接拒绝（TS-COM-9002「不允许预知未来」）。曾经把上限设成当年年末，
 * 结果把滑块拖到最右边必然报错 —— 用户看到的是"拖一下就坏"。
 */
export const TIMELINE_MAX = todayISO()

export function todayISO(): string {
  return dayjs().format(DATE_FMT)
}

/** 'YYYY-MM' → 该月最后一天，供时间轴「按月」快速定位用 */
export function endOfMonthISO(v: string): string {
  return dayjs(v).endOf('month').format(DATE_FMT)
}

export function isValidISODate(v: string): boolean {
  return dayjs(v, DATE_FMT, true).isValid()
}

/** 区间闭开语义提醒：as_of 查询包含当日生效、不含当日失效（UAT 硬约束 3） */
export function clampToTimeline(v: string): string {
  if (!isValidISODate(v)) return todayISO()
  if (dayjs(v).isBefore(dayjs(TIMELINE_MIN))) return TIMELINE_MIN
  if (dayjs(v).isAfter(dayjs(TIMELINE_MAX))) return TIMELINE_MAX
  return v
}

/** 把年（原型滑块只有年）换算成该年最后一天，避免"2024 年"落在 1 月 1 日造成歧义 */
export function yearToISODate(year: number): string {
  return clampToTimeline(`${year}-12-31`)
}

export function diffDays(a: string, b: string): number {
  return dayjs(a).diff(dayjs(b), 'day')
}
