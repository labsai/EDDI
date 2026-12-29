/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.runtime.ConversationQueueRefusedException;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * A turn the coordinator refuses because the conversation already has its
 * maximum of waiting turns is an expected answer (503), not a fault: one line,
 * no stack trace. Any other failure to submit stays an ERROR.
 */
class ConversationServiceTurnRefusalLogTest {

    private static final Environment ENV = Environment.production;
    private static final String AGENT_ID = "gauge-agent-id";
    private static final String CONVERSATION_ID = "gauge-conversation-id";
    private static final String USER_ID = "gauge-user-id";
    private static final int AGENT_TIMEOUT = 30;
    private static final String GAUGE = "eddi_processing_conversation_count";

    private IAgentFactory agentFactory;
    private IConversationMemoryStore conversationMemoryStore;
    private IConversationCoordinator conversationCoordinator;
    private IRuntime runtime;
    private TenantQuotaService tenantQuotaService;
    private SimpleMeterRegistry meterRegistry;

    private ConversationService conversationService;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        agentFactory = mock(IAgentFactory.class);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        conversationCoordinator = mock(IConversationCoordinator.class);
        runtime = mock(IRuntime.class);
        tenantQuotaService = mock(TenantQuotaService.class);
        meterRegistry = new SimpleMeterRegistry();

        var conversationDescriptorStore = mock(IConversationDescriptorStore.class);
        var conversationSetup = mock(IConversationSetup.class);
        var cacheFactory = mock(ICacheFactory.class);
        var conversationStateCache = (ICache<String, ConversationState>) mock(ICache.class);
        var contextLogger = mock(IContextLogger.class);
        var auditLedgerService = mock(AuditLedgerService.class);
        var gdprComplianceService = mock(GdprComplianceService.class);
        var scheduleStore = mock(IScheduleStore.class);
        var agentStore = mock(IAgentStore.class);
        var userMemoryStore = mock(IUserMemoryStore.class);
        var jsonSerialization = mock(IJsonSerialization.class);

        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        when(contextLogger.createLoggingContext(any(), any(), any(), any())).thenReturn(new HashMap<>());
        when(tenantQuotaService.acquireApiCallSlot()).thenReturn(QuotaCheckResult.OK);
        when(auditLedgerService.isEnabled()).thenReturn(false);

        conversationService = new ConversationService(agentFactory, conversationMemoryStore,
                conversationDescriptorStore, userMemoryStore, conversationCoordinator,
                conversationSetup, cacheFactory, runtime, contextLogger, auditLedgerService,
                gdprComplianceService, tenantQuotaService, scheduleStore, agentStore,
                jsonSerialization, meterRegistry,
                ConversationServiceTestFixtures.hitlResumeEvent(), new CallerIdentityContext(null, null), AGENT_TIMEOUT);
    }

    private ConversationMemorySnapshot snapshot() {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setAgentId(AGENT_ID);
        snapshot.setUserId(USER_ID);
        snapshot.setAgentVersion(1);
        snapshot.setEnvironment(ENV);
        snapshot.setConversationState(ConversationState.READY);

        var stepSnapshot = new ConversationStepSnapshot();
        var workflowRun = new WorkflowRunSnapshot();
        workflowRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "hello", null, new Date(), null, true));
        stepSnapshot.getWorkflows().add(workflowRun);
        snapshot.getConversationSteps().add(stepSnapshot);
        var output = new ConversationOutput();
        output.put("input", "hello");
        snapshot.getConversationOutputs().add(output);
        return snapshot;
    }

    private void stubHealthySay() throws Exception {
        IAgent agent = mock(IAgent.class);
        IConversation conversation = mock(IConversation.class);

        when(conversationMemoryStore.loadConversationMemorySnapshot(CONVERSATION_ID)).thenReturn(snapshot());
        when(conversationMemoryStore.getConversationState(CONVERSATION_ID)).thenReturn(ConversationState.READY);
        when(agentFactory.getAgent(ENV, AGENT_ID, 1)).thenReturn(agent);
        when(agent.continueConversation(any(), any(), any())).thenReturn(conversation);
        when(conversation.isEnded()).thenReturn(false);
    }

    private void say() throws Exception {
        conversationService.say(ENV, AGENT_ID, CONVERSATION_ID, false, false, List.of(),
                new InputData("hello", Map.of()), false, mock(ConversationResponseHandler.class));
    }

    private List<LogRecord> logsOfARefusedSay(RuntimeException refusal) throws Exception {
        stubHealthySay();
        doThrow(refusal).when(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
        List<LogRecord> records = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        // logging.properties turns ai.labs.eddi OFF for plain unit tests: open it.
        Logger julLogger = Logger.getLogger(ConversationService.class.getName());
        Level previous = julLogger.getLevel();
        julLogger.setLevel(Level.ALL);
        julLogger.addHandler(handler);
        try {
            assertThrows(refusal.getClass(), this::say);
        } finally {
            julLogger.removeHandler(handler);
            julLogger.setLevel(previous);
        }
        return records.stream().filter(r -> r.getLevel().intValue() >= Level.WARNING.intValue()).toList();
    }

    @Test
    @DisplayName("a coordinator refusal, logged where it is made, adds no line here")
    void aCoordinatorRefusalIsNotLoggedAgain() throws Exception {
        var logged = logsOfARefusedSay(new ConversationQueueRefusedException("Conversation x already has 20 turns waiting"));

        assertEquals(List.of(), logged);
    }

    @Test
    @DisplayName("a refusal nobody has logged is one WARN line without a stack trace")
    void anyOtherRefusalIsOneWarnLine() throws Exception {
        var logged = logsOfARefusedSay(new RejectedExecutionException("the account is being erased"));

        assertEquals(1, logged.size(), logged.toString());
        assertEquals("WARN", logged.getFirst().getLevel().getName());
        assertNull(logged.getFirst().getThrown());
    }

    @Test
    @DisplayName("any other failure to submit stays an ERROR with its stack trace")
    void arealFailureStaysAnError() throws Exception {
        var logged = logsOfARefusedSay(new IllegalStateException("broken"));

        assertEquals("ERROR", logged.getFirst().getLevel().getName());
        assertNotNull(logged.getFirst().getThrown());
    }
}
