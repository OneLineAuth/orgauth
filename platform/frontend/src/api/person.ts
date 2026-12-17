/** 人员档案 API（V1.0）。 */
import type {
  CreatePersonPayload,
  PageResult,
  PartyAssignmentItem,
  PersonRow,
  PersonTransferResult,
  TransferPersonPayload,
  UpdatePersonPayload
} from '@/types'
import { API, fillPath, touchEndpoint } from './endpoints'
import { request } from './http'
import { withTimeParams } from '@/utils/timeParams'

/** `GET /api/v1/persons` 的查询参数（契约 §0.1：page / size，size 上限 200） */
export interface PersonListQuery {
  keyword?: string
  page?: number
  size?: number
  /** 403 不触发整页 /403（页内自行处理） */
  forbiddenRedirect?: boolean
}

/** 单页上限：与后端 PersonAppService.MAX_PAGE_SIZE 保持一致 */
export const PERSON_MAX_PAGE_SIZE = 200

/**
 * 人员分页列表（服务端分页）。
 *
 * 后端返回 `{items,total,page,size}`；5000 人规模下只有这一条路径是安全的，
 * 前端不再"拉全量 + 本地切片"。
 *
 * 时点参数统一从 `utils/timeParams` 取（as_of / as_known_at），调用方不需要自己拼：
 * 2026-11-19 虚机实测的"树为 0、人员 14"就是因为列表接口漏传时点。
 */
export function listPersonsPage(
  query: PersonListQuery = {},
  signal?: AbortSignal
): Promise<PageResult<PersonRow>> {
  const def = touchEndpoint('personList')
  return request<PageResult<PersonRow>>({
    url: def.path,
    method: def.method,
    params: withTimeParams({
      keyword: query.keyword ?? '',
      page: query.page ?? 1,
      size: query.size ?? 20
    }),
    signal,
    forbiddenRedirect: query.forbiddenRedirect
  })
}

/**
 * 供下拉框/轻量场景使用的搜索（只取第一页，默认 50 条）。
 *
 * 需要"全部人员"的地方不要用它——那会把分页又变成全量拉取，
 * 应该改成远程搜索（el-select remote + :remote-method）。
 */
export async function searchPersons(keyword = '', size = 50): Promise<PersonRow[]> {
  const page = await listPersonsPage({ keyword, page: 1, size })
  return page.items ?? []
}

export function createPerson(payload: CreatePersonPayload): Promise<PersonRow> {
  const def = touchEndpoint('personCreate')
  return request<PersonRow>({ url: def.path, method: def.method, data: payload })
}

export function updatePerson(partyId: string, payload: UpdatePersonPayload): Promise<PersonRow> {
  const def = touchEndpoint('personUpdate')
  return request<PersonRow>({
    url: fillPath(def.path, { id: partyId }),
    method: def.method,
    data: payload
  })
}

/**
 * 某人的任职列表（分配角色时选“其任职”）。
 * 后端可能直接回数组或 { items }，这里统一成数组。
 */
export async function getPartyAssignments(
  partyId: string,
  asOf?: string,
  signal?: AbortSignal
): Promise<PartyAssignmentItem[]> {
  const def = touchEndpoint('partyAssignments')
  const data = await request<PartyAssignmentItem[] | { items?: PartyAssignmentItem[] }>({
    url: fillPath(def.path, { id: partyId }),
    method: def.method,
    params: asOf ? { asOf } : undefined,
    signal
  })
  if (Array.isArray(data)) return data
  return data?.items ?? []
}

/**
 * 调岗：后端在同一事务里结束旧主职、新建目标组织任职，并同步回填 authz 快照。
 *
 * 返回值里的 `authz_snapshot_synced` 必须展示给操作员：为 false 时调岗已生效，
 * 但 /check 可能仍按旧任职判定，需要重跑快照回填。
 */
export function transferPerson(
  partyId: string,
  payload: TransferPersonPayload
): Promise<PersonTransferResult> {
  const def = touchEndpoint('personTransfer')
  return request<PersonTransferResult>({
    url: fillPath(def.path, { id: partyId }),
    method: def.method,
    data: payload
  })
}

export function offboardPerson(partyId: string): Promise<PersonRow> {
  const def = touchEndpoint('personOffboard')
  return request<PersonRow>({
    url: fillPath(def.path, { id: partyId }),
    method: def.method
  })
}
