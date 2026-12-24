## fix(documents): job and card reconciliation, stable export paging, list numbers, bridge prompts (2026-12-24)

**Repo:** EDDI (`fix/document-followups`)

### What changed and why

**Document jobs and memory cards follow their document even when an event is lost** (#1761, #1739). The
attachment stores announce a deletion or an owner change after they committed. When the node stopped in
between, the job store failed, or two moves were announced out of order, a job stayed under the wrong
owner or outlived its document. Each document job sweep now compares the next 100 jobs and 25 memory
cards with their documents, read from the primary, and repairs what differs. Every repair applies only
to the record as it was read, a failed read changes nothing, and passes on two nodes may overlap.

**The library export pages by storage reference** (#1739). It paged by last access, so opening a document
during an export could skip one and repeat another. An export cut off at 1,000 documents therefore holds
the first 1,000 by reference, no longer the most recently opened.

**A number given to `readAttachment` means the file it stood for in the listing the model saw** (#1739).
It was resolved against a new listing, in which a file added since could have taken the number. When the
file is gone, the answer says so and asks for a new listing.

**The document bridge's prompts and default transcription model are configurable** (#1741).
`documents.bridge.images.instructions` and `.request` replace the built-in image prompts, and are part of
the cache key: a changed prompt describes the images again. `eddi.documents.bridge.audio.default-model-name`
(`whisper-1`) names the transcription model used when a configuration names none. With the defaults the
cache keys are unchanged, so nothing is described or transcribed again.

**An image bridge type no provider registers is refused when a configuration is saved** (#1741). Import, sync
and already stored configurations are not refused; the problem is logged.

### Design decisions

- The repair runs in the existing sweeper, under its schedule claim, rather than in a job of its own.
- The structure cache is not reconciled: it is per node, expires after 30 minutes, and each read checks
  access against the store.
- The other two points of #1741 and the A2A peer marker of #1739 were already fixed.

**Files:** [`DocumentReconciler.java`](../../src/main/java/ai/labs/eddi/engine/documents/job/DocumentReconciler.java),
[`DocumentJobSweeper.java`](../../src/main/java/ai/labs/eddi/engine/documents/job/DocumentJobSweeper.java),
[`IAttachmentStore.java`](../../src/main/java/ai/labs/eddi/engine/attachments/IAttachmentStore.java),
[`IDocumentJobStore.java`](../../src/main/java/ai/labs/eddi/engine/documents/job/IDocumentJobStore.java),
[`ReadAttachmentTool.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/impl/ReadAttachmentTool.java),
[`DocumentModalityBridge.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/DocumentModalityBridge.java),
[`LlmConfigSaveValidator.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/LlmConfigSaveValidator.java)
