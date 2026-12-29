# Long Jobs: the Conversation as the Job Log

A job of 150 model calls over 20 minutes is not one turn. The per-request deadline header is
capped at 10 minutes, a scheduled fire waits at most `eddi.schedule.fire-timeout` (5 minutes),
and the turn is EDDI's unit of tracing, persistence, audit and recovery: a turn that dies takes
its work with it. So EDDI does not run long jobs in a workflow engine. It runs them as **many
ordinary turns of one conversation**, and the conversation is the job's log:

- every phase is a turn — traced, audited, priced, persisted, visible in the Manager;
- the job's state is the conversation's properties and the previous step's actions, which
  behaviour rules route on, so the job is a state machine written in configuration;
- a crash loses at most the turn that was running. A *continuation* turn is retried by its
  schedule, and a turn that had decided to continue when its node died is picked up by the
  [recovery sweep](#crash-recovery). The first turn of a job — the one a caller sent — has no
  schedule behind it: if it never committed, the caller sends it again; if it committed its
  decision and only the response was lost, the sweep starts the chain and there is nothing to
  resend. When the caller cannot tell which happened, it resends with the **same**
  `Idempotency-Key` it sent the first time, which returns the stored answer of a turn that already
  committed (within `eddi.turns.idempotency.ttl-seconds`, see
  [Conversations](conversations.md#idempotent-turns)) instead of running it twice.

What makes this possible is **self-continuation**: a turn can ask for the next turn of the same
conversation, and the engine starts it without user input.

## Self-continuation

### Switch it on

Self-continuation is off unless the agent opts in. Two agent-level fields:

```json
{
  "workflows": ["eddi://ai.labs.workflow/workflowstore/workflows/<id>?version=1"],
  "maxContinuations": 20,
  "continuationInput": "continue",
  "turnDeadlineMs": 120000,
  "maxCostPerConversationUsd": 2.0
}
```

| Field | Type | Default | Description |
|---|---|---|---|
| `maxContinuations` | integer `0`..`10000` | unset (= `0`, off) | How many turns one conversation may start itself, **counted over the whole conversation**. With `0` the action is ignored with a WARN, the step records `continuation:refused = disabled`, and `eddi_continuation_refused_total{reason="disabled"}` counts it. |
| `continuationInput` | string, ≤ 4096 characters | empty | The user input of every continuation turn. A literal written by the agent designer — never a template, never runtime data. Set it when an LLM task builds its user message from the input: some providers refuse an empty one. |

Both are validated when the agent is saved and on ZIP import: an out-of-range value is a `400`.
In the Manager they are on the agent's page: **Behavior** tab → **Self-continuation**.

### Ask for the next turn

A behaviour rule emits the reserved action `CONTINUE_CONVERSATION`. Here a three-phase job —
draft, review, publish — keyed on the previous step's action:

```json
{
  "behaviorGroups": [
    { "name": "start", "behaviorRules": [ {
        "name": "start the job",
        "actions": ["draft", "CONTINUE_CONVERSATION"],
        "conditions": [
          { "type": "actionmatcher", "configs": { "actions": "CONVERSATION_START", "occurrence": "lastStep" } },
          { "type": "inputmatcher", "configs": { "expressions": "start_job", "occurrence": "currentStep" } }
        ] } ] },
    { "name": "review", "behaviorRules": [ {
        "name": "review the draft",
        "actions": ["review", "CONTINUE_CONVERSATION"],
        "conditions": [
          { "type": "actionmatcher", "configs": { "actions": "draft", "occurrence": "lastStep" } }
        ] } ] },
    { "name": "publish", "behaviorRules": [ {
        "name": "publish the result",
        "actions": ["publish"],
        "conditions": [
          { "type": "actionmatcher", "configs": { "actions": "review", "occurrence": "lastStep" } }
        ] } ] }
  ]
}
```

`draft`, `review` and `publish` trigger the tasks of each phase (an LLM task, an `httpcalls`
call, …) like any action. The last phase emits no `CONTINUE_CONVERSATION`, so the job stops.
For loops — "generate, check, regenerate until the check passes" — keep the phase in a
`conversation`-scoped property and route on it with a `dynamicvaluematcher`
(`"valuePath": "properties.phase"`); the loop is bounded by
`maxContinuations` and the cost ceiling either way.

`CONTINUE_CONVERSATION` is a reserved action like `PAUSE_CONVERSATION`: do not use it as a quick
reply expression.

### What a continuation turn sees

| Where | What |
|---|---|
| Input | `continuationInput` (or empty) |
| `{context.selfContinuation.number}` | Which continuation this is: `1`, `2`, … over the conversation |
| `{context.selfContinuation.max}` | The agent's `maxContinuations` when it was armed |
| Caller identity | None, as on every scheduled turn: `${caller:token}` fails closed |

`selfContinuation` is an [engine-reserved context key](passing-context-information.md#reserved-context-keys):
EDDI drops it from client input, so a client cannot make a turn look like a continuation. A rule
can tell a continuation from a user turn with a `contextmatcher` on `selfContinuation`.

## Bounds

| Bound | How it applies |
|---|---|
| `maxContinuations` | Counted per conversation: the number of steps the engine marked as continuation turns. Once reached, a further `CONTINUE_CONVERSATION` is refused (`limit`) and the step says so. A job that needs more starts a new conversation. |
| `turnDeadlineMs` | Every continuation is an ordinary turn under the agent's deadline. Keep it below `eddi.schedule.fire-timeout` (5 minutes): a turn still running at the fire timeout is recorded as a failed fire and retried, and the retry finds the turn's result once it has committed. |
| `maxCostPerConversationUsd` | It sums `audit:cost` over every step, so it bounds all continuation turns together. A continuation is refused before it is armed once the ceiling is reached (`cost_ceiling`); inside a turn, every model call checks it as usual. |
| Tenant quotas | Each continuation turn takes an API-call slot and is charged to the tenant's monthly cost budget like any turn. |
| Latency | One continuation starts at the next schedule poll after its predecessor committed: up to `eddi.schedule.poll-interval` (15 s) between two turns. |

## How it is delivered

A continuation is decided before the asking turn is persisted — the outcome is part of the
committed step: `continuation:next` (the number scheduled) or `continuation:refused` (why not) —
and armed only **after** the commit, as a one-shot schedule due immediately. A turn that paused,
failed, was cancelled, lost its cluster lease or could not be stored arms nothing. A schedule write
that fails is retried a few times on the spot; one that keeps failing is counted
(`schedule_failed`) and logged. With the recovery sweep on and the decision stored, it is left to
the sweep and the job carries on. Otherwise — the sweep switched off, or no stored decision it could
arm — the engine first makes sure no schedule row exists: an attempt of the write may have landed
before it reported its failure. Only when the store confirms the row is absent is the decision
retired and the job ended there, with `job.finished` (`schedule_failed`) for its owner. When the row
is there, or its absence cannot be confirmed, nothing is retired and nothing is announced, since
that row may still fire; the same holds for a decision that cannot be retired, since a sweep could
still arm it. Both are logged at WARN.

### Crash recovery

A node that dies in the moment between committing a turn and writing its schedule — or a schedule
write that keeps failing — would leave a committed `continuation:next` with no schedule, and the job
would stop there. It does not, because the decision is written as an **outbox record** in the same
document write as the step: the stored conversation carries a top-level `pendingContinuation`
(the continuation's number, the agent's `maxContinuations` and `continuationInput` at the time,
the environment, when it was decided and the decision's own id) for as long as its latest step
decided to continue. The step stores the same decision id as `continuation:decision`, and the record
is carried only while the two match — so an undo back to an earlier step never carries the undone
turn's decision along. The next committed turn replaces or removes it, because it is derived from
that turn's own step.

A **recovery sweep** runs on every node every `eddi.continuation.recovery.interval` (1 minute). The
records form a queue in the store, ordered by the record's `sweepAt` — the decision time when the
turn stores it. The sweep reads the records whose `sweepAt` is older than
`eddi.continuation.recovery.grace-period` (1 minute — by then the turn's own arm, which runs
milliseconds after the commit, has long happened or never will), lowest first and at most
`eddi.continuation.recovery.batch-size` (100) per pass, from an index that holds only those records
— never the rest of the conversations. A record the sweep cannot settle — its recovery failed, its
conversation has no descriptor yet, or the record cannot be read — is moved to the back of the
queue with a narrow update of the record (`sweepAt` becomes the time it may be tried again, and
`sweepAttempts` counts the tries): the wait is 1 minute after the first try and doubles with each
one, up to 1 hour. The grace period applies to the new place as well, so a record is tried again
only once `sweepAt + grace-period` has passed: with the defaults the first retry comes about
2 minutes after the failure (plus up to one interval until the next pass), then about 3, 5, 9
minutes and so on, up to about 61 minutes apart. Nothing about it is kept in memory, so there is no cap past which the order
breaks: however many records fail, and whoever owns them, a record is reached after at most
`ceil(records ahead of it / batch-size)` passes, and a record tried once is not ahead of it again
until its wait is over. A move that itself fails leaves the record where it was, to be tried in the
next pass, and is logged at WARN. For each one:

| The conversation… | What the sweep does |
|---|---|
| is READY and its continuation has no schedule | Writes the schedule disabled, reads the record again, enables the schedule, and marks the record handled. Counted as `eddi_continuation_recovered_total` and logged at WARN. |
| is READY and the schedule exists (the turn armed it) | Writes nothing; marks the record handled, which takes it out of the index. |
| is not READY — ended, paused for a human, interrupted | Arms nothing — an ended conversation is never revived — and removes the record. The same holds when the conversation leaves READY between the sweep's read and its second read of the record: the schedule it wrote is never enabled. |
| has no descriptor yet — its start turn stores the conversation, with the decision, before it writes the descriptor | Arms nothing and leaves the record as it is: a conversation without a descriptor records no owner, and only administrators may reach it, but a missing descriptor does not prove the start stopped. A start that stalled there writes the descriptor later, and if its node then stops before its own arm, the record is all that is left of the job. The record is moved to the back of the queue between tries, like a failed one (above), and is armed once the descriptor exists. A start never writes its descriptor later than 12 hours after its decision (past that it discards the conversation instead), so one that has still not written it 24 hours after the decision stopped in between, and nothing can arm a conversation without an owner: the record is then removed (logged at WARN), so such records do not pile up in the queue — the retention job, which starts from ended conversations, never reaches them. A start whose descriptor write fails tries to discard the conversation, record and all; if that clean-up fails too, the record stays and is removed by the 24-hour limit. |
| had its descriptor deleted (a soft delete archives it) | Arms nothing and removes the record: a deleted conversation is not revived. A descriptor store that cannot be read leaves the record for the next pass. |
| was cancelled or ended while the sweep worked | Never enables the schedule it wrote: a cancel fences the decision's row before it removes the record, so the sweep finds the row withdrawn, or the cancel deletes a row the sweep had already enabled. |
| ran a newer turn while the sweep worked — one that decided again, or decided nothing | That turn removed or replaced the record, which retires a decision whose schedule was never confirmed. If the sweep reads the record after that turn, it never enables the schedule and deletes it — unless the turn's own arm enabled that row meanwhile, which then stays armed. If the turn lands between the enable and the mark, the schedule stays armed, as any armed continuation does when a later turn takes the record: its fire waits if the newer turn decided again (deferred behind that decision, below), and runs the continuation if it decided nothing. The sweep does not take it back, so a fire the poller already claimed keeps its retries. If the sweep had already marked the record, the continuation is armed and behaves like one the turn armed itself. |

A newer turn that decides nothing therefore leaves an *armed* continuation to run, but retires a
decision whose schedule was never written: if the job should go on after such a turn, the agent
has to ask to continue again. An older armed continuation that was waiting behind that unarmed
decision is not lost with it: it runs (see `superseded` under
[When a continuation does not run](#when-a-continuation-does-not-run)). The turn's own arm treats a disabled row a sweep left behind the same
way the sweep does: it enables it only while the record still names its decision. Turning the sweep
off (or rolling back to a version without it) while a recovery is half-way leaves that row disabled
and the record unmarked; nothing fires it, so the job stops there, as it would have without the
sweep, and a sweep switched on again finishes it.

**Exactly once.** The schedule's id is derived from the conversation, the continuation number and
the decision id, and both stores write it as an insert-if-absent (MongoDB's unique `_id`,
PostgreSQL's primary key with `ON CONFLICT DO NOTHING`). So the turn's own arm, a retry of it and
any number of sweeping nodes write one schedule between them. A *later* decision of the same number
— a turn that decided again before the continuation ran, say after its fire found the conversation
paused — gets a schedule of its own instead of taking the earlier one's row for its own; the guards
under [Once only](#once-only) still run the number once, and the earlier decision's schedule,
should it fire after the later decision was stored, waits until the later one is settled: once that
one is confirmed armed it runs nothing (`superseded`), and if a turn removes the later decision
before it was armed, or it is never armed, it runs after all — see the `superseded` row under
[When a continuation does not run](#when-a-continuation-does-not-run). For a READY conversation
that has its descriptor, sweeps only ever *mark* a record handled, matching its decision id; only a
cancel, an end or a newer turn removes or replaces it — so a sweep that finds its decision gone
knows the job was stopped or moved on, not that another sweep was faster. The one record a sweep
removes from a READY conversation is that of a conversation whose descriptor was deleted (see the
table above), not a withdrawal of a live job; one that has no descriptor yet keeps its record.

**A cancelled job is never recovered.** The sweep writes its schedule *disabled* (disabled reason
`continuation-arming`), then reads the record again, and enables the schedule only from that reason,
in one conditional write. A cancel, before it removes the record, takes the schedule of the decision
the record names — it writes it disabled as `continuation-withdrawn`, or moves a sweep's
`continuation-arming` schedule to that reason — and moves every other `continuation-arming`
schedule of the conversation to that reason too; then it records the withdrawal (below) and deletes the schedules that
were there before it, plus any the withdrawal covers. A job that a user message starts after the withdrawal keeps its
schedule; the end of a conversation deletes all of them. So
whichever comes first wins: a sweep that reads after the cancel never enables its schedule, and one
that tries to enable after the cancel's fence finds the reason changed. A schedule that a failed
delete or a stopped node leaves behind stays disabled and never fires; a sweep that stops before
its enable leaves a disabled schedule the next sweep enables. A continuation that was already
enabled before the cancel's fence can still be claimed by the poller before the cancel's delete
reaches it; its fire then finds the withdrawal described below, unless its turn had already started. You may see either reason in the schedule list for a
moment. A schedule the sweep takes back itself — the record moved on before it could enable it —
is moved to a third reason, `continuation-abandoned`, before it is deleted: not
`continuation-withdrawn`, which an older continuation waiting behind that decision reads as a
cancel. Cancelling a job whose arm was lost therefore answers
`200 CANCELLED`, as for any job between two turns; if the record itself cannot be removed, or its
schedule cannot be taken, the cancel answers `500` instead — the conversation is still READY and the sweep could arm the job
again — and is safe to repeat. The same holds when the final delete of the schedules fails while
a schedule that can still fire was found, or could not be ruled out: that is a failed withdrawal,
not "nothing to cancel".

A cancel that reaches a turn **while it is running** raises the turn's cancel flag first. A turn
that decides after that refuses to continue (`interrupted`), so its write stores no decision. A turn
that decided just before the flag may be writing that decision at that moment, and the cancel
would otherwise look for it before it is stored, find nothing, answer `CANCELLED` — and leave the
stored decision to the turn's own post-commit clean-up, which a failed write or a node that stops
skips. So a turn holds a lock from its decision until its write has landed (not through its
long-term memory writes), and the cancel waits for it — at most a second, on the turn's node when
the turn runs on another one — before it withdraws: it then finds the decision stored and withdraws
it as above. If the write takes longer than that, the cancel withdraws what it can and answers
`500`, safe to repeat: the repeat finds the decision stored. That holds whether or not the cancel
also moved the stored state (an `IN_PROGRESS` conversation is set to `EXECUTION_INTERRUPTED` all
the same; only the answer is not `CANCELLED`).

Which decisions the cancel withdraws depends on whether the turn's node still holds the
conversation's [lease](clustering.md), read after that wait. While it does, no other node can hold
it — a holder that cannot renew counts its lease as lost before the lease store lets another node
take it over — so nothing newer than this turn can exist, and every continuation of the
conversation is withdrawn. Once the lease is lost, another node may already run a later turn and
have stored and armed its own decision: then only the decision this turn holds (the one it
stored, or the one it was loaded with) is withdrawn, by its own id, and a newer one stays. The
same holds for a turn whose flag goes up — a cancel, or a lost lease — while it is writing its own
schedule: it withdraws that one decision again, never the conversation's other continuations.

When the turn runs on another node and that node does not answer the cancel's signal at all, a turn
may still be running there and store its decision after the withdrawal. The cancel then does not
confirm either outcome: it withdraws what it can and answers `500`, safe to repeat — the repeat
reaches that node, or finds that it no longer holds the conversation.

**What a cancel leaves behind.** Deleting the schedules and the record would leave nothing to say that the job was
cancelled, so a cancel (and the end of a conversation) also writes a `continuationWithdrawal` into the conversation
document, in the same update that removes the record. It holds an *epoch* that every cancel raises. A turn stamps its
decision, and the schedule made from it, with the epoch stored when it starts; a decision or a schedule of a lower epoch than the
stored one is withdrawn, whoever holds a copy of it:

- A write of the conversation that was loaded before the cancel goes through, without the withdrawn decision. The
  cancel moves no revision, so it never makes a turn in flight fail; that turn is stored, and only its continuation
  is not.
- The turn that armed a schedule, and the recovery sweep, read the withdrawal again after writing the schedule and
  take it back. A schedule may therefore be enabled for a moment after a cancel.
- The fire asks once more before it queues the turn, and the turn asks when it is about to start (`withdrawn` under
  [When a continuation does not run](#when-a-continuation-does-not-run)). So a schedule that a failed delete left
  behind, or that two overlapping recoveries wrote after the cancel, runs nothing.

A message that runs after the cancel, also one that was already waiting in the queue, takes over the new epoch, and a
job it starts continues as usual. A continuation turn that starts on the same node just while the cancel is being
applied is stopped too; one that starts on *another* node in that moment may still run once, without its own
continuation. A decision withdrawn on
its own (a turn that lost its lease) and anything written before 6.8, which carries no epoch, is remembered by id
instead, the latest 32 per conversation.

During a **rolling update** a node that is not updated yet does not know the withdrawal: it fires a schedule without
asking, and when it writes the conversation it can drop the field, so the protection is complete only once every node
runs the new version. Nothing has to be migrated, and a job armed before the update runs on.

**What the sweep does not decide again.** `maxContinuations`, the cost ceiling and the group-member
rule were applied by the turn that decided; the sweep arms what it decided. Everything the fire
checks — a duplicate, the owner, the owner's `USE` re-check, an ended, paused, erased or restricted
conversation, an undeployed agent, a decision a newer turn replaced — applies to a recovered
continuation exactly as to any other: the recovered schedule carries the chain's `bookedByAdmin`
booking from the record, never no marker by default (see
[Only the engine arms a continuation](#only-the-engine-arms-a-continuation)). The last check covers
the one window the sweep cannot fence: a newer turn that decides again after the sweep read the
record, while it enables the schedule. That schedule stays armed, and its fire finds the newer
decision before the turn is queued: it is deferred while the newer decision is not confirmed armed,
retired (`superseded`) once it is, and run if the newer decision is removed without being armed or
is never armed within the bound (see `superseded` under
[When a continuation does not run](#when-a-continuation-does-not-run)).

In a cluster, the sweep holds the `leader.continuation-recovery` lease while it runs, so one node
does the reads; correctness does not depend on it. `eddi.continuation.recovery.enabled=false`
switches the sweep off; the records are still written, and a sweep switched back on later arms
whatever is left — except a decision whose schedule write failed while it was off, which was
retired when its owner was told the job had ended.

**PostgreSQL: the sweep's index.** On PostgreSQL the sweep reads from a partial expression index,
`idx_conv_pending_continuation_queue`. The first sweep after an upgrade starts building it in the
background with `CREATE INDEX CONCURRENTLY` (writes carry on meanwhile), under an advisory lock so
replicas do not build it twice; a build that fails is retried after 30 s, 2 min and 10 min, and
after that the next sweep starts another round. **Until the index exists and is valid, the sweep
returns no candidates at all** — never a full-table scan every minute — so nothing is recovered,
and no record is marked handled, until then; the records wait in the conversations meanwhile. If
the warning `Could not build the index idx_conv_pending_continuation_queue` keeps coming back, build it
by hand, outside a transaction (`CONCURRENTLY` refuses to run inside one), as the role that owns
`conversation_memories` (creating an index needs ownership of the table) — the one EDDI connects
with, which created it:

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_conv_pending_continuation_queue
    ON conversation_memories ((CASE WHEN jsonb_typeof(data->'pendingContinuation'->'sweepAt') = 'number'
        THEN (data->'pendingContinuation'->'sweepAt')::numeric END))
    WHERE (data->'pendingContinuation'->'decidedAt') IS NOT NULL;
```

A `CONCURRENTLY` build that fails or is interrupted leaves the index behind marked `INVALID`, and
`IF NOT EXISTS` then does nothing. Check it with

```sql
SELECT i.indisvalid FROM pg_index i WHERE i.indexrelid = to_regclass('idx_conv_pending_continuation_queue');
```

No row means the index does not exist; `false` means it is invalid: drop it with
`DROP INDEX CONCURRENTLY IF EXISTS idx_conv_pending_continuation_queue;` and run the `CREATE` again. Once
the query answers `true`, the next sweep picks the index up without a restart.

A schedule rather than the conversation coordinator's queue, because the queue lives in memory and
dies with its node. The schedule row survives a restart; exactly one node claims it
(compare-and-set, lease, fencing token); a failed fire is retried with the schedule backoff (15 s,
1 min, 4 min, 16 min) and then dead-lettered, with every attempt in the fire log. And the turn it
starts still runs through `say`: the coordinator orders it behind any other turn of the
conversation, in cluster mode under the [conversation lease](clustering.md), with quotas, audit
and the turn deadline.

### Only the engine arms a continuation

A continuation schedule names a conversation, and its fire runs a turn there. So the marker is
refused on every schedule write from outside (REST create, update and ZIP import answer `400`), and
a fire runs only when the schedule's `userId` — the owner the engine stamped when it armed it — is
the conversation's owner; anything else completes without a turn (`owner_mismatch`). Under enforced
workspaces every fire also re-checks that the owner may still `USE` the agent — the check every other
scheduled fire gets — counting the teams their last sign-in listed in the user directory; a revoked
grant or share stops the chain (`access_revoked`), and a descriptor store that cannot answer fails the
fire so it is retried. Without the directory (switched off, or no record of the owner) the owner's own
access is checked without teams; a denial stops the chain unless the agent is shared with some team,
which cannot be decided without the owner's teams, so that fire is left alone. Like a schedule's
`creatorAdmin`, the continuation schedule records whether the chain was booked by an administrator in
their own conversation (`bookedByAdmin`, taken from the live caller and handed on from link to link),
and such a chain keeps running — the directory is not even read for it, so a directory outage does
not fail it. Each run of a turn records this afresh, so a rerun of an administrator's turn by anybody
else hands on an ordinary booking. A chain booked before this marker existed carries none and is not
re-checked, and neither is a chain no person started in a conversation an inbound channel owns — one
whose first turn ran with no signed-in caller in a conversation owned by the user id a Slack, email or
webhook channel minted for its sender: that id is no signed-in user, and the integration's creator
passed a `USE` check on its targets when it was configured, so a re-check of the owner would only stop
every channel chain on its first link. A chain started by a turn with no caller in any other
conversation — a schedule fire, including one that runs as `system:scheduler` — is re-checked against
its owner like any other, with one exception: a fire of a schedule an administrator created
(`creatorAdmin`, which is what the schedule's own fire-time `USE` check admits it by) books its chain
as an administrator's (`bookedByAdmin`), so the chain is held to the principal that admitted its
first fire. Re-checked against the user such a schedule runs as, it stopped at its first continuation
on any agent that user may not use, while the schedule itself went on firing there. A schedule
anybody else created gains nothing from this. A continuation the [recovery sweep](#crash-recovery)
arms carries the booking its deciding turn recorded in the outbox record (`booking`: `admin`,
`person` or `channel`; the turn of an administrator's schedule records `admin`), so it is re-checked
exactly when the turn's own arm would have been; a record without a booking (written before it
existed) is re-checked, and so is a link of a chain booked before `bookedByAdmin` existed — the one
case where a recovered link is checked although the turn's own arm would not have been. A `channel`
booking stays exempt only while the conversation's owner is a channel user.

### Once only

Schedule delivery is at least once: a node that dies after the turn ran but before the fire was
recorded leaves a claim that another node steals. Two guards make a re-delivery harmless:

1. Every continuation turn marks its step with its number (`continuation:number`) before the step
   is persisted. A fire first looks for that marker in the stored conversation — every step, with
   no expiry — and completes without running anything when it is there (`duplicate`).
2. The turn carries an automatic `Idempotency-Key` (`eddi-continuation-<n>`). Two fires that both
   passed the first check meet in the [idempotent-turn](conversations.md#idempotent-turns)
   machinery; and when the conversation lease serialises them, the second one — rebuilt over the
   newer document — finds the first one's marker and is dropped without running. A turn that loads
   the conversation after the first one committed checks the marker before it runs too, so a fire
   whose own check came a moment before that commit completes as a `duplicate`. These last checks
   do not depend on the `Idempotency-Key` feature being switched on.

### When a continuation does not run

| The conversation… | What happens |
|---|---|
| ended | Ending it through the API (`endConversation`) withdraws the pending continuation. A turn that ends it (`CONVERSATION_END`, `STOP_CONVERSATION`) arms nothing. A fire that still arrives completes without a turn (`ended`). |
| was cancelled | `POST /agents/{conversationId}/cancel` withdraws the pending continuation — between two turns of a job this now answers `200 CANCELLED` instead of `409`. A job that has finished has nothing pending, so its cancel still answers `409`. A continuation turn that is running is signalled as before, and an interrupted continuation turn stops the chain (`interrupted`). So does a cancel that reaches a turn before its successor is armed, or while it is: the turn queues nothing, or withdraws what it just wrote. The approver's paused-only cancel never touches it. |
| is paused for a human (`AWAITING_HUMAN`) | Not run (`awaiting_human`). A turn resumed from the pause may ask to continue again. |
| was deleted or its user erased (GDPR) | Not run (`gone`). The schedule carries the owner's `userId`, so an erasure deletes it with the user's other schedules. |
| is restricted (GDPR Art. 18) | Not run (`restricted`). |
| was withdrawn | A cancel or the end of the conversation withdrew this continuation, and its schedule is still there or was already claimed (see "What a cancel leaves behind" under [Crash recovery](#crash-recovery)). It runs nothing; metric reason `withdrawn` |
| decided again since the schedule was armed | The stored `pendingContinuation` names a different decision than the schedule. Once the newer decision is confirmed armed — the recovery sweep marked its record handled, or, with the sweep off, past the bound below its schedule exists — the older one is not run (`superseded`) and the newer one carries the job on. Until then the older one is *deferred*: the fire is recorded `SKIPPED`, counted in `eddi_continuation_deferred_total`, and the schedule fires again 30 seconds later with no failure counted. If a later turn removes the newer decision without arming it (a user message after a node died between that decision's commit and its arm), the older one finds no newer decision and runs. The wait is bounded by the newer decision's age: `eddi.continuation.recovery.grace-period` plus two `eddi.continuation.recovery.interval`s (3 minutes by default), the grace period alone with the sweep off. Past it the older one runs if the newer decision was never armed: it has no schedule, or only a recovery's unfinished `continuation-arming` row, or one a recovery took back unarmed (`continuation-abandoned`). Otherwise, with the sweep off, it is `superseded`, because nothing but a cancel takes an armed schedule back. With the sweep on, an enabled schedule whose record is not marked handled keeps the older one waiting at any age, until the sweep confirms it; the wait ends when the sweep marks the record (its next pass does), when the newer schedule fires (the older one is then a `duplicate`), or when a turn removes the newer record (the older one then runs, and whichever of the two fires second is a `duplicate`). A newer schedule the poller dead-lettered retires the older one at any age, inside the bound too: it was armed and will not fire again. While the PostgreSQL sweep index is still being built the sweep marks nothing, so the wait lasts until the newer schedule fires. A cancel wins throughout: it deletes the waiting schedule, and a fire that finds the newer decision's schedule withdrawn by a cancel (`continuation-withdrawn`) is `superseded` at once; an ended or paused conversation stops it as usual. A newer turn that decided nothing (a user message between two continuations) leaves the armed continuation to run. The check reads the stored record from the primary (a replica that has not applied the newer decision yet cannot hide it) before the turn is queued, so a newer decision committed in the moment between that read and the turn starting is not caught by it. |
| belongs to an undeployed agent | Never run on it. Undeploy disables the agent's schedules, this one included, and a redeploy re-enables it; a fire in between fails (`undeployed`) and is retried, then dead-lettered. |
| is a group member's private conversation | A member's turn cannot continue itself (`group_member`): the group orchestrates its members' turns. |
| works for a discussion other people read | Not run (`shared_discussion`). The conversation was handed the work by a [discussion somebody besides its starter reads](group-conversations.md#discussions-other-people-take-part-in), or by one that no longer exists or whose participants nobody can name any more (its group was deleted, say); its next turn would be a private one of the starter. Decided when the turn asks and again when the schedule fires, since somebody can join in between; a continuation turn that is already queued by then still runs. A database that does not answer does not end the job: the turn's request is booked and decided at the fire, and a fire that cannot read the discussion runs nothing, fails and is retried with the schedule backoff, then dead-lettered. Also for the later turns of such a job, but not for a turn the user sends into the conversation themselves. If a handed-over turn and a later turn of the user's own decided the same continuation number, the later turns of either job count as the discussion's and stop: a continuation turn records only its number, so the two cannot be told apart. A discussion only its starter reads keeps its continuations. |

A continuation schedule cannot be fired by hand (`POST /schedulestore/schedules/{scheduleId}/fire`
answers `409`, the
MCP `fire_schedule_now` tool refuses it) and is never exported with its agent.

## Observing a job

- **The conversation** — every phase is a step: `GET /agents/{conversationId}?returnDetailed=true`
  shows `continuation:number`, `continuation:next` and `continuation:refused` on the steps.
- **The outbox record** — `pendingContinuation` on the stored conversation while its latest step
  decided to continue; once the recovery sweep has confirmed the schedule its `decidedAt` is gone.
- **Schedules** — the pending continuation is a schedule named `continuation-<conversationId>`,
  with its fire log (status, error, attempt) like any schedule. Spent continuations are pruned as the
  job runs: after a job only the last continuation's row is left, with its fire log.
- **The owner's event stream** — [`GET /me/events`](user-events.md) sends the conversation's owner
  `job.finished` when the last turn of a job ran (`state`: `done`, or why it stopped — `limit`,
  `cost_ceiling`, …) and `job.failed` when a continuation fire failed. Ids only. A schedule
  write that failed raises no `job.finished` while the recovery sweep will arm the stored decision
  (the sweep is on): the job is not over. With the sweep off, or with no stored decision it could
  arm, it raises `job.finished` with `schedule_failed` only once the store confirmed that no
  schedule row exists and the decision was retired. Nothing at all is raised when the row is
  there or its absence cannot be confirmed (a write that reported a failure may have landed, and
  that row can still fire), or when the decision cannot be retired.
- **Metrics** — `eddi_continuation_scheduled_total`, `eddi_continuation_run_total`,
  `eddi_continuation_refused_total{reason}`, `eddi_continuation_recovered_total` and
  `eddi_continuation_deferred_total`; see [Metrics](metrics.md#self-continuation-metrics).

## Waiting for an external operation

A long operation outside EDDI — a video render, a batch export — should not be polled inside a
turn: an `httpcalls` retry sleeps on the conversation's thread and caps each backoff at 30 seconds.
Until a turn can **park** on the operation (planned: the HITL pause machinery with a machine as
the resolver — a status poll bound to the pause, or a signed webhook that resolves it), poll from
continuation turns instead: one turn starts the operation and stores its id in a property, and
each following turn checks the status once and emits `CONTINUE_CONVERSATION` again until it is
done. Every check is a short, traced turn; `maxContinuations` bounds the number of checks and the
schedule poller checks for due continuations every `eddi.schedule.poll-interval` (15 s by default),
which does not guarantee a minimum delay between them: another node can pick a new continuation
up on its own next tick.

## See also

- [Conversations](conversations.md) — turns, the turn deadline, idempotent turns
- [Scheduled Execution & Heartbeats](scheduling.md) — the schedule machinery continuations use
- [Human-in-the-Loop](hitl.md) — pausing a turn for a human
- [Behavior Rules](behavior-rules.md) — routing on actions, properties and context
