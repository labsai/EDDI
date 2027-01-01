## ✨ feat(llm): TrustedRouter as a named OpenAI-compatible provider (2026-12-28)

**Repo:** EDDI (`feat/trustedrouter-provider`)

**What changed and why.** `trustedrouter` is now an LLM task `type` of its own, next to `openrouter`, so a configuration needs only an API key. It is a registry entry like the other named providers: no new builder code.

- **Preset** (`openai-compatible-providers.json`, mirrored in the Manager's provider picker): endpoint `https://api.trustedrouter.com/v1`, default model `trustedrouter/auto`, and the same model suggestions as `openrouter`. As with every provider, any other model id can be typed in; the public list is at `https://api.trustedrouter.com/v1/models`.
- **Model settings** (`model-parameters.json`): everything the OpenAI builder accepts, plus `topK`, `minP` and `repetitionPenalty`. `reasoningEffort` is sent as `reasoning_effort`. OpenRouter's own request fields (`provider.*`, `plugins`, `models`, `route`) are not offered as settings and the preset does not add them; `customParameters` can still send them.
- **App name.** The preset sends `X-Title: EDDI`, so TrustedRouter can see that the usage came from EDDI. `appTitle` or an `X-Title` in `customHeaders`, in any letter case, replaces it. The header goes to this provider only.
- **Platform Operator.** Its instructions list each provider's suggested models, so they now include TrustedRouter's. Existing operators get this through the usual upgrade (revision note `2026-12-28-trustedrouter-provider`).
- **JSON mode** is off by default, as for `openrouter`, because support depends on the routed model. Set `jsonResponseFormat: "on"` per task where the model has it.

See [OpenAI-compatible providers](../langchain.md#openai-compatible-providers).
