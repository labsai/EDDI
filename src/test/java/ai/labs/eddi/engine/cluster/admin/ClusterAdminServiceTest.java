/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.cluster.admin;

import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.internal.TurnIdempotencyService;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.ClusterPresence;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.ISharedKv;
import ai.labs.eddi.engine.cluster.ISharedStateFactory;
import ai.labs.eddi.engine.cluster.NatsConnectionManager;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import ai.labs.eddi.engine.cluster.events.JetStreamEventBus;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.KvLeaseManager.ForceRelease;
import ai.labs.eddi.engine.cluster.lease.KvLeaseManager.ForceReleaseOutcome;
import ai.labs.eddi.engine.cluster.lease.KvLeaseManager.LeaseSnapshot;
import ai.labs.eddi.engine.cluster.lease.LeaseInfo;
import ai.labs.eddi.engine.cluster.lease.NatsLeaseManager;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.ClusterAdminModels.ActionResult;
import ai.labs.eddi.engine.model.ClusterAdminModels.BulkResult;
import ai.labs.eddi.engine.model.ClusterAdminModels.BucketView;
import ai.labs.eddi.engine.model.ClusterAdminModels.ClusterNode;
import ai.labs.eddi.engine.model.ClusterAdminModels.ClusterOverview;
import ai.labs.eddi.engine.model.ClusterAdminModels.DeadLetterPage;
import ai.labs.eddi.engine.model.ClusterAdminModels.DeadLetterSummary;
import ai.labs.eddi.engine.model.ClusterAdminModels.Diagnosis;
import ai.labs.eddi.engine.model.ClusterAdminModels.LeasePage;
import ai.labs.eddi.engine.model.ClusterAdminModels.LeaseView;
import ai.labs.eddi.engine.model.ClusterAdminModels.NatsView;
import ai.labs.eddi.engine.model.ClusterAdminModels.PeerView;
import ai.labs.eddi.engine.model.ClusterAdminModels.StreamView;
import ai.labs.eddi.engine.model.DeadLetterEntry;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.engine.runtime.IAgentDeploymentManagement;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.internal.ClusterConversationCoordinator;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import ai.labs.eddi.engine.cluster.LocalSharedStateFactory;
import ai.labs.eddi.engine.model.ClusterAdminModels.ItemOutcome;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@DisplayName("ClusterAdminService")
class ClusterAdminServiceTest {

    /**
     * Reset per test: the first test of a fresh JVM can start many seconds after
     * class loading.
     */
    private static long NOW;

    private ClusterConfig config;
    private ClusterActivityLog activity;
    private ClusterWatcher watcher;
    private ClusterConversationCoordinator coordinator;
    private IConversationLeaseManager leaseManager;
    private IClusterRpc rpc;
    private NatsConnectionManager connections;
    private ClusterPresence presence;
    private NatsLeaseManager natsLeases;
    private JetStreamEventBus eventBus;
    private IConversationMemoryStore memoryStore;
    private IConversationService conversationService;
    private IAgentDeploymentManagement deployments;
    private AuditLedgerService audit;
    private ClusterAdminService service;
    /**
     * One shared bucket per test: two services built on it are two nodes of one
     * cluster.
     */
    private LocalSharedStateFactory shared;
    private final List<Map<String, Object>> members = new ArrayList<>();
    /**
     * How long ago this node saw each member's record change, on its own clock; a
     * member not listed has a fresh record, a negative age is unknown.
     */
    private final Map<String, Long> heartbeatAges = new HashMap<>();

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T value) {
        Instance<T> instance = mock(Instance.class);
        when(instance.get()).thenReturn(value);
        when(instance.isResolvable()).thenReturn(value != null);
        return instance;
    }

    private static Map<String, Object> member(String node, String boot, long updatedAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("node", node);
        m.put("boot", boot);
        m.put("updatedAt", updatedAt);
        m.put("startedAt", NOW - 60_000);
        m.put("leasesHeld", 1);
        return m;
    }

    @BeforeEach
    void setUp() {
        NOW = System.currentTimeMillis();
        config = ClusterConfig.defaults().withMessagingType("nats");
        activity = mock(ClusterActivityLog.class);
        watcher = mock(ClusterWatcher.class);
        when(watcher.goneNodes()).thenReturn(Map.of());
        coordinator = mock(ClusterConversationCoordinator.class);
        leaseManager = mock(IConversationLeaseManager.class);
        rpc = mock(IClusterRpc.class);
        connections = mock(NatsConnectionManager.class);
        when(connections.node()).thenReturn(new NodeIdentity("n1", "b1"));
        when(connections.isConnected()).thenReturn(true);
        when(connections.status()).thenReturn(NatsConnectionManager.Status.CONNECTED);
        presence = mock(ClusterPresence.class);
        members.clear();
        members.add(member("n1", "b1", NOW));
        members.add(member("n2", "b2", NOW));
        members.add(member("n3", "b3", NOW));
        when(presence.members()).thenAnswer(i -> List.copyOf(members));
        when(presence.currentMembers()).thenAnswer(i -> List.copyOf(members));
        when(presence.selfRecord()).thenAnswer(i -> members.get(0));
        heartbeatAges.clear();
        when(presence.heartbeatAgeMillis(anyString())).thenAnswer(i -> {
            long age = heartbeatAges.getOrDefault(i.<String>getArgument(0), 0L);
            return age < 0 ? OptionalLong.empty() : OptionalLong.of(age);
        });
        natsLeases = mock(NatsLeaseManager.class);
        eventBus = mock(JetStreamEventBus.class);
        memoryStore = mock(IConversationMemoryStore.class);
        conversationService = mock(IConversationService.class);
        deployments = mock(IAgentDeploymentManagement.class);
        audit = mock(AuditLedgerService.class);
        shared = new LocalSharedStateFactory();
        service = newService(config);
    }

    private ClusterAdminService newService(ClusterConfig cfg) {
        ClusterAdminService created = new ClusterAdminService(cfg, activity, watcher, coordinator, leaseManager, rpc, instance(connections),
                instance(presence), instance(natsLeases), instance(eventBus), memoryStore, conversationService, deployments, audit,
                new SimpleMeterRegistry(), shared, instance(null));
        // a replay settles on the thread that delivers the turn's answer
        created.replayCompletions = Runnable::run;
        created.callerIdentityContext = new CallerIdentityContext(null, null);
        return created;
    }

    /**
     * The conversation service answers every replayed turn at once, and the turn
     * commits: the conversation's revision moves past the one read before.
     */
    private void replayedTurnsCommit() throws Exception {
        AtomicLong revision = new AtomicLong(3);
        when(memoryStore.getRevision(anyString())).thenAnswer(i -> revision.get());
        doAnswer(i -> {
            revision.incrementAndGet();
            ConversationResponseHandler handler = i.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("the cluster coordinator is found by its type, not by casting the injected proxy (forwarding used to report 0)")
    void clusterCoordinatorBehindAProxy() {
        IConversationCoordinator proxy = mock(IConversationCoordinator.class);
        when(coordinator.forwardLocalDeadLetters()).thenReturn(3);
        when(rpc.callAll(ClusterAdminService.RPC_FORWARD, Map.of())).thenReturn(Map.of());
        ClusterAdminService behindProxy = new ClusterAdminService(config, activity, watcher, proxy, leaseManager, rpc, instance(connections),
                instance(presence), instance(natsLeases), instance(eventBus), memoryStore, conversationService, deployments, audit,
                new SimpleMeterRegistry(), shared, instance(coordinator));
        assertEquals(3, behindProxy.forwardLocalDeadLetters("a").details().get("total"));
    }

    private static DeadLetterEntry entry(String id, String reason, String node, Map<String, Object> turn) {
        return new DeadLetterEntry(id, "conv-" + id, "boom " + id, NOW - 1000, "{}", turn, reason, node, null);
    }

    private static Map<String, Object> turn(String agent, String input) {
        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("agentId", agent);
        turn.put("agentVersion", 2);
        if (input != null) {
            turn.put("input", input);
        }
        return turn;
    }

    @Nested
    @DisplayName("overview")
    class Overview {

        @Test
        @DisplayName("single node: SINGLE_NODE, one card, no NATS section")
        void singleNode() {
            IConversationCoordinator inMemory = mock(IConversationCoordinator.class);
            when(inMemory.getQueueDepths()).thenReturn(Map.of("c1", 2));
            when(inMemory.getDeadLetters()).thenReturn(List.of());
            ClusterAdminService single = new ClusterAdminService(ClusterConfig.defaults(), activity, watcher, inMemory, leaseManager, rpc,
                    instance(null), instance(null), instance(null), instance(null), memoryStore, conversationService, deployments, audit,
                    new SimpleMeterRegistry(), new LocalSharedStateFactory(), instance(null));
            ClusterOverview overview = single.overview();
            assertEquals("SINGLE_NODE", overview.verdict());
            assertEquals("single-node", overview.mode());
            assertEquals(1, overview.nodes().size());
            assertEquals(2, overview.nodes().get(0).queueDepthTotal());
            assertNull(overview.nats());
        }

        @Test
        @DisplayName("NATS unreachable from this node: DEGRADED with NATS_UNREACHABLE and the degraded-since time")
        void natsUnreachable() {
            when(connections.isConnected()).thenReturn(false);
            when(connections.isDegraded()).thenReturn(true);
            when(connections.unavailableSinceMillis()).thenReturn(NOW - 30_000);
            when(presence.selfRecord()).thenReturn(member("n1", "b1", NOW));
            ClusterOverview overview = service.overview();
            assertEquals("DEGRADED", overview.verdict());
            assertTrue(overview.reasons().contains("NATS_UNREACHABLE"));
            assertEquals(NOW - 30_000, overview.degradedSince());
            assertEquals("local", overview.degradedTurnsPolicy());
            // Cut off, this node cannot tell whether the others still run: unknown, not
            // late.
            assertEquals("UNKNOWN", overview.nodes().stream().filter(n -> n.nodeId().equals("n2")).findFirst().orElseThrow().state());
            assertFalse(overview.reasons().contains("NODE_STALE"));
        }

        @Test
        @DisplayName("this node's card shows its live numbers, not its last published record (dead letters kept while NATS was down)")
        void selfCardIsLive() {
            Map<String, Object> live = member("n1", "b1", NOW);
            live.put("localDeadLetters", 2);
            when(presence.selfRecord()).thenReturn(live);
            ClusterOverview overview = service.overview();
            assertEquals(2, overview.nodes().stream().filter(n -> n.nodeId().equals("n1")).findFirst().orElseThrow().localDeadLetters());
            assertTrue(overview.reasons().contains("LOCAL_DEAD_LETTERS"));
            assertEquals(2, overview.deadLetters().local());
        }

        @Test
        @DisplayName("a node that stopped heartbeating without leaving: DEGRADED, its card is LOST")
        void lostNode() {
            members.removeIf(m -> m.get("node").equals("n3"));
            when(watcher.goneNodes()).thenReturn(Map.of("n3", new ClusterWatcher.GoneNode(member("n3", "b3", NOW - 40_000), NOW, false)));
            ClusterOverview overview = service.overview();
            assertEquals("DEGRADED", overview.verdict());
            assertTrue(overview.reasons().contains("NODE_LOST"));
            assertEquals("LOST", overview.nodes().stream().filter(n -> n.nodeId().equals("n3")).findFirst().orElseThrow().state());
        }

        @Test
        @DisplayName("a node that shut down cleanly is LEFT and does not degrade the verdict")
        void leftNode() {
            members.removeIf(m -> m.get("node").equals("n3"));
            when(watcher.goneNodes()).thenReturn(Map.of("n3", new ClusterWatcher.GoneNode(member("n3", "b3", NOW - 2_000), NOW, true)));
            ClusterOverview overview = service.overview();
            assertEquals("HEALTHY", overview.verdict());
            assertEquals("LEFT", overview.nodes().stream().filter(n -> n.nodeId().equals("n3")).findFirst().orElseThrow().state());
        }

        @Test
        @DisplayName("a member whose heartbeat is late is STALE and degrades the verdict")
        void staleMember() {
            heartbeatAges.put("n2", 25_000L);
            ClusterOverview overview = service.overview();
            assertEquals("DEGRADED", overview.verdict());
            ClusterNode n2 = overview.nodes().stream().filter(n -> n.nodeId().equals("n2")).findFirst().orElseThrow();
            assertEquals("STALE", n2.state());
            assertEquals(25_000L, n2.heartbeatAgeMs());
        }

        @Test
        @DisplayName("OPS-1: a member whose clock runs behind is LIVE while this node sees its record rewritten")
        void skewedMemberIsLive() {
            members.set(1, member("n2", "b2", NOW - 60_000));
            heartbeatAges.put("n2", 3_000L);
            ClusterOverview overview = service.overview();
            assertEquals("HEALTHY", overview.verdict(), String.valueOf(overview.reasons()));
            ClusterNode n2 = overview.nodes().stream().filter(n -> n.nodeId().equals("n2")).findFirst().orElseThrow();
            assertEquals("LIVE", n2.state());
            assertEquals(3_000L, n2.heartbeatAgeMs(), "the age is this node's observation, not the writer's timestamp");
            assertEquals(NOW - 60_000, n2.lastHeartbeat(), "the writer's own timestamp is still shown");
        }

        @Test
        @DisplayName("OPS-1: a member whose age this node cannot tell yet is LIVE, with the age its own timestamp gives")
        void unknownAgeIsLive() {
            members.set(1, member("n2", "b2", NOW - 25_000));
            heartbeatAges.put("n2", -1L);
            ClusterOverview overview = service.overview();
            ClusterNode n2 = overview.nodes().stream().filter(n -> n.nodeId().equals("n2")).findFirst().orElseThrow();
            assertEquals("LIVE", n2.state());
            assertTrue(n2.heartbeatAgeMs() >= 25_000L, String.valueOf(n2.heartbeatAgeMs()));
            assertFalse(overview.reasons().contains("NODE_STALE"));
        }

        private ClusterAdminService withReplicas(boolean offline, boolean current) {
            ClusterAdminService spied = spy(service);
            List<PeerView> peers = List.of(new PeerView("nats-1", true, false, 0, 0L), new PeerView("nats-2", current, offline, 0, null));
            doReturn(new NatsView("CONNECTED", "nats://nats-1:4222", "nats-1", "2.11", "c1", List.of(), 0, 1,
                    List.of(new StreamView("EDDI_EVENTS", "events", 3, 0, 0, 0, 0, 0, "nats-1", peers, List.of())),
                    List.of(new BucketView("EDDI_LEASES", "LEASES", 3, 0, 0, null, "nats-1", peers)), null, null, null)).when(spied)
                    .natsView(any());
            return spied;
        }

        @Test
        @DisplayName("a JetStream peer that is offline makes the verdict PARTITIONED, with NATS_PEER_OFFLINE")
        void offlinePeerIsPartitioned() {
            ClusterOverview overview = withReplicas(true, false).overview();
            assertEquals("PARTITIONED", overview.verdict());
            assertTrue(overview.reasons().contains("NATS_PEER_OFFLINE"));
        }

        @Test
        @DisplayName("a replica that is only behind (not offline) is DEGRADED with NATS_REPLICA_BEHIND, never PARTITIONED")
        void behindReplicaIsDegradedNotPartitioned() {
            ClusterOverview overview = withReplicas(false, false).overview();
            assertEquals("DEGRADED", overview.verdict());
            assertTrue(overview.reasons().contains("NATS_REPLICA_BEHIND"));
            assertFalse(overview.reasons().contains("NATS_PEER_OFFLINE"));
        }

        @Test
        @DisplayName("every replica current: HEALTHY")
        void currentReplicasAreHealthy() {
            assertEquals("HEALTHY", withReplicas(false, true).overview().verdict());
        }

        @Test
        @DisplayName("the HITL recovery leader is marked on its card")
        void hitlLeader() {
            when(leaseManager.peekKey("leader.hitl-recovery")).thenReturn(Optional.of(new LeaseInfo("n2", "b2", 5, NOW)));
            ClusterOverview overview = service.overview();
            assertEquals("n2", overview.hitlLeader());
            assertTrue(overview.nodes().stream().filter(n -> n.nodeId().equals("n2")).findFirst().orElseThrow().hitlLeader());
        }
    }

    @Nested
    @DisplayName("leases")
    class Leases {

        @Test
        @DisplayName("flags a gone holder, a missed renewal and a waiting node; suspicious first; agents read in one call")
        void flags() throws Exception {
            long renewedLongAgo = NOW - 60_000;
            when(natsLeases.snapshot(ClusterAdminService.MAX_LEASE_SCAN)).thenReturn(List.of(
                    new LeaseSnapshot("c.healthy", new LeaseInfo("n2", "b2", 10, NOW - 1_000), NOW - 500, null),
                    new LeaseSnapshot("c.orphan", new LeaseInfo("n9", "b9", 11, NOW - 90_000), renewedLongAgo, "n1"),
                    new LeaseSnapshot("leader.hitl-recovery", new LeaseInfo("n1", "b1", 12, NOW - 5_000), NOW - 100, null)));
            when(memoryStore.loadListingSummaries(anyCollection())).thenReturn(Map.of("orphan",
                    new ConversationListingSummary("orphan", "u", null, ConversationState.IN_PROGRESS, "agent-7", 1, 3)));
            LeasePage page = service.leases(null, false, 100);
            assertEquals(3, page.total());
            assertEquals(1, page.suspicious());
            LeaseView first = page.leases().get(0);
            assertEquals("orphan", first.conversationId());
            assertEquals("agent-7", first.agentId());
            assertEquals("IN_PROGRESS", first.conversationState());
            assertTrue(first.flags().containsAll(List.of("HOLDER_GONE", "NOT_RENEWED", "LONG_RUNNING", "CONTENDED")), first.flags().toString());
            assertEquals("GONE", first.holderStatus());
            verify(memoryStore, times(1)).loadListingSummaries(anyCollection());

            assertEquals(1, service.leases(null, true, 100).leases().size());
            assertEquals(1, service.leases("agent-7", false, 100).leases().size());
            assertEquals("leader", service.leases("hitl", false, 100).leases().get(0).kind());
        }

        @Test
        @DisplayName("D6: consoles polling the lease page share one scan until a force-release on this node")
        void leaseScanIsShared() throws Exception {
            when(natsLeases.snapshot(ClusterAdminService.MAX_LEASE_SCAN)).thenReturn(List.of(
                    new LeaseSnapshot("c.conv1", new LeaseInfo("n2", "b2", 10, NOW - 1_000), NOW - 500, null)));
            when(natsLeases.forceRelease("c.conv1", 10L))
                    .thenReturn(new ForceRelease(ForceReleaseOutcome.RELEASED, new LeaseInfo("n2", "b2", 10, NOW), 10));

            service.leases(null, false, 100);
            service.leases("conv", true, 100);
            service.leases(null, false, 10);
            verify(natsLeases, times(1)).snapshot(ClusterAdminService.MAX_LEASE_SCAN);
            verify(memoryStore, times(1)).loadListingSummaries(anyCollection());

            service.forceRelease("conv1", 10L, "admin-1");
            service.leases(null, false, 100);
            verify(natsLeases, times(2)).snapshot(ClusterAdminService.MAX_LEASE_SCAN);
        }

        @Test
        @DisplayName("D6: a scan that runs while the force-release is in flight is not served afterwards")
        void scanDuringForceReleaseIsDropped() {
            when(natsLeases.snapshot(ClusterAdminService.MAX_LEASE_SCAN)).thenReturn(List.of(
                    new LeaseSnapshot("c.conv1", new LeaseInfo("n2", "b2", 10, NOW - 1_000), NOW - 500, null)));
            when(natsLeases.forceRelease("c.conv1", 10L)).thenAnswer(inv -> {
                service.leases(null, false, 100); // a console refresh racing the release
                return new ForceRelease(ForceReleaseOutcome.RELEASED, new LeaseInfo("n2", "b2", 10, NOW), 10);
            });

            service.forceRelease("conv1", 10L, "admin-1");
            service.leases(null, false, 100);
            verify(natsLeases, times(2)).snapshot(ClusterAdminService.MAX_LEASE_SCAN);
        }

        @Test
        @DisplayName("D6: a scan invalidated while it reads the bucket is returned but not cached")
        void scanInvalidatedMidwayIsNotCached() {
            when(natsLeases.snapshot(ClusterAdminService.MAX_LEASE_SCAN)).thenAnswer(inv -> {
                service.invalidateLeaseScan();
                return List.of(new LeaseSnapshot("c.conv1", new LeaseInfo("n2", "b2", 10, NOW - 1_000), NOW - 500, null));
            });

            assertEquals(1, service.leases(null, false, 100).leases().size());
            service.leases(null, false, 100);
            verify(natsLeases, times(2)).snapshot(ClusterAdminService.MAX_LEASE_SCAN);
        }

        @Test
        @DisplayName("a holder that came back with a new boot is RESTARTED")
        void restartedHolder() {
            when(natsLeases.snapshot(anyInt()))
                    .thenReturn(List.of(new LeaseSnapshot("c.x", new LeaseInfo("n2", "old-boot", 10, NOW), NOW, null)));
            LeaseView v = service.leases(null, false, 10).leases().get(0);
            assertEquals("RESTARTED", v.holderStatus());
            assertTrue(v.flags().contains("HOLDER_RESTARTED"));
        }

        @Test
        @DisplayName("a single node has no leases to list")
        void singleNodeEmpty() {
            assertEquals(0, newService(ClusterConfig.defaults()).leases(null, false, 10).total());
        }
    }

    @Nested
    @DisplayName("dead letters")
    class DeadLetters {

        @BeforeEach
        void entries() {
            List<DeadLetterEntry> all = List.of(entry("1", "fenced", "n1", turn("a1", "hello")), entry("2", "failed", "n2", turn("a2", "x")),
                    entry("3", "fenced", "n2", turn("a1", "y")), entry("local-1", "timeout", "n3", turn("a1", "z")));
            when(coordinator.getDeadLetters(anyInt(), any())).thenAnswer(i -> {
                int limit = i.getArgument(0);
                String after = i.getArgument(1);
                int start = 0;
                if (after != null) {
                    for (int k = 0; k < all.size(); k++) {
                        if (all.get(k).id().equals(after)) {
                            start = k + 1;
                        }
                    }
                }
                return all.subList(Math.min(start, all.size()), Math.min(all.size(), start + limit));
            });
        }

        @Test
        @DisplayName("filters by reason and node, and pages with a cursor")
        void filtersAndPages() {
            DeadLetterPage fenced = service.deadLetters(50, null, new ClusterAdminService.DeadLetterFilter("fenced", null, null, null, null, null),
                    true);
            assertEquals(List.of("1", "3"), fenced.entries().stream().map(e -> e.id()).toList());
            assertNull(fenced.nextCursor());
            assertEquals("hello", fenced.entries().get(0).input());

            DeadLetterPage byNode = service.deadLetters(1, null, new ClusterAdminService.DeadLetterFilter(null, "n2", null, null, null, null),
                    true);
            assertEquals(List.of("2"), byNode.entries().stream().map(e -> e.id()).toList());
            assertEquals("2", byNode.nextCursor());
            DeadLetterPage next = service.deadLetters(1, byNode.nextCursor(),
                    new ClusterAdminService.DeadLetterFilter(null, "n2", null, null, null, null), true);
            assertEquals(List.of("3"), next.entries().stream().map(e -> e.id()).toList());
            assertTrue(service.deadLetters(50, null, new ClusterAdminService.DeadLetterFilter(null, null, null, null, null, null), true)
                    .entries().stream().anyMatch(e -> e.local()));
        }

        @Test
        @DisplayName("consoles polling the summary share one scan until a replay, discard or forward changes the dead letters")
        void summaryIsSharedUntilChanged() {
            service.deadLetterSummary();
            service.deadLetterSummary();
            verify(coordinator, times(1)).getDeadLetters(anyInt(), isNull());
            when(coordinator.discardDeadLetter("1")).thenReturn(true);
            service.discard(List.of("1"), "a");
            service.deadLetterSummary();
            verify(coordinator, times(2)).getDeadLetters(anyInt(), isNull());
        }

        @Test
        @DisplayName("concurrent summary requests wait for one scan instead of each running their own")
        void concurrentSummariesCoalesce() throws Exception {
            CountDownLatch scanning = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            List<DeadLetterEntry> one = List.of(entry("1", "fenced", "n1", turn("a1", "hello")));
            when(coordinator.getDeadLetters(anyInt(), isNull())).thenAnswer(i -> {
                scanning.countDown();
                release.await(5, TimeUnit.SECONDS);
                return one;
            });
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<DeadLetterSummary> first = pool.submit(() -> service.deadLetterSummary());
                assertTrue(scanning.await(5, TimeUnit.SECONDS));
                Future<DeadLetterSummary> second = pool.submit(() -> service.deadLetterSummary());
                Thread.sleep(100);
                release.countDown();
                assertEquals(1, first.get(5, TimeUnit.SECONDS).total());
                assertEquals(1, second.get(5, TimeUnit.SECONDS).total());
                verify(coordinator, times(1)).getDeadLetters(anyInt(), isNull());
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        @DisplayName("the summary counts by reason, node and agent and never carries input")
        void summaryWithoutInput() {
            DeadLetterSummary summary = service.deadLetterSummary();
            assertEquals(4, summary.total());
            assertEquals(1, summary.local());
            assertEquals(2L, summary.byReason().get("fenced"));
            assertEquals(2L, summary.byNode().get("n2"));
            assertEquals(3L, summary.byAgent().get("a1"));
            assertTrue(summary.recent().stream().allMatch(e -> e.input() == null));
            assertTrue(summary.recent().stream().allMatch(e -> e.error() == null), "an exception message can quote user content");
        }
    }

    @Nested
    @DisplayName("bulk replay and discard")
    class Bulk {

        @Test
        @DisplayName("a replayed turn binds as a background entry point: its platform-plane caller binds no org (plan §8.9)")
        void replayedTurnRunsBound() throws Exception {
            when(coordinator.getDeadLetter("ok")).thenReturn(Optional.of(entry("ok", "fenced", "n1", turn("a1", "hi"))));
            AtomicLong revision = new AtomicLong(3);
            when(memoryStore.getRevision(anyString())).thenAnswer(i -> revision.get());
            AtomicReference<Optional<OrgId>> bound = new AtomicReference<>();
            doAnswer(i -> {
                bound.set(OrgContext.current());
                revision.incrementAndGet();
                ConversationResponseHandler handler = i.getArgument(6);
                handler.onComplete(new SimpleConversationMemorySnapshot());
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            service.replay(List.of("ok"), "admin-1");

            assertEquals(Optional.of(OrgId.DEFAULT), bound.get());
            assertEquals(Optional.empty(), OrgContext.current());
        }

        @Test
        @DisplayName("reports every id's outcome; a secret entry is NOT_REPLAYABLE with its reason; one audit entry for the batch")
        void replayOutcomes() throws Exception {
            Map<String, Object> secret = turn("a1", null);
            secret.put("secretInput", true);
            when(coordinator.getDeadLetter("ok")).thenReturn(Optional.of(entry("ok", "fenced", "n1", turn("a1", "hi"))));
            when(coordinator.getDeadLetter("secret")).thenReturn(Optional.of(entry("secret", "failed", "n1", secret)));
            when(coordinator.getDeadLetter("gone")).thenReturn(Optional.empty());
            when(coordinator.getDeadLetter("busy")).thenReturn(Optional.of(entry("busy", "failed", "n1", turn("a1", "x"))));
            when(coordinator.getDeadLetter("down")).thenThrow(new ClusterUnavailableException("down"));
            replayedTurnsCommit();
            doThrow(new IllegalStateException("conversation ended")).when(conversationService).say(eq("conv-busy"), any(), any(), any(),
                    any(), anyBoolean(), any());

            BulkResult result = service.replay(List.of("ok", "secret", "gone", "busy", "down", "ok"), "admin-1");
            Map<String, String> outcomes = new LinkedHashMap<>();
            result.results().forEach(r -> outcomes.put(r.id(), r.outcome()));
            assertEquals(Map.of("ok", "REPLAYED", "secret", "NOT_REPLAYABLE", "gone", "NOT_FOUND", "busy", "REJECTED", "down", "UNAVAILABLE"),
                    outcomes);
            assertEquals("SECRET_INPUT", result.results().get(1).message());
            assertEquals(1, result.succeeded());
            assertEquals(4, result.failed());

            ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq("conv-ok"), any(), any(), any(), input.capture(), eq(false), any());
            assertEquals("hi", input.getValue().getInput());
            assertEquals("ok", input.getValue().getContext().get("replayOf").getValue());
            assertEquals(ClusterAdminService.replayIdempotencyKey("ok"), input.getValue().getIdempotencyKey(),
                    "every replay of one entry carries the same Idempotency-Key");
            verify(coordinator).replayDeadLetter("ok");
            verify(coordinator, never()).replayDeadLetter("busy");

            ArgumentCaptor<AuditEntry> entry = ArgumentCaptor.forClass(AuditEntry.class);
            verify(audit, times(1)).submit(entry.capture());
            assertEquals(ClusterAdminService.AUDIT_TRAIL, entry.getValue().conversationId());
            assertEquals("admin-1", entry.getValue().userId());
            assertEquals(List.of("deadletters.replay"), entry.getValue().actions());
        }

        @Test
        @DisplayName("a dead letter that recorded the email origin is replayed under the same taint")
        void replayKeepsEmailOrigin() throws Exception {
            Map<String, Object> mailTurn = turn("a1", "hi");
            mailTurn.put("origin", TurnOrigin.EMAIL);
            when(coordinator.getDeadLetter("m")).thenReturn(Optional.of(entry("m", "failed", "n1", mailTurn)));
            replayedTurnsCommit();

            service.replay(List.of("m"), "admin-1");

            ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq("conv-m"), any(), any(), any(), input.capture(), eq(false), any());
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromContext(input.getValue().getContext()));
        }

        @Test
        @DisplayName("a dead letter of an A2A peer's turn is replayed as a peer turn, so it still gets no library; others are not")
        void replayKeepsTheA2aPeerMark() throws Exception {
            Map<String, Object> peerTurn = turn("a1", "hi");
            peerTurn.put(A2AConversations.CONTEXT_PEER, true);
            when(coordinator.getDeadLetter("p")).thenReturn(Optional.of(entry("p", "failed", "n1", peerTurn)));
            when(coordinator.getDeadLetter("o")).thenReturn(Optional.of(entry("o", "failed", "n1", turn("a1", "hi"))));
            replayedTurnsCommit();

            service.replay(List.of("p", "o"), "admin-1");

            ArgumentCaptor<InputData> peer = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq("conv-p"), any(), any(), any(), peer.capture(), eq(false), any());
            assertTrue(A2AConversations.isPeerContext(peer.getValue().getContext()));
            ArgumentCaptor<InputData> other = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq("conv-o"), any(), any(), any(), other.capture(), eq(false), any());
            assertFalse(A2AConversations.isPeerContext(other.getValue().getContext()));
        }

        @Test
        @DisplayName("a dead letter of a turn that ran with credentials withheld is replayed that way; others are not")
        void replayKeepsTheWithholding() throws Exception {
            Map<String, Object> withheldTurn = turn("a1", "hi");
            withheldTurn.put("credentialsWithheld", true);
            when(coordinator.getDeadLetter("w")).thenReturn(Optional.of(entry("w", "failed", "n1", withheldTurn)));
            when(coordinator.getDeadLetter("o")).thenReturn(Optional.of(entry("o", "failed", "n1", turn("a1", "hi"))));
            AtomicLong revision = new AtomicLong(3);
            when(memoryStore.getRevision(anyString())).thenAnswer(i -> revision.get());
            Map<String, Boolean> withheld = new LinkedHashMap<>();
            doAnswer(i -> {
                withheld.put(i.getArgument(0), CallerIdentityContext.isCredentialsWithheld());
                revision.incrementAndGet();
                ConversationResponseHandler handler = i.getArgument(6);
                handler.onComplete(new SimpleConversationMemorySnapshot());
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            service.replay(List.of("w", "o"), "admin-1");

            assertEquals(Map.of("conv-w", true, "conv-o", false), withheld);
        }

        @Test
        @DisplayName("a replayed turn runs with no caller identity, never the replaying administrator's")
        void replayRunsWithoutTheAdministratorsIdentity() throws Exception {
            when(coordinator.getDeadLetter("u1")).thenReturn(Optional.of(entry("u1", "failed", "n1", turn("a1", "hi"))));
            CallerIdentityContext context = new CallerIdentityContext(null, null);
            AtomicReference<CallerIdentity> seen = new AtomicReference<>();
            AtomicReference<Thread> sayThread = new AtomicReference<>();
            doAnswer(i -> {
                seen.set(context.current());
                sayThread.set(Thread.currentThread());
                ConversationResponseHandler handler = i.getArgument(6);
                handler.onComplete(new SimpleConversationMemorySnapshot());
                return null;
            }).when(conversationService).say(eq("conv-u1"), any(), any(), any(), any(), anyBoolean(), any());
            ExecutorService pool = Executors.newSingleThreadExecutor();
            service.replayCompletions = pool;
            // The admin's request: its caller is on this thread, as captureOrCurrent sees
            // it.
            context.bind(new CallerIdentity("admin-token", "admin-1", null, Map.of("crm", "Bearer admin"), true));
            try {
                assertEquals("REPLAYED", service.replayOne("u1").outcome());
            } finally {
                context.clear();
                pool.shutdownNow();
            }

            assertNull(seen.get(), "the user's dead-lettered turn must not run with the admin's token or connection credentials");
            assertNotSame(Thread.currentThread(), sayThread.get(),
                    "submitted off the admin's request thread, where capture() would read the live identity first");
        }

        @Test
        @DisplayName("an interrupted wait still waits for the submission: REPLAYED, claim kept for the settlement, interrupt restored")
        void interruptedWaitKeepsTheReplay() throws Exception {
            when(coordinator.getDeadLetter("i1")).thenReturn(Optional.of(entry("i1", "failed", "n1", turn("a1", "hi"))));
            CountDownLatch submitted = new CountDownLatch(1);
            doAnswer(i -> {
                Thread.sleep(300); // still submitting while the admin's thread is interrupted
                ConversationResponseHandler handler = i.getArgument(6);
                handler.onComplete(new SimpleConversationMemorySnapshot());
                submitted.countDown();
                return null;
            }).when(conversationService).say(eq("conv-i1"), any(), any(), any(), any(), anyBoolean(), any());
            ExecutorService pool = Executors.newSingleThreadExecutor();
            service.replayCompletions = pool;
            ItemOutcome outcome;
            boolean stillInterrupted;
            try {
                Thread.currentThread().interrupt();
                outcome = service.replayOne("i1");
                stillInterrupted = Thread.interrupted(); // also clears it for the rest of the test
            } finally {
                pool.shutdownNow();
            }

            assertEquals("REPLAYED", outcome.outcome(), "an interrupt must not report REJECTED while the turn may still be submitted");
            assertTrue(stillInterrupted, "the interrupt is restored once the outcome is known");
            assertEquals(0, submitted.getCount());
        }

        @Test
        @DisplayName("a replay refused at submission is still reported synchronously")
        void replayRefusalIsReportedThroughTheDispatch() throws Exception {
            when(coordinator.getDeadLetter("x")).thenReturn(Optional.of(entry("x", "failed", "n1", turn("a1", "hi"))));
            doThrow(new IllegalStateException("conversation ended")).when(conversationService).say(eq("conv-x"), any(), any(), any(), any(),
                    anyBoolean(), any());
            ExecutorService pool = Executors.newSingleThreadExecutor();
            service.replayCompletions = pool;
            try {
                ItemOutcome outcome = service.replayOne("x");
                assertEquals("REJECTED", outcome.outcome());
                assertTrue(outcome.message().startsWith("IllegalStateException"), outcome.message());
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        @DisplayName("two administrators replaying one entry at the same moment: the turn runs once, the other is told IN_PROGRESS")
        void concurrentReplayRunsOnce() throws Exception {
            AtomicBoolean present = new AtomicBoolean(true);
            when(coordinator.getDeadLetter("7")).thenAnswer(i -> present.get()
                    ? Optional.of(entry("7", "fenced", "n1", turn("a1", "hi")))
                    : Optional.empty());
            when(coordinator.replayDeadLetter("7")).thenAnswer(i -> {
                present.set(false);
                return true;
            });
            CountDownLatch inSay = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicLong revision = new AtomicLong(3);
            when(memoryStore.getRevision("conv-7")).thenAnswer(i -> revision.get());
            doAnswer(i -> {
                inSay.countDown();
                release.await(5, TimeUnit.SECONDS);
                revision.incrementAndGet();
                ConversationResponseHandler handler = i.getArgument(6);
                handler.onComplete(new SimpleConversationMemorySnapshot());
                return null;
            }).when(conversationService).say(eq("conv-7"), any(), any(), any(), any(), anyBoolean(), any());
            ClusterAdminService other = newService(config);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<ItemOutcome> a = pool.submit(() -> service.replayOne("7"));
                assertTrue(inSay.await(5, TimeUnit.SECONDS));
                ItemOutcome b = pool.submit(() -> other.replayOne("7")).get(5, TimeUnit.SECONDS);
                release.countDown();
                assertEquals("REPLAYED", a.get(5, TimeUnit.SECONDS).outcome());
                assertEquals("IN_PROGRESS", b.outcome());
                // the claim is gone and so is the entry: a late third replay finds nothing to
                // run
                assertEquals("NOT_FOUND", other.replayOne("7").outcome());
                verify(conversationService, times(1)).say(eq("conv-7"), any(), any(), any(), any(), anyBoolean(), any());
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        @DisplayName("a rejected replay keeps the entry and releases the claim, so it can be replayed once the cause is fixed")
        void rejectedReplayCanBeRetried() throws Exception {
            when(coordinator.getDeadLetter("8")).thenReturn(Optional.of(entry("8", "failed", "n1", turn("a1", "x"))));
            replayedTurnsCommit();
            doThrow(new IllegalStateException("conversation ended")).when(conversationService).say(eq("conv-8"), any(),
                    any(), any(), any(), anyBoolean(), any());
            assertEquals("REJECTED", service.replayOne("8").outcome());
            verify(coordinator, never()).replayDeadLetter("8");
            replayedTurnsCommit();
            assertEquals("REPLAYED", service.replayOne("8").outcome());
            verify(coordinator).replayDeadLetter("8");
        }

        @Test
        @DisplayName("A7: a replayed turn that does not commit (skipped, refused, timed out) keeps the entry and frees it for another replay")
        void uncommittedReplayKeepsTheEntry() throws Exception {
            when(coordinator.getDeadLetter("9")).thenReturn(Optional.of(entry("9", "failed", "n1", turn("a1", "x"))));
            when(memoryStore.getRevision("conv-9")).thenReturn(3L);
            doAnswer(i -> {
                // queued, then skipped: e.g. the lease never came, or the node drained
                ConversationResponseHandler handler = i.getArgument(6);
                handler.onSkipped(new SimpleConversationMemorySnapshot());
                return null;
            }).when(conversationService).say(eq("conv-9"), any(), any(), any(), any(), anyBoolean(), any());

            assertEquals("REPLAYED", service.replayOne("9").outcome(), "the turn was submitted");
            verify(coordinator, never()).replayDeadLetter("9");
            // the claim was dropped: the entry can be replayed again
            assertEquals("REPLAYED", service.replayOne("9").outcome());
        }

        @Test
        @DisplayName("A7: while a replayed turn has not answered yet, the entry stays claimed")
        void pendingReplayHoldsTheClaim() throws Exception {
            when(coordinator.getDeadLetter("10")).thenReturn(Optional.of(entry("10", "failed", "n1", turn("a1", "x"))));
            // the turn is queued and has not answered
            assertEquals("REPLAYED", service.replayOne("10").outcome());
            assertEquals("IN_PROGRESS", service.replayOne("10").outcome(), "a second replay must not run it again meanwhile");
            verify(coordinator, never()).replayDeadLetter("10");
        }

        @Test
        @DisplayName("A7: a pending replay renews its shared claim, which would otherwise expire before the turn answers")
        void pendingReplayRenewsItsClaim() throws Exception {
            service.replayClaimRenewMillis = 50;
            when(coordinator.getDeadLetter("11")).thenReturn(Optional.of(entry("11", "failed", "n1", turn("a1", "x"))));
            assertEquals("REPLAYED", service.replayOne("11").outcome());
            var kv = shared.bucket(ClusterAdminService.ADMIN_BUCKET);
            long first = kv.get("replay.11").orElseThrow().revision();
            long deadline = System.currentTimeMillis() + 3000;
            while (kv.get("replay.11").orElseThrow().revision() == first && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(kv.get("replay.11").orElseThrow().revision() > first, "the claim was renewed while the turn ran");
        }

        @Test
        @DisplayName("A7: a replay that settles late does not release a claim a later replay took meanwhile")
        void lateSettlementKeepsALaterClaim() throws Exception {
            AtomicReference<ConversationResponseHandler> handler = new AtomicReference<>();
            when(coordinator.getDeadLetter("12")).thenReturn(Optional.of(entry("12", "failed", "n1", turn("a1", "x"))));
            when(memoryStore.getRevision("conv-12")).thenReturn(3L);
            doAnswer(i -> {
                handler.set(i.getArgument(6));
                return null;
            }).when(conversationService).say(eq("conv-12"), any(), any(), any(), any(), anyBoolean(), any());
            assertEquals("REPLAYED", service.replayOne("12").outcome());
            var kv = shared.bucket(ClusterAdminService.ADMIN_BUCKET);
            // the first claim is gone and another administrator claimed the entry
            kv.delete("replay.12");
            kv.create("replay.12", "other".getBytes(StandardCharsets.UTF_8));

            handler.get().onSkipped(new SimpleConversationMemorySnapshot());

            assertEquals("other", new String(kv.get("replay.12").orElseThrow().value(), StandardCharsets.UTF_8),
                    "the late settlement must leave the later replay's claim alone");
        }

        @Test
        @DisplayName("A7: with idempotency on, a replay skipped as the duplicate of a committed turn deletes the entry")
        void skippedDuplicateOfACommittedTurnDeletesTheEntry() throws Exception {
            TurnIdempotencyService idempotency = mock(TurnIdempotencyService.class);
            when(idempotency.isEnabled()).thenReturn(true);
            ConversationMemorySnapshot stored = new ConversationMemorySnapshot();
            when(memoryStore.loadConversationMemorySnapshot("conv-13")).thenReturn(stored);
            when(idempotency.isRecordedIn(stored, ClusterAdminService.replayIdempotencyKey("13"))).thenReturn(true);
            service.turnIdempotency = idempotency;
            when(coordinator.getDeadLetter("13")).thenReturn(Optional.of(entry("13", "failed", "n1", turn("a1", "x"))));
            doAnswer(i -> {
                // another node committed this replay's key first: this one is answered as a
                // skip
                ConversationResponseHandler h = i.getArgument(6);
                h.onSkipped(new SimpleConversationMemorySnapshot());
                return null;
            }).when(conversationService).say(eq("conv-13"), any(), any(), any(), any(), anyBoolean(), any());

            assertEquals("REPLAYED", service.replayOne("13").outcome());
            verify(coordinator).replayDeadLetter("13");
        }

        @Test
        @DisplayName("A7: the Idempotency-Key of a replay is printable and bounded, whatever the entry id")
        void replayKeyIsBounded() {
            String key = ClusterAdminService.replayIdempotencyKey("x".repeat(200));
            assertTrue(key.length() <= TurnIdempotencyService.MAX_KEY_LENGTH);
            assertEquals(key, ClusterAdminService.replayIdempotencyKey("x".repeat(200)));
            assertEquals("dead-letter-replay:42", ClusterAdminService.replayIdempotencyKey("42"));
        }

        @Test
        @DisplayName("discard reports DISCARDED and NOT_FOUND per id")
        void discardOutcomes() {
            when(coordinator.discardDeadLetter("1")).thenReturn(true);
            when(coordinator.discardDeadLetter("2")).thenReturn(false);
            BulkResult result = service.discard(List.of("1", "2"), "admin-1");
            assertEquals("DISCARDED", result.results().get(0).outcome());
            assertEquals("NOT_FOUND", result.results().get(1).outcome());
            verify(audit).submit(any());
        }

        @Test
        @DisplayName("more than 100 ids, or none, is refused before anything happens")
        void bounded() {
            List<String> many = IntStream.range(0, 101).mapToObj(String::valueOf).toList();
            assertThrows(IllegalArgumentException.class, () -> service.discard(many, "a"));
            assertThrows(IllegalArgumentException.class, () -> service.replay(List.of(), "a"));
            verifyNoInteractions(audit);
        }
    }

    @Nested
    @DisplayName("recovery actions")
    class Actions {

        @Test
        @DisplayName("force-release is audited and recorded with its outcome")
        void forceRelease() {
            when(natsLeases.forceRelease("c.conv1", 42L))
                    .thenReturn(new ForceRelease(ForceReleaseOutcome.RELEASED, new LeaseInfo("n2", "b2", 42, NOW), 42));
            ActionResult result = service.forceRelease("conv1", 42L, "admin-1");
            assertEquals("RELEASED", result.outcome());
            assertEquals("n2", result.details().get("holderNode"));
            verify(audit).submit(argThat(e -> e.actions().equals(List.of("lease.release")) && "admin-1".equals(e.userId())));
            verify(activity).record(eq("admin.lease.release"), anyString(), anyMap(), isNull());
        }

        @Test
        @DisplayName("a renewed lease is reported as RENEWED, not released")
        void renewed() {
            when(natsLeases.forceRelease("c.conv1", 1L))
                    .thenReturn(new ForceRelease(ForceReleaseOutcome.RENEWED, new LeaseInfo("n2", "b2", 5, NOW), 5));
            ActionResult result = service.forceRelease("conv1", 1L, "admin-1");
            assertEquals("RENEWED", result.outcome());
            assertEquals("5", result.details().get("currentRevision"), "tokens travel as strings: a browser would round them");
        }

        @Test
        @DisplayName("cluster actions are refused on a single node")
        void refusedOnSingleNode() {
            ClusterAdminService single = newService(ClusterConfig.defaults());
            var e = assertThrows(ClusterAdminService.ActionRefusedException.class, () -> single.forceRelease("c", null, "a"));
            assertEquals(409, e.status());
            assertThrows(ClusterAdminService.ActionRefusedException.class, () -> single.drain("n1", true, "a"));
            assertThrows(ClusterAdminService.ActionRefusedException.class, () -> single.resyncCaches("a"));
            verifyNoInteractions(audit);
        }

        @Test
        @DisplayName("draining the last node that takes turns is refused")
        void lastNodeNotDrained() {
            drainKey("n2");
            drainKey("n3");
            var e = assertThrows(ClusterAdminService.ActionRefusedException.class, () -> service.drain("n1", true, "a"));
            assertEquals("LAST_NODE", e.code());
            verify(natsLeases, never()).setDraining(anyBoolean());
        }

        private void drainKey(String node) {
            shared.bucket(ClusterAdminService.ADMIN_BUCKET).put(ClusterAdminService.DRAIN_PREFIX + node, new byte[]{1});
        }

        @Test
        @DisplayName("the guard counts drains from the shared drain keys, not from presence records that may be 5 s old")
        void lastNodeGuardDoesNotTrustStalePresence() {
            when(rpc.call(anyString(), eq(ClusterAdminService.RPC_DRAIN), anyMap())).thenReturn(Optional.of(Map.of("draining", true)));
            members.removeIf(m -> m.get("node").equals("n1")); // n1 answers but is not a member: two nodes take turns
            // Another admin drained n2 a moment ago; no presence record says so yet.
            assertEquals("DRAINED", newService(config).drain("n2", true, "admin-b").outcome());
            var e = assertThrows(ClusterAdminService.ActionRefusedException.class, () -> service.drain("n3", true, "admin-a"));
            assertEquals("LAST_NODE", e.code());
        }

        @Test
        @DisplayName("the drain guard reads presence now: a stale cached list cannot make it refuse LAST_NODE, a read error is NATS_UNREACHABLE")
        void drainGuardReadsPresenceNow() {
            when(rpc.call(anyString(), eq(ClusterAdminService.RPC_DRAIN), anyMap())).thenReturn(Optional.of(Map.of("draining", true)));
            // The cached list after a failed read lacks n1 and n3; three nodes are serving.
            Map<String, Object> n2 = members.stream().filter(m -> m.get("node").equals("n2")).findFirst().orElseThrow();
            when(presence.members()).thenReturn(List.of(n2));
            assertEquals("DRAINED", service.drain("n2", true, "a").outcome());

            when(presence.currentMembers()).thenThrow(new ClusterUnavailableException("presence bucket unreadable"));
            var e = assertThrows(ClusterAdminService.ActionRefusedException.class, () -> service.drain("n3", true, "a"));
            assertEquals("NATS_UNREACHABLE", e.code());
            assertEquals(409, e.status());
        }

        @Test
        @DisplayName("two administrators draining the last two nodes at the same moment: exactly one succeeds")
        void concurrentDrainOfTheLastTwoNodes() throws Exception {
            drainKey("n1");
            CountDownLatch inRpc = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(rpc.call(anyString(), eq(ClusterAdminService.RPC_DRAIN), anyMap())).thenAnswer(i -> {
                inRpc.countDown();
                release.await(5, TimeUnit.SECONDS);
                return Optional.of(Map.of("draining", true));
            });
            ClusterAdminService other = newService(config);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<String> a = pool.submit(() -> outcome(() -> service.drain("n2", true, "admin-a")));
                assertTrue(inRpc.await(5, TimeUnit.SECONDS));
                Future<String> b = pool.submit(() -> outcome(() -> other.drain("n3", true, "admin-b")));
                String second = b.get(5, TimeUnit.SECONDS); // decided while the first is still applying
                release.countDown();
                assertEquals("DRAINED", a.get(5, TimeUnit.SECONDS));
                assertEquals("BUSY", second);
                // and once the first finished, the second is refused for the right reason
                assertEquals("LAST_NODE", outcome(() -> other.drain("n3", true, "admin-b")));
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        @DisplayName("OPS-1: a member whose clock runs behind still counts as taking turns: draining the other node is allowed")
        void lastNodeGuardIgnoresWriterClockSkew() {
            when(rpc.call(anyString(), eq(ClusterAdminService.RPC_DRAIN), anyMap())).thenReturn(Optional.of(Map.of("draining", true)));
            drainKey("n1");
            members.set(2, member("n3", "b3", NOW - 60_000)); // n3's wall clock is a minute behind
            heartbeatAges.put("n3", 2_000L); // ... and this node saw its record rewritten 2 s ago
            assertEquals("DRAINED", service.drain("n2", true, "a").outcome());
        }

        @Test
        @DisplayName("OPS-1: a member this node saw rewritten too long ago, or cannot date yet, does not count as taking turns")
        void lastNodeGuardRefusesStaleOrUnknownAge() {
            drainKey("n1");
            heartbeatAges.put("n3", 25_000L);
            assertEquals("LAST_NODE", outcome(() -> service.drain("n2", true, "a")));
            heartbeatAges.put("n3", -1L);
            assertEquals("LAST_NODE", outcome(() -> service.drain("n2", true, "a")));
            verify(rpc, never()).call(anyString(), eq(ClusterAdminService.RPC_DRAIN), anyMap());
        }

        @Test
        @DisplayName("OPS-1: the drained node's own check does not read the other members' clocks either")
        void remoteDrainCheckIgnoresWriterClockSkew() {
            putAdminKey(ClusterAdminService.DRAIN_GATE);
            putAdminKey(ClusterAdminService.DRAIN_PREFIX + "n1");
            members.set(1, member("n2", "b2", NOW - 60_000));
            members.set(2, member("n3", "b3", NOW - 60_000));
            assertNull(service.remoteDrainRefusal());

            heartbeatAges.put("n2", 25_000L);
            heartbeatAges.put("n3", -1L);
            assertTrue(String.valueOf(service.remoteDrainRefusal()).contains("last node"), service.remoteDrainRefusal());
        }

        @Test
        @DisplayName("OPS-9: the drain key written for a decision being applied survives this node's own key sync")
        void drainKeySurvivesSyncWhileGateIsHeld() {
            putAdminKey(ClusterAdminService.DRAIN_GATE);
            putAdminKey(ClusterAdminService.DRAIN_PREFIX + "n1");
            service.syncOwnDrainKey(); // the scheduled sync runs before the drain request arrives
            assertEquals(Map.of("draining", true), service.onDrainRequest(Map.of("drain", true)));
        }

        @Test
        @DisplayName("OPS-9: a leftover drain key of a node that is not draining is removed when no decision is open")
        void leftoverDrainKeyIsRemoved() {
            putAdminKey(ClusterAdminService.DRAIN_PREFIX + "n1");
            service.syncOwnDrainKey();
            assertTrue(shared.bucket(ClusterAdminService.ADMIN_BUCKET).get(ClusterAdminService.DRAIN_PREFIX + "n1").isEmpty());
        }

        @Test
        @DisplayName("OPS-9: a drain key rewritten between the sync's read and its delete is kept (the delete is conditional)")
        void drainKeyRewrittenDuringSyncIsKept() {
            ISharedKv bucket = spy(shared.bucket(ClusterAdminService.ADMIN_BUCKET));
            ISharedStateFactory factory = mock(ISharedStateFactory.class);
            when(factory.bucket(any())).thenReturn(bucket);
            ClusterAdminService node = new ClusterAdminService(config, activity, watcher, coordinator, leaseManager, rpc,
                    instance(connections), instance(presence), instance(natsLeases), instance(eventBus), memoryStore,
                    conversationService, deployments, audit, new SimpleMeterRegistry(), factory, instance(null));
            String key = ClusterAdminService.DRAIN_PREFIX + "n1";
            bucket.put(key, "x".getBytes(StandardCharsets.UTF_8)); // left over from an earlier drain
            doAnswer(i -> {
                // Meanwhile another node decides to drain this one: it opens the gate,
                // writes the key and closes the gate before this sync looks at it.
                bucket.put(key, "1".getBytes(StandardCharsets.UTF_8));
                return Optional.empty();
            }).when(bucket).getConsistent(ClusterAdminService.DRAIN_GATE);
            node.syncOwnDrainKey();
            assertTrue(bucket.get(key).isPresent(), "the fresh key is not deleted at the revision read before it was written");
        }

        @Test
        @DisplayName("OPS-9: a drain applied here while the sync runs keeps its key, although the gate is closed again by then")
        void drainAppliedDuringSyncKeepsTheKey() {
            // The sync reads "not draining"; before it reads the key, a drain request is
            // applied on this node (its own sync rewrites the key) and the deciding node
            // closes the gate after the reply.
            when(natsLeases.isDraining()).thenReturn(false, true);
            putAdminKey(ClusterAdminService.DRAIN_PREFIX + "n1");
            service.syncOwnDrainKey();
            assertTrue(shared.bucket(ClusterAdminService.ADMIN_BUCKET).get(ClusterAdminService.DRAIN_PREFIX + "n1").isPresent(),
                    "a draining node's key is never deleted");
        }

        private String outcome(Supplier<ActionResult> action) {
            try {
                return action.get().outcome();
            } catch (ClusterAdminService.ActionRefusedException e) {
                return e.code();
            }
        }

        private void putAdminKey(String key) {
            shared.bucket(ClusterAdminService.ADMIN_BUCKET).put(key, "x".getBytes(StandardCharsets.UTF_8));
        }

        @Test
        @DisplayName("C4: a drain request received over RPC without an open drain decision is refused and audited")
        void forgedDrainWithoutGateIsRefused() {
            Map<String, Object> reply = service.onDrainRequest(Map.of("drain", true));
            assertNotNull(reply.get("error"));
            verify(natsLeases, never()).setDraining(true);
            ArgumentCaptor<AuditEntry> entry = ArgumentCaptor.forClass(AuditEntry.class);
            verify(audit).submit(entry.capture());
            assertEquals(List.of("node.drain.refused"), entry.getValue().actions());
            verify(activity).record(eq("admin.node.drain.refused"), eq(ClusterActivityLog.WARNING), anyMap(), any());
        }

        @Test
        @DisplayName("C4: a forged broadcast that wrote every drain key drains no node: each one is the last")
        void forgedBroadcastDrainsNoNode() {
            putAdminKey(ClusterAdminService.DRAIN_GATE);
            putAdminKey(ClusterAdminService.DRAIN_PREFIX + "n1");
            putAdminKey(ClusterAdminService.DRAIN_PREFIX + "n2");
            putAdminKey(ClusterAdminService.DRAIN_PREFIX + "n3");
            Map<String, Object> reply = service.onDrainRequest(Map.of("drain", true));
            assertTrue(String.valueOf(reply.get("error")).contains("last node"), String.valueOf(reply));
            verify(natsLeases, never()).setDraining(true);
        }

        @Test
        @DisplayName("C4: a drain decided by an administrator (gate held, key written, others serving) is applied and audited here too")
        void legitimateDrainIsAppliedAndAudited() {
            putAdminKey(ClusterAdminService.DRAIN_GATE);
            putAdminKey(ClusterAdminService.DRAIN_PREFIX + "n1");
            assertEquals(Map.of("draining", true), service.onDrainRequest(Map.of("drain", true)));
            verify(natsLeases).setDraining(true);
            ArgumentCaptor<AuditEntry> entry = ArgumentCaptor.forClass(AuditEntry.class);
            verify(audit).submit(entry.capture());
            assertEquals(List.of("node.drain.applied"), entry.getValue().actions());
            assertEquals(ClusterAdminService.RPC_ACTOR, entry.getValue().userId());
        }

        @Test
        @DisplayName("C4: an undrain request needs no guard: it only puts a node back into service")
        void undrainOverRpcIsApplied() {
            assertEquals(Map.of("draining", false), service.onDrainRequest(Map.of("drain", false)));
            verify(natsLeases).setDraining(false);
        }

        @Test
        @DisplayName("draining this node applies locally; another node is asked over RPC; an unknown node is 404")
        void drainRouting() {
            ActionResult self = service.drain("n1", true, "a");
            assertEquals("DRAINED", self.outcome());
            verify(natsLeases).setDraining(true);
            verify(presence).publishNow();
            assertTrue(shared.bucket(ClusterAdminService.ADMIN_BUCKET).get(ClusterAdminService.DRAIN_PREFIX + "n1").isPresent(),
                    "the key sync run while the drain gate is held keeps the key of the decision");

            when(rpc.call("n2", ClusterAdminService.RPC_DRAIN, Map.of("drain", true))).thenReturn(Optional.of(Map.of("draining", true)));
            assertEquals("DRAINED", service.drain("n2", true, "a").outcome());

            when(rpc.call("n3", ClusterAdminService.RPC_DRAIN, Map.of("drain", false))).thenReturn(Optional.empty());
            var unreachable = assertThrows(ClusterAdminService.ActionRefusedException.class, () -> service.drain("n3", false, "a"));
            assertEquals(409, unreachable.status());

            var missing = assertThrows(ClusterAdminService.ActionRefusedException.class, () -> service.drain("n9", true, "a"));
            assertEquals(404, missing.status());

            // a node that answers with an error did answer: NODE_FAILED, naming the error
            // (n2 is undrained first: with n1 and n2 drained, n3 would be the last node)
            shared.bucket(ClusterAdminService.ADMIN_BUCKET).delete(ClusterAdminService.DRAIN_PREFIX + "n2");
            when(rpc.call("n3", ClusterAdminService.RPC_DRAIN, Map.of("drain", true))).thenReturn(Optional.of(Map.of("error", "handler failed")));
            var failed = assertThrows(ClusterAdminService.ActionRefusedException.class, () -> service.drain("n3", true, "a"));
            assertEquals("NODE_FAILED", failed.code());
            assertTrue(failed.getMessage().contains("handler failed"));
            assertTrue(shared.bucket(ClusterAdminService.ADMIN_BUCKET).get(ClusterAdminService.DRAIN_PREFIX + "n3").isEmpty(),
                    "the drain key of a failed drain is removed again");
        }

        @Test
        @DisplayName("resync asks every node through the event bus; reconcile runs here and on every other node")
        void resyncAndReconcile() {
            when(eventBus.requestResyncAll(anyString())).thenReturn(true);
            assertEquals("DONE", service.resyncCaches("a").outcome());
            verify(eventBus).requestResyncAll(anyString());
            when(rpc.callAll(ClusterAdminService.RPC_RECONCILE, Map.of())).thenReturn(Map.of("n2", Map.of(), "n3", Map.of()));
            ActionResult result = service.reconcileDeployments("a");
            verify(deployments).reconcileNow();
            assertEquals("DONE", result.outcome());
            assertEquals(3, ((List<?>) result.details().get("nodes")).size());
        }

        @Test
        @DisplayName("a resync that only reached the outbox (NATS down) is QUEUED, not DONE — and audited as such")
        void resyncQueuedWhileDisconnected() {
            when(eventBus.requestResyncAll(anyString())).thenReturn(false);
            ActionResult result = service.resyncCaches("a");
            assertEquals("QUEUED", result.outcome());
            assertTrue(result.message().contains("outbox"));
            verify(audit).submit(argThat(e -> "QUEUED".equals(e.output().get("outcome"))));
        }

        @Test
        @DisplayName("a reconcile still running on a node is STARTED and names it — not PARTIAL, it did answer")
        void reconcileStillRunning() {
            when(rpc.callAll(ClusterAdminService.RPC_RECONCILE, Map.of())).thenReturn(Map.of("n2", Map.of(), "n3", Map.of("running", true)));
            ActionResult result = service.reconcileDeployments("a");
            assertEquals("STARTED", result.outcome());
            assertEquals(List.of("n3"), result.details().get("running"));
            assertEquals(List.of(), result.details().get("missing"));
            assertTrue(result.message().contains("still running on [n3]"));
        }

        @Test
        @DisplayName("the reconcile handler answers within its bound: done when the sweep finished, running when it did not")
        void reconcileHandlerAnswersInTime() {
            assertEquals(Map.of("reconciled", true), service.reconcileWithin(Duration.ofSeconds(2)));
            CountDownLatch release = new CountDownLatch(1);
            doAnswer(i -> {
                release.await(5, TimeUnit.SECONDS);
                return null;
            }).when(deployments).reconcileNow();
            try {
                Map<String, Object> reply = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> service.reconcileWithin(Duration.ofMillis(100)));
                assertEquals(Map.of("running", true), reply);
            } finally {
                release.countDown();
            }
        }

        @Test
        @DisplayName("a node that answers a reconcile or forward with an error is PARTIAL and named as failed, not missing")
        void errorRepliesAreFailedNotMissing() {
            when(rpc.callAll(ClusterAdminService.RPC_RECONCILE, Map.of()))
                    .thenReturn(Map.of("n2", Map.of(), "n3", Map.of("error", "sweep failed: store unreachable")));
            ActionResult reconcile = service.reconcileDeployments("a");
            assertEquals("PARTIAL", reconcile.outcome());
            assertEquals(Map.of("n3", "sweep failed: store unreachable"), reconcile.details().get("failed"));
            assertEquals(List.of(), reconcile.details().get("missing"));
            assertTrue(reconcile.message().contains("It failed on [n3]"));
            assertFalse(reconcile.message().contains("did not answer"));
            verify(audit).submit(argThat(e -> e.output().get("failed") instanceof Map<?, ?> m && m.containsKey("n3")));

            // presence does not list the failing node: still PARTIAL, never DONE
            members.removeIf(m -> m.get("node").equals("n3"));
            assertEquals("PARTIAL", service.reconcileDeployments("a").outcome());

            when(coordinator.forwardLocalDeadLetters()).thenReturn(0);
            when(coordinator.localDeadLetterCount()).thenReturn(0);
            when(rpc.callAll(ClusterAdminService.RPC_FORWARD, Map.of()))
                    .thenReturn(Map.of("n2", Map.of("forwarded", 0, "remaining", 0), "n3", Map.of("error", "no handler for admin-forward")));
            ActionResult forward = service.forwardLocalDeadLetters("a");
            assertEquals("PARTIAL", forward.outcome());
            assertEquals(Map.of("n3", "no handler for admin-forward"), forward.details().get("failed"));
            assertFalse(((Map<?, ?>) forward.details().get("perNode")).containsKey("n3"), "a failed node forwarded nothing it can vouch for");
        }

        @Test
        @DisplayName("a drained node rewrites its drain key well inside the bucket TTL, whatever the presence interval")
        void drainKeyRefreshStaysInsideTheTtl() {
            assertEquals(10_000, ClusterAdminService.drainKeyRefreshMillis(Duration.ofSeconds(10)));
            assertEquals(20_000, ClusterAdminService.drainKeyRefreshMillis(Duration.ofSeconds(90)));
            assertTrue(ClusterAdminService.drainKeyRefreshMillis(Duration.ofSeconds(60)) < ClusterAdminService.CLAIM_TTL_SECONDS * 1000);
        }

        @Test
        @DisplayName("a reconcile some members did not answer is PARTIAL and names them")
        void reconcilePartial() {
            when(rpc.callAll(ClusterAdminService.RPC_RECONCILE, Map.of())).thenReturn(Map.of("n2", Map.of()));
            ActionResult result = service.reconcileDeployments("a");
            assertEquals("PARTIAL", result.outcome());
            assertEquals(List.of("n3"), result.details().get("missing"));
            // a reply carrying an error does not count as having run
            when(rpc.callAll(ClusterAdminService.RPC_RECONCILE, Map.of()))
                    .thenReturn(Map.of("n2", Map.of(), "n3", Map.of("error", "no handler for admin-reconcile")));
            assertEquals("PARTIAL", service.reconcileDeployments("a").outcome());
        }

        @Test
        @DisplayName("forwarding that leaves entries local, or misses a node, is PARTIAL")
        void forwardPartial() {
            when(coordinator.forwardLocalDeadLetters()).thenReturn(1);
            when(coordinator.localDeadLetterCount()).thenReturn(2);
            when(rpc.callAll(ClusterAdminService.RPC_FORWARD, Map.of()))
                    .thenReturn(Map.of("n2", Map.of("forwarded", 0, "remaining", 0), "n3", Map.of("forwarded", 0, "remaining", 0)));
            ActionResult stuck = service.forwardLocalDeadLetters("a");
            assertEquals("PARTIAL", stuck.outcome());
            assertTrue(stuck.message().contains("2 are still kept locally"));
            when(coordinator.localDeadLetterCount()).thenReturn(0);
            when(rpc.callAll(ClusterAdminService.RPC_FORWARD, Map.of())).thenReturn(Map.of("n2", Map.of("forwarded", 0, "remaining", 0)));
            ActionResult missing = service.forwardLocalDeadLetters("a");
            assertEquals("PARTIAL", missing.outcome());
            assertEquals(List.of("n3"), missing.details().get("missing"));
        }

        @Test
        @DisplayName("forwarding local dead letters sums every node's count; refused while this node has no NATS")
        void forward() {
            when(coordinator.forwardLocalDeadLetters()).thenReturn(2);
            when(rpc.callAll(ClusterAdminService.RPC_FORWARD, Map.of()))
                    .thenReturn(Map.of("n2", Map.of("forwarded", 3, "remaining", 0), "n3", Map.of("forwarded", 0, "remaining", 0)));
            ActionResult done = service.forwardLocalDeadLetters("a");
            assertEquals(5, done.details().get("total"));
            assertEquals("DONE", done.outcome());
            when(connections.isConnected()).thenReturn(false);
            assertThrows(ClusterAdminService.ActionRefusedException.class, () -> service.forwardLocalDeadLetters("a"));
        }
    }

    @Nested
    @DisplayName("diagnosis")
    class Diagnose {

        @Test
        @DisplayName("an orphaned lease makes the conversation STUCK with FORCE_RELEASE suggested")
        void orphanedLease() throws Exception {
            when(memoryStore.loadListingSummaries(anyCollection())).thenReturn(
                    Map.of("conv1", new ConversationListingSummary("conv1", "u", null, ConversationState.IN_PROGRESS, "agent-1", 3, 4)));
            when(natsLeases.peekSnapshot("c.conv1"))
                    .thenReturn(Optional.of(new LeaseSnapshot("c.conv1", new LeaseInfo("n9", "b9", 7, NOW - 70_000), NOW - 60_000, null)));
            when(rpc.callAll(IClusterRpc.COORDINATOR_STATUS, Map.of())).thenReturn(Map.of("n2", Map.of("queueDepths", Map.of("conv1", 2))));
            when(coordinator.getDeadLettersOf("conv1", 20)).thenReturn(List.of(entry("9", "fenced", "n9", turn("agent-1", "hi"))));
            Diagnosis d = service.diagnose("conv1");
            assertEquals("STUCK", d.verdict());
            assertEquals("agent-1", d.agentId());
            assertEquals(2, d.queuedOn().get("n2"));
            assertTrue(d.findings().stream().anyMatch(f -> f.code().equals("LEASE_ORPHANED") && f.action().equals("FORCE_RELEASE")));
            assertTrue(d.findings().stream().anyMatch(f -> f.code().equals("DEAD_LETTERED") && f.action().equals("REPLAY")));
            assertNull(d.deadLetters().get(0).input(), "the diagnosis is readable by eddi-viewer and must not carry input");
        }

        @Test
        @DisplayName("an unknown conversation is NOT_FOUND")
        void notFound() throws Exception {
            when(memoryStore.loadListingSummaries(anyCollection())).thenReturn(Map.of());
            when(natsLeases.peekSnapshot(anyString())).thenReturn(Optional.empty());
            when(rpc.callAll(anyString(), anyMap())).thenReturn(Map.of());
            when(coordinator.getDeadLettersOf(anyString(), anyInt())).thenReturn(List.of());
            assertEquals("NOT_FOUND", service.diagnose("nope").verdict());
        }

        @Test
        @DisplayName("a live, renewing holder is BUSY with WAIT")
        void running() throws Exception {
            when(memoryStore.loadListingSummaries(anyCollection())).thenReturn(
                    Map.of("conv1", new ConversationListingSummary("conv1", "u", null, ConversationState.IN_PROGRESS, "agent-1", 3, 4)));
            when(natsLeases.peekSnapshot("c.conv1"))
                    .thenReturn(Optional.of(new LeaseSnapshot("c.conv1", new LeaseInfo("n2", "b2", 7, NOW - 2_000), NOW - 1_000, null)));
            when(rpc.callAll(anyString(), anyMap())).thenReturn(Map.of());
            when(coordinator.getDeadLettersOf(anyString(), anyInt())).thenReturn(List.of());
            Diagnosis d = service.diagnose("conv1");
            assertEquals("BUSY", d.verdict());
            assertEquals("WAIT", d.findings().get(0).action());
        }
    }
}
