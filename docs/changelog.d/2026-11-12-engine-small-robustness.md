## 🐛 fix(engine): dead-letter payload JSON, logSizeLimit parsing, unreadable Postgres deployment rows (2026-11-12)

**Repo:** EDDI (`fix/engine-small-robustness`)

### What changed and why

Three small robustness fixes, independent of each other.

- **Dead-letter payload is built with Jackson.** The node-local dead-letter ring
  (the in-memory coordinator, and the cluster coordinator's fallback while NATS is
  unavailable) built each entry's `payload` with `String.format`, escaping only
  double quotes. A failure message with a backslash or a newline gave invalid JSON,
  and one carrying `\"` could close the string early and add fields of its own. The
  payload is now an `ObjectNode` written by a plain `ObjectMapper`, as
  `JetStreamDeadLetterStore` writes its messages; the field names and types
  (`conversationId`, `error`, `timestamp` as a number) are unchanged. The error text
  of a ring entry (its `error` field and the payload) now goes through
  `SecretRedactionFilter.redact` first, because an exception message routinely
  carries a resolved URL or a provider error body and the entry is served by the
  dead-letter REST endpoints. The JetStream path (`ClusterConversationCoordinator` →
  `JetStreamDeadLetterStore.append`) still stores the raw message; it is not
  changed here.
- **`logSizeLimit` no longer fails the turn on a bad value.** `LlmTask` parsed the
  templated parameter with a bare `Integer.parseInt`, so `"ten"`, `"3.5"` or an
  out-of-range number threw `NumberFormatException` out of the task on every turn.
  The value is now trimmed; blank falls back silently, and a non-integer or a number
  below `-1` falls back with one WARN naming the agent, the conversation, the kind
  of problem and the value's length — not the value itself, which is the rendered
  template and can carry conversation data. The fallback is the task's
  `conversationHistoryLimit`; when that is `null`, an absent or blank value still
  means `-1` as before, but an invalid one gets the default `10`, never unlimited
  (see the last review follow-up). `-1` (unlimited) and `0` keep their
  meaning. [`langchain.md`](../langchain.md) now says so.
- **One bad row no longer breaks reading every Postgres deployment.**
  `PostgresDeploymentStorage` mapped rows with `Enum.valueOf`, so a single row with
  an unknown `deployment_status`, or a v5 environment name (`unrestricted`,
  `restricted`), threw `IllegalArgumentException` out of `readDeploymentInfos` —
  the read the startup redeploy depends on. A row whose status is unknown or null,
  or whose environment is not exactly `production` or `test`, is now skipped with
  a WARN naming the agent id, version and (sanitised) value by the deployment sweep (see the review follow-up below: every other read now fails
  closed on such a row). Neither value is guessed: reading a status as `deployed` or
  `undeployed` would deploy or drop an agent nobody asked for, and the environment
  is part of the table's primary key, which every later write uses. Note that the
  MongoDB twin still fails the whole read on an unknown status (Jackson raises
  `InvalidFormatException`, surfaced as `ResourceStoreException`), and reads the
  environment leniently through `Environment.fromString`; neither is changed here.

- **Review follow-up: only the deployment sweep reads partially; every other read fails closed.**
  Skipping an unreadable row in `readDeploymentInfos` broke callers that read a missing
  record as "not deployed": `RestOrphanAdmin.scanDeployedAgents` (and the purge re-check)
  relied on that read failing to report an incomplete scan instead of purging, so a
  deployed version whose row had a legacy environment would have had the workflows and
  extensions only it pins reported as orphans and deleted (rolandpickl, CodeRabbit).
  `readDeploymentInfos(...)` and the point read `readDeploymentInfo(...)` now throw
  `ResourceStoreException` when a row is unreadable (after logging it), never a partial
  answer. The partial read is a separate method, `readReadableDeploymentInfos(status)` on
  `IDeploymentStorage` / `IDeploymentStore` (the default delegates to the strict read, so
  MongoDB is unchanged), used only by `AgentDeploymentManagement`: the sweep, the
  on-demand cluster check and the daily superseded-version cleanup act only on the rows
  they read, so a row left out means that agent is not deployed or touched. The one
  place that acts on an absence, the cluster-mode undeploy of a served agent whose
  record is gone, confirms it first (see the next item).
- **Review follow-up: a row the lenient read leaves out no longer undeploys its agent in
  cluster mode.** The clustered sweep passed the lenient listing to `reconcileUndeployed`,
  which undeploys a served agent whose record has been missing for 5 seconds; a row left
  out of that listing looked like a record that was gone (CodeRabbit). Before the first
  such undeploy of a sweep, `AgentDeploymentManagement` now reads the `deployed` records
  again with the strict `readDeploymentInfos(deployed)`. If that read fails (an unreadable
  row, or the store is down), nothing is undeployed that sweep and the absence stays
  pending, with a WARN; if it succeeds, only an agent absent from it too is undeployed.
  The extra read happens only when an undeploy is due, not on every sweep. Tests:
  `AgentDeploymentManagementClusterTest.anUnreadableRowIsNotARecordGone` and
  `aRecordTheStrictReadFindsIsNotGone`. `langchain.md` now also says that a blank
  `logSizeLimit` falls back without a warning; only a non-integer or a number below
  `-1` warns (CodeRabbit).
- **Review follow-up: an unreadable row is logged once and counted in readiness.**
  `PostgresDeploymentStorage` logged a WARN for an unreadable row on every read, so
  one bad row produced a WARN every ten seconds from the sweep. It now remembers the
  rows it cannot read (keyed by the stored environment, agent and version): WARN the
  first time or when the reason changes, DEBUG on later reads, INFO when the row reads
  cleanly again. It forgets a row once it is deleted or a read that would return it no
  longer does, so the map holds at most the bad rows in the table. The cluster sweep's
  strict-read failure WARN is likewise once per streak. And a skipped `deployed` row
  is no longer invisible to health: the sweep adds the `deployed` rows its own read
  skipped to the agents in error (see the next item for how it gets them), so `agentsInErrorCount` in the readiness check counts an agent
  that is meant to be deployed but could not be read (CodeRabbit). Readiness itself
  is unchanged: the other agents stay in rotation.
- **Review follow-up: the sweep reports the rows its own read skipped, and an invalid
  `logSizeLimit` never means unlimited (CodeRabbit).** The sweep sampled the skipped
  rows from `PostgresDeploymentStorage`'s per-process cache after its read, and every
  list read updates and prunes that cache: a concurrent read whose result no longer
  held a newly unreadable row could erase it in between, and the sweep looked clean.
  `readReadableDeploymentInfos` now returns a `ReadableDeploymentInfos` (a `List`
  carrying the `deployed` rows that read skipped, built from the read's own loop),
  the sweep takes them from its result, and `unreadableDeployedRows()` is gone from
  `IDeploymentStorage` / `IDeploymentStore`; the cache only dedupes the WARN. Test:
  `PostgresDeploymentStorageUnitTest.readReadableDeploymentInfos_keepsItsSkippedRowsWhenALaterReadPrunesThem`.
  Separately, a `logSizeLimit` that renders to a non-integer or a number below `-1`
  fell back to the task's `conversationHistoryLimit`, and to unlimited when that is
  `null` — wider than the turn failing, as it did before this PR. It now falls back to
  `LlmConfiguration.Task.DEFAULT_CONVERSATION_HISTORY_LIMIT` (`10`, the field's default)
  in that case; an explicit task value, `-1` included, is still honoured. Test:
  `LlmTaskTest.logSizeLimit_invalidWithoutTaskLimitUsesTheDefaultNotUnlimited`.
- **Review follow-up: fail-safe confirmation read, whitespace `logSizeLimit`, readiness
  order (CodeRabbit).** The confirmation read before a cluster-mode undeploy was
  `readDeploymentInfos(deployed)`, filtered on status in SQL: a row whose status this
  release cannot read was simply not returned, so its agent looked undeployed and was
  undeployed locally. It is now the unfiltered strict `readDeploymentInfos()`, which
  fails on such a row (the undeploy is held), keeping only `deployed` records. Test:
  `AgentDeploymentManagementClusterTest.anUnreadableRowIsNotARecordGone` (now stubs the
  filtered read as empty) and `anUndeployedRecordInTheStrictReadIsGone`. A
  whitespace-only `logSizeLimit` failed the turn at the merge base (`Integer.parseInt`)
  but was treated as blank here, so with a `null` task limit it meant unlimited; it now
  counts as invalid (WARN, task limit, else `10`); only an empty value means unset.
  And the sweep that grants readiness deferred at startup now publishes its
  agents-in-error list first, so a health check in between cannot see UP with the old
  count (`AgentDeploymentManagementBranchTest.deferredReadinessIsGrantedAfterTheErrorListIsPublished`).
- **Review follow-up: holds scoped to the unreadable row's agent; tombstones and the
  daily fallback respect them (CodeRabbit).** The strict unfiltered confirmation read
  above failed as a whole on one unreadable row, so a single bad row held the cleanup
  of every unrelated agent, in every environment. The confirmation is now the lenient
  unfiltered `readReadableDeploymentInfos()` (new on `IDeploymentStorage` /
  `IDeploymentStore`; the default delegates to the strict `readDeploymentInfos()`, so
  MongoDB still holds everything on a bad row). `ReadableDeploymentInfos` now carries
  every skipped row as a `SkippedRow` (raw environment and status), and a removal is
  held only for an agent version with a skipped row, in any environment, since the
  environment may be the unreadable part; a failed read still holds everything. The
  agent id and version are always readable, so the hold can always be scoped; the
  storage WARNs the row itself, the sweep logs each hold at DEBUG. The same
  confirmation, read at most once per sweep, now guards the tombstone branch of
  `reconcileTransient`, which undeployed an `autoDeploy=false` agent from its
  tombstone with no persistent read at all, though a tombstone can outlive a later
  persistent redeploy whose row is unreadable. And the daily deployment job no longer
  runs the end-old-conversations fallback for an agent with a skipped row in its read:
  that row may be the compatible successor. Tests:
  `AgentDeploymentManagementClusterTest.anUnrelatedUnreadableRowDoesNotHoldTheUndeploy`,
  `anUnreadableRowIsNotARecordGone`,
  `AgentDeploymentManagementTransientTest.tombstoneIsHeldWhileTheAgentsRowIsUnreadable`,
  `AgentDeploymentManagementIdleSweepTest.noFallbackWhileARowOfTheAgentIsUnreadable`.
  Not changed, by design: the readiness check reads the error count and the readiness
  flag as two separate gauges, which can come from different sweeps (the producer
  publishes the count first); and an invalid per-turn `logSizeLimit` falls back to the
  task's own `conversationHistoryLimit`, the operator's explicit setting, even when
  that is wider.
- **Review follow-up: holds scoped to the row's environment, held tombstones kept,
  the daily job sees unknown statuses (CodeRabbit).** A skipped row whose stored
  environment is a known one now holds only its own environment/agent/version; only a
  row whose environment cannot be read still holds its agent version in every
  environment, so an unreadable `production` row no longer keeps a peer serving a
  removed `test` deployment. A tombstone held for an unreadable row or a failed read
  is now remembered on the node (`heldTombstones`) and applied once the confirmation
  clears, even after the tombstone itself expired (before, the expired tombstone was
  forgotten and the node kept serving the withdrawn version); a DEPLOYED record, a
  persistent record or no longer serving it drops the pending removal, and it is
  never re-created as an expired record. The daily job's own read filters on
  `deployed` in SQL, so a row with an unknown status never reached its hold set; the
  hold set now comes from the unfiltered lenient read, counting rows whose status is
  `deployed` or unknown (a row with a known other status is no successor), and a
  failed read holds the fallback for every agent that run. Tests:
  `AgentDeploymentManagementClusterTest.anUnreadableRowHoldsOnlyItsOwnEnvironment`,
  `aRowWithAnUnreadableEnvironmentHoldsEveryEnvironment`,
  `AgentDeploymentManagementTransientTest.heldTombstoneOutlivesItsExpiry`,
  `heldTombstoneIsDroppedByARedeploy`,
  `AgentDeploymentManagementIdleSweepTest.noFallbackWhileARowOfTheAgentHasAnUnknownStatus`,
  `anUnreadableUndeployedRowHoldsNothing`, `noFallbackWhileTheUnfilteredReadFails`.

### Design decisions

- No new redactor: the dead-letter error text uses the same `SecretRedactionFilter`
  rules the logs and the snapshot redaction use.
- The Postgres environment column is not read through `Environment.fromString`,
  which maps the v5 names and any unknown name to `production`. A row stored as
  `unrestricted` would then load as `production`: the startup and periodic sweep
  would redeploy it, while the undeploy write and the cleanup delete, keyed on
  `production`, would never reach the stored row — so it could not be undeployed.
  Skipping keeps the in-memory key equal to the stored one. On MongoDB,
  `V6RenameMigration` rewrites v5 deployment rows in place (resolving collisions);
  it does not run on PostgreSQL because EDDI 5 never did. This table was added on
  2026-03-11 and the environment enum renamed on 2026-03-21, both before 6.0.0-RC1,
  so only a database written by a pre-release development build can hold v5 names.
  Before this change such a row threw; now it is skipped and named in the log. A
  Postgres migration for it is a possible follow-up, not part of this fix.

**Code-quality follow-up:** `PostgresDeploymentStorageUnitTest` stubs `executeQuery()` through a
helper that makes the stubbing call a try-with-resources resource, so the scan no longer reports a
`ResultSet` left open in the tests this PR added. The stubbing call returns `null`, which
try-with-resources skips, so `verifyResourcesClosed()` still counts only the production code's
`close()` calls; what each test asserts is unchanged.

**Files:**
[`AbstractQueuedConversationCoordinator.java`](../../src/main/java/ai/labs/eddi/engine/runtime/internal/AbstractQueuedConversationCoordinator.java),
[`LlmTask.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/LlmTask.java),
[`PostgresDeploymentStorage.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresDeploymentStorage.java),
[`ReadableDeploymentInfos.java`](../../src/main/java/ai/labs/eddi/configs/deployment/model/ReadableDeploymentInfos.java),
[`langchain.md`](../langchain.md); tests in
[`InMemoryConversationCoordinatorTest.java`](../../src/test/java/ai/labs/eddi/engine/runtime/internal/InMemoryConversationCoordinatorTest.java),
[`LlmTaskTest.java`](../../src/test/java/ai/labs/eddi/modules/llm/impl/LlmTaskTest.java),
[`PostgresDeploymentStorageUnitTest.java`](../../src/test/java/ai/labs/eddi/datastore/postgres/PostgresDeploymentStorageUnitTest.java).
