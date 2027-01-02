## Attachment outages are server errors, and a summary names why a document was not read (2026-12-25)

**Repo:** EDDI (`fix/document-outage-codes`)

### What changed and why

- **An upload during a database or storage outage is no longer "rejected".** On PostgreSQL, and with any file storage on either database, a failed store was answered with `400 ATTACHMENT_REJECTED`, as if the file were at fault. It is now `500 ATTACHMENT_UPLOAD_FAILED`, which MongoDB's outages already gave, with a fixed text: nothing of the failure is shown. This holds for ordinary, large and by-URL uploads. Refusals (size, type, quota, content, and another upload in the way) stay `400` with the same code and text.
- **The store says which it is by type.** `AttachmentRejectedException` is thrown when a file is refused for what it is; a plain `AttachmentStoreException` is a failure. An A2A message whose file could not be stored for an outage now gets an internal error instead of "content is empty, or does not match its declared media type", and an email attachment is marked `store_unavailable` instead of `store_refused`. For both, another upload in the way counts as "try again" as well; REST keeps its `400` there.
- **Every server error of a conversation's files has a `code`.** Listing, downloading, reading the structure and deleting answer `ATTACHMENT_STORE_ERROR` with their `500`, and "Access to team documents could not be checked" answers `UNAVAILABLE` with its `503`. Statuses and texts are unchanged. When the whole database is away, the check that the conversation exists and is the caller's fails first; that was a `500` without a body to read, and now has the code of the operation too.
- **`HEAD` on a download announces `Content-Length`** for a small file too, as `GET` does.
- **`summarizeDocument` gives the reading job's reason.** When the number of pages of a large document was unknown it always advised to call `describeDocument` first, also when the background job had ended because the file is damaged. It now says how that job ended, or that it still waits or runs and to ask again in a later turn. It also says so when the state of the job cannot be read and the file is too large to load. Without a job the advice is as before.

### Design decisions

- **The refusal has the type, not the failure.** The interface already documented a plain `AttachmentStoreException` as a store failure, and a failure nobody thought of must not blame the file.
- **`ATTACHMENT_UPLOAD_FAILED`, not `ATTACHMENT_STORE_ERROR`, for uploads:** it is the code uploads already used for a `500`, and the web clients know it.

**Files:** [`IAttachmentStore.java`](../../src/main/java/ai/labs/eddi/engine/attachments/IAttachmentStore.java), [`RestAttachmentUpload.java`](../../src/main/java/ai/labs/eddi/engine/memory/rest/RestAttachmentUpload.java), [`DocumentTools.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/impl/DocumentTools.java), [Attachments guide](../attachments-guide.md)
