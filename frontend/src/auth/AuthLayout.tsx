import type { ReactNode } from 'react'
import { Activity, ArrowRight, ShieldCheck, Zap } from 'lucide-react'
import { Link } from 'react-router-dom'
import artwork from '../assets/auth-artwork.webp'

export function Wordmark() {
  return <span className="wordmark"><span className="brand-mark" aria-hidden="true" />FlowForge AI</span>
}

export function AuthLayout({ signup = false, children }: { signup?: boolean; children: ReactNode }) {
  return (
    <main className="auth-shell">
      <aside className="brand-panel">
        <div className="brand-content">
          <Wordmark />
          <div className="brand-message">
            <p className="brand-title">Build, Automate and<br />Run <span>AI Workflows</span></p>
            <p>Turn ideas into automated workflows with the power of AI.</p>
          </div>
          <div className="brand-art" aria-hidden="true"><img src={artwork} alt="" decoding="async" /></div>
          <div className="brand-features">
            <span><Zap />No-code Builder</span>
            <span><ShieldCheck />Secure Access</span>
            <span><Activity />Monitor Workflows</span>
          </div>
        </div>
      </aside>
      <section className="form-panel" aria-label={signup ? 'Create an account' : 'Account access'}>
        <div className="auth-switch">
          <span>{signup ? 'Already have an account?' : 'New to FlowForge AI?'}</span>
          <Link to={signup ? '/login' : '/signup'}>{signup ? 'Log in' : 'Sign Up'} <ArrowRight size={18} /></Link>
        </div>
        <div className="auth-content">{children}</div>
        <footer className="auth-policy-links">
          <Link to="/terms">Terms of Service</Link>
          <Link to="/privacy">Privacy Policy</Link>
        </footer>
      </section>
    </main>
  )
}
