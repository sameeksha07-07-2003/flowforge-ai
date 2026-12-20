import { Plus, X } from 'lucide-react'
import { comparisonLabels, type ConditionRule, type FieldMapping, type Step } from './builderApi'

type FieldIssue = (field: string) => string | undefined

export function MappingFields({ mappings, issue, onChange }: {
  mappings: FieldMapping[]; issue: FieldIssue; onChange: (fields: FieldMapping[]) => void;
}) {
  function update(index: number, mapping: FieldMapping) {
    onChange(mappings.map((field, position) => position === index ? mapping : field))
  }

  return <div className="builder-data-fields" role="group" aria-label="Fields to keep">
    <small className="builder-setting-hint" id="builder-mapping-hint">Use /title or /items/0/id. Leave the output name blank to keep the field's name.</small>
    {mappings.map((mapping, index) => <div className="builder-field-mapping" key={index}>
      <label htmlFor={`builder-mapping-path-${index}`}>Field path <span className="builder-sr-only">{index + 1}</span></label>
      <button type="button" className="builder-field-action" aria-label={`Remove field ${index + 1}`}
        onClick={() => onChange(mappings.filter((_, position) => position !== index))}><X size={15} aria-hidden="true" /></button>
      <input id={`builder-mapping-path-${index}`} value={mapping.path} maxLength={256} placeholder="/title"
        aria-describedby="builder-mapping-hint" aria-invalid={!!issue(`mappings.${index}.path`)}
        onChange={event => update(index, { ...mapping, path: event.target.value })} />
      <label htmlFor={`builder-mapping-name-${index}`}>Output name (optional) <span className="builder-sr-only">{index + 1}</span></label>
      <input id={`builder-mapping-name-${index}`} value={mapping.name} maxLength={120} placeholder="headline"
        aria-invalid={!!issue(`mappings.${index}.name`)} onChange={event => update(index, { ...mapping, name: event.target.value })} />
    </div>)}
    <button className="builder-field-action" type="button" disabled={mappings.length >= 20} aria-invalid={!!issue('mappings')}
      onClick={() => onChange([...mappings, { path: '', name: '' }])}><Plus size={15} aria-hidden="true" /> Add field</button>
  </div>
}

const blankRule: ConditionRule = { path: '', operator: 'EQ', valueType: 'NUMBER', value: '' }

export function ConditionFields({ rule, issue, onChange, source }: {
  rule: ConditionRule | null | undefined; issue: FieldIssue; onChange: (rule: ConditionRule) => void; source?: Step;
}) {
  const fields = source?.type === 'AI_CLASSIFY' ? [{ path: '/label', valueType: 'TEXT' as const }]
    : source?.type === 'AI_EXTRACT' ? (source.config.extractionFields ?? [])
      .filter(field => /^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(field.name))
      .map(field => ({ path: `/${field.name}`, valueType: field.valueType })) : null
  const first = fields?.[0]
  const current = rule ?? (first ? { ...blankRule, path: first.path, valueType: first.valueType } : blankRule)
  const labels = source?.type === 'AI_CLASSIFY' && current.path === '/label' && current.valueType === 'TEXT'
    ? (source.config.categories ?? []).map(category => category.label.trim()).filter(Boolean) : null
  const operators = current.valueType === 'NUMBER' ? Object.keys(comparisonLabels) as (keyof typeof comparisonLabels)[] : ['EQ', 'NE'] as const
  return <>
    <label htmlFor="builder-rule-path">Field path</label>
    {fields ? <select id="builder-rule-path" value={current.path} aria-invalid={!!issue('rule.path')} onChange={event => {
      const field = fields.find(item => item.path === event.target.value)
      if (field) onChange({ path: field.path, valueType: field.valueType, operator: 'EQ', value: '' })
    }}>
      <option value="">Choose a field</option>
      {current.path && !fields.some(field => field.path === current.path) && <option value={current.path}>{current.path} (unavailable)</option>}
      {fields.map((field, index) => <option key={`${field.path}-${index}`} value={field.path}>{field.path}</option>)}
    </select> : <>
      <input id="builder-rule-path" value={current.path} maxLength={256} placeholder="/id" aria-invalid={!!issue('rule.path')}
        aria-describedby="builder-rule-hint" onChange={event => onChange({ ...current, path: event.target.value })} />
      <small className="builder-setting-hint" id="builder-rule-hint">Use /post/id for a field or $ for the whole source output.</small>
    </>}
    <label htmlFor="builder-rule-type">Value type</label>
    <select id="builder-rule-type" value={current.valueType} aria-invalid={!!issue('rule.valueType')} onChange={event => {
      const valueType = event.target.value as ConditionRule['valueType']
      const operator = valueType === 'NUMBER' || current.operator === 'EQ' || current.operator === 'NE' ? current.operator : 'EQ'
      onChange({ ...current, valueType, operator, value: '' })
    }}>
      <option value="NUMBER">Number</option><option value="TEXT">Text</option><option value="BOOLEAN">Boolean</option>
    </select>
    <label htmlFor="builder-rule-operator">Comparison</label>
    <select id="builder-rule-operator" value={current.operator} aria-invalid={!!issue('rule.operator')}
      onChange={event => onChange({ ...current, operator: event.target.value as ConditionRule['operator'] })}>
      {operators.map(operator => <option key={operator} value={operator}>{comparisonLabels[operator]}</option>)}
    </select>
    <label htmlFor="builder-rule-value">Compare with</label>
    {labels ? <select id="builder-rule-value" value={current.value} aria-invalid={!!issue('rule.value')}
      onChange={event => onChange({ ...current, value: event.target.value })}>
      <option value="">Choose a category</option>
      {current.value && !labels.includes(current.value) && <option value={current.value}>{current.value} (unavailable)</option>}
      {labels.map((label, index) => <option key={`${label}-${index}`}>{label}</option>)}
    </select> : current.valueType === 'BOOLEAN' ? <select id="builder-rule-value" value={current.value} aria-invalid={!!issue('rule.value')}
      onChange={event => onChange({ ...current, value: event.target.value })}>
      <option value="">Choose a value</option><option value="true">True</option><option value="false">False</option>
    </select> : <input id="builder-rule-value" value={current.value} maxLength={512} aria-invalid={!!issue('rule.value')}
      onChange={event => onChange({ ...current, value: event.target.value })} />}
  </>
}
