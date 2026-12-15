import { type FormEvent, useEffect, useRef, useState } from 'react'
import { Sparkles, X } from 'lucide-react'
import { AuthError } from '../auth/api'
import { workflowApi } from './workflowApi'

type Props = { onClose: () => void; onCreated: (id: string) => void; onUnauthorized: () => void }

export function AiWorkflowDialog({ onClose, onCreated, onUnauthorized }: Props) {
  const dialog = useRef<HTMLDialogElement>(null)
  const [prompt, setPrompt] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  useEffect(() => {
    const element = dialog.current
    element?.showModal()
    element?.querySelector('textarea')?.focus()
    return () => element?.close()
  }, [])

  async function generate(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy || !prompt.trim()) return
    setBusy(true)
    setError('')
    try {
      const draft = await workflowApi.createAiDraft(prompt.trim())
      onCreated(draft.id)
    } catch (reason) {
      if (reason instanceof AuthError && reason.status === 401) onUnauthorized()
      else setError(reason instanceof AuthError ? Object.values(reason.fields)[0] ?? reason.message : 'Could not generate a draft. Try again.')
    } finally {
      setBusy(false)
    }
  }

  return <dialog className="workflow-dialog" ref={dialog} aria-labelledby="ai-workflow-title" onCancel={event => {
    event.preventDefault()
    if (!busy) onClose()
  }}>
    <form onSubmit={event => void generate(event)}>
      <header className="workflow-dialog-header">
        <span className="workflow-dialog-icon"><Sparkles size={25} aria-hidden="true" /></span>
        <h2 id="ai-workflow-title">Create with AI</h2>
        <button className="workflow-dialog-close" type="button" aria-label="Close dialog" disabled={busy} onClick={onClose}><X size={18} /></button>
      </header>
      <div className="workflow-dialog-body">
        <p>The AI creates a draft in the Builder. Review it and fill in missing details before you activate it.</p>
        <label htmlFor="ai-workflow-prompt">What should the workflow do?</label>
        <textarea id="ai-workflow-prompt" rows={7} maxLength={2000} required disabled={busy} value={prompt}
          onChange={event => setPrompt(event.target.value)} placeholder="Fetch https://jsonplaceholder.typicode.com/posts/1 and summarize the title and body." />
        {error && <p className="workspace-error" role="alert">{error}</p>}
        {busy && <p role="status">Generating your draft…</p>}
      </div>
      <footer className="workflow-dialog-actions">
        <button className="workspace-button workspace-secondary" type="button" disabled={busy} onClick={onClose}>Cancel</button>
        <button className="workspace-button workspace-primary" type="submit" disabled={busy || !prompt.trim()}>Generate draft</button>
      </footer>
    </form>
  </dialog>
}
