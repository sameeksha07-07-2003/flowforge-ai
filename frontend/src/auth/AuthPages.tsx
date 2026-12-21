import { type FormEvent, type HTMLInputTypeAttribute, type ReactNode, useEffect, useRef, useState } from 'react'
import { ArrowRight, Eye, EyeOff, LockKeyhole, Mail, UserRound } from 'lucide-react'
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import googleIcon from '../assets/google-mark.png'
import { AuthError, type Account, type AuthOptions, type LoginCsrf, authApi } from './api'
import { AuthLayout } from './AuthLayout'

const newPasswordRules = {
  pattern: String.raw`(?=[\s\S]*\p{Lu})(?=[\s\S]*\p{Ll})(?=[\s\S]*\p{Nd})(?=[\s\S]*[\p{P}\p{S}])[\s\S]{8,}`,
  hint: 'Use at least 8 characters with an uppercase letter, a lowercase letter, a number, and a special character.',
}

type FieldProps = {
  id: string
  label: string
  type: HTMLInputTypeAttribute
  autoComplete: string
  placeholder: string
  value: string
  onChange: (value: string) => void
  icon: ReactNode
  error?: string
  maxLength?: number
  pattern?: string
  hint?: string
}

function Field({ id, label, type, autoComplete, placeholder, value, onChange, icon, error, maxLength, pattern, hint }: FieldProps) {
  const [visible, setVisible] = useState(false)
  return (
    <div className="field">
      <label htmlFor={id}>{label}</label>
      <div className="input-shell" data-invalid={Boolean(error)}>
        <span className="input-icon" aria-hidden="true">{icon}</span>
        <input id={id} name={id} type={visible && type === 'password' ? 'text' : type} autoComplete={autoComplete}
          value={value} onChange={event => onChange(event.target.value)} placeholder={placeholder}
          aria-invalid={Boolean(error)} aria-describedby={error ? `${id}-error` : hint ? `${id}-hint` : undefined}
          pattern={pattern} title={hint} maxLength={maxLength} required />
        {type === 'password' && (
          <button className="password-toggle" type="button" aria-label={visible ? 'Hide password' : 'Show password'}
            aria-pressed={visible} onClick={() => setVisible(!visible)}>
            {visible ? <EyeOff size={19} /> : <Eye size={19} />}
          </button>
        )}
      </div>
      {error && <p className="field-error" id={`${id}-error`}>{error}</p>}
      {hint && !error && <p className="field-hint" id={`${id}-hint`}>{hint}</p>}
    </div>
  )
}

function GoogleButton({ onClick, disabled, opening }: { onClick: () => void; disabled: boolean; opening: boolean }) {
  return <>
    <div className="auth-divider"><span>or continue with</span></div>
    <button className="google-button" type="button" onClick={onClick} disabled={disabled}>
      <img src={googleIcon} alt="" width={21} height={21} /> {opening ? 'Opening Google…' : 'Continue with Google'}
    </button>
  </>
}

function Notice({ children, success = false }: { children: ReactNode; success?: boolean }) {
  return <p className={success ? 'notice success' : 'notice'} role={success ? 'status' : 'alert'}>{children}</p>
}

export function CredentialsPage({ signup = false, onSignedIn }: { signup?: boolean; onSignedIn?: (account: Account) => void }) {
  const navigate = useNavigate()
  const [query] = useSearchParams()
  const [options, setOptions] = useState<AuthOptions>()
  const [fullName, setFullName] = useState('')
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [consent, setConsent] = useState(false)
  const [busy, setBusy] = useState<'form' | 'google' | null>(null)
  const [fields, setFields] = useState<Record<string, string>>({})
  const [error, setError] = useState('')
  const [googleError, setGoogleError] = useState('')
  const preparedLogin = useRef<{ started: number; token: Promise<LoginCsrf | undefined> }>(null)
  const callbackError = query.get('auth')
  const finishingGoogleSignup = signup && callbackError === 'terms'
  const externalNotice = callbackError === 'existing' ? 'Use your existing sign-in method for this email address.'
    : callbackError === 'google' ? 'Google sign-in could not be completed. Please try again.' : ''
  const success = query.has('registered') ? 'Account created. Log in to continue.'
    : query.has('reset') ? 'Password updated. Log in with your new password.' : ''

  useEffect(() => {
    let active = true
    authApi.options().then(value => { if (active) setOptions(value) }).catch(() => {})
    if (!signup && !preparedLogin.current) {
      preparedLogin.current = { started: Date.now(), token: authApi.prepareLogin().catch(() => undefined) }
    }
    return () => { active = false }
  }, [signup])

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setError('')
    setGoogleError('')
    setFields({})
    setBusy('form')
    try {
      if (signup) {
        const config = options ?? await authApi.options()
        const agreement = { termsAccepted: consent, policyVersion: config.policyVersion }
        if (finishingGoogleSignup) {
          await authApi.completeGoogleSignup(agreement)
          navigate('/dashboard', { replace: true })
        } else {
          await authApi.signup({ fullName, email, password, ...agreement })
          navigate('/login?registered=1', { replace: true })
        }
      } else {
        const preparation = preparedLogin.current
        preparedLogin.current = null
        const token = preparation && Date.now() - preparation.started < 60_000 ? await preparation.token : undefined
        const account = await authApi.login(email, password, token)
        if (account) onSignedIn?.(account)
        navigate('/dashboard', { replace: true })
      }
    } catch (reason) {
      if (reason instanceof AuthError) {
        setFields(reason.fields)
        setError(reason.status === 401 ? 'Your email or password did not match. Please try again.' : reason.message)
      } else {
        setError('Something went wrong. Please try again.')
      }
    } finally {
      setBusy(null)
    }
  }

  async function continueWithGoogle() {
    setError('')
    setFields({})
    setGoogleError('')
    if (signup && !consent) {
      setGoogleError('Check the Terms of Service and Privacy Policy box above to continue with Google.')
      return
    }
    setBusy('google')
    try {
      const config = options ?? await authApi.options()
      const endpoint = await authApi.google({ signup, policyVersion: config.policyVersion, termsAccepted: consent })
      if (endpoint.redirectTo !== '/oauth2/authorization/google') {
        throw new Error('Unexpected sign-in destination.')
      }
      window.location.assign(endpoint.redirectTo)
    } catch (reason) {
      setGoogleError(reason instanceof Error ? reason.message : 'Google sign-in could not start.')
      setBusy(null)
    }
  }

  return (
    <AuthLayout signup={signup}>
      <header className="auth-heading">
        <h1>{finishingGoogleSignup ? 'Finish your Google sign-up' : signup ? 'Create your account' : 'Welcome back! 👋'}</h1>
        <p>{finishingGoogleSignup ? 'Accept the policies below to create your FlowForge account.'
          : signup ? 'Start your journey with FlowForge AI' : 'Log in to your FlowForge AI account'}</p>
      </header>
      {(error || externalNotice) && <Notice>{error || externalNotice}</Notice>}
      {success && !error && <Notice success>{success}</Notice>}
      <form className="credentials-form" onSubmit={submit}>
        {!finishingGoogleSignup && <>
          {signup && <Field id="fullName" label="Full Name" type="text" autoComplete="name"
            value={fullName} onChange={setFullName} placeholder="Enter your full name"
            icon={<UserRound size={18} />} maxLength={120} error={fields.fullName} />}
          <Field id="email" label="Email Address" type="email" autoComplete="email" value={email} onChange={setEmail}
            placeholder="Enter your email address" icon={<Mail size={19} />} maxLength={254} error={fields.email} />
          <Field id="password" label="Password" type="password" autoComplete={signup ? 'new-password' : 'current-password'}
            value={password} onChange={setPassword} icon={<LockKeyhole size={18} />}
            placeholder={signup ? 'Create a password' : 'Enter your password'} maxLength={128}
            error={fields.password} {...(signup ? newPasswordRules : {})} />
        </>}
        {signup ? (
          <div className="consent-row">
            <input id="terms" type="checkbox" checked={consent}
              onChange={event => { setConsent(event.target.checked); setGoogleError('') }} required />
            <div>
              <label htmlFor="terms">I agree to the </label>
              <a href={options?.termsUrl || '/terms'} target="_blank" rel="noopener noreferrer">Terms of Service</a>
              {' and '}
              <a href={options?.privacyUrl || '/privacy'} target="_blank" rel="noopener noreferrer">Privacy Policy</a>
            </div>
          </div>
        ) : <div className="forgot-link"><Link to="/forgot-password">Forgot your password?</Link></div>}
        <button className="primary-button" disabled={busy !== null}>
          {busy === 'form' ? 'Please wait…' : finishingGoogleSignup ? 'Create account' : signup ? 'Sign Up' : 'Log In'}
          <ArrowRight size={21} aria-hidden="true" />
        </button>
      </form>
      {finishingGoogleSignup ? <p className="auth-back">
        <Link to="/signup" replace onClick={() => { setConsent(false); setError('') }}>Start over</Link>
      </p> : <>
        {googleError && <Notice>{googleError}</Notice>}
        <GoogleButton onClick={continueWithGoogle} disabled={busy !== null} opening={busy === 'google'} />
      </>}
    </AuthLayout>
  )
}

export function PasswordRecoveryPage({ reset = false }: { reset?: boolean }) {
  const navigate = useNavigate()
  const location = useLocation()
  const token = new URLSearchParams(location.hash.slice(1)).get('token') ?? ''
  const [credential, setCredential] = useState('')
  const [confirmation, setConfirmation] = useState('')
  const [confirmationError, setConfirmationError] = useState('')
  const [busy, setBusy] = useState(false)
  const [status, setStatus] = useState('')
  const [error, setError] = useState('')
  const [fieldError, setFieldError] = useState('')
  const submitLabel = busy
    ? (reset ? 'Saving password…' : 'Sending reset link…')
    : (reset ? 'Save password' : 'Send reset link')

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setError('')
    setFieldError('')
    setConfirmationError('')
    if (reset && credential !== confirmation) {
      setConfirmationError('The passwords must match.')
      return
    }
    setBusy(true)
    try {
      if (reset) {
        await authApi.reset(token, credential)
        navigate('/login?reset=1', { replace: true })
      } else {
        await authApi.forgot(credential)
        setStatus('If an account uses that email, you’ll receive a password reset link.')
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : 'Please try again.')
      if (reason instanceof AuthError) {
        setFieldError(reason.fields[reset ? 'password' : 'email'] ?? '')
        if (reason.fields.token) setError(reason.fields.token)
      }
    } finally {
      setBusy(false)
    }
  }

  return <AuthLayout>
    <header className="auth-heading">
      <h1>{reset ? 'Set a new password' : 'Reset your password'}</h1>
      <p>{reset ? 'Choose a long, unique password for your account.' : 'Enter your email and we’ll send a reset link.'}</p>
    </header>
    {error && <Notice>{error}</Notice>}
    {status && <Notice success>{status}</Notice>}
    {reset && !token ? <Notice>This reset link is incomplete. <Link to="/forgot-password">Request a new link</Link>.</Notice>
      : !status && <form className="credentials-form" onSubmit={submit} aria-busy={busy}>
        <Field id={reset ? 'password' : 'email'} label={reset ? 'New password' : 'Email Address'}
          type={reset ? 'password' : 'email'} autoComplete={reset ? 'new-password' : 'email'}
          placeholder={reset ? 'Create a password' : 'Enter your email address'}
          icon={reset ? <LockKeyhole size={18} /> : <Mail size={19} />}
          value={credential} onChange={value => { setCredential(value); setConfirmationError('') }} error={fieldError}
          maxLength={reset ? 128 : 254} {...(reset ? newPasswordRules : {})} />
        {reset && <Field id="confirmPassword" label="Confirm new password" type="password" autoComplete="new-password"
          placeholder="Enter your new password again" icon={<LockKeyhole size={18} />} maxLength={128}
          value={confirmation} onChange={value => { setConfirmation(value); setConfirmationError('') }}
          error={confirmationError} />}
        <button className="primary-button" disabled={busy}>{submitLabel}</button>
      </form>}
    <p className="auth-back"><Link to="/login">Back to log in</Link></p>
  </AuthLayout>
}
