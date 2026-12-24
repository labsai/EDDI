## fix(continuation): a cancelled job no longer comes back (2026-12-23)

**Repo:** EDDI (`fix/continuation-epoch-and-groups`)

Closes #1580. A cancel deleted the job's schedules and its outbox record and left nothing that said so. A write that
re-stored a copy of the conversation loaded before the cancel put the record back, and an overlapping recovery could
write and enable the schedule again; the job then carried on although the cancel had answered `CANCELLED`.

### What changed and why

- **The withdrawal is stored.** A cancel, or the end of a conversation, writes `continuationWithdrawal`
  (`{epoch, version, withdrawn}`) into the conversation document, in one atomic update with the removal of the record
  (`IConversationMemoryStore.withdrawContinuations`, MongoDB and PostgreSQL). Decisions and schedules carry the epoch
  their turn loaded; a lower one than the stored epoch is withdrawn.
- **A turn takes the epoch over when it starts,** not when it was admitted, so a message that was queued while an
  earlier turn was cancelled keeps the job it starts. A cancel that lands while the turn runs still outdates it.
- **A continuation turn that starts during the cancel** is stopped as well: the turn asks for the withdrawal once it is
  registered, and the cancel looks for a registered turn again once the withdrawal is written. Only a turn whose own
  continuation was withdrawn is stopped, and only on the node that takes the cancel.
- **Not shown to readers.** The raw conversation log and the full approval status leave `continuationWithdrawal` out.
- **A cancel deletes by id, not by name.** It deletes the schedules that were there before the withdrawal was
  recorded, in any state and with or without an epoch, plus any the stored withdrawal covers. A queued message that
  takes the new epoch and arms a job while the cancel is still deleting keeps that job's schedule, and it is not
  counted as cancelled. The end of a conversation and a user's erasure still delete everything. No store change.
  A schedule row that cannot be decoded is no longer removed by a cancel; the end of the conversation removes it.
  The cancel reads every row of the conversation, not the first 100, so none without an epoch is left behind.
- **Every write keeps it.** The full replace, the replace guarded by the state and the append keep the stored
  withdrawal and leave out a pending decision it covers. The write itself succeeds: a cancel moves neither the revision
  nor the fence, so it never fails a turn in flight.
- **Scoped to the org,** like every other statement on the conversations: recording a withdrawal, reading it, and the
  re-read a write makes after missing all carry the bound org (merged with `main`, organizations Phase 1).
- **It is asked at every step to a run:** after the turn's own arm, before and after the recovery sweep enables a
  schedule, at fire time, and once more when the queued turn is about to start. Refused fires count as
  `eddi_continuation_refused_total{reason="withdrawn"}`.
- **Single decisions and older data by id.** A decision withdrawn alone (a turn that lost its lease), and records and
  schedules written before this change, carry no usable epoch; the latest 32 such ids are remembered per conversation.

### Design decisions

- An epoch plus a bounded list of ids, rather than either alone: the epoch covers any number of decisions, including
  ones the cancel never saw, but cannot name one decision or a schedule written before it existed.
- The epoch is at least the wall clock, so it keeps growing after a node that does not know the field dropped it.
- **Rolling update:** an older node fires without asking and may drop the field when it writes. The protection is
  complete once every node runs this version. Nothing has to be migrated; jobs already armed run on.

See [Long jobs](../long-jobs.md#crash-recovery).

## fix(groups): VERIFY verdicts are matched by task id (2026-12-23)

**Repo:** EDDI (`fix/continuation-epoch-and-groups`)

Closes #1578. The built-in VERIFY prompt now shows each task's id and asks for it back, and a verdict entry with the id
of a task under review settles that task, so two tasks with the same label can be judged apart. An entry whose id and
label name different tasks approves neither, and fails both when it rejects; when several entries name a task and one
of them does so by id, a rejection wins in either order. An entry without a known
id is matched by its label exactly as before, fail-closed for a shared one. Custom prompts keep working unchanged and
may use `{task.id}`. An array that only refers to tasks, by id or by echoing their labels, no longer
competes with the array that carries `passed`: the reply stays readable and a rejection is applied. When several arrays
carry `passed`, none is chosen; under `PASS` their rejections are applied, and a pass only where no array rejects the
task (only the rejections when the reply is too long to search to its end), instead of verifying everything. `FAIL` is
unchanged. The transcript renders such arrays decoded, as applied, and shows a rejection that names no single task with
the same reason-prefixed text the task's note holds: a note is traced to its verifier's entry by that text, so a member
that requires peer verification is not shown the feedback of a verifier that does not verify. See
[Group conversations](../group-conversations.md).

## fix(cluster): a full nonce cache no longer loses an erasure mark (2026-12-23)

**Repo:** EDDI (`fix/continuation-epoch-and-groups`)

Closes #1577.

- An event refused only because the nonce replay cache is full triggered a cache resync, which does not repair what is
  in no cache. Handlers registered with the new `IClusterEventBus.subscribeIdempotent` now receive such an event itself;
  the audit ledger's mark for an erased user is the only one. An expired or badly signed event still reaches no handler.
  Such an event can be delivered again and again, so the mark's one-hour window ends where the first delivery of that
  event put it (remembered by event id), and no delivery shortens a window that is open.
- `eddi.cluster.signing.max-remembered-nonces`, when not set, follows `eddi.cluster.events.max-age`: 500,000 up to an
  hour as before, in proportion for a longer retention, at most 2,000,000 (some 400 MB of heap if it ever fills). A
  value that is set is used as it is.

## fix(email): the PostgreSQL mail-log index build keeps retrying (2026-12-23)

**Repo:** EDDI (`fix/continuation-epoch-and-groups`)

Closes #1579. After its first three retries a failed background build waits 30 minutes, then twice as long each time up
to six hours, until it succeeds or the node stops; it used to give up until the next restart. One WARN, then one INFO
line per attempt. The Agent Health event index is built by the same code and gains the same retries.
See [Email integration](../email-integration.md).
