## 🐛 fix(continuation): recover a decided-to-continue turn lost to a crash before arming (2026-11-07)

**Repo:** EDDI (`fix/1180-continuation-crash-recovery`) — resolves [#1180](https://github.com/labsai/EDDI/issues/1180)

### What changed and why

A turn that emits `CONTINUE_CONVERSATION` decides before its store and arms the
one-shot schedule after the commit. A node that died between the two — or a
schedule write that kept failing after its three retries — left a committed
`continuation:next` with no schedule, and the job silently stopped.
[`long-jobs.md`](../long-jobs.md) documented this as the one window not
recovered automatically. It now is, with an **outbox record plus a recovery
sweep** on the existing schedule machinery:

- **The outbox record.** `decide` leaves a `PendingContinuation` (number, the
  agent's `maxContinuations` and `continuationInput`, environment, `decidedAt`
  and a decision id that the step also stores as `continuation:decision`) on the
  memory, and the snapshot conversion writes it as the top-level
  `pendingContinuation` of the stored conversation — in the same document write
  as the step, on the append path and the full-replace path of both stores. It
  is derived from the current step on every write, so the next committed turn
  replaces or removes it. Only `decide` creates one: a record a cancel or an end
  removed stays removed when the same step is stored again, since rebuilding it
  from the step would hand the sweep a job that was stopped. The record is carried
  only while its decision id matches the step's, so an undo back to an earlier
  step that decided the same number never carries the undone turn's decision.
- **Deterministic schedule ids.** A continuation's schedule id is a name-based
  UUID of conversation, number and decision id, written through the new
  `IScheduleStore.createScheduleIfAbsent` (MongoDB unique `_id`, PostgreSQL
  `ON CONFLICT (id) DO NOTHING`). The turn's own arm, its retries and any number
  of sweeping nodes write one row between them. This also stops the arm's retry
  from writing a duplicate row when an attempt reported a failure but landed. A
  later decision of the same number (a turn that decides again before the
  continuation ran, e.g. after its fire found the conversation paused) gets a row
  of its own; the fire's once-only check still runs the number once. Keying the id
  on the number alone (the first version of this PR) let such a decision take the
  earlier one's row — still claimed by a fire about to complete — for its own, and
  needed a replace path comparing two nodes' clocks; both are gone.
- **The sweep** (`ContinuationRecoverySweep`, `@Scheduled`, every node, under a
  `leader.continuation-recovery` lease that only saves reads) reads records
  older than a grace period, oldest first and bounded, from a sparse
  (MongoDB) / partial expression (PostgreSQL) index over
  `pendingContinuation.sweepAt` that holds only unhandled records.
  `ConversationContinuations.recover` arms a missing schedule, leaves an
  existing one alone, never revives a conversation that is not READY, and
  withdraws its own row if the record was removed or replaced meanwhile. A
  candidate whose recovery fails is moved to the back of the queue in the store
  (its `sweepAt`, with a doubling backoff from 1 minute to 1 hour), so a record
  that fails on its own — a user id longer than PostgreSQL's 255-character
  schedule column, say — does not hold up the ones behind it, however many of
  them there are (see the review follow-up on 7c5f5e9da9c; the first versions
  held failures back in memory, up to a cap).
- **Handled, not removed.** For a READY conversation a sweep only *marks* a
  record handled (drops `decidedAt`, which takes it out of the index); it removes
  the record only of a candidate it reads as not READY. Otherwise only a cancel,
  an end or a newer turn removes or replaces it. That is what lets a sweep tell "the job was
  stopped" from "another sweep was faster" — the first design cleared the record
  on both and a concurrent sweep would have withdrawn the winner's row.
- **Cancel and end** (`disarm`) remove the record before deleting the
  schedules. A sweep that arms after the cancel deleted the rows finds the
  record gone when it confirms and deletes its own row (retried like the other
  writes); that compensation needs the sweep to keep running, so a node that
  stops between the insert and that delete leaves the row behind. A
  cancel of a job whose arm was lost answers `200 CANCELLED`, as for any job
  between two turns. `decide` now also refuses a turn already cancelled
  (`interrupted`) so its decision never reaches the store. The sweep's mark and
  removal match the decision id, so a later decision of the same number is never
  marked or removed in an earlier one's name. Removing the record
  is retried like the arm's write (three attempts), because a cancel between
  two turns leaves the conversation READY: a record left behind would be armed
  by the sweep. It is one round trip per store (`findOneAndUpdate` returning the
  record as it was; a locking CTE on PostgreSQL), since every end runs it. If it
  still fails, `disarm` reports `WITHDRAWAL_FAILED` and a cancel between two
  turns answers `500` (safe to repeat) instead of `200 CANCELLED`.
- **Indexes are built without blocking writes**: PostgreSQL `CREATE INDEX
  CONCURRENTLY` on a background thread under an advisory lock (INVALID builds
  dropped and rebuilt, like the audit ledger's late indexes), MongoDB on a
  background thread; both start with the first sweep. Until the index is valid the sweep
  reads nothing, so it never scans the collection. A PostgreSQL build that still
  fails after its three retries is started again by a later sweep, not only by a
  restart, so recovery comes back once the cause is gone.
- **`job.finished` on a failed write.** Main meanwhile raised `job.finished`
  with state `schedule_failed` when the arm's write failed, since that used to
  end the job. With the sweep on it no longer does, so the event is raised only
  when the sweep is switched off (or the decision could not be recorded) — and
  then only after the decision is retired, so a sweep switched on later cannot
  arm a job its owner was told had ended (a decision that cannot even be retired
  is not announced at all); otherwise the turn is left to the
  sweep and the job carries on.
  [`user-events.md`](../user-events.md) says so.
- **Configuration:** `eddi.continuation.recovery.enabled` (`true`),
  `.interval` (`60s`), `.grace-period` (`60s`), `.batch-size` (`100`) — in
  [`configuration-reference.md`](../configuration-reference.md).
- **Metric:** `eddi_continuation_recovered_total`, on the Full Metrics
  dashboard's continuation panel (k8s copy re-synced) and in
  [`metrics.md`](../metrics.md).
- **Platform Operator:** the prompt no longer tells admins that a missing
  schedule after `continuation:next` means a stopped job; it explains the sweep
  (operator revision bumped).

### A cancelled job is never recovered (review follow-up, 2026-12-01)

A recovery used to write its schedule enabled and due, then confirm the record and delete the
row if the record was gone. A cancel that ran before the insert therefore left a window in which
the poller could run the withdrawn continuation before the delete — and a failed delete or a
stopped node left the row armed for good. Now:

- `recover` writes the schedule **disabled** (`disabledReason = continuation-arming`), reads the
  record again (`IConversationMemoryStore.readPendingContinuation`, new, a projection by id) and
  enables the row only from that reason (`IScheduleStore.transitionDisabledSchedule`, new: one
  conditional write, never an insert, fire state untouched). A row it could not enable because a
  cancel took it drops the record. The record is marked handled only after the enable, so a
  recovery that stops in between leaves a disabled row the next sweep enables.
- `disarm` takes the row of the decision the record names **before** it removes the record: an
  insert-if-absent of a disabled `continuation-withdrawn` row, or a move of a recovery's
  `continuation-arming` row to that reason, plus every other `continuation-arming` row of the
  conversation (a recovery of an older decision a newer turn replaced); the delete by name then
  removes them. Whichever of the cancel's fence and the recovery's enable writes first decides. A
  fence the store keeps refusing makes the cancel report `WITHDRAWAL_FAILED`.
- `PostgresScheduleStore` now persists `disabled_reason` on insert, as MongoDB always did.

Left as before: a continuation already enabled before the cancel's fence can still be claimed
before the cancel's delete reaches it, as for any armed continuation; a delete by name that fails
leaves such a row; and a cross-node cancel of a turn in flight is not seen by that turn's own arm.
Closing those needs a fire-time admission check against a per-conversation withdrawal epoch that
every turn commit preserves on both backends — a follow-up.

### A superseded decision never drives a turn (review follow-up, 2026-12-04)

A newer turn could store a new decision after `recover` re-read the record but before it enabled
the row; the sweep then deleted the row it had just enabled, but a poller could claim it first, or
a failed delete left it runnable. `ContinuationFireHandler` now compares the schedule's
`continuationDecision` with the stored `pendingContinuation` before it runs the turn and refuses a
schedule whose decision a newer one replaced (`superseded`, counted in
`eddi_continuation_refused_total`), whatever the sweep's ordering. A record that a turn removed
without deciding again, and a schedule or record without a decision id, are not fenced. The check
runs before the turn is queued, outside the conversation lease, so a newer decision committed in
that moment is not caught by it. Tests: the `Superseded` group of `ContinuationFireHandlerTest`.

### A recovered chain keeps the owner's USE re-check (security follow-up, 2026-12-05)

Main's #1396 re-checks a continuation's owner for `USE` at every fire and exempts a schedule that
carries no `bookedByAdmin` marker, which it reads as a chain booked before the marker existed. The
schedules `recover` wrote carried no marker, so every recovered chain escaped the re-check: an
owner whose access was revoked kept a recovered job running. The deciding turn now records the
chain's booking in the outbox record — `PendingContinuation.booking`: `admin`, `person` or
`channel`, classified by the same `bookedByAdmin(step, owner)` the arm uses — and every writer of a
decision's row (the arm, a recovery, a cancel's fence) stamps the marker through the one
`schedule(...)` builder, so the arm and a recovery of the same decision write the same marker.
`recoveredBookedByAdmin` fails safe: `admin` becomes `true`; `channel` stays unmarked (exempt, as
#1396 exempts channel chains) only while the conversation's owner is a `slack:`/`email:`/
`email-anon:`/`webhook:` user; everything else — `person`, a record written before the field
existed, an unknown value — becomes `false` and is re-checked. One deliberate difference from the
turn's own arm: a recovered link of a person's chain booked before #1396's marker is re-checked
(the turn's arm would have left it unmarked). The field round-trips through both stores (MongoDB
reads the record by hand in `pendingContinuationOf`, PostgreSQL through Jackson).

Tests: the `RecoveredBooking` group of `ConversationContinuationsTest` (classification at decide,
the marker of each recovered booking, arm/recovery parity); `ContinuationFireHandlerTest` feeds the
schedule the real `recover` writes into a fire — a revoked owner's recovered chain and a recovered
record without a booking are refused (`access_revoked`), a recovered administrator's chain is
admitted and hands its marker on; `PendingContinuationStoreParityTest.bookingRoundTrips` reads the
booking back through the loader, the sweep's query, the fence's read and after a mark, on MongoDB
and PostgreSQL. Docs: [`long-jobs.md`](../long-jobs.md), [`scheduling.md`](../scheduling.md).

### Review follow-up (2026-12-05)

- **No descriptor, no recovery.** A start turn stores the conversation, with its
  decision, before the descriptor; a node that stopped in between left a record the
  sweep armed in a conversation that records no owner. `recover` now requires the
  live descriptor and otherwise drops the record (new outcome `NO_DESCRIPTOR`); a
  descriptor store that fails throws, so the record waits for the next pass.
- **The arm finishes a recovery's row.** When the turn's own arm finds its
  decision's row already there, it enables a recovery's `continuation-arming` row
  itself, under the recovery's rule (the record still names the decision, and only
  from `continuation-arming`), and reports `true` only for a row that can fire. A
  row a cancel fenced or deleted is never armed.
- **Cancel counts.** A decided record the cancel's fence read as unhandled counts as
  withdrawn, even when a recovery removed it before the cancel's own clear. A cancel
  that finds a settled READY turn still registered no longer confirms a withdrawal
  that failed (`ConversationHitlService`).
- **Primary read.** MongoDB's `readPendingContinuation` reads from the primary: the
  client reads `nearest`, and a lagging secondary could show a record already
  removed. It also reuses `conversationStateOrNull`.
- **Docs.** `long-jobs.md` splits the "newer turn" row of the recovery table and
  states that a newer turn retires an unarmed decision (an armed one still runs);
  `metrics.md` no longer lists `superseded` as ending the job.

### A superseded fire waits for the newer decision to be armed (review follow-up, 2026-12-05)

The `superseded` refusal above introduced a regression against main: decision A armed; a user turn
decides B and its node dies before B is armed; A fires and is refused `superseded`; an ordinary
turn then retires B's record before the sweep's grace period ends. Neither ran; on main, A would
have. A fire whose decision a newer one replaced is now retired only once the newer decision is
confirmed armed, and otherwise **deferred**:

- `ConversationContinuations.supersession` answers `RETIRE` when the newer record is marked handled
  (a recovery marks it only after it enabled the row while the record still named the decision) or
  when a cancel fenced its row (`continuation-withdrawn`); `DEFER` while the newer decision is
  younger than `grace-period + 2 × interval` (the grace period alone with the sweep off); past that,
  `RETIRE` if its row exists and is not a recovery's unfinished `continuation-arming` row, else `RUN`.
  An enabled row alone does not retire: `recover` deletes a row it enabled when a turn took the
  record before its mark, which is the race the second CodeRabbit thread describes.
- `ContinuationFireHandler` returns `SKIPPED` for a deferral, after the ended/paused and owner `USE`
  checks (those still stop it); a later fire that finds the newer record gone runs A as on main,
  subject to every existing check, and the number's once-only marker still runs it once.
- `SchedulePollerService.onFireSkipped` re-arms a skipped continuation one-shot
  `DEFER_INTERVAL` (30 s) later with `markSkipped`, like a HITL timeout, without counting a failure;
  before, a skipped one-shot fell into the retry ladder and dead-lettered. The write is fenced on the
  claim, so a cancel that deleted the row meanwhile wins.
- New counter `eddi_continuation_deferred_total` (docs and both dashboards). No new persisted
  field: the bound uses the newer record's existing `decidedAt`.

Tests: the `Deferred` group of `ContinuationFireHandlerTest` (the four-step scenario ends with A
running once; A retired once B is handled, or past the bound when B's row exists; A runs past the
bound when B never armed or only has a recovery's disabled row; a fenced B retires A at once; ended
and paused conversations stop A; an unreadable row fails the fire; the bound follows the sweep
config); `SchedulePollerServiceTest.poll_deferredContinuation_isReArmedShortly_neverRetried`.
Docs: [`long-jobs.md`](../long-jobs.md), [`metrics.md`](../metrics.md).

### Review follow-up after merging main (2026-12-06)

The full CodeRabbit review on `a2154117b4`:

- **Supersession past the bound.** With the sweep on, an enabled row of a newer decision whose
  record is not marked handled no longer retires the older fire: it keeps deferring at any age. A
  recovery may be between its enable and its mark, and deletes the row when an ordinary turn takes
  the record in that moment; retiring the older one on that row left neither schedule. The wait
  ends when the sweep marks the record (its next pass), when the newer row fires (the older one is
  then a `duplicate`), when the recovery deletes it (the older one then runs), when the poller
  dead-letters the newer row (retired), or with a cancel. With
  the sweep off nothing takes an armed row back but a cancel, so the old rule stays. The default
  bound is 3 minutes (60 s grace plus two 60 s passes); the docs said 4.
- **Recovery fairness.** A failed candidate is remembered past its backoff, until it recovers or
  leaves the index, and never takes a slot from a candidate not tried yet; after its backoff it is
  retried only with the slots the untried ones leave, the longest waiting first. Before, a sweep
  interval longer than the backoff, or two failing records taking turns, starved the records behind
  them at `batch-size=1`. A remembered failure the read shows gone is forgotten. The read limit is
  computed in `long` and saturates, so a huge `batch-size` cannot wrap negative.
- **Recovery re-checks READY** on its re-read: a conversation that left READY since the sweep's read
  is not revived, and loses the record as in the first check.
- **Recovery withdraws only its own disabled row.** A row the sweep wrote, but must not enable, is
  moved from `continuation-arming` to `continuation-withdrawn` and deleted only if that conditional
  write went through. A row the turn's own arm enabled meanwhile is armed and is kept when a later
  turn takes the record. Before, an earlier successful insert was taken as ownership and the enabled
  row was deleted.
- **Primary reads of the schedule.** `IScheduleStore.readScheduleFromPrimary` (MongoDB reads the
  primary; PostgreSQL answers like `readSchedule`) backs every "withdrawn or gone" decision:
  `recover`, `supersession` and the arm's existing-row check. A lagging secondary could report a row
  another worker had just enabled as missing.
- **The start turn is in flight** from its store until its continuation is armed, so a cancel (or an
  end, or an erasure) that reaches a conversation whose descriptor exists raises its flag and
  `armIfDecided` arms nothing. Before, the cancel withdrew the stored decision and answered
  `CANCELLED`, and the start turn's arm inserted the schedule right after.
- **A disconnect cancel whose withdrawal failed** (`cancelLocalTurn`) throws
  `ResourceStoreException` like the other cancel paths, and the disconnect worker logs it, instead of
  answering `CANCELLED`.
- **The PostgreSQL index build** discards its connection (`Connection.abort`) when the advisory
  unlock fails or finds no lock, instead of returning a session that still holds the lock to the
  pool, and the build's own error stays the one that propagates.
- **Docs**: `long-jobs.md` (the bound and the past-the-bound rule), `metrics.md` and both dashboards
  (`deferred` means "not yet confirmed armed", and a steady rate does not prove decisions went
  unarmed).

Tests: `ContinuationRecoverySweepTest` (`intervalLongerThanTheBackoff`,
`twoFailingRecordsTakingTurns`, `departedFailureIsForgotten`, `largeBatchDoesNotOverflowTheReadLimit`),
`ConversationContinuationsTest.Recover` (`rowTheTurnArmedMeanwhileIsKept`,
`leftReadyBeforeTheEnable`), `ContinuationFireHandlerTest.Deferred`
(`pastTheBoundAnUnconfirmedRowDefers`, `pastTheBoundADeadLetteredNewerRowRetires`,
`pastTheBoundAnArmedNewerDecisionRetiresWithTheSweepOff`),
`MongoScheduleStoreTest.readScheduleFromPrimary_readsThePrimary`,
`ConversationHitlServiceCancelTest.turnBoundCancelWithAFailedWithdrawalIsNotConfirmed`,
`ConversationServiceHealthStartTest.startTurnIsCancellableUntilItsArm` and three
`PostgresConversationMemoryStoreUnitTest.indexBuild_*` tests.

### Known limit tracked in #1580 (2026-12-06)

A cancel clears `pendingContinuation` without moving `_rev` or `_fence`, so a full write of a
snapshot loaded before the cancel — `ScheduleFireExecutor.carryProperties`, or
`ConversationStepRunner.clearOwedMarkers`'s same-revision conditional re-store — can restore the
withdrawn record, and the sweep can arm it. The fix is a store contract on both backends (the
withdrawal moves the revision, or a withdrawn-decision tombstone that full writes keep); by
maintainer decision it is tracked in [#1580](https://github.com/labsai/EDDI/issues/1580) and this
PR merges without it. `long-jobs.md` names the limit.

### Second known limit folded into #1580 (2026-12-07)

The stale-recovery race left open in the follow-up below is now also tracked in
[#1580](https://github.com/labsai/EDDI/issues/1580), by maintainer decision. Two recoveries of one
decision overlap (a sweep running past its leader lease); the first rechecks the record and stalls;
a cancel fences, clears the record and deletes by name; the second, which read the record before
the cancel, inserts a fresh `continuation-arming` row under the same deterministic id; the first's
conditional enable (`transitionDisabledSchedule` from `continuation-arming`) then enables it, and the
second's `withdrawUnenabled` misses it. The fire finds no record, is not fenced, and runs after the
cancel answered `CANCELLED`. No local fix was taken: taking the row back after the enable is the
rollback 761697311e removed, and a per-attempt token on the arming row touches every reader of the
reason and breaks rolling updates. The enable never consults the conversation, so only withdrawal
evidence that survives the delete by name and is checked at enable, claim or fire time closes it,
which is #1580's per-conversation epoch; the issue now lists this as an acceptance criterion.
`long-jobs.md` names it in the **Known limit** paragraph. No code change.

Merging `main` again: #1607 shortened the Operator prompt's quick-reference block, so this PR's
self-continuation additions (the recovery sweep, and how to read a missing schedule) are folded
into main's shorter wording; operator revision 94.

### Review follow-up: the recovery keeps a row it enabled (2026-12-06)

- **A recovery no longer takes back a row it enabled when its mark misses** (`ConversationContinuations.recover`).
  The mark misses when a turn or a cancel took the record between the enable and the mark. Deleting the row
  there lost the job twice over. A row the poller had already claimed lost its retry when its turn failed.
  And with two overlapping recoveries, one confirmed the row (so the older decision retired), an ordinary
  turn took the record, and the other's missed mark deleted the confirmed row, leaving nothing to run. The
  row now stays armed, as any armed continuation does when a later turn takes the record, and its fire
  decides (deferred, `superseded`, run or `duplicate`). This reverses the earlier "kept for cancel safety"
  choice: a cancel's own delete by name already removes the row, because the row exists before the
  cancel clears the record. The delete only mattered when the cancel's delete by name failed, which leaves
  every other armed row behind too, as on `main`. `recover` now returns `RECOVERED` for that case.
- **A dead-lettered newer row retires the older fire at any age**, inside the defer bound too
  (`supersession`), instead of re-arming it every 30 s until the bound passes.
- **An existing row is read before the outbox** (`armExistingRow`). With the sweep off, a write that landed
  but reported a failure and then met a failing outbox read was retired and announced as
  `job.finished`/`schedule_failed` although its enabled row would still fire. A row that can fire now counts
  as armed without the outbox read. When the row's state cannot be read, the job is neither retired nor
  announced.
- **A continuation turn checks its number on the first build too** (`ConversationService`), not only when it
  is rebuilt over a newer document. The fire's own check reads the conversation before the turn is queued,
  so a delivery that loaded the conversation after another one's commit ran the number again. The fire
  handler answers that refusal as `duplicate` instead of a failed fire.
- **The descriptor check reads the primary** (`IConversationDescriptorStore.readDescriptorFromPrimary`,
  `DescriptorStore`). On MongoDB, a lagging nearest member's miss made the sweep drop a decision whose
  descriptor existed.
- **The PostgreSQL index build discards its session when taking the lock throws** (`PostgresConversationMemoryStore`).
  The server may have granted the lock before the answer failed, and the pooled session would keep it.
- **A cancel that interrupts a running turn is not confirmed when the withdrawal failed**
  (`ConversationHitlService`). It still audits, notifies and clears the bookmark, then throws as the other
  cancel branches do.
- Tests: `ConversationContinuationsTest` (`enabledThenRecordTakenStaysArmed`,
  `aConfirmedRowSurvivesTheOtherRecoverysMissedMark`, `landedWriteCountsWithoutTheOutboxRead`,
  `existingRowOfUnknownStateIsNotAnnounced`, `descriptorReadFromThePrimary`), `ContinuationFireHandlerTest`
  (`insideTheBoundADeadLetteredNewerRowRetires`, `refusedOnItsFirstBuildIsADuplicate`),
  `ConversationServiceContinuationTest.firstBuildRefusesANumberThatRan`,
  `DescriptorStoreTest.readDescriptorFromPrimaryReadsThePrimary`,
  `ConversationHitlServiceCancelTest.interruptedTurnWithAFailedWithdrawalIsNotConfirmed`,
  `PostgresConversationMemoryStoreUnitTest.indexBuild_lockAcquisitionThatThrowsDiscardsTheSessionAndRethrows`.

### Review follow-up on 761697311e (2026-12-07)

- **The supersession fence reads the stored decision from the primary** (`ContinuationFireHandler`,
  through `readPendingContinuation`). It used the snapshot, which on MongoDB may come from a lagging
  member: a stale record naming decision A let A's fire run past a committed decision B, and retired
  B's own fire. The snapshot still serves the other checks. A schedule without a decision id, which is
  never fenced, costs no extra read.
- **A recovery's own takeback is no cancel** (`ConversationContinuations.DISABLED_ABANDONED`,
  `continuation-abandoned`). A recovery that finds the record moved on moves its never-enabled row to
  this reason before it deletes it, instead of to `continuation-withdrawn`. An older fire waiting
  behind that decision read the withdrawn reason as a cancel and retired, so neither decision ran.
  It now reads the abandoned row as never armed: it waits inside the bound and runs past it. A cancel's
  fence still writes `continuation-withdrawn` and still retires it. The arm and a second recovery read
  an abandoned row as not fireable, like a withdrawn one. During a rolling update, a node without this
  change reads the (short-lived) abandoned row as armed.
- **A cancel whose final delete fails reports a failed withdrawal** (`disarm`) when the count found a row
  that can still fire, or could not be taken. It used to answer `0`, which the cancel endpoint turned into
  "nothing to cancel". A count that confirmed nothing can fire still reports `0`, or `1` for a lost arm's
  withdrawn decision, as on the success path.
- **A failed schedule write is announced as `job.finished` only when no row exists** (`armIfDecided`, sweep
  off). A write that committed and then reported a failure on every attempt left an enabled row the arm
  never saw. The arm now reads the row from the primary first. When the row exists, or its state cannot
  be read, the decision is neither retired nor announced.
- **The PostgreSQL index worker releases its flag on every unsuccessful exit** (`PostgresConversationMemoryStore`).
  An unchecked exception escaped the retry loop with `indexBuildStarted` still set, so no later sweep
  started another build. A `finally` block now clears it, keeping the retry delays and interrupt handling.
- **Docs** (`long-jobs.md`): the `superseded` paragraph names the outcomes where the older continuation
  runs. The "sweeps only mark" rule names the descriptor-less READY conversation the sweep removes.
  A cancel whose delete fails answers `500`. The abandoned reason is documented.
- Left open: a stale recovery can enable a row that a second, overlapping recovery inserted after a cancel
  completed. Fixing it needs a per-attempt identity on the arming row, or #1580's per-conversation epoch.
- Tests: `ContinuationFireHandlerTest` (`newerDecisionIsReadFromThePrimary`,
  `currentDecisionRunsDespiteALaggingSnapshot`, `noPrimaryReadWithoutADecisionId`,
  `aRecoveryAbandonedNewerRowIsNoCancel`), `ConversationContinuationsTest` (`disarm`,
  `disarmWithAFailedDelete`, `disarmWithAFailedDeleteCountsTheLostArm`, `storeFailureWithALandedRowIsNotAnnounced`,
  `storeFailureWithAnUnreadableRowIsNotAnnounced`, `abandonedByAnotherRecoveryBetweenCheckAndEnable`, the
  recovery takeback tests now expect `continuation-abandoned`), `PendingContinuationStoreParityTest`
  (`cancelBeforeRecoveryInsertNeverFires`), `PostgresConversationMemoryStoreUnitTest`
  (`indexBuild_aRuntimeFailureLetsTheNextSweepStartAnotherBuild`, and the lock probe's statement and
  answer are verified closed).

### Review follow-up on 9c2c534185 (2026-12-07)

- **A cancel of a running turn waits for the turn's continuation write** (`ConversationService.awaitContinuationCommit`,
  `IConversationMemory.continuationCommitLock`, `ConversationStepRunner`, `ConversationHitlService`). A cancel that
  landed after the turn's decision but before its READY write found nothing stored, answered `CANCELLED`, and the
  decision was stored right after; only the turn's own post-commit clear kept the sweep from arming it, and a clear
  that failed, or a node that stopped first, did not. A say turn (and a resume) now holds a per-turn lock from its
  decision until its write has landed, and every cancel that raises a running turn's flag takes and releases it
  before it withdraws: the turn either decides after the flag and stores nothing, or its decision is stored when
  the withdrawal looks. The wait is bounded (1 s); past it the cancel still withdraws, then answers `500`, safe to
  repeat. A cancel from another node waits on the turn's node (`ClusterControlHandlers`, reply field `settled`; a
  node without it counts as settled). `cancelLocalTurn` waits inside its map lock: the turn takes no lock of that
  map while it holds its commit lock, and the wait is bounded either way.
- **No descriptor is no reason to drop a decision** (`ConversationContinuations.recover`, new outcome
  `Recovery.AWAITING_DESCRIPTOR`). A start turn stores the conversation and its decision before it writes the
  descriptor; a sweep that read a primary miss while the start stalled in between removed the record, and if the
  start then wrote the descriptor and stopped before its arm, the job was lost. A miss now arms nothing and removes
  nothing; the sweep holds the candidate back like a failure, and arms it once the descriptor exists. Only a
  deleted descriptor (archived in the history, and still missing on a second primary read) removes the record
  (`NO_DESCRIPTOR`). A start whose descriptor write fails tries to discard the conversation, record and all (the
  clean-up is attempted, not guaranteed; see the 24-hour limit in the next section).
- **The pending-schedule count reads the primary** (`MongoScheduleStore.countPendingSchedulesByName`). A cancel
  whose delete by name failed reads a count of 0 as "nothing left that can fire"; a lagging member that had not
  applied an enable answered 0, and the cancel reported a withdrawal while the row could still fire. PostgreSQL
  reads one database and needs no change.
- **Docs** (`long-jobs.md`): the manual build of the PostgreSQL sweep index (`idx_conv_pending_continuation`), the
  validity check and the drop of an invalid index, and that the sweep returns nothing until the index is valid; the
  descriptor rows of the recovery table; the wait of a cancel that reaches a running turn.
- Tests: `ConversationContinuationsTest` (`noDescriptorYet`, `startStalledBeforeItsDescriptorAndStoppedBeforeItsArm`,
  `deletedDescriptor`, `descriptorWrittenBetweenTheReads`), `ContinuationRecoverySweepTest.candidateAwaitingItsDescriptorDoesNotStarveTheRest`,
  `ConversationHitlServiceCancelTest` (`cancelWaitsForTheTurnsContinuationWrite`, `cancelOfATurnStillWritingIsNotConfirmed`,
  `remoteCancelOfATurnStillWritingIsNotConfirmed`), `ConversationServiceContinuationTest` (`commitLockHeldThroughTheWrite`,
  `commitLockReleasedWhenTheWriteFails`), `MongoScheduleStoreTest.countPendingSchedulesByName_readsThePrimary`,
  `PostgresConversationMemoryStoreUnitTest.indexBuild_aRuntimeFailureLetsTheNextSweepStartAnotherBuild` (the probe's
  statement and answer are closed on both builds).

### Review follow-up on 7c5f5e9da9c (2026-12-08)

- **The sweep's queue lives in the store, not in memory** (`ContinuationRecoverySweep`, `PendingContinuation`
  `sweepAt`/`sweepAttempts`, `IConversationMemoryStore.deferPendingContinuation`, both stores). The in-memory
  holdback (ten minutes, at most 1,000 remembered candidates per node) bounded memory but not progress: with more
  than that many records waiting for a descriptor or failing on their own, the read reached no further and a
  recoverable decision behind them was never tried. The index is now ordered by the record's `sweepAt` (the decision
  time when the turn stores it), and a record the sweep cannot settle — a failed recovery, no descriptor yet, a
  record that cannot be read — is moved to the back of the queue with a narrow conditional update (neither the
  revision nor the fence moves; only while the record still stands where the sweep read it): 1 minute after the
  first try, doubling, at most 1 hour — each plus the grace period, which applies to the new place too. A record is reached after at most `ceil(records ahead / batch-size)` passes,
  whatever fails ahead of it. `FAILURE_BACKOFF` and `MAX_BACKED_OFF` are gone. The indexes are new names
  (`idx_pending_continuation_sweep` on MongoDB, on PostgreSQL first `idx_conv_pending_continuation_sweep`, renamed in
  the next follow-up), because
  `IF NOT EXISTS` would keep the `decidedAt` definition an earlier build of this branch created.
- **A decision whose descriptor never appears is dropped after 24 hours** (`ConversationContinuations.recover`,
  `DESCRIPTOR_WAIT_LIMIT`). This reverses the "no age-based drop" of the previous follow-up: a start that has not
  written its descriptor a day after the decision stopped in between, and nothing can arm a conversation without an
  owner. Such records (including one left behind when `createDescriptorOrDiscard` could not discard the memory
  either) would otherwise stay in the queue forever — the retention job starts from ended conversations and never
  reaches them. Logged at WARN, counted as `NO_DESCRIPTOR`.
- **A cancel whose lease was lost withdraws only its own turn's decision** (`ConversationHitlService.cancelLocalTurn`,
  `ConversationService.disarmOwnDecision`, `ConversationContinuations.disarmDecision`). The lease is read after the
  wait for the turn's write, not before it. While it is held, the withdrawal stays by conversation (no other node can
  hold the conversation, so nothing newer exists); once it is lost, a successor may have stored and armed its own
  decision, so only the decision this turn holds is withdrawn: its row fenced and deleted by its id, its record
  removed only while it still names it. Before, a lost lease withdrew nothing, and a lease lost during the wait still
  withdrew by conversation.
- **An `IN_PROGRESS` cancel is not confirmed while the turn's write is unsettled** (`ConversationHitlService`). The
  state still moves to `EXECUTION_INTERRUPTED`, but past the 1 s wait the caller gets `500`, as the other branches
  already answered, and a repeat withdraws the stored decision.
- **The continuation commit lock is taken unconditionally** (`ConversationStepRunner`, `ConversationHitlService`): a
  memory without one gets a lock of its own, so the lock and its `finally` unlock pair up (CodeQL "unreleased lock").
- Tests: `ContinuationRecoverySweepTest` (rewritten around a queue fake: `recoverableDecisionBehindManyDescriptorMisses`
  with 1,100 misses ahead and batch 100, `oneOwnersFailuresDoNotStarveAnother`, `failingRecordWaitsOutItsBackoff`,
  `unreadableRecordIsMovedBack`, `failedMoveDoesNotStopThePass`, `backoffDoublesUpToItsCap`),
  `ConversationContinuationsTest` (`disarmDecision*`, `descriptorThatNeverAppearsIsDroppedAfterTheLimit`),
  `ConversationHitlServiceCancelTest` (`inProgressCancelOfATurnStillWritingIsNotConfirmed`,
  `leaseLostDuringTheWaitScopesTheWithdrawal`, `turnBoundCancelOfALeaseLostTurnWithdrawsOnlyItsOwnDecision`,
  `failedScopedWithdrawalIsNotConfirmed`).

### Review follow-up on b6a7da242b (2026-12-08)

- **A start may publish its descriptor only within 12 hours of its decision** (`ConversationContinuations.DESCRIPTOR_PUBLISH_LIMIT`,
  `descriptorWindowClosed`, `ConversationService.createDescriptorOrDiscard`). The sweep drops a decision without a
  descriptor after 24 hours; a start that stalled past that, then wrote its descriptor and stopped before its own arm,
  would have left a job nothing could recover. A start whose decision is older than half the wait limit now discards
  the conversation instead of publishing it, so a dropped decision's descriptor can only appear if that single
  descriptor write itself took more than twelve hours.
- **An unanswered cancel signal is not a settled turn** (`ConversationService.InFlightSignal.UNANSWERED`,
  `ConversationHitlService.cancelConversation`). When a node holds the conversation but does not answer the cancel
  RPC, a turn may be running there and store a decision after the withdrawal. The cancel no longer confirms in that
  case: it answers `500` (safe to repeat) whether it moved the stored state or not, instead of `CANCELLED` or
  "nothing to cancel". A node that answered "nothing runs here" still counts as settled.
- **The arm's late cleanup withdraws only its own decision** (`ConversationContinuations.armIfDecided`). An arm
  whose flag went up while it wrote the schedule — a cancel, or a lost lease — withdrew by conversation; after a
  lease loss that could remove a newer holder's record and schedule. It now uses `disarmDecision` with the decision
  it armed.
- **PostgreSQL: a malformed `sweepAt` cannot break the sweep's index** (`PostgresConversationMemoryStore`). The index
  expression was a `::bigint` cast, so one record with a non-numeric `sweepAt` failed the index build — and every
  sweep read, for every conversation — or refused that row's writes. The expression is now a `CASE` over
  `jsonb_typeof` with a `numeric` cast, which yields `NULL` instead (such a record is out of the sweep's reach, as on
  MongoDB). New index name `idx_conv_pending_continuation_queue`, because `IF NOT EXISTS` would keep the earlier
  definition.
- **Writing the same decision again keeps its queue place** (`IConversationMemoryStore.carryQueuePlace`, called by
  both stores' snapshot writes). A move back does not move the revision, so a later write from a copy loaded before
  it (the re-store that clears owed long-term markers) put the old `sweepAt`/`sweepAttempts` back. Before such a
  write the stores now copy the stored place into the snapshot when the stored record names the same decision and
  stands later. Not atomic with the write: a move that lands in between costs that record one early attempt.
- **Docs** (`long-jobs.md`): retries are due after backoff plus grace period (about 2, 3, 5, 9 … 61 minutes); the
  engine retires a decision and sends `job.finished` (`schedule_failed`) only once the store confirmed no schedule
  row exists; the new PostgreSQL index name and DDL; the 12-hour publish limit; the `500` for a holding node that does
  not answer, and the arm's scoped late cleanup. `hitl.md`: when a full cancel answers `500`.
- Tests: `ConversationHitlServiceCancelTest.unansweredRemoteSignalIsNotConfirmed`; the lease-race and the
  wait tests now use a checkpoint (a thread queued on the commit lock) instead of sleeps;
  `ConversationContinuationsTest` (`cancelledWhileArming` scoped to the decision's row,
  `descriptorPublishWindowIsHalfTheWaitLimit`); `PendingContinuationStoreParityTest`
  (`rewriteKeepsTheQueuePlace` on both stores, `malformedQueuePlaceDoesNotBlockPostgresRecovery`).

### Tests

- `ConversationContinuationsTest` — new `Outbox` and `Recover` groups: the record
  is written, round-trips the snapshot, follows the current step and is dropped
  by the next one; derived ids; cancel paths clear the record; `recover` arms a
  missing schedule once, leaves an armed one alone, never revives ENDED / paused,
  withdraws when superseded, never withdraws a row it did not write; two
  concurrent sweeps write one row and both keep it.
- `ContinuationRecoverySweepTest` — grace period, batch bound, lease, failures.
- `ConversationContinuationIT` (MongoDB and PostgreSQL) — a crash between commit
  and arm is recovered exactly once and the job runs to its cap; an armed
  continuation is untouched; an ended conversation (narrow end and API end) is
  not revived; a cancel of a lost arm stops the job; four concurrent sweeps
  against the real stores write one schedule. The record is read back through
  the real store loaders.
- `PendingContinuationStoreParityTest` (MongoDB and PostgreSQL) — a cancel between the sweep's
  read and its insert, with the compensating delete failing: the row is neither selected by
  `findDueSchedules` nor claimable; a cancel between the recovery's check and its enable, with
  the cancel's own delete failing: the row stays `continuation-withdrawn` and unclaimable; a
  recovery stopped before its enable is finished by the next sweep; `transitionDisabledSchedule`
  preconditions.

**Files:** [`ConversationContinuations.java`](../../src/main/java/ai/labs/eddi/engine/continuation/ConversationContinuations.java),
[`ContinuationFireHandler.java`](../../src/main/java/ai/labs/eddi/engine/continuation/ContinuationFireHandler.java),
[`ContinuationRecoverySweep.java`](../../src/main/java/ai/labs/eddi/engine/continuation/ContinuationRecoverySweep.java),
[`ConversationHitlService.java`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationHitlService.java),
[`PendingContinuation.java`](../../src/main/java/ai/labs/eddi/engine/memory/model/PendingContinuation.java),
[`ConversationMemoryStore.java`](../../src/main/java/ai/labs/eddi/engine/memory/ConversationMemoryStore.java),
[`PostgresConversationMemoryStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresConversationMemoryStore.java),
[`MongoScheduleStore.java`](../../src/main/java/ai/labs/eddi/engine/schedule/mongo/MongoScheduleStore.java),
[`IScheduleStore.java`](../../src/main/java/ai/labs/eddi/engine/schedule/IScheduleStore.java),
[`ConversationService.java`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationService.java),
[`PostgresScheduleStore.java`](../../src/main/java/ai/labs/eddi/datastore/postgres/PostgresScheduleStore.java),
[`DescriptorStore.java`](../../src/main/java/ai/labs/eddi/datastore/DescriptorStore.java),
[`IConversationDescriptorStore.java`](../../src/main/java/ai/labs/eddi/engine/memory/descriptor/IConversationDescriptorStore.java),
[`ConversationStepRunner.java`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationStepRunner.java),
[`ClusterControlHandlers.java`](../../src/main/java/ai/labs/eddi/engine/internal/ClusterControlHandlers.java),
[`IConversationMemory.java`](../../src/main/java/ai/labs/eddi/engine/memory/IConversationMemory.java),
[`ConversationMemory.java`](../../src/main/java/ai/labs/eddi/engine/memory/ConversationMemory.java),
[`long-jobs.md`](../long-jobs.md),
[`metrics.md`](../metrics.md)

```decision-log
| 2026-11-07 | Continuation crash recovery is an outbox record on the conversation document plus a bounded, indexed sweep, with deterministic schedule ids for idempotency | #1180: a crash between commit and arm stopped the job | A single store transaction across conversation and schedule (no cross-collection transaction on MongoDB standalone; two stores); scanning steps for continuation:next (unbounded); clearing the record from the sweep (a concurrent sweep would withdraw the winner's row) |
```
