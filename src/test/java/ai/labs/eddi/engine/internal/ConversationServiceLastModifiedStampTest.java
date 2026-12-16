/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.IConversation.IConversationOutputRenderer;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore.StateAndRevision;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.BaseRuntime;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The conversation's {@code lastModifiedOn} stamp is a descriptor write the
 * answer does not depend on. It ran in the pipeline's callback, before the
 * conversation write and therefore before the reply, on every turn; it now runs
 * once the turn is delivered. Runs a whole {@code say} through the real
 * {@link BaseRuntime}, as {@link ConversationServiceTurnStoreReadsTest} does,
 * and counts the descriptor store's stamps.
 */
class ConversationServiceLastModifiedStampTest {

    private static final Environment ENV = Environment.production;
    private static final String AGENT_ID = "aaaabbbbccccddddeeeeffff";
    private static final String CONVERSATION_ID = "111122223333444455556666";
    private static final long REVISION = 7L;

    private IAgentFactory agentFactory;
    private IConversationMemoryStore conversationMemoryStore;
    private IConversationDescriptorStore descriptorStore;
    private IConversationCoordinator conversationCoordinator;
    private IConversation conversation;
    private BaseRuntime runtime;
    private ExecutorService pool;
    private ConversationService conversationService;
    private final AtomicInteger stamps = new AtomicInteger();

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() throws Exception {
        agentFactory = mock(IAgentFactory.class);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        descriptorStore = mock(IConversationDescriptorStore.class);
        conversationCoordinator = mock(IConversationCoordinator.class);
        conversation = mock(IConversation.class);
        doAnswer(inv -> {
            stamps.incrementAndGet();
            return null;
        }).when(descriptorStore).updateTimeStamp(anyString());

        runtime = new BaseRuntime("TestProject", "1.0.0");
        pool = Executors.newFixedThreadPool(4);
        ManagedExecutor managedExecutor = mock(ManagedExecutor.class);
        when(managedExecutor.submit(any(Callable.class))).thenAnswer(inv -> pool.submit((Callable<?>) inv.getArgument(0)));
        var executorField = BaseRuntime.class.getDeclaredField("executorService");
        executorField.setAccessible(true);
        executorField.set(runtime, managedExecutor);

        var cacheFactory = mock(ICacheFactory.class);
        var conversationStateCache = (ICache<String, ConversationState>) mock(ICache.class);
        var contextLogger = mock(IContextLogger.class);
        var auditLedgerService = mock(AuditLedgerService.class);
        var tenantQuotaService = mock(TenantQuotaService.class);
        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        when(contextLogger.createLoggingContext(any(), any(), any(), any())).thenReturn(new HashMap<>());
        when(tenantQuotaService.acquireApiCallSlot()).thenReturn(QuotaCheckResult.OK);
        when(auditLedgerService.isEnabled()).thenReturn(false);

        conversationService = new ConversationService(agentFactory, conversationMemoryStore, descriptorStore, mock(IUserMemoryStore.class),
                conversationCoordinator, mock(IConversationSetup.class), cacheFactory, runtime, contextLogger, auditLedgerService,
                mock(GdprComplianceService.class), tenantQuotaService, mock(IScheduleStore.class), mock(IAgentStore.class),
                mock(IJsonSerialization.class), new SimpleMeterRegistry(),
                ConversationServiceTestFixtures.hitlResumeEvent(), new CallerIdentityContext(null, null), 30);

        when(conversationMemoryStore.loadConversationMemorySnapshot(CONVERSATION_ID)).thenReturn(snapshot());
        when(conversationMemoryStore.getStateAndRevision(CONVERSATION_ID)).thenReturn(new StateAndRevision(ConversationState.READY, REVISION));

        IAgent agent = mock(IAgent.class);
        when(agentFactory.getAgent(ENV, AGENT_ID, 1)).thenReturn(agent);
        AtomicReference<IConversationMemory> liveMemory = new AtomicReference<>();
        AtomicReference<IConversationOutputRenderer> renderer = new AtomicReference<>();
        when(agent.continueConversation(any(), any(), any())).thenAnswer(inv -> {
            liveMemory.set(inv.getArgument(0));
            renderer.set(inv.getArgument(2));
            return conversation;
        });
        doAnswer(inv -> {
            renderer.get().renderOutput(liveMemory.get());
            return null;
        }).when(conversation).say(anyString(), anyMap());
    }

    @AfterEach
    void tearDown() {
        runtime.getScheduledExecutorService().shutdownNow();
        pool.shutdownNow();
    }

    private static ConversationMemorySnapshot snapshot() {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setAgentId(AGENT_ID);
        snapshot.setUserId("user-1");
        snapshot.setAgentVersion(1);
        snapshot.setEnvironment(ENV);
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setRevision(REVISION);
        var step = new ConversationStepSnapshot();
        var workflowRun = new WorkflowRunSnapshot();
        workflowRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "hello", null, new Date(), null, true));
        step.getWorkflows().add(workflowRun);
        snapshot.getConversationSteps().add(step);
        var output = new ConversationOutput();
        output.put("input", "hello");
        snapshot.getConversationOutputs().add(output);
        return snapshot;
    }

    @Test
    @Timeout(60)
    @DisplayName("no stamp on the reply path: none has run when the caller gets the answer, one runs after it")
    @SuppressWarnings("unchecked")
    void stampsAfterTheReplyNotBefore() throws Exception {
        CountDownLatch answered = new CountDownLatch(1);
        AtomicInteger stampsWhenAnswered = new AtomicInteger(-1);
        AtomicInteger storesWhenAnswered = new AtomicInteger(-1);
        var handler = mock(ConversationResponseHandler.class);
        doAnswer(inv -> {
            stampsWhenAnswered.set(stamps.get());
            storesWhenAnswered.set((int) mockingDetails(conversationMemoryStore).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("storeConversationMemorySnapshot")).count());
            answered.countDown();
            return null;
        }).when(handler).onComplete(any());

        conversationService.say(CONVERSATION_ID, false, true, List.of(), new InputData("hello", Map.of()), false, handler);
        ArgumentCaptor<Callable<Void>> turn = ArgumentCaptor.forClass(Callable.class);
        verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), turn.capture());
        turn.getValue().call();

        assertTrue(answered.await(20, TimeUnit.SECONDS), "the turn should have answered");
        assertEquals(1, storesWhenAnswered.get(), "the conversation is written before the answer");
        assertEquals(0, stampsWhenAnswered.get(), "the descriptor is not stamped before the answer");
        verify(descriptorStore, timeout(20_000).times(1)).updateTimeStamp(CONVERSATION_ID);
    }
}
