/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.review.HitlDecisionValidator;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionCandidate;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.discord.DiscordApiClient.InteractionRef;
import ai.labs.eddi.integrations.discord.DiscordHitlCards.Action;
import ai.labs.eddi.integrations.discord.DiscordInteractionHandler.Interaction;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Human-in-the-loop approvals in Discord (D2): the approval card posted into
 * the conversation's thread when a turn pauses, and the decision an approver
 * makes on it with a button or the review modal.
 * <p>
 * Posting and accepting follow {@link ChatHitlNotices}, the contract Slack and
 * Teams use: the card is recorded for its pause before it is posted (in the
 * shared approval-record store, under {@code discord|<integration name>}),
 * carries a fresh card id, and gets buttons only when
 * {@code hitlApproverUserIds} names approvers and the record was written.
 * <p>
 * A click ({@code MESSAGE_COMPONENT}) or a modal submit is checked, failing
 * closed at each step, after the endpoint verified its signature:
 * <ol>
 * <li>it comes from a guild install in an allowed guild, in the channel (or a
 * thread of the channel) of an integration that declares the endpoint's
 * application and holds the key that verified the request;</li>
 * <li>the clicking user ({@code member.user.id}) is in
 * {@code hitlApproverUserIds} — no list, no decisions;</li>
 * <li>{@link ChatHitlNotices#checkCard}: the card id is one this integration
 * recorded for the conversation, which is paused now, by the pause the card was
 * posted for.</li>
 * </ol>
 * The decision carries the pause id, the plan hash the card showed (read from
 * the signed message, see {@link DiscordHitlCards}), the decider
 * {@code discord:<userId>}, the reason and, from the modal, an edited answer
 * (validated before anything is acknowledged). The card is updated in place
 * (type 7) and the conversation is resumed in the background; the outcome is
 * posted into the thread by {@link DiscordHitlResumeObserver}, and a resume
 * that is refused gets a follow-up on the interaction.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordHitlSupport {

    private static final Logger LOGGER = Logger.getLogger(DiscordHitlSupport.class);

    /**
     * The record-store key prefix; {@code |} is refused in every integration name.
     */
    public static final String RECORD_PREFIX = "discord|";

    static final String NOT_AN_APPROVER = "You are not an approver for this card.";
    static final String NOT_THIS_CARD = "This card does not belong to this channel's integration.";
    static final String ALREADY_RESOLVED = "✔️ This approval was already resolved.";
    static final String RETRY = "The approval could not be checked right now. Please try again.";
    /**
     * Interactions mode receives no ordinary messages, so a new card comes from the
     * slash command (its name is the {@code %s}): the conversation's owner running
     * it in the thread reaches the pause and posts one.
     */
    static final String PLAN_CHANGED = "⚠️ The pending action changed since this card was posted. The conversation's owner can run "
            + "`/%s` in this thread for a card for the current request, or decide in the Manager.";
    static final String DECIDED_ELSEWHERE = "✔️ This approval was already decided — the outcome is posted in the thread.";
    static final String NOT_APPLIED = "⚠️ The decision could not be applied, or only in part. The conversation's owner can run `/%s` in this thread "
            + "for a new card, or decide in the Manager.";
    static final String BEING_DECIDED = "Another decision on this card is being applied.";
    static final String NO_DECISION = "Choose approve or reject.";

    static final int BOOKMARK_READ_ATTEMPTS = 5;
    static final long BOOKMARK_READ_DELAY_MS = 100;

    private final ChannelTargetRouter router;
    private final IConversationService conversationService;
    private final DiscordApiClient api;
    private final ISlackApprovalRecordStore approvalRecords;
    private final DiscordMetrics metrics;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    /**
     * Pauses whose decision is being applied on this node, (integration,
     * conversation, pause) to the token of the worker applying it: a second click
     * (another approver, or a double click) is refused instead of overwriting the
     * card with an outcome that did not happen. A worker removes the entry only
     * while it still holds its own token, so one that released its claim early (a
     * refused resume, before its correction repeat) cannot later remove the claim
     * of a decision taken from a newer card. Across nodes the resume's own pause
     * check decides, and the losing card is corrected afterwards. Package-private
     * for tests.
     */
    Map<String, String> deciding = new ConcurrentHashMap<>();

    /**
     * When a refused resume's correction is written again. The card's verdict is
     * this click's interaction response, which Discord may apply after a correction
     * written while that response is still on its way; it applies it within its
     * three-second window, so a second write after that is the one that stays.
     * Package-private for tests.
     */
    Duration correctionRepeat = Duration.ofSeconds(4);
    long bookmarkReadDelayMs = BOOKMARK_READ_DELAY_MS;

    /**
     * Whether an integration's approver list may decide for an agent.
     * Field-injected so the constructor keeps its shape; null in hand-built tests,
     * where every list may.
     */
    @Inject
    ChannelApproverAuthority approverAuthority;

    @Inject
    public DiscordHitlSupport(ChannelTargetRouter router, IConversationService conversationService, DiscordApiClient api,
            ISlackApprovalRecordStore approvalRecords, DiscordMetrics metrics) {
        this.router = router;
        this.conversationService = conversationService;
        this.api = api;
        this.approvalRecords = approvalRecords;
        this.metrics = metrics != null ? metrics : DiscordMetrics.none();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }

    static String recordKey(ChannelIntegrationConfiguration integration) {
        return RECORD_PREFIX + integration.getName();
    }

    // ─── Posting ──────────────────────────────────────────────────────────

    /**
     * The pause bookmark of a conversation, read again briefly when the pause is
     * not stored yet (the say callback can fire before the bookmark is).
     */
    public ConversationMemorySnapshot loadBookmark(String conversationId) {
        ConversationMemorySnapshot last = null;
        for (int attempt = 0; attempt < BOOKMARK_READ_ATTEMPTS; attempt++) {
            try {
                last = conversationService.getConversationMemorySnapshot(conversationId);
                if (last != null && last.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    return last;
                }
            } catch (Exception e) {
                LOGGER.debugf("[DISCORD] Could not load the HITL bookmark of %s (attempt %d): %s", sanitize(conversationId), attempt + 1,
                        e.getMessage());
            }
            if (attempt + 1 < BOOKMARK_READ_ATTEMPTS && bookmarkReadDelayMs > 0) {
                try {
                    Thread.sleep(bookmarkReadDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return last;
    }

    /**
     * Posts the approval card of a paused conversation into {@code target} (its
     * thread, or its channel when there is none). Nothing when this pause already
     * has a card.
     *
     * @return whether a card was posted
     */
    public boolean notifyApprovers(ChannelIntegrationConfiguration integration, String target, String conversationId, String agentId,
                                   ConversationMemorySnapshot bookmark) {
        if (integration == null || integration.getPlatformConfig() == null || !DiscordChannelType.isSnowflake(target)) {
            return false;
        }
        boolean approvers = !approvers(integration).isEmpty();
        String key = recordKey(integration);
        String[] recordFailure = new String[1];
        // The list is the integration author's word; it decides only for an agent they
        // may speak for.
        boolean entitled = !approvers || approverAuthority == null
                || approverAuthority.mayDecideForAgent(integration, agentId, bookmark != null ? bookmark.getAgentVersion() : null);
        ChatHitlNotices.CardPlan plan = ChatHitlNotices.planApprovalCard(target, approvers, entitled, true, bookmark, (cardId, pauseEpoch) -> {
            try {
                return approvalRecords.tryRecord(key, conversationId, pauseEpoch, cardId, target);
            } catch (RuntimeException e) {
                recordFailure[0] = e.getMessage();
                throw e;
            }
        });
        if (!plan.post()) {
            return false;
        }
        if (plan.noActionsReason() == ChatHitlNotices.NoActionsReason.RECORD_FAILED) {
            LOGGER.errorf("[DISCORD] Could not record the approval card for %s — posting it without buttons: %s", sanitize(conversationId),
                    recordFailure[0]);
        }
        Map<String, Object> card = DiscordHitlCards.approvalCard(plan, conversationId, agentId,
                bookmark != null ? HitlPlanHash.presentable(bookmark.getHitlPlanHash()) : null,
                bookmark != null ? bookmark.getHitlPendingToolCalls() : null, DiscordChannelType.commandName(integration.getPlatformConfig()));
        try {
            DiscordResponse response = api.createMessage(integration, target, card);
            if (!response.ok()) {
                forget(plan, key, conversationId);
                LOGGER.warnf("[DISCORD] Discord refused the approval card for %s (HTTP %d)", sanitize(conversationId), response.status());
                return false;
            }
            metrics.hitl("card_posted");
            return true;
        } catch (DiscordDeliveryException e) {
            forget(plan, key, conversationId);
            LOGGER.warnf("[DISCORD] Could not post the approval card for %s: %s", sanitize(conversationId), e.getMessage());
            return false;
        }
    }

    private void forget(ChatHitlNotices.CardPlan plan, String key, String conversationId) {
        if (!plan.recorded()) {
            return;
        }
        try {
            // Bound to this card: a replacement posted for the same pause while this
            // request was outstanding owns the record by now, and must keep it.
            approvalRecords.deleteCard(key, conversationId, plan.pauseEpoch(), plan.cardId());
        } catch (RuntimeException e) {
            LOGGER.warnf("[DISCORD] Could not delete the record of an undelivered approval card for %s: %s", sanitize(conversationId),
                    e.getMessage());
        }
    }

    // ─── Deciding ─────────────────────────────────────────────────────────

    /** Whether a component or modal interaction is an approval action. */
    public static boolean isApprovalAction(JsonNode node) {
        return DiscordHitlCards.parse(node.path("data").path("custom_id").asText(null)) != null;
    }

    /**
     * Handles a verified approval click or modal submit; returns the callback body
     * Discord expects within three seconds.
     */
    public Map<String, Object> handle(String verifiedApplicationId, String verifyingKey, JsonNode node) {
        Interaction interaction = DiscordInteractionHandler.parse(node);
        Action action = DiscordHitlCards.parse(node.path("data").path("custom_id").asText(null));
        int type = node.path("type").asInt(-1);
        boolean submit = type == DiscordInteractionHandler.TYPE_MODAL_SUBMIT;
        if (action == null || (submit != (action.verb() == DiscordHitlCards.SUBMIT))
                || action.verb() == 'p') {
            return refused("malformed action", NOT_THIS_CARD, null, interaction);
        }
        // 1. The channel's integration, for this application and key, from an
        // allowed guild through the guild install.
        ChannelIntegrationConfiguration integration = DiscordInteractionHandler.servingIntegration(router, verifiedApplicationId, verifyingKey,
                interaction);
        if (integration == null) {
            return refused("no integration serves the channel", NOT_THIS_CARD, null, interaction);
        }
        // 2. The approver.
        if (!DiscordChannelType.isSnowflake(interaction.userId()) || !approvers(integration).contains(interaction.userId())) {
            return refused("not an approver", NOT_AN_APPROVER, integration, interaction);
        }
        // 3. The card and the current pause.
        String key = recordKey(integration);
        String subject = action.conversationId();
        ChatHitlNotices.CardCheck check = ChatHitlNotices.checkCard(action.cardId(), () -> approvalRecords.findBySubject(key, subject),
                () -> pauseOf(subject));
        if (!check.accepted()) {
            if (check.cardIsStale()) {
                return DiscordHitlCards.resolvedCard(ALREADY_RESOLVED);
            }
            boolean transientFailure = check.verdict() == ChatHitlNotices.CardVerdict.RECORDS_UNREADABLE
                    || check.verdict() == ChatHitlNotices.CardVerdict.PAUSE_UNREADABLE;
            return refused(check.verdict().name().toLowerCase(Locale.ROOT), transientFailure ? RETRY : NOT_THIS_CARD, integration,
                    interaction);
        }
        // 4. Asked again, not remembered from when the card was posted: the
        // integration's owner may have lost the agent since.
        if (!approversMayDecide(integration, subject)) {
            return refused("the integration's owner may not edit the agent", ChannelApproverAuthority.NOT_ENTITLED_REFUSAL, integration, interaction);
        }
        if (action.verb() == DiscordHitlCards.REVIEW) {
            metrics.hitl("modal_opened");
            return DiscordHitlCards.reviewModal(subject, action.cardId(), answerEditable(subject));
        }

        HitlVerdict verdict;
        String reason = null;
        String editedAnswer = null;
        if (submit) {
            DiscordHitlCards.Submission submission = DiscordHitlCards.submission(node);
            if (submission.approve() == null) {
                return ephemeral(NO_DECISION);
            }
            verdict = submission.approve() ? HitlVerdict.APPROVED : HitlVerdict.REJECTED;
            reason = submission.reason();
            editedAnswer = submission.approve() ? submission.editedAnswer() : null;
        } else {
            verdict = action.verb() == DiscordHitlCards.APPROVE ? HitlVerdict.APPROVED : HitlVerdict.REJECTED;
        }
        HitlDecision decision = new HitlDecision();
        decision.setVerdict(verdict);
        decision.setPauseId(check.pauseId());
        decision.setPlanHash(DiscordHitlCards.planHashOf(node));
        decision.setDecidedBy(DiscordUserIdentity.eddiUserId(interaction.userId()));
        if (reason != null) {
            decision.setNote(reason);
        }
        if (editedAnswer != null) {
            decision.setEditedAnswer(editedAnswer);
            try {
                conversationService.validateHitlDecision(subject, decision);
            } catch (IllegalArgumentException e) {
                metrics.hitl("decision_refused");
                return ephemeral("Not applied: " + DiscordMarkdown.oneLine(e.getMessage(), 300));
            } catch (Exception e) {
                LOGGER.warnf("[DISCORD] Could not validate the edited answer for %s: %s", sanitize(subject), e.getMessage());
                return ephemeral(RETRY);
            }
        }
        String claim = key + "|" + subject + "|" + decision.getPauseId();
        String token = UUID.randomUUID().toString();
        if (deciding.putIfAbsent(claim, token) != null) {
            return refused("decision in flight", BEING_DECIDED, integration, interaction);
        }
        Runnable release = () -> deciding.remove(claim, token);
        InteractionRef ref = refOf(verifiedApplicationId, interaction);
        String cardId = action.cardId();
        try {
            executor.submit(OrgPropagation.wrap(() -> {
                try {
                    resume(integration, ref, key, subject, cardId, decision, release);
                } finally {
                    release.run();
                }
            }));
        } catch (RuntimeException e) {
            release.run();
            LOGGER.warnf("[DISCORD] Could not schedule the decision for %s: %s", sanitize(subject), e.getMessage());
            return ephemeral(RETRY);
        }
        metrics.hitl("decision_accepted");
        String who = "<@" + interaction.userId() + ">";
        String headline = verdict == HitlVerdict.APPROVED
                ? "✅ Approved by " + who + (editedAnswer != null ? " (edited answer)" : "") + "."
                : "⛔ Rejected by " + who + ".";
        if (reason != null) {
            headline += "\n> " + DiscordMarkdown.oneLine(reason, 500);
        }
        return DiscordHitlCards.resolvedCard(headline);
    }

    /**
     * Resumes the conversation. The card already says who decided; when the resume
     * is refused the card is corrected in place (it is the interaction's original
     * message) to what actually happened:
     * <ul>
     * <li>the plan changed — the pause stays, this card's record is deleted so the
     * next command posts a card for the current plan;</li>
     * <li>the pause was decided elsewhere (another approver, another channel) — the
     * outcome is posted into the thread by {@link DiscordHitlResumeObserver};</li>
     * <li>anything else while the conversation is still paused (the agent is not
     * deployed, a store failure, a refused decision) — the record is deleted too,
     * so the decision can be made again from a new card.</li>
     * </ul>
     * {@code release} ends this decision's claim before the correction is repeated,
     * so a card posted for the same pause meanwhile can be decided at once. When
     * Discord refuses the last correction (the card keeps the optimistic verdict),
     * the correction is sent as a private follow-up instead.
     */
    void resume(ChannelIntegrationConfiguration integration, InteractionRef ref, String key, String subject, String cardId,
                HitlDecision decision, Runnable release) {
        String correction;
        try {
            conversationService.resumeConversation(subject, decision, skippedHandler(integration, ref, key, subject, cardId, decision, release));
            return;
        } catch (IConversationService.PlanMismatchException e) {
            metrics.hitl("plan_changed");
            correction = PLAN_CHANGED.formatted(DiscordChannelType.commandName(integration.getPlatformConfig()));
            forget(key, subject, decision.getPauseId(), cardId);
        } catch (IConversationService.PauseMismatchException | IResourceStore.ResourceNotFoundException e) {
            correction = DECIDED_ELSEWHERE;
        } catch (Exception e) {
            // A plain IllegalStateException is both "no longer paused" and "agent not
            // deployed": the pause tells them apart.
            ChatHitlNotices.PauseState pause = pauseOf(subject);
            if (pause.readable() && !pause.paused()) {
                correction = DECIDED_ELSEWHERE;
            } else {
                LOGGER.warnf("[DISCORD] Could not resume conversation %s: %s", sanitize(subject), e.getMessage());
                metrics.hitl("decision_failed");
                correction = NOT_APPLIED.formatted(DiscordChannelType.commandName(integration.getPlatformConfig()));
                forget(key, subject, decision.getPauseId(), cardId);
            }
        }
        deliverCorrection(integration, ref, subject, correction, release);
    }

    /**
     * What the engine does with a resume it accepted and then dropped (the cluster
     * fence could not be raised: the pause is restored and only this handler hears
     * of it, the call does not throw). A completed resume is announced by
     * {@link DiscordHitlResumeObserver}, so {@code onComplete} does nothing here.
     * The correction runs on this class's executor, not on the coordinator thread
     * that calls the handler.
     */
    private IConversationService.ConversationResponseHandler skippedHandler(ChannelIntegrationConfiguration integration, InteractionRef ref,
                                                                            String key, String subject, String cardId, HitlDecision decision,
                                                                            Runnable release) {
        return new IConversationService.ConversationResponseHandler() {
            @Override
            public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                // delivered by the resume observer
            }

            @Override
            public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                try {
                    executor.submit(OrgPropagation.wrap(() -> {
                        ChatHitlNotices.PauseState pause = pauseOf(subject);
                        if (pause.readable() && !pause.paused()) {
                            // decided elsewhere: the observer posts that outcome
                            return;
                        }
                        metrics.hitl("decision_failed");
                        forget(key, subject, decision.getPauseId(), cardId);
                        deliverCorrection(integration, ref, subject,
                                NOT_APPLIED.formatted(DiscordChannelType.commandName(integration.getPlatformConfig())),
                                release);
                    }));
                } catch (RuntimeException e) {
                    LOGGER.warnf("[DISCORD] Could not schedule the card correction for %s: %s", sanitize(subject), e.getMessage());
                }
            }
        };
    }

    private void deliverCorrection(ChannelIntegrationConfiguration integration, InteractionRef ref, String subject, String correction,
                                   Runnable release) {
        if (ref == null) {
            return;
        }
        boolean corrected = correct(integration, ref, correction);
        if (!correctionRepeat.isZero()) {
            release.run();
            try {
                Thread.sleep(correctionRepeat.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            corrected = correct(integration, ref, correction);
        }
        if (!corrected) {
            // The card still shows the click's verdict: say what happened privately.
            metrics.hitl("correction_failed");
            try {
                DiscordResponse notice = api.followup(integration, ref, correction, true);
                if (notice == null || !notice.ok()) {
                    LOGGER.warnf("[DISCORD] Could not correct the approval card for %s, nor send the correction (HTTP %s)",
                            sanitize(subject), notice == null ? "?" : String.valueOf(notice.status()));
                }
            } catch (DiscordDeliveryException e) {
                LOGGER.warnf("[DISCORD] Could not correct the approval card for %s, nor send the correction: %s", sanitize(subject),
                        e.getMessage());
            }
        }
    }

    /** Whether Discord took the card's correction. */
    private boolean correct(ChannelIntegrationConfiguration integration, InteractionRef ref, String correction) {
        try {
            DiscordResponse response = api.editOriginal(integration, ref, correction);
            if (response != null && response.ok()) {
                return true;
            }
            LOGGER.debugf("[DISCORD] Discord refused the approval card's correction (HTTP %s)",
                    response == null ? "?" : String.valueOf(response.status()));
            return false;
        } catch (DiscordDeliveryException e) {
            LOGGER.debugf("[DISCORD] Could not correct the approval card: %s", e.getMessage());
            return false;
        }
    }

    /**
     * Deletes this card's record, so the next command can post a new card for the
     * pause. The delete is conditional on the card: when the pause's record is
     * another card's already (one posted after this card was refused elsewhere,
     * whose buttons must keep working), nothing is removed. One atomic operation in
     * the store, so a replacement posted at any moment is safe.
     */
    private void forget(String key, String subject, String pauseEpoch, String cardId) {
        try {
            // The pause id is the pause epoch the card was recorded under.
            if (pauseEpoch == null || !approvalRecords.deleteCard(key, subject, pauseEpoch, cardId)) {
                LOGGER.debugf("[DISCORD] The approval record of %s belongs to another card now (or is gone); kept", sanitize(subject));
            }
        } catch (RuntimeException e) {
            // a stale record only suppresses the next card for this pause
            LOGGER.debugf("[DISCORD] Could not delete the approval record of %s: %s", sanitize(subject), e.getMessage());
        }
    }

    private boolean approversMayDecide(ChannelIntegrationConfiguration integration, String conversationId) {
        if (approverAuthority == null) {
            return true;
        }
        try {
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            return snapshot != null && approverAuthority.mayDecideForAgent(integration, snapshot.getAgentId(), snapshot.getAgentVersion());
        } catch (Exception e) {
            LOGGER.warnf("[DISCORD] Could not read conversation %s to check who may decide it: %s", sanitize(conversationId), e.getMessage());
            return false;
        }
    }

    private boolean answerEditable(String conversationId) {
        try {
            ConversationMemorySnapshot bookmark = conversationService.getConversationMemorySnapshot(conversationId);
            if (bookmark == null || "TOOL_CALL".equals(bookmark.getHitlPauseType())) {
                return false;
            }
            HitlRevisionCandidate candidate = HitlDecisionValidator.candidateOf(bookmark);
            return candidate != null && candidate.isEditable();
        } catch (Exception e) {
            return false;
        }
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
            LOGGER.warnf("[DISCORD] Could not read conversation %s for a decision: %s", sanitize(conversationId), e.getMessage());
            return ChatHitlNotices.PauseState.UNREADABLE;
        }
    }

    static Set<String> approvers(ChannelIntegrationConfiguration integration) {
        return Set.copyOf(DiscordChannelType.snowflakeList(integration.getPlatformConfig().get(DiscordChannelType.KEY_HITL_APPROVERS)));
    }

    private static InteractionRef refOf(String applicationId, Interaction interaction) {
        try {
            return new InteractionRef(applicationId, interaction.id(), interaction.token());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private Map<String, Object> refused(String why, String shown, ChannelIntegrationConfiguration integration, Interaction interaction) {
        metrics.hitl("decision_refused");
        LOGGER.warnf("DISCORD_HITL_DECISION_REFUSED | integration=%s | channel=%s | reason=%s",
                sanitize(integration == null ? "?" : integration.getName()), sanitize(String.valueOf(interaction.channelId())), why);
        return ephemeral(shown);
    }

    static Map<String, Object> ephemeral(String text) {
        Map<String, Object> data = DiscordApiClient.messageBody(text, DiscordApiClient.FLAG_EPHEMERAL);
        return Map.of("type", 4, "data", data);
    }
}
