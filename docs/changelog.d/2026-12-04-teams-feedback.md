## ✨ feat(teams): AI label and feedback buttons that file reply ratings, tier 5 (2026-12-04)

**Repo:** EDDI · **Branch:** `feat/teams-feedback` (on `main` since 2026-12-17; lands after T3, T2 and T4)

Plan phase T5 of the Discord / Teams / Outlook / OneDrive umbrella plan: the Teams AI-app features of an answer.
Citations are not part of it (see below).

### What changed and why

- **AI label.** An agent's answer is sent with the `https://schema.org/Message` entity whose `additionalType` is
  `AIGeneratedContent`, on every message of a split answer. A new `platformConfig` key, `aiLabel` (`true` by default,
  `false` to switch it off), validated and offered as a checkbox in the Manager's Teams form (two strings, all eleven
  locales). EDDI's own notices are never labelled.
- **Feedback buttons → reply ratings.** `channelData.feedbackLoop` (`{"type": "default"}`) on the last message of an answer, but only
  when the agent version that answered takes reply ratings (`ratingConfig.messageRating.enabled`), so the agent
  designer decides. A click arrives as an `invoke` named `message/submitAction` (`actionName: "feedback"`,
  `actionValue.reaction` `like`/`dislike`, `actionValue.feedback` a JSON string with `feedbackText`); the webhook
  answers `200 {}` once the rating is stored, after the same tenant and connection-identity checks as a message. Like is score 1, dislike 0, `channel: "teams"`.
- **One place for rating checks: `ConversationRatingWriter`.** Everything `RestConversationRating.rate` checked after
  "who is rating" (live conversation, the version takes this kind of rating, window open, the step holds an agent reply,
  score/tags/comment valid, processing not restricted) and everything after (store, metrics, alert hook) moved into
  this bean. The REST resource keeps the identity checks and delegates; Teams decides "who" from the verified Teams
  user and goes through the same writer, so a Teams rating cannot skip a check the endpoint makes.
- **Only the owner's click counts.** In a channel or group chat anyone can click any message's buttons. A click counts
  only when the clicker (`teams:<appId>:<tenant>:<aadObjectId>`) is the person the answer was for **and** the conversation's
  descriptor still names them as owner. Others are dropped and counted (`feedback_not_owner`).
- **Feedback text** becomes the comment when the agent takes comments, cut to its limit; otherwise the score is stored
  without it rather than refused, since Teams has already thanked the user.
- **`teams_replies` (Mongo + Postgres twins, `ITeamsReplyStore`).** The feedback activity names only the Teams message
  (`replyToId`), so which EDDI conversation and step it rates is stored when the answer is posted: the step is the
  conversation's last output right after the turn (`loadConversationMemoryTail().outputCount() - 1`), read before the
  answer is posted and taken only when that output is the turn's own; that is exactly what the rating check indexes
  (a test runs greeting + two turns through the real writer). Keyed by app,
  conversation (without a channel thread's `;messageid=`) and message id. A row is written only for an answer that
  carried buttons, and expires 30 days after the agent's rating window; `find`
  ignores expired rows itself, a Mongo TTL index and an hourly sweep (`TeamsReplyMaintenance`) remove them. The row
  names the owner, so `TeamsReplyMaintenance` is also the GDPR participant `teamsReplies` (erase, export).
- **Metrics.** New outcomes on `eddi_teams_activities_total`: `feedback_recorded`, `feedback_refused`,
  `feedback_not_owner`, `feedback_unknown_message`, `feedback_invalid`, `feedback_failed`; the dashboard panel's description lists them
  (split k8s copy regenerated).
- **Docs.** `teams-integration.md` (new section "AI label and feedback buttons", the `aiLabel` key, two
  troubleshooting rows), `conversation-ratings.md` (Teams captures reply ratings now), `metrics.md`.

### Design decisions

- **Wire format.** The citation and AI-label shapes are from Microsoft's "AI content labels" page (2026-11-30); the
  feedback invoke's name and value from the Teams SDK source (`teams.ts`, `submit-action.ts`), the
  `feedbackLoop` setting and the `200 {}` answer from the Teams docs. Not yet tried against a live tenant.
- **Citations are not sent.** Teams citations need each answer's sources (name, URL), but EDDI records retrieval only as
  counts (`rag:trace:*`) and the formatted context (`rag:context:*`); neither is readable by a channel, and widening
  what conversation snapshots expose was out of scope. Recording an answer's sources is a follow-up in the RAG area.
- **No operator change.** The prompt already sends an admin to the `teams-integration` page, which now covers the
  label, the buttons and their symptoms; no revision bump, so this tier does not collide with T3's and T2's.
- **Invoke handling is shaped like T3's** (`feat/teams-hitl`): an `invoke` branch in the webhook before de-duplication,
  so merging the two is one conflict in one block.

### Verification

- 363 tests pass with the style gates on: the Teams, ratings, GDPR and store-producer classes plus the repo-wide guards
  (`BuildQualityGatesTest`, `ImportStyleTest`, `ChangelogFragmentTest`, `Documentation*Test`,
  `MetricsDashboardCoverageTest`). New: `TeamsFeedbackTest` 12, `TeamsReplyStoreTest` 3, and additions to the handler,
  connector, webhook and channel-type tests. The full unit suite was not run locally.
- Mutation checks on every new behavioural test: 22 Java mutants with a no-op control, all killed (the Postgres
  `FIND` mutant only once the test class was recompiled too, since the constant is inlined), and three UI mutants on
  the Manager checkbox, all killed.
- Live test on running instances (2027-01-02): 39 of 39 checks on MongoDB and on PostgreSQL, against a fake Teams service.
- Manager: `npm run typecheck`, `i18n:check`, eslint on the changed files, the new `teams-settings.test.tsx`.

### Rebased onto main and review fixes (2026-12-17)

- Moved from the old T1 branch onto `main` (after #1588). `RestConversationRating` on `main` gained `@OrgBound` and the
  `ConversationRatingWithdrawn` event; both stay with the REST resource (withdrawing is not part of the writer), and
  the writer keeps the `ConversationRatingSaved` hook. The handler keeps `main`'s per-activity deadline and its
  "no text" notice, which is posted without buttons (there is no answer to rate). A feedback click on a node whose
  processing slots are all busy is answered 503, like a message, instead of failing with 500.
- **The step is bound before posting (review finding 1).** It was read after the message was posted, so a turn stored
  in between (pacing or a 429 can hold the post for seconds) made the buttons rate a later reply. Now `optionsFor`
  reads the tail once, after the turn and before the post, and takes `outputCount() - 1` only when that last output is
  the turn's own (the keys the turn's snapshot shows, compared as JSON, since the snapshot can still hold the objects
  the pipeline wrote where the store returns maps). Otherwise the answer goes out without buttons. `remember` stores
  the bound step and reads nothing. A turn's snapshot holds only its own step, so it cannot give the position itself.
- **`channelData.feedbackLoop: {"type": "default"}`** (finding 3) replaces `feedbackLoopEnabled`, which Microsoft's
  user-feedback page (2026-12-02) lists as superseded.
- **Documented (findings 2 and 4):** a step is a position, as in every rating, so a reply undone in another client and
  replaced by a new turn is rated in its place by a later click on the old Teams message; and a click in the instant
  between posting and writing the row finds no row (`feedback_unknown_message`). Neither changes a stored rating's
  meaning beyond what the Chat UI already accepts.
- Not changed: the feedback path runs on the handler's worker thread like a message turn, under the same org binding
  (that hand-off is `main`'s T1 code).

### What's next

- Lands last, after T3 (`feat/teams-hitl`), T2 (`feat/teams-groups`) and T4 (`feat/teams-files`). T3 adds its own
  `invoke` branch to the webhook (card actions); merging it here must keep both: feedback first, then card actions,
  every other invoke answered 200.
- Citations, once an answer's knowledge-base sources are recorded.

### Updated to `main` (2027-01-01)

- An answer posted after an approval carries the AI label too. It has no feedback buttons: the message is not bound to
  the step it answers.
- Feedback is matched against the user id that includes the app id, as `main` now writes it.
- The reply stores follow `main`'s newer rules: the hourly sweep binds its organisation through `OrgJobs`, a knowledge
  base cannot use the table `teams_replies`, and both stores are on the list of those still to be routed per
  organisation, next to the Teams conversation references.
- A click of a user whose processing is restricted is refused and counted instead of logged as an error.

### Review fixes (2027-01-02)

- **Erasure.** A reply's row, or a rating from a click, could be written just after the user's data was erased. Both
  writes now go through `ErasureGuard` (`TeamsFeedbackErasureWriter`, an `AsyncErasureWriter`): refused after an erasure,
  taken back when one began meanwhile, and waited for by the drain barrier. The `teamsReplies` step verifies the reply
  rows and every removal still owed; the ratings' own participant deletes the ratings.
- **A click is stored before it is answered** (`TeamsActivityHandler.handleNow`), and a redelivered one is
  de-duplicated like a message. Before, `200 {}` went out first, so a failed write was lost silently and two quick
  clicks could be stored in the wrong order.
- **An outage is an error, not a refusal.** A conversation, agent, tombstone or connection that could not be read while
  a click was handled counted as "not the owner", "ratings off" or "erased", and Teams was told the click had been
  taken. It is answered with an error now, so the user can click again. A rating over REST gets 500 instead of 409
  `RATING_DISABLED` in that case (`ConversationRatingPolicy.requireRatingConfig`).
- A click that is refused, or that fails before the store is reached, no longer risks deleting the user's earlier rating:
  `ConversationRatingWriter.rate` reports every failure of its checks as such, and only a failure of the store itself is
  taken back.
- Known limits, all after a double failure (the tombstones cannot be read after a write *and* taking the rating back
  fails too), which leaves a removal owed until the next maintenance run (five minutes at most). A rating the same user
  gives for that reply over REST in between is removed with it, and so is one given in Teams while that run is already
  under way. A second Teams click clears the owed removal even when its own rating is then refused, so the first one
  stays although its sender saw an error.
- **EDDI's own notices** ("produced no text", "was not stored") no longer carry the AI label or buttons.
- A reply's row outlives the rating window by 30 days, because the window moves with the conversation's last activity.
- The turn is matched on every key its snapshot shows, not only on the keys both have. Storing the row is tried three times.
- `PostgresTeamsReplyStore` creates its table through `PostgresSchema.runOnce` and reports a failure, like its siblings.
- The Manager's checkbox reads `aiLabel` trimmed and in any case, as the backend does.
