/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import java.time.ZoneOffset;
import ai.labs.eddi.engine.model.DeploymentFailure;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;
import java.time.Instant;
import java.time.Duration;
import java.time.Clock;
import java.util.Map;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.rest.IRestConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.IDeploymentListener;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.tenancy.QuotaAccountingUnavailableException;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.InMemoryTenantQuotaStore;
import ai.labs.eddi.engine.tenancy.model.AgentSlotReservation;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.ws.rs.InternalServerErrorException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers the {@code maxAgentsPerTenant} gate on the deploy path.
 *
 * <p>
 * Two properties matter most here and are asserted explicitly: the denial must
 * surface as {@link QuotaExceededException} (so the mapper turns it into a 429)
 * rather than being rewrapped as a 500, and it must happen <em>before</em> any
 * work is submitted to the runtime.
 * </p>
 */
@DisplayName("RestAgentAdministration — maxAgentsPerTenant gate")
class RestAgentAdministrationQuotaTest {

    private static final String TENANT = "default";
    private static final String NEW_AGENT = "aabbccddeeff112233445566";

    private IRuntime runtime;
    private IAgentFactory agentFactory;
    private IDeploymentStore deploymentStore;
    private TenantQuotaService tenantQuotaService;
    private RestAgentAdministration admin;

    @BeforeEach
    void setUp() throws Exception {
        runtime = mock(IRuntime.class);
        agentFactory = mock(IAgentFactory.class);
        deploymentStore = mock(IDeploymentStore.class);
        tenantQuotaService = mock(TenantQuotaService.class);

        lenient().when(tenantQuotaService.getDefaultTenantId()).thenReturn(TENANT);
        lenient().when(agentFactory.getAllDeployedAgents(any())).thenReturn(List.of());
        lenient().when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of());
        lenient().when(deploymentStore.readDeploymentInfosFromPrimary(any())).thenCallRealMethod();
        lenient().when(tenantQuotaService.reserveAgentSlot(anyString(), anyString())).thenReturn(AgentSlotReservation.held("slot", Map.of()));
        lenient().when(tenantQuotaService.checkAgentQuota(anyString(), anyInt(), anyInt())).thenReturn(QuotaCheckResult.OK);

        admin = administration(tenantQuotaService);
    }

    private RestAgentAdministration administration(TenantQuotaService quotas) {
        return new RestAgentAdministration(runtime, agentFactory, mock(IAgentStore.class), deploymentStore,
                mock(IConversationMemoryStore.class), mock(IRestConversationStore.class),
                mock(IDocumentDescriptorStore.class), mock(IDeploymentListener.class),
                mock(IScheduleStore.class), quotas, mock(ResourceAccessGuard.class));
    }

    private static DeploymentInfo deployed(String agentId, int version) {
        DeploymentInfo info = new DeploymentInfo();
        info.setAgentId(agentId);
        info.setAgentVersion(version);
        info.setEnvironment(Deployment.Environment.production);
        info.setDeploymentStatus(DeploymentInfo.DeploymentStatus.deployed);
        return info;
    }

    private static IAgent liveAgent(String agentId) {
        IAgent agent = mock(IAgent.class);
        lenient().when(agent.getAgentId()).thenReturn(agentId);
        lenient().when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
        return agent;
    }

    private void denyAt(int expectedCount) {
        when(tenantQuotaService.checkAgentQuota(eq(TENANT), eq(expectedCount), anyInt()))
                .thenReturn(QuotaCheckResult.denied("Agent limit (" + expectedCount + ") reached"));
    }

    @Nested
    @DisplayName("denial")
    class Denial {

        @Test
        @DisplayName("throws QuotaExceededException (not 500) and submits nothing")
        void deniesNewAgent() throws Exception {
            when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of(deployed("agent-a", 1), deployed("agent-b", 1)));
            denyAt(2);

            QuotaExceededException thrown = assertThrows(QuotaExceededException.class,
                    () -> admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false));

            // assertThrows already pins the type: if the gate sat inside deployAgent's
            // try block, catch(Exception) would have rethrown InternalServerErrorException
            // and this would fail — which is exactly the 429-becomes-500 regression.
            assertEquals("Agent limit (2) reached", thrown.getMessage());
            verify(runtime, never()).submitCallable(any(Callable.class), any());
        }

        /**
         * Finding f1-02. A quota store that cannot answer is not a tenant over its
         * limit. Both refuse the deploy, but only one of them is the tenant's fault:
         * answering 429 {@code quota_exceeded} with {@code Retry-After: 60} for an
         * outage tells the operator (and any MCP client driving the deploy) to undeploy
         * an agent that is not the problem, while the dashboard counts the very same
         * request on {@code eddi.tenant.quota.unavailable{type=agent}}. The three gates
         * in {@code ConversationService} already split the two; this one did not.
         */
        @Test
        @DisplayName("an accounting outage throws QuotaAccountingUnavailableException (503), not QuotaExceededException (429)")
        void accountingOutageIsNotReportedAsOverQuota() throws Exception {
            when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of(deployed("agent-a", 1)));
            when(tenantQuotaService.checkAgentQuota(eq(TENANT), eq(1), anyInt()))
                    .thenReturn(QuotaCheckResult.unavailable("Quota accounting unavailable - denying request for safety"));

            QuotaAccountingUnavailableException thrown = assertThrows(QuotaAccountingUnavailableException.class,
                    () -> admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false));

            assertEquals("Quota accounting unavailable - denying request for safety", thrown.getMessage());
            // Still fails closed: nothing is deployed while the store cannot be read.
            verify(runtime, never()).submitCallable(any(Callable.class), any());
        }
    }

    @Nested
    @DisplayName("counting")
    class Counting {

        @Test
        @DisplayName("counts distinct agent ids — two versions of one agent count once")
        void twoVersionsCountOnce() throws Exception {
            when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of(deployed("agent-a", 1), deployed("agent-a", 2)));

            admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false);

            verify(tenantQuotaService).checkAgentQuota(TENANT, 1, 0);
        }

        @Test
        @DisplayName("redeploying an already-counted agent skips the quota entirely")
        void redeployIsFree() throws Exception {
            when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of(deployed(NEW_AGENT, 1)));
            denyAt(1);

            admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 2, true, false);

            verify(tenantQuotaService, never()).checkAgentQuota(anyString(), anyInt(), anyInt());
            verify(runtime).submitCallable(any(Callable.class), any());
        }

        @Test
        @DisplayName("LOOPHOLE: live agents with no deployed row still count")
        void autoDeployFalseAgentsCount() throws Exception {
            // autoDeploy=false never writes a `deployed` row, but the in-memory deploy
            // is unconditional and getLatestReadyAgent serves such agents without
            // consulting the store. Counting rows alone would allow unlimited agents.
            // Build the agent mocks BEFORE the outer when(...), or their own stubbing
            // runs inside it and Mockito reports UnfinishedStubbing.
            List<IAgent> ghosts = List.of(liveAgent("ghost-a"), liveAgent("ghost-b"));
            when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of());
            when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(ghosts);

            admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, false, false);

            verify(tenantQuotaService).checkAgentQuota(TENANT, 2, 0);
        }

        @Test
        @DisplayName("an agent both persisted and live is not double counted")
        void noDoubleCount() throws Exception {
            List<IAgent> live = List.of(liveAgent("agent-a"));
            when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of(deployed("agent-a", 1)));
            when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(live);

            admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false);

            verify(tenantQuotaService).checkAgentQuota(TENANT, 1, 0);
        }

        @Test
        @DisplayName("non-READY agents are not counted")
        void skipsNonReadyAgents() throws Exception {
            IAgent inProgress = mock(IAgent.class);
            lenient().when(inProgress.getAgentId()).thenReturn("pending-a");
            when(inProgress.getDeploymentStatus()).thenReturn(Deployment.Status.IN_PROGRESS);
            List<IAgent> pending = List.of(inProgress);
            when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(pending);

            admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false);

            verify(tenantQuotaService).checkAgentQuota(TENANT, 0, 0);
        }

        @Test
        @DisplayName("rows with a null agent id are skipped")
        void skipsNullAgentIds() throws Exception {
            when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of(deployed(null, 1), deployed("agent-a", 1)));

            admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false);

            verify(tenantQuotaService).checkAgentQuota(TENANT, 1, 0);
        }
    }

    /** The real quota service and store, and a deployment store that records. */
    @Nested
    @DisplayName("concurrent deploys")
    class Concurrent {

        private final Set<String> recorded = ConcurrentHashMap.newKeySet();
        private final List<String> refusals = new CopyOnWriteArrayList<>();
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-06-15T12:30:30Z"));
        private final Clock clock = mock(Clock.class);
        private InMemoryTenantQuotaStore quotaStore;
        private TenantQuotaService quotas;

        @BeforeEach
        void realQuota() throws Exception {
            when(clock.instant()).thenAnswer(call -> now.get());
            when(clock.withZone(any())).thenReturn(clock);
            when(clock.getZone()).thenReturn(ZoneOffset.UTC);
            lenient().when(clock.millis()).thenAnswer(call -> now.get().toEpochMilli());
            quotaStore = spy(new InMemoryTenantQuotaStore(new TenantQuota(TENANT, -1, 1, -1, -1.0, true), clock));
            when(deploymentStore.readDeploymentInfos(any()))
                    .thenAnswer(call -> recorded.stream().map(id -> deployed(id, 1)).toList());
            doAnswer(call -> recorded.add(call.getArgument(1))).when(deploymentStore)
                    .setDeploymentInfo(any(), any(), any(), eq(DeploymentInfo.DeploymentStatus.deployed));
            doAnswer(call -> {
                // As the real factory: asked before the agent is put into service.
                IAgentFactory.DeploymentProcess process = call.getArgument(3);
                DeploymentFailure refusal = process.beforeReady();
                if (refusal != null) {
                    refusals.add(refusal.message());
                }
                process.completed(refusal == null ? Deployment.Status.READY : Deployment.Status.ERROR);
                return null;
            }).when(agentFactory).deployAgent(any(), any(), any(), any());
            quotas = new TenantQuotaService(quotaStore, new SimpleMeterRegistry(), TENANT);
            admin = administration(quotas);
        }

        /** Submitted deployments wait here until the test runs them. */
        private Queue<Callable<?>> holdDeployments() {
            Queue<Callable<?>> pending = new ConcurrentLinkedQueue<>();
            when(runtime.submitCallable(any(Callable.class), any())).thenAnswer(call -> {
                pending.add(call.getArgument(0));
                return new CompletableFuture<>();
            });
            return pending;
        }

        private void deploy(int i) {
            admin.deployAgent(Deployment.Environment.production, agent(i), 1, true, false);
        }

        private void deployNewVersion(int i) {
            admin.deployAgent(Deployment.Environment.production, agent(i), 2, true, false);
        }

        @Test
        @DisplayName("an agent keeps its place when its earlier version is undeployed while the new one loads")
        void earlierVersionUndeployedMeanwhile() throws Exception {
            recorded.add(agent(0));
            Queue<Callable<?>> pending = holdDeployments();
            deployNewVersion(0);
            recorded.remove(agent(0));

            assertThrows(QuotaExceededException.class, () -> deploy(1));
            pending.remove().call();

            assertEquals(Set.of(agent(0)), recorded);
            assertEquals(List.of(), refusals);
            assertTrue(places().isEmpty());
        }

        @Test
        @DisplayName("a new version takes no second place while it loads")
        void newVersionTakesNoSecondPlace() throws Exception {
            limit(2);
            recorded.add(agent(0));
            Queue<Callable<?>> pending = holdDeployments();
            deployNewVersion(0);
            deploy(1);
            pending.remove().call();
            pending.remove().call();

            assertEquals(Set.of(agent(0), agent(1)), recorded);
            assertEquals(List.of(), refusals);
            assertTrue(places().isEmpty());
        }

        @Test
        @DisplayName("deploying an unrecorded agent again while the database still takes no records keeps one place")
        void repeatedAttemptsKeepOnePlace() throws Exception {
            servesUnrecorded();

            deploy(0);
            deploy(0);

            assertEquals(List.of(agent(0)), List.copyOf(places()));
        }

        /** Whether agent 0 serves on this node. */
        private final AtomicBoolean serving = new AtomicBoolean();

        /**
         * Agent 0 serves on this node, but the database did not take its record.
         *
         * @return whether the database takes records, false at first
         */
        private AtomicBoolean servesUnrecorded() throws Exception {
            runDeploymentsInline();
            var recording = new AtomicBoolean();
            IAgent agent = liveAgent(agent(0));
            when(agent.getAgentVersion()).thenReturn(1);
            when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenAnswer(call -> serving.get() ? List.of(agent) : List.of());
            doAnswer(call -> {
                // The factory puts the agent into service before it is recorded.
                serving.set(true);
                if (!recording.get()) {
                    throw new IllegalStateException("database down");
                }
                return recorded.add(call.getArgument(1));
            }).when(deploymentStore).setDeploymentInfo(any(), any(), any(), eq(DeploymentInfo.DeploymentStatus.deployed));
            deploy(0);
            assertEquals(List.of(agent(0)), List.copyOf(places()));
            return recording;
        }

        /** What another node finds reserved. */
        private Collection<String> places() {
            return quotaStore.agentSlots(TENANT).values();
        }

        @Test
        @DisplayName("an agent that serves although its deployment could not be recorded keeps its place, and nothing records it later")
        void servingUnrecordedKeepsItsPlace() throws Exception {
            AtomicBoolean recording = servesUnrecorded();
            // Somebody may have undeployed it on another node since: the record is theirs.
            recording.set(true);

            for (int minute = 0; minute < 30; minute++) {
                now.set(now.get().plus(Duration.ofMinutes(1)));
                quotas.renewHeldAgentSlots();
                admin.unrecordedDeployments.look();
            }

            assertEquals(List.of(agent(0)), List.copyOf(places()), "still kept");
            assertEquals(Set.of(), recorded);
            verify(deploymentStore, times(1)).setDeploymentInfo(any(), any(), any(), any());
            verify(agentFactory, never()).undeployAgent(any(), any(), any());
        }

        @Test
        @DisplayName("a waited deploy answers READY and says that the agent is not recorded and what to do")
        void failureSaysWhatToDo() throws Exception {
            runDeploymentsInline();
            IAgent agent = liveAgent(agent(0));
            when(agent.getAgentVersion()).thenReturn(1);
            when(agentFactory.getAgent(Deployment.Environment.production, agent(0), 1)).thenReturn(null, agent);
            when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(List.of(), List.of(agent));
            doThrow(new IllegalStateException("database down")).when(deploymentStore).setDeploymentInfo(any(), any(), any(), any());

            Map<?, ?> body = (Map<?, ?>) admin.deployAgent(Deployment.Environment.production, agent(0), 1, true, true).getEntity();

            assertEquals("READY", body.get("status"));
            String message = String.valueOf(body.get("error"));
            assertFalse(message.contains("database down"), message);
            assertTrue(message.contains("runs on this server"), message);
            assertTrue(message.contains("could not be recorded"), message);
            assertTrue(message.contains("deploy the agent again, or undeploy it"), message);
        }

        @Test
        @DisplayName("the place is given back once, when the agent is recorded, here or on another node")
        void recordedElsewhere() throws Exception {
            servesUnrecorded();
            recorded.add(agent(0));

            admin.unrecordedDeployments.look();
            admin.unrecordedDeployments.look();

            assertTrue(places().isEmpty(), "counted by its record now");
            verify(quotaStore, times(1)).releaseAgentSlot(any(), any());
        }

        @Test
        @DisplayName("the place is kept while the records cannot be read")
        void unreadableRecordsKeepThePlace() throws Exception {
            servesUnrecorded();
            when(deploymentStore.readDeploymentInfos(any())).thenThrow(new IResourceStore.ResourceStoreException("database down"));

            admin.unrecordedDeployments.look();

            assertEquals(List.of(agent(0)), List.copyOf(places()));
        }

        @Test
        @DisplayName("the place is given back when the agent no longer serves on this node")
        void noLongerServing() throws Exception {
            servesUnrecorded();
            serving.set(false);

            admin.unrecordedDeployments.look();

            assertEquals(Set.of(), recorded);
            assertTrue(places().isEmpty());
        }

        @Test
        @DisplayName("an undeploy gives the place back at once")
        void undeployEndsIt() throws Exception {
            servesUnrecorded();
            doAnswer(call -> {
                serving.set(false);
                return null;
            }).when(agentFactory).undeployAgent(any(), any(), any());

            admin.undeployAgent(Deployment.Environment.production, agent(0), 1, true, false);

            assertTrue(places().isEmpty());
            assertEquals(Set.of(), recorded);
        }

        @Test
        @DisplayName("an undeploy that fails leaves the place with the agent that still serves")
        void failedUndeployKeepsIt() throws Exception {
            servesUnrecorded();
            doThrow(new IllegalStateException("database down")).when(deploymentStore)
                    .setDeploymentInfo(any(), any(), any(), eq(DeploymentInfo.DeploymentStatus.undeployed));

            admin.undeployAgent(Deployment.Environment.production, agent(0), 1, true, false);

            assertEquals(List.of(agent(0)), List.copyOf(places()));
        }

        @Test
        @DisplayName("deploying it again records it, and the next look gives the place back")
        void deployedAgain() throws Exception {
            AtomicBoolean recording = servesUnrecorded();
            recording.set(true);

            deploy(0);
            admin.unrecordedDeployments.look();

            assertEquals(Set.of(agent(0)), recorded);
            assertTrue(places().isEmpty());
        }

        @Test
        @DisplayName("a deployment that takes longer than a reservation lasts keeps its place")
        void longDeploymentKeepsItsPlace() throws Exception {
            Queue<Callable<?>> pending = holdDeployments();
            deploy(0);
            for (int minutes = 0; minutes < 30; minutes += 5) {
                now.set(now.get().plus(Duration.ofMinutes(5)));
                quotas.renewHeldAgentSlots();
            }

            assertThrows(QuotaExceededException.class, () -> deploy(1));
            pending.remove().call();
            assertEquals(Set.of(agent(0)), recorded);

            // Given back: nothing is renewed any more.
            quotas.renewHeldAgentSlots();
            assertEquals(Map.of(), quotaStore.agentSlots(TENANT));
        }

        @Test
        @DisplayName("a deployment whose place lapsed and was taken does not go into service, and says why")
        void lapsedAndTaken() throws Exception {
            Queue<Callable<?>> pending = holdDeployments();
            deploy(0);
            now.set(now.get().plus(Duration.ofMinutes(11)));
            deploy(1);
            Callable<?> late = pending.remove();
            pending.remove().call();

            late.call();

            assertEquals(Set.of(agent(1)), recorded);
            assertEquals(1, refusals.size());
            assertTrue(refusals.getFirst().contains("Undeploy an agent"), refusals.getFirst());
            assertTrue(refusals.getFirst().contains("not put into service"), refusals.getFirst());
            assertEquals(Map.of(), quotaStore.agentSlots(TENANT), "nothing stays reserved");
        }

        @Test
        @DisplayName("a deployment whose place lapsed takes a free one again")
        void lapsedAndFree() throws Exception {
            Queue<Callable<?>> pending = holdDeployments();
            deploy(0);
            now.set(now.get().plus(Duration.ofMinutes(11)));

            pending.remove().call();

            assertEquals(Set.of(agent(0)), recorded);
            assertEquals(List.of(), refusals);
            assertEquals(Map.of(), quotaStore.agentSlots(TENANT));
        }

        @Test
        @DisplayName("a deployment whose place cannot be confirmed does not go into service")
        void placeCannotBeConfirmed() throws Exception {
            Queue<Callable<?>> pending = holdDeployments();
            deploy(0);
            doThrow(new QuotaAccountingUnavailableException("down")).when(quotaStore).renewAgentSlot(any(), any(), any());

            pending.remove().call();

            assertEquals(Set.of(), recorded);
            assertEquals(1, refusals.size());
            assertTrue(refusals.getFirst().contains("Deploy it again"), refusals.getFirst());
        }

        @Test
        @DisplayName("a place given back while the agents are counted does not count beside a newer deployment")
        void releasedPlaceIsNotCounted() throws Exception {
            limit(2);
            Queue<Callable<?>> pending = holdDeployments();
            deploy(0);
            // While agent 1 is judged, agent 0 fails and agent 2 is deployed.
            doAnswer(reserved -> {
                Object earlier = reserved.callRealMethod();
                quotaStore.agentSlots(TENANT).forEach((token, id) -> {
                    if (id.equals(agent(0))) {
                        quotaStore.releaseAgentSlot(TENANT, token);
                    }
                });
                recorded.add(agent(2));
                return earlier;
            }).doCallRealMethod().when(quotaStore).reserveAgentSlot(any(), eq(agent(1)), any(), any());

            deploy(1);

            assertEquals(2, pending.size());
        }

        @Test
        @DisplayName("a deployment recorded while the agents are counted is not missed")
        void recordedWhileCountingIsNotMissed() throws Exception {
            Queue<Callable<?>> pending = holdDeployments();
            deploy(0);
            Callable<?> first = pending.remove();
            // The count for agent 1 is read just before agent 0 is recorded and gives its
            // place back.
            var reads = new AtomicInteger();
            when(deploymentStore.readDeploymentInfos(any())).thenAnswer(call -> {
                List<DeploymentInfo> before = recorded.stream().map(id -> deployed(id, 1)).toList();
                if (reads.incrementAndGet() == 1) {
                    first.call();
                }
                return before;
            });

            assertThrows(QuotaExceededException.class, () -> deploy(1));
            assertEquals(Set.of(agent(0)), recorded);
        }

        private void limit(int maxAgents) {
            quotaStore.setQuota(new TenantQuota(TENANT, -1, maxAgents, -1, -1.0, true));
        }

        private void runDeploymentsInline() {
            when(runtime.submitCallable(any(Callable.class), any())).thenAnswer(call -> {
                try {
                    return CompletableFuture.completedFuture(call.<Callable<?>>getArgument(0).call());
                } catch (Exception e) {
                    return CompletableFuture.failedFuture(e);
                }
            });
        }

        private String agent(int i) {
            return "aabbccddeeff11223344550" + i;
        }

        @Test
        @DisplayName("ten parallel deploys with one free slot: exactly one passes")
        void onlyTheFreeSlotIsTaken() throws Exception {
            // Held back until every request has been judged, as a slow deployment is.
            Queue<Callable<?>> pending = new ConcurrentLinkedQueue<>();
            when(runtime.submitCallable(any(Callable.class), any())).thenAnswer(call -> {
                pending.add(call.getArgument(0));
                return new CompletableFuture<>();
            });
            var start = new CountDownLatch(1);
            var refusals = new ConcurrentLinkedQueue<String>();
            try (var threads = Executors.newFixedThreadPool(10)) {
                for (int i = 0; i < 10; i++) {
                    String id = agent(i);
                    threads.submit(() -> {
                        start.await();
                        try {
                            admin.deployAgent(Deployment.Environment.production, id, 1, true, false);
                        } catch (QuotaExceededException e) {
                            refusals.add(e.getMessage());
                        }
                        return null;
                    });
                }
                start.countDown();
            }
            for (Callable<?> deployment : pending) {
                deployment.call();
            }

            assertEquals(1, recorded.size());
            assertEquals(9, refusals.size());
            assertTrue(refusals.stream().allMatch(reason -> reason.contains("0 of 1")), refusals.toString());
        }

        @Test
        @DisplayName("a recorded deployment gives its reservation back and keeps counting")
        void recordedDeploymentCountsOnce() {
            runDeploymentsInline();
            limit(2);

            admin.deployAgent(Deployment.Environment.production, agent(0), 1, true, false);
            admin.deployAgent(Deployment.Environment.production, agent(1), 1, true, false);
            // Control: a redeploy is free although the limit is reached.
            admin.deployAgent(Deployment.Environment.production, agent(1), 2, true, false);

            var refused = assertThrows(QuotaExceededException.class,
                    () -> admin.deployAgent(Deployment.Environment.production, agent(2), 1, true, false));
            assertTrue(refused.getMessage().contains("2 of 2"), refused.getMessage());
            assertTrue(refused.getMessage().contains("ask an administrator"), refused.getMessage());
        }

        @Test
        @DisplayName("a failed deployment and a refused submit free the slot")
        void failuresFreeTheSlot() throws Exception {
            runDeploymentsInline();
            doThrow(new IllegalStateException("broken workflow")).doAnswer(call -> {
                call.<IAgentFactory.DeploymentProcess>getArgument(3).completed(Deployment.Status.READY);
                return null;
            }).when(agentFactory).deployAgent(any(), any(), any(), any());
            admin.deployAgent(Deployment.Environment.production, agent(0), 1, true, false);

            when(runtime.submitCallable(any(Callable.class), any())).thenThrow(new RejectedExecutionException("shutting down"));
            assertThrows(InternalServerErrorException.class,
                    () -> admin.deployAgent(Deployment.Environment.production, agent(1), 1, true, false));

            reset(runtime);
            runDeploymentsInline();
            admin.deployAgent(Deployment.Environment.production, agent(2), 1, true, false);
            assertEquals(Set.of(agent(2)), recorded);
        }

        @Test
        @DisplayName("without an agent limit nothing is reserved")
        void unlimitedWritesNothing() {
            runDeploymentsInline();
            limit(-1);

            admin.deployAgent(Deployment.Environment.production, agent(0), 1, true, false);

            verify(quotaStore, never()).reserveAgentSlot(any(), any(), any(), any());
        }
    }

    @Nested
    @DisplayName("failure isolation")
    class FailureIsolation {

        @Test
        @DisplayName("a deployment-store error allows the deploy when no agent quota applies")
        void storeErrorWithoutQuotaAllows() throws Exception {
            when(deploymentStore.readDeploymentInfos(any())).thenThrow(new IResourceStore.ResourceStoreException("mongo down"));
            when(tenantQuotaService.agentCountUnavailable(TENANT)).thenReturn(QuotaCheckResult.OK);

            admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false);

            verify(tenantQuotaService, never()).checkAgentQuota(anyString(), anyInt(), anyInt());
            verify(runtime).submitCallable(any(Callable.class), any());
        }

        @Test
        @DisplayName("a deployment-store error refuses the deploy (503) and frees the place when an agent quota is in force")
        void storeErrorWithQuotaFailsClosed() throws Exception {
            when(deploymentStore.readDeploymentInfos(any())).thenThrow(new IResourceStore.ResourceStoreException("mongo down"));
            when(tenantQuotaService.agentCountUnavailable(TENANT))
                    .thenReturn(QuotaCheckResult.unavailable("Quota accounting unavailable - denying request for safety"));

            assertThrows(QuotaAccountingUnavailableException.class,
                    () -> admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false));

            verify(tenantQuotaService).releaseAgentSlot(eq(TENANT), any());
            verify(runtime, never()).submitCallable(any(Callable.class), any());
        }
    }

    @Test
    @DisplayName("an older READY version is counted although a newer version of the same agent failed")
    void olderReadyVersionBehindFailedNewerOneIsCounted() throws Exception {
        IAgent olderReady = liveAgent("agent-transient");
        IAgent newerFailed = mock(IAgent.class);
        lenient().when(newerFailed.getAgentId()).thenReturn("agent-transient");
        lenient().when(newerFailed.getDeploymentStatus()).thenReturn(Deployment.Status.ERROR);
        when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(List.of(newerFailed, olderReady));
        denyAt(1);

        assertThrows(QuotaExceededException.class, () -> admin.deployAgent(Deployment.Environment.production, NEW_AGENT, 1, true, false));
        verify(runtime, never()).submitCallable(any(Callable.class), any());
    }
}
