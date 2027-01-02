/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.hitl.review.HitlDecisionValidator;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionCandidate;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Human-in-the-loop approvals in Teams: the approval card posted into the
 * integration's {@code hitlApprovalConversationId} when one of its
 * conversations pauses, and the decision an approver makes on it.
 * <p>
 * Posting and accepting follow {@link ChatHitlNotices}: the card is recorded
 * for its pause before it is posted (in the shared approval-record store, under
 * {@code teams|<integration name>}), and a decision is accepted only from that
 * card, for the pause it was posted for.
 * <p>
 * A decision ({@code invoke} {@code adaptiveCard/action}) is checked in this
 * order, failing closed at each step:
 * <ol>
 * <li>the action names an integration that declares the verified app id and
 * whose approval conversation is the one the click came from;</li>
 * <li>the activity's tenant is one that integration accepts, and its connection
 * still holds the app's identity;</li>
 * <li>the clicking user's Entra object id is in
 * {@code hitlApproverAadObjectIds} (no list, no decisions);</li>
 * <li>{@link ChatHitlNotices#checkCard}: the card, the current pause.</li>
 * </ol>
 * The decision is recorded as {@code teams:<appId>:<tenant>:<objectId>}. The
 * resumed turn's outcome is posted by {@link TeamsHitlResumeObserver}.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsHitlSupport {

    private static final Logger LOGGER = Logger.getLogger(TeamsHitlSupport.class);

    static final String NOT_AN_APPROVER = "You are not an approver for this card.";
    static final String NOT_THIS_BOT = "This card does not belong to this bot's approval conversation.";
    static final String PLAN_CHANGED = "⚠️ Not applied: the request this card was posted for has changed since.";
    static final String PLAN_CHANGED_DETAIL = "Nothing was run and the request is still waiting — review the current request in the Manager.";
    static final String CARD_NOT_ON_RECORD = "This card is no longer on record, so it cannot decide. "
            + "Review the request in the Manager.";
    public static final String RETRY = "The approval could not be checked right now. Please try again.";

    /** {@code %s} is the conversation id, as shown on the card. */
    static final String DROPPED = "⚠️ Not applied: EDDI could not carry out the decision for conversation %s, so the request still waits. "
            + "Decide it in the Manager, or have its user write in the thread again to get a new card.";

    static final int BOOKMARK_READ_ATTEMPTS = 5;
    static final long BOOKMARK_READ_DELAY_MS = 100;

    private final ChannelTargetRouter router;
    private final TeamsChannelType channelType;
    private final ChannelConnectionCredentials credentials;
    private final IConversationService conversationService;
    private final TeamsConnectorClient connector;
    private final ITeamsConversationReferenceStore references;
    private final ISlackApprovalRecordStore approvalRecords;
    private final TeamsMetrics metrics;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @Inject
    public TeamsHitlSupport(ChannelTargetRouter router, TeamsChannelType channelType, ChannelConnectionCredentials credentials,
            IConversationService conversationService, TeamsConnectorClient connector, ITeamsConversationReferenceStore references,
            ISlackApprovalRecordStore approvalRecords, TeamsMetrics metrics) {
        this.router = router;
        this.channelType = channelType;
        this.credentials = credentials;
        this.conversationService = conversationService;
        this.connector = connector;
        this.references = references;
        this.approvalRecords = approvalRecords;
        this.metrics = metrics != null ? metrics : TeamsMetrics.none();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }

    /** The approval-record key of an integration. */
    static String recordKey(ChannelIntegrationConfiguration integration) {
        return ISlackApprovalRecordStore.TEAMS_INTEGRATION_PREFIX + integration.getName();
    }

    // ─── Posting ──────────────────────────────────────────────────────────

    /**
     * The pause bookmark of a conversation, read again briefly when the pause is
     * not persisted yet (the say callback can fire before the bookmark is stored).
     */
    ConversationMemorySnapshot loadBookmark(String conversationId) {
        ConversationMemorySnapshot last = null;
        for (int attempt = 0; attempt < BOOKMARK_READ_ATTEMPTS; attempt++) {
            try {
                last = conversationService.getConversationMemorySnapshot(conversationId);
                if (last != null && last.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    return last;
                }
            } catch (Exception e) {
                LOGGER.debugf("Could not load the HITL bookmark of %s (attempt %d): %s", sanitize(conversationId), attempt + 1,
                        e.getMessage());
            }
            if (attempt + 1 < BOOKMARK_READ_ATTEMPTS) {
                try {
                    Thread.sleep(BOOKMARK_READ_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return last;
    }

    /**
     * Posts the approval card of a paused conversation into the integration's
     * approval conversation. No-op when none is configured, or when this pause
     * already has a card.
     */
    public void notifyApprovers(ChannelIntegrationConfiguration integration, String appId, String conversationId, String agentId,
                                ConversationMemorySnapshot bookmark) {
        if (integration == null || integration.getPlatformConfig() == null) {
            return;
        }
        Map<String, String> pc = integration.getPlatformConfig();
        String target = pc.get(TeamsChannelType.KEY_HITL_CONVERSATION_ID);
        boolean approvers = !TeamsChannelType.guidList(pc.get(TeamsChannelType.KEY_HITL_APPROVERS)).values().isEmpty();
        String key = recordKey(integration);
        String[] recordFailure = new String[1];
        ChatHitlNotices.CardPlan plan = ChatHitlNotices.planApprovalCard(target, approvers, true, bookmark, (cardId, pauseEpoch) -> {
            try {
                return approvalRecords.tryRecord(key, conversationId, pauseEpoch, cardId, target);
            } catch (RuntimeException e) {
                recordFailure[0] = e.getMessage();
                throw e;
            }
        });
        if (!plan.post()) {
            return;
        }
        if (plan.noActionsReason() == ChatHitlNotices.NoActionsReason.RECORD_FAILED) {
            LOGGER.errorf("[TEAMS] Could not record the approval card for %s — posting it without buttons: %s", sanitize(conversationId),
                    recordFailure[0]);
        }
        try {
            postCard(integration, appId, conversationId, agentId, bookmark, target, plan);
        } catch (RuntimeException e) {
            // Whatever failed, no card is known to be there: without its record, the
            // user's next message posts one.
            forget(plan, key, conversationId);
            LOGGER.warnf("[TEAMS] Could not post the approval card for %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
        }
    }

    private void postCard(ChannelIntegrationConfiguration integration, String appId, String conversationId, String agentId,
                          ConversationMemorySnapshot bookmark, String target, ChatHitlNotices.CardPlan plan) {
        Optional<ITeamsConversationReferenceStore.TeamsConversationReference> reference = references.find(appId, target);
        if (reference.isEmpty()) {
            LOGGER.warnf("[TEAMS] Integration '%s' has never seen its approval conversation %s — add the app to that conversation "
                    + "so the bot can reach it; approval card for %s not posted", sanitize(integration.getName()), sanitize(target),
                    sanitize(conversationId));
            forget(plan, recordKey(integration), conversationId);
            return;
        }
        String pauseType = bookmark != null ? bookmark.getHitlPauseType() : null;
        boolean toolPause = "TOOL_CALL".equals(pauseType);
        boolean editable = !toolPause && answerEditable(bookmark);
        Map<String, Object> card = TeamsHitlCards.approvalCard(plan, integration.getName(), conversationId, agentId,
                bookmark != null ? HitlPlanHash.presentable(bookmark.getHitlPlanHash()) : null,
                bookmark != null ? bookmark.getHitlPendingToolCalls() : null, editable);
        Map<String, Object> activity = new LinkedHashMap<>();
        activity.put("type", "message");
        activity.put("summary", "A conversation is awaiting approval");
        activity.put("attachments", List.of(TeamsHitlCards.attachment(card)));
        connector.send(integration, reference.get().serviceUrl(), target, null, activity);
        metrics.activity(TeamsMetrics.APPROVAL_CARD_POSTED);
    }

    private static boolean answerEditable(ConversationMemorySnapshot bookmark) {
        try {
            HitlRevisionCandidate candidate = bookmark == null ? null : HitlDecisionValidator.candidateOf(bookmark);
            return candidate != null && candidate.isEditable();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void forget(ChatHitlNotices.CardPlan plan, String key, String conversationId) {
        if (!plan.recorded()) {
            return;
        }
        try {
            // Bound to this card: a card posted for the same pause meanwhile keeps its
            // record.
            approvalRecords.deleteCard(key, conversationId, plan.pauseEpoch(), plan.cardId());
        } catch (RuntimeException e) {
            LOGGER.warnf("[TEAMS] Could not delete the record of an undelivered approval card for %s: %s", sanitize(conversationId),
                    e.getMessage());
        }
    }

    // ─── Deciding ─────────────────────────────────────────────────────────

    /** The body of a synchronous invoke response. */
    static Map<String, Object> cardResponse(Map<String, Object> card) {
        return Map.of("statusCode", 200, "type", TeamsHitlCards.CONTENT_TYPE, "value", card);
    }

    public static Map<String, Object> messageResponse(String text) {
        return Map.of("statusCode", 200, "type", "application/vnd.microsoft.activity.message", "value", text);
    }

    /**
     * Handles an {@code adaptiveCard/action} invoke of a verified activity and
     * returns the response body Teams expects synchronously: the refreshed card, or
     * a message that leaves the card as it is.
     */
    public Map<String, Object> handleInvoke(String appId, JsonNode node) {
        JsonNode action = node.path("value").path("action");
        String verb = text(action, "verb");
        JsonNode data = action.path("data");
        if (!"1".equals(text(data, TeamsHitlCards.DATA_MARKER)) || !(TeamsHitlCards.VERB_APPROVE.equals(verb)
                || TeamsHitlCards.VERB_REJECT.equals(verb))) {
            return messageResponse("This action is not supported.");
        }
        HitlVerdict verdict = TeamsHitlCards.VERB_APPROVE.equals(verb) ? HitlVerdict.APPROVED : HitlVerdict.REJECTED;
        TeamsActivityHandler.Activity activity = TeamsActivityHandler.parse(node);
        String integrationName = text(data, TeamsHitlCards.DATA_INTEGRATION);
        String subject = text(data, TeamsHitlCards.DATA_SUBJECT);
        if (integrationName == null || subject == null || activity.conversationId() == null) {
            return refused("malformed action", null, null, activity);
        }

        // 1. The integration the action names, bound to this bot and to the
        // conversation the click came from.
        ChannelIntegrationConfiguration integration = router.getIntegrationByName(TeamsChannelType.ID, integrationName)
                .filter(cfg -> channelType.applicationId(cfg.getPlatformConfig()).filter(appId::equals).isPresent())
                .filter(cfg -> activity.baseConversationId().equals(cfg.getPlatformConfig().get(TeamsChannelType.KEY_HITL_CONVERSATION_ID)))
                .orElse(null);
        if (integration == null) {
            return refused("the card is not this bot's approval conversation", NOT_THIS_BOT, integrationName, activity);
        }
        // 2. Tenant and connection identity, as for every activity.
        String tenantId = activity.tenantId() == null ? null : activity.tenantId().toLowerCase(Locale.ROOT);
        if (!TeamsChannelType.isGuid(tenantId) || !TeamsChannelType.acceptedTenants(integration.getPlatformConfig()).contains(tenantId)) {
            return refused("tenant not accepted", NOT_AN_APPROVER, integrationName, activity);
        }
        if (!credentials.holdsRequiredIdentity(channelType, integration)) {
            return refused("connection is not the app's own", RETRY, integrationName, activity);
        }
        // 3. The approver, by Entra object id. No list means no decisions.
        String objectId = activity.fromAadObjectId() == null ? null : activity.fromAadObjectId().toLowerCase(Locale.ROOT);
        Set<String> approvers = Set.copyOf(
                TeamsChannelType.guidList(integration.getPlatformConfig().get(TeamsChannelType.KEY_HITL_APPROVERS)).values());
        if (!TeamsChannelType.isGuid(objectId) || !approvers.contains(objectId)) {
            return refused("not an approver", NOT_AN_APPROVER, integrationName, activity);
        }
        // 4. The card and the current pause.
        String key = recordKey(integration);
        ChatHitlNotices.CardCheck check = ChatHitlNotices.checkCard(text(data, TeamsHitlCards.DATA_CARD),
                () -> approvalRecords.findBySubject(key, subject), () -> pauseOf(subject));
        if (!check.accepted()) {
            if (check.cardIsStale()) {
                return cardResponse(TeamsHitlCards.resolvedCard("✔️ This approval was already resolved.", null));
            }
            return refused(check.verdict().name().toLowerCase(Locale.ROOT), refusalText(check.verdict()), integrationName, activity);
        }

        HitlDecision decision = new HitlDecision();
        decision.setVerdict(verdict);
        decision.setPauseId(check.pauseId());
        decision.setPlanHash(text(data, TeamsHitlCards.DATA_PLAN));
        decision.setDecidedBy(TeamsUserIdentity.eddiUserId(appId, tenantId, objectId));
        String reason = capped(text(data, TeamsHitlCards.INPUT_REASON));
        if (reason != null) {
            decision.setNote(reason);
        }
        String answer = verdict == HitlVerdict.APPROVED ? capped(text(data, TeamsHitlCards.INPUT_ANSWER)) : null;
        try {
            if (answer != null) {
                decision.setEditedAnswer(answer);
                conversationService.validateHitlDecision(subject, decision);
            }
            conversationService.resumeConversation(subject, decision,
                    droppedHandler(integration, activity, key, subject, text(data, TeamsHitlCards.DATA_CARD), decision.getPauseId()));
        } catch (IConversationService.PlanMismatchException e) {
            // Nothing ran and the pause still waits. No new card follows: the
            // current request is decided in the Manager.
            metrics.activity(TeamsMetrics.DECISION_REFUSED);
            LOGGER.warnf("[TEAMS] HITL decision for %s refused: the card's plan is not the pending one", sanitize(subject));
            return cardResponse(TeamsHitlCards.resolvedCard(PLAN_CHANGED, PLAN_CHANGED_DETAIL));
        } catch (IConversationService.PauseMismatchException e) {
            // The pause changed after the check above: this card's pause is over.
            return cardResponse(TeamsHitlCards.resolvedCard("✔️ This approval was already resolved.", null));
        } catch (IllegalStateException | IResourceStore.ResourceNotFoundException e) {
            // Usually the pause was decided elsewhere. If the conversation still
            // waits (its agent is not deployed, for one), the card stays usable.
            if (pauseOf(subject).paused()) {
                LOGGER.warnf("[TEAMS] Could not resume conversation %s, which still waits: %s", sanitize(subject), e.getMessage());
                return messageResponse(RETRY);
            }
            return cardResponse(TeamsHitlCards.resolvedCard("✔️ This approval was already resolved.", null));
        } catch (IllegalArgumentException e) {
            metrics.activity(TeamsMetrics.DECISION_REFUSED);
            return messageResponse("Not applied: " + e.getMessage());
        } catch (Exception e) {
            LOGGER.warnf("[TEAMS] Could not resume conversation %s: %s", sanitize(subject), e.getMessage());
            return messageResponse(RETRY);
        }
        metrics.activity(TeamsMetrics.DECISION_ACCEPTED);
        String who = activity.fromName() != null ? TeamsMarkdown.escape(activity.fromName()) : "an approver";
        String headline = verdict == HitlVerdict.APPROVED
                ? "✅ Approved by " + who + (answer != null ? " (edited answer)" : "")
                : "⛔ Rejected by " + who;
        return cardResponse(TeamsHitlCards.resolvedCard(headline, reason != null ? "Reason: " + TeamsMarkdown.escape(reason) : null));
    }

    /**
     * What happens when the engine accepted a decision and then dropped its resume
     * (in a cluster the resume cannot always raise its fence): the pause is put
     * back, and only this handler hears of it, when the card already says "Approved
     * by". The approval conversation is told, and the card's record is dropped so
     * the user's next message in the thread posts a new card. A resume that ran is
     * answered by {@link TeamsHitlResumeObserver}.
     */
    private IConversationService.ConversationResponseHandler droppedHandler(ChannelIntegrationConfiguration integration,
                                                                            TeamsActivityHandler.Activity activity, String key, String subject,
                                                                            String cardId, String pauseId) {
        return new IConversationService.ConversationResponseHandler() {
            @Override
            public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                // delivered by the resume observer
            }

            @Override
            public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                // Not on the engine's thread: it calls this while it settles the resume.
                try {
                    executor.submit(OrgPropagation.wrap(() -> reportDropped(integration, activity, key, subject, cardId, pauseId)));
                } catch (RuntimeException e) {
                    LOGGER.warnf("[TEAMS] Could not schedule the notice of a dropped decision for %s: %s", sanitize(subject), e.getMessage());
                }
            }
        };
    }

    void reportDropped(ChannelIntegrationConfiguration integration, TeamsActivityHandler.Activity activity, String key, String subject,
                       String cardId, String pauseId) {
        if (pauseIsOver(subject, pauseId)) {
            // Decided elsewhere or ended: that outcome is posted by the observer.
            return;
        }
        metrics.activity(TeamsMetrics.DECISION_REFUSED);
        LOGGER.warnf("[TEAMS] The resume of %s decided in Teams was dropped before it ran; the request still waits", sanitize(subject));
        try {
            approvalRecords.deleteCard(key, subject, pauseId, cardId);
        } catch (RuntimeException e) {
            // a stale record only suppresses the next card for this pause
            LOGGER.warnf("[TEAMS] Could not drop the record of the approval card for %s: %s", sanitize(subject), e.getMessage());
        }
        try {
            connector.sendText(integration, activity.serviceUrl(), activity.conversationId(), null, DROPPED.formatted(TeamsMarkdown.escape(subject)));
        } catch (TeamsDeliveryException e) {
            LOGGER.warnf("[TEAMS] Could not say that a decision for %s was not applied: %s", sanitize(subject), e.getMessage());
        }
    }

    /**
     * Whether the pause a dropped decision was made for is over. {@code
     * IN_PROGRESS} does not say so: a resume that lost its cluster lease is
     * reported before its pause is put back.
     */
    private boolean pauseIsOver(String conversationId, String pauseId) {
        try {
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            if (snapshot == null) {
                return true;
            }
            if (snapshot.getConversationState() == ConversationState.IN_PROGRESS) {
                return false;
            }
            return snapshot.getConversationState() != ConversationState.AWAITING_HUMAN
                    || !Objects.equals(pauseId, HitlDecision.pauseIdOf(snapshot.getHitlPausedAt()));
        } catch (IResourceStore.ResourceNotFoundException e) {
            return true;
        } catch (Exception e) {
            LOGGER.warnf("[TEAMS] Could not read conversation %s after its resume was dropped: %s", sanitize(conversationId), e.getMessage());
            return false;
        }
    }

    /** What the clicking approver is told when the card check refuses. */
    static String refusalText(ChatHitlNotices.CardVerdict verdict) {
        return switch (verdict) {
            case RECORDS_UNREADABLE, PAUSE_UNREADABLE -> RETRY;
            // The record expired (retention) or was never kept: the card itself is
            // genuine as far as anyone can tell, so it is not called foreign.
            case NO_CARD_POSTED, UNKNOWN_CARD -> CARD_NOT_ON_RECORD;
            default -> NOT_THIS_BOT;
        };
    }

    private Map<String, Object> refused(String why, String shown, String integrationName, TeamsActivityHandler.Activity activity) {
        metrics.activity(TeamsMetrics.DECISION_REFUSED);
        LOGGER.warnf("TEAMS_HITL_DECISION_REFUSED | integration=%s | conversation=%s | reason=%s", sanitize(String.valueOf(integrationName)),
                sanitize(String.valueOf(activity.conversationId())), why);
        return messageResponse(shown != null ? shown : NOT_THIS_BOT);
    }

    private ChatHitlNotices.PauseState pauseOf(String conversationId) {
        try {
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            if (snapshot == null || snapshot.getConversationState() != ConversationState.AWAITING_HUMAN) {
                return ChatHitlNotices.PauseState.NOT_PAUSED;
            }
            return ChatHitlNotices.PauseState.pausedSince(snapshot.getHitlPausedAt());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return ChatHitlNotices.PauseState.NOT_PAUSED;
        } catch (Exception e) {
            LOGGER.warnf("[TEAMS] Could not read conversation %s for a decision: %s", sanitize(conversationId), e.getMessage());
            return ChatHitlNotices.PauseState.UNREADABLE;
        }
    }

    private static String capped(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= TeamsHitlCards.INPUT_MAX ? trimmed : trimmed.substring(0, TeamsHitlCards.INPUT_MAX);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }
}
