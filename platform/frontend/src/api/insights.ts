import type { OpsMetrics, OpsMetricsWindow, PermissionHealth } from '@/types'
import { touchEndpoint } from './endpoints'
import { request } from './http'

export function getPermissionHealth(days = 90): Promise<PermissionHealth> {
  const def = touchEndpoint('permissionHealth')
  return request<PermissionHealth>({ url: def.path, method: def.method, params: { days } })
}

/** 运维指标：只读，window 仅 1h / 24h / 7d（后端不认识时回落 24h） */
export function getOpsMetrics(window: OpsMetricsWindow = '24h'): Promise<OpsMetrics> {
  const def = touchEndpoint('opsMetrics')
  return request<OpsMetrics>({
    url: def.path,
    method: def.method,
    params: { window }
  })
}
