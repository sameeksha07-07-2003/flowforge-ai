import { useEffect, useRef, useState } from 'react'
import { CalendarClock, History, Network, RotateCcw, X } from 'lucide-react'
import { AuthError } from '../../auth/api'
import { formatTime } from '../executions/executionApi'
import { activityIcons } from './activityIcons'
import { activityLabels, builderApi, comparisonLabels, type BuilderState, type Step, type VersionDetails, type VersionSummary, manualTrigger, outcomeLabel, stepName } from './builderApi'

type Props = {
  workflowId: string
  revision: number
  dirty: boolean
  onClose: () => void
  onUnauthorized: () => void
  onConflict: () => void
  onRestored: (version: number, state: BuilderState) => void
}

export function VersionHistoryDialog({ workflowId, revision, dirty, onClose, onUnauthorized, onConflict, onRestored }: Props) {
  const dialog = useRef<HTMLDialogElement>(null)
  const [items, setItems] = useState<VersionSummary[]>([])
  const [before, setBefore] = useState<number | null>(null)
  const [nextBefore, setNextBefore] = useState<number | null>(null)
  const [listLoading, setListLoading] = useState(true)
  const [listError, setListError] = useState('')
  const [listAttempt, setListAttempt] = useState(0)
  const [selected, setSelected] = useState<number>()
  const [detail, setDetail] = useState<VersionDetails>()
  const [detailLoading, setDetailLoading] = useState(false)
  const [detailAttempt, setDetailAttempt] = useState(0)
  const [error, setError] = useState('')
  const [confirmRestore, setConfirmRestore] = useState(false)
  const [restoring, setRestoring] = useState(false)

  useEffect(() => {
    const element = dialog.current
    element?.showModal()
    return () => element?.close()
  }, [])

  useEffect(() => {
    const controller = new AbortController()
    setListLoading(true)
    setListError('')
    builderApi(workflowId).versions(before, controller.signal).then(page => {
      if (controller.signal.aborted) return
      setItems(current => before === null ? page.items : [...current, ...page.items])
      setNextBefore(page.nextBefore)
      setSelected(current => current ?? page.items[0]?.version)
    }).catch(reason => {
      if (controller.signal.aborted) return
      if (reason instanceof AuthError && reason.status === 401) onUnauthorized()
      else setListError(reason instanceof AuthError ? reason.message : 'Could not load version history.')
    }).finally(() => { if (!controller.signal.aborted) setListLoading(false) })
    return () => controller.abort()
  }, [workflowId, before, listAttempt, onUnauthorized])

  useEffect(() => {
    if (selected === undefined) return
    const controller = new AbortController()
    setDetail(undefined)
    setDetailLoading(true)
    setError('')
    setConfirmRestore(false)
    builderApi(workflowId).version(selected, controller.signal).then(version => {
      if (!controller.signal.aborted) setDetail(version)
    }).catch(reason => {
      if (controller.signal.aborted) return
      if (reason instanceof AuthError && reason.status === 401) onUnauthorized()
      else setError(reason instanceof AuthError ? reason.message : 'Could not load this version.')
    }).finally(() => { if (!controller.signal.aborted) setDetailLoading(false) })
    return () => controller.abort()
  }, [workflowId, selected, detailAttempt, onUnauthorized])

  async function restore() {
    if (!detail || restoring || !confirmRestore || detail.version !== selected) return
    setRestoring(true)
    setError('')
    try {
      const state = await builderApi(workflowId).restoreVersion(detail.version, revision)
      onRestored(detail.version, state)
    } catch (reason) {
      if (reason instanceof AuthError && reason.status === 401) onUnauthorized()
      else if (reason instanceof AuthError && reason.status === 409) onConflict()
      else setError(reason instanceof AuthError ? reason.message : 'Could not restore the version. Try again.')
      setRestoring(false)
    }
  }

  const preview = detail?.version === selected ? detail : undefined
  const trigger = preview?.definition.trigger ?? manualTrigger
  const steps = new Map(preview?.definition.nodes.map(node => [node.id, node]) ?? [])

  return <dialog ref={dialog} className="workflow-dialog builder-version-dialog" aria-labelledby="version-history-title"
    onCancel={event => { event.preventDefault(); if (!restoring) onClose() }}>
    <header className="workflow-dialog-header">
      <span className="workflow-dialog-icon"><History size={24} aria-hidden="true" /></span>
      <h2 id="version-history-title">Version History</h2>
      <button className="workflow-dialog-close" type="button" aria-label="Close version history" disabled={restoring} onClick={onClose}>
        <X size={22} aria-hidden="true" />
      </button>
    </header>
    <div className="builder-version-content">
      <div className="builder-version-list" aria-label="Published versions">
        <h3>Published versions</h3>
        {items.map(item => <button type="button" className="builder-version-item" key={item.version}
          aria-pressed={selected === item.version} disabled={restoring} onClick={() => setSelected(item.version)}>
          <span className="builder-version-heading"><strong>Version {item.version}</strong>
            {item.active && <span className="workspace-status workspace-status-active">Active</span>}
          </span>
          <span>{formatTime(item.activatedAt)}</span>
          <small>{item.steps} {item.steps === 1 ? 'step' : 'steps'} · {item.connections} {item.connections === 1 ? 'connection' : 'connections'}</small>
        </button>)}
        {listLoading && <p role="status">Loading versions…</p>}
        {listError && <div role="alert" className="workspace-error">{listError}
          <button type="button" className="builder-icon-button" onClick={() => setListAttempt(current => current + 1)}>Try again</button>
        </div>}
        {!listLoading && !listError && items.length === 0 && <p>No versions yet. Activate a draft to create your first version.</p>}
        {!listLoading && !listError && nextBefore !== null && <button className="builder-icon-button" type="button"
          disabled={restoring} onClick={() => setBefore(nextBefore)}>Load older versions</button>}
      </div>
      <div className="builder-version-preview" aria-label="Version preview" aria-busy={detailLoading}>
        {detailLoading && <p role="status">Loading version…</p>}
        {preview && <>
          <div className="builder-version-heading">
            <h3>Version {preview.version} preview</h3>
            <small>{formatTime(preview.activatedAt)}</small>
          </div>
          <div className="builder-version-trigger"><CalendarClock size={17} aria-hidden="true" />
            {trigger.mode === 'MANUAL' ? 'Manual trigger'
              : <span>{trigger.frequency === 'WEEKLY' ? `Weekly · ${trigger.weekday ?? ''}` : 'Daily'} · {trigger.time} · {trigger.timeZone}</span>}
          </div>
          <h4><Network size={16} aria-hidden="true" /> Activities</h4>
          <ul className="builder-version-steps">{preview.definition.nodes.map(step => {
            const Icon = activityIcons[step.type]
            const dependencies = preview.definition.edges.filter(edge => edge.from === step.id)
            const fields = configurationFields(step, steps.get(step.config.sourceStepId ?? ''))
            return <li key={step.id}>
              <div><Icon size={17} aria-hidden="true" /><span><strong>{stepName(step)}</strong><small>{activityLabels[step.type]}</small></span></div>
              {dependencies.length > 0 && <ul>{dependencies.map(edge => <li key={`${edge.to}-${edge.outcome}`}>
                <span className={`builder-outcome-text ${edge.outcome.toLowerCase()}`}>{outcomeLabel[edge.outcome]} →</span>
                {steps.get(edge.to) ? stepName(steps.get(edge.to)!) : 'Unavailable step'}
              </li>)}</ul>}
              {fields.length > 0 && <details className="builder-version-configuration">
                <summary>Configuration</summary>
                <dl>{fields.map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{value}</dd></div>)}</dl>
              </details>}
            </li>
          })}</ul>
        </>}
        {error && <p className="workspace-error" role="alert">{error}</p>}
        {error && !preview && <button type="button" className="builder-icon-button" onClick={() => setDetailAttempt(current => current + 1)}>Try again</button>}
        {!preview && !detailLoading && !error && <p>Select a published version to preview its workflow.</p>}
      </div>
    </div>
    {confirmRestore && preview && <div className="builder-version-confirm" role="status">
      <strong>Restore Version {preview.version} to draft?</strong>
      <p>{dirty ? 'This replaces the saved draft and your unsaved changes.' : 'This replaces the saved draft.'} The active version continues to run until you activate the restored draft.</p>
    </div>}
    <footer className="workflow-dialog-actions builder-version-actions">
      <button className="workspace-button workspace-secondary" type="button" disabled={restoring}
        onClick={confirmRestore ? () => setConfirmRestore(false) : onClose}>{confirmRestore ? 'Back' : 'Close'}</button>
      <button className="workspace-button workspace-primary" type="button" disabled={!preview || detailLoading || restoring}
        onClick={confirmRestore ? () => void restore() : () => setConfirmRestore(true)}>
        <RotateCcw size={16} aria-hidden="true" /> {restoring ? 'Restoring…' : confirmRestore ? 'Confirm restore' : 'Restore to draft'}
      </button>
    </footer>
  </dialog>
}

function configurationFields(step: Step, source?: Step): [string, string][] {
  const config = step.config
  const fields: [string, string][] = []
  if (source) fields.push(['Source output', stepName(source)])
  if (config.connectionId) fields.push(['Saved connection', 'Configured'])
  switch (step.type) {
    case 'API_CALL':
      fields.push(['HTTP method', config.method], ['URL', config.url])
      break
    case 'DATA_PROCESS':
      fields.push(['Field mappings', (config.mappings ?? []).map(mapping => `${mapping.path} → ${mapping.name || mapping.path}`).join('\n')])
      break
    case 'CONDITION':
      if (config.rule) fields.push(['Field', config.rule.path], ['Comparison', comparisonLabels[config.rule.operator]],
        ['Value', `${config.rule.value} (${config.rule.valueType})`])
      break
    case 'AI_EXTRACT':
      fields.push(['Extraction fields', (config.extractionFields ?? []).map(field =>
        `${field.name} (${field.valueType})${field.description ? ` — ${field.description}` : ''}`).join('\n')])
      break
    case 'AI_CLASSIFY':
      fields.push(['Categories', (config.categories ?? []).map(category =>
        category.description ? `${category.label} — ${category.description}` : category.label).join('\n')])
      break
    case 'SEND_EMAIL':
      fields.push(['Recipient', config.recipient ?? ''], ['Subject', config.subject ?? ''], ['Message', config.message ?? ''],
        ['Include failure details', config.includeFailureDetails ? 'Yes' : 'No'])
      break
    case 'AI_SUMMARY':
      break
  }
  if (config.instructions) fields.push(['AI instructions', config.instructions])
  return fields.filter(([, value]) => value)
}
