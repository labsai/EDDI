## 🔒 fix(tools, hitl, llm): stricter checks around tool calls and LLM steps (2026-12-25)

**Repo:** EDDI (`fix/tool-call-and-llm-step-checks`)

### What changed and why

**Tool approvals**

- **What an approver sees is what runs.** Tool arguments are redacted field by field as JSON ([`JsonArgumentRedactor`](../../src/main/java/ai/labs/eddi/secrets/sanitize/JsonArgumentRedactor.java)): keys and structure always stay, only secret values are masked. Arguments that are not exactly one JSON object (a repeated field, text after it) are marked `argsTruncated`, the surfaces say why (`argsNotShownReason`: `TOO_LARGE` or `NOT_ONE_JSON_OBJECT`), and an approval does not run them. Every approval read judges this from the arguments the call would run with, on MongoDB and PostgreSQL, so a pause stored before the upgrade is shown correctly too. An httpcall tool refuses such arguments before the gate. Ordinary calls look as before. The preview URL stays readable around a masked value.
- **Slack "Edit & approve"** is not offered for a call with masked values that cannot be put back safely; the card says that the call can be edited in the Manager.
- **Text beside a gated call.** What a model writes next to a call that waits for approval runs through the task's `outputGuardrails` before anybody sees it. A redaction rewrites it; a block or a failure drops it and the pause shows its pending message alone. The pause always happens. A task with `addToOutput: "false"` shows no such text.
- **"Make permanent" on a suspended category** keeps protecting running conversations: the suspension stays active for agent versions before the new one (`suspension.permanentFromVersion`) instead of being lifted at once. The Manager says from which version the approval is permanent.

**HTTP calls**

- **Model-supplied arguments are escaped in form, XML and multipart bodies too**, not only in JSON ones. Text such as `Tom & Jerry` or `50% off` arrives unchanged at the receiver. A body the arguments would break is refused with a reason. Deployment logs a warning for a body type whose arguments cannot be escaped.
- **A `${connection:…}` reference is honoured only where an author wrote it** (the header itself or a `${vars:…}` variable), not when it comes out of a stored vault value. The chat user is asked to enter their own key; the log and the task error name the header.
- **Failure messages** no longer carry a secret in its URL-encoded form, and a failed request is logged with its method and origin only.

**Agent tests**

- A test suite that uses a secret limited to certain hosts is refused when it is saved and when a run starts, naming the secret and what works instead.

**LLM steps**

- **Rolling summary:** stored properties are sent to the summarizer as input data, screened by the task's `inputGuardrails` and bounded, instead of as part of its instructions.
- **`REFUSE_WHEN_BUDGETED`** now also counts the agent's `maxCostPerConversationUsd` for a guardrail's own model call.
- **Audio transcription (OpenAI)** uses the same HTTP client as the chat models: a bounded response, and the destination checked on every request.
- Several text patterns (numbers in cited summaries, document part names, URLs in error messages) take time in proportion to the text's length.

### After upgrading

- **HTTP-call templates that already escape a form or XML value by hand** would escape it twice. Remove the manual escaping, or set `escapeToolArguments: false` on that call. Deploying the agent logs a warning that names the call and the expression, also for an argument that used to add whole `key=value` fields to a form (`a=b&{extra}`).
- **A vault secret whose value is a `${connection:…}` reference:** write the reference in the header, or move it to a global variable.
- **Agent test suites that use host-limited secrets:** create a test secret without a host limit for them. Such a suite cannot be saved or run until then.
- **A suspension you made permanent** is listed on the Oversight page until somebody lifts it. Deploy the new version, and lift it when no conversation runs on an older one.
- **An unpriced guardrail model** under `REFUSE_WHEN_BUDGETED` and an agent cost ceiling is now refused, so its `failMode` applies. Add a price for the model.
- **The Platform Operator** has a new prompt revision; the Manager offers the upgrade.

### Design decisions

- The suspension stays active rather than being copied into old versions: an agent version is never changed after it was written.
- Azure's transcription and chat models keep the Azure SDK's own HTTP client; their destination is checked before the client is built.
