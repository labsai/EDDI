## 🔒 fix(security): a failed turn tells a vault refusal by audience (2026-12-23)

**Repo:** EDDI (`fix/secret-and-provider-gaps`), [#1744](https://github.com/labsai/EDDI/issues/1744)

### What changed and why

When a task failed because a `${vault:…}` reference does not exist, is not granted or may not go to that host,
the turn's `taskErrors`, `error.message` and the stream's `task_failed` event carried EDDI's own refusal with
everything between braces cut out (`Vault secret $(details omitted) is not resolved for agent 'a1': …`). A chat user
still read the agent id, the destination host or the parameter name, and an administrator could not read which
reference was meant. A conversation *start* already answers by audience; a turn now does too.

- The stored `taskErrors` entry now holds a generic sentence, so every reader is safe by default: `say`, the
  stream, a read of the stored conversation, `/v1`, A2A, the channels, MCP, group transcripts and data exports.
- The full text is kept in the internal step datum `audit:restricted_task_errors`, which no projection returns. `say`,
  resume, the stream, the conversation read, the conversation store and the MCP tools put it back for an
  `eddi-admin`, or an `eddi-editor` with VIEW on the agent, the rule of `RestAgentEngine`. It is in the server log
  either way.
- Turns stored before this change are made generic when they are read. An earlier release cut the reference out of the
  text, so an entry it stored with `$(details omitted)` counts as one, whichever kind of reference it was. New entries
  are marked as judged in `audit:restricted_task_errors`, so a failure that names another reference (`${caller:token}`,
  `${connection:x}`) still tells every caller its reason.

### Decisions

- The caller is judged on the request thread and carried into the callbacks, because a turn finishes on another thread.
- `/v1`, A2A, the channels and a data export always carry the generic sentence, for an administrator too: their
  formats have no place for a per-reader answer.
- A failure that names no vault reference is unchanged.
- The full approval status (`approval-status?detail=full` and MCP `get_approval_status`) strips the full text for
  anyone outside that audience, as the raw conversation read does.
- A rerun that keeps a turn's `taskErrors` entry keeps its full text too; one that removes the entry removes both.
- The datum is named `audit:*` so that a node on an earlier release, which does not know it, withholds it from its
  detailed view and, for a caller without VIEW, from its raw read. Where that VIEW is open to everyone
  (workspaces off), such a node still shows it on the raw read and the full approval status.

**Files:** [`RestrictedTaskErrors.java`](../../src/main/java/ai/labs/eddi/engine/memory/RestrictedTaskErrors.java), [`ConfigurationDetailAudience.java`](../../src/main/java/ai/labs/eddi/engine/security/ConfigurationDetailAudience.java), [`LifecycleManager.java`](../../src/main/java/ai/labs/eddi/engine/lifecycle/internal/LifecycleManager.java), [`ConversationMemoryUtilities.java`](../../src/main/java/ai/labs/eddi/engine/memory/ConversationMemoryUtilities.java), [`RestAgentEngine.java`](../../src/main/java/ai/labs/eddi/engine/internal/RestAgentEngine.java), [`RestAgentEngineStreaming.java`](../../src/main/java/ai/labs/eddi/engine/internal/RestAgentEngineStreaming.java), [`RestConversationStore.java`](../../src/main/java/ai/labs/eddi/engine/memory/rest/RestConversationStore.java), [`McpConversationTools.java`](../../src/main/java/ai/labs/eddi/engine/mcp/McpConversationTools.java), [`GdprComplianceService.java`](../../src/main/java/ai/labs/eddi/engine/gdpr/GdprComplianceService.java), [`RestrictedTaskErrorsTest.java`](../../src/test/java/ai/labs/eddi/engine/internal/RestrictedTaskErrorsTest.java)

## 🔒 fix(llm): a variable an editor can write no longer points a restricted provider (2026-12-23)

**Repo:** EDDI (`fix/secret-and-provider-gaps`), [#1621](https://github.com/labsai/EDDI/issues/1621)

### What changed and why

The authoring check compares a configuration's text, so `"modelId": "${vars:m}"` on an administrator's Bedrock task
passed as unchanged while an editor changed the variable, and with it the model, region or endpoint used on the
server's own cloud identity. `ChatModelRegistry` now refuses a restricted provider with such a parameter on all three
build paths, before the cache is consulted, and when the document bridge asks it to expand a model's variables, since
the build that follows only sees the values. A template reading `vars` (`{vars.m}`) is refused too, on the parameter
as written, for a task, cascade step and judge. The parameters are the ones `LlmProviderAuthorPolicy` protects, which
now also count `accessToken`, `organizationId`, `customHeaders`, `customQueryParams` and `customParameters`; a
non-administrator can therefore no longer change those on a restricted provider either.

- **Upgrade:** a stored configuration that does this stops building its model. A `[LLM-PROVIDER]` warning at startup
  names LLM, agent, group and knowledge-base (`companionText`) configurations (at most 50, current versions), and
  says when the check was incomplete. See the upgrade note in [Security](../security.md#llm-provider-settings-only-an-administrator-may-author).
- A refused cascade judge fails the cascade before any step runs unless `heuristic.fallbackWhenJudgeUnavailable` is on,
  as a refused judge `type` already does.
- The refusal is told by audience like a vault refusal: provider and parameter go to an administrator, or an editor who
  may view the agent. A conversation start that hits it answers `422 agent_misconfigured` instead of
  `agent_start_failed`.

### Decisions

- **The `default` tenant counts as administrator-only while workspaces are enforced.** Every path that builds a model
  expands short-form references in `default`; only the grant check passes another tenant, and it builds nothing. So a
  space's variable cannot shadow it. If enforcement is unknown, the reference is refused.
- `platform.*` is administrator-only except in a space's tenant, where the space endpoint does not reserve the prefix.
- A resumed turn whose model is refused keeps the trace of the tools that ran before the pause, whatever the refusal
  is, so that the next turn does not repeat a write. A refused `companionText` model stops the whole source run, which
  the upgrade note now says.
- Not covered, and documented: other template expressions such as `{context.region}` or `{snippets.x}`, and
  restricted embedding providers.

**Files:** [`RestrictedProviderPointing.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/RestrictedProviderPointing.java), [`RestrictedProviderPointingStartupCheck.java`](../../src/main/java/ai/labs/eddi/engine/security/RestrictedProviderPointingStartupCheck.java), [`LlmProviderAuthorPolicy.java`](../../src/main/java/ai/labs/eddi/engine/security/LlmProviderAuthorPolicy.java), [`ChatModelRegistry.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/ChatModelRegistry.java), [`CascadingModelExecutor.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/CascadingModelExecutor.java), [`RestrictedProviderPointingTest.java`](../../src/test/java/ai/labs/eddi/modules/llm/impl/RestrictedProviderPointingTest.java), [`RestrictedProviderPointingStartupCheckTest.java`](../../src/test/java/ai/labs/eddi/engine/security/RestrictedProviderPointingStartupCheckTest.java)
