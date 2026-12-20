import { Plus, X } from 'lucide-react'
import { maxAiFields, type Category, type ExtractionField } from './builderApi'

type FieldIssue = (field: string) => string | undefined

export function ExtractionFields({ fields, issue, onChange }: {
  fields: ExtractionField[]; issue: FieldIssue; onChange: (fields: ExtractionField[]) => void;
}) {
  function update(index: number, field: ExtractionField) {
    onChange(fields.map((item, position) => position === index ? field : item))
  }

  return <div className="builder-data-fields" role="group" aria-label="Fields to extract">
    <small className="builder-setting-hint">Define the fields to return. Information missing from the source becomes null.</small>
    {fields.map((field, index) => <div className="builder-field-mapping" key={index}>
      <label htmlFor={`builder-extract-name-${index}`}>Field name <span className="builder-sr-only">{index + 1}</span></label>
      <button type="button" className="builder-field-action" aria-label={`Remove extraction field ${index + 1}`}
        onClick={() => onChange(fields.filter((_, position) => position !== index))}><X size={15} aria-hidden="true" /></button>
      <input id={`builder-extract-name-${index}`} value={field.name} maxLength={64} placeholder="order_total"
        aria-required="true" aria-invalid={!!issue(`extractionFields.${index}.name`)}
        onChange={event => update(index, { ...field, name: event.target.value })} />
      <label htmlFor={`builder-extract-type-${index}`}>Data type</label>
      <select id={`builder-extract-type-${index}`} value={field.valueType} aria-invalid={!!issue(`extractionFields.${index}.valueType`)}
        onChange={event => update(index, { ...field, valueType: event.target.value as ExtractionField['valueType'] })}>
        <option value="TEXT">Text</option><option value="NUMBER">Number</option><option value="BOOLEAN">Boolean</option>
      </select>
      <label htmlFor={`builder-extract-description-${index}`}>Description (optional)</label>
      <textarea id={`builder-extract-description-${index}`} rows={2} maxLength={300} value={field.description}
        placeholder="Total order value before tax" onChange={event => update(index, { ...field, description: event.target.value })} />
    </div>)}
    <button type="button" className="builder-field-action" disabled={fields.length >= maxAiFields} aria-invalid={!!issue('extractionFields')}
      onClick={() => onChange([...fields, { name: '', valueType: 'TEXT', description: '' }])}>
      <Plus size={15} aria-hidden="true" /> Add extraction field
    </button>
  </div>
}

export function ClassificationFields({ categories, issue, onChange }: {
  categories: Category[]; issue: FieldIssue; onChange: (categories: Category[]) => void;
}) {
  function update(index: number, category: Category) {
    onChange(categories.map((item, position) => position === index ? category : item))
  }

  return <div className="builder-data-fields" role="group" aria-label="Classification categories">
    <small className="builder-setting-hint">Define at least two categories. A Condition can compare the selected label at /label.</small>
    {categories.map((category, index) => <div className="builder-field-mapping" key={index}>
      <label htmlFor={`builder-category-label-${index}`}>Category label <span className="builder-sr-only">{index + 1}</span></label>
      <button type="button" className="builder-field-action" aria-label={`Remove category ${index + 1}`}
        onClick={() => onChange(categories.filter((_, position) => position !== index))}><X size={15} aria-hidden="true" /></button>
      <input id={`builder-category-label-${index}`} value={category.label} maxLength={80} placeholder="urgent" aria-required="true"
        aria-invalid={!!issue(`categories.${index}.label`)} onChange={event => update(index, { ...category, label: event.target.value })} />
      <label htmlFor={`builder-category-description-${index}`}>Description (optional)</label>
      <textarea id={`builder-category-description-${index}`} rows={2} maxLength={300} value={category.description}
        placeholder="Requires immediate attention" onChange={event => update(index, { ...category, description: event.target.value })} />
    </div>)}
    <button type="button" className="builder-field-action" disabled={categories.length >= maxAiFields} aria-invalid={!!issue('categories')}
      onClick={() => onChange([...categories, { label: '', description: '' }])}>
      <Plus size={15} aria-hidden="true" /> Add category
    </button>
  </div>
}
