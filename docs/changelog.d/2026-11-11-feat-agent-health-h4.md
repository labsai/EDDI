## ✨ feat(health): Agent Health status, profiles, presets, HEALTH alerts and owner report links (2026-11-11)

**Repo:** EDDI (`feat/agent-health-h4`, on top of `feat/agent-health-h3`)

### What changed and why

Phases H4 and H4b of [`planning/agent-health-plan.md`](../../planning/agent-health-plan.md): every agent now has a
**status with reasons**, judged by its own **health profile**; health changes can raise **`HEALTH` alerts**; and a
business owner without Manager access can read a **branded, read-only report** through a link. Documented in
[`docs/agent-health.md`](../agent-health.md#status-and-reasons); the backend's answers and deviations are in the new
§15 of [`planning/agent-health-api.md`](../../planning/agent-health-api.md).

- **Status** (`HealthStatusRules`, pure): every counted measure `GREY` → `NOT_ENOUGH_DATA`; a critical measure `RED` →
  `NEEDS_ATTENTION`; any counted measure `AMBER`/`RED`, or a significant change for the worse of at least 2 pp (rates)
  or 10 % (others) → `WATCH`; else `HEALTHY`. Counted are scored measures no active override ignores; the quality
  section never counts (a status must not vary with the caller's rating rights). **Reasons**: at most five, severity
  (`RED`, `AMBER`, `INFO`) then critical first then size of change; texts like "Resolution 41 % (−12 pp since v8 on
  3 Nov)" with the explaining marker's id; the mandatory `INFO` "Resolution rests mostly on silence" when `silence` is
  more than half of the resolved sessions (plan §8). The report and the portfolio now carry real `status`, `reasons`
  and `topReason`; `sort=attention` is status severity, then worsening, then traffic; `status=` filters.
- **Presets** `support`, `sales`, `assistant`, `task` as code defaults in `HealthDefaults.PRESETS` (critical measures
  and thresholds; escalation and abandonment are banded now). Without a profile the traffic picks `support` or `task`
  as before.
- **Health profile** (`HealthProfile`, `EffectiveHealthProfile`, `HealthProfileValidator`, `HealthProfiles`): an
  unversioned admin resource per agent — MongoDB `healthprofiles`, PostgreSQL `health_profiles` — with preset,
  critical measures, thresholds, budgets (`costPerResolvedUsd`, `costPerSessionUsd`, `tokensPerTurn` make their cost
  measures scored), SLO (`agentTurnSuccess` also derives the failure bands; a per-agent `apdexTMs` the rollup applies,
  recounting the retention on change; `minTurnsForBurnAlert`) and overrides (`IGNORED` measure or section until a day;
  expired ones ignored, not refused). `GET|PUT|DELETE /agents/{agentId}/health/profile` (VIEW / EDIT) and
  `GET /health/presets`; `400 {"violations": [{path, message}]}` with dotted paths. A save or delete writes a
  `PROFILE_CHANGE` marker. Not part of agent export or sync.
- **`HEALTH` alerts** (`AlertSource.HEALTH`, `HealthAlertEvaluator`): `healthTriggers` `STATUS_CHANGE` (the 7-day
  status entered `WATCH`/`NEEDS_ATTENTION`), `BURN_RATE` (2× the error budget over the last 3 days and today, each with
  the profile's volume floor), `CRITICAL_TREND`. Evaluated after each rollup pass, edge-triggered per rule and agent
  (MongoDB `healthalertstate`, PostgreSQL `health_alert_state`), fired through the existing engine — dedupe key per
  condition, throttle, digest, outbox. `AlertCondition` gains `healthTriggers`/`healthStatuses`, `AlertMatch`
  `healthStatus`/`previousHealthStatus`/`measureId`; the validator refuses health fields on other sources and the
  other sources' fields on `HEALTH`. Health only alerts (decision 7).
- **Owner report links (H4b)** (`HealthReportLinks`, `HealthReportRateLimiter`, `RestSharedHealthReport`):
  `POST|GET|DELETE /agents/{agentId}/health/reports` (EDIT; `quality` only with the ratings right) and the public
  `GET /health/reports/{token}`. Tokens are 256 bits, shown once, stored as SHA-256 only and found by hash lookup;
  malformed, unknown, expired and revoked tokens all answer the same 404; rate limits per link, overall and for
  unknown tokens; `no-store`, `no-referrer`, `noindex`; branded from the white-label settings; only the link's
  sections, no drill-down or ids. The permit rule `quarkus.http.auth.permission.health-report` opens `GET`/`HEAD` of
  `/health/reports/*` and nothing else. The Manager page at `/manage/health-report/<token>` is not built yet.
- **`Measure.tested`**: every measure now says whether its kind has a significance test at all (rates, Apdex, counts)
  — derived from how `HealthMeasures` builds it, not a hand list — so `significant: false` can be told apart from
  "never tested".
- **Portfolio batching**: `IHealthOutcomeStore.countsForAgents` (Mongo and Postgres) counts the outcomes of all listed
  agents per origin in one query, so the portfolio and the alerts judge effectiveness without a query per agent.
- **GDPR**: `HealthAdminGdprParticipant` blanks the author of profiles and the creator of links.
- **MCP**: `read_agent_health_profile`, `list_health_presets` (health-read tier) and `update_agent_health_profile`
  (author tier, EDIT). No report-link tool.
- **Platform Operator**: allow-lists the profile, presets and report-link list reads and the profile save (gated);
  deleting a profile and creating or revoking a link are deliberately not granted (the write scope holds no `DELETE`,
  and a token in a tool result would be kept in the conversation and the audit ledger). Prompt teaches status,
  reasons, profiles, presets, `HEALTH` alerts and links. Operator revision 64; the OpenAPI operations snapshot gains
  the eight new operations.

### Review fixes (before merge)

- **Public report endpoint**: a malformed token is a 404 before any limit; unknown tokens are charged before their
  database lookup to a per-client (Quarkus-resolved remote address, trusted proxies only) and a shared lookup bucket,
  refunded when the link is live; per-link and all-reports buckets are charged only after a link is found — so junk
  requests cannot starve links that were read recently. A link's first read shares the lookup bucket with unknown
  tokens, so a flood of junk can still answer that first read with 429 until the bucket refills. `Referrer-Policy: no-referrer` replaces the global header instead of
  adding a second; tokens are scrubbed from trace spans (`HealthReportSpanScrubber`).
- **Status per link**: the shared report judges status and reasons over the link's sections only, and carries no hints
  (override reasons) and no marker ids.
- **Strict creator rights**: every read re-checks that the link's creator still holds `EDIT` on the agent
  (`ResourceAccessGuard.checkPrincipalLevel`, team snapshot from creation); otherwise 404. The creator's roles and
  team membership are creation-time snapshots, administrators' included: when an administrator loses the role,
  revoke the links they created. A link an administrator created is also judged as an ordinary principal first; the
  admin flag only stands while the agent still exists, so a deleted agent's link is 404. `DELETE
  /agents/{agentId}/health/reports` revokes all of an agent's links; deleting an agent revokes them.
- **Rollup** reads the Apdex T past the profile cache, from the MongoDB primary. Report-link token lookups also read
  the primary, so a revocation is seen at once. Profile table DDL on PostgreSQL goes through `PostgresSchema.runOnce`.
  The effect floor tolerates floating-point rounding. MCP `update_agent_health_profile` names a wrong-typed field by
  its path, never its value.
- **Alerts** only remember conditions whose fire was recorded, and
  skip agents whose window still has days waiting for the rollup.
- **Profile** responses list `defaulted` fields; the MCP tool and operator guidance say not to send those back.
- Audit-ledger records for profile saves/deletes and link creation/revocation; GDPR export of profiles saved and links
  created (never tokens); the 20-link cap enforced after the insert; compare-and-set author erasure.
- Docs and the Platform Operator now say the owner report page and link screens are **not yet in the Manager — REST
  only for now** (operator revision 65). Auth E2E spec `health-report.spec.ts` checks the permit rule over HTTP.

### Rebuilt on the rebuilt h3 (2026-11-27)

- Merged `feat/agent-health-h3` at `3d7ceeb` (the `HealthErasureWriter` erasure redesign, `McpToolTiers`).
- **MCP**: the three profile tools are filed in `McpToolTiers` (`read_agent_health_profile` and `list_health_presets`
  under `HEALTH_READ`, `update_agent_health_profile` under `AUTHOR`) and each gate calls `McpToolTiers.of(...)`.
  128 tools; README, AGENTS.md, docs/README.md, docs/mcp-client.md, docs/mcp-server.md and `McpToolContractTest`
  restated. The Health Tools table in docs/mcp-server.md lists the three tools. `list_alert_events` names the `HEALTH`
  source.
- **Erasure decisions per store.** None of the four H4 stores is written by an async writer, so none joins
  `HealthErasureWriter`: health profiles and report links are agent-level administration written synchronously by an
  authenticated admin or editor, and hold only that person's account name (`updatedBy`, `createdBy`), which
  `HealthAdminGdprParticipant` blanks (as the alert rules' authors are); `HEALTH` alert states hold rule, agent,
  status and condition names only; `HEALTH` alert events carry no conversation id and no subject user, so the alert
  writer's guard has nothing to withhold.
- **Fixed while there**: erasing a link's creator left their `creatorAdmin` flag, and `checkPrincipalLevel` admits
  an admin before it looks at the principal, so a link an erased administrator created kept answering. Erasure now
  blanks the team snapshot and the admin flag with the name (MongoDB and PostgreSQL), and `HealthReportLinks.authorized`
  ignores the flag of a link without a creator. On MongoDB the profiles to blank are found on the primary at majority
  read concern, so a lagging secondary cannot hide one just saved. The profile cache is invalidated on the erasing
  node only; other nodes' cached profiles still carry the old `updatedBy` for up to 60 seconds (`CACHE_SECONDS`; the
  stored row is blank at once).
- **Fixed after review**: `checkPrincipalLevel` also admits every principal while workspaces are not enforced (the
  default), so an erased creator's link still served the report with OIDC on and workspaces off. With
  `authorization.enabled=true`, `HealthReportLinks.authorized` now denies a link without a creator before asking the
  guard, whatever the workspace settings; with authentication off every link is created as `anonymous`, there is no
  account to erase, and the link is allowed as before. The docs now say that the "creator still holds EDIT" re-check
  applies only where workspaces are enforced.
- **Fixed after review**: the session views (`/health/sessions`, `list_agent_health_sessions`) pick an agent's
  auto-preset, and so their default origins, from the window and baseline rows like the report and the series, not
  from the window alone.
- **Platform Operator**: revision 85 (h3 is at 84).

### Second review round (2026-12-06)

- **Profile writes return their predecessor** (`IHealthProfileStore.write`/`delete` now answer the profile replaced
  or deleted, read in the same atomic step: MongoDB `findOneAndReplace`/`findOneAndDelete`, PostgreSQL a transaction
  under a per-agent advisory lock and `DELETE … RETURNING`). `HealthProfiles` decides whether an Apdex T change needs
  a recount against that, not against its 60-second cache, which could hold a value another node had since replaced.
- `HealthDirtyDays.markRange` (the recount marks) writes through like the deletion marks: one retry, then the days are
  kept for the next flush with a WARN, instead of a store failure only being logged.
- **HEALTH alerts wait correctly**: the pending-day check is bounded below by the window's start
  (`IHealthDirtyDayStore.earliestPendingFrom`, MongoDB and PostgreSQL), so an older pending day outside the window no
  longer hides a newer one inside it, and it also counts a day that failed its rollup (deferred, so marked after the
  pass started, yet stale). An exact 2× burn now fires (a 1e-9 tolerance: `1 − 0.99` is a hair above 0.01).
- **Status reasons**: the "rests mostly on silence" INFO reason keeps one of the five slots instead of being cut when
  five measures already have reasons.
- **Profile responses**: when only some thresholds are stored, `defaulted` also names each inherited one as
  `thresholds.<measure>` (the SLO-derived `agentFailureRate` included), so a write-back that leaves them out keeps
  them following the preset. An override with a blank `measure` and a `section` is a section override, as the
  validator reads it, not one of an empty measure id.
- **Owner report links**: the link cap counts every live link after the insert (`≤ 20`, the new one included) instead
  of the new link's rank by creation time, which a creation that took its time earlier but inserted later passed;
  two creations racing for the last slot may now both be refused. A known token is charged to its per-link and
  all-reports read buckets **before** its database lookup (once per request), so a held token cannot buy unlimited
  lookups; the lookup still runs, so revocation is immediate. The link URL is built on the creating request's base,
  no longer on `eddi.self.base-url` (EDDI's own, often internal, address). `HealthReportSpanScrubber` also scrubs
  `/manage/health-report/<token>`, and the docs tell proxies to mask both paths.
- `update_agent_health_profile` answers a refused save (400) as an MCP error result — `error`, `errorCode` and the
  `violations` with their dotted paths — instead of a normal result.
- GDPR: erasure invalidates the profile cache once the authors are blanked, even if the link store then fails; the
  export lists every profile and link instead of cutting at 10,000. Deleting an agent runs the profile delete, the
  cache invalidation and the alert-state delete each behind its own failure boundary.
- Docs: the override example uses `section`, the `task` preset row and the shared thresholds (assistant has its own
  Apdex and coverage bands) are corrected; the Claude Code skill says to leave out `defaulted` fields.
- **Platform Operator**: revision 86 — a HEALTH alert rule is changed over REST (the editor does not offer that
  source yet), and the creator-EDIT re-check of a report link applies only where workspaces are enforced.
- Tests: contract tests for the predecessor writes, the bounded pending lookup and creator isolation in the link
  erasure (Mongo and PostgreSQL ITs); `countsForAgents` fixtures that tell the agent and date filters apart; the shared
  report's redaction checked against a populated marker id and override reason.

### Design decisions

- Quality is left out of the status everywhere, so the report, the portfolio and the alerts agree and no rating leaks
  through a status; profiles cannot make a quality measure critical.
- Burn-rate windows are whole UTC days because the rollup keeps daily rows; documented as a limitation.
- Alert conditions are edge-triggered (stored state per rule and agent); a new rule reports a current status once.
- Report links are keyed and rate-limited by token hash; only requests for unknown tokens are also charged to the client address, so junk traffic cannot starve links that were read recently (a not-yet-known link's first read shares the lookup bucket with junk and can get a 429 under a flood).

### Next

- Manager: the profile editor, the owner report page at `/manage/health-report/<token>` (no sign-in), and the `HEALTH`
  source in the alert-rule editor.
- H5: business join (outcome events, `externalRefs`).

### Still open

- Manager UI for profiles, links and the report page (REST/MCP only for now); the `HEALTH` source in the alert-rule editor.
- Review item M3 is implemented as a read-time creator-rights re-check plus revoke-on-delete; a revoke on space move is not separate.
- No dedicated MCP tool for revoking all links of an agent (REST only).

### Merge of `feat/agent-health-h3` (2026-12-07)

- `StoreParameterChecks.EDDI_TABLES` now lists `health_alert_state`, `health_profiles` and `health_report_links`.
- The Platform Operator's `BODY_HEALTH` keeps h3's short form (cost budget) and adds the status, reasons, profile, presets and
  report-link lines in the same style; the profile write section is unchanged. Operator revision 96 (h3 is at 95).
- `docs/agent-health.md` "Diagnosing a worse agent" no longer says a null `status` is expected: H4 computes it.
- MCP tool count 131, as `McpToolContractTest` counts it.

### Merge of `main` after #1389 (2026-12-09)

- #1389 (Agent Health 4/N) was squash-merged; this branch is merged onto `main` and keeps only its own status, profile,
  presets, `HEALTH` alert and owner-report-link package on top of main's health code.
- `StoreParameterChecks.EDDI_TABLES` lists main's `health_daily_fence` and `health_pending_marks` plus this PR's
  `health_alert_state`, `health_profiles` and `health_report_links`.
- The `HEALTH` alert evaluation and the report-link purge run at the end of every rollup pass, in main's `recorded(...)`.
- The portfolio order keeps main's agent-id tie-break after the status order.
- The Platform Operator's health, health-write and `HEALTH`-alert text is shortened to fit the cost budget main's prompt
  growth left (the detail is on the docs page). Operator revision 102 (main is at 101).
- CI fix after the main merge: `HealthOutcomeStoreContract.countsForAgents` called the store's two-argument `upsert` with one argument (it uses the contract's `upsert` helper again); code-quality findings: the unused `profile` parameter of `HealthStatusRules.notEnoughData` is gone and `HealthReportService.withoutHints(List)` is renamed `withoutHintsOf` so it no longer overloads the `Object` variant.
