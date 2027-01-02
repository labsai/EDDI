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
- A step rerun on another version keeps the earlier ones (`agent:rerunOf`, `0` for an unrecorded one): its
  message was written to them. The message a conversation moved on is withheld as well (`agent:switch`).
- Property values reach maintainers by two more routes, and a property does not say which turn set it. An
  `OUTPUT_MATCH` alert's `includeValue` on `properties.*` and the `refs` of the Agent Health sessions export
  now need every turn of the conversation to be reviewable. The alert still fires.
- A cut transcript says so: `withheldStepCount`, and `reviewedStepIndexes` with the original position of each
  step. Ratings of withheld replies are left out when the list is asked for one conversation.
- An agent without a reviewing version costs a listing no conversation read, and its maintainers' query is
  limited to their own conversations again. A version that no longer exists is remembered, and logged once.
- **Sampled audit is announced.** The profile's and catalog's `reviewNotice` now says when a sample of the
  agent's tool calls may be read. [Workspaces](../workspaces.md#conversation-review) names this route as an
  exception to conversation privacy, and the role table in [Security](../security.md#role-tiers) lists what
  `eddi-viewer` and `eddi-approver` reach (Agent Health; oversight reads and held mail).

### Design decisions

- A partly reviewable conversation is listed without its title, because titles are written from messages.
- A document whose outputs and steps cannot be paired gives a reviewer no outputs.
- Approvers still read the samples of every agent: [HITL Oversight](../hitl-oversight.md#rest-api) documents it.
- The sampling sentence goes into the existing `reviewNotice` string, which every chat window already shows.
- No marker on the turn that moves a conversation: the response already carries `agentVersion`. No client
  re-reads the profile when it changes yet, so the limit is documented.
- A notice speaks for one agent. Delegation targets are chosen while a turn runs (an empty allow-list means
  any agent), so the notices of other agents are documented, not merged.

### Left open

- Steps rerun on another version before this change do not record the earlier one.
- Long-term memory is not covered by "every turn is reviewable": a long-term property saved in an earlier
  conversation, also one without review, is loaded into a new one, and an alert value or a health reference
  can show it there.
- A message undone and typed again after the move (or edited in a chat window) is a later turn and reviewable.
- UI: re-read the profile when a turn's `agentVersion` changes, and place ratings by `reviewedStepIndexes`.
