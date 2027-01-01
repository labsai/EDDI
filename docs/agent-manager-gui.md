# Agent Manager Dashboard

The EDDI Manager is the admin web UI for building, testing, deploying and operating EDDI agents. It is a React single-page application whose source lives in [`ui/manager`](https://github.com/labsai/EDDI/tree/main/ui/manager) of the EDDI repository; the Maven build compiles it into the EDDI jar, so every EDDI container image serves it with no separate deployment.

This page is a tour of what ships today: where each screen is, what it does, and which guide covers the feature behind it.

## Reaching the UIs

One EDDI instance serves every UI from its own port (7070 by default):

| URL | What it is |
| --- | --- |
| `http://localhost:7070/` | Sends a first-time visitor to the `/welcome` chooser. The choice made there (Manager or Workforce) is remembered in the browser, and later visits to `/` go straight to it |
| `/welcome` | The chooser between the Manager and the Workforce workspace |
| `/manage` | The Manager — everything on the rest of this page |
| `/workforce` | The Workforce workspace: a separate, simpler shell for running teams of agents (group conversations) |
| `/chat` | The standalone Chat UI for end users |
| `/q/swagger-ui` | The REST API explorer, linked from the Manager's Help menu |

The Manager talks to the backend that served it; there is nothing to configure in the browser. A sidebar switch moves between the Manager and Workforce shells.

### Frontend development

For work on the Manager itself, run the Vite dev server instead of rebuilding the jar:

```bash
cd ui
npm ci            # once: ui/ is an npm workspace, one lockfile for the Manager and the Chat UI
cd manager
npm run dev
```

It listens on port 3000 (override with the `PORT` environment variable) and proxies the API paths to an EDDI backend on `http://localhost:7070` (override with `EDDI_BACKEND_URL`). If no backend answers at startup, the dev build falls back to an in-browser mock API (MSW), so the UI can be explored without a running EDDI. See [`ui/manager/AGENTS.md`](https://github.com/labsai/EDDI/blob/main/ui/manager/AGENTS.md) for the full contributor guide.

## Sign-in and roles

When OIDC is enabled on the backend (`QUARKUS_OIDC_TENANT_ENABLED=true`), the backend tells the Manager to sign in through Keycloak (`keycloak-js`, client `eddi-frontend`); the access token is refreshed before it expires. With authentication off, the Manager is open to anyone who can reach it. See [Security](security.md) for the Keycloak setup.

The **backend** decides what each request may do; the Manager only stops offering what it would refuse, from one permission map (`ui/packages/app-kit/src/lib/roles.ts`, derived from the `@RolesAllowed` on the REST interfaces). When your token carries EDDI roles, the sidebar and the command palette hide the screens your roles cannot use, **typing the address of one shows a "not available for your role" page** that names your role and the role it needs, and buttons for actions only an administrator may take (for example creating or deleting a connection, or the agent setup wizard) are hidden or disabled. Logs, Cluster, Audit trail, Secrets, Quotas, Unused resources, Privacy and Branding need `eddi-admin` (the cluster console also admits `eddi-viewer`); the dashboard, agents, agent teams, workflows, resources, channels, intent routing, schedules, variables, Workspaces, Model prices, Connections, Feedback and Alerts need `eddi-admin` or `eddi-editor`; Approvals admits admin, editor, approver and user; User data needs `eddi-admin` or `eddi-user`; Updates needs `eddi-admin`, `eddi-editor`, `eddi-user` or `eddi-viewer`, so an account holding `eddi-approver` alone does not see it. The guided agent setup needs `eddi-admin`: an editor sees the option disabled with the reason and creates the agent with Quick Create. The agent team wizard and the Workforce team wizard call the same admin-only endpoint for every member they create, so for an editor their "create new" option is disabled and members must be existing agents. An `eddi-user` is deliberately not offered Test chat or the Platform Operator in the Manager (both need the agent list, which is admin and editor only); Workforce is their chat. With authentication off, or when the token holds no EDDI role at all (roles mapped from another claim), every entry is shown and nothing is gated. The roles that matter most here:

| Role | Typical use in the Manager |
| --- | --- |
| `eddi-admin` | Everything, and required for the admin screens: secrets vault, connections, tenant quotas, GDPR, logs, audit trail, cluster, unused-resource cleanup, and the agent setup wizard / Platform Operator activation (both call the admin-only `/administration/agents/setup` endpoints) |
| `eddi-editor` | Authoring agents, workflows and resources, picking stored API keys by name; global variables, schedules, import/export |
| `eddi-approver` | Deciding human-in-the-loop approvals across all conversations |
| `eddi-user` | Talking to agents and handling their own conversations and approvals |
| `eddi-viewer` | One screen of its own in the Manager: the Cluster screen (the cluster console, read-only), which is where a viewer lands. Realm accounts also hold `eddi-user`, so a viewer additionally gets what a user gets (Approvals, User data, Workforce). The role is accepted by the MCP read tools and by only a few REST endpoints — among them its own conversations (read, rename, pin and delete, owner-checked) and the cluster status; the complete list is in [Security → Role Tiers](security.md#role-tiers) — not by the configuration stores, so every other screen shows a "not available for your role" page |

There is no role hierarchy on the REST API: `eddi-admin` does not imply the others. See [Security](security.md) for the role model.

## Page layout

- **Sidebar** — grouped into Home, Build, Connect, Monitor, Access & data and System; sections collapse (System starts collapsed), and the whole sidebar collapses to icons. Pages that belong together share one entry and appear as tabs above the page, for example Workflows and Resources under *Building blocks*. The Help menu at the bottom restarts the guided tours and links to the documentation site and the OpenAPI explorer.
- **Top bar** — platform health indicator, workspace notifications, the Platform Operator drawer, language and theme (light, dark, system) switchers, and the user menu (with **Linked accounts** and logout when signed in).
- **Command palette** — `Ctrl+K` / `Cmd+K` searches pages (by their former names too) and agents, and offers quick actions such as creating an agent or opening chat.
- **Languages** — English, German, French, Spanish, Arabic (right-to-left), Chinese, Thai, Japanese, Korean, Portuguese and Hindi.

## Home

### Dashboard (`/manage`)

Platform health at a glance (backend, cluster connection, vault status), recent conversations, quick actions, and a discovery card for the Platform Operator until it is activated.

### Platform Operator (`/manage/operator`)

The Platform Operator is an assistant that inspects and operates **this** EDDI deployment through EDDI's own REST API. It is off by default; an admin activates it. Once active it is also available from the top bar drawer on every Manager screen.

**What it is.** A real EDDI agent, created through the API-agent setup (`setup-api`) from EDDI's OpenAPI spec. It appears in the Agents list with an *Operator* badge; editing or deleting it there breaks the operator screen. Its settings are stored as one JSON value in the `platform.operator` global variable.

**What it can do.** Its tools are an explicit allow-list of endpoints, defined in [`ui/manager/src/lib/operator/tool-scopes.ts`](https://github.com/labsai/EDDI/blob/main/ui/manager/src/lib/operator/tool-scopes.ts). An endpoint that is not on the list produces no tool at all. Two scopes are offered at activation:

- **Read-only** — inspect agents, workflows, groups and their extension configs; conversations and their status; deployment status; coordinator status; logs; quotas; schedules; knowledge bases and their ingestion status; the audit trail of an agent; and EDDI's bundled documentation.
- **Read & write** (the default) — additionally: create agents (standard or OpenAPI-backed), create groups, create and update workflows and workflow extensions (LLM, rules, output, property setter, dictionary, API calls, MCP calls), repoint one workflow step of an agent, deploy and undeploy, edit a descriptor's name and description, disable a runaway schedule, and start test conversations with other agents or groups.

**What it cannot do.** It has no `DELETE` endpoint of any kind, cannot replace a whole agent or group document (both carry their own approval gate), cannot create, enable or fire schedules, cannot read or write secrets, and cannot resume, undo or end conversations — including approving its own paused requests.

**How writes are controlled.** Every POST, PUT, PATCH and DELETE the operator makes pauses for human approval and waits indefinitely; reads run without a pause. The Manager shows the redacted request (and, for an update, a diff against the stored version) before you approve. The Manager's approval screens also refuse, rather than merely warn about, some requests outright: an LLM config that sets its own `toolApprovals` (that would replace the gate reviewing it), any change to the operator's own agent, and the operator test-driving itself. These refusals are made by the Manager, not by the backend: a decision submitted through another approval surface — `POST /agents/{conversationId}/resume`, the MCP `resume_conversation` tool, or Slack — is not checked against them, so decide the operator's pending requests in the Manager. Requests that grant further capability (for example an agent created with no approval gate, or a credential written in place of a `${vault:...}` reference) are flagged above the request. Approvals are covered in [Human-in-the-Loop](hitl.md).

**Activating it.** On the operator page, choose the model (provider, model, API key or vault reference, optional base URL), the environment the operator agent runs in, the capability scope, and how its tool calls authenticate:

- **Your identity** (`caller-identity`) — tool calls run as the signed-in user, with that user's permissions and audit trail. Required when authentication is enabled; *No credentials* is blocked in that case.
- **No credentials** — only for deployments with authentication off.

The **platform base URL** is the address EDDI can reach *itself* at, because the tools are called from inside the server, not from your browser. It is prefilled from `GET /administration/operator/self-url` (the `eddi.self.base-url` property, else loopback on the HTTP port); override it when EDDI must be addressed by a service name or through a proxy. You can review and edit the operator's instructions; a safety preamble that tells it to treat tool output as untrusted data is always prepended and is not editable. The instructions are sent as literal text: curly braces in them (`{properties.x}`, `{input}`, a metric label) reach the model as typed and are not template expressions. The exception is the screen context: the Manager's own screen-context block, and the `{context.<key>}` and `{#if context.<key>}` expressions for the keys that block reads (`screen`, `agentId`, `resourceId`, `conversationId` and the rest), are filled in per turn wherever they appear, so instructions customized before an upgrade keep their context. Any other `{context.…}` is literal.

Activation checks that the deployment exposes every allow-listed endpoint, builds and deploys the agent, reads the approval gate back from the stored document, and — for read & write — runs a harmless test write in the background to prove that writes really pause. **Reconfigure** replaces the agent with a new one; **Deactivate** undeploys it and keeps the configuration; **Delete operator** removes it and its resources. When a newer Manager ships a changed prompt or allow-list, the operator page shows an upgrade banner and the backend logs a warning at startup.

**Which agent the Manager talks to.** The `platform.operator` variable names the operator's agent. While authorization is on, only `eddi-admin` can write or delete a `platform.*` variable ([global variables](global-variables.md)). A value may still be older than that rule or name the wrong agent, so the Manager does not take the id on trust: before it opens the chat, the history or the restore of a past conversation, it checks that the agent's descriptor carries the `[eddi-platform-operator]` marker and that the approval gate verifies on every stored version of the agent. An agent that fails either check, or one whose checks could not be completed, gets an *operator could not be verified* panel instead of a chat (with *Check again*). The Manager then does nothing *to* that agent either: the status panel offers only *Reconfigure*, which provisions a new operator and leaves the registered agent exactly as it is, and *Unregister*, which drops the saved configuration without deploying, undeploying or deleting the agent; a paused one is not redeployed, and no upgrade is offered. The marker is read at the agent's current version, the one a new conversation is served by, not at the version the configuration records. The marker can be written by anyone who can edit the agent's descriptor, so this is a tripwire, not a signature, and the check does not notice a new version of the operator agent with other instructions. The server decides who may save one: an operator that works with *Your identity* is saved only by the roles in `eddi.caller-identity.author-roles`, which is `eddi-admin` unless you widen it, so do not add `eddi-editor` there if editors must not change the operator. The marker also decides which agents are listed as *unregistered operators*, so an editor can put an agent of their own on that list. **Review and adopt** therefore shows what would be stored before anything is: check the model endpoint above all, because every message and everything the operator reads is sent there. While authorization is on, an agent that an administrator did not save cannot be adopted; activate a new operator instead. Adopting does not take over the agent's instructions: the default text is recorded, and the agent keeps running its own until you upgrade or reconfigure it. After an adoption *Reconfigure* says that the settings came from the agent, and it does not preselect *Your identity*; nor does it for any stored configuration without credentials. The status panel, the *Upgrade* confirmation and the *Reconfigure* form show the model endpoint and the name of the model key for every provider, and say so when the provider does not normally need an endpoint. The stored instructions are not taken on trust either: **Upgrade** (when you keep the current text) and **Reconfigure** install the saved instruction text on a new agent, so the Manager asks you to confirm that you have read it first. *Upgrade* marks what differs from the default; *Reconfigure* shows the whole text, with a note when it differs and a button that resets it to the default.

The operator can be asked to create a first agent from a description, as an alternative to the wizard below. See [Workspaces](workspaces.md#the-platform-operator) for how it behaves when workspaces are enforced.

## Build

### Agents (`/manage/agents`)

Search, sort and switch between card and table views. From here you can:

- **Create** — either a blank agent or the **Agent Setup Wizard** (`/manage/agents/wizard`). The wizard builds a complete, working agent in one step: a *Standard Agent* (an LLM with a system prompt, optional tools and quick replies) or an *API Agent* generated from an OpenAPI/Swagger spec. Pick provider and model, then *Create Only* or *Create & Deploy*.
- **Import** an agent from a ZIP and **export** one to a ZIP — see [Import/Export an Agent](import-export-an-agent.md).
- **Duplicate**, **delete**, and **share** an agent (sharing applies when [workspaces](workspaces.md) are enforced).

### Capabilities (`/manage/capabilities`)

The second tab of Agents: find agents by the skills they declare, with a highest-confidence or all-matches strategy. See [Capability Matching](capability-match-guide.md).

### Agent detail (`/manage/agentview/:id`)

One agent's configuration: its workflows (add, remove, update to the latest version), version picker, deploy and undeploy per environment (`production` and `test`, with options to end active conversations or undeploy earlier versions), and a chat button for any environment it is live in.

The settings are on seven tabs, and each tab has its own address (`?tab=…`):

| Tab | What it holds |
| --- | --- |
| **Overview** | The prompt, model and tools at a glance with a link to edit them, the environments, and the workflows |
| **Behavior** | How the agent takes its turns, self-continuation, and its limits |
| **Memory** | What the agent remembers about its users, the rules for writing it, and checkpoints |
| **Safety & approvals** | Human approval, approval oversight, and identity & signing |
| **Publishing** | How people and other agents find it: the catalog, its appearance, A2A, capabilities and channels |
| **Quality** | Feedback ratings, health, conversation review and golden conversations |
| **Advanced** | Rarely needed settings and the raw configuration |

The page opens at the agent's current version and shows nothing until it knows which version that is; if the version list cannot be read it shows an error with *Retry*, never an older version in its place. Shared with you at `VIEW`, the page is read-only: the sections still open, but there is no Save, no deploy or undeploy and no change to the workflow list, while Duplicate, Export and Chat stay available. See [Deployment Management](deployment-management-of-agents.md), [Human-in-the-Loop](hitl.md), [User Memory](user-memory.md) and [A2A Protocol](a2a-protocol.md).

### Agent Studio (`/manage/studio/:agentId`)

A full-screen workspace for one agent: the pipeline drawn as a sequence of stages, an inline editor for the stage you click, and a chat panel with debugging next to it — so you can edit a step and test it without leaving the page.

### Agent teams (`/manage/groups`)

Agents that work together on a question. The API and the configuration files call a team a *group*.

- **Team list** — search, create and delete teams.
- **New agent team** (`/manage/groups/wizard`) — start from a template or from scratch, pick a discussion style, and fill each seat with an existing agent, a newly created one, or a nested team. A new agent takes any provider except Google Vertex AI (which needs a project and location: create the agent with another provider and switch it in the LLM editor), and the endpoint is asked for only where it matters. Azure OpenAI and self-hosted OpenAI-compatible servers require a URL (a self-hosted server also requires a model and takes an optional key), Ollama shows an optional one, providers with several endpoints show a region picker, and the other providers keep a custom URL behind **Use a custom endpoint**. Jlama, Bedrock, Oracle GenAI and HuggingFace have no endpoint setting here.
- **Team templates** (`/manage/groups/templates`) — packaged, pre-tuned discussions such as an advisory board, a peer review panel, a risk assessment, independent estimates, a pro/con debate, a negotiation or a task force; you assign agents to the named roles.
- **Team detail** (`/manage/groups/:id`) — the configuration, a live discussion view, and its history.
- **Backlog & schedule** (`/manage/groups/:id/workspace`) — a team's persistent task backlog and recurring cadences (cron schedules with per-run task and cost limits), plus per-member reliability and cost statistics.

See [Group Conversations](group-conversations.md).

### Building blocks

The parts agents are made of, as two tabs: Workflows and Resources.

### Workflows (`/manage/workflows`, `/manage/workflowview/:id`)

A workflow is the ordered pipeline of extensions an agent runs. The workflow editor is a drag-and-drop pipeline builder: add extensions (rules, LLM, API calls, MCP calls, property setter, output, parser, knowledge bases), reorder them, and open each one's editor. See [Extensions](extensions.md) and [Architecture](architecture.md).

### Resources (`/manage/resources`)

Every reusable configuration document, by type: rules, API calls, output sets, dictionaries, LLM, property setter, MCP calls, knowledge bases (RAG), prompt snippets and parsers. Each type has a form editor and a raw JSON (Monaco) editor; every save creates a new version. See the per-extension guides linked from [Extensions](extensions.md), plus [RAG](rag.md) and [Prompt Snippets](prompt-snippets-guide.md).

### Test chat (`/manage/chat`)

Test-chat with any deployed agent: streamed responses with a live tool-activity view, file attachments, a secret-input mode for values that should not be stored in plain text, undo and redo of the last step, retry of a failed step, and conversation history. See [Attachments](attachments-guide.md).

## Connect

### Channels (`/manage/channels`)

Channel integrations that connect agents (or a group) to Slack: bot token and signing secret (preferably as vault references), the channel ID, a default target and keyword-routed targets. See [Slack Integration](slack-integration.md).

### Connections, intent routing and schedules

- **Connections** (`/manage/connections`) — named outbound credentials (static keys, HTTP Basic, OAuth service accounts, per-user OAuth) that agents reference as `${connection:name}`. Managing them needs `eddi-admin`; every signed-in user can link their own accounts under **Linked accounts** (`/manage/linked-accounts`, in the user menu). See [Connections](connections.md).
- **Intent routing** (`/manage/triggers`) — map an intent to one or more agent deployments for managed, automatically routed conversations. See [Managed Agents](managed-agents.md).
- **Schedules** (`/manage/schedules`) — cron and heartbeat schedules that trigger agents, their fire history, and failed or dead-lettered fires. See [Scheduling](scheduling.md).

## Monitor

- **Conversations** (`/manage/conversations`) — filter by agent, version and state, open a conversation's detail view (transcript, attachments, and any pending approval), and soft- or permanently delete. See [Conversations](conversations.md).
- **Active conversations** (`/manage/conversations/monitoring`) — the second tab of Conversations: the in-flight conversations of one agent version; end a selection safely (paused conversations have their approvals cancelled) or purge ended conversations older than N days.
- **Approvals** (`/manage/approvals`) — the human-in-the-loop inbox for paused conversations and paused group phases: inspect what each pending tool call would do (arguments redacted), approve or reject per call, amend arguments, or cancel. Admins and approvers see every pending approval; other users see their own conversations'. The sidebar shows the pending count. See [Human-in-the-Loop](hitl.md).
- **Oversight** (`/manage/oversight`) — the second tab of Approvals: how approvals turn out, what ran without approval, and which tool categories have earned less friction. See [HITL Oversight](hitl-oversight.md).
- **Agent health** (`/manage/health`) — which agents are getting worse, and why. See [Agent Health](agent-health.md).
- **Feedback** (`/manage/feedback`) — the ratings people gave your agents' conversations, and the ones still waiting for a look. See [Conversation Ratings](conversation-ratings.md).
- **Alerts** (`/manage/alerts`) — rules that raise an alert on low ratings or failed turns, delivered to this inbox, Slack or a webhook. See [Alerts](alerts.md).

## Access & data

- **Workspaces** (`/manage/workspaces`) — your spaces and the secrets and variables each one keeps; for an admin, whether workspaces are enforced, the token claim that carries teams, and where new work lands. Workspaces are off unless `eddi.workspaces.enabled=true`. See [Workspaces](workspaces.md).
- **Secrets** (`/manage/secrets`) — the encrypted vault per tenant: store, rotate and delete secrets, which agents reference as `${vault:key}`. Values can be written but are never shown again. See [Secrets Vault](secrets-vault.md).
- **Variables** (`/manage/variables`) — deployment-wide global variables, used as `{vars.key}` in prompts or `${vars:key}` in configs, with an option to include each in agent exports. Not for sensitive values. See [Global Variables](global-variables.md).
- **Shared documents** (`/manage/team-libraries`) — the document libraries of your teams, and for an administrator each team's limits. See [Document Handover](document-handover.md).
- **User data** (`/manage/userdata`) — under *User data & privacy*: per-user persistent memories, long-term properties and managed-conversation bindings, in tabs. See [User Memory](user-memory.md) and [Properties](properties.md).
- **Privacy** (`/manage/gdpr`) — the second tab of *User data & privacy*, for one user ID: export all stored data (Art. 15/20), erase it (Art. 17) with a per-category result, and restrict or resume processing (Art. 18). The page says explicitly when an export or an erasure is incomplete. See [GDPR Compliance](gdpr-compliance.md).

## System

- **Cluster** (`/manage/coordinator`) — conversation-processing statistics and the dead-letter queue, with replay, discard and purge. See [Coordinator Admin](coordinator-admin.md).
- **Logs** (`/manage/logs`) — a live server log stream and a searchable history, filterable by level, agent, conversation and instance. See [Log Administration](log-administration.md).
- **Audit trail** (`/manage/audit`) — the audit ledger by conversation or by agent: each pipeline task with its inputs, outputs, LLM details, tool calls, cost and timing, and its integrity verification. Administrators also see whether [signed checkpoints](audit-ledger.md#checkpoints) are on, the newest one, and whether publishing them works. See [Audit Ledger](audit-ledger.md).
- **Quotas** (`/manage/quotas`) — under *Usage & costs*: per-tenant rate limits, conversation caps and monthly cost budgets, live usage, and counter reset. See [Tenant Quotas](tenant-quotas.md).
- **Model prices** (`/manage/model-prices`) — the second tab of *Usage & costs*: the deployment-wide price table every model call is charged at when its config names no price, and what happens to a call nobody priced. See [Model Pricing](model-pricing.md).
- **Sync agents** (`/manage/sync`) — connect to another EDDI instance, match its agents to local ones, preview the changes and sync. Synced changes are saved as new versions and are not deployed automatically. See [Agent Sync](agent-sync-guide.md).
- **Unused resources** (`/manage/orphans`) — scan for extension configs no workflow or agent references, then purge them. Purging is blocked unless the last scan completed.
- **Branding** (`/manage/branding`) — run the Manager, Workforce and Chat UI under your own name, logo and colours. `eddi-admin` only. See [White-Labeling](white-labeling.md).
- **Updates** (`/manage/updates`) — checks GitHub, from your browser and only when you ask (or on every page load if you opt in), whether a newer EDDI release exists, and shows how to update. A brand can hide this page.

## Workforce (`/workforce`)

The Workforce shell is aimed at people who run agent teams rather than configure them: a home page with their agents and teams, a wizard to assemble a new team (`/workforce/new`; the same providers and base URL fields as the Manager's team wizard, where a member uses the team's key only on the team's provider and endpoint), a board per team with each member's thread, the team's settings and history, a chat page, and an analytics view. Teams are groups underneath, so everything in [Group Conversations](group-conversations.md) applies.
