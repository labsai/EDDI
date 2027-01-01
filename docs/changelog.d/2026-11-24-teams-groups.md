## ✨ feat(teams): group discussions, follow-ups and observe mode in Teams (T2) (2026-11-24)

**Repo:** EDDI · **Branch:** `feat/teams-groups` (stacked on `feat/teams-hitl`)

Tier T2 of the Discord / Teams / Microsoft 365 plan (§8.3): group discussions in channel reply chains, follow-ups to a
member in its chain, and observe mode through RSC.

### What changed and why

- **Group discussions** ([`TeamsGroupDiscussionListener`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsGroupDiscussionListener.java),
  [`TeamsGroupDiscussions`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsGroupDiscussions.java)). A `GROUP`
  target now runs in a team channel. Each member's first contribution is a new channel post (name and a one-line
  preview), with the full answer as its first reply. Feedback goes into the addressed member's chain, revisions into
  the member's own, and the synthesis is a post of its own. Notices are replies in the user's chain. Group chats and
  personal chats are refused with a message, because neither has reply chains. A failed send is logged and skipped, and
  a member whose header could not be posted has its answer put in the user's chain. Names, the question and reasons
  are escaped with `TeamsMarkdown`; member answers are posted as written.
- **Posting**: a top-level post is `POST /v3/conversations/{channelId}/activities`, and its id is the chain's root. A
  chain reply goes to `<channel>;messageid=<root>` with the root as `replyToId`, the form T1's answers and the HITL
  resume observer use. The newer `replyChains` endpoint is a preview and is not used. Not yet verified against a live
  tenant: that this form threads a proactive reply, and that the id a top-level send returns equals the inbound
  `channelData.replyChain.id`.
- **Pacing per channel.** `TeamsConnectorClient.paceKey` drops a `;messageid=` part. Teams counts its limits per
  conversation, and its rate-limit page counts a channel as one conversation, so all of a channel's chains share 7/s.
- **Follow-ups.** A reply in a member's chain, mentioned or not, goes to that member with the discussion context
  (question, contribution, feedback, each cut to 500 characters), checked before thread locks or fresh routing. Without
  that order, an @mention there would start the discussion again. Member posts are kept for 24 h in a plain Caffeine
  cache on the node that ran the discussion (as in Slack), keyed by app, channel and root id, and they record the
  integration.
- **Unaddressed messages.** In channels and group chats the bot answers only messages whose `mention` entities name it.
  Exceptions: follow-ups, an unaddressed reply in a chain already bound to an `AGENT` target, and observers. Before T2,
  an app holding RSC would have answered every channel message. The reply-chain root is read from
  `channelData.replyChain.id`, falling back to the `;messageid=` part of the conversation id. Thread-lock keys are now
  `app|conversation|root`.
- **Observe mode.** `TeamsChannelType.supportsObserveMode()` is now true. Observers are the owning integration's own
  `AGENT` targets with `observeMode`, never `router.observeCandidates` (which would mix in another app's observers),
  and only when the integration is bound to the conversation. They go through the shared `ObserveGate`, with keyword
  triggers only: Teams attaches a `text/html` copy of every formatted message, so MIME triggers would fire on plain
  chat. An observer's turn is quiet (no error, timeout or help text). Its chain is bound only after it answered, and its
  tool spend is charged only when it was read before and after the turn.
- **App package.** With an observer, the manifest gains `webApplicationInfo` and the RSC permissions
  `ChannelMessage.Read.Group` and `ChatMessage.Read.Chat` (type `Application`). Rebased on `main` (2026-12-17): the admin-chosen
  `packageVersion` replaces the fixed `1.0.0`/`1.1.0`, so a package can also drop the permissions again.
- **Metrics:** `eddi_teams_activities_total` adds `group_started`, `group_refused`, `follow_up`, `observed` and
  `unaddressed_ignored`.
- Docs: [Teams integration](../teams-integration.md) (group discussions, observe mode, the mention rule, the RSC
  package), [metrics](../metrics.md). Operator prompt updated, with a revision note.

### Decisions

- **A group pause posts a notice only.** Teams does not show a card for it yet. It is decided in the Manager, REST or
  MCP, and the resumed leg is not streamed to Teams: `resumeDiscussion` gets no listener. Slack's approval-button
  resume behaves the same. Group approval cards in Teams are a follow-up.
- **Unaddressed replies in a bound chain continue**, as in Slack, so a reply under an observer's answer reaches the
  observer. Only `AGENT` locks continue: a `GROUP` lock would otherwise restart the discussion on every reply.

### Tests

With the repo-wide guards and the Slack, HITL, router, observe-gate and channel-store tests: 1352 green,
across 85 classes. New tests: the listener (9), `TeamsGroupDiscussions` (3), the handler (19: group start and refusal,
follow-ups with and without a mention, another app's chain, unaddressed and unbound messages, the observer's answer,
candidates, quiet failure, an empty turn, the cost charge, the locked chain, an observer in a group chat, a chain named
only in `channelData`, root parsing and mention detection), and the manifest (RSC and version, group and unbound
observers). The shared channel pace key has a test too. Operator prompt tests: 191 green. Mutation check: 31 mutants, all
killed, and the control passed. One survivor found a bug, now fixed: an observer whose turn produced no text would have
posted the `_No response from agent._` placeholder.

### Fixes from the local review

- An observer's answer in a **group chat** no longer binds the chat. With no reply chain, the lock key covered the
  whole chat, and every later mention there went to the observer.
- A **refused** group discussion (group or personal chat) no longer binds the conversation. Before, every later mention
  got the refusal until the lock expired.
- Under RSC, the conversation reference is written only when the bot answers, not for every channel message.
- Answers, the conversation intent and the stored reference all use one chain id, `<channel>;messageid=<root>`,
  wherever the root came from. A payload naming the chain only in `channelData.replyChain` would otherwise have shared
  one conversation across all chains.
- The manifest asks for RSC only when an `AGENT` target observes, as the handler does.
- Docs: observers in group chats; a chain bound to an observer continues outside its caps (as in Slack); turning
  observe off does not remove the permissions from an installed app.
- Thread-lock keys changed from `app|<full conversation id>` to `app|<channel>|<root>`, so channel locks written before
  T2 are no longer found. They expire on their own (24 h); T1 has not been released.
- Left as they are: an `@mention` in the user's own chain starts the discussion again, as in Slack. If the pause notice
  or card fails after an observer's answer was posted, the chain stays unbound. The follow-up's integration-name check
  has no test of its own: in one channel and app, only one integration owns the chain.

### Rebased onto main and second review (2026-12-17)

- Rebased onto T3 on main. An observer's turn now uses main's single deadline per activity (`sendAndWait(..., givesUpAt)`),
  like an addressed turn, and gives up instead of replacing an ended conversation once it has run out.
- The follow-up record keeps each member's contribution, question and feedback only as far as a follow-up uses them
  (500 characters each); before, the full answers and an ever-growing feedback string were held for 24 hours.
- A discussion that cannot start posts its notice into the user's reply chain (`<channel>;messageid=<root>`), not to the
  bare channel.
- Docs: a follow-up that lost its record (another node, a restart, 24 h) is an ordinary message, so an observer may
  answer it; follow-ups have no observer caps.
- Kept: a reply chain bound to an observer continues outside the observer's caps, as Slack's threads do. A reply there
  is addressed to that agent, like a mention, and mentions have no caps either; changing it for Teams alone would make
  the two adapters disagree.
- Moved to the T1 follow-up on main: reference rows per reply chain are not deleted when the bot is removed (T1 already
  stores channel references under `;messageid=`), fixed there together with the other reference clean-up.

### Updated to `main` (2027-01-01)

- **A removed target stops answering everywhere.** `main` no longer lets a target that was removed from an integration
  answer in the threads bound to it. The same now holds for an unaddressed reply in a bound chain and for follow-ups to
  the members of a group that is no longer a target.
- **A member's answer after an approval is posted.** `main` posts an answer after an approval only while the agent is a
  target of the integration. A discussion member is not one itself, so being a member of one of the integration's groups
  counts too. The stored group is asked, so it works on every node and after a restart.
- **An observer that outlives the wait is charged in full.** Its spend was read once, when the wait ran out, so a slow
  observer could pass its daily cost cap. The rest is now charged when the turn ends, as in Slack. A timeout or a pending
  approval is no longer logged as an error.
- User ids carry the app id, as on `main`.

### Next

- Group approval cards in Teams (resume with a Teams listener).
- Private (targeted) replies; streaming informative updates (§8.4).
