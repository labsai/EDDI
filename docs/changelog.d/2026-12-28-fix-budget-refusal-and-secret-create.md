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
