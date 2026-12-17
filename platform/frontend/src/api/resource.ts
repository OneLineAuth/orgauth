import type {
  ResourceActionsPayload,
  ResourceActionsResult,
  ResourceCreatePayload,
  ResourceCreateResult,
  ResourceDeleteResult,
  ResourceDetail,
  ResourceListResult
} from '@/types'
import { fillPath, touchEndpoint } from './endpoints'
import { request } from './http'

export interface ListResourcesParams {
  page?: number
  size?: number
  keyword?: string
}

/** 资源列表（含动作数 / 权限数 / 启用状态），keyword 为空时不传 */
export function listResources(params: ListResourcesParams = {}): Promise<ResourceListResult> {
  const def = touchEndpoint('resources')
  const keyword = params.keyword?.trim()
  return request<ResourceListResult>({
    url: def.path,
    method: def.method,
    params: {
      page: params.page ?? 1,
      size: params.size ?? 20,
      ...(keyword ? { keyword } : {})
    }
  })
}

/** 注册资源：资源 + 动作 + 权限行由后端同事务生成 */
export function createResource(payload: ResourceCreatePayload): Promise<ResourceCreateResult> {
  const def = touchEndpoint('resourceCreate')
  return request<ResourceCreateResult>({ url: def.path, method: def.method, data: payload })
}

/** 资源详情（只读）：动作清单，停用资源也可查看 */
export function getResourceDetail(resourceCode: string): Promise<ResourceDetail> {
  const def = touchEndpoint('resourceDetail')
  return request<ResourceDetail>({
    url: fillPath(def.path, { resourceCode }),
    method: def.method
  })
}

/** 给已启用资源追加动作 */
export function appendResourceActions(
  resourceCode: string,
  payload: ResourceActionsPayload
): Promise<ResourceActionsResult> {
  const def = touchEndpoint('resourceActionAppend')
  return request<ResourceActionsResult>({
    url: fillPath(def.path, { resourceCode }),
    method: def.method,
    data: payload
  })
}

/** 停用资源（软删）；被角色授权引用时 409，data.role_permission_count 给出引用数 */
export function disableResource(resourceCode: string): Promise<ResourceDeleteResult> {
  const def = touchEndpoint('resourceDisable')
  return request<ResourceDeleteResult>({
    url: fillPath(def.path, { resourceCode }),
    method: def.method
  })
}
