## fix(rag): a knowledge base knows which vector space it holds; re-embed; hidden text; safe errors (2026-11-18)

**Repo:** EDDI (`fix/rag-vector-space-fingerprint`)

Findings H1, H4, H5, H6 of the November 2026 code review (live: RG1, RG2, RG3 and the chunk/DDL points of H5).

### What changed and why

**The embedding space is recorded and enforced (H1, H5, RG2).** Changing the embedding model on an external
store (pgvector, MongoDB Atlas, Elasticsearch, Qdrant, Chroma) used to keep the old vectors silently: files
reported "unchanged", old and new vectors mixed, and a change of vector size surfaced as a 502 carrying the
raw `PSQLException` and the failing `INSERT`. Now:

- `VectorSpace` (provider, model or Azure deployment, Gemini `taskType`, vector size) is recorded in EDDI's own
  database, next to the ingestion state, for every store type. The **model** is recorded per store location and chunk
  tag, i.e. per knowledge base (retrieval and deletion are filtered by the tag, so two knowledge bases on one table can
  hold different models); the **vector size** per location, and for pgvector it is checked against the table's real
  column. A pgvector-only metadata table was rejected: no other store has an equivalent place and a record kept two
  ways must be kept in step. `VectorSpaceGuard` refuses search, `/ingest` and source runs when the configured space
  differs, with a message naming both spaces and the way out (`409`, `code: VECTOR_SPACE_MISMATCH`; at retrieval the
  agent gets no context from that knowledge base and the `rag:trace:*` entry says why).
- A knowledge base with no record (created by an older version) adopts the configured space on first use, under its
  own key, and logs it once. It cannot be verified, so one whose model was changed before the upgrade stays as wrong as
  it was; it keeps working.
- The vector size is measured: the first embedding of an ingestion is checked against the table's real column
  (pgvector) or the recorded size before anything is written; a query's embedding is checked too. A run now **stops**
  at the first rejected credential, unknown model, space mismatch or store (`SQLException`) failure instead of calling
  the provider once per remaining document (H5).
- `GET /ragstore/rags/{id}/vector-space` shows the recorded and the configured space.
  `POST /ragstore/rags/{id}/reembed` checks first (one embedding call; the store must take the new size),
  claims every source, marks the knowledge base "rebuilding" for every node, removes its vectors (a pgvector
  table that changes size is dropped whole, atomically), records the new space and starts a run of every enabled
  source (follow them in each source's run history). Text sent through `POST /ingest` is not kept by EDDI and
  cannot be rebuilt; the answer lists it under `notReEmbedded`. The full contract is the table in
  [`rag.md`](../rag.md#changing-the-embedding-model).
- `PUT /ragstore/rags/{id}` still saves a changed model but answers `200` with
  `{"warnings": [...], "code": "EMBEDDING_SPACE_CHANGED"}` when the store location stays. The `docs/rag.md`
  passage that promised automatic re-embedding on a model change is corrected (it was true for in-memory stores
  and ingestion sources only).

**No driver text or SQL to the caller (RG2).** Search, evaluate, the `/ingest` status and the source run history
map failures to fixed sentences (`RagFailures`): rejected credentials, unknown model, rate limit, store error, or
the generic "see the server log". Messages EDDI wrote for the operator (a refused space, a full in-memory store, a
rejected parameter) pass through. The whole exception stays in the log.

**Store settings are validated when saved (RG3).** `RagConfiguration.validate()` now refuses an unknown
`storeType`, a pgvector/Qdrant `host` that carries a port, path or list, a port or pgvector `dimension` that is
not a number in range, an Elasticsearch/Chroma URL or an embedding `baseUrl`/`endpoint` that is not `http(s)`, a
blank `name`, `maxResults` below 1 and a `minScore` outside 0-1. `${...}` references are judged when they resolve.
Reads never run this, so a stored configuration still loads.

**Hidden text is no longer ingested from uploads (H4, RG1).** New `settings.visibleTextOnly` on an ingestion
source. Default `true` for an upload, `false` for a crawl. It leaves out Word runs marked hidden (`w:vanish`) or
set at one point, hidden and very hidden Excel sheets, hidden rows and columns, hidden PowerPoint slides and
shapes, and, for uploaded HTML, elements the markup hides outright (`hidden`, `display:none`, zero opacity,
off-screen). The crawler keeps hiding-until-script content (accordions, tabs) on purpose, which is why the
HTML `display:none` text got through in the live test. Not covered: white-on-white Word text, character
styles that carry `vanish`, and PDF invisible text (also the text layer of every OCR'd scan).

**Small fixes (H5).** A read of a pgvector knowledge base whose table does not exist yet runs no `CREATE TABLE` /
`CREATE EXTENSION` / index DDL: it reads as empty, and the first ingestion creates the table. A cold read of an
existing table whose store is not cached yet (after a restart, say) still builds the store the way a write does,
which issues `IF NOT EXISTS` DDL, so a read-only database role is not enough for it.
`GET .../chunks` returns `"truncated": true` when the document has more chunks than were returned.

**Dead code (H6).** `SourceFilters` and `SourcePartitions` (referenced only by their own test and one docs
paragraph) are deleted. `PdfStreamBudget` and the `SourceConnector` abstraction are untouched.

### Behaviour changes an upgrader will notice

- A knowledge base on an external store that is saved with another embedding model refuses search and ingest until
  `POST /ragstore/rags/{id}/reembed`; retrieval from it returns no context meanwhile. A knowledge base from before
  this release adopts its configured space on first use.
- Hidden text in an **uploaded** file is no longer extracted (set `visibleTextOnly: false` on the source to keep
  it). Documents already embedded are untouched until the file changes or the knowledge base is re-embedded.
- Error text from RAG endpoints and the ingestion status is fixed sentences; clients that matched on a driver or
  provider message must match on `code`/the sentence.
- Saving a knowledge base with an unknown `storeType`, a host with a port, a non-http(s) store URL or an
  out-of-range `minScore`/`maxResults` is now a `400`.

### What is left

Not done here: the Manager's RAG editor does not show the mismatch state, the re-embed action or the save-time
warning yet (the contract table in `rag.md` is what it should read); RG4 (a pgvector `table` that names
one of EDDI's own tables), RG5 (an `/ingest` of the same name appends unless `replace=true`: by design), RG6 (a
refused web start page reports `FAILED` with no reason in the run record), the retrieval turn deadline and the
in-memory default store losing `/ingest` documents on restart (documented).

**Files:** [`VectorSpace.java`](../../src/main/java/ai/labs/eddi/configs/rag/model/VectorSpace.java),
[`VectorSpaceGuard.java`](../../src/main/java/ai/labs/eddi/modules/rag/VectorSpaceGuard.java),
[`KnowledgeBaseReembedService.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/KnowledgeBaseReembedService.java),
[`RagFailures.java`](../../src/main/java/ai/labs/eddi/modules/rag/RagFailures.java),
[`StoreParameterChecks.java`](../../src/main/java/ai/labs/eddi/configs/rag/model/StoreParameterChecks.java),
[`EmbeddingStoreFactory.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/EmbeddingStoreFactory.java),
[`RestRagIngestion.java`](../../src/main/java/ai/labs/eddi/configs/rag/rest/RestRagIngestion.java),
[`rag.md`](../rag.md)

### Review round (same branch)

An independent review found the single-knowledge-base case sound and these gaps; all fixed:

- **Keying (M1, M2, S2).** The model identity is recorded per store location **and chunk tag** (per knowledge base),
  the vector size per location — for pgvector verified against the table's real column (`atttypmod`). Two knowledge bases
  on one table can hold different models of the same size without refusing each other, adoption is per knowledge base, and
  one knowledge base's re-embed no longer resets another's record. `reembed` refuses (409) when another knowledge base
  keeps the same chunks in the same store (`SHARED_CHUNKS`, 6.5.0 name layout) or when a shared pgvector table would have to
  change its column size (`SHARED_TABLE_SIZE`); a store failure ends a run early (`SQLException`).
- **Crash safety (M3).** `reembed` forgets every source's content hashes before it deletes anything, so after a crash at any
  later point no source is left empty with state "unchanged". A crash before the new space is recorded leaves the "rebuilding"
  mark (third round, below) set, and it refuses source runs too: the recovery is then to run `reembed` again, which refills
  every source. After the new space is recorded, the next source runs refill.
- **Older configs (M4).** Imports, syncs and upgrades are lenient: retrieval settings out of range are clamped, the rest
  (unknown `storeType`, host with a port, blank name …) is kept and logged at WARN; only an interactive save refuses. The check
  now also runs for an archive's knowledge base that has no sources.
- **S1/S3/S4/S5/S6/S7/S8/N3.** Real pgvector column size; `eddi_rag_vector_space_refused_total{reason}` plus a once-a-minute
  WARN without stack trace; the empty-table drop runs in one transaction under `LOCK TABLE … ACCESS EXCLUSIVE NOWAIT`, a table
  that is not an EDDI pgvector table is never touched, a search on a node whose cache points at a dropped table reads it as
  empty, a direct `/ingest` is refused while its knowledge base is re-embedded (cluster-wide since the third round); no input-echo, URL-credential or driver text to
  clients; `reembed` refuses a version that is not the latest; nothing is adopted or reset while a variable is unresolved;
  hidden-content extraction keeps autofilter/grouped Excel rows, handles `specVanish`/`webHidden`, no longer lets a hidden
  connector swallow the next PowerPoint shape, and says "only hidden sheets" for a workbook that has nothing else; a refused
  ingest no longer builds the store first.
- **Tests.** `PgVectorVectorSpaceIT` (Testcontainers pgvector; needs Docker, run by CI) and unit tests for each item.

### Second review round (same branch)

- **Older configs through upgrade and sync (was only import).** `RestRagStore.updateOlderConfig` is the one update that an
  upgrade, a sync (which runs through the import service) and an import all use; the interactive 400s stay for REST/MCP/
  Manager saves. The clamp WARN is written once per configuration.
- **No table scan on the hot path.** The vector-space check reads only the table's column size from the catalogue, remembered
  per store (a minute, or until the store is rebuilt or its table dropped); the "other rows" probe runs inside `reembed` only.
  An absent size record is remembered too.
- **`reembed` never empties what cannot refill.** One embedding call with the new settings comes first: it proves credentials and
  model, and measures the new size. A size that does not fit is refused up front for every store type (pgvector: declared
  `dimension`, shared table; other stores: a collection that keeps another size, shared or alone, with what to do). A foreign
  pgvector table is refused before any source's hashes are wiped. The result reports `tableRecreated` and `warnings`
  (a busy table keeps its old size).
- **Drop semantics.** Only SQLState `55P03` is "busy"; `42P01` is success; anything else is a failure naming the likely cause.
- **Sharers compared as resolved**, `${vars:...}` included; an unresolvable variable, an unreadable knowledge base or an incomplete
  scan answers `503 KNOWLEDGE_BASE_SCAN_INCOMPLETE` (own code and sentence) instead of "could not be emptied". Aliases that cannot
  be seen (`localhost` vs `127.0.0.1`, DNS aliases) are documented.
- **`visibleTextOnly`**: a hidden Excel row is kept only inside an `autoFilter` range or when grouped; `StoreParameterChecks.EDDI_TABLES`
  now holds all the tables EDDI creates and a test derives the list from the `CREATE TABLE IF NOT EXISTS` statements.

### Third review round (same branch) — `reembed` deletes vectors, so every exit was walked

- **A durable, cluster-wide "rebuilding" mark.** `reembed` writes it into the knowledge base's model record before it forgets a
  hash or removes a vector (`VectorSpaceGuard.markRebuilding`); search, `/ingest` and source runs are refused while it is set, on
  every node, and `GET …/vector-space` shows `rebuilding: true`. Recording the new space replaces it; a refusal before anything was
  removed takes it back. A re-embed that fails or dies part-way **leaves it**, so the knowledge base is refused with the advice to
  re-embed again instead of answering from half its vectors (before, a failure after a partial delete left it searchable and the
  old record in force). The per-instance maintenance mark stays as a fast path. The failure is `503 REEMBED_INCOMPLETE`; a failure
  before anything was removed is `503 REEMBED_NOT_STARTED` (was one `503` saying "could not be emptied" for both).
- **Writes never use the record cache.** A source run reads the record from the database once at its start, `POST /ingest` before
  the store is built and again just before writing (`requireCompatibleForWrite`): a node with a 30-second-old record could
  otherwise write vectors of the old model into a knowledge base another node had just re-embedded. Searches keep the cache.
- **A pgvector table that changes size is dropped whole, or not at all.** It used to be emptied row by row first and then dropped
  only if not busy (`NOWAIT`), so a search in flight left an empty knowledge base whose new vectors the old column refused (the
  answer only carried a warning). Now `EmbeddingStoreFactory.dropKnowledgeBaseTable` drops it in one transaction under an exclusive
  lock (waiting up to 5 s), only while every row carries the knowledge base's tag; busy is `409 TABLE_BUSY` and a table that became
  shared is `409 SHARED_TABLE_SIZE`, both with **nothing removed**. A same-size re-embed deletes by tag as before. `warnings` in the
  `202` is now always empty.
- **Collections of another size are found before deleting.** Most Qdrant/Chroma/Elasticsearch/Atlas locations have no recorded
  size (nothing records one for vectors from before sizes were tracked), which let a re-embed to a model of another size delete
  everything and then fail every insert. `reembed` now searches the collection once with the probe vector; a rejection is `409
  STORE_PROBE_FAILED` with nothing touched.
- **No input echoed through a short `IllegalArgumentException`.** `RagFailures.clientMessage` also withholds enum and UUID parse
  texts and file paths.
- **Lenient older-config writes, proven by behaviour.** The source-text guard test is replaced by tests that drive the upgrade's real
  dispatch and the import's merge update against a store whose interactive update refuses (`UpgradeExecutorTest.ragUpdateIsLenient`,
  `RestImportServiceLegacyRagTest.mergeUpdateIsLenient`). Create paths of import and upgrade write directly to the store and never
  validated; duplicate does not validate either.
- **The Testcontainers ITs.** `PgVectorScaleLayoutIT` created its tables with a read, which no longer creates anything — it uses the
  write path now (it would have failed in CI). `PgVectorVectorSpaceIT` covers the whole-table drop (own rows, shared, busy past the
  lock timeout).
- **Tests.** `KnowledgeBaseReembedRecoveryTest` plays each failure through against the in-memory ingestion state store and the real
  guard, with a second guard standing for another node.

**Behaviour changes in this round:** `reembed` answers `409 TABLE_BUSY` or `409 STORE_PROBE_FAILED` where it used to delete and
warn or delete and fail later; a knowledge base whose re-embed failed part-way is refused until it is re-embedded again; `503`
answers of `reembed` carry a `code`.

**Review round (merge with `main` and the CodeRabbit threads):**

- **Vector-space guard.** A writer is refused with a retryable error when the model or size record cannot be read (a search is still
  let through); a recorded model that conflicts is refused before the size is read; an adoption re-reads the record from the store
  and does not replace a rebuild mark or a record another node wrote meanwhile (the state store has no compare-and-set, so a
  millisecond window remains); a write that records the size reads it fresh; `reset` clears the size before it publishes the model;
  a retry of an interrupted re-embed that is refused puts its rebuild mark back.
- **Re-embed.** A collection recreated at the new size is accepted although a stale size is recorded (the probe decides); a claim
  that throws releases the claims already taken.
- **pgvector.** The layout check requires exactly the four EDDI columns, and is repeated under the table lock before a drop. Location
  keys treat `5432` and `05432` as one port.
- **Hidden text.** Padded XML booleans (`hidden=" true "`), `show="false"`, and run properties kept in a Word revision history
  (`w:rPrChange`) are judged correctly; inline `visibility:hidden` is honoured in `VISIBLE` mode; the upload probe follows the
  source's `visibleTextOnly`.
- **Save-time checks.** A store host is judged by the factory's own patterns, and a blank host is refused at save.

**CI round (semantic conflicts with what `main` merged meanwhile):**

- **Lease loss is said, not masked.** The document lease from #1455 refuses a replacement whose lease expired before it stored or
  cleaned up, with a sentence EDDI wrote ("This instance lost the lease on document …. Retry the ingestion."). The safe-errors rule
  of this branch turned that `IllegalStateException` into the generic "embedding model or vector store failed"; `requireHeld` now
  throws an `OperatorFailureException`, which `RagFailures` passes through. A store exception thrown during a replacement still
  reaches the status as the generic sentence, and `RagIngestionServiceClusterTest` asserts that now instead of the driver's text.
- **`EDDI_TABLES`** lists `attachment_grants` and `attachment_grants_backfill`, the tables the attachment-grant migration creates.

**Second CodeRabbit round (2026-11-26):**

- **Tests.** `PgVectorScaleLayoutIT` creates its tables through `getOrCreateForIngestion`; the read lookup no longer creates a
  missing table, so three of its tests failed.
- **Save-time checks.** A store URL given but blank (`baseUrl: ""` for Chroma, `serverUrl` for Elasticsearch) is refused at save;
  the factory kept the empty value instead of its default. An omitted key or a `${…}` reference is still accepted.
- **Hidden text.** A `visibility` other than `visible`, `initial`, `hidden` or `collapse` (`inherit`, `unset`, `revert`, an
  invalid value) keeps a hidden parent's state. In a workbook, a cell without a reference is
  checked against the column it is placed in, a row without a row number takes the one after the previous row (so a hidden one is
  dropped), and a sheet that reaches the row limit is still read to its `autoFilter`, so the filter's hidden rows are kept.
- **Docs.** `docs/rag.md` states the window a direct `POST /ingest` still has against a re-embed on another node, and a recovery for a
  store that cannot delete by metadata (move the knowledge base to a new collection).

Left open from this round, as separate changes: a direct ingest is fenced against a concurrent re-embed only by reads, not a
lease, so a re-embed that takes its claim after the ingest's last read and starts removing before its write lands is not seen
(narrowed in the merge-gate round below); a pgvector tagged delete and the
layout check are not done under one lock; the layout check matches column names and the `embedding` type, not every column type
and key; an Atlas location key includes the connection string's credentials; legacy pgvector knowledge bases on one default table
are guarded per chunk tag although legacy retrieval does not filter by it; a re-embed re-resolves `${vars:…}` at each step; a cache
publication can briefly replace a newer rebuild mark on the same node. The inbound-mail dashboard panel's grouping is not part of
this branch.

**Merge-gate round (2026-11-29):**

- **One re-embed per knowledge base, on every node.** `KnowledgeBaseReembedService.reembed` claimed only per source, so two re-embeds
  of a knowledge base with no sources could overlap, and the first one's reset could clear the second one's "rebuilding" mark while
  it was still removing vectors. Every re-embed now takes the knowledge base's own claim first and holds it until it answers
  (`VectorSpaceGuard.claimReembed` / `releaseReembed`, in a `finally`). It is the state store's run slot under the key
  `vector-space:reembed:<id>`, the mechanism the source claims and file deletes use, so the unique index on a key's `RUNNING` row
  makes it exclusive on MongoDB and PostgreSQL alike. No store method was added. A second re-embed is refused with `409`
  `REEMBED_IN_PROGRESS`, not queued. The claim carries a 30-minute deadline (`REEMBED_CLAIM_LEASE`) and is reaped once that has
  passed, so a node that died holding it blocks re-embedding for at most that long. There is no heartbeat, so a re-embed that
  outlives its lease can be taken over. Before it resets or restores the record it checks that the claim is still its own. If not,
  it leaves the mark to the new holder and answers `503` `REEMBED_INCOMPLETE`, and its late release is fenced on its claim id, so
  the new holder keeps its claim. Each re-embed leaves one closed `MAINTENANCE` row under that key, as a file delete does.
- **The node-local maintenance flag is counted.** `beginMaintenance` / `endMaintenance` keep a count per knowledge base, so the
  first of two overlapping re-embeds on a node no longer clears the flag the other relies on.
- **A direct ingest reads the claim.** `RagIngestionService` calls `VectorSpaceGuard.requireNoReembedInFlight` next to both of its
  fresh record reads, the second right before `addAll`. While a re-embed holds the claim on any node the ingest is refused
  (`VECTOR_SPACE_MISMATCH`), and so is an ingest whose claim read fails. A claim older than its lease is ignored. Because the claim
  is taken before the probe, the sharer scan and the mark, a re-embed that has started but not yet marked is seen too. Source runs
  do not read it: they hold their source's claim, and the runs a re-embed starts at its end start while it still holds its own.
  The window that is left: a re-embed that takes its claim after the ingest's last read and begins removing before the ingest's
  single `addAll` lands. That needs a lease shared by every writer and held exclusively by a re-embed; `docs/rag.md` says so.
- **What the lease costs, and what it leaves.** A knowledge base whose re-embed died with its node cannot be re-embedded again for
  up to 30 minutes; before, the retry could start at once. Without a heartbeat, a re-embed that outlives its lease can still lose
  the claim between its holder check and the record write.
- **Refusals name only knowledge bases the caller may view.** `RestRagIngestion.reembed` filters a `ReembedRefusedException`'s
  `knowledgeBases` through `ResourceAccessGuard.hasAccess(id, VIEW)`. This covers `SHARED_CHUNKS` and the non-pgvector
  `SHARED_TABLE_SIZE`. The `SHARED_CHUNKS` message no longer lists ids.
- **Platform Operator.** No change: `POST …/reembed` stays off the allow-list, and the new code is a refusal of that call.
- **Tests.** `KnowledgeBaseReembedClaimTest` runs against the in-memory state store and real guards, one per node. It covers a
  concurrent re-embed refused from another node, the claim released after success, after a part-way failure, after a refusal and
  after a busy source, an expired claim taken over and a live one not, a taken-over holder leaving the new holder's claim and mark
  alone, the counted maintenance flag, and the direct-ingest claim read. `IngestionStateStoreContract` gains the takeover property,
  which MongoDB and PostgreSQL run through Testcontainers. `RestRagIngestionInspectionTest` covers the VIEW filter for both codes,
  and `RagIngestionServiceTest` covers the write stopped by a claim taken while the document is embedded.

**Integration Tests round (2026-12-01):**

- **`PgVectorVectorSpaceIT.sizeChangeOnASharedTableIsRefused` got `REEMBED_IN_PROGRESS` instead of `SHARED_TABLE_SIZE`.** The
  cause was the test, not the order of the checks and not state left by another test (each test builds its own service and
  mocks). Since the claim above, `reembed` asks `VectorSpaceGuard.claimReembed` first, and this IT passed a bare
  `mock(VectorSpaceGuard.class)`, whose `Optional` answer is empty, which means another re-embed holds the knowledge base. The
  production order stays: the claim is what makes the size check meaningful, because it reads the table and the sharers while no
  other re-embed of the knowledge base can be changing them, so a concurrent re-embed must be refused before any of that is read.
  The IT now grants the claim, as `KnowledgeBaseReembedServiceTest` does, and checks it is released after the refusal.
- **`ownTableIsDroppedWhole` reads the column size before the drop**, so its `null` after the drop proves the drop forgot the
  cached size rather than that it was never cached (CodeRabbit nitpick on 8fbbbef).
- **`attachment_chunks` is one of EDDI's own tables.** `main` added it (`PgChunksBlobBackend`, the PostgreSQL attachment blob
  store). After `main` was merged in, `StoreParameterChecksTablesTest.everyCreatedTableIsListed` found it missing from
  `StoreParameterChecks.EDDI_TABLES`, so a knowledge base could have named it as its pgvector table. It is now listed, and such a
  knowledge base is refused at save.

**Merge of `main` (2026-12-02):**

- **The error policy of this PR supersedes `main`'s `KnowledgeBaseFailureRedactor` for clients.** `main` (#1397) returned the
  provider's text, redacted, from the inspection, search, chunk and evaluation endpoints and stored it as the ingestion status.
  Here those answer with a fixed `RagFailures` sentence instead, so no provider or driver text reaches a client at all. The
  redactor stays for the server log only: `RestRagIngestion.logFailure` and `RagIngestionService` log its `logText()` (the
  redacted cause chain, or only its classes for a knowledge base with a short credential), never the exception object. Its
  `text()` and `redact(...)` have no production caller any more. `RagIngestionServiceTest`'s rotation cases now expect the
  fixed status and still check the secret is absent from status and log. [`secrets-vault.md`](../secrets-vault.md) no longer
  promises redacted provider text to a caller.
- **Kept from `main`:** credential capture (`SecretCapture`, `ResolvedCredentials` pinned in `KnowledgeBaseInspector.search`
  and collected in `RagIngestionService`), `StoreParameters.requireCredentialsOnly` on every store build, the PR's
  `pgVectorTarget` included, and `StoreParameters.findMisplacedVaultReference` in `RagConfiguration.validate`, which runs for
  lenient writes (imports, upgrades) as well, like the embedding rule. The pgvector store's `TableMissingTolerantStore` wrapper
  is what the captured credentials are recorded against.

- **No exception object in a RAG failure log line.** Every log call in the PR's RAG paths that can receive an embedding-model or vector-store exception now logs `KnowledgeBaseFailureRedactor.logText(...)` (the cause chain redacted of the knowledge base's secrets) instead of the exception: `RestRagIngestion` (document-owner check, document delete, source schedule read, vector-space read, both re-embed failures), `KnowledgeBaseReembedService` (source run start, rebuild-mark restore, embedding probe, both store probes), `VectorSpaceGuard` (pgvector column size) and `RagContextProvider` (retrieval failure). Calls whose exception can only come from EDDI's own state or config store keep their stack trace. `KnowledgeBaseReembedServiceTest.aFailingProbeLogsNoSecret` checks a vaulted key echoed by the provider never reaches the log.

**CodeRabbit round on `2f39095` (2026-12-03):**

- **Re-embed fenced on its claim at every destructive step.** The claim has no heartbeat, so a re-embed that stalled past
  its 30-minute lease could delete a successor's freshly built vectors. `KnowledgeBaseReembedService` now checks
  `holdsReembed` before it marks the record, before it removes the vectors, before it resets, and before each source purge
  and run; for a pgvector table it drops, `EmbeddingStoreFactory.dropKnowledgeBaseTable(…, stillEntitled)` asks once more
  under the exclusive lock right before `DROP` (new outcome `NOT_ENTITLED`, nothing removed; `PgVectorVectorSpaceIT`). A re-embed that finds the
  claim gone *after* its removal re-marks the knowledge base as rebuilding, so it is refused until re-embedded rather than
  answered from what is left. Residual (documented in [`rag.md`](../rag.md)): a stall between a check and the store call
  right after it; a vector store cannot check a fencing token.
- **Direct `/ingest` verified after the write.** The same two reads (record, re-embed claim) run again once `addAll` is in;
  a write a re-embed's removal missed meets its mark, claim or reset record, and the ingest removes its own chunks by
  ingestion id and fails. Residual: a store that cannot delete by metadata (logged at `ERROR`).
- **Delete-then-cleanup no longer reads as "nothing removed".** `removeKnowledgeBaseVectors` deletes the chunks before
  dropping an empty pgvector table; a layout change found at that point threw `IllegalArgumentException`, which the
  re-embed took for "untouched" and restored the record over deleted vectors. It is now an `IllegalStateException`
  (incomplete, mark kept).
- **An omitted embedding model is the provider's default.** `VectorSpace` fills in the builder's default (one table,
  `EmbeddingParameters.defaultModel`, which `EmbeddingModelFactory` now reads too; Azure's default `deploymentName`), also on
  decode, so a record written with the model omitted and an edit that writes the default out compare as one model.
- **Every write overload of the pgvector wrapper evicts on a missing table**, not only the three-list `addAll`: ingestion
  writes through the two-list one, whose delegate default bypassed the wrapper.
- **`visibleTextOnly` changes re-extract unchanged content.** `IngestionPipeline` records the effective policy per source
  (`extraction-policy:<source key>`) and re-embeds everything on a difference; no record counts as the old behaviour
  (`visibleTextOnly=false`), so uploads indexed before their default was on are re-extracted once and crawls are not.
- **Excel table filters.** A table keeps its `autoFilter` in its own part; `ExcelTextExtractor` now reads the sheet's table
  relationships, so rows a table filter hides are kept and hand-hidden rows outside every filter are still dropped.
- **`!important` in inline styles.** `HiddenContentFilter.declarations` lets an important declaration beat a later normal one,
  as the cascade does, so `visibility:visible!important;visibility:hidden` is not removed.
- **A search no longer records a model** for a knowledge base with none recorded; a writer does, and so does a search or chunk
  listing that returned chunks (`VectorSpaceGuard.adoptAfterRetrieval`), which keeps legacy, search-only knowledge bases protected.
- **Smaller ones:** the status endpoint reports a configured size that differs from the location's recorded size before the
  knowledge base has a model record; a blank Ollama `baseUrl` means the default server, as for every other provider;
  `StoreParameterChecksTablesTest` matches `CREATE TABLE` across line breaks and without `IF NOT EXISTS`; `rag.md` now says the
  name layout is not filtered at retrieval, that a probe accepts a recreated collection, that a bare pgvector table name is
  compared as `public` (schema-qualify under another `search_path`), and what a configuration save during a re-embed does.

**CodeRabbit round on `031aaf7` (2026-12-03):**

- **A failed first ingestion no longer pins its model.** Writers check with
  `VectorSpaceGuard.requireCompatibleBeforeEmbedding` (fresh, records nothing) before embedding, and record the
  model with `requireCompatibleForWrite` only once an embedding came back, so a provider error or a wrong model
  name leaves an empty knowledge base free to take the corrected model.
- **The vector size comes from the provider's own parameter:** `outputDimensionality` for Gemini, `dimensions`
  for OpenAI, Azure OpenAI and Bedrock, none for the others (measured on the first embedding).
- **An invalid inline-style value claims no `!important` priority** (`color:bogus!important;color:transparent`
  is transparent); invalid `visibility`/`display` values are dropped as a browser drops them.
- **A source whose purge fails gets its maintenance claim finished by id**, so its runs are not blocked until
  the claim goes stale; also when the re-embed lost its own claim.
- **The re-embed scans for sharers again right before it marks the record.**
- **Smaller ones:** `ReservedPrincipalsTest` classifies `extraction-policy:`; `PgVectorVectorSpaceIT` seeds the
  records through the write path; a store's own `UnsupportedOperationException` text is replaced by a fixed
  sentence (`RagFailures.UNSUPPORTED`); the save-time refusal of EDDI's table names applies only to EDDI's
  database (`database` omitted, `eddi`, or a reference); an update resolves `${vars:…}` before comparing
  embedding spaces; Excel table metadata has a budget of its own and is read only for `visibleTextOnly`;
  `w:specVanish` alone hides nothing; a global-variable change forgets remembered pgvector column sizes; a
  filtered delete that fails on an undefined relation is a no-op only when the table itself is gone; the
  pgvector layout check compares the vector type by OID; the status endpoint compares the configured size with
  a pgvector table's real column; `rag.md` states the re-extraction of uploads and lists the known limits of a
  re-embed (late removal, source-claim purge, interruption before the runs, a write whose failure was not one,
  the window after the second sharer scan).

**CodeRabbit round on `afef858` (2026-12-04):**

- **Excel table metadata after the pages is still read.** `OpenXmlPackage` keeps walking the archive for
  metadata past the page ceiling (same byte budget), so a table filter stored after the sheets still keeps
  its rows. When there are more metadata parts than are read, it says so (`metadataSkipped`), and a sheet
  that would drop a hidden row on that incomplete knowledge refuses the workbook (it names
  `visibleTextOnly: false` as the way to read it) instead of guessing.
- `gdpr_erased_subjects` (added on `main`) is on `StoreParameterChecks.EDDI_TABLES`.
- `rag.md`: a re-embed whose process dies gets no answer at all, and what to do after an ambiguous outcome;
  the re-extraction after enabling `visibleTextOnly` removes hidden text only as runs process documents, and
  only what the filters recognise; hand-hidden Excel rows count toward the row limit.

**CodeRabbit round on `4d63892` (2026-12-05):**

- **A pgvector document index's first job creates its table.** `getOrCreateKeepingDocuments` took the read
  lookup for an external store, which hands back the empty stand-in for a table that does not exist yet, so
  `addAll` failed on every retry. It takes the write lookup now. Test:
  `EmbeddingStoreFactoryRemovalTest.documentIndexWriteUsesTheWriteLookup`.
- **The recorded model is the model that made the vectors.** `EmbeddingModelFactory.spaceOf(model)` returns
  the space a model's `${vars:...}` resolved to when it was built. The write checks of `POST /ingest` and of
  a source run, and the adoption after a search (`RagContextProvider`, `KnowledgeBaseInspector`), judge and
  record that space, not the configuration resolved again at check time: a variable changed while a
  document was being embedded is no longer recorded over the old model's vectors. Tests:
  `VectorSpaceGuardTest.aWriterRecordsTheSpaceItsModelWasBuiltIn`, `adoptionAfterRetrievalRecordsTheSearchModel`,
  `EmbeddingModelFactoryTest.aModelKeepsTheSpaceItWasBuiltIn`.
- **A wrong vector size no longer pins the model.** Both writers check the first embedding's size (recording
  nothing) before the model is recorded, so a refused first ingestion leaves an empty knowledge base free to
  take a corrected model and size. Test: `IngestionPipelineVectorSpaceTest.aRefusedSizeRecordsNoModel`.
- **The sharer scan reads each knowledge base's current version**, not the one its descriptor names (an
  update stores the version before the descriptor follows), and counts one whose current version cannot be
  told as unreadable. Tests: `KnowledgeBaseStorageGuardSharersTest.theCurrentVersionIsCompared`,
  `anUnknownCurrentVersionMakesTheScanIncomplete`.
- **Atlas collections keep their case in the vector-space location** (`Facts` and `facts` are two MongoDB
  collections). The collision check still folds case. Test: `KnowledgeBaseStorageTest.atlasCollectionCaseIsKept`.
- **Excel: a table part is read once per workbook** however many relationships name it, and counts once.
  Test: `HiddenContentExtractionTest.aTableNamedManyTimesIsReadOnce`.
- **Under `visibleTextOnly`, a document that now converts to nothing loses its earlier chunks in the same
  run** (all of it hidden), instead of after `tombstoneAfterMissedRuns` complete runs, and is tombstoned.
  Without the setting an empty conversion (an error page) keeps the grace period. Tests:
  `VisibleTextOnlySettingTest.aPageThatBecomesBlankLosesItsChunks`, `withoutTheSettingAnEmptyPageKeepsItsChunks`.
- **A blanked document's row stops vouching for its vectors before they are removed.** The withdrawal
  under `visibleTextOnly` now clears the row's hash and validators (`IIngestionStateStore.recordContentVersion`,
  new, fenced on the run, on MongoDB, PostgreSQL and the test store) before it removes the chunks. A removal
  that succeeded followed by a tombstone write that failed used to leave a live row with the old hash, so the
  same text coming back was reported unchanged (or earned a 304) and never embedded again. On a store that
  cannot delete, the row is put back, so returning text is not embedded beside the chunks that stayed. The
  withdrawal also counts in the run's `documentsTombstoned`, which reported zero. Tests:
  `VisibleTextOnlySettingTest.aFailedTombstoneWriteDoesNotHideReturningText`, `aFailedRemovalIsRetried`,
  `anUnsupportedRemovalKeepsTheHash`, `IngestionStateStoreContract.contentVersionIsReplacedAndFenced`.
- **`VectorSpace.ofResolved` checks only the parameters the space is read from**: the model key in use, the
  deployment, the task type and the provider's own size parameter. A Gemini configuration with a leftover
  `dimensions=${vars:...}` that does not resolve no longer refuses status, search and ingestion. Test:
  `VectorSpaceTest.unresolvedReferenceOnlyInAParameterThatDecides`.
- Docs: `rag.md` says an uploaded file that converts to nothing is removed at once whatever `visibleTextOnly`
  is set to; only a crawled page keeps the grace period.
- Docs: the `REEMBED_INCOMPLETE` row says when the knowledge base may be unmarked; the known limits name the
  one that can leave old-model vectors; the H5 entry above limits "no DDL on a read" to an absent table.

```decision-log
| 2026-12-02 | A knowledge base's errors reach a client only as fixed `RagFailures` sentences; `KnowledgeBaseFailureRedactor` serves the server log line only | Redaction by value and by shape cannot know every secret a provider or driver echoes (SQL, hosts, short or rotated credentials) | Returning `main`'s redacted provider text to the caller |
```

## 🧹 chore(monitoring): Kubernetes dashboard copy regenerated after the main merge (2026-12-05)

Repo: EDDI, branch `fix/rag-vector-space-fingerprint`. The last `origin/main` merge renumbered the "Refused vector-space
checks by reason" panel from 469 to 477 in `docs/monitoring/eddi-full-metrics-dashboard.json` (`main` had taken 469 for
"Streaming transport (SSE)"), but left `k8s/overlays/monitoring/dashboards/eddi-full-metrics-dashboard-2.json` at 469, so
`Deployment Manifests` failed `scripts/sync-monitoring-assets.py --check`. The copy is regenerated with that script.
