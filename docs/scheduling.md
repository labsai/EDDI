# Scheduled Execution & Heartbeat Triggers

## Overview

EDDI supports **scheduled agent execution** — agents can be triggered automatically on a timer without any user input. This enables proactive agents, background maintenance, periodic data processing, and memory consolidation.

### Use Cases

| Use Case | Description |
|----------|-------------|
| **Proactive Agents** | Check for updates, send notifications, or perform monitoring at regular intervals |
| **Dream Consolidation** | Background memory maintenance — prune stale entries, detect contradictions, summarize facts |
| **Data Pipelines** | Periodically fetch data from external APIs and process it through the agent pipeline |
| **Health Checks** | Run diagnostic agents that verify system health and report anomalies |
| **Report Generation** | Generate daily/weekly summary reports through conversational agents |

## Concepts

### Schedule

A **Schedule** defines when and how often an agent fires:

```json
{
  "agentId": "agent-123",
  "agentVersion": 0,
  "triggerType": "CRON",
  "cronExpression": "0 2 * * *",
  "conversationStrategy": "persistent",
  "message": "Run maintenance cycle",
  "userId": "system:scheduler",
  "timeZone": "Europe/Vienna",
  "enabled": true
}
```

### Trigger Types

| Type | Description | Default Strategy | Example |
|------|-------------|-----------------|---------|
| `CRON` | Wall-clock aligned cron expression | `new` | `0 2 * * *` (daily at 2am) |
| `HEARTBEAT` | Fixed-interval, drift-proof | `persistent` | Every 300 seconds |

A `CRON` schedule carrying `oneTimeAt` instead of `cronExpression` fires **once** at that instant
rather than recurring. Exactly one of the two is required.

In the Manager's schedule form the one-time **Date & time** is read as wall-clock time in the
schedule's selected **Time Zone** (not the browser's zone) and stored as the corresponding UTC
instant in `oneTimeAt`; the list shows it back in that same zone.

### Conversation Strategies

A schedule belongs to its agent, not to a version: a `new` fire starts on the latest deployed
version, and a `persistent` conversation follows compatible versions like any other conversation (see
[Running conversations and new agent versions](deployment-management-of-agents.md#running-conversations-and-new-agent-versions)).
Undeploying a version disables the agent's schedules only when no version of the agent is left
deployed in that environment — retiring an old version after deploying a new one leaves them
running. The schedules it disables are marked as such (`disabledReason: "agent-undeployed"`), and
the next **successful** deploy re-enables exactly those: a schedule you switched off yourself stays
off, and so does one disabled because its creator lost access (below). A deploy that ends in
`ERROR` (an unloadable workflow, a refused vault grant) neither announces the agent as ready nor
re-enables anything. HITL approval timeouts are not disabled by an undeploy at all — they belong to
the waiting conversation (see [hitl.md](hitl.md)).

With workspaces enforced, every fire re-checks that the schedule's **creator** may still use its
agent — the USE gate runs at create time, but a fire runs with server identity. The check honours
shares with the teams the creator belonged to when the schedule was created, narrowed by the user
directory: when the creator has signed in since the schedule was created, a team their latest token
no longer lists stops counting, so leaving a team revokes a schedule that relied on it. The
narrowing only ever removes teams, and a creator who has not signed in since keeps the create-time
snapshot — EDDI has no live view of anybody's groups outside their own request. The same holds for
an administrator: `creatorAdmin` is the role the creator's token carried at create time, and the
directory records teams, not roles, so a creator who loses `eddi-admin` keeps an admin-created
schedule firing until it is disabled or re-created. An edit of an admin-created schedule by someone who
is not an administrator that changes the agent or the message drops `creatorAdmin`: it is no longer the
administrator's approval of what runs, so the schedule is then checked as any other. A fire whose creator
lost access (grant revoked, agent unshared or unpublished) is recorded `FAILED` with the reason and
the schedule is disabled (`disabledReason: "access-revoked"`); it does not come back on a redeploy —
re-enable it once access is restored, and the next fire checks again. A team cadence is checked the
same way against its group: a creator who can no longer use the group (removed from the team, or
the group unshared) has the cadence disabled instead of keeping on running, owning and reading its
discussions. Schedules with no recorded creator or no access snapshot (rows created before this
check existed, including cadences created before it), ingestion and HITL timeouts are not re-checked
this way.

A ZIP import treats a schedule of an agent that is not deployed the same way: it is created
disabled with `disabledReason: "agent-undeployed"`, and the first successful deploy enables it (see
[import-export-an-agent.md](import-export-an-agent.md#what-happens-to-schedules-on-import)).

**Upgrading:** a schedule that a release before this one disabled on undeploy carries no
`disabledReason`, so it is indistinguishable from one you switched off yourself and is **not**
re-enabled by the next deploy — enable it once by hand (`POST .../schedules/{id}/enable`); schedules
disabled from now on are marked and come back on their own.

| Strategy | Behavior | Use When |
|----------|----------|----------|
| `persistent` | Reuses the same conversation across all fires. Context accumulates — and so does the conversation document, one step per fire; see [Long-running persistent schedules](#long-running-persistent-schedules). If that conversation has ended (the idle sweep, or an undeploy with `endAllActiveConversations`), the next fire starts a fresh one and records it on the schedule instead of failing until the schedule dead-letters. | Dream consolidation, ongoing monitoring, stateful agents |
| `new` | Creates a fresh conversation for each fire. Clean context each time. | Report generation, data pipelines, stateless tasks |

## Configuration

### Creating a Schedule

```bash
curl -X POST http://localhost:7070/schedulestore/schedules \
  -H "Content-Type: application/json" \
  -d '{
    "agentId": "agent-123",
    "agentVersion": 0,
    "triggerType": "CRON",
    "cronExpression": "*/30 * * * *",
    "conversationStrategy": "persistent",
    "message": "heartbeat ping",
    "timeZone": "UTC",
    "enabled": true
  }'
```

### Cron Expression Reference

EDDI uses **standard 5-field cron expressions**:

```text
┌────── minute (0-59)
│ ┌──── hour (0-23)
│ │ ┌── day of month (1-31)
│ │ │ ┌ month (1-12)
│ │ │ │ ┌ day of week (0-7, 0=Sun)
│ │ │ │ │
* * * * *
```

**Common patterns:**

| Expression | Schedule |
|------------|----------|
| `0 2 * * *` | Daily at 2:00 AM |
| `*/30 * * * *` | Every 30 minutes |
| `0 */4 * * *` | Every 4 hours |
| `0 9 * * 1-5` | Weekdays at 9:00 AM |
| `0 0 1 * *` | First day of each month at midnight |
| `0 9 29 2 *` | 09:00 on 29 February — every fourth year, and every eighth across 2100 |

An expression that can never match is refused when you save it, and the cron preview says
so. That is exactly an expression naming only dates that do not exist (`0 0 30 2 *`,
`* * 31 4 *`, `0 0 31 2,4,6,9,11 *`); it is decided from the fields, without searching.
Every other expression has a next fire, however far away: the longest gap is 40 years, for
29 February combined with a weekday (`0 9 29 2 */7`, a 29 February that is also a Sunday,
fires in 2032, 2060, 2088 and then 2128, because 2100 is not a leap year), and EDDI looks
81 years ahead. (A starred day-of-week field such as `*/7` combines with the day of month by
AND; a restricted one such as `0` or `SUN` by OR, which fires every Sunday as well.) If a
fire completes and
no next fire exists any more (a stored expression that stopped matching), the schedule is
**disabled** with `disabledReason: "no-next-fire"` and the fire stays recorded as completed;
it is not left claimed to be fired again. The completion and the disable are one write that
applies only while the fire still holds its claim, so it cannot overwrite an operator who
enabled the schedule again in the meantime. (The completion write is retried three times; if
the poller is interrupted in the middle of those retries, the claim is left to its lease.)

### Heartbeat Configuration

For heartbeat triggers, use `heartbeatIntervalSeconds` instead of `cronExpression`:

```json
{
  "agentId": "agent-123",
  "triggerType": "HEARTBEAT",
  "heartbeatIntervalSeconds": 300,
  "conversationStrategy": "persistent",
  "message": "heartbeat check",
  "enabled": true
}
```

Heartbeats are **drift-proof** — the next fire is the time this fire was *due* plus the interval, not the moment the turn happened to finish. A 40 s turn on a 60 s heartbeat still fires every 60 s. (`lastFired + interval` would *be* the drifting formula: `lastFired` is the completion instant. The one exception is a fire that overran a whole interval — anchoring on the due time would put the next fire in the past, which is a re-fire loop rather than catching up, so it is clamped to `now + interval`.)

### Schedule Fields

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `name` | string | — | Display name. Engine-minted schedules are named `hitl-timeout-<conversationId>` and `continuation-<conversationId>` |
| `agentId` | string | required | Agent to trigger |
| `agentVersion` | int | `0` (latest) | Agent version (0 = latest deployed) |
| `triggerType` | enum | `CRON` | `CRON` or `HEARTBEAT` |
| `cronExpression` | string | — | 5-field cron (for CRON type) |
| `heartbeatIntervalSeconds` | long | — | Interval in seconds (for HEARTBEAT type) |
| `conversationStrategy` | string | varies | `new` or `persistent` |
| `message` | string | — | Message text sent to the agent on each fire |
| `userId` | string | `system:scheduler` | User identity for the fire |
| `timeZone` | string | `UTC` | IANA timezone (e.g., `Europe/Vienna`). Across a DST change a fixed-time cron (no `*` in the minute or hour field, e.g. `30 2 * * *`) fires once per day: a local time the clocks skip fires at the moment of the transition, a local time they repeat fires only at its first occurrence. Wildcard crons (`*/15 * * * *`, `5 * * * *`) keep their real-time cadence. Two consequences of that (Vixie cron) rule: two fixed times that both land on the transition fire once — `0 2,3 * * *` fires a single time, at 03:00, on the spring-forward day — and a fixed hour *range* such as `0 0-23 * * *` or `0 1-5 * * *` counts as fixed-time, so on the 25-hour fall-back day it fires 24 times and does not repeat the doubled hour. Use `0 * * * *` for a truly hourly cadence |
| `environment` | string | `production` | Deployment environment |
| `enabled` | boolean | `true` | Whether the schedule is active. Set on create only: a `PUT` ignores it and keeps the stored value — change it with `/enable` and `/disable` (see [Enabling and disabling](#enabling-and-disabling)) |
| `maxCostPerFire` | double | `-1` (unlimited) | Dollar ceiling per agent fire. The fire's turn carries it, and the LLM spend gate and tool loop hold the turn to what the conversation had spent before it plus this amount — the priced-spend ceiling `maxCostPerConversationUsd` sets, the tighter of the two winning — so a `persistent` schedule is capped per fire, not over its lifetime. A model call or tool round that would start past it does not run, exactly as with `maxCostPerConversationUsd`. Priced spend needs model prices configured, as for `maxCostPerConversationUsd`. `0` or below means unlimited (PostgreSQL stores `0` as no value). When the fire starts a new conversation, the agent's startup workflow runs under the same allowance, and the turn gets what is left of it — one budget per fire, not one for startup and another for the turn. A retry that continues the conversation an earlier attempt of the same run started keeps that deduction. Dream and team-cadence schedules use their own `maxCostPerRun` |
| `oneTimeAt` | string | — | ISO-8601 instant for a single fire. Mutually exclusive with `cronExpression`; exactly one of the two is required for a `CRON` trigger |
| `metadata` | object | — | Free-form markers read by the fire executor. `{"dreamType": "dream_consolidation"}` dispatches the fire to the Dream service — see [Scheduling a Dream Cycle](user-memory.md#scheduling-a-dream-cycle). A `PUT` that omits `metadata` keeps the stored value (so does one that omits `tenantId` or `allowSelfScheduling`); send `"metadata": null` or `{}` to clear it. A `PUT` to a RAG-ingestion schedule is refused (`409`) — change the source's cron on the knowledge base — and one to a team-cadence schedule needs EDIT on the group |
| `tenantId` | string | — | **Deprecated, not read.** Stored and returned, and a `PUT` that omits it keeps it, but no fire reads it and nothing routes, filters or bills by it. An import clears it |
| `allowSelfScheduling` | boolean | `false` | **Deprecated, not read.** Stored and returned, and a `PUT` that omits it keeps it, but nothing checks it. Whether an agent may book its own check-backs is decided by its LLM task whitelisting the `schedule_followup` tool (see [agent-ops-tools.md](agent-ops-tools.md)), not by a flag on a schedule |

### Managing Schedules

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/schedulestore/schedules` | Create a schedule. A body that fails validation is `400` with `{"error":"invalid_schedule","message":"<reason>"}` — e.g. `Cron expression must have exactly 5 fields (min hour dom month dow), got 6`; `PUT` answers the same way |
| `GET` | `/schedulestore/schedules` | List schedules, newest first (optional `?agentId=` filter; `?limit=` default 500, max 1000; `?offset=` default 0) |
| `GET` | `/schedulestore/schedules/{id}` | Get a specific schedule |
| `PUT` | `/schedulestore/schedules/{id}` | Update a schedule's configuration. Does **not** change `enabled` |
| `DELETE` | `/schedulestore/schedules/{id}` | Delete a schedule |
| `POST` | `/schedulestore/schedules/{id}/enable` | Enable a schedule |
| `POST` | `/schedulestore/schedules/{id}/disable` | Disable a schedule |
| `POST` | `/schedulestore/schedules/{id}/fire` | Manually trigger a fire immediately |

> **Paging (wire change).** The listing used to be one hard-capped page of 500 in
> whatever order the store returned; past that, the surplus schedules could not be
> found, disabled or deleted through the list at all. It is now ordered (newest
> `createdAt` first, id breaking ties) and takes `limit`/`offset`. A response
> holding exactly `limit` entries may be truncated — ask for the next page to find
> out.
>
> A non-admin's listing holds only the schedules that run as the caller plus shared
> ones (no `userId`, or the `system:scheduler` placeholder), refined for team
> cadences and workspaces as described in
> [Who Can See and Manage a Schedule](#who-can-see-and-manage-a-schedule), and HITL
> approval timeouts are left out. Both restrictions are part of the query, so `limit`/`offset`
> count only the rows the caller can see and a short page really is the last one.
>
> **`limit=0` is now `400`, on all three listing endpoints.** It used to be passed
> through to the store, where the two backends read it opposite ways: the MongoDB
> driver treats `limit(0)` as *no limit* and dumped every row, while PostgreSQL's
> `LIMIT 0` returned nothing. A client that sent `limit=0` and got away with it
> must send a positive value.
>
> **Firing a one-shot consumes it.** `POST /{id}/fire` runs the same state machine
> a polled fire does, so a successful manual fire of a `oneTimeAt` schedule
> disables it — it is the run, not a rehearsal. Re-arm it with
> `POST /{id}/enable`.
>
> **Firing a heartbeat manually consumes its next scheduled fire.** Same reason:
> a successful fire re-arms the schedule from the fire it was *due* to make, so
> firing a daily heartbeat by hand in the morning moves the next one to a day
> after that due time — tonight's run is skipped, not brought forward. The
> exception is a [source watch](source-watch.md), which keeps its own timing: on an
> interval it is polled again one interval after the manual poll, on a cron at its
> next cron time.
>
> **A *skipped* manual fire does not.** If the coordinator drops the turn because
> the conversation is busy or `AWAITING_HUMAN`, nothing was delivered, so nothing
> is consumed: a due time still in the future is left exactly where it was and
> tonight's run happens as configured. Only a due time that has already passed is
> rolled forward to the next cadence.
>
> A manual fire is **synchronous**: the request holds open until the turn
> finishes or the fire's bound (`eddi.schedule.fire-timeout`, default 5 minutes,
> plus a 30 s grace) elapses, so a proxy or client with a shorter read timeout
> may give up before the fire log comes back. At the bound the worker is
> interrupted and the request answers `504`; the fire may still be winding down.
> The schedule stays claimed until its lease expires, when the poller counts a
> failed attempt — a retry in the meantime answers `409`.

### Enabling and disabling

`enabled` is a switch, not configuration, and only `POST /{id}/enable` and
`POST /{id}/disable` flip it (a finished one-shot is also disabled by its own fire).
A `PUT` keeps the stored value whatever its body says — `"enabled": true`,
`"enabled": false` or no `enabled` at all — and the store leaves the field out of
the same atomic write, so there is no window in which a stale value can land.

This is what makes concurrent editing safe. An editor that read a schedule, while
another operator disabled it before the editor pressed Save, used to send its
stale `"enabled": true` and silently re-enable the schedule, letting it fire again.
Now the save changes only what the form edits and the schedule stays disabled.
Leaving `enabled` out of the body would not have been enough on its own: the field
defaults to `true`, so an omitted value read as "enable".

Two consequences worth knowing:

- Editing a one-shot that has already fired (and so disabled itself) does not
  re-arm it. Save the new `oneTimeAt`, then `POST /{id}/enable`.
- While a run is unresolved (the schedule is firing, retrying a failed attempt, or
  dead-lettered), a `PUT` keeps its due time (`nextFire`): that time names the run
  (see [Fire timeouts](#fire-timeouts) for its idempotency key), and moving it would give the run's
  retries, the takeover of its claim and a `reset-conversation` check a key no turn was
  sent with. The rest of the edit, the edited timing included, is saved at once, in
  the same write; the store decides about `nextFire` against the row's status at the
  moment of that write. The run's resolution then re-arms the schedule from the timing
  stored at that moment, not from the one the run started with: an edited cron or
  interval applies when the run completes, or once it is resolved with `/enable` or
  `/dismiss` (a one-shot edited into a cron schedule is re-armed at its first
  occurrence, not disabled). Two exceptions: `/retry` starts an immediate occurrence,
  so the edited timing applies from the occurrence after it; and an edited
  `oneTimeAt` is armed only by `/enable`. A schedule that is a one-shot by the time
  its run completes or is dismissed is disabled, like any used-up one-shot: save the
  new `oneTimeAt`, then `POST /{id}/enable`. `/enable` and `/dismiss` write only
  while the timing they read is still stored; if an edit changes it between each of
  their few reads and writes, they answer `409` and write nothing — repeat the
  request. And `/enable` releases a claim: a fire still running when it lands (a
  manual "fire now", say) records its fire log, but its outcome no longer changes
  the schedule — a finished one-shot does not disable the schedule `/enable` re-armed.
- An agent import with `strategy=merge` that updates an existing schedule keeps
  that schedule's `enabled` state on the target, as it keeps its owner.

The Manager's schedule editor sends no `enabled` on an edit; the row's toggle
calls `/enable` or `/disable`.

### Limits

Two limits bound how many schedules the API accepts. They count **enabled** schedules
that carry a `createdBy`: the ones created through the schedule API or the MCP tools, and also
the team cadences, lesson consolidations and follow-ups created on a user's behalf. Those
last three count but are never refused by the limit themselves (they are created by their own
endpoints). Schedules the engine arms itself (HITL timeouts, continuations, Dream) have no
`createdBy` and are not counted:

| Property | Default | Refuses |
|---|---|---|
| `eddi.schedule.max-per-owner` | `200` | A create or enable that would give one user more enabled schedules |
| `eddi.schedule.max-total` | `10000` | A create or enable that would exceed the deployment-wide figure |

A refusal is `429` with error `SCHEDULE_LIMIT`; disable or delete a schedule first. `0`
switches a limit off. Creating a schedule already disabled is never refused.

With authorization off every caller is the same placeholder user, so the per-owner limit is
not applied and only the deployment-wide limit counts. A schedule created without an
authenticated principal is stored with `createdBy: system:scheduler` and counts toward it. The limits are soft: the count and the
write are not one atomic step, so concurrent creates can overshoot by a few. If the count
itself cannot be read, the request is not refused.

There is deliberately no default `maxCostPerFire`. A recurring schedule that has no cost cap
(or is persistent with `eddi.schedule.persistent-conversation-max-steps` off) gets a
`warnings` list in the **create** response (`201`) saying so; the field is not stored and
is not part of later reads.

### Starting a persistent conversation over

`POST /schedulestore/schedules/{id}/reset-conversation` makes a `persistent` schedule forget
its conversation: the next fire creates a new one. The old conversation is ended when it is
idle (`READY`, `ERROR`, `EXECUTION_INTERRUPTED`); a running or `AWAITING_HUMAN` one is left
as it is. Use it when a conversation outgrew the document limit and every fire fails — a
`PUT` cannot do that, because it carries `persistentConversationId` over. Settings, schedule
state and fire history are untouched. Same permission as editing the schedule.

The reset answers `409` while the schedule is firing, or while a retry is pending whose turn is
running in the conversation or already stored there: that retry would otherwise go to the new
conversation and run its input a second time. "Running" is asked of the engine, not read from
the stored state (a turn keeps `IN_PROGRESS` in memory only): a turn running on this node, or —
clustered — a lease some node holds on the conversation; a lease store that cannot be read counts
as running. A retry whose turn never reached the conversation (it outgrew the document limit)
does not block it once that turn has stopped. The pointer is cleared only if the row still names
the conversation, status and claim (`fireId`) that were checked, so a retry that claimed the row
in between and failed back to `FAILED` is not cut off either.

Deleting a schedule ends its persistent conversation under the same rule. The end is queued in
the conversation's own turn order and decided between turns: the conversation is ended only if
it is idle when the end's turn comes, never under a running turn. On one node, a turn queued
before the end runs first, and one queued after it finds the conversation ended when the end
was carried out; if the turn before it left the conversation in a state the end does not take (paused on a human
approval, for one), the end leaves it in that state, and later turns meet it as that state allows
— while an approval is pending, queued turns are skipped and new input is refused until it is
resolved. In a cluster the
end runs under the conversation's lease, with its write fenced like a turn's; against turns
queued on other nodes the order is the order in which the nodes obtain that lease.

An agent check-back booked into its own conversation (`schedule_followup` with the default
target `conversation`, metadata `followupType: agent_followup`) points at the user's chat,
which it continues but did not create. While the check-back still points at that booked
conversation, deleting it never ends the conversation, and `reset-conversation` refuses it with
`409` — except after a run failed without reaching that chat (it outgrew the document limit,
say) and has stopped, whether it is still retrying (`FAILED`) or out of retries
(`DEAD_LETTERED`): then the reset detaches the check-back, under the same conditions as any
other reset, and leaves the user's chat as it is; the retry, a requeue and later fires go to a
conversation of the check-back's own. A dead-lettered check-back gets the same check as a
retrying one: while a turn of that run is still running in the chat, or already stored there,
the reset answers `409` and says to delete the check-back instead. A fire can move it off that conversation: when the booked chat has ended, or when a
rollover (`eddi.schedule.persistent-conversation-max-steps` above `0`) finds the chat idle at
the step limit — the rollover **ends the user's chat**, as it ends any persistent conversation,
and continues in a new one. From then on the check-back points at a conversation its own fire
created, which a delete ends and `reset-conversation` resets like any other schedule's.
A conversation counts as the user's only on proof the server wrote itself: the check-back
marker and a booked `conversationId` equal to the conversation the schedule points at.
That proof holds for rows written since these protections exist. A row saved by an older
build may not carry it either way: a create could then keep a forged marker, so a
`conversationId` matching the conversation the schedule's own fire created reads as a
booking, and an edit could drop a genuine booking's `conversationId` while the pointer
stayed, so that chat lost its protection. Matching ids on such a row do not prove who
created the conversation; check the conversation's history before deleting or resetting one. A
check-back booked with target `agent` (metadata `followupTarget: agent`) records no booked
`conversationId`, so it never points at the user's chat: should an edit switch it to
`persistent`, the conversation its fire creates is its own, under the same rules.

Only `schedule_followup` writes check-back markers. A `POST /schedulestore/schedules` (and so
an MCP `create_schedule` or a ZIP import) drops `followupType`, `followupTarget`,
`bookedByAgentId` and `bookedInConversationId` from the body and creates the plain schedule that is left, and a `PUT` cannot
add them to a schedule that is not already a check-back: otherwise a schedule writer could make
the conversation the scheduler created for that schedule pass for a borrowed one, and a delete
or reset would leave it open. A `PUT` to a check-back keeps the stored markers —
`followupType`, `followupTarget`, `bookedByAgentId`, `bookedInConversationId`, `conversationId` and the origin taint
`turnOrigin` — whatever the body says about them: an edit can neither drop the taint of a
check-back a tainted (mail- or feed-started) turn booked, and a body cannot add one; the only way an edit adds it is being made from a tainted turn, which taints the schedule by its own origin.

`emailApprovalGate` — the email approval gate a mail-tainted schedule fires under — is EDDI's
too. A body never sets it: a create drops it, and an edit keeps the stored one. A schedule a
mail-tainted request creates (REST, MCP `create_schedule`, an httpcall, or a ZIP import whose
schedule is tainted) gets the fail-closed gate, and so does one such a request edits while it has
no armed gate; a `persistent` schedule whose conversation does not record its gate moves to a
new conversation under it. See
[Email Integration → the approval gate of a target](email-integration.md#the-approval-gate-of-a-target).
A team cadence a mail-tainted request adds or edits carries the same gate, and hands it to every
discussion it starts: their members' tool calls and rule-driven calls do not run.

### Who Can See and Manage a Schedule

With authorization on, schedule access follows who the schedule **runs as**:

- A schedule whose `userId` names a real user (a per-user dream schedule, a
  schedule created with your own `userId`) belongs to that user. Other non-admin
  callers do not see it in the listing, get `403` reading it or its fire logs, and
  cannot update, fire, enable, disable, delete, retry or dismiss it — **with
  workspaces on or off**. Administrators see and manage everything. HITL approval
  timeouts are hidden from non-admins on a direct read too, as in the listing.
- A **team cadence** schedule runs as the cadence's creator but belongs to its
  group: callers with VIEW on the group can read it, and callers with EDIT can
  enable, disable or delete it. Firing or re-pointing it still takes the creator
  (or an admin), and firing also needs EDIT on the group. With workspaces off every
  cadence is listed; with them on, a co-editor reaches another member's cadence by
  id or through the group workspace, not through the listing. A create or update
  whose body carries the cadence marker (`teamCadenceType`) is refused with `400`,
  unless it is an update of that same cadence echoing its own markers.
- A **shared** schedule (`userId` absent, blank or `system:scheduler`) is open to
  every editor while workspaces are off. With workspaces enforced it belongs to its
  creator (`createdBy`) and to whoever holds EDIT (VIEW, to read it) on what it
  drives: the agent, the knowledge base of an ingestion schedule, or the group of
  a cadence.
- **Listing under enforcement.** The listing filter runs inside the database
  query, so it cannot ask about agent access row by row. Without `?agentId=`, a
  non-admin sees their own schedules and the shared ones they created. To see a
  team's other shared schedules — including ones created before `createdBy` was
  recorded — list with `?agentId=` of an agent you may edit, or open them by id.
- The failed-fires view (`/admin/failed`) shows non-admins only the entries of
  schedules they can see, so a page can hold fewer entries than `limit`.
- Agent export and its preview leave out schedules that run as another user.

### Admin Endpoints

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/schedulestore/schedules/{id}/fires` | Read fire history, newest first (`?limit=` default 20, must be > 0, capped at 500) |
| `GET` | `/schedulestore/schedules/admin/failed` | List failed/dead-lettered fires (`?limit=` default 50, must be > 0, capped at 500); non-admins get only the entries of schedules they can see |
| `POST` | `/schedulestore/schedules/{id}/retry` | Re-queue a dead-lettered schedule |
| `POST` | `/schedulestore/schedules/{id}/reset-conversation` | Forget the persistent conversation; the next fire starts a new one — see [Starting a persistent conversation over](#starting-a-persistent-conversation-over) |
| `POST` | `/schedulestore/schedules/{id}/dismiss` | Reset dead-letter without immediate retry, re-armed at its next regular fire. It does **not** change `enabled`: a schedule that was disabled (by `/disable`, or because its agent was undeployed) stays disabled — use `/enable` to re-arm it. `409` unless the schedule is currently `DEAD_LETTERED` — the write itself is conditional on that state, so it can never reset a running fire |

## Dream Consolidation

Dream Consolidation is a specialized schedule that performs **background memory maintenance** on an agent's persistent user memories. It takes two pieces: the agent's `userMemoryConfig.dream` block says *how* to consolidate (and `enabled` is its on/off switch), and a schedule says *when* and *for which user* — nothing runs without one (see [Scheduling a Dream Cycle](user-memory.md#scheduling-a-dream-cycle)).

### What It Does

1. **Stale entry pruning** — Removes outdated facts that are no longer relevant
2. **Contradiction detection** — Identifies conflicting memories (e.g., "user likes coffee" vs "user hates coffee") and logs them. What happens to them is `contradictionResolution`: `keep_newest` (the default) only counts and logs, `mark_contested` flags both sides `CONTESTED`, `supersede_older` retires the older side as `SUPERSEDED` only when the newest entry reaches every reader of the older one (otherwise the disagreement stays contested); no value deletes an entry. See [User Memory → Contradiction resolution](user-memory.md#contradiction-resolution).
3. **Fact summarization** — Consolidates verbose entries into concise summaries

### Configuration

The consolidation settings live in the agent configuration (the agent document itself — `userMemoryConfig` is a top-level field, not nested under any wrapper):

```json
{
  "enableMemoryTools": true,
  "userMemoryConfig": {
    "dream": {
      "enabled": true,
      "detectContradictions": true,
      "contradictionResolution": "keep_newest",
      "pruneStaleAfterDays": 90,
      "summarizeInteractions": true,
      "summarizeMinEntries": 5,
      "summarizeTargetEntries": 2,
      "summarizeGroupBy": "category",
      "preserveAgentProvenance": false,
      "llmProvider": "anthropic",
      "llmModel": "claude-sonnet-4-6",
      "parameters": { "apiKey": "${vault:anthropic-api-key}" },
      "maxCostPerRun": 0.50
    }
  }
}
```

And the schedule that runs it — one per user, created with `POST /schedulestore/schedules`:

```json
{
  "name": "nightly-dream",
  "triggerType": "CRON",
  "cronExpression": "0 3 * * *",
  "agentId": "<agentId>",
  "userId": "<userId>",
  "metadata": { "dreamType": "dream_consolidation" }
}
```

`dream.schedule` in the agent config is never read — the cron lives on the schedule. `batchSize` and `maxUsersPerRun` are no longer part of the Dream config: a dream fire consolidates exactly the one user its schedule names, so there is no batch to size. A stored agent or an imported ZIP that still carries them loads without error, and the next save drops them. A long Dream run is bounded by `eddi.schedule.fire-timeout` like any other fire — raise it if your consolidations legitimately take longer (the lease follows it).

> **Scope:** a dream cycle only touches memories the **firing agent** wrote (`sourceAgentId`). Set `crossAgentMaintenance: true` to maintain the user's whole memory set across agents — without it, agent A's `pruneStaleAfterDays` would delete agent B's memories and A's model endpoint would see B's private text.
>
> `maxSummarizationCalls` is **deprecated** in favour of `maxCostPerRun` (a call count is a poor budget — consolidations differ wildly in cost). It is still honoured as a secondary backstop if a stored config sets it explicitly, so existing configurations keep their bound.

### Cost Control

Dream cycles consume LLM tokens. Use `maxCostPerRun` (in the **Agent Configuration**) to set a dollar ceiling per run:

```json
{
  "userMemoryConfig": {
    "dream": {
      "maxCostPerRun": 0.50
    }
  }
}
```

When the budget is exceeded, the agent stops processing. This prevents runaway costs on large memory stores.

> **Tip:** Use a cheaper model (e.g., `claude-sonnet-4-6` or `gpt-6-luna`) for dream consolidation — the task doesn't require top-tier reasoning.

## Fire Logging

Every scheduled execution is logged. View fire history via the REST API:

```bash
# List recent fires for a schedule
curl http://localhost:7070/schedulestore/schedules/{scheduleId}/fires?limit=20

# List all failed fires across all schedules
curl http://localhost:7070/schedulestore/schedules/admin/failed?limit=50
```

> **What `cost` means depends on the fire path, and the two are not the same
> quantity.** A conversation fire reports the **tool** spend of that turn — the
> `ToolCostTracker` delta — so a schedule whose agent only talks to the model,
> with no tool calls, reports `0.00` however many tokens it used. A dream
> consolidation fire reports its own **estimated LLM** cost. Compare a fire log
> against others on the same path, and use `maxCostPerFire` / `maxCostPerRun`
> rather than the logged number to bound spend.

> **A team cadence fire that runs nothing says why.** A skip (the backlog has no
> executable task, the previous run still holds the workspace, the team's
> monthly budget is spent, another fire won the claim, or the only executable
> tasks are handed-off ones the team cannot verify) logs `COMPLETED` with the
> reason in `errorMessage`, as a `SKIPPED` conversation fire carries its own. It
> is not a failure: it never retries or dead-letters.

> **A RAG ingestion fire starts a run; it does not wait for it.** The fire claims
> the source's run and hands it to a worker of its own, then logs `COMPLETED` —
> a crawl outlasts the scheduler's lease, and running it inside the fire meant
> the scheduler cancelled it mid-crawl. When the run later **fails**, its worker
> writes a second entry for the same fire with status `FAILED` and the run's
> error, so a crawl that fails every night shows up in the fire log (and in
> `admin/failed`). That entry does **not** raise the schedule's `failCount`, so
> a failing crawl never retries early and never dead-letters; the run's own
> history, under the knowledge base's source, has the detail. A fire that finds
> a run still going logs `COMPLETED` with "already running". On a graceful
> shutdown, runs in flight on that instance are closed as `CANCELLED`, so the
> next fire or "Run now" is not refused until they would have been reaped. See
> [rag.md](rag.md#ingestion-sources).

### Fire Logs and Erasure

A fire log carries the `conversationId` of the turn it started, and it is only
findable by its `scheduleId` — so a fire log whose schedule has been deleted is
personal data that nothing can reach again. Deleting a schedule therefore always
deletes its fire logs, on the single-schedule path and on all three bulk paths
(by agent, by name, and the GDPR erasure by user).

Two mechanisms keep that true even while the schedule is firing:

- **The write is conditional.** A fire log is stored only if its schedule still
  exists at the moment of the write — on PostgreSQL an
  `INSERT … WHERE EXISTS (SELECT 1 FROM eddi_schedules WHERE id = ?)`, on
  MongoDB (which has no conditional insert) an insert that is verified against
  the schedule immediately afterwards and removed again if it has gone. A fire
  in flight when an erasure runs simply writes no log. The fire itself is
  unaffected; only its log is dropped.
- **The delete sweeps twice.** The cascade removes the logs that exist when it
  runs — on PostgreSQL in the same transaction as the schedule delete — and a
  second indexed pass runs after the schedules are gone. That remains the
  belt-and-braces for a log written by an instance that had not yet observed the
  delete.

The consequence for operators: a schedule deleted mid-fire may lose the fire log
for that one attempt. That is deliberate — the alternative is an unreachable
record of an erased user's conversation.

### State Machine

Each schedule follows a state machine:

```text
PENDING → CLAIMED → EXECUTING → COMPLETED
                              → SKIPPED → (re-arm, no failure counted) → PENDING
                              → FAILED → (retry) → PENDING
                              → DEAD_LETTERED → (manual retry/dismiss)
```

`SKIPPED` is a **fire-log status only** — it is never stored on the schedule
itself. It means the coordinator dropped the scheduled turn without consuming
the input because the conversation was already busy or `AWAITING_HUMAN`. That is
the normal state of a `persistent` heartbeat while a human is chatting in its
conversation, or while a previous fire waits on a HITL approval, so a skip is
logged and counted but **never** enters the retry/backoff/dead-letter machine:
`failCount` is left exactly as it was and the claim is released.

Re-arming is deliberately conservative, because a skip delivered nothing:

- **Due time already passed** (every polled skip, and a manual fire of an overdue
  schedule) → advanced to the next cadence, on the same drift-proof anchor a
  successful fire uses.
- **Due time still in the future** (only reachable through `POST /{id}/fire`,
  which claims regardless of `nextFire`) → left untouched. The pending fire *is*
  the next cadence, so advancing past it would silently cancel a scheduled
  delivery that nothing replaced.
- **A one-shot whose moment has passed** has no cadence to re-arm to, so it does
  go through retry/backoff — its single delivery genuinely never happened.

Dead-lettered schedules keep `enabled` and their old due time (so retry and dismiss work) but
are excluded from the due query by an index. On first start after the upgrade PostgreSQL builds
the new partial index `idx_schedules_due_live` with a plain, non-concurrent `CREATE INDEX`
(writes to `eddi_schedules` wait for the build; negligible for the usual table size), and
MongoDB builds `idx_schedules_due_by_status`.

## Cluster Awareness

The `SchedulePollerService` is cluster-aware — in multi-instance deployments, only one instance executes each scheduled fire. This is achieved via atomic claim operations (`tryClaim`), preventing duplicate execution when running EDDI behind a load balancer.

Two consequences are worth stating plainly, because they shape how a scheduled
target must be written:

- **Claiming is per-lease compare-and-set**, so exactly one instance wins a given
  poll. But **delivery is at-least-once**: if the winner dies mid-fire, the lease
  expires (`eddi.schedule.lease-timeout`) and another instance re-claims the same
  fire. **Scheduled targets must be idempotent.** A claim that expired without an
  outcome counts as a **failed attempt**: the re-claim does not re-fire at once but
  records the failure, retries with backoff and dead-letters after `max-retries` —
  so a fire that takes its node down (an out-of-memory kill, say) cannot take every
  node down in turn, forever.
- A **disabled** schedule cannot be claimed, by the poller or by `POST /{id}/fire`:
  one disabled between the poll's read and its claim is no longer fired.
- The poller's claim also requires the schedule to **still be due**. A poll reads
  its batch once and claims it row by row, so another instance can claim, fire and
  re-arm a schedule in between; that schedule is waiting for its next fire time
  and is not fired a second time. `POST /{id}/fire` (and `fire_schedule_now`)
  claims regardless of `nextFire`, since firing early is its purpose.
- **A lease's age is measured on the database's clock.** The claim time is
  written by the database, and the lease-expiry test compares against the same
  clock, so instances whose clocks disagree cannot take over each other's
  running fires. Clock skew between instances still shifts *when* a schedule
  counts as due on each of them, by the amount of the skew, but it no longer
  causes duplicate fires.
- `POST /{id}/fire` (and the MCP `fire_schedule_now` tool) runs under the same bound as a polled fire
  (`eddi.schedule.fire-timeout` plus a 30 s grace) instead of without limit, so a
  manual Dream or ingestion run cannot outlast its claim's lease and be started a
  second time by the poller.
- **Claiming is separate from firing.** A poll only claims due schedules and hands
  each to a bounded fire executor (`eddi.schedule.max-concurrent-fires`); it never
  waits for them. A fire that runs for minutes therefore does not delay the next
  poll, and a schedule that falls due meanwhile (a HITL approval deadline, say) is
  claimed near its due time. Each fire is bounded on its own by `fire-timeout` plus
  the grace. On shutdown the instance stops claiming as soon as the shutdown is
  signalled, gives in-flight fires a few seconds to finish and then interrupts
  them. A fire that fails because the instance is stopping is released without
  counting a failed attempt: it is recorded `FAILED`, `failCount` stays, and it
  is retried after `eddi.schedule.backoff-base-seconds`, by this or another
  instance. A fire that never reports is recovered through its lease like any
  other.
- **After a start, nothing is claimed until the startup agent deployment has
  finished**, so that a due schedule does not fail against an agent that is not
  deployed yet. An instance that is still deploying leaves its due schedules to
  the others. The wait ends after 10 minutes even if the deployment has not, so
  that a hanging deployment cannot stop all schedules.
- Instances identify themselves by `eddi.schedule.instance-id`, which is
  auto-derived from the hostname when left empty. In an environment where
  hostnames are recycled or duplicated (some container schedulers), set it
  explicitly — two instances sharing an ID makes claim ownership ambiguous.

## Deployment Configuration

Individual schedules are configuration documents; the *poller* that runs them is
tuned deployment-wide in `application.properties` (or the matching environment
variables — Quarkus maps `eddi.schedule.poll-interval` to
`EDDI_SCHEDULE_POLL_INTERVAL` — every non-alphanumeric character becomes `_`).

| Property | Default | What it controls |
|---|---|---|
| `eddi.schedule.enabled` | `true` | Master switch. `false` stops all polling — schedules remain stored and simply never fire |
| `eddi.schedule.poll-interval` | `15s` | How often each instance looks for due schedules. This is the floor on firing punctuality: a schedule due at `12:00:00` fires somewhere in `[12:00:00, 12:00:15)` |
| `eddi.schedule.poll-batch-size` | `100` | Max due schedules looked at per poll cycle. Claimed schedules dispatch concurrently on virtual threads; raise it to drain large bursts (e.g. many one-shot HITL approval timeouts expiring together) |
| `eddi.schedule.max-concurrent-fires` | `100` | Most fires one instance runs at once. A poll takes a free slot before it claims a schedule, so nothing is claimed that cannot start; the rest stay due for the next cycle or another instance |
| `eddi.schedule.lease-timeout` | `10m` | How long a claimed schedule is considered owned before another instance may re-claim it. It must outlast `fire-timeout` plus a 30 s grace, or a schedule becomes reclaimable while its fire is still running and fires twice; a shorter value is raised at startup to `fire-timeout + 30s + 1m`, with a warning |
| `eddi.schedule.max-retries` | `5` | Failed attempts before a fire is `DEAD_LETTERED`: the fifth consecutive failure dead-letters instead of retrying |
| `eddi.schedule.backoff-base-seconds` | `15` | Retry delay = `base × multiplier^(attempt-1)` seconds |
| `eddi.schedule.backoff-multiplier` | `4` | With the defaults the retries wait 15s, 60s, 4m and 16m; the next failure dead-letters |
| `eddi.schedule.min-interval-seconds` | `60` | Smallest cron interval a schedule may request. Guards against schedule bombing; a rejected create returns a message naming this property |
| `eddi.schedule.instance-id` | *(hostname)* | Identity used for cluster claim tracking |
| `eddi.schedule.default-timezone` | `UTC` | IANA zone applied to schedules that do not name one |
| `eddi.schedule.fire-timeout` | `5m` | How long one fire — a conversation turn, a Dream run, a team-cadence pull — may run before it is interrupted and recorded `FAILED` with "the fire exceeded eddi.schedule.fire-timeout", then retried with backoff. Raise it for long Dream runs; `lease-timeout` follows |
| `eddi.schedule.hitl-timeout-retry-interval` | `2m` | When a HITL approval timeout cannot be applied yet (store blip, node draining, a decision still in flight), how long until it is tried again. These are re-armed, never dead-lettered — see [hitl.md](hitl.md) |
| `eddi.schedule.persistent-conversation-max-steps` | `0` (off) | Steps after which a `persistent` schedule ends its conversation and starts a new one — see [Long-running persistent schedules](#long-running-persistent-schedules) |
| `eddi.schedule.max-per-owner` | `200` | Most enabled schedules one creator may have; `0` = no limit — see [Limits](#limits) |
| `eddi.schedule.max-total` | `10000` | Most enabled API-created schedules in the deployment; `0` = no limit |
| `eddi.schedule.fire-log-retention` | `90d` | Fire logs older than this are deleted by a periodic sweep. `0` keeps everything — note that a 60-second heartbeat alone writes ~525,600 rows a year |
| `eddi.schedule.fire-log-prune-interval` | `1h` | How often that sweep runs. The DELETE is by timestamp and therefore idempotent, so it needs no cluster claim |

### Long-running persistent schedules

A `persistent` schedule appends one step to the same conversation on every fire. A
MongoDB document cannot exceed 16 MB, and a conversation past that limit can no longer
be written: every fire after it is lost. A 60-second heartbeat that stores a few KB per
turn gets there in weeks.

Once a persistent conversation passes 1000 steps, EDDI logs a WARN naming it (once per
conversation). To bound it, set `eddi.schedule.persistent-conversation-max-steps`. When
the conversation reaches that many steps **and is idle** (`READY`, `ERROR` or
`EXECUTION_INTERRUPTED`), the next fire ends it and starts a new one:

- The old conversation is ended, not trimmed; its full history stays readable.
- `conversation`-scoped properties are copied into the new conversation (anything its
  own start turn set wins), provided the old conversation belongs to the schedule's
  current `userId` — state written for another user is never handed on. `longTerm`
  properties need no copying — they live in user memory.
- If ending the old conversation fails, the fire keeps using it and a later idle fire
  tries the rollover again, so no conversation is left open beside its replacement.
- The model's **conversation history does not carry over**: the new conversation's LLM
  context starts empty. An agent that needs facts across a rollover should keep them in
  properties.
- A conversation that is `AWAITING_HUMAN` or busy is never rolled over — that would end
  the pending approval or the running turn. The fire is skipped as usual and the rollover
  happens on a later, idle fire.

The setting applies to every persistent schedule, including those already past the limit
when it is enabled: each rolls over on its first idle fire after that.

Independent of the setting, a persistent schedule only replaces its conversation when
that conversation is provably gone (the store reports it missing, or it belongs to another
agent) or has `ENDED`. A store that cannot be read fails the fire instead, and the retry
runs against the same conversation — a brief outage does not cost the schedule its
history.

### Fire timeouts

When a fire gives up on a turn it dispatched, it is recorded `FAILED` and **only its own turn**
is stopped (cooperatively: at the next task boundary, so a call already in flight finishes
first). This happens on the fire timeout (`eddi.schedule.fire-timeout`), on a manual "fire now"
that times out, and when the poller's watchdog interrupts the fire.

- On both strategies only an in-flight turn that carries this fire's run id is signalled, and
  nothing else changes: no state is set, so a pause the turn committed just before the timeout
  stays pending for its approver (the retry finds that stored turn by its key).
- `persistent`: the conversation is shared with people, other channels and continuations; a
  human's turn, a pending approval and a self-continuing job are untouched.
- A turn of the fire that is still **queued** (behind another turn) is dropped when it reaches
  the front, because it carries a give-up time
  (`eddi.conversation.skip-turns-of-timed-out-callers`, on by default; off, a late turn
  still runs). The give-up time is counted from the moment the poller dispatched the fire —
  where its watchdog starts — plus `eddi.schedule.fire-timeout`, so it always falls before
  the watchdog's interrupt (which adds a 30 s grace), however long creating the conversation
  took; the fire stops waiting for its turn at that same moment.
- A **shutdown drain** cancels nothing: that turn may still complete, and its retry is
  protected by the lease and the idempotency key. Turns running on another cluster node are
  not signalled either.

A cancel is cooperative, so a turn that was already running may still commit after its
fire was recorded `FAILED`. That is why a retry never runs it again (this holds with
`eddi.turns.idempotency.ttl-seconds` at `0` too: an occurrence's key is checked against every
stored step of the conversation when the turn is built, without the TTL):

- Every turn of one due occurrence carries the same `Idempotency-Key`,
  `schedule:<scheduleId>@<due time of the occurrence>`. A failed attempt keeps its due time,
  so its retries share the key. Completed, skipped, dismissed and dead-lettered-then-requeued
  occurrences get a new due time, so the next one always runs. A manual "fire now" has a key
  of its own per click, recorded on the schedule before its turn is sent, and the polled
  retries of a failed manual fire keep that key (a fresh occurrence at the same due time does
  not; completing or skipping an occurrence clears the record). A failed manual fire of a
  schedule that is not due yet is retried only once it is due: if the manual turn committed
  after all, that retry completes without sending, so the due fire's message is the manual
  one. The same run id scopes `window: "RUN"` tool quotas. An edit does not change the key of
  a run in flight, retrying or dead-lettered: a `PUT` keeps that run's due time (see
  [Enabling and disabling](#enabling-and-disabling)). A `reset-conversation` looks for the
  run's turn under its plain key and under the manual key recorded for that due time, since
  both can hold one.
- Every attempt of an occurrence sends its turn to the **same conversation**. For
  `persistent` that is the schedule's conversation. For `new`, the conversation the first
  attempt started is recorded on the schedule before its turn is sent, and each retry of
  that occurrence continues it instead of starting another (a recorded conversation that is
  gone, belongs to someone else, or has ended without the turn is replaced). If the record
  cannot be written — or the attempt's claim has meanwhile been taken over — the attempt fails
  before sending anything; the same holds when a new `persistent` conversation cannot be
  recorded on the schedule.
- A retry that finds a turn of its occurrence **stored** in that conversation completes
  without sending anything, however long ago the turn committed.
- The turn is admitted like any request carrying an `Idempotency-Key`: a retry that finds the
  key stored in the conversation is completed with that turn's answer (the message was
  delivered); one that finds the turn still running on the same node waits for it; one
  queued behind it on another node is dropped when it reaches the front and finds the key,
  and the fire is completed. A retry whose own conversation (`new`) is still busy with an
  earlier attempt is recorded `FAILED` and tried again later, never skipped past.

Admission keeps a key for `eddi.turns.idempotency.ttl-seconds` (default 600) and among the
conversation's last 50 steps. The scheduler's own check before sending a retry has neither
limit: an occurrence's key names that occurrence alone, so a stored turn with it means the
occurrence ran. Setting the TTL to `0` switches admission's idempotency off; a settled
scheduled turn still stores its key, so the scheduler's check before sending a retry keeps
working.

### Observability

| Metric | Type | Read it for |
|---|---|---|
| `eddi.schedule.nextfire.exhausted` | Counter | Fires that completed with no next fire to arm; each disabled its schedule (`no-next-fire`) |
| `eddi.schedule.poll.count` | Counter | Poller liveness. Flat means the poller is not running — check `eddi.schedule.enabled` |
| `eddi.schedule.fire.count` | Counter | Fires executed |
| `eddi.schedule.fire.failed` | Counter | Fires that raised. Compare against `fire.count` for a failure rate |
| `eddi.schedule.fire.skipped` | Counter | Fires dropped because the target conversation was busy or awaiting a human. Not failures and never dead-lettered, but a heartbeat that only ever skips is delivering nothing — compare against `fire.count` |
| `eddi.schedule.fire.deadlettered` | Counter | Fires that exhausted `max-retries`. **Alert on any increase** — these need manual retry or dismissal |
| `eddi.schedule.fire.duration` | Timer | If p99 approaches `fire-timeout`, fires are about to be cut off |
| `eddi.schedule.fire.timedout` | Counter | Fires interrupted at `fire-timeout`. Each one is a FAILED fire that will be retried — raise the timeout if the work is legitimately long |
| `eddi.schedule.claim.conflict` | Counter | Instances racing for the same schedule. Normal and expected in a cluster; a sharp rise alongside falling `fire.count` suggests contention rather than work |
| `eddi.schedule.firelog.pruned` | Counter | Fire logs removed by the retention sweep. Flat while the table grows means retention is disabled (`fire-log-retention=0`) or the sweep is failing — check the logs |

## Engine-minted schedules

Besides the schedules you create, the engine arms one-shot schedules of its own, each routed to its own
handler by its metadata:

| Kind | Name | What it does |
|---|---|---|
| HITL approval timeout | `hitl-timeout-<conversationId>` | Applies the timeout policy of a pending approval — see [hitl.md](hitl.md#timeout-policies) |
| Self-continuation | `continuation-<conversationId>` | Runs the next turn of a conversation that asked for it with `CONTINUE_CONVERSATION` — see [Long Jobs](long-jobs.md) |

Neither can be fired by hand (`409`), and neither is exported with its agent: both belong to one
conversation on this deployment, not to the agent's configuration. A create, update or import whose
body carries either marker (`hitlType: hitl_timeout`, `continuationType: conversation_continuation`)
is refused with `400` for everyone: a forged one would act on a conversation the caller may not own.
A continuation fire also checks that the schedule's `userId` owns the conversation, and runs nothing
otherwise (`owner_mismatch`); under enforced workspaces it re-checks that the owner may still `USE` the
agent and stops the chain when not (`access_revoked`). That re-check skips three kinds of chain, so
revoking the owner's access does not stop them: one an administrator booked in their own conversation
or a schedule an administrator created started (`bookedByAdmin`), one booked before that marker existed, and one no person started in a conversation
an inbound Slack, email or webhook channel owns — see [Long Jobs](long-jobs.md). A continuation the
crash-recovery sweep arms carries the booking its deciding turn recorded; a recovered record without
one, and a recovered link of a chain booked before the marker, are re-checked. A continuation is disabled by an
undeploy and re-enabled by the next deploy like the agent's own schedules; a failed continuation fire
is retried with the normal backoff and dead-lettered after `eddi.schedule.max-retries`. A fired
continuation is disabled like any one-shot, and the engine deletes those used-up rows, fire logs
included, as the job goes on, so a conversation keeps at most its latest used-up continuation and the
pending one; dead-lettered, undeploy-disabled and hand-disabled rows are never pruned.

## Document job sweeper

Background processing of a large document (its outline, then its structure window by window, its
semantic index, its summaries) runs as a **document job**: one record per piece of work in the
`document_jobs` collection or table. The record is both the queue and the authority for the job's
state — `QUEUED`, `RUNNING`, `READY`, `PARTIAL` (some windows failed twice), `FAILED` or
`CANCELLED`. Jobs are requested by a large upload, by the document card and by the document tools
([document-handover.md → Background jobs](document-handover.md#background-jobs-for-large-documents)).

The engine mints one recurring system schedule for it, `document-job-sweeper` (a heartbeat every
60 seconds, marked `documentJobType: sweeper`), and ensures it at startup and whenever a job is
requested, so a deleted one comes back. Like `alerts-maintenance` it cannot be created, changed,
disabled or deleted over REST (`400` for a body that claims the name or the marker, `409
SYSTEM_SCHEDULE` for the stored row); it can be fired by hand, and an idle pass writes no fire log.
A pass that fails (the database unreachable) is retried with the normal backoff; like any schedule
it dead-letters after `eddi.schedule.max-retries` failed fires, and then the recovery of stale
jobs waits until an administrator re-arms it with `POST /schedulestore/schedules/{id}/retry`; waiting
jobs still start, by each node's own look at the queue (the startup check counts a dead-lettered sweeper as present and does not replace it).

Each fire, on whichever node holds the schedule's claim:

1. **Recovers.** A running job whose heartbeat is older than
   `eddi.documents.processing.heartbeat-stale-seconds` (300) is put back in the queue — the node
   running it crashed or stalled — unless it has already been claimed
   `eddi.documents.processing.max-attempts` (3) times; then it is `FAILED`. This does not rely on the
   fire: unlike a RAG ingestion fire, which starts its run and returns `COMPLETED` with no lease
   covering the run, a job is covered by its own heartbeat.
2. **Claims.** Queued jobs are read round-robin across owners (each owner's oldest first) and claimed
   by compare-and-set on the record (`QUEUED → RUNNING`, attempts + 1), so two nodes can never run one
   job. A job stays queued while this node runs `.max-concurrent` (2) jobs, while its user runs
   `.max-concurrent-per-user` (1) anywhere, while its team library runs `.max-concurrent-per-team`
   (2), or while its user's jobs have read `.max-pages-per-user-per-day` (20,000) pages today; then its status says that it continues after midnight UTC. A job
   whose document was deleted, or whose user's processing is restricted (GDPR Art. 18), is
   cancelled instead. A node that is shutting down claims none, and a drained one no index job; another
   node finds it with its own look at the queue (below).
   The per-user and per-team limits are part of the claim: a claimed job takes one of its user's and one of
   its team's numbered places, and a unique index gives each place to one running job. So nodes that claim
   at the same moment do not pass a limit together, and the one that finds no place leaves the job queued
   without using an attempt. A limit can be passed for a while in two cases: a running job whose document
   moves into a team library does not stop for that team's limit; and while MongoDB cannot build the unique
   indexes `idx_document_jobs_userPlace` and `idx_document_jobs_teamPlace`, a claim takes no place and the
   running jobs are only counted. The log warns about it, at most once a minute, whenever a node has tried
   again to build them. Jobs are accepted and started meanwhile. A job gives its places up whenever it stops
   running. A node built before that does not do this: a job it takes out of `RUNNING`, during a rolling
   upgrade, keeps them on its record. If such a node starts it again while another job holds one of those
   places, the index refuses the write, the job stays queued and that node's queue pass ends early. An
   updated node claims it as usual.
3. **Hands over** each claimed job to the runner: one virtual thread per job, under this node's own
   `.max-concurrent` permits — separate from the ones RAG crawls run under — taken before the claim.
   A job just requested is also offered to the requesting node's runner at once, through the same
   checks and the same claim. When a job ends, the node looks for the next waiting ones at once, in the same
   order, under the same limits and with the same claim, so a full queue drains as fast as its jobs run and not
   at `.max-concurrent` jobs per minute. That look passes over a job that went back to the queue for a limit (a
   daily limit, a full work directory) and over the jobs that need a store or provider a run could not reach,
   until the next sweep; a job with an attempt behind it is not tried again within 45 seconds. Fresh jobs and
   those due for another attempt start in turn, so neither holds up the other. Every node
   also takes that look once a minute by itself, whichever node holds the sweep, so an idle node starts what
   the sweeping one is too busy for, or, being drained, may not run. A node that shuts down starts nothing more. The sweep is what
   correctness rests on. Every write a runner makes — heartbeat, finish, a return to the queue — is
   conditional on it still holding that claim (state, claiming node and claim number — a counter that is
   never reset, so not even a job cancelled, re-opened and claimed again on the same node lets an old
   runner write), and first
   re-checks that the document exists and the user is not restricted; otherwise the job is cancelled
   and the runner stops. An index job asks once more before it removes the document's previous chunks,
   after it got the lock on them: waiting for that lock can take so long that the job was recovered and run
   again meanwhile, and the later run's chunks must stay. What the check cannot cover is a process that
   stalls between it and the removal for longer than the lock lasts (without
   `eddi.messaging.type=nats` the lock holds on one instance only).
4. **Reconciles.** The next 100 job records and the next 25 document memory cards are compared with their
   documents, and the walk starts over after the last (each node keeps its own position, in memory). A
   job whose document is gone is cancelled, the document's chunks are deleted from every document index,
   and only when every index confirmed that are its job records deleted: with an index busy or
   unreachable the records stay, and the next pass over them tries again. An index whose vector store
   cannot delete by metadata counts as confirmed: its chunks of the document stay, a warning names the
   index, and the job records go, because no later pass could remove them either. An index that failed, or
   a list of indexes that could not be read, is not tried again in the same pass; the other jobs of the
   pass are repaired first, and one warning and the gauge `eddi_document_jobs_cleanup_owed` give the number
   of deleted or moved documents still owed a cleanup. A job still under an earlier
   owner is moved to the document's current one, once every index confirmed that the chunks written under the
   earlier owner are gone; until then it stays, and the next pass over it tries again. A card whose document is no longer in the user's library
   is deleted, and so is the card of a removed document that can still be restored, unless the card carries
   the taint of a [mail-started conversation](email-integration.md#a-mail-cannot-change-its-own-rules):
   the sweep leaves that one until the document is deleted, because nothing else records the taint, and it
   is not recalled while the document is removed. (An agent's `removeFromLibrary` deletes the card itself,
   tainted or not; the next open of the restored document writes a new one, which has only the taint of
   that conversation.) The document is read from the primary, a failed read changes nothing, and a record that
   changed since it was read is left alone. After 30 seconds no further job is started, and the next pass
   goes on behind the last one handled. A failure here is logged and does not fail the pass.

A job record with an owner scope or state this release does not know (written by a later one) is passed
over by the whole sweep: it is not started, requeued or failed, step 4 does not delete it with the readable
jobs of the same document, and the sweep goes on with the others. (Deleting the document itself, or erasing
the user, deletes such a record too.) It still counts towards the limits below. One left running by a node that died therefore uses up its user's
`.max-concurrent-per-user` (1), and that user's other jobs wait until the later release runs again or the
job is cancelled or deleted.

A request is idempotent on `(owner, document, stages, configuration hash)`: asking twice returns the
same job, and a `FAILED` or `CANCELLED` one is queued again. Two users with the same file never share
a job. A request is refused, with the limit named, when the user already has `.max-queued-per-user`
(3) documents waiting, or beyond `.max-queued` (50) waiting jobs. Reading and indexing one document take one
place together; each summary takes its own. No reading job is asked for while an index job, which reads the
document first, is queued or running. The document stays readable page by page. When a document moves to a library, its
jobs move with it; when it is deleted, its jobs are cancelled at once and deleted as soon as its index chunks are gone. Both follow the change at once; when the node
stops in between, the job store fails or two moves are announced out of order, step 4 puts the job
records right on a later pass. A user's jobs are cancelled and deleted
when the user is erased ([gdpr-compliance.md](gdpr-compliance.md)). Settings:
[configuration-reference.md](configuration-reference.md#documents-background-jobs); meters:
[metrics.md](metrics.md#document-job-metrics).

## Document library reaper

A document saved to a user's **personal library** ([document-handover.md](document-handover.md#the-personal-library))
is kept until its retention runs out or until it is purged after a removal. The engine mints one
recurring system schedule for both, `document-library-reaper` (a heartbeat every hour, marked
`documentLibraryType: reaper`), and ensures it at startup. Like `document-job-sweeper` it cannot be
created, changed, disabled or deleted over REST (`400` for a body that claims the name or the marker,
`409 SYSTEM_SCHEDULE` for the stored row); `eddi-admin` can fire it by hand, and a pass that found nothing
writes no fire log.

Each fire, on whichever node holds the schedule's claim, runs four independent steps:

1. **Retention.** Deletes the users' documents whose retention ran out: `eddi.documents.library.retention-days`
   (365) days after the document was last opened, or the shorter `documents.library.retentionDays` of
   the agent that saved it. `0` keeps a document until it is removed — an agent may set it only when
   `eddi.documents.library.retention.allow-unlimited=true`. A soft-removed document is not deleted by
   retention: the grace period decides for it.
2. **Purge.** Deletes the documents, team documents included, removed (soft) more than `eddi.documents.library.removal-grace-days`
   (30) days ago. Until then a removed document can be restored.
3. **Teams**, with the [team library](workspaces.md#team-document-libraries) on. For each team library:
   deletes the active documents nobody opened for the shorter of `eddi.documents.library.retention-days` and the
   team's `retentionDays` (not while the team is gone); and checks that the team still exists. The library of a team that is gone is closed
   to every conversation, the start of its grace period is stored, and after
   `eddi.documents.team-library.orphan-grace-days` (90) its documents are deleted. Only a positive answer
   that the team is gone counts, asked again before every batch of deletions: when the user directory is off,
   fails or knows no team at all, nothing changes. A pass looks at up to 500 libraries, those checked
   longest ago first, with one budget of 10 batches for all of them; a library with nothing due uses none of it.
4. **Pending bytes.** Retries the due blob deletions: a document whose bytes its blob backend could not
   delete leaves a tombstone, and this step finishes it even when nothing else is due and no file is
   written or deleted. A tombstone that fails again backs off, by at most an hour, so it can skip a pass.

Each step handles at most 10 batches of 100 per pass. Every document is read again just before
it is deleted, and one opened, restored or removed again since it was listed is left alone. A deletion
takes the document's derived views, the grants on it and its bytes, and then removes its background jobs
and memory card (what a failure leaves behind, the [document job sweeper](#document-job-sweeper) removes). A deletion that fails is logged and retried at the next pass, and the pass goes on to
the documents behind it; a step that fails does not stop the others. A pass with a failed deletion or
step is logged as a `FAILED` fire, and the schedule is re-armed for its next hour: it is never
dead-lettered. Deleted documents are counted as `eddi.document.library.reaped{reason=expired|removed}`.
A user's whole library is deleted when the user is erased ([gdpr-compliance.md](gdpr-compliance.md)).
Settings: [configuration-reference.md](configuration-reference.md).

## Best Practices

1. **Start with longer intervals** — Begin with hourly or daily schedules and increase frequency only if needed
2. **Use `persistent` strategy for stateful work** — Dream consolidation and monitoring agents benefit from accumulated context
3. **Set cost ceilings** — Always configure `maxCostPerFire` or `maxCostPerRun` for LLM-powered scheduled tasks
4. **Monitor fire logs** — Check for recurring failures that might indicate configuration issues
5. **Use cheap models for maintenance** — Background tasks rarely need expensive frontier models

## See Also

- [Managed Agents](managed-agents.md) — Intent-based agent routing
- [User Memory](user-memory.md) — Persistent user memory (target of dream consolidation)
- [LLM Configuration](langchain.md) — Agent configuration reference
- [Metrics](metrics.md) — Monitoring scheduled execution performance
- [Long Jobs](long-jobs.md) — Self-continuation, delivered as engine-minted one-shot schedules
