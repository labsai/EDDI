## 🐛 fix: startup, shutdown and schedule noise found by the 6.8.0 live test (2026-12-28)

**Repo:** EDDI (`fix/startup-shutdown-schedule-noise`)

### What changed and why

- **Org fallback log.** `[SECURITY] org data accessed without an org binding` is logged at DEBUG, not WARN. Only single
  mode reaches that line (multi mode throws instead), and nothing is wrong with such a deployment. The metric
  `eddi.org.context.fallback` and its observer are unchanged.
- **Full turn queue.** A turn the coordinator refuses (full per-conversation queue, coordinator capacity, a refused submission) is one WARN
  line without a stack trace, written by the coordinator (`ConversationQueueRefusedException`); it was an ERROR with a
  trace and, over REST, a second WARN. A queue-full refusal moved from DEBUG to WARN at the coordinator. Other failures
  to submit stay ERROR.
- **Schedules at startup.** The poller claims nothing until the startup agent deployment has finished
  (`IAgentsReadiness`), for at most 10 minutes. A due schedule used to fail with `AgentNotReadyException`.
- **Imported schedules.** An import creates the schedules of an agent that is not deployed disabled with
  `disabledReason=agent-undeployed`, so the deploy switches them on. They used to fail until dead-lettered. A deploy that
  overlaps the import is checked for after the write, so the schedule does not stay off.
- **Shutdown.** The poller stops claiming at the shutdown signal, and a fire that fails while the node is stopping is
  released without counting a failure (new `IScheduleStore.releaseClaim`). A log flush that meets the already closed
  MongoDB client is an INFO line, not an ERROR.

### Design decisions

- Release keeps the row as a failed attempt leaves it (same run id and idempotency key, `nextRetryAt` after the backoff
  base), only without the count. Re-arming it as a skip would have dropped the occurrence record a retry needs.
- A merge import onto a deployed agent leaves new schedules enabled.

**Files:** [`SchedulePollerService.java`](../../src/main/java/ai/labs/eddi/engine/runtime/internal/SchedulePollerService.java),
[`RestImportService.java`](../../src/main/java/ai/labs/eddi/backup/impl/RestImportService.java),
[`ConversationService.java`](../../src/main/java/ai/labs/eddi/engine/internal/ConversationService.java),
[`OrgContext.java`](../../src/main/java/ai/labs/eddi/engine/org/OrgContext.java),
[`DatabaseLogs.java`](../../src/main/java/ai/labs/eddi/engine/runtime/DatabaseLogs.java)
