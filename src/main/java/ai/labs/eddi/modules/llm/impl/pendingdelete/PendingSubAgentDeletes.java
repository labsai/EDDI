/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.engine.model.Deployment.Environment;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Finishes permanent deletes of dynamic sub-agents that only partly succeeded.
 * <p>
 * A permanent delete removes the agent's current version and then its version
 * history (on MongoDB in two steps, with no transaction between them), and the
 * teardown then deletes its deployment records. When the current version is
 * gone the agent can no longer run and the teardown reports it deleted — but a
 * failure of either later step used to leave the history or the records behind
 * with nothing but a log line, and an administrator had to find and remove them
 * by hand. {@link #record} now writes a durable {@link PendingSubAgentDelete
 * marker} instead, and {@link #sweep} retries it:
 * <ul>
 * <li>on every node, every
 * {@code eddi.dynamic-agents.pending-delete.sweep-interval} (default 5m), at
 * most {@code max-per-sweep} markers per node and pass. A marker is claimed
 * atomically for {@link #CLAIM_DURATION}, which is not renewed: a pass stops
 * starting retries once half of it has gone by and leaves the rest of its batch
 * to lapse, but a single retry that outlasts the claim can still overlap
 * another node's retry of the same marker. The claim id guards only the writes
 * to the marker; overlapping deletes are harmless because they are idempotent
 * and conditional (below);</li>
 * <li>the marker is deleted only once every leftover it names was removed (the
 * deletes are idempotent, so a success means nothing is left);</li>
 * <li>a failed retry waits 1, 2, 4 … minutes (at most 6 hours) and, after
 * {@code max-attempts} attempts, stops: the marker stays, marked exhausted, and
 * the ERROR log names the agent for an administrator;</li>
 * <li>the retry never removes a current version: it reads from the primary
 * whether the id has one, removes the history only while it has none
 * ({@link IAgentStore#deleteHistoryIfNoCurrentVersion}), and reads again before
 * removing the deployment records. An id that has a current version is left
 * alone and its marker dropped with a warning. No path writes a permanently
 * deleted agent id again today (an import or a new agent gets a fresh id), so
 * this guards a future one. Only the history removal is one statement with its
 * check, and only on PostgreSQL: on MongoDB the history removal, and on both
 * databases the removal of the deployment records, follow their check as a
 * separate step, so a write of the id from another node in between is not
 * excluded;</li>
 * <li>an {@link PendingSubAgentDelete#unconfirmed() unconfirmed} marker
 * ({@link #recordUnconfirmed}) comes from a delete that failed while the
 * primary could not say whether the current version was removed. The teardown
 * then neither reports the agent deleted nor puts its deployment records back.
 * The sweep reads the primary again: gone, and the cleanup above runs; still
 * there, and the delete never removed it — the records the teardown had marked
 * undeployed are put back as deployed (so the deployment sweep serves the agent
 * again and its conversation's cleanup can find it) and the marker is
 * dropped.</li>
 * </ul>
 * {@link #record} itself can fail; it then returns {@code false}, counts
 * {@code record_failed} and logs an ERROR, and no sweep will retry those
 * leftovers — an administrator removes them by hand. Outcomes are counted on
 * {@link #METRIC}. Markers hold ids only; see {@link PendingSubAgentDelete}.
 */
@ApplicationScoped
public class PendingSubAgentDeletes {

    private static final Logger LOGGER = Logger.getLogger(PendingSubAgentDeletes.class);

    /** Counter of marker outcomes, tagged {@code outcome}. */
    public static final String METRIC = "eddi.subagents.pending_delete";

    /** The first retry's delay, and the backoff's unit. */
    static final Duration BASE_BACKOFF = Duration.ofMinutes(1);
    /** The longest wait between two retries of one marker. */
    static final Duration MAX_BACKOFF = Duration.ofHours(6);
    /**
     * How long a sweep's claim keeps a marker from other sweeps. Not renewed: a
     * pass starts no retry after {@link #CLAIM_BUDGET}.
     */
    static final Duration CLAIM_DURATION = Duration.ofMinutes(10);
    /**
     * How long into a pass it still starts retries of the markers it claimed; the
     * rest lapse and a later sweep claims them again.
     */
    static final Duration CLAIM_BUDGET = CLAIM_DURATION.dividedBy(2);

    private final IPendingSubAgentDeleteStore store;
    private final IAgentStore agentStore;
    private final IDeploymentStore deploymentStore;
    private final MeterRegistry meterRegistry;
    private final int maxPerSweep;
    private final int maxAttempts;
    /** The elapsed-time source for {@link #CLAIM_BUDGET}; replaced in tests. */
    LongSupplier nanoTime = System::nanoTime;

    @Inject
    public PendingSubAgentDeletes(IPendingSubAgentDeleteStore store, IAgentStore agentStore, IDeploymentStore deploymentStore,
            MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.dynamic-agents.pending-delete.max-per-sweep", defaultValue = "50") int maxPerSweep,
            @ConfigProperty(name = "eddi.dynamic-agents.pending-delete.max-attempts", defaultValue = "10") int maxAttempts) {
        this.store = store;
        this.agentStore = agentStore;
        this.deploymentStore = deploymentStore;
        this.meterRegistry = meterRegistry;
        this.maxPerSweep = Math.max(1, maxPerSweep);
        this.maxAttempts = maxAttempts;
    }

    /**
     * Records that a permanent delete of {@code agentId} removed its current
     * version but left the named leftovers behind. Never throws.
     *
     * @return {@code true} when nothing was left or the marker was written, so a
     *         later sweep finishes the delete; {@code false} when the marker could
     *         not be written (logged as an error: clean up by hand)
     */
    public boolean record(String agentId, boolean historyLeft, boolean recordsLeft) {
        if (agentId == null || (!historyLeft && !recordsLeft)) {
            return true;
        }
        try {
            store.record(agentId, historyLeft, recordsLeft, Instant.now().plus(BASE_BACKOFF));
            count("recorded");
            LOGGER.warnf("[DYNAMIC] Sub-agent '%s' is deleted, but %s could not be removed yet; cleanup pending, retried in the background",
                    sanitize(agentId), describe(historyLeft, recordsLeft));
            return true;
        } catch (RuntimeException e) {
            count("record_failed");
            LOGGER.errorf("[DYNAMIC] Sub-agent '%s' is deleted, but %s could not be removed, and the pending cleanup could not be recorded "
                    + "either — remove them by hand: %s", sanitize(agentId), describe(historyLeft, recordsLeft), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Records that a permanent delete of {@code agentId} failed and that whether it
     * removed the current version could not be read: the sweep decides from the
     * primary later. Never throws.
     *
     * @param restoreRecords
     *            the deployment records the teardown marked undeployed, as
     *            {@link #deploymentRecord}, to put back if the configuration
     *            survived; empty when the undeploy was wanted for its own sake
     * @return whether the marker was written. When it was not, nothing will
     *         re-check the agent: the caller falls back to treating it as kept
     */
    public boolean recordUnconfirmed(String agentId, List<String> restoreRecords) {
        if (agentId == null) {
            return true;
        }
        try {
            store.recordUnconfirmed(agentId, restoreRecords == null ? List.of() : restoreRecords, Instant.now().plus(BASE_BACKOFF));
            count("recorded_unconfirmed");
            LOGGER.warnf("[DYNAMIC] The delete of sub-agent '%s' failed, and whether its configuration is gone could not be read; "
                    + "it stays undeployed and is checked again in the background", sanitize(agentId));
            return true;
        } catch (RuntimeException e) {
            count("record_failed");
            LOGGER.errorf("[DYNAMIC] The delete of sub-agent '%s' failed, whether its configuration is gone could not be read, and the "
                    + "pending check could not be recorded either: %s", sanitize(agentId), sanitize(e.getMessage()));
            return false;
        }
    }

    /** How a deployment record is named in {@code restoreRecords}. */
    public static String deploymentRecord(Environment environment, int version) {
        return environment.name() + ":" + version;
    }

    @Scheduled(every = "${eddi.dynamic-agents.pending-delete.sweep-interval:5m}", delayed = "3m", identity = "subagent-pending-delete-sweep",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweep() {
        try {
            retryDue(Instant.now());
        } catch (RuntimeException e) {
            LOGGER.warnf("[DYNAMIC] Could not retry pending sub-agent deletes; the next sweep tries again: %s", sanitize(e.getMessage()));
        }
    }

    /**
     * Claims the markers due at {@code now} (at most {@code max-per-sweep}) and
     * retries each.
     *
     * @return how many markers were claimed
     */
    int retryDue(Instant now) {
        String claimId = UUID.randomUUID().toString();
        long started = nanoTime.getAsLong();
        List<PendingSubAgentDelete> claimed = store.claimDue(now, now.plus(CLAIM_DURATION), claimId, maxPerSweep);
        for (int i = 0; i < claimed.size(); i++) {
            PendingSubAgentDelete marker = claimed.get(i);
            if (nanoTime.getAsLong() - started > CLAIM_BUDGET.toNanos()) {
                // The claims are not renewed: past this point another node may claim them
                // again while this pass still works. The rest lapse and are retried later.
                LOGGER.warnf("[DYNAMIC] Pending sub-agent delete pass ran past %s; %d claimed marker(s) left to a later sweep", CLAIM_BUDGET,
                        claimed.size() - i);
                break;
            }
            try {
                retry(marker, claimId, now);
            } catch (RuntimeException e) {
                // The claim lapses and a later sweep tries again.
                LOGGER.warnf("[DYNAMIC] Could not retry the pending delete of sub-agent '%s': %s", sanitize(marker.agentId()),
                        sanitize(e.getMessage()));
            }
        }
        return claimed.size();
    }

    private void retry(PendingSubAgentDelete marker, String claimId, Instant now) {
        String agentId = marker.agentId();
        boolean historyLeft = marker.historyLeft();
        boolean recordsLeft = marker.recordsLeft();
        // Still unconfirmed until a read finds the current version gone.
        boolean unconfirmed = marker.unconfirmed();
        CurrentVersion current = currentVersion(agentId);
        if (current == CurrentVersion.EXISTS) {
            if (unconfirmed) {
                // The failed delete never removed it: the agent survived, undeployed.
                restoreSurvivor(marker, claimId, now);
            } else {
                abandon(agentId, claimId);
            }
            return;
        }
        if (current == CurrentVersion.GONE) {
            // Confirmed: from here a current version is a new write of the id, not the
            // survivor of the failed delete, and is left alone like any other.
            unconfirmed = false;
            if (historyLeft) {
                try {
                    // Never the id-scoped deleteAllPermanently: it would also remove a current
                    // version written since the check above.
                    if (!agentStore.deleteHistoryIfNoCurrentVersion(agentId)) {
                        abandon(agentId, claimId);
                        return;
                    }
                    historyLeft = false;
                } catch (Exception e) {
                    LOGGER.debugf("[DYNAMIC] Version history of sub-agent '%s' still not removed: %s", sanitize(agentId), sanitize(e.getMessage()));
                }
                // The records' removal is not guarded by the history removal's check, and
                // that may have taken a while: read again.
                current = recordsLeft ? currentVersion(agentId) : current;
                if (current == CurrentVersion.EXISTS) {
                    abandon(agentId, claimId);
                    return;
                }
            }
            if (recordsLeft && current == CurrentVersion.GONE) {
                try {
                    if (deploymentStore != null) {
                        deploymentStore.deleteDeploymentInfos(agentId);
                    }
                    recordsLeft = false;
                } catch (Exception e) {
                    LOGGER.debugf("[DYNAMIC] Deployment records of sub-agent '%s' still not removed: %s", sanitize(agentId),
                            sanitize(e.getMessage()));
                }
            }
        }
        if (!historyLeft && !recordsLeft) {
            if (store.complete(agentId, claimId)) {
                count("cleared");
                LOGGER.infof("[DYNAMIC] Finished the pending delete of sub-agent '%s'", sanitize(agentId));
            }
            return;
        }
        int attempts = marker.attempts() + 1;
        boolean exhausted = maxAttempts > 0 && attempts >= maxAttempts;
        if (!store.reschedule(agentId, claimId, historyLeft, recordsLeft, attempts, now.plus(backoff(attempts)), exhausted, unconfirmed)) {
            // Recorded again meanwhile: the new marker stands and is retried.
            return;
        }
        if (unconfirmed) {
            countFailure(exhausted, agentId, attempts, "whether it was deleted could still not be read");
            return;
        }
        if (exhausted) {
            count("exhausted");
            LOGGER.errorf("[DYNAMIC] Gave up removing what is left of deleted sub-agent '%s' (%s) after %d attempts — remove it by hand",
                    sanitize(agentId), describe(historyLeft, recordsLeft), attempts);
        } else {
            count("retry_failed");
            LOGGER.warnf("[DYNAMIC] Could not yet remove what is left of deleted sub-agent '%s' (%s), attempt %d; retried later",
                    sanitize(agentId), describe(historyLeft, recordsLeft), attempts);
        }
    }

    /**
     * The configuration of an unconfirmed marker's agent survived the failed
     * delete: puts back the deployment records the teardown marked undeployed, then
     * drops the marker. A record that cannot be written keeps the marker for
     * another try (setting a record deployed is idempotent).
     */
    private void restoreSurvivor(PendingSubAgentDelete marker, String claimId, Instant now) {
        String agentId = marker.agentId();
        boolean restored = true;
        for (String entry : marker.restoreRecords()) {
            Environment environment;
            int version;
            try {
                int separator = entry.lastIndexOf(':');
                environment = Environment.valueOf(entry.substring(0, separator));
                version = Integer.parseInt(entry.substring(separator + 1));
            } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
                LOGGER.warnf("[DYNAMIC] Skipping unreadable deployment record '%s' of sub-agent '%s'", sanitize(entry), sanitize(agentId));
                continue;
            }
            try {
                if (deploymentStore != null) {
                    deploymentStore.setDeploymentInfo(environment.toString(), agentId, version, DeploymentInfo.DeploymentStatus.deployed);
                }
            } catch (Exception e) {
                restored = false;
                LOGGER.debugf("[DYNAMIC] Deployment record %s of sub-agent '%s' not restored yet: %s", sanitize(entry), sanitize(agentId),
                        sanitize(e.getMessage()));
            }
        }
        if (restored) {
            if (store.complete(agentId, claimId)) {
                count("survived");
                LOGGER.infof("[DYNAMIC] Sub-agent '%s' survived its failed delete; %d deployment record(s) put back", sanitize(agentId),
                        marker.restoreRecords().size());
            }
            return;
        }
        int attempts = marker.attempts() + 1;
        boolean exhausted = maxAttempts > 0 && attempts >= maxAttempts;
        if (store.reschedule(agentId, claimId, marker.historyLeft(), marker.recordsLeft(), attempts, now.plus(backoff(attempts)), exhausted, true)) {
            countFailure(exhausted, agentId, attempts, "it survived its failed delete, but its deployment records could not be put back");
        }
    }

    private void countFailure(boolean exhausted, String agentId, int attempts, String what) {
        if (exhausted) {
            count("exhausted");
            LOGGER.errorf("[DYNAMIC] Gave up on the pending delete of sub-agent '%s' (%s) after %d attempts — check it by hand", sanitize(agentId),
                    what, attempts);
        } else {
            count("retry_failed");
            LOGGER.warnf("[DYNAMIC] Pending delete of sub-agent '%s': %s, attempt %d; retried later", sanitize(agentId), what, attempts);
        }
    }

    /**
     * Wait after the {@code attempts}-th failed retry: 1, 2, 4 … minutes, at most 6
     * hours.
     */
    static Duration backoff(int attempts) {
        int doublings = Math.max(0, Math.min(attempts - 1, 20));
        Duration delay = BASE_BACKOFF.multipliedBy(1L << doublings);
        return delay.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : delay;
    }

    private enum CurrentVersion {
        GONE, EXISTS, UNREADABLE
    }

    /**
     * The id has a current version again: never delete a live agent's history or
     * records on the strength of an old marker.
     */
    private void abandon(String agentId, String claimId) {
        if (store.complete(agentId, claimId)) {
            count("abandoned");
            LOGGER.warnf("[DYNAMIC] Sub-agent '%s' exists again; its pending cleanup is dropped and nothing more is deleted", sanitize(agentId));
        }
    }

    /**
     * From the primary: a lagging secondary that still holds the deleted
     * configuration would otherwise make every retry drop the marker with the
     * leftovers still there.
     */
    private CurrentVersion currentVersion(String agentId) {
        try {
            return agentStore.hasCurrentVersionOnPrimary(agentId) ? CurrentVersion.EXISTS : CurrentVersion.GONE;
        } catch (Exception unreadable) {
            return CurrentVersion.UNREADABLE;
        }
    }

    private static String describe(boolean historyLeft, boolean recordsLeft) {
        if (historyLeft && recordsLeft) {
            return "its version history and deployment records";
        }
        return historyLeft ? "its version history" : "its deployment records";
    }

    private void count(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC, "outcome", outcome).increment();
        }
    }
}
