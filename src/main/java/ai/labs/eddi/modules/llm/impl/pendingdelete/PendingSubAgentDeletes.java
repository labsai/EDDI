/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.DescriptorRetirement;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.modules.llm.tools.SubAgentLocks;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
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
 * Owns the permanent deletes of dynamic sub-agents from before they start until
 * nothing of the agent is left.
 * <p>
 * A permanent delete removes the agent's current version and then its version
 * history (on MongoDB in two steps, with no transaction between them), and the
 * teardown then deletes its deployment records. Any of these can fail, and the
 * process can die between any two of them. So every teardown that deletes
 * permanently (the automatic one in {@code StandaloneDynamicAgents},
 * {@code teardown_agent(delete=true)} and a discussion's ephemeral cleanup)
 * first writes an <em>intent</em> ({@link #recordIntent}): an unconfirmed
 * {@link PendingSubAgentDelete marker} naming the deployment records it is
 * about to mark undeployed. If that write fails, the delete is not started.
 * Afterwards the teardown clears the intent ({@link #clearIntent}: nothing
 * left), withdraws it ({@link #withdrawIntent}: the agent was kept) or turns it
 * into a plain marker naming what is left ({@link #record}). If it cannot — the
 * process died, the store refused — the intent stays and {@link #sweep}
 * finishes the job:
 * <ul>
 * <li>on every node, every
 * {@code eddi.dynamic-agents.pending-delete.sweep-interval} (default 5m), at
 * most {@code max-per-sweep} markers per node and pass. A marker is claimed
 * atomically for {@link #CLAIM_DURATION}, which is not renewed: a pass stops
 * starting retries once half of it has gone by and leaves the rest of its batch
 * to lapse. Each marker is retried holding the agent's guard
 * ({@link SubAgentLocks}: the cluster lease teardown, retain and unretain
 * take), re-read under it, and left to lapse (outcome {@code deferred}, no
 * attempt counted) when the guard cannot be had — a teardown still working on
 * it, for one. An intent is first due {@link #INTENT_GRACE} after it is
 * written; every teardown that writes one holds the agent's guard until it has
 * settled it;</li>
 * <li>the marker is deleted only once every leftover it names was removed (the
 * deletes are idempotent, so a success means nothing is left);</li>
 * <li>a failed retry waits 1, 2, 4 … minutes (at most 6 hours) and, after
 * {@code max-attempts} attempts, stops: the marker stays, marked exhausted, and
 * the ERROR log names the agent for an administrator;</li>
 * <li>the retry never removes a current version: it reads from the primary
 * whether the id has one, removes the history only while it has none
 * ({@link IAgentStore#deleteHistoryIfNoCurrentVersion}), and reads again before
 * removing the deployment records. A confirmed marker whose id has a current
 * version is left alone and dropped with a warning ({@code abandoned}). Only
 * the history removal is one statement with its check, and only on PostgreSQL:
 * on MongoDB the history removal, and on both databases the removal of the
 * deployment records, follow their check as a separate step;</li>
 * <li>an {@link PendingSubAgentDelete#unconfirmed() unconfirmed} marker — an
 * intent — is resolved from the primary: the configuration gone, and the
 * cleanup above runs; still there, and the delete never removed it — each
 * deployment record the teardown marked undeployed is set deployed again
 * <em>only while it still carries the teardown's write token</em>
 * ({@link IDeploymentStore#setDeployedIfUnchanged}), so a deploy or undeploy
 * decided since (by an operator, by {@code teardown_agent}) stands; each record
 * leaves the marker as soon as it is handled, and the marker is dropped
 * ({@code survived}).</li>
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
    /**
     * When an intent is first due: well past the teardown that wrote it, which
     * normally clears it within seconds.
     */
    static final Duration INTENT_GRACE = CLAIM_DURATION;

    private final IPendingSubAgentDeleteStore store;
    private final IAgentStore agentStore;
    private final IDeploymentStore deploymentStore;
    private final MeterRegistry meterRegistry;
    private final int maxPerSweep;
    private final int maxAttempts;
    /**
     * The cluster lease manager behind each agent's guard; {@code null}: this node
     * only.
     */
    private final IConversationLeaseManager leaseManager;
    /**
     * Flags the descriptor of an agent whose delete the sweep confirms. Field-
     * injected; {@code null} where this bean is constructed directly.
     */
    @Inject
    IDocumentDescriptorStore descriptorStore;
    /** The elapsed-time source for {@link #CLAIM_BUDGET}; replaced in tests. */
    LongSupplier nanoTime = System::nanoTime;

    @Inject
    public PendingSubAgentDeletes(IPendingSubAgentDeleteStore store, IAgentStore agentStore, IDeploymentStore deploymentStore,
            MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.dynamic-agents.pending-delete.max-per-sweep", defaultValue = "50") int maxPerSweep,
            @ConfigProperty(name = "eddi.dynamic-agents.pending-delete.max-attempts", defaultValue = "10") int maxAttempts,
            Instance<IConversationLeaseManager> leaseManager) {
        this(store, agentStore, deploymentStore, meterRegistry, maxPerSweep, maxAttempts,
                leaseManager != null && leaseManager.isResolvable() ? leaseManager.get() : null);
    }

    /**
     * @param leaseManager
     *            the cluster lease manager guarding each agent; {@code null} guards
     *            this node only
     */
    public PendingSubAgentDeletes(IPendingSubAgentDeleteStore store, IAgentStore agentStore, IDeploymentStore deploymentStore,
            MeterRegistry meterRegistry, int maxPerSweep, int maxAttempts, IConversationLeaseManager leaseManager) {
        this.store = store;
        this.agentStore = agentStore;
        this.deploymentStore = deploymentStore;
        this.meterRegistry = meterRegistry;
        this.maxPerSweep = Math.max(1, maxPerSweep);
        this.maxAttempts = maxAttempts;
        this.leaseManager = leaseManager;
    }

    /**
     * A fresh id for one teardown's intent, also the write token of its records.
     */
    public static String newIntentId() {
        return UUID.randomUUID().toString();
    }

    /**
     * Records, before a permanent delete of {@code agentId} starts, that it is
     * about to. Never throws.
     *
     * @param intentId
     *            from {@link #newIntentId}; the write token of the records in
     *            {@code restoreRecords}
     * @param restoreRecords
     *            the deployment records the teardown marks undeployed, as
     *            {@link #deploymentRecord}, to put back if the configuration
     *            survives; empty when the undeploy is wanted for its own sake
     * @param supersede
     *            whether the undeploy is an explicit decision that replaces any
     *            restore records an earlier teardown left on the marker
     * @return whether the intent was written. When it was not, the caller must not
     *         start the delete: nothing would own its outcome
     */
    public boolean recordIntent(String agentId, String intentId, List<String> restoreRecords, boolean supersede) {
        if (agentId == null) {
            return true;
        }
        try {
            store.recordIntent(agentId, intentId, restoreRecords == null ? List.of() : restoreRecords, supersede,
                    Instant.now().plus(INTENT_GRACE));
            return true;
        } catch (RuntimeException e) {
            count("intent_failed");
            LOGGER.warnf("[DYNAMIC] Could not record the pending delete of sub-agent '%s'; it is not deleted this time: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * The teardown that wrote {@code intentId} deleted everything: drops its
     * marker. Never throws; a marker that stays is finished by the sweep, which
     * finds nothing left.
     */
    public void clearIntent(String agentId, String intentId) {
        try {
            store.clearIntent(agentId, intentId);
        } catch (RuntimeException e) {
            LOGGER.debugf("[DYNAMIC] Could not clear the pending delete of sub-agent '%s'; the sweep finishes it: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
        }
    }

    /**
     * The teardown that wrote {@code intentId} kept the agent and put its own
     * records back. Never throws; a marker that stays is resolved by the sweep,
     * whose conditional writes find nothing of this teardown's to put back.
     */
    public void withdrawIntent(String agentId, String intentId) {
        try {
            store.withdrawIntent(agentId, intentId);
        } catch (RuntimeException e) {
            LOGGER.debugf("[DYNAMIC] Could not withdraw the pending delete of sub-agent '%s'; the sweep resolves it: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
        }
    }

    /**
     * An explicit undeploy of {@code agentId}: an earlier teardown's restore
     * records must not put it back. Never throws.
     *
     * @return whether the marker (if any) no longer names restore records
     */
    public boolean clearRestoreRecords(String agentId) {
        try {
            store.clearRestoreRecords(agentId);
            return true;
        } catch (RuntimeException e) {
            LOGGER.warnf("[DYNAMIC] Could not cancel the pending redeploy of sub-agent '%s'; a sweep may set records it undeployed before "
                    + "deployed again: %s", sanitize(agentId), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Records that a permanent delete of {@code agentId} removed its current
     * version but left the named leftovers behind, replacing the teardown's intent.
     * Never throws.
     *
     * @return {@code true} when nothing was left or the marker was written;
     *         {@code false} when it could not be (logged): the intent written
     *         before the delete still hands the agent to the sweep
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
            LOGGER.warnf("[DYNAMIC] Sub-agent '%s' is deleted, but %s could not be removed, and the pending cleanup could not be updated; "
                    + "the marker written before the delete hands it to the background sweep: %s", sanitize(agentId),
                    describe(historyLeft, recordsLeft), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * How a deployment record is named in {@code restoreRecords}: with the write
     * token the teardown stamped on it.
     */
    public static String deploymentRecord(Environment environment, int version, String writeToken) {
        return environment.name() + ":" + version + ":" + writeToken;
    }

    @Scheduled(every = "${eddi.dynamic-agents.pending-delete.sweep-interval:5m}", delayed = "3m", identity = "subagent-pending-delete-sweep",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweep() {
        OrgJobs.run("job:PendingSubAgentDeletes.sweep", () -> sweepBound());
    }

    private void sweepBound() {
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
                retryGuarded(marker.agentId(), claimId, now);
            } catch (RuntimeException e) {
                // The claim lapses and a later sweep tries again.
                LOGGER.warnf("[DYNAMIC] Could not retry the pending delete of sub-agent '%s': %s", sanitize(marker.agentId()),
                        sanitize(e.getMessage()));
            }
        }
        return claimed.size();
    }

    /**
     * Retries one claimed marker holding the agent's guard, so it never runs beside
     * a teardown, retain or unretain of the same agent on any node. The marker is
     * read again under the guard: what a teardown wrote while this pass waited for
     * it is what counts.
     */
    private void retryGuarded(String agentId, String claimId, Instant now) {
        boolean ran = SubAgentLocks.withGuard(leaseManager, agentId, guard -> {
            if (!guard.coordinated()) {
                return false;
            }
            PendingSubAgentDelete marker = store.find(agentId);
            if (marker != null && claimId.equals(marker.claimId())) {
                retry(marker, claimId, now, guard);
            }
            // Otherwise a teardown recorded it again meanwhile (dropping the claim), or
            // finished it: the newer marker stands.
            return true;
        }, () -> false);
        if (!ran) {
            // No attempt counted: the claim lapses and a later sweep tries again.
            count("deferred");
            LOGGER.debugf("[DYNAMIC] Sub-agent '%s' is being changed elsewhere; its pending delete is retried later", sanitize(agentId));
        }
    }

    private void retry(PendingSubAgentDelete marker, String claimId, Instant now, SubAgentLocks.Guard guard) {
        String agentId = marker.agentId();
        boolean historyLeft = marker.historyLeft();
        boolean recordsLeft = marker.recordsLeft();
        // Still unconfirmed until a read finds the current version gone.
        boolean unconfirmed = marker.unconfirmed();
        CurrentVersion current = currentVersion(agentId);
        if (current == CurrentVersion.EXISTS) {
            if (unconfirmed) {
                // The delete never removed it (or never ran): the agent survived.
                restoreSurvivor(marker, claimId, now, guard);
            } else {
                abandon(agentId, claimId);
            }
            return;
        }
        if (current == CurrentVersion.GONE) {
            if (unconfirmed) {
                // The teardown that wrote the intent never learned that its delete
                // removed the configuration, so it did not flag the descriptor.
                retireDescriptor(agentId);
            }
            // Confirmed: from here a current version is a new write of the id, not the
            // survivor of the failed delete, and is left alone like any other.
            unconfirmed = false;
            if (historyLeft) {
                if (!guard.stillHeld()) {
                    return;
                }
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
                if (!guard.stillHeld()) {
                    return;
                }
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
            LOGGER.errorf("[DYNAMIC] Gave up removing what is left of deleted sub-agent '%s' (%s) after %d attempts — remove it by hand; "
                    + "its pending-delete marker (id '%s') stays, marked exhausted", sanitize(agentId), describe(historyLeft, recordsLeft), attempts,
                    sanitize(agentId));
        } else {
            count("retry_failed");
            LOGGER.warnf("[DYNAMIC] Could not yet remove what is left of deleted sub-agent '%s' (%s), attempt %d; retried later",
                    sanitize(agentId), describe(historyLeft, recordsLeft), attempts);
        }
    }

    /** One parsed {@code environment:version:writeToken} restore record. */
    private record RestoreRecord(Environment environment, int version, String writeToken) {

        static RestoreRecord parse(String entry) {
            String[] parts = entry == null ? new String[0] : entry.split(":", 3);
            if (parts.length != 3 || parts[2].isBlank()) {
                return null;
            }
            try {
                return new RestoreRecord(Environment.valueOf(parts[0]), Integer.parseInt(parts[1]), parts[2]);
            } catch (IllegalArgumentException malformed) {
                return null;
            }
        }
    }

    /**
     * The configuration of an unconfirmed marker's agent survived: sets each
     * deployment record the teardown marked undeployed deployed again — only while
     * it still carries the teardown's write token, so a newer decision about it
     * stands — and removes it from the marker as soon as it is handled, then drops
     * the marker. A record whose write fails stays for another try.
     */
    private void restoreSurvivor(PendingSubAgentDelete marker, String claimId, Instant now, SubAgentLocks.Guard guard) {
        String agentId = marker.agentId();
        boolean failed = false;
        int restored = 0;
        int superseded = 0;
        for (String entry : marker.restoreRecords()) {
            if (!guard.stillHeld()) {
                // Lost to another node: the claim lapses and a later sweep goes on.
                return;
            }
            RestoreRecord record = RestoreRecord.parse(entry);
            boolean applied = false;
            if (record == null) {
                LOGGER.warnf("[DYNAMIC] Dropping unreadable deployment record '%s' of sub-agent '%s'", sanitize(entry), sanitize(agentId));
            } else {
                try {
                    applied = deploymentStore != null
                            && deploymentStore.setDeployedIfUnchanged(record.environment().toString(), agentId, record.version(),
                                    record.writeToken());
                } catch (Exception e) {
                    failed = true;
                    LOGGER.debugf("[DYNAMIC] Deployment record %s:%d of sub-agent '%s' not restored yet: %s", record.environment(),
                            record.version(), sanitize(agentId), sanitize(e.getMessage()));
                    continue;
                }
            }
            if (applied) {
                restored++;
            } else if (record != null) {
                superseded++;
            }
            try {
                if (!store.removeRestoreRecord(agentId, claimId, entry)) {
                    // Recorded again meanwhile: the new marker stands.
                    return;
                }
            } catch (RuntimeException e) {
                // Still listed: the next try finds the record no longer carrying the token.
                failed = true;
            }
        }
        if (!failed) {
            if (store.complete(agentId, claimId)) {
                count("survived");
                LOGGER.infof("[DYNAMIC] Sub-agent '%s' survived its delete; %d deployment record(s) put back, %d left as decided since",
                        sanitize(agentId), restored, superseded);
            }
            return;
        }
        int attempts = marker.attempts() + 1;
        boolean exhausted = maxAttempts > 0 && attempts >= maxAttempts;
        if (store.reschedule(agentId, claimId, marker.historyLeft(), marker.recordsLeft(), attempts, now.plus(backoff(attempts)), exhausted, true)) {
            countFailure(exhausted, agentId, attempts, "it survived its delete, but its deployment records could not be put back");
        }
    }

    private void countFailure(boolean exhausted, String agentId, int attempts, String what) {
        if (exhausted) {
            count("exhausted");
            LOGGER.errorf("[DYNAMIC] Gave up on the pending delete of sub-agent '%s' (%s) after %d attempts — check it by hand: if its "
                    + "configuration exists, redeploy it only if it should serve (a teardown may have undeployed it on purpose), otherwise "
                    + "remove what is left; its pending-delete marker (id '%s') stays, marked exhausted",
                    sanitize(agentId), what, attempts, sanitize(agentId));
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

    /** Best effort: the agent is gone either way. */
    private void retireDescriptor(String agentId) {
        ConfigChangeContext.run(ChangeContext.system("pending sub-agent delete sweep", null),
                () -> DescriptorRetirement.retirePermanentlyDeleted(descriptorStore, agentId));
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
