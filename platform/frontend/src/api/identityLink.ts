import type { IdentityLink, IdentityLinkPayload } from '@/types'
import { fillPath, touchEndpoint } from './endpoints'
import { request } from './http'

export function listIdentityLinks(limit = 100): Promise<IdentityLink[]> {
  const def = touchEndpoint('identityLinkList')
  return request<IdentityLink[]>({ url: def.path, method: def.method, params: { limit } })
}

export function createIdentityLink(payload: IdentityLinkPayload): Promise<IdentityLink> {
  const def = touchEndpoint('identityLinkCreate')
  return request<IdentityLink>({ url: def.path, method: def.method, data: payload })
}

export function updateIdentityLink(linkId: string, payload: IdentityLinkPayload): Promise<IdentityLink> {
  const def = touchEndpoint('identityLinkUpdate')
  return request<IdentityLink>({
    url: fillPath(def.path, { id: linkId }),
    method: def.method,
    data: payload
  })
}
