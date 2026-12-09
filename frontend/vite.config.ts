import { defineConfig, loadEnv } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '.', 'FLOWFORGE_')
  const backend = env.FLOWFORGE_BACKEND_ORIGIN || 'http://127.0.0.1:8080'
  const proxy = Object.fromEntries(['/api', '/oauth2', '/login/oauth2'].map((path) => [path, backend]))
  return {
    plugins: [react()],
    server: { host: 'localhost', port: 5173, strictPort: true, proxy },
    preview: { host: 'localhost', port: 5173, strictPort: true, proxy },
  }
})
