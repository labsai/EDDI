## 🔒 fix(security): four small authorization gaps (2027-01-02)

**Repo:** EDDI (`fix/authorization-small-gaps`)

Low-severity findings of the 2027-01-01 security review, one commit each.

### Email-started turns: the escalation guard covers every control endpoint (A1-1)

`POST /administration/team-budgets/transfers`, `POST /channelstore/discord/{id}/commands` and
`PUT /administration/quotas/{tenantId}` answered a turn an email started, although their siblings refuse it. All three
are in `EscalationGuard.GUARDED_PATHS` now. Comparing the lists with every writing JAX-RS method found more: model
prices, tool cost counters, the admin state reset and health report links are refused for good; descriptors, alert
rules, test suites, evidence verdicts, outcomes, branding, cluster, GDPR and other administration writes need a person's
approval. The MCP twins are in step.

- `EscalationGuardEndpointCoverageTest` fails for a `POST`/`PUT`/`PATCH`/`DELETE` that `eddi-user` may not call and that
  is neither refused nor listed as reachable with a reason. `EscalationGuardMcpParityTest` does the same for MCP tools.
- Schedules, team cadences, backlogs and test runs stay reachable: what a mail starts there is tainted itself.
- Endpoints open to `eddi-user` are outside both tests.
