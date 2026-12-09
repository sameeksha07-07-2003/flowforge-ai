import { type FormEvent, useEffect, useRef, useState } from 'react'
import { Network, Pencil, Trash2, X } from 'lucide-react'
import { AuthError } from '../auth/api'
import { workflowApi, type Workflow } from './workflowApi'

export type WorkflowAction = { kind: 'create' } | { kind: 'edit' | 'delete'; workflow: Workflow }

type Props = {
  action: WorkflowAction
  onClose: () => void
  onChanged: (message: string) => void
  onUnauthorized: () => void
  onReload: () => void
}

export function WorkflowDialog({ action, onClose, onChanged, onUnauthorized, onReload }: Props) {
  const dialog = useRef<HTMLDialogElement>(null)
  const workflow = action.kind === 'create' ? undefined : action.workflow
  const [name, setName] = useState(workflow?.name ?? '')
  const [description, setDescription] = useState(workflow?.description ?? '')
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  const [fields, setFields] = useState<Record<string, string>>({})
  const [refreshNeeded, setRefreshNeeded] = useState(false)
  const deleting = action.kind === 'delete'
  const Icon = deleting ? Trash2 : action.kind === 'edit' ? Pencil : Network

  useEffect(() => {
    const element = dialog.current
    element?.showModal()
    element?.querySelector<HTMLElement>('[data-initial-focus]')?.focus()
    return () => element?.close()
  }, [])

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (pending || refreshNeeded) return
    const values = { name: name.trim(), description: description.trim() }
    if (!deleting && !values.name) {
      setFields({ name: 'Enter a workflow name.' })
      return
    }
    setPending(true)
    setError('')
    setFields({})
    try {
      if (action.kind === 'create') {
        await workflowApi.create(values)
        onChanged('Workflow created.')
      } else if (action.kind === 'edit') {
        await workflowApi.update(action.workflow, values)
        onChanged('Changes saved.')
      } else {
        await workflowApi.remove(action.workflow.id)
        onChanged('Workflow deleted.')
      }
    } catch (reason) {
      if (reason instanceof AuthError) {
        if (reason.status === 401) { onUnauthorized(); return }
        if (reason.status === 409 || reason.status === 404) {
          setRefreshNeeded(true)
          setError(reason.status === 409 ? 'This workflow changed since you opened it. Reload the list and try again.'
            : 'This workflow is no longer available. Reload the list to continue.')
        } else {
          setFields(reason.fields)
          setError(reason.message)
        }
      } else setError('Could not save the change. Try again.')
      setPending(false)
    }
  }

  const title = deleting ? 'Delete this workflow?' : action.kind === 'create' ? 'Create Workflow' : 'Edit Workflow'
  const submitLabel = deleting ? 'Delete Workflow' : action.kind === 'create' ? 'Create Workflow' : 'Save Changes'
  const pendingLabel = deleting ? 'Deleting…' : action.kind === 'create' ? 'Creating…' : 'Saving…'

  return <dialog className={`workflow-dialog${deleting ? ' workflow-dialog-delete' : ''}`} ref={dialog}
    aria-labelledby="workflow-dialog-title" onCancel={event => { event.preventDefault(); if (!pending) onClose() }}>
    <form onSubmit={save}>
      <header className="workflow-dialog-header">
        <span className="workflow-dialog-icon"><Icon size={26} aria-hidden="true" /></span>
        <h2 id="workflow-dialog-title">{title}</h2>
        <button className="workflow-dialog-close" type="button" aria-label="Close dialog" disabled={pending} onClick={onClose}>
          <X size={22} />
        </button>
      </header>
      <div className="workflow-dialog-body">
        {deleting ? <p><strong>{workflow?.name}</strong> will be removed from My Workflows.</p> : <>
          {action.kind === 'create' && <p>Your new workflow will be saved as a draft.</p>}
          <label htmlFor="workflow-name">Workflow Name</label>
          <input id="workflow-name" data-initial-focus required maxLength={120} disabled={pending} value={name}
            placeholder="Enter workflow name" aria-invalid={!!fields.name} aria-describedby={fields.name ? 'workflow-name-error' : undefined}
            onChange={event => { setName(event.target.value); if (fields.name) setFields({ ...fields, name: '' }) }} />
          {fields.name && <span className="workspace-error" id="workflow-name-error">{fields.name}</span>}
          <label htmlFor="workflow-description">Description <span>optional</span></label>
          <textarea id="workflow-description" maxLength={1000} rows={3} disabled={pending} value={description}
            placeholder="Describe what this workflow will do…" aria-invalid={!!fields.description}
            aria-describedby={fields.description ? 'workflow-description-error' : undefined}
            onChange={event => { setDescription(event.target.value); if (fields.description) setFields({ ...fields, description: '' }) }} />
          {fields.description && <span className="workspace-error" id="workflow-description-error">{fields.description}</span>}
        </>}
        {error && <p className="workspace-error" role="alert">{error}</p>}
      </div>
      <footer className="workflow-dialog-actions">
        <button className="workspace-button workspace-secondary" type="button" data-initial-focus={deleting ? '' : undefined} disabled={pending} onClick={onClose}>Cancel</button>
        {refreshNeeded ? <button className="workspace-button workspace-primary" type="button" onClick={onReload}>Reload Workflows</button>
          : <button className={`workspace-button ${deleting ? 'workspace-danger' : 'workspace-primary'}`} type="submit" disabled={pending}>
            {pending ? pendingLabel : submitLabel}
          </button>}
      </footer>
    </form>
  </dialog>
}
