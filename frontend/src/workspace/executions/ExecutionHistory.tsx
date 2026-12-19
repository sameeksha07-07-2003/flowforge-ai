import { useEffect, useState } from 'react'
import { CalendarDays, ChevronLeft, ChevronRight, CircleCheck, CirclePlay, CircleX, Layers3, RefreshCw, Search } from 'lucide-react'
import { Link, useSearchParams } from 'react-router-dom'
import { AuthError } from '../../auth/api'
import { useWorkspace } from '../WorkspaceLayout'
import { duration, executionApi, formatTime, type History, isLive, type RunStatus, runStatuses, statusLabels } from './executionApi'
import { RunStatusBadge } from './RunStatus'

export function ExecutionHistory() {
  const { endSession } = useWorkspace()
  const [params, setParams] = useSearchParams()
  const [history, setHistory] = useState<History>()
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [reload, setReload] = useState(0)
  const search = (params.get('q') ?? '').slice(0, 120)
  const status = runStatuses.includes(params.get('status') as RunStatus) ? params.get('status')! : ''
  const days = ['7', '30', '90', '0'].includes(params.get('days') ?? '') ? params.get('days')! : '7'
  const rawPage = Number(params.get('page'))
  const page = Number.isInteger(rawPage) && rawPage > 0 && rawPage <= 2147483647 ? rawPage : 1

  useEffect(() => {
    const abort = new AbortController()
    let inFlight = false
    let retryAt = 0
    const filters = new URLSearchParams({ q: search.trim(), days, page: String(page) })
    if (status) filters.set('status', status)
    async function fetchHistory(showLoading: boolean) {
      if (inFlight || abort.signal.aborted || Date.now() < retryAt) return
      inFlight = true
      if (showLoading) setBusy(true)
      try {
        const result = await executionApi.history(filters, abort.signal)
        if (!abort.signal.aborted) { setHistory(result); setError('') }
      } catch (reason) {
        if (abort.signal.aborted) return
        if (reason instanceof AuthError && reason.status === 401) endSession()
        else if (reason instanceof AuthError && (reason.status === 429 || reason.retryAfterSeconds)) {
          retryAt = Date.now() + (reason.retryAfterSeconds ?? 5) * 1000
          setError(reason.message)
        } else setError('Could not load execution history. Retry in a moment.')
      } finally {
        inFlight = false
        if (!abort.signal.aborted && showLoading) setBusy(false)
      }
    }
    const delay = window.setTimeout(() => void fetchHistory(true), search ? 180 : 0)
    const poll = window.setInterval(() => void fetchHistory(false), 4_000)
    return () => { window.clearTimeout(delay); window.clearInterval(poll); abort.abort() }
  }, [search, days, status, page, reload, endSession])

  function filter(field: string, value: string, replace = false) {
    const updated = new URLSearchParams(params)
    if (value) updated.set(field, value)
    else updated.delete(field)
    if (field !== 'page') updated.delete('page')
    setParams(updated, { replace })
  }

  const counts = history?.counts
  const total = history?.total ?? 0
  const pages = Math.max(1, Math.ceil(total / (history?.size ?? 8)))
  const first = history?.items.length ? (history.page - 1) * history.size + 1 : 0
  const range = Array.from(new Set([1, page - 1, page, page + 1, pages].filter(value => value >= 1 && value <= pages)))
    .sort((a, b) => a - b)

  return <section className="executions-page" aria-label="Execution History">
    <div className="execution-summary" aria-label="Execution counts">
      <div className="execution-stat total"><Layers3 /><span>Total Runs<strong>{counts?.total.toLocaleString() ?? '—'}</strong></span></div>
      <div className="execution-stat success"><CircleCheck /><span>Succeeded<strong>{counts?.succeeded.toLocaleString() ?? '—'}</strong></span></div>
      <div className="execution-stat failure"><CircleX /><span>Failed<strong>{counts?.failed.toLocaleString() ?? '—'}</strong></span></div>
      <div className="execution-stat progress"><CirclePlay /><span>In Progress<strong>{counts ? (counts.queued + counts.running + counts.waitingRetry).toLocaleString() : '—'}</strong></span>
        <dl><div><dt>Queued</dt><dd>{counts?.queued ?? '—'}</dd></div><div><dt>Running</dt><dd>{counts?.running ?? '—'}</dd></div>
          <div><dt>Waiting to Retry</dt><dd>{counts?.waitingRetry ?? '—'}</dd></div></dl>
      </div>
    </div>

    <div className="execution-filters">
      <label className="execution-filter execution-search"><Search size={17} aria-hidden="true" />
        <input type="search" aria-label="Search workflows or run IDs" placeholder="Search workflows or run IDs…" value={search} maxLength={120}
          onChange={event => filter('q', event.target.value, true)} />
      </label>
      <label className="execution-filter"><CalendarDays size={17} aria-hidden="true" />
        <select aria-label="Date range" value={days} onChange={event => filter('days', event.target.value)}>
          <option value="7">Last 7 days</option><option value="30">Last 30 days</option><option value="90">Last 90 days</option><option value="0">All time</option>
        </select>
      </label>
      <label className="execution-filter"><select aria-label="Execution status" value={status} onChange={event => filter('status', event.target.value)}>
        <option value="">All Statuses</option>{runStatuses.map(value => <option value={value} key={value}>{statusLabels[value]}</option>)}
      </select></label>
      <button className="workspace-button workspace-secondary" aria-label="Refresh executions" type="button" disabled={busy} onClick={() => setReload(value => value + 1)}>
        <RefreshCw size={17} aria-hidden="true" />
      </button>
    </div>
    {error && <div className="builder-feedback builder-feedback-error" role="alert">{error} <button type="button" onClick={() => setReload(value => value + 1)}>Retry</button></div>}

    <div className="execution-history" aria-busy={busy}>
      {history?.items.length ? <table className="execution-table" aria-label="Workflow runs">
        <thead><tr><th>Workflow Name</th><th>Run ID</th><th>Trigger</th><th aria-sort="descending">Start Time ↓</th><th>Duration</th><th>Status</th><th>Actions</th></tr></thead>
        <tbody>{history.items.map(run => <tr key={run.id}>
          <td className="execution-workflow-name"><strong>{run.workflowName}</strong></td>
          <td className="execution-desktop-only"><code title={run.id}>{run.id.slice(0, 8)}</code></td>
          <td className="execution-desktop-only">{run.invocation === 'SCHEDULED' ? 'Scheduled' : 'Manual'}</td>
          <td className="execution-start">{formatTime(run.startedAt ?? run.scheduledAt ?? run.createdAt)}</td>
          <td className="execution-desktop-only">{duration(run.startedAt, run.finishedAt, isLive(run.status))}</td>
          <td className="execution-table-status"><RunStatusBadge status={run.status} /></td>
          <td className="execution-table-action">
            <Link className="workspace-button workspace-secondary execution-view" to={`/executions/${run.id}`} state={{ returnSearch: params.toString() }}>
              View execution <ChevronRight size={15} aria-hidden="true" />
            </Link>
            <details className="execution-mobile-details"><summary>Run information</summary><small>Run ID {run.id}</small>
              <small>{run.invocation === 'SCHEDULED' ? 'Scheduled' : 'Manual'} · {duration(run.startedAt, run.finishedAt, isLive(run.status))}</small>
            </details>
          </td>
        </tr>)}</tbody>
      </table> : <div className="execution-empty">
        <CirclePlay size={28} aria-hidden="true" />
        <h2>{busy || !history && !error ? 'Loading executions…' : search || status ? 'No matching runs' : 'No runs in this date range'}</h2>
        {history && !search && !status && <p>Start a run from an activated workflow or choose a wider date range.</p>}
      </div>}
    </div>

    {history && <nav className="execution-pages" aria-label="Execution history pages">
      <span>Showing {first}–{first ? first + history.items.length - 1 : 0} of {total.toLocaleString()} runs</span>
      <div>
        <button type="button" aria-label="Previous page" disabled={page <= 1} onClick={() => filter('page', String(page - 1))}><ChevronLeft size={16} /></button>
        {range.map((value, index) => <span key={value}>
          {index > 0 && value > range[index - 1] + 1 && <span aria-hidden="true">… </span>}
          <button type="button" aria-current={page === value ? 'page' : undefined} onClick={() => filter('page', String(value))}>{value}</button>
        </span>)}
        <button type="button" aria-label="Next page" disabled={page >= pages} onClick={() => filter('page', String(page + 1))}><ChevronRight size={16} /></button>
      </div>
    </nav>}
  </section>
}
