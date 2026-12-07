## feat(documents): card-only forwarding and status surfaces (2026-12-07)

**Repo:** EDDI (`feat/doc-card-forwarding`, into `integration/pdf-documents-wave6`). Work package WP-4.4a of the PDF documents plan; depends on WP-4.3b (the job runner) and WP-2a.6 (the document tools).

### What changed and why

A document too large to send whole now reaches a model as a **card**, and nothing changes for an agent that configured nothing and uploads an ordinary PDF.

- **The card rule** (`DocumentForwardPlanner.card`, new `Form.CARD`), decided in review B4: a whole stored PDF is a card exactly when (a) the task's `structure` is not `OFF` and the PDF is over `large.thresholdPages` (only when its page count is recorded) or `large.thresholdBytes`, or (b) the blob is larger than `eddi.attachments.max-size-bytes`, whatever the configuration. Otherwise today's forms. `DocumentForwardPlannerCardTest` has a row for every combination of structure × threshold × memory guard × page count known/null, and pins "an agent that configured nothing sends an 81-page 3 MB PDF natively".
- **`DocumentCard`** (`engine/documents`): the labelled text — name, size, pages, processing state, top-level outline (titles cleaned and marked as data), the document tools. An agent without the tools gets a fixed note that names none.
- **`AttachmentForwarder`**: the card is decided before every branch that loads a file (whole, `AUTO_EXPAND`), from the stored size and — only for an agent with the document tools — the recorded page count. It never calls `load`/`open`/`openRange`/`materialize` on the root (verified against a real `DocumentStructureService` over the mocked store). The outline comes only from what is stored (`DocumentStructureService.availableManifest` / `availableOutline`, which never extract). With `large.processOnUpload` the card's turn requests the job. A cascade pass (`record=false`) builds the card and records nothing.
- **Status**: step data `attachments:processing` (`MemoryKeys.ATTACHMENTS_PROCESSING`, non-public), the SSE event `attachment_progress` (`ConversationEventSink.onAttachmentProgress`, passed through `IConversationService`'s handler, both `ConversationService` wrappers, `TextObservingEventSink` and written by `RestAgentEngineStreaming`), and `GET /conversations/{conversationId}/attachments/{storageRef}/structure` behind the same `ConversationAccessGuard` call as its siblings. The endpoint asks the store (`rootOf`/`getMetadata` with the conversation) before the job store, answers `404` to a non-reader with the missing-file body, never extracts, and returns an explicit DTO with no storage, job, owner or node reference.
- **`large.onReady`**: a later turn looks up a document whose newest row was `queued`/`running`; when it finished and `onReady` is `NOTE`, the model gets one line, once. A conversation without such a row never reaches the job store.
- **`DocumentProcessing`** (`engine/documents/job`): the one requester and status reader the card, the tools and the endpoint share. A request goes to the root's owner (`ownerOf`), with stages `OUTLINE`+`STRUCTURE` and `configHash = structure-v1:window-pages=<n>` (never an agent's split). It returns an existing job in whatever state instead of requesting, because `DocumentJobService.request` re-opens FAILED/CANCELLED jobs: a tool asking on every call would re-run a failing document forever. A library root is not requested ("not available in this version").
- **Document tools**: `describeDocument` on a large document shows the stored structure plus its state, or requests the job and says so in one sentence; `readDocumentUnit` reads a page range from the job's `TEXT_PART`s (`DocumentParts.text`) and answers pages not read yet with the state. `readAttachment` answers a blob above the memory guard with the card (named tools only when the task has them), without loading it.
- **Config**: `LIVE_KEYS` += `large.thresholdPages`, `large.thresholdBytes`, `large.processOnUpload`, `large.onReady=NONE`, `large.onReady=NOTE` (`CONTINUE` refused at save). `DocumentBounds`: `eddi.documents.large.threshold-pages` (80) and `.threshold-bytes` (10485760) bound the designer values, and an agent that sets none gets the operator value — raised or lowered — without a clamp warning.
- **Job runner read deadline** (follow-up from #1614): `DocumentJobRunner` built its `PdfWindowReader.Options` with the three-argument `of`, so each read had a turn's 10-minute whole-read deadline. It now passes `DocumentJobRunLimits.maxJobDuration()` (`eddi.documents.processing.max-job-minutes`); tested with a non-default limit.

### Design decisions

- **Unset thresholds take the operator's value.** The bound property doubles as the default, so raising it to 200 raises it for every agent that sets nothing, and lowering it does not log a clamp warning for a value nobody wrote.
- **Over-threshold but loadable documents** are described from stored structure or by requesting the job, as the design asks (no large document is processed inside a turn); their unit text is still read in the turn when no job has stored it, since that read is bounded by `max-chars`.
- **`attachments:processing` rows carry the root's `storageRef`**, which `attachments` already names, so a later turn can look the job up; the REST response carries none.

### Open / next

- The Platform Operator (WP-4.6) needs: the card and its two shapes, `large.*` and the two threshold properties, the `attachment_progress` event, and `GET /conversations/{id}/attachments/{ref}/structure` as an allow-list candidate (read-only, conversation-guarded).
- The Manager (WP-4.6) needs `large.*` in `live-keys.ts` and the status surfaces.
- Progress during a job reaches SSE only on a turn of that conversation; the runner has no conversation sink.
