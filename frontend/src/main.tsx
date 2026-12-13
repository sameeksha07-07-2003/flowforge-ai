import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter, Link, Navigate, Route, Routes } from 'react-router-dom'
import { CredentialsPage, PasswordRecoveryPage } from './auth/AuthPages'
import { Wordmark } from './auth/AuthLayout'
import { WorkspaceLayout } from './workspace/WorkspaceLayout'
import { DashboardHome } from './workspace/dashboard/DashboardHome'
import { ConnectionsPage } from './workspace/connections/ConnectionsPage'
import { MyWorkflows } from './workspace/MyWorkflows'
import { WorkflowBuilderPage } from './workspace/builder/WorkflowBuilderPage'
import { ExecutionHistory } from './workspace/executions/ExecutionHistory'
import { RunDetails } from './workspace/executions/RunDetails'
import './styles.css'
import './workspace/workspace.css'
import './workspace/executions/executions.css'

function PreviewPolicy({ kind }: { kind: 'Terms of Service' | 'Privacy Policy' }) {
  return <main className="policy-page">
    <Wordmark />
    <h1>{kind}</h1>
    <p>This is a local development preview. The published {kind.toLowerCase()} is set by the project owner before a hosted release.</p>
    <p><Link to="/signup">Back to sign-up</Link></p>
  </main>
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <BrowserRouter>
      <Routes>
        <Route path="/" element={<Navigate to="/login" replace />} />
        <Route path="/login" element={<CredentialsPage key="login" />} />
        <Route path="/signup" element={<CredentialsPage key="signup" signup />} />
        <Route path="/forgot-password" element={<PasswordRecoveryPage key="forgot" />} />
        <Route path="/reset-password" element={<PasswordRecoveryPage key="reset" reset />} />
        <Route element={<WorkspaceLayout />}>
          <Route path="/dashboard" element={<DashboardHome />} />
          <Route path="/connections" element={<ConnectionsPage />} />
          <Route path="/workflows" element={<MyWorkflows />} />
          <Route path="/workflows/:id/builder" element={<WorkflowBuilderPage />} />
          <Route path="/executions" element={<ExecutionHistory />} />
          <Route path="/executions/:id" element={<RunDetails />} />
        </Route>
        <Route path="/terms" element={<PreviewPolicy kind="Terms of Service" />} />
        <Route path="/privacy" element={<PreviewPolicy kind="Privacy Policy" />} />
        <Route path="*" element={<Navigate to="/login" replace />} />
      </Routes>
    </BrowserRouter>
  </StrictMode>,
)
