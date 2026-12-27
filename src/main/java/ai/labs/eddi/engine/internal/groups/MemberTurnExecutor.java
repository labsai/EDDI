/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HumanTurnSkipReasons;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.GroupConversation.TurnOutcome;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.api.IConversationService.ConversationAwaitingApprovalException;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.api.IConversationService.DiscussionTurnHandler;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDepthExceededException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupMembersUnresolvableException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupTimeoutException;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.DiscussionControlToken;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.groups.budget.TeamBudgetCeilings;
import ai.labs.eddi.engine.memory.CheckBackChain;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.ConversationOutputExtractor;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.tenancy.QuotaRefusal;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.Counter;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Runs one group member's turn: agent-availability check, private-conversation
 * lifecycle, the retryable call through {@link IConversationService#say} (with
 * cooperative cancellation for parallel phases), member-side HITL fallback
 * handling, and nested sub-group discussions for {@code GROUP}-type members.
 * Extracted from {@code GroupConversationService} (Wave R, R1 step 4) as a pure
 * move — no behavior change.
 * <p>
 * Holds a reference back to the owning {@link GroupConversationService} for
 * what a member turn cannot do standalone: a {@code GROUP}-type member recurses
 * into a nested sub-discussion via the facade's own public
 * {@code discuss}/{@code cancelDiscussion}, attachment granting reuses the
 * facade's {@code grantAndInjectAttachments} (widened to {@code public} for
 * this) rather than duplicating its field-injected-{@code IAttachmentStore}
 * construction dance here, and the team-budget calls ({@code chargeTeamBudget},
 * {@code teamBudgetTemplateValues}) live on the facade too. These are
 * pre-existing facade methods, not new coupling introduced by this class.
 *
 * @author ginccc
 */
public class MemberTurnExecutor {

    private static final Logger LOGGER = Logger.getLogger(MemberTurnExecutor.class);

    /**
     * Note recorded on the member's tool-less contribution when a group
     * auto-rejects its gated tool call(s). Kept in one place so the transcript
     * entry and docs stay consistent.
     */
    static final String MEMBER_TOOL_REJECTION_NOTE = "tool approval is not available during group discussions in this version";

    /**
     * Explanatory note for a member turn skipped because the member agent's own
     * conversation requested human approval — kept in one place so the transcript
     * entry, the SSE event, and docs stay consistent.
     */
    private static final String MEMBER_PAUSE_NOTE = "member agent requested human approval (PAUSE_CONVERSATION) — not supported inside group "
            + "discussions; configure group-level HITL via requiresApproval instead";

    /*
     * The errorReason of a turn that produced no answer. Short and stable: the
     * transcript is stored, shown in every UI and quoted in the SSE stream, so it
     * never carries provider, driver or exception text — that goes to the log.
     */
    /** The member agent is not deployed. */
    public static final String REASON_NOT_DEPLOYED = "Agent not deployed";
    /**
     * Somebody joined while the member's turn waited on a tool call: what it had
     * done was for the starter alone, so it does not go on or its answer is not
     * used.
     */
    public static final String REASON_SOMEBODY_JOINED = "Somebody joined the discussion while this turn was waiting, and what it had done "
            + "until then was for the person who started the discussion. The agent takes part again from its next turn";
    /** The deployment lookup for the member agent failed. */
    public static final String REASON_UNAVAILABLE = "Agent unavailable";
    /**
     * How often one turn may move to a fresh conversation because its history was
     * refused ({@code InputData#getHistoryAudience}): once for the history, once
     * more when somebody joins just as the fresh one starts.
     */
    static final int MAX_REFUSED_HISTORIES = 2;
    /** The member's private conversation could not be started. */
    public static final String REASON_START_FAILED = "Failed to start conversation";
    /** A task's selected file part could not be given to the member. */
    public static final String REASON_PARTS_UNDELIVERED = "A selected file part could not be delivered";
    /** The member's turn threw. */
    public static final String REASON_EXECUTION_FAILED = "Agent execution failed";
    /**
     * The member's turn ended with its conversation in ERROR and no output — a
     * provider outage, an unreachable model, a failing pipeline task.
     */
    public static final String REASON_ERROR_STATE = "Agent failed to produce an answer (its conversation ended in ERROR)";
    /** The member's conversation dropped the turn: it was busy. */
    public static final String REASON_TURN_SKIPPED = "Agent did not process the turn (its conversation was busy)";
    /** A nested GROUP member's discussion failed or ended without an answer. */
    public static final String REASON_SUB_GROUP_FAILED = "Sub-group discussion failed";
    /** A nested GROUP member could not start: the depth limit. */
    public static final String REASON_SUB_GROUP_DEPTH = "Sub-group depth exceeded";
    /** A nested GROUP member's discussion was cancelled on its own. */
    public static final String REASON_SUB_GROUP_CANCELLED = "Sub-group discussion was cancelled";
    /** A turn released by the discussion's immediate cancel. */
    public static final String REASON_CANCELLED = "Cancelled";
    /** A discussion a mail started: only what preceded the rejected call. */
    public static final String REASON_ONLY_NARRATION = "Agent wrote nothing after its tool call was rejected";
    /** A nested GROUP member could not start: the parent's turn budget is spent. */
    public static final String REASON_TURN_BUDGET = "Turn budget exhausted";
    /**
     * A timed-out turn whose RETRY was skipped: the timed-out turn could not be
     * stopped, and a retry would have queued behind it in the same conversation.
     */
    public static final String REASON_TIMEOUT_NOT_RETRIED = "Timeout — not retried, the timed-out turn did not stop";

    /**
     * How long a RETRY after a timeout waits for the cancelled first attempt to end
     * (capped by the turn timeout).
     */
    public static final int RETRY_DRAIN_SECONDS = 5;

    private static final Environment DEFAULT_ENV = Environment.production;

    private final IConversationService conversationService;
    private final IAgentFactory agentFactory;
    private final GroupSigningGuard signingGuard;
    private final GroupContextBuilder contextBuilder;
    private final GroupConversationService groupConversationService;
    private final Counter counterGroupMemberPauseSkipped;
    private final int defaultAgentTimeoutSeconds;
    private final int defaultMaxRetries;

    public MemberTurnExecutor(IConversationService conversationService, IAgentFactory agentFactory,
            GroupSigningGuard signingGuard, GroupContextBuilder contextBuilder,
            GroupConversationService groupConversationService, Counter counterGroupMemberPauseSkipped,
            int defaultAgentTimeoutSeconds, int defaultMaxRetries) {
        this.conversationService = conversationService;
        this.agentFactory = agentFactory;
        this.signingGuard = signingGuard;
        this.contextBuilder = contextBuilder;
        this.groupConversationService = groupConversationService;
        this.counterGroupMemberPauseSkipped = counterGroupMemberPauseSkipped;
        this.defaultAgentTimeoutSeconds = defaultAgentTimeoutSeconds;
        this.defaultMaxRetries = defaultMaxRetries;
    }

    /**
     * Runs a member turn that cannot be cancelled — sequential phases, where the
     * orchestrator thread <em>is</em> the member turn.
     */
    public TranscriptEntry executeAgentTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                            DiscussionPhase phase, String targetAgentId, GroupDiscussionEventListener listener)
            throws GroupDiscussionException {
        return executeAgentTurn(member, gc, input, protocol, phaseIdx, phase, targetAgentId, listener, null);
    }

    /**
     * @param cancellation
     *            cooperative cancellation token for turns that run on a worker
     *            thread, or {@code null} for turns the orchestrator runs itself.
     *            When it is signalled the turn is released from its response wait
     *            and throws
     *            {@link GroupConversationService.MemberTurnCancelledException}
     *            instead of returning an entry — see
     *            {@link GroupConversationService.MemberTurnCancellation}.
     */
    public TranscriptEntry executeAgentTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                            DiscussionPhase phase, String targetAgentId, GroupDiscussionEventListener listener,
                                            GroupConversationService.MemberTurnCancellation cancellation)
            throws GroupDiscussionException {
        return executeAgentTurn(member, gc, input, protocol, phaseIdx, phase, targetAgentId, listener, cancellation, null);
    }

    /**
     * @param conversationKey
     *            which entry of {@code gc.getMemberConversationIds()} this turn's
     *            private conversation lives under, or {@code null} to use
     *            {@code member.agentId()} — what every ordinary member turn wants.
     *            <p>
     *            Exists for turns that run an <em>existing</em> agent in a role
     *            distinct from its membership, where sharing that agent's
     *            conversation would corrupt it. I2's convergence judge is the
     *            first: it runs the moderator agent, and without a separate key its
     *            "respond with ONLY this JSON" prompts and verdicts land in the
     *            moderator's own history — which a later SYNTHESIS phase (also the
     *            moderator) then reads as recent context, and answers in JSON.
     */
    public TranscriptEntry executeAgentTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                            DiscussionPhase phase, String targetAgentId, GroupDiscussionEventListener listener,
                                            GroupConversationService.MemberTurnCancellation cancellation, String conversationKey)
            throws GroupDiscussionException {
        return executeTurn(member, gc, input, protocol, phaseIdx, phase, targetAgentId, listener, cancellation, conversationKey, List.of());
    }

    /**
     * A member's turn for a task that carries file parts (WP 3.1): the turn is
     * given exactly {@code taskAttachments} — granted and injected as
     * {@code attachment_*} context, whether or not it is the member's first turn —
     * and not the discussion-wide set. A GROUP member hands the parts to its
     * sub-group in place of the discussion's attachments. A task without parts uses
     * {@link #executeAgentTurn} unchanged.
     *
     * @param taskAttachments
     *            the task's resolved selectors; must not be empty
     */
    public TranscriptEntry executeTaskTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                           DiscussionPhase phase, GroupDiscussionEventListener listener,
                                           GroupConversationService.MemberTurnCancellation cancellation,
                                           List<AttachmentSelector> taskAttachments)
            throws GroupDiscussionException {
        if (taskAttachments == null || taskAttachments.isEmpty()) {
            throw new IllegalArgumentException("a task turn with file parts needs at least one part");
        }
        return executeTurn(member, gc, input, protocol, phaseIdx, phase, null, listener, cancellation, null, List.copyOf(taskAttachments));
    }

    private TranscriptEntry executeTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                        DiscussionPhase phase, String targetAgentId, GroupDiscussionEventListener listener,
                                        GroupConversationService.MemberTurnCancellation cancellation, String conversationKey,
                                        List<AttachmentSelector> taskAttachments)
            throws GroupDiscussionException {
        // S4: every member or engine turn — phase speakers, convergence judge,
        // facilitator, dissent round, vote tie-break, task-force plan/verify/bids —
        // refuses to start once the discussion is cancelled, and a turn without its
        // own cancellation is released by CANCEL_IMMEDIATE like a phase speaker's.
        DiscussionControlToken token = groupConversationService != null ? groupConversationService.controlTokenOf(gc.getId()) : null;
        DiscussionCancellation.checkpoint(token);
        DiscussionCancellation.Link link = cancellation == null && token != null ? DiscussionCancellation.link(token) : null;
        try {
            // The group decides where this member's answer goes — the moderator and every
            // later speaker read the transcript — so the member runs with the chatting
            // user's token and connection credentials only when an author saved the
            // group (CallerTokenChainPolicy). Withheld here, every identity this turn
            // captures, for its own conversation, a nested group or a thread it starts,
            // carries none. One place for every kind of turn: speakers, nested groups,
            // and the engine's own judge, facilitator and vote turns.
            boolean withhold = groupConversationService != null && !groupConversationService.releasesCallerTokens(gc);
            DiscussionCancellation.Link turnLink = link;
            return CallerIdentityContext.withCredentialsWithheldIf(withhold,
                    () -> doExecuteAgentTurn(member, gc, input, protocol, phaseIdx, phase, targetAgentId, listener,
                            turnLink != null ? turnLink.cancellation() : cancellation, conversationKey, taskAttachments));
        } finally {
            if (link != null) {
                link.close();
            }
            // I17: announce artifact writes this turn made. In a finally because an
            // accepted write already happened whatever the turn's own outcome —
            // a timeout or cancellation after the write must not swallow the event.
            // Drained even with a null listener so the queue never grows unbounded.
            announceArtifactChanges(gc, listener);
            HandoffAnnouncer.announce(gc, listener);
        }
    }

    /**
     * Fires {@code cost_updated} for one ledger key, so an observer watches spend
     * accrue instead of learning the total only when the document is persisted.
     * <p>
     * <b>Call only AFTER the ledger write has returned.</b> {@code GroupCostLedger}
     * records under {@code memberCosts}' own monitor, and emitting from inside it
     * would hold that monitor across an SSE callback — letting one backpressured
     * client stall every concurrent member turn's cost attribution, which is the
     * exact failure {@link #announceArtifactChanges} exists to avoid.
     * <p>
     * A PARALLEL phase's simultaneous turns can interleave here, so the
     * {@code totalCost} carried by two frames may arrive out of order. That is why
     * the event carries the key's <em>cumulative</em> cost: a consumer that keys by
     * {@code attributionKey} and sums its own map is order-independent, and
     * {@code totalCost} is a convenience for consumers that do not.
     */
    public static void announceCost(GroupConversation gc, String attributionKey, String displayName,
                                    GroupDiscussionEventListener listener) {
        if (listener == null || attributionKey == null) {
            return;
        }
        Double attributed = gc.getMemberCosts().get(attributionKey);
        if (attributed == null) {
            // No attribution landed — AUDIT_COST absent is a normal outcome (see
            // GroupCostLedger's coverage note), and a $0 frame would be noise.
            return;
        }
        listener.onCostUpdated(new GroupConversationEventSink.CostUpdatedEvent(
                attributionKey, displayName, attributed, gc.getTotalCost()));
    }

    /**
     * Fires {@code member_tool_call} for one tool a member's loop is about to run.
     * Name only — the arguments never reach the group stream.
     * <p>
     * Runs on a COORDINATOR thread (the member's own turn), so it can fire after
     * the orchestrator cancelled this speaker; a cancelled turn's event is dropped,
     * as is one with no listener or no name. A listener that throws must not break
     * the member's tool loop, so failures are swallowed here.
     */
    static void announceToolCall(GroupMember member, String toolName, GroupDiscussionEventListener listener,
                                 GroupConversationService.MemberTurnCancellation cancellation) {
        if (listener == null || toolName == null || (cancellation != null && cancellation.isCancelled())) {
            return;
        }
        try {
            listener.onMemberToolCall(new GroupConversationEventSink.MemberToolCallEvent(member.agentId(), member.displayName(), toolName));
        } catch (RuntimeException e) {
            LOGGER.debug("member_tool_call listener failed; ignoring", e);
        }
    }

    /**
     * I17: fires {@code artifact_updated} for every write queued during the turn.
     * Public (not just the per-turn finally) because the discussion loop calls it
     * once more when the leg ends, so a write accepted by a timed-out member's
     * still-running agent — whose own turn already drained — is announced rather
     * than stranded in the queue.
     * <p>
     * <b>The mutex guards the HANDOFF, never the callbacks.</b> PARALLEL turns
     * ending together must not split the queue between their drains and publish
     * v2's event before v1's — but holding the monitor across
     * {@code listener.onArtifactUpdated} would let one slow, backpressured SSE
     * client block every other turn's end-of-turn drain. So exactly one thread at a
     * time is the <em>publisher</em>: it drains under the mutex, releases it, fires
     * the callbacks, and loops for anything that arrived meanwhile; every other
     * thread sees the publisher flag and leaves, its changes guaranteed to ride the
     * publisher's next loop. Write order is preserved (single announcer, FIFO
     * queue) and no caller ever blocks on a listener.
     */
    public static void announceArtifactChanges(GroupConversation gc, GroupDiscussionEventListener listener) {
        while (true) {
            List<GroupConversation.ArtifactChange> changes;
            synchronized (gc.artifactAnnounceMutex()) {
                if (gc.artifactAnnouncePublishing()) {
                    // The active publisher's next loop iteration drains our
                    // changes — leaving keeps this thread off the slow path.
                    return;
                }
                changes = gc.drainArtifactChanges();
                if (changes.isEmpty()) {
                    return;
                }
                gc.artifactAnnouncePublishing(true);
            }
            try {
                if (listener != null) {
                    for (GroupConversation.ArtifactChange change : changes) {
                        listener.onArtifactUpdated(new GroupConversationEventSink.ArtifactUpdatedEvent(
                                change.artifactId(), change.name(), change.type(), change.version(),
                                change.editorAgentId(), change.status(), change.created()));
                    }
                }
            } finally {
                synchronized (gc.artifactAnnounceMutex()) {
                    gc.artifactAnnouncePublishing(false);
                }
            }
            // Loop: drain-and-publish anything queued while the callbacks ran —
            // a thread that handed off above relies on exactly this pass.
        }
    }

    private TranscriptEntry doExecuteAgentTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                               DiscussionPhase phase, String targetAgentId, GroupDiscussionEventListener listener,
                                               GroupConversationService.MemberTurnCancellation cancellation, String conversationKey,
                                               List<AttachmentSelector> taskAttachments)
            throws GroupDiscussionException {

        if (cancellation != null && cancellation.isCancelled()) {
            throw new GroupConversationService.MemberTurnCancelledException();
        }

        TranscriptEntryType entryType = contextBuilder.mapPhaseToEntryType(phase.type());

        // --- GROUP member: delegate to a nested sub-group discussion ---
        if (member.memberType() == AgentGroupConfiguration.MemberType.GROUP) {
            return executeGroupMemberTurn(member, gc, input, protocol, phaseIdx, phase, entryType, targetAgentId, listener,
                    taskAttachments.isEmpty() ? gc.getAttachments() : taskPartsForSubGroup(gc, taskAttachments));
        }

        // --- HUMAN member (I6): defense in depth, never the main path ---
        // The phase loops intercept HUMAN speakers BEFORE this method and pause
        // the discussion. Reaching here means an automated sub-round (convergence
        // judge, dissent round, vote tiebreak, task-force wave, nested group)
        // asked a human for an automated turn — those contexts cannot pause, so
        // the turn is skipped, mirroring handleMemberPause's SKIP precedent.
        if (member.memberType() == AgentGroupConfiguration.MemberType.HUMAN) {
            // GDPR export evidence that this id is a person
            // (GroupConversation#humanMemberIds)
            gc.recordHumanMember(member.agentId());
            return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(),
                    TranscriptEntryType.SKIPPED, Instant.now(),
                    HumanTurnSkipReasons.AUTOMATED_TURN, targetAgentId);
        }

        // Check agent availability
        try {
            var agent = agentFactory.getLatestReadyAgent(DEFAULT_ENV, member.agentId());
            if (agent == null) {
                if (protocol.onMemberUnavailable() == ProtocolConfig.MemberUnavailablePolicy.FAIL) {
                    throw new GroupDiscussionException("Agent %s is not deployed and onMemberUnavailable=FAIL".formatted(member.agentId()));
                }
                return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                        Instant.now(), REASON_NOT_DEPLOYED, targetAgentId);
            }
        } catch (GroupDiscussionException e) {
            throw e;
        } catch (Exception e) {
            if (protocol.onMemberUnavailable() == ProtocolConfig.MemberUnavailablePolicy.FAIL) {
                throw new GroupDiscussionException("Cannot reach agent %s: %s".formatted(member.agentId(), e.getMessage()), e);
            }
            LOGGER.warnf("Agent %s unavailable for group %s: %s", LogSanitizer.sanitize(member.agentId()),
                    LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(e.getMessage()));
            // Unavailable, like not deployed: decided by onMemberUnavailable, a SKIPPED
            // turn.
            return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                    Instant.now(), REASON_UNAVAILABLE, targetAgentId);
        }

        // Snapshot instead of handing out the live list: the groupTranscript context
        // is serialised on the member conversation's own thread while the
        // orchestrator keeps appending entries. Collections.synchronizedList makes
        // add() safe but NOT iteration — publishing it by reference produced
        // intermittent ConcurrentModificationExceptions that failed a member turn at
        // random.
        List<TranscriptEntry> transcriptSnapshot;
        synchronized (gc.getTranscript()) {
            transcriptSnapshot = List.copyOf(gc.getTranscript());
        }
        // For a member that requires peer verification, every agent entry that does
        // not verify is replaced by a [withheld] placeholder (see
        // GroupSigningGuard.viewFor). Its rendered prompt went through the same filter
        // in GroupContextBuilder.buildPhaseInput.
        var view = signingGuard.viewFor(member.agentId(), gc, transcriptSnapshot);
        if (view.requirement() == GroupSigningGuard.Requirement.UNKNOWN) {
            // Neither a fully withheld transcript (wrong if the member never asked
            // for verification) nor an unverified one (wrong if it did) is a fair
            // basis for a reply that stays in the transcript. Checked before the member
            // conversation is started: a skipped turn must not use up the first turn,
            // which is the one that is given the discussion's attachments.
            return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                    Instant.now(), "Its peer-verification setting could not be read", targetAgentId);
        }
        transcriptSnapshot = view.transcript();

        // Get or create private conversation
        String convKey = conversationKey != null ? conversationKey : member.agentId();
        String privateConvId = gc.getMemberConversationIds().get(convKey);
        boolean firstMemberTurn = privateConvId == null;
        if (privateConvId == null) {
            try {
                privateConvId = startMemberConversation(gc, member, convKey);
            } catch (Exception e) {
                // Any quota refusal — over a limit OR the store unable to answer —
                // affects every member, so it aborts the discussion instead of
                // becoming this member's SKIPPED entry. Matched on the marker rather
                // than on QuotaExceededException: the accounting-outage type extends
                // RejectedExecutionException, so a type-by-type guard silently stopped
                // covering it and an outage degraded into a discussion that "completed".
                if (e instanceof QuotaRefusal refusal) {
                    throw new GroupDiscussionException(refusal.refusalSummary() + ": " + e.getMessage(), e);
                }
                return handleAgentFailure(member, phaseIdx, phase, protocol, e, REASON_START_FAILED, targetAgentId);
            }
        }

        // Build InputData with context
        InputData inputData = new InputData();
        inputData.setInput(input);
        Map<String, Context> context = new LinkedHashMap<>();
        // Scoped like the rendered prompt: this key reaches every template in the
        // member's workflow, so it may not show what the phase's contextScope hides.
        context.put("groupTranscript", new Context(Context.ContextType.object,
                contextBuilder.scopedTranscript(transcriptSnapshot, phase, phaseIdx, member)));
        context.put("groupId", new Context(Context.ContextType.string, gc.getGroupId()));
        context.put("groupConversationId", new Context(Context.ContextType.string, gc.getId()));
        // The check-back chain the discussion was started in: a booking this member
        // makes counts on from it.
        CheckBackChain.put(context, gc.getFollowUpDepth());
        context.put("groupDepth", new Context(Context.ContextType.string, String.valueOf(gc.getDepth())));
        // F6: the team's budget (and, for a board, the budgets it oversees) as template
        // values.
        if (groupConversationService != null) {
            groupConversationService.teamBudgetTemplateValues(gc)
                    .forEach((key, value) -> context.put(key, new Context(Context.ContextType.object, value)));
        }

        putDynamicAgentContext(gc, context);
        // Every turn, not only the member's first: a discussion tainted after its
        // members started (a continuation from a tainted turn) taints them too.
        if (gc.getOrigin() != null) {
            context.put(TurnOrigin.CONTEXT_KEY, new Context(Context.ContextType.string, gc.getOrigin()));
        }
        EmailApprovalGate.putGate(context, gc.getEmailApprovalGate());
        // Share discussion attachments with this member on its first turn: grant the
        // member conversation access to group-owned blobs and inject attachment_*.
        // Later phases rely on extraction-in-history and the readAttachment tool.
        // A task turn with file parts (WP 3.1) is given exactly those parts — on any
        // turn, first or not — and not the discussion-wide set.
        // Shared files are marked delivered only once the member conversation accepted
        // the turn.
        List<AttachmentSelector> pendingMarks = new ArrayList<>();
        int undelivered = injectAttachments(gc, privateConvId, context, firstMemberTurn, taskAttachments, pendingMarks);
        if (undelivered > 0) {
            // A task selects its parts on purpose: running it on a subset would
            // answer as if it had read all of them. Fail the turn instead.
            return handleAgentFailure(member, phaseIdx, phase, protocol, new IllegalStateException(REASON_PARTS_UNDELIVERED),
                    REASON_PARTS_UNDELIVERED, targetAgentId);
        }
        // Files handed to this discussion, by delegate_to_group or by a member, keep
        // their hop state: the member's share policy starts from the hops already
        // travelled and the limit the files arrived with, not from 0 under its own.
        // After the injection, so that every file it put in is covered.
        GroupAttachmentBinder.putShareHops(gc, privateConvId, context);

        inputData.setContext(context);
        // A person can join while the discussion goes on. The member's conversation is
        // then refused if it holds a turn made for the starter alone, and the turn
        // moves to a fresh one below.
        if (gc.getId() != null) {
            inputData.setHistoryAudience(Set.of(gc.getId()));
        }

        // Call through ConversationService with retry
        int retries = 0;
        int refusedHistories = 0;
        boolean replacedEndedConversation = false;
        // Keep both normalisations in step with parallelBatchBudgetSeconds(), which
        // sizes the orchestrator's batch deadline from exactly these two values.
        int maxRetries = protocol.maxRetries() > 0 ? protocol.maxRetries() : defaultMaxRetries;
        int timeout = protocol.agentTimeoutSeconds() > 0 ? protocol.agentTimeoutSeconds() : defaultAgentTimeoutSeconds;

        // The response of the attempt in flight — a timeout RETRY waits for it to end
        // after cancelling it, before asking again (K7).
        CompletableFuture<String> attemptInFlight = null;
        while (true) {
            if (cancellation != null && cancellation.isCancelled()) {
                throw new GroupConversationService.MemberTurnCancelledException();
            }
            try {
                CompletableFuture<String> responseFuture = new CompletableFuture<>();
                attemptInFlight = responseFuture;
                final String convId = privateConvId;
                // #3: a member agent's own behavior rule may emit PAUSE_CONVERSATION,
                // pausing its private conversation (AWAITING_HUMAN). Member-level HITL
                // is not supported inside a group — flag it here and resolve it after
                // the say callback returns, rather than recording an empty contribution.
                final boolean[] memberPaused = {false};
                // Task 13: capture the paused snapshot so we can branch on its HITL
                // pause type after the callback returns — a TOOL_CALL pause is
                // auto-resolved gracefully (system:group REJECTED), a RULE pause needs
                // a real human and stays SKIP+cancel.
                final SimpleConversationMemorySnapshot[] pausedSnapshot = {null};
                // The member's pipeline failed (e.g. its model is unreachable): the
                // conversation ends in ERROR with no output keys. That is a FAILED
                // turn, decided after the callback under onAgentFailure — never text
                // standing in for an answer.
                final boolean[] memberErrored = {false};
                // The turn was dropped without consuming the input (the conversation was
                // busy or paused by the time it ran): the snapshot is the persisted state,
                // so there is no contribution and the shared files are still owed.
                final boolean[] memberSkipped = {false};
                // ... because somebody joined the discussion while the turn was queued.
                final boolean[] historyRefused = {false};

                Consumer<String> toolObserver = listener == null ? null : tool -> announceToolCall(member, tool, listener, cancellation);
                // What the turn spent and created, booked whether it ran or was skipped.
                Consumer<SimpleConversationMemorySnapshot> bookTurn = snapshot -> {
                    // This callback runs on a COORDINATOR thread, not the member-turn
                    // thread (conversationService.say hands the turn to
                    // conversationCoordinator.submitInOrder), so it can fire long after
                    // the orchestrator gave up on this speaker while the loop is
                    // serializing the same GroupConversation.
                    //
                    // The CME that used to cause is now prevented by the COLLECTIONS —
                    // createdAgentIds/recruitedAgentIds/dynamicMembers are
                    // CopyOnWriteArrayList, memberCosts and memberDisplayNames are
                    // concurrent maps — NOT by skipping the work. An earlier attempt
                    // returned early here on cancellation; that was over-correction and
                    // lost two things that are not "abandoned bookkeeping":
                    // propagateDynamicAgentTracking is the ONLY writer of
                    // createdAgentIds, which teardown iterates to undeploy — dropping it
                    // LEAKS a real production deployment the member created — and
                    // accumulateMemberCost is the sole feed for the totals I1's ceiling
                    // bounds, so a member that burned its full timeout budget would
                    // report $0.
                    // Propagate dynamic agent tracking data from the member's conversation
                    // memory to the GroupConversation for lifecycle cleanup.
                    GroupConversationService.propagateDynamicAgentTracking(snapshot, gc);

                    // Wave 0, F5: harvest this member's tracked cost so far.
                    // Attributed under the CONVERSATION key, not the agent id: costs
                    // are per-conversation (the snapshot's conversationCost is that
                    // conversation's running total, the sum of the per-STEP
                    // AUDIT_COST over every step), and GroupCostLedger replaces
                    // rather than adds. (Tenant metering does NOT happen here: this member
                    // turn already went through ConversationService.say, whose settle
                    // point charged it.) A turn in
                    // a separate conversation attributed to the agent's own key would
                    // overwrite that agent's real accumulated cost with this
                    // conversation's smaller one — silently shrinking totalCost and
                    // loosening I1's ceiling.
                    GroupCostLedger.accumulateMemberCost(gc, convKey, snapshot);
                    // F6: charge the increase to the root discussion's team.
                    if (groupConversationService != null) {
                        groupConversationService.chargeTeamBudget(gc);
                    }
                    // Outside the ledger's monitor by construction — see announceCost.
                    announceCost(gc, convKey, member.displayName(), listener);
                };
                ConversationResponseHandler memberHandler = new DiscussionTurnHandler(gc.getId(),
                        LiveDiscussionRegistry.isCadenceRun(gc)) {
                    @Override
                    public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                        // The turn was processed (not merely queued, and not skipped): only
                        // now are the shared files it was given delivered.
                        commitShareMarks(gc, convId, pendingMarks);
                        if (snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                            memberPaused[0] = true;
                            pausedSnapshot[0] = snapshot;
                        }

                        String response = contextBuilder.extractResponse(snapshot);
                        if (endedInErrorWithoutAnswer(snapshot, response)) {
                            memberErrored[0] = true;
                            response = null;
                        }
                        bookTurn.accept(snapshot);
                        responseFuture.complete(response);
                    }

                    @Override
                    public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                        // A pause left on the conversation is cancelled as usual. Its
                        // tool call belongs to an earlier turn, so it is never resumed
                        // for an answer here (no pausedSnapshot).
                        if (snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                            memberPaused[0] = true;
                        }
                        memberSkipped[0] = true;
                        historyRefused[0] = snapshot != null && snapshot.getError() != null
                                && TurnError.HISTORY_NOT_FOR_AUDIENCE.equals(snapshot.getError().code());
                        bookTurn.accept(snapshot);
                        responseFuture.complete(null);
                    }
                };
                conversationService.say(DEFAULT_ENV, member.agentId(), convId, true, true, null, inputData, false,
                        toolObserver == null ? memberHandler : IConversationService.observing(toolObserver, memberHandler));

                // The only await point of a member turn — and therefore the lever for
                // cancelling it. Registering the future means an aborting orchestrator
                // completes it exceptionally and releases this turn at once, instead of
                // the turn running to completion and writing into a group document the
                // orchestrator has already persisted.
                String response;
                try {
                    if (cancellation != null) {
                        cancellation.register(responseFuture);
                    }
                    response = responseFuture.get(timeout, TimeUnit.SECONDS);
                } catch (ExecutionException ee) {
                    if (cancellation != null && cancellation.isCancelled()) {
                        if (cancellation.stopsInFlight()) {
                            stopMemberTurn(member, convId);
                        }
                        throw new GroupConversationService.MemberTurnCancelledException();
                    }
                    throw ee;
                } finally {
                    if (cancellation != null) {
                        cancellation.unregister(responseFuture);
                    }
                }

                if (historyRefused[0]) {
                    // As when say() refuses it at once: continued in a fresh conversation.
                    throw new IConversationService.ConversationHistoryAudienceException(convId);
                }

                // #3 / Task 13: member requested human approval mid-turn. A TOOL_CALL
                // pause is auto-resolved gracefully — the group rejects the gated
                // tool(s) (system:group REJECTED) via the NORMAL resume path so the
                // member's LLM receives rejection tool-results and produces a coherent
                // tool-less answer that becomes its contribution. Only if that resume
                // cannot complete (times out / re-pauses) do we fall back to the
                // RULE-pause behavior: cancel the stranded pause + record SKIPPED.
                if (memberPaused[0]) {
                    if (pausedSnapshot[0] != null && "TOOL_CALL".equals(pausedSnapshot[0].getHitlPauseType())) {
                        TranscriptEntry graceful = tryResolveMemberToolPause(
                                member, gc, convId, timeout, phaseIdx, phase, entryType, targetAgentId, convKey, cancellation);
                        if (graceful != null && endedForReaders(graceful)) {
                            return handleMemberPause(member, gc, convId, phaseIdx, phase, targetAgentId, listener, REASON_SOMEBODY_JOINED);
                        }
                        if (graceful != null) {
                            // The resumed run failed: the same member failure as an ERROR
                            // without a pause, under the same policy — ABORT stops the phase,
                            // SKIP keeps the contentless FAILED entry. Never a retry: that
                            // would replay the tool call the group just rejected.
                            if (graceful.outcome() == TurnOutcome.FAILED) {
                                return failedTurn(member, phaseIdx, phase, protocol, graceful.errorReason(), targetAgentId);
                            }
                            return graceful;
                        }
                    }
                    // RULE pause (needs a real human) or a TOOL_CALL graceful attempt
                    // that could not complete → existing SKIP + cancel handling.
                    return handleMemberPause(member, gc, convId, phaseIdx, phase, targetAgentId, listener);
                }

                // A skipped turn produced nothing: handled as a failed one.
                if (memberSkipped[0]) {
                    LOGGER.warnf("Agent %s did not process its group turn: its conversation was busy (group %s, conversation %s)",
                            LogSanitizer.sanitize(member.agentId()), LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(convId));
                    if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.RETRY && retries < maxRetries) {
                        retries++;
                        continue;
                    }
                    return failedTurn(member, phaseIdx, phase, protocol, REASON_TURN_SKIPPED, targetAgentId);
                }

                // A failed member turn is a failure like an exception: RETRY retries
                // it, ABORT aborts, SKIP records it as FAILED with no content.
                if (memberErrored[0]) {
                    LOGGER.warnf("Agent %s ended its group turn in ERROR without output (group %s, conversation %s)",
                            LogSanitizer.sanitize(member.agentId()), LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(convId));
                    if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.RETRY && retries < maxRetries) {
                        retries++;
                        continue;
                    }
                    return failedTurn(member, phaseIdx, phase, protocol, REASON_ERROR_STATE, targetAgentId);
                }

                // I4: an abstention replaces the typed contribution entirely — the
                // member said it has nothing to add, so recording "PASS" as its
                // OPINION would put a non-answer into the record that peers, the
                // synthesizer and the convergence judge all then read as a position.
                if (AbstentionDetector.isEnabledFor(phase) && AbstentionDetector.isAbstention(response)) {
                    return abstentionEntry(member, phaseIdx, phase, targetAgentId);
                }

                // Signed if the member's config says so; the signature binds the entry
                // to this conversation and phase.
                return signingGuard.sign(gc, new TranscriptEntry(
                        member.agentId(), member.displayName(), response,
                        phaseIdx, phase.name(), entryType, Instant.now(),
                        null, targetAgentId));

            } catch (GroupConversationService.MemberTurnCancelledException e) {
                // Cooperative cancellation is not a member failure: never retried, never
                // turned into a transcript entry by this thread.
                throw e;

            } catch (TimeoutException e) {
                if (cancellation != null && cancellation.isCancelled()) {
                    throw new GroupConversationService.MemberTurnCancelledException();
                }
                if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.RETRY && retries < maxRetries) {
                    // K7: the timed-out turn is still running in the same member
                    // conversation; a retry would queue behind it and bill twice. Ask it
                    // to stop (cooperative: effective at its next task boundary, a running
                    // model call is not interrupted) and retry only if it ended within the
                    // wait — otherwise record the timeout without a retry.
                    if (!stopTimedOutAttempt(member, privateConvId, attemptInFlight, timeout, cancellation)) {
                        return TranscriptEntry.notAnswered(member.agentId(), member.displayName(), phaseIdx, phase.name(),
                                TranscriptEntryType.SKIPPED, TurnOutcome.TIMED_OUT, REASON_TIMEOUT_NOT_RETRIED, targetAgentId);
                    }
                    retries++;
                    LOGGER.warnf("Agent %s timed out (attempt %d/%d), retrying...", member.agentId(), retries, maxRetries);
                    continue;
                }
                if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.ABORT) {
                    // A member-agent timeout — surface as GroupTimeoutException so it maps
                    // to 504 at REST (executeDiscussion's re-wrap preserves the subtype).
                    throw new GroupTimeoutException(
                            "Agent %s timed out and onAgentFailure=ABORT".formatted(member.agentId()), null);
                }
                return TranscriptEntry.notAnswered(member.agentId(), member.displayName(), phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                        TurnOutcome.TIMED_OUT, "Timeout after " + timeout + "s", targetAgentId);

            } catch (ConversationAwaitingApprovalException e) {
                // Member's private conversation is (or became) AWAITING_HUMAN before the say
                // callback ran — member-level HITL is unsupported inside a group. Cancel the
                // stranded pause and record SKIPPED (mirrors the memberPaused[0] path).
                // convId is try-scoped, so pass the method-level privateConvId (same value).
                return handleMemberPause(member, gc, privateConvId, phaseIdx, phase, targetAgentId, listener);
            } catch (Exception e) {
                if (cancellation != null && cancellation.isCancelled()) {
                    throw new GroupConversationService.MemberTurnCancelledException();
                }
                Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
                // Quota errors are non-retryable and affect all agents — abort
                // immediately. QuotaRefusal covers the accounting outage too: retrying a
                // member maxRetries times against a store that cannot answer pays a
                // connection-acquisition timeout per attempt on the phase thread.
                if (cause instanceof QuotaRefusal refusal) {
                    throw new GroupDiscussionException(refusal.refusalSummary() + ": " + cause.getMessage(), cause);
                }
                // The member's private conversation ended under the discussion — an
                // undeploy with endAllActiveConversations, or the idle sweep during a
                // long one. Retrying it can never succeed and would fail the member for
                // every remaining turn. Give it a fresh conversation, once: it loses only
                // its private history, since the group transcript rides in with every
                // turn's context.
                // The same when somebody joined and the conversation holds a turn made for
                // the starter alone: what it was given then must not reach the model of a
                // turn other people read. Bounded, since a conversation can also be refused
                // because its start recorded nothing.
                boolean ended = cause instanceof IConversationService.ConversationEndedException && !replacedEndedConversation;
                boolean notForReaders = cause instanceof IConversationService.ConversationHistoryAudienceException
                        && refusedHistories < MAX_REFUSED_HISTORIES;
                if (ended || notForReaders) {
                    // K2: a deleted or ended discussion ends its members' conversations
                    // first — that is no reason to start fresh ones for it.
                    if (groupConversationService != null && groupConversationService.discussionEnded(gc.getId())) {
                        throw new GroupConversationService.MemberTurnCancelledException();
                    }
                    if (ended) {
                        replacedEndedConversation = true;
                    } else {
                        refusedHistories++;
                    }
                    try {
                        String replacedConvId = privateConvId;
                        privateConvId = replaceMemberConversation(gc, member, convKey, replacedConvId);
                        pendingMarks.clear();
                        if (injectAttachments(gc, privateConvId, context, true, taskAttachments, pendingMarks) > 0) {
                            return handleAgentFailure(member, phaseIdx, phase, protocol, new IllegalStateException(REASON_PARTS_UNDELIVERED),
                                    REASON_PARTS_UNDELIVERED, targetAgentId);
                        }
                        // Computed again for the new conversation: what the replaced one had
                        // shared reaches this one as another conversation's file.
                        GroupAttachmentBinder.putShareHops(gc, privateConvId, context);
                        LOGGER.infof("Member %s's conversation %s %s; continuing in %s", LogSanitizer.sanitize(member.agentId()),
                                LogSanitizer.sanitize(replacedConvId),
                                ended ? "had ended" : "holds a turn made before other people took part in the discussion",
                                LogSanitizer.sanitize(privateConvId));
                        continue;
                    } catch (Exception restartFailure) {
                        if (restartFailure instanceof QuotaRefusal refusal) {
                            throw new GroupDiscussionException(refusal.refusalSummary() + ": " + restartFailure.getMessage(), restartFailure);
                        }
                        return handleAgentFailure(member, phaseIdx, phase, protocol, restartFailure, REASON_START_FAILED,
                                targetAgentId);
                    }
                }
                if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.RETRY && retries < maxRetries) {
                    retries++;
                    LOGGER.warnf("Agent %s failed (attempt %d/%d): %s", member.agentId(), retries, maxRetries, cause.getMessage());
                    continue;
                }
                return handleAgentFailure(member, phaseIdx, phase, protocol, cause, REASON_EXECUTION_FAILED, targetAgentId);
            }
        }
    }

    /**
     * Grants and injects what this turn is given: a task's file parts when it has
     * any, else the discussion's attachments on the member's first turn, else the
     * files other members shared with the discussion since this member's last turn
     * (WP 3.4). A task turn with parts is given only those; shared files wait for
     * the member's next other turn. Shared files never fail a turn.
     *
     * @return how many of a task's selected parts were not delivered
     */
    private int injectAttachments(GroupConversation gc, String memberConvId, Map<String, Context> context, boolean firstMemberTurn,
                                  List<AttachmentSelector> taskAttachments, List<AttachmentSelector> pendingMarks) {
        if (!taskAttachments.isEmpty()) {
            return groupConversationService.grantAndInjectAttachments(gc, memberConvId, context, taskAttachments);
        } else if (firstMemberTurn) {
            // The first turn is given every discussion file, the shared ones included:
            // those shared so far are marked delivered (snapshot taken before the inject).
            List<AttachmentSelector> sharedSoFar = GroupAttachmentBinder.memberShareSnapshot(gc);
            Map<String, Context> beforeInjection = new LinkedHashMap<>(context);
            groupConversationService.grantAndInjectAttachments(gc, memberConvId, context);
            // Only those this injection wrote (an entry left from an earlier attempt keeps
            // its
            // old Context object): a file whose grant failed is skipped by the binder and
            // stays owed to this member. Intake counts every attachment_* entry, URL and
            // inline ones and duplicates included, against max-per-turn, in this order, and
            // drops the rest: only the storage references within that count are delivered.
            int cap = groupConversationService != null ? groupConversationService.attachmentsMaxPerTurn() : 0;
            Set<AttachmentSelector> acceptedSelectors = new LinkedHashSet<>();
            int counted = 0;
            for (Map.Entry<String, Context> entry : context.entrySet()) {
                if (!entry.getKey().startsWith("attachment_")) {
                    continue;
                }
                if (cap > 0 && counted >= cap) {
                    break;
                }
                counted++;
                Context c = entry.getValue();
                if (c != null && c != beforeInjection.get(entry.getKey()) && c.getValue() instanceof Map<?, ?> m
                        && m.get("storageRef") instanceof String ref) {
                    // The whole selector, not the reference: a part of a file must not stand in
                    // for the whole file, nor one part for another.
                    acceptedSelectors.add(new AttachmentSelector(ref, fieldOf(m, "pages"), fieldOf(m, "unit"), fieldOf(m, "split")));
                }
            }
            pendingMarks.addAll(sharedSoFar.stream().filter(s -> s != null && acceptedSelectors.contains(s)).toList());
        } else if (groupConversationService != null) {
            groupConversationService.deliverMemberShares(gc, memberConvId, context, pendingMarks);
        }
        return 0;
    }

    private static String fieldOf(Map<?, ?> value, String field) {
        return value.get(field) instanceof String text && !text.isBlank() ? text : null;
    }

    private static void commitShareMarks(GroupConversation gc, String memberConvId, List<AttachmentSelector> pendingMarks) {
        List<AttachmentSelector> marks;
        synchronized (pendingMarks) {
            if (pendingMarks.isEmpty()) {
                return;
            }
            marks = List.copyOf(pendingMarks);
            pendingMarks.clear();
        }
        GroupAttachmentBinder.markMemberSharesDelivered(gc, memberConvId, marks);
    }

    /**
     * A task's file parts as the attachments a sub-group discussion is started
     * with: each the stored file with its part in the metadata, so the sub-group's
     * members are given those pages and never the whole file. The sub-group accepts
     * a reference only if this discussion can read it, as for any nested group.
     */
    static List<Attachment> taskPartsForSubGroup(GroupConversation gc, List<AttachmentSelector> taskAttachments) {
        List<Attachment> parts = new ArrayList<>(taskAttachments.size());
        for (AttachmentSelector selector : taskAttachments) {
            Attachment known = gc.getAttachments() == null
                    ? null
                    : gc.getAttachments().stream().filter(a -> selector.storageRef().equals(a.getStorageRef())).findFirst().orElse(null);
            Attachment part = new Attachment(known != null ? known.getMimeType() : null, known != null ? known.getFileName() : null,
                    known != null ? known.getSizeBytes() : 0, selector.storageRef());
            part.setMetadata(selector.toMetadata());
            parts.add(part);
        }
        return parts;
    }

    /**
     * The group's dynamic-agent policy and the discussion-wide creation total, for
     * a member conversation's context — on every turn and at its start, since a
     * startup workflow (CONVERSATION_START) can run an LLM task too.
     */
    private static void putDynamicAgentContext(GroupConversation gc, Map<String, Context> context) {
        // Pass group-level dynamic agent guardrails to member agents so that
        // AgentOrchestrator can enforce caps, allowed providers/models, etc.
        // Injected even when the group configured none, and that is the point. A
        // member turn that finds no dynamicAgentConfig in its context falls back to
        // DynamicAgentToolsProvider's STANDALONE default, which is fully permissive
        // (creation, recruitment and delegation all on). That default exists for a
        // lone agent with those tools whitelisted; inheriting it inside a group means
        // a discussion whose operator never wrote a dynamicAgents block silently
        // permits roster mutation. An absent group config means "not opted in", so
        // send an explicitly disabled one rather than nothing.
        var dynamicAgentConfig = gc.getDynamicAgentConfig() != null
                ? gc.getDynamicAgentConfig()
                : new AgentGroupConfiguration.DynamicAgentConfig();
        context.put("dynamicAgentConfig", new Context(Context.ContextType.object, dynamicAgentConfig));

        // The discussion-wide created-agent total, so maxCreatedAgentsPerDiscussion
        // bounds the DISCUSSION rather than each member conversation independently.
        //
        // DynamicAgentToolsProvider.seedCreatedAgentIds has always read this context
        // key, but nothing wrote it: it could only see the ids in the member's OWN
        // conversation memory, so a 5-member group with the default cap of 5 could
        // deploy 25 agents to production per discussion while both the field name and
        // docs/group-conversations.md promised 5. gc.getCreatedAgentIds() is the real
        // total — propagateDynamicAgentTracking folds every member's creations into it
        // at the end of each turn.
        //
        // Snapshot, not the live CopyOnWriteArrayList: this rides into another
        // conversation's memory and gets serialised there.
        context.put("dynamicCreatedAgentIds",
                new Context(Context.ContextType.object, List.copyOf(gc.getCreatedAgentIds())));
    }

    /**
     * Starts a fresh private conversation for a member whose conversation
     * {@code replacedConvId} cannot go on. The replaced one stays on the
     * discussion, under {@link #replacedKey}: closing, deleting and erasing the
     * discussion cover it like the others, and its spend stays in the total.
     */
    private String replaceMemberConversation(GroupConversation gc, GroupMember member, String convKey, String replacedConvId)
            throws Exception {
        // Before the fresh conversation's first harvest replaces the total under the
        // same key.
        bookUnreportedStart(gc, convKey, replacedConvId);
        GroupCostLedger.retireConversation(gc, convKey, replacedConvId);
        // It has no next turn that would write them, and the fresh one may load them.
        conversationService.storeOwedMemories(replacedConvId);
        String fresh = startMemberConversation(gc, member, convKey);
        gc.getMemberConversationIds().put(replacedKey(convKey, replacedConvId), replacedConvId);
        return fresh;
    }

    /**
     * Books what a turn would have reported for a conversation that is replaced
     * before any turn of it did: what it spent, and the agents it created, which
     * the discussion's clean-up only knows from here. Its start can run a model
     * too. One that has reported is left alone: cost and agents are booked
     * together.
     */
    private void bookUnreportedStart(GroupConversation gc, String convKey, String convId) {
        if (gc.getMemberCosts().containsKey(convKey)) {
            return;
        }
        try {
            // Detailed: the default view leaves out the dynamic agent tracking.
            var snapshot = conversationService.readConversation(convId, true, true, List.of());
            GroupConversationService.propagateDynamicAgentTracking(snapshot, gc);
            GroupCostLedger.accumulateMemberCost(gc, convKey, snapshot);
        } catch (Exception e) {
            LOGGER.debugf("Could not read what replaced conversation %s spent and created: %s", LogSanitizer.sanitize(convId),
                    LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /** The key a member's replaced conversation is kept under. */
    private static String replacedKey(String convKey, String conversationId) {
        return convKey + ":" + conversationId;
    }

    /**
     * Whether {@code key} names a replaced conversation of a member rather than a
     * member.
     */
    static boolean isReplacedKey(GroupConversation gc, String key) {
        String conversationId = gc.getMemberConversationIds().get(key);
        return conversationId != null && key.endsWith(":" + conversationId);
    }

    /**
     * {@link #replaceMemberConversation} for a follow-up: also gives the fresh
     * conversation the discussion's files, as a member's first turn has them.
     */
    public String replaceForFollowUp(GroupConversation gc, GroupMember member, String replacedConvId, Map<String, Context> context,
                                     List<AttachmentSelector> pendingMarks)
            throws Exception {
        String fresh = replaceMemberConversation(gc, member, member.agentId(), replacedConvId);
        pendingMarks.clear();
        injectAttachments(gc, fresh, context, true, List.of(), pendingMarks);
        GroupAttachmentBinder.putShareHops(gc, fresh, context);
        return fresh;
    }

    /**
     * Start the member's private conversation for this discussion and record it on
     * the group conversation under {@code convKey}.
     */
    private String startMemberConversation(GroupConversation gc, GroupMember member, String convKey) throws Exception {
        Map<String, Context> groupContext = new LinkedHashMap<>();
        groupContext.put("groupId", new Context(Context.ContextType.string, gc.getGroupId()));
        groupContext.put("groupConversationId", new Context(Context.ContextType.string, gc.getId()));
        CheckBackChain.put(groupContext, gc.getFollowUpDepth());
        groupContext.put("groupDepth", new Context(Context.ContextType.string, String.valueOf(gc.getDepth())));
        // Without these the startup step's LLM task fell back to the permissive
        // STANDALONE dynamic-agent default — creation enabled though the group
        // forbids it.
        putDynamicAgentContext(gc, groupContext);
        // A discussion a mail started taints every member conversation (email plan v3
        // §5.3); the member's later turns read it from its own memory.
        if (gc.getOrigin() != null) {
            groupContext.put(TurnOrigin.CONTEXT_KEY, new Context(Context.ContextType.string, gc.getOrigin()));
        }
        // And its email approval gate, so the start turn's calls are gated too.
        EmailApprovalGate.putGate(groupContext, gc.getEmailApprovalGate());
        // A discussion an A2A peer's conversation delegated: its members are peer
        // conversations, so they get no document library.
        if (gc.isA2aPeer()) {
            groupContext.put(A2AConversations.CONTEXT_PEER, new Context(Context.ContextType.string, "true"));
        }
        var result = conversationService.startConversation(DEFAULT_ENV, member.agentId(), gc.getUserId(), groupContext);
        String conversationId = result.conversationId();
        gc.getMemberConversationIds().put(convKey, conversationId);
        return conversationId;
    }

    /**
     * Task 13 — graceful resolution of a member TOOL_CALL pause inside a group. The
     * group has no human reviewer, so it auto-rejects the gated tool call(s) with a
     * {@code system:group} REJECTED decision routed through the NORMAL resume path:
     * the member's LLM receives rejection tool-results (Task 9) and produces a
     * coherent tool-less answer, which becomes this turn's contribution.
     * <p>
     * The resume is driven synchronously within the member-turn budget. If it
     * cannot complete in time, or the member re-pauses (its resumed snapshot is
     * still {@code AWAITING_HUMAN}), this returns {@code null} — the caller then
     * falls back to the existing member-pause handling (SKIP + cancel). A resume
     * infrastructure failure likewise returns {@code null} so the fallback still
     * terminates the turn cleanly.
     * <p>
     * A turn that ran for the starter alone is not used once other people read the
     * discussion ({@code IConversationService#memberHistoryIsNotFor}): asked before
     * the resume, by the resume itself, and before its answer is taken.
     *
     * @return a real contribution entry on graceful success, {@code null} to signal
     *         "fall back to SKIP + cancel", or for a turn that is no longer for its
     *         readers an entry {@link #endedForReaders} recognises (the caller
     *         cancels then too)
     */
    public TranscriptEntry tryResolveMemberToolPause(GroupMember member, GroupConversation gc, String convId,
                                                     int timeoutSeconds, int phaseIdx,
                                                     DiscussionPhase phase, TranscriptEntryType entryType,
                                                     String targetAgentId) {
        return tryResolveMemberToolPause(member, gc, convId, timeoutSeconds, phaseIdx, phase, entryType, targetAgentId,
                member.agentId());
    }

    /**
     * As above, with the key the member turn attributes its cost under
     * ({@code GroupCostLedger}) — the member's agent id unless the turn runs in a
     * separately keyed conversation.
     */
    public TranscriptEntry tryResolveMemberToolPause(GroupMember member, GroupConversation gc, String convId,
                                                     int timeoutSeconds, int phaseIdx,
                                                     DiscussionPhase phase, TranscriptEntryType entryType,
                                                     String targetAgentId, String costKey) {
        return tryResolveMemberToolPause(member, gc, convId, timeoutSeconds, phaseIdx, phase, entryType, targetAgentId, costKey, null);
    }

    /**
     * As above, with the turn's cancellation scope: the resume wait is registered
     * with it, so an immediate cancel releases the wait instead of leaving it to
     * run to the member timeout, and stops the resumed private turn.
     *
     * @throws GroupConversationService.MemberTurnCancelledException
     *             when the discussion was cancelled while the resume ran
     */
    public TranscriptEntry tryResolveMemberToolPause(GroupMember member, GroupConversation gc, String convId,
                                                     int timeoutSeconds, int phaseIdx,
                                                     DiscussionPhase phase, TranscriptEntryType entryType,
                                                     String targetAgentId, String costKey,
                                                     GroupConversationService.MemberTurnCancellation cancellation) {
        return tryResolveMemberToolPause(member, gc, convId, timeoutSeconds, phaseIdx, phase, entryType, targetAgentId, costKey, cancellation, 0,
                LiveDiscussionRegistry.isCadenceRun(gc));
    }

    /**
     * As above, for a caller that stores the discussion for the last time right
     * after: a resume that times out is asked to stop and gets up to
     * {@code drainSeconds} to settle, so that its spend and the agents it created
     * are booked before that write. 0 does not wait: a phase turn's discussion
     * lives on and is written again. {@code cadenceTurn} says whether the resumed
     * turn is a cadence run's: a follow-up to a finished one is not, although the
     * discussion keeps its marks.
     */
    TranscriptEntry tryResolveMemberToolPause(GroupMember member, GroupConversation gc, String convId,
                                              int timeoutSeconds, int phaseIdx,
                                              DiscussionPhase phase, TranscriptEntryType entryType,
                                              String targetAgentId, String costKey,
                                              GroupConversationService.MemberTurnCancellation cancellation, int drainSeconds,
                                              boolean cadenceTurn) {
        LOGGER.infof("Member agent '%s' TOOL_CALL-paused during group discussion %s (phase %d) — "
                + "auto-rejecting the gated tool call(s) (system:group) and resuming for a tool-less answer",
                LogSanitizer.sanitize(member.agentId()), LogSanitizer.sanitize(gc.getId()), phaseIdx);

        // Cancelled before the resume started: start no new turn. The member's pause
        // is cancelled instead, as for any pause the group cannot honour.
        if (cancellation != null && cancellation.isCancelled()) {
            try {
                conversationService.cancelConversation(convId, ControlSignal.CANCEL_GRACEFUL, "system:group");
            } catch (Exception e) {
                LOGGER.debugf("Could not cancel the paused turn of member %s: %s", LogSanitizer.sanitize(member.agentId()),
                        LogSanitizer.sanitize(e.getMessage()));
            }
            throw new GroupConversationService.MemberTurnCancelledException();
        }

        // Somebody joined since the paused turn began: what it already gave the model
        // was for the starter alone, and the answer would go to everybody. Not run
        // again in a fresh conversation, which would repeat the calls it already made.
        if (conversationService.memberHistoryIsNotFor(convId, gc.getId())) {
            LOGGER.infof("The paused turn of member %s in discussion %s is not resumed: it ran before other people took part",
                    LogSanitizer.sanitize(member.agentId()), LogSanitizer.sanitize(gc.getId()));
            // What the starter told it before that is still theirs to keep.
            conversationService.storeOwedMemories(convId);
            return somebodyJoined(member, phaseIdx, phase, targetAgentId);
        }

        var decision = new HitlDecision();
        decision.setVerdict(HitlVerdict.REJECTED);
        decision.setDecidedBy("system:group");
        decision.setNote(MEMBER_TOOL_REJECTION_NOTE);

        var resumeFuture = new CompletableFuture<SimpleConversationMemorySnapshot>();
        var refusedForReaders = new AtomicBoolean();
        try {
            // Detailed, as the member's say: the default summary projection drops the
            // dynamic-agent tracking keys, so agents created during the resumed run
            // would never reach the group's cleanup registry.
            conversationService.resumeConversation(convId, decision,
                    new DiscussionTurnHandler(gc.getId(), cadenceTurn) {
                        @Override
                        public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                            try {
                                book(snapshot);
                            } finally {
                                resumeFuture.complete(snapshot);
                            }
                        }

                        @Override
                        public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                            // The resume asks again when it starts to run.
                            refusedForReaders.set(snapshot != null && snapshot.getError() != null
                                    && TurnError.HISTORY_NOT_FOR_AUDIENCE.equals(snapshot.getError().code()));
                            try {
                                book(snapshot);
                            } finally {
                                // Dropped without producing a fresh answer — treat as
                                // "could not complete" so the caller falls back.
                                resumeFuture.complete(null);
                            }
                        }

                        // Whatever the resumed run did, it created what it created and
                        // spent what it spent. Booked here, as the ordinary turn's
                        // callback does, not after the wait: a cancel or timeout that
                        // releases the wait first must not lose the spend or the agents
                        // the group's cleanup has to undeploy.
                        private void book(SimpleConversationMemorySnapshot snapshot) {
                            if (snapshot != null) {
                                GroupConversationService.propagateDynamicAgentTracking(snapshot, gc);
                                GroupCostLedger.accumulateMemberCost(gc, costKey, snapshot);
                            }
                        }
                    }, true, true, List.of());
        } catch (Exception e) {
            LOGGER.warnf("Graceful tool-pause resume failed to start for member '%s' (conv %s): %s — falling back to SKIP+cancel",
                    member.agentId(), convId, e.getMessage());
            return null;
        }

        SimpleConversationMemorySnapshot resumed;
        try {
            if (cancellation != null) {
                cancellation.register(resumeFuture);
            }
            resumed = resumeFuture.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            if (cancellation != null && cancellation.isCancelled()) {
                throw cancelledDuringResume(member, convId, cancellation);
            }
            LOGGER.warnf("Graceful tool-pause resume did not complete within %ds for member '%s' (conv %s) — falling back to SKIP+cancel",
                    timeoutSeconds, member.agentId(), convId);
            if (drainSeconds > 0) {
                stopAndDrain(member, convId, resumeFuture, drainSeconds);
            }
            return null;
        } catch (Exception e) {
            if (cancellation != null && cancellation.isCancelled()) {
                throw cancelledDuringResume(member, convId, cancellation);
            }
            LOGGER.warnf("Graceful tool-pause resume errored for member '%s' (conv %s): %s — falling back to SKIP+cancel",
                    member.agentId(), convId, e instanceof ExecutionException && e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
            return null;
        } finally {
            if (cancellation != null) {
                cancellation.unregister(resumeFuture);
            }
        }

        if (refusedForReaders.get()) {
            return somebodyJoined(member, phaseIdx, phase, targetAgentId);
        }
        // Re-paused (still awaiting a human) → the graceful attempt did not resolve.
        if (resumed == null || resumed.getConversationState() == ConversationState.AWAITING_HUMAN) {
            LOGGER.warnf("Member '%s' re-paused after graceful tool rejection (conv %s) — falling back to SKIP+cancel",
                    member.agentId(), convId);
            return null;
        }

        // Somebody joined while the resumed turn ran: its answer rests on what was for
        // the
        // starter alone.
        if (conversationService.memberHistoryIsNotFor(convId, gc.getId())) {
            LOGGER.infof("The answer of member %s in discussion %s is not used: its turn began before other people took part",
                    LogSanitizer.sanitize(member.agentId()), LogSanitizer.sanitize(gc.getId()));
            return somebodyJoined(member, phaseIdx, phase, targetAgentId);
        }

        String response = contextBuilder.extractResponse(resumed);
        // The answer of a discussion a mail started can be mailed: what the member said
        // ahead of the rejected call can name the tool and its arguments.
        if (TurnOrigin.EMAIL.equals(gc.getOrigin()) && !response.isBlank()) {
            response = ConversationOutputExtractor.extractResponseWithoutNarration(resumed);
            if (response == null || response.isBlank()) {
                LOGGER.warnf("Member '%s' wrote nothing after the group's tool rejection (conv %s)", LogSanitizer.sanitize(member.agentId()),
                        LogSanitizer.sanitize(convId));
                return TranscriptEntry.notAnswered(member.agentId(), member.displayName(), phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                        TurnOutcome.FAILED, REASON_ONLY_NARRATION, targetAgentId);
            }
        }
        if (endedInErrorWithoutAnswer(resumed, response)) {
            // The resumed run failed: a FAILED turn, not text standing in for an
            // answer. No retry here — the gated call was already rejected once.
            LOGGER.warnf("Member '%s' ended in ERROR without output after the group's tool rejection (conv %s)",
                    LogSanitizer.sanitize(member.agentId()), LogSanitizer.sanitize(convId));
            return TranscriptEntry.notAnswered(member.agentId(), member.displayName(), phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                    TurnOutcome.FAILED, REASON_ERROR_STATE, targetAgentId);
        }

        LOGGER.infof("Member '%s' produced a tool-less contribution after group auto-rejection (conv %s)",
                member.agentId(), convId);

        // Signed exactly like the normal path above: this is a real member
        // contribution with the same role in the transcript, and peers read it
        // through the same GroupSigningGuard.visibleTo. Returned unsigned, a peer
        // that requires verification would withhold it whenever the member's tool
        // pause was auto-rejected — the one branch where an entry's provenance
        // matters most, since its content was shaped by a rejection the agent did
        // not choose. sign() returns the entry unchanged when signing is off, so
        // this is a no-op for agents that never sign.
        // I4: same abstention rule as the normal path. A member whose gated tool call
        // was auto-rejected can legitimately conclude it has nothing to add; without
        // this the identical reply becomes a real contribution on one path and an
        // abstention on the other, purely by whether a tool happened to be called.
        if (AbstentionDetector.isEnabledFor(phase) && AbstentionDetector.isAbstention(response)) {
            return abstentionEntry(member, phaseIdx, phase, targetAgentId);
        }

        return signingGuard.sign(gc, new TranscriptEntry(member.agentId(), member.displayName(), response,
                phaseIdx, phase.name(), entryType, Instant.now(), null, targetAgentId));
    }

    private static TranscriptEntry somebodyJoined(GroupMember member, int phaseIdx, DiscussionPhase phase, String targetAgentId) {
        return TranscriptEntry.notAnswered(member.agentId(), member.displayName(), phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                TurnOutcome.SKIPPED, REASON_SOMEBODY_JOINED, targetAgentId);
    }

    /**
     * Whether {@link #tryResolveMemberToolPause} gave the turn up because other
     * people read the discussion by now.
     */
    public static boolean endedForReaders(TranscriptEntry entry) {
        return REASON_SOMEBODY_JOINED.equals(entry.errorReason());
    }

    /** Asks a timed-out resume to stop and waits, bounded, for it to be booked. */
    private void stopAndDrain(GroupMember member, String convId, CompletableFuture<SimpleConversationMemorySnapshot> resumeFuture,
                              int drainSeconds) {
        try {
            conversationService.cancelConversation(convId, ControlSignal.CANCEL_GRACEFUL, "system:group");
        } catch (Exception e) {
            LOGGER.debugf("Could not cancel the timed-out resume of member %s: %s", LogSanitizer.sanitize(member.agentId()),
                    LogSanitizer.sanitize(e.getMessage()));
        }
        try {
            resumeFuture.get(drainSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOGGER.debugf("The timed-out resume of member %s had not stopped when its discussion was stored",
                    LogSanitizer.sanitize(member.agentId()));
        }
    }

    /**
     * Rejects the gated tool call a follow-up turn paused on; see
     * {@link #tryResolveMemberToolPause}. The follow-up stores the discussion right
     * after, so a resume that times out is drained first.
     */
    public TranscriptEntry rejectFollowUpToolPause(GroupMember member, GroupConversation gc, String convId, int timeoutSeconds,
                                                   DiscussionPhase phase) {
        return tryResolveMemberToolPause(member, gc, convId, timeoutSeconds, -1, phase, TranscriptEntryType.FOLLOW_UP, null,
                member.agentId(), null, Math.max(1, Math.min(RETRY_DRAIN_SECONDS, timeoutSeconds)), false);
    }

    /**
     * The {@code ABSTAINED} record for a member that passed (I4).
     * <p>
     * Content is deliberately {@code null}, not the literal "PASS": every reader of
     * the transcript ({@code GroupContextBuilder}'s peer view, the synthesizer,
     * I2's convergence judge) treats content as a position, and the whole point of
     * an abstention is that there is no position. The type carries the meaning;
     * F4's visibility matrix already hides the entry from peers. Unsigned for the
     * same reason — there is no member-authored content to attest to.
     */
    private TranscriptEntry abstentionEntry(GroupMember member, int phaseIdx, DiscussionPhase phase, String targetAgentId) {
        LOGGER.debugf("Member '%s' abstained in phase '%s'", member.agentId(), phase.name());
        return new TranscriptEntry(member.agentId(), member.displayName(), null,
                phaseIdx, phase.name(), TranscriptEntryType.ABSTAINED, Instant.now(),
                null, targetAgentId);
    }

    /**
     * The discussion was cancelled while a tool-pause resume ran: stop the resumed
     * private turn when the cancel is immediate, and hand back the cancellation to
     * throw — a cancel is not a failed resume.
     */
    private GroupConversationService.MemberTurnCancelledException cancelledDuringResume(
                                                                                        GroupMember member, String convId,
                                                                                        GroupConversationService.MemberTurnCancellation cancellation) {
        if (cancellation.stopsInFlight()) {
            stopMemberTurn(member, convId);
        }
        return new GroupConversationService.MemberTurnCancelledException();
    }

    /**
     * Resolves a member turn whose private conversation paused for human approval
     * (#3). Member-level HITL is unsupported inside a group in v1: leaving the
     * pause armed strands an approval no human can meaningfully resolve, and
     * recording the empty snapshot as a real contribution poisons later phases. So
     * we cancel the member's pause (disarming its timeout schedule and removing it
     * from the regular pending-approvals surface), count a metric, notify
     * observers, and return a SKIPPED entry with an actionable note.
     */
    public TranscriptEntry handleMemberPause(GroupMember member, GroupConversation gc, String convId,
                                             int phaseIdx, DiscussionPhase phase, String targetAgentId,
                                             GroupDiscussionEventListener listener) {
        LOGGER.warnf("Member agent '%s' paused for human approval during group discussion %s (phase %d) — "
                + "member-level HITL is unsupported inside a group; skipping the turn and cancelling the pause",
                LogSanitizer.sanitize(member.agentId()), LogSanitizer.sanitize(gc.getId()), phaseIdx);
        return handleMemberPause(member, gc, convId, phaseIdx, phase, targetAgentId, listener, MEMBER_PAUSE_NOTE);
    }

    /** As above, with the reason the discussion shows for the skipped turn. */
    private TranscriptEntry handleMemberPause(GroupMember member, GroupConversation gc, String convId, int phaseIdx, DiscussionPhase phase,
                                              String targetAgentId, GroupDiscussionEventListener listener, String reason) {
        try {
            conversationService.cancelConversation(convId, ControlSignal.CANCEL_GRACEFUL, "system:group");
        } catch (Exception e) {
            // Best-effort — still record SKIPPED so the discussion terminates cleanly.
            LOGGER.warnf("Failed to cancel stranded member pause %s: %s", convId, e.getMessage());
        }
        counterGroupMemberPauseSkipped.increment();
        if (listener != null) {
            listener.onMemberPauseSkipped(new GroupConversationEventSink.MemberPauseSkippedEvent(
                    member.agentId(), member.displayName(), phaseIdx, phase.name(), reason));
        }
        return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(),
                TranscriptEntryType.SKIPPED, Instant.now(), reason, targetAgentId);
    }

    /**
     * Executes a GROUP member's turn by running a nested sub-group discussion. The
     * sub-group's synthesized answer (or full transcript if no moderator) becomes
     * this member's response in the parent group.
     */
    public TranscriptEntry executeGroupMemberTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol, int phaseIdx,
                                                  DiscussionPhase phase, TranscriptEntryType entryType, String targetAgentId,
                                                  GroupDiscussionEventListener listener)
            throws GroupDiscussionException {
        return executeGroupMemberTurn(member, gc, input, protocol, phaseIdx, phase, entryType, targetAgentId, listener, gc.getAttachments());
    }

    /**
     * As above, handing the sub-group {@code attachments} — the discussion's, or a
     * task's file parts ({@link #taskPartsForSubGroup}).
     */
    private TranscriptEntry executeGroupMemberTurn(GroupMember member, GroupConversation gc, String input, ProtocolConfig protocol,
                                                   int phaseIdx, DiscussionPhase phase, TranscriptEntryType entryType, String targetAgentId,
                                                   GroupDiscussionEventListener listener, List<Attachment> attachments)
            throws GroupDiscussionException {
        GroupConversation subConversation = null;
        try {
            // member.agentId() is actually a groupId for GROUP members
            String subGroupId = member.agentId();
            int nextDepth = gc.getDepth() + 1;

            LOGGER.infof("Executing sub-group '%s' (depth %d) as member of parent group '%s'", LogSanitizer.sanitize(subGroupId), nextDepth,
                    LogSanitizer.sanitize(gc.getGroupId()));

            // Propagate the parent's attachments to the nested group so its members
            // receive them too (each nested member conversation is granted in turn).
            // I1: also hand down what is LEFT of this discussion's budget, so a nested
            // group cannot spend past a ceiling its parent is already bound by. Null
            // ceiling → null remaining (unlimited); computed here because only the
            // parent knows both its ceiling and its spend so far.
            //
            // KNOWN BOUND, not a bug to fix here: in a PARALLEL phase, N nested GROUP
            // members are dispatched together and each reads the same "remaining R"
            // (a child's spend only rolls into the parent when it RETURNS), so the
            // batch can collectively reach N×R against a parent budget of R. This is
            // the same accepted-overshoot shape the spec already documents for a
            // single in-flight turn, scaled by the batch. Bounding it properly needs
            // budget RESERVATION at dispatch (each child claiming a slice up front)
            // rather than a read of the current remainder — a design change, not a
            // tweak, and one that would also have to decide how to return unspent
            // slices. Sequential nesting — the common shape — is exact.
            // F6: the ceiling includes the team's budget, so a nested group cannot
            // spend past what the root's team has left either.
            Double bindingCeiling = TeamBudgetCeilings.effective(gc, protocol).ceiling();
            Double remainingBudget = bindingCeiling == null
                    ? null
                    : Math.max(0.0, bindingCeiling - gc.getTotalCost());
            // K8: the child runs under the turns this discussion has left, and hears
            // its cancel. With no turn left, no child is started at all.
            DiscussionControlToken parentToken = groupConversationService.controlTokenOf(gc.getId());
            DiscussionCancellation.checkpoint(parentToken);
            // S1: claimed up front — in a parallel batch, sibling GROUP members each get
            // a share of what remains, not each the whole of it.
            Integer claimedTurns = gc.claimLegTurns();
            if (claimedTurns != null && claimedTurns <= 0) {
                return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                        Instant.now(), REASON_TURN_BUDGET, targetAgentId);
            }
            // gc.getId() names where the shared attachments' storageRefs came from: the
            // child accepts a reference only if this discussion can read it.
            // The child discussion is created on this thread, which runs no turn: the
            // parent's taint and its email approval gate are bound for it explicitly.
            int childTurns = claimedTurns != null ? claimedTurns : 0;
            // A GROUP member shares nothing itself, so every member's share counts.
            GroupAttachmentBinder.ShareHops hops = GroupAttachmentBinder.shareHops(gc, null);
            try {
                // ... and this discussion as the one the child is started from: what the
                // child produces is read here, by this discussion's human members too.
                // ... and in the check-back chain this discussion was started in.
                subConversation = DiscussionAudience.callStartedFrom(gc.getId(), () -> CheckBackChain.callStartedAt(gc.getFollowUpDepth(),
                        () -> A2AConversations.callAsPeerDiscussion(gc.isA2aPeer(),
                                () -> TurnOrigin.callWith(gc.getOrigin(),
                                        () -> EmailApprovalGate.callWithDiscussionGate(gc.getEmailApprovalGate(), () -> hops == null
                                                ? groupConversationService.discussNested(subGroupId, input, gc.getUserId(), nextDepth, null,
                                                        attachments, remainingBudget, gc.getId(), parentToken, claimedTurns)
                                                // The files this discussion was handed keep their hop state in its sub-groups.
                                                : groupConversationService.discussNested(subGroupId, input, gc.getUserId(), nextDepth, null,
                                                        attachments, remainingBudget, gc.getId(), parentToken, claimedTurns,
                                                        hops.depth(), hops.max()))))));
                childTurns = subConversation.legTurnsUsed();
            } catch (GroupDepthExceededException | GroupMembersUnresolvableException
                    | GroupConversationService.NestedGroupNotFoundException e) {
                // Refused before the child ran a turn (including a subgroup deleted since
                // the parent saved: the lookup fails before the child exists).
                childTurns = 0;
                throw e;
            } finally {
                // S2: the child's turns count against this discussion however it ended;
                // one that threw mid-run is charged its whole claim.
                if (claimedTurns != null) {
                    gc.settleLegTurns(claimedTurns, childTurns);
                }
            }

            // Wave 0, F5: roll the child's cost up into this group's attribution —
            // before the AWAITING_APPROVAL branch below, so a nested pause that gets
            // cancelled still counts the real spend its members already incurred.
            GroupCostLedger.accumulateNestedGroupCost(gc, member, subConversation);
            groupConversationService.chargeTeamBudget(gc);
            // Same key GroupCostLedger derived, so the frame names the child
            // discussion rather than collapsing every child onto the agent id.
            announceCost(gc, subConversation.getId() != null ? member.agentId() + ":" + subConversation.getId() : member.agentId(),
                    member.displayName(), listener);

            // Phase 5d: Nested group HITL guard — if the sub-group paused for
            // approval, don't extract a partial answer. Nested HITL is not
            // supported in v1; cancel the stranded sub-pause (releases its timeout
            // schedule and removes it from pending-approval listings) and return a
            // SKIPPED entry with explanation.
            // I6: AWAITING_HUMAN_INPUT is the same stranded-nested-pause problem —
            // save-time validation rejects HUMAN members in nested groups, but the
            // child config can gain a human AFTER the parent saved; this is the
            // runtime backstop.
            boolean strandedPause = subConversation.getState() == GroupConversationState.AWAITING_APPROVAL
                    || subConversation.getState() == GroupConversationState.AWAITING_HUMAN_INPUT;
            if (strandedPause) {
                LOGGER.warnf("Sub-group '%s' paused (%s) — nested pauses are not supported in v1; cancelling sub-pause",
                        subGroupId, subConversation.getState());
                try {
                    groupConversationService.cancelDiscussion(subConversation.getId(), ControlSignal.CANCEL_GRACEFUL);
                } catch (Exception cancelEx) {
                    // best-effort cleanup — still return the SKIPPED entry below
                    LOGGER.warnf("Failed to cancel stranded sub-group pause %s: %s",
                            subConversation.getId(), cancelEx.getMessage());
                }
            }

            // The parent's cancel is honoured only now: the child's spend is on the
            // books and a stranded child pause is released first, so neither is lost to
            // the checkpoint. Answer extraction stays after it, so a cancelled parent
            // still gets no child reply.
            DiscussionCancellation.checkpoint(parentToken);

            if (strandedPause) {
                return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(),
                        TranscriptEntryType.SKIPPED, Instant.now(),
                        subConversation.getState() == GroupConversationState.AWAITING_HUMAN_INPUT
                                ? "Sub-group waiting on a human member — nested human turns are not supported in v1"
                                : "Sub-group awaiting approval — nested HITL not supported in v1",
                        targetAgentId);
            }

            // S8: only an ANSWERED child is an answer. A cancelled one is skipped; a
            // failed one, or one that ended without an answer, is a failed turn of this
            // member — its partial entries are never passed off as the member's answer.
            if (subConversation.getState() == GroupConversationState.CANCELLED) {
                return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                        Instant.now(), REASON_SUB_GROUP_CANCELLED, targetAgentId);
            }
            if (subConversation.getState() == GroupConversationState.FAILED
                    || (subConversation.getOutcome() != null && subConversation.getOutcome() != GroupConversation.DiscussionOutcome.ANSWERED)) {
                LOGGER.warnf("Sub-group '%s' ended %s (%s) — recording a failed turn for member '%s'", LogSanitizer.sanitize(subGroupId),
                        subConversation.getState(), subConversation.getOutcomeReason(), LogSanitizer.sanitize(member.agentId()));
                return failedTurn(member, phaseIdx, phase, protocol, REASON_SUB_GROUP_FAILED, targetAgentId);
            }

            // The synthesized answer, or — for a style without synthesis — the answered
            // contributions
            String response = subConversation.getSynthesizedAnswer();
            if (response == null || response.isBlank()) {
                response = subConversation.getTranscript().stream().filter(TranscriptEntry::answered)
                        .map(e -> "%s: %s".formatted(e.speakerDisplayName(), e.content())).collect(Collectors.joining("\n\n"));
            }
            if (response.isBlank()) {
                return failedTurn(member, phaseIdx, phase, protocol, REASON_SUB_GROUP_FAILED, targetAgentId);
            }

            return new TranscriptEntry(member.agentId(), member.displayName(), response, phaseIdx, phase.name(), entryType, Instant.now(), null,
                    targetAgentId);

        } catch (GroupConversationService.MemberTurnCancelledException e) {
            // The parent was cancelled: not a failure of this member.
            throw e;
        } catch (GroupDepthExceededException e) {
            return new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                    Instant.now(), REASON_SUB_GROUP_DEPTH, targetAgentId);
        } catch (Exception e) {
            return handleAgentFailure(member, phaseIdx, phase, protocol, e, REASON_SUB_GROUP_FAILED, targetAgentId);
        } finally {
            closeNestedDiscussion(subConversation, gc, member.displayName());
        }
    }

    /**
     * Closes a nested discussion once its answer has been read. Each GROUP-member
     * turn starts a fresh child and the parent keeps no record of it, so nothing
     * else would ever close it: a COMPLETED child defers its ephemeral-agent
     * cleanup to a close, so the agents its members created stayed deployed, and
     * the child stayed open to a continuation that spends outside the team budget
     * (team admission and charging apply at depth 0 only). Unlike a close asked for
     * over REST or MCP, this one carries the child's shared artifacts up to
     * {@code parent} rather than deleting them; they are announced to the parent's
     * listener when this turn ends. Best-effort: a child that cannot be closed
     * (still pausing, already closed) is logged, never fails the parent's turn.
     * <p>
     * Only a child that COMPLETED with an answer hands its artifacts up. A failed,
     * cancelled, rejected or stranded child is closed like any other (its artifacts
     * are removed with it): the partial work of an unsuccessful turn must not
     * appear as an ordinary artifact of the parent.
     */
    private void closeNestedDiscussion(GroupConversation subConversation, GroupConversation parent, String memberDisplayName) {
        if (subConversation == null || subConversation.getId() == null) {
            return;
        }
        boolean answered = subConversation.getState() == GroupConversationState.COMPLETED
                && (subConversation.getOutcome() == null || subConversation.getOutcome() == GroupConversation.DiscussionOutcome.ANSWERED);
        try {
            groupConversationService.closeNestedGroupConversation(subConversation.getId(), answered ? parent : null, memberDisplayName);
        } catch (Exception e) {
            LOGGER.warnf("Could not close nested group conversation %s: %s", LogSanitizer.sanitize(subConversation.getId()),
                    e.getMessage());
        }
    }

    /**
     * A member turn that failed, under {@code protocol.onAgentFailure}:
     * {@code ABORT} throws, anything else records a FAILED entry. The cause goes to
     * the log only — {@code reason} is one of the stable {@code REASON_*} texts,
     * because the entry is stored, rendered and streamed.
     */
    public TranscriptEntry handleAgentFailure(GroupMember member, int phaseIdx, DiscussionPhase phase, ProtocolConfig protocol, Throwable cause,
                                              String reason, String targetAgentId)
            throws GroupDiscussionException {
        LOGGER.warnf("%s for member %s: %s", reason, LogSanitizer.sanitize(member.agentId()),
                cause != null ? LogSanitizer.sanitize(cause.getMessage()) : "");
        return failedTurn(member, phaseIdx, phase, protocol, reason, targetAgentId);
    }

    private TranscriptEntry failedTurn(GroupMember member, int phaseIdx, DiscussionPhase phase, ProtocolConfig protocol, String reason,
                                       String targetAgentId)
            throws GroupDiscussionException {
        if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.ABORT) {
            throw new GroupDiscussionException("%s for agent %s and onAgentFailure=ABORT".formatted(reason, member.agentId()));
        }
        return TranscriptEntry.notAnswered(member.agentId(), member.displayName(), phaseIdx, phase.name(), TranscriptEntryType.SKIPPED,
                TurnOutcome.FAILED, reason, targetAgentId);
    }

    /**
     * Stops a timed-out attempt before its retry: cancels the member conversation's
     * running turn and waits (at most {@link #RETRY_DRAIN_SECONDS}, never longer
     * than the turn timeout) for the attempt to end.
     * <p>
     * The cancel is cooperative: it takes effect at the turn's next task boundary,
     * and a model call already running is not interrupted. So a retry happens only
     * when the first attempt stops within the wait; otherwise the turn is recorded
     * {@code TIMED_OUT} and not retried. A timed-out turn that finishes later still
     * writes its reply into the member's private history, which the member's next
     * turn sees as earlier context (known, not marked).
     * <p>
     * It uses {@code cancelConversation}, the narrowest existing API: it would also
     * cancel a pause the late turn committed — which a group cancels anyway
     * ({@link #handleMemberPause}). A cancel limited to the in-flight turn
     * ({@code cancelInFlightTurn}, on a sibling branch) is the follow-up.
     *
     * The wait hears the discussion's cancel: the attempt is registered with
     * {@code cancellation}, which releases it.
     *
     * @return whether the attempt ended, so a retry will not queue behind it
     * @throws GroupConversationService.MemberTurnCancelledException
     *             when the discussion was cancelled during the wait
     */
    private boolean stopTimedOutAttempt(GroupMember member, String convId, CompletableFuture<String> attempt, int timeoutSeconds,
                                        GroupConversationService.MemberTurnCancellation cancellation) {
        if (attempt == null || attempt.isDone()) {
            return true;
        }
        try {
            conversationService.cancelConversation(convId, ControlSignal.CANCEL_GRACEFUL, "system:group");
        } catch (Exception e) {
            LOGGER.debugf("Could not cancel the timed-out turn of member %s: %s", LogSanitizer.sanitize(member.agentId()),
                    LogSanitizer.sanitize(e.getMessage()));
        }
        if (cancellation != null) {
            cancellation.register(attempt);
        }
        try {
            attempt.get(Math.max(1, Math.min(RETRY_DRAIN_SECONDS, timeoutSeconds)), TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            // Released by a cancel, not ended: the attempt may still be running.
            if (cancellation != null && cancellation.isCancelled()) {
                if (cancellation.stopsInFlight()) {
                    stopMemberTurn(member, convId);
                }
                throw new GroupConversationService.MemberTurnCancelledException();
            }
            return true;
        } catch (TimeoutException e) {
            LOGGER.warnf("Agent %s: the timed-out turn did not stop within %ds — not retrying it", LogSanitizer.sanitize(member.agentId()),
                    Math.min(RETRY_DRAIN_SECONDS, timeoutSeconds));
            return false;
        } finally {
            if (cancellation != null) {
                cancellation.unregister(attempt);
            }
        }
    }

    /**
     * Stops the member's running conversation turn (best effort): the discussion
     * was cancelled immediately, and its LLM call should not run — and bill — on.
     */
    private void stopMemberTurn(GroupMember member, String convId) {
        try {
            conversationService.cancelConversation(convId, ControlSignal.CANCEL_IMMEDIATE, "system:group");
        } catch (Exception e) {
            LOGGER.debugf("Could not stop the running turn of member %s (conversation %s): %s", LogSanitizer.sanitize(member.agentId()),
                    LogSanitizer.sanitize(convId), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * A member conversation that ended in ERROR and left no output: its pipeline
     * failed, so there is nothing the member said.
     */
    static boolean endedInErrorWithoutAnswer(SimpleConversationMemorySnapshot snapshot, String response) {
        return (response == null || response.isEmpty()) && snapshot != null
                && snapshot.getConversationState() == ConversationState.ERROR;
    }

    /**
     * {@code entry}, signed for its speaker exactly as a member turn's own entry
     * is: for the engine's re-recordings of a reply under another type (a
     * {@code DISSENT}, a {@code BID}), since the signature covers the type.
     */
    public TranscriptEntry sign(GroupConversation gc, TranscriptEntry entry) {
        return signingGuard.sign(gc, entry);
    }

    /**
     * A FAILED entry for a turn that threw past {@link #executeAgentTurn}. The
     * {@code message} (exception text) is logged, never stored: the entry carries
     * {@link #REASON_EXECUTION_FAILED}.
     */
    public TranscriptEntry errorEntry(GroupMember member, int phaseIdx, DiscussionPhase phase, String message) {
        String agentId = member != null ? member.agentId() : "unknown";
        String displayName = member != null ? member.displayName() : "Unknown";
        LOGGER.warnf("Member turn of %s failed: %s", LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(message));
        return TranscriptEntry.notAnswered(agentId, displayName, phaseIdx, phase.name(), TranscriptEntryType.ERROR, TurnOutcome.FAILED,
                REASON_EXECUTION_FAILED, null);
    }
}
