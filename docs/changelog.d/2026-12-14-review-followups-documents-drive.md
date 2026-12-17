## fix: Drive coverage, crawled-page citations, PDF slices, withheld files and resumed group parts (2026-12-14)

**Repo:** labsai/EDDI (`fix/review-followups-documents-drive`). Five fixes that were written against older code and
had not reached `main`, re-implemented on its current code.

### Google Drive: a dangling or trashed shortcut target keeps full coverage

- `GoogleDriveSourceConnector.unconfirmedEmptyFolder` treated a shortcut target that answers 404 (deleted, or not
  visible to the service account) or is in the trash as "could not confirm access", so every run of the source was
  `PARTIAL` and deletion reconciliation never ran. Such a target is now out of scope, like one in My Drive or another
  Shared Drive. A folder listed directly in the drive that answers 404 or is trashed still makes the run partial.
- The listing summary counts these shortcuts ("N shortcut(s) to a folder outside the drive, trashed or deleted
  listed nothing"). [`rag.md`](../rag.md) says so.

### Ingestion: re-embed for a changed citation only where the source reports it at discovery

- On a vector store that cannot rewrite chunk metadata in place, `IngestionPipeline.refreshCitation` re-embedded an
  unchanged document whenever its title or URL differed. For a crawled page, whose `<title>` and final URL can vary
  between fetches of the same content, that meant embedding the page again on every run.
- New `SourceConnector.reportsCitationAtDiscovery()` (default `false`; `true` for the Drive and upload connectors).
  Only those connectors get the re-embedding fallback; a crawled page keeps the citation it was embedded with until
  its content changes, and a preview counts it as unchanged. When the store refuses the update after the row was
  marked pending, the row's previous fingerprint is restored so the page is not re-embedded on the next run either.

### PDF slices skip the structure tree and keep the deadline

- `PdfSliceBuilder` removes `/StructTreeRoot` and `/MarkInfo` from the loaded source before `Splitter.split`.
  Splitter clones the structure tree recursively without remembering arrays it has already cloned, so a few hundred
  bytes of arrays that each name the next one twice cost 2^n copies that neither decode budget sees. A slice for a
  model needs no tags.
- The extraction deadline and the thread's interrupt flag are now checked before each page is copied and before the
  slice is saved, not only by the raw-byte pre-scan.
- `AttachmentForwarder.rangeText` names the pages actually read when `AttachmentTextExtractor` clamps a range to
  `eddi.attachments.extraction.max-pages`: the header reads "text of pages 3–4 of the requested 3–5", and
  `attachments:errors` records the cut. [`attachments-guide.md`](../attachments-guide.md) documents both.

### A withheld file attached again whole is not sent

- The forwarder computed the set of files an input guardrail withheld on an earlier turn only when a part was
  attached, and only the part path consulted it. A withheld stored file attached again whole by `storageRef` was
  forwarded to the model. The set is now read whenever a stored file is attached, and a whole file whose reference
  or root is in it is dropped before its bytes are loaded, with the same note as a part.

### A resumed group discussion keeps the files and parts it was passed

- `GroupConversation.attachmentSelectors` (persisted) lists the discussion's stored files in order with each one's
  `pages`, `unit` and `split`. `GroupAttachmentBinder.materializeAttachments` writes it next to the transient list,
  and `rehydrateAttachmentsFromStore` rebuilds from it after a HITL resume, checking with `getMetadata` that the
  discussion can still read each file and leaving out one it cannot. Before, the resume rebuilt from
  `listByConversation` as whole files: only the discussion's own uploads, and no part passed by reference.
- A document written before the field has none and rebuilds as before.
- Both storage backends persist the field: MongoDB and PostgreSQL group conversations are serialized by the same
  `@PersistenceMapper` Jackson mapper (`PersistenceMapperProducer`), which the new round-trip test uses.
  [`attachments-guide.md`](../attachments-guide.md) no longer lists this as a known gap, and
  [`group-conversations.md`](../group-conversations.md) describes the rebuild.
- The field is resume-consumed, so `GroupConversation.CURRENT_SCHEMA_VERSION` goes to 7 (identity hop): a pod that
  does not know the field would re-save a paused document without it, and it now refuses the document instead.
- The rebuild tells a refusal from a store failure. A file that is gone or no longer readable is left out, as the
  authorized smaller set. A store that does not answer is asked once more; if it still fails, the file is left out
  of that leg with an ERROR saying the restore is incomplete, and the stored list is kept for the next resumed leg.

### Review follow-up: a shortcut target that listed files is still confirmed

- The dangling and trashed shortcut exception applies only to a target that listed nothing from the start. A target
  that listed a page of files and then answers 404 or shows as trashed lost its access during the listing, so the
  run stays partial and its unread pages are not counted as absent.

### Second review round (2026-12-15)

- `AttachmentForwarder.noteAttachmentsFromEarlierTurns` filters earlier-turn files through
  `AttachmentContextExtractor.withheldStorageRefs`: an image an input guardrail withheld and that a later, accepted
  turn attached again was re-inlined (or named in the "shared earlier" note) on the next turn without attachments.
  A file accepted before the refused turn stays eligible.
- `IngestionPipeline.refreshCitation`: a restore of the old citation fingerprint that throws no longer leads to a
  re-embedding in the same run. The write may have landed, and a re-embedding whose state write then failed would
  leave the old fingerprint over chunks with the new title. The document is reported as pending and looked at again
  on the next run.
- Not changed: a worker on group schema 6 that cancels a schema-7 pause saves the terminal document without
  `attachmentSelectors`. Released code cannot be changed from here, the document is terminal and no leg runs from it;
  only the record of what was attached is lost, and only during a mixed-version rollout.

### Third review round (2026-12-15)

- `AttachmentForwarder.isWithheld` asks the store for a stored reference's root (`IAttachmentStore.rootOf`) whenever
  the conversation withholds something, in all three places it guards (whole file, PDF part, earlier-turn re-inline).
  A derived blob named by its bare reference carries no `doc.root`, and the store serves it through its root, so it
  passed while its root was withheld. A store that cannot name the root is taken as withheld; a reference the
  conversation cannot read at all is left to the load, which refuses it.
- Merged `main` (Drive folder scoping, #1541). `shortcutTargetCheckFailingIsPartial` now fails both reads of the
  shortcut target: `main` reads it once more, for the folder chain, before the empty-listing confirmation.
- Not changed: `continueDiscussion` and `followUpWithMember` do not run the schema check a HITL resume runs
  (`GroupConversationSchemaMigrations.prepareForResume`), so a worker on schema 6 can continue a completed schema-7
  discussion and save it without `attachmentSelectors`. A later resume then rebuilds from the owner listing, which is
  what every resume did before this change. The older worker is released code; fencing the two entry points is a
  separate decision.

### Fourth review round (2026-12-15)

- `AttachmentContextExtractor.withheldStorageRefs(memory, store)` resolves every recorded reference through the
  attachment store when a turn of the conversation was refused: a refused derived blob named by its bare reference
  withholds its root (and so its sibling views), and a refused spelling of a reference withholds the store's spelling
  too. The oldest-first rule is unchanged: a root accepted before stays readable, and an accepted view never releases
  its root. The forwarder, `readAttachment` and attachment sharing all use it. Without a refused turn the store is
  not asked.
- `AttachmentForwarder` asks the store for a reference's root once per forwarding call.
- `GoogleDriveSourceConnector`: a shortcut target the run read as present when it met the shortcut, and that answers
  404 or is in the trash when it is listed, makes the listing partial. It was deleted or its access was lost in
  between, and only the next run, which no longer finds it, can tell. A target that was already gone or trashed when
  the shortcut was met keeps full coverage, as before.
- Not changed: a group resume whose attachment store fails twice for a file runs the leg without it. A member
  starting in that leg does not receive the file later; the ERROR line names the incomplete restore.

### Fifth review round (2026-12-15)

- `EgressGate.clear` uses the store-resolved withheld set as well, so a refused bare view or spelling does not leave
  its root shareable with an A2A peer.
- The store lookup behind that set is asked a second time when the store does not answer.
- `GoogleDriveSourceConnector`: a shortcut target that an empty-listing confirmation read as present, and that is
  gone at the next confirmation of the same listing, makes the listing partial too.
- `AttachmentForwarder`: page text cut at the character limit says so in its header and in the recorded errors; the
  header no longer reads as the text of the whole range.
- Not changed: (1) after a refused turn, each recorded reference costs up to two store reads per consumer and turn;
  recording the verified lineage with the attachment would remove them. (2) A refused view that the store no longer
  holds cannot name its root any more, so that root is not withheld; the same recording would close it. (3) With
  `excludeFolders`, a shortcut to a missing folder is counted with the skipped shortcuts in the listing summary, as
  the folder-scoping change wrote it.
