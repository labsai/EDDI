## 🐛 fix(tools): results that are not complete are not cached (2026-12-27)

**Repo:** EDDI (`fix/incomplete-tool-results-not-cached`)

Follow-up to the tool result cache changes of `fix/delegation-and-group-scope`. For HTTP-call and A2A tools it matters only where a task opted them into caching with `toolCacheScopes`; nothing needs configuration.

- A `forEach` HTTP call with failed items is no longer cached, so the next call tries again. The model, the metrics and the quotas see its `207` as before: the tool run signals it with `ToolExecutionService.RanIncompletely`, which only the result cache acts on. Counting `207` as a failed call was not taken, because part of the work was done and is paid for.
- The failure texts of an A2A call now start with `Error:` (`Error: A2A agent returned HTTP 503`), and a weather answer that cannot be read is a `ToolFailureException`. Both are failed calls everywhere: not cached, seen by the repeat guard and shown as `error` in the `tool_result` event.
- An A2A task without a final answer (still working, needs more input or authentication) is not cached either, by the same signal: the next call asks the peer again instead of repeating that text for the TTL. It stays a successful call for the model, the metrics and the quotas.
- **A remote tool's answer does not decide whether its call is counted by `toolQuotas`.** An A2A call keeps its count once its request was sent, also when the peer answers with an HTTP error, a JSON-RPC error, a failed task or something unreadable. Only a call that sent nothing gives it back (a refused credential or target, a connection that was never made). An MCP call keeps its count once the server answered, with a result or an error result. A reply that reads like EDDI's own "not executed" (`{"status":"NOT_EXECUTED"}`, `{"status":"DENIED"}`) reaches the model as `The remote tool answered: …` and counts as a call that ran, for the repeat guard too; what EDDI writes itself is read as before. HTTP-call tools keep their documented rule: a status other than 2xx gives the count back.
- The refusal of an A2A call with files under an email sender role's tool ceiling starts with `Error:`, as the plain call's does. A file call whose connection was never made is no longer recorded as sent.

### Numbers that change: tool success and failure counters

- `eddi_tool_execution_failure_total` now also counts a failure the tool **returned** (a text starting with `Error:`, an HTTP call's `{"error": …}` or a status other than 2xx). Until now these were in `eddi_tool_execution_success_total`, while the `tool_result` event and the trace already showed an error. The counter, the `execute_tool` span (`error.type=tool_error`) and the event now read one classification (`ToolOutcomeClassifier`). A result that says the call did not run is in neither counter.
- After the upgrade the failure rate on the dashboards rises and the success rate falls by these calls, with no change in how the tools behave. The `EddiToolFailureRatio` alert can fire for a tool that often answers 404; exclude such a tool by its `tool` label. Agent Health is not affected: it reads the trace.
