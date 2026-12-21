import { useEffect, useRef, useState } from 'react'
import { ArrowLeft, CheckCircle2, GripVertical, History, Layers, Network, Play, Save, Search } from 'lucide-react'
import { Link, useLocation, useNavigate, useParams } from 'react-router-dom'
import { AuthError, type ApiIssue } from '../../auth/api'
import { useWorkspace } from '../WorkspaceLayout'
import { BuilderCanvas, dragActivity } from './BuilderCanvas'
import { activityIcons } from './activityIcons'
import { StepConfiguration } from './StepConfiguration'
import { formatTriggerTime, TriggerSettings } from './TriggerSettings'
import { VersionHistoryDialog } from './VersionHistoryDialog'
import { activityLabels, activityTypes, builderApi, loadBuilder, type ActivityType, type BuilderState, type Connection, type Definition, type Edge, type Outcome, manualTrigger, maxCoordinate, maxSteps, outcomeLabel, removeWorkflowEdge, sameEdge, stepName, stepOutcomes } from './builderApi'
import './builder.css'

export function WorkflowBuilderPage() {
  const { id } = useParams<{ id: string }>()
  const { state } = useLocation()
  const search = typeof state?.returnSearch === 'string' ? state.returnSearch : ''
  return <BuilderLoader key={id} id={id ?? ''} backTo={search ? `/workflows?${search}` : '/workflows'} />
}

function BuilderLoader({ id, backTo }: { id: string; backTo: string }) {
  const { account, endSession } = useWorkspace()
  const [saved, setSaved] = useState<BuilderState>()
  const [error, setError] = useState('')
  const [attempt, setAttempt] = useState(0)

  useEffect(() => {
    const controller = new AbortController()
    loadBuilder(account.id, id, controller.signal, attempt === 0).then(data => {
      if (!controller.signal.aborted) setSaved(data)
    }).catch(reason => {
      if (controller.signal.aborted) return
      if (reason instanceof AuthError && reason.status === 401) endSession()
      else setError(reason instanceof AuthError && (reason.status === 404 || reason.status === 400)
        ? 'Workflow not found.' : 'Could not load the workflow builder.')
    })
    return () => controller.abort()
  }, [account.id, id, attempt, endSession])

  function reload() {
    setSaved(undefined)
    setError('')
    setAttempt(value => value + 1)
  }

  if (saved) return <BuilderEditor initial={saved} backTo={backTo} reload={reload} />
  return <section className="builder-screen">
    <Link className="builder-back" to={backTo}><ArrowLeft size={17} aria-hidden="true" /> Back to My Workflows</Link>
    {error ? <div className="builder-feedback" role="alert">{error}
      {error !== 'Workflow not found.' && <button type="button" onClick={reload}>Try again</button>}
    </div> : <p role="status">Loading workflow…</p>}
  </section>
}

type Operation = 'save' | 'validate' | 'review' | 'activate' | 'run' | 'pause' | 'resume' | 'arrange'

function BuilderEditor({ initial, backTo, reload }: { initial: BuilderState; backTo: string; reload: () => void }) {
  const { endSession } = useWorkspace()
  const navigate = useNavigate()
  const [saved, setSaved] = useState(initial)
  const [definition, setDefinition] = useState(initial.definition)
  const [selection, setSelection] = useState<string | Edge | null>(null)
  const [connecting, setConnecting] = useState<Connection | null>(null)
  const [busy, setBusy] = useState<Operation | null>(null)
  const [issues, setIssues] = useState<ApiIssue[]>([])
  const [notice, setNotice] = useState('')
  const [nextPreview, setNextPreview] = useState<string | null>(null)
  const [error, setError] = useState('')
  const [conflict, setConflict] = useState(false)
  const [canvasExpanded, setCanvasExpanded] = useState(false)
  const [canvasRevision, setCanvasRevision] = useState(0)
  const [historyOpen, setHistoryOpen] = useState(false)
  const [activitySearch, setActivitySearch] = useState('')
  const canvasViewport = useRef<HTMLDivElement>(null)
  const activationDialog = useRef<HTMLDialogElement>(null)
  const activateButton = useRef<HTMLButtonElement>(null)
  const historyButton = useRef<HTMLButtonElement>(null)
  const selected = typeof selection === 'string' ? selection : null
  const selectedEdge = typeof selection === 'object' ? selection : null
  const selectedStep = definition.nodes.find(step => step.id === selected)
  const dirty = saved.definition !== definition
  const published = saved.status === 'ACTIVE' && saved.activeRevision === saved.draftRevision
  const nextVersion = (saved.activeVersion ?? 0) + 1
  const invalid = new Set(issues.flatMap(issue => issue.nodeId ? [issue.nodeId] : []))
  const trigger = definition.trigger ?? manualTrigger
  const availableActivities = activityTypes.filter(type => activityLabels[type].toLowerCase().includes(activitySearch.trim().toLowerCase()))

  useEffect(() => {
    if (!dirty) return
    function preventLoss(event: BeforeUnloadEvent) {
      event.preventDefault()
      event.returnValue = ''
    }
    window.addEventListener('beforeunload', preventLoss)
    return () => window.removeEventListener('beforeunload', preventLoss)
  }, [dirty])

  function change(update: (current: Definition) => Definition) {
    setDefinition(update)
    setIssues([])
    setError('')
    setNotice('')
    setNextPreview(null)
  }

  function addStep(type: ActivityType, position?: { x: number; y: number }) {
    if (definition.nodes.length >= maxSteps) return
    const id = crypto.randomUUID()
    let location = position
    if (!location) {
      const anchor = selectedStep ?? definition.nodes.at(-1)
      const x = Math.min(maxCoordinate, anchor ? anchor.x + 248 : 40)
      const overlaps = (candidate: { x: number; y: number }) => definition.nodes.some(step =>
        Math.abs(step.x - candidate.x) < 196 && Math.abs(step.y - candidate.y) < 92)
      for (let y = anchor?.y ?? 56; y <= maxCoordinate; y += 136) {
        if (!overlaps({ x, y })) { location = { x, y }; break }
      }
      for (let slot = 0; !location; slot++) {
        const candidate = { x: 40 + (slot % 16) * 248, y: 56 + Math.floor(slot / 16) * 136 }
        if (!overlaps(candidate)) location = candidate
      }
    }
    const step = { id, type, ...location,
      config: { name: `${activityLabels[type]} ${definition.nodes.length + 1}`, method: type === 'API_CALL' ? 'GET' : '', url: '',
        ...(type === 'AI_EXTRACT' ? { extractionFields: [{ name: '', valueType: 'TEXT' as const, description: '' }] } : {}),
        ...(type === 'AI_CLASSIFY' ? { categories: [{ label: '', description: '' }, { label: '', description: '' }] } : {}) } }
    change(current => ({ ...current, nodes: [...current.nodes, step] }))
    setConnecting(null)
    setSelection(id)
  }

  function connect(from: string, to: string, outcome: Outcome) {
    const source = definition.nodes.find(step => step.id === from)
    if (!source || !stepOutcomes(source.type).includes(outcome) || !definition.nodes.some(step => step.id === to)) return
    let message = ''
    if (from === to) message = 'A step cannot connect to itself.'
    else if (definition.edges.some(edge => edge.from === from && edge.to === to && edge.outcome === outcome)) {
      message = `These steps already have a ${outcomeLabel[outcome]} connection.`
    }
    else if (reachable(to, from, definition.edges)) message = 'This connection would create a circular dependency.'
    if (message) {
      setError(message)
      setNotice('')
      return
    }
    change(current => ({ ...current, edges: [...current.edges, { from, to, outcome }],
      nodes: current.nodes.map(node => node.id === to && node.type !== 'API_CALL' && node.type !== 'SEND_EMAIL'
        && outcome !== 'FAILURE' && !node.config.sourceStepId && !current.edges.some(edge =>
          edge.from === from && edge.to === to && edge.outcome === 'FAILURE')
        ? { ...node, config: { ...node.config, sourceStepId: from } } : node) }))
    setConnecting(null)
    setSelection(to)
  }

  function disconnect(edge: Edge) {
    if (busy || !definition.edges.some(item => sameEdge(item, edge))) return
    change(current => removeWorkflowEdge(current, edge))
    setSelection(current => current && typeof current === 'object' && sameEdge(current, edge) ? null : current)
    setNotice('Connection removed. Click Save Draft to keep this change.')
  }

  function deleteStep(id: string) {
    const index = definition.nodes.findIndex(step => step.id === id)
    if (index < 0) return
    const removed = definition.nodes[index]
    change(current => ({ ...current, nodes: current.nodes.filter(step => step.id !== id).map(step => step.config.sourceStepId === id
      ? { ...step, config: { ...step.config, sourceStepId: null } } : step),
      edges: current.edges.filter(edge => edge.from !== id && edge.to !== id) }))
    setConnecting(null)
    setSelection((definition.nodes[index + 1] ?? definition.nodes[index - 1])?.id ?? null)
    setNotice(`${stepName(removed)} deleted from the draft. Click Save Draft to keep this change.`)
  }

  function closeActivation() {
    activationDialog.current?.close()
    activateButton.current?.focus()
  }

  function closeHistory() {
    setHistoryOpen(false)
    historyButton.current?.focus({ preventScroll: true })
  }

  function restored(version: number, result: BuilderState) {
    setSaved(result)
    setDefinition(result.definition)
    setSelection(null)
    setConnecting(null)
    setIssues([])
    setError('')
    setNextPreview(null)
    setConflict(false)
    setCanvasRevision(current => current + 1)
    setNotice(result.activeRevision === result.draftRevision
      ? `Draft matches Version ${version}. The active version is already up to date.`
      : `Version ${version} restored to draft. Review and activate to publish a new version.`)
    closeHistory()
  }

  async function perform(operation: Operation) {
    if (busy) return
    setBusy(operation)
    setError('')
    setNotice('')
    setIssues([])
    const api = builderApi(saved.id)
    try {
      if (operation === 'validate' || operation === 'review') {
        const result = await api.validate(definition)
        setIssues(result.issues)
        setNextPreview(result.nextRunAt)
        if (result.valid) {
          if (operation === 'review') activationDialog.current?.showModal()
          else setNotice('Workflow passes validation.')
        }
        return
      }
      if (operation === 'run') {
        const receipt = await api.run()
        navigate(`/executions/${receipt.runId}`)
        return
      }
      if (operation === 'arrange') {
        const arranged = await api.arrange(definition)
        const positions = new Map(arranged.nodes.map(node => [node.id, node]))
        const nodes = definition.nodes.map(node => {
          const position = positions.get(node.id)
          return position && (position.x !== node.x || position.y !== node.y)
            ? { ...node, x: position.x, y: position.y } : node
        })
        if (nodes.every((node, index) => node === definition.nodes[index])) {
          setNotice('Activities are already arranged.')
        } else {
          setDefinition({ ...definition, nodes })
          setNextPreview(null)
          setNotice('Activities arranged. Click Save Draft to keep the layout.')
        }
        setConnecting(null)
        return
      }
      if (operation === 'pause' || operation === 'resume') {
        const result = await api.setSchedulePaused(operation === 'pause')
        setSaved(current => ({ ...current, nextRunAt: result.nextRunAt, activeTimeZone: result.activeTimeZone,
          schedulePaused: result.schedulePaused }))
        setNotice(result.schedulePaused ? 'Schedule paused.' : 'Schedule resumed.')
        return
      }
      if (operation === 'activate') closeActivation()
      const result = operation === 'save' ? await api.save(saved.draftRevision, definition) : await api.activate(saved.draftRevision)
      setSaved(result)
      setDefinition(result.definition)
      setNotice(operation === 'save' ? 'Draft saved.' : `Version ${result.activeVersion} activated.`)
      if (operation === 'activate') setNextPreview(null)
    } catch (reason) {
      if (reason instanceof AuthError) {
        if (reason.status === 401) { endSession(); return }
        if (reason.status === 409 && (operation === 'save' || operation === 'activate')) {
          setConflict(true)
          setError('This draft changed since you opened it. Reload it to continue.')
        } else if (reason.status === 404) setError('This workflow is no longer available.')
        else if (reason.issues.length) setIssues(reason.issues)
        else setError(Object.values(reason.fields)[0] ?? reason.message)
      } else setError('Could not complete the request. Try again.')
    } finally {
      setBusy(null)
    }
  }

  return <section className="builder-screen" aria-label="Workflow builder">
    <Link className="builder-back" to={backTo} onClick={event => {
      if (dirty && !window.confirm('Leave without saving your draft changes?')) event.preventDefault()
    }}><ArrowLeft size={17} aria-hidden="true" /> Back to My Workflows</Link>

    <header className="builder-toolbar">
      <div className="builder-title">
        <span className="builder-title-icon"><Network size={21} aria-hidden="true" /></span>
        <div className="builder-title-details">
          <h2>{saved.name}</h2>
          <div className="builder-badges">
            {saved.activeVersion ? <span className="workspace-status workspace-status-active">Active · v{saved.activeVersion}</span>
              : <span className={`workspace-status workspace-status-${saved.status.toLowerCase()}`}>{saved.status === 'INACTIVE' ? 'Inactive' : 'Draft'}</span>}
            {dirty ? <span>Unsaved changes</span> : saved.activeVersion && !published && <span>Draft changes saved</span>}
          </div>
        </div>
      </div>
      <div className="builder-toolbar-commands">
        <div className="builder-toolbar-actions">
          <button className="workspace-button workspace-secondary" ref={historyButton} type="button" aria-haspopup="dialog"
            disabled={!!busy || conflict} onClick={() => setHistoryOpen(true)}>
            <History size={17} aria-hidden="true" /> Version History
          </button>
          <TriggerSettings trigger={trigger} disabled={!!busy} onChange={next => change(current => ({ ...current, trigger: next }))} />
          <button className="workspace-button workspace-secondary" type="button" disabled={!!busy || conflict || !dirty} onClick={() => void perform('save')}>
            <Save size={16} aria-hidden="true" /> {busy === 'save' ? 'Saving…' : 'Save Draft'}
          </button>
          <button className="workspace-button workspace-secondary" type="button" disabled={!!busy} onClick={() => void perform('validate')}>
            <CheckCircle2 size={16} aria-hidden="true" /> {busy === 'validate' || busy === 'review' ? 'Validating…' : 'Validate'}
          </button>
          <button className="workspace-button workspace-primary" type="button" ref={activateButton}
            aria-describedby={dirty && !conflict ? 'builder-activation-hint' : undefined} disabled={!!busy || conflict || dirty || published}
            onClick={() => void perform('review')}>
            <Play size={16} aria-hidden="true" /> {busy === 'activate' ? 'Activating…' : 'Activate'}
          </button>
          {saved.activeVersion && <button className="workspace-button workspace-secondary" type="button"
            title={`Run approved version ${saved.activeVersion}`} disabled={!!busy || dirty} onClick={() => void perform('run')}>
            <Play size={16} aria-hidden="true" /> {busy === 'run' ? 'Starting…' : 'Run Now'}
          </button>}
        </div>
        {dirty && !conflict && <p className="builder-activation-hint" id="builder-activation-hint">Save Draft to enable Activate.</p>}
        {(saved.nextRunAt || saved.schedulePaused || nextPreview) && <div className="builder-trigger-next">
          {(saved.nextRunAt || saved.schedulePaused) && <div className="builder-schedule-control">
            <span><strong>Active schedule</strong> {saved.schedulePaused ? 'Paused' : formatTriggerTime(saved.nextRunAt!, saved.activeTimeZone)}</span>
            <button className="workspace-button workspace-secondary" type="button" disabled={!!busy}
              onClick={() => void perform(saved.schedulePaused ? 'resume' : 'pause')}>
              {saved.schedulePaused ? 'Resume schedule' : 'Pause schedule'}
            </button>
          </div>}
          {nextPreview && <span><strong>Draft preview</strong> {formatTriggerTime(nextPreview, trigger.timeZone)}</span>}
        </div>}
      </div>
    </header>

    {(notice || error || issues.length > 0 || conflict) && <div className={`builder-feedback${error || issues.length || conflict ? ' builder-feedback-error' : ''}`}
      role={error || issues.length || conflict ? 'alert' : 'status'}>
      {error || notice || (conflict ? 'Reload the latest saved draft to continue.' : '')}
      {conflict && <button type="button" onClick={() => {
        if (!dirty || window.confirm('Discard local changes and reload the latest draft?')) reload()
      }}>Reload draft</button>}
      {issues.length > 0 && <><strong>Check the workflow</strong><ul>{issues.map((issue, index) => {
        const step = definition.nodes.find(node => node.id === issue.nodeId)
        return <li key={`${issue.nodeId}-${issue.field}-${index}`}>{step ? <>
          <button type="button" onClick={() => { setSelection(step.id); setCanvasExpanded(false) }}>{stepName(step)}</button> · {issue.message}
        </> : issue.message}</li>
      })}</ul></>}
    </div>}

    <div className="builder-layout" data-canvas-expanded={canvasExpanded}>
      <aside className="builder-card builder-palette" aria-label="Steps palette">
        <header className="builder-card-header"><h3><Layers size={17} aria-hidden="true" /> Activities</h3></header>
        <div className="builder-palette-body">
          <label className="builder-palette-search">
            <Search size={15} aria-hidden="true" />
            <input type="search" aria-label="Search activities" placeholder="Search activities…" value={activitySearch}
              onChange={event => setActivitySearch(event.target.value)} />
          </label>
          <div className="builder-activities">
            {availableActivities.map(type => {
              const Icon = activityIcons[type]
              return <button key={type} type="button" draggable={!busy && definition.nodes.length < maxSteps}
                onDragStart={event => dragActivity(event, type)} disabled={!!busy || definition.nodes.length >= maxSteps} onClick={() => addStep(type)}>
                <GripVertical className="builder-activity-grip" size={14} aria-hidden="true" />
                <span><Icon size={17} aria-hidden="true" /></span><strong>{activityLabels[type]}</strong>
              </button>
            })}
          </div>
          {!availableActivities.length && <p role="status">No activities match your search.</p>}
          {definition.nodes.length >= maxSteps && <p>20-step limit reached.</p>}
        </div>
      </aside>
      <BuilderCanvas key={canvasRevision} definition={definition} selected={selected} selectedEdge={selectedEdge} connecting={connecting} invalid={invalid} disabled={!!busy}
        viewport={canvasViewport} expanded={canvasExpanded} onToggleExpanded={() => setCanvasExpanded(current => !current)}
        onArrange={() => perform('arrange')}
        onAdd={addStep} onMove={(id, x, y) => change(current => ({ ...current, nodes: current.nodes.map(step =>
          step.id === id && (step.x !== x || step.y !== y) ? { ...step, x, y } : step) }))}
        onConnect={connect} onDelete={deleteStep} onDisconnect={disconnect} onConnectFrom={setConnecting} onSelectEdge={setSelection} onSelect={id => {
          if (connecting) connect(connecting.from, id, connecting.outcome)
          else setSelection(id)
        }} />
      <StepConfiguration key={selected} step={selectedStep} definition={definition} issues={issues} disabled={!!busy}
        onUpdate={config => change(current => ({ ...current, nodes: current.nodes.map(step => step.id === selected ? { ...step, config } : step) }))}
        onConnect={connect} onDisconnect={disconnect} />
    </div>

    <dialog className="workflow-dialog" ref={activationDialog} aria-labelledby="builder-activate-title" onCancel={event => {
      event.preventDefault()
      closeActivation()
    }}>
      <header className="workflow-dialog-header">
        <span className="workflow-dialog-icon"><Play size={23} aria-hidden="true" /></span>
        <h2 id="builder-activate-title">Activate Version {nextVersion}?</h2>
      </header>
      <div className="workflow-dialog-body"><p>This saves an approved copy of the draft as Version {nextVersion}.</p></div>
      <footer className="workflow-dialog-actions">
        <button className="workspace-button workspace-secondary" type="button" onClick={closeActivation}>Cancel</button>
        <button className="workspace-button workspace-primary" type="button" onClick={() => void perform('activate')}>Activate Version {nextVersion}</button>
      </footer>
    </dialog>
    {historyOpen && <VersionHistoryDialog workflowId={saved.id} revision={saved.draftRevision} dirty={dirty}
      onClose={closeHistory} onUnauthorized={endSession} onRestored={restored} onConflict={() => {
        setConflict(true)
        setNotice('')
        setError('This draft changed since you opened it. Reload it to continue.')
        closeHistory()
      }} />}
  </section>
}

function reachable(start: string, target: string, edges: Edge[]) {
  const seen = new Set<string>()
  const pending = [start]
  while (pending.length) {
    const id = pending.pop()!
    if (id === target) return true
    if (seen.has(id)) continue
    seen.add(id)
    for (const edge of edges) if (edge.from === id) pending.push(edge.to)
  }
  return false
}
