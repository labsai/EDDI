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
