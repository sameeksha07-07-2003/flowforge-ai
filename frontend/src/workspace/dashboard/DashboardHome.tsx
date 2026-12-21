import { useEffect, useState } from 'react'
import { ArrowRight, CircleCheck, CircleX, Layers3, Timer, TriangleAlert } from 'lucide-react'
import { Link } from 'react-router-dom'
import { apiRequest, AuthError } from '../../auth/api'
import { useWorkspace } from '../WorkspaceLayout'
import { formatTime } from '../executions/executionApi'
import './dashboard.css'

const actionLabels = { ACTIVATED: 'Version activated', SCHEDULE_PAUSED: 'Schedule paused', SCHEDULE_RESUMED: 'Schedule resumed',
  VERSION_RESTORED: 'Version restored to draft', CONNECTION_CREATED: 'Connection created', CONNECTION_KEY_ROTATED: 'Connection key rotated',
  CONNECTION_DELETED: 'Connection deleted', RUN_RESUMED: 'Run resumed', RUN_CANCEL_REQUESTED: 'Cancellation requested',
  RUN_CANCELED: 'Run canceled' } as const

type AuditEvent = { id: number; workflowName: string | null; version: number | null; connectionName: string | null;
  actorName: string; action: keyof typeof actionLabels; occurredAt: string; runId: string | null }
type Dashboard = {
  metrics: { total: number; succeeded: number; failed: number; needsReview: number; averageDurationMs: number | null }
  recentActivity: AuditEvent[]
}

export function DashboardHome() {
  const { account, endSession } = useWorkspace()
  const [dashboard, setDashboard] = useState<Dashboard>()
  const [error, setError] = useState('')
  const [reload, setReload] = useState(0)

  useEffect(() => {
    const abort = new AbortController()
    apiRequest<Dashboard>('/api/executions/dashboard', { signal: abort.signal }).then(result => {
      if (!abort.signal.aborted) { setDashboard(result); setError('') }
    }).catch(reason => {
      if (abort.signal.aborted) return
      if (reason instanceof AuthError && reason.status === 401) endSession()
      else setError('Could not load the dashboard. Try again.')
    })
    return () => abort.abort()
  }, [endSession, reload])

  const metrics = dashboard?.metrics
  const completed = metrics ? metrics.succeeded + metrics.failed + metrics.needsReview : 0
  const rate = metrics && completed > 0 ? (metrics.succeeded / completed).toLocaleString(undefined, {
    style: 'percent', maximumFractionDigits: 1,
  }) : '—'
  const average = metrics?.averageDurationMs == null ? '—'
    : `${(metrics.averageDurationMs / 1000).toLocaleString(undefined, { maximumFractionDigits: 3 })} s`
  const cards = [
    { label: 'Total runs', value: metrics?.total.toLocaleString(), icon: Layers3 },
    { label: 'Success rate', value: rate, icon: CircleCheck, color: 'success', detail: 'Among succeeded, failed, and needs-review runs' },
    { label: 'Failed', value: metrics?.failed.toLocaleString(), icon: CircleX, color: 'failure' },
    { label: 'Needs review', value: metrics?.needsReview.toLocaleString(), icon: TriangleAlert },
    { label: 'Average duration', value: average, icon: Timer },
  ]

  return <div className="flow-dashboard">
    <header className="flow-dashboard-heading">
      <h2>Welcome, {account.fullName}</h2>
      <Link className="workspace-button workspace-primary" to="/workflows">My Workflows <ArrowRight size={17} aria-hidden="true" /></Link>
    </header>

    {error && <div className="builder-feedback builder-feedback-error" role="alert">{error} <button type="button"
      onClick={() => { setError(''); setReload(value => value + 1) }}>Retry</button></div>}
    {!dashboard && !error && <p role="status">Loading dashboard…</p>}
    {dashboard && <>
      <section className="flow-dashboard-section" aria-labelledby="dashboard-metrics">
        <header className="flow-dashboard-section-heading">
          <h3 id="dashboard-metrics">Runs in the last 7 days</h3>
          <Link to="/executions">View execution history</Link>
        </header>
        <dl className="flow-dashboard-metrics">
          {cards.map(({ label, value, icon: Icon, color, detail }) => <div key={label} className={`execution-stat ${color ?? ''}`}>
            <Icon aria-hidden="true" />
            <div><dt>{label}</dt><dd>{value ?? '—'}</dd>{detail && <small>{detail}</small>}</div>
          </div>)}
        </dl>
      </section>
      <section className="flow-dashboard-section" aria-labelledby="dashboard-audit">
        <h3 id="dashboard-audit">Recent activity</h3>
        {dashboard.recentActivity.length ? <div className="execution-history flow-dashboard-audit" role="region" aria-label="Workflow audit log">
          <table className="execution-table flow-dashboard-audit-table">
            <thead><tr><th scope="col">Action</th><th scope="col">Resource</th><th scope="col">Version</th><th scope="col">Changed by</th><th scope="col">Time</th></tr></thead>
            <tbody>{dashboard.recentActivity.map(event => <tr key={event.id}>
              <td className="flow-audit-action">{actionLabels[event.action]}</td>
              <td className="flow-audit-resource"><strong>{event.workflowName ?? event.connectionName}</strong>
                {event.runId && <Link className="flow-dashboard-run-link" to={`/executions/${event.runId}`}>View run</Link>}</td>
              <td className="flow-audit-version"><span className="flow-audit-label">Version </span>{event.version ?? '—'}</td>
              <td className="flow-audit-actor"><span className="flow-audit-label">Changed by</span>{event.actorName}</td>
              <td className="flow-audit-time"><span className="flow-audit-label">Time</span><time dateTime={event.occurredAt}>{formatTime(event.occurredAt)}</time></td>
            </tr>)}</tbody>
          </table>
        </div> : <p className="flow-dashboard-empty">Workflow, connection and execution changes will appear here.</p>}
      </section>
    </>}
  </div>
}
