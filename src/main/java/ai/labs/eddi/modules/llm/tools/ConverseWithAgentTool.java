/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.internal.TurnNotStored;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService.Refusal;
import ai.labs.eddi.engine.attachments.ShareResult;
import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.ConversationOutputExtractor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch.PendingToolCall;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.security.ClientContextGuard;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.function.Supplier;
import java.util.function.BooleanSupplier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * LLM tool for conversing with another deployed EDDI agent. Constructed
 * per-invocation by {@code DynamicAgentToolsProvider} with the conversation
 * service and user identity.
 *
 * <p>
 * Supports both single-turn (fire-and-forget) and multi-turn conversations.
 * When a {@code conversationId} is provided, the tool continues an existing
 * conversation; otherwise it starts a new one.
 * <p>
 * Every delegation, new or continued, is gated on the bound user being allowed
 * to use the target agent ({@link #useCheck}), the same USE rule the REST, MCP
 * and {@code /v1} starts apply: the engine-internal start and {@code say} this
 * tool drives run no such gate of their own.
 *
 * @since 6.0.0
 */
@Vetoed // Instantiated per-invocation by DynamicAgentToolsProvider — must NOT be a CDI
        // bean
public class ConverseWithAgentTool {

    private static final Logger LOGGER = Logger.getLogger(ConverseWithAgentTool.class);
    private static final Environment DEFAULT_ENV = Environment.production;

    /** How the result opens when files were shared. */
    private static final String SHARED_NOTE = "📎 Shared with the agent: ";

    /**
     * Context key carrying the delegation hop count into the callee's conversation.
     * Mirrors the {@code groupDepth} mechanism {@code GroupConversationService}
     * uses for nested groups, so {@code AgentOrchestrator} can read the depth back
     * out of the callee's memory and refuse to go deeper.
     */
    public static final String CONTEXT_DELEGATION_DEPTH = "delegationDepth";

    /**
     * Context key carrying the chain's depth ceiling: the strictest
     * {@code maxDelegationDepth} of every hop so far. Without it a delegate
     * compared the hop count against its own (possibly larger, possibly default)
     * limit, so a restrictive originator's cap applied to the first hop only. The
     * name lies inside the reserved {@code delegationDepth*} namespace
     * ({@code ClientContextGuard}), so a client cannot set it; and it can only
     * lower a delegate's limit, never raise it.
     */
    public static final String CONTEXT_DELEGATION_DEPTH_MAX = "delegationDepthMax";

    /**
     * Context key marking a consultation a mail asked for: its conversation is
     * ended once it has answered. A group member's delegation does not carry it.
     * Inside the reserved {@code delegationDepth*} namespace
     * ({@code ClientContextGuard}), so a client cannot set it.
     */
    public static final String CONTEXT_CONSULTATION = CONTEXT_DELEGATION_DEPTH + "Consultation";

    /**
     * Context key carrying how many hops the files shared on this turn have
     * travelled ({@code documents.sharing.maxDepth}). Reserved
     * ({@code ClientContextGuard}), so a client cannot set it.
     */
    public static final String CONTEXT_ATTACHMENT_SHARE_DEPTH = ClientContextGuard.KEY_ATTACHMENT_SHARE_DEPTH;

    /**
     * Context key carrying the hop limit the shared files travel under: the sharing
     * agent's effective {@code documents.sharing.maxDepth}, itself already no
     * looser than the limit its own files arrived with. The receiver applies the
     * stricter of this and its own, so no delegate can carry a file further than
     * the agent that first shared it allowed. Reserved through its
     * {@code attachmentShareDepth} prefix
     * ({@code ClientContextGuard#shadowsReserved}), like
     * {@link #CONTEXT_DELEGATION_DEPTH_MAX}.
     */
    public static final String CONTEXT_ATTACHMENT_SHARE_DEPTH_MAX = ClientContextGuard.KEY_ATTACHMENT_SHARE_DEPTH + "Max";

    /**
     * States in which a continued conversation will not run the message turn —
     * busy, paused for an approval, or no longer active — so the delivery would be
     * skipped. Files are not shared into them: a grant would make the file readable
     * there without the turn that carries it, and without the hop count.
     */
    private static final Set<ConversationState> NOT_RECEIVING = EnumSet.of(ConversationState.IN_PROGRESS,
            ConversationState.AWAITING_HUMAN, ConversationState.ENDED, ConversationState.EXECUTION_INTERRUPTED);

    private final IConversationService conversationService;
    private final String userId;
    private final DynamicAgentConfig config;
    private final int currentDepth;

    /**
     * The ceiling inherited from earlier hops, or {@code null} at the chain's
     * start.
     */
    private final Integer inheritedMaxDepth;

    /**
     * Delegations this LLM task has made this turn, bounded by
     * {@code maxDelegationsPerTask} — finding I4. Not a count of this instance: a
     * turn builds a new instance per tool assembly (each cascade step, a HITL
     * resume), so {@code DynamicAgentToolsProvider} passes a count kept on the
     * conversation step.
     */
    private final TurnCounter delegationCount;

    /**
     * {@code (agentId, principal) -> may that principal use that agent}, asked
     * before any delegation. {@code null} skips it (direct construction;
     * {@code DynamicAgentToolsProvider} always supplies one under CDI).
     */
    private final BiPredicate<String, String> useCheck;

    /**
     * The delegating conversation's cost ceiling: passed down to the callee before
     * the turn, and charged the callee's spend after it. Never null.
     */
    private final DelegationBudget budget;
    /** The files side of the turn, or {@code null} — see the widest constructor. */
    private final AttachmentShareBinding shareBinding;
    /**
     * Whether the delegating conversation is one an A2A peer reached: the peer mark
     * rides on every delegated start and turn, so a child conversation gets no
     * document library either (the peer's principal is not a verified user).
     */
    private volatile BooleanSupplier peerOrigin = () -> false;

    /**
     * How this tool learns whether an A2A peer reached the conversation it acts
     * for; asked at each delegation, so a mark stored mid-turn counts.
     */
    public ConverseWithAgentTool markPeerOrigin(BooleanSupplier peerOrigin) {
        this.peerOrigin = peerOrigin;
        return this;
    }

    private Map<String, Context> handOverContext = Map.of();

    /**
     * Engine-owned context every conversation this tool starts or continues is
     * given, on the start and on the message turn: what the callee inherits from
     * the delegating turn (the discussion whose participants read the answer, the
     * check-back chain it runs in).
     */
    public ConverseWithAgentTool withHandOverContext(Map<String, Context> handOverContext) {
        this.handOverContext = handOverContext == null ? Map.of() : Map.copyOf(handOverContext);
        return this;
    }

    /**
     * What the answer starts with when other people take part in the discussion
     * this turn answers into and the conversation named holds a turn that is not
     * for them ({@link DiscussionAudience#everyTurnSharedWith}). It says only that
     * the call uses a new conversation: at that point nothing has been sent yet,
     * and the text after it reports the outcome (the answer with the new
     * conversation's id, or why it failed).
     */
    static final String PRIVATE_CONVERSATION_NOTE = "ℹ️ Conversation '%s' is not continued from here: other people take part in this "
            + "discussion, and that conversation holds turns that are not for them: from outside the discussion, or from before they took "
            + "part. This call uses a new conversation with the agent instead; what follows says how it went.\n";

    /**
     * The same for a conversation this call started itself: a person joined between
     * its start and the message.
     */
    static final String JOINED_WHILE_STARTING_NOTE = "ℹ️ Another person joined this discussion while the conversation with the agent was "
            + "being started. This call uses a further new conversation instead; what follows says how it went.\n";

    private static final String NOT_DELIVERED_ROSTER_CHANGED = "⚠️ The message was not delivered: who takes part in this discussion changed "
            + "while the conversation with the agent was being started. Try again shortly, without a conversationId.";

    private BooleanSupplier sharedDiscussion = () -> false;
    private Supplier<Set<String>> discussionChain = () -> Set.of();

    /**
     * In a discussion other people take part in, a conversation is continued by id
     * only when <em>every</em> turn stored in it was handed over from that
     * discussion or one further up the chain it was started from, and ran while
     * other people took part. What counts is who the history that would be reused
     * was written for: a conversation the user started themselves, one handed over
     * from here that they later wrote into directly, and one that began while they
     * were the only human in the discussion hold what is theirs alone, and the
     * model would answer from it into the discussion. The message then goes to a
     * new conversation, and the answer says so.
     *
     * @param sharedDiscussion
     *            asked at each continuation: whether somebody other than the user
     *            reads what this turn produces
     * @param discussionChain
     *            the ids of the discussion this turn answers into and of those it
     *            was started from
     */
    public ConverseWithAgentTool continueOnlyHandedOverWhen(BooleanSupplier sharedDiscussion, Supplier<Set<String>> discussionChain) {
        this.sharedDiscussion = sharedDiscussion != null ? sharedDiscussion : () -> false;
        this.discussionChain = discussionChain != null ? discussionChain : () -> Set.of();
        return this;
    }

    public ConverseWithAgentTool(IConversationService conversationService, String userId) {
        this(conversationService, userId, permissiveDefault(), 0);
    }

    /**
     * Permissive guardrails for a caller that supplies no config — delegation
     * allowed, still bounded by the {@link DynamicAgentConfig} defaults for depth
     * and per-task count. A bare {@code new DynamicAgentConfig()} would be
     * {@code enabled=false} and refuse everything.
     */
    private static DynamicAgentConfig permissiveDefault() {
        var permissive = new DynamicAgentConfig();
        permissive.setEnabled(true);
        permissive.setAllowDelegation(true);
        return permissive;
    }

    /** The stricter of this agent's limit and the one the chain carried in. */
    private int effectiveMaxDepth() {
        int own = config.getMaxDelegationDepth();
        return inheritedMaxDepth == null ? own : Math.min(own, inheritedMaxDepth);
    }

    /**
     * @param config
     *            dynamic-agent guardrails governing this delegation. {@code null}
     *            falls back to the same {@link #permissiveDefault()} the two-arg
     *            constructor uses — delegation allowed, still bounded by the
     *            {@link DynamicAgentConfig} depth and per-task defaults. A bare
     *            {@code new DynamicAgentConfig()} would be {@code enabled=false}
     *            and refuse everything, which is not what a caller that supplies no
     *            config means.
     * @param currentDepth
     *            how many delegation hops led to the current conversation (0 when a
     *            human started it)
     */
    public ConverseWithAgentTool(IConversationService conversationService, String userId, DynamicAgentConfig config, int currentDepth) {
        this(conversationService, userId, config, currentDepth, null);
    }

    /**
     * @param useCheck
     *            {@code (agentId, principal) -> boolean}: whether this user may use
     *            the target agent. Without it the model could open — or, through a
     *            conversation this user owns, keep talking to — any deployed agent
     *            in any workspace. {@code null} skips the check.
     */
    public ConverseWithAgentTool(IConversationService conversationService, String userId, DynamicAgentConfig config, int currentDepth,
            BiPredicate<String, String> useCheck) {
        this(conversationService, userId, config, currentDepth, useCheck, null);
    }

    /**
     * @param inheritedMaxDepth
     *            the depth ceiling the delegation chain carried in
     *            ({@link #CONTEXT_DELEGATION_DEPTH_MAX}), or {@code null} when this
     *            conversation was not reached by delegation. The stricter of it and
     *            this agent's own {@code maxDelegationDepth} applies, and is passed
     *            on.
     */
    public ConverseWithAgentTool(IConversationService conversationService, String userId, DynamicAgentConfig config, int currentDepth,
            BiPredicate<String, String> useCheck, Integer inheritedMaxDepth) {
        this(conversationService, userId, config, currentDepth, useCheck, inheritedMaxDepth, TurnCounter.local(), null, null);
    }

    /**
     * @param delegationCount
     *            the count {@code maxDelegationsPerTask} bounds. Pass
     *            {@link TurnCounter#onStep} so every instance built for the task
     *            during one turn spends the same budget; {@code null} counts per
     *            instance.
     */
    public ConverseWithAgentTool(IConversationService conversationService, String userId, DynamicAgentConfig config, int currentDepth,
            BiPredicate<String, String> useCheck, Integer inheritedMaxDepth, TurnCounter delegationCount) {
        this(conversationService, userId, config, currentDepth, useCheck, inheritedMaxDepth, delegationCount, null, null, null);
    }

    /**
     * The constructor taking file sharing and no {@link DelegationBudget}. There is
     * deliberately no eight-argument twin taking a budget: a literal {@code null}
     * last argument would then be ambiguous between the two. A budget goes through
     * the nine-argument constructor.
     *
     * @param shareBinding
     *            see the widest constructor
     */
    public ConverseWithAgentTool(IConversationService conversationService, String userId, DynamicAgentConfig config, int currentDepth,
            BiPredicate<String, String> useCheck, Integer inheritedMaxDepth, TurnCounter delegationCount,
            AttachmentShareBinding shareBinding) {
        this(conversationService, userId, config, currentDepth, useCheck, inheritedMaxDepth, delegationCount, null, shareBinding, null);
    }

    /**
     * @param delegationCount
     *            see the seven-argument constructor taking it
     * @param budget
     *            the delegating conversation's cost ceiling
     *            ({@link DelegationBudget}); {@code null} means none — no ceiling
     *            is passed down and nothing is charged back
     * @param shareBinding
     *            the files side of the turn, present only when the agent's
     *            {@code documents.sharing.delegation} is on. With it, every
     *            conversation this tool starts is recorded as started here — the
     *            only kind of conversation that may later receive this
     *            conversation's files — and {@link ConverseWithAgentAndFilesTool}
     *            can hand files on. {@code null}: no recording, no files.
     */
    public ConverseWithAgentTool(IConversationService conversationService, String userId, DynamicAgentConfig config, int currentDepth,
            BiPredicate<String, String> useCheck, Integer inheritedMaxDepth, TurnCounter delegationCount, DelegationBudget budget,
            AttachmentShareBinding shareBinding) {
        this(conversationService, userId, config, currentDepth, useCheck, inheritedMaxDepth, delegationCount, budget, shareBinding, null);
    }

    /**
     * Who a delegation runs as when the caller's own identity must not be used for
     * it — an email turn (email v2 plan §10.3).
     *
     * @param delegateUserId
     *            the user id a new delegate conversation starts as
     * @param accessPrincipal
     *            the principal the USE check asks about
     * @param onlyTargets
     *            the only agent ids this turn may talk to; {@code null} narrows
     *            nothing (the {@code allowedDelegationTargets} guardrail still
     *            applies)
     * @param newConversationsOnly
     *            whether a model-supplied {@code conversationId} is refused: a
     *            delegate conversation of another identity can never be this
     *            caller's to continue
     */
    public record CallerScope(String delegateUserId, String accessPrincipal, Set<String> onlyTargets, boolean newConversationsOnly,
            Map<String, Map<String, Context>> startContextByAgent) {
        public CallerScope {
            onlyTargets = onlyTargets == null ? null : Set.copyOf(onlyTargets);
            startContextByAgent = startContextByAgent == null ? Map.of() : Map.copyOf(startContextByAgent);
        }

        public CallerScope(String delegateUserId, String accessPrincipal, Set<String> onlyTargets, boolean newConversationsOnly) {
            this(delegateUserId, accessPrincipal, onlyTargets, newConversationsOnly, null);
        }

        /**
         * Whether the conversation is one the caller's mail asked for (a consultation
         * of a target the processor named), as opposed to a group member's delegation.
         */
        boolean isConsultation() {
            return onlyTargets != null;
        }
    }

    /**
     * The scope this tool runs under; {@code null} when the caller's own identity
     * serves every purpose.
     */
    private final CallerScope scope;

    /**
     * @param delegationCount
     *            see the seven-argument constructor taking it
     * @param budget
     *            see the nine-argument constructor
     * @param shareBinding
     *            see the nine-argument constructor
     * @param scope
     *            who the delegation runs as and whom it may reach, or {@code null}
     *            for the caller itself
     */
    public ConverseWithAgentTool(IConversationService conversationService, String userId, DynamicAgentConfig config, int currentDepth,
            BiPredicate<String, String> useCheck, Integer inheritedMaxDepth, TurnCounter delegationCount, DelegationBudget budget,
            AttachmentShareBinding shareBinding, CallerScope scope) {
        this.scope = scope;
        this.shareBinding = shareBinding;
        this.delegationCount = delegationCount != null ? delegationCount : TurnCounter.local();
        this.budget = budget != null ? budget : DelegationBudget.UNLIMITED;
        this.inheritedMaxDepth = inheritedMaxDepth;
        this.useCheck = useCheck;
        this.conversationService = conversationService;
        this.userId = userId;
        this.config = config != null ? config : permissiveDefault();
        this.currentDepth = Math.max(0, currentDepth);
    }

    @Tool("Send a message to another deployed EDDI agent and receive its response. "
            + "Use this for inter-agent delegation or consultation. "
            + "Provide an existing conversationId for multi-turn conversations, "
            + "or omit it to start a new conversation.")
    public String converseWithAgent(
                                    @P("The ID of the target agent to converse with") String agentId,
                                    @P("The message to send to the agent") String message,
                                    @P("Optional conversation ID for continuing a multi-turn conversation") String conversationId) {
        return converse(agentId, message, conversationId, null);
    }

    /**
     * The body both tool classes run. With {@code attachments} (only
     * {@link ConverseWithAgentAndFilesTool} passes any) the named files are shared
     * with the target conversation after every guardrail has passed and before the
     * message is sent, and the result says what was shared and what was refused
     * ahead of the delegate's answer.
     */
    String converse(String agentId, String message, String conversationId, List<String> attachments) {
        StringBuilder filesNote = new StringBuilder();
        // The stored files the first attempt granted, one entry per grant.
        List<String> granted = new ArrayList<>();
        String result = converseAndShare(agentId, message, conversationId, attachments, filesNote, false, granted);
        if (result == CONTINUE_IN_NEW_CONVERSATION) {
            // Between this call's check and its own turn the conversation took a turn from
            // outside the discussion, or somebody joined it: nothing ran there. The same
            // call again, without the conversation.
            boolean named = conversationId != null && !conversationId.isBlank();
            filesNote = new StringBuilder(named ? PRIVATE_CONVERSATION_NOTE.formatted(conversationId) : JOINED_WHILE_STARTING_NOTE);
            if (!granted.isEmpty()) {
                // A grant cannot be taken back and stays counted. The second attempt may
                // grant the same files once more even with the turn's allowance used up;
                // the calling agent is told where else they are readable.
                filesNote.append(
                        FILES_STAY_READABLE_NOTE.formatted(named ? "conversation '" + conversationId + "'" : "the conversation started first"));
            }
            result = converseAndShare(agentId, message, null, attachments, filesNote, true, granted);
            if (result == CONTINUE_IN_NEW_CONVERSATION) {
                result = NOT_DELIVERED_ROSTER_CHANGED;
            }
        }
        return filesNote.isEmpty() ? result : filesNote + result;
    }

    /**
     * Only about the grants already made: written before the second attempt, whose
     * own sharing result says what the new conversation received.
     */
    static final String FILES_STAY_READABLE_NOTE = "ℹ️ Files shared for this call were already made readable in %s "
            + "(the same user's conversation with the agent) and stay readable there.\n";

    /**
     * What {@link #converseAndShare} answers, by identity, when the conversation it
     * was to continue, or had just started, turned out to hold a turn that is not
     * for the people in the discussion once its own turn came up: nothing ran, and
     * the call is made again without it.
     */
    private static final String CONTINUE_IN_NEW_CONVERSATION = new String("continue in a new conversation");

    /**
     * @param retried
     *            whether this is the second attempt of one call
     *            ({@link #CONTINUE_IN_NEW_CONVERSATION}): it is one delegation, and
     *            counted once
     * @param granted
     *            the stored files granted for this call, one entry per grant: added
     *            to by the first attempt, read by the second as what it may grant
     *            again
     */
    private String converseAndShare(String agentId, String message, String conversationId, List<String> attachments,
                                    StringBuilder filesNote, boolean retried, List<String> granted) {
        // Whether the model named a conversation to continue, before the start branch
        // below fills conversationId in.
        boolean continuation = conversationId != null && !conversationId.isBlank();
        // Outside the try: a timeout settles what the delegated turn spent so far.
        double costBefore = 0.0;
        // The delegated conversation's total as last read (after a start turn), or NaN:
        // spent even when the settlement read fails.
        double knownCost = Double.NaN;
        OptionalDouble messageAllowance = OptionalDouble.empty();
        // The whole allowance handed down, before a start turn's spend is subtracted.
        OptionalDouble delegatedAllowance = OptionalDouble.empty();
        String delegatedConversation = null;
        // Held from admission until settled; settled on every exit (see finally).
        DelegationBudget.Hold hold = null;
        boolean settled = false;
        try {
            // --- Validate parameters ---
            if (agentId == null || agentId.isBlank()) {
                return "⚠️ Agent ID is required.";
            }
            if (message == null || message.isBlank()) {
                return "⚠️ Message is required.";
            }

            // --- Guardrail: delegation allowed at all (finding F18 / I4) ---
            if (!config.isEnabled() || !config.isAllowDelegation()) {
                LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: allowDelegation is off", agentId);
                return "⚠️ Delegating to another agent is not enabled for this agent.";
            }

            // --- Guardrail: target allowlist (finding F18) ---
            List<String> allowedTargets = config.getAllowedDelegationTargets();
            if (allowedTargets != null && !allowedTargets.isEmpty()
                    && allowedTargets.stream().filter(Objects::nonNull).noneMatch(t -> t.equals(agentId))) {
                LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: not in allowedDelegationTargets", agentId);
                return "⚠️ Agent '%s' is not an allowed delegation target. Allowed: %s".formatted(agentId, allowedTargets);
            }

            // --- Guardrail: the caller's scope (email v2 plan §10) ---
            // A turn a mail started may reach only the agents the mail asked for and the
            // integration allows; the set is decided before the turn, not by the model.
            if (scope != null && scope.onlyTargets() != null && !scope.onlyTargets().contains(agentId)) {
                LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: not a consultation this turn may make", sanitize(agentId));
                return ("⚠️ Agent '%s' cannot be consulted from this conversation: only an agent the sender named and the "
                        + "integration lists as consultable can be.").formatted(agentId);
            }
            if (scope != null && scope.newConversationsOnly() && conversationId != null && !conversationId.isBlank()) {
                LOGGER.warnf("[CONVERSE] Continuation of conversation '%s' refused: this caller always consults in a new conversation",
                        sanitize(conversationId));
                return "⚠️ A consultation from this conversation always starts a new conversation; call again without conversationId.";
            }

            // --- Guardrail: the user may use the target (M-A1) ---
            // For a continuation too: the ownership check below admits any conversation
            // of this user's, which says nothing about whether the user may still use the
            // agent behind it. Before the per-task counter, so a refusal burns no slot.
            String accessPrincipal = scope != null ? scope.accessPrincipal() : userId;
            if (useCheck != null && !useCheck.test(agentId, accessPrincipal)) {
                LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: the user has no access to it", sanitize(agentId));
                return "⚠️ Agent '%s' is not available to this user, so it cannot be consulted.".formatted(agentId);
            }

            // --- Guardrail: delegation depth (finding F18) ---
            // Without this an A→B→A cycle recurses unbounded: each hop without a
            // conversationId starts a FRESH conversation, so the busy-guard never fires.
            int maxDepth = effectiveMaxDepth();
            if (currentDepth >= maxDepth) {
                LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: depth %d would exceed maxDelegationDepth=%d",
                        agentId, currentDepth + 1, maxDepth);
                return ("⚠️ Maximum delegation depth (%d) reached — this conversation is already %d hop(s) deep. "
                        + "Answer directly instead of delegating further.").formatted(maxDepth, currentDepth);
            }

            // --- Guardrail: the caller's cost ceiling ---
            // A delegated turn spends in a conversation of its own. What the caller has
            // left under its ceiling is handed down as the callee's ceiling for the turn,
            // and a caller with nothing left does not delegate at all. Before the
            // per-task counter, so a refusal burns no slot.
            hold = budget.admit();
            OptionalDouble remaining = hold.allowance();
            if (hold.storeUnavailable()) {
                LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: its allowance could not be stored", sanitize(agentId));
                return "⚠️ No other agent can be consulted right now: the delegation's budget could not be recorded. Try again later.";
            }
            if (remaining.isPresent() && !(remaining.getAsDouble() > 0.0)) {
                LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: the conversation's cost ceiling is reached", sanitize(agentId));
                return "⚠️ This conversation's cost ceiling is reached, so no other agent can be consulted. Answer directly.";
            }

            // --- Guardrail: delegations per task (finding I4) ---
            if (!retried && delegationCount.increment() > config.getMaxDelegationsPerTask()) {
                LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: maxDelegationsPerTask=%d exhausted",
                        agentId, config.getMaxDelegationsPerTask());
                return "⚠️ Maximum delegations for this task (%d) reached.".formatted(config.getMaxDelegationsPerTask());
            }

            // --- Guardrail: cross-user conversation access (IDOR) ---
            // A model-chosen conversationId must belong to the same user this tool is
            // bound to (the parent conversation's owner). Without this the LLM could
            // continue ANOTHER user's conversation by supplying its id: the agent-id
            // say(...) overload this tool drives checks only that the agentId matches
            // the conversation, not who owns it. A new conversation (no id) is started
            // as this user below and needs no check; the target agent itself is already
            // bounded by the allowDelegation / allowedDelegationTargets guardrails
            // above. Internal group-orchestrator callers use IConversationService
            // directly and never pass through this tool.
            // What the callee's conversation had spent before this turn — the base the
            // charge-back below is measured from. Zero for a conversation started here.
            if (conversationId != null && !conversationId.isBlank()) {
                OwnershipCheck ownership = checkOwnedByBoundUser(conversationId, agentId);
                if (ownership.refusal() != null) {
                    return ownership.refusal();
                }
                costBefore = ownership.costBefore();
                if (ownership.startFresh()) {
                    // Not an error for the people in the discussion: the work goes on in
                    // a conversation of its own, and the model is told which.
                    filesNote.append(PRIVATE_CONVERSATION_NOTE.formatted(conversationId));
                    conversationId = null;
                    continuation = false;
                }
                // Before the message: without the callee on the allowance, a turn that
                // outlives this one would be counted at nothing when it expires.
                if (conversationId != null && !hold.started(conversationId)) {
                    LOGGER.warnf("[CONVERSE] Delegation to agent '%s' refused: its callee could not be recorded", sanitize(agentId));
                    return "⚠️ Agent '%s' was not consulted: the delegation's budget could not be recorded. Try again later."
                            .formatted(agentId);
                }
            }

            // Propagate the hop count so the callee's own converse_with_agent knows how
            // deep it is — the same mechanism GroupConversationService uses for groupDepth.
            //
            // It must ride on BOTH the start context AND every per-turn InputData:
            // Conversation.init() materializes the start context as context:delegationDepth
            // on step 0 only, while the delegated message is processed on the NEXT step —
            // which is the step AgentOrchestrator.resolveDelegationDepth reads. Without the
            // per-turn context the callee always resolves depth 0 and the cycle guard below
            // can never fire. Continuing an existing conversation (conversationId supplied)
            // never goes through startConversation at all and needs it for the same reason.
            Map<String, Context> delegationContext = new HashMap<>(Map.of(CONTEXT_DELEGATION_DEPTH,
                    new Context(Context.ContextType.string, String.valueOf(currentDepth + 1)),
                    CONTEXT_DELEGATION_DEPTH_MAX, new Context(Context.ContextType.string, String.valueOf(maxDepth))));
            // The caller's remaining allowance rides the same way, on both the start and
            // the message turn: the callee's spend gate holds the turn to it.
            DelegationBudget.addCeiling(delegationContext, remaining);
            hold.mark(delegationContext);
            // What the callee inherits from this turn, on both turns too: who reads the
            // answer does not change because the work changed hands.
            handOverContext.forEach(delegationContext::putIfAbsent);
            boolean fromPeer = peerOrigin.getAsBoolean();
            if (fromPeer) {
                delegationContext.put(A2AConversations.CONTEXT_PEER, new Context(Context.ContextType.string, "true"));
            }
            if (scope != null && scope.isConsultation()) {
                delegationContext.put(CONTEXT_CONSULTATION, new Context(Context.ContextType.string, "true"));
            }
            // A consulted target runs under its own email approval gate, as direct mail to
            // it
            // would: the caller's policy authorizes the delegation call, not what the child
            // does.
            if (scope != null && scope.startContextByAgent().containsKey(agentId)) {
                delegationContext.putAll(scope.startContextByAgent().get(agentId));
            }

            // --- Start new conversation if no conversationId provided ---
            boolean startedHere = false;
            boolean calleeRecorded = true;
            messageAllowance = remaining;
            delegatedAllowance = remaining;
            if (conversationId == null || conversationId.isBlank()) {
                try {
                    ConversationResult convResult = conversationService.startConversation(
                            DEFAULT_ENV, agentId, scope != null ? scope.delegateUserId() : userId, delegationContext);
                    conversationId = convResult.conversationId();
                    startedHere = true;
                    calleeRecorded = hold.started(conversationId);
                    // Recorded before anything else can fail: this conversation started
                    // it, so it — and only it — may receive this conversation's files.
                    if (shareBinding != null) {
                        shareBinding.recordStarted(conversationId);
                    }
                    LOGGER.debugf("[CONVERSE] Started new conversation '%s' with agent '%s'",
                            conversationId, agentId);
                } catch (Exception e) {
                    LOGGER.errorf("[CONVERSE] Failed to start conversation with agent '%s': %s",
                            agentId, e.getMessage());
                    // No conversation id to read the start turn's spend from: a failure
                    // after the start turn ran keeps the allowance held for this turn.
                    DelegationBudget.settleFailedStart(hold, remaining, e);
                    settled = true;
                    return "❌ Failed to start conversation with agent '%s': %s"
                            .formatted(agentId, e.getMessage());
                }
                // One allowance for both turns: what the start turn spent is not handed
                // to the message turn again.
                if (remaining.isPresent()) {
                    DelegationBudget.Observed started = DelegationBudget.observe(conversationService, conversationId);
                    double startCost = started.cost();
                    if (Double.isNaN(startCost)) {
                        // The start turn's spend could not be read. Fail closed on the message
                        // (the start may have used the whole allowance), but charge nothing:
                        // unknown is not spent. The allowance stays held for the rest of this
                        // turn instead, as for a delegation that timed out.
                        hold.keep(remaining.getAsDouble());
                        settled = true;
                        if (scope != null && scope.newConversationsOnly()) {
                            endQuietly(conversationId, "consult_start_unreadable");
                        }
                        return "⚠️ What agent '%s' spent starting could not be read, so the message was not sent. Try again later."
                                .formatted(agentId);
                    }
                    knownCost = startCost;
                    if (started.awaitingHuman()) {
                        // The start turn paused for approval: the message is not sent,
                        // and the caller is told so with the conversation id — also when
                        // the start used up the whole allowance. The paused turn can still
                        // be resumed, so the rest of its allowance stays held.
                        DelegationBudget.settlePaused(budget, hold, startCost, remaining);
                        settled = true;
                        if (scope != null && scope.newConversationsOnly()) {
                            return refuseScopedPause(agentId, conversationId, startCost, hold);
                        }
                        return pausedForApprovalMessage(conversationId, null);
                    }
                    if (!calleeRecorded) {
                        // As for a continued conversation, the message is not sent. The start turn
                        // ran: its spend is charged.
                        hold.charge(budget, startCost);
                        hold.finish(startCost);
                        settled = true;
                        if (scope != null && scope.newConversationsOnly()) {
                            endQuietly(conversationId, "consult_budget_unrecorded");
                        }
                        return "⚠️ Agent '%s' was started but not sent the message: the delegation's budget could not be recorded. Try again later."
                                .formatted(agentId);
                    }
                    messageAllowance = DelegationBudget.remainderAfter(remaining, startCost);
                    if (!(messageAllowance.getAsDouble() > 0.0)) {
                        hold.charge(budget, startCost);
                        hold.finish(startCost);
                        settled = true;
                        if (scope != null && scope.newConversationsOnly()) {
                            endQuietly(conversationId, "consult_budget_exhausted");
                        }
                        return "⚠️ This conversation's cost ceiling was reached while agent '%s' started, so the message was not sent."
                                .formatted(agentId);
                    }
                }
            }

            // --- Send message and wait for response ---
            // The context rides on the MESSAGE turn too — this is the turn the callee's
            // AgentOrchestrator actually builds its tool list for, and the branch that
            // reuses an existing conversationId never went through startConversation at
            // all.
            InputData inputData = new InputData();
            inputData.setInput(message);
            // Own copy: the map above is shared with the startConversation call, and
            // downstream turn processing may add context entries of its own.
            inputData.setContext(new HashMap<>(delegationContext));
            DelegationBudget.addCeiling(inputData.getContext(), messageAllowance);
            // From a discussion, every message turn carries the condition, whether or not
            // other people take part now and for a conversation started just above too: the
            // turn is checked again when it starts, on the history it runs on and with the
            // people who take part by then.
            Set<String> discussions = discussionChain.get();
            if (!discussions.isEmpty()) {
                inputData.setHistoryAudience(discussions);
            }

            // Settled against this conversation from here on only if it was started here
            // (its start turn is this delegation's spend) or once the message has been
            // submitted: a continuation whose say(...) is refused ran nothing for this
            // call, and the conversation-wide delta would charge other turns' spend.
            // Set before the files are shared: a share that fails must still settle the
            // start turn's spend against this conversation.
            if (startedHere) {
                delegatedConversation = conversationId;
            }

            // A continued conversation is marked as an A2A peer's in the store before the
            // files and the message, as A2ATaskHandler does: the turn's own mark is lost
            // with a turn that is cancelled or never stored. A started one carries it
            // from its start context. A mark that cannot be stored sends nothing.
            if (fromPeer && !startedHere) {
                conversationService.markA2aPeer(conversationId);
            }

            // --- Files: shared after every guardrail, before the message is sent ---
            if (!shareFiles(agentId, conversationId, continuation, attachments, inputData.getContext(), filesNote, retried, granted)) {
                // The conversation took a turn from outside the discussion since the check
                // above: nothing was granted and nothing is sent there.
                return CONTINUE_IN_NEW_CONVERSATION;
            }

            CompletableFuture<SimpleConversationMemorySnapshot> responseFuture = new CompletableFuture<>();
            final AtomicBoolean skipped = new AtomicBoolean();
            final String convId = conversationId;

            // Finding H7: a busy-skip (onSkipped, e.g. IN_PROGRESS) must NOT be
            // treated as a fresh response — the default onSkipped→onComplete would
            // return the PREVIOUS turn's output as if it answered this message.
            // Flag the skip and discriminate below (busy vs paused vs not-active).
            hold.messageSent();
            conversationService.say(DEFAULT_ENV, agentId, convId,
                    false, true, null, inputData, false,
                    new IConversationService.ConversationResponseHandler() {
                        @Override
                        public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                            responseFuture.complete(snapshot);
                        }

                        @Override
                        public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                            skipped.set(true);
                            responseFuture.complete(snapshot);
                        }
                    });
            delegatedConversation = convId;

            int timeoutSeconds = config.getDelegationTimeoutSeconds();
            SimpleConversationMemorySnapshot snapshot = responseFuture.get(timeoutSeconds, TimeUnit.SECONDS);

            // Charge-back: the callee's spend this turn (a new conversation's start
            // included) counts against the caller's ceilings. A turn that timed out is
            // not charged here — it was held to the ceiling passed down above.
            // A skipped message ran nothing for this call; only a conversation started
            // here still owes its start turn.
            //
            // The baseline is the callee conversation's total read before say(): a turn
            // of that conversation finishing in between would be charged to this call
            // too (the snapshot carries no per-turn cost). That needs the same user to
            // drive the same callee conversation concurrently, and it can only exhaust
            // the caller's ceiling early, never charge the tenant twice.
            boolean ranHere = !skipped.get() || startedHere;
            double spent = ranHere ? DelegationBudget.spentSince(costBefore, snapshot) : 0.0;
            if (ranHere && snapshot != null
                    && (snapshot.getConversationState() == ConversationState.AWAITING_HUMAN || mayHaveBeenStored(snapshot))) {
                // Paused for approval, not finished: a reviewer can resume the turn within
                // the allowance it was handed, so the rest stays held for this turn. The
                // same for a turn whose write was never confirmed: it may have been stored
                // paused, so it is settled as a pause would be.
                DelegationBudget.settlePaused(budget, hold, spent, delegatedAllowance);
            } else {
                hold.charge(budget, spent);
                hold.finish(spent);
            }
            settled = true;

            // Finding 25: the delegated conversation paused for human approval on
            // this turn. Return a structured, actionable result so the delegating
            // LLM can inform its user, rather than reporting "[no response]" and
            // silently losing the eventual approved output.
            if (scope != null && scope.newConversationsOnly()) {
                // A scoped consultation is one question in a conversation nobody can
                // continue: end it now, so it holds nothing open. One that paused for an
                // approval could never deliver its answer to this caller (the delegate
                // conversation is another identity's, and the asking turn is over by the
                // time anyone decides), so it is ended undecided and refused — approval of
                // a consultation belongs on the caller's converseWithAgent.
                boolean paused = snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN;
                if (paused) {
                    return refuseScopedPause(agentId, convId, spent, hold);
                }
                // Only a consultation the mail asked for is ended: a group member's delegation
                // keeps
                // its conversation open, since the delegate may have armed a next phase of
                // work.
                if (scope.isConsultation() && !endQuietly(convId, "consult_answered") && !endQuietly(convId, "consult_answered_retry")) {
                    LOGGER.warnf("[CONVERSE] Consultation conversation '%s' of agent '%s' answered but could not be ended; "
                            + "its answer is still returned", sanitize(convId), sanitize(agentId));
                }
            }
            // Not run because its user wrote into the conversation while this turn
            // waited: the message goes to a new conversation instead. Before the answers
            // about a pause or an ended conversation below: when that state comes from a
            // turn outside the discussion, it is not this caller's to be told about.
            if (skipped.get()) {
                // Refused by the check on the history itself: that answer needs no second
                // look at whose turns the conversation holds.
                if (snapshot != null && snapshot.getError() != null
                        && TurnError.HISTORY_NOT_FOR_AUDIENCE.equals(snapshot.getError().code())) {
                    return CONTINUE_IN_NEW_CONVERSATION;
                }
                OutsideTurn outside = turnFromOutside(convId, agentId);
                if (outside == OutsideTurn.YES) {
                    return CONTINUE_IN_NEW_CONVERSATION;
                }
                if (outside == OutsideTurn.UNKNOWN) {
                    return NOT_DELIVERED_UNCHECKED.formatted(convId) + notDelivered(filesNote);
                }
            }
            if (snapshot != null
                    && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                // Skipped because the conversation had paused before this message's turn
                // came up: the message, and the files granted for it, did not arrive.
                return pausedForApprovalMessage(convId, snapshot) + (skipped.get() ? notDelivered(filesNote) : "");
            }

            // Finding H7: the input was dropped without being processed (busy or no
            // longer active). Return an actionable "retry"/"not active" result — not
            // the stale previous-turn output.
            if (skipped.get()) {
                ConversationState state = snapshot != null ? snapshot.getConversationState() : null;
                if (state == ConversationState.ENDED || state == ConversationState.EXECUTION_INTERRUPTED) {
                    return ("⚠️ Agent conversation %s is no longer active (state: %s); the message was not "
                            + "delivered.").formatted(convId, state) + notDelivered(filesNote);
                }
                return ("⏳ Agent conversation %s is busy processing another turn; the message was not "
                        + "delivered — retry shortly.").formatted(convId) + notDelivered(filesNote);
            }

            // The turn ran but is not in the delegated conversation: never an answer.
            if (snapshot != null && TurnNotStored.isNotStored(snapshot.getError())) {
                return "⚠️ Agent conversation %s: %s".formatted(convId, TurnNotStored.userMessage(snapshot.getError()));
            }

            String response = extractResponse(snapshot);
            if ((response == null || response.isEmpty()) && snapshot != null
                    && snapshot.getConversationState() == ConversationState.ERROR) {
                // A failure, reported as one — never as text the delegating model
                // could take for the other agent's answer.
                LOGGER.warnf("[CONVERSE] Agent '%s' ended in ERROR without an answer in conversation '%s'", agentId, convId);
                return "❌ Agent '%s' failed to produce an answer: its conversation (%s) ended in ERROR. This is not the agent's "
                        .formatted(agentId, convId) + "answer; retry later or proceed without it.";
            }

            LOGGER.debugf("[CONVERSE] Agent '%s' responded in conversation '%s'", agentId, convId);

            return "✅ Agent response (conversationId: %s):\n%s".formatted(convId,
                    response != null && !response.isEmpty() ? response : "[no response]");

        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            // Finding 25: re-invoking against an already-paused delegated
            // conversation. Report the pending approval instead of hanging on the
            // delegation watchdog or surfacing a generic error.
            LOGGER.debugf("[CONVERSE] Conversation '%s' with agent '%s' is awaiting approval",
                    conversationId, agentId);
            // Paused by a turn from outside the discussion: that approval is not this
            // caller's to be told about, and the message goes to a new conversation.
            OutsideTurn outside = turnFromOutside(conversationId, agentId);
            if (outside == OutsideTurn.YES) {
                return CONTINUE_IN_NEW_CONVERSATION;
            }
            if (outside == OutsideTurn.UNKNOWN) {
                return NOT_DELIVERED_UNCHECKED.formatted(conversationId) + notDelivered(filesNote);
            }
            // Never a continuation (refused above), so the conversation ended here is
            // always one this call started.
            if (scope != null && scope.newConversationsOnly() && conversationId != null) {
                // A consultation paused while it started: nobody can continue it by id, so it
                // is ended and refused like one that paused on its message turn.
                double spent = DelegationBudget.settleUnfinished(budget, hold, conversationService, delegatedConversation, costBefore, knownCost,
                        delegatedAllowance, true);
                settled = true;
                return refuseScopedPause(agentId, conversationId, spent, hold);
            }
            // Already-paused at submit — no snapshot available here, so we cannot
            // determine the pause type; report the base (RULE-shaped) message.
            return pausedForApprovalMessage(conversationId, null) + notDelivered(filesNote);
        } catch (InterruptedException e) {
            // The tool's own timeout cancelled this wait: the delegated turn may still
            // be running, exactly as on a timeout below.
            LOGGER.warnf("[CONVERSE] Interrupted waiting for agent '%s' response", agentId);
            try {
                // This conversation's step may be stored before a charge made here, so the
                // stored allowance accounts for the delegation when there is one.
                if (delegatedConversation == null || hold == null || !hold.abandon()) {
                    DelegationBudget.settleUnfinished(budget, hold, conversationService, delegatedConversation, costBefore, knownCost,
                            delegatedAllowance, true);
                }
                settled = true;
            } finally {
                // Restored only after the settlement read: with the flag set, the store
                // read can fail (a blocking driver waiting for a connection), and the
                // spend the callee recorded would go uncharged.
                Thread.currentThread().interrupt();
            }
            return "⚠️ Stopped waiting for agent '%s' to respond.".formatted(agentId);
        } catch (TimeoutException e) {
            LOGGER.warnf("[CONVERSE] Timeout waiting for agent '%s' response", agentId);
            // The delegated turn may still be running: charge what it has recorded so
            // far, and hold the rest of its allowance for this turn, so repeated
            // timeouts cannot hand the same money out again.
            // The ORIGINAL allowance: settleUnfinished subtracts everything observed since
            // costBefore, the start turn's spend included — the reduced message allowance
            // would subtract it twice and hold too little.
            DelegationBudget.settleUnfinished(budget, hold, conversationService, delegatedConversation, costBefore, knownCost, delegatedAllowance,
                    true);
            settled = true;
            // The number has to come from the same config the wait used, or the
            // message tells the model a limit that was never applied — which is how
            // a stale "(60s limit)" survived the timeout becoming configurable.
            return "⚠️ Timeout waiting for agent '%s' to respond (%ds limit).".formatted(agentId,
                    config.getDelegationTimeoutSeconds());
        } catch (IConversationService.ConversationHistoryAudienceException e) {
            // The conversation holds a turn that is not for the discussion: nothing ran.
            return CONTINUE_IN_NEW_CONVERSATION;
        } catch (Exception e) {
            // Ended by a turn from outside the discussion: the same, a new conversation.
            if (e instanceof IConversationService.ConversationEndedException) {
                OutsideTurn outside = turnFromOutside(conversationId, agentId);
                if (outside == OutsideTurn.YES) {
                    return CONTINUE_IN_NEW_CONVERSATION;
                }
                if (outside == OutsideTurn.UNKNOWN) {
                    return NOT_DELIVERED_UNCHECKED.formatted(conversationId) + notDelivered(filesNote);
                }
            }
            LOGGER.errorf("[CONVERSE] Error conversing with agent '%s': %s", agentId, e.getMessage());
            return "❌ Error conversing with agent '%s': %s".formatted(agentId, e.getMessage());
        } finally {
            boolean cutOff = !settled && hold != null && delegatedConversation != null && Thread.currentThread().isInterrupted();
            if (!settled && hold != null && !(cutOff && hold.abandon())) {
                // Every other exit — a refusal, a failed start, say() throwing after the
                // start spent, an approval pause: charge what the delegated conversation
                // recorded (nothing when there is none) and stop holding.
                DelegationBudget.settleUnfinished(budget, hold, conversationService, delegatedConversation, costBefore, knownCost, delegatedAllowance,
                        false);
            }
        }
    }

    /**
     * Whether the delegated turn ran but its write was never confirmed — see
     * {@link TurnNotStored#mayHaveBeenStored}: a reviewer could then resume it
     * within the allowance it was handed.
     */
    private static boolean mayHaveBeenStored(SimpleConversationMemorySnapshot snapshot) {
        return TurnNotStored.mayHaveBeenStored(snapshot.getError());
    }

    /**
     * Shares the named files with {@code targetConversationId} and puts each shared
     * one on the message turn's context as {@code attachment_<n>} =
     * {@code {storageRef, fileName}} — the shape a client's stored-reference
     * attachment has, so the delegate's own pipeline resolves (against its grant)
     * and forwards it exactly as if a user had attached it — plus the share depth
     * the delegate's own shares are counted from. On the message turn, not the
     * start context: the start context reaches step 0 only.
     *
     * @return {@code false} when nothing was granted because the conversation to
     *         use holds a turn that is not for the people in the discussion: the
     *         call goes to a new conversation
     */
    private boolean shareFiles(String agentId, String targetConversationId, boolean continuation, List<String> attachments,
                               Map<String, Context> turnContext, StringBuilder filesNote, boolean retried, List<String> granted) {
        if (attachments == null || attachments.stream().allMatch(a -> a == null || a.isBlank())) {
            return true;
        }
        if (shareBinding == null) {
            filesNote.append("⚠️ Files not shared: ").append(Refusal.UNAVAILABLE.text()).append(".\n");
            return true;
        }
        // A continued conversation must also still run the agent the model names: the
        // engine refuses the message otherwise, and the grant would be made — and
        // audited — for an agent that never receives the files. And it must be able
        // to take the turn now: a grant into a busy, paused or ended conversation
        // would be readable there without the turn that carries the file.
        ShareResult result;
        boolean othersTakePart = sharedDiscussion.getAsBoolean();
        ConversationMemorySnapshot target = continuation || othersTakePart ? targetSnapshot(targetConversationId) : null;
        // Read just now, so asked once more before anything is granted: a turn that is
        // not for the people in the discussion means no grant there at all.
        if (target != null && othersTakePart && !DiscussionAudience.everyTurnSharedWith(target, discussionChain.get())) {
            return false;
        }
        if (continuation) {
            if (target == null || !agentId.equals(target.getAgentId())) {
                result = shareBinding.refuseAll(attachments, Refusal.TARGET);
            } else if (target.getConversationState() != null && NOT_RECEIVING.contains(target.getConversationState())) {
                result = shareBinding.refuseAll(attachments,
                        "the agent's conversation cannot take a message now (" + target.getConversationState()
                                + "); name the files again once it can");
            } else {
                result = shareBinding.shareTo(targetConversationId, agentId, attachments);
            }
        } else {
            result = shareBinding.shareTo(targetConversationId, agentId, attachments, retried ? granted : List.of());
        }
        if (!retried) {
            result.shared().forEach(shared -> granted.add(shared.selector().storageRef()));
        }
        int index = 0;
        for (ShareResult.Shared shared : result.shared()) {
            Map<String, Object> value = new LinkedHashMap<>();
            AttachmentSelector selector = shared.selector();
            value.put(AttachmentContextExtractor.FIELD_STORAGE_REF, selector.storageRef());
            // A part keeps the sender's pages: the delegate's intake checks them and never
            // re-derives them from the unit under its own split.
            putPart(value, AttachmentContextExtractor.FIELD_PAGES, selector.pages());
            putPart(value, AttachmentContextExtractor.FIELD_UNIT, selector.unit());
            putPart(value, AttachmentContextExtractor.FIELD_SPLIT, selector.split());
            // A part keeps the stored file's name: the part travels in its fields, and a
            // label such as "book.pdf — u3, p.7–9" is a name the delegate's readAttachment
            // and share listing could never find. Its intake takes the store's name.
            if (shared.fileName() != null && selector.isWholeFile()) {
                value.put("fileName", shared.fileName());
            }
            turnContext.put(AttachmentContextExtractor.ATTACHMENT_PREFIX + index++, new Context(Context.ContextType.object, value));
        }
        if (!result.shared().isEmpty()) {
            turnContext.put(CONTEXT_ATTACHMENT_SHARE_DEPTH,
                    new Context(Context.ContextType.string, String.valueOf(shareBinding.currentDepth() + 1)));
            turnContext.put(CONTEXT_ATTACHMENT_SHARE_DEPTH_MAX,
                    new Context(Context.ContextType.string, String.valueOf(shareBinding.maxDepth())));
            filesNote.append(SHARED_NOTE)
                    .append(String.join(", ", result.shared().stream().map(ShareResult.Shared::fileName).toList())).append(".\n");
        }
        if (!result.refused().isEmpty()) {
            boolean capped = false;
            List<String> reasons = new ArrayList<>();
            for (ShareResult.Refused refused : result.refused()) {
                reasons.add(refused.requestedName() + " (" + refused.reason() + ")");
                capped |= Refusal.FILES_PER_SHARE.text().equals(refused.reason());
            }
            filesNote.append("⚠️ Not shared: ").append(String.join("; ", reasons)).append('.');
            if (capped) {
                filesNote.append(" At most ").append(shareBinding.maxFilesPerShare()).append(" files can be shared per call.");
            }
            filesNote.append('\n');
        }
        LOGGER.debugf("[CONVERSE] Shared %d file(s) with agent '%s' (%d refused)", (Object) result.shared().size(), sanitize(agentId),
                result.refused().size());
        return true;
    }

    /** The answer of {@link #turnFromOutside}. */
    private enum OutsideTurn {
        NO, YES, UNKNOWN
    }

    /**
     * The answer for {@link OutsideTurn#UNKNOWN}: nothing about the conversation's
     * state, which may come from a turn outside the discussion.
     */
    private static final String NOT_DELIVERED_UNCHECKED = "⚠️ The message was not delivered to agent conversation %s: whether that conversation "
            + "can be continued from this discussion could not be checked just now. Try again shortly, or leave out the conversationId to "
            + "use a new conversation.";

    /**
     * Whether a conversation this call used from a discussion other people take
     * part in holds a turn that is not for them. Asked when the conversation did
     * not take the message, before its state is reported. Decided on one read;
     * {@link OutsideTurn#UNKNOWN} when that read fails or does not show the bound
     * user's conversation with this agent.
     */
    private OutsideTurn turnFromOutside(String conversationId, String agentId) {
        // A scoped consultation answers into no discussion and ends what it started.
        if (conversationId == null || (scope != null && scope.newConversationsOnly()) || !sharedDiscussion.getAsBoolean()) {
            return OutsideTurn.NO;
        }
        ConversationMemorySnapshot current = targetSnapshot(conversationId);
        if (current == null || userId == null || userId.isBlank() || !userId.equals(current.getUserId())
                || !agentId.equals(current.getAgentId())) {
            LOGGER.warnf("[CONVERSE] Conversation '%s' did not take the message, and whether it can be continued from this discussion "
                    + "could not be checked", sanitize(conversationId));
            return OutsideTurn.UNKNOWN;
        }
        return DiscussionAudience.everyTurnSharedWith(current, discussionChain.get()) ? OutsideTurn.NO : OutsideTurn.YES;
    }

    /**
     * The snapshot of a continued target conversation — its agent and state — or
     * {@code null} when it cannot be read, which counts as a target that may not
     * receive files.
     */
    private ConversationMemorySnapshot targetSnapshot(String conversationId) {
        try {
            return conversationService.getConversationMemorySnapshot(conversationId);
        } catch (Exception e) {
            LOGGER.debugf("[CONVERSE] Could not read the agent of conversation '%s': %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * For a call whose message did not reach the agent's turn: files were granted
     * before it was sent, but only a turn that carries them hands them over. The
     * pre-check refuses to grant into a conversation that is not receiving, so this
     * is left for a target that turned busy, ended or paused between that check and
     * the send. Empty when nothing was shared.
     */
    private static String notDelivered(StringBuilder filesNote) {
        return filesNote.indexOf(SHARED_NOTE) < 0
                ? ""
                : "\nThe files above were granted but did not reach the agent: name them again in attachments when you retry.";
    }

    /**
     * Structured, actionable result for a delegated conversation that is awaiting
     * human approval. The delegating LLM should relay this to its user and NOT
     * treat the delegation as failed — the nested pause is intentional and must NOT
     * be auto-cancelled. Re-invoke this tool with the same conversationId once a
     * reviewer has decided.
     */
    private String pausedForApprovalMessage(String conversationId, SimpleConversationMemorySnapshot snapshot) {
        var message = new StringBuilder(
                ("PAUSED_FOR_APPROVAL: the delegated agent's conversation %s requires human approval "
                        + "before it can continue. A reviewer must decide via POST /agents/%s/resume "
                        + "(APPROVED or REJECTED); re-invoke this tool with the same conversationId afterwards "
                        + "to retrieve the outcome.").formatted(conversationId, conversationId));

        // Task 13 (additive): a TOOL_CALL pause names the pause type and the gated
        // tool NAMES (names only — never arguments, raw or redacted). A RULE pause
        // leaves the message shape unchanged.
        String pauseType = snapshot != null ? snapshot.getHitlPauseType() : null;
        if ("TOOL_CALL".equals(pauseType)) {
            message.append(" pauseType=TOOL_CALL.");
            List<String> toolNames = pendingToolNames(snapshot);
            if (!toolNames.isEmpty()) {
                message.append(" Gated tools: ").append(String.join(", ", toolNames)).append('.');
            }
        }
        return message.toString();
    }

    /**
     * Task 13: the gated tool NAMES from a TOOL_CALL pause snapshot — names ONLY,
     * never arguments (raw or redacted), for privacy. Returns an empty list when no
     * batch is present.
     */
    private List<String> pendingToolNames(SimpleConversationMemorySnapshot snapshot) {
        var batch = snapshot != null ? snapshot.getHitlPendingToolCalls() : null;
        if (batch == null || batch.getCalls() == null) {
            return Collections.emptyList();
        }
        return batch.getCalls().stream()
                .map(PendingToolCall::getToolName)
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * Ends a scoped consultation's conversation; a failure only costs retention.
     */
    private boolean endQuietly(String conversationId, String reason) {
        try {
            conversationService.endConversation(conversationId, "system:consult", reason);
            return true;
        } catch (Exception e) {
            LOGGER.debugf("[CONVERSE] Consultation conversation '%s' could not be ended: %s", sanitize(conversationId), e.getMessage());
            return false;
        }
    }

    /**
     * A scoped consultation that paused for an approval — on its start turn or on
     * its message turn — can never deliver its answer to this caller (the delegate
     * conversation is another identity's, and the asking turn is over by the time
     * anyone decides): it is ended undecided and refused. Once the end is confirmed
     * nothing can resume it, so only {@code spent}, which is already charged,
     * counts; an end that failed keeps the rest of the allowance held.
     */
    private String refuseScopedPause(String agentId, String conversationId, double spent, DelegationBudget.Hold hold) {
        boolean ended = endQuietly(conversationId, "consult_needs_approval");
        if (ended && hold != null) {
            hold.finish(spent);
        }
        LOGGER.warnf("[CONVERSE] Consultation of agent '%s' paused for approval; ended without an answer", sanitize(agentId));
        return ("⚠️ Agent '%s' needs a human approval to answer, which a consultation from this conversation cannot "
                + "wait for; its conversation was ended. Answer without it.").formatted(agentId);
    }

    private record OwnershipCheck(String refusal, double costBefore, boolean startFresh) {
        OwnershipCheck(String refusal, double costBefore) {
            this(refusal, costBefore, false);
        }

        static OwnershipCheck refused(String refusal) {
            return new OwnershipCheck(refusal, 0.0);
        }

        /** The user's own conversation, but not one to continue from here. */
        static OwnershipCheck fresh() {
            return new OwnershipCheck(null, 0.0, true);
        }
    }

    private static final String OWNERSHIP_UNVERIFIED = "⚠️ Conversation '%s' cannot be continued because its ownership could not be verified.";

    /**
     * Refuses when a model-supplied {@code conversationId} belongs to a user other
     * than the one this tool is bound to.
     *
     * <p>
     * Without a bound identity (the parent conversation records no user) nothing
     * can be compared, so a supplied id is refused outright: otherwise an anonymous
     * parent could continue any user's conversation by id. Starting a new
     * conversation (no id) is unaffected. A conversation that cannot be found is
     * left to the downstream {@code say(...)} call to surface; any other
     * verification failure — including a conversation that records no owner — fails
     * closed: the conversation is not driven unless ownership could be confirmed.
     *
     * @return a user-facing refusal (null when the conversation may be driven), and
     *         the conversation's spend so far — the base of the charge-back
     */
    private OwnershipCheck checkOwnedByBoundUser(String conversationId, String agentId) {
        if (userId == null || userId.isBlank()) {
            // Fail closed: with no bound identity there is nothing to compare the
            // owner against, and the agent-id say(...) overload checks only the agent
            // match — so allowing this would let an anonymous parent conversation
            // continue any user's conversation by id.
            LOGGER.warnf("[CONVERSE] Refused continuation of conversation '%s': no bound user to verify ownership against",
                    conversationId);
            return OwnershipCheck.refused(OWNERSHIP_UNVERIFIED.formatted(conversationId));
        }
        try {
            var snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            String owner = snapshot != null ? snapshot.getUserId() : null;
            if (owner == null || owner.isBlank()) {
                // Fail closed: the conversation id is model-supplied, and the agent-id
                // say(...) overload checks only the agent match — so an ownerless
                // (legacy) conversation would otherwise be drivable by any bound user.
                LOGGER.warnf("[CONVERSE] Refused continuation of conversation '%s': ownership could not be established",
                        conversationId);
                return OwnershipCheck.refused(OWNERSHIP_UNVERIFIED.formatted(conversationId));
            }
            if (!owner.equals(userId)) {
                LOGGER.warnf("[CONVERSE] Refused continuation of conversation '%s' owned by another user", conversationId);
                return OwnershipCheck.refused("⚠️ Conversation '%s' does not belong to you and cannot be continued.".formatted(conversationId));
            }
            // say(...) refuses another agent's conversation too, but only after the A2A
            // peer mark would have been stored on it for good.
            if (!agentId.equals(snapshot.getAgentId())) {
                LOGGER.warnf("[CONVERSE] Refused continuation of conversation '%s': it is not a conversation with agent '%s'",
                        sanitize(conversationId), sanitize(agentId));
                return OwnershipCheck.refused("⚠️ Conversation '%s' is not a conversation with agent '%s' and cannot be continued."
                        .formatted(conversationId, agentId));
            }
            if (sharedDiscussion.getAsBoolean() && !DiscussionAudience.everyTurnSharedWith(snapshot, discussionChain.get())) {
                LOGGER.infof("[CONVERSE] Conversation '%s' is not continued: it holds a turn that is not for the other people in the "
                        + "discussion this turn answers into; a new conversation is started", sanitize(conversationId));
                return OwnershipCheck.fresh();
            }
            return new OwnershipCheck(null, ConversationMemoryUtilities.totalCost(snapshot));
        } catch (IResourceStore.ResourceNotFoundException e) {
            // Unknown conversation — let the downstream say(...) path surface it.
            return new OwnershipCheck(null, 0.0);
        } catch (Exception e) {
            LOGGER.warnf("[CONVERSE] Could not verify ownership of conversation '%s': %s", conversationId, e.getMessage());
            return OwnershipCheck.refused("⚠️ Could not verify access to conversation '%s'.".formatted(conversationId));
        }
    }

    /**
     * Extracts the human-readable text from a conversation memory snapshot.
     * Delegates to shared utility.
     */
    private String extractResponse(SimpleConversationMemorySnapshot snapshot) {
        return ConversationOutputExtractor.extractResponse(snapshot);
    }

    private static void putPart(Map<String, Object> value, String field, String part) {
        if (part != null && !part.isBlank()) {
            value.put(field, part);
        }
    }
}
