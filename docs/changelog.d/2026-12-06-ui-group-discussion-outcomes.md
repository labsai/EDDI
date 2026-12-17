## 🛠️ fix(ui): Manager and Workforce render group discussion outcomes (2026-12-06)

**Repo:** EDDI (`fix/ui-group-discussion-outcomes`)

### What changed and why

The backend contract merged in labsai/EDDI#1479 tells a finished discussion apart from an
answered one (`outcome` ANSWERED / NO_ANSWER / FAILED with an `outcomeReason`), marks every
transcript entry with how the member's turn ended (`outcome` ANSWERED / SKIPPED / FAILED /
TIMED_OUT, content only when answered), closes every started turn over SSE with
`speaker_complete.outcome`, and answers a cancel with 202 while a running discussion is
stopping or 200 with its final state. The UIs never caught up, so a COMPLETED discussion
without an answer showed a green "Completed", and a failed turn could be shown as content.

- **Contract types and readers** in `@eddi/core/groups`
  ([`ui/packages/core/src/groups.ts`](../../ui/packages/core/src/groups.ts)):
  `TurnOutcome`, `DiscussionOutcome`, `DiscussionOutcomeReason` (including `NO_DECISION`, which
  the contract note left out), the new `GroupConversation` and `group_complete` fields, and the
  pure readers `entryTurnOutcome` / `isUnansweredEntry` (a legacy entry derives its outcome
  from its type, as the backend's `TurnOutcome.derivedFrom` does) and `discussionVerdict` /
  `isUnansweredOutcome`.
- **Stream controller**
  ([`group-discussion.ts`](../../ui/packages/conversation/src/controller/group-discussion.ts)):
  live entries carry their turn outcome (TIMEOUT becomes TIMED_OUT, not merely SKIPPED, and a
  turn with neither content nor outcome is an abstention: ABSTAINED, answered, as the backend
  stores it);
  `group_complete` stores `outcome` / `outcomeReason`, cleared when a round starts, continues
  or resumes; the cancel reads the HTTP status. On a 202 the live stream stays open with a new
  `stopping` flag (cleared by every terminal path), so the released turns and the terminal
  `cancelled` / `group_complete` still arrive. A 200 is read by the state in its body:
  CANCELLED (or no body) is `cancelled`; another terminal state (COMPLETED, FAILED, REJECTED,
  CLOSED) is `alreadyEnded` and takes that state and outcome; a state that is not terminal
  (AWAITING_APPROVAL or AWAITING_HUMAN_INPUT, a run the cancel caught committing a pause) is
  `stopping` like a 202, and that transient state is never written into the stream. A Stop pressed before
  `group_start` keeps reading the stream after a 202 instead of returning.
- **Cancel call** ([`hitl.ts`](../../ui/packages/app-kit/src/lib/api/hitl.ts)):
  `cancelGroupDiscussion` now resolves with the status and body (`postWithResponse`);
  `groupCancelResult` turns that into stopping / cancelled / ended for the Manager's toasts,
  by the same rule (`isTerminalGroupState` in `@eddi/core/groups`).
  The shared MSW handler answers 200 with a CANCELLED document.
- **Shared rendering** in `@eddi/conversation/team`: `DiscussionOutcomeNotice` (says in words
  that a round has no answer, failed, or was cut short by the turn limit or cost ceiling; nothing
  for a plain answer, no outcome, or a rejection) and `outcome-labels.ts` (reason sentences,
  unknown codes humanized, turn-outcome labels). Strings in all eleven team locales.
- **Manager**: the transcript shows the notice, its state chip says "No answer" / "Round
  failed" instead of "Completed", the flow breadcrumb no longer ticks every step for an
  unanswered round, and `AgentResponseCard` branches on the turn's outcome before its type
  (no content, the outcome label and `errorReason`). The session list's chip and the disabled
  composer message follow the outcome; the cancel toast says "Stopping…" on a 202 and "had
  already finished" on a 200 with another state.
- **Workforce**: the board and the history viewer pass the outcome to `BoardTranscript`, which
  renders non-answered turns by outcome (never their content) and the notice once the run is not
  live; the session list's badge, the disabled composer message and the Markdown export follow
  the outcome. Stop on a 202 shows "Stopping…" until the stream ends, and "Stop and start new"
  waits for it.
- The overview digest counts a turn as failed by its outcome too.
- "The discussion failed" versus "This round failed" follows the backend's rule: a FAILED round
  fails the discussion only when no round ever answered (`hasAnsweredRound`: `answeredRounds`
  when the document counts it, otherwise a COMPLETED state). "You can continue" stays tied to
  COMPLETED, so a CLOSED discussion that answered earlier reads as a round failure without it.
  The Manager transcript, `BoardTranscript` and the export pass the stored `answeredRounds`.
- The export no longer writes a failed or timed-out synthesis as an empty "Synthesis" heading,
  and its round line has its own label (`groups.export.roundResult`, "Round result") instead of
  sharing "Outcome" with the decision. The Workforce board attaches the decision card only to
  the current round's synthesis.
- An entry that carries an outcome is never an open live placeholder (`isOpenPlaceholder`), so a
  stored timed-out turn is not overwritten by the next round's `speaker_complete` for the same
  member and phase, nor shown as "responding…". A failed synthesis turn no longer takes the
  decision card's place on the Workforce board, and the approvals inbox's group cancel reads the
  answer like the Stop buttons do.
- Review round three. The TASK_FORCE planner and task turns now announce their completion
  through `SpeakerCompleteEvent.of` (`TaskForceEngine`), as every other path does, so a task turn
  that failed under `onAgentFailure=SKIP` carries `outcome: ERROR` instead of arriving
  contentless and being read as an abstention. A cancel answer that lands after the discussion
  was continued on a new stream (same conversation id, new controller) is no longer applied to
  that round (`GroupDiscussion.cancelAndClose`). "Stop and start new" on the Workforce board no
  longer clears the board when the stream drops before its terminal event, nor when the stopped
  discussion had no stream here: it waits for the polled document to reach a terminal state. The
  Stop toast says the discussion ends once the current turn is done, not before its next turn — a
  turn already past its checkpoint can still start. The conversation viewer's header badge reads
  the outcome like the sessions list ("No answer", "Round failed").
- Review round four. Whether a cancel answer is stale is decided by a leg counter that every new
  server leg (start, continuation, approval resume) advances, not by the live controller: an
  answer that arrives after a continuation has itself finished no longer overwrites how that
  round ended. A pending "Stop and start new" is dropped as soon as the user selects another
  discussion, on the terminal-event path too, not only while waiting for the stored document.
  And the stored document's end is confirmed by a fresh read before the board is cleared: after
  a continuation the cached copy can still be the previous round's terminal one.

### Design decisions

- The verdict is a function of the outcome, with the reason only qualifying it:
  `TURN_LIMIT_REACHED` and `COST_CEILING_REACHED` appear next to both ANSWERED and NO_ANSWER.
  A FAILED outcome on a COMPLETED discussion reads as "this round failed" and stays
  continuable.
- A document without an outcome (running, paused, cancelled, or written by an older backend)
  renders exactly as before; the new stream-state fields are optional for the same reason.
- An answered entry may still carry `errorReason` (`reviewer-edit`), so nothing keys on the
  presence of `errorReason`; an abstention is an answer, and an open live placeholder has no
  outcome yet.
- One existing Workforce test asserted that a failed turn's content is shown next to its
  reason; the contract makes that content null, so it now asserts the opposite.

### Tests

New: `ui/packages/core/src/groups-outcome.test.ts`,
`ui/packages/conversation/src/team/discussion-outcome-notice.test.tsx`, an `outcomes` and a
`cancel answers` block in `group-discussion.test.ts`,
`ui/manager/src/components/groups/__tests__/discussion-outcomes.test.tsx`,
`ui/workforce/src/components/workforce/__tests__/discussion-outcomes.test.tsx`, a 202 case in
`workforce-board-lifecycle.test.tsx` and `groupCancelResult` in the Manager's `hitl.test.ts`.
Round three added a late-202-after-continuation case to `group-discussion.test.ts` and a
dropped-stream case to `workforce-board-lifecycle.test.tsx`; the cancel tests locate their
buttons by `data-testid`.
Round four added a finished-continuation case and a no-replacement case to
`group-discussion.test.ts`, a stale-cache and a changed-selection case to
`workforce-board-lifecycle.test.tsx`, and two `TaskForceEngineTest` cases
(`planPhase_failedPlannerTurn_speakerCompleteCarriesTheErrorOutcome`,
`executePhase_failedTaskTurn_speakerCompleteCarriesTheErrorOutcome`) that fail with the old
five-argument `SpeakerCompleteEvent` constructor.
Only the affected test files were run locally, plus typecheck, lint and `i18n:check` for both
apps and the packages; CI runs the full suites.

### Not done

- Workforce analytics still counts every COMPLETED discussion as completed; whether an
  unanswered round should count separately is left open.
- The overview's outcome band shows no notice of its own (the transcript view does).
- The Slack listener still posts the raw reason code (backlog item from the backend branch).
