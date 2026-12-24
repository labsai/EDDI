## A standing team's scheduled run reads the files handed to it (2026-12-24)

**Repo/branch:** EDDI, `fix/standing-team-library-pickup`

A live test handed a file to a standing team. The team's cadence pulled the task, but its agent had no library tools, because `LibraryToolsProvider` gave up without a verified user before it asked the team admission. The task still ended as done.

**What changed**

- A member turn of a cadence run gets `listLibraryDocuments` and `openLibraryDocument` for the team libraries that admit the run (`TeamRunLibraryTools`). It gets nothing else: no personal library, save, add, removal or memory card. The rule itself is the documented one ([Document Handover](../document-handover.md#a-standing-teams-scheduled-run)).
- `TeamLibraryEnvironment` calls a discussion a cadence run only when the asking conversation belongs to a member of the discussion running now, a cadence started it, and it is in its first round. Before, the stored flag of any discussion named in the turn's context was enough, and it stays set when a person continues the finished discussion. It is also stored only when the run pauses or ends, so the running discussion is the only source now.
- In a cadence run, a HUMAN member with the id of the cadence's creator no longer counts as a verified member.
- `DocumentLibraryService` takes such a run as a `TeamRun`, which holds no user id. Its audit records name `system:team-cadence` and the discussion ([Audit Ledger](../audit-ledger.md#team-library-records)).

**Decisions**

- A person's continuation or follow-up of a cadence discussion is not the schedule's run and gets no team documents without their own membership; that now holds for a signed-in creator who continues the discussion too. A run that paused for the approval of a phase and goes on is still the schedule's run.
- A failed tool call does not fail a task. That is how every task works, so it is documented and not changed here ([Team Handoff](../team-handoff.md#files-with-a-handoff)).

## A library document is read on the turn it is opened (2026-12-24)

**Repo/branch:** EDDI, `fix/standing-team-library-pickup`

`openLibraryDocument` made a document a file of the conversation, but the tools that read files were assembled only when the conversation already had one. A run or a discussion with a single turn could never read what it opened.

**What changed**

- A turn that is offered `openLibraryDocument` also gets `readAttachment`, `listAttachments` and, with `documents.structure` on, the document tools. This holds for personal and team libraries, 1:1 and group turns, LAZY loading and a turn resumed after an approval.
- The answer of `openLibraryDocument` says to read the file now.

**Decision:** the tools are assembled at the start of the turn, not added while it runs, so the tool ceiling, the approval rules, LAZY loading and the resume treat them like any other tool. An agent with a library therefore sends their descriptions on turns without a file; an agent without one sends what it sent before.
