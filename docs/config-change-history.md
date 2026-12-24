# Configuration Change History

Every write to an agent's configuration creates a new version. EDDI records who made each version, how the change arrived, when, and, if the author gave one, why. The record is an append-only change log, kept apart from the configurations and their descriptors.

> **Status:** recording, and reading one resource's history through REST and the Manager, are in place. Reading it through MCP, and a view that groups an agent's versions by action, follow later. The rows are in the `configchanges` collection on MongoDB and the `config_changes` table on PostgreSQL. The plan is [`planning/config-change-tracking-plan.md`](../planning/config-change-tracking-plan.md).

## What a row holds

One row per event:

| Field | Meaning |
| --- | --- |
| `resourceType` | The `eddi://` authority, e.g. `ai.labs.agent`, `ai.labs.workflow`, `ai.labs.llm` |
| `resourceId`, `resourceVersion` | The resource version the event produced or touched |
| `kind` | `CREATE`, `UPDATE`, `DELETE`, `DELETE_PERMANENT`, `RENAME`, `SHARING` (owner, space, visibility, grants), `IMPORT`, `SYNC`, `ROLLBACK` (an import or a failed create undoing its own write) |
| `at` | Server time, to the millisecond |
| `actor` | The principal, as in `ownerId`; `anonymous` when authentication is off; `system` for EDDI itself |
| `origin` | How the change arrived: `API`, `MCP`, `CASCADE`, `IMPORT`, `SYNC`, `AGENT` or `SYSTEM` |
| `client` | The `X-EDDI-Client` header (`manager`, `operator`, …): the caller's claim, for display |
| `via` | Detail: the MCP tool, `sync from host:port`, `zip import`, `sub-agent of <agent>`, a migration's name |
| `note` | The author's reason, or empty |
| `changesetId` | Groups the rows of one action, such as one Manager save or one cascade |
| `basedOnVersion` | For an update, the version it started from |
| `restoredFrom` | The version the caller says the content was copied from (`X-EDDI-Restored-From`) |
| `compatible` | For an agent save, its `compatible` flag |

Rows outlive their resource, a permanent delete included. Nothing updates or deletes them.

A resource version after the first has at most one `UPDATE`, `IMPORT` or `SYNC` row, however many parts of EDDI report the write, on any number of replicas: the row's id is derived from the resource and the version.

## Reading the history

```http
GET /llmstore/llms/6740832a2b0f614abcaee7a1/changes?index=0&limit=20
```

Every configuration store answers `GET /{store}/{collection}/{id}/changes`: that resource's rows, newest first (rows of the same millisecond in no particular order). `index` is the page number from 0, `limit` the rows a page (20 by default). It needs the `eddi-admin` or `eddi-editor` role, and with [workspaces](workspaces.md) enforced at least view access to the resource. How much of a row comes back depends on the caller:

| Caller | Sees |
| --- | --- |
| View access | `kind`, `at`, `resourceVersion`, `origin`, `actorLabel` and `syntheticActor` |
| Edit access | also `note`, `client`, `via`, `changesetId`, `basedOnVersion`, `restoredFrom` and `compatible` |
| `eddi-admin` | also `actor`, the raw principal |

- `actorLabel` is the name the user directory knows the person by, or `system` or `anonymous`. The directory knows people who signed in while ownership is recorded. A person it does not know has no label. A label shaped like an email address, a principal or a display name, is shown to an administrator only.
- `syntheticActor` is `system` or `anonymous` when the author is EDDI itself or a caller without sign-in, and absent for a person. Tell the two apart by this field: a person's display name can read the same.
- `redacted` is `true` when the caller has view access only, so a missing `note` then means "not shown", not "none given". Other absent fields are fields the row does not have.
- The list outlives the resource, and the same access levels apply after a delete. Once the descriptor of a deleted resource is purged as well (the orphan clean-up), nothing says whose it was: with workspaces enforced only an administrator still reads its rows. What anyone else gets depends on [`eddi.workspaces.legacy-visibility`](workspaces.md): an empty list under `shared`, `403` under `admin-only`, where no one else may read a resource without an owner. An unknown id is answered the same way.

In the Manager, **Change history** on an agent, a workflow, a configuration, a group, a channel or a connection shows the same list. On the first three, a version opens from there.

## Giving a reason

A REST write carries its reason in a header:

```http
PUT /llmstore/llms/6740832a2b0f614abcaee7a1?version=4
X-EDDI-Change-Note: Lower%20temperature%20for%20the%20support%20bot
X-EDDI-Client: my-deploy-script
X-EDDI-Changeset: 0f8e6c1e-2b8d-4d5e-9a57-3c1f4b0a9e21
```

- **`X-EDDI-Change-Note`**: percent-encoded UTF-8 (what `encodeURIComponent` produces). At most `eddi.config-changes.note.max-length` characters (280 by default). A longer note is refused with `400`, not cut. Control characters become spaces and invisible formatting characters are removed. A note that is not valid percent-encoding is refused with `400`. A note that looks like a credential (a whole token or key) is refused with `400`. The check catches a value that is a key, not a key inside a sentence, so do not paste secrets into notes.
- **`X-EDDI-Changeset`**: one id for all the writes of one action, up to 64 characters of letters, digits and `. _ : -`. Without it, or with an id that does not fit, each request gets its own.
- **`X-EDDI-Client`**: a name for the tool making the change, cut to 64 characters.
- **`X-EDDI-Restored-From`**: the version whose content this write puts back.

Notes are stored as plain text and never processed as templates.

### Requiring a reason

```properties
# off | optional | required
eddi.config-changes.note.mode=optional
eddi.config-changes.note.max-length=280
```

With `required`, every `POST`, `PUT`, `PATCH` or `DELETE` under a configuration collection (agents, workflows and their extensions, snippets, groups, channel integrations, connections) without a note answers `400` before anything is written. That includes the writes below a resource: an agent's cascade, key rotation and duplicate. `POST`s that only read are never asked, because they write no version, no descriptor and no row: the reverse-reference lookups (`POST /agentstore/agents/descriptors` and `POST /workflowstore/workflows/descriptors`), endpoint and tool discovery (`POST /apicallstore/apicalls/discover-endpoints` and `POST /mcpcallsstore/mcpcalls/discover-tools`, which return what they found for you to save — the save is asked), a knowledge base's test search and retrieval benchmark (`POST /ragstore/rags/{id}/search` and `/evaluate`) and a source preview (`POST /ragstore/rags/{id}/sources/{sourceId}/preview`, which embeds and records nothing). A source run and an ingest write the knowledge base's content and are asked. A group's workspace, outcomes, lessons and budget are not configuration and are not asked. Agent setup (`/administration/agents/setup`, `/setup-api` and `/{agentId}/setup-api/sync`) and group template instantiation (`/groupstore/templates/{templateId}/instantiate`) write configuration too, and are asked on the request itself, before anything is written; the note is carried to every resource they create. A dry run is asked as well. Sharing (`/descriptorstore/descriptors/{id}/shares`) records a note when one is sent but never asks for one. With `off`, the header is ignored everywhere, even when it is malformed. Imports, syncs, agents and EDDI's own writes are never asked. The mode applies to the whole deployment.

`GET /workspaces` tells a client the mode and the length limit (`changeNotes`).

**In the Manager**, the save bar of an agent, a workflow and a configuration has a **Reason for this change** field, optional or required as the mode says, and absent with `off`. The reason goes to every version the save writes, including the workflow and agent versions of a cascade, and all of them share one changeset. In `required` mode the Manager asks in a dialog for every other configuration write that lacks a reason (create, delete, duplicate, groups, channels, connections, a file uploaded to a knowledge base), and sends the write again with it. The server refuses such a write before anything is stored, so nothing is written twice. The answer also covers the other writes of the same action that start within three seconds after the last one it was used for, which is how a wizard that creates several resources asks once. A click, a submit, a drop, Enter or a keyboard shortcut outside this dialog and the vault grant question a deploy asks starts a new action, which asks again and gets its own changeset.

**In Workforce**, the same dialog appears in `required` mode when someone creates, changes or deletes a team or an agent. In `optional` mode Workforce does not offer a reason.

> **Before you use `required`:** the Platform Operator sends no reason yet, so its configuration writes are refused in this mode with "This deployment requires a change note". Make such a change in the Manager instead. The MCP tools send none either, but their writes are not asked for one.

## Where the origin comes from

`actor`, `origin`, `via`, `kind`, the time and the version are established by the server. `client`, `note`, `changesetId` and `restoredFrom` are what the caller said.

MCP tools, the cascade, dynamic agents and the setup tools write by calling EDDI's own REST API from inside the process. That inner request carries the outer context in an `X-EDDI-Change-Context` header, signed with HMAC-SHA256 under a key EDDI generates at startup and never stores. A header with a missing or wrong signature, older than five minutes or already used once, is ignored, so a client outside EDDI cannot claim to be an import or an agent. If the loopback address cannot be resolved (`quarkus.http.host` names another address), nothing is forwarded and those writes are recorded as `API` writes by the forwarded bearer token's principal.

| Path | Origin | Actor |
| --- | --- | --- |
| REST request | `API` | the authenticated principal |
| MCP tool | `MCP`, `via` = tool name | the MCP caller |
| `POST /agentstore/agents/{id}/cascade`, `apply_agent_changes` | `CASCADE` | the caller, with the request's note and changeset |
| `POST /backup/import` | `IMPORT`, `via` = `zip import` | the importing user |
| `POST /backup/import/sync…` | `SYNC`, `via` = `sync from host:port` | the user running the sync |
| A sub-agent created by `create_sub_agent` | `AGENT`, `via` = `sub-agent of <parent>` | the turn's verified caller (the request's principal or the caller bound to the turn), never the conversation's `userId`; `system` when there is none |
| `teardown_agent`, a group's ephemeral cleanup | `AGENT` / `SYSTEM` | `system` |
| A startup migration | `SYSTEM`, `via` = migration name | `system` |

A write that runs with no context at all is recorded as `SYSTEM` by `system` and counted in the `eddi_config_changes_unbound_total` metric. A non-zero value means a writer path that sets no context. Please report it.

## Metrics

| Metric | Meaning |
| --- | --- |
| `eddi_config_changes_recorded_total` | Rows written |
| `eddi_config_changes_unbound_total` | Rows written with no context in effect |
| `eddi_config_changes_append_failures_total` | Rows that could not be written. The configuration write itself still succeeded, so alert on this |
| `eddi_config_changes_erasure_check_failures_total` | Erasure checks after an append that did not complete. An unreadable check still pseudonymizes the row; a failed rewrite leaves it naming the person, logged at error with the row's id: re-run that person's erasure |

## Relation to the audit ledger

The [audit ledger](audit-ledger.md#administrative-actions) records every administrative request, refusals included, and is tamper-evident. It never holds a body or the text of a note. The change history records what was written, with the reason, in a shape that can be listed per resource. The ledger record of every request a note is read for — a configuration write, agent setup, group template instantiation, an import or sync, a sharing change — carries the same `changesetId` as its change-history rows. When the response names the configuration version the write produced, as a successful create or update does, the record carries that too (`resultUri`); a delete, which produces no version, has none. Both filters decide which requests those are with one classification (`ConfigChangeRequestFilter.recordsChange`), so wherever a note is accepted, the ledger's record of that request carries its changeset and, when the ledger has a signing key, the note's digest. There is no record at all when administrative-action records are switched off (`eddi.audit.admin-actions.enabled=false`) or the ledger is (`eddi.audit.enabled=false`).

The rows themselves are not signed, but their reason is: when the ledger has a signing key, the record also carries `noteDigest`, a keyed HMAC of the note bound to the changeset, which the record's own HMAC covers. A note edited in the database then no longer matches the signed record, while the text can still be erased from the change history. Without a signing key no digest is recorded. See [Administrative actions](audit-ledger.md#administrative-actions).

## Limits

- **Old versions show nothing.** Versions written before this release have no rows, and none are reconstructed.
- **A version can be left without a row.** When the process stops, or the database refuses the descriptor write, between storing a version and recording it, the next save moves the descriptor past that version and records nothing for it: who wrote it is not known by then. The same holds when the change log refuses the row (`eddi_config_changes_append_failures_total`).
- **Rolling upgrades.** Writes handled by a replica still on a release without the change history produce no rows during a rollout. A version that such a rollout has two replicas report can have two rows when one of them runs a build from before the one-row rule. An erasure handled by such a replica does not reach the change history either: re-run it once every replica is upgraded.
- **Personal data.** A row holds the actor's principal and the note the author wrote. [GDPR erasure](gdpr-compliance.md) keeps the row but replaces the principal with the same keyed pseudonym the audit ledger uses and removes the note. A write that was under way while the erasure ran checks the erased-subject record after storing its row (on MongoDB read from the primary with majority read concern, so a lagging secondary cannot answer "not erased") and scrubs that row itself. The check is measured from when the write was admitted — when its request reached EDDI, or its MCP tool call or a dynamic agent's tool call began (taken before the tool does anything else), carried into the cascade and across EDDI's internal calls — not from the row's own time, so a slow write admitted before the erasure is scrubbed even when its row lands after the erasure has finished. Erasure records the person immediately before it pseudonymizes the stored rows, so a write admitted at or before that recorded time either stored its row before the pass and is reached by it, or sees the record and scrubs its own row. A write admitted after it is the person acting again and its check keeps it, but the pass itself has no time cutoff: it rewrites every row of the person's it reaches, so such a row that lands before the pass reaches it is pseudonymized and loses its note all the same. Only the author's note and name are lost that way, never exposed. The check compares the two times to the millisecond and allows no clock skew (`eddi.gdpr.tombstone-clock-skew` does not apply to it): it assumes the clocks of the nodes and the database agree, so run NTP everywhere. A writer whose clock runs ahead of the erasing node can stamp a write admitted before the erasure as after it, and that row keeps the name and the note until the erasure is run again. One row escapes and keeps the name and the note until the erasure is run again: a row whose rewrite failed (counted in `eddi_config_changes_erasure_check_failures_total`, and logged at error with the row's id). Re-run the erasure once the store has recovered: it rewrites every row the person wrote. The export carries the rows the person wrote, newest first, at most 10,000; past that its section says `"truncated": true`. A note that mentions somebody else is that author's text and is not searched.
- **Principals PostgreSQL cannot store.** A principal name containing U+0000 or an unpaired UTF-16 surrogate gets no row, on either backend: PostgreSQL would store it with U+FFFD in their place, and two principals would then share one actor. The write itself succeeds; the refusal is counted in `eddi_config_changes_append_failures_total`.
- **A note is the author's claim.** It is shown as written. It can be wrong or misleading.
