## ♻️ refactor(channels): ChatHitlNotices — one HITL contract for the chat adapters (2026-11-24)

**Repo:** EDDI · **Branch:** `feat/teams-hitl` (stacked on `feat/teams-integration`)

Plan item 0.7 of the Discord / Teams / Microsoft 365 plan, extracted for its second consumer (Teams T3). Discord D2
adopts it next.

### What changed and why

- New [`ChatHitlNotices`](../../src/main/java/ai/labs/eddi/integrations/channels/hitl/ChatHitlNotices.java), adapter-neutral,
  in three parts:
  - **Texts:** `PAUSE_NOTICE`, `STILL_AWAITING_NOTICE`, `CONVERSATION_NOT_ACTIVE_NOTICE`, `UNKNOWN_PAUSE_NOTE`,
    `pauseNotice(bookmark, quoteReason)`, `timeoutInfo(...)` and `decisionSummary(verdict, decidedBy,
    continuationFailed, mention)`. Text a model or an author wrote goes through the adapter's own escaping function.
  - **Posting a card:** `planApprovalCard(target, approversConfigured, bindable, bookmark, recorder)` records the card
    for its pause *before* it is posted, gives it actions only with approvers, a bindable integration, a known pause
    and a written record, and reports why not (`NoActionsReason`). `newCardId()` and `pauseEpochOf()` moved here.
  - **Accepting a decision:** `checkCard(cardId, cards, pause)` with the order and the verdicts of Slack's
    `authorize` (`NOT_BOUND`, `RECORDS_UNREADABLE`, `NO_CARD_POSTED`, `UNKNOWN_CARD`, `PAUSE_UNREADABLE`,
    `NOT_PAUSED`, `EARLIER_PAUSE`, `ACCEPTED` with the pause id); `ApprovalCard` and `PauseState` are the store and
    subject views it needs.
- Slack now uses it everywhere it had its own copy: `SlackEventHandler.buildPauseNotice` / `formatTimeoutInfo` /
  `notifyApprovers`, `SlackHitlResumeObserver.decisionSummary`, `SlackInteractivityHandler.authorize`, the notice
  constants in `SlackHitlSupport`, and `ISlackApprovalRecordStore` (whose record implements `ApprovalCard`). Log lines
  and card behaviour are unchanged.
- `ISlackApprovalRecordStore.TEAMS_INTEGRATION_PREFIX` (`teams|`): Teams records its cards in the same store under
  `teams|<name>`. Names are unique only per channel type, but `|` is refused in every integration name, so the key
  can never be a Slack integration's.

### Tests

`ChatHitlNoticesTest` is the contract: every text, every `planApprovalCard` branch (no target, recorded with and
without approvers, already posted, record failure, unknown pause, unbindable) and every `checkCard` verdict in order.
The 529 Slack, Teams, email and OpenAI-bridge tests that read the moved constants pass unchanged.

## ✨ feat(teams): approvals in Teams as Adaptive Cards (T3) (2026-11-24)

**Repo:** EDDI · **Branch:** `feat/teams-hitl`

Plan phase T3 of the Discord / Teams / Microsoft 365 plan: human-in-the-loop approvals for conversations served by a
Teams integration, built on `ChatHitlNotices`.

### What changed and why

- **`TeamsHitlSupport`.** When a conversation pauses, the pause notice (with its reason, escaped by
  `TeamsMarkdown`) goes into the conversation's thread and an approval card goes into the integration's
  `hitlApprovalConversationId`, planned by `ChatHitlNotices.planApprovalCard` and recorded under
  `teams|<integration name>` in the shared approval-record store before it is posted. The bot posts only where it has
  a conversation reference (it was added there); otherwise it logs a WARN and drops the record. A failed delivery
  drops the record too, so the next message posts it again. A message to an already paused conversation (including a
  pause of its first turn) answers with `STILL_AWAITING_NOTICE` and makes sure the pause has its card.
- **Deciding.** `RestTeamsWebhook` answers an `invoke` `adaptiveCard/action` synchronously with the body
  `TeamsHitlSupport.handleInvoke` returns (the replacing card, or a message that leaves the card as it is). A decision
  needs, in order: the named integration declares the verified app id and its approval conversation is the one the
  click came from; an accepted tenant and the app's own connection; the clicking user's Entra object id in
  `hitlApproverAadObjectIds` (no list, no decisions); then `ChatHitlNotices.checkCard`. The decision is attributed to
  `teams:<tenantId>:<objectId>`, an optional reason becomes its note, and an optional replacement answer (offered only
  where `HitlDecisionValidator` says the answer is editable; the draft is never put on the card) is validated with
  `validateHitlDecision` before the pause is consumed.
- **`TeamsHitlCards`** builds the cards (schema 1.5, `Action.Execute` inside an `ActionSet`). A card shows the
  conversation and agent ids, the reason, the timeout policy and, for a tool pause, tool names only.
- **`TeamsHitlResumeObserver`** posts `ChatHitlNotices.decisionSummary` and, after an approval, the continuation into
  the Teams thread. It parses `channel:teams:<appId>:<conversationId>:<agentId>` and posts only for conversations owned
  by a `teams:` user.
- `HitlChannel.TEAMS` (decider prefix `teams:`); the MCP oversight tool's channel list names it. New
  `eddi_teams_activities_total` outcomes `approval_card_posted`, `decision_accepted` and `decision_refused`.
- Docs: "Approvals in Teams" on the Teams page. Platform Operator prompt: Teams approvals and the `TEAMS` channel;
  revision bumped.

### Design decisions

- **The record store is shared, not copied.** Teams uses `ISlackApprovalRecordStore` under a `teams|` key, and the
  same retention setting. Renaming the store for all adapters is left for when Discord adopts it.
- **No private targeted cards yet** (plan §8.2 option). The card goes to the approval conversation, where only listed
  approvers' clicks are accepted.
- **No answer draft on the card.** Unlike Slack's private modal, a card is visible to the whole approval conversation.

### Fixes from the local review

- **The approval conversation is remembered even when the integration is bound to another conversation.** A
  reference was stored only for conversations an integration answers in, so a channel-bound integration never learned
  its `hitlApprovalConversationId` and never posted a card. `TeamsActivityHandler` now stores the approval
  conversation's reference (under its own id, after the tenant and identity checks; removed when the bot is) for any
  integration of the app that names it, and does not answer in it unless an integration serves it.
  `ChannelTargetRouter.integrationsOfApplication` lists an app's integrations.
- A failure inside `handleInvoke` answers with the retry message instead of an HTTP 500.
- `TeamsMarkdown` escapes inline markers and line-start block markers only, so a client that ignores CommonMark
  escapes does not show backslashes before every full stop.
- The record-failure log carries the cause; the reason input says it may reach the user.
- Tests for a card of another integration, unreadable records, a changed plan, an already resolved pause, a failing
  invoke and the approval conversation of a channel-bound integration.

### Rebased onto main and second review (2026-12-17)

- **Rebased onto `main`** after T1 (#1588) landed. `main` had meanwhile started passing the matched Slack card record
  to the decision (`Authorized.card`), which the shared check dropped; `ChatHitlNotices.CardCheck` now carries the
  matched card, and Slack casts it back to its record.
- **A changed plan no longer promises a new card.** The card said a new one would be posted; none is. It now says
  nothing ran and the request still waits, to be decided in the Manager, with Slack's wording, and the refusal is
  logged at WARN.
- **A refused resume re-reads the pause.** An `IllegalStateException` from the resume (the agent is not deployed, for
  one) was shown as "already resolved". If the conversation still waits, the approver is asked to try again and the
  card stays usable.
- **An expired card is not called foreign.** A card whose record has passed its retention said it did not belong to
  this bot; it now says it is no longer on record. The docs name the Slack-named retention setting as the one that
  applies to Teams cards.
- **The `fallback: "drop"` comment is true now.** It claimed older clients see a fallback; they see the card without
  buttons. Kept as is (every current Teams client runs `Action.Execute`), corrected and documented.
- **The approval conversation's reference is written only when it changed** (service URL, tenant, bot id, type),
  not on every message in a busy approval channel.
