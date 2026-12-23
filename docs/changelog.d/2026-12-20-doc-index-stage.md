## feat(documents): INDEX stage, semantic searchDocument, chunk erasure and re-keying (2026-12-20)

**Repo:** EDDI (`feat/doc-index-stage`, target branch `main`). Work package WP-6.2 of the PDF documents plan; the plan names the branch `feat/doc-semantic-search`.

### What changed and why

WP-6.1 made a RAG configuration flagged `documentIndex` the only place document chunks may go, and gave `RagIngestionService` an entry point for prepared text. Nothing wrote to it yet. This package indexes documents, searches them by meaning, and removes their chunks whenever the document goes or changes owner.

- **`documents.index.rag` is live** (`DocumentsConfigValidator.LIVE_KEYS`). A task that names an index — or, if it names none, the deployment's `eddi.documents.index.default-rag` — has its PDFs indexed and searched semantically.
- **The index job.** The first `searchDocument` of a PDF, by a task with an index, asks for a document job with stages `OUTLINE`, `STRUCTURE`, `INDEX` (`DocumentIndexing.request`, acting as the conversation's user) and answers lexically meanwhile. Its `configHash` is the reading job's hash plus the index (`;index-v1:rag=<id>[@<version>]`) and a digest of the owner it was requested for (`DocumentIndexJobs`).
- **`IndexStage`** (`engine/documents/job`). It reads the stored `TEXT_PART`s and builds one prepared segment per page, carrying `page` and `kind` as metadata. For each window it:
  - re-reads the index and checks it is still eligible;
  - re-reads the root's owner (`ownerOf(root)`) and refuses if it is no longer the job's, or not the one the job was requested for (a queued job moves with its root);
  - admits the window's estimated embedding cost through `DocumentSpendGate` — after admitting the whole document's estimate once before the first window. A daily ceiling postpones the job; once a window has been embedded, that postponement counts as an attempt (`max-attempts`), so a document that always outruns the ceiling ends FAILED instead of re-spending it every day. A tenant budget refuses;
  - heartbeats, then asks `Context.mayPublish()` (the run still holds its claim, the root its owner), as every other stage does before it writes; the final replacement asks too;
  - appends the window with `RagIngestionService.appendPrepared` under one ingestion id per claim;
  - charges the reported tokens (or the estimate) through `SystemSpendMeter.charge(SpendOwner, …)` as `provider/model`.

  After the last window, `finalizePrepared` removes every other chunk of the document. A run that stops early discards its own chunks (`discardPrepared`).
- **`SemanticDocumentSearch`** (`engine/documents/search`). It returns a `DocumentSearchResult` with `Mode.SEMANTIC`: one passage per page, best first, limited to the asked page range. The pages searched are all pages except the windows the job could not read. Snippets are cleaned as lexical ones are. Meter: `eddi.document.search{mode=semantic}`.
- **`RagIngestionService.searchPrepared`.** It takes a list of `DocumentScope(documentId, ownerKey)` and optional page bounds, and builds the filter itself: `kbId == doclib:<id> AND (documentId == root AND sourceKey == doclib|<root owner>) OR …`, plus `page >= first AND page <= last` when pages are named (`file#p641-1200`). The bounds are part of the query, so better pages elsewhere cannot crowd out the range. No public method accepts a caller-built filter.
- **`DocumentTools.searchDocument`.** The search is semantic when the root's index is READY for its current owner, otherwise lexical. The first line says which, and when it is lexical a line before it says why ("…is being built", "…a library document is not indexed in this version", "The semantic search … failed").
- **`DocumentIndexLifecycleListener`.**
  - `AttachmentRootDeleted` → `deleteByDocumentId` in every document index (`DocumentIndexDirectory.cached()`, plus any index the root's own jobs name). It runs at `@Priority(APPLICATION)`, before the job listener deletes those jobs.
  - `AttachmentOwnerChanged` → the same delete, then a new index job for the new owner.
  - Whatever could not be deleted — a busy document, a failing store, indexes that could not be listed or read — is retried in the background (5 × 30 s); one unreadable index does not keep the others from being cleaned. A retry runs under the org of its event (`OrgPropagation`), and `DocumentIndexDirectory.cached()` is held per org, so one org's deletes never run against another's indexes.
  - The scheduled retention, the purge of removed documents and the library erasure (WP-5a.4), a team add and a move into a team's library (WP-5b.2) all announce these two events. `LibraryStoreContract` now proves on MongoDB and PostgreSQL that the chunks go with each of them. A soft removal announces nothing: the store hides the document from every conversation, so it is not searched, and its chunks go with the purge.
- **`DocumentIndexGdprParticipant`** (`documentIndexChunks`, both SPIs). In every document index it deletes every chunk under the user's personal `doclib|<ownerKey>` (`RagIngestionService.deleteByOwner`). It runs after `libraryDocuments`, so it also catches what that step's deletes left. The step fails if an index cannot be listed or swept. The export is `null`.
- **`DocumentProcessing.job()`** ignores jobs with an `INDEX` stage, so a failed index never makes `describeDocument` or the card say the document failed. `processingState` of `GET /documentlibrary/documents` ignores them too.
- **Docs:**
  - `docs/rag.md`: the new section "Indexing and semantic search";
  - `docs/document-handover.md`: `searchDocument`, semantic;
  - `docs/langchain.md`: `index.rag`;
  - `docs/gdpr-compliance.md`: item 23;
  - `docs/metrics.md` and `docs/configuration-reference.md`.

### Design decisions

- **Two jobs per indexed document.** The index job is its own document job, with the reading stages in front (their windows are skipped when a reading job stored them). So "fails the stage, not the job" holds where it matters: the document's reading job, and every tool that reports it, is untouched by an index failure.
- **The owner digest is part of the index job's hash.** `rekeyOwner` moves a root's jobs to the new owner, so a READY index job would otherwise read as "indexed for the new owner" once its chunks are deleted. With the digest, a moved job no longer matches the hash computed for the current owner, in whatever order the owner-change observers run. No job store changes were needed.
- **Append, then finalise.** `ingestPrepared` replaces a document on every call, so one call per window would keep only the last window, and one call for everything could neither heartbeat nor be admitted per window. The two new entry points share `ingestPrepared`'s checks, grants and lease, which now uses the same helpers.
- **A run restarts from its first window** after a crash or a postponement, under a new ingestion id. Re-embedding costs money again, but it is a real call and it is charged as one. Resuming per window would need a persisted record of the windows done.
- **The query embedding is not metered,** as ordinary retrieval's query is not. Only indexing goes through the spend gate.
- **Small documents are indexed too.** The index job reads any PDF; nothing restricts it to large ones.
- **A large document may get two jobs.** With an index configured, the first search asks for the index job and then, on the lexical path, for the reading job, as before. Both count against `max-queued-per-user` (3). With one running job per user they run one after the other, and whichever runs second skips the windows the first stored.

### Plan deviations

- `RagIngestionService` gained `appendPrepared`, `finalizePrepared`, `discardPrepared`, `deleteByOwner` and `searchPrepared`. The plan's file list did not name it for 6.2; see the second and third design decisions above for why.
- New, not in the file list: `DocumentIndexJobs` (hash and stages), `DocumentIndexing` (availability and request), `DocumentIndexDirectory` (the document indexes, listed from the RAG descriptors), and the change to `DocumentProcessing.job()`.
- **A library document is not re-indexed in this version.** A background job cannot read one (`readingConversation` refuses it), so after a save to a personal or team library, or a move between libraries, the chunks are deleted, no job is requested (`DocumentIndexing.requestFor` returns `null` for a non-conversation owner), and search stays lexical, saying so.
- Captions and summaries are not indexed: they are not in the stored text yet. Summaries depend on WP-4b.2.
- Indexing is requested by `searchDocument` only — not on upload, and not by `large.processOnUpload`.

### Next

- Library documents: an index job for a USER-owned root needs a server-side read path (with WP-5a/5b).
- Operator text (semantic search, `index.rag`, why a search is lexical) belongs with the next UI package, like phase 4's, so `operator-revision.json` is not bumped here.
- The Manager's documents section has no `index.rag` control yet. `live-keys.test.ts` only requires the Manager's keys to be a subset of the backend's, so it stays green.
