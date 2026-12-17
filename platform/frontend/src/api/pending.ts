/**
 * 契约未冻结接口的占位工厂（契约 §8）
 *
 * 目的：让"这个接口还没有契约"变成**类型系统里的事实**，而不是一句注释或 `any`。
 * 调用方拿到 `PendingContract<T>` 后必须先判断 `__pending`；
 * 一旦后端冻结契约，把返回类型改掉，所有调用点会立刻编译失败 → 强迫逐个接上真实字段。
 */
import type { PendingContract } from '@/types'
import { touchEndpoint, type ApiKey } from './endpoints'

const notified = new Set<ApiKey>()

/**
 * @param key endpoints 里的键
 * @param hint 一句话说明"冻结后应该从哪里取字段"
 */
export function pendingContract<T>(key: ApiKey, hint: string): PendingContract<T> {
  const def = touchEndpoint(key)
  if (import.meta.env.DEV && !notified.has(key)) {
    notified.add(key)
    // eslint-disable-next-line no-console
    console.info(`[契约] ${String(key)} 尚未冻结，已返回 PendingContract 占位：${hint}`)
  }
  return {
    __pending: true,
    __gap: def.gapId ?? '未知',
    __hint: `${def.method} ${def.path} · 契约 ${def.contract} 未冻结。${hint}`
  }
}
