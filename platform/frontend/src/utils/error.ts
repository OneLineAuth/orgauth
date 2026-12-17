/**
 * 错误归一化（契约 §0.3 错误码分段）
 *
 * 分段：TS-AUTH- / TS-ORG- / TS-ASG- / TS-AUTHZ- / TS-CNG- / TS-INT-
 * 前端行为约定（契约 §0.3）：
 *   401 → 跳 SSO；403 → 无权限页；409/422 → 表单内联；其余 → 统一错误页
 *
 * ⚠️ 完整错误码表尚未随契约下发，下表只覆盖契约 §0.3 列出的示例码；
 *    未登记的码一律直接显示后端 message，不自行编造文案。
 */
import type { NormalizedError } from '@/types'

export const ERROR_CODE_MESSAGES: Record<string, string> = {
  // 认证
  'TS-AUTH-401': '登录已过期，请重新登录',
  'TS-AUTH-403': '没有访问该资源的权限',
  // 组织
  'TS-ORG-409': '组织编码已存在',
  'TS-ORG-422': '该部门仍有在职人员，不能撤销（只能冻结）',
  'TS-ORG-404': '部门不存在或已不在当前时点',
  // 任职
  'TS-ASG-409': '同一时段已存在主任职',
  // 鉴权
  'TS-AUTHZ-400': '资源缺少归属组织属性（CONTEXT_INCOMPLETE），已按 Fail-closed 拒绝',
  // 变更
  'TS-CNG-409': '该部门已有进行中的变更',
  // 集成
  'TS-INT-502': '外部系统（NC）拒绝或超时，请稍后重试'
}

export function messageOfCode(code?: string, fallback = '操作失败'): string {
  if (!code) return fallback
  return ERROR_CODE_MESSAGES[code] ?? fallback
}

interface AxiosLikeError {
  isAxiosError?: boolean
  code?: string
  message?: string
  response?: {
    status: number
    data?: {
      code?: string
      message?: string
      trace_id?: string
      data?: { conflict_change_no?: string; [k: string]: unknown }
      [k: string]: unknown
    }
  }
  __aborted?: boolean
}

const CODE_BY_STATUS: Record<number, string> = {
  400: '参数不合法',
  401: '未登录或登录已过期',
  403: '没有访问该资源的权限',
  404: '请求的资源不存在',
  409: '数据冲突（可能有人刚刚并发操作了同一条记录）',
  422: '业务校验未通过',
  429: '请求过于频繁，请稍后再试',
  500: '服务内部错误',
  502: '网关异常',
  503: '服务暂时不可用',
  504: '请求超时'
}

export function normalizeError(e: unknown): NormalizedError {
  const err = (e ?? {}) as AxiosLikeError

  if (err.code === 'ERR_CANCELED' || err.__aborted) {
    return { code: 'ABORTED', message: '请求已取消', retriable: false, raw: e }
  }

  if (err.response) {
    const status = err.response.status
    // 契约 §0.1：错误也走信封，业务细节在 data.data
    const envelope = err.response.data ?? {}
    const detail = (envelope.data ?? {}) as Record<string, unknown>
    const code = envelope.code || `HTTP-${status}`
    return {
      code,
      message:
        envelope.message ||
        messageOfCode(code, CODE_BY_STATUS[status] || '操作失败'),
      trace_id: envelope.trace_id,
      httpStatus: status,
      retriable: status >= 500 || status === 429,
      raw: e
    }
  }

  return {
    code: err.code || 'NETWORK',
    message: err.code === 'ECONNABORTED' ? '请求超时，请检查网络后重试' : '网络异常，请检查网络后重试',
    retriable: true,
    raw: e
  }
}

export function isAbortError(e: unknown): boolean {
  const err = (e ?? {}) as AxiosLikeError
  return err.code === 'ERR_CANCELED' || err.__aborted === true
}

/**
 * 统一的"失败原因"展示：**必须区分** 传输层失败 / HTTP 状态码 / 业务错误码 / trace_id。
 *
 * 背景（2026-11-19）：页签加载失败时界面只显示"网络异常，请检查网络后重试"，
 * 但真实原因可能是 500、400、权限 403，甚至业务码（如 as_of 格式不对）。
 * 一律说"网络异常"会把用户和排查都带到错误方向，也让 trace_id 丢失 ——
 * 没有 trace_id 就无法与服务端日志对账。
 *
 * 输出形态（可直接放进错误态描述）：
 *   网络异常，请检查网络后重试（错误码 NETWORK，未收到 HTTP 响应）
 *   服务内部错误（HTTP 500，错误码 TS-COM-1001，trace_id=abc）
 *
 * @param e        捕获到的异常（通常是 ApiException / axios error）
 * @param fallback 无 message 时的兜底文案
 */
export function formatErrorDetail(e: unknown, fallback = '操作失败'): string {
  const err = (e ?? {}) as {
    message?: string
    code?: string
    trace_id?: string
    httpStatus?: number
  }
  const message = (err.message || '').trim() || fallback
  const code = (err.code || '').trim()
  const parts: string[] = []

  if (err.httpStatus) {
    parts.push(`HTTP ${err.httpStatus}`)
  } else if (code === 'NETWORK') {
    parts.push('未收到 HTTP 响应')
  }

  // 业务码与 HTTP 状态码都要出现：HTTP-500 说明是服务端，TS-xxx 说明是哪条业务规则
  if (code && code !== 'NETWORK' && !/^HTTP-\d+$/.test(code)) {
    parts.push(`错误码 ${code}`)
  } else if (code === 'NETWORK') {
    parts.push('错误码 NETWORK')
  }

  if (err.trace_id) parts.push(`trace_id=${err.trace_id}`)

  return parts.length ? `${message}（${parts.join(' · ')}）` : message
}

/** 该错误是否值得客户端自动重试（传输层失败 / 5xx / 429）。 */
export function isRetriableError(e: unknown): boolean {
  const err = (e ?? {}) as { code?: string; httpStatus?: number; retriable?: boolean }
  if (err.retriable === true) return true
  const status = err.httpStatus
  if (status && (status >= 500 || status === 429)) return true
  return err.code === 'NETWORK' || err.code === 'ECONNABORTED'
}
