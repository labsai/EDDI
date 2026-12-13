## 🐛 fix(engine): conversation lifecycle, approvals, schedules and deployment correctness (2026-12-01)

**Repo:** EDDI (`fix/conversation-hitl-scheduling`)

One branch for a set of engine correctness fixes. Each fix has a unit test that fails without it; the
store changes are covered on MongoDB and PostgreSQL.

### Approvals (HITL)

- **A pause on a conversation's first turn can be decided.** The CONVERSATION_START turn runs before
  the conversation has an id, and a pause's plan hash covers the id, so the hash was computed over
  no id and every approve, reject and timeout of that pause was refused as "plan changed".
  `startConversation` now commits the hash again with the id the first store created and writes the
  pause a second time (conditionally, on the paused state and revision) before the timeout is armed;
  if that write fails, the conversation is discarded. `HitlPlanHash.commit/forPause` take the id.
- **A call held because its tool category is suspended waits for a person on a timeout.** When the
  gate held a call for a suspended category (its `gateReason` starts with `suspended:`), an
  `AUTO_APPROVE` timeout policy is demoted to `WAIT_INDEFINITELY` for that pause, whichever rule
  governs the call. Scope: this covers calls the suspension itself gated; a call that a
  `requireApproval` pattern already gates keeps the timeout policy of its rule. The policy is
  resolved when the pause is created, so a pause created before the upgrade keeps the timeout it was
  armed with. Operators who rely on suspensions should not give an `AUTO_APPROVE` timeout to rules
  that cover a suspended category.
- **A group timeout decision that finds the config changed is not repeated.** It restores the pause
  once, waiting for a human (`WAIT_INDEFINITELY`, no timer). It used to re-arm the timer, decide again
  two minutes later, and add a transcript entry and an audit entry each time.

### Schedules

- **Undeploying an agent from one environment switches off only that environment's schedules**, and
  a deploy re-enables only the schedules of the environment it deploys to. Both hooks used to act on
  every schedule of the agent. The environment is read as the fire reads it
  (`ScheduleConfiguration.resolveEnvironment`: absent or unknown is `production`).
- **The hooks, the export and the import see every schedule of an agent**, not the first 500 rows
  (`readSchedulesByAgentId(agentId)` is unbounded on both stores; spent one-shots accumulate).
- **The deploy hook's re-enable leaves a running fire's claim alone**, so a redeploy during a fire no
  longer lets a second copy start, and **a redeploy does not re-arm a one-shot that already fired**
  while the agent was undeployed. The claim's occurrence ids stay too (the running fire's retries
  need them); any other row is reset with them cleared, as on main. The operator's `/enable`
  (`enableIfTimingUnchanged`) still releases a claim, as main documents: the outcome of a fire
  still running then is fenced out, so a finished one-shot cannot disable the schedule `/enable`
  re-armed. The first version of this change kept the claim on `/enable` too, which broke that
  guarantee (`outcomeAfterEnableReleasedTheClaimWritesNothing` on both stores).
- **The deploy hook's enable on MongoDB resets the fire state before it switches the schedule on.** The
  two are separate writes (the reset skips a row a fire has claimed); in this order, a node that stops
  between them leaves the schedule disabled, never enabled while still `FAILED` or `DEAD_LETTERED`,
  which no poller claims. `/enable` stays one write, as on main, so its `409` writes nothing.
  PostgreSQL does both in one statement.
- **Team cadences keep `eddi.schedule.min-interval-seconds`**, like every other schedule.
- **A team cadence is re-checked against its group at every fire**, as other schedules are against
  their agent: it now records its creator's access snapshot, and once the creator can no longer use
  the group the cadence is disabled (`access-revoked`). The check uses the snapshot recorded when the
  cadence is created; recreating a cadence created before this change brings it under the check.

### Conversations and deployment

- **A deleted agent is not put back into service** by a message to a conversation pinned to one of
  its older versions: the on-demand deploy refuses an agent that has no current version.
- **Rerun after an interrupted turn answers 409** (`NothingToRerunException`): a cancelled,
  disconnected or timed-out turn usually stores nothing, so the last stored turn is the one before
  it, and re-running that would repeat an answer nobody asked to retry. After an interruption the
  message is sent again instead.
- **Rerun of a failed turn restarts at the failed task** and removes the failure record
  (`taskErrors`, the strict-write `task_failed_*` actions). It used to restart at the model only,
  answer without the failed task's data, and leave the failure on a READY turn. The failed task is
  found by its position: each `taskErrors` entry now records `workflowId` and `taskIndex`, and the
  rerun starts exactly there, never earlier: the tasks and workflows before it keep their results
  (no output is cleared), and only the failure that stopped the turn counts, not one the pipeline
  continued past (`continueOnFailure`). So in a workflow with two tasks of one type, a failure in
  the second does not run the first again. If the task at that position is
  no longer of the recorded type (the workflow changed), the rerun starts where any rerun does. A
  failure recorded before this change has no position and is rerun as before this branch: from the
  model, with its failure record kept.
- **The daily deployment sweep keeps the only deployed version** when a newer one was merely saved:
  a version is retired only when a newer one is recorded deployed in the same environment.
- **Deploying an already served version with `autoDeploy=true` records it**, so it is deployed again
  after a restart.
- **An agent test turn that ends in ERROR or EXECUTION_INTERRUPTED fails** unless its
  `expect.conversationState` names that state.
- **A float long-term property is stored as the decimal it was written as** (4.2, not
  4.199999809265137 on MongoDB), the same on both stores, which also lets undo find the entry.
- **The MongoDB conversation store reads from the primary**, every read including listings: the
  client reads from the nearest member, and a turn that loaded its conversation from a lagging
  secondary ran without the previous turn. The other stores keep the client's read preference.

### Listings, groups, parser, output

- **Group conversation and agent test run listings page by page number** (`index * limit` rows
  skipped), as the REST and MCP contracts say.
- **Coordinator dead-letter listing pages through the coordinator** (past 1,000 entries in cluster
  mode), and a cursor whose entry is gone continues after it instead of restarting at page 1.
- **A timed-out follow-up stops the member's turn**, whose later spend and created agents never
  reached the stored discussion.
- **Saving or duplicating a group checks that the caller belongs to every space whose secrets or
  variables it names**, the check agents already get when they are deployed. A group is never
  deployed, and its judge, lesson consolidation and approved-result action resolve those references
  on the group's behalf.
- **The parser's phrase index is bounded** by the languages the dictionaries declare: every other
  `lang` value shares one index (the value comes from the client).
- **Several output entries of one action keep their own data keys** (`<action>#<n>` after the
  first), so every bubble is templated and its quick replies reach the next turn's parser.
- **Artifact schemas: references are resolved only where the cost check and the validator agree.**
  A `$schema` other than 2020-12 (or any nested `$schema`) and a pointer whose percent-escapes
  encode `/` or `~` are refused when a group is saved; write such a key with `~1` / `~0`.
- **A stored artifact schema the cost check cannot resolve refuses writes with an accurate
  message.** Every artifact write checks the stored schema again (a schema saved before a check
  existed is not run unbounded), and such a schema used to be reported as "validator could not
  finish in time". It is now named as an unsupported construct, with the reason, and the message says
  the group's schema has to be corrected and saved again. A schema that is merely too expensive keeps
  the timeout message. **Upgrade effect:** a group saved earlier whose artifact schema names another
  dialect in `$schema` (for example draft-07), has a nested `$schema`, or uses such a pointer refuses
  every artifact write until its schema is corrected and the group saved again. This refusal is a
  safety limit, not a formality: the subschema bound only holds for references resolved the way the
  validator resolves them.

### Deletion, checkpoints, audit

- **A permanent delete ends an open conversation through the conversation service**, which signals
  a turn still running (on this node or the lease holder) to stop, and deletes the checkpoints once
  more after the snapshot. It used to end the conversation in the store only.
- **No memory checkpoint for the first turn.** The CONVERSATION_START turn (a tool called on
  `POST /agents/{id}/start`) runs before the conversation has an id: PostgreSQL refused the
  checkpoint (`conversation_id NOT NULL`, the "Auto-checkpoint failed" warning), MongoDB stored it
  without one. Checkpoints stored before this change keep their place: on MongoDB, the
  `conversation_checkpoints` documents with a null `conversationId` can be removed by an operator.
  The warning now names its root cause.
- **An abandoned turn's audit entries keep their chain position.** The sequence seed is read on the
  submitting thread; the watchdog had interrupted it, which closes a PostgreSQL connection's socket,
  so every entry of a timed-out turn was recorded unsequenced. The flag is cleared for that read and
  restored.
- **PostgreSQL no longer warns on every start about two ownerless schedules**: the deployment's own
  `alerts-maintenance` and `hitl-autonomy-maintenance` are left out of the count.

### Continuation recovery (follow-up to #1459)

- **A recovery sweep that runs nowhere says so** (`ContinuationRecoverySweep`). While the cluster
  store is unreachable the leader lease is refused, or cannot be read, on every node, so no node
  sweeps, and a failed arm deferred to the sweep waits without any signal: the refusal returned
  silently and a read failure was logged at DEBUG. Both now count as a pass without the lease; after
  `SKIPPED_PASSES_WARN` (10) in a row, and only when no node is seen holding the lease (`peekKey`),
  one WARN per streak, and an INFO once the lease is granted again. A follower whose leader sweeps
  stays quiet. Tests: `ContinuationRecoverySweepTest.leaseRefusedEverywhereIsReported`,
  `unreadableLeaseIsReported`, `followerIsNotReported`.

### Docs

`hitl.md` (group drift restore after a timeout decision), `rest-api-reference.md` (rerun 409),
`agent-testing.md` (an errored turn fails).

### Tests

`ArtifactValidatorsTest.unsupportedConstruct_refusedAtSaveAndNamedAtWrite`,
`ArtifactSchemaComplexityTest.anotherDialectOrANestedSchemaKeywordIsRefused` (the refusal is marked
unsupported), `ConversationRerunFailedTaskTest` (two httpcalls tasks, the second fails, the rerun
runs only the second and what follows), `ConversationExtendedTest` (the rerun passes the recorded
position; a failure without one keeps the ordinary restart), `MongoScheduleStoreTest`
(`setScheduleEnabledWithoutNextFireStillResets`: the reset is the first write).

### Review follow-ups (CodeRabbit round on this PR)

- A queued rerun is skipped when the turn ahead of it parked the conversation as
  `EXECUTION_INTERRUPTED` (`ConversationStepRunner`); a queued `say` still runs.
- `LifecycleManager` records the position of a failure that stops the turn as internal step data
  (`MemoryKeys.RERUN_FAILED_TASKS`), whatever `onFailure` says about the `taskErrors` digest, so a
  rerun restarts at the failed `httpCalls` task under `exclude_all` and `keep_all` too. The key is
  withheld from `returnDetailed`.
- A turn stopped at a recorded task keeps its step-scoped properties for its rerun; a new turn drops
  them before it starts. A rerun runs the workflows the failure never reached in full, and removes
  the handled `task_failed_*` action from the conversation output as well as from the step.
- A permanent delete seals the conversation against checkpoint writes and waits for the one in
  flight (`CheckpointWriteFence`, this node) before its last checkpoint delete.
- `$schema`, `$id` and `$anchor` inside `const`, `enum`, `examples` and `default` values are data and
  are no longer read as dialect declarations; the offset of a paged listing uses the page size
  storage applies (`GroupConversationStore`, `AgentTestRunStore`); the golden-suite check pages by
  page number; a follow-up that times out waits a bounded time for the turn it stopped, so its spend
  and created agents reach the stored discussion.
