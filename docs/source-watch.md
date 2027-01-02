# Source Watch (RSS and Atom feeds)

A **watch** is a channel integration with `channelType: "watch"`. EDDI polls a list of
RSS or Atom feeds on a schedule and, when something new appears, starts an agent turn
or a group discussion about it, or [files a task in a team's backlog](#filing-items-in-a-teams-backlog).

Three things to know first:

- **Feeds are untrusted text.** Whoever publishes a feed, or takes it over, writes what
  your agent reads. Titles and summaries are handed to templates as data only, but a
  model can still be talked into things by the text it reads. Give the target agent only
  the tools it needs, and keep approvals on tools that change something.
- **An item can arrive twice.** A delivery that fails or is interrupted is tried again
  under the same delivery id, so make actions that must not repeat check that id. It is
  not a promise that every item arrives: one is given up after `limits.maxAttempts`
  attempts, or dropped beyond `limits.maxWaitingItems`, and is then listed as failed.
- **A cost budget is checked before a start, not during it.** `dailyCostBudgetUsd` stops
  further starts; work already running can exceed it. See [costs](#costs).

## A sample

```json
{
  "name": "Newsroom wire",
  "channelType": "watch",
  "targets": [
    { "name": "desk", "triggers": ["desk"], "type": "AGENT", "targetId": "<agent id>" }
  ],
  "defaultTargetName": "desk",
  "watch": {
    "sources": [
      { "id": "council", "url": "https://council.example.org/rss", "label": "City council", "tags": ["primary"] },
      { "id": "police", "url": "https://police.example.org/atom.xml" }
    ],
    "filter": { "excludeAny": ["horoscope"], "maxAgeHours": 48 },
    "events": ["NEW"],
    "pollSeconds": 900
  }
}
```

Save it with `POST /channelstore/channels`. The poll schedule is created with the
integration, changed when `pollSeconds`, `cron` or `timeZone` change, and removed with it. The schedule
cannot be edited or forged through the schedule API.

## Settings and defaults

| Field | Default | What it does |
|---|---|---|
| `sources` | required, 1–50 | The feeds. `id` is lower-case letters, digits and `-`, and is how the history of a source is kept |
| `sources[].url` | required | `http` or `https`. A URL with a user name, a password or a key in its query (`token`, `api_key`, …) is refused, as is an address in a private network |
| `sources[].label`, `tags` | the id, none | Passed on with each item |
| `pollSeconds` | 900 (300–86400) | How often the feeds are read. Not together with `cron` |
| `cron` | none | Read the feeds at [fixed times](#fixed-times) instead: a 5-field cron, two fires at least 300 s apart |
| `timeZone` | `eddi.schedule.default-timezone` | IANA zone the `cron` is read in. Only with `cron` |
| `filter.includeAny` / `excludeAny` | none | Case-insensitive plain text, searched in title, summary and categories |
| `filter.maxAgeHours` | none | Older items are ignored. An item without a date passes |
| `events` | `["NEW"]` | Add `"CHANGED"` to also hear about items whose title or summary changed. Without it changes are noted and never delivered later. A waiting item whose new title or summary the `filter` terms refuse leaves the queue as filtered |
| `firstRun` | `"BASELINE"` | The first read only records what is there. `"LATEST"` also delivers the newest `maxItems` |
| `delivery.mode` | `"DIGEST"` | One start per poll holding up to `maxItems` items. `"PER_ITEM"` starts one per item |
| `delivery.maxItems` | 20 (1–50) | Items in one digest; the rest follow with the next poll |
| `limits.maxItemsPerPoll` | 50 (1–200) | Most items delivered by one poll |
| `limits.maxDeliveriesPerDay` | 100 (1–1000) | Starts per UTC day. Waiting items stay until the next day |
| `limits.maxAttempts` | 5 (1–20) | Attempts before a delivery that keeps failing is given up |
| `limits.maxWaitingItems` | 1000 (50–5000) | Items waiting for delivery per watch; the oldest beyond it are marked failed as `backlog_overflow` |
| `limits.dailyCostBudgetUsd` | none | Stops further starts once the day's [counted costs](#costs) reach this |
| `inputTemplate` | a list of titles and links | A template for the input of the turn or discussion; the items, with their summaries, are at `{event.data.items}` |

Deployment settings:

| Property | Default | |
|---|---|---|
| `eddi.watch.max-integrations` | 200 | Watches this deployment may hold |
| `eddi.watch.preview.max-per-minute` | 10 | Feed previews one caller may run per minute |
| `eddi.watch.poll.max-duration` | `PT2M` | Longest one poll reads and delivers. Sources not reached are first next time |
| `eddi.watch.item-retention` | `P90D` | Items are forgotten this long after they were last seen. A source that only answers "not modified" keeps its items, and so does one that is never read completely because it is over the size or entry limit |
| `eddi.watch.sweep-interval` | `5m` | How often missing poll schedules are restored and costs settled |

## Fixed times

With `cron` the watch is polled at those times, for example on weekdays at 7:00, 12:00
and 17:00 in Vienna:

```json
"watch": {
  "cron": "0 7,12,17 * * 1-5",
  "timeZone": "Europe/Vienna",
  "sources": [ { "id": "council", "url": "https://council.example.org/rss" } ],
  "delivery": { "maxItems": 50 }
}
```

The fields are minute, hour, day of month, month and day of week; `pollSeconds` must be
left out. A change of `cron`, `timeZone` or a switch between the two replaces the poll
schedule. A restart after a missed time polls once and then returns to the cron.

A sparse cron changes what some settings mean:

- **One digest per poll.** A daily cron starts at most one digest of `delivery.maxItems`
  items a day; the rest wait for the next time and count towards
  `limits.maxWaitingItems`. Use `PER_ITEM` or a larger `maxItems` for busy feeds.
- **Possible gaps** are more likely, because a feed lists only its latest entries.
- **A failing source** is retried at the next cron time. The back-off grows from the
  cron's shortest gap (at most 15 minutes) up to 24 hours, so with times a day or more
  apart no time is skipped. With closer times some are skipped while the source keeps
  failing. A `Retry-After` header is obeyed even when it skips a time, and **Poll now**
  does not override a back-off.
- **A failed delivery** is retried at the first cron time after its pause.

## What the target receives

The event is in the turn's context, so an agent reads it as `{context.event...}` and the
input template as `{event...}`:

```json
{
  "id": "<delivery id, the same when it is delivered again>",
  "type": "ai.labs.eddi.watch.items",
  "source": "watch:<integration id>",
  "data": { "items": [ {
    "change": "NEW", "sourceId": "council", "sourceLabel": "City council", "tags": ["primary"],
    "itemId": "…", "title": "…", "url": "…", "summary": "…", "publishedAt": "…",
    "updatedAt": null, "categories": [], "language": "en", "tdmReservation": "UNKNOWN"
  } ] }
}
```

**A group gets no event context**, only the rendered input. Without an `inputTemplate` that
is the list of titles and links: no summaries and no delivery id. To give the members more,
put it into the template, for example:

```text
Delivery {event.id}
{#for item in event.data.items}
- {item.title} {item.url}
{item.summary}
{/for}
```

With `PER_ITEM` the type is `ai.labs.eddi.watch.item.new` or `…item.changed`. The target is
chosen as for webhooks: a target whose `triggers` match the type (`ai.labs.eddi.watch.item.*`
matches by prefix) receives it, otherwise the default target.

A **TDM reservation** (a publisher's statement that the content is reserved from text and
data mining) is shown with each item and in the status. It does **not** stop polling or
delivery; whether you may process a reserved feed is for you to decide.

Turns run as the principal `watch:<integration id>` in a new conversation per delivery.

## What feed text is not protected by

A feed's publisher is a stranger. EDDI therefore marks the work a watch starts with the
**origin taint** `feed`: the turns and group discussions it starts, a task it files in a team's
backlog (also while it waits in the intake inbox and after a person accepts it), the cadence run
that works that task, and everything those go on to start (delegates, sub-agents, nested
discussions, check-backs, A2A peers, requests to EDDI's own API). Nothing clears it.

A tainted turn is restricted as a turn that began with an inbound e-mail is
([the list](email-integration.md#a-mail-cannot-change-its-own-rules)):

- it can never change channel integrations, approvals, shares, secrets, connections, team
  handoff decisions or team budgets, and never reads or decides held mail;
- it changes agent configuration and deployments only when a person approved that very call;
- what it writes to persistent memory, team lessons included, is stored with `origin: "feed"`
  and is **not shown** to conversations that carry no taint. A team that learns from feed-driven
  runs does not hand those lessons to its other runs;
- every HTTP request it sends carries `X-Eddi-Turn-Origin: feed`, to third parties too.

What exists for mail alone does **not** apply: there is no e-mail approval gate, no reply review
and no send-out grant. So the taint does not stop feed text from talking a model into any other
tool call. That is stopped only by what you configured:

- give the agent a watch starts **no tools with side effects**, or require
  [approval](hitl.md) for them;
- for a backlog target keep `REVIEW` intake, so a person reads each item before the team does,
  and remember that the team's members then work it with their tools;
- on the team that accepts a watch, keep approval gates on tools that send, write or spend.

## Filing items in a team's backlog

A target of type `BACKLOG` files **one task per item** in the workspace of a
[standing team](group-conversations.md#standing-teams-i13); `targetId` is the group id. No
model is called and no conversation is started: the team works the task in its next cadence
run, under its own creator. Only `channelType: "watch"` may use it.

```json
{
  "name": "Newsroom wire to the desk",
  "channelType": "watch",
  "targets": [ { "name": "desk", "type": "BACKLOG", "targetId": "<group id>" } ],
  "defaultTargetName": "desk",
  "watch": {
    "sources": [ { "id": "council", "url": "https://council.example.org/rss", "label": "City council" } ],
    "limits": { "maxDeliveriesPerDay": 30 }
  }
}
```

The receiving team must **accept the watch** in its own group configuration
([team handoff](team-handoff.md#receiving-handoffconfigaccept)), with the watch integration's id:

```json
"handoffConfig": {
  "accept": { "from": [ { "source": "watch:<integration id>", "mode": "REVIEW", "maxPerDay": 30 } ] }
}
```

The integration id exists only once the watch is saved, so save the watch first, then add the
entry. Saving does not check it. Until the team accepts the watch, items are marked failed with
`not_accepted`; queue them again with the redeliver endpoint. The person saving the watch needs
USE access on the group.

- **Intake.** `REVIEW` (the default) puts the item in the team's intake inbox, where a person
  accepts, edits or declines it. `AUTO` puts it straight on the backlog, where a cadence may pull
  it at once. A declined item is not filed again for the decline-memory period.
- **The task.** The subject is the title, a short tag and the source label, for example
  `Budget passed [3fa1c2] - City council` (`[updated …]` for a changed item). The description says
  first that the text is untrusted, then lists change, title, source, link, publication date and
  summary, each on one line, with control and invisible characters removed and lengths capped.
- **Once per item and content.** A delivery repeated after a crash files nothing new; a changed
  item (`events` includes `CHANGED`) files a new task.
- **Item list.** `taskId` holds the backlog task id (`AUTO`) or the intake item's id (`REVIEW`). The
  intake id stays there after someone accepts the item; the accepted task has its own id.
- **Delivery mode** is always per item. `delivery.mode: "DIGEST"` is refused on save with a backlog
  target. If a watch also has agent or group targets, they receive one item per turn too.
  Targets are chosen by the event types `ai.labs.eddi.watch.item.new` and `…item.changed`.
- **`inputTemplate`** does not apply to a backlog target, whose task text EDDI writes. It is refused
  on save when every target is a backlog; with other targets it applies to them only.
- **Limits.** `maxDeliveriesPerDay` counts filed tasks. The team's handoff caps, inbox and backlog
  limits and [team budget](team-budgets.md) apply too. A filed task is worked and paid by the team,
  so `dailyCostBudgetUsd` does not count it: limit the team's spending with its budget.

What the filing answer does to an item:

| Answer | Item |
|---|---|
| filed, waiting for review, already filed | delivered, with the task id |
| backlog or inbox full, daily cap, store unavailable | stays waiting, no attempt counted; later items wait too |
| refused by a screening policy, such as a spent team budget | stays waiting, asked again after an hour, no attempt counted |
| team missing or not accepting the watch | failed, with the reason in `lastError` |
| declined by a person, invalid | that item failed, with the reason in `lastError`; the others go on |
| concurrent change of the workspace | retried with a growing pause, given up after `limits.maxAttempts` attempts |

## Costs

`limits.dailyCostBudgetUsd` counts what the watch's agent conversations and group
discussions cost, including what they spend later, for example after a person approved a
tool call. The figures are EDDI's own: the conversation's recorded model and tool cost
(delegated turns included) and the group conversation's `totalCost`.

Each start is remembered, and the difference between its stored cost and what was already
counted is added to **the UTC day on which it is noticed**: when a turn finishes, at the
start of every poll, and every `eddi.watch.sweep-interval`. So an approval given the next
morning counts against that day. Once the work is over an hour old it is read at most
every 15 minutes. It is followed until it ends (a conversation that is only waiting for
another turn: for 24 hours) and never longer than 7 days. A conversation whose turn was
refused, for example by a quota, counts too: its start may already have called a model.

Not counted:

- a **model without a price**, which costs $0 for EDDI, so the budget never stops it. Set
  `inputPricePer1M` and `outputPricePer1M` on the LLM task or add the model to the Model
  Prices; EDDI logs `unpriced-model` when it deploys such an agent;
- tasks filed in a team's backlog — the team pays them (see [team budgets](team-budgets.md));
- anything a conversation does not record as its own cost, such as background summaries
  or embeddings, and a group member turn that ended without its cost reaching the group's
  total;
- a turn that ran but could not be stored, when the node stops before its reported cost
  could be recorded;
- the spending of work whose watch was deleted, and of a start that could not be recorded
  (a crash right after it; the item is then delivered again).

The tenant quota and a team's budget apply to the same work independently.

## Failures

- A source that fails is retried with a growing pause, up to 24 hours. `Retry-After` is
  respected. `410 Gone` stops the source until you change its URL.
- Changing a URL starts a new baseline; nothing old is delivered, also when the first
  reads of the new address fail. Items still waiting from the old address leave the queue
  at the next poll and are listed as `BASELINE`, whether the new feed lists them or not.
  An item that is being delivered at that moment is left, and is still retried if that
  delivery does not go through.
- If a read contains no item that was seen before, the source is marked with a
  **possible gap**: the feed moved faster than the poll interval.
- A target that is busy, over quota or during a cluster outage leaves items waiting and
  counts no attempt. A target that does not exist or is not allowed fails them. Other
  errors are retried up to `limits.maxAttempts` times.
- In the item list, `BASELINE` means the item was already there at the first read,
  `FILTERED` that a term or the age limit kept it out, and `FAILED` comes with a last error.
- More than `limits.maxWaitingItems` waiting items per watch: the oldest are marked
  failed as `backlog_overflow`.

## Endpoints

| Call | Access | |
|---|---|---|
| `POST /channelstore/watch/preview` | admin, editor | Body: a `watch` block. Reads the feeds and shows what the filter lets through. Stores and starts nothing; `eddi.watch.preview.max-per-minute` (10) a minute per caller |
| `GET /channelstore/channels/{id}/watch/status` | view | Sources, errors, today's use, the limits in effect (`limits`), next poll (`pollSeconds`, or `cron` and `timeZone` for a watch with fixed times; fields that do not apply are absent) |
| `GET /channelstore/channels/{id}/watch/items` | view | History; `sourceId`, `state`, `limit` (≤200), `after` |
| `POST /channelstore/channels/{id}/watch/poll` | edit | Poll now, at most once a minute. The next poll follows one `pollSeconds` later, or at the next `cron` time |
| `POST /channelstore/channels/{id}/watch/items/{itemKey}/redeliver?sourceId=…` | edit | Queue an item again. A filtered or baseline item has no summary any more |

In the Manager, a watch is created and edited on the **Channels** page. A saved
watch's page shows its status with **Poll now**, and its items with state, last
error and redelivery; the settings form has a preview.

Metrics are listed in [metrics.md](metrics.md#source-watch-metrics).
