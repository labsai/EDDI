## 🔒 fix(security): conversation review is decided per turn, and sampled audit is announced (2027-01-01)

**Repo:** EDDI (`fix/conversation-review-per-step`)

### What changed and why

- **Review no longer reaches back.** A conversation follows its agent to newer compatible versions, and the
  move rewrites the version its descriptor names. Review was decided on that version, so switching it on
  later exposed everything said before, against the written guarantee. Now each turn is judged by the
  version it recorded (`agent:version`); unknown or unreadable versions are withheld.
- Applied to the simple log, the listing (also over MCP) and the ratings' `canOpenTranscript`. The raw
  document, the log and the MCP reads were and stay owner-only. `ConversationReviewPolicy.mayReview(URI)` is
  gone, so no caller can ask about a version-bearing URI again.
- Both stores answer `loadStepAgentVersions` with one projected query. It runs only for listing rows that
  are not the caller's own.
- A step rerun on another version keeps the earlier ones (`agent:rerunOf`): its message was written to them.
- **Sampled audit is announced.** The profile's and catalog's `reviewNotice` now says when a sample of the
  agent's tool calls may be read. [Workspaces](../workspaces.md#conversation-review) names this route as an
  exception to conversation privacy, and the role table in [Security](../security.md#role-tiers) lists what
  `eddi-viewer` and `eddi-approver` reach (Agent Health; oversight reads and held mail).

### Design decisions

- A partly reviewable conversation is listed without its title, because titles are written from messages.
- A document whose outputs and steps cannot be paired gives a reviewer no outputs.
- Approvers still read the samples of every agent: [HITL Oversight](../hitl-oversight.md#rest-api) documents it.
- The sampling sentence goes into the existing `reviewNotice` string, which every chat window already shows.
- No marker on the turn that moves a conversation: the response already carries `agentVersion`, so a client
  can re-read the profile when it changes.

### Left open

- Steps rerun on another version before this change do not record the earlier one.
- An `OUTPUT_MATCH` alert with `includeValue` on a `properties.*` path may hold a value set in an earlier turn.
- The Agent Health sessions export still decides on the version of a session's last turn, so its business references
  (`refs`) can come from a turn before review.
