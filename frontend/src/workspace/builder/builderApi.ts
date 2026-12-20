import { apiMutation, apiRequest, type ApiIssue } from '../../auth/api'
import type { WorkflowStatus } from '../workflowApi'

export const activityTypes = ['API_CALL', 'DATA_PROCESS', 'AI_SUMMARY', 'AI_EXTRACT', 'AI_CLASSIFY', 'CONDITION', 'SEND_EMAIL'] as const
export type ActivityType = typeof activityTypes[number]
export const activityLabels: Record<ActivityType, string> = {
  API_CALL: 'API Call', DATA_PROCESS: 'Data Process', AI_SUMMARY: 'AI Summary', AI_EXTRACT: 'AI Extract', AI_CLASSIFY: 'AI Classify',
  CONDITION: 'Condition', SEND_EMAIL: 'Send Email',
}
export type FieldMapping = { path: string; name: string }
export const comparisonLabels = { EQ: 'Equals', NE: 'Does not equal', GT: 'Greater than', GTE: 'Greater than or equal to',
  LT: 'Less than', LTE: 'Less than or equal to' } as const
export type ConditionRule = { path: string; operator: keyof typeof comparisonLabels; valueType: 'NUMBER' | 'TEXT' | 'BOOLEAN'; value: string }
export type ExtractionField = { name: string; valueType: ConditionRule['valueType']; description: string }
export type Category = { label: string; description: string }
export type StepConfig = {
  name: string; method: string; url: string; sourceStepId?: string | null; instructions?: string;
  recipient?: string; subject?: string; message?: string; includeFailureDetails?: boolean;
  mappings?: FieldMapping[]; rule?: ConditionRule | null; connectionId?: string | null;
  extractionFields?: ExtractionField[]; categories?: Category[];
}
export type Step = { id: string; type: ActivityType; x: number; y: number; config: StepConfig }
export const outcomes = ['SUCCESS', 'FAILURE', 'TRUE', 'FALSE'] as const
export type Outcome = typeof outcomes[number]
export type Connection = { from: string; outcome: Outcome }
export type Edge = Connection & { to: string }
export const sameEdge = (first: Edge, second: Edge) => first.from === second.from && first.to === second.to && first.outcome === second.outcome
export const weekdays = ['MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY', 'SUNDAY'] as const
export type Trigger = {
  mode: 'MANUAL' | 'SCHEDULED'
  frequency: 'DAILY' | 'WEEKLY' | null
  time: string | null
  timeZone: string | null
  weekday: typeof weekdays[number] | null
}
export const manualTrigger: Trigger = { mode: 'MANUAL', frequency: null, time: null, timeZone: null, weekday: null }
export type Definition = { nodes: Step[]; edges: Edge[]; trigger: Trigger }

export function removeWorkflowEdge(definition: Definition, edge: Edge): Definition {
  const edges = definition.edges.filter(item => !sameEdge(item, edge))
  if (edges.length === definition.edges.length) return definition
  const hasSource = edges.some(item => item.from === edge.from && item.to === edge.to && item.outcome !== 'FAILURE')
  const nodes = hasSource ? definition.nodes : definition.nodes.map(node =>
    node.id === edge.to && node.config.sourceStepId === edge.from
      ? { ...node, config: { ...node.config, sourceStepId: null } } : node)
  return { ...definition, edges, nodes }
}

export type BuilderState = {
  id: string
  name: string
  status: WorkflowStatus
  draftRevision: number
  activeVersion: number | null
  activeRevision: number | null
  nextRunAt: string | null
  activeTimeZone: string | null
  schedulePaused: boolean
  definition: Definition
}

export type VersionSummary = {
  version: number; draftRevision: number; activatedAt: string; active: boolean
  steps: number; connections: number; triggerMode: Trigger['mode']
}
export type VersionPage = { items: VersionSummary[]; nextBefore: number | null }
export type VersionDetails = { version: number; activatedAt: string; definition: Definition }

export const maxSteps = 20
export const maxAiFields = 10
export const maxCoordinate = 4000
export const stepName = (step: Step) => step.config.name.trim() || activityLabels[step.type]
export const outcomeLabel = { SUCCESS: 'Success', FAILURE: 'Failure', TRUE: 'True', FALSE: 'False' } as const
export const stepOutcomes = (type: ActivityType): readonly Outcome[] => type === 'CONDITION' ? ['TRUE', 'FALSE'] : ['SUCCESS', 'FAILURE']
export const upperOutcome = (outcome: Outcome) => outcome === 'SUCCESS' || outcome === 'TRUE'

export function builderApi(id: string) {
  const path = `/api/workflows/${encodeURIComponent(id)}`
  return {
    load: (signal: AbortSignal) => apiRequest<BuilderState>(`${path}/builder`, { signal }),
    save: (revision: number, definition: Definition) => apiMutation<BuilderState>(`${path}/draft`, 'PUT', { revision, definition }),
    validate: (definition: Definition) => apiMutation<{ valid: boolean; issues: ApiIssue[]; nextRunAt: string | null }>(`${path}/validate`, 'POST', definition),
    arrange: (definition: Definition) => apiMutation<Definition>(`${path}/layout`, 'POST', definition),
    versions: (before: number | null, signal: AbortSignal) => apiRequest<VersionPage>(
      `${path}/versions?size=10${before === null ? '' : `&before=${before}`}`, { signal }),
    version: (version: number, signal: AbortSignal) => apiRequest<VersionDetails>(`${path}/versions/${version}`, { signal }),
    restoreVersion: (version: number, revision: number) => apiMutation<BuilderState>(`${path}/versions/${version}/restore`, 'POST', { revision }),
    activate: (revision: number) => apiMutation<BuilderState>(`${path}/activate`, 'POST', { revision }),
    setSchedulePaused: (paused: boolean) => apiMutation<BuilderState>(`${path}/schedule`, 'PUT', { paused }),
    run: () => apiMutation<{ runId: string }>(`${path}/run`, 'POST'),
  }
}
