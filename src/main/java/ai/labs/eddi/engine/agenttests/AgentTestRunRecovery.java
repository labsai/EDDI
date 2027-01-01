/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.configs.agenttests.AgentTestSuiteValidator;
import ai.labs.eddi.configs.agenttests.IAgentTestSuiteStore;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Closes runs a stopped node left behind.
 * <p>
 * A run executes on a virtual thread of the node that accepted it, and nothing
 * else ever finishes it: after a restart or a crash its record would read
 * {@code RUNNING} forever, and a CI job polling it would wait forever too. Each
 * orphan is marked {@link AgentTestRun.Status#ABORTED} with the reason, and its
 * test conversations are deleted — best effort, through the purge that refuses
 * anything not belonging to that run.
 * <h3>Which RUNNING run is an orphan</h3> Several replicas can share one
 * database without cluster mode (runs are refused only under NATS), so a
 * {@code RUNNING} record may well be live on another node — or in another EDDI
 * process on the same host, which derives the same node id. A run records its
 * owner ({@code <nodeId>/<bootId>}) and refreshes {@code heartbeatAt} while it
 * executes ({@link AgentTestRunner}). A run is an orphan only when its
 * heartbeat has <em>stopped changing</em>: unchanged across this node's own
 * sweeps for {@link #STALE_AFTER_MS} — or {@link #SAME_NODE_STALE_AFTER_MS}
 * when the owner has this node's id, the likely restart of this very process.
 * The time is measured on this node's monotonic clock between its own
 * observations; the owner's timestamp is only compared for equality, so clock
 * skew between nodes cannot make a live run look stale. A run executing in this
 * JVM is never touched. One of this boot that no longer executes, because its
 * result could not be stored, is an orphan like any other.
 * <p>
 * The abort is a compare-and-swap on {@code heartbeatAt}: it lands only while
 * the record still holds the heartbeat that was seen to stop. A heartbeat that
 * resumes in the meantime wins, and the run's conversations are left alone.
 * Once the abort has landed the owner's next heartbeat fails the same way, and
 * the owner stops the run instead of writing {@code RUNNING} back
 * ({@link AgentTestRunner}). An owner that cannot write its heartbeat for that
 * long — a database outage on its side — therefore loses its run.
 * <p>
 * A run closed before its owner finished it — here, or because the person who
 * started it was erased — says on its record that its conversations still have
 * to be deleted ({@link AgentTestRun#CLEANUP_PENDING}); so does a run whose
 * owner finished it but could not delete one of them. The owner deletes them
 * when it notices; it may also stop before that. So every sweep looks for such
 * runs, and once the owner has had the time to stop ({@link #cleanupDelayMs})
 * deletes what is left. Only when nothing is left does the record stop saying
 * so; a delete that fails is tried again, after pauses that grow up to
 * {@link #MAX_CLEANUP_PAUSE_MS}, for as long as the record is there.
 * <p>
 * The sweep runs at startup (which only observes) and then every minute.
 *
 * @since 6.5.0
 */
@ApplicationScoped
public class AgentTestRunRecovery {

    private static final Logger LOGGER = Logger.getLogger(AgentTestRunRecovery.class);

    /** Runs closed per sweep; anything beyond is closed at the next one. */
    static final int MAX_RUNS_PER_SWEEP = 500;

    static final String ABORT_REASON = "The run ended without a stored result, because its server stopped or could not reach the "
            + "database; its results are incomplete. Start the run again.";

    /**
     * A heartbeat unchanged this long means its owner is gone: six missed beats of
     * {@link AgentTestRunner#HEARTBEAT_INTERVAL_MS}.
     */
    static final long STALE_AFTER_MS = 6 * AgentTestRunner.HEARTBEAT_INTERVAL_MS;

    /**
     * The same for an owner with this node's id — most likely this process before a
     * restart, but possibly a second process on this host, which is why a stopped
     * heartbeat is still required: three missed beats.
     */
    static final long SAME_NODE_STALE_AFTER_MS = 3 * AgentTestRunner.HEARTBEAT_INTERVAL_MS;

    /** The pause after a clean-up that failed, doubled with every further one. */
    static final long FIRST_CLEANUP_PAUSE_MS = TimeUnit.MINUTES.toMillis(1);
    static final long MAX_CLEANUP_PAUSE_MS = TimeUnit.HOURS.toMillis(1);

    /**
     * When this node last failed to clean up after a run, and how long it waits.
     */
    private record CleanupPause(long failedAtNanos, long pauseMs) {
    }

    /** A RUNNING run's heartbeat as this node last saw it, and since when. */
    record Observation(Long heartbeatAt, long sinceNanos) {
    }

    private final IAgentTestRunStore runStore;
    private final IAgentTestSuiteStore suiteStore;
    private final IConversationMemoryStore conversationMemoryStore;
    private final ConversationPurgeService purgeService;
    private final AgentTestRunner runner;
    private final NodeIdentity nodeIdentity;
    private final Map<String, Observation> observations = new ConcurrentHashMap<>();
    /** Since when this node has seen a closed run with conversations left. */
    private final Map<String, Long> awaitingCleanupSince = new ConcurrentHashMap<>();
    private final Map<String, CleanupPause> cleanupPauses = new ConcurrentHashMap<>();
    private volatile Long fullPageLoggedAt;

    @Inject
    public AgentTestRunRecovery(IAgentTestRunStore runStore, IAgentTestSuiteStore suiteStore, IConversationMemoryStore conversationMemoryStore,
            ConversationPurgeService purgeService, AgentTestRunner runner, NodeIdentity nodeIdentity) {
        this.runStore = runStore;
        this.suiteStore = suiteStore;
        this.conversationMemoryStore = conversationMemoryStore;
        this.purgeService = purgeService;
        this.runner = runner;
        this.nodeIdentity = nodeIdentity;
    }

    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:AgentTestRunRecovery.onStart", () -> onStartBound(event));
    }

    private void onStartBound(StartupEvent event) {
        sweep("at startup");
    }

    @Scheduled(every = "1m", delayed = "1m", identity = "agent-test-orphan-sweep", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweepPeriodically() {
        OrgJobs.run("job:AgentTestRunRecovery.sweepPeriodically", () -> sweepPeriodicallyBound());
    }

    private void sweepPeriodicallyBound() {
        sweep("in the periodic sweep");
    }

    private void sweep(String when) {
        try {
            int aborted = abortOrphanedRuns(System.nanoTime());
            if (aborted > 0) {
                LOGGER.warnf("Marked %d agent test run(s) ABORTED %s: they ended without a stored result", aborted, when);
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not close orphaned agent test runs %s: %s", when, e.getMessage());
        }
        try {
            finishCleanups(System.nanoTime());
        } catch (Exception e) {
            LOGGER.warnf("Could not delete the test conversations of closed agent test runs %s: %s", when, e.getMessage());
        }
    }

    /**
     * @param nowNanos
     *            this node's monotonic clock ({@link System#nanoTime})
     * @return how many runs were marked aborted
     */
    int abortOrphanedRuns(long nowNanos) throws Exception {
        List<AgentTestRun> running = runStore.listByStatus(AgentTestRun.Status.RUNNING, MAX_RUNS_PER_SWEEP);
        Set<String> listed = new HashSet<>();
        int aborted = 0;
        for (AgentTestRun run : running) {
            listed.add(run.id());
            if (!isOrphan(run, nowNanos)) {
                continue;
            }
            AgentTestRun closed = run.aborted(ABORT_REASON, System.currentTimeMillis());
            try {
                if (run.heartbeatAt() != null) {
                    runStore.updateIfHeartbeat(closed, run.heartbeatAt());
                } else {
                    // Recorded before heartbeats existed.
                    runStore.updateIfWithoutHeartbeat(closed, run);
                }
                aborted++;
            } catch (IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
                // The heartbeat moved (or the run finished) between the read and this
                // write: the owner is alive after all. Leave the run and its
                // conversations alone.
                LOGGER.infof("Agent test run %s changed while being closed; it is live, not aborted", sanitize(run.id()));
                continue;
            } catch (Exception e) {
                LOGGER.warnf("Could not mark agent test run %s aborted: %s", sanitize(run.id()), e.getMessage());
                continue;
            } finally {
                observations.remove(run.id());
            }
            if (!Boolean.TRUE.equals(run.keepConversations())) {
                deleteConversationsOf(run);
            }
        }
        observations.keySet().retainAll(listed);
        return aborted;
    }

    /** See the class comment. Records what it saw for the next sweep. */
    boolean isOrphan(AgentTestRun run, long nowNanos) {
        if (runner != null && runner.isActive(run.id())) {
            return false;
        }
        String owner = run.ownerNode();
        Observation seen = observations.get(run.id());
        if (seen == null || !Objects.equals(seen.heartbeatAt(), run.heartbeatAt())) {
            observations.put(run.id(), new Observation(run.heartbeatAt(), nowNanos));
            return false;
        }
        boolean sameNode = owner != null && nodeIdentity != null && owner.startsWith(nodeIdentity.nodeId() + "/");
        long window = sameNode ? SAME_NODE_STALE_AFTER_MS : STALE_AFTER_MS;
        return nowNanos - seen.sinceNanos() > TimeUnit.MILLISECONDS.toNanos(window);
    }

    /**
     * Deletes the conversations left by runs that have ended. See the class
     * comment.
     *
     * @param nowNanos
     *            this node's monotonic clock ({@link System#nanoTime})
     * @return how many runs have no conversation left
     */
    int finishCleanups(long nowNanos) throws Exception {
        // Runs whose clean-up fails stay listed; they must not take the place of
        // others.
        int limit = MAX_RUNS_PER_SWEEP + cleanupPauses.size();
        List<AgentTestRun> awaiting = runStore.listAwaitingCleanup(limit);
        if (awaiting.size() >= limit
                && (fullPageLoggedAt == null || nowNanos - fullPageLoggedAt >= TimeUnit.MILLISECONDS.toNanos(MAX_CLEANUP_PAUSE_MS))) {
            fullPageLoggedAt = nowNanos;
            LOGGER.warnf("%d or more closed agent test runs still have test conversations to delete. The oldest ones follow when newer ones "
                    + "are done. If this message comes again, look for the reason in the messages about single runs.", awaiting.size());
        }
        Set<String> listed = new HashSet<>();
        int finished = 0;
        for (AgentTestRun run : awaiting) {
            if (runner != null && runner.isActive(run.id())) {
                // Still stopping on this node; the time counts from when it has.
                continue;
            }
            listed.add(run.id());
            Long since = awaitingCleanupSince.putIfAbsent(run.id(), nowNanos);
            CleanupPause pause = cleanupPauses.get(run.id());
            if (since == null || pause != null && nowNanos - pause.failedAtNanos() < TimeUnit.MILLISECONDS.toNanos(pause.pauseMs())) {
                continue;
            }
            try {
                if (nowNanos - since <= TimeUnit.MILLISECONDS.toNanos(cleanupDelayMs(suiteOf(run)))) {
                    continue;
                }
                if (!deleteConversationsOf(run)) {
                    pauseCleanup(run.id(), nowNanos);
                    continue;
                }
                AgentTestRun done = run.withoutPendingCleanup();
                if (run.heartbeatAt() != null) {
                    // Ended by its owner; the heartbeat counts the changes since then.
                    runStore.updateIfHeartbeat(done.withHeartbeat(run.heartbeatAt() + 1), run.heartbeatAt());
                } else {
                    runStore.updateIfWithoutHeartbeat(done, run);
                }
                listed.remove(run.id());
                finished++;
            } catch (IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
                // Another node was faster, or a name on the run was replaced: the next
                // sweep reads it again.
                LOGGER.debugf("Agent test run %s changed while its conversations were deleted", sanitize(run.id()));
            } catch (Exception e) {
                pauseCleanup(run.id(), nowNanos);
                LOGGER.warnf("Could not record that the test conversations of run %s are deleted; trying again later: %s", sanitize(run.id()),
                        e.getMessage());
            }
        }
        awaitingCleanupSince.keySet().retainAll(listed);
        cleanupPauses.keySet().retainAll(listed);
        return finished;
    }

    private void pauseCleanup(String runId, long nowNanos) {
        cleanupPauses.compute(runId, (id, last) -> new CleanupPause(nowNanos,
                last == null ? FIRST_CLEANUP_PAUSE_MS : Math.min(2 * last.pauseMs(), MAX_CLEANUP_PAUSE_MS)));
    }

    /**
     * How long the owner of a closed run may still write a conversation: until it
     * notices, and then until the last turn it gave up on has ended. A suite that
     * is not known may have allowed the longest turn there is.
     */
    static long cleanupDelayMs(AgentTestSuite suite) {
        long turnTimeoutSeconds = suite == null
                ? AgentTestSuiteValidator.MAX_TURN_TIMEOUT_SECONDS
                : suite.effectiveDefaults().turnTimeoutSeconds();
        return STALE_AFTER_MS + TimeUnit.SECONDS.toMillis(turnTimeoutSeconds + AgentTestRunner.ABANDONED_TURN_GRACE_SECONDS
                + AgentTestRunner.STORED_STEP_WAIT_SECONDS);
    }

    /** The suite version the run used, or null when it is gone or unreadable. */
    private AgentTestSuite suiteOf(AgentTestRun run) {
        try {
            return suiteStore.read(run.suiteId(), run.suiteVersion());
        } catch (Exception e) {
            LOGGER.debugf("Could not read suite %s of run %s: %s", sanitize(run.suiteId()), sanitize(run.id()), e.getMessage());
            return null;
        }
    }

    /**
     * The run's conversations are found by what their user ids start with, so
     * nothing else has to be left of the run: its suite may be gone.
     *
     * @return whether none is left
     */
    private boolean deleteConversationsOf(AgentTestRun run) {
        List<String> conversationIds;
        try {
            conversationIds = conversationMemoryStore.getConversationIdsByUserIdPrefix(AgentTestConversations.userIdPrefixOf(run.id()));
        } catch (Exception e) {
            LOGGER.warnf("Could not find the test conversations of run %s; they are deleted later: %s", sanitize(run.id()), e.getMessage());
            return false;
        }
        boolean allDeleted = true;
        for (String conversationId : conversationIds) {
            try {
                purgeService.purgeAgentTestConversation(conversationId, run.id());
            } catch (Exception e) {
                allDeleted = false;
                LOGGER.warnf("Could not delete test conversation %s of run %s: %s", sanitize(conversationId), sanitize(run.id()), e.getMessage());
            }
        }
        return allDeleted;
    }
}
