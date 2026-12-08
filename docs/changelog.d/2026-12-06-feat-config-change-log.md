## ✨ feat(configs): record who changed a configuration version, how and why (2026-12-06)

**Repo:** EDDI (`feat/config-change-log`)

### What changed and why

A new configuration version used to say nothing about who made it or why. Phase 1 of the [change-tracking plan](../../planning/config-change-tracking-plan.md) records it. Every configuration descriptor write now appends one row to an append-only change log: resource and version, kind (`CREATE`, `UPDATE`, `DELETE`, `DELETE_PERMANENT`, `RENAME`, `SHARING`, `IMPORT`, `SYNC`, `ROLLBACK`), time, actor, origin, client, an optional note and a changeset id. The rows outlive the resource, a permanent delete included. See [Configuration Change History](../config-change-history.md).

- **Store:** `IConfigChangeStore` with a MongoDB (`configchanges`) and a PostgreSQL (`config_changes`) twin, selected in `DataStoreProducers`, with a shared contract test run against both (`ConfigChangeStoreContract`).
- **Every writer has to say what it records.** The five descriptor writes moved off the generic `IDescriptorStore` onto `IDocumentDescriptorStore` (with a required `ChangeKind`) and `IConversationDescriptorStore` (unchanged). Every configuration writer stopped compiling until it named a kind. The compiler listed 31 call sites, two more than a search had found. `ChangeKind.NONE` marks housekeeping (index backfills, name mirroring, a sync's descriptor catch-up), with a comment at each use.
- **Deletes record once.** `RestVersionInfo` records the soft or permanent delete. `DocumentDescriptorFilter`'s repeat of the same write records nothing. A permanent delete of a resource that was soft-deleted before is still recorded. `TeardownAgentTool` and a group's ephemeral cleanup deleted agents without touching their descriptor. Both now flag it through `DescriptorRetirement`.
- **Origin is server-established.** `ConfigChangeRequestFilter` attaches an `API` context to every REST write, or `IMPORT` / `SYNC` from the endpoint path. `McpAuditInterceptor` binds `MCP`, `AgentCascadeService` binds `CASCADE`, `CreateSubAgentTool` binds `AGENT`, and migrations bind `SYSTEM`. Writes that re-enter the API over the loopback carry the context in `X-EDDI-Change-Context`, signed with HMAC-SHA256 under a per-process random key (`ChangeContextCodec`). A missing, forged, foreign or stale signature is ignored.
- **Notes:** `X-EDDI-Change-Note` (percent-encoded), with `eddi.config-changes.note.mode` = `off` / `optional` (default) / `required` and `note.max-length` (280). In `required` mode a configuration write without a note answers `400` before anything is written. A note that is too long or looks like a credential is refused, never truncated or stored.
- **Ledger link:** the admin-action records of configuration writes gain `resultUri` and `changesetId` in `input`. No new canonical-form version is needed; [audit-ledger.md](../audit-ledger.md#administrative-actions) is updated.
- **The reason is signed, not stored, in the ledger.** When the ledger has a signing key, a configuration write's record also carries `noteDigest`: HMAC-SHA256 of the length-prefixed `changesetId` and the note, under a key derived from the audit signing key with its own label (`AuditHmac.noteDigest`). The record's HMAC covers it, so a note edited in the change log no longer matches, while the text itself stays erasable there. The changeset binding keeps identical notes in different records from correlating. MCP tool-call records now carry the call's `changesetId` and `noteDigest` too. `AuditLedgerService.noteDigestMatches` checks a note under the current or a retired key; showing the result is part of the phase 2 read API. No digest is written without a signing key, because an unkeyed hash of a short note can be guessed.
- **CORS** allows `x-eddi-client`, `x-eddi-change-note`, `x-eddi-changeset` and `x-eddi-restored-from`. `x-eddi-client` was already sent by the Manager but was missing from the list.
- **Metrics:** `eddi.config.changes.recorded`, `eddi.config.changes.unbound` (a write with no context: a writer path to fix) and `eddi.config.changes.append_failures`. A failed append never fails the write. They are charted in the Full Metrics Reference (`Tenancy, Quotas & Audit`), listed in [metrics.md](../metrics.md), and the two properties are in [configuration-reference.md](../configuration-reference.md).

### Verified

- **Unit tests:** 1,665 tests in 73 classes, 0 failures. That is every test class this branch touches plus the full guard list in [`ship-pr`](../../.claude/skills/ship-pr/SKILL.md), with `SanitizedLogSinksTest`, `CryptoInventoryTest`, `ConfigurationReferenceCoverageTest` and `MetricsDashboardCoverageTest`. The whole unit suite was not run locally.
- **Store ITs:** `MongoConfigChangeStoreIT` and `PostgresConfigChangeStoreIT` run the shared contract (append, paged history, `forVersions`, `latestFor`) against real databases. 10 tests, 0 failures.
- **Mutation-checked:**
  - removing the signature check
  - dropping the update's recording
  - recording a repeated delete twice
  - adopting an unsigned header

  Each makes its test class fail. A unit test also shows that the new ledger fields are signed: rewriting `resultUri` breaks the entry's HMAC.
- **Live, on MongoDB and PostgreSQL**, with authentication off and `note.mode=required`:
  - REST create, update, PATCH, rename, sharing, duplicate, soft and permanent delete
  - a forged context header
  - the required-note and credential refusals
  - a cascade (two rows sharing the request's note and changeset)
  - an MCP `update_resource` through the loopback
  - a ZIP import and a merge re-import
  - a sync in each direction between the two instances, create and update
  - an orphan purge
  - the ledger records' `resultUri` and `changesetId`

  Every path produced exactly one row with the expected kind, origin and actor, no resource version had the same kind recorded twice, and `eddi_config_changes_unbound_total` stayed 0. 54 of 54 checks passed on each store. The run found three bugs, all fixed:
  - an anonymous MCP caller was attributed to `system`
  - a sync's creates were labelled `IMPORT`
  - an orphan purge recorded its delete twice

### Review fixes

A local review of the branch found these problems, all fixed with tests:
- **Note bypass:** in `required` mode, a write made through an endpoint outside the configuration collections (agent setup, group templates) reached the stores over the loopback without a note. The inner request now asks for one unless its origin is server-established.
- **Stray note headers:** a malformed or credential-looking note header could fail a write that records no note, such as a conversation turn. The header is now read only where a note is recorded.
- **Header replay:** a signed context header could be replayed for five minutes. Each header now carries a one-time id.
- **Mislabelled rows:**
  - a ZIP upgrade import was recorded as `SYNC`
  - derived writes (a cascade) inherited the request's `restoredFrom`
  - a sub-agent's actor came from the conversation's unverified userId
- **Smaller fixes:**
  - a soft delete at a lagging descriptor version could record two rows
  - a matrix parameter could hide a configuration path from the checks

### Not covered yet

- **Dynamic agents** (`create_sub_agent`) and the teardown tool are covered by unit tests, not by a live run: they need a model that calls the tool.
- **Actor attribution with real authentication** (an OIDC principal through the loopback) was not run live. With authentication off, every actor is `anonymous`.
- **Not exercised live:**
  - a partial cascade
  - an import that fails and rolls back (`ROLLBACK` rows)
  - a sync that has to catch up a lagging descriptor

  The kinds those paths record were chosen by reading the code and are pinned by unit tests.
- **`required` mode:** the Manager and the Platform Operator send no note before phase 3, so `required` mode refuses their saves.
- **GDPR:** covered since the review follow-up below.

### What's next

Phase 2 of the plan:
- the REST and MCP read surfaces, with access-level redaction
- a `changeNote` argument on the MCP tools, so `required` mode covers them
- the retention sweep

### Review follow-up (2026-12-07)

CodeRabbit's review of `098a8b01e6`, fixed on the same branch:

- **GDPR.** `ConfigChangeGdprParticipant` (new) erases by rewriting a row's actor to the keyed pseudonym the audit ledger uses and dropping its note; the export carries the person's rows. `IConfigChangeStore` gains `byActor` and `pseudonymizeActor`, on MongoDB and PostgreSQL. `system` and `anonymous` are never touched. [GDPR](../gdpr-compliance.md) and [the change history page](../config-change-history.md#limits) say so.
- **Notes on endpoints outside the collections.** `ConfigChangeRequestFilter` asks for and keeps the note on agent setup (`/setup`, `/setup-api`, `/{id}/setup-api/sync`) and template instantiation before anything is written, so setup can no longer vault a credential and then fail on its first loopback write. Sharing records a note but never asks for one. With notes `off`, a malformed note header is ignored.
- **Replay window.** `ChangeContextCodec` checks a header's age, sweeps expired ids and redeems the id in one step under a lock, reading the clock once: a sweep can no longer reopen a consumed header to a request that stalled. The sweep runs once per five-minute window instead of scanning the map on every request past 10,000 ids.
- **Versions with no row.** `IDocumentDescriptorStore.advanceDescriptor` moves the current descriptor to a version written where no `DocumentDescriptorFilter` follows, and records it. Used by group updates (the MCP group tools call the store in-process), sender-list edits (a `POST` answering 200), merged snippets, and merged resources whose archive has no `.descriptor.json`. The filter leaves a descriptor that already names the new version, so an HTTP update still records one row.
- **Kinds.** A `CREATE` under an import or sync origin is recorded as `IMPORT` or `SYNC` (connections write their own descriptor on create). A permanent delete and the filter's plain delete in the same request share one dedup key, so only the permanent row is kept.
- **Smaller ones.** A changeset id the ledger would redact as a credential (`sk-…`) is replaced by a generated one, so both records and the note digest name the same id. `ConfigChange.at` is truncated to milliseconds in the record itself. The PostgreSQL `actor` column is `TEXT` with a hash index, so a long principal no longer fails the append. The plan's storage estimate states its assumptions.

CodeRabbit's review of `948c3e418d`, fixed on the same branch:

- **`ReservedPrincipalsTest`.** The recorder's `delete:` de-duplication key is classified as not a principal; it had turned `Build & Test` red.
- **Capped export.** The `configChanges` export section is now `{changes, truncated}`: past 10,000 rows it says `"truncated": true`, so the bundle reports `complete: false` instead of silently dropping the oldest rows.
- **Overtaken versions.** When a concurrent save moves the descriptor past the version a write produced before that write's `advanceDescriptor` runs, the descriptor is left alone and the overtaken version is still recorded (`IDocumentDescriptorStore.recordChange`). A move refused because another one landed between read and write (`ResourceModifiedException`) re-reads and decides again, up to five times. Equal versions stay a no-op, which is how `DocumentDescriptorFilter` avoids a second row.
- **Actors PostgreSQL cannot store exactly.** A principal containing U+0000 or an unpaired surrogate would be stored with U+FFFD in their place and share an actor with another principal. Both stores now refuse such an actor on append (the recorder skips it and counts an append failure, the write succeeds) and find nothing when reading or erasing by it (`IConfigChangeStore.isStorableActor`).
- **A write under way during an erasure.** After appending, the recorder asks `ErasedSubjects` whether the actor was erased at or after the row's time and, if so, pseudonymises that row (`IConfigChangeStore.pseudonymizeRow`, both backends). Erasure records the subject before its participants run, so the row is reached either by the participant's pass or by this check. An unreadable check pseudonymises the row (fail closed, `eddi.config.changes.erasure_check_failures`).
- **Rolling upgrades.** [GDPR](../gdpr-compliance.md) and [the change history page](../config-change-history.md#limits) say that an erasure handled by a replica of the previous release does not reach the change history and must be re-run once every replica is upgraded, as for the other steps added in a release.
- **Metrics coverage:** `eddi.config.changes.erasure_check_failures` is charted in the Full Metrics Reference (with the other change-log meters) and listed in [metrics.md](../metrics.md).

CodeRabbit's review of `37c1fecfe2`, fixed on the same branch:

- **What the in-flight erasure check does not cover.** [GDPR](../gdpr-compliance.md), [the change history page](../config-change-history.md#limits), [metrics.md](../metrics.md), the dashboard panel and the `ConfigChangeRecorder` Javadoc no longer promise that a write under way cannot bring the name back. Two rows keep the actor and the note until the erasure is re-run: one whose rewrite failed (counted in `eddi.config.changes.erasure_check_failures`, logged at error with the row's id), and one stamped after the erasure finished, which by its time is new data of a returning user. Closing that second window would need the request's admission time carried in `ChangeContext` and the loopback codec; it is documented instead. The change history page's metrics table gains the counter.
- **Reverse-reference lookups need no note.** `POST /agentstore/agents/descriptors` and `POST /workflowstore/workflows/descriptors` only read, but `required` note mode refused them. `ConfigChangeRequestFilter.isConfigWrite` now takes the method and exempts exactly those two; the admin-action audit filter uses the same check, so their ledger records carry no changeset.

Two design gaps of the PR's own feature, closed on the same branch instead of documented (2026-12-07):

- **A late write no longer keeps the erased actor.** `ChangeContext` gains `admittedAt`: `ConfigChangeRequestFilter` stamps it before anything else runs, `ConfigChangeContext.derive` keeps the context in effect's (and stamps now only when nothing is in effect, e.g. an MCP tool call), and `ChangeContextCodec` signs it into the loopback header as its own field (`adm`), separate from the header's issue time. `ConfigChangeRecorder` checks `ErasedSubjects.covers` against the admission time — or the row's time when none is known, never `null`, which would mean "any erasure" — so a write admitted before an erasure is scrubbed even when its row is stored after the erasure finished. Proof: erasure records the person immediately before its participants run, so the check either reads the record (whose time is at or after every admission before it) or ran before it, and then the row was stored before the participant's pass, which rewrites it. A write admitted after the recorded time is a returning user's and is kept. No store or `ErasedSubjects` change, so both backends stay identical. The caveat ("re-run the erasure once in-flight writes finish") is gone from [GDPR](../gdpr-compliance.md) §19, [the change history page](../config-change-history.md#limits) and the Javadoc; only a failed rewrite still needs a re-run. Tests: `ConfigChangeRecorderTest.LateWrite` against a real `ErasedSubjects` over an in-memory store (admitted before and stored after: scrubbed; same millisecond: scrubbed; admitted after: kept; no admission: row time; another person's erasure: kept), the admission time pinned in the mocked check, the codec round trip, the filter's stamp and a forwarded context keeping the outer admission, and `derive` keeping or stamping it.
- **Read-only `POST`s need no note.** `POST /apicallstore/apicalls/discover-endpoints` and `POST /mcpcallsstore/mcpcalls/discover-tools` (fetch a spec or probe a server and return the result; nothing is stored until the caller saves), and `POST /ragstore/rags/{id}/search`, `/{id}/evaluate` and `/{id}/sources/{sourceId}/preview` (embed and search like an agent's retrieval, or crawl in `PREVIEW` mode, which embeds and records nothing) write no version, descriptor or row, but `required` mode refused them. `READ_ONLY_POSTS` becomes a list of whole-path patterns, `POST` only. Source `run`, `ingest`, `reembed` and file uploads write the knowledge base and are still asked. Tests cover each exemption, every other method on those paths, and the neighbouring paths (`…/x` one segment deeper, the collection, the resource, `ingest`, `run`, `files`). [The change history page](../config-change-history.md#requiring-a-reason) lists them.

CodeRabbit's review of `2b89449506`, fixed on the same branch (2026-12-08):

- **A sharing change's note is signed in the ledger.** The note was read for `/descriptorstore/descriptors/{id}/shares`, but `AdminActionAuditFilter` gave the ledger a changeset and note digest only for collection writes, imports and syncs, so a sharing row's note had no signed counterpart. `ConfigChangeRequestFilter.recordsChange` is now the one classification both filters use: a configuration write, agent setup, template instantiation, an import or sync, a sharing change. The audit filter classifies on the segment path (`pathOf`, now public), so a matrix parameter cannot hide the write; read-only `POST`s still carry neither. Tests in `AdminActionAuditFilterTest` and `ConfigChangeRequestFilterTest`.
- **A dynamic agent is admitted when its tool call begins.** `CreateSubAgentTool` takes the admission time before it reads the parent profile and keeps the earlier of that and the derived context's, so an erasure completing during the read is still after it (`CreateSubAgentToolHitlTest`).
- **What the docs promise about late writes and clocks.** [The change history page](../config-change-history.md#limits), [GDPR](../gdpr-compliance.md) and the `ConfigChangeRecorder` Javadoc say that the participant's pass has no time cutoff, so a row of a returning user that lands before the pass reaches it is pseudonymized too, and that the in-flight check compares times to the millisecond with no `eddi.gdpr.tombstone-clock-skew` allowance.

CodeRabbit's review of `9956220f9d`, fixed on the same branch (2026-12-08):

- **The erased-subject record is read from the primary.** `MongoErasedSubjectStore` read `gdpr_erased_subjects` through the client's `nearest()` default, so the after-append check could ask a secondary that had not applied an erasure just committed, get "not erased", and keep the actor and the note with nothing counted or logged. It now reads from the primary with majority read concern and writes with majority write concern, as `ErasureTombstoneStore` does (`MongoErasedSubjectStoreTest`). PostgreSQL has no such lag.
- **Which ledger records carry what.** [The audit ledger](../audit-ledger.md#administrative-actions) and [the change history page](../config-change-history.md#relation-to-the-audit-ledger) said every configuration write's record carries `resultUri`; only a response whose `Location` names a configuration version does, so a delete and a refused write have none. They also promised every accepted note a digest: only when the ledger has a signing key, and there is no record when administrative-action records or the ledger are off. The `recordsChange` Javadoc and the audit filter's comment say the same now.
- **Re-read against the code.** The change history page now says that control characters in a note become spaces and malformed percent-encoding is refused, that an ill-formed changeset id is replaced and the client name cut to 64 characters, that a loopback header is single-use, that a sub-agent's actor is the turn's verified caller (never the conversation's `userId`), and names the append-failure metric as the table does. An MCP tool call's record carries `noteDigest` only once MCP tools take a note.

```decision-log
| 2026-12-06 | The change log is its own append-only store keyed by resource version, not a field on the descriptor | Descriptors are copied forward and rewritten in place, so a missed stamp misattributes the next version and deletes, renames and sharing overwrite it | A `change` object on each descriptor version |
| 2026-12-06 | `ChangeKind` is a required parameter of every configuration descriptor write | A recorder that writers must remember to call misses the writer nobody remembered; the compiler found two such call sites | An interceptor on the generic storage; a runtime "unbound" check alone |
| 2026-12-06 | The loopback carries the change context in a header signed with a per-process random key | MCP, cascade, import and agent writes land in an inner request; without a signature any client could claim the `IMPORT` exemption from a required note | Trusting a plain header; a key shared across replicas (the loopback only calls its own process) |
| 2026-12-06 | The ledger signs a keyed digest of the change note, bound to the changeset, instead of holding the note | The note was the only part of a change no signature covered; text in an immutable signed record could not be erased under GDPR, a keyed digest can stay | The note text in the ledger; an unkeyed SHA-256 (guessable for short notes); signing each change-log row |
| 2026-12-06 | No `ledgerRef` column; the ledger record and the rows share the `changesetId` | The ledger entry is written by a later response filter, so its id is unknown when the row is appended | Writing the row after the ledger; looking the entry up by timestamp |
| 2026-12-07 | GDPR erasure pseudonymizes change-log rows instead of deleting them | What changed, when and how describes the configuration, not the person; the actor and the note are the personal part | Deleting the rows; leaving them to a later release |
| 2026-12-07 | Writers no response filter follows move the descriptor themselves through `advanceDescriptor`, and the filter skips a descriptor already moved | One shared step for MCP, imports and non-update endpoints, with no double row on HTTP | Recording from the filter only; a per-request dedup of `UPDATE` rows |
| 2026-12-07 | A change-log actor with U+0000 or an unpaired surrogate is refused on both backends, not encoded | PostgreSQL's sanitising data source makes such a name collide with another principal's; refusing matches the connection grant and OAuth state stores and keeps both backends' rows equal | An injective encoding of every actor; refusing on PostgreSQL only |
| 2026-12-07 | A config write that lands during an erasure of its actor scrubs its own row after an `ErasedSubjects` check, failing closed | The approval projector's ordering argument applies unchanged and needs no async-writer drain; a row losing its attribution is the safe side | Registering the recorder as an `AsyncErasureWriter`; failing open on an unreadable check |
| 2026-12-07 | The post-append erasure check is measured from the write's admission time, carried in `ChangeContext` and the signed loopback header | A slow write admitted before the erasure lands after it; the row's time cannot tell it from a returning user's, the admission can, and the existing record-before-participants ordering proves it | Documenting the window; re-recording the erasure after its participants; scrubbing on any erasure record (would erase a returning user's attribution) |
| 2026-12-08 | One predicate, `ConfigChangeRequestFilter.recordsChange`, decides both where a note is read and which ledger records carry the changeset and note digest | A note accepted for a write whose ledger record did not sign it (sharing) left that class of change without the ledger's independent check; one shared classification cannot drift | Adding the shares path to the audit filter alone; adding it to `isConfigWrite` (would make sharing require a note in `required` mode) |
```
