## Model lists, rules and prices brought up to date for 6.8.0 (2026-12-22)

**Repo:** EDDI · **Branch:** `chore/release-6.8.0-prep`

The model suggestions, parameter rules, reference prices and documentation examples were checked against the vendors'
documentation. No provider call was made: everything here follows what the vendors publish.

**Fixed**

- **Image input on GPT-6.** `ModelCapabilityService` did not know the `gpt-6` family, so images were not sent to it
  (OpenAI, Azure OpenAI and Bedrock).
- **Tool calls on `gpt-6-sol`, `gpt-6.2-astra` and `gpt-6.2-sol`.** `api: auto` sent them to Chat Completions, where
  OpenAI does not offer function tools for them. They now use the Responses API. `gpt-6.3-astra` does too, as a
  precaution: OpenAI does not state the limit for that model.
- **`answerMode: "tool"` on current Claude models.** Claude Fable and Mythos 5.1 and later, and Opus and Sonnet 5.5 and
  later, answer a forced tool call with a 400. EDDI forced one by default, so the mode failed there. `AnswerTool` now
  sends `auto` to those models, which `JsonResponseFormatPolicy` identifies by the new `modelName`. A
  `${vars:...}` model name is resolved first, for the request and for the deploy-time fallback notice.
- **Tool warning for `gemini-helium` on `gemini-vertex`.** Its id carries no version, so the Gemini 3+ warning missed it.

**Model suggestions**

- Added: Claude Opus 5.6 and Sonnet 5.6, GPT-6.3 Astra (not for Azure OpenAI), Gemini Helium (and Gemini 4 Carbon and Neon on Vertex), GLM-5.4,
  MiniMax-M4 and M4-Highspeed, Kimi K3.1 on Bedrock.
- Removed, because they are retired or retire within weeks: Grok Build 0.1, Codestral, the Kimi K2 models, Gemini 4 Argon
  on the Gemini API (Vertex keeps it), Gemini 3.7 Flash on Vertex, Kimi K3 on Bedrock.
- Provider defaults are unchanged. Agents already saved with a removed model keep their settings and parameter hints.

**Also changed**

- The Gemini 3.8 and 3.6 Flash reference prices are those from 2027-01-01, twice the rates in force until then. The
  catalog has no effective date and an adopted price does not change by itself, so the December rates would have
  counted half the real cost against budgets from January on. The entries' notes name both.
- `glm-5.4` with thinking disabled is now `rejected` (Z.ai answers it with an error), and MiniMax-M3 and M3.1-Flash,
  like M4, ignore `temperature`.
- Parameter rules cover the new models, and `docs/llm-parameters.md` and the Manager's copy were regenerated.
- Reference prices added for the new Claude, GPT and Gemini models. Without their own rows, Opus 5.6 and Sonnet 5.6 were
  priced as `claude-opus-5*` and `claude-sonnet-5*`.
- The demo agent uses `gpt-6-luna` instead of `gpt-4o-mini`, which OpenAI shuts down on 2027-01-14.
- The Platform Operator prompt lists these models, so its paragraph on unfamiliar model names was shortened to stay within
  the prompt size budget, and OpenRouter lists only the newest model of each line.
- Documentation, sample configs and field placeholders no longer name retired models. Examples that moved to a GPT-6 or
  Claude 5 model lost their `temperature`, which those models reject.

**Open**

- `whisper-1`, the speech-to-text default, shuts down on 2027-02-26, and Vertex `text-embedding-005` retires on
  2027-04-01.
- The backend still defaults to `claude-sonnet-4-6` where the setup wizard offers `claude-sonnet-5-5`.
- The `azure-openai` builder has no Responses API option. Microsoft documents that function tools fail on Chat Completions
  for `gpt-6-astra`, `gpt-6.1-sol`, `gpt-6.2-astra`, `gpt-6.2-sol` and `gpt-6.3-astra`, and for `gpt-6-sol`, `gpt-6-luna`
  and `gpt-6.1-terra` unless `reasoningEffort` is `none`. `gpt-6.3-astra` is therefore not suggested for Azure; the others
  were suggested before and still are. Not tested.
