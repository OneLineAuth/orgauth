/**
 * 变更域 API（契约 §4、§5；§8 未冻结项用 PendingContract 占位）
 *
 * 两条最容易写错的规则：
 *  1) **提交 ≠ 执行**：submitChange 只到 PENDING；执行调 executeChange。
 *  2) 409 TS-CNG-409 必须把 conflict_change_no 抛给调用方，
 *     由 UI 给出"去处理那个变更"的跳转，而不是弹"操作失败"。
 */
import type {
  ChangeDetail,
  ChangeExecuteResponse,
  ChangePreviewRequest,
  ChangePreviewResult,
  ChangeRetryResult,
  ChangeStaleItem,
  ChangeSubmitRequest,
  ChangeSubmitResponse,
  PageResult,
  PendingContract
} from '@/types'
import type { ChangeEventRowProvisional } from '@/types'
import { API, fillPath, touchEndpoint } from './endpoints'
import { ApiException, request } from './http'
import { pendingContract } from './pending'

/** 计算影响预览。只读、幂等、不落库，可反复调（换勾选/换策略都重算） */
export function previewChange(
  req: ChangePreviewRequest,
  signal?: AbortSignal
): Promise<ChangePreviewResult> {
  const def = touchEndpoint('changePreview')
  return request<ChangePreviewResult>({
    url: def.path,
    method: def.method,
    data: req,
    timeout: 30_000,
    signal
  })
}

/** 提交：DRAFT → PENDING。落 org_change_impact_item（契约 §4 备注） */
export async function submitChange(
  req: ChangeSubmitRequest,
  signal?: AbortSignal
): Promise<ChangeSubmitResponse> {
  const def = touchEndpoint('changeSubmit')
  try {
    return await request<ChangeSubmitResponse>({
      url: def.path,
      method: def.method,
      data: req,
      timeout: 30_000,
      signal
    })
  } catch (e) {
    // 冲突信息保留在 ApiException 上，由 ChangeWizard 决定跳转
    if (e instanceof ApiException && (e.conflictChangeNo || e.httpStatus === 409)) {
      const no = e.conflictChangeNo || '未知单号'
      e.message = `该部门已有进行中的变更（单号 ${no}），请先处理后再提交`
    }
    throw e
  }
}

/** 执行：PENDING → EXECUTING → EFFECTIVE。与提交是两个动作（契约 §5 / 裁决 Q7） */
export async function executeChange(
  changeId: string,
  signal?: AbortSignal
): Promise<ChangeExecuteResponse> {
  const def = touchEndpoint('changeExecute')
  try {
    return await request<ChangeExecuteResponse>({
      url: fillPath(def.path, { id: changeId }),
      method: def.method,
      timeout: 60_000,
      signal
    })
  } catch (e) {
    if (e instanceof ApiException && (e.conflictChangeNo || e.httpStatus === 409)) {
      const no = e.conflictChangeNo || '未知单号'
      e.message = `该部门已有进行中的变更（单号 ${no}），请先处理`
    }
    throw e
  }
}

/**
 * 变更列表 —— **契约 §8 未冻结**。
 * 返回 PendingContract，调用方必须判断 `__pending` 后展示"契约未冻结"空态，
 * 不得把 ChangeEventRowProvisional 当作契约使用。
 */
export function listChangeEvents(): Promise<PendingContract<PageResult<ChangeEventRowProvisional>>> {
  return Promise.resolve(
    pendingContract<PageResult<ChangeEventRowProvisional>>(
      'changeList',
      '冻结后字段以 Swagger 为准；当前 ChangeView 只展示本次会话内提交的单据'
    )
  )
}

/** 变更详情 + 执行日志（G-18，契约 `变更详情与执行日志_契约_v1.0.md`） */
export function getChangeDetail(id: string, signal?: AbortSignal): Promise<ChangeDetail> {
  return request<ChangeDetail>({
    url: `/api/v1/org-changes/${encodeURIComponent(id)}`,
    method: 'GET',
    signal
  })
}

/**
 * 生成回滚工单（后端 2026-11-06 已实现；契约 §12）。
 *
 * 注意：回滚**不修改原工单**，而是新建一张 `ROLLBACK` 工单并用 `parent_change_id` 指回原单。
 * 返回的是新工单 ID，它还需要再调一次 executeChange 才会真正生效。
 */
export function rollbackChange(
  changeId: string,
  effectDate?: string,
  signal?: AbortSignal
): Promise<ChangeSubmitResponse> {
  return request<ChangeSubmitResponse>({
    url: `/api/v1/org-changes/${encodeURIComponent(changeId)}/rollback`,
    method: 'POST',
    data: { effect_date: effectDate },
    timeout: 30_000,
    signal
  })
}

/**
 * 变更列表（G-18，后端 2026-11-06 已实现）。
 *
 * 从"合同未冻结的占位"升级为真实接口：刷新页面后历史工单仍然可见。
 * 行字段由后端 join 出目标部门名与操作人姓名，前端不再逐行补查（避免 N+1）。
 */
export function listChanges(
  params: { status?: string; page?: number; size?: number } = {},
  signal?: AbortSignal
): Promise<ChangeListPage> {
  return request<ChangeListPage>({
    url: '/api/v1/org-changes',
    method: 'GET',
    params,
    signal
  })
}

export interface ChangeListPage {
  items: ChangeEventRowProvisional[]
  total: number
  page: number
  size: number
}

/** 24h 未物化告警清单（物化可靠性） */
export function listStaleChanges(hours = 24, signal?: AbortSignal): Promise<ChangeStaleItem[]> {
  return request<ChangeStaleItem[]>({
    url: '/api/v1/org-changes/stale',
    method: 'GET',
    params: { hours },
    signal
  })
}

/** 人工重试物化：已生效但未落库的工单 */
export function retryMaterialize(
  changeId: string,
  signal?: AbortSignal
): Promise<ChangeRetryResult> {
  return request<ChangeRetryResult>({
    url: `/api/v1/org-changes/${encodeURIComponent(changeId)}/retry-materialize`,
    method: 'POST',
    timeout: 120_000,
    signal
  })
}

export { API as CHANGE_ENDPOINTS }
