import { Link } from 'react-router-dom'
import { Wordmark } from './AuthLayout'

function Terms() {
  return <>
    <p>FlowForge AI is a portfolio demo for building and running automated workflows. Use sample data that you have permission to share.</p>
    <h2>Using the demo</h2>
    <ul>
      <li>Keep your account credentials private and run workflows only against services you are authorized to use.</li>
      <li>Send emails only to recipients who have agreed to receive them. Test workflows with addresses you control.</li>
      <li>Review AI-generated drafts and summaries before relying on them. Activating a workflow can send data to outside services.</li>
    </ul>
    <h2>Availability</h2>
    <p>The demo may be paused or reset. A scheduled run can start late if the service is temporarily unavailable. Keep a separate copy of anything you need to retain.</p>
    <p>See the <Link to="/privacy">Privacy Policy</Link> for what the demo stores and shares.</p>
  </>
}

function Privacy() {
  return <>
    <h2>Account and session</h2>
    <p>FlowForge stores your name, email address, and policy acceptance record. Email and password accounts store a password hash. Google sign-in, when enabled, also stores a Google account identifier for linked accounts. A session cookie keeps you signed in.</p>
    <h2>Workflows and run history</h2>
    <p>The app stores workflow drafts, versions, schedules, activity outcomes, and previews of step outputs. Workflows may also store email recipients and message text. Saved connection keys are encrypted in the database.</p>
    <p>When you connect Gmail, FlowForge stores the verified sender address and an encrypted authorization refresh token. This lets your workflows send messages when you are offline. FlowForge requests email identity and sending permissions to provide this connection.</p>
    <h2>Outside services</h2>
    <p>API Call sends requests to the service selected in the workflow. If a hosted AI provider is enabled, it receives the prompt or source output needed for the AI activity. If email delivery is enabled, the email provider receives the address and message needed to deliver it.</p>
    <p>Default workflow emails and password recovery messages may be sent from FlowForge's configured Gmail mailbox. Shared email delivery has account, recipient, and service-wide sending limits.</p>
    <p>For a connected Gmail account, FlowForge uses Google authorization data exclusively to identify the sender and deliver emails you configure. The requested permissions cover sender identity and outgoing mail. FlowForge's use of Google API data adheres to the <a href="https://developers.google.com/terms/api-services-user-data-policy">Google API Services User Data Policy</a>, including its Limited Use requirements.</p>
    <h2>Manage your data</h2>
    <p>Removing a workflow hides it from the workspace and stops new scheduled executions. Its saved versions and past run records are retained for execution history. Removing a saved connection deletes its stored key from the active database.</p>
    <p>Remove a Gmail connection from Connections to delete its stored refresh token and stop future steps from using it. You can also revoke FlowForge's Gmail access in your <a href="https://myaccount.google.com/connections">Google Account connections</a>.</p>
    <p>The portfolio demo retains account data and run history while the demo is available, until the operator resets the demo or completes a verified removal request. Contact the person who shared the demo to request account or history removal. Use sample data and keep personal details out of public GitHub issues.</p>
  </>
}

export function PolicyPage({ kind }: { kind: 'terms' | 'privacy' }) {
  const isTerms = kind === 'terms'

  return <main className="policy-page">
    <Wordmark />
    <h1>{isTerms ? 'Terms of Service' : 'Privacy Policy'}</h1>
    <p>FlowForge AI portfolio demo · Version demo-v1</p>
    {isTerms ? <Terms /> : <Privacy />}
    <p><Link to="/signup">Back to sign-up</Link></p>
  </main>
}
