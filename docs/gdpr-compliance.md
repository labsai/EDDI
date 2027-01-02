# GDPR Compliance Guide

This guide helps EDDI operators handle data subject requests and meet
GDPR/CCPA requirements. What EDDI stores, what leaves the deployment and what
an erasure does to each store is inventoried once, in
[compliance-data-flow.md](compliance-data-flow.md); for an overview of data
processing, see [PRIVACY.md](../PRIVACY.md).

## Handling Data Subject Requests

### 1. Right to Erasure (GDPR Art. 17 / CCPA §1798.105)

When you receive an erasure request:

```bash
# Via REST API
curl -X DELETE https://your-eddi-instance/admin/gdpr/{userId} \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

The response carries a count for every store the cascade touches, plus whether
the cascade actually finished:
```json
{
  "userId": "user-123",
  "memoriesDeleted": 15,
  "conversationsDeleted": 8,
  "conversationMappingsDeleted": 3,
  "logsPseudonymized": 42,
  "auditEntriesPseudonymized": 156,
  "auditEntriesRedacted": 156,
  "attachmentsDeleted": 4,
  "journalEntriesDeleted": 2,
  "checkpointsDeleted": 9,
  "groupConversationsDeleted": 1,
  "sharedArtifactsDeleted": 0,
  "schedulesDeleted": 0,
  "connectionGrantsDeleted": 1,
  "autoVaultedSecretsDeleted": 0,
  "additionalDeleted": {},
  "failedSteps": [],
  "notices": [],
  "complete": true,
  "completedAt": "2026-04-02T15:30:00Z"
}
```

> **Check `complete` before filing the request as fulfilled.** The cascade
> deliberately continues past a failing store, so the categories after it are
> still erased — which is exactly why `conversationsDeleted: 0` on its own cannot
> be read as "this user had no conversations". When any step throws, the endpoint
> answers **207 Multi-Status**, `complete` is `false`, and `failedSteps` names the
> steps that did not run. Some of the user's data is still there: re-run the
> erasure and do not report it to the data subject as done. A cascade in which
> every step succeeded and that left nothing owed answers **200** with an empty
> `failedSteps` and an empty `outstanding`.
>
> `outstanding` names data of this person that is still stored although no step
> failed, one sentence per item: content of their personal knowledge base whose
> removal is on record and not made yet. The answer is **207** with
> `complete: false` then too, and the rest of the cascade has run, except that the
> person's user directory entry is kept (last row). Each item says what it waits
> for:
>
> | The item says | What to do |
> | --- | --- |
> | The store secret's vault grant does not allow the removal | Open the grant (`allowedAgents ["*"]`; the maintenance runs for no agent, so no shorter list covers it). EDDI then removes the vectors by itself, provided the store's parameters still lead to the store the removal was recorded for; if they were changed, restore them. **Narrow the grant again once no other `outstanding` item or `reviewItems` entry waits for the same secret:** while it is open, every agent that names the secret can use it |
> | Whoever deleted the knowledge base is no member of the space whose secret its store uses | An administrator repeats the permanent delete: `DELETE /ragstore/rags/{id}?version=1&permanent=true`. It removes the vectors and drops the record, also when somebody already deleted the entries in the store. Nothing retries this by itself |
> | The last attempt at the vector store or file store failed, or the vault could not be asked | Nothing when the store or the vault is only temporarily unreachable: EDDI retries. The server log says why it failed; when it says that the grant of the store's secret could not be read and it stays so, an administrator looks at [that secret's access list](secrets-vault.md), and does not open it for this; when it says that the store parameters resolve to another destination, restore them, and the next retry finishes |
> | `userDirectory: kept on purpose …` | Repeat the erasure once the other items are done. The entry says which mail address the account was verified for; without it, a repeated erasure would take a user id that looks like an address for that address, and erase mail data nobody verified as this person's |
>
> **Repeat the erasure once the other removals are made: only that removes the
> directory entry and completes the erasure.** Until then a repeated erasure names
> what is left.
>
> A removal whose vector store or vault secret no longer exists stays outstanding, and
> the directory entry with it. The record keeps the store parameters it was made
> with, so make them work again: bring the original store back, with its data, at that
> address, restore a global variable they use, and create the secret under the same
> name, open to every agent (while grants are checked, a missing secret is reported as
> a grant that does not allow the removal). EDDI then removes the data on its next
> retry, or with the permanent delete where the item asks for it. No API call drops
> such a record without reaching a store.
>
> - **The recreated secret.** While it is open to every agent, any agent that names it
>   can use it. Use a credential limited to that store and restrict it with
>   [`allowedHosts`](secrets-vault.md#destination-allow-list-allowedhosts). For
>   pgvector it also needs `CREATE` on the table's schema, because opening the store
>   prepares the table; best is the role that owns the table. Delete the secret, or
>   narrow its grant, once no other `outstanding` item or `reviewItems` entry waits
>   for it: one secret can serve several knowledge bases.
> - **An empty store at that address proves nothing.** EDDI finds nothing to remove
>   there and settles its record, whatever became of the original data. Do that only
>   after somebody has verified that the original data is destroyed, copies and backups
>   included, and keep that evidence: `complete` then rests on it, not on a removal
>   EDDI made.
>
> Report the erasure as fulfilled only when all of this holds:
>
> - `complete` is `true` (then `outstanding` is empty too);
> - somebody has gone through `reviewItems`, retained team documents included, and
>   removed what holds the person's data;
> - the person's ingestions that were running when the erasure was made have ended
>   (see "What no answer can show" below).
>
> Every removal owed for a personal knowledge base is recorded with a keyed token of
> its owner, never their id, whoever records it and when: also one that a source's
> run, or the ingestion of a single document (`POST /ragstore/rags/{id}/ingest`),
> records after the erasure, for a write it could not take back. So that the token
> is at hand then, neither writes to a personal knowledge base while it cannot be
> derived. A record without the token (written by an earlier version, or while the
> database did not answer) is in `reviewItems` only.
>
> **What no answer can show.** A source's run or a single document's ingestion that is
> still working when the erasure ends takes back what it wrote when it stops, or puts
> the removal on record. If the server is killed before that, or the database accepts
> neither, the last documents of that run, or that single document, can stay in the
> vector store with nothing on record; for the second case the server log has an
> `ERROR` naming the knowledge base. After such a failure during an erasure, check the
> store for entries tagged with that id.
>
> **During a rolling upgrade**, and after a rollback: a server of the version before
> `outstanding` does not look at these records, and it removes the person's user
> directory entry although removals are outstanding. Start an erasure, or repeat one,
> only once every server runs the new version; a `complete` from a server of the
> earlier version does not cover these removals.
>
> This answer is not that of a knowledge-base delete, which keeps its status and says
> what it left in `warnings` with the code `VECTORS_LEFT_BEHIND` (see [rag.md](rag.md)).
>
> A step can fail for one part of the data while another part is owed: it is then in
> `failedSteps`, and what is owed is in `outstanding` as well. Re-run the erasure.
>
> Besides the step names above, `failedSteps` can also name `clusterStop`, `erasureTombstone`, `asyncWriteDrain`, `asyncWriteConversations`, `asyncWritePending`, `autoVaultedSecrets`, `deadLetters`, `logBuffer` and a participant by its name (`alerts`, `personalSpaceResources`, `configurationOwnership`, `conversationRatings`, `toolQuotas`, `documentSpend`, `documentJobs`, `documentIndexChunks`, `libraryDocuments`, `libraryPendingBlobDeletes`, `teamDocumentsRetained`, `teamDocumentsDeleted`, `groupOutcomes`, ...). `teamDocumentsRetainedReviewItems` means that the documents were pseudonymized but their review list could not be read: re-run the erasure to get it. The dead-letter purge runs in single-node mode too, not only in a cluster.
>
> The step names are `auditRewrite`, `inFlightConversations`, `runningGroupDiscussions`,
> `userMemories`, `restrictionCache`, `conversationIdLookup`,
> `attachments`, `hitlToolJournal`, `conversationDescriptors`,
> `conversationCheckpoints`, `conversations`, `conversationMappingIntents`,
> `conversationMappings`, `conversationMappingCache`, `groupConversations`,
> `sharedArtifacts`, `schedules`, `oauthStates`, `connectionGrants`, `userMemoriesResweep`,
> `databaseLogs`, `auditRedaction` and `auditLedger`, and they name the stores in the list below
> plus the two cache evictions, the two lookups the cascade needs to reach them,
> and the two signals that stop in-flight work first. `conversationIdLookup` is the worst one to
> see: the id resolution the per-conversation sweeps depend on failed, so those
> sweeps ran over nothing and their zero counts mean "not attempted", not
> "nothing to do".

> **Work through `reviewItems`.** It lists what the erasure **kept** and what can still be about the
> person, one line per item: today the documents they added to a team's library, as
> `team:<path>/<slug> (document kept; contributor pseudonymized)`. Nobody but a human can tell whether such a
> document holds their data. An item changes neither `complete` nor the status code. It names no user id, but
> a document's name can itself name a person, so treat the response as personal data. The compliance entry in
> the audit ledger holds only the number of items (`reviewItemsCount`). See
> [Documents added to a team's library](#documents-added-to-a-teams-library).
> A second kind of line names a knowledge base whose vectors are still in its vector store because the
> store secret's grant did not allow their removal, because the last attempt failed, or because whoever deleted it may not open the store. It has one sentence for each reason that still applies. The removals on record name no person, so such a line may
> belong to another person's earlier erasure or to a deleted knowledge base; the line says so itself, and what
> to do (open the grant, let EDDI make the removal by itself, then narrow the grant again once nothing else waits for that secret; look at the secret's access list when it could not be checked; or repeat the permanent delete as an administrator).
> A third kind names a deleted or erased knowledge base with a source whose removal is on record without saying
> whose it was. EDDI retries it by itself; when it stays listed, the server log says for that id whether to open the
> grant until the removal is made, make the store reachable or restore the store's parameters.

> **Read `notices` too.** A notice is data a step deliberately did not reach,
> with the remedy; it is not a failure, so it changes neither `complete` nor the
> status code. Each starts with the participant's name and a stable code. EDDI
> emits two today. `emailLedger: unverifiedDirectoryEmail: …` — the user
> directory records an e-mail address for the user that the identity provider has
> not marked verified, so the email ledger rows, the suppression entries and the
> email channel identities (`email:<integrationId>:<address>`, with their
> conversations and memories) under it were not erased (see step 15 for why).
> Many identity providers never set `email_verified`, so for a genuine user this is
> common. `emailLedger: unverifiedUserIdAddress: …` — the user id is itself an
> address, but a user account has that id and its directory entry does not record
> that address as verified, so the same three were left in place: the id may be a
> username the account holder chose after somebody else's address. **Second-erasure
> caveat:** this erasure deletes the account's directory entry, so a second erasure
> under the same id finds no account and *does* reach the address — run one only
> once the address is confirmed as the data subject's. A retry of an *incomplete*
> erasure is not such a second erasure: while any other step failed or anything is
> still `outstanding`, the directory entry is kept (and `userDirectory` is listed in
> `failedSteps` or in `outstanding`), so the retry still
> finds the account and keeps the address out as the first run did. Neither notice repeats the
> address. **A notice can be missing.** The notices, the compliance basis and the
> erasure itself each read the user directory separately, so if the identity provider
> changes an address's verification while the request runs, an address can be
> skipped with no notice (or a notice can name a skip that did not happen). When you
> know a directory entry changed during an erasure, treat its address as skipped and
> follow the procedure below; re-running the same request does not help, because the
> erasure removed the directory entry the address was read from. The procedure:
>
> 1. Get the address. The erasure that raised `unverifiedDirectoryEmail` has already
>    deleted the directory entry it was read from, and the notice does not repeat it
>    (a notice is written to the audit ledger with the erasure, and an unverified
>    address may be another person's), so afterwards the directory no longer has it:
>    take it from your identity provider's own record of the user, or ask the data
>    subject. To have it from EDDI, look the user up in the user directory **before**
>    the erasure: `GET /admin/gdpr/{userId}/export` raises the same notice without
>    erasing anything, so export first, and read the address from the directory when
>    the export carries the notice.
> 2. Confirm out of band that the address is theirs — for example a reply from that
>    mailbox to a message you sent it.
> 3. Check that **no user account uses the address itself as its user id** (search
>    the user directory for that principal). A request under the bare address is the
>    whole cascade for whatever principal that string names, so if an account is
>    signed in under that address, `DELETE /admin/gdpr/{address}` would erase that
>    account's data too.
> 4. If no account uses it, run the erasure again with the **address** as the user
>    id: `DELETE /admin/gdpr/{address}`. That reaches the email ledger rows and
>    suppression entries of the address and what the email channel stored under it
>    (step 15, email identities). If an account does use it, do not erase under the
>    address. Erase under the address's **email identities** instead, once per email
>    integration: `DELETE /admin/gdpr/email:<integrationId>:<address>`, with the
>    address lower-cased and the ids from `GET /channelstore/channels/descriptors`.
>    Each run erases what that integration stored under the identity (conversations,
>    memories, properties) and, matched through the identity's address, the address's
>    email ledger rows and suppression entries — every one of the address, whichever
>    conversation wrote it — and leaves the account whose id is the address alone. An integration deleted since is not listed there; its id is named
>    only by the address's inbound ledger rows at the database layer, so read it there
>    before the first of these runs deletes those rows. To clear only the suppression entries, use
>    `POST /channelstore/channels/{id}/email-suppressions/clear` (body
>    `{"address": "…"}`) per email integration.
>
> Exports carry the same field. The same check comes first there: an export under the
> address (`GET /admin/gdpr/{address}/export`) returns everything keyed by that user
> id, so if an account uses the address as its id it would hand that account's data
> to the requester.

**Via MCP:** Use the `delete_user_data` tool with `confirmation="CONFIRM"`. It
reports the same outcome: `status` is `"completed"` only when every step
succeeded and nothing is outstanding, and `"partially_completed"` otherwise,
alongside the same `complete`, `failedSteps` and `outstanding`.

`__service__` (the owner of service-bound connection grants) is a reserved system
principal, not a user: erasing or exporting it is refused with 400. So is
`gdpr-erased`, the id a replica writes into its in-memory log store for an erasure
it hears of only by hash; no account may sign in under that name either.

**What happens:**

Before anything else, the erasure records durable **tombstones** of the user and of
each of their conversations, and every node drains its asynchronous writers — see
[The erasure guarantee for asynchronously written data](#the-erasure-guarantee-for-asynchronously-written-data).

0. The user's in-flight work on the node serving the request is **stopped first**:
   running conversation turns are cancelled (they then skip their write-back to
   user memory and their snapshot is discarded) and running group discussions are
   cancelled immediately. Without this, a turn or discussion still running wrote
   the data back seconds after the erasure reported success. In cluster mode
   (`eddi.messaging.type=nats`, see [Clustering](clustering.md)) the stop is also
   sent to every other replica — keyed by a hash of the user id, never the id
   itself, and that hash sealed (AES-GCM) with `eddi.cluster.signing.key` when one is set, since
   a plain SHA-256 of an e-mail address can be reversed from a list of addresses — and the
   user's dead letters are removed. The erasure waits up to `eddi.cluster.gdpr-stop-timeout`
   (10 s) for every replica of a member count read at that moment; a replica that does not
   confirm, or cannot open the sealed hash (it has a different key), marks the step
   incomplete. Each conversation is first
   marked as erased in a cluster-wide marker (`ERASED` bucket, expiring after
   `eddi.cluster.erasure-marker-ttl`, default `P7D`), then its dead letters are
   purged. A node that was cut off from NATS and kept a dead letter of that
   conversation locally checks the marker before it forwards the entry, and again
   right after publishing it, and discards it (or purges the published copy) when
   the marker is there. Without the marker the entry would be published again in
   the window between the purge and the deletion of the conversation's snapshot.
   A node that stays cut off for longer than the marker's lifetime falls back to
   the check that the conversation still exists, which by then has long failed. Work a replica cannot be
   reached for (NATS down) is stopped by the stores refusing to recreate a
   deleted conversation or group discussion, and step 12 removes any memory it
   managed to write in the meantime. From this point the
   node's audit ledger also writes the user's pseudonym instead of their id, and
   the redaction marker instead of their content, for an hour, so audit entries
   that cancelled work still flushes while it unwinds — or that were already
   queued — do not land raw after step 14. In cluster mode every replica that
   answers the stop does the same before it replies, so its late entries are
   pseudonymised and redacted too; see [Clustering](clustering.md#residual-limitations).
   The in-memory log store is treated the same way (step `logBuffer`): the user id
   is replaced in the ring buffer the log endpoints serve and in the entries still
   waiting for the database writer, and for an hour in new log entries of that
   user (counted from when each replica marks the user, not from when the erasure
   completes), so a queued entry cannot reach the database behind step 13 with the
   raw id. Only the id is replaced; message and exception text stay. The marks
   are held in memory only and nothing re-marks the user on startup: a replica
   that restarts during the hour (or was not running when the cluster stop went
   out) has no mark, so a log entry it writes for that user afterward reaches the
   database with the raw id. Re-run the erasure if a replica restarted within the
   hour.
   A write of log entries that is already on its way to the database is waited for
   up to 8 seconds. When it takes longer (a stalled connection), the entries held
   in memory are rewritten all the same and the step fails: `logBuffer` appears in
   `failedSteps`, or `clusterStop` when it was another replica. The entries of
   that write may still be stored with the raw id, so re-run the erasure once the
   database answers again; the persisted-log sweep (step 13) pseudonymises what reached the database.
   Every replica lists its stop steps (`stopSteps`, a failed one included and
   reported as an error) in its `gdpr-stop` reply; a reply that lacks one of the erasing node's steps — a replica of an
   older release, which has no `logBuffer` step — fails `clusterStop`, even when it
   is otherwise clean. Re-run such an erasure once every node is upgraded. On the erasing node the replacement is the same keyed pseudonym step 13
   writes; a replica that hears of the erasure by hash writes `gdpr-erased`.
1. User memories — **permanently deleted**
2. Binary attachments of the user's conversations — **permanently deleted**. This
   includes the files shared in the user's group discussions (stored under the group
   conversation's id) and the blobs of every member conversation those discussions
   created; the discussions are looked up before step 8 deletes them. A failed lookup
   is reported as `groupConversationAttachments` — and then, as when a blob delete
   under one of those ids fails, step 8 **keeps** the discussion documents (reported
   as `groupConversations`, "kept until their attachments are erased"): they are the
   only record of the ids the blobs are stored under, so deleting them would leave a
   re-run unable to reach the blobs. Re-run the erasure once the store is back.
   The same per-conversation delete removes the read grants on those blobs, and the
   grants those conversations held on other users' blobs (in `attachment_grants`
   and in the legacy per-blob list), so no grant keeps the erased conversation's id.
   Grant rows can still keep an erased conversation's id in these cases:
   - **A node of the previous release deletes a blob** during a rolling upgrade,
     without its `attachment_grants` rows. The next start of an upgraded node removes
     every grant row whose blob is gone.
   - **A node of the previous release erases a conversation** during a rolling
     upgrade. It removes the id from the legacy per-blob lists but not from
     `attachment_grants`.
   - **A grant races the erasure** on an upgraded node: a grant to the conversation
     written while its erasure runs, or a backfill copy whose re-check of the grantee
     fails (the backfill keeps a row it cannot prove dead, and later starts skip a
     grant already copied).

   In the last two cases nothing removes the row automatically: it stays until its
   blob is deleted, which removes every grant on it. Such a row authorizes nothing,
   because no conversation has that id any more. To clear the id sooner, delete the
   rows whose `conversationId` (`conversation_id` on PostgreSQL) is the erased id from
   `attachment_grants`

   **Derived files** (views EDDI stores of an uploaded file: its structure, page text,
   images, slices) belong to the uploaded file's owner and are stored under its
   conversation, so the same per-conversation delete removes every view of the user's
   files. A view the user's conversation produced of *someone else's* file — one it was
   granted — belongs to that file's owner and stays; the user's grant on it goes, and
   with it the user's access. `attachmentsDeleted` counts uploaded files; their
   views are deleted with them and not counted.

   **Quota reservations** (`attachment_reservations`: quota held by a write still in
   flight, with the conversation and user it counts against) go with the same
   per-conversation delete, so an erasure during an upload leaves nothing reserved.
   They are deleted before the files, under the conversation's quota lock, which
   taking and completing a reservation also need: a write still in flight can no
   longer convert its reservation and has to delete its file, and a reservation
   cannot be taken between that delete and the scan for the conversation's files.
   One taken after the erasure belongs to a write that started after it, like any
   upload after it. Reservations are not counted in `attachmentsDeleted`.

   An expired reservation stops counting toward the quotas at once. Its row is
   removed later: on PostgreSQL in batches of at most 100 by each later reservation
   anywhere on the deployment and by each conversation erasure, so a backlog can take
   several of those calls to clear; on MongoDB by the same sweep on each reservation,
   with the TTL index as a backstop.
3. HITL tool execution journal entries — **permanently deleted**
4. Conversation descriptors — **permanently deleted**
5. Conversation memory checkpoints — **permanently deleted**
6. Conversation snapshots — **permanently deleted**, unless an earlier step that finds
   its records by conversation id (attachments, dead letters, journal entries,
   descriptors, checkpoints, auto-vaulted secrets) failed: the snapshots are then
   **kept** (reported as `conversations`, "kept until … erased"), because they are what
   lists the conversations under the user, and a re-run needs them to reach what is left
7. Managed conversation mappings — **permanently deleted** (and evicted from their cache)
8. Group conversation transcripts — **permanently deleted** (kept for a re-run when
   step 2 could not finish with their blobs, see there)
9. Shared artifacts owned by the user — **permanently deleted**, and the [evidence sheets](evidence-sheets.md) the
   user's discussions created, whole (step `evidenceSheets`; sheet creation is a guarded write)
10. Schedules owned by the user — **permanently deleted**
11. Pending OAuth authorization flows the user started are invalidated first (a
    callback completing afterwards would otherwise mint a new grant), then the OAuth connection grants (linked accounts) of the user, in every tenant — **permanently deleted**. Each holds a live refresh token for the user's account at the provider; the provider-side consent is not revoked by EDDI and may be revoked by the user there
12. User memories — **re-swept**, for writes that landed while the cascade ran
13. Database logs — userId **pseudonymized** with a *keyed* pseudonym: the audit
    ledger's `gdpr-erased:k1:…` when the ledger signs, otherwise
    `gdpr-erased:s1:…` under a random per-deployment salt kept in the vault's
    metadata store (`gdpr-pseudonym-salt`, created on first use, shared by every
    replica). Neither can be recomputed from a list of candidate ids. Rows erased
    by an earlier release keep their unsalted `gdpr-erased:<sha256>` value — there
    is no migration, as the raw id is gone from them; only when the metadata store
    cannot be read does an erasure fall back to that form (logged at WARN). The log
    message text is not rewritten; bound its lifetime with `eddi.logs.db-retention-days`
14. Audit ledger — rows **kept, content redacted, userId pseudonymized**. The write
    queue is flushed first, so entries still queued are caught. Each row's prompt,
    response, LLM detail and tool calls are replaced by a redaction marker and its
    userId by a keyed pseudonym; a row that verified is re-signed and still
    verifies, a row that did not keeps failing; no row is deleted, so the
    conversation's chain stays intact. `auditEntriesRedacted` counts the rows;
    a row that could not be redacted fails the step (`auditRedaction`) and the
    erasure is not `complete`. Details: [audit-ledger.md](audit-ledger.md#gdpr-erasure-redaction-not-deletion).
    Under `eddi.audit.erasure-mode=pseudonymize` only the userId is replaced and
    the content is **kept** — choose that only when a legal hold requires it
15. Stores that registered as GDPR participants — conversation ratings, tool quotas, alerts, personal-space secrets and variables (`personalSpaceResources`), the user directory, workspace
    notifications and the **A2A task store** (a peer's tasks and context bindings,
    each holding the message it sent and the reply it got, keyed by the peer's
    principal), the **email ledger** (HITL notification rows and conversation-mode
    reply rows addressed to the person, and inbound mail rows sent by them — matched
    through the user id when it is an address or an `email:<integrationId>:<address>`
    identity, and the email the user directory recorded when the identity provider
    marked it verified (`email_verified`); it runs before the
    directory is erased), the **email suppression list** (the addresses a reply
    bounced from permanently, stored as hashes, matched the same way — erasure
    deletes the entry rather than keeping a hash to honour "never mail me again":
    conversation mode only answers mail the person sends, so EDDI writes to them
    again only if they write first),
    and **email identities**: an erasure for an *address* runs this whole cascade
    again for every `email:<integrationId>:<address>` identity of that address —
    the conversations, memories and properties an [email integration](email-integration.md#identity)
    stored under it — for every current email integration and every integration
    the address's inbound ledger rows name. Export collects the same
    identities. A nested erasure that is incomplete fails the step. The one-off
    `email-anon:` identities of unauthenticated senders hold no memory and are not
    linked to an address. A thread conversation (`replyAudience: thread`, an
    `email-thread:` identity shared by the thread) is reached per conversation
    id, through the ledger rows of the address: export gives only its own mails
    and the replies it was sent; erasure deletes the conversation whole, audited
    per conversation id, never through the shared identity (provisional; see
    [email-integration.md](email-integration.md#personal-data)). While one cannot
    be deleted, the email ledger step keeps the rows that point at it. The reply
    copies themselves (`email_reply_recipients`) go with the ledger rows. All of it is
    **permanently deleted**, except the rows of [email send-outs](email-integration.md#personal-data), which are
    kept with both addresses cleared so that the daily send cap and at-most-once sending hold. Each reports under its own step name
    (`userDirectory`, `workspaceNotifications`, `a2aTasks`, `emailLedger`, `emailSuppressions`, `emailIdentities`).
    The exception is the `groupOutcomes` participant: team outcome events describe a team's work, so
    they are **kept** and the principal that posted one is replaced by the ledger's pseudonym.
    **An unverified directory email is not used.** Its address is whatever the account
    holder typed into their identity-provider profile, so matching on it let one
    user's erasure delete — and their export disclose — the ledger and suppression
    rows of somebody else's address. Such an address is skipped; the response says so
    in `notices` (see the procedure above) and the compliance entry records it (below).
    **Nor is a user id that is an address, when an account holds it unverified.** The
    id owns its address — the ledger rows, suppression entries and email identities
    above — only when no user account has that id (the operator named an address) or
    the account's directory entry records that address as verified. An account id is
    whatever the identity provider used as the principal, often a username the holder
    chose, so an account named after somebody else's address would otherwise erase and
    export that person's mail data. A user directory that cannot be read fails the
    steps rather than counting as "no account". The `email:<integrationId>:<address>`
    identities need no such check: an email integration mints one only for a sender
    whose mail passed DKIM-aligned authentication, and the address expansion runs
    only for an id the operator named.
    The `GDPR_ERASURE` and `GDPR_EXPORT` entries in the audit ledger record the basis
    on which the email participants matched, as `emailLedgerBasis`: how many
    addresses (`emailAddresses`), where each came from (`emailAddressSources`:
    `userId`, `emailIdentity`, `directoryVerified`), whether an unverified
    directory email was skipped (`unverifiedDirectoryEmailSkipped`) and whether an
    address-shaped user id was (`unverifiedUserIdAddressSkipped`) — never the
    addresses themselves. The field is absent when nothing was matched by address,
    and entries written by earlier releases do not have it. Both entries also carry
    `notices` when there were any, and the `GDPR_EXPORT` entry an `outcome`:
    `completed` when the bundle was handed out, `aborted` when assembling it failed
    after it had started reading — the entry is written either way, with what was
    gathered up to that point
16. **Conversation ratings** the user gave (score, tags, comment) — **permanently
    deleted** by the `conversationRatings` participant, which also forgets the user
    as the *reviewer* of ratings they triaged as a maintainer (those ratings are
    other people's data and stay). Ratings deliberately outlive retention purges
    of transcripts, so no conversation sweep reaches them. See
    [Conversation Ratings](conversation-ratings.md). The `hitlOversight` participant deletes the audit samples of the user's
    conversations and keeps their approval-decision facts without them ([HITL Oversight](hitl-oversight.md#gdpr)).
    Before any of the steps above, erasure records the person in **`gdpr_erased_subjects`** (MongoDB collection or
    PostgreSQL table): a keyed one-way token (HMAC under the per-deployment pseudonym salt, never the raw id) and the
    time of the latest erasure, written again just before the participants run and once more after them, so a
    decision stamped while they ran is covered too. Without the salt the step fails
    closed rather than falling back to the unsalted hash. Projections rebuilt from the audit ledger consult
    it, so a rebuild of approval analytics cannot re-insert a row naming an erased decider from a ledger entry filed
    under someone else. The write is idempotent; a failure reports the step `erasedSubjectRecord` and the erasure as
    incomplete. People erased by a release that kept no such record yet are found through the
    `GDPR_ERASURE` compliance entry their erasure wrote to the audit ledger: the first time such a person is asked
    about and the table has no row, the ledger is searched under their pseudonyms and the erasure's time is
    recorded, so the first approval-analytics backfill or rebuild after the upgrade pseudonymises their decisions
    as well. The one case this cannot find is an entry written under an audit signing key the deployment no longer
    holds as a verification key; keep retired keys configured, or erase such a person again. A rebuild covers the
    decisions it writes, not rows already stored: a decision an earlier rebuild settled keeps the id it was stored
    with, so a completed rebuild is not a reason to retire a key. Erase such a person again to scrub those rows, and
    retire a key only once no entry filed under it can still matter.
    Rows are kept indefinitely — a few bytes each, no content. The token is derived with the pseudonym
    salt held in the vault's metadata store, so back up and restore that store together with
    `gdpr_erased_subjects`: a record restored without its salt (a new salt is then created) no longer matches anyone
17. **Tool quota counters** (`toolQuotas`) — **permanently deleted** by the `toolQuotas`
    participant: every counter whose subject equals the erased user id. A counter holds a subject
    identifier and a count, no content, and expires on its own an hour after its window ends. When an
    agent's `toolQuotas.subject` template derives an identifier other than the conversation's user id,
    the counters sit under that identifier and are deleted when *that* identifier is erased. The export
    carries the user's counters (tool or pool, window start, count) under `counters` in the
    `toolQuotas` section of `additionalData`, at most 1,000; past that the section says
    `"truncated": true` and the bundle reports `complete: false`
18. **Agent Health turn rows** (`agentHealthTurns`) — **permanently deleted** by the
    `agentHealthTurns` participant: every row whose user is the erased user (group member
    conversations are owned by the discussion's user, so they are included). A row holds ids,
    counts, failure classes and action names of one turn, no text. Rows also go when their
    conversation is deleted, and expire after `eddi.health.facts-retention` (90 days). Rows still
    queued on a node's health worker are covered by
    [the erasure guarantee](#the-erasure-guarantee-for-asynchronously-written-data): the health
    worker is an async writer (`agentHealthTurns`) — its queue is drained, every write is guarded,
    and the participant verifies that no row, discard marker or pending removal of the user is left;
    otherwise the step `agentHealthTurns` fails and a re-run finishes it
    ([details](agent-health.md#gdpr)). The days of the deleted rows are marked dirty so the
    daily aggregates are recomputed without the user (the cascade erases the rows of the user's
    conversations with each conversation's agent known; should their days be unreadable, that
    agent's daily aggregates are recomputed in full — they hold no personal data). Daily aggregates older than `eddi.health.facts-retention` (90 days) cannot be
    recomputed: the user's contribution to their counts stays until `eddi.health.daily-retention`
    (730 days) removes them; they hold no user id or content. The export
    carries them under `turns` in the `agentHealthTurns` section of `additionalData`, newest first,
    at most 10,000; past that the section says `"truncated": true`. See [Agent Health](agent-health.md#gdpr)
19. **Configuration change history** (`configChanges`) — **pseudonymized**, not deleted, by the
    `configChanges` participant: every row whose actor is the erased user names the keyed pseudonym
    instead, and loses its note, the text the person wrote. What was changed, when and how stays,
    because it describes the configuration, not the person. The rows `system` and `anonymous` wrote
    name no person and are never touched. A configuration write that was already under way when the
    erasure ran checks the erased-subject record after it stores its row and pseudonymizes that row
    itself. The check is measured from when the write was admitted (its request, or its MCP or dynamic-agent tool
    call, carried into the cascade and across EDDI's internal calls), not from the row's own time,
    so a write admitted before the erasure is scrubbed even when its row lands after the erasure
    finished; a write admitted after the time the erasure records just before its participants run
    is the user acting again and its check keeps it — though the participant's pass has no time
    cutoff, so such a row that lands before the pass reaches it is pseudonymized and loses its note
    all the same. A dynamic agent's writes are admitted when its tool call begins, before it reads
    anything. The check compares times to the millisecond with no skew allowance (see Clocks
    below). One row escapes and keeps the name and the note until the
    erasure is run again: a row whose rewrite failed (counted in
    `eddi_config_changes_erasure_check_failures_total` and logged at error with the row's id).
    Re-run the erasure once the store has recovered: it rewrites every row the user wrote. The export carries the rows the user wrote
    under `changes` in the `configChanges` section of `additionalData`, newest first, at most
    10,000; past that the section says `"truncated": true`. During a rolling upgrade a node of the
    previous release has no `configChanges` participant: re-run such an erasure once every node is
    upgraded. See [Configuration change history](config-change-history.md)

    **Who saved a version** — an agent or workflow version records its writer (`savedBy`) as a keyed
    one-way token of the user id from the start, never the id, so these documents and their exports
    hold nothing an erasure would have to rewrite. See
    [Connections](connections.md#who-may-build-agents-that-use-them).

    **Configuration ownership** (`configurationOwnership`) — **pseudonymized** the same way, by the
    `configurationOwnership` participant, so that a configuration's descriptor does not undo what the
    change log just did: on every configuration descriptor, current and historic versions and
    soft-deleted ones alike, on MongoDB (`descriptors`, `descriptors.history`) and PostgreSQL
    (`resources`, `resources_history`), the erased user as `ownerId`, as a personal space
    (`spaceId` `user:<id>` becomes `user:<pseudonym>`), as the subject of a share and as the person
    who granted one is replaced by the keyed pseudonym the change log uses, and `accessIndex` is
    rebuilt from the result. The configuration stays, and so does everyone else's access to it:
    administrators still read, edit and deploy it, a team resource stays in its team space, a shared
    or published one stays shared or published. Only the erased user's own access ends. Rows are
    rewritten in place, with no new version and no change-log row, and each only while it still
    holds what the pass read. The pass looks the rows up again until a round rewrites nothing, so a
    row written while it runs is rewritten when a later look-up sees it; after five rounds that still
    found work the step fails (`configurationOwnership` in `failedSteps`) and the erasure is to be
    re-run. Every other write of a descriptor (an edit, a rename, a share, a revoke, a delete) is
    likewise stored only on top of the row it read, and is worked out again when that row has
    changed, so one that started from a copy read before the rewrite cannot put the name back, on a
    current or a historic version. One exception, on MongoDB only: a save of a new version writes
    the archive copy of the old one and the new current row without a transaction. If the erasure
    rewrote the row in between, the save replaces the outdated copy with a second write; a server
    that dies, or a database error, before that write leaves the name in the historic version. Run
    the erasure again: it rewrites historic versions too. What the pass cannot rule out is a **new** reference: a
    configuration created for, or newly shared with, the erased user after its last look-up keeps the
    name even when the erasure reports success. Erase while the user can no longer sign in, or run
    the erasure again afterwards: a
    repeat rewrites what it finds. The count is `additionalDeleted.configurationOwnership`.

    **Conversation descriptors without a memory** (`strandedConversationDescriptors`) — **permanently
    deleted**: a delete that stopped half-way in an earlier release could leave the descriptor of a
    conversation. Current and soft-deleted descriptors are deleted when they name the erased user as
    the user of the conversation and no memory is stored for it. While there is a memory, the
    memory decides whose conversation it is. A conversation of somebody else that the user only
    created or can read stays.

    **Agent test runs** (`agentTestRuns`) — **pseudonymized**: a run that names the erased user as
    the one who started or cancelled it names the keyed pseudonym instead. Its results describe the
    agent and stay. A run of theirs that is still executing is stopped (`ABORTED`), because its node
    would otherwise write the name back; its test conversations are still deleted, unless the run was
    asked to keep them. A run somebody else started and the user is cancelling at
    that moment ends normally, with the pseudonym.

    **Spending-control changes** (`spendControlChanges`) — **pseudonymized**: the user as proposer or
    decider is replaced by the pseudonym, and the reason or note they wrote is removed. A proposal of
    theirs that nobody decided yet is withdrawn; somebody else can file it again. Somebody else's
    proposal that only carries the user's name as the last one to save the price catalog keeps
    waiting. An approval that is being applied at that moment records its result with the pseudonym.
    **While servers are being upgraded**, a server of the previous version can write back a change it had
    read before the erasure, with the name in it. Finish the upgrade on all servers, then repeat
    every erasure made during it.

    **Version 5 user data** (`legacyProperties`, MongoDB only) — **permanently deleted**: the user's
    documents in `properties` and in its backup `properties_migrated_v6`. Documents there that name no
    user cannot be matched to anybody; a line in `notices` says how many there are.
20. **Agent Health session outcomes** (`agentHealthOutcomes`) — **permanently deleted** by the
    `agentHealthOutcomes` participant: every session row whose user is the erased user. A row holds
    the conversation id, session number, agent and version, origin, times, counts, the session's
    outcome and its evidence, and the action names of its last turn — no text. Rows also go when
    their conversation is deleted, together with the conversation's pending rating mark (a
    conversation id and a time a graceful shutdown kept for the next outcome pass), which the
    delete's verification counts too; a shutdown never keeps a mark of a tombstoned conversation,
    and its write is drained like an evaluation. Rows expire with the turn rows
    (`eddi.health.facts-retention`).
    They are derived from turn rows, which the erasure deletes too, and are guarded by
    [the erasure guarantee](#the-erasure-guarantee-for-asynchronously-written-data) as rows of
    the same async writer (`agentHealthTurns`): the outcome evaluations in flight are drained,
    every write is guarded, and the participant verifies that no session or pending removal of the
    user is left; otherwise the step `agentHealthOutcomes` fails and a re-run finishes it. The export carries
    them under `sessions` in the `agentHealthOutcomes` section of `additionalData`, newest first, at
    most 10,000; past that the section says `"truncated": true`. Turn and session rows also carry the
    agent's **business references** (`refs`, e.g. `orderId=A-123`, or a salted hash when the agent sets
    `healthConfig.hashRefs`), exported with them
20. **Agent Health business events** (`agentHealthEvents`) — **permanently deleted** by the
    `agentHealthEvents` participant: every event an external system reported through a
    `health-outcomes` webhook target that was **matched** to one of the user's sessions (a matched
    event carries the session's user). An event holds the integration id, agent, event type, the
    business reference in its stored form (plain, or a salted hash), an optional number and times — no
    text. An event that matched nothing names no user; it can no longer match once the erasure deleted
    the user's conversations and sessions, and is deleted when `eddi.health.event-match-window` (72 h)
    passes. Events are rows of the `agentHealthTurns` async writer of the
    [erasure guarantee](#the-erasure-guarantee-for-asynchronously-written-data): the erasure waits
    for the matches and ingests in flight, a match is not written for a tombstoned user or
    conversation, a match written while the erasure starts is deleted again, and the step verifies
    with a committed count that no event of the user is left. Events naming a deleted conversation
    (pending ones too) go with it, verified the same way. A pending event that names only a business
    reference names no user and is **not** removed by the erasure: with an agent that does not hash
    references, its plain value (e.g. an order id) stays stored until it matches — it can no longer
    match the erased user's sessions — or the 72 h match window ends. A sessions export of Agent
    Health checks each row against the tombstones at most 1 second before handing it to the response
    stream, so it withholds the rows of an erased user it read before the erasure; a row handed on
    within that second after the erasure began, or still in the response buffer, is not recalled.
    Events expire with the turn rows. The export carries them under `events` in
    the `agentHealthEvents` section, newest first, at most 10,000 ([details](agent-health.md#business-outcomes))
21. **Document spend counters** (`documentSpend`) — **permanently deleted** by the `documentSpend`
    participant: every daily bucket of document spend (UTC day, dollars, number of calls) kept under the
    erased user id, the id exactly as the conversation carries it. A bucket holds no content. Old
    buckets are deleted when the store next writes a charge, after
    `eddi.documents.spend.retention-days` (35); MongoDB also has a TTL index that removes them on its
    own, PostgreSQL has none, so while no charge is written an old bucket stays and is still exported.
    A charge that a counter could not take yet waits in the `spend_outbox` collection or table; erasure
    deletes the user's waiting daily charges and removes the user id from tenant charges attributed to
    them, which keep their amount because the tenant still owes it. The export lists both under
    `pendingCharges`. Team buckets hold a team space id
    and amounts, no user id, and are kept. Document buckets (one per document and UTC day, counting the
    summary jobs started for it) hold the document's storage reference and a count, no user id, and
    are kept until the retention removes them.
    Charges are written by turns that read documents and by a sweep that posts the waiting ones, on any
    node, so they take part in [the erasure guarantee](#the-erasure-guarantee-for-asynchronously-written-data):
    the erasure waits for charges being written, and one that a node still holds in memory is checked
    against the erasure before it is written. For an erased user the daily charge is dropped and the
    tenant's charge is counted without the user id. While the tombstones cannot be read, a user's charge
    waits and is not dropped.
    Background summary jobs charge the buckets; a job still running when the user is erased could write
    a new bucket for the erased id, so those jobs have their own participant (`documentJobs`) that
    stops them first (a stray bucket is removed by the retention: by the TTL index on MongoDB, on PostgreSQL by the next charge for the same subject or by the periodic global sweep, so one that expires just after a sweep can stay until the next).
    The export carries the user's
    buckets under `days` in the `documentSpend` section of `additionalData`, at most 1,000; past that the
    section says `"truncated": true`
20. **Background document jobs** (`documentJobs`) — **cancelled, then permanently deleted** by the
    `documentJobs` participant. A job holds the owner snapshot it acts as (user id, teams, tenant) and
    the id of the user who requested it. Before the cascade, the participant's in-flight stop cancels
    every queued and running job the user acts as or requested; the cancel is a write to the shared job
    record, so a runner on **any** node stops at its next heartbeat, which only succeeds while the job is
    still running (no cluster broadcast is needed). After the cascade it cancels again, then deletes every
    job row the user acts as or requested — finished ones included — and returns their number. Jobs on
    the user's conversation files mostly go earlier: the cascade deletes the files, and with each file its
    jobs. It also deletes the user's daily page counts (`eddi.documents.processing.max-pages-per-user-per-day`),
    which count in the same number. The jobs go first, then the counts, and a running job checks after each charge that its own job still exists, taking the charge back (it never creates a row) when it does not, so an in-flight run cannot bring an erased user's count back; for the moment between its charge and the refund a row can exist. The counts carry their day and the sweeper prunes those older than 7 days; a rollback to a release without this ledger leaves the `document_job_pages` rows unpruned and outside erasure until they are dropped by hand. Nothing requests a job yet in this release. The export lists the
    user's daily page counts under `pagesProcessedPerDay`, and the user's jobs under `jobs` in the
    `documentJobs` section of `additionalData` — state, stages, pages done, cost, attempts, the reason a
    job ended and its timestamps, and the teams of jobs that act as the user — never a storage reference
    or an owner key; at most 1,000, past that the section says `"truncated": true`
21. **The personal document library** (`libraryDocuments`) — **permanently deleted** by the
    `libraryDocuments` participant, after the conversation cascade. A file saved to a user's library
    belongs to the library, not to the conversation it was uploaded to, so the cascade does not reach it;
    the participant finds the library by the owner key derived from the user id alone (no conversation
    lookup) and deletes every document, soft-removed ones included, with its derived views (text
    parts, images, slices), the grants that let conversations read it and the library's quota
    reservations, and returns the number of documents. Each deletion is announced, which removes the
    document's background jobs (`documentJobs` also deletes the user's job records itself), its memory card (cards are user memories, so the memory erasure has
    usually removed them already) and its cached structure. The participant has no in-flight work of its
    own: document jobs are stopped by `documentJobs`. The export lists the user's documents, removed ones
    included, under `documents` in the `libraryDocuments` section of `additionalData` — qualified name,
    title, file name, type, size, pages, scope (`self` / `global`), saved, last opened, removed, retention —
    with their derived views as `derivedViews`, one line per kind (`kind`, `count`, `totalBytes`):
    **metadata only, never the bytes**, a storage reference, an owner key or an agent id; at most 1,000
    documents, past that the section says `"truncated": true`. They are listed in the order of their
    internal references, not of use, so that a document opened during the export is neither missed nor
    listed twice. The documents themselves are downloaded
    through the library, not through the export. A removed one cannot be downloaded (`404`) until it is
    restored (`POST /documentlibrary/documents/{ref}/restore`), which is possible only while it is in the
    removal grace period
22. **Library bytes still pending in a blob backend** (`libraryPendingBlobDeletes`) — **a failed step
    while any are pending**. When a blob backend cannot delete an object at once, the record is gone but a
    tombstone remains, and the store's sweep retries the deletion (after other writes and deletes, and
    hourly from the [`document-library-reaper`](scheduling.md#document-library-reaper)). This participant runs after
    `libraryDocuments` and checks how many of the user's library objects still await deletion. If any
    do, the step **fails**, exactly as the `attachments` step does for a conversation's pending blobs:
    `failedSteps` names `libraryPendingBlobDeletes` and the erasure is **not** `complete`. It normally
    also carries a notice saying the sweeper retries them; the notice is left out when the pending count
    cannot be read at that moment. Re-run the erasure once the sweep has finished; it then
    reports `0` and completes
23. **Document index chunks** (`documentIndexChunks`) — **permanently deleted**. The chunks of a
    document in a document index ([rag.md](rag.md#indexing-and-semantic-search)) go with the document:
    when a file is deleted — by the cascade, with the user's conversations, by `libraryDocuments` or by `teamDocumentsDeleted` — its
    chunks are deleted from every document index by the file's reference, whatever owner they were written
    under. A delete an index refuses at that moment is retried in the background a few times and then
    logged as an error; the [document job sweeper](scheduling.md#document-job-sweeper) goes on trying as long
    as a job record of the file exists (erasing the user deletes the records). It does not fail the step that deleted the file. The
    `documentIndexChunks` participant runs after `libraryDocuments` and is the safety net for the personal
    library: in every RAG configuration flagged `documentIndex` it deletes every chunk whose `sourceKey` is
    the user's personal `doclib|<ownerKey>`, whatever a missed delete left there, and returns the
    number of indexes it swept (a vector store does not count what a delete removed). An index that cannot
    be listed or swept fails the step rather than reporting an erasure that did not happen. Retained team
    documents keep their chunks. Index jobs are document jobs, which `documentJobs` stops first. The
    export carries no section: a chunk is a derived copy of a document's text, and the documents are
    exported with their own data.

#### Documents added to a team's library

A document a person adds to a [team's library](workspaces.md#team-document-libraries) belongs to the team. What an
erasure does with it is the operator's decision, and it has **no default**: with
`eddi.documents.team-library.enabled=true`, EDDI does not start until
`eddi.documents.team-library.on-contributor-erasure` is one of

| Value | What an erasure does | In the result |
| --- | --- | --- |
| `keep` (**recommended**) | The document and everything derived from it stay with the team. The person is replaced by their erasure pseudonym as the contributor | `additionalDeleted.teamDocumentsRetained` counts the documents, and `reviewItems` lists each one |
| `delete` | Every document the person added to any team is permanently deleted, soft-removed ones included, with everything derived from it, its jobs and the grants on it | `additionalDeleted.teamDocumentsDeleted` counts them |

**Why `keep` is recommended.** A handbook or a contract does not stop being the team's because the person who
uploaded it is gone, and `delete` cannot be undone. The price of `keep` is work: a kept document can still be
*about* the person — their CV, a letter to them — and its title or file name can name them. So an erasure under
`keep` is finished only when somebody has looked at every line of `reviewItems` and removed the documents that hold
the person's data (`DELETE /documentlibrary/documents/{ref}?team=…` as an administrator; it is purged after the
grace period).

In both cases the person also goes from documents **other people** added: as the approver, as the one a document
was added for, and as the uploader recorded on the file and its views. These are not counted or listed.

- **Repeatable.** A second erasure under `keep` counts and lists the same documents again, found by the pseudonym.
  After the audit signing key was rotated the pseudonym is a new one, and documents of earlier erasures are no longer listed.
  Changing the value to `delete` and erasing again also deletes what an earlier erasure kept, within the same limit.
- **Partial failure.** Under `delete`, a document that cannot be deleted, whose bytes still wait in a blob
  backend, or whose jobs cannot be removed makes `teamDocumentsDeleted` a failed step; the others are deleted all the
  same. Retry the erasure. Bytes and jobs still owed are recorded as pending removals, so every retry keeps failing
  (`teamDocumentsDeleted`, `asyncWritePending`) until they are gone; nothing is removed while the document itself
  is still there. EDDI also retries them by itself every five
  minutes.
- **Background jobs** the person started or requested on a team's document are cancelled and deleted
  (`documentJobs`); under `delete`, so are other members' jobs on the deleted document.
- **Feature switched off.** Documents left in a library are still erased. Without the property the step
  `teamDocuments` fails, and says so, when the person added any.
- **Not exported.** The export does not list documents a person gave to a team.

#### The erasure guarantee for asynchronously written data

Some per-user rows are written from a background queue, after the turn or request
that produced them: alert events (an `OUTPUT_MATCH` value, a rating comment
excerpt), and any other *async erasure writer* that joins the same mechanism. Such a
row, queued before an erasure, used to be able to reach the store after the erasure
had deleted everything — an erasure reported complete, followed seconds later by
the data it had removed. For these rows the erasure now gives a **guarantee**:

> `complete: true` means no guarded row of the user exists **and none can be written
> later**. When that cannot be ensured, a step fails — the erasure is never reported
> complete while a late write is still possible. Every such failure is retryable:
> re-running the erasure finishes it. The exceptions are listed, exactly, under
> [Residual limits](#residual-limits-of-the-erasure-guarantee) below.

How it holds:

1. **Tombstones first.** Before the first stop or delete, the erasure writes a durable
   tombstone of the user and one of each of their conversations
   (`erasuretombstones` / `erasure_tombstones`). The user is recorded as an HMAC of
   the SHA-256 the cluster stop carries — never the id, and never a plain hash anyone
   with a list of e-mail addresses could recompute (see
   [The tombstone key](#the-tombstone-key)). Conversations are recorded by id. A
   tombstone is kept for `eddi.gdpr.tombstone-retention` (default `400d`), longer
   than any guarded data can still arrive (alert events live 90 days), **counted from
   the completion of the erasure**: when the verification ends, each tombstone must
   still be valid for a minute plus `eddi.gdpr.tombstone-clock-skew` beyond (another
   node's or the database's clock may be ahead), checked and written again in chunks
   of 100, each renewal within that minute; a renewal that fails or lands later fails the conversation (or the user's
   last check) too, since it could not confirm the tombstone held without a gap. One that expired
   while its erasure ran fails that conversation (or the user's last check,
   `asyncWritePending`) for a re-run, because a write could have passed in between.
   Writing the user's tombstone again moves its cutoff to the completion, so a write
   of the user's content captured while the erasure ran is refused when it is checked
   after the erasure completed (a row already written by then is the erasure's own
   delete's to remove). A tombstone
   that cannot be written fails the step `erasureTombstone`. On MongoDB every read
   and write of these collections goes to the primary with majority read and write
   concern, named explicitly rather than left to the client default: a lagging secondary must never
   answer "not erased".
2. **Guarded writes.** A writer asks before writing (`beforeWrite`) and does not store
   the row — an alert then fires without its value or excerpt — when the row's
   conversation is tombstoned, or its user is tombstoned and the content was
   captured before the erasure. "Before" means up to `eddi.gdpr.tombstone-clock-skew`
   (default `5m`) after the later of two clocks: the erasing node's, and the
   database's own clock when it stored the tombstone. Content captured later is new
   activity of a reused id and is stored. Right after writing the writer asks again
   (`afterWrite`): if an erasure started in between, the row removes itself; if that
   removal fails, a durable **pending removal** is recorded
   (`erasurependingremovals` / `erasure_pending_removals`) and retried every five
   minutes. Tombstones that cannot be read count as present (fail closed). There is
   no cache: a cached "not erased" is exactly what would let a late write through.
3. **Drain barrier.** After the stop, each node waits until the work its async
   writers had queued *before the tombstones existed* has been written (at most
   `eddi.gdpr.drain-timeout`, default `30s`, for all writers together). Work queued
   later sees the tombstones. Only the guarded **write** is waited for: an alert's
   Slack or webhook delivery runs on a separate stage, so a slow webhook does not
   occupy the drain barrier. (A backlog of alert evaluation and storage work — an
   alert storm — still can: the barrier waits for every queued write.) A send already
   in progress can still delay the later redaction, which waits until that send's
   short claim on the event is released or expires (bounded; see
   [Alerts](alerts.md)). On the node running the erasure a writer that does
   not drain in time fails the step `asyncWriteDrain`; every other node drains while
   answering the cluster stop (`gdpr-stop`) and confirms it with `drained: true` — a
   node that does not answer, reports a timeout, or answers without that
   confirmation (a node of an older release during a rolling upgrade) fails
   `clusterStop`. So does a reply whose `stopSteps` lack one of the erasing node's
   own stop steps.
4. **Delete, then verify.** The writer's participant deletes the user's rows and then
   checks — on MongoDB again from the primary — that none is left and no pending
   removal of the user remains; otherwise its step fails (`alerts` for alert events,
   `agentHealthTurns` for Agent Health turn rows, `agentHealthOutcomes` for their session
   outcomes).
   Two checks do not depend on a participant at all. Before the conversations are
   deleted, every writer's rows *of the user's conversations* are deleted and counted
   (`asyncWriteConversations`), which reaches a row that names a conversation but not
   the user; a failure keeps the conversations, which is how a re-run finds them. And
   last, no pending removal of the user may be left, **whatever writer recorded it**
   (`asyncWritePending`) — one of a writer without a participant, or of one no longer
   deployed, keeps the erasure failed rather than being overlooked. For a long-term
   memory a turn still owed, `userMemoriesResweep` fails as well. A re-run first
   retries the pending removals, so it completes once the store accepts the removal.

**How long an erasure can take.** The barrier adds at most one drain timeout on the
erasing node, and in cluster mode the stop waits `eddi.cluster.gdpr-stop-timeout`
plus the drain timeout for the other nodes: with the defaults an erasure can take
about **70 seconds** longer than the deletes themselves when a node is slow
(normally it adds milliseconds). A REST or MCP client calling
`DELETE /admin/gdpr/{userId}` should allow for that in its timeout.

The same holds for an **explicit, permanent conversation delete**
(`DELETE /conversationstore/conversations/{id}?deletePermanently=true`): the
conversation is tombstoned, every node drains (the `erasure-drain` cluster RPC),
the conversation's async-written rows — alert values **and rating comment
excerpts** — are removed and verified, and no pending removal of the conversation
may be left, of any writer — all before anything else of the conversation is
deleted. If any of it fails, the delete fails with an error naming the cause and
**nothing else is deleted**, so retrying the same delete finishes it. The excerpt
goes although the rating it was copied from may outlive the conversation: the alert
copy is conversation content, and the write side already refuses it once the
conversation is tombstoned.

The **retention sweep** of ended conversations
(`deleteEndedConversationsOnceOlderThanDays`, and the endpoint behind it) gives every
conversation it deletes the same guarantee, in one pass: it first decides what goes,
then tombstones all of it in one write, drains every node **once**, deletes and
verifies each conversation's async-written rows, and only then deletes. A
conversation the guarantee could not be given for is kept, whole, for the next run
(an ERROR names the cause). An orphaned snapshot — one with no descriptor at all —
is covered too: it has no age to go by, so "ended long ago, nothing can still be
queued" would not hold for it.

A purge service built without the guard (only a test can build one) refuses every
permanent delete instead of deleting without the guarantee.

**Not covered, by design.**

- **Agent-test conversations** (the test runner's cleanup) are purged without the
  barrier and without tombstones: their user is the synthetic
  `agent-test:<runId>:…` id, no person, and a cluster-wide drain plus a 400-day
  tombstone per test conversation would tie every test run to the slowest node.
- A soft delete keeps the conversation and is no erasure.

##### The tombstone key

The user part of a tombstone is HMAC-SHA256 of the user id's SHA-256 under a
deployment key:

- **With the secrets vault configured** (`EDDI_VAULT_MASTER_KEY`), the key is derived
  (HKDF, label `eddi-gdpr-erasure-tombstone-key|v1`) from the vault's deployment key,
  which is stored only wrapped by the master key and survives a KEK rotation. It is
  never stored. A dump of the database alone — without the master key — cannot be
  used to test whether a given e-mail address was erased.
- **Without a vault**, the key is a random salt stored in the tombstone store's own
  meta table (`erasuremeta` / `erasure_meta`). That protects a copy of the tombstone
  table on its own, **not** a dump of the whole database: whoever holds both the
  salt row and the tombstones can test candidate addresses.

In both modes the first node to use the key records a check value
(`tombstone-key-check`), and every node compares its key with it. A key that
changed — a vault configured or removed after tombstones were written, a lost or
restored salt row, a restored vault metadata store from another deployment — would
make every existing tombstone silently stop matching. Instead the guard **fails
closed**: guarded writes are skipped (alerts fire without values or excerpts),
erasures and permanent conversation deletes fail, an ERROR names the cause, and
`eddi_gdpr_guard_key_mismatch_total` rises. A running node re-checks the key it
holds against the stored check value on every use, so a node that started with the
old key stops using it as soon as the stored value names another one, and fails
closed with the rest. That re-check only reads while a check value is stored. When
the row is **absent** — deleted while the node runs — the node resolves its key
again and writes its own (old) check value back; that is why the reset below stops
every node before the row is deleted.

**The operator action.** Restore the vault master key and metadata, or the salt row,
that were in use; the guard recovers on its own. A replaced vault checksum key —
`adopt-master-key` after a lost master key answers `checksumKeyReset: true` and says
so — changes the tombstone key too, so it lands here as well.

Only if the old key is gone for good, adopt a new one — and treat it as a recovery,
not a one-row fix, because the key does more than match tombstones: it also names
the **rating comment excerpts** that alerts store under a keyed rater subject
(`k1:…`). Under a new key, `subjectKey(userId)` changes and those stored subjects do
not, so a later erasure of such a rater would blank and count the new subject and
miss the old excerpts, even with every queue empty. So:

1. **Quiesce the guarded writers**: stop every node (or scale to zero). A node left
   running with the old key would write rows under it, or write its check value back.
2. **Clear what the old key names.** Blank the comment excerpt and the subject of
   every alert event whose subject starts with `k1:` (MongoDB: `alertevents`,
   `subjectUserId`; PostgreSQL: `alert_events`, `subject_user_id`) — they cannot be
   attributed to anyone any more, and a later erasure could not find them. Rows that
   store a plain user id (an `OUTPUT_MATCH` value) are not affected.
3. **Delete the `tombstone-key-check` row** (`erasuremeta` / `erasure_meta`), then
   start the nodes. The first one records the new key's check value and every other
   node adopts it.
4. **Re-run the erasures** made since the key changed. Tombstones written under the
   old key no longer match: a write queued for one of those users, or captured
   before one of those erasures, is not refused by the new key. Conversation
   tombstones are not keyed and keep working.

##### Residual limits of the erasure guarantee

Each of these is a precise edge, and each either surfaces as a failure or is the
consequence of a deployment condition the guarantee states it relies on:

1. **A node outside the cluster's presence view.** The barrier reaches the members of
   the presence view read when the erasure starts. A node that is running but cut
   off from NATS is not among them; work it queued before the erasure writes after
   the tombstones, so its `afterWrite` removes the row again — or leaves a pending
   removal, retried every five minutes and failing every re-run until it is gone. In
   that window, after the erasure has answered, the row exists. (A crashed node stays
   in the presence view until its entry expires — three times
   `eddi.cluster.presence.interval`, 30 seconds by default — and until then every
   erasure fails `clusterStop` and every permanent conversation delete fails,
   including the retention sweep's: a failure, not a leak, because a node that does
   not answer cannot be told apart from one that is cut off and still writing. Retry
   once the entry has expired; a node that shuts down cleanly leaves presence at
   once. The nodes are matched by id: a replacement pod with a new name answers, but
   does not stand in for the old one, so during a rolling restart erasures and
   permanent deletes fail — and user erasures keep the conversation snapshots — until
   the old pod's entry is gone.)
2. **A row that could neither be removed nor recorded.** If `afterWrite` finds its row
   erased, cannot remove it, and also cannot record the pending removal (the store
   is down for both), the row stays: ERROR log, `eddi_gdpr_guard_pending_removals_total{outcome="record_failed"}`.
   On a node the barrier reached, the erasure's own delete runs after that write and
   still removes and counts the row. On a node cut off from NATS (limit 1) nothing
   records it, so no re-run is *blocked* by it — but a re-run still finds it: the
   writer's participant deletes the user's rows directly (alerts by the stored
   subject) and the conversation step deletes the rows of the user's conversations,
   then both verify. So when `record_failed` rises, **re-run the erasure once the
   database has recovered**; otherwise the row stays until the writer's retention
   deletes it. `record_failed` should be zero.
3. **Clocks.** The time-based half of a user tombstone ("captured before the
   erasure") assumes node clocks agree within `eddi.gdpr.tombstone-clock-skew` (5
   minutes) — run NTP on every node and the database. The database's own write time
   is used as well, so a single slow erasing node cannot move the cut-off back; a
   *writer* whose clock runs more than the skew ahead could still stamp content
   captured before the erasure as after it. Conversation tombstones have no time
   component and do not depend on clocks at all. The configuration change history's
   own check (a write under way during the erasure scrubbing its row) allows **no**
   skew: it compares the write's admission time with the erasure time to the
   millisecond, so a writer whose clock runs ahead of the erasing node can leave the
   person's name and note on that row until the erasure is run again.
4. **Rolling upgrades.** A node of an older release does not drain, or does not run
   every stop step the erasing node runs (it does not list it in `stopSteps`), and
   the erasing node then reports `clusterStop` failed — a failure, re-run after the
   rollout. An
   erasure **coordinated** by an older node writes no tombstones at all, so the late
   writes of the new nodes are not guarded; the new nodes still stop and drain, but
   answer that `gdpr-stop` with an error (and a WARN), which the older coordinator
   records as an incomplete cluster stop — so it is reported failed, not complete.
   Likewise an erasure coordinated by a node that writes tombstones but lacks one of
   the new nodes' stop steps (a release before `logBuffer`): the `gdpr-stop` request
   lists the erasing node's own steps, and a node that runs one the list lacks answers
   with an error, because the erasing node's own copy (its log buffer) is not rewritten.
   What stays unguarded is the window between such an erasure and its re-run.
   A store the older release does not know is a gap of its own: an erasure or
   permanent delete coordinated by a release without Agent Health session outcomes
   (`agentHealthOutcomes`) does not run their participant, so the outcome rows the
   new nodes wrote are not deleted or counted by it — and that erasure can still
   report complete. The same holds after a rollback to such a release with the new
   data left in place. **Upgraded nodes complete it on their own:** the erasure
   and the permanent delete both delete the conversations, and the daily Agent
   Health orphan sweep's full scan walks every conversation that has session
   outcomes, from a position kept in the database and shared by the cluster, and
   removes the rows (sessions, turn rows, pending rating marks) of every
   conversation that no longer exists — idempotently, at most
   `eddi.health.orphan-sweep-max` per run, and never on an unanswered existence
   check (see [Agent Health → Retention](agent-health.md#retention)). It needs no
   record from the older node: the erased-subject record keeps one-way tokens and
   cannot be listed, and a returning user's newer conversations still exist, so
   they are never touched. What remains is the delay: the rows stay until the scan
   reaches them — about (conversations with sessions ÷
   `eddi.health.orphan-sweep-max`) days. That is an estimate, not a deadline: the
   scan runs once a day, a failed run or an unanswered existence check delays it
   further, and the retention, which is the outer bound, deletes only rows whose
   UTC day is *before* its cutoff, so a row can outlive
   `eddi.health.facts-retention` by a day or two even when every run succeeds,
   and longer when the retention run fails. The older node's "complete" was premature
   for that long. Re-running such an erasure on an upgraded node removes the
   user's sessions and turn rows at once. A pending rating mark is the exception:
   it carries no user id, so the re-run cannot find it, and once the
   conversation's last session is gone the scan cannot either. It is removed when
   a later outcome pass replays it — which marks no session, since the
   conversation is gone — and it holds only the conversation id and a time.
   **Upgrade every node before relying on the guarantee**, and re-run erasures
   made during the rollout (or after such a rollback) on an upgraded node where
   they must complete immediately. The same applies to the spend outbox: an erasure
   coordinated by a release without it neither deletes nor exports the charges still
   queued there, so finish the rollout before erasing, and before a rollback let the
   outbox drain. It applies to agent test runs, spending-control changes and
   version 5 user data, too: an erasure handled by a node of a release without their erasure leaves all three as
   they are, and such a node can write a spending-control change it read before an erasure back with the
   person's name. **Repeat every erasure made during the upgrade once all nodes run the new release.**
   **Before you upgrade the first node, start no more agent test runs and wait until the running ones have ended**
   (status `RUNNING` in the list of an agent's runs). Start new ones only when all nodes run the new release. An erasure stops a run of the person's and
   remembers on its record that the run's test conversations still have to be deleted. When a test run
   ends on a node of an older release, that node removes the agent's oldest run records beyond
   `eddi.agent-tests.max-runs-per-agent` without looking at this. The test conversations of a removed record stay,
   and a repeated erasure does not find them: they carry the user id `agent-test:<runId>:…`, not the person's.
   They hold the messages of the test suite and the agent's answers. List them in the
   database: MongoDB `db.conversationmemories.find({userId: /^agent-test:/}, {userId: 1})`, PostgreSQL
   `SELECT id, data->>'userId' FROM conversation_memories WHERE data->>'userId' LIKE 'agent-test:%'`. Then, in this
   order:
   1. As an administrator, ask `GET /agenttests/runs/{runId}` for each run. Only `404` means that the record is gone.
      With any other answer (`200`, `403`, `500`) do not delete the run's conversations.
   2. **A `404` alone is not enough.** A run started with `keepConversations: true` keeps its conversations on purpose.
      Only the run record holds that choice, and it is removed like any other when the agent has newer runs. The
      conversation itself shows that it belongs to a test (its user id starts with `agent-test:` and the run id), of
      which agent and from when, but not whether it was to be kept. The time does not tell, either: a run during the
      upgrade can have kept its conversations. So ask the people who started the tests, and look at the scripts that start
      them (`keepConversations` in the body of `POST /agenttests/runs`). **Delete only the conversations of runs for which
      they confirm that nothing was to be kept. Leave all others where they are.**
   3. Delete the confirmed ones with `DELETE /conversationstore/conversations/{conversationId}` first. It ends and hides the
      conversation, but its data stays in the database until the retention period for ended conversations is over
      (`eddi.conversations.deleteEndedConversationsOnceOlderThanDays`, 365 days unless changed, counted from the last
      interaction). An old conversation can therefore be deleted for good by the next clean-up. No button or endpoint
      brings a hidden conversation back.
   4. When nobody misses them, repeat the call with `?deletePermanently=true`. This cannot be undone.

   **Before a rollback, let the clean-up of closed test runs finish.** A node of a release without this clean-up
   does not know that the conversations of a run closed by an erasure, or of a run that could not delete them itself,
   still have to be deleted, so they would stay. Start
   no more test runs, wait until the running ones have ended, and then until no run says
   `"conversationCleanup": "PENDING"`. The field is in `GET /agenttests/runs/{runId}` and in the list of an agent's runs.
   For all runs at once, count them in the database: MongoDB
   `db.agenttestruns.countDocuments({conversationCleanup: "PENDING"})`, PostgreSQL
   `SELECT count(*) FROM resources WHERE collection_name = 'agenttestruns' AND data->>'conversationCleanup' = 'PENDING'`.
   If the count does not go down within an hour, the log of the nodes says for which run the delete fails and why. After a
   rollback that did not wait, start a node of this release again: it finishes the runs whose records are still stored.

**For a new async writer** (an `AsyncErasureWriter` bean — alerts, Agent Health,
document spend, evidence sheet creation, [Teams feedback](teams-integration.md) and the
[long-term memories a turn still owes](conversation-memory.md) so far; Agent Health's
covers its turn rows and its session outcomes), the contract is:

- **Queue through a `DrainBarrier`** (`barrier.execute(executor, task)`) and answer
  `awaitDrained` with `barrier.awaitDrained(timeout)`. Any executor that runs every
  task it accepts or throws `RejectedExecutionException` works, a bounded one that
  rejects included (a rejected task is never waited for). An executor that **discards
  a task silently** — a `ThreadPoolExecutor` with `DiscardPolicy` or
  `DiscardOldestPolicy` — is not supported: the dropped task stays outstanding and
  every later barrier on that node times out (a failed erasure, never a false
  "drained"). Keep the default `AbortPolicy`. Work that does not
  run on a queue — a scheduled job that writes rows derived from earlier ones — runs
  through the same barrier with a direct executor, `barrier.execute(Runnable::run,
  job)`, so a barrier waits for a job in progress. Keep anything slow (network
  sends) out of the barrier-tracked task.
- **Guard every write**: `Admission admission = ErasureGuard.beforeWrite(userId,
  conversationId, capturedAt)` before it — skip the row (or its personal part) when
  `!admission.allowed()` — and `ErasureGuard.afterWrite(name, rowId, admission,
  remover)` right after, with a remover of exactly that row. The admission carries
  the user's tombstone key and the conversation the check resolved, so the post-write
  check and a pending removal it records need no second key lookup (a key-check read
  failing in between cannot leave a removal without its user). `capturedAt` is when
  the content was captured (the turn), not when the row is written; a row derived
  from several captures passes the earliest. `afterWrite` returning `true` means
  *withhold the row* (do not deliver or use it), not that it is gone or that a retry
  is recorded: if the store fails for both, the guard logs an ERROR and counts
  `outcome="record_failed"`, and only the erasure's own delete reaches the row. A row
  written without its personal part after a refused admission is not a guarded write
  and must not pass that admission to `afterWrite`.
- **Store a user reference the erasure can find the row by**: the plain user id when
  the export needs it (Agent Health), or `ErasureGuard.subjectKey(userId)` when it
  must not be stored at all (rating excerpts).
- **Implement** `removeRow` (idempotent: a row already gone is a success),
  `eraseConversation` and `countForConversation` — they also serve the user
  erasure's per-conversation step — with verification reads that see committed
  writes (MongoDB: primary, majority read concern).
- **In the writer's `IGdprParticipant.erase`**, delete the user's rows, then call
  `ErasureGuard.verifyUserErased(name, userId, remaining)`; throwing is the failed
  step.
- `name()` is stored in pending removals and must never change; two kinds of rows
  of one feature are two writers with two names, or one writer whose row ids tell them apart (Teams feedback:
  `reply:…`, `rating:…`).

**A writer that is removed** must first have no pending removal left
(`eddi_gdpr_guard_pending_backlog`, or the `erasurependingremovals` /
`erasure_pending_removals` rows with its name). A removal recorded by a writer no
bean answers to any more can never be retried: it keeps every erasure of its user
failing `asyncWritePending` and blocks every permanent delete of its conversation,
the retention sweep's included — failing closed, since the row it names may still
exist. The recovery is by hand: delete or blank that row in the retired writer's
store (`rowId` names it), then delete the pending-removal record and re-run the
erasure.

Nothing else needs wiring: the cascade, the cluster stop, `erasure-drain`, the
retention sweep and the maintenance pass find every `AsyncErasureWriter` bean.
`AgentHealthAdoptionTest` runs a writer of Agent Health's shape (one worker, a
bounded queue, rows with the plain user id that are deleted) through all of it.

### 2. Right of Access (GDPR Art. 15) / Data Portability (Art. 20) / Right to Know (CCPA §1798.100)

```bash
curl https://your-eddi-instance/admin/gdpr/{userId}/export \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -o user-data.json
```

The export is a structured, machine-readable JSON bundle of these categories — not
yet every category EDDI erases; what it leaves out is named in `omittedCategories`
(see the note below):
- All persistent user memories, each with its Dream `assessment` (`ACCEPTED`, `CONTESTED` or
  `SUPERSEDED`) and, for a superseded one, the `supersededBy` id — Dream never deletes a
  contradicted memory, so the export holds every conflicting value it ever kept — and its
  `sourceEntryIds`: for a memory a `citeSources` Dream consolidation wrote, the ids of the
  (since deleted) memories it was built from
- Conversation outputs (the chat history as recorded in the conversation outputs), each with
  the conversation's `title` and `pinned` flag — a title derived from the user's first
  non-secret message, written by a model from it (`titleGeneration`), or set by the user.
  Titles live on the conversation descriptor, so the erasure step "Conversation
  descriptors" removes them, archived copies of soft-deleted conversations included.
  The conversation search (`GET /conversationstore/conversations/search`) matches titles
  only and keeps no index of its own, so it finds nothing of an erased user's
  conversations. Conversation properties, step data and checkpoints are **not** exported
- All managed conversation mappings (intent→conversation bindings)
- Audit processing records: conversation id, agent id, task type, duration, LLM detail and timestamp (capped at 10,000 entries; the prompt input, output and tool calls of the entry are not included)
- Attachment metadata (conversation, storage reference, file name, MIME type, size) —
  the binaries themselves are not inlined and must be fetched via the attachment
  download API
- Linked OAuth accounts (`connectionGrants`: tenant, connection, status, scopes and
  dates) — never token material
- The personal document library (`libraryDocuments`: each document's name, title, file name, type,
  size, pages, scope, saved / last opened / removed times and retention, with its derived views
  summarised per kind; soft-removed documents included; capped at 1,000) — metadata only, never the
  bytes, a storage reference or an owner key
- Agent Health turn rows of the user's conversations (`agentHealthTurns`: conversation, step,
  agent and version, origin, time, cost, tokens, duration, outcome, LLM failure classes, tool and
  guardrail counts, actions; capped at 10,000)
- Agent Health session outcomes of the user's conversations (`agentHealthOutcomes`: conversation,
  session number, agent and version, origin, start and end, turns, cost, failed turns, outcome,
  evidence, the last turn's actions; capped at 10,000)
- Conversation ratings the user gave (`conversationRatings`: conversation and step,
  agent and version, score, tags, comment, triage status and note — without the
  reviewing maintainer's identity; capped at 10,000). Processing restriction (Art. 18)
  blocks new ratings
- Configuration changes the user made (`configChanges`: resource, version, kind, time,
  origin, client, note and changeset, under `changes`; capped at 10,000)
- Descriptors of the user's conversations whose memory is gone (`strandedConversationDescriptors`: id,
  title, pin, agent name and times, under `conversations`; capped at 1,000)
- Agent test runs the user started or cancelled (`agentTestRuns`: run, suite, agent, which of the two
  (`you`), status and times, under `runs`; capped at 10,000; the other person is not named)
- Spending-control changes the user proposed or decided (`spendControlChanges`: what changed, status,
  time and their own reason or note; the other person is not named)
- Version 5 user data (`legacyProperties`, MongoDB only: the user's values from `properties` and
  `properties_migrated_v6`). Credentials are left out, and `withheldCredentials` names the fields
- HITL oversight (`hitlOversight`): audit samples of the user's conversations (redacted tool arguments) and the approval-decision
  facts of their conversations and decisions (capped at 10,000 each)
- Alerting (`alerts`): for a user who runs agents, the alert rules they created or last
  edited — id, name, times and which role — and the alert events they acknowledged —
  id, rule name, source, agent, fired and acknowledged times; for a user who chatted,
  the `OUTPUT_MATCH` values alerts stored from their conversations (`outputMatchValues`:
  value, conversation, time). No other person's identity; capped at 10,000 each.
  Erasure blanks those values and forgets the user as acknowledger and rule author
- A2A tasks the user, as a peer, created (`a2aTasks`: task and context ids, the
  message sent, the reply, state and timestamps)
- Team outcome events the user posted (`groupOutcomes`; capped at 10,000)
- Group discussions the user started (`groupConversations`: question, transcript,
  state and dates; capped at 1,000, `groupConversationsTruncated` when the cap bit),
  and the shared artifacts of those discussions (`sharedArtifacts`: content and
  revision history; capped at 1,000, `sharedArtifactsTruncated`). The attachment
  metadata above includes the discussions' files and those of their member
  conversations. A store that fails is named in `failedCategories`

**Other people's identifiers are masked in the fields below** (Art. 15(4)). A record reached by the
subject's id can name someone else, and the bundle keeps the fact that another
person was involved but not who: their id becomes `[other person]`. That covers the
approver (`decidedBy`) of a decision in the subject's conversation, the owner
(`userId`) of a conversation the subject decided in, the reviewer (`reviewedBy`) of an
audit sample, the other party of a workspace notification (the `actor` and `actorLabel`
of one the subject received, the `recipient` of one they caused), and the other human
members of a group discussion the subject started (speaker and target id and display
name in `transcript`). The subject's own id and `system:*` principals are kept, and in
a transcript so are the engine's own speakers, `system` and `user` (the starter's
question), unless a human member was recorded under that id. Where the engine wrote a
member's name into its own entry — a timed-out human turn's skip reason, a human task's
*"Not reworked: … is assigned to a human (…)"* note, the display name of a note about a
member's failed task — the name is masked with that member. In a transcript the rule fails closed: an id stays
only if the stored discussion itself recorded it as an agent at the time — it started
a member conversation for it, recruited or created it, or added it as a dynamic
member of a non-human type — and every other id is masked. The group's *current*
configuration can only add masks (its `HUMAN` members are always masked); it is never
taken as proof that an id is an agent, because an id that was a human member during
the discussion may be listed as an agent today. Human evidence wins over agent
evidence in every entry: an id is masked throughout if the configuration lists it as
human, the discussion recorded a human turn for it (paused for one or skipped one),
or one of its entries is a human contribution or a timed-out human turn — even if a
later continuation started a member conversation for the same id. So an agent that
never got a member conversation (one that was only ever skipped, say) reads
`[other person]` too. **Exports of discussions created before this version show their
agents as `[other person]` as well:** those discussions carry no record of their human
members, and a human turn written as an opinion or a vote left no other trace, so agent
evidence is not trusted for them and every id except the subject's own (and
`system:*` and the engine's own speakers) is masked. **Free text is not masked by this
rule:** the `message` of a workspace access request (written by the requester) and a
notification's `resourceName`, the subject's conversation outputs and memories, and what
another person *wrote* in a discussion the subject started are exported as stored and can
name other people; review them before handing the bundle over.
(Earlier releases exported those identifiers as stored.)

> **Check `complete` before handing the bundle to the data subject.** The endpoint
> answers **200** only when the bundle covers everything EDDI holds on the user,
> and **207 Multi-Status** otherwise. Several things can make it incomplete, and each
> is named in the payload:
>
> - `omittedCategories` — personal-data categories this exporter does not reach.
>   **Today this list is never empty**: schedules and HITL journal entries are
>   erased by the Art. 17 cascade as this user's personal data but are not yet
>   exportable (group transcripts and shared artifacts are exported since the
>   2026-10-17 review), and `teamDocuments`, the documents the user added to a team's
>   library, are listed for every user, whether or not there are any. So the export endpoint currently answers **207 on every
>   request** and `complete` is always `false`. It becomes 200 only when this list
>   is empty and nothing below, nor a participant's own section, reports a failed
>   or capped part.
> - `conversationsTruncated` — the per-request conversation cap (1,000) bit,
>   because each snapshot is a full document load assembled in memory on the
>   request thread. `totalConversations` says how many the user actually has, and
>   the omitted ones remain retrievable individually through the conversation API.
> - `failedConversationIds` — conversations the exporter could not load at all,
>   listed by id, and therefore absent from `conversations`. Retry the export or
>   fetch those ids individually.
> - `groupConversationsTruncated`, `sharedArtifactsTruncated` and `auditEntriesTruncated` — a cap
>   bit in that section. The audit section holds the newest 10,000 entries; get older ones with a
>   supplementary extract from the audit ledger.
> - `failedCategories` — sections a database error left empty or incomplete: `memories`,
>   `conversations`, `managedConversations`, `auditEntries`, `groupConversations`, `sharedArtifacts`,
>   `attachments`, `connectionGrants`. An empty section that is not named here really is empty.
>   Exporting again often fills them.
>
> A bundle with `complete: false` is **not** a complete Art. 15 / Art. 20
> response — do not file the request as fulfilled on it.
>
> 207 rather than 206 Partial Content, which earlier releases sent: 206 is a range
> status and RFC 9110 requires a `Content-Range` alongside it, which this endpoint
> neither reads nor produces. Any client still branching on 206 needs updating.

**Via MCP:** Use the `export_user_data` tool. It reports the same fields in the
payload — `complete`, `omittedCategories`, `conversationsTruncated`,
`totalConversations` and `failedConversationIds` — and an agent acting on its
answer must not report an incomplete bundle as fulfilled.

### 3. Right to Restriction of Processing (GDPR Art. 18 / LGPD Art. 18)

When a user disputes data accuracy or objects to processing, you can
freeze their processing without deleting data:

```bash
# Restrict processing
curl -X POST https://your-eddi-instance/admin/gdpr/{userId}/restrict \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# Check restriction status
curl https://your-eddi-instance/admin/gdpr/{userId}/restrict \
  -H "Authorization: Bearer $ADMIN_TOKEN"
# Returns: true/false

# Remove restriction
curl -X DELETE https://your-eddi-instance/admin/gdpr/{userId}/restrict \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

### User ids that cannot be put in a URL path

Since Quarkus 4.0.2.1 the HTTP layer answers `400` to a path that, after
percent-decoding (also twice), holds a backslash, a NUL or a `.`/`..` segment, or
that combines `%2F` with a matrix parameter, before any EDDI code runs, and there
is no setting to turn that off. A stored user id such as an AD-style
`DOMAIN\user` (`%5C`) therefore cannot be erased, exported or restricted through
the `{userId}` routes above. Every operation has a twin that takes the id in a
JSON **body**, which the path check never inspects. Same role (`eddi-admin`),
same validation and the same `200`/`207` statuses and result bodies. Audit
records differ for the two reads: the administrative-action ledger records only
mutating methods, so the path routes' `GET` export and `GET` restriction status
leave no record, while their body twins are `POST`s and do (method, path, actor
and outcome, with the subject pseudonymised; never the body or the raw id). The
three mutating operations are recorded on both routes, the same way:

| Operation | Path route | Body route (`{"userId": "DOMAIN\\user"}`) |
|---|---|---|
| Erase (Art. 17) | `DELETE /admin/gdpr/{userId}` | `POST /admin/gdpr-subject/erase` |
| Export (Art. 15/20) | `GET /admin/gdpr/{userId}/export` | `POST /admin/gdpr-subject/export` (a read: it changes nothing) |
| Restrict (Art. 18) | `POST /admin/gdpr/{userId}/restrict` | `POST /admin/gdpr-subject/restrict` |
| Lift the restriction | `DELETE /admin/gdpr/{userId}/restrict` | `POST /admin/gdpr-subject/unrestrict` |
| Restriction status | `GET /admin/gdpr/{userId}/restrict` | `POST /admin/gdpr-subject/restriction` |

```bash
curl -X POST https://your-eddi-instance/admin/gdpr-subject/erase \
  -H "Authorization: Bearer $ADMIN_TOKEN" -H "Content-Type: application/json" \
  -d '{"userId": "DOMAIN\\user"}'
```

The Manager's GDPR page and the MCP large-export fallback message use the body
routes automatically for such an id. The MCP tools already take the id as an
argument and are unaffected.

**What happens when restricted:**
- New conversation creation is blocked → returns **403 Forbidden**
- Message processing (`say`) is blocked → returns **403 Forbidden**
- Scheduled [Dream](user-memory.md#dream-consolidation) cycles for the user are
  skipped: no prune, no consolidation, no LLM call over their memories. The fire
  completes, so the schedule resumes once the restriction is lifted. A restriction
  status that cannot be read skips the cycle too (nothing is processed); it is not
  a failed fire, so a store outage cannot dead-letter the schedule. The status is
  checked when a cycle is admitted: a restriction placed while a cycle runs does
  not stop that cycle, it stops the next one
- Existing data is preserved (not deleted)
- Ratings are refused (403), and **Agent Health business events** about the user's sessions are
  dropped when they are matched: nothing new is derived from a restricted user's conversations
  (counted as `eddi_health_events_total{outcome="restricted"}`; a restriction that cannot be read
  keeps the event pending — fail closed)
- Background document jobs acting as the user are not started (a request is refused), and a running
  one is cancelled at its next write, before it stores anything more
  ([scheduling.md](scheduling.md#document-job-sweeper))
- Restriction status is stored as a user memory entry under the reserved key
  `_gdpr_processing_restricted` (category `gdpr`). Keys starting with `_gdpr_` are
  reserved for this bookkeeping: agents (`rememberFact`/`forgetFact`), property
  setters, the user-memory and properties REST endpoints and the MCP memory tools
  all refuse to write or delete them, the "delete all memories" surfaces keep them,
  and retention and Dream maintenance never touch them. Only this admin endpoint
  sets or lifts a restriction, and lifting removes every row under the key
- All restriction/unrestriction events are logged in the audit ledger

**Caching the restriction flag — `eddi.gdpr.restriction-cache-ttl-seconds` (default `0`, i.e. no caching)**

The flag is read at conversation start and again on every `say`/`sayStreaming`, so it sits on
the hottest path in the system. **By default it is nonetheless read from the store every
time**: no verdict is cached, a restriction applied on any replica takes effect on every
replica at once, and a store outage always answers **503**
(`ProcessingRestrictionUnavailableException`) rather than being absorbed by a cached verdict.
The cost of that default is one indexed lookup per turn.

Setting the property above `0` switches on a **node-local** cache with that TTL.
`restrict`/`unrestrict` publish through it, so the node serving the admin call applies the
change on the very next turn. In cluster mode the eviction is also sent to every other node, but
an event can be lost while NATS is unreachable, and then **another node keeps answering "not
restricted" from its own cache until the TTL expires** — and every node keeps answering from
cache during a store outage instead of failing closed. A cached negative verdict is a suspended
Art. 18 legal control, which is why it is not the default.

- **Several replicas** — keep the default (`0`), cluster mode included: cross-node invalidation
  is best-effort while NATS is unreachable.
- **Single node, or a cluster with conversation affinity** — every turn of a conversation and
  every admin call reach the same node, which is what makes the explicit invalidation
  sufficient. Setting e.g. `eddi.gdpr.restriction-cache-ttl-seconds=30` there buys back the
  per-turn lookup. Treat it as an explicit topology assertion, not a tuning knob: it is wrong
  the moment a second replica is added.

**Use cases:**
- User disputes accuracy of stored data (Art. 18(1)(a))
- Processing is unlawful but user requests restriction instead of erasure (Art. 18(1)(b))
- User objects to processing pending verification (Art. 21)

### 4. Response Timeline

| Regulation | Initial Deadline | Extension |
|---|---|---|
| **GDPR** | 30 days | Up to 90 days for complex requests |
| **CCPA** | 45 days | Up to 90 days with notification |

EDDI's erasure and export are normally quick for a typical user, though a user with
very many conversations, or a cluster that has to stop work on several nodes, takes
longer. The timeline constraint is usually your internal DSAR process, not the
technical execution.

## Retention Configuration

```properties
# Auto-delete ended conversations after N days (default: 365, -1 to disable).
# A database migrated from EDDI 5 holds this sweep until
# eddi.migration.v6-rename.retention-confirmed=true; the dev profile overrides these defaults.
eddi.conversations.deleteEndedConversationsOnceOlderThanDays=365

# End idle conversations after N days (default: 90; -1 disables)
eddi.conversations.maximumLifeTimeOfIdleConversationsInDays=90

# User memories — delete entries older than N days (default: -1, disabled)
eddi.usermemories.deleteOlderThanDays=-1

# Persisted database logs — delete entries older than N days (default: -1, kept)
eddi.logs.db-retention-days=-1
```

**Deleted conversations follow the same clock.** Deleting a conversation without
`deletePermanently=true` (the Manager's default) ends it, hides it from every
listing and denies access to anyone but its owner and admins. Its memory stays
until `deleteEndedConversationsOnceOlderThanDays` has passed since its **last
interaction**, and is then removed with the other ended conversations. With the
default of 365 days, a conversation deleted this way can stay stored for up to a
year. Use `deletePermanently=true` or a GDPR erasure when it has to go at once.
(Earlier releases purged such a conversation at the next daily sweep if it had
already ended, and never if it was still open.)

**A deletion is all or nothing.** The retention sweep and `deletePermanently=true`
remove the same things: the conversation's auto-vaulted secrets, attachments,
memory checkpoints (copies of its properties) and HITL tool-journal entries, then
its memory and descriptors. If any of the dependent deletes fails — or the secrets
vault is unavailable while the conversation references auto-vaulted secrets — the
memory and descriptors are kept: the permanent delete answers with an error and can
simply be retried, and the sweep tries again on its next run. (The sweep used to
skip checkpoints and tool-journal entries entirely, and both paths used to delete
the memory after a failed attachment or checkpoint delete, which left those copies
with nothing pointing at them.)

The descriptor is deleted before the memory. When a delete stops between the two,
the retention sweep and a user erasure still find the conversation by its memory, and
the user the memory names, or an administrator, can repeat the permanent delete.
Earlier releases deleted the memory first, so a delete that stopped there left the
descriptor, with its title and user id. An erasure of that user deletes it too
(`additionalDeleted.strandedConversationDescriptors`), and an export carries it.
No listing shows such a descriptor; the metric
`eddi.conversations.listing.orphaned_descriptors` counts those a listing skipped. An
administrator finds the ids, also of soft-deleted ones, in the database: MongoDB
`db.descriptors.aggregate([{$match: {resource: /^eddi:\/\/ai\.labs\.conversation\//}}, {$project: {_id: 1}}, {$unionWith: {coll: "descriptors.history", pipeline: [{$match: {resource: /^eddi:\/\/ai\.labs\.conversation\//}}, {$project: {_id: "$_id._id"}}]}}, {$group: {_id: "$_id"}}, {$lookup: {from: "conversationmemories", localField: "_id", foreignField: "_id", as: "memory"}}, {$match: {memory: []}}, {$project: {_id: 1}}])`,
PostgreSQL
`SELECT d.id FROM (SELECT id FROM resources WHERE collection_name = 'descriptors' AND data->>'resource' LIKE 'eddi://ai.labs.conversation/%' UNION SELECT id FROM resources_history WHERE collection_name = 'descriptors' AND data->>'resource' LIKE 'eddi://ai.labs.conversation/%') d WHERE NOT EXISTS (SELECT 1 FROM conversation_memories m WHERE m.id = d.id)`.
The queries read every conversation descriptor, so run them at a quiet time. `mongosh` shows 20
results at a time: type `it` for more, or append `.toArray()`. Descriptors from before
5.1.6 without a user id are found only this way, not by an erasure.
`DELETE /conversationstore/conversations/{conversationId}?deletePermanently=true`
removes each conversation found.

**A turn still running is stopped.** A conversation that has not ended yet is
ended through the conversation service before anything is deleted, which signals
its running turn (on this node or on the one holding its lease) to stop before its
next tool call, and the checkpoints are deleted once more after the memory, for a
turn that had just passed that check. The delete does not wait for the turn: a tool
call already executing finishes.

**Ending idle conversations does not restart the retention clock.** Both the
daily idle sweep and the admin bulk end
(`POST /conversationstore/conversations/end-inactive`, see
[Upgrading from EDDI 5](upgrading-from-5x.md)) set the conversation to `ENDED`
without touching its descriptor, so `deleteEndedConversationsOnceOlderThanDays`
keeps counting from the **last interaction**.

**Per-category retention** allows different retention periods for:
- **Conversations** — 365 days (default)
- **User memories** — disabled by default (configure per-deployment)
- **Database logs** — disabled by default; a daily sweep deletes persisted log
  entries older than `eddi.logs.db-retention-days`. Earlier releases documented
  this retention as configurable without any code that applied it

**The audit ledger has no retention property — by design.** `IAuditStore` is an
append-only contract that deliberately exposes no update or delete operation, so
EDDI never time-expires audit entries. Erasure requests are satisfied by
**redacting** the erased user's rows — their content replaced by a marker, their
`userId` by a pseudonym — not by deleting them. See
[Audit Ledger Legal Basis](#audit-ledger-legal-basis) below for the legal basis.
If your jurisdiction requires time-limited audit retention, implement it at the
operational or database layer (archival job, partition drop, storage-level TTL);
EDDI provides no application-level audit purge.

> **Operator note:** earlier releases shipped an `eddi.audit.retentionDays`
> property in `application.properties`. No code ever read it, so setting it was a
> silent no-op — no audit entry was ever deleted by it. The property has been
> removed; if your deployment sets `eddi.audit.retentionDays` (or
> `EDDI_AUDIT_RETENTIONDAYS`), drop it and use database-level archival instead.

### The audit dead-letter sink holds personal data, and erasure does not reach it

When the ledger cannot persist an entry it writes that entry to the dead-letter
sink — in cluster mode the `eddi.<prefix>.dlq.audit` subject of the JetStream
dead-letter stream while NATS takes it, otherwise the JSONL file at
`eddi.audit.dead-letter-path` (default
`/opt/eddi/data/eddi-audit-deadletter.jsonl`). **The record is the whole audit
entry**: the `userId`, the verbatim prompt and response, the LLM detail and the
tool calls, plus the HMAC and agent signature. It has to be, or a dropped entry
is neither replayable nor usable as evidence of what the ledger itself lost.

The consequence for Art. 17 is that the sink is a **second location holding
personal data that the erasure cascade does not touch**. `DELETE
/admin/gdpr/{userId}` redacts the ledger and pseudonymizes the database logs;
nothing rewrites the JSONL file or the JetStream subject. Secret *redaction* has already
been applied to the entry (see
[Secret Redaction](audit-ledger.md#secret-redaction)), but user content has not,
because preserving the entry is the whole point of the sink.

As the controller you must therefore:

- [ ] Treat `eddi.audit.dead-letter-path` (and, in cluster mode, the
      `eddi.<prefix>.dlq.audit` JetStream subject) as an audit-data location in your record of processing
      activities, with the same access controls and encryption at rest as the
      ledger itself.
- [ ] Include it in the erasure procedure: either replay and truncate it once
      the store is healthy again, or pseudonymize the affected records by hand.
      `eddi_audit_entries_dropped_total` counts per process and starts at zero
      on every restart, so a zero value does not prove the sink is empty. Check
      the JSONL file on every node and, in cluster mode, the
      `eddi.<prefix>.dlq.audit` subject of the dead-letter stream
      (`nats stream subjects <prefix>_DEAD_LETTERS`) before concluding there is
      nothing to do.
- [ ] Give the JSONL file a retention period: as with the ledger, EDDI never
      expires it. The JetStream stream is different: it drops its entries after
      `eddi.coordinator.dead-letter.max-age` (default `7d`), whether or not they
      were replayed, and it is their only copy — replay within that window.

A non-empty dead-letter sink is an incident, not a steady state — see
[Incident Response](incident-response.md).

**Data minimization (Art. 5(1)(e)):** Review the default retention periods
and reduce them to the minimum necessary for your use case.

## What erasure and export do not reach

Erasure covers every store EDDI keys by a user — the steps and the
participants listed above. Export is narrower: it is the bundle described under
[Right of Access](#2-right-of-access-gdpr-art-15--data-portability-art-20--right-to-know-ccpa-1798100),
and what it leaves out — schedules, HITL journal entries and documents added to a team's library among them — is named in its
`omittedCategories`, so an export must not be handed over as complete without
reading that field. Beyond both, several classes of data sit outside EDDI's reach
altogether, each for a different reason; a controller's record of processing
should name them and the measure that bounds each one.

| Data | Why it is out of scope | What bounds it |
| --- | --- | --- |
| **RAG knowledge bases** (`ragstore`, pgvector, external vector stores) | Agent-level reference material an editor ingests for the agent, not records about a user. The exception is a **personal knowledge base**, which records its owner and is erased with them (see [rag.md](rag.md)). When the vault secret of its vector store is not granted to knowledge-base work, the erasure still completes without connecting: the configuration is blanked, the removal of the vectors is put on record under a keyed token of the person, never their id, and made as soon as an administrator opens the grant. That erasure answers `207` and names the knowledge base in `outstanding`, and so does a repeated one until the vectors are gone; every erasure lists it in `reviewItems` until the removal is made. The same holds after a permanent delete whose caller may not open the store: what is left is on record until an administrator repeats that delete. Nothing in any other knowledge base is keyed by a user id, so no per-user sweep of those is possible — and personal data ingested as a source is a document the controller chose to publish to the agent, removed through the knowledge base's own source management | Review sources before ingestion, and delete a source that holds a data subject's record through the RAG store's source endpoints (see [rag.md](rag.md#ingestion-sources)) |
| **Who last saved a deployment setting** (`updatedBy` of the model price catalog, the workspace settings and the connection settings) | One name per setting, replaced by the next save. It shows which administrator is responsible for a setting in force | Save the setting again with another administrator account |
| **Version 5 documents without a user** (`properties`, `properties_migrated_v6`) | They name nobody, so no request can be matched to them | Check them by hand and drop the collection once the upgrade is verified |
| **Application log files** (console, files a log shipper collects) | Written as text to destinations EDDI does not control and cannot rewrite afterwards. The persisted database logs *are* pseudonymised (step 13); the console copy is not. Credential material is redacted before any record is written, and user ids appear only where the logging context carries them | Keep file and shipper retention short, and treat the collected logs as a processor's data set in your record of processing |
| **Telemetry exports** (OpenTelemetry spans, Micrometer metrics) | Spans carry conversation and agent ids and timings, never message content or user ids; metrics are aggregates. Once exported they are the collector's data, outside EDDI's reach | Retention is set on the collector or metrics backend |
| **Approver identity in other users' HITL tool journals** | The journal is deleted by conversation id, so an approver's `decidedBy` entry inside another user's journal survives the approver's own erasure | Treat approver ids as pseudonymous staff data and bound them with the journal's retention |
| **Approver identity in other users' `hitl.approval` ledger entries** | The ledger is redacted by the entry's `userId`, which is the conversation owner; an approver named in `output.decidedBy` of another user's entry keeps that entry as it was (record-keeping duty) | The approval analytics derived from those entries do not re-expose them: a rebuild consults `gdpr_erased_subjects` and stores the pseudonym ([HITL Oversight](hitl-oversight.md#gdpr)). Bound the ledger itself by its access controls |
| **An approval-decision row caught mid-settlement by an erasure** | A projected decision row is stored masked and pending, then settled: its identities are written back and confirmed by a second check against `gdpr_erased_subjects`. A failure or crash exactly between that write-back and the confirming check, when the erasure's own pass ran before the write-back, leaves the raw owner or decider id at rest in that one row. For a decider this is no stronger than the ledger entry the row came from; for a conversation owner the ledger entry itself was already redacted, so the row briefly holds what its source no longer does. Closing it would need one transaction across the decision store and the erased-subject store, which the store abstraction does not offer | The row stays pending, so no analytics query, count or GDPR export returns it. `reconcilePending` (hourly HITL maintenance, at most 1,000 rows per run; a rebuild also settles the pending rows of its own window) reverts it to the masked form; a row whose ledger entry is not found within the lookup bound stays pending and hidden until a later run finds it. A node of an earlier release does not know the pending mark and would return the row, so upgrade every node first; before a rollback, stop every node of this release and then delete what is still pending ([HITL Oversight](hitl-oversight.md#gdpr)) |
| **Group discussions the user took part in but did not start** | The group store matches the discussion's owner, so only discussions the user started are erased or exported | Handle shared transcripts in your DSAR process |
| **LLM-provider retention** | Every LLM call sends the message and its context to the configured provider, a processor under its own DPA; EDDI cannot recall what the provider has logged | Choose providers with zero-retention terms, or self-host (Ollama, jlama); see [LLM Provider Data Flow](#llm-provider-data-flow) |

The dead-letter sink of the audit ledger is a further case, treated above under
[its own heading](#the-audit-dead-letter-sink-holds-personal-data-and-erasure-does-not-reach-it).

## Audit Ledger Legal Basis

The EDDI audit ledger is retained indefinitely — check the legal basis for
your deployment; the usual candidates are:

1. **GDPR Art. 17(3)(b)/(e)** — compliance with a legal obligation, or the
   establishment, exercise or defence of legal claims
2. **EU AI Act Arts. 12/19 (and 26(6) for deployers)** — record-keeping and
   automatically generated logs of high-risk AI systems

What those bases cover is the record that processing happened — which task ran,
when, for which agent version, at what cost, emitting which actions — not the
erased person's words. An erasure therefore keeps every row and its chain
position but removes the person from it: the `userId` is pseudonymized and the
recorded content (prompt, response, LLM detail, tool calls) is replaced by a
redaction marker. If your legal hold requires the content itself, set
`eddi.audit.erasure-mode=pseudonymize` and document why.

## Controller Checklist

As the data controller, you must:

- [ ] **Privacy Policy**: Document your use of EDDI and AI processing
- [ ] **Legal Basis**: Determine and document the legal basis for each
      processing activity (see PRIVACY.md for suggestions)
- [ ] **Consent**: Obtain consent before enabling conversational AI
      (if consent is your legal basis)
- [ ] **DPAs**: Establish Data Processing Agreements with:
  - Your EDDI hosting provider (if not self-hosted)
  - Each cloud LLM provider configured in your agents
- [ ] **User Notice**: Inform users that conversations are processed by AI
- [ ] **Retention**: Review default 365-day retention — adjust if needed, and
      set `eddi.logs.db-retention-days` (database logs are kept until deleted
      by default)
- [ ] **Memory Disclosure**: If using `enableMemoryTools`, inform users their
      interactions are remembered across sessions
- [ ] **Provider Selection**: Choose LLM providers that meet your data
      residency requirements (see provider table in PRIVACY.md)
- [ ] **Article 30 Register**: Document EDDI as a processing system in your
      records of processing activities
- [ ] **Erasure Process**: Document your internal process for handling DSARs
      using the GDPR API
- [ ] **Breach Response**: Prepare a breach notification plan (see
      [incident-response.md](incident-response.md))
- [ ] **CCPA Disclosure**: If serving California consumers, document that
      EDDI does not sell personal information

## LLM Provider Data Flow

**Conversation content leaves your deployment** on every LLM call, to the
provider configured on the agent — a third party and a processor unless you
self-host the model (Ollama, jlama). What is sent is inventoried in
[What reaches the LLM provider](compliance-data-flow.md#what-reaches-the-llm-provider):
besides the user message, the history window and the templated system prompt,
it can include the user's persistent memories — among them `global` memories
**other agents** wrote about the same user — retrieved documents and tool
results. Provider data locations and DPAs are listed in
[PRIVACY.md](../PRIVACY.md#supported-llm-providers-and-data-locations).

**For maximum data sovereignty**, use Ollama or jlama with self-hosted models.

## CCPA-Specific Requirements

The CCPA requests use the same two endpoints as GDPR, with the same results and
the same limits — read the sections above, not a shorter version of them.

### Do Not Sell (§1798.120)

EDDI does **not sell personal information** and has no mechanism to do so.
Document this in your CCPA privacy notice.

### Right to Know (§1798.100)

Use the export endpoint (`GET /admin/gdpr/{userId}/export`). It does **not**
yet cover every category: schedules, HITL journal entries and documents added to a team's library are listed in
`omittedCategories`, so today the response is
always `207` with `complete: false` — see
[Right of Access](#2-right-of-access-gdpr-art-15--data-portability-art-20--right-to-know-ccpa-1798100).
Supplement those categories by hand before answering the consumer.

### Right to Delete (§1798.105)

Use the erasure endpoint (`DELETE /admin/gdpr/{userId}`) and check `complete`.
It deletes every store except two, which it keeps under §1798.105(d)
(legal obligation): the audit ledger (content redacted, identifier
pseudonymized) and the database logs (identifier pseudonymized). The audit
dead-letter sink and backups are not reached — see
[Right to Erasure](#1-right-to-erasure-gdpr-art-17--ccpa-1798105).

## International Privacy Regulations

EDDI's GDPR/CCPA infrastructure covers the technical requirements of
all major international privacy frameworks. Each regulation has a detailed
feature mapping and deployer checklist in PRIVACY.md:

- **[PIPEDA](../PRIVACY.md#pipeda--canada)** — Canada (10 Fair Information Principles)
- **[LGPD](../PRIVACY.md#lgpd--brazil)** — Brazil (Art. 18 data subject rights)
- **[APPI](../PRIVACY.md#appi--japan)** — Japan (2022 amendments, EU adequacy)
- **[POPIA](../PRIVACY.md#popia--south-africa)** — South Africa (8 processing conditions)
- **[PDPA](../PRIVACY.md#pdpa--southeast-asia)** — Singapore, Thailand & Malaysia
- **[PIPL](../PRIVACY.md#pipl--china)** — China (data localization, cross-border transfer)

The same erasure and export endpoints (`DELETE /admin/gdpr/{userId}`,
`GET /admin/gdpr/{userId}/export`) work for all jurisdictions. EDDI
provides the technical layer; deployer checklists cover organizational
measures (consent, officer appointments, breach notification).

## See Also

- [PRIVACY.md](../PRIVACY.md) — Data processing overview and international regulations
- [hipaa-compliance.md](hipaa-compliance.md) — HIPAA deployment guide
- [eu-ai-act-compliance.md](eu-ai-act-compliance.md) — EU AI Act compliance
- [compliance-data-flow.md](compliance-data-flow.md) — Data flow diagram for auditors
- [incident-response.md](incident-response.md) — Breach response runbook
- [templates/baa-template.md](templates/baa-template.md) — Business Associate Agreement template
