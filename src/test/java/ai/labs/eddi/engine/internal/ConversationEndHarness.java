/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.hitl.audit.HitlApprovalAudit;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mockito.ArgumentCaptor;

import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A {@link ConversationService} over a real conversation store (MongoDB or
 * PostgreSQL), everything else mocked, for the container tests of the end of a
 * conversation: what the state swap returns against a real database, whether a
 * terminated approval is still audited and its bookmark cleared, and how many
 * statements an end costs.
 */
public final class ConversationEndHarness {

    public static final String AGENT_ID = "aaaabbbbccccddddeeeeffff";
    public static final String PAUSE_REASON = "a pause committed during the end";

    public final AuditLedgerService auditLedger = mock(AuditLedgerService.class);
    public final IScheduleStore scheduleStore = mock(IScheduleStore.class);
    @SuppressWarnings("unchecked")
    public final ICache<String, ConversationState> stateCache = mock(ICache.class);
    public final ConversationService service;

    public ConversationEndHarness(IConversationMemoryStore store) {
        var cacheFactory = mock(ICacheFactory.class);
        doReturn(stateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        when(auditLedger.isEnabled()).thenReturn(true);
        when(auditLedger.submit(any())).thenReturn(true);
        service = new ConversationService(mock(IAgentFactory.class), store, mock(IConversationDescriptorStore.class),
                mock(IUserMemoryStore.class), mock(IConversationCoordinator.class), mock(IConversationSetup.class), cacheFactory,
                mock(IRuntime.class), mock(IContextLogger.class), auditLedger, mock(GdprComplianceService.class),
                mock(TenantQuotaService.class), scheduleStore, mock(IAgentStore.class), mock(IJsonSerialization.class),
                new SimpleMeterRegistry(), ConversationServiceTestFixtures.hitlResumeEvent(), new CallerIdentityContext(null, null), 30);
    }

    /**
     * How many {@code hitl.approval} entries the end submitted to the audit ledger.
     */
    public long hitlApprovalAudits() {
        if (mockingDetails(auditLedger).getInvocations().stream().noneMatch(i -> i.getMethod().getName().equals("submit"))) {
            return 0;
        }
        ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.forClass(AuditEntry.class);
        verify(auditLedger, atLeast(1)).submit(entries.capture());
        return entries.getAllValues().stream().filter(e -> HitlApprovalAudit.TASK_ID.equals(e.taskId())).count();
    }

    /**
     * A conversation with one turn, in {@code state}; paused ones carry a bookmark.
     */
    public static String seed(IConversationMemoryStore store, ConversationState state) throws Exception {
        return seed(store, state, AGENT_ID);
    }

    /**
     * As {@link #seed(IConversationMemoryStore, ConversationState)}, for the given
     * agent.
     */
    public static String seed(IConversationMemoryStore store, ConversationState state, String agentId) throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId(agentId);
        snapshot.setAgentVersion(1);
        snapshot.setUserId("user-1");
        snapshot.setConversationState(state);
        snapshot.setEnvironment(Deployment.Environment.production);
        if (state == ConversationState.AWAITING_HUMAN) {
            snapshot.setHitlPauseReason(PAUSE_REASON);
        }
        var step = new ConversationStepSnapshot();
        var workflowRun = new WorkflowRunSnapshot();
        workflowRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "hello", null, new Date(), null, true));
        step.getWorkflows().add(workflowRun);
        snapshot.getConversationSteps().add(step);
        var output = new ConversationOutput();
        output.put("input", "hello");
        snapshot.getConversationOutputs().add(output);
        return store.storeConversationMemorySnapshot(snapshot);
    }

    /**
     * A turn on another instance commits a pause: state and bookmark in one write.
     */
    public static void commitPause(IConversationMemoryStore store, String conversationId) throws Exception {
        var snapshot = store.loadConversationMemorySnapshot(conversationId);
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPauseReason(PAUSE_REASON);
        store.storeConversationMemorySnapshot(snapshot);
    }

    /**
     * The real store, with a pause committed by "another instance" in the window
     * the end used to leave open: right after a separate state read, or — with the
     * swap — just before the end's state write. Committed once.
     */
    public static IConversationMemoryStore pauseDuringTheEnd(IConversationMemoryStore real, String conversationId) {
        IConversationMemoryStore store = spy(real);
        AtomicBoolean committed = new AtomicBoolean();
        doAnswer(inv -> {
            ConversationState read = (ConversationState) inv.callRealMethod();
            if (committed.compareAndSet(false, true)) {
                commitPause(real, conversationId);
            }
            return read;
        }).when(store).getConversationState(conversationId);
        doAnswer(inv -> {
            if (committed.compareAndSet(false, true)) {
                commitPause(real, conversationId);
            }
            return inv.callRealMethod();
        }).when(store).swapConversationState(eq(conversationId),
                any(ConversationState.class));
        return store;
    }

    /** What one race between a pause commit and an end left behind. */
    public record RaceOutcome(boolean pauseStored, ConversationState state, String pauseReason, long audits) {
    }

    /**
     * Commits a pause (from a snapshot loaded before either started) and ends the
     * conversation on two threads, in an order forced by a latch rather than by
     * timing. {@code endFirst}: the pause waits until the end's state swap has
     * stored ENDED, and must then be refused (nothing audited). Otherwise the end
     * waits until the pause's write has returned, and must then terminate it
     * (audited, bookmark cleared).
     */
    public static RaceOutcome racePauseAgainstEnd(IConversationMemoryStore store, boolean endFirst) throws Exception {
        String id = seed(store, ConversationState.READY);
        CountDownLatch endStored = new CountDownLatch(1);
        CountDownLatch pauseWritten = new CountDownLatch(1);
        IConversationMemoryStore endStore = spy(store);
        doAnswer(inv -> {
            try {
                return inv.callRealMethod();
            } finally {
                endStored.countDown();
            }
        }).when(endStore).swapConversationState(eq(id), any(ConversationState.class));
        var harness = new ConversationEndHarness(endStore);
        var pause = store.loadConversationMemorySnapshot(id);
        pause.setConversationState(ConversationState.AWAITING_HUMAN);
        pause.setHitlPauseReason(PAUSE_REASON);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> pauseStored = pool.submit(() -> {
                try {
                    if (endFirst && !endStored.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("the end never stored ENDED");
                    }
                    store.storeConversationMemorySnapshot(pause);
                    return true;
                } catch (IResourceStore.ResourceStoreException refused) {
                    return false;
                } finally {
                    pauseWritten.countDown();
                }
            });
            Future<?> ended = pool.submit(() -> {
                if (!endFirst && !pauseWritten.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the pause never returned");
                }
                harness.service.endConversation(id, "user:alice");
                return null;
            });
            boolean stored = pauseStored.get(60, TimeUnit.SECONDS);
            ended.get(60, TimeUnit.SECONDS);
            return new RaceOutcome(stored, store.getConversationState(id), store.loadConversationMemorySnapshot(id).getHitlPauseReason(),
                    harness.hitlApprovalAudits());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The real store, ending as origin/main did: a separate state read, then the
     * write ({@code IConversationMemoryStore}'s default swap issues exactly those
     * two calls).
     */
    public static IConversationMemoryStore endingAsBefore(IConversationMemoryStore real) {
        // Over a store already spied on (pauseDuringTheEnd), the read goes through its
        // stub, which commits the pause right after the read.
        IConversationMemoryStore store = mockingDetails(real).isMock() ? real : spy(real);
        doAnswer(inv -> {
            String id = inv.getArgument(0);
            ConversationState previous = store.getConversationState(id);
            store.setConversationState(id, inv.getArgument(1));
            return previous;
        }).when(store).swapConversationState(anyString(),
                any(ConversationState.class));
        return store;
    }
}
