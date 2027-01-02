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

### A2A discovery respects workspaces (A6-3)

`GET /a2a/agents` listed private agents to every signed-in user. The cached cards are still shared, but each request is
filtered with the caller's `USE` access, the check `message/send` makes. The default card is the first A2A-enabled agent
an anonymous caller may use (`404` when there is none), whoever asks, because it is cached for everyone. A per-agent
card needs `USE` too, so an unpublished agent answers an anonymous peer like an unknown id. Nothing changes while
workspaces are not enforced.

### The Platform Operator's marker is reserved for administrators (A9-1, defence in depth)

The Manager recognises an operator by `[eddi-platform-operator]` in the descriptor description, which every editor could
write. With authorization on, a `PATCH` by anyone but `eddi-admin` is refused (`403`), and a duplicate, a create or an
import drops the marker; the import says so in its warnings. Any case and whitespace inside the brackets count.

- Sending the stored description back unchanged is allowed, because the Manager's rename sends name and description
  together.
- An editor's merge import over the operator itself leaves its description alone.
- `OperatorMarkerTest` fails when the constant and the Manager's `operator-marker.ts` drift.
- Markers stored before this change are not removed.

### The CSP names the one GitHub URL, not the host (A10-2)

`connect-src` allowed all of `https://api.github.com`, every path and method, for the Manager's update check. It now
names the exact URL, and `/workforce`, which never calls it, has its own policy without it. `CspPolicyTest` reads the
URL from `updates.ts`, so the two cannot drift. Per CSP Level 3 (§6.7.2.8, §7.6) the path is not checked after a
redirect, so a renamed repository still works, and the comment in `application.properties` no longer promises more than
the directive gives: navigation stays open. Not tried in a browser.
