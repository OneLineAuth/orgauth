export interface ImportRowResult {
  row_no: number
  org_code?: string
  party_code?: string
  legal_name?: string
  position_code?: string
  status: 'OK' | 'ERROR'
  message: string
  org_unit_id?: string | null
  party_id?: string | null
  legal_entity_id?: string | null
  position_id?: string | null
}

export interface ImportResult {
  batch_id?: string | null
  total: number
  valid: number
  invalid: number
  rows: ImportRowResult[]
}

export interface ImportBatch {
  batch_id: string
  batch_type: 'ORG' | 'PERSON' | 'LEGAL' | 'POSITION'
  status: 'COMMITTED' | 'ROLLED_BACK'
  total_count: number
  valid_count: number
  invalid_count: number
  file_name?: string | null
  operator_id?: string | null
  created_at: string
  rolled_back_at?: string | null
}

export interface OrgImportRow {
  row_no: number
  org_code: string
  org_name: string
  parent_code: string
  org_nature: string
  view_code: string
}

export interface PersonImportRow {
  row_no: number
  party_code: string
  name: string
  org_unit_id?: string
  assignment_type?: string
  /** ADR-019：岗位列填岗位编码（不是 ID），由后端 T0 守卫解析为 position_id。 */
  position_code?: string
}

export interface LegalImportRow {
  row_no: number
  legal_name: string
  tax_no: string
}

export interface PositionImportRow {
  row_no: number
  position_code: string
  position_name: string
  org_code: string
  job_family: string
}

export interface LegalEntityItem {
  legal_entity_id: string
  legal_name: string
  tax_no?: string | null
  is_active: boolean
  created_at: string
}

export interface PositionItem {
  position_id: string
  position_code: string
  position_name: string
  job_family?: string | null
  is_active: boolean
  org_code?: string | null
  org_name?: string | null
}
