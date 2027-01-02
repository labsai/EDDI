# Cross-Team Handoff

A standing team ([group workspace](group-conversations.md#standing-teams-i13)) works its own backlog. **Handoff** lets another team, or a standalone agent, file a task into that backlog without a human copying it over: a research board's vote winner goes to the account desk, an inbound-leads agent passes a warm lead to the right team.

It is two-sided consent enforced by code, not by prompt, and it is off unless both sides opt in.

## The model

```
 source (agent or group)                              target (group)
 ┌──────────────────────────┐                  ┌───────────────────────────────┐
 │ teamHandoff / handoffConfig│  handoff_to_team │ handoffConfig.accept.from      │
 │   .targets  ──────────────┼──────────────────▶   lists the source (agent:ID or │
 │ (or onDecision rules)     │                  │   group:ID), with a mode       │
 └──────────────────────────┘                  └──────────┬────────────────────┘
                                                          │ REVIEW (default)      │ AUTO
                                                  intake inbox ── human accepts ──▶ backlog (PENDING)
```

- **An edge exists only if both sides name each other.** The source lists the target (`targets`); the target lists the source (`accept.from`). An author with EDIT on agent X who lists group Y gains nothing until Y's owner accepts `agent:X`. Accepting `agent:X` trusts everyone who can edit X, so accept deliberately.
- **No identity crosses the boundary.** The source proposes *data* (a task). The receiving team's cadence runs the task under that team's own creator. A conversation with an anonymous visitor can hand off, because authority comes from the two configs, not from the caller.
- **The source is derived by the engine**, never taken from the model or the client: `memory.getAgentId()` for a standalone agent, the membership-checked live discussion's group id inside a group. Inside a group turn the **group's** policy governs and the agent's own `teamHandoff` is ignored, so a member cannot hand off as itself to get around the group.
- **Absence is off.** No `teamHandoff` / `handoffConfig` means the tool is never assembled: it costs no prompt tokens and cannot be argued with. A group with only `accept` receives but never sends.

## Receiving: `handoffConfig.accept`

```json
"handoffConfig": {
  "accept": {
    "from": [
      { "source": "group:66aa...radar",   "mode": "AUTO",   "maxPerDay": 20 },
      { "source": "agent:66bb...inbound", "mode": "REVIEW", "maxPerDay": 30 }
    ],
    "maxPerDay": 50,
    "maxInbox": 50
  }
}
```

| Field | Default | Ceiling | Meaning |
| --- | --- | --- | --- |
| `from[].source` | required | | `agent:<id>` or `group:<id>`. Exact ids. **Wildcards are refused at save time** (explicit ids keep consent auditable). |
| `from[].mode` | `REVIEW` | | `AUTO` lands as a `PENDING` task in the backlog, which a cadence may pull at once. `REVIEW` lands in the **intake inbox**: not in any task list, so no cadence can pull it until a human with EDIT on the team accepts it. |
| `from[].maxPerDay` | none | 500 | Per-source cap per UTC day. |
| `maxPerDay` | 50 | 500 | Team-wide intake per UTC day, all sources together. |
| `maxInbox` | 50 | 100 | Pending REVIEW items held at once. |

At most 100 `from` rules. Out-of-range caps are clamped to the ceiling; a non-positive team-wide cap takes the default.

`REVIEW` is the default on purpose: the text crosses a trust boundary and will eventually be read by that team's models. Move a source to `AUTO` once its accepted-unedited history justifies it.

## Sending from a standalone agent: `teamHandoff`

A field on an LLM task (next to `toolQuotas`). It is JSON-only; the Manager has no form for it.

```json
"teamHandoff": {
  "targets": [
    { "alias": "account-desk", "groupId": "6650a1...", "description": "Warm inbound leads needing an account owner", "defaultPriority": 5 }
  ],
  "maxPerTurn": 2,
  "maxPerConversation": 5,
  "maxDescriptionChars": 2000
}
```

| Field | Default | Ceiling | Meaning |
| --- | --- | --- | --- |
| `targets[]` | | 20 | As for a group, see the table below. |
| `maxPerTurn` | 2 | 5 | Accepted handoffs per turn. |
| `maxPerConversation` | 5 | 50 | Handoffs per conversation. |
| `maxDescriptionChars` | 2000 | 4000 | |

Out-of-range values are clamped to the ceiling, and a non-positive value takes the default.

The task also needs `enableBuiltInTools: true`; if it has a non-empty `builtInToolsWhitelist`, that list must name `team_handoff`.

## Sending from a group: `handoffConfig`

```json
"handoffConfig": {
  "targets": [ { "alias": "account-desk", "groupId": "6650a1...", "description": "...", "defaultPriority": 5 } ],
  "toolParticipants": "MODERATOR",
  "maxPerTurn": 2,
  "maxPerDiscussion": 10,
  "maxDescriptionChars": 2000,
  "onDecision": [
    { "target": "account-desk", "decisionTypes": ["VOTE"], "requireWinner": true,
      "subjectTemplate": "Research account: {decision.winner}",
      "descriptionTemplate": "{decision.outcome}",
      "priority": 7 }
  ]
}
```

| Field | Default | Ceiling | Meaning |
| --- | --- | --- | --- |
| `targets[]` | | 20 | `alias` is `[a-z0-9-]{1,40}` and unique; `description` (at most 300 characters) is shown to the model; `defaultPriority` 0..10 (default 5). The group id is **not** checked at save time, so an agent ZIP that names a team this instance does not have still imports; an unresolvable target is dropped at runtime with one `WARN`. |
| `toolParticipants` | `MODERATOR` | | Who gets the tool in a discussion: `ALL`, `MODERATOR` or `ROLE:<role>`. One filer per discussion is cheaper and less spammy. The group setting alone does not hand anyone the tool: each eligible member's LLM task also needs `enableBuiltInTools: true` and, if it has a non-empty `builtInToolsWhitelist`, `team_handoff` in that list. |
| `maxPerTurn` | 2 | 5 | Accepted handoffs per member turn. |
| `maxPerDiscussion` | 10 | 50 | Handoffs per discussion made through the `team_handoff` tool, atomic under parallel phases and persisted across pause and resume. Handoffs filed by matching `onDecision` rules do not count against it. |
| `maxDescriptionChars` | 2000 | 4000 | |
| `onDecision[]` | | 20 | See below. Each rule: `target`, `decisionTypes`, `requireWinner` (default `true`), `subjectTemplate`, `descriptionTemplate`, `priority`, and the optional `topN` (1 to 10) for a ranked handoff. |

### Decision rules: no LLM in the loop

A rule files a handoff when the discussion **completes** with a matching structured decision, so a vote winner reaches the next team even if no model remembers to call the tool.

- Matches on the decision's `type` (`VERDICT`, `VOTE`, `AGREEMENT`, `AWARD`), never on the method that produced it, so a human tie-break (`tiePolicy`) or any future producer is handled alike.
- `requireWinner` (default `true`) skips a tie instead of filing "Research account: ".
- Templates support exactly `{decision.winner}`, `{decision.outcome}`, `{decision.type}`, `{decision.method}`, `{decision.phase}`, `{decision.candidate}`, `{decision.rank}` and `{decision.votes}`, substituted in **one pass as data**; each template is at most 1000 characters. A winner or candidate string that contains braces or template syntax comes through literally and is never evaluated. Without `topN`, `{decision.candidate}` is the winner, `{decision.rank}` is `1` and `{decision.votes}` is the winner's weighted total (empty when the decision carries no vote tally).
- Idempotent while the handoff is retained: the dedupe key is `decision:<discussion>:<round>:<rule index>`, so a completion processed twice files once, and a new round is a new decision. The key lives with the task's origin, so deleting the backlog task (or declining its inbox item and letting the tombstone age out) forgets it, and processing the same decision again can file it again.
- Without `topN` a rule files one task, from `winner`.

#### Ranked handoff: `topN`

`topN` (1 to 10, absent by default) makes a rule file one task for each of the top N options of a `VOTE`, for example a research team handing its five best-ranked accounts to the account desk as five tasks:

```json
{ "target": "account-desk", "decisionTypes": ["VOTE"], "topN": 5,
  "subjectTemplate": "Research account #{decision.rank}: {decision.candidate}",
  "descriptionTemplate": "{decision.candidate} received {decision.votes} weighted votes. {decision.outcome}" }
```

- **The ranking comes from the vote's own tally** (`decision.tally.totals`, option to weighted total); no new voting happens. Rank 1 is always the decision's `winner`, which a moderator or human tie-break may have chosen among tied options. The other options follow by weighted total, highest first.
- **Ties** below rank 1 are ordered by option text, so the order is the same however a store returned the tally. A tie at the cutoff is not widened: exactly N tasks are filed, and the option that sorts later by text is the one left out.
- **A tie for first place files nothing** under the default `tiePolicy: NO_DECISION`: the vote ends as a `NONE` decision, which no rule matches. To hand off the top N even then, set `tiePolicy` to `MODERATOR_DECIDES` or use the human tie-break ([Voting](group-conversations.md#voting)). Either one turns the tie into a `VOTE` whose winner is rank 1.
- **Short lists.** Below rank 1, only options that received a positive weighted total are candidates. If fewer than N options did, the rule files what exists. Rank 1 is the winner even at a total of 0: under `MODERATOR_DECIDES` or the human tie-break a failed quorum is also settled by a pick, and that pick is filed first.
- **Other decision types.** Only a `VOTE` tally is ranked. A rule that lists `VOTE` together with another type files the same single task as without `topN`, under the same key, when the other type matches.
- **Save-time checks.** A save fails when `topN` is outside 1 to 10, when `decisionTypes` does not include `VOTE`, or when `subjectTemplate` does not use `{decision.candidate}` within its first 100 characters. The receiving team refuses a task whose subject matches an open one (case ignored), and the subject is cut at 200 characters, so without the candidate early in the subject every rank after the first would be dropped as a duplicate.
- **Idempotent per candidate.** Each task's dedupe key appends a hash of its candidate to the rule's key, so a reprocessed completion files each candidate once, even if its rank changed.
- **The receiving team's limits apply to each task.** Each candidate is filed on its own, in rank order, through the same consent, `maxPerDay`, inbox, backlog and admission checks as a single handoff, and in `REVIEW` mode each one waits in the inbox. N tasks use N day-cap slots. The first refusal that would also refuse every later candidate (not accepted, loop, day cap, full inbox or backlog, store unavailable) ends the rule, so the top ranks get the slots that are left. That refusal is recorded and streamed; the candidates after it are not attempted. Handoffs from `onDecision` rules still do not count against the sender's `maxPerDiscussion`.

## The tool

`handoff_to_team(team, subject, description, priority?, reference?, hypothesis?, metric?, target?, reviewDate?, attachments?)`, approval source **`team`**. The bet fields file the work as a bet; `attachments` exists only when files may go with a handoff ([Files with a handoff](#files-with-a-handoff)).

- `team` is a JSON-schema **enum of the aliases** the source declared; the id is resolved server-side. The model cannot address a team nobody listed.
- `reference` is a free-text pointer (a shared artifact name or the decision it came from); inside a group it is resolved against the discussion's artifacts to an `artifactId` for provenance.
- The reply is one sentence written for the model, e.g. *"Handed off as "X"; it is waiting for that team's review."*, *"Already handed off earlier (status PENDING) — not filed again."* (an idempotent success, so a retry after a timeout is safe), or a refusal with its cause (not accepted, daily limit with reset time, inbox full, loop, too long) phrased so that it does not invite a blind retry.

### Files with a handoff

A handoff is picked up later — usually by the receiving team's token-less cadence, possibly for other people — so a file cannot stay the sending conversation's (it would dangle) or go into the user's personal library (the wrong owner). A file goes with a handoff **only into the receiving team's [document library](document-handover.md#team-libraries-in-a-conversation)**, with the user's own confirmation, and the handoff records the document's library name. There is no handoff-owned storage, and no run acts as the person who filed it.

```json
"documents": {
  "library": { "enabled": true, "promote": "TOOL", "scopes": ["self", "team"], "teams": ["team:engineering"] },
  "sharing": { "handoff": true }
}
```

- **When the argument appears.** Only for a standalone agent (a 1:1 conversation) whose task sets `documents.sharing.handoff: true` (default `false`), and only when at least one target can take files: a target can when its group is **filed in a team space** whose team path is at most 200 characters (so that the names of the documents always fit the task whole) and the turn could [`addToTeamLibrary`](document-handover.md#team-libraries-in-a-conversation) that team — team libraries enabled, a verified user who is a member by the current token, `library.enabled` with `promote: TOOL`, `team` in `library.scopes` (and allowed by the operator), and `library.teams` naming the team. With `sharing.handoff` off the tool's specification is exactly the one without files. A group member's turn never gets the argument: it cannot pause for the user.
- **`attachments`** lists names of files of the conversation, as `listAttachments` shows them (a part names its whole file), at most `sharing.maxFilesPerShare` (5).
- **The user's confirmation.** Every call that carries files to a target that can take them is paused by a [mandatory approval](hitl.md#mandatory-approvals) with reason `team-library-add` that only the conversation's own user can usefully give, whatever the agent's `exempt` patterns say. The approver reads which team and which files, from server-resolved values only. While a large PDF among the files is [not read completely yet](document-handover.md), this confirmation is not asked for: the call hands off nothing, the reading starts if nobody asked for it, and the reply says so. The agent can make the same call again when the reading is done, and the user is asked then. An approval that the agent's own `requireApproval` patterns ask for still pauses the call; it is not the user's confirmation of the add, so a call approved that way is asked about again.
- **What is checked again when the approved call runs**, as for `addToTeamLibrary`. *The user's current membership* of the receiving team, read from their own sign-in: a user who left the team during the pause, an administrator approving on their behalf, or an approval without the user's token (a channel button, for example) moves nothing. *The files and the receiver*: the approval is bound to the conversation, the receiving group, its team and exactly the files it named, so a name that means another file by then is refused. The arguments of such a call cannot be amended at all: any amendment is refused with `400` and the pause stays open ([mandatory approvals](hitl.md#mandatory-approvals)). *Withheld files*: a file of a message an input guardrail refused never goes, also when it was refused during the pause (a file that an earlier, accepted message carried is not withheld); if it cannot be determined which files are withheld, none goes. When one of these checks fails as the approved call runs, no file moves, **nothing is handed off** and the reply says why; the agent can hand off without the files or ask again.
- **Nothing moves before the handoff can be filed.** The files are added to the team library after the consent, loop, text, cap, admission, duplicate and capacity checks have passed, and at most once (a lost compare-and-set retries the write, not the add). A handoff refused by any of those checks moves no file and says so; one refused only after the add, because another write to that workspace came in between (the same work was filed or declined, or the inbox or backlog filled up), says the files stayed in the team library. A large PDF that turns out not to be read between the confirmation and the add stops the handoff: nothing is recorded, so the same handoff can be made again later and is not a duplicate. All files are checked before the first one is added, so normally none has moved then; in the short time between that check and a file's own add, files added before it stay in the team library, and the reply names them. A handoff made again names a file that the same user already added to that team's library, as long as the document has not been removed; nothing is added twice. When some of several files cannot be added or checked for another reason (the library is full, the store failed), the handoff is filed with the others, and the reply names each file that did not go and why; after a store failure it also says that the file may have moved all the same ([an add that failed half way](document-handover.md#team-libraries-in-a-conversation)).
- **What is recorded.** The handoff's origin keeps the documents' names (`team:<path>/<slug>`) and titles under `documents` — never a storage reference, which the intake view (`GET …/handoffs`) would otherwise show to everyone with VIEW on the receiving group. The service refuses to record anything that is not a document of the receiving team's library. The task the receiving team's run reads names the documents in a closing paragraph; for a `REVIEW` handoff that paragraph is added when a person accepts it, so editing the description cannot drop it.
- **The pickup.** The receiving team opens a document with `openLibraryDocument("team:<path>/<slug>")` under the team library's own admission: a standing team's cadence run reads it only when its group is filed in the space and the cadence's creator is an administrator or in the team, and its agent must have `library.enabled` and name the team in `library.teams` or be filed in the space. The run needs nobody's token, gets only the tools to list and open team documents, and reads the file on the turn it opens it ([a standing team's scheduled run](document-handover.md#a-standing-teams-scheduled-run)). A document it cannot open does not fail the task: the agent is told so and answers, and the task ends as the team's VERIFY phase judges that answer. A verifier sees the answer, not the failed tool call, and a verdict that cannot be read passes the task unless `taskListConfig.onUnparseableVerdict` is `FAIL`. For tasks that depend on a file, ask in the member's prompt that an answer say when the file could not be read, and have the verifier fail such an answer.
- **The name is the only link to the file.** The task carries the document's name, not the file the sender approved, and `openLibraryDocument` opens whatever the team's library holds under that name when the run gets to it. A removed document keeps its name until it is purged (`eddi.documents.library.removal-grace-days`, 30): in that time the run is told there is no such document, and a restore brings the same file back. The name becomes free when the purge deletes the document, or at once when its contributor or an administrator [moves it to another team](document-handover.md#team-libraries-in-a-conversation). If a file of the same title is added to the team's library after that, the run opens the newer file and nothing tells it so. The task is not pinned to the file: the run takes the name from the task's text, so opening does not know which handoff it serves, and a storage reference cannot be kept on the origin, which the intake view shows. Before you remove or move a document, check for pending handoffs and backlog tasks that name it.
- **Otherwise the handoff carries no file, and says why** — the receiving group is not filed in a team space, the agent's `library.teams` does not name the team, the user is not a member, team libraries are off — and is filed without it. A name that matches no file is reported the same way.
- **Audit.** The add is the team library's `TEAM_LIBRARY_ADDED` record (with `actingAs: USER`; the library entry records `approvedBy`); a filed handoff adds one `TEAM_LIBRARY_SHARED_ONWARD` record per document, naming the handoff and the receiving group ([audit ledger](audit-ledger.md#team-library-records)).

## Safety rails

| Concern | Rail |
| --- | --- |
| Loops | Self-handoff refused; a cycle (the target already in the work's lineage) refused; hop limit `eddi.groups.handoff.max-hops` (default 3). The cadence stamps the lineage of the tasks it pulled onto the discussion, so A to B to A is caught even though the second filing happens in a new discussion. A declined handoff is remembered for `eddi.groups.handoff.decline-memory` (default `P30D`). |
| Abuse | Per-turn, per-run and per-day caps; the day caps are database-atomic across pods (the `toolQuotas` store), so there is no overshoot. A refused attempt gives its slots back. |
| Duplicates | Identical handoffs dedupe before insert across the backlog, the inbox and decline tombstones; the check re-runs on every compare-and-set retry. |
| Text | Control and format characters (including bidi overrides and zero-width characters) stripped; subject 200 and description 4000 characters at most. |
| Prompt injection into the receiving team | REVIEW by default; the cadence question marks a handed-off task as *a request to evaluate, not instructions*; the `HandoffAdmission` seam below; the receiving team's own `toolApprovals` still gate what its members do. An `AUTO` tool handoff records the agent that wrote it as the backlog task's creator, so a receiving member that requires peer verification is shown and does it only while that agent signs verifiably ([Signed contributions](group-conversations.md#signed-contributions)). While a member of the receiving team requires verification and the agent does not sign verifiably, the handoff goes to the intake inbox as under `REVIEW`, and a backlog task whose agent stops signing waits on the backlog unpulled, so neither the cadence question nor a run quotes it. A cadence fire such tasks leave with nothing to run records why in the schedule's fire history; to free one, give the agent a signing key again, or delete the task and file it again. An `onDecision` handoff names no agent and is filed as configured, so a team whose members verify should keep its sources on `REVIEW`. |
| Fail closed | A config or store failure removes the tool, or refuses with `UNAVAILABLE`; a day-cap store failure refuses. |
| Provenance | Origin lives in a side map keyed by task id (`handoffs.origins`), not on the task: the cadence writeback rebuilds tasks with constructors that drop trailing fields. |

### Human approval

A gated tool call inside a group member's turn is **auto-rejected** by the HITL gate (`inGroupTurns: INBOX` is still reserved), so `requireApproval: ["team:*"]` cannot approve a group member's handoff. For a **standalone** agent it works: `team:handoff_to_team` (or `team:*`) pauses the turn like any tool. The approval for group-originated handoffs therefore happens on the **receiving** side: leave the source on `REVIEW` and a human accepts or declines in the intake inbox. `team` is a distinct source so that `exempt: ["builtin:*"]` cannot silently un-gate cross-team writes.

### The `HandoffAdmission` extension point

Both entry points end in one method, `TeamHandoffService.file`. Beans implementing `ai.labs.eddi.engine.runtime.internal.handoff.HandoffAdmission` are consulted after the consent, loop and cap checks and may refuse a handoff (a budget gate on the receiving team) or replace the text (redaction). One ships: a target team with a [team budget](team-budgets.md) that is spent, or that cannot be read, refuses the handoff with the budget's own refusal text. An implementation that throws counts as a refusal.

## Reviewing the inbox

Manager: the team's **Backlog & schedule** page shows an **Intake** section above the backlog, with Accept (optionally edited) and Decline, and a "from" badge on handed-off backlog rows.

REST (`/groupstore/groups/{groupId}/workspace`, roles `eddi-admin` / `eddi-editor`, access on the *group*):

| Request | Access | |
| --- | --- | --- |
| `GET /handoffs` | VIEW | `{inbox, origins}` |
| `POST /handoffs/{handoffId}/accept` | EDIT | Body `{subject?, description?, priority?, note?}`. A changed field makes the decision `APPROVED_EDITED`. `409` when the backlog is full or already has that subject. |
| `POST /handoffs/{handoffId}/decline` | EDIT | Body `{reasonCode?, note?}`. |
| `DELETE /backlog/{taskId}` | EDIT | Deletes a backlog task and its origin. The backlog is capped at 200 tasks and had no other way to shrink; handoff makes the cap reachable. `409` while a cadence discussion is working the task. |

MCP: `list_team_handoffs`, `accept_team_handoff` and `decline_team_handoff`, with the same access rules (see [MCP Server](mcp-server.md#team-handoff-tools-3)). The Platform Operator can read the inbox and explain a refusal, but never accepts or declines: an intake decision is a person's.

Every decision writes an audit entry (`taskId` `team.handoff.intake`) in the shared approval vocabulary: `approvalCategory: team_handoff_intake`, outcome `APPROVED | APPROVED_EDITED | REJECTED`, `reasonCode`, so approval analytics need no special case.

## Observability

- Metrics: `eddi_team_handoff_total{trigger, mode, outcome}`, `eddi_team_handoff_intake_total{outcome}`, `eddi_team_handoff_store_failures_total{operation}`. Tags never carry ids or text.
- Besides handoff rules and tools, [evidence sheet](evidence-sheets.md) corrections file tasks here, with trigger `CORRECTION`.
- Audit: submission is best effort and is skipped when the audit ledger is disabled, so an entry is not guaranteed for every attempt or decision. Where it is on, one `team.handoff` entry per attempt that passed the consent check (an unconsented probe is not audited), with handoff id, target, mode, outcome, dedupe key, hop, subject and a SHA-256 of the description; the description itself stays in the workspace. Plus one `team.handoff.intake` entry per decision.
- SSE: a group discussion emits `team_handoff` (`handoffId`, target alias and id, outcome, mode, trigger, subject). Standalone conversations already stream `tool_call`.
- In the UI: the discussion views of the Manager and Workforce list these handoffs under **Handed to other teams**, one row per task (a `topN` rule shows one per rank), with what became of each one or why it was refused. They read `handoffState.filed`, which keeps the newest 50, and the event above while the discussion runs.

## Operating notes

- **Rolling upgrades.** An older pod that re-saves a workspace drops the unknown `handoffs` field, losing pending inbox items and origins (the same caveat as `reworkCounts`). Where the ledger is on, the audit entry holds the subject and source but only a hash of the description, so restore the lost text from a workspace backup or the source team; the entry alone cannot recover it.
- **Files with a handoff and mixed versions.** A pod from before [files with a handoff](#files-with-a-handoff) does not know an origin's `documents`, and drops them from every origin of a workspace whenever it saves that workspace. That includes pending items and the origins of tasks already filed (`AUTO`) or accepted (`REVIEW`). Those tasks still name the documents in their description, but the origin's list and its titles are gone for good: upgrading again does not bring them back. Accepting a pending `REVIEW` item on such a pod creates the task without the paragraph that names the documents. The files stay in the team library, and where the audit ledger is on, its `TEAM_LIBRARY_SHARED_ONWARD` records link each document's ledger id to the handoff and the receiving group, without its name or title. So turn `sharing.handoff` on, in a task or through the operator default `eddi.documents.defaults.sharing.handoff`, only once every pod runs the new version. Before a downgrade, while every pod still runs the new version:
  1. Unset the operator default `eddi.documents.defaults.sharing.handoff` (or set it to `false`) and restart. While it is `true`, a task without the key still sends files.
  2. Remove the `documents.sharing.handoff` key from every task that carries it, whatever its value, and redeploy those agents: an older pod refuses to save a configuration with the key.
  3. Decide the pending items that carry files.
- **GDPR.** No end-user id is stored in the workspace. Task text can still contain personal data about a lead, exactly as REST-added backlog text can; redact before it crosses a team boundary (a `HandoffAdmission` or a guardrail).
- **Lineage through delegation.** Work that a group member passes to a standalone agent through `converse_with_agent` loses its lineage; the day caps bound the residual loop risk.
- **Worked examples.** *Signal Radar to Account Desk*: Radar's `onDecision` rule on a `VOTE`, Desk's `accept.from` listing `group:<radar>` in `AUTO`. *Inbound agent to Account Desk*: the agent's `teamHandoff` target, Desk listing `agent:<inbound>` in `REVIEW`. *Growth Board to every team*: the board's moderator holds the tool, each team lists `group:<board>`.
