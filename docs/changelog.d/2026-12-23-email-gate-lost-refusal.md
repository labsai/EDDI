## 🔒 fix(email): a team discussion that lost its email approval gate is refused instead of going on without it (2026-12-23)

**Repo:** EDDI (`fix/email-gate-lost-refusal`). Follow-up to the team cadence gate (#1773). A server that does not know
`GroupConversation.emailApprovalGate` drops it when it stores a gated discussion. An updated server then read a
discussion without a gate and ran its members' calls without any approval.

### What changed and why

- **Schema version 12 marks a gated discussion (`GroupConversation.requiredSchemaVersion`).** #1773 stored every new
  discussion at version 11, gated or not, so version 11 without a gate says nothing. Only a discussion with a gate
  claims version 12 now, when it is created or when a version 11 one next goes on.
- **A discussion without a gate claims version 10 again,** new or resumed from an older version, so servers on a version
  10 or 11 build of `main` can still resume it during a rolling update or after a rollback. One already at 11 stays
  there. Releases 6.3.0 to 6.7.1 refuse to resume any of these, as before.
- **Version 12 without a gate is refused (`GroupEmailGateLostException`).** Approving, rejecting, a human turn, a continue
  and a follow-up fail and say why, on REST (409 or a stream error), MCP (`EMAIL_GATE_LOST`), Slack and Discord. A timeout
  would be refused on every retry, so it cancels the paused discussion instead, counted in
  `eddi_hitl_timeout_undecidable_total` (`email_gate_lost`); a timeout that names no pause only logs and counts
  (`unbound_email_gate_lost`).
- **A stopped run that lost its gate keeps no finished task.** A timeout that was set to reject now cancels such a
  discussion, and a cancel would have let `stoppedRunKeepsFinishedTasks` keep the work that a rejected phase returns.
- **A stored `none` never replaces a gate the fire already has (`EmailApprovalGate.withGateOf`)** when a schedule fire
  takes over the row it claimed.
- Docs: `docs/email-integration.md`, `docs/hitl.md`, `docs/metrics.md`, `docs/mcp-server.md`. The first now says which
  versions refuse a gated discussion and which run it without the gate, and that cadences and discussions from before the
  gate still run without one, with what to do about them.
- Platform Operator: no change. Its prompt sends email approval questions to the `email-integration` page.

### Design decisions

- **Refused for good, not repaired.** The lost gate held a policy and a tool list that nothing else stores. The
  transcript stays readable; a person cancels the discussion and starts a new one.
- **Version 11 without a gate goes on.** Builds of `main` since #1773 store normal discussions that way; no release does.
  A gated one stored by such a build that lost its gate before an updated server took it on cannot be told apart.
- **Data that never had a gate is not covered.** A cadence a mail added before #1773, and its discussions, still run
  without approval. 6.7.1 and earlier store no mark for them, and later builds store only the mail origin, which a
  cadence a person made also passes on when it pulls a task a mail filed.
- **6.2 and earlier are not covered.** They drop the version together with the gate.

### Tests

`GroupConversationSchemaMigrationsTest`, `GroupEmailGatePersistenceTest` and `ScheduleClaimEmailGateTest` (the last two on
real MongoDB and PostgreSQL stores), `GroupHitlCoordinatorTest`, `GroupLifecycleOpsTest`, `HitlTimeoutHandlerTest`,
`RestGroupConversationEmailGateLostTest` and the REST, MCP, Slack and Discord tests. Each check was mutation-checked. How
older releases behave was read from their code, not run.
