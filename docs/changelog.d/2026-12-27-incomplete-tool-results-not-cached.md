## 🐛 fix(tools): results that are not complete are not cached (2026-12-27)

**Repo:** EDDI (`fix/incomplete-tool-results-not-cached`)

Follow-up to the tool result cache changes of `fix/delegation-and-group-scope`. For HTTP-call and A2A tools it matters only where a task opted them into caching with `toolCacheScopes`; nothing needs configuration.

- A `forEach` HTTP call with failed items is no longer cached, so the next call tries again. The model, the metrics and the quotas see its `207` as before: the tool run signals it with `ToolExecutionService.RanIncompletely`, which only the result cache acts on. Counting `207` as a failed call was not taken, because part of the work was done and is paid for.
- The failure texts of an A2A call now start with `Error:` (`Error: A2A agent returned HTTP 503`), and a weather answer that cannot be read is a `ToolFailureException`. Both are failed calls everywhere: not cached, given back to a `toolQuotas` rule, seen by the repeat guard and shown as `error` in the `tool_result` event.
- An A2A task without a final answer (still working, needs more input or authentication) is not cached either, by the same signal: the next call asks the peer again instead of repeating that text for the TTL. It stays a successful call for the model, the metrics and the quotas.
