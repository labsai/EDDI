## 🛡️ fix(setup): wizard-created JSON agents get fallback settings (2026-12-28)

**Repo:** EDDI (`fix/setup-json-agent-fallback`)

An agent created with quick replies or sentiment analysis answers in JSON (`convertToObject`), but the setup code wrote no fallback. EDDI therefore warned about its own config on every deployment ("convertToObject is on but there is no fallback path"), and a failed or unusable reply reached the user as an error or an empty answer.

- `AgentSetupService.createLlmConfig` now writes `responseValidation` (one re-ask for an empty, truncated or non-JSON reply, then a fallback message in `htmlResponseText`) and `onError: fallback` for these agents. It applies to the wizard, `setup_agent` and `create_api_agent`, for every provider.
- **Decision: agents that answer in plain text get neither.** They do not trigger the warning, and a policy that can replace the answer would buffer it, which would cost them live streaming. JSON agents have `addToOutput=false` and streamed nothing before.
- **Decision: existing agents are not changed**, neither by a migration nor by API-agent sync. The two blocks can be added by hand.
- Trade-off: with `onError: fallback` a wrong API key or model name shows the user the fallback message instead of an error. The cause is in the log and under `llm:error:<taskId>`.
- The Platform Operator is not affected: it is provisioned without quick replies and sentiment analysis, so its prompt and allow-list need no change.
- A re-ask is a second billed model call, at most one per turn.

**Files:** [`AgentSetupService.java`](../../src/main/java/ai/labs/eddi/engine/setup/AgentSetupService.java), [`llm-resilience.md`](../llm-resilience.md)
