/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import java.util.Objects;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Approval;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.CallApproval;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.TestCase;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Turn;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.ApprovalRecord;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.AttemptResult;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.CaseResult;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.ExpectationFailure;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.GatedCall;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.ToolCallDetail;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.TurnResult;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.hitl.HitlToolCallPreview;
import ai.labs.eddi.engine.internal.HitlTimeoutHandler;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.security.TurnOrigin;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.function.UnaryOperator;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Executes an {@link AgentTestSuite} against an agent version that is deployed
 * to the {@code test} environment, and records an {@link AgentTestRun}.
 * <p>
 * A server-side service, not a lifecycle task: it drives
 * {@link IConversationService} directly, one conversation per case repetition,
 * as user {@link AgentTestConversations#userIdFor}. The caller —
 * {@code AgentTestService} — has already checked the starter's rights, deployed
 * the version and created the {@code RUNNING} record.
 * <p>
 * Bounded on every axis that can grow: case repetitions run in parallel on
 * virtual threads, at most {@code eddi.agent-tests.max-parallel-cases} at a
 * time; each turn waits at most its timeout; the summed {@code audit:cost} is
 * checked against {@code maxCostPerRun} before every turn; and the runs kept
 * per agent are pruned to {@code eddi.agent-tests.max-runs-per-agent}.
 * <h3>Cancellation and liveness</h3> A run in progress on this node can be
 * cancelled ({@link #cancel}): cooperatively, between turns — a turn already
 * waiting for the engine is abandoned, its conversation ended — and the run
 * ends {@link AgentTestRun.Status#CANCELLED} with the cases that finished.
 * While it runs, its record's {@code heartbeatAt} is refreshed every
 * {@link #HEARTBEAT_INTERVAL_MS}, so another node sharing the database can tell
 * a live run from one whose node died ({@link AgentTestRunRecovery}).
 *
 * @since 6.5.0
 */
@ApplicationScoped
public class AgentTestRunner {

    private static final Logger LOGGER = Logger.getLogger(AgentTestRunner.class);

    /** Task id of the per-run audit ledger entry. */
    public static final String AUDIT_TASK_ID = "ai.labs.agenttest";
    static final String AUDIT_TASK_TYPE = "agent_test_run";
    /**
     * Audit action of the entry that records a charge landing after the run ended.
     */
    static final String AUDIT_LATE_CHARGE_ACTION = "AGENT_TEST_LATE_CHARGE";
    static final int LATE_CHARGE_CAS_ATTEMPTS = 5;
    static final int MAX_OUTPUT_CHARS = 2_000;
    static final int STORED_STEP_WAIT_SECONDS = 5;
    /** How long after its timeout an abandoned turn is still waited for. */
    static final long ABANDONED_TURN_GRACE_SECONDS = 60;
    /** How often a running run's record is touched as a sign of life. */
    static final long HEARTBEAT_INTERVAL_MS = 30_000;
    /** Attempts to write a run's record that somebody else keeps writing to. */
    private static final int RECORD_WRITE_ATTEMPTS = 5;

    /** How often a waiting turn looks whether its run was cancelled. */
    static final long CANCEL_POLL_MS = 500;

    /** Characters of one tool call's arguments a run record keeps. */
    static final int MAX_RECORDED_ARGUMENT_CHARS = 1_000;
    /** Tool calls per turn whose arguments a run record keeps. */
    static final int MAX_RECORDED_CALLS_PER_TURN = 20;
    /**
     * UTF-8 bytes of free text (inputs, outputs, tool-call arguments, captures,
     * expectation values) one run record keeps in total; past it, such text is
     * replaced by a short marker. Half the 16 MB a MongoDB document may hold, so
     * the record's structure and fixed fields have ample room.
     */
    static final long MAX_RECORD_BYTES_PER_RUN = 8_000_000L;
    /**
     * Pauses one turn may be resumed from: the engine's ceiling for
     * {@code maxPausesPerTurn} (its default is 3).
     */
    static final int MAX_APPROVAL_ROUNDS_PER_TURN = 10;
    /** How often a waiting turn re-reads the store (pause, timeout). */
    static final long STORE_POLL_MS = 50;

    private final IConversationService conversationService;
    private final IAgentTestRunStore runStore;
    private final ConversationPurgeService purgeService;
    private final AuditLedgerService auditLedgerService;
    private final MeterRegistry meterRegistry;
    /**
     * What the timeout scheduler calls when a HITL timeout fires; a suite's
     * {@code TIMEOUT} decision calls it directly. Null in tests that need none.
     */
    private final HitlTimeoutHandler hitlTimeoutHandler;
    /**
     * Turns a case's {@code secretContext} into the values to send, in memory, per
     * start, turn and resume. Null in tests that need none.
     */
    private final AgentTestSecrets secrets;
    private final int maxParallelCases;
    private final int maxRunsPerAgent;
    private final long heartbeatIntervalMs;
    /** The runs executing on this node, by id. */
    private final Map<String, Heartbeat> activeRuns = new ConcurrentHashMap<>();
    /** {@link #MAX_RECORD_BYTES_PER_RUN}; lowered by tests. */
    long recordByteBudget = MAX_RECORD_BYTES_PER_RUN;

    @Inject
    public AgentTestRunner(IConversationService conversationService, IAgentTestRunStore runStore, ConversationPurgeService purgeService,
            AuditLedgerService auditLedgerService, MeterRegistry meterRegistry, HitlTimeoutHandler hitlTimeoutHandler,
            AgentTestSecrets secrets,
            @ConfigProperty(name = "eddi.agent-tests.max-parallel-cases", defaultValue = "4") int maxParallelCases,
            @ConfigProperty(name = "eddi.agent-tests.max-runs-per-agent", defaultValue = "50") int maxRunsPerAgent) {
        this(conversationService, runStore, purgeService, auditLedgerService, meterRegistry, hitlTimeoutHandler, secrets, maxParallelCases,
                maxRunsPerAgent, HEARTBEAT_INTERVAL_MS);
    }

    AgentTestRunner(IConversationService conversationService, IAgentTestRunStore runStore, ConversationPurgeService purgeService,
            AuditLedgerService auditLedgerService, MeterRegistry meterRegistry, HitlTimeoutHandler hitlTimeoutHandler, int maxParallelCases,
            int maxRunsPerAgent, long heartbeatIntervalMs) {
        this(conversationService, runStore, purgeService, auditLedgerService, meterRegistry, hitlTimeoutHandler, null, maxParallelCases,
                maxRunsPerAgent, heartbeatIntervalMs);
    }

    AgentTestRunner(IConversationService conversationService, IAgentTestRunStore runStore, ConversationPurgeService purgeService,
            AuditLedgerService auditLedgerService, MeterRegistry meterRegistry, int maxParallelCases, int maxRunsPerAgent) {
        this(conversationService, runStore, purgeService, auditLedgerService, meterRegistry, null, null, maxParallelCases, maxRunsPerAgent,
                HEARTBEAT_INTERVAL_MS);
    }

    AgentTestRunner(IConversationService conversationService, IAgentTestRunStore runStore, ConversationPurgeService purgeService,
            AuditLedgerService auditLedgerService, MeterRegistry meterRegistry, int maxParallelCases, int maxRunsPerAgent,
            long heartbeatIntervalMs) {
        this(conversationService, runStore, purgeService, auditLedgerService, meterRegistry, null, null, maxParallelCases, maxRunsPerAgent,
                heartbeatIntervalMs);
    }

    AgentTestRunner(IConversationService conversationService, IAgentTestRunStore runStore, ConversationPurgeService purgeService,
            AuditLedgerService auditLedgerService, MeterRegistry meterRegistry, HitlTimeoutHandler hitlTimeoutHandler, AgentTestSecrets secrets,
            int maxParallelCases, int maxRunsPerAgent, long heartbeatIntervalMs) {
        this.conversationService = conversationService;
        this.runStore = runStore;
        this.purgeService = purgeService;
        this.auditLedgerService = auditLedgerService;
        this.meterRegistry = meterRegistry;
        this.hitlTimeoutHandler = hitlTimeoutHandler;
        this.secrets = secrets;
        this.maxParallelCases = Math.max(1, maxParallelCases);
        this.maxRunsPerAgent = Math.max(1, maxRunsPerAgent);
        this.heartbeatIntervalMs = Math.max(1, heartbeatIntervalMs);
    }

    /** Everything one run shares across its parallel attempts. */
    record RunContext(AgentTestRun run, AgentTestSuite suite, AgentTestSuite.Defaults defaults, double maxCost, DoubleAdder cost,
            AtomicBoolean costCeilingReached, Set<String> models, AtomicReference<String> cancelledBy, AtomicBoolean ownershipLost,
            LateChargeLedger lateCharges, AtomicLong recordBytesLeft, RunAuthority authority, AtomicBoolean cleanupFailed) {

        RunContext(AgentTestRun run, AgentTestSuite suite, AgentTestSuite.Defaults defaults, double maxCost, DoubleAdder cost,
                AtomicBoolean costCeilingReached, Set<String> models, AtomicReference<String> cancelledBy, AtomicBoolean ownershipLost) {
            this(run, suite, defaults, maxCost, cost, costCeilingReached, models, cancelledBy, ownershipLost, new LateChargeLedger(),
                    new AtomicLong(MAX_RECORD_BYTES_PER_RUN), RunAuthority.none(run != null ? run.startedBy() : null),
                    new AtomicBoolean());
        }

        boolean overBudget() {
            if (cost.sum() >= maxCost) {
                costCeilingReached.set(true);
                return true;
            }
            return false;
        }

        /** Stop: cancelled here, or closed by another node (see {@link Heartbeat}). */
        boolean cancelled() {
            return cancelledBy.get() != null || ownershipLost.get();
        }
    }

    /** Spend and models a late charge adds to a stored run record. */
    record LateAdjustment(double costUsd, List<String> models) {
    }

    /**
     * Keeps the books between the run's live totals and the terminal record. The
     * cost the terminal record was built from is {@linkplain #accounted noted} when
     * it is built; once that record is stored ({@link #markStored}) every further
     * difference is handed out exactly once as a {@link LateAdjustment} — the
     * charge of an abandoned turn that completes after the run returned. Before the
     * record is stored nothing is handed out: the run's final write has not
     * happened, and {@link #markStored} collects what arrived meanwhile.
     */
    static final class LateChargeLedger {
        private boolean stored;
        private double accountedCost;
        private Set<String> accountedModels = Set.of();

        synchronized void accounted(double cost, List<String> models) {
            accountedCost = cost;
            accountedModels = new LinkedHashSet<>(models);
        }

        synchronized LateAdjustment markStored(DoubleAdder cost, Set<String> models) {
            stored = true;
            return take(cost, models);
        }

        synchronized LateAdjustment takeIfStored(DoubleAdder cost, Set<String> models) {
            return stored ? take(cost, models) : null;
        }

        /** The adjustment could not be written: hand it out again next time. */
        synchronized void giveBack(LateAdjustment adjustment) {
            accountedCost -= adjustment.costUsd();
            accountedModels.removeAll(adjustment.models());
        }

        private LateAdjustment take(DoubleAdder cost, Set<String> models) {
            double sum = cost.sum();
            List<String> added;
            synchronized (models) {
                added = models.stream().filter(m -> !accountedModels.contains(m)).toList();
            }
            double delta = sum - accountedCost;
            if (delta <= 0.0 && added.isEmpty()) {
                return null;
            }
            accountedCost = sum;
            var union = new LinkedHashSet<>(accountedModels);
            union.addAll(added);
            accountedModels = union;
            return new LateAdjustment(Math.max(delta, 0.0), added);
        }
    }

    /**
     * Asks a run executing on this node to stop. Cooperative: no new turn starts, a
     * turn waiting for the engine is abandoned, every conversation is ended and
     * (unless kept) deleted, and the run is stored {@code CANCELLED}. Who cancelled
     * it is on the record before this returns.
     *
     * @return false when the run is not executing on this node
     */
    public boolean cancel(String runId, String cancelledBy) {
        Heartbeat run = runId != null ? activeRuns.get(runId) : null;
        if (run == null) {
            return false;
        }
        run.cancel(cancelledBy != null ? cancelledBy : "anonymous");
        return true;
    }

    /** Whether the run is executing on this node right now. */
    public boolean isActive(String runId) {
        return runId != null && activeRuns.containsKey(runId);
    }

    /**
     * Runs the suite to completion on the calling thread (its attempts on their own
     * virtual threads), stores the final record, writes the audit entry and prunes
     * old runs. Never throws: a failure becomes an {@code ERROR} run.
     */
    public AgentTestRun run(AgentTestRun started, AgentTestSuite suite) {
        return run(started, suite, RunAuthority.none(started.startedBy()));
    }

    /**
     * As {@link #run(AgentTestRun, AgentTestSuite)}, deciding HITL pauses with the
     * rights the run's starter had when the run was started.
     */
    public AgentTestRun run(AgentTestRun started, AgentTestSuite suite, RunAuthority authority) {
        long startNanos = System.nanoTime();
        var ctx = new RunContext(started, suite, suite.effectiveDefaults(), suite.effectiveMaxCostPerRun(), new DoubleAdder(),
                new AtomicBoolean(), Collections.synchronizedSet(new LinkedHashSet<>()), new AtomicReference<>(), new AtomicBoolean(),
                new LateChargeLedger(), new AtomicLong(recordByteBudget),
                authority != null ? authority : RunAuthority.none(started.startedBy()), new AtomicBoolean());
        var heartbeat = new Heartbeat(ctx);
        if (started.id() != null) {
            activeRuns.put(started.id(), heartbeat);
        }
        AgentTestRun finished;
        try {
            heartbeat.start();
            List<CaseResult> cases = runCases(ctx);
            int passed = (int) cases.stream().filter(CaseResult::passed).count();
            boolean allPassed = passed == cases.size() && !ctx.costCeilingReached().get();
            if (ctx.cancelledBy().get() != null) {
                finished = finish(ctx, startNanos, AgentTestRun.Status.CANCELLED, cases, passed,
                        AgentTestRun.cancelledText(ctx.cancelledBy().get()));
            } else {
                finished = finish(ctx, startNanos, allPassed ? AgentTestRun.Status.PASSED : AgentTestRun.Status.FAILED, cases, passed, null);
            }
        } catch (Exception e) {
            LOGGER.errorf(e, "Agent test run %s failed", sanitize(started.id()));
            finished = finish(ctx, startNanos, AgentTestRun.Status.ERROR, List.of(), 0,
                    "The run could not be completed: " + e.getClass().getSimpleName());
        }
        // Stopped before the final write: a heartbeat landing after it would put the
        // RUNNING record back. The run stays in activeRuns until the record is
        // terminal, so this node's own sweep never mistakes it for an orphan.
        heartbeat.stop();
        boolean stored = false;
        try {
            finished = heartbeat.withStoredCancellation(finished);
            AgentTestRun written = ctx.ownershipLost().get() ? null : heartbeat.storeFinal(finished);
            if (written == null) {
                // Another node closed the run (its heartbeat looked stopped) and deleted
                // its conversations: these results are not evidence of anything, and the
                // record already says so.
                LOGGER.warnf("Agent test run %s was closed by another node while it ran; its result is not stored", sanitize(started.id()));
                return finished;
            }
            finished = written;
            stored = true;
        } catch (Exception e) {
            LOGGER.errorf(e, "Could not store the result of agent test run %s", sanitize(started.id()));
            // Never leave a polling client waiting on RUNNING: store a terminal record
            // without the per-case detail (an oversized document is the likely cause).
            finished = finish(ctx, startNanos, AgentTestRun.Status.ERROR, List.of(), 0,
                    "The run finished but its result could not be stored: " + e.getClass().getSimpleName());
            try {
                stored = heartbeat.storeFinal(finished) != null;
            } catch (Exception fallback) {
                LOGGER.errorf(fallback, "Could not store the fallback result of agent test run %s", sanitize(started.id()));
            }
        } finally {
            if (started.id() != null) {
                activeRuns.remove(started.id());
            }
        }
        audit(finished);
        if (stored) {
            // From here on a late charge adjusts the stored record; any that arrived
            // since the record was built is collected now.
            settleLateCharges(ctx, true);
            if (ctx.cleanupFailed().get() && finished.conversationCleanup() == null) {
                // Failed after the record was built.
                markCleanupPending(finished.id());
            }
        }
        try {
            runStore.pruneOlderRuns(finished.agentId(), maxRunsPerAgent);
        } catch (Exception e) {
            LOGGER.warnf("Could not prune old test runs of agent %s: %s", sanitize(finished.agentId()), e.getMessage());
        }
        meterRegistry.counter("eddi.agent_tests.runs", "status", finished.status().name()).increment();
        meterRegistry.timer("eddi.agent_tests.run.duration").record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        return finished;
    }

    private AgentTestRun finish(RunContext ctx, long startNanos, AgentTestRun.Status status, List<CaseResult> cases, int passed, String error) {
        AgentTestRun s = ctx.run();
        long now = System.currentTimeMillis();
        double cost = ctx.cost().sum();
        List<String> models = List.copyOf(ctx.models());
        ctx.lateCharges().accounted(cost, models);
        var finished = new AgentTestRun(s.id(), s.suiteId(), s.suiteVersion(), s.suiteName(), s.agentId(), s.agentVersion(), status, s.startedBy(),
                s.startedAt(), now, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos), round(cost), ctx.maxCost(),
                ctx.costCeilingReached().get(), models, cases.size(), passed, cases.size() - passed, cases,
                s.keepConversations(), error, s.ownerNode(), now);
        return ctx.cleanupFailed().get() ? finished.withPendingCleanup() : finished;
    }

    /**
     * Refreshes the RUNNING record's {@code heartbeatAt} until stopped, and makes
     * every other write of this run. Each is a compare-and-swap on the heartbeat
     * last stored or read. When the record holds another one it is read again:
     * <ul>
     * <li>Still {@code RUNNING} on this node: a name on it was replaced. The run
     * goes on from the record as it is now, so its next write keeps the
     * replacement.</li>
     * <li>Anything else: another node has closed the run as an orphan, and the run
     * stops ({@link RunContext#ownershipLost}) instead of writing {@code RUNNING}
     * back over the {@code ABORTED} that pollers already saw.</li>
     * </ul>
     * Writes and {@link #stop} exclude each other, so once {@code stop} returns no
     * heartbeat write is in flight or still to come.
     */
    private final class Heartbeat {
        private final RunContext ctx;
        private final AgentTestRun started;
        private final Object lock = new Object();
        /** The record as this node last wrote or read it. */
        private AgentTestRun record;
        private boolean stopped;
        /** The heartbeat the record holds; -1 when it holds none. */
        private long stored;
        private Thread thread;

        Heartbeat(RunContext ctx) {
            this.ctx = ctx;
            this.started = ctx.run();
            this.record = started;
            this.stored = started.heartbeatAt() != null ? started.heartbeatAt() : -1;
        }

        void start() {
            if (started.id() == null) {
                return;
            }
            thread = Thread.ofVirtual().name("agent-test-heartbeat-" + started.id()).start(OrgPropagation.wrap(() -> {
                while (true) {
                    try {
                        Thread.sleep(heartbeatIntervalMs);
                    } catch (InterruptedException e) {
                        return;
                    }
                    synchronized (lock) {
                        if (stopped) {
                            return;
                        }
                        if (!beat()) {
                            stopped = true;
                            return;
                        }
                    }
                }
            }));
        }

        /** @return false when the run was closed elsewhere */
        private boolean beat() {
            try {
                if (!write(current -> current)) {
                    LOGGER.warnf("Agent test run %s was closed by another node (its heartbeat looked stopped); stopping it",
                            sanitize(started.id()));
                    ctx.ownershipLost().set(true);
                    return false;
                }
            } catch (Exception e) {
                LOGGER.warnf("Could not refresh the heartbeat of agent test run %s: %s", sanitize(started.id()), e.getMessage());
            }
            return true;
        }

        /**
         * Stores {@code change} of the record with a fresh heartbeat.
         *
         * @return false when the run was closed elsewhere
         */
        private boolean write(UnaryOperator<AgentTestRun> change) throws IResourceStore.ResourceStoreException {
            for (int attempt = 0; attempt < RECORD_WRITE_ATTEMPTS; attempt++) {
                // Strictly increasing, so two writes in one millisecond still differ.
                long next = Math.max(System.currentTimeMillis(), stored + 1);
                AgentTestRun changed = change.apply(record).withHeartbeat(next);
                if (stored < 0) {
                    runStore.update(changed); // a record without a heartbeat: nothing to compare
                } else {
                    try {
                        runStore.updateIfHeartbeat(changed, stored);
                    } catch (IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
                        if (!readAgain()) {
                            return false;
                        }
                        continue;
                    }
                }
                record = changed;
                stored = next;
                return true;
            }
            throw new IResourceStore.ResourceStoreException("the record kept changing");
        }

        /** @return false when the record is not this run any more */
        private boolean readAgain() throws IResourceStore.ResourceStoreException {
            AgentTestRun held;
            try {
                held = runStore.read(started.id());
            } catch (IResourceStore.ResourceNotFoundException e) {
                return false;
            }
            if (held == null || held.status() != AgentTestRun.Status.RUNNING || held.heartbeatAt() == null
                    || !Objects.equals(held.ownerNode(), started.ownerNode())) {
                return false;
            }
            record = held;
            stored = held.heartbeatAt();
            return true;
        }

        /**
         * Records who cancels the run, then stops it. In that order: from the first
         * moment the name is held, an erasure of that person finds it on the record.
         * When it cannot be recorded, the run stops all the same and names nobody.
         */
        void cancel(String who) {
            synchronized (lock) {
                if (!stopped && stored >= 0 && ctx.cancelledBy().get() == null) {
                    try {
                        if (!write(current -> current.withCancellation(AgentTestRun.cancelledText(who), who))) {
                            ctx.ownershipLost().set(true);
                        }
                    } catch (Exception e) {
                        LOGGER.warnf("Could not record who cancelled agent test run %s; it is stopped without the name: %s",
                                sanitize(started.id()), e.getMessage());
                    }
                }
                ctx.cancelledBy().compareAndSet(null, who);
            }
        }

        /** The final record, naming who cancelled the run as the record does. */
        AgentTestRun withStoredCancellation(AgentTestRun finished) {
            synchronized (lock) {
                if (stored < 0) {
                    return finished;
                }
                String error = finished.error();
                if (finished.status() == AgentTestRun.Status.CANCELLED) {
                    error = record.error() != null ? record.error() : AgentTestRun.CANCELLED_TEXT;
                }
                return finished.withCancellation(error, record.cancelledBy());
            }
        }

        /**
         * The terminal write.
         *
         * @return what was stored, or null when the run was closed elsewhere
         */
        AgentTestRun storeFinal(AgentTestRun finished) throws IResourceStore.ResourceStoreException {
            synchronized (lock) {
                return write(current -> withStoredCancellation(finished)) ? record : null;
            }
        }

        /** Stops it. */
        void stop() {
            synchronized (lock) {
                stopped = true;
            }
            if (thread != null) {
                thread.interrupt();
            }
        }
    }

    private List<CaseResult> runCases(RunContext ctx) throws InterruptedException {
        List<TestCase> cases = ctx.suite().cases() != null ? ctx.suite().cases() : List.of();
        var limiter = new Semaphore(maxParallelCases);
        // One future per (case, repetition), submitted up front; the semaphore keeps at
        // most maxParallelCases of them talking to the engine at once.
        List<List<Future<AttemptResult>>> futures = new ArrayList<>();
        // The origin taint of the run (email plan v3 §5.3: a run a mail-started turn
        // started), bound again on every attempt's thread, so the test conversations
        // start tainted.
        String origin = TurnOrigin.current();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int c = 0; c < cases.size(); c++) {
                TestCase testCase = cases.get(c);
                int repetitions = testCase.repetitions() != null ? testCase.repetitions() : ctx.defaults().repetitions();
                var perCase = new ArrayList<Future<AttemptResult>>();
                for (int r = 1; r <= repetitions; r++) {
                    final int caseIndex = c;
                    final int repetition = r;
                    perCase.add(executor.submit(OrgPropagation.wrap(() -> {
                        limiter.acquire();
                        try {
                            return TurnOrigin.callWith(origin, () -> runAttempt(ctx, caseIndex, testCase, repetition));
                        } finally {
                            limiter.release();
                        }
                    })));
                }
                futures.add(perCase);
            }

            var results = new ArrayList<CaseResult>();
            for (int c = 0; c < cases.size(); c++) {
                TestCase testCase = cases.get(c);
                var attempts = new ArrayList<AttemptResult>();
                for (int r = 0; r < futures.get(c).size(); r++) {
                    attempts.add(awaitAttempt(futures.get(c).get(r), r + 1));
                }
                double passRate = testCase.passRate() != null ? testCase.passRate() : ctx.defaults().passRate();
                results.add(caseResult(caseName(testCase, c), attempts, passRate));
            }
            return results;
        }
    }

    private static AttemptResult awaitAttempt(Future<AttemptResult> future, int repetition) throws InterruptedException {
        try {
            return future.get();
        } catch (ExecutionException e) {
            // runAttempt catches everything it can; this is a bug or an Error.
            LOGGER.error("Agent test attempt failed unexpectedly", e.getCause());
            return new AttemptResult(repetition, null, false, 0.0, 0, null, List.of(), List.of(),
                    "Attempt failed unexpectedly: " + e.getCause().getClass().getSimpleName());
        }
    }

    static CaseResult caseResult(String name, List<AttemptResult> attempts, double passRate) {
        int passed = (int) attempts.stream().filter(AttemptResult::passed).count();
        int repetitions = attempts.size();
        // Compare counts, not a ratio: 0.8 × 5 is 4.000000000000001 in floating point,
        // which a ratio comparison would make unreachable with 4 of 5.
        int required = (int) Math.ceil(passRate * repetitions - 1e-9);
        boolean casePassed = repetitions > 0 && passed >= required;
        return new CaseResult(name, repetitions, passRate, passed, casePassed, attempts);
    }

    private static String caseName(TestCase testCase, int index) {
        return testCase.name() != null && !testCase.name().isBlank() ? testCase.name() : "case " + (index + 1);
    }

    /**
     * One conversation: start it, play every turn, judge each, end it, and delete
     * it unless the run keeps its conversations. Never throws.
     */
    AttemptResult runAttempt(RunContext ctx, int caseIndex, TestCase testCase, int repetition) {
        long startNanos = System.nanoTime();
        var turnResults = new ArrayList<TurnResult>();
        double attemptCost = 0.0;
        String conversationId = null;
        String finalState = null;
        String error = null;
        AgentTestRun run = ctx.run();
        String userId = AgentTestConversations.userIdFor(run.id(), caseIndex, repetition);
        // Armed before the conversation exists: the start turn can already call tools.
        var mocks = new ToolMockRegistry.Session(ctx.suite());
        ToolMockRegistry.register(userId, mocks);
        // Turns given up on (timed out, or the run was cancelled) that may still be
        // running in the engine.
        List<CompletableFuture<?>> abandoned = new ArrayList<>();
        // Every plaintext this attempt resolved from the vault: scrubbed from all
        // it records (see RunRecordSanitizer).
        Set<String> resolvedSecrets = ConcurrentHashMap.newKeySet();

        try {
            if (ctx.cancelled()) {
                return new AttemptResult(repetition, null, false, 0.0, 0, null, List.of(), List.of(), "Not run: the run was cancelled.");
            }
            if (ctx.overBudget()) {
                return new AttemptResult(repetition, null, false, 0.0, 0, null, List.of(), List.of(),
                        "Not run: the run's cost ceiling of $" + ctx.maxCost() + " was reached.");
            }

            Map<String, String> startSecrets;
            try {
                startSecrets = secretsOf(run.agentId(), testCase, resolvedSecrets);
            } catch (AgentTestSecrets.UnavailableSecretException e) {
                return new AttemptResult(repetition, null, false, 0.0, 0, null, List.of(), List.of(), "Not run: " + e.getMessage());
            }
            var start = conversationService.startConversation(Environment.test, run.agentId(), userId,
                    toContext(testCase.context(), null, startSecrets));
            conversationId = start.conversationId();

            // The start turn (CONVERSATION_START) is paid for like any other.
            ConversationMemorySnapshot afterStart = conversationService.getConversationMemorySnapshot(conversationId);
            TurnObservation startObservation = TurnObservation.fromSnapshot(afterStart, 0);
            attemptCost += charge(ctx, startObservation);
            finalState = startObservation.conversationState();

            List<Turn> turns = testCase.turns();
            // Values the turns capture from their tool results, for the turns after.
            Map<String, Object> captured = new LinkedHashMap<>();
            for (int t = 0; t < turns.size(); t++) {
                Turn turn = turns.get(t);
                if (ctx.cancelled()) {
                    error = "Stopped before turn " + (t + 1) + ": the run was cancelled.";
                    break;
                }
                if (ctx.overBudget()) {
                    error = "Stopped before turn " + (t + 1) + ": the run's cost ceiling of $" + ctx.maxCost() + " was reached.";
                    break;
                }
                if (!ConversationState.READY.name().equals(finalState)) {
                    // A paused, ended or failed conversation takes no more input; saying
                    // so is the honest result, not waiting for a human who is not coming.
                    error = "Stopped before turn " + (t + 1) + ": the conversation is " + finalState + ".";
                    break;
                }
                mocks.startTurn(t + 1);
                TurnResult result = runTurn(ctx, conversationId, userId, testCase, turn, t + 1, mocks, abandoned, captured,
                        resolvedSecrets);
                // Built after the turn, so a value resolved during it is included.
                result = new RunRecordSanitizer(resolvedSecrets, ctx.recordBytesLeft()).apply(result);
                turnResults.add(result);
                attemptCost += result.costUsd();
                finalState = result.conversationState();
                if (result.conversationState() == null) {
                    if (ctx.cancelled()) {
                        error = "Stopped during turn " + (t + 1) + ": the run was cancelled.";
                    }
                    break; // the turn itself failed to run; its result says why
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("Agent test run %s, case %d, repetition %d failed: %s", sanitize(run.id()), caseIndex, repetition, e.getMessage());
            error = "Could not run the conversation: " + safeMessage(e);
        } finally {
            if (conversationId != null) {
                cleanUp(ctx, conversationId, Boolean.TRUE.equals(run.keepConversations()));
                if (!abandoned.isEmpty() && !Boolean.TRUE.equals(run.keepConversations())) {
                    purgeAfterAbandonedTurns(ctx, conversationId, abandoned);
                }
            }
            // Only after the conversation is ended: from here on any late call of it is
            // refused (no session, fail closed), never executed.
            ToolMockRegistry.unregister(userId);
        }

        // Every call that had no mock while unmocked calls fail is a failure of its
        // own, wherever it happened — the start turn included.
        List<String> unmocked = mocks.calls().stream().filter(c -> c.outcome() == ToolMockRegistry.Outcome.NOT_EXECUTED)
                .map(ToolMockRegistry.RecordedCall::tool).toList();
        boolean passed = error == null && unmocked.isEmpty() && turnResults.size() == testCase.turns().size()
                && turnResults.stream().allMatch(TurnResult::passed);
        return new AttemptResult(repetition, Boolean.TRUE.equals(run.keepConversations()) ? conversationId : null, passed, round(attemptCost),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos), finalState, unmocked, turnResults,
                new RunRecordSanitizer(resolvedSecrets, ctx.recordBytesLeft()).scrub(error));
    }

    /**
     * One turn: send the input, and — when the turn pauses for a human and the
     * suite decides the pause — resume it with that decision, as often as it pauses
     * again (bounded), all within one turn timeout. The expectations are judged on
     * the result after the last decision.
     * <p>
     * With no decision anywhere in the suite and no approval expectation on the
     * turn, a pause is left as it is: the case stops there, exactly as before.
     */
    private TurnResult runTurn(RunContext ctx, String conversationId, String userId, TestCase testCase, Turn turn, int index,
                               ToolMockRegistry.Session mocks, List<CompletableFuture<?>> abandoned, Map<String, Object> captured,
                               Set<String> resolvedSecrets) {
        long startNanos = System.nanoTime();
        int timeoutSeconds = ctx.defaults().turnTimeoutSeconds();
        long deadline = startNanos + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        Approval approval = approvalFor(ctx, testCase, turn);
        // Every resolved secret out of the FULL text, before anything cuts it: a secret
        // that crosses a limit would otherwise leave a fragment no whole-value scrub
        // matches. Built per call, as the set grows with each turn's secretContext.
        UnaryOperator<String> scrub = text -> new RunRecordSanitizer(resolvedSecrets, ctx.recordBytesLeft()).scrub(text);
        boolean observeApprovals = approval != null || expectsApprovals(turn.expect());
        var approvals = new ArrayList<ApprovalRecord>();
        var gated = new ArrayList<TurnObservation.ObservedToolCall>();
        int pauses = 0;
        // The engine call the runner waits for right now: say, then each resume.
        var outcome = new AtomicReference<CompletableFuture<SimpleConversationMemorySnapshot>>(new CompletableFuture<>());
        TurnObservation observed;
        try {
            // Resolved for this call only; never kept beyond it, never recorded.
            var inputData = new InputData(turn.input(),
                    toContext(testCase.context(), turn.context(), secretsOf(ctx.run().agentId(), testCase, resolvedSecrets)));
            // Detailed and current step only: the record of the turn itself, with the
            // non-public audit:* keys. Not a re-read of the store, which the completion
            // can precede.
            conversationService.say(Environment.test, ctx.run().agentId(), conversationId, true, true, null, inputData, false,
                    completing(outcome.get()));
            SimpleConversationMemorySnapshot turnSnapshot = awaitTurn(ctx, outcome.get(), deadline);
            if (turnSnapshot == null && ctx.cancelled() && !outcome.get().isDone()) {
                abandon(ctx, conversationId, index, outcome.get(), abandoned);
                return failedTurn(turn, index, startNanos, "turn", "completed", "abandoned: the run was cancelled", approvals);
            }
            if (turnSnapshot == null) {
                return failedTurn(turn, index, startNanos, "turn", "executed", "skipped: the conversation was busy or paused", approvals);
            }
            observed = TurnObservation.fromTurnSnapshot(turnSnapshot);

            while (observeApprovals && ConversationState.AWAITING_HUMAN.name().equals(observed.conversationState())
                    && pauses < MAX_APPROVAL_ROUNDS_PER_TURN) {
                ConversationMemorySnapshot paused = readPause(ctx, conversationId, deadline);
                if (paused == null) {
                    return failedTurn(turn, index, startNanos, "turn", "completed", "abandoned: the run was cancelled", approvals);
                }
                pauses++;
                // Read before the decision is applied: the resume clears the bookmark.
                // A pause without a type is a rule's PAUSE_CONVERSATION.
                String pauseType = paused.getHitlPauseType() != null ? paused.getHitlPauseType() : HITL_PAUSE_RULE;
                PendingToolCallBatch batch = paused.getHitlPendingToolCalls();
                List<PendingToolCallBatch.PendingToolCall> pending = batch != null && batch.getCalls() != null
                        && HITL_PAUSE_TOOL_CALL.equals(pauseType) ? batch.getCalls() : List.of();
                pending.forEach(c -> gated.add(new TurnObservation.ObservedToolCall(c.getToolName(), HitlToolCallPreview.shownArguments(c))));
                String pauseId = HitlDecision.pauseIdOf(paused.getHitlPausedAt());
                if (approval == null) {
                    // Observed, not decided: the case stops at the pause, as before.
                    approvals.add(new ApprovalRecord(pauseType, pauseId, gatedCalls(pending, null, scrub), null, null,
                            ConversationState.AWAITING_HUMAN.name(), null));
                    break;
                }
                if (AgentTestSuite.DECISION_TIMEOUT.equals(approval.decision())) {
                    TimeoutOutcome timedOut = applyTimeout(ctx, conversationId, index, paused, pauseId, mocks, pauseType, pending, deadline,
                            abandoned);
                    approvals.add(new ApprovalRecord(pauseType, pauseId, gatedCalls(pending, null, scrub),
                            AgentTestSuite.DECISION_TIMEOUT, timedOut.policy(), timedOut.state(), timedOut.error()));
                    if (timedOut.observation() == null) {
                        break;
                    }
                    observed = timedOut.observation();
                    continue;
                }
                HitlDecision decision = null;
                outcome.set(new CompletableFuture<>());
                try {
                    decision = decisionFor(approval, pauseType, paused, pending, secretsOf(ctx.run().agentId(), testCase, resolvedSecrets),
                            deciderOf(ctx, userId));
                    requireMayDecide(ctx, mocks, pauseType, pending, decision);
                    // The resume REST /agents/{conversationId}/resume calls, with the
                    // snapshot flags of the say above.
                    conversationService.resumeConversation(conversationId, decision, completing(outcome.get()), true, true, List.of());
                } catch (Exception refused) {
                    // Refused before anything ran — by the runner (an unknown perCall
                    // key, a live approval the starter may not give, a secret that
                    // cannot be resolved) or by the engine (400/409-class): the pause
                    // stands, and the expectations see the paused turn.
                    approvals.add(new ApprovalRecord(pauseType, pauseId, gatedCalls(pending, decision, scrub),
                            approval.decision(), null, ConversationState.AWAITING_HUMAN.name(), "the decision was refused: " + refusalOf(refused)));
                    break;
                }
                turnSnapshot = awaitTurn(ctx, outcome.get(), deadline);
                if (turnSnapshot == null && ctx.cancelled() && !outcome.get().isDone()) {
                    abandon(ctx, conversationId, index, outcome.get(), abandoned);
                    return failedTurn(turn, index, startNanos, "turn", "completed", "abandoned: the run was cancelled", approvals);
                }
                if (turnSnapshot == null) {
                    approvals.add(new ApprovalRecord(pauseType, pauseId, gatedCalls(pending, decision, scrub),
                            approval.decision(), null, null, "the resume was dropped before it ran"));
                    return failedTurn(turn, index, startNanos, "turn", "resumed", "skipped: the resume was dropped", approvals);
                }
                observed = TurnObservation.fromTurnSnapshot(turnSnapshot);
                approvals.add(new ApprovalRecord(pauseType, pauseId, gatedCalls(pending, decision, scrub), approval.decision(),
                        null, observed.conversationState(), null));
            }
            if (approval != null && pauses >= MAX_APPROVAL_ROUNDS_PER_TURN
                    && ConversationState.AWAITING_HUMAN.name().equals(observed.conversationState())) {
                // Said in the record, not left to be inferred from ten entries.
                approvals.add(new ApprovalRecord(null, null, null, null, null, ConversationState.AWAITING_HUMAN.name(),
                        "stopped deciding: the turn paused " + MAX_APPROVAL_ROUNDS_PER_TURN
                                + " times (the engine's ceiling for maxPausesPerTurn); it ends paused"));
            }
        } catch (TimeoutException e) {
            // A completed call is not abandoned: it is not running any more (a timeout
            // decision's resume runs without one), and its charge would count twice.
            if (!outcome.get().isDone()) {
                abandon(ctx, conversationId, index, outcome.get(), abandoned);
            }
            return failedTurn(turn, index, startNanos, "turn", "completed within " + timeoutSeconds + "s", "timed out", approvals);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failedTurn(turn, index, startNanos, "turn", "executed", "interrupted", approvals);
        } catch (Exception e) {
            return failedTurn(turn, index, startNanos, "turn", "executed", safeMessage(e), approvals);
        }

        // The stored step's audit:cost is cumulative over the pause and the resumes
        // (LlmTask adds to it), so the turn is charged once, from its final value.
        observed = withStoredCost(conversationId, index, observed).withApprovals(gated, pauses);
        // The registry saw every call of the turn on all three paths (LLM tools,
        // rule-triggered httpcalls and MCP calls), mocked or not — the calls an
        // approval let run included; the LLM trace in memory only has the first kind.
        var calls = mocks.callsOfTurn(index);
        observed = observed.withToolCalls(calls.stream().map(c -> new TurnObservation.ObservedToolCall(c.tool(), c.arguments())).toList());
        charge(ctx, observed);
        meterRegistry.counter("eddi.agent_tests.turns").increment();

        // Judged against what EARLIER turns captured; this turn's captures are for
        // the turns after it.
        List<ExpectationFailure> failures = new ArrayList<>(ExpectationEvaluator.evaluate(turn.expect(), observed, captured, scrub));
        calls.stream().filter(c -> c.outcome() == ToolMockRegistry.Outcome.NOT_EXECUTED)
                .forEach(c -> failures.add(new ExpectationFailure("unmockedTool", "a mock for '" + c.tool() + "'", "NOT_EXECUTED")));
        if (pipelineFailed(observed.conversationState()) && (turn.expect() == null || turn.expect().conversationState() == null)) {
            // A turn whose pipeline failed is a failed turn unless the case says that
            // state is what it expects. Left to the expectations alone it passed
            // whenever they held on the wreckage (none at all, toolNotCalled, a cost
            // limit), and as the last turn of a case nothing after it failed either.
            failures.add(new ExpectationFailure("conversationState", "a turn that completed", observed.conversationState()));
        }
        Map<String, String> capturedNow = capture(turn, observed, captured, scrub, failures);
        return new TurnResult(index, turn.input(), failures.isEmpty(), round(observed.costUsd()),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos), observed.actions(),
                truncate(scrub.apply(observed.output()), ctx.defaults().maxOutputChars()),
                observed.toolCalls().stream().map(TurnObservation.ObservedToolCall::tool).toList(), observed.conversationState(),
                failures.isEmpty() ? null : failures, toolCallDetails(calls, scrub), approvals.isEmpty() ? null : approvals, capturedNow);
    }

    static final String HITL_PAUSE_TOOL_CALL = "TOOL_CALL";
    static final String HITL_PAUSE_RULE = "RULE";

    /**
     * Who the decision is recorded as made by: the run's starter, whose decision a
     * suite's {@code approval} is — not the test conversation's synthetic owner.
     * The owner only when the starter is unknown.
     */
    private static String deciderOf(RunContext ctx, String userId) {
        String principal = ctx.authority() != null ? ctx.authority().principal() : null;
        return principal != null && !principal.isBlank() ? principal : userId;
    }

    /**
     * Whether a turn ended in a state that means its pipeline did not finish: a
     * task failed, or the turn was interrupted. A pause or an ended conversation is
     * an outcome the agent chose, and is judged by the expectations.
     */
    private static boolean pipelineFailed(String conversationState) {
        return ConversationState.ERROR.name().equals(conversationState)
                || ConversationState.EXECUTION_INTERRUPTED.name().equals(conversationState);
    }

    /**
     * Refuses an approval that would let something run for real — a gated call
     * whose test answer is {@code LIVE}, or, for a rule pause, the rest of a turn
     * whose suite lets calls run live — unless the starter could have given it
     * through the REST or MCP resume ({@link RunAuthority#mayApproveLive}).
     * Approving into a mock, and every rejection, reach nothing outside.
     *
     * @throws IllegalStateException
     *             naming what would have run live
     */
    static void requireMayDecide(RunContext ctx, ToolMockRegistry.Session mocks, String pauseType,
                                 List<PendingToolCallBatch.PendingToolCall> pending, HitlDecision decision) {
        if (ctx.authority() != null && ctx.authority().mayApproveLive()) {
            return;
        }
        var live = new ArrayList<String>();
        if (HITL_PAUSE_TOOL_CALL.equals(pauseType)) {
            for (var call : pending) {
                if (verdictOf(decision, call) == HitlDecision.HitlVerdict.APPROVED
                        && mocks.wouldRunLive(call.getToolName(), call.getArgumentsRaw(), call.getSource())) {
                    live.add(call.getToolName());
                }
            }
        } else if (decision.getVerdict() == HitlDecision.HitlVerdict.APPROVED && mocks.allowsLiveCalls()) {
            live.add("the rest of the turn (this suite runs calls live)");
        }
        if (!live.isEmpty()) {
            throw new IllegalStateException("approving would run " + live + " for real, and the run's starter ("
                    + (ctx.authority() != null ? ctx.authority().principal() : null)
                    + ") may not approve that: it takes the eddi-approver or eddi-admin role, as on the resume endpoint. "
                    + "Approving a mocked call needs no role");
        }
    }

    private static HitlDecision.HitlVerdict verdictOf(HitlDecision decision, PendingToolCallBatch.PendingToolCall call) {
        ToolCallDecision own = decision.getToolDecisions() != null ? decision.getToolDecisions().get(call.getCallId()) : null;
        return own != null && own.getVerdict() != null ? own.getVerdict() : decision.getVerdict();
    }

    /** A refusal's message; the runner's own refusals without a class name. */
    private static String refusalOf(Exception refused) {
        return refused instanceof IllegalStateException || refused instanceof IllegalArgumentException
                || refused instanceof AgentTestSecrets.UnavailableSecretException ? sanitize(refused.getMessage()) : safeMessage(refused);
    }

    /**
     * The case's {@code secretContext} as values to send now, resolved in memory
     * for the agent under test — at the start, for every turn and for every resume,
     * and held only for that call. Empty without a {@code secretContext}.
     */
    private Map<String, String> secretsOf(String agentId, TestCase testCase, Set<String> resolvedSecrets)
            throws AgentTestSecrets.UnavailableSecretException {
        if (testCase.secretContext() == null || testCase.secretContext().isEmpty()) {
            return Map.of();
        }
        if (secrets == null) {
            throw new AgentTestSecrets.UnavailableSecretException("secretContext cannot be resolved: no secret resolver is available");
        }
        Map<String, String> values = secrets.resolve(testCase.secretContext(), agentId);
        // Remembered for scrubbing only: whatever came out of the vault must not reach
        // the record under any key, in any argument or answer.
        testCase.secretContext().forEach((key, configured) -> {
            if (AgentTestSecrets.isVaultReference(configured) && values.get(key) != null) {
                resolvedSecrets.add(values.get(key));
            }
        });
        return values;
    }

    /**
     * Why {@code suite} cannot be run with the secrets its cases name, or null: the
     * first case whose {@code secretContext} names a secret restricted to
     * particular hosts. Asked before a run is started, so its starter is told at
     * once; every case is checked again when its values are resolved.
     */
    public String refusedSecretContext(AgentTestSuite suite) {
        return secrets != null ? secrets.restrictedReferenceIn(suite) : null;
    }

    /** The turn's decision, else the case's, else the suite's; null for none. */
    private static Approval approvalFor(RunContext ctx, TestCase testCase, Turn turn) {
        if (turn.approval() != null) {
            return turn.approval();
        }
        if (testCase.approval() != null) {
            return testCase.approval();
        }
        return ctx.defaults() != null ? ctx.defaults().approval() : null;
    }

    private static boolean expectsApprovals(AgentTestSuite.Expectation expect) {
        return expect != null && (expect.approvalRequested() != null || expect.noApprovalRequested() != null);
    }

    private static IConversationService.ConversationResponseHandler completing(CompletableFuture<SimpleConversationMemorySnapshot> outcome) {
        return new IConversationService.ConversationResponseHandler() {
            @Override
            public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                outcome.complete(snapshot);
            }

            @Override
            public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                outcome.complete(null);
            }
        };
    }

    /**
     * The stored conversation, paused. The engine hands back a paused turn only
     * once its pause is persisted; this waits briefly anyway, so a store that lags
     * cannot turn into a resume refused as "not AWAITING_HUMAN".
     *
     * @return null when the run was cancelled meanwhile
     */
    private ConversationMemorySnapshot readPause(RunContext ctx, String conversationId, long deadline) throws Exception {
        while (true) {
            if (ctx.cancelled()) {
                return null;
            }
            ConversationMemorySnapshot stored = conversationService.getConversationMemorySnapshot(conversationId);
            if (stored != null && stored.getConversationState() == ConversationState.AWAITING_HUMAN) {
                return stored;
            }
            if (System.nanoTime() > deadline) {
                throw new TimeoutException();
            }
            Thread.sleep(STORE_POLL_MS);
        }
    }

    /**
     * The decision a reviewer would send over REST: bound to this pause
     * ({@code pauseId}, and its {@code planHash} when it has one), decided by
     * {@code decidedBy} — the run's starter, a person, so a rejection note reaches
     * the model as a reviewer's note — with the per-call verdicts translated to the
     * batch's call ids and the case's secret context sent again.
     *
     * @throws IllegalArgumentException
     *             when a {@code perCall} key matches no gated call of this pause —
     *             the runner's equivalent of the 400 REST answers for an unknown
     *             {@code callId}
     */
    static HitlDecision decisionFor(Approval approval, String pauseType, ConversationMemorySnapshot paused,
                                    List<PendingToolCallBatch.PendingToolCall> pending, Map<String, String> secretValues, String decidedBy) {
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.fromString(approval.decision()));
        decision.setNote(approval.note());
        decision.setDecidedBy(decidedBy);
        decision.setPauseId(HitlDecision.pauseIdOf(paused.getHitlPausedAt()));
        String planHash = paused.getHitlPlanHash();
        if (planHash != null && !HitlPlanHash.UNAVAILABLE.equals(planHash)) {
            decision.setPlanHash(planHash);
        }
        Map<String, CallApproval> perCall = approval.perCall();
        if (perCall != null && !perCall.isEmpty()) {
            for (String key : perCall.keySet()) {
                boolean matches = pending.stream().anyMatch(c -> key.equals(c.getCallId()) || key.equals(c.getToolName()));
                if (!matches) {
                    throw new IllegalArgumentException("the perCall key '" + key + "' matched no gated call of this " + pauseType
                            + " pause; pending: " + pending.stream().map(c -> c.getToolName() + " (" + c.getCallId() + ")").toList());
                }
            }
            var toolDecisions = new LinkedHashMap<String, ToolCallDecision>();
            for (var call : pending) {
                CallApproval chosen = perCall.containsKey(call.getCallId()) ? perCall.get(call.getCallId()) : perCall.get(call.getToolName());
                if (chosen != null) {
                    var callDecision = new ToolCallDecision();
                    callDecision.setVerdict(HitlDecision.HitlVerdict.fromString(chosen.decision()));
                    callDecision.setNote(chosen.note());
                    toolDecisions.put(call.getCallId(), callDecision);
                }
            }
            decision.setToolDecisions(toolDecisions);
        }
        if (secretValues != null && !secretValues.isEmpty()) {
            var context = new LinkedHashMap<String, Context>();
            secretValues.forEach((key, value) -> context.put(key, secretContext(value)));
            decision.setContext(context);
        }
        return decision;
    }

    /**
     * What a {@code TIMEOUT} decision did.
     *
     * @param policy
     *            the pause's effective timeout policy
     * @param state
     *            the state it left the conversation in
     * @param observation
     *            the turn after it, read from the store; null when nothing changed
     *            (or could not be read) and the turn ends at the pause
     * @param error
     *            why the policy did not apply
     */
    record TimeoutOutcome(String policy, String state, TurnObservation observation, String error) {
    }

    /**
     * Runs the pause's effective timeout policy now: the very handler the timeout
     * scheduler calls when the schedule fires, with the metadata the pause armed it
     * with (marked as an agent test's, so the production timeout metric does not
     * count it). {@code WAIT_INDEFINITELY} arms nothing, so nothing happens — the
     * honest outcome of a timeout under it. Like every timeout, it carries no
     * secret context.
     * <p>
     * When the turn's deadline passes while the resumed turn still runs, the turn
     * is given up on like any other: it is abandoned — charged when it settles —
     * and the attempt deletes the conversation again afterwards.
     */
    private TimeoutOutcome applyTimeout(RunContext ctx, String conversationId, int stepIndex, ConversationMemorySnapshot paused, String pauseId,
                                        ToolMockRegistry.Session mocks, String pauseType, List<PendingToolCallBatch.PendingToolCall> pending,
                                        long deadline, List<CompletableFuture<?>> abandoned)
            throws Exception {
        HitlTimeoutPolicy policy = paused.getHitlTimeoutPolicy() != null ? paused.getHitlTimeoutPolicy() : HitlTimeoutPolicy.WAIT_INDEFINITELY;
        String awaiting = ConversationState.AWAITING_HUMAN.name();
        if (policy == HitlTimeoutPolicy.WAIT_INDEFINITELY) {
            return new TimeoutOutcome(policy.name(), awaiting, null, null);
        }
        if (policy == HitlTimeoutPolicy.AUTO_APPROVE) {
            // The timeout approves, on the pause's behalf, whatever the pause gated: that
            // is an approval like any other, so the starter needs the same right to
            // choose it as to approve outright.
            var approves = new HitlDecision();
            approves.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            try {
                requireMayDecide(ctx, mocks, pauseType, pending, approves);
            } catch (IllegalStateException refused) {
                return new TimeoutOutcome(policy.name(), awaiting, null, "the decision was refused: " + refusalOf(refused));
            }
        }
        if (hitlTimeoutHandler == null) {
            return new TimeoutOutcome(policy.name(), awaiting, null, "no HITL timeout handler is available");
        }
        var metadata = new LinkedHashMap<>(HitlSchedules.timeoutMetadata(policy.name(), HitlSchedules.SURFACE_REGULAR, conversationId, pauseId));
        metadata.put(HitlSchedules.METADATA_AGENT_TEST_KEY, Boolean.TRUE);
        try {
            hitlTimeoutHandler.handleTimeout(metadata);
        } catch (RuntimeException e) {
            return new TimeoutOutcome(policy.name(), awaiting, null, "the timeout policy could not be applied: " + safeMessage(e));
        }
        // An AUTO_* decision has left AWAITING_HUMAN by the time the handler returns
        // (the resume's state change happens before it does); the resumed turn then
        // runs in the background, so wait for it to settle.
        while (true) {
            ConversationMemorySnapshot stored = conversationService.getConversationMemorySnapshot(conversationId);
            if (stored == null) {
                return new TimeoutOutcome(policy.name(), null, null, "the conversation could not be read after the timeout");
            }
            ConversationState state = stored.getConversationState();
            if (state == ConversationState.AWAITING_HUMAN && pauseId != null && pauseId.equals(HitlDecision.pauseIdOf(stored.getHitlPausedAt()))) {
                return new TimeoutOutcome(policy.name(), awaiting, null, "the timeout policy did not apply to the pause (see the server log)");
            }
            if (state != ConversationState.IN_PROGRESS) {
                return new TimeoutOutcome(policy.name(), state != null ? state.name() : null, TurnObservation.fromSnapshot(stored, stepIndex),
                        null);
            }
            if (ctx.cancelled() || System.nanoTime() > deadline) {
                // The resumed turn keeps running and is paid for when it settles.
                abandon(ctx, conversationId, stepIndex, settled(conversationId, ctx.defaults().turnTimeoutSeconds()), abandoned);
                if (ctx.cancelled()) {
                    return new TimeoutOutcome(policy.name(), state.name(), null, "the run was cancelled while the timed-out turn resumed");
                }
                throw new TimeoutException();
            }
            Thread.sleep(STORE_POLL_MS);
        }
    }

    /**
     * Completes once the conversation is no longer {@code IN_PROGRESS} — with an
     * empty snapshot, as {@link #abandon} reads the cost from the store — or with
     * null after a further turn timeout and a minute.
     */
    private CompletableFuture<SimpleConversationMemorySnapshot> settled(String conversationId, int turnTimeoutSeconds) {
        var future = new CompletableFuture<SimpleConversationMemorySnapshot>();
        Thread.ofVirtual().name("agent-test-settle-" + conversationId).start(() -> {
            long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(turnTimeoutSeconds + 60L);
            try {
                while (System.nanoTime() < giveUp) {
                    ConversationState state = conversationService.getConversationState(conversationId);
                    if (state != ConversationState.IN_PROGRESS) {
                        future.complete(new SimpleConversationMemorySnapshot());
                        return;
                    }
                    Thread.sleep(STORE_POLL_MS * 4);
                }
                future.complete(null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.complete(null);
            } catch (Exception e) {
                future.complete(null);
            }
        });
        return future;
    }

    /** The gated calls of a pause as the run record keeps them. */
    static List<GatedCall> gatedCalls(List<PendingToolCallBatch.PendingToolCall> pending, HitlDecision decision,
                                      UnaryOperator<String> scrub) {
        if (pending.isEmpty()) {
            return null;
        }
        var calls = new ArrayList<GatedCall>();
        for (var call : pending.subList(0, Math.min(pending.size(), MAX_RECORDED_CALLS_PER_TURN))) {
            String verdict = null;
            if (decision != null) {
                ToolCallDecision own = decision.getToolDecisions() != null ? decision.getToolDecisions().get(call.getCallId()) : null;
                HitlDecision.HitlVerdict resolved = own != null && own.getVerdict() != null ? own.getVerdict() : decision.getVerdict();
                verdict = resolved != null ? resolved.name() : null;
            }
            HitlToolCallPreview.Shown shown = HitlToolCallPreview.shown(call);
            // From the whole call: a copy that was cut is no JSON any more, and its
            // values could not be told from their names.
            RecordedArguments args = recordArguments(call.getArgumentsRaw() != null ? call.getArgumentsRaw() : shown.text(), scrub);
            calls.add(new GatedCall(call.getCallId(), call.getToolName(), args.text(),
                    shown.truncated() || Boolean.TRUE.equals(args.truncated()) ? Boolean.TRUE : null, verdict));
        }
        return calls;
    }

    /**
     * Every tool call of the turn, with its arguments as the run record keeps them.
     */
    private static List<ToolCallDetail> toolCallDetails(List<ToolMockRegistry.RecordedCall> calls, UnaryOperator<String> scrub) {
        if (calls.isEmpty()) {
            return null;
        }
        var details = new ArrayList<ToolCallDetail>();
        for (var call : calls.subList(0, Math.min(calls.size(), MAX_RECORDED_CALLS_PER_TURN))) {
            RecordedArguments args = recordArguments(call.arguments(), scrub);
            details.add(new ToolCallDetail(call.tool(), args.text(), args.truncated(), call.outcome().name()));
        }
        return details;
    }

    /** Arguments as recorded: text (absent when spent or none) and whether cut. */
    record RecordedArguments(String text, Boolean truncated) {
    }

    /**
     * Secret-redacted (the same filter the tool trace uses) and cut to
     * {@link #MAX_RECORDED_ARGUMENT_CHARS}. The resolved secrets of the attempt and
     * the run's byte budget are applied afterwards, to the whole turn
     * ({@link RunRecordSanitizer}).
     */
    static RecordedArguments recordArguments(String arguments, UnaryOperator<String> scrub) {
        if (arguments == null) {
            return new RecordedArguments(null, null);
        }
        String text = HitlToolCallPreview.recordedCopyOf(scrub.apply(arguments));
        boolean cut = false;
        if (text.length() > MAX_RECORDED_ARGUMENT_CHARS) {
            text = text.substring(0, MAX_RECORDED_ARGUMENT_CHARS) + "…";
            cut = true;
        }
        return new RecordedArguments(text, cut ? Boolean.TRUE : null);
    }

    /**
     * Takes the turn's {@code capture} values from its tool results into
     * {@code captured}, for the turns after it. A capture that finds nothing fails
     * the turn — a later expectation naming it would otherwise fail with a less
     * useful message. Returns what this turn captured, as the record shows it.
     */
    private static Map<String, String> capture(Turn turn, TurnObservation observed, Map<String, Object> captured, UnaryOperator<String> scrub,
                                               List<ExpectationFailure> failures) {
        if (turn.capture() == null || turn.capture().isEmpty()) {
            return null;
        }
        var recorded = new LinkedHashMap<String, String>();
        turn.capture().forEach((name, spec) -> {
            Object value = null;
            for (var result : observed.toolResults()) {
                if (spec.tool() == null || spec.tool().equals(result.tool())) {
                    value = CapturedValues.read(result.result(), spec.path()).orElse(null);
                    if (value != null) {
                        break;
                    }
                }
            }
            if (value == null) {
                failures.add(new ExpectationFailure("capture." + name,
                        spec.tool() == null ? spec.path() : Map.of("tool", spec.tool(), "path", spec.path()),
                        "not found in the turn's tool results " + observed.toolResults().stream().map(r -> r.tool()).toList()));
            } else {
                captured.put(name, value);
                // Budgeted and scrubbed with the rest of the turn (RunRecordSanitizer).
                recorded.put(name, CapturedValues.forRecord(value, scrub));
            }
        });
        return recorded.isEmpty() ? null : recorded;
    }

    /**
     * Waits for the engine call, at most until {@code deadline} (nanoTime), looking
     * every {@link #CANCEL_POLL_MS} whether the run was cancelled: null then, while
     * the turn is still running.
     */
    private static SimpleConversationMemorySnapshot awaitTurn(RunContext ctx, CompletableFuture<SimpleConversationMemorySnapshot> outcome,
                                                              long deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        while (true) {
            if (ctx.cancelled() && !outcome.isDone()) {
                return null;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new TimeoutException();
            }
            try {
                return outcome.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(CANCEL_POLL_MS)), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                // look at the cancel flag again
            }
        }
    }

    /**
     * The turn's {@code audit:cost} and model names. They are internal keys, which
     * the turn's response snapshot never carries (they are stripped from every
     * client projection), so they are read from the stored step — waiting briefly,
     * because the completion callback can run before the turn is written back.
     */
    private TurnObservation withStoredCost(String conversationId, int stepIndex, TurnObservation observed) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STORED_STEP_WAIT_SECONDS);
        try {
            while (true) {
                ConversationMemorySnapshot stored = conversationService.getConversationMemorySnapshot(conversationId);
                if (stored.getConversationSteps().size() > stepIndex) {
                    TurnObservation fromStore = TurnObservation.fromSnapshot(stored, stepIndex);
                    // The tool results too: the trace is an internal key as well.
                    return observed.withCost(fromStore.costUsd(), fromStore.modelNames()).withToolResults(fromStore.toolResults());
                }
                if (System.nanoTime() > deadline) {
                    LOGGER.warnf("Turn %d of test conversation %s was not stored within %ds; its cost is not counted", stepIndex,
                            sanitize(conversationId), STORED_STEP_WAIT_SECONDS);
                    return observed;
                }
                Thread.sleep(50);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return observed;
        } catch (Exception e) {
            LOGGER.warnf("Could not read the cost of test conversation %s: %s", sanitize(conversationId), e.getMessage());
            return observed;
        }
    }

    private static TurnResult failedTurn(Turn turn, int index, long startNanos, String expectation, Object expected, Object actual,
                                         List<ApprovalRecord> approvals) {
        return new TurnResult(index, turn.input(), false, 0.0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos), null, null, null,
                null, List.of(new ExpectationFailure(expectation, expected, actual)), null,
                approvals == null || approvals.isEmpty() ? null : List.copyOf(approvals), null);
    }

    /**
     * Gives up waiting for a turn, but not on paying for it: the engine keeps
     * running an abandoned turn, and its model and tool spend is real. It is
     * charged to the run when the turn completes, so a run whose turns keep timing
     * out still reaches its {@code maxCostPerRun} ceiling instead of spending
     * without limit.
     */
    void abandon(RunContext ctx, String conversationId, int stepIndex, CompletableFuture<SimpleConversationMemorySnapshot> outcome,
                 List<CompletableFuture<?>> abandoned) {
        abandoned.add(outcome);
        // The cost is read from the stored step, as for a turn that answered in time
        // (withStoredCost waits for the write-back), on a thread of its own: the
        // completion runs on the engine's thread.
        // captured now: the stage completes on the engine's thread, not the run's
        OrgPropagation.Captured org = OrgPropagation.capture();
        outcome.thenAcceptAsync(late -> {
            if (late != null) {
                charge(ctx, withStoredCost(conversationId, stepIndex, TurnObservation.fromTurnSnapshot(late)));
                settleLateCharges(ctx, false);
            }
        }, task -> Thread.ofVirtual().name("agent-test-late-charge").start(() -> org.run(task)));
    }

    private static double charge(RunContext ctx, TurnObservation observed) {
        ctx.cost().add(observed.costUsd());
        ctx.models().addAll(observed.modelNames());
        return observed.costUsd();
    }

    /**
     * Ends the conversation — which resolves a pending approval and tells an
     * in-flight turn not to write back — and deletes it unless it is to be kept.
     * Best effort: a test result is never lost to a cleanup failure. A delete that
     * fails is noted on the run's record ({@link AgentTestRun#CLEANUP_PENDING}),
     * and {@link AgentTestRunRecovery} finishes it.
     */
    private void cleanUp(RunContext ctx, String conversationId, boolean keep) {
        try {
            if (conversationService.getConversationState(conversationId) != ConversationState.ENDED) {
                conversationService.endConversation(conversationId, AgentTestConversations.SYSTEM_ACTOR);
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not end test conversation %s: %s", sanitize(conversationId), e.getMessage());
        }
        if (keep) {
            return;
        }
        try {
            purgeService.purgeAgentTestConversation(conversationId, ctx.run().id());
        } catch (Exception e) {
            ctx.cleanupFailed().set(true);
            LOGGER.warnf("Could not delete test conversation %s: %s", sanitize(conversationId), e.getMessage());
        }
    }

    /**
     * A turn the runner gave up on can still finish in the engine after its
     * conversation was ended and deleted, and write the conversation back. Once
     * those turns have completed — or a further turn timeout has passed — and the
     * write-back has had time to land, the conversation is deleted again. A no-op
     * when nothing came back. Runs in the background: it must not hold the run.
     */
    private void purgeAfterAbandonedTurns(RunContext ctx, String conversationId, List<CompletableFuture<?>> abandoned) {
        String runId = ctx.run().id();
        var pending = CompletableFuture.allOf(abandoned.toArray(CompletableFuture[]::new));
        Thread.ofVirtual().name("agent-test-repurge-" + conversationId).start(OrgPropagation.wrap(() -> {
            try {
                pending.get(ctx.defaults().turnTimeoutSeconds() + ABANDONED_TURN_GRACE_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                // timed out or failed: delete again regardless
            }
            try {
                Thread.sleep(TimeUnit.SECONDS.toMillis(STORED_STEP_WAIT_SECONDS));
                purgeService.purgeAgentTestConversation(conversationId, runId);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                LOGGER.warnf("Could not delete test conversation %s after its abandoned turn: %s", sanitize(conversationId), e.getMessage());
                // While the run is active, it looks at this once its record is stored.
                ctx.cleanupFailed().set(true);
                if (runId != null && !isActive(runId)) {
                    markCleanupPending(runId);
                }
            }
        }));
    }

    /**
     * A charge that lands after the run's terminal record was stored — the
     * abandoned turn completed late — is applied to that record as an adjustment
     * (cost added, models merged), and written to the audit ledger as an entry of
     * its own carrying just the added cost, so the ledger's sum stays the run's
     * true spend. Best effort and retried by the next charge if it fails: it never
     * disturbs the run's result.
     *
     * @param markStored
     *            true once, right after the terminal record was stored
     */
    private void settleLateCharges(RunContext ctx, boolean markStored) {
        LateAdjustment adjustment = markStored
                ? ctx.lateCharges().markStored(ctx.cost(), ctx.models())
                : ctx.lateCharges().takeIfStored(ctx.cost(), ctx.models());
        if (adjustment == null || ctx.run() == null || ctx.run().id() == null) {
            return;
        }
        try {
            AgentTestRun adjusted = changeStoredRun(ctx.run().id(), current -> withLateCharge(current, adjustment));
            auditLateCharge(adjusted, adjustment);
        } catch (Exception e) {
            ctx.lateCharges().giveBack(adjustment);
            LOGGER.warnf("Could not add the late charge of $%s to agent test run %s: %s", adjustment.costUsd(), sanitize(ctx.run().id()),
                    e.getMessage());
        }
    }

    /**
     * Makes {@link AgentTestRunRecovery} delete what is left of the run's
     * conversations.
     */
    private void markCleanupPending(String runId) {
        try {
            changeStoredRun(runId, AgentTestRun::withPendingCleanup);
        } catch (Exception e) {
            LOGGER.warnf("Could not record that agent test run %s left test conversations: %s", sanitize(runId), e.getMessage());
        }
    }

    private static AgentTestRun withLateCharge(AgentTestRun current, LateAdjustment adjustment) {
        var models = new LinkedHashSet<String>(current.models() != null ? current.models() : List.of());
        models.addAll(adjustment.models());
        double total = round((current.totalCostUsd() != null ? current.totalCostUsd() : 0.0) + adjustment.costUsd());
        return new AgentTestRun(current.id(), current.suiteId(), current.suiteVersion(), current.suiteName(), current.agentId(),
                current.agentVersion(), current.status(), current.startedBy(), current.startedAt(), current.finishedAt(), current.durationMs(),
                total, current.maxCostPerRun(), current.costCeilingReached(), List.copyOf(models), current.casesTotal(), current.casesPassed(),
                current.casesFailed(), current.cases(), current.keepConversations(), current.error(), current.ownerNode(),
                current.heartbeatAt(), current.cancelledBy(), current.conversationCleanup());
    }

    /**
     * Compare-and-swap loop on the record's {@code heartbeatAt}: a terminal record
     * no longer has a heartbeat to keep, so it doubles as the version counter of
     * these changes. Concurrent changes therefore never overwrite each other.
     */
    private AgentTestRun changeStoredRun(String runId, UnaryOperator<AgentTestRun> change) throws Exception {
        for (int attempt = 0; attempt < LATE_CHARGE_CAS_ATTEMPTS; attempt++) {
            AgentTestRun current = runStore.read(runId);
            if (current.status() == AgentTestRun.Status.RUNNING) {
                throw new IllegalStateException("the run is not finished");
            }
            Long heartbeat = current.heartbeatAt();
            AgentTestRun changed = change.apply(current);
            try {
                if (heartbeat == null) {
                    // Closed by another node.
                    runStore.updateIfWithoutHeartbeat(changed, current);
                    return changed;
                }
                changed = changed.withHeartbeat(heartbeat + 1);
                runStore.updateIfHeartbeat(changed, heartbeat);
                return changed;
            } catch (IResourceStore.ResourceModifiedException e) {
                // another change landed first: read again and change that
            }
        }
        throw new IllegalStateException("the record kept changing");
    }

    private void auditLateCharge(AgentTestRun run, LateAdjustment adjustment) {
        try {
            var input = new LinkedHashMap<String, Object>();
            input.put("runId", run.id());
            input.put("suiteId", run.suiteId());
            input.put("suiteVersion", run.suiteVersion());
            var output = new LinkedHashMap<String, Object>();
            output.put("status", run.status().name());
            output.put("lateCostUsd", adjustment.costUsd());
            output.put("totalCostUsd", run.totalCostUsd());
            output.put("models", adjustment.models());
            auditLedgerService.submit(new AuditEntry(UUID.randomUUID().toString(), null, run.agentId(), run.agentVersion(), run.startedBy(),
                    Environment.test.name(), 0, AUDIT_TASK_ID, AUDIT_TASK_TYPE, 0, 0, input, output, null, null,
                    List.of(AUDIT_LATE_CHARGE_ACTION), adjustment.costUsd(), Instant.now(), null, null));
        } catch (Exception e) {
            LOGGER.warnf("Could not write the audit entry of the late charge of agent test run %s: %s", sanitize(run.id()), e.getMessage());
        }
    }

    private void audit(AgentTestRun run) {
        try {
            var input = new LinkedHashMap<String, Object>();
            input.put("runId", run.id());
            input.put("suiteId", run.suiteId());
            input.put("suiteVersion", run.suiteVersion());
            var output = new LinkedHashMap<String, Object>();
            output.put("status", run.status().name());
            output.put("casesTotal", run.casesTotal());
            output.put("casesPassed", run.casesPassed());
            output.put("casesFailed", run.casesFailed());
            output.put("costCeilingReached", run.costCeilingReached());
            output.put("models", run.models());
            auditLedgerService.submit(new AuditEntry(UUID.randomUUID().toString(), null, run.agentId(), run.agentVersion(), run.startedBy(),
                    Environment.test.name(), 0, AUDIT_TASK_ID, AUDIT_TASK_TYPE, 0, run.durationMs() != null ? run.durationMs() : 0, input, output,
                    null, null, List.of("AGENT_TEST_" + run.status().name()), run.totalCostUsd() != null ? run.totalCostUsd() : 0.0,
                    Instant.now(), null, null));
        } catch (Exception e) {
            LOGGER.warnf("Could not write the audit entry of agent test run %s: %s", sanitize(run.id()), e.getMessage());
        }
    }

    /**
     * Context values as the engine takes them: a string becomes a {@code string}
     * context, a map an {@code object}, a list an {@code array}. The turn's values
     * are applied over the case's.
     * <p>
     * The engine-reserved keys ({@link ClientContextGuard#RESERVED_KEYS}) are
     * dropped, as at every client entry point: a test case is editor-authored, and
     * the runner reaches the conversation service directly, so without this a case
     * could set {@code groupId}, {@code delegationDepth} or
     * {@code dynamicAgentConfig} and be trusted as the engine.
     */
    static Map<String, Context> toContext(Map<String, Object> caseContext, Map<String, Object> turnContext) {
        return toContext(caseContext, turnContext, null);
    }

    /**
     * As {@link #toContext(Map, Map)}, plus the case's secret context: string
     * values marked {@code secret: true}, which the engine never stores and
     * replaces with a placeholder when the turn pauses.
     */
    static Map<String, Context> toContext(Map<String, Object> caseContext, Map<String, Object> turnContext, Map<String, String> secrets) {
        var context = plainContext(caseContext, turnContext);
        if (secrets != null) {
            secrets.forEach((key, value) -> context.put(key, secretContext(value)));
        }
        return context;
    }

    private static Context secretContext(String value) {
        var context = new Context(Context.ContextType.string, value);
        context.setSecret(Boolean.TRUE);
        return context;
    }

    private static Map<String, Context> plainContext(Map<String, Object> caseContext, Map<String, Object> turnContext) {
        var merged = new LinkedHashMap<String, Object>();
        if (caseContext != null) {
            merged.putAll(caseContext);
        }
        if (turnContext != null) {
            merged.putAll(turnContext);
        }
        var context = new LinkedHashMap<String, Context>();
        merged.forEach((key, value) -> {
            if (value instanceof Map<?, ?>) {
                context.put(key, new Context(Context.ContextType.object, value));
            } else if (value instanceof List<?>) {
                context.put(key, new Context(Context.ContextType.array, value));
            } else if (value != null) {
                context.put(key, new Context(Context.ContextType.string, String.valueOf(value)));
            }
        });
        return ClientContextGuard.strict().strip(context);
    }

    private static String truncate(String text, Integer maxChars) {
        int max = maxChars != null ? maxChars : MAX_OUTPUT_CHARS;
        if (text == null || text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "…";
    }

    private static double round(double usd) {
        return Math.round(usd * 1_000_000d) / 1_000_000d;
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message != null ? ": " + sanitize(message) : "");
    }
}
