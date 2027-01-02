## 🔒 fix(security): restricted providers and private configurations could be reached through a side door (2027-01-01)

**Repo:** EDDI (`fix/restricted-provider-doors`)

### What changed and why

Findings M12, M13, L16 and L17 of the security review of 2027-01-01.

- **A parser could run Bedrock for an editor.** Only an administrator may choose a provider that uses the server's own
  cloud identity, but a parser's `semanticFallback.embeddingProvider` was never checked: not in the parser store, not
  for a parser step written inline in a workflow, and not for a workflow a sync creates. All three now ask
  `LlmProviderAuthorPolicy`, and an editor can still edit everything else in a parser an administrator set up.
- **An LLM task could use anybody's configuration.** `documents.large.summary.llm` and `documents.index.rag` name
  another configuration by id, and the engine used the key, endpoint or cloud identity stored there without asking
  whether the author could even read it. The new `ConfigurationReferenceAccess` checks it on every write (create,
  update, patch, duplicate, import, sync) and again at run time, for the agent's owner. An id that does not exist and
  one you may not view get the same answer.
- **The author hears about it before a user does.** Saving or deploying an agent, and its deployment preflight, warn with
  `NAMED_CONFIGURATION_NOT_USABLE` when its owner may not view what a task names.
- **An import or a sync leaves such a reference out** instead of failing: an id of another instance means nothing here. The
  result names it. A sync update refused with a 403 now reports the store's reason.
- **A logging flag carried over without its value.** An administrator's `"${vars:debug}"` let an editor write
  `"true"`. The value now counts.
- **`logRequestsAndResponses` logged whole prompts at INFO.** It now behaves like the two other flags: not passed to the
  provider client, honoured by EDDI's shortened DEBUG lines.
- **A Bedrock guardrail is the administrator's.** An editor can no longer change or remove `guardrailId`,
  `guardrailVersion` or `guardrailStreamMode` on an administrator's task.
- An imported or synced parser's `config.uri` (another parser) needs VIEW, as on a REST save.

### Design decisions

- The run-time check asks for the agent's **owner** (or its team space), as the Slack notification check does, with the
  owner's teams from the user directory, as the re-check of a continuation does, but not from a sign-in older than
  `eddi.workspaces.directory.stale-after`. With the directory off, only the owner's own access and the agent's team space
  count; the save passes, and the notice on the agent says when it will not work. Nothing
  stores whether an owner is an administrator, so an agent an administrator wired to a private configuration stops until
  that configuration is shared. The upgrade guide says how.
- An editor may not point a task at a configuration on a restricted provider even when they may view it. A workflow step
  that names such a configuration is still judged by VIEW alone.
- Workflow steps are compared by how often a restricted setting occurs among the steps of a type, not by position or whole
  content. Adding a step before an administrator's, or a cascade that moves a parser step's dictionary to a new version,
  does not count as a change of its provider; a second step with the same setting does.
- There is no second check in `EmbeddingModelFactory`: no document records that an administrator wrote it, and a check
  that guessed would break the ones they did write.

### Open

- A parser an editor put on Bedrock or Vertex before the upgrade, and a task that names a configuration on a restricted
  provider, keep running; the upgrade note says what to look for. No document records who wrote it: the marks on agents and
  workflows say who assembled them, and an editor's cascade over an administrator's task clears them.
- Whether an editor with VIEW may keep running a restricted provider through a workflow step is a product decision.
- Without `stale-after`, an owner who left a team and never signs in again keeps its configurations usable for their agents.
- An indexing job already queued when a share is withdrawn still indexes its one document.
- Vertex embeddings do not build at all today (`publisher` is never set). Fixing that is safe only now that the parser
  and workflow stores are checked.

**Files:** [`ConfigurationReferenceAccess.java`](../../src/main/java/ai/labs/eddi/engine/documents/ConfigurationReferenceAccess.java),
[`LlmProviderAuthorPolicy.java`](../../src/main/java/ai/labs/eddi/engine/security/LlmProviderAuthorPolicy.java),
[`RestParserStore.java`](../../src/main/java/ai/labs/eddi/configs/parser/rest/RestParserStore.java),
[`RestWorkflowStore.java`](../../src/main/java/ai/labs/eddi/configs/workflows/rest/RestWorkflowStore.java)
