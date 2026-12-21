import { ArrowLeft, CalendarDays, Clock, FileText, Logs, Network, RefreshCw, X } from 'lucide-react'
import { useEffect, useState } from 'react'
import { Link, useLocation, useParams } from 'react-router-dom'
import { AuthError } from '../../auth/api'
import { comparisonLabels, stepName, type Step } from '../builder/builderApi'
import { useWorkspace } from '../WorkspaceLayout'
import { type Activity, type Attempt, type Details, duration, executionApi, formatTime, isLive } from './executionApi'
import { ExecutionGraph } from './ExecutionGraph'
import { RunStatusBadge } from './RunStatus'

const views = ['Execution Details', 'Inputs', 'Outputs', 'Logs'] as const
type View = typeof views[number]

export function RunDetails() {
  const { id } = useParams()
  const { state } = useLocation()
  const search = typeof state?.returnSearch === 'string' ? state.returnSearch : ''
  return <RunDetailsPage key={id} id={id ?? ''} back={search ? `/executions?${search}` : '/executions'} />
}

function RunDetailsPage({ id, back }: { id: string; back: string }) {
  const { endSession } = useWorkspace()
  const [data, setData] = useState<Details>()
  const [error, setError] = useState('')
  const [request, setRequest] = useState(false)
  const [reload, setReload] = useState(0)
  const [selected, setSelected] = useState<string | null>(null)
  const [detailsOpen, setDetailsOpen] = useState(true)
  const [view, setView] = useState<View>('Execution Details')
  const live = data ? isLive(data.run.status) : true

  useEffect(() => {
    const abort = new AbortController()
    let fetching = false
    let retryAt = 0
    let poll: number | undefined
    async function get() {
      if (fetching || abort.signal.aborted || Date.now() < retryAt) return
      fetching = true
      try {
        const result = await executionApi.details(id, abort.signal)
        if (!abort.signal.aborted) {
          setData(result)
          setError('')
          if (!isLive(result.run.status)) window.clearInterval(poll)
        }
      } catch (reason) {
        if (abort.signal.aborted) return
        if (reason instanceof AuthError && reason.status === 401) endSession()
        else if (reason instanceof AuthError && (reason.status === 429 || reason.retryAfterSeconds)) {
          retryAt = Date.now() + (reason.retryAfterSeconds ?? 5) * 1000
          setError(reason.message)
        } else setError(reason instanceof AuthError && reason.status === 404 ? 'Execution not found.' : 'Could not load this execution.')
      } finally { fetching = false }
    }
    void get()
    poll = window.setInterval(() => void get(), 1_700)
    return () => { window.clearInterval(poll); abort.abort() }
  }, [id, reload, endSession])

  const selection = selected ?? data?.steps.find(step => step.status === 'FAILED' || step.status === 'NEEDS_REVIEW')?.stepId
    ?? data?.definition.nodes[0]?.id ?? null
  const current = data?.definition.nodes.find(step => step.id === selection)
  const activity = data?.steps.find(step => step.stepId === selection)
  const attempts = data?.attempts.filter(attempt => attempt.stepId === selection) ?? []

  function selectStep(stepId: string, reveal = false) {
    setSelected(stepId)
    setDetailsOpen(true)
    if (reveal && window.matchMedia('(max-width: 870px)').matches) {
      window.requestAnimationFrame(() => document.getElementById('execution-activity-details')?.scrollIntoView({ block: 'nearest' }))
    }
  }

  function showLogs() {
    setView('Logs')
    if (window.matchMedia('(max-width: 870px)').matches) {
      window.requestAnimationFrame(() => document.getElementById('execution-payload')?.scrollIntoView({ block: 'nearest' }))
    }
  }

  async function update(action: 'cancel' | 'resume') {
    setRequest(true)
    setError('')
    try {
      if (action === 'cancel') await executionApi.cancel(id)
      else if (selection) await executionApi.resume(id, selection)
      setReload(value => value + 1)
    } catch (reason) {
      if (reason instanceof AuthError && reason.status === 401) endSession()
      else setError(reason instanceof Error ? reason.message : 'Could not update the run.')
    } finally { setRequest(false) }
  }

  return <section className="executions-page" aria-label="Run details">
    <Link className="builder-back" to={back}><ArrowLeft size={16} aria-hidden="true" /> Back to Execution History</Link>
    {error && <div className="builder-feedback builder-feedback-error" role="alert">{error}
      <button type="button" onClick={() => setReload(value => value + 1)}>Refresh</button>
    </div>}
    {!data && !error && <p role="status">Loading execution…</p>}
    {data && <>
      <header className="execution-run-head">
        <div className="execution-run-title"><h2>{data.run.workflowName}</h2><span>Run ID <code>{data.run.id}</code></span></div>
        <div className="execution-run-meta"><span>Version <strong>{data.run.version}</strong></span>
          <span><CalendarDays size={15} aria-hidden="true" /> {data.run.invocation === 'SCHEDULED' ? 'Scheduled' : 'Manual'}</span>
          <span>Started <strong>{formatTime(data.run.startedAt)}</strong></span>
          <span><Clock size={15} aria-hidden="true" /> {duration(data.run.startedAt, data.run.finishedAt, live)}</span>
          <RunStatusBadge status={data.run.status} />
        </div>
        <div className="execution-run-actions">
          {live && <button className="workspace-button workspace-secondary execution-cancel" type="button" disabled={request || data.run.cancelRequested}
            onClick={() => { if (window.confirm('Cancel this execution?')) void update('cancel') }}>
            {data.run.cancelRequested ? 'Canceling…' : 'Cancel run'}
          </button>}
          <button type="button" className="execution-quiet" aria-label="Refresh execution" onClick={() => setReload(value => value + 1)}>
            <RefreshCw size={16} aria-hidden="true" />
          </button>
        </div>
      </header>
      {data.run.detail && <p className={`builder-feedback${data.run.status === 'FAILED' ? ' builder-feedback-error' : ''}`}>{data.run.detail}</p>}

      <div className="execution-details-layout" data-inspector-open={detailsOpen}>
        <nav className="execution-views" aria-label="Run information">
          {views.map(name => <button key={name} type="button" aria-pressed={name === view} onClick={() => setView(name)}>{name}</button>)}
        </nav>
        {view === 'Execution Details' ? <ExecutionGraph data={data} selected={selection} onSelect={selectStep} />
          : <section className="execution-panel execution-payload" id="execution-payload">
            <header className="execution-panel-header"><h2><FileText size={17} aria-hidden="true" /> {view} · {current ? stepName(current) : 'Activity'}</h2></header>
            {view === 'Inputs' && current && <ActivityInputs step={current} nodes={data.definition.nodes} />}
            {view === 'Outputs' && <>{activity?.responseStatus ? <p>HTTP {activity.responseStatus}</p>
              : !activity?.outputPreview && <p>No output recorded.</p>}
              {activity?.outputPreview && <pre>{activity.outputPreview}</pre>}</>}
            {view === 'Logs' && <AttemptList attempts={attempts} />}
          </section>}
        {detailsOpen && <ActivityDetails step={current} activity={activity} attempts={attempts} live={live}
          canResume={data.run.status === 'FAILED' && activity?.status === 'FAILED' && current?.type === 'API_CALL' && ['GET', 'HEAD'].includes(current.config.method)}
          busy={request} onResume={() => void update('resume')} onLogs={showLogs} onClose={() => setDetailsOpen(false)} />}
        {view === 'Execution Details' && <section className="execution-panel execution-step-panel">
          <header className="execution-panel-header"><h2><Logs size={18} aria-hidden="true" /> Step Details</h2></header>
          <div className="execution-step-scroll"><table className="execution-step-table">
            <thead><tr><th>Activity</th><th>Status</th><th className="execution-step-timing">Started At</th>
              <th className="execution-step-timing">Duration</th><th>Attempts</th></tr></thead>
            <tbody>{data.definition.nodes.map(step => {
              const state = data.steps.find(item => item.stepId === step.id)
              return <tr key={step.id} data-selected={step.id === selection}>
                <td><button type="button" aria-pressed={selection === step.id} onClick={() => selectStep(step.id, true)}>{stepName(step)}</button></td>
                <td><RunStatusBadge status={state?.status ?? (data.run.status === 'SKIPPED' ? 'SKIPPED' : 'PENDING')} /></td>
                <td className="execution-step-timing"><span className="execution-step-label">Started at</span>{formatTime(state?.startedAt ?? null)}</td>
                <td className="execution-step-timing"><span className="execution-step-label">Duration</span>{duration(state?.startedAt ?? null, state?.finishedAt ?? null, live)}</td>
                <td><span className="execution-step-label">Attempts</span>{state?.attemptCount ?? 0}</td>
              </tr>
            })}</tbody>
          </table></div>
        </section>}
      </div>
    </>}
  </section>
}

function ActivityInputs({ step, nodes }: { step: Step; nodes: Step[] }) {
  const config = step.config
  const source = nodes.find(node => node.id === config.sourceStepId)
  return <dl>
    {step.type === 'API_CALL' && <><div><dt>Method</dt><dd>{config.method}</dd></div>
      <div><dt>URL</dt><dd><code>{maskedUrl(config.url)}</code></dd></div></>}
    {source && <div><dt>Source output</dt><dd>{stepName(source)}</dd></div>}
    {step.type === 'DATA_PROCESS' && config.mappings?.map(mapping => <div key={JSON.stringify([mapping.path, mapping.name])}>
      <dt>Field path</dt><dd><code>{mapping.path}</code>{mapping.name && <> → {mapping.name}</>}</dd></div>)}
    {step.type === 'CONDITION' && config.rule && <>
      <div><dt>Field path</dt><dd><code>{config.rule.path}</code></dd></div>
      <div><dt>Comparison</dt><dd>{comparisonLabels[config.rule.operator]} <code>{config.rule.valueType === 'TEXT'
        ? JSON.stringify(config.rule.value) : config.rule.value}</code></dd></div>
    </>}
    {step.type === 'AI_SUMMARY' && config.instructions && <div><dt>Summary instructions</dt><dd>{config.instructions}</dd></div>}
    {step.type === 'AI_EXTRACT' && config.extractionFields?.map((field, index) => <div key={index}>
      <dt>Extraction field</dt><dd><code>{field.name}</code> · {field.valueType.toLowerCase()}{field.description && <> — {field.description}</>}</dd></div>)}
    {step.type === 'AI_CLASSIFY' && config.categories?.map((category, index) => <div key={index}>
      <dt>Category</dt><dd>{category.label}{category.description && <> — {category.description}</>}</dd></div>)}
    {(step.type === 'AI_EXTRACT' || step.type === 'AI_CLASSIFY') && config.instructions && <div><dt>AI instructions</dt><dd>{config.instructions}</dd></div>}
    {step.type === 'SEND_EMAIL' && <>
      <div><dt>Recipient</dt><dd>{config.recipient}</dd></div><div><dt>Subject</dt><dd>{config.subject}</dd></div>
      {config.message && <div><dt>Message</dt><dd>{config.message}</dd></div>}
      <div><dt>Include failure details</dt><dd>{config.includeFailureDetails ? 'Yes' : 'No'}</dd></div>
    </>}
  </dl>
}

function ActivityDetails({ step, activity, attempts, live, canResume, busy, onResume, onLogs, onClose }: {
  step: Step | undefined; activity: Activity | undefined; attempts: Attempt[]; live: boolean; canResume: boolean;
  busy: boolean; onResume: () => void; onLogs: () => void; onClose: () => void;
}) {
  return <aside className="execution-panel execution-activity" id="execution-activity-details" aria-label="Activity Details">
    <header className="execution-panel-header"><h2><Network size={18} aria-hidden="true" /> Activity Details</h2>
      <button type="button" className="execution-quiet" aria-label="Close activity details" onClick={onClose}><X size={15} aria-hidden="true" /></button>
    </header>
    {step ? <div className="execution-activity-body">
      <div className="execution-activity-heading"><h3>{stepName(step)}</h3><RunStatusBadge status={activity?.status ?? 'PENDING'} /></div>
      <dl><div><dt>Started At</dt><dd>{formatTime(activity?.startedAt ?? null)}</dd></div>
        <div><dt>Duration</dt><dd>{duration(activity?.startedAt ?? null, activity?.finishedAt ?? null, live)}</dd></div>
        <div><dt>Attempts</dt><dd>{activity?.attemptCount ?? 0}</dd></div>
        {activity?.nextRetryAt && <div><dt>Next Retry</dt><dd>{formatTime(activity.nextRetryAt)}</dd></div>}
      </dl>
      {activity?.detail && <p className={`builder-feedback${activity.status === 'FAILED' ? ' builder-feedback-error' : ''}`}>{activity.detail}</p>}
      <h3>Attempt history</h3><AttemptList attempts={attempts} />
      <div className="execution-activity-actions">
        {canResume && <button type="button" className="workspace-button workspace-primary" disabled={busy} onClick={onResume}>Resume from failed step</button>}
        <button type="button" className="workspace-button workspace-secondary" onClick={onLogs}>View Logs</button>
      </div>
    </div> : <p>Select a step to inspect its activity.</p>}
  </aside>
}

function AttemptList({ attempts }: { attempts: Attempt[] }) {
  return attempts.length ? <ol className="execution-attempts">{attempts.map(attempt => <li key={attempt.attempt}>
    <strong>Attempt {attempt.attempt}</strong><span>{formatTime(attempt.startedAt)}</span>
    <span>{attempt.detail ?? (attempt.responseStatus ? `HTTP ${attempt.responseStatus}` : attempt.finishedAt ? 'Finished' : 'Running')}</span>
    <span>{duration(attempt.startedAt, attempt.finishedAt)}</span>
  </li>)}</ol> : <p className="execution-no-attempts">No attempts recorded.</p>
}

function maskedUrl(value: string) {
  try {
    const url = new URL(value)
    const query = url.search ? '?…' : ''
    return `${url.origin}${url.pathname}${query}`
  } catch { return '—' }
}
