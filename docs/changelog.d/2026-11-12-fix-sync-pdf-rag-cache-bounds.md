## 🔒 fix(security): bound sync and import concurrency, nonce replay cache, RAG envelope and tool-result cache (2026-11-12)

**Repo:** EDDI (`fix/sync-pdf-rag-cache-bounds`)

Five findings from a security review were checked end to end. Three were real and are fixed, one
was partly mitigated and is hardened, and one was already fully mitigated.

### What changed and why

- **Live sync: a total read budget.** Every document a sync reads stays in memory until the sync
  ends (`RemoteApiResourceSource.documentsByPath`), so the only bound on the heap one sync took was
  the per-response cap (16 MiB) times the request budget (10,000).
  `eddi.backup.sync.max-total-response-bytes` (default 256 MiB) now caps all responses together;
  past it the whole sync fails with `502`, through the same `RequestBudgetExceededException` path as
  the request budget, so a skipped document can never be read as one the source removed. ZIP import
  already had entry-count, per-entry and total-inflated caps plus a raw-size ceiling (`ZipArchive`),
  so nothing changed there.
- **Imports and syncs: a concurrency limit.** Any number could run at once.
  `BackupConcurrencyGate` (a semaphore, `eddi.backup.max-concurrent-operations`, default 4) is
  applied to every call into `RestImportService` by a new interceptor binding,
  `@BackupConcurrencyLimited`, on the class. That is a one-line change to `RestImportService`, kept
  away from the methods other open PRs edit. A request past the limit gets `429` with `Retry-After`
  and a message naming the property. A call made from inside an admitted one reuses its slot (a
  per-thread depth count), so the interface's delegating default methods neither deadlock nor get
  refused.
- **Cluster signing: the replay cache could forget a nonce that was still replayable.**
  `ClusterMessageSigner` kept nonces in a Caffeine cache with `maximumSize(200_000)` and a fixed
  two-hour TTL. Once that many signed messages had been seen, the cache evicted entries whose
  messages were still inside their window (events have a one-hour window), and the captured
  message was then accepted a second time. Each nonce is now kept exactly until its own message
  expires (`ts + window`, on the signer's clock), with no size eviction. A node already holding
  `eddi.cluster.signing.max-remembered-nonces` (default 500,000) unexpired nonces refuses the
  message (new rejection `NONCE_CAPACITY`, counted in `eddi.cluster.signing.rejected`) rather than
  forget one: it fails closed.
- **RAG context: the closing delimiter is now unforgeable.** Retrieved context was already wrapped
  (`ToolResultProvenance.markRetrieved`), and exact look-alikes of the delimiters in the body were
  rewritten. But the closing line was a fixed string, so a document could still spell it some
  other way the rewrite does not match (another space, a line break) and the model would read that
  as the end of the data. Each block now carries a fresh 12-hex-character random id in its header
  and its closing line, and the header says only that id closes it. The body rewrite also catches
  any `[retrieved context` opening now that the header carries an id. Only what the model sees
  changes: `rag:context:*` and what guardrails get stay unwrapped, and `markRagProvenance: false`
  still turns the envelope off. The tool-result envelope (`mark`) is unchanged. Text inlined from
  an attachment (`AttachmentForwarder`, added on `main` by #1491) uses the same envelope, so it gets
  the id too; `AttachmentForwarderTest` now checks for the one id-carrying closing line instead of
  the old fixed string.
- **Tool-result cache: bounded by size.** It was bounded at 10,000 entries of any size, and a
  web-scraper result can be 5 MB. `CacheFactory` now builds `tool-results` with a Caffeine weigher:
  `eddi.tools.cache.max-total-chars` (default 64 Mi characters, keys included), and every entry is
  charged at least that divided by 10,000, rounded up, so the old entry bound still holds for small
  results (rounded down, 10,001 of them fitted).
  `ToolCacheService` no longer caches a result over `eddi.tools.cache.max-entry-chars` (default
  262,144), and counts each one in `eddi.tool.cache.skipped.oversized`. Keys were already bounded:
  arguments over 2,048 characters are hashed.
- **PDF parsing: already bounded, nothing changed.** `PdfTextExtractor` (RAG ingestion) applies a
  page cap (500), a character cap, a per-page glyph allowance, a per-stream pre-scan, a decode
  budget and a 60-second deadline checked between content-stream operators.
  `AttachmentTextExtractor` (attachments, `PdfReaderTool`) applies the same budgets, plus
  `eddi.attachments.extraction.max-pages`, an operator cap and a deadline.

### Design decisions

- The concurrency limit fails fast with `429` instead of queueing, so a request worker is never
  parked behind the others. It applies per node.
- For the nonce cache, refusing beats evicting. A legitimate message refused under extreme load is
  visible in the metric. A replay that slips through is not.
- The weight floor (`max / 10,000`, rounded up) keeps the old entry count for small results, so the size bound
  is purely an added limit on large ones.

### Review follow-ups

- **Sync read budget counts bytes.** `eddi.backup.sync.max-total-response-bytes` was charged the
  decoded characters of each body, so non-ASCII text (up to three bytes a character) got up to three
  times the budget. It is now charged each body's UTF-8 length, counted without copying the body.
- **Tool-result envelope: the body rewrite counts against the ceiling.** The envelope rewrites
  delimiter-shaped text in a result (`[` becomes `[quoted: `, eight characters more each time), and
  that ran after the cut, so a result of many such fragments ended well past `toolResponseLimits`.
  `ToolLoopRunner` now rewrites the body before truncating, whenever the result will be wrapped; the
  rewrite is idempotent, so `mark` applying it again changes nothing. A summarize-strategy summary is
  new text and can still grow by the rewrite.
- **Nonce expiry survives a backward clock step.** A nonce was forgotten once its message expired on
  the verifying node's wall clock; if that clock then stepped back (an NTP correction, a VM resumed
  from a snapshot), the message was fresh again, its nonce was gone, and a captured copy was accepted
  a second time. `ClusterMessageSigner` now judges freshness and nonce expiry on a clock that never
  goes back (the latest wall-clock reading it has seen), so an expired message stays expired. Signing
  keeps the wall clock. Trade-off: a node whose clock ran ahead and is corrected back by more than the
  window refuses its peers' messages as expired until its clock catches up, or it restarts.
- **A cluster event refused at nonce capacity resyncs.** `JetStreamEventBus.receive` advances the
  stream sequence before it verifies, so a genuine event refused with `NONCE_CAPACITY` left no gap
  to repair it: a node could keep a stale cache, or miss a connection revocation, until restart.
  That rejection now triggers the existing coalesced resync; a forged or replayed event is still
  dropped without one (`JetStreamEventBusHardeningTest`). The refused event's nonce is not remembered, so a copy
  replayed on the stream would be refused for capacity again and flush the caches each time: these resyncs run at
  most once per 30 seconds, plus one at the end of that interval for every refusal inside it.
- **A batch sync preview shares one read budget.** Each mapping of `previewSyncBatch` had its own
  `eddi.backup.sync.max-total-response-bytes`, while every preview keeps its source documents until
  the batch answers, so a batch held mappings times the budget. The mappings now draw from one
  `RemoteApiResourceSource.ResponseBudget`; once it is spent, the remaining mappings answer with an
  error row instead of being read.
- **A first-time sync's archive download is held to the budget too.** The archive was capped only
  at 256 MiB; it is now capped at the lower of that and what is left of `max-total-response-bytes` after the version
  lookup (the descriptor listing read when no version is given), which is charged to the same budget. The budget's
  documentation now says UTF-8 response-body bytes, which is what is counted.

### Upgrade notes

A fifth concurrent import or sync on a node gets `429` (the default limit is 4). A very busy signed cluster that sees more than 500,000 signed messages
inside one event-retention window now refuses some messages instead of silently weakening replay
protection. A batch sync preview now shares one `max-total-response-bytes` budget across its mappings, and a
first-time sync's archive is capped at the lower of that budget and 256 MiB. Tool results over 262,144 characters are no longer cached. The envelope text the model
sees for retrieved context changed shape.

**Files:** [`RemoteApiResourceSource.java`](../../src/main/java/ai/labs/eddi/backup/impl/RemoteApiResourceSource.java), [`BackupConcurrencyGate.java`](../../src/main/java/ai/labs/eddi/backup/impl/BackupConcurrencyGate.java), [`BackupConcurrencyInterceptor.java`](../../src/main/java/ai/labs/eddi/backup/impl/BackupConcurrencyInterceptor.java), [`BackupConcurrencyLimited.java`](../../src/main/java/ai/labs/eddi/backup/impl/BackupConcurrencyLimited.java), [`RestImportService.java`](../../src/main/java/ai/labs/eddi/backup/impl/RestImportService.java), [`ClusterMessageSigner.java`](../../src/main/java/ai/labs/eddi/engine/cluster/ClusterMessageSigner.java), [`ClusterSigningConfig.java`](../../src/main/java/ai/labs/eddi/engine/cluster/ClusterSigningConfig.java), [`ToolResultProvenance.java`](../../src/main/java/ai/labs/eddi/modules/llm/governance/ToolResultProvenance.java), [`CacheFactory.java`](../../src/main/java/ai/labs/eddi/engine/caching/CacheFactory.java), [`IWeighedValue.java`](../../src/main/java/ai/labs/eddi/engine/caching/IWeighedValue.java), [`ToolCacheService.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/ToolCacheService.java); docs: [`configuration-reference.md`](../configuration-reference.md), [`agent-sync-guide.md`](../agent-sync-guide.md), [`import-export-an-agent.md`](../import-export-an-agent.md), [`clustering.md`](../clustering.md), [`langchain.md`](../langchain.md), [`rag.md`](../rag.md), [`upgrading-from-6.5.md`](../upgrading-from-6.5.md).
