import { apiMutation, apiRequest } from '../../auth/api'

export type ConnectionKind = 'API' | 'RESEND' | 'GMAIL'
export type SavedConnection = { id: string; name: string; kind: ConnectionKind; scope: string }
export type ConnectionList = { configured: boolean; items: SavedConnection[]; gmailConfigured: boolean }
export type ManualConnectionKind = Exclude<ConnectionKind, 'GMAIL'>
type NewConnection = { name: string; kind: ManualConnectionKind; scope: string; key: string }

const root = '/api/connections'
const endpoint = (id: string) => `${root}/${encodeURIComponent(id)}`
export const connectionsApi = {
  list: (signal: AbortSignal) => apiRequest<ConnectionList>(root, { signal }),
  create: (connection: NewConnection) => apiMutation<SavedConnection>(root, 'POST', connection),
  connectGmail: (id?: string) => apiMutation<{ authorizationUrl: string }>(`${root}/gmail/start${id ? `?connectionId=${encodeURIComponent(id)}` : ''}`, 'POST'),
  replaceKey: (id: string, key: string) => apiMutation<void>(`${endpoint(id)}/key`, 'PUT', { key }),
  remove: (id: string) => apiMutation<void>(endpoint(id), 'DELETE'),
  test: (id: string, inputs: { url: string } | { recipient: string }) =>
    apiMutation<{ succeeded: boolean; detail: string }>(`${endpoint(id)}/test`, 'POST', inputs),
}
