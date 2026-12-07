/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.datastore.IResourceStore;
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
 * most {@code max-per-sweep} markers per node and pass; a marker is claimed
 * atomically, so two nodes never retry the same one at once;</li>
 * <li>the marker is deleted only once every leftover it names was removed (the
 * deletes are idempotent, so a success means nothing is left);</li>
 * <li>a failed retry waits 1, 2, 4 … minutes (at most 6 hours) and, after
 * {@code max-attempts} attempts, stops: the marker stays, marked exhausted, and
 * the ERROR log names the agent for an administrator;</li>
 * <li>an agent id that has a current version again (an import that kept the id)
 * is never deleted: its marker is dropped with a warning.</li>
 * </ul>
 * Outcomes are counted on {@link #METRIC}. Markers hold ids only; see
 * {@link PendingSubAgentDelete}.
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
    /** How long a sweep's claim keeps a marker from other sweeps. */
    static final Duration CLAIM_DURATION = Duration.ofMinutes(10);

    private final IPendingSubAgentDeleteStore store;
    private final IAgentStore agentStore;
    private final IDeploymentStore deploymentStore;
    private final MeterRegistry meterRegistry;
    private final int maxPerSweep;
    private final int maxAttempts;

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
        List<PendingSubAgentDelete> claimed = store.claimDue(now, now.plus(CLAIM_DURATION), claimId, maxPerSweep);
        for (PendingSubAgentDelete marker : claimed) {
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
        CurrentVersion current = currentVersion(agentId);
        if (current == CurrentVersion.EXISTS) {
            // The id has a current version again: never delete a live agent's history or
            // records on the strength of an old marker.
            if (store.complete(agentId, claimId)) {
                count("abandoned");
                LOGGER.warnf("[DYNAMIC] Sub-agent '%s' exists again; its pending cleanup is dropped and nothing was deleted", sanitize(agentId));
            }
            return;
        }
        if (current == CurrentVersion.GONE) {
            if (historyLeft) {
                try {
                    agentStore.deleteAllPermanently(agentId);
                    historyLeft = false;
                } catch (Exception e) {
                    LOGGER.debugf("[DYNAMIC] Version history of sub-agent '%s' still not removed: %s", sanitize(agentId), sanitize(e.getMessage()));
                }
            }
            if (recordsLeft) {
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
        if (!store.reschedule(agentId, claimId, historyLeft, recordsLeft, attempts, now.plus(backoff(attempts)), exhausted)) {
            // Recorded again meanwhile: the new marker stands and is retried.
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

    private CurrentVersion currentVersion(String agentId) {
        try {
            return agentStore.getCurrentResourceId(agentId) == null ? CurrentVersion.GONE : CurrentVersion.EXISTS;
        } catch (IResourceStore.ResourceNotFoundException gone) {
            return CurrentVersion.GONE;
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
