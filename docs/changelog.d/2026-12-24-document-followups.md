## fix(documents): job and card reconciliation, stable export paging, list numbers, bridge prompts (2026-12-24)

**Repo:** EDDI (`fix/document-followups`)

### What changed and why

**Document jobs and memory cards follow their document even when an event is lost** (#1761, #1739). The
attachment stores announce a deletion or an owner change after they committed. When the node stopped in
between, the job store failed, or two moves were announced out of order, a job stayed under the wrong
owner or outlived its document. Each document job sweep now compares the next 100 jobs and 25 memory
cards with their documents, read from the primary, and repairs what differs. Every repair applies only
to the record as it was read, a failed read changes nothing, and passes on two nodes may overlap.
Because a repair can wait for index deletes, a pass starts no further job after 30 seconds and the next
one goes on from there. A job record with an owner scope or state this release does not know, as after a
rollback, is passed over by the whole sweep: it is not started, requeued, failed or deleted with a readable
job of the same document, and no longer stops the sweep. It still counts towards the job limits of its user and the deployment.

**A lost move is settled only when the former owner's chunks are gone** (#1739). The sweep removed them and
moved the job even when an index was busy or unreachable, with a retry in memory only. A node stopping then
left a job that looked right beside chunks that were not. The job now stays under the former owner until every
index confirmed the delete, is counted in `eddi_document_jobs_cleanup_owed`, and is tried again. A move whose
event does arrive still moves the jobs at once and retries the delete in memory.

**The job records of a deleted document go last** (#1739). They were deleted at once, although an index that
was busy or unreachable had only been scheduled for a retry in memory. A node stopping then lost the only
record that a cleanup was owed, and the document's chunks stayed in the index. Now the jobs are cancelled at
once and their records deleted only when every index confirmed the delete, for a deletion as it happens and
for the sweep, which tries again on a later pass until then. An index whose vector store cannot delete by
metadata counts as confirmed, so its chunks stay although the records go; a warning names it. Within one pass
an index that failed is not tried again (one only busy with another document is), the other repairs go first, and one warning and the new gauge
`eddi_document_jobs_cleanup_owed` count the deleted documents still owed a cleanup.

**The sweep no longer costs a removed document's card its mail taint** (#1739). It deletes the card of a
removed document, except one written from a mail-started conversation: it is the only record of the taint, and
a document restored meanwhile would have got an untainted card. That card is no longer recalled while the
document is removed, and goes when the document is deleted. Unchanged: an agent's `removeFromLibrary` deletes
the card, tainted or not, and the card written when the restored document is next opened has only the taint of
that conversation.

**The library export pages by storage reference** (#1739). It paged by last access, so opening a document
during an export could skip one and repeat another. An export cut off at 1,000 documents therefore holds
the first 1,000 by reference, no longer the most recently opened.

**A file keeps its number for the whole conversation** (#1739). Every tool resolved a number against a new
listing, in which a file added or a part read since could have taken the number. Now a file or part gets
the next free number when a tool first lists it and keeps it, also on later turns, after an undo and after
a pause for approval. `listAttachments` lists in number order, so a new file comes last. All tools that
print or take a number use it: `readAttachment`, the document tools, handing files to another agent, group
or team, and saving to a library. A number whose file is gone or withheld is refused and never given to
another file. The numbering is kept on the conversation step, as digests without storage references, and
is left out of every conversation read and approval view. Existing conversations are numbered at the first
use. A text that is one file's name and another file's number, such as a file called `2` beside number 2 of
the list, now picks neither in any tool: until now the name won, so an added file could take the number over. Two turns that ran at once on nodes cut off from each other can have given one number to two files; once
both are stored, that number is refused, and a file left without a number gets a new one.

**The document bridge's prompts and default transcription model are configurable** (#1741).
`documents.bridge.images.instructions` and `.request` replace the built-in image prompts, and are part of
the cache key: a changed prompt describes the images again. `eddi.documents.bridge.audio.default-model-name`
(`whisper-1`) names the transcription model used when a configuration names none; it takes a `${vars:…}`
reference or a `${PROPERTY}` expression, not both in one value. With the defaults the
cache keys are unchanged, so nothing is described or transcribed again.

**An image bridge type no provider registers is refused when a configuration is saved** (#1741). Import, sync
and already stored configurations are not refused; the problem is logged.

### Design decisions

- The repair runs in the existing sweeper, under its schedule claim, rather than in a job of its own.
- The index listener deletes the job records of a deleted document, because it alone knows when the chunks are
  gone; the job listener only cancels. Erasing a user still deletes the user's records at once (also for a team document deleted by a
  contributor's erasure), so a chunk
  delete still owed then is retried in memory only, and the final error says that nothing tries again.
- The structure cache is not reconciled: it is per node, expires after 30 minutes, and each read checks
  access against the store.
- The other two points of #1741 and the A2A peer marker of #1739 were already fixed.

**Files:** [`DocumentReconciler.java`](../../src/main/java/ai/labs/eddi/engine/documents/job/DocumentReconciler.java),
[`DocumentJobSweeper.java`](../../src/main/java/ai/labs/eddi/engine/documents/job/DocumentJobSweeper.java),
[`DocumentIndexLifecycleListener.java`](../../src/main/java/ai/labs/eddi/engine/documents/index/DocumentIndexLifecycleListener.java),
[`DocumentJobLifecycleListener.java`](../../src/main/java/ai/labs/eddi/engine/documents/job/DocumentJobLifecycleListener.java),
[`IAttachmentStore.java`](../../src/main/java/ai/labs/eddi/engine/attachments/IAttachmentStore.java),
[`IDocumentJobStore.java`](../../src/main/java/ai/labs/eddi/engine/documents/job/IDocumentJobStore.java),
[`AttachmentListings.java`](../../src/main/java/ai/labs/eddi/engine/memory/AttachmentListings.java),
[`ConversationListing.java`](../../src/main/java/ai/labs/eddi/engine/attachments/ConversationListing.java),
[`DocumentSettings.java`](../../src/main/java/ai/labs/eddi/engine/documents/DocumentSettings.java),
[`DocumentModalityBridge.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/DocumentModalityBridge.java),
[`LlmConfigSaveValidator.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/LlmConfigSaveValidator.java)
