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
fixed with tests. Moving the store now removes the documents from the old one first, and a copy or export made by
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

- A source run that was writing while its personal knowledge base moved to another store could leave chunks in the
  old one, where no deletion or erasure looks. The move now stops the run first, and the run removes what it wrote.
- A move that failed half-way left an emptied store whose documents counted as unchanged, so they were never read
  again. They are forgotten before the removal now, and a failed save also stops a running source.
- Merging or upgrading from an export made by somebody other than the owner arrived without sources, which counted
  as "all removed" and deleted what they had ingested. The stored sources are kept.
- An import, sync or upgrade that named another vector store moved the knowledge base, and removed its documents. It
  keeps its own store now; only the owner's own save moves it.
- A redacted source id is replaced on merge, sync and upgrade too, not only on create, unless the stored source has the
  placeholder for its id itself.
- An export could redact a source's name (`HR-Policies-2023-Q4`), by which an import recognises it, and a crawler's user agent.
- Copying somebody's personal knowledge base could name their source and connection in the refusal.
- A knowledge base with nothing stored yet could not leave an unreachable store for 30 seconds, and a node that had
  not seen another node's first write skipped the removal. The record is read fresh.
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
an export as written. A move whose save fails loses documents that were ingested directly. If the old
store cannot be reached at the moment a stopped run takes back its last chunks, they stay there and an ERROR names
the run. The note to the model that a knowledge base was not searched is marked as retrieved content, like
the rest of the context. An erasure is several steps, not one transaction; a failed one can be repeated until the
stored versions are blanked.

**Not tested** against a live tenant. Google "My Drive" stays refused.

```decision-log
| 2026-12-22 | A personal knowledge base has one server-recorded owner, fixed at creation, instead of a `runAsPrincipal` per source | One owner per knowledge base means whose grant is spent and who may read are the same field, so the two cannot drift apart. The cost is one knowledge base per person |
| 2026-12-22 | Nothing from an `OWNER` knowledge base is retrieved in a group conversation | An answer there is read by the other members and kept in the transcript, whoever asked. The owner can ask in a conversation of their own |
```
