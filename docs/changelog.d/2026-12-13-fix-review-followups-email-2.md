## 🔒 fix(email): #1499 review follow-ups — an automatic approval grants nothing, memory and lessons carry the origin taint (2026-12-13)

**Repo:** EDDI (`fix/review-followups-email-2`). Follow-ups to #1499: who approved a call, and the origin taint of
long-term memory and team lessons.

### A timeout's automatic approval is not a person's approval

- **`ApprovedCallScope` records who approved.** The rule of #1499 is that a mail-started turn may write agent
  configuration only "when a person approved that very call". `ToolLoopResumer` binds the scope around every
  non-rejected decision, including the `APPROVED` decision a tool-approval timeout with `AUTO_APPROVE` produces
  (`decidedBy: system:timeout`). That execution then passed `ToolExecutionService`, `ApiCallExecutor` and
  `OutboundHttp` as approved and was stated to EDDI's own API as `X-Eddi-Approved-Call: true`, with nobody having
  seen the call. The binding now carries `byPerson` (every decider except `system:*`, the convention the rest of the
  HITL code uses), next to the mandatory-approval attribution it already held; a new
  `run(protection, conversationId, attribution, byPerson, work)` takes it and every other overload means a person.
- **What restricts is unchanged, what grants requires a person.** `isActive` and `checkOutgoing` (the self-ungating
  rule and the own-conversation rule) apply to an automatic approval too. `isActiveFor`, `approvesHere` and the new
  `isApprovedByPerson` answer false for it; `isApprovedByPerson` replaces `isActive()` in the two granting call sites
  that knew no conversation (`EscalationGuard.refuseTool(String)` / `refuseRequest(String, URI)` and
  `McpErrorResultInterceptor`).
- **Effect.** Only mail-started (tainted) turns are affected: an `AUTO_APPROVE` timeout still executes the gated
  call, but a configuration tool or configuration endpoint inside it gets `CONFIG_REFUSAL`. Untainted turns behave
  as before. [`email-integration.md`](../email-integration.md) says so.

### Lessons and long-term memory carry the origin taint

- **`UserMemoryEntry.origin`.** The taint of the write that produced the value (`email`, or `null`). Any non-blank
  value counts as tainted (`isTainted()`), a value this version does not know included; `withOrigin`, and
  `originOf(sources)` for a value derived from several entries. The old constructor shapes stay and mean untainted;
  `withAssessment`, `withSourceEntryIds` and `asStatement` keep the origin.
- **Both stores.** MongoDB writes the `origin` field and PostgreSQL an `origin VARCHAR(32)` column (added with
  `ADD COLUMN IF NOT EXISTS`) on every value write: upsert, owned upsert, `insertIfAbsent`, `replaceIfUnchanged`, and
  the flat property merge (a new `mergeProperties(userId, properties, origin)`; the two-argument form writes
  untainted, and a store without the overload refuses a tainted merge instead of storing it untainted). A value write
  sets the stored origin to the one it is given; `setAssessmentIfUnchanged` and the access counter leave it. A stored
  MongoDB value of another type reads as tainted.
- **Every write path stamps it.** `Conversation.storePropertiesPermanently`, the `usermemory` tool (computed on the
  turn's thread in `ContextualToolsProvider`), the undo/redo sync in `ConversationService`, all through the new
  `TurnOrigin.ofConversation(storedOrigin, userId)` — the conversation's stored taint, the taint bound on the thread
  (a conversation start runs before its origin is stored) or an email user id. `RetroEngine.harvest` stamps the
  discussion's origin. MCP writes stamp `TurnOrigin.current()` (the request's taint header).
- **A REST write cannot launder the taint.** The origin is provenance, so the REST body does not decide it
  (`UserMemoryWriteRules.originOfWrite`): a request that carries the taint stores it; an administrator's write stores
  the body's origin (an echo of `"origin": "email"` keeps the taint, a body without it clears it); anyone else's
  `PUT …/memories` or flat property merge keeps the taint of the entry it replaces and stores no origin for a new
  one, so an ordinary user can neither set nor clear it by writing over the value. An `origin` longer than the 32
  characters the PostgreSQL column holds is refused in `UserMemoryWriteRules.validate`, so both stores take the same
  values.
- **Consolidation does not mix them.** Dream holds tainted entries back from summarization and from contradiction
  resolution, and `LessonConsolidationService` leaves tainted lessons out of the run (prompt and snapshot): in the
  prompt a tainted text could steer the merge of two untainted ones, which would then be stored untainted, and a
  summary tainted by one entry would hide every untainted fact merged into it. As a backstop a consolidated entry or
  merge is still stamped tainted when any source is (`UserMemoryEntry.originOf`).
- **Reads leave tainted entries out for an untainted reader, in the query.** `getVisibleEntries` and
  `getVisibleEntriesForVerifyingReader` now mean the untainted view (MongoDB `origin: null`, PostgreSQL
  `AND origin IS NULL`, before the limit); new overloads with `includeTainted` serve a tainted reader, and their
  default on a store that cannot filter is the untainted view. `Conversation.loadUserProperties` and the tool's
  recall take the reader's taint; the tool's search and forget hide a tainted entry from an untainted conversation.
  Team lessons reach member conversations through the same recall; `LessonService.sharedDigest` (other teams'
  lessons quoted into a RETRO) and the team scorecard tool use the untainted view. Admin reads (`getAllEntries`,
  search, key and category reads, GDPR export and erasure, the lesson REST views) see everything. `RetroEngine`'s
  FIFO eviction counts tainted lessons, so they are evicted like the others.
- **A tainted entry never supersedes an untainted one** (`UserMemoryContradictions.reachesEveryReaderOf`): the
  untainted reader could then see neither.

### Design decisions

- Entries stored before the field are untainted; there is no backfill.
- A tainted write to an existing key hides the key from untainted conversations until an untainted conversation or
  an administrator writes it again, which clears the taint. An ordinary user's REST write keeps it; deleting the
  entry and writing it anew stores it untainted.
- REST `GET …/visible` and the MCP `get_visible_memories` keep the five-argument read: they answer what an untainted
  conversation is shown.
- The make-up write of an owed longTerm property reads every stored entry of the user to decide whether a newer value
  stands; that is bookkeeping and is not filtered by origin. Its write (`upsertIfUnchanged`) is stamped like the plain
  upsert, and goes through `insertIfAbsent` / `replaceIfUnchanged`, which write the origin in both stores.

### Tests

- Approval attribution: `ApprovedCallScopeTest.anAutomatedApprovalRestrictsButGrantsNothing`,
  `ToolExecutionServiceEscalationGuardTest.automatedApprovalDoesNotUnlockAConfigurationTool` (refused on
  `system:timeout`, runs on a person's approval) and
  `AgentOrchestratorResumeToolLoopTest.automatedApprovalGrantsNothing` / `personApprovalGrants` (the resumer binds
  the decider).
- Origin taint: `UserMemoryEntryOriginTest`, `MongoUserMemoryStoreOriginTest`, `PostgresUserMemoryStoreOriginTest`,
  `ConversationMemoryOriginTest`, `UserMemoryToolOriginTest`, `RestUserMemoryStoreOriginTest` (including
  `ordinaryUserCannotClearTheTaint`, `ordinaryUserCannotSetTheTaint`, `ordinaryUserMergeKeepsTaints`,
  `overLongOriginRefused`), `DatastoreParityTest.userMemoryOriginRoundTripAndRecall` (MongoDB and PostgreSQL);
  `RetroEngineTest.harvest_stampsTheDiscussionsOrigin` / `harvest_evictionCountsTaintedLessons`,
  `LessonServiceTest.taintedLessonsStayOutOfTheRetroDigest`,
  `LessonConsolidationServiceTest.aTaintedLessonNeverReachesTheModelNorAMerge`,
  `DreamServiceContradictionResolutionTest.taintedEntriesAreNotConsolidated` / `taintedEntriesAreNotWeighed`,
  `UserMemoryContradictionsTest.taintedNeverSupersedesUntainted`.
