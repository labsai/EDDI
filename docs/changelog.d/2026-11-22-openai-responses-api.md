## 🔧 fix(llm): OpenAI models that call tools only through the Responses API get it (2026-11-22)

**Repo:** EDDI (`fix/openai-responses-api`)

### What changed and why

OpenAI documents that `gpt-6-astra`, `gpt-6.1-sol` and `gpt-6.1-terra` call tools only through the
[Responses API](https://developers.openai.com/api/docs/guides/function-calling). `gpt-6-luna` calls them on Chat
Completions only with `reasoning_effort: none`, and `o1-pro` / `o3-pro` are not served on Chat Completions at all.
EDDI built every `openai` model as `OpenAiChatModel` / `OpenAiStreamingChatModel`, so every request went to
`/v1/chat/completions`, and an agent with tools on those models failed even though the catalog and the Manager
pickers offered them. The models have been offered since 6.7.0, so this fixes a gap that predates the 6.7.1 patch
and lands on `main` (raised by CodeRabbit on labsai/EDDI#1500).

- **New `api` parameter on the `openai` provider** (`OpenAILanguageModelBuilder`): `auto` (the default),
  `chat-completions` or `responses`. `auto` builds langchain4j's `OpenAiResponsesChatModel` /
  `OpenAiResponsesStreamingChatModel`, which ship in the pinned 1.23.0, for the six ids above and their dated
  snapshots (`RESPONSES_ONLY_TOOL_MODELS`). It does so only on OpenAI's own endpoint (no `baseUrl`, or one on
  `api.openai.com`). Every other model, and every OpenAI-compatible provider, stays on Chat Completions unless
  `api: responses` is set explicitly. An unknown value logs a warning and counts as `auto`.
- **`gpt-6.2-astra` and `gpt-6.2-sol` stay on Chat Completions.** A third-party page claims they need Responses for
  tools too. OpenAI's model pages list both APIs and function calling and say nothing that limits function tools to
  Responses, though the `gpt-6.2-sol` page points to Responses for its built-in tools. It is not confirmed either
  way, and `api: responses` moves them.
- **Reasoning across tool rounds.** The tool loop sends the history back without `previous_response_id`, so for `o*`, `gpt-5*` and
  `gpt-6*` (stored or not) the request carries `include: ["reasoning.encrypted_content"]`. langchain4j keeps the encrypted item on
  the `AiMessage` and sends it back with the next tool round.
- **Same seam, both paths.** The Responses clients get the same `BoundedJdkHttpClient` (response cap, SSRF check per
  request) and the same `baseUrl` validation as Chat Completions. The streaming and the synchronous model pick the
  same API. The Responses client sets no timeout of its own, so `timeout` (or Chat Completions' 15 s connect and
  60 s read defaults) goes on the HTTP client. It has no retry loop, so `executeWithRetry` is still the only retrier.
  Usage comes back as `OpenAiTokenUsage`, so `UsageNormalizer` prices it unchanged.
- **Settings mapped, not lost.** `maxCompletionTokens` (else `maxTokens`) becomes `max_output_tokens`, `verbosity`
  becomes `text.verbosity`, `responseFormat: json` becomes `text.format: json_object`, `projectId` becomes the
  `OpenAI-Project` header and `returnThinking` becomes `reasoning.summary: auto`. `frequencyPenalty`,
  `presencePenalty`, `stopSequences`, `seed`, `logitBias`, `metadata`, `user`, `sendThinking`, `customQueryParams` and
  `customParameters` (a preset's body fields included) have no Responses field. They are left out and a WARN names
  them.
- **Catalog, docs, operator.** `api` is in `model-parameters.json` (regenerated: `docs/llm-parameters.md` and the
  Manager's `llm-parameter-catalog.data.ts`; the compatible providers inherit it). The OpenAI section of
  `docs/langchain.md` explains the routing. The Platform Operator's prompt gained a short paragraph on it, so the
  operator revision is now 83.

### Behaviour change

An agent on one of the six models that used no tools ran on Chat Completions until now. It now runs on the Responses
API and loses the settings listed above. `"api": "chat-completions"` restores the old behaviour for such an agent,
and gives up tool calls on those models.

### Tests

- `OpenAiResponsesApiRoutingTest` (new, 49 cases) covers which ids route where, the endpoint guard, explicit overrides
  and unknown values. It also runs the real langchain4j request mapping on `RecordingHttpClient`, synchronous and
  streaming. A tool turn whose history holds a tool call and its result must reach `/v1/responses` with flat
  `function` tools and `function_call` / `function_call_output` input items. The mapped fields, headers and
  timeouts must be present, and the unsupported ones absent.
- `ProviderChatStreamingParityTest` gained an `api: responses` variant for `openai`. `accept` is no longer compared,
  since the Responses streaming client asks for `text/event-stream`, the streaming switch again.
- **Not covered:** a live tool loop against OpenAI. No real call was made. The wire shape, including the
  encrypted-reasoning `include`, is tested; that OpenAI accepts the replayed reasoning item is not. Classes that bind
  loopback sockets (`NoLibraryRetriesTest`, `LanguageModelBuilderTargetPolicyTest`, most of
  `ProviderParameterCoverageTest` and `LanguageModelBuildersTest`) could not run on the authoring machine; CI is the
  check for them.
- **Review follow-up:** the test helper `params(...)` now rejects an odd argument count with an `IllegalArgumentException` instead of an out-of-bounds read. The Platform Operator revision moved to 100 on the merge with main.
- **CodeRabbit follow-up:** the Responses request now sends `store: false` when `store` is unset, instead of leaving the field out (the Responses API stores by default, which the Chat Completions path never did). Covered on the wire, sync and streaming.
- **CodeRabbit follow-up:** `include: ["reasoning.encrypted_content"]` is now sent for the reasoning families with `store: true` too, because the tool loop never continues a stored response; `reasoningInclude` no longer looks at `store`.
- **Merge with main:** the Platform Operator revision moved to 106; the unused `store` column was removed from the `includeRule` test.
- **CodeRabbit follow-up:** the operator prompt no longer implies every `gpt-6*` model is auto-routed to the Responses API; it points at the model list in `llm-parameters` instead (`gpt-6.2-astra` and `gpt-6.2-sol` stay on Chat Completions under `auto`).

Follow-up: a `baseUrl` with trailing slashes is normalized before it reaches the Responses clients (sync and streaming), so the request goes to `.../v1/responses` and not `.../v1//responses`. Covered by `OpenAiResponsesApiRoutingTest.trailingSlashBaseUrl`.
