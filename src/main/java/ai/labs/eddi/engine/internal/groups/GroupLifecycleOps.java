/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.changes.DescriptorRetirement;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.ISharedArtifactStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.LifecyclePolicy;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedArtifact;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.CheckBackChain;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupCostCeilingExceededException;
import ai.labs.eddi.engine.security.GroupHumanMembers;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupExecutionException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupMemberNotFoundException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupTimeoutException;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.DiscussionControlToken;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeletes;
import ai.labs.eddi.modules.llm.tools.SubAgentLocks;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import io.micrometer.core.instrument.Counter;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Post-discussion lifecycle operations for group conversations: follow-up,
 * continue, close, delete/read/list, pending-approval listing, ephemeral agent
 * cleanup, terminal-state failure handling, and dynamic-agent tracking
 * propagation. Extracted from {@code GroupConversationService} (Wave R, R1 step
 * 8) as a pure move — no behavior change.
 * <p>
 * Constructed fresh per facade call (see {@code GroupConversationService
 * .lifecycleOps()}), mirroring {@link GroupAttachmentBinder}'s
 * {@code attachmentBinder()} pattern — {@code deploymentStore} is
 * {@code @Inject}-field-injected on the facade and is not yet populated when
 * the facade's own constructor runs, so this class must read its current value
 * at call time rather than capture it once eagerly. {@code
 * operationsInProgress} and {@code discussionControls} are shared by reference,
 * not owned — they are mutable coordination state that must stay the SAME
 * instance across every per-call wrapper, exactly like the facade's other
 * collaborators share {@code discussionControls}.
 * <p>
 * Holds a back-reference to the concrete {@link GroupConversationService} for
 * calls that stay on the facade: {@code executeDiscussion}, {@code
 * resolvePhases} (both used by {@code continueDiscussion}'s re-entry), and
 * {@code resolveAgentTimeoutSeconds}/{@code extractResponse} (used by {@code
 * followUpWithMember}). Safe for the same reason as every other R1
 * collaborator's self-reference: it is only invoked from delegator methods that
 * run after the facade is fully constructed.
 */
public class GroupLifecycleOps {

    private static final Logger LOGGER = Logger.getLogger(GroupLifecycleOps.class);
    private static final Environment DEFAULT_ENV = Environment.production;

    /**
     * The states {@code closeGroupConversation} may transition to {@code CLOSED},
     * tried in order. Held as one list so the CAS chain and the rejection message
     * can never disagree — they used to be three hand-written {@code if} blocks and
     * a hard-coded sentence, which is how a new terminal state gets added to the
     * chain and left out of the error.
     */
    static final List<GroupConversationState> CLOSEABLE_STATES = List.of(
            GroupConversationState.COMPLETED,
            GroupConversationState.FAILED,
            GroupConversationState.REJECTED,
            GroupConversationState.CANCELLED);

    /** How much of the GROUP member's name a renamed carried artifact takes. */
    private static final int MAX_CARRIED_LABEL_LENGTH = 60;

    /** Bound on the suffixes tried for a carried artifact's free name. */
    private static final int MAX_CARRIED_NAME_ATTEMPTS = 100;

    private final IGroupConversationStore conversationStore;
    private final IAgentGroupStore groupStore;
    private final IConversationService conversationService;
    private final IAgentFactory agentFactory;
    private final IAgentStore agentStore;
    private final IDeploymentStore deploymentStore;
    private final ISharedArtifactStore sharedArtifactStore;
    /** Null where no blob store is configured (and in older test seams). */
    private final IAttachmentStore attachmentStore;
    private final Set<String> operationsInProgress;
    /**
     * Ids of conversations whose delete has begun on this node, and the monitor the
     * delete's artifact sweep and a nested carry both take, so a carry cannot
     * re-create artifacts the sweep already removed.
     */
    private final Set<String> deletesInProgress = ConcurrentHashMap.newKeySet();
    private final Object artifactSweepLock = new Object();
    private final ConcurrentHashMap<String, DiscussionControlToken> discussionControls;
    private final GroupConversationService groupConversationService;
    private final Counter counterGroupFollowUp;
    private final Counter counterGroupContinue;
    private final Counter counterGroupClose;
    private final Counter counterGroupFailure;
    private GroupSigningGuard signingGuard;
    /**
     * Owns the outcome of each ephemeral agent's permanent delete from before it
     * starts; {@code null} (direct-construction tests): the delete runs unrecorded.
     */
    private PendingSubAgentDeletes pendingDeletes;
    /**
     * The cluster lease manager behind each agent's guard ({@link SubAgentLocks});
     * {@code null}: this node only.
     */
    private IConversationLeaseManager leaseManager;

    public GroupLifecycleOps(IGroupConversationStore conversationStore, IAgentGroupStore groupStore,
            IConversationService conversationService, IAgentFactory agentFactory, IAgentStore agentStore,
            IDeploymentStore deploymentStore, ISharedArtifactStore sharedArtifactStore, Set<String> operationsInProgress,
            ConcurrentHashMap<String, DiscussionControlToken> discussionControls,
            GroupConversationService groupConversationService, Counter counterGroupFollowUp,
            Counter counterGroupContinue, Counter counterGroupClose, Counter counterGroupFailure) {
        this(conversationStore, groupStore, conversationService, agentFactory, agentStore, deploymentStore, sharedArtifactStore, null,
                operationsInProgress, discussionControls, groupConversationService, counterGroupFollowUp, counterGroupContinue,
                counterGroupClose, counterGroupFailure);
    }

    public GroupLifecycleOps(IGroupConversationStore conversationStore, IAgentGroupStore groupStore,
            IConversationService conversationService, IAgentFactory agentFactory, IAgentStore agentStore,
            IDeploymentStore deploymentStore, ISharedArtifactStore sharedArtifactStore, IAttachmentStore attachmentStore,
            Set<String> operationsInProgress, ConcurrentHashMap<String, DiscussionControlToken> discussionControls,
            GroupConversationService groupConversationService, Counter counterGroupFollowUp,
            Counter counterGroupContinue, Counter counterGroupClose, Counter counterGroupFailure) {
        this.attachmentStore = attachmentStore;
        this.conversationStore = conversationStore;
        this.groupStore = groupStore;
        this.conversationService = conversationService;
        this.agentFactory = agentFactory;
        this.agentStore = agentStore;
        this.deploymentStore = deploymentStore;
        this.sharedArtifactStore = sharedArtifactStore;
        this.operationsInProgress = operationsInProgress;
        this.discussionControls = discussionControls;
        this.groupConversationService = groupConversationService;
        this.counterGroupFollowUp = counterGroupFollowUp;
        this.counterGroupContinue = counterGroupContinue;
        this.counterGroupClose = counterGroupClose;
        this.counterGroupFailure = counterGroupFailure;
    }

    /**
     * Wires the guard a follow-up reads the transcript through and signs the
     * agent's answer with. Without it the follow-up sees the transcript as stored
     * and its answer is recorded unsigned.
     */
    /**
     * Flags an ephemeral agent's descriptor when the cleanup deletes it;
     * {@code null} in tests.
     */
    private IDocumentDescriptorStore descriptorStore;

    public void setDescriptorStore(IDocumentDescriptorStore descriptorStore) {
        this.descriptorStore = descriptorStore;
    }

    public void setSigningGuard(GroupSigningGuard signingGuard) {
        this.signingGuard = signingGuard;
    }

    /**
     * Wires the pending-delete owner: each ephemeral agent's permanent delete first
     * records an intent, so a failure or a crash part-way leaves it to the
     * pending-delete sweep instead of to an administrator.
     */
    public void setPendingDeletes(PendingSubAgentDeletes pendingDeletes) {
        this.pendingDeletes = pendingDeletes;
    }

    /**
     * Wires the cluster lease manager behind each sub-agent's guard: the ephemeral
     * cleanup undeploys and deletes an agent holding it, like
     * {@code teardown_agent} and the pending-delete sweep. Without it the guard is
     * this node's lock only.
     */
    public void setLeaseManager(IConversationLeaseManager leaseManager) {
        this.leaseManager = leaseManager;
    }

    public GroupConversation readGroupConversation(String groupConversationId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return conversationStore.read(groupConversationId);
    }

    public GroupConversation readGroupConversationFromPrimary(String groupConversationId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return conversationStore.readFromPrimary(groupConversationId);
    }

    public void deleteGroupConversation(String groupConversationId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException {
        // Serialize against an in-flight follow-up/continue/close on the same
        // conversation
        // (single-node) — delete is terminal (it ends member conversations and reclaims
        // ephemeral agents), so racing an active discussion could tear those down
        // mid-run
        // and let a later update() resurrect a stale "zombie" document.
        if (!operationsInProgress.add(groupConversationId)) {
            // A retryable conflict, not a store failure — surfaces as 409, not 500.
            throw new GroupDiscussionException(
                    "Cannot delete: another operation is already in progress for this group conversation");
        }
        deletesInProgress.add(groupConversationId);
        try {
            GroupConversation gc = conversationStore.read(groupConversationId);
            // H14b: deleting a RUNNING discussion must stop it. The guard above never
            // sees one — the first discuss() leg is not an "operation in progress" —
            // so the teardown below used to end its members and delete its ephemeral
            // agents mid-run, and the leg's next write (then an upsert) recreated the
            // deleted document. Signal the leg on this node now; its next write finds
            // the document gone (update() no longer recreates one) and it ends as a
            // cancel. A leg on another node has no token here and is stopped by that
            // same write.
            DiscussionControlToken runningLeg = discussionControls.get(groupConversationId);
            if (runningLeg != null) {
                runningLeg.setSignal(ControlSignal.CANCEL_IMMEDIATE);
                runningLeg.cancelActiveFuture();
                LOGGER.infof("Deleting group conversation %s while it runs — cancelling the running leg first",
                        LogSanitizer.sanitize(groupConversationId));
            }
            // #12: deleting a paused discussion must run the same cleanup as
            // cancel-of-paused. executeDiscussion's finally deliberately skipped
            // cleanup while AWAITING_APPROVAL, so without this the armed timeout
            // schedule fires against a deleted conversation, ephemeral dynamic
            // agents stay deployed forever, and the signing guard's verification
            // cursor leaks.
            if (gc.getState() == GroupConversationState.AWAITING_APPROVAL
                    || gc.getState() == GroupConversationState.AWAITING_HUMAN_INPUT) {
                groupConversationService.deleteGroupHitlTimeoutSchedule(groupConversationId);
                groupConversationService.cleanupAfterTerminalState(gc);
            }
            // Member conversations are ENDED, not deleted — deliberately, and the tool
            // description and docs now say so. They were previously advertised as
            // cascade-DELETED while this loop only ended them, which left every deleted
            // discussion with N readable documents behind and no one expecting them.
            // Making them actually disappear is a separate, irreversible behaviour
            // change: a member conversation holds the agent's own transcript, and GDPR
            // erasure (which does delete conversations) is the path that is meant to
            // destroy it. Note the inconsistency this leaves — artifacts and ephemeral
            // agents below ARE deleted.
            for (String privateConvId : gc.getMemberConversationIds().values()) {
                try {
                    conversationService.endConversation(privateConvId);
                } catch (Exception e) {
                    LOGGER.warnf("Failed to end private conversation %s: %s", privateConvId, e.getMessage());
                }
            }
            // Ephemeral agent cleanup — deferred from executeDiscussion() to terminal
            // operations. Delete is terminal, so reclaim any dynamically-created agents
            // here; otherwise deleting a COMPLETED conversation would orphan them.
            int pendingAgents = cleanupEphemeralAgentsForGroup(gc);
            if (pendingAgents > 0) {
                // Deleting the document would drop the only list that names them: they
                // would stay deployed (or undeployed with their configuration) for good.
                // Kept, the delete can be retried and runs this cleanup again.
                throw new GroupDiscussionException(("Cannot delete yet: %d dynamically created agent(s) of this group conversation could not "
                        + "be cleaned up right now; the conversation was kept — retry the delete").formatted(pendingAgents));
            }
            // The discussion's shared attachments are blobs owned by THIS conversation
            // id. Left behind they were unreachable: no document points at them any
            // more, and the 1:1 attachment endpoints do not accept a group id. Unlike
            // the artifacts below, a failure here keeps the document, so the delete can
            // be retried — and a GDPR erasure can still find the blobs through it.
            deleteAttachmentsForGroupConversation(groupConversationId);
            // I17: artifacts live in their own collection keyed by this conversation
            // — remove them with their discussion, before the document goes (while
            // the id is still provably a discussion the caller could delete).
            synchronized (artifactSweepLock) {
                deleteArtifactsForGroupConversation(groupConversationId);
            }
            conversationStore.delete(groupConversationId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            LOGGER.warnf("Group conversation %s not found for deletion", LogSanitizer.sanitize(groupConversationId));
        } finally {
            deletesInProgress.remove(groupConversationId);
            operationsInProgress.remove(groupConversationId);
        }
    }

    public List<GroupConversation> listGroupConversations(String groupId, int index, int limit)
            throws IResourceStore.ResourceStoreException {
        return conversationStore.listByGroupId(groupId, index, limit);
    }

    public List<GroupConversation> listGroupConversations(String groupId, String ownerUserId, int index, int limit)
            throws IResourceStore.ResourceStoreException {
        return conversationStore.listByGroupId(groupId, ownerUserId, index, limit);
    }

    public GroupConversation followUpWithMember(String groupConversationId, String targetAgentId, String question)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        // Validate BEFORE taking the guard or transitioning state: a null targetAgentId
        // would otherwise NPE deep in the member-resolution scan (500 instead of 400),
        // and a null question would be appended to the transcript and sent to the
        // agent.
        if (targetAgentId == null || targetAgentId.isBlank()) {
            throw new IllegalArgumentException("targetAgentId must not be null or blank");
        }
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question must not be null or blank");
        }

        if (!operationsInProgress.add(groupConversationId)) {
            throw new GroupDiscussionException(
                    "Another operation is already in progress for this group conversation");
        }
        try {
            GroupConversation gc = conversationStore.read(groupConversationId);
            // A document written by a newer version is refused BEFORE the claim: a refusal
            // after it would rely on a write handing the discussion back, and a failed
            // write would strand it IN_PROGRESS with no leg running.
            GroupConversationSchemaMigrations.prepareForResume(gc);

            // Atomic state transition: COMPLETED → IN_PROGRESS
            if (!conversationStore.compareAndSetState(groupConversationId, GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)) {
                throw new GroupDiscussionException(
                        "Cannot follow up: conversation is not in COMPLETED state (current: %s)".formatted(gc.getState()));
            }

            boolean success = false;
            // The user's question as appended to the transcript; set once a member turn
            // is about to run, so a failure knows it has spend to keep (see finally).
            TranscriptEntry questionEntry = null;
            int transcriptSizeBeforeQuestion = -1;
            try {
                // Re-read after CAS to get the freshest transcript
                gc = conversationStore.read(groupConversationId);
                // A document written by a newer version is refused, as a resume refuses it
                // (this follow-up's write would drop fields this version does not know);
                // the failure path below hands the discussion back as COMPLETED.
                gc = GroupConversationSchemaMigrations.prepareForResume(gc);
                // A follow-up from a tainted turn taints the discussion (email plan v3
                // §5.3), persisted with the follow-up below.
                gc.setOrigin(TurnOrigin.combine(gc.getOrigin(), TurnOrigin.current()));

                // Resolve targetAgentId — accept either agent ID or display name
                String resolvedAgentId = targetAgentId;
                String privateConvId = MemberTurnExecutor.isReplacedKey(gc, targetAgentId)
                        ? null
                        : gc.getMemberConversationIds().get(targetAgentId);
                if (privateConvId == null) {
                    // Try resolving as display name
                    for (var entry : gc.getMemberDisplayNames().entrySet()) {
                        if (targetAgentId.equalsIgnoreCase(entry.getValue())) {
                            resolvedAgentId = entry.getKey();
                            privateConvId = gc.getMemberConversationIds().get(resolvedAgentId);
                            break;
                        }
                    }
                }
                if (privateConvId == null) {
                    throw new GroupMemberNotFoundException(
                            // The caller-supplied targetAgentId is deliberately NOT echoed.
                            // REST maps this to 404 with a curated body; keeping the id out
                            // keeps the message safe wherever it DOES surface — e.g. the MCP
                            // tools, which return it as their error string.
                            "The requested agent is not a member of this group conversation. Available members: %s"
                                    .formatted(gc.getMemberDisplayNames()));
                }

                // A follow-up is a paid member turn like any other: it may not run a
                // discussion past the budget its phases were held to.
                if (GroupCostLedger.exceedsCeiling(gc, groupConversationService.resolveEffectiveCostCeiling(gc))) {
                    throw new GroupCostCeilingExceededException(
                            "Cannot follow up: the discussion has already reached its cost ceiling");
                }

                // Resolve display name
                String displayName = gc.getMemberDisplayNames().getOrDefault(resolvedAgentId, resolvedAgentId);

                // Record the user's follow-up question on the transcript
                transcriptSizeBeforeQuestion = gc.getTranscript().size();
                questionEntry = new TranscriptEntry(
                        "user", "User", question, -1, "Follow-up",
                        TranscriptEntryType.FOLLOW_UP, Instant.now(), null, resolvedAgentId);
                gc.getTranscript().add(questionEntry);

                // Call the agent's private conversation
                InputData inputData = new InputData();
                inputData.setInput(question);
                Map<String, Context> context = new LinkedHashMap<>();
                // Snapshot, never the live list: the member conversation serialises this
                // context on its own thread while this one keeps appending to the
                // transcript (see the same hand-off in executeAgentTurn). As the agent may
                // see it: a member that requires peer verification gets every unverified
                // peer entry withheld, as in a phase turn.
                List<TranscriptEntry> followUpTranscript = GroupSigningGuard.viewOf(signingGuard, resolvedAgentId, gc).transcript();
                context.put("groupTranscript", new Context(Context.ContextType.object, followUpTranscript));
                context.put("groupId", new Context(Context.ContextType.string, gc.getGroupId()));
                context.put("groupConversationId", new Context(Context.ContextType.string, gc.getId()));
                CheckBackChain.put(context, gc.getFollowUpDepth());
                // As a phase turn: the files other members shared since this member's
                // last turn, and the hop state they arrived with.
                List<AttachmentSelector> pendingMarks = new ArrayList<>();
                groupConversationService.deliverMemberShares(gc, privateConvId, context, pendingMarks);
                GroupAttachmentBinder.putShareHops(gc, privateConvId, context);
                EmailApprovalGate.putGate(context, gc.getEmailApprovalGate());
                inputData.setContext(TurnOrigin.withOrigin(context, gc.getOrigin()));
                // As a phase turn: what the member was given while only the starter read
                // the discussion is not continued once other people do.
                inputData.setHistoryAudience(Set.of(groupConversationId));

                final GroupConversation followUpGc = gc;
                final String costKey = resolvedAgentId;
                // The member's pipeline failed (conversation ERROR, no output): the
                // follow-up failed — reported as such, never recorded as an answer.
                final boolean[] memberErrored = {false};
                // The turn was dropped without consuming the question (the member was busy
                // or paused): there is no answer, and the shared files are still owed.
                final boolean[] memberSkipped = {false};
                // Under the discussion's email approval gate the member asked for approval:
                // the group rejects it below, as in a phase turn.
                final SimpleConversationMemorySnapshot[] gatedPause = {null};
                // As a phase turn (MemberTurnExecutor.executeAgentTurn): the member carries
                // the chatting user's credentials only when an author saved the group.
                boolean withhold = !groupConversationService.releasesCallerTokensOutsideLeg(gc);
                final String memberAgentId = resolvedAgentId;
                int timeoutSeconds = groupConversationService.resolveAgentTimeoutSeconds(gc);
                String askedConversationId = privateConvId;
                String response = null;
                int refusedHistories = 0;
                boolean asked = false;
                while (!asked) {
                    // Per attempt, so that an attempt never answers for another.
                    final String conversationId = askedConversationId;
                    final CompletableFuture<String> responseFuture = new CompletableFuture<>();
                    final boolean[] historyRefused = {false};
                    memberSkipped[0] = false;
                    try {
                        CallerIdentityContext.withCredentialsWithheldIf(withhold, () -> {
                            conversationService.say(DEFAULT_ENV, memberAgentId, conversationId, true, true, null, inputData, false,
                                    new ConversationResponseHandler() {
                                        @Override
                                        public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                                            // The turn was processed: only now are the shared files delivered.
                                            GroupAttachmentBinder.markMemberSharesDelivered(followUpGc, conversationId, pendingMarks);
                                            book(snapshot);
                                            if (followUpGc.getEmailApprovalGate() != null && snapshot != null
                                                    && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                                                gatedPause[0] = snapshot;
                                                responseFuture.complete(null);
                                                return;
                                            }
                                            String response = groupConversationService.extractResponse(snapshot);
                                            if (MemberTurnExecutor.endedInErrorWithoutAnswer(snapshot, response)) {
                                                memberErrored[0] = true;
                                                response = null;
                                            }
                                            responseFuture.complete(response);
                                        }

                                        @Override
                                        public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                                            // The snapshot is the persisted state: its output is an earlier
                                            // turn's, never an answer to this question.
                                            book(snapshot);
                                            memberSkipped[0] = true;
                                            // Somebody joined while the question was queued: asked again
                                            // below, on the thread that carries the credential rule.
                                            historyRefused[0] = snapshot != null && snapshot.getError() != null
                                                    && TurnError.HISTORY_NOT_FOR_AUDIENCE.equals(snapshot.getError().code());
                                            responseFuture.complete(null);
                                        }

                                        // The same bookkeeping as a phase turn (MemberTurnExecutor): the
                                        // tracking propagation is the only writer of createdAgentIds,
                                        // which close/delete cleanup undeploys from, and the cost harvest
                                        // keeps totalCost — and so the ceiling — honest.
                                        private void book(SimpleConversationMemorySnapshot snapshot) {
                                            propagateDynamicAgentTracking(snapshot, followUpGc);
                                            GroupCostLedger.accumulateMemberCost(followUpGc, costKey, snapshot);
                                            // F6: the follow-up's spend goes to the team like a phase turn's.
                                            groupConversationService.chargeTeamBudget(followUpGc);
                                        }
                                    });
                            return null;
                        });
                    } catch (IConversationService.ConversationHistoryAudienceException e) {
                        historyRefused[0] = true;
                        responseFuture.complete(null);
                    } catch (Exception e) {
                        throw new GroupExecutionException("Failed to call agent '%s': %s".formatted(resolvedAgentId, e.getMessage()), e);
                    }

                    try {
                        response = responseFuture.get(timeoutSeconds, TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        // Stop the member's turn, as a timed-out phase turn is stopped
                        // (MemberTurnExecutor.stopTimedOutAttempt). Left running, it kept
                        // calling the model, and its spend and the agents it created landed
                        // on this follow-up's copy of the discussion after that copy was
                        // stored for the last time, so they never reached the stored one.
                        try {
                            conversationService.cancelConversation(conversationId, ControlSignal.CANCEL_GRACEFUL, "system:group");
                        } catch (Exception cancelFailure) {
                            LOGGER.debugf("Could not cancel the timed-out follow-up turn of %s: %s", LogSanitizer.sanitize(resolvedAgentId),
                                    LogSanitizer.sanitize(cancelFailure.getMessage()));
                        }
                        // The stop is cooperative: give the turn a short, bounded time to settle, so
                        // that the spend and the created agents its callback adds to this copy are
                        // there when it is written below. A turn that outlasts the wait is not
                        // covered: its late spend is lost to the stored discussion.
                        try {
                            responseFuture.get(Math.max(1, Math.min(MemberTurnExecutor.RETRY_DRAIN_SECONDS, timeoutSeconds)), TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        } catch (ExecutionException | TimeoutException stillRunning) {
                            LOGGER.debugf("The timed-out follow-up turn of %s had not stopped when its discussion was stored",
                                    LogSanitizer.sanitize(resolvedAgentId));
                        }
                        throw new GroupTimeoutException("Follow-up timed out for agent '%s'".formatted(resolvedAgentId), e);
                    } catch (ExecutionException | InterruptedException e) {
                        if (e instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                        throw new GroupExecutionException("Follow-up failed for agent '%s': %s".formatted(resolvedAgentId, e.getMessage()), e);
                    }
                    asked = !historyRefused[0];
                    if (!asked) {
                        // As a phase turn: a fresh conversation, a bounded number of times, and
                        // none for a discussion that was ended or deleted in the meantime.
                        if (refusedHistories++ >= MemberTurnExecutor.MAX_REFUSED_HISTORIES
                                || groupConversationService.discussionEnded(gc.getId())) {
                            var refused = new IConversationService.ConversationHistoryAudienceException(conversationId);
                            throw new GroupExecutionException("Failed to call agent '%s': %s".formatted(resolvedAgentId, refused.getMessage()),
                                    refused);
                        }
                        try {
                            // Its start can run a model too: under the same credential rule.
                            askedConversationId = CallerIdentityContext.withCredentialsWithheldIf(withhold,
                                    () -> groupConversationService.replaceFollowUpConversation(followUpGc, memberAgentId, displayName,
                                            conversationId, context, pendingMarks));
                        } catch (Exception e) {
                            throw new GroupExecutionException("Failed to call agent '%s': %s".formatted(resolvedAgentId, e.getMessage()), e);
                        }
                        inputData.setContext(TurnOrigin.withOrigin(context, gc.getOrigin()));
                    }
                }
                final String answeringConversationId = askedConversationId;
                if (memberErrored[0]) {
                    throw new GroupExecutionException(
                            "Follow-up failed for agent '%s': its conversation ended in ERROR without an answer".formatted(resolvedAgentId));
                }
                if (memberSkipped[0]) {
                    throw new GroupExecutionException(
                            "Follow-up was not processed by agent '%s': its conversation was busy or paused. Try again later."
                                    .formatted(resolvedAgentId));
                }

                // Record the agent's response on the transcript, signed if the agent signs,
                // so a peer that verifies sees it in a later continuation
                if (gatedPause[0] != null) {
                    // Nobody decides a gated discussion's calls: rejected at once, and the
                    // answer the member gives without the tool is the follow-up's (signed).
                    TranscriptEntry toolless = CallerIdentityContext.withCredentialsWithheldIf(withhold,
                            () -> groupConversationService.rejectGatedFollowUpPause(followUpGc, memberAgentId, displayName,
                                    answeringConversationId, gatedPause[0], timeoutSeconds));
                    if (toolless == null) {
                        throw new GroupExecutionException(
                                "Follow-up failed for agent '%s': it asked for an approval, which a discussion under the email approval gate refuses, and gave no answer without it"
                                        .formatted(resolvedAgentId));
                    }
                    gc.getTranscript().add(toolless);
                } else {
                    TranscriptEntry answer = new TranscriptEntry(
                            resolvedAgentId, displayName, response, -1, "Follow-up",
                            TranscriptEntryType.FOLLOW_UP, Instant.now(), null, null);
                    gc.getTranscript().add(signingGuard != null ? signingGuard.sign(gc, answer) : answer);
                }

                // Transition back to COMPLETED — atomically (CAS on IN_PROGRESS) so a
                // follow-up that races a cancel cannot resurrect a CANCELLED terminal
                // state via an unconditional whole-document write. Mirrors the CAS the
                // error path below already uses.
                gc.setState(GroupConversationState.COMPLETED);
                gc.setLastModified(Instant.now());
                try {
                    conversationStore.updateIfState(gc, GroupConversationState.IN_PROGRESS);
                } catch (IResourceStore.ResourceModifiedException
                        | IGroupConversationStore.GroupConversationGoneException e) {
                    // A concurrent cancel/delete moved the conversation out of
                    // IN_PROGRESS while the follow-up ran — do not overwrite that
                    // terminal state; the follow-up exchange is not applied.
                    throw new GroupDiscussionException(
                            "Follow-up could not be applied: the conversation was concurrently "
                                    + "cancelled or deleted",
                            e);
                }

                success = true;
                counterGroupFollowUp.increment();
                return gc;

            } finally {
                if (!success) {
                    // Restore COMPLETED state so the conversation remains usable.
                    // Wrap in try-catch to avoid masking the original exception.
                    boolean bookkeepingPersisted = false;
                    if (questionEntry != null) {
                        // The failed turn may still have cost money or created agents, and
                        // the callback already folded both into this document: keep them
                        // (later ceilings and terminal cleanup read them), but not the
                        // question — no answer was recorded for it. Conditional on the
                        // run state, so a concurrent cancel or delete is never overwritten.
                        try {
                            // The question and any answer appended after it: neither stays.
                            while (gc.getTranscript().size() > transcriptSizeBeforeQuestion) {
                                gc.getTranscript().remove(gc.getTranscript().size() - 1);
                            }
                            gc.setState(GroupConversationState.COMPLETED);
                            gc.setLastModified(Instant.now());
                            conversationStore.updateIfState(gc, GroupConversationState.IN_PROGRESS);
                            bookkeepingPersisted = true;
                        } catch (IResourceStore.ResourceModifiedException
                                | IGroupConversationStore.GroupConversationGoneException concurrent) {
                            // Cancelled or deleted meanwhile: that state stands.
                            bookkeepingPersisted = true;
                        } catch (Exception writeEx) {
                            LOGGER.warnf("Failed to persist follow-up bookkeeping for %s: %s",
                                    LogSanitizer.sanitize(groupConversationId), writeEx.getMessage());
                        }
                    }
                    try {
                        if (!bookkeepingPersisted) {
                            conversationStore.compareAndSetState(groupConversationId,
                                    GroupConversationState.IN_PROGRESS, GroupConversationState.COMPLETED);
                        }
                    } catch (Exception recoveryEx) {
                        LOGGER.warnf("Failed to restore COMPLETED state after follow-up error for %s: %s",
                                LogSanitizer.sanitize(groupConversationId), recoveryEx.getMessage());
                    }
                }
            }
        } finally {
            operationsInProgress.remove(groupConversationId);
        }
    }

    public GroupConversation continueDiscussion(String groupConversationId, String question,
                                                GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        // Validate before taking the guard / transitioning state — a blank question
        // would
        // otherwise be appended to the transcript and drive every phase's agent input.
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question must not be null or blank");
        }

        if (!operationsInProgress.add(groupConversationId)) {
            throw new GroupDiscussionException(
                    "Another operation is already in progress for this group conversation");
        }
        try {
            GroupConversation gc = conversationStore.read(groupConversationId);
            // Refused before the claim, as a follow-up is: see followUpWithMember. The
            // handback below stays for a document replaced by a newer version in between.
            GroupConversationSchemaMigrations.prepareForResume(gc);

            // Atomic state transition: COMPLETED → IN_PROGRESS
            if (!conversationStore.compareAndSetState(groupConversationId, GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)) {
                throw new GroupDiscussionException(
                        "Cannot continue: conversation is not in COMPLETED state (current: %s)".formatted(gc.getState()));
            }

            // Re-read after CAS. The CAS already committed IN_PROGRESS and nothing else
            // has changed yet, so a failed read hands the discussion back as COMPLETED:
            // left alone it would stay IN_PROGRESS with no leg running, and every retry
            // would be refused until startup crash recovery.
            try {
                gc = conversationStore.read(groupConversationId);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException | RuntimeException e) {
                try {
                    conversationStore.compareAndSetState(groupConversationId, GroupConversationState.IN_PROGRESS,
                            GroupConversationState.COMPLETED);
                } catch (Exception recoveryEx) {
                    LOGGER.warnf("Failed to restore COMPLETED state after a failed re-read for %s: %s",
                            LogSanitizer.sanitize(groupConversationId), recoveryEx.getMessage());
                }
                throw e;
            }
            // A document written by a newer version is refused, as a resume refuses it:
            // this
            // round's write would drop the fields this version does not know. The CAS above
            // is handed back, so the discussion stays COMPLETED and a newer node can go on.
            try {
                gc = GroupConversationSchemaMigrations.prepareForResume(gc);
            } catch (GroupDiscussionException e) {
                try {
                    conversationStore.compareAndSetState(groupConversationId, GroupConversationState.IN_PROGRESS,
                            GroupConversationState.COMPLETED);
                } catch (Exception recoveryEx) {
                    LOGGER.warnf("Failed to restore COMPLETED state after a schema refusal for %s: %s",
                            LogSanitizer.sanitize(groupConversationId), recoveryEx.getMessage());
                }
                throw e;
            }
            // A continuation from a tainted turn taints the discussion for good (email
            // plan v3 §5.3); every member turn of this round reads it from gc.
            gc.setOrigin(TurnOrigin.combine(gc.getOrigin(), TurnOrigin.current()));
            gc.setCredentialsWithheld(groupConversationService.startsWithheld());

            // Increment round and append the new question. Persist the follow-up as the
            // run's resumeQuestion so that if a continuation round pauses at an HITL gate,
            // resumeDiscussion re-runs the remaining phases with THIS question rather than
            // the stale round-1 one. Uses a dedicated field (not originalQuestion, which
            // the UI shows as the conversation title) so continuations don't rewrite it.
            // A document from before answered rounds were counted: pin its history from
            // the record as it stands, before the next lines clear the evidence and the
            // round number stops saying anything.
            gc.establishAnswerHistory();
            gc.setRound(gc.getRound() + 1);
            // Mark where this round's transcript begins, BEFORE appending its
            // question. Everything that asks "what did this round conclude?" scopes
            // to it; without the mark, a round whose synthesis produced nothing
            // adopts the previous round's conclusion as its own.
            gc.setRoundStartTranscriptIndex(gc.getTranscript().size());
            // Clearing these is the other half, and the previous fix omitted it:
            // scoping the SCAN cannot change the outcome while the FIELDS still hold
            // round 1's values. The extraction is `.ifPresent(...)` with no else, and
            // recordDissents MERGES into an existing DecisionRecord — so a round whose
            // synthesis produced nothing kept the previous round's answer and verdict,
            // and had this round's dissents merged onto them.
            gc.setSynthesizedAnswer(null);
            gc.setDecision(null);
            // The previous round's outcome goes in the same persisted write: a status
            // read while round 2 is IN_PROGRESS must not report round 1's ANSWERED.
            // answeredRounds is the discussion's history and stays.
            DiscussionOutcomes.clear(gc);
            // I12: same defensive class as the two fields above — completion already
            // clears the facilitator's one-off phase divergence, but a continuation
            // must never run round N+1 against round N's inserted phases or count
            // its extensions against stale phase indices.
            gc.setRuntimePhases(null);
            gc.clearFacilitatorExtensions();
            // I11 (final-review finding): the negotiation table is a ROUND-scoped
            // conclusion like the two fields above. Left in place, round 2 of a
            // NEGOTIATION group runs against round 1's proposals — a single fresh
            // acceptance can then reach "unanimous agreement" on signatures cast
            // for a DIFFERENT question, and the signed-acceptance indices in the
            // decision would even point at round 1's transcript entries.
            gc.setNegotiation(null);
            // A COMPLETED discussion is never paused, so whatever pause bookkeeping it
            // still carries belongs to an earlier round. A new round starts its turn
            // counter at zero (executeDiscussion seeds it from pausedTurnCount) and its
            // no-progress guard clean — also for a document stored before
            // failConversation cleared these.
            gc.setPausedTurnCount(0);
            gc.setHitlLastPauseFingerprint(null);
            gc.setResumeQuestion(question);
            gc.getTranscript().add(new TranscriptEntry(
                    "user", "User", question, 0, "Question",
                    TranscriptEntryType.QUESTION, Instant.now(), null, null));
            gc.setLastModified(Instant.now());
            // Conditional write (CAS on IN_PROGRESS): an unconditional whole-document
            // update here would resurrect a conversation that a concurrent
            // cancel/close/delete moved to a terminal state in the window after our CAS
            // above. Terminal states must stay irreversible (mirrors followUpWithMember).
            try {
                conversationStore.updateIfState(gc, GroupConversationState.IN_PROGRESS);
            } catch (IResourceStore.ResourceModifiedException
                    | IGroupConversationStore.GroupConversationGoneException e) {
                throw new GroupDiscussionException(
                        "Cannot continue: the conversation was concurrently cancelled, closed or deleted", e);
            }
            counterGroupContinue.increment();

            // Pre-register the control token BEFORE the config-load window so a cancel
            // racing the gap between the CAS above and executeDiscussion's own token
            // registration takes the signal path (stops at the top-of-phase check)
            // rather than the DB branch, which would CAS to CANCELLED and then be
            // overwritten by this leg (mirrors startAndDiscussAsync / resumeDiscussion).
            discussionControls.put(groupConversationId, new DiscussionControlToken());

            // Load the group config and re-execute — wrapped in try-catch so that
            // failures before executeDiscussion() (which has its own failConversation
            // logic) still set the GC to FAILED rather than leaving it IN_PROGRESS.
            try {
                IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(gc.getGroupId());
                if (currentGroupId == null) {
                    throw new IResourceStore.ResourceNotFoundException("Group not found.");
                }
                AgentGroupConfiguration config = groupStore.read(gc.getGroupId(), currentGroupId.getVersion());

                // Resolve phases and re-execute
                List<DiscussionPhase> phases = groupConversationService.resolvePhases(config);
                if (phases.isEmpty()) {
                    // A group config with no phases is a server-side misconfiguration the
                    // caller cannot fix by retrying, not a conversation-state conflict.
                    throw new GroupExecutionException("No discussion phases are defined for this group.");
                }

                // Continuation re-runs the full protocol from the first phase.
                return groupConversationService.executeDiscussion(gc, config, phases, question, listener, 0);
            } catch (Exception e) {
                // executeDiscussion handles its own failures, so this only catches
                // errors from config loading / phase resolution above. If it was never
                // reached, its finally never removed the pre-registered token — drop it
                // here (idempotent: a no-op if executeDiscussion already removed it).
                discussionControls.remove(groupConversationId);
                if (gc.getState() == GroupConversationState.IN_PROGRESS) {
                    failConversation(gc);
                }
                if (e instanceof GroupDiscussionException gde) {
                    throw gde;
                }
                if (e instanceof IResourceStore.ResourceNotFoundException rnfe) {
                    throw rnfe;
                }
                if (e instanceof IResourceStore.ResourceStoreException rse) {
                    throw rse;
                }
                throw new GroupExecutionException("Continue discussion failed: " + e.getMessage(), e);
            }
        } finally {
            operationsInProgress.remove(groupConversationId);
        }
    }

    public GroupConversation closeGroupConversation(String groupConversationId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return close(groupConversationId, null, null);
    }

    /**
     * The automatic close of a nested child discussion once its GROUP member's turn
     * has read its answer. Closes it exactly as {@link #closeGroupConversation}
     * does, except for its shared artifacts: they are carried up to
     * {@code liveParent} instead of deleted, so a sub-group whose deliverable is an
     * artifact hands it to the discussion that asked. Internal only — a close
     * requested over REST or MCP still deletes them.
     *
     * @param liveParent
     *            the parent's live instance: the monitor its artifact tools create
     *            under, and where the carried artifacts are announced
     * @param sourceLabel
     *            the GROUP member's display name, used to rename a carried artifact
     *            whose name the parent already uses
     */
    public GroupConversation closeNestedGroupConversation(String childGroupConversationId, GroupConversation liveParent, String sourceLabel)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return close(childGroupConversationId, liveParent, sourceLabel);
    }

    private GroupConversation close(String groupConversationId, GroupConversation carryArtifactsTo, String sourceLabel)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        if (!operationsInProgress.add(groupConversationId)) {
            throw new GroupDiscussionException(
                    "Another operation is already in progress for this group conversation");
        }
        try {
            GroupConversation gc = conversationStore.read(groupConversationId);

            // Atomic state transition: try each closeable state → CLOSED in turn.
            // CANCELLED is closeable so an operator can reclaim the ephemeral agents of a
            // discussion cancelled in a window where no running leg cleaned them up
            // (CANCELLED has no follow-up/continue path otherwise). REJECTED is closeable
            // for exactly the reason FAILED is — it is the same terminal shape under a
            // name that says a human decided rather than that the run broke.
            boolean transitioned = false;
            for (GroupConversationState from : CLOSEABLE_STATES) {
                transitioned = conversationStore.compareAndSetState(groupConversationId, from, GroupConversationState.CLOSED);
                if (transitioned) {
                    break;
                }
            }
            if (!transitioned) {
                throw new GroupDiscussionException(
                        "Cannot close: conversation is in %s state (expected one of %s)"
                                .formatted(gc.getState(), CLOSEABLE_STATES));
            }
            counterGroupClose.increment();

            // End all member conversations
            for (String privateConvId : gc.getMemberConversationIds().values()) {
                try {
                    conversationService.endConversation(privateConvId);
                } catch (Exception e) {
                    LOGGER.warnf("Failed to end private conversation %s during close: %s", privateConvId, e.getMessage());
                }
            }

            // Ephemeral agent cleanup (deferred from executeDiscussion)
            cleanupEphemeralAgentsForGroup(gc);

            if (carryArtifactsTo != null) {
                // A nested child's artifacts are its answer as much as its synthesis
                // is: they move up to the parent rather than going with the child.
                // Only after the CLOSED transition, so a child that could not be
                // closed keeps them; one that fails to move stays on the child.
                carryArtifactsToParent(groupConversationId, carryArtifactsTo, sourceLabel);
            } else {
                // I17: close is a lifecycle end — the working artifacts go with it.
                // Their durable trace is the transcript (accepted updates are announced
                // there and a synthesis quotes what mattered), not the working copies.
                deleteArtifactsForGroupConversation(groupConversationId);
            }

            LOGGER.infof("Group conversation %s closed — member conversations ended, ephemeral agents cleaned up",
                    LogSanitizer.sanitize(groupConversationId));

            // Re-read to return the final CLOSED state
            return conversationStore.read(groupConversationId);
        } finally {
            operationsInProgress.remove(groupConversationId);
        }
    }

    /**
     * Removes the blobs the discussion's shared attachments live in. Unlike the
     * artifact cascade below, a failure is rethrown as a
     * {@code ResourceStoreException} so the delete keeps the document and can be
     * retried.
     */
    private void deleteAttachmentsForGroupConversation(String groupConversationId) throws IResourceStore.ResourceStoreException {
        if (attachmentStore == null) {
            return;
        }
        try {
            long removed = attachmentStore.deleteByConversation(groupConversationId);
            if (removed > 0) {
                LOGGER.infof("Removed %d shared attachment(s) of group conversation %s", removed,
                        LogSanitizer.sanitize(groupConversationId));
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(
                    "Could not delete the group conversation's attachments; the conversation was kept — retry the delete", e);
        }
    }

    /**
     * I17 cascade: removes the discussion's shared artifacts. Warn-and-continue on
     * failure — a broken artifact store must not make discussions undeletable; the
     * user-keyed GDPR erasure sweep (which fails loudly) is the completeness
     * guarantee, this is the tidy path.
     */
    private void deleteArtifactsForGroupConversation(String groupConversationId) {
        if (sharedArtifactStore == null) {
            return;
        }
        try {
            long removed = sharedArtifactStore.deleteByGroupConversationId(groupConversationId);
            if (removed > 0) {
                LOGGER.infof("Removed %d shared artifact(s) of group conversation %s", removed, LogSanitizer.sanitize(groupConversationId));
            }
        } catch (Exception e) {
            LOGGER.warnf("Failed to remove shared artifacts of group conversation %s: %s",
                    LogSanitizer.sanitize(groupConversationId), e.getMessage());
        }
    }

    /**
     * Moves a closed nested child's shared artifacts to its parent: each keeps its
     * id, content and history, takes the next version (so a write that began before
     * the close fails its version check), and is re-pointed at the parent with
     * {@code carriedFromGroupConversationId} naming the child. A name the parent
     * already uses (artifact names are unique per discussion, case-insensitive) is
     * suffixed with {@code sourceLabel}. Nothing is carried into a parent that
     * already holds {@code ArtifactConfig.MAX_ARTIFACTS_LIMIT} artifacts, so its
     * listing stays far within what the store returns in one page.
     * <p>
     * Best-effort, like the delete cascade: an artifact that cannot be moved stays
     * on the closed child (readable there, removed with it) and is logged; nothing
     * here fails the parent's turn. Runs under the parent's live instance, the
     * monitor its artifact tools create under, so a parallel sibling's carry or a
     * member's create cannot claim the same name.
     */
    private void carryArtifactsToParent(String childId, GroupConversation parent, String sourceLabel) {
        if (sharedArtifactStore == null || parent.getId() == null) {
            return;
        }
        try {
            List<SharedArtifact> childArtifacts = sharedArtifactStore.listByGroupConversationId(childId);
            if (childArtifacts.isEmpty()) {
                return;
            }
            int moved = 0;
            synchronized (parent) {
                synchronized (artifactSweepLock) {
                    // The parent may be being deleted: its delete sweeps the artifacts under
                    // this same lock, so a carry that gets past this check lands before the
                    // sweep (which then removes it) and one that does not stays on the child.
                    if (!parentIsLive(parent.getId())) {
                        LOGGER.warnf("Group conversation %s is gone or being deleted; the %d artifact(s) of nested child %s stay with the child",
                                LogSanitizer.sanitize(parent.getId()), childArtifacts.size(), LogSanitizer.sanitize(childId));
                        return;
                    }
                    List<SharedArtifact> parentArtifacts = sharedArtifactStore.listByGroupConversationId(parent.getId());
                    // The comparison ArtifactTools.resolve makes (equalsIgnoreCase), not a
                    // lower-cased
                    // key: "I" and a dotless "\u0131" differ by lower-casing but resolve as one
                    // name.
                    Set<String> takenNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                    for (SharedArtifact existing : parentArtifacts) {
                        if (existing.getName() != null) {
                            takenNames.add(existing.getName());
                        }
                    }
                    int room = AgentGroupConfiguration.ArtifactConfig.MAX_ARTIFACTS_LIMIT - parentArtifacts.size();
                    for (SharedArtifact artifact : childArtifacts) {
                        if (room <= 0) {
                            LOGGER.warnf(
                                    "Group conversation %s holds the most artifacts it may; %d artifact(s) of nested child %s stay with the child",
                                    LogSanitizer.sanitize(parent.getId()), childArtifacts.size() - moved, LogSanitizer.sanitize(childId));
                            break;
                        }
                        String name = carriedArtifactName(artifact.getName(), sourceLabel, takenNames);
                        if (name == null) {
                            LOGGER.warnf("No free name for artifact %s of nested child %s; it stays with the child",
                                    LogSanitizer.sanitize(artifact.getId()), LogSanitizer.sanitize(childId));
                            continue;
                        }
                        long expectedVersion = artifact.getVersion();
                        artifact.setGroupConversationId(parent.getId());
                        artifact.setCarriedFromGroupConversationId(childId);
                        artifact.setName(name);
                        // The move takes a new version, so a member's turn that read the artifact
                        // before the close and writes it after (endConversation does not wait for
                        // in-flight turns) fails its version check instead of putting its stale
                        // copy, and the child's id, back.
                        artifact.setVersion(expectedVersion + 1);
                        try {
                            sharedArtifactStore.updateIfVersion(artifact, expectedVersion);
                        } catch (Exception e) {
                            LOGGER.warnf("Could not carry artifact %s of nested child %s to %s: %s", LogSanitizer.sanitize(artifact.getId()),
                                    LogSanitizer.sanitize(childId), LogSanitizer.sanitize(parent.getId()), e.getMessage());
                            continue;
                        }
                        takenNames.add(name);
                        room--;
                        moved++;
                        parent.queueArtifactChange(new GroupConversation.ArtifactChange(artifact.getId(), name,
                                artifact.getType() != null ? artifact.getType().name() : null, artifact.getVersion(),
                                artifact.getLastEditorAgentId(), artifact.getStatus() != null ? artifact.getStatus().name() : null, true));
                    }
                }
            }
            if (moved > 0) {
                LOGGER.infof("Carried %d shared artifact(s) of nested child %s to group conversation %s", moved,
                        LogSanitizer.sanitize(childId), LogSanitizer.sanitize(parent.getId()));
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not carry the shared artifacts of nested child %s to %s: %s", LogSanitizer.sanitize(childId),
                    LogSanitizer.sanitize(parent.getId()), e.getMessage());
        }
    }

    /**
     * True when the parent is not being deleted on this node and its document still
     * exists.
     */
    private boolean parentIsLive(String parentId) {
        if (deletesInProgress.contains(parentId)) {
            return false;
        }
        try {
            conversationStore.read(parentId);
            return true;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        } catch (Exception e) {
            // A store that cannot answer must not decide for the parent: keep the artifacts
            // on the child.
            LOGGER.warnf("Could not confirm that group conversation %s is live: %s", LogSanitizer.sanitize(parentId), e.getMessage());
            return false;
        }
    }

    /**
     * The name a carried artifact takes in the parent: its own, unless the parent
     * already uses it (case-insensitive), then {@code "<name> (<sourceLabel>)"},
     * then {@code "<name> (<sourceLabel> 2)"} and so on, cut to
     * {@link SharedArtifact#MAX_NAME_LENGTH}. {@code null} when no free name turns
     * up within a bounded number of tries.
     */
    static String carriedArtifactName(String name, String sourceLabel, Set<String> takenNames) {
        String base = name == null || name.isBlank() ? "artifact" : name.trim();
        if (base.length() <= SharedArtifact.MAX_NAME_LENGTH && !isTaken(takenNames, base)) {
            return base;
        }
        String label = sourceLabel == null || sourceLabel.isBlank() ? "sub-group" : sourceLabel.trim();
        if (label.length() > MAX_CARRIED_LABEL_LENGTH) {
            label = label.substring(0, MAX_CARRIED_LABEL_LENGTH);
        }
        for (int attempt = 1; attempt <= MAX_CARRIED_NAME_ATTEMPTS; attempt++) {
            String suffix = attempt == 1 ? " (" + label + ")" : " (" + label + " " + attempt + ")";
            int keep = Math.min(base.length(), SharedArtifact.MAX_NAME_LENGTH - suffix.length());
            String candidate = base.substring(0, keep) + suffix;
            if (!isTaken(takenNames, candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Whether {@code name} equals one of {@code takenNames}, ignoring case as the
     * artifact tools do.
     */
    private static boolean isTaken(Set<String> takenNames, String name) {
        if (takenNames instanceof TreeSet<String> sorted && String.CASE_INSENSITIVE_ORDER.equals(sorted.comparator())) {
            return sorted.contains(name);
        }
        return takenNames.stream().anyMatch(name::equalsIgnoreCase);
    }

    public List<PendingApprovalSummary> listGroupPendingApprovals(String groupId, int limit)
            throws IResourceStore.ResourceStoreException {
        // Bounded summaries — never hand full transcripts to a listing endpoint.
        // The groupId filter is applied in the QUERY (not post-limit), so a busy
        // deployment cannot push this group's items past the limit window.
        int clamped = Math.max(1, Math.min(limit, 1000));
        // I6: pending human turns join the SAME inbox — pauseType "HUMAN_TURN"
        // (plus pendingMemberId) is the kind discriminator; no third inbox. Both
        // states are queried with the FULL limit and merged oldest-pause-first,
        // then capped — filling the window with approvals before ever querying
        // human turns would starve exactly the entries a member's own inbox
        // filter needs to see.
        var pending = new ArrayList<>(
                conversationStore.findByState(GroupConversationState.AWAITING_APPROVAL, groupId, clamped));
        pending.addAll(conversationStore.findByState(GroupConversationState.AWAITING_HUMAN_INPUT, groupId, clamped));
        pending.sort(Comparator.comparing(GroupConversation::getPausedAt,
                Comparator.nullsLast(Comparator.naturalOrder())));
        // One read of each group's configuration per listing.
        var members = new GroupHumanMembers.Lookup(groupStore);
        return pending.stream()
                .limit(clamped)
                .map(gc -> {
                    var summary = new PendingApprovalSummary(
                            gc.getId(), null, gc.getUserId(), gc.getPausedAt(),
                            gc.getHitlPauseReason(),
                            gc.getHitlTimeoutPolicy() != null ? gc.getHitlTimeoutPolicy().name() : null);
                    summary.setGroupId(gc.getGroupId());
                    summary.setApprovalTimeout(gc.getHitlApprovalTimeout());
                    if (gc.getHitlPauseType() != null) {
                        summary.setPauseType(gc.getHitlPauseType().name());
                    }
                    if (gc.getPendingHumanInput() != null) {
                        summary.setPendingMemberId(gc.getPendingHumanInput().memberId());
                        summary.setPendingKind(PendingHumanInputView.kindOf(gc));
                        if (members.pendingMemberRemoved(gc)) {
                            summary.setPendingMemberRemoved(Boolean.TRUE);
                        }
                    }
                    return summary;
                })
                .toList();
    }

    /**
     * Clean up agents created during a discussion based on the lifecycle policy.
     * Called in the {@code executeDiscussion} finally block.
     */
    public void cleanupEphemeralAgents(GroupConversation gc, AgentGroupConfiguration config) {
        cleanupEphemeralAgentsCountingPending(gc, config);
    }

    /**
     * As {@link #cleanupEphemeralAgents}, and counts the agents left for a later
     * cleanup: those whose guard could not be had or was lost, whose configuration
     * could not be read, or whose undeploy or delete did not go through. An agent
     * left alone on purpose (retained, another conversation's, the policy keeps it)
     * is not counted.
     *
     * @return how many agents still need a cleanup
     */
    int cleanupEphemeralAgentsCountingPending(GroupConversation gc, AgentGroupConfiguration config) {
        List<String> createdIds = gc.getCreatedAgentIds();
        if (createdIds == null || createdIds.isEmpty()) {
            return 0;
        }

        var dynamicConfig = config.getDynamicAgents();
        LifecyclePolicy policy = dynamicConfig != null ? dynamicConfig.getLifecyclePolicy() : LifecyclePolicy.EPHEMERAL;

        // 'keep-deployed': no cleanup
        if (policy == LifecyclePolicy.KEEP_DEPLOYED) {
            return 0;
        }

        int pending = 0;
        for (String agentId : createdIds) {
            try {
                // Under the agent's guard, cluster-wide — the one teardown_agent, retain /
                // unretain and the pending-delete sweep take: none of them runs beside this
                // undeploy and delete on any node. Not to be had (held elsewhere, or the
                // lease manager degraded): the agent is left as it is and stays tracked;
                // the discussion's delete then refuses until a later attempt cleans it up.
                Boolean done = SubAgentLocks.withGuard(leaseManager, agentId, held -> {
                    if (!held.coordinated()) {
                        LOGGER.warnf("Ephemeral cleanup: cluster lease of agent '%s' is unfenced (degraded) — left for a later cleanup",
                                LogSanitizer.sanitize(agentId));
                        return false;
                    }
                    try {
                        return cleanupEphemeralAgentGuarded(agentId, gc, policy, held);
                    } finally {
                        // Inside the guard: only the holder clears what the holder marked.
                        SubAgentLocks.clearTearingDown(agentId);
                    }
                }, () -> null);
                if (done == null) {
                    LOGGER.warnf("Ephemeral cleanup: agent '%s' is being changed elsewhere — left for a later cleanup",
                            LogSanitizer.sanitize(agentId));
                }
                if (!Boolean.TRUE.equals(done)) {
                    pending++;
                }
            } catch (Exception e) {
                LOGGER.warnf("Ephemeral cleanup failed for agent '%s': %s", agentId, e.getMessage());
                pending++;
            }
        }
        return pending;
    }

    /**
     * One agent's ephemeral cleanup, holding its guard.
     *
     * @return {@code true} when nothing is left to do for the agent (cleaned up,
     *         gone, or left alone on purpose); {@code false} when it needs a later
     *         cleanup
     */
    private boolean cleanupEphemeralAgentGuarded(String agentId, GroupConversation gc, LifecyclePolicy policy, SubAgentLocks.Guard guard) {
        // Origin and retain flag in one read from the primary, under the guard: a
        // lagging secondary could still answer the version before a retain_agent
        // stored retained=true. Unreadable decides nothing — not "not retained", not
        // "no origin": the agent is left for a later cleanup.
        IAgentStore.CurrentAgent current;
        try {
            current = agentStore.readCurrentOnPrimary(agentId);
        } catch (Exception e) {
            LOGGER.warnf("Ephemeral cleanup: agent '%s' could not be read — left for a later cleanup: %s", LogSanitizer.sanitize(agentId),
                    e.getMessage());
            return false;
        }
        if (current == null || current.configuration() == null) {
            // No configuration left (an earlier cleanup or teardown_agent deleted it):
            // nothing to delete or decide. Dropped from the runtime once more, best
            // effort, and done — a retry of the discussion's delete must not wait on an
            // agent that no longer exists.
            try {
                agentFactory.undeployAgent(DEFAULT_ENV, agentId, null);
            } catch (RuntimeException e) {
                LOGGER.debugf("Ephemeral cleanup: could not drop deleted agent '%s' from the runtime: %s", LogSanitizer.sanitize(agentId),
                        e.getMessage());
            }
            return true;
        }
        AgentConfiguration.DynamicOrigin origin = current.configuration().getDynamicOrigin();
        // The created list alone used to decide a PERMANENT delete here, the
        // same trust teardown_agent placed in it. The agent's own dynamicOrigin
        // must name this discussion too (review #3):
        // - names this discussion: the policy applies in full;
        // - names another conversation/discussion: not ours — left alone;
        // - no marker (created before markers existed, or never created by
        // create_sub_agent at all): undeploy only, never delete.
        OriginVerdict verdict = origin == null
                ? OriginVerdict.UNVERIFIED
                : gc.getId() != null && gc.getId().equals(origin.getCreatedInGroupConversationId())
                        ? OriginVerdict.CREATED_HERE
                        : OriginVerdict.FOREIGN;
        if (verdict == OriginVerdict.FOREIGN) {
            LOGGER.warnf("Ephemeral cleanup: agent '%s' was not created by group conversation %s — leaving it alone",
                    LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(gc.getId()));
            return true;
        }
        if (policy == LifecyclePolicy.AGENT_DECIDES) {
            // The flag on the agent is the authority: retain_agent and unretain_agent
            // write it at once, under this same guard, and the discussion's own list may
            // lag behind either. The list decides only for an agent without the flag.
            Boolean flag = origin != null ? origin.getRetained() : null;
            if (flag != null ? flag : gc.getRetainedAgentIds().contains(agentId)) {
                LOGGER.infof("Ephemeral cleanup: agent '%s' retained by creator — skipping", LogSanitizer.sanitize(agentId));
                return true;
            }
        }
        boolean shouldDelete = (policy == LifecyclePolicy.EPHEMERAL || policy == LifecyclePolicy.AGENT_DECIDES)
                && verdict == OriginVerdict.CREATED_HERE;
        if (verdict == OriginVerdict.UNVERIFIED && policy != LifecyclePolicy.UNDEPLOY_ONLY) {
            LOGGER.warnf("Ephemeral cleanup: agent '%s' carries no verifiable dynamic origin — undeploying only, not deleting",
                    LogSanitizer.sanitize(agentId));
        }
        if (!guard.stillHeld()) {
            LOGGER.warnf("Ephemeral cleanup: lost the lease of agent '%s' — left for a later cleanup", LogSanitizer.sanitize(agentId));
            return false;
        }
        String intentId = PendingSubAgentDeletes.newIntentId();
        boolean intentRecorded = false;
        if (shouldDelete) {
            // A retain_agent waiting for this guard on this node refuses once it gets it.
            SubAgentLocks.markTearingDown(agentId);
            if (pendingDeletes != null) {
                // Write-ahead, before the first deployment change: whatever this cleanup
                // cannot finish from here (a failure, a crash, a marker write that fails
                // afterwards) the pending-delete sweep does. Not recorded, nothing changes.
                if (!pendingDeletes.recordIntent(agentId, intentId, List.of(), true)) {
                    LOGGER.warnf("Ephemeral cleanup: agent '%s' left as it is — its delete could not be recorded", LogSanitizer.sanitize(agentId));
                    return false;
                }
                intentRecorded = true;
                if (!guard.stillHeld()) {
                    // Lost while the intent was written: no deployment write without the
                    // guard. Nothing changed, so the intent goes.
                    pendingDeletes.withdrawIntent(agentId, intentId);
                    LOGGER.warnf("Ephemeral cleanup: lost the lease of agent '%s' — left for a later cleanup", LogSanitizer.sanitize(agentId));
                    return false;
                }
            }
        }
        // The records first, the registry second: the deployment sweep deploys
        // what is recorded deployed and not served, so a sweep running between a
        // registry drop and the record write would deploy the agent again.
        List<Integer> flipped = markDeploymentRecordsUndeployed(agentId);
        try {
            agentFactory.undeployAgent(DEFAULT_ENV, agentId, null);
        } catch (RuntimeException e) {
            // Still served: the records go back to deployed, or they would say
            // undeployed for an agent that answers. Nothing is deleted either, so the
            // intent goes.
            restoreDeploymentRecords(agentId, flipped);
            if (intentRecorded) {
                pendingDeletes.withdrawIntent(agentId, intentId);
            }
            LOGGER.warnf("Ephemeral cleanup: could not undeploy agent '%s' — left for a later cleanup: %s", LogSanitizer.sanitize(agentId),
                    e.getMessage());
            return false;
        }
        LOGGER.infof("Ephemeral cleanup: undeployed agent '%s'", agentId);

        if (!shouldDelete) {
            return true;
        }
        return deleteEphemeralAgent(agentId, gc.getId(), guard, intentId, intentRecorded);
    }

    /** What an agent's {@code dynamicOrigin} says about who created it. */
    enum OriginVerdict {
        CREATED_HERE, FOREIGN, UNVERIFIED
    }

    /**
     * Load the group config and run ephemeral-agent cleanup for a terminal
     * operation (close / delete).
     *
     * @return how many agents still need a cleanup; a group configuration that
     *         cannot be read counts every created agent. A group configuration that
     *         no longer exists cleans up nothing and counts nothing: no later
     *         attempt could read its policy either, so the discussion is not held
     *         back by it (its agents stay as they are; see the Group Conversations
     *         guide)
     */
    private int cleanupEphemeralAgentsForGroup(GroupConversation gc) {
        AgentGroupConfiguration config;
        try {
            IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(gc.getGroupId());
            if (currentGroupId == null) {
                return groupGone(gc);
            }
            config = groupStore.read(gc.getGroupId(), currentGroupId.getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return groupGone(gc);
        } catch (Exception e) {
            LOGGER.warnf("Ephemeral agent cleanup failed for group conversation %s: %s",
                    LogSanitizer.sanitize(gc.getId()), e.getMessage());
            return gc.getCreatedAgentIds() == null ? 0 : gc.getCreatedAgentIds().size();
        }
        return cleanupEphemeralAgentsCountingPending(gc, config);
    }

    private static int groupGone(GroupConversation gc) {
        if (gc.getCreatedAgentIds() != null && !gc.getCreatedAgentIds().isEmpty()) {
            LOGGER.warnf("Ephemeral agent cleanup skipped for group conversation %s: its group no longer exists, so its lifecycle policy "
                    + "is unknown — %d created agent(s) left as they are", LogSanitizer.sanitize(gc.getId()), gc.getCreatedAgentIds().size());
        }
        return 0;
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
            LOGGER.warnf("Ephemeral cleanup: could not mark the deployment record(s) of agent '%s' undeployed: %s", LogSanitizer.sanitize(agentId),
                    e.getMessage());
        }
        return flipped;
    }

    /** Puts back the records {@link #markDeploymentRecordsUndeployed} flipped. */
    private void restoreDeploymentRecords(String agentId, List<Integer> versions) {
        for (Integer version : versions) {
            try {
                deploymentStore.setDeploymentInfo(DEFAULT_ENV.toString(), agentId, version, DeploymentStatus.deployed);
            } catch (Exception e) {
                LOGGER.errorf("Ephemeral cleanup: agent '%s' version %d is still deployed, but its deployment record now says undeployed: %s",
                        LogSanitizer.sanitize(agentId), version, e.getMessage());
            }
        }
    }

    /**
     * Permanently deletes an undeployed ephemeral agent, whose intent (if there is
     * a pending-delete owner) {@link #cleanupEphemeralAgentGuarded} recorded before
     * the undeploy. A delete that fails or stops part-way is then finished, or
     * found never to have happened, by the pending-delete sweep; nothing is started
     * once the agent's guard is lost.
     *
     * @return {@code true} when the configuration is gone (what is left of it is
     *         the sweep's); {@code false} when it may still be there and the agent
     *         needs a later cleanup
     */
    private boolean deleteEphemeralAgent(String agentId, String groupConversationId, SubAgentLocks.Guard guard, String intentId,
                                         boolean intentRecorded) {
        if (!guard.stillHeld()) {
            // Nothing irreversible without the guard. Nothing to put back (the
            // undeploy was decided), so the intent goes.
            if (intentRecorded) {
                pendingDeletes.withdrawIntent(agentId, intentId);
            }
            LOGGER.warnf("Ephemeral cleanup: agent '%s' undeployed but not deleted — its lease was lost", LogSanitizer.sanitize(agentId));
            return false;
        }
        try {
            agentStore.deleteAllPermanently(agentId);
        } catch (RuntimeException e) {
            CurrentVersion current = currentVersionOnPrimary(agentId);
            if (current == CurrentVersion.EXISTS) {
                // Survived: undeployed, still tracked, and the discussion's delete waits
                // for a later cleanup. The intent would only be dropped by the sweep.
                if (intentRecorded) {
                    pendingDeletes.withdrawIntent(agentId, intentId);
                }
                LOGGER.warnf("Ephemeral cleanup: agent '%s' undeployed but its delete failed — left for a later cleanup: %s",
                        LogSanitizer.sanitize(agentId), e.getMessage());
                return false;
            }
            if (current == CurrentVersion.UNREADABLE) {
                // May be gone, may not: the intent stays and the sweep decides from the
                // primary. Until then, a later cleanup tries again.
                LOGGER.warnf("Ephemeral cleanup: delete of agent '%s' failed and its outcome could not be read: %s",
                        LogSanitizer.sanitize(agentId), e.getMessage());
                return false;
            }
            // A partial delete: the current version is gone (MongoDB removes it before
            // the history). The intent hands the history to the sweep.
            LOGGER.warnf("Ephemeral cleanup: delete of agent '%s' removed its configuration but then failed — the rest is retried in the "
                    + "background: %s", LogSanitizer.sanitize(agentId), e.getMessage());
            retireDescriptor(agentId, groupConversationId);
            boolean recordsLeft = !retireDeploymentRecords(agentId);
            if (pendingDeletes != null) {
                pendingDeletes.record(agentId, true, recordsLeft);
            }
            return true;
        }
        retireDescriptor(agentId, groupConversationId);
        boolean recordsLeft = !retireDeploymentRecords(agentId);
        if (pendingDeletes != null) {
            if (recordsLeft) {
                pendingDeletes.record(agentId, false, true);
            } else {
                pendingDeletes.clearIntent(agentId, intentId);
            }
        }
        LOGGER.infof("Ephemeral cleanup: deleted agent '%s'", agentId);
        return true;
    }

    private void retireDescriptor(String agentId, String groupConversationId) {
        ConfigChangeContext.run(ChangeContext.system("ephemeral cleanup of group conversation " + groupConversationId, null),
                () -> DescriptorRetirement.retirePermanentlyDeleted(descriptorStore, agentId));
    }

    private enum CurrentVersion {
        GONE, EXISTS, UNREADABLE
    }

    /** Whether the agent still has a current version, read from the primary. */
    private CurrentVersion currentVersionOnPrimary(String agentId) {
        try {
            return agentStore.hasCurrentVersionOnPrimary(agentId) ? CurrentVersion.EXISTS : CurrentVersion.GONE;
        } catch (Exception unreadable) {
            return CurrentVersion.UNREADABLE;
        }
    }

    /**
     * A deployment record left behind by a deleted ephemeral agent makes the
     * runtime retry a doomed redeploy. Never fatal — the agent is already gone
     * either way, the pending-delete sweep retries it, and the startup sweep in
     * AgentDeploymentManagement retires anything missed here.
     *
     * @return whether the records are gone
     */
    private boolean retireDeploymentRecords(String agentId) {
        if (deploymentStore == null) {
            return true;
        }
        try {
            deploymentStore.deleteDeploymentInfos(agentId);
            return true;
        } catch (Exception e) {
            LOGGER.warnf("Ephemeral cleanup: could not clear deployment record(s) for agent '%s': %s", agentId, e.getMessage());
            return false;
        }
    }

    /** Terminal states: no further transition may overwrite them. */
    private static boolean isTerminalState(GroupConversationState state) {
        return state == GroupConversationState.COMPLETED
                || state == GroupConversationState.FAILED
                || state == GroupConversationState.REJECTED
                || state == GroupConversationState.CANCELLED
                || state == GroupConversationState.CLOSED;
    }

    public void failConversation(GroupConversation gc) {
        // Never write unconditionally: conversationStore.update() is a whole-document
        // replace, so it would clobber a terminal state (e.g. a cross-pod CANCELLED)
        // with FAILED. (It no longer re-creates a deleted conversation — it throws
        // GroupConversationGoneException — but the terminal-state race remains.)
        //
        // The CAS expectation must come from the PERSISTED state, not the in-memory
        // one:
        // executeDiscussion flips gc to SYNTHESIZING in memory BEFORE the synthesis
        // phase
        // runs and only persists it afterwards, so a CAS on the in-memory value would
        // lose
        // the race and silently strand the conversation IN_PROGRESS forever.
        var inMemoryState = gc.getState();
        GroupConversationState expected;
        try {
            expected = conversationStore.read(gc.getId()).getState();
        } catch (Exception e) {
            expected = inMemoryState; // best effort — the re-read failed
        }
        if (expected == null) {
            expected = inMemoryState;
        }

        // The round failed; the discussion fails only if no round of it ever answered
        // (the same rule as a round that ends without an answer): an earlier answer
        // keeps it COMPLETED — continuable once the provider is back, agents kept.
        var priorOutcome = gc.getOutcome();
        var priorOutcomeReason = gc.getOutcomeReason();
        gc.setState(gc.hasAnsweredRound() ? GroupConversationState.COMPLETED : GroupConversationState.FAILED);
        DiscussionOutcomes.failed(gc);
        // The failed round's pause bookkeeping dies with it, as on a normal completion
        // and in failDiscussionNoProgress. COMPLETED is continuable: a continuation
        // seeds its turn counter from pausedTurnCount and would start with the
        // round's budget already spent, and a stale fingerprint could trip the
        // no-progress guard on the next round's first TASK pause.
        gc.setPausedTurnCount(0);
        gc.setHitlLastPauseFingerprint(null);
        gc.setLastModified(Instant.now());
        // Count the failure itself, never the outcome of the race — otherwise a lost
        // CAS
        // would hide the failure from operators entirely.
        counterGroupFailure.increment();

        if (expected == null || isTerminalState(expected)) {
            // Another writer already made it terminal — honor that. Align the in-memory
            // state with it (mirrors persistedTerminalOverride) so executeDiscussion's
            // finally makes the RIGHT ephemeral-agent decision: leaving a stale FAILED
            // here would undeploy the agents of a conversation that is actually COMPLETED
            // (whose agents a follow-up/continue must reuse) or already CLOSED.
            if (expected != null) {
                gc.setState(expected);
            }
            // The outcome goes back with the state: a returned object must not say
            // CANCELLED next to a FAILED outcome the persisted record never got.
            gc.setOutcome(priorOutcome);
            gc.setOutcomeReason(priorOutcomeReason);
            LOGGER.infof("Not failing group conversation %s — it is already terminal (%s)",
                    LogSanitizer.sanitize(gc.getId()), expected);
            return;
        }
        try {
            conversationStore.updateIfState(gc, expected);
            // Unlike the failure counter above, the unanswered meter counts the round
            // only once its FAILED outcome is stored: a result a cross-pod cancel
            // discarded is not an unanswered round.
            DiscussionOutcomes.countUnanswered(gc);
        } catch (IResourceStore.ResourceModifiedException | IGroupConversationStore.GroupConversationGoneException e) {
            LOGGER.infof("Not failing group conversation %s — another writer made it terminal or deleted it",
                    LogSanitizer.sanitize(gc.getId()));
        } catch (Exception e) {
            LOGGER.warnf("Failed to update group conversation state to FAILED: %s", e.getMessage());
        }
    }

    /**
     * Reads dynamic agent tracking data from the member's conversation snapshot and
     * propagates it to the group conversation's tracking lists. This bridges the
     * gap between per-turn tool-local tracking lists and the group-level lifecycle
     * tracking in {@link GroupConversation}.
     */
    public static void propagateDynamicAgentTracking(SimpleConversationMemorySnapshot snapshot, GroupConversation gc) {
        if (snapshot == null || snapshot.getConversationSteps() == null) {
            return;
        }
        var steps = snapshot.getConversationSteps();
        if (steps.isEmpty()) {
            return;
        }
        // Check the last step for tracking data
        var lastStep = steps.get(steps.size() - 1);
        if (lastStep == null || lastStep.getConversationStep() == null) {
            return;
        }
        // Collected first, applied after the scan: the same step carries both the
        // cumulative created list (which still names an agent torn down this turn) and
        // the teardown record, and iteration order over step data is not something
        // this should depend on.
        Set<String> created = new LinkedHashSet<>();
        Set<String> retained = new LinkedHashSet<>();
        Set<String> tornDown = new LinkedHashSet<>();
        for (var stepData : lastStep.getConversationStep()) {
            if (stepData == null || stepData.getKey() == null) {
                continue;
            }
            if (MemoryKeys.DYNAMIC_CREATED_AGENT_IDS.equals(stepData.getKey()) && stepData.getValue() instanceof Collection<?> ids) {
                for (Object id : ids) {
                    if (id instanceof String agentId) {
                        created.add(agentId);
                    }
                }
            } else if (MemoryKeys.DYNAMIC_RETAINED_AGENT_IDS.equals(stepData.getKey()) && stepData.getValue() instanceof Collection<?> ids) {
                for (Object id : ids) {
                    if (id instanceof String agentId) {
                        retained.add(agentId);
                    }
                }
            } else if (MemoryKeys.DYNAMIC_TORN_DOWN_AGENT_IDS.equals(stepData.getKey()) && stepData.getValue() instanceof Collection<?> ids) {
                for (Object id : ids) {
                    if (id instanceof String agentId) {
                        tornDown.add(agentId);
                    }
                }
            }
        }

        // Teardowns first, and as tombstones. This snapshot is one member's view and
        // can be stale: member B's turn may still name an agent member A tore down
        // between the two. Recording the teardown before the merge, and having the
        // merge consult the tombstone, makes a teardown final regardless of the order
        // snapshots arrive in — otherwise the id is re-added, keeps occupying a
        // maxCreatedAgentsPerDiscussion slot, and terminal cleanup keeps retrying a
        // deletion that already happened.
        for (String agentId : tornDown) {
            if (gc.recordTeardown(agentId)) {
                LOGGER.debugf("[DYNAMIC] Recorded teardown of agent '%s' in group conversation tracking", agentId);
            }
        }

        // One synchronized region, on the SAME monitor recordTeardown takes, covering
        // both the created and the retained merge.
        //
        // Two races, and the monitor is what closes both. CopyOnWriteArrayList makes
        // each add atomic but NOT contains()-then-add(), and these callbacks run on
        // coordinator threads, one per member turn — two observing the same id as
        // absent would both append it, after which the single remove() a teardown
        // performs leaves a duplicate behind. And the tombstone check is itself a
        // check-then-act against a teardown: a merge could read the set, find the id
        // absent, be descheduled while a teardown records it, and then complete its
        // add — putting back an agent that no longer exists. Ordering the writes
        // inside recordTeardown does not help with that one; only mutual exclusion
        // does.
        synchronized (gc.dynamicTrackingMutex()) {
            for (String agentId : created) {
                if (gc.getTornDownAgentIds().contains(agentId) || gc.getCreatedAgentIds().contains(agentId)) {
                    continue;
                }
                gc.getCreatedAgentIds().add(agentId);
                LOGGER.debugf("[DYNAMIC] Propagated created agent '%s' to group conversation", agentId);
            }
            for (String agentId : retained) {
                if (!gc.getTornDownAgentIds().contains(agentId)) {
                    gc.getRetainedAgentIds().add(agentId);
                }
            }
        }
    }
}
