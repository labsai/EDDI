/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.changes.DescriptorRetirement;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.DynamicOrigin;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeletes;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * LLM tool for tearing down dynamically created agents. Constructed
 * per-invocation by {@code DynamicAgentToolsProvider} with the factory, agent
 * store, and the lists of created/retained agent IDs from the group
 * conversation.
 *
 * <p>
 * Only agents that were created during the current discussion can be torn down
 * — preventing destruction of pre-existing agents. Two independent proofs are
 * required, and either one failing refuses:
 * <ol>
 * <li>the id is in {@code createdAgentIds}, the tracking list this conversation
 * (or its discussion) accumulated;</li>
 * <li>the agent's own configuration carries a {@link DynamicOrigin} naming this
 * conversation or this discussion — stamped by {@code create_sub_agent} and by
 * nothing else.</li>
 * </ol>
 * The list alone used to decide, and it could be seeded from client-supplied
 * context, which turned {@code teardown_agent(id, delete=true)} into "delete
 * any agent permanently". The context channel is now closed at the entry points
 * ({@code ClientContextGuard}); the marker makes sure a future leak of that
 * kind still cannot reach an agent a person built.
 *
 * @since 6.0.0
 */
@Vetoed // Instantiated per-invocation by DynamicAgentToolsProvider — must NOT be a CDI
        // bean
public class TeardownAgentTool {

    private static final Logger LOGGER = Logger.getLogger(TeardownAgentTool.class);
    private static final Environment DEFAULT_ENV = Environment.production;

    private final IAgentFactory agentFactory;
    private final IAgentStore agentStore;
    private final IDeploymentStore deploymentStore;
    private final List<String> createdAgentIds;
    private final Set<String> retainedAgentIds;
    /**
     * Agents this discussion has actually torn down. Persisted to step data by
     * {@code DynamicAgentToolsProvider} and subtracted by
     * {@code seedCreatedAgentIds}, so a teardown frees a
     * {@code maxCreatedAgentsPerDiscussion} slot instead of the id reappearing on
     * the next turn's seed.
     */
    private final Set<String> tornDownAgentIds;
    /** The calling conversation — must match the target's {@link DynamicOrigin}. */
    private final String conversationId;
    /** The calling conversation's discussion, or null; also accepted as a match. */
    private final String groupConversationId;
    /**
     * Guards each agent's retain flag cluster-wide; {@code null}: this node only.
     */
    private final IConversationLeaseManager leaseManager;
    /**
     * Records what a partly successful permanent delete left behind, for a later
     * sweep to finish; {@code null}: leftovers are only logged.
     */
    private final PendingSubAgentDeletes pendingDeletes;

    /**
     * {@code deploymentStore} may be null; teardown then leaves the deployment
     * records alone.
     *
     * @param conversationId
     *            the conversation this tool runs in
     * @param groupConversationId
     *            the discussion that conversation belongs to, or {@code null}
     */
    /** Flags a deleted agent's descriptor; {@code null} in hand-built tests. */
    private IDocumentDescriptorStore descriptorStore;

    /** The descriptor store a permanent delete flags and records through. */
    public TeardownAgentTool withDescriptorStore(IDocumentDescriptorStore descriptorStore) {
        this.descriptorStore = descriptorStore;
        return this;
    }

    /**
     * The running discussion this member belongs to, or null. A teardown is
     * recorded on it at once: its {@code maxCreatedAgentsPerDiscussion} reservation
     * counts the live created-agent list, so a slot freed only when the member's
     * turn ended refused a replacement created in the same turn.
     */
    private GroupConversation liveDiscussion;

    /**
     * The running discussion the calling member belongs to; a teardown frees its
     * discussion-wide creation slot there immediately. {@code null}: none.
     */
    public TeardownAgentTool withLiveDiscussion(GroupConversation liveDiscussion) {
        this.liveDiscussion = liveDiscussion;
        return this;
    }

    public TeardownAgentTool(IAgentFactory agentFactory,
            IAgentStore agentStore,
            IDeploymentStore deploymentStore,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            Set<String> tornDownAgentIds,
            String conversationId,
            String groupConversationId) {
        this(agentFactory, agentStore, deploymentStore, createdAgentIds, retainedAgentIds, tornDownAgentIds, conversationId,
                groupConversationId, null);
    }

    /**
     * @param leaseManager
     *            the cluster lease manager that serialises retain / unretain with
     *            teardown of the same agent on every node; {@code null} guards this
     *            node only
     */
    public TeardownAgentTool(IAgentFactory agentFactory,
            IAgentStore agentStore,
            IDeploymentStore deploymentStore,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            Set<String> tornDownAgentIds,
            String conversationId,
            String groupConversationId,
            IConversationLeaseManager leaseManager) {
        this(agentFactory, agentStore, deploymentStore, createdAgentIds, retainedAgentIds, tornDownAgentIds, conversationId,
                groupConversationId, leaseManager, null);
    }

    /**
     * @param pendingDeletes
     *            records the leftovers of a permanent delete that removed the
     *            agent's current version but not its version history or deployment
     *            records, so a background sweep finishes it; {@code null} only logs
     *            them
     */
    public TeardownAgentTool(IAgentFactory agentFactory,
            IAgentStore agentStore,
            IDeploymentStore deploymentStore,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            Set<String> tornDownAgentIds,
            String conversationId,
            String groupConversationId,
            IConversationLeaseManager leaseManager,
            PendingSubAgentDeletes pendingDeletes) {
        this.pendingDeletes = pendingDeletes;
        this.leaseManager = leaseManager;
        this.conversationId = conversationId;
        this.groupConversationId = groupConversationId;
        this.agentFactory = agentFactory;
        this.agentStore = agentStore;
        this.deploymentStore = deploymentStore;
        this.createdAgentIds = createdAgentIds != null ? createdAgentIds : new CopyOnWriteArrayList<>();
        this.retainedAgentIds = retainedAgentIds != null ? retainedAgentIds : new CopyOnWriteArraySet<>();
        this.tornDownAgentIds = tornDownAgentIds != null ? tornDownAgentIds : new CopyOnWriteArraySet<>();
    }

    @Tool("Tear down (undeploy) a dynamically created agent. Only agents created during this discussion "
            + "can be torn down. Optionally delete the agent configuration permanently.")
    public String teardownAgent(
                                @P("The ID of the agent to tear down") String agentId,
                                @P(value = "If true, permanently delete the agent config after undeploying. Default: false",
                                   required = false) Boolean delete) {

        try {
            // --- Validate parameters ---
            if (agentId == null || agentId.isBlank()) {
                return "⚠️ Agent ID is required.";
            }

            // --- Security: can only teardown agents we created ---
            if (!createdAgentIds.contains(agentId)) {
                return "⚠️ Cannot tear down agent '%s' — it was not created during this discussion."
                        .formatted(agentId);
            }

            // --- Security: the agent itself must say it was created here ---
            String originRefusal = refuseUnlessCreatedHere(agentId);
            if (originRefusal != null) {
                if (originRefusal.equals(noSuchAgent(agentId)) && currentVersion(agentId) == CurrentVersion.GONE) {
                    // Confirmed gone on the primary — e.g. an earlier delete whose outcome was
                    // unknown, finished since by the pending-delete sweep. Tracked, it would
                    // hold one of the discussion's creation slots for good.
                    forget(agentId);
                }
                return originRefusal;
            }

            // --- Under the agent's guard ---
            // Cluster-wide, the guard the automatic teardown and the pending-delete sweep
            // take: a sweep putting back the records of an earlier teardown never runs
            // beside this one, and this one supersedes them.
            String unavailable = "⚠️ Cannot tear down agent '%s' — it is being changed elsewhere, try again.".formatted(agentId);
            return SubAgentLocks.withGuard(leaseManager, agentId, held -> {
                if (!held.coordinated()) {
                    // Clustered, but the lease manager is degraded: another node's sweep or
                    // teardown cannot be ruled out.
                    return "⚠️ Cannot tear down agent '%s' — cluster coordination is unavailable, try again.".formatted(agentId);
                }
                return teardownGuarded(agentId, delete, held);
            }, () -> unavailable);

        } catch (Exception e) {
            LOGGER.errorf("[TEARDOWN] Unexpected error tearing down agent '%s': %s",
                    agentId, e.getMessage());
            return "❌ Unexpected error: " + e.getMessage();
        }
    }

    private static String retainedRefusal(String agentId) {
        return "⚠️ Agent '%s' has been marked as retained and cannot be torn down. ".formatted(agentId)
                + "Remove the retain flag first if you want to tear it down.";
    }

    /** Undeploys and optionally deletes {@code agentId}, holding its guard. */
    private String teardownGuarded(String agentId, Boolean delete, SubAgentLocks.Guard guard) {
        boolean deleteRequested = Boolean.TRUE.equals(delete);
        // --- Under the guard, from the primary ---
        // What the agent says now decides, not what was read before the guard: a
        // retain_agent of another turn may have stored retained=true and released the
        // guard in between, and a lagging secondary may not show it yet.
        IAgentStore.CurrentAgent stored;
        try {
            stored = agentStore.readCurrentOnPrimary(agentId);
        } catch (Exception e) {
            LOGGER.warnf("[TEARDOWN] Could not read agent '%s' from the primary — refusing: %s", sanitize(agentId), sanitize(e.getMessage()));
            return "⚠️ Cannot tear down agent '%s' — its origin could not be verified. Try again later.".formatted(agentId);
        }
        if (stored == null || stored.configuration() == null) {
            // Gone on the primary: deleted meanwhile (a sweep finishing an earlier
            // delete, say). Tracked, it would hold a creation slot for good.
            forget(agentId);
            return noSuchAgent(agentId);
        }
        DynamicOrigin origin = stored.configuration().getDynamicOrigin();
        if (origin == null || !origin.namesConversationOrDiscussion(conversationId, groupConversationId)) {
            return "⚠️ Cannot tear down agent '%s' — it was not created during this discussion.".formatted(agentId);
        }
        // The agent's own flag decides; this turn's list only for an agent created
        // before the flag existed.
        Boolean retainedFlag = origin.getRetained();
        if (retainedFlag != null ? retainedFlag : retainedAgentIds.contains(agentId)) {
            return retainedRefusal(agentId);
        }
        // --- Before anything changes ---
        // An explicit undeploy is the newer decision: deployment records an earlier
        // failed teardown left for the pending-delete sweep to put back must not undo
        // it. So those restore records are cancelled first, and when that cannot be
        // written nothing is changed at all — undeploying while they stand would let
        // the sweep deploy the agent again.
        String intentId = PendingSubAgentDeletes.newIntentId();
        boolean intentRecorded = false;
        if (pendingDeletes != null) {
            if (!guard.stillHeld()) {
                return "⚠️ Agent '%s' was not torn down: it is being changed elsewhere. Try again.".formatted(agentId);
            }
            if (deleteRequested) {
                // Write-ahead, and in the same single write supersedes what an earlier
                // teardown left to put back: whatever this delete cannot finish (a
                // failure, a crash, a marker write that fails afterwards), the sweep does.
                // Not recorded, nothing is started — not even the undeploy.
                if (!pendingDeletes.recordIntent(agentId, intentId, List.of(), true)) {
                    return "❌ Agent '%s' was not torn down: its deletion could not be recorded for cleanup, so nothing was changed. Try again."
                            .formatted(agentId);
                }
                intentRecorded = true;
            } else if (!pendingDeletes.clearRestoreRecords(agentId)) {
                return "❌ Agent '%s' was not undeployed: an earlier teardown's pending redeploy could not be cancelled, so nothing was changed. "
                        .formatted(agentId) + "Try again.";
            }
            if (!guard.stillHeld()) {
                // Lost while the marker was written: another node may be changing the
                // agent now, so no deployment write and no undeploy without the guard.
                // The intent goes; cancelled restores stay cancelled (the undeploy was
                // asked for).
                if (intentRecorded) {
                    pendingDeletes.withdrawIntent(agentId, intentId);
                }
                return "⚠️ Agent '%s' was not torn down: it is being changed elsewhere. Try again.".formatted(agentId);
            }
            // The marker no longer names the records an earlier teardown left to put
            // back, but a sweep that read it before may still be writing them: their
            // write tokens are cleared, so its conditional writes find nothing to undo.
            invalidateEarlierRestores(agentId);
        }

        // --- Undeploy ---
        // The records first, the registry second: the deployment sweep deploys what
        // is recorded deployed and not served, so a sweep running between a
        // registry drop and the record write would deploy the agent again.
        List<Integer> flipped = markDeploymentRecordsUndeployed(agentId);
        try {
            agentFactory.undeployAgent(DEFAULT_ENV, agentId, null);
            LOGGER.infof("[TEARDOWN] Undeployed agent '%s'", agentId);
        } catch (Exception e) {
            // Still served: the records go back to deployed, or they would say
            // undeployed for an agent that answers. Nothing to delete: the intent goes.
            restoreDeploymentRecords(agentId, flipped);
            if (intentRecorded) {
                pendingDeletes.withdrawIntent(agentId, intentId);
            }
            LOGGER.warnf("[TEARDOWN] Undeploy failed for agent '%s': %s", agentId, e.getMessage());
            return "❌ Failed to undeploy agent '%s': %s".formatted(agentId, e.getMessage());
        }

        if (!deleteRequested) {
            forget(agentId);
            return "✅ Agent '%s' has been undeployed successfully.".formatted(agentId);
        }

        // --- Delete agent configuration ---
        if (!guard.stillHeld()) {
            // Lost to another node: nothing irreversible without the guard. Still tracked;
            // nothing to put back (the undeploy was asked for), so the intent goes.
            if (intentRecorded) {
                pendingDeletes.withdrawIntent(agentId, intentId);
            }
            return "⚠️ Agent '%s' was undeployed, but its deletion was not started: it is being changed elsewhere. Try again."
                    .formatted(agentId);
        }
        boolean historyLeft = false;
        try {
            agentStore.deleteAllPermanently(agentId);
        } catch (Exception e) {
            CurrentVersion current = currentVersion(agentId);
            if (current == CurrentVersion.UNREADABLE && intentRecorded) {
                // Not known to have survived: on MongoDB the current version may be gone
                // and only the history left. The intent is the marker the sweep decides
                // from: it finishes the delete if it was removed, and drops the marker if
                // not (nothing to restore: the undeploy was asked for). Still tracked, as
                // for a failed delete.
                LOGGER.warnf("[TEARDOWN] Delete of agent '%s' failed and its outcome could not be read: %s", sanitize(agentId),
                        sanitize(e.getMessage()));
                dropFromRuntimeAfterDelete(agentId);
                return ("⚠️ Agent '%s' was undeployed, but whether its configuration was deleted could not be confirmed: %s. "
                        + "A background check finishes the delete if it was removed.").formatted(agentId, e.getMessage());
            }
            if (current != CurrentVersion.GONE) {
                // Deliberately BEFORE forgetting the agent: an agent whose config
                // survives must stay tracked, or the ephemeral cleanup at the end of
                // the discussion will never retry it and the config plus its
                // deployment record are orphaned. The old code removed it from
                // createdAgentIds up front and then reported the failure, which is
                // exactly the leak this ordering prevents.
                if (intentRecorded) {
                    pendingDeletes.withdrawIntent(agentId, intentId);
                }
                LOGGER.warnf("[TEARDOWN] Delete failed for agent '%s': %s", agentId, e.getMessage());
                return "⚠️ Agent '%s' was undeployed but deletion failed: %s"
                        .formatted(agentId, e.getMessage());
            }
            // A partial delete: the current version is gone (MongoDB removes it
            // before the history, with no transaction between them), so the agent
            // can no longer run, and with no configuration left no later cleanup
            // could verify its origin. It counts as deleted; the delete is retried
            // once here, and what is still left goes to the pending-delete sweep.
            LOGGER.warnf("[TEARDOWN] Delete of agent '%s' removed its configuration but then failed: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
            historyLeft = !retryHistoryDelete(agentId);
        }
        dropFromRuntimeAfterDelete(agentId);
        retireDescriptor(agentId);
        boolean recordsLeft = !retireDeploymentRecords(agentId);
        forget(agentId);
        LOGGER.infof("[TEARDOWN] Permanently deleted agent '%s'", agentId);
        if (historyLeft || recordsLeft) {
            if (pendingDeletes != null) {
                // Replaces the intent; if this write fails, the intent still covers it.
                pendingDeletes.record(agentId, historyLeft, recordsLeft);
            }
            return ("✅ Agent '%s' has been undeployed and permanently deleted. Some of its stored data could not be removed yet; "
                    + (intentRecorded ? "a background cleanup will retry." : "an administrator has to remove it."))
                    .formatted(agentId);
        }
        if (intentRecorded) {
            pendingDeletes.clearIntent(agentId, intentId);
        }
        return "✅ Agent '%s' has been undeployed and permanently deleted.".formatted(agentId);
    }

    /**
     * Flags the deleted agent's descriptor and records the permanent delete: an
     * agent's own decision, in the conversation that created it. Best effort.
     */
    private void retireDescriptor(String agentId) {
        ConfigChangeContext.run(ChangeContext.system("teardown_agent in conversation " + conversationId, null)
                .withOrigin(ChangeOrigin.AGENT, "teardown_agent in conversation " + conversationId),
                () -> DescriptorRetirement.retirePermanentlyDeleted(descriptorStore, agentId));
    }

    /**
     * Drops the agent from the runtime once more after its configuration is
     * deleted: a deployment sweep that read its record as deployed before the flip
     * can claim a fresh slot after the undeploy above and load the configuration
     * before the delete, then publish an agent nothing would remove on a single
     * node. Dropped here, such a deployment loses its slot (the factory publishes
     * only over its own placeholder), and one claiming a slot later finds no
     * configuration. Best effort: a failure is logged, the delete stands.
     */
    private void dropFromRuntimeAfterDelete(String agentId) {
        try {
            agentFactory.undeployAgent(DEFAULT_ENV, agentId, null);
        } catch (Exception e) {
            LOGGER.warnf("[TEARDOWN] Could not drop deleted agent '%s' from the runtime: %s", sanitize(agentId), sanitize(e.getMessage()));
        }
    }

    /**
     * {@code null} when the agent's current configuration carries a
     * {@link DynamicOrigin} naming this conversation or its discussion; otherwise
     * the refusal to return. Fails closed: an agent whose configuration cannot be
     * read is not torn down.
     * <p>
     * Undeploy-only is gated as well as delete: taking someone else's production
     * agent offline is the same trespass, just reversible.
     */
    /**
     * Writes {@code retained} into the agent's own {@code dynamicOrigin}, the
     * authority both cleanup paths read. Only for an agent whose origin names this
     * conversation or discussion.
     *
     * @return a refusal for the model, or {@code null} when written
     */
    private String writeRetainedFlag(String agentId, boolean retained) {
        String tearingDown = "⚠️ Cannot %s agent '%s' — the agent is being torn down.".formatted(retained ? "retain" : "un-retain", agentId);
        if (SubAgentLocks.isTearingDown(agentId)) {
            return tearingDown;
        }
        // The agent's guard, cluster-wide: a teardown on another node holds it across
        // reading this flag, undeploying and deleting.
        String unavailable = "⚠️ Cannot %s agent '%s' — the agent is being torn down or changed elsewhere, try again."
                .formatted(retained ? "retain" : "un-retain", agentId);
        return SubAgentLocks.withGuard(leaseManager, agentId, held -> {
            if (!held.coordinated()) {
                // Clustered, but the lease manager is degraded (an unfenced, node-local
                // handle): a teardown on another node cannot be ruled out, so the flag
                // is not written — the same fail-safe as teardown skipping the agent.
                return "⚠️ Cannot %s agent '%s' — cluster coordination is unavailable, try again."
                        .formatted(retained ? "retain" : "un-retain", agentId);
            }
            // Re-checked under the guard: a teardown that took it first may have
            // decided to delete it meanwhile (and, once done, the agent is gone).
            if (SubAgentLocks.isTearingDown(agentId)) {
                return tearingDown;
            }
            return writeRetainedFlagLocked(agentId, retained);
        }, () -> unavailable);
    }

    private String writeRetainedFlagLocked(String agentId, boolean retained) {
        String refusal = refuseUnlessCreatedHere(agentId);
        if (refusal != null) {
            return refusal;
        }
        try {
            IResourceStore.IResourceId current = agentStore.getCurrentResourceId(agentId);
            AgentConfiguration configuration = agentStore.read(agentId, current.getVersion());
            // Written whenever it is not already exactly this value — an absent (legacy)
            // flag is written too, so the agent's own flag decides from now on.
            if (Boolean.valueOf(retained).equals(configuration.getDynamicOrigin().getRetained())) {
                return null;
            }
            configuration.getDynamicOrigin().setRetained(retained);
            // Compatible: only the provenance changed, nothing a running conversation uses.
            agentStore.update(agentId, current.getVersion(), configuration, true);
            return null;
        } catch (Exception e) {
            LOGGER.warnf("[TEARDOWN] Could not record the retain flag on agent '%s': %s", sanitize(agentId), e.getMessage());
            return "⚠️ Could not %s agent '%s' right now — its retain flag could not be stored. Try again later."
                    .formatted(retained ? "retain" : "un-retain", agentId);
        }
    }

    private static String noSuchAgent(String agentId) {
        return "⚠️ Cannot tear down agent '%s' — no such agent exists.".formatted(agentId);
    }

    private String refuseUnlessCreatedHere(String agentId) {
        DynamicOrigin origin;
        try {
            IResourceStore.IResourceId current = agentStore.getCurrentResourceId(agentId);
            AgentConfiguration configuration = current != null ? agentStore.read(agentId, current.getVersion()) : null;
            origin = configuration != null ? configuration.getDynamicOrigin() : null;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return noSuchAgent(agentId);
        } catch (Exception e) {
            LOGGER.warnf("[TEARDOWN] Could not read agent '%s' to verify its origin — refusing: %s", sanitize(agentId), e.getMessage());
            return "⚠️ Cannot tear down agent '%s' — its origin could not be verified. Try again later.".formatted(agentId);
        }
        if (origin == null) {
            LOGGER.warnf("[TEARDOWN] Refused teardown of agent '%s': it carries no dynamic-agent origin", sanitize(agentId));
            return "⚠️ Cannot tear down agent '%s' — it was not created by create_sub_agent.".formatted(agentId);
        }
        if (!origin.namesConversationOrDiscussion(conversationId, groupConversationId)) {
            LOGGER.warnf("[TEARDOWN] Refused teardown of agent '%s': created by a different conversation", sanitize(agentId));
            return "⚠️ Cannot tear down agent '%s' — it was not created during this discussion.".formatted(agentId);
        }
        return null;
    }

    /**
     * Stops tracking a successfully torn-down agent, and records the teardown so it
     * survives the turn.
     * <p>
     * Removing it from {@code createdAgentIds} alone was not enough to free a
     * {@code maxCreatedAgentsPerDiscussion} slot: that list is rebuilt every turn
     * by {@code seedCreatedAgentIds}, which unions the
     * {@code dynamic:created_agent_ids} entry of every earlier step — so the id
     * came straight back and the cap counted an agent that no longer exists
     * forever. The torn-down set is what {@code seedCreatedAgentIds} subtracts, and
     * what {@code propagateDynamicAgentTracking} uses to drop the id from the
     * group's own tracking too.
     */
    private void forget(String agentId) {
        // Tombstone first: DynamicAgentToolsProvider persists this set into step data
        // and GroupLifecycleOps applies it to the group's tracking, where it must win
        // over any created-list snapshot that has not observed the teardown yet.
        tornDownAgentIds.add(agentId);
        createdAgentIds.remove(agentId);
        retainedAgentIds.remove(agentId);
        if (liveDiscussion != null) {
            // The discussion-wide creation cap counts the live list, which otherwise
            // learns of the teardown only when this member's turn ends.
            liveDiscussion.recordTeardown(agentId);
        }
    }

    /**
     * Marks the agent's {@code DEFAULT_ENV} deployment records undeployed, as a
     * REST undeploy does. The deployment sweep deploys what is recorded and no
     * longer served, so a record left saying deployed would undo this undeploy
     * within about ten seconds. Called BEFORE the registry removal, for the same
     * reason. Never fatal.
     *
     * @return the versions whose record this flipped, so a registry removal that
     *         fails can put them back
     */
    private List<Integer> markDeploymentRecordsUndeployed(String agentId) {
        List<Integer> flipped = new ArrayList<>();
        if (deploymentStore == null) {
            return flipped;
        }
        try {
            for (DeploymentInfo info : deploymentStore.readDeploymentInfos(DeploymentStatus.deployed)) {
                if (info.getEnvironment() == DEFAULT_ENV && agentId.equals(info.getAgentId())) {
                    // Listed before the write: the store commits it before announcing it,
                    // so a throw after the commit still leaves it to be put back.
                    flipped.add(info.getAgentVersion());
                    deploymentStore.setDeploymentInfo(DEFAULT_ENV.toString(), agentId, info.getAgentVersion(), DeploymentStatus.undeployed);
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("[TEARDOWN] Could not mark the deployment record(s) of agent '%s' undeployed: %s", sanitize(agentId), e.getMessage());
        }
        return flipped;
    }

    /**
     * Clears the write token an earlier teardown stamped on the agent's records
     * that still say undeployed, in every environment, in one conditional storage
     * write that changes no status. The pending-delete sweep sets a record deployed
     * again only while it still carries that token
     * ({@link IDeploymentStore#setDeployedIfUnchanged}), so an explicit teardown
     * now supersedes a restore even from a sweep that read its marker before this
     * one cancelled it. Best effort: the marker no longer names these records, so
     * only such a sweep could still write them; a failure is logged.
     */
    private void invalidateEarlierRestores(String agentId) {
        if (deploymentStore == null) {
            return;
        }
        try {
            deploymentStore.clearWriteTokensOfUndeployed(agentId);
        } catch (Exception e) {
            LOGGER.warnf("[TEARDOWN] Could not clear an earlier teardown's restore tokens on the records of agent '%s': %s", sanitize(agentId),
                    sanitize(e.getMessage()));
        }
    }

    /** Puts back the records {@link #markDeploymentRecordsUndeployed} flipped. */
    private void restoreDeploymentRecords(String agentId, List<Integer> versions) {
        for (Integer version : versions) {
            try {
                deploymentStore.setDeploymentInfo(DEFAULT_ENV.toString(), agentId, version, DeploymentStatus.deployed);
            } catch (Exception e) {
                LOGGER.errorf("[TEARDOWN] Agent '%s' version %d is still deployed, but its deployment record now says undeployed: %s",
                        sanitize(agentId), version, e.getMessage());
            }
        }
    }

    /**
     * A deployment record left behind by a deleted agent makes the runtime retry a
     * doomed redeploy. Never fatal — the agent is gone either way, and the sweep in
     * AgentDeploymentManagement retires anything missed here.
     */
    private boolean retireDeploymentRecords(String agentId) {
        if (deploymentStore == null) {
            return true;
        }
        try {
            deploymentStore.deleteDeploymentInfos(agentId);
            return true;
        } catch (Exception e) {
            LOGGER.warnf("[TEARDOWN] Could not clear deployment record(s) for agent '%s': %s", agentId, e.getMessage());
            return false;
        }
    }

    private enum CurrentVersion {
        GONE, EXISTS, UNREADABLE
    }

    /**
     * Whether the agent still has a current version — gone, there, or unreadable,
     * which is neither. Read from the primary: a lagging secondary that still shows
     * the configuration would make a partial delete look like a failed one.
     */
    private CurrentVersion currentVersion(String agentId) {
        try {
            return agentStore.hasCurrentVersionOnPrimary(agentId) ? CurrentVersion.EXISTS : CurrentVersion.GONE;
        } catch (Exception unreadable) {
            return CurrentVersion.UNREADABLE;
        }
    }

    /**
     * Retries a permanent delete that removed the current version but not the
     * history (idempotent). {@code true} when it succeeded.
     */
    private boolean retryHistoryDelete(String agentId) {
        try {
            agentStore.deleteAllPermanently(agentId);
            return true;
        } catch (Exception e) {
            LOGGER.errorf("[TEARDOWN] Agent '%s' is deleted, but its version history could not be removed: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
            return false;
        }
    }

    @Tool("Mark a dynamically created agent for retention — it will NOT be automatically deleted "
            + "when the discussion ends. Use this when a created agent should be kept for future use.")
    public String retainAgent(
                              @P("The ID of the agent to retain") String agentId) {

        try {
            // --- Validate parameters ---
            if (agentId == null || agentId.isBlank()) {
                return "⚠️ Agent ID is required.";
            }

            // --- Security: can only retain agents we created ---
            if (!createdAgentIds.contains(agentId)) {
                return "⚠️ Cannot retain agent '%s' — it was not created during this discussion."
                        .formatted(agentId);
            }

            // --- Check if already retained ---
            if (retainedAgentIds.contains(agentId)) {
                // The set may be stale: an unretain_agent whose turn was never stored
                // left retained=false on the agent while the restored set still names
                // it, and cleanup goes by the agent's own flag. Written again here (a
                // read only, when it already says retained).
                String refusal = writeRetainedFlag(agentId, true);
                if (refusal != null) {
                    return refusal;
                }
                return "ℹ️ Agent '%s' is already marked as retained.".formatted(agentId);
            }

            // The flag on the agent itself is what cleanup decides by: it is durable at
            // once, whereas this conversation's memory reaches the store only when the
            // turn does — an end in between would otherwise delete the agent.
            String refusal = writeRetainedFlag(agentId, true);
            if (refusal != null) {
                return refusal;
            }
            retainedAgentIds.add(agentId);
            LOGGER.infof("[TEARDOWN] Retained agent '%s'", agentId);

            return "✅ Agent '%s' has been marked as retained. It will not be auto-deleted after the discussion."
                    .formatted(agentId);

        } catch (Exception e) {
            LOGGER.errorf("[TEARDOWN] Error retaining agent '%s': %s", agentId, e.getMessage());
            return "❌ Error retaining agent: " + e.getMessage();
        }
    }

    @Tool("Remove the retention flag from a previously retained agent, allowing it to be cleaned up when the discussion ends.")
    public String unretainAgent(@P("The agent ID to un-retain") String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return "⚠️ Agent ID is required.";
        }
        if (!retainedAgentIds.contains(agentId)) {
            return "⚠️ Agent '%s' is not currently retained.".formatted(agentId);
        }
        String refusal = writeRetainedFlag(agentId, false);
        if (refusal != null) {
            return refusal;
        }
        retainedAgentIds.remove(agentId);
        return "✅ Retention flag removed from agent '%s'. It will be cleaned up when the discussion ends.".formatted(agentId);
    }
}
