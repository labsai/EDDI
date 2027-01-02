## ✨ feat(watch): source watch: feeds that start agents or file team tasks (2026-12-29)

**Repo:** EDDI (`feat/source-watch`)

### What changed and why

The first engine feature of [`planning/source-watch-and-newsroom-plan.md`](../../planning/source-watch-and-newsroom-plan.md). It knows nothing about news. The other three (evidence sheets, the near-copy check and knowledge base filters) landed before it in their own pull request.

- **Source watch** ([`docs/source-watch.md`](../source-watch.md)). A channel integration of type `watch` reads RSS and Atom feeds on a schedule and gives new (optionally changed) items to an agent, a group, or, with the new target type `BACKLOG`, to a standing team as one task per item. Every seen item is kept in a ledger on MongoDB and PostgreSQL. A delivery that fails or is interrupted is retried under the same delivery id, so an item can arrive twice; one that is given up or dropped is listed as failed. The first read is a baseline. Item, delivery and cost limits apply per watch. Endpoints: preview, status, items, poll now, redeliver.
  `limits.maxAttempts`, `limits.maxWaitingItems` and the deployment's preview rate (`eddi.watch.preview.max-per-minute`) are configurable, and the status answer reports the limits in effect.
  Instead of an interval a watch can be polled at fixed times (`watch.cron`, `watch.timeZone`), which makes a `CRON` schedule; the back-off under a cron starts from at most 15 minutes, so a daily watch retries a failed source at its next time.
  The daily cost budget also counts group discussions and work that goes on after an approval: each started conversation is remembered with the cost counted so far (`watch_costs`), and the difference to EDDI's own figure is booked to the day it is noticed on.
  Alert rules have a new source, `WATCH`, for reached limits, failing and stopped sources, given-up items and dropped items, once per watch (and source) and day, with no feed text.
  **Poll now** does not push the next poll out: an interval watch is polled again one interval later, a cron watch at its next time. Other heartbeats keep the documented rule that a manual fire consumes the next one.
- **Shared parts.** `EventDispatcher` now starts turns and discussions for webhooks and watches. `HandoffResult` has a `reference`, and handoffs accept the source `watch:<integrationId>`.
- **A watch counts as a channel.** A self-continuing job a watch started is not re-checked against `watch:<id>`, as for webhooks; under enforced workspaces it stopped at its first step. Agent Health has a new origin `watch`, which is not an interactive one.
- **Manager and Platform Operator.** The Manager configures watches and team backlog targets, and shows watch status, item history, watch alert rules and feed-origin badges. The operator reads a watch's status and explains the settings.

### Design decisions

- A watch files team tasks through `TeamHandoffService`, so the team's consent, intake mode and caps apply. `REVIEW` stays the default.
- A site's text-and-data-mining reservation is shown, and does not block a watch.
- The operator is not given watch items: they hold text by outside publishers, and it is an agent with admin tools. Held mail is kept from it for the same reason.
- Work a watch starts carries the origin taint `feed` (turns, discussions, backlog tasks and the cadence runs that work them): the escalation rules of a mail-started turn apply, the e-mail approval gate and reply review do not. A stored `email` taint is never lowered to `feed`. Webhooks still carry none. See [`docs/source-watch.md`](../source-watch.md#what-feed-text-is-not-protected-by).

### Known limits

- The daily cost budget of a watch is checked before a start, so running work can exceed it. It does not count models without a price, tasks filed to a team (the team budget covers them), costs a conversation does not record (background summaries, embeddings), a start that crashed before it was recorded, or work older than 7 days.
- Under enforced workspaces `WATCH` rules and alerts are not in a non-administrator's lists, because those lists are per agent.
- The operator could already read a team's intake inbox. With a watch as a source, that inbox holds feed titles and summaries.

### What's next

The newsroom example (plan section 8).
