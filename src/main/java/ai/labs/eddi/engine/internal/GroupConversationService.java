/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.security.GroupHumanMembers;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenAuthorPolicy;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.userevents.GroupUserEvents;
import ai.labs.eddi.engine.userevents.UserEventPublisher;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.engine.events.GroupHitlPauseCommittedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;

import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.ISharedArtifactStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.GroupConversation.TurnOutcome;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.hitl.HitlGranularity;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.groups.model.DiscussionStylePresets;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.validation.ServiceJudgeVaultGrants;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.configs.groups.model.GroupConversation.DiscussionOutcome;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.mongo.AgentGroupStore;
import ai.labs.eddi.configs.groups.model.TeamBudgetState;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import ai.labs.eddi.engine.groups.budget.TeamBudgetContext;
import ai.labs.eddi.engine.groups.budget.TeamBudgetService;
import ai.labs.eddi.engine.groups.budget.TeamSpendMeter;
import ai.labs.eddi.engine.hitl.context.GroupApprovalContextRenderer;
import ai.labs.eddi.engine.internal.groups.StanceSummaryEngine;
import ai.labs.eddi.engine.internal.groups.CreatedAgentRecruitGuard;
import ai.labs.eddi.engine.internal.groups.DebateVerdictParser;
import ai.labs.eddi.engine.internal.groups.DiscussionOutcomes;
import ai.labs.eddi.engine.internal.groups.GroupMemberPreflight;
import ai.labs.eddi.engine.internal.groups.TurnBudget;
import ai.labs.eddi.engine.internal.groups.FacilitatorEngine;
import ai.labs.eddi.engine.internal.groups.GroupApprovedResultActions;
import ai.labs.eddi.engine.internal.groups.GroupAttachmentBinder;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.engine.internal.groups.GroupContextBuilder;
import ai.labs.eddi.engine.internal.groups.GroupCostLedger;
import ai.labs.eddi.engine.internal.groups.GroupHitlCoordinator;
import ai.labs.eddi.engine.internal.groups.GroupTieBreakPauses;
import ai.labs.eddi.engine.internal.groups.HumanTieBreakEngine;
import ai.labs.eddi.engine.groups.lessons.LessonService;
import ai.labs.eddi.engine.groups.outcomes.OutcomeEventService;
import ai.labs.eddi.engine.internal.groups.RetroEngine;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.internal.groups.GroupLifecycleOps;
import ai.labs.eddi.engine.internal.groups.GroupSigningGuard;
import ai.labs.eddi.engine.internal.groups.MemberTurnExecutor;
import ai.labs.eddi.engine.internal.groups.NegotiationEngine;
import ai.labs.eddi.engine.internal.groups.PhaseExecutionEngine;
import ai.labs.eddi.engine.internal.groups.PhaseOutcome;
import ai.labs.eddi.engine.internal.groups.RunningDiscussionWrites;
import ai.labs.eddi.engine.internal.groups.ServiceConvergenceJudge;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator;
import ai.labs.eddi.engine.internal.groups.ChapterSummaryCache;
import ai.labs.eddi.engine.internal.groups.DocumentSplitSource;
import ai.labs.eddi.engine.internal.groups.StructureAvailability;
import ai.labs.eddi.engine.internal.groups.TaskAttachmentResolver;
import ai.labs.eddi.engine.internal.groups.TaskForceEngine;
import ai.labs.eddi.engine.memory.CheckBackChain;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.internal.GracefulShutdownService;
import ai.labs.eddi.engine.runtime.internal.handoff.DecisionHandoffs;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.modules.llm.impl.AgentModelPrices;
import ai.labs.eddi.modules.llm.impl.SummarizationService;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeletes;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.DiscussionControlToken;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * Phase-based orchestrator for multi-agent group conversations. Supports 7
 * preset discussion styles (ROUND_TABLE, PEER_REVIEW, DEVIL_ADVOCATE, DELPHI,
 * DEBATE, TASK_FORCE, NEGOTIATION) plus fully custom phase definitions
 * ({@code CUSTOM}).
 * <p>
 * Agents participate through their normal pipelines via
 * {@link IConversationService#say}. The orchestrator constructs phase-specific
 * input messages with appropriate context and collects responses into a
 * transcript.
 *
 * @author ginccc
 */
@ApplicationScoped
public class GroupConversationService implements IGroupConversationService, UserErasureParticipant {

    private static final Logger LOGGER = Logger.getLogger(GroupConversationService.class);

    /**
     * Default per-agent-turn timeout (seconds) when not configured via
     * {@code protocol.agentTimeoutSeconds}. 180s covers thinking models (e.g.
     * claude-sonnet-5) and synthesis phases comfortably. Was 60s, which caused
     * timeouts on synthesis with extended thinking.
     * <p>
     * Aliases {@link ProtocolConfig#DEFAULT_AGENT_TIMEOUT_SECONDS} rather than
     * restating it: the value is also needed by writers of a default protocol
     * outside this engine (the MCP {@code create_group} tool), and two independent
     * literals is how they drifted apart in the first place.
     */
    private static final int DEFAULT_AGENT_TIMEOUT_SECONDS = ProtocolConfig.DEFAULT_AGENT_TIMEOUT_SECONDS;

    /**
     * Default number of retries per member turn when not configured via
     * {@code protocol.maxRetries}. Shared by the retry loop in
     * {@code executeAgentTurn} and the batch budget a parallel phase derives from
     * it, so the two cannot drift apart.
     */
    private static final int DEFAULT_MAX_RETRIES = ProtocolConfig.DEFAULT_MAX_RETRIES;

    /**
     * Slack added on top of a member's own budget when a parallel phase arms its
     * batch deadline. A member reaches its {@code responseFuture.get(timeout)} only
     * after agent lookup, conversation start, attachment grants and prior-entry
     * verification — several store round trips — so without a grace the
     * orchestrator's deadline, armed the instant the batch is dispatched, expires
     * while the member is still legitimately inside its own budget.
     * <p>
     * The floor is absolute, but it cannot be ONLY absolute: setup cost does not
     * shrink with a short configured {@code agentTimeoutSeconds}, so a flat second
     * is a large fraction of a 2s budget and a rounding error against a 180s one.
     * The grace is therefore {@code max(floor, timeout * fraction)} — see
     * {@link #parallelBatchGraceSeconds}.
     */
    private static final int PARALLEL_BATCH_GRACE_FLOOR_SECONDS = 1;

    /**
     * Fraction of a member's per-attempt budget also allowed for setup, so the
     * grace scales instead of being swamped by a large timeout or dominating a
     * small one.
     */
    private static final double PARALLEL_BATCH_GRACE_FRACTION = 0.1;

    /**
     * Ceiling on the derived parallel-batch budget, so an absurd
     * {@code agentTimeoutSeconds} × {@code maxRetries} combination cannot overflow
     * the nanosecond deadline into the past.
     */
    private static final long MAX_PARALLEL_BATCH_BUDGET_SECONDS = TimeUnit.HOURS.toSeconds(24);

    /**
     * How long an aborting orchestrator waits for cooperatively cancelled member
     * turns to unwind before reclaiming their tasks.
     * <p>
     * This is NOT merely a safety bound, which is what an earlier version of this
     * comment claimed. Cancellation releases the turn promptly at
     * {@code responseFuture.get(...)}, but that is not a member turn's only await
     * point, and the others do not observe the token:
     * <ul>
     * <li>{@code tryResolveMemberToolPause} blocks on a {@code resumeFuture} that
     * was never registered against the cancellation token;</li>
     * <li>a {@code MemberType.GROUP} member is dispatched into a nested synchronous
     * {@code discuss(...)} with no token at all, under its own
     * {@code discussionControls} entry.</li>
     * </ul>
     * For a turn parked at either of those, this timeout is the mechanism rather
     * than the backstop: the orchestrator reclaims the task once it expires while
     * the child work carries on. Making those paths cancellation-aware is tracked
     * separately — until then this is a bound that can genuinely be hit, not an
     * unreachable guard.
     */
    public static final int MEMBER_TURN_CANCEL_DRAIN_SECONDS = 5;

    private final IAgentGroupStore groupStore;
    private final IGroupConversationStore conversationStore;
    private final IConversationService conversationService;
    private final IAgentFactory agentFactory;
    private final ITemplatingEngine templatingEngine;
    private final IJsonSerialization jsonSerialization;
    private final int maxDepth;
    private final CallerIdentityContext callerIdentityContext;

    /**
     * Decides whether a group's member turns carry the chatting user's credentials.
     * Field-injected; null in services built by hand in tests, where every group
     * releases them as before.
     */
    @Inject
    CallerTokenChainPolicy callerTokenChainPolicy;

    /**
     * Whether member turns of {@code groupId} may carry the chatting user's token
     * and connection credentials: only when an author saved the group
     * ({@link CallerTokenChainPolicy#groupReleasesCallerTokens}). Otherwise they
     * run with them withheld, and a member's {@code ${caller:token}} call fails
     * closed.
     */
    public boolean releasesCallerTokens(String groupId) {
        return callerTokenChainPolicy == null || callerTokenChainPolicy.groupReleasesCallerTokens(groupId);
    }

    /**
     * Whether a member turn of the running leg of {@code gc} may carry the chatting
     * user's credentials
     * ({@link CallerTokenChainPolicy#discussionReleasesCallerTokens}).
     * <p>
     * A leg executes the configuration it was started with
     * ({@link GroupConversation#getGoverningConfig()}), so that is what is judged,
     * together with the group's current version; without one the turn runs
     * withheld. The agents that joined at runtime (created, recruited, dynamic
     * members) read the transcript too, so they must be author-written as well.
     */
    public boolean releasesCallerTokens(GroupConversation gc) {
        if (callerTokenChainPolicy == null || gc == null) {
            return true;
        }
        if (gc.isCredentialsWithheld()) {
            return false;
        }
        return logWithheld(gc,
                callerTokenChainPolicy.discussionReleasesCallerTokens(gc.getGroupId(), gc.getGoverningConfig(), runtimeAgentIds(gc)));
    }

    /**
     * {@link #releasesCallerTokens(GroupConversation)} for a turn that runs outside
     * a leg — a follow-up. It executes no group configuration of its own, so the
     * group is judged by its current version; when the discussion object does carry
     * the configuration of a leg, that one is judged too.
     */
    public boolean releasesCallerTokensOutsideLeg(GroupConversation gc) {
        if (callerTokenChainPolicy == null || gc == null) {
            return true;
        }
        if (gc.isCredentialsWithheld()) {
            return false;
        }
        AgentGroupConfiguration governing = gc.getGoverningConfig();
        return logWithheld(gc, governing != null
                ? callerTokenChainPolicy.discussionReleasesCallerTokens(gc.getGroupId(), governing, runtimeAgentIds(gc))
                : callerTokenChainPolicy.groupReleasesCallerTokens(gc.getGroupId(), runtimeAgentIds(gc)));
    }

    /**
     * Whether a discussion started or continued now, on this thread, runs its
     * member turns withheld whatever its group is
     * ({@link CallerTokenChainPolicy#withholdsHere}).
     */
    public boolean startsWithheld() {
        return CallerTokenChainPolicy.withholdsHere(callerTokenChainPolicy);
    }

    private boolean logWithheld(GroupConversation gc, boolean releases) {
        if (!releases && withheldGroupsLogged.add(gc.getGroupId() + "/" + gc.getId())) {
            // Once per discussion: every member turn asks, and the turns that fail for it
            // (a ${caller:token} call, a CALLER_SUPPLIED connection, a tool calling EDDI
            // back) say so too, but none of them names the group (A-d3).
            if (withheldGroupsLogged.size() > 10_000) {
                withheldGroupsLogged.clear();
            }
            LOGGER.infof("Group %s, discussion %s: member turns run without the caller's token and connection credentials, so "
                    + "${caller:token} calls, CALLER_SUPPLIED connections and tools that call EDDI back fail in them. The group — in "
                    + "its current version or in the version this discussion started with — or an agent it seats in one of its "
                    + "deployed versions, was not saved by an author (%s); an author re-saves them, and a new discussion runs the "
                    + "re-saved group.",
                    LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(gc.getId()), CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY);
        }
        return releases;
    }

    /**
     * The agents that joined {@code gc} at runtime: created, recruited and dynamic
     * members.
     */
    static Set<String> runtimeAgentIds(GroupConversation gc) {
        Set<String> runtimeAgents = new LinkedHashSet<>();
        if (gc.getCreatedAgentIds() != null) {
            runtimeAgents.addAll(gc.getCreatedAgentIds());
        }
        if (gc.getRecruitedAgentIds() != null) {
            runtimeAgents.addAll(gc.getRecruitedAgentIds());
        }
        if (gc.getDynamicMembers() != null) {
            gc.getDynamicMembers().stream().filter(m -> m != null && m.memberType() == AgentGroupConfiguration.MemberType.AGENT)
                    .forEach(m -> runtimeAgents.add(m.agentId()));
        }
        return runtimeAgents;
    }

    /** Discussions whose withheld credentials were already logged; see above. */
    private final Set<String> withheldGroupsLogged = ConcurrentHashMap.newKeySet();
    private final ExecutorService executorService;
    private final AgentSigningService agentSigningService;
    private final IAgentStore agentStore;
    private final IScheduleStore scheduleStore;
    private final AuditLedgerService auditLedgerService;
    private final String defaultTenantId;
    private final GroupContextBuilder contextBuilder;
    private final GroupSigningGuard signingGuard;
    private final MemberTurnExecutor memberTurnExecutor;
    private final PhaseExecutionEngine phaseExecutionEngine;
    private final FacilitatorEngine facilitatorEngine;
    private final TaskForceEngine taskForceEngine;
    private final GroupHitlCoordinator hitlCoordinator;

    // Field-injected so the direct-construction unit tests stay unchanged; used to
    // materialize and share discussion attachments with member conversations.
    @Inject
    IAttachmentStore attachmentStore;

    // Same reason: null in the direct-construction unit tests, where the binder
    // then builds the shared capability check over attachmentStore itself.
    @Inject
    AttachmentShareService attachmentShareService;

    // Same reason: ephemeral cleanup flags a deleted agent's descriptor through it.
    @Inject
    IDocumentDescriptorStore documentDescriptorStore;

    // Same reason. Ephemeral cleanup deletes the Agent directly, not via
    // RestAgentStore, so it has to retire the deployment record itself.
    @Inject
    IDeploymentStore deploymentStore;

    /**
     * Same reason: owns the outcome of each ephemeral agent's permanent delete from
     * before it starts. {@code null} in the direct-construction unit tests, which
     * then delete unrecorded.
     */
    @Inject
    PendingSubAgentDeletes pendingSubAgentDeletes;

    /**
     * The facilitator RECRUIT move's USE check (M3), same field-injection pattern:
     * {@code null} in the direct-construction unit tests, which then recruit
     * unchecked as before.
     */
    @Inject
    ResourceAccessGuard resourceAccessGuard;

    /**
     * Graceful-shutdown gate (R1 step 10). Same reasoning and field-injection
     * pattern as {@link #attachmentStore}: {@code null} in the direct-construction
     * unit tests, which then never reject.
     */
    @Inject
    GracefulShutdownService gracefulShutdownService;

    /**
     * The live in-memory instances of currently-running discussions (Wave 0, F1).
     * Same field-injection pattern and null-safety as {@link #attachmentStore} —
     * {@code null} in the direct-construction unit tests, which then register and
     * unregister against nothing (a no-op, not an error).
     */
    @Inject
    LiveDiscussionRegistry liveDiscussionRegistry;

    /**
     * F6: the team monthly budget -- the admission gate and the spend meter. Same
     * field-injection pattern and null-safety as {@link #attachmentStore}: null in
     * direct-construction unit tests, which then run unbudgeted.
     */
    @Inject
    TeamBudgetService teamBudgetService;

    @Inject
    TeamSpendMeter teamSpendMeter;

    @Inject
    TeamBudgetContext teamBudgetContext;

    /**
     * Raises the per-user stream's team events ({@code GET /me/events}). Same
     * field-injection pattern and null-safety as {@link #liveDiscussionRegistry}:
     * {@code null} in the direct-construction unit tests, which then raise nothing.
     */
    @Inject
    UserEventPublisher userEventPublisher;

    /**
     * I8's lesson store. Same field-injection pattern and null-safety as
     * {@link #attachmentStore} — {@code null} in direct-construction unit tests,
     * where a RETRO phase runs but persists nothing (warned, never failed).
     */
    @Inject
    IUserMemoryStore userMemoryStore;

    /**
     * I17's artifact store. Same field-injection pattern and null-safety as
     * {@link #attachmentStore} — {@code null} in direct-construction unit tests,
     * where reads simply carry no artifacts and lifecycle cascades no-op.
     */
    @Inject
    ISharedArtifactStore sharedArtifactStore;

    /**
     * Renders {@code hitlConfig.approvalContext} at pause commit. Same
     * field-injection pattern and null-safety as {@link #sharedArtifactStore} —
     * unresolvable in direct-construction unit tests, where no context is rendered.
     */
    @Inject
    Instance<GroupApprovalContextRenderer> approvalContextRenderer;

    /**
     * Strict plan binding for the whole deployment (see {@code HitlPlanBinding}).
     * Field-injected with its default, like the other optional knobs here.
     */
    @ConfigProperty(name = "eddi.hitl.plan-hash.strict", defaultValue = "false")
    boolean planHashStrict = false;

    /**
     * Resolves a configured task's file parts (WP 3.1). Same field-injection
     * pattern as {@link #approvalContextRenderer}: unresolvable in
     * direct-construction unit tests, where a task that names file parts fails
     * before it runs.
     */
    @Inject
    Instance<DocumentStructureService> documentStructureService;

    /**
     * How many attachments a member turn takes; a task's file parts count against
     * it. Field-injected with its default, like {@link #planHashStrict}.
     */
    @ConfigProperty(name = "eddi.attachments.max-per-turn", defaultValue = "5")
    int attachmentsMaxPerTurn = 5;

    /**
     * The operator's document settings, for a group's {@code documentSplit} (WP
     * 3.2). Same field-injection pattern as {@link #documentStructureService}:
     * unresolvable in direct-construction tests, where the built-in defaults apply.
     */
    @Inject
    Instance<DocumentSettings> documentSettings;

    /**
     * The members' model prices, for the {@code documentSplit} pre-flight estimate
     * (WP 3.2). Unresolvable in direct-construction tests, where every member's
     * estimate is unknown.
     */
    @Inject
    Instance<AgentModelPrices> agentModelPrices;

    /** Whether every human group decision must carry the pause's plan hash. */
    public boolean planHashStrict() {
        return planHashStrict;
    }

    /**
     * {@link GroupHitlPauseCommittedEvent}, fired once a group pause is durable
     * (see {@link #firePauseCommitted}). Field-injected; {@code null} in a directly
     * constructed instance, which then fires nothing.
     */
    @Inject
    Event<GroupHitlPauseCommittedEvent> groupHitlPauseCommittedEvent;

    /**
     * Announces a group pause that is now durable to asynchronous observers — the
     * Slack pause notifier today. Called by
     * {@code GroupHitlCoordinator.commitPause} after the commit; never throws,
     * since the pause is already persisted and an observer's trouble is not the
     * discussion's.
     */
    public void firePauseCommitted(String groupConversationId, Instant pausedAt) {
        if (groupHitlPauseCommittedEvent == null || groupConversationId == null) {
            return;
        }
        try {
            String pauseId = HitlDecision.pauseIdOf(pausedAt);
            if (pauseId == null) {
                return; // no pause time: nothing an observer could match against
            }
            // org-carried: the event records the org it was fired under; its observer
            // binds it
            groupHitlPauseCommittedEvent.fireAsync(new GroupHitlPauseCommittedEvent(groupConversationId, pauseId));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not announce the committed pause of group conversation %s: %s", LogSanitizer.sanitize(groupConversationId),
                    LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * The group approval-context renderer, or {@code null} when none is available.
     */
    public GroupApprovalContextRenderer approvalContextRenderer() {
        return approvalContextRenderer != null && approvalContextRenderer.isResolvable() ? approvalContextRenderer.get() : null;
    }

    /**
     * Shared LLM summarization for I9 transcript windowing. Same field-injection
     * pattern and null-safety as {@link #attachmentStore} — {@code null} in the
     * direct-construction unit tests, where an enabled window falls back to the
     * plain truncation marker instead of summarizing.
     */
    @Inject
    SummarizationService summarizationService;

    /**
     * The vault-grant rule the SERVICE judge re-checks before resolving its
     * parameters.
     */
    @Inject
    ServiceJudgeVaultGrants serviceJudgeVaultGrants;

    /**
     * Files {@code handoffConfig.onDecision} rules once a discussion completes.
     * Null in tests that build the service by hand: no rules fire.
     */
    @Inject
    DecisionHandoffs decisionHandoffs;

    // In-node fast-fail guard for concurrent post-discussion operations
    // (follow-up, continue, close) on the same conversation: a second
    // operation on the same gcId is rejected rather than queued. The Set is
    // single-node only, but it is NOT the cluster-wide safety mechanism:
    // cross-node races are prevented by conversationStore.compareAndSetState,
    // which performs an atomic storage-layer conditional update (Mongo
    // updateOne / Postgres UPDATE filtered on the current state field). The
    // Set only avoids redundant work within a single node.
    private final Set<String> operationsInProgress = ConcurrentHashMap.newKeySet();

    // Metrics
    private final Timer timerGroupDiscussion;
    private final Counter counterGroupDiscussion;
    private final Counter counterGroupFailure;
    private final Counter counterGroupHitlPause;
    private final Counter counterGroupHitlResume;
    private final Counter counterGroupMemberPauseSkipped;
    /**
     * Post-discussion operations (follow-up / continue / close) — REST and MCP
     * surfaces.
     */
    private final Counter counterGroupFollowUp;
    private final Counter counterGroupContinue;
    private final Counter counterGroupClose;
    /**
     * I1: times a discussion's cost ceiling stopped it scheduling further turns.
     */
    private final Counter counterGroupCostCeilingHit;
    /**
     * I1: lifetime dollars attributed across all discussions this instance ran.
     * Cumulative, not a live in-flight sum — mirrors {@code ToolCostTracker}'s
     * {@code eddi.tool.costs.accrued} gauge, which is the closest existing pattern.
     */
    private final DoubleAdder groupCostDollars = new DoubleAdder();

    @Inject
    public GroupConversationService(IAgentGroupStore groupStore, IGroupConversationStore conversationStore, IConversationService conversationService,
            IAgentFactory agentFactory, ITemplatingEngine templatingEngine, IJsonSerialization jsonSerialization, MeterRegistry meterRegistry,
            AgentSigningService agentSigningService, IAgentStore agentStore, IScheduleStore scheduleStore,
            AuditLedgerService auditLedgerService, CallerIdentityContext callerIdentityContext,
            @ConfigProperty(name = "eddi.tenant.default-id", defaultValue = "default") String defaultTenantId,
            @ConfigProperty(name = "eddi.groups.max-depth", defaultValue = "3") int maxDepth) {
        this.groupStore = groupStore;
        this.callerIdentityContext = callerIdentityContext;
        this.conversationStore = conversationStore;
        this.conversationService = conversationService;
        this.agentFactory = agentFactory;
        this.templatingEngine = templatingEngine;
        this.jsonSerialization = jsonSerialization;
        this.maxDepth = maxDepth;
        this.agentSigningService = agentSigningService;
        this.agentStore = agentStore;
        this.scheduleStore = scheduleStore;
        this.auditLedgerService = auditLedgerService;
        this.defaultTenantId = defaultTenantId;
        this.signingGuard = new GroupSigningGuard(agentStore, agentSigningService, defaultTenantId, groupStore);
        this.contextBuilder = new GroupContextBuilder(templatingEngine);
        this.contextBuilder.setSigningGuard(signingGuard);
        // Virtual threads — lightweight, no pool sizing, ideal for parallel agent calls
        this.executorService = Executors.newVirtualThreadPerTaskExecutor();

        this.timerGroupDiscussion = meterRegistry.timer("eddi_group_discussion_duration");
        this.counterGroupDiscussion = meterRegistry.counter("eddi_group_discussion_count");
        // Counts failed ROUNDS: a failed continuation of an answered discussion counts
        // although the discussion itself stays COMPLETED (see docs/metrics.md).
        this.counterGroupFailure = meterRegistry.counter("eddi_group_discussion_failure_count");
        this.counterGroupHitlPause = meterRegistry.counter("eddi_hitl_pause_count", "surface", "group");
        this.counterGroupHitlResume = meterRegistry.counter("eddi_hitl_resume_count", "surface", "group");
        this.counterGroupMemberPauseSkipped = meterRegistry.counter("eddi_group_member_pause_skipped_count");
        this.counterGroupFollowUp = meterRegistry.counter("eddi_group_followup_count");
        this.counterGroupContinue = meterRegistry.counter("eddi_group_continue_count");
        this.counterGroupClose = meterRegistry.counter("eddi_group_close_count");
        this.counterGroupCostCeilingHit = meterRegistry.counter("eddi_group_cost_ceiling_hit_total");
        meterRegistry.gauge("eddi_group_cost_dollars", groupCostDollars, DoubleAdder::sum);
        // Constructed last: needs counterGroupMemberPauseSkipped (just above) and
        // passes `this` for MemberTurnExecutor's nested-GROUP-member discuss()/
        // cancelDiscussion() calls. Safe here because MemberTurnExecutor's own
        // constructor only stores the reference — it never invokes a method on it
        // before this constructor (and therefore full field initialization)
        // completes.
        this.memberTurnExecutor = new MemberTurnExecutor(conversationService, agentFactory, signingGuard, contextBuilder, this,
                counterGroupMemberPauseSkipped, DEFAULT_AGENT_TIMEOUT_SECONDS, DEFAULT_MAX_RETRIES);
        this.phaseExecutionEngine = new PhaseExecutionEngine(memberTurnExecutor, contextBuilder, executorService, callerIdentityContext);
        this.phaseExecutionEngine.setSigningGuard(signingGuard);
        this.phaseExecutionEngine.setDiscussionControls(discussionControls);
        this.phaseExecutionEngine
                .setServiceJudge(new ServiceConvergenceJudge(() -> summarizationService, meterRegistry, () -> serviceJudgeVaultGrants));
        // I12: the deployment store is field-injected (RECRUIT's deployed-and-ready
        // check), so the engine takes a supplier that reads it lazily.
        this.facilitatorEngine = new FacilitatorEngine(memberTurnExecutor, () -> deploymentStore, auditLedgerService, meterRegistry,
                this::discussionOwnerMayUse, agentId -> CreatedAgentRecruitGuard.isDynamicAgent(agentStore, agentId));
        this.facilitatorEngine.setSigningGuard(signingGuard);
        this.taskForceEngine = new TaskForceEngine(memberTurnExecutor, templatingEngine, jsonSerialization, executorService, callerIdentityContext,
                discussionControls, DEFAULT_AGENT_TIMEOUT_SECONDS, MEMBER_TURN_CANCEL_DRAIN_SECONDS);
        this.taskForceEngine.setSigningGuard(signingGuard);
        // Lazily: both are field-injected, after this constructor.
        this.taskForceEngine.setTaskAttachmentResolver(new TaskAttachmentResolver(
                () -> documentStructureService != null && documentStructureService.isResolvable() ? documentStructureService.get() : null,
                () -> attachmentsMaxPerTurn));
        // WP 3.2: the documentSplit task source. Every dependency is read lazily —
        // all of them are field-injected, after this constructor.
        this.taskForceEngine.setDocumentSplitSource(new DocumentSplitSource(
                () -> documentStructureService != null && documentStructureService.isResolvable() ? documentStructureService.get() : null,
                () -> documentSettings != null && documentSettings.isResolvable() ? documentSettings.get() : null,
                StructureAvailability.inline(
                        () -> documentStructureService != null && documentStructureService.isResolvable() ? documentStructureService.get() : null),
                (storageRef, conversationId) -> attachmentStore != null ? attachmentStore.ownerOf(storageRef, conversationId) : null,
                DiscussionPeople.lookup(groupStore), this::memberModelPrice, templatingEngine));
        // WP 3.3: the SUMMARY cache of chapter results, on the document's root.
        this.taskForceEngine.setSummaryCache(new ChapterSummaryCache(() -> attachmentStore, this::memberProducer));
        // Constructed last, same reasoning as memberTurnExecutor above: needs `this`
        // for the executeDiscussion/resolvePhases/cleanupEphemeralAgents callbacks
        // resumeDiscussion and cleanupAfterTerminalState make back into the facade.
        this.hitlCoordinator = new GroupHitlCoordinator(groupStore, conversationStore, scheduleStore, auditLedgerService,
                signingGuard, discussionControls, executorService, callerIdentityContext, this,
                counterGroupHitlPause, counterGroupHitlResume, counterGroupFailure);
        this.hitlCoordinator.setMeterRegistry(meterRegistry);
        this.hitlCoordinator.setTieBreakPauses(new GroupTieBreakPauses(groupStore, conversationStore, auditLedgerService, discussionControls,
                executorService, callerIdentityContext, this, hitlCoordinator, phaseExecutionEngine, meterRegistry, counterGroupHitlPause,
                counterGroupHitlResume));
    }

    /**
     * The prices of a member's model, for the {@code documentSplit} estimate: the
     * first LLM task of the member agent's latest ready version. Empty when that
     * cannot be known.
     */
    private Optional<DocumentSplitEstimator.MemberPrice> memberModelPrice(String memberId) {
        if (agentModelPrices == null || !agentModelPrices.isResolvable() || agentFactory == null) {
            return Optional.empty();
        }
        try {
            var agent = agentFactory.getLatestReadyAgent(Environment.production, memberId);
            if (agent == null) {
                return Optional.empty();
            }
            return agentModelPrices.get().of(memberId, agent.getAgentVersion())
                    .map(prices -> new DocumentSplitEstimator.MemberPrice(prices.override(), prices.pricingModel()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * What produces a member's chapter results, for the {@code SUMMARY} cache key:
     * the member agent's latest ready version and the {@code <type>/<model>} of its
     * first LLM task. Empty when either cannot be known — the chapter is then
     * neither looked up nor cached.
     */
    Optional<ChapterSummaryCache.Producer> memberProducer(String memberId) {
        if (agentModelPrices == null || !agentModelPrices.isResolvable() || agentFactory == null) {
            return Optional.empty();
        }
        try {
            var agent = agentFactory.getLatestReadyAgent(Environment.production, memberId);
            if (agent == null || agent.getAgentVersion() == null) {
                return Optional.empty();
            }
            int version = agent.getAgentVersion();
            return agentModelPrices.get().of(memberId, version)
                    .map(AgentModelPrices.Prices::pricingModel)
                    .filter(model -> !model.isBlank())
                    .map(model -> new ChapterSummaryCache.Producer(version, model));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    @PreDestroy
    void shutdown() {
        executorService.shutdown();
        try {
            if (!executorService.awaitTermination(10, TimeUnit.SECONDS)) {
                executorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Rejects new group work once {@link GracefulShutdownService} has observed a
     * {@code ShutdownEvent} (R1 step 10) — mirrors
     * {@code ConversationService#rejectIfShuttingDown}. Applied on every entry
     * point that starts, continues or resumes a discussion: {@code discuss},
     * {@code startAndDiscussAsync}, {@code resumeDiscussion},
     * {@code continueDiscussion} and {@code followUpWithMember}.
     * <p>
     * The last two matter more than they look. Both mutate persisted state
     * <em>before</em> doing any agent work — {@code continueDiscussion} CASes
     * {@code COMPLETED → IN_PROGRESS}, bumps the round and re-runs every phase from
     * index 0. Ungated during a drain, each member turn would then be refused by
     * {@code ConversationService.say}'s own gate and recorded as a {@code SKIPPED}
     * transcript entry under the default {@code onAgentFailure=SKIP}, so a healthy
     * COMPLETED conversation would come back COMPLETED but with a round of skipped
     * entries and a stale synthesized answer. A clean 503 is strictly better than
     * silently degrading a finished conversation.
     * <p>
     * A {@code null} gate means the bean was constructed outside CDI (only the
     * direct-construction unit tests do that) and never rejects.
     */
    private void rejectIfShuttingDown() {
        if (gracefulShutdownService != null && gracefulShutdownService.isShuttingDown()) {
            throw new RejectedExecutionException(
                    "This node is shutting down and no longer accepts new group discussion work — retry against another node");
        }
    }

    /**
     * {@code eddi.groups.max-depth}: the deepest a discussion may run. Read by
     * {@code delegate_to_group}, which is offered only while one more level fits.
     */
    public int maxDepth() {
        return maxDepth;
    }

    @Override
    public GroupConversation discuss(String groupId, String question, String userId, int depth)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return discuss(groupId, question, userId, depth, null);
    }

    @Override
    public GroupConversation discuss(String groupId, String question, String userId, int depth, GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return discuss(groupId, question, userId, depth, listener, null);
    }

    @Override
    public GroupConversation discuss(String groupId, String question, String userId, int depth,
                                     GroupDiscussionEventListener listener, List<Attachment> attachments)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return discuss(groupId, question, userId, depth, listener, attachments, null);
    }

    /**
     * Internal overload carrying a parent discussion's remaining cost budget into a
     * nested {@code MemberType.GROUP} member's own run (I1). Not on
     * {@link IGroupConversationService} deliberately: every external caller starts
     * at {@code depth=0} with no parent to inherit from, and the only caller that
     * has a parent — {@code MemberTurnExecutor}, which holds the concrete class —
     * is internal. Same precedent as {@code grantAndInjectAttachments} and
     * {@code resolveAgentTimeoutSeconds}.
     *
     * @param inheritedCostCeiling
     *            the parent's remaining budget, or {@code null} when the parent has
     *            no ceiling. The child runs under {@code min(own, inherited)} — see
     *            {@link #effectiveCostCeiling}.
     */
    public GroupConversation discuss(String groupId, String question, String userId, int depth,
                                     GroupDiscussionEventListener listener, List<Attachment> attachments, Double inheritedCostCeiling)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return discuss(groupId, question, userId, depth, listener, attachments, inheritedCostCeiling, null);
    }

    /**
     * The nested-group overload: {@code attachmentSourceConversationId} is the
     * parent discussion the {@code storageRef}-only {@code attachments} were taken
     * from. A reference is shared with this discussion's members only when that
     * conversation can read it — see
     * {@link GroupAttachmentBinder#materializeAttachments(GroupConversation, List, String)}.
     * Every other caller passes {@code null}, which refuses bare references.
     */
    public GroupConversation discuss(String groupId, String question, String userId, int depth,
                                     GroupDiscussionEventListener listener, List<Attachment> attachments, Double inheritedCostCeiling,
                                     String attachmentSourceConversationId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return discussNested(groupId, question, userId, depth, listener, attachments, inheritedCostCeiling, attachmentSourceConversationId,
                null, null);
    }

    /**
     * A nested discussion run as a GROUP member's turn (K8): as
     * {@link #discuss(String, String, String, int, GroupDiscussionEventListener, List, Double, String)},
     * and the child also hears the parent's cancel ({@code parentToken}) and runs
     * under the turns the parent has left ({@code inheritedMaxTurns}). Both may be
     * {@code null}.
     */
    public GroupConversation discussNested(String groupId, String question, String userId, int depth,
                                           GroupDiscussionEventListener listener, List<Attachment> attachments, Double inheritedCostCeiling,
                                           String attachmentSourceConversationId, DiscussionControlToken parentToken, Integer inheritedMaxTurns)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return runDiscussion(groupId, question, userId, depth, false, listener, attachments, inheritedCostCeiling,
                attachmentSourceConversationId, parentToken, inheritedMaxTurns, null, null);
    }

    /**
     * As
     * {@link #discussNested(String, String, String, int, GroupDiscussionEventListener, List, Double, String, DiscussionControlToken, Integer)},
     * for a sub-group of a discussion whose files arrived by
     * {@code delegate_to_group}: its members inherit the same file-share hop state.
     */
    public GroupConversation discussNested(String groupId, String question, String userId, int depth,
                                           GroupDiscussionEventListener listener, List<Attachment> attachments, Double inheritedCostCeiling,
                                           String attachmentSourceConversationId, DiscussionControlToken parentToken, Integer inheritedMaxTurns,
                                           Integer shareDepth, Integer shareDepthMax)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return runDiscussion(groupId, question, userId, depth, false, listener, attachments, inheritedCostCeiling,
                attachmentSourceConversationId, parentToken, inheritedMaxTurns, shareDepth, shareDepthMax);
    }

    /**
     * A discussion a {@code delegate_to_group} call starts: one level deeper than
     * its caller, but with no parent discussion paying for it, so the target team's
     * budget admits it (a refusal is a {@code TeamBudgetRefusedException}), caps it
     * and is charged for it, as for a root discussion. Its own GROUP members still
     * run inside it, uncharged separately.
     */
    public GroupConversation discussDelegated(String groupId, String question, String userId, int depth,
                                              GroupDiscussionEventListener listener, List<Attachment> attachments,
                                              String attachmentSourceConversationId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return discussDelegated(groupId, question, userId, depth, listener, attachments, attachmentSourceConversationId, -1, -1);
    }

    /**
     * As above, carrying the file-share hop state of the handed-on files: every
     * member turn is given {@code shareDepth} (the hops the files have travelled)
     * and {@code shareDepthMax} (the ceiling they arrived with), so a member's own
     * share policy starts from them and the sender's {@code maxDepth} holds across
     * the group hop. Negative: no files were handed on.
     */
    public GroupConversation discussDelegated(String groupId, String question, String userId, int depth,
                                              GroupDiscussionEventListener listener, List<Attachment> attachments,
                                              String attachmentSourceConversationId, int shareDepth, int shareDepthMax)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return runDiscussion(groupId, question, userId, depth, true, listener, attachments, null, attachmentSourceConversationId, null, null,
                shareDepth >= 0 ? shareDepth : null, shareDepthMax >= 0 ? shareDepthMax : null);
    }

    private GroupConversation runDiscussion(String groupId, String question, String userId, int depth, boolean delegated,
                                            GroupDiscussionEventListener listener, List<Attachment> attachments,
                                            Double inheritedCostCeiling, String attachmentSourceConversationId,
                                            DiscussionControlToken parentToken, Integer inheritedMaxTurns, Integer shareDepth,
                                            Integer shareDepthMax)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        if (depth > maxDepth) {
            throw new GroupDepthExceededException("Maximum group discussion depth (%d) exceeded".formatted(maxDepth));
        }
        if (groupId == null) {
            throw new IllegalArgumentException("groupId must not be null");
        }
        rejectIfShuttingDown();

        // Load group config — null-safe: getCurrentResourceId may return null on
        // PostgreSQL
        // A store may also throw for a missing group (the historized store does):
        // translated here, before the child runs, so the parent refunds its claim.
        IResourceStore.IResourceId currentGroupId;
        try {
            currentGroupId = groupStore.getCurrentResourceId(groupId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NestedGroupNotFoundException("Group not found.");
        }
        if (currentGroupId == null) {
            throw new NestedGroupNotFoundException("Group not found.");
        }
        AgentGroupConfiguration config;
        try {
            config = groupStore.read(groupId, currentGroupId.getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NestedGroupNotFoundException("Group configuration not found.");
        }
        if (config == null) {
            throw new NestedGroupNotFoundException("Group configuration not found.");
        }

        // Resolve phases
        List<DiscussionPhase> phases = resolvePhases(config);
        if (phases.isEmpty()) {
            throw new GroupDiscussionException("No discussion phases are defined for this group.");
        }
        // GR4: a group no member of which can take a turn is refused before anything
        // runs.
        GroupMemberPreflight.requireMembers(config);

        GroupConversation gc = createGroupConversation(groupId, question, userId, depth, delegated);
        materializeAttachments(gc, attachments, attachmentSourceConversationId);
        requireSubmittedFilesStored(config, gc, attachments);
        requireEveryPartDelivered(gc, attachments);
        gc.setInheritedCostCeiling(inheritedCostCeiling);
        gc.setInheritedMaxTurns(inheritedMaxTurns);
        gc.setInheritedShareDepth(shareDepth);
        gc.setInheritedShareDepthMax(shareDepthMax);
        Runnable unlinkParent = () -> {
        };
        DiscussionControlToken installedToken = null;
        if (parentToken != null) {
            // Registered before the leg starts (executeDiscussion keeps an existing
            // token), so a parent cancel that lands now already reaches the child.
            var childToken = new DiscussionControlToken();
            discussionControls.put(gc.getId(), childToken);
            installedToken = childToken;
            unlinkParent = parentToken.onCancel(childToken::setSignal);
        }
        try {
            // Artifacts live in their own collection and are attached at read time; the
            // discuss response is a read of the finished discussion too, and without this
            // it reported "artifacts": [] for a discussion that had created some.
            return withArtifacts(executeDiscussion(gc, config, phases, question, listener, 0));
        } finally {
            unlinkParent.run();
            if (installedToken != null) {
                // A setup failure before executeDiscussion's own cleanup scope would leave
                // the token behind for a child that has no running leg. By identity, so a
                // replacement token is never removed.
                discussionControls.remove(gc.getId(), installedToken);
            }
        }
    }

    /**
     * The nested group (or its configuration) could not be found — thrown by
     * {@link #discussNested} before any child conversation exists, so the parent
     * can tell it from a lookup failure raised after the child ran and refund the
     * turns it claimed for it.
     */
    public static final class NestedGroupNotFoundException extends IResourceStore.ResourceNotFoundException {
        public NestedGroupNotFoundException(String message) {
            super(message);
        }
    }

    private GroupConversation withArtifacts(GroupConversation gc) {
        populateArtifacts(gc);
        return gc;
    }

    /**
     * The ceiling a discussion actually runs under (I1): the tighter of its own
     * configured {@code maxCostPerDiscussion} and whatever budget a parent
     * discussion had left when it dispatched this one. Either side may be
     * {@code null} (unlimited); {@code null} only wins when BOTH are null.
     */
    public static Double effectiveCostCeiling(Double own, Double inherited) {
        if (own == null) {
            return inherited;
        }
        if (inherited == null) {
            return own;
        }
        return Math.min(own, inherited);
    }

    @Override
    public GroupConversation startAndDiscussAsync(String groupId, String question, String userId, GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return startAndDiscussAsync(groupId, question, userId, listener, null);
    }

    @Override
    public GroupConversation startAndDiscussAsync(String groupId, String question, String userId,
                                                  GroupDiscussionEventListener listener, List<Attachment> attachments)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        if (groupId == null) {
            throw new IllegalArgumentException("groupId must not be null");
        }
        rejectIfShuttingDown();

        // Validate early — so errors are returned synchronously
        IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(groupId);
        if (currentGroupId == null) {
            throw new IResourceStore.ResourceNotFoundException("Group not found.");
        }
        AgentGroupConfiguration config = groupStore.read(groupId, currentGroupId.getVersion());
        if (config == null) {
            throw new IResourceStore.ResourceNotFoundException("Group configuration not found.");
        }

        List<DiscussionPhase> phases = resolvePhases(config);
        if (phases.isEmpty()) {
            throw new GroupDiscussionException("No discussion phases are defined for this group.");
        }
        // GR4: a group no member of which can take a turn is refused before anything
        // runs.
        GroupMemberPreflight.requireMembers(config);

        // Create the conversation synchronously so we can return its ID
        GroupConversation gc = createGroupConversation(groupId, question, userId, 0, false);
        materializeAttachments(gc, attachments, null);
        requireSubmittedFilesStored(config, gc, attachments);

        // Register the control token BEFORE submitting: the caller already has the
        // conversation ID, so a cancel can arrive before the executor thread runs —
        // it must find a signalable token instead of racing the DB state.
        discussionControls.put(gc.getId(), new DiscussionControlToken());

        // Run the discussion in a virtual thread — reuse the same gc (no duplicate
        // creation)
        // Captured on the REST thread: everything below runs on virtual threads with
        // no request context, so a member agent's ${caller:token} apicall would
        // otherwise fail closed for the whole discussion. Nobody when the request
        // says the turns it starts run without a caller.
        final var discussionCaller = callerIdentityContext.callerForStartedTurn();
        try {
            executorService.submit(callerIdentityContext.withIdentity(discussionCaller, () -> {
                try {
                    executeDiscussion(gc, config, phases, question, listener, 0);
                } catch (Exception e) {
                    LOGGER.errorf("Async group discussion failed for %s: %s", groupId, e.getMessage());
                    if (listener != null) {
                        // Curated: the raw exception text (LLM/DB/driver detail, and possibly the
                        // caller's own input) must never be pushed to an SSE client. Logged above.
                        listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(
                                "The group discussion could not be started."));
                    }
                }
            }));
        } catch (RuntimeException e) {
            // Executor saturated/shut down — no thread will ever run this
            // discussion. Fail it instead of leaving an IN_PROGRESS zombie.
            discussionControls.remove(gc.getId());
            failConversation(gc);
            throw new GroupDiscussionException("Failed to start group discussion: " + e.getMessage(), e);
        }

        return gc;
    }

    /**
     * A cadence discussion that exists but has not started (I13). The caller claims
     * the team's workspace for {@link #conversation()}'s id, then either
     * {@link #launch() launches} it or {@link #abandon() abandons} it.
     * <p>
     * Split in two because the claim needs the discussion's id, and the run must
     * not begin before the claim is won. The previous single call created AND
     * submitted the discussion, so on a lost claim the cancel that followed raced a
     * leg that could already be inside phase 0 — a graceful cancel lets the current
     * phase finish, so a run nobody had claimed spent money and worked the backlog
     * tasks another run now owned.
     */
    public interface CadenceDiscussion {

        /** The created conversation, persisted {@code IN_PROGRESS}. */
        GroupConversation conversation();

        /**
         * Starts the discussion on the executor. Call once, after winning the claim.
         */
        void launch() throws GroupDiscussionException;

        /**
         * Retires a discussion that never ran: CAS {@code IN_PROGRESS → CANCELLED}.
         * Never throws — a failure is logged and leaves a zombie crash recovery cleans
         * up, which is still better than a run nobody claimed.
         */
        void abandon();
    }

    /**
     * Prepares a cadence-driven discussion (I13): {@code startAndDiscussAsync} with
     * two overrides a scheduled backlog run needs — the pulled backlog tasks
     * replace the config's pre-configured task list (a runtime copy; the stored
     * config is never written), and the cadence's dollar ceiling rides the
     * inherited-ceiling slot so {@code effectiveCostCeiling} takes the tighter of
     * it and the group's own {@code maxCostPerDiscussion}. Nothing runs until
     * {@link CadenceDiscussion#launch()}.
     * <p>
     * The config instance mutated here is this call's own fresh read from the store
     * — deserialized per read, shared with nothing.
     */
    public CadenceDiscussion prepareCadenceDiscussion(String groupId, String question, String userId,
                                                      List<AgentGroupConfiguration.TaskDefinition> injectedTasks,
                                                      Double maxCostPerRun, GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        if (groupId == null) {
            throw new IllegalArgumentException("groupId must not be null");
        }
        rejectIfShuttingDown();

        IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(groupId);
        if (currentGroupId == null) {
            throw new IResourceStore.ResourceNotFoundException("Group not found.");
        }
        AgentGroupConfiguration config = groupStore.read(groupId, currentGroupId.getVersion());
        if (config == null) {
            throw new IResourceStore.ResourceNotFoundException("Group configuration not found.");
        }
        if (injectedTasks != null && !injectedTasks.isEmpty()) {
            config.setTasks(List.copyOf(injectedTasks));
        }

        List<DiscussionPhase> phases = resolvePhases(config);
        if (phases.isEmpty()) {
            throw new GroupDiscussionException("No discussion phases are defined for this group.");
        }
        // GR4: a group no member of which can take a turn is refused before anything
        // runs.
        GroupMemberPreflight.requireMembers(config);

        GroupConversation gc = createGroupConversation(groupId, question, userId, 0, false);
        gc.setInheritedCostCeiling(maxCostPerRun);
        gc.setRequiresGroupLease(true);
        discussionControls.put(gc.getId(), new DiscussionControlToken());
        final var discussionCaller = callerIdentityContext.callerForStartedTurn();
        return new CadenceDiscussion() {
            @Override
            public GroupConversation conversation() {
                return gc;
            }

            @Override
            public void launch() throws GroupDiscussionException {
                // The control was registered at prepare time, so a cancel landing
                // between the claim and this submit finds a signalable token and the
                // leg stops at its first phase check.
                try {
                    executorService.submit(callerIdentityContext.withIdentity(discussionCaller, () -> {
                        try {
                            executeDiscussion(gc, config, phases, question, listener, 0);
                        } catch (Exception e) {
                            LOGGER.errorf("Cadence group discussion failed for %s: %s", LogSanitizer.sanitize(groupId), e.getMessage());
                        }
                    }));
                } catch (RuntimeException e) {
                    discussionControls.remove(gc.getId());
                    failConversation(gc);
                    throw new GroupDiscussionException("Failed to start cadence discussion: " + e.getMessage(), e);
                }
            }

            @Override
            public void abandon() {
                discussionControls.remove(gc.getId());
                try {
                    if (conversationStore.compareAndSetState(gc.getId(), GroupConversationState.IN_PROGRESS,
                            GroupConversationState.CANCELLED)) {
                        gc.setState(GroupConversationState.CANCELLED);
                    }
                } catch (Exception e) {
                    LOGGER.warnf("Could not retire unlaunched cadence discussion %s: %s", LogSanitizer.sanitize(gc.getId()),
                            LogSanitizer.sanitize(e.getMessage()));
                }
            }
        };
    }

    /**
     * A task's file parts handed to a nested group are selected on purpose: the
     * child must not run on fewer of them than were named. The binder drops a
     * reference its source conversation cannot read, so the parts that survived are
     * counted against those handed down; a part short fails the just-created child
     * before it runs, as a quota refusal does.
     */
    void requireEveryPartDelivered(GroupConversation gc, List<Attachment> handed) throws GroupDiscussionException {
        long selected = countParts(handed);
        if (selected > countParts(gc.getAttachments())) {
            failConversation(gc);
            throw new GroupDiscussionException("A selected file part could not be delivered to the nested group");
        }
    }

    /**
     * A task names a file by its position among the discussion's attachments. The
     * binder drops an attachment it cannot store, which would shift every later
     * file one position earlier and run the task against another file with no
     * error. When any task selects files, a discussion that did not keep every
     * submitted attachment is therefore failed before it runs.
     */
    void requireSubmittedFilesStored(AgentGroupConfiguration config, GroupConversation gc, List<Attachment> submitted)
            throws GroupDiscussionException {
        if (submitted == null || config == null || config.getTasks() == null
                || config.getTasks().stream().noneMatch(t -> t != null && !t.attachments().isEmpty())) {
            return;
        }
        long sent = submitted.stream().filter(a -> a != null).count();
        long kept = gc.getAttachments() == null ? 0 : gc.getAttachments().size();
        if (kept < sent) {
            failConversation(gc);
            throw new GroupDiscussionException(
                    "A submitted attachment could not be stored, so the file positions the group's tasks name would shift");
        }
    }

    private static long countParts(List<Attachment> attachments) {
        if (attachments == null) {
            return 0;
        }
        return attachments.stream().filter(a -> a != null && a.getMetadata() != null && (a.getMetadata().containsKey(AttachmentSelector.META_PAGES)
                || a.getMetadata().containsKey(AttachmentSelector.META_UNIT) || a.getMetadata().containsKey(AttachmentSelector.META_SPLIT))).count();
    }

    /**
     * Materialize discussion attachments and bind them to the group conversation.
     * Delegates to {@link GroupAttachmentBinder}; see its Javadoc for behavior.
     * Constructed per call (not cached) since {@link #attachmentStore} is a
     * field-injected, test-mutable dependency (see field comment).
     */
    void materializeAttachments(GroupConversation gc, List<Attachment> incoming) throws GroupAttachmentRejectedException {
        materializeAttachments(gc, incoming, null);
    }

    /**
     * As {@link #materializeAttachments(GroupConversation, List)}, with the
     * conversation server code took any {@code storageRef}s from. A quota refusal
     * fails the just-created discussion — it has not run and never will — and is
     * rethrown as {@link GroupAttachmentRejectedException} for the caller to answer
     * 400; the binder has already removed what the request stored.
     */
    void materializeAttachments(GroupConversation gc, List<Attachment> incoming, String trustedSourceConversationId)
            throws GroupAttachmentRejectedException {
        try {
            attachmentBinder().materializeAttachments(gc, incoming, trustedSourceConversationId);
        } catch (IAttachmentStore.AttachmentQuotaExceededException e) {
            failConversation(gc);
            throw new GroupAttachmentRejectedException(e.getScope(), "Attachment refused: " + e.getMessage(), e);
        }
    }

    /**
     * Re-hydrate a group conversation's shared attachments from the durable blob
     * store. Delegates to {@link GroupAttachmentBinder}; see its Javadoc for
     * behavior.
     */
    void rehydrateAttachmentsFromStore(GroupConversation gc) {
        attachmentBinder().rehydrateAttachmentsFromStore(gc);
    }

    /**
     * Grant a member conversation access to the group's stored attachments and
     * inject them as {@code attachment_*} context. Delegates to
     * {@link GroupAttachmentBinder}; see its Javadoc for behavior.
     * <p>
     * Public: called from
     * {@link ai.labs.eddi.engine.internal.groups.MemberTurnExecutor} (Wave R, R1
     * step 4), which needs the facade's per-call construction of the binder (see
     * this class's {@code attachmentStore} field comment) rather than duplicating
     * that field-injection dance itself.
     */
    public void grantAndInjectAttachments(GroupConversation gc, String memberConvId, Map<String, Context> context) {
        attachmentBinder().grantAndInjectAttachments(gc, memberConvId, context);
    }

    /**
     * Grant and inject only a task's file parts (WP 3.1). Delegates to
     * {@link GroupAttachmentBinder#grantAndInjectAttachments(GroupConversation, String, Map, List)};
     * public for the same reason as the overload above.
     */
    public int grantAndInjectAttachments(GroupConversation gc, String memberConvId, Map<String, Context> context,
                                         List<AttachmentSelector> only) {
        if (only != null && attachmentsMaxPerTurn > 0 && only.size() > attachmentsMaxPerTurn) {
            // Resolved when the task was created, under the cap of that day: the limit
            // may have been lowered since, and a turn never takes more than it allows.
            LOGGER.warnf("A task's %d file parts exceed eddi.attachments.max-per-turn (%d); none was delivered", only.size(),
                    attachmentsMaxPerTurn);
            return only.size();
        }
        return attachmentBinder().grantAndInjectAttachments(gc, memberConvId, context, only);
    }

    /**
     * Gives a member the files other members shared with the discussion since its
     * last turn (WP 3.4), at most {@code eddi.attachments.max-per-turn} at a time.
     * Delegates to {@link GroupAttachmentBinder#deliverMemberShares}; public for
     * the same reason as
     * {@link #grantAndInjectAttachments(GroupConversation, String, Map)}.
     *
     * @return how many files were injected
     */
    public int deliverMemberShares(GroupConversation gc, String memberConvId, Map<String, Context> context) {
        return attachmentBinder().deliverMemberShares(gc, memberConvId, context, attachmentsMaxPerTurn);
    }

    /**
     * As {@link #deliverMemberShares(GroupConversation, String, Map)}, but the
     * files are added to {@code deliveredOut} instead of being marked delivered:
     * the caller marks them once the member's conversation accepted the turn.
     */
    public int deliverMemberShares(GroupConversation gc, String memberConvId, Map<String, Context> context,
                                   List<AttachmentSelector> deliveredOut) {
        return attachmentBinder().deliverMemberShares(gc, memberConvId, context, attachmentsMaxPerTurn, deliveredOut);
    }

    /**
     * {@code eddi.attachments.max-per-turn}: how many files one turn takes in
     * (non-positive: no cap).
     */
    public int attachmentsMaxPerTurn() {
        return attachmentsMaxPerTurn;
    }

    private GroupAttachmentBinder attachmentBinder() {
        return attachmentShareService != null
                ? new GroupAttachmentBinder(attachmentStore, defaultTenantId, attachmentShareService)
                : new GroupAttachmentBinder(attachmentStore, defaultTenantId);
    }

    /**
     * Core discussion execution loop. Shared by both synchronous {@link #discuss}
     * and asynchronous {@link #startAndDiscussAsync} to avoid duplicate
     * conversation creation. Also fixes C2: emits phase_start before
     * synthesis_start for correct semantic ordering.
     */
    // Public: called back from GroupHitlCoordinator.resumeDiscussion (Wave R, R1
    // step 7) to re-enter the phase loop after a successful resume.
    public GroupConversation executeDiscussion(GroupConversation gc, AgentGroupConfiguration config, List<DiscussionPhase> phases, String question,
                                               GroupDiscussionEventListener listener, int startPhaseIndex)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException {

        long startTime = System.nanoTime();
        // I1: baseline for this leg's gauge contribution — see the finally block.
        final double costAtLegStart = gc.getTotalCost();
        // MINOR-1: Only count/fire GROUP_START on fresh discussion, not resume
        if (startPhaseIndex == 0) {
            counterGroupDiscussion.increment();
        }

        // F6: charge what the previous leg left uncharged and set this leg's team
        // ceiling.
        if (teamSpendMeter != null) {
            teamSpendMeter.beginLeg(gc, config);
        }
        ProtocolConfig resolvedProtocol = resolveProtocol(config);
        // I1: a nested discussion runs under the tighter of its own ceiling and the
        // budget its parent had left. Applied here (once, at the top of the leg)
        // rather than at each check site, so every executor sees one already-resolved
        // ceiling and none of them has to know about nesting.
        Double effectiveCeiling = effectiveCostCeiling(resolvedProtocol.maxCostPerDiscussion(), gc.getInheritedCostCeiling());
        ProtocolConfig protocol = Objects.equals(effectiveCeiling, resolvedProtocol.maxCostPerDiscussion())
                ? resolvedProtocol
                : new ProtocolConfig(resolvedProtocol.agentTimeoutSeconds(), resolvedProtocol.onAgentFailure(), resolvedProtocol.maxRetries(),
                        resolvedProtocol.onMemberUnavailable(), resolvedProtocol.maxTurns(), effectiveCeiling,
                        resolvedProtocol.onCostExceeded());
        // K8: a nested discussion runs under the turns its parent had left.
        int maxTurns = TurnBudget.legCap(protocol.maxTurns(), gc.getInheritedMaxTurns());

        // I12: the loop iterates a runtime COPY of the phase list. A facilitator
        // move may diverge it mid-run (CALL_VOTE inserts a phase, EXTEND_PHASE bumps
        // a repeat count); on divergence the copy is persisted to gc.runtimePhases,
        // which every resume path then prefers over the config's phases — a bookmark
        // taken against the diverged list must never be re-indexed into the
        // config's. Preferring an already-persisted runtime list here is the resume
        // half of that same rule.
        List<DiscussionPhase> phaseList = gc.getRuntimePhases() != null && !gc.getRuntimePhases().isEmpty()
                ? new ArrayList<>(gc.getRuntimePhases())
                : new ArrayList<>(phases);

        // Store the group's DynamicAgentConfig on the GC so executeAgentTurn()
        // can pass it to member agents via context variables, allowing
        // AgentOrchestrator to enforce group-level guardrails on dynamic tools.
        gc.setDynamicAgentConfig(config.getDynamicAgents());
        // And the configuration itself, for the caller-token release decision: this
        // leg executes `config` to its end, whatever version is saved meanwhile.
        gc.setGoverningConfig(config);

        // Populate member display name map (idempotent — safe on continuation rounds)
        if (gc.getMemberDisplayNames().isEmpty() && config.getMembers() != null) {
            for (var member : config.getMembers()) {
                if (member.displayName() != null) {
                    gc.addMemberDisplayName(member.agentId(), member.displayName());
                }
            }
        }

        // Re-hydrate shared attachments (transient like dynamicAgentConfig above) from
        // the durable blob store so a HITL resume doesn't silently drop them for a
        // member whose first turn lands after the resume. See the method comment.
        rehydrateAttachmentsFromStore(gc);

        // AtomicInteger: shared across the phase loop; parallel phases increment
        // from virtual threads. Seed from pausedTurnCount to preserve budget across
        // resumes (M3).
        var turnCounter = new AtomicInteger(
                gc.getPausedTurnCount() > 0 ? gc.getPausedTurnCount() : 0);

        // Resolve HITL granularity from group config
        boolean taskLevelHitl = config.getHitlConfig() != null
                && config.getHitlConfig().getGranularity() == HitlGranularity.TASK;

        // MAJOR-5: Register control token so cancelDiscussion can signal in-flight.
        // computeIfAbsent — startAndDiscussAsync/resumeDiscussion pre-register the
        // token before submitting, and a cancel signal set on it in that window
        // must NOT be wiped by a fresh token here.
        discussionControls.computeIfAbsent(gc.getId(), k -> new DiscussionControlToken());

        // MINOR-1: Only fire a start event on fresh execution (startPhaseIndex == 0),
        // not on an HITL resume. Round 1 → GROUP_START; continuation rounds →
        // ROUND_START.
        if (startPhaseIndex == 0 && listener != null) {
            if (gc.getRound() <= 1) {
                listener.onGroupStart(new GroupConversationEventSink.GroupStartEvent(gc.getId(), gc.getGroupId(), question,
                        config.getStyle() != null ? config.getStyle().name() : "ROUND_TABLE", phaseList.size(),
                        config.getMembers() != null
                                ? config.getMembers().stream().map(GroupMember::agentId).toList()
                                : List.of()));
            } else {
                listener.onRoundStart(new GroupConversationEventSink.RoundStartEvent(
                        gc.getId(), gc.getRound(), question, phaseList.size()));
            }
        }
        if (startPhaseIndex == 0) {
            // Round 1 or a continuation round; a resume after a pause is not a start.
            GroupUserEvents.started(userEventPublisher, gc, config);
        }

        // I1: set once the cost ceiling fires under SYNTHESIZE_NOW. From then on the
        // phase loop skips every non-SYNTHESIS phase but still runs any remaining
        // SYNTHESIS one, so the discussion concludes with an answer rather than
        // stopping mid-transcript. Deliberately NOT a break: "jump to the first
        // remaining SYNTHESIS phase" is a skip-ahead, not a stop.
        //
        // Carried across a resume (gc.costCeilingSkipAhead): a synthesis that requires
        // approval pauses the run under the skip-ahead, and the leg its approval starts
        // must go on skipping the remaining work phases. A fresh leg (a new round)
        // starts with it off.
        if (startPhaseIndex == 0) {
            gc.setCostCeilingSkipAhead(false);
        }
        // The outcome describes a round that ran to its end; a running leg has none.
        DiscussionOutcomes.clear(gc);
        boolean costCeilingSynthesizeNow = gc.isCostCeilingSkipAhead();

        try {
            // F1: publish the live instance this leg runs with. Covers both a fresh
            // start and a resume re-entry (this method is the single entry point for
            // both), so a tool call landing mid-phase always resolves the exact
            // GroupConversation the loop is currently mutating — never a stale one
            // from before a resume.
            //
            // INSIDE the try, because the finally below is what removes it. Sitting
            // above the try meant any throw in the ~80 lines of setup that followed
            // — e.g. the unguarded config.getMembers().stream() a few lines down,
            // which NPEs on a stored config with "members": null — leaked the entry
            // forever in a map with no eviction. Worse than the leak: a task or
            // recruit tool would then resolve that dead instance, accept the write
            // and tell the model it succeeded, for a mutation nothing will persist.
            if (liveDiscussionRegistry != null) {
                liveDiscussionRegistry.register(gc, signingGuard);
                holdGroupLease(gc.getId(), requiresGroupLease(gc));
            }

            // Execute each phase
            for (int phaseIdx = startPhaseIndex; phaseIdx < phaseList.size(); phaseIdx++) {
                DiscussionPhase phase = phaseList.get(phaseIdx);

                // NEW-3: Check control token at top of phase loop
                var token = discussionControls.get(gc.getId());
                if (token != null && token.isCancelled()) {
                    LOGGER.infof("Group discussion %s cancelled via control token at phase %d", LogSanitizer.sanitize(gc.getId()), phaseIdx);
                    return persistCancelled(gc, listener);
                }

                // I1 SYNTHESIZE_NOW skip-ahead. Placed AFTER the cancel check above so
                // a cancel arriving while winding down is still honored, and BEFORE
                // the HITL gate below: a phase this run has decided to abandon must
                // not also pause for a human approval it will never act on (which
                // would strand the discussion AWAITING_APPROVAL, and on resume trip
                // the same ceiling again).
                if (costCeilingSynthesizeNow && phase.type() != PhaseType.SYNTHESIS) {
                    continue;
                }
                // A SYNTHESIS phase the skip-ahead lets through is executed work, not
                // abandoned work: its answer is published, so its approval gate holds.
                // Only the phase that trips the ceiling itself skips its gate below.
                final boolean ranUnderSkipAhead = costCeilingSynthesizeNow;

                // I11: the one skip condition — a phase marked skipIf=AGREEMENT_REACHED
                // (the negotiation's arbitration) is only needed when bargaining
                // failed; a reached agreement makes it provably redundant. Checked
                // deterministically against the typed decision, never inferred.
                if (phase.skipIf() == AgentGroupConfiguration.PhaseSkipCondition.AGREEMENT_REACHED
                        && gc.getDecision() != null && gc.getDecision().type() == DecisionType.AGREEMENT) {
                    LOGGER.infof("Group %s: skipping phase '%s' — agreement already reached",
                            LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(phase.name()));
                    continue;
                }

                // I2: the previous repeat's contributions, the baseline the
                // convergence judge compares against. Scoped to this phase — a
                // comparison across two different phases would be meaningless.
                List<TranscriptEntry> previousRepeatEntries = null;

                // I6: a mid-phase bookmark names the repeat the pause landed on —
                // start THERE instead of replaying every earlier repeat (each
                // replayed repeat is a full round of duplicate turns and spend).
                // Peeked, not consumed: the loop's own read-and-clear below still
                // owns the speaker offset. Clamped so a bookmark from a config
                // whose repeats shrank cannot skip the phase entirely.
                int startRepeat = 0;
                GroupConversation.ResumePoint repeatBookmark = gc.getResumePoint();
                if (repeatBookmark != null && repeatBookmark.phaseIdx() == phaseIdx) {
                    startRepeat = Math.min(Math.max(repeatBookmark.repeatIdx(), 0), Math.max(phase.repeats(), 1) - 1);
                }

                // K3: one turn per remaining SYNTHESIS phase is kept back from the
                // phases before it, so the cap cannot silently drop the answer.
                final int phaseMaxTurns = TurnBudget.phaseCap(maxTurns, phaseList, phaseIdx);
                // K8: what a GROUP member's child discussion may still spend.
                gc.bindLegTurnBudget(turnCounter, phaseMaxTurns);

                for (int repeat = startRepeat; repeat < Math.max(phase.repeats(), 1); repeat++) {

                    // K2: a cancel is honoured before every repeat, not only between phases.
                    if (token != null && token.isCancelled()) {
                        LOGGER.infof("Group discussion %s cancelled via control token before repeat %d of phase %d",
                                LogSanitizer.sanitize(gc.getId()), repeat, phaseIdx);
                        return persistCancelled(gc, listener);
                    }

                    // --- maxTurns safety cap ---
                    if (turnCounter.get() >= phaseMaxTurns) {
                        LOGGER.warnf("Max turns (%d) exceeded for group %s — skipping remaining phases",
                                maxTurns, LogSanitizer.sanitize(gc.getGroupId()));
                        TurnBudget.noteCut(gc, phaseIdx, phase.name());
                        break;
                    }

                    gc.setCurrentPhaseIndex(phaseIdx);
                    gc.setCurrentPhaseName(phase.name());

                    // C2 fix: emit phase_start FIRST, then synthesis_start (correct semantic
                    // ordering)
                    if (listener != null) {
                        listener.onPhaseStart(
                                new GroupConversationEventSink.PhaseStartEvent(phaseIdx, phase.name(), phase.type().name(), phase.participants()));
                    }

                    if (phase.type() == PhaseType.SYNTHESIS) {
                        gc.setState(GroupConversationState.SYNTHESIZING);
                        if (listener != null) {
                            listener.onSynthesisStart(new GroupConversationEventSink.SynthesisStartEvent(config.getModeratorAgentId()));
                        }
                    }

                    List<GroupMember> speakers = resolveParticipants(phase, rosterWithRecruits(config, gc), config.getModeratorAgentId());

                    // F2: consume a mid-phase speaker bookmark, if this is the exact
                    // (phaseIdx, repeat) it names. Read-and-clear together so a stale
                    // offset can never bleed into a later phase/repeat within this same
                    // leg — the bookmark is only ever valid for the one speaker-list it
                    // was taken from. GroupHitlCoordinator's config-drift validation is
                    // what guarantees this matches on the very first (phaseIdx, repeat)
                    // this leg visits, before executeDiscussion is ever called.
                    int startSpeakerIdx = 0;
                    Integer parallelHumanResumeIdx = null;
                    GroupConversation.ResumePoint resumePoint = gc.getResumePoint();
                    if (resumePoint != null) {
                        gc.setResumePoint(null);
                        if (resumePoint.phaseIdx() == phaseIdx && resumePoint.repeatIdx() == repeat) {
                            // I6: a parallel human bookmark indexes the phase's
                            // human-only sublist and means the agent fan-out already
                            // ran — routed to executeParallelPhase below instead of
                            // the sequential offset.
                            if (GroupConversation.RESUME_KIND_HUMAN_TURN_PARALLEL.equals(resumePoint.pauseKind())) {
                                parallelHumanResumeIdx = resumePoint.speakerIdx();
                            } else {
                                startSpeakerIdx = resumePoint.speakerIdx();
                            }
                        }
                    }

                    // I9: extend the rolling window summary this repeat's FULL/
                    // ANONYMOUS-scope turns will render with. At the boundary, never
                    // per member turn — that per-turn re-feeding is the quadratic
                    // cost the window exists to stop. A no-op unless the window is
                    // enabled and the transcript outgrew it since the last extension.
                    // Ceiling-gated like the convergence judge and the dissent round:
                    // summarization is optional spend, and a discussion that already
                    // blew its budget must not pay for one more LLM call the next
                    // executor's own gate is about to stop anyway.
                    if (!GroupCostLedger.wouldExceedCeiling(gc, protocol)) {
                        var windowCostKey = contextBuilder.updateWindowSummary(gc, phase, config.getContextWindow(),
                                summarizationService);
                        // I9 spend is discussion spend, and the cost_updated
                        // contract says "after every attribution, including
                        // system spend". Without this the live total sits below
                        // the ledger for the whole of any windowed discussion.
                        if (windowCostKey != null) {
                            MemberTurnExecutor.announceCost(gc, windowCostKey, null, listener);
                        }
                    }

                    // I2: mark where this repeat's entries begin. TranscriptEntry
                    // carries phaseIndex but no repeat index, so with repeats > 1 the
                    // only way to say "what this repeat produced" is by position.
                    // I6: a human-turn pause landed MID-repeat — the persisted base
                    // (taken when the pause committed) wins over a recompute that
                    // would only see post-pause entries. Read-and-clear with the same
                    // one-shot discipline as the speaker bookmark above.
                    int transcriptSizeBeforeRepeat = gc.getTranscript().size();
                    // WP 3.3: this repeat's SYNTHESIS was a CONCATENATE merge.
                    boolean concatenatedChapters = false;
                    if (gc.getPausedRepeatSliceBase() >= 0) {
                        transcriptSizeBeforeRepeat = Math.min(gc.getPausedRepeatSliceBase(), transcriptSizeBeforeRepeat);
                        gc.setPausedRepeatSliceBase(-1);
                    }

                    // --- Task-oriented phase routing ---
                    // I6: the dispatch is wrapped so a HUMAN member's turn — surfaced
                    // by the executors as a HumanTurnRequired signal — commits an
                    // AWAITING_HUMAN_INPUT pause and ends this leg, exactly like the
                    // commitPause call sites below end theirs.
                    try {
                        if (phase.type() == PhaseType.SYNTHESIS && taskForceEngine.concatenatesChapters(gc, config)) {
                            // WP 3.3: merge.strategy CONCATENATE — the chapter results in
                            // document order are the answer, with no model call.
                            taskForceEngine.concatenateChapters(gc, config, phase, phaseIdx, listener);
                            concatenatedChapters = true;
                        } else if (phase.type() == PhaseType.PLAN || phase.type() == PhaseType.EXECUTE || phase.type() == PhaseType.VERIFY) {
                            executeTaskPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener, turnCounter, phaseMaxTurns);
                        } else if (phase.targetEachPeer()) {
                            phaseExecutionEngine.executePeerTargetedPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener,
                                    turnCounter,
                                    phaseMaxTurns);
                        } else if (phase.turnOrder() == TurnOrder.PARALLEL) {
                            // F2: PARALLEL never honors a speaker offset — with I6's
                            // one carve-out: a HUMAN_TURN_PARALLEL bookmark resumes
                            // the phase's human tail instead of re-running the
                            // fan-out; see GroupConversation.ResumePoint's Javadoc.
                            executeParallelPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener, turnCounter, phaseMaxTurns,
                                    parallelHumanResumeIdx);
                        } else {
                            phaseExecutionEngine.executeSequentialPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener,
                                    turnCounter,
                                    phaseMaxTurns, startSpeakerIdx);
                        }
                    } catch (PhaseExecutionEngine.HumanTurnRequired humanTurn) {
                        // I6 slice-base fix: the pause lands MID-repeat, after other
                        // speakers appended this repeat's entries. Persist where the
                        // repeat began so the resumed leg's convergence slice (and
                        // every later consumer of repeatEntries) still covers the
                        // pre-pause contributions instead of only what follows.
                        gc.setPausedRepeatSliceBase(transcriptSizeBeforeRepeat);
                        hitlCoordinator.commitHumanTurnPause(gc, phaseIdx, phase, repeat, humanTurn,
                                turnCounter.get() + 1, contextBuilder.mapPhaseToEntryType(phase.type()).name(),
                                listener, config);
                        convertPauseToCancelIfSignalled(gc, listener);
                        return gc;
                    }

                    // K2: cancelled while the last speaker of this repeat ran — stop
                    // before the convergence judge, facilitator or dissent round spend.
                    if (token != null && token.isCancelled()) {
                        return persistCancelled(gc, listener);
                    }

                    // I1: a phase executor hit the cost ceiling and stopped scheduling
                    // turns. Read-and-clear the signal it left, then act on the policy:
                    // ABORT fails the discussion here; SYNTHESIZE_NOW falls through to
                    // the phase loop's own skip-ahead guard, which jumps to the next
                    // remaining SYNTHESIS phase so the run still produces an answer.
                    if (gc.getCostCeilingOutcome() != null) {
                        counterGroupCostCeilingHit.increment();
                        var costPolicy = gc.getCostCeilingOutcome();
                        gc.setCostCeilingOutcome(null);
                        // %s, not %.2f: warnf formats with the JVM's default locale, so
                        // a decimal-comma locale would render the same spend
                        // differently across a fleet (same reason GroupCostLedger's
                        // transcript message pins Locale.ROOT).
                        LOGGER.warnf("Cost ceiling reached for group %s at phase %d (spend $%s) — policy %s",
                                LogSanitizer.sanitize(gc.getGroupId()), phaseIdx, gc.getTotalCost(), costPolicy);
                        if (costPolicy == ProtocolConfig.CostPolicy.ABORT) {
                            failConversation(gc);
                            if (listener != null) {
                                listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(
                                        "Discussion aborted: cost ceiling reached"));
                            }
                            return gc;
                        }
                        costCeilingSynthesizeNow = true;
                        gc.setCostCeilingSkipAhead(true);
                        // Leave the REPEAT loop too, not just future phases: a phase
                        // with repeats > 1 (ROUND_TABLE's "Discussion" is repeats =
                        // rounds - 1 by default) would otherwise re-enter its executor
                        // for every remaining repeat, re-trip the same gate, and append
                        // one more identical SKIPPED entry and one more metric
                        // increment per repeat — reporting a single overspend as many.
                        break;
                    }

                    // #27/#45: a cross-pod cancel/ABORT flips the persisted state to
                    // CANCELLED/FAILED while this leg runs. The periodic write below
                    // is a whole-document store from this leg's in-memory copy — an
                    // unconditional write would resurrect IN_PROGRESS and also clobber
                    // transcript entries appended by the terminal writer. Honor a
                    // cross-pod terminal flip at this phase boundary instead.
                    if (persistedTerminalOverride(gc, listener)) {
                        return conversationStore.read(gc.getId());
                    }

                    // I2: convergence is decided BEFORE the persist below so the
                    // CONVERGENCE transcript entry it may write is included in the
                    // same document write, but the break happens AFTER it — the
                    // converged repeat is a real, completed repeat and must still
                    // persist and fire onPhaseComplete like any other. Deliberately
                    // different from the cost-ceiling break above, which skips both
                    // because that repeat did NOT complete.
                    PhaseOutcome outcome = PhaseOutcome.cont();
                    // Task phases rewrite entries in place rather than appending, so a
                    // positional slice does not describe them; convergence is an
                    // opinion-round concept anyway.
                    boolean sliceablePhase = phase.type() != PhaseType.PLAN && phase.type() != PhaseType.EXECUTE
                            && phase.type() != PhaseType.VERIFY;
                    List<TranscriptEntry> repeatEntries = List.of();
                    // A CONCATENATE merge is answered without a model call: no convergence judge
                    // either.
                    if (sliceablePhase && !concatenatedChapters) {
                        synchronized (gc.getTranscript()) {
                            int size = gc.getTranscript().size();
                            repeatEntries = transcriptSizeBeforeRepeat <= size
                                    ? List.copyOf(gc.getTranscript().subList(transcriptSizeBeforeRepeat, size))
                                    : List.of();
                        }
                        outcome = phaseExecutionEngine.checkConvergence(gc, config, phase, protocol, phaseIdx, repeat, speakers,
                                repeatEntries, previousRepeatEntries, listener, turnCounter, phaseMaxTurns);
                    }

                    // I11: fold this repeat's PROPOSAL/BARGAIN turns into the
                    // negotiation state, then test for unanimous acceptance — which
                    // ends the phase's repeats early through the same outcome
                    // plumbing convergence uses. Applied BEFORE the persist below so
                    // the table and the turns that produced it share one write.
                    // Once any reader requires peer verification, the table every member is
                    // shown is built only from moves that verify for all of them.
                    if (phase.type() == PhaseType.PROPOSAL || phase.type() == PhaseType.BARGAIN) {
                        NegotiationEngine.applyRepeat(gc, GroupSigningGuard.recordedEntries(signingGuard, gc, config, repeatEntries),
                                transcriptSizeBeforeRepeat, repeat, config.getNegotiationConfig());
                        if (phase.type() == PhaseType.BARGAIN
                                && NegotiationEngine.checkAndRecordAgreement(gc, speakers, config.getModeratorAgentId(), phase.name())) {
                            outcome = PhaseOutcome.endRepeats("Unanimous acceptance — agreement reached");
                            if (listener != null) {
                                listener.onDecisionReached(
                                        new GroupConversationEventSink.DecisionReachedEvent(gc.getDecision()));
                            }
                        }
                    }

                    // I12: EACH_REPEAT facilitator checkpoint — the CONSULT runs here,
                    // after convergence but BEFORE the last-repeat decision block, and
                    // its effects are split by kind (final-review finding, both halves):
                    // • END_PHASE folds into `outcome` so the block below sees a real
                    // phase end and still tallies ballots / records the verdict /
                    // runs the dissent round — the plain `break` it used to take
                    // skipped all of that, leaving cast VOTE ballots untallied.
                    // • EXTEND_PHASE applies now, before `lastRepeat` is computed, so
                    // extending a final repeat DEFERS the decision block instead of
                    // re-running one that already fired (duplicate dissent rounds,
                    // decision_reached twice, tally overwritten).
                    // • INSERT_VOTE and ESCALATE are stashed and applied after the
                    // block — an escalation at a final repeat must not skip the
                    // repeat's own decisions on its way out.
                    FacilitatorEngine.FacilitatorAction deferredFacilitatorAction = null;
                    boolean facilitatorMidPhaseResume = false;
                    if (config.getFacilitator() != null && config.getFacilitator().enabled()
                            && config.getFacilitator().checkAfter() == AgentGroupConfiguration.FacilitatorCheckpoint.EACH_REPEAT
                            && !costCeilingSynthesizeNow) {
                        boolean moreRepeats = repeat < Math.max(phase.repeats(), 1) - 1;
                        boolean midPhaseResume = moreRepeats && outcome.isContinue();
                        boolean escalationTarget = midPhaseResume || phaseIdx + 1 < phaseList.size();
                        var facilitatorCtx = new FacilitatorEngine.CheckpointContext(
                                phaseIdx, repeat, true, moreRepeats, !outcome.isContinue(), escalationTarget);
                        var facilitatorAction = facilitatorEngine.checkpoint(gc, config, phase, facilitatorCtx,
                                protocol, question, listener, turnCounter, phaseMaxTurns);
                        switch (facilitatorAction.kind()) {
                            case END_PHASE -> {
                                LOGGER.infof("Facilitator ended phase '%s' of group %s after repeat %d",
                                        LogSanitizer.sanitize(phase.name()), LogSanitizer.sanitize(gc.getGroupId()), repeat);
                                outcome = PhaseOutcome.endRepeats("Facilitator ended the phase");
                            }
                            case EXTEND_PHASE -> {
                                // The extension lives in the RUNTIME phase list (a new
                                // record with repeats+1), not a loose counter — so the
                                // loop bound, the resume clamp and the drift check all
                                // read the same extended value after a pause.
                                // Full canonical ctor — a compat overload here silently
                                // dropped skipIf, so extending an arbitration-adjacent
                                // phase erased its AGREEMENT_REACHED skip condition.
                                phase = new DiscussionPhase(phase.name(), phase.type(), phase.participants(),
                                        phase.turnOrder(), phase.contextScope(), phase.targetEachPeer(),
                                        phase.inputTemplate(), Math.max(phase.repeats(), 1) + 1, phase.requiresApproval(),
                                        phase.convergence(), phase.allowAbstention(), phase.voteConfig(), phase.skipIf(), phase.onApproved());
                                phaseList.set(phaseIdx, phase);
                                persistRuntimePhases(gc, phaseList);
                            }
                            case INSERT_VOTE, ESCALATE -> {
                                deferredFacilitatorAction = facilitatorAction;
                                facilitatorMidPhaseResume = midPhaseResume;
                            }
                            case NONE -> {
                                // no-op; any rejection entry rides the next persist
                            }
                        }
                    }

                    // I4: the minority report. Placed AFTER the convergence slice above
                    // and BEFORE the persist below — after, so the DISSENT entries do
                    // not land inside repeatEntries where the convergence judge would
                    // read them as this round's contributions (and where a lone
                    // abstaining synthesizer would make "1 of 1 abstained" true);
                    // before, so the entries and the DecisionRecord share one document
                    // write. It also sits after the cost-ceiling block, so a discussion
                    // that blew its budget does not then pay for N more turns.
                    //
                    // Only on the LAST repeat: a synthesis phase with repeats > 1 would
                    // otherwise run the whole round once per repeat, duplicating every
                    // dissent in both the transcript and the DecisionRecord. Dissent is
                    // a reaction to the final synthesis, not to each draft of it.
                    // The LAST repeat, or an earlier one that is ending the phase anyway.
                    // Keying only off `lastRepeat` meant a phase that converged (or whose
                    // participants all abstained) on repeat 1 of 3 broke out below without
                    // ever recording its verdict or running its dissent round — and with no
                    // DecisionRecord, the answer extraction then handed the caller the raw
                    // judgment JSON, which is the exact defect I3's rendering exists to
                    // prevent.
                    boolean lastRepeat = repeat == Math.max(phase.repeats(), 1) - 1 || !outcome.isContinue();
                    if (phase.type() == PhaseType.SYNTHESIS && lastRepeat) {
                        // I3: read the judgment into DecisionRecord BEFORE the dissent
                        // round, so dissents merge onto the verdict instead of the
                        // verdict landing on top of a dissent-only record. Same
                        // last-repeat reasoning as below — a draft judgment is not the
                        // decision.
                        boolean verdictRecorded = phaseExecutionEngine.recordDebateVerdict(gc, config, phase, phaseIdx, speakers);
                        // I11: an arbitration phase (skipIf=AGREEMENT_REACHED) that
                        // RAN means bargaining failed — its conclusion is the
                        // discussion's VERDICT. Never overwrites an existing decision;
                        // `arbitrated` is true only when THIS call set one, so the
                        // event below cannot re-announce an earlier phase's decision.
                        boolean arbitrated = false;
                        if (phase.skipIf() == AgentGroupConfiguration.PhaseSkipCondition.AGREEMENT_REACHED) {
                            boolean hadDecision = gc.getDecision() != null;
                            NegotiationEngine.recordArbitration(gc, GroupSigningGuard.recordedEntries(signingGuard, gc, config, repeatEntries),
                                    phase.name());
                            arbitrated = !hadDecision && gc.getDecision() != null;
                        }
                        // A concatenation is no member's synthesis to dissent from, and
                        // CONCATENATE promises no model call.
                        if (config.isRecordDissents() && !concatenatedChapters) {
                            phaseExecutionEngine.runDissentRound(gc, config, phase, protocol, phaseIdx, speakers, listener,
                                    turnCounter, phaseMaxTurns);
                        }
                        // I14 fold-in (§4 gap): decision_reached finally has a producer.
                        // Fired AFTER the dissent round so the event's record carries the
                        // merged dissents, and only for a real verdict — a prose-only
                        // synthesis set no record worth announcing. Covers I11's
                        // arbitration verdicts through the same late firing.
                        if (verdictRecorded || arbitrated) {
                            phaseExecutionEngine.fireDecisionReached(gc, listener);
                        }
                    }

                    // I14: a completed VOTE phase tallies into a DecisionRecord (and
                    // fires decision_reached itself). Last repeat only, same reasoning
                    // as the verdict above — a re-balloting round's draft tally is not
                    // the decision.
                    HumanTieBreakEngine.PendingTieBreak tieBreak = null;
                    if (phase.type() == PhaseType.VOTE && lastRepeat) {
                        tieBreak = phaseExecutionEngine.recordVoteDecision(gc, config, phase, protocol, phaseIdx, repeatEntries, speakers,
                                listener, turnCounter, phaseMaxTurns);
                    }

                    // I8: a completed RETRO phase harvests its lessons into
                    // team-owned group memory. Last repeat only — a draft retro is
                    // not the retrospective — and BEFORE the persist below, so a
                    // crash cannot lose lessons a stored document claims were taken.
                    if (phase.type() == PhaseType.RETRO && lastRepeat) {
                        // Lessons become team memory every later discussion reads, so only
                        // retrospectives that verify for every reader are harvested once
                        // any reader requires it.
                        RetroEngine.harvest(gc, config.getRetroConfig(), GroupSigningGuard.recordedEntries(signingGuard, gc, config, repeatEntries),
                                userMemoryStore, phase.name(), listener);
                    }

                    // Overview dashboard: refresh the one-line member stances from
                    // everything said so far. BEFORE the persist, so the stances ride
                    // the same write as the transcript that produced them and a
                    // reloaded document shows the band immediately rather than blank
                    // until the next boundary.
                    var stanceUpdates = StanceSummaryEngine.updateStances(gc, config.getStanceSummary(), protocol, summarizationService);

                    gc.setLastModified(Instant.now());
                    // H14a: conditional on the persisted state still being a running
                    // one — a cancel committed on another pod must not be overwritten.
                    persistWhileRunning(gc);

                    if (listener != null) {
                        for (var stance : stanceUpdates) {
                            // Only on a real change: a result can be here purely
                            // because it cost money, and the event's contract
                            // says it fires when the text changes.
                            if (stance.textChanged()) {
                                listener.onStanceUpdated(new GroupConversationEventSink.StanceUpdatedEvent(
                                        stance.agentId(), gc.getMemberDisplayNames().get(stance.agentId()),
                                        stance.stance().text(), stance.stance().llmGenerated(),
                                        stance.stance().coveredContributions()));
                            }
                            // A priced stance call is discussion spend like any
                            // other, so the cost band must see it too — otherwise
                            // the total the dashboard shows drifts below the
                            // ledger's. Keyed on cost, NOT on whether the text
                            // changed: a re-summary that lands on the same wording
                            // still bills.
                            if (stance.cost() > 0.0) {
                                MemberTurnExecutor.announceCost(gc,
                                        "system:stance:" + stance.agentId() + ":" + stance.stance().coveredContributions(),
                                        null, listener);
                            }
                        }
                        listener.onPhaseComplete(new GroupConversationEventSink.PhaseCompleteEvent(phaseIdx, phase.name()));
                    }

                    // A human tie-break owns this boundary: a deferred escalation is
                    // recorded and dropped (the decider is about to be asked anyway).
                    deferredFacilitatorAction = GroupTieBreakPauses.yieldEscalation(gc, tieBreak, deferredFacilitatorAction, phaseIdx, phase,
                            config.getFacilitator() != null ? config.getFacilitator().agentId() : null,
                            entry -> signingGuard.sign(gc, entry));
                    // I12: apply the checkpoint's stashed structural effects now that
                    // the repeat's own decisions are recorded and persisted.
                    if (deferredFacilitatorAction != null) {
                        switch (deferredFacilitatorAction.kind()) {
                            case INSERT_VOTE -> {
                                phaseList.add(phaseIdx + 1, deferredFacilitatorAction.insertPhase());
                                persistRuntimePhases(gc, phaseList);
                            }
                            case ESCALATE -> {
                                // CRITICAL review finding: a BOUNDARY escalation
                                // (midPhaseResume=false) returns from inside the loop
                                // BEFORE the phase-boundary HITL gate below — silently
                                // skipping a requiresApproval phase's mandatory human
                                // approval (and the TASK-granularity awaiting-task
                                // pause), with the escalation answerer holding no
                                // REJECT path. The approval gate supersedes the
                                // facilitator: the approver is about to be in the loop
                                // anyway and can read the facilitator's question in
                                // the transcript entry recorded here. Mid-phase
                                // escalations are unaffected — the phase is not
                                // complete, so no boundary gate is owed yet and the
                                // resumed leg still reaches it at phase end.
                                boolean boundaryGateWillPause = !facilitatorMidPhaseResume
                                        && phase.requiresApproval() && (!costCeilingSynthesizeNow || ranUnderSkipAhead)
                                        && (!(taskLevelHitl && phase.type() == PhaseType.EXECUTE)
                                                || (gc.getTaskList() != null
                                                        && (gc.getTaskList().hasAwaitingApproval()
                                                                || !gc.getTaskList().findExecutableTasks().isEmpty())));
                                if (boundaryGateWillPause) {
                                    var suppressed = deferredFacilitatorAction.escalation();
                                    // Signed for the facilitator: the question is its own.
                                    gc.getTranscript().add(signingGuard.sign(gc, new TranscriptEntry(
                                            config.getFacilitator().agentId(), AgentGroupStore.FACILITATOR_SPEAKER_NAME,
                                            "Facilitator escalation to " + suppressed.principalId()
                                                    + " suppressed — this phase requires human approval, which takes "
                                                    + "precedence. The facilitator's question for the approver: "
                                                    + suppressed.question(),
                                            phaseIdx, phase.name(), TranscriptEntryType.FACILITATION, Instant.now(),
                                            null, null)));
                                    LOGGER.infof("Facilitator escalation for group %s suppressed at phase %d — the "
                                            + "phase's own approval gate takes precedence", LogSanitizer.sanitize(gc.getGroupId()), phaseIdx);
                                    // fall through to the HITL gate below
                                } else {
                                    int resumePhaseIdx = facilitatorMidPhaseResume ? phaseIdx : phaseIdx + 1;
                                    int resumeRepeatIdx = facilitatorMidPhaseResume ? repeat + 1 : 0;
                                    hitlCoordinator.commitFacilitatorEscalationPause(gc, resumePhaseIdx, resumeRepeatIdx,
                                            phaseList, deferredFacilitatorAction.escalation(), turnCounter.get() + 1, listener, config);
                                    convertPauseToCancelIfSignalled(gc, listener);
                                    return gc;
                                }
                            }
                            default -> {
                                // END_PHASE/EXTEND_PHASE were applied before the
                                // decision block; NONE never lands here.
                            }
                        }
                    }

                    // tiePolicy HUMAN_DECIDES: the vote is persisted with its NONE
                    // record; pause until the decider chooses (GroupTieBreakPauses).
                    if (tieBreak != null) {
                        hitlCoordinator.commitTieBreakPause(gc, phaseIdx, repeat, phase, tieBreak, turnCounter.get(), listener);
                        convertPauseToCancelIfSignalled(gc, listener);
                        return gc;
                    }

                    if (!outcome.isContinue()) {
                        LOGGER.infof("Phase '%s' of group %s ended early after repeat %d: %s",
                                LogSanitizer.sanitize(phase.name()), LogSanitizer.sanitize(gc.getGroupId()), repeat,
                                LogSanitizer.sanitize(outcome.reason()));
                        break;
                    }
                    previousRepeatEntries = repeatEntries;
                }

                // R1: Check for cancel BEFORE the HITL gate. After the wave loop
                // breaks on a cancel signal, control reaches here before the next
                // phase-loop iteration's cancel check — without this, the pause
                // gate below would commit a pause for a cancelled discussion.
                {
                    var cancelToken = discussionControls.get(gc.getId());
                    if (cancelToken != null && cancelToken.isCancelled()) {
                        LOGGER.infof("Group discussion %s cancelled before HITL gate at phase %d", LogSanitizer.sanitize(gc.getId()), phaseIdx);
                        return persistCancelled(gc, listener);
                    }
                }

                // --- HITL gates: PHASE and TASK are mutually exclusive ---
                // MAJOR-1: Only check phase.requiresApproval() for the relevant granularity.
                // TASK-level: gate on requiresApproval() AND taskLevelHitl AND tasks awaiting.
                // PHASE-level: gate on requiresApproval() AND NOT taskLevelHitl.
                // Phase 5b: TASK granularity only applies to EXECUTE phases (they have
                // a SharedTaskList). Non-EXECUTE phases fall back to PHASE-style pause.
                // The skip-ahead guard at the top of the loop only protects SUBSEQUENT
                // phases. costCeilingSynthesizeNow is set while running THIS phase and
                // breaks the repeat loop, so control falls straight through to here —
                // and the phase that just blew the budget pauses for an approval this
                // run will never act on. That strands the discussion AWAITING_APPROVAL
                // and, on resume, re-trips the ceiling in the next non-SYNTHESIS phase,
                // appending a second identical SKIPPED entry and re-incrementing the
                // hit counter, which is exactly the "one overspend reported as many"
                // the repeat-loop break exists to prevent. The guard's own comment
                // states this requirement; it just could not see this phase. A
                // SYNTHESIS phase that ran under the skip-ahead (ranUnderSkipAhead) is
                // not that phase — its answer is about to be published, so it pauses.
                if (phase.requiresApproval() && (!costCeilingSynthesizeNow || ranUnderSkipAhead)) {
                    if (taskLevelHitl && phase.type() == PhaseType.EXECUTE) {
                        // TASK granularity: pause if tasks await approval — or if an
                        // aborted wave (timeout/error) left executable tasks behind.
                        // Falling through with unexecuted tasks would run VERIFY and
                        // synthesis over incomplete work and silently skip the rest.
                        boolean awaiting = gc.getTaskList() != null && gc.getTaskList().hasAwaitingApproval();
                        boolean unfinished = gc.getTaskList() != null && !gc.getTaskList().findExecutableTasks().isEmpty();
                        if (awaiting || unfinished) {
                            // #4: no-progress guard. A resume that re-pauses at the same
                            // phase with an identical task-state fingerprint made zero
                            // progress (exhausted turn budget leaving ASSIGNED tasks, or
                            // ASSIGNED tasks whose agentId no longer resolves). Re-pausing
                            // would loop forever — unbounded under AUTO_APPROVE. Fail
                            // instead, which guarantees termination.
                            String fingerprint = taskPauseFingerprint(gc, phaseIdx);
                            if (fingerprint.equals(gc.getHitlLastPauseFingerprint())) {
                                failDiscussionNoProgress(gc, phaseIdx, phase, listener);
                                return gc;
                            }
                            gc.setHitlLastPauseFingerprint(fingerprint);
                            if (!awaiting) {
                                LOGGER.warnf("EXECUTE phase %d of GC %s ended with executable task(s) left "
                                        + "(aborted wave) — pausing for human review instead of skipping them",
                                        phaseIdx, LogSanitizer.sanitize(gc.getId()));
                            }
                            commitPause(gc, phaseIdx, phase, "TASK", turnCounter.get(), listener, config);
                            convertPauseToCancelIfSignalled(gc, listener);
                            return gc;
                        }
                    } else {
                        // PHASE granularity (or non-EXECUTE with TASK config → fallback)
                        commitPause(gc, phaseIdx, phase, "PHASE", turnCounter.get(), listener, config);
                        convertPauseToCancelIfSignalled(gc, listener);
                        return gc;
                    }
                }

                // Check again after inner repeat loop in case maxTurns was hit mid-repeat
                if (turnCounter.get() >= maxTurns) {
                    if (phaseIdx + 1 < phaseList.size()) {
                        TurnBudget.noteCut(gc, phaseIdx, phase.name());
                    }
                    break;
                }

                // I12: EACH_PHASE facilitator checkpoint — the default cadence. AFTER
                // the HITL gate on purpose: a phase that pauses for approval must
                // never have its approval silently skipped because a facilitator
                // escalated first (the reverse — a facilitator missing one checkpoint
                // because the phase paused — is the harmless direction). END_PHASE and
                // EXTEND_PHASE are invalid at a phase boundary; the engine rejects
                // them via the context (and save-time validation refuses the combo).
                if (config.getFacilitator() != null && config.getFacilitator().enabled()
                        && config.getFacilitator().checkAfter() == AgentGroupConfiguration.FacilitatorCheckpoint.EACH_PHASE
                        && !costCeilingSynthesizeNow) {
                    var facilitatorCtx = new FacilitatorEngine.CheckpointContext(
                            phaseIdx, Math.max(phase.repeats(), 1) - 1, false, false, false,
                            phaseIdx + 1 < phaseList.size());
                    var facilitatorAction = facilitatorEngine.checkpoint(gc, config, phase, facilitatorCtx,
                            protocol, question, listener, turnCounter, phaseMaxTurns);
                    switch (facilitatorAction.kind()) {
                        case INSERT_VOTE -> {
                            phaseList.add(phaseIdx + 1, facilitatorAction.insertPhase());
                            persistRuntimePhases(gc, phaseList);
                        }
                        case ESCALATE -> {
                            hitlCoordinator.commitFacilitatorEscalationPause(gc, phaseIdx + 1, 0,
                                    phaseList, facilitatorAction.escalation(), turnCounter.get() + 1, listener, config);
                            convertPauseToCancelIfSignalled(gc, listener);
                            return gc;
                        }
                        default -> {
                            // NONE (incl. every rejection) — nothing to apply;
                            // END_PHASE/EXTEND_PHASE cannot reach here (rejected above)
                        }
                    }
                }

            }

            // Extract synthesis from the last SYNTHESIS phase entry.
            //
            // I3: when that entry is a debate judgment, its content is the JSON the
            // judge was asked for — correct as the transcript's record of what the
            // agent said (and the only form the signature covers), but not something
            // to hand a caller as the discussion's answer. The rendered outcome is
            // substituted here rather than by rewriting the entry, so the transcript
            // keeps the agent's own words and the verifiable signature over them.
            // Scoped to THIS round (see GroupConversation#roundStartTranscriptIndex).
            // Unscoped, a continuation whose synthesis produced nothing kept the
            // previous round's answer and reported COMPLETED — and because the
            // answer was then non-null, the "completed without an answer" guard
            // below stayed silent about it.
            int roundStart = Math.max(0, Math.min(gc.getRoundStartTranscriptIndex(), gc.getTranscript().size()));
            gc.getTranscript().stream().skip(roundStart)
                    // Non-blank: an empty reply is not an answer, and must not replace
                    // an earlier usable synthesis of the same round.
                    .filter(e -> e.type() == TranscriptEntryType.SYNTHESIS && e.answered() && !e.content().isBlank())
                    .reduce((first, second) -> second) // last one
                    .ifPresent(e -> gc.setSynthesizedAnswer(
                            DebateVerdictParser.isRenderedFrom(gc.getDecision(), e.content())
                                    ? gc.getDecision().outcome()
                                    : e.content()));

            // I1: SYNTHESIZE_NOW promises the run still concludes with an answer, but
            // it can only deliver one if a SYNTHESIS phase actually remained after the
            // ceiling fired (a DELPHI-style config of pure OPINION rounds, or a resume
            // that had already passed its synthesis, has none). Completing silently
            // with a null answer would look like an ordinary success to every caller;
            // say so explicitly instead.
            if (costCeilingSynthesizeNow && gc.getSynthesizedAnswer() == null) {
                LOGGER.warnf("Group %s hit its cost ceiling with no remaining SYNTHESIS phase — completing without an answer",
                        LogSanitizer.sanitize(gc.getGroupId()));
                gc.getTranscript().add(new TranscriptEntry(
                        null, "System", null, gc.getCurrentPhaseIndex(), gc.getCurrentPhaseName(),
                        TranscriptEntryType.ERROR, Instant.now(),
                        "Cost ceiling reached and no SYNTHESIS phase remained — the discussion ends without a synthesized answer",
                        null));
                if (listener != null) {
                    listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(
                            "Cost ceiling reached with no synthesis phase remaining — no answer was produced"));
                }
            }

            // Don't overwrite AWAITING_APPROVAL (or a human-turn pause) with COMPLETED
            if (gc.getState() == GroupConversationState.AWAITING_APPROVAL
                    || gc.getState() == GroupConversationState.AWAITING_HUMAN_INPUT) {
                return gc;
            }
            // A cancel the phase loop never saw: a resume past the last phase (its PHASE
            // gate approved) runs no iteration, so none of the loop's checks ran.
            var settleToken = discussionControls.get(gc.getId());
            if (settleToken != null && settleToken.isCancelled()) {
                return persistCancelled(gc, listener);
            }
            // #27/#45: complete with a CAS on the persisted state still being a
            // running one (IN_PROGRESS or SYNTHESIZING — see RunningDiscussionWrites).
            // If a cross-pod cancel/ABORT already flipped the persisted state, the
            // CAS fails and we honor the terminal state instead of resurrecting a
            // completed answer for work a human tried to stop.
            // K1/K3: COMPLETED is not "answered" — record how the round ended, and
            // fail a round in which no member answered at all.
            // settle counts an answered round before the completion write commits; if
            // that write fails, the failure path must not read the count as history.
            Integer answeredBeforeSettle = gc.getAnsweredRounds();
            DiscussionOutcomes.settle(gc, phaseList, costCeilingSynthesizeNow);
            // M3: FAILED ends the discussion only if no round of it ever answered; a
            // continuation that fails stays COMPLETED (continuable, agents kept).
            boolean noMemberAnswered = DiscussionOutcomes.failsDiscussion(gc);
            gc.setState(noMemberAnswered ? GroupConversationState.FAILED : GroupConversationState.COMPLETED);
            gc.setPausedTurnCount(0); // Clear turn budget state on successful completion
            gc.setHitlLastPauseFingerprint(null); // #4: reset no-progress guard
            gc.setCostCeilingSkipAhead(false);
            // I12: a facilitator's phase-list divergence is one-off for the round —
            // a continuation round starts from the config's phases again, and stale
            // extension counts would misattribute under next round's indices.
            gc.setRuntimePhases(null);
            gc.clearFacilitatorExtensions();
            gc.setLastModified(Instant.now());
            // This leg optimistically sets COMPLETED before the CAS; a lost CAS
            // (superseded / deleted) is handled by the catch blocks below, which
            // align the in-memory state with what the racing writer committed so
            // the finally cleans up ephemeral agents for a CANCELLED/FAILED outcome.
            try {
                persistWhileRunning(gc);
            } catch (Exception e) {
                gc.setAnsweredRounds(answeredBeforeSettle);
                throw e;
            }
            // Counted only now, past the conditional write: a result a cross-pod cancel
            // discarded is not a failed or unanswered round. The failure counter counts
            // the failed ROUND, as failConversation and the no-progress failure do, so a
            // failed continuation of an answered discussion counts although the
            // discussion stays COMPLETED; a NO_ANSWER round is only in the unanswered
            // meter.
            if (gc.getOutcome() == DiscussionOutcome.FAILED) {
                counterGroupFailure.increment();
            }
            DiscussionOutcomes.countUnanswered(gc);

            // Only past the CAS above: a discussion a human cancelled mid-flight must not
            // file work for another team. Idempotent (deterministic dedupe keys), never
            // throws.
            if (decisionHandoffs != null && !noMemberAnswered) {
                decisionHandoffs.afterCompleted(gc, config, listener);
                persistDecisionHandoffs(gc);
            }

            if (listener != null) {
                listener.onGroupComplete(GroupConversationEventSink.GroupCompleteEvent.of(gc));
            }

            return gc;

        } catch (IGroupConversationStore.GroupConversationGoneException e) {
            // A mid-run write found the document gone: a GDPR erasure or the delete
            // endpoint removed it while this leg ran (update() no longer recreates it).
            return stopAsDeleted(gc, listener);
        } catch (GroupDiscussionException e) {
            if (isDeletedWhileRunning(e)) {
                return stopAsDeleted(gc, listener);
            }
            // R2: If the exception was caused by a cancel, route to CANCELLED
            var cancelToken = discussionControls.get(gc.getId());
            if (cancelToken != null && cancelToken.isCancelled()) {
                return persistCancelled(gc, listener);
            }
            GroupConversation endedElsewhere = stopIfEndedElsewhere(gc, listener);
            if (endedElsewhere != null) {
                return endedElsewhere;
            }
            // Only this discussion's own refusal: a nested child's propagates through the
            // member turn, and must not name the child to this discussion's caller.
            if (e instanceof DiscussionRefusedException refused && gc.getId() != null && gc.getId().equals(refused.getGroupConversationId())) {
                // A deterministic refusal (the document split's cost estimate), not a crash:
                // no stack trace, and its text — written for the caller, with both amounts
                // — is what the stream says and what REST and MCP answer, with the id.
                LOGGER.infof("Group discussion %s refused: %s", LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(refused.getMessage()));
                failConversation(gc);
                if (listener != null) {
                    listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(refused.callerMessage()));
                }
                throw refused;
            }
            LOGGER.errorf(e, "Group discussion %s failed", LogSanitizer.sanitize(gc.getId()));
            failConversation(gc);
            if (listener != null) {
                // Curated: the raw exception text (LLM/DB/driver detail, and possibly the
                // caller's own input) must never be pushed to an SSE client — it is logged
                // above and the exception is rethrown for the non-streaming callers.
                listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(
                        "The group discussion failed."));
            }
            // Every GroupDiscussionException thrown inside the phase loop is an execution
            // failure (agent unavailable/unreachable/timeout, quota, config) — never a
            // state/concurrency conflict. Re-throw as GroupExecutionException so it maps to
            // 5xx at REST, preserving a more specific subtype (e.g. GroupTimeoutException).
            if (e instanceof GroupExecutionException && !(e instanceof DiscussionRefusedException)) {
                throw e;
            }
            throw new GroupExecutionException(e.getMessage(), e);
        } catch (RunningDiscussionWrites.DiscussionSupersededException e) {
            // H14a: a write found the persisted state no longer running — a cancel,
            // close or failure committed elsewhere (possibly on another pod) while
            // this leg ran. Adopt that outcome instead of overwriting it.
            return stopAsSuperseded(gc, listener);
        } catch (Exception e) {
            if (isDeletedWhileRunning(e)) {
                return stopAsDeleted(gc, listener);
            }
            // R2: If the exception was caused by a cancel, route to CANCELLED
            var cancelToken = discussionControls.get(gc.getId());
            if (cancelToken != null && cancelToken.isCancelled()) {
                return persistCancelled(gc, listener);
            }
            GroupConversation endedElsewhere = stopIfEndedElsewhere(gc, listener);
            if (endedElsewhere != null) {
                return endedElsewhere;
            }
            LOGGER.errorf(e, "Group discussion %s failed", LogSanitizer.sanitize(gc.getId()));
            failConversation(gc);
            if (listener != null) {
                // Curated — see above.
                listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(
                        "The group discussion failed."));
            }
            throw new GroupExecutionException("Group discussion failed: " + e.getMessage(), e);
        } finally {
            timerGroupDiscussion.record(System.nanoTime() - startTime, TimeUnit.NANOSECONDS);
            // I17: last announce pass for this leg. A member turn that timed out
            // drained an empty queue in ITS finally, while its still-running agent
            // could accept an artifact write afterwards; without this, that write's
            // event is stranded until (unless) another turn runs. A write accepted
            // after even this pass keeps the artifact (the store write already
            // committed) — only its live event is best-effort, by design.
            MemberTurnExecutor.announceArtifactChanges(gc, listener);
            // I1: fold this leg's spend into the lifetime gauge. Recorded as a delta
            // against what this leg started with, so a resumed leg (whose gc arrives
            // already carrying the pre-pause total) contributes only what it newly
            // spent rather than double-counting the earlier leg's.
            groupCostDollars.add(Math.max(0.0, gc.getTotalCost() - costAtLegStart));
            // F6: the last team charge of this leg (system costs recorded between turns).
            if (teamSpendMeter != null) {
                teamSpendMeter.endLeg(gc);
            }
            // F1: unconditional, like the control-token removal below — a paused
            // discussion must not stay resolvable as "live" once this leg has
            // decided to stop. commitPause() persists AWAITING_APPROVAL and then
            // returns immediately (every commitPause call site is followed by
            // `return gc;`), which triggers this finally before the method returns
            // to ITS caller — so by the time anything outside this call observes
            // the pause, the registry is already clean. There is a narrow window,
            // inside this same call, between commitPause's persist and this
            // unregister where the store says paused but the registry still says
            // running; harmless, because the phase loop has already produced every
            // member turn it is going to for this leg by the time commitPause runs
            // — nothing remains to look the registry up.
            if (liveDiscussionRegistry != null) {
                liveDiscussionRegistry.unregister(gc.getId());
                releaseGroupLease(gc.getId());
            }
            // NEW-2: Always remove the control token — paused conversations have no
            // running thread, so a lingering token causes cancel-of-paused to take
            // the no-op signal branch. Resume re-registers a fresh token. Re-check the
            // removed token so a cancel that raced this remove is not silently dropped.
            removeTokenAndConvertIfSignalled(gc, listener);
            // Drop the signing guard's record of the withheld entries already logged
            // once this leg ends, but keep it across ANY pause (approval or a human
            // turn, I6) so a resume does not log the same entries at ERROR again.
            if (gc.getState() != GroupConversationState.AWAITING_APPROVAL
                    && gc.getState() != GroupConversationState.AWAITING_HUMAN_INPUT) {
                signingGuard.forgetConversation(gc.getId());
            }
            // Defer ephemeral cleanup to closeGroupConversation()/deleteGroupConversation()
            // for COMPLETED rounds so follow-ups and continuations can reuse
            // dynamically-created agents; keep them alive while AWAITING_APPROVAL (the
            // discussion will resume). Clean up immediately only on terminal states with
            // no follow-up path (FAILED, REJECTED, CANCELLED).
            if (gc.getState() == GroupConversationState.FAILED
                    || gc.getState() == GroupConversationState.REJECTED
                    || gc.getState() == GroupConversationState.CANCELLED) {
                cleanupEphemeralAgents(gc, config);
            }
            // Last, once the state this leg leaves behind is settled (a pause converted to
            // a cancel above included): paused, waiting for a human, or ended.
            GroupUserEvents.afterLeg(userEventPublisher, gc, config);
        }
    }

    /**
     * Raises the per-user stream's event for a discussion's current state outside a
     * running leg — the cancel of a paused discussion. Best effort: the group's
     * configuration is read for its HUMAN members, and without it only the owner is
     * told.
     */
    public void announceUserEvents(GroupConversation gc) {
        if (userEventPublisher == null || gc == null) {
            return;
        }
        AgentGroupConfiguration config = null;
        try {
            IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(gc.getGroupId());
            if (currentGroupId != null) {
                config = groupStore.read(gc.getGroupId(), currentGroupId.getVersion());
            }
        } catch (Exception e) {
            LOGGER.debugf("Group %s not readable for its user events: %s", LogSanitizer.sanitize(gc.getGroupId()), e.getMessage());
        }
        GroupUserEvents.afterLeg(userEventPublisher, gc, config);
    }

    // =================================================================
    // HITL pause/cancel/timeout helpers — kept as declared delegators (not
    // inlined at their call sites) since executeDiscussion, deleteGroupConversation
    // and characterization tests reach them via direct calls or reflection.
    // Moved into GroupHitlCoordinator (Wave R, R1 step 7).
    // =================================================================

    private void notifyCancelled(GroupConversation gc, GroupDiscussionEventListener listener) {
        hitlCoordinator.notifyCancelled(gc, listener);
    }

    /**
     * The R2 cancel branch: persist CANCELLED and tell the listener. The persist
     * can find the document gone — a GDPR erasure cancels the discussion AND
     * deletes it — and that must still end the leg as a cancel, not escape from
     * inside the catch block with the listener never told.
     */
    private GroupConversation persistCancelled(GroupConversation gc, GroupDiscussionEventListener listener)
            throws IResourceStore.ResourceStoreException {
        gc.setState(GroupConversationState.CANCELLED);
        // A cancelled round has no outcome, also when settle had already classified it
        // and the completion write then failed.
        DiscussionOutcomes.clear(gc);
        gc.setLastModified(Instant.now());
        try {
            // H14a: conditional like every other leg write — a terminal state another
            // writer committed meanwhile is adopted, not overwritten with CANCELLED.
            persistWhileRunning(gc);
        } catch (RunningDiscussionWrites.DiscussionSupersededException e) {
            return stopAsSuperseded(gc, listener);
        } catch (IGroupConversationStore.GroupConversationGoneException e) {
            LOGGER.infof("Group discussion %s was cancelled and deleted while running — nothing left to persist",
                    LogSanitizer.sanitize(gc.getId()));
        }
        notifyCancelled(gc, listener);
        return gc;
    }

    /**
     * Ends a leg whose document was deleted under it (GDPR erasure, the delete
     * endpoint, possibly on another node). Not a failure: no ERROR log, no failure
     * metric, no 5xx. The in-memory state becomes CANCELLED so the finally block
     * releases ephemeral agents, and the listener gets a terminal event instead of
     * a stream that never ends. Nothing is written — there is no document to write.
     */
    private GroupConversation stopAsDeleted(GroupConversation gc, GroupDiscussionEventListener listener) {
        LOGGER.infof("Group discussion %s was deleted while running — stopping without persisting", LogSanitizer.sanitize(gc.getId()));
        gc.setState(GroupConversationState.CANCELLED);
        gc.setLastModified(Instant.now());
        notifyCancelled(gc, listener);
        return gc;
    }

    /**
     * Whether the failure is, anywhere in its cause chain, the document being gone.
     */
    static boolean isDeletedWhileRunning(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof IGroupConversationStore.GroupConversationGoneException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private boolean persistedTerminalOverride(GroupConversation gc, GroupDiscussionEventListener listener) {
        return hitlCoordinator.persistedTerminalOverride(gc, listener);
    }

    /**
     * Persists the filed-handoff records {@code afterCompleted} added to a
     * COMPLETED document. The completion write above ran before them, and no later
     * write follows on the normal path, so without this the stored discussion would
     * omit {@code handoffState.filed}. Conditional on the stored state still being
     * COMPLETED, and best-effort: filing is idempotent (deterministic dedupe keys),
     * so a lost write only costs the record, never a duplicate hand-off.
     */
    private void persistDecisionHandoffs(GroupConversation gc) {
        if (gc.getHandoffState() == null) {
            return;
        }
        try {
            conversationStore.updateIfState(gc, GroupConversationState.COMPLETED);
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceModifiedException
                | IGroupConversationStore.GroupConversationGoneException e) {
            LOGGER.warnf("Could not persist decision handoffs of group conversation %s: %s", LogSanitizer.sanitize(gc.getId()),
                    e.getMessage());
        }
    }

    /**
     * H14a: every whole-document write a running leg makes goes through here —
     * conditional on the persisted state still being a running one. See
     * {@link RunningDiscussionWrites}.
     */
    private void persistWhileRunning(GroupConversation gc) throws IResourceStore.ResourceStoreException {
        RunningDiscussionWrites.updateWhileRunning(conversationStore, gc);
    }

    /**
     * Ends a leg whose document another writer moved out of the running states
     * (H14a). Adopts the persisted state rather than overwriting it — aligned onto
     * the in-memory copy too, so the finally makes the right ephemeral-agent
     * decision — and always sends the listener a terminal event, so a streaming
     * client's sink closes whatever the other writer decided: {@code cancelled} for
     * CANCELLED, {@code group_complete} for COMPLETED/CLOSED, a curated
     * {@code group_error} for anything else (FAILED, REJECTED, a pause committed
     * elsewhere). Returns the persisted document: it, not this leg's copy, is the
     * outcome.
     */
    private GroupConversation stopAsSuperseded(GroupConversation gc, GroupDiscussionEventListener listener)
            throws IResourceStore.ResourceStoreException {
        GroupConversation persisted;
        try {
            persisted = conversationStore.read(gc.getId());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return stopAsDeleted(gc, listener);
        }
        GroupConversationState state = persisted.getState();
        LOGGER.infof("Group discussion %s was moved to %s elsewhere — this leg stops without overwriting it",
                LogSanitizer.sanitize(gc.getId()), state);
        gc.setState(state);
        if (listener != null) {
            if (state == GroupConversationState.CANCELLED) {
                notifyCancelled(persisted, listener);
            } else if (state == GroupConversationState.COMPLETED || state == GroupConversationState.CLOSED) {
                listener.onGroupComplete(GroupConversationEventSink.GroupCompleteEvent.of(persisted));
            } else {
                listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(
                        "The group discussion was ended elsewhere (" + state + ")."));
            }
        }
        return persisted;
    }

    /**
     * Cross-node delete / terminal flip seen as a FAILURE (review finding): when
     * another node deletes or ends a discussion, it also ends the member
     * conversations and deletes the ephemeral agents, so this leg's next member
     * turn usually fails before its next write would have found out. Re-read the
     * document before treating the failure as the discussion's: gone means deleted,
     * a non-running state means superseded — either ends the leg as the other
     * writer decided, without an ERROR log, a failure metric or a 5xx.
     *
     * @return the leg's outcome, or {@code null} when the document is still running
     *         here and the failure is genuinely this leg's
     */
    private GroupConversation stopIfEndedElsewhere(GroupConversation gc, GroupDiscussionEventListener listener) {
        try {
            GroupConversationState persisted = conversationStore.read(gc.getId()).getState();
            if (persisted == GroupConversationState.IN_PROGRESS || persisted == GroupConversationState.SYNTHESIZING) {
                return null;
            }
            return stopAsSuperseded(gc, listener);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return stopAsDeleted(gc, listener);
        } catch (Exception e) {
            // Could not tell — treat the failure as this leg's, as before.
            return null;
        }
    }

    private void commitPause(GroupConversation gc, int phaseIdx,
                             AgentGroupConfiguration.DiscussionPhase phase,
                             String granularity, int currentTurnCount,
                             GroupDiscussionEventListener listener,
                             AgentGroupConfiguration config)
            throws IResourceStore.ResourceStoreException {
        hitlCoordinator.commitPause(gc, phaseIdx, phase, granularity, currentTurnCount, listener, config);
    }

    private String taskPauseFingerprint(GroupConversation gc, int phaseIdx) {
        return hitlCoordinator.taskPauseFingerprint(gc, phaseIdx);
    }

    private void failDiscussionNoProgress(GroupConversation gc, int phaseIdx, DiscussionPhase phase,
                                          GroupDiscussionEventListener listener)
            throws IResourceStore.ResourceStoreException {
        hitlCoordinator.failDiscussionNoProgress(gc, phaseIdx, phase, listener);
    }

    private void convertPauseToCancelIfSignalled(GroupConversation gc, GroupDiscussionEventListener listener) {
        hitlCoordinator.convertPauseToCancelIfSignalled(gc, listener);
    }

    private void removeTokenAndConvertIfSignalled(GroupConversation gc, GroupDiscussionEventListener listener) {
        hitlCoordinator.removeTokenAndConvertIfSignalled(gc, listener);
    }

    private void convertPauseToCancelIfSignalled(GroupConversation gc, GroupDiscussionEventListener listener,
                                                 DiscussionControlToken token) {
        hitlCoordinator.convertPauseToCancelIfSignalled(gc, listener, token);
    }

    private void scheduleGroupHitlTimeout(GroupConversation gc) {
        hitlCoordinator.scheduleGroupHitlTimeout(gc);
    }

    // =================================================================
    // Post-discussion lifecycle ops — follow-up/continue/close/read/delete/list,
    // pending approvals, ephemeral cleanup. Kept as declared delegators (not
    // inlined) since they're the IGroupConversationService public surface (or, for
    // cleanupEphemeralAgents, reflected + called back by GroupHitlCoordinator).
    // Moved into GroupLifecycleOps (Wave R, R1 step 8); operationsInProgress and
    // discussionControls stay here, shared by reference — see the class Javadoc
    // there.
    // =================================================================

    @Override
    public GroupConversation readGroupConversation(String groupConversationId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        GroupConversation gc = lifecycleOps().readGroupConversation(groupConversationId);
        populateArtifacts(gc);
        return gc;
    }

    @Override
    public GroupConversation readGroupConversationFromPrimary(String groupConversationId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return lifecycleOps().readGroupConversationFromPrimary(groupConversationId);
    }

    /**
     * I17: attaches the discussion's shared artifacts as a read-time derived field,
     * here in the service so REST's status payload and MCP's
     * {@code read_group_conversation} both carry them. Best-effort — a status read
     * must not fail because the artifact store hiccuped.
     */
    private void populateArtifacts(GroupConversation gc) {
        if (sharedArtifactStore == null || gc == null || gc.getId() == null) {
            return;
        }
        try {
            var artifacts = sharedArtifactStore.listByGroupConversationId(gc.getId());
            if (!artifacts.isEmpty()) {
                gc.setArtifacts(artifacts);
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not attach shared artifacts to group conversation %s: %s",
                    LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    @Override
    public void deleteGroupConversation(String groupConversationId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException {
        lifecycleOps().deleteGroupConversation(groupConversationId);
    }

    @Override
    public List<GroupConversation> listGroupConversations(String groupId, int index, int limit) throws IResourceStore.ResourceStoreException {
        return lifecycleOps().listGroupConversations(groupId, index, limit);
    }

    @Override
    public List<GroupConversation> listGroupConversations(String groupId, String ownerUserId, int index, int limit)
            throws IResourceStore.ResourceStoreException {
        return lifecycleOps().listGroupConversations(groupId, ownerUserId, index, limit);
    }

    @Override
    public GroupConversation followUpWithMember(String groupConversationId, String targetAgentId,
                                                String question)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        rejectIfShuttingDown();
        rejectIfNestedChild(groupConversationId, targetAgentId == null || targetAgentId.isBlank() ? null : question);
        admitTeamBudgetForExisting(groupConversationId);
        return lifecycleOps().followUpWithMember(groupConversationId, targetAgentId, question);
    }

    @Override
    public GroupConversation continueDiscussion(String groupConversationId, String question,
                                                GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        rejectIfShuttingDown();
        rejectIfNestedChild(groupConversationId, question);
        admitTeamBudgetForExisting(groupConversationId);
        return withArtifacts(lifecycleOps().continueDiscussion(groupConversationId, question, listener));
    }

    @Override
    public GroupConversation closeGroupConversation(String groupConversationId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return lifecycleOps().closeGroupConversation(groupConversationId);
    }

    /**
     * Closes a nested child once its GROUP member's turn has read its answer,
     * carrying its shared artifacts to {@code liveParent} instead of deleting them.
     * Internal: not on {@link IGroupConversationService}, so no REST or MCP close
     * reaches it. See {@link GroupLifecycleOps#closeNestedGroupConversation}.
     */
    public GroupConversation closeNestedGroupConversation(String childGroupConversationId, GroupConversation liveParent, String sourceLabel)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return lifecycleOps().closeNestedGroupConversation(childGroupConversationId, liveParent, sourceLabel);
    }

    @Override
    public List<PendingApprovalSummary> listGroupPendingApprovals(String groupId, int limit)
            throws IResourceStore.ResourceStoreException {
        return lifecycleOps().listGroupPendingApprovals(groupId, limit);
    }

    // Public: called back from GroupHitlCoordinator.cleanupAfterTerminalState
    // (Wave R, R1 step 7).
    public void cleanupEphemeralAgents(GroupConversation gc, AgentGroupConfiguration config) {
        lifecycleOps().cleanupEphemeralAgents(gc, config);
    }

    private void failConversation(GroupConversation gc) {
        lifecycleOps().failConversation(gc);
    }

    /** The refusal for a follow-up or continuation of a nested discussion. */
    public static final String NESTED_CHILD_REFUSAL = "This is a nested discussion run as a GROUP member's turn of a parent discussion; "
            + "it cannot be continued or followed up on its own. Continue the parent discussion instead.";

    /**
     * A nested discussion (depth > 0) is one GROUP member's turn of its parent, not
     * a conversation of its own: it is held to the parent's budget only while the
     * parent runs it (team admission and charging apply at depth 0), so driving it
     * directly would spend past an exhausted team budget. Nothing in the engine
     * continues a child — nested pauses are cancelled, not resumed — so only the
     * external entry points reach this — the MCP tools rely on it, with no depth
     * check of their own.
     * <p>
     * A discussion that does not exist is left to the operation to report. A store
     * that cannot be read fails closed: the error propagates, because the operation
     * reads the discussion again and, if that read succeeded, would run the child
     * with no depth check at all. A blank question or follow-up target (passed here
     * as a {@code null} question) is also left to the operation, which refuses it
     * before it touches the store; this check must not touch it either.
     */
    private void rejectIfNestedChild(String groupConversationId, String question)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException {
        if (groupConversationId == null || question == null || question.isBlank()) {
            return;
        }
        GroupConversation existing;
        try {
            existing = conversationStore.read(groupConversationId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return;
        }
        if (existing != null && existing.getDepth() > 0) {
            throw new GroupDiscussionException(NESTED_CHILD_REFUSAL);
        }
    }

    /**
     * F6: a follow-up or continuation spends on an existing root discussion, so it
     * is held to the same gate as a new one. A resume is not (work already running
     * is not cut short). An unreadable discussion is left to the operation itself
     * to report.
     */
    private void admitTeamBudgetForExisting(String groupConversationId) throws GroupDiscussionException {
        if (teamBudgetService == null || groupConversationId == null) {
            return;
        }
        GroupConversation existing;
        try {
            existing = conversationStore.read(groupConversationId);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            return;
        }
        if (existing != null && existing.getDepth() == 0 && existing.getGroupId() != null) {
            teamBudgetService.admit(existing.getGroupId(), TeamBudgetService.Surface.FOLLOWUP);
        }
    }

    /**
     * F6: {@code context.teamBudget} / {@code context.teamBudgets} for a member
     * turn of {@code gc}; empty for a group without a {@code teamBudget}. Each
     * oversight team is shown only if the discussion's owner may view that group.
     */
    public Map<String, Object> teamBudgetTemplateValues(GroupConversation gc) {
        if (teamBudgetContext == null || gc == null) {
            return Map.of();
        }
        return teamBudgetContext.values(gc, groupId -> discussionOwnerMayView(groupId, gc.getUserId()));
    }

    boolean discussionOwnerMayView(String groupId, String principal) {
        ResourceAccessGuard guard = resourceAccessGuard;
        if (guard == null) {
            return true;
        }
        CallerIdentity caller = callerIdentityContext != null ? callerIdentityContext.current() : null;
        return guard.principalMayView(groupId, principal, caller != null && caller.isAdminActingAs(principal));
    }

    /** F6: charges the increase of {@code gc}'s total cost to its root team. */
    public void chargeTeamBudget(GroupConversation gc) {
        if (teamSpendMeter != null) {
            teamSpendMeter.charge(gc);
        }
    }

    private GroupLifecycleOps lifecycleOps() {
        var ops = new GroupLifecycleOps(conversationStore, groupStore, conversationService, agentFactory, agentStore,
                deploymentStore, sharedArtifactStore, attachmentStore, operationsInProgress, discussionControls, this,
                counterGroupFollowUp, counterGroupContinue, counterGroupClose, counterGroupFailure);
        ops.setSigningGuard(signingGuard);
        ops.setPendingDeletes(pendingSubAgentDeletes);
        ops.setLeaseManager(leaseManager);
        ops.setDescriptorStore(documentDescriptorStore);
        return ops;
    }

    public static void propagateDynamicAgentTracking(
                                                     SimpleConversationMemorySnapshot snapshot,
                                                     GroupConversation gc) {
        GroupLifecycleOps.propagateDynamicAgentTracking(snapshot, gc);
    }

    // =================================================================
    // Phase resolution
    // =================================================================

    // Public: called back from GroupHitlCoordinator.resumeDiscussion (Wave R, R1
    // step 7).
    public List<DiscussionPhase> resolvePhases(AgentGroupConfiguration config) {
        // Custom phases take priority. A NEGOTIATION group stored with a prompt-less
        // Arbitration phase gets the preset's arbitration prompt back here, whichever
        // client saved it (see
        // DiscussionStylePresets.withNegotiationArbitrationRepaired).
        if (config.getPhases() != null && !config.getPhases().isEmpty()) {
            return DiscussionStylePresets.withNegotiationArbitrationRepaired(config.getStyle(), config.getPhases());
        }

        // Expand style preset
        DiscussionStyle style = config.getStyle() != null ? config.getStyle() : DiscussionStyle.ROUND_TABLE;
        return DiscussionStylePresets.expand(style, config.getMaxRounds());
    }

    /**
     * The phase list a RESUME must execute and drift-check against (I12): the
     * conversation's persisted runtime list when a facilitator diverged it, else
     * the config's phases. Every resume surface (approval resume, human-turn
     * submission, timeout skip) goes through this — re-resolving the config for a
     * conversation whose pause was taken against a diverged list would mis-index
     * the bookmark.
     */
    public List<DiscussionPhase> effectivePhases(GroupConversation gc, AgentGroupConfiguration config) {
        List<DiscussionPhase> runtime = gc.getRuntimePhases();
        // A runtime list persisted before the arbitration repair existed can carry
        // the prompt-less phase too; the repair changes no name or index, so the
        // resume drift guards see the same list.
        return runtime != null && !runtime.isEmpty()
                ? DiscussionStylePresets.withNegotiationArbitrationRepaired(config != null ? config.getStyle() : null, runtime)
                : resolvePhases(config);
    }

    /**
     * Persists a facilitator-diverged phase list (I12). The write is the whole
     * document, which also carries the FACILITATION entry and move counters the
     * checkpoint just produced — one write, one consistent snapshot.
     */
    private void persistRuntimePhases(GroupConversation gc, List<DiscussionPhase> phaseList)
            throws IResourceStore.ResourceStoreException {
        gc.setRuntimePhases(List.copyOf(phaseList));
        gc.setLastModified(Instant.now());
        persistWhileRunning(gc);
    }

    /**
     * The protocol a discussion runs under, or the engine defaults when the group
     * configured none.
     * <p>
     * The fallback timeout is {@link #DEFAULT_AGENT_TIMEOUT_SECONDS}, not the
     * literal 60 it used to be. A group saved without a {@code protocol} block is
     * the COMMON shape — nothing backfills one at save time — so that literal made
     * 180 reachable only for the odd config that supplies a protocol with a
     * non-positive timeout, i.e. essentially never. Both the constant's own
     * rationale (thinking models time out at 60s during synthesis) and the
     * published default in {@code docs/group-conversations.md} said 180; only this
     * line disagreed.
     */
    private ProtocolConfig resolveProtocol(AgentGroupConfiguration config) {
        return config.getProtocol() != null
                ? config.getProtocol()
                : new ProtocolConfig(DEFAULT_AGENT_TIMEOUT_SECONDS, ProtocolConfig.MemberFailurePolicy.SKIP, DEFAULT_MAX_RETRIES,
                        ProtocolConfig.MemberUnavailablePolicy.SKIP);
    }

    /**
     * Resolve the per-agent timeout (seconds) for a follow-up turn from the group's
     * protocol config, so follow-ups honor the same configurable limit as
     * discussion turns. Falls back to {@link #DEFAULT_AGENT_TIMEOUT_SECONDS} if the
     * config cannot be loaded — a follow-up is an ordinary member turn and has no
     * reason to get a tighter budget than one inside the discussion.
     * <p>
     * Public: called back from GroupLifecycleOps.followUpWithMember (Wave R, R1
     * step 8).
     */
    public int resolveAgentTimeoutSeconds(GroupConversation gc) {
        try {
            IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(gc.getGroupId());
            if (currentGroupId != null) {
                AgentGroupConfiguration config = groupStore.read(gc.getGroupId(), currentGroupId.getVersion());
                if (config != null) {
                    int timeout = resolveProtocol(config).agentTimeoutSeconds();
                    if (timeout > 0) {
                        return timeout;
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not resolve agent timeout for group %s, using default: %s",
                    LogSanitizer.sanitize(gc.getGroupId()), e.getMessage());
        }
        return DEFAULT_AGENT_TIMEOUT_SECONDS;
    }

    /**
     * The cost ceiling a follow-up turn runs under: the group's current
     * {@code protocol.maxCostPerDiscussion}, tightened by the budget a nested
     * discussion inherited — the same resolution {@code executeDiscussion} applies
     * to every phase turn. {@code null} means unlimited. A config that cannot be
     * loaded is NOT treated as "no ceiling": the store failure (or a missing group)
     * propagates, so a transient error cannot let a follow-up run a paid member
     * turn unchecked. (resolveAgentTimeoutSeconds swallows its own lookup errors
     * and falls back to a default, so it would not catch this either.)
     * <p>
     * F6: a follow-up is also a leg of the run for its team budget. This starts
     * that leg ({@link TeamSpendMeter#beginLeg}: sweep what is uncharged, refresh
     * the team ceiling) and tightens the result by the team ceiling, the same one
     * every phase turn sees through {@code TeamBudgetCeilings}. The follow-up's
     * cost is charged by its callback ({@link #chargeTeamBudget}).
     * <p>
     * Public: called back from GroupLifecycleOps.followUpWithMember.
     */
    public Double resolveEffectiveCostCeiling(GroupConversation gc)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(gc.getGroupId());
        if (currentGroupId == null) {
            throw new IResourceStore.ResourceNotFoundException("Group not found.");
        }
        AgentGroupConfiguration config = groupStore.read(gc.getGroupId(), currentGroupId.getVersion());
        Double own = config != null ? resolveProtocol(config).maxCostPerDiscussion() : null;
        Double ceiling = effectiveCostCeiling(own, gc.getInheritedCostCeiling());
        if (teamSpendMeter != null && config != null) {
            teamSpendMeter.beginLeg(gc, config);
            TeamBudgetState state = gc.getTeamBudgetState();
            Double team = state == null ? null : state.getCeilingUsd();
            if (team != null && !team.isNaN() && (ceiling == null || team < ceiling)) {
                ceiling = team;
            }
        }
        return ceiling;
    }

    /**
     * {@code task}, from the finished discussion {@code gc}, as the group's records
     * count it once a member, the moderator or the facilitator requires peer
     * verification: text that does not verify for all of them is withheld. What a
     * standing team's cadence carries into its backlog. A group whose configuration
     * cannot be read is counted as verifying.
     */
    public TaskItem recordedTask(GroupConversation gc, TaskItem task) {
        return GroupSigningGuard.recordedTask(signingGuard, gc, recordsConfigOf(gc.getGroupId()), task);
    }

    /**
     * The retry feedback a standing team's cadence keeps from {@code task}, a task
     * of the finished discussion {@code gc}: its text as {@link #recordedTask}
     * counts it, who wrote it, and whether it had to verify to be kept.
     * {@code null} when the task left neither a note nor a result.
     */
    public GroupSigningGuard.RecordedFeedback recordedFeedback(GroupConversation gc, TaskItem task) {
        return GroupSigningGuard.recordedFeedback(signingGuard, gc, recordsConfigOf(gc.getGroupId()), task);
    }

    /**
     * Whether group {@code groupId}'s records, as its readers stand now, may quote
     * retry feedback {@link #recordedFeedback} kept: see
     * {@link GroupSigningGuard#recordsTrustFeedback}. A group whose configuration
     * cannot be read is counted as verifying.
     */
    public boolean recordsTrustFeedback(String groupId, String authorAgentId, boolean verified, Integer authorKeyVersion) {
        return GroupSigningGuard.recordsTrustFeedback(signingGuard, recordsConfigOf(groupId), authorAgentId, verified, authorKeyVersion);
    }

    /**
     * Whether group {@code groupId}'s records take a backlog task agent
     * {@code agentId} handed off as that agent's text: none of its readers requires
     * peer verification, or the agent signs verifiably. A standing team's cadence
     * pulls only such tasks, and a group whose configuration cannot be read is
     * counted as verifying.
     */
    public boolean recordsTrustAgentText(String groupId, String agentId) {
        return recordsTrustAgentText(recordsConfigOf(groupId), agentId);
    }

    /**
     * As {@link #recordsTrustAgentText(String, String)}, for a group configuration
     * already read; {@code null} counts as verifying.
     */
    public boolean recordsTrustAgentText(AgentGroupConfiguration config, String agentId) {
        return GroupSigningGuard.recordsTrustAgentText(signingGuard, config, agentId);
    }

    /**
     * The group's current configuration, or {@code null} (verified-only) when it
     * cannot be read.
     */
    private AgentGroupConfiguration recordsConfigOf(String groupId) {
        try {
            IResourceStore.IResourceId current = groupStore.getCurrentResourceId(groupId);
            if (current != null) {
                return groupStore.read(groupId, current.getVersion());
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not read group '%s' to learn who reads its records (%s): counting them as verified-only",
                    LogSanitizer.sanitize(groupId), e.getMessage());
        }
        return null;
    }

    /**
     * The configured roster plus anyone recruited into the discussion at runtime
     * (I7).
     * <p>
     * Unioned at the call sites rather than inside {@link #resolveParticipants} on
     * purpose: that method is resolved by exact parameter types by the
     * characterization suite, and it is a pure function of its inputs — which is
     * what makes its ALL/MODERATOR/ROLE branches testable without a live
     * discussion. Recruits are appended after the configured members, and carry
     * {@code RECRUIT_SPEAKING_ORDER}, so every existing ordering places them last
     * without renumbering anyone.
     * <p>
     * Recruits therefore take effect from the NEXT phase iteration. Mutating a
     * roster mid-phase would desynchronise the speaker index F2's resume bookmark
     * points into, and move the denominator I2's convergence check and I4's
     * unanimity test already computed for the round in flight.
     */
    public static List<GroupMember> rosterWithRecruits(AgentGroupConfiguration config, GroupConversation gc) {
        List<GroupMember> configured = config.getMembers() != null ? config.getMembers() : List.of();
        if (gc == null || gc.getDynamicMembers() == null || gc.getDynamicMembers().isEmpty()) {
            return configured;
        }
        var combined = new ArrayList<>(configured);
        synchronized (gc.getDynamicMembers()) {
            for (GroupMember dynamic : gc.getDynamicMembers()) {
                if (dynamic != null && dynamic.agentId() != null
                        && combined.stream().noneMatch(m -> dynamic.agentId().equals(m.agentId()))) {
                    combined.add(dynamic);
                }
            }
        }
        return combined;
    }

    /**
     * Determines which members participate in a phase based on the
     * {@code participants} field: "ALL", "MODERATOR", or "ROLE:&lt;name&gt;".
     */
    public List<GroupMember> resolveParticipants(DiscussionPhase phase, List<GroupMember> allMembers, String moderatorAgentId) {
        String participants = phase.participants() != null ? phase.participants() : "ALL";

        if ("MODERATOR".equalsIgnoreCase(participants)) {
            if (moderatorAgentId == null || moderatorAgentId.isBlank()) {
                // I3(a): falling back to ALL used to make every member speak in the
                // synthesis phase, and executeDiscussion takes the LAST SYNTHESIS entry
                // as the answer — so the conclusion of a moderator-less discussion was
                // decided by speaking order, not by anything about the content. Whoever
                // happened to go last won, silently.
                //
                // One deterministic synthesizer instead: first by speakingOrder, the
                // same ordering every other phase already uses. This is a behavior
                // change, and deliberately so — the old behavior had no defensible
                // reading. Configs are not rejected at save time (old ones must keep
                // loading); AgentGroupStore logs a warning instead.
                List<GroupMember> ordered = orderedBySpeakingOrder(allMembers);
                if (ordered.isEmpty()) {
                    LOGGER.warnf("Phase '%s' requires MODERATOR but neither a moderator nor any member is configured", phase.name());
                    return List.of();
                }
                GroupMember synthesizer = ordered.get(0);
                LOGGER.warnf("Phase '%s' requires MODERATOR but none is configured — using '%s' (first by speakingOrder) as the sole "
                        + "synthesizer. Configure moderatorAgentId to choose deliberately.", phase.name(), synthesizer.agentId());
                return List.of(synthesizer);
            }
            // I6: preserve the roster's identity for the moderator instead of
            // synthesizing a fresh AGENT-typed member — the 4-arg ctor silently
            // demoted a HUMAN moderator to an agent, sending their synthesis turn
            // to a (nonexistent) LLM agent instead of pausing for their input.
            GroupMember rosterModerator = allMembers != null
                    ? allMembers.stream().filter(m -> moderatorAgentId.equals(m.agentId())).findFirst().orElse(null)
                    : null;
            if (rosterModerator != null) {
                return List.of(new GroupMember(rosterModerator.agentId(), rosterModerator.displayName(), 0, "MODERATOR",
                        rosterModerator.memberType()));
            }
            return List.of(new GroupMember(moderatorAgentId, AgentGroupStore.MODERATOR_SPEAKER_NAME, 0, "MODERATOR"));
        }

        if (participants.toUpperCase().startsWith("ROLE:")) {
            String role = participants.substring(5).trim();
            List<GroupMember> filtered = allMembers.stream().filter(m -> role.equalsIgnoreCase(m.role()))
                    .sorted(Comparator.comparing(m -> m.speakingOrder() != null ? m.speakingOrder() : Integer.MAX_VALUE)).toList();
            if (filtered.isEmpty()) {
                LOGGER.warnf("Phase '%s' requires ROLE:%s but no members " + "have that role, falling back to ALL", phase.name(), role);
                return allMembers;
            }
            return filtered;
        }

        // ALL
        return orderedBySpeakingOrder(allMembers);
    }

    /**
     * Members in speaking order, unset orders last. The one ordering the whole
     * engine uses, extracted so the MODERATOR fallback and ALL cannot disagree
     * about who "first" is.
     */
    private static List<GroupMember> orderedBySpeakingOrder(List<GroupMember> allMembers) {
        if (allMembers == null) {
            return List.of();
        }
        return allMembers.stream()
                .sorted(Comparator.comparing(m -> m.speakingOrder() != null ? m.speakingOrder() : Integer.MAX_VALUE))
                .toList();
    }

    // =================================================================
    // Cooperative cancellation of in-flight member turns
    // =================================================================

    /**
     * Cooperative cancellation handle shared by the member turns of a single
     * parallel batch (a debate phase batch or a task-execution wave).
     * <p>
     * {@link CompletableFuture#cancel(boolean)} does <em>not</em> interrupt the
     * body of a {@code runAsync}/{@code supplyAsync} task — the JDK documents
     * {@code mayInterruptIfRunning} as having no effect there. A "cancelled" member
     * thread would therefore keep running and keep mutating the group document
     * (transcript, task list, error list) long after the orchestrator gave up on it
     * and persisted the document. Cancellation must be cooperative instead: the
     * turn checks this token at its own await points and before every write.
     * <p>
     * The lever is the response future the member turn blocks on — completing it
     * exceptionally releases the turn immediately, without waiting for the agent's
     * own timeout.
     * <p>
     * Public (not package-private):
     * {@link ai.labs.eddi.engine.internal.groups.MemberTurnExecutor}, in the
     * {@code .groups} subpackage, checks/registers against this token on every
     * member turn.
     */
    public static final class MemberTurnCancellation {

        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final Set<CompletableFuture<?>> awaited = ConcurrentHashMap.newKeySet();

        public boolean isCancelled() {
            return cancelled.get();
        }

        /**
         * Register a future a member turn is about to block on. If cancellation already
         * happened, the future is released right away — closing the race between
         * {@link #cancel()} and a turn reaching its await point.
         */
        public void register(CompletableFuture<?> future) {
            awaited.add(future);
            if (cancelled.get()) {
                future.completeExceptionally(new MemberTurnCancelledException());
            }
        }

        public void unregister(CompletableFuture<?> future) {
            awaited.remove(future);
        }

        /** Signal cancellation and release every member turn currently waiting. */
        public void cancel() {
            cancelled.set(true);
            for (var future : awaited) {
                future.completeExceptionally(new MemberTurnCancelledException());
            }
        }

        private volatile boolean stopInFlight;

        /**
         * {@link #cancel()}, and the released turns also stop their member
         * conversation's running turn ({@code CANCEL_IMMEDIATE} of the discussion). A
         * batch deadline uses plain {@code cancel()}: there the late turn is still
         * harvested for its cost and the agents it created.
         */
        public void cancelAndStopInFlight() {
            stopInFlight = true;
            cancel();
        }

        /** Whether a released turn should stop its member conversation's turn. */
        public boolean stopsInFlight() {
            return stopInFlight;
        }
    }

    /**
     * The control token of the discussion leg running on this node, or
     * {@code null}. For a nested GROUP member's turn, whose child discussion must
     * hear its parent's cancel.
     */
    public DiscussionControlToken controlTokenOf(String groupConversationId) {
        return groupConversationId == null ? null : discussionControls.get(groupConversationId);
    }

    /**
     * Whether the stored discussion is gone or no longer running (anything but
     * {@code IN_PROGRESS} / {@code SYNTHESIZING}). A member turn whose conversation
     * was ended under it asks before starting a fresh member conversation: a
     * discussion deleted or ended elsewhere must not get new ones (K2). An
     * unreadable store answers {@code false} — the turn's own failure handling
     * decides then.
     */
    public boolean discussionEnded(String groupConversationId) {
        try {
            var state = conversationStore.read(groupConversationId).getState();
            return state != null && state != GroupConversationState.IN_PROGRESS && state != GroupConversationState.SYNTHESIZING;
        } catch (IResourceStore.ResourceNotFoundException | IGroupConversationStore.GroupConversationGoneException e) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Thrown out of a member turn that was cooperatively cancelled. It is never
     * retried and never converted into a transcript entry by the member thread —
     * the orchestrator owns the group document from the moment it cancels.
     * <p>
     * Public for the same reason as {@link MemberTurnCancellation}.
     */
    public static final class MemberTurnCancelledException extends RuntimeException {

        public MemberTurnCancelledException() {
            super("Member turn cancelled by the group orchestrator");
        }
    }

    // Moved to TaskForceEngine (its only real call site, inside
    // executeTaskExecutionPhase); kept as a declared static delegator here
    // because GroupConversationServiceConcurrencyTest reflects into it
    // directly via GroupConversationService.class.getDeclaredMethod(...) and
    // invokes it statically (target=null).
    private static boolean reserveTurn(AtomicInteger turnCounter, int maxTurns) {
        return TaskForceEngine.reserveTurn(turnCounter, maxTurns);
    }

    /**
     * Wall-clock budget a parallel batch gets before the orchestrator gives up on
     * the speakers still running.
     * <p>
     * It is derived from what ONE member turn may legitimately consume — its
     * per-attempt {@code agentTimeoutSeconds} multiplied by the number of attempts
     * {@code onAgentFailure} allows (only {@code RETRY} retries, and it retries at
     * most {@code maxRetries} times) — plus {@link #parallelBatchGraceSeconds}. The
     * normalisation of both protocol values is deliberately identical to
     * {@code executeAgentTurn}'s: if the orchestrator's deadline is shorter than
     * the member's own, the member's timeout handling (retry / abort / attributed
     * SKIP) becomes unreachable.
     *
     * @return the batch budget in seconds, capped at
     *         {@link #MAX_PARALLEL_BATCH_BUDGET_SECONDS}
     */
    public static long parallelBatchBudgetSeconds(ProtocolConfig protocol) {
        long timeout = protocol.agentTimeoutSeconds() > 0 ? protocol.agentTimeoutSeconds() : DEFAULT_AGENT_TIMEOUT_SECONDS;
        long attempts = protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.RETRY
                ? (protocol.maxRetries() > 0 ? protocol.maxRetries() : DEFAULT_MAX_RETRIES) + 1L
                : 1L;
        // Before each retry the timed-out attempt is drained (MemberTurnExecutor waits
        // up to RETRY_DRAIN_SECONDS for it to stop); the batch has to cover that too.
        long drain = (attempts - 1) * Math.max(1, Math.min(MemberTurnExecutor.RETRY_DRAIN_SECONDS, timeout));
        return Math.min(timeout * attempts + drain + parallelBatchGraceSeconds(timeout), MAX_PARALLEL_BATCH_BUDGET_SECONDS);
    }

    /**
     * Setup slack for a parallel batch: the larger of an absolute floor and a
     * fraction of the member's per-attempt budget.
     * <p>
     * A purely absolute grace loses the race again whenever setup outruns it, which
     * is likeliest with a SHORT configured timeout — there one second is both a big
     * share of the budget and quite possibly less than the store round trips take.
     * Scaling with the timeout keeps the orchestrator's deadline behind the
     * member's own in both directions, which is the property that makes
     * {@code executeAgentTurn}'s retry / abort / attributed-SKIP branches reachable
     * at all.
     */
    static long parallelBatchGraceSeconds(long perAttemptTimeoutSeconds) {
        return Math.max(PARALLEL_BATCH_GRACE_FLOOR_SECONDS, (long) Math.ceil(perAttemptTimeoutSeconds * PARALLEL_BATCH_GRACE_FRACTION));
    }

    // =================================================================
    // Task-oriented phase execution (TASK_FORCE style) — delegates to
    // TaskForceEngine. Kept as declared delegators (not inlined at call
    // sites): characterization tests reach them via
    // GroupConversationService.class.getDeclaredMethod(...) reflection
    // (several through a third, file-local wrapper name — see the R1 step 6
    // changelog entry for why a plain grep for one calling convention isn't
    // enough when sweeping for these).
    // =================================================================

    private void executeTaskPhase(GroupConversation gc, AgentGroupConfiguration config, List<GroupMember> speakers,
                                  DiscussionPhase phase, ProtocolConfig protocol, String question, int phaseIdx,
                                  GroupDiscussionEventListener listener, AtomicInteger turnCounter, int maxTurns)
            throws GroupDiscussionException {
        taskForceEngine.executeTaskPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns);
    }

    /**
     * {@code speakers} is unused on purpose: EXECUTE assigns work from the task
     * list (agents and, since the human-task-executor change, HUMAN members by
     * explicit assignment), not from the phase's speaking order, so
     * {@link TaskForceEngine#executeTaskExecutionPhase} no longer takes it. The
     * parameter stays because this delegator keeps the signature every phase
     * delegator shares, which the characterization tests resolve by reflection.
     */
    private void executeTaskExecutionPhase(GroupConversation gc, AgentGroupConfiguration config, List<GroupMember> speakers,
                                           DiscussionPhase phase, ProtocolConfig protocol, String question, int phaseIdx,
                                           GroupDiscussionEventListener listener, AtomicInteger turnCounter, int maxTurns)
            throws GroupDiscussionException {
        taskForceEngine.executeTaskExecutionPhase(gc, config, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns);
    }

    private void resetStrandedInProgressTasks(GroupConversation gc, String cause) {
        taskForceEngine.resetStrandedInProgressTasks(gc, cause);
    }

    private void executeTaskVerificationPhase(GroupConversation gc, AgentGroupConfiguration config, List<GroupMember> speakers,
                                              DiscussionPhase phase, ProtocolConfig protocol, String question, int phaseIdx,
                                              GroupDiscussionEventListener listener, AtomicInteger turnCounter,
                                              int maxTurns)
            throws GroupDiscussionException {
        taskForceEngine.executeTaskVerificationPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns);
    }

    private String buildTaskExecutionInput(TaskItem task, String question, DiscussionPhase phase, GroupConversation gc) {
        return taskForceEngine.buildTaskExecutionInput(task, question, phase, gc);
    }

    private void parseAndApplyVerification(GroupConversation gc, List<TaskItem> completedTasks,
                                           String verifyContent, GroupDiscussionEventListener listener) {
        taskForceEngine.parseAndApplyVerification(gc, completedTasks, verifyContent, listener);
    }

    private boolean tryParseVerificationJson(GroupConversation gc, List<TaskItem> completedTasks,
                                             String content, GroupDiscussionEventListener listener) {
        return taskForceEngine.tryParseVerificationJson(gc, completedTasks, content, listener);
    }

    private String formatVerificationForDisplay(String rawContent) {
        return taskForceEngine.formatVerificationForDisplay(rawContent);
    }

    private String resolveTaskAssignment(String assignToRole, List<GroupMember> members,
                                         String moderatorAgentId, int taskIndex) {
        return taskForceEngine.resolveTaskAssignment(assignToRole, members, moderatorAgentId, taskIndex);
    }

    // =================================================================
    // Phase execution (debate styles) — delegates to PhaseExecutionEngine
    // =================================================================

    // executeSequentialPhase/executePeerTargetedPhase have no test dependency
    // and were inlined at their call sites. executeParallelPhase is kept as a
    // declared delegator: GroupConversationServiceConcurrencyTest reaches it
    // via reflection (its own local "phaseMethod" helper, not the "method"
    // helper most other test classes use — grep for the bare method name, not
    // just one calling convention, when sweeping for these).
    private void executeParallelPhase(GroupConversation gc, AgentGroupConfiguration config, List<GroupMember> speakers, DiscussionPhase phase,
                                      ProtocolConfig protocol, String question, int phaseIdx, GroupDiscussionEventListener listener,
                                      AtomicInteger turnCounter, int maxTurns)
            throws GroupDiscussionException {
        phaseExecutionEngine.executeParallelPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns);
    }

    /**
     * I6 overload: {@code humanResumeIdx} resumes a parallel phase's human tail.
     */
    private void executeParallelPhase(GroupConversation gc, AgentGroupConfiguration config, List<GroupMember> speakers, DiscussionPhase phase,
                                      ProtocolConfig protocol, String question, int phaseIdx, GroupDiscussionEventListener listener,
                                      AtomicInteger turnCounter, int maxTurns, Integer humanResumeIdx)
            throws GroupDiscussionException {
        phaseExecutionEngine.executeParallelPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns,
                humanResumeIdx);
    }

    // =================================================================
    // Agent turn execution
    // =================================================================

    /**
     * Runs a member turn that cannot be cancelled — sequential phases, where the
     * orchestrator thread <em>is</em> the member turn. Delegates to
     * {@link MemberTurnExecutor}.
     */
    private TranscriptEntry executeAgentTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                             DiscussionPhase phase, String targetAgentId, GroupDiscussionEventListener listener)
            throws GroupDiscussionException {
        return memberTurnExecutor.executeAgentTurn(member, gc, input, protocol, phaseIdx, phase, targetAgentId, listener);
    }

    /**
     * @param cancellation
     *            cooperative cancellation token for turns that run on a worker
     *            thread, or {@code null} for turns the orchestrator runs itself.
     *            When it is signalled the turn is released from its response wait
     *            and throws {@link MemberTurnCancelledException} instead of
     *            returning an entry — see {@link MemberTurnCancellation}.
     */
    private TranscriptEntry executeAgentTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                             DiscussionPhase phase, String targetAgentId, GroupDiscussionEventListener listener,
                                             MemberTurnCancellation cancellation)
            throws GroupDiscussionException {
        return memberTurnExecutor.executeAgentTurn(member, gc, input, protocol, phaseIdx, phase, targetAgentId, listener, cancellation);
    }

    // tryResolveMemberToolPause/handleMemberPause/executeGroupMemberTurn/
    // handleAgentFailure/errorEntry kept as declared delegators (not inlined at
    // call sites): characterization tests reach them via
    // GroupConversationService.class.getDeclaredMethod(...) reflection, which
    // requires the method to be declared directly on this class.

    private TranscriptEntry tryResolveMemberToolPause(GroupMember member, GroupConversation gc, String convId,
                                                      int timeoutSeconds, int phaseIdx,
                                                      DiscussionPhase phase, TranscriptEntryType entryType,
                                                      String targetAgentId) {
        return memberTurnExecutor.tryResolveMemberToolPause(member, gc, convId, timeoutSeconds, phaseIdx, phase, entryType, targetAgentId);
    }

    /**
     * A follow-up whose member conversation holds a turn made before other people
     * took part in the discussion: continued in a fresh one, as a phase turn is.
     *
     * @return the fresh conversation's id
     */
    public String replaceFollowUpConversation(GroupConversation gc, String agentId, String displayName, String convId,
                                              Map<String, Context> context, List<AttachmentSelector> pendingMarks)
            throws Exception {
        return memberTurnExecutor.replaceForFollowUp(gc, new GroupMember(agentId, displayName, null, null), convId, context, pendingMarks);
    }

    /**
     * A follow-up turn of a discussion under the email approval gate paused for
     * approval: handled as a phase turn's pause. The group rejects a gated tool
     * call and the member answers without it; any other pause, or a rejection that
     * yields no answer, is cancelled so the member stays usable.
     *
     * @return the member's signed answer, or {@code null} for none
     */
    public TranscriptEntry rejectGatedFollowUpPause(GroupConversation gc, String agentId, String displayName, String convId,
                                                    SimpleConversationMemorySnapshot paused, int timeoutSeconds) {
        var member = new GroupMember(agentId, displayName, null, null);
        var phase = new DiscussionPhase("Follow-up", PhaseType.OPINION);
        if ("TOOL_CALL".equals(paused.getHitlPauseType())) {
            TranscriptEntry answer = memberTurnExecutor.rejectFollowUpToolPause(member, gc, convId, timeoutSeconds, phase);
            // The resumed run spent on this discussion after the turn's own spend was
            // charged.
            chargeTeamBudget(gc);
            if (answer != null && !MemberTurnExecutor.endedForReaders(answer)) {
                boolean answered = answer.outcome() != TurnOutcome.FAILED && answer.content() != null && !answer.content().isBlank();
                return answered ? answer : null;
            }
        }
        memberTurnExecutor.handleMemberPause(member, gc, convId, -1, phase, null, null);
        return null;
    }

    private TranscriptEntry handleMemberPause(GroupMember member, GroupConversation gc, String convId,
                                              int phaseIdx, DiscussionPhase phase, String targetAgentId,
                                              GroupDiscussionEventListener listener) {
        return memberTurnExecutor.handleMemberPause(member, gc, convId, phaseIdx, phase, targetAgentId, listener);
    }

    // =================================================================
    // Phase-specific input construction — delegates to GroupContextBuilder
    // =================================================================

    private String buildPhaseInput(DiscussionPhase phase, GroupMember speaker, String question, List<TranscriptEntry> transcript, int phaseIdx,
                                   GroupMember target) {
        return contextBuilder.buildPhaseInput(phase, speaker, question, transcript, phaseIdx, target);
    }

    // Kept as a declared delegator (not inlined into buildPhaseInput's call
    // site) since a characterization test reaches it via reflection.
    private String selectDefaultTemplate(DiscussionPhase phase, List<TranscriptEntry> transcript, int phaseIdx) {
        return contextBuilder.selectDefaultTemplate(phase, transcript, phaseIdx);
    }

    // =================================================================
    // Context filtering by scope — delegates to GroupContextBuilder
    // =================================================================

    private List<Map<String, Object>> filterByScope(List<TranscriptEntry> transcript, ContextScope scope, int currentPhaseIdx, GroupMember speaker) {
        return contextBuilder.filterByScope(transcript, scope, currentPhaseIdx, speaker);
    }

    // =================================================================
    // Helpers
    // =================================================================

    /**
     * Whether the discussion's owner may use {@code agentId} — the facilitator
     * RECRUIT move's USE check, the same one {@code RecruitAgentTool} applies.
     * Administrator status is taken only from the owner's own captured identity,
     * bound on the discussion thread; absent, the owner is checked as a
     * non-administrator, which can only refuse more.
     */
    boolean discussionOwnerMayUse(String agentId, String principal) {
        ResourceAccessGuard guard = resourceAccessGuard;
        if (guard == null) {
            return true;
        }
        CallerIdentity caller = callerIdentityContext != null ? callerIdentityContext.current() : null;
        return guard.principalMayUse(agentId, principal, caller != null && caller.isAdminActingAs(principal));
    }

    private GroupConversation createGroupConversation(String groupId, String question, String userId, int depth)
            throws IResourceStore.ResourceStoreException, GroupDiscussionException {
        return createGroupConversation(groupId, question, userId, depth, false);
    }

    private GroupConversation createGroupConversation(String groupId, String question, String userId, int depth, boolean delegated)
            throws IResourceStore.ResourceStoreException, GroupDiscussionException {

        // F6: a root discussion of a team with no budget left is refused before
        // anything is created. A nested GROUP-member child is never gated: its parent
        // already paid for the slot. A delegated discussion has no parent, so it is.
        if ((depth == 0 || delegated) && teamBudgetService != null) {
            teamBudgetService.admit(groupId, TeamBudgetService.Surface.DISCUSSION);
        }

        GroupConversation gc = new GroupConversation();
        // The field initialiser is the LEGACY sentinel so key-less stored documents
        // read as legacy — a genuinely new document must claim its version explicitly
        // (raised below when it carries an email approval gate).
        gc.setSchemaVersion(gc.requiredSchemaVersion());
        // Likewise: an absent human-member record means "written before it existed",
        // and the GDPR export then trusts no agent evidence in this discussion.
        gc.startHumanMemberRecord();
        // M3: counted from 0, so a later failed round can tell the discussion answered
        // before.
        gc.setAnsweredRounds(0);
        gc.setGroupId(groupId);
        gc.setUserId(userId);
        gc.setState(GroupConversationState.IN_PROGRESS);
        gc.setOriginalQuestion(question);
        gc.setCurrentPhaseIndex(0);
        gc.setDepth(depth);
        gc.setDelegated(delegated);
        // The origin taint of whatever started the discussion: a tainted turn's tool,
        // the email poller, or the discussion one level up (MemberTurnExecutor).
        gc.setOrigin(TurnOrigin.current());
        // The email approval gate of the cadence that started it, or of the discussion
        // one level up. The gate only holds a tainted turn, so it brings the taint.
        Map<String, Object> emailGate = EmailApprovalGate.discussionGate();
        if (emailGate != null) {
            gc.setOrigin(TurnOrigin.EMAIL);
            gc.setEmailApprovalGate(emailGate);
            gc.setSchemaVersion(gc.requiredSchemaVersion());
        }
        // Likewise the A2A peer mark of a delegating conversation.
        gc.setA2aPeer(A2AConversations.isPeerDiscussion());
        gc.setCredentialsWithheld(startsWithheld());
        // And the discussion this one is started from (a nested sub-group, a
        // delegation): its human members read what this one produces. Set before the
        // first write, so the first member turn already sees it.
        gc.setOriginGroupConversationId(DiscussionAudience.startedFrom());
        // ... and the check-back chain the starting turn runs in: the members' own
        // bookings count on from it.
        gc.setFollowUpDepth(CheckBackChain.startedAt());
        gc.setSchemaVersion(gc.requiredSchemaVersion());
        gc.setCreated(Instant.now());
        gc.setLastModified(Instant.now());

        gc.getTranscript().add(new TranscriptEntry("user", "User", question, 0, "Question", TranscriptEntryType.QUESTION, Instant.now(), null, null));

        String id = conversationStore.create(gc);
        gc.setId(id);
        return gc;
    }

    // findLatestResponse/mapPhaseToEntryType kept as thin delegators (not just
    // inlined at call sites): several characterization tests reach them via
    // GroupConversationService.class.getDeclaredMethod(...) reflection, which
    // requires the method to be declared directly on this class.

    private String findLatestResponse(List<TranscriptEntry> transcript, String agentId) {
        return contextBuilder.findLatestResponse(transcript, agentId);
    }

    private TranscriptEntryType mapPhaseToEntryType(PhaseType type) {
        return contextBuilder.mapPhaseToEntryType(type);
    }

    private TranscriptEntry executeGroupMemberTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                                   DiscussionPhase phase, TranscriptEntryType entryType, String targetAgentId)
            throws GroupDiscussionException {
        return memberTurnExecutor.executeGroupMemberTurn(member, gc, input, protocol, phaseIdx, phase, entryType, targetAgentId, null);
    }

    private TranscriptEntry handleAgentFailure(GroupMember member, int phaseIdx, DiscussionPhase phase, ProtocolConfig protocol, Throwable cause,
                                               String prefix, String targetAgentId)
            throws GroupDiscussionException {
        return memberTurnExecutor.handleAgentFailure(member, phaseIdx, phase, protocol, cause, prefix, targetAgentId);
    }

    private TranscriptEntry errorEntry(GroupMember member, int phaseIdx, DiscussionPhase phase, String message) {
        return memberTurnExecutor.errorEntry(member, phaseIdx, phase, message);
    }

    /**
     * Extracts the human-readable text from a conversation memory snapshot.
     * Delegates to {@link GroupContextBuilder}, kept as a declared method here (not
     * inlined at call sites) since a characterization test reaches it via
     * reflection, and public since GroupLifecycleOps.followUpWithMember (Wave R, R1
     * step 8) calls it back.
     */
    public String extractResponse(SimpleConversationMemorySnapshot snapshot) {
        return contextBuilder.extractResponse(snapshot);
    }

    // buildPlainTextFallback's only real caller is GroupContextBuilder's own
    // buildPhaseInput (it's public there only because this cross-package
    // delegator needs to call it); kept here as a thin delegator only because
    // a characterization test reaches it via reflection.
    private String buildPlainTextFallback(DiscussionPhase phase, GroupMember speaker, String question, List<TranscriptEntry> transcript) {
        return contextBuilder.buildPlainTextFallback(phase, speaker, question, transcript);
    }

    // =================================================================
    // HITL lifecycle — cancel & resume. Kept as declared delegators (not
    // inlined) since deleteGroupConversation and characterization tests reach
    // several of these directly or via reflection. Moved into
    // GroupHitlCoordinator (Wave R, R1 step 7); discussionControls stays here,
    // shared by reference with the coordinator and TaskForceEngine.
    // =================================================================

    /**
     * Cancellation controls of the discussions running on this node, keyed by
     * group-conversation id. A {@link DiscussionControlToken} is a cooperative stop
     * flag, not a credential, and the keys are ordinary conversation ids that are
     * logged everywhere. This map was called {@code activeTokens}; the name made
     * CodeQL's {@code java/sensitive-log} treat every key read from it as a secret,
     * so the erasure sweep in {@link #stopInFlightWork}, which walks the keys, lit
     * up each log line that later names the discussion.
     */
    private final ConcurrentHashMap<String, DiscussionControlToken> discussionControls = new ConcurrentHashMap<>();

    @Override
    public String erasureStepName() {
        return "runningGroupDiscussions";
    }

    /**
     * The same stop for an erasure that another node runs; the user arrives as a
     * hash.
     */
    @Override
    public int stopInFlightWorkByHash(String userIdHash) {
        if (userIdHash == null) {
            return 0;
        }
        int signalled = 0;
        IllegalStateException failure = null;
        for (String groupConversationId : List.copyOf(discussionControls.keySet())) {
            try {
                GroupConversation gc = conversationStore.read(groupConversationId);
                if (gc.getUserId() != null && userIdHash.equals(KvKeys.sha256(gc.getUserId()))
                        && hitlCoordinator.cancelDiscussion(groupConversationId, ControlSignal.CANCEL_IMMEDIATE)) {
                    signalled++;
                }
            } catch (IResourceStore.ResourceNotFoundException e) {
                // finished and removed between the snapshot of ids and this read
            } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                // As in the local sweep: keep signalling the rest, then report the failure,
                // so the erasing node names the step incomplete instead of reporting success.
                LOGGER.warnf("Could not stop running group discussion %s for an erasure on another node: %s", groupConversationId,
                        e.getMessage());
                if (failure == null) {
                    failure = new IllegalStateException("Could not stop running group discussion " + groupConversationId, e);
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        return signalled;
    }

    // ─── Cluster control ───

    /**
     * Cluster mode: a running discussion holds the group lease {@code g.<id>} on
     * the node that runs it, so a cancel arriving on another node can be forwarded
     * there instead of CAS-ing the stored state under the live discussion.
     * Field-injected; null in tests built with {@code new}.
     */
    @Inject
    IConversationLeaseManager leaseManager;

    @Inject
    IClusterRpc clusterRpc;

    /**
     * Wires the team's reported outcomes into what a RETRO phase quotes.
     * Initializer injection: the context builder exists from construction, the
     * service only afterwards; builds made with {@code new} in tests quote nothing.
     */
    @Inject
    void wireOutcomeDigest(OutcomeEventService outcomeEventService, LessonService lessonService) {
        // What the RETRO phase quotes: the team's own reported outcomes, then the
        // lessons other teams chose to share with it. Each is empty when off.
        contextBuilder.setOutcomeDigestProvider(groupId -> outcomeEventService.retroDigest(groupId) + lessonService.sharedDigest(groupId));
    }

    /**
     * Wires approved-result actions ({@code phase.onApproved}) into the approval
     * resume. Initializer injection, same reason as {@link #wireOutcomeDigest}:
     * builds made with {@code new} in tests run no actions.
     */
    @Inject
    void wireApprovedResultActions(GroupApprovedResultActions approvedResultActions) {
        hitlCoordinator.setApprovedResultActions(approvedResultActions);
    }

    @Inject
    NodeIdentity nodeIdentity;

    /**
     * Field-injected (like {@link #nodeIdentity}) so the many tests that construct
     * this service directly are unaffected; {@code null} there.
     */
    @Inject
    IGroupWorkspaceStore workspaceStore;

    private final Map<String, LeaseHandle> groupLeases = new ConcurrentHashMap<>();

    private boolean clustered() {
        return leaseManager != null && clusterRpc != null && leaseManager.isClustered() && clusterRpc.isClustered();
    }

    /**
     * Pauses between the tries of {@link #holdGroupLease}. The previous leg of a
     * discussion persists its state and fires its completion before its
     * {@code finally} releases the lease, so a continuation started on another node
     * in that gap would otherwise take the discussion for running elsewhere.
     */
    long[] groupLeaseRetryMillis = {100, 250, 500, 1000};

    void holdGroupLease(String groupConversationId) {
        holdGroupLease(groupConversationId, false);
    }

    /**
     * @param required
     *            the discussion may not run without its lease
     *            ({@link GroupConversation#isRequiresGroupLease()}): where the
     *            lease could not be taken or read, the leg is refused instead of
     *            running in degraded mode, so the lease stays a complete answer to
     *            {@link #isDiscussionLegRunning}
     */
    void holdGroupLease(String groupConversationId, boolean required) {
        if (clustered()) {
            String key = IConversationLeaseManager.GROUP + groupConversationId;
            var lease = leaseManager.tryAcquireKey(key);
            for (int i = 0; lease.isEmpty() && i < groupLeaseRetryMillis.length; i++) {
                var current = leaseManager.peekKey(key);
                if (current.isEmpty() || nodeIdentity == null || nodeIdentity.nodeId().equals(current.get().node())) {
                    break;
                }
                try {
                    Thread.sleep(groupLeaseRetryMillis[i]);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                lease = leaseManager.tryAcquireKey(key);
            }
            if (lease.isPresent()) {
                groupLeases.put(groupConversationId, lease.get());
                if (required) {
                    // The lease is declared lost locally (ttl - 2 heartbeats after the last
                    // confirmed renewal, NATS reachable or not) before the server expires it
                    // and another node can see it gone. Stopping the leg then keeps
                    // "no lease" meaning "no leg" for a discussion that requires its lease.
                    lease.get().onLost(() -> stopLegOnLeaseLoss(groupConversationId));
                }
                return;
            }
            // A11: the lease is exclusive. A lease of a node that died or restarted is
            // taken over by tryAcquireKey itself, so one still held by another node means
            // that node runs this discussion: running it here as well made two legs write
            // the same discussion, and a cancel was forwarded to only one of them. This
            // leg stops without writing (the persisted state stands).
            var holder = leaseManager.peekKey(key);
            if (holder.isPresent() && nodeIdentity != null && !nodeIdentity.nodeId().equals(holder.get().node())) {
                throw new RunningDiscussionWrites.DiscussionSupersededException(groupConversationId,
                        new IllegalStateException("its group lease is held by node " + holder.get().node() + ", which runs it"));
            }
            if (required) {
                // A team cadence run: the next run takes over its backlog tasks once no
                // leg of it holds the lease. A leg running without one would be invisible
                // to that check after the lease service recovers. The leg fails instead;
                // its tasks go back to the backlog and a later fire retries.
                throw new IllegalStateException("Group discussion " + groupConversationId
                        + " requires its group lease and could not take it (NATS unreachable or the lease could not be read)");
            }
            // No holder could be read (NATS unreachable): the discussion runs, as every
            // turn does in degraded mode; a cancel then takes the database path.
            LOGGER.warnf("Group discussion %s runs without its group lease (NATS unreachable or the lease could not be read)",
                    LogSanitizer.sanitize(groupConversationId));
        }
    }

    void releaseGroupLease(String groupConversationId) {
        LeaseHandle lease = groupLeases.remove(groupConversationId);
        if (lease != null) {
            leaseManager.release(lease);
        }
    }

    /**
     * Whether this leg may run only while it holds its group lease: the discussion
     * carries {@link GroupConversation#isRequiresGroupLease()}, or its team's
     * workspace names it as a cadence run (the claim holder or a parked run). The
     * workspace is the authoritative answer for a cadence run stored before the
     * flag existed; reading it at leg start cannot race a resume the way marking
     * the stored document could. Read only in a cluster, where the answer matters.
     * An unreadable workspace counts as "required": that refuses a lease-free start
     * and stops the leg on lease loss, both safe for a run that turns out not to
     * need it.
     */
    boolean requiresGroupLease(GroupConversation gc) {
        if (gc.isRequiresGroupLease()) {
            return true;
        }
        if (!clustered() || workspaceStore == null || gc.getGroupId() == null) {
            return false;
        }
        try {
            GroupWorkspace workspace = workspaceStore.find(gc.getGroupId());
            return workspace != null && workspace.isCadenceRun(gc.getId());
        } catch (Exception e) {
            LOGGER.warnf("Could not read the workspace of group %s (%s) — treating discussion %s as a cadence run",
                    LogSanitizer.sanitize(gc.getGroupId()), e.getClass().getSimpleName(), LogSanitizer.sanitize(gc.getId()));
            return true;
        }
    }

    /**
     * Cancels, immediately, the leg of a discussion that requires its group lease
     * once that lease is lost: the same thing a conversation turn does on lease
     * loss ({@code ConversationStepRunner}). The leg stops at its next control
     * check and its in-flight member call is cancelled.
     */
    void stopLegOnLeaseLoss(String groupConversationId) {
        var token = discussionControls.get(groupConversationId);
        if (token == null) {
            return; // the leg has already ended
        }
        LOGGER.warnf("Group discussion %s lost its group lease while running — cancelling the leg",
                LogSanitizer.sanitize(groupConversationId));
        token.setSignal(ControlSignal.CANCEL_IMMEDIATE, "system:lease-lost");
        token.cancelActiveFuture();
    }

    /**
     * Whether a leg of this discussion may still be running, on this node or any
     * other — independent of the stored state.
     * <p>
     * The stored state alone cannot say: a cancel that lands on a node not running
     * the leg (forwarding failed, the holder did not answer) compare-and-sets the
     * document to {@code CANCELLED} while the leg goes on until its next write is
     * fenced off ({@link RunningDiscussionWrites}). Work that leg has in flight,
     * and its side effects, are still happening. A caller that hands the
     * discussion's work to someone else once it reads as ended (the team cadence
     * settling its backlog claim) must wait for this to turn {@code false} as well.
     * <p>
     * A leg holds a local control token, and in a cluster its group lease, from
     * start to its {@code finally} — after its last write. A lease of a node that
     * died expires. When the lease store cannot be read the answer is {@code true}:
     * "unknown" must not be read as "stopped".
     * <p>
     * An absent lease proves the leg stopped only for a discussion that
     * {@linkplain GroupConversation#isRequiresGroupLease() requires its lease}: any
     * other may run lease-free while NATS is unreachable. Team cadence runs require
     * it, and they are this method's caller.
     */
    public boolean isDiscussionLegRunning(String groupConversationId) {
        if (discussionControls.containsKey(groupConversationId)) {
            return true;
        }
        if (!clustered()) {
            return false;
        }
        try {
            return leaseManager.peekKeyStrict(IConversationLeaseManager.GROUP + groupConversationId).isPresent();
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the group lease of discussion %s (%s) — treating its leg as running",
                    LogSanitizer.sanitize(groupConversationId), e.getClass().getSimpleName());
            return true;
        }
    }

    /**
     * Cancels the discussion on this node, where it runs, or reports false. Served
     * for other nodes through {@code IClusterRpc.GROUP_CONTROL}.
     */
    public boolean cancelLocalDiscussion(String groupConversationId, ControlSignal mode)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        if (!discussionControls.containsKey(groupConversationId)) {
            return false;
        }
        return hitlCoordinator.cancelDiscussion(groupConversationId, mode);
    }

    /**
     * GDPR erasure: cancels, immediately, every discussion running on this node for
     * {@code userId}. Deleting a running discussion's document did not stop it —
     * its next phase wrote the document back — so the cascade signals first. A
     * discussion on another node is not signalled by this sweep (in cluster mode
     * the erasing node asks that node over {@code IClusterRpc.GDPR_STOP}, which
     * ends in {@link #stopInFlightWorkByHash}); failing that, it is stopped by its
     * next conditional write ({@link RunningDiscussionWrites}) finding the document
     * gone rather than recreating it.
     */
    @Override
    public int stopInFlightWork(String userId) {
        if (userId == null) {
            return 0;
        }
        int signalled = 0;
        IllegalStateException failure = null;
        for (String groupConversationId : List.copyOf(discussionControls.keySet())) {
            try {
                GroupConversation gc = conversationStore.read(groupConversationId);
                if (userId.equals(gc.getUserId()) && hitlCoordinator.cancelDiscussion(groupConversationId, ControlSignal.CANCEL_IMMEDIATE)) {
                    signalled++;
                }
            } catch (IResourceStore.ResourceNotFoundException e) {
                // finished and removed between the snapshot of ids and this read
            } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                // Keep signalling the rest: one unreadable discussion must not leave the
                // others running. The failure is reported once, after the sweep, so the
                // cascade names the step as incomplete.
                if (failure == null) {
                    failure = new IllegalStateException("Could not read running group discussion " + groupConversationId, e);
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        return signalled;
    }

    @Override
    public boolean cancelDiscussion(String conversationId, ControlSignal mode)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        if (clustered() && !discussionControls.containsKey(conversationId)) {
            // Running on another node? Forward there: CAS-ing the stored state here
            // would mark a live discussion CANCELLED while it keeps running and then
            // overwrite the terminal state with its next phase.
            var holder = leaseManager.peekKey(IConversationLeaseManager.GROUP + conversationId);
            if (holder.isPresent() && nodeIdentity != null && !nodeIdentity.nodeId().equals(holder.get().node())) {
                var reply = clusterRpc.call(holder.get().node(), IClusterRpc.GROUP_CONTROL,
                        Map.of("groupConversationId", conversationId, "op", "cancel", "mode", String.valueOf(mode)));
                if (reply.isPresent() && reply.get().get("error") == null && Boolean.TRUE.equals(reply.get().get("cancelled"))) {
                    return true;
                }
                // No answer, or the holder does not run it (a stale lease of a node that
                // restarted, or the discussion just ended): fall back to the database path.
            }
        }
        return hitlCoordinator.cancelDiscussion(conversationId, mode);
    }

    @Override
    public boolean cancelPausedDiscussion(String conversationId, ControlSignal mode)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        // No cross-node forwarding: a paused discussion runs nowhere, and the
        // paused-state CAS fails if a resume elsewhere already moved it on.
        return hitlCoordinator.cancelPausedDiscussion(conversationId, mode);
    }

    @Override
    public boolean cancelPausedDiscussion(String conversationId, ControlSignal mode, String expectedPauseId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return hitlCoordinator.cancelPausedDiscussion(conversationId, mode, expectedPauseId);
    }

    @Override
    public GroupConversation resumeDiscussion(String groupConversationId, GroupApprovalRequest request,
                                              GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        rejectIfShuttingDown();
        return hitlCoordinator.resumeDiscussion(groupConversationId, request, listener);
    }

    @Override
    public GroupConversation submitHumanInput(String groupConversationId, String memberId, String content, String submittedBy)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        rejectIfShuttingDown();
        return withArtifacts(hitlCoordinator.submitHumanInput(groupConversationId, memberId, content, submittedBy, null));
    }

    @Override
    public GroupConversation submitHumanInput(String groupConversationId, String memberId, String content, String choice,
                                              String submittedBy)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        rejectIfShuttingDown();
        return withArtifacts(hitlCoordinator.submitHumanInput(groupConversationId, memberId, content, choice, submittedBy, null));
    }

    @Override
    public GroupHumanMembers.PendingMember pendingMember(GroupConversation gc) {
        return GroupHumanMembers.pendingMember(groupStore, gc);
    }

    @Override
    public void skipHumanTurnOnTimeout(String groupConversationId, String expectedPauseId) {
        hitlCoordinator.skipHumanTurnOnTimeout(groupConversationId, expectedPauseId);
    }

    private void restoreGroupPause(GroupConversation gc, int phaseIndex, String phaseName,
                                   GroupConversation.HitlPauseType pauseType, Instant pausedAt,
                                   AgentGroupConfiguration configOrNull,
                                   HitlTimeoutPolicy fallbackTimeoutPolicy, String fallbackApprovalTimeout) {
        hitlCoordinator.restoreGroupPause(gc, phaseIndex, phaseName, pauseType, pausedAt, configOrNull,
                fallbackTimeoutPolicy, fallbackApprovalTimeout);
    }

    private void auditHitlCancellation(GroupConversation gc, ControlSignal mode) {
        hitlCoordinator.auditHitlCancellation(gc, mode);
    }

    // Public: called back from GroupLifecycleOps.deleteGroupConversation (Wave R,
    // R1 step 8).
    public void cleanupAfterTerminalState(GroupConversation gc) {
        hitlCoordinator.cleanupAfterTerminalState(gc);
    }

    // Public: called back from GroupLifecycleOps.deleteGroupConversation (Wave R,
    // R1 step 8).
    public void deleteGroupHitlTimeoutSchedule(String groupConversationId) {
        hitlCoordinator.deleteGroupHitlTimeoutSchedule(groupConversationId);
    }
}
