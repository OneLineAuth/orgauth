export interface DenyRule {
  deny_id: string
  party_id: string
  action: string
  resource_type?: string | null
  org_id?: string | null
  reason: string
  is_active: boolean
  created_at: string
  updated_at: string
}

export interface DenyRulePayload {
  party_id: string
  action: string
  resource_type?: string
  org_id?: string
  reason: string
  is_active: boolean
}
