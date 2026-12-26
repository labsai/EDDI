/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.cluster.admin;

import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.ClusterPresence;
import ai.labs.eddi.engine.cluster.ClusterStartable;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.NatsConnectionManager;
import ai.labs.eddi.engine.cluster.events.JetStreamEventBus;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.KvLeaseManager.ForceRelease;
import ai.labs.eddi.engine.cluster.lease.KvLeaseManager.LeaseSnapshot;
import ai.labs.eddi.engine.cluster.lease.NatsLeaseManager;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.internal.TurnIdempotencyService;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.ClusterAdminModels.AccountView;
import ai.labs.eddi.engine.model.ClusterAdminModels.ActionResult;
import ai.labs.eddi.engine.model.ClusterAdminModels.BucketView;
import ai.labs.eddi.engine.model.ClusterAdminModels.BulkResult;
import ai.labs.eddi.engine.model.ClusterAdminModels.ClusterNode;
import ai.labs.eddi.engine.model.ClusterAdminModels.ClusterOverview;
import ai.labs.eddi.engine.model.ClusterAdminModels.ConsumerView;
import ai.labs.eddi.engine.model.ClusterAdminModels.DeadLetterCounts;
import ai.labs.eddi.engine.model.ClusterAdminModels.DeadLetterPage;
import ai.labs.eddi.engine.model.ClusterAdminModels.DeadLetterSummary;
import ai.labs.eddi.engine.model.ClusterAdminModels.DeadLetterView;
import ai.labs.eddi.engine.model.ClusterAdminModels.Diagnosis;
import ai.labs.eddi.engine.model.ClusterAdminModels.Finding;
import ai.labs.eddi.engine.model.ClusterAdminModels.ItemOutcome;
import ai.labs.eddi.engine.model.ClusterAdminModels.LeaseEpoch;
import ai.labs.eddi.engine.model.ClusterAdminModels.LeasePage;
import ai.labs.eddi.engine.model.ClusterAdminModels.LeaseView;
import ai.labs.eddi.engine.model.ClusterAdminModels.NatsView;
import ai.labs.eddi.engine.model.ClusterAdminModels.PeerView;
import ai.labs.eddi.engine.model.ClusterAdminModels.StreamView;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.DeadLetterEntry;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.runtime.IAgentDeploymentManagement;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.internal.ClusterConversationCoordinator;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.engine.a2a.A2AConversations;
import io.micrometer.core.instrument.MeterRegistry;
import io.nats.client.Connection;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.api.AccountStatistics;
import io.nats.client.api.ClusterInfo;
import io.nats.client.api.ConsumerInfo;
import io.nats.client.api.Replica;
import io.nats.client.api.ServerInfo;
import io.nats.client.api.StreamInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.concurrent.atomic.AtomicReference;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.UUID;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import java.lang.management.ManagementFactory;
import ai.labs.eddi.engine.cluster.ISharedKv;
import ai.labs.eddi.engine.cluster.ISharedStateFactory;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.engine.cluster.SharedBucket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Everything behind the cluster console: the health verdict, the node cards,
 * NATS and JetStream as seen from here, the leases, dead-letter queries and
 * bulk operations, the "why is this conversation stuck?" diagnosis, and the
 * recovery actions.
 * <p>
 * <b>Recovery actions are deliberately few</b> and each one is safe to repeat
 * and safe under concurrency:
 * <ul>
 * <li><b>Force-release a lease</b> — a compare-and-set delete; the fence makes
 * it safe (the next holder's higher token is raised on the conversation before
 * its turn runs, so a still-alive former holder's late write is refused and
 * dead-lettered).</li>
 * <li><b>Resync caches</b> — every node flushes its invalidatable caches and
 * reloads from the database; the same flush a node does by itself after missing
 * events.</li>
 * <li><b>Reconcile deployments</b> — runs the periodic deployment sweep now on
 * every node.</li>
 * <li><b>Drain / undrain a node</b> — the node takes no new leases (turns that
 * reach it are answered 409 + {@code Retry-After}) and reports itself not
 * ready; refused for the last undrained node.</li>
 * <li><b>Forward local dead letters</b> — moves dead letters a node kept while
 * NATS was down into the shared stream (append, then remove; serialised per
 * node).</li>
 * </ul>
 * Each is recorded in the audit ledger (trail {@value #AUDIT_TRAIL}) and on the
 * activity timeline. Nothing here deletes a stream or bucket, changes a fence,
 * or hands a lease to a chosen node — the operations that could lose data or
 * bypass fencing are not offered.
 */
@ApplicationScoped
public class ClusterAdminService implements ClusterStartable {

    private static final Logger LOGGER = Logger.getLogger(ClusterAdminService.class);

    /** The audit trail the recovery actions are recorded in. */
    public static final String AUDIT_TRAIL = "cluster-admin";
    static final String RPC_DRAIN = "admin-drain";
    static final String RPC_RECONCILE = "admin-reconcile";
    static final String RPC_FORWARD = "admin-forward-dead-letters";

    static final int MAX_LEASE_SCAN = 5_000;
    static final int MAX_PAGE = 500;
    static final int MAX_BULK = 100;
    static final int DEAD_LETTER_SCAN_BUDGET = 2_000;
    static final int SUMMARY_SCAN_BUDGET = 5_000;
    private static final long NATS_VIEW_CACHE_MILLIS = 3_000;

    private final ClusterConfig config;
    private final ClusterActivityLog activity;
    private final ClusterWatcher watcher;
    private final IConversationCoordinator coordinator;
    private final IConversationLeaseManager leaseManager;
    private final IClusterRpc rpc;
    private final Instance<NatsConnectionManager> connections;
    private final Instance<ClusterPresence> presence;
    private final Instance<NatsLeaseManager> natsLeases;
    private final Instance<JetStreamEventBus> eventBus;
    private final IConversationMemoryStore memoryStore;
    private final IConversationService conversationService;
    private final IAgentDeploymentManagement deployments;
    private final AuditLedgerService auditLedger;
    private final MeterRegistry meterRegistry;

    private final ISharedStateFactory sharedState;
    private final Instance<ClusterConversationCoordinator> clusterCoordinators;
    private volatile ISharedKv claims;
    /**
     * Replay claims of node-local dead letters ({@code local-…}): those exist on
     * this node only, so a claim in this JVM is the whole cluster's.
     */
    private final Set<String> localReplayClaims = ConcurrentHashMap.newKeySet();
    private volatile NatsView cachedNats;
    private volatile long cachedNatsAt;

    @Inject
    public ClusterAdminService(ClusterConfig config, ClusterActivityLog activity, ClusterWatcher watcher, IConversationCoordinator coordinator,
            IConversationLeaseManager leaseManager, IClusterRpc rpc, Instance<NatsConnectionManager> connections,
            Instance<ClusterPresence> presence, Instance<NatsLeaseManager> natsLeases, Instance<JetStreamEventBus> eventBus,
            IConversationMemoryStore memoryStore, IConversationService conversationService, IAgentDeploymentManagement deployments,
            AuditLedgerService auditLedger, MeterRegistry meterRegistry, ISharedStateFactory sharedState,
            Instance<ClusterConversationCoordinator> clusterCoordinators) {
        this.config = config;
        this.clusterCoordinators = clusterCoordinators;
        this.sharedState = sharedState;
        this.activity = activity;
        this.watcher = watcher;
        this.coordinator = coordinator;
        this.leaseManager = leaseManager;
        this.rpc = rpc;
        this.connections = connections;
        this.presence = presence;
        this.natsLeases = natsLeases;
        this.eventBus = eventBus;
        this.memoryStore = memoryStore;
        this.conversationService = conversationService;
        this.deployments = deployments;
        this.auditLedger = auditLedger;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Publishes this node's draining flag in its presence record, provisions the
     * shared claims bucket, keeps this node's drain key in step, and registers the
     * RPC handlers for the node-addressed operations the actions fan out to.
     */
    @Override
    public void startCluster() {
        presence.get().contribute(() -> Map.of("draining", natsLeases.get().isDraining()));
        NatsConnectionManager manager = connections.get();
        // The drain key lives in a bucket with a TTL: a drained node keeps rewriting
        // it,
        // and a node that is not drained (a restart ends a drain) removes a leftover
        // one.
        // Provisioned at start, not at the first replay or drain: two nodes creating
        // the
        // bucket on first use raced its leader election, and the loser answered
        // UNAVAILABLE (seen live).
        claims();
        manager.onConnected(this::syncOwnDrainKey);
        long every = drainKeyRefreshMillis(config.presenceInterval());
        manager.scheduler().scheduleWithFixedDelay(this::syncOwnDrainKey, every, every, TimeUnit.MILLISECONDS);
        rpc.handle(RPC_DRAIN, this::onDrainRequest);
        rpc.handle(RPC_RECONCILE, request -> {
            Map<String, Object> reply = reconcileWithin(config.natsRequestTimeout().dividedBy(2));
            recordRemoteAction("deployments.reconcile", reply);
            return reply;
        });
        rpc.handle(RPC_FORWARD, request -> {
            Map<String, Object> reply = Map.of("forwarded",
                    clusterCoordinator().map(ClusterConversationCoordinator::forwardLocalDeadLetters).orElse(0), "remaining",
                    clusterCoordinator().map(ClusterConversationCoordinator::localDeadLetterCount).orElse(0));
            recordRemoteAction("deadletters.forward-local", reply);
            return reply;
        });
    }

    /**
     * The actor recorded for an action this node applied on another node's request.
     */
    static final String RPC_ACTOR = "cluster-rpc";

    /**
     * The receiving end of a drain or undrain (C4). The REST side checks the
     * last-node guard before it sends the request, but anything that can publish on
     * the RPC subject reaches this handler directly, a broadcast to every node
     * included. So the drain is checked again here, against the shared admin state:
     * a drain decision must be open (the drain gate is held), this node's own drain
     * key must have been written by it, and at least one other live node must still
     * take turns. A request that fails any of these is refused and changes nothing.
     * A forged broadcast therefore drains no node: either it wrote no drain keys
     * and every node refuses, or it wrote them all and every node is the last one.
     * Applied or refused, the request is written to the audit ledger and the
     * activity timeline of this node.
     */
    Map<String, Object> onDrainRequest(Map<String, Object> request) {
        boolean drain = Boolean.parseBoolean(String.valueOf(request.get("drain")));
        if (drain) {
            String refusal = remoteDrainRefusal();
            if (refusal != null) {
                LOGGER.warnf("Refused a drain request received over RPC: %s", refusal);
                audit("node.drain.refused", RPC_ACTOR, Map.of(), Map.of("reason", refusal));
                activity.record("admin.node.drain.refused", ClusterActivityLog.WARNING, Map.of("actor", RPC_ACTOR, "reason", refusal), null);
                count("node.drain.rpc", "refused");
                return Map.of("error", refusal);
            }
        }
        applyDrainLocally(drain);
        recordRemoteAction(drain ? "node.drain" : "node.undrain", Map.of("draining", drain));
        return Map.of("draining", drain);
    }

    /** Why this node must not drain on a request from another node, or null. */
    String remoteDrainRefusal() {
        String self = connections.get().node().nodeId();
        try {
            ISharedKv kv = claims();
            if (kv.getConsistent(DRAIN_GATE).isEmpty()) {
                return "no drain decision is being applied (the drain gate is not held)";
            }
            Set<String> drained = drainedNodes(kv);
            if (!drained.contains(self)) {
                return "the drain of this node was not recorded";
            }
            long others = presence.get().currentMembers().stream()
                    .filter(m -> !self.equals(String.valueOf(m.get("node"))))
                    .filter(m -> !drained.contains(String.valueOf(m.get("node"))))
                    .filter(m -> heartbeatFresh(String.valueOf(m.get("node"))))
                    .count();
            if (others == 0) {
                return "this is the last node taking turns";
            }
            return null;
        } catch (ClusterUnavailableException e) {
            return "NATS is unreachable: " + e.getMessage();
        }
    }

    /**
     * Whether this node saw {@code node}'s presence record rewritten within two
     * presence intervals, measured on its own clock (OPS-1). A record it cannot
     * date yet does not count: the drain guards refuse rather than count a node
     * that may be gone.
     */
    private boolean heartbeatFresh(String node) {
        OptionalLong age = presence.get().heartbeatAgeMillis(node);
        return age.isPresent() && age.getAsLong() <= 2 * config.presenceInterval().toMillis();
    }

    /**
     * Records an administrative action this node applied on another node's request:
     * the requesting side records its own decision, and this is the trace of what
     * reached, and changed, this node.
     */
    private void recordRemoteAction(String action, Map<String, Object> result) {
        audit(action + ".applied", RPC_ACTOR, Map.of(), result);
        activity.record("admin." + action + ".applied", ClusterActivityLog.INFO, Map.of("actor", RPC_ACTOR), null);
    }

    public boolean isClustered() {
        return config.isNats();
    }

    /**
     * The cluster coordinator, resolved by its own type. Not by testing the
     * injected {@link IConversationCoordinator}: that is the producer's client
     * proxy, never an instance of the concrete class — so the shared dead-letter
     * count, the paging of shared and local entries, the per-conversation lookup
     * and forwarding local dead letters all silently fell back to their single-node
     * paths (seen live: forwarding reported 0 with a local entry waiting).
     */
    private Optional<ClusterConversationCoordinator> clusterCoordinator() {
        if (coordinator instanceof ClusterConversationCoordinator c) {
            return Optional.of(c);
        }
        return isClustered() && clusterCoordinators.isResolvable() ? Optional.of(clusterCoordinators.get()) : Optional.empty();
    }

    // ================================================================ overview

    public ClusterOverview overview() {
        long now = System.currentTimeMillis();
        Map<String, Object> settings = settings();
        if (!isClustered()) {
            ClusterNode single = new ClusterNode("local", null, null, version(), ManagementFactory.getRuntimeMXBean().getStartTime(), now, 0, "LIVE",
                    true, false, false, -1,
                    coordinator.getQueueDepths().size(), 0, coordinator.getQueueDepths().values().stream().mapToInt(Integer::intValue).sum(),
                    coordinator.getDeadLetters().size(), false, null);
            return new ClusterOverview("single-node", "SINGLE_NODE", List.of(), "local", now, config.degradedTurns(), null, List.of(single),
                    null, new DeadLetterCounts(coordinator.getDeadLetters().size(), 0), null, settings);
        }
        NatsConnectionManager manager = connections.get();
        String self = manager.node().nodeId();
        String leader = leaseManager.peekKey(IConversationLeaseManager.LEADER + "hitl-recovery").map(l -> l.node()).orElse(null);
        long interval = config.presenceInterval().toMillis();

        List<ClusterNode> nodes = new ArrayList<>();
        LinkedHashSet<String> reasons = new LinkedHashSet<>();
        boolean connected = manager.isConnected();
        Map<String, Map<String, Object>> members = new TreeMap<>();
        for (Map<String, Object> member : presence.get().members()) {
            members.put(String.valueOf(member.get("node")), member);
        }
        // This node's own card always shows its live numbers, not its last published
        // record: without NATS that record is as old as the outage (and would hide, for
        // one, the dead letters this node is keeping locally meanwhile).
        members.put(self, presence.get().selfRecord());
        for (Map.Entry<String, Map<String, Object>> e : members.entrySet()) {
            Map<String, Object> m = e.getValue();
            long updated = num(m.get("updatedAt"));
            boolean isSelf = self.equals(e.getKey());
            // The age is how long ago this node saw the record rewritten, on its own
            // clock: the writer's updatedAt against this clock misjudges any member
            // whose clock is skewed. A record this node cannot date yet (just
            // (re)connected) is shown with the writer's own timestamp, never judged
            // STALE.
            OptionalLong seen = isSelf ? OptionalLong.of(0) : presence.get().heartbeatAgeMillis(e.getKey());
            long age = seen.orElse(updated > 0 ? Math.max(0, now - updated) : 0);
            boolean late = seen.isPresent() && seen.getAsLong() > 2 * interval;
            // Cut off from NATS, this node only has the records it read last: whether
            // another node is still running is unknown, not "late".
            String state = isSelf ? "LIVE" : !connected ? "UNKNOWN" : late ? "STALE" : "LIVE";
            if ("STALE".equals(state)) {
                reasons.add("NODE_STALE");
            }
            boolean degraded = isSelf ? manager.isDegraded() : Boolean.TRUE.equals(m.get("degraded"));
            boolean draining = isSelf ? natsLeases.get().isDraining() : Boolean.TRUE.equals(m.get("draining"));
            if (!isSelf && degraded) {
                reasons.add("MEMBER_DEGRADED");
            }
            if (draining) {
                reasons.add("NODE_DRAINING");
            }
            int local = (int) num(m.get("localDeadLetters"));
            if (local > 0) {
                reasons.add("LOCAL_DEAD_LETTERS");
            }
            nodes.add(new ClusterNode(e.getKey(), str(m.get("boot")), str(m.get("host")), str(m.get("version")), num(m.get("startedAt")),
                    updated, age, state, isSelf, degraded, draining, isSelf ? manager.rttMillis() : num(m.get("natsRtt")),
                    (int) num(m.get("activeConversations")), (int) num(m.get("leasesHeld")), (int) num(m.get("queueDepthTotal")), local,
                    e.getKey().equals(leader), null));
        }
        for (Map.Entry<String, ClusterWatcher.GoneNode> e : watcher.goneNodes().entrySet()) {
            if (members.containsKey(e.getKey())) {
                continue;
            }
            Map<String, Object> m = e.getValue().lastRecord();
            long updated = num(m.get("updatedAt"));
            if (!e.getValue().clean()) {
                reasons.add("NODE_LOST");
            }
            nodes.add(new ClusterNode(e.getKey(), str(m.get("boot")), str(m.get("host")), str(m.get("version")), num(m.get("startedAt")),
                    updated, updated > 0 ? now - updated : 0, e.getValue().clean() ? "LEFT" : "LOST", false, false, false, -1, 0,
                    (int) num(m.get("leasesHeld")), 0, 0, false, e.getValue().goneAt()));
        }

        NatsView nats = natsView(manager);
        String verdict = "HEALTHY";
        if (!connected) {
            reasons.add(manager.isDegraded() ? "NATS_UNREACHABLE" : "NATS_RECONNECTING");
            verdict = "DEGRADED";
        } else {
            boolean offline = false;
            boolean behind = false;
            for (StreamView s : nats.streams()) {
                for (PeerView p : s.peers()) {
                    offline |= p.offline();
                    behind |= !p.current();
                }
            }
            for (BucketView b : nats.buckets()) {
                for (PeerView p : b.peers()) {
                    offline |= p.offline();
                    behind |= !p.current();
                }
            }
            if (offline) {
                reasons.add("NATS_PEER_OFFLINE");
                verdict = "PARTITIONED";
            } else if (behind) {
                reasons.add("NATS_REPLICA_BEHIND");
            }
            if (!"PARTITIONED".equals(verdict)
                    && (reasons.contains("NODE_LOST") || reasons.contains("NODE_STALE") || reasons.contains("MEMBER_DEGRADED")
                            || reasons.contains("NATS_REPLICA_BEHIND"))) {
                verdict = "DEGRADED";
            }
        }
        long shared = connected ? clusterCoordinator().map(ClusterConversationCoordinator::sharedDeadLetterCount).orElse(0L) : 0L;
        int localDeadLetters = nodes.stream().mapToInt(ClusterNode::localDeadLetters).sum();
        if (shared > 0) {
            reasons.add("DEAD_LETTERS_WAITING");
        }
        long since = manager.unavailableSinceMillis();
        return new ClusterOverview("cluster", verdict, List.copyOf(reasons), self, now, config.degradedTurns(),
                manager.isDegraded() && since > 0 ? since : null, nodes, nats, new DeadLetterCounts(shared, localDeadLetters), leader,
                settings);
    }

    private Map<String, Object> settings() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("messagingType", config.messagingType());
        if (isClustered()) {
            s.put("natsPrefix", config.natsPrefix());
            s.put("natsReplicas", config.natsReplicas());
            s.put("leaseTtlMs", config.leaseTtl().toMillis());
            s.put("leaseHeartbeatMs", config.leaseHeartbeatInterval().toMillis());
            s.put("leaseAcquireTimeoutMs", config.leaseAcquireTimeout().toMillis());
            s.put("degradedGraceMs", config.degradedGrace().toMillis());
            s.put("presenceIntervalMs", config.presenceInterval().toMillis());
            s.put("readinessRequireNats", config.readinessRequireNats());
            s.put("deadLetterMaxAgeMs", config.deadLetterMaxAge().toMillis());
            s.put("deadLetterCaptureInput", config.deadLetterCaptureInput());
        }
        return s;
    }

    private static String version() {
        return Optional.ofNullable(ClusterAdminService.class.getPackage().getImplementationVersion()).orElse("dev");
    }

    // ---------------------------------------------------------------- NATS view

    NatsView natsView(NatsConnectionManager manager) {
        long now = System.currentTimeMillis();
        NatsView cached = cachedNats;
        if (cached != null && now - cachedNatsAt < NATS_VIEW_CACHE_MILLIS) {
            return cached;
        }
        String status = manager.isDegraded() ? "DEGRADED" : manager.status().name();
        if (!manager.isConnected()) {
            return new NatsView(status, null, null, null, null, List.of(), manager.reconnectCount(), -1, List.of(), List.of(), null, null,
                    "NATS is not connected from this node");
        }
        Connection connection;
        try {
            connection = manager.requireConnected();
        } catch (ClusterUnavailableException e) {
            connection = null;
        }
        if (connection == null) {
            return new NatsView(status, null, null, null, null, List.of(), manager.reconnectCount(), -1, List.of(), List.of(), null, null,
                    "NATS is not connected from this node");
        }
        ServerInfo server = connection.getServerInfo();
        List<StreamView> streams = new ArrayList<>();
        List<BucketView> buckets = new ArrayList<>();
        LeaseEpoch epoch = null;
        AccountView account = null;
        String error = null;
        String prefix = config.natsPrefix();
        try {
            JetStreamManagement jsm = manager.jetStreamManagement();
            for (StreamInfo info : jsm.getStreams()) {
                String name = info.getConfiguration().getName();
                List<PeerView> peers = peers(info.getClusterInfo());
                String leader = info.getClusterInfo() == null ? null : info.getClusterInfo().getLeader();
                if (name.startsWith("KV_" + prefix + "_")) {
                    String bucket = name.substring(3);
                    var ttl = info.getConfiguration().getMaxAge();
                    buckets.add(new BucketView(bucket, bucket.substring(prefix.length() + 1), info.getConfiguration().getReplicas(),
                            info.getStreamState().getMsgCount(), info.getStreamState().getByteCount(),
                            ttl == null || ttl.isZero() ? null : ttl.toMillis(), leader, peers));
                    if (bucket.equals(prefix + "_LEASES")) {
                        epoch = new LeaseEpoch(info.getConfiguration().getFirstSequence(),
                                info.getCreateTime() == null ? null : info.getCreateTime().toInstant().toEpochMilli(),
                                info.getStreamState().getLastSequence());
                    }
                } else if (name.startsWith(prefix + "_") || name.equals(config.deadLetterStreamName()) || name.startsWith("OBJ_" + prefix + "_")) {
                    List<ConsumerView> consumers = new ArrayList<>();
                    if (info.getStreamState().getConsumerCount() > 0 && info.getStreamState().getConsumerCount() <= 32) {
                        for (ConsumerInfo ci : jsm.getConsumers(name)) {
                            consumers.add(new ConsumerView(ci.getName(), ci.getNumPending(), ci.getNumAckPending(), ci.getRedelivered()));
                        }
                    }
                    streams.add(new StreamView(name, streamRole(name, prefix), info.getConfiguration().getReplicas(),
                            info.getStreamState().getMsgCount(), info.getStreamState().getByteCount(), info.getStreamState().getFirstSequence(),
                            info.getStreamState().getLastSequence(), info.getStreamState().getConsumerCount(), leader, peers, consumers));
                }
            }
            AccountStatistics stats = jsm.getAccountStatistics();
            account = new AccountView(stats.getMemory(), stats.getStorage(), stats.getStreams(), stats.getConsumers());
        } catch (IOException | JetStreamApiException | RuntimeException e) {
            error = e.getMessage();
            LOGGER.debugf("JetStream view incomplete: %s", e.getMessage());
        }
        streams.sort(Comparator.comparing(StreamView::name));
        buckets.sort(Comparator.comparing(BucketView::name));
        List<String> known = new ArrayList<>();
        for (String url : connection.getServers()) {
            known.add(ClusterConfig.redactUserInfo(url));
        }
        NatsView view = new NatsView(status, ClusterConfig.redactUserInfo(connection.getConnectedUrl()), server.getServerName(),
                server.getVersion(), server.getCluster(), known, manager.reconnectCount(), manager.rttMillis(), streams, buckets, epoch, account,
                error);
        cachedNats = view;
        cachedNatsAt = now;
        return view;
    }

    private String streamRole(String name, String prefix) {
        if (name.equals(prefix + "_EVENTS")) {
            return "events";
        }
        if (name.equals(config.deadLetterStreamName())) {
            return "dead-letters";
        }
        if (name.equals(prefix + "_ACTIVITY")) {
            return "activity";
        }
        if (name.startsWith("OBJ_")) {
            return "archives";
        }
        return "other";
    }

    private static List<PeerView> peers(ClusterInfo cluster) {
        List<PeerView> peers = new ArrayList<>();
        if (cluster == null) {
            return peers;
        }
        if (cluster.getLeader() != null) {
            peers.add(new PeerView(cluster.getLeader(), true, false, 0, 0L));
        }
        if (cluster.getReplicas() != null) {
            for (Replica r : cluster.getReplicas()) {
                peers.add(new PeerView(r.getName(), r.isCurrent(), r.isOffline(), r.getLag(),
                        r.getActive() == null ? null : r.getActive().toMillis()));
            }
        }
        return peers;
    }

    // ================================================================ leases

    /**
     * @param query
     *            substring of the conversation id, key, holder node or agent id
     * @param flaggedOnly
     *            only leases with a suspicious flag
     */
    public LeasePage leases(String query, boolean flaggedOnly, int limit) {
        if (!isClustered()) {
            return new LeasePage(List.of(), 0, 0, false);
        }
        LeaseScan scan = leaseScan();
        List<LeaseSnapshot> snapshots = scan.snapshots();
        boolean truncated = snapshots.size() >= MAX_LEASE_SCAN;
        Map<String, Map<String, Object>> members = membersById();
        long now = System.currentTimeMillis();
        List<LeaseView> views = new ArrayList<>();
        for (LeaseSnapshot s : snapshots) {
            views.add(leaseView(s, members, now, null));
        }
        Map<String, ConversationListingSummary> summaries = scan.summaries();
        List<LeaseView> enriched = new ArrayList<>();
        for (LeaseView v : views) {
            ConversationListingSummary summary = v.conversationId() == null ? null : summaries.get(v.conversationId());
            enriched.add(summary == null ? v : withConversation(v, summary));
        }
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<LeaseView> matching = enriched.stream()
                .filter(v -> q.isEmpty() || contains(v.key(), q) || contains(v.holderNode(), q) || contains(v.agentId(), q))
                .filter(v -> !flaggedOnly || !v.flags().isEmpty())
                .sorted(Comparator.comparing((LeaseView v) -> v.flags().isEmpty()).thenComparing(LeaseView::ageMs, Comparator.reverseOrder()))
                .toList();
        int suspicious = (int) enriched.stream().filter(v -> !v.flags().isEmpty()).count();
        int max = Math.max(1, Math.min(limit <= 0 ? 100 : limit, MAX_PAGE));
        return new LeasePage(matching.size() <= max ? matching : matching.subList(0, max), matching.size(), suspicious, truncated);
    }

    /**
     * How long one scan of the lease bucket is shared (D6). Every open lease page
     * polls every 5 s, and a scan reads up to {@value #MAX_LEASE_SCAN} keys plus
     * the conversation summaries from the bucket's leader, the same NATS server
     * every turn's lease goes through. The consoles of several administrators, and
     * the filters one administrator types, share one scan instead; a force-release
     * on this node drops it at once. The flags and ages are still computed per
     * request.
     */
    static final long LEASE_SCAN_CACHE_MILLIS = 3_000;
    private final Object leaseScanLock = new Object();
    private volatile LeaseScan cachedLeaseScan;
    /**
     * Bumped by every invalidation, so a scan that read the bucket before a
     * force-release completed is returned to its caller but never cached.
     */
    private final AtomicLong leaseScanGeneration = new AtomicLong();

    /** One read of the lease bucket and the summaries of its conversations. */
    private record LeaseScan(List<LeaseSnapshot> snapshots, Map<String, ConversationListingSummary> summaries, long at) {
    }

    private LeaseScan leaseScan() {
        LeaseScan cached = cachedLeaseScan;
        if (cached != null && System.currentTimeMillis() - cached.at() < LEASE_SCAN_CACHE_MILLIS) {
            return cached;
        }
        synchronized (leaseScanLock) {
            // Concurrent callers wait for the one scan instead of each running their own.
            cached = cachedLeaseScan;
            if (cached != null && System.currentTimeMillis() - cached.at() < LEASE_SCAN_CACHE_MILLIS) {
                return cached;
            }
            long generation = leaseScanGeneration.get();
            List<LeaseSnapshot> snapshots = natsLeases.get().snapshot(MAX_LEASE_SCAN);
            // Agents for the conversations, in one read.
            List<String> conversationIds = snapshots.stream().map(LeaseSnapshot::key)
                    .filter(k -> k.startsWith(IConversationLeaseManager.CONVERSATION))
                    .map(k -> k.substring(IConversationLeaseManager.CONVERSATION.length())).toList();
            LeaseScan fresh = new LeaseScan(snapshots, summaries(conversationIds), System.currentTimeMillis());
            if (leaseScanGeneration.get() == generation) {
                cachedLeaseScan = fresh;
            }
            return fresh;
        }
    }

    /** Drops the shared lease scan after this node changed a lease. */
    void invalidateLeaseScan() {
        leaseScanGeneration.incrementAndGet();
        cachedLeaseScan = null;
    }

    private static boolean contains(String value, String q) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(q);
    }

    private Map<String, Map<String, Object>> membersById() {
        Map<String, Map<String, Object>> members = new HashMap<>();
        for (Map<String, Object> m : presence.get().members()) {
            members.put(String.valueOf(m.get("node")), m);
        }
        return members;
    }

    private Map<String, ConversationListingSummary> summaries(List<String> conversationIds) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        try {
            return memoryStore.loadListingSummaries(conversationIds);
        } catch (Exception e) {
            LOGGER.debugf("Conversation summaries unavailable: %s", e.getMessage());
            return Map.of();
        }
    }

    private static LeaseView withConversation(LeaseView v, ConversationListingSummary s) {
        return new LeaseView(v.key(), v.kind(), v.conversationId(), s.agentId(),
                s.conversationState() == null ? null : s.conversationState().name(), v.holderNode(), v.holderBoot(), v.revision(), v.since(),
                v.ageMs(), v.renewedAt(), v.sinceRenewalMs(), v.holderStatus(), v.flags(), v.waitingNode());
    }

    LeaseView leaseView(LeaseSnapshot s, Map<String, Map<String, Object>> members, long now, ConversationListingSummary summary) {
        String key = s.key();
        String kind = key.startsWith(IConversationLeaseManager.CONVERSATION)
                ? "conversation"
                : key.startsWith(IConversationLeaseManager.GROUP) ? "group" : key.startsWith(IConversationLeaseManager.LEADER) ? "leader" : "other";
        String conversationId = "conversation".equals(kind) ? key.substring(IConversationLeaseManager.CONVERSATION.length()) : null;
        Map<String, Object> holder = members.get(s.holder().node());
        String holderStatus = holder == null ? "GONE" : String.valueOf(holder.get("boot")).equals(s.holder().boot()) ? "LIVE" : "RESTARTED";
        List<String> flags = new ArrayList<>();
        if ("GONE".equals(holderStatus)) {
            flags.add("HOLDER_GONE");
        } else if ("RESTARTED".equals(holderStatus)) {
            flags.add("HOLDER_RESTARTED");
        }
        long sinceRenewal = s.renewedAt() > 0 ? Math.max(0, now - s.renewedAt()) : -1;
        if (sinceRenewal > config.leaseHeartbeatInterval().multipliedBy(2).toMillis()) {
            flags.add("NOT_RENEWED");
        }
        long age = s.holder().since() > 0 ? Math.max(0, now - s.holder().since()) : 0;
        if ("conversation".equals(kind) && age > config.leaseAcquireTimeout().toMillis()) {
            flags.add("LONG_RUNNING");
        }
        if (s.waitingNode() != null) {
            flags.add("CONTENDED");
        }
        return new LeaseView(key, kind, conversationId, summary == null ? null : summary.agentId(),
                summary == null || summary.conversationState() == null ? null : summary.conversationState().name(), s.holder().node(),
                s.holder().boot(), s.holder().revision(), s.holder().since(), age, s.renewedAt(), sinceRenewal, holderStatus, flags,
                s.waitingNode());
    }

    // ================================================================ dead letters

    /**
     * One page of entries, oldest first, from the shared stream then node-local
     * ones.
     */
    private List<DeadLetterEntry> page(int limit, String after) {
        Optional<ClusterConversationCoordinator> cluster = clusterCoordinator();
        if (cluster.isPresent()) {
            return cachedBatch(cluster.get(), limit, after);
        }
        List<DeadLetterEntry> all = coordinator.getDeadLetters();
        int start = 0;
        if (after != null) {
            for (int i = 0; i < all.size(); i++) {
                if (after.equals(all.get(i).id())) {
                    start = i + 1;
                    break;
                }
            }
        }
        return all.subList(Math.min(start, all.size()), Math.min(all.size(), start + limit));
    }

    /**
     * How long a page read from the dead-letter stream is reused (D6): a console
     * re-reads its page on every poll, and filters typed into it re-read the same
     * pages. Dropped at once by a replay, discard or forward on this node, like the
     * summary.
     */
    static final long DEAD_LETTER_PAGE_CACHE_MILLIS = 3_000;
    private static final int MAX_CACHED_PAGES = 64;
    private final Map<String, CachedPage> cachedPages = new ConcurrentHashMap<>();

    private record CachedPage(List<DeadLetterEntry> entries, long at, long generation) {
    }

    private List<DeadLetterEntry> cachedBatch(ClusterConversationCoordinator cluster, int limit, String after) {
        String key = limit + "|" + (after == null ? "" : after);
        long generation = summaryGeneration.get();
        long now = System.currentTimeMillis();
        CachedPage cached = cachedPages.get(key);
        if (cached != null && cached.generation() == generation && now - cached.at() < DEAD_LETTER_PAGE_CACHE_MILLIS) {
            return cached.entries();
        }
        List<DeadLetterEntry> entries = cluster.getDeadLetters(limit, after);
        if (cachedPages.size() >= MAX_CACHED_PAGES) {
            cachedPages.entrySet().removeIf(e -> now - e.getValue().at() >= DEAD_LETTER_PAGE_CACHE_MILLIS);
            if (cachedPages.size() >= MAX_CACHED_PAGES) {
                cachedPages.clear();
            }
        }
        cachedPages.put(key, new CachedPage(List.copyOf(entries), now, generation));
        return entries;
    }

    /** Filters for {@link #deadLetters}; every field optional. */
    public record DeadLetterFilter(String reason, String nodeId, String agentId, String conversationId, Long from, Long to) {

        boolean matches(DeadLetterEntry e) {
            if (reason != null && !reason.isBlank() && !reason.equals(e.reason() == null ? DeadLetterEntry.REASON_FAILED : e.reason())) {
                return false;
            }
            if (nodeId != null && !nodeId.isBlank() && !nodeId.equals(e.nodeId())) {
                return false;
            }
            if (agentId != null && !agentId.isBlank() && (e.turn() == null || !agentId.equals(String.valueOf(e.turn().get("agentId"))))) {
                return false;
            }
            if (conversationId != null && !conversationId.isBlank()
                    && (e.conversationId() == null || !e.conversationId().contains(conversationId.trim()))) {
                return false;
            }
            if (from != null && e.timestamp() < from) {
                return false;
            }
            return to == null || e.timestamp() <= to;
        }
    }

    /**
     * A filtered page. Reads at most {@value #DEAD_LETTER_SCAN_BUDGET} entries per
     * call; when the budget runs out before the page is full, {@code nextCursor}
     * says where to continue.
     */
    public DeadLetterPage deadLetters(int limit, String after, DeadLetterFilter filter, boolean includeInput) {
        int max = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        List<DeadLetterView> entries = new ArrayList<>();
        String cursor = after;
        int scanned = 0;
        String next = null;
        outer : while (true) {
            List<DeadLetterEntry> batch = page(200, cursor);
            if (batch.isEmpty()) {
                break;
            }
            for (DeadLetterEntry e : batch) {
                cursor = e.id();
                scanned++;
                if (filter.matches(e)) {
                    entries.add(view(e, includeInput));
                    if (entries.size() >= max) {
                        next = cursor;
                        break outer;
                    }
                }
                if (scanned >= DEAD_LETTER_SCAN_BUDGET) {
                    next = cursor;
                    break outer;
                }
            }
            if (batch.size() < 200) {
                break;
            }
        }
        if (next != null && page(1, next).isEmpty()) {
            next = null;
        }
        return new DeadLetterPage(entries, next, scanned);
    }

    /**
     * How long a summary is reused. Every open console polls it every 10 s and a
     * summary scans up to {@link #SUMMARY_SCAN_BUDGET} entries, so the consoles of
     * several administrators share one scan; replay, discard and forward on this
     * node drop it at once.
     */
    static final long SUMMARY_CACHE_MILLIS = 12_000;
    private final Object summaryLock = new Object();
    private final AtomicLong summaryGeneration = new AtomicLong();
    private volatile DeadLetterSummary cachedSummary;
    private volatile long cachedSummaryAt;

    /** Counts without content — safe for a read-only role. */
    public DeadLetterSummary deadLetterSummary() {
        DeadLetterSummary cached = cachedSummary;
        if (cached != null && System.currentTimeMillis() - cachedSummaryAt < SUMMARY_CACHE_MILLIS) {
            return cached;
        }
        synchronized (summaryLock) {
            // Concurrent callers wait for the one scan instead of each running their own.
            cached = cachedSummary;
            if (cached != null && System.currentTimeMillis() - cachedSummaryAt < SUMMARY_CACHE_MILLIS) {
                return cached;
            }
            long generation = summaryGeneration.get();
            DeadLetterSummary fresh = scanDeadLetterSummary();
            // A replay or discard that finished during the scan may not be in it: keep it
            // uncached, so the next poll reads again.
            if (summaryGeneration.get() == generation) {
                cachedSummary = fresh;
                cachedSummaryAt = System.currentTimeMillis();
            }
            return fresh;
        }
    }

    /** Drops the cached summary after this node changed the dead letters. */
    void invalidateDeadLetterSummary() {
        summaryGeneration.incrementAndGet();
        cachedSummary = null;
        cachedPages.clear();
    }

    private DeadLetterSummary scanDeadLetterSummary() {
        Map<String, Long> byReason = new TreeMap<>();
        Map<String, Long> byNode = new TreeMap<>();
        Map<String, Long> byAgent = new TreeMap<>();
        Long oldest = null;
        Long newest = null;
        int scanned = 0;
        int local = 0;
        List<DeadLetterEntry> recent = new ArrayList<>();
        String cursor = null;
        boolean truncated = false;
        while (true) {
            List<DeadLetterEntry> batch = page(200, cursor);
            if (batch.isEmpty()) {
                break;
            }
            for (DeadLetterEntry e : batch) {
                cursor = e.id();
                scanned++;
                byReason.merge(e.reason() == null ? DeadLetterEntry.REASON_FAILED : e.reason(), 1L, Long::sum);
                byNode.merge(e.nodeId() == null ? "unknown" : e.nodeId(), 1L, Long::sum);
                Object agent = e.turn() == null ? null : e.turn().get("agentId");
                byAgent.merge(agent == null ? "unknown" : agent.toString(), 1L, Long::sum);
                oldest = oldest == null ? e.timestamp() : Math.min(oldest, e.timestamp());
                newest = newest == null ? e.timestamp() : Math.max(newest, e.timestamp());
                if (isLocal(e.id())) {
                    local++;
                }
                recent.add(e);
                if (recent.size() > 5) {
                    recent.remove(0);
                }
            }
            if (scanned >= SUMMARY_SCAN_BUDGET) {
                truncated = !page(1, cursor).isEmpty();
                break;
            }
            if (batch.size() < 200) {
                break;
            }
        }
        return new DeadLetterSummary(scanned, local, byReason, byNode, byAgent, oldest, newest, scanned, truncated,
                recent.stream().map(e -> view(e, false)).toList());
    }

    static boolean isLocal(String id) {
        return id != null && id.startsWith("local-");
    }

    static DeadLetterView view(DeadLetterEntry e, boolean includeInput) {
        Map<String, Object> turn = e.turn() == null ? Map.of() : e.turn();
        Object agentVersion = turn.get("agentVersion");
        Object input = turn.get("input");
        // The error text is an exception message and can quote what a user typed or a
        // value from a configuration, so — like the input — only the admin listing has
        // it.
        return new DeadLetterView(e.id(), e.conversationId(), str(turn.get("agentId")),
                agentVersion instanceof Number n ? n.intValue() : null, str(turn.get("environment")), includeInput ? e.error() : null, e.timestamp(),
                e.reason() == null ? DeadLetterEntry.REASON_FAILED : e.reason(), e.nodeId(), e.fence(),
                includeInput && input != null ? input.toString() : null, Boolean.TRUE.equals(turn.get("secretInput")), e.isReplayable(),
                e.notReplayableReason(), isLocal(e.id()));
    }

    public BulkResult replay(List<String> ids, String actor) {
        // Called from the platform plane, which binds no org. A replayed turn reads and
        // charges org data, so it runs as a background entry point until a dead letter
        // carries its org (plan §8.9).
        AtomicReference<BulkResult> result = new AtomicReference<>();
        OrgJobs.run("platform:ClusterAdminService.replay", () -> result.set(replayBound(ids, actor)));
        return result.get();
    }

    private BulkResult replayBound(List<String> ids, String actor) {
        List<String> unique = bounded(ids);
        List<ItemOutcome> results = new ArrayList<>();
        for (String id : unique) {
            results.add(replayOne(id));
        }
        BulkResult result = summarize(results, "REPLAYED");
        invalidateDeadLetterSummary();
        audit("deadletters.replay", actor, Map.of("ids", unique), Map.of("succeeded", result.succeeded(), "failed", result.failed(),
                "outcomes", outcomeMap(results)));
        activity.record("admin.deadletters.replay", ClusterActivityLog.INFO, Map.of("actor", actor, "count", unique.size(), "succeeded",
                result.succeeded()), null);
        count("deadletters.replay", result.failed() == 0 ? "ok" : "partial");
        return result;
    }

    /**
     * Replays one entry exactly once, even when two administrators (on any nodes)
     * replay it at the same moment.
     * <p>
     * The entry is <b>claimed</b> before anything is read: a create of
     * {@code replay.<id>} in the shared {@code ADMIN} bucket, which only one caller
     * can win (the bucket's leader decides). The winner then reads the entry, after
     * the claim, so a replay that finished in the meantime, which deletes the entry
     * before it drops its claim, is seen as gone. Whoever loses gets
     * {@code IN_PROGRESS} and nothing runs.
     * <p>
     * <b>The entry is deleted when the replayed turn commits, not when it is
     * queued</b> (A7). A queued turn can still be skipped, time out waiting for the
     * lease, be drained or fail; deleting the entry at that point lost its input
     * for good. So the claim is held while the turn runs, and once its answer is
     * in, the conversation is checked for the turn's write: committed, the entry is
     * deleted; not committed, the entry stays and can be replayed again. Either way
     * the claim is then dropped and the outcome is recorded on the activity
     * timeline.
     * <p>
     * Every replay of one entry carries the same {@code Idempotency-Key}, derived
     * from the entry id ({@link #replayIdempotencyKey}). If a replay commits and
     * its node dies before the entry is deleted, the entry is listed again once the
     * claim expires ({@value #CLAIM_TTL_SECONDS} s), and replaying it a second time
     * is answered from the stored outcome instead of running the turn again (within
     * the idempotency TTL). The replayed turn also carries {@code replayOf=<id>} in
     * its context.
     */
    ItemOutcome replayOne(String id) {
        boolean local = isLocal(id);
        String claimKey = "replay." + KvKeys.safe(id);
        if (local) {
            if (!localReplayClaims.add(id)) {
                return new ItemOutcome(id, "IN_PROGRESS", "another administrator is replaying this entry right now");
            }
        }
        SharedReplayClaim shared = null;
        if (!local) {
            try {
                OptionalLong created = claims().create(claimKey, nodeName().getBytes(StandardCharsets.UTF_8));
                if (created.isEmpty()) {
                    return new ItemOutcome(id, "IN_PROGRESS", "another administrator is replaying this entry right now");
                }
                shared = new SharedReplayClaim(id, claimKey, created.getAsLong());
            } catch (ClusterUnavailableException e) {
                LOGGER.warnf("Replay claim of dead letter %s failed: %s", sanitize(id), e.getMessage());
                return new ItemOutcome(id, "UNAVAILABLE", "NATS is unreachable — try again when the cluster is connected");
            }
        }
        SharedReplayClaim claim = shared;
        Runnable releaseClaim = local ? () -> localReplayClaims.remove(id) : claim::release;
        boolean handedOver = false;
        try {
            ReplaySubmission submission = replayClaimed(id, releaseClaim);
            handedOver = submission.handedOver();
            return submission.outcome();
        } finally {
            if (!handedOver) {
                releaseClaim.run();
            }
        }
    }

    /**
     * How often a pending replay renews its shared claim: three times per bucket
     * TTL.
     */
    long replayClaimRenewMillis = TimeUnit.SECONDS.toMillis(CLAIM_TTL_SECONDS) / 3;

    /**
     * The shared claim of one replay. The {@code ADMIN} bucket's TTL
     * ({@value #CLAIM_TTL_SECONDS} s) is shorter than a replay may wait for its
     * turn's answer and commit, so the claim is renewed, at the revision this
     * replay wrote, until the replay settles: expired, another administrator could
     * claim and replay the entry a second time. It is released at that revision
     * too, so a late settlement never deletes a later replay's claim.
     */
    private final class SharedReplayClaim {
        private final String id;
        private final String key;
        private long revision;
        private boolean released;

        SharedReplayClaim(String id, String key, long revision) {
            this.id = id;
            this.key = key;
            this.revision = revision;
            scheduleRenewal();
        }

        private void scheduleRenewal() {
            // org-neutral: renews a replay claim in NATS KV
            CompletableFuture.runAsync(this::renew,
                    CompletableFuture.delayedExecutor(replayClaimRenewMillis, TimeUnit.MILLISECONDS, replayCompletions));
        }

        private synchronized void renew() {
            if (released) {
                return;
            }
            try {
                OptionalLong next = claims().update(key, nodeName().getBytes(StandardCharsets.UTF_8), revision);
                if (next.isEmpty()) {
                    LOGGER.warnf("Replay claim of dead letter %s was lost while its turn ran (it expired or was taken)",
                            sanitize(id));
                    return;
                }
                revision = next.getAsLong();
            } catch (ClusterUnavailableException e) {
                LOGGER.debugf("Replay claim %s not renewed (retried): %s", sanitize(id), e.getMessage());
            }
            scheduleRenewal();
        }

        synchronized void release() {
            released = true;
            try {
                claims().delete(key, revision);
            } catch (ClusterUnavailableException e) {
                LOGGER.debugf("Replay claim %s not released (expires with the TTL): %s", sanitize(id), e.getMessage());
            }
        }
    }

    /**
     * What submitting a replay came to: the outcome for the caller, and whether the
     * claim was handed over to the turn's completion (which releases it).
     */
    private record ReplaySubmission(ItemOutcome outcome, boolean handedOver) {
        static ReplaySubmission done(ItemOutcome outcome) {
            return new ReplaySubmission(outcome, false);
        }
    }

    /**
     * How long a replay waits for its turn's answer before it stops waiting for the
     * commit. The entry is then kept (and replaying it again is answered from the
     * stored outcome if the turn did commit after all).
     */
    static final long REPLAY_ANSWER_WAIT_SECONDS = 300;

    /**
     * How long after the turn's answer the replay looks for its write: the reply
     * goes out before the turn is persisted.
     */
    static final long REPLAY_COMMIT_WAIT_MILLIS = 10_000;
    private static final long REPLAY_COMMIT_POLL_MILLIS = 200;

    /** Where a replay's completion runs; replaced by a direct executor in tests. */
    Executor replayCompletions = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * Finds the replayed turn's write in the stored conversation. Field-injected;
     * {@code null} in tests, where the revision is the fallback signal.
     */
    @Inject
    TurnIdempotencyService turnIdempotency;

    /**
     * The {@code Idempotency-Key} every replay of entry {@code id} carries. At most
     * {@link TurnIdempotencyService#MAX_KEY_LENGTH} printable characters: a longer
     * id is hashed.
     */
    static String replayIdempotencyKey(String id) {
        String key = "dead-letter-replay:" + id;
        if (key.length() <= TurnIdempotencyService.MAX_KEY_LENGTH && key.chars().allMatch(c -> c >= 0x20 && c <= 0x7e)) {
            return key;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            return "dead-letter-replay:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private ReplaySubmission replayClaimed(String id, Runnable releaseClaim) {
        Optional<DeadLetterEntry> found;
        try {
            found = coordinator.getDeadLetter(id);
        } catch (ClusterUnavailableException e) {
            return ReplaySubmission.done(new ItemOutcome(id, "UNAVAILABLE", "NATS is unreachable — try again when the cluster is connected"));
        }
        if (found.isEmpty()) {
            return ReplaySubmission.done(new ItemOutcome(id, "NOT_FOUND", "already replayed, discarded or expired"));
        }
        DeadLetterEntry entry = found.get();
        if (!entry.isReplayable()) {
            return ReplaySubmission.done(new ItemOutcome(id, "NOT_REPLAYABLE", entry.notReplayableReason()));
        }
        String conversationId = entry.conversationId();
        Map<String, Context> context = new HashMap<>();
        context.put("replayOf", new Context(Context.ContextType.string, id));
        // A turn a mail influenced is replayed under the same taint.
        context = TurnOrigin.withOrigin(context, TurnOrigin.normalise(String.valueOf(entry.turn().get("origin"))));
        // ... and under the same email sender role's tool ceiling.
        Set<String> ceiling = TurnToolCeiling.fromValue(entry.turn().get("toolCeiling"));
        if (ceiling != null) {
            context.put(TurnToolCeiling.CONTEXT_KEY, TurnToolCeiling.toContext(ceiling));
        }
        // ... and as a turn of an A2A peer, which gets no document library.
        if (Boolean.TRUE.equals(entry.turn().get(A2AConversations.CONTEXT_PEER))) {
            context.put(A2AConversations.CONTEXT_PEER, new Context(Context.ContextType.string, "true"));
        }
        InputData input = new InputData(String.valueOf(entry.turn().get("input")), context);
        String key = replayIdempotencyKey(id);
        input.setIdempotencyKey(key);
        Long revisionBefore = revisionOf(conversationId);
        CompletableFuture<Boolean> answered = new CompletableFuture<>();
        // ... and with credentials withheld, when the turn was to run that way.
        boolean withheld = Boolean.TRUE.equals(entry.turn().get("credentialsWithheld"));
        try (CallerIdentityContext.WithheldBinding withheldBinding = CallerIdentityContext.withholdIf(withheld)) {
            dispatchWithoutCaller(() -> conversationService.say(conversationId, false, true, List.of(), input, false,
                    new ConversationResponseHandler() {
                        @Override
                        public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                            answered.complete(true);
                        }

                        @Override
                        public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                            // A duplicate of a turn another node already committed under this key is
                            // answered as skipped: with idempotency on, the settlement finds that
                            // record and deletes the entry. Without it a skip is not looked into, as
                            // a revision that moved meanwhile could be anybody's write.
                            answered.complete(turnIdempotency != null && turnIdempotency.isEnabled());
                        }

                        @Override
                        public void onCallerGone(SimpleConversationMemorySnapshot snapshot) {
                            answered.complete(false);
                        }
                    }));
        } catch (Exception e) {
            return ReplaySubmission.done(
                    new ItemOutcome(id, "REJECTED", e.getClass().getSimpleName() + ": " + sanitize(String.valueOf(e.getMessage()))));
        }
        // settling reads the replayed conversation: carry the org it was replayed under
        OrgPropagation.Captured org = OrgPropagation.capture();
        answered.orTimeout(REPLAY_ANSWER_WAIT_SECONDS, TimeUnit.SECONDS).whenCompleteAsync(
                (ran, failure) -> org.run(() -> settleReplay(id, conversationId, key, revisionBefore, Boolean.TRUE.equals(ran), releaseClaim)),
                replayCompletions);
        return new ReplaySubmission(new ItemOutcome(id, "REPLAYED", null), true);
    }

    /** The submission of a replayed turn, run by {@link #dispatchWithoutCaller}. */
    @FunctionalInterface
    interface ReplayDispatch {
        void run() throws Exception;
    }

    /**
     * Binds the replayed turn's (absent) caller — see
     * {@link #dispatchWithoutCaller}. Field-injected like {@link #turnIdempotency};
     * tests set it.
     */
    @Inject
    CallerIdentityContext callerIdentityContext;

    /**
     * Submits a replayed turn with <b>no caller identity</b>, and waits for the
     * submission (not the turn) so a refusal is still reported synchronously.
     * <p>
     * A dead letter is somebody else's turn — usually a user's — and the replay is
     * an administrator's request. {@code say} captures the caller from the active
     * request ({@code captureOrCurrent}), so submitting it on the admin's request
     * thread ran the user's input with the <em>admin's</em> {@code ${caller:token}}
     * and caller-supplied connection credentials. Binding null on this thread would
     * not help: {@code capture()} reads the live request first and wins. So the
     * submission runs on {@link #replayCompletions} — no request context there, so
     * nothing to capture — with the binding explicitly null, so no caller left on a
     * pooled thread leaks in either. Like a scheduled turn, caller-bound calls then
     * fail closed. Per-user connection grants are unaffected: they resolve against
     * the conversation's stored owner, never the caller.
     */
    void dispatchWithoutCaller(ReplayDispatch dispatch) throws Exception {
        FutureTask<Void> task = new FutureTask<>(callerIdentityContext.withIdentity(null, () -> {
            dispatch.run();
            return null;
        }));
        replayCompletions.execute(task);
        // Waits for the submission's outcome even when interrupted. Interrupting get()
        // does not stop the dispatched task: giving up here would report REJECTED and
        // release the claim while the task can still submit the turn, whose settlement
        // could then no longer remove the dead letter — and a retry would run the turn
        // again. The interrupt is restored once the outcome is known.
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    task.get();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof Exception cause) {
                        throw cause;
                    }
                    throw e;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Once the replayed turn has answered: deletes the entry if the turn committed,
     * keeps it otherwise, records which on the activity timeline, and drops the
     * claim.
     */
    void settleReplay(String id, String conversationId, String key, Long revisionBefore, boolean answered, Runnable releaseClaim) {
        try {
            boolean committed = answered && awaitReplayCommit(conversationId, key, revisionBefore);
            if (committed) {
                try {
                    coordinator.replayDeadLetter(id);
                } catch (ClusterUnavailableException e) {
                    LOGGER.warnf("Dead letter %s was replayed and committed, but could not be removed yet (NATS unreachable); "
                            + "replaying it again is answered from the stored outcome", sanitize(id));
                }
                activity.record("admin.deadletters.replay.committed", ClusterActivityLog.INFO,
                        Map.of("id", id, "conversationId", conversationId), null);
            } else {
                LOGGER.warnf("Replay of dead letter %s did not commit (skipped, refused, failed or timed out) — the entry is kept",
                        sanitize(id));
                activity.record("admin.deadletters.replay.not-committed", ClusterActivityLog.WARNING,
                        Map.of("id", id, "conversationId", conversationId), null);
            }
            invalidateDeadLetterSummary();
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not settle the replay of dead letter %s: %s — the entry is kept", sanitize(id), e.getMessage());
        } finally {
            releaseClaim.run();
        }
    }

    private boolean awaitReplayCommit(String conversationId, String key, Long revisionBefore) {
        long deadline = System.currentTimeMillis() + REPLAY_COMMIT_WAIT_MILLIS;
        while (true) {
            if (replayCommitted(conversationId, key, revisionBefore)) {
                return true;
            }
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(REPLAY_COMMIT_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * Whether the replayed turn is in the stored conversation: recorded under its
     * {@code Idempotency-Key}, or, with the idempotency feature switched off, the
     * conversation's revision moved past the one read before the replay.
     */
    boolean replayCommitted(String conversationId, String key, Long revisionBefore) {
        try {
            if (turnIdempotency != null && turnIdempotency.isEnabled()) {
                var stored = memoryStore.loadConversationMemorySnapshot(conversationId);
                return stored != null && turnIdempotency.isRecordedIn(stored, key);
            }
            Long now = memoryStore.getRevision(conversationId);
            return now != null && revisionBefore != null && now > revisionBefore;
        } catch (Exception e) {
            LOGGER.debugf("Could not check the replayed turn of %s: %s", sanitize(conversationId), e.getMessage());
            return false;
        }
    }

    private Long revisionOf(String conversationId) {
        try {
            return memoryStore.getRevision(conversationId);
        } catch (Exception e) {
            return null;
        }
    }

    public BulkResult discard(List<String> ids, String actor) {
        List<String> unique = bounded(ids);
        List<ItemOutcome> results = new ArrayList<>();
        for (String id : unique) {
            try {
                results.add(coordinator.discardDeadLetter(id)
                        ? new ItemOutcome(id, "DISCARDED", null)
                        : new ItemOutcome(id, "NOT_FOUND", "already replayed, discarded or expired"));
            } catch (ClusterUnavailableException e) {
                results.add(new ItemOutcome(id, "UNAVAILABLE", "NATS is unreachable — try again when the cluster is connected"));
            }
        }
        BulkResult result = summarize(results, "DISCARDED");
        invalidateDeadLetterSummary();
        audit("deadletters.discard", actor, Map.of("ids", unique), Map.of("succeeded", result.succeeded(), "failed", result.failed(),
                "outcomes", outcomeMap(results)));
        activity.record("admin.deadletters.discard", ClusterActivityLog.INFO, Map.of("actor", actor, "count", unique.size(), "succeeded",
                result.succeeded()), null);
        count("deadletters.discard", result.failed() == 0 ? "ok" : "partial");
        return result;
    }

    private static List<String> bounded(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException("ids must not be empty");
        }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(ids.stream().filter(id -> id != null && !id.isBlank()).toList()));
        if (unique.size() > MAX_BULK) {
            throw new IllegalArgumentException("at most " + MAX_BULK + " ids per request");
        }
        return unique;
    }

    private static BulkResult summarize(List<ItemOutcome> results, String success) {
        int ok = (int) results.stream().filter(r -> success.equals(r.outcome())).count();
        return new BulkResult(results, ok, results.size() - ok);
    }

    private static Map<String, Object> outcomeMap(List<ItemOutcome> results) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (ItemOutcome r : results) {
            map.put(r.id(), r.outcome());
        }
        return map;
    }

    // ================================================================ diagnosis

    public Diagnosis diagnose(String conversationId) {
        String id = conversationId == null ? "" : conversationId.trim();
        ConversationListingSummary summary = summaries(List.of(id)).get(id);
        List<Finding> findings = new ArrayList<>();
        LeaseView lease = null;
        Map<String, Integer> queuedOn = new TreeMap<>();
        Integer localDepth = coordinator.getQueueDepths().get(id);
        String self = isClustered() ? connections.get().node().nodeId() : "local";
        if (localDepth != null && localDepth > 0) {
            queuedOn.put(self, localDepth);
        }
        if (isClustered()) {
            try {
                Optional<LeaseSnapshot> snapshot = natsLeases.get().peekSnapshot(IConversationLeaseManager.CONVERSATION + id);
                if (snapshot.isPresent()) {
                    lease = leaseView(snapshot.get(), membersById(), System.currentTimeMillis(), summary);
                }
            } catch (ClusterUnavailableException e) {
                findings.add(new Finding("NATS_UNREACHABLE", "error", "WAIT", Map.of()));
            }
            rpc.callAll(IClusterRpc.COORDINATOR_STATUS, Map.of()).forEach((node, reply) -> {
                if (reply.get("queueDepths") instanceof Map<?, ?> depths && depths.get(id) instanceof Number n && n.intValue() > 0) {
                    queuedOn.put(node, n.intValue());
                }
            });
        }
        List<DeadLetterView> deadLetters = clusterCoordinator().map(c -> c.getDeadLettersOf(id, 20)).orElseGet(
                () -> coordinator.getDeadLetters().stream().filter(e -> id.equals(e.conversationId())).limit(20).toList()).stream()
                .map(e -> view(e, false)).toList();

        if (summary == null && lease == null && deadLetters.isEmpty()) {
            findings.add(new Finding("NOT_FOUND", "info", "NONE", Map.of()));
            return new Diagnosis(id, "NOT_FOUND", false, null, null, null, 0, null, queuedOn, deadLetters, findings);
        }
        String state = summary == null || summary.conversationState() == null ? null : summary.conversationState().name();
        if (lease != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("holderNode", lease.holderNode());
            details.put("ageMs", lease.ageMs());
            details.put("sinceRenewalMs", lease.sinceRenewalMs());
            details.put("revision", String.valueOf(lease.revision()));
            if (lease.flags().contains("HOLDER_GONE") || lease.flags().contains("HOLDER_RESTARTED") || lease.flags().contains("NOT_RENEWED")) {
                findings.add(new Finding("LEASE_ORPHANED", "error", "FORCE_RELEASE", details));
            } else if (lease.flags().contains("LONG_RUNNING")) {
                findings.add(new Finding("TURN_LONG_RUNNING", "warning", "CANCEL", details));
            } else {
                findings.add(new Finding("TURN_RUNNING", "info", "WAIT", details));
            }
            if (lease.waitingNode() != null) {
                findings.add(new Finding("TURN_WAITING_ELSEWHERE", "info", "WAIT", Map.of("waitingNode", lease.waitingNode())));
            }
        }
        if (!queuedOn.isEmpty()) {
            findings.add(new Finding("TURNS_QUEUED", "info", "WAIT", new LinkedHashMap<>(queuedOn)));
        }
        if ("AWAITING_HUMAN".equals(state)) {
            findings.add(new Finding("AWAITING_HUMAN", "warning", "OPEN_APPROVALS", Map.of()));
        } else if ("IN_PROGRESS".equals(state) && lease == null && queuedOn.isEmpty()) {
            Map<String, Object> d = new LinkedHashMap<>();
            if (isClustered()) {
                d.put("recoveryMinAgeMs", config.hitlRecoveryMinAge().toMillis());
            }
            findings.add(new Finding("IN_PROGRESS_WITHOUT_TURN", "warning", isClustered() ? "WAIT" : "CANCEL", d));
        } else if ("ERROR".equals(state)) {
            findings.add(new Finding("STATE_ERROR", "warning", "NONE", Map.of()));
        }
        if (!deadLetters.isEmpty()) {
            long replayable = deadLetters.stream().filter(DeadLetterView::replayable).count();
            findings.add(new Finding("DEAD_LETTERED", "warning", replayable > 0 ? "REPLAY" : "NONE",
                    Map.of("count", deadLetters.size(), "replayable", replayable)));
        }
        String verdict = "OK";
        for (Finding f : findings) {
            if ("error".equals(f.severity())) {
                verdict = "STUCK";
                break;
            }
            if ("warning".equals(f.severity())) {
                verdict = "NEEDS_ATTENTION";
            } else if ("OK".equals(verdict) && ("TURN_RUNNING".equals(f.code()) || "TURNS_QUEUED".equals(f.code()))) {
                verdict = "BUSY";
            }
        }
        if (findings.isEmpty()) {
            findings.add(new Finding("IDLE", "info", "NONE", Map.of()));
        }
        return new Diagnosis(id, verdict, summary != null, summary == null ? null : summary.agentId(),
                summary == null ? null : summary.agentVersion(), state, summary == null ? 0 : summary.conversationStepCount(), lease, queuedOn,
                deadLetters, findings);
    }

    // ================================================================ recovery
    // actions

    /**
     * Thrown when an action is refused; carries the HTTP status to answer.
     * <p>
     * Never a 5xx: a load balancer that retries the next node on 503 (the shipped
     * nginx configuration does, for draining nodes) marks every node down when they
     * all answer "NATS is unreachable" — and then refuses the whole API, turns
     * included, for its fail timeout. Seen live during a NATS outage.
     */
    public static class ActionRefusedException extends RuntimeException {
        private final int status;
        private final String code;

        public ActionRefusedException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    private void requireCluster(String action) {
        if (!isClustered()) {
            throw new ActionRefusedException(409, "NOT_CLUSTERED", action + " needs cluster mode (eddi.messaging.type=nats)");
        }
    }

    public ActionResult forceRelease(String conversationId, Long expectedRevision, String actor) {
        requireCluster("Releasing a lease");
        String key = IConversationLeaseManager.CONVERSATION + conversationId;
        ForceRelease result;
        try {
            result = natsLeases.get().forceRelease(key, expectedRevision);
        } catch (ClusterUnavailableException e) {
            throw new ActionRefusedException(409, "NATS_UNREACHABLE", "NATS is unreachable from this node: " + e.getMessage());
        } finally {
            // After the release, not before: a scan between the two would cache the
            // released lease as still held.
            invalidateLeaseScan();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("conversationId", conversationId);
        details.put("currentRevision", String.valueOf(result.currentRevision()));
        if (result.holder() != null) {
            details.put("holderNode", result.holder().node());
            details.put("holderBoot", result.holder().boot());
        }
        String outcome = result.outcome().name();
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("conversationId", conversationId);
        input.put("expectedRevision", expectedRevision);
        audit("lease.release", actor, input, Map.of("outcome", outcome, "details", details));
        Map<String, Object> event = new LinkedHashMap<>(details);
        event.put("actor", actor);
        event.put("outcome", outcome);
        activity.record("admin.lease.release", ClusterActivityLog.WARNING, event, null);
        count("lease.release", outcome.toLowerCase(Locale.ROOT));
        String message = switch (result.outcome()) {
            case RELEASED -> "Lease released. The next turn acquires a newer fencing token; a late write of the former holder is refused "
                    + "and dead-lettered.";
            case ALREADY_RELEASED -> "Nobody holds this conversation's lease; nothing was changed.";
            case RENEWED -> "The holder renewed the lease after you looked — it is alive. Nothing was changed.";
        };
        return new ActionResult("lease.release", outcome, message, details);
    }

    public ActionResult resyncCaches(String actor) {
        requireCluster("A cluster-wide cache resync");
        String reason = "requested by an administrator";
        boolean sent = eventBus.get().requestResyncAll(reason);
        String outcome = sent ? DONE : QUEUED;
        audit("caches.resync", actor, Map.of(), Map.of("outcome", outcome));
        activity.record("admin.caches.resync", ClusterActivityLog.INFO, Map.of("actor", actor, "outcome", outcome), null);
        count("caches.resync", outcome.toLowerCase(Locale.ROOT));
        return new ActionResult("caches.resync", outcome,
                sent
                        ? "Every node flushes its invalidatable caches and reloads from the database."
                        : "This node flushed its caches. NATS is unreachable, so the request to the other nodes waits in the outbox "
                                + "and goes out when this node reconnects.",
                Map.of());
    }

    public ActionResult reconcileDeployments(String actor) {
        deployments.reconcileNow();
        List<String> answered = new ArrayList<>();
        answered.add(isClustered() ? connections.get().node().nodeId() : "local");
        List<String> running = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        Map<String, Object> failed = new TreeMap<>();
        if (isClustered()) {
            Map<String, Map<String, Object>> replies = rpc.callAll(RPC_RECONCILE, Map.of());
            replies.forEach((node, reply) -> {
                if (reply.get("error") != null) {
                    // It answered, so it is not missing — but its sweep did not run.
                    failed.put(node, String.valueOf(reply.get("error")));
                    return;
                }
                if (Boolean.TRUE.equals(reply.get("running"))) {
                    running.add(node);
                } else {
                    answered.add(node);
                }
            });
            missing.addAll(otherMembers().stream()
                    .filter(n -> !answered.contains(n) && !running.contains(n) && !failed.containsKey(n)).toList());
        }
        // A node whose sweep outlasts the RPC answers "running": it has started and
        // finishes on its own — not done yet, but not a node that failed to answer.
        String outcome = !missing.isEmpty() || !failed.isEmpty() ? PARTIAL : !running.isEmpty() ? STARTED : DONE;
        audit("deployments.reconcile", actor, Map.of(),
                Map.of("outcome", outcome, "nodes", answered, "running", running, "missing", missing, "failed", failed));
        activity.record("admin.deployments.reconcile", ClusterActivityLog.INFO, Map.of("actor", actor, "nodes", answered, "outcome", outcome),
                null);
        count("deployments.reconcile", outcome.toLowerCase(Locale.ROOT));
        StringBuilder message = new StringBuilder();
        if (running.isEmpty() && missing.isEmpty() && failed.isEmpty()) {
            message.append("The deployment sweep ran on ").append(answered.size()).append(" node(s).");
        } else {
            message.append("The deployment sweep ran on ").append(answered).append('.');
            if (!running.isEmpty()) {
                message.append(" It is still running on ").append(running).append(" and finishes on its own.");
            }
            if (!failed.isEmpty()) {
                message.append(" It failed on ").append(failed.keySet()).append(": ").append(failed.values())
                        .append(" (their own sweep still runs every 10 s).");
            }
            if (!missing.isEmpty()) {
                message.append(' ').append(missing).append(" did not answer (their own sweep still runs every 10 s).");
            }
        }
        return new ActionResult("deployments.reconcile", outcome, message.toString(),
                Map.of("nodes", answered, "running", running, "missing", missing, "failed", failed));
    }

    /**
     * The other end of a reconcile request: runs the sweep and answers within
     * {@code wait}, well inside the RPC timeout. A sweep waits for one already in
     * progress and can deploy agents, so it may take longer; it then answers
     * {@code running} instead of letting the caller count this node as one that did
     * not answer.
     */
    Map<String, Object> reconcileWithin(Duration wait) {
        CompletableFuture<Void> sweep = CompletableFuture.runAsync(deployments::reconcileNow,
                task -> Thread.ofVirtual().name("eddi-admin-reconcile").start(task));
        try {
            sweep.get(wait.toMillis(), TimeUnit.MILLISECONDS);
            return Map.of("reconciled", true);
        } catch (TimeoutException stillRunning) {
            return Map.of("running", true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of("error", "interrupted");
        } catch (ExecutionException e) {
            return Map.of("error", String.valueOf(e.getCause() == null ? e.getMessage() : e.getCause().getMessage()));
        }
    }

    /** The other members this node can see, by id. */
    private List<String> otherMembers() {
        String self = connections.get().node().nodeId();
        return membersById().keySet().stream().filter(n -> !n.equals(self)).sorted().toList();
    }

    static final String DONE = "DONE";
    /** Applied here; the rest waits for a reconnect. */
    static final String QUEUED = "QUEUED";
    /** Applied on some nodes only — the details name the rest. */
    static final String PARTIAL = "PARTIAL";
    /** Started everywhere, still running on some nodes — the details name them. */
    static final String STARTED = "STARTED";

    public ActionResult forwardLocalDeadLetters(String actor) {
        requireCluster("Forwarding local dead letters");
        if (!connections.get().isConnected()) {
            throw new ActionRefusedException(409, "NATS_UNREACHABLE", "NATS is unreachable from this node; local dead letters stay where they are");
        }
        Map<String, Object> perNode = new TreeMap<>();
        Map<String, Object> remaining = new TreeMap<>();
        String self = connections.get().node().nodeId();
        perNode.put(self, clusterCoordinator().map(ClusterConversationCoordinator::forwardLocalDeadLetters).orElse(0));
        remaining.put(self, clusterCoordinator().map(ClusterConversationCoordinator::localDeadLetterCount).orElse(0));
        Map<String, Object> failed = new TreeMap<>();
        rpc.callAll(RPC_FORWARD, Map.of()).forEach((node, reply) -> {
            if (reply.get("error") != null) {
                // It answered, but did not forward: what it keeps locally is unknown.
                failed.put(node, String.valueOf(reply.get("error")));
                return;
            }
            perNode.put(node, reply.getOrDefault("forwarded", 0));
            remaining.put(node, reply.getOrDefault("remaining", 0));
        });
        List<String> missing = otherMembers().stream().filter(n -> !perNode.containsKey(n) && !failed.containsKey(n)).toList();
        int total = sum(perNode);
        int left = sum(remaining);
        // Forwarding stops at the first entry that cannot be appended, and a node that
        // did
        // not answer forwarded nothing: either way entries are still local, so not
        // DONE.
        String outcome = missing.isEmpty() && failed.isEmpty() && left == 0 ? DONE : PARTIAL;
        invalidateDeadLetterSummary();
        audit("deadletters.forward-local", actor, Map.of(),
                Map.of("outcome", outcome, "forwarded", perNode, "remaining", remaining, "missing", missing, "failed", failed));
        activity.record("admin.deadletters.forward", ClusterActivityLog.INFO, Map.of("actor", actor, "forwarded", total, "outcome", outcome),
                null);
        count("deadletters.forward-local", outcome.toLowerCase(Locale.ROOT));
        String message = total + " dead letter(s) moved to the shared stream."
                + (left > 0 ? " " + left + " are still kept locally (the shared stream refused them for now)." : "")
                + (failed.isEmpty() ? "" : " It failed on " + failed.keySet() + ": " + failed.values() + ".")
                + (missing.isEmpty() ? "" : " " + missing + " did not answer.");
        return new ActionResult("deadletters.forward-local", outcome, message,
                Map.of("perNode", perNode, "total", total, "remaining", remaining, "missing", missing, "failed", failed));
    }

    public ActionResult drain(String nodeId, boolean drain, String actor) {
        requireCluster(drain ? "Draining a node" : "Undraining a node");
        NatsConnectionManager manager = connections.get();
        String self = manager.node().nodeId();
        // Read now, not from the cached list the status views use: a read error there
        // answers with the last (or an empty) list, and the last-node guard below once
        // refused a drain with two other nodes serving (seen live, 1 race in 40).
        Map<String, Map<String, Object>> members = new HashMap<>();
        try {
            for (Map<String, Object> m : presence.get().currentMembers()) {
                members.put(String.valueOf(m.get("node")), m);
            }
        } catch (ClusterUnavailableException e) {
            LOGGER.warnf("Presence read for draining %s failed: %s", sanitize(nodeId), e.getMessage());
            throw new ActionRefusedException(409, "NATS_UNREACHABLE", "NATS is unreachable from this node; nothing was changed.");
        }
        if (!self.equals(nodeId) && !members.containsKey(nodeId)) {
            throw new ActionRefusedException(404, "NODE_NOT_FOUND", "No live node " + sanitize(nodeId));
        }
        // One drain decision at a time, cluster-wide: the guard below counts the
        // drained
        // nodes from the shared drain keys (leader reads), and the key of this decision
        // is
        // written before the gate opens again — so two administrators draining the last
        // two nodes at once cannot both pass it.
        ISharedKv kv = claims();
        try {
            if (kv.create(DRAIN_GATE, self.getBytes(StandardCharsets.UTF_8)).isEmpty()) {
                throw new ActionRefusedException(409, "BUSY",
                        "Another drain or undrain is being applied right now — try again in a moment.");
            }
        } catch (ClusterUnavailableException e) {
            LOGGER.warnf("Drain gate for %s failed: %s", sanitize(nodeId), e.getMessage());
            throw new ActionRefusedException(409, "NATS_UNREACHABLE", "NATS is unreachable from this node; nothing was changed.");
        }
        try {
            if (drain) {
                Set<String> drained = drainedNodes(kv);
                long others = members.entrySet().stream().filter(e -> !e.getKey().equals(nodeId))
                        .filter(e -> !drained.contains(e.getKey()))
                        .filter(e -> !(e.getKey().equals(self) && natsLeases.get().isDraining()))
                        // A record that stopped being rewritten is a node that may be gone.
                        .filter(e -> e.getKey().equals(self) || heartbeatFresh(e.getKey()))
                        .count();
                if (others == 0) {
                    throw new ActionRefusedException(409, "LAST_NODE",
                            "Refused: " + sanitize(nodeId) + " is the last node taking turns — draining it would stop the whole cluster.");
                }
                kv.put(DRAIN_PREFIX + nodeId, "1".getBytes(StandardCharsets.UTF_8));
            }
            Optional<Map<String, Object>> reply = Optional.of(Map.of());
            if (self.equals(nodeId)) {
                applyDrainLocally(drain);
            } else {
                reply = rpc.call(nodeId, RPC_DRAIN, Map.of("drain", drain));
            }
            if (reply.isEmpty() || reply.get().get("error") != null) {
                if (drain) {
                    kv.delete(DRAIN_PREFIX + nodeId);
                }
                if (reply.isEmpty()) {
                    throw new ActionRefusedException(409, "NODE_UNREACHABLE", "Node " + sanitize(nodeId) + " did not answer; nothing was changed.");
                }
                throw new ActionRefusedException(409, "NODE_FAILED",
                        "Node " + sanitize(nodeId) + " answered with an error (" + sanitize(String.valueOf(reply.get().get("error")))
                                + "); nothing was changed.");
            }
            if (!drain) {
                kv.delete(DRAIN_PREFIX + nodeId);
            }
        } catch (ClusterUnavailableException e) {
            throw new ActionRefusedException(409, "NATS_UNREACHABLE", "NATS is unreachable from this node: " + e.getMessage());
        } finally {
            try {
                kv.delete(DRAIN_GATE);
            } catch (ClusterUnavailableException e) {
                LOGGER.debugf("Drain gate not released (expires with the TTL): %s", e.getMessage());
            }
        }
        String outcome = drain ? "DRAINED" : "UNDRAINED";
        audit(drain ? "node.drain" : "node.undrain", actor, Map.of("nodeId", nodeId), Map.of("outcome", outcome));
        activity.record(drain ? "admin.node.drain" : "admin.node.undrain", ClusterActivityLog.WARNING, Map.of("actor", actor, "nodeId", nodeId),
                null);
        count(drain ? "node.drain" : "node.undrain", "done");
        return new ActionResult(drain ? "node.drain" : "node.undrain", outcome,
                drain
                        ? "The node takes no new turns and reports itself not ready; running turns finish. Undrain it or restart it."
                        : "The node takes turns again.",
                Map.of("nodeId", nodeId));
    }

    private void applyDrainLocally(boolean drain) {
        natsLeases.get().setDraining(drain);
        syncOwnDrainKey();
        presence.get().publishNow();
        LOGGER.warnf("Node %s %s by an administrator", connections.get().node().nodeId(), drain ? "DRAINED" : "undrained");
    }

    // ================================================================ shared admin
    // state

    static final String DRAIN_GATE = "gate.drain";
    static final String DRAIN_PREFIX = "drain.";
    static final long CLAIM_TTL_SECONDS = 60;
    /**
     * Replay claims, the drain gate and drain keys; expires what a dead node left
     * behind.
     */
    static final SharedBucket ADMIN_BUCKET = new SharedBucket("ADMIN", Duration.ofSeconds(CLAIM_TTL_SECONDS), 1024);

    /**
     * How often a drained node rewrites its drain key: with the presence records,
     * but at least three times per bucket TTL. A presence interval configured near
     * or above the TTL would otherwise let the key expire, and the last-node guard
     * would count that drained node as serving.
     */
    static long drainKeyRefreshMillis(Duration presenceInterval) {
        return Math.min(presenceInterval.toMillis(), TimeUnit.SECONDS.toMillis(CLAIM_TTL_SECONDS) / 3);
    }

    private ISharedKv claims() {
        ISharedKv kv = claims;
        if (kv == null) {
            kv = sharedState.bucket(ADMIN_BUCKET);
            claims = kv;
        }
        return kv;
    }

    private String nodeName() {
        return isClustered() ? connections.get().node().nodeId() : "local";
    }

    /** The nodes with a drain key, read from the bucket's leader. */
    private static Set<String> drainedNodes(ISharedKv kv) {
        Set<String> drained = new HashSet<>();
        for (String key : kv.keys()) {
            if (key.startsWith(DRAIN_PREFIX) && kv.getConsistent(key).isPresent()) {
                drained.add(key.substring(DRAIN_PREFIX.length()));
            }
        }
        return drained;
    }

    /**
     * Keeps this node's drain key in step with its drain flag. A key this node did
     * not ask for is removed — left over from a drain a restart ended — but never
     * one written for a decision being applied (OPS-9): {@link #drain} writes the
     * key under the drain gate before its request reaches this node, and deleting
     * it here made this node refuse the drain as "not recorded". So the key's
     * revision is read first, the gate checked after, and the delete is conditional
     * on that revision: a key written after the read is either guarded by a gate
     * this check sees, or carries a newer revision the delete fails on. The flag is
     * read again last: a drain applied here while this sync ran (the gate already
     * closed again after the reply) leaves the flag set, and its key stays. A
     * leftover key goes on the next sync.
     */
    void syncOwnDrainKey() {
        if (!isClustered()) {
            return;
        }
        try {
            ISharedKv kv = claims();
            String key = DRAIN_PREFIX + connections.get().node().nodeId();
            if (natsLeases.get().isDraining()) {
                kv.put(key, "1".getBytes(StandardCharsets.UTF_8));
                return;
            }
            Optional<ISharedKv.Versioned> leftover = kv.get(key);
            if (leftover.isPresent() && kv.getConsistent(DRAIN_GATE).isEmpty() && !natsLeases.get().isDraining()) {
                kv.delete(key, leftover.get().revision());
            }
        } catch (ClusterUnavailableException e) {
            LOGGER.debugf("Drain key not synced: %s", e.getMessage());
        }
    }

    // ================================================================ audit &
    // metrics

    void audit(String action, String actor, Map<String, Object> input, Map<String, Object> output) {
        try {
            Map<String, Object> in = new LinkedHashMap<>(input);
            in.put("action", action);
            in.put("node", isClustered() ? connections.get().node().nodeId() : "local");
            auditLedger.submit(new AuditEntry(UUID.randomUUID().toString(), AUDIT_TRAIL, null, null, actor, null, 0, "ai.labs.cluster.admin",
                    "cluster-admin", 0, 0, in, new LinkedHashMap<>(output), null, null, List.of(action), 0.0, Instant.now(), null, null));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not write the audit entry of cluster action %s: %s", action, e.getMessage());
        }
    }

    private void count(String action, String outcome) {
        meterRegistry.counter("eddi.cluster.admin.actions", "action", action, "outcome", outcome).increment();
    }

    private static int sum(Map<String, Object> counts) {
        return counts.values().stream().mapToInt(v -> v instanceof Number n ? n.intValue() : 0).sum();
    }

    private static long num(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }
}
