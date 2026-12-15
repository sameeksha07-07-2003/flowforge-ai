import { apiMutation, apiRequest } from '../../auth/api'
import type { Definition } from '../builder/builderApi'

export const runStatuses = ['QUEUED', 'RUNNING', 'WAITING_RETRY', 'SUCCEEDED', 'FAILED', 'NEEDS_REVIEW', 'SKIPPED', 'CANCELED'] as const
export type RunStatus = typeof runStatuses[number]
export type ActivityStatus = Exclude<RunStatus, 'QUEUED'> | 'PENDING'
export const statusLabels: Record<RunStatus | ActivityStatus, string> = {
  QUEUED: 'Queued', RUNNING: 'Running', WAITING_RETRY: 'Waiting to Retry', SUCCEEDED: 'Succeeded', FAILED: 'Failed',
  NEEDS_REVIEW: 'Needs Review', SKIPPED: 'Skipped', CANCELED: 'Canceled', PENDING: 'Pending',
}

export type Run = {
  id: string; workflowId: string; workflowName: string; version: number; invocation: 'MANUAL' | 'SCHEDULED'; status: RunStatus;
  createdAt: string; scheduledAt: string | null; startedAt: string | null; finishedAt: string | null; detail: string | null; cancelRequested: boolean;
}
export type Counts = { total: number; succeeded: number; failed: number; queued: number; running: number; waitingRetry: number; canceled: number; skipped: number }
export type History = { items: Run[]; page: number; size: number; total: number; counts: Counts }
export type Activity = {
  stepId: string; status: ActivityStatus; attemptCount: number; retryCount: number; startedAt: string | null;
  finishedAt: string | null; nextRetryAt: string | null; responseStatus: number | null; outputPreview: string | null; detail: string | null;
}
export type Attempt = { stepId: string; attempt: number; startedAt: string; finishedAt: string | null; responseStatus: number | null; detail: string | null }
export type Details = { run: Run; definition: Definition; steps: Activity[]; attempts: Attempt[] }

export const isLive = (status: RunStatus) => status === 'QUEUED' || status === 'RUNNING' || status === 'WAITING_RETRY'
const dateFormat = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' })
export const formatTime = (value: string | null) => value ? dateFormat.format(new Date(value)) : '—'

export function duration(start: string | null, end: string | null, running = false) {
  if (!start || (!end && !running)) return '—'
  const ms = Math.max(0, (end ? Date.parse(end) : Date.now()) - Date.parse(start))
  if (ms < 1000) return `${ms}ms`
  const seconds = Math.floor(ms / 1000)
  const minutes = Math.floor(seconds / 60)
  return minutes ? `${minutes}m ${seconds % 60}s` : `${seconds}s`
}

const root = '/api/executions'
export const executionApi = {
  history: (filters: URLSearchParams, signal: AbortSignal) => apiRequest<History>(`${root}?${filters}`, { signal }),
  details: (id: string, signal: AbortSignal) => apiRequest<Details>(`${root}/${encodeURIComponent(id)}`, { signal }),
  cancel: (id: string) => apiMutation<void>(`${root}/${encodeURIComponent(id)}/cancel`, 'POST'),
  resume: (id: string, stepId: string) => apiMutation<void>(`${root}/${encodeURIComponent(id)}/resume`, 'POST', { stepId }),
}
