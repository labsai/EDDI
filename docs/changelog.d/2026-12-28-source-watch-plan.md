## 📝 docs(planning): plan for source watch and a newsroom example (2026-12-28)

**Repo:** EDDI (`feat/source-watch`)

### What changed and why

A new plan, [`planning/source-watch-and-newsroom-plan.md`](../../planning/source-watch-and-newsroom-plan.md), and its row in the "Planned" table of [`AGENTS.md`](../../AGENTS.md). No code. It asks what EDDI needs to run a news operation from observation to publishing, and finds four general gaps: acting on new feed items (source watch, specified in detail), a durable record of claims and sources, a near-copy guardrail, and metadata filters in retrieval.

### Design decisions proposed

- Source watch is a new channel type, not an extension of knowledge-base ingestion: it must work without a knowledge base, and the channel model already has targets, access checks and an engine-owned poll.
- News-specific logic stays out of the engine. It becomes an example made of configurations, with an Astro site in its own repository.
- The multilingual site has one newsroom per language sharing evidence, not translated articles.

### What's next

The maintainer decides the questions in section 11 of the plan. Phase 0, a prototype without code, can start before that.
