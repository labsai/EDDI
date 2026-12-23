## 🔒 fix(slack): group discussions stay with their starter, approval cards tell the truth, removed targets stop answering (2026-12-22)

**Repo:** EDDI (`fix/slack-thread-ownership`)

### What changed and why

**A thread's group discussion.** An unmentioned reply in a Slack thread whose
target is a group continues the discussion that started in that thread. The
further round runs the member agents under the starter's identity, with their
long-term memory and at their cost, and the reply of any member of the channel
started one. `SlackEventHandler.continueThreadDiscussion` now reads the
discussion first and continues it only for the user it is stored under, as REST,
MCP and Discord already did. The check applies to the discussion that is actually
continued: when a mention has replaced the thread's discussion meanwhile, the
reply is judged against the new one.

A reply by anyone else is ignored without a post. With `message.channels` EDDI
receives every message of the thread, so a notice would answer each comment two
people make to each other; Discord's notice answers an explicit command. An
ignored reply also no longer extends the 24 hours of the discussion's record and
of the thread lock. A mention in the thread starts that person's own discussion,
as before.

**A refused approval card.** Slack answers a refused post with `ok:false`, which
the client reports as no message timestamp, not as an exception. The thread path
kept the card's record in that case, so the pause counted as announced and no
later message in the thread posted a card until the record expired (30 days by
default). `SlackEventHandler.notifyApprovers` now drops the record and logs the
conversation that has no card, as the pause notifier already did.

**Approval clicks that were not applied.** `SlackInteractivityHandler` read every
`IllegalStateException` of a resume as "already resolved". The engine throws the
same type when the agent is not deployed, after putting the pause back, so the
card lost its buttons while the request still waited. The pause is now read again
after a failed resume: only a pause that is over is shown as resolved; otherwise
the card keeps its buttons and the approver is told in its thread. The group path
follows the same rule. A resume the engine accepts and then drops before it runs
(`onSkipped`) had no listener, so the card stayed at "Approved by …"; it is now
corrected and its record dropped, which lets the next message in the paused
thread post a new card. Discord already did both.

**A thread whose target was removed.** The thread lock keeps the target a thread
started with and is renewed by every message, so an agent or group an admin
removed from the integration went on answering in its active threads. A lock whose
target the channel no longer offers is now ignored with a log line, and the
message is routed as a new one. A target is recognised by type and id, so renaming
it changes nothing. Teams and Discord already did this.

**Shared Slack references need edit access.** The rule that sharing another Slack
integration's `teamId` or `botToken` reference needs edit access to that
integration now also covers the `signingSecret` reference, in every spelling. It
also covers the bot-token and signing-secret references of the legacy `channels`
connectors of deployed agents, which need edit access to the agent
(`RestChannelIntegrationStore.refuseBorrowedSlackIdentity` and
`refuseBorrowedLegacySlackIdentity`). An integration already stored with such a
connector's reference can still be saved while it keeps it. A team that runs
several integrations of one Slack app edits all of them and can still save them;
administrators are not affected.

**A rate-limited approval card.** The pause notifier retried a card after its own
short backoff and could use up its attempts inside Slack's `Retry-After`. It now
waits as long as Slack asks, up to 30 seconds, like the event handler.

**A trigger word with nothing after it.** `@EDDI architect:` ran the agent or the
group discussion with an empty message and locked the thread to it. It is now
answered with the list of targets, before anything is locked. Discord also answers
it with its help text.

**Review follow-up.** The 15-minute limit for what is kept from an earlier read is
now also applied to what is served: a request removes an entry past it, also
between two refreshes and while one is still reading. It only removes, so no
channel passes to another integration. A Slack approval card whose accepted
decision was dropped keeps its record when neither update reached the card, so its
buttons still decide and the sweep can retire it. `RequestDelivery` keeps counting a
failed TLS handshake as possibly sent: the JDK client reports one, with the same
message as at connect time, also when a TLS 1.2 renegotiation fails after the
server read the whole request. The upgrade guide limits the legacy-connector rule
to new or changed references, and the Slack and Teams pages say what a read outage
and a failed Teams send mean.

**Files:**
[`SlackEventHandler.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackEventHandler.java),
[`SlackThreadParticipationTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackThreadParticipationTest.java),
[`SlackEventHandlerTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackEventHandlerTest.java),
[`SlackInteractivityHandler.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackInteractivityHandler.java),
[`SlackInteractivityHandlerTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackInteractivityHandlerTest.java),
[`hitl.md`](../hitl.md),
[`RestChannelIntegrationStore.java`](../../src/main/java/ai/labs/eddi/configs/channels/rest/RestChannelIntegrationStore.java),
[`RestChannelIntegrationStoreSlackWorkspaceTest.java`](../../src/test/java/ai/labs/eddi/configs/channels/rest/RestChannelIntegrationStoreSlackWorkspaceTest.java),
[`SlackPauseNotifier.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackPauseNotifier.java),
[`SlackPauseNotifierTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackPauseNotifierTest.java),
[`slack-integration.md`](../slack-integration.md),
[`upgrading-from-6.5.md`](../upgrading-from-6.5.md)

```regression-note
| 2026-12-22 | Any member of a Slack channel could add a round to another person's group discussion by replying in its thread; the round ran as the starter | The thread lock makes everyone in the thread a participant, and the continuation did not compare the replying user with the discussion's owner | `continueThreadDiscussion` continues a discussion only for the user it is stored under | (pending) |
| 2026-12-22 | A Slack approval card that Slack refused (bot not in the approval channel) was never posted again, even after the bot was invited | `postBlocksMessage` returns null for `ok:false`; the record written before the post stayed and suppressed later cards | The record is dropped and the conversation logged when the post returns no `ts` | (pending) |
| 2026-12-22 | A Slack approval card said "already resolved" or "Approved by" while the conversation still waited for its approval | Every `IllegalStateException` was taken for a decided pause, and the resume was started without a handler, so a dropped one was never heard of | The pause is read again after a failed resume, and `onSkipped` corrects the card | (pending) |
| 2026-12-22 | An agent or group removed from a Slack integration kept answering in the threads that were locked to it | The lock stores the target itself and every message renews it; nothing compared it with the integration's current targets | `SlackEventHandler` ignores a lock whose target the channel no longer offers | (pending) |
| 2026-12-22 | The edit-access rule for shared Slack references did not cover every reference | It compared `teamId` and `botToken` of stored integrations only | It covers `platformConfig.signingSecret` and the legacy connectors of deployed agents as well | (pending) |
```

## 🔧 fix(channels): a failed read no longer cuts every channel off (2026-12-22)

**Repo:** EDDI (`fix/slack-thread-ownership`)

### What changed and why

**A failed router refresh.** `ChannelTargetRouter` re-reads the integrations and
the legacy connectors every minute. When a read failed it caught the exception,
installed what it had (often nothing) and counted the refresh as done, so one
failed database call made every Slack, Discord, Teams and webhook channel unknown
for a minute. Each part, and each document, now stands on its own: what cannot be
read keeps its previous entry, what was read is applied. A deleted integration
therefore disappears even while the agent scan or another document fails. An entry
is kept only while the listing, if it can be read, still names the version it was
read from, and not after its integration was saved or deleted on this instance: an
edit that cannot be read makes the channel unknown instead of bringing the old
version back, and a WARN says that a newer version exists. The same holds for the
connectors of a deployed agent when another version of it is deployed. A kept
entry is dropped after 15 minutes, and after a vault change its credentials are
resolved again. A refresh that could not read everything is not counted as
done; it is repeated after 5 seconds, doubling up to the ordinary minute, counted
from its end. An unreadable document is logged once per refresh at WARN; it was
DEBUG.

**Requests during the first load.** One request loads the configuration, the
others go on with what is there. Right after a start that is nothing, so every
event that arrived during the first load was refused as unknown. Such a request
now waits for that load, for at most 2 seconds, because Slack and Discord want an
answer within three. A failed load releases it at once. After the first
successful read nobody waits: a refresh is served from the previous one.

**The sweep of Slack approval cards.** Every minute each instance checks the
cards it tracks. For a conversation that still waits it loaded the whole stored
conversation to compare one timestamp; it now uses the existing read without the
history (`loadConversationMemoryTail`, both databases). When the card's
integration was not found, the sweep dropped the card's record at once and the
buttons stayed for good, although "not found" can also mean unreadable, being
renamed, or a vault that does not answer. The record is now kept, and the card
updated once the integration is back; after 24 hours it is given up.

**A Slack approval card that failed once.** A pause of a Slack-started discussion
is announced by two paths at the same moment: the discussion's own listener and
the pause notifier. The first one to write the approval record owns the card, the
other one leaves. Only the notifier retried a failed post. When the listener was
first and Slack answered 503 once, the listener dropped the record and gave up,
and nobody posted the card. The thread path of a paused conversation did the same.
All three now post through `SlackApprovalCardPoster`, with the retries the notifier
had. The listener posts on its own thread, so the waits do not hold up the
discussion.

**A Teams answer posted twice.** Every network error of a send to Teams was
retried, a lost connection or a timeout after the request had left included, and
Teams may have posted the message by then. Only a connection that was never made
and the busy answers (429, 412, 502, 504) are retried now. After a lost connection
the user is told that the answer may be missing.

**Text in italics before a pause in Teams.** What an agent said before it stopped
for an approval was not posted when it began with an underscore, which is how
Markdown writes italics. Only the two "no text" placeholders are left out now, as
in Slack and Discord.

**The outcome of an approval in Teams.** A Teams user was told that the
conversation waits for a reviewer, and heard nothing after the decision: Slack and
Discord post the outcome of a resumed conversation, Teams had no such step. The new
`TeamsHitlResumeObserver` posts it, followed by the agent's answer after an
approval. It sends to the conversation reference stored since Teams support was
added, so nothing new is stored, and only while the integration, the tenants and
the connection pass the checks an incoming message has to pass. A resumed turn that
stops for another approval is not announced.

**The answer of an agent that was removed meanwhile.** When the agent is no longer
a target of the integration at the time of the decision, the outcome is posted
without its answer, in Teams, in Discord and in Slack channels. A Slack direct
message, and a follow-up to a member of a group discussion, still get both: neither
names a target of a channel to compare with.

**Files:**
[`ChannelTargetRouter.java`](../../src/main/java/ai/labs/eddi/integrations/channels/ChannelTargetRouter.java),
[`ChannelTargetRouterFailedReadTest.java`](../../src/test/java/ai/labs/eddi/integrations/channels/ChannelTargetRouterFailedReadTest.java),
[`ChannelTargetRouterFirstLoadTest.java`](../../src/test/java/ai/labs/eddi/integrations/channels/ChannelTargetRouterFirstLoadTest.java),
[`RequestDelivery.java`](../../src/main/java/ai/labs/eddi/integrations/channels/RequestDelivery.java),
[`SlackApprovalCardPoster.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackApprovalCardPoster.java),
[`SlackPauseNotifier.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackPauseNotifier.java),
[`SlackGroupDiscussionListener.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackGroupDiscussionListener.java),
[`SlackEventHandler.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackEventHandler.java),
[`SlackPauseNotifierTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackPauseNotifierTest.java),
[`SlackGroupDiscussionListenerTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackGroupDiscussionListenerTest.java),
[`SlackEventHandlerTest.java`](../../src/test/java/ai/labs/eddi/integrations/slack/SlackEventHandlerTest.java),
[`TeamsConnectorClient.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsConnectorClient.java),
[`TeamsDeliveryException.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsDeliveryException.java),
[`TeamsActivityHandler.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsActivityHandler.java),
[`TeamsHitlResumeObserver.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsHitlResumeObserver.java),
[`DiscordHitlResumeObserver.java`](../../src/main/java/ai/labs/eddi/integrations/discord/DiscordHitlResumeObserver.java),
[`SlackHitlResumeObserver.java`](../../src/main/java/ai/labs/eddi/integrations/slack/SlackHitlResumeObserver.java),
[`TeamsUserIdentity.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsUserIdentity.java),
[`TeamsHitlResumeObserverTest.java`](../../src/test/java/ai/labs/eddi/integrations/teams/TeamsHitlResumeObserverTest.java),
[`TeamsConnectorClientTest.java`](../../src/test/java/ai/labs/eddi/integrations/teams/TeamsConnectorClientTest.java),
[`TeamsActivityHandlerTest.java`](../../src/test/java/ai/labs/eddi/integrations/teams/TeamsActivityHandlerTest.java),
[`hitl.md`](../hitl.md),
[`slack-integration.md`](../slack-integration.md),
[`teams-integration.md`](../teams-integration.md)

```regression-note
| 2026-12-22 | One failed database read made every chat channel unknown for a minute (Slack events answered 403) | `refreshInternal` caught the read failure, swapped in empty maps and the refresh was stamped as done | What cannot be read keeps its previous entry for up to 15 minutes, and an incomplete refresh is repeated after seconds | (pending) |
| 2026-12-22 | Chat events that arrived while a freshly started instance loaded its channel integrations were refused as unknown | A request that found a refresh running returned at once, also when nothing had ever been loaded | It waits for the first load, 2 seconds at most | (pending) |
| 2026-12-22 | A decided Slack approval card kept its buttons for good when its integration could not be found at that moment | `finalizeCard` dropped the card's record, the only thing the sweep works from | The record is kept for up to 24 hours while the integration or its bot token is missing | (pending) |
| 2026-12-22 | A paused Slack-started group discussion, or a conversation paused in a Slack thread, got no approval card after one HTTP 503 | The path that recorded the pause first owned the card but did not retry, and the notifier, which does, had already left as a duplicate | All paths post the card with the same retries (`SlackApprovalCardPoster`) | (pending) |
| 2026-12-22 | An answer could appear twice in Teams | `TeamsConnectorClient` retried the POST after any `IOException`, also when the request may have been accepted | Only a connection that was never made is retried (`RequestDelivery.mayHaveBeenAccepted`) | (pending) |
| 2026-12-22 | Teams did not show an agent's text before a pause when it began with an underscore | `TeamsActivityHandler.deliver` took any leading underscore for the no-text placeholder | It compares with the placeholders (`SlackHitlSupport.producedNoText`) | (pending) |
| 2026-12-22 | A Teams user never got the agent's answer after an approval | No observer delivered `HitlResumeCompletedEvent` to Teams | `TeamsHitlResumeObserver` posts the outcome and the answer | (pending) |
| 2026-12-22 | A file whose type consists of semicolons only made the trigger check of an observing agent fail for the whole message | `split(";")[0]` on such a string has no element 0 | The split keeps the empty first part, which matches no configured type | (pending) |
```
