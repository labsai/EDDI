## ✨ feat(watch): source watch, evidence sheets, near-copy check and knowledge base filters (2026-12-29)

**Repo:** EDDI (`feat/source-watch`)

### What changed and why

The four engine features of [`planning/source-watch-and-newsroom-plan.md`](../../planning/source-watch-and-newsroom-plan.md). None of them knows about news.

- **Source watch** ([`docs/source-watch.md`](../source-watch.md)). A channel integration of type `watch` reads RSS and Atom feeds on a schedule and gives new (optionally changed) items to an agent, a group, or, with the new target type `BACKLOG`, to a standing team as one task per item. Every seen item is kept in a ledger on MongoDB and PostgreSQL, so an item is delivered at least once and normally once. The first read is a baseline. Item, delivery and cost limits apply per watch. Endpoints: preview, status, items, poll now, redeliver.
- **Evidence sheets** ([`docs/evidence-sheets.md`](../evidence-sheets.md)). A group can keep claims with their sources beyond one discussion and share them with named groups. Changing a claim that others used files a correction task for them.
- **Near-copy guardrail** (`near-copy`). Compares output, or the arguments of a tool call, with the sources of the same turn and flags long shared word runs.
- **Metadata filters** ([`docs/rag.md`](../rag.md)). A knowledge base reference can restrict retrieval by source, title, URL, document id and ingestion date. The store applies the filter while searching.
- **Shared parts.** `EventDispatcher` now starts turns and discussions for webhooks and watches. `HandoffResult` has a `reference`, and handoffs accept the source `watch:<integrationId>`.
- **Manager and Platform Operator.** The Manager configures watches, team backlog targets, evidence sharing and filters, and shows watch status, item history and evidence sheets. The operator reads a watch's status and explains the settings.

### Design decisions

- A watch files team tasks through `TeamHandoffService`, so the team's consent, intake mode and caps apply. `REVIEW` stays the default.
- A knowledge base filter that cannot be built returns nothing. Only `onEmptyFilterValue: skipCondition` lets an empty value widen the search.
- A site's text-and-data-mining reservation is shown, and does not block a watch.
- Filters render from the same values as the rest of the turn, which is also what the approval of a personal knowledge base is judged by. A knowledge base that a filter refuses still records whether it is personal, so a resumed turn does not ask for approvals it does not need.
- The operator is not given watch items or evidence sheets: they hold text by outside publishers, and it is an agent with admin tools. Held mail is kept from it for the same reason.
- Work a watch starts carries the origin taint `feed` (turns, discussions, backlog tasks and the cadence runs that work them): the escalation rules of a mail-started turn apply, the e-mail approval gate and reply review do not. A stored `email` taint is never lowered to `feed`. Webhooks still carry none. See [`docs/source-watch.md`](../source-watch.md#what-feed-text-is-not-protected-by).

### Known limits

- The daily cost budget of a watch does not count group discussions, or work that continues after an approval.
- A reached limit is only logged.
- The operator could already read a team's intake inbox. With a watch as a source, that inbox holds feed titles and summaries.
- `ingestedAt` is when a chunk was embedded, not when the text was published. Language and publication date are not stored on chunks, and chunks written before this change have no date to filter on until they are ingested again.
- An evidence claim's `retrievedAt` and `fetched` are not filled in yet.
- Erasing a person's data deletes the evidence sheets that person created.

### What's next

Publication date and language on chunks, and the newsroom example (plan section 8).
