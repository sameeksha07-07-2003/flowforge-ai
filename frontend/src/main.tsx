import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter, Navigate, Route, Routes } from 'react-router-dom'
import { CredentialsPage, PasswordRecoveryPage } from './auth/AuthPages'
import { PolicyPage } from './auth/PolicyPage'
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
        <Route path="/terms" element={<PolicyPage kind="terms" />} />
        <Route path="/privacy" element={<PolicyPage kind="privacy" />} />
        <Route path="*" element={<Navigate to="/login" replace />} />
      </Routes>
    </BrowserRouter>
  </StrictMode>,
)
