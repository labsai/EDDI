## 🐛 fix(attachments): deleting conversations could deadlock on PostgreSQL (2026-12-29)

**Repo:** EDDI (`fix/attachment-delete-deadlock`)

### What changed and why

`PostgresAttachmentStoreIT.crossGrantedConversationsCanBeDeletedConcurrently`
failed intermittently with `deadlock detected`. A conversation's deletion locks
its roots in `storage_ref` order, but the legacy-grant prune after its commit was
a bare `UPDATE` over *other* conversations' rows, which locks them as it scans
them. The two could wait on each other, and PostgreSQL failed one of them: either
the other deletion, which rolled back, or the prune, after its own deletion had
committed, which then reported a failure and left the deleted conversation in the
other grant lists.

Every statement that locks several `attachments` rows of different documents now
takes them in `storage_ref` order first:

- the legacy-grant prune in `deleteByConversation` (locking `SELECT`, then
  `UPDATE`, in one transaction; nothing is skipped);
- a library erasure (`deleteByOwner`), whose `FOR UPDATE` had no `ORDER BY`;
- `pseudonymizeTeamReferences`, whose bulk `UPDATE`s had the same flaw (roots
  first, then views).

Three tests play the ordered locker against each of the three, with the rows
stored in the opposite order, and fail with a deadlock without the fix.

**Files:** [`PostgresAttachmentStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresAttachmentStore.java),
[`PostgresAttachmentStoreIT.java`](../../src/test/java/ai/labs/eddi/datastore/postgres/PostgresAttachmentStoreIT.java)
