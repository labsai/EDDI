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
