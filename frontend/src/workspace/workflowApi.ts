import { apiMutation, apiRequest } from '../auth/api'

export type WorkflowStatus = 'DRAFT' | 'ACTIVE' | 'INACTIVE'

export type Workflow = {
  id: string
  name: string
  description: string
  status: WorkflowStatus
  revision: number
  activeVersion: number | null
  createdAt: string
  updatedAt: string
}

export type WorkflowPage = { items: Workflow[]; page: number; size: number; total: number }
export type WorkflowStats = { total: number; active: number; draft: number; inactive: number }
export type WorkflowFields = { name: string; description: string }

const path = '/api/workflows'

export const workflowApi = {
  list: (q: string, status: WorkflowStatus | '', page: number, signal: AbortSignal) => {
    const query = new URLSearchParams({ q, page: String(page) })
    if (status) query.set('status', status)
    return apiRequest<WorkflowPage>(`${path}?${query}`, { signal })
  },
  stats: (signal: AbortSignal) => apiRequest<WorkflowStats>(`${path}/stats`, { signal }),
  create: (fields: WorkflowFields) => apiMutation<Workflow>(path, 'POST', fields),
  createAiDraft: (prompt: string) => apiMutation<{ id: string }>(`${path}/ai-draft`, 'POST', { prompt }),
  update: (workflow: Workflow, fields: WorkflowFields) =>
    apiMutation<Workflow>(`${path}/${workflow.id}`, 'PATCH', { ...fields, revision: workflow.revision }),
  remove: (id: string) => apiMutation<void>(`${path}/${id}`, 'DELETE'),
}
