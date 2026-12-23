import { useEffect, useState } from 'react'
import { Settings2, X } from 'lucide-react'
import type { ApiIssue } from '../../auth/api'
import { activityLabels, type Definition, type Edge, type Outcome, type Step, type StepConfig, outcomeLabel, outcomes, stepName, stepOutcomes } from './builderApi'
import { activityIcons } from './activityIcons'
import { ConditionFields, MappingFields } from './DataStepFields'
import { ClassificationFields, ExtractionFields } from './AiStepFields'
import { type SavedConnection, connectionsApi } from '../connections/connectionsApi'

const methods = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD']

type Props = {
  step: Step | undefined
  definition: Definition
  issues: ApiIssue[]
  disabled: boolean
  onUpdate: (config: StepConfig) => void
  onConnect: (from: string, to: string, outcome: Outcome) => void
  onDisconnect: (edge: Edge) => void
}

export function StepConfiguration({ step, definition, issues, disabled, onUpdate, onConnect, onDisconnect }: Props) {
  const [outcome, setOutcome] = useState<Outcome>('SUCCESS')
  const [connections, setConnections] = useState<SavedConnection[]>([])
  const [connectionsError, setConnectionsError] = useState(false)
  const connectionKind = step?.type === 'API_CALL' ? 'API' : step?.type === 'SEND_EMAIL' ? 'EMAIL' : null
  useEffect(() => {
    if (!connectionKind) return
    const abort = new AbortController()
    connectionsApi.list(abort.signal).then(result => {
      if (!abort.signal.aborted) {
        setConnections(result.items)
        setConnectionsError(false)
      }
    }).catch(() => { if (!abort.signal.aborted) setConnectionsError(true) })
    return () => abort.abort()
  }, [connectionKind])
  const matchingConnections = connections.filter(connection => connectionKind === 'API' ? connection.kind === 'API'
    : connectionKind === 'EMAIL' && (connection.kind === 'RESEND' || connection.kind === 'GMAIL'))
  const dependencies = step ? definition.edges.filter(edge => edge.to === step.id) : []
  const predecessors = definition.nodes.filter(node => node.id !== step?.id)
  const availableOutcomes = outcomes.filter(value => predecessors.some(node => stepOutcomes(node.type).includes(value)))
  const selectedOutcome = availableOutcomes.includes(outcome) ? outcome : availableOutcomes[0]
  const available = predecessors.filter(node => stepOutcomes(node.type).includes(selectedOutcome) &&
    !dependencies.some(edge => edge.from === node.id && edge.outcome === selectedOutcome))
  const issue = (field: string) => issues.find(item => item.nodeId === step?.id && item.field === field)?.message
  const sourceNodes = predecessors.filter(node => dependencies.some(edge => edge.from === node.id && edge.outcome !== 'FAILURE')
    && !dependencies.some(edge => edge.from === node.id && edge.outcome === 'FAILURE'))
  const Icon = step ? activityIcons[step.type] : Settings2

  return <aside className="builder-card builder-settings" id="builder-step-configuration" aria-label="Step Configuration">
    <header className="builder-card-header"><h3><Settings2 size={18} aria-hidden="true" /> Step Configuration</h3></header>
    {!step ? <p className="builder-settings-empty">Select a step to configure it.</p> : <fieldset disabled={disabled}>
      <div className="builder-settings-type" title={activityLabels[step.type]}><Icon size={16} aria-hidden="true" /> {stepName(step)}</div>
      <label htmlFor="builder-step-name">Step Name</label>
      <input id="builder-step-name" maxLength={120} value={step.config.name} aria-required="true" aria-invalid={!!issue('name')}
        onChange={event => onUpdate({ ...step.config, name: event.target.value })} />
      {step.type === 'API_CALL' && <>
        <label htmlFor="builder-step-method">HTTP Method</label>
        <select id="builder-step-method" value={step.config.method} aria-invalid={!!issue('method')}
          onChange={event => onUpdate({ ...step.config, method: event.target.value })}>
          <option value="">Select a method</option>
          {methods.map(method => <option key={method}>{method}</option>)}
        </select>
        <label htmlFor="builder-step-url">URL</label>
        <input id="builder-step-url" type="url" maxLength={2048} value={step.config.url} placeholder="https://api.example.com/data"
          aria-required="true" aria-invalid={!!issue('url')} onChange={event => onUpdate({ ...step.config, url: event.target.value })} />
      </>}
      {step.type !== 'API_CALL' && <>
        <label htmlFor="builder-source">Source output{step.type === 'SEND_EMAIL' ? ' (optional)' : ''}</label>
        <select id="builder-source" value={sourceNodes.some(node => node.id === step.config.sourceStepId) ? step.config.sourceStepId ?? '' : ''}
          aria-required={step.type !== 'SEND_EMAIL'} aria-invalid={!!issue('sourceStepId')} aria-describedby={sourceNodes.length ? undefined : 'builder-source-hint'}
          onChange={event => onUpdate({ ...step.config, sourceStepId: event.target.value || null })}>
          <option value="">{step.type === 'SEND_EMAIL' ? 'No source output' : 'Select a source step…'}</option>
          {sourceNodes.map(node => <option key={node.id} value={node.id}>{stepName(node)}</option>)}
        </select>
        {!sourceNodes.length && <small className="builder-setting-hint" id="builder-source-hint">Connect a Success, True, or False arrow to use that step’s output.</small>}
      </>}
      {(connectionKind === 'API' || (connectionKind === 'EMAIL' && (matchingConnections.length > 0 || step.config.connectionId))) && <>
        <label htmlFor="builder-connection">{connectionKind === 'API' ? 'Saved connection (optional)' : 'Email sender'}</label>
        <select id="builder-connection" value={step.config.connectionId ?? ''} aria-invalid={!!issue('connectionId')}
          onChange={event => onUpdate({ ...step.config, connectionId: event.target.value || null })}>
          <option value="">{connectionKind === 'API' ? 'No saved credentials' : 'FlowForge AI email sender'}</option>
          {step.config.connectionId && !matchingConnections.some(item => item.id === step.config.connectionId) &&
            <option value={step.config.connectionId}>Saved connection unavailable</option>}
          {matchingConnections.map(connection => <option key={connection.id} value={connection.id}>{connection.name} · {connection.scope}</option>)}
        </select>
        {connectionsError && <small className="builder-setting-hint">Could not load saved connections.</small>}
      </>}
      {connectionKind === 'EMAIL' && !step.config.connectionId && <small className="builder-setting-hint">Email will be sent by FlowForge AI.</small>}
      {step.type === 'DATA_PROCESS' && <MappingFields mappings={step.config.mappings ?? []} issue={issue}
        onChange={mappings => onUpdate({ ...step.config, mappings })} />}
      {step.type === 'CONDITION' && <ConditionFields rule={step.config.rule} issue={issue} source={sourceNodes.find(node => node.id === step.config.sourceStepId)}
        onChange={rule => onUpdate({ ...step.config, rule })} />}
      {step.type === 'AI_EXTRACT' && <ExtractionFields fields={step.config.extractionFields ?? []} issue={issue}
        onChange={extractionFields => onUpdate({ ...step.config, extractionFields })} />}
      {step.type === 'AI_CLASSIFY' && <ClassificationFields categories={step.config.categories ?? []} issue={issue}
        onChange={categories => onUpdate({ ...step.config, categories })} />}
      {(step.type === 'AI_SUMMARY' || step.type === 'AI_EXTRACT' || step.type === 'AI_CLASSIFY') && <>
        <label htmlFor={step.type === 'AI_SUMMARY' ? 'builder-summary-instructions' : 'builder-ai-instructions'}>{step.type === 'AI_SUMMARY' ? 'Summary' : step.type === 'AI_EXTRACT' ? 'Extraction' : 'Classification'} instructions (optional)</label>
        <textarea id={step.type === 'AI_SUMMARY' ? 'builder-summary-instructions' : 'builder-ai-instructions'} rows={3} maxLength={1200} value={step.config.instructions ?? ''}
          placeholder={step.type === 'AI_SUMMARY' ? 'Summarize the key results for a manager.' : step.type === 'AI_EXTRACT' ? 'Extract information from the source only.' : 'Use the category that best matches the source.'}
          onChange={event => onUpdate({ ...step.config, instructions: event.target.value })} />
      </>}
      {step.type === 'SEND_EMAIL' && <>
        <label htmlFor="builder-email-recipient">Recipient</label>
        <input id="builder-email-recipient" type="email" maxLength={254} value={step.config.recipient ?? ''}
          aria-required="true" aria-invalid={!!issue('recipient')} onChange={event => onUpdate({ ...step.config, recipient: event.target.value })} />
        <label htmlFor="builder-email-subject">Subject</label>
        <input id="builder-email-subject" maxLength={200} value={step.config.subject ?? ''}
          aria-required="true" aria-invalid={!!issue('subject')} onChange={event => onUpdate({ ...step.config, subject: event.target.value })} />
        <label htmlFor="builder-email-message">Message</label>
        <textarea id="builder-email-message" rows={3} maxLength={4000} value={step.config.message ?? ''}
          aria-invalid={!!issue('message')} onChange={event => onUpdate({ ...step.config, message: event.target.value })} />
        <label className="builder-setting-check"><input type="checkbox" checked={step.config.includeFailureDetails ?? false}
          aria-invalid={!!issue('includeFailureDetails')} onChange={event => onUpdate({ ...step.config, includeFailureDetails: event.target.checked })} /> Include failure details</label>
      </>}

      {definition.nodes.length > 1 && <div className="builder-settings-dependencies">
        <h4>Dependencies</h4>
        {dependencies.length > 0 && <ul>{dependencies.map(edge => {
          const node = definition.nodes.find(candidate => candidate.id === edge.from)
          if (!node) return null
          return <li key={`${edge.from}-${edge.outcome}`}>
            <span>{stepName(node)} <strong className={`builder-outcome-text ${edge.outcome.toLowerCase()}`}>{outcomeLabel[edge.outcome]}</strong></span>
            <button type="button" aria-label={`Remove ${outcomeLabel[edge.outcome]} dependency on ${stepName(node)}`}
              onClick={() => onDisconnect(edge)}><X size={16} aria-hidden="true" /></button>
          </li>
        })}</ul>}
        <label htmlFor="builder-outcome">Run on</label>
        <select id="builder-outcome" value={selectedOutcome} onChange={event => setOutcome(event.target.value as Outcome)}>
          {availableOutcomes.map(value => <option key={value} value={value}>{outcomeLabel[value]}</option>)}
        </select>
        {available.length > 0 && <>
          <label htmlFor="builder-dependency">Runs after</label>
          <select id="builder-dependency" value="" onChange={event => { if (event.target.value) onConnect(event.target.value, step.id, selectedOutcome) }}>
            <option value="">Choose the step that runs first…</option>
            {available.map(node => <option key={node.id} value={node.id}>{stepName(node)}</option>)}
          </select>
        </>}
      </div>}
    </fieldset>}
  </aside>
}
