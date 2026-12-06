## Platform Operator: about 10,000 characters of prompt budget freed (2026-12-06)

**Repo / branch:** EDDI, `docs/operator-prompt-budget-room`

**Why:** `operator-prompt-size.test.ts` caps the read_write Operator prompt at 125,000 characters, and `main` had reached 124,364. That left about 600 characters for every open PR that adds Operator text, so PRs kept failing the check after merging `main` and had to be trimmed one by one. The test's own comment says to move detail to a docs page and leave a pointer before raising the budget; this change does that for text already on `main`. The budget is unchanged.

**What changed:** `ui/manager/src/lib/operator/system-prompt.ts`, the quick-reference block (`BODY_CHEATSHEET`). Each passage below was cut to what the Operator needs to act — what it must not do, where to send the admin, the symptoms and reason codes it will meet, the key defaults — and now names the docs page and section that hold the rest. Every removed detail was checked against that page; all of it was already documented there. One page was added (see the guardrails page below).

| Prompt passage | Detail now read from |
| --- | --- |
| Input and output guardrails, and the `classifier`, `judge` and `expression` types (four bullets, about 9,100 characters, now one) | [`guardrails.md`](../guardrails.md) (moved out of `langchain.md`, see below) |
| Email channel | [`email-integration.md`](../email-integration.md): "Every key", addressing, "Routing order", "Per-target senders", "Conversation mode", "Operations", "Helpdesk recipe" |
| Approval email notifications | [`hitl.md`, "Email notifications"](../hitl.md#email-notifications); mailer setup in [`configuration-reference.md`, "Email"](../configuration-reference.md#email) |
| Slack cards for pauses started anywhere | [`hitl.md`, "Slack cards for pauses started anywhere"](../hitl.md#slack-cards-for-pauses-started-anywhere) |
| Chat launcher (`/chat/embed.js`) | [`chat-ui-embedding.md`, "The launcher"](../chat-ui-embedding.md#6-the-launcher-chatembedjs) |
| Agent `appearance` and `conversationControls` field limits | [`agent-config-authoring.md`, "Agent Presentation"](../agent-config-authoring.md#agent-presentation-appearance-conversationcontrols) |
| Catalog appearance on Workforce Home, installing Workforce as an app | [`workforce-guide.md`, "For administrators"](../workforce-guide.md#for-administrators) |
| Self-continuation | [`long-jobs.md`](../long-jobs.md) |

Sizes (`buildOperatorSystemPrompt` with the longest allowed brand name): read_write 124,364 → 114,097; read_only 104,027 → 93,760. After merging `main` (which added the email-senders line) and this follow-up: read_write 124,499 on `main` → 114,340; read_only 104,162 → 94,003.

**One correction.** The old guardrail text said an unknown guardrail type "is skipped with a WARN, not rejected". `LlmStore.validateGuardrailTypes` refuses it on an interactive save (400, naming the list, index and known types), and `langchain.md` says the same; the prompt now says it is refused at save. The new text also names the `disclosure` type and the `streaming` field, both documented in the same section.

**Guardrails page (review follow-up).** The new pointer sent the Operator to `langchain.md`, section "Input and Output Guardrails", for every guardrail type's parameters. The Operator reads a docs page whole, and `langchain.md` is about 317 KB, so each such lookup would have cost far more context than the prompt text it replaced (CodeRabbit). The section moved, unchanged apart from heading levels and links, to its own page [`guardrails.md`](../guardrails.md) (about 51 KB), listed in `SUMMARY.md` under LLM Integration. `langchain.md` keeps the `## Input and Output Guardrails` heading with the opening paragraph and a link, so existing links to that anchor still land, and it carries an explicit `<a id>` for each moved subsection heading (`#the-classifier-type-a-safety-classifier-model`, `#pii-kinds-and-countries`, `#where-guardrails-run` and the rest), because the archived changelogs link to those anchors in `langchain.md` and the docs site's `redirects.test.mjs` fails on any that do not resolve; links inside the moved text that point at other `langchain.md` sections now name `langchain.md`, and the links into the section from `audit-ledger.md`, `metrics.md`, `model-cascade.md`, `rest-api-reference.md`, `security.md` and `tool-call-guardrails.md` now point at the new page. The Operator's guardrail bullet and its docs map name "guardrails".

**Email continuation rule restored.** The shortened email passage said a target's `allowedSenders` refuse other senders, but dropped that this decides only a new conversation: a reply in an existing thread keeps its agent and passes when any target naming that agent admits the sender ([`email-integration.md`, "Per-target senders"](../email-integration.md#per-target-senders)). Without it, an admin could tighten one target and believe an existing thread restricted. One sentence is back in the prompt (CodeRabbit).

**Kept in the prompt on purpose:** the `failMode` defaults (and that a classifier or judge outage then blocks every guarded turn), every reason code the Operator meets in audit entries, "keep a safety classifier on `onExhausted: block`", "`retract` is for quality checks only", "you never write an apiKey", the email channel's open-trigger warning and helpdesk advice, the Slack `not_permitted` / 403 rule, and "`continuation:next` is intent, not proof".

**Operator revision:** 90 → 92 (91 on the branch; `main` reached 91 too, so the merge of `main` took 92), fingerprint refreshed with each commit. The prompt lineage was regenerated through revision 92 (`gen-operator-prompt-lineage.mjs`) and unioned with both parents' lists, so the revision-91 defaults of this branch and of `main` both count as shipped.

**Verification:** `npx vitest run src/lib/operator` in `ui/manager` (20 files, 742 tests after the merge) passes.
