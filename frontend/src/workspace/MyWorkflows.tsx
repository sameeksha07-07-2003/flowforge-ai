import { useEffect, useState } from 'react'
import { ArrowRight, ChevronLeft, ChevronRight, CirclePause, Layers3, Network, Pencil, Play, Plus, Sparkles, Trash2 } from 'lucide-react'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import hero from '../assets/workspace-hero.webp'
import { AuthError } from '../auth/api'
import { useWorkspace } from './WorkspaceLayout'
import { WorkflowDialog, type WorkflowAction } from './WorkflowDialog'
import { AiWorkflowDialog } from './AiWorkflowDialog'
import { workflowApi, type WorkflowPage, type WorkflowStats, type WorkflowStatus } from './workflowApi'
import { prefetchBuilder } from './builder/builderApi'

const labels = { DRAFT: 'Draft', ACTIVE: 'Active', INACTIVE: 'Inactive' }
const statuses = ['', 'ACTIVE', 'DRAFT', 'INACTIVE'] as const
const date = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' })

const cards = [
  { title: 'Total Workflows', field: 'total', icon: Layers3 },
  { title: 'Active Workflows', field: 'active', icon: Play },
  { title: 'Draft Workflows', field: 'draft', icon: Pencil },
  { title: 'Inactive Workflows', field: 'inactive', icon: CirclePause },
] as const

type Results = { key: string; data?: WorkflowPage; error?: string }

export function MyWorkflows() {
  const { account, endSession } = useWorkspace()
  const navigate = useNavigate()
  const [params, setParams] = useSearchParams()
  const [results, setResults] = useState<Results>()
  const [stats, setStats] = useState<WorkflowStats>()
  const [statsError, setStatsError] = useState('')
  const [refresh, setRefresh] = useState(0)
  const [action, setAction] = useState<WorkflowAction>()
  const [showAi, setShowAi] = useState(false)
  const [notice, setNotice] = useState('')
  const query = (params.get('q') ?? '').slice(0, 120).trim()
  const status = statuses.find(value => value === params.get('status')) ?? ''
  const requestedPage = Number(params.get('page'))
  const page = Number.isInteger(requestedPage) && requestedPage > 0 && requestedPage <= 2147483647 ? requestedPage : 1
  const resultKey = JSON.stringify([query, status, page, refresh])
  const visible = results?.key === resultKey ? results : undefined
  const pageCount = Math.max(1, Math.ceil((visible?.data?.total ?? 0) / (visible?.data?.size ?? 20)))

  useEffect(() => {
    const controller = new AbortController()
    const timeout = window.setTimeout(() => {
      workflowApi.list(query, status, page, controller.signal).then(data => {
        if (!controller.signal.aborted) setResults({ key: resultKey, data })
      }).catch(reason => {
        if (controller.signal.aborted) return
        if (reason instanceof AuthError && reason.status === 401) endSession()
        else setResults({ key: resultKey, error: reason instanceof Error ? reason.message : 'Could not load workflows.' })
      })
    }, query ? 180 : 0)
    return () => { window.clearTimeout(timeout); controller.abort() }
  }, [query, status, page, resultKey, endSession])

  useEffect(() => {
    const controller = new AbortController()
    workflowApi.stats(controller.signal).then(data => {
      if (!controller.signal.aborted) { setStats(data); setStatsError('') }
    }).catch(reason => {
      if (controller.signal.aborted) return
      if (reason instanceof AuthError && reason.status === 401) endSession()
      else { setStats(undefined); setStatsError('Could not load workflow counts.') }
    })
    return () => controller.abort()
  }, [refresh, endSession])

  useEffect(() => {
    if (!visible?.data || page <= pageCount) return
    const next = new URLSearchParams(params)
    if (pageCount === 1) next.delete('page')
    else next.set('page', String(pageCount))
    setParams(next, { replace: true })
  }, [visible, page, pageCount, params, setParams])

  function filter(value: WorkflowStatus | '') {
    const next = new URLSearchParams(params)
    if (value) next.set('status', value)
    else next.delete('status')
    next.delete('page')
    setParams(next)
  }

  function goToPage(value: number) {
    const next = new URLSearchParams(params)
    if (value === 1) next.delete('page')
    else next.set('page', String(value))
    setParams(next)
  }

  function changed(message: string) {
    if (action?.kind === 'create') setParams({}, { replace: true })
    setNotice(message)
    setAction(undefined)
    setRefresh(value => value + 1)
  }

  const count = (value: typeof statuses[number]) => value ? stats?.[value.toLowerCase() as Lowercase<WorkflowStatus>] : stats?.total
  const retry = () => setRefresh(value => value + 1)

  return <>
    <section className="workspace-hero" aria-label="Your workflow workspace">
      <div className="workspace-hero-copy">
        <h2>Welcome back, {account.fullName.trim().split(/\s+/)[0]}!</h2>
        <p>Create and manage workflows in your workspace.</p>
        <div className="workspace-hero-actions">
          <button className="workspace-button workspace-primary" type="button" onClick={() => setAction({ kind: 'create' })}>
            <Plus size={22} />Create Workflow
          </button>
          <button className="workspace-button workspace-secondary" type="button" onClick={() => setShowAi(true)}>
            <Sparkles size={18} />Create with AI
          </button>
        </div>
      </div>
      <img className="workspace-hero-art" src={hero} alt="" decoding="async" />
    </section>

    <section className="workspace-stats" aria-label="Workflow counts">
      {cards.map(({ title, field, icon: Icon }) => <div key={field} className={`workspace-stat workspace-stat-${field}`}>
        <span className="workspace-stat-icon"><Icon size={25} aria-hidden="true" /></span>
        <div><span>{title}</span><strong>{stats?.[field] ?? '—'}</strong></div>
      </div>)}
    </section>
    {statsError && <p className="workspace-inline-error" role="alert">{statsError} <button type="button" onClick={retry}>Try again</button></p>}

    <section className="workspace-results" aria-label="Your workflows">
      <div className="workspace-list-controls">
        <div className="workspace-filters" role="group" aria-label="Filter by workflow status">
          {statuses.map(value => <button type="button" key={value} aria-pressed={status === value} onClick={() => filter(value)}>
            {value ? labels[value] : 'All'}{stats && ` (${count(value)})`}
          </button>)}
        </div>
        <span className="workspace-notice" role="status">{notice}</span>
      </div>
      <div className="workspace-table-panel" aria-busy={!visible}>
        <div className="workspace-table-scroll">
          <table className="workspace-table">
            <thead><tr><th scope="col">Workflow Name</th><th scope="col">Status</th><th scope="col" className="workspace-desktop-date">Last Updated</th><th scope="col">Actions</th></tr></thead>
            <tbody>
              {visible?.data?.items.map(workflow => <tr key={workflow.id}>
                <td><div className="workspace-workflow-name"><span className="workspace-workflow-icon"><Network size={21} /></span>
                  <div><strong>{workflow.name}</strong>{workflow.description && <p>{workflow.description}</p>}
                    <Link className="workspace-builder-link" to={`/workflows/${workflow.id}/builder`} state={{ returnSearch: params.toString() }}
                      onPointerEnter={() => prefetchBuilder(account.id, workflow.id)} onFocus={() => prefetchBuilder(account.id, workflow.id)}
                      aria-label={`Open Builder for ${workflow.name}`}>Open Builder <ArrowRight size={13} /></Link>
                    <time className="workspace-mobile-date" dateTime={workflow.updatedAt}>Updated {date.format(new Date(workflow.updatedAt))}</time>
                  </div>
                </div></td>
                <td><span className={`workspace-status workspace-status-${workflow.status.toLowerCase()}`}>
                  {labels[workflow.status]}{workflow.status === 'ACTIVE' && workflow.activeVersion && ` · v${workflow.activeVersion}`}
                </span></td>
                <td className="workspace-desktop-date"><time dateTime={workflow.updatedAt}>{date.format(new Date(workflow.updatedAt))}</time></td>
                <td><div className="workspace-row-actions">
                  <button type="button" title="Edit workflow" aria-label={`Edit ${workflow.name}`} onClick={() => setAction({ kind: 'edit', workflow })}><Pencil size={17} /></button>
                  <button type="button" title="Delete workflow" aria-label={`Delete ${workflow.name}`} onClick={() => setAction({ kind: 'delete', workflow })}><Trash2 size={17} /></button>
                </div></td>
              </tr>)}
            </tbody>
          </table>
        </div>
        {!visible && <p className="workspace-table-message" role="status">Loading workflows…</p>}
        {visible?.error && <p className="workspace-table-message workspace-inline-error" role="alert">{visible.error} <button type="button" onClick={retry}>Try again</button></p>}
        {visible?.data?.items.length === 0 && <div className="workspace-table-message workspace-empty">
          <span className="workspace-workflow-icon"><Network size={24} /></span>
          <h3>{query || status ? 'No matching workflows' : 'No workflows yet'}</h3>
          <p>{query || status ? 'Try a different search or clear your filters.' : 'Create your first workflow to save it as a draft.'}</p>
          {query || status ? <button className="workspace-button workspace-secondary" type="button" onClick={() => setParams({})}>Clear filters</button>
            : <button className="workspace-button workspace-secondary" type="button" onClick={() => setAction({ kind: 'create' })}>Create your first workflow</button>}
        </div>}
        {visible?.data && pageCount > 1 && <nav className="workspace-pagination" aria-label="Workflow pages">
          <button type="button" aria-label="Previous page" disabled={page <= 1} onClick={() => goToPage(page - 1)}><ChevronLeft size={17} /></button>
          <span>Page {page} of {pageCount}</span>
          <button type="button" aria-label="Next page" disabled={page >= pageCount} onClick={() => goToPage(page + 1)}><ChevronRight size={17} /></button>
        </nav>}
      </div>
    </section>
    {action && <WorkflowDialog action={action} onClose={() => setAction(undefined)} onChanged={changed} onUnauthorized={endSession}
      onReload={() => { setAction(undefined); retry() }} />}
    {showAi && <AiWorkflowDialog onClose={() => setShowAi(false)} onUnauthorized={endSession}
      onCreated={id => navigate(`/workflows/${encodeURIComponent(id)}/builder`)} />}
  </>
}
