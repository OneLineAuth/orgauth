/**
 * HTTP 客户端
 *
 * 契约 §0.1 响应信封：{ code, message, data, trace_id }。
 * 这里只做传输与解包，不做业务转换；异常统一归一化后抛出。
 *
 * 契约 §0.3 的前端约定：
 *   401 → 跳 SSO 登录（由 main.ts 注册的 onUnauthorized 处理）
 *   403 → 无权限页
 *   409/422 → 交给调用方做表单内联提示（不弹窗）
 *   其余 → 统一错误页
 *
 * 注意：**不再注入 tenant_id**（契约 §0.2，租户从 token 解析）。
 */
import axios, { type AxiosInstance, type AxiosRequestConfig } from 'axios'
import type { ApiEnvelope, NormalizedError } from '@/types'
import { ensureFreshAccessToken, getAccessToken, getActAsPartyId } from '@/utils/token'
import { isAbortError, normalizeError } from '@/utils/error'
import { isMockEnabled, mockRequest, NOT_MATCHED } from './mock'

export interface AuthEventHandlers {
  /** 401：令牌缺失/过期且刷新失败 */
  onUnauthorized?: (reason?: string) => void
  /** 403：已登录但无权限 */
  onForbidden?: (path?: string) => void
}

let handlers: AuthEventHandlers = {}

/** main.ts 在挂载 router 后注册，避免 http 反向依赖 router（会循环） */
export function setAuthEventHandlers(h: AuthEventHandlers): void {
  handlers = h
}

export class ApiException extends Error implements NormalizedError {
  code: string
  trace_id?: string
  httpStatus?: number
  retriable: boolean
  raw?: unknown
  /** TS-CNG-409：冲突的变更单号（契约 §5） */
  conflictChangeNo?: string
  conflictStatus?: string
  conflictOperator?: string
  /** TS-ORG-409：冲突字段与已存在的名称 */
  conflictField?: string
  existingName?: string
  /** 信封里的 data（错误时后端把业务细节放这里） */
  data?: unknown

  constructor(e: NormalizedError) {
    super(e.message)
    this.name = 'ApiException'
    this.code = e.code
    this.trace_id = e.trace_id
    this.httpStatus = e.httpStatus
    this.retriable = e.retriable
    this.raw = e.raw
  }
}

/**
 * 本地联调用的租户/操作人头（临时手段，不是长期方案）。
 *
 * 契约 §0.2 规定 tenant_id 由后端从 token 解析、前端不得传；
 * 但本地没有网关、没有 IdP 签发的 token，后端又必须知道租户才能设 RLS 上下文。
 * 因此在 dev 环境用 VITE_DEV_TENANT_ID 注入请求头，模拟"网关已完成身份解析"的效果。
 * 生产构建里这些变量为空，请求头不会出现 —— 若出现才是问题。
 */
const DEV_TENANT_ID = import.meta.env.VITE_DEV_TENANT_ID
const DEV_PARTY_ID = import.meta.env.VITE_DEV_PARTY_ID

const http: AxiosInstance = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || '/',
  timeout: 20000,
  headers: { 'Content-Type': 'application/json' }
})

http.interceptors.request.use((config) => {
  const token = getAccessToken()
  if (token) config.headers.Authorization = `Bearer ${token}`
  // 管理员代看：目标身份随会话保存，所有业务请求带同一个头。
  // 切换接口自身不能带，否则服务端会把"切到 B"当成"B 又发起一次切换"。
  // 单次请求可以用 actAsPartyId 覆盖：传 '' 表示"明确按当前登录人"，不继承会话代看。
  const perRequestActAs = (config as RequestOptions).actAsPartyId
  const actAs = perRequestActAs === undefined ? getActAsPartyId() : perRequestActAs
  if (!String(config.url || '').includes('/auth/act-as')) {
    const headers = config.headers as Record<string, unknown> & { delete?: (name: string) => void }
    if (actAs) headers['X-Act-As'] = actAs
    else if (typeof headers.delete === 'function') headers.delete('X-Act-As')
    else delete headers['X-Act-As']
  }
  // dev-only：见上面对 VITE_DEV_* 的说明
  if (DEV_TENANT_ID) config.headers['X-Tenant-Id'] = DEV_TENANT_ID
  if (DEV_PARTY_ID) config.headers['X-Actor-Id'] = DEV_PARTY_ID
  return config
})

http.interceptors.response.use(
  (resp) => resp,
  async (error) => {
    const status = (error as { response?: { status?: number } })?.response?.status
    const cfg = (error as { config?: AxiosRequestConfig & { _retried?: boolean } })?.config

    // 401：先尝试静默刷新并重放一次；仍失败才交给上层跳 SSO（契约 §0.3）
    if (status === 401 && cfg && !cfg._retried) {
      cfg._retried = true
      const fresh = await ensureFreshAccessToken()
      if (fresh) {
        cfg.headers = { ...(cfg.headers as Record<string, string>), Authorization: `Bearer ${fresh}` }
        return http.request(cfg)
      }
      handlers.onUnauthorized?.('unauthorized')
    } else if (status === 401) {
      handlers.onUnauthorized?.('unauthorized')
    } else if (status === 403) {
      // TS-ACTAS-1001 是代看态的业务性拒绝，只 reject 给调用方，不触发整页 /403。
      const code = (error as { response?: { data?: { code?: string } } })?.response?.data?.code
      const business = code === 'TS-ACTAS-1001'
      // 页内错误优先：跨身份查询（如权限检查）要自己展示原因，不能把整页替换成 403。
      if (!business && (cfg as RequestOptions | undefined)?.forbiddenRedirect !== false) {
        handlers.onForbidden?.(cfg?.url)
      }
    }
    return Promise.reject(error)
  }
)

export interface RequestOptions extends AxiosRequestConfig {
  signal?: AbortSignal
  /**
   * 单次请求以指定人员身份发起（X-Act-As），优先级高于会话级代看。
   * 传 `''` 表示明确按当前登录人（清掉会话代看头）；不传表示沿用会话。
   */
  actAsPartyId?: string
  /**
   * 403 是否交给全局处理器跳「无权限」整页，默认 true。
   * 权限检查/代看这类"页内要展示原因"的请求必须传 false，页面其它部分保持可用。
   */
  forbiddenRedirect?: boolean
}

/**
 * 统一请求入口：解包信封并返回 data。
 * @returns 契约里的 data 字段
 */
export async function request<T>(options: RequestOptions): Promise<T> {
  const method = (options.method || 'GET').toUpperCase()
  const url = options.url || ''

  if (isMockEnabled()) {
    const mocked = await mockRequest(method, url, options.params ?? options.data, options.signal)
    if (mocked !== NOT_MATCHED) return mocked as T
  }

  try {
    const resp = await http.request<ApiEnvelope<T>>(options)
    const body = resp.data
    // 契约 §0.1：成功 code='OK'。个别网关 200 也可能带错误 code，一并拦。
    if (body && typeof body === 'object' && 'code' in body) {
      const envelope = body as ApiEnvelope<T> & { code: string }
      if (envelope.code !== 'OK' && envelope.code !== '0') {
        const err = new ApiException({
          code: envelope.code,
          message: envelope.message || '请求失败',
          trace_id: envelope.trace_id,
          httpStatus: resp.status,
          retriable: false,
          raw: body
        })
        err.data = envelope.data
        throw err
      }
      return envelope.data
    }
    return body as unknown as T
  } catch (e) {
    if (e instanceof ApiException) throw e
    const normalized = normalizeError(e)
    const ex = new ApiException(normalized)
    const respData = (e as { response?: { data?: { data?: Record<string, unknown>; trace_id?: string } } })
      ?.response?.data
    // 契约：业务细节在信封的 data 里
    const detail = (respData?.data ?? {}) as Record<string, unknown>
    if (typeof detail.conflict_change_no === 'string') ex.conflictChangeNo = detail.conflict_change_no
    if (typeof detail.status === 'string') ex.conflictStatus = detail.status
    if (typeof detail.operator === 'string') ex.conflictOperator = detail.operator
    if (typeof detail.conflict_field === 'string') ex.conflictField = detail.conflict_field
    if (typeof detail.existing_org_name === 'string') ex.existingName = detail.existing_org_name
    ex.data = detail
    if (!ex.trace_id && respData?.trace_id) ex.trace_id = respData.trace_id
    throw ex
  }
}

export { isAbortError }

export default http
