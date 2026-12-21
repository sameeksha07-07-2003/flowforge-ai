export type Account = { id: string; fullName: string; email: string }
export type AuthOptions = {
  googleEnabled: boolean
  passwordResetEnabled: boolean
  policyVersion: string
  termsUrl: string
  privacyUrl: string
}

export type ApiIssue = { nodeId?: string | null; field: string; message: string }
export type LoginCsrf = { headerName: string; token: string }

export class AuthError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly fields: Record<string, string> = {},
    readonly issues: ApiIssue[] = [],
    readonly retryAfterSeconds?: number,
  ) {
    super(message)
  }
}

export async function apiRequest<T>(path: string, init?: RequestInit): Promise<T> {
  let response: Response
  try {
    response = await fetch(path, {
      credentials: 'same-origin',
      cache: 'no-store',
      ...init,
    })
  } catch {
    throw new AuthError('Could not reach FlowForge. Check that the backend is running and try again.', 0)
  }
  if (!response.ok) {
    const json = await response.json().catch(() => ({})) as {
      message?: string
      detail?: string
      fields?: Record<string, string>
      issues?: ApiIssue[]
    }
    const fallback = response.status === 429
      ? 'Too many attempts. Try again in a few minutes.'
      : 'The request could not be completed. Please try again.'
    let message = json.message ?? json.detail ?? fallback
    const retryHeader = response.headers.get('Retry-After')
    const seconds = retryHeader && /^\d+$/.test(retryHeader) ? Number(retryHeader) : 0
    const retryAfter = Number.isSafeInteger(seconds) && seconds > 0 ? seconds : undefined
    if (retryAfter && (response.status === 429 || response.status === 503)) {
      const minutes = Math.ceil(retryAfter / 60)
      const wait = retryAfter < 60 ? `${retryAfter} second${retryAfter === 1 ? '' : 's'}` : `${minutes} minute${minutes === 1 ? '' : 's'}`
      message = `${json.message ?? json.detail ?? 'Please wait.'} Try again in ${wait}.`
    }
    throw new AuthError(message, response.status, json.fields, json.issues, retryAfter)
  }
  const body = await response.text()
  return (body ? JSON.parse(body) : undefined) as T
}

function request<T>(path: string) {
  return apiRequest<T>('/api/auth' + path)
}

export async function apiMutation<T>(path: string, method: 'POST' | 'PUT' | 'PATCH' | 'DELETE', body?: object | URLSearchParams, preparedCsrf?: LoginCsrf): Promise<T> {
  const csrf = preparedCsrf ?? await request<LoginCsrf>('/csrf')
  const isForm = body instanceof URLSearchParams
  return apiRequest<T>(path, {
    method,
    headers: {
      [csrf.headerName]: csrf.token,
      ...(body === undefined ? {} : {
        'Content-Type': isForm ? 'application/x-www-form-urlencoded' : 'application/json',
      }),
    },
    body: isForm ? body : body === undefined ? undefined : JSON.stringify(body),
  })
}

function post<T>(path: string, body?: object | URLSearchParams) {
  return apiMutation<T>('/api/auth' + path, 'POST', body)
}

export const authApi = {
  options: () => request<AuthOptions>('/options'),
  me: () => request<Account>('/me'),
  prepareLogin: () => request<LoginCsrf>('/csrf'),
  login: async (email: string, password: string, preparedCsrf?: LoginCsrf) => {
    const form = new URLSearchParams({ email, password, includeAccount: 'true' })
    try {
      return await apiMutation<Account | undefined>('/api/auth/login', 'POST', form, preparedCsrf)
    } catch (reason) {
      // A token prepared while typing may have expired or been rotated in another tab.
      if (!(reason instanceof AuthError) || reason.status !== 403 || !preparedCsrf) throw reason
      return apiMutation<Account | undefined>('/api/auth/login', 'POST', form)
    }
  },
  signup: (data: { fullName: string; email: string; password: string; policyVersion: string; termsAccepted: boolean }) =>
    post<void>('/signup', data),
  google: (data: { signup: boolean; policyVersion?: string; termsAccepted: boolean }) =>
    post<{ redirectTo: string }>('/google/start', data),
  completeGoogleSignup: (data: { policyVersion: string; termsAccepted: boolean }) =>
    post<void>('/google/complete', data),
  logout: () => post<void>('/logout'),
  forgot: (email: string) => post<void>('/forgot-password', { email }),
  reset: (token: string, password: string) => post<void>('/reset-password', { token, password }),
}
