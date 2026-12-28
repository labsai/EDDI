## 🐛 fix(llm): a used-up budget no longer asks the user to try again (2026-12-28)

**Repo:** EDDI (`fix/budget-refusal-secret-create-slack-config`)

### What changed and why

A model call refused because the conversation's `maxCostPerConversationUsd` or the tenant's `maxMonthlyCostUsd` is used up
answered with the general fallback sentence, which ends "Please try again." — it cannot work. Without a configured
`fallbackMessage` such a refusal (`conversation_ceiling`, `tenant_budget`) now serves "I'm sorry, I can't answer this
because a usage limit has been reached." It names no amount and no setting.

- A configured `responseValidation.fallbackMessage` still wins, also on a budget refusal. No new config field.
- Other refusals (quota store or delegation accounting unreadable, unpriced model) keep the general sentence.
- Status codes, conversation state, the `fallback` flag and `llm:spend_refused:<taskId>` are unchanged.

**Files:** [`LlmFallbackHandler.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/LlmFallbackHandler.java),
[`LlmConfiguration.java`](../../src/main/java/ai/labs/eddi/modules/llm/model/LlmConfiguration.java),
[`langchain.md`](../langchain.md)

## 🐛 fix(vault): concurrent creates of one secret answer 201 once and keep its grant (2026-12-28)

**Repo:** EDDI (`fix/budget-refusal-secret-create-slack-config`)

### What changed and why

The store itself was already safe: the insert is atomic on MongoDB (unique index) and PostgreSQL
(`ON CONFLICT DO NOTHING`), a row holds one caller's value and nonce, and a request that loses the insert updates the
winner's row. Two things above it used the read made before the write:

- `PUT /secretstore/secrets/{tenantId}/{keyName}` answered **201** to every request that had seen no secret. It now
  answers 201 only when its own write inserted the row, and 200 otherwise.
- Under `eddi.vault.grant-enforcement` `warn` or `off`, a create without `allowedAgents` writes `["*"]`. A request that
  lost the race wrote that over the grant the winner had just stored. The default now goes only into an inserted row
  (`ISecretProvider.storeGrantingAllOnCreate`). The space-secret endpoint had the same write and uses the same method.

The value is still last-writer-wins, as for two updates, and lists a request does send still apply.

**Files:** [`RestSecretStore.java`](../../src/main/java/ai/labs/eddi/secrets/rest/RestSecretStore.java),
[`RestSpaceResources.java`](../../src/main/java/ai/labs/eddi/engine/security/spaces/rest/RestSpaceResources.java),
[`VaultSecretProvider.java`](../../src/main/java/ai/labs/eddi/secrets/impl/VaultSecretProvider.java),
[`ISecretProvider.java`](../../src/main/java/ai/labs/eddi/secrets/ISecretProvider.java)
