# Configuration Change Tracking — Who Changed an Agent, and Why

> **Status:** phase 1 (record) implemented on `feat/config-change-log`, 2026-12-06. From phases 2 and 3, `GET …/{id}/changes`, the note mode in `GET /workspaces`, the Manager's history panel, its reason on save and the reason dialog of the Manager and Workforce were implemented on `feat/config-history-ui`, 2026-12-23; the agent changesets listing, the MCP tools, the version picker, "restore this version", the operator's own notes and phase 4 are open. Written 2026-12-05 against `origin/main` @ `fec18d4` and revised the same day after a critical review: the first draft stored the record on the descriptor version. That fails (§2), so this version keeps it in its own append-only change log. Where phase 1 settled something differently from the text below, the text was updated.
> **Related:** [`docs/audit-ledger.md`](../docs/audit-ledger.md#administrative-actions) (the admin-action record this links to), `configs/agents/AgentCascadeService.java` (one action, many versions), [`agent-version-following-plan.md`](agent-version-following-plan.md) (the `compatible` flag shown next to a change), `engine/security/CallerIdentityContext.java` (the thread-binding pattern §5 copies).
> Paths are relative to `src/main/java/ai/labs/eddi/` unless they start with `src/`, `docs/`, `ui/` or `planning/`.

---

## 1. The gap

Every write to a configuration creates its next version, but nothing records **who** made a version or **why**.

| Question | What exists today | Missing |
| --- | --- | --- |
| Who created the resource? | `DocumentDescriptor.ownerId`, stamped once at creation (`ResourceAccessGuard.stampNewDescriptor`, called from `DocumentDescriptorFilter`) | Only the creator, and ownership can be transferred later |
| Who made version N? | `ResourceDescriptor.createdBy` / `lastModifiedBy` exist, are `URI`-typed and are never set. The admin-action ledger records principal, method, path and status for each `…store` write | The ledger record leaves out the query string and the `Location` header, so it never names the version produced. It can be switched off and is an audit sink, not something the Manager shows next to a version |
| When was version N made? | `lastModifiedOn` on the descriptor | A rename, a name sync or a sharing change rewrites that field in place (`ResourceAccessGuard.stampModification`), so it is not a reliable version timestamp |
| Why was it changed? | Nothing | Everything |
| Which versions belong to one edit? | Nothing. One Manager save or one `apply_agent_changes` writes extension, workflow and agent versions | A grouping |
| How did the change arrive? | `X-EDDI-Client: manager` exists as a client-claimed hint (`engine/hitl/audit/HitlChannel.java`) but is not recorded for config writes | Manager, MCP, Operator, cascade, import, sync, a dynamic agent or the system |
| What happened besides new versions? | A delete flags the descriptor in place. Renames, owner transfers and visibility changes rewrite it in place | Any record of them |

## 2. Why the descriptor is the wrong place

The first draft stamped a `change` object on each descriptor version, because `DescriptorStore.updateDescriptor` is historized. The code rules that out:

- **Copy-forward gives wrong attribution.** Every version-bumping writer reads descriptor N−1 and writes the same object as N:
  - `DocumentDescriptorFilter` (PUT/PATCH branch)
  - `RestAgentStore.advanceDescriptor`
  - `UpgradeExecutor.advanceDescriptor`
  - the merge path in `RestImportService`

  A writer that forgot to stamp would name version N−1's author as version N's, which is worse than a gap.
- **In-place writes overwrite the record.** A delete, a rename, a sharing change and the group and channel-integration name syncs rewrite descriptor N in place (`setDescriptor`; `RestVersionInfo.markDescriptorDeleted`; `ResourceSharingService`; `RestDocumentDescriptorStore`). Each one would erase who made version N.
- **Descriptor and resource versions drift.** The code documents this itself (`RestDocumentDescriptorStore` near line 318, `RestImportService` near line 1735, `RestVersionInfo.currentDescriptorVersion`). Sync catches up a lagging descriptor by writing several descriptor versions for one action.
- **Indexes and history.** PostgreSQL builds no index for a dotted field (`PostgresResourceStorage.createFieldIndex`), field indexes cover current rows only, and `findResources` reads current rows only. Almost every version lives in history.
- **Everyone reads descriptors.** Every listing and every VIEW-level caller would receive actors and notes. Today's redaction removes only `grants` and `accessIndex`.
- **Some events have no descriptor at all.** Permanent deletes and `deleteAllDescriptor` (`RestOrphanAdmin`, `RestImportService`, `TeardownAgentTool`) would take their own record with them, and a deploy writes no descriptor version.

**Why not the audit ledger alone:** it can be switched off, never holds bodies (so no note), and is not shaped for per-version reads. It stays the tamper-evident trail of what was *attempted*, refusals included. The change log is the queryable record of what was *written*. The two link to each other (§10).

## 3. The record

One append-only row per event:

| Field | Meaning |
| --- | --- |
| `id` | Row id |
| `resourceType` | e.g. `ai.labs.agent`, `ai.labs.workflow`, `ai.labs.llm`: the `eddi://` authority |
| `resourceId`, `resourceVersion` | The **resource** version the event produced or touched, never the descriptor row's version |
| `kind` | `CREATE`, `UPDATE`, `DELETE`, `DELETE_PERMANENT`, `RENAME`, `SHARING` (owner, space, visibility, grants), `IMPORT`, `SYNC`, `ROLLBACK` (import's own undo write) |
| `at` | Server time of the event. Immutable, unlike `lastModifiedOn` |
| `actor` | `SecurityIdentity` principal, in the same form as `ownerId`. `anonymous` when authentication is off, matching the ledger |
| `origin` | Server-established: `API`, `MCP`, `CASCADE`, `IMPORT`, `SYNC`, `AGENT`, `SYSTEM`. See §5.3 for what makes it trustworthy |
| `client` | Client-claimed and display-only: the `X-EDDI-Client` value (`manager`, `operator`, …) |
| `via` | Optional detail: MCP tool name, sync source instance, creating agent id, migration name |
| `note` | The reason, or null (§7) |
| `changesetId` | Groups the rows of one action (§9) |
| `basedOnVersion` | The version an update started from |
| `restoredFrom` | Set when the client says the content was copied from an older version (Manager "restore"). Lets the history say "restored v3" |
| `compatible` | For agent versions: the `compatible` flag of the save, which decides whether running conversations follow it |

No descriptor field changes. The `URI`-typed `createdBy` / `lastModifiedBy` on `ResourceDescriptor` are marked `@Deprecated` and stay unset. Removing them is separate cleanup.

## 4. Storage

- **A dedicated store with twins:** `IConfigChangeStore`, with a MongoDB implementation and a `PostgresConfigChangeStore`, following `IAlertEventStore` / `PostgresAlertEventStore`. `IResourceStorageFactory` is a versioned-document storage and the wrong shape for an append-only log.
- **PostgreSQL:** a real table, `config_changes`, with typed columns and indexes on `(resource_id, resource_version)`, `(resource_type, at DESC)`, `changeset_id` and `actor`.
- **MongoDB:** the same indexes on a `configchanges` collection (lower case, like `alertevents`).
- **Append-only API:** `append`, `history(resourceId, page)`, `forVersions(Set<(id, version)>)`, `latestFor(Set<id>)` for listings, `byActor(actor)` for GDPR, and `rewriteActor` for erasure. There is no update or delete except the retention sweep and erasure.
- **Growth:** one row per config write. A busy deployment with 10 000 config writes a day adds 3.65 million rows a year. Without its note a row is about 300 bytes in PostgreSQL (ids, type, kind, time, a 20–40 character actor, client, changeset UUID) and about 400 in MongoDB, where every document repeats its field names. A note costs its UTF-8 length: an 80-character ASCII note adds 80 bytes, a full 280-character one 280, and up to four times that in other scripts. The five indexes add roughly 150–200 bytes a row. Uncompressed, that is about 1.7 GB a year with typical 80-character notes, and about 2.4 GB in the worst ASCII case where every write carries a full note (1.02 GB of it the notes alone). MongoDB's default block compression typically halves the data part; PostgreSQL compresses only values over about 2 kB, so a note there is stored as written. These are estimates from the row layout, not measurements; size the store from them and check against `collStats` or `pg_total_relation_size` once real traffic runs. `eddi.config-changes.retention-days` (default `0` = keep forever) drives a sweep through `ScheduleFireExecutor`, never a custom scheduler (AGENTS.md §4.2).
- **Rows outlive their resource,** including a permanent delete and `deleteAllDescriptor`. Who deleted an agent is exactly what someone will ask after it is gone.

## 5. Capture

### 5.1 The change context

`ConfigChangeContext` is an application-scoped holder backed by a `ThreadLocal`, copied from `CallerIdentityContext`: `capture()` on the request thread, `bind()` / clear in `finally` on worker threads. It is not `@RequestScoped`, because several writers run where no request context exists:
- dynamic agents created by `CreateSubAgentTool` on a pipeline pool thread
- scheduled `ApiAgentSyncService` runs
- startup migrations

It holds actor, origin, client, via, note, changesetId and an optional `restoredFrom`.

| Source | Who fills it |
| --- | --- |
| External REST | A `ContainerRequestFilter` that runs **before** the resource method. It reads `SecurityIdentity`, `X-EDDI-Client`, and the optional `X-EDDI-Change-Note`, `X-EDDI-Changeset` and `X-EDDI-Restored-From` headers. Origin is `API`. The note policy is enforced here (§7) |
| MCP | One interceptor next to `McpAuditInterceptor` (same binding style as `@McpAudited`), not code in each tool: origin `MCP`, `via` = tool name, note from the tool's `changeNote` argument |
| Worker threads | Whoever schedules the work captures the context and binds it around the execution: the conversation coordinator for dynamic agents, `ScheduleFireExecutor` for scheduled syncs |
| Import, sync, migrations | Import and sync run on their own request, so the request filter sets origin `IMPORT` or `SYNC` from the endpoint path (`/backup/import`, `/backup/import/sync…`), with `via` = `zip import` or `sync from host:port`. Migrations bind `SYSTEM` with their name as `via` |
| No context bound | The recorder writes origin `SYSTEM`, actor `system`, and increments a `eddi.config.changes.unbound` counter. A non-zero counter means a writer path the plan missed |

### 5.2 Loopback forwarding

MCP config tools, the cascade, `AgentSetupService`, `ApiAgentSyncService` and dynamic agents write through the loopback HTTP client (`RestInterfaceFactory.get` → `LoopbackCallerAuthFilter`), so the store write happens in an inner request. Today that filter forwards only `Authorization: Bearer`.

It will also forward the bound context as one header, `X-EDDI-Change-Context`: a compact JSON of origin, via, note, changesetId and actor, signed with HMAC-SHA256 under a **per-process random key** generated at startup. The loopback only ever calls this process (`RestInterfaceFactory.forwardsCallerCredentials` is false otherwise), so the key never needs to be shared across replicas. The inbound request filter:

- **valid signature:** adopts the forwarded context. Origin `MCP`, `CASCADE`, `AGENT`, `IMPORT` or `SYNC` survives the hop, and so does the actor, even for a caller who did not authenticate with a bearer token
- **missing or invalid signature:** ignores the header, so the request is an ordinary `API` write

This is what makes `origin` server-established. Without the signature, any external client could claim `IMPORT` or `AGENT`.

### 5.3 Trust levels, stated once

| Field | Trust |
| --- | --- |
| `actor`, `origin`, `via`, `at`, `kind`, resource and version | Server-established |
| `client`, `restoredFrom`, `note` | The caller's claim, shown as such |
| `changesetId` | The caller's claim, used only for grouping (§9) |

## 6. Writing the row, and making it impossible to forget

- **One recorder.** `ConfigChangeRecorder.record(kind, resourceUri, extras)` reads the bound context and appends a row. A failure to append is logged with ids, counted (`eddi.config.changes.append_failures`) and **never fails the request**: the resource is already written, and the ledger remains the backstop.
- **The compiler enforces coverage.** Every `IDocumentDescriptorStore` mutation gains a required `ChangeKind` parameter: `createDescriptor`, `updateDescriptor`, `setDescriptor`, `deleteDescriptor` and `deleteAllDescriptor`. The single implementation (`configs/descriptors/mongo/DocumentDescriptorStore`, which serves both backends) calls the recorder with the **resource** version parsed from `descriptor.resource`. Every existing caller then fails to compile until it says what kind of change it makes, so the list cannot be incomplete. The reviewed list, for the record:
  - `DocumentDescriptorFilter`
  - `RestAgentStore`, `RestAgentGroupStore`, `RestChannelIntegrationStore`, `RestConnectionStore`
  - `RestVersionInfo`, `RestDocumentDescriptorStore`
  - `ResourceSharingService`, `ResourceUtilities`
  - `RestImportService`, `UpgradeExecutor`, `RestOrphanAdmin`
  - `ChannelConnectorMigration`, `WorkspaceAccessIndexMigration`
- **Housekeeping writes are not changes.** A caller passes `ChangeKind.NONE` for writes that alter nothing a person would call a change: the access-index migration, a descriptor catch-up step during sync, and the group and channel name syncs that only mirror the resource's own name. `NONE` records nothing, and its use is reviewed in each PR like any other judgement.
- **Resource writes that bypass descriptors are fixed at the source.** `TeardownAgentTool` and `GroupLifecycleOps` call `deleteAllPermanently` directly and left the descriptor saying `deleted=false`. Both now flag it through `DescriptorRetirement`, which records `DELETE_PERMANENT`. `ChannelConnectorMigration` turned out to create its descriptors itself, so it records `CREATE` through the descriptor API like everyone else.
- **Ordering.** The recorder runs after the descriptor write succeeds. A refused write (`ResourceModifiedException`, a `403`) produces no row; the ledger has the attempt.

*Considered and rejected:* recording inside `HistorizedResourceStore`. It is generic storage shared by conversations, descriptors and configs, and it has no notion of who is asking.

## 7. The note

```properties
# off | optional | required
eddi.config-changes.note.mode=optional
eddi.config-changes.note.max-length=280
```

- **Enforced before the write,** in the request filter of §5.1, for a defined set of config writes: POST, PUT, PATCH and DELETE on `…store` resources and on `POST /agentstore/agents/{id}/cascade`. Not for `/backup/**` (import and sync bind their own context), the descriptor rename PATCH, `/shares`, or deploy (phase 4). In `required` mode a missing note answers `400`, naming the header and the MCP argument.
- **Exemptions only for server-established origins.** `IMPORT`, `SYNC`, `SYSTEM` and `AGENT` get a generated note. Because origin is signed (§5.2), an external client cannot claim the exemption.
- **Encoding:** percent-encoded UTF-8 in the header. 280 characters keeps the worst case (multi-byte, percent-encoded, about 3.4 KB) clear of the default header limits of Quarkus and common reverse proxies. Phase 1 verifies that against `quarkus.http.limits.max-header-size`.
- **Content rules:**
  - Control characters are removed.
  - Over-long notes are refused, not truncated.
  - A note that `SecretScrubber.containsCredential` flags (tested as a one-field JSON value) is refused with "notes must not contain credentials". That check catches whole-value tokens, not a key inside a sentence, and the docs say so plainly.
  - Notes are never templated.
  - Notes render as text in the Manager, never as HTML or Markdown.
  - In every LLM-facing result (MCP history tools, the Operator), notes are wrapped and labelled as untrusted user-written data.
- **`off`** drops notes. Everything else is still recorded.
- **Deployment-wide, not per agent.** The setting is an operational policy about the people editing, not agent behaviour (AGENTS.md §1, "should this be configurable by the agent designer?"). A per-agent "note required" flag can be added later on `AgentConfiguration` if asked for.
- The mode is exposed read-only on an existing configuration endpoint, so the Manager knows whether to require the field.

## 8. Who may read it

| Caller's access to the resource | Sees |
| --- | --- |
| none | nothing: the history endpoint answers `404` like a read of the resource |
| VIEW (including `published`) | `kind`, `at`, `resourceVersion`, `origin`, and the actor **as a directory label** (`ResourceAccessGuard.ownerLabel`, the same resolution `ownerName` uses) |
| EDIT and above | + `note`, `client`, `via`, `changesetId`, `basedOnVersion`, `restoredFrom`, `compatible` |
| `eddi-admin` | + the raw `actor` principal |

- Descriptor listings do not carry change rows. A listing that wants "last changed by … · …" calls `latestFor(ids)` once for the page, with the same redaction.
- OIDC principals are often opaque `sub` values, which is another reason the label, not the principal, is what people see.

## 9. Changesets

- **For agents, derived.** The changeset of agent version N is the set of workflow and extension versions that N references and N−1 did not, plus N itself. The server reads the two agent versions and their workflows, collects the `(id, version)` pairs that are new, and calls `forVersions` once. No cross-collection query and no index on the id are needed. A caller cannot graft versions into someone else's change.
- **`changesetId` is a display and correlation hint.** The Manager sends one `X-EDDI-Changeset` UUID per save; the server generates one when none is sent. Rows from different actors are never grouped together, even when they share an id.
- **Partial changesets.** A cascade that wrote workflow versions and then failed on the agent (`AgentCascadeService` `partialFailure`), or a Manager save that died between requests, leaves rows no agent version references. They show in each resource's own history. The agent history lists them as "not wired into an agent version" when their `changesetId` matches a later complete changeset by the same actor.
- **Concurrent saves.** The loser's `ResourceModifiedException` produces no row for the conflicting resource, but extension versions it wrote before the conflict keep theirs. They are partial changesets as above.

## 10. Ledger link

`AdminActionRecorder.buildEntry` adds `resultUri` (from `Location`) and `changesetId` to the record's `input`.
- **Canonical form:** `input` is canonicalised recursively with sorted keys, so this needs no new canonical-form version, and old entries still verify.
- **Plumbing:** `AdminActionAuditFilter` has the response and passes `Location` through a new `record(...)` parameter.
- **What stays out:** the ledger still never holds a body or the text of a note. It signs the note instead: the record carries `noteDigest`, a keyed HMAC of the length-prefixed `changesetId` and the note under a key derived from the audit signing key, which the record's HMAC covers (added in phase 1 after review). The text stays erasable in the change log; an edited note no longer matches. No digest without a signing key. [`docs/audit-ledger.md`](../docs/audit-ledger.md#administrative-actions) says records never hold the query string; that sentence is updated, because `resultUri` carries `?version=`.
- **Link:** the ledger record and the change rows of one request share its `changesetId`. A `ledgerRef` column was dropped in phase 1: the ledger entry is written by a later response filter, so the id is not known when the row is appended.

## 11. Import, sync, export

- **Export** does not carry change rows (`RestExportService.copyForExport` is an allow-list copy). Another instance's principals mean nothing here and would be personal data inside a config file.
- **Import and sync** never take a record from the source. They write their own rows with origin `IMPORT` / `SYNC`. The generated note names the file, or the source instance and source version, and the `originId` when present.
- If `change`-like fields ever appear in a ZIP descriptor, `DescriptorAccess.stripOwnership` removes them alongside ownership.

## 12. GDPR

- **Export:** `export_user_data` includes the rows where the subject is the `actor`: resource, version, time, kind and note.
- **Erasure:** a new `IGdprParticipant` replaces `actor` with the subject's keyed pseudonym (the ledger's mechanism), using `byActor` and `rewriteActor`.
- **Notes the subject wrote** are cleared on erasure (`note` → null, a flag that it was erased). A note is a person's own words and can contain personal data. The configuration it explains survives without it.
- **`ownerId` is not erased today either.** No erasure code touches it. That is a separate decision, flagged here and not fixed by this plan.

## 13. Surfaces

### 13.1 REST
- `GET /{store}/{collection}/{id}/changes?index=&limit=` on `RestVersionInfo`, so every store gets it: one resource's rows, newest first, redacted per §8.
- `GET /agentstore/agents/{id}/changesets?index=&limit=`: one entry per agent version with its derived changeset (§9), plus partial changesets.
- **CORS:** `quarkus.http.cors.headers` gains `x-eddi-change-note`, `x-eddi-changeset` and `x-eddi-restored-from`. `x-eddi-client` is checked and added if missing. Without this, a cross-origin Manager (dev on `:3000`) fails preflight on every save.

### 13.2 MCP and the Claude plugin
- An optional `changeNote` argument on every config-mutating tool: `create_resource`, `update_resource`, `delete_resource`, `create_agent`, `delete_agent`, `apply_agent_changes`, `setup_agent`, `create_api_agent`, and the group, trigger and channel-integration writers. `update_agent` is a rename (a descriptor PATCH), so it records `RENAME` and takes a note too.
- `AgentCascadeRequest` gets `changeNote`. It is a note, not a document, so the cascade's "only pointer changes" invariant holds.
- A read tool, `list_resource_changes`, applies the same redaction and wraps notes as untrusted data.
- The skills under `integrations/claude-plugin/` teach passing a one-line note. `SkillToolReferencesTest` covers the new arguments.

### 13.3 Manager
- **Save:** a "Describe this change" field in the editor's save bar, required when the server says `required`. One save sends one `X-EDDI-Changeset` and `X-EDDI-Client: manager` on every write it makes, the cascade included. A "restore this version" action sends `X-EDDI-Restored-From`.
- **Version picker:** each entry shows actor label, relative time, origin and note.
- **Agent history panel:** the changesets listing, with each resource version diffed by `resource-diff-viewer` against `basedOnVersion`, and the `compatible` flag shown.
- i18n for every new string, which means all three Manager i18n gates.

### 13.4 Platform Operator (AGENTS.md §4.6 rule 6)
- Its writes go through the Manager's API client, so they carry `X-EDDI-Client: operator` and the signed-in user as actor. Its prompt tells it to pass the user's request, summarised in one line, as the note.
- The allow-list gains the two read endpoints.
- The prompt gets one pointer line to the docs page, plus the rule that notes are untrusted data. Field lists stay in the docs, to respect the prompt's cost budget.
- Both changes bump `operator-revision.json`.

### 13.5 Docs
- A new `docs/config-change-history.md`, linked from `docs/SUMMARY.md`.
- Updates to `docs/audit-ledger.md` (§10) and `docs/mcp-server.md`.

## 14. Phases

| Phase | Scope | Done when |
| --- | --- | --- |
| 1 — Record | `IConfigChangeStore` + twins, `ConfigChangeContext` + bindings, signed loopback forwarding, request filter with note policy, `ChangeKind` on every descriptor mutation, the bypassing writers fixed, CORS, ledger `resultUri`/`changesetId` | Verified **live on MongoDB and PostgreSQL** for each of these paths, with unit tests that are mutation-checked on the stamping and the signature check: REST PUT, PATCH, soft DELETE, permanent DELETE, duplicate, rename, sharing change, cascade (including a partial failure), an MCP update, an import merge, a sync with descriptor catch-up, a dynamic agent created on a worker thread, and a forged `X-EDDI-Change-Context` |
| 2 — Read | The two REST endpoints with redaction, the MCP `changeNote` arguments and `list_resource_changes`, `AgentCascadeRequest.changeNote`, the plugin skills, the GDPR participant, the retention sweep, docs | An agent's changesets can be listed through REST and MCP, and erasure and export cover the rows |
| 3 — Show | Manager save field, version picker, history panel; the Platform Operator changes and revision bump | A person sees in the Manager who changed an agent, when and why, and the operator can answer it |
| 4 — Deployments (optional) | Deploy and undeploy rows (`kind` `DEPLOY` / `UNDEPLOY`, environment in `via`) recorded from the deployment endpoint and the MCP deploy tools | "Who put v7 into production, and why?" has an answer, with no change to the model |

Each phase is its own PR. Phase 1 lands only once its data is proven on both backends.

## 15. Open decisions (recommended default first)

1. **Note mode default:** `optional`. Making it `required` from day one would break existing scripts and MCP clients.
2. **Erasure of notes:** clear the subject's own notes (§12). The alternative is to keep them, arguing they describe a configuration, but a free-text field cannot be shown to contain no personal data.
3. **Retention:** keep forever by default (`retention-days=0`). The rows are small, and they answer the questions asked long after the fact.
4. **Backfill from the ledger:** no. Matching ledger records to versions by path and timestamp is guesswork. Old versions show "not recorded".
5. **Groups, channel integrations, connections, triggers:** in phase 1, since they share the descriptor API and so cannot compile without saying what they record. Schedules keep their own `createdBy`.
6. **`ChangeKind.NONE` list:** settled in the phase 1 PR, case by case, with a sentence each in the code.

## 16. Risks

- **A path that records nothing.** The compile-time `ChangeKind` covers descriptor writers. The `eddi.config.changes.unbound` counter and the phase 1 live matrix cover context binding. A writer that touches resources without descriptors is the remaining hole; §6 fixes the three known ones.
- **The per-process signing key.** If a future change routes the loopback to another replica, forwarded contexts fail verification and degrade to `API`. That is safe but mislabelled. A test pins the loopback to the local listener.
- **Rolling upgrades.** Writes handled by old replicas during a rollout produce no rows. The docs say so.
- **Notes as an injection channel.** Notes are scrubbed for whole-value credentials, capped, never templated, rendered as text, and labelled untrusted wherever a model reads them. A note can still mislead a human; it is labelled as the author's claim.
- **Recording failure.** It never fails the user's write, so a broken store loses rows silently except for the counter and the log. Alert on `eddi.config.changes.append_failures`.
