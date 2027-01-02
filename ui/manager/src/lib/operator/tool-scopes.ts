/**
 * Tool scopes for the Platform Operator.
 *
 * The operator is an EDDI API Agent whose tools are generated from EDDI's own
 * OpenAPI spec. `setup-api` accepts an `endpoints` filter — a comma-separated
 * list of `"METHOD /path"` entries matched against the spec's path templates
 * (verbatim, including `{param}` placeholders). Anything not listed produces no
 * tool at all, so the filter is the actual capability boundary, not a hint.
 *
 * This is an allow-list on purpose. A deny-list ("bind everything, subtract the
 * dangerous ones") fails open: any endpoint added to the backend later would be
 * silently granted. Substring matching on words like "delete" fails the same way.
 */

/** A capability scope the operator can be provisioned with. */
export type OperatorScope = "read_only" | "read_write";

/**
 * `{store}/{resource}` path segments for every workflow-extension store an
 * agent's workflow can reference — the config documents that define what an
 * agent says and does (prompt/model, behavior rules, output messages,
 * slot-filling, NLU dictionaries, HTTP and MCP tool wiring).
 *
 * READ scope. Every one of these is safe to read; only a subset
 * (`WRITABLE_EXTENSION_STORES`) is safe to write — see there.
 *
 * Deliberately excludes `workflowstore/workflows` (listed by hand alongside
 * `groupstore/groups` below): a workflow is the pipeline that *references*
 * these stores, not one of the documents it references, and its own read is
 * already grouped with the agent/group reads it sits between.
 */
const WORKFLOW_EXTENSION_STORES = [
  "llmstore/llms",
  "rulestore/rulesets",
  "outputstore/outputsets",
  "propertysetterstore/propertysetters",
  "dictionarystore/dictionaries",
  "apicallstore/apicalls",
  "mcpcallsstore/mcpcalls",
] as const;

/**
 * The subset of {@link WORKFLOW_EXTENSION_STORES} that is safe to WRITE.
 *
 * Currently all of them — but `llmstore/llms` is only here because a second,
 * separate control exists, and it must not be separated from that control.
 *
 * **Why it needed one.** An LLM document is not just a prompt and a model:
 * `LlmConfiguration.Task.toolApprovals` is a per-task approval-gate override
 * that, when present, **fully replaces the agent-level
 * `hitlConfig.toolApprovals`** for that task — `LlmTask.java` resolves
 * `task.getToolApprovals() != null ? task.getToolApprovals() : <agent default>`,
 * and the backend deliberately honours an explicit task-level policy as a
 * designer opt-in. So a bare `PUT` grant would let the operator propose a
 * document in which one nested field among forty silently disables every future
 * approval — reviewed, technically, but not reviewably.
 *
 * **What makes it safe.** `gate-guard.ts` refuses in the Manager's approval UI,
 * as a control rather than a warning label, any llmstore write whose body carries a
 * `toolApprovals` key at all (and any whose body cannot be read in full to
 * prove it does not). For a `PATCH` the same guard reads the operations: one
 * that names the field in its path or value is refused, as is `copy`/`move`. A body with no task-level `toolApprovals` resolves to
 * `null`, so the agent-level gate applies — the operator can therefore change
 * what an agent *says and runs*, and cannot change what *gates* it. Removing a
 * gate that was protecting something is not reachable: falling back to the
 * agent-level gate can only leave a task as protected as its own agent already
 * was.
 *
 * The residual, stated plainly: an agent whose task-level override was
 * *stricter* than its agent-level gate loses that extra strictness if the
 * operator rewrites the document without it. That is a narrowing of one task's
 * special protection, never an ungated agent, and the write is still approved
 * by a human who can see the whole document.
 *
 * Where that refusal holds: `gate-guard.ts` runs in the browser, so it binds
 * approvals decided in the Manager. A pause approved over REST, MCP or a Slack
 * approval channel never reaches it — the server-side validation of the approved
 * call is the enforcement there, and the client guard is defence in depth. Do
 * not cite it as the reason the grant is safe on every approval path.
 *
 * An escalation flag would NOT have been sufficient — `escalation-flags.ts` is
 * an attention aid by its own explicit design ("not a security control"), and a
 * complete bypass of the approval mechanism is not something to defend with a
 * warning an approver can skim past. That is exactly why the guard blocks
 * Approve instead of annotating it.
 */
const WRITABLE_EXTENSION_STORES = WORKFLOW_EXTENSION_STORES;

/**
 * The subset of {@link WRITABLE_EXTENSION_STORES} that also gets a credential-safe
 * partial edit: `PATCH /{store}/{id}?version=N` with an RFC 6902 JSON Patch.
 *
 * **Why these stores, and why a patch at all.** A document in one of them can
 * hold credential REFERENCES — an LLM task's `apiKey: ${vault:…}`, an apicall's
 * `Authorization` header, an MCP server's key. The operator edits through a
 * generated tool whose body the model writes, and a full-document `PUT` of a
 * document it read back echoes those references. That fails twice over: the
 * backend's `ConfigReferenceGuard` refuses any reference in a request body that
 * the tool's own configuration did not write (correct, and deliberately without
 * an "unchanged from the stored document" exemption — the guard does not know
 * the target, and what the model read back is conversation data), and were it
 * allowed, `ApiCallExecutor` resolves `${vault:…}` in the rendered body before
 * sending, so the store would receive and keep the PLAINTEXT key. Without this
 * the `llmstore` write grant is unusable for nearly every LLM configuration.
 *
 * A patch sends only what changes, so it never carries a credential, and the
 * guard stays exactly as strict: the operator can edit everything in these
 * documents except their credentials, and a patch that tries to introduce a
 * reference is refused like any other call.
 *
 * **`llmstore` is patchable ONLY together with `gate-guard.ts`** — the same
 * coupling as its `PUT`. A patch can name `toolApprovals` in a path, in a
 * value, or move it from one place to another; the guard refuses all three (and
 * `copy`/`move` outright). Never grant this PATCH without that guard.
 *
 * **`ragstore/rags` is not here** because it is not writable at all; when it is,
 * add it to both lists — its embedding and vector-store credentials are the same
 * kind of reference (`planning/rag-embedding-ux-plan.md` WS4).
 *
 * **`PUT` stays granted** on all of them. It still works, and is the right verb,
 * for a document that holds no reference, and for a create-shaped rewrite. The
 * system prompt steers the operator to PATCH for edits; the endpoint boundary is
 * not narrowed by removing the other verb, because removing it would not make
 * the backend refuse it — only the operator's tool for it would be gone, at the
 * cost of the whole-document rewrite some edits (reordering, replacing a
 * section) are simpler as.
 */
const PATCHABLE_EXTENSION_STORES = ["llmstore/llms", "apicallstore/apicalls", "mcpcallsstore/mcpcalls"] as const;

/**
 * The Agent Health reads (EDDI 6.7.0+), granted in {@link READ_ENDPOINTS} and
 * named by the prompt's health section. Declared here, before the allow-list
 * that spreads it.
 */
const HEALTH_READS = [
  "GET /agents/{agentId}/usage",
  "GET /agents/{agentId}/health",
  "GET /agents/{agentId}/health/series",
  "GET /agents/{agentId}/health/compare",
  "GET /agents/{agentId}/health/sessions",
  "GET /agents/{agentId}/health/outcome-suggestions",
  "GET /agents/{agentId}/health/export",
  "GET /health/agents",
  // H4: how an agent's health is judged (its profile, the presets) and which
  // owner report links exist (never their tokens). EDIT on the agent for the
  // link list, VIEW for the rest — the backend checks both.
  "GET /agents/{agentId}/health/profile",
  "GET /health/presets",
  "GET /agents/{agentId}/health/reports",
] as const;

/**
 * The Agent Health write (EDDI 6.7.0+, H4), granted in {@link WRITE_ENDPOINTS}
 * and gated like every write: saving a health profile. It re-bands every measure
 * and can change the status at once, and it is undone by putting back the
 * profile read before.
 *
 * Deliberately NOT granted:
 * - `DELETE /agents/{agentId}/health/profile` and
 *   `DELETE /agents/{agentId}/health/reports/{id}` — the write scope holds no
 *   DELETE (nothing here can be undone by the operator).
 * - `POST /agents/{agentId}/health/reports`. Creating a link returns its token —
 *   the credential of an unauthenticated page — and a tool result is stored in
 *   the operator's conversation memory and the audit ledger, where it would
 *   outlive the moment it was meant to be shown once. An admin creates and
 *   revokes links in the Manager.
 */
const HEALTH_WRITES = ["PUT /agents/{agentId}/health/profile"] as const;

/**
 * Read endpoints the operator is allowed to call.
 *
 * These are OpenAPI path templates copied verbatim from EDDI's spec.
 *
 * A typo or a renamed backend path binds ZERO tools rather than failing loudly,
 * so entries are checked against the REAL spec at activation time:
 * `useActivateOperator` fetches it and runs `findMissingEndpoints` over the
 * resolved scope BEFORE provisioning anything, refusing with the list of
 * missing paths. Note this is a runtime guard, not a CI one — no committed spec
 * fixture exists to check these against at build time, so a bad entry surfaces
 * when an admin activates, not when a test runs. `tool-scopes.test.ts` pins the
 * SHAPE of these entries (well-formed, no substituted ids, no duplicates), not
 * their existence in any real deployment's spec.
 *
 * The set is chosen so the operator can actually answer the questions we suggest
 * to users: descriptors alone cannot diagnose a failing deployment, so by-id
 * reads and deployment status are included.
 */
export const READ_ENDPOINTS: readonly string[] = [
  // An email integration's sender lists, with the version a change must name
  // (email control plan v3 §5.4). Deliberately NOT `GET /channelstore/channels/{id}`:
  // read by an administrator that returns the document as stored, a plaintext
  // credential included. The descriptors give the operator the id from a name.
  "GET /channelstore/channels/descriptors",
  "GET /channelstore/channels/{id}/email-senders",
  // The sender roles of an email integration (email plan v3 §9), read only. Their
  // PUT stays excluded: planning/operator-write-scope-plan.md allows exactly one
  // channelstore write (the sender lists), and removing a role is a widening.
  "GET /channelstore/channels/{id}/email-roles",
  // The held-mail queue (email control plan v3 §7): who and why, no content.
  // Deliberately NOT the preview (`.../email-held/{rowId}`), which carries the
  // untrusted mail text, nor the decision POST: deciding held mail is a person's
  // decision, made on the Approvals page.
  "GET /channelstore/channels/{id}/email-held",
  // The send-out settings (email plan v3 §10), read only for the same reason: their
  // PUT can widen outboundRecipients, who an agent may mail.
  "GET /channelstore/channels/{id}/email-send-out",
  // The policy in plain words (email plan v3 §11): derived from the stored
  // version, read-only by construction — the endpoint has no write.
  "GET /channelstore/channels/{id}/email-policy",
  // Source watch: why did nothing arrive. The status only: engine text and the
  // admin's own settings. Deliberately NOT granted:
  // - `GET …/watch/items`: titles and URLs written by outside publishers, which
  //   must not enter the context of an agent holding admin tools (the same rule
  //   that excludes the held-mail preview above);
  // - `POST /channelstore/watch/preview` (returns feed text too, fetches URLs
  //   named in the call, and is a POST);
  // - `POST …/watch/poll` and `POST …/watch/items/{itemKey}/redeliver` (they
  //   start agent turns and spend budget).
  "GET /channelstore/channels/{id}/watch/status",
  // Agents
  "GET /agentstore/agents/descriptors",
  "GET /agentstore/agents/{id}",
  // Workflows and groups
  "GET /workflowstore/workflows/descriptors",
  "GET /workflowstore/workflows/{id}",
  "GET /groupstore/groups/descriptors",
  "GET /groupstore/groups/{id}",
  // The end-user catalog — "what do my users see in Workforce?" (IRestCatalog).
  "GET /catalog/agents",
  "GET /catalog/groups",
  // Workflow extensions — the by-id read half of every authoring pair below.
  // Each is reached by navigating agent -> workflow -> the exact id+version a
  // step's resourceUri names, never by browsing a store's full contents, so no
  // corresponding "descriptors" entry is needed here (see WRITE_ENDPOINTS' own
  // doc comment for why authoring is scoped to these stores).
  ...WORKFLOW_EXTENSION_STORES.map((store) => `GET /${store}/{id}`),
  // Conversations
  "GET /conversationstore/conversations",
  "GET /conversationstore/conversations/{conversationId}",
  // Test-drive, read half: inspect a conversation with another agent. The POSTs
  // that CREATE one live in WRITE_ENDPOINTS — see TEST_DRIVE_WRITES.
  "GET /agents/{conversationId}",
  "GET /agents/{conversationId}/status",
  "GET /groups/{groupId}/conversations/{groupConversationId}",
  // Operations
  "GET /administration/{environment}/deploymentstatus/{agentId}",
  // What would stop a deploy (EDDI 6.6.0+): the restricted vault keys an agent
  // uses and is not granted. Read-only and secret-free (an editor gets counts,
  // only an admin the ids on a grant). Its write counterpart — appending an
  // agent to a grant, POST /secretstore/secrets/{tenantId}/{keyName}/grant/
  // agents/{agentId} — is deliberately NOT on this list, nor anywhere else
  // here: no LLM may widen a vault grant. Granting stays a human action in the
  // Manager's grant dialog.
  "GET /administration/{environment}/deploy/{agentId}/preflight",
  "GET /administration/coordinator/status",
  // The cluster console's read side (EDDI 6.6+): the health verdict and node
  // cards, the lease list, the activity timeline, the stuck-conversation
  // diagnosis and the dead-letter COUNTS. All of them carry ids, counts, states
  // and timings only — the backend opens them to eddi-viewer for that reason.
  //
  // Deliberately NOT granted:
  // - `GET /administration/cluster/dead-letters` (and the coordinator's
  //   `/dead-letters` listing): each entry carries the failed turn's captured
  //   input, i.e. what a user typed. The summary answers "how many, why, where"
  //   without it.
  // - Every recovery action (`POST …/leases/{id}/release`, `…/nodes/{id}/drain`
  //   and `/undrain`, `…/caches/resync`, `…/deployments/reconcile`,
  //   `…/dead-letters/replay|discard|forward-local`). They are not in
  //   `planning/operator-write-scope-plan.md`'s write set, and each acts on the
  //   live cluster rather than on a reviewable config document: the operator
  //   explains what is wrong and which action the admin should take in the
  //   console; the admin takes it.
  // - Every `/administration/branding` endpoint, the reads included (`GET`
  //   the brand, `GET …/keycloak-theme.zip`, the writes, the image uploads and
  //   the reset), and the public `/branding/*` assets. A brand change is seen by
  //   every user at once and is a one-click action on the System → Branding page,
  //   so a tool would add risk without saving work (white-label plan, R9). The
  //   prompt names the page instead; `tool-scopes.test.ts` keeps them out.
  //
  // Like the docs entries below, these raise the backend floor: activation
  // refuses a spec without them, i.e. an EDDI older than 6.6. The Manager ships
  // inside the same jar as its backend, so the two move together.
  "GET /administration/cluster/overview",
  "GET /administration/cluster/leases",
  "GET /administration/cluster/activity",
  "GET /administration/cluster/diagnose/{conversationId}",
  "GET /administration/cluster/dead-letters/summary",
  "GET /administration/logs",
  "GET /administration/quotas",
  // Which build is running (version + git commit). A live read of the process, so
  // the operator can answer "what version am I on?" correctly after an upgrade —
  // the system prompt cannot, because it was written at activation.
  "GET /administration/version",
  // Agent test suites and their runs (EDDI 6.5.0+): what a suite asserts and how
  // the last runs went. Suite WRITES are deliberately not granted — authoring a
  // suite is the admin's statement of intended behaviour, not the operator's.
  "GET /testsuitestore/testsuites/descriptors",
  "GET /testsuitestore/testsuites/{id}",
  "GET /agenttests/runs",
  "GET /agenttests/runs/{runId}",
  // EDDI's own documentation, served read-only over REST since EDDI 6.2.0
  // precisely so an OpenAPI-generated agent picks it up as ordinary tools
  // (`DocsService`; see `docs/mcp-server.md` → "The same docs over REST" in the
  // EDDI backend repo). The `eddi://docs/*` MCP *resources* covering the same
  // files do NOT reach an agent — EDDI's own MCP client consumes tools and
  // never calls `resources/read` — so these two endpoints are the only way the
  // operator can read the platform's documentation. The runtime doc set is
  // smaller than the repository's, so the index has to be read rather than
  // assumed: hence both entries, not just the by-name one.
  //
  // These two entries also set the Manager's backend floor: findMissingEndpoints
  // hard-refuses activation when the deployment's spec lacks an allow-listed
  // path, so operator activation now requires EDDI >= 6.2.0 unconditionally
  // (previously only caller-identity auth did). Deliberate — accepted over an
  // optional-endpoints validation tier, which would let the prompt promise a
  // docs capability the agent was silently never granted.
  "GET /administration/docs",
  "GET /administration/docs/{name}",
  // Schedules — added alongside WRITE_ENDPOINTS' schedule disable: without this
  // the operator could stop a runaway job but never see it to know to.
  "GET /schedulestore/schedules",
  // Knowledge bases (RAG). Read-only, and deliberately NOT folded into
  // WORKFLOW_EXTENSION_STORES: that constant doubles as WRITABLE_EXTENSION_STORES,
  // so adding `ragstore/rags` there would grant PUT/POST as a side effect of
  // wanting a read.
  //
  // Why a `descriptors` entry, when no other extension store gets one: a
  // knowledge base is asked about BY NAME ("check the FinanzDash Manual KB"),
  // not reached by navigating agent -> workflow -> step. Without the listing
  // there is no path from the name to the id, and the by-id read is unreachable.
  //
  // Exposure is the same class already granted by `llmstore/llms`: a
  // RagConfiguration's embedding and vector-store credentials are
  // `${vault:...}` references resolved at runtime (`VaultGrantChecker` reads
  // this store for exactly that reason), not plaintext the read hands back.
  //
  // Ingestion: reads only. `POST /ragstore/rags/{id}/ingest`, the matching
  // `DELETE /ragstore/rags/{id}/documents`, a source's `run`
  // and `preview`, file upload and delete, and the state purge all stay
  // excluded, as `planning/operator-write-scope-plan.md` §5 requires — but
  // "did the documents actually land?" is the question an admin asks about a
  // knowledge base, and answering it needs no write.
  //
  // The single-ingestion STATUS read answers it only for a manual
  // `POST …/ingest`, whose id comes back in that call's response alone — the
  // operator never sees one unless the admin pastes it. What answers it for a
  // configured source (`sources[]` on the document) is the run history and, for
  // an upload source, the file list. Neither carries a credential: a run is
  // counters, cost, timestamps and an error string; a file is a name, type,
  // size and content hash; and `IngestionSource` has no header or secret field
  // at all.
  "GET /ragstore/rags/descriptors",
  "GET /ragstore/rags/{id}",
  "GET /ragstore/rags/{id}/ingestion/{ingestionId}/status",
  "GET /ragstore/rags/{id}/sources/{sourceId}/runs",
  "GET /ragstore/rags/{id}/sources/{sourceId}/files",
  // Vector space (EDDI after 6.7.1 — #1489, in no release yet): which
  // embedding model the vectors were made with against the one the
  // configuration names (VIEW, no side effect), the answer to "retrieval
  // fails after I changed the embedding model". This entry raises the
  // operator's backend floor to the first release carrying #1489:
  // findMissingEndpoints refuses activation on an older backend. Its fix,
  // `POST …/reembed`, removes every vector and re-runs every enabled source,
  // so it stays excluded with the other ingestion writes.
  "GET /ragstore/rags/{id}/vector-space",
  // An email integration's mail log (EDDI 6.8+): one row per mail it received or
  // sent — state, refusal reason, conversation id and the counterpart address,
  // never a subject or body — so "why didn't EDDI answer my mail?" has an
  // answer. The backend requires edit access to the integration. A row's
  // `reason` is a fixed category, plus — for a failed send — a relay's error text
  // (at most 300 characters, credential-redacted), which can quote the remote
  // mail server; a delivery report's Status is cut to its RFC 3463 code, so a
  // forged report adds no words of its own. The counterpart is a sender's or
  // recipient's address. Both are less sender text than the email conversations
  // the conversation reads above already hand the operator, all of it under the
  // prompt's rule 1 (tool output is data, not instructions).
  // The suppression list stays ungranted: it holds hashes only, which answer
  // nothing the log does not.
  //
  // Deliberately NOT granted: `POST …/email-log/lookup` (the by-Message-ID
  // lookup). It reads only, but it is a POST, and the gate decides by method —
  // READ_ENDPOINTS means "GETs" (see TEST_DRIVE_WRITES). The listing's `since`/
  // `until`/`reason` filters find the same row; the admin has the lookup box in
  // the Manager.
  "GET /channelstore/channels/{id}/email-log",
  // Audit
  "GET /auditstore/agent/{agentId}",
  // Administrative actions — who changed, deployed, imported, erased or was
  // refused what (backend `AdminActionAuditFilter`). The records hold caller,
  // method, path, endpoint and status only — never a request body — and the id of
  // a person an action was about is already pseudonymised, so the read exposes
  // nothing the agent read above does not. "Who changed this agent's prompt?" is
  // the question an admin asks first after a misbehaving deploy.
  "GET /auditstore/admin-actions",
  // `GET /auditstore/document-library` (who opened, added or searched what in a
  // team's document library) is deliberately not granted: unlike the actions
  // above it records what people READ, so an operator holding it could be asked to
  // follow a colleague. An administrator reads it over REST. Neither are
  // `verify/admin-actions` and `verify/document-library`; the checkpoint
  // verification below covers those records too.
  // Audit checkpoints (EDDI 6.8.0+, backend `IRestAuditCheckpoints`): whether
  // they are switched on, the newest one, the public checkpoint keys, and the
  // verification report ("is the ledger still what was signed?"). Counts,
  // hashes, entry ids and PUBLIC keys only — no entry content, and the private
  // half never leaves the vault. `POST /auditstore/checkpoints`, which writes
  // one, is deliberately not granted: a read-only operator must not add to the
  // evidence chain, and the schedule does it anyway.
  // `verify` checks one page: `allValid` covers only that page, so the chain is
  // verified only once calls with `from=nextFrom` have run until it is null.
  "GET /auditstore/checkpoints/status",
  "GET /auditstore/checkpoints/verify",
  // Conversation ratings (EDDI 6.6.0+): what the people chatting thought of an
  // agent — the list, the aggregates and the triage-queue count. "How is agent X
  // rated since version N?" is answered from the summary grouped by agentVersion.
  // The backend scopes every one of them to the caller exactly as for the
  // Manager's Feedback page (an administrator sees every agent; anyone else must
  // name an agent they hold EDIT on), and the operator's tool calls run as the
  // signed-in admin under caller-identity auth.
  //
  // Deliberately NOT granted:
  // - `PATCH /ratings/{ratingId}` and `POST /ratings/review`: triage records the
  //   CALLER as the reviewer. Under caller-identity auth that is the admin who
  //   approved, but the judgement "I looked at this feedback" would be the
  //   model's, and a bulk review clears the whole attention queue in one call.
  //   Reviewing stays a human action on the Feedback page.
  // - `GET /ratings/export`: a `text/csv` download of up to 100,000 rows,
  //   userIds included for an admin — nothing a chat answer needs, and the
  //   generated tool would hand the whole file to the model.
  "GET /ratings",
  "GET /ratings/summary",
  "GET /ratings/attention-count",
  // Alerts (EDDI 6.6.0+): the inbox of fired alerts (low ratings, failed turns)
  // with each delivery's status, the open count, and the rules that fire them.
  // "Are we getting alerts about agent X, and did Slack get them?" is answered
  // from these. Scoped by the backend as /ratings is.
  //
  // Deliberately NOT granted:
  // - Acknowledging (`POST /alerts/events/{eventId}/acknowledge`,
  //   `POST /alerts/events/acknowledge`): it records the caller as the person who
  //   handled the alert — a human's statement, and a bulk acknowledgement empties
  //   the inbox in one call.
  // - `POST /alerts/events/{eventId}/retry` and `POST /alerts/rules/test`: both
  //   send real messages to Slack or a webhook.
  // - Rule writes (`POST /alerts/rules`, `PUT`/`DELETE /alerts/rules/{ruleId}`): a
  //   rule decides where alert content goes; that stays the admin's, on the
  //   Alerts page.
  // A rule read never returns a webhook URL (it is often a bearer credential):
  // the backend masks it to scheme + host for every caller, administrators and
  // so this operator included. Signing secrets are vault references, never values.
  "GET /alerts/events",
  "GET /alerts/events/unacknowledged-count",
  "GET /alerts/rules",
  "GET /alerts/rules/{ruleId}",
  // Cost and prices (EDDI 6.7.0+): the deployment's price catalog with its
  // effective unpriced-call policy, which entry prices a given model, the models
  // called without any price on this node, and one tenant's usage against its
  // monthly cost budget. "Why does my budget never stop anything?" is usually an
  // unpriced model, and these reads are how the operator sees it.
  //
  // Deliberately NOT granted:
  // - `PUT /administration/model-prices` and `GET …/model-prices/reference`: a
  //   price is a budget lever — a $0 price raises every budget that model counts
  //   against — so price edits stay a human's, on the Manager's Model prices page;
  //   the reference list is only useful for such an edit.
  // - `POST /administration/quotas/{tenantId}/usage/reset` and
  //   `PUT /administration/quotas/{tenantId}`: resetting usage or changing a quota
  //   is a spending decision, as before.
  // - `POST /administration/spend-control-changes/{id}/approve` and `…/reject`:
  //   deciding a looser price or quota an MCP client proposed is a human
  //   action (docs/spend-control-changes.md); the backend refuses an
  //   agent-originated call there anyway. The list read below is granted so
  //   the operator can explain why a proposed change has not taken effect.
  "GET /administration/model-prices",
  "GET /administration/spend-control-changes",
  "GET /administration/model-prices/resolve",
  "GET /administration/model-prices/unpriced",
  "GET /administration/quotas/{tenantId}/usage",
  // Cross-team handoff intake (EDDI 6.7.0+): a standing team's inbox of handoffs
  // waiting for review and where each handed-off backlog task came from — the read
  // that answers "why didn't Account Desk get the lead?". The backend checks VIEW
  // on the group, as the Manager's Backlog & schedule page does.
  //
  // Deliberately NOT granted: `POST …/handoffs/{handoffId}/accept`, `…/decline`
  // and `DELETE …/backlog/{taskId}`. An intake decision is a human decision — the
  // REVIEW mode exists so a person looks at work crossing a team boundary — and an
  // operator accepting through its own approval pause would launder one approval
  // through another. The workspace read itself (`GET …/workspace`) is not needed
  // for this and stays out.
  "GET /groupstore/groups/{groupId}/workspace/handoffs",
  // Team learning loop (EDDI 6.8.0+): the real-world outcomes a team's work
  // reported, and the bets whose review date has arrived. Reads only; the backend
  // checks VIEW on the group, and `GET /hitl/analytics/outcomes` needs the
  // approver or admin role (it joins approval decisions, which carry deciders).
  //
  // Deliberately NOT granted: `POST …/outcomes` (an outcome is a fact reported by
  // the system that observed it; an operator writing one would be inventing
  // evidence the team's retro then learns from) and `POST …/bet/review` (a verdict
  // on a bet is the team's).
  "GET /groupstore/groups/{groupId}/outcomes",
  // Team lessons (EDDI 6.8.0+): a team's retro lessons, what other teams share
  // with it, what consolidation removed, and whether the job is scheduled. Reads
  // only; the backend checks VIEW on the group.
  //
  // Deliberately NOT granted: `PUT/DELETE …/lessons/consolidation/schedule` and
  // `POST …/lessons/consolidation/run`. Consolidation rewrites a team's institutional
  // memory and spends the tenant's budget on a model call; an operator doing that
  // through its own approval pause would launder one approval through another.
  "GET /groupstore/groups/{groupId}/lessons",
  "GET /groupstore/groups/{groupId}/lessons/shared",
  "GET /groupstore/groups/{groupId}/lessons/history",
  "GET /groupstore/groups/{groupId}/lessons/consolidation",
  "GET /groupstore/groups/{groupId}/workspace/backlog/due-reviews",
  "GET /hitl/analytics/outcomes",
  // Deliberately NOT granted: every evidence-sheet endpoint. `GET
  // /groupstore/groups/{groupId}/evidence` and `…/{sheetId}` both return whole
  // sheets: titles and claims written by agents, and excerpts quoted from outside
  // publishers, which must not enter the context of an agent holding admin
  // tools. Setting a claim's status is a person's judgement, and deleting a sheet
  // has no undo. The team page shows the sheets.
  // This does not keep all evidence text away: a correction task quotes the sheet
  // title, the claim and the note, and the handoff inbox read above returns task
  // descriptions (docs/evidence-sheets.md, "Known limits").
  // Team budgets (EDDI 6.7.0+): one team's budget this month and its history, and
  // the cross-team listing. Counters and adjustment reasons only, no conversation
  // content; VIEW on each group is checked by the backend.
  //
  // Deliberately NOT granted: `PUT /groupstore/groups/{groupId}/budget/current-month`
  // and `POST /administration/team-budgets/transfers`. Money moves stay with the
  // administrator, exactly like tenant quotas: the operator explains the refusal
  // and gives the exact call, the admin makes it.
  "GET /groupstore/groups/{groupId}/budget",
  "GET /groupstore/groups/{groupId}/budget/history",
  "GET /administration/team-budgets",
  // HITL oversight (EDDI 6.7.0+): approval analytics, earned-autonomy states and
  // one category's evidence, and the sampled-audit queue's size. "Which approval
  // categories are close to autonomy?" is answered from these.
  //
  // Deliberately NOT granted:
  // - `GET /hitl/samples` and `GET /hitl/samples/{sampleId}`: a sample carries a
  //   user's redacted tool arguments (and, with includeResult, the result), which
  //   would go to the operator's model provider. The count answers "how many wait".
  // - `GET /hitl/analytics/decisions`: per-row conversation ids and deciders.
  // - Every write: `PATCH /hitl/samples/{sampleId}` (a verdict is evidence),
  //   `POST /hitl/autonomy/{agentId}/apply|dismiss|suspend|lift` (ungating, or
  //   re-gating, an agent) and `POST /hitl/analytics/rebuild`. The backend refuses
  //   them anyway when they come from an agent's tool call (403
  //   AGENT_ORIGINATED); the operator does not even hold them.
  "GET /hitl/analytics/summary",
  "GET /hitl/autonomy",
  "GET /hitl/autonomy/{agentId}/category",
  "GET /hitl/samples/pending-count",
  // Agent Health (EDDI 6.7.0+): how much an agent is used, and how healthy it is
  // over time — reliability split into agent-caused and platform failures, Apdex,
  // cost, adoption, ratings where permitted — per version, with change markers,
  // a version compare and the portfolio. Counts and rates only, no conversation
  // content; VIEW on the agent is checked by the backend, and the quality
  // section comes back restricted unless the caller may read ratings.
  //
  // The sessions drill-down (EDDI 6.7.0+, H3) is granted: it lists session ids
  // and outcomes, never content or user ids, and the backend applies the
  // conversation-review rule (EDIT on the agent and review enabled on the
  // version) to the operator's caller like to anyone. Outcome suggestions only
  // read; applying a mapping is an ordinary agent update.
  //
  // H4 adds the status with its reasons, the health profile and the presets
  // (reads here; the profile save is in WRITE_ENDPOINTS, gated), and the list
  // of owner report links. Creating or revoking a link is deliberately not
  // granted at all — see HEALTH_WRITES.
  ...HEALTH_READS,
  // Which dedicated mailboxes a MAILBOX connection has linked, and whether each
  // grant is usable — "why does my Gmail integration say not connected?". Address,
  // status and timestamps only, never tokens (eddi-admin). Deliberately NOT
  // granted: `POST /connections/{name}/mailbox-grants/authorize` (linking is a
  // browser sign-in AS the mailbox, which no tool can perform) and
  // `…/mailbox-grants/unlink` (it stops an integration reading mail): both stay
  // the admin's, on the connection's page.
  "GET /connections/{name}/mailbox-grants",
  // --- the document library (WP-5a.6) ---
  // The caller's own library, or a team's (`team=team:<path>`; an administrator
  // reaches every team's): titles, sizes, processing state and dates, never a
  // document's text. For "why does the agent not find this file", "is it still
  // being processed", "when is it deleted". Deliberately NOT granted: the
  // download (`…/{ref}/content`), adding, removing, restoring and moving, which
  // the backend refuses to an agent's tool call for a team anyway, and the team
  // settings, which are the administrator's, on the Team libraries page.
  "GET /documentlibrary/documents",
  "GET /documentlibrary/documents/{ref}",
  // --- end WP-5a.6 ---
  // Deliberately NOT granted (WP-4.6):
  // `GET /conversations/{conversationId}/attachments/{storageRef}/structure`,
  // where the background reading of a conversation's PDF stands. It needs a
  // storage reference, which no granted read is meant to hand out, and it answers
  // with the chapter titles of a user's document. The conversation's page in the
  // manager shows the state, and the prompt sends the admin there.
] as const;

/**
 * Write endpoints.
 *
 * Populated only once the whole chain that makes a write safe actually exists:
 * the gate itself (backend), provisioning that installs it (setup / setup-api,
 * both `hitlConfig`-capable as of the request-fingerprint work), a verified
 * read-back of every version (`verifyGateInstalled`), the approval surface
 * that can resolve a pause (iteration 5, extended in iteration 22 to decide a
 * `TOOL_CALL` pause inline), and approval binding to the resolved REQUEST
 * rather than the tool name, so what an approver sees is what actually runs
 * (backend `IApiCallExecutor#resolve` + gate-time fingerprint + pre-execution
 * re-check). See `docs/hitl.md` "Request pinning" in the EDDI backend repo.
 *
 * Two shapes of entry, judged by two different standards:
 *
 * **Operational verbs** — each the narrowest verb that solves a real operator
 * need, chosen so the worst case of an approved-but-wrong write is small and
 * reversible:
 *
 * - `PATCH /descriptorstore/descriptors/{id}` — partial metadata edit only, no
 *   execution semantics, no egress, no persistence beyond a name/description.
 *   Also the highest-frequency real request ("tidy this deployment").
 * - `POST .../deploy/{agentId}` / `.../undeploy/{agentId}` — paired
 *   deliberately: deploy without rollback is worse than useless in an
 *   incident. Both can only activate or stop a config a human already
 *   authored; neither can create behavior. Availability-only blast radius,
 *   instantly reversible.
 * - `POST /schedulestore/schedules/{scheduleId}/disable` — the "stop the
 *   bleeding" verb for a runaway scheduled job burning LLM spend. Asymmetric
 *   by design: disable is bound, enable/create/fire/retry are not — creating a
 *   schedule is attacker persistence (a scheduled turn has no human present,
 *   so an approval prompt never appears), and disabling one is not.
 *
 * **Authoring endpoints** — full create/update of agent behavior. Judged
 * differently: not by blast radius (a bad prompt or a bad rule set can be as
 * consequential as any operational verb) but by whether the *document itself*
 * can defeat the approval mechanism reviewing it. That standard is what
 * separates what is bound from what is not:
 *
 * - `POST`/`PUT` on `rulestore`, `outputstore`, `propertysetterstore`,
 *   `dictionarystore`, `apicallstore`, `mcpcallsstore`, and `workflowstore` —
 *   behavior rules, output messages, slot-filling, NLU dictionaries, HTTP and
 *   MCP tool wiring, and which of those a workflow's pipeline actually runs,
 *   in order. **None of these documents carry a `hitlConfig` or any other
 *   field that gates a write** — verified field-by-field against the backend
 *   models, not assumed. A bad edit here is reviewable and reversible exactly
 *   like any other config change; it cannot touch the gate that is reviewing
 *   it.
 * - `POST`/`PUT` on `llmstore` — the agent's prompt, model and tool switches.
 *   This is the ONE writable store whose document CAN carry a gate
 *   (`Task.toolApprovals`), so it is bound only in combination with
 *   `gate-guard.ts`, which refuses (in the Manager's approval UI; the server
 *   enforces it on every other approval path) any llmstore write carrying that field.
 *   See {@link WRITABLE_EXTENSION_STORES} for the full reasoning and the
 *   residual. Do not grant this without that guard.
 * - `PATCH` on `llmstore`, `apicallstore` and `mcpcallsstore` — the
 *   credential-safe edit, an RFC 6902 patch that sends only what changes. These
 *   are the stores whose documents carry `${vault:…}` references, which a
 *   full-document `PUT` cannot round-trip. See {@link PATCHABLE_EXTENSION_STORES}
 *   for why, and for the `llmstore` coupling to `gate-guard.ts`.
 * - `POST /administration/agents/setup` and `.../setup-api` — build a whole
 *   new agent (standard, and OpenAPI-spec-backed) in one call. Unlike an
 *   update, a create has no prior version to diff against, so "does this body
 *   carry a real gate" is an unambiguous, standalone question — which is
 *   exactly what `escalation-flags.ts`'s `agentCreatedWithoutGate` and
 *   `agentCreatedWithBroadEndpoints` checks answer for the approver, above the
 *   raw JSON. Both request bodies also carry a provider API key in plaintext;
 *   `SecretRedactionFilter`-based preview redaction (backend) covers the
 *   common key shapes, not every possible one — an honest, documented gap, not
 *   a solved one.
 * - `POST /groupstore/groups` — CREATE only, never `PUT`. A group references
 *   agents that already exist and already have their own gates; it composes
 *   authored behavior rather than authoring any. Create is also the shape
 *   where the generated tool's whole-document body is reviewable: there is no
 *   prior version, so the approver reads the document itself rather than
 *   diffing one they cannot see.
 *
 * Deliberately NOT here, regardless of how safe the request would look:
 * `PUT /agentstore/agents/{id}` and `PUT /groupstore/groups/{id}` — the
 * full-document updates that carry a gate of their own
 * (`AgentConfiguration.hitlConfig.toolApprovals`; `AgentGroupConfiguration
 * .hitlConfig` plus each `DiscussionPhase.requiresApproval`). A create can be
 * checked in isolation — "does this new document have a gate" needs no prior
 * state — but a full-document *update* cannot: "was the gate just weakened" is
 * a diff question, and nothing here has a prior version to diff against.
 *
 * `llmstore` writes ARE granted, and are the one exception to that rule: its
 * `Task.toolApprovals` carries a gate too, but the exception is bought by a
 * separate control rather than by an argument (a client-side one — defence in
 * depth behind the server's own check). `gate-guard.ts` refuses any
 * llmstore write that carries the field, or that cannot be shown not to —
 * which converts "was the gate weakened" from an unanswerable diff question
 * into an answerable property of the body alone. Do not grant `llmstore`
 * without that guard, and do not weaken the guard while this stays granted.
 * `escalation-flags.ts` deliberately stays a pure function of the resolved
 * body alone (see its own doc comment), so it cannot answer that question
 * either — extending it to try would mean fetching and comparing prior state
 * from inside a body-shape check, a different mechanism this file does not
 * have. Until a narrower primitive exists (e.g. a patch endpoint that cannot
 * touch `hitlConfig` at all, the same role `updateResourceUri` already plays
 * for repointing one workflow step without replacing the whole document),
 * "modify this agent" is served entirely by the workflow-extension stores
 * above, which is most of what a real request needs and none of what makes
 * this pair different. `POST /groupstore/groups/{id}` (duplicate) stays out
 * for the same document-integrity reason as `PUT`. Also excluded: any
 * schedule verb but disable (creating one is attacker persistence — see
 * above), every `DELETE` (no undo exists in any of these stores), and
 * `POST /agentstore/agents/{id}/signing-keys`, its `/{keyVersion}/supersede`
 * and `/{keyVersion}/revoke`, and
 * `POST /agentstore/agents/{id}/minimum-signature-algorithm/{algorithm}`:
 * all are eddi-admin only on the backend because whoever mints or retires an
 * agent's signing key, or lowers the algorithm it must use, decides what signs
 * as that agent, and the system prompt sends the administrator to the Manager
 * instead.
 *
 * Because `buildToolApprovals` gates every `http.{post,put,patch,delete}:*`
 * unconditionally, anything added here is gated the moment it is added — the
 * failure mode of forgetting to update a pattern list does not exist.
 */
/**
 * Starting a conversation with another agent, and saying something into it.
 *
 * These are POSTs, so they belong in the write set — not because they change any
 * configuration (they do not), but because `grantsWriteCapability` and the whole
 * gate model key off the method. Putting them in `READ_ENDPOINTS` flipped a
 * read-only operator into the write branch of the safety preamble: it lost the
 * "you are read-only" rule and gained the six write rules, describing a
 * capability boundary it was not actually behind. The tests caught it; the
 * lesson is that `READ_ENDPOINTS` means "GETs", not "harmless".
 *
 * The consequence, accepted deliberately: a read-only operator cannot test-drive
 * an agent. That is coherent — it cannot create the conversation record either.
 *
 * Every call here pauses for human approval like any other write. That is the
 * point: sending a message as the admin is a decision they should see, and the
 * agent being tested keeps its OWN gate for anything it then does.
 *
 * Deliberately ABSENT, and they must stay absent: `POST /agents/{id}/resume`
 * (the operator approving its own pauses would be a complete escape from the
 * gate), `PATCH /agents/{conversationId}/state`, `/cancel`, `/endConversation`,
 * `/undo`, `/redo`, and `DELETE …/conversations/{id}` — see
 * `planning/operator-write-scope-plan.md` §5 in the EDDI repo.
 */
const TEST_DRIVE_WRITES = [
  "POST /agents/{agentId}/start",
  "POST /agents/{conversationId}",
  "POST /groups/{groupId}/conversations",
] as const;

export const WRITE_ENDPOINTS: readonly string[] = [
  ...TEST_DRIVE_WRITES,
  "PATCH /descriptorstore/descriptors/{id}",
  "POST /administration/{environment}/deploy/{agentId}",
  "POST /administration/{environment}/undeploy/{agentId}",
  // Starting an agent test run deploys the version under test to the `test`
  // environment (never production) through the same deploy the line above
  // grants, then runs scripted conversations whose tool calls are mocked and fail
  // closed. A write, so it is gated like the deploy it performs.
  "POST /agenttests/runs",
  // Cancelling one stops the run (and deletes its test conversations) — the
  // counterpart of starting it, with the same rights and no request body. Gated:
  // it ends conversations, and a run someone else is relying on is theirs to stop.
  "POST /agenttests/runs/{runId}/cancel",
  "POST /schedulestore/schedules/{scheduleId}/disable",
  "POST /groupstore/groups",
  "POST /administration/agents/setup",
  "POST /administration/agents/setup-api",
  "PUT /workflowstore/workflows/{id}",
  "POST /workflowstore/workflows",
  // The hop that makes every other authoring write actually take effect. EDDI
  // never mutates in place — each PUT writes version + 1 — so editing a rule set
  // produces rules K+1, repointing the workflow produces workflow M+1, and
  // WITHOUT this the deployed agent still references workflow M and runs rules
  // K. The edit is a silent no-op that reads back as success.
  //
  // Safe where a full `PUT /agentstore/agents/{id}` is not: it @Consumes
  // TEXT_PLAIN and its whole body is one bare URI, so it is structurally
  // incapable of carrying a hitlConfig. It prefix-matches the resource
  // reference and produces a new agent version with everything else — the gate
  // above all — copied forward untouched.
  //
  // It does complete a self-ungating chain, which is why `self-guard.ts` exists:
  // the operator could repoint its OWN workflow's LLM step at an llmstore
  // document carrying a permissive Task.toolApprovals and then redeploy itself
  // through the already-granted deploy verb. Editing its own workflow alone is
  // inert (the agent still references the old version); it is precisely THIS
  // endpoint, aimed at its own agent, that would close the loop.
  "PUT /agentstore/agents/{id}/updateResourceUri",
  // The same hop done for the WHOLE edit at once: `{ resourceMappings:[{oldUri,
  // newUri}], redeploy, environment, compatible }` swaps resource references
  // through the agent's workflows and into the agent, saving each document once,
  // and optionally redeploys. It replaces the repoint-workflow / repoint-agent /
  // deploy tail (three approvals and an intermediate version per hop) with ONE
  // approval, and a mapping can name a workflow itself so that a workflow
  // patched in the same batch is picked up rather than overwritten.
  //
  // Safe for the same structural reason `updateResourceUri` is, and tested the
  // same way: the body is pairs of URI strings and nothing else, so it cannot
  // carry a `hitlConfig` or any other agent setting. The backend rewrites only
  // `workflowStep.config.uri` and the agent's workflow list; the agent is the
  // stored document written back with that list replaced, so the gate is carried
  // forward untouched (`AgentCascadeServiceTest` pins this field-by-field). Each
  // pair must be versioned, name the SAME kind of resource, and match a reference
  // the agent really holds, or nothing is written — it cannot retarget a step at
  // a different type of document. The redeploy goes through the normal deploy
  // endpoint, so quota and the vault-grant check apply as for `deploy`.
  //
  // It is the same self-ungating hinge as `updateResourceUri`, aimed at the same
  // target, and is covered the same way: the agent id is a path segment, so
  // `self-guard.ts` blocks it against the operator's own agent. Gated like every
  // write by `http.post:*`.
  "POST /agentstore/agents/{id}/cascade",
  ...WRITABLE_EXTENSION_STORES.flatMap((store) => [`PUT /${store}/{id}`, `POST /${store}`]),
  // Credential-safe partial edits — see PATCHABLE_EXTENSION_STORES. Gated like
  // every other write (`http.patch:*`), and for llmstore only ever approvable
  // through gate-guard.ts.
  ...PATCHABLE_EXTENSION_STORES.map((store) => `PATCH /${store}/{id}`),
  // Agent Health profile save — see HEALTH_WRITES. Gated by `http.put:*`.
  ...HEALTH_WRITES,
  // The ONE channelstore write, by the email control plan v3 §5.4, which
  // narrows the "channelstore writes stay excluded" rule of
  // planning/operator-write-scope-plan.md to exactly this endpoint. It edits
  // nothing but an email integration's sender allowlist and blocklist: it
  // cannot touch targets, credentials, mode or any other key, it refuses a
  // stale `expectedVersion` (409) instead of overwriting a concurrent edit,
  // emptying the allowlist needs an explicit `confirmOpen`, and every change is
  // a new, rollback-able version with an audit entry carrying the reason. Gated
  // like every write (`http.post:*`). The whole-document channel PUT, create,
  // duplicate and delete stay excluded.
  "POST /channelstore/channels/{id}/email-senders",
] as const;

/**
 * The tool-approval gate installed on every operator agent, read_only included.
 *
 * Every write method is gated broadly (`http.post:*` etc.), every read is
 * exempt — the same shape the backend itself documents and recommends
 * (`docs/hitl.md`), so the gate needs no separate maintenance as `WRITE_ENDPOINTS`
 * grows: a pattern addressed by HTTP method covers a new write endpoint the
 * moment it is allow-listed, with no parallel list to remember to update. That
 * is the "enumerate downward" invariant applied to the gate itself — gate
 * broadly, exempt narrowly, so a missed update costs an approval prompt rather
 * than an ungated write.
 *
 * Sent for `read_only` too, where it gates zero real tools — that scope resolves
 * to `READ_ENDPOINTS` alone, so there is no `http.post`/`put`/`patch`/`delete`
 * tool for the patterns to match. It is still installed, and deliberately: it is
 * a REAL, verifiable document, `read_write` reuses the identical config
 * unchanged, and every operator agent this screen has ever created is provably
 * running the same gate shape from day one, not just the ones activated after
 * writes shipped.
 *
 * `timeoutPolicy` is hardcoded to `WAIT_INDEFINITELY` and not exposed as a
 * parameter: the operator must never be configurable into `AUTO_APPROVE`, which
 * would execute a gated write with nobody watching. A per-endpoint override
 * (backend `toolApprovals.rules`) can tighten this later without this function
 * ever being able to loosen it.
 */
export function buildToolApprovals(): import("@eddi/app-kit/lib/api/hitl").ToolApprovalsConfig {
  return {
    requireApproval: ["http.post:*", "http.put:*", "http.patch:*", "http.delete:*"],
    exempt: ["http.get:*"],
    timeoutPolicy: "WAIT_INDEFINITELY",
  };
}

/**
 * Whether the `read_write` scope can be offered.
 *
 * This used to be a four-fact precondition (backend accepts `hitlConfig`, gate
 * verified on every version of the PREVIOUS operator, caller-identity auth, a
 * mounted approval surface) — which made write access a two-step bootstrap:
 * activate read-only, come back, reconfigure. That gated the OFFER on facts the
 * activation pipeline now proves about the operator it is actually creating,
 * which is strictly stronger evidence than a verification remembered from a
 * predecessor agent:
 *
 * - `useActivateOperator` reads the gate back from the just-provisioned
 *   document (`verifyGateInstalled`) — the old "backend accepts hitlConfig" and
 *   "gate verified" facts, proven about the right agent.
 * - `enforceWriteCanaryGate` then proves EMPIRICALLY that a real gated write
 *   pauses, and rolls the whole activation back (undeploy, delete, clear the
 *   config variable) on anything but a clean pause. A first-activation write
 *   grant therefore cannot survive a broken gate — it is refused, not risked.
 * - The approval surface is unconditionally mounted (`ApprovalBanner` renders
 *   whenever a conversation pauses, for every active operator).
 * - Caller-identity is no longer demanded here: on an OIDC deployment,
 *   `authMode: "none"` cannot activate at all (the form blocks it — tool calls
 *   would 401), so every write-capable operator there runs as the caller
 *   anyway; on a no-auth deployment there are no identities to attribute
 *   approvals to in the first place, and refusing writes because of that would
 *   make the scope permanently unreachable exactly where EDDI is being
 *   evaluated.
 *
 * What remains is the one fact activation cannot establish: there must be
 * something to grant. `false` only while `WRITE_ENDPOINTS` is empty.
 */
export function isWriteScopeAvailable(): boolean {
  return WRITE_ENDPOINTS.length > 0;
}

/** Resolve the endpoint list for a scope. */
export function endpointsForScope(scope: OperatorScope): readonly string[] {
  return scope === "read_write"
    ? [...READ_ENDPOINTS, ...WRITE_ENDPOINTS]
    : READ_ENDPOINTS;
}

/**
 * Whether a granted endpoint set contains anything that can change state.
 *
 * Takes the resolved set rather than a scope so the answer describes what was
 * actually granted, not what a scope name implies. `read_write` grants exactly
 * what `WRITE_ENDPOINTS` holds at the time — nothing at all if it were ever
 * emptied — and anything derived from this, the operator's own system prompt
 * above all, must describe that rather than an intent.
 *
 * Fail-safe by construction: only a literal `GET` counts as a read. An entry
 * this function cannot parse, or one using a method nobody updated it for,
 * counts as a write. The failure mode is then an operator told it can change
 * things when it cannot, which costs a needlessly cautious answer — rather than
 * one told it is read-only while holding a tool that is not.
 */
export function grantsWriteCapability(endpoints: readonly string[]): boolean {
  return endpoints.some((entry) => {
    const parsed = parseEndpoint(entry);
    return parsed === null || parsed.method !== "GET";
  });
}

/**
 * Whether the granted endpoints can build a whole new agent from scratch
 * (standard or OpenAPI-spec-backed).
 *
 * Exact membership, not a substring or prefix match on `/administration/` —
 * that directory also holds deploy/undeploy/logs/quotas, none of which create
 * anything.
 */
export function grantsAgentCreation(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return set.has("POST /administration/agents/setup") || set.has("POST /administration/agents/setup-api");
}

/**
 * Whether the granted endpoints let the operator hold a conversation with
 * another agent — start one AND say something into it.
 *
 * Both are required: `start` alone creates an empty conversation and proves
 * nothing, which is exactly the useless half-capability the prompt must not
 * advertise.
 */
export function grantsConversationTesting(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return set.has("POST /agents/{agentId}/start") && set.has("POST /agents/{conversationId}");
}

/**
 * Whether the operator can start a discussion in an agent GROUP.
 *
 * Separate from {@link grantsConversationTesting} because the capabilities are
 * genuinely different and the prompt must describe them differently: an agent
 * can be talked WITH (start, say, read back), while a group can only be STARTED
 * and read — no follow-up, continue or human-input endpoint is granted, and the
 * start answers with a JSON body rather than a `Location` header. Folding the
 * two into one predicate left the prompt advertising a group back-and-forth
 * that no granted endpoint can perform, which is exactly the failure the
 * `grantsAgentCreation`/`grantsAgentModification` split exists to prevent.
 */
export function grantsGroupDiscussion(endpoints: readonly string[]): boolean {
  return new Set(endpoints).has("POST /groups/{groupId}/conversations");
}

/**
 * Whether the granted endpoints can change an existing agent's behavior,
 * outputs, tool wiring, or pipeline — any workflow or writable
 * workflow-extension store's update verb.
 *
 * Checks {@link WRITABLE_EXTENSION_STORES} rather than the full read list, so
 * this predicate tracks what is actually writable by construction instead of by
 * a comment that can rot. That set currently includes `llmstore/llms`, which IS
 * granted and IS reported here — its gate-carrying `Task.toolApprovals` field is
 * neutralised by `gate-guard.ts`, not by withholding the endpoint. Should the
 * store ever leave the writable set, this answer follows automatically.
 *
 * Deliberately silent on `PUT /agentstore/agents/{id}` and
 * `PUT /groupstore/groups/{id}`: neither is ever granted, so checking for them
 * here would just be dead code describing a capability that cannot exist.
 */
export function grantsAgentModification(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return (
    set.has("PUT /workflowstore/workflows/{id}") ||
    WRITABLE_EXTENSION_STORES.some((store) => set.has(`PUT /${store}/{id}`))
  );
}

/**
 * Whether the granted endpoints can land a whole edit in one call — swap resource
 * references through an agent's workflows, repoint the agent and optionally
 * redeploy (`cascadeAgentChanges`).
 *
 * Exact membership: the prompt names this tool and tells the operator to use it
 * instead of the separate repoint and deploy calls, so it may only say so when
 * the tool was generated.
 */
export function grantsAgentCascade(endpoints: readonly string[]): boolean {
  return new Set(endpoints).has("POST /agentstore/agents/{id}/cascade");
}

/**
 * The credential-safe partial-edit endpoints (`PATCH /{store}/{id}`) the granted
 * set contains, in {@link PATCHABLE_EXTENSION_STORES} order.
 *
 * Exact membership, per store, so the prompt names only tools that were
 * generated: a deployment whose spec lacks one (an older EDDI cannot activate
 * at all — see `findMissingEndpoints` — but a hand-edited scope can) must not be
 * told it can patch a store it cannot.
 */
export function grantedPatchEndpoints(endpoints: readonly string[]): string[] {
  const set = new Set(endpoints);
  return PATCHABLE_EXTENSION_STORES.map((store) => `PATCH /${store}/{id}`).filter((entry) => set.has(entry));
}

/** Whether any credential-safe partial edit is granted. */
export function grantsCredentialSafeEdits(endpoints: readonly string[]): boolean {
  return grantedPatchEndpoints(endpoints).length > 0;
}

/**
 * Whether the granted endpoints can inspect a knowledge base — find one by name
 * AND read its configuration.
 *
 * Both are required, for the reason the `descriptors` entry exists at all: a
 * by-id read with no way to resolve a name to an id is a tool the operator can
 * never reach, and a prompt that advertised it would send the model looking for
 * an id nobody gave it.
 */
export function grantsKnowledgeBaseReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return set.has("GET /ragstore/rags/descriptors") && set.has("GET /ragstore/rags/{id}");
}

/**
 * Whether an ingestion run's status can be checked.
 *
 * Separate from {@link grantsKnowledgeBaseReads} rather than folded into it, and
 * the split is the point. The two configuration reads are a complete, useful
 * capability on their own — "which embedding model, which vector store" is
 * answerable without ever touching an ingestion run — so requiring all three
 * would mean a deployment missing this one endpoint got no knowledge-base
 * guidance whatsoever, which is the failure this whole change exists to fix.
 * What the invariant actually demands is narrower: never describe a tool that
 * was not generated. One predicate per claim delivers that exactly.
 */
export function grantsIngestionStatusReads(endpoints: readonly string[]): boolean {
  return new Set(endpoints).has("GET /ragstore/rags/{id}/ingestion/{ingestionId}/status");
}

/**
 * Whether a configured ingestion source's run history can be read.
 *
 * Its own predicate for the same reason as {@link grantsIngestionStatusReads}:
 * each is a separate sentence in the prompt, and a sentence may only appear
 * when its tool was generated.
 */
export function grantsIngestionRunReads(endpoints: readonly string[]): boolean {
  return new Set(endpoints).has("GET /ragstore/rags/{id}/sources/{sourceId}/runs");
}

/**
 * Whether the operator can connect an EXISTING knowledge base to an agent.
 *
 * That is not a knowledge-base write — nothing in the `rag` store changes — but
 * two authoring writes the operator already holds: the workflow gains an
 * `eddi://ai.labs.rag` step, and the LLM task names the knowledge base. Both are
 * required, plus the reads that resolve a name to an id and version; with only
 * one of the writes the binding is half-made and retrieves nothing, which is
 * exactly the silent failure the prompt teaches the operator to diagnose.
 */
export function grantsKnowledgeBaseBinding(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return (
    grantsKnowledgeBaseReads(endpoints) &&
    set.has("PUT /workflowstore/workflows/{id}") &&
    set.has("PUT /llmstore/llms/{id}")
  );
}

/**
 * Whether the conversation-rating reads are granted — the list, the summary and
 * the attention count. One predicate for all three: the prompt's ratings section
 * uses each of them, and a section describing a read the agent lacks would send
 * the model calling a tool that does not exist.
 */
export function grantsRatingReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return set.has("GET /ratings") && set.has("GET /ratings/summary") && set.has("GET /ratings/attention-count");
}

/**
 * Whether the alert reads are granted — the inbox, its open count and the
 * rules. One predicate for all of them: the prompt's alerts section uses each.
 */
export function grantsAlertReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return (
    set.has("GET /alerts/events") &&
    set.has("GET /alerts/events/unacknowledged-count") &&
    set.has("GET /alerts/rules") &&
    set.has("GET /alerts/rules/{ruleId}")
  );
}

/** The price-catalog reads the prompt's cost section uses. */
const MODEL_PRICE_READS = [
  "GET /administration/model-prices",
  "GET /administration/model-prices/resolve",
  "GET /administration/model-prices/unpriced",
] as const;

/**
 * Whether the price-catalog reads are granted — the catalog, a model's resolution
 * and the unpriced sightings. One predicate for all three, as for the ratings.
 */
export function grantsModelPriceReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return MODEL_PRICE_READS.every((entry) => set.has(entry));
}

/** Whether a standing team's handoff intake inbox can be read. */
export function grantsTeamHandoffReads(endpoints: readonly string[]): boolean {
  return new Set(endpoints).has("GET /groupstore/groups/{groupId}/workspace/handoffs");
}

/** The team-learning reads the prompt's learning section uses. */
const TEAM_LEARNING_READS = [
  "GET /groupstore/groups/{groupId}/outcomes",
  "GET /groupstore/groups/{groupId}/workspace/backlog/due-reviews",
] as const;

/** Whether a team's outcomes and due bet reviews can be read. */
export function grantsTeamLearningReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return TEAM_LEARNING_READS.every((entry) => set.has(entry));
}

/** The team-lesson reads the prompt's lessons section uses. */
const TEAM_LESSON_READS = [
  "GET /groupstore/groups/{groupId}/lessons",
  "GET /groupstore/groups/{groupId}/lessons/shared",
  "GET /groupstore/groups/{groupId}/lessons/history",
  "GET /groupstore/groups/{groupId}/lessons/consolidation",
] as const;

/** Whether a team's lessons, shared lessons, consolidation history and state can be read. */
export function grantsTeamLessonReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return TEAM_LESSON_READS.every((entry) => set.has(entry));
}

/** The team-budget reads the prompt's budget section uses. */
const TEAM_BUDGET_READS = [
  "GET /groupstore/groups/{groupId}/budget",
  "GET /groupstore/groups/{groupId}/budget/history",
  "GET /administration/team-budgets",
] as const;

/** Whether the team-budget reads are granted — one team, its history, several teams. */
export function grantsTeamBudgetReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return TEAM_BUDGET_READS.every((entry) => set.has(entry));
}

/** The oversight reads the prompt's oversight section uses. */
const OVERSIGHT_READS = [
  "GET /hitl/analytics/summary",
  "GET /hitl/autonomy",
  "GET /hitl/autonomy/{agentId}/category",
  "GET /hitl/samples/pending-count",
] as const;

/**
 * Whether the HITL oversight reads are granted — the analytics summary, the
 * earned-autonomy states, one category's evidence and the sample count.
 */
export function grantsOversightReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return OVERSIGHT_READS.every((entry) => set.has(entry));
}

/**
 * Whether the Agent Health reads are granted — usage, the report, its series,
 * the version compare, the session drill-down, the outcome suggestions, the
 * portfolio, the profile, the presets and the report-link list. The prompt's
 * health section names all eleven, so it is shown only when every one is held.
 */
export function grantsHealthReads(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return HEALTH_READS.every((entry) => set.has(entry));
}

/** Whether a knowledge base's recorded and configured embedding space can be compared. */
export function grantsVectorSpaceReads(endpoints: readonly string[]): boolean {
  return new Set(endpoints).has("GET /ragstore/rags/{id}/vector-space");
}

/**
 * Whether a knowledge base can be re-embedded. Never granted today; the prompt's
 * "you cannot start a re-embed" line is derived from it rather than asserted.
 */
export function grantsReembed(endpoints: readonly string[]): boolean {
  return new Set(endpoints).has("POST /ragstore/rags/{id}/reembed");
}

/**
 * Whether the Agent Health write is granted — the profile save. The prompt's
 * health-writes lines name it.
 */
export function grantsHealthWrites(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return HEALTH_WRITES.every((entry) => set.has(entry));
}

/** Whether an upload source's stored files can be listed. */
export function grantsIngestionFileReads(endpoints: readonly string[]): boolean {
  return new Set(endpoints).has("GET /ragstore/rags/{id}/sources/{sourceId}/files");
}

/**
 * Whether the granted endpoints can change a knowledge base — create or edit a
 * configuration, or ingest a document into one or delete one from it.
 *
 * Currently always `false`; it exists so the prompt's "you cannot author one"
 * sentence is derived rather than asserted. If a RAG write is ever allow-listed,
 * the prompt stops claiming the opposite on its own.
 */
export function grantsKnowledgeBaseAuthoring(endpoints: readonly string[]): boolean {
  const set = new Set(endpoints);
  return (
    set.has("PUT /ragstore/rags/{id}") ||
    set.has("POST /ragstore/rags") ||
    // The duplicate verb. A copy of a knowledge base is a NEW knowledge base,
    // so an operator holding this can create one — omitting it would leave the
    // prompt appending "you cannot create a knowledge base" to an agent that can.
    set.has("POST /ragstore/rags/{id}") ||
    set.has("POST /ragstore/rags/{id}/ingest") ||
    grantsReembed(endpoints) ||
    set.has("DELETE /ragstore/rags/{id}/documents")
  );
}

/**
 * Build the `endpoints` filter string for `setup-api`.
 *
 * The backend splits on commas and trims, so a comma-joined list is the wire
 * format.
 */
export function buildEndpointFilter(scope: OperatorScope): string {
  return endpointsForScope(scope).join(", ");
}

/** Parse `"GET /a/{b}"` into its method and path template. */
export function parseEndpoint(
  entry: string,
): { method: string; path: string } | null {
  const match = /^([A-Z]+)\s+(\/\S*)$/.exec(entry.trim());
  if (!match) return null;
  return { method: match[1]!, path: match[2]! };
}
