import { type FormEvent, useEffect, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { useWorkspace } from '../WorkspaceLayout'
import { AuthError } from '../../auth/api'
import { type ManualConnectionKind, type ConnectionList, type SavedConnection, connectionsApi } from './connectionsApi'
import './connections.css'

const kindLabel = { API: 'API bearer token', RESEND: 'Resend email', GMAIL: 'Google-authorized Gmail' } as const
type Action = { connection: SavedConnection; mode: 'key' | 'test' }

export function ConnectionsPage() {
  const { endSession } = useWorkspace()
  const [searchParams, setSearchParams] = useSearchParams()
  const [connections, setConnections] = useState<ConnectionList>()
  const [kind, setKind] = useState<ManualConnectionKind>('API')
  const [action, setAction] = useState<Action>()
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const [reload, setReload] = useState(0)

  useEffect(() => {
    const result = searchParams.get('gmail')
    if (!result) return
    if (result === 'connected') setNotice('Gmail is connected. Select it in a Send Email activity.')
    else if (result === 'cancelled') setError('Gmail authorization was cancelled. Connect again when ready.')
    else if (result === 'expired') setError('Your Gmail authorization session expired. Connect again.')
    else if (result === 'wrong-account') setError('Choose the original Gmail address to reconnect this connection.')
    else setError('Could not connect Gmail. Check the Google consent settings and authorize email sending again.')
    const next = new URLSearchParams(searchParams)
    next.delete('gmail')
    setSearchParams(next, { replace: true })
  }, [searchParams, setSearchParams])

  useEffect(() => {
    const abort = new AbortController()
    connectionsApi.list(abort.signal).then(result => {
      if (!abort.signal.aborted) setConnections(result)
    }).catch(reason => {
      if (abort.signal.aborted) return
      if (reason instanceof AuthError && reason.status === 401) endSession()
      else setError('Could not load your saved connections.')
    })
    return () => abort.abort()
  }, [endSession, reload])

  async function perform(work: () => Promise<void>) {
    if (busy) return
    setBusy(true)
    setNotice('')
    setError('')
    try {
      await work()
    } catch (reason) {
      if (reason instanceof AuthError && reason.status === 401) endSession()
      else setError(reason instanceof AuthError ? Object.values(reason.fields)[0] ?? reason.message : 'Try again in a moment.')
    } finally {
      setBusy(false)
    }
  }

  function create(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const formElement = event.currentTarget
    const form = new FormData(formElement)
    void perform(async () => {
      await connectionsApi.create({ kind, name: String(form.get('name')), scope: String(form.get('scope')), key: String(form.get('key')) })
      formElement.reset()
      setNotice('Connection saved.')
      setReload(value => value + 1)
    })
  }

  function connectGmail(id?: string) {
    void perform(async () => {
      const result = await connectionsApi.connectGmail(id)
      window.location.assign(result.authorizationUrl)
    })
  }

  function testOrRotate(event: FormEvent<HTMLFormElement>, selected: Action) {
    event.preventDefault()
    const value = String(new FormData(event.currentTarget).get('value'))
    void perform(async () => {
      if (selected.mode === 'key') {
        await connectionsApi.replaceKey(selected.connection.id, value)
        setNotice('Connection key replaced.')
        setAction(undefined)
      } else {
        const result = await connectionsApi.test(selected.connection.id, selected.connection.kind === 'API' ? { url: value } : { recipient: value })
        if (result.succeeded) setNotice(result.detail)
        else setError(result.detail)
      }
    })
  }

  function remove(connection: SavedConnection) {
    if (!window.confirm(`Remove ${connection.name}? Steps that use it will need another connection.`)) return
    void perform(async () => {
      await connectionsApi.remove(connection.id)
      if (action?.connection.id === connection.id) setAction(undefined)
      setNotice('Connection removed.')
      setReload(value => value + 1)
    })
  }

  return <div className="flow-connections">
    <h2>Saved connections</h2>
    {error && <div className="builder-feedback builder-feedback-error" role="alert">{error}{!connections && <button type="button"
      onClick={() => { setError(''); setReload(value => value + 1) }}>Retry</button>}</div>}
    {notice && <div className="builder-feedback" role="status">{notice}</div>}
    {!connections && !error && <p role="status">Loading connections…</p>}
    {connections && !connections.configured && <p className="builder-feedback">Set <code>FLOWFORGE_CONNECTIONS_ENCRYPTION_KEY</code> on the backend to use saved keys.</p>}
    {connections?.configured && <section className="flow-connection-card flow-connection-form">
      <h3>Connect Gmail</h3>
      <p>Authorize a Gmail account to send workflow emails from that address. You can use a different email to sign in to FlowForge.</p>
      <button className="workspace-button workspace-primary" type="button" disabled={busy || !connections.gmailConfigured}
        onClick={() => connectGmail()}>Connect Gmail</button>
      {!connections.gmailConfigured && <p className="builder-setting-hint">Gmail authorization is currently unavailable.</p>}
    </section>}
    {connections?.configured && <form className="flow-connection-card flow-connection-form" onSubmit={create}>
      <h3>Add connection</h3>
      <label>Connection type<select value={kind} onChange={event => setKind(event.target.value as ManualConnectionKind)} disabled={busy}>
        <option value="API">API bearer token</option><option value="RESEND">Resend email</option>
      </select></label>
      <label>Connection name<input name="name" required maxLength={80} disabled={busy} /></label>
      <label>{kind === 'API' ? 'Approved HTTPS origin' : 'Verified sender email'}<input key={kind} name="scope" required maxLength={254}
        type={kind === 'API' ? 'url' : 'email'} placeholder={kind === 'API' ? 'https://api.example.com' : 'sender@example.com'} disabled={busy} /></label>
      <label>{kind === 'API' ? 'Bearer token' : 'Resend API key'}<input name="key" type="password" autoComplete="new-password" required
        minLength={8} maxLength={2048} disabled={busy} /></label>
      <button className="workspace-button workspace-primary" disabled={busy}>Save connection</button>
    </form>}
    {connections?.items.map(connection => <article className="flow-connection-card" key={connection.id}>
      <div className="flow-connection-title"><div><h3>{connection.name}</h3><p>{kindLabel[connection.kind]} · {connection.scope}</p></div>
        <div className="flow-connection-actions">
          <button className="workspace-button workspace-secondary" type="button" disabled={busy || !connections.configured}
            onClick={() => setAction({ connection, mode: 'test' })}>Test</button>
          {connection.kind === 'GMAIL' ? <button className="workspace-button workspace-secondary" type="button" disabled={busy || !connections.gmailConfigured}
            onClick={() => connectGmail(connection.id)}>Reconnect Gmail</button> : <button className="workspace-button workspace-secondary" type="button" disabled={busy || !connections.configured}
            onClick={() => setAction({ connection, mode: 'key' })}>Replace key</button>}
          <button className="workspace-button workspace-secondary" type="button" disabled={busy} onClick={() => remove(connection)}>Remove</button>
        </div>
      </div>
      {action?.connection.id === connection.id && <form className="flow-connection-form" key={action.mode} onSubmit={event => testOrRotate(event, action)}>
        <label>{action.mode === 'key' ? 'New key' : connection.kind === 'API' ? 'HTTPS test URL' : 'Test recipient'}
          <input name="value" type={action.mode === 'key' ? 'password' : connection.kind === 'API' ? 'url' : 'email'} required
            autoComplete={action.mode === 'key' ? 'new-password' : 'off'} defaultValue={action.mode === 'test' && connection.kind === 'API' ? connection.scope : ''}
            minLength={action.mode === 'key' ? 8 : undefined} maxLength={2048} disabled={busy} />
        </label>
        <div className="flow-connection-actions">
          <button className="workspace-button workspace-primary" disabled={busy}>{action.mode === 'key' ? 'Save new key'
            : connection.kind === 'API' ? 'Check API' : 'Send test email'}</button>
          <button className="workspace-button workspace-secondary" type="button" disabled={busy} onClick={() => setAction(undefined)}>Close</button>
        </div>
      </form>}
    </article>)}
  </div>
}
