# FlowForge AI

Module 1 implements account access. The React frontend follows the approved Login and Sign-up mockups in [Documentation](Documentation). The Spring Boot core stores accounts, consent, and sessions in PostgreSQL.

Module 2 adds the protected workspace. Open **My Workflows** after signing in to create, search, filter, edit, and delete drafts. PostgreSQL stores the workflows and supplies the status counts for the signed-in account.

Module 3 adds the **Visual Workflow Builder**. Use **Open Builder** in My Workflows to add, configure, and connect steps. Save a draft to persist its steps and positions. Validation checks required configuration and graph structure. Activating a valid saved draft creates a new approved version. Later edits stay in the draft until the next activation.

In the builder, open **Version History** to browse and preview previously activated versions. Choose **Restore to draft**, then confirm to save that version’s activities, dependencies, layout, and trigger settings as the current draft. FlowForge checks the draft revision before replacing it and records the restored version in the audit history. The existing active workflow and its schedule keep running until you validate and activate the restored draft. Activation creates a new numbered version, while earlier executions retain their original approved definitions.

Module 4 adds **Executions**. Drag an activity’s green **Success** or red **Failure** handle to a downstream activity. Select an arrow and use **Remove connection** or press **Delete** to remove the connection. Select a card and use its trash button or press **Delete** to remove that activity and its connections. A published version can run on demand with **Run Now**, or on a daily or weekly schedule set in **Trigger Settings**. Execution History shows stored run statuses, and Run Details shows the approved graph, outputs, and attempts.

## Run locally on Windows

Use Node.js 24, a Java 21 or newer JDK, and a running PostgreSQL server. The backend targets Java 21 and includes a Maven Wrapper.

1. From the project root, copy `.env.example` to `.env` and set a local database password. Never commit `.env`.
2. Use one database setup:
   - **Docker Desktop:** Start Docker Desktop, then run `docker compose up -d postgres` from the project root.
   - **Existing PostgreSQL via pgAdmin:** Connect pgAdmin to your PostgreSQL server. Create an empty `flowforge` database owned by an application role. Set `POSTGRES_USER` and `POSTGRES_PASSWORD` in `.env` to that role’s credentials. Set `POSTGRES_PORT` if the server uses a different port, or set `FLOWFORGE_DB_URL` to a custom JDBC URL. Flyway creates the application tables at startup.
3. Start the backend in one PowerShell window:

   ```powershell
   Set-Location backend
   .\mvnw.cmd -pl core spring-boot:run
   ```

   In IntelliJ, open `backend`, set the Project SDK to your Java JDK, reload Maven, and run `FlowForgeApplication`. The backend reads the project-root `.env` when started from `backend` or `backend/core`.

4. Start the frontend in another PowerShell window:

   ```powershell
   Set-Location frontend
   npm.cmd ci
   npm.cmd run dev
   ```

Open [the local Login page](http://localhost:5173/login). Vite proxies the login APIs and Google callback to the backend, so the browser uses a single origin. The local configuration serves HTTP on loopback. Use HTTPS and secure cookies for hosted access.

If port 5173 is occupied, pick a free port with `npm.cmd run dev -- --port 5174`, set `FLOWFORGE_PUBLIC_ORIGIN=http://localhost:5174` in `.env`, and use the same port in the Google redirect URI if applicable. To change the backend port, set `FLOWFORGE_PORT` in `.env` and point `FLOWFORGE_BACKEND_ORIGIN` in the frontend terminal at the matching backend URL.

## Authentication configuration

| Setting | Behavior |
|---|---|
| Email and password | Sign-up stores full name, unique normalized email, an Argon2id password hash, and the accepted policy version and time. Log in, access the protected dashboard, and log out using a PostgreSQL-backed session. |
| Google sign-in | In an OpenID Connect web client, add `http://localhost:5173/login/oauth2/code/google` as the local redirect URI. Set `GOOGLE_CLIENT_ID` and `GOOGLE_CLIENT_SECRET`. Restart the backend. A new Google user accepts FlowForge’s policies before account creation. Starting from Login returns the user to a short consent screen after Google verifies their identity. An existing password account continues to use its existing sign-in method. Set the hosted HTTPS origin and register its corresponding redirect URI for deployment. |
| Password recovery | Configure a Resend sender using `RESEND_API_KEY` and `FLOWFORGE_RESET_FROM`, or select Gmail as described below. Reset links expire after 30 minutes, can be used once, and revoke current sessions after a successful reset. |
| Terms and Privacy | The default policy version is a local preview. Set the published HTTPS URLs in `FLOWFORGE_TERMS_URL` and `FLOWFORGE_PRIVACY_URL`, and set their revision in `FLOWFORGE_POLICY_VERSION` before hosting. |

When Google sign-in or the selected email provider is missing configuration, the corresponding control displays a configuration message. Use the provider dashboards for live credentials and keep them in the local environment or a hosted secret store.

The password login page prepares a CSRF token while the user enters credentials. The browser can request an account response with `includeAccount=true` on login and initialize the workspace immediately from that authenticated response. Clients that omit the field still receive HTTP 204. A direct workspace visit or refresh continues to verify the server session through `/api/auth/me`. The workflow list starts a short-lived, account-scoped builder request on hover or keyboard focus and reuses it on navigation. This avoids a redundant fetch while preserving the existing draft revision checks and ownership validation.

### Shared request limits

The API uses PostgreSQL to keep request budgets consistent across backend instances and restarts. Each window starts with the first request. An atomic update reserves one request, and the database clock determines when the window expires. Exceeded budgets return HTTP 429 with `Retry-After` in seconds. The frontend displays the waiting time and delays automatic execution polling. A database error while checking a budget produces HTTP 503 for the protected request, and an expiry index supports periodic cleanup. The rate-limit table stores hashed subject keys and counters.

| Requests | Scope | Limit |
|---|---|---|
| Login | IP and normalized email | 80 and 10 per 5 minutes |
| Sign-up, password recovery, password reset | IP | 15, 20, and 20 per 5 minutes |
| Recovery email | Normalized email | 3 per 15 minutes |
| Google start/complete and OAuth redirect/callback | IP | 30 and 60 per 5 minutes, respectively |
| CSRF token | IP when signed out, account when signed in | 120 per 5 minutes, 180 per minute |
| Workspace reads and ordinary writes | Account | 300 and 60 per minute |
| Workflow creation and AI draft generation | Account | 20 and 10 per hour |
| Manual run and resume | Account | 20 per minute combined |

Password recovery returns the same accepted response when its email budget is exhausted or the account is unknown. Workspace budgets use the ID from the authenticated session across all browsers and replicas. Scheduled workflows remain governed by the scheduler and run leases.

For direct requests, IP budgets use the transport peer address, with IPv6 grouped by /64. Trusted reverse proxies may set `X-Real-IP` after overwriting incoming values. The Docker deployment configures `FLOWFORGE_TRUSTED_CLIENT_PROXIES` for its private network and Caddy supplies this header. For other deployments, leave this setting empty to use the transport peer until you have verified the ingress addresses and its header-overwriting behavior. Users behind the same unconfigured hosted proxy may share its IP budget. Account-level budgets remain independent.

## Workflow execution

API Call activities send requests to configured public HTTPS hosts. JSONPlaceholder is available by default. Set `FLOWFORGE_HTTP_ALLOWED_HOSTS` to a comma-separated list to enable other hosts, then restart the backend. The runner records bounded response previews and retries transient GET and HEAD failures up to twice before taking a Failure branch.

Schedules launch the approved version while the backend is running. Activating a Manual version removes that workflow’s schedule. Each scheduled occurrence is claimed once, and an overlapping occurrence is recorded as skipped. A failure-handling branch can finish successfully while the run still shows the original step failure. Resume a failed GET or HEAD step from Run Details to keep prior successful steps and their results.

Use **Pause schedule** beside the active schedule in the Builder to stop future scheduled runs. **Run Now** is still available, and existing runs can finish. **Resume schedule** calculates the next future occurrence in the workflow’s time zone. Missed times are skipped. Activating another scheduled version preserves the pause.

After a worker stops, the runner can reclaim its expired 20-second lease and continue the same run using saved step results. It can retry interrupted GET, HEAD, Data Process, and Condition steps within the retry limit. If an email, AI request, or write API step stopped before its result was saved, the run shows **Needs Review**. Check the external service before repeating that operation.

Connect `API Call → AI Summary → Send Email` with green Success arrows. In each receiving activity, use **Source output** to select the directly connected activity whose saved output preview it should use. Connect a separate **Send Email** step to the API Call's red Failure arrow and enable **Include failure details** to send an alert if the API call fails.

- **AI Summary** sends the selected output preview and the optional summary instructions to the configured provider. OpenAI is the default. Set `OPENAI_API_KEY` for OpenAI. The default model is `gpt-5.4-mini` and can be overridden with `FLOWFORGE_OPENAI_MODEL`.
- To run **AI Summary** locally, start Ollama on the same computer as the backend and download the model with `ollama pull qwen2.5:1.5b`. Set `FLOWFORGE_AI_SUMMARY_PROVIDER=ollama` and restart FlowForge. The backend uses the Ollama Responses API on `127.0.0.1:11434`. Ollama 0.13.3 or newer supports this endpoint. `FLOWFORGE_OLLAMA_MODEL` defaults to `qwen2.5:1.5b` and can point to another downloaded local model. Local inference uses the computer's resources and requires no API key.
- **Send Email** supports Resend by default. Set `FLOWFORGE_WORKFLOW_EMAIL_FROM` to a sender verified in Resend and set `RESEND_API_KEY`. To use a separate key for workflow delivery, set `FLOWFORGE_WORKFLOW_RESEND_API_KEY`. The server can also use an authorized Gmail sender. Run Details records the provider's acceptance receipt. Inbox delivery is tracked by the email provider.
- Restart the backend after updating its environment. Builder validation reports missing provider configuration. Activate the saved draft after validation, then use **Run Now** to test it with a recipient you control.

Connect `API Call → Data Process → Condition` to filter and route a JSON response. Choose **Source output** on each step.

- **Data Process** keeps up to 20 fields and can rename each one. For example, map `/userId` to `authorId` and keep `/title` as `title`. Use `/items/0/id` for an array entry, `~1` for a slash in a field name, and `~0` for a tilde. To keep the whole output in a field, use `$` and give the field an output name. The source needs complete JSON, and the result is a JSON object with the selected values.
- **Condition** compares a field such as `/authorId` with a number, text, or Boolean value. Numbers also support greater-than and less-than comparisons. A valid result takes the matching **True** or **False** path. Missing fields and values of the wrong type fail the step. Run Details shows the saved result or error.
- To join both paths, connect them to the same step. It runs once after the selected predecessors meet their required outcomes. If the shared step needs source output, connect an earlier step whose output is available on both routes.

### Structured AI and conditional routing

AI Extract and AI Classify use the configured OpenAI, local Ollama, or Cloudflare Workers AI provider. They request JSON using a schema generated from the approved workflow version. Every result is checked on the backend before it is recorded as successful. Missing keys, unexpected fields, invalid data types, duplicate JSON keys, and category labels outside the configured list fail the activity and take its Failure route if one is connected. The original provider's invalid output is excluded from the saved result. Structured AI activities are executed individually and interrupted calls follow the existing Needs Review recovery behavior.

- **AI Extract** returns one JSON object with one to ten named fields. Choose Text, Number, or Boolean for each field and optionally describe it. The model returns `null` for unavailable information. The backend requires every configured key and validates the actual JSON data type. Use field names such as `post_id` and `amount`.
- **AI Classify** selects one of two to ten configured categories based on the source and their descriptions. The result has the form `{"label":"first"}`. The model selects the category and the backend enforces the configured label list.
- **Condition** can consume either structured result. The field selector shows the fields from AI Extract or `/label` from AI Classify, and class labels appear in the comparison dropdown. The True and False paths use the saved, validated JSON result. A `null` extraction value fails a typed comparison with a clear activity error.

To test the full flow, create `API Call → AI Extract → AI Classify → Condition` with Success connections. Use the following settings.

| Activity | Configuration |
|---|---|
| API Call | GET `https://jsonplaceholder.typicode.com/posts/1` |
| AI Extract | Source API Call, field `post_id` of type Number, description `Post ID` |
| AI Classify | Source AI Extract, categories `first` (post ID 1) and `other` (all other post IDs) |
| Condition | Source AI Classify, field `/label`, Text, Equals, `first` |

Connect activities to the True and False arrows, save and validate the draft, activate it, and run it. Run Details shows the extraction JSON, classification label, and selected branch. Structured AI consumes complete saved source output of at most 8,192 characters, and its structured output has the same size limit. It uses the existing provider configuration, including the default Cloudflare JSON Mode model or the local Ollama `/api/chat` endpoint.

## Dashboard

The **Dashboard** shows the past seven days of run counts, success rate, and average duration. Recent activity records version activation and restoration, schedule changes, connection creation, key rotation and deletion, and manual execution resume or cancellation. The underlying audit event and its state change commit in the same database transaction. Connection and execution identifiers are retained for investigation; credential values, activity output and provider request payloads are excluded from audit events.

## Create with AI

On **My Workflows**, choose **Create with AI** and describe the steps and branches you want. The configured AI provider proposes ordered activities with data-source references and earlier dependencies. FlowForge constructs the graph, adds Success connections from ordinary data sources, and requires explicit True or False dependencies for Condition branches. If a completed AI response fails graph validation, the backend requests one correction. A valid draft opens in the Builder with a Manual trigger. Review the URLs, recipients, extracted fields, categories, and conditions and fill in missing details. Use the normal validation and activation controls when you’re ready to run it.

## Saved connections

Set `FLOWFORGE_CONNECTIONS_ENCRYPTION_KEY` to one stable 32-byte Base64 key in the backend environment. Keep that value with your deployment secrets and database backups. On Windows, generate it locally with:

```powershell
$flowforgeConnectionBytes = New-Object byte[] 32
$flowforgeConnectionRng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$flowforgeConnectionRng.GetBytes($flowforgeConnectionBytes)
$flowforgeConnectionRng.Dispose()
[Convert]::ToBase64String($flowforgeConnectionBytes)
```

Restart the backend, open **Connections**, and save an API bearer token for an HTTPS origin in the configured host allowlist, a Resend key with a verified sender, or authorize a Gmail account using the setup below. Use **Test** to run a HEAD check on the saved API origin or send a test message to an inbox you control. Select the connection in an appropriate Builder step and activate the draft. Replacing a key or reconnecting the same Gmail address keeps the reference in approved workflows. Removing a connection makes steps that reference it fail with a configuration error until a replacement is selected. The Builder never stores the key in a version.

## Gmail delivery for the hosted demo

Gmail API can send workflow messages and password recovery emails from authorized Gmail mailboxes to recipients at different email providers, including Yahoo and Outlook. The HTTPS API works with Render's free web service.

### Gmail connections for individual users

1. Create a separate Google Cloud project for Gmail and [enable Gmail API](https://console.cloud.google.com/apis/library/gmail.googleapis.com). Configure the Google Auth Platform and create a Web application OAuth client. Add the scope `https://www.googleapis.com/auth/gmail.send` and the basic OpenID email identity scopes used to verify the connected sender.
2. Register the exact redirect URI `<FLOWFORGE_PUBLIC_ORIGIN>/api/connections/gmail/callback` in that client. For example, `http://localhost:5173/api/connections/gmail/callback` for the local Vite app or the same callback path on your hosted frontend origin.
3. Set `FLOWFORGE_GMAIL_CLIENT_ID`, `FLOWFORGE_GMAIL_CLIENT_SECRET` and `FLOWFORGE_CONNECTIONS_ENCRYPTION_KEY` in the backend environment. For a Testing project, add each Gmail account that will authorize a connection as a Google test user. External Testing refresh tokens for Gmail normally expire after seven days. Before general public use, complete [Google's sensitive-scope verification](https://developers.google.com/identity/protocols/oauth2/production-readiness/sensitive-scope-verification) and [brand verification](https://developers.google.com/identity/protocols/oauth2/production-readiness/brand-verification) with the public home page, privacy policy, and verified domain.
4. Sign in to FlowForge with any supported email account, open **Connections → Connect Gmail**, and choose the Gmail mailbox you are authorizing. Select the saved connection on a Send Email activity. The connection uses the verified sender address returned by Google and an encrypted refresh token scoped to the FlowForge account that authorized it. Scheduled runs can use the connection while that user is offline.
5. Use **Test** to send to an address you control. To renew authorization, connect the same Gmail address again. To disconnect, remove the connection from FlowForge and optionally revoke access in your Google Account settings.

Each user can authorize their own Gmail mailbox without entering a server sender refresh token or an operator ID. A FlowForge account using another email provider can connect a separate Gmail mailbox or use a saved Resend connection.

### Optional dedicated sender for password recovery and operator workflows

Use a dedicated mailbox here for FlowForge's password recovery messages and, optionally, operator workflows using server settings.

1. Create a separate Google Cloud project for the Gmail sending integration and [enable Gmail API](https://console.cloud.google.com/apis/library/gmail.googleapis.com). This keeps Gmail authorization independent of the existing Google sign-in client.
2. Use the Gmail OAuth client configured above, add the dedicated sender to test users for a development/test project, and register `https://developers.google.com/oauthplayground` as an additional redirect URI.
3. In the [OAuth 2.0 Playground](https://developers.google.com/oauthplayground/), select **Use your own OAuth credentials**, enter the new client ID and secret, select offline access and authorize just `https://www.googleapis.com/auth/gmail.send` as the dedicated sender. Exchange the authorization code and save the refresh token securely. An External app in Testing normally issues a refresh token that expires after seven days for this scope. Follow [Google's OAuth verification requirements](https://developers.google.com/identity/protocols/oauth2/production-readiness/sensitive-scope-verification) for ongoing production use.
4. In FlowForge, sign in as the operator whose workflows should be allowed to use the server mailbox. Open `/api/auth/me` at the same frontend origin and copy the account `id`. Configure the following backend environment values directly in Render, or in your private local/deployment env file.

   ```dotenv
   FLOWFORGE_GMAIL_CLIENT_ID=<Gmail OAuth client ID>
   FLOWFORGE_GMAIL_CLIENT_SECRET=<Gmail OAuth client secret>
   FLOWFORGE_GMAIL_REFRESH_TOKEN=<refresh token>
   FLOWFORGE_GMAIL_FROM=<authorized Gmail address>
   FLOWFORGE_WORKFLOW_EMAIL_PROVIDER=gmail
   FLOWFORGE_WORKFLOW_GMAIL_OWNER_IDS=<operator account UUID>
   FLOWFORGE_PASSWORD_RESET_EMAIL_PROVIDER=gmail
   ```

The two provider selections are independent and default to Resend. For password recovery alone, set the Gmail client credentials, dedicated refresh token, sender address, and `FLOWFORGE_PASSWORD_RESET_EMAIL_PROVIDER=gmail`. The Gmail owner list accepts comma-separated account UUIDs only for optional shared server workflow sending. User-connected Gmail and Resend connections operate independently of that list. Password recovery sends the fixed reset message to eligible password accounts regardless of recipient domain. All credentials remain on the backend. The server refreshes access tokens as needed, and interrupted or unconfirmed email sends are never automatically replayed.

After restarting the backend, use **Use server settings** on a Send Email step and test delivery to an inbox you control outside Gmail. Test password recovery with a registered email/password account and verify the 30-minute reset link works once.

## Verify

- In `frontend`, run `npm.cmd run build` to type-check and build the production UI.
- Run the backend integration tests against a **separate test database**, with `FLOWFORGE_TEST_DB_URL`, `FLOWFORGE_TEST_DB_USER`, and `FLOWFORGE_TEST_DB_PASSWORD` set. Use `.\mvnw.cmd test` from `backend`. The tests cover account access, draft versioning, ownership, scheduled and manual execution, both outcomes, retries, cancellation, and resumption. Tests simulate HTTP, AI, Resend, and Gmail responses.
- With provider credentials configured, verify live account creation/sign-in through Google and delivery of a reset message to a test inbox.

JaCoCo produces line and branch coverage in `backend/core/target/site/jacoco/index.html` during `verify`. The Maven security review uses the resolved runtime dependency tree and the public [OSV database](https://google.github.io/osv.dev/api/); the frontend review uses `npm audit`. Vulnerability scans are point-in-time checks. The public HTTP activity tests reject unapproved schemes, origins, ports, local and private IPs without making external requests.

### Demo data lifecycle and database recovery

This portfolio demo retains account and workflow records while it is available, until the operator resets the database or completes a verified removal request. Workflow deletion is a soft deletion; it prevents new executions and preserves prior run history. Saved connections are removed from the active database on deletion. Session and recovery-token expiry, request-budget cleanup and bounded activity output already limit temporary data. Run history has no automatic age-based purge. Use sample data and publish the operator contact with the demo.

For backups, use PostgreSQL client tools matching the database major version. Create a custom-format dump in an operator-controlled location and restore into a separate empty database. Verify table counts, version data, activity outputs and encrypted connection data before using a backup. Store any retained dump securely, keep the connection encryption key separately in the secret store, and delete disposable test dumps after verification. Never restore over a live database during a rehearsal.

For a verified account removal request, schedule maintenance and stop API, scheduler and workers before changing the database. Take an isolated backup, identify the account by its UUID, and remove only its data in a transaction. Delete dependent audit events, schedules, attempts, step results and runs (outbox rows cascade); clear the workflow active-version reference, then delete its versions, drafts, workflows, connections, sessions and account. Password-reset tokens cascade with account deletion. Expiring hashed rate-limit subjects are cleaned separately. The operator should verify that the intended account and its resources are gone while unrelated accounts remain, then resume services. Backup copies must also be handled according to the removal request. This is an operator procedure for a small demo.

### Performance and failure recovery

Each worker can drain up to 16 available runs per database poll. It releases and reacquires its fair lock between runs so a waiting RabbitMQ delivery can make progress. The poll interval still applies when the queue is empty or the batch ends. PostgreSQL lease checks and the one-live-run constraint continue to control execution ownership.

The opt-in `WorkflowPerformanceTest` submits 50 concurrent authenticated Run Now requests from five synthetic users. Each workflow executes API Call, Data Process, and Condition. The test uses an in-process HTTP activity fixture with a fixed 100 ms delay, real PostgreSQL transactions, and separate Spring application contexts for API and worker roles within the benchmark JVM. It checks all 150 activities completed successfully with one attempt each and reports HTTP admission latency, queue latency, total completion time, and throughput. These are local measurements with simulated external responses, on a Windows 11 laptop with an Intel Core i5-12450HX (8 cores, 12 logical processors) and 11.73 GiB RAM.

| Configuration | Total completion time | Runs/sec | p95 queue delay | p95 end-to-end latency | HTTP p95 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Database, one worker | 14.63 s | 3.42 | 12.77 s | 12.94 s | 259 ms |
| RabbitMQ, one worker | 10.49 s | 4.77 | 9.68 s | 9.88 s | 285 ms |
| RabbitMQ, two workers | 5.63 s | 8.88 | 5.02 s | 5.24 s | 191 ms |
| RabbitMQ, three workers | 3.46 s | 14.44 | 2.89 s | 3.07 s | 201 ms |
| RabbitMQ offline, database fallback | 13.42 s | 3.73 | 11.50 s | 11.67 s | 330 ms |

The two workers each claimed 25 runs. The three workers claimed 17, 16 and 17 runs. The benchmark JVM reported 4.27 seconds of process CPU time and 167.80 MiB sampled peak heap for one RabbitMQ worker, and 2.08 seconds and 176.41 MiB for three workers. These figures exclude the database and broker processes. A separate authenticated CRUD test ran 50 operations per endpoint and measured p95 latencies of 65.29 ms (create), 65.80 ms (read), 51.26 ms (update) and 32.77 ms (delete).

The test also terminated two dedicated child JVMs after their activities started. The survivor recovered the GET with two attempts and a successful result. The POST retained its single attempt and entered Needs Review. Both reached their final state in 20.66 seconds after termination, using normal lease expiry. While the RabbitMQ test container was stopped, all 50 runs completed through database claims and the relay recorded 43 dispatch retries. Results vary with hardware, database latency, provider response times and workload.

To reproduce the measurements on Windows, start Docker Desktop and create the disposable services:

```powershell
docker run -d --rm --name flowforge-perf-db -p 127.0.0.1:65320:5432 -e POSTGRES_DB=flowforge_ci -e POSTGRES_USER=flowforge_ci -e POSTGRES_PASSWORD=ci-test-only postgres:18
docker run -d --rm --name flowforge-perf-rabbit -p 127.0.0.1:65322:5672 -e RABBITMQ_DEFAULT_USER=flowforge_ci -e RABBITMQ_DEFAULT_PASS=ci-test-only rabbitmq:4.3-alpine
$env:FLOWFORGE_TEST_DB_URL='jdbc:postgresql://127.0.0.1:65320/flowforge_ci'
$env:FLOWFORGE_TEST_DB_USER='flowforge_ci'
$env:FLOWFORGE_TEST_DB_PASSWORD='ci-test-only'
$env:FLOWFORGE_TEST_RABBIT_PORT='65322'
$env:FLOWFORGE_RUN_PERFORMANCE_TESTS='true'
$env:FLOWFORGE_RUN_FAULT_TESTS='true'
Remove-Item Env:FLOWFORGE_TEST_BROKER_OFFLINE -ErrorAction SilentlyContinue
$env:JAVA_TOOL_OPTIONS='-Duser.timezone=UTC'
Set-Location backend
.\mvnw.cmd -pl core -am '-Dtest=WorkflowPerformanceTest' test
```

To test the broker outage, stop the disposable broker and explicitly run the offline scenario:

```powershell
docker stop flowforge-perf-rabbit
$env:FLOWFORGE_TEST_BROKER_OFFLINE='true'
.\mvnw.cmd -pl core -am '-Dtest=WorkflowPerformanceTest#brokerOfflineFallsBackToDatabase' test
docker stop flowforge-perf-db
Remove-Item Env:FLOWFORGE_RUN_PERFORMANCE_TESTS,Env:FLOWFORGE_RUN_FAULT_TESTS,Env:FLOWFORGE_TEST_BROKER_OFFLINE -ErrorAction SilentlyContinue
```

Read the `FLOWFORGE_BENCHMARK` and `FLOWFORGE_FAULT` lines in the test output. The performance and process-failure scenarios are opt-in so routine CI avoids machine-dependent timing assertions. The ordinary integration suite also checks that simultaneous triggers of one workflow share one live run and that each database poll drains a bounded batch.

## GitHub Actions and release downloads

**FlowForge CI and Delivery** runs on pull requests into `main`, pushes to `main`, and pushes of version tags such as `v0.1.0`. The workflow starts a fresh PostgreSQL database, checks that the database-backed tests actually ran, builds the backend JAR, and type-checks and builds the frontend. It then starts a disposable Docker stack and checks the health endpoint and Dashboard route through Caddy. CI requires no live provider keys.

Open the pull request's **Checks** tab or the repository's **Actions** tab to see the result and logs. For a version tag, a passing run also provides a `flowforge-<tag>` download under **Artifacts**. It contains `backend/flowforge-core.jar` and the static frontend in `frontend/`. The download is ready for a separate deployment step. To host it, run the JAR with Java 21 and a configured PostgreSQL database, and serve the frontend with single-page app routing and the same-origin backend routes shown in `frontend/vite.config.ts`.

## Run the deployment locally with Docker

1. Start Docker Desktop, then copy the sample deployment settings and start the stack from the repo root.

   ```powershell
   Copy-Item deploy.env.example .env.deploy
   docker compose --env-file .env.deploy -f compose.deploy.yaml up -d --build
   ```

2. Open [FlowForge](http://localhost:8088/login). Check [application health](http://localhost:8088/api/health) for `UP`. The deployment has its own PostgreSQL volume. You can sign up with a new test account and demo the API Call, Data Process, and Condition steps. Set any live provider credentials in `.env.deploy` if you want to test AI Summary or Send Email.
3. Stop the demo with `docker compose --env-file .env.deploy -f compose.deploy.yaml down`. This keeps the deployment database volume for the next start.

To use Ollama for **AI Summary**, **AI Extract**, **AI Classify**, and **Create with AI** on the Docker host, set `FLOWFORGE_AI_SUMMARY_PROVIDER=ollama` in `.env.deploy`. Start the optional Ollama container and download the model once. Use the same model name for the pull and `FLOWFORGE_OLLAMA_MODEL`.

```sh
docker compose --env-file .env.deploy -f compose.deploy.yaml --profile ollama up -d --build
docker compose --env-file .env.deploy -f compose.deploy.yaml --profile ollama exec ollama ollama pull qwen2.5:1.5b
```

The model is kept in a Docker volume, and the Ollama API is available only on the Docker network. This uses the host's CPU and memory and requires no OpenAI key. Include `--profile ollama` when stopping or starting this stack.

Within a run, up to three ready read-only API calls, Data Process steps, or Conditions can execute at the same time. A step with multiple incoming connections waits for the upstream steps to finish and then checks their required outcomes. AI calls, email, and API writes execute individually. Run Details show a separate attempt history for each step, including any retries.

For independent API, scheduler, and worker processes, set `FLOWFORGE_WORKFLOW_JOBS_ENABLED=false` on the web backend by adding it to `.env.deploy`. The scheduler setting inherits the jobs setting unless `FLOWFORGE_WORKFLOW_SCHEDULER_ENABLED` is explicitly configured. Set `FLOWFORGE_WORKFLOW_RABBIT_ENABLED=true`, `FLOWFORGE_WORKFLOW_RUN_POLL_MS=5000`, and choose a new `RABBITMQ_PASSWORD`. Start the `worker` profile with two worker replicas. Add `--profile ollama` to these commands if you use Ollama.

```sh
docker compose --env-file .env.deploy -f compose.deploy.yaml --profile worker up -d --build --scale worker=2
docker compose --env-file .env.deploy -f compose.deploy.yaml --profile worker ps
```

The `core` service handles API requests. The `scheduler` service claims due schedules, and `worker` replicas claim and execute runs. PostgreSQL holds the run, step results, retry times, and worker lease. Each worker claims independently with a database lock, and the application keeps one active run per workflow.

When RabbitMQ is enabled, the run transaction also inserts a row in `workflow_dispatch_outbox`. A relay periodically claims pending notifications, publishes a persistent message containing the run ID, and waits for a broker confirmation. Unconfirmed or returned messages stay in the outbox for retry with capped backoff. An expired relay lease lets another publisher reclaim a notification. Workers still claim through PostgreSQL, so duplicate messages cannot cause two simultaneous claims for one run. Database polling also starts pending runs during a broker outage. Once a run advances, any remaining notification for its earlier queued state can be retired.

### RabbitMQ delivery and dead letters

The RabbitMQ configuration uses version 4.3 or newer. New notifications go to the durable `flowforge.workflow.ready.v2` quorum queue. Each notification contains the run UUID in the body and the outbox UUID in its message ID. The worker validates both values, claims only that queued run in PostgreSQL, and manually acknowledges the delivery after processing. Duplicate notifications for completed or already claimed runs are acknowledged without repeating their activities. Database polling continues to handle activity retries, expired worker leases, and runs whose notifications were missed.

Malformed messages are rejected immediately. Consumer errors return the notification to RabbitMQ for up to three delayed redeliveries, with delays of one, two, and three seconds. The broker forwards exhausted, rejected, and expired notifications through the `flowforge.workflow.dlx` exchange into the durable `flowforge.workflow.dead` queue. It confirms the transfer before removing the dead letter from the ready queue. Recovery of an interrupted transfer can produce duplicate dead letters with the same message ID. The ready queue rejects new publishes when its configured capacity is reached, so the outbox can retry. The dead-letter queue retains messages for up to seven days, subject to its 10,000-message and 16 MiB capacity limits.

Operators can inspect the broker queues with the following command in the Docker deployment. The dead-letter messages carry the original notification ID, its run ID for valid notifications, and RabbitMQ's death reason and delivery history. Use the run ID to inspect the corresponding workflow execution and its saved activity results. The existing resume action controls recovery of failed activities.

```sh
docker compose --env-file .env.deploy -f compose.deploy.yaml --profile worker exec rabbitmq rabbitmqctl list_queues name type messages_ready messages_unacknowledged arguments
```

During an upgrade, the previous `flowforge.workflow.ready` classic queue can expire its remaining notifications while workers recover pending runs from PostgreSQL. The new queue name allows both versions to coexist during a rolling deployment. A single-node Docker broker provides persistent queues, while quorum replication across broker nodes requires a multi-node cluster.

The API and scheduler can both publish outbox notifications. Worker replicas disable this publisher in Compose. `FLOWFORGE_WORKFLOW_OUTBOX_PUBLISHER_ENABLED` controls the relay and `FLOWFORGE_WORKFLOW_OUTBOX_POLL_MS` defaults to 250 milliseconds. The scheduler's polling interval is `FLOWFORGE_WORKFLOW_POLL_MS`. A deployment with RabbitMQ disabled uses the ordinary database polling path.

### Monitor a distributed deployment

FlowForge writes structured JSON logs to stdout. API responses carry an `X-Request-Id` header generated by the server. Search logs by that ID to investigate a request, or by run ID to find worker and dispatch events. OpenTelemetry creates a trace for each sampled request or scheduled run. A run stores its W3C trace context in PostgreSQL, so dispatch, worker recovery, retries, and parallel activities can create spans for the same trace even when the worker receives no RabbitMQ notification. A user-initiated resume starts a new trace for the same run ID.

To run the monitoring stack on your computer, use the deployment configuration from the previous section with the additional Compose file:

```sh
docker compose --env-file .env.deploy -f compose.deploy.yaml -f compose.observability.yaml --profile worker up -d --build --scale worker=2
```

Open the following local tools:

- [Prometheus targets](http://localhost:9090/targets) shows each API, scheduler, and worker replica being scraped.
- [Prometheus query editor](http://localhost:9090/query) displays live and historical metrics.
- [Jaeger](http://localhost:16686) displays sampled traces. Select `flowforge-api`, `flowforge-scheduler`, or `flowforge-worker` and choose Find Traces. Search for the tag `flowforge.run.id=<run UUID>` to investigate a particular workflow.

Example Prometheus queries:

| Question | PromQL |
| --- | --- |
| How many run state changes occurred in the last five minutes? | `sum by (status) (increase(flowforge_workflow_transitions_total[5m]))` |
| What is the 95th percentile activity duration in seconds? | `histogram_quantile(0.95, sum by (le, type) (rate(flowforge_workflow_activity_seconds_bucket[5m])))` |
| What is the 95th percentile initial wait before a worker claims a run? | `histogram_quantile(0.95, sum by (le, source) (rate(flowforge_workflow_queue_wait_seconds_bucket[5m])))` |
| How many run claims came from an interrupted worker? | `sum(increase(flowforge_workflow_claims_total{previous_status="RUNNING"}[5m]))` |
| How often did dispatch need a retry? | `sum(increase(flowforge_workflow_dispatch_seconds_count{outcome="RETRY"}[5m]))` |
| How many runs are queued or waiting for a retry? | `max by (status) (flowforge_workflow_queue_depth)` |
| How many dispatch notifications are pending? | `max(flowforge_workflow_outbox_depth)` |

Activity timers count completed attempts, including failed and retryable attempts. Run transition counters count each committed state change, including resumed runs. The queue wait histogram measures the first committed claim of a run and distinguishes database and RabbitMQ claim sources. Queue and outbox gauges report the shared database state across replicas, so use `max` to avoid counting the same rows multiple times. Standard Spring metrics also include HTTP latency, HTTP status codes, JVM memory, and database connection pool usage. Trace and request identifiers are log and trace data, and do not become metric labels.

The monitoring configuration exposes Actuator health and Prometheus on port 8081 inside the Docker network. Prometheus and Jaeger dashboards publish only to the host's loopback address. On the ordinary deployment, management HTTP endpoints and trace export are disabled by default. You can opt in to a separate private management port with `FLOWFORGE_MANAGEMENT_PORT=8081`; its default bind address is `127.0.0.1`. Use `FLOWFORGE_TRACE_EXPORT_ENABLED=true` with an internal OTLP HTTP endpoint configured in `FLOWFORGE_TRACE_OTLP_ENDPOINT` to send sampled traces to an approved collector. The default sample rate is 10%; the local monitoring overlay samples all traces for revision and testing. Prometheus retains up to one day of metrics subject to its storage limit, and the local Jaeger instance stores traces in memory.

FlowForge's request and activity instrumentation records status, duration, route templates, and identifiers. The custom fields omit query strings, activity payloads, and credentials, and tracing baggage is disabled. Stop the monitoring deployment with the same Compose files:

```sh
docker compose --env-file .env.deploy -f compose.deploy.yaml -f compose.observability.yaml --profile worker down
```

For a public Linux host with Docker Compose, point your domain at the server and allow inbound TCP ports 80 and 443. In `.env.deploy`, set `FLOWFORGE_SITE_ADDRESS` to the domain, `FLOWFORGE_PUBLIC_ORIGIN` to its HTTPS URL, and `FLOWFORGE_SECURE_COOKIES=true`. Set `FLOWFORGE_DEPLOY_BIND=0.0.0.0`, `FLOWFORGE_DEPLOY_HTTP_PORT=80`, and `FLOWFORGE_DEPLOY_HTTPS_PORT=443`. Use a new database password and set the published policy URLs and version. Run the same Compose start command from the tested checkout. If you enable Google sign-in, register the matching hosted callback URI from the authentication section. Caddy serves the frontend and HTTPS, and PostgreSQL stays on the Docker network.

## Deploy a public cloud demo

1. Deploy the React app on [Vercel](https://vercel.com/docs/frameworks/frontend/vite) using `frontend` as the root directory and the Vite preset. Use the same Git branch for the frontend and backend. In the deployed frontend, review and open `/terms` and `/privacy`. Use the published text and version that the demo operator has approved.
2. Create a separate [Neon](https://neon.com/docs/get-started/connect-neon) database for the demo. Copy the direct connection details and keep them in the hosting dashboard. The app creates its tables at startup.
3. In Render, create a [Blueprint](https://render.com/docs/infrastructure-as-code) from `render.yaml`. It provisions one Free Docker web service. Enter `FLOWFORGE_DB_URL` as `jdbc:postgresql://NEON_HOST/DATABASE?sslmode=require&channelBinding=require` and fill in `POSTGRES_USER` and `POSTGRES_PASSWORD` separately. Use the frontend's HTTPS origin without a trailing slash as `FLOWFORGE_PUBLIC_ORIGIN`. Set `FLOWFORGE_TERMS_URL` and `FLOWFORGE_PRIVACY_URL` to that origin with `/terms` and `/privacy` appended. Open `/api/health` on the Render URL and look for `UP`.
4. In Vercel, set `FLOWFORGE_BACKEND_ORIGIN` to the public Render URL and redeploy. `frontend/vercel.mjs` forwards API and sign-in requests to Render, and direct page links open the React app. Verify `/api/health` through the Vercel URL, then sign up with a fresh demo account and use **Run Now** in a workflow.

To enable hosted AI Summary, AI Extract, AI Classify, and Create with AI, add `FLOWFORGE_AI_SUMMARY_PROVIDER=cloudflare`, `FLOWFORGE_CLOUDFLARE_ACCOUNT_ID`, and a scoped `FLOWFORGE_CLOUDFLARE_AI_TOKEN` in Render. Create the token in the [Workers AI dashboard](https://developers.cloudflare.com/workers-ai/get-started/rest-api/). The default model is `@cf/meta/llama-3.3-70b-instruct-fp8-fast`, which supports JSON Mode. Keep the account on Workers Free to stay within its free inference allowance.

For hosted RabbitMQ, choose a broker that supports RabbitMQ 4.3 or newer and quorum queues, for example a compatible [CloudAMQP plan](https://www.cloudamqp.com/plans/). Save its `amqps://` URL as `SPRING_RABBITMQ_ADDRESSES` in Render and set `FLOWFORGE_WORKFLOW_RABBIT_ENABLED=true`. The worker runs in the same Render service. When Render sleeps, scheduled runs wait until the service wakes. Use the Docker deployment on an always-running host for a separate worker and schedules that must run on time.

To test email in the shared demo, add a saved Resend connection from the FlowForge Connections page only to your demo account. For Resend's test sender, use the email address associated with your Resend account as the recipient.
