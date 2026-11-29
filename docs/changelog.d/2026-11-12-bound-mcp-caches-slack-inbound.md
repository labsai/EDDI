## 🐛 fix(mcp, slack): bound the MCP client cache and Slack inbound processing (2026-11-12)

**Repo:** EDDI (`fix/bound-mcp-caches-slack-inbound`)

### What changed and why

**MCP client and tool caches were unbounded.** `McpToolProviderManager` kept its
MCP clients, discovered tool lists and circuit-breaker timestamps in plain
`ConcurrentHashMap`s that never evicted. Each distinct server URL + credential +
timeout combination ever used kept an open client for the life of the process.
And the client was built inside `computeIfAbsent`, so the `initialize` handshake
ran while holding the map bin: a slow or hanging server stalled lookups for
unrelated servers hashed to the same bin.

- The client cache is now a Caffeine `AsyncCache`, bounded by
  `eddi.mcp.client-cache.max-size` (default `256`) and
  `eddi.mcp.client-cache.expire-after-access-ms` (default `1800000`, 30 minutes).
  When the cache evicts a client, a removal listener closes it on Caffeine's
  executor, never on the caller's thread, and logs any close error without
  rethrowing it. The evicted key's cached tool list is dropped with it, so the
  next discovery lists the tools again over a fresh connection.
- Discovered MCP tool executors no longer pin the client they were discovered
  on. Each call leases the server's current cached client for its duration,
  reconnecting if the old one was evicted. Before this, with
  `max-size=1`, `discoverTools([A, B])` could evict and close A's client while
  A's tools were already in the result, and every later call to them reached
  the closed client. A client that is removed from the cache (by eviction,
  `closeClient` or secret rotation) while a call or a discovery still holds it
  is closed when the last of those finishes, not under it. The resource
  bridge's `<name>_list_resources` and `<name>_read_resource` calls lease the
  client the same way. A removed client is
  marked retired and is never leased again. The substitute executor keeps the
  tool's fixed name and the attribute policy that `McpToolProvider` uses.
  Cancelling an async call cancels the MCP call itself. A call that has to
  rebuild its client goes through discovery's circuit breaker, so a server that
  is down fails fast instead of costing every call a connect timeout.
- A failed client build is counted towards the breaker once, on the building
  thread, however many callers were waiting on it — one blip with three callers
  waiting used to open the circuit and take the server out of discovery for a
  minute. Both paths classify alike: credential failures, authentication
  challenges, configuration errors (`IllegalArgumentException`) and a client
  retired under the lease are not counted. A successful rebuild clears the
  server's failures, as a successful discovery does.
- A client is built **outside** any lock. The first caller claims the key with an
  empty future and builds on its own thread. Concurrent callers for the same key
  wait for that future and share the one client. Callers for other keys never wait
  on it. If the build fails, the claim is released, so the next call tries again.
- When the tool cache serves a hit, it touches the client's cache entry, so a
  client whose tools are offered every turn does not look idle between calls.
- The tool cache and the circuit-breaker map are bounded the same way. The
  circuit-breaker entry now expires one window (60 s) after its last failure. By
  then no timestamp in it can open the circuit, so the breaker gives the same
  answers. It is deliberately not cleared on client eviction: closing an idle
  client says nothing about whether its server is healthy.
- Shutdown, secret rotation and `closeClient` remove the entries one by one and
  close the clients synchronously. A client still being built when its entry is
  dropped is closed as soon as its build finishes, instead of leaking.
- The server URL named in a close warning, an open-circuit error and a
  retired-client error goes through `UriRedactor`, as the listing-limit close
  warning it replaced did: a token in the URL's query is not written to the log
  or returned to the model in the tool error.

**Files:** [`McpToolProviderManager.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/McpToolProviderManager.java),
[`McpClientCacheBoundsTest.java`](../../src/test/java/ai/labs/eddi/modules/llm/impl/McpClientCacheBoundsTest.java),
[`McpToolProviderManagerAdditionalTest.java`](../../src/test/java/ai/labs/eddi/modules/llm/impl/McpToolProviderManagerAdditionalTest.java)
(its reflective seeding helper follows the new field type),
[`configuration-reference.md`](../configuration-reference.md), [`mcp-client.md`](../mcp-client.md).

**Slack inbound events had no concurrency bound, and a missing `event_id` broke de-duplication.**
`SlackEventHandler` handed every event to a virtual-thread-per-task executor, which
has no limit. A burst of events, or of Slack's retries, started as many concurrent
turns as there were events. A payload without an `event_id` also failed. The
node-local dedup cache threw an NPE on the null key, so the webhook answered 400
and never processed the event. The shared (cluster) cache turned the null into the
string `"null"`, so every id-less event after the first was dropped as a
duplicate.

- Admission is now two semaphores around the existing executor.
  `eddi.slack.max-concurrent-events` (default `32`) events run at once, and
  `eddi.slack.max-queued-events` (default `256`) more may wait. The webhook
  thread only calls `tryAcquire`, so it never blocks.
- Past that limit the Events API webhook answers **503 with `Retry-After: 1`**
  instead of 200. The handler takes capacity **before** it claims the
  `event_id`, so a refused event holds no claim and Slack's redelivery is
  processed rather than skipped. Claiming first left a gap: a retry arriving
  between the claim and the refusal was answered 200 as a duplicate, the first
  delivery then got 503, and Slack, having had its 200, never redelivered. The
  admission permit sum is computed as a `long` and saturated at
  `Integer.MAX_VALUE`; `max-queued-events=2147483647` wrapped it negative, and
  every event was refused. WARN logs are throttled to
  one every 10 s. `handleEventAsync` returns an `Admission`
  (`ACCEPTED`/`DUPLICATE`/`OVERLOADED`), and only `OVERLOADED` changes the HTTP
  answer.
- A missing or blank `event_id` skips de-duplication, and the event is processed.
- An observer's (observe-mode) turn now runs on the worker that admitted its
  event. It used to be submitted to the executor again, so the handler returned,
  released its slot, and with `max-concurrent-events=1` a second observed
  message started a second turn while the first was still running.
- An accepted event that is still waiting for a slot when shutdown interrupts
  it (after the 10 s grace period) is logged at WARN with its `event_id`. Slack
  got a 200 for it and will not redeliver it, so it was lost without a trace.

**Files:** [`SlackEventHandler.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackEventHandler.java),
[`SlackConfig.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackConfig.java),
[`RestSlackWebhook.java`](../../src/main/java/ai/labs/eddi/integrations/slack/rest/RestSlackWebhook.java),
[`SlackInboundAdmissionTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackInboundAdmissionTest.java),
[`RestSlackWebhookTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/rest/RestSlackWebhookTest.java).

### Design decisions

- A per-key future, not "build, then put-if-absent and close the loser": two
  callers racing on a cold key now cost one handshake, not two.
- No new meter. The existing `eddi.mcp.discovery` counter is unchanged.
- Slack overflow is answered with a retryable status, not dropped with a WARN.
  The webhook already acknowledges an event before processing it, so a 503 costs
  nothing against Slack's 3-second window, and Slack redelivers what it got no
  2xx for. Dropping the event would lose a user's message without a trace. The
  A2A limiter answers 503 the same way.
- No dedup key is derived from `channel` + `ts` for an id-less event: Slack
  delivers a message and its `app_mention` as two events with the same `ts`.
- `docs/slack-integration.md` is not touched, because open PR #1342 rewrites it.
- Waiting events are not persisted across a shutdown. That needs a durable
  inbound queue, and an event that is already running is interrupted at the
  same point anyway. The 10 s grace period lets waiting events run, and an
  event dropped after it is logged.
- Group discussions stay outside the bound, as before: the discussion runs on
  the group service's own background thread, and the waiter submitted for
  follow-up routing only waits for it.
