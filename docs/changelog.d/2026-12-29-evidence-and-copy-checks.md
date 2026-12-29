## ✨ feat(groups): evidence sheets, near-copy check and knowledge base filters (2026-12-29)

**Repo:** EDDI (`feat/evidence-and-copy-checks`)

### What changed and why

Three general features for work that rests on sources. None of them knows about news.

- **Evidence sheets** ([`docs/evidence-sheets.md`](../evidence-sheets.md)). A group can keep claims with their sources beyond one discussion and share them with named groups. Changing a claim that others used files a correction task for them.
- **Near-copy guardrail** (`near-copy`). Compares output, or the arguments of a tool call, with the sources of the same turn and flags long shared word runs.
- **Metadata filters** ([`docs/rag.md`](../rag.md)). A knowledge base reference can restrict retrieval by source, title, URL, document id and ingestion date. The store applies the filter while searching.
- **Manager, Workforce and Platform Operator.** The Manager configures evidence sharing, the guardrail and the filters, and shows a team's evidence sheets. Workforce shows them read-only to authors. The operator explains all three.

### Design decisions

- A knowledge base filter that cannot be built returns nothing. Only `onEmptyFilterValue: skipCondition` lets an empty value widen the search.
- Filters render from the same values as the rest of the turn, which is also what the approval of a personal knowledge base is judged by. A knowledge base that a filter refuses still records whether it is personal, so a resumed turn does not ask for approvals it does not need.
- The operator is not given evidence sheets: they hold text by outside publishers, and it is an agent with admin tools. Held mail is kept from it for the same reason.

### Known limits

- `ingestedAt` is when a chunk was embedded, not when the text was published. Language and publication date are not stored on chunks, and chunks written before this change have no date to filter on until they are ingested again.
- An evidence claim's `retrievedAt` and `fetched` are not filled in yet.
- Erasing a person's data deletes the evidence sheets that person created.

### What's next

Publication date and language on chunks.
