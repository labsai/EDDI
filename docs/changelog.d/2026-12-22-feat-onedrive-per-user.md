## A person can index their own OneDrive, for themselves only (2026-12-22)

**Repo:** EDDI (`feat/onedrive-per-user-and-folder-scope`)

**What changed:** a knowledge base can have `audience: "OWNER"`. Only the person who created it gets answers
from it, and only such a knowledge base can hold a `microsoft365Files` source with `drive: "me"`, which reads
that person's OneDrive with their own `PER_USER` grant. Rules and limits:
[`docs/rag.md`](../rag.md#a-persons-own-onedrive-drive-me).

- `KnowledgeBaseAudience` and `KnowledgeBaseOwnerGuard` hold the rules; `RagStore` enforces the fixed owner again.
- `ConnectionResolver.resolveForIngestion` is the only way a run spends a person's grant. It re-reads the saved
  source for every credential and refuses inside a conversation.
- `RagContextProvider` answers only when the owner sends the turn, in a conversation of their own.
- GDPR erasure, permanent delete, export, import, upgrade and manual schedule fires follow the owner.
- `eddi.connection.resolve.count` has a new `purpose` tag. Dashboards that sum over tags are unaffected.
- The Manager offers the choice when a knowledge base is created, "My OneDrive" in the SharePoint source, and
  folder scope for both.

**Independent review:** it found that an administrator writing in the owner's conversation got answers, that
moving the vector store stranded documents, and that a direct ingestion could finish after an erasure. These are
fixed with tests. The store can no longer be changed (second review below), and a copy or export made by
somebody else leaves the sources out. What was not changed is listed under known limits.

**Also fixed:** a permanent delete that followed an ordinary delete of any knowledge base answered 404
(`RestRagStore.readQuietly` let the undeclared "not found" through). A personal knowledge base needs that retry.

**Found by running it** on MongoDB and PostgreSQL against a fake Microsoft service:

- An export replaced a source's folder path, such as `Projects/Drafts`, and often its id with
  `${vault:REDACTED}`, and the import refused the archive. `SecretScrubber` now keeps what a source reads,
  by its place in the document; tokens with a credential's shape are still redacted. This affected Google Drive
  sources before this branch too. An id redacted by an earlier export is replaced on import.
- After a restart of the pgvector server, a knowledge base kept failing on closed pooled connections
  (`PgVectorConnectionPools`, since the pool was introduced). A connection is now checked before use.
- `docs/rag.md` promised that a narrowed SharePoint scope applies at once. For a new path it takes one run.

**Second independent review**, of the fixes above. Fixed, each with a test:

- Merging or upgrading from an export made by somebody other than the owner arrived without sources, which counted
  as "all removed" and deleted what they had ingested. The stored sources are kept.
- An import, sync or upgrade that named another vector store moved the knowledge base, and removed its documents. It
  keeps its own store now.
- A redacted source id is replaced on merge, sync and upgrade too, not only on create, unless the stored source has the
  placeholder for its id itself.
- An export could redact a source's name (`HR-Policies-2023-Q4`), by which an import recognises it, and a crawler's user agent.
- Copying somebody's personal knowledge base could name their source and connection in the refusal.
- A failed read of the configuration during a delete fails the delete again, instead of skipping the clean-up.
- The check of a pooled pgvector connection waits 2 seconds instead of 5.

**After merging main** (image indexing, #1717), a third review looked at the two features together. Fixed, each with a test:

- The caption model of a personal knowledge base could take its address from a `${vars:…}` variable, which any editor
  can change, so the owner's images could be sent to another server. Refused, as for the embedding model and the store.
- An import without sources kept the stored ones but not the `multimodal` block that a source reading images needs, and
  was refused. The block is kept with them.
- `acknowledgedBy` is a user id: it no longer leaves with an export of any knowledge base, ordinary ones included. A
  knowledge base created by an import, an upgrade or a copy records whoever makes it, as a normal create does, instead
  of the name in the archive or the original.

**Known limits:** against a pgvector server that drops packets instead of refusing them, a borrow can wait 2 seconds
for each idle pooled connection. A credential of no known shape pasted into a source's folder or filter field leaves
an export as written. The note to the model that a knowledge base was not searched is marked as retrieved content, like
the rest of the context. An erasure is several steps, not one transaction; a failed one can be repeated. A run
taken over between the last ownership check and its delete can still remove what the successor wrote (see the second
review below).

**Review of the pull request** (CodeRabbit). Fixed, each with a test:

- Ingestion status and warnings were readable with VIEW. They are the owner's now.
- An erasure that failed late could not be repeated (the owner was gone already), a failed rewrite of the stored
  versions could lose the knowledge base's id, and files that could not be deleted did not fail it. The owner is
  marked `erasure-pending:<userId>` (a reserved principal) until everything is gone.
- A run that only continued queued work did not check whether another account was linked.
- An export kept a `?api_key=` value in a restored crawl filter or path.
- A SharePoint path restriction was dropped when the ingestion state could not be read (same for Drive), an
  exclusion of the library's root by id did not apply to named folders, and a root named by id was not retrievable.
- A failed connection lookup during ingestion was counted as `purpose=call`.

**Second review** (CodeRabbit). Fixed, each with a test:

- **A personal knowledge base can no longer change a persistent vector store**; the save is refused (400). The
  in-memory store it starts with can still be left. This removes the
  move, its owed clean-up and its retry, which four findings were about. Allowing it only while empty
  would need a new protocol against a run that starts after the check, and there is no way to empty one in place
  (direct ingestion has no per-document delete). The `${vars:…}` route was already refused.
- A stale update on one node could put the erased owner back. The update now writes only over the row it checked,
  and the erasure's hold writes only over the row it read.
- A permanent delete removed the content and was then refused because an older version was still in use.
- Erasure left the name and description in earlier descriptor versions.
- Descriptors are now blanked after the content is removed, so a save still writing one is caught too.
- Linking another account left claims a closed run still held. A complete listing withdraws those too now.
- A run taken over while it removed the old account's chunks left their documents counted as unchanged, so they
  were never embedded again. Every content hash is forgotten after the removal, whoever owns the source. What
  remains: a document the successor records after the hashes are forgotten, whose chunks were written before the
  removal, stays missing until it changes.
- Purging a scoped SharePoint source dropped the recorded folder ids, which opened a path exclusion again. A source
  whose scope names a path or excludes anything now answers nothing until its root and folders are recorded; folders
  to read by id apply at once. So does a new `excludeFolders` path until the
  next run. Every run of a scoped source reads the library's root (one request), and excluding the root by id
  applies to every source scope, not only to named folders.

Deleting a personal knowledge base stays open to whoever may delete the configuration (a leaver's, say); it reads
nothing.

**Older servers** ignore `audience`, `owner` and the folder scope: see
[the upgrade notes](../upgrading-from-6.5.md#personal-knowledge-bases-and-sharepoint-folder-scopes-need-every-node-on-68).

**Not tested** against a live tenant. Google "My Drive" stays refused.

```decision-log
| 2026-12-22 | A personal knowledge base has one server-recorded owner, fixed at creation, instead of a `runAsPrincipal` per source | One owner per knowledge base means whose grant is spent and who may read are the same field, so the two cannot drift apart. The cost is one knowledge base per person |
| 2026-12-22 | Nothing from an `OWNER` knowledge base is retrieved in a group conversation | An answer there is read by the other members and kept in the transcript, whoever asked. The owner can ask in a conversation of their own |
```
