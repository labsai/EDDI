## fix(documents): sharing and library findings of the January review (2027-01-01)

**Repo:** EDDI (`fix/documents-sharing-review`)

### What changed and why

- **One rule for people in a group.** `shareWithGroup`, `documentSplit` and now also `delegate_to_group` ask the same class ([`DiscussionPeople`](../../src/main/java/ai/labs/eddi/engine/internal/groups/DiscussionPeople.java)) before a group gets a library file. `delegate_to_group` did not check at all, and `documentSplit` looked only at the group's own members: HUMAN members of nested groups and people already recorded in the discussion now count, and a nested group that cannot be read refuses the file. The tool's answer names the file and the reason. Files the conversation itself owns are handed on as before. See [Group conversations](../group-conversations.md#delegating-to-a-group-delegate_to_group).
- **An approved A2A file is the file that was approved.** The approval held the file's name only, so a file deleted and uploaded again under the same name while the call waited was sent unseen. The approval is now pinned to the stored files; a changed one is refused before anything is sent, and the model is told to ask again. Calls without files are pinned as before. See [Sending files to a peer](../a2a-protocol.md#sending-files-to-a-peer).
- **The final purge of a removed team document is audited** as `TEAM_LIBRARY_DELETED` with the new reason `removed`, as [Workspaces](../workspaces.md#team-document-libraries) already promised.
- **A document is found by its name in a library of any size.** Names were searched among the 2,000 most recently opened documents. They are now looked up by index, on both databases. Titles and file names are still searched among those 2,000, and the answer says so when nothing was found and the library holds more.
- **A `HEAD` request for a team document's content is not audited as a download.**
- **A large PDF is saved to a library only once it has been read.** Saving it earlier ended its background reading, and the unread part could not be read any more, neither in the library nor in the conversation. REST answers `409 STILL_READING`, MCP `CONFLICT`, the agents' tools and the Workforce dialog explain it in words (11 languages). Nobody asked for the reading yet: the save asks for it. A reading that failed does not hold the save up. See [Document handover](../document-handover.md).
- **A chapter summary that equals an earlier one is found again.** The stores keep identical bytes once per document, so the second chapter's entry was not stored and its summary was paid for on every run. The entry now starts with a line naming its key; entries of older releases are still found.

### Design decisions

- Refusing the early save was preferred to letting the job finish under the new owner: a job reads as its conversation, and a library owner has no identity a job could read with in this version.
- An approver who edits an A2A call may still change the text and drop files; a file name they keep must stand for the same file as at the pause.
