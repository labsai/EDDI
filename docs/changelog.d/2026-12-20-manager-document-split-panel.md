## Manager: document-split panel and member file sharing for groups (WP-3.5) (2026-12-20)

**Repo / branch:** EDDI, `feat/manager-document-split-panel`

**What changed:** a group designer can now set a group's `documentSplit` and `attachmentConfig` blocks in the collaboration settings (the group page, **Edit**), instead of editing JSON.

- **"Split a document across the team"** (`ui/packages/app-kit/src/components/groups/group-document-split-editor.tsx`, mounted in `group-advanced-editor.tsx`) holds these controls:
  - the **Enabled** switch;
  - **Instruction per chapter**, with `{unit.title}`, `{unit.pages}` and `{document.name}` as buttons that insert at the cursor;
  - **Assign**: round robin, or by role, choosing from the non-HUMAN members' roles;
  - **Merge**: moderator synthesis or concatenate;
  - **Chapters per member**, **Parallel chapters** and **Cost ceiling per chapter**;
  - **On failure**: note the gap, or fail the discussion;
  - a read-only capacity line, "N member(s) × M chapters = at most N×M tasks", where N counts the members the backend's `DocumentSplitSource.takers` would hand chapters to.

  No estimate is computed in the UI. The help text says that a run above `protocol.maxCostPerDiscussion` is refused when it starts, with both amounts.
- **"Members may share files"** writes `attachmentConfig.allowMemberSharing` and an optional `maxSharedPerDiscussion`. Its help text names the agent-side gate (`documents.sharing.delegation`) and the HUMAN-owner refusal.
- `ui/packages/app-kit/src/lib/group-live-keys.ts` is the one list of `documentSplit` keys the Manager renders. `ui/manager/src/lib/documents/__tests__/group-live-keys.test.ts` reads `DocumentSplitConfigValidator.LIVE_KEYS` from the Java source and fails on a UI key the backend refuses. Its parser stops at the set's own closing line, so the `BID` and `HIERARCHICAL` entries of `ENUM_VALUES` further down never count as live.
- The group summary in `group-config-panel.tsx` shows a row for each enabled block.
- Types: `AgentGroupConfiguration` in `@eddi/app-kit` gains `documentSplit?` (`DocumentSplitConfig`) and `attachmentConfig?` (`GroupAttachmentConfig`). `TaskDefinition` in `@eddi/core/groups` gains `attachments?` (`TaskAttachmentRef[]`).
- The MSW fixture `grp6` (the TASK_FORCE group) carries both blocks, including a `split` key the panel does not render.
- Strings are under `groups.documentSplit.*` and `groups.attachmentConfig.*` in all eleven app-kit locales.
- [`docs/group-conversations.md`](../group-conversations.md) has an "In the Manager" paragraph for each feature.

**Platform Operator:** `BODY_DOCUMENTS` gains a paragraph covering:

- what `documentSplit` does at a PLAN or EXECUTE phase, with chapters merged to fit the team;
- why a run answers "Document split refused": the cost estimate, a library PDF with a HUMAN non-owner, or a team too small for the document;
- `shareWithGroup` with its two gates. It refuses any file a HUMAN member does not own, a conversation upload included, which is broader than the split's rule;
- the hop limit that travels with a shared file: once a member has shared under `sharing.maxDepth: 1`, the others can share nothing more in that discussion.

Two lines of the same section were out of date and are corrected: `addToTeamLibrary` and an A2A call carrying a file do need an approval no agent setting removes (the prompt said no tool does), and `audio.*` is no longer named as unavailable.

The paragraph points at the `group-conversations` page. The allow-list is unchanged.

The read_write prompt was almost at its 125,000-character cost budget. To make room, these paragraphs were tightened. No rule was dropped, but some wording was: "not tasksVerified" and the unparseable-verdict metric name, which `docs/metrics.md` and the group page carry. The tightened paragraphs:

- rejected rule pauses (`onRejection` REVISE);
- TASK_FORCE `maxReworks` and unparseable verdicts (the metric name was dropped; the docs page carries it);
- the SERVICE judge;
- human tie-breaks;
- standing-team writeback;
- parked cadence runs;
- the `mcpcalls` `maxResponseSizeInBytes` sentence.

Revision note: `revisions/2026-12-20-manager-document-split-panel.txt`, with its lineage fragment.

**Design decisions:**

- **Location.** The plan put the panel under `ui/manager/src/components/groups/` and the key list under `ui/manager/src/lib/documents/`. The group editor moved to `@eddi/app-kit` in phase 5, and a package cannot import an app, so both live in app-kit: `components/groups/` and the flat `lib/`, which its `exports` map already covers. Tests stay in the Manager's suite, which also covers app-kit.
- **Untouched means absent, and untouched blocks are written back as loaded.** The editor holds each block as the stored object and replaces it only on an edit, so a save of another field writes it back byte-identical, an explicit `null` included. A field left empty is never written; its placeholder shows the default. Keys without a control (`split.*`, `waitForStructure`, `retryOnOtherMember`) ride along.
- **Switching off.** Switching off removes the block, with two exceptions, both because a `split` decides how configured tasks' file parts resolve: a block that sets `split` stays, with `enabled: false`, and a stored block that was not enabled to begin with comes back exactly as stored. Switching back on in the same session restores every key the switch dropped, the ones without a control and the edits made to a block that was stored as off included. The member-sharing switch works the same way.
- **Stored values not offered.** A stored value the form does not offer, such as `assign: BID`, `merge.strategy: HIERARCHICAL` or a role no member has any more, is shown as stored and kept, never coerced.
- **Roles.** Compared as the backend does (`equalsIgnoreCase`). `createGroup` and `updateGroup` trim member roles, for every editor that writes a group: the backend compares a role as stored but strips the name after `ROLE:`, so a padded role matched nothing. A stored padded role is trimmed on the group's next save.
- **Client-side checks.** These mirror `DocumentSplitConfigValidator` for the rendered keys and block the save: counts of at least 1 and at most 50 or 100; a cost above 0; only the three placeholders in the instruction; a role for "By role"; a member that can take a chapter.
- **Where the panel shows.** It shows only for TASK_FORCE and CUSTOM groups, the styles with a PLAN or EXECUTE phase, or wherever a block is already stored, so that the block can be removed. Member sharing shows for every style.
- **Not done.** Server refusals are not mapped to fields; the toast keeps the backend's sentence, which names the field. `retryOnOtherMember`, `waitForStructure` and `split.*` have no controls, as the plan's UI spec has none.

**Tests:**

- `group-document-split-editor.test.tsx` covers minimal writes, byte-identical untouched saves, switching off and back on, live options, stored values, roles, the capacity line, placeholders and the bounds. It was mutation-checked with 16 mutants, all killed.
- `group-live-keys.test.ts`.
- New cases in `group-config-panel.test.tsx` and `system-prompt.test.ts`.

**Next:** WP-4.6 (processing chips) builds on this panel. When `assign=BID` or `merge.strategy=HIERARCHICAL` go live in the backend, append them to `group-live-keys.ts` in the same PR.
