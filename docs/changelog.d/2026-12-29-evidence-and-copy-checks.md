## ✨ feat(groups): evidence sheets, near-copy check and knowledge base filters (2026-12-29)

**Repo:** EDDI (`feat/evidence-and-copy-checks`)

### What changed and why

Three general features for work that rests on sources. None of them knows about news.

- **Evidence sheets** ([`docs/evidence-sheets.md`](../evidence-sheets.md)). A group can keep claims with their sources beyond one discussion and share them with named groups. Changing a claim that others used files a correction task for them, subject to the receiving team's consent and limits.
- **Near-copy guardrail** (`near-copy`). Compares output, or the arguments of a tool call, with the sources of the same turn and flags long shared word runs.
- **Metadata filters** ([`docs/rag.md`](../rag.md)). A knowledge base reference can restrict retrieval by source, title, URL, document id and ingestion date. The store applies the filter while searching.
- **Manager, Workforce and Platform Operator.** The Manager configures evidence sharing, the guardrail and the filters, and shows a team's evidence sheets. Workforce shows them read-only to authors. The operator explains all three.

### Design decisions

- A knowledge base filter that cannot be built returns nothing. Only `onEmptyFilterValue: skipCondition` lets an empty value widen the search.
- Filters render from the same values as the rest of the turn, which is also what the approval of a personal knowledge base is judged by. A knowledge base that a filter refuses still records whether it is personal, so a resumed turn does not ask for approvals it does not need.
- The operator is not given the evidence endpoints: sheets hold text by outside publishers, and it is an agent with admin tools. Correction tasks in a team's handoff inbox, which it may read, still quote claim text.

### From review

- Recording a use now names the sheet version the claims were read in, and is refused when one of them changed its text or status since. Otherwise a correction made in between was never reported for that use.
- Deleting a group permanently removes the group first and its sheets second, so a stale or failed delete keeps them; a failed sheet cleanup answers 500 and the same request repeats it. A sheet created for a group that is gone is removed again. A listing fails on an unreadable sheet instead of leaving it out. Erasure and export match the user id exactly.
- The near-copy check also reads the string values of a JSON answer, and no longer adds up pieces of different sources into one run.
- The GDPR deletion result and the MCP export now count and carry the evidence sheets. Sheet creation takes part in the erasure guard, so a discussion running during an erasure cannot leave a sheet behind.
- A person's correction goes to the intake inbox of a team whose members require peer verification. The near-copy check reads structured tool-call arguments value by value, and document-library chunks carry the numeric ingestion time.

### Known limits

- `ingestedAt` is when a chunk was embedded, not when the text was published. Language and publication date are not stored on chunks, and chunks written before this change have no date to filter on until they are ingested again.
- An evidence claim's `retrievedAt` and `fetched` are not filled in yet.
- Erasing a person's data deletes the evidence sheets that person created.

### What's next

Publication date and language on chunks.
