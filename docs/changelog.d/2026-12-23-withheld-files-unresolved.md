## File tools refuse when the withheld files cannot be determined (2026-12-23)

**Repo:** EDDI · **Branch:** `fix/withheld-files-unresolved`

### What changed

`AttachmentContextExtractor.withheldFiles` returns the files a conversation withholds and whether the attachment store
failed to resolve one of them. Several callers used a shortcut that returned the files only, so they went on with a set
that could lack the root of a refused view. They now refuse with a message to try again, as the forwarder, the library
REST resource and `shareWithGroup` already did:

- `AttachmentShareBinding.shareTo` and `vetForGroup` (`converseWithAgent`, `delegate_to_group`);
- `ReadAttachmentTool` (`listAttachments`, `readAttachment`), which now asks on every call instead of once when the
  turn's tools are assembled, so a retry in the same turn can succeed;
- `DocumentTools.lookup` (the document, table and image tools);
- `EgressGate.clear` (files sent to an A2A peer), with the new refusal `WITHHELD_UNKNOWN`.

The library tools (`saveToLibrary`, `addToTeamLibrary` with its approval sentence, `openLibraryDocument`) used a variant
that never asked the store. They now use `withheldFiles` as well, and refuse with the existing reason `unavailable`.

### When it mattered

All of these need a turn that an input guardrail refused, on which a client named a stored **view** of a file (a slice or
split part) by its bare reference, and whose step carries no root recorded at intake (`doc.storeRoot`): a step from
before that record existed, or one whose lineage lookup failed. The file the view belongs to could then be named although
it should have been withheld: in the first group only while the store lookup failed twice in a row, in the library tools
also when the store was healthy. Access rules were not affected: only files the conversation could already read.

### Design decisions

- **Everything is refused while unresolved**, not only files that look related: the root is what is unknown, so no file
  is known to be clear of it. This costs availability only in a conversation with such a refused turn, and only while the
  store does not answer.
- **Behaviour change in the library tools:** the root of such an old refused view is now withheld there, as everywhere
  else.
- The shortcut `withheldStorageRefs(memory, store)` and the deprecated `withheldStorageRefsIncludingCurrentStep` are
  removed, and the memory-only variant is package-private, so a caller cannot drop the flag again.
- No change to the Platform Operator: it holds none of these tools, and the behaviour is on the docs pages it can read.

### Tests

One test per caller: with the lookup failing, the root and an unrelated file are refused and nothing is loaded, granted
or moved; once the store answers, only the root stays withheld.
