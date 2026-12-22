## feat(documents): shareWithGroup — members share files with their discussion (2026-12-17)

**Repo:** EDDI (`feat/doc-share-with-group`, into `main`). Work package WP-3.4 of the PDF documents plan; it builds on WP-1.2 (`AttachmentShareService`, `documents.sharing`), WP-3.1 (task file parts) and WP-3.2 (`documentSplit`, the HUMAN-member rule).

### What changed and why

A group member can now hand a file of its own conversation to the whole discussion — a document it fetched or was given mid-run — without the model ever naming a storage reference or a conversation.

- **`AgentGroupConfiguration.AttachmentConfig(allowMemberSharing, maxSharedPerDiscussion)`** ([group-conversations.md](../group-conversations.md#members-sharing-files-attachmentconfig)), a new group field, boxed and `NON_NULL` like `documentSplit`, so a group without it saves byte-identical. **A switch, not a defaults block:** null means the tool is never assembled; non-null with `allowMemberSharing != true` means it is still not assembled.
- **`AttachmentConfigValidator`**, called from `AgentGroupStore.create` and `update`: `maxSharedPerDiscussion` must be at least 1 and at most the new operator bound **`eddi.documents.sharing.max-shared-per-discussion`** (default 20, in `DocumentBounds`, documented in the [configuration reference](../configuration-reference.md#documents)). At run time a stored value above a lowered bound is clamped with one WARN (I6).
- **`GroupShareToolsProvider`** (registered in `AgentOrchestrator.buildToolSetup` after the artifact tools) assembles **`GroupShareTool`** (`shareWithGroup(attachments)`) only when: the conversation is a member of the running discussion (`LiveDiscussionRegistry.registrationForMember`), the group's `allowMemberSharing` is `true`, the member agent's own effective `documents.sharing.delegation` is on, and the effective cap is above zero. The gates read configuration and memory only (I8).
- **`GroupShareTool`**: the source is the tool's bound conversation, the target the group conversation of this member turn from the registry — never an argument (I1). Names resolve against the member's `ConversationListing`; the share runs through `AttachmentShareService.share(…, GROUP_SHARE, …)` under the member's `documents.sharing` limits and the same per-turn counter as `converseWithAgent`. Refused per file: a `HUMAN` member who is not the file's owner (conversation or personal-library file: principal id ≠ `OwnerRef.ownerUserId`; team-library file: always, until WP-5b.2 supplies the membership check; owner unknown: always), a name not in the listing (`not found`), the per-discussion cap, and a file the discussion already has. The HUMAN check runs before anything is granted.
- **Delivery.** The live `GroupConversation` gains a persisted list **`memberShares`** (`MemberShare(selector, fileName, mimeType, sizeBytes, sharedByConversationId, deliveredTo)`), and each shared file is also appended to its `attachments` and `attachmentSelectors`. `MemberTurnExecutor.injectAttachments` gets a third branch: on a member's later turns `GroupAttachmentBinder.deliverMemberShares` injects the files shared since (at most `eddi.attachments.max-per-turn`, the rest next turn), and a first turn marks delivered the shares that existed before it read the discussion's files (a snapshot, so a share landing mid-turn is not marked unsent). The sharer is never sent its own file back; a task turn with file parts still gets only its parts.

### Design decisions

- **Live instance, not a store write.** Like the task tools, the tool mutates the instance the discussion loop holds, under its monitor (the cap check, the share and the append are one critical section, so PARALLEL members cannot overshoot the cap); the loop's next running-discussion write (`RunningDiscussionWrites`) persists it. The lists are replaced, never mutated in place, so a member turn iterating them is unaffected.
- **Schema version 9 for `memberShares`.** An older pod would re-save a paused document without the field, losing pending deliveries and resetting the share count, so the bump makes it refuse the document (identity hop from 8). Version 8 belongs to `delegate_to_group` (WP-7.5): it is in no release yet, but builds of `main` with it are deployed, and sharing the number would let them drop the field.
- **A legacy discussion without `attachmentSelectors` gets them seeded from its current files** before the shared one is appended; otherwise a resume would rebuild only the shared file.
- **`enableBuiltInTools` and the whitelist do not gate the tool**, like the document and library tools: `documents.sharing.delegation` is the agent's explicit opt-in.

### Not in this package

- **Manager and Platform Operator:** the "Members may share files" switch and the operator prompt text belong to WP-3.5; nothing in `ui/` changed here.
- A nested `GROUP` member passes the discussion's files down as before; the HUMAN rule is checked against this group's own members only.
- Hop depth is checked on the sharer (`documents.sharing.maxDepth`) but not carried to the members that receive the file, as group files never were.
- A shared file is not signed, so a member that requires peer verification is still delivered it (documented in the "what is not signed" row).
- A view extracted from a file is refused; the file or a part of it can be shared.

```decision-log
| 2026-12-17 | shareWithGroup delivers through the live GroupConversation (memberShares with per-member deliveredTo), schema version 9 | An older pod's re-save would lose pending deliveries and reset the cap count; the bump makes it refuse the document | No bump (fails soft, but loses deliveries); a store write from the tool (clobbered by the loop's next whole-document write) |
```

- Review fixes: a member's pending shares skip unreadable files instead of letting them use the per-turn cap; a first turn marks only the files it was actually given as delivered; the share tool's HUMAN-owner check now includes HUMAN members of nested groups and those recorded in the running discussion (unreadable nested group withholds the tool); duplicate shares are rechecked under the discussion monitor.

**Delivery marking:** a member's shared files are now marked delivered only after its conversation accepted the turn (a turn it rejects while awaiting a human leaves them owed), and a first turn marks no more than eddi.attachments.max-per-turn of them.

**Schema:** `GroupConversation.CURRENT_SCHEMA_VERSION` is now 9 (identity hop from 8) for `memberShares`, so an older pod refuses a document it would re-save without the ledger. Shares are now marked delivered when the member turn is processed (not when `say` returns, so a skipped queued turn leaves them owed), only for entries the current injection wrote, and counted against max-per-turn in the order intake counts them (URL/inline entries and duplicates included).

**Rollout and rollback (schema 9):** the refusal covers the resume paths and, now, `continueDiscussion` (a document from a newer version is refused and the discussion stays COMPLETED). A node that predates schema 9 cannot be given that check: it can re-save a continued discussion without `memberShares`, so finish the rollout before sharing is used. After a rollback, a discussion saved at schema 9 cannot finish a paused approval or human-input flow on the older node (it refuses) until the node is upgraded again; roll forward to recover.

**Whole file vs part:** the first-turn delivery marks match the whole selector (reference, pages, unit, split), so a part of a file never marks the whole-file share delivered.

**Follow-up guard:** `followUpWithMember` refuses a document written by a newer schema, like a continuation (the discussion goes back to COMPLETED).

## shareWithGroup: review follow-ups (2026-12-22)

- **A document of a newer schema version is refused before a continuation or follow-up claims the discussion.** `continueDiscussion` and `followUpWithMember` check the stored document's schema before the `COMPLETED -> IN_PROGRESS` claim, so a refusal no longer depends on handing the claim back (a failed handback would have left the discussion `IN_PROGRESS` with no leg running). The handback after the claim stays for a document replaced by a newer version in between. Tests assert no claim is made.
- **A member-shared file keeps the sharer's hop limit.** Each share stores how far the file has travelled and the sharer's effective `maxDepth`; every later member turn, follow-up and sub-group carries the strictest of them, so a recipient cannot share it on past that limit. A share without the values may not be shared on. The limit binds the recipient's whole conversation, its own files included (under `maxDepth: 1` only the first sharer can share); hops are counted from the discussion, so members sharing in turns do not add up.
- **A share no longer drops the earlier files of a discussion stored without a file list.** The files are listed before the share; if the store does not answer, the share is refused.
- **A follow-up turn receives pending shared files**, like a phase turn, marked delivered once the member processed it.
- **An unresolved withholding decision refuses the share.** When the store cannot say what a file of a refused turn is a view of, `shareWithGroup` shares nothing and asks for a retry.
- **A dropped turn is not an answer and delivers nothing.** A follow-up or phase turn the member conversation skips (busy or paused) records no contribution and leaves pending shared files owed; a follow-up reports an error, a phase turn follows `onAgentFailure`.
- **A replaced member conversation gets the hop state recomputed**, so files the ended conversation had shared keep that share's depth and limit.
