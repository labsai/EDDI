## Discord: merge of main and review round 6 (2026-12-12)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

Merged `main` again (OpenAI Responses API routing); the MCP tool count stays 136 and the operator
revision is main's plus one (115).

- **Rate limits.** A 429 on a resource bucket now holds that bucket until its `Retry-After` has
  passed, even when the answer still reports remaining capacity, and a later answer never shortens
  the hold. A global 429 pauses only the bot that met it (keyed by a digest of its token) and never an
  interaction-webhook call, which Discord leaves out of the global bot limit.
- **Delivery.** A chunk answer of only line breaks is dropped instead of sent (Discord refuses empty
  content, which stopped the rest of the reply). When Discord says the interaction webhook is gone
  (10015, 10062, 50027), the remaining chunks go out with the bot token from the chunk that failed.
- **Threads.** After a lost answer to the thread creation, the same message is asked again (160004
  means the thread exists) before a second starter message is posted. A group-thread label is never
  cut inside a surrogate pair.
- **Metrics.** `eddi_discord_requests_refused_total{reason="cluster_unavailable"}` and
  `eddi_discord_app_events_total{event="application_authorized",outcome="guild_not_allowed"}` start at
  0, so the first occurrence is a step a `rate()` sees.
- **Docs.** The `204` of a deauthorization is sent when the erasure is queued; a node stop before it
  runs leaves the data, with no metric.
