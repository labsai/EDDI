/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.alerts.OutputMatchHook;
import ai.labs.eddi.engine.alerts.TurnOutcome;
import ai.labs.eddi.configs.agents.AgentConfigurationCache;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationFencedException;
import ai.labs.eddi.engine.memory.ConversationTooLargeException;
import ai.labs.eddi.engine.memory.ConversationGroups;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.agenttests.AgentTestConversations;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.IAuditEntryCollector;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.events.HitlPauseCommittedEvent;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import ai.labs.eddi.engine.health.HealthTurnRecorder;
import ai.labs.eddi.engine.hitl.HitlCrashRecoveryObserver;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.context.ApprovalContextRenderer;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.tenancy.QuotaAccountingUnavailableException;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.TurnCostMeter;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.ConversationLogGenerator;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.OwedMemoryWriter;
import ai.labs.eddi.engine.memory.descriptor.ConversationDescriptorMemo;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.engine.memory.model.ContinuationArm;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.DeploymentFailure;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.modules.llm.impl.StandaloneDynamicAgents;
import ai.labs.eddi.modules.nlp.expressions.utilities.ExpressionLimits;
import ai.labs.eddi.modules.nlp.expressions.utilities.ExpressionLimits.ExpressionLimitExceededException;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IAgentDeploymentManagement;
import ai.labs.eddi.engine.runtime.ConversationQueueRefusedException;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IDiscardableTask;
import ai.labs.eddi.engine.runtime.ILeaseAwareTask;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.engine.security.ReservedPrincipals;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.internal.GracefulShutdownService;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import jakarta.enterprise.context.ContextNotActiveException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.concurrent.CompletableFuture;
import java.util.Set;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.*;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RestUtilities.createURI;
import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;
import static jakarta.ws.rs.core.MediaType.APPLICATION_JSON;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;

/**
 * Core conversation lifecycle service — extracted from RestAgentEngine.
 * Contains all business logic for conversation management, metrics, and
 * caching. No JAX-RS dependencies — results are returned as domain objects or
 * via callbacks.
 *
 * @author ginccc
 */
@ApplicationScoped
public class ConversationService implements IConversationService, UserErasureParticipant {

    private static final String RESOURCE_URI = "eddi://ai.labs.conversation/conversationstore/conversations/";

    /**
     * Actor for ending a legacy soft-deleted conversation on its next turn attempt.
     */
    static final String SOFT_DELETED_ACTOR = "system:delete";
    private static final String CACHE_NAME_CONVERSATION_STATE = "conversationState";
    /**
     * How long a cached conversation state is served before the store is asked
     * again. The cache used to keep entries until size eviction, and several
     * writers never touch it — another instance, the HITL timeout and crash
     * recovery paths, a narrow state write — so a stale entry could be served for
     * the lifetime of the process. Short enough to bound that staleness, long
     * enough to absorb a client polling the state of a running turn.
     */
    public static final Duration CONVERSATION_STATE_CACHE_TTL = Duration.ofSeconds(30);
    private static final String USER_ID = "userId";
    /**
     * The context key a group discussion starts a member's conversation with
     * ({@code MemberTurnExecutor}); recorded on the descriptor as a listing hint.
     */
    private static final String GROUP_CONVERSATION_ID = "groupConversationId";

    private final IAgentFactory agentFactory;
    private final IConversationMemoryStore conversationMemoryStore;
    private final IConversationDescriptorStore conversationDescriptorStore;
    private final IUserMemoryStore userMemoryStore;
    private final IConversationCoordinator conversationCoordinator;
    private final IRuntime runtime;
    final IContextLogger contextLogger;
    final CallerIdentityContext callerIdentityContext;

    /**
     * Withholds the caller's credentials from a turn started inside an agent's
     * pipeline no author assembled. Field-injected; null in services built by hand
     * in tests, where nothing is withheld.
     */
    @Inject
    CallerTokenChainPolicy callerTokenChainPolicy;

    /**
     * Reads who takes part in a group discussion, for the turns that answer into
     * one ({@code DiscussionAudience}). Field-injected; null in services built by
     * hand in tests, where every discussion then counts as read by other people.
     */
    @Inject
    Instance<TeamLibraryEnvironment> teamLibraryEnvironment;

    /**
     * The caller a turn starting now should run as: whatever
     * {@link CallerIdentityContext#callerForStartedTurn()} finds — nobody when the
     * turn is started by a tool call somebody other than the conversation's owner
     * approved — without credentials when the turn runs {@code withheld}.
     *
     * @param withheld
     *            what {@link #turnRunsWithheld()} answered for this turn: asked
     *            once, so the identity and the mark of the turn cannot differ
     */
    CallerIdentity callerForTurn(boolean withheld) {
        if (callerIdentityContext == null) {
            return null;
        }
        CallerIdentity identity = callerIdentityContext.callerForStartedTurn();
        return withheld && identity != null ? identity.withoutCredentials() : identity;
    }

    /**
     * Whether a turn starting now, on this thread, runs with credentials withheld:
     * the other half of {@link #callerForTurn}, which has nothing to mark when the
     * turn has no caller ({@link CallerTokenChainPolicy#withholdsHere}).
     */
    boolean turnRunsWithheld() {
        return CallerTokenChainPolicy.withholdsHere(callerTokenChainPolicy);
    }

    /**
     * Whether a resume of this paused conversation must run without the deciding
     * person's credentials: the paused turn itself ran withheld
     * ({@link CallerTokenChainPolicy#recordWithheld}), or it is a member's
     * conversation of a group whose member turns run with them withheld
     * ({@link CallerTokenChainPolicy#groupReleasesCallerTokens}).
     * <p>
     * A resume the group drives itself already runs withheld, because the group's
     * thread is. This is for a decision sent straight to the member's conversation,
     * on a request thread that knows nothing of the group: the resumed turn is
     * still that member's turn, and what it produces stays in the conversation its
     * later group turns read.
     * <p>
     * The group and the discussion are the paused step's {@code groupId} and
     * {@code groupConversationId} context values, which only the group engine can
     * set ({@code ClientContextGuard}). The resume is judged by what a member turn
     * of that discussion would be judged by, and that has to be established first:
     * <ul>
     * <li>while a leg of the discussion runs on this node, by the live discussion —
     * the configuration that leg executes and everyone who joined it at runtime
     * ({@link CallerTokenChainPolicy#discussionReleasesCallerTokens});</li>
     * <li>while no leg runs anywhere, by the stored discussion, whose roster is
     * then complete, and the group's current version, which the next leg or
     * follow-up loads
     * ({@link CallerTokenChainPolicy#groupReleasesCallerTokens}).</li>
     * </ul>
     * Anything else withholds: a step that names no discussion, a discussion that
     * does not list this conversation as a member or belongs to another group, one
     * that cannot be read, and one whose leg runs on another node (its roster there
     * may be ahead of the stored one). An empty roster is never assumed.
     */
    boolean resumeRunsWithheld(IConversationMemory memory) {
        CallerTokenChainPolicy policy = callerTokenChainPolicy;
        if (policy == null || memory == null || !policy.isActive()) {
            return false;
        }
        if (CallerTokenChainPolicy.ranWithheld(memory)) {
            return true;
        }
        try {
            List<String> groupIds = ConversationGroups.resolveGroupIds(memory);
            if (groupIds.isEmpty()) {
                return false;
            }
            String groupId = groupIds.get(0);
            var step = memory.getCurrentStep();
            var discussion = step == null ? null : step.getData("context:" + GROUP_CONVERSATION_ID);
            Object discussionValue = discussion == null
                    ? null
                    : discussion.getResult() instanceof Context context ? context.getValue() : discussion.getResult();
            String discussionId = discussionValue == null ? "" : String.valueOf(discussionValue);
            if (discussionId.isBlank()) {
                return withheldUnjudged(memory, "its paused step names a group but no discussion");
            }
            LiveDiscussionRegistry registry = liveDiscussionRegistry;
            GroupConversation live = registry == null ? null : registry.getForMember(discussionId, memory.getConversationId()).orElse(null);
            if (live != null) {
                if (!groupId.equals(live.getGroupId())) {
                    return withheldUnjudged(memory, "its discussion belongs to another group");
                }
                return live.isCredentialsWithheld()
                        || !policy.discussionReleasesCallerTokens(groupId, live.getGoverningConfig(), GroupConversationService.runtimeAgentIds(live));
            }
            IGroupConversationStore discussions = groupConversationStore;
            GroupConversation stored = discussions == null ? null : discussions.read(discussionId);
            if (stored == null || !groupId.equals(stored.getGroupId()) || stored.getMemberConversationIds() == null
                    || !stored.getMemberConversationIds().containsValue(memory.getConversationId())) {
                return withheldUnjudged(memory, "it is not a member conversation of a stored discussion of that group");
            }
            GroupConversation.GroupConversationState state = stored.getState();
            if (state == null || state == GroupConversation.GroupConversationState.CREATED
                    || state == GroupConversation.GroupConversationState.IN_PROGRESS
                    || state == GroupConversation.GroupConversationState.SYNTHESIZING) {
                return withheldUnjudged(memory, "its discussion is running, but not on this node, so who joined it is not known here");
            }
            return stored.isCredentialsWithheld()
                    || !policy.groupReleasesCallerTokens(groupId, GroupConversationService.runtimeAgentIds(stored));
        } catch (RuntimeException | ResourceNotFoundException | ResourceStoreException e) {
            LOGGER.warnf("Could not decide whether the resume of conversation %s carries the caller's credentials; they are withheld: %s",
                    sanitize(memory.getConversationId()), sanitize(e.getMessage()));
            return true;
        }
    }

    private static boolean withheldUnjudged(IConversationMemory memory, String why) {
        LOGGER.infof("The resume of conversation %s runs without the caller's credentials: %s.", sanitize(memory.getConversationId()), why);
        return true;
    }

    /**
     * Stored discussions, to establish a paused member's discussion when no leg of
     * it runs on this node ({@link #resumeRunsWithheld}). Field-injected; null in
     * services built by hand, where such a resume runs withheld.
     */
    @Inject
    IGroupConversationStore groupConversationStore;
    private final AuditLedgerService auditLedgerService;
    private final GdprComplianceService gdprComplianceService;
    private final TenantQuotaService tenantQuotaService;
    private final int agentTimeout;
    private final IConversationSetup conversationSetup;
    private final IScheduleStore scheduleStore;
    private final IAgentStore agentStore;
    private final IJsonSerialization jsonSerialization;
    private final ICache<String, ConversationState> conversationStateCache;

    // Field-injected so the numerous direct-construction unit tests need no change;
    // used only to resolve stored-attachment metadata at conversation init.
    @Inject
    IAttachmentStore attachmentStore;

    @ConfigProperty(name = "eddi.attachments.max-per-turn", defaultValue = "5")
    int maxAttachmentsPerTurn;

    /**
     * Longest turn input, in characters, accepted from a caller. {@code <= 0}
     * disables the limit (which is also what a directly constructed instance in a
     * unit test gets). Enforced on the conversationId entry points — REST,
     * streaming, managed conversations, MCP, the OpenAI adapter, Slack — and on
     * A2A, but not on the agent-id overloads the engine itself drives for group
     * members and sub-agents, whose input legitimately carries whole transcripts.
     */
    @ConfigProperty(name = "eddi.conversations.max-input-chars", defaultValue = "200000")
    int maxInputChars;

    /**
     * The largest conversation document a write may produce, in bytes (estimated;
     * see {@code ConversationStepRunner#requireWithinDocumentLimit}); {@code <= 0}
     * leaves it to the database. The default stays below MongoDB's 16 MB document
     * limit and applies to PostgreSQL as well, so both backends refuse the same
     * turn. Field-injected; {@code 0} (off) for the services tests build with
     * {@code new}.
     */
    @ConfigProperty(name = "eddi.conversations.max-document-bytes", defaultValue = "14680064")
    long maxConversationDocumentBytes;

    /**
     * Bounds for {@code context} entries of type {@code expressions}, applied with
     * {@link #maxInputChars} on the same entry points. Field-injected for the same
     * reason as {@link #attachmentStore}; a directly constructed instance falls
     * back to {@link ExpressionLimits#defaults()}.
     */
    @Inject
    ExpressionLimits expressionLimits;

    /**
     * Conversation-ownership gate for the conversationId-only entry points — the
     * ones every external adapter (REST, streaming SSE, MCP) funnels through.
     * <p>
     * The check lives HERE, not only in the adapters, so a new adapter cannot
     * re-open the hole by forgetting it: driving a turn executes under the TARGET
     * conversation's userId (its long-term memories are loaded into the prompt and
     * its tools run in its context), so an unchecked adapter is an account-takeover
     * primitive for anyone who learns a conversationId. The adapters keep their own
     * check as defence in depth.
     * <p>
     * Field-injected for the same reason as {@link #attachmentStore}: the numerous
     * direct-construction unit tests need no change.
     */
    @Inject
    ConversationAccessGuard conversationAccessGuard;

    /**
     * Lets {@link #isSoftDeleted} reuse the descriptor the ownership check of the
     * same request read (see {@link ConversationDescriptorMemo}). Field-injected
     * for the same reason as {@link #attachmentStore}; {@code null} means every
     * check reads the store.
     */
    @Inject
    Instance<ConversationDescriptorMemo> descriptorMemoInstance;

    /**
     * Serves the pinned agent configuration {@link ConversationHitlService} reads
     * on every turn from memory instead of the store. Field-injected for the same
     * reason as {@link #attachmentStore}; {@code null} means every read goes to the
     * store.
     */
    @Inject
    AgentConfigurationCache agentConfigurationCache;

    /**
     * Titles each conversation from its first usable message (see
     * {@link ConversationTitleService}). Field-injected for the same reason as
     * {@link #attachmentStore}; {@code null} means no titles are written.
     */
    @Inject
    ConversationTitleService conversationTitleService;

    /**
     * Idempotent turns ({@code Idempotency-Key}). Field-injected for the same
     * reason as {@link #attachmentStore}; {@code null} (a directly constructed
     * instance) means the feature is off.
     */
    @Inject
    TurnIdempotencyService turnIdempotency;

    /**
     * Charges each settled turn's priced spend to the tenant's monthly cost counter
     * (see {@link TurnCostMeter}). Field-injected for the same reason as
     * {@link #attachmentStore}; {@code null} (a directly constructed instance)
     * meters nothing.
     */
    @Inject
    TurnCostMeter turnCostMeter;

    /**
     * Resolves the part of a stored PDF an incoming {@code attachment_N} names
     * ({@code pages}, {@code unit}, {@code split}). Field-injected for the same
     * reason as {@link #attachmentStore}; {@code null} (a directly constructed
     * instance) refuses every part.
     */
    @Inject
    DocumentStructureService documentStructureService;

    /**
     * Says why the background job that reads a large PDF ended; {@code null} (a
     * directly constructed instance) leaves the size as the reason.
     */
    @Inject
    DocumentProcessing documentProcessing;

    /**
     * Self-continuation ({@code CONTINUE_CONVERSATION}): decides before a turn is
     * persisted and arms the next turn after it was committed. Field-injected like
     * {@link #turnCostMeter}; {@code null} (a directly constructed instance)
     * continues nothing.
     */
    @Inject
    ConversationContinuations conversationContinuations;

    /**
     * {@link HitlPauseCommittedEvent}, fired once a pause is durable (see
     * {@link #firePauseCommitted}). Field-injected for the same reason as
     * {@link #attachmentStore}; {@code null} (a directly constructed instance)
     * fires nothing.
     */
    @Inject
    Event<HitlPauseCommittedEvent> hitlPauseCommittedEvent;

    /**
     * Verifies a {@code groupId} found only on an earlier step before group memory
     * is scoped to it (see {@code ConversationGroups}). Field-injected, so directly
     * constructed tests see {@code null} and only the current step's value counts.
     */
    @Inject
    LiveDiscussionRegistry liveDiscussionRegistry;

    /**
     * Writes the long-term memories a turn still owes. Field-injected like
     * {@link #liveDiscussionRegistry}.
     */
    @Inject
    OwedMemoryWriter owedMemoryWriter;

    /**
     * Graceful-shutdown gate (B3). New turns are refused once a shutdown signal has
     * been observed, so a rolling deploy drains what is already in flight instead
     * of racing fresh work against the JVM exit.
     * <p>
     * Field-injected for the same reason as {@link #attachmentStore}: the numerous
     * direct-construction unit tests need no change.
     */
    @Inject
    GracefulShutdownService gracefulShutdownService;

    /**
     * Binds {@link ResolutionPrincipal} — the conversation's owner plus how that
     * owner was established — around every turn, so that a credential decision
     * taken deep inside the pipeline reads the CONVERSATION's identity rather than
     * whoever happens to be driving the current HTTP request. On a HITL resume
     * those are different people by design.
     * <p>
     * Field-injected for the same reason as {@link #attachmentStore}: the numerous
     * direct-construction unit tests need no change. A {@code null} context means
     * no principal is ever bound, and every {@code PER_USER} resolution then fails
     * closed — which is the safe direction for a bean built outside CDI.
     */
    @Inject
    ResolutionPrincipalContext resolutionPrincipalContext;

    /**
     * Fires {@link HitlResumeCompletedEvent} when a resume settles to a non-paused
     * state. Async so a slow channel observer never blocks the engine; observer
     * failures are isolated from the resume. Delivery adapters (Slack, …) observe
     * this event to push the outcome to the originating surface.
     */
    private final Event<HitlResumeCompletedEvent> hitlResumeCompletedEvent;

    // Metrics
    private final Timer timerConversationStart;
    private final Timer timerConversationEnd;
    private final Timer timerConversationLoad;
    private final Timer timerConversationProcessing;
    private final Timer timerConversationUndo;
    private final Timer timerConversationRedo;
    private final Counter counterConversationStart;
    private final Counter counterConversationEnd;
    private final Counter counterConversationLoad;
    private final Counter counterConversationProcessing;
    private final Counter counterConversationUndo;
    private final Counter counterConversationRedo;
    private final Counter counterAgentVersionSwitch;
    final Counter counterHitlPause;
    private final Counter counterHitlResume;
    /**
     * Turns whose persist was refused because another writer had already committed
     * to the same conversation document (an optimistic-concurrency conflict). Every
     * increment here used to be an invisible data loss: the stale write replaced
     * the winner and the turn disappeared with no error, no 409 and nothing in the
     * log.
     */
    final Counter counterConversationStoreConflict;

    /**
     * Cluster mode: writes refused by the fence. Registered at startup (C12), not
     * on the first rejection: {@code increase()} over a series that starts at its
     * first sample misses that sample, so the first fenced turn on a pod never
     * alerted.
     */
    private final Counter counterFenceRejected;

    /**
     * Whether a dead letter records the turn's input and context so an operator can
     * replay it. Field-injected with its default so the many tests that build this
     * service with {@code new} keep the documented behaviour.
     */
    @ConfigProperty(name = "eddi.coordinator.dead-letter.capture-input", defaultValue = "true")
    boolean captureDeadLetterInput = true;

    /**
     * Strict plan binding for the whole deployment: a human HITL decision on a
     * pause that has a plan hash must carry it ({@code HitlPlanBinding}). Off by
     * default so clients that predate plan hashing keep working; an agent can still
     * require it for itself with {@code hitlConfig.requirePlanHash}. Field-injected
     * with its default for the directly constructed tests.
     */
    @ConfigProperty(name = "eddi.hitl.plan-hash.strict", defaultValue = "false")
    boolean planHashStrict = false;

    /**
     * How long a pause the email approval gate caused waits before it is rejected
     * (ISO-8601, email plan v3 §8.1). Field-injected with its default for the
     * directly constructed tests; {@code ConversationHitlService} falls back to the
     * default for a value that is not a positive duration.
     */
    @ConfigProperty(name = "eddi.email.approval-gate.expiry", defaultValue = "PT72H")
    String emailGateExpiry = "PT72H";

    /**
     * Turns this node runs at once, queued or executing; one more is refused with
     * 503 {@code capacity_exceeded}. Turns run on virtual threads, so the worker
     * pool no longer bounds them — this does, and it is what keeps memory per
     * in-flight turn times the number of turns inside the heap. {@code auto} (the
     * default) derives it from the maximum heap, see {@link InFlightTurnLimit}; a
     * number sets it, {@code <= 0} disables it. Field-injected with the default in
     * the initializer for the same reason as {@link #captureDeadLetterInput}.
     */
    @ConfigProperty(name = "eddi.conversation.max-in-flight-turns", defaultValue = InFlightTurnLimit.AUTO)
    String maxInFlightTurnsSetting = InFlightTurnLimit.AUTO;

    /**
     * Whether a turn still queued when its caller stopped waiting is dropped
     * instead of run ({@link ProcessingTurn#callerHasGivenUp}). Its caller has its
     * {@code 408} already, so running it spends a model call and the database on an
     * answer nobody receives. Under overload that is every queued turn, which is
     * how goodput fell to zero. Off runs such turns as before.
     */
    @ConfigProperty(name = "eddi.conversation.skip-turns-of-timed-out-callers", defaultValue = "true")
    boolean skipTurnsOfTimedOutCallers = true;

    /** Heap budget per in-flight turn for {@code max-in-flight-turns=auto}. */
    @ConfigProperty(name = "eddi.conversation.in-flight-turn-memory-mb", defaultValue = "2")
    int inFlightTurnMemoryMb = 2;

    /** Marks {@link #maxInFlightTurns} as not resolved yet. */
    static final int LIMIT_UNRESOLVED = Integer.MIN_VALUE;

    /**
     * The resolved limit. Set once from {@link #maxInFlightTurnsSetting}, by the
     * {@code @PostConstruct} under CDI or on first use in tests that construct the
     * service with {@code new}; tests may also set it directly.
     */
    volatile int maxInFlightTurns = LIMIT_UNRESOLVED;
    // Task 10 — tool-level HITL metrics registry (new meters, never re-tag
    // existing).
    private final MeterRegistry meterRegistry;

    /**
     * Number of turns currently being processed on this pod — the backing value of
     * the {@code eddi_processing_conversation_count} gauge.
     * <p>
     * C11: this used to be a {@code CopyOnWriteArrayList} of
     * {@code agentId:conversationId} strings, mutated twice per turn purely to feed
     * the gauge. That reference string is IDENTICAL for two concurrent turns on the
     * same conversation, so a failing turn deleted a HEALTHY concurrent turn's
     * entry; and a turn that never reached its completion consumer (watchdog
     * timeout, inner future cancelled before starting) leaked its entry for the
     * JVM's lifetime. A counter released exactly once per turn from a
     * {@code finally} can do neither.
     */
    private final AtomicInteger processingConversationCount = new AtomicInteger();

    /**
     * Turns holding an {@code eddi.conversation.max-in-flight-turns} permit: the
     * gauge's count plus the turns already answered but still persisting. See
     * {@link ProcessingTurn#finish()}.
     */
    private final AtomicInteger inFlightTurnPermits = new AtomicInteger();

    /**
     * Live memories of conversations currently executing on THIS pod, keyed by
     * conversationId. Lets {@link #cancelConversation} set the cooperative
     * {@code cancelled} flag that {@code LifecycleManager} checks at task
     * boundaries. A turn running on another node is reached in cluster mode through
     * {@link #signalRemoteInFlight}; the DB CAS handles the paused/persisted
     * states.
     */
    private final ConcurrentHashMap<String, IConversationMemory> inFlightConversations = new ConcurrentHashMap<>();

    private static final Logger LOGGER = Logger.getLogger(ConversationService.class);

    @Inject
    public ConversationService(IAgentFactory agentFactory, IConversationMemoryStore conversationMemoryStore,
            IConversationDescriptorStore conversationDescriptorStore, IUserMemoryStore userMemoryStore,
            IConversationCoordinator conversationCoordinator, IConversationSetup conversationSetup, ICacheFactory cacheFactory, IRuntime runtime,
            IContextLogger contextLogger, AuditLedgerService auditLedgerService, GdprComplianceService gdprComplianceService,
            TenantQuotaService tenantQuotaService, IScheduleStore scheduleStore, IAgentStore agentStore,
            IJsonSerialization jsonSerialization,
            MeterRegistry meterRegistry, Event<HitlResumeCompletedEvent> hitlResumeCompletedEvent, CallerIdentityContext callerIdentityContext,
            @ConfigProperty(name = "systemRuntime.agentTimeoutInSeconds") int agentTimeout) {
        this.agentFactory = agentFactory;
        this.conversationMemoryStore = conversationMemoryStore;
        this.conversationDescriptorStore = conversationDescriptorStore;
        this.userMemoryStore = userMemoryStore;
        this.conversationCoordinator = conversationCoordinator;
        this.conversationSetup = conversationSetup;
        this.scheduleStore = scheduleStore;
        this.agentStore = agentStore;
        this.jsonSerialization = jsonSerialization;
        this.conversationStateCache = cacheFactory.getCache(CACHE_NAME_CONVERSATION_STATE, CONVERSATION_STATE_CACHE_TTL);
        this.runtime = runtime;
        this.contextLogger = contextLogger;
        this.callerIdentityContext = callerIdentityContext;
        this.auditLedgerService = auditLedgerService;
        this.gdprComplianceService = gdprComplianceService;
        this.tenantQuotaService = tenantQuotaService;
        this.agentTimeout = agentTimeout;
        this.hitlResumeCompletedEvent = hitlResumeCompletedEvent;

        this.timerConversationStart = meterRegistry.timer("eddi_conversation_start_duration");
        this.timerConversationEnd = meterRegistry.timer("eddi_conversation_end_duration");
        this.timerConversationLoad = meterRegistry.timer("eddi_conversation_load_duration");
        this.timerConversationProcessing = meterRegistry.timer("eddi_conversation_processing_duration");
        this.timerConversationUndo = meterRegistry.timer("eddi_conversation_undo_duration");
        this.timerConversationRedo = meterRegistry.timer("eddi_conversation_redo_duration");

        this.counterConversationStart = meterRegistry.counter("eddi_conversation_start_count");
        this.counterConversationEnd = meterRegistry.counter("eddi_conversation_end_count");
        this.counterConversationLoad = meterRegistry.counter("eddi_conversation_load_count");
        this.counterConversationProcessing = meterRegistry.counter("eddi_conversation_processing_count");
        this.counterConversationUndo = meterRegistry.counter("eddi_conversation_undo_count");
        this.counterConversationRedo = meterRegistry.counter("eddi_conversation_redo_count");
        this.counterAgentVersionSwitch = meterRegistry.counter("eddi_conversation_agent_version_switch_count");
        this.counterConversationStoreConflict = meterRegistry.counter("eddi_conversation_store_conflict_count");
        this.counterFenceRejected = meterRegistry.counter("eddi.cluster.fence.rejected");
        this.counterHitlPause = meterRegistry.counter("eddi_hitl_pause_count", "surface", "regular");
        this.counterHitlResume = meterRegistry.counter("eddi_hitl_resume_count", "surface", "regular");
        // (timeout fires are counted in HitlTimeoutHandler, tagged by surface)
        // Task 10 — tool-level HITL meters are registered lazily via the registry (tags
        // vary per emission: verdict on resume, guard name on guard activation).
        this.meterRegistry = meterRegistry;

        meterRegistry.gauge("eddi_processing_conversation_count", Tags.empty(), processingConversationCount, AtomicInteger::doubleValue);
        // The limit eddi_processing_conversation_count runs into; with the default
        // max-in-flight-turns=auto it depends on the heap, so it is exported rather
        // than left for operators to work out.
        meterRegistry.gauge("eddi.conversation.max_in_flight_turns", Tags.empty(), this, ConversationService::inFlightTurnLimit);

        // Constructed here rather than in a @PostConstruct: ~34 test classes build
        // this service with `new` and never run the CDI lifecycle, so a
        // container-initialised collaborator would be null for every one of them —
        // which is exactly what the plan's rule 3.0-4 (collaborators are plain
        // classes the facade constructs) exists to avoid. Everything it needs is a
        // constructor parameter or a field initializer, so there is nothing to wait
        // for. Passing `this` is safe: the constructor only stores it.
        this.conversationStepRunner = new ConversationStepRunner(this, conversationMemoryStore,
                conversationDescriptorStore, runtime, conversationStateCache, inFlightConversations, agentTimeout);
        this.conversationHitlService = new ConversationHitlService(this, conversationMemoryStore,
                conversationCoordinator, runtime, contextLogger, callerIdentityContext, auditLedgerService,
                scheduleStore, agentStore, jsonSerialization, hitlResumeCompletedEvent, counterHitlPause,
                counterHitlResume, meterRegistry, inFlightConversations);
        meterRegistry.gauge("eddi_conversation_abandoned_running", Tags.empty(),
                conversationStepRunner.abandonedTurnsRunning, AtomicInteger::doubleValue);
    }

    /**
     * One-shot release token for the in-flight-turn gauge (C11). Created when a
     * turn is admitted, released exactly once no matter which of the many exit
     * paths the turn takes — completion, skip, watchdog timeout, pipeline error or
     * a pre-submission throw. Idempotent, so the turn callable's {@code finally}
     * can act as a safety net behind the normal completion path.
     * <p>
     * It also carries the turn's {@code eddi.conversation.max-in-flight-turns}
     * permit, which has its own, later release. {@link #release()} fires as soon as
     * the client has its answer, but the turn is still running then: it is
     * persisted afterwards, on the same thread. Releasing the permit there let new
     * turns in while earlier ones were still writing, so the node ran past its
     * limit (1029 active at a limit of 1000 in the load test). The permit is
     * returned by {@link #finish()}, which only the turn's own exits call: the turn
     * task's {@code finally}, its discard hook and the pre-submission rollback.
     */
    static final class ProcessingTurn {
        private final AtomicInteger counter;
        private final AtomicInteger capacity;
        private final AtomicBoolean released = new AtomicBoolean(false);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        /** Set when an abandoned body that is still running took over the permit. */
        private final AtomicBoolean permitHeldByBody = new AtomicBoolean(false);
        /** See {@link #reserve}. */
        private volatile String reservedConversationId;
        private volatile Map<String, Integer> admittedByConversation;
        /**
         * The client-visible completion of a turn that ended AWAITING_HUMAN, held back
         * until the pause is persisted — see {@link DeferredDelivery}.
         */
        final DeferredDelivery deferredDelivery = new DeferredDelivery();
        /**
         * When the caller stops waiting (epoch ms); {@code 0} = it waits for the turn.
         */
        private volatile long callerGivesUpAtEpochMs;
        /** Set when the turn was dropped because its caller had given up. */
        private final AtomicBoolean droppedForCaller = new AtomicBoolean(false);

        /**
         * A token outside any limit (tests build it reflectively). The counter has
         * already been incremented for this turn.
         */
        private ProcessingTurn(AtomicInteger counter) {
            this(counter, new AtomicInteger(1));
        }

        /** Both counters have already been incremented for this turn. */
        private ProcessingTurn(AtomicInteger counter, AtomicInteger capacity) {
            this.counter = counter;
            this.capacity = capacity;
        }

        /**
         * Admits a turn against the in-flight limit, or refuses it. The limit is
         * checked and the permit taken in one CAS, so concurrent admissions can never
         * overshoot it (unlike the coordinator's deliberately soft conversation cap).
         *
         * @param counter
         *            backs {@code eddi_processing_conversation_count}; released early
         *            by {@link #release()}
         * @param capacity
         *            the permits; held until {@link #finish()}
         * @param limit
         *            {@code eddi.conversation.max-in-flight-turns}; {@code <= 0} admits
         *            everything
         */
        static ProcessingTurn admit(AtomicInteger counter, AtomicInteger capacity, int limit) {
            while (true) {
                int current = capacity.get();
                if (limit > 0 && current >= limit) {
                    throw new TurnCapacityExceededException("This node is already running " + limit
                            + " conversation turns (eddi.conversation.max-in-flight-turns) — retry shortly or against another node");
                }
                if (capacity.compareAndSet(current, current + 1)) {
                    counter.incrementAndGet();
                    return new ProcessingTurn(counter, capacity);
                }
            }
        }

        /**
         * The client-visible end of the turn: takes it off the gauge. The capacity
         * permit stays held — see {@link #finish()}.
         */
        void release() {
            if (released.compareAndSet(false, true)) {
                counter.decrementAndGet();
            }
        }

        /**
         * The turn task is done — run, skipped, discarded or never submitted. Releases
         * the gauge if that has not happened yet and gives the capacity permit back,
         * both exactly once.
         */
        void finish() {
            release();
            if (!permitHeldByBody.get()) {
                returnPermit();
            }
        }

        /**
         * The watchdog gave up on a turn whose body is still running (its interrupt was
         * swallowed). That body is still doing work — model calls, tool calls, writes —
         * so it keeps the permit: {@link #finish()} then only drops the gauge, and the
         * body returns the permit through {@link #returnPermit()} when it really stops.
         * Otherwise repeated timeouts would admit new turns on top of work that never
         * stopped. Must be called before the turn task's {@code finish()}.
         */
        void handPermitToBody() {
            permitHeldByBody.set(true);
        }

        /**
         * When the caller stops waiting for this turn's answer; {@code null} or
         * non-positive means it waits for as long as the turn takes.
         */
        void callerGivesUpAt(Long epochMs) {
            callerGivesUpAtEpochMs = epochMs != null && epochMs > 0 ? epochMs : 0;
        }

        /** When the caller stops waiting, in epoch milliseconds; 0 = not known. */
        long callerGivesUpAtEpochMs() {
            return callerGivesUpAtEpochMs;
        }

        /**
         * Whether the caller had stopped waiting by {@code nowEpochMs}. Asked when the
         * queued turn is about to run, and once more when it has been registered as in
         * flight (the store reads between the two take time); a {@code true} answer
         * marks the turn as {@linkplain #wasDroppedForCaller() dropped for its caller}.
         */
        boolean callerHasGivenUp(long nowEpochMs) {
            long givesUpAt = callerGivesUpAtEpochMs;
            if (givesUpAt <= 0 || nowEpochMs < givesUpAt) {
                return false;
            }
            droppedForCaller.set(true);
            return true;
        }

        boolean wasDroppedForCaller() {
            return droppedForCaller.get();
        }

        /**
         * Set when the turn was refused before it ran because its ceiling went stale.
         */
        private final AtomicBoolean ceilingRefreshFailed = new AtomicBoolean(false);

        void markCeilingRefreshFailed() {
            ceilingRefreshFailed.set(true);
        }

        boolean ceilingRefreshFailed() {
            return ceilingRefreshFailed.get();
        }

        /** Set when the turn was refused before it ran because of its history. */
        private volatile boolean historyRefused;

        void markHistoryRefused() {
            historyRefused = true;
        }

        boolean historyRefused() {
            return historyRefused;
        }

        private volatile Predicate<IConversationMemory> historyRefusal = memory -> false;

        /** What {@link #refusesHistory} asks. */
        void refuseHistoryWhen(Predicate<IConversationMemory> historyRefusal) {
            this.historyRefusal = historyRefusal;
        }

        /**
         * Whether the turn may not run on the history of {@code memory}
         * ({@code InputData#getHistoryAudience}). Asked when it is about to start.
         */
        boolean refusesHistory(IConversationMemory memory) {
            if (!historyRefusal.test(memory)) {
                return false;
            }
            markHistoryRefused();
            return true;
        }

        /** Gives the capacity permit back, exactly once. */
        void returnPermit() {
            if (finished.compareAndSet(false, true)) {
                capacity.decrementAndGet();
                Map<String, Integer> reservations = admittedByConversation;
                if (reservations != null) {
                    reservations.computeIfPresent(reservedConversationId, (id, count) -> count > 1 ? count - 1 : null);
                }
            }
        }

        /**
         * Reserves {@code conversationId} for this turn in {@code reservations} until
         * the permit is returned — when the turn has run, was skipped or dropped, or
         * never got submitted; for an abandoned body still running, when that body
         * stops. {@link ConversationService#mayHaveLiveTurn} reads it, so a turn is
         * visible from its admission on: queued, past the runner's guards but not
         * registered in flight yet, and running.
         */
        void reserve(String conversationId, Map<String, Integer> reservations) {
            if (conversationId == null || reservations == null) {
                return;
            }
            reservedConversationId = conversationId;
            admittedByConversation = reservations;
            reservations.merge(conversationId, 1, Integer::sum);
        }
    }

    /** The HITL half, extracted to {@link ConversationHitlService} (R3 step 1). */
    final ConversationHitlService conversationHitlService;

    /** Turn execution, extracted to {@link ConversationStepRunner} (R3 step 2). */
    private final ConversationStepRunner conversationStepRunner;

    /**
     * Rejects new work once {@link GracefulShutdownService} has observed a shutdown
     * signal (B3). Turns already queued or in flight are drained by the shutdown
     * observer; admitting new ones during the drain would either be dropped by the
     * JVM exit or extend the drain indefinitely.
     * <p>
     * Applied on every entry point that enqueues a turn: startConversation, say,
     * sayStreaming AND resumeConversation.
     * <p>
     * A {@code null} gate means the bean was constructed outside CDI (only the
     * direct-construction unit tests do that) and never rejects.
     */
    void rejectIfShuttingDown() {
        if (gracefulShutdownService != null && gracefulShutdownService.isShuttingDown()) {
            throw new RejectedExecutionException(
                    "This node is shutting down and no longer accepts new conversation turns — retry against another node");
        }
    }

    @Override
    public ConversationResult startConversation(Environment environment, String agentId, String userId, Map<String, Context> context)
            throws AgentNotReadyException, ResourceStoreException, ResourceNotFoundException {
        return startConversation(environment, agentId, userId, context, false);
    }

    @Override
    public ConversationResult startConversation(Environment environment, String agentId, String userId, Map<String, Context> context,
                                                boolean startedByAdminSchedule)
            throws AgentNotReadyException, ResourceStoreException, ResourceNotFoundException {

        long startTime = System.nanoTime();
        checkNotNull(environment, "environment");
        checkNotNull(agentId, "agentId");
        rejectIfShuttingDown();
        if (context == null) {
            context = new LinkedHashMap<>();
        }

        ProcessingTurn startTurn = null;
        String registeredInFlight = null;
        IConversationMemory registeredMemory = null;
        try {
            // GDPR Art. 18 — processing restriction check
            userId = conversationSetup.computeAnonymousUserIdIfEmpty(userId, context.get(USER_ID));
            if (userId != null && gdprComplianceService.isProcessingRestricted(userId)) {
                throw new ProcessingRestrictedException(
                        "Processing is restricted for this user (GDPR Art. 18)");
            }

            IAgent latestAgent = agentFactory.getLatestReadyAgent(environment, agentId);
            if (latestAgent == null) {
                final String requestedAgent = agentId;
                latestAgent = awaitClusterDeployment(environment, agentId, () -> agentFactory.getLatestReadyAgent(environment, requestedAgent));
            }
            if (latestAgent == null) {
                String message = "No version of agent (agentId=%s) ready for interaction (environment=%s)!";
                message = String.format(message, agentId, environment);
                throw new AgentNotReadyException(message);
            }

            // The CONVERSATION_START turn runs inline below and can call an LLM like any
            // other turn, so it takes an in-flight permit too — before the quota slot, as
            // say() does, so a capacity refusal spends no quota. Finished in the finally.
            startTurn = admitTurn("(new conversation of agent " + agentId + ")");

            // Tenant quota — atomic slot acquisition AFTER cheap validations
            // (avoids burning quota on GDPR-restricted or agent-not-ready failures)
            QuotaCheckResult quotaCheck = tenantQuotaService.acquireConversationSlot();
            if (!quotaCheck.allowed()) {
                throw quotaCheck.accountingUnavailable()
                        // A store that could not answer is a 503, not a 429: the
                        // tenant is not over anything, and a client that backs off
                        // for a minute on the strength of a Retry-After is reacting
                        // to the wrong signal.
                        ? new QuotaAccountingUnavailableException(quotaCheck.reason())
                        : new QuotaExceededException(quotaCheck.reason());
            }

            // Decided here, at the only moment it CAN be decided: this is still the
            // request thread, so there is an authenticated caller to compare the
            // conversation's userId against. Every later turn — a say tomorrow, a HITL
            // resume next week — runs on a request that proves nothing about this
            // conversation's owner, which is why the answer is persisted below rather
            // than re-derived.
            // Captured once, here, while this is still the request thread: the same
            // identity decides the principal's provenance below AND runs the start
            // turn. Every later turn is dispatched to a pool thread through
            // ConversationStepRunner, which captures and binds the caller itself; the
            // CONVERSATION_START turn is the one that runs inline, and it used to run
            // with no caller bound at all — so ${caller:token} and every
            // CALLER_SUPPLIED connection failed closed on turn 0 with a message
            // blaming a "scheduled run".
            final boolean startWithheld = turnRunsWithheld();
            CallerIdentity startCaller = callerForTurn(startWithheld);
            ResolutionPrincipal resolutionPrincipal = deriveResolutionPrincipal(userId, startCaller, TurnOrigin.fromContext(context),
                    TurnToolCeiling.fromContext(context));
            // An A2A peer is no verified user for the document library: a conversation it
            // opens recalls no library card (and is marked below, so it never gets one).
            final boolean a2aPeer = A2AConversations.isPeerContext(context);
            // Nor is a member of a cadence run, although it starts as its creator when
            // they approved the phase before: the run reads its team's documents, nobody's
            // own.
            final boolean libraryUser = !a2aPeer && !startsForCadenceRun(context);

            IConversation conversation;
            // Bound around the call, not merely recorded after it: a behavior rule can
            // fire tool calls on the CONVERSATION_START turn, and that turn executes
            // inside startConversation before there is a memory to read anything from.
            ResolutionPrincipal previousPrincipal = currentResolutionPrincipal();
            CallerIdentity previousCaller = callerIdentityContext == null ? null : callerIdentityContext.current();
            bindResolutionPrincipal(resolutionPrincipal);
            bindCallerIdentity(startCaller);
            // The CONVERSATION_START turn runs on this thread, which can be an approved
            // tool call of another conversation starting this one: bound as a turn of
            // its own, so its requests never state that call's approval
            // (ApprovedCallScope#approvesHere).
            try (ApprovedCallScope.TurnBinding startTurnBinding = ApprovedCallScope.enterTurn(null);
                    CallerIdentityContext.WithheldBinding withheldBinding = CallerIdentityContext.withholdIf(startWithheld)) {
                conversation = latestAgent.startConversation(userId, context, createPropertiesHandler(userId,
                        latestAgent.getUserMemoryConfig(), latestAgent.isMemoryToolsEnabled(), libraryUser ? resolutionPrincipal.provenance() : null),
                        null);
            } finally {
                // Restore rather than clear — this can be a sub-agent conversation
                // started from inside a parent's pipeline turn, whose bindings must
                // survive.
                bindResolutionPrincipal(previousPrincipal);
                bindCallerIdentity(previousCaller);
            }

            var conversationMemory = conversation.getConversationMemory();
            conversationMemory.setResolutionProvenance(resolutionPrincipal.provenance());
            conversationMemory.setOrigin(resolutionPrincipal.origin());
            ConversationContinuations.recordBookingCaller(conversationMemory, startCaller, false, startedByAdminSchedule);
            CallerTokenChainPolicy.recordWithheld(conversationMemory, startWithheld);
            conversationMemory.setToolCeiling(resolutionPrincipal.toolCeiling());
            conversationMemory.setA2aPeer(a2aPeer);
            // Settle point of the CONVERSATION_START turn, which runs inline and never
            // reaches admitTurn's completion callback (an LLM greeting costs too).
            meterTurnCost(conversationMemory);
            // A behavior rule may pause on the CONVERSATION_START turn — this path
            // needs the same HITL bookkeeping as the say path (bookmark BEFORE the
            // store, then counter + timeout schedule) or a finite timeout policy
            // silently degrades to wait-forever for init pauses.
            if (conversationMemory.getConversationState() == ConversationState.AWAITING_HUMAN) {
                conversationHitlService.populateHitlTimeoutBookmark(conversationMemory);
            }
            // A CONVERSATION_START turn may ask to continue itself (a job that starts
            // with the conversation): decided before the store, armed once the
            // descriptor exists.
            decideContinuation(conversationMemory, environment);
            // Stored without its deferred long-term writes: those run once the
            // descriptor exists, since a failed descriptor discards the conversation.
            var conversationId = conversationStepRunner.storeOnly(conversationMemory, environment, true);
            // In flight from the moment the conversation has an id until its continuation
            // is armed, as every later turn is: a cancel (or an end, or an erasure) that
            // reaches the conversation in between — its descriptor makes it listable —
            // raises this turn's flag, and armIfDecided then arms nothing. Without it the
            // cancel found no turn to signal, withdrew the stored decision and reported
            // CANCELLED, and this arm inserted the schedule right after.
            if (inFlightConversations.putIfAbsent(conversationId, conversationMemory) == null) {
                registeredInFlight = conversationId;
                registeredMemory = conversationMemory;
            }
            cacheConversationState(conversationId, conversationMemory.getConversationState());
            if (conversationMemory.getConversationState() == ConversationState.AWAITING_HUMAN) {
                counterHitlPause.increment();
                commitStartPausePlan(conversationId, conversationMemory, environment);
                conversationHitlService.scheduleHitlTimeout(conversationId, conversationMemory);
            }
            var conversationUri = createURI(RESOURCE_URI, conversationId);

            try {
                createDescriptorOrDiscard(agentId, latestAgent, userId, conversationId, conversationUri,
                        groupConversationIdOf(context), conversationMemory);
            } catch (ResourceStoreException | ResourceNotFoundException | RuntimeException e) {
                // Discarded: the greeting's long-term memories go with it.
                conversationStepRunner.discardDeferredWork(conversationMemory);
                throw e;
            }
            conversationStepRunner.commitDeferredWork(conversationMemory, environment);
            // The CONVERSATION_START turn ran inline and never reaches the step runner's
            // hook; recorded once the conversation is sure to exist.
            reportHealthTurn(conversationMemory, conversationId, ConversationStepRunner.TurnWait.COMPLETED,
                    (System.nanoTime() - startTime) / 1_000_000L);
            armContinuation(conversationId, conversationMemory, environment);
            // Announced only once the conversation is final: a failed descriptor write
            // discards it again, and an observer (the email notifier) must not have
            // been told about a pause that no longer exists.
            if (conversationMemory.getConversationState() == ConversationState.AWAITING_HUMAN) {
                firePauseCommitted(conversationId, conversationMemory);
            }

            return new ConversationResult(conversationId, conversationUri);
        } catch (AgentNotReadyException e) {
            throw e;
        } catch (ServiceException | InstantiationException | LifecycleException | IllegalAccessException e) {
            contextLogger.setLoggingContext(contextLogger.createLoggingContext(environment, agentId, null, userId));
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new ResourceStoreException(e.getLocalizedMessage(), e);
        } finally {
            if (registeredInFlight != null) {
                inFlightConversations.remove(registeredInFlight, registeredMemory);
            }
            releaseTurn(startTurn);
            recordMetrics(timerConversationStart, counterConversationStart, startTime);
        }
    }

    /**
     * Binds a pause raised by the CONVERSATION_START turn to the conversation it
     * was just stored as.
     * <p>
     * The pause bookmark is written before the first store, and the plan hash in it
     * covers the conversation id, which only that store creates. Hashed without the
     * id, the pause could never be decided: every approve, reject and timeout
     * re-derives the hash from the loaded conversation, gets another value and is
     * refused as "plan changed". So the hash is committed again with the id and the
     * document written a second time, before the timeout is armed and before anyone
     * is told the conversation exists.
     * <p>
     * If that write does not land, the conversation is discarded and the start
     * fails: a pause nobody can decide is worse than no conversation.
     */
    private void commitStartPausePlan(String conversationId, IConversationMemory conversationMemory, Environment environment)
            throws ResourceStoreException {
        boolean stored;
        try {
            HitlPlanHash.commit(conversationMemory, conversationId);
            stored = conversationStepRunner.storeStartPause(conversationId, conversationMemory, environment);
        } catch (ResourceStoreException | RuntimeException e) {
            discardUnboundStartPause(conversationId, conversationMemory);
            throw e;
        }
        if (!stored) {
            discardUnboundStartPause(conversationId, conversationMemory);
            throw new ResourceStoreException(
                    "Could not bind the approval raised by the first turn to its conversation: the stored conversation changed in between");
        }
    }

    private void discardUnboundStartPause(String conversationId, IConversationMemory conversationMemory) {
        LOGGER.errorf("Could not store the plan hash of the pause on the first turn of conversation %s — discarding the conversation",
                sanitize(conversationId));
        // The greeting's long-term memories go with it, as when the descriptor fails.
        conversationStepRunner.discardDeferredWork(conversationMemory);
        try {
            conversationMemoryStore.deleteConversationMemorySnapshot(conversationId);
            conversationStateCache.remove(conversationId);
        } catch (Exception cleanupFailure) {
            LOGGER.errorf(cleanupFailure, "Could not discard conversation %s after its first-turn pause could not be bound",
                    sanitize(conversationId));
        }
    }

    /**
     * Writes the new conversation's descriptor, and removes the just-stored memory
     * again if that fails.
     * <p>
     * The descriptor is where the conversation's owner is recorded, and it can only
     * be written after the memory is stored (the store assigns the id). If it
     * failed, the caller got an error but the snapshot stayed behind with no owner
     * on record: a conversation nobody could be checked against. Discarding it
     * keeps "every conversation has a descriptor" true, which is what
     * {@code ConversationAccessGuard} relies on to deny everyone but admins access
     * to a conversation without one.
     */
    private void createDescriptorOrDiscard(String agentId, IAgent latestAgent, String userId, String conversationId, URI conversationUri,
                                           String groupConversationId, IConversationMemory memory)
            throws ResourceStoreException, ResourceNotFoundException {
        try {
            if (conversationContinuations != null && conversationContinuations.descriptorWindowClosed(memory)) {
                // The recovery sweep drops a decision whose descriptor has not appeared
                // within DESCRIPTOR_WAIT_LIMIT. A start that stalled for half of that
                // publishes nothing any more: published after the drop, and stopped before
                // its own arm, it would leave a job nothing can recover. Discarded instead.
                throw new ResourceStoreException("The start of conversation " + conversationId
                        + " stalled too long before its descriptor was written; its continuation decision has expired");
            }
            conversationSetup.createConversationDescriptor(agentId, latestAgent, userId, conversationId, conversationUri,
                    groupConversationId);
        } catch (ResourceStoreException | ResourceNotFoundException | RuntimeException e) {
            LOGGER.errorf("Could not write the descriptor of new conversation %s — discarding its memory: %s",
                    sanitize(conversationId), e.getMessage());
            try {
                // A pause on the CONVERSATION_START turn armed a timeout already.
                conversationHitlService.deleteHitlTimeoutSchedule(conversationId);
                conversationMemoryStore.deleteConversationMemorySnapshot(conversationId);
                conversationStateCache.remove(conversationId);
            } catch (Exception cleanupFailure) {
                LOGGER.errorf(cleanupFailure, "Could not discard the memory of conversation %s after its descriptor failed",
                        sanitize(conversationId));
            }
            throw e;
        }
    }

    /**
     * The group conversation a member's conversation is started for, from its start
     * context; {@code null} for a conversation of its own. Only a listing hint (the
     * owner's own chats leave member threads out), so a caller who sets the key on
     * a conversation of their own only hides it from their own sidebar.
     */
    static String groupConversationIdOf(Map<String, Context> context) {
        Context value = context == null ? null : context.get(GROUP_CONVERSATION_ID);
        if (value == null || !(value.getValue() instanceof String id) || id.isBlank()) {
            return null;
        }
        return id;
    }

    /**
     * Announces a pause that is now durable ({@link HitlPauseCommittedEvent}) to
     * asynchronous observers — the HITL email notifier today. Called at each place
     * a pause is committed, after the commit; never throws, since the pause is
     * already persisted and an observer's trouble is not the turn's.
     */
    void firePauseCommitted(String conversationId, IConversationMemory memory) {
        if (hitlPauseCommittedEvent == null) {
            return;
        }
        try {
            String pauseId = HitlDecision.pauseIdOf(memory.getHitlPausedAt());
            if (pauseId == null) {
                return; // no bookmark time: nothing an observer could match against
            }
            hitlPauseCommittedEvent.fireAsync(new HitlPauseCommittedEvent(conversationId, pauseId));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not announce the committed pause of conversation %s: %s", sanitize(conversationId), e.getMessage());
        }
    }

    @Override
    public String erasureStepName() {
        return "inFlightConversations";
    }

    // ─── Cluster control (eddi.messaging.type=nats) ───

    /**
     * Cluster mode: the lease manager (who runs a conversation's turn) and the node
     * RPC that reaches that node. Field-injected so the many tests that build this
     * service with {@code new} keep the single-node behaviour (both null).
     */
    @Inject
    IConversationLeaseManager leaseManager;

    @Inject
    IClusterRpc clusterRpc;

    @Inject
    Instance<IAgentDeploymentManagement> deploymentManagement;

    /**
     * Renders {@code hitlConfig.approvalContext} at pause commit. Field-injected
     * for the same reason as above: {@code null} in unit tests that build the
     * service by hand, where no context is rendered.
     */
    @Inject
    Instance<ApprovalContextRenderer> approvalContextRenderer;

    /**
     * The documents settings, for the library's identity rule. Field-injected:
     * {@code null} in unit tests that build the service by hand, where a
     * self-asserted user has no library.
     */
    @Inject
    Instance<DocumentSettings> documentSettings;

    private boolean librarySelfAssertedAllowed() {
        return documentSettings != null && documentSettings.isResolvable() && documentSettings.get().libraryAllowSelfAsserted();
    }

    /** The approval-context renderer, or {@code null} when none is available. */
    ApprovalContextRenderer approvalContextRenderer() {
        return approvalContextRenderer != null && approvalContextRenderer.isResolvable() ? approvalContextRenderer.get() : null;
    }

    /**
     * The alert hook: a turn that ended badly (see
     * {@code ConversationStepRunner#reportTurnOutcome}). Observed synchronously by
     * {@code AlertDispatcher}, which only enqueues. {@code null} in unit tests that
     * build the service by hand.
     */
    @Inject
    Event<TurnOutcome> turnOutcomeEvent;

    /**
     * The OUTPUT_MATCH half of the alert hook, for turns that finished cleanly;
     * {@code null} in unit tests that build the service by hand.
     */
    @Inject
    OutputMatchHook outputMatchHook;

    /**
     * Agent Health: records every turn on its own worker; {@code null} in unit
     * tests that build the service by hand.
     */
    @Inject
    HealthTurnRecorder healthTurnRecorder;

    /** How long a request waits for an agent another node has just deployed. */
    static final Duration CLUSTER_DEPLOY_WAIT = Duration.ofSeconds(15);

    /** A resolution step that may throw, for {@link #awaitClusterDeployment}. */
    @FunctionalInterface
    interface AgentLookup<T> {
        T find() throws Exception;
    }

    /**
     * Cluster mode: the agent is not deployed on THIS node yet, though another node
     * has just deployed it — this node's sweep has not caught up. Deploys it here
     * on demand and waits (bounded) instead of answering 404. Single node: null at
     * once.
     */
    <T> T awaitClusterDeployment(Environment environment, String agentId, AgentLookup<T> lookup) {
        if (deploymentManagement == null || !deploymentManagement.isResolvable() || leaseManager == null || !leaseManager.isClustered()) {
            return null;
        }
        try {
            return deploymentManagement.get().awaitClusterDeployment(environment, agentId, () -> {
                try {
                    return lookup.find();
                } catch (Exception e) {
                    return null;
                }
            }, CLUSTER_DEPLOY_WAIT);
        } catch (RuntimeException e) {
            // The deployment store could not be read (or the deploy failed): the caller's
            // own not-ready handling answers, as it does when nothing is deployed.
            LOGGER.warnf("On-demand deployment of agent %s failed: %s", sanitize(agentId), e.getMessage());
            return null;
        }
    }

    /**
     * Signals the turn of {@code conversationId} running on THIS node, if any — the
     * cooperative flag the pipeline checks at task boundaries.
     *
     * @return true when a running turn was signalled
     */
    @Override
    public boolean signalLocalInFlight(String conversationId) {
        var inFlightMemory = conversationId == null ? null : inFlightConversations.get(conversationId);
        if (inFlightMemory == null) {
            return false;
        }
        inFlightMemory.setCancelled(true);
        return true;
    }

    /**
     * How long a cancel waits for a turn it signalled to finish storing its
     * continuation decision ({@link #awaitContinuationCommit}). Below the cluster
     * RPC timeout ({@code eddi.nats.request-timeout}, 2 s), since a cancel from
     * another node waits on the turn's node.
     */
    static final long CONTINUATION_COMMIT_WAIT_MS = 1_000L;

    /**
     * What signalling a running turn for a cancel found: whether a turn was
     * signalled, and whether it was then past the window between its continuation
     * decision and its write ({@link #awaitContinuationCommit}).
     */
    record InFlightSignal(boolean signalled, boolean settled) {
        /** Nothing runs there (or no node holds the conversation). */
        static final InFlightSignal NONE = new InFlightSignal(false, true);
        /**
         * A node holds the conversation but did not answer: whether a turn runs there,
         * and whether it is past its continuation write, is unknown.
         */
        static final InFlightSignal UNANSWERED = new InFlightSignal(false, false);
    }

    /**
     * For a cancel that raised the flag of {@code memory}'s turn and is about to
     * withdraw its continuation: waits until that turn is not between its
     * continuation decision and the write that stores it — so the decision is
     * either never taken (the turn sees the flag) or stored by the time the
     * withdrawal looks for it. Without this, a cancel that landed in that window
     * found nothing stored, answered {@code CANCELLED}, and the decision was stored
     * right after: only the turn's own post-commit clear stood between it and the
     * recovery sweep, and a clear that failed or a node that stopped first left it
     * to be armed.
     *
     * @return whether the turn is past that window (or was never in it);
     *         {@code false} when it did not get there within
     *         {@link #CONTINUATION_COMMIT_WAIT_MS}, and the withdrawal may miss its
     *         decision
     */
    static boolean awaitContinuationCommit(IConversationMemory memory) {
        Lock lock = memory == null ? null : memory.continuationCommitLock();
        if (lock == null) {
            return true;
        }
        try {
            if (!lock.tryLock(CONTINUATION_COMMIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        lock.unlock();
        return true;
    }

    /**
     * {@link #signalLocalInFlight(String)} for a cancel that withdraws the
     * conversation's continuation afterwards: raises the flag, then waits for the
     * turn's continuation write ({@link #awaitContinuationCommit}). The handler of
     * another node's cancel.
     */
    InFlightSignal signalLocalInFlightForCancel(String conversationId) {
        var inFlightMemory = conversationId == null ? null : inFlightConversations.get(conversationId);
        if (inFlightMemory == null) {
            return InFlightSignal.NONE;
        }
        inFlightMemory.setCancelled(true);
        return new InFlightSignal(true, awaitContinuationCommit(inFlightMemory));
    }

    /**
     * {@link #signalLocalInFlight(String)} for one turn only: {@code turn} is the
     * memory the turn reported through {@code onTurnBound} (every turn loads its
     * own), so a later turn of the conversation is never signalled.
     */
    @Override
    public boolean signalLocalTurn(String conversationId, Object turn) {
        var inFlightMemory = conversationId == null || turn == null ? null : inFlightConversations.get(conversationId);
        if (inFlightMemory == null || inFlightMemory != turn) {
            return false;
        }
        inFlightMemory.setCancelled(true);
        return true;
    }

    @Override
    public CancelOutcome cancelLocalTurn(String conversationId, Object turn, String cancelledBy) throws ResourceStoreException {
        return conversationHitlService.cancelLocalTurn(conversationId, turn, cancelledBy);
    }

    /**
     * Cluster mode: when the conversation's turn runs on ANOTHER node (it holds the
     * lease), asks that node to signal it. Single node: always false.
     *
     * @return true when the executing node confirmed it signalled a running turn
     */
    boolean signalRemoteInFlight(String conversationId) {
        return signalRemoteInFlightForCancel(conversationId).signalled();
    }

    /**
     * {@link #signalRemoteInFlight(String)}, telling whether the signalled turn was
     * then past its continuation write ({@link #signalLocalInFlightForCancel} on
     * that node). A node that does not say so (one from before the wait existed)
     * counts as settled, as it did before.
     */
    InFlightSignal signalRemoteInFlightForCancel(String conversationId) {
        if (leaseManager == null || clusterRpc == null || !leaseManager.isClustered() || !clusterRpc.isClustered()) {
            return InFlightSignal.NONE;
        }
        var holder = leaseManager.peek(conversationId);
        if (holder.isEmpty()) {
            return InFlightSignal.NONE;
        }
        var reply = clusterRpc.call(holder.get().node(), IClusterRpc.CONVERSATION_CANCEL, Map.of("conversationId", conversationId));
        if (reply.isEmpty()) {
            // The node holding the conversation did not answer: a turn may be running
            // there and about to store a continuation it decided. Neither signalled nor
            // settled — the cancel does not confirm what it cannot see.
            LOGGER.warnf("The node %s holding conversation %s did not answer the cancel signal", holder.get().node(),
                    sanitize(conversationId));
            return InFlightSignal.UNANSWERED;
        }
        boolean signalled = reply.map(r -> Boolean.TRUE.equals(r.get("signalled"))).orElse(false);
        if (!signalled) {
            return InFlightSignal.NONE;
        }
        boolean settled = reply.map(r -> !Boolean.FALSE.equals(r.get("settled"))).orElse(true);
        LOGGER.infof("Signalled the turn of conversation %s running on node %s", sanitize(conversationId), holder.get().node());
        return new InFlightSignal(true, settled);
    }

    /**
     * GDPR stop on behalf of another node: the erased user arrives as a hash, so
     * the user id never travels between nodes.
     */
    @Override
    public int stopInFlightWorkByHash(String userIdHash) {
        if (userIdHash == null) {
            return 0;
        }
        int signalled = 0;
        for (IConversationMemory memory : inFlightConversations.values()) {
            if (memory.getUserId() != null && userIdHash.equals(KvKeys.sha256(memory.getUserId()))) {
                memory.setCancelled(true);
                signalled++;
            }
        }
        return signalled;
    }

    /**
     * GDPR erasure: signals every turn running on this node for {@code userId} to
     * stop, through the same cooperative flag {@link #cancelConversation} sets. A
     * cancelled turn skips its longTerm write-back to user memory
     * ({@code Conversation.isTurnDiscarded}) and its snapshot is discarded. The
     * audit entries it still flushes while unwinding are pseudonymised by the
     * ledger ({@code AuditLedgerService.markUserErased}). Matched on the live
     * memory's user, not on a stored lookup, so a turn whose conversation the
     * cascade has not reached yet — or one started a moment ago — is caught too.
     */
    @Override
    public int stopInFlightWork(String userId) {
        if (userId == null) {
            return 0;
        }
        int signalled = 0;
        for (IConversationMemory memory : inFlightConversations.values()) {
            if (userId.equals(memory.getUserId())) {
                memory.setCancelled(true);
                signalled++;
            }
        }
        return signalled;
    }

    @Override
    public void markA2aPeer(String conversationId) {
        conversationMemoryStore.markA2aPeer(conversationId);
    }

    @Override
    public boolean isA2aPeer(String conversationId) {
        return conversationMemoryStore.isA2aPeer(conversationId);
    }

    @Override
    public void endConversation(String conversationId) {
        // Default actor for callers that cannot attribute (background/scheduled
        // cleanup, private group-member teardown). REST/admin callers pass an actor
        // via the overload so a pause-terminating end is attributable in the audit
        // trail (G4).
        endConversation(conversationId, "system:end");
    }

    @Override
    public void endConversation(String conversationId, String endedBy) {
        endConversation(conversationId, endedBy, null);
    }

    @Override
    public void endConversation(String conversationId, String endedBy, String endReason) {
        // Registered before the in-flight turn is signalled, closed once the end is
        // over. A cancelled turn that settles in between, while the store does not say
        // ENDED yet, hands its live memory to this end instead of tearing anything
        // down itself (ConversationStepRunner.tearDownSubAgentsIfEnded): the end may
        // still fail before ENDED is stored, and the conversation would then stay open
        // without the sub-agents it created. Torn down here only once ENDED is stored.
        EndUnderWay end = new EndUnderWay();
        endingConversations.put(conversationId, end);
        try {
            endConversationMarked(conversationId, endedBy, endReason, end);
        } finally {
            endingConversations.remove(conversationId, end);
            List<IConversationMemory> handedOver = end.close();
            if (end.endedStored()) {
                for (IConversationMemory memory : handedOver) {
                    try {
                        tearDownStandaloneSubAgents(conversationId, memory);
                    } catch (RuntimeException e) {
                        LOGGER.warnf("Could not tear down the sub-agents of ended conversation %s: %s", sanitize(conversationId),
                                e.getMessage());
                    }
                }
            }
        }
    }

    /**
     * An end running on this node: the live memories of the turns it cancelled that
     * settled before it stored {@code ENDED}, and whether it did.
     */
    static final class EndUnderWay {
        private final List<IConversationMemory> handedOver = new ArrayList<>();
        private boolean closed;
        private volatile boolean endedStored;

        /** @return {@code false} once the end is over: the caller decides itself */
        synchronized boolean handOver(IConversationMemory memory) {
            if (closed) {
                return false;
            }
            handedOver.add(memory);
            return true;
        }

        synchronized List<IConversationMemory> close() {
            closed = true;
            return List.copyOf(handedOver);
        }

        void markEndedStored() {
            endedStored = true;
        }

        boolean endedStored() {
            return endedStored;
        }
    }

    /**
     * The conversations this node is ending right now — see
     * {@link #endConversation(String, String, String)}.
     */
    private final Map<String, EndUnderWay> endingConversations = new ConcurrentHashMap<>();

    /** Whether this node is ending {@code conversationId} at this moment. */
    boolean isEnding(String conversationId) {
        return conversationId != null && endingConversations.containsKey(conversationId);
    }

    /**
     * Hands a cancelled turn's live memory to the end this node is running for
     * {@code conversationId}, which tears its sub-agents down once {@code ENDED} is
     * stored — and not at all when the end fails before that.
     *
     * @return {@code false} when no end is under way here (or it is already over):
     *         the turn reads the stored state itself
     */
    boolean handOverToEnd(String conversationId, IConversationMemory memory) {
        EndUnderWay end = conversationId == null ? null : endingConversations.get(conversationId);
        return end != null && end.handOver(memory);
    }

    private void endConversationMarked(String conversationId, String endedBy, String endReason, EndUnderWay end) {
        long startTime = System.nanoTime();
        // Signal any in-flight resume on this pod (mirrors cancelConversation): a
        // resume that already passed the AWAITING_HUMAN->IN_PROGRESS CAS would
        // otherwise finish and persist its snapshot back over the terminal ENDED
        // state. Setting the cooperative-cancel flag makes the resume's onComplete
        // skip persistence, so ENDED wins.
        var inFlightMemory = inFlightConversations.get(conversationId);
        if (inFlightMemory != null) {
            inFlightMemory.setCancelled(true);
            LOGGER.infof("Signalled in-flight resume to abort — conversation %s is being ended", sanitize(conversationId));
        } else {
            // Cluster mode: the turn may be running on the node that holds the lease.
            // Its sub-agents are not torn down there before ENDED is stored; this end's
            // own cleanup below finds them by their dynamicOrigin.
            signalRemoteInFlight(conversationId);
        }
        // Ending a PAUSED conversation terminally resolves its pending approval:
        // disarm the timeout schedule (a stale fire would log spurious errors and
        // leave a dead schedule row forever) and clear the persisted bookmark.
        //
        // The state ENDED replaced, read in the same write: a separate read before the
        // write cost a round trip and left a window in which a pause could commit
        // unseen, skipping the clean-up below.
        ConversationState previousState = conversationMemoryStore.swapConversationState(conversationId, ConversationState.ENDED);
        cacheConversationState(conversationId, ConversationState.ENDED);
        end.markEndedStored();
        if (endReason != null) {
            try {
                conversationMemoryStore.setConversationEndReason(conversationId, endReason);
            } catch (RuntimeException e) {
                LOGGER.warnf("Conversation %s ended, but its end reason '%s' could not be recorded: %s",
                        sanitize(conversationId), sanitize(endReason), e.getMessage());
            }
        }
        // Disarm the timeout UNCONDITIONALLY (idempotent, no-ops when absent): a resume
        // in flight may have already flipped AWAITING_HUMAN->IN_PROGRESS and deferred
        // its own schedule delete, so gating this on AWAITING_HUMAN would miss that
        // window and leave a stale one-shot timer armed against the now-ended
        // conversation.
        conversationHitlService.deleteHitlTimeoutSchedule(conversationId);
        // An ended conversation runs no more turns: withdraw a pending continuation
        // (its fire would refuse an ENDED conversation anyway; this is the prompt
        // stop).
        disarmContinuationsOfEnded(conversationId);
        if (previousState == ConversationState.AWAITING_HUMAN) {
            // G4: an end that terminates a pending approval is an oversight decision
            // too — audit it with the actor (EU AI Act; parity with cancel) so every
            // pause-terminating path is attributed. G5: notify channel observers
            // (Slack, …) with a null verdict + terminal snapshot so the originating
            // surface can render the outcome (mirrors cancel/timeout).
            conversationHitlService.auditHitlCancellation(conversationId, null, endedBy);
            conversationHitlService.fireHitlResumeCompletedTerminal(conversationId, endedBy);
            try {
                conversationMemoryStore.clearHitlBookmark(conversationId);
            } catch (Exception e) {
                LOGGER.warnf("Failed to clear HITL bookmark while ending %s: %s", conversationId, e.getMessage());
            }
            LOGGER.warnf("Conversation %s was ended by %s while awaiting human approval — the pending approval is terminated",
                    conversationId, endedBy);
        }
        tearDownStandaloneSubAgents(conversationId);
        recordMetrics(timerConversationEnd, counterConversationEnd, startTime);
    }

    /** How often a conditional end retries a compare-and-set that lost a race. */
    static final int CONDITIONAL_END_ATTEMPTS = 5;

    @Override
    public boolean endConversationUnlessAwaitingHuman(String conversationId, String endedBy, String endReason) {
        long startTime = System.nanoTime();
        for (int attempt = 0; attempt < CONDITIONAL_END_ATTEMPTS; attempt++) {
            // From the primary, state and pause bookmark in one read: the write below is
            // decided there, and a lagging secondary that still said READY while the
            // primary held ERROR used to make a missed write look like a pending approval
            // (the conversation was reported skipped and stayed open).
            IConversationMemoryStore.StateAndPause observed = conversationMemoryStore.getStateAndPauseFromPrimary(conversationId);
            ConversationState current = observed == null ? null : observed.state();
            if (current == null || current == ConversationState.ENDED || current == ConversationState.AWAITING_HUMAN) {
                return false;
            }
            if (observed.paused()) {
                // A pause bookmark without AWAITING_HUMAN: a resume in flight, or one that
                // crashed. The approval is still pending.
                return false;
            }
            boolean ended;
            try {
                // The arbiter: lands only while the state is still the one just read and no
                // pause bookmark is set, so a pause written in between makes it miss, and the
                // next pass reads what changed.
                ended = conversationMemoryStore.endIfStateAndNotPaused(conversationId, current);
            } catch (ResourceStoreException e) {
                throw new IllegalStateException("Could not end conversation " + conversationId, e);
            }
            if (!ended) {
                continue;
            }
            cacheConversationState(conversationId, ConversationState.ENDED);
            // Only now, once the end has won: signalling a turn that went on to pause
            // would make it discard a pause that is the stored state.
            var inFlightMemory = inFlightConversations.get(conversationId);
            if (inFlightMemory != null) {
                inFlightMemory.setCancelled(true);
            } else {
                signalRemoteInFlight(conversationId);
            }
            if (endReason != null) {
                try {
                    conversationMemoryStore.setConversationEndReason(conversationId, endReason);
                } catch (RuntimeException e) {
                    LOGGER.warnf("Conversation %s ended, but its end reason '%s' could not be recorded: %s",
                            sanitize(conversationId), sanitize(endReason), e.getMessage());
                }
            }
            // As endConversation: a resume that flipped AWAITING_HUMAN to IN_PROGRESS
            // before
            // this end may have deferred its own timeout delete.
            conversationHitlService.deleteHitlTimeoutSchedule(conversationId);
            disarmContinuationsOfEnded(conversationId);
            // As endConversation: once ENDED is stored, its standalone sub-agents go with
            // it. A READY conversation has no turn whose completion would do it. Never on
            // the paths above that leave the conversation open.
            try {
                tearDownStandaloneSubAgents(conversationId);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not tear down the sub-agents of ended conversation %s: %s", sanitize(conversationId), e.getMessage());
            }
            recordMetrics(timerConversationEnd, counterConversationEnd, startTime);
            return true;
        }
        conversationStepRunner.refreshCachedState(conversationId);
        throw new IllegalStateException("Conversation " + conversationId + " changed state " + CONDITIONAL_END_ATTEMPTS
                + " times while being ended; not ended");
    }

    /**
     * Sub-agents {@code create_sub_agent} deployed in this conversation outside a
     * group discussion, and did not retain, are torn down once it ends — see
     * {@link StandaloneDynamicAgents}. Optional, so a hand-built service has none.
     */
    @Inject
    Instance<StandaloneDynamicAgents> standaloneDynamicAgents;

    /**
     * The HITL crash recovery, for its re-arm of a pause another writer restored
     * while a resume of it ran. Looked up lazily: the recovery depends on this
     * service. Field-injected; null in tests built with {@code new}.
     */
    @Inject
    Instance<HitlCrashRecoveryObserver> hitlCrashRecoveryObserver;

    /**
     * The HITL tool journal, whose entries of a pause start their retention once
     * the resume of that pause is stored. Field-injected; null in tests built with
     * {@code new}.
     */
    @Inject
    Instance<IHitlToolJournalStore> hitlToolJournalStore;

    HitlCrashRecoveryObserver hitlCrashRecovery() {
        return hitlCrashRecoveryObserver != null && hitlCrashRecoveryObserver.isResolvable() ? hitlCrashRecoveryObserver.get() : null;
    }

    void tearDownStandaloneSubAgents(String conversationId) {
        if (standaloneDynamicAgents != null && standaloneDynamicAgents.isResolvable()) {
            standaloneDynamicAgents.get().cleanup(conversationId);
        }
    }

    /**
     * As {@link #tearDownStandaloneSubAgents(String)}, from the live memory of the
     * turn that ended it.
     */
    void tearDownStandaloneSubAgents(String conversationId, IConversationMemory memory) {
        if (standaloneDynamicAgents != null && standaloneDynamicAgents.isResolvable()) {
            standaloneDynamicAgents.get().cleanup(conversationId, memory);
        }
    }

    /**
     * After a turn or a resumed turn has committed {@code ENDED}: tears down the
     * standalone sub-agents its live memory names, then those found by their
     * {@code dynamicOrigin} — an earlier turn that was cancelled and never stored
     * may have created one that only its discarded memory named. Run after the
     * caller has its answer, never for a write that failed, a cancelled resume or a
     * re-pause. Failures are logged, not thrown: the end is already stored.
     * <p>
     * The turn's deadline does not skip the remaining agents: this runs in the
     * completion callback the turn watchdog governs, and once the deadline passes
     * the watchdog interrupts the thread, after which every sub-agent lease wait
     * gives up at once. So a pending interrupt is cleared for the teardown and set
     * again afterwards, and one that arrives during it costs one more pass by
     * {@code dynamicOrigin}, which finds what the interrupted pass skipped. One
     * interrupt is covered, as the watchdog sends one; a teardown that still fails
     * leaves its agent deployed for the purge's cleanup, as any skipped one is.
     */
    void tearDownSubAgentsOfCommittedEnd(String conversationId, IConversationMemory memory) {
        boolean interrupted = Thread.interrupted();
        try {
            try {
                tearDownStandaloneSubAgents(conversationId, memory);
                tearDownStandaloneSubAgents(conversationId);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not tear down the sub-agents of ended conversation %s: %s", sanitize(conversationId), e.getMessage());
            }
            if (Thread.interrupted()) {
                interrupted = true;
                try {
                    tearDownStandaloneSubAgents(conversationId);
                } catch (RuntimeException e) {
                    LOGGER.warnf("Could not tear down the sub-agents of ended conversation %s: %s", sanitize(conversationId), e.getMessage());
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Whether a standalone conversation is confirmed over for its sub-agents:
     * stored {@code ENDED}, or gone (no state and no snapshot). {@code false} when
     * the store cannot answer, and when there is no standalone cleanup at all.
     */
    boolean standaloneConversationEndedOrGone(String conversationId) {
        return standaloneDynamicAgents != null && standaloneDynamicAgents.isResolvable()
                && standaloneDynamicAgents.get().isEndedOrGone(conversationId);
    }

    /**
     * Environment-qualified twin of {@link #getConversationState(String)}; internal
     * and tests only.
     */
    ConversationState getConversationState(Environment environment, String conversationId) {
        checkNotNull(environment, "environment");
        return getConversationState(conversationId);
    }

    SimpleConversationMemorySnapshot readConversation(Environment environment, String agentId, String conversationId, Boolean returnDetailed,
                                                      Boolean returnCurrentStepOnly, List<String> returningFields)
            throws AgentMismatchException, ResourceStoreException, ResourceNotFoundException {

        long startTime = System.nanoTime();
        validateParams(environment, agentId, conversationId);
        Map<String, String> loggingContext = contextLogger.createLoggingContext(environment, agentId, conversationId, null);
        contextLogger.setLoggingContext(loggingContext);

        try {
            // The current step needs no history: read only the tail (see the
            // conversationId-only readConversation below).
            var tail = Boolean.TRUE.equals(returnCurrentStepOnly) ? requireTail(conversationId) : null;
            var conversationMemorySnapshot = tail != null ? tail.snapshot() : requireSnapshot(conversationId);
            loggingContext.put(USER_ID, conversationMemorySnapshot.getUserId());
            contextLogger.setLoggingContext(loggingContext);

            if (!agentId.equals(conversationMemorySnapshot.getAgentId())) {
                String message = "conversationId: '%s' does not belong to Agent with conversationId: '%s'. "
                        + "(provided agentId='%s', agentId in ConversationMemory='%s')";
                message = String.format(message, conversationId, agentId, agentId, conversationMemorySnapshot.getAgentId());
                throw new AgentMismatchException(message);
            }

            return tail != null
                    ? convertSimpleConversationMemorySnapshot(tail, returnDetailed, returningFields)
                    : convertSimpleConversationMemorySnapshot(conversationMemorySnapshot, returnDetailed, returnCurrentStepOnly, returningFields);
        } finally {
            recordMetrics(timerConversationLoad, counterConversationLoad, startTime);
        }
    }

    @Override
    public ConversationLogResult readConversationLog(String conversationId, String outputType, Integer logSize)
            throws ResourceStoreException, ResourceNotFoundException {

        var memorySnapshot = requireSnapshot(conversationId);
        var conversationLog = new ConversationLogGenerator(memorySnapshot).generate(logSize != null ? logSize : -1);
        // Null-safe: the REST layer hands an empty "?outputType=" through as null
        // (Quarkus treats it like an absent parameter but skips the @DefaultValue),
        // and lowercasing first turned that into a 500.
        outputType = outputType == null ? "" : outputType.trim().toLowerCase(Locale.ROOT);

        if (outputType.isEmpty() || outputType.equals("string") || outputType.equals("text")) {
            return new ConversationLogResult(conversationLog.toString(), TEXT_PLAIN);
        } else {
            return new ConversationLogResult(conversationLog.toObject(), APPLICATION_JSON);
        }
    }

    /**
     * Sets this turn's deadline on the memory: the agent's {@code turnDeadlineMs}
     * capped by the caller's header, counted from the request's arrival. Always
     * assigns — a memory reused across turns must not carry the previous turn's
     * deadline, nor keep one the next request does not ask for.
     */
    static void applyTurnDeadline(IConversationMemory memory, IAgent agent, InputData inputData, Clock clock, long arrivalEpochMs) {
        memory.setTurnDeadline(TurnDeadline.forTurn(clock, arrivalEpochMs, agent.getTurnDeadlineMs(), agent.getTurnDeadlineReserveMs(),
                inputData != null ? inputData.getRequestedTurnDeadlineMs() : null));
    }

    /**
     * Charge the current step's not-yet-metered priced spend to the tenant. Runs
     * from the completion callback, before the turn is persisted, so the step's
     * {@code audit:metered_cost} marker is stored with the cost it describes. Never
     * throws.
     */
    void meterTurnCost(IConversationMemory memory) {
        if (turnCostMeter != null) {
            turnCostMeter.meterSettledStep(memory);
        }
    }

    /**
     * What a finished turn tells its caller and its own step: the {@code error}
     * object when it failed, or the idempotency record when it settled.
     * <p>
     * The record is written to the step BEFORE the turn is persisted (this runs
     * from the pipeline's completion callback, the persist follows), so the key is
     * durable with the answer it belongs to. A failed turn is deliberately not
     * recorded: its caller is told to retry, and the retry must run again.
     */
    void recordTurnOutcome(IConversationMemory memory, SimpleConversationMemorySnapshot snapshot, InputData inputData) {
        if (snapshot.getConversationState() == ConversationState.ERROR) {
            snapshot.setError(turnErrorOf(memory));
            return;
        }
        String key = inputData != null ? inputData.getIdempotencyKey() : null;
        if (memory.getCurrentStep() != null && TurnIdempotencyService.isReplayable(snapshot)) {
            if (key != null) {
                memory.getCurrentStep().storeData(new Data<>(TurnIdempotencyService.STEP_KEY, key));
            }
            // Same moment, same rule: a continuation turn that settled is marked with its
            // number, so a re-delivered continuation finds it and does not run again.
            ConversationContinuations.recordContinuationTurn(memory.getCurrentStep(), inputData);
        }
    }

    /**
     * Before a settled turn is persisted: whether it asked to continue and may (see
     * {@link ConversationContinuations#decide}). The outcome is written to the
     * step, so it is stored with the turn. Never throws.
     */
    void decideContinuation(IConversationMemory memory, Environment environment) {
        if (conversationContinuations == null) {
            return;
        }
        try {
            conversationContinuations.decide(memory, environment);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not decide the continuation of conversation %s: %s", sanitize(memory.getConversationId()),
                    e.getMessage());
        }
    }

    /**
     * Records, while the turn's caller is still bound, whether an administrator
     * acting in their own conversation drove it, or no person did in a conversation
     * no person owns — what a continuation this turn arms carries as
     * {@code bookedByAdmin}
     * ({@code ConversationContinuations#recordBookingCaller}). Runs inside the
     * identity-bound execution: the arm itself runs from the completion callback,
     * where the binding has already been restored. Records there too whether the
     * turn ran withheld, for what continues it later. Never throws.
     */
    void recordBookingCaller(IConversationMemory memory, InputData inputData) {
        CallerTokenChainPolicy.recordWithheld(memory, CallerIdentityContext.isCredentialsWithheld());
        if (callerIdentityContext != null) {
            ConversationContinuations.recordBookingCaller(memory, callerIdentityContext.current(),
                    inputData != null && inputData.getContinuationNumber() != null, inputData != null && inputData.isStartedByAdminSchedule());
        }
    }

    /**
     * A turn that failed can be rerun, so its step says how it ran too. A turn
     * refused before it started has no step of its own to mark.
     */
    private static void recordWithheldOfFailedTurn(IConversationMemory memory, Exception failure) {
        if (failure instanceof LifecycleException) {
            CallerTokenChainPolicy.recordWithheld(memory, CallerIdentityContext.isCredentialsWithheld());
        }
    }

    /**
     * Whether a rerun of the memory's current step runs with credentials withheld:
     * the step's input was written for a turn that ran that way, whoever asks for
     * the rerun.
     */
    private boolean rerunRunsWithheld(IConversationMemory memory) {
        return callerTokenChainPolicy != null && callerTokenChainPolicy.isActive() && CallerTokenChainPolicy.ranWithheld(memory);
    }

    /**
     * Runs the current step again, on this thread, withheld as a resume of it would
     * be ({@link #rerunRunsWithheld}).
     */
    private void rerunStep(IConversation conversation, IConversationMemory memory, InputData inputData) throws Exception {
        Callable<Void> rerun = () -> {
            conversation.rerun(inputData.getContext());
            recordBookingCaller(memory, inputData);
            return null;
        };
        if (!rerunRunsWithheld(memory)) {
            rerun.call();
            return;
        }
        callWithheld(rerun);
    }

    /**
     * Runs {@code turn} here with the bound caller's credentials withheld, whatever
     * the turn was dispatched with.
     */
    private void callWithheld(Callable<Void> turn) throws Exception {
        CallerIdentity caller = callerIdentityContext.current();
        callerIdentityContext.withIdentity(caller == null ? null : caller.withoutCredentials(),
                () -> CallerIdentityContext.withCredentialsWithheldIf(true, turn::call)).call();
    }

    /**
     * After the turn was committed: arms the continuation
     * {@link #decideContinuation} recorded. Never throws.
     */
    void armContinuation(String conversationId, IConversationMemory memory, Environment environment) {
        if (conversationContinuations != null) {
            conversationContinuations.armIfDecided(conversationId, memory, environment);
        }
    }

    /**
     * Whether the continuation a queued turn runs was withdrawn. A read that fails
     * counts as withdrawn: the turn is then skipped, and its fire, which reads the
     * conversation again, decides whether to stop or to retry.
     */
    boolean continuationWithdrawn(String conversationId, ContinuationArm arm) {
        try {
            var withdrawal = conversationMemoryStore.readContinuationWithdrawal(conversationId);
            return withdrawal != null && withdrawal.covers(arm);
        } catch (ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("Could not read what was withdrawn from conversation %s; its queued continuation is not run now: %s",
                    sanitize(conversationId), e.getMessage());
            return true;
        }
    }

    /**
     * Withdraws the conversation's pending continuations.
     *
     * @return how many were withdrawn
     */
    int disarmContinuations(String conversationId) {
        return conversationContinuations != null ? conversationContinuations.disarm(conversationId) : 0;
    }

    /** {@link #disarmContinuations} for a conversation that has ended. */
    private void disarmContinuationsOfEnded(String conversationId) {
        if (conversationContinuations != null) {
            conversationContinuations.disarmEnded(conversationId);
        }
    }

    /**
     * Withdraws the continuation decision {@code memory} holds — the one its turn
     * stored, or the one it was loaded with — and nothing else of the conversation
     * ({@code ConversationContinuations#disarmDecision}).
     */
    int disarmOwnDecision(String conversationId, IConversationMemory memory) {
        return conversationContinuations != null && memory != null
                ? conversationContinuations.disarmDecision(conversationId, memory.getAgentId(), memory.getUserId(),
                        memory.getPendingContinuation())
                : 0;
    }

    /**
     * The reason the turn failed, from the {@code taskErrors} entry the failed task
     * left in the step's output; a generic error when there is none (strict write
     * rolled it back, or the failure was not a task's).
     */
    static TurnError turnErrorOf(IConversationMemory memory) {
        var step = memory.getCurrentStep();
        Object entries = step == null || step.getConversationOutput() == null ? null : step.getConversationOutput().get(MemoryKeys.TASK_ERRORS);
        if (entries instanceof List<?> list && !list.isEmpty()) {
            TurnError found = TurnError.fromTaskError(list.getLast());
            if (found != null) {
                return found;
            }
        }
        return new TurnError(TurnError.TURN_FAILED, false, null, "The turn failed");
    }

    @Override
    public void say(Environment environment, String agentId, String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                    List<String> returningFields, InputData inputData, boolean rerunOnly, ConversationResponseHandler responseHandler)
            throws Exception {
        if (idempotencyKeyOf(inputData, rerunOnly) != null) {
            // A keyed turn (a scheduled fire's) is admitted exactly as the conversation-id
            // overload admits one: without it, a retry that loaded the conversation after
            // the first attempt's turn committed ran that turn a second time.
            ConversationMemorySnapshot snapshot = requireSnapshot(conversationId);
            // The agent check admitTurn makes, before any key is admitted: a stored
            // answer of this conversation's agent must not be served as another's.
            if (agentId != null && !agentId.equals(snapshot.getAgentId())) {
                throw new AgentMismatchException(
                        String.format("Supplied agentId (%s) is incompatible with conversationId (%s)", agentId, conversationId));
            }
            sayKeyed(environment, agentId, conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, rerunOnly,
                    responseHandler, snapshot, () -> say(environment, agentId, conversationId, returnDetailed,
                            returnCurrentStepOnly, returningFields, inputData, rerunOnly, responseHandler));
            return;
        }
        say(environment, agentId, conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, rerunOnly, responseHandler,
                null);
    }

    /**
     * @param preloaded
     *            the conversation as the caller has just loaded it, so the turn
     *            does not load it a second time; {@code null} to load it here
     */
    private void say(Environment environment, String agentId, String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                     List<String> returningFields, InputData inputData, boolean rerunOnly, ConversationResponseHandler responseHandler,
                     ConversationMemorySnapshot preloaded)
            throws Exception {
        admitTurn(environment, agentId, conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, rerunOnly, preloaded,
                new TurnListener() {
                    @Override
                    public void completed(SimpleConversationMemorySnapshot snapshot) {
                        responseHandler.onComplete(snapshot);
                    }

                    @Override
                    public void skipped(SimpleConversationMemorySnapshot snapshot) {
                        responseHandler.onSkipped(snapshot);
                    }

                    @Override
                    public Consumer<String> toolCallObserver() {
                        return responseHandler instanceof ToolCallObserving observing ? observing.toolCallObserver() : null;
                    }

                    @Override
                    public String discussionTurnOf() {
                        return IConversationService.discussionTurnOf(responseHandler);
                    }

                    @Override
                    public boolean cadenceTurn() {
                        return IConversationService.isCadenceTurn(responseHandler);
                    }

                    @Override
                    public void callerGone(SimpleConversationMemorySnapshot snapshot) {
                        responseHandler.onCallerGone(snapshot);
                    }

                    @Override
                    public void cancelRequested() {
                        responseHandler.onCancelRequested();
                    }
                });
    }

    /**
     * Environment-qualified twin of
     * {@link #sayStreaming(String, Boolean, Boolean, List, InputData, StreamingResponseHandler)}
     * — for callers that address an agent (A2A streaming), and tests.
     */
    @Override
    public void sayStreaming(Environment environment, String agentId, String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                             List<String> returningFields, InputData inputData, StreamingResponseHandler streamingHandler)
            throws Exception {
        sayStreaming(environment, agentId, conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, streamingHandler,
                null);
    }

    /**
     * As
     * {@link #say(Environment, String, String, Boolean, Boolean, List, InputData, boolean, ConversationResponseHandler, ConversationMemorySnapshot)}.
     */
    private void sayStreaming(Environment environment, String agentId, String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                              List<String> returningFields, InputData inputData, StreamingResponseHandler streamingHandler,
                              ConversationMemorySnapshot preloaded)
            throws Exception {
        ConversationEventSink eventSink = eventSinkFor(streamingHandler);
        admitTurn(environment, agentId, conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, false, preloaded,
                new TurnListener() {
                    @Override
                    public void completed(SimpleConversationMemorySnapshot snapshot) {
                        streamingHandler.onComplete(snapshot);
                    }

                    @Override
                    public void skipped(SimpleConversationMemorySnapshot snapshot) {
                        streamingHandler.onSkipped(snapshot);
                    }

                    @Override
                    public void notStored(SimpleConversationMemorySnapshot snapshot) {
                        // The tokens cannot be taken back: the stream ends with an error that
                        // says the turn was not stored, not with a done event for it.
                        streamingHandler.onError(new TurnNotStored.TurnNotStoredException(snapshot.getError(), snapshot));
                    }

                    @Override
                    public ConversationEventSink eventSink() {
                        return eventSink;
                    }

                    @Override
                    public void pipelineFailed(Exception e) {
                        streamingHandler.onError(e);
                    }

                    @Override
                    public void leaseLost(SimpleConversationMemorySnapshot snapshot, Long fence) {
                        // Tokens of the discarded turn may already be on the wire: end the
                        // stream with an error, not with a done event for a turn that is not stored.
                        streamingHandler.onError(new ConversationStepRunner.TurnLeaseLostException(conversationId, fence));
                    }
                });
    }

    /**
     * What differs between a plain and a streamed turn: where the outcome goes and
     * whether progress events are emitted. Everything else — validation, quota, the
     * turn builder, submission and the release of the processing gauge — is one
     * code path, {@link #admitTurn}. It used to be two copies of 170 lines that had
     * already started to drift.
     */
    private interface TurnListener {
        void completed(SimpleConversationMemorySnapshot snapshot);

        void skipped(SimpleConversationMemorySnapshot snapshot);

        /**
         * The turn ran but its write failed: the snapshot is marked {@code ERROR} and
         * carries a {@link TurnNotStored} error. A plain turn is completed with it (the
         * REST layer answers it with an error status); a streamed one ends with an
         * {@code error} event instead of {@code done}.
         */
        default void notStored(SimpleConversationMemorySnapshot snapshot) {
            completed(snapshot);
        }

        /**
         * The turn was dropped unrun because its caller had stopped waiting
         * ({@link ProcessingTurn#callerHasGivenUp}); answered as skipped unless the
         * listener knows better.
         */
        default void callerGone(SimpleConversationMemorySnapshot snapshot) {
            skipped(snapshot);
        }

        /** Progress events for a streamed turn; {@code null} for a plain one. */
        default ConversationEventSink eventSink() {
            return null;
        }

        /** Name-only tool-call observer for a plain turn; {@code null} for none. */
        default Consumer<String> toolCallObserver() {
            return null;
        }

        /**
         * The discussion this turn is taken for, by the group engine only; {@code null}
         * for any other turn.
         */
        default String discussionTurnOf() {
            return null;
        }

        /** Whether that discussion is a standing team's scheduled run. */
        default boolean cadenceTurn() {
            return false;
        }

        /** The pipeline failed inside the turn (after admission). */
        default void pipelineFailed(Exception e) {
        }

        /**
         * The finished turn had been asked to stop; reported before {@link #completed}.
         * A streamed turn tells its stream (which then says {@code cancelled}, not
         * "timed out").
         */
        default void cancelRequested() {
            ConversationEventSink sink = eventSink();
            if (sink != null) {
                sink.onCancelRequested();
            }
        }

        /**
         * Cluster mode: the turn was stopped because this node lost the conversation's
         * lease (see {@link #stoppedByLeaseLoss}); the snapshot is marked
         * {@code IN_PROGRESS}. A plain turn is answered as skipped — busy, 409 with
         * {@code Retry-After} over REST.
         */
        default void leaseLost(SimpleConversationMemorySnapshot snapshot, Long fence) {
            skipped(snapshot);
        }
    }

    /** Forwards the pipeline's progress events to a streaming handler. */
    static ConversationEventSink eventSinkFor(StreamingResponseHandler streamingHandler) {
        return new ConversationEventSink() {
            @Override
            public void onTaskStart(TaskId taskId, String taskType, int index) {
                streamingHandler.onTaskStart(taskId, taskType, index);
            }

            @Override
            public void onToolCall(String toolName) {
                streamingHandler.onToolCall(toolName);
            }

            @Override
            public void onToolCall(String toolName, String callId, ToolDisplay display) {
                streamingHandler.onToolCall(toolName, callId, display);
            }

            @Override
            public void onToolResult(String toolName, String callId, String status, long durationMs) {
                streamingHandler.onToolResult(toolName, callId, status, durationMs);
            }

            @Override
            public void onToolResult(String toolName, String callId, String status, long durationMs, String summary) {
                streamingHandler.onToolResult(toolName, callId, status, durationMs, summary);
            }

            @Override
            public void onTaskComplete(TaskId taskId, String taskType, long durationMs, Map<String, Object> summary) {
                streamingHandler.onTaskComplete(taskId, taskType, durationMs, summary);
            }

            @Override
            public void onToken(String token) {
                streamingHandler.onToken(token);
            }

            @Override
            public void onCascadeStepStart(int stepIndex, String modelType, String modelName, int totalSteps) {
                streamingHandler.onCascadeStepStart(stepIndex, modelType, modelName, totalSteps);
            }

            @Override
            public void onCascadeEscalation(int fromStep, int toStep, double confidence, double threshold, String reason, long durationMs) {
                streamingHandler.onCascadeEscalation(fromStep, toStep, confidence, threshold, reason, durationMs);
            }

            @Override
            public void onLlmRetry(String reason, int attempt) {
                streamingHandler.onLlmRetry(reason, attempt);
            }

            @Override
            public boolean canRetractStreamedText() {
                return streamingHandler.canRetractStreamedText();
            }

            @Override
            public void onStreamRetracted(String reason, String taskId, int chars) {
                streamingHandler.onStreamRetracted(reason, taskId, chars);
            }

            @Override
            public void onGuardrailTriggered(String type, String phase, String action, String taskId) {
                streamingHandler.onGuardrailTriggered(type, phase, action, taskId);
            }

            @Override
            public void onAttachmentProgress(String fileName, String state, int pagesDone, int pagesTotal) {
                streamingHandler.onAttachmentProgress(fileName, state, pagesDone, pagesTotal);
            }

            @Override
            public void onTurnStarted(String streamingClientDisconnect) {
                streamingHandler.onTurnStarted(streamingClientDisconnect);
            }

            @Override
            public void onTurnBound(Object turn) {
                streamingHandler.onTurnBound(turn);
            }

            @Override
            public void onCancelRequested() {
                streamingHandler.onCancelRequested();
            }

            @Override
            public void onGenerationFinished() {
                streamingHandler.onGenerationFinished();
            }

            @Override
            public void onComplete() {
                // Handled separately after memory conversion
            }

            @Override
            public void onError(Throwable error) {
                streamingHandler.onError(error);
            }

            @Override
            public void onTaskFailed(TaskId taskId, String taskType, long durationMs,
                                     String errorType, String errorSummary) {
                streamingHandler.onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary);
            }

            @Override
            public void onTaskFailed(TaskId taskId, String taskType, long durationMs,
                                     String errorType, String errorSummary, RestrictedTaskErrors.Failure restricted) {
                streamingHandler.onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary, restricted);
            }
        };
    }

    /**
     * Validates, admits and queues one turn — the single path behind {@code say}
     * and {@code sayStreaming}.
     *
     * @param rerunOnly
     *            re-execute the last step instead of consuming new input (never set
     *            for a streamed turn); a rerun is not rebuilt over a newer memory
     */
    private void admitTurn(Environment environment, String agentId, String conversationId, Boolean returnDetailed,
                           Boolean returnCurrentStepOnly, List<String> returningFields, InputData inputData, boolean rerunOnly,
                           ConversationMemorySnapshot preloaded, TurnListener listener)
            throws Exception {

        long startTime = System.nanoTime();
        // The origin taint (email plan v3 §5.3), read here on the submitting thread:
        // a turn submitted from inside a tainted turn (a delegation continuing an
        // existing conversation) or carrying the taint in its context taints the
        // conversation it runs in, for good. The turn itself runs on another thread.
        final String turnOrigin = TurnOrigin.combine(TurnOrigin.current(),
                TurnOrigin.fromContext(inputData == null ? null : inputData.getContext()));
        // The tool ceiling of an email sender role (email plan v3 §9), read the same
        // way: it only ever narrows the conversation it reaches.
        final Set<String> turnCeiling = TurnToolCeiling.intersect(TurnToolCeiling.current(),
                TurnToolCeiling.fromContext(inputData == null ? null : inputData.getContext()));
        // A turn an A2A peer sent marks the conversation as a peer conversation, for
        // good: it then gets no document library on any surface.
        final boolean turnFromA2aPeer = A2AConversations.isPeerContext(inputData == null ? null : inputData.getContext());
        // The request's arrival when the REST layer stamped it: time spent waiting
        // for a request thread counts against a turn deadline too.
        final long arrivalEpochMs = inputData != null && inputData.getRequestArrivalEpochMs() != null
                ? inputData.getRequestArrivalEpochMs()
                : System.currentTimeMillis();
        rejectIfShuttingDown();
        // Assigned inside the try; the catch blocks need it, and the lambdas below
        // need an effectively-final alias (processingTurn).
        ProcessingTurn admittedTurn = null;
        try {
            // The conversation-id entry points have just loaded the conversation to find
            // its agent and run the pre-turn checks; loading it again here was a second
            // full-document read on every turn.
            final IConversationMemory conversationMemory = preloaded != null
                    ? convertConversationMemorySnapshot(preloaded)
                    : loadConversationMemory(conversationId);
            checkConversationMemoryNotNull(conversationMemory, conversationId);

            // GDPR Art. 18 — processing restriction check
            if (conversationMemory.getUserId() != null
                    && gdprComplianceService.isProcessingRestricted(conversationMemory.getUserId())) {
                throw new ProcessingRestrictedException(
                        "Processing is restricted for this user (GDPR Art. 18)");
            }

            var loggingContext = contextLogger.createLoggingContext(environment, agentId, conversationId, conversationMemory.getUserId());
            Integer agentVersion = conversationMemory.getAgentVersion();
            loggingContext.put("agentVersion", agentVersion.toString());
            contextLogger.setLoggingContext(loggingContext);

            if (!agentId.equals(conversationMemory.getAgentId())) {
                String message = "Supplied agentId (%s) is incompatible with conversationId (%s)";
                message = String.format(message, agentId, conversationId);
                throw new AgentMismatchException(message);
            }

            rejectIfEnded(conversationMemory);

            // HITL fast-fail: a paused conversation cannot consume input — reject
            // promptly (REST: 409) instead of dropping the turn into the 60s
            // watchdog. Checked BEFORE quota/reference bookkeeping so nothing
            // leaks. The queued-say guard below remains as the race backstop.
            if (conversationMemory.getConversationState() == ConversationState.AWAITING_HUMAN) {
                throw new ConversationAwaitingApprovalException(
                        "Conversation is awaiting human approval — a reviewer must resolve it via"
                                + " POST /agents/" + conversationId + "/resume (or cancel) before new input is accepted");
            }
            if (rerunOnly && conversationMemory.getConversationState() == ConversationState.EXECUTION_INTERRUPTED) {
                throw new NothingToRerunException("The last turn of conversation " + conversationId + " was interrupted. An interrupted"
                        + " turn usually stores nothing, so a rerun would repeat the turn before it; rerun is refused in this state."
                        + " Send the message again instead.");
            }

            // S6: a conversation already over eddi.conversations.max-document-bytes cannot
            // store another turn. Refused here, before the pipeline, instead of after every
            // model and tool call has been paid for (an upgrade puts existing ones there).
            if (maxConversationDocumentBytes > 0) {
                conversationStepRunner.requireWithinDocumentLimit(preloaded != null ? preloaded : convertConversationMemory(conversationMemory));
            }

            IAgent resolvedAgent = resolveConversationAgent(environment, conversationMemory);
            if (resolvedAgent == null) {
                final IConversationMemory memoryToResolve = conversationMemory;
                resolvedAgent = awaitClusterDeployment(environment, conversationMemory.getAgentId(),
                        () -> resolveConversationAgent(environment, memoryToResolve));
            }
            IAgent agent = resolvedAgent;
            if (agent != null && !Objects.equals(agent.getAgentVersion(), agentVersion)) {
                // The turn runs on another, compatible version: log it as that one.
                loggingContext.put("agentVersion", String.valueOf(agent.getAgentVersion()));
                contextLogger.setLoggingContext(loggingContext);
            }
            if (agent == null) {
                String msg = "Agent not deployed (environment=%s, conversationId=%s, version=%s)";
                msg = String.format(msg, environment, conversationMemory.getAgentId(), agentVersion);
                throw new AgentNotReadyException(msg);
            }
            if (agent.getDeploymentStatus() == Deployment.Status.ERROR) {
                // A failed deployment leaves a placeholder whose continueConversation
                // throws "deployment still in progress" (A12). A refused vault grant is a
                // configuration denial: the agent is not deployed (404). Any other failure
                // — the load threw: a store error, or the agent or a config it names is
                // gone — is the server's, and the placeholder cannot tell a transient one
                // from a permanent one, so it is not answered as "not deployed" (503).
                String msg = String.format("Agent deployment failed (environment=%s, agentId=%s, version=%s)",
                        environment, conversationMemory.getAgentId(), agent.getAgentVersion());
                DeploymentFailure failure = agent.getDeploymentFailure();
                if (failure != null && failure.isGrantMissing()) {
                    throw new AgentNotReadyException(msg);
                }
                throw new AgentDeploymentFailedException(msg);
            }

            // In-flight admission BEFORE the quota slot: a turn refused for capacity
            // must not have spent the tenant's api-call quota. Every exit below
            // releases it through releaseTurn / ProcessingTurn.release (C11).
            admittedTurn = admitTurn(conversationId);
            final ProcessingTurn processingTurn = admittedTurn;
            if (skipTurnsOfTimedOutCallers && inputData != null) {
                processingTurn.callerGivesUpAt(inputData.getCallerGivesUpAtEpochMs());
            }

            // Tenant quota — atomic slot acquisition AFTER cheap validations
            // (avoids burning quota on not-found, GDPR-restricted, agent-mismatch, or
            // agent-not-ready failures)
            QuotaCheckResult quotaCheck = tenantQuotaService.acquireApiCallSlot();
            if (!quotaCheck.allowed()) {
                throw quotaCheck.accountingUnavailable()
                        // A store that could not answer is a 503, not a 429: the
                        // tenant is not over anything, and a client that backs off
                        // for a minute on the strength of a Retry-After is reacting
                        // to the wrong signal.
                        ? new QuotaAccountingUnavailableException(quotaCheck.reason())
                        : new QuotaExceededException(quotaCheck.reason());
            }

            // Handler contract: a skipped turn (pause/busy committed by the time the
            // queued turn executed) must still complete the response — with the
            // persisted state and WITHOUT the metrics reference leaking. For a stream
            // this is what terminates it instead of leaving it open.
            Consumer<IConversationMemory> notifySkipped = skippedMemory -> {
                SimpleConversationMemorySnapshot memorySnapshot = convertSimpleConversationMemorySnapshot(skippedMemory,
                        returnDetailed, returnCurrentStepOnly, returningFields);
                memorySnapshot.setEnvironment(environment);
                if (processingTurn.ceilingRefreshFailed()) {
                    memorySnapshot.setError(new TurnError(TurnError.CEILING_REFRESH_FAILED, true, null,
                            "The turn was not run: its tool authorization could not be refreshed"));
                } else if (processingTurn.historyRefused()) {
                    memorySnapshot.setError(new TurnError(TurnError.HISTORY_NOT_FOR_AUDIENCE, false, null,
                            "The turn was not run: the conversation holds a turn that is not for the people who read the discussion"));
                }
                recordMetrics(timerConversationProcessing, counterConversationProcessing, startTime);
                processingTurn.release();
                if (processingTurn.wasDroppedForCaller()) {
                    listener.callerGone(memorySnapshot);
                } else {
                    listener.skipped(memorySnapshot);
                }
            };

            // Everything bound to one memory instance lives in the builder, so a queued
            // turn can be rebuilt over the current document when it finally runs (H13a).
            final String idempotencyKey = idempotencyKeyOf(inputData, rerunOnly);
            // A key that is never reused (a scheduled occurrence's) is checked on its own,
            // whatever the TTL: idempotencyKey above is null with the feature off.
            final String permanentKey = !rerunOnly && inputData != null && inputData.isIdempotencyKeyPermanent() && turnIdempotency != null
                    ? inputData.getIdempotencyKey()
                    : null;
            ConversationStepRunner.TurnBuilder turnBuilder = memory -> {
                // Work of a discussion other people read (a member's turn, a delegation)
                // continues this conversation only if every turn stored in it belongs to that
                // discussion and ran as a shared one. Checked on the memory the turn will run
                // on: on the first
                // build the refusal reaches the caller synchronously; when another turn
                // committed while this one queued, the turn is rebuilt over the current
                // document under the conversation's turn order and checked again there,
                // so a turn its user sent in between is seen before anything runs.
                if (historyNotForAudience(memory, inputData)) {
                    processingTurn.markHistoryRefused();
                    throw new ConversationHistoryAudienceException(conversationId);
                }
                // A permanent key already stored in the conversation this turn would run on:
                // an earlier attempt of the same occurrence committed it. Checked on the
                // first build too, not only on a rebuild: with the TTL at 0 nothing else
                // stops a retry that loaded the conversation after that commit. On the
                // first build the refusal reaches the caller synchronously; on a rebuild,
                // under the conversation's lease, it is answered as skipped.
                if (permanentKey != null && turnIdempotency.isRecordedInLiveMemory(memory, permanentKey)) {
                    throw new TurnIdempotencyService.TurnAlreadyRecordedException(conversationId);
                }
                // Rebuilt over a newer document: a turn committed while this one queued. If
                // that turn carried this request's Idempotency-Key, it WAS this request —
                // sent again to another node while the first ran there, where the in-flight
                // registry of the running node cannot see it. Checked here, under the
                // conversation's lease, so the duplicate never runs a second time; it is
                // answered as skipped (409 + Retry-After) and its retry is served the
                // stored answer by the persisted lookup.
                if (memory != conversationMemory && idempotencyKey != null
                        && turnIdempotency.isRecordedIn(convertConversationMemory(memory), idempotencyKey)) {
                    throw new TurnIdempotencyService.TurnAlreadyRecordedException(conversationId);
                }
                // The same check for a continuation turn, on its own marker: it holds with
                // the Idempotency-Key feature switched off and never expires, so two
                // deliveries of one continuation that met in the coordinator run it once.
                // On the first build too, as for a permanent key: the fire's own check reads
                // the conversation before the turn is queued, so a delivery that loaded the
                // conversation after another one's commit is caught only here.
                if (inputData != null && inputData.getContinuationNumber() != null
                        && ConversationContinuations.ranIn(convertConversationMemory(memory), inputData.getContinuationNumber())) {
                    throw new TurnIdempotencyService.TurnAlreadyRecordedException(conversationId);
                }
                Integer storedVersion = memory == conversationMemory ? agentVersion : memory.getAgentVersion();
                memory.setOrigin(turnOrigin);
                memory.setToolCeiling(turnCeiling);
                memory.setA2aPeer(turnFromA2aPeer);
                // Always assigned: only a turn the group engine started carries it.
                memory.setDiscussionTurn(listener.discussionTurnOf(), listener.cadenceTurn());
                adoptResolvedAgentVersion(memory, agent);
                applyTurnDeadline(memory, agent, inputData, Clock.systemUTC(), arrivalEpochMs);
                // A streamed turn reports its progress through the sink on memory, which
                // LifecycleManager and the tasks read.
                if (listener.eventSink() != null) {
                    memory.setEventSink(listener.eventSink());
                    // The stream learns the agent's disconnect policy now, so a vanished
                    // client costs no store read.
                    listener.eventSink().onTurnStarted(agent.getStreamingClientDisconnect());
                    // This memory is the turn's identity (each turn loads its own): a
                    // disconnect cancel is bound to it, never to "whatever runs now".
                    listener.eventSink().onTurnBound(memory);
                }
                // Always assigned: a memory reused across turns must not keep the
                // previous turn's observer.
                memory.setToolCallObserver(listener.toolCallObserver());
                // A continuation turn asks the store again when it is about to start: the
                // fire checked before the turn was queued, and a cancel moves no revision
                // that would make the queued turn reload.
                ContinuationArm continuationArm = inputData != null ? inputData.getContinuationArm() : null;
                memory.setContinuationWithdrawnCheck(continuationArm == null ? null : () -> continuationWithdrawn(conversationId, continuationArm));

                // Set the audit collector on memory (if auditing is enabled)
                if (auditLedgerService.isEnabled()) {
                    String envName = environment.toString();
                    memory.setAuditCollector((IAuditEntryCollector.Acknowledging) entry -> auditLedgerService.submit(entry.withEnvironment(envName)));
                }

                final IConversation conversation = agent.continueConversation(memory,
                        createPropertiesHandler(memory.getUserId(), agent.getUserMemoryConfig(), agent.isMemoryToolsEnabled()),
                        returnConversationMemory -> {
                            SimpleConversationMemorySnapshot memorySnapshot = convertSimpleConversationMemorySnapshot(returnConversationMemory,
                                    returnDetailed, returnCurrentStepOnly, returningFields);
                            memorySnapshot.setEnvironment(environment);
                            if (stoppedByLeaseLoss(conversationId, returnConversationMemory, memorySnapshot)) {
                                recordMetrics(timerConversationProcessing, counterConversationProcessing, startTime);
                                processingTurn.release();
                                listener.leaseLost(memorySnapshot, returnConversationMemory.getFenceToken());
                                return;
                            }
                            // Settle point: charge the turn's priced spend to the tenant.
                            // After the lease check — a turn stopped by lease loss stores
                            // nothing, and the node that took the conversation over runs
                            // (and meters) it again. A replayed idempotent turn never gets
                            // here: it is answered from the stored outcome.
                            meterTurnCost(returnConversationMemory);
                            reportCancelledTurnAsInterrupted(conversationId, returnConversationMemory, memorySnapshot);
                            recordTurnOutcome(returnConversationMemory, memorySnapshot, inputData);
                            conversationDescriptorStore.updateTimeStamp(conversationId);
                            // Titles the conversation on the turn of its first usable message;
                            // a model-written title is generated in the background. Never throws.
                            if (conversationTitleService != null) {
                                conversationTitleService.afterTurn(returnConversationMemory, rerunOnly);
                            }
                            recordAgentVersionMove(returnConversationMemory, storedVersion);
                            recordMetrics(timerConversationProcessing, counterConversationProcessing, startTime);
                            // Read from the memory, not only from the sink's announce: a cancel
                            // that arrived before the sink was set, or whose announce has not
                            // run yet, still makes the stream say "cancelled", never "timeout".
                            if (returnConversationMemory.isCancelRequested()) {
                                listener.cancelRequested();
                            }
                            completeTurn(processingTurn, conversationId, memorySnapshot, listener::completed, listener::notStored);
                        });

                if (conversation.isEnded()) {
                    throw new ConversationEndedException("Conversation has ended!");
                }

                Callable<Void> executeConversation;
                if (rerunOnly) {
                    executeConversation = () -> {
                        try {
                            contextLogger.setLoggingContext(loggingContext);
                            rerunStep(conversation, memory, inputData);
                        } catch (LifecycleException | IConversation.ConversationNotReadyException e) {
                            recordWithheldOfFailedTurn(memory, e);
                            LOGGER.error(e.getLocalizedMessage(), e);
                            // After the (deferred) snapshot, as before the delivery waited for the write.
                            processingTurn.deferredDelivery.runAfterDelivery(() -> listener.pipelineFailed(e));
                        }
                        return null;
                    };
                } else {
                    executeConversation = () -> {
                        try {
                            contextLogger.setLoggingContext(loggingContext);
                            conversation.say(inputData.getInput(), inputData.getContext());
                            recordBookingCaller(memory, inputData);
                        } catch (LifecycleException | IConversation.ConversationNotReadyException e) {
                            recordWithheldOfFailedTurn(memory, e);
                            LOGGER.error(e.getLocalizedMessage(), e);
                            // After the (deferred) snapshot, as before the delivery waited for the write.
                            processingTurn.deferredDelivery.runAfterDelivery(() -> listener.pipelineFailed(e));
                        }
                        return null;
                    };
                }
                return withResolutionPrincipal(memory, executeConversation);
            };

            // ... and asked once more when the turn is about to start: a person can join
            // the
            // discussion while the turn waits, with nothing committed that rebuilds it.
            processingTurn.refuseHistoryWhen(memory -> historyNotForAudience(memory, inputData));

            Callable<Void> processUserInput = processConversationStep(environment, conversationMemory, conversationId, loggingContext,
                    turnBuilder, !rerunOnly, notifySkipped, processingTurn, inputData, rerunOnly, agent);

            conversationCoordinator.submitInOrder(conversationId, processUserInput);
        } catch (ProcessingRestrictedException | ProcessingRestrictionUnavailableException | QuotaExceededException
                | QuotaAccountingUnavailableException | ConversationAwaitingApprovalException | TurnCapacityExceededException e) {
            // All of these are thrown before the turn is admitted, and none is an internal
            // fault of this class: the generic handler below logs a full ERROR stack
            // trace, which for the restriction-unavailable case meant every turn of
            // every user wrote two of them (here and again in RestAgentEngine) for the
            // duration of a store failover. The REST layer reports each one with its
            // own status.
            //
            // QuotaAccountingUnavailableException is listed even though it extends
            // RejectedExecutionException: it is thrown two lines after the
            // QuotaExceededException it replaces on the same denial, so leaving it out
            // put exactly the log flood this multi-catch removes back on the
            // quota-store outage path — one ERROR stack trace per turn, on top of
            // TenantQuotaService.recordDenial's own.
            releaseTurn(admittedTurn);
            throw e;
        } catch (AgentMismatchException | AgentNotReadyException | ConversationEndedException | IllegalArgumentException
                | NothingToRerunException | ConversationTooLargeException e) {
            // IllegalArgumentException: a malformed conversation id, refused by the store
            // before any lookup. A client mistake (the REST layer answers 400), not a
            // fault worth an ERROR stack trace.
            releaseTurn(admittedTurn);
            throw e;
        } catch (TurnIdempotencyService.TurnAlreadyRecordedException | ConversationHistoryAudienceException e) {
            // A permanent key already stored (a scheduled retry whose earlier attempt's
            // turn committed), or a history that is not for this turn's audience: an
            // expected answer to the caller, not a fault.
            releaseTurn(admittedTurn);
            throw e;
        } catch (ConversationQueueRefusedException e) {
            // A full turn queue or a coordinator at capacity: an expected refusal (503),
            // not a fault. The coordinator has logged it, so no second line here.
            releaseTurn(admittedTurn);
            throw e;
        } catch (RejectedExecutionException e) {
            // Any other refusal: nothing has logged it yet. One line, no stack trace.
            LOGGER.warnf("Turn refused: %s", sanitize(e.getMessage()));
            releaseTurn(admittedTurn);
            throw e;
        } catch (Exception e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            releaseTurn(admittedTurn);
            throw e;
        }
    }

    /**
     * Whether a turn bound to an audience ({@link InputData#getHistoryAudience})
     * may not run on the history of {@code memory}: other people take part in the
     * discussion it answers into, and a stored turn is not one they may read. The
     * roster is read only when there is such a turn. A member's turn is held
     * against its own conversation of the discussion, any other against a
     * conversation the discussion handed work to.
     */
    private boolean historyNotForAudience(IConversationMemory memory, InputData inputData) {
        if (inputData == null || inputData.getHistoryAudience() == null) {
            return false;
        }
        boolean membersTurn = inputData.getContext() != null
                && inputData.getContext().containsKey(ClientContextGuard.KEY_GROUP_CONVERSATION_ID);
        var stored = convertConversationMemory(memory);
        if (membersTurn
                ? DiscussionAudience.everyMemberTurnSharedWith(stored, inputData.getHistoryAudience())
                : DiscussionAudience.everyTurnSharedWith(stored, inputData.getHistoryAudience())) {
            return false;
        }
        String discussionId = DiscussionAudience.idOf(inputData.getContext());
        return discussionId == null || TeamLibraryEnvironment.isShared(teamLibraryEnvironment, discussionId);
    }

    @Override
    public boolean memberHistoryIsNotFor(String conversationId, String groupConversationId) {
        // The roster first: most discussions have one reader, and the history is large.
        if (!TeamLibraryEnvironment.isShared(teamLibraryEnvironment, groupConversationId)) {
            return false;
        }
        try {
            return !DiscussionAudience.everyMemberTurnSharedWith(conversationMemoryStore.loadConversationMemorySnapshot(conversationId),
                    Set.of(groupConversationId));
        } catch (Exception e) {
            LOGGER.warnf("Could not read the turns of member conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
            return true;
        }
    }

    @Override
    public void storeOwedMemories(String conversationId) {
        try {
            var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (snapshot == null || snapshot.getPendingLongTermWrites().isEmpty()
                    || snapshot.getConversationState() == ConversationState.IN_PROGRESS) {
                return;
            }
            // GDPR Art. 18, as for a turn; an unreadable restriction is a failure below.
            if (snapshot.getUserId() != null && isProcessingRestricted(snapshot.getUserId())) {
                LOGGER.infof("The long-term memories conversation %s owes its user stay owed: processing is restricted",
                        sanitize(conversationId));
                return;
            }
            IConversationMemory memory = convertConversationMemorySnapshot(snapshot);
            IAgent agent = agentFactory.getAgent(snapshot.getEnvironment(), memory.getAgentId(), memory.getAgentVersion());
            if (agent == null) {
                // Its configuration decides who may read a memory; nothing is guessed.
                throw new IllegalStateException("its agent is not deployed");
            }
            IConversation conversation = agent.continueConversation(memory,
                    createPropertiesHandler(memory.getUserId(), agent.getUserMemoryConfig(), agent.isMemoryToolsEnabled()), null);
            if (conversation.storeOwedMemories()) {
                conversationStepRunner.clearOwedMarkers(memory, snapshot.getEnvironment());
            }
        } catch (Exception e) {
            countLongTermWrite("failed");
            LOGGER.warnf("Could not write the long-term memories conversation %s owes its user: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
        }
    }

    /**
     * An ended conversation is refused before its agent is looked up.
     * <p>
     * The check further down ({@code conversation.isEnded()}) comes after the agent
     * lookup, so an ended conversation whose agent version had since been
     * undeployed — the normal state after
     * {@code undeploy?endAllActiveConversations=true} — answered "agent not ready"
     * instead of "ended". Clients that recover from an ended conversation by
     * starting a new one (Slack threads, managed conversations, {@code /v1}) never
     * saw the signal they recover on, and retried a conversation that could never
     * answer again.
     */
    static void rejectIfEnded(IConversationMemory conversationMemory) throws ConversationEndedException {
        if (conversationMemory.getConversationState() == ConversationState.ENDED) {
            throw new ConversationEndedException("Conversation has ended!");
        }
    }

    /**
     * The pre-submission rollback: the turn task never ran, so this is its end —
     * gauge and capacity permit both.
     */
    static void releaseTurn(ProcessingTurn turn) {
        if (turn != null) {
            turn.finish();
        }
    }

    /**
     * Admits one turn against {@code eddi.conversation.max-in-flight-turns}; a
     * refusal is counted as {@code eddi.turn.rejected{reason="in_flight_limit"}}
     * and never logged as an ERROR — it is backpressure, not a fault. Only at DEBUG
     * here: the surface answering the 503 already logs it once (RestAgentEngine at
     * WARN), and under overload a second line per refused turn would only double
     * the flood. The counter is the signal.
     */
    ProcessingTurn admitTurn(String conversationId) {
        int limit = inFlightTurnLimit();
        try {
            ProcessingTurn turn = ProcessingTurn.admit(processingConversationCount, inFlightTurnPermits, limit);
            turn.reserve(conversationId, admittedTurnsByConversation);
            return turn;
        } catch (TurnCapacityExceededException e) {
            countRefusal(conversationId, limit);
            throw e;
        }
    }

    /**
     * Refuses a turn before anything is read for it when the node is already at
     * {@code eddi.conversation.max-in-flight-turns}. {@link #admitTurn} stays the
     * authoritative check (this one is not atomic); this exists so that, at the
     * limit, a turn that will be refused does not first spend the database round
     * trips of checking ownership and loading its conversation.
     */
    @Override
    public void refuseIfAtCapacity(String conversationId) {
        int limit = inFlightTurnLimit();
        if (limit > 0 && inFlightTurnPermits.get() >= limit) {
            countRefusal(conversationId, limit);
            throw new TurnCapacityExceededException("This node is already running " + limit
                    + " conversation turns (eddi.conversation.max-in-flight-turns) — retry shortly or against another node");
        }
    }

    private void countRefusal(String conversationId, int limit) {
        meterRegistry.counter("eddi.turn.rejected", "reason", "in_flight_limit").increment();
        LOGGER.debugf("Turn of conversation %s refused: %d turns already in flight (eddi.conversation.max-in-flight-turns)",
                sanitize(conversationId), limit);
    }

    /**
     * Resolves the limit at startup, so a setting that is neither {@code auto} nor
     * a number fails the boot instead of the first turn, and the value the node
     * actually runs with is in the log.
     */
    @PostConstruct
    void resolveInFlightTurnLimit() {
        int limit = inFlightTurnLimit();
        LOGGER.infof("Conversation turns in flight per node: %s (eddi.conversation.max-in-flight-turns=%s, max heap %d MB, %d MB per turn)",
                limit > 0 ? String.valueOf(limit) : "unlimited", maxInFlightTurnsSetting, Runtime.getRuntime().maxMemory() / (1024 * 1024),
                inFlightTurnMemoryMb);
    }

    /** The resolved {@code eddi.conversation.max-in-flight-turns}. */
    int inFlightTurnLimit() {
        int limit = maxInFlightTurns;
        if (limit == LIMIT_UNRESOLVED) {
            limit = InFlightTurnLimit.resolve(maxInFlightTurnsSetting, Runtime.getRuntime().maxMemory(), inFlightTurnMemoryMb);
            maxInFlightTurns = limit;
        }
        return limit;
    }

    /**
     * Environment-qualified twin of {@link #isUndoAvailable(String)}; internal and
     * tests only.
     */
    Boolean isUndoAvailable(Environment environment, String agentId, String conversationId)
            throws ResourceStoreException, ResourceNotFoundException {

        validateParams(environment, agentId, conversationId);
        final IConversationMemory conversationMemory = loadConversationMemory(conversationId);
        return conversationMemory.isUndoAvailable();
    }

    /**
     * Environment-qualified twin of {@link #undo(String)}; internal and tests only.
     */
    boolean undo(Environment environment, String agentId, String conversationId)
            throws ResourceStoreException, ResourceNotFoundException, AgentMismatchException {

        validateParams(environment, agentId, conversationId);
        long startTime = System.nanoTime();
        try {
            loadAndValidateConversationMemory(agentId, conversationId);
            return editHistoryInOrder(conversationId, memory -> undoLoaded(environment, memory));
        } finally {
            recordMetrics(timerConversationUndo, counterConversationUndo, startTime);
        }
    }

    private boolean undoLoaded(Environment environment, IConversationMemory conversationMemory) throws ResourceStoreException {
        String conversationId = conversationMemory.getConversationId();
        // #5: undo during AWAITING_HUMAN would corrupt the HITL bookmark, and
        // undo during IN_PROGRESS (a resume executing) would round-trip a
        // persisted IN_PROGRESS from outside the resume CAS — breaking the
        // invariant crash recovery relies on. Checked against the loaded
        // (DB-backed) state; false maps to 409 CONFLICT at the REST layer.
        ConversationState loadedStateForUndo = conversationMemory.getConversationState();
        // A9: an ENDED conversation is not edited either — say and rerun refuse it, and
        // undo/redo rewrote its history (the REST layer answers 410 for it).
        if (loadedStateForUndo == ConversationState.AWAITING_HUMAN
                || loadedStateForUndo == ConversationState.IN_PROGRESS
                || loadedStateForUndo == ConversationState.ENDED) {
            LOGGER.warnf("Undo rejected: conversation %s is in state %s", conversationId, loadedStateForUndo);
            return false;
        }

        if (conversationMemory.isUndoAvailable()) {
            conversationMemory.undoLastStep();
            // undo/redo run on the REST thread, NOT through the per-conversation
            // coordinator, so a say turn on this conversation can commit a fresh
            // pause between the state check above and this store. An unconditional
            // full-document replace would then clobber that just-persisted
            // AWAITING_HUMAN snapshot — destroying the pending approval and
            // orphaning its armed timer. CAS from the loaded (pre-undo) state so
            // the store lands only if nothing moved the DB state meanwhile; on a
            // miss the concurrent writer wins and undo reports no-op.
            if (!storeHistoryEdit(conversationMemory, environment, loadedStateForUndo, "Undo")) {
                return false;
            }
            // The undone step is now on top of the redo cache.
            var undone = conversationMemory.getRedoCache().peek();
            applyAgentMemoryConfig(environment, conversationMemory, undone);
            syncLongTermChanges(conversationMemory, undone, true);
            return true;
        } else {
            return false;
        }
    }

    /**
     * Environment-qualified twin of {@link #isRedoAvailable(String)}; internal and
     * tests only.
     */
    Boolean isRedoAvailable(Environment environment, String agentId, String conversationId)
            throws ResourceStoreException, ResourceNotFoundException {

        validateParams(environment, agentId, conversationId);
        var conversationMemory = loadConversationMemory(conversationId);
        return conversationMemory.isRedoAvailable();
    }

    /**
     * Environment-qualified twin of {@link #redo(String)}; internal and tests only.
     */
    boolean redo(Environment environment, String agentId, String conversationId)
            throws ResourceStoreException, ResourceNotFoundException, AgentMismatchException {

        validateParams(environment, agentId, conversationId);
        long startTime = System.nanoTime();
        try {
            loadAndValidateConversationMemory(agentId, conversationId);
            return editHistoryInOrder(conversationId, memory -> redoLoaded(environment, memory));
        } finally {
            recordMetrics(timerConversationRedo, counterConversationRedo, startTime);
        }
    }

    private boolean redoLoaded(Environment environment, IConversationMemory conversationMemory) throws ResourceStoreException {
        String conversationId = conversationMemory.getConversationId();
        // #5: redo during AWAITING_HUMAN would corrupt the HITL bookmark;
        // redo during IN_PROGRESS races an executing resume (see undo).
        // DB-backed state check; false maps to 409 CONFLICT at the REST layer.
        ConversationState loadedStateForRedo = conversationMemory.getConversationState();
        // A9: nor an ENDED one (see undoLoaded).
        if (loadedStateForRedo == ConversationState.AWAITING_HUMAN
                || loadedStateForRedo == ConversationState.IN_PROGRESS
                || loadedStateForRedo == ConversationState.ENDED) {
            LOGGER.warnf("Redo rejected: conversation %s is in state %s", conversationId, loadedStateForRedo);
            return false;
        }

        if (conversationMemory.isRedoAvailable()) {
            conversationMemory.redoLastStep();
            // Same second-writer race as undo (see above): CAS from the loaded
            // state so a concurrent say-turn pause commit is not clobbered.
            if (!storeHistoryEdit(conversationMemory, environment, loadedStateForRedo, "Redo")) {
                return false;
            }
            applyAgentMemoryConfig(environment, conversationMemory, conversationMemory.getCurrentStep());
            syncLongTermChanges(conversationMemory, conversationMemory.getCurrentStep(), false);
            return true;
        } else {
            return false;
        }
    }

    /**
     * Commits an undo or redo: CAS from the loaded state and revision (see
     * {@link #undoLoaded}). A write refused by the cluster fence (another node took
     * the conversation over while the edit ran) is a no-op too (409), never an
     * ERROR: the document belongs to the newer holder.
     */
    private boolean storeHistoryEdit(IConversationMemory conversationMemory, Environment environment, ConversationState loadedState,
                                     String what)
            throws ResourceStoreException {
        String conversationId = conversationMemory.getConversationId();
        try {
            if (storeConversationMemoryIfState(conversationMemory, environment, loadedState)) {
                return true;
            }
            LOGGER.warnf("%s of conversation %s aborted: its state or revision changed concurrently (state was %s)", what,
                    sanitize(conversationId), loadedState);
        } catch (ConversationFencedException e) {
            counterFenceRejected();
            LOGGER.warnf("%s of conversation %s aborted: %s", what, sanitize(conversationId), e.getMessage());
        }
        return false;
    }

    /** One undo or redo, applied to the conversation as loaded for it. */
    @FunctionalInterface
    interface HistoryEdit {
        boolean apply(IConversationMemory memory) throws ResourceStoreException;
    }

    /**
     * How long an undo or redo waits for its turn in the coordinator before it is
     * withdrawn and answered as a no-op (409). The acquire timeout of a cluster
     * lease is well inside it, so a lease that never comes is reported by the
     * coordinator first.
     */
    static final long HISTORY_EDIT_WAIT_SECONDS = 120;

    /**
     * Runs an undo or redo on a freshly loaded conversation.
     * <p>
     * On a single node it runs right here, on the REST thread, guarded by the
     * state-and-revision CAS of its write, exactly as before. In cluster mode (A4)
     * it runs through the per-conversation coordinator instead, like a turn: under
     * the conversation's lease, after raising the fence, and with the lease's
     * fencing token on its write. Run outside, it carried no token, so its
     * full-document write could not be fenced, and a turn of the same conversation
     * on another node could interleave with it and lose its write to it after its
     * reply had gone out.
     *
     * @return the edit's result; {@code false} (409) when it could not run: the
     *         lease did not come, the coordinator refused it, the fence could not
     *         be raised, or it waited too long
     */
    boolean editHistoryInOrder(String conversationId, HistoryEdit edit) throws ResourceStoreException, ResourceNotFoundException {
        if (leaseManager == null || !leaseManager.isClustered()) {
            return edit.apply(convertConversationMemorySnapshot(requireSnapshot(conversationId)));
        }
        HistoryEditTask task = new HistoryEditTask(conversationId, edit);
        try {
            conversationCoordinator.submitInOrder(conversationId, task);
        } catch (RuntimeException e) {
            LOGGER.warnf("Undo/redo of conversation %s not queued: %s", sanitize(conversationId), e.getMessage());
            return false;
        }
        return task.await(HISTORY_EDIT_WAIT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * An undo or redo queued in the coordinator. Never throws out of
     * {@link #call()}: a failure is handed to the waiting REST thread, not
     * dead-lettered. An undo is not a turn, and its caller is still there to be
     * told.
     */
    final class HistoryEditTask implements ILeaseAwareTask {
        private static final int PENDING = 0;
        private static final int RUNNING = 1;
        private static final int WITHDRAWN = 2;

        private final AtomicInteger phase = new AtomicInteger(PENDING);
        private final CompletableFuture<Boolean> result = new CompletableFuture<>();
        private final String conversationId;
        private final HistoryEdit edit;
        private volatile LeaseHandle lease;

        HistoryEditTask(String conversationId, HistoryEdit edit) {
            this.conversationId = conversationId;
            this.edit = edit;
        }

        @Override
        public void bindLease(LeaseHandle lease) {
            this.lease = lease;
        }

        @Override
        public Void call() {
            if (!phase.compareAndSet(PENDING, RUNNING)) {
                return null; // withdrawn: the caller already answered 409
            }
            try {
                LeaseHandle held = lease;
                if (held != null && held.fence() != null && !conversationStepRunner.fenceRaised(conversationId, held)) {
                    result.complete(false);
                    return null;
                }
                IConversationMemory memory = convertConversationMemorySnapshot(requireSnapshot(conversationId));
                if (held != null && held.fence() != null) {
                    memory.setFenceToken(held.fence());
                }
                result.complete(edit.apply(memory));
            } catch (Exception | Error e) {
                result.completeExceptionally(e);
            }
            return null;
        }

        @Override
        public void onDiscarded(Throwable cause) {
            if (phase.compareAndSet(PENDING, WITHDRAWN)) {
                LOGGER.warnf("Undo/redo of conversation %s not run: %s", sanitize(conversationId), cause.getMessage());
                result.complete(false);
            }
        }

        boolean await(long timeout, TimeUnit unit) throws ResourceStoreException, ResourceNotFoundException {
            try {
                return result.get(timeout, unit);
            } catch (TimeoutException e) {
                if (phase.compareAndSet(PENDING, WITHDRAWN)) {
                    return false;
                }
                return awaitStarted();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                phase.compareAndSet(PENDING, WITHDRAWN);
                return false;
            } catch (ExecutionException e) {
                throw rethrow(e.getCause());
            }
        }

        /** The edit already started: its own answer, briefly awaited. */
        private boolean awaitStarted() throws ResourceStoreException, ResourceNotFoundException {
            try {
                return result.get(5, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException e) {
                throw rethrow(e.getCause());
            }
        }

        private ResourceStoreException rethrow(Throwable cause) throws ResourceNotFoundException {
            if (cause instanceof ResourceNotFoundException notFound) {
                throw notFound;
            }
            if (cause instanceof ResourceStoreException storeFailure) {
                return storeFailure;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            return new ResourceStoreException(cause.getMessage(), cause);
        }
    }

    // --- Conversation-only overloads (resolve agentId + environment from stored
    // record) ---

    @Override
    public SimpleConversationMemorySnapshot readConversation(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                                             List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException {

        long startTime = System.nanoTime();
        checkNotNull(conversationId, "conversationId");

        try {
            // The current-step read (a chat reload) needs the last step and output and
            // a few totals, not the history: on a slow database link the whole document
            // of a tool-using agent took tens of seconds to arrive. The tail gives the
            // same response — see ConversationMemoryTail. Anything else, including a
            // null returnCurrentStepOnly, takes the full read exactly as before.
            if (Boolean.TRUE.equals(returnCurrentStepOnly)) {
                var tail = requireTail(conversationId);
                var snapshot = tail.snapshot();
                contextLogger.setLoggingContext(contextLogger.createLoggingContext(snapshot.getEnvironment(), snapshot.getAgentId(),
                        conversationId, snapshot.getUserId()));
                return convertSimpleConversationMemorySnapshot(tail, returnDetailed, returningFields);
            }
            var snapshot = requireSnapshot(conversationId);
            var loggingContext = contextLogger.createLoggingContext(snapshot.getEnvironment(), snapshot.getAgentId(), conversationId,
                    snapshot.getUserId());
            contextLogger.setLoggingContext(loggingContext);

            return convertSimpleConversationMemorySnapshot(snapshot, returnDetailed, returnCurrentStepOnly, returningFields);
        } finally {
            recordMetrics(timerConversationLoad, counterConversationLoad, startTime);
        }
    }

    /**
     * The snapshot, or a 404 — never a {@code null} for the caller to dereference.
     *
     * <p>
     * {@code loadConversationMemorySnapshot} answers {@code null} for a
     * conversation that is not there, and the read paths went straight on to call
     * {@code getEnvironment()} on it. So a deleted or mistyped conversation id
     * produced a {@link NullPointerException}, which reached the client as
     * {@code 500 Internal Server Error} plus an error id — from endpoints whose own
     * {@code @APIResponse} promised a 404, and which the troubleshooting
     * documentation tells people to call precisely when something has already gone
     * wrong.
     * </p>
     *
     * <p>
     * Throws {@link ConversationNotFoundException} rather than the checked
     * {@code ResourceNotFoundException} that {@code RestConversationStore}'s twin
     * uses: this is the exception {@link #getConversationState} already raises for
     * the same condition, and it needs no signature change on {@code say} /
     * {@code sayStreaming}. Both map to 404.
     * </p>
     */
    private ConversationMemorySnapshot requireSnapshot(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
        if (snapshot == null) {
            throw new ConversationNotFoundException(String.format("No conversation found! (conversationId=%s)", sanitize(conversationId)));
        }
        return snapshot;
    }

    /** {@link #requireSnapshot}'s twin for the tail read — same 404. */
    private ConversationMemoryTail requireTail(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        var tail = conversationMemoryStore.loadConversationMemoryTail(conversationId);
        if (tail == null) {
            throw new ConversationNotFoundException(String.format("No conversation found! (conversationId=%s)", sanitize(conversationId)));
        }
        return tail;
    }

    @Override
    public ConversationState getStoredConversationState(String conversationId) {
        checkNotNull(conversationId, "conversationId");
        ConversationState conversationState = conversationMemoryStore.getConversationState(conversationId);
        if (conversationState == null) {
            conversationStateCache.remove(conversationId);
            throw new ConversationNotFoundException(String.format("No conversation found! (conversationId=%s)", sanitize(conversationId)));
        }
        cacheConversationState(conversationId, conversationState);
        return conversationState;
    }

    @Override
    public ConversationState getConversationState(String conversationId) {
        checkNotNull(conversationId, "conversationId");

        ConversationState conversationState = conversationStateCache.get(conversationId);
        if (conversationState == null) {
            conversationState = conversationMemoryStore.getConversationState(conversationId);
            cacheConversationState(conversationId, conversationState);
        }

        if (conversationState == null) {
            String message = "No conversation found! (conversationId=%s)";
            message = String.format(message, conversationId);
            throw new ConversationNotFoundException(message);
        }

        return conversationState;
    }

    @Override
    public void say(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly, List<String> returningFields, InputData inputData,
                    boolean rerunOnly, ConversationResponseHandler responseHandler)
            throws Exception {

        requireConversationAccess(conversationId);
        requireInputWithinLimit(inputData);
        var snapshot = requireSnapshot(conversationId);
        refuseIfSoftDeleted(conversationId, snapshot);
        sayKeyed(snapshot.getEnvironment(), snapshot.getAgentId(), conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData,
                rerunOnly, responseHandler, snapshot,
                () -> say(conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, rerunOnly, responseHandler));
    }

    /**
     * The one admission path of a turn that may carry an {@code Idempotency-Key},
     * behind both {@code say} overloads: a duplicate is answered with the turn it
     * duplicates (stored, or still running on this node) instead of running again.
     *
     * @param retry
     *            runs the request again from the top, for a duplicate whose running
     *            turn was refused before it ran
     */
    private void sayKeyed(Environment environment, String agentId, String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                          List<String> returningFields, InputData inputData, boolean rerunOnly, ConversationResponseHandler responseHandler,
                          ConversationMemorySnapshot snapshot, TurnIdempotencyService.Retry retry)
            throws Exception {
        String key = idempotencyKeyOf(inputData, rerunOnly);
        ConversationResponseHandler handler = responseHandler;
        if (key != null) {
            var sink = new TurnIdempotencyService.SnapshotSink() {
                @Override
                public void done(SimpleConversationMemorySnapshot answer) {
                    responseHandler.onComplete(answer);
                }

                @Override
                public void done(SimpleConversationMemorySnapshot answer, boolean cancelRequested) {
                    // A duplicate of a turn somebody stopped hears so, as the owner did.
                    if (cancelRequested) {
                        responseHandler.onCancelRequested();
                    }
                    responseHandler.onComplete(answer);
                }

                @Override
                public void skipped(SimpleConversationMemorySnapshot answer) {
                    responseHandler.onSkipped(answer);
                }
            };
            if (!turnIdempotency.admitOrServe(conversationId, key, inputData.getRequestedTurnDeadlineMs(),
                    () -> storedOutcome(snapshot, key, returnDetailed, returnCurrentStepOnly, returningFields), sink,
                    () -> currentSnapshotOf(conversationId, returnDetailed, returnCurrentStepOnly, returningFields), retry)) {
                return;
            }
            // First sight of the key: this request runs the turn, and everything it
            // hands back is remembered for the duplicates.
            handler = new ConversationResponseHandler() {
                /** See IdempotentStreamingHandler#cancelRequested. */
                private volatile boolean cancelRequested;

                @Override
                public void onCancelRequested() {
                    cancelRequested = true;
                    responseHandler.onCancelRequested();
                }

                @Override
                public void onComplete(SimpleConversationMemorySnapshot answer) {
                    turnIdempotency.complete(conversationId, key, new TurnIdempotencyService.Outcome(answer, false, cancelRequested));
                    responseHandler.onComplete(answer);
                }

                @Override
                public void onSkipped(SimpleConversationMemorySnapshot answer) {
                    turnIdempotency.complete(conversationId, key, new TurnIdempotencyService.Outcome(answer, true));
                    responseHandler.onSkipped(answer);
                }

                @Override
                public void onCallerGone(SimpleConversationMemorySnapshot answer) {
                    // Released, not remembered: the turn never ran, so a retry with the
                    // same key has to run it rather than be told it was skipped.
                    turnIdempotency.abandon(conversationId, key,
                            new IllegalStateException("The turn was not run: its caller had stopped waiting for it"));
                    responseHandler.onCallerGone(answer);
                }
            };
        }
        try {
            say(environment, agentId, conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, rerunOnly, handler,
                    snapshot);
        } catch (Exception | Error e) {
            if (key != null) {
                turnIdempotency.abandon(conversationId, key, e);
            }
            throw e;
        }
    }

    /**
     * The request's idempotency key, or {@code null} when none applies: no header,
     * a rerun (which is not a new input), or the feature switched off.
     */
    private String idempotencyKeyOf(InputData inputData, boolean rerunOnly) {
        if (rerunOnly || inputData == null || turnIdempotency == null || !turnIdempotency.isEnabled()) {
            return null;
        }
        return inputData.getIdempotencyKey();
    }

    /**
     * The stored answer to a turn that already ran under {@code key}: the
     * conversation up to and including the step that recorded it, so a duplicate
     * that arrives after later turns still gets that turn's answer.
     */
    private TurnIdempotencyService.Outcome storedOutcome(ConversationMemorySnapshot snapshot, String key, Boolean returnDetailed,
                                                         Boolean returnCurrentStepOnly, List<String> returningFields) {
        int stepIndex = turnIdempotency.findStoredStep(snapshot, key);
        if (stepIndex < 0) {
            return null;
        }
        var allSteps = snapshot.getConversationSteps();
        var allOutputs = snapshot.getConversationOutputs();
        try {
            if (stepIndex < allSteps.size() - 1) {
                snapshot.setConversationSteps(new ArrayList<>(allSteps.subList(0, stepIndex + 1)));
                snapshot.setConversationOutputs(new ArrayList<>(allOutputs.subList(0, Math.min(allOutputs.size(), stepIndex + 1))));
            }
            var stored = convertSimpleConversationMemorySnapshot(snapshot, returnDetailed, returnCurrentStepOnly, returningFields);
            stored.setEnvironment(snapshot.getEnvironment());
            return new TurnIdempotencyService.Outcome(stored, false);
        } finally {
            snapshot.setConversationSteps(allSteps);
            snapshot.setConversationOutputs(allOutputs);
        }
    }

    private SimpleConversationMemorySnapshot currentSnapshotOf(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                                               List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException {
        var current = requireSnapshot(conversationId);
        var simple = convertSimpleConversationMemorySnapshot(current, returnDetailed, returnCurrentStepOnly, returningFields);
        simple.setEnvironment(current.getEnvironment());
        return simple;
    }

    @Override
    public void requireInputWithinLimit(InputData inputData) {
        if (inputData == null) {
            return;
        }
        if (maxInputChars > 0 && inputData.getInput() != null) {
            int length = inputData.getInput().length();
            if (length > maxInputChars) {
                throw new InputTooLargeException(length, maxInputChars);
            }
        }
        requireExpressionContextWithinLimits(inputData.getContext());
    }

    /**
     * A {@code context} entry of type {@code expressions} is parsed by the
     * property-setter and by every behavior rule with a {@code contextmatcher}, so
     * its length and nesting are bounded like the input text — here, before a turn
     * is paid for, with the same refusal a too-long input gets. The parser enforces
     * the same {@link ExpressionLimits} again, so a surface that skips this check
     * only moves the failure into the turn.
     */
    private void requireExpressionContextWithinLimits(Map<String, Context> context) {
        if (context == null || context.isEmpty()) {
            return;
        }
        ExpressionLimits limits = expressionLimits != null ? expressionLimits : ExpressionLimits.defaults();
        for (var entry : context.entrySet()) {
            Context value = entry.getValue();
            if (value == null || value.getType() != Context.ContextType.expressions || value.getValue() == null) {
                continue;
            }
            try {
                limits.check(value.getValue().toString());
            } catch (ExpressionLimitExceededException e) {
                throw new InputTooLargeException("Context '" + entry.getKey() + "': " + e.getMessage(), e.getMeasured(), e.getLimit());
            }
        }
    }

    @Override
    public void sayStreaming(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly, List<String> returningFields,
                             InputData inputData, StreamingResponseHandler streamingHandler)
            throws Exception {

        requireConversationAccess(conversationId);
        requireInputWithinLimit(inputData);
        var snapshot = requireSnapshot(conversationId);
        refuseIfSoftDeleted(conversationId, snapshot);

        String key = idempotencyKeyOf(inputData, false);
        StreamingResponseHandler handler = streamingHandler;
        if (key != null) {
            var sink = new TurnIdempotencyService.SnapshotSink() {
                @Override
                public void done(SimpleConversationMemorySnapshot answer) {
                    if (endedAsNotStored(answer)) {
                        return;
                    }
                    streamingHandler.onComplete(answer);
                }

                @Override
                public void done(SimpleConversationMemorySnapshot answer, boolean cancelRequested) {
                    if (endedAsNotStored(answer)) {
                        return;
                    }
                    // The turn this request duplicates was cancelled: told before the
                    // snapshot, as the owner's stream is, so an interrupted turn reads as
                    // "cancelled", not as a retryable timeout.
                    if (cancelRequested) {
                        streamingHandler.onCancelRequested();
                    }
                    streamingHandler.onComplete(answer);
                }

                /**
                 * The turn this request duplicates ran but was not stored: this stream ends as
                 * the owner's did, with the not-stored error event and no {@code done},
                 * whichever surface owned the key.
                 */
                private boolean endedAsNotStored(SimpleConversationMemorySnapshot answer) {
                    if (answer == null || !TurnNotStored.isNotStored(answer.getError())) {
                        return false;
                    }
                    streamingHandler.onError(new TurnNotStored.TurnNotStoredException(answer.getError(), answer));
                    return true;
                }

                @Override
                public void skipped(SimpleConversationMemorySnapshot answer) {
                    streamingHandler.onSkipped(answer);
                }
            };
            // A duplicate has no tokens to replay: it is answered with the final
            // snapshot, as the stream's terminal event.
            if (!turnIdempotency.admitOrServe(conversationId, key, inputData.getRequestedTurnDeadlineMs(),
                    () -> storedOutcome(snapshot, key, returnDetailed, returnCurrentStepOnly, returningFields), sink,
                    () -> currentSnapshotOf(conversationId, returnDetailed, returnCurrentStepOnly, returningFields),
                    () -> sayStreaming(conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, streamingHandler))) {
                return;
            }
            handler = new IdempotentStreamingHandler(streamingHandler, turnIdempotency, conversationId, key);
        }
        try {
            sayStreaming(snapshot.getEnvironment(), snapshot.getAgentId(), conversationId, returnDetailed, returnCurrentStepOnly, returningFields,
                    inputData, handler, snapshot);
        } catch (Exception | Error e) {
            if (key != null) {
                turnIdempotency.abandon(conversationId, key, e);
            }
            throw e;
        }
    }

    /**
     * Forwards every event to the caller's stream and reports the terminal one to
     * the idempotency registry, so duplicates of this turn can be answered.
     */
    private static final class IdempotentStreamingHandler implements StreamingResponseHandler {
        private final StreamingResponseHandler delegate;
        private final TurnIdempotencyService idempotency;
        private final String conversationId;
        private final String key;

        IdempotentStreamingHandler(StreamingResponseHandler delegate, TurnIdempotencyService idempotency, String conversationId, String key) {
            this.delegate = delegate;
            this.idempotency = idempotency;
            this.conversationId = conversationId;
            this.key = key;
        }

        @Override
        public void onTaskStart(TaskId taskId, String taskType, int index) {
            delegate.onTaskStart(taskId, taskType, index);
        }

        @Override
        public void onTaskComplete(TaskId taskId, String taskType, long durationMs, Map<String, Object> summary) {
            delegate.onTaskComplete(taskId, taskType, durationMs, summary);
        }

        @Override
        public void onToken(String token) {
            delegate.onToken(token);
        }

        @Override
        public void onCascadeStepStart(int stepIndex, String modelType, String modelName, int totalSteps) {
            delegate.onCascadeStepStart(stepIndex, modelType, modelName, totalSteps);
        }

        @Override
        public void onCascadeEscalation(int fromStep, int toStep, double confidence, double threshold, String reason, long durationMs) {
            delegate.onCascadeEscalation(fromStep, toStep, confidence, threshold, reason, durationMs);
        }

        @Override
        public void onLlmRetry(String reason, int attempt) {
            delegate.onLlmRetry(reason, attempt);
        }

        @Override
        public boolean canRetractStreamedText() {
            return delegate.canRetractStreamedText();
        }

        @Override
        public void onStreamRetracted(String reason, String taskId, int chars) {
            delegate.onStreamRetracted(reason, taskId, chars);
        }

        @Override
        public void onGuardrailTriggered(String type, String phase, String action, String taskId) {
            delegate.onGuardrailTriggered(type, phase, action, taskId);
        }

        @Override
        public void onAttachmentProgress(String fileName, String state, int pagesDone, int pagesTotal) {
            delegate.onAttachmentProgress(fileName, state, pagesDone, pagesTotal);
        }

        @Override
        public void onTurnStarted(String streamingClientDisconnect) {
            delegate.onTurnStarted(streamingClientDisconnect);
        }

        @Override
        public void onTurnBound(Object turn) {
            delegate.onTurnBound(turn);
        }

        @Override
        public void onCancelRequested() {
            cancelRequested = true;
            delegate.onCancelRequested();
        }

        @Override
        public void onGenerationFinished() {
            delegate.onGenerationFinished();
        }

        /**
         * Somebody asked this turn to stop. Reported before {@code onComplete}, and
         * handed to the requests waiting on the same key with the outcome, so they tell
         * an explicit cancel from a turn that timed out, as the owner does.
         */
        private volatile boolean cancelRequested;

        @Override
        public void onComplete(SimpleConversationMemorySnapshot snapshot) {
            idempotency.complete(conversationId, key, new TurnIdempotencyService.Outcome(snapshot, false, cancelRequested));
            delegate.onComplete(snapshot);
        }

        @Override
        public void onError(Throwable error) {
            if (error instanceof TurnNotStored.TurnNotStoredException notStored && notStored.getSnapshot() != null) {
                // The turn ran and its write failed — possibly after it was applied
                // (store_failure, outcome_unknown). Abandoning the key would make every
                // waiter run the input again as if this turn had been refused before it
                // ran; they get the same not-stored answer instead, and read the
                // conversation before retrying as this caller does. An ERROR snapshot is
                // never kept for replay, so a later request with the key runs afresh.
                idempotency.complete(conversationId, key, new TurnIdempotencyService.Outcome(notStored.getSnapshot(), false, cancelRequested));
            } else {
                // A no-op when onComplete already settled the key (the pipeline reports the
                // failed turn's snapshot first, then the error).
                idempotency.abandon(conversationId, key, error);
            }
            delegate.onError(error);
        }

        @Override
        public void onTaskFailed(TaskId taskId, String taskType, long durationMs, String errorType, String errorSummary) {
            delegate.onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary);
        }

        @Override
        public void onTaskFailed(TaskId taskId, String taskType, long durationMs, String errorType, String errorSummary,
                                 RestrictedTaskErrors.Failure restricted) {
            delegate.onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary, restricted);
        }

        @Override
        public void onToolCall(String toolName) {
            delegate.onToolCall(toolName);
        }

        @Override
        public void onToolCall(String toolName, String callId, ToolDisplay display) {
            delegate.onToolCall(toolName, callId, display);
        }

        @Override
        public void onToolResult(String toolName, String callId, String status, long durationMs) {
            delegate.onToolResult(toolName, callId, status, durationMs);
        }

        @Override
        public void onToolResult(String toolName, String callId, String status, long durationMs, String summary) {
            delegate.onToolResult(toolName, callId, status, durationMs, summary);
        }

        @Override
        public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
            idempotency.complete(conversationId, key, new TurnIdempotencyService.Outcome(snapshot, true));
            delegate.onSkipped(snapshot);
        }
    }

    /**
     * Refuses a turn on a conversation that was soft-deleted but is not ENDED, and
     * ends it on the way.
     * <p>
     * Soft delete ends the conversation since this was fixed, but conversations
     * soft-deleted by earlier releases were left READY: their owner (the
     * conversation guard resolves the owner from the archived descriptor) could
     * still drive them, and the retention sweep — which only looks at ENDED
     * conversations — never removed them. This is the lazy migration for those: the
     * first attempt to continue one ends it (HITL-aware, like the delete itself)
     * and answers as for any ended conversation. It costs one descriptor read on
     * the conversation-id entry points (REST, SSE, MCP, Slack, {@code /v1}); the
     * internal agent-driven overloads are not affected.
     */
    private void refuseIfSoftDeleted(String conversationId, ConversationMemorySnapshot snapshot)
            throws ConversationEndedException, ResourceStoreException {
        if (snapshot.getConversationState() == ConversationState.ENDED || !isSoftDeleted(conversationId)) {
            return;
        }
        LOGGER.infof("Conversation %s was deleted before soft delete ended conversations — ending it now", sanitize(conversationId));
        endConversation(conversationId, SOFT_DELETED_ACTOR);
        throw new ConversationEndedException("Conversation has ended!");
    }

    /**
     * No live descriptor, but an archived one: the conversation was soft-deleted.
     */
    private boolean isSoftDeleted(String conversationId) throws ResourceStoreException {
        // The ownership check of this request has usually resolved the descriptor
        // already.
        return ConversationDescriptorMemo.resolve(conversationDescriptorStore, descriptorMemoInstance, conversationId).archived();
    }

    /**
     * Asserts the caller may drive this conversation, throwing
     * {@code ForbiddenException} (403) otherwise. See
     * {@link #conversationAccessGuard} for why the gate sits at this layer.
     * <p>
     * Two deliberate pass-throughs, neither of which weakens an authenticated
     * request:
     * <ul>
     * <li>a {@code null} guard means the bean was constructed outside CDI — only
     * the direct-construction unit tests do that; CDI always injects it in
     * production</li>
     * <li>no active request context means a server-internal caller (e.g. the Slack
     * webhook worker thread) with no principal to compare against — ownership is
     * simply not decidable there, and it was never checked before. Every
     * request-scoped caller (REST, streaming, MCP) still is.</li>
     * </ul>
     */
    private void requireConversationAccess(String conversationId) {
        if (conversationAccessGuard == null) {
            return;
        }
        try {
            conversationAccessGuard.requireConversationOwner(conversationId);
        } catch (ContextNotActiveException e) {
            LOGGER.debugf("No active request context — skipping ownership check for conversation %s", sanitize(conversationId));
        }
    }

    // The four below read the conversation ONCE. They used to load the snapshot to
    // learn its environment and agent, then hand both to the qualified overload,
    // which loaded the same document a second time.

    @Override
    public Boolean isUndoAvailable(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        // requireSnapshot, not the raw load: a missing conversation was a null
        // dereference here, i.e. a 500 where every sibling endpoint answers 404.
        return convertConversationMemorySnapshot(requireSnapshot(conversationId)).isUndoAvailable();
    }

    @Override
    public boolean undo(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        long startTime = System.nanoTime();
        try {
            var environment = requireSnapshot(conversationId).getEnvironment();
            return editHistoryInOrder(conversationId, memory -> undoLoaded(environment, memory));
        } finally {
            recordMetrics(timerConversationUndo, counterConversationUndo, startTime);
        }
    }

    @Override
    public Boolean isRedoAvailable(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        return convertConversationMemorySnapshot(requireSnapshot(conversationId)).isRedoAvailable();
    }

    @Override
    public boolean redo(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        long startTime = System.nanoTime();
        try {
            var environment = requireSnapshot(conversationId).getEnvironment();
            return editHistoryInOrder(conversationId, memory -> redoLoaded(environment, memory));
        } finally {
            recordMetrics(timerConversationRedo, counterConversationRedo, startTime);
        }
    }

    // --- Internal helpers ---

    /**
     * Carries an undo ({@code revert}) or redo of {@code step}'s {@code longTerm}
     * property changes into the user memory store, which the conversation-memory
     * undo cannot reach: a slot the undone turn filled stayed filled in every later
     * conversation.
     * <p>
     * Deliberately conservative. The store is shared with the user's other
     * conversations and agents, so only the entry this step wrote is rewritten: the
     * one at the identity the turn persisted it under (the shared {@code global}
     * row, or this agent's own row — the two can coexist for one key), still
     * holding this step's value, and last written by this conversation. Anything
     * else is left alone, including when that cannot be told apart. The replacement
     * is persisted the way a turn persists it
     * ({@link ConversationGroups#persistedVisibility}), so an undo that reverts a
     * visibility change reverts it in the store too. An entry is only recreated
     * when none exists for the key. Best effort: a store failure is logged, the
     * undo itself stands.
     */
    void syncLongTermChanges(IConversationMemory memory, IConversationMemory.IConversationStep step, boolean revert) {
        // Agent-test conversations never wrote user memory, so an undo has nothing to
        // revert.
        if (userMemoryStore == null || step == null || AgentTestConversations.isTestUserId(memory.getUserId())
                || ReservedPrincipals.hasNoPersistentMemory(memory.getUserId())) {
            return;
        }
        var changes = ConversationMemory.propertyChanges(step);
        if (changes.isEmpty()) {
            return;
        }
        String userId = memory.getUserId();
        String agentId = memory.getAgentId();
        String conversationId = memory.getConversationId();
        AgentConfiguration.UserMemoryConfig config = memory.getUserMemoryConfig();
        List<String> groupIds = ConversationGroups.resolveGroupIds(memory, groupMembershipCheck());
        // What an undo or redo writes back is this conversation's value, with its taint
        // (UserMemoryEntry#origin), as the turn itself would have written it.
        String origin = TurnOrigin.ofConversation(memory.getOrigin(), userId);
        changes.forEach((key, beforeAfter) -> {
            Property stored = revert ? beforeAfter[1] : beforeAfter[0];
            Property target = revert ? beforeAfter[0] : beforeAfter[1];
            boolean storedIsLongTerm = stored != null && stored.getScope() == Property.Scope.longTerm;
            boolean targetIsLongTerm = target != null && target.getScope() == Property.Scope.longTerm;
            if (!storedIsLongTerm && !targetIsLongTerm) {
                return;
            }
            // GDPR bookkeeping and engine keys are never written from a conversation —
            // the store refuses them, as the turn boundary does
            // (Conversation.storePropertiesPermanently). Nor is a document library's
            // memory card, which is the library's.
            if (IUserMemoryStore.isRefusedWriteKey(key) || UserMemoryWriteRules.isDocumentCardKey(key)) {
                return;
            }
            try {
                List<UserMemoryEntry> sameKey = userMemoryStore.getAllEntries(userId).stream()
                        .filter(e -> key.equals(e.key()))
                        .filter(e -> e.visibility() == Visibility.global || Objects.equals(agentId, e.sourceAgentId()))
                        .toList();
                if (storedIsLongTerm) {
                    UserMemoryEntry current = entryWrittenByStep(sameKey, stored, userId, agentId, conversationId, config, groupIds);
                    if (current == null) {
                        return; // changed since this step, or not distinguishable — not ours to rewrite
                    }
                    if (!targetIsLongTerm) {
                        userMemoryStore.deleteEntry(current.id());
                        return;
                    }
                    Visibility visibility = restoredVisibility(target, config, groupIds, current.visibility());
                    List<String> groups = visibility == Visibility.group ? groupIds : List.of();
                    boolean sameIdentity = (visibility == Visibility.global) == (current.visibility() == Visibility.global);
                    if (sameIdentity) {
                        // The row keeps its owner, but the value is the one this
                        // conversation held, so its agent is the writer — on a global
                        // row the owner may be another agent.
                        Object value = UserMemoryEntry.fromProperty(target, userId, agentId, null, Visibility.self).value();
                        userMemoryStore.upsert(new UserMemoryEntry(current.id(), userId, key, value, current.category(), visibility,
                                current.sourceAgentId(), groups, conversationId, false, current.accessCount(), current.createdAt(),
                                current.updatedAt(), agentId).withOrigin(origin));
                    } else if (sameKey.stream().noneMatch(e -> (e.visibility() == Visibility.global) == (visibility == Visibility.global))) {
                        // The entry moves between the shared global row and this agent's
                        // row, which are different documents.
                        userMemoryStore.deleteEntry(current.id());
                        userMemoryStore.upsert(UserMemoryEntry.fromProperty(target, userId, agentId, conversationId, visibility, groups)
                                .withOrigin(origin));
                    }
                    // else: an entry this step did not write already sits where the value
                    // would go — leave both rather than overwrite it.
                } else if (sameKey.isEmpty()) {
                    // The step removed (or never stored) the key; recreate it only when
                    // nothing has taken its place.
                    Visibility visibility = restoredVisibility(target, config, groupIds, Visibility.self);
                    userMemoryStore.upsert(UserMemoryEntry.fromProperty(target, userId, agentId, conversationId, visibility,
                            visibility == Visibility.group ? groupIds : List.of()).withOrigin(origin));
                }
            } catch (Exception e) {
                LOGGER.warnf("Could not %s long-term property '%s' for conversation %s: %s", revert ? "revert" : "re-apply",
                        sanitize(key), sanitize(conversationId), e.getMessage());
            }
        });
    }

    /**
     * The entry {@code step} left for {@code stored}: its value, last written by
     * this conversation, at the identity the turn persisted it under. {@code null}
     * when there is none — or when the identity is unknown (no visibility on the
     * property, no agent config to read the default from) and both rows qualify.
     */
    private static UserMemoryEntry entryWrittenByStep(List<UserMemoryEntry> sameKey, Property stored, String userId, String agentId,
                                                      String conversationId, AgentConfiguration.UserMemoryConfig config,
                                                      List<String> groupIds) {
        Object expected = UserMemoryEntry.fromProperty(stored, userId, agentId, null, Visibility.self).value();
        List<UserMemoryEntry> candidates = sameKey.stream()
                .filter(e -> Objects.equals(e.value(), expected))
                .filter(e -> Objects.equals(conversationId, e.sourceConversationId()))
                .toList();
        if (stored.getVisibility() != null || config != null) {
            boolean global = ConversationGroups.persistedVisibility(stored, config, groupIds) == Visibility.global;
            return candidates.stream().filter(e -> (e.visibility() == Visibility.global) == global).findFirst().orElse(null);
        }
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    /**
     * Where {@code target} is persisted: as a turn would, when its visibility is
     * known. A property without one follows the agent's default — and when that
     * config is unavailable, {@code fallback} is used rather than a guess: the
     * scope the entry already has, or {@code self} for a new one, which never
     * widens who can read it.
     */
    private static Visibility restoredVisibility(Property target, AgentConfiguration.UserMemoryConfig config, List<String> groupIds,
                                                 Visibility fallback) {
        if (target.getVisibility() == null && config == null) {
            return fallback == Visibility.group && groupIds.isEmpty() ? Visibility.self : fallback;
        }
        return ConversationGroups.persistedVisibility(target, config, groupIds);
    }

    /**
     * Undo and redo run outside a turn, so the loaded memory has no
     * {@code userMemoryConfig} (it is applied per turn and never persisted). Reads
     * it from the agent version that ran {@code step} — recorded on the step, since
     * a conversation can move between compatible versions whose defaults differ —
     * so {@link #syncLongTermChanges} persists the way that turn did. A step from
     * before versions were recorded uses the conversation's version. When that
     * version is not deployed it stays unset and the sync falls back to never
     * widening a scope: another version's policy is not the one that governed the
     * step.
     */
    void applyAgentMemoryConfig(Environment environment, IConversationMemory memory, IConversationMemory.IConversationStep step) {
        Integer version = memory.getAgentVersion();
        IData<Integer> ranOn = step == null ? null : step.getLatestData(MemoryKeys.AGENT_VERSION);
        if (ranOn != null && ranOn.getResult() != null) {
            version = ranOn.getResult();
        }
        try {
            IAgent agent = agentFactory.getAgent(environment, memory.getAgentId(), version);
            if (agent != null) {
                memory.setUserMemoryConfig(agent.getUserMemoryConfig());
            }
        } catch (Exception e) {
            LOGGER.debugf("Agent config for conversation %s unavailable for the long-term undo sync: %s",
                    sanitize(memory.getConversationId()), e.getMessage());
        }
    }

    IPropertiesHandler createPropertiesHandler(final String userId, final AgentConfiguration.UserMemoryConfig memoryConfig) {
        return createPropertiesHandler(userId, memoryConfig, memoryConfig != null);
    }

    IPropertiesHandler createPropertiesHandler(final String userId, final AgentConfiguration.UserMemoryConfig memoryConfig,
                                               final boolean memoryToolsEnabled) {
        return createPropertiesHandler(userId, memoryConfig, memoryToolsEnabled, null);
    }

    /**
     * @param provenance
     *            how the conversation's user id was established, for a conversation
     *            that starts now — it decides whether its first turn recalls the
     *            user's document library cards ({@code null}: not verified)
     */
    IPropertiesHandler createPropertiesHandler(final String userId, final AgentConfiguration.UserMemoryConfig memoryConfig,
                                               final boolean memoryToolsEnabled, final ResolutionPrincipal.Provenance provenance) {
        // An agent-test conversation neither reads nor writes long-term user memory:
        // without a store, Conversation skips loadUserProperties at init and
        // storePropertiesPermanently at every turn end. A test must not change what
        // real users have stored, nor pass or fail because of it.
        // An unauthenticated email sender (email-anon:...) is treated the same way: its
        // identity is a forgeable claim, so it must get no memory to read or write —
        // neither through the properties lifecycle nor through the LLM memory tool.
        final boolean noMemory = AgentTestConversations.isTestUserId(userId) || ReservedPrincipals.hasNoPersistentMemory(userId);
        final IUserMemoryStore memoryStore = noMemory ? null : userMemoryStore;
        final boolean toolsEnabled = memoryToolsEnabled && !ReservedPrincipals.hasNoPersistentMemory(userId);
        return new IPropertiesHandler() {
            @Override
            public IUserMemoryStore getUserMemoryStore() {
                return memoryStore;
            }

            @Override
            public OwedMemoryWriter getOwedMemoryWriter() {
                return owedMemoryWriter;
            }

            @Override
            public boolean isLibraryUser() {
                // The library's own identity rule (I2): a self-asserted user id — one
                // shared /v1 key can claim any — is shown no library card, unless the
                // operator allows it. Asked once, by Conversation.init.
                return memoryStore != null && provenance != null
                        && LibraryIdentity.of(userId, provenance, librarySelfAssertedAllowed()).isPresent();
            }

            @Override
            public AgentConfiguration.UserMemoryConfig getUserMemoryConfig() {
                return memoryConfig;
            }

            @Override
            public boolean isMemoryToolsEnabled() {
                return toolsEnabled;
            }

            @Override
            public String getUserId() {
                return userId;
            }

            @Override
            public IAttachmentStore getAttachmentStore() {
                return attachmentStore;
            }

            @Override
            public int getMaxAttachmentsPerTurn() {
                return maxAttachmentsPerTurn;
            }

            @Override
            public AttachmentContextExtractor.PartResolver getAttachmentPartResolver(IConversationMemory memory) {
                return attachmentPartResolver(memory);
            }

            @Override
            public ConversationGroups.MembershipCheck getGroupMembershipCheck() {
                return groupMembershipCheck();
            }

            @Override
            public boolean isSharedDiscussion(String discussionId) {
                return TeamLibraryEnvironment.isShared(teamLibraryEnvironment, discussionId);
            }

            @Override
            public void countLongTermWrite(String outcome) {
                ConversationService.this.countLongTermWrite(outcome);
            }
        };
    }

    /** The resolver of the parts a turn's attachments name, or {@code null}. */
    AttachmentContextExtractor.PartResolver attachmentPartResolver(IConversationMemory memory) {
        // No task is known when a turn arrives: the receiving split is the one an
        // agent gets without split settings - every agent's while no split.* key
        // is available to designers.
        // Resolved per part, so a turn without parts never reads the settings.
        DocumentStructureService structure = documentStructureService;
        if (structure == null) {
            return null;
        }
        AttachmentContextExtractor.PartResolver resolver = (storageRef, conversationId, unit, pages, split) -> structure
                .partResolver(structure.deploymentSplit(), ReadTime.of(memory))
                .resolve(storageRef, conversationId, unit, pages, split);
        return documentProcessing == null
                ? resolver
                : resolver.namingEndedJob((storageRef, conversationId) -> documentProcessing.ended(canonicalRef(storageRef, conversationId)));
    }

    /**
     * The reference the store and the document jobs know a file by: a store may
     * accept other spellings of it. As sent when the store cannot tell.
     */
    private String canonicalRef(String storageRef, String conversationId) {
        if (attachmentStore == null) {
            return storageRef;
        }
        try {
            String root = attachmentStore.rootOf(storageRef, conversationId);
            return root == null ? storageRef : root;
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("The root of an attachment could not be read: %s", sanitize(e.getMessage()));
            return storageRef;
        }
    }

    /** Whether a standing team's scheduled run starts this conversation. */
    private boolean startsForCadenceRun(Map<String, Context> context) {
        LiveDiscussionRegistry registry = liveDiscussionRegistry;
        return registry != null && registry.get(groupConversationIdOf(context)).filter(LiveDiscussionRegistry::isCadenceRun).isPresent();
    }

    /**
     * Confirms an earlier step's {@code groupId} against the running discussion, or
     * {@code null} when no registry is wired (direct construction in tests), in
     * which case only the current step's {@code groupId} counts.
     */
    private ConversationGroups.MembershipCheck groupMembershipCheck() {
        LiveDiscussionRegistry registry = liveDiscussionRegistry;
        return registry != null ? registry::isLiveMember : null;
    }

    /**
     * Works out how much this conversation's user id is worth, without changing
     * {@link #startConversation}'s signature — a dozen call sites would otherwise
     * have to answer a question only two of them could.
     * <p>
     * Two sources, in order:
     * <ul>
     * <li><b>A principal already bound to this thread</b> means the conversation is
     * being spawned from inside a running pipeline turn (a sub-agent, a delegate, a
     * group member). Such a thread has no request to judge by, so deriving would
     * wrongly downgrade every child; the child inherits the parent's provenance
     * instead. Only for the SAME user — a child opened under a different id is a
     * different subject, and inheriting a verification that was never about them is
     * how one user's grant would be reachable from another's conversation.</li>
     * <li><b>Otherwise the authenticated caller</b>, and only when their principal
     * name IS this conversation's user id. A caller who opens a conversation on
     * behalf of some other id has asserted that id, not proved it — which is
     * exactly what the {@code /v1} adapter does with {@code X-OpenWebUI-User-Id},
     * since that surface authenticates a shared key rather than a person.</li>
     * </ul>
     */
    private ResolutionPrincipal deriveResolutionPrincipal(String conversationUserId, CallerIdentity caller, String contextOrigin,
                                                          Set<String> contextCeiling) {
        ResolutionPrincipal inherited = currentResolutionPrincipal();
        // The origin taint, unlike the provenance, is inherited whatever the child's
        // user id: it only restricts, and a delegate under another id is exactly the
        // hop a mail-started turn would use to get around it (email plan v3 §5.3).
        String origin = TurnOrigin.combine(TurnOrigin.current(), contextOrigin);
        // The tool ceiling likewise: a delegate runs under its parent's sender role.
        Set<String> ceiling = TurnToolCeiling.intersect(inherited == null ? null : inherited.toolCeiling(), contextCeiling);
        if (inherited != null) {
            boolean sameSubject = conversationUserId != null && conversationUserId.equals(inherited.userId());
            return new ResolutionPrincipal(conversationUserId,
                    sameSubject ? inherited.provenance() : ResolutionPrincipal.Provenance.SELF_ASSERTED, origin, ceiling);
        }
        boolean verified = caller != null && caller.userId() != null && !caller.userId().isBlank()
                && caller.userId().equals(conversationUserId);
        return new ResolutionPrincipal(conversationUserId,
                verified ? ResolutionPrincipal.Provenance.VERIFIED : ResolutionPrincipal.Provenance.SELF_ASSERTED, origin, ceiling);
    }

    private ResolutionPrincipal currentResolutionPrincipal() {
        return resolutionPrincipalContext == null ? null : resolutionPrincipalContext.current();
    }

    private void bindResolutionPrincipal(ResolutionPrincipal principal) {
        if (resolutionPrincipalContext != null) {
            resolutionPrincipalContext.bind(principal);
        }
    }

    /**
     * Binds (or, with {@code null}, unbinds) the caller for the synchronous
     * CONVERSATION_START turn. The counterpart of {@link #bindResolutionPrincipal}:
     * the two bindings answer different questions — who is driving the request,
     * whose conversation this is — and both have to be live while that turn's tools
     * resolve credentials.
     */
    private void bindCallerIdentity(CallerIdentity caller) {
        if (callerIdentityContext != null) {
            callerIdentityContext.bind(caller);
        }
    }

    /**
     * Wraps a turn so the conversation's own principal is bound while it executes,
     * and unbound the moment it stops.
     * <p>
     * The pipeline runs on a pooled thread, so this is the only thing standing
     * between one conversation's owner and the next turn to land on that thread.
     * {@code ResolutionPrincipalContext} restores the previous binding in a
     * {@code finally} for exactly that reason.
     * <p>
     * Both halves come from the STORED memory rather than from the request that
     * triggered the turn. A request tells you who is driving; only the conversation
     * tells you whose credentials the turn may spend, and the two are different
     * people whenever somebody acts on another user's conversation.
     * <p>
     * The turn is also bound as this conversation's work
     * ({@link ApprovedCallScope#asTurnOf}), so a turn that an approved tool call of
     * another conversation runs inline never states that approval as its own.
     */
    private Callable<Void> withResolutionPrincipal(IConversationMemory conversationMemory, Callable<Void> turn) {
        Callable<Void> executeConversation = ApprovedCallScope.asTurnOf(conversationMemory.getConversationId(), turn);
        if (resolutionPrincipalContext == null) {
            return executeConversation;
        }
        var principal = new ResolutionPrincipal(conversationMemory.getUserId(), conversationMemory.getResolutionProvenance(),
                conversationMemory.getOrigin(), conversationMemory.getToolCeiling());
        return resolutionPrincipalContext.withPrincipal(principal, executeConversation);
    }

    /**
     * The agent version the next turn of this conversation runs on.
     * <p>
     * A conversation with a compatibility generation runs on the highest version of
     * that generation that is {@code READY} on this node, moving to it if that is
     * not where it is — a newer compatible version as soon as it is deployed, or an
     * older one when the newer one was undeployed (a rollback) or has not reached
     * this node yet. "Compatible" is declared in both directions for exactly that
     * reason.
     * <p>
     * Everything else takes today's path, {@link #getAgent}: a conversation without
     * a generation (pinned), a paused one (a resume must finish on the version that
     * paused it; {@code say} refuses those anyway), and one whose generation has no
     * version ready here — which deploys its own version on demand, as it always
     * did.
     */
    IAgent resolveConversationAgent(Environment environment, IConversationMemory memory) throws ServiceException, IllegalAccessException {
        Integer generation = memory.getCompatibilityGeneration();
        if (generation != null && memory.getConversationState() != ConversationState.AWAITING_HUMAN) {
            IAgent candidate = agentFactory.getLatestReadyAgentOfGeneration(environment, memory.getAgentId(), generation);
            if (candidate != null) {
                if (!Objects.equals(candidate.getAgentVersion(), memory.getAgentVersion())) {
                    moveToAgentVersion(memory, candidate.getAgentVersion(), generation);
                }
                return candidate;
            }
        }
        return getAgent(environment, memory.getAgentId(), memory.getAgentVersion());
    }

    private void moveToAgentVersion(IConversationMemory memory, Integer toVersion, Integer generation) {
        Integer fromVersion = memory.getAgentVersion();
        memory.switchAgentVersion(toVersion);
        LOGGER.infof("Conversation %s moves from version %s to version %s of agent %s (compatibility generation %s)",
                sanitize(memory.getConversationId()), fromVersion, toVersion, sanitize(memory.getAgentId()), generation);
    }

    /**
     * A queued turn is rebuilt over the reloaded document when another turn
     * committed while it waited (see {@code ConversationStepRunner.TurnBuilder}).
     * That document holds the version it was stored on, not the one resolved for
     * this turn, so it moves there too — the agent that runs the turn is the one
     * resolved for it. Only within the conversation's own generation: a
     * conversation that does not follow versions was resolved to its own.
     */
    static void adoptResolvedAgentVersion(IConversationMemory memory, IAgent agent) {
        Integer resolved = agent.getAgentVersion();
        Integer generation = memory.getCompatibilityGeneration();
        if (resolved != null && !Objects.equals(resolved, memory.getAgentVersion()) && generation != null
                && generation.equals(agent.getCompatibilityGeneration())) {
            memory.switchAgentVersion(resolved);
        }
    }

    /**
     * Once a turn has run on another version than the conversation was stored on:
     * count the move, and point the descriptor — which names the agent version too,
     * and which conversation listings filter on — at the version it ran on.
     * <p>
     * After the turn rather than when the version is resolved: a turn refused
     * between the two (quota, a queued turn skipped) must not leave the descriptor
     * naming a version the conversation never ran on.
     * <p>
     * A failed descriptor update is remembered on the memory, which this turn
     * persists after this runs, and retried by later turns until it succeeds —
     * otherwise every later turn, already on the new version, would see nothing to
     * do and the listings would name the old version for good. The conversation
     * runs on the right version either way.
     */
    void recordAgentVersionMove(IConversationMemory memory, Integer storedVersion) {
        Integer ranOn = memory.getAgentVersion();
        if (ranOn == null) {
            return;
        }
        if (!Objects.equals(ranOn, storedVersion)) {
            counterAgentVersionSwitch.increment();
        }
        Integer stale = memory.getStaleDescriptorAgentVersion();
        Integer named = stale != null ? stale : storedVersion;
        if (Objects.equals(ranOn, named)) {
            memory.setStaleDescriptorAgentVersion(null);
            return;
        }
        try {
            conversationSetup.updateConversationAgentVersion(memory.getConversationId(), memory.getAgentId(), ranOn);
            memory.setStaleDescriptorAgentVersion(null);
        } catch (Exception e) {
            memory.setStaleDescriptorAgentVersion(named);
            LOGGER.warnf("Conversation %s runs on version %s of agent %s, but its descriptor still names version %s; the next turn retries: %s",
                    sanitize(memory.getConversationId()), ranOn, sanitize(memory.getAgentId()), named, e.getMessage());
        }
    }

    /**
     * A turn whose persist failed: its answer must not be replayed to an
     * {@code Idempotency-Key} retry — see
     * {@link TurnIdempotencyService#forgetUnpersisted}.
     */
    void forgetUnpersistedTurn(String conversationId) {
        if (turnIdempotency != null) {
            turnIdempotency.forgetUnpersisted(conversationId);
        }
    }

    /**
     * GDPR Art. 18 — whether processing is restricted for {@code userId}; for the
     * HITL resume, which applies the same admission rule as start and say.
     *
     * @throws ProcessingRestrictionUnavailableException
     *             when the restriction cannot be read (fail closed)
     */
    boolean isProcessingRestricted(String userId) {
        return gdprComplianceService != null && gdprComplianceService.isProcessingRestricted(userId);
    }

    /**
     * A cancelled turn ends its pipeline through the same stop path as
     * {@code STOP_CONVERSATION}, so its memory — and the snapshot the caller is
     * about to receive — says {@code ENDED}. What the store records is
     * {@code EXECUTION_INTERRUPTED}
     * ({@code ConversationStepRunner.settleCancelledTurn}), unless the conversation
     * really was ended (an end raises the same cancel flag). The caller was told
     * the conversation had ended while the next turn was accepted. Report what the
     * store will hold instead.
     * <p>
     * A cancel that lands while a task runs (the streamed model call is stopped at
     * once) makes the task throw, and the turn ends {@code ERROR} instead. That is
     * the cancel's own consequence, not a failure: the step runner discards the
     * turn and records {@code EXECUTION_INTERRUPTED} all the same, so it is
     * reported as such too, without the error the stop produced.
     */
    void reportCancelledTurnAsInterrupted(String conversationId, IConversationMemory memory, SimpleConversationMemorySnapshot snapshot) {
        ConversationState state = snapshot.getConversationState();
        if (!memory.isCancelled() || state != ConversationState.ENDED && state != ConversationState.ERROR) {
            return;
        }
        ConversationState stored;
        try {
            stored = conversationMemoryStore.getConversationState(conversationId);
        } catch (RuntimeException e) {
            stored = null;
        }
        if (state == ConversationState.ERROR) {
            snapshot.setError(null);
        }
        snapshot.setConversationState(stored == ConversationState.ENDED ? ConversationState.ENDED : ConversationState.EXECUTION_INTERRUPTED);
    }

    IAgent getAgent(Environment environment, String agentId, Integer agentVersion) throws ServiceException, IllegalAccessException {

        IAgent agent = agentFactory.getAgent(environment, agentId, agentVersion);
        if (agent == null) {
            // Deployed on demand even when the deployment record says "undeployed". Only
            // existing conversations get here, pinned to this version, and the version
            // cleanup undeploys an old version whose only open conversations are paused
            // (AWAITING_HUMAN does not count as active) — as does retiring a version whose
            // conversations can move on, while a resume must still finish on the version
            // that paused it. Refusing those would strand every pending approval of the
            // previous version at the next deploy.
            //
            // But never an agent that was deleted. A delete tombstones the current
            // version only and an older one stays readable from history, so the
            // deletion is checked here rather than left to the version read.
            if (isDeleted(agentId)) {
                LOGGER.infof("Agent %s was deleted: its version %s is not deployed again for an existing conversation", sanitize(agentId),
                        agentVersion);
                return null;
            }
            agentFactory.deployAgent(environment, agentId, agentVersion, null);
            agent = agentFactory.getAgent(environment, agentId, agentVersion);
        }

        return agent;
    }

    /**
     * Whether the agent has no current version any more, which is what a delete
     * leaves behind (soft or permanent). A store that cannot answer is not a
     * delete: the deploy that follows fails on the same store by itself.
     */
    private boolean isDeleted(String agentId) {
        try {
            agentStore.getCurrentResourceId(agentId);
            return false;
        } catch (ResourceNotFoundException e) {
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ─── Turn execution ───
    //
    // Bodies moved to ConversationStepRunner (R3 step 2). Declared delegators kept:
    // the characterization suites reach several of these through getDeclaredMethod
    // on this class, and ConversationHitlService calls the rest by name.

    private IDiscardableTask processConversationStep(Environment environment, IConversationMemory conversationMemory, String conversationId,
                                                     Map<String, String> loggingContext, ConversationStepRunner.TurnBuilder turnBuilder,
                                                     boolean rebuildWhenSuperseded, Consumer<IConversationMemory> skipNotifier,
                                                     ProcessingTurn processingTurn, InputData inputData, boolean rerun, IAgent agent)
            throws Exception {
        // A continuation carries on the turn that asked for it, withheld if that one
        // was.
        Integer continuation = inputData == null ? null : inputData.getContinuationNumber();
        boolean continuesWithheld = continuation != null && ConversationContinuations.decidedWithheld(conversationMemory, continuation);
        return CallerIdentityContext.withCredentialsWithheldIf(continuesWithheld, () -> {
            Map<String, Object> descriptor = describeTurn(environment, conversationMemory, conversationId, inputData, rerun, agent);
            return conversationStepRunner.processConversationStep(environment, conversationMemory, conversationId, loggingContext,
                    continuation == null ? turnBuilder : continuationBuilder(turnBuilder, continuation, descriptor),
                    rebuildWhenSuperseded, skipNotifier, processingTurn, descriptor);
        });
    }

    /**
     * Decides again, over the memory each build is given, whether a continuation
     * runs withheld: one that waited in the queue is rebuilt over a newer
     * conversation, whose step for this number may have run differently. A turn
     * already withheld when it was admitted stays so.
     */
    private ConversationStepRunner.TurnBuilder continuationBuilder(ConversationStepRunner.TurnBuilder turnBuilder, int continuation,
                                                                   Map<String, Object> descriptor) {
        return memory -> {
            Callable<Void> turn = turnBuilder.build(memory);
            if (!ConversationContinuations.decidedWithheld(memory, continuation)) {
                return turn;
            }
            descriptor.put("credentialsWithheld", true);
            return () -> {
                callWithheld(turn);
                return null;
            };
        };
    }

    /**
     * What a dead letter of this turn records, so an operator can replay it as a
     * new turn: the conversation, agent and environment, the user, and — unless
     * {@code eddi.coordinator.dead-letter.capture-input=false} — the input and its
     * context.
     * <p>
     * The capture happens <em>before</em> the pipeline runs, so the
     * {@code scope: secret} scrub a property-setter step would apply cannot have
     * happened yet. Two measures stand in for it (L6 of the 2026-10-15 security
     * review): a turn is recorded as {@code secretInput} — without input or context
     * — not only when the client flagged it so but also whenever the agent's
     * workflows carry any {@code scope: secret} instruction, because such an agent
     * expects secrets in its input and the client cannot be relied on to flag each
     * one; and the input that is kept passes through {@link SecretRedactionFilter},
     * so a credential-shaped token in an ordinary turn is masked rather than
     * retained for the dead letter's lifetime.
     *
     * @param agent
     *            the agent the turn runs on, as {@code say} resolved it — no second
     *            lookup here, this is the hot path. {@code null} is treated as an
     *            agent that expects secrets: a dead letter that cannot be replayed
     *            beats one that holds what it should not
     */
    Map<String, Object> describeTurn(Environment environment, IConversationMemory memory, String conversationId, InputData inputData,
                                     boolean rerun, IAgent agent) {
        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("conversationId", conversationId);
        turn.put("agentId", memory.getAgentId());
        turn.put("agentVersion", memory.getAgentVersion());
        turn.put("environment", environment == null ? null : environment.toString());
        turn.put("userId", memory.getUserId());
        turn.put("rerun", rerun);
        // The email-origin taint this turn runs under, so a replay of it runs under the
        // same one (email plan v3 section 5.3): the origin otherwise reaches the memory
        // only when the turn builder runs, which a failed turn may never have reached.
        String origin = TurnOrigin.combine(TurnOrigin.combine(TurnOrigin.current(),
                TurnOrigin.fromContext(inputData == null ? null : inputData.getContext())), memory.getOrigin());
        if (origin != null) {
            turn.put("origin", origin);
        }
        Set<String> ceiling = TurnToolCeiling.intersect(TurnToolCeiling.intersect(TurnToolCeiling.current(),
                TurnToolCeiling.fromContext(inputData == null ? null : inputData.getContext())), memory.getToolCeiling());
        if (ceiling != null) {
            turn.put("toolCeiling", List.copyOf(new TreeSet<>(ceiling)));
        }
        // A turn an A2A peer sent, so a replay of it marks the conversation too: a
        // failed
        // turn may never have reached the builder that stores the mark.
        if (memory.isA2aPeer() || A2AConversations.isPeerContext(inputData == null ? null : inputData.getContext())) {
            turn.put(A2AConversations.CONTEXT_PEER, true);
        }
        // A turn that runs with credentials withheld is replayed that way.
        if (turnRunsWithheld() || rerun && rerunRunsWithheld(memory)) {
            turn.put("credentialsWithheld", true);
        }
        if (captureDeadLetterInput && inputData != null) {
            if (isSecretInput(inputData) || agent == null || agent.hasSecretPropertyInstructions()) {
                // A turn the client flagged secretInput, or one addressed to an agent
                // with a scope: secret instruction: its input must not sit in a dead
                // letter for days. Recorded as such, without input or context — so it can
                // be discarded but not replayed.
                turn.put("secretInput", true);
                return turn;
            }
            turn.put("input", SecretRedactionFilter.redact(inputData.getInput()));
            if (inputData.getContext() != null && !inputData.getContext().isEmpty()) {
                turn.put("context", redactContext(inputData.getContext()));
            }
        }
        return turn;
    }

    private static boolean isSecretInput(InputData inputData) {
        var context = inputData.getContext();
        Context flag = context == null ? null : context.get("secretInput");
        return flag != null && "true".equals(String.valueOf(flag.getValue()));
    }

    /**
     * The turn's context, fit for a dead letter. An entry the client marked
     * {@code secret}, or whose key names a credential ({@code password},
     * {@code token}, …), is dropped outright: the filter sees only the value and an
     * ordinary password has no shape it can recognise. Every other entry has its
     * string leaves — including those inside a structured (object) value — run
     * through {@link SecretRedactionFilter}, with the same credential-key rule
     * applied inside maps. The live turn is never touched: a changed entry is a
     * copy.
     */
    private static Map<String, Context> redactContext(Map<String, Context> context) {
        Map<String, Context> redacted = new LinkedHashMap<>();
        context.forEach((key, value) -> {
            if (value == null) {
                redacted.put(key, null);
                return;
            }
            if (Boolean.TRUE.equals(value.getSecret()) || SecretRedactionFilter.isCredentialFieldName(key)) {
                return;
            }
            Object clean = redactValue(value.getValue());
            if (clean == value.getValue()) {
                redacted.put(key, value);
            } else {
                Context copy = new Context(value.getType(), clean);
                copy.setServerGenerated(value.isServerGenerated());
                copy.setSecret(value.getSecret());
                redacted.put(key, copy);
            }
        });
        return redacted;
    }

    /**
     * Redacts the string leaves of a context value, structured or not. Returns the
     * very same object when nothing changed, so the caller can tell a copy from the
     * original without comparing contents.
     */
    private static Object redactValue(Object value) {
        if (value instanceof String text) {
            String clean = SecretRedactionFilter.redact(text);
            return clean.equals(text) ? value : clean;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            boolean changed = false;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object entryValue = entry.getValue();
                Object clean;
                if (entry.getKey() instanceof String name && SecretRedactionFilter.isCredentialFieldName(name)) {
                    clean = SecretRedactionFilter.REDACTED;
                } else {
                    clean = redactValue(entryValue);
                }
                changed |= clean != entryValue;
                copy.put(entry.getKey(), clean);
            }
            return changed ? copy : value;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            boolean changed = false;
            for (Object element : list) {
                Object clean = redactValue(element);
                changed |= clean != element;
                copy.add(clean);
            }
            return changed ? copy : value;
        }
        return value;
    }

    /**
     * Cluster mode: the turn was stopped because this node lost the conversation's
     * lease while it ran. It is never stored (another node holds the conversation)
     * and is dead-lettered, so its caller must not get the reply of a turn that
     * will not exist: it is answered as not processed, busy (409 with
     * {@code Retry-After} over REST), like a turn that never got the lease; a
     * stream ends with an error event instead of {@code done}. The snapshot is
     * marked {@code IN_PROGRESS} for that, and the conversation state is not cached
     * from it.
     */
    boolean stoppedByLeaseLoss(String conversationId, IConversationMemory memory, SimpleConversationMemorySnapshot snapshot) {
        if (!memory.isCancelled() || !conversationStepRunner.isLeaseLost(conversationId, memory)) {
            return false;
        }
        snapshot.setConversationState(ConversationState.IN_PROGRESS);
        return true;
    }

    /** A turn's write was refused by the cluster fence (cluster mode only). */
    void counterFenceRejected() {
        counterFenceRejected.increment();
    }

    /**
     * Hands a clean turn to the OUTPUT_MATCH alert hook (a cache check, usually
     * nothing more).
     */
    void reportCleanTurn(IConversationMemory memory) {
        OutputMatchHook hook = outputMatchHook;
        if (hook != null) {
            hook.onCleanTurn(memory);
        }
    }

    /** Hands a bad turn outcome to the alert hook; never throws. */
    void reportTurnOutcome(TurnOutcome outcome) {
        Event<TurnOutcome> event = turnOutcomeEvent;
        if (event != null) {
            event.fire(outcome);
        }
    }

    /**
     * Hands a finished turn — clean, failed or paused — to Agent Health, which
     * copies what it needs and writes on its own worker. Independent of the alert
     * hook and of {@code eddi.alerts.enabled}; never throws.
     *
     * @param committed
     *            the turn's snapshot was stored. {@code false} records a completed
     *            turn unsettled (see {@link HealthTurnRecorder#record}); a failed
     *            turn is still recorded, but marks no execution discarded — the
     *            conversation keeps them. Other waits ignore it
     */
    void reportHealthTurn(IConversationMemory memory, ConversationStepRunner.TurnWait wait, long durationMs, boolean committed) {
        reportHealthTurn(memory, null, wait, durationMs, committed);
    }

    /**
     * As above, naming the conversation when the memory does not carry its id yet
     * (the start turn, recorded once stored).
     */
    void reportHealthTurn(IConversationMemory memory, String conversationId, ConversationStepRunner.TurnWait wait, long durationMs) {
        reportHealthTurn(memory, conversationId, wait, durationMs, true);
    }

    void reportHealthTurn(IConversationMemory memory, String conversationId, ConversationStepRunner.TurnWait wait, long durationMs,
                          boolean committed) {
        HealthTurnRecorder recorder = healthTurnRecorder;
        if (recorder == null || memory == null) {
            return;
        }
        try {
            // An abandoned wait: the turn may still run, and what it leaves is unknown.
            boolean abandoned = wait == ConversationStepRunner.TurnWait.TIMED_OUT || wait == ConversationStepRunner.TurnWait.INTERRUPTED;
            // A completed turn whose snapshot was not stored is unsettled. A failed one is
            // recorded as failed either way — a failed resume or rerun keeps its step's
            // execution id, and an insert-only row would leave the paused or earlier row
            // standing — but discards nothing unless its snapshot was stored: the
            // conversation still holds the executions its step lists.
            boolean settledByStore = wait != ConversationStepRunner.TurnWait.COMPLETED || committed;
            boolean discards = wait != ConversationStepRunner.TurnWait.FAILED || committed;
            recorder.record(memory, conversationId, ConversationStepRunner.classifyTurnOutcome(memory, wait), durationMs, abandoned,
                    settledByStore, discards);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not hand a turn to Agent Health: %s", e.getMessage());
        }
    }

    boolean waitForExecutionFinishOrTimeout(Map<String, String> loggingContext, String conversationId,
                                            IConversationMemory memory, Future<Void> future) {
        return conversationStepRunner.waitForExecutionFinishOrTimeout(loggingContext, conversationId, memory, future);
    }

    /**
     * See {@link ConversationStepRunner#tellTurnItsEnd}; a resumed turn has no
     * caller's limit.
     */
    void tellTurnItsEnd(IConversationMemory memory) {
        conversationStepRunner.tellTurnItsEnd(memory, 0);
    }

    /** See {@link ConversationStepRunner#waitForExecutionFinishOrTimeout}. */
    boolean waitForExecutionFinishOrTimeout(Map<String, String> loggingContext, String conversationId,
                                            IConversationMemory memory, Future<Void> future, BooleanSupplier committed) {
        return conversationStepRunner.waitForExecutionFinishOrTimeout(loggingContext, conversationId, memory, future, committed);
    }

    /** See {@link ConversationStepRunner#fenceRaised}. */
    boolean fenceRaised(String conversationId, LeaseHandle lease) {
        return conversationStepRunner.fenceRaised(conversationId, lease);
    }

    void refreshCachedState(String conversationId) {
        conversationStepRunner.refreshCachedState(conversationId);
    }

    ConversationState committedStateOrError(String conversationId) {
        return conversationStepRunner.committedStateOrError(conversationId);
    }

    void logConversationError(Map<String, String> loggingContext, String conversationId, Throwable t) {
        conversationStepRunner.logConversationError(loggingContext, conversationId, t);
    }

    private IConversationMemory loadAndValidateConversationMemory(String agentId, String conversationId)
            throws ResourceStoreException, ResourceNotFoundException, AgentMismatchException {
        return conversationStepRunner.loadAndValidateConversationMemory(agentId, conversationId);
    }

    private IConversationMemory loadConversationMemory(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        return conversationStepRunner.loadConversationMemory(conversationId);
    }

    @Override
    public boolean resetConversationState(String conversationId, ConversationState expectedState, ConversationState targetState)
            throws ResourceStoreException {
        if (conversationMemoryStore.compareAndSetState(conversationId, expectedState, targetState)) {
            cacheConversationState(conversationId, targetState);
            return true;
        }
        conversationStepRunner.refreshCachedState(conversationId);
        return false;
    }

    /**
     * A queued turn was dropped because its caller had stopped waiting
     * ({@code eddi_turn_skipped_total{reason="caller_timed_out"}}).
     */
    void countTurnSkippedForCaller() {
        meterRegistry.counter("eddi.turn.skipped", "reason", "caller_timed_out").increment();
    }

    /**
     * Completes a turn towards the client — the single place that decides WHEN the
     * sync response / streaming {@code done} may be sent.
     * <p>
     * <b>Ordering contract.</b> No turn is delivered here. Its memory is only
     * written afterwards by the runtime's {@code onComplete}
     * ({@code ConversationStepRunner.runGuardedConversationStep}), so the delivery
     * is deferred and runs from that persistence step once the write's outcome is
     * known:
     * <ul>
     * <li>stored — the snapshot is delivered as it is (a pause with the state the
     * store really holds, so a pause that was not committed is reported as what it
     * became, never as a phantom pause);</li>
     * <li>not stored (the write failed: document too large, a data error, a fence,
     * a revision conflict, any driver failure) — the snapshot is marked
     * {@code ERROR} with a {@link TurnNotStored} error and handed to
     * {@code notStoredCompletion}, never delivered as done;</li>
     * <li>discarded (cancelled, abandoned) — the snapshot carries the state the
     * store holds.</li>
     * </ul>
     * Delivered from the pipeline's callback, before the write, a turn whose write
     * then failed was answered 200/{@code READY} although it did not exist (A1);
     * the price of the order is the write's latency on every answer. The state
     * cache is updated from the delivered state. The delivery runs at most once;
     * the turn's {@code finally} and its failure callback flush a still-pending
     * one, so the stream always terminates.
     */
    private void completeTurn(ProcessingTurn processingTurn, String conversationId, SimpleConversationMemorySnapshot memorySnapshot,
                              Consumer<SimpleConversationMemorySnapshot> clientCompletion,
                              Consumer<SimpleConversationMemorySnapshot> notStoredCompletion) {
        processingTurn.deferredDelivery.defer(committedState -> {
            TurnError notStored = processingTurn.deferredDelivery.notStored();
            if (notStored != null) {
                // S4: carries no answer — every surface (MCP, Slack, sub-agent tools,
                // group members) reads the turn as failed, none as a reply.
                TurnNotStored.withoutAnswer(memorySnapshot, notStored);
                processingTurn.release();
                notStoredCompletion.accept(memorySnapshot);
                return;
            }
            if (committedState != null) {
                memorySnapshot.setConversationState(committedState);
            }
            cacheConversationState(conversationId, memorySnapshot.getConversationState());
            processingTurn.release();
            clientCompletion.accept(memorySnapshot);
        });
    }

    /**
     * A turn ran but its write failed ({@code eddi_turn_not_stored_total}, tagged
     * by {@link TurnNotStored.Reason#tag()}). Never throws.
     */
    void countTurnNotStored(TurnNotStored.Reason reason) {
        try {
            Counter counter = meterRegistry.counter("eddi.turn.not_stored", "reason", reason.tag());
            if (counter != null) {
                counter.increment();
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not count a turn that was not stored: %s", e.getMessage());
        }
    }

    /**
     * A deferred long-term memory write that failed after its turn was stored, or
     * was dropped with a turn that was not
     * ({@code eddi_turn_long_term_writes_total}, tag {@code outcome}). Never
     * throws.
     */
    void countLongTermWrite(String outcome) {
        try {
            Counter counter = meterRegistry.counter("eddi.turn.long_term_writes", "outcome", outcome);
            if (counter != null) {
                counter.increment();
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not count a long-term memory write: %s", e.getMessage());
        }
    }

    void cacheConversationState(String conversationId, ConversationState conversationState) {
        conversationStepRunner.cacheConversationState(conversationId, conversationState);
    }

    boolean storeConversationMemoryIfState(IConversationMemory conversationMemory, Environment environment,
                                           ConversationState expectedState)
            throws ResourceStoreException {
        return conversationStepRunner.storeConversationMemoryIfState(conversationMemory, environment, expectedState);
    }

    /**
     * As above; {@code onStored} runs after the write, before the deferred
     * long-term writes.
     */
    boolean storeConversationMemoryIfState(IConversationMemory conversationMemory, Environment environment,
                                           ConversationState expectedState, Runnable onStored)
            throws ResourceStoreException {
        return conversationStepRunner.storeConversationMemoryIfState(conversationMemory, environment, expectedState, false, onStored);
    }

    private static void checkConversationMemoryNotNull(IConversationMemory conversationMemory, String conversationId) {
        ConversationStepRunner.checkConversationMemoryNotNull(conversationMemory, conversationId);
    }

    static void validateParams(Environment environment, String agentId, String conversationId) {
        checkNotNull(environment, "environment");
        checkNotNull(agentId, "agentId");
        checkNotNull(conversationId, "conversationId");
    }

    void recordMetrics(Timer timer, Counter counter, long startTime) {
        counter.increment();
        timer.record(System.nanoTime() - startTime, TimeUnit.NANOSECONDS);
    }

    // ─── HITL surface ───
    //
    // Bodies moved to ConversationHitlService (R3 step 1). These stay as declared
    // delegators: cancelConversation, resumeConversation,
    // getConversationMemorySnapshot and listPendingApprovals are
    // IConversationService contract methods, and the cluster's internals are
    // reached by characterization tests through getDeclaredMethod on this class.

    @Override
    public CancelOutcome cancelConversation(String conversationId,
                                            ControlSignal mode,
                                            String cancelledBy)
            throws ResourceStoreException {
        return conversationHitlService.cancelConversation(conversationId, mode, cancelledBy);
    }

    /**
     * The turns admitted on this node and not yet finished, per conversation — see
     * {@link ProcessingTurn#reserve}.
     */
    private final ConcurrentHashMap<String, Integer> admittedTurnsByConversation = new ConcurrentHashMap<>();

    /**
     * The task {@link #endInTurnOrder} queues. Lease-aware like a turn: in cluster
     * mode the coordinator binds the conversation's lease, and the end raises the
     * document's fence before it reads the state and writes {@code ENDED} fenced to
     * it, so a node whose lease was taken over cannot write after the new holder
     * started. A lease lost before or while the fence is raised writes nothing.
     */
    private final class EndTask implements ILeaseAwareTask {
        private final String conversationId;
        private final Set<ConversationState> endableStates;
        private final CompletableFuture<Boolean> ended;
        private volatile LeaseHandle lease;

        private EndTask(String conversationId, Set<ConversationState> endableStates, CompletableFuture<Boolean> ended) {
            this.conversationId = conversationId;
            this.endableStates = endableStates;
            this.ended = ended;
        }

        @Override
        public void bindLease(LeaseHandle lease) {
            this.lease = lease;
        }

        @Override
        public void onDiscarded(Throwable cause) {
            ended.complete(false);
        }

        @Override
        public Void call() {
            boolean done;
            try {
                done = endIfIdle();
            } catch (Exception | Error e) {
                LOGGER.warnf("Could not end conversation %s: %s", sanitize(conversationId), e.getMessage());
                ended.complete(false);
                return null;
            }
            // Answered before the teardown: the end is decided, and a slow teardown must
            // not make the caller (a schedule rolling over, which waits a few seconds)
            // report it as not ended.
            ended.complete(done);
            if (done) {
                // Ended: its standalone sub-agents go with it, as on an explicit end. Only
                // after ENDED was written, never when the conversation was not endable.
                try {
                    tearDownStandaloneSubAgents(conversationId);
                } catch (RuntimeException e) {
                    LOGGER.warnf("Could not tear down the sub-agents of ended conversation %s: %s", sanitize(conversationId),
                            e.getMessage());
                }
            }
            return null;
        }

        private boolean endIfIdle() throws ResourceStoreException {
            LeaseHandle held = lease;
            Long fence = held != null ? held.fence() : null;
            // Fence first, as a turn does: before anything is read.
            if (fence != null) {
                if (!conversationStepRunner.fenceRaised(conversationId, held)) {
                    return false;
                }
                // Read again: raising may have lifted this lease's fence above one another
                // holder left on the document, and the write must carry the lifted value,
                // as a turn's writes do.
                fence = held.fence();
            }
            // Between turns: nothing of this conversation runs now (an abandoned body's
            // late outcome is inert), so the stored state is the conversation's state.
            ConversationState state = conversationMemoryStore.getConversationState(conversationId);
            if (state == null || !endableStates.contains(state)) {
                return false;
            }
            if (fence == null) {
                return resetConversationState(conversationId, state, ConversationState.ENDED);
            }
            if (held.isLost() || !conversationMemoryStore.compareAndSetStateFenced(conversationId, state, ConversationState.ENDED, fence)) {
                conversationStepRunner.refreshCachedState(conversationId);
                return false;
            }
            cacheConversationState(conversationId, ConversationState.ENDED);
            return true;
        }
    }

    @Override
    public CompletableFuture<Boolean> endInTurnOrder(String conversationId, Set<ConversationState> endableStates) {
        CompletableFuture<Boolean> ended = new CompletableFuture<>();
        if (conversationId == null || endableStates == null || endableStates.isEmpty()) {
            ended.complete(false);
            return ended;
        }
        try {
            conversationCoordinator.submitInOrder(conversationId, new EndTask(conversationId, endableStates, ended));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not queue the end of conversation %s: %s", sanitize(conversationId), e.getMessage());
            ended.complete(false);
        }
        return ended;
    }

    @Override
    public boolean mayHaveLiveTurn(String conversationId) {
        if (conversationId == null) {
            return false;
        }
        // Admitted, not yet finished: queued, or past the runner's guards but not yet
        // registered in flight. The registration alone left a window in which a turn
        // already committed to running was invisible here.
        if (admittedTurnsByConversation.containsKey(conversationId) || inFlightConversations.containsKey(conversationId)) {
            return true;
        }
        // A resume claiming its pause: from just before its AWAITING_HUMAN ->
        // IN_PROGRESS
        // compare-and-set until it is registered in flight above.
        if (conversationHitlService != null && conversationHitlService.hasResumeClaimInProgress(conversationId)) {
            return true;
        }
        if (leaseManager == null || !leaseManager.isClustered()) {
            return false;
        }
        try {
            return leaseManager.peekStrict(conversationId).isPresent();
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the lease of conversation %s; treating it as busy: %s", sanitize(conversationId), e.getMessage());
            return true;
        }
    }

    @Override
    public boolean cancelInFlightTurn(String conversationId, String contextKey, String contextValue) {
        IConversationMemory memory = conversationId == null ? null : inFlightConversations.get(conversationId);
        if (memory == null || contextKey == null || contextValue == null) {
            return false;
        }
        try {
            var step = memory.getCurrentStep();
            IData<Object> data = step == null ? null : step.getData("context:" + contextKey);
            if (data != null && data.getResult() instanceof Context context && contextValue.equals(String.valueOf(context.getValue()).strip())) {
                if (memory.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    // The pipeline has ended in a pause, which is being (or has been) committed.
                    // The signal could no longer stop any work; it would only make the runner's
                    // post-commit check turn the pause into EXECUTION_INTERRUPTED, withdrawing an
                    // approval that is stored with the occurrence's key — whose retry would then
                    // count as done with nothing left to approve. A committed pause is left for
                    // its approver.
                    return false;
                }
                // Ordered against the pause commit (IConversationMemory#requestScheduledStop):
                // refused once the runner has started to commit a pause.
                return memory.requestScheduledStop();
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not match the in-flight turn of conversation %s: %s", sanitize(conversationId), e.getMessage());
        }
        return false;
    }

    @Override
    public CancelOutcome cancelPausedConversation(String conversationId, String cancelledBy) throws ResourceStoreException {
        return conversationHitlService.cancelPausedConversation(conversationId, cancelledBy);
    }

    @Override
    public CancelOutcome cancelPausedConversation(String conversationId, String cancelledBy, String pauseId) throws ResourceStoreException {
        return conversationHitlService.cancelPausedConversation(conversationId, cancelledBy, pauseId);
    }

    @Override
    public void resumeConversation(String conversationId,
                                   HitlDecision decision,
                                   ConversationResponseHandler handler)
            throws ResourceStoreException, ResourceNotFoundException {
        conversationHitlService.resumeConversation(conversationId, decision, handler);
    }

    @Override
    public void resumeConversation(String conversationId,
                                   HitlDecision decision,
                                   ConversationResponseHandler handler,
                                   Boolean returnDetailed,
                                   Boolean returnCurrentStepOnly,
                                   List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException {
        conversationHitlService.resumeConversation(conversationId, decision, handler, returnDetailed, returnCurrentStepOnly, returningFields);
    }

    @Override
    public void resumeConversationStreaming(String conversationId,
                                            HitlDecision decision,
                                            StreamingResponseHandler handler,
                                            Boolean returnDetailed,
                                            Boolean returnCurrentStepOnly,
                                            List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException {
        conversationHitlService.resumeConversationStreaming(conversationId, decision, handler, returnDetailed, returnCurrentStepOnly,
                returningFields);
    }

    @Override
    public void validateHitlDecision(String conversationId, HitlDecision decision) throws ResourceStoreException, ResourceNotFoundException {
        conversationHitlService.validateDecision(conversationId, decision);
    }

    @Override
    public ConversationMemorySnapshot getConversationMemorySnapshot(String conversationId)
            throws ResourceStoreException, ResourceNotFoundException {
        return conversationHitlService.getConversationMemorySnapshot(conversationId);
    }

    @Override
    public ConversationMemoryTail getConversationMemoryTail(String conversationId)
            throws ResourceStoreException, ResourceNotFoundException {
        var tail = conversationMemoryStore.loadConversationMemoryTail(conversationId);
        if (tail == null) {
            throw new ResourceNotFoundException("Conversation not found: " + conversationId);
        }
        return tail;
    }

    @Override
    public ConversationMemorySnapshot getConversationMemorySnapshotForApprover(String conversationId)
            throws ResourceStoreException, ResourceNotFoundException {
        var snapshot = conversationMemoryStore.loadConversationMemorySnapshotForApprover(conversationId);
        if (snapshot == null) {
            throw new ResourceNotFoundException("Conversation not found: " + conversationId);
        }
        return snapshot;
    }

    @Override
    public List<PendingApprovalSummary> listPendingApprovals(int limit)
            throws ResourceStoreException {
        return conversationHitlService.listPendingApprovals(limit);
    }

    @Override
    public List<PendingApprovalSummary> listPendingApprovals(String ownerUserId, int limit)
            throws ResourceStoreException {
        return conversationHitlService.listPendingApprovals(ownerUserId, limit);
    }
}
