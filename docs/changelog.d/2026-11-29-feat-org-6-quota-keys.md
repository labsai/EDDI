## ✨ feat(org): key usage and quota counters by the bound org (organizations Phase 1, package 6) (2026-11-29)

**Repo:** EDDI (`feat/org-6-quota-keys`, stacked on `feat/org-5b-jobs`)

### What changed and why

Phase 1 task 4 (plan §12). Usage and quota counters were keyed by `getDefaultTenantId()`. In
multi mode that charges every org's usage to one tenant.

- **`OrgQuotaKeys.current(singleModeKey)`** returns the quota key of the bound org.
  - In single mode it is the configured `eddi.tenant.default-id`, byte for byte. So every
    existing counter and budget stays on its key.
  - In multi mode it is the org id.
  - It reads the binding with `OrgContext.require()` in every mode. Single mode does not need
    the org to compute the key, but an unbound caller is still counted and named as a fallback,
    and the Phase 1 exit requires that count to be zero. In multi mode an unbound caller fails
    closed.
- **17 of the 22 sites now use it.** A site was converted only once its path was shown to be
  bound:
  - `RestAgentAdministration` (2);
  - `TurnCostMeter` (2);
  - `LlmSpendGate` (3), `LoopSideCallSpend` (1) and `ToolLoopRunner` (2);
  - `ConversationTitleService` (2);
  - `DreamService` (3) and `LessonConsolidationService` (2).
- **Paths bound for that:**
  - **The caller identity wrappers carry the org.** `CallerIdentityContext.withIdentity`,
    `withIdentitySupplying` and `propagate` now capture the creating thread's binding and
    restore it where the work runs. Run inline, that is a no-op. The class's own rule says the
    next binding belongs there, not at the call sites. This covers, with no change at the call
    sites:
    - group discussions and their fan-out (`GroupConversationService`, `PhaseExecutionEngine`,
      `TaskForceEngine`, `GroupHitlCoordinator`, `GroupTieBreakPauses`,
      `RestGroupConversation`);
    - tool calls on the timeout executor (`ToolExecutionService`);
    - MCP calls (`McpCallsTask`);
    - model-cascade timeouts (`CascadingModelExecutor`).
  - **Schedule fires.** A background fire binds as a job (`OrgJobs`, per item once schedules
    carry their org). A manual fire keeps the requester's org on its thread. Dream and lesson
    consolidation run as schedule fires; an on-demand lesson run comes through the
    `@OrgBound` `RestGroupLessons`.
  - **Title generation** keeps the turn's org on its generation thread.
  - **Agent test runs** keep the requester's org on these threads: the run, each case, the
    heartbeat, the late charge (captured when the stage is set up, not when it completes) and
    the re-purge.
  - **Slack.** `SlackEventHandler` and `SlackInteractivityHandler` keep the webhook request's
    org on their handler threads. That covers Slack turns, conversation starts, group
    discussions and HITL approvals.
  - **`/v1` streaming.** `RestOpenAiAdapter` captures the org in the resource method and runs
    the `StreamingOutput` body under it. The body runs after the method has returned, so it was
    unbound before.
  - **Dead-letter replay** (`ClusterAdminService.replay`, reached from the two platform-plane
    admin resources) binds as a background entry point until a dead letter carries its org
    (plan §8.9).

  An independent review traced every production caller of the converted sites and found these
  last three paths unbound. They are bound now.
- **The hand-off ratchet** (`OrgHandOffGuardTest`) changed:
  - it accepts the identity wrappers as propagation;
  - it now also sees `StreamingOutput` and `SseEventSink`, the after-return hand-offs of plan
    §6.2;
  - it skips interfaces, which only declare a hand-off's signature.

  15 classes left the pinned list: the 13 above and the two Slack handlers. Four not-yet-converted
  after-return classes joined it: `RestA2AEndpoint`, `RestConversationRatingAdmin`,
  `RestUserEvents` and `SseUserEventSink`. It now pins 60 classes, against 71 before.
- **The remaining 5 sites still use `getDefaultTenantId()` directly.** `OrgQuotaKeyGuardTest`
  pins their classes; a new direct use fails, and a converted class must leave the list.
  - `SystemSpendMeter` (3) and `TeamBudgetService` (1): the group threads now propagate, but
    these are also reached from paths this package did not trace, such as the convergence
    judge's own executor. They convert once those are traced.
  - `SpendControlChangeService` (1): the admin names a tenant, and an empty name defaults to
    the configured one. The bound org is the wrong replacement there; the spend-control
    package decides.
- **`getDefaultTenantId()` keeps one meaning: the single-mode key.** It is not deprecated,
  because `OrgQuotaKeys.current` takes it as an argument. Its Javadoc and the guard enforce the
  rule.

**Not in this package:** `TenantQuotaService`'s own uses of its default id. These are the
conversation and API-call slots, and the outage counter tag. They come with the quota package
that re-keys `TenantQuotaService`.

### Tests

- **`OrgQuotaKeysTest`:**
  - single mode returns the configured key unchanged (`"Tenant-X "`), with no fallback when
    bound;
  - an unbound single-mode caller gets the key and is named as a fallback, as the caller rather
    than the helper;
  - multi mode keys by the org and fails closed unbound.
- **`OrgTestRequests.fallbacksDuring`** (new). It returns the fallback sites a block triggered
  on any thread. A bound `default` and the fallback `default` return the same key, so only this
  can tell them apart.
- **`ConversationTitleServiceTest`:** the model call and its charge run in the turn's org on a
  real separate thread, with no fallback.
- **`CallerIdentityContextTest`:** all four wrapper forms carry the org to a pooled thread, and
  the thread keeps nothing afterwards.
- **`SchedulePollerServiceTest`:** a background fire runs bound on its worker thread, and a
  manual fire keeps the requester's org.
- **`SlackEventRoutingBindingTest`:** a Slack turn runs in the webhook's org on the handler
  thread.
- **`RestOpenAiAdapterTest`:** the `/v1` streaming body runs in the request's org, after the
  method has returned.
- **`ClusterAdminServiceTest`:** a replayed dead letter's turn runs bound, and the binding ends
  with the replay.
- **`AgentTestServiceTest`** and **`AgentTestRunnerTest`:** the run thread, and each case on the
  case executor, keep the requester's org.
- **`OrgQuotaKeyGuardTest`** (new). The ratchet over direct `getDefaultTenantId()` uses, with a
  floor of 17 keyed sites.
- **Mutation checks:** removing any of these fails a test:
  - one of the three identity-wrapper bindings;
  - the title, manual-fire, run, case or Slack-handler propagation;
  - capturing the `/v1` org when the stream is written instead of in the method;
  - the replay's job binding;
  - the fire's job binding;
  - the `require()` in `OrgQuotaKeys.current`;
  - and turning one converted site back into a direct use.
