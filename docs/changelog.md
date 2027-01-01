# EDDI Ecosystem — Working Changelog

> **Purpose:** Living document tracking all changes, decisions, and reasoning during
> implementation. Updated as work progresses, newest first.

## How to Read This Document

Each entry records:

- **Date** — what changed and why
- **Repo** — which repository and branch was modified
- **Decision** — key design decisions and their reasoning
- **Files** — the files touched

## Where to Add an Entry

**Not here.** Write your entry as a new file in
[`changelog.d/`](changelog.d/README.md) — `YYYY-MM-DD-<slug>.md`, with the slug
unique to your branch — and leave this file alone. The same goes for the two
running registers at the bottom: their rows ride along in the fragment, in a
fenced `decision-log` or `regression-note` block.

Entries used to be inserted at the top of this file, and the registers appended
to at the bottom. Both are a fixed point in a shared file, which git cannot
merge: with several PRs open, every one of them conflicted with every other over
a document that had nothing to do with the code under review. A fragment is a new
file under a name no other branch picks, so the same two PRs merge without
touching each other.

`.github/workflows/changelog-collate.yml` runs nightly, merges the fragments in
here **by date** — a PR that stayed open for weeks lands among its
contemporaries rather than on top — trims this file back under its rotation
target, and opens a PR. Until that PR merges, `changelog.d/` holds the newest
history, so read it alongside the top of this file. To do it by hand:

```bash
python scripts/collate-changelog.py   # fragments -> this file
python scripts/rotate-changelog.py    # this file -> docs/changelog/<YYYY-MM>.md
```

This file holds only recent work and is capped at **250 KB** —
`ChangelogRotationTest` fails the build if it grows past that. Rotation runs at a
lower threshold than the cap, trimming back to **200 KB** whenever the file is
over that, so the session whose entry tips it over is not the one made to rotate
it. Rotation moves the oldest entries into `docs/changelog/<YYYY-MM>.md` by date,
adds one `../` to the relative links it moves (an archive sits a directory deeper
than this file) without touching the ones inside code spans, and regenerates both
the Archive table below and the changelog list in [`SUMMARY.md`](SUMMARY.md) from
what is on disk. Do not raise the cap.

The single file this replaced had reached 1.9 MB — roughly half a million tokens —
which neither a reader nor an agent's context window could usefully hold.

## Archive

| Period | Entries | Size |
|---|---|---|
| [December 2026](changelog/2026-12.md) | 358 | 1532 KB |
| [November 2026](changelog/2026-11.md) | 404 | 2585 KB |
| [October 2026](changelog/2026-10.md) | 267 | 1282 KB |
| [September 2026](changelog/2026-09.md) | 223 | 1268 KB |
| [August 2026](changelog/2026-08.md) | 213 | 845 KB |
| [July 2026](changelog/2026-07.md) | 147 | 648 KB |
| [June 2026](changelog/2026-06.md) | 26 | 67 KB |
| [May 2026](changelog/2026-05.md) | 34 | 76 KB |
| [April 2026](changelog/2026-04.md) | 104 | 220 KB |
| [March 2026](changelog/2026-03.md) | 59 | 184 KB |

The two running registers — **Decision Log** and **Regression Notes** — live at the
bottom of this file. Only their newest rows stay here: rotation moves older ones
into the same monthly archives, under headings of the same names.

---

## 🧹 fix(changelog): rotation also moves old register rows, so the nightly job can run again (2026-12-28)

**Repo:** EDDI (`fix/changelog-register-rotation`)

### What changed and why

The nightly collation failed with "The newest entry alone exceeds the target". The newest entry
was about 3 KB; the real cause was the two running registers, which rotation never touched and
which had grown past the whole 200 KB target together with the header.

- `scripts/rotate-changelog.py` now moves the oldest register rows, by date, into
  `docs/changelog/<YYYY-MM>.md`, under headings of the same names. Each register keeps up to an
  eighth of the target (25 KB). Only single-line rows that lead with a real date move.
- The size check uses the text about to be written, including the regenerated Archive table, so
  a second run changes nothing.
- The error now reports the header, register and newest-entry sizes, and writes nothing.
- `scripts/collate-changelog.py` removes one `../` from links in register rows, as it already
  does for entries. No existing row had a relative link.

**Files:** [`rotate-changelog.py`](../scripts/rotate-changelog.py),
[`collate-changelog.py`](../scripts/collate-changelog.py),
[`changelog_common.py`](../scripts/changelog_common.py),
[`ChangelogRotationScriptTest.java`](../src/test/java/ai/labs/eddi/docs/ChangelogRotationScriptTest.java)

---

## fix(logging): log lines flagged by code scanning are sanitized (2026-12-28)

**Repo:** EDDI (`fix/code-scanning-alerts`)

All 31 open code scanning alerts were checked against the code before 6.8.0.

**What changed and why:**

- The values in the 20 lines flagged as `java/log-injection` go through `LogSanitizer.sanitize`. The console was already protected by `LogCaptureFilter`; a file or syslog handler that an operator adds is not. Only log text changes.

**Decisions:**

- Nine CodeQL alerts were traced and dismissed as false positives, each with its reason on the alert. One of them, the page counter in `DictionaryStore.readExpressions` (`java/tainted-arithmetic`), was first taken for an endless loop with `limit=0`. It is not one: `ResultManipulator.limitEntities` turns 0 into the list size, so the second page is empty and ends the loop.
- Two Scorecard alerts stay open and do not block the release: the npm package in the optional MCP sidecar image is pinned by version and not by hash, and the branch protection of `main` is not the strictest possible.

---

## 🐛 fix(tools): results that are not complete are not cached (2026-12-27)

**Repo:** EDDI (`fix/incomplete-tool-results-not-cached`)

Follow-up to the tool result cache changes of `fix/delegation-and-group-scope`. For HTTP-call and A2A tools it matters only where a task opted them into caching with `toolCacheScopes`; nothing needs configuration.

- A `forEach` HTTP call with failed items is no longer cached, so the next call tries again. The model, the metrics and the quotas see its `207` as before: the tool run signals it with `ToolExecutionService.RanIncompletely`, which only the result cache acts on. Counting `207` as a failed call was not taken, because part of the work was done and is paid for.
- The failure texts of an A2A call now start with `Error:` (`Error: A2A agent returned HTTP 503`), and a weather answer that cannot be read is a `ToolFailureException`. Both are failed calls everywhere: not cached, seen by the repeat guard and shown as `error` in the `tool_result` event.
- An A2A task without a final answer (still working, needs more input or authentication) is not cached either, by the same signal: the next call asks the peer again instead of repeating that text for the TTL. It stays a successful call for the model, the metrics and the quotas.
- **A remote tool's answer does not decide whether its call is counted by `toolQuotas`.** An A2A call keeps its count once its request was sent, also when the peer answers with an HTTP error, a JSON-RPC error, a failed task or something unreadable. Only a call that sent nothing gives it back (a refused credential or target, a connection that was never made). An MCP call keeps its count once the server answered, with a result or an error result. A reply that reads like EDDI's own "not executed" (`{"status":"NOT_EXECUTED"}`, `{"status":"DENIED"}`) reaches the model as `The remote tool answered: …` and counts as a call that ran, for the repeat guard too; what EDDI writes itself is read as before. HTTP-call tools keep their documented rule: a status other than 2xx gives the count back.
- The refusal of an A2A call with files under an email sender role's tool ceiling starts with `Error:`, as the plain call's does. A file call whose connection was never made is no longer recorded as sent.

### Numbers that change: tool success and failure counters

- `eddi_tool_execution_failure_total` now also counts a failure the tool **returned** (a text starting with `Error:`, an HTTP call's `{"error": …}` or a status other than 2xx). Until now these were in `eddi_tool_execution_success_total`, while the `tool_result` event and the trace already showed an error. The counter, the `execute_tool` span (`error.type=tool_error`) and the event now read one classification (`ToolOutcomeClassifier`). A result that says the call did not run is in neither counter.
- After the upgrade the failure rate on the dashboards rises and the success rate falls by these calls, with no change in how the tools behave. The `EddiToolFailureRatio` alert can fire for a tool that often answers 404; exclude such a tool by its `tool` label. Agent Health is not affected: it reads the trace.

---

## Vault and MCP sessions: when a check cannot be made (2026-12-27)

**Repo:** EDDI. **Branch:** `fix/vault-grant-check-failures`. Follows the vault binding and API session checks.

### What changed

- Whether a store keeps vault metadata is now a property of the store
  (`ISecretPersistence.keepsMetadata`), no longer concluded from what was read. MongoDB and
  PostgreSQL both keep it, so in `auto` every secret is refused whenever the tag key cannot
  be had: the database does not answer, the key or the master key check does not open, or a
  metadata entry holds no text. The message names which of these it is and what to do. A
  server that has loaded the key keeps checking with it through a database failure.
- A MongoDB document with fields of another type is one marked and refused secret instead of
  a failed listing. PostgreSQL treats a list it cannot parse the same way.
- Whenever a row is handed out without a check (`off`, or a store that keeps no metadata) the
  log says so once with the reason.
- `adopt-master-key` tags what is stored once, returns it, and opens no new acceptance
  window. A server whose key is not the stored one writes neither the record nor tags over
  the new ones.
- A provisional claim on a session of the older MCP transport ends with its request and after
  a minute at the latest, and an accepted message takes over nobody else's session.
- `PUT …/grant` is audited (`vault.grant.update`) with the actor and both lists before and
  after. Cached copies are dropped before an entry is written, so a slow ledger delays no
  revocation; the entry is written also when dropping them fails.
- A grant edit that ends after its host list was written, for whatever reason, drops the clients
  built under the old list. The `409` for a changed agent list tells with `hostsWritten` whether the
  hosts were written, and passes on the warning about a missing ledger entry. The Manager's access
  dialog follows it: a host edit that was not written stays in the dialog and is sent again.
- `adopt-master-key` also completes when the record of the upgrade period is damaged, and writes a
  sound one.
- The Manager's access dialog says when stored destinations could not be read and were left
  out, and saves "no restriction" for such a secret only when that is chosen.
- Storing a value for a space secret whose grant awaits confirmation works and says so in the
  warnings header. Agent setup and `POST …/grant/agents/{agentId}` answer such a secret with
  the reason and the way to confirm it instead of an internal error.
- Inside the upgrade period a tag that cannot be written no longer fails the read that the
  period allows; the row is tagged at a later read or pass.
- `grantsNeedConfirmation` in the answer of `adopt-master-key` follows from the stored secrets,
  so repeating an interrupted adoption still says what is left to confirm.
- Confirming grants needs the key the vault stores now. A server whose key was replaced answers
  `409` and asks for its restart instead of writing tags the other servers refuse.
- An acceptance window opens only when there is no record, no secret carries a tag and the
  server has not read a record before. A record that cannot be read opens none. A window opened
  on a vault that holds secrets is a `[SECURITY]` warning in the log.
- An accepted message on the older MCP transport leaves another account's provisional claim and
  its remaining time as they are.
- Storing an existing secret again with lists is audited as a grant edit, for the vault and for a
  space. Each entry holds the lists its own write replaced and stored, which both stores now return
  from the write. A write whose outcome is unknown is recorded as attempted, with the lists asked for.
- A grant edit or confirmation whose entry the audit ledger does not take stays in effect. The entry
  goes to the log (`[SECURITY]`, as JSON, each list cut by itself when it is very long), `eddi_vault_grant_audit_lost_total` counts it (attempts with an unknown outcome included) and the answer has a
  warning.
- Storing a secret, or its host list, with an unknown outcome drops the cached copies on every server,
  since the write may be stored. A failure to drop them does not replace the original error.
- `adopt-master-key` makes sure a record of the upgrade period exists before it replaces the key, so an
  adoption that is interrupted opens no acceptance window later.
- The Manager's Workspaces page shows the warning that comes with a stored space secret, as the Secrets
  page does.
- Agent setup names the vault's reason and the repair call to administrators only; other callers
  are told to ask an administrator to confirm the key.
- The messages for a damaged salt, master key check and system value name the entry and how to
  repair it, and a damaged marker left over from a finished salt migration is removed at the start.
- The Manager's access dialog asks for "no restriction" to be chosen also when a secret awaiting
  review has no destinations.
- Both stores' guarded writes agree that a list holding `null` is neither an absent nor an
  empty list.

### Design decisions

- **Refuse, say why, and recover without help where possible.** A database that does not answer ends by itself and is
  reported as that. A damaged key or record names the call that repairs it (`adopt-master-key`, `accept-stored-grants`,
  or storing the secret again).
- **A new installation and an upgrade are as before.** Secrets from before the tags are accepted during the upgrade period;
  only a key or record that is there and cannot be used is a reason to refuse.
- **One damaged row never blocks the others.** It is marked in the list and refused alone.

### Upgrade

Finish the upgrade on all servers before adopting a master key: a server of the earlier release opens a new acceptance
window when it adopts one.

Before putting a database back to a copy from before the upgrade, stop every server. A server that keeps running refuses
the untagged secrets until `accept-stored-grants`; earlier it opened a new acceptance window by itself.

---

## API calls: values in the request path are checked for dot segments (2026-12-26)

**Repo:** EDDI. **Branch:** `fix/request-path-and-helm-credentials`.

### What changed

- A value substituted into the path of an API call is percent-encoded, dots included. The rendered path is now also checked: a segment that contains a value and reads `.` or `..` after decoding once is refused, also when the value brings its own separator (`a/../b`), a `;…` parameter, a blank at the end, a NUL character, a `?` or a `#`, and the request is not sent. RFC 3986 section 6.2.2.2 lets a server decode unreserved characters before it removes dot segments, so encoding alone does not settle how such a segment is read.
- The check covers values put together (`{a}{b}`, `.{a}`) and runs on the rendered path, before `${vars:…}` and `${vault:…}` are resolved. It sits where the path is rendered, which the approval preview, the call itself, retries, `forEach` items and batches share.
- Values such as `6.2.0`, `..name` and `a..b` arrive unchanged. Dot segments written by the author, also in an `{#if}` section, or in a global variable stay allowed.
- The keys of a map (`{#each m}{it.key}{/each}`) are percent-encoded in the path like its values, and `{m.get(k)}` finds a value by the key it gave.
- An LLM tool call gets the refusal as its result and the turn goes on; it is counted in `eddi.httpcalls.tool.argument.refused` with `reason=path`. A call triggered by a behavior rule fails its step like any request that cannot be built; the reason is in the server log, and the task error only says that the call was not sent.
- See [Values in the request path](httpcalls.md#values-in-the-request-path).

**Files:** [`RenderedPathSegments.java`](../src/main/java/ai/labs/eddi/modules/apicalls/impl/RenderedPathSegments.java), [`ApiCallExecutor.java`](../src/main/java/ai/labs/eddi/modules/apicalls/impl/ApiCallExecutor.java), [`ToolArgumentBodyEscaper.java`](../src/main/java/ai/labs/eddi/modules/apicalls/impl/ToolArgumentBodyEscaper.java).

### Design decisions

- Refused, not rewritten: no spelling of `..` is read as a plain name by every server.
- One round of decoding: the value `%2E%2E` is sent as `%252E%252E` and is the text `%2E%2E` for the server.
- The author's dots and the edges of expressions are marked in the template before it is rendered, so what came from a value is known instead of guessed by comparing texts. Dots written inside an expression (`{id ?: '..'}`) count as the value's.
- An empty value is unchanged (`/agents/{id}` gives `/agents/`). Only literal dots next to an empty value (`.{a}`) count, because the segment that is sent is a dot segment.

---

## Helm chart 3.3.3: the login of an external PostgreSQL is escaped (2026-12-26)

**Repo:** EDDI. **Branch:** `fix/request-path-and-helm-credentials`.

### What to do after upgrading

| If you run | Do this |
|---|---|
| The chart with `eddi.datastore.externalJdbcUrl`, and `externalJdbcUsername` or `externalJdbcPassword` is written pre-escaped (a backslash as `\\`, or `$${`) | Write the plain value, as PostgreSQL has it, before the upgrade. Otherwise EDDI's database logins fail |
| The same, and one of the two is an expression such as `${NAME}` that EDDI expanded | Write the value itself, or use `eddi.existingSecret`. The chart now treats the text as the login |
| Any other values file | Nothing. A value without a backslash, `${`, a line break or a blank at its start or end renders as before |

### What changed

- `eddi.datastore.externalJdbcUsername` and `externalJdbcPassword` go through `eddi.propertyValue`, the helper that the in-chart PostgreSQL and NATS logins already use. A backslash or `${` in them now reaches EDDI as written. Both stay required.
- The helper now also writes U+0085, U+2028, U+2029 and a blank or tab at the end of a login as `\uXXXX`, for the in-chart logins too. YAML reads the first three as line breaks, and the last got lost in the render.
- `values.yaml` says to put these logins in quotes, because YAML reads an unquoted `12345678` as a number.
- Images up to 6.7.1, the chart's default among them, still change a login that holds `$$` or `\$`, or a backslash together with `${`. `values.yaml` says so: with such an image, use another password or supply the properties file in `eddi.existingSecret`.
- `eddi.vaultMasterKey` is rendered as before, because escaping it would change the effective key of existing installs. `values.yaml` now says to percent-encode special characters in `externalConnectionString`.
- The chart lint in CI renders an external login with special characters.

**Files:** [`secret.yaml`](../helm/eddi/templates/secret.yaml), [`Chart.yaml`](../helm/eddi/Chart.yaml), [`values.yaml`](../helm/eddi/values.yaml), [`ci.yml`](../.github/workflows/ci.yml).

### Design decisions

- A patch version: the chart keeps a major for a values file that no longer renders, and every values file still renders.

---

## Approvals: only credential names hide an argument, and one redaction pass per call (2026-12-26)

**Repo:** EDDI. **Branch:** `fix/request-path-and-helm-credentials`.

### What changed

- An approver of a tool call now sees the values of arguments whose name has a credential word but is clearly about something else: `tokenAddress`, `passwordless`, everything below `secretary`, and a number under a token count such as `max_tokens` that holds no other credential word. They were shown as `<REDACTED>`.
- Every other name with a credential word still masks its value (`accessToken`, `api_key`, `passwordHash`, `passwordAdmin`), a `…Url` too, because such addresses often carry a login or a signature, and so does one with letters outside ASCII or with a second credential word (`passwordForTokenAddress`). Values that look like a secret by themselves stay masked under any name.
- This holds in every approval view, the request preview included. Copies that are stored for later (the tool trace of a turn, audit samples, agent test records, recorded request bodies) mask the value under every name with a credential word, as before: nobody decides about them, and they stay. `SecretRedactionFilter.isCredentialFieldName` is unchanged for its other callers.
- `HitlToolCallPreview.shown(call)` returns the shown text, whether the call is too large or malformed to be shown, and why, from one redaction pass. Reading the approval status parsed and redacted each pending call's arguments several times. The results are the same.
- See [pauseDetails shape](hitl.md#pausedetails-shape).

**Files:** [`JsonArgumentRedactor.java`](../src/main/java/ai/labs/eddi/secrets/sanitize/JsonArgumentRedactor.java), [`HitlToolCallPreview.java`](../src/main/java/ai/labs/eddi/engine/hitl/HitlToolCallPreview.java).

### Design decisions

- The words that make a name be about something else (`address`, `name`, `type`, `count` and similar) are a closed list, so an unknown name masks its value. `id` is not on it, because in some products a token id or secret id is the credential.
- The rule only takes masking away where the text filter would not mask either, so the redactor is still never weaker than that filter.

---

## Connections, vector stores and channel identities: checks made earlier, and said earlier (2026-12-25)

**Repo:** EDDI. **Branch:** `fix/connection-and-store-checks`.

A set of checks that were made too late, or not for every way in, each with the notice that tells the person concerned before a chat fails.

### What changed

- **Vector-store hosts are judged as the address that is dialled.** An IPv6 host and its port were joined without brackets, so the address check read a different address than the client connected to. Every `host:port` in `EmbeddingStoreFactory` is now built by one helper that brackets an IPv6 literal, for pgvector, Qdrant and a MongoDB `proxyHost`, and for the destinations a host-restricted secret is checked against (IPv6 hosts used to be refused there as unparseable).
- **A MongoDB vector store checks the hosts it finds by itself.** The check covered the hosts written in the connection string. The hosts an SRV record names and the members a replica set reports are now checked as the client resolves them, for the port it dials: the name is looked up once for all ports of the host, every address of the answer is judged, and the driver connects to exactly those addresses (`OutboundTargetPolicy.resolveValidatedHost`).
- **A knowledge base's store grant is asked before anything is opened.** Removing a pgvector knowledge base, and the vector-space check before retrieval, document search and ingestion, read the table's catalogue first and asked the vault grant afterwards. The grant now comes first on every path.
- **Saving a knowledge base needs membership of the spaces it names** (workspaces enforced): create, update and duplicate answer `403` for a `${vault:<tenant>/…}` or `${vars:<tenant>/…}` of a space the caller is no member of. The same for a channel integration's `platformConfig` (Slack `botToken` and `signingSecret`, a webhook's signing secret), without `platformConfig.connection`.
- **A delete never connects where it may not, and says what it left.** A delete or erasure whose store secret is not granted to knowledge-base work, or whose caller is no member of the store secret's space, completes without opening the store. The answer of a knowledge-base delete keeps its status and carries `{"warnings": […], "code": "VECTORS_LEFT_BEHIND"}` with the store, the table or collection and the tag of the entries. For a missing grant the removal is recorded (for the whole knowledge base after a permanent delete or an erasure, with a keyed token of the person instead of their id) and made by itself once the grant is opened (the answer asks to narrow it again afterwards), in the store it was recorded for: when the store's parameters lead elsewhere by then, the removal waits until they are restored. When the vault or the stored grant could not be checked, the removal is recorded and retried in the same way, and the answer asks an administrator to look at the secret's access list, not to open the grant. A GDPR erasure answers differently from a delete: `207` with the knowledge base in `outstanding` (next entry), and in `reviewItems`, until then. For a missing membership nothing retries: it is written to the log and to the audit ledger (`LEFT-BEHIND`), and after a permanent delete of a personal knowledge base it is on record until an administrator repeats that delete, which removes the vectors and drops the record, also when another removal of the knowledge base still waits for the grant. When the store's parameters cannot be expanded, that permanent delete answers `503` and puts nothing on record. Whether a deletion may open the store is decided by the very store parameters the removal then uses, expanded once. A permanent delete of a personal knowledge base whose store is unreachable still answers `503`; every other delete completes and says that it could not be checked what is left. A delete that judges no removal on record (its caller may not open the store, or the knowledge base was deleted before) says when one is still to come.
- **An erasure says what is still stored.** `GdprDeletionResult` has a new list `outstanding`: data of the person whose removal is on record and still to come. While it is not empty the erasure is not `complete`: REST answers `207`, the MCP tool `partially_completed`, and the Manager's erasure page lists the items. What the erasure of a person's email identities leaves outstanding is part of it, also when a step fails for another part of the data. A repeated erasure names the item again until the vectors are gone: the removal's record keeps a keyed token of the person (`erasure_token` / `erasureToken`), which goes with the record. Every removal owed for a personal knowledge base is recorded with that token, from the configuration it is about, so a removal that an ingestion run records after the erasure is named too, and so are vectors a permanent delete had to leave. Each item says what it waits for: the vault grant, an administrator, or the next retry. A run that ends while its owner is being erased takes back what it wrote, although the source is still listed; when the source's state cannot be invalidated first, or the configuration cannot be read, the removal is put on record instead, and the retry invalidates the state before it removes vectors. When the database takes neither, the server log has an `ERROR` and no answer can name those vectors, see "What no answer can show" in [GDPR compliance](gdpr-compliance.md). A run of a personal knowledge base starts only once its owner's token could be derived (`409`, or a skipped scheduled run, until the database answers). A source's removal whose record carries no token, from an earlier version or because the token could not be derived, is listed in `reviewItems` once nobody is named by the knowledge base any more. The erasure holds a knowledge base before it removes anything or puts a removal on record, so a removal made later never meets newer content. The cascade still runs to its end.
- **A whole knowledge base's removal is one operation against one store.** The attempt, its record and the clean-up of the table use one expansion of the store's parameters; a retry holds a claim and looks the record up again under it, and an accepted ingestion asks once more before it writes.
- **Deleting without the vector store finishes EDDI's own part.** Uploaded files that could not be deleted are put on record and deleted by a retry that opens no store.
- **Embedding model and store caches do not keep a client built across an invalidation.** A secret rotated while a client was being built could leave the client with the old secret in the cache.
- **Deploying needs use access to every connection the agent names** (workspaces enforced). The `403` lists all connections concerned at once. The deployment preflight reports it as a blocking notice.
- **People's own accounts are used only by an approved agent.** A `PER_USER` or `CALLER_SUPPLIED` connection resolves only from an agent version and workflow version saved by `eddi.caller-identity.author-roles`, the rule `${caller:token}` already has. New: `GET /agentstore/agents/{id}/personal-accounts` (what an approval vouches for) and `POST /agentstore/agents/{id}/personal-accounts/approval` (one call that re-saves the unmarked workflows and the agent as new versions, moves their descriptors on, and says `approved: true` with the version, and in `deployable` whether it can be used yet, when something failed after the agent was stored); `mayApprove` in the former says whether the caller holds a role that approves, which the Manager's dialog goes by; the preflight notice `PERSONAL_ACCOUNTS_NEED_APPROVAL`; the same warning on a deploy (`X-Eddi-Warnings`, `warnings`); a `[PERSONAL-ACCOUNT]` startup warning listing the agents concerned. A turn one agent starts in another keeps the caller's credentials only when the calling chain meets this rule as well as the one for `${caller:token}`. New refusal `NOT_PERMITTED` (`403`), with a sentence for the chat user that names no setting. Among the agent's other workflows, one no author saved counts when it names a connection, written out or through a global variable (`${vars:…}`, also a nested one); variables are read at each check. The credential of an MCP server or an A2A peer is bound when the turn starts, so changing the variable behind it takes effect with the next turn, not in a call later in the same one. When a configuration cannot be read at the moment, the call is refused with "could not be checked, try again"; that is not remembered, and no approval is asked for.
- **Your own account in your own agent works without approval.** Agent and workflow versions record who saved them (`savedBy`, store-owned). A `PER_USER` call goes through when the authenticated user of the conversation saved the agent version and every workflow version no author saved, so building and trying out an agent is not blocked.
- **"Without linked accounts" stays with the work.** Whether a turn may use people's own accounts is decided where it is started, also when no caller is signed in then, and applies on the thread the turn runs on. The answer is kept with the turn (`turn:credentialsWithheld` on the step, seen only in a detailed conversation view), so the resume after an approval and a self-continuation follow it (one that waited in the queue is decided again over the conversation it then runs on); a rerun of that step runs without linked accounts too, whoever asks for it, also when the first run failed, while the person's next message is an ordinary turn; undo and redo move the mark with its step. It is kept as well with a check-back it books (schedule metadata `credentialsWithheld`, which an edit cannot clear), with its dead letter, and with a group discussion it starts or continues (`credentialsWithheld`). Records without it are judged as before. A server of the earlier version does not write or read it.
- **The ingestion of a single document into a personal knowledge base leaves a record too.** When the knowledge base was erased, deleted or moved meanwhile and the written chunks cannot be taken out again, the removal is put on record with the owner's token, retried, and named in the erasure's `outstanding`. It removes the chunks of that ingestion only. If it cannot be recorded, the server log has an `ERROR` naming the knowledge base. Nothing is written while the owner's token cannot be derived. An earlier server leaves such a record owed.
- **An approval says everything it vouches for, and is all or nothing as far as it can be.** The assessment, the approval's answer and the Manager say when the agent also forwards the sign-in token (`alsoForwardsSignInToken`), because the same mark releases it. The approval checks every workflow before writing; a write that fails afterwards is reported with the workflows already saved again, and repeating it saves nothing twice.
- **Saving a configuration that names a personal-account connection warns** (API calls, MCP calls, language-model tasks) when the saver holds no author role: `X-Eddi-Warnings: PERSONAL_ACCOUNTS_NEED_APPROVAL` and a `warnings` sentence. Never a refusal.
- **The Manager asks where a deployment is started.** A blocking preflight notice stops the deploy with its reason and next step. For an unapproved agent with personal accounts a dialog shows what an approval vouches for; an administrator approves and deploys the approved version, anyone else copies a request for an administrator, and both may deploy as it is. Nobody approves what could not be loaded: the dialog says so and offers a retry. The same version is not asked about twice. Deploy warnings, the knowledge-base "vectors left behind" sentences and the Slack "workspace unconfirmed" warning are shown as warnings that stay until dismissed.
- **An erased personal knowledge base is never used again.** It has no owner, so saving it, uploading and running a source answer `403`, and the message now says why and to create a new knowledge base. A late removal therefore meets no newer content. An ingestion accepted just before the erasure ends with `REMOVAL_OWED`.
- **A legacy Slack connector's workspace counts too** when an integration is saved: serving the workspace of a deployed agent's connector token needs edit access to that agent. Edit access is checked first, so Slack is asked only about the connectors of agents the caller may not edit.
- **A Slack user id always carries its workspace.** An integration without `platformConfig.teamId` takes the workspace from its bot token (`auth.test`); `slack:<user>` is no longer produced. The rule that another integration's workspace may not be borrowed compares the declared `teamId` with the effective workspace of the other integration. Thread mappings stored under an older id are adopted only in an owned channel and only for the app that started them, never in a direct message; a group discussion or follow-up continues for its starter under an older id on the same terms, and otherwise after a new mention. A reply counts as part of such a thread only when its mapping may be adopted, and one whose old conversation has ended is answered in a fresh conversation. The workspace lookup made on saving asks the bot token's `allowedHosts` before it resolves the secret. New: `POST /usermemorystore/memories/slack/teamless-copy` (administrator; keeps the assessment of each entry and links a superseded one to the copy of its replacement, or leaves it out and counts it in `supersededNotCopied`), a `[SLACK]` startup warning, and a save-time warning `slack-workspace-unconfirmed`. The token is looked up for an administrator's save only; for anybody else the answer always carries the hint `slack-workspace-from-token`, which the Manager shows as information. When there is a Slack integration or legacy connector the saver may not edit, a new integration (or one whose token or signing secret changes) needs `teamId`, and the save asks for it (`400`) with where to find it; an edit that leaves token, signing secret and workspace as they are does not, however the vault references are spelled. When the bot token of another integration that has to be compared cannot be read from the vault at the moment, the save answers `503` and stores nothing; one whose secret does not exist or may not be sent to Slack has no workspace and stops nobody. The administrator's warning is one sentence, whether the secret is missing or not readable, Slack refused the token, or Slack did not answer: the workspace could not be determined; enter `teamId` or ask an administrator to check the token.
- **The Manager has a field for the Slack workspace ID,** in the create dialog and on the integration's page. When a save needs it, the message is shown at that field (also when only spaces were stored) and everything entered stays; when the channel type was changed while saving, it is shown as a notification; duplicating an integration without one leads to the original. The two `400` answers of the Slack workspace rules carry a code (`SLACK_TEAM_ID_NEEDED`, `SLACK_IDENTITY_NOT_YOURS`) as `error` beside `message`.
- **A Teams user id carries the bot:** `teams:<appId>:<tenantId>:<aadObjectId>`.
- **A document index checks the earlier versions of other knowledge bases** for one that reads its location unfiltered.
- **The list of a workflow's output actions** (`GET /outputstore/actions`) leaves out a rule set or output set the caller may
  not view, as the list of actions for behavior rules does already.
- **A channel's background application proof runs once.** A request that arrived just as a running proof ended could start a second one.
- **A webhook's signing secret is measured only for an administrator's save.**
- **What a permanent delete leaves for a permitted caller names the store the caller was judged for.** The store's parameters are expanded once for the check and the record. When they cannot be expanded, the permanent delete of a personal knowledge base with a persistent store answers `503` and is repeated once they can be: with workspaces enforced before it removes anything, otherwise uploaded files may be gone by then. An ordinary delete made earlier may have removed files and vectors already. Any other delete completes, with a warning when something may be left. A caller who repeats the delete and may not open the store of an earlier record is told that vectors are left and who can remove them; the store is named in the server log and the audit ledger only.
- **An update that removes a source uses one expansion of the store's parameters** (workspaces enforced) for the membership check, the grant check, the record and the removal. When they cannot be expanded, the update answers `503` and changes nothing.
- **What a run left is recorded for that run**, when the knowledge base could not be read at its end or the clean-up after a removed source failed. The retry decides then: a source that is still there keeps its documents, a removed one goes completely, and beside a source of another type only the chunks of that run are removed. Such a record does not hold up the new source's runs, and however often its removal fails, the new source embeds its documents again only once for it (`content_forgotten` / `contentForgotten` on the record; an earlier version neither reads nor needs it). Nor does a removal that keeps failing at one vector store make a source that runs at another one start over. A run opens one vector store and keeps it, and what it left is removed from that store and recorded for it, also when a global variable in the store's parameters was changed while it ran; the same holds for a run whose source got another scope meanwhile. When the source's stored state cannot be changed at that moment, its chunks stay until a retry has done both. A run that wrote nothing leaves no record. A removal left to the source's next run is made in the store that run opens.
- **Whether a turn runs without linked accounts is decided once** for its caller, its mark and its dead letter, and a turn that does carries no credentials of the caller either.
- **A credential keeps the variables it was configured with.** An MCP, A2A or API-call credential written as `${vars:…}` carries that reference to every call made with it, so a variable changed during the turn is judged as when the credential was bound, however long the turn takes. This replaces a history of variables that was kept for an hour.
- **The user directory entry is erased last, and only when nothing is outstanding.** It decides which mail data belongs to the account, so it stays while a removal is still to come, is named in `outstanding` with the reason, and goes when the erasure is repeated after that; every `outstanding` item, the Manager, the MCP tool and the docs say so. Until now it stayed only while a step had failed.
- **A Slack bot token and its `allowedHosts` come from one read** when a saved integration's workspace is looked up, so the hosts checked are always those of the token used.
- **An ordinary edit of a Slack integration needs no other integration's token.** When its workspace ID, bot token and signing secret stay as they are, only the workspace IDs and references others declare are compared.
- **Deleting a knowledge base also reports a removal owed for a source it no longer lists** (`VECTORS_LEFT_BEHIND`). When that content is in a store the knowledge base used earlier, the answer says so and does not name the store of the deleted version. When a removal failed or the removals on record could not be read, the answer says that it could not be checked whether anything is left; until now only the server log did.
- **The GDPR docs say how to finish when a store or secret is gone:** bring the original store back and let EDDI remove the data. An empty store at the same address only settles the record, so it needs evidence that the original data is destroyed.
- **A scheduled team discussion follows the rule for started turns:** prepared inside a call somebody else approved, it runs without the approver's credentials.
- **The Manager loads the Platform Operator's prompt on demand.** The prompt text and the list of earlier default lines are no longer part of every page's first load, only of the operator page and of provisioning; whether an upgrade is due is still known at once.

### After upgrading

- **Agents that use linked accounts.** Agents whose current version or workflows were last saved by an editor stop using `PER_USER` and `CALLER_SUPPLIED` connections until an administrator approves them. The startup log lists them (`[PERSONAL-ACCOUNT]`); approve each with the call above and deploy the approved version. `eddi.caller-identity.grandfather-pre-upgrade-versions=true` accepts versions saved before author marks existed, unseen; remove it once the approvals are made.
- **Slack integrations without `teamId`** need a valid bot token, or their events are refused (`403`). The startup log lists them (`[SLACK]`). Their users have new ids: threads in channels continue, new conversations do not read memories stored under `slack:<user>`; copy them per person with the administrator call. GDPR erasure and export of such a person address both ids.
- **Teams** is unreleased. A deployment built from `main` holds Teams conversations and memories under the old two-part ids, which are no longer read.
- **Review what was stored before the new save-time rules:** knowledge bases and channel integrations that name a secret of a space their owner does not belong to, and deployed agents that name a connection their editor was never given. They keep running; removals already on record for such a knowledge base are still retried without a caller.
- **Approver lists that name Teams users** need the new id form.
- **Rolling back, or running both versions side by side.** A worker of the version before this change does not know the record of a whole knowledge base's removal and leaves it owed; the removal is made once an upgraded worker runs; opening the vault grant alone is not enough, and without such a worker the entries have to be deleted in the store by hand. Narrow the grant again once the removal is made. The erasure that made the record names it in `outstanding`. It leaves the record of vectors that wait for an administrator alone as well, and logs that the record is incomplete. Do not reuse an erased knowledge base while nodes of both versions run; create a new one. If a server of the earlier version stored one as an ordinary knowledge base all the same, the removal it still owes is held, logged and kept as outstanding until that knowledge base is deleted permanently, so that it does not take what was added since. Start a GDPR erasure, or repeat one, only once every server runs the new version: a server of the earlier version does not look at these records, so its "complete" does not cover them, and it removes the person's user directory entry although removals are outstanding. A server of the earlier version that writes a group discussion drops its `credentialsWithheld` mark, and the mark does not come back when all servers are upgraded: from then on that discussion's member turns are judged by its group alone, as before this version. Let discussions that must run without linked accounts finish, or start them again, once every server is upgraded.

### Design decisions

- **The writer of a version is recorded per version, as a keyed token, not derived from the owner.** The owner of a resource is not who saved a given version; anyone with edit access can save one. The token is the deployment's erasure token of the user id (`GdprPseudonymizer.stableTokenFor`), so no user id is stored in a version or an export. A cascade does not make its caller the writer: it keeps the writer when that is the caller and records none otherwise, as it never raises the author mark.
- **A refused personal account is said the same way on every tool path.** The plain sentence reaches the model from an API call, an MCP tool and an A2A call (`ToolExecutionService.describeFailure` passes a `NOT_PERMITTED` connection refusal on; every other connection failure stays generic), and each refusal logs its reason (`[PERSONAL-ACCOUNT]`).
- **Own-account use is limited to `PER_USER` and to an authenticated user id.** A `CALLER_SUPPLIED` credential belongs to whoever sent the request (on a resumed turn, the approver), and a self-asserted user id proves nothing about who is chatting.
- **Editors are told in a dialog they can pass, not blocked.** Deploying an unapproved agent is legitimate (it works for its builder), so the dialog offers "Deploy without approval" and remembers the answer per version for the browser session.
- **The author mark is reused for linked accounts** instead of a list of agent ids on the connection: anyone who may edit a listed agent could save a version that forwards the data, while the mark is per version. Consent per user and agent can be added on top later.
- **An approval is an explicit re-save, never automatic and never in place.** Versions are immutable; the call does what an administrator re-saving by hand does, in one step, and shows first what it vouches for.
- **A missing membership leaves nothing that EDDI retries by itself.** A retry runs with no caller; with a secret open to every agent it would connect for the very request that was not allowed to. After a permanent delete of a personal knowledge base the content is still on record, but as one that waits for a person: it counts as outstanding in the owner's erasure until an administrator, or a member of the workspace, repeats the delete.
- **An update that removes a source from a store the caller may not open is refused** rather than completed without the store: unlike a deletion it can be made by someone who may.
- **The Slack workspace comes from the bot token** instead of a per-integration namespace: no new id format, and declared and undeclared integrations name a person the same way.
- **A Slack save with an unconfirmed token is stored with a warning**, not refused, so an integration can be completed later and an import does not fail on it.

**Files:** [`EmbeddingStoreFactory.java`](../src/main/java/ai/labs/eddi/modules/llm/impl/EmbeddingStoreFactory.java), [`RestRagStore.java`](../src/main/java/ai/labs/eddi/configs/rag/rest/RestRagStore.java), [`RagSourceIngestionService.java`](../src/main/java/ai/labs/eddi/modules/ingestion/RagSourceIngestionService.java), [`SpaceReferenceGuard.java`](../src/main/java/ai/labs/eddi/engine/security/spaces/SpaceReferenceGuard.java), [`ConnectionResolver.java`](../src/main/java/ai/labs/eddi/connections/ConnectionResolver.java), [`CallerTokenChainPolicy.java`](../src/main/java/ai/labs/eddi/engine/security/CallerTokenChainPolicy.java), [`PersonalAccountAgents.java`](../src/main/java/ai/labs/eddi/connections/PersonalAccountAgents.java), [`RestSlackWebhook.java`](../src/main/java/ai/labs/eddi/integrations/slack/rest/RestSlackWebhook.java), [`TeamsUserIdentity.java`](../src/main/java/ai/labs/eddi/integrations/teams/TeamsUserIdentity.java); docs: [`connections.md`](connections.md), [`rag.md`](rag.md), [`workspaces.md`](workspaces.md), [`slack-integration.md`](slack-integration.md).

---

## 🔒 fix(groups): whose identity and whose data a handed-over turn uses (2026-12-25)

**Repo:** EDDI (`fix/delegation-and-group-scope`)

Work that changes hands (an agent asking another agent, a sub-agent, a discussion started from a turn, a nested sub-group, a check-back an agent books for itself) now keeps the rules of the place it came from. Nothing here needs configuration; what an operator should know after upgrading is at the end.

### A turn that an approved call starts runs with no caller

- When somebody other than the conversation's owner approves a tool call, their identity covers that call. A conversation the call starts or continues (`converse_with_agent`, `create_sub_agent`) and a discussion it starts (`delegate_to_group`) now run with **no caller**, like the rest of the resumed turn already did: a `${caller:token}` or `${caller:userId}` reference in there fails closed, and the message says what to do instead (the owner asks that agent directly, or approves the call themselves). The approved call itself still carries the approver's token, and an owner approving their own call is unchanged.
- The header is no part of what an approval is pinned to (it is known only at the resume), so a non-owner's approval of a pinned HTTP call matches the request that was previewed; a configured header of that name is never sent.
- The same holds when the approved call is an HTTP or MCP call back into EDDI. While such an approval is in force every outbound request (`httpcalls`, `OutboundHttp`, A2A, MCP, the internal loopback) carries `X-Eddi-Started-Turns-Callerless`; an EDDI that receives it starts conversations, turns and discussions for that request with no caller. The header can only take the caller away.
- A decision such a call makes on another paused conversation or discussion (`/resume`, `/approve`, a tool approval, `/human-input`, and the MCP tools for them) stays a valid decision, but what it resumes runs with no caller and with no approver bound around its approved calls.
- One rule for it: `CallerIdentityContext.callerForStartedTurn()` / `startsTurnsCallerless()`.

### Discussions other people take part in

- A member agent's conversation belongs to the person who started the discussion. Once the discussion has a HUMAN member who is not that person (or its roster cannot be read), a member's turn no longer uses anything that is the starter's own: no personal document library tools, only `group` memories (loaded, recalled, written), no document library cards, no `PER_USER` connection, no check-back booking. Files in the discussion, group memory, `SERVICE` connections and team lessons work as before; a group whose only human is its starter and every 1:1 conversation are unchanged.
- People a group names without making them members count as readers from the start of the discussion: the facilitator's `escalateTo` while `ESCALATE_HUMAN` is an allowed move, and the person who decides a tie of a `HUMAN_DECIDES` vote (`GroupGapsValidation.peopleWhoMayBeAsked`), in the stored configuration and in the one a running discussion was started with. A discussion that stored phases of its own to run on (`runtimePhases`) is read by those as well, and somebody it is waiting for counts, so an edit of the group does not take them out. Not when that person is the starter. The team-library rule reads the same roster, so it counts them too.
- The agent is told: a short "Shared discussion" paragraph in its system prompt (only when it has a library or memory tools) and a plain reason in every refused call, with the two things that work instead (share the file into the discussion, ask in a private chat). The Manager's group editor says it next to the HUMAN member settings, and the Platform Operator knows the answer to "why did the tools vanish".
- **It follows the work.** A conversation a member hands work to carries the engine-reserved context `originGroupConversationId` (clients cannot set it); a discussion started from another one (nested sub-group, `delegate_to_group`) stores `originGroupConversationId`. The roster of a discussion includes the human members and the starter of every discussion up that chain, so team documents and the rules above are judged the same at every depth. An unreadable discussion up the chain counts as shared.
- In a shared discussion `converse_with_agent` continues a conversation by id only when every turn stored in it was handed over from the discussion (or one it was started from) and ran while other people took part. What a turn ran as is recorded on its step (`discussion:sharedWithOtherHumans`, and `discussion:ranForStarterAlone` once any part of it, the loading of the memories included, ran with only the starter); a step that recorded nothing counts as not shared. Any other conversation holds what is its user's alone; the message goes to a new conversation instead, and the answer says so and names it.
- `read_team_scorecard` and the budget proposal tools name only the discussion's own group while other people read it; overseen teams and `agentOps.scorecard.groupIds` are left out, and the answer says that other teams are not shown there. They are not checked per reader: a person's team shares are known only from their own sign-in. A conversation the discussion hands work to gets no team.
- A member's own conversation follows the same rule (`DiscussionAudience.everyMemberTurnSharedWith`, `InputData.historyAudience` on every member turn and follow-up). When somebody joins later, the member's next turn runs in a fresh conversation with the discussion so far and its files. The earlier one stays on the discussion under `<member key>:<conversationId>` (the agent id, or the engine's key for a role such as the facilitator), so clean-up, erasure, the cost ceiling and the budget cover it; the same now holds for one that had ended. A turn refused because somebody joined while it was queued reports `HISTORY_NOT_FOR_AUDIENCE` and is moved the same way, without using up a retry; at most two fresh conversations per turn. A follow-up question refused in the queue is handled like one refused at once, under the same limit and the same rule on the asking person's credentials. What the start of a fresh conversation spent is counted, and the agents it created are covered by the discussion's clean-up, also when that conversation is itself replaced before its first turn.
- A member's turn that waits for an approval when somebody joins does not go on (`IConversationService.memberHistoryIsNotFor`): it ran for the starter alone, and its answer would go to everybody. Who reads the discussion is asked before the group rejects the call, again by every resume right before the turn goes on (a person's decision, a timeout's, the group's own, on whichever server), and once more before the answer is taken into the discussion. The turn is skipped with a reason the transcript shows and its pause ends; a REST caller that waits for the reply gets `409` with that reason (`HISTORY_NOT_FOR_AUDIENCE`), and `eddi_hitl_decision_not_applied_total` has the new `reason="audience_changed"`. The discussion goes on, and the member's next turn runs in a fresh conversation. It is not run again at once, because that would repeat calls it already made.
- `ESCALATE_HUMAN` is not offered to the facilitator of a group that runs as a GROUP member of another discussion, and refused with a reason if chosen anyway: a nested discussion cannot pause, so its question was cancelled before anybody could answer. The configuration is still accepted, since the same group can run on its own or by `delegate_to_group`, where the move works as before. In such a nested run the `escalateTo` person does not count as a reader either (one rule for both, `GroupConversation.runsAsMembersTurn`). The person who decides a tie still counts there: a tied vote shows them its question before the parent discussion cancels the wait.
- An HTTP-call tool whose request carries, or may carry, one person's credential is never answered from or stored in the tool result cache, also when `toolCacheScopes` names it (`IApiCallExecutor.resultAudience`), as MCP and A2A tools already were. That is: `${caller:…}`, a `${context:…}` secret or a connection that is not `SERVICE`, also behind a `${vars:…}` or inside a vault secret; and a secret vaulted for the conversation's user. Nor is a call any part of which reads the conversation (`{properties.…}`, `{context.…}`, …): the cache key holds the call's parameters and not what the conversation held, so an answer would outlive the property it was made for. A digest of the rendered request was considered for the key and not taken: the call's own `preRequest` instructions run first and may change what is read, so rendering for the key would either repeat their side effects or see other values than the call. Calls built from their declared parameters, `{vars.…}`, vault secrets and `SERVICE` connections are cached as before. In a shared discussion `user` and `conversation` entries are kept per discussion (`ToolCacheService.withinDiscussion`): nothing cached in the starter's private chats, or before somebody joined, is used there. The `global` scope and every other call are cached as before.
- A failed tool call is not cached, whatever shape its failure has: an HTTP call's `{"error": …}` and a status other than 2xx now count as well (`ToolOutcomeClassifier`, the one definition of a failed call), not only a text that starts with `Error:`. The text of such a failure can come from a response template, which reads the conversation. What a successful call returns holds the server's answer alone: output, quick replies and property instructions go to the conversation, never into the result.
- What a request template reads is taken from the template as the runtime engine parsed it (`ITemplatingEngine.readsOtherThan`), so the answer and the rendered request cannot differ; the parsed template is the one the render uses, so a text is parsed once. Loops over a declared parameter are understood; a section other than `{#if}` and loops, a reference that is more than a plain name, and whatever does not parse count as reading the conversation. A call repeated by `forEach` or `batchRequests` is judged by its array and its filter too, and a parameter whose name a context entry of the turn also has counts as the conversation's.
- A memory the starter's own turn still owed when somebody joined (the turn waited for an approval, or the write had failed) is written then, under the rules of every make-up write, and stays out of the shared turn. A member's conversation that gets no further turn (replaced, or its paused turn is not resumed) writes what it owes as well (`IConversationService.storeOwedMemories`); after a paused turn that is not resumed, once the end of that turn is stored, also when the store takes it only at a later attempt. What a shared turn sets for its user alone is no longer recorded as owed. A write that fails is logged and counted. Every write of an owed memory into an empty slot is now a guarded write of the erasure guarantee (`OwedMemoryWriter`, on MongoDB and PostgreSQL): it asks for an erasure of the user before and after the insert, and an erasure waits for one that is running. A memory from before the erasure is given up (`eddi_turn_long_term_writes_total{outcome="skipped_erased"}`); while the records cannot be read it stays owed. One that had to be withdrawn and could not be is named by the erasure's user-memory step (`userMemoriesResweep`) as well as by its last check (`asyncWritePending`).
- A conversation a shared discussion handed work to does not continue by itself: refused with the reason `shared_discussion`, when the turn asks and again when a booked continuation fires. A later turn of such a job is followed back to the hand-over by its continuation number, so it is covered too. A discussion that could not be read because the database did not answer does not end the job (`TeamLibraryEnvironment.readersOf`): nothing runs, the fire fails and is retried with the schedule backoff up to `eddi.schedule.max-retries`; one that is gone still ends it.
- A `PER_USER` credential asks the roster again at the moment it would be released, so a person who joined while the turn ran is seen there too. A revision of an answer and a reviewer's edit run under the same rule as the task's own run.
- A credential that comes with a request is treated like a linked account: in a shared discussion a `CALLER_SUPPLIED` connection and `${caller:token}` (HTTP call headers, MCP `apiKey`) are refused, with a message that names the reason and the two ways on (a private chat, a service account). One check, `TeamLibraryEnvironment.refusesPersonalCredentials`, serves these two and `PER_USER`: shared as the turn recorded it, or shared now, or not readable. It holds for the credential of an approver as well. `${caller:userId}` is a name and still resolves; turns outside a group discussion are unchanged. The token refusal counts as `eddi_caller_identity_resolution_total{outcome="shared_discussion"}`.
- The recall limit and the search page count the group's memories in a shared discussion: both stores apply the restriction in their query (`getGroupEntries`, `searchGroupEntries`), so `most_accessed` keeps its recency reservation over the group's entries, access counts are raised only for entries that were shown, and a search raises none. A newer personal entry does not take the place of a group one. Recalled `userInfo` keeps its stored visibility and is given up like any other personal memory when a conversation becomes shared; a resumed turn reads the roster again.
- The check on a continued conversation is made again on the history the turn actually runs on, under the conversation's turn order (`InputData.historyAudience`): after a turn its user sent in between, nothing runs there and the message goes to a new conversation. It is asked once more when the turn starts, with the people who take part by then, so a person who joins while the turn waits is seen. Every message a discussion hands over carries the condition, to a conversation the call has just started and to a new sub-agent (`create_sub_agent`) too; it applies only while other people take part. A message refused while it was queued is answered like one refused at once, not as a busy conversation. A `longTerm` property without a visibility of its own counts as the group's when the agent's `defaultVisibility` says so.
- When such a conversation did not take the message because a turn from outside the discussion left it paused or ended, the caller is not shown that turn's approval or state: the message goes to a new conversation. A pause or an end the discussion's own turns caused is answered as before. When that cannot be told at that moment (the conversation cannot be read, or does not read as the user's conversation with that agent), the answer says only that the message was not delivered and that the conversation could not be checked: try again shortly, or leave out the `conversationId`. Files named for the call are not granted into a conversation that already holds such a turn; when the turn is found only later, the grant made stays (a single grant cannot be withdrawn) and stays counted, and the calling agent is told where else the files are readable. The one retry of that call may grant the same files once more, to the new conversation, also when `sharing.maxSharesPerTurn` is used up; those grants are counted too, so every later share of the turn sees the true number, and no other file passes the limit.
- A discussion that carries the link claims schema version 13, so a build that does not know the field refuses to resume it instead of re-saving it without the link. Every other discussion stays at its version. Old documents read as started from none.

### Human turns of people who left the group

- A person taken out of a group while a turn waits on them can no longer read the prompt or answer: `403` with a plain text, and the turn leaves their inbox. While the group's configuration cannot be read, the person is told that their membership could not be checked and to try again; the turn stays in their inbox. Each access decision reads the group once and admits the person only when that one answer is "member". The owner, administrators and approvers see `pendingMemberRemoved` on the pending entry and the approval status (shown in the Manager's inbox) and use the controls they have: cancel, the turn timeout, or an administrator answering for the member. A task-force task assigned to the person (`pendingKind: TASK`) is checked like every other turn. Tie-break deciders and escalation addressees need not be members and are unaffected.

### Check-backs

- At most `agentOps.followUp.maxChainLength` (default 3, editable in the Manager's agent editor) check-backs follow one another without a message from the user. The refusal tells the agent that the user's next message starts afresh. The count rides on the engine-reserved context `followUpDepth` and on `metadata.followupDepth`, and survives REST edits, self-continuations and delegation, to another agent as well as to a group discussion (stored on the discussion as `followUpDepth` and carried by every member turn).
- In a shared discussion `list_followups` and `cancel_followup` cover only check-backs booked from the same conversation. The list says that there may be others which are not shown, and the id of such a one answers like an unknown one. The booking conversation is kept as `metadata.bookedInConversationId`, which a REST body can neither add nor change. In the user's own conversations nothing changes.
- A fired check-back's input is the agent's note under one fixed line that says it is the agent's own note, not a message from the user.

### Negotiation record

- Text a member writes (terms, concessions) is put on one line and between quotes in the rendered negotiation table, so it stays inside its author's entry. Stored proposals are unchanged.

### Design decisions

- **One mechanism for "who reads this"** (`DiscussionAudience`): a context key for 1:1 conversations and one stored field for discussions, read through `TeamLibraryEnvironment.audience` / `sharedWithOtherHumans`. The team-library rule and the personal-data rule use the same roster.
- **A parent link, not a copy of ids:** a person who joins the parent later counts at once.
- **The roster is read once per turn** (recorded on the step as `discussion:sharedWithOtherHumans`); tools that act on personal data ask again when they run.
- **The memory tool stays in a shared member turn**, limited to `group` entries, instead of disappearing: group memory keeps working and the refusal text explains itself.
- **The removed-member check is in the access guard**, where the administrator's break-glass is decided, and both entry points (REST, MCP) pass it.
- **File hand-offs into a team library are not judged by the roster:** they add to a library and disclose nothing to the discussion.

### After upgrading

- The first `converse_with_agent` call after a second person joined a discussion starts a new conversation with the agent, also when it names one from before; the answer says so.
- A member agent of a running discussion with a second person starts one fresh conversation at its next turn, because its earlier turns recorded nothing. It counts as a new conversation for quotas.
- Check-backs with target `agent` that were booked before the upgrade recorded no booking conversation, so a shared discussion neither lists nor cancels them; the user's own conversations with the agent do.
- `CONTINUE_CONVERSATION` in work a shared discussion handed over is refused (`shared_discussion`); let the discussion's own rounds carry such work on.
- Agents with `enableMemoryTools` or a document library that are members of groups with a second HUMAN member see only group-visible memories and no personal library there. If such a team relied on the starter's personal memory, store the shared facts with visibility `group`.
- The same now holds for a group that names somebody to answer the facilitator's escalations or to decide a tied vote, whenever another person starts the discussion. Take `ESCALATE_HUMAN` out of `allowedMoves`, or choose another tie policy, where the agents should keep working with the starter's own data.
- `PER_USER` and `CALLER_SUPPLIED` connections and `${caller:token}` are refused in those discussions; use a `SERVICE` connection where the whole team should act.
- HTTP-call tools with a caller's, `PER_USER` or `CALLER_SUPPLIED` credential that were opted into caching run on every call again, and so do those that read the conversation anywhere in the request; expect more requests to that system. To keep such a call cached, take the value from a declared parameter or a global variable. The first cacheable call after somebody joins a discussion runs live too.
- Rules that match the input of a fired check-back see the new first line; match on the context `followUpDepth` instead.
- In a rolling upgrade, a node of the previous build refuses to resume a nested or delegated discussion created by a new node (schema 13) until it is upgraded.
- **Before rolling back to the previous build:** finish or cancel the open discussions that were started from another discussion or from a check-back (nested sub-groups, `delegate_to_group`). The previous build cannot resume them: an approval or a human answer on one is refused, because the document is newer than it understands. It can still cancel one, and a single-node restart may mark a running one as interrupted and cancel it; a discussion cancelled that way stays cancelled after returning to this build. A discussion that was only paused and left untouched resumes normally once this build runs again. Discussions started directly by a person are not affected.
- **If you had to go back without that step:** a discussion that is paused and left untouched goes on once this build runs again, unless one of the cancellations in the next point ends it first; do not decide or cancel it on the previous build. On a single node, start the previous build with `eddi.hitl.crash-recovery.recover-in-progress=false` (`EDDI_HITL_CRASH_RECOVERY_RECOVER_IN_PROGRESS=false`): its startup pass otherwise cancels group discussions that were still running when the process stopped. The setting also turns off the recovery of ordinary conversations left in progress, so remove it after returning to this build. With NATS there is no startup pass and nothing to set.
- **Timeouts of those discussions while only servers of the previous build run:**
  - `AUTO_APPROVE`, `AUTO_REJECT` and the skip of an expired human turn (`SKIP_TURN`, tie-breaks included) are not applied. The pause is kept, and the timeout is tried again every `eddi.schedule.hitl-timeout-retry-interval` (default `2m`) and never dropped. Once a server of this build runs again, the next try it makes applies the overdue decision, so somebody who wants to answer first has little time.
  - `ABORT`, for an approval as for a human turn, still cancels the discussion when it expires. So does the retention of pending approvals (`eddi.hitl.pending.max-age`, off by default), which covers discussions waiting for an approval and not those waiting for a human turn. `eddi.hitl.crash-recovery.recover-in-progress=false` stops neither.
  - Before a planned rollback, therefore, decide, answer or cancel the paused discussions of this kind while this build still runs, above all those with a timeout: afterwards their deadlines pass without a decision, or end the discussion.

**Files:** [`CallerIdentityContext.java`](../src/main/java/ai/labs/eddi/engine/security/CallerIdentityContext.java), [`DiscussionAudience.java`](../src/main/java/ai/labs/eddi/engine/memory/DiscussionAudience.java), [`TeamLibraryEnvironment.java`](../src/main/java/ai/labs/eddi/engine/documents/library/team/TeamLibraryEnvironment.java), [`GroupHumanMembers.java`](../src/main/java/ai/labs/eddi/engine/security/GroupHumanMembers.java), [`FollowUpTools.java`](../src/main/java/ai/labs/eddi/modules/llm/tools/impl/FollowUpTools.java), [`NegotiationEngine.java`](../src/main/java/ai/labs/eddi/engine/internal/groups/NegotiationEngine.java), [`Conversation.java`](../src/main/java/ai/labs/eddi/engine/runtime/internal/Conversation.java); docs: [`group-conversations.md`](group-conversations.md#discussions-other-people-take-part-in), [`hitl.md`](hitl.md), [`user-memory.md`](user-memory.md), [`agent-ops-tools.md`](agent-ops-tools.md), [`document-handover.md`](document-handover.md).

The Manager loads the Platform Operator's prompt on demand, which keeps every page's first load within its budget.

---

## Document jobs: limits that hold across instances, and a second look at lost jobs (2026-12-25)

**Repo:** EDDI. **Branch:** `fix/document-jobs-followups`.

Follow-up to the background job fixes of 2026-12-24 (#1812).

- **The per-user and per-team limits hold across instances.** Two instances that counted the running jobs at the same moment both found room. A claim now takes one of the user's and one of the team's numbered places (`ClaimPlaces`), and a partial unique index in MongoDB and PostgreSQL gives each place to one running job. The one that finds no place leaves the job queued, without using an attempt. The lock that lets the looks of one instance take turns stays for a MongoDB without those indexes. Exceptions are listed in [scheduling](scheduling.md#document-job-sweeper): a job whose document moves to a team while it runs, and a MongoDB that cannot build the indexes: then claims take no place and the running jobs are only counted, as before, and jobs are still accepted. A later try builds the indexes.
- **A job that stopped reporting too often is not lost for good.** When an instance was replaced during an outage, nobody wrote that the outage had ended the job, and the staleness rule ended it instead, which was final. A tool call may now run it again after the same wait, while it was run again fewer than two times. A job that itself brings its instance down is so claimed at most nine times by default, and never after that.
- **A run that was taken over does not remove the later run's index.** A run delayed after its last check, for example while it waited for the lock on the document's chunks, would remove every chunk that was not its own, although the job had been run again and was `READY`. It now asks again whether it still holds its claim once it has the lock, before it removes anything. The window that remains is described in [scheduling](scheduling.md#document-job-sweeper).
- **A tool's automatic request compares the whole end it judged** (state, claim number, number of re-runs and reason), not only the number of re-runs. Before, a job whose runner had corrected its end in the meantime, for example to a damaged file, was run again all the same.
- **A streamed download from a conversation announces its length.** The body was sent in chunks, so when a stored file lost its end the server could close the response as if it were complete. `Content-Length` now tells the client that bytes are missing, and the stream never gives more or fewer bytes than announced.
- **A `HEAD` request closes the stored file**, for a conversation download and for a library document. The body of such a request is never written, and only writing it closed the stream.

### Design decisions

- **Places and a unique index instead of a lock or a counter.** A counter has to be given back by an instance that may be gone; a place belongs to the `RUNNING` record itself and is free as soon as that state ends. Every write that ends that state also clears the places, so that a node built before this change, which writes none, can start the job again during a rolling upgrade or a rollback. What such a node itself takes out of `RUNNING` keeps them.
- **The bound on lost jobs uses `reopens`**, which also counts re-runs after an outage. A job that was run again twice after outages and then stops reporting is final. That is on the safe side, and needs no new field.

---

## Deployment files, installers and approvals: current images and stricter defaults (2026-12-25)

**Repo:** EDDI. **Branch:** `fix/service-images-and-installer-checks`.

### What to do after upgrading

| If you run | Do this |
|---|---|
| An install made by `install.ps1` or `install.sh`, above all in a folder outside your home such as `C:\eddi` | Run the current installer's repair mode: `.\install.ps1 -RepairPermissions -EddiDir <folder>` or `EDDI_DIR=<folder> bash install.sh --repair-permissions`. It changes permissions only, no setting. `eddi update` does not do this |
| The Keycloak overlay | Back up the Keycloak volume first, as for every Keycloak upgrade. Then run `eddi update`. Without the installer, take the new compose files and run `docker compose -f docker-compose.yml -f docker-compose.auth.yml pull`, then the same command with `up -d` in place of `pull` (name every `-f` file you started with). Keycloak 26.8.4 upgrades its database by itself |
| The Helm chart with `keycloak.enabled` | Upgrade to chart 3.3.2. If your values set `keycloak.image`, update `tag` and `digest` together (the digest wins) |
| The monitoring overlay | Grafana goes from 11 to 13.4.1 and upgrades its volume by itself. An older Grafana cannot read the volume afterwards, so back it up if you keep dashboards of your own in it |
| The Open WebUI demo | Open WebUI goes from 0.6.5 to 0.14.3. The same applies to its volume |
| An `.env` whose vault key contains `$` or a backslash | Nothing breaks. The installer now warns; [Vault passphrase characters](secrets-vault.md#vault-passphrase-characters) has the three steps to a stronger key |

### What changed

- **Install folder** ([Install Folder Permissions](security.md#install-folder-permissions)). Both installers make sure that only the installing user (and the machine's administrators) can change the folder that holds the `eddi` command. A new folder is created that way; an EDDI folder that is open to others is repaired, with a list of files to look through. Where a repair could be wrong (another owner, a link in an open folder, files that are not from EDDI, a parent folder others can rename), the installer stops before changing anything and prints the command to run. Permissions are compared by SID, so this works on every Windows language. `eddi.cmd` no longer starts programs from the current folder.
- **Repairing an earlier install.** `--repair-permissions` / `-RepairPermissions` runs only this folder check, without Docker or the network, and ends with an error when the folder is not fully protected afterwards. On Linux and macOS the check also repairs EDDI's own files in a folder that has no `.eddi-config` yet, looks again before it reports success, and warns when a folder above can be changed by other accounts. The Windows commands that the installer and the documentation show now also remove rules that name other accounts.
- **Vault passphrase.** The prompt says which characters it accepts before it asks: at least 16, and no `$` or backslash, which Docker Compose changes. `EDDI_VAULT_KEY` passes the key of a new installation without showing it in the process list. `--vault-key` and `-VaultKey` work as before and print a hint. A key that is already stored is never rewritten. An `EDDI_VAULT_MASTER_KEY` exported in the calling shell no longer replaces the one in `.env` for the first start.
- **Files beside the installer.** A compose file that happens to lie next to the installer is no longer used instead of the checked download; the installer says so. `--local` still uses them, and `EDDI_LOCAL_FILES=true` does for an offline install. The checksum list is fetched right before the first download, so an install that needs no download needs no list, and the images already on the machine are used when they cannot be pulled.
- **GCP provisioning** installs a pinned `cosign` on the VM and checks the signature of the release's `SHA256SUMS` before running `install.sh`. The updates on that VM check it too, also when it started from a branch or an older release. `EDDI_ALLOW_UNVERIFIED_INSTALLER=true` covers old releases without a usable list, not a missing signature of a newer one. `create` no longer reports a finished setup when EDDI did not become ready in time; it says what to check and exits with an error.
- **Python helpers in `install.sh`** run isolated (`python3 -I`), so modules in the current folder are not loaded.
- **Keycloak 26.8.4** everywhere, pinned by digest. A new weekly workflow, [`keycloak-release-check.yml`](../.github/workflows/keycloak-release-check.yml), keeps one issue open while a newer patch release exists, and refreshes its text when the pinned version changes. **Grafana 13.4.1** and **Open WebUI 0.14.3** are pinned by digest as well.
- **Automated approvals.** `auto-approve-copilot.yml` withdraws its own approval when a pull request has newer commits, before any other check, judged by the head it reads at that moment; a failure turns the run red and never leads to an approval. Reviews by people are not touched. `vercel.json` counts as a deploy file.
- **MCP sidecar example.** The text said that the sidecar is contained; it can call EDDI's API over the shared network. The example and [its page](mcp-client.md) now say so and show the command that adds authentication.
- **Rule-based sample agent.** The step that asks for an API key said the key is encrypted. It now says that the key stays in the conversation's stored data.
- **Release documentation.** [Environments](release-versioning.md#environments) gained the steps for issuing new credentials when moving them, and for `METRICS_PAT` and the default workflow token.

### Design decisions

- **Repair first, refuse only when unsure.** The checks all run before the first change, so a refusal leaves the folder exactly as it was. Only the installer's own content is looked at, so `EDDI_DIR=$HOME` keeps working.
- **The folder stays readable on Linux.** The containers read the mounted files as other users; mode 700 would stop them.
- **The stored vault key is not re-encoded.** Writing it differently would make it another key, and the secrets stored with it unreadable.
- **`EDDI_VAULT_KEY` does not replace a stored key**, and the installer says so. A variable left in a profile must not change the key of a working installation; `--vault-key` is the explicit way.

---

## 🛡️ fix(email, ingestion): tighter mail intake and parser limits (2026-12-25)

**Repo:** EDDI (`fix/mail-and-parser-limits`)

### What changed and why

**E-mail channel**

- **Hidden text is looked for in bounded time.** A mail whose style blocks are too elaborate to tell hidden from
  visible text with a set amount of work is refused as `parse_error:TOO_COMPLEX`, with a plain explanation in the mail log.
  The work is counted, not timed, and all HTML parts of a mail share it. Cascade layers and long
  values count for each element they are read for. While a mail waits for DNS only its header is read again.
- **Waiting mail no longer hides the mail behind it.** A poll lists on past mail that waits for a limit (at most ten
  listings), and the daily limits count turns by when they started, not by when the mail arrived.
- **A Message-ID belongs to the mail that is proven to carry it.** Mail without an aligned signature over its
  Message-ID gets a ledger row of its own, so it can no longer stand in for the genuine mail with that id. Held mail,
  resubmission and the grace period for DNS failures work on that row. Once 20
  mails are recorded under one Message-ID, further ones that fail the proof are only counted; the genuine one always gets
  its row. The order of arrival makes no difference, a mail
  handed back after a crash runs only as the same mail, and whether a thread is known no longer depends on how many
  refused mails name its Message-ID.
- **Delivery reports are believed only from whoever can know**: an authenticated mail system of the recipient, the
  mailbox, its SMTP provider or one of the new `trustedBounceDomains`. Any other report suppresses nobody; it shows in
  the mail log and the owner digest. The reply keeps one decision per recipient, whether it counts as sent or failed, and
  **Stop mail to this address** beside a recipient (or `POST …/email-suppressions` with `logRowId` and `address`) acts on
  exactly that one. If it was decided meanwhile, nothing is stopped and the log refreshes.
  A send-out to an address stopped by hand is refused with that reason and where to lift it.
  A requester whose address is stopped, or bounced, gets no copy of a send-out; the mail still goes out and the result says so.
- **Mail written to somebody else gets no extra rights.** When the signed `To`/`Cc` does not name the integration, the
  sender role's additional rights are withheld and the mail log says so. New: `acceptedRecipients` names lists and forwarding
  addresses, and `requireSignedRecipient` (off by default) refuses such mail. A reply to EDDI's mail counts as
  addressed only from somebody that mail was sent to.
- **An overall daily limit.** `maxTurnsPerDay` counts all senders together: 1000 by default for a conversation-mode
  mailbox with an empty `senderAllowlist`, otherwise none. Mail beyond it waits; the owners are told. Delivery reports and
  the self-test are processed all the same.
- The mail log explains these reasons in plain words, in all languages of the Manager.
- **A reply is submitted once.** The claim on it is checked and renewed right before each submission. A reply the
  mail server may have, but whose outcome could not be recorded, is not sent again: it ends `FAILED` with
  `OUTCOME_UNKNOWN`, and the owners get the notice `reply_unconfirmed`.
- **A send-out whose recipient's stop cannot be read is not given up for good**: the list is read again, and a repeated call tries
  the mail again, three attempts at most.
- **Records under a quoted spelling of an address count as that sender's**: a waiting reply is sent and a conversation is answered.
- **A send-out reads the recipient's stop again right before it is submitted.** An address stopped meanwhile gets no
  mail, and neither does anybody while that list cannot be read; the row says why. The requester's stop is read again too,
  right before the copy goes out; the mail itself does not depend on it, at the check before the approval either.
- **A reply's row agrees with its recipients.** It says that a recipient waits for a decision only while one does, also when
  a report and a decision come in at the same time, and it names a copy as bounced only when that is proven.
- **The audit ledger records a refusal only when the mail was refused**, not when it was put on hold or settled meanwhile.
- **Whose delivery report counts is told apart below shared provider domains.** Under `onmicrosoft.com`, `mailgun.org`,
  `sendgrid.net` and the like the whole name must be the same. Elsewhere a report counts from the recipient's domain and the names
  above and below it, not from one beside it, and the signature has to be from such a name too. The same holds for the SMTP provider:
  its domain and the names between it and the SMTP host count. Of a mailbox service only the exact domain does; and Exchange's own address is not believed from a public mailbox
  service. A delay is noted only when it is proven, like a failure.
- **One mail that cannot be processed does not hold up the others.** An unexpected error concerns that mail only: it is
  tried again with growing pauses, and after five tries the owners are told, once a day. It is refused as
  `failed:<exception>` then if other mail got through meanwhile, else after three days. An outage counts against no mail: the poll
  backs off as before. When it keeps the turn of a mail from starting, the mail is tried again with the same growing pauses, up to
  an hour, is never refused, and the owners are told.
- **An address in quotes is the same address**: `"alice"@example.com` is stopped, allowed and counted as
  `alice@example.com`, and a stop, list entry or waiting mail stored in quotes keeps working. A stop stored
  for a spelling with an unnecessary backslash (`"a\lice"@example.com`) has to be set again; it is
  cleared, exported and erased when the request uses that spelling, as are mail rows and email identities stored under one. An address with a plus-tag stays one of its own.
  In an export, a reply names the role of its recipient, and a bounced one is left out, under any spelling.
- **The approver of a held mail sees the address first**, then whether it was authenticated, then the name the sender gave, in
  quotes and on one line.
- **A mail is found again among copies with the same Message-ID**: first at the place it was last seen, then by size, up to 200
  copies, and among at most 1,000 mails that name that id. Where a limit ends the search, it says so instead of "not found",
  and a mail to be run again is looked for later, after 2 minutes to an hour, so that others get their turn.

**Document ingestion**

- **Sitemaps** are limited in URLs, tags and attributes, and a sitemap that was not read to its end is reported as
  incomplete, so no page is removed because of it. Text in CDATA sections, comments and quoted values does not count
  towards those limits. Plain-text sitemaps are read with any kind of line end, and UTF-16 and
  UTF-32 with a byte-order mark in every form.
- **JPEGs** are counted with the memory their decoding needs. A progressive JPEG that is too large is refused with the
  way out: save it as a baseline JPEG or make it smaller.
- **Hidden text**: Word text hidden through a style, one-point text in PowerPoint, and more ways to hide HTML
  (named and `hsl()` colours, zero scales, `margin` and `padding` shorthands) are left out. Ordinary visible text is
  kept, also where only the browser can tell (a CSS variable, a positioned or transformed element, right-aligned text). Also
  left out now: a `clip-path` that leaves nothing, `filter:opacity(0)`, `content-visibility:hidden`, elements moved far above
  the page, and text whose `-webkit-text-fill-color` is transparent or the background's colour. Text a gradient shows
  through is kept, and so is text whose `transform` a browser would ignore or whose `float` is `none`, as a browser has it. Long
  chains of Word styles are resolved in linear time. A rule in a style block that hides only elements of a certain
  `display` is held against the element it matches, and a `clip-path`, `filter` or gradient a browser would ignore is ignored.
- **Office files are read by their index.** The main document, its styles, the slides and the sheets are the ones the
  file's relationships name, whatever the parts are called; parts nothing refers to are left out. Without that index the usual
  names still count. Of alternative content one version is read, so a text box no longer appears twice. Document
  defaults and table styles count when Word text is hidden, and only a run's own properties say so. What a table's style hides
  ends at a text box in the table.
- **Style rules in mail are matched as a browser matches them**: by position, `:not()`, `:is()`, `:link` and attributes, with
  escapes. An attribute's value counts as it is written, unless the selector says `i` or HTML compares that attribute without case. A rule applies only to what it names; one that cannot be judged hides nothing. A tiny font size and a transparent
  colour count when a rule sets them, and the element's own style or a stronger rule wins. What stands beside an off-screen
  indent keeps the text only when it moves it. Lengths without a unit
  are ignored, long values are read. Behind transparent text a gradient counts in mail, a remote picture does not.
- **Visible text in newsletters is kept**: text over a background picture or gradient whatever its colour, an element a stronger
  rule shows again, one that only a class of another spelling would hide, and text hidden only where an `@supports` condition is
  known not to hold. The terms mail uses are known, with the answer of WebKit and Blink on a desktop; those for Firefox, old Edge or iOS alone do
  not hold, and `not` before them does. With any other condition, what the block hides is left out, unless a stronger rule that
  applies shows it, and what the block shows does not count; each part of a background it sets counts for itself. `*|` and `|` before a name in a selector are read.
- **What shows hidden text again has to do so for certain**: a rule in another cascade layer never does, and in mail no animation or
  transition does, as many mail programs run none. In an uploaded HTML file read for its visible text an animation counts by its last
  frame, under its exact name, when that frame stays or the animation runs for ten seconds or without end, unless the hiding
  declaration is important or the animation follows scrolling; a time or count only the browser can compute keeps the text. A background picture that cannot be
  seen (an empty address, a dot, one moved off the box) leaves the colour behind the text as it is.
- **A background picture shows text only when it surely lies behind all of it**: size, repetition and place are checked on each axis, and
  every colour of a gradient has to differ from the background and the text. An image set to `contain` that does not repeat
  leaves part of the box free, so the colour behind it counts.
- **`min-width` and `min-height` count** where a box is set to no size or a few pixels: text is kept where one of more than 10px,
  in an absolute unit, makes room for it and no rule takes that back. `block-size` and `inline-size` of zero are read as well.
- **A box without a size hides its text with any `overflow` that cuts it off**, such as `auto`, `scroll` or `clip`, or with `contain` or a
  `clip-path`, also where the element is a box only by its parent or a style rule; size containment without a height counts as no size.
  A mask of nothing but transparent gradients hides its element.
- **Colours set by style rules count in mail**, for the text and behind it: a dark text in a white card inside a dark wrapper is
  kept. Where a block that may not apply sets colours, the text is hidden when it can be close to one it may stand on.
- **Colours in mail are worked out in more notations**: `lab()`, `lch()`, `oklab()`, `oklch()`, `hwb()`, `color()`, the colours of the
  system, `light-dark()` and `var()`. One that only the browser can compute, such as `color-mix()`, hides the text. A translucent text
  colour is mixed with its background, `currentcolor` is read as a background, and the `text`, `link` and `vlink` colours of `<body>`
  count, so light text on a dark `bgcolor` is kept, as is a link without a colour of its own. A function or bracket still open at the end of a style is closed there.
  Variables are also put into colour functions, as in `rgb(15 23 42 / var(--opacity))`, and a backslash or a capital letter elsewhere in the
  style no longer keeps them from being read. Colour attributes are read by HTML's rules for legacy colours, and `color-scheme` without case.
  A gradient whose direction or colour stops a browser refuses leaves the background declared before it, and
  gradients in a `style` attribute count by their colour stops; other lists in it, such as fonts and shadows, do not.
- **Long attributes, names and class lists in style rules are compared in one pass** and paid for by their length, for every
  element they are asked for.
- **Reading backgrounds is part of the counted work**, in mail, pages and files. One with more than 64 layers is not read: it hides the
  text in mail and leaves it on a page.
- **Markdown written from HTML** stays within about twice the length asked for before it is cut, markup included.
- **Limits hold for more files.** A sitemap's charset is decided once, before its tags are counted, and one that is not compatible with ASCII is
  refused with a reason (UTF-16 and UTF-32 with a byte-order mark are read). A PDF whose page tree is nested too deeply, and an Office file with more than 20,000 relationships, are
  refused with a reason as well, and PNG text chunks are no longer inflated.
- **Office attributes and styles are read by namespace and kind**: an attribute of another namespace changes nothing, a style
  that is missing or of the wrong kind falls back to the default one, one without a type is a paragraph style, and a workbook without relationships is read in its own order.
- **Fallback content** of `video`, `audio` and `object` is no longer read from web pages and uploaded HTML; it stays in
  mail.
- **Page renders**: a render its caller gave up on leaves the waiting queue at once, so the next one is no longer
  refused as busy while nothing is waiting.

### After upgrading

- Nothing has to be configured. On PostgreSQL four columns are added and two indexes are built in the background.
- Finish the upgrade on all nodes, and do not go back while mail is held: an earlier version cannot find such mail in the
  mailbox again ([upgrade notes](email-integration.md#operations)).
- A conversation mailbox open to any sender that starts more than 1000 turns a day needs `maxTurnsPerDay` set. After
  a start the log names, once, every polled integration that runs on the default.
- If a role such as `owner` is withheld for mail that arrives through a list or BCC, add the list's address to
  `acceptedRecipients`.
- If your mail relay writes delivery reports under a domain of its own, or from servers beside your SMTP host, add that domain
  to `trustedBounceDomains`; for Amazon SES that is `amazonses.com`, for Exchange
  Online that is your tenant's name, such as `contoso.onmicrosoft.com`.
- Uploaded Office files are read anew only when they are ingested again. A slide or sheet that the file no longer lists
  then disappears from the knowledge base.
- A reply interrupted while it was being submitted used to be sent again and could arrive twice. It now ends as
  `OUTCOME_UNKNOWN`; look for the notice `reply_unconfirmed` and answer by hand if the sender did not get it.

The Manager loads the Platform Operator's prompt on demand, which keeps every page's first load within its budget.

### Design decisions

- `requireSignedRecipient` is opt-in: BCC, aliases and lists are ordinary ways for mail to arrive.
- Where only a browser could tell whether text shows, the text is kept.
- Unproven delivery reports are kept visible instead of dropped, since many genuine reports are not signed.

**Files:** [`EmailInboundProcessor.java`](../src/main/java/ai/labs/eddi/integrations/email/EmailInboundProcessor.java),
[`DeliveryReportProof.java`](../src/main/java/ai/labs/eddi/integrations/email/reply/DeliveryReportProof.java),
[`HiddenStylesheetRules.java`](../src/main/java/ai/labs/eddi/modules/ingestion/HiddenStylesheetRules.java),
[`WebCrawler.java`](../src/main/java/ai/labs/eddi/modules/ingestion/crawl/WebCrawler.java),
[`CssSelector.java`](../src/main/java/ai/labs/eddi/modules/ingestion/CssSelector.java),
[`XmlStructure.java`](../src/main/java/ai/labs/eddi/modules/ingestion/crawl/XmlStructure.java),
[`JpegCoefficients.java`](../src/main/java/ai/labs/eddi/modules/ingestion/extract/JpegCoefficients.java),
docs: [email integration](email-integration.md), [RAG](rag.md)

---

## 🔒 fix(ui): what replies may load, what a browser keeps per person, and what a price list may leave out (2026-12-25)

**Repo:** EDDI (`fix/ui-content-and-session-scope`)

### What changed and why

- **Diagrams load nothing.** A `mermaid` block in a reply is drawn as before, but a diagram that asks for content from another address (a picture node, a participant icon, a style with a web address) is no longer drawn. Its source stays readable, with a line saying why. This is the rule pictures in replies already followed. Mermaid's label cleaning is stricter too, and a diagram's own configuration can no longer change it. ([`mermaid-guard.ts`](../ui/packages/conversation/src/markdown/mermaid-guard.ts), [`rich-mermaid.ts`](../ui/packages/conversation/src/markdown/rich-mermaid.ts))
- **Exported transcripts follow the same rule.** In a Markdown file saved or copied from a discussion (Workforce) or a conversation (Manager), pictures are links and HTML is text; a picture inside a link becomes a second link after it. Headings, lists, tables, code and links are unchanged. ([`export-markdown.ts`](../ui/packages/conversation/src/markdown/export-markdown.ts))
- **A link's tooltip shows where it goes first**, then the title the text gave it.
- **Browser storage is kept per signed-in person.** Recently opened pages and agents, saved discussion templates, pinned teams and the chosen workspace are stored under the person's id. Signing out removes the recent lists and the tab's pointers; templates, pinned teams and the workspace stay and are there at the person's next sign-in. ([`personal-storage.ts`](../ui/packages/app-kit/src/lib/personal-storage.ts))
- **The operator's approval card explains secret access in an agent creation**: that the new agent is granted the stored keys it names, and whether a key may be sent to any host or to the listed ones. ([`escalation-flags.ts`](../ui/manager/src/lib/operator/escalation-flags.ts))
- **Importing a model price list shows a looser policy before saving.** When the file would allow models without a price that are refused today, the page says so and offers to keep the current policy with one click. A file with an unknown policy is refused with the reason.
- **`PUT /administration/model-prices` needs `unpricedPolicy` and `entries`.** Without the policy it was silently reset to the default, and without entries the list was emptied. Both now answer `400` and name the missing field. ([`RestModelPriceCatalog.java`](../src/main/java/ai/labs/eddi/engine/pricing/rest/RestModelPriceCatalog.java))
- Comments and [the Manager guide](agent-manager-gui.md) now say that only `eddi-admin` writes `platform.*` variables, and what the operator check does not cover.

### After upgrading

- A script that sends a price list with `PUT /administration/model-prices` must send both fields. Read the list, change it and send it back whole.
- With sign-in enabled, nothing says whose the discussion templates and pinned teams are that an older version stored in a browser. Workforce keeps them unused and asks, showing only how many there are; the person adds them to their own or removes them, and may leave the question open. Old recent lists and the old workspace choice are dropped. With authentication off everything is kept without a question, and what a tab still running the older version saves later is merged in. Going back to an older version does not delete them, but that version does not show them; they are there again after the next upgrade. ([`saved-work.ts`](../ui/workforce/src/lib/saved-work.ts), [`older-work-notice.tsx`](../ui/workforce/src/components/workforce/older-work-notice.tsx))

### Decisions

- Mermaid's parsed diagram is checked for pictures instead of its text, since YAML and JSON can write one key in many ways; the finished drawing is checked again before it is shown.
- Templates, pinned teams and the workspace survive sign-out because they are the person's own work and preferences; only traces of use are removed.
- Saved work without an owner is asked about, neither deleted nor given to whoever signs in first. The question shows no names or contents, since the items may be somebody else's. An answer applies to the counted items only; if they changed meanwhile, the question is asked again.
- A change to templates or pins is applied to the list as stored, not as the tab last saw it, so tabs do not undo each other. Where an item exists twice, the copy under the person's own name wins.
- A diagram is also refused when `url(…)` stands only in a label: which text becomes a style differs between Mermaid's diagram kinds. The line under it says that it *may* ask for other content.

---

## chore(deps): security patch releases ahead of the Quarkus platform (2026-12-25)

**Repo:** EDDI · **Branch:** `chore/library-security-updates`

The newest Quarkus platform (4.0.2.1) does not carry these patch and minor releases yet, so `pom.xml` sets them itself:

| Library | From | To |
| --- | --- | --- |
| Netty | 4.2.20.Final | 4.2.22.Final |
| Vert.x | 5.2.3 | 5.2.5 |
| MongoDB Java driver | 5.14.0 | 5.16.0 |
| Jackson 3 (`tools.jackson`) | 3.1.9 | 3.1.10 |
| Jackson 2 | 2.23.0 | 2.23.1 |
| Reactor Netty HTTP (Azure OpenAI) | 1.3.9 | 1.3.10 |
| DOMPurify (Manager, Workforce, documentation site) | 3.5.1 | 3.5.2 |

- **One property each.** `netty.patch.version`, `vertx.patch.version`, `mongodb-driver.patch.version` and `jackson3.patch.version` are temporary: remove each one when the Quarkus platform manages the same or a newer version. `jackson2.version` replaces seven copies of the same number.
- **Enforcer floor.** The `ban-vulnerable-jackson3` rule now refuses Jackson 3 below 3.1.10.
- **Docs.** [`security.md`](security.md#dependency-advisories-assessed-and-not-overridden) no longer lists the MongoDB driver as waiting for the platform; the enforcer row in [`architecture.md`](architecture.md) names the new floor.

**Behaviour:** no configuration changes, and nothing to do after upgrading. Vert.x 5.2.5 matches route patterns with a new engine; EDDI registers only literal paths itself, so nothing changes for them.

---

## 🔐 fix(stores, audit, gdpr): credentials, limits, audit verdicts and exports say what is true (2026-12-25)

**Repo:** EDDI (`fix/store-audit-export-consistency`)

### What changed

- **Workflow and parser documents hide plaintext credentials from editors**, like the other configuration
  types. An administrator still reads them as stored. A document that carries the marker is not stored; the
  Manager says before saving which step to take: paste a `${vault:…}` reference, or ask an administrator.
  Moving a workflow to a new version of one of its resources works without touching the credential.
- **Conversation logs and approval details** show compiled prompts and audit data only to people who may see
  the agent's configuration. The user of the conversation and an approver without that right get the rest.
- **The agent limit of a tenant is exact**, also when several agents are deployed at once or on several nodes.
  The refusal says how many agents are allowed and in use, and what to do. At the limit a deployed agent can still
  be updated, and it keeps its place when its earlier version is undeployed while the new one loads. An agent that already serves when its
  deployment cannot be recorded stays in service and keeps its place until it is undeployed or recorded. The log says
  so and what to do: deploy it again once the database answers, or undeploy it. Nothing records it by itself.
  The answer of a waited deploy (`error` beside `READY`), the MCP tools (`deployError`), the Manager and Workforce say
  it, too. When the wait ends while the deployment is still being recorded, `error` says that this is not confirmed yet.
  If the agent was undeployed meanwhile, `error` says instead that it is not in service.
  The Workforce wizard shows such a warning again on every attempt until the workforce is saved.
  Four exceptions: in a cluster, while the
  shared list of deployments with `autoDeploy=false` cannot be read, such an agent on another node is not counted;
  a server that stands still for more than 10 minutes just before a deployment is recorded can exceed it by one;
  an agent that serves without a record is no longer counted by the other nodes once the database took no writes
  for more than 10 minutes; and an update of a deployed agent that overlaps with a new deployment and an undeploy of
  the earlier version can exceed it by one.
- **Listing quotas and reading or resetting the usage report a database that does not answer** with `503` and what
  to do, on both databases. PostgreSQL used to answer with an empty list, zero usage or a reset that was not made.
- **Audit verification reports `SIGNATURE_REMOVED`** for an entry without a signature that was written while
  the deployment was already signing. It counts as tampering. The Manager explains it. A signed entry earlier in
  the conversation is found, too, when it lies outside the range that is verified.
- **A GDPR erasure and export now cover** agent test runs, spending-control changes and the version 5 user data
  in `properties` and `properties_migrated_v6`. An erasure that runs beside an approval, a test run or another
  erasure is not undone by it. The export lists the test runs a person cancelled, too, also when the run
  was closed for another reason before it ended (new field `cancelledBy` on a run). A test run that is closed before
  it ended is remembered until its temporary conversations are deleted, also when its server stops first or its suite is deleted
  meanwhile (new field `conversationCleanup` on a run). Such a run, or one whose record cannot be read, is not removed when old runs are.
- **A permanent delete of a conversation that stops half-way can be finished.** The memory is now deleted last, so the
  retention sweep, an erasure and the clean-up of test runs still find the conversation, and its owner can repeat the
  delete. A GDPR erasure and export now also reach descriptors that earlier releases left without a memory. How an
  administrator finds them is in [GDPR](gdpr-compliance.md), under "A deletion is all or nothing".
- **A test conversation that could not be deleted when its run ended is deleted later.** The run shows
  `"conversationCleanup": "PENDING"` until then; its result does not change. Removing old runs checks this again in the
  delete itself.
- **A test run that is still running is not removed when old runs are.** A run whose result could not be stored is closed
  as `ABORTED` a few minutes later, also when its server did not restart.
- **Re-pointing a workflow step** (`PUT …/workflows/{id}/updateResourceUri`) matches the resource by its exact store, type
  and id, in the full and the relative spelling. The new URI has to be a complete `eddi://` URI.
  Re-pointing an agent at another version of a workflow (`PUT …/agents/{id}/updateResourceUri`) follows the same rule.
- **A sync or import refuses a new workflow with a hidden credential**, in the workflow itself or in a resource it
  names, before it creates any of its resources. An upgrade does the same for a workflow that exists already: nothing
  in that workflow is changed, and the refusal names the field and what to do. The other workflows are upgraded. A
  resource that is not written anyway, because the workflow has no step for it, does not hold the workflow back, and
  neither does a credential this instance has its own value for. If the source's steps cannot be applied after all,
  because a new resource could not be created, a workflow stored here with a hidden credential stays as it is; the
  report names the resources that were already written.
- **A sync or upgrade keeps the credential inside a workflow step** (a parser step's
  `semanticFallback.embeddingParameters.apiKey`, for example), like the credentials of the other configurations. A
  workflow that differs only there is shown as unchanged and is not written. A placeholder that an earlier sync left
  here is replaced once the source holds a vault reference, in every configuration. Where it is not certain which step a
  credential belongs to, the placeholder is written and a warning names the step that needs its credential.
- **An export names what is missing**: `failedCategories` covers every section, and `auditEntriesTruncated` says
  that only the newest 10,000 audit entries are included.
- Group ids are compared as text when group workspaces, group conversations and shared artifacts are looked up.

### Decisions

- The stored credential is never merged back into a document an editor saves: that would let an editor move it
  to a host of their choice.
- A place under the agent limit is reserved first and the agents are counted afterwards. The reservation is
  extended while the deployment runs and ends with it, or 10 minutes after the last extension if the server died.
  A deployment that lost it asks again before the agent goes into service, and ends in `ERROR` if the limit is full.
- The version 5 collections carry no organisation. Their erasure and export are limited to the caller's
  organisation like every other store; once a deployment tells organisations apart, a document assigned to none is
  reached by nobody's request, and the erasure or export says so in a notice.
- An erasure withdraws a pending spending-control proposal the person made, because the rule that nobody approves
  their own proposal compares the name. It also stops a test run of theirs that is still executing.
- Who last saved a deployment setting stays recorded; the GDPR page lists it and how to replace it.
- A workflow step has no id. The sync matches it by its type, and by its place or its content where a type occurs
  several times. It never guesses: a credential entered again costs less than one in the wrong step.

### After upgrading

- **Finish the upgrade on all servers before you rely on the agent limit.** A server of the previous version reserves
  no place, so agents deployed at the same time through old and new servers can exceed the limit.
- **Repeat every erasure made during the upgrade.** A server of the previous version does not erase agent test runs,
  spending changes and version 5 user data, and it can write back a spending change it had read before the erasure,
  with the erased name.
- **Before you upgrade the first server, start no more agent test runs and wait until the running ones have ended.**
  Start new ones only when all servers run this release. When a run ends on a server of the previous version, it removes the
  agent's oldest run records without looking whether their test conversations still have to be deleted. How to find
  conversations left that way, and what to check before deleting one, is in [GDPR](gdpr-compliance.md), under
  "Rolling upgrades".
- **Move plaintext credentials out of workflow steps and parser documents** into the secrets vault. Editors
  cannot save such a document until its credential is a reference.
- **Give every node the same audit signing key.** An entry written by a node without it is reported as
  `SIGNATURE_REMOVED`, also when the whole deployment ran without its key for a time. The moment signing began is
  recorded at the first start of this release.
- **Keep the clocks of the servers in agreement**, well under 10 minutes apart. Otherwise the agent limit and the
  spending ceiling can be exceeded, see [Tenant quotas](tenant-quotas.md#clocks-of-the-servers).
- **Repeat an erasure** that was done before this release if the person started test runs, proposed or decided
  spending changes, or used version 5.
- PostgreSQL gets the table `tenant_agent_reservations` by itself.

The Manager loads the Platform Operator's prompt on demand, which keeps every page's first load within its budget.

### Before going back to the previous version

- **First start no new agent test runs, and wait until the running ones have ended** (status `RUNNING` in
  `GET /agenttests/runs/{runId}` and in the list of an agent's runs). A run that ends later can still leave work behind.
- **Then wait until no closed agent test run has conversations left to delete, and keep this version running until
  then.** The previous version does not find those runs, for example one closed by an erasure, so their temporary
  conversations would stay. A run that still
  has some shows `"conversationCleanup": "PENDING"` in `GET /agenttests/runs/{runId}` and in the list of an agent's
  runs. To check all of them at once, count them in the database: MongoDB
  `db.agenttestruns.countDocuments({conversationCleanup: "PENDING"})`, PostgreSQL
  `SELECT count(*) FROM resources WHERE collection_name = 'agenttestruns' AND data->>'conversationCleanup' = 'PENDING'`.
  A running server deletes them, usually within 20 minutes after the run was closed. If a delete fails, its log says why,
  and it tries again at least once an hour. If the previous version runs already, start a server with this release again
  later: it finds the runs that are still stored and finishes.

**Docs:** [Security](security.md), [Audit ledger](audit-ledger.md), [GDPR](gdpr-compliance.md),
[Tenant quotas](tenant-quotas.md)

---

## 🔒 fix(tools, hitl, llm): stricter checks around tool calls and LLM steps (2026-12-25)

**Repo:** EDDI (`fix/tool-call-and-llm-step-checks`)

### What changed and why

**Tool approvals**

- **What an approver sees is what runs.** Tool arguments are redacted field by field as JSON ([`JsonArgumentRedactor`](../src/main/java/ai/labs/eddi/secrets/sanitize/JsonArgumentRedactor.java)): keys and structure stay, only secret values are masked. An object below a credential-named field is shown field by field when its names are ordinary ones, otherwise masked as one value, since a name could be the secret. Arguments that are not exactly one JSON object (a repeated field, text after it) are marked `argsTruncated`, the surfaces say why (`argsNotShownReason`: `TOO_LARGE` or `NOT_ONE_JSON_OBJECT`; `detail=full` over REST and MCP carries it too), and an approval does not run them. Every approval read judges this from the arguments the call would run with, on MongoDB and PostgreSQL, so a pause stored before the upgrade is shown correctly too. An httpcall tool refuses such arguments before the gate. Ordinary calls look as before. The preview URL stays readable around a masked value.
- **Slack "Edit & approve"** is not offered for a call with masked values that cannot be put back safely; the card says that the call can be edited in the Manager.
- **Text beside a gated call.** What a model writes next to a call that waits for approval runs through the task's `outputGuardrails` before anybody sees it. A redaction rewrites it; a block or a failure drops it and the pause shows its pending message alone. The pause always happens. A task with `addToOutput: "false"` shows no such text.
- **"Make permanent" on a suspended category** keeps protecting running conversations: the suspension stays active for agent versions before the new one (`suspension.permanentFromVersion`) instead of being lifted at once. The Manager says from which version these calls always need approval. A node of an earlier release that rewrites the entry drops that version; it is restored from the applied recommendation. A new suspension always covers every version, also when an earlier one was made permanent at the same moment.

**HTTP calls**

- **Model-supplied arguments are escaped in form, XML and multipart bodies too**, not only in JSON ones. Text such as `Tom & Jerry` or `50% off` arrives unchanged at the receiver. A body the arguments would break is refused with a reason. Deployment logs a warning for a body type whose arguments cannot be escaped. In a multipart body only the values a part's header prints are held to the header rule, so a file's text may have line breaks and quotes beside its name; deployment warns about a header read that cannot be followed. Where the alternatives of a section or the passes of a loop end differently, the stricter place counts. Deployment also warns about an argument in an XML CDATA section, where a receiver does not decode entities, and about a computed read of an argument's field inside `{#with argument}`. `{json:serialize(…)}` of a field, a loop variable or a `{#let}` is the JSON of the original value.
- **A `${connection:…}` reference is honoured only where an author wrote it** (the header itself or a `${vars:…}` variable), not when it comes out of a stored vault value. The chat user is asked to enter their own key; the log names the header, and so does the task error for whoever may edit the agent.
- **Failure messages** no longer carry a secret in its URL-encoded form, and a failed request is logged with its method and origin only.

**Agent tests**

- A test suite that uses a secret limited to certain hosts is refused when it is saved and when a run starts, naming the secret and what works instead.

**LLM steps**

- **Rolling summary:** stored properties are sent to the summarizer as input data, screened by the task's `inputGuardrails` and bounded, instead of as part of its instructions.
- **`REFUSE_WHEN_BUDGETED`** now also counts the agent's `maxCostPerConversationUsd` for a guardrail's own model call.
- **Audio transcription (OpenAI)** uses the same HTTP client as the chat models: a bounded response, and the destination checked on every request.
- **Model, embedding and MCP servers on a plain `http://` URL** are asked with HTTP/1.1 again, without an offer to upgrade to HTTP/2 that some local servers answer by dropping the request body. `https` is unchanged.
- **A document image or audio request that was refused before it was sent** (its address is not allowed) no longer counts as spend.
- Several text patterns (numbers in cited summaries, document part names, URLs in error messages) take time in proportion to the text's length.

### After upgrading

- **Several nodes:** finish the upgrade on all nodes before anybody approves a waiting tool call or presses "Make permanent". A node of the earlier release does not have the new checks: it runs a call this release would refuse, and lifts the suspension at once.
- **After a rollback,** check the Oversight page: a suspension that covered only older versions covers every version again, and one made permanent on a node of the earlier release is lifted; suspend it again where needed. Reject, do not approve, a waiting call that was shown as not runnable.
- **HTTP-call templates that already escape a form or XML value by hand** would escape it twice. Remove the manual escaping, or set `escapeToolArguments: false` on that call. Deploying the agent logs a warning that names the call and the expression, also for an argument that used to add whole `key=value` fields to a form (`a=b&{extra}`), for one in an XML CDATA section, and for a field read inside `{#with argument}`.
- **A vault secret whose value is a `${connection:…}` reference:** write the reference in the header, or move it to a global variable.
- **Agent test suites that use host-limited secrets:** create a test secret without a host limit for them. Such a suite cannot be saved or run until then.
- **A suspension you made permanent** is listed on the Oversight page until somebody lifts it. Deploy the new version, and lift it when no conversation runs on an older one.
- **An unpriced guardrail model** under `REFUSE_WHEN_BUDGETED` and an agent cost ceiling is now refused, so its `failMode` applies. Add a price for the model.
- **The Platform Operator** has a new prompt revision; the Manager offers the upgrade.

### Design decisions

- The suspension stays active rather than being copied into old versions: an agent version is never changed after it was written.
- Azure's transcription and chat models keep the Azure SDK's own HTTP client; their destination is checked before the client is built.

---

## 🔒 fix(vault, mcp, openai, spaces): grant lists are tagged, unbound sealed data retires itself, MCP sessions belong to their opener, the /v1 key must be a real one (2026-12-25)

**Repo:** EDDI (`fix/vault-and-session-binding`)

### What an operator has to do after upgrading

Nothing, in the normal case. Read the startup log once: it says what the vault migrated
and when the last pass of the two upgrade windows is due.

- **Rolling upgrades that take longer than a day:** set `eddi.vault.binding-settle-period`
  to something longer *before* the first node of the new version starts.
- **`/v1` with a shared key and authentication on:** a production start is now refused
  when `eddi.openai-compat.api-key` is `sk-eddi-demo`, `sk-eddi-change-me`, shorter than
  16 characters or of fewer than 6 distinct characters. Replace the key
  (`openssl rand -hex 32`), or start once with `eddi.openai-compat.allow-weak-api-key=true`
  to get there. Without authentication (the demo stack) the start only warns.
- **`eddi.vault.grant-binding` with a misspelled value** no longer starts; it is `auto`,
  `enforce` or `off`.
- **Once the upgrade has settled** (the log says "Every sealed value is bound to its
  row", and no secret is listed as refused): optionally set
  `eddi.vault.grant-binding=enforce` and `eddi.vault.accept-unbound-legacy-data=false`.
  Both pin the result outside the database.
- **After restoring secrets from another copy, or after a rollback to the previous
  version in which grants were edited:** secrets may be listed as needing review. Confirm
  them on the Secrets page, or all at once with
  `POST /secretstore/secrets/admin/accept-stored-grants`.

### What changed and why

**1. A secret's grant lists carry a keyed tag.** `allowedAgents` and `allowedHosts` are
plain columns that a grant edit rewrites without touching the value, and an empty list
means "no limit". Each list is now stored with an HMAC-SHA256 tag
over the tenant, the key name and the list's meaning, under a key derived from the
vault's KEK-wrapped checksum key (`VaultGrantBinding`). Every write of a list writes its
tag in the same statement, on MongoDB and PostgreSQL (two new nullable columns,
`allowed_agents_tag` and `allowed_hosts_tag`; two new document fields). Before a secret
is resolved, and before its grant is read for a decision (`getMetadata`), both tags are
checked (`VaultGrantGuard`). A list without a valid tag is refused with a message for
the administrator; the listing marks it (`grantUnverified`), the Manager shows it on
the row with a one-click confirm, and the startup log names every such secret.

- *One tag per list*, not one for both: a grant edit and a host edit are independent
  single-column writes, and a combined tag would be broken by two legitimate edits at
  the same time.
- *The meaning is tagged, not the spelling*: every way to write "all agents" gives one
  tag, order and duplicates do not matter, and an absent host list equals an empty one,
  so the two stores verify alike.
- *Not in the tag*: ciphertext and DEK generation. Value, DEK and KEK rotations leave
  tags valid.
- *`getMetadata` checks, `getStoredMetadata` does not.* The host check after a cached
  resolution and the resolver's grant cache both read the grant through `getMetadata`,
  so it has to be checked there too. The administrator's views and edits use the new
  `getStoredMetadata`, because a grant that is not believed must still be visible and
  replaceable.

**2. Upgrade without a migration step.** The first node that starts with the check
writes a signed record of when it did. For `eddi.vault.binding-settle-period` (24 h) a
list without a valid tag is accepted, tagged (a guarded write: the list must still mean
what was read) and logged. That is no weaker than before the upgrade and is what lets
nodes of the previous version keep editing grants in a mixed cluster. A pass at every
start (`VaultBindingMigration`, off the startup thread) tags what nobody reads. The end
of the period refuses nothing by itself; see 12.

**3. Values sealed without row binding retire themselves.**
`eddi.vault.accept-unbound-legacy-data` used to default to `true` for good, and sealed
runtime data (OAuth grants) was re-sealed only by a DEK rotation. The property is now
unset by default. The same startup pass re-seals named secrets nobody has read and, via
the new `SealedDataRotationParticipant.rebindAll`, OAuth grants on the generation they
are on. A pass that finds nothing left records it; unbound values that still appear
inside the settle period are accepted, and they are refused once the last pass at the end
of the period has found none either (see 12). An explicit `true` or `false` wins.

**4. An MCP session answers only the account that opened it** (`McpSessionOwnership`,
a Vert.x filter below authentication). Another account naming the `Mcp-Session-Id`
gets `404`, like an unknown session, for calls, the event stream and termination. The
principal name is compared, so a renewed token keeps the session.
`eddi.mcp.bind-sessions-to-caller=false` turns it off.

**5. `tools/list` shows a caller the tools of their roles** (`McpToolFilter`, from the
existing `McpToolTiers`). Listing only: a call is still judged by name and then by the
tool's own gate, so a hidden tool still answers `FORBIDDEN`. The filter never throws
(the MCP server reads a throwing filter as "yes"). `cacheScope` is `PRIVATE`.
`eddi.mcp.role-aware-tool-list=false` turns it off.

**6. The `/v1` shared key is judged** (`OpenAiApiKeyStrength`), as the vault master key
is: see above.

**7. Sharing by address refuses instead of guessing.** A bare e-mail address that is one
account's principal or sign-in name and another account's *verified* e-mail is refused,
naming both as `user:<principal>`. The explicit `user:` form means exactly that
principal when one exists, so the refusal's own advice works.

### The failure matrix for 1–3, and the test that holds each row

| State | Outcome | Test |
| --- | --- | --- |
| Row written by this version | verifies, inside and after the window | `VaultGrantBindingTest.NewRow` |
| Grant edit, guarded grant edit, host edit, value rotation | still verifies | `NewRow.everyWriteKeepsTheTag` |
| DEK rotation, KEK rotation | tags untouched, still verifies | `NewRow.rotationsKeepTheTags` |
| Row from before the tags, inside the window | resolves, is tagged on read or by the startup pass | `OldRow` |
| Row from before the tags, never touched, deployment off until twice the period | refused, listed, one call repairs | `OldRow.afterTheWindowItNeedsConfirmation` |
| Old-version node edits late in the window, nobody reads the secret | tagged by the last pass, not refused | `TheLastPass.coldEditIsTaggedByTheLastPass` |
| Period over, last pass not finished | still accepted (and the read asks for the pass); the listing agrees | `TheLastPass.nothingIsRefusedBeforeTheLastPass` |
| Last pass recorded | every node refuses a list without a valid tag at once | `TheLastPass.afterTheLastPassEveryNodeRefuses` |
| Node starts after the deadline, pass not recorded | that start runs it | `TheLastPass.aLateStartRunsTheLastPass` |
| Last pass began early, or a row could not be tagged | nothing recorded, owed again, repeated | `TheLastPass.anUnfinishedPassRecordsNothing`, `VaultBindingMigrationTest` |
| Record of the last pass removed or damaged | damaged counts as recorded; removed reopens until twice the period at most | `TheLastPass.theRecordOfTheLastPassCannotBeUsedToReopen`, `theLastPassIsOwedForOneMorePeriodOnly` |
| List changed or tag removed after the window | refused | `ChangedOutsideEddi` |
| Tag and list taken from another row | refused | `NewRow.tagsAreBoundToTheRow` |
| Old-version node edits or creates inside the window | accepted and tagged | `MixedCluster` |
| Old-version node edits after the last pass | refused until confirmed; the edit is kept | `MixedCluster.oldNodeAfterTheWindow` |
| Second new node starts later | shares the first node's window | `MixedCluster.theWindowIsTheDeploymentsNotTheNodes` |
| Record removed, tagged rows exist | no new window, refused | `Record.removedRecordDoesNotReopen` |
| Record and tag key removed | no new window either: the rows still carry tags | `Record.removedRecordAndKeyDoNotReopen` |
| Record removed, tag key damaged | tagged row refused, message names `adopt-master-key` | `Record.removedRecordAndDamagedKeyRefuse` |
| `enforce`, store without metadata | refused | `NoMetadata.enforceRefusesWithoutMetadata` |
| Tagging loses its race to an untagged change | not reported as tagged or accepted, stays refused | `OldRow.lostRaceIsNotReported` |
| Confirming lists that are no longer stored | `CHANGED`, nothing tagged | `OldRow.confirmOnlyWhatWasShown` |
| Record forged | not believed | `Record.forgedRecordIsNotBelieved` |
| Whole store restored from before the upgrade | migrated again, without a restart | `Record.restoredOlderStoreIsMigratedAgain` |
| Record and every tag removed | indistinguishable from "not upgraded"; only `enforce` refuses | `Record.everythingRemovedLooksLikeAFirstUpgrade` |
| Secrets from before the tags restored into an upgraded store | refused; `accept-stored-grants` repairs all | `RestoredCopy.olderSecretsIntoNewerStore` |
| Older list and its own older tag put back | verifies (a tag is not a version) | `RestoredCopy.olderStateOfTheSameRow` |
| Tag key stored but does not open | every row refused, tagged or not; `adopt-master-key` is the way back | `Unusable.anUnusableKeyRefusesUntaggedRows` |
| Database does not answer | untagged row as before, tagged row refused with "try again" | `Unusable.aStoreFailureIsNotADamagedKey` |
| List with an entry that is not text | that row alone refused and marked; a grant edit repairs it | `MalformedList` |
| Tag key replaced (`adopt-master-key`) | every list tagged anew by that explicit admin action | `ReplacedKey` |
| Store without metadata | nothing recorded, nothing refused | `NoMetadata` |
| Unbound named secret nobody reads; unbound OAuth token | re-sealed by the startup pass | `VaultUnboundRetirementTest.passResealsEverything`, `ConnectionGrantResealerTest` |
| Clean pass, period over, last pass clean | unbound refused, on every node | `retiresAfterTheLastPass` |
| Unbound value written late in the period, nobody reads it | re-sealed by the last pass, not refused | `anOlderNodeWritingLate` |
| Unbound value read inside the period | accepted; the read writes no vault metadata | `aReadInsideThePeriodChangesNoRecord` |
| Last pass leaves a value, or began before the period ended | nothing recorded, owed again | `anUnfinishedLastPassIsRepeated`, `aPassAcrossTheDeadlineIsNotTheLastPass` |
| Something could not be re-sealed | nothing recorded, everything keeps opening | `notCleanMeansNotRetired` |
| Copy restored from before the binding, after retirement | refused; `=true` + restart brings it back | `restoredCopyIsRecoverable` |

**8. What a confirmation covers.** `PUT …/grant` confirms the lists the request carries
and no other; when the other list still awaits confirmation the answer carries
`grantUnverified` and a note. `POST …/grant/accept` takes the lists that were reviewed
and answers `409` with the current ones if they changed. A confirmation or a startup
pass reports a secret only when its tags were really written. The Manager sends the
row's lists with "Confirm as shown" and both lists from the access dialog.

**9. When the tag key is unusable.** Tagged secrets are refused whether or not the
record is present, the listing keeps working and marks them, and the confirm calls
answer `409` naming `adopt-master-key`. A record that is missing while any secret
carries a tag, valid or not, opens no new window. Under `enforce` nothing passes
unverified, a store without vault metadata included.

**10. MCP with lazy authentication.** The session check resolves a deferred identity
instead of reading "nobody", and a request whose credentials nothing resolved owns
no session.

**11. Review follow-ups.** Confirming a grant is one guarded statement over both lists
and both tags on MongoDB and PostgreSQL (`confirmSecretGrantTags`), so one list is never
confirmed without the other. The bulk call returns `unresolved` next to `accepted`.
`PUT …/grant` takes `expectedAllowedHosts` and writes the host list only if it is still
the one that was loaded; the Manager's dialog sends it. The startup pass counts a row it
could not inspect as not confirmed, so an interrupted pass does not start the countdown
for unbound values, and it asks for the window's deadline for every row. The MCP session
check also covers a path-named session when the header is present, and forgets a
session only after the endpoint has ended it. The signed-in e2e stack uses a shared key
the new `/v1` check accepts.

**12. The end of the settle period is a pass, not a timer.** A grant edit or a sealed
value that a node of the previous version wrote late in the period, on a row nobody read
before the deadline, used to be met for the first time after it and refused. Now the end
of the period starts one more pass over everything (`VaultBindingMigration` waits for
the deadline in a virtual thread and takes a ten-minute claim; a node that finds the
pass claimed stands back and walks the rows itself only if the records then still say a
pass is owed. An unfinished pass is repeated after 1, 5, 15, 60 and 60 minutes, and then
hourly for as long as grant lists are owed; a start after the deadline runs it too, and
a read that meets such a row asks for it). Refusal starts when that pass has finished and recorded so
(`vault-grant-binding-final`, `vault-unbound-data-retired-final`, both signed). A pass
counts as the last one only if it began after the period had ended and left no row
untagged or unbound. `enforce` and an explicit `accept-unbound-legacy-data` are
unchanged: they never wait.
For grant lists the pass is owed for one more period at most. Without that bound,
taking the record of the last pass away (or putting an earlier copy of the vault
metadata back) would have made the pass look owed for ever, and a changed list would
then have been tagged long after the upgrade. Both instants come from the signed
"since" record, so nothing written to the database moves them. For unbound values no
such bound is added: an absent record already means "accept" there by design, and
`=false` is the setting that does not depend on the database. Reading an unbound value
no longer withdraws the record, so an allowed read does not depend on a metadata write.
`adopt-master-key` removes the record of an earlier window's last pass, so the window it
opens ends with a pass of its own.

**13. More review follow-ups.** The MCP session check also matches the endpoint below
`quarkus.http.root-path`. The background re-seal of an OAuth grant writes only if the
row still holds the access-token IV it read, besides the version: a grant that was
disconnected and linked again starts at the same version (`updateSealedTokens`, MongoDB
and PostgreSQL). Sharing and ownership transfer check the caller's authority over the
resource before the directory is asked who an address belongs to, so the refusal that
names the candidate accounts reaches only somebody who may share it; the wording for
two accounts holding the same verified address no longer speaks of a sign-in name.
Confirming one grant drops cached values before the grant is read back, and also when
a repeated call finds it verified already. The legacy SSE transport's first-use rule is
documented. The Secrets page uses the shared `Button`.

**14. The worker's question has three answers; a confirmation answers with what it wrote.**
Whether a last pass over the grant lists is still owed is now asked in two ways. A read
keeps its answer at once and stays closed when the record cannot be read. Whoever runs
the pass gets `OWED`, `NOT_OWED` or `UNKNOWN` (`VaultSecretProvider.LastPass`): a pass
that failed, or a record that could not be read, is `UNKNOWN`, and the pass then goes on
at its longest interval (hourly) instead of stopping. It stops only on `NOT_OWED`, which
comes from the record of the last pass or from the clock (twice the period). A repeat
logs a failure once per run of failures and a report only when it differs from the last.
`POST …/admin/accept-stored-grants` answers with each grant exactly as it was confirmed
(taken at the write, not read again). Each secret is confirmed by its own write, so a
call that fails part-way now answers `500` and still lists what it had confirmed, since
a repeat finds those verified and does not name them; the restore guide says so and
points to the `[SECURITY]` log lines for an answer that was lost.
`POST …/{key}/grant/accept` drops the cached value and grant of that one secret, on
every node, with the existing single-secret event, instead of everything.

**15. Two more follow-ups.** A row the last pass refuses only because the record of
the last pass could not be read at that moment leaves the pass unfinished, so it is
repeated instead of ending the window over a row it never tagged; a row refused because
that record is really there stays refused. When `adopt-master-key` tags the grant lists
anew and that stops part-way (or a list changes under it), the adoption's own handler
logs the way back as before, and the answer now carries `grantsNeedConfirmation: true`
with a sentence naming `accept-stored-grants`; what was tagged stays tagged.

**16. A key that does not open, lists that are not text, and who confirmed.**
- `auto` now tells a tag key that is stored but does not open from a store that keeps no
  metadata. In the first case every secret is refused, tagged or not, with the way back in
  the message and one `[SECURITY]` line; the second is as before. A database that does not
  answer is reported as that and not as a damaged key.
- `adopt-master-key` returns the grants it tagged anew (`accepted`, `unresolved`, as
  `accept-stored-grants`) and says to restart every other server: each reads the key once.
  Reading it again on a failed check was considered and left out, because it would not
  cover what such a server writes.
- `eddi.vault.grant-binding` is read once at startup, and an unknown value stops the start.
- A grant list with an entry that is not text is refused and marked on its own; the
  listing, the bulk confirmation and the passes go on, and `PUT …/grant` replaces it (a save
  in the Manager's access dialog does too when the entry is `null`).
- A session of the older MCP transport is recorded for its first caller only once the
  endpoint accepted the message, and ids over 256 characters are refused.
- Every confirmation names its actor in the log and in the audit ledger
  (`vault.grant.confirm`).

The Manager loads the Platform Operator's prompt on demand, which keeps every page's first load within its budget.

### Design decisions

- **Time, not membership, ends the window, and a pass, not the clock, starts the
  refusals.** The cluster knows its live members, but a node of the previous version
  does not advertise a version, and a single node has no cluster. A period is simple to
  state and to change; the pass at its end is what makes "finish the rollout within
  the period" sufficient for rows nobody reads.
- **The last pass is a waiting thread, not a stored schedule.** It runs once per
  deployment; a system schedule would add a stored, listed, reserved-name schedule for
  that. Correctness does not depend on one node running it: every write is guarded on
  what was read.
- **Fail closed after the window, with one call to repair.** No path makes a secret
  unreadable for good: a refused secret is confirmed with one click or call, and an
  unbound value is brought back with one setting and a restart.
- **What stays possible, and is documented:** an older list put back with its own older
  tag verifies; and somebody who can write the database can remove the record *and*
  every tag, which looks like a deployment that has not been upgraded.
  `eddi.vault.grant-binding=enforce` and `eddi.vault.accept-unbound-legacy-data=false`
  close the second.
- **The shipped realm's `eddi-mcp` client is unchanged.** Its scope mapping is exactly
  the five roles the MCP tool tiers use, and `offline_access` has to be a *Default*
  scope: MCP clients request only the scopes EDDI advertises, so an Optional one is
  never asked for and logins would again end with the 30-minute SSO session.

**Files:** [`VaultGrantBinding.java`](../src/main/java/ai/labs/eddi/secrets/crypto/VaultGrantBinding.java),
[`VaultGrantGuard.java`](../src/main/java/ai/labs/eddi/secrets/impl/VaultGrantGuard.java),
[`VaultUnboundRetirement.java`](../src/main/java/ai/labs/eddi/secrets/impl/VaultUnboundRetirement.java),
[`VaultStateMarker.java`](../src/main/java/ai/labs/eddi/secrets/impl/VaultStateMarker.java),
[`VaultBindingMigration.java`](../src/main/java/ai/labs/eddi/secrets/impl/VaultBindingMigration.java),
[`VaultSecretProvider.java`](../src/main/java/ai/labs/eddi/secrets/impl/VaultSecretProvider.java),
[`MongoSecretPersistence.java`](../src/main/java/ai/labs/eddi/secrets/persistence/MongoSecretPersistence.java),
[`PostgresSecretPersistence.java`](../src/main/java/ai/labs/eddi/secrets/persistence/PostgresSecretPersistence.java),
[`RestSecretStore.java`](../src/main/java/ai/labs/eddi/secrets/rest/RestSecretStore.java),
[`ConnectionGrantResealer.java`](../src/main/java/ai/labs/eddi/connections/grants/ConnectionGrantResealer.java),
[`McpSessionOwnership.java`](../src/main/java/ai/labs/eddi/engine/mcp/McpSessionOwnership.java),
[`McpToolFilter.java`](../src/main/java/ai/labs/eddi/engine/mcp/McpToolFilter.java),
[`OpenAiApiKeyStrength.java`](../src/main/java/ai/labs/eddi/integrations/openai/OpenAiApiKeyStrength.java),
[`OpenAiStartupGuard.java`](../src/main/java/ai/labs/eddi/integrations/openai/OpenAiStartupGuard.java),
[`UserDirectory.java`](../src/main/java/ai/labs/eddi/engine/security/spaces/directory/UserDirectory.java),
[`secrets.tsx`](../ui/manager/src/pages/secrets.tsx);
docs: [`secrets-vault.md`](secrets-vault.md), [`mcp-server.md`](mcp-server.md),
[`open-webui-integration.md`](open-webui-integration.md),
[`configuration-reference.md`](configuration-reference.md), [`metrics.md`](metrics.md).

### Not run locally

The new MongoDB and PostgreSQL statements run against real databases in
`MongoSecretPersistenceTest` and `PostgresSecretPersistenceTest` (Testcontainers).
`McpCallerIdentityIT` drives the listing and the session check through the real MCP
transport with two accounts; like every `*IT` it runs in CI and was not run locally.

---

## Recover from dropped connections: pgvector pools and model calls (2026-12-24)

**Repo:** EDDI. **Branch:** `fix/connection-recovery`. Both found by running the document features on live instances.

- **pgvector knowledge bases stayed broken after PostgreSQL dropped their connections.** The pool that pgvector knowledge bases share since the v2 layout (not in 6.7.1) never checked a connection, so after a restart or a failover it lent the same dead ones again and again. While the pool was in use they were never idle long enough to be closed: every search answered `502` for as long as it was observed (198 s), the semantic document search fell back to the lexical one, and deleting chunks and a GDPR erasure failed with the server back up. `PgVectorConnectionPools` now checks each connection when it is borrowed, for at most 2 seconds, and replaces a dead one; one that dies while it is borrowed fails that caller and is discarded, also when the server ended the session itself (`57P0x`). The pool itself has no limit on how often it replaces a failed one, so a server that accepted logins but answered the check too slowly would have held the caller for ever: a borrow now stops replacing after 30 seconds and fails with an `SQLException` (usually within a minute, including the connection it was opening). A login is now limited to 30 seconds as well: the driver waits for ever for a server that takes the TCP connection and never answers.
- **A model call whose connection was closed without an answer was not retried.** The JDK's HTTP client reports it as a plain `IOException` ("header parser received no bytes" on HTTP/1.1; "Connection closed", "Idle connection closed by HTTP/2 peer" or a stream reset on HTTP/2), which `LlmFailureClassifier` did not know. An expired keep-alive connection was enough to end a document summary, and the same classifier serves chat calls. These failures now count as transient, like "connection reset" did, so the configured retries apply. The words count only on an `IOException`, and an HTTP/2 stream reset only with a reason that does not blame the request. Memory consolidation (Dream) has a check of its own, which now shares this part, so such a failure no longer fails the schedule. A failed consolidation call now counts toward an explicitly set `maxSummarizationCalls`.

- **Test only:** `ScheduleClaimEmailGateTest` removes schedules other test classes left in the shared PostgreSQL container. It failed in CI
  whenever such a class ran before it in the same JVM.

**Design decision:** checking on every borrow costs one round trip to PostgreSQL. A check only of connections idle for a while would save it, but would still lend dead connections in the first moments after a failover.

---

## Decision Log

_For recording decisions that come up during implementation that aren't in the plan._

| Date       | Decision                                                              | Context                               | Alternative Considered                                      |
| ---------- | --------------------------------------------------------------------- | ------------------------------------- | ----------------------------------------------------------- |
| 2026-12-28 | Old Decision Log and Regression Notes rows are archived by month; each register keeps at most an eighth of the rotation target | The registers alone had outgrown the target, so rotation could not run | Raising the cap (forbidden); a separate register archive file (the archive directory admits only months) |
| 2026-12-25 | Override Netty, Vert.x, the MongoDB driver and Jackson 3 ahead of the Quarkus platform | Security releases exist and the newest platform does not carry them | Waiting for the next platform release |
| 2026-12-25 | A secret's grant lists are believed only with a keyed tag; rows from before are tagged during a 24 h settle period and by a last pass at its end, after which a list without a valid tag is refused until an administrator confirms it | The ciphertext was bound to its row, the grant lists were not | AAD over the grant (needs the DEK and a re-seal on every grant edit; a mixed cluster would make secrets unreadable); one tag over both lists (broken by two concurrent legitimate edits); flipping `accept-unbound-legacy-data` to false (breaks upgrades) |
| 2026-12-23 | An agent delete with `endAllActiveConversations=true` deletes first and ends the conversations after | Ending first could not be undone when the delete was then refused for a version saved meanwhile (issue 1571) | A cluster-wide lock on the agent for the length of the delete |
| 2026-12-23 | An alert-rule `PUT` without a `version` keeps replacing the stored rule | API clients written before the field existed send none and must keep working (issue 1743) | Refusing it with `400` or `409`; an `If-Match` header as the model price catalog has: the rule is read and sent back whole, so the field travels with it |
| 2026-12-23 | `on-contributor-erasure` has no default; the team library does not start without it | Keeping and deleting a leaver's documents are both defensible, and neither can be undone for the other | Defaulting to `keep`: a deployment would hold leavers' documents without anybody having decided it |
| 2026-12-23 | Review items are found again by the stored pseudonym, not remembered by the participant | Participants are singletons: nothing leaks between concurrent erasures, and a repeated erasure lists the same documents | Collecting the items during the erase |
| 2026-12-23 | A team counts as gone only when a working user directory that knows other teams knows nobody in it | The only evidence of a team is people's sign-in; an outage or a broken claim mapping must not delete a library | Also counting agents or groups filed in the space as proof that the team exists: they outlive a team |
| 2026-12-23 | Grants of leavers are withdrawn on the user's own token only | A turn of an approver or a schedule has no teams, which means unknown, not left | Pruning from the user directory's last-seen teams |
| 2026-12-23 | New agent signing keys default to ML-DSA-65, ahead of the plan's triggers | Generating a key is an explicit admin action, so nobody is moved without asking, and an admin who names no algorithm should not get the weaker one. ML-DSA-65 over 87: about 30 % smaller signatures; CNSA 2.0 users choose 87 per key |
| 2026-12-22 | A GDPR redaction keeps a dropped agent signature as evidence; only a superseded or unavailable key leaves a row unsigned | A marker is a claim the audit HMAC key holder can write, and a verdict must not rest on a minimum that can be lowered again | Trusting the marker's claim; dropping signatures of below-minimum keys |
| 2026-12-22 | A personal knowledge base has one server-recorded owner, fixed at creation, instead of a `runAsPrincipal` per source | One owner per knowledge base means whose grant is spent and who may read are the same field, so the two cannot drift apart. The cost is one knowledge base per person |
| 2026-12-22 | Nothing from an `OWNER` knowledge base is retrieved in a group conversation | An answer there is read by the other members and kept in the transcript, whoever asked. The owner can ask in a conversation of their own |
| 2026-12-22 | SharePoint folder scope lists the folders on every run instead of keeping a folder index beside `delta` | `delta` covers only a library's root, reports no paths, does not return the files below a renamed folder, and does not say whether it returns those of a moved one. An index would have to repair that in both databases; a listing needs no state and finds every move by absence. The cost is one request per folder per run |
| 2026-12-21 | The run and day dollar ceilings and Drive's unit ceiling stop a run with Phase F's `BUDGET_EXHAUSTED` and settle at the cost Phase F's charge computes | One stop reason and one figure of spend across every window; a second ledger beside the month's counter could disagree with it | A separate `BUDGET` stop reason with its own tenant charge and price rule |
| 2026-12-17 | shareWithGroup delivers through the live GroupConversation (memberShares with per-member deliveredTo), schema version 9 | An older pod's re-save would lose pending deliveries and reset the cap count; the bump makes it refuse the document | No bump (fails soft, but loses deliveries); a store write from the tool (clobbered by the loop's next whole-document write) |
| 2026-12-17 | PDFBox's brute-force repair scan is bounded by a pre-count of the markers it can store | Its marker map sits outside the counting resolver, and an intact file with one dangling reference triggers it after the resolver is gone; a 20 MB file loaded and held 153 MB | Refusing lenient repair above a file size (refuses genuine damaged files, bounds nothing exactly); a regex pre-scan of xref sections (bypassable) |
| 2026-12-16 | MongoDB client reads from the primary by default; secondary reads only explicit and allow-listed | Three read-your-own-write failures under `nearest()` despite ~30 per-store primary opt-ins; 42 of 69 Mongo classes still had a must-see-own-writes read on `nearest()` | Keep `nearest()` and add more per-store opt-ins (not enforceable by a guard); causally consistent sessions (do not span requests or nodes) |
| 2026-12-16 | Production image: G1 with GC_TIME_RATIO=12, GC_MIN_HEAP_FREE_RATIO=40, GC_MAX_HEAP_FREE_RATIO=70 | The base image passes ParallelGC-tuned ratios (4/10/20) to G1; local load test on the product image: pause share 3.56 % → 1.21 %, 5.1 → 1.5 collections/s, +80 MB container memory; CPU per turn not established (host contention) | Keeping the base-image ratios; ParallelGC with GC_TIME_RATIO=19 and generational ZGC remain documented options, not measured against this setting |
| 2026-12-16 | Document, do not guard, the heap-free ratio pair | Overriding only GC_MAX_HEAP_FREE_RATIO below 40 now stops the JVM at start-up | An entrypoint wrapper that reconciles the pair (more moving parts in the start path than the hazard justifies); computing ENV conditionally (Dockerfile cannot) |
| 2026-12-16 | OIDC token cache max-size 25000, TTL and clean-up interval unchanged | 12,000-user load test: most tokens missed the 1,000-entry cache, about 1.3 ms Keycloak CPU per turn | Lengthening the TTL (widens the revocation window); shortening the clean-up interval to shrink both memory and the window (left for a separate decision) |
| 2026-12-12 | `eddi.propertyValue` escapes for SmallRye Config 4, and only a value holding `${` | Quarkus 4 (#1583) brought SmallRye Config 4.2, which expands only a value holding `${` and reads every other value as written; the SmallRye 3 escaping left a backslash before every `$`. No spelling reads back the same under both versions, so images up to 6.7.1 keep changing `$$`, `\$` and a backslash next to `${` |
| 2026-12-08 | One predicate, `ConfigChangeRequestFilter.recordsChange`, decides both where a note is read and which ledger records carry the changeset and note digest | A note accepted for a write whose ledger record did not sign it (sharing) left that class of change without the ledger's independent check; one shared classification cannot drift | Adding the shares path to the audit filter alone; adding it to `isConfigWrite` (would make sharing require a note in `required` mode) |
| 2026-12-08 | The Helm chart goes from 2.14.4 to 3.0.0, not 2.15.0 | An unchanged values file with OIDC or an Ingress can stop rendering (no `ingress.tls`) or lose agent calls to private addresses (SSRF protection on), and any values file with a pre-escaped PostgreSQL credential fails its logins. 2.15.0 never shipped; Chart.yaml and upgrading-from-6.5.md name the values that fix each break |
| 2026-12-08 | Publishing credentials and bot PATs are environment secrets; every job that reads one names its environment | A repository secret reaches any branch's copy of a workflow, so in-file conditions cannot protect it. `WorkflowSecretEnvironmentTest` pins the workflow half; the environments and their branch policies are repository settings (release-versioning.md, "Environments") |
| 2026-12-08 | The installers never decode the stored vault key line; a re-run writes it back verbatim | Compose's .env quoting rules (escapes and `$` expansion in double quotes) decide what the line means. Decoding and re-encoding it changed a passphrase containing `"` on every re-run |
| 2026-12-08 | Agent Health keeps 403 for a refused caller even when the agent id does not exist | CodeRabbit asked for 404 on unknown agents (#1593 review body) | A 404/403 split, which would reveal which ids exist |
| 2026-12-07 | Keep refusing (409) a secret create whose grant leaves out a deployed agent, unless eddi.vault.all-nodes-enforce-grants=true and every live cluster member advertises enforce | A warning-only create relies on the resolver's check, which a warn/off node or an earlier version (rollback) does not run, and the vault is shared | Warning-only creates by default: unsafe during a rolling upgrade or after a rollback; presence alone: cannot see stopped nodes or a future rollback |
| 2026-12-07 | GDPR erasure pseudonymizes change-log rows instead of deleting them | What changed, when and how describes the configuration, not the person; the actor and the note are the personal part | Deleting the rows; leaving them to a later release |
| 2026-12-07 | Writers no response filter follows move the descriptor themselves through `advanceDescriptor`, and the filter skips a descriptor already moved | One shared step for MCP, imports and non-update endpoints, with no double row on HTTP | Recording from the filter only; a per-request dedup of `UPDATE` rows |
| 2026-12-07 | A change-log actor with U+0000 or an unpaired surrogate is refused on both backends, not encoded | PostgreSQL's sanitising data source makes such a name collide with another principal's; refusing matches the connection grant and OAuth state stores and keeps both backends' rows equal | An injective encoding of every actor; refusing on PostgreSQL only |
| 2026-12-07 | A config write that lands during an erasure of its actor scrubs its own row after an `ErasedSubjects` check, failing closed | The approval projector's ordering argument applies unchanged and needs no async-writer drain; a row losing its attribution is the safe side | Registering the recorder as an `AsyncErasureWriter`; failing open on an unreadable check |
| 2026-12-07 | The post-append erasure check is measured from the write's admission time, carried in `ChangeContext` and the signed loopback header | A slow write admitted before the erasure lands after it; the row's time cannot tell it from a returning user's, the admission can, and the existing record-before-participants ordering proves it | Documenting the window; re-recording the erasure after its participants; scrubbing on any erasure record (would erase a returning user's attribution) |
| 2026-12-07 | The SUMMARY cache key carries no owner; the lookup is on the document's root, which carries it | WP-3.3, I4 | An owner key in the unitId |
| 2026-12-07 | maxCostPerUnit bounds a chapter's spend over all attempts, checked after each turn; a paid result is kept and gets no retry or rework | WP-3.3 | Discarding an over-budget result; a mid-turn cost stop |
| 2026-12-07 | Chapter tasks follow onUnitFailure (retry once elsewhere, then NOTE_GAP or FAIL), not onAgentFailure | WP-3.3 | Letting onAgentFailure: ABORT end a split run on the first chapter failure |
| 2026-12-06 | The change log is its own append-only store keyed by resource version, not a field on the descriptor | Descriptors are copied forward and rewritten in place, so a missed stamp misattributes the next version and deletes, renames and sharing overwrite it | A `change` object on each descriptor version |
| 2026-12-06 | `ChangeKind` is a required parameter of every configuration descriptor write | A recorder that writers must remember to call misses the writer nobody remembered; the compiler found two such call sites | An interceptor on the generic storage; a runtime "unbound" check alone |
| 2026-12-06 | The loopback carries the change context in a header signed with a per-process random key | MCP, cascade, import and agent writes land in an inner request; without a signature any client could claim the `IMPORT` exemption from a required note | Trusting a plain header; a key shared across replicas (the loopback only calls its own process) |
| 2026-12-06 | The ledger signs a keyed digest of the change note, bound to the changeset, instead of holding the note | The note was the only part of a change no signature covered; text in an immutable signed record could not be erased under GDPR, a keyed digest can stay | The note text in the ledger; an unkeyed SHA-256 (guessable for short notes); signing each change-log row |
| 2026-12-06 | No `ledgerRef` column; the ledger record and the rows share the `changesetId` | The ledger entry is written by a later response filter, so its id is unknown when the row is appended | Writing the row after the ledger; looking the entry up by timestamp |
| 2026-12-05 | `documentSplit` is a top-level group field beside `tasks` (a task source; `taskListConfig` governs agent-filed tasks) and a switch: null or not enabled does not run | WP-3.2 | Nesting it under `taskListConfig`; a defaults block that runs when present |
| 2026-12-05 | More chapters than the team can take are merged into fewer tasks, never refused; refused only when one task would exceed a member's share of `maxUnitsPerMember × maxUnitTokens` | WP-3.2, review SF9 | Refusing over capacity; truncating the tail |
| 2026-12-05 | The pre-flight estimate refuses by throwing before any task is filed, not through `onCostExceeded` | `SYNTHESIZE_NOW` is itself a model call | Routing the refusal through the cost policy |
| 2026-12-05 | A signature made with a superseded key, or one below the minimum algorithm, is `AGENT_KEY_LEGACY` in audit verification: counted on its own and compatible with an intact sweep | Moving agents from Ed25519 to ML-DSA must not use revocation, which distrusts everything a key ever signed | Counting it with `agentSignatureUnproven` (every migrated ledger would stay red); reporting it as `VALID` (an auditor could not tell old evidence from new) |
| 2026-12-05 | An agent save can raise `security.minimumSignatureAlgorithm` and never lowers it; lowering is an admin-only endpoint with the value in its path | `security` is written by every editor's save, imports and syncs, and old ZIPs have no such field | Making `security` engine-owned (it holds two flags editors must set); refusing a lower value with `400` (it would break imports of older exports) |
| 2026-12-05 | Audit checkpoints select entries by coverage (leaf of no committed checkpoint) inside a settle-delay and look-back window, not by a time watermark alone | The ledger has no global order and rows arrive late, so a watermark would miss them for good | A new insert-order column on `audit_ledger` (a schema change on the append-only table, and still not commit-ordered) |
| 2026-12-05 | The checkpoint leaf commits to id, conversation, sequence, HMAC and a digest of the agent signature, and not to user id, timestamp or content | The leaf has to survive pseudonymisation and stay recomputable after a GDPR erasure without keeping erased data | Committing to the signature itself (lost on erasure) or to a content hash (a hash of erased personal data) |
| 2026-12-05 | PQ-4: third-party signature algorithms are reported and floored only where the operator opts in (`emailControl.smime.minimumKey`, `eddi.connections.jwt.min-rsa-bits`); defaults keep today's behaviour | NSA advisory 2026-12-01 and the PQC plan's §3.3 | Refusing P-256/RSA-2048 or Ed25519 DKIM by default (breaks working integrations, drops legitimate mail); a startup JWKS fetch for an OIDC weak-key warning (would need quarkus-oidc internals or a second fetch with different TLS settings) |
| 2026-12-05 | Hybrid TLS key exchange stays the JDK default, made visible (startup log, gauge) and pinned by an image IT; the strict named-group profile is a documented opt-in | The production image's JDK already offers X25519MLKEM768; the risk is losing it silently, not lacking it | A per-client named-groups setting (dropped in the outbound HTTP work, `planning/http-client-consolidation-plan.md`); making the strict profile the image default before the database and NATS endpoints are checked |
| 2026-12-04 | `documents.images.mode` resolves to null when absent, and null takes no image; operators turn images on with `eddi.documents.defaults.images.mode=EMBEDDED` | WP-2b.2b's acceptance requires that an absent mode extracts nothing, and the enum has no off value | Defaulting to `EMBEDDED` as the design JSON shows (images on for every agent); adding an `OFF` enum value (a WP-0.1 contract change for no gain) |
| 2026-12-04 | The repeated-image census runs on the first blocks call with images and is stored in the manifest (`repeatedImages`, unit `imageCount`); null means not counted yet | The manifest key holds only the split, and callers that never take images must not pay for a second pass over every page | Running the census in every `manifest()` call; a `STORED_VERSION` bump (old manifests stay valid as "not counted") |
| 2026-12-04 | JBIG2 decodes through `jbig2-imageio` 3.0.5, admitted only for generic and refinement regions after `Jbig2Guard` walks the segment headers | The decoder allocates bitmaps from the stream's own headers, which the dictionary check never sees | Admitting all JBIG2 (a dozen header bytes can ask for gigabytes); symbol dictionaries and text regions (their bitmaps are sized inside arithmetic-coded data and cannot be bounded before decoding); shipping without the codec |
| 2026-12-04 | A configured group task names a discussion file by its index (`tasks[].attachments[].attachmentIndex`), never by storage reference; parts are resolved to pages when the task is created and stored on the task item | WP-3.1 task file parts | A `storageRef` field in the group configuration; resolving the unit on each member turn |
| 2026-12-03 | RAG ingestion cursors: one opaque cursor per (source, partition), fenced on the owning run including the first insert; advanced only past durably recorded work; absence trusted only when every partition listed in full in one run | Unfenced or early-advanced cursors skip changes a delta feed never resends | Cursor columns on the document rows; storing a cursor only at run end; a partition column on document rows (left to the large-scale plan, phase L) |
| 2026-12-02 | Keep the exact context expressions a shipped block reads live anywhere in the body, paired per section, instead of migrating recognized old blocks | An upgrade keeps customized instructions, and an edit inside the block cannot be matched exactly; an allow-list of exact expressions has no fuzziness, and pairing keeps a half-live section from breaking the whole render | Migrating exactly recognized older blocks to the current one; a `context\.\w+` pattern |
| 2026-12-02 | A knowledge base's errors reach a client only as fixed `RagFailures` sentences; `KnowledgeBaseFailureRedactor` serves the server log line only | Redaction by value and by shape cannot know every secret a provider or driver echoes (SQL, hosts, short or rotated credentials) | Returning `main`'s redacted provider text to the caller |
| 2026-12-02 | Quarkus 4: REST on Jackson 3 pinned to the Jackson 2 wire format by an EDDI customizer; EDDI code stays on Jackson 2 through its own producer | Quarkus 4 serializes REST with Jackson 3, whose defaults and annotation handling differ | Migrating all EDDI code to Jackson 3 in the same change (~600 files); replacing Quarkus' JsonMapper bean outright (would drop other extensions' customizers) |
| 2026-12-02 | Telemetry keeps gRPC on 4317 and 100% sampling, stated explicitly | Quarkus 4 changed both defaults silently (http/protobuf on 4318, 10%) | Moving to http/protobuf on 4318, which would break every operator endpoint configured for gRPC |
| 2026-12-01 | A rejected VERIFY label two tasks share fails both; a passed one approves neither | Matching by a stable task id: the VERIFY prompt shows no ids, so adding them changes the prompt contract every verifier model has to follow; failing both only costs a rework | Applying `onUnparseableVerdict` to the pass: under the `PASS` default that turned an explicit rejection into an approval |
| 2026-12-01 | An ingestion source without an id in an update body is the stored source of the same name and type, and keeps its id | The documented body carries no id, and treating it as new deleted the stored source's vectors and uploaded files on a 200 | Refusing id-less updates (breaks every documented client); requiring ids from archives (does not help the REST case) |
| 2026-12-01 | A crawl reports incomplete discovery only for an unreadable page an earlier run stored, not for any unreadable non-leaf page | A link that has never answered (a login page that always refuses) would otherwise keep a source from ever reconciling deletions | Marking every unreadable non-leaf page; counting unreachable errors in coveredWholeSource |
| 2026-12-01 | Rolling summary: the step limit is raised to recentWindowSteps + 1 and a cut is announced, but turns a stalled summarizer leaves behind stay outside the window | Sending them all makes the request unbounded while the summarizer is down; making the recall tool reach them is a larger change left for a decision | Ignoring the step limit past the boundary; extending the recall tool now |
| 2026-11-30 | Lift langchain4j's MCP transport message cap (maxMessageSize = Integer.MAX_VALUE - 5) | EDDI's eddi.llm.max-response-bytes on BoundedJdkHttpClient stays the single, operator-configurable bound; the library's fixed 20 MiB would silently override it | Keeping the 20 MiB default (silently lowers the configured cap); mirroring the EDDI cap into it (two caps that measure different things) |
| 2026-11-30 | Pass eddi.nats.tls.verify-hostname to jnats' tlsVerifyHostname | jnats 2.27 verifies host names by default; without it the documented opt-out stopped working | Leaving jnats' default on regardless of the setting |
| 2026-11-30 | Client `output*` object context is dropped at the client boundary (`ClientContextGuard`), not ignored in `OutputGenerationTask` by `Context.isServerGenerated()` | A client could store text as the agent's reply | Gating on the transient server-generated flag: it is lost on a HITL tool-call resume, so a postResponse reply built before the pause would vanish |
| 2026-11-30 | Legacy `inputFiles` is refused with 400 and never sent to a model, even from stored turns | Its URLs reached model clients unvalidated; Ollama's fetches inside the JVM | Validating and passing the URL on: the provider client's own fetch follows redirects and re-resolves outside every SSRF check |
| 2026-11-30 | Cross-turn tool context is an opt-in, deterministic digest of the task's stored traces in the system message (`toolContext`) | Agents lost ids from earlier tool calls and reported created records as not found (planning D6) | Full result replay (25–33 KB per turn), native tool-message replay (undeclared tools under lazy loading; Gemini unverified), an LLM-extracted ledger, summary-only |
| 2026-11-30 | One `stream_retracted` event for re-asks, guardrail rewrites and fallbacks; streamed text that may be replaced goes only to sinks that declare they can retract | A guardrail retraction is not a re-ask, so `llm_retry` did not fit; the OpenAI `/v1` and A2A clients treat tokens as final | Extending `llm_retry` with a discard flag; streaming to every sink and relying on `done` |

---

## Regression Notes

_Track any regressions introduced during implementation for quick debugging._

| Date | Regression | Cause | Fix | Commit |
| ---- | ---------- | ----- | --- | ------ |
| 2026-12-22 | Any member of a Slack channel could add a round to another person's group discussion by replying in its thread; the round ran as the starter | The thread lock makes everyone in the thread a participant, and the continuation did not compare the replying user with the discussion's owner | `continueThreadDiscussion` continues a discussion only for the user it is stored under | (pending) |
| 2026-12-22 | A Slack approval card that Slack refused (bot not in the approval channel) was never posted again, even after the bot was invited | `postBlocksMessage` returns null for `ok:false`; the record written before the post stayed and suppressed later cards | The record is dropped and the conversation logged when the post returns no `ts` | (pending) |
| 2026-12-22 | A Slack approval card said "already resolved" or "Approved by" while the conversation still waited for its approval | Every `IllegalStateException` was taken for a decided pause, and the resume was started without a handler, so a dropped one was never heard of | The pause is read again after a failed resume, and `onSkipped` corrects the card | (pending) |
| 2026-12-22 | An agent or group removed from a Slack integration kept answering in the threads that were locked to it | The lock stores the target itself and every message renews it; nothing compared it with the integration's current targets | `SlackEventHandler` ignores a lock whose target the channel no longer offers | (pending) |
| 2026-12-22 | The edit-access rule for shared Slack references did not cover every reference | It compared `teamId` and `botToken` of stored integrations only | It covers `platformConfig.signingSecret` and the legacy connectors of deployed agents as well | (pending) |
| 2026-12-22 | One failed database read made every chat channel unknown for a minute (Slack events answered 403) | `refreshInternal` caught the read failure, swapped in empty maps and the refresh was stamped as done | What cannot be read keeps its previous entry for up to 15 minutes, and an incomplete refresh is repeated after seconds | (pending) |
| 2026-12-22 | Chat events that arrived while a freshly started instance loaded its channel integrations were refused as unknown | A request that found a refresh running returned at once, also when nothing had ever been loaded | It waits for the first load, 2 seconds at most | (pending) |
| 2026-12-22 | A decided Slack approval card kept its buttons for good when its integration could not be found at that moment | `finalizeCard` dropped the card's record, the only thing the sweep works from | The record is kept for up to 24 hours while the integration or its bot token is missing | (pending) |
| 2026-12-22 | A paused Slack-started group discussion, or a conversation paused in a Slack thread, got no approval card after one HTTP 503 | The path that recorded the pause first owned the card but did not retry, and the notifier, which does, had already left as a duplicate | All paths post the card with the same retries (`SlackApprovalCardPoster`) | (pending) |
| 2026-12-22 | An answer could appear twice in Teams | `TeamsConnectorClient` retried the POST after any `IOException`, also when the request may have been accepted | Only a connection that was never made is retried (`RequestDelivery.mayHaveBeenAccepted`) | (pending) |
| 2026-12-22 | Teams did not show an agent's text before a pause when it began with an underscore | `TeamsActivityHandler.deliver` took any leading underscore for the no-text placeholder | It compares with the placeholders (`SlackHitlSupport.producedNoText`) | (pending) |
| 2026-12-22 | A Teams user never got the agent's answer after an approval | No observer delivered `HitlResumeCompletedEvent` to Teams | `TeamsHitlResumeObserver` posts the outcome and the answer | (pending) |
| 2026-12-22 | A file whose type consists of semicolons only made the trigger check of an observing agent fail for the whole message | `split(";")[0]` on such a string has no element 0 | The split keeps the empty first part, which matches no configured type | (pending) |
| 2026-12-16 | Live conversations ended with 410 "Conversation has ended"; vault start-up "no metadata store" on fresh MongoDB replica sets | Client-wide `ReadPreference.nearest()`: read-your-own-write paths (`ConversationDescriptorMemo.read`, `MongoSecretPersistence.setMetaValueIfAbsent`) answered by a lagging secondary | Client default `ReadPreference.primary()`, guard test with allow-list | fix/mongo-read-own-writes |
| 2026-11-22 | A mail-started conversation's write to an agent/workflow/extension store, snippets, variables, triggers, a group config, deploy/undeploy, setup or import, and its config MCP tools, now fail with "unless a person approves that call"; a full PUT of an email integration that empties a non-empty allowlist answers 400 without confirmOpen=true | Security review of the email escalation guard | Gate the tool with hitlConfig.toolApprovals so a person approves the call; add confirmOpen=true to the save | fix/email-guard-review |
| 2026-11-21 | Saving an email integration now fails (400) when a target agent holds a channel, sender-list or HITL-decision tool by name, or an httpcalls write to a guarded path; on an update only the targets it adds or repoints are inspected | The email v3 §5.3 save-time check | Remove the tool from that agent, or point the target at another agent | feat/email-sender-lists |
| 2026-11-21 | Saving an email integration also fails (400) when a target agent holds accept_team_handoff or decline_team_handoff, or an httpcalls write to /hitl/samples, /hitl/autonomy, /hitl/analytics/rebuild, /administration/spend-control-changes or a handoff accept/decline path; a request carrying X-Eddi-Turn-Origin: email that writes to a guarded path now answers 403 | The email v3 §5.3 guard lists widened | Remove the tool or httpcall from that agent; send the request from an untainted turn | fix/email-guard-start-paths |
| 2026-11-18 | Legacy attachment grants (`metadata.grants` / `grants TEXT[]`) must keep authorizing for one release | Grants moved to `attachment_grants`; nodes of the previous release read only the legacy shape | Dual write, union read, catch-up copy on every start; `AttachmentStoreContract` tests both rolling-upgrade directions | feat/doc-grants-table |
| 2026-11-14 | An agent undeployed while a deployment sweep ran could be deployed again and stay served under an undeployed record (single node) | #1353 made the sweep's tracking follow the registry, and every undeploy left the registry before it flipped the record | Undeploy paths write the record first and restore it if the registry removal fails | fix/undeploy-record-before-registry |
| 2026-11-11 | `setup-api/sync` HTTP 500 and MCP "latest version" reads refused with "does not define how its version info is authorized" | REST client proxies run `IRestVersionInfo.getCurrentVersion` (a default method) locally, where the fail-closed `requireCurrentVersionAccess` default refuses | `RestInterfaceFactory` routes `getCurrentVersion` to the `/{id}/currentversion` endpoint over HTTP | `fix/setup-api-sync-current-version` |
| 2026-11-10 | NatsTlsHandshakeTest intermittently CLOSED instead of CONNECTED on CI, failing unrelated PRs; mutual-TLS test quarantined | Test helper shut the manager down in a finally; when jnats' CONNECTED event reached the manager's listener first, shutdown() closed the adopted connection | Managers shut down in @AfterEach; helper waits for the listener to adopt the connection, making the old bug deterministic; mutual-TLS test re-enabled | fix/nats-tls-test-race |
| 2026-11-09 | Every /v1 request with the shared key got 401 + WWW-Authenticate once OIDC was on | The /v1/* permit permission does not stop proactive authentication: the OIDC bearer mechanism verified the opaque key and failed before the policy was consulted | OpenAiPermitModeAuthMechanism ranks above OIDC and returns the anonymous identity for /v1 in permit mode | fix/v1-shared-key-under-oidc |
| 2026-11-06 | A drain could fail with `NODE_FAILED` ("the drain of this node was not recorded") | The target node's scheduled drain-key sync deleted the key the deciding node had just written under the drain gate | Sync reads the key's revision, skips while the gate is held or once the node drains, and deletes only at that revision | fix/cluster-presence-clock |
| 2026-11-06 | An admin opening an agent's chat resumed another user's conversation and sent messages into it as that user | The chat panel picked the newest resumable conversation from a listing that, for an admin, holds every user's | `mine=true` on the listing, used by the chat panel and the operator | fix/conversations-mine-flag |
| 2026-11-04 | `leaseIsHandedToTheNextQueuedTurn` flaky: a queued turn acquired a second lease | `releaseOrHandOver`'s cleanup matched the lease, which every turn of a handoff chain parks again, so a finished turn removed and released the next turn's parking | Park a per-call `Handoff` token compared by identity | fix/lease-handoff-test-flake |
| 2026-11-03 | Hostname-verified NATS TLS refused every certificate issued for a host name | jnats dials and hands TLS the resolved IP, so endpoint identification compared the certificate with an IP | `ServerNameTrustManager` checks the certificate against the configured host names; `NatsConnectionSecurityIT` covers it | fix/cluster-ops-security |
| 2026-11-02 | Anthropic/Bedrock cached prompt tokens and Gemini/Vertex thinking tokens were not priced; `audit:token_usage.inputTokens` now includes cache tokens, so costs and counts rise for cached or thinking workloads | Provider usage conventions differ and only input/output were read | Normalization in the chat-model decorator; escape hatch `eddi.llm.pricing.provider-normalization=false` | feat/cost-accounting |
| 2026-10-20 | Every HITL resume that re-supplied secret context answered 400, so an approved call acting as the user could never run | Both conversation stores rebuilt context entries without the `secret` flag when loading a conversation; the resume check and the injection read it from that memory | Both loaders keep the flag; store round-trip tests for MongoDB and PostgreSQL | (this branch) |
| 2026-10-15 | An embedding that relied on `?token=` stops authenticating | The parameter is now ignored unless `eddi.chat.url-token.enabled=true` (M6); the widget says so in the browser console | Set the property, or move to the `postMessage` hand-off | a136e09 |
| 2026-10-15 | A deployment behind a TLS-terminating proxy with neither `quarkus.http.proxy.proxy-address-forwarding` nor an absolute `quarkus.oidc.resource-metadata.resource` advertises an `http` MCP resource identifier | `force-https-scheme` now defaults to `false` (L3) | Set one of those two, or `force-https-scheme=true` | a136e09 |
| 2026-10-15 | `ExpressionProvider` recursed without bound (StackOverflowError at depth 20,000, ~10 s CPU for 3 MB); the Error escaped task-failure accounting; `saveResponse` without `responseObjectName` failed every turn | No length/depth cap and per-level `substring`; `LifecycleManager` caught only `RuntimeException`; no save-time validation | `ExpressionLimits` + index-based parser, `StackOverflowError` handled as a task failure, `ApiCallsConfigurationValidator` | fix/parser-bounds |
| 2026-10-03 | Dashboards queried series that do not exist (`eddi_nats_dead_letter_count`, `http_server_requests_seconds_bucket`, a `skill` label, `jvm_info`) and read "No data" forever | The coverage test only substring-matched the Full dashboard against registered meters; nothing checked queries against what a scrape contains | Every dashboard parsed; every query's series checked against registered meters plus a verified built-in list | (this branch) |
| 2026-10-03 | GDPR erasure kept SSNs in 6/6 audit rows and reported complete:true; fast erasures reported auditEntriesPseudonymized: 0 | Erasure only rewrote userId, store-side, while entries were still in the write queue | AuditLedgerService.eraseUser flushes, redacts and re-seals; IAuditStore.redactEntry | fix/gdpr-audit-memory |
| 2026-10-03 | `maxToolCallsPerTurn` restarted from zero after a HITL resume | The resumed loop counted only its own trace; the pre-pause trace was merged in afterwards | `ToolLoopResumer` seeds the loop trace with `batch.getTraceSoFar()`; `AgentOrchestratorResumeToolLoopTest.perTurnCapCountsCallsMadeBeforeThePause` | `fix/llm-tool-execution` |
| 2026-09-30 | `maximumLifeTimeOfIdleConversationsInDays=-1` ended every conversation five minutes after boot | `DAYS.between(date, today) >= -1` is always true | A limit below 1 disables idle-ending | fix/650-idle-negotiation |
| 2026-09-29 | EDDI failed to start on this branch (caught by CI E2E before merge) | `LlmModule.configure()` runs twice under CDI and the provider collision guard checked the map it had just filled | Guard against a fixed built-in type set; a test calls `configure()` twice | feat/openai-compatible-providers |
| 2026-09-28 | Manager RAG upload tests failed under Node 24 | undici 7 brand-checks File/Blob; jsdom's global File loses its bytes in FormData and breaks request.formData() | Assert on the multipart part's name and content type, parsed from the raw body | d09d1b120a |
| 2026-09-28 | A live sync after the first one showed the source's plaintext credentials in the preview and wrote them, and the source's vault references, over the target's | `RemoteApiResourceSource` read store documents unscrubbed, and `ScrubbedSecrets` restored only placeholders | Scrub every document the remote source reads; treat vault references as target-bound in the restore | `fix/agent-sync-hardening` |
| 2026-09-28 | Syncing an agent after a workflow was added on the source answered 201 and left an agent version that could not be deployed | `createNewWorkflow` stored the source's workflow document unchanged — its steps named source-only ids — and created none of its resources | Create the workflow's resources first and repoint its steps at them | `fix/agent-sync-hardening` |
| 2026-09-26 | A delete racing an update erased the new version; `set()` on a history version silently did nothing and on the current version could roll back a newer write | Delete removed by id alone; `set()` used insert-if-absent for history and an id-only replace for the current row | Version predicate on delete (tombstone upsert + revert on conflict), CAS for current `set()`, `replaceHistory` for history rows | fix/import-persistence |
| 2026-09-28 | Weekly Slack digest posted (0) for every metric | Actions cache eviction reseeded the week baseline to "now" 8 min before the delayed Monday run | Digests computed row-to-row from the `metrics` branch, sent by any run once due, deduplicated by a claimed marker | fix/weekly-digest-durable-baseline |
| 2026-09-27 | Updating either of two pre-existing duplicate-named channel integrations of the same type now fails validation until one is renamed | New global per-type name uniqueness check on create/update (Finding C) — benign migration: rename one integration | Rename one of the clashing integrations, then update | fix/security-channel-identity |
| 2026-09-26 | Any caller could read, drive and delete a soft-deleted conversation, and read the audit trail of a deleted one | `ConversationAccessGuard` treated a missing live descriptor as "allowed" | Resolve the owner via the archived descriptor, 404 for non-admins without one, soft delete ends the conversation | fix/conversation-access-guard |
| 2026-09-26 | Saving a second Studio stage 409'd; group/workforce edits "reverted"; a quick second agent-section edit vanished | Pages kept the version they were opened with instead of the one in the save's `Location` | Pages move onto the saved version; cascade checks references before writing and reports partial progress for retry | (this branch) |
| 2026-09-26 | Secret 🔒 input persisted as public input:initial and echoed on reload | Only conversationOutput["input"] was masked; input:initial kept the raw text and is always included in the simple snapshot | Scrub input:initial/normalized to the placeholder before persist in Conversation.executeConversationStep's finally | fix/security-frontend |
| 2026-09-26 | Secret input still persisted verbatim inside parser expressions (unknown(<token>)) | scrubSecretUserInput scrubbed only input:initial/normalized; the parser's expressions:parsed/matches/intents keep the normalized secret and a free-text secret matches no dictionary | Also drop the derived parsed forms in scrubSecretUserInput (dropParsedSecretForms), mirroring PropertySetterTask.dropParsedForms | fix/security-frontend |
| 2026-09-26 | Chat ?apiServer= deny-list bypassed by a leading control char, leaking the bearer token off-origin | %09/space prefix escaped the scheme/// /\ tests but the URL parser strips it, resolving ${base}${path} to the attacker origin | Replace with an allow-list requiring a clean single-leading-/ path | fix/security-frontend |
| 2026-09-26 | scope:secret checksum was a brute-forceable unsalted SHA-256 exposed over REST | plain digest of low-entropy user secrets | keyed tenant-bound HMAC checksum, never returned over REST | fix/security-secrets-crypto |
| 2026-09-24 | A task with an empty `knowledgeBases` and no `enableWorkflowRag: true` also retrieves nothing and says nothing — `RagContextProvider.retrieveContext` returns before workflow discovery even runs, so unlike the missing-step cause there is no `DEBUG` line either. Check the task's own RAG settings before checking the workflow binding. |
| 2026-09-22 | Matrix cells: a phase not yet reached must read `pending`, not `absent` | `absent` means "the selector excluded them"; using it for "not yet" told readers a debate's PRO side had gone quiet during a CON-only phase. Guarded by `use-discussion-digest.test.ts` "distinguishes a member excluded from a phase from one still expected". | EDDI Manager |
| 2026-09-22 | Stance coverage must count a member's OWN contributions, not transcript length | Keyed to the transcript, any member speaking invalidated every member's stance: a six-member discussion re-summarised all six at every boundary. Guarded by `StanceSummaryEngineTest` "a member is NOT re-summarized because somebody else spoke". | EDDI |
| 2026-09-22 | A continuation round restarts phaseIndex at 0 — slice at roundStartTranscriptIndex | Without the slice, round 1's turns render in round 2's cells and a round-1 failure marks a round-2 cell failed. Guarded by `use-discussion-digest.test.ts` "does not merge a previous round's turns into this round's phases". | EDDI Manager |
| 2026-09-22 | The live cost map overlays the persisted one, never replaces it | A stream carries only the keys it announced this session; swapping dropped earlier rounds and unspoken members, so Continue on a $4.10 discussion showed $0.02. Guarded by "keeps persisted keys the live stream has not re-announced". | EDDI Manager |
| 2026-09-22 | A LIVE continuation keeps every round in one transcript — slice at the stream's own roundStartIndex | `continueStream` preserves `s.transcript` and `group_start` appends; assuming the live transcript was already round-scoped re-created the cross-round contamination the persisted slice prevents. Guarded by "slices a LIVE continuation at the stream's own boundary". | EDDI Manager |
| 2026-09-22 | The I1 ceiling must be re-checked per member, not once per boundary | Each stance call adds to the ledger, so one decision up front let every member after the first spend past an exhausted budget. | EDDI |
| 2026-09-22 | Overview mode unmounts the transcript, so anything rendered only inside it is GONE | The task board and the synthesised answer were both invisible in Overview until moved into the `extras`/`outcome` bands. Anything added to a transcript renderer in future needs the same question asked. | EDDI Manager |
| 2026-09-22 | A repeating phase must render its repeat count | ROUND_TABLE and DELPHI are built on `repeats`; rendering the phase once made a four-pass deliberation indistinguishable from a single one, in the two styles most groups use. | EDDI Manager |
| 2026-09-22 | A live sync worked once per target agent, then failed permanently with "the store did not accept the update"; the version it did write could not be deployed | `readDescriptor(id, null)` always throws on a historized store, so version resolution fell back to 1 — and nothing moved the `DocumentDescriptor` onto the version each write produced | Resolve through `readCurrentDescriptor`, and bump the descriptor after every write, reporting a resource whose descriptor could not be moved as a failure | `fix/agent-sync-promotion` |
| 2026-09-22 | `invalid_request_error: messages: Field required` on any Anthropic agent with no `ai.labs.output` step | `includeFirstAgentMessage: false` removed message zero whatever its role, emptying a one-turn history | Removal is role-aware; only an `assistant` first message is dropped | (this branch) |
| 2026-09-22 | Every `@RolesAllowed` endpoint 403'd, with an empty body and no log line, for users in a Keycloak group | `quarkus.oidc.roles.role-claim-path` absent from the 6.4.0 image; quarkus-oidc fell back to the `groups` claim | Startup ERROR naming `QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH`, plus a test pinning the property in the source | (this branch) |
| 2026-09-22 | `GET /manage/` answered 200 with an empty body | The empty path normalized to the resource base, whose directory entry is a non-null empty stream | A path that normalizes to nothing serves the SPA shell | (this branch) |
| 2026-09-22 | "Show more" on a long group question could not be undone without reloading | The expanded text was unbounded inside a shrink-0 header, pushing its own toggle out of an overflow-hidden pane | Bound the expanded question and let it scroll in place | (this branch) |
| 2026-09-22 | A group that had held any discussion could never accept an uploaded file again | "New Discussion" cleared the selection and the auto-select effect restored it within a tick, so the attachment control never rendered | An explicit-clear ref the auto-select effect honours | (this branch) |
| 2026-09-22 | Manager pages hung on skeleton loaders while the backend was healthy | A boot-time SSE log stream per tab saturated Chrome's six-connections-per-origin cap | The stream is opened lazily by its consumers and refcounted | (this branch) |
| 2026-09-22 | A saved config edit silently did not take effect | A plain Save cascades resource → workflow → agent but never deploys, and reported plain success | The toast says "not yet live" and offers a Deploy action | (this branch) |
| 2026-09-21 | A RAG setup with a correct KB config and a correct `knowledgeBases` reference but no `eddi://ai.labs.rag` workflow step retrieves nothing, and says nothing: no context, no `rag:trace:*`, no error, and the only log is `DEBUG` "No RAG steps found in workflow". Check the workflow step first, and `GET /extensionstore/extensions` before that on older builds. |
| 2026-09-21 | `POST /ragstore/rags/{id}/ingest` accepts a `kbId` that overrides the embedding-store key, but retrieval always keys on the KB's `name` and cannot be redirected. A `kbId` that is not exactly the `name` ingests into a store nothing reads, reporting `202` then `completed` the whole way. Leave `kbId` unset. Ingestion sources are unaffected. |
| 2026-09-21 | A RAG ingestion source with a cron was stored looking enabled and never fired; a ZIP could store a cron the REST API refuses; run reports named a null source; `docs/rag.md` overstated defaults; a Manager test asserted nothing | All five were raised in review on PR #790 and the PR was **merged with those threads unresolved** — the review caught them, the merge did not wait for them | `nextFire` computed in `buildSchedule` plus a repeatable startup repair for existing rows; cron validation shared between the REST and import paths; `effectiveId()` at all six report sites; docs corrected against the code; the Manager test rewritten to serve a saved-disabled source so no dirty-state guard can mask it | (this branch) |
