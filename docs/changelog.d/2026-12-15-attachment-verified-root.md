## Stored attachments record the root the store names for them (2026-12-15)

**Repo:** EDDI · **Branch:** `fix/attachment-verified-root` (on top of `fix/review-followups-documents-drive`, #1666)

### What changed

- `AttachmentContextExtractor.resolveAndGuard` asks the attachment store what each stored reference is when a turn
  takes it in, and writes the answer on the attachment the step keeps: `doc.storeRoot` (the root of the blob's
  lineage, in the store's spelling) and `doc.storeView` (`"true"` for a slice or split part). The two keys are new
  constants on `AttachmentSelector` (`META_STORE_ROOT`, `META_STORE_VIEW`).
- `AttachmentContextExtractor.withheldStorageRefs` and `AttachmentForwarder.isWithheld` read that record
  (`recordedIdentity`) and ask the store only for an attachment without one, which is a step written before this
  change or a store that named no root.

### Why

- #1666 resolved the withheld set through the store on every later turn of a conversation with a refused turn: up to
  two reads per recorded reference, per consumer, per turn.
- A refused slice the store no longer held could not name its root any more, so that root was not withheld. The
  record made at intake still names it.

### Design decisions

- **Written by intake only.** `parseAttachment` copies three part fields from what a client sends and nothing else,
  and `recordLineage` removes both keys before it asks the store. The record replaces a store check, so nothing a
  client sends may reach it.
- **Separate keys from `doc.root` / `doc.derived`.** Those mark a recorded derived selector for the attachment
  listing; setting them on a blob a client named by its bare reference would list it as a view.
- **A store that fails the lineage read at intake keeps the attachment without a record** (review of #1672). The
  first version refused it. That also removed it from the step, and a refused turn withholds only what its step
  holds: the file stayed in the store, readable on a later turn, with nothing left to withhold it by. Kept without a
  record, it is resolved through the store when a turn is refused, as before this change. A blob that is gone or
  belongs to another conversation by the second read is still refused, and a failed derivation read records no root
  either, since a root without the view flag would count the slice as the root itself.
- **A miss against refusal history the store could not resolve sends nothing** (second review of #1672). A refused
  view from a step without a record is looked up when the withheld set is built. If that lookup fails, the set holds
  the view under its own reference only. The forwarder then let a file's own record decide: a recorded root, or a
  sibling view, missed the set and was sent. `withheldFiles` now reports whether a lookup failed
  (`WithheldFiles.unresolved`), and the forwarder sends no stored file on a miss while it is set. This withholds
  more than is refused for as long as the store fails twice in a row on such a reference; the next turn resolves it.
  Only a refused occurrence counts: a failed lookup for a file that only accepted turns recorded leaves the set
  resolved. And the flag holds on an empty set too: a slice accepted first and refused later never enters the set
  under its own reference, but its root is as unknown as before (third review of #1672).
  The other readers of the set (`readAttachment`, sharing, egress, the document tools) still take a miss as clear,
  as they did before this change.
- **Cost moves to intake.** Every stored attachment on every turn costs two more store reads when it is taken in;
  the reads after a refused turn go away for attachments recorded this way.
- **Visible in detailed snapshots.** A step's attachment now shows the root reference of a derived blob the client
  named. The reference alone grants nothing: every read is checked against the conversation.

### Not done

- Steps written before this change still go through the store lookup, with its retry.
