# Group Conversations

> Multi-agent structured discussions with moderator synthesis.

## Overview

Group Conversations enable multiple agents to discuss a question. Each agent participates through its normal pipeline — agents are group-unaware by default. A `GroupConversationService` orchestrates the discussion through configurable phases.

## Discussion Styles

| Style | Flow | Best For |
|---|---|---|
| `ROUND_TABLE` | Opinion × N → Synthesis | Brainstorming, open-ended exploration |
| `PEER_REVIEW` | Opinion → Critique → Revision → Synthesis | Code review, document review |
| `DEVIL_ADVOCATE` | Opinion → Challenge → Defense → Synthesis | Risk assessment, stress-testing |
| `DELPHI` | Anonymous rounds → convergence → Synthesis | Forecasting, reducing groupthink |
| `DEBATE` | Pro → Con → Rebuttals → Judge | Trade-off analysis, comparisons |
| `TASK_FORCE` | Plan → Execute → Verify → Synthesis | Structured task decomposition, parallel execution |
| `NEGOTIATION` | Positions → Proposals → Bargaining → (Arbitration) → Synthesis | Surfacing trade-offs, drafting compromises |
| `CUSTOM` | Define your own phases | Any workflow |

## Quick Start (MCP)

```
# 1. Discover available styles
describe_discussion_styles

# 2. Create a group
create_group(
  name="Architecture Review",
  memberAgentIds="expert-1,expert-2,expert-3",
  memberDisplayNames="Backend Expert,Frontend Expert,DevOps Expert",
  moderatorAgentId="moderator-agent",
  style="PEER_REVIEW"
)

# 3. Run a discussion
discuss_with_group(groupId="<id>", question="Should we use microservices?")
```

## Quick Start (REST)

```bash
# Create group config
curl -X POST /groupstore/groups \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Architecture Panel",
    "members": [
      {"agentId": "expert-1", "displayName": "Backend Expert", "speakingOrder": 1},
      {"agentId": "expert-2", "displayName": "Frontend Expert", "speakingOrder": 2}
    ],
    "moderatorAgentId": "moderator-agent",
    "style": "ROUND_TABLE",
    "maxRounds": 2
  }'

# Start discussion
curl -X POST /groups/<groupId>/conversations \
  -H "Content-Type: application/json" \
  -d '{"question": "What is the best architecture for our new service?"}'
```

**Save-time limits** (a config over any of them is rejected with `400`): at least one and at most 100 members, `maxRounds` at most 50, `maxTurns` at most 1000, `maxReworks` 0 to 5. A group stored with no members by an older version still loads; starting a discussion on it is refused before anything runs: REST answers **`422`**, the stream sends a `group_error` event, the MCP tools return an error. A group whose members cannot take a turn (every member an undeployed or unknown agent) still runs, records each turn `SKIPPED`, and ends `COMPLETED` with `outcome: NO_ANSWER`, `outcomeReason: NO_MEMBER_ANSWERED` (see [Discussion outcomes](#discussion-outcomes)).

**One agent, one seat.** A member is addressed everywhere by its `agentId` —
its member conversation, display name, vote weight, `participants` lists and
the facilitator all key on it — so listing the same agent twice does not give
the group two panelists: both seats would speak through *one* member
conversation, and the "independent" second answer would read the first as its
own history. A group config that repeats a member (same `agentId`, whatever
the member type — the runtime keys every seat by the id alone) is rejected, naming
both positions: REST `POST`/`PUT /groupstore/groups` answer **`400`**, and the MCP
tools `create_group`, `update_group` and `create_group_from_template` return the
same message as a JSON error payload (`{"error": "<tool> failed: members[1] repeats
members[0] …"}`) — MCP tool calls have no HTTP status of their own.
For a second seat with the same behaviour, duplicate the agent and add the copy.
A group **already stored** with a repeated member still loads: each repeat is
dropped on read — the first seat wins, with its display name, role and speaking
order — and a warning is logged; saving the group once stores the cleaned list.
One case needs a roster change first: if the dropped seat held a role a preset
style is built on — typically one agent seated as both `PRO` and `CON` in a
`DEBATE` — the save is refused with the ordinary role message naming the missing
role (that group never had two sides; one conversation argued both). The warning
logged on read names the dropped role; put a second agent in that seat and save.

## Member Roles

Some styles require specific roles. A preset `DEBATE` group without at least one
`PRO` and one `CON` member, or a preset `DEVIL_ADVOCATE` group without a
`DEVIL_ADVOCATE` member, is rejected at save time — the engine would otherwise
fall back to ALL members and the style would silently become something else.
(Groups with explicit `phases` route roles themselves and are not checked.)

| Role | Used By | Purpose |
|---|---|---|
| `DEVIL_ADVOCATE` | DEVIL_ADVOCATE style | Argues against consensus |
| `PRO` | DEBATE style | Argues in favor |
| `CON` | DEBATE style | Argues against |

```
create_group(
  name="Debate Panel",
  memberAgentIds="agent-a,agent-b",
  memberRoles="PRO,CON",
  moderatorAgentId="judge-agent",
  style="DEBATE"
)
```

### Debate verdicts

When a DEBATE has **two sides and an impartial judge** — i.e. members carry at
least two distinct roles *and* `moderatorAgentId` names an agent that is not one
of the debaters — the judgment phase returns a structured verdict alongside its
prose, on the conversation's `decision` field:

```json
"decision": {
  "type": "VERDICT",
  "winner": "CON",
  "tally": { "PRO": 4.0, "CON": 9.0 },
  "outcome": "CON wins (PRO 4/10, CON 9/10) — PRO asserted; CON cited.",
  "method": "debate-judgment",
  "decidedAtPhase": "Judgment",
  "dissents": []
}
```

`winner` is `null` for a tie (the tie is stated in `outcome`). The judge is asked
to score argument quality and factual support, and explicitly *not* assertiveness
or fluency.

Any of these leaves `decision` unset and the conclusion as ordinary prose — none
of them is an error:

- **No roles on the members.** Nothing argued PRO, so a PRO-vs-CON score would be
  invented rather than measured.
- **No moderator.** The stand-in synthesizer is one of the debaters, and a
  partisan's call is not the group's finding.
- **A phase `inputTemplate` of your own.** Your instruction wins; set one if you
  want a debate to conclude in plain prose.
- **A judgment the parser cannot read.** The prose conclusion is kept as-is.

## Agent-filed tasks

Work an agent *discovers* mid-discussion — a missing migration, an untested
edge case — would otherwise die in prose: the shared task list is written only
by the PLAN phase and by config. Turning on `taskListConfig` gives members two
tools, `addGroupTask` and `listGroupTasks`, and a filed task is picked up by the
next execution wave with no other changes.

```json
"taskListConfig": {
  "allowAgentTaskCreation": true,
  "maxAgentAddedTasksPerDiscussion": 20,
  "maxPerTurn": 3
}
```

**Off by default, and absent rather than refusing when off.** A tool that is not
assembled costs no prompt tokens and cannot be argued with; one that exists and
always says no invites retries. The tools appear only when the turn belongs to a
live group discussion whose config sets `allowAgentTaskCreation: true` — a
standalone agent, a paused discussion, or an unreadable config all yield no
tools.

`addGroupTask(subject, description, dependsOnSubjects?, priority?, assignToRole?)`

- **`dependsOnSubjects`** names other tasks by their *subject*, as
  `listGroupTasks` prints them. An unknown name is refused, not dropped —
  silently filing a task without its dependency schedules it immediately, which
  is the opposite of what was asked.
- **`assignToRole`** takes `"ROLE:Reviewer"` or a member's exact name, and files
  the task already assigned. Omitting it (or passing `"ALL"`) round-robins the
  task to the next member through the same resolver the PLAN phase uses — every
  filed task gets an owner, and filing is refused outright if the team has
  nobody to own it. An unmatched role is refused with the available roles named.
- Refusals are sentences aimed at the model: duplicate subject, unknown
  dependency, circular dependency, subject over 200 chars, description over
  4,000, and either cap being reached.

Both caps are enforced independently: `maxPerTurn` bounds a runaway single turn,
`maxAgentAddedTasksPerDiscussion` bounds slow drift across a long discussion. The
discussion cap counts only agent-filed tasks, so a large planned backlog does not
exhaust it. It counts what members file with the task tool in this discussion,
not tasks the run starts with, so a standing team's backlog task another team's
agent handed off does not count although the run keeps that agent as its creator
(see [Signed contributions](#signed-contributions)). A rejected call does not
consume the per-turn budget.

**No claim or complete tools.** The wave loop owns every task-state transition;
a second writer racing it would corrupt the state machine that decides what runs
next. Filing is the only agent-side write.

`taskListConfig` also carries `onUnparseableVerdict` (`PASS` by default, `FAIL`
recommended), which governs the VERIFY phase rather than the tools — see
[TASK_FORCE Configuration](#task_force-configuration).


## Transcript windowing

A `FULL`- or `ANONYMOUS`-scope discussion phase re-feeds the transcript to every
member every turn, so a long discussion grows roughly quadratically in prompt
tokens. `contextWindow` bounds what each turn *renders* — the stored transcript
is never modified, and [peer verification](#signed-contributions) still runs on
the raw entries:

```json
"contextWindow": {
  "enabled": true,
  "maxRecentEntries": 30,
  "summarizeOverflow": true,
  "llmProvider": "openai",
  "llmModel": "gpt-6-luna",
  "inputPricePer1M": 0.10,
  "outputPricePer1M": 0.50
}
```

When the scope-filtered context exceeds `maxRecentEntries`, the older entries
collapse into a single leading block: a rolling **summary** (extended
incrementally at phase boundaries via the shared summarization service — never
per member turn), or, with `summarizeOverflow: false`, a plain
`[n earlier entries omitted]` marker that costs no LLM call. A summarization
failure never blocks the discussion — the turn renders with the truncation
marker and the next boundary catches up.

- Applies to `FULL` and `ANONYMOUS` scopes only. The `ANONYMOUS` variant keeps
  its own summary, built from the same `"Anonymous"` labels the scope filter
  produces — the summary can never de-anonymize a peer.
- `llmProvider`/`llmModel` name the summarizer; without them, overflow falls
  back to the truncation marker (a save-time warning says so).
- The optional prices attribute the summarizer's own spend to the discussion's
  cost ledger, where `maxCostPerDiscussion` sees it — and it is charged to the
  tenant's monthly budget like any other spend ([Model Pricing](model-pricing.md#for-other-features-spend-attribution)).
- The convergence judge's input is not windowed — it is already bounded to the
  last two rounds.


## Member stances (the overview dashboard)

The Manager and the Workforce board can render a discussion as an **overview**
instead of a transcript — a phase rail, a members x phases matrix, and a roster
of one-line positions. The roster's lines are *member stances*, and they always
exist: by default each is the **lead sentence of that member's newest
contribution**, which costs nothing and is the member's own words.

`stanceSummary` upgrades that to an LLM summary of everything the member has
said:

```json
"stanceSummary": {
  "maxChars": 160,
  "llmProvider": "openai",
  "llmModel": "gpt-6-luna",
  "inputPricePer1M": 0.10,
  "outputPricePer1M": 0.50,
  "maxInputChars": 8000,
  "maxEntryChars": 2000
}
```

- **The summarizer's input is bounded.** It reads the member's **newest**
  contributions within `maxInputChars` (default 8,000, ceiling 32,000), each cut
  to `maxEntryChars` (default 2,000, ceiling 8,000), with an
  `[N earlier contribution(s) omitted]` marker — a stance is where the member
  stands now, and the whole history re-sent at every boundary eventually
  overflows the summarizer's context window. Non-positive values take the
  default.

- **There is no `enabled` flag**, unlike `contextWindow`. Stances exist either
  way, so the only thing a flag could have meant is "may this spend money?" —
  which is already what naming a provider and a model means.
- Stances are recomputed at **phase boundaries**, and only for a member whose
  stored stance no longer covers **their own** contributions. A member who
  stayed silent through a phase costs nothing — coverage is counted per member,
  not against the transcript length, or one member speaking would re-bill
  everyone.
- The summarizer is **optional spend and obeys `maxCostPerDiscussion`**, like
  the window summarizer and the convergence judge. Past the ceiling it
  downgrades to extraction rather than stopping the phase.
- A summarizer failure **degrades to lead-sentence extraction**, never to a
  blank roster, and never fails the discussion.
- The UI distinguishes the two producers — an extracted line is shown as a
  quotation, a generated one as a summary — because presenting a paraphrase the
  way a quotation is presented would misattribute it.
- Extraction skips the entry types that carry a **JSON contract** (`VOTE`,
  `BID`, `RETRO`, `PLAN`, `TASK_RESULT`, `VERIFICATION`) and quotes the newest
  prose entry instead — the lead "sentence" of a ballot is an opening brace, and
  it would otherwise replace a member's real position after every vote. The LLM
  summarizer still reads them.
- The optional prices attribute stance spend to the same cost ledger
  `maxCostPerDiscussion` bounds, under a `system:stance:*` key.
- Naming only one of `llmProvider`/`llmModel` (or prices with neither) produces
  a save-time warning: that config intends to spend and silently will not.

Both surfaces stream two events for this view: `cost_updated` after every cost
attribution (carrying the key's *cumulative* spend, so a redelivered frame is
idempotent) and `stance_updated` whenever a stance's text changes.


## Voting

A `VOTE` phase collects **explicit ballots** instead of another round of prose.
LLM ballots are correlated (shared priors, sycophancy) — the durable value is
the auditable artifact: the weighted tally, every raw ballot, and the losing
side's statements recorded as dissents on the `DecisionRecord`.

```json
{
  "name": "Ballot", "type": "VOTE",
  "turnOrder": "PARALLEL", "contextScope": "NONE",
  "voteConfig": {
    "method": "MAJORITY",
    "optionsSource": "EXPLICIT",
    "options": ["Adopt PostgreSQL", "Stay on MongoDB"],
    "quorum": 0.5,
    "weights": { "senior-architect": 2.0 },
    "weightByConfidence": false,
    "tiePolicy": "MODERATOR_DECIDES"
  }
}
```

**Independence is enforced structurally, not advised.** Save-time validation
rejects a VOTE phase that is not `PARALLEL` + `contextScope: NONE`; ballots are
cast blind against the pre-fan-out snapshot, and `VOTE` entries stay
peer-hidden until their phase completes (commit-reveal).

- **Ballot contract:** `{"vote": "<exact option text>", "confidence": <0..1>,
  "statement": "..."}` (`APPROVAL` uses `"votes": [...]`). Three-tier parse:
  strict JSON → JSON embedded in prose → a reply naming exactly one option's
  text. Anything else is a non-ballot and **counts against quorum** — as do
  abstentions; a mostly-silent team has not reached quorum, and that is signal.
  - **Only what was cast counts.** For a JSON ballot, only the `vote`/`votes`
    values are read, never the free-text `statement`. A cast in a shape the
    method did not ask for still counts when it names exactly one option (the
    approval array `{"votes": ["X"]}` under `MAJORITY`, a string `"votes": "X"`
    under `APPROVAL`).
  - **An empty ballot is a non-vote.** `"votes": []`, `"vote": null` or a JSON
    ballot with no vote field at all counts against quorum — even if its
    statement mentions an option.
  - **Options are matched as words.** In prose ballots (and the moderator's
    tiebreak reply) an option must appear as a whole word or phrase,
    case-insensitively: option `No` is not found inside "not" or "know". The
    boundary applies only between words of scripts written with spaces — in
    Chinese, Japanese, Thai and similar scripts a plain substring match is used,
    so "我支持方案A。" is a vote for `方案A`.
- **Options:** `EXPLICIT` is the reliable path. `LAST_SYNTHESIS` extracts
  `Option A: …` lines from the newest synthesis — instruct that synthesis to
  emit them (the default synthesis prompt does not). The line may be written the
  way models write it: `**Option A:** …`, `- Option B: …`, `1. Option C) …`,
  `Option D. …`, in any letter case. The labels must run in sequence — A, B, C…
  or 1, 2, 3… — because a ballot may vote by label and the label is resolved by
  position: a synthesis with a gap, a repeat, an option line over 1,000
  characters or a label with no text (the last one included) yields no options,
  and the vote does not run. At most 32 options are read.
- **Ties and quorum failures** go to `tiePolicy`: `MODERATOR_DECIDES` runs one
  moderator turn choosing among the unresolved options (method
  `vote+moderator-tiebreak`); `NO_DECISION` (default) records an honest
  `type: NONE` and the discussion continues. `HUMAN_DECIDES` pauses the
  discussion until a named person picks one of the tied options (method
  `vote+human-tiebreak`) — see [Group Human Decisions](group-human-decisions.md#tie-breaks).
- The result fires the `decision_reached` SSE event (which this feature also
  wires for debate verdicts) and renders a tally block in Slack.

## Humans as group members (I6)

Real deployments are hybrid teams: a `memberType: "HUMAN"` member sits in the
roster like any agent, but their turn **pauses the discussion**
(`AWAITING_HUMAN_INPUT`) until they answer.

```json
{
  "members": [
    { "agentId": "agent-1", "displayName": "Analyst", "speakingOrder": 1 },
    { "agentId": "gregor@example.com", "displayName": "Gregor", "speakingOrder": 2, "memberType": "HUMAN" }
  ],
  "humanMemberConfig": { "turnTimeout": "PT4H", "onTimeout": "SKIP_TURN" }
}
```

- The human's `agentId` is their **principal id** — the identity that may submit
  their turns; `displayName` is required at save time.
- Their prompt is rendered exactly like an agent's and persisted on the
  conversation (`pendingHumanInput.renderedPrompt`); the `human_input_requested`
  SSE event (and a Slack notice) says who is up.
- Submission: `POST /groups/{groupId}/conversations/{id}/human-input`
  `{memberId, content}` or MCP `submit_group_human_input`. **Only the member's
  own principal (or an admin) may submit** — an `eddi-approver` may decide
  approvals, but speaking as another human is impersonation, not review. The
  answer is recorded as the phase's natural entry type (a human OPINION is an
  OPINION) and the discussion resumes from the next speaker. The response is
  the group conversation for its owner or an admin; any other submitter (the
  member themselves) gets `{groupConversationId, accepted, state}` — submitting
  a turn does not grant the full view the status endpoint withholds from them.
- This is deliberately NOT the approval surface: approve/reject endpoints never
  accept free text, and the pending-approvals inbox marks these entries
  `pauseType: "HUMAN_TURN"` with the member's id, so a human sees their own
  pending turns without owning the conversation.
- **A member taken out of the group** while their turn is pending can no longer read the prompt or answer it:
  the status and the submission answer `403` with a plain text ("You are no longer a member of this group …"),
  and the turn leaves their inbox. If the group's configuration cannot be read at that moment, nobody can tell:
  the person is refused for now with a text that says so and asks them to try again, and the turn stays theirs. Membership is the group's current configuration plus the members recruited
  into the running discussion, not the record of who was ever asked. The owner, an administrator and an approver
  see `pendingMemberRemoved: true` on the pending entry and in the approval status (the Manager's inbox says
  so), and end the wait with the controls they already have: cancel the discussion, let `turnTimeout` skip or
  abort the turn, or (an administrator) answer for the member. Without a `turnTimeout` the turn waits until
  the discussion is cancelled. A task of a task force assigned to the member is such a turn too. A tie-break decider and a facilitator's escalation addressee need not be
  members and are not affected.
- **Timeouts** (`humanMemberConfig`): `turnTimeout` (ISO-8601; unset = wait
  indefinitely) with `onTimeout: SKIP_TURN` (a SKIPPED entry — "no response from
  <name> within <window>" — and the discussion moves on) or `ABORT` (graceful
  cancel). Timeout schedules survive restarts via the HITL crash-recovery sweep.
- **PARALLEL phases**: agents fan out first; humans are then prompted one at a
  time against the *pre-fan-out* snapshot, so an independent round stays
  independent — a human answering after the agents cannot read their answers.
- **In Workforce** the board shows the pending turn with its rendered prompt and a box to answer
  ([Workforce guide](workforce-guide.md#a-team)). It says "It's your turn" to the member and whose
  turn it is to anyone else, and a refused submission (`403`) is explained in those words. The
  client compares the signed-in username or e-mail with the member's `agentId` only to choose the
  wording; whether a submission is accepted is the server's check above.
- **Task forces**: a HUMAN member may execute task-force tasks it is explicitly
  assigned — one pause per task, after the agents' waves — but may not plan or
  verify; see [Group Human Decisions](group-human-decisions.md#humans-as-task-force-executors).
- **Bounds (save-time rejected)**: no HUMAN members in `targetEachPeer` phases, a
  group containing humans cannot be nested as a GROUP member, and a HUMAN
  planner/verifier is refused in a group with PLAN or VERIFY phases. A human
  **moderator** is otherwise allowed — every synthesis then waits on that person
  (the save warns about it).

### Discussions other people take part in

A member agent's conversation belongs to the person who started the discussion. As long as that person is the
only human in it, the agent works for them as in a private chat. Once **another person reads the discussion**
— the group has a HUMAN member who is not the starter (configured, recruited at runtime, or recorded as asked
for a turn), it names somebody else who may be asked about the discussion (next paragraph), or its roster
cannot be read — whatever the agent says is read by that person, and what that person writes is part of the
agent's prompt. From then on a member's turn uses nothing that is the starter's own (table below).

**People the group names without making them members** count from the start of the discussion, because the
question they are asked is written from what was said: the facilitator's `escalateTo` while `ESCALATE_HUMAN`
is one of its `allowedMoves`, and the person who [decides a tie](group-human-decisions.md) of a
`HUMAN_DECIDES` vote. So **a group with such a person runs without the starter's personal memories, library
and linked accounts**, also when nobody is ever asked, unless that person is the starter. To keep them, leave
out the move or choose another tie policy. People who approve a phase or a tool call are not named in the
group's configuration (it is a role) and do not make a discussion shared, as in a 1:1 chat.
Editing the group does not change this for a discussion that already runs on phases of its own (a paused one, or one
whose facilitator inserted a vote): the person who decides a tie there, and somebody the discussion is waiting for, still
count. A changed `escalateTo` applies from the next time the discussion goes on.
While the group runs as a GROUP member of another discussion, its `escalateTo` person does not count, because its
facilitator cannot ask anybody there. The person who decides a tie does: a tied vote shows them its question before the
parent discussion cancels the wait.

| The starter's own | In a shared discussion | What still works |
| --- | --- | --- |
| Personal document library (`listLibraryDocuments`, `openLibraryDocument`, `saveToLibrary`, `removeFromLibrary`) | Not offered; a call that is already under way is refused | Files attached to or [shared into](#members-sharing-files-attachmentconfig) the discussion |
| Personal memories (properties loaded at start, `rememberFact`, `recallMemories`, `searchMemory`, `forgetFact`) | Only entries with visibility `group`; nothing said here is saved to the starter's own memories | [Group memory](user-memory.md#group-memory) |
| Document library cards | Not loaded | — |
| Linked accounts (`PER_USER` [connections](connections.md)) | Refused with a message that names the reason | `SERVICE` connections |
| Credentials that come with a request: a `CALLER_SUPPLIED` connection, `${caller:token}` in an HTTP call or MCP server | Refused in the same way, whoever sent the request (an approver too) | `SERVICE` connections, a vault secret; `${caller:userId}` is a name and still resolves |
| [Cached tool results](langchain.md#tool-cache-scoping) (`user` and `conversation` scope) from private chats, or from before others joined | Not used: the first such call runs live | Results cached in this discussion since others read it; the `global` scope |
| Check-backs (`schedule_followup`, `list_followups`, `cancel_followup`) | Not booked. Those booked in another conversation are not listed (the answer says that there may be some) and cannot be cancelled here | Listing and cancelling what was booked from this same conversation |
| Team libraries | Not offered ([as before](document-handover.md#team-libraries-in-a-conversation)) | — |
| Other teams' numbers (`read_team_scorecard`, the budget proposal tools): read with the starter's right to view them | Left out, and the answer says so | The discussion's own group |

The agent is told about it in its system prompt (a short "Shared discussion" paragraph, added only when the
agent has a library or memory tools) and in the answer of every refused call, so it can say plainly that
something personal is not available here and suggest the two things that work: sharing the file into the
discussion, or asking in a private chat. Nobody has to configure anything.

**It follows the work.** The same holds for every conversation the member's turn hands work to: an agent it
asks with `converse_with_agent`, a sub-agent it creates, a discussion it starts with `delegate_to_group`, and a
nested sub-group. They answer into the same discussion, so the human members of that discussion (and of every
discussion further up) count as their readers. A handed-over 1:1 conversation carries the engine-reserved
context `originGroupConversationId`; a discussion started from another one stores `originGroupConversationId`
on its document. Discussions stored before this field existed read as started from none.

**What does not change:** a group whose only human is its starter; every 1:1 conversation; group memory; files
in the discussion; team lessons. A turn the starter sends into a member's conversation themselves, outside the
discussion, is their own again.

**Conversations continued by id.** `converse_with_agent` can continue an earlier conversation. In a shared
discussion it does so only when every turn stored in that conversation was handed over from this discussion or
from one it was started from **and** ran while other people already took part. A conversation the starter began
themselves, one handed over from here that they later wrote into directly, and one handed over while they were
still the only human (it loaded their personal memories) hold what is theirs alone, and the model would answer
from that history into the discussion. The message then goes to a new conversation with the same agent, and the
answer says so and names the new conversation, so the work goes on. So the first request to an agent after a
second person joined starts afresh; repeat what it needs to know. The check is made again when the
conversation's own turn starts, so a message the starter sends into it, or a person who joins, in the meantime
is seen as well; this covers a conversation the call has only just started, and the first message to a new
sub-agent. That also holds when a message of the starter's left the conversation waiting for an approval or ended: the agent is not shown the state of a turn it has
no part in, and files it named go to the new conversation. If it cannot be checked at that moment whose turn it
was, the agent is told only that the message was not delivered, and to try again shortly or to leave out the
`conversationId`.

**When somebody joins later.** A member agent has one conversation per discussion. What it was given while the
starter was the only reader (tool results, opened library files, the rolling summary) stays in that conversation, so
the member's next turn after somebody joined runs in a fresh one: with the discussion so far and its files, as on a
first turn, but without the member's own earlier notes. Follow-up questions after the discussion follow the same rule.
Every turn stored in the conversation must have been this discussion's and have run while other people already read it;
a conversation stored by a version that did not record this counts as not shared. The earlier conversation stays on the
discussion (`memberConversationIds`, key `<member key>:<conversationId>`, its spend in `memberCosts` under the same key;
the member key is the agent id, or the engine's own key for a role such as the facilitator, `__facilitator`),
so the cost ceiling and the team budget still count it, and closing, deleting or erasing covers it. A turn that is
running while somebody joins is finished. One that waits for an approval at that moment does not go on, whoever
decides it (a person, a timeout, the group itself) and on whichever server: who reads the discussion is asked again
right before the turn would go on, and once more before its answer is taken into the discussion. The turn is skipped,
the transcript entry says why, and the discussion continues; the member's next turn is a fresh one. Somebody who
decided the approval over REST and waits for the reply gets a `409` with the reason. A discussion shared from the
start, or read by its starter alone, keeps one conversation per member.

**No self-continuation.** A conversation the discussion handed work to does not
[continue by itself](long-jobs.md#when-a-continuation-does-not-run) while other people read the discussion: that next
turn would be a private one of the starter.

**Know before you start.** The Manager's group editor says this next to the HUMAN member settings. The roster is
read once when a turn starts and again whenever a tool acts on personal data or a person's own credential is
about to be released, so a person who joins while a turn runs is caught there. An answer an asked agent is already
writing at that moment is still delivered.

## Facilitator with bounded moves (I12)

Orchestration is static choreography; nothing reacts ("we've agreed — stop",
"we need a specialist — recruit"). A full LLM orchestrator conflicts with
deterministic governance, so the facilitator chooses among
**config-enumerated moves** — validated, capped, audit-logged:

```json
{
  "facilitator": {
    "enabled": true,
    "agentId": "facilitator-agent",
    "allowedMoves": ["CONTINUE", "CALL_VOTE", "ESCALATE_HUMAN"],
    "checkAfter": "EACH_PHASE",
    "maxMovesPerDiscussion": 10,
    "escalateTo": "gregor@example.com"
  }
}
```

At each checkpoint (`EACH_PHASE` default, or `EACH_REPEAT`) the facilitator
agent receives a **compact briefing** — phase/repeat position, budget
arithmetic, roster, entry counts, capped excerpts, *never the full transcript*
— and replies `{"move", "args", "reason"}`. Moves v1:

- `CONTINUE` — the ambient no-op and every failure's fallback. Silent.
- `END_PHASE` / `EXTEND_PHASE` — skip the remaining repeats / add one (≤2
  extensions per phase, still bounded by `maxTurns`). They act mid-phase, so
  the save **rejects** them unless `checkAfter: EACH_REPEAT`. A convergence
  exit is never overruled.
- `CALL_VOTE` — inserts a one-off VOTE phase next (`args.options`, 2–10),
  built to I14's enforced PARALLEL+NONE shape by construction.
- `RECRUIT` — brings a deployed agent in (`args.agentId`), the same
  validation path as I7's `recruitAgent` tool.
- `ESCALATE_HUMAN` — pauses the discussion (`AWAITING_HUMAN_INPUT`) for the
  configured `escalateTo` principal with the facilitator's question, riding
  I6's pending-input machinery whole; the answer records as a peer-visible
  `FOLLOW_UP` and the discussion resumes. While the move is allowed, that person
  counts as a [reader of the discussion](#discussions-other-people-take-part-in)
  from its start. While the group runs as a GROUP member of another discussion
  the move is **not offered**, and refused if chosen anyway: a nested discussion
  cannot pause, so nobody is asked, that person does not count as a reader, and
  the facilitator goes on with another move. The same group started on its own, or by `delegate_to_group`, keeps it.

**Bounds and honesty.** The consult itself is a real LLM turn (counted, cost
on the I1 ledger, skipped once either budget is gone). Executed non-CONTINUE
moves are capped by `maxMovesPerDiscussion` (default 10) and each lands as a
peer-hidden `FACILITATION` entry + audit event + the
`eddi_group_facilitator_moves_total{move,outcome}` counter. Anything
unparseable, disallowed or invalid-in-context degrades to CONTINUE **and is
recorded as a rejected attempt** — the audit trail must show the model tried.
Facilitator failure never fails a discussion.

**Runtime phase divergence.** CALL_VOTE and EXTEND_PHASE mutate a runtime
copy of the phase list, persisted on the conversation (schema v4). Every
resume path — approval, human turn, timeout skip — executes and drift-checks
against that list, so a pause taken inside an inserted phase resumes
correctly. The divergence is one-off: completion (and every new round) starts
from the config again.

## Negotiation (I11)

EDDI's other decision forms are win/lose; `NEGOTIATION` is the **trade** form —
a process for surfacing trade-offs whose output is a drafted compromise with an
explicit **concession ledger** for human sign-off.

The preset: ① *Positions & Interests* (parallel, context-free — interests
enable integrative trades) ② *Opening Proposals* ③ *Bargaining* (repeats =
`maxRounds`, exits early on agreement) ④ *Arbitration* (moderator; **skipped
entirely** when an agreement was reached — `skipIf: "AGREEMENT_REACHED"`, the
single deterministic skip condition) ⑤ *Synthesis*.

- A **BARGAIN** turn is a typed move: `{"accept": "<proposalId>"|null,
  "proposal": {"terms": "..."}|null, "concessions": [{"gaveUp": "...",
  "inReturnFor": "..."}]}` plus free-text reasoning. Three-tier parse; an
  unreadable turn is prose with no state effect.
- The typed structure is the anti-sycophancy mechanism: an acceptance must name
  a specific proposal id, a concession that names nothing in return is **not
  recorded**, and the open proposals + ledger are quoted into every turn — the
  record the outcome will cite.
- A new proposal supersedes the mover's own open one (one live offer per
  agent); the proposer signs their own terms implicitly.
- **Agreement** = every non-moderator participant signed the same open
  proposal. The bargaining phase ends its repeats early and the conversation
  carries `decision: {type: "AGREEMENT", method: "negotiation"}` whose
  `tally.signedAcceptances` maps each signatory to the transcript index of
  their signed acceptance entry — the (already signed) entries are the
  co-signatures; no new crypto.
- No agreement → the arbitration runs and its conclusion becomes
  `decision: {type: "VERDICT", method: "arbitration"}`.
- **The ledger is bounded** — it is an LLM write surface quoted into every
  later turn. One BARGAIN turn records at most `maxConcessionsPerMove`
  concessions (default 5, ceiling 20; each side of a concession is stored
  truncated to 600 characters), the ledger stops at `maxLedgerConcessions`
  (default 50, ceiling 500 — the earliest are kept, they are the record the
  outcome quotes; further concessions are not recorded but counted, and the
  agreement outcome says "N further concession(s) not recorded (ledger full)"
  and carries `tally.concessionsNotRecorded`), and a turn's
  prompt quotes only the newest `maxRenderedConcessions` (default 20, ceiling
  100) with an "(N earlier concession(s) omitted)" line. `negotiationConfig` is
  a default, not a switch: without it the defaults apply.

```json
"negotiationConfig": { "maxConcessionsPerMove": 5, "maxLedgerConcessions": 50, "maxRenderedConcessions": 20 }
```

In the Manager the limits are under the team's collaboration settings, for a team that negotiates: "Custom
negotiation limits". Unticked, the form names the defaults that apply. It refuses a number above its ceiling;
the API accepts one and lowers it to the ceiling.

## Retro → group memory

A `RETRO` phase stops discussions from evaporating: the group reviews how it
worked and distills lessons that persist as **team-owned group memory**, then
surface as `{properties.*}` in every member's later discussions — institutional
knowledge that compounds run-over-run.

```json
{ "name": "Retro", "type": "RETRO", "participants": "MODERATOR" },
"retroConfig": { "maxLessonsPerRun": 3, "maxStoredLessons": 50, "maxLessonChars": 1000 }
```

- The built-in template asks for `{"lessons": [{"lesson": "...", "context":
  "..."}]}`; parsing is three-tier (strict JSON → embedded JSON → nothing) and
  the per-run cap is enforced at parse time whatever the model produced.
- Lessons are stored under the synthetic owner `group:<groupId>` with `group`
  visibility — they belong to the team, not to whichever human ran the
  discussion, and survive that human's GDPR erasure without carrying their
  identity. The idempotency key `retro:<hash(lesson)>` makes re-running the
  same retro a no-op.
- **Bounded growth is non-negotiable:** the stored set FIFOs at
  `maxStoredLessons` — storing past the cap evicts the oldest, ordered by
  *creation* time, so re-harvesting an old lesson cannot shield it from
  eviction. Both caps are clamped to hard ceilings (20 per run, 500 stored) no
  config can exceed: an LLM-driven write surface with an operator-supplied
  ceiling is only as bounded as the operator's typing.
- `maxLessonsPerRun` bounds the whole harvest, not each contribution — a RETRO
  phase with several participants or repeats cannot multiply it.
- `maxLessonChars` (default 1000 — the same default as an agent's
  `memoryGuardrails.maxValueLength`; ceiling 4000) bounds one stored lesson
  value, lesson plus its "applies:" context. Longer lessons are truncated, the
  context first; the idempotency key still hashes the untruncated lesson.
- A team's lessons can also be read by teams it agrees to share with, and merged or retired by a
  scheduled, cost-capped job that keeps what it removes: see [Team Learning Loop → Lessons](team-learning-loop.md#lessons).
- Member conversations already load group-visible entries at init, so recall
  needs no new namespace. The `retro_recorded` SSE event reports each harvest.

## Standing Teams (I13)

A group *conversation* is an episode; a **team** persists. The `GroupWorkspace`
(one document per group, own collection — stored under the group's own id, so
two pods creating it at once end up with exactly one, see below) holds what survives between episodes:
a **backlog** (a `SharedTaskList`, so pulled tasks flow straight into the
task-force machinery), **cadences** that pull from it on a schedule, and the
team's running **metrics** — deliberately thin glue over the existing
schedulers, I1's cost ledger and I8's retro memory.

```
POST /groupstore/groups/{groupId}/workspace/backlog   {"subject": "...", "description": "...", "priority": 5}
POST /groupstore/groups/{groupId}/workspace/cadences  {"cronExpression": "0 9 * * 1", "maxBacklogTasksPerRun": 5, "maxCostPerRun": 2.50}
GET  /groupstore/groups/{groupId}/workspace
```

`cronExpression` is a **5-field Unix cron** (`min hour day month weekday`), not
6-field Quartz — `"0 0 3 * * ?"` is rejected. The error message says so, but the
example above is the one to copy.

MCP: `add_team_task`, `list_team_backlog`. The backlog caps at 200 with an
actionable error — it is a working set, not an archive.

**Cadence fires ride the schedule machinery whole** (`SchedulePollerService`
claim/lease/retry/dead-letter; the executor branches on
`teamCadenceType: "team_cadence"` exactly like Dream consolidation). Each fire:

1. **Reconcile** — a finished previous run is written back first; one still in
   flight skips the fire. A run paused at an HITL gate is *not* terminal, so it
   holds the claim — but only up to a TTL (see **Stale claims** below).
2. **Pull** — top-N *executable* backlog tasks by priority; an empty pull
   skips, logged.
3. **Run** — the discussion is started first, so the claim can carry its real
   id. Pulled tasks are injected as a runtime copy of `config.tasks`
   (the stored config is never written) and the cadence's `maxCostPerRun`
   rides the inherited-ceiling slot: dollar-primary, per the Dream precedent.
   The discussion runs under the cadence *creator's* identity.
   A cadence that a turn started by a mail added or edited runs without tools: see
   [the email approval gate](email-integration.md#the-approval-gate-of-a-target).
4. **Claim** — a conditional store write on `runningDiscussionId`, taken before
   any task turn can complete and without any in-JVM lock. Two pods firing
   concurrently both start a discussion; the one that loses the CAS cancels its
   just-started discussion before its first turn, so only one fire does work.

**Writeback** happens at the next fire (or on a workspace read — read-repair),
never from inside the discussion thread, so a pod crash mid-discussion loses
nothing. It also means a fire's `COMPLETED` status says the discussion was
*started*, not that its tasks are done: backlog statuses change only once that
writeback has run. VERIFIED outcomes stay VERIFIED on the backlog and credit the
assignee's `perMemberStats`; anything else returns to PENDING with the
reviewer's feedback kept for it — **the cross-run retry loop**. The next run
quotes that feedback after the task's description (the workspace's
`backlogFeedback`, each item with the agent that wrote it, capped at the last 8
runs per task). Once a member, the moderator or an enabled facilitator requires
peer verification, a run quotes only feedback no agent wrote, or feedback that
verified when it was kept from an agent that still signs verifiably; the rest is
counted as withheld. Feedback a workspace from before this field appended to the
description stays part of the description. A FAILED, REJECTED or CANCELLED discussion returns every pulled task untouched.
Retro lessons flow through I8 unchanged (no duplication).

**Human approval as done.** A team gated by a person instead of a VERIFY phase —
`hitlConfig.granularity: TASK` with a `requiresApproval` EXECUTE phase — ends
each run with its approved tasks `COMPLETED`, not `VERIFIED`, so by the rule
above they return to `PENDING` and the next fire runs them again (for a team that
publishes, it posts the same thing twice). Set
`hitlConfig.approvalCompletesBacklogTask: true` to keep them done:

```json
"hitlConfig": {
  "granularity": "TASK",
  "timeoutPolicy": "WAIT_INDEFINITELY",
  "approvalCompletesBacklogTask": true
}
```

A task a person approved then lands on the backlog as `COMPLETED` (not
`VERIFIED` — nobody verified it) with the approved result, which is the
approver's edit when `review.allowResultEdits` was used, and is counted in
`metrics.tasksApproved` and the member's `perMemberStats.tasksApproved` rather
than `tasksVerified`. Only an approval somebody gave counts: the task list
records each approval's decider (`taskList.approvals`), and a timeout
auto-approval (`decidedBy: system:timeout`, under `timeoutPolicy: AUTO_APPROVE`)
is a decision nobody made, so its tasks return to `PENDING` as before — the same
line earned-autonomy evidence draws. A task that completed in an ungated phase,
or that a later VERIFY phase failed, also returns to `PENDING`. The switch
defaults to `false`, so stored configs behave exactly as before; it is read from
the group's current version at writeback, and an unreadable config falls back to
the default (logged).

**Stale claims are reclaimed.** The default group HITL timeout policy is
`WAIT_INDEFINITELY`, so a pause nobody resolves never reaches a terminal state:
without a backstop the claim would be held forever, every subsequent fire
skipped as "still running", and the pulled backlog tasks stuck `IN_PROGRESS`.
A claim older than `eddi.groups.cadence.claim-ttl` (default `PT24H`) is
reclaimed — the stranded discussion is cancelled and put through the *ordinary*
failure writeback, so pulled tasks return to `PENDING` and the claim clears.
Cancel happens before release, so a reclaimed run cannot keep spending against a
budget nobody is tracking. The writeback reads the discussion *after* the cancel:
if an approval resumed it in the meantime, the cancel only signals the running
leg, so the claim stays held until that leg ends and the run is written back from
its final task list by the ordinary rule for the state it ended in. A run that
ended `COMPLETED` keeps its `VERIFIED` tasks; one that ended `CANCELLED` (what a
signalled leg usually reaches) returns every pulled task to `PENDING` unless
`stoppedRunKeepsFinishedTasks` is on (below).

A stored terminal state is not enough to release a run, here or anywhere a
cadence run is written back: the run's tasks go back to the backlog only once no
leg of its discussion is still running. In a cluster a cancel that cannot reach
the node running the leg (the node does not answer) stores `CANCELLED` directly;
that stops the leg's next write, but not the work it already has in flight or its
tool calls. Until that leg ends — its node's group lease is released, or expires
if the node died — the claim, or the parked run, keeps its tasks `IN_PROGRESS`,
so no later run picks them up while it is still working on them. When the lease
store cannot be read the leg counts as running, and a cadence run never runs
without its lease: where NATS is unreachable at the start of a leg, the leg fails
(its tasks return, a later fire retries) rather than run invisibly to this check,
and a leg whose lease is lost while it runs is cancelled at once — the holder
declares the lease lost before it expires for the other nodes. A run stored
before this rule existed is recognised by its team's workspace (it holds the
claim or is parked) when its leg starts, so a resume of it needs the lease too.

One limit remains, by design: a cancel is a signal, not proof that the work has
stopped. A member call in flight is cancelled and the leg stops at its next
check, but a worker the task-force engine abandons after its bounded drain, or a
tool call already sent, can outlive the lease by that margin. Group discussion
writes carry no fencing token (see [Clustering](clustering.md)), so nothing
stronger than the lease exists to wait on.
A discussion that completed
normally may therefore be written back one fire later than before, while its
leg finishes releasing the lease.

Set the TTL non-positive to disable reclaiming, for
an operator who would rather wedge than risk abandoning a pause; the counter is
`eddi_team_cadence_claims_reclaimed_total`. Creating a cadence on a group that
combines `requiresApproval` phases with `WAIT_INDEFINITELY` logs a warning —
that combination is what makes the backstop reachable — but is not rejected: it
is legitimate for a team whose approver really is always available.

**A paused run need not hold the team.** By the rule above, one run waiting on a
person blocks every later fire of that team until somebody decides or the claim
TTL reclaims it — and the reclaim then returns all its work to `PENDING`. Two
group switches change that, both off by default. In the Manager they are on the group page under **Human
Approval**, **Edit**, "Standing team: scheduled runs"; they need no approval phase, because a run can also wait
for a human member, fail or be cancelled:

```json
"hitlConfig": {
  "granularity": "TASK",
  "timeoutPolicy": "AUTO_REJECT",
  "approvalTimeout": "PT8H",
  "approvalCompletesBacklogTask": true,
  "maxPausedCadenceRuns": 2,
  "stoppedRunKeepsFinishedTasks": true
}
```

- **`maxPausedCadenceRuns`** (`0`–`10`, absent = `0` = today's rule). A fire that
  finds the running discussion paused (`AWAITING_APPROVAL` or
  `AWAITING_HUMAN_INPUT`) *parks* it and starts a new run. A parked run keeps
  the backlog tasks it pulled (they stay `IN_PROGRESS`, so the new run cannot
  take them, nor can a task that depends on one), keeps its original claim time
  (so the claim TTL still reclaims a pause nobody decides), and is written back
  on its own when its discussion ends — an approval that lands on it the next
  morning resumes it as usual. The new run pulls only tasks nobody holds; with
  none free the fire is skipped as `No executable backlog tasks` and nothing is
  parked. A run that is still working is never parked. Once that many runs are
  parked, fires are skipped again, and the skip reason says so. Parked runs are
  listed in the workspace's `parkedRuns` (`discussionId`, `claimedAt`,
  `pulledTaskIds`); the park is persisted in the same revision-checked write as
  the new run's claim, so two pods firing at once still start one run. Counter:
  `eddi_team_cadence_runs_parked_total`. Every parked run can be resumed and
  spend, so the cap is also a spend bound: up to `maxPausedCadenceRuns + 1` runs
  of one team can be in flight, each under its cadence's `maxCostPerRun` and all
  under the team's monthly budget.
- **`stoppedRunKeepsFinishedTasks`** (boolean, default `false`). A run that ends
  without completing — an `AUTO_REJECT` or `ABORT` timeout, a cancel, a claim-TTL
  reclaim, a failure, or a person's reject at a `TASK` pause — keeps the tasks it
  had finished: `VERIFIED` ones stay verified, and ones a person approved stay
  `COMPLETED` when `approvalCompletesBacklogTask` is on too (same rule, same
  metrics as a completed run). Only the rest, including the tasks still
  waiting for a decision, return to `PENDING`, untouched and without retry
  feedback. A reject at a `PHASE` pause keeps today's rule — that person declined
  the phase's whole output — and so does a discussion that was deleted, which has
  no task list to keep anything from. A stopped discussion that
  [lost its email approval gate](email-integration.md) keeps nothing. A discussion that fails to read for any
  other reason is not treated as deleted: its run keeps its claim and its tasks
  stay `IN_PROGRESS` while each fire retries the read; past the claim TTL it is
  also cancelled, and it is written back once it reads as ended. Deleting such a
  discussion releases its run. The run itself still ends where it stopped:
  nothing continues unattended after a timeout.

Both are read from the group's current version (an unreadable config reads as the
defaults, logged), and both are validated on save.

**Monthly budget.** A team can also carry a calendar-month dollar cap, `teamBudget`, that covers
its cadence runs and its ad-hoc discussions alike: a fire of a team whose budget is spent is
skipped (not failed), and the run that reaches the cap finishes through the synthesis exemption when the
group's cost policy is `SYNTHESIZE_NOW`; under `ABORT` it stops instead.
See [Team Budgets](team-budgets.md).

**Creation is atomic.** The workspace is created on first use, and that first use
can happen on several pods at once (two backlog adds, a cadence fire and a
read). It is written with an insert-only write under the group's id, so the
database's primary key admits one creator and every other caller adopts that
document. Up to 6.5.0 each creator inserted its own document and they converged
afterwards on the lexicographically smallest id — which is not the first insert
(ObjectIds are minted client-side, UUIDs are random), so a caller could get back a
document that later reads did not elect, and a backlog task it wrote there
reported success and vanished. Workspaces created by earlier releases keep their
generated id and are still found by their `groupId`.

Per-member stats are reliability **recording only** — nothing routes or
weights on them in v1. A *permanent* group deletion cascades to the workspace;
a soft (versioned) delete keeps it, because the group can come back. Another
team or a standalone agent can file tasks into a workspace: see
[Cross-Team Handoff](team-handoff.md). A team's `handoffConfig.onDecision` rule can file a VOTE's winner, or with `topN`
its top-ranked options as one task each, into another team's backlog when a discussion completes (see
[Ranked handoff](team-handoff.md#ranked-handoff-topn)). A backlog task can be a **bet** (hypothesis, metric, review date) and a team
can record the real-world **outcomes** of its work: see [Team Learning Loop](team-learning-loop.md). Not in v1: reputation weighting.

## Shared artifacts (blackboard-lite)

Without artifacts, the transcript is the only medium — every structured thing an
agent produces is prose the next agent re-parses. `artifactConfig` gives members
four tools to **create together**: `createArtifact(name, type, content)`,
`readArtifact(nameOrId)`, `proposeArtifactUpdate(nameOrId, content,
expectedVersion, markFinal?)` and `listArtifacts()`. Artifacts are typed
documents (`TEXT`, `MARKDOWN`, `JSON`) in their own collection, listed on the
discussion's REST/MCP status payload as `artifacts`, and announced over SSE and
Slack as `artifact_updated` events.

```json
"artifactConfig": {
  "allowArtifactTools": true,
  "maxArtifactsPerDiscussion": 5,
  "validators": [
    { "kind": "JSON_SCHEMA", "spec": "{\"type\":\"object\",\"required\":[\"title\"]}" },
    { "kind": "MAX_LENGTH", "spec": "20000" }
  ]
}
```

**Concurrency is deterministic compare-and-set, not an LLM merge.** Every update
presents the version it read; a stale writer is told *"artifact changed since
you read it (now v3); re-read and merge your change"* and retries against fresh
content. The failure mode is a retry, never a silent bad merge.

**Validators are declarative only** — `JSON_SCHEMA`, `REGEX` (content must
contain a match), `MAX_LENGTH` (characters) — never code. Specs are checked at
config save time; at write time a failing validator refuses the write with its
message and stores nothing. Content is additionally capped at 256 KB per
artifact, and `maxArtifactsPerDiscussion` at 1000 (a larger value is refused on save). A `JSON_SCHEMA` spec must be self-contained: a `$ref` may point inside
the schema (`#/$defs/...`) or at a bundled JSON Schema meta-schema, never at an
`http(s):`, `file:` or other external location — such a spec is refused at save
time, and nothing is fetched or read. The spec is JSON Schema 2020-12: a
`$schema` naming another dialect, or a `$schema` below the top, is refused, and so
is a pointer that percent-encodes a `/` or `~` (`#/$defs/a%2Fb`) — write a key's
`/` as `~1` and `~` as `~0` (`#/$defs/a~1b`). Both are where the save-time cost
check and the validator could read the same reference differently.

Off by default with the same absence discipline as the task tools: no opt-in
means the tools are never assembled. The member agent's own
`enableBuiltInTools` switch still applies — a member whose LLM task does not
set it takes part **without** the tools, and saving a group that enables
artifacts, agent task creation or dynamic agents logs that prerequisite. So does
its explicit tool selection: a member whose `builtInToolsWhitelist` is non-empty
receives the artifact tools only if the list names `artifacts`, and the task
tools only if it names `group_tasks` — a group opt-in never widens a whitelist
the member's own configuration narrowed. An omitted or empty whitelist admits
both, as before. When upgrading, add the two slugs to any member whitelist that
should keep these tools; the Manager's tool picker offers both. Artifact,
task and dynamic-agent tool results are never served from the tool cache: every
member runs as the same user, so a cached `listArtifacts()` would hide a peer's
new artifact. `markFinal: true` freezes an
artifact — FINAL artifacts accept no further updates. Artifacts are not signed,
so a member with `security.requirePeerVerification` (or whose setting cannot be
read) is not given the artifact tools: they would hand it any member's text as
stored ([Signed contributions](#signed-contributions)). Artifacts are deleted
with their discussion (close/delete cascade) and by GDPR erasure; the durable
trace of the work is the transcript. The exception is a nested child's automatic
close, which moves its artifacts to the parent instead
([Nested groups](#nested-groups-group-of-groups)).

People read artifacts in Workforce's side panel on the team board, with each
version the `history` still holds (current first, then up to
`ARTIFACT_HISTORY_CAP` = 10 earlier ones, each with its editor and time); the
Manager's discussion view lists them too. Both are read-only, since no REST
endpoint lets a person write an artifact. Content is rendered by type: MARKDOWN
through the shared markdown renderer with raw HTML escaped, JSON pretty-printed,
TEXT as plain text. The panel follows a running discussion through the polled
status read, which carries `artifacts`; the `artifact_updated` event itself has
metadata only.

Artifacts belong to one discussion. For claims and their sources that outlive it
and can be shared with other teams, see [Evidence sheets](evidence-sheets.md)
(`evidenceConfig`).

## Preset Templates (I10)

Enterprises understand "research pod" and "decision board", not
`contextScope: OWN_FEEDBACK`. Packaged templates ship complete, validated
group configs whose member slots are **named roles** — instantiation just
assigns agents (or human principals) to them and saves through the normal
store path, so every save-time validation applies.

```
GET  /groupstore/templates                       → manifests (id, title, roles)
GET  /groupstore/templates/{id}                  → manifest + full config
POST /groupstore/templates/{id}/instantiate      {"name": "...", "roleAssignments": {"researcher1": "<agentId>", ...}}
```

MCP: `list_group_templates`, `create_group_from_template`. Missing or unknown
roles fail loudly, naming the template's real roles. The group is saved through
the normal store path, so an assigned agent you may not use is refused there,
exactly as for a hand-written config: `403` over REST, and
`"errorCode": "FORBIDDEN"` from the MCP tool.

| Template | Style | What it packages |
|---|---|---|
| `research-pod` | DELPHI-style CUSTOM | Blind estimates → anonymous convergence rounds (I2) → synthesis → retro into team memory (I8), windowed context (I9), dollar ceiling (I1) |
| `editorial-team` | CUSTOM | Writer drafts a shared artifact (I17), editors propose CAS-guarded updates, dissents recorded (I4) |
| `ops-task-force` | TASK_FORCE | Bid-based assignment (I18), agent-filed tasks (I5), specialist recruitment (I7), ceiling |
| `decision-board` | CUSTOM | Hybrid board with a HUMAN director (I6) deliberating and voting (I14); options distilled by the chair, ties to the chair |
| `negotiation-table` | NEGOTIATION | Typed two-party bargaining with concession ledger (I11); the arbiter role may be a human principal |

## Attachments

A discussion can carry shared files. `POST /groups/{groupId}/conversations` (and the `/stream` variant) accepts an `attachments` array alongside `question`, in two shapes — hosted (`mimeType` + `url`) and inline (`mimeType` + `data`, optionally `fileName`):

```json
{
  "question": "Review the attached architecture proposal.",
  "attachments": [
    { "mimeType": "application/pdf", "url": "https://example.com/proposal.pdf" },
    { "mimeType": "image/png", "fileName": "diagram.png", "data": "iVBOR..." }
  ]
}
```

Over MCP, `discuss_with_group` takes the same entries as its `attachments` argument (a JSON array string) and applies the same limits; like REST, it refuses a `storageRef`. See [MCP server → Sending files](mcp-server.md#sending-files-attachments).

Inline `data` is stored in the blob store owned by the group conversation, so it is granted to members and reaped with the conversation. Hosted `url` references pass through as-is. A ref carrying neither is skipped, as is a `url` ref with no `mimeType`.

**How members receive them.** On a member's **first** turn the orchestrator grants that member's private conversation access to the group's blobs and injects them as `attachment_*` context — from there the ordinary single-agent attachment path applies (multimodal forwarding for vision models, PDF/text extraction otherwise). On **later** turns the member's own conversation history carries them: `AttachmentForwarder` notes the earlier attachments and the `readAttachment` tool is auto-enabled for any conversation that has them, independently of `builtInToolsWhitelist`. A recruited member gets the same grant on its own first turn, and a nested `GROUP` member propagates the whole set down. A configured task that names [file parts](#task-file-parts-tasksattachments) is the exception: its turn carries only those parts.

**Bounds worth knowing:**

- The per-turn forwarding cap (`eddi.attachments.max-per-turn`, default 5) applies to each member turn. A discussion sharing more than that will have the surplus dropped for that turn, reported in the member's `attachments:errors` — visible in that member's conversation, **not** in the group transcript.
- `url`-only attachments are not blob-backed and are not re-hydrated after a HITL resume; blob-backed ones are — the discussion's own uploads and the files passed to it by reference, each with its part (`pages`, `unit`, `split`), from the list the group conversation document keeps (`attachmentSelectors`). A discussion stored before that list existed rebuilds only its own uploads.
- Inline files are held to the 1:1 limits — `eddi.attachments.max-size-bytes` per file, `max-per-conversation` and `max-total-bytes-per-conversation` per discussion, and the owner's per-user quotas — and a refusal answers `400` before the discussion runs. Deleting the discussion deletes its blobs.

### Members sharing files (`attachmentConfig`)

A member can hand a file of its **own** conversation to the discussion with the `shareWithGroup` tool — a PDF a member fetched or was given mid-run, say. The tool takes file names only, as `listAttachments` shows them (a part such as `report.pdf#u3` or `report.pdf#p4-9` too); the discussion it shares with is the one this member turn belongs to, decided by the engine, never an argument. Every other member receives the file on its next turn — at most `eddi.attachments.max-per-turn` files per turn, the rest on the turns after; a task turn that carries its own [file parts](#task-file-parts-tasksattachments) gets only those, so in a `documentSplit` run the file arrives on the member's next turn without task parts. A member that starts later gets it with the discussion's other files on its first turn; the sharer is not sent its own file back. A follow-up question receives pending files the same way. A turn the member conversation drops because it is busy or paused delivers nothing: the files stay pending, and a follow-up reports an error instead of an answer. A share is also refused while the store cannot tell which of the sharer's files are withheld. A view extracted from a file (an image, extracted text) cannot be shared this way; the file itself, or a part of it, can.

```json
"attachmentConfig": { "allowMemberSharing": true, "maxSharedPerDiscussion": 20 }
```

| Field | Default | Meaning |
|---|---|---|
| `allowMemberSharing` | off | `true` offers members the tool. |
| `maxSharedPerDiscussion` | `20` | How many files members may share with one discussion in total, at least 1. A value above `eddi.documents.sharing.max-shared-per-discussion` (default 20) is refused at save; a stored one above a bound lowered later is clamped with a WARN. |

**What `null` means.** `attachmentConfig` is a **switch, not a defaults block**: absent, the tool is never assembled; present with `allowMemberSharing` anything but `true`, it is not assembled either. Both sides must agree: the member agent's own LLM task needs [`documents.sharing.delegation: true`](langchain.md#handing-files-to-a-delegated-agent), and its `documents.sharing` limits (files per call, files per turn — counted together with `converseWithAgent`'s — and hops) apply to every share. The hop limit travels with the file: the other members' turns carry the sharer's effective `sharing.maxDepth` and the hops travelled, so none of them can pass it on further than the sharer could. The limit binds the receiving member's whole conversation, its own files included: once one member has shared under `sharing.maxDepth: 1`, the others can share nothing more, neither with the discussion nor with a delegated agent. Members sharing with each other do not add up hops. `enableBuiltInTools` and `builtInToolsWhitelist` do not gate the tool; the documents block is the agent's opt-in.

**Refusals**, each answered per file in the tool's reply:

- **People outside the file's owner.** When the discussion includes or may ask a person, a file is shared only if every one of them is its owner: for a conversation or personal-library file, the person's principal id must equal the user who uploaded or saved it. A team-library file is refused whenever there is a person, until team membership can be verified, and so is a file whose owner is not known. These people are the `HUMAN` members of the group and of nested groups, whoever the facilitator may escalate to (`facilitator.escalateTo`, with `ESCALATE_HUMAN` allowed), whoever decides a tie of a `HUMAN_DECIDES` vote, and the people already recorded in the discussion, also when they are no longer configured as members; when a nested group cannot be read, nothing is shared. A discussion that another one started (`delegate_to_group`, or a nested group) gives its answer back there, so for a **library** file the people who read that discussion, and those it was itself started from, count too, the people of their nested groups included, unless that discussion holds the file already: the whole file, or all the pages that are shared, in one part or in several. A chapter named only by its label (`report.pdf#u3`) counts as held only when that discussion holds the whole file. If those people cannot be read, library files are refused. The refusal then says that the answer goes back to the calling discussion, and names nobody. Files the member's conversation itself owns are not checked against them. The people are those at the time the file is handed over: a file already in the discussion is not taken back when somebody joins, or may be asked, later. Nothing is granted for a refused file. The same people are checked for a library file given to [`delegate_to_group`](#delegating-to-a-group-delegate_to_group) and for a library document in a `documentSplit`.
- **Not found** — a name that is not a file of the member's own conversation; the same text whether the file exists elsewhere or nowhere.
- **The cap** — once members have shared `maxSharedPerDiscussion` files with the discussion, every further one.
- **Already shared** — a file (or the same pages of one) the discussion already has.

The shared files are recorded on the group conversation document (`memberShares`, with the member conversations each has reached, and in `attachmentSelectors`), so a resumed discussion keeps them. The tool works only while the discussion runs on this node, like the task and artifact tools.

In the Manager, the switch "Members may share files" in a group's collaboration settings writes this block; an empty cap is left out, so the default of 20 applies.

## Nested Groups (Group-of-Groups)

Members can be other groups. The sub-group runs its own discussion and its synthesized answer becomes the member's response.

```
# Create sub-groups
create_group(name="Team A", memberAgentIds="a1,a2", style="PEER_REVIEW")  → g1
create_group(name="Team B", memberAgentIds="a3,a4", style="DEBATE")       → g2

# Create meta-group with GROUP members
create_group(
  name="Tournament",
  memberAgentIds="g1,g2",
  memberTypes="GROUP,GROUP",
  moderatorAgentId="judge-agent",
  style="ROUND_TABLE"
)
```

Depth tracking prevents infinite recursion (`eddi.groups.max-depth`, default: 3).
A group that would contain itself through its GROUP members (directly or via
other groups) is rejected when it is saved.

A sub-group runs inside its parent's budgets, not beside them. It gets the turns
the parent has left (`min(its own maxTurns, the parent's remaining turns)`), and
the turns it spends are charged back to the parent's count; a GROUP member whose
parent has no turn left is recorded `SKIPPED` ("Turn budget exhausted") without
starting a sub-discussion. A cancel of the parent reaches the sub-group too: it
stops before its next member turn. A sub-group that fails, or ends without any
member answering, is a `FAILED` turn of its GROUP member — not an answer.

Each GROUP-member turn runs a fresh child discussion, which is **closed** as soon
as its answer has been read: its member conversations end and the agents its
members created are cleaned up under its `lifecyclePolicy`, as for any closed
discussion. Its shared artifacts are **not** deleted, as they would be by a close
over REST or MCP: they move to the parent, so a sub-group whose deliverable is an
artifact hands it over along with its answer. Each keeps its id, content and
history, takes the next version (so a member's write that began before the close fails
its version check rather than moving the artifact back), and records where it came from in `carriedFromGroupConversationId`;
the parent's listeners get an `artifact_updated` event for it. An artifact whose
name the parent already uses (names are unique per discussion, case-insensitive)
takes the GROUP member's display name as a suffix — `Plan (Research Team)`, then
`Plan (Research Team 2)`. Carried artifacts do not count against the parent's
`maxArtifactsPerDiscussion`, which bounds what its own members create, and they
are listed, edited and deleted with the parent like its own; with artifact tools
enabled in the parent, its members can read and update them. Carrying stops once
the parent holds 1000 artifacts in all; an artifact that cannot be moved (that
cap, or a store error) stays on the closed child, as all of them do if the child
cannot be closed. A child's transcript and answer
stay readable, but it cannot be driven on its own —
`continue` and `followup` on a discussion with `depth > 0` are refused with
`409 Conflict` by the plain REST endpoints, and refused by the MCP tools too.
The streaming `continue/stream` endpoint has already opened its SSE stream when
it checks, so it answers `200` and ends the stream with a single `group_error`
event carrying the same refusal text. If the discussion cannot be read to check
its depth, the request fails rather than running. A child is held to its parent's budget only while the parent runs
it (the team budget admits and charges the root discussion), so a continuation of
the child would have spent outside it. Continue the parent instead.

## Custom Phases

For full control, define phases directly:

```json
{
  "name": "Custom Panel",
  "style": "CUSTOM",
  "phases": [
    {
      "name": "Independent Opinions",
      "type": "OPINION",
      "participants": "ALL",
      "turnOrder": "PARALLEL",
      "contextScope": "NONE"
    },
    {
      "name": "Peer Critique",
      "type": "CRITIQUE",
      "participants": "ALL",
      "targetEachPeer": true,
      "contextScope": "FULL"
    },
    {
      "name": "Final Synthesis",
      "type": "SYNTHESIS",
      "participants": "MODERATOR",
      "contextScope": "FULL"
    }
  ]
}
```

A `CRITIQUE` phase with `targetEachPeer: true` has every member critique each
peer in turn. Without it, each member reviews all peers' latest responses in one
turn.

### Per-phase controls

Beyond `type`/`participants`/`turnOrder`/`contextScope`, a phase carries four
controls that shape *when it stops* and *what it costs*:

```json
{
  "name": "Estimates",
  "type": "OPINION",
  "repeats": 3,
  "requiresApproval": false,
  "allowAbstention": true,
  "convergence": { "enabled": true, "minRepeats": 2, "threshold": 0.8, "judge": "MODERATOR" }
}
```

**`repeats`** runs the same phase N times over the growing transcript — the
mechanism behind DELPHI's rounds.

**`requiresApproval`** pauses the discussion at the phase boundary until a human
approves or rejects (see [HITL](hitl.md); with `hitlConfig.review.allowResultEdits` the approver may also edit a task's result or a synthesis — see [HITL Review & Audit](hitl-review-and-audit.md#group-task-and-synthesis-edits)). A pause can show the approver the draft, the claims or the objection that matter with `hitlConfig.approvalContext` — see [HITL Approval Card Context](hitl-approval-context.md). At `TASK` granularity on an `EXECUTE`
phase it pauses per submitted task instead.

**`onApproved`** (EXECUTE phases with `requiresApproval` at `TASK` granularity)
makes one configured `httpcalls` call with each task a person approves — the
approved, possibly edited result goes out exactly as approved, with no member
turn in between. It is how a team publishes only human-approved text (a member's
own gated tool call is rejected inside a group turn). Exactly-once rules,
credentials and a GitHub-comment example: [Group Approved-Result
Actions](group-approved-result-actions.md).

```json
{ "name": "Draft", "type": "EXECUTE", "requiresApproval": true,
  "onApproved": { "action": { "uri": "eddi://ai.labs.apicalls/apicallstore/apicalls/<id>?version=1", "call": "postIssueComment" },
                  "onFailure": "FAIL_TASK" } }
```

**`convergence` (I2)** ends a repeating phase early once the round stopped
producing movement, so a group that agreed after round 2 does not pay for round
5. A judge compares this round's contributions against the previous round's and
scores similarity against `threshold`; `minRepeats` (minimum 2 — one round has
nothing to compare against) guards against calling convergence before there is
evidence. `judge` selects who scores it: `MODERATOR` runs the moderator agent as
the judge (in its own conversation, so the judge's JSON-only prompts never leak
into a later SYNTHESIS turn). `SERVICE` with a `service` model makes one cheap
direct model call instead, needs no moderator, and books its spend as
`system:judge:*` — see [Group Convergence Judge: SERVICE](group-service-judge.md);
without a `service` model it falls back to the moderator path with a warning.
A `MODERATOR` judge in a group with no moderator is skipped and the phase
simply keeps going. Converging is a *real completed repeat*: it still
persists, still fires `onPhaseComplete`, and still runs the phase's decision
block.

**`convergence.mode`** selects what the judge decides. `"SIMILARITY"` (default) is the agreement score above.
`"VERDICT"` (E2) has the moderator *review* the latest repeat's result against the discussion's question
instead: the judge answers `{"passed": true|false, "feedback": "..."}` and the phase stops repeating as soon as
it passes. `threshold` is not used, and because nothing is compared, `minRepeats` may be `1` (absent means 1:
the check runs after every repeat). A refinement phase, where each repeat improves the draft on the table, is
the case for it:

```json
{
  "name": "Draft",
  "type": "REVISION",
  "repeats": 4,
  "convergence": { "enabled": true, "mode": "VERDICT" }
}
```

Either mode costs one moderator call per checked repeat, counted against `maxTurns` and stopped by the cost
ceiling, and neither ends a phase on doubt: an unparseable reply or a judge failure keeps it going. What stops
it differs. `SIMILARITY` stops once the agreement score reaches `threshold`. `VERDICT` stops only on a JSON
boolean `"passed": true`; prose or a string `"true"` keeps it going. The verdict is recorded as a `CONVERGENCE` transcript entry
(`Verdict: passed — …` or `Verdict: not passed — …`), which, like the similarity verdict, is not shown to the
members. An unknown `mode` is refused at save time.

**`allowAbstention` (I4)** appends an instruction telling members they may reply
with the single token `PASS` when they have nothing to add. A passing member
produces an `ABSTAINED` entry carrying no content: peers, the synthesizer and
the convergence judge never see it, so a late DELPHI round costs one short call
instead of three agents restating agreement in prose. The entry is still
*counted* — a round in which every scheduled participant abstained ends the
phase through the unanimous-abstention exit. Task phases never advertise the
token — the detector and the prompt read the same switch, so they cannot
disagree.

### Dissent (I4)

`"recordDissents": true` on the group gives every participant who did *not*
write a synthesis one short turn to state where they still materially disagree.
Non-`PASS` replies become public `DISSENT` transcript entries and populate
`decision.dissents`.

It is opt-in because it costs one extra short call per non-synthesizer. It is
nonetheless the honest design: the alternative is asking the synthesizer to
report the objections to its own synthesis, which is precisely the failure mode
a minority report exists to prevent.

### Phase Types

| Type | Purpose |
|---|---|
| `OPINION` | Share perspective on the question |
| `CRITIQUE` | Review another member's response |
| `REVISION` | Revise own response based on feedback |
| `CHALLENGE` | Argue against consensus (devil's advocate) |
| `DEFENSE` | Defend position against challenges |
| `ARGUE` | Present argument for a side (debate) |
| `REBUTTAL` | Counter opposing arguments |
| `PLAN` | Decompose the question into sub-tasks |
| `EXECUTE` | Work on assigned sub-task |
| `VERIFY` | Review and validate another member's work |
| `SYNTHESIS` | Moderator produces balanced conclusion |
| `VOTE` | Collect explicit ballots and tally a decision (I14) |
| `PROPOSAL` | State an opening offer in a negotiation (I11) |
| `BARGAIN` | Counter, concede, or sign an acceptance (I11) |
| `RETRO` | Draw process lessons into team memory (I8) |

### Context Scopes

| Scope | What the agent sees |
|---|---|
| `NONE` | Only the question (independent) |
| `FULL` | All previous transcript entries |
| `LAST_PHASE` | The previous phase's entries **and the current phase's so far** — in a sequential phase, that is what lets the second speaker react to the first |
| `ANONYMOUS` | Previous entries with speaker names removed |
| `OWN_FEEDBACK` | Only feedback addressed to this agent |
| `TASK_ONLY` | Only this agent's assigned task from the plan |
| `TASK_WITH_DEPS` | Assigned task plus outputs from dependency tasks |

### TASK_FORCE Configuration

The TASK_FORCE style uses a 4-phase pipeline: **Plan → Execute → Verify → Synthesize**.

1. **PLAN** — The moderator decomposes the goal into actionable tasks and assigns each to an agent
2. **EXECUTE** — Agents execute their assigned tasks in parallel (each sees only `TASK_ONLY` or `TASK_WITH_DEPS` context).
   A member turn that produces no result — skipped (timed out, unavailable, paused) or errored under
   `onAgentFailure: SKIP` — **fails** its task rather than completing it empty, so tasks that depend on it do not
   run without its output. Under `ABORT` the member's remaining tasks in that wave are not started.
3. **VERIFY** — The moderator reviews each task result against the original goal
4. **SYNTHESIS** — The moderator combines all verified results into a coherent final deliverable

A HUMAN member can execute tasks too, when a task is assigned to them explicitly — see
[humans as task-force executors](group-human-decisions.md#humans-as-task-force-executors).

#### Rework within a run (`maxReworks`)

By default a task that fails VERIFY is `FAILED`, which is final. With `maxReworks` on the group, the verifier's
verdict becomes a request for another attempt:

```json
{ "style": "TASK_FORCE", "maxReworks": 2, "protocol": { "maxTurns": 40 } }
```

Inside the VERIFY phase, every task that failed goes back to `ASSIGNED` with the verifier's `feedback` as its
`verificationNote`. The EXECUTE phase before VERIFY runs it again, and the member's input ends with
*"Reviewer feedback on the previous attempt (address this): …"*, the same channel `onTaskRejection: RETRY` uses
for a human reviewer's note. VERIFY then checks the new result. Each task is reworked at most `maxReworks`
times in a run; after that it stays `FAILED`. A dependent task that was waiting on a reworked one runs in the
same wave once its dependency completes, and is verified with it.

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `maxReworks` | integer, `0`..`5` | `0` | Reworks per task within one run. `0` keeps a failed verification final, the behaviour before 6.6 |

- **Budgets.** A rework round needs one turn per reworked task plus one for the verifier. When
  `protocol.maxTurns` has no room for that, or the cost ceiling is reached, the tasks stay `FAILED` and the
  transcript says *"Rework stopped: …"*. A rework that was scheduled but could not run ends `FAILED` too, never
  stranded `ASSIGNED`.
- **Human approval wins.** When the EXECUTE phase gates tasks for approval (`hitlConfig.granularity: TASK` and
  `requiresApproval`), `maxReworks` is not applied (a warning is logged): the human's decision on each task is
  the check, and `onTaskRejection: RETRY` is how a person asks for another attempt.
- **Records.** Every return is a `VERIFICATION` transcript entry, *"Returned for rework (1/2): <subject> —
  the verifier's feedback is on the task"*, and is counted by `eddi_group_task_reworks_total`. The note does not
  quote the feedback: it is the engine's, and every member is shown it, including one that requires peer
  verification of a verifier whose entry does not verify. The per-task counts are stored with the
  discussion (`taskList.reworkCounts`), so the bound holds across a pause.
- **Feedback is model text.** The verifier's feedback reaches the member as part of its input, as every group
  member already reads its peers' contributions. It is never template source.

**A verifier that does not answer** — not deployed, skipped, failed (its provider is down) or timed out —
verifies nothing: every task of that pass is failed with the note *"Not verified: the verifier did not answer"*
(and reworked, within `maxReworks`, unless the verifier's turn was `SKIPPED` — not deployed, a pause the group
cannot honour — which would be skipped again, so the tasks are failed once and no rework starts). A missing
verdict is never a pass.

**An unparseable verdict** (the verifier answered, but the reply holds no one JSON array of verdict objects to read)
auto-verifies every task of that pass by default, as before. The verdict is the one balanced JSON array in the reply
that parses and holds an object naming a `subject`, so prose around it — including bracketed asides such as
`Checked [details]: [...]` and unrelated arrays such as a list of sources — does not make it unparseable. Lists that
only refer to tasks do not compete with a list that carries `passed` (see below). Without such a list, a second array
naming a `subject` does: the engine cannot tell which of the two the verifier meant, so the reply is unparseable and
the policy below applies. Two or more lists that each carry a `passed` on a task are unreadable under `FAIL` only;
under `PASS` their rejections and unrejected passes are applied, and unnamed tasks stay `COMPLETED`. An unparseable
verdict is no longer silent: it is logged as a warning naming the group and counted by
`eddi_group_verify_unparseable_total`. A steady rate means the moderator's model ignores the verdict format.

That default fails open: a verifier that a reviewed result talks out of the format approves everything. Set
`taskListConfig.onUnparseableVerdict` to `FAIL` (**recommended** wherever the verifier is the check that matters)
to fail those tasks instead — with `maxReworks` they then go back for another attempt. Under `FAIL`, a verdict
entry with no `passed` field also counts as not passed, where the default reads it as a pass, and a task a
readable verdict does not name is failed too (the default leaves it `COMPLETED`, unchecked). The VERIFICATION
transcript entry renders the verdict as applied, with a line for every task the policy failed.

**A verdict is matched by task id.** The built-in VERIFY prompt shows each task's `TASK ID` and asks for it back as
`"id"`; an entry with the id of a task under review settles that task. When the reply holds a list with a `passed` on a
task, lists that only refer to tasks (by id, or repeating their labels) are ignored; a list of labels without any
`passed` is read as the verdict only when no other list decides. Should its `subject`
be the label of a different task, the entry contradicts itself: a pass then approves none of the tasks it points at, and
a `"passed": false` fails all of them. When several entries name one task and at least one does so by id, a rejection
wins over a pass, in whatever order they stand. A reply with two or more lists that each carry a `passed` on a task is
not read as one verdict: under `PASS` every `"passed": false` in any of them is applied, a pass is applied only where
none of them rejects the task, and tasks none of them names stay `COMPLETED`; under `FAIL` the reply counts as
unreadable and every task fails. A custom VERIFY
`inputTemplate` can show it as `{task.id}` (inside `{#for task in completedTasks}`). An entry without an id, or with
one that names no task under review, is matched by its `subject`, so custom prompts and models that return only the
label keep working.

**Two tasks shown with the same label** (`Review\nlogs` and `Review logs` both show as "Review logs") cannot be
told apart by that label, so a verdict naming only the label settles neither. Under either policy, a
`"passed": false` on it fails every task shown that way (each goes back for rework), and a `"passed": true` on it
approves none of them — the VERIFICATION transcript entry says so (*"Not applied — 2 tasks are shown with this
label"*) instead of reporting a pass. Such a reply is still a readable verdict, so the `PASS` default never
auto-verifies those tasks: they stay `COMPLETED`, unchecked, like a task the verdict did not name (under `FAIL`
they are failed).

```json
{ "style": "TASK_FORCE", "taskListConfig": { "onUnparseableVerdict": "FAIL" } }
```

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `taskListConfig.onUnparseableVerdict` | `PASS` \| `FAIL` | `PASS` | What VERIFY does with the tasks a verdict left unsettled. After an **unreadable** verdict, `PASS` auto-verifies every task of the pass (the behaviour before 6.7) and `FAIL` fails them. Two rival lists that decide on tasks are the exception under `PASS`: every rejection and each pass no list rejects is applied, and unnamed tasks stay `COMPLETED`. After a **readable** one, a task it did not name, or named only by a label it shares with another task, stays `COMPLETED` and unchecked under `PASS` and is failed under `FAIL`; `FAIL` also reads an entry without `passed` as not passed |

Task results reach the verifier, and a dependency's result reaches the task that depends on it, inside a
` ``` ` fence (a fence inside the result is broken), under the line that tells the model fenced text is quoted
from other participants. The same holds for the engine's other prompts that quote members — the bid prompt
(each task's subject and description sit in one fenced block, the subject on one line, which is the form a bid
echoes), the convergence and verdict judges, the facilitator's briefing, the dissent round and the window
summarizer (the previous rolling summary included).

#### Pre-Configured Tasks

Pass a `tasks` array to skip the PLAN phase entirely — useful for deterministic, repeatable workflows:

```json
{
  "name": "Documentation Team",
  "style": "TASK_FORCE",
  "moderatorAgentId": "moderator-id",
  "members": [
    {"agentId": "researcher-id", "displayName": "Researcher"},
    {"agentId": "writer-id", "displayName": "Writer"}
  ],
  "tasks": [
    {
      "subject": "Research topic",
      "description": "Research the key trends and data points.",
      "assignToRole": "Researcher",
      "priority": 0
    },
    {
      "subject": "Write article",
      "description": "Using the research findings, write a 500-word article.",
      "assignToRole": "Writer",
      "dependsOn": ["Research topic"],
      "priority": 1
    }
  ]
}
```

When `tasks` is provided, the system posts `[System] "Pre-configured task plan: N tasks"` instead of invoking the moderator's LLM.
A `CUSTOM` group whose phases include `EXECUTE` but no `PLAN` gets the same
materialization at the start of `EXECUTE`. A `requiresApproval` gate on a PLAN
phase does not apply there, because there is no plan phase to pause after.
An EXECUTE phase materializes the configured tasks only while the task list is
empty, so an EXECUTE after a PLAN never files them twice.

#### Task file parts (`tasks[].attachments`)

A configured task can work on part of a file the discussion was started with — "pages 12–19 of the
report" — instead of every member getting the whole file. Each entry of a task's `attachments` names a file
by its **position** among the discussion's attachments and, optionally, which part of it:

```json
{
  "name": "Report Review",
  "style": "TASK_FORCE",
  "moderatorAgentId": "moderator-id",
  "members": [
    {"agentId": "analyst-a", "displayName": "Analyst A"},
    {"agentId": "analyst-b", "displayName": "Analyst B"}
  ],
  "tasks": [
    {
      "subject": "Market overview",
      "description": "Summarize the market overview chapter in five bullet points.",
      "attachments": [{"attachmentIndex": 0, "unit": "u3"}]
    },
    {
      "subject": "Risks",
      "description": "List every risk the report names, with its page.",
      "attachments": [{"attachmentIndex": 0, "pages": "80-91"}]
    },
    {
      "subject": "Merge",
      "description": "Combine both summaries into one page.",
      "dependsOn": ["Market overview", "Risks"]
    }
  ]
}
```

| Field | Meaning |
|---|---|
| `attachmentIndex` | Required. 0-based position of the file among the discussion's `attachments`, in the order they were sent. It must be a stored file (inline `data`, or a stored file a nested group passed down); a hosted `url` cannot be sent in parts. |
| `pages` | `"<from>-<to>"`, 1-based and inclusive. Authoritative. |
| `unit` | A chapter id such as `u3` or `u3.1`, as the document's structure numbers it under the group's split: its [`documentSplit.split`](#chapter-tasks-from-one-document-documentsplit) when the group has that block, else the default split every agent gets (one unit per outline chapter where the PDF has an outline). It is turned into pages when the task is created. |

Neither `unit` nor `pages` sends the whole file. Both must name the same pages. A file part is only for a
PDF.

**What a member receives.** The member's turn for that task carries exactly the task's parts — granted to its
conversation and injected as `attachment_*` context, on that turn whether or not it is the member's first —
and **not** the discussion-wide set. Each part travels with its pages, so the member gets those pages even
when its own agent cuts the file into different chapters. A document-capable model receives a PDF of only
those pages; other models receive the pages' text (see
[What the model receives](attachments-guide.md#what-the-model-receives)). The task prompt says which pages are attached ("This task
covers pages 80-91 of the discussion's file(s)."). A task without `attachments` behaves as before: its
member gets the discussion's files on its first turn. A member whose first turn is a task with
`attachments` is never given the discussion-wide set, not even on a later turn for a task without them. A nested `GROUP` member assigned such a task hands
its sub-group the parts, not the whole files.

**When parts cannot be sent, the task fails before it runs** — with the reason in its `verificationNote` and
an `ERROR` entry in the transcript — and is never assigned. It is never run with the whole file instead. This
happens when the index is past the last attachment, the file is a hosted `url`, a part of a non-PDF file is
asked for, the chapter does not exist or the pages lie outside the document, a `unit` and `pages` disagree,
the discussion cannot read the file, or the task names more parts than a member turn takes
(`eddi.attachments.max-per-turn`, default 5; each part counts as one attachment). A task that depends on a
failed task does not run either. At save time a group is refused when an index is negative or missing, a
page range is not written `first-last`, a unit is not written `u3`/`u3.1`, or a task names more than 20
parts.

The resolved parts (storage reference, pages, chapter id and split hash) are stored on the task, so a
restarted or resumed discussion sends the same pages. A part is granted exactly as the discussion's files
are granted to every member, so it gives a member access to nothing beyond them: it limits what is *sent*,
not what the member could read with `readAttachment`. A part is given only when the discussion itself can
read the file. If the discussion is resumed before its tasks are created, the attachment list is rebuilt
from the store, which holds stored files only — so name stored files first if a group also takes `url`
attachments.

#### Chapter tasks from one document (`documentSplit`)

A group can file **one task per chapter** of the PDF a discussion is started with, in document order, with
no LLM planning: a fan-out over a long report, each member summarizing its chapters. `documentSplit` is a
task source beside `tasks`, at the top level of the group:

```json
{
  "name": "Report Readers",
  "style": "TASK_FORCE",
  "moderatorAgentId": "moderator-id",
  "members": [
    {"agentId": "reader-a", "displayName": "Reader A"},
    {"agentId": "reader-b", "displayName": "Reader B"},
    {"agentId": "reader-c", "displayName": "Reader C"}
  ],
  "documentSplit": {
    "enabled": true,
    "split": {"strategy": "AUTO", "maxUnitTokens": 12000, "maxUnits": 40},
    "perUnitInstruction": "Summarize '{unit.title}' (pages {unit.pages}) of {document.name} in at most 200 words.",
    "assign": "ROUND_ROBIN",
    "maxUnitsPerMember": 6,
    "maxParallelUnits": 4,
    "waitForStructure": true,
    "merge": {"strategy": "MODERATOR_SYNTHESIS"},
    "maxCostPerUnit": 0.40,
    "onUnitFailure": "NOTE_GAP",
    "retryOnOtherMember": true
  },
  "protocol": {"maxCostPerDiscussion": 5.00}
}
```

**What `null` means.** `documentSplit` is a **switch, not a defaults block**: absent, or present with
`enabled` other than `true`, the split does not run — no structure is read, no task filed, no estimate
made. An enabled block, or one that sets `split`, gives the group its own split, which the [file parts](#task-file-parts-tasksattachments)
of its configured `tasks` are resolved under; otherwise they keep the deployment's split.

| Field | Default | Meaning |
|---|---|---|
| `enabled` | — | `true` turns the split on |
| `split.strategy`, `split.pagesPerUnit`, `split.maxUnitTokens`, `split.minUnitTokens`, `split.maxUnits` | `AUTO`, 10, 12000, 500, **40** | How the document is cut into chapters — the keys of an agent's [`documents.split`](document-handover.md#split-strategies). Unset values come from the operator defaults `eddi.documents.defaults.split.*`, else these; the operator bounds of `split.*` apply |
| `perUnitInstruction` | the instruction above | The task description. Exactly three placeholders: `{unit.title}`, `{unit.pages}`, `{document.name}`; any other expression is refused at save |
| `assign` | `ROUND_ROBIN` | `ROUND_ROBIN` over the members that are not HUMAN (and not the moderator, unless no one else is left), in member order; `ROLE:<name>` over the non-HUMAN members of that role |
| `maxUnitsPerMember` | 6 | Most chapter tasks one member takes (1–50) |
| `maxParallelUnits` | 4 | Most members working on chapters at the same time (1–100): an EXECUTE wave runs at most this many members, the others' tasks wait for the next wave |
| `waitForStructure` | `true` | Wait for a document structure that is still being computed. Today the structure is always computed on the spot, so there is nothing to wait for |
| `merge.strategy` | `MODERATOR_SYNTHESIS` | How the chapter results become the answer: `MODERATOR_SYNTHESIS` — the moderator's SYNTHESIS turn reads them in document order; `CONCATENATE` — the results in document order, each under its heading, *are* the answer, with no model call. See [merging the chapters](#merging-the-chapters-and-when-one-fails) |
| `maxCostPerUnit` | 0.40 | Most one chapter may cost, in USD, over all its attempts (above 0). A chapter that reaches it gets no further attempt — no retry on another member, no rework |
| `onUnitFailure` | `NOTE_GAP` | What a chapter that fails for good does: `NOTE_GAP` — the merge names it in place and the run goes on; `FAIL` — the discussion fails |
| `retryOnOtherMember` | `true` | Retry a failed chapter once on the next member `assign` hands chapters to |

Not available yet, and refused at save: `assign: "BID"`, `merge.strategy: "HIERARCHICAL"` and
`merge.maxInputTokens` (reducing along the document's outline when the results are too long for one turn).
The model accepts the keys, so a client may send the full shape.

**In the Manager.** A TASK_FORCE or CUSTOM group's collaboration settings (the group page, **Edit**) hold the panel
"Split a document across the team": the switch, the instruction with its three placeholders as buttons, assignment,
merge, chapters per member, parallel chapters, the cost ceiling per chapter, the failure policy and the retry on
another member, plus the capacity rule for the group's members. A field left empty is not written, so the default
applies; `split.*` and `waitForStructure` have no control and are kept as stored. Turning the switch off removes
the block. Two blocks stay, because their split still decides how configured tasks' file parts resolve: one that sets
`split` is saved with `enabled: false`, and one that was already off when loaded is kept as stored. The estimate is not shown there: there is no endpoint for it, and a run above the ceiling is refused when
it starts.

**How it runs.** At the PLAN phase (or an EXECUTE phase with no PLAN before it), after the configured `tasks`:

1. The discussion must hold **exactly one stored PDF** among its attachments. With none or several, a `PLAN`
   transcript note says so and the split contributes nothing — the group behaves as if it had no
   `documentSplit` (with no configured `tasks` either, the moderator plans as usual).
2. The document's chapters are read under the group's `split` (the [document structure](document-handover.md)).
3. **Chapters are fitted to the team, never refused for their number.** The team takes
   `members × maxUnitsPerMember` tasks (counting the members `assign` hands chapters to). With more chapters,
   adjacent ones are merged — the pair with the fewest tokens first, preferring a pair that still fits
   `maxUnitTokens`, whole pages only — and a note says "merged 40 chapters into 18 tasks". A merged task
   covers its chapters' pages and has no chapter id. The run is refused only when fitting would put more than
   one member's share (`maxUnitsPerMember × maxUnitTokens` tokens) into one task, with the numbers.
4. One task per chapter (or merged run of chapters), in document order: subject `u3 — <title>`, priority the
   chapter's position, description the rendered `perUnitInstruction`, and as its [file part](#task-file-parts-tasksattachments)
   the chapter's pages. The member's turn carries exactly those pages. The tasks are assigned when they are
   created, even in a group whose task default is `BID`.
5. **The cost is estimated before any model call.** Per chapter: its tokens, the instruction and some prompt
   around it at the assignee's input price, plus an expected 1,000 output tokens at its output price —
   priced like every model call (the task's own prices, else the price catalog). When the estimate plus what
   the discussion already spent exceeds `protocol.maxCostPerDiscussion` (for a nested group, the tighter of its own
   and what its parent had left), the discussion fails before any member turn, with both numbers in an `ERROR`
   transcript entry: *"Document split refused before any model call: the 18 chapter tasks are
   estimated at $6.20, above protocol.maxCostPerDiscussion of $5.00"*. The caller is told the same
   sentence with the id of the discussion (stored `FAILED`, or `COMPLETED` when a continued discussion had already answered in an earlier round): `POST /groups/{groupId}/conversations` answers
   **409** (text body, `Location` naming the discussion), the streaming endpoint sends it as the
   `group_error` event, and the MCP tool `discuss_with_group` answers `errorCode: CONFLICT` with
   `details.groupConversationId`. `continue` answers the same way when the continuation's PLAN phase refuses on the
   cumulative cost (REST 409 with `Location`, the MCP tool `continue_group_discussion` `CONFLICT`). Only the discussion's
   *own* refusal is answered this way: a nested child group that refuses propagates through the parent's member turn
   and surfaces as an execution failure (REST 5xx, the generic "The group discussion failed." stream event), without the
   child's discussion id. A member whose model has no price
   makes the estimate "unknown" for it; the run proceeds and the note says so. Only the chapter turns are
   estimated, not a synthesis or verification turn after them; and the estimate is made at the PLAN phase, so in a
   `CUSTOM` group, phases before it have already run. The split may file more tasks than `protocol.maxTurns`
   leaves turns for; the tasks beyond it do not run.

**HUMAN members.** A document in a personal library is refused when the group has a HUMAN member who is not
its owner; a document in a team library is refused when the group has any HUMAN member, until team
membership can be verified. HUMAN members of nested groups count, and so do people already recorded in the
discussion, the person the facilitator may escalate to and the one who decides a tie; a library document is also refused when a nested group cannot be read. A document the discussion
itself owns (uploaded to it) has no such rule.

**Template safety.** The chapter title comes from the PDF and the file name from the uploader: both are
values, never part of the template's source, so a title such as `{#eval …}` reaches the member as that text.
A title is stripped of control characters and cut at 200 characters.

##### Merging the chapters, and when one fails

**In document order.** Members finish in any order; the merge does not. The SYNTHESIS phase after a split
reads the chapters of the latest split in the order of the document, each headed by its label, title and
pages, with a chapter that has no result named in place:

```text
[u3 'Market', p.12–19]
…the member's summary…

[u7 'Risks', p.80–91: not summarized — Agent not deployed]
```

- **`MODERATOR_SYNTHESIS`** (default): the moderator is given the question and the chapters in that order,
  each result between quote fences, and asked to write one answer that follows the document and says where a
  chapter is missing rather than guessing it. This prompt replaces the default synthesis prompt, which would
  quote the same results a second time in the order they finished. A SYNTHESIS phase with its own
  `inputTemplate` keeps it, and the chapters follow it in order. The chapter results share the synthesis
  prompt's quoting bound: when they are longer together, each is cut to an equal share and none is dropped.
  A member that requires peer verification is shown a result it cannot verify as a gap.
- **`CONCATENATE`**: the chapters in that order, under their headings, are the discussion's answer, recorded
  as a `SYNTHESIS` entry of the engine. No model is called — neither a synthesizer nor a dissent round.

The reason of a gap is always the engine's own words (`Agent not deployed`, `the member's turn failed`,
`its result was not accepted in verification`, `it did not run before the turn or cost budget ran out`, …),
never provider or exception text.

**When a chapter fails.** A chapter fails when its member's turn produces nothing (the member is not
deployed, times out, errors) or throws. Then:

1. With `retryOnOtherMember` (the default) it is handed **once** to the next member `assign` hands chapters
   to — never a HUMAN member — and runs in the next wave; a `PLAN` note says so. A retry is not a rework:
   `maxReworks` still counts only what VERIFY sends back, and a VERIFY rejection is never retried on
   another member.
2. Failing again (or with no other member to take it), it is a **gap** (`NOTE_GAP`) that the merge names,
   and the run goes on — even under `protocol.onAgentFailure: ABORT`, which does not apply to chapter tasks.
   Under `onUnitFailure: FAIL` the discussion fails, naming the chapter and its pages.

**`maxCostPerUnit`** bounds a runaway chapter with the cost the group already tracks per member: after each
of the chapter's turns, what the member's ledger grew by is added to the chapter. A chapter whose total
reaches the bound gets no further attempt — no retry, no rework — and a `PLAN` note says so; a result its
last turn produced is kept, since it is paid for. The check runs after a turn, so one turn can overshoot the
bound: like `protocol.maxCostPerDiscussion`, it stops further spending rather than cutting a turn short. A
member whose model has no price costs $0 and is never stopped.

##### The `SUMMARY` cache: a repeat run is free

A completed chapter result is stored on the document as a `SUMMARY` derived file under the key

```text
sum:<splitHash>:<pages>:<instrHash>:member:<agentId>@<agentVersion>:<model>
```

— the split, the chapter's pages, the first 16 hex characters of the SHA-256 of the rendered instruction and the member's task input (so\nthe discussion question is part of it),
the member agent and version that produced it, and its model (`<type>/<model>` of its first LLM task; a
`:` in any part is percent-encoded). Before a chapter task runs, the engine looks the key up on the
document; a hit completes the task with the stored result as that member's entry, a `PLAN` note says
"result reused from the document's summary cache", and **no member turn runs**. So a second identical run
costs nothing for the chapters it finds.

- **Owner-scoped.** The entry lives on the document's root and belongs to its owner, like every derived file;
  the lookup is on the root the discussion holds. Two users who uploaded the same bytes have two roots and
  share nothing. On a team-library document the team shares the cache by construction.
- **Any change is a miss**: another split, other pages, another instruction, another member agent or version,
  another model.
- **Only a first attempt** looks up the cache: a rework (or a task a reviewer sent back) would otherwise get
  the very result that was not accepted. The result of a rework replaces the stored one.
- **Not cached:** a GROUP or HUMAN member, a member whose version or model is not known, a result waiting for
  a person's approval (HITL `TASK`), and identical text already stored under another key (the store keeps
  one copy per document).
- A lookup that fails is a miss; a store that fails (a derived-file cap, a quota) is logged and never fails
  the chapter.

#### Task Dependencies

Use `dependsOn` to create sequential execution chains. Each entry references a task `subject`:

- Tasks with no dependencies execute in **parallel**
- Tasks with dependencies wait for their predecessors to complete
- Dependent tasks receive their predecessor's output via the `TASK_WITH_DEPS` context scope
- **Cycle detection** prevents circular dependency chains (fails fast at planning time)

#### Task Statuses

| Status | Meaning |
|---|---|
| `PENDING` | Waiting for dependencies or execution |
| `ASSIGNED` | Assigned to an agent, waiting to start |
| `IN_PROGRESS` | Currently being executed by an agent |
| `COMPLETED` | Agent produced output |
| `VERIFIED` | Moderator verified the result |
| `BLOCKED` | Reserved for dependency/resource blocking — recognized as non-terminal, but the engine does not set it yet |
| `AWAITING_APPROVAL` | Result submitted, waiting on a human (TASK-granularity HITL) |
| `FAILED` | Agent or verification failed |

### Bid-based assignment (I18, CNP-lite)

The planner cannot know members' actual fit or load. Setting
`assignmentMode: "BID"` — per task on a `TaskDefinition`, or as the group
default on `taskListConfig` — leaves those tasks unassigned at PLAN time; the
execution wave **announces** them to eligible members in blind, parallel bid
turns and **awards** each to the highest self-assessed confidence:

```json
"taskListConfig": { "assignmentMode": "BID" },
"tasks": [
  { "subject": "Write the migration", "description": "...", "assignmentMode": "BID" }
]
```

- Members reply `{"bids": [{"subject", "confidence": 0..1, "estimatedComplexity":
  "XS|S|M|L", "rationale"}]}` — three-tier parse; prose casts no bids; bids on
  unannounced tasks are dropped; confidence is clamped.
- **Blind**: the bid prompt carries the announced tasks and nothing else — no
  transcript, no peer bids. Bid replies land as `BID` transcript entries
  (peer-hidden while the phase runs, auditable afterwards).
- **Deterministic award**: highest confidence; ties break by speaking order,
  then agent id. The winning bid is recorded per task
  (`taskList.awardedBids[taskId] = {agentId, confidence, estimatedComplexity,
  rationale}`).
- **Never stalls a wave**: a task nobody bid on falls back to the ROLE path,
  and the auction skips itself entirely (logged) when it cannot beat its own
  overhead — fewer than 2 eligible bidders or fewer than 2 unassigned tasks —
  or when the remaining turn budget cannot cover one bid turn per member.
- Bid turns are real member turns: they count toward the turn budget and their
  cost lands in the discussion's cost attribution.

### Dynamic Agents

During TASK_FORCE (or any group) discussions, agents with the appropriate LLM tools can **create, recruit, and delegate to new agents at runtime**:

| Tool | Purpose |
|---|---|
| `CreateSubAgentTool` | Create a new ephemeral agent with a specific system prompt |
| `ConverseWithAgentTool` | Delegate a sub-task to an existing deployed agent |
| `FindAgentsByCapabilityTool` | Discover agents by capability keywords |
| `RecruitAgentTool` | Bring a discovered agent into the discussion as a member |
| `TeardownAgentTool` | Clean up dynamically created agents |

The model calls them by their method names (`createSubAgent`, `converseWithAgent`, `findAgentsByCapability`,
`recruitAgent`, `teardownAgent`, plus `retainAgent` / `unretainAgent` on the teardown tool). They need the member's
`enableBuiltInTools`, and a member whose `builtInToolsWhitelist` is non-empty receives each only if the list names its
slug: `create_sub_agent`, `converse_with_agent`, `find_agents_by_capability`, `recruit_agent`, `teardown_agent`.

#### Recruitment

Discovery and recruitment are two halves of one capability, and both are gated by
`allowRecruitment`. `findAgentsByCapability` locates a specialist;
`recruitAgent(agentId, role, reason)` brings it in.

A recruit **joins from the next round**, never mid-round — a roster that changed
while a round was running would move the speaker index a paused discussion
resumes from, and change the denominator the convergence and unanimity checks
already computed for the round in flight. The recruitment is recorded as a
`FACILITATION` transcript entry naming the recruiter, the recruit, the role and
the reason, so the rest of the team can see why the roster changed.

Recruitment is refused, with an actionable message, when the agent is not
deployed, is already a member, is the recruiter itself, when
`maxRecruitedAgentsPerDiscussion` is reached, or when the discussion's owner may
not use the agent. A recruit speaks as that owner and at their cost, so with
workspaces enforced it has to be an agent the owner could have started a
conversation with: their own, one shared with them directly, or a published one.
Team shares do not count here — the member turn runs without the owner's token,
so their team memberships are unknown. An owner who holds `eddi-admin` on the
request that drives the turn is admitted, as they are everywhere else. The access
check runs before the deployment check, so a refusal never reveals whether an
off-limits agent is deployed.

**Recruits are never torn down.** They are pre-existing deployed agents the
discussion borrowed, so `TeardownAgentTool` and end-of-discussion cleanup leave
them alone — undeploying one would take it away from every other conversation
using it. Only agents the discussion *created* are cleaned up.

#### DynamicAgentConfig

Guardrails for dynamic agent creation are configured per-group via `AgentGroupConfiguration.dynamicAgents`:

```json
{
  "dynamicAgents": {
    "enabled": true,
    "allowCreation": true,
    "allowRecruitment": true,
    "allowDelegation": true,
    "maxCreatedAgentsPerDiscussion": 5,
    "maxRecruitedAgentsPerDiscussion": 10,
    "maxDelegationsPerTask": 3,
    "lifecyclePolicy": "ephemeral",
    "inheritParentModel": true,
    "allowedProviders": ["anthropic", "openai"],
    "allowedModels": {
      "anthropic": ["claude-sonnet-4-6"],
      "openai": ["gpt-6.2-sol"]
    }
  }
}
```

| Setting | Default | Purpose |
|---|---|---|
| `enabled` | `false` | Master switch for dynamic agent capabilities |
| `allowCreation` | `false` | Allow creating new agents (vs. only recruiting existing) |
| `allowRecruitment` | `false` | Allow recruiting already-deployed agents into the discussion |
| `allowDelegation` | `true` | Allow delegating sub-tasks to other agents |
| `maxCreatedAgentsPerDiscussion` | `5` | Cap on new agents created per discussion — counted across **all** members, not per member, including members whose turns run in parallel (each creation claims its slot on the live discussion before the agent is set up); a torn-down agent frees its slot |
| `maxRecruitedAgentsPerDiscussion` | `10` | Cap on recruited agents per discussion |
| `delegationTimeoutSeconds` | `60` | How long a delegating agent waits for its delegate's turn. Non-positive falls back to the default |
| `delegationBudgetShare` | `0.8` | How much of what the caller has left under its cost ceiling one delegation is handed, above `0` up to `1`. With `1`, a delegation that times out ends the caller's turn at its next model round. Ignored without a ceiling; a value out of range falls back to the default |
| `maxDelegationsPerTask` | `3` | Cap on delegations per task |
| `maxDelegationDepth` | `3` | How deep a delegation chain may nest before it is refused. The ceiling travels with the chain: each hop applies the stricter of its own limit and the one it was handed, so a delegate with a higher limit cannot extend a chain the originator capped |
| `allowedDelegationTargets` | `null` (any deployed agent) | Whitelist of agent ids a member may delegate to |
| `lifecyclePolicy` | `ephemeral` | `ephemeral`, `keep-deployed`, `undeploy-only`, or `agent-decides` (stored and returned in this form; upper-case `KEEP_DEPLOYED` is accepted on input too) |
| `inheritParentModel` | `true` | Created agents inherit the parent's provider, model and API-key **reference** — see below |
| `allowedProviders` | `null` (any) | Whitelist of LLM providers |
| `allowedModels` | `null` (the parent's model only) | Per-provider model whitelist. Without one, a sub-agent runs on the parent's own provider and model — any other choice is refused; list a model here to allow it |

Dynamic agents are tracked in `GroupConversation.dynamicMembers`, `createdAgentIds`, and `retainedAgentIds`.

**Dynamic agents cannot sign.** `create_sub_agent` creates an agent with no
identity, and a new agent cannot be created with `signInterAgentMessages` on.
In a group where any member, the moderator or the facilitator requires peer
verification, a created agent's contributions are therefore withheld from the
verifying readers as `UNSIGNED`, and its ballots, proposals, lessons and task
results count for nothing in the group's records ([Signed contributions](#signed-contributions)).
In such a group, leave `dynamicAgents.allowCreation` off and recruit existing
agents that have keys instead.

**What the tools may touch.**

- `teardown_agent` undeploys (and optionally deletes) only an agent that is both
  in the conversation's created list **and** carries a `dynamicOrigin` in its own
  configuration naming the calling conversation or its discussion.
  `create_sub_agent` stamps that marker on the version it deploys; an agent a
  person built has none, so it can never be torn down by a tool. Only the engine
  writes the marker: `POST /agentstore/agents` drops it from every body (a marker
  naming someone else's conversation would put the agent in that user's sub-agent
  cap and that conversation's cleanup), an agent update (`PUT`, a merge import, an
  upgrade) keeps the stored value whatever the body says, and a duplicate or a ZIP
  import that creates a new agent drops it. `create_sub_agent` creates its agent
  through that same endpoint and then records the marker in-process as the next
  version (so a sub-agent starts at version 2), which is the one it deploys. A
  `PUT` that read the unmarked version 1 is then refused as modified rather than
  erasing the marker.
- If the marker cannot be recorded, or a later setup step fails, the setup rolls
  back **on a best-effort basis**. It deletes the agent first. If that delete is
  refused and the agent still exists (typically because someone saved a newer
  version in the meantime), the rollback stops there: the agent, its workflow,
  its extension documents and a vaulted API key created for it are all kept,
  because the surviving agent may still reference them. Such an agent may carry
  no marker. The log says `Rollback for '<name>' kept the dependent documents and
  the vaulted secret`; review those resources and remove them by hand. A crash
  between the create and the stamp is not recovered either.
- End-of-discussion cleanup applies the same marker: it deletes only agents whose
  `dynamicOrigin` names this discussion, leaves agents marked for another one
  alone, and only **undeploys** — never deletes — an agent with no marker (one
  created before markers existed, or never created by `create_sub_agent`).
- An undeploy by either of them is a real undeploy, as over REST: the agent's
  `production` deployment records are marked undeployed, so neither the
  deployment sweep nor a restart brings it back, and in a cluster every node
  undeploys it.
- Retain flags set by the `retainAgent` tool persist across turns; `unretainAgent` removes them for good.
- `converse_with_agent` continues only a conversation owned by the same user the
  calling conversation belongs to (a conversation of another user, or one that
  records no owner, is refused). Every delegation — a new conversation or a
  continued one — requires that user to be allowed to use the target agent, the
  same rule as recruitment above; agents this conversation or its discussion
  created are exempt — "created" meaning tracked **and** carrying a
  `dynamicOrigin` that names this conversation or its discussion.
- `recruit_agent` and the facilitator's `RECRUIT` move refuse an agent the engine
  created: one on the discussion's `createdAgentIds`, or any agent whose
  configuration carries a `dynamicOrigin`, wherever it was created (an
  unreadable configuration counts as created). A recruit votes with full weight
  and counts toward quorum, and `create_sub_agent` writes the new agent's system
  prompt from the creating member — so creating and then recruiting would let one
  member add voters that say what it wants. Recruit agents deployed independently.

#### Model and credential inheritance

`createSubAgent` takes `provider` and `model` as optional arguments. What is not
given is inherited from the creating agent, in this order:

1. **Provider** — the parent's, when `inheritParentModel` is on or no
   `allowedModels` is configured.
2. **Model** — the parent's, but only if the effective provider is *still* the
   parent's. An anthropic parent creating an `ollama` sub-agent does not hand it
   a Claude model name.
3. **API key** — the parent's `${vault:...}` **reference**, only when
   `inheritParentModel` is on and the provider matches, because a vault reference
   names one provider's secret. With `inheritParentModel: false` the key is
   never inherited, not even for the parent's own provider. The provider and
   model still default to the parent's when no `allowedModels` is configured
   (items 1 and 2); with `allowedModels` set, nothing at all is inherited.

**Without `allowedModels`, the parent's model is the only model.** A sub-agent
with another provider or model is refused with a message naming
`dynamicAgents.allowedModels`; when the parent's configuration cannot be read,
only the defaults (which inherit no key) are accepted. Before, an absent
`allowedModels` meant "any model", so a steered model could put a sub-agent on
the provider's most expensive model on the parent's key. An explicit allow-list
works as before.

**Only a vault reference is inherited, never a plaintext key.** When the vault is
unconfigured, `vaultApiKey` falls back to storing the key in clear; copying such a
value into a second config would multiply that fallback's blast radius. A parent
whose key is plaintext therefore inherits nothing, and creation fails with the
ordinary "API key is required" error.

**The allow-lists are checked against the *effective* provider and model** — the
values after inheritance and defaults are applied, not the raw arguments. Omitting
`provider` does not skip `allowedProviders`. For `allowedModels`:

- **Provider named** (or inherited): an absent or empty entry for that provider
  means *no restriction for that provider*.
- **No provider named**: the model is about to be paired with the default
  provider, so that provider must itself appear in `allowedModels`. A config
  restricting `openai` to `gpt-6-luna` will not silently build an *anthropic*
  agent running `gpt-6-luna`.

#### Cost ceilings across delegations

A delegated turn — `converse_with_agent`, or `create_sub_agent`'s initial message
— runs in a conversation of its own, and its spend is held to the caller's
ceilings:

- **Passed down.** A share (`delegationBudgetShare`, default `0.8`) of what the caller has left under its effective ceiling
  (`maxCostPerConversationUsd`, tightened by a schedule's `maxCostPerFire` or by a
  delegation that reached the caller) — after its recorded spend, the allowances
  its other delegations still hold, and what the calling tool loop has
  spent in this run and not yet recorded — travels as the reserved context
  `delegationMaxCostUsd`; the callee's turn is held to it, or to its own ceiling
  when that is tighter. A caller with nothing left does not delegate at all.
- **Charged back.** After the turn, what the callee's conversation spent is added
  to the caller's current step as `audit:delegated_cost`, which every
  conversation total and ceiling counts — the tool loop stops at its next round
  once it is over. The tenant's monthly counter is not charged again: the
  callee's own turn already was.

A new callee conversation's start turn and its message turn share one allowance:
what the start turn spent is subtracted before the message turn is sent. A message
that is skipped on a continued conversation is not charged.

**Outstanding allowances.** Under a ceiling, each delegation's allowance is stored (`delegation_allowances`,
MongoDB collection or PostgreSQL table) when it is admitted, and the record is deleted once the caller's stored
conversation carries the whole charge (its steps note which delegation was charged how much,
`audit:delegation_charges`). Until then, what those steps do not carry counts against the caller's ceiling — for the
caller's next model rounds, for its later turns, and for whoever delegated to the caller:

- **Timed out, or paused for approval** (`AWAITING_HUMAN`). The caller is charged what the callee has recorded, and
  the rest of the allowance stays outstanding. Once the callee's turn has finished — late, or after a reviewer
  resumed it — only what it really spent counts, from the caller's next turn on. That amount stays with the
  record rather than in `audit:delegated_cost`, so the ceiling counts it but the conversation's reported cost does
  not. A delegated turn whose write was never confirmed (`outcome_unknown`, `store_failure`) is treated as a pause.
- **The caller's turn is not stored** (its write was refused, or its node died after the callee had answered). The
  charge is lost with the turn, and the record counts what the callee spent.
- **Nested.** What the callee's own delegations may still cost is counted into the callee's delegation. When the
  callee returns while one of them is open, the caller keeps holding that part; while that cannot be read, it holds
  the rest of the allowance.
- **Cut off by the tool's own timeout** (`defaultToolTimeoutMs` or a `toolTimeoutsMs` entry shorter than
  `delegationTimeoutSeconds`). Nothing is charged to the caller's step, which may already have been stored; the
  record accounts for the whole delegation.
- **A callee that never finishes** (its node died, its turn was discarded). The allowance stops counting after
  `eddi.delegation.allowance-ttl` (default one hour) from the time the caller stopped waiting; what the callee had
  stored by then is what counts. A callee that waits for an approval keeps its allowance for as long as it waits.

A start turn that pauses is reported as `PAUSED_FOR_APPROVAL` with the conversation id, and the message is not sent — also when the start used up the whole allowance. A start that fails without returning a conversation (its memory or descriptor could not be stored after the start turn ran) leaves the whole allowance outstanding until it expires, since its spend cannot be read; a start refused before it ran (agent not ready, processing restricted, quota, capacity, shutting down) releases it. A continued conversation whose message is refused before it runs is charged nothing.

If the allowance cannot be stored, the delegation is refused. So is a message to a continued conversation whose id
cannot be recorded with the allowance. A delegated turn the callee's user undid and replaced still counts for its
delegation. A conversation without a ceiling stores nothing. The
records hold conversation ids and amounts. Deleting a conversation, or erasing its user, deletes those of its own
delegations and settles those of delegations to it at what it spent; if that cannot be read, the conversation is kept
for a retry. When a deleted callee still has a delegation of its own open, that record is kept without the deleted
conversation's id until its cost is final, since the original caller counts it.

If the stored allowances cannot be read, a conversation under a ceiling makes no paid call: the task serves its
fallback answer (`llm:spend_refused:<taskId>` with `reason: delegation_accounting_unavailable`), a running tool loop
stops, and delegations are refused. A read that fails at once is tried a second time first; after that the store is
asked again after 5 seconds. Conversations without a ceiling are not affected.

**Known limits of the ceiling.**

- A call that is admitted below the ceiling completes, so a conversation can end above its ceiling by one call, and
  so can each callee above its allowance.
- A new callee conversation has its id only once its start turn ran. If the id cannot be recorded with the
  allowance (two attempts), it is sent no message. Only when its start turn paused for approval, or its spend could
  not be read, can what it spends later go uncounted after the allowance expires.
- A callee that is still running when its allowance expires can spend after that without it being counted. Keep
  `eddi.delegation.allowance-ttl` above the longest turn you expect.
- Delegations made by a conversation's start turn (`CONVERSATION_START`) are held for that turn only: the
  conversation has no id yet to store an allowance under. What such a callee spends after the caller stopped
  waiting is not counted.
- If a callee's own turn is not stored although it answered, what its finished delegations cost can count twice for
  the original caller, which errs toward stopping early.
- The charge-back of a continued conversation is the growth of its total between the ownership check and the turn's
  answer, so a turn another client ran on it in between is charged too, which errs toward stopping early.

The tenant's monthly budget meters every callee turn in any case.

#### Sub-agents outside a group discussion

`create_sub_agent` also works in a standalone conversation. There, its agents are
torn down — undeployed and permanently deleted — when the conversation that
created them **ends** (an explicit end, `CONVERSATION_END`) or is **deleted**,
unless the model retained them with `retain_agent`. Only an agent whose
`dynamicOrigin` names that conversation and no discussion, and is not marked
retained there (`retain: true` at creation, or `retain_agent` since; `unretain_agent`
clears it), is touched — and the
end finds such agents by that origin too, so one a turn created but never stored
is not missed — provided the end can read the conversation's snapshot, since only
the snapshot says which agents the model retained. When the snapshot cannot be
read (a store failure, or the conversation is already gone), the origin search
does not run, and an agent no stored turn names stays deployed after the end until
an administrator undeploys and deletes it (the log names the conversation). Nothing is torn down before the end has stored `ENDED`: an end that
fails first leaves the conversation open and its agents in place. An ended
conversation creates no further sub-agents, and neither does a conversation's opening
(`CONVERSATION_START`) turn, which runs before the conversation has an id an agent's
origin could name: the tool refuses there and works from the next turn. A user may
have at most `eddi.dynamic-agents.standalone.max-live-per-user` (default 20)
such agents deployed at once, across all their conversations; at the cap the
tool refuses with a message naming `teardown_agent`. A non-retained agent whose
conversation is stored as ended is not counted: the end tears such agents down,
so one still deployed is a leftover (created before this cleanup existed, or one
whose teardown failed), not one the user keeps. Retained agents count, and so does
an agent whose conversation is gone (permanently deleted) or cannot be read: the
cap fails closed.

The origin search reads every deployed agent, so a single end runs it only when it
can find something: when the conversation has recorded a sub-agent it created or
tore down, or when its agent can create one — an LLM task with
`enableBuiltInTools` whose `builtInToolsWhitelist` names `create_sub_agent` or is
omitted, or a configuration that cannot be read. A bulk end and the deployment
sweeps read the deployed agents once for all their conversations.

Retaining and tearing down are coordinated **cluster-wide**: the teardown holds
the agent's lease (`subagent.<agentId>`, in the same lease store that serialises
conversation turns) while it reads the retain flag, undeploys and deletes, and
`retain_agent` / `unretain_agent` take the same lease to write the flag. A retain
that cannot get it within a short wait is refused with "the agent is being torn
down or changed elsewhere, try again"; a teardown that cannot get it leaves that
agent for the next cleanup instead of deleting it unprotected. Teardown fails safe
in three more cases, keeping the agent: the cluster lease is degraded (NATS
unreachable, so the lease manager hands out an unfenced, node-local handle; retain
and unretain are then refused too, with "cluster coordination is unavailable, try
again"), the lease is lost before the undeploy or before
the delete, or the agent was retained or changed while it was undeployed (the flag
and version are read again right before the delete). An agent kept at that point is
intact but only briefly unavailable: teardown marks its deployment records undeployed
before it removes the agent from the runtime, in every environment it is deployed to,
and puts those records back when it keeps the agent, so the deployment sweep deploys
it again on its next pass. That recovery depends on putting the records back: a
record that cannot be restored (logged as an error naming the agent, version and
environment), or a process that stops between marking and restoring, leaves the
kept agent recorded undeployed, which the sweep does not redeploy and the per-user
cap does not count. Restore the deployment record or deploy the agent again by
hand. A record that cannot be read or marked stops the teardown before anything is
undeployed. Two windows remain, both accepted: the agent store offers no
version-checked permanent delete, so a delete that takes longer than the lease's
safety margin (two heartbeats between its local validity and its server-side
expiry) could overlap a retain on another node; and an ordinary save of the
sub-agent by someone allowed to edit it does not take the agent's lease, so a save
that commits after the teardown's last version check and before the delete is
deleted with the agent. With clustering off, a per-node
lock does the same job. The per-user cap, by contrast, stays
best-effort across nodes (see `eddi.dynamic-agents.standalone.max-live-per-user`
in the [configuration reference](configuration-reference.md)).

A teardown skipped at purge time (the lease could not be taken) leaves the agent deployed after its conversation is
gone, and the purge also deletes the memory snapshot the retention check reads. Such an agent keeps counting against its
owner's cap. When that owner's next `create_sub_agent` finds them at the cap, every such agent whose own retain flag
says it was not retained is torn down through the ordinary teardown (under its lease, re-reading the flag), and the cap
is counted again. An agent created before the retain flag existed has no flag, and its retention was recorded only in
the deleted conversation, so it is never torn down automatically: it counts until an administrator undeploys it and
deletes it permanently (from the Manager, or through the deployment and agent-store endpoints), or until the owner's
cap is raised.

A permanent delete can also succeed only in part, or not at all, or stop
half-way. On MongoDB it removes the agent's current version and then its
version history, with no transaction between the two, and the teardown then
deletes the agent's deployment records; any step can fail, and the process can
die between any two. So before it changes anything, every teardown that deletes
permanently — the automatic one, `teardown_agent(delete=true)` and a
discussion's ephemeral cleanup — records an **intent**: a durable
**pending-delete marker** holding the agent id, the deployment records it is
about to mark undeployed, and nothing else (no user or conversation id). If the
intent cannot be written, nothing is deleted that time:
`eddi_subagents_pending_delete_total{outcome="intent_failed"}` counts it, and
none of the three changes anything: each writes its intent before it touches a
deployment record, so the automatic teardown and the ephemeral cleanup keep the
agent deployed for a later cleanup, and `teardown_agent(delete=true)` answers
that nothing was changed and the agent stays deployed and tracked. Each deployment
record the automatic teardown marks undeployed is stamped with the intent's
write token, and only while it still says deployed: an undeploy decided after
the teardown read the record is left as it is.

All three hold the agent's guard (the `subagent.<agentId>` cluster lease that
`retain_agent`, `unretain_agent` and the sweep below take) from before they read
the agent until the delete is settled, and read its configuration — origin and
retain flag together — from the primary under it, so a retain stored a moment
ago on another node is seen even when a lagging replica does not show it yet.
An agent that cannot be read there is not touched that time. The ephemeral
cleanup writes its intent before it marks any deployment record undeployed, and
`teardown_agent` checks the guard again once its marker write is done and then
clears the write tokens an earlier teardown left on the agent's undeployed
records (one conditional write that changes no status), so even a sweep that
read its marker before the cancellation cannot deploy them again.

A discussion's ephemeral cleanup that cannot finish an agent — its guard held
elsewhere or the lease manager degraded (NATS unreachable), the lease lost
part-way, the agent unreadable, the intent not written, the undeploy failing, or
the delete failing with the configuration still there or its outcome unknown —
leaves it in the discussion's created list and logs a WARN naming it. Closing
the discussion leaves it at that (a closed discussion cannot be closed again),
and **deleting the group conversation refuses** (`409`, the document kept) for
as long as any such agent is left, so retrying the delete runs the cleanup again
until it goes through; an agent already deleted counts as cleaned up, so an
agent that stays unreadable can be released by deleting it by hand. The one
exception is a discussion whose group configuration no longer exists: its
lifecycle policy cannot be read, so the delete goes ahead and the created agents
are left as they are for an administrator. A lease lost part-way starts nothing
irreversible: lost before the undeploy, nothing changes; lost after it, the agent
stays undeployed and is not deleted, and the intent is withdrawn. Under
`agent-decides` the agent's own retain flag decides — written at once by
`retain_agent` and `unretain_agent` under the same guard — and the discussion's
retained list only for an agent created before the flag existed.

When the teardown finishes, it settles its intent: nothing left, and the marker
is dropped; the agent kept (its configuration survived a failed delete, or it
was retained or changed meanwhile), and its records go back and the intent is
withdrawn; the configuration gone but the history or the records left over (the
history delete is retried once on the spot), and the marker is rewritten to
name what is left. Once the current version is gone the agent cannot run, so the
teardown counts it as deleted, and `teardown_agent` answers that some stored
data is still being removed. If the teardown cannot settle its intent — the
process died, the store refused the update — the intent stays, and the sweep
treats it exactly like a delete whose outcome is unknown (below): nothing is
left for an administrator to find by hand.

Every node retries due markers every
`eddi.dynamic-agents.pending-delete.sweep-interval` (default 5m), at most
`max-per-sweep` per pass; an intent is first due ten minutes after it was
written, well past the teardown that wrote it. A node claims a marker for ten
minutes; the claim is not renewed, so a pass starts no new retry after five
minutes and leaves the rest of its batch to a later sweep. Each marker is
retried holding the agent's guard — the cluster lease that teardown, retain and
unretain take — and read again under it, so a sweep never runs beside a
teardown of the same agent on any node; when the guard is held elsewhere, the
marker is left for a later sweep (`outcome="deferred"`, no attempt counted).
Markers are removed only once every leftover is gone. Failed retries back off
(1, 2, 4 … minutes, at most 6 hours), and after `max-attempts` (default 10) the
marker stays, marked exhausted, with an ERROR naming the agent for an
administrator.

A retry never removes a current version. It reads from the primary whether the
agent id has one, removes only the version history and only while there is none
(on PostgreSQL in one statement), and reads again before it removes the
deployment records. A marker whose delete is confirmed and whose id has a
configuration again is left alone and dropped with a warning. No path writes a
permanently deleted agent id again today — an import or a new agent gets a fresh
id — so this guards against a future one. Only the history removal is one
statement with its check, and only on PostgreSQL: on MongoDB the history
removal, and on both databases the removal of the deployment records, follow
their check as a separate step, so a write of the id from another node in
between is not excluded.

An intent the teardown did not settle — and a delete that failed while the read
from the primary that would tell whether the current version is gone failed as
well — is resolved by the sweep from the primary. Until then the agent stays
undeployed (its records could name a configuration that no longer exists) and
does not count against its user's
`eddi.dynamic-agents.standalone.max-live-per-user` cap; `teardown_agent` keeps
it tracked like a failed delete and answers that the delete could not be
confirmed. If the configuration is gone, the sweep finishes the cleanup as
above. If it is still there, the delete never removed it, and the sweep puts
back each deployment record the automatic teardown had marked undeployed — so
the agent is served again and its conversation's cleanup can find it — and
drops the marker (`outcome="survived"`). A record is put back only while it
still says undeployed and still carries the intent's write token, in one
conditional write: any deploy or undeploy of that record since — by an
operator, the REST API or `teardown_agent` — removed the token, and that newer
decision stands. Each record leaves the marker as soon as it is handled, so a
retry after a partial failure never writes it a second time. Only the automatic
teardown names records to put back: `teardown_agent` and the ephemeral cleanup
undeployed on purpose, so an agent of theirs that survives stays undeployed, and
their intent (or, for an undeploy without delete, `teardown_agent` itself)
cancels whatever an earlier failed teardown of the same agent had left to put
back. `teardown_agent` does that before it undeploys anything: with
`delete=true` the intent replaces the earlier list in the same write, and an
undeploy without delete first empties the list. If that write fails, it answers
with an error that nothing was changed, so no earlier restore can deploy again
an agent it undeployed. The cancellation stands even when the undeploy then
fails: the explicit decision is the newer one. Outcomes are counted on
`eddi_subagents_pending_delete_total` (see [Metrics](metrics.md)).

**A surviving configuration is not retried by the sweep.** When the sweep finds
an intent's configuration still there, it only puts back what the automatic
teardown named and drops the marker; it never retries a delete. Whoever tracks
the agent does: a discussion's ephemeral cleanup and `teardown_agent` keep a
survivor in their created list (the cleanup withdraws its intent itself when the
delete fails with the configuration intact), and a group conversation cannot be
deleted while one is left. A survivor of a discussion deleted without its group
configuration (above) has no such owner left: remove its configuration by hand.

**Exhausted markers.** A marker that ends exhausted is never retried again. The
ERROR log names the agent (`Gave up … sub-agent '<agentId>'`) and the marker's
id, which is the agent id, in `subagentpendingdeletes` (MongoDB) or
`subagent_pending_deletes` (PostgreSQL). The counter
`eddi_subagents_pending_delete_total{outcome="exhausted"}` deliberately carries
no agent label, so alert on it and take the agent from the log or from the
store's exhausted markers. If the agent's configuration exists, it survived its
delete: redeploy it only if it should serve (`teardown_agent` and the ephemeral
cleanup undeploy on purpose). Otherwise remove its version history
and deployment records by hand. Either way, delete the marker afterwards.

**Rolling upgrades on PostgreSQL.** The write token lives in the
`deployments.write_token` column, which this release adds. A node still running
an earlier build writes deployment records without clearing that column, so an
undeploy it performs does not cancel the restore of a record a teardown on an
upgraded node stamped, and a later sweep can deploy that record again. Finish
the upgrade of every node before you rely on this. MongoDB is unaffected, since
every ordinary write replaces the whole record and drops the token.

### Tenant Quota Enforcement

If tenant quotas are enabled, `QuotaExceededException` is propagated regardless of the group's `onAgentFailure` policy — quota violations always abort the discussion to prevent runaway resource consumption.

### Team budget: how the cap is applied

A group's `teamBudget` (`monthlyBudgetUsd`, `onExhausted`, `oversight.teams`) caps a standing team's spend.
Absent means no team cap: the group is neither metered nor gated. Changing it needs eddi-admin unless
`eddi.groups.team-budget.admin-only-edits` is false.

- **Window.** The UTC calendar month. The cap is the base plus this month's adjustment; next month starts at the base again.
- **Who pays.** The ROOT discussion's group: ad-hoc discussions, cadence runs, follow-ups and continuations included. A nested
  child charges its parent, is closed once its answer is read, and cannot be continued or followed up itself (409). Only priced
  spend counts (an unpriced model is $0). Metering never fails a discussion.
- **At the cap.** A new discussion, follow-up or continuation is refused (409, naming the team, what it spent, its budget, the
  month and when it resets). A cadence fire is skipped, not failed. A cross-team handoff INTO the team is refused with the same
  text. A budget that cannot be read refuses (reason `unavailable`, fail closed). A running discussion is not cut by the gate: it
  stops at its team ceiling with the transcript entry "Team budget reached (YYYY-MM)" and the `onExhausted` policy (default: the
  group's `protocol.onCostExceeded`, else SYNTHESIZE_NOW). A resume after a pause is not gated.
- **Tenant budget.** It applies as well; `limitedBy` (TEAM or TENANT) says which binds first. With tenant quotas disabled the
  tenant counter is 0.
- **Metrics.** `eddi_team_budget_metering_total`, `eddi_team_budget_refusals_total` (by surface and reason),
  `eddi_team_budget_adjustments_total`.

## Protocol Configuration

```json
{
  "protocol": {
    "agentTimeoutSeconds": 180,
    "onAgentFailure": "SKIP",
    "maxRetries": 2,
    "onMemberUnavailable": "SKIP",
    "maxTurns": 50,
    "maxCostPerDiscussion": 5.00,
    "onCostExceeded": "SYNTHESIZE_NOW"
  }
}
```

| Setting | Options | Default |
|---|---|---|
| `agentTimeoutSeconds` | Any positive integer | 180 |
| `onAgentFailure` | `SKIP`, `RETRY`, `ABORT` | `SKIP` |
| `maxRetries` | 0+ | 2 |
| `onMemberUnavailable` | `SKIP`, `FAIL` | `SKIP` |
| `maxTurns` | A positive integer up to 1000 (0 → default; negative or above 1000 is refused on save). A phase's `repeats` is capped at 1000 too | 50 |
| `maxCostPerDiscussion` | Dollars, or `null` for unlimited | `null` |
| `onCostExceeded` | `SYNTHESIZE_NOW`, `ABORT` | `SYNTHESIZE_NOW` |

**The two ceilings are different instruments.** `maxTurns` bounds *how many
member turns* a discussion may spend — it is the structural stop that keeps a
recruiting, extending, re-planning discussion finite. `maxCostPerDiscussion`
bounds *dollars*, which is what actually differs between a cheap 40-turn round
table and an expensive 8-turn one with large contexts. Hitting the cost ceiling
under `SYNTHESIZE_NOW` skips the remaining discussion phases and jumps straight
to synthesis, so the caller still gets an answer for what was already spent;
`ABORT` fails the discussion instead. The skipped phases' `requiresApproval`
gates are skipped with them — and so is that of the phase in which the ceiling
tripped — but a synthesis phase that runs keeps its own: its answer is paused for
approval as usual. Every LLM call in the discussion is
attributed, including the facilitator's, the convergence judge's, and the
summarizer's.

> The defaults above apply when the `protocol` block is **omitted entirely**, not only when an individual setting is. Nothing backfills a stored config, so a group saved without a `protocol` block runs on exactly these values.

> **Timeout guidance**: 180s covers thinking models (e.g. `claude-sonnet-5`) and synthesis phases comfortably. For tool-calling agents with multiple tool loops, consider `300`–`600`. The timeout is per agent turn, not per phase.

**`RETRY` after a timeout** first asks the timed-out turn to stop (its member
conversation is cancelled) and waits up to 5 seconds for it to end; only then is the
turn asked again. The cancel is cooperative: it takes effect at the turn's next task
boundary, and a model call that is already running is not interrupted. So a retry after
a timeout happens only when the first attempt stops within that wait; otherwise the turn
is recorded `TIMED_OUT` and not retried — a second request would queue behind the first
in the same member conversation and be billed twice. A timed-out turn may still finish
later: its reply then lands in the member's private conversation history, where the
member's next turn sees it as earlier context (it is not a transcript entry). A parallel
phase's one deadline covers that wait for every retry it allows, and a cancel during the
wait ends it at once.

### Turn outcomes

Every member turn ends with an `outcome`, stored on its transcript entry and checked by
everything that reads the transcript — a peer's prompt, the vote tally, stances, the
convergence judge, the synthesized answer:

| `outcome` | Meaning | Content |
|---|---|---|
| `ANSWERED` | The member answered (an abstention is an answer without content) | the answer |
| `SKIPPED` | The turn did not run by design: agent not deployed or unavailable, a HUMAN member in an automated sub-round, a member pause the group cannot honour, the turn or depth limit, a cancel (`errorReason` "Cancelled"), a sub-group that was cancelled | none |
| `FAILED` | The turn ran and failed: the member's provider or pipeline failed (its conversation ended in `ERROR` without output), an exception, a sub-group that failed or ended without an answer | none |
| `TIMED_OUT` | The turn exceeded `agentTimeoutSeconds` | none |

A turn that is not `ANSWERED` never carries content, so it cannot be quoted as a
position, counted as a vote or taken as the answer. A `FAILED` turn counts against
`onAgentFailure` like any failure: `RETRY` asks again, `ABORT` fails the discussion.
In a `PARALLEL` phase, `ABORT` does not fail the discussion: the failed turn is recorded
as `FAILED`, and the phase continues with its other speakers. A quota refusal still
fails the discussion there.
Its `errorReason` is a short fixed text (for example *"Agent failed to produce an
answer (its conversation ended in ERROR)"*); provider, driver and exception text goes
to the server log only. Entries stored by an older version carry no `outcome` and
read as `ANSWERED` (or `SKIPPED`/`FAILED` for `SKIPPED`/`ERROR` entries) — except an
entry holding the old failure placeholder text, which reads as `FAILED` without
content; a stored `synthesizedAnswer` holding that text reads as no answer.

### Discussion outcomes

`COMPLETED` alone does not mean the group answered. When a round ends, the
discussion records `outcome` and `outcomeReason` (REST, MCP, and the `group_complete`
event). Both describe the **latest round**: a continued discussion reports how its last
round ended, not the discussion as a whole.

| `outcome` | State | When |
|---|---|---|
| `ANSWERED` | `COMPLETED` | A synthesized answer, or a decision record of a deciding type (a vote with a winner, a verdict, an agreement); for a style without a synthesis phase, at least one member's answered contribution. `outcomeReason` is `null`, or `TURN_LIMIT_REACHED` / `COST_CEILING_REACHED` when the round was cut short on its way to the answer. A decision record of type `NONE` (dissents only, no quorum, a tie, an unreadable verdict) is not an answer |
| `NO_ANSWER` | `COMPLETED` | `SYNTHESIS_FAILED` (the synthesizer's turn did not answer, also when every member was skipped), `TURN_LIMIT_REACHED` (the turn limit, or a nested group's inherited budget, cut the round — also when it skipped every member), `COST_CEILING_REACHED`, `SYNTHESIS_NOT_RUN`, `NO_DECISION` (a vote or verdict ended without a decision — a tie, no quorum — in a style with no synthesis phase), `NO_MEMBER_ANSWERED` (every member turn was skipped: agents not deployed or unknown). A cut-short round keeps what cut it: `COST_CEILING_REACHED` is not reported as `TURN_LIMIT_REACHED` |
| `NO_ANSWER` | `REJECTED` | `REJECTED_BY_HUMAN` (a person rejected the result at an approval gate), `APPROVAL_TIMED_OUT` (the gate timed out and `AUTO_REJECT` rejected it) |
| `FAILED` | `FAILED`, or `COMPLETED` | `NO_MEMBER_ANSWERED` — member turns failed or timed out and nobody answered (a provider outage); `DISCUSSION_ERROR` — the run failed with an error; `NO_PROGRESS` — a TASK approval cycle made no progress. The state is `FAILED` only when no round of the discussion ever answered; a later round (`continue`) that fails leaves it `COMPLETED`, so it can be continued once the provider is back, and its created and retained agents are kept |

`outcome` is `null` while a round runs or is paused, after a cancel, and on
discussions stored by an older version. A run that reaches its end returns its document
whatever the outcome — `POST …/conversations` answers `201`, `continue` `200`, even
when `outcome` is `FAILED`; an error that stops a run (an `ABORT` policy, an engine
failure) answers `5xx` as before.

### The turn limit keeps the synthesis turn

`maxTurns` counts every member turn. One turn per remaining `SYNTHESIS` phase is
reserved: the phases before it stop one turn earlier, so a 10-member `ROUND_TABLE`
with `maxRounds: 5` (50 turns, the default limit) still ends with its synthesis. A
parallel batch is counted before it runs, so nested GROUP members in it share what
really remains. When the limit cuts a discussion short, a `System` `SKIPPED` entry says
so in the transcript (*"Turn limit (protocol.maxTurns) reached — …"*) and
`outcomeReason` is `TURN_LIMIT_REACHED`.

### Cancel

A cancel is checked before every member or engine turn — phase speakers, the
convergence judge, the facilitator, dissent and vote tie-break turns, task-force
planning, verification and bids — and before every phase repeat.
`POST …/cancel` (and the MCP `cancel_group_discussion`) sends `CANCEL_GRACEFUL`: the
turn already running finishes, nothing new starts, and the discussion becomes
`CANCELLED` once that turn returns. A discussion deleted while it runs is stopped with
`CANCEL_IMMEDIATE`: the running turns are released at once (each closed with a
`SKIPPED` "Cancelled" entry and `speaker_complete`), their member conversations are
cancelled, and no fresh member conversation is started for a deleted discussion. A
nested sub-group receives the cancel of its parent.

The cancel response tells the truth: **`202 Accepted`** with the conversation (still
`IN_PROGRESS` or `SYNTHESIZING`) while the running discussion is stopping — watch for
the `cancelled` event or poll; **`200`** with the conversation once it is no longer
running — read `state`: `CANCELLED`, or `COMPLETED`/`FAILED` if it finished before the
cancel landed. The MCP tool answers `{"status":"CANCELLING"}` while it stops — also when the
state cannot be read, since an accepted cancel does not prove the run has stopped — otherwise
the state it ended in (`CANCELLED`, `COMPLETED`, `FAILED`, …).

## REST API

| Method | Path | Description |
|---|---|---|
| `POST` | `/groupstore/groups` | Create group config |
| `GET` | `/groupstore/groups/descriptors` | List group configs (`filter`, `index`, `limit`) |
| `GET` | `/groupstore/groups/{id}?version=` | Read group config (`version` is required) |
| `PUT` | `/groupstore/groups/{id}?version=` | Update group config (`version` is required) |
| `POST` | `/groupstore/groups/{id}?version=` | Duplicate a group config (new id) |
| `DELETE` | `/groupstore/groups/{id}?version=` | Delete group config (`version` is required; `&permanent=true` also deletes the standing-team workspace) |
| `GET` | `/groupstore/groups/styles` | List discussion styles |
| `POST` | `/groups/{groupId}/conversations` | Start discussion |
| `GET` | `/groups/{groupId}/conversations/{id}` | Read transcript |
| `GET` | `/groups/{groupId}/conversations` | List conversations (`index`, `limit`). A non-admin sees their own; `mine=true` restricts an admin to their own as well (since 6.7.0). Each member's private conversation records the discussion as `groupConversationId` on its conversation descriptor, and `GET /conversationstore/conversations?excludeGroupMembers=true` leaves those out |
| `DELETE` | `/groups/{groupId}/conversations/{id}` | Delete (artifacts + ephemeral agents; members **ended**) |
| `GET` | `/groupstore/groups/jsonSchema` | JSON schema for the group config |
| `POST` | `/groups/{groupId}/conversations/stream` | Start discussion, stream events over SSE |
| `POST` | `/groups/{groupId}/conversations/{id}/followup` | Ask one member a follow-up. Like a continuation it needs the transcript's owner (or an admin) **and** current USE on the group: owning the transcript does not keep a member runnable after the group was unshared (`403`; the MCP `followup_with_member` refuses the same way). A follow-up is a paid member turn: it is refused (`409`) once the discussion has spent its `maxCostPerDiscussion`, its cost is added to the discussion's total, and sub-agents it creates are cleaned up with the discussion |
| `POST` | `/groups/{groupId}/conversations/{id}/continue` | Continue with a new question (same transcript) |
| `POST` | `/groups/{groupId}/conversations/{id}/continue/stream` | Continue, streaming |
| `POST` | `/groups/{groupId}/conversations/{id}/close` | Close the conversation to further rounds |
| `POST` | `/groups/{groupId}/conversations/{id}/cancel` | Cancel a running or paused discussion: `202` while a running discussion is stopping, `200` once it is no longer running — read `state` (see [Cancel](#cancel)). A caller who is only an `eddi-approver` may cancel only a paused one and gets the resulting state, not the transcript — see [HITL](hitl.md#who-may-decide) |
| `POST` | `/groups/{groupId}/conversations/{id}/approve` | Approve/reject a HITL pause. Returns as soon as the decision is recorded — the resumed run continues asynchronously, so the response typically shows `IN_PROGRESS`; poll the conversation or use `/approve/stream` |
| `POST` | `/groups/{groupId}/conversations/{id}/approve/stream` | Approve and stream the resumed run |
| `POST` | `/groups/{groupId}/conversations/{id}/human-input` | Submit a HUMAN member's turn (I6). Asynchronous like `/approve`: the discussion resumes in the background (`IN_PROGRESS`). The owner or an admin gets the conversation back; any other submitter only `{groupConversationId, accepted, state}` (the MCP `submit_group_human_input` likewise). The resumed discussion does not carry a non-owner submitter's identity |
| `GET` | `/groups/{groupId}/conversations/{id}/approval-status` | Pause coordinates (`detail=full` for approvers) |
| `GET` | `/groups/{groupId}/conversations/pending-approvals` | This group's discussions awaiting a decision |
| `GET` | `/groups/pending-approvals` | Every group discussion awaiting a decision, across all groups |
| `GET` | `/groupstore/templates` | List preset templates (I10) |
| `GET` | `/groupstore/templates/{templateId}` | Read one template |
| `POST` | `/groupstore/templates/{templateId}/instantiate` | Create a group from a template |
| `GET` | `/groupstore/groups/{id}/workspace` | Read the standing-team workspace (I13) |
| `GET` | `/groupstore/groups/{id}/workspace/backlog` | Read the team backlog |
| `POST` | `/groupstore/groups/{id}/workspace/backlog` | File a backlog task |
| `POST` | `/groupstore/groups/{id}/workspace/cadences` | Add a cron cadence (409 if the workspace keeps changing under three revision-checked attempts; the schedule it created is deleted again) |
| `DELETE` | `/groupstore/groups/{id}/workspace/cadences/{cadenceId}` | Remove a cadence, then its schedule (409 as above; cadence and schedule then both stay) |

The bet-review endpoints (`/workspace/backlog/due-reviews`, `/workspace/backlog/{taskId}/bet/review`), team outcomes (`/groupstore/groups/{groupId}/outcomes`) and lessons (`/groupstore/groups/{groupId}/lessons`) are listed in [Team Learning Loop](team-learning-loop.md); team budgets in [Team Budgets](team-budgets.md).

## SSE Events

`POST /groups/{groupId}/conversations/stream` (and the `continue`/`approve`
streaming variants) emit these events. A client that only cares about the
answer can watch `group_complete`; a UI rendering the discussion live wants the
speaker and phase pairs.

| Event | Fires when |
|---|---|
| `group_start` | The discussion begins (carries group id and question) |
| `phase_start` / `phase_complete` | A phase opens / closes |
| `round_start` | A continuation round (round 2+) of the whole discussion begins — see `POST .../continue`. Phase repeats fire `phase_start` instead |
| `speaker_start` / `speaker_complete` | A member's turn opens / closes. `complete` carries the content, or — when the turn did not answer — no content and an `outcome` of `TIMEOUT` (turn outcome `TIMED_OUT`), `SKIPPED` or `ERROR` (turn outcome `FAILED`), on sequential, peer-targeted and parallel phases alike. Every started turn is closed, including a parallel member released by the batch deadline |
| `token` | Declared but never emitted today: member turns are not streamed, so a client sees a member's answer whole in `speaker_complete`. Do not build on it |
| `synthesis_start` / `synthesis_complete` | The synthesis phase opens / closes |
| `convergence_checked` / `convergence_reached` | A convergence judge ran / declared the phase converged (I2) |
| `decision_reached` | A `DecisionRecord` was set — vote tally, debate verdict, or negotiation agreement (I14/I11) |
| `task_plan_created` / `task_verified` | TASK_FORCE planned its backlog / verified a task |
| `retro_recorded` | A RETRO phase finished, with the number of lessons stored (I8) |
| `artifact_updated` | A shared artifact was created or revised (I17) |
| `team_handoff` | A handoff attempt to another team, from a member's `handoff_to_team` call or an `onDecision` rule: `{handoffId, targetAlias, targetGroupId, outcome, mode, trigger, subject}`. Refusals that reach the filing service are announced too (`outcome` is e.g. `NOT_ACCEPTED`); a call rejected earlier by the tool itself (unknown alias, per-turn limit exceeded) emits no event. Never carries the description. See [Cross-Team Handoff](team-handoff.md) |
| `member_tool_call` | A member's tool loop is about to run a tool: `{agentId, displayName, tool}`. Name only, never arguments (the same rule as the 1:1 `tool_call`). A best-effort liveness signal while the member's non-streamed turn is running; the engine skips it for a speaker the orchestrator has cancelled, but cancellation or a timeout can race with the notification, so it may trail `speaker_complete` of a turn already closed |
| `cost_updated` | A cost attribution landed in the discussion ledger: `{attributionKey, displayName, attributedCost, totalCost}`. `attributedCost` is that key's cumulative cost, so a consumer overwrites per key rather than adding. Also fires for system spend (`system:...` keys that name no member) |
| `stance_updated` | A member's one-line stance was recomputed at a phase boundary: `{agentId, displayName, stance, llmGenerated, coveredContributions}`. Fires only when the text changed |
| `human_input_requested` | A HUMAN member's turn is pending (I6) |
| `awaiting_approval` / `hitl_resume` | A HITL pause was committed / released |
| `member_pause_skipped` | A member turn was skipped rather than paused |
| `cancelled` | The discussion was cancelled |
| `group_complete` | Terminal — carries the final `state`, `outcome` and `outcomeReason` (see [Discussion outcomes](#discussion-outcomes)); `state` is `FAILED` with `outcome` `FAILED` when no member answered. The REST stream leaves `synthesizedAnswer` out: read it from the conversation |
| `group_error` | Terminal failure, with a curated (never raw) message |

These events belong to the stream of the request that started or continued the
discussion. To learn about a discussion without holding that stream open — it
started, it ended, it waits for a human member (`yourTurn: true` for the person
it waits for), or it paused at an approval gate — the owner and the `HUMAN`
members can hold the per-user stream [`GET /me/events`](user-events.md) instead:
`team.started`, `team.waiting_for_human`, `team.ended` and `approval.pending`,
with ids only.

## MCP Tools

Group-related tools live in two classes: the group tools below, plus six
group-scoped tools provided by the HITL tool set (marked) — three that act on a
pause and three that find one. Both are exposed on the same MCP server; the
split is internal.

| Tool | Description |
|---|---|
| `describe_discussion_styles` | Rich descriptions of all styles |
| `list_groups` | List group configs |
| `read_group` | Read group config |
| `create_group` | Create group (name, members, style, roles, types) |
| `update_group` | Update group config JSON |
| `delete_group` | Delete group config |
| `discuss_with_group` | Start discussion, return transcript |
| `read_group_conversation` | Read conversation transcript |
| `list_group_conversations`  | List past discussions for a group, with state and timestamps                                                                         |
| `start_group_discussion`    | Start a discussion asynchronously (returns immediately). Poll with `read_group_conversation`                                         |
| `delete_group_conversation` | Delete a group conversation. Artifacts and ephemeral agents are deleted; member conversations are **ended**, not deleted |
| `followup_with_member` | Ask a single member a follow-up on a finished discussion |
| `continue_group_discussion` | Continue a discussion with a new question |
| `close_group_conversation` | Close a conversation to further rounds |
| `list_group_pending_approvals` | List one group's discussions awaiting a decision — HITL tool set |
| `list_all_group_pending_approvals` | The cross-group approval inbox — HITL tool set |
| `get_group_approval_status` | Pause coordinates for one discussion — HITL tool set |
| `submit_group_human_input` | Submit a HUMAN member's turn (I6) — HITL tool set |
| `approve_group_phase` | Approve or reject a HITL pause — HITL tool set |
| `cancel_group_discussion` | Cancel a running discussion — HITL tool set. `{"status":"CANCELLING"}` while a running discussion finishes its current turn, otherwise the state it ended in |
| `add_team_task` | File a task on a standing team's backlog (I13) |
| `list_team_backlog` | Read a standing team's backlog |
| `list_group_templates` | List the preset group templates (I10) |
| `create_group_from_template` | Create a group from a template + role assignments |

`discuss_with_group`, `start_group_discussion`, `followup_with_member` and
`continue_group_discussion` hold their arguments to the REST request ceilings: a
question is required and at most 50,000 characters, and `userId` and
`targetAgentId` at most 256. A refusal is
`{"error": "…", "errorCode": "BAD_REQUEST"}`, returned before anything is read
or run.

## Slack Integration

Group discussions integrate natively with Slack. See [slack-integration.md](slack-integration.md) for full setup instructions.

### UX Pattern: Header + Thread

All discussion styles use the same rendering pattern in Slack:

1. **Start Banner** — posted in the user's thread with style name, agent count, and question
2. **Agent Headers** — each agent's first contribution is a channel-level message with a short preview
3. **Full Content** — the complete response is posted as a thread reply under the agent's header
4. **Peer Feedback** — feedback threads under the target agent's header message
5. **Revisions** — revised contributions thread under the agent's own header
6. **Synthesis** — moderator's synthesis gets its own channel-level header + thread

### Discussion Styles in Slack

| Style | Phase Flow in Slack |
|-------|-------------------|
| **ROUND_TABLE** | Each agent posts → Moderator synthesizes |
| **PEER_REVIEW** | Agents post → Critiques thread under targets → Revisions thread under own → Synthesis |
| **DEVIL_ADVOCATE** | Agent posts → Challenger threads challenges → Agent threads defense → Synthesis |
| **DEBATE** | PRO agent posts → CON agent posts → Rebuttals thread under opponents → Judge synthesizes |
| **DELPHI** | Round 1 agents post → Round 2 agents post (convergence) → Synthesis |
| **TASK_FORCE** | Moderator posts plan → Agents post task results → Verifiers thread under targets → Synthesis |

### Trigger Keywords

Configure trigger keywords in `ChannelIntegrationConfiguration` to route to specific groups:

```
@EDDI panel: Should we adopt microservices?     → GROUP target "panel"
@EDDI debate: REST vs GraphQL                   → GROUP target "debate"
@EDDI peer: Review this architecture             → GROUP target "peer"
```

### Follow-up Conversations

After a discussion, users can reply in any agent's thread to ask follow-up questions. The system injects the agent's discussion context (contribution + peer feedback received) into the prompt for a contextual response.

## Signed contributions

An agent with `security.signInterAgentMessages` signs every transcript entry it
writes, once an admin has generated its signing key
([architecture → Cryptographic Agent Identity](architecture.md#cryptographic-agent-identity)).
A member with `security.requirePeerVerification` checks those signatures before
each of its turns:

```json
"security": {
  "signInterAgentMessages": true,
  "requirePeerVerification": true
}
```

- The signature covers the entry's content, type, speaker id and display
  name, target, error reason, round, phase index and name, and key version,
  the group conversation it belongs to, and its own nonce and signing time. An
  entry with any of those changed in the store (edited or retyped), copied into
  another discussion, moved to another phase, or repeated does not verify. The
  entry's stored `timestamp` is not covered: changing it is not detected, and
  the changed value is what `groupTranscript` carries.
- Round placement is checked in two ways: an entry of the current round must
  sit after the round's start, and an earlier round's entry before it, and
  signed rounds may never go backwards along the transcript. Within the earlier
  rounds nothing more is checked, so a store writer can move a signed round-1
  entry past the round-2 question (but not past a signed round-2 entry) and it
  still verifies. Moving an entry between repeats of one phase within a round
  is not detected either.
- **Withheld for a member that verifies.** Every entry another agent wrote
  that does not verify, or that carries no signature or names a key its
  speaker does not declare, reaches a member with `requirePeerVerification`
  as `[withheld: this message could not be verified, because ...]` in its
  phase prompt and its `groupTranscript` context, named by the speaker's agent
  id and with no phase name, since the stored display name and phase name are
  unverified text too; the engine's other prompts for it read the transcript
  the same way (next item). It is not a blanket fail-closed: a member without
  the setting (the default) is shown the stored transcript with nothing
  checked and nothing logged, entries no agent wrote are shown to a verifying
  member too, unauthenticated (labelled, below), and the texts that still
  reach it without a signature of their own are listed under
  [Not yet supported](#not-yet-supported). So every agent
  that writes to the
  discussion should sign: each member, and the moderator or synthesizer too
  when it is not a member, or its synthesis is withheld from verifying
  members.
- **Every prompt, not only phase turns.** The prompts the engine writes for a
  role turn read the transcript the same way, as the agent taking the turn may
  see it: the convergence judge (the moderator; the `SERVICE` judge is no agent
  and reads the round as the engine's own records count it, below), a
  dissenter, the facilitator's briefing, a
  follow-up's `groupTranscript`, and a nested group's question, which is
  filtered when any agent of the nested group verifies (a member, its
  moderator or its facilitator, or one of a group nested in it), since that
  prompt becomes the question each of them works from; a nested group that
  cannot be read counts as verifying. A
  dissenter that verifies is not asked to react to a synthesis that does not
  verify for it.
- **Task forces.** The task records are agent text too: a verifying executor,
  verifier or bidder is shown a task's result only when a verified entry of
  the assignee holds exactly that text (an unsigned result, or one edited in
  the store, reads `[withheld: this text could not be verified]`). Its own
  results are checked the same way when it signs; one that does not sign is
  shown its own results as its entries hold them. A result an approver edited when approving it is the
  reviewer's text, not the agent's, and is shown, as a reviewer's synthesis
  edit is. A task's subject and description are withheld when they come
  from a plan that does not verify, or from another member's task tool while
  that member does not sign verifiably (it has no key, signing is off, or its
  key is revoked or outside its window). The engine records a tool-filed task
  under the member whose turn filed it, so a signing member's task is shown
  as its text and done by a verifying assignee. A standing team's backlog task
  another team's agent handed off (a `handoff_to_team` call with `AUTO`
  intake) is that agent's text the same way: the cadence keeps the agent as
  the run's task's creator, so it is shown, and done, only while that agent
  signs verifiably. A team with such a member therefore never runs one it
  could not verify: an `AUTO` handoff from an agent that does not sign
  verifiably goes to the intake inbox for a person to accept, and a backlog
  task whose agent stops signing waits on the backlog, not pulled, so no
  member fails it, is charged for it or is quoted it. Such a task stays
  `PENDING`; a cadence fire that it leaves with nothing to run records why
  in the schedule's fire history, naming the agents. To free it, give the
  agent a signing key again (or turn its signing back on), or delete the
  task and file it again. Configured tasks and
  the user's own are shown, and so is a handoff a person accepted from the
  intake inbox. A store edit to a task's subject or description is not
  detected, here or for configured tasks. A verification note is withheld
  when it comes from a verifier entry that does not verify. A verifying member
  whose own task's text does not verify is not asked to do it: the task fails
  with "Its task text could not be verified". That uses no turn and is no
  failure of the member, so under `onAgentFailure: ABORT` the discussion goes
  on. A verifying verifier judges only
  the tasks whose text and result it may see: the others stay `COMPLETED`,
  unverified, with a note giving their count, and with none left it gets no
  turn, so a verdict that cannot be parsed never auto-verifies work it was not
  shown. A bidder is announced, and can win, only the tasks whose text it may
  see, and `listGroupTasks` lists each subject as the calling member may see it.
- **The engine's own records.** Once any member, the moderator or the
  facilitator (an enabled one: a facilitator that is switched off reads
  nothing and counts for nothing) requires verification, what the engine
  records for everyone
  counts only entries that verify for all of them: the `SERVICE` convergence
  judge's input, the negotiation table (proposals and concessions), the vote (its options and ballots: a synthesis
  that does not verify offers no options, so the vote does not run, and an
  unsigned ballot is not counted, also when a `HUMAN_DECIDES` tie is resumed
  by the person or, on timeout, by the moderator), an arbitration verdict, the lessons a
  retrospective stores in team memory, and the feedback a standing team's
  cadence carries into a backlog task's description, which the next run shows
  as configured task text. A facilitator's `CALL_VOTE` options are its own
  text, so in such a group the move is refused unless the facilitator signs
  verifiably.
- **User memories.** A group- or global-visible user memory whose value
  another agent wrote carries no signature, so an agent that requires
  verification neither loads it as a `{properties.key}` at conversation start
  nor gets it from the memory tool's recall or search, in any conversation.
  What counts is who last wrote the value, since a global entry keeps its
  creator as owner when another agent writes it; the store leaves these
  entries out before the recall limit, so its own memories, the ones the user
  or an admin wrote and the team's lessons are all shown. A `longTerm`
  property it sets for a global key is written as any agent's is, replacing
  such a value, and makes it the value's writer, so it is shown the value
  again (see [User Memory](user-memory.md)). (The flag is read from the
  deployed agent version.)
- **Entries the engine writes for an agent are signed for it.** A follow-up
  answer, the readable summary of a task-force verification, the
  facilitator's notes (an escalation dropped for an approval gate or a
  tie-break included) and a recruitment note are signed with the agent's key
  when it signs, so a verifying member sees them, and are named by the agent:
  each carries the agent's own text, which recorded as the engine's would pass
  for engine text. A task-failure note is the engine's own and is
  recorded as such, with the member as its target.
- A record with no content (a skipped turn, an error, a pass) is written by
  the engine unsigned, so nothing vouches for its text either. A verifying
  member's `groupTranscript` keeps it in place with its speaker id, type,
  phase index and target, named like a withheld entry, but without its
  reason, display name or phase name. Its own such records are no exception.
- A member that signs has its own entries checked like a peer's, since every
  honest one is signed: an answer planted under its id, or its own answer
  edited in the store, is withheld rather than quoted back to it as the answer
  it revises or defends. So is its own entry that went out unsigned (a signing
  failure, or an answer from before signing was switched on), as it already is
  for every verifying peer. A verifying member that does not sign has nothing
  to check its own entries against: it is shown them as stored, unchecked.
  They are still unsigned for the engine's records, so once anyone verifies,
  its proposals, ballots and (as moderator) synthesis do not count there: a
  verifying moderator that does not sign leaves a vote on its synthesis without
  options.
  An agent that verifies should sign too.
- A revoked key vouches for nothing, whenever an entry claims to have been
  signed. A key's `validFromMs`/`validUntilMs` window is checked against the
  time the signer wrote into the entry, so it limits honest use but does not
  stop a leaked key: revoke that one. Revocation applies to every prompt built
  after it. An entry a member was already shown while the key was valid stays
  in that member's own conversation history, which its model is shown again on
  later turns until the history window drops it; to keep a leaked key's text
  away from the members, start a new discussion.
- A **superseded** key (retired without being distrusted, see
  [Agent Signing Keys → Superseding a key](agent-signing.md#superseding-a-key))
  is refused too, whatever time an entry claims, once
  `eddi.agents.signing.retired-key-grace` has passed since it was superseded:
  entries it signed in a discussion that is still running are then withheld
  (`SUPERSEDED`). So is an entry signed with a key weaker than its author's
  [minimum signature algorithm](agent-signing.md#minimum-signature-algorithm)
  (`BELOW_MINIMUM`), and an agent whose own newest key is below its minimum
  does not sign. The minimum is the stricter of the author's own, read from its
  current agent version, and the deployment's
  `eddi.agents.signing.minimum-algorithm`, so it applies to an agent that
  declares none.
- An agent that has been deleted vouches for nothing either, whether it was
  deleted for good or can still be restored. An entry under its id is withheld
  from a verifying member, signed or not, when the discussion shows an agent
  wrote it: the entry carries a signature, which only agents give, or an agent
  turn of this discussion ran under its speaker id. Its placeholder is named
  by that id followed by `(not an agent, unverified)`, since no agent store
  vouches for the id any more. Other ids that name no agent (a human member,
  a nested group, a reviewer) are shown labelled as below. So revoking a compromised agent's key and then deleting the agent
  keeps its entries withheld. A facilitator's notes are recognised by their
  type, since only the facilitator, or a member recruiting someone, records a
  `FACILITATION` note under an agent id: a facilitator that is not a member
  runs its turns under a conversation of their own.
- Entries no agent wrote are not signed: the user's question and follow-ups, a
  human member's turn, a reviewer's edit, the engine's own notes and a nested
  group's answer. They are not authenticated: whoever can write the
  group-conversation store can add one, or re-attribute an agent's entry to a
  non-agent speaker id. A verifying member is therefore shown them under a
  name no member agent has: `User`, `System`, or the stored name followed by
  `(not an agent, unverified)`. Under `ANONYMOUS` scope, where every speaker
  is `Anonymous`, such an entry is `Anonymous (not an agent, unverified)`. A
  group save refuses those names for an agent member (400, ignoring case).
  Member display names must also be unique within a group (a save with two
  equal names, ignoring case, is refused with 400), and an agent member may not
  be named `Moderator` while the moderator is not a member, nor `Facilitator`
  while an enabled facilitator is another agent: the engine signs those roles'
  entries under these names. So two verified voices never share one name
  either, with one exception: a group saved before these checks still loads
  with the names it has, so its two members can share a name until the group
  is corrected and saved again.
- A synthesis under the engine's or the user's name (speaker id `system`,
  `user` or none) is withheld from a verifying member: the engine never
  records one there, and a synthesis is quoted by its type, without its
  speaker. Other unsigned syntheses (a reviewer's edit, a human or nested-group
  moderator's) are shown, labelled as above, and stay unauthenticated.
- The stored window summary is free text no signature covers, so a verifying
  member never gets it: in a windowed discussion it is shown the truncation
  marker instead.
- A ballot lists the options in the latest synthesis as the voter sees it, so
  a verifying voter is offered none from a synthesis that does not verify for
  it.
- If a member's configuration cannot be read, the setting this node last read
  for it applies; if it never read one, the member's turn is recorded
  `SKIPPED`.
- The stored transcript is unchanged. Members that do not verify, the Manager,
  SSE and the REST and MCP readers see every entry as stored.
- Each withheld entry is logged at ERROR the first time, with its index and
  the reason (`UNSIGNED`, `UNKNOWN_KEY`, `REVOKED`, `SUPERSEDED`,
  `BELOW_MINIMUM`, `OUT_OF_WINDOW`,
  `BAD_SIGNATURE`, `WRONG_ROUND`, `DUPLICATE`, `ENGINE_SYNTHESIS`,
  `NO_SUCH_AGENT`).
- **Cost.** A verifying member checks every agent entry before each turn, but
  each signature check is remembered on the node, so an entry costs one check
  per node, not one per turn. Each pass still reads each distinct speaker's
  current agent version from the store, and every member, verifying or not,
  reads its own once per pass (two passes per turn: prompt and context).

## Restarts

A discussion's leg runs in the JVM that started or resumed it, and nothing
picks it up after that process dies. On a single node (`eddi.messaging.type=in-memory`)
the startup HITL crash recovery therefore **cancels** every discussion still
`IN_PROGRESS` or `SYNTHESIZING` that was last written before the process
started, so it does not sit in a running state that `continue` and `followup`
refuse. Paused discussions are not affected: their timeout schedules are
re-armed instead. Details, and when to turn it off
(`eddi.hitl.crash-recovery.recover-in-progress`), are in
[HITL → Crash Recovery](hitl.md#crash-recovery). In NATS cluster mode an
interrupted discussion still needs a manual cancel — or, for a standing team,
the claim TTL (see [Standing Teams](#standing-teams-i13)).

## Not yet supported

Known bounds, so they are not discovered at runtime:

| Area | Behaviour today |
|---|---|
| **Member-level tool approval** | A member agent's `hitlConfig.toolApprovals` does not gate inside a group. The framework auto-rejects the gated call (`system:group`) and the member produces a tool-less contribution — see [hitl.md → Group members](hitl.md#group-members). `inGroupTurns: "INBOX"` is reserved and rejected at save time. |
| **Nested pauses** | A sub-group that pauses for approval or a human turn is cancelled and its member turn recorded `SKIPPED`. Nested HITL is not supported. |
| **Groups over the OpenAI-compatible API** | `/v1` exposes deployed *agents* as models. A group is not addressable there; use the REST or MCP surfaces. |
| **Groups over A2A** | An A2A peer can invoke an agent, not a group. |
| **Peer verification: what is not signed** | Every prompt a verifying member receives is filtered (see [Signed contributions](#signed-contributions)), but some texts reach it without a signature of their own. The engine's notes are shown to it as the engine's, unauthenticated: a rework or task-failure note names a task's subject only as the group's records count it (`[withheld: this text could not be verified]` once a reader verifies and the subject comes from a plan or task tool that does not verify for every reader), and a verifying facilitator's briefing leaves out the convergence check's reason, which is the judge's reply; the note that a human-assigned task is not reworked still quotes its subject as stored. A task a member files with its task tools, or another team's agent hands off, is not signed: its text is that agent's as the engine recorded it, shown when that agent signs verifiably. A handoff an `onDecision` rule files renders the source team's decision record and names no agent, and one a person accepted from the intake inbox is the reviewer's to vouch for: both reach the run as configured task text. The cadence question quotes the pulled tasks under the user's name, marked as handed off where they were; a handed-off one a verifying member could not take as its agent's is not pulled (it goes to the intake inbox when filed, and waits on the backlog if its agent stops signing). So a team whose members require verification should accept handoffs with `REVIEW` intake, where a person approves the text first. Shared artifacts are not signed, so a member that requires verification gets no artifact tools. Nor is a file a member shares with `shareWithGroup`: it reaches every member, a verifying one included. Lessons are read back as stored: a team's own lessons stored while none of its readers required verification, the lessons other teams share with it (quoted in its RETRO prompt), and the lessons the team scorecard tool returns for the team and the teams it oversees, which were checked only against the storing team's records rule; reading another team's lessons trusts that team's verification setting. A nested group's answer is shown relabelled, not verified. An agent `create_sub_agent` creates has no signing key and cannot be given one while it runs, so with any verifying reader its contributions are withheld as `UNSIGNED` and count for nothing in the group's records (see [Dynamic Agents](#dynamic-agents)). |
| **Cross-node tool availability** | The task, artifact and recruit tools resolve the running discussion from an in-process registry. Member turns always run in the same JVM as their orchestrator, so this holds — but a discussion is only "live" on the node running it. |

## Configuration

```properties
# application.properties
eddi.groups.max-depth=3             # Max recursion depth for nested groups
eddi.groups.cadence.claim-ttl=PT24H # Standing-team claim TTL; non-positive disables reclaiming
eddi.attachments.max-per-turn=5     # Attachments forwarded per member turn
```

A sub-agent that inherits a parent's vault reference must itself be granted that
secret, or — under the default `eddi.vault.grant-enforcement=enforce` — it will
not deploy. See
[secrets-vault.md → Agent Grants](secrets-vault.md#agent-grants-allowedagents).


## Delegating to a group (`delegate_to_group`)

A member agent can start **another group's** discussion on a question and receive
its synthesized answer, with the LLM tool `delegateToGroup(groupId, instruction)`
(whitelist slug `delegate_to_group`). It is the group counterpart of
`converseWithAgent`: where that tool consults one agent, this one runs a whole
discussion — for example a chapter fan-out of a document
([`documentSplit`](#chapter-tasks-from-one-document-documentsplit)) started by an agent rather than by a
client.

It is opt-in by absence. The tool is assembled only when **all** of these hold:

- the agent's LLM task has `enableBuiltInTools: true` and its whitelist names
  `delegate_to_group` (or omits the whitelist — honoured only under a group policy,
  like the other dynamic-agent tools);
- a group policy governs the turn, its `dynamicAgents.enabled` and `allowDelegation` are `true`, and its
  **`dynamicAgents.allowedGroupTargets`** names at least one group. `null` or an
  empty list means **no** group — unlike `allowedDelegationTargets`, absence never
  means "any";
- the discussion the turn belongs to is less deep than `eddi.groups.max-depth`, so
  one more nesting level can still run.

A standalone conversation (no group policy) never gets the tool: it has no
`dynamicAgents` block on which an operator could have allowed it.

```json
{
  "dynamicAgents": {
    "enabled": true,
    "allowedGroupTargets": ["<group id of the chapter team>"],
    "delegationTimeoutSeconds": 300,
    "maxDelegationsPerTask": 2
  }
}
```

| Setting | Default | Purpose |
|---|---|---|
| `allowedGroupTargets` | `null` (none: the tool is absent) | Group ids this group's members may start a discussion with. At most 50 entries and no blank ids, checked at save. A group stored before the field existed keeps working unchanged: no tool |

**In the UI.** Two places edit the list, both by picking teams by name: the team's settings in Workforce
(**Dynamic Agents**, below the delegation limits, where the two switches are as well) and the collaboration
settings of the group page in the Manager. A stored team that no longer exists, or that you cannot see, stays
in the list, marked, until you remove it. The form warns when `delegationTimeoutSeconds` is not shorter than
the member's own turn.

When the model calls it, the tool checks, in this order: dynamic agents and delegation enabled;
the group is on `allowedGroupTargets`; it is not the group of the discussion the
turn belongs to; the conversation's user may **use** the group (the same USE check
`converseWithAgent` applies to the agent it consults: the user's own groups, groups shared with them
directly and published groups count, a share with one of their teams does not); the new discussion, one level deeper than
the current one, fits `eddi.groups.max-depth`; and `maxDelegationsPerTask`, which
`delegateToGroup` and `converseWithAgent` count together. A refusal is returned to
the model as text and starts nothing.

The discussion runs as the conversation's user, under the **group's own** cost
ceiling (`protocol.maxCostPerDiscussion`). Nothing of the calling discussion is handed
down: not its remaining budget, not its turn limit, not its cancel (a GROUP member's
nested discussion inherits all three), and the new discussion's spend is not charged
back to it. A target group with a `teamBudget` is held to it like a root discussion:
refused when the team's month is spent (the refusal comes back as text), cut at the
team ceiling, and its spend charged to that team. The tool
waits for the answer for up to `delegationTimeoutSeconds`, cut to end five seconds
(at most half) before the task's tool execution timeout (`toolTimeoutsMs` /
`defaultToolTimeoutMs`, two minutes by default) so it can still answer. When the
discussion takes longer, the tool answers with its `groupConversationId` and status
`IN_PROGRESS`, and the discussion keeps running; its answer is read later through the
REST API or the MCP tools, as for any discussion — the agent has no tool to fetch it.
A discussion that paused for a person, failed, was rejected or cancelled is reported
with its status, never as an answer. The wait also runs inside the calling member's
own turn, which the calling group bounds with `protocol.agentTimeoutSeconds` (180 s by
default): keep `delegationTimeoutSeconds` below it, or the member's turn ends before
the tool can answer.

The discussion views of the Manager and Workforce mark such a discussion as started by a member of another team
(`delegated: true`); the record does not say which team.

A delegated discussion runs one level deep, so it is a nested discussion for user events: a pause for approval or human input emits no event to the user and cannot be continued or followed up as a nested child; the tool's PAUSED answer is the only signal, and a person must act on it through the group conversation itself.

**Files.** When the agent's [`documents.sharing.delegation`](langchain.md#handing-files-to-a-delegated-agent)
is on and the conversation holds a stored file, the tool takes a third argument,
`attachments`: names of files of the conversation, as `listAttachments` shows them
(or a part such as `report.pdf#u3`). The model never passes a reference or a
conversation: names are resolved against the conversation's own listing, and the
rules of a delegation share apply — withheld files are not offered,
`sharing.maxFilesPerShare`, `sharing.maxSharesPerTurn`, `sharing.maxDepth` and the
part resolution hold. A **library** file is handed on only as `documentSplit` allows it: not when
the group, or a group nested in it, has a HUMAN member or may ask a person (an escalation, a tie)
who is not the file's owner, never a team library's file to a group with such a person, and not when a group cannot be read.
The answer goes back to the calling discussion, so the people who read that one, and the discussions it was itself started from,
count as well, those of their nested groups included, unless the calling discussion holds the file already, or at least the pages
handed on. The refusal then says so and names nobody. The people are those at the time of handing over; somebody
who joins later is not checked. The tool's
answer names the file and the reason, so the agent can tell the user or go on without it. A file the
conversation itself owns has no such rule. `sharing.maxDepth` holds across the group hop: the
discussion's members (and the members of its sub-groups) are given the hops the files
have already travelled and the ceiling they arrived with, so a member that may share
files onward applies the stricter of that and its own `maxDepth`. The discussion receives the files as stored references taken
from the calling conversation, which it accepts only when that conversation can
read them (as for a nested group), and every member is granted them. The result
names what was handed on, what was refused and why, and anything the discussion did
not take. Each delivered file is audited and counted under
`eddi_attachment_shared_total{path="group_delegation"}`. When the wait ends first,
the files handed over are audited as delivered once the discussion has reported its
id, without confirming each; if it has not reported one yet, they are not audited.
