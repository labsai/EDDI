## 🔀 merge(org): bring packages 5b and 6 up to current main (2026-12-18)

**Repo:** EDDI (`feat/org-6-quota-keys`)

### What changed and why

Packages 5b (background entry points) and 6 (quota keys) go to `main` as one PR. They were
stacked on packages 1–5a, which `main` received as squash merges. Merging `main` straight in
therefore conflicted on every file those packages touched.

- **The 5a branch was merged first, as it was squash-merged on GitHub** (`0a95af0079`). It
  carries the review fixes of PR #1540. After it, `main` itself conflicted in only four files.
- **The 5a review design and the 5b design disagreed on `@Scheduled` methods of `@OrgBound`
  classes.** 5a allowed a method-level `@PlatformPlane`. 5b moved those jobs into their own
  beans and narrowed `@PlatformPlane` to classes. 5b's design is kept:
  `OrgEntryPointBindingTest` checks that every job and startup observer starts with
  `OrgJobs.run`, and no method-level `@PlatformPlane` is left in the sources.
  - 5a's regression test that a method-level look-alike does not classify a class is kept.
- **19 background entry points that `main` added since are now bound through `OrgJobs`.**
  - Startup observers: `DatastoreTypeGuard`, `A2AInboundFiles`, `AttachmentGrantBackfill`,
    `BlobBackendStartupCheck`, `AuditCheckpointSchedule`, `DocumentWorkDir`,
    `DocumentIndexDefaultCheck`, `DocumentJobSweeperSchedule`, `ErasureGuard` and
    `HealthRollupSchedule`.
  - Jobs: `ContinuationRecoverySweep`, `ErasureGuardMaintenance`, `HealthDirtyDays`,
    `HealthRollupSchedule.reconcile`, `HealthTurnRetention`, `EmailSmimeCertificateMonitor`,
    `SlackPauseNotifier`, `RagSourceIngestionService.sweepPendingCleanups` and
    `PendingSubAgentDeletes`.
  - Each keeps its body in a private `…Bound` method, as package 5b did.
- **`DocumentSpendGate`** charges a spend owner without a tenant to the bound org's quota key
  (`OrgQuotaKeys.current`), not to the default tenant directly.
- **`OrgHandOffGuardTest`'s leftover list follows the code.**
  - It drops 20 classes that 5b and 6 already made carry the org.
  - It pins `RestAgentHealth` and `RestDocumentLibrary`. They are `main`'s new
    `StreamingOutput` bodies, in the same group as the five streaming resources 5b had
    already pinned. The per-site hand-off work converts all of them.
- **Three hand-offs the class-level guard counted as converted now carry the org.** Package 6
  let `PROPAGATES` accept the caller-identity wrappers, so one wrapped site took a whole class
  off the leftover list. These three classes had other sites that still ran unbound:
  - `SlackEventHandler`'s late answer captures the org before it hands the delivery to the
    executor.
  - `ClusterAdminService` settles a replay under the org the replay was submitted in. The
    replay-claim renewal is marked org-neutral, since it only touches NATS KV.
  - `GroupHitlPauseCommittedEvent` records the org it was fired under, and
    `SlackPauseNotifier`'s asynchronous observer binds it.
  - The class-level check still cannot see a class's other sites. The per-site hand-off guard
    in a later PR closes that.
- **Tests written against signatures `main` has since changed:**
  - `SchedulePollerServiceTest` (`tryClaim` returns the claimed schedule).
  - `ConversationTitleServiceTest` (`summarizeWithUsage` takes the secret access).
  - `AgentTestServiceTest` (`run` takes the run authority).
  - `AgentDeploymentManagementClusterTest` (the sweep reads `readReadableDeploymentInfos`).
  - Each used to pass on a stub that no longer matched, or fail on one.
- `ExportArchiveRetentionJobTest` is marked `@SharedWorkingDirTmp`, as `main`'s guard requires.
- `OrgEntryPointBindingTest`'s floors are now the merged tree's counts: 32 `@Scheduled` methods
  and 37 startup observers.

### What's next

The store-routing packages 7a–7f follow as the next PR, merged with `main` the same way.
