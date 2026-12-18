/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.DescriptorRetirement;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.DynamicOrigin;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeletes;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.SubAgentLocks;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The lifecycle of agents {@code create_sub_agent} deploys <em>outside</em> a
 * group discussion. A discussion tears its created agents down when it ends
 * ({@code GroupLifecycleOps#cleanupEphemeralAgents}); a standalone conversation
 * had nothing of the kind, so every agent the model did not tear down itself
 * stayed deployed to production for good — five per conversation by default, on
 * the operator's key, for every conversation a user opened.
 * <ul>
 * <li>{@link #cleanup} — when the creating conversation ends or is deleted,
 * every agent it created and did not retain is undeployed and permanently
 * deleted. Only an agent whose own {@code dynamicOrigin} names this
 * conversation and <em>no</em> discussion is touched: a discussion's agents are
 * the group engine's to clean up, and an agent without a verifiable origin is
 * left alone (the tracked list alone is not proof — the same rule
 * {@code teardown_agent} applies).</li>
 * <li>{@link #capRefusal} — a cap on the standalone agents one user may have
 * deployed at once ({@code eddi.dynamic-agents.standalone.max-live-per-user},
 * default 20), the backstop for conversations that never end. An agent whose
 * creating conversation is stored as ended and that was not retained does not
 * count: it is a leftover the end did not remove (one created before this
 * cleanup existed, or one whose teardown failed), not one the user keeps. An
 * agent whose conversation is gone counts (nothing proves it ended rather than
 * was deleted around a teardown that was skipped); a creation that finds the
 * user at the cap retires such an agent when its own flag says it was not
 * retained ({@link #reserveCreation}).</li>
 * </ul>
 * Never throws: a cleanup that fails is logged and leaves the agent deployed,
 * as it was before. Before it changes anything, a teardown records a
 * pending-delete intent ({@link PendingSubAgentDeletes}) naming the deployment
 * records it marks undeployed, each stamped with the intent's token; without
 * it, nothing is changed. A permanent delete that removed the agent's current
 * version but left its version history or deployment records behind still
 * counts as {@code deleted}, and whatever the teardown cannot finish — a
 * failure, a crash, a marker write that fails — the pending-delete sweep
 * finishes from that intent.
 */
@ApplicationScoped
public class StandaloneDynamicAgents {

    private static final Logger LOGGER = Logger.getLogger(StandaloneDynamicAgents.class);

    /** Default of {@code eddi.dynamic-agents.standalone.max-live-per-user}. */
    public static final int DEFAULT_MAX_LIVE_PER_USER = 20;

    private final IAgentStore agentStore;
    private final IAgentFactory agentFactory;
    private final IDeploymentStore deploymentStore;
    private final IConversationMemoryStore conversationMemoryStore;
    private final int maxLivePerUser;
    private final IConversationLeaseManager leaseManager;

    @Inject
    public StandaloneDynamicAgents(IAgentStore agentStore, IAgentFactory agentFactory, IDeploymentStore deploymentStore,
            IConversationMemoryStore conversationMemoryStore,
            @ConfigProperty(name = "eddi.dynamic-agents.standalone.max-live-per-user", defaultValue = "20") int maxLivePerUser,
            Instance<IConversationLeaseManager> leaseManager) {
        this(agentStore, agentFactory, deploymentStore, conversationMemoryStore, maxLivePerUser,
                leaseManager != null && leaseManager.isResolvable() ? leaseManager.get() : null);
    }

    /**
     * @param leaseManager
     *            the cluster lease manager guarding each sub-agent's retain flag
     *            against teardown on other nodes; {@code null} guards this node
     *            only
     */
    public StandaloneDynamicAgents(IAgentStore agentStore, IAgentFactory agentFactory, IDeploymentStore deploymentStore,
            IConversationMemoryStore conversationMemoryStore, int maxLivePerUser, IConversationLeaseManager leaseManager) {
        this.agentStore = agentStore;
        this.agentFactory = agentFactory;
        this.deploymentStore = deploymentStore;
        this.conversationMemoryStore = conversationMemoryStore;
        this.maxLivePerUser = maxLivePerUser;
        this.leaseManager = leaseManager;
    }

    /**
     * The lease manager that guards sub-agents cluster-wide, or {@code null}.
     */
    public IConversationLeaseManager leaseManager() {
        return leaseManager;
    }

    /**
     * What a cleanup did with one sub-agent; the {@code outcome} tag of
     * {@link #CLEANUP_METRIC}.
     */
    static final String CLEANUP_METRIC = "eddi.subagents.standalone.cleanup";

    // Field-injected per the AGENTS.md metrics pattern; the SimpleMeterRegistry
    // default keeps it non-null where this bean is constructed directly (tests).
    @Inject
    MeterRegistry meterRegistry = new SimpleMeterRegistry();

    /**
     * Counts one cleanup outcome: {@code deleted}, {@code retained} (kept by its
     * retain flag), {@code skipped} (its lease was unavailable or degraded, or it
     * changed meanwhile; a later cleanup tries again) or {@code failed}. No
     * conversation or user label: the counter shows skipped and failed cleanups
     * accumulating, the log names them.
     */
    private void countCleanup(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter(CLEANUP_METRIC, "outcome", outcome).increment();
        }
    }

    /**
     * Records and retries what a partly successful permanent delete left behind.
     * Field-injected like {@link #meterRegistry}; {@code null} where this bean is
     * constructed directly, and then a leftover is only logged.
     */
    @Inject
    PendingSubAgentDeletes pendingDeletes;

    /**
     * With {@link #resourceClientLibrary}, reads the LLM tasks of a conversation's
     * agent, so the end of a conversation whose agent cannot create sub-agents
     * skips the scan of every deployed agent. Field-injected like
     * {@link #meterRegistry}; {@code null} where this bean is constructed directly,
     * and then every end scans, as before.
     */
    @Inject
    IWorkflowStore workflowStore;

    /** See {@link #workflowStore}. */
    @Inject
    IResourceClientLibrary resourceClientLibrary;

    private static final String LLM_STEP_TYPE = "eddi://ai.labs.llm";

    /**
     * The pending-delete recorder {@code teardown_agent} shares, or {@code null}.
     */
    public PendingSubAgentDeletes pendingDeletes() {
        return pendingDeletes;
    }

    /**
     * Flags a deleted sub-agent's descriptor and records the permanent delete.
     * Field-injected like {@link #meterRegistry}; {@code null} where this bean is
     * constructed directly, and then nothing is flagged.
     */
    @Inject
    IDocumentDescriptorStore descriptorStore;

    /** Best effort: the agent is gone either way. */
    private void retireDescriptor(String agentId, String conversationId) {
        ConfigChangeContext.run(ChangeContext.system("sub-agent cleanup of conversation " + conversationId, null),
                () -> DescriptorRetirement.retirePermanentlyDeleted(descriptorStore, agentId));
    }

    /**
     * Hands what a permanent delete left behind to {@link #pendingDeletes}; without
     * one, the caller's log line is all there is.
     */
    private void recordPendingDelete(String agentId, boolean historyLeft, boolean recordsLeft) {
        if (pendingDeletes != null) {
            pendingDeletes.record(agentId, historyLeft, recordsLeft);
        }
    }

    /**
     * Why this user may not create another standalone agent now, or {@code null}
     * when they may. A cap of {@code 0} or less switches the cap off. Fails closed:
     * when the deployments cannot be counted, creation is refused.
     */
    public String capRefusal(String userId) {
        return capRefusal(userId, tearingDown(userId));
    }

    /**
     * Teardowns of a user's sub-agents running on this node, from just before their
     * deployment records are flipped to undeployed until the agent is deleted or
     * its records are put back. In that window the records no longer count the
     * agent, and a teardown that fails restores them: counted here, the agent keeps
     * its slot until its deletion is final.
     */
    private final ConcurrentHashMap<String, AtomicInteger> tearingDownByUser = new ConcurrentHashMap<>();

    private int tearingDown(String userId) {
        AtomicInteger count = tearingDownByUser.get(userId == null ? "" : userId);
        return count == null ? 0 : Math.max(0, count.get());
    }

    /**
     * Creations that passed the cap on this node and whose setup has not finished,
     * per user: counted with the deployed agents, so concurrent creations cannot
     * all pass the same free slot. Across nodes the cap stays best-effort — two
     * nodes may each admit the last slot once.
     */
    private final ConcurrentHashMap<String, AtomicInteger> pendingCreations = new ConcurrentHashMap<>();

    /**
     * As {@link #capRefusal(String)}, and when admitted, reserves the slot until
     * {@link #releaseCreation} — check and reservation are one step per user.
     */
    public String reserveCreation(String userId) {
        if (maxLivePerUser <= 0) {
            return null;
        }
        AtomicInteger pending = admissionLock(userId);
        List<GoneLeftover> goneLeftovers = new ArrayList<>();
        String refusal;
        synchronized (pending) {
            refusal = capRefusal(userId, pending.get() + tearingDown(userId), goneLeftovers);
            if (refusal == null) {
                pending.incrementAndGet();
                return null;
            }
        }
        // At the cap, and some of the agents counted belong to conversations that are
        // gone: retire those, then count again. Outside the monitor — a teardown takes
        // the agent's lease and writes to the stores, and takes this monitor itself.
        if (goneLeftovers.isEmpty() || retireGoneLeftovers(goneLeftovers) == 0) {
            return refusal;
        }
        synchronized (pending) {
            refusal = capRefusal(userId, pending.get() + tearingDown(userId), null);
            if (refusal == null) {
                pending.incrementAndGet();
            }
            return refusal;
        }
    }

    /**
     * A counted agent whose creating conversation is gone and whose own retain flag
     * says {@code false}: nothing keeps it, so a creation at the cap may retire it.
     */
    private record GoneLeftover(String agentId, String conversationId) {
    }

    /**
     * Tears down each of {@code leftovers} through the ordinary teardown, which
     * re-reads the agent's origin and retain flag under its lease and keeps it when
     * either changed.
     *
     * @return how many were deleted
     */
    private int retireGoneLeftovers(List<GoneLeftover> leftovers) {
        int retired = 0;
        for (GoneLeftover leftover : leftovers) {
            try {
                if (teardown(leftover.agentId(), leftover.conversationId())) {
                    retired++;
                    LOGGER.infof("[DYNAMIC] Retired sub-agent '%s': its conversation %s no longer exists and it was not retained",
                            sanitize(leftover.agentId()), sanitize(leftover.conversationId()));
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("[DYNAMIC] Could not retire sub-agent '%s' of deleted conversation %s: %s", sanitize(leftover.agentId()),
                        sanitize(leftover.conversationId()), sanitize(e.getMessage()));
            }
        }
        return retired;
    }

    /**
     * The per-user monitor admission holds across its count and reservation (the
     * user's pending-creation counter). A teardown takes it to start counting its
     * agent as tearing down, so an admission sees the agent either in the
     * deployment records or in {@link #tearingDown} — never in neither.
     */
    private AtomicInteger admissionLock(String userId) {
        return pendingCreations.computeIfAbsent(userId == null ? "" : userId, key -> new AtomicInteger());
    }

    /**
     * Gives back a slot {@link #reserveCreation} took, once setup has finished
     * either way.
     */
    public void releaseCreation(String userId) {
        if (maxLivePerUser <= 0) {
            return;
        }
        AtomicInteger pending = pendingCreations.get(userId == null ? "" : userId);
        if (pending != null) {
            synchronized (pending) {
                if (pending.get() > 0) {
                    pending.decrementAndGet();
                }
            }
        }
    }

    private String capRefusal(String userId, int pendingCreations) {
        return capRefusal(userId, pendingCreations, null);
    }

    private String capRefusal(String userId, int pendingCreations, List<GoneLeftover> goneLeftovers) {
        if (maxLivePerUser <= 0) {
            return null;
        }
        long live;
        try {
            live = liveStandaloneAgents(userId, goneLeftovers) + pendingCreations;
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Could not count a user's standalone sub-agents — refusing creation: %s", sanitize(e.getMessage()));
            return "⚠️ Your deployed sub-agents could not be counted right now, so no new one was created. Try again later.";
        }
        if (live >= maxLivePerUser) {
            return ("⚠️ You already have %d sub-agents deployed outside group discussions, the most allowed (%d). "
                    + "Tear one down with teardown_agent, or end the conversations that created them, before creating another.")
                    .formatted(live, maxLivePerUser);
        }
        return null;
    }

    /**
     * How many standalone sub-agents created for {@code userId} are deployed now.
     */
    long liveStandaloneAgents(String userId) throws IResourceStore.ResourceStoreException {
        return liveStandaloneAgents(userId, null);
    }

    /**
     * As {@link #liveStandaloneAgents(String)}, adding to {@code goneLeftovers}
     * (when not {@code null}) each counted agent whose conversation is gone and
     * whose own retain flag is {@code false}.
     */
    private long liveStandaloneAgents(String userId, List<GoneLeftover> goneLeftovers) throws IResourceStore.ResourceStoreException {
        if (userId == null) {
            return 0;
        }
        List<DeploymentInfo> deployed = deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
        Set<String> agentIds = new LinkedHashSet<>();
        for (DeploymentInfo info : deployed) {
            if (info != null && info.getAgentId() != null) {
                agentIds.add(info.getAgentId());
            }
        }
        // Plus what this node's runtime is deploying or serves without a record yet: a
        // deployment is recorded only once it is READY, and setup stops waiting for it
        // after its timeout and gives the creation's reservation back. Counted here, an
        // agent still loading keeps its slot until its record takes it over.
        agentIds.addAll(deployingAgentIds());
        long live = 0;
        Map<String, StoredEnd> ends = new HashMap<>();
        for (String agentId : agentIds) {
            // Not originOf: its fail-safe null would leave an unreadable agent out of
            // the count and admit a creation over the cap.
            DynamicOrigin origin = originForCount(agentId);
            if (origin != null && origin.getCreatedInGroupConversationId() == null && userId.equals(origin.getCreatedForUserId())
                    && countsAgainstCap(agentId, origin, ends, goneLeftovers)) {
                live++;
            }
        }
        return live;
    }

    /**
     * Whether a standalone agent of the user takes a slot. Not when it outlived a
     * conversation stored as {@code ENDED} without being retained: the end tears
     * such an agent down, so one still deployed is a leftover — created before that
     * cleanup existed, or one whose teardown failed — and not something the user
     * keeps; counted, users with leftovers from before the upgrade would start at
     * the cap. Everything else counts. A retained agent outlives its conversation
     * by design: the cap is the only bound on how many a user keeps. So does an
     * agent whose origin names no conversation, one whose conversation's state
     * cannot be read, and one whose conversation is gone: a purge deletes the
     * conversation after its cleanup, so a teardown skipped there would otherwise
     * leave an agent that is neither counted nor ever cleaned up (the cap fails
     * closed). Such an agent is added to {@code goneLeftovers} when its own retain
     * flag is {@code false}, for {@link #reserveCreation} to retire; one without a
     * flag (created before the flag existed) is never retired automatically, since
     * its retention was recorded only in the deleted conversation. Each
     * conversation is read once per count.
     */
    private boolean countsAgainstCap(String agentId, DynamicOrigin origin, Map<String, StoredEnd> ends, List<GoneLeftover> goneLeftovers) {
        String conversationId = origin.getCreatedInConversationId();
        if (origin.isRetained() || conversationId == null) {
            return true;
        }
        StoredEnd end = ends.computeIfAbsent(conversationId, this::storedEnd);
        if (end == StoredEnd.ENDED) {
            return false;
        }
        if (end == StoredEnd.GONE && goneLeftovers != null && Boolean.FALSE.equals(origin.getRetained())) {
            goneLeftovers.add(new GoneLeftover(agentId, conversationId));
        }
        return true;
    }

    /**
     * The agents this node's runtime holds in a state that is or will become a
     * deployment ({@code IN_PROGRESS} or {@code READY}), in any environment. A
     * failure propagates, so {@link #capRefusal} refuses.
     */
    private Set<String> deployingAgentIds() throws IResourceStore.ResourceStoreException {
        Set<String> agentIds = new LinkedHashSet<>();
        if (agentFactory == null) {
            return agentIds;
        }
        try {
            for (Environment environment : Environment.values()) {
                List<IAgent> agents = agentFactory.getAllDeployedAgents(environment);
                for (IAgent agent : agents != null ? agents : List.<IAgent>of()) {
                    Deployment.Status status = agent != null ? agent.getDeploymentStatus() : null;
                    if ((status == Deployment.Status.IN_PROGRESS || status == Deployment.Status.READY) && agent.getAgentId() != null) {
                        agentIds.add(agent.getAgentId());
                    }
                }
            }
        } catch (ServiceException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
        return agentIds;
    }

    /**
     * The agent's {@code dynamicOrigin} for the cap: {@code null} when it has none
     * or no longer exists (a stale deployment record), and a failure to read it
     * propagates, so {@link #capRefusal} refuses.
     */
    private DynamicOrigin originForCount(String agentId) throws IResourceStore.ResourceStoreException {
        try {
            IResourceStore.IResourceId current = agentStore.getCurrentResourceId(agentId);
            AgentConfiguration configuration = current != null ? agentStore.read(agentId, current.getVersion()) : null;
            return configuration != null ? configuration.getDynamicOrigin() : null;
        } catch (IResourceStore.ResourceNotFoundException gone) {
            return null;
        }
    }

    /**
     * Tears down what the conversation created and did not retain, reading its
     * stored memory. For the end and delete paths that hold only the id.
     */
    public void cleanup(String conversationId) {
        List<String> batch = batchedCleanups.get();
        if (batch != null) {
            if (conversationId != null) {
                batch.add(conversationId);
            }
            return;
        }
        cleanupInSweep(conversationId, null);
    }

    /**
     * The conversations whose {@link #cleanup(String)} is deferred to the end of
     * the {@link #batchCleanups} running on this thread, or {@code null}.
     */
    private final ThreadLocal<List<String>> batchedCleanups = new ThreadLocal<>();

    /**
     * Runs {@code work} — a bulk end — deferring every {@link #cleanup(String)} it
     * makes on this thread until it is over, then serves them all from one
     * {@link OriginIndex}: each deployed agent is read once for the whole batch,
     * not once per ended conversation. The index is built after the last end, as a
     * sweep's is. A nested call runs inside the outer batch.
     */
    public void batchCleanups(Runnable work) {
        if (batchedCleanups.get() != null) {
            work.run();
            return;
        }
        List<String> deferred = new ArrayList<>();
        batchedCleanups.set(deferred);
        try {
            work.run();
        } finally {
            batchedCleanups.remove();
            OriginIndex index = newOriginIndex();
            for (String conversationId : new LinkedHashSet<>(deferred)) {
                try {
                    cleanupInSweep(conversationId, index);
                } catch (RuntimeException e) {
                    LOGGER.warnf("[DYNAMIC] Could not tear down the sub-agents of ended conversation %s: %s", sanitize(conversationId),
                            sanitize(e.getMessage()));
                }
            }
        }
    }

    /**
     * As {@link #cleanup(String)}, finding the origin-tagged agents in
     * {@code index} instead of reading every deployed agent for this one
     * conversation. For a sweep that ends many conversations: it builds one index
     * ({@link #newOriginIndex()}) and passes it to each call. {@code null} reads
     * the deployments for this conversation alone.
     */
    public void cleanupInSweep(String conversationId, OriginIndex index) {
        if (conversationId == null) {
            return;
        }
        String owner = null;
        Set<String> handled = new HashSet<>();
        Set<String> retained = Set.of();
        boolean retentionKnown = false;
        boolean originScanNeeded = true;
        try {
            ConversationMemorySnapshot snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (snapshot != null) {
                owner = snapshot.getUserId();
                IConversationMemory memory = ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot);
                List<String> created = DynamicAgentToolsProvider.seedCreatedAgentIds(memory);
                retained = DynamicAgentToolsProvider.seedRetainedAgentIds(memory, created);
                cleanup(conversationId, memory);
                handled.addAll(created);
                retentionKnown = true;
                // The scan below reads every deployed agent. A sweep's index has read them
                // already; a single end pays it only when the conversation has created a
                // sub-agent or its agent could have.
                originScanNeeded = index != null || DynamicAgentToolsProvider.hasSubAgentHistory(memory)
                        || anyVersionMayCreateSubAgents(memory, snapshot.getAgentId(), snapshot.getAgentVersion());
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            // gone already: which agents were retained is gone with it
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Could not read conversation %s to tear down its sub-agents: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
        }
        // The stored snapshot misses an agent a turn created and never stored — a turn
        // cancelled or abandoned while the end ran, on any node. The agent's own
        // dynamicOrigin is durable the moment it exists, so the end also tears down
        // every deployed agent whose origin names this conversation: whichever of the
        // end and the turn's finalization runs last still finds it.
        if (!retentionKnown) {
            // Retention lives in the conversation's memory only. Without it the origin
            // scan could permanently delete an agent the model asked to keep, so the
            // destructive fallback does not run; the agents a turn creates after this
            // are still caught by tearDownIfEnded.
            LOGGER.warnf("[DYNAMIC] Conversation %s could not be read; its sub-agents are found by the snapshot only, not by origin",
                    sanitize(conversationId));
            return;
        }
        if (!originScanNeeded) {
            return;
        }
        for (String agentId : index != null ? index.tagged(conversationId, owner) : originTagged(conversationId, owner)) {
            if (!handled.contains(agentId) && !retained.contains(agentId)) {
                teardown(agentId, conversationId);
            }
        }
    }

    /**
     * Whether any version the conversation ever ran on can have created a
     * sub-agent: the current one and every version its stored steps record (the
     * version of each step, and the version it moved from). A turn that created a
     * sub-agent and was never stored may have run on a version the conversation has
     * since left, and the stored history does not list what it created.
     */
    private boolean anyVersionMayCreateSubAgents(IConversationMemory memory, String agentId, Integer currentVersion) {
        Set<Integer> versions = new LinkedHashSet<>();
        if (currentVersion != null) {
            versions.add(currentVersion);
        }
        var allSteps = memory.getAllSteps();
        if (allSteps != null) {
            List<IData<Object>> recorded = allSteps.getExactDataPerStep(MemoryKeys.AGENT_VERSION.key());
            if (recorded != null) {
                for (IData<Object> entry : recorded) {
                    if (entry != null && entry.getResult() instanceof Number number) {
                        versions.add(number.intValue());
                    }
                }
            }
            List<IData<Object>> switches = allSteps.getExactDataPerStep(MemoryKeys.AGENT_VERSION_CHANGE.key());
            if (switches != null) {
                for (IData<Object> entry : switches) {
                    if (entry != null && entry.getResult() instanceof Map<?, ?> change && change.get("from") instanceof Number from) {
                        versions.add(from.intValue());
                    }
                }
            }
        }
        if (versions.isEmpty()) {
            // Nothing says which version ran: mayCreateSubAgents answers true for that.
            return mayCreateSubAgents(agentId, null);
        }
        for (Integer version : versions) {
            if (mayCreateSubAgents(agentId, version)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code agentVersion} of {@code agentId} can have created a standalone
     * sub-agent: one of its LLM tasks enables built-in tools with a whitelist that
     * names {@code create_sub_agent} or is omitted (omitted counts, since a member
     * conversation turned directly by its owner may still see a group policy).
     * {@code true} whenever that cannot be shown to be false — no stores, no agent
     * id, an agent, workflow or LLM configuration that could not be read — so a
     * failed read only costs the scan it would have saved. Agent versions are
     * immutable, and {@link WorkflowTraversal} caches the complete traversals it
     * returns, so most ends answer from memory.
     */
    boolean mayCreateSubAgents(String agentId, Integer agentVersion) {
        if (workflowStore == null || resourceClientLibrary == null || agentId == null || agentVersion == null) {
            return true;
        }
        List<WorkflowTraversal.StepConfig<LlmConfiguration>> steps;
        try {
            steps = WorkflowTraversal.discoverCompleteConfigs(new ConversationMemory(agentId, agentVersion, null), LLM_STEP_TYPE,
                    LlmConfiguration.class, agentStore, workflowStore, resourceClientLibrary);
        } catch (RuntimeException e) {
            return true;
        }
        if (steps == null) {
            return true;
        }
        for (var step : steps) {
            LlmConfiguration config = step.config();
            if (config == null || config.tasks() == null) {
                return true;
            }
            for (LlmConfiguration.Task task : config.tasks()) {
                if (task == null || !Boolean.TRUE.equals(task.getEnableBuiltInTools())) {
                    continue;
                }
                List<String> whitelist = task.getBuiltInToolsWhitelist();
                if (whitelist == null || whitelist.isEmpty() || whitelist.contains("create_sub_agent")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The deployed agents whose {@code dynamicOrigin} names {@code conversationId}
     * and no discussion — scoped to the conversation's owner when known, through
     * the same deployment lookup the per-user cap uses. Empty when the deployments
     * cannot be read (logged; the snapshot path above still ran).
     */
    List<String> originTagged(String conversationId, String owner) {
        List<String> tagged = new ArrayList<>();
        try {
            for (String agentId : deployedAgentIds()) {
                DynamicOrigin origin = originOf(agentId);
                if (isTaggedFor(origin, conversationId, owner)) {
                    tagged.add(agentId);
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Could not list the deployed sub-agents of conversation %s: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
        }
        return tagged;
    }

    private Set<String> deployedAgentIds() throws IResourceStore.ResourceStoreException {
        Set<String> agentIds = new LinkedHashSet<>();
        for (DeploymentInfo info : deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)) {
            if (info != null && info.getAgentId() != null) {
                agentIds.add(info.getAgentId());
            }
        }
        return agentIds;
    }

    /**
     * Whether {@code origin} makes the agent a standalone, non-retained sub-agent
     * of {@code conversationId} (and of {@code owner}, when known). A retained
     * agent stays: retention may exist only in a turn that was never stored, so the
     * flag on the agent itself is what the origin search reads.
     */
    private static boolean isTaggedFor(DynamicOrigin origin, String conversationId, String owner) {
        return origin != null && !origin.isRetained() && isStandaloneOf(origin, conversationId, owner);
    }

    /**
     * Whether {@code origin} makes the agent a standalone sub-agent of
     * {@code conversationId} (and of {@code owner}, when known), retained or not.
     */
    private static boolean isStandaloneOf(DynamicOrigin origin, String conversationId, String owner) {
        return origin != null && origin.getCreatedInGroupConversationId() == null && conversationId.equals(origin.getCreatedInConversationId())
                && (owner == null || owner.equals(origin.getCreatedForUserId()));
    }

    /** A fresh {@link OriginIndex}; nothing is read until its first lookup. */
    public OriginIndex newOriginIndex() {
        return new OriginIndex();
    }

    /**
     * The deployed agents' {@code dynamicOrigin}s, read once — on the first lookup
     * — and grouped by the conversation that created them. One sweep ending many
     * conversations reads every deployed agent once instead of once per
     * conversation. A snapshot: teardown still re-reads each agent's origin and
     * retain flag under its lease before touching it, and the retain flag read here
     * filters nothing. Build it after the conversations it serves were ended: an
     * agent deployed before an end is then in it, and one whose setup finishes
     * after the end is torn down by {@link #afterSetup}. Not thread-safe: one
     * sweep, one thread.
     */
    public final class OriginIndex {
        /** How often one sweep tries to read the deployed agents' origins. */
        static final int MAX_LOADS = 3;

        private Map<String, List<Map.Entry<String, DynamicOrigin>>> byConversation;
        /**
         * Failed loads so far: a later lookup retries until {@link #MAX_LOADS}, so a
         * store that recovers during the sweep still serves the conversations after it.
         * A complete load is kept for the whole sweep.
         */
        private int failedLoads;
        /**
         * Whether the last load listed the deployments but could not read some agent's
         * origin. Such an index is used — it still serves every agent it could read —
         * but counts as a failed load, so a later lookup reads again within
         * {@link #MAX_LOADS}: an agent left out would otherwise stay out for the rest
         * of the sweep, even after the store recovered.
         */
        private boolean incomplete;
        /**
         * The indexed origin of every agent an earlier load of this sweep read, by
         * agent id. A reread that cannot read an agent keeps its entry from here, so a
         * retry never loses an agent an earlier load found; an entry is replaced or
         * dropped only on a successful read, or when the agent is no longer listed as
         * deployed.
         */
        private final Map<String, DynamicOrigin> indexedOrigins = new HashMap<>();

        private OriginIndex() {
        }

        List<String> tagged(String conversationId, String owner) {
            if ((byConversation == null || incomplete) && failedLoads < MAX_LOADS) {
                load();
            }
            if (byConversation == null) {
                // As originTagged: logged, and the snapshot path still ran.
                return List.of();
            }
            List<String> tagged = new ArrayList<>();
            for (Map.Entry<String, DynamicOrigin> entry : byConversation.getOrDefault(conversationId, List.of())) {
                // Not filtered on the retain flag read when the index was built: an
                // unretain_agent since then stored retained=false, and nothing else would
                // name the agent. teardownLocked reads the flag again under the agent's
                // lease, so one still retained stays.
                if (isStandaloneOf(entry.getValue(), conversationId, owner)) {
                    tagged.add(entry.getKey());
                }
            }
            return tagged;
        }

        private void load() {
            Map<String, List<Map.Entry<String, DynamicOrigin>>> index = new HashMap<>();
            Map<String, DynamicOrigin> origins = new HashMap<>();
            try {
                int unreadable = 0;
                for (String agentId : deployedAgentIds()) {
                    // Not originOf: its null would make an unreadable agent look like one
                    // without an origin, and the index would leave it out for the whole sweep.
                    // A gone agent (originForCount's null) is left out; a read failure marks
                    // the index incomplete and keeps what an earlier load read for it.
                    DynamicOrigin origin;
                    try {
                        origin = originForCount(agentId);
                    } catch (Exception e) {
                        unreadable++;
                        LOGGER.debugf("[DYNAMIC] Could not read agent '%s' for its origin: %s", sanitize(agentId), sanitize(e.getMessage()));
                        origin = indexedOrigins.get(agentId);
                    }
                    if (origin != null && origin.getCreatedInConversationId() != null && origin.getCreatedInGroupConversationId() == null) {
                        DynamicOrigin indexed = origin;
                        origins.put(agentId, indexed);
                        index.computeIfAbsent(indexed.getCreatedInConversationId(), k -> new ArrayList<>()).add(Map.entry(agentId, indexed));
                    }
                }
                byConversation = index;
                indexedOrigins.clear();
                indexedOrigins.putAll(origins);
                incomplete = unreadable > 0;
                if (incomplete) {
                    failedLoads++;
                    LOGGER.warnf("[DYNAMIC] Could not read the origin of %d deployed agent(s) for this sweep (attempt %d of %d)", unreadable,
                            failedLoads, MAX_LOADS);
                }
            } catch (Exception e) {
                failedLoads++;
                LOGGER.warnf("[DYNAMIC] Could not list the deployed sub-agents for this sweep (attempt %d of %d): %s", failedLoads,
                        MAX_LOADS, sanitize(e.getMessage()));
            }
        }
    }

    /**
     * Why a sub-agent may not be created in {@code conversationId} now, or
     * {@code null}: an ended conversation creates none. Checked before setup; an
     * agent created while the end ran is caught by {@link #tearDownIfEnded}.
     */
    public String endedRefusal(String conversationId) {
        return switch (endState(conversationId)) {
            case ENDED -> "⚠️ This conversation has ended or no longer exists, so no sub-agent was created.";
            // Not known to be open: the agent would be deployed before the post-setup
            // check, which may then fail to read the state the same way.
            case UNKNOWN -> "⚠️ Whether this conversation is still open could not be checked right now, so no sub-agent was created. "
                    + "Try again shortly.";
            case OPEN -> null;
        };
    }

    /**
     * After setup: when the conversation ended while the agent was being created,
     * tears it down at once — the end's cleanup may already have run.
     *
     * @return {@code true} when the agent was torn down
     */
    public boolean tearDownIfEnded(String conversationId, String agentId) {
        AfterSetup outcome = afterSetup(conversationId, agentId);
        return outcome != AfterSetup.OPEN && outcome != AfterSetup.UNCONFIRMED;
    }

    /** What {@link #afterSetup} found and did. */
    public enum AfterSetup {
        /** The conversation is open (or the agent retained): use the agent. */
        OPEN,
        /** The conversation ended and the agent is gone. */
        TORN_DOWN,
        /**
         * The conversation ended, but the teardown was skipped (the agent's cluster
         * lease was unavailable or degraded, or it changed meanwhile) and the agent is
         * still there: the caller must track it so a later cleanup finds it. Also a
         * delete that failed with its outcome unreadable: the agent is undeployed and
         * may be gone, and an unconfirmed pending-delete marker decides later.
         */
        LEFT_DEPLOYED,
        /**
         * Whether the conversation is still open could not be read, even on a retry:
         * the agent is neither used nor torn down. The caller must track it like
         * {@link #LEFT_DEPLOYED}, so the conversation's end — or, if this turn is not
         * stored, the turn's own settlement — decides once the store answers.
         */
        UNCONFIRMED
    }

    /**
     * As {@link #tearDownIfEnded}, telling a teardown that happened from one that
     * was skipped — reported as torn down, a skipped agent was tracked nowhere.
     */
    public AfterSetup afterSetup(String conversationId, String agentId) {
        if (agentId == null) {
            return AfterSetup.OPEN;
        }
        EndState state = endState(conversationId);
        if (state == EndState.UNKNOWN) {
            // Once more: a store blip should not cost the agent its first message.
            state = endState(conversationId);
        }
        if (state == EndState.UNKNOWN) {
            // Not known to be open, so not used; not known to be over, so not deleted.
            return AfterSetup.UNCONFIRMED;
        }
        if (state == EndState.OPEN) {
            return AfterSetup.OPEN;
        }
        DynamicOrigin origin = originOf(agentId);
        if (origin != null && origin.isRetained()) {
            // Asked to be kept: it outlives its conversation by design.
            return AfterSetup.OPEN;
        }
        return teardown(agentId, conversationId) ? AfterSetup.TORN_DOWN : AfterSetup.LEFT_DEPLOYED;
    }

    /**
     * Whether the conversation is over: stored {@code ENDED}, or confirmed gone. A
     * purge deletes the snapshot after its own cleanup, so an agent whose setup
     * finished after that scan finds no conversation at all — and must be torn
     * down, not kept. Gone means confirmed: a state read that finds nothing and a
     * snapshot read that finds nothing. A store that fails to answer is not "gone"
     * — nothing is torn down then (logged).
     */
    public boolean isEndedOrGone(String conversationId) {
        return endState(conversationId) == EndState.ENDED;
    }

    /**
     * Whether the conversation is open, over ({@link #isEnded}) or could not be
     * read. Unknown never counts as ended (nothing is torn down on it); the
     * pre-creation check refuses on it ({@link #endedRefusal}).
     */
    private enum EndState {
        OPEN, ENDED, UNKNOWN
    }

    private EndState endState(String conversationId) {
        if (conversationId == null) {
            return EndState.OPEN;
        }
        return switch (storedEnd(conversationId)) {
            case OPEN -> EndState.OPEN;
            // Gone is over too: a purge deletes the conversation after its own cleanup.
            case ENDED, GONE -> EndState.ENDED;
            case UNKNOWN -> EndState.UNKNOWN;
        };
    }

    /**
     * What the store says of a conversation, telling one stored as ended from one
     * that is gone: the teardown paths treat both as over ({@link #endState}), the
     * cap exempts only the first ({@link #countsAgainstCap}).
     */
    private enum StoredEnd {
        OPEN, ENDED, GONE, UNKNOWN
    }

    private StoredEnd storedEnd(String conversationId) {
        try {
            ConversationState state = conversationMemoryStore.getConversationState(conversationId);
            if (state != null) {
                return state == ConversationState.ENDED ? StoredEnd.ENDED : StoredEnd.OPEN;
            }
            // No state of its own (a legacy document): the snapshot decides.
            var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (snapshot == null) {
                return StoredEnd.GONE;
            }
            return snapshot.getConversationState() == ConversationState.ENDED ? StoredEnd.ENDED : StoredEnd.OPEN;
        } catch (IResourceStore.ResourceNotFoundException gone) {
            return StoredEnd.GONE;
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Could not read the state of conversation %s; not treating it as ended: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
            return StoredEnd.UNKNOWN;
        }
    }

    /**
     * Tears down what the conversation in {@code memory} created and did not
     * retain.
     */
    public void cleanup(String conversationId, IConversationMemory memory) {
        if (conversationId == null || memory == null) {
            return;
        }
        List<String> created;
        Set<String> retained;
        try {
            created = DynamicAgentToolsProvider.seedCreatedAgentIds(memory);
            if (created.isEmpty()) {
                return;
            }
            retained = DynamicAgentToolsProvider.seedRetainedAgentIds(memory, created);
        } catch (RuntimeException e) {
            LOGGER.warnf("[DYNAMIC] Could not read the sub-agents conversation %s created: %s", sanitize(conversationId), sanitize(e.getMessage()));
            return;
        }
        for (String agentId : created) {
            if (agentId == null) {
                continue;
            }
            // The agent's own flag decides (teardown reads it): stored memory can be
            // older than an unretain_agent in a turn that was never stored. Only an
            // agent created before the flag existed falls back to memory's list.
            if (retained.contains(agentId) && legacyRetention(agentId)) {
                continue;
            }
            teardown(agentId, conversationId);
        }
    }

    /**
     * Whether the agent carries no retain flag of its own (created before it
     * existed).
     */
    private boolean legacyRetention(String agentId) {
        DynamicOrigin origin = originOf(agentId);
        return origin == null || origin.getRetained() == null;
    }

    /**
     * @return {@code true} only when the agent was deleted here; {@code false} when
     *         it was kept for any reason (retained, not this conversation's, the
     *         lease unavailable or lost, a failure)
     */
    private boolean teardown(String agentId, String conversationId) {
        // Held across reading the flag, undeploying and deleting, cluster-wide: a
        // retain_agent in between (on any node) would otherwise report success for an
        // agent deleted anyway.
        boolean[] deleted = new boolean[1];
        try {
            boolean guarded = SubAgentLocks.withGuard(leaseManager, agentId, held -> {
                if (!held.coordinated()) {
                    // Clustered, but the lease manager is degraded (NATS unreachable) and
                    // handed out a node-local handle: another node's retain cannot be ruled
                    // out, so the agent is kept (fail safe) for a later cleanup.
                    LOGGER.warnf("[DYNAMIC] Cluster lease of sub-agent '%s' is unfenced (degraded) — not torn down this time (conversation %s)",
                            sanitize(agentId), sanitize(conversationId));
                    countCleanup("skipped");
                    return true;
                }
                deleted[0] = teardownLocked(agentId, conversationId, held);
                return true;
            }, () -> false);
            if (!guarded) {
                // Never delete unprotected: a retain may be in flight elsewhere. The agent
                // is left for the next cleanup of this conversation.
                LOGGER.warnf("[DYNAMIC] Sub-agent '%s' is being changed elsewhere — not torn down this time (conversation %s)",
                        sanitize(agentId), sanitize(conversationId));
                countCleanup("skipped");
            }
        } finally {
            SubAgentLocks.clearTearingDown(agentId);
        }
        return deleted[0];
    }

    /** @return whether the agent was deleted */
    private boolean teardownLocked(String agentId, String conversationId, SubAgentLocks.Guard guard) {
        // Version and origin in one read from the primary, under the guard: a lagging
        // secondary could still answer the version before a retain_agent stored
        // retained=true, and both this read and the recheck before the delete would
        // agree on it.
        IAgentStore.CurrentAgent read;
        try {
            read = agentStore.readCurrentOnPrimary(agentId);
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Sub-agent '%s' cannot be read from the primary — kept (conversation %s): %s", sanitize(agentId),
                    sanitize(conversationId), sanitize(e.getMessage()));
            countCleanup("failed");
            return false;
        }
        Integer versionRead = read != null ? read.version() : null;
        DynamicOrigin origin = read != null && read.configuration() != null ? read.configuration().getDynamicOrigin() : null;
        if (origin != null && origin.isRetained()) {
            // The flag on the agent is the authority (retain_agent / unretain_agent
            // write it at once); it may be newer than any stored memory.
            LOGGER.debugf("[DYNAMIC] Agent '%s' is retained — kept", sanitize(agentId));
            countCleanup("retained");
            return false;
        }
        if (origin == null || origin.getCreatedInGroupConversationId() != null || !conversationId.equals(origin.getCreatedInConversationId())) {
            // No verifiable origin (every agent create_sub_agent deploys carries one), a
            // discussion's agent (the group engine's to clean up) or another
            // conversation's: not ours to touch.
            LOGGER.debugf("[DYNAMIC] Agent '%s' is not a standalone sub-agent of conversation %s — left alone", sanitize(agentId),
                    sanitize(conversationId));
            return false;
        }
        if (versionRead == null) {
            LOGGER.warnf("[DYNAMIC] The version of sub-agent '%s' cannot be read — kept (conversation %s)", sanitize(agentId),
                    sanitize(conversationId));
            countCleanup("failed");
            return false;
        }
        SubAgentLocks.markTearingDown(agentId);
        List<FlippedRecord> flipped = new ArrayList<>();
        // This teardown's intent id, also the write token of the records it flips: the
        // pending-delete sweep puts a record back only while it still carries it.
        String intentId = PendingSubAgentDeletes.newIntentId();
        // Set once the intent is recorded: from then on the sweep owns whatever this
        // teardown cannot finish.
        boolean intentRecorded = false;
        boolean deleted = false;
        // Set just before the permanent delete: on MongoDB it removes the current
        // version, then the history, with no transaction between them.
        boolean deleteStarted = false;
        // Set when the delete failed and the primary could not say whether it removed
        // the current version: the records then stay undeployed and the intent decides.
        boolean leftToSweep = false;
        // Counted against its user's cap until the delete is final: from here the
        // records stop counting it, and a failed teardown puts them back.
        AtomicInteger tearing = tearingDownByUser.computeIfAbsent(
                origin.getCreatedForUserId() == null ? "" : origin.getCreatedForUserId(), key -> new AtomicInteger());
        // Under the admission monitor: an admission reads this count and then the
        // deployment records, so one running now either sees the records before they
        // are flipped below or this count — the agent keeps its slot either way.
        synchronized (admissionLock(origin.getCreatedForUserId())) {
            tearing.incrementAndGet();
        }
        try {
            if (!guard.stillHeld()) {
                LOGGER.warnf("[DYNAMIC] Lost the lease of sub-agent '%s' before undeploying it — kept (conversation %s)", sanitize(agentId),
                        sanitize(conversationId));
                countCleanup("skipped");
                return false;
            }
            // The records first, the registry second (as TeardownAgentTool does): the
            // deployment sweep deploys what is recorded deployed and not served, so a
            // sweep between the registry drop and the record delete would deploy the
            // agent again — and could keep serving it after its config is deleted. In
            // every environment: an administrator may have deployed the agent to test
            // too, and its config is deleted for all of them. A record that cannot be
            // read or flipped stops the teardown (the finally puts back what was
            // flipped): undeploying under a record still saying deployed is the race.
            List<FlippedRecord> toFlip = deployedRecords(agentId, versionRead);
            if (toFlip == null) {
                countCleanup("failed");
                return false;
            }
            if (pendingDeletes != null) {
                // Write-ahead, before anything changes: a crash, or a failure of any later
                // step or marker write, leaves the agent to the pending-delete sweep, which
                // finishes the delete or puts these records back. Not recorded, nothing is
                // started.
                List<String> restore = toFlip.stream()
                        .map(record -> PendingSubAgentDeletes.deploymentRecord(record.environment(), record.version(), intentId)).toList();
                if (!pendingDeletes.recordIntent(agentId, intentId, restore, false)) {
                    countCleanup("failed");
                    return false;
                }
                intentRecorded = true;
            }
            if (!markRecordsUndeployed(agentId, toFlip, intentId, flipped)) {
                countCleanup("failed");
                return false;
            }
            for (Environment environment : Environment.values()) {
                agentFactory.undeployAgent(environment, agentId, null);
            }
            // Last checks before the irreversible step: the lease is still ours, and
            // the agent is unchanged and still not retained. An agent kept here gets
            // its records back (finally below), so the sweep deploys it again.
            if (!guard.stillHeld()) {
                LOGGER.warnf("[DYNAMIC] Lost the lease of sub-agent '%s' before deleting it — undeployed, not deleted (conversation %s)",
                        sanitize(agentId), sanitize(conversationId));
                countCleanup("skipped");
                return false;
            }
            // From the primary again; unreadable keeps the agent (latest stays null).
            IAgentStore.CurrentAgent now = readCurrentOnPrimaryOrNull(agentId);
            DynamicOrigin latest = now != null && now.configuration() != null ? now.configuration().getDynamicOrigin() : null;
            Integer versionNow = now != null ? now.version() : null;
            if (latest == null || latest.isRetained() || !versionRead.equals(versionNow)) {
                LOGGER.warnf("[DYNAMIC] Sub-agent '%s' was retained or changed while it was undeployed — not deleted (conversation %s)",
                        sanitize(agentId), sanitize(conversationId));
                countCleanup(latest != null && latest.isRetained() ? "retained" : "skipped");
                return false;
            }
            deleteStarted = true;
            agentStore.deleteAllPermanently(agentId);
            deleted = true;
            dropFromRuntime(agentId);
            retireDescriptor(agentId, conversationId);
            boolean recordsLeft = false;
            try {
                deploymentStore.deleteDeploymentInfos(agentId);
            } catch (Exception e) {
                LOGGER.warnf("[DYNAMIC] Could not clear the deployment record(s) of sub-agent '%s': %s", sanitize(agentId), sanitize(e.getMessage()));
                recordsLeft = true;
            }
            settle(agentId, intentId, intentRecorded, false, recordsLeft);
            LOGGER.infof("[DYNAMIC] Tore down sub-agent '%s' when conversation %s ended", sanitize(agentId), sanitize(conversationId));
            countCleanup("deleted");
            return true;
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Could not tear down sub-agent '%s' of conversation %s: %s", sanitize(agentId), sanitize(conversationId),
                    sanitize(e.getMessage()));
            CurrentVersion current = deleted || !deleteStarted ? CurrentVersion.EXISTS : currentVersion(agentId);
            if (current == CurrentVersion.GONE) {
                // A partial delete: the current version is gone, so the agent can no
                // longer run, but its history may remain. Its records stay undeployed —
                // put back, they would name an agent without a configuration, and no
                // later cleanup could find it by its origin. The history delete is
                // retried once here.
                deleted = true;
                dropFromRuntime(agentId);
                retireDescriptor(agentId, conversationId);
                finishPartialDelete(agentId, intentId, intentRecorded);
                countCleanup("deleted");
                return true;
            }
            if (current == CurrentVersion.UNREADABLE && intentRecorded) {
                // Not known to have survived: the current version may be gone and only the
                // history left (MongoDB removes them in two steps). Putting the records back
                // would then name a missing configuration. They stay undeployed, and the
                // intent recorded before the delete is the marker the sweep decides from the
                // primary: gone, it finishes the cleanup; still there, it puts these records
                // back.
                leftToSweep = true;
                dropFromRuntime(agentId);
                countCleanup("pending");
                return false;
            }
            countCleanup(deleted ? "deleted" : "failed");
            return false;
        } finally {
            if (!deleted && !leftToSweep) {
                // Kept (lease lost, retained or changed, a failure): no agent is left
                // with a record saying undeployed, and no intent is left to put back what
                // is back already.
                boolean allRestored = restoreRecords(agentId, flipped, intentId);
                if (intentRecorded && allRestored) {
                    pendingDeletes.withdrawIntent(agentId, intentId);
                }
                // A record that could not be put back still carries the intent's token:
                // the intent stays, and the sweep puts it back.
            }
            tearing.decrementAndGet();
        }
    }

    /**
     * Drops the agent from this node's runtime once more, after its current version
     * is deleted. The undeploy before the delete is not enough on its own: a
     * deployment sweep that read the agent's record as deployed before it was
     * flipped can claim a fresh runtime slot after that undeploy and load the
     * configuration before the delete, then publish the agent — whose configuration
     * and records are then gone, so nothing on a single node would ever remove it.
     * Dropped here, a deployment that claimed its slot before this call loses it
     * (the factory publishes only over its own placeholder), and one that claims a
     * slot after it loads after the delete and fails. Best effort: a failure is
     * logged, the delete stands.
     */
    private void dropFromRuntime(String agentId) {
        for (Environment environment : Environment.values()) {
            try {
                agentFactory.undeployAgent(environment, agentId, null);
            } catch (Exception e) {
                LOGGER.warnf("[DYNAMIC] Could not drop deleted sub-agent '%s' from the %s runtime: %s", sanitize(agentId), environment,
                        sanitize(e.getMessage()));
            }
        }
    }

    private enum CurrentVersion {
        GONE, EXISTS, UNREADABLE
    }

    /**
     * Whether the agent still has a current version after a failed delete — gone,
     * there, or unreadable, which is neither. Read from the primary: a lagging
     * secondary that still shows the configuration would make a partial delete look
     * like a failed one.
     */
    private CurrentVersion currentVersion(String agentId) {
        try {
            return agentStore.hasCurrentVersionOnPrimary(agentId) ? CurrentVersion.EXISTS : CurrentVersion.GONE;
        } catch (Exception unreadable) {
            return CurrentVersion.UNREADABLE;
        }
    }

    /**
     * After a permanent delete that removed the current version and then failed:
     * retries the delete once (idempotent: it removes what is left of the history)
     * and clears the deployment records. What still fails is recorded as a pending
     * delete ({@link PendingSubAgentDeletes}), which a later sweep retries; the
     * records stay undeployed either way.
     */
    private void finishPartialDelete(String agentId, String intentId, boolean intentRecorded) {
        boolean historyLeft = false;
        boolean recordsLeft = false;
        try {
            agentStore.deleteAllPermanently(agentId);
        } catch (Exception e) {
            historyLeft = true;
            LOGGER.errorf("[DYNAMIC] Sub-agent '%s' is deleted, but its version history could not be removed: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
        }
        try {
            deploymentStore.deleteDeploymentInfos(agentId);
        } catch (Exception e) {
            recordsLeft = true;
            LOGGER.warnf("[DYNAMIC] Could not clear the deployment record(s) of sub-agent '%s': %s", sanitize(agentId), sanitize(e.getMessage()));
        }
        settle(agentId, intentId, intentRecorded, historyLeft, recordsLeft);
    }

    /**
     * Replaces this teardown's intent once the current version is known gone: with
     * a marker naming what is left, or by dropping it when nothing is.
     */
    private void settle(String agentId, String intentId, boolean intentRecorded, boolean historyLeft, boolean recordsLeft) {
        if (historyLeft || recordsLeft) {
            recordPendingDelete(agentId, historyLeft, recordsLeft);
        } else if (intentRecorded) {
            pendingDeletes.clearIntent(agentId, intentId);
        }
    }

    /** A deployment record {@link #markRecordsUndeployed} flipped. */
    private record FlippedRecord(Environment environment, Integer version) {
    }

    /**
     * The agent's records that say deployed, in every environment and for every
     * version up to {@code currentVersion}: point reads of this agent's own
     * records, not a scan of every deployed row.
     *
     * @return {@code null} when a record could not be read (logged)
     */
    private List<FlippedRecord> deployedRecords(String agentId, int currentVersion) {
        List<FlippedRecord> deployed = new ArrayList<>();
        if (deploymentStore == null) {
            return deployed;
        }
        try {
            for (Environment environment : Environment.values()) {
                for (int version = 1; version <= currentVersion; version++) {
                    DeploymentInfo info = deploymentStore.getDeploymentInfo(environment.toString(), agentId, version);
                    if (info != null && info.getDeploymentStatus() == DeploymentInfo.DeploymentStatus.deployed) {
                        deployed.add(new FlippedRecord(environment, version));
                    }
                }
            }
            return deployed;
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Could not read the deployment record(s) of sub-agent '%s' — kept: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Marks {@code records} undeployed, each stamped with {@code writeToken} so the
     * pending-delete sweep can tell this write from any newer decision — each only
     * while it still says deployed: one undeployed since it was read is left as
     * decided, unstamped, and is never put back.
     *
     * @param flipped
     *            receives each record this tried to flip, for
     *            {@link #restoreRecords} — also the one whose write failed, which
     *            may have committed
     * @return {@code false} when a record could not be written (logged)
     */
    private boolean markRecordsUndeployed(String agentId, List<FlippedRecord> records, String writeToken, List<FlippedRecord> flipped) {
        try {
            for (FlippedRecord record : records) {
                // Listed before the write: the store commits the flip before it announces
                // it, so a throw after the commit still leaves the record to be put back.
                // The restore matches on the write token, so a record this write did not
                // flip is never set deployed by it.
                flipped.add(record);
                deploymentStore.setUndeployedIfDeployed(record.environment().toString(), agentId, record.version(), writeToken);
            }
            return true;
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Could not mark the deployment record(s) of sub-agent '%s' undeployed — kept: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Puts back the records {@link #markRecordsUndeployed} flipped, each only while
     * it still carries {@code writeToken}.
     *
     * @return whether no write failed (a record a newer decision kept counts as
     *         handled)
     */
    private boolean restoreRecords(String agentId, List<FlippedRecord> records, String writeToken) {
        boolean all = true;
        for (FlippedRecord record : records) {
            try {
                // Only while it still carries this teardown's token: a deploy or undeploy
                // decided meanwhile stands.
                deploymentStore.setDeployedIfUnchanged(record.environment().toString(), agentId, record.version(), writeToken);
            } catch (Exception e) {
                all = false;
                LOGGER.errorf("[DYNAMIC] Sub-agent '%s' version %d is kept, but its %s deployment record now says undeployed: %s",
                        sanitize(agentId), record.version(), record.environment(), sanitize(e.getMessage()));
            }
        }
        return all;
    }

    /**
     * {@link IAgentStore#readCurrentOnPrimary}, or {@code null} when the agent has
     * no current version or cannot be read.
     */
    private IAgentStore.CurrentAgent readCurrentOnPrimaryOrNull(String agentId) {
        try {
            return agentStore.readCurrentOnPrimary(agentId);
        } catch (Exception e) {
            LOGGER.debugf("[DYNAMIC] Could not read agent '%s' from the primary: %s", sanitize(agentId), sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * The agent's {@code dynamicOrigin}, or {@code null} when absent or unreadable.
     */
    private DynamicOrigin originOf(String agentId) {
        try {
            IResourceStore.IResourceId current = agentStore.getCurrentResourceId(agentId);
            AgentConfiguration configuration = current != null ? agentStore.read(agentId, current.getVersion()) : null;
            return configuration != null ? configuration.getDynamicOrigin() : null;
        } catch (Exception e) {
            LOGGER.debugf("[DYNAMIC] Could not read agent '%s' for its origin: %s", sanitize(agentId), sanitize(e.getMessage()));
            return null;
        }
    }
}
