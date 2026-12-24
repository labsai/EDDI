## A standing team's scheduled run reads the files handed to it (2026-12-24)

**Repo/branch:** EDDI, `fix/standing-team-library-pickup`

A live test handed a file to a standing team. The team's cadence pulled the task, but its agent had no library tools, because `LibraryToolsProvider` gave up without a verified user before it asked the team admission. The task still ended as done.

**What changed**

- A member turn of a cadence run gets `listLibraryDocuments` and `openLibraryDocument` for the team libraries that admit the run (`TeamRunLibraryTools`). It gets nothing else: no personal library, save, add, removal or memory card. The rule itself is the documented one ([Document Handover](../document-handover.md#a-standing-teams-scheduled-run)).
- `TeamLibraryEnvironment` calls a discussion a cadence run only when the asking conversation belongs to a member of the discussion running now, a cadence started it, and it is in its first round. Before, the stored flag of any discussion named in the turn's context was enough, and it stays set when a person continues the finished discussion. It is also stored only when the run pauses or ends, so the running discussion is the only source now.
- In a cadence run, a HUMAN member with the id of the cadence's creator no longer counts as a verified member.
- The run is admitted only when the cadence's creator is an administrator or in the team. Their teams are those recorded with the schedule, less the ones their last sign-in no longer listed (`ScheduleFireExecutor.cadenceCreator`), and each fire asks again. When the user directory cannot be read, the recorded teams do not stand in for the answer: the run goes on without the library, unless its creator is an administrator. `UserDirectory.lookup` hides such an outage, so this asks through the new `lookupOrThrow`. Whether a schedule may fire at all is decided as before. `TeamCadenceService` puts the admitted team space, and nothing else about the creator, on the discussion (`cadenceLibrarySpace`), where it survives a pause.
- A member's turn counts as the run's only when the group engine started it (`IConversationService.DiscussionTurnHandler`). A rerun of a member's conversation during the run gets no library. The mark also says that the turn was started for a cadence run, so a member's turn that outlives the run (a timeout that skips the member) gets none either. A follow-up to a finished run is no such turn, also after the group rejected a tool call it paused on.
- Whether a turn belongs to a cadence run is decided before the user's identity. A member who starts after the cadence's creator approved a phase would otherwise have read that person's own library, and so would any member with `eddi.documents.library.allow-self-asserted` on. Such a member also recalls no memory card.
- HUMAN members of the configuration the running discussion was started with count too, in every discussion.
- `DocumentLibraryService` takes such a run as a `TeamRun`, which holds no user id. Its audit records name `system:team-cadence` and the discussion ([Audit Ledger](../audit-ledger.md#team-library-records)).

**Decisions**

- The creator's membership is consulted only to narrow. They own the discussion, so without it somebody who left the team, or who was only given EDIT on its group, could have had a cadence read team documents to them.
- A paused run keeps the answer about its creator from its start: the discussion does not hold the schedule it would have to ask again.
- A cadence whose schedule has no record of its creator's teams still fires, but its run gets no team library tools, unless its creator is an administrator. Deleting the cadence and creating it again records the teams. Such runs never had library tools, so nothing is taken away.
- The creator's teams are read from the database at every fire, not from a server's cache, so a membership another server removed counts at once.
- A person's continuation or follow-up of a cadence discussion is not the schedule's run and gets no team documents without their own membership; that now holds for a signed-in creator who continues the discussion too. A run that paused for the approval of a phase and goes on is still the schedule's run.
- A failed tool call does not fail a task. That is how every task works, so it is documented and not changed here ([Team Handoff](../team-handoff.md#files-with-a-handoff)).

## A library document is read on the turn it is opened (2026-12-24)

**Repo/branch:** EDDI, `fix/standing-team-library-pickup`

`openLibraryDocument` made a document a file of the conversation, but the tools that read files were assembled only when the conversation already had one. A run or a discussion with a single turn could never read what it opened.

**What changed**

- A turn that is offered `openLibraryDocument` also gets `readAttachment`, `listAttachments` and, with `documents.structure` on, the document tools. This holds for personal and team libraries, 1:1 and group turns, LAZY loading and a turn resumed after an approval.
- The answer of `openLibraryDocument` says to read the file now with the tools for reading files, and to say so when there are none (a tool ceiling can remove them).

**Decision:** the tools are assembled at the start of the turn, not added while it runs, so the tool ceiling, the approval rules, LAZY loading and the resume treat them like any other tool. An agent with a library therefore sends their descriptions on turns without a file; an agent without one sends what it sent before.
