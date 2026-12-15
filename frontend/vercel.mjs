const backend = process.env.FLOWFORGE_BACKEND_ORIGIN?.trim()
const apiPaths = ['/api/:path*', '/oauth2/:path*', '/login/oauth2/:path*']
const pagePaths = [
  '/login', '/signup', '/forgot-password', '/reset-password', '/terms', '/privacy',
  '/dashboard', '/connections', '/workflows', '/workflows/:id/builder', '/executions', '/executions/:id',
]

function backendRewrites(value) {
  if (!value) return []
  const url = new URL(value)
  if (url.protocol !== 'https:' || url.username || url.password || url.pathname !== '/' || url.search || url.hash) {
    throw new Error('Set FLOWFORGE_BACKEND_ORIGIN to the public HTTPS API origin, with no path.')
  }
  return apiPaths.map(source => ({ source, destination: `${url.origin}${source}` }))
}

export const config = {
  framework: 'vite',
  rewrites: [...backendRewrites(backend), ...pagePaths.map(source => ({ source, destination: '/index.html' }))],
  headers: apiPaths.map(source => ({ source, headers: [{ key: 'Cache-Control', value: 'no-store' }] })),
}
