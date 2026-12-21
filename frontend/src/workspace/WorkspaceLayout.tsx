import { useCallback, useEffect, useRef, useState } from 'react'
import { ChevronDown, CirclePlay, House, LogOut, Network, Plug, Search } from 'lucide-react'
import { Link, Navigate, NavLink, Outlet, useLocation, useOutletContext, useSearchParams } from 'react-router-dom'
import { AuthError, type Account, authApi } from '../auth/api'
import { Wordmark } from '../auth/AuthLayout'
import { clearBuilderPrefetch } from './builder/builderApi'

type WorkspaceContext = { account: Account; endSession: () => void }

export function useWorkspace() {
  return useOutletContext<WorkspaceContext>()
}

export function WorkspaceLayout({ signedInAccount, clearSignedInAccount }: { signedInAccount?: Account; clearSignedInAccount: () => void }) {
  const [account, setAccount] = useState<Account | null | undefined>(signedInAccount)
  const receivedLoginAccount = useRef(signedInAccount !== undefined)
  const [error, setError] = useState('')
  const [attempt, setAttempt] = useState(0)
  const endSession = useCallback(() => {
    clearBuilderPrefetch()
    clearSignedInAccount()
    setAccount(null)
  }, [clearSignedInAccount])
  const { pathname } = useLocation()
  const workflows = pathname.replace(/\/+$/, '') === '/workflows'
  const builder = /^\/workflows\/[^/]+\/builder\/?$/.test(pathname)
  const executionDetails = /^\/executions\/[^/]+\/?$/.test(pathname)
  const executions = pathname.replace(/\/+$/, '') === '/executions'
  const connections = pathname.replace(/\/+$/, '') === '/connections'

  useEffect(() => {
    if (receivedLoginAccount.current) {
      clearSignedInAccount()
      return
    }
    let current = true
    authApi.me().then(user => { if (current) setAccount(user) }).catch(reason => {
      if (!current) return
      if (reason instanceof AuthError && reason.status === 401) endSession()
      else setError(reason instanceof Error ? reason.message : 'Could not load your account.')
    })
    return () => { current = false }
  }, [attempt, clearSignedInAccount, endSession])

  useEffect(() => () => clearBuilderPrefetch(), [])

  if (account === null) return <Navigate to="/login" replace />
  if (!account) return <main className="workspace-loading">
    <Wordmark />
    {error ? <><p role="alert">{error}</p><button className="workspace-button workspace-primary" onClick={() => {
      setError('')
      setAttempt(current => current + 1)
    }}>Try again</button></> : <p role="status">Loading your workspace…</p>}
  </main>

  return <div className="workspace-shell">
    <aside className="workspace-sidebar">
      <Link className="workspace-brand" to="/dashboard" aria-label="FlowForge AI dashboard"><Wordmark /></Link>
      <nav aria-label="Workspace navigation">
        <NavLink to="/dashboard"><House />Dashboard</NavLink>
        <NavLink to="/workflows"><Network />My Workflows</NavLink>
        <NavLink to="/executions"><CirclePlay />Executions</NavLink>
        <NavLink to="/connections"><Plug />Connections</NavLink>
      </nav>
    </aside>
    <div className="workspace-main">
      <header className="workspace-header" data-builder={builder}>
        <h1>{builder ? 'Visual Workflow Builder' : workflows ? 'My Workflows' : executionDetails ? 'Run Details'
          : executions ? 'Execution History' : connections ? 'Connections' : 'Dashboard'}</h1>
        {workflows && <WorkspaceSearch />}
        <ProfileMenu account={account} endSession={endSession} />
      </header>
      <main className="workspace-content"><Outlet context={{ account, endSession } satisfies WorkspaceContext} /></main>
    </div>
  </div>
}

function WorkspaceSearch() {
  const [params, setParams] = useSearchParams()
  const input = useRef<HTMLInputElement>(null)
  useEffect(() => {
    function shortcut(event: KeyboardEvent) {
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k' && !document.querySelector('dialog[open]')) {
        event.preventDefault()
        input.current?.focus()
      }
    }
    window.addEventListener('keydown', shortcut)
    return () => window.removeEventListener('keydown', shortcut)
  }, [])

  return <label className="workspace-search">
    <Search size={20} aria-hidden="true" />
    <input type="search" ref={input} aria-label="Search workflows by name" placeholder="Search workflows by name…"
      value={params.get('q') ?? ''} maxLength={120} onChange={event => {
        const next = new URLSearchParams(params)
        if (event.target.value) next.set('q', event.target.value)
        else next.delete('q')
        next.delete('page')
        setParams(next, { replace: true })
      }} />
    <kbd aria-hidden="true">Ctrl K</kbd>
  </label>
}

function ProfileMenu({ account, endSession }: WorkspaceContext) {
  const [open, setOpen] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const menu = useRef<HTMLDivElement>(null)
  const trigger = useRef<HTMLButtonElement>(null)
  const name = account.fullName.trim().split(/\s+/)
  const initials = name.slice(0, 2).map(part => Array.from(part)[0]).join('').toUpperCase()

  useEffect(() => {
    if (!open || busy) return
    function outside(event: PointerEvent) {
      if (event.target instanceof Node && !menu.current?.contains(event.target)) setOpen(false)
    }
    function escape(event: KeyboardEvent) {
      if (event.key === 'Escape') {
        setOpen(false)
        trigger.current?.focus()
      }
    }
    document.addEventListener('pointerdown', outside)
    document.addEventListener('keydown', escape)
    return () => {
      document.removeEventListener('pointerdown', outside)
      document.removeEventListener('keydown', escape)
    }
  }, [open, busy])

  async function logout() {
    setBusy(true)
    setError('')
    try {
      await authApi.logout()
      endSession()
    } catch (reason) {
      if (reason instanceof AuthError && reason.status === 401) endSession()
      else setError(reason instanceof Error ? reason.message : 'Could not log out.')
      setBusy(false)
    }
  }

  return <div className="workspace-profile" ref={menu}>
    <button className="workspace-profile-trigger" ref={trigger} type="button" aria-label="Account menu" aria-expanded={open}
      aria-controls="workspace-account" disabled={busy} onClick={() => setOpen(!open)}>
      <span className="workspace-avatar" aria-hidden="true">{initials}</span>
      <span className="workspace-profile-name">{name[0]}</span>
      <ChevronDown size={17} aria-hidden="true" />
    </button>
    {open && <div className="workspace-profile-panel" id="workspace-account">
      <div className="workspace-profile-details"><strong>{account.fullName}</strong><span>{account.email}</span></div>
      <button type="button" className="workspace-profile-logout" disabled={busy} onClick={logout}>
        <LogOut size={18} />{busy ? 'Logging out…' : 'Log out'}
      </button>
      {error && <p className="workspace-error" role="alert">{error}</p>}
    </div>}
  </div>
}
