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
  separate approvals channel: the people who see the request are the ones the approver list names.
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
