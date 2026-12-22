## 🔒 fix(documents): team library review findings: approval bound to the file, current membership, grants and cards (2026-12-22)

**Repo:** EDDI (`feat/doc-team-add`) — review round on WP-5b.2. Supersedes the matching points of the 2026-12-20 entry.

### What changed and why

- **The approval is bound to the file it named.** The approved call looked its `file` argument up again, so a position or name could mean another file after the pause. `LibraryToolsProvider` now contributes a `ToolRequestResolver` for `addToTeamLibrary` whose fingerprint covers the conversation, the team and the file's root: the resume refuses a changed call, and the tool adds only a root whose fingerprint matches the one the approved call carries (`ApprovedCallScope.approvedCall`).
- **The add needs the contributor's current membership.** After a pause, membership came from the step snapshot taken before it. The tool now requires the identity bound to the executing call to be the conversation user's own, with the team in its subjects. An administrator's approval on the user's behalf, and an approval without the user's token, therefore no longer add; the user adds in the Manager.
- **An unreadable roster is its own state** (`GroupFacts.rosterUnreadable`), not a member named `unverifiable` that a user id could equal.
- **A group turn asks again on every list and open**, so a HUMAN member who joins mid-turn closes the team libraries.
- **Grants are conditional on the owner.** `IAttachmentStore.grantAccessIfOwnedBy` (both stores) checks the root's owner and writes the grant in one step, so a document moved between the lookup and the grant is not granted. Used by the personal and the team open. Grants already given are not withdrawn; documented in [Workspaces](../workspaces.md#team-document-libraries).
- **No memory card for a team document.** Cards are recalled without a team check and would follow a member out of the team.
- **A download is recorded only once there is something to send** (not for an unsatisfiable range or a failed read).
- **A2A conversations get no team library either.** After merging the A2A peer mark (#1721), listing, opening and adding a team document refuse a conversation a peer reached, like the personal library.
- **A lost audit record is visible:** `eddi_document_library_audit_lost_total` and a WARN; the trail is documented as best effort.

### Design decisions

- The binding uses the existing request-pinning mechanism (`ToolRequestResolver` fingerprint and `ApprovedCallScope.approvedCall`), not a new one. It is not an `ApprovalBoundToolExecutor`: the mandatory rule already gates every call.
- Refusing the administrator-on-behalf add is deliberate: no current membership of the user can be read in that turn, and the approver's memberships must never stand in for it.

## 🔧 fix(build): third-party license step no longer asks Central for descriptors; steadier health test (2026-12-22)

**Repo:** EDDI (`feat/doc-team-add`) — unrelated to the team library; carried here because this branch was being pushed anyway.

- `license-maven-plugin` `generate-third-party` (profile `license-gen`) sets `useRepositoryMissingFiles=false`. The lookup asked Maven Central for third-party descriptor artifacts that do not exist on every full build, and Central's HTTP 429 answers then failed the build. `THIRD-PARTY.txt` is unchanged and the step is much faster.
- `HealthOutcomeEvaluatorPendingMarksTest.keepIsBounded` ran with the class's 100 ms shutdown grace although it only checks the bound, so a slow runner could assert before the write thread had run. It now uses a longer grace and waits for the write.

## 🔒 fix(docs-site): parse5 8.1.1 for GHSA-wp8c-jm64-5g84 (2026-12-22)

**Repo:** EDDI (`docs-site/`) — also unrelated to the team library, carried on this branch.

`docs-site/package-lock.json` moves `parse5` 7.3.0 → 8.1.1 (advisory range `>= 7.0.0, < 8.1.1`). `hast-util-from-html` 2.0.3 → 2.1.0 accepts parse5 8, so no `overrides` entry is needed, and `entities` moves 6.0.1 → 9.0.0 with it. Only `starlight-links-validator` uses the parser; the built site is byte-identical to the one before (130 pages), and the validator still rejects a broken raw HTML link.

## 🔒 fix(documents): team reads need the current membership; grant, pin and half-done add (2026-12-22)

**Repo:** EDDI (`feat/doc-team-add`), second review round.

- **List and open need the current membership.** A turn resumed by an administrator, or without the user's token, took the teams from the snapshot saved before the pause, so it listed and opened team documents for a user who had left. Only the token bound to the turn counts now, for list, open and add. The snapshot only keeps `addToTeamLibrary` assembled, so an approved call finds its tool and is told why it is refused. Schedules and self-continuations have no token and get no team library; a standing team's cadence run is admitted by `TeamAdmission` without membership, as before. The personal library is unaffected.
- **MongoDB: the conditional grant is fenced in its write.** A grant that stalled past its lease could land after another node had moved the document. The owner condition is now part of the root update that writes the grant. PostgreSQL already had it in the locking `UPDATE` of the same transaction.
- **One lookup per add call.** Two add calls of one batch with the same arguments shared a lookup, so the first could be pinned to the second's file.
- **MongoDB: a half-done team add can be finished.** The move sets `unfinishedAddFrom` on the root and the last step removes it. The same conversation, team and user repeating the add completes it (tool and REST); every other call on a library file is refused as before.
- **REST removal and restore are audited before the read-back**, which can fail.

## 🔒 fix(documents): a repeated team add writes nothing on a document that moved on (2026-12-22)

**Repo:** EDDI (`feat/doc-team-add`), third review round.

- **MongoDB: the repeat is fenced.** Finishing a half-done add no longer rekeys the views (the first attempt did that before it marked the root), and the first write after the check is conditional on the root still being the team's and still marked. Without a match nothing else is written; the eviction and the removal of the mark test the owner too. Left open, both only past a lapsed lease: the grant row is written after the fenced write, so a move in between can be followed by that one row; and the eviction tests the owner by re-reading it, its own deletes are unconditional (it applies the per-document cap, keeping the adding conversation).
- **A removal ends a half-done add.** `softRemove` clears the mark, so restoring the document does not reopen the add. The in-memory test store now does the same, and clears it on a move.
- **Documented:** what the `AGENT_ORIGINATED` refusal cannot see (a stored credential used through a host name not listed in `eddi.hitl.oversight.self-hosts`), in [Document Handover](../document-handover.md#team-libraries-in-a-conversation).

