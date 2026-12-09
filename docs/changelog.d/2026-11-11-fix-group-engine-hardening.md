## 🔒 fix(groups): group-engine hardening — linear option parsing, no created-agent recruits, closed nested children (2026-11-11)

**Repo:** EDDI (`fix/group-engine-hardening`)

### What changed and why

Seven findings from a security review of the group engine, fixed as small, local
changes so they merge cleanly with the open group-signing stack.

1. **Vote options parse in linear time (high, availability).** `VoteTallyEngine`
   read `Option X: …` lines from the newest SYNTHESIS with a whole-text
   MULTILINE pattern ending in `(.+?)\s*[*_]{0,2}\s*$`: its whitespace runs split
   a long run of spaces every possible way, so `"Option A: x" + 800 spaces + "y"`
   took two seconds and 4,000 spaces did not finish in 500. A prompt-injected or
   HUMAN synthesizer (up to 100,000 characters) stalled a node on every voter
   prompt. The synthesis is now read line by line, lines over 1,000 characters
   are skipped, at most 32 options are read, the pattern uses horizontal
   whitespace and a greedy tail (trailing emphasis is stripped in Java), and each
   match runs through the new `BoundedRegex.firstMatch` (deadline) as a second
   line of defence. Captures for every existing shape are unchanged; a label on a
   line of its own still takes the next non-blank line as its text.
2. **Planner output parses in linear time (medium, availability).**
   `TaskListParser`'s markdown tier had the same shape (`(.+?)(?:\s*[:—–-]\s+(.+))?$`)
   and its assignment pattern `(.+?)\s*\)` let three whitespace runs split one
   run of spaces (`"(assigned to" + 200 spaces + "x"`: 1.5 s, ~N^3.4). The text is
   capped at 100,000 characters, read line by line through `BoundedRegex`, the
   title/description split is done in Java, and the assignment captures
   `([^)]*)` up to the first `)`. Reviewed for the same shapes and found linear
   or regex-free: `DebateVerdictParser`, `ConvergenceDetector`,
   `AbstentionDetector`, the facilitator's move parsing (all Jackson plus the
   bounded `EmbeddedJson` scan), and `VoteTallyEngine.OPTION_LABEL`.
3. **No vote stuffing through created agents (medium).** `recruit_agent` and the
   facilitator's RECRUIT move now refuse an id on the discussion's
   `createdAgentIds` and any agent whose configuration carries a
   `dynamicOrigin` (new `CreatedAgentRecruitGuard`; an unreadable configuration
   counts as created). A member could otherwise create a sub-agent with a system
   prompt it wrote and recruit it as a full-weight voter that counts toward
   quorum. Checked after the USE check, so the refusal reveals nothing about an
   agent the owner may not use.
4. **VERIFY no longer has to fail open; judge input is built in one pass;
   member text is fenced in engine prompts (medium).**
   - New `taskListConfig.onUnparseableVerdict`: `PASS` (default — the documented
     behaviour before this change) or `FAIL` (recommended), which fails the tasks
     an unreadable or ambiguous verdict left unsettled and reads a verdict entry
     without `passed` as not passed.
   - `ConvergenceDetector.buildJudgeInput` substituted `{previousRound}` and then
     `{currentRound}` with chained `replace` calls, so a member's literal
     `{currentRound}` in the previous round got the current round spliced into
     it. The template is now split once and the rounds concatenated.
   - Member-authored text re-fed to engine prompts sits in a ` ``` ` fence (inner
     fences broken) under `QUOTED_CONTENT_NOTICE`: VERIFY results, EXECUTE
     dependency results, the bid prompt's task descriptions, the convergence and
     verdict judges, the facilitator's latest-contribution excerpt, the dissent
     prompt and the window summarizer's input. New helpers
     `PeerContentGuard.fenced` (breaks fences, does not cut — a verifier must see
     the whole result) and `withQuotedNotice`.
5. **Nested child discussions are closed (medium-low).** Each GROUP-member turn
   starts a fresh child that nothing ever closed: a COMPLETED child defers its
   ephemeral-agent cleanup to a close, so its dynamic agents stayed deployed, and
   its owner could `continue` it after the team budget was exhausted (team
   admission and charging run at depth 0 only). `MemberTurnExecutor` now closes
   the child in a `finally` once its answer has been read (best-effort, logged),
   and `continueDiscussion` / `followUpWithMember` refuse a discussion with
   `depth > 0` (service: `GroupDiscussionException`; REST: 409 with a clear
   message; streaming: an error event). Nothing in the engine continues a child —
   nested pauses are cancelled, crash recovery resumes, it does not continue.
6. **Schedule context keys are reserved (low).** `scheduleFireId` and
   `scheduleMaxCostPerFire` joined `ClientContextGuard.RESERVED_KEYS`. A client
   sending a fresh `scheduleFireId` each turn reset every `window: "RUN"` tool
   quota. The schedule executor calls the conversation service directly (no strip
   runs on that path) and writes both keys into the fire's input, so scheduled
   fires keep them. `AgentTestRunner.toContext` now strips the reserved keys too, so an
   editor-authored test case cannot set `groupId`, `delegationDepth` or
   `dynamicAgentConfig`.
7. **`maxCreatedAgentsPerDiscussion` holds across parallel members (low).** Each
   member checked the created-agent snapshot it was handed at dispatch.
   `CreateSubAgentTool` now reserves a slot on the live discussion under
   `dynamicTrackingMutex` before setup (`GroupConversation.tryReserveAgentCreation`),
   commits the id to `createdAgentIds` at once, and releases the slot when setup
   fails.

### Design decisions

- `onUnparseableVerdict` defaults to `PASS` because `docs/group-conversations.md`
  documented the auto-verify as intended; the docs and the Platform Operator now
  recommend `FAIL`.
- Fencing is applied in the data handed to the templates (VERIFY/EXECUTE) and at
  the end of each prompt builder, one call each, to stay out of the way of the
  group-signing stack's rewrite of the same classes.
- A committed creation goes on the discussion's `createdAgentIds` immediately
  rather than at the end of the creator's turn, so it keeps its slot and is
  cleaned up even if that turn never completes; the end-of-turn merge already
  de-duplicates.

**Files:** [`VoteTallyEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/VoteTallyEngine.java),
[`BoundedRegex.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/BoundedRegex.java),
[`TaskListParser.java`](../../src/main/java/ai/labs/eddi/engine/internal/TaskListParser.java),
[`CreatedAgentRecruitGuard.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/CreatedAgentRecruitGuard.java),
[`RecruitAgentTool.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/RecruitAgentTool.java),
[`FacilitatorEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/FacilitatorEngine.java),
[`TaskForceEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/TaskForceEngine.java),
[`ConvergenceDetector.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/ConvergenceDetector.java),
[`PeerContentGuard.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/PeerContentGuard.java),
[`MemberTurnExecutor.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/MemberTurnExecutor.java),
[`GroupConversationService.java`](../../src/main/java/ai/labs/eddi/engine/internal/GroupConversationService.java),
[`ClientContextGuard.java`](../../src/main/java/ai/labs/eddi/engine/security/ClientContextGuard.java),
[`AgentTestRunner.java`](../../src/main/java/ai/labs/eddi/engine/agenttests/AgentTestRunner.java),
[`CreateSubAgentTool.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/CreateSubAgentTool.java),
[`GroupConversation.java`](../../src/main/java/ai/labs/eddi/configs/groups/model/GroupConversation.java);
docs: [`group-conversations.md`](../group-conversations.md), [`passing-context-information.md`](../passing-context-information.md),
[`langchain.md`](../langchain.md), [`configuration-reference.md`](../configuration-reference.md).

## 🔒 fix(groups): review follow-ups — vote labels in sequence, FAIL covers unnamed tasks, fail-closed depth check (2026-11-12)

**Repo:** EDDI (`fix/group-engine-hardening`, PR #1395)

### What changed and why

- **Vote option labels must run in sequence.** A ballot may vote by label
  ("Option B") and the label resolves by position, so a synthesis whose
  `Option A` line was skipped (over 1,000 characters) made "Option B" mean
  Option C's text. `VoteTallyEngine.synthesisOptions` now yields no options —
  the vote does not run — when a label is out of sequence, repeated, missing, or
  its line is over-long; and a label with no text no longer takes the next
  option line as its text (`Option A:\nOption B: Stay`).
- **`onUnparseableVerdict=FAIL` covers every unsettled task.** A readable
  verdict that named only some tasks returned before the policy ran, so the
  others stayed COMPLETED and were never reworked; they are failed now. The
  VERIFICATION transcript entry renders the verdict as applied — a missing
  `passed` shows as failed under FAIL — plus a line for each task the policy
  failed.
- **The nested-child check fails closed.** A store error while reading the
  discussion's depth used to fall through to the operation, whose own read could
  succeed and run the child; it now propagates (the MCP tools have no depth check
  of their own). Not-found still falls through to the operation.
- **Task-list parsing:** a separator inside a closed parenthesis no longer splits
  the title, so `1. Research (assignedTo: agent-2) — find references` keeps its
  assignee. `main` mis-split this input the same way; it is a fix, not a
  regression repair.
- **Platform Operator:** the system prompt states the `onUnparseableVerdict`
  option and that a nested child is closed and cannot be continued or followed
  up; operator revision **84** (renumbered on each merge with `main`, which took
  61–83 meanwhile).
- **Quoting:** the bid prompt puts each task's subject (on one line) and
  description in one fenced block; `parseBids` matches on the same one-line form.
  The window summarizer fences the previous rolling summary.
- **Signing merge (#1366):** `PeerContentGuard.speaker` keeps the
  `" (not an agent, unverified)"` mark `GroupSigningGuard` gives an entry no agent
  wrote. The 120-character cap and the strip apply to the name before it, so a
  name padded with control characters can no longer lose the mark and render as
  a verified agent's name to a member that requires peer verification.

**Files:** [`VoteTallyEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/VoteTallyEngine.java),
[`TaskForceEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/TaskForceEngine.java),
[`GroupConversationService.java`](../../src/main/java/ai/labs/eddi/engine/internal/GroupConversationService.java),
[`TaskListParser.java`](../../src/main/java/ai/labs/eddi/engine/internal/TaskListParser.java),
[`TaskBidEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/TaskBidEngine.java),
[`GroupContextBuilder.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/GroupContextBuilder.java);
docs: [`group-conversations.md`](../group-conversations.md).

## 🔒 fix(groups): second review round — unbreakable fences, unambiguous subjects, no empty last option (2026-11-15)

**Repo:** EDDI (`fix/group-engine-hardening`, PR #1395)

- **Fences:** `PeerContentGuard` broke a triple-backtick fence with `String.replace`, which left a
  fence behind in a run of four or more backticks — enough to close a quoted block
  early. `breakFences` now breaks every run in one linear, idempotent pass, used
  by `fenced`, `content` and `speaker`, so a bid subject shown once matches when a
  member echoes it.
- **Bid subjects:** two announced subjects that show as the same line
  (`Review\nlogs`, `Review logs`) match no bid; both tasks fall back to ROLE.
- **VERIFY prompt:** the planner-written subject (on one line) and description are
  fenced like the result, the assignee name reduced to one line; a verdict naming
  the subject as shown still lands on its task. When two tasks show as the same
  line, a verdict naming that line settles neither — not even the task whose
  subject is written exactly that way — and `onUnparseableVerdict` decides both.
- **Votes:** a label with no text rejects the synthesis even when it is the last
  option (`Option A: Adopt\nOption B:` used to give `["Adopt"]`).

**Files:** [`PeerContentGuard.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/PeerContentGuard.java),
[`TaskBidEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/TaskBidEngine.java),
[`TaskForceEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/TaskForceEngine.java),
[`VoteTallyEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/groups/VoteTallyEngine.java);
docs: [`group-conversations.md`](../group-conversations.md).

## 🐛 fix(groups): retention lands with the created id; signing test reads fenced results (2026-11-28)

**Repo:** EDDI (`fix/group-engine-hardening`, PR #1395)

- **Retained sub-agents:** `CreateSubAgentTool` committed a new agent's id to the live discussion at once but its `retain` flag only when the member turn's tracking merged, so a discussion that ended in between could have `cleanupEphemeralAgents` delete an agent the model asked to keep. `GroupConversation.commitAgentCreation(agentId, retain)` now records the retention under `dynamicTrackingMutex`, before the id is published.
- **A rejection of a shared task label is never turned into an approval.** When two tasks show as the same VERIFY line, a verdict naming that line matched neither, and if no other entry settled anything the default `onUnparseableVerdict: PASS` auto-verified every task, so a verifier's explicit `"passed": false` became an approval (CodeRabbit security review, rolandpickl). `TaskForceEngine.tryParseVerificationJson` now fails every task shown with a rejected shared label, approves none on a passed one, and counts such an entry as a readable verdict, so the `PASS` fallback no longer runs for it. Tests: `TaskForceEngineTest.sharedLabelRejected_passMode_failsEveryTaskShownSo_neverAutoVerifies`, `sharedLabelPassed_passMode_approvesNeither`.
- **The VERIFICATION transcript reports a shared-label pass as applied.** `TaskForceEngine.formatVerificationForDisplay` rendered `"passed": true` on a label two tasks share as "Passed", although it approved neither task (and under `FAIL` the same entry then listed both as failed). It now takes the tasks the verifier was shown and renders such an entry as *"Not applied — N tasks are shown with this label, so this pass approved none of them"* (CodeRabbit). Tests: `TaskForceEngineTest.verifyPass_sharedLabelPassed_passMode_transcriptSaysThePassApprovedNone`, `formatVerificationForDisplay_uniqueLabelPass_stillRendersPassed`, and the FAIL-mode `verifyPass_twoTasksShownAsTheSameLine_…`. [`group-conversations.md`](../group-conversations.md) now says that a second verdict array makes a reply unparseable, and that `PASS` auto-verifies only after an unreadable verdict.
- **A sub-agent creation slot is given back when an `Error` escapes setup**, not only on an exception: `CreateSubAgentTool` reserved a discussion-wide slot before `AgentSetupService.setupAgent` and released it on `RuntimeException`/`AgentSetupException` only, so an `Error` stranded the slot for the rest of a surviving discussion (CodeRabbit). Test: `DynamicAgentToolsTest.createSubAgent_errorInSetupReleasesTheSlot`.
- **`GroupSigningEveryPromptTest`** (from #1367, merged in from `main`) read dependency and task results from the template data as raw text; this branch quotes them between fences, so the test now checks the fence and compares the text inside it.

```decision-log
| 2026-12-01 | A rejected VERIFY label two tasks share fails both; a passed one approves neither | Matching by a stable task id: the VERIFY prompt shows no ids, so adding them changes the prompt contract every verifier model has to follow; failing both only costs a rework | Applying `onUnparseableVerdict` to the pass: under the `PASS` default that turned an explicit rejection into an approval |
| 2026-11-12 | A `LAST_SYNTHESIS` vote with option labels out of sequence does not run | A skipped option line shifted every later label onto another option's text | Carrying a label-to-text map through ballot resolution: the options are a plain list in every consumer (prompt, tally, tie-break), so a map would touch all of them |
| 2026-11-11 | `taskListConfig.onUnparseableVerdict` defaults to PASS, FAIL recommended | VERIFY auto-verified every task when the verdict was unreadable | Defaulting to FAIL: the fail-open was documented behaviour, so flipping it would break existing groups silently |
```
