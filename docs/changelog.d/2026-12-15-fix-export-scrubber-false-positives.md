## Agent export no longer redacts template paths and body templates (2026-12-15)

**Repo:** EDDI · **Branch:** `fix/export-scrubber-false-positives`

**What changed:**

- **Template paths survive export** (`SecretScrubber`): the entropy heuristic judged dotted memory paths as possible API keys. `properties.trackingObj` scores 3.88 bits/char against a 3.5 threshold, so a behavior rule's `dynamicvaluematcher` `valuePath` and an LLM task's `postResponse.qrBuildInstructions[].pathToTargetArray` were exported as `${vault:REDACTED}`, and the imported agent broke. A token that is a template root (`properties`, `memory`, `context`, `userInfo`, `conversationInfo`, `snippets`, `vars`) followed only by identifier segments is no longer judged by entropy. A key pasted behind a root (it contains `-`, `+`, `/` or `~`) still is.
- **A body template with a vault reference survives export:** a value containing `${vault:…}` has its non-reference remainder judged token by token, and the whole value is redacted when any token looks random. For an httpcall `request.body` Qute JSON template, the tokens included its template expressions (`{userInfo.userId}`, `{json:serialize(properties.trackingObj)}`) and its JSON member names (`conversationId` 3.52, `userDisplayName` 3.51). Any of them redacted the whole body. Template expressions and member names are now removed before that check; literal values are judged as before.
- **Siblings found by running the scrubber over `docs/agent-configs/`:** a relative `request.path` of plain segments (`/administration/agents/setup`) is now judged segment by segment, so an ordinary path survives and a credential segment (`/hooks/<random>`) is still redacted. `id` (an LLM task id) and `authType` (a connection's enum) join the structural names that skip the entropy check.
- Both checks go through one predicate (`isSecretLikeToken`). The name rules, the URL rules and the credential-shape rules run unchanged, so a credential-named field (`apiKey: "properties.x"` included), a literal `Authorization` header, a provider-shaped key in prose and a high-entropy literal beside a vault reference are still redacted.
- Tests: `SecretScrubberTemplatePathTest` covers each reported config in its real nesting, plus the cases that must stay redacted. `docs/secrets-vault.md` documents the exemption.

**Design decisions:**

- The exemption is by **value shape**, not by field name. Adding `valuePath` and `pathToTargetArray` to `STRUCTURAL_FIELD_NAMES` would have fixed two fields and left every other path-valued field and the body case broken. The threshold is unchanged.
- A body template **without** a vault reference was not affected on `main` (it never reached the entropy check, since its spaces and braces fail the key pattern). The reported redacted body is reproduced only when the template also carries a `${vault:…}` reference.

**Open:** the same sweep still shows two kinds of entropy false positive, left alone here because the right fix is less clear. Quick-reply `value`s that are model names (`claude-sonnet-4-6`, `gemini-3.1-pro-preview`, `tjake/TinyLlama-1.1B-Chat-v1.0-Jlama-Q4`, `cohere.command-r-plus`) are redacted from output sets, and so is an OAuth `clientId` placeholder. A re-export of a real agent diffed against `GET` of the same versions is the acceptance check.
