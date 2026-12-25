/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.rest.IRestConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.IDeploymentListener;
import ai.labs.eddi.engine.runtime.model.DeploymentEvent;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.AgentSlotReservation;

import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Extended tests for {@link RestAgentAdministration} — covers the
 * deploy/undeploy Callable bodies, schedule lifecycle hooks, and error handling
 * paths.
 */
class RestAgentAdministrationExtendedTest {

    private IRuntime runtime;
    private IAgentFactory agentFactory;
    private IDeploymentStore deploymentStore;
    private IConversationMemoryStore conversationMemoryStore;
    private IRestConversationStore restConversationStore;
    private IDocumentDescriptorStore documentDescriptorStore;
    private IDeploymentListener deploymentListener;
    private IScheduleStore scheduleStore;
    private TenantQuotaService tenantQuotaService;
    private RestAgentAdministration admin;

    @BeforeEach
    void setUp() throws Exception {
        runtime = mock(IRuntime.class);
        agentFactory = mock(IAgentFactory.class);
        deploymentStore = mock(IDeploymentStore.class);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        restConversationStore = mock(IRestConversationStore.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        deploymentListener = mock(IDeploymentListener.class);
        scheduleStore = mock(IScheduleStore.class);
        tenantQuotaService = mock(TenantQuotaService.class);
        // Quota gate transparent by default; the gate itself is covered by
        // RestAgentAdministrationQuotaTest.
        lenient().when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of());
        lenient().when(agentFactory.getAllLatestAgents(any())).thenReturn(List.of());
        lenient().when(tenantQuotaService.reserveAgentSlot(any(), any())).thenReturn(AgentSlotReservation.NOT_NEEDED);
        // A deployment succeeds unless a test says otherwise: AgentFactory reports the
        // outcome through the callback (it never throws for a failed deployment).
        lenient().doAnswer(invocation -> {
            var callback = invocation.getArgument(3, IAgentFactory.DeploymentProcess.class);
            if (callback != null) {
                callback.completed(Deployment.Status.READY);
            }
            return null;
        }).when(agentFactory).deployAgent(any(), anyString(), anyInt(), any());
        admin = new RestAgentAdministration(runtime, agentFactory, mock(IAgentStore.class), deploymentStore,
                conversationMemoryStore, restConversationStore, documentDescriptorStore,
                deploymentListener, scheduleStore, tenantQuotaService, mock(ResourceAccessGuard.class));
    }

    /**
     * Helper: captures the Callable submitted to runtime and executes it, then
     * returns a completed future.
     */
    @SuppressWarnings("unchecked")
    private void captureAndExecuteCallable() throws Exception {
        var captor = ArgumentCaptor.forClass(Callable.class);
        verify(runtime).submitCallable(captor.capture(), any());
        captor.getValue().call();
    }

    // ─── Deploy Callable body tests ─────────────────────────

    @Nested
    @DisplayName("Deploy callable body")
    class DeployCallableBody {

        @Test
        @DisplayName("deploys agent and fires READY event when NOT_FOUND")
        void deploysAndFiresEvent() throws Exception {
            // Setup: agent NOT_FOUND → deploy → set to READY
            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of());

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, false);

            // Execute the captured callable
            captureAndExecuteCallable();

            verify(agentFactory).deployAgent(eq(Deployment.Environment.test), eq("agent-1"), eq(1), any());
            verify(deploymentListener).onDeploymentEvent(argThat(event -> event.status() == Deployment.Status.READY));
            verify(scheduleStore).readSchedulesByAgentId("agent-1");
        }

        @Test
        @DisplayName("a deployment that ends in ERROR fires ERROR, never READY, and leaves the schedules alone")
        void failedDeploymentIsNotAnnouncedReady() throws Exception {
            // AgentFactory marks a failed load (or a refused vault grant) ERROR, reports it
            // to the callback and returns normally — it does not throw.
            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            doAnswer(invocation -> {
                invocation.getArgument(3, IAgentFactory.DeploymentProcess.class).completed(Deployment.Status.ERROR);
                return null;
            }).when(agentFactory).deployAgent(any(), anyString(), anyInt(), any());
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, false);
            captureAndExecuteCallable();

            verify(deploymentListener).onDeploymentEvent(argThat(event -> event.status() == Deployment.Status.ERROR));
            verify(deploymentListener, never()).onDeploymentEvent(argThat(event -> event.status() == Deployment.Status.READY));
            verify(scheduleStore, never()).readSchedulesByAgentId(anyString());
            verify(deploymentStore, never()).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("sets deployment info when autoDeploy=true and status becomes READY")
        void setsDeploymentInfoOnAutoDeploy() throws Exception {
            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of());

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, false);

            // Capture and execute — we need to verify the status callback
            var captor = ArgumentCaptor.forClass(Callable.class);
            verify(runtime).submitCallable(captor.capture(), any());

            // Execute the callable — agentFactory.deployAgent will receive a
            // DeploymentProcess
            doAnswer(invocation -> {
                // Simulate the DeploymentProcess callback with READY
                var callback = invocation.getArgument(3, IAgentFactory.DeploymentProcess.class);
                callback.completed(Deployment.Status.READY);
                return null;
            }).when(agentFactory).deployAgent(any(), anyString(), anyInt(), any());

            captor.getValue().call();

            verify(deploymentStore).setDeploymentInfo(
                    eq("test"), eq("agent-1"), eq(1), eq(DeploymentInfo.DeploymentStatus.deployed));
        }

        @Test
        @DisplayName("skips deploy when agent already exists (not NOT_FOUND/ERROR)")
        void skipsDeployWhenAlreadyDeployed() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(agent);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of());

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, false);

            captureAndExecuteCallable();

            // Should NOT call deployAgent since status is READY
            verify(agentFactory, never()).deployAgent(any(), anyString(), anyInt(), any());
            // But should still fire the event
            verify(deploymentListener).onDeploymentEvent(any(DeploymentEvent.class));
            // autoDeploy=true promises the version is deployed again after a restart,
            // also when this node already serves it without a record.
            verify(deploymentStore).setDeploymentInfo("test", "agent-1", 1, DeploymentInfo.DeploymentStatus.deployed);
        }

        @Test
        @DisplayName("an already served version deployed with autoDeploy=false is still not recorded")
        void alreadyServedWithoutAutoDeployIsNotRecorded() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(agent);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of());

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);
            captureAndExecuteCallable();

            verify(deploymentStore, never()).setDeploymentInfo(anyString(), anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("handleDeploymentException fires ERROR event for ServiceException")
        void handlesServiceException() throws Exception {
            // The status lookup is what can throw ServiceException; deployAgent itself
            // reports failures through its callback.
            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenThrow(new ServiceException("Deploy failed"));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);

            var captor = ArgumentCaptor.forClass(Callable.class);
            verify(runtime).submitCallable(captor.capture(), any());

            assertThrows(ServiceException.class, () -> captor.getValue().call());
            verify(deploymentListener).onDeploymentEvent(argThat(event -> event.status() == Deployment.Status.ERROR));
        }

        @Test
        @DisplayName("handleDeploymentException fires ERROR event for an unexpected runtime failure")
        void handlesUnexpectedRuntimeFailure() throws Exception {
            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            doThrow(new IllegalStateException("Deployment locked"))
                    .when(agentFactory).deployAgent(any(), anyString(), anyInt(), any());
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);

            var captor = ArgumentCaptor.forClass(Callable.class);
            verify(runtime).submitCallable(captor.capture(), any());

            assertThrows(IllegalStateException.class, () -> captor.getValue().call());
            verify(deploymentListener).onDeploymentEvent(argThat(event -> event.status() == Deployment.Status.ERROR));
        }
    }

    // ─── Schedule lifecycle hooks ───────────────────────────

    @Nested
    @DisplayName("Schedule lifecycle hooks")
    class ScheduleHooks {

        @Test
        @DisplayName("enableSchedulesForAgent re-enables the schedules the undeploy disabled")
        void enablesDisabledSchedules() throws Exception {
            var schedule = new ScheduleConfiguration();
            schedule.setId("sched-1");
            schedule.setName("Daily task");
            schedule.setEnabled(false);
            schedule.setDisabledReason(ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
            schedule.setNextFire(Instant.now());
            schedule.setEnvironment("test");

            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(schedule));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);

            captureAndExecuteCallable();

            verify(scheduleStore).setScheduleEnabled(eq("sched-1"), eq(true), any(Instant.class));
        }

        @Test
        @DisplayName("enableSchedulesForAgent uses now() when nextFire is null")
        void usesNowWhenNextFireNull() throws Exception {
            var schedule = new ScheduleConfiguration();
            schedule.setId("sched-2");
            schedule.setName("Weekly task");
            schedule.setEnabled(false);
            schedule.setDisabledReason(ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
            schedule.setNextFire(null);
            schedule.setEnvironment("test");

            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(schedule));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);

            captureAndExecuteCallable();

            verify(scheduleStore).setScheduleEnabled(eq("sched-2"), eq(true), any(Instant.class));
        }

        @Test
        @DisplayName("a deploy to test leaves the production schedules an undeploy disabled as they are")
        void deployElsewhereLeavesOtherEnvironmentsSchedules() throws Exception {
            var unset = undeployDisabled("sched-prod-unset", null);
            var blank = undeployDisabled("sched-prod-blank", " ");
            var named = undeployDisabled("sched-prod-named", "production");
            var unknown = undeployDisabled("sched-prod-unknown", "staging");
            var test = undeployDisabled("sched-test", "TEST");

            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(unset, blank, named, unknown, test));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);
            captureAndExecuteCallable();

            // An environment a schedule does not name, or names wrongly, is production:
            // the same reading the fire uses.
            verify(scheduleStore).setScheduleEnabled(eq("sched-test"), eq(true), any(Instant.class));
            for (String production : List.of("sched-prod-unset", "sched-prod-blank", "sched-prod-named", "sched-prod-unknown")) {
                verify(scheduleStore, never()).setScheduleEnabled(eq(production), anyBoolean(), any());
                verify(scheduleStore, never()).setScheduleEnabled(eq(production), anyBoolean(), any(), any());
            }
        }

        @Test
        @DisplayName("a deploy does not re-arm a one-shot that fired while the agent was undeployed")
        void deployLeavesSpentOneShotDisabled() throws Exception {
            var spent = undeployDisabled("sched-spent", "test");
            spent.setNextFire(null);
            spent.setLastFired(Instant.now().minusSeconds(60));

            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(spent));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);
            captureAndExecuteCallable();

            verify(scheduleStore, never()).setScheduleEnabled(anyString(), eq(true), any());
            verify(scheduleStore, never()).setScheduleEnabled(anyString(), eq(true), any(), any());
        }

        private ScheduleConfiguration undeployDisabled(String id, String environment) {
            var schedule = new ScheduleConfiguration();
            schedule.setId(id);
            schedule.setName(id);
            schedule.setEnabled(false);
            schedule.setDisabledReason(ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
            schedule.setNextFire(Instant.now());
            schedule.setEnvironment(environment);
            return schedule;
        }

        @Test
        @DisplayName("a redeploy leaves a user-disabled (or access-revoked) schedule disabled")
        void leavesUserDisabledSchedulesAlone() throws Exception {
            var userDisabled = new ScheduleConfiguration();
            userDisabled.setId("sched-user");
            userDisabled.setEnabled(false);
            var revoked = new ScheduleConfiguration();
            revoked.setId("sched-revoked");
            revoked.setEnabled(false);
            revoked.setDisabledReason(ScheduleConfiguration.DISABLED_ACCESS_REVOKED);

            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(userDisabled, revoked));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);
            captureAndExecuteCallable();

            verify(scheduleStore, never()).setScheduleEnabled(anyString(), eq(true), any());
            verify(scheduleStore, never()).setScheduleEnabled(anyString(), eq(true), any(), any());
        }

        @Test
        @DisplayName("enableSchedulesForAgent skips already-enabled schedules")
        void skipsAlreadyEnabled() throws Exception {
            var schedule = new ScheduleConfiguration();
            schedule.setId("sched-3");
            schedule.setEnabled(true);

            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(schedule));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);

            captureAndExecuteCallable();

            verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
        }

        @Test
        @DisplayName("enableSchedulesForAgent handles exception gracefully")
        void enableHandlesException() throws Exception {
            when(agentFactory.getAgent(any(), eq("agent-1"), eq(1))).thenReturn(null);
            when(scheduleStore.readSchedulesByAgentId("agent-1"))
                    .thenThrow(new RuntimeException("Schedule DB error"));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            admin.deployAgent(Deployment.Environment.test, "agent-1", 1, false, false);

            // Should not throw — non-fatal
            assertDoesNotThrow(() -> captureAndExecuteCallable());
        }
    }

    // ─── Undeploy Callable body ─────────────────────────────

    @Nested
    @DisplayName("Undeploy callable body")
    class UndeployCallableBody {

        @Test
        @DisplayName("undeploy sets deployment status to undeployed and disables schedules")
        void undeploysAndDisablesSchedules() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount("agent-1", 1)).thenReturn(0L);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            var schedule = new ScheduleConfiguration();
            schedule.setId("sched-1");
            schedule.setName("Task");
            schedule.setEnabled(true);
            schedule.setEnvironment("test");
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(schedule));

            admin.undeployAgent(Deployment.Environment.test, "agent-1", 1, false, false);

            captureAndExecuteCallable();

            verify(agentFactory).undeployAgent(Deployment.Environment.test, "agent-1", 1);
            verify(deploymentStore).setDeploymentInfo("test", "agent-1", 1,
                    DeploymentInfo.DeploymentStatus.undeployed);
            verify(scheduleStore).setScheduleEnabled("sched-1", false, null, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
        }

        @Test
        @DisplayName("undeploying from test leaves the agent's production schedules running")
        void undeployElsewhereLeavesOtherEnvironmentsSchedules() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount("agent-1", 1)).thenReturn(0L);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            var unset = enabledSchedule("sched-prod-unset", null);
            var named = enabledSchedule("sched-prod-named", "production");
            var test = enabledSchedule("sched-test", "test");
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(unset, named, test));

            admin.undeployAgent(Deployment.Environment.test, "agent-1", 1, false, false);
            captureAndExecuteCallable();

            verify(scheduleStore).setScheduleEnabled("sched-test", false, null, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
            verify(scheduleStore, never()).setScheduleEnabled(eq("sched-prod-unset"), anyBoolean(), any(), any());
            verify(scheduleStore, never()).setScheduleEnabled(eq("sched-prod-named"), anyBoolean(), any(), any());
        }

        private ScheduleConfiguration enabledSchedule(String id, String environment) {
            var schedule = new ScheduleConfiguration();
            schedule.setId(id);
            schedule.setName(id);
            schedule.setEnabled(true);
            schedule.setEnvironment(environment);
            return schedule;
        }

        @Test
        @DisplayName("undeploy leaves HITL approval timeouts armed")
        void undeployKeepsHitlTimeoutsArmed() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount("agent-1", 1)).thenReturn(0L);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));
            var timeout = new ScheduleConfiguration();
            timeout.setId("hitl-1");
            timeout.setEnabled(true);
            timeout.setEnvironment("test");
            timeout.setMetadata(HitlSchedules.timeoutMetadata("AUTO_REJECT", HitlSchedules.SURFACE_REGULAR, "conv-1", "1"));
            when(scheduleStore.readSchedulesByAgentId("agent-1")).thenReturn(List.of(timeout));

            admin.undeployAgent(Deployment.Environment.test, "agent-1", 1, false, false);
            captureAndExecuteCallable();

            verify(scheduleStore, never()).setScheduleEnabled(eq("hitl-1"), eq(false), any(), any());
        }

        @Test
        @DisplayName("undeploy handles generic exception with ISE")
        void handlesGenericException() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount("agent-1", 1)).thenReturn(0L);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));
            doThrow(new RuntimeException("Unexpected"))
                    .when(agentFactory).undeployAgent(any(), anyString(), anyInt());

            admin.undeployAgent(Deployment.Environment.test, "agent-1", 1, false, false);

            var captor = ArgumentCaptor.forClass(Callable.class);
            verify(runtime).submitCallable(captor.capture(), any());

            assertThrows(InternalServerErrorException.class, () -> captor.getValue().call());
        }
    }

    // ─── Deploy interrupted path ────────────────────────────

    @Nested
    @DisplayName("Deploy interrupted path")
    class DeployInterruptedPath {

        @Test
        @DisplayName("should include error when future is interrupted")
        void interruptedPath() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.IN_PROGRESS);
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);

            @SuppressWarnings("unchecked")
            Future<Void> interruptedFuture = mock(Future.class);
            when(interruptedFuture.get(anyLong(), any(TimeUnit.class)))
                    .thenThrow(new InterruptedException("interrupted"));
            when(runtime.submitCallable(any(Callable.class), any())).thenReturn(interruptedFuture);

            Response response = admin.deployAgent(
                    Deployment.Environment.test, "agent-1", 1, true, true);

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("Deployment was interrupted", body.get("error"));

            // Verify thread interrupt flag was set
            assertTrue(Thread.currentThread().isInterrupted());
            // Clear the interrupt flag
            Thread.interrupted();
        }
    }
}
