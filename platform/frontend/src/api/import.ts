import type {
  ImportBatch,
  ImportResult,
  LegalEntityItem,
  LegalImportRow,
  OrgImportRow,
  PersonImportRow,
  PositionImportRow,
  PositionItem
} from '@/types'
import { API, fillPath, touchEndpoint } from './endpoints'
import { request } from './http'

function postRows<T>(endpoint: keyof typeof API, rows: unknown[], fileName?: string): Promise<T> {
  const def = touchEndpoint(endpoint)
  return request<T>({
    url: def.path,
    method: def.method,
    data: { rows, file_name: fileName ?? '' }
  })
}

export function previewOrgImport(rows: OrgImportRow[]): Promise<ImportResult> {
  return postRows<ImportResult>('orgImportPreview', rows)
}

export function commitOrgImport(rows: OrgImportRow[], fileName?: string): Promise<ImportResult> {
  return postRows<ImportResult>('orgImportCommit', rows, fileName)
}

export function previewPersonImport(rows: PersonImportRow[]): Promise<ImportResult> {
  return postRows<ImportResult>('personImportPreview', rows)
}

export function commitPersonImport(rows: PersonImportRow[], fileName?: string): Promise<ImportResult> {
  return postRows<ImportResult>('personImportCommit', rows, fileName)
}

export function listOrgImportBatches(limit = 20): Promise<ImportBatch[]> {
  const def = touchEndpoint('orgImportBatches')
  return request<ImportBatch[]>({ url: def.path, method: def.method, params: { limit } })
}

export function rollbackOrgImport(batchId: string): Promise<void> {
  const def = touchEndpoint('orgImportRollback')
  return request<void>({ url: fillPath(def.path, { id: batchId }), method: def.method })
}

export function listPersonImportBatches(limit = 20): Promise<ImportBatch[]> {
  const def = touchEndpoint('personImportBatches')
  return request<ImportBatch[]>({ url: def.path, method: def.method, params: { limit } })
}

export function rollbackPersonImport(batchId: string): Promise<void> {
  const def = touchEndpoint('personImportRollback')
  return request<void>({ url: fillPath(def.path, { id: batchId }), method: def.method })
}

export function previewLegalImport(rows: LegalImportRow[]): Promise<ImportResult> {
  return postRows<ImportResult>('legalImportPreview', rows)
}

export function commitLegalImport(rows: LegalImportRow[]): Promise<ImportResult> {
  return postRows<ImportResult>('legalImportCommit', rows)
}

export function previewPositionImport(rows: PositionImportRow[]): Promise<ImportResult> {
  return postRows<ImportResult>('positionImportPreview', rows)
}

export function commitPositionImport(rows: PositionImportRow[]): Promise<ImportResult> {
  return postRows<ImportResult>('positionImportCommit', rows)
}

export function listLegalEntities(limit = 100): Promise<LegalEntityItem[]> {
  const def = touchEndpoint('legalEntityList')
  return request<LegalEntityItem[]>({ url: def.path, method: def.method, params: { limit } })
}

export function listPositions(limit = 100): Promise<PositionItem[]> {
  const def = touchEndpoint('positionList')
  return request<PositionItem[]>({ url: def.path, method: def.method, params: { limit } })
}

export function rollbackLegalImport(batchId: string): Promise<void> {
  const def = touchEndpoint('legalImportRollback')
  return request<void>({ url: fillPath(def.path, { id: batchId }), method: def.method })
}

export function rollbackPositionImport(batchId: string): Promise<void> {
  const def = touchEndpoint('positionImportRollback')
  return request<void>({ url: fillPath(def.path, { id: batchId }), method: def.method })
}
