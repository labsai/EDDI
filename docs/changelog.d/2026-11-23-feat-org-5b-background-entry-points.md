## ✨ feat(org): bind the org in every scheduled job, startup observer and deploy path (organizations Phase 1, package 5b) (2026-11-23)

**Repo:** EDDI (`feat/org-5b-jobs`, stacked on `feat/org-5-background-binding`)

### What changed and why

Plan §7.4 and Phase 1 task 3. Background entry points run on threads that no request bound.
Before this change, everything they read used the unbound single-mode fallback.

- **`OrgJobs.run(reason, work)`** is the single way into a background entry point.
  - **Single mode** binds the default org, which owns every record. So org data read on the
    entry point's own thread is read bound, not through the fallback.
  - **Multi mode** enters `OrgScope.platform(reason)`. There, `OrgContext.require()` throws until
    the entry point binds each item's org, so a job that has not been converted fails closed.
    Multi mode is refused at startup in this release.
  - Records carry no `orgId` until the stamping package, so per-item binding cannot exist yet.
    `OrgJobs` keeps that later conversion in one place.
- **All 23 `@Scheduled` methods and 27 `StartupEvent` observers** (in 40 classes) start with
  `OrgJobs.run("job:…"` or `"startup:…"`. A mechanical transform moved each body into a private
  `…Bound` method, unchanged. The `@Observes` stays on the observer, so the observer set does not
  change. `OrgConfig` and `DataLayoutGuard` are left alone: they configure the mode and the layout
  this depends on.
- **`AgentDeploymentManagement`**, where every migration and the startup deployment run:
  - the startup deployment, the 10-second deployment sweep and the daily version management bind
    as jobs;
  - a deployment that another node announced over NATS binds as a job until the event carries its
    org (plan §8.9);
  - an on-demand deployment that a request asked for keeps the requester's org on the executor
    (`OrgPropagation`). That takes the class off the hand-off guard's list, which now pins 71.
- **The three jobs on `@OrgBound` classes moved to their own beans.** A scheduler thread has no
  request to resolve from, and ArC intercepts self-invocation. So the method-level
  `@PlatformPlane` of package 3 left their non-private helpers trying to resolve an org.
  - `ConversationRetentionJobs` now fires the ended-conversation and user-memory sweeps.
  - `ExportArchiveRetentionJob` now fires the archive sweep, keeping its identity and its
    configurable interval.
  - Each binds through `OrgJobs` and then calls the resource, which keeps that binding. Calling a
    resource bean from background code is one of the plan's §7.3 conversions, due in Phase 3.
- **`@PlatformPlane` is type-only now**, and `OrgBoundInterceptor` no longer skips a
  `@PlatformPlane` method. That dead code went with the three jobs.

- **Inside `OrgScope.platform`, org-plane code refuses** (`OrgBindingException`) unless the
  platform code bound the item's org first with `OrgContext.runAs`. Until now `OrgRequest`
  resolved the request's org there. For a job that meant whatever the resolver made of a thread
  with no request, so a multi-mode job calling an `@OrgBound` bean would have run under that org
  instead of failing closed. Single mode never enters the platform scope, so nothing changes
  there.

**Not in this package:**
- the after-return work (`AsyncResponse`, streaming, SSE, LLM callbacks);
- the NATS consumers, which need task 6's `Eddi-Org` header. In `AgentDeploymentManagement` the
  undeploy branch and the staleness check of a remote deployment event still run inline on the
  NATS thread, unbound;
- the 71 raw hand-offs `OrgHandOffGuardTest` pins. Among them are some wrapped entry points that
  do their real work on a thread they start themselves, and the binding does not reach it:
  - `HitlCrashRecoveryObserver`'s startup recovery;
  - `OperatorRevisionCheck`;
  - `UnrestrictedSecretsCheck`;
  - `AuditKeyring`'s derivation thread.

  The same goes for periodic work scheduled in code rather than with `@Scheduled`: the cluster
  HITL recovery sweep, the audit-ledger and log-store flushes, and the cluster watcher and
  activity polling;
- `ShutdownEvent` and `@ObservesAsync` observers, which are neither bound nor guarded yet;
- `PostgresStartupSchemaLock` holding one connection across two bindings (acquire and release).
  That matters only once the PostgreSQL layer checks that a connection never spans a change of
  binding.

`@PostConstruct` methods of `@Startup` beans are not guarded either. The ones that exist
register modules, validate configuration or open a store, and read no records. The stamping
package rechecks them once stores read the org.

### Tests

- **`OrgJobsTest`:**
  - single mode binds `default`, and the fallback observer never fires;
  - multi mode enters the platform scope, where `require()` throws and per-item `runAs` works;
  - a reason is required.
- **`ConversationRetentionJobsTest`** and **`ExportArchiveRetentionJobTest`:** the resource is
  called while bound.
- **`AgentDeploymentManagementClusterTest`:**
  - an on-demand deployment keeps the requester's org on a real worker thread;
  - a deployment announced from another node, and the deployment sweep, bind as jobs.
- **`OrgEntryPointBindingTest`:**
  - an `@OrgBound` class has no `@Scheduled` method;
  - every `@Scheduled` method and `StartupEvent` observer starts with `OrgJobs`. This is checked
    per method, not per file, and with floors of 20 jobs and 25 observers so a broken pattern
    cannot pass.

  These replace the two method-level `@PlatformPlane` guards.
- **Mutation checks:** removing any of these fails a test:
  - `OrgJobs`' single-mode binding;
  - the on-demand propagation;
  - the binding of the announced deployment, the sweep or a retention job;
  - one job's or one observer's `OrgJobs` call;
  - and putting a `@Scheduled` method back on an `@OrgBound` class.
