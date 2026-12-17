/**
 * 集合型授权对象 API（ADR-016）
 *
 * 只做**管理端**集合读取/创建与成员展开；不改判定路径：
 * `/check` 的 `op=COLLECTION` 仍由沙箱页原样展示，具体 id 集只能走展开接口。
 */
import type {
  CollectionCreatePayload,
  CollectionDetail,
  CollectionListResult,
  CollectionMemberChangePayload,
  CollectionMemberChangeResult,
  CollectionMemberExpansion,
  CollectionSummary
} from '@/types'
import { fillPath, touchEndpoint } from './endpoints'
import { request } from './http'

/** 集合列表。后端可能直接回数组，也可能回 { items, total }，这里统一成数组。 */
export async function listCollections(): Promise<CollectionSummary[]> {
  const def = touchEndpoint('collectionList')
  const data = await request<CollectionSummary[] | CollectionListResult>({
    url: def.path,
    method: def.method
  })
  if (Array.isArray(data)) return data
  return data?.items ?? []
}

/** 集合详情（结构恒与类型无关；无 type / category 字段） */
export function getCollection(collectionId: string): Promise<CollectionDetail> {
  const def = touchEndpoint('collectionGet')
  return request<CollectionDetail>({
    url: fillPath(def.path, { id: collectionId }),
    method: def.method
  })
}

/** 新建集合：只填编码 + 名称（ADR-016 D1 禁止类型/分类字段） */
export function createCollection(payload: CollectionCreatePayload): Promise<CollectionSummary> {
  const def = touchEndpoint('collectionCreate')
  return request<CollectionSummary>({ url: def.path, method: def.method, data: payload })
}

/**
 * 显式成员增删（ADR-016 D6）。
 *
 * 请求体只有 add / remove；两者不能同时为空，否则 400（错误码 TS-COM-9001）。
 * 成功返回新版本与成员数，前端不得自行推算。
 */
export function changeCollectionMembers(
  collectionId: string,
  payload: CollectionMemberChangePayload
): Promise<CollectionMemberChangeResult> {
  const def = touchEndpoint('collectionChangeMembers')
  return request<CollectionMemberChangeResult>({
    url: fillPath(def.path, { id: collectionId }),
    method: def.method,
    data: { add: payload.add, remove: payload.remove }
  })
}

/**
 * 展开集合成员（带版本，服务端按主体可见单元过滤）。
 *
 * 必须显式带 `version`：缺版本无法回溯，后端也不该替前端猜当前版本。
 * 有主体上下文时一并带 `party_id`（对齐 SDK 3.0 的展开请求）。
 */
export async function expandCollectionMembers(
  collectionId: string,
  version: number,
  partyId?: string,
  signal?: AbortSignal
): Promise<CollectionMemberExpansion> {
  const def = touchEndpoint('collectionMembers')
  const params: Record<string, string | number> = { version }
  if (partyId) params.party_id = partyId
  const data = await request<CollectionMemberExpansion>({
    url: fillPath(def.path, { id: collectionId }),
    method: def.method,
    params,
    signal
  })
  // 老中心/降级实现可能不带 org_unit_ids；空数组是"空集"，不是"不过滤"
  return { ...data, org_unit_ids: data.org_unit_ids ?? [] }
}
