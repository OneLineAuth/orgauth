/**
 * 系统外观配置 API（v1.5 P2 / P3 档 1）
 *
 * 两个接口都免鉴权：白标要在登录页读取，UI 配置是纯展示元数据。
 * 失败时不抛给调用方——由 store 回落默认值，避免后端未启动时控制台白屏。
 */
import type { AuthConfig, Branding, UiConfig } from '@/types'
import { touchEndpoint } from './endpoints'
import { request } from './http'

/** 超时短一点：启动路径上的请求不能把首屏拖住 */
const BOOTSTRAP_TIMEOUT_MS = 3000

export function getBranding(signal?: AbortSignal): Promise<Branding> {
  const def = touchEndpoint('systemBranding')
  return request<Branding>({
    url: def.path,
    method: def.method,
    timeout: BOOTSTRAP_TIMEOUT_MS,
    signal
  })
}

export function getUiConfig(signal?: AbortSignal): Promise<UiConfig> {
  const def = touchEndpoint('systemUiConfig')
  return request<UiConfig>({
    url: def.path,
    method: def.method,
    timeout: BOOTSTRAP_TIMEOUT_MS,
    signal
  })
}

/** 登录页渲染前的认证模式；免鉴权，失败由 store 回落 local。 */
export function getAuthConfig(signal?: AbortSignal): Promise<AuthConfig> {
  const def = touchEndpoint('systemAuthConfig')
  return request<AuthConfig>({
    url: def.path,
    method: def.method,
    timeout: BOOTSTRAP_TIMEOUT_MS,
    signal
  })
}
