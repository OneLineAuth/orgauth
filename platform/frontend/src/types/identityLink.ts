export interface IdentityLink {
  link_id: string
  tenant_id: string
  issuer: string
  external_subject?: string | null
  external_username: string
  party_id: string
  admin_role: 'auditor' | 'operator' | 'tenant_admin' | 'platform_admin'
  is_active: boolean
  created_at: string
  updated_at: string
}

export interface IdentityLinkPayload {
  issuer: string
  external_subject?: string
  external_username: string
  party_id: string
  admin_role: IdentityLink['admin_role']
  is_active: boolean
}
