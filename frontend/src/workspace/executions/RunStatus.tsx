import { Check, CircleSlash, Clock, Hourglass, Minus, Play, RefreshCw, TriangleAlert, X } from 'lucide-react'
import { type ActivityStatus, type RunStatus, statusLabels } from './executionApi'

const icons = { QUEUED: Hourglass, RUNNING: Play, WAITING_RETRY: RefreshCw, SUCCEEDED: Check, FAILED: X, NEEDS_REVIEW: TriangleAlert,
  SKIPPED: Minus, CANCELED: CircleSlash, PENDING: Clock }

export function RunStatusBadge({ status }: { status: RunStatus | ActivityStatus }) {
  const Icon = icons[status]
  return <span className={`execution-status ${status.toLowerCase()}`}><Icon size={14} aria-hidden="true" /> {statusLabels[status]}</span>
}
