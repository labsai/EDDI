## Platform Operator: about 10,000 characters of prompt budget freed (2026-12-06)

**Repo / branch:** EDDI, `docs/operator-prompt-budget-room`

**Why:** `operator-prompt-size.test.ts` caps the read_write Operator prompt at 125,000 characters, and `main` had reached 124,364. That left about 600 characters for every open PR that adds Operator text, so PRs kept failing the check after merging `main` and had to be trimmed one by one. The test's own comment says to move detail to a docs page and leave a pointer before raising the budget; this change does that for text already on `main`. The budget is unchanged.

**What changed:** `ui/manager/src/lib/operator/system-prompt.ts`, the quick-reference block (`BODY_CHEATSHEET`). Each passage below was cut to what the Operator needs to act — what it must not do, where to send the admin, the symptoms and reason codes it will meet, the key defaults — and now names the docs page and section that hold the rest. Every removed detail was checked against that page; all of it was already documented there, so no docs page changed.

| Prompt passage | Detail now read from |
| --- | --- |
| Input and output guardrails, and the `classifier`, `judge` and `expression` types (four bullets, about 9,100 characters, now one) | [`langchain.md`, "Input and Output Guardrails"](../langchain.md#input-and-output-guardrails) |
| Email channel | [`email-integration.md`](../email-integration.md): "Every key", addressing, "Routing order", "Per-target senders", "Conversation mode", "Operations", "Helpdesk recipe" |
| Approval email notifications | [`hitl.md`, "Email notifications"](../hitl.md#email-notifications); mailer setup in [`configuration-reference.md`, "Email"](../configuration-reference.md#email) |
| Slack cards for pauses started anywhere | [`hitl.md`, "Slack cards for pauses started anywhere"](../hitl.md#slack-cards-for-pauses-started-anywhere) |
| Chat launcher (`/chat/embed.js`) | [`chat-ui-embedding.md`, "The launcher"](../chat-ui-embedding.md#6-the-launcher-chatembedjs) |
| Agent `appearance` and `conversationControls` field limits | [`agent-config-authoring.md`, "Agent Presentation"](../agent-config-authoring.md#agent-presentation-appearance-conversationcontrols) |
| Catalog appearance on Workforce Home, installing Workforce as an app | [`workforce-guide.md`, "For administrators"](../workforce-guide.md#for-administrators) |
| Self-continuation | [`long-jobs.md`](../long-jobs.md) |

Sizes (`buildOperatorSystemPrompt` with the longest allowed brand name): read_write 124,364 → 114,097; read_only 104,027 → 93,760.

**One correction.** The old guardrail text said an unknown guardrail type "is skipped with a WARN, not rejected". `LlmStore.validateGuardrailTypes` refuses it on an interactive save (400, naming the list, index and known types), and `langchain.md` says the same; the prompt now says it is refused at save. The new text also names the `disclosure` type and the `streaming` field, both documented in the same section.

**Kept in the prompt on purpose:** the `failMode` defaults (and that a classifier or judge outage then blocks every guarded turn), every reason code the Operator meets in audit entries, "keep a safety classifier on `onExhausted: block`", "`retract` is for quality checks only", "you never write an apiKey", the email channel's open-trigger warning and helpdesk advice, the Slack `not_permitted` / 403 rule, and "`continuation:next` is intent, not proof".

**Operator revision:** 90 → 91, fingerprint `9580ac7c33a10fde`. The prompt lineage already covers revision 90.

**Verification:** `npx vitest run src/lib/operator` in `ui/manager` (20 files, 741 tests) passes.
