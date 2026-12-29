# Source Watch and the Newsroom Example

> **Status: F1 to F4 are built** (2026-12-29); the changelog and the pages under `docs/` describe what exists.
> Open: a separate `FEED` origin (D3), publication date and language on chunks (§7), and the newsroom example (§8).
>
> Written 2026-12-28 against `main` at `519314bdbc9`, before any code. Claims about what EDDI does today come from reading the named files and docs; nothing was run. Re-check them
> before starting a phase. Items marked **(to verify)** are open.

A newsroom that observes, selects, researches, writes, gets approval and publishes is the test case for this plan.
EDDI already has most of the parts. This plan covers the four that were missing, and keeps everything that is only
about news out of the engine.

| # | Feature | What it does | Useful beyond news | Detail here |
| --- | --- | --- | --- | --- |
| F1 | **Source watch** | A new or changed item in a feed starts an agent or a group, or files a team task | Regulation, tenders, competitors, security advisories | Full (§4) |
| F2 | **Evidence sheet** | A list of claims, each tied to its source, that outlives one discussion | Legal, research, compliance | Outline (§5) |
| F3 | **Near-copy check** | Flags text that is too close to its source | Any agent that writes from documents | Outline (§6) |
| F4 | **Metadata filters in retrieval** | Restricts knowledge search by date, language or source | Every knowledge base | Outline (§7) |

**Contents:** [1. Goals](#1-goals-and-limits) · [2. What exists](#2-what-exists-today) ·
[3. Newsroom flow](#3-the-newsroom-flow) · [4. Source watch](#4-f1-source-watch) ·
[5. Evidence sheet](#5-f2-evidence-sheet) · [6. Near-copy check](#6-f3-near-copy-check) ·
[7. Metadata filters](#7-f4-metadata-filters-in-retrieval) · [8. Newsroom example](#8-the-newsroom-example) ·
[9. Legal limits](#9-legal-limits) · [10. Phases](#10-phases) · [11. Decisions](#11-decisions-for-the-maintainer) · [12. Existing projects](#12-existing-projects)

**Prerequisite reading:** [`docs/project-philosophy.md`](../docs/project-philosophy.md) ·
[`docs/webhook-triggers.md`](../docs/webhook-triggers.md) · [`docs/email-integration.md`](../docs/email-integration.md) ·
[`docs/team-handoff.md`](../docs/team-handoff.md) ·
[`docs/group-conversations.md`](../docs/group-conversations.md#standing-teams-i13) ·
[`docs/group-approved-result-actions.md`](../docs/group-approved-result-actions.md) ·
[`evaluated-generation-plan.md`](evaluated-generation-plan.md)

---

## 1. Goals and limits

**Goals**

- An agent designer can point EDDI at a source and say what should happen when something new appears, without code
  and without paying a model to read items nobody wants.
- A small newsroom can run on EDDI: people decide and approve, agents do the legwork, and every published claim can be
  traced to a source.
- The site is multilingual because each language has its own newsroom. Nothing is translated from another edition.

**Not goals**

- Rewriting other media's articles. Other media are signals that something happened. Articles are written from primary
  sources (§9).
- News concepts in the engine. Sections, news value, article layout and the website are agent configuration and a
  separate Astro project.
- Real-time alerting. Polling every few minutes is the model. A sender that can push should use the
  [webhook channel](../docs/webhook-triggers.md).
- Publishing without a person's approval.

## 2. What exists today

| Step | Exists | Missing |
| --- | --- | --- |
| Observe | RSS and Atom are read as *sitemaps*: `WebCrawler.parseSitemap` keeps only the links. Ingestion sources detect changes and run on a schedule, but fill a knowledge base and start nothing | Reading feed items, and acting on them (**F1**) |
| Trigger | Signed webhooks start an agent or a group (`WebhookEventHandler`); the email channel polls, deduplicates and starts agents | A trigger for sources that do not push |
| Select | Standing teams: backlog, cadences, budgets, VOTE phases, handoff between teams | – |
| Research | Web search, web scraper, `httpcalls`, RAG with citations | A durable record of claims and sources (**F2**); date filters (**F4**) |
| Write | Group template `editorial-team`, shared artifacts with validators, `judge` guardrail | A deterministic near-copy check (**F3**) |
| Approve | TASK-level approval, approver edits, approval channels, audit | – |
| Publish | `onApproved`: one HTTP call with exactly the text a person approved | – |

Reading a feed today means giving a model the whole feed on every run, with no reliable memory of what it has already
seen: user memory is capped at 500 entries by default and evicts the oldest.

## 3. The newsroom flow

```
 feeds ──▶ SOURCE WATCH ──▶ desk backlog ──▶ research run ──▶ EVIDENCE SHEET
            (no model)      (team task)      (group)             │
                                              ┌──────────────────┴──────────────────┐
                                              ▼                                     ▼
                                      German newsroom                       second newsroom
                                 picks, writes, checks                 picks, writes, checks
                                              │                                     │
                                      editor approves                       editor approves
                                              └───────── onApproved ────────────────┘
                                                             ▼
                                        GitHub Action ──▶ Git ──▶ Astro site
```

The editions share facts, not text. Each picks its own stories from the sheets, with its own angle, headline and
background. Some stories exist in one edition only.

---

## 4. F1: Source watch

### 4.1 Decision: a channel type, not an ingestion source

An earlier idea was a "notify" step on the ingestion sources of a knowledge base. Reading the code argues against it.
**A watch should be a new channel type, `watch`, next to `webhook` and `email`.**

| Need | Ingestion source | Channel integration |
| --- | --- | --- |
| Works without a knowledge base | No: sources live in `RagConfiguration.sources[]` | Yes |
| Names agents and groups as targets, with access checks | No | Yes: `ChannelTarget`, USE access checked on save |
| Starts a turn or discussion, with quota handling | No | Yes: `WebhookEventHandler` |
| Polls on an engine-owned schedule, one node at a time | Yes | Yes: `EmailPollScheduler` |
| Remembers each item and what became of it | Document state, built for "is the index current?" | `IEmailMessageLedger`, built for "was this handled?" |
| Daily cost budget with owner notices | Ingestion budgets | Yes, for email |

A watch is close to "an inbox whose mail is feed items". The email channel has already solved the hard parts: first
poll, back-off, crash recovery, budgets. Its classes are specific to mail, so the plan copies the *design* and extracts
shared code only where both really use it (§4.12).

The connector SPI is still useful. `SourceContext.stored` may be null, so a connector does not strictly need a stored
knowledge-base source. Phase 4 uses that to watch web pages and sitemaps.

### 4.2 Configuration

```json
{
  "name": "Austrian politics wire",
  "channelType": "watch",
  "watch": {
    "pollSeconds": 900,
    "sources": [
      { "id": "parliament", "type": "feed", "url": "https://example.org/parliament.rss",
        "label": "Parliament", "tags": ["primary", "politics"] },
      { "id": "daily-a", "type": "feed", "url": "https://example.com/politics/rss",
        "label": "Daily A", "tags": ["signal", "politics"] }
    ],
    "filter": {
      "includeAny": ["Budget", "Nationalrat"],
      "excludeAny": ["Gewinnspiel"],
      "maxAgeHours": 48
    },
    "events": ["NEW"],
    "firstRun": "BASELINE",
    "delivery": { "mode": "DIGEST", "maxItems": 20 },
    "limits": { "maxItemsPerPoll": 50, "maxDeliveriesPerDay": 100, "dailyCostBudgetUsd": 5.0 },
    "inputTemplate": "New items:\n{#for i in event.data.items}- [{i.sourceLabel}] {i.title} {i.url}\n{/for}"
  },
  "targets": [ { "name": "desk", "type": "AGENT", "targetId": "<agentId>" } ],
  "defaultTargetName": "desk"
}
```

`watch` is a typed block on `ChannelIntegrationConfiguration`, as `emailControl` is, because `platformConfig` is a flat
map of strings. The example addresses are placeholders.

| Field | Default | Bounds | Meaning |
| --- | --- | --- | --- |
| `pollSeconds` | 900 | 300–86400 | Interval between polls. The floor protects the sites being read |
| `sources[]` | required | 1–50 | `id` is `[a-z0-9-]{1,40}`, unique and stable: the item history hangs on it |
| `sources[].type` | `feed` | | `feed` in phase 1; `page` and `sitemap` in phase 4 |
| `sources[].tags` | none | 10 | Free labels passed through to the target. The engine gives them no meaning |
| `filter.includeAny` / `excludeAny` | none | 100 terms | Case-insensitive text match in title, summary and categories. No regular expressions |
| `filter.maxAgeHours` | none | 1–8760 | Skips older items. An item without a date passes |
| `events` | `["NEW"]` | | Add `CHANGED` for updates to known items |
| `firstRun` | `BASELINE` | | `BASELINE` records what is there and delivers nothing. `LATEST` delivers the newest `maxItems` |
| `delivery.mode` | `DIGEST` | | `DIGEST`: one delivery per poll and target. `PER_ITEM`: one per item |
| `delivery.maxItems` | 20 | 1–50 | Items in one digest; the rest go into the next |
| `limits.*` | as shown, budget none | | §4.7 |

`DIGEST` is the default because it is cheaper, and because several outlets reporting one event reach the agent
together, which then handles them as one story.

### 4.3 Targets

| Target | What happens | Notes |
| --- | --- | --- |
| `AGENT` | A new conversation gets one turn | Same path as a webhook event |
| `GROUP` | A new discussion starts, with the rendered input as its question | Members see only that text |
| `BACKLOG` (new) | One task per item is filed in a standing team's workspace | Always per item; costs no model call |

**`BACKLOG` goes through `TeamHandoffService.file`,** the single point that already handles consent, daily caps,
duplicates and the intake inbox. This adds a source kind `watch:<integrationId>` that the receiving team must list in
`handoffConfig.accept.from`, with `REVIEW` as the default mode. Consequences:

- The team's owner decides which watches may file work.
- The item key becomes the `dedupeKey`, so a retry cannot file the item twice while its record is kept.
- Existing limits apply: 200 backlog tasks and at most 500 accepted tasks per day. A refusal for lack of room
  leaves the item waiting; it is not lost.
- Two open tasks with the same subject are refused as duplicates. The subject therefore starts with the title and
  ends with the source label.

The three targets are alternatives per route. Routing uses the existing `triggers`, matched against the event type.
Routing by source tag is left out until someone needs it: two watches do the same.

### 4.4 What the target receives

The same `event` shape as a webhook, so existing templates and property setters work unchanged:

```json
{
  "id": "<delivery id>",
  "type": "ai.labs.eddi.watch.items",
  "source": "watch:<integrationId>",
  "data": { "items": [ {
      "change": "NEW", "sourceId": "parliament", "sourceLabel": "Parliament", "tags": ["primary", "politics"],
      "itemId": "…", "title": "…", "url": "https://…", "summary": "…",
      "publishedAt": "2026-12-28T08:10:00Z", "updatedAt": null, "categories": ["…"], "language": "de"
  } ] }
}
```

`PER_ITEM` deliveries use the types `ai.labs.eddi.watch.item.new` and `ai.labs.eddi.watch.item.changed`, still with an
`items` array of one, so one template serves both modes.

- `summary` is the feed's own summary as plain text, at most 1,000 characters. A full article body in the feed
  (`content:encoded`) is **not** passed on or stored. An agent that needs the page fetches it, under the usual tool rules.
- Turns run as the synthetic user `watch:<integrationId>`, which must be added to `ReservedPrincipals`.

### 4.5 Reading a feed

A new `FeedReader` turns bytes into items. It handles RSS 2.0, RSS 1.0 (RDF) and Atom 1.0. It follows
`WebCrawler.parseSitemap`: jsoup's XML parser, names compared without namespace prefix, gzip accepted with a
decompression cap. No new dependency is needed.

| Rule | Reason |
| --- | --- |
| **Fetch** through `PageFetcher` (`SafeHttpPageFetcher`) with a strict SSRF policy, 1 MB cap and `If-None-Match` / `If-Modified-Since` | All supported already. An unchanged feed costs one `304` |
| **Identity**: Atom `id` or RSS `guid`; else the normalised link; else a hash of title and date. Always scoped by `sources[].id` | Feeds vary in quality. Scoping stops one feed from hiding another's items |
| **Change**: a hash of title, summary and link. `updated` alone does not count | Many sites touch the date without changing anything |
| **A truncated or malformed feed** delivers the complete items and records a warning | Absence from a feed never means deletion, so partial reads are safe |
| **Dates** that cannot be parsed or lie in the future are treated as unknown | They would defeat `maxAgeHours` |
| **robots.txt** is honoured, and a TDM reservation is recorded (§9) | Same default as the crawler |

**Missed items.** A feed shows only its latest entries, so a busy one can push items out between polls. If a poll finds
no item it already knew, some may have been missed. The poll then sets `possibleGap` and counts a metric, and the
Manager suggests a shorter interval. Items cannot be recovered.

### 4.6 State and delivery

Two stores, each with a MongoDB and a PostgreSQL implementation, tested against one shared contract.

**`IWatchStateStore`**, one row per integration and source: `etag`, `lastModified`, `baselinedAt`, `lastListedAt`,
`failures`, `backoffUntil`, `lastError`. The day's spend and delivery count are kept per integration.

**`IWatchItemLedger`**, one row per item:

| Field | Purpose |
| --- | --- |
| `integrationId`, `sourceId`, `itemKey` | Unique together |
| `contentHash` | Detects changes |
| `title`, `url`, `publishedAt` | For the activity list and for retries |
| `state` | See below |
| `deliveryId`, `conversationId` / `groupConversationId` / `taskId` | Links an item to what it started |
| `attempts`, `nextAttemptAt`, `lastError` | Retry |
| `firstSeenAt`, `lastSeenAt` | Retention |

```
 seen ─▶ BASELINE            on the first run; never delivered
      ─▶ FILTERED            did not match; kept so it is not evaluated again
      ─▶ PENDING ─▶ CLAIMED ─▶ DELIVERED
             ▲          │
             └── retry ─┴──▶ FAILED   after the last attempt
```

- **Record first, deliver second.** Items are written as `PENDING` before anything starts, and only then is the new
  `ETag` saved. A crash in between re-reads the feed; the other order would skip items behind a `304`.
- **At-least-once.** A node can die after a conversation started and before that was recorded. A claim that expires
  without a recorded result is delivered again, so an agent or group may see an item twice. The delivery id is in the
  event for targets that must tell. `BACKLOG` does not have this problem, thanks to its dedupe key. Agents that act on
  the outside world should therefore sit behind an approval.
- **One delivery is all or nothing.** All items of a digest share a `deliveryId` and change state together.
- **A paused target** (quota, agent not deployed, backlog full) leaves items `PENDING`. It does not count as an attempt.
- **Editing the filter** applies to new items only. `FILTERED` items are not reconsidered.
- **Changing a source's URL** under the same `id` starts a new baseline, so that a corrected address does not flood the
  target.

**Retention.** Rows expire 90 days after `lastSeenAt` (`eddi.watch.item-retention`). An item still listed in a
slow-moving feed must not expire, or it would come back as new. A `304` does not update rows, so the rule is: delete
only when `lastSeenAt` is older than the retention period **and** older than the source's `lastListedAt`, the last
successful full read.

### 4.7 Limits and cost

Polling, filtering and deduplication never call a model. Costs begin with a delivery, which is where the limits sit.

| Limit | Default | When reached |
| --- | --- | --- |
| `maxItemsPerPoll` | 50 | The rest stay `PENDING` for the next poll |
| `maxDeliveriesPerDay` | 100 (ceiling 1,000) | Items wait for the next UTC day; the owner is told once |
| `dailyCostBudgetUsd` | none | As for email: deliveries stop until the next UTC day |
| `PENDING` items per integration | 1,000 | Oldest are marked `FAILED` with reason `backlog_overflow`, and counted |
| Watches per deployment | `eddi.watch.max-integrations`, 200 | Save is refused with a clear message |

The email channel books the cost of an agent turn when the turn completes (`EmailInboundProcessor.completed`), and a watch
does the same. A discussion has no such hook there, so its cost must be booked when it ends; until that is built, a
`GROUP` target relies on the group's own cost ceiling and team budget. For `BACKLOG`, the team's own budget applies.

### 4.8 Polling and failures

- One engine-owned schedule per watch, `watch-poll:<integrationId>`, created like `EmailPollSchedules`. The schedule
  claim makes one node poll at a time. Requests that carry the marker are refused, and users cannot edit the schedule.
- The sources of a watch are read one after another, and the poll ends at `eddi.watch.poll.max-duration` (2 minutes).
  The next poll starts with the source that has waited longest, so a slow site cannot starve the others.
- A failing source backs off on its own: `pollSeconds × 2^(failures-1)`, at most 24 hours. `Retry-After` is respected.
  `410 Gone` stops the source until it is edited.
- First fires are spread at random over the interval, so a restart does not send every request at once.
- An outage is recorded on the source and never dead-letters the schedule.

### 4.9 Security

**A feed is text written by strangers.** Whoever controls it can address the agent directly.

- Titles and summaries reach templates as data, never as template source. Control and invisible characters are removed,
  as `TeamHandoffService` does.
- `BACKLOG` defaults to `REVIEW`, so a person sees the text before a team works on it.
- The documentation must say plainly that an agent started by a watch should have only the tools it needs, with
  approval on anything that writes.
- **Origin taint is an open decision (D3).** Mail-started turns carry `TurnOrigin.EMAIL`, which stops them from widening
  access or approving themselves. Webhook turns carry none. Reusing `EMAIL` is a poor fit: it brings mail-specific rules
  with it, such as the email approval gate, and a task filed by a tainted turn taints the whole cadence run that works on
  it. A separate `FEED` origin could apply only the `EscalationGuard` rules, but about twenty classes refer to the
  email origin directly, so this is real work.

**Access.** Saving a watch needs the same roles as other channel integrations and USE access to each agent or group
target. For `BACKLOG`, the team's `accept` list is the consent. As with webhooks, USE is checked on save and not again at
delivery.

**Private sources.** Phase 1 reads public addresses only. Credentials in a URL are refused at save. Feeds behind a login
come later through `SERVICE` connections, never through a secret in the watch.

**Stored data.** Items can contain personal data, such as names in headlines. EDDI keeps title and link for the retention
period and nothing more. Deleting the watch deletes both stores' rows.

### 4.10 API, Manager and operator

| Method | Path | Purpose |
| --- | --- | --- |
| existing | `/channelstore/channels/…` | Create, read, update, delete, as for every channel |
| `POST` | `/channelstore/watch/preview` | Read the sources in a draft and show which items would be delivered. Writes nothing, starts nothing |
| `GET` | `/channelstore/channels/{id}/watch/status` | State per source, today's use, next poll |
| `GET` | `/channelstore/channels/{id}/watch/items` | Recent items with state and link to the result; paged, filterable |
| `POST` | `/channelstore/channels/{id}/watch/poll` | Poll now; at most once a minute |
| `POST` | `/channelstore/channels/{id}/watch/items/{itemKey}/redeliver` | Deliver one item again, also a filtered or baseline one |

Preview is the most important of these: it is how a designer tunes a filter without spending anything. It fetches an
address the caller chose, so it needs the same role as saving and its own rate limit.

- **Manager:** a "Source watch" type in the channel editor: source list with a test button, filter with live preview,
  delivery and limits, then a status page with recent items.
- **Platform Operator:** status and items as read tools, a short prompt pointer to the new docs page, and a revision note.
- **MCP:** none in phase 1.

### 4.11 Metrics

`eddi_watch_polls_total{outcome}` · `eddi_watch_poll_duration_seconds` · `eddi_watch_items_total{result}` (`new`,
`changed`, `filtered`, `baseline`) · `eddi_watch_deliveries_total{target,outcome}` · `eddi_watch_pending_items` ·
`eddi_watch_possible_gaps_total`. No integration, URL or title appears as a label. `MetricsDashboardCoverageTest` requires
each metric to be on a dashboard.

### 4.12 Code outline

| Piece | Where |
| --- | --- |
| `WatchChannelType`, registered through `ChannelTypeDescriptor`; no observe mode, no routing keys | `integrations/channels/types/` |
| `WatchSettings` (typed block, validation, defaults) | `configs/channels/model/` |
| `FeedReader`, `FeedItem` | `modules/ingestion/feed/`, so a knowledge-base feed source can reuse it |
| `WatchPoller`, `WatchPollScheduler`, `WatchPollSchedules`, `WatchDelivery` | `integrations/watch/` |
| `IWatchStateStore`, `IWatchItemLedger` with Mongo and Postgres implementations | `integrations/watch/ledger/` |
| A branch in `ScheduleFireExecutor` and guards in `RestScheduleStore` | next to the email ones |
| `BACKLOG` target type; source kind `watch:` | `ChannelTarget`, `SourceKind`, `TeamHandoffService` |

**Extract first:** starting a turn or a discussion, with its quota handling and cleanup, is private to
`WebhookEventHandler`. Move it into a shared `EventDispatcher` in a separate change with no behaviour change. Two copies
would drift. Do not merge the email poller into this; its mail rules are too specific.

**Adding `BACKLOG` to `ChannelTarget.TargetType`** affects every channel type. All others must refuse it on save, and
every place that treats "not `GROUP`" as "agent" must be found first.

### 4.13 Tests

- **`FeedReader`:** RSS 2.0, RDF, Atom, missing ids and dates, relative links, wrong charset, gzip, cut-off file, huge
  file, entity expansion, HTML served instead of a feed.
- **Poller**, with a fake fetcher and clock: baseline, `304`, new, changed, filtered, digest split, limits, back-off,
  fairness between sources, changed URL.
- **Crash points:** after recording and before saving the `ETag`; after the claim; after the start and before recording it.
- **Stores:** one contract test run against both databases, including two nodes claiming the same delivery.
- **Retention:** an item still listed after 90 days of `304` is not delivered again.
- **Security:** private addresses and redirects to them, template syntax in a title, a forged schedule marker.

---

## 5. F2: Evidence sheet

**Problem.** Research produces facts, but today they live in a transcript or in a shared artifact, and artifacts are
deleted with their discussion. Two newsrooms that work days apart need the same facts, and a correction must reach
everything that used them.

**Idea.** A small versioned document of claims:

```json
{
  "title": "Budget 2027 presented",
  "claims": [ {
    "id": "c1",
    "text": "The deficit for 2027 is planned at 3.2 % of GDP.",
    "status": "CONFIRMED",
    "sources": [ { "url": "https://…", "publisher": "Ministry of Finance", "kind": "PRIMARY",
                   "publishedAt": "2026-12-28", "retrievedAt": "2026-12-28T09:00:00Z", "excerpt": "…" } ]
  } ]
}
```

`status` is `CONFIRMED`, `DISPUTED`, `UNVERIFIED` or `RETRACTED`. `kind` is `PRIMARY`, `SECONDARY` or `SIGNAL`.

| Aspect | Direction |
| --- | --- |
| Storage | Own store, versioned. Written with a version check, like shared artifacts |
| Tools | `createEvidenceSheet`, `addClaim`, `updateClaim`, `readEvidenceSheet`; assembled only when the agent's configuration enables them |
| Source rule | A claim needs at least one source. The engine records whether the URL was really fetched in that run; the model cannot assert it |
| Use | An article lists the claim ids it relies on. The approver sees those claims next to the draft, through [`approvalContext`](../docs/hitl-approval-context.md) |
| Check | The existing `judge` compares the draft with the sheet, using codes such as `UNSUPPORTED_CLAIM` (see [`evaluated-generation-plan.md`](evaluated-generation-plan.md), E1) |
| Correction | Retracting or changing a claim files a task with every team whose article used it |
| Limits | 200 claims per sheet, 1,000 characters per claim, 500 per excerpt |

**Try it without code first.** A shared artifact with a `JSON_SCHEMA` validator can hold this structure within one
discussion. The prototype (§10, phase 0) shows which fields people really use. The store is built only after that.

**Open:** who may read a sheet (team space is the likely answer), and whether the document library could hold it instead
of a new store.

## 6. F3: Near-copy check

**Problem.** A `judge` can say whether a claim is supported. It is slow and unreliable at noticing that eleven words in a
row match the source.

**Idea.** A new deterministic output guardrail type, `near-copy`:

```json
{ "type": "near-copy", "action": "reprompt", "maxRetries": 2,
  "parameters": { "maxSharedWords": "12", "maxOverlapPercent": "15", "ignoreQuoted": "true" } }
```

- It compares runs of words after normalising case, punctuation and whitespace. No model call.
- Properly quoted passages do not count, up to a set length. Names and official titles may need an allow-list.
- It reports the matching passage to the approver and to the audit record. The model gets only a fixed instruction, as
  with `judge`.

**The hard part is the source text.** `GuardrailContext.retrievedContext` holds only RAG and `httpCallRag` text. Pages an
agent read through a tool are not in it, and in a group the researcher and the writer are different agents with
different conversations. The check therefore needs the excerpts of the evidence sheet, or a new way to pass fetched
sources along. F3 comes after F2 for this reason.

**Limits to document:** it finds copying, not close paraphrase, and does not work across languages. It is an editorial
aid, not legal clearance. A draft stored as an artifact is a tool argument, so `toolCallGuardrails` must run it too. An
approver's edit is not checked again.

## 7. F4: Metadata filters in retrieval

Already listed under Future Enhancements in [`docs/rag.md`](../docs/rag.md#future-enhancements). Connectors already write
metadata such as title, URL, author and modification date; retrieval cannot filter on it.

- **Wanted:** "only documents published since", language, source and tag, as configuration with template values.
- **Order:** fixed filters in the knowledge-base configuration first; filters chosen by the model later, if at all.
- **To verify first:** which metadata reaches each of the six vector stores, and which of them can filter while searching.
  Filtering afterwards returns too few results and hides the problem.

This is independent of F1–F3 and can wait. A small archive works without it.

---

## 8. The newsroom example

Shipped as configuration with a guide, not as engine code.

### 8.1 Teams

| Team | Type | Work |
| --- | --- | --- |
| **Desk** | One agent, started by the watch | Groups items by event, drops routine news, hands stories to research |
| **Research** | Standing team | Finds primary sources, fills the evidence sheet, says what is not known |
| **Newsroom, one per language** | Standing team based on `editorial-team` | Picks stories, writes, reviews; its editor approves |

A story reaches a newsroom as a handoff, which the newsroom may decline.

### 8.2 Multilingual without translation

- Each language has its own agents, prompts, style guide, sections and **human editor**.
- Writers get the evidence sheet, never another edition's article.
- The site links two articles only if both exist and come from the same sheet.
- A corrected claim creates a task in every edition that used it.
- Start with German and one other language. The second is decided by which competent editor is available, because without
  one the approval is worthless.

### 8.3 Publishing

`onApproved` makes exactly one request per approval. Changing a file through GitHub's contents API takes two, since the
current version must be read first. So EDDI calls `repository_dispatch` and a GitHub Action does the rest:

1. A person approves; EDDI sends article, metadata and `{action.idempotencyKey}`.
2. The Action validates the metadata, writes the Markdown file and commits. A key it has already seen changes nothing.
3. Astro rebuilds the site.

GitHub allows at most 10 top-level properties and less than 64 KB per dispatch
([docs](https://docs.github.com/en/rest/repos/repos#create-a-repository-dispatch-event)), enough for text but not images.
The call returns before the Action runs, so a failed build must alert someone; EDDI only knows that the request was
accepted.

Git holds published articles and their correction history. EDDI holds drafts, approvals and the audit trail. A database
is needed only for reader accounts, comments or a very large archive.

### 8.4 What happens to Newbly

Its code is from 2022 and is not reused. Worth keeping are the section list, the feed list, paragraph-level review as an
idea, and the name if it is still owned. Selection by Facebook engagement and the translation step are dropped.

### 8.5 Measuring it

Editor minutes per article, corrections per article, share of claims with a primary source, and cost per published
article. Aim for a few well-checked stories a day. If editors spend longer than writing it themselves would take, the
design has failed.

## 9. Legal limits

A summary for planning, not legal advice. **A media lawyer must confirm it before anything is published.**

- **Facts are free, wording is not.** Simple news reports have no copyright
  ([UrhG § 44](https://www.jusline.at/gesetz/urhg/paragraf/44)). Press publishers have a two-year online right with an
  exception for links and very short extracts ([§ 76f](https://www.jusline.at/gesetz/urhg/paragraf/76f)). Agency news has
  its own protection for a limited time ([§ 79](https://www.jusline.at/gesetz/urhg/paragraf/79)).
- **Machine reading can be reserved.** Text and data mining is allowed with lawful access unless the rightsholder reserves
  it ([§ 42h](https://www.jusline.at/gesetz/urhg/paragraf/42h)). Der Standard and ORF name AI crawlers in `robots.txt`, and
  [OTS](https://www.ots.at/tdmrep.json) reserves mining. Its editorial terms may still allow use, so ask APA first.
- **AI text must be labelled** when it informs the public on matters of public interest, unless a person has
  substantively reviewed it and someone holds editorial responsibility
  ([AI Act Art. 50, Commission FAQ](https://digital-strategy.ec.europa.eu/en/faqs/transparency-obligations-under-article-50-ai-act)).
  A quick click on "approve" is not review. No agent may change a text after approval, which `onApproved` ensures.

**What this means for source watch.** Each source gets `tdmReservation`: `RESERVED`, `NOT_RESERVED` or `UNKNOWN`, read from
the three places [TDMRep](https://www.w3.org/community/reports/tdmrep/CG-FINAL-tdmrep-20240510/) defines: the file
`/.well-known/tdmrep.json`, the `tdm-reservation` response header, and an HTML meta tag. The header needs a small addition,
because `FetchedPage` does not expose arbitrary headers. The value is shown in the preview and passed in the event.
Whether a reservation should also *block* a source is decision D4.

## 10. Phases

| Phase | Content | Size | Done when |
| --- | --- | --- | --- |
| **0. Prototype** | No code. Try eullm-agent (§12) on the same topics for comparison. One real event, one evidence sheet as an artifact, two articles written independently in two languages on today's EDDI | S | Two editors have judged the articles and noted the time they needed |
| **1. Watch, core** | `EventDispatcher` extraction (own PR). Then `FeedReader`, stores, poller, `AGENT` and `GROUP` targets, limits, preview and status API, metrics, docs | L | A feed item starts an agent once across two nodes, on both databases |
| **2. Watch, teams and UI** | `BACKLOG` target, Manager editor and status page, Operator | M | A desk can run without anyone calling the API |
| **3. Evidence and near-copy** | F2, then F3, shaped by phase 0 | L | An approver sees every claim and its source beside the draft |
| **4. More sources** | `page` and `sitemap` through the connector SPI, feeds behind a login, a `feed` type for knowledge bases | M | – |
| **5. Newsroom example** | Configurations, guide, GitHub Action, Astro starter in its own repository | M | An approved article appears on a test site |
| **Later** | F4 | M | – |

Phase 0 comes first because it can change F2 and F3, and could show that the idea does not work. Phase 1 does not depend
on it, since source watch is useful without a newsroom. Phase 5 can start as soon as phase 2 is done, with artifacts
standing in for evidence sheets.

## 11. Decisions for the maintainer

| # | Question | Recommendation |
| --- | --- | --- |
| D1 | Is source watch a channel type or part of knowledge-base ingestion? | **Channel type** (§4.1). It works without a knowledge base and reuses targets, access checks and polling |
| D2 | May a watch file tasks directly into a team's backlog? | **Yes, through the handoff service**, with the team's consent and `REVIEW` as default |
| D3 | Do turns started by a feed carry an origin taint? | **Yes, a separate `FEED` origin** with the `EscalationGuard` rules only. If that proves too large, ship phase 1 like webhooks, without a taint, and document it |
| D4 | Does a TDM reservation block a source? | **No, show it.** Whether a reservation applies depends on use and contract, which EDDI cannot know. Offer a deployment switch to block |
| D5 | What is the second language? | The one with an available, competent editor |
| D6 | Where does the newsroom example live? | Configurations and guide here; the Astro site in its own repository |
| D7 | Build this at all, given eullm-agent (§12)? | **Yes for F1–F3**, which are useful in EDDI without a newsroom. Decide on the newsroom example (phase 5) after comparing the two in phase 0 |

## 12. Existing projects

Searched on 2026-12-28, mostly on GitHub and in English. Descriptions come from the projects' own pages; nothing was
installed or run.

**Many small AI news projects exist, and good tools for single steps. No project was found that covers the whole flow
with native multilingual writing.** One comes close.

| Project | Licence | Covers | Differs from this plan |
| --- | --- | --- | --- |
| [eullm-agent](https://github.com/eullm/eullm-agent) | AGPL-3.0 | Finding sources, trends, cited drafts, number checks, approval, publishing to Git or WordPress | A product for one purpose; first published June 2026, one star. Other languages are reported to be translations |
| [Independent Wire](https://github.com/deniz-schwenk/independent-wire) | AGPL-3.0 | Many feeds, claims traced to sources, public dossiers | Dossiers, not a news site; no approval step found |
| [Superdesk](https://github.com/superdesk/superdesk) | AGPL-3.0 | Editorial workflow and publishing for newsrooms | No AI research or writing pipeline |
| [changedetection.io](https://github.com/dgtlmoon/changedetection.io) | Apache-2.0 | Watching web pages for changes | Watching only |

**Consequences**

- **Source watch is not a new idea,** and should not be sold as one. Its value in EDDI is that a new item reaches agents and
  teams with approvals, budgets and audit already in place.
- **Phase 4 may shrink.** changedetection.io could watch pages as a separate service and report to EDDI by webhook. Check
  first whether it can sign its requests in a scheme EDDI accepts.
- **F3 can follow known methods,** such as shingles and longest shared run. No Java library was found; the algorithm is small.
- **Do not copy code from the AGPL projects** into this Apache-2.0 repository. Learning from their design is fine.
