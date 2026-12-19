## Discord D2, part 2 — approval cards, buttons and the review modal (2026-12-04)

**Repo:** EDDI · **Branch:** `feat/discord-d2` (from `feat/discord-integration`) · plan:
`planning/discord-teams-m365-integrations-plan.md` §9.2, the D2 row. Builds on `ChatHitlNotices`,
cherry-picked from the Teams session's commit as its own commit on this branch.

### What changed

- **`DiscordHitlSupport`** — when an agent turn pauses, the conversation's thread gets an approval
  card after the pause notice: recorded for its pause first (the shared approval-record store, key
  `discord|<integration name>`), then posted; a card Discord refuses or cannot take is forgotten so
  the next message posts it. Clicks and modal submits are checked in order, failing closed: the
  integration serving the channel for the application and key that verified the request (guild
  install, allowed guild — never read from the button), the clicking user in
  `hitlApproverUserIds`, then `ChatHitlNotices.checkCard` (the card id this integration recorded for
  the conversation, which is still paused by the card's pause). The decision carries the pause id,
  the plan hash the card was posted with, `discord:<userId>`, the reason and, from the modal, an
  edited answer validated before anything is acknowledged. The card is updated in place (type 7) and
  the resume runs in the background; a second click while it runs is refused privately; a refused
  resume corrects the card (plan changed, decided elsewhere, or not applied while still paused — the
  last two told apart by reading the pause again, since both are a plain `IllegalStateException`),
  and the record is deleted whenever the pause still needs a decision.
- **`DiscordHitlCards`** — the card (reason, tool names in code spans and never their arguments,
  timeout, conversation and agent ids; content capped at Discord's 2,000 characters), buttons
  Approve / Reject / Review…, the plan hash in a disabled button so it comes back inside the signed
  message, the type-9 modal (Label-wrapped String Select verdict, Text Input reason, and an edited
  answer only when the paused answer is editable), submission parsing, and the resolved card.
  `custom_id` is `eh:<verb>:<conversationId>:<cardId>`, at most 78 characters.
- **`DiscordHitlResumeObserver`** — on `HitlResumeCompletedEvent` for a conversation owned by a
  `discord:` user, posts the decision summary and, after an approval, the continuation into the
  thread named by the conversation's intent, through the integration bound to that channel and
  application.
- **Wiring.** `RestDiscordWebhook` answers approval components and modal submits synchronously before
  triage; `DiscordInteractionHandler` posts the card for a paused turn and for a still-awaiting one
  that has none, and its conversation intent now carries the routing channel
  (`channel:discord:<app>:<channel>:<thread>:<agent>`) so the observer can find the integration (D1 is
  not on `main`, so no stored intent changes). `DiscordApiClient.createMessage` takes a full body.
  `HitlChannel.DISCORD` (audit channel from the `discord:` prefix), the MCP oversight description,
  metric `eddi_discord_hitl_total{outcome}` with a dashboard query, `docs/discord.md` (Approvals),
  `docs/metrics.md`, `docs/hitl-review-and-audit.md`, the operator prompt (revision 84).

### Design decisions

- **The card lives in the conversation's thread**, next to the pause notice, rather than in a
  separate approvals channel, next to the pause notice. The approver list controls who can
  **decide**, not who can read the card: anyone who can read the thread sees its reason and tool
  names, so do not rely on the list for confidentiality.
- **Nothing in a `custom_id` is trusted for routing.** It names a conversation and a card; which
  integration may decide is derived from the verified channel and key, and the card must be one
  that integration recorded.
- **The plan hash rides in the signed message**, not in the button that was clicked: a forged
  `custom_id` cannot carry a plan, and the click still binds to what the card showed.
- **Group pauses keep plain notices** for now: a group's pause is decided through the group
  service's own approval path, which this adapter does not drive yet.

### Local review

A subagent review found one high, three medium and three low issues. Fixed:
- **High:** the card required a bare 64-hex plan hash while EDDI writes `v1:` + 64 hex, so no Discord
  decision ever carried the plan (and under strict binding every one would have failed). The tests
  used the same wrong value; they now use a hash from `HitlPlanHash.forToolBatch`.
- **Medium:**
  - Two concurrent clicks could leave the card showing an outcome that did not happen. The claim and
    the card correction above fix this, and the public follow-ups are gone.
  - A failed resume left a card without buttons and a record that blocked a new one. That record is
    now deleted.
  - An over-long card was refused by Discord on every retry. It is now capped.
- **Low:** the validation message shown to the approver is now escaped.

Kept as they are:
- A click on a stale card replaces it with "already resolved". Only a card that still has buttons can
  be clicked, so nothing is lost.
- Resumes run on an unbounded virtual-thread executor. They are limited by the approver list and by
  the one-claim-per-pause rule.

### Verification

The Discord, Slack, `ChatHitlNotices`, oversight and audit tests plus the repo-wide guards of
`.claude/skills/ship-pr/SKILL.md`. Mutation check: the HITL behaviour above was mutated once per
mutant (approver, integration, card, stale-card, verb/type, pause id, plan hash, decider, reason,
validation, rejection drops the edit, verdict, resume, record deletion and forgetting, buttons without
approvers, bookmark read, not-paused, modal, the card's plan pattern and custom-id pattern, the
observer's owner, application, continuation and escaping, handler and webhook routing, the audit
channel, and the review fixes: plan format both ways, content cap, claim, claim release, not-applied
forgetting, still-paused check, card correction) — 40 mutants, each compiled alone over `target/classes`: every
mutant caught, and a comment-only control survived.

### Next

- Approval cards for paused group discussions (`DiscordGroupPauseNotices`), and posting the rest of
  a resumed group run back into the thread.
- D3: the Gateway (ordinary messages, `@mention`s, DMs).
- The eddi-admin Claude Code skill (`integrations/claude-plugin/skills/eddi-admin/SKILL.md`): teach
  that a `discord` channel holds no token and needs `register_discord_commands` after creation. Left
  out of this PR so it stays within the 100 files CodeRabbit reviews.

## ChatHitlNotices on the Discord branch (2026-12-03)

**Repo:** EDDI · **Branch:** `feat/discord-d2` · cherry-picked from `feat/teams-hitl` `d08a8ad592`.

The adapter-neutral HITL contract (`integrations/channels/hitl/ChatHitlNotices`: pause and decision
texts, the record-first approval-card plan, the card check on a decision), its contract tests and
Slack's move onto it (`SlackEventHandler`, `SlackInteractivityHandler`, `SlackHitlResumeObserver`,
`SlackHitlSupport`, `ISlackApprovalRecordStore` with the `teams|` key prefix) were extracted by the Teams
T3 work and are taken here unchanged, so Discord's approval cards build on the same contract. Only that
commit's code and tests came over: its changelog fragment belongs to the Teams branch, which documents
the extraction itself, and the Teams branches were not merged.

When `feat/teams-hitl` lands, the extraction's files are an identical add or modification on both
sides.

## Discord D1 + D2 — review fixes on PR 1601 (2026-12-05)

**Repo:** EDDI · **Branch:** `feat/discord-d2` · PR 1601, after the fourth merge of `origin/main`.

CodeRabbit's review of `526ca48eb3`, GitHub Code Quality's four alerts and a red `Deployment Manifests`
check, worked in one batch.

### What changed

- **`discord:` is a reserved principal** (`ReservedPrincipals.PREFIXES`). It was not, so an identity
  provider that lets `:` into a username could sign someone in as `discord:<id>` and own that Discord
  user's conversations. `ReservedPrincipalsTest` failed on it and on four key prefixes (`channel:`,
  `commands:`, `proof:`, `eh:`), now recorded as not principals.
- **A thread locked to a target the binding no longer has is routed afresh**
  (`DiscordInteractionHandler.stillBound`): removing an agent from the integration used to leave it
  answering in the threads that had locked it.
- **Interaction de-duplication fails closed** while NATS is unreachable (`CacheFactory`, as nonces and
  webhook de-duplication already do): the webhook answers 503 (`refused` reason
  `cluster_unavailable`) instead of trusting one node's copy.
- **Group threads are claimed before a discussion starts** (`DiscordGroupThreads`): a `claim:` value
  written with `putIfAbsent` and swapped for the discussion id, so two first commands on any nodes
  start one discussion; a claim older than two minutes is given up. A target change no longer
  abandons a discussion that is still going, and a command without a thread gets a notice instead of
  a discussion keyed by the channel that everyone in it would share.
- **Approval cards are attempted whatever happened to the answer**: after a failed answer post, after
  a turn the admission check refused because the conversation is paused, and for a resumed turn that
  paused again (`DiscordHitlResumeObserver`, which now gets `DiscordHitlSupport`). A refused resume's
  correction of the card is written again after Discord's three-second response window, so the
  click's own "Approved" cannot overwrite it.
- **Delivery:** the deferred message is marked used as soon as its edit is accepted (a failing
  follow-up no longer lets the error notice overwrite the answer), and the parent-channel fallback
  posts every part of the answer, not only the chunk with the thread link.
- **Transport:** both rate-limit deadlines are read again after every wait, within the five-second
  bound, and an unchecked refusal from `OutboundHttp` loses its message and cause like an
  `IOException` already did (the interaction token travels in the path).
- **Erasure:** an incomplete GDPR cascade (`GdprDeletionResult.complete() == false`) counts as
  `erasure_failed`, not `erased`.
- **`ChatThreadConversations`** claims its mapping with `createOrAdopt`; when the outcome of the write
  is unknown it reads the stored mapping, and a conversation nothing points at is ended instead of
  returned as the thread's.
- **The no-response placeholder** is a constant (`SlackHitlSupport.NO_RESPONSE_TEXT`) compared by
  value in Slack and Discord, so an answer in italics (`_Invoice sent._`) is no longer dropped.
- **Manager:** the Discord settings form gets the optional approver list (`hitlApproverUserIds`,
  validated as snowflakes, three new keys in all eleven locales) and shows the endpoint previews only
  for a valid application id (`123/` threw during render).
- **Operator** (revision 89, new fingerprint): an agent conversation is keyed by thread and user, and
  a resumed group run is read outside the thread. The prompt lineage was regenerated with full git
  history and merged with `main`'s list: the worktree was a shallow clone, so the earlier
  regeneration rendered about half the commits and dropped hashes `main`'s list holds.
- **Docs** (`docs/discord.md`): install the bot before creating the integration (saving checks the
  bot sees the channel), the turn slot ends at the group timeout, the group-thread links are not
  covered by GDPR export or erasure, the fail-closed 503, and the group-thread rules above.
- **Merge:** `origin/main` merged a fourth time; the Kubernetes dashboard copies regenerated for
  #1567's panel (the stale copies were the `Deployment Manifests` failure).
- **Second round** (CodeRabbit on `6a0a69a1f4`, and a local review):
  - Registering the slash command from an older version of the integration is refused at the
    click. Registration uses the stored current version, so the page says which version that is
    and offers to open it.
  - Taking over a stale group-thread claim, or replacing a stopped discussion, is a
    compare-and-set (`replace`). The shared cache's `remove(key, value)` is a read followed by a
    delete, so two nodes could both clear the claim and both start a discussion.
  - A refused approval releases its in-flight claim before the correction is repeated.
  - The "group needs a thread" notice no longer repeats the missing-permissions note.
- **Merges:** `origin/main` merged a fifth and a sixth time. `main` took operator revisions 89
  and 90, so this branch is at 91. The Discord block of the operator prompt was cut to the
  symptoms and points to the "discord" page, because the merged prompt was 820 characters over
  its cost budget. A seventh merge brought the email sender-list MCP tools: the tool lists
  are the union (124 tools), `main` is at operator revision 91 and this branch at 92, and the
  Discord block lost the MCP tool name (the operator calls REST) to fit the budget again.
  An eighth merge took `main`'s shortened operator prompt (#1607) whole and re-added the
  three Discord lines to it; `main` is at revision 93 and this branch at 94.

### Answered without a change

- Code Quality's `NumberFormatException` alerts: the timestamp matches `^[0-9]{1,12}$` before it is
  parsed, and both header parsers already catch the exception. The unused `groupConversationId` is a
  parameter of the `DiscordGroupPauseNotices` seam the group approval card will implement.
- Duplicate of a Discord integration is refused with a 400 naming `channelId` and documented; hiding
  the Manager's Duplicate action for Discord is a follow-up.
- Live application proof on every update stays: an update that cannot be proved is refused, and
  deleting the integration needs no proof.

### Next

- Hide Duplicate for Discord in the Manager (`channels.tsx`).
- The tool count in `docs/README.md` and `docs/mcp-client.md` (122), moved out to keep this PR at
  100 files.
- The same locked-target revalidation for Slack threads (`ChannelTargetRouter.resolveThreadTarget`
  returns the cached target there too).
- Make the lineage generator refuse a shallow clone and never drop a previously listed hash.
- Make `SharedKvCache.remove(key, value)` a revision-checked delete, as `replace` already is.
- A persisted decision state for Discord approval cards, so "still resuming" and "restoring after
  a failed resume" can be told apart, and a durable retry for a failed deauthorization erasure.

## Discord D1 + D2 — third review round on PR 1601 (2026-12-06)

Repo `labsai/EDDI`, branch `feat/discord-d2`. CodeRabbit's review of `40304e0e81`: four findings
re-opened, eighteen new, two outside the diff and three nitpicks. The PR stays at 100 files, the
limit above which CodeRabbit does not review, so two fixes were shaped to fit it (noted below).

### What changed

- **Group threads** (`DiscordGroupThreads`). A continuation now claims the thread too: the link
  is swapped for a claim naming the discussion and swapped back when the round ends, so a command
  that would replace the discussion (the thread's target changed) waits instead of starting a
  second one mid-round. A stale continuation claim is judged by the discussion it names (still
  running: wait). A start whose claim was taken over while it was starting cancels the discussion
  it started (`outcome="superseded"`). A failed start releases its claim with a compare-and-set to
  a released claim, not `remove(key, value)`, which `SharedKvCache` implements as a read followed
  by a delete. The `discord-group-threads` cache fails closed in a cluster
  (`CacheFactory.failsClosed`), and a command is refused with a notice while it cannot be read
  (`outcome="cluster_unavailable"`). Its single-node cap is 100,000 links, far beyond the traffic
  it serves. A continuation refused before it ran (no phases) now posts the failure once.
- **Discord dedup cache** is rate-sized (`DISCORD_PEAK_DEDUP_KEYS_PER_SECOND`, 60,000 keys for the
  10-minute window), like Slack's and the webhook cache.
- **Interaction handler.** The first command in a thread claims its target lock atomically
  (`ChannelTargetRouter.claimThreadTarget`, a `putIfAbsent`), and a racing command goes to the
  winner. A lock is checked against the integration the router holds now. The channel fallback
  (no thread) reads and writes no lock. A pointer edit Discord refuses is posted as a follow-up.
  A skipped turn's notice that fails no longer skips the approval card.
- **`max-concurrent-turns`** is documented as what it is: it bounds the commands being waited on,
  and a turn that outlives `request-timeout-seconds` runs on without a slot.
- **Approval cards** (`DiscordHitlSupport`). A decision's claim carries a token, so a worker that
  released early (a refused resume, before its correction repeat) cannot later end the claim of a
  decision taken from a newer card. A refusal deletes the card record only while it is still this
  card's, by one atomic card-bound delete in the store (`ISlackApprovalRecordStore.deleteCard`, in
  both stores; see the 2026-12-09 entry). A correction Discord refuses is sent as a private
  follow-up (`outcome="correction_failed"`). The notices name the slash command, since an ordinary
  message does not reach EDDI.
- **Resumed turns that pause again** get their card from `HitlPauseCommittedEvent`
  (`DiscordHitlResumeObserver.onPauseCommitted`), checked against the stored pause. The engine
  never fires `HitlResumeCompletedEvent` for them, so the old branch there was dead and is gone.
- **Erasure** tries every integration's credential until one confirms the application and key.
- **`ChatThreadConversations`**: a failed claim whose mapping cannot be read either keeps the
  conversation (it may be the thread's) and propagates the failure.
- **Slack placeholders**: `SlackHitlSupport.producedNoText` recognises both placeholders, and
  every caller that suppresses one uses it.
- **Command registration** takes `?version=`: the endpoint registers only while that is the
  current version (409 otherwise), and registers the version it checked. The channel page sends
  the version it shows.

### Next

- A card-bound delete in `ISlackApprovalRecordStore` (Mongo and PostgreSQL), replacing the
  read-then-delete in `DiscordHitlSupport.forget`.
- Make `SharedKvCache.remove(key, value)` a revision-checked delete (still open from round two).

