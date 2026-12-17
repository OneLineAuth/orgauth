/**
 * 统一时点参数（唯一来源）
 *
 * 背景：
 *  1) 2026-11-19 虚机实测：组织架构页把时光机拖到 2021-01-01 后，左树仍显示 30 个节点。
 *     后端按 as_of 查询已正确返回 0 节点，根因是前端个别入口没把时点带进请求。
 *  2) **同日再次实测（严重回归）**：在「实时」模式下也成对发送 `as_of` + `as_known_at`
 *     （值都是"今天"这个纯日期）。后端把纯日期解析为当天 00:00，
 *     而演示数据是当天 17:0x 才写入的 —— 于是"按今天 00:00 看"查不到任何当天写入的数据，
 *     表现为：部门详情 404、人员/岗位列表全空。
 *
 * 因此本文件遵守三条硬规则：
 *  - **实时模式（LIVE）不传任何时点参数**：不传 = 看当前，这是唯一正确的表达；
 *  - `as_of` 只在 HISTORY / FUTURE 下传；
 *  - `as_known_at` **只在用户显式改过认知时点**（审计举证）时才传，默认不传。
 *
 * 所有按时间读取的接口都必须从这里取参数，不允许页面自己拼 —— 否则必然出现
 * "这一页有、那一页没有"，或者"实时也带时点"这种把当天数据过滤光的回归。
 */
import type { ISODate } from '@/types'
import { useTimeMachineStore } from '@/stores/timeMachine'

/** 时点参数（均为可选：实时模式下一个都不传） */
export interface TimeParams {
  as_of?: ISODate
  as_known_at?: ISODate
}

/**
 * 读取当前已提交时点。必须在组件 setup / 请求函数内调用，不能模块级缓存：
 * 否则时光机变化后拿到的仍是旧值。
 */
export function currentTimeParams(): TimeParams {
  const tm = useTimeMachineStore()
  const out: TimeParams = {}

  // 实时：不传时点。传"今天"的纯日期会被解析为今天 00:00，反而把当天数据过滤掉。
  if (tm.mode === 'LIVE') return out

  out.as_of = tm.committedAsOf

  // 认知时点仅在用户显式调整过（回放/审计举证）时才带上；默认 = 今天，视为"没有认知时点约束"。
  // 且永远不允许晚于今天：后端会以 TS-COM-9002「不允许预知未来」拒绝，前端不该发出去。
  if (tm.asKnownAt && tm.asKnownAt !== tm.today && tm.asKnownAt <= tm.today) {
    out.as_known_at = tm.asKnownAt
  }

  return out
}

/**
 * 把时点参数合并进任意查询参数。
 * 调用方仍需显式写出 `withTimeParams({ view_code })`，让"这个请求带时点"在代码里可见。
 */
export function withTimeParams<T extends Record<string, unknown>>(
  params: T
): T & TimeParams {
  return { ...params, ...currentTimeParams() }
}

/**
 * 某人任职列表的查询参数。
 *
 * 后端 `GET /api/v1/parties/{id}/assignments` 的参数名是 `asOf`（历史原因），
 * 与组织域的 `as_of` 不同。映射只允许出现在这里，页面直接用它。
 * 实时模式返回空对象 —— 不传 asOf 才是"看当前"。
 */
export function assignmentTimeParams(): { asOf?: ISODate } {
  const p = currentTimeParams()
  return p.as_of ? { asOf: p.as_of } : {}
}
