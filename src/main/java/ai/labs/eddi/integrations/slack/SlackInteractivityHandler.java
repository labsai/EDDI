/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.agents.AgentConfigurationCache;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.IGroupConversationStore.GroupConversationGoneException;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.internal.GroupApprovalRequest;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRefusedException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore.SlackApprovalRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Processes Slack interactivity payloads for HITL (human-in-the-loop) approval
 * buttons. Invoked (async) by
 * {@link ai.labs.eddi.integrations.slack.rest.RestSlackWebhook} after the
 * raw-body signature has been verified.
 * <p>
 * Handles {@code block_actions} with action ids {@code hitl_approve} /
 * {@code hitl_reject}, plus {@code hitl_edit} / {@code hitl_reject_reason}
 * (which open a modal) and the modals' {@code view_submission} (see
 * {@link SlackHitlEditModal}). The button value carries the owning integration
 * name, the subject and the id of the card it was posted on:
 * {@code <integrationName>|<conversationId>|<cardId>} for a single conversation
 * resume, or {@code <integrationName>|group:<gcId>|<cardId>} for a group
 * discussion resume. Legacy bare values (no integration name) are treated as
 * unbindable and rejected, and so are values without a card id.
 * <p>
 * The owning integration — resolved by NAME from the button value, not by a
 * channel lookup — governs both signature verification (see
 * {@link #resolveSigningSecretForDecision}) and authorization. This binds every
 * decision to a specific integration even when several share one approval
 * channel, closing the cross-integration IDOR and the shared-channel
 * nondeterminism.
 * <p>
 * Authorization is <b>fail-closed</b>: the acting Slack user must appear in the
 * owning integration's {@code hitlApproverUserIds}. {@code decidedBy} is always
 * derived server-side ({@code slack:<userId>}) — never trusted from the
 * payload.
 * <p>
 * <b>Subject binding.</b> The signature and the approver list prove the
 * decision came from the owning integration, not that the SUBJECT belongs to
 * it: the value is just a string in a payload. So a decision is accepted only
 * if that integration posted an approval card for the subject — recorded in
 * {@link ISlackApprovalRecordStore} when the card was posted — AND the card was
 * posted for the pause the subject is in right now. A subject this integration
 * never notified is refused and logged; a card from an earlier pause of the
 * same subject is treated as already resolved. This holds for group decisions
 * too.
 * <p>
 * <b>Card binding.</b> Subject and pause alone would let an OLD card of the
 * same subject resolve a NEW pause — an approver clicking a stale "delete file
 * A" card would approve a later "delete everything" they never saw. So the
 * decision must also carry the card id recorded for the current pause; a stale
 * card's id belongs to an earlier pause's record, and a button with no card id
 * is refused.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class SlackInteractivityHandler {

    private static final Logger LOGGER = Logger.getLogger(SlackInteractivityHandler.class);
    private static final String CHANNEL_TYPE_SLACK = "slack";

    private final ChannelTargetRouter channelTargetRouter;
    private final IConversationService conversationService;
    private final IGroupConversationService groupConversationService;
    private final SlackWebApiClient slackApi;
    private final ObjectMapper objectMapper;
    private final ISlackApprovalRecordStore approvalRecords;
    private final ExecutorService executorService;

    /**
     * The pinned agent config, for the reason-code vocabulary of the modals;
     * nullable in unit tests (the built-in vocabulary applies then).
     */
    @Inject
    AgentConfigurationCache agentConfigurationCache;

    /**
     * Whether an integration's approver list may decide for an agent or group.
     * Field-injected like the cache above; null in hand-built tests, where every
     * list may.
     */
    @Inject
    ChannelApproverAuthority approverAuthority;

    @Inject
    public SlackInteractivityHandler(ChannelTargetRouter channelTargetRouter,
            IConversationService conversationService,
            IGroupConversationService groupConversationService,
            SlackWebApiClient slackApi,
            ObjectMapper objectMapper,
            ISlackApprovalRecordStore approvalRecords) {
        this.approvalRecords = approvalRecords;
        this.channelTargetRouter = channelTargetRouter;
        this.conversationService = conversationService;
        this.groupConversationService = groupConversationService;
        this.slackApi = slackApi;
        this.objectMapper = objectMapper;
        this.executorService = Executors.newVirtualThreadPerTaskExecutor();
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
     * Handle a verified interactivity payload asynchronously (Slack's 3-second rule
     * — the webhook responds 200 immediately). {@code payloadJson} is the decoded
     * value of the {@code payload} form parameter.
     */
    public void handlePayloadAsync(String payloadJson) {
        executorService.submit(OrgPropagation.wrap((Runnable) () -> {
            try {
                handlePayload(payloadJson);
            } catch (Exception e) {
                LOGGER.errorf(e, "Error handling Slack interactivity payload: %s", e.getMessage());
            }
        }));
    }

    /**
     * Resolve the signing secret of the integration that OWNS the decision in this
     * payload — the one carried by the button value ({@code <name>|<subject>}). The
     * interactivity endpoint verifies the raw body against ONLY this secret so a
     * decision can never be authenticated with a different integration's secret.
     * <p>
     * Returns {@code null} (→ reject) when the payload is not an actionable HITL
     * decision, or when it cannot be bound to a new-style integration (legacy bare
     * value, or an unknown integration name). Never throws — a malformed payload
     * resolves to {@code null}.
     */
    public String resolveSigningSecretForDecision(String payloadJson) {
        try {
            var parsed = parseAction(payloadJson);
            if (parsed == null) {
                return null;
            }
            var integration = resolveOwningIntegration(parsed);
            if (integration.isEmpty() || integration.get().getPlatformConfig() == null) {
                return null;
            }
            String secret = integration.get().getPlatformConfig().get("signingSecret");
            return (secret != null && !secret.isBlank()) ? secret : null;
        } catch (Exception e) {
            LOGGER.debugf("Could not resolve owning integration secret for Slack decision: %s", e.getMessage());
            return null;
        }
    }

    void handlePayload(String payloadJson) throws Exception {
        ParsedAction parsed = parseAction(payloadJson);
        if (parsed == null) {
            return;
        }
        Authorized authorized = authorize(parsed, true);
        if (authorized == null) {
            return;
        }
        String pauseId = authorized.pauseId();
        String auth = authorized.auth();
        if (parsed.interaction() != Interaction.BUTTON) {
            // Edit / reject-with-reason modals: regular conversations only.
            if (!parsed.value().isGroup()) {
                handleModalInteraction(parsed, authorized);
            }
            return;
        }
        String planHash = parsed.value().planHash();
        if (parsed.value().isGroup()) {
            resolveGroup(parsed.value().groupConversationId(), parsed.verdict(), parsed.slackUserId(), authorized.decidedBy(), pauseId, planHash,
                    auth, parsed.approvalChannelId(), parsed.messageTs(), authorized.card());
        } else {
            resolveConversation(parsed.value().subject(), parsed.verdict(), parsed.slackUserId(), authorized.decidedBy(), pauseId, planHash,
                    auth, parsed.approvalChannelId(), parsed.messageTs(), authorized.card());
        }
    }

    /**
     * An interaction that passed every check: who may act, on which card and pause.
     */
    private record Authorized(ChannelIntegrationConfiguration integration, String auth, String pauseId, SlackApprovalRecord card,
            String decidedBy) {
    }

    /**
     * The checks every interaction passes, in this order: owning integration,
     * approver (fail-closed, foreign workspace refused), card record, current
     * pause. Returns null when the interaction must not be acted on; with
     * {@code react}, refusals are also reflected (authz notice, resolved card).
     */
    private Authorized authorize(ParsedAction parsed, boolean react) throws Exception {

        // Resolve the OWNING integration (by name from the button value) — it
        // governs the approver list and bot token. This is the same integration
        // whose secret verified the request signature at the endpoint, so authz
        // and authentication are bound to one integration (no cross-integration
        // IDOR, no shared-channel nondeterminism).
        Optional<ChannelIntegrationConfiguration> integrationOpt = resolveOwningIntegration(parsed);
        if (integrationOpt.isEmpty()) {
            LOGGER.warnf("No integration owns Slack HITL decision (channel %s) — ignoring",
                    sanitize(parsed.approvalChannelId()));
            return null;
        }
        ChannelIntegrationConfiguration integration = integrationOpt.get();
        var platformConfig = integration.getPlatformConfig();
        String botToken = platformConfig != null ? platformConfig.get("botToken") : null;
        String approverIds = platformConfig != null
                ? platformConfig.get(SlackHitlSupport.CFG_HITL_APPROVER_USER_IDS)
                : null;

        // AUTHZ (fail-closed): the acting user must be an approver. A bare Slack user
        // id is unique within one workspace only, so when the integration declares
        // its workspace (platformConfig.teamId) a clicking user of another workspace
        // — possible in a shared Slack Connect approval channel — is refused even if
        // their id is on the list.
        String declaredTeam = platformConfig != null ? platformConfig.get("teamId") : null;
        boolean foreignTeamUser = declaredTeam != null && !declaredTeam.isBlank() && parsed.slackUserTeamId() != null
                && !declaredTeam.trim().equals(parsed.slackUserTeamId());
        if (foreignTeamUser || !SlackHitlSupport.isAuthorizedApprover(parsed.slackUserId(), approverIds)) {
            LOGGER.warnf("Unauthorized Slack HITL decision attempt by user %s on channel %s",
                    sanitize(parsed.slackUserId()), sanitize(parsed.approvalChannelId()));
            if (react) {
                postAuthzDenied(botToken, parsed.approvalChannelId(), parsed.slackUserId());
            }
            return null;
        }

        String auth = botToken != null && !botToken.isBlank() ? "Bearer " + botToken : null;

        // SUBJECT + CARD BINDING: the decision must come from a card THIS integration
        // posted for the subject, and that card must be for the pause the subject is
        // in now. A button without a card id predates card binding and cannot be tied
        // to one card, so it is refused.
        // The checks themselves are ChatHitlNotices.checkCard, shared with the other
        // chat adapters. Reading the pause and resuming are two steps, so the decision
        // names the pause the card was matched against (HitlDecision.pauseId) and the
        // engine re-checks it under the resume CAS: a resume and re-pause landing in
        // between is refused there (handled as "already resolved").
        String subject = parsed.value().subject();
        String[] recordsFailure = new String[1];
        List<SlackApprovalRecord> recorded = new ArrayList<>();
        ChatHitlNotices.CardCheck check = ChatHitlNotices.checkCard(parsed.value().cardId(), () -> {
            try {
                List<SlackApprovalRecord> found = approvalRecords.findBySubject(integration.getName(), subject);
                if (found != null) {
                    recorded.addAll(found);
                }
                return found;
            } catch (RuntimeException e) {
                recordsFailure[0] = e.getMessage();
                throw e;
            }
        }, () -> currentPause(parsed.value()));
        if (!check.accepted()) {
            String refusal = switch (check.verdict()) {
                case NOT_BOUND -> "button is not bound to an approval card";
                case NO_CARD_POSTED -> "no approval card was posted for this subject by this integration";
                case UNKNOWN_CARD -> "button does not belong to an approval card this integration posted for this subject";
                case EARLIER_PAUSE -> "card was posted for an earlier pause";
                default -> null;
            };
            if (check.verdict() == ChatHitlNotices.CardVerdict.RECORDS_UNREADABLE) {
                // Fail closed, and leave the card intact so the approver can retry.
                LOGGER.warnf("Could not read Slack HITL approval records for %s — decision refused: %s", sanitize(subject),
                        recordsFailure[0]);
            } else if (refusal != null) {
                LOGGER.warnf("SLACK_HITL_DECISION_REFUSED | integration=%s | subject=%s | user=%s | reason=%s",
                        sanitize(integration.getName()), sanitize(subject), sanitize(parsed.slackUserId()), refusal);
            }
            // An unreadable pause leaves the card so it can be retried; a resolved or
            // superseded pause shows it as resolved.
            if (react && check.cardIsStale()) {
                finalizeAlreadyResolved(auth, parsed.approvalChannelId(), parsed.messageTs());
            }
            return null;
        }
        String pauseId = check.pauseId();
        // A modal is bound to the pause it was opened for: a submission for an earlier
        // pause must not decide the current one.
        if (parsed.metadata() != null && parsed.metadata().pauseId() != null && !parsed.metadata().pauseId().equals(pauseId)) {
            if (react) {
                finalizeAlreadyResolved(auth, parsed.approvalChannelId(), parsed.messageTs());
            }
            return null;
        }
        // Asked again, not remembered from when the card was posted: the integration's
        // owner may have lost the agent since. The card stays as it is, for a share
        // that comes back.
        if (!approversMayDecide(integration, parsed.value())) {
            LOGGER.warnf("SLACK_HITL_DECISION_REFUSED | integration=%s | subject=%s | user=%s | reason=the integration's owner may not edit "
                    + "the agent or group, which does not name the integration either", sanitize(integration.getName()), sanitize(subject),
                    sanitize(parsed.slackUserId()));
            if (react) {
                postInCardThread(auth, parsed.approvalChannelId(), parsed.messageTs(), "⚠️ " + ChannelApproverAuthority.NOT_ENTITLED_REFUSAL);
            }
            return null;
        }
        // checkCard accepted, so one recorded card matches the presented id.
        SlackApprovalRecord card = recorded.stream().filter(r -> r.matchesCard(parsed.value().cardId())).findFirst().orElse(null);
        // A dry run (react is false) records nobody and must answer Slack at once.
        return new Authorized(integration, auth, pauseId, card, react ? deciderId(parsed, botToken) : "slack:" + parsed.slackUserId());
    }

    /**
     * Who the audit trail names: the clicker's EDDI id,
     * {@code slack:<team>:<user>}, when they belong to the workspace Slack names
     * for the integration's bot token. The payload's word alone is the signer's, so
     * without that answer, or for a guest of another workspace, it is the user id
     * without a workspace.
     */
    private String deciderId(ParsedAction parsed, String botToken) {
        String claimed = parsed.slackUserTeamId();
        if (workspaceVerifier != null && claimed != null && SlackUserIdentity.isValidSlackUserId(parsed.slackUserId())
                && claimed.equals(workspaceVerifier.workspaceOf(botToken).team())) {
            return SlackUserIdentity.eddiUserId(claimed, parsed.slackUserId());
        }
        return "slack:" + parsed.slackUserId();
    }

    /** Field-injected for the same reason; null in hand-built tests. */
    @Inject
    SlackWorkspaceVerifier workspaceVerifier;

    private boolean approversMayDecide(ChannelIntegrationConfiguration integration, SlackHitlSupport.ActionValue value) {
        if (approverAuthority == null) {
            return true;
        }
        try {
            if (value.isGroup()) {
                GroupConversation gc = groupConversationService.readGroupConversation(value.groupConversationId());
                return gc != null && approverAuthority.mayDecideForGroup(integration, gc.getGroupId());
            }
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(value.subject());
            return snapshot != null && approverAuthority.mayDecideForAgent(integration, snapshot.getAgentId(), snapshot.getAgentVersion());
        } catch (Exception e) {
            LOGGER.warnf("Could not read %s to check who may decide it in Slack: %s", sanitize(value.subject()), e.getMessage());
            return false;
        }
    }

    // === 6.7 — edit and reject-with-reason modals (SlackHitlEditModal) ===

    private void handleModalInteraction(ParsedAction parsed, Authorized authorized) throws Exception {
        String conversationId = parsed.value().subject();
        if (parsed.interaction() == Interaction.SUBMIT) {
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            HitlDecision decision;
            try {
                decision = SlackHitlEditModal.decisionOf(parsed.callbackId(), parsed.state(), parsed.metadata(), snapshot,
                        parsed.slackUserId());
            } catch (SlackHitlEditModal.SubmissionException e) {
                LOGGER.infof("Slack HITL modal submission for %s not applied: %s", sanitize(conversationId), e.getMessage());
                return;
            }
            decision.setDecidedBy(authorized.decidedBy());
            decision.setPauseId(authorized.pauseId());
            decision.setPlanHash(parsed.value().planHash());
            resolveConversationDecision(conversationId, decision, parsed.slackUserId(), authorized.auth(), parsed.approvalChannelId(),
                    parsed.messageTs(), authorized.card());
            return;
        }
        if (authorized.auth() == null || parsed.triggerId() == null) {
            return;
        }
        var metadata = new SlackHitlEditModal.Metadata(authorized.integration().getName(), conversationId, parsed.value().cardId(),
                authorized.pauseId(), parsed.approvalChannelId(), parsed.messageTs(), null, parsed.value().planHash());
        ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
        Map<String, String> vocabulary = reasonCodesOf(snapshot);
        Map<String, Object> view = parsed.interaction() == Interaction.OPEN_EDIT
                ? SlackHitlEditModal.editView(metadata, snapshot, vocabulary, authorized.integration().getPlatformConfig())
                : SlackHitlEditModal.rejectView(metadata, vocabulary);
        if (view == null) {
            LOGGER.infof("Slack HITL modal for %s not available — the request must be decided in the Manager", sanitize(conversationId));
            return;
        }
        try {
            slackApi.openView(authorized.auth(), parsed.triggerId(), view);
        } catch (SlackDeliveryException e) {
            LOGGER.warnf("Could not open the Slack HITL modal for %s: %s", sanitize(conversationId), e.getMessage());
        }
    }

    /**
     * Synchronous check of a modal submission, for Slack's {@code view_submission}
     * protocol: the same authorization as every interaction, then the decision the
     * resume would take, dry-run through {@code validateHitlDecision}. Nothing is
     * consumed.
     *
     * @return {@code null} when the payload is not a submission or the submission
     *         is valid; otherwise block id → message for {@code response_action:
     *         errors}
     */
    public Map<String, String> validateSubmission(String payloadJson) {
        try {
            ParsedAction parsed = parseAction(payloadJson);
            if (parsed == null || parsed.interaction() != Interaction.SUBMIT) {
                return null;
            }
            String block = SlackHitlEditModal.CALLBACK_EDIT.equals(parsed.callbackId())
                    ? SlackHitlEditModal.BLOCK_EDIT
                    : SlackHitlEditModal.BLOCK_REASON;
            if (parsed.value().isGroup()) {
                return Map.of(block, "Group approvals are decided with the card's buttons or in the Manager");
            }
            Authorized authorized = authorize(parsed, false);
            if (authorized == null) {
                return Map.of(block, "This request can no longer be decided here — it was resolved, or you are not an approver");
            }
            String conversationId = parsed.value().subject();
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            HitlDecision decision;
            try {
                decision = SlackHitlEditModal.decisionOf(parsed.callbackId(), parsed.state(), parsed.metadata(), snapshot,
                        parsed.slackUserId());
            } catch (SlackHitlEditModal.SubmissionException e) {
                return Map.of(e.blockId(), e.getMessage());
            }
            decision.setPauseId(authorized.pauseId());
            decision.setPlanHash(parsed.value().planHash());
            try {
                conversationService.validateHitlDecision(conversationId, decision);
            } catch (IllegalArgumentException e) {
                var errors = new LinkedHashMap<String, String>();
                errors.put(SlackHitlEditModal.CALLBACK_EDIT.equals(parsed.callbackId())
                        ? SlackHitlEditModal.blockFor(e.getMessage())
                        : SlackHitlEditModal.BLOCK_REASON, e.getMessage());
                return errors;
            } catch (IllegalStateException e) {
                return Map.of(block, "This request was already decided");
            }
            return null;
        } catch (Exception e) {
            LOGGER.warnf("Could not validate a Slack HITL modal submission: %s", e.getMessage());
            return Map.of(SlackHitlEditModal.BLOCK_REASON, "The decision could not be checked — try again");
        }
    }

    /**
     * The agent's reason-code vocabulary, or null (built-in) when it cannot be
     * read.
     */
    private Map<String, String> reasonCodesOf(ConversationMemorySnapshot snapshot) {
        if (agentConfigurationCache == null || snapshot == null || snapshot.getAgentId() == null || snapshot.getAgentVersion() == null) {
            return null;
        }
        try {
            AgentConfiguration config = agentConfigurationCache.read(snapshot.getAgentId(), snapshot.getAgentVersion());
            return config != null && config.getHitlConfig() != null && config.getHitlConfig().getReview() != null
                    ? config.getHitlConfig().getReview().getReasonCodes()
                    : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Parse a block_actions payload into its actionable HITL fields, or
     * {@code null} if it is not an actionable HITL decision (wrong type, unknown
     * action id, empty/blank value).
     */
    private ParsedAction parseAction(String payloadJson) throws Exception {
        JsonNode payload = objectMapper.readTree(payloadJson);
        String type = payload.path("type").asText("");
        if ("view_submission".equals(type)) {
            return parseSubmission(payload);
        }
        if (!"block_actions".equals(type)) {
            LOGGER.debugf("Ignoring Slack interactivity payload of type %s", sanitize(type));
            return null;
        }

        JsonNode actions = payload.path("actions");
        if (!actions.isArray() || actions.isEmpty()) {
            return null;
        }
        JsonNode action = actions.get(0);
        String actionId = action.path("action_id").asText("");
        String rawValue = action.path("value").asText("");
        String slackUserId = payload.path("user").path("id").asText("");
        String slackUserTeamId = payload.path("user").path("team_id").asText("");
        String approvalChannelId = payload.path("channel").path("id").asText("");
        String messageTs = payload.path("message").path("ts").asText(null);

        HitlVerdict verdict = verdictFor(actionId);
        Interaction interaction = SlackHitlEditModal.ACTION_EDIT.equals(actionId)
                ? Interaction.OPEN_EDIT
                : SlackHitlEditModal.ACTION_REJECT_REASON.equals(actionId) ? Interaction.OPEN_REJECT : Interaction.BUTTON;
        if (verdict == null && interaction == Interaction.BUTTON) {
            LOGGER.debugf("Ignoring unknown Slack action_id %s", sanitize(actionId));
            return null;
        }
        SlackHitlSupport.ActionValue value = SlackHitlSupport.parseActionValue(rawValue);
        if (value == null || value.subject() == null || value.subject().isBlank()) {
            LOGGER.warn("Slack HITL action missing value — ignoring");
            return null;
        }
        String triggerId = payload.path("trigger_id").asText(null);
        return new ParsedAction(verdict, value, slackUserId, slackUserTeamId.isBlank() ? null : slackUserTeamId,
                approvalChannelId, messageTs, interaction, triggerId, null, null, null);
    }

    /**
     * A modal's {@code view_submission}: bound to its card, pause and integration
     * by the {@code private_metadata} the modal was opened with.
     */
    private ParsedAction parseSubmission(JsonNode payload) {
        JsonNode view = payload.path("view");
        String callbackId = view.path("callback_id").asText("");
        if (!SlackHitlEditModal.CALLBACK_EDIT.equals(callbackId) && !SlackHitlEditModal.CALLBACK_REJECT.equals(callbackId)) {
            return null;
        }
        var metadata = SlackHitlEditModal.Metadata.decode(view.path("private_metadata").asText(null));
        if (metadata == null || metadata.subject() == null || metadata.integration() == null) {
            return null;
        }
        String slackUserTeamId = payload.path("user").path("team_id").asText("");
        HitlVerdict verdict = SlackHitlEditModal.CALLBACK_EDIT.equals(callbackId) ? HitlVerdict.APPROVED : HitlVerdict.REJECTED;
        return new ParsedAction(verdict,
                new SlackHitlSupport.ActionValue(metadata.integration(), metadata.subject(), metadata.cardId(), metadata.planHash()),
                payload.path("user").path("id").asText(""), slackUserTeamId.isBlank() ? null : slackUserTeamId, metadata.channel(),
                metadata.ts(), Interaction.SUBMIT, null, callbackId, view.path("state").path("values"), metadata);
    }

    /**
     * Resolve the owning integration for a parsed decision STRICTLY by the
     * integration NAME carried in the button value (deterministic, IDOR-safe). A
     * legacy/bare value with no name is UNBINDABLE and resolves to empty — it must
     * NOT fall back to a by-approval-channel lookup: in a shared approval channel
     * that would non-deterministically bind the decision to whichever integration
     * happens to own the channel, reintroducing the cross-integration ambiguity the
     * integration-bound value exists to close. Empty here → the endpoint's
     * signature-secret resolution fails → 403 (a bare value is rejected, not
     * routed).
     */
    private Optional<ChannelIntegrationConfiguration> resolveOwningIntegration(ParsedAction parsed) {
        String integrationName = parsed.value().integrationName();
        if (integrationName == null || integrationName.isBlank()) {
            return Optional.empty();
        }
        return channelTargetRouter.getIntegrationByName(CHANNEL_TYPE_SLACK, integrationName);
    }

    private void resolveConversation(String conversationId, HitlVerdict verdict, String slackUserId, String decidedBy, String pauseId,
                                     String planHash, String auth, String approvalChannelId, String messageTs, SlackApprovalRecord card) {
        resolveConversationDecision(conversationId, buildDecision(verdict, slackUserId, decidedBy, pauseId, planHash), slackUserId, auth,
                approvalChannelId, messageTs, card);
    }

    private void resolveConversationDecision(String conversationId, HitlDecision decision, String slackUserId, String auth,
                                             String approvalChannelId, String messageTs, SlackApprovalRecord card) {
        var accepted = new AcceptedDecision(conversationId, decision, slackUserId, auth, approvalChannelId, messageTs, card);
        try {
            conversationService.resumeConversation(conversationId, decision, accepted);
            accepted.showOnCard();
        } catch (IConversationService.PlanMismatchException e) {
            // The plan this card was posted for is not the pending one. Nothing ran and
            // the pause is untouched. The card's buttons can never succeed again (they
            // carry the old plan), so the card says so instead of staying clickable.
            LOGGER.warnf("Slack HITL decision for %s refused: the card's plan is not the pending one", sanitize(conversationId));
            finalizePlanChanged(auth, approvalChannelId, messageTs);
        } catch (IConversationService.PauseMismatchException e) {
            // The pause changed after the check above: this card's pause is over.
            LOGGER.debugf("HITL conversation %s already resolved: %s",
                    sanitize(conversationId), e.getMessage());
            finalizeAlreadyResolved(auth, approvalChannelId, messageTs);
        } catch (MandatoryApprovalRefusedException e) {
            // A call of this pause needs a mandatory approval (the conversation user's
            // consent) that a Slack click cannot give: Slack does not authenticate the
            // clicker as an EDDI user. Nothing ran; the pause and the card stay as they
            // are, for a decision in the Manager.
            LOGGER.infof("Slack HITL decision for %s refused: %s", sanitize(conversationId), e.getMessage());
        } catch (IllegalArgumentException e) {
            // A modal decision the engine refused before consuming the pause (checked
            // synchronously at submission; this is the rare race after it).
            LOGGER.infof("Slack HITL decision for %s refused: %s", sanitize(conversationId), e.getMessage());
        } catch (IResourceStore.ResourceNotFoundException e) {
            // Conversation gone — nothing to resume; treat as resolved (idempotent).
            LOGGER.debugf("HITL conversation %s not found on resume: %s",
                    sanitize(conversationId), e.getMessage());
            finalizeAlreadyResolved(auth, approvalChannelId, messageTs);
        } catch (Exception e) {
            // A plain IllegalStateException is both "not paused any more" and "agent not
            // deployed", where the engine put the pause back: the pause tells them apart.
            reportFailedResume("conversation " + conversationId, conversationPause(conversationId), decision.getPauseId(), e, slackUserId,
                    auth, approvalChannelId, messageTs);
        }
    }

    /**
     * What a click says when its resume failed. A pause that is over was decided
     * elsewhere or timed out: the card shows that, without error spam (a
     * double-click ends here). One that still waits, or cannot be read, was not
     * decided by this click: the card keeps its buttons and its record, so the same
     * click can be made again, and the approver is told in the card's thread.
     */
    private void reportFailedResume(String subject, ChatHitlNotices.PauseState pause, String pauseId, Exception failure, String slackUserId,
                                    String auth, String channelId, String messageTs) {
        if (pause.readable() && !isPausedOn(pause, pauseId)) {
            LOGGER.debugf("HITL %s already resolved: %s", sanitize(subject), failure.getMessage());
            finalizeAlreadyResolved(auth, channelId, messageTs);
            return;
        }
        LOGGER.warnf("Slack HITL decision for %s was not applied; %s: %s", sanitize(subject),
                pause.readable() ? "the request still waits" : "whether the request still waits could not be read", failure.getMessage());
        postInCardThread(auth, channelId, messageTs, NOT_APPLIED_TEXT.formatted(slackUserId));
    }

    private static boolean isPausedOn(ChatHitlNotices.PauseState pause, String pauseId) {
        return pause.paused() && Objects.equals(pauseId, HitlDecision.pauseIdOf(pause.pausedAt()));
    }

    /**
     * A decision the engine accepted. It accepts one before the resume runs, and
     * can still drop it: in a cluster the resume cannot always raise its fence, and
     * a queued one can be discarded. The pause is then put back, and only
     * {@link #onSkipped} hears of it; the call has long returned, and the card says
     * "Approved by". The card is then corrected, whichever of the two is written
     * first. A resume that did run is answered by {@link SlackHitlResumeObserver},
     * so {@link #onComplete} does nothing.
     */
    private final class AcceptedDecision implements IConversationService.ConversationResponseHandler {

        private final String conversationId;
        private final HitlDecision decision;
        private final String slackUserId;
        private final String auth;
        private final String channelId;
        private final String messageTs;
        private final SlackApprovalRecord card;
        /** Guarded by this: a correction must not be overwritten by the decision. */
        private boolean dropped;
        /** Guarded by this: the card shows the decision, so it has no buttons. */
        private boolean decisionShown;

        AcceptedDecision(String conversationId, HitlDecision decision, String slackUserId, String auth, String channelId, String messageTs,
                SlackApprovalRecord card) {
            this.conversationId = conversationId;
            this.decision = decision;
            this.slackUserId = slackUserId;
            this.auth = auth;
            this.channelId = channelId;
            this.messageTs = messageTs;
            this.card = card;
        }

        synchronized void showOnCard() {
            if (!dropped) {
                decisionShown = finalizeMessage(auth, channelId, messageTs, decision.getVerdict(), slackUserId, resolutionDetail(decision), card);
            }
        }

        @Override
        public void onComplete(SimpleConversationMemorySnapshot snapshot) {
            // delivered by the resume observer
        }

        @Override
        public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
            // Not on the engine's thread: it calls this while it settles the resume.
            try {
                executorService.submit(OrgPropagation.wrap((Runnable) this::correctCard));
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not schedule the correction of the Slack approval card for %s: %s", sanitize(conversationId),
                        e.getMessage());
            }
        }

        private synchronized void correctCard() {
            dropped = true;
            boolean over = pauseIsOver(conversationId, decision.getPauseId());
            LOGGER.warnf("The resume of %s decided in Slack was dropped before it ran; the request %s", sanitize(conversationId),
                    over ? "is over" : "still waits");
            String text = over ? ALREADY_RESOLVED_TEXT : DROPPED_TEXT.formatted(slackUserId);
            boolean replaced = replaceCard(auth, channelId, messageTs, text);
            boolean buttonsGone = replaced || decisionShown;
            if (!over && buttonsGone && card != null) {
                // Without its record, the next message in the paused thread posts a new
                // card. A card that keeps its buttons keeps its record: it is what lets
                // them decide, and what lets the sweep retire them later.
                forgetCardOnly(card);
            }
            if (!replaced) {
                // The card may still say "Approved by": say it next to the card instead.
                boolean stillUsable = !over && !buttonsGone && card != null;
                postInCardThread(auth, channelId, messageTs, stillUsable ? NOT_APPLIED_TEXT.formatted(slackUserId) : text);
            }
        }
    }

    /**
     * Whether the pause a dropped decision was made for is over: the conversation
     * was cancelled, ended, deleted or has paused again. {@code IN_PROGRESS} does
     * not say so: a resume that lost its cluster lease is reported before its pause
     * is put back.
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
            LOGGER.warnf("Could not read conversation %s after its resume was dropped: %s", sanitize(conversationId), e.getMessage());
            return false;
        }
    }

    private void resolveGroup(String groupConversationId, HitlVerdict verdict, String slackUserId, String decidedBy, String pauseId,
                              String planHash, String auth, String approvalChannelId, String messageTs, SlackApprovalRecord card) {
        var request = new GroupApprovalRequest();
        request.setDecision(buildDecision(verdict, slackUserId, decidedBy, pauseId, planHash));
        try {
            groupConversationService.resumeDiscussion(groupConversationId, request, null);
            finalizeMessage(auth, approvalChannelId, messageTs, verdict, slackUserId, null, card);
        } catch (IGroupConversationService.GroupPlanMismatchException e) {
            // As for a conversation: not resolved, nothing changed, the card says why.
            LOGGER.warnf("Slack HITL decision for group %s refused: the card's plan is not the pending one",
                    sanitize(groupConversationId));
            finalizePlanChanged(auth, approvalChannelId, messageTs);
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            // Not resolved either, and no decision ever can: the card says why.
            LOGGER.warnf("Slack HITL decision for group %s refused: it lost its email approval gate", sanitize(groupConversationId));
            finalizeRefused(auth, approvalChannelId, messageTs, "⚠️ " + IGroupConversationService.GroupEmailGateLostException.MESSAGE);
        } catch (IGroupConversationService.GroupPauseMismatchException
                | IResourceStore.ResourceNotFoundException
                | GroupConversationGoneException e) {
            // The pause this card was posted for is over, or the discussion is gone.
            LOGGER.debugf("HITL group %s already resolved/gone: %s",
                    sanitize(groupConversationId), e.getMessage());
            finalizeAlreadyResolved(auth, approvalChannelId, messageTs);
        } catch (Exception e) {
            // resumeDiscussion signals a non-paused group with a (checked)
            // GroupDiscussionException and a concurrent race with
            // ResourceModifiedException, but also refuses a discussion that still waits
            // (stored by a newer version, a failed submit): the pause tells them apart.
            reportFailedResume("group " + groupConversationId, groupPause(groupConversationId), pauseId, e, slackUserId, auth,
                    approvalChannelId, messageTs);
        }
    }

    /**
     * Read the subject's current pause identity: a conversation's
     * {@code hitlPausedAt} while it is {@code AWAITING_HUMAN}, or a group's
     * {@code pausedAt} while it is {@code AWAITING_APPROVAL}. A subject that is
     * gone reads as not paused (idempotent "already resolved").
     */
    private ChatHitlNotices.PauseState currentPause(SlackHitlSupport.ActionValue value) {
        return value.isGroup() ? groupPause(value.groupConversationId()) : conversationPause(value.subject());
    }

    private ChatHitlNotices.PauseState groupPause(String groupConversationId) {
        try {
            GroupConversation gc = groupConversationService.readGroupConversation(groupConversationId);
            if (gc == null || gc.getState() != GroupConversationState.AWAITING_APPROVAL) {
                return ChatHitlNotices.PauseState.NOT_PAUSED;
            }
            return ChatHitlNotices.PauseState.pausedSince(gc.getPausedAt());
        } catch (IResourceStore.ResourceNotFoundException | GroupConversationGoneException e) {
            return ChatHitlNotices.PauseState.NOT_PAUSED;
        } catch (Exception e) {
            LOGGER.warnf("Could not read group discussion %s for a Slack HITL decision: %s",
                    sanitize(groupConversationId), e.getMessage());
            return ChatHitlNotices.PauseState.UNREADABLE;
        }
    }

    private ChatHitlNotices.PauseState conversationPause(String conversationId) {
        try {
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            if (snapshot == null || snapshot.getConversationState() != ConversationState.AWAITING_HUMAN) {
                return ChatHitlNotices.PauseState.NOT_PAUSED;
            }
            return ChatHitlNotices.PauseState.pausedSince(snapshot.getHitlPausedAt());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return ChatHitlNotices.PauseState.NOT_PAUSED;
        } catch (Exception e) {
            LOGGER.warnf("Could not read conversation %s for a Slack HITL decision: %s",
                    sanitize(conversationId), e.getMessage());
            return ChatHitlNotices.PauseState.UNREADABLE;
        }
    }

    /**
     * A parsed, actionable HITL decision from a block_actions payload.
     */
    private record ParsedAction(HitlVerdict verdict, SlackHitlSupport.ActionValue value,
            String slackUserId, String slackUserTeamId, String approvalChannelId, String messageTs, Interaction interaction,
            String triggerId, String callbackId, JsonNode state, SlackHitlEditModal.Metadata metadata) {
    }

    /** What an interaction asks for. */
    private enum Interaction {
        /** Approve / Reject button. */
        BUTTON,
        /** "Edit & approve" button: open the edit modal. */
        OPEN_EDIT,
        /** "Reject with reason…" button: open the reject modal. */
        OPEN_REJECT,
        /** A modal was submitted. */
        SUBMIT
    }

    /**
     * Build a decision. {@code decidedBy} is ALWAYS derived from the verified Slack
     * user id ({@link #deciderId}) — never trusted from the payload. The decision
     * is bound to {@code pauseId}, the pause its card was matched against, and to
     * {@code planHash}, the plan the card was posted for (null on a card posted
     * before plan hashing).
     */
    private HitlDecision buildDecision(HitlVerdict verdict, String slackUserId, String decidedBy, String pauseId, String planHash) {
        var decision = new HitlDecision();
        decision.setVerdict(verdict);
        decision.setPauseId(pauseId);
        decision.setPlanHash(planHash);
        decision.setDecidedBy(decidedBy);
        decision.setNote("Decided via Slack by " + slackUserId);
        return decision;
    }

    private HitlVerdict verdictFor(String actionId) {
        if (SlackHitlSupport.ACTION_APPROVE.equals(actionId)) {
            return HitlVerdict.APPROVED;
        }
        if (SlackHitlSupport.ACTION_REJECT.equals(actionId)) {
            return HitlVerdict.REJECTED;
        }
        return null;
    }

    /**
     * " (edit submitted)" or " (TONE)" for the resolved card — never the edited
     * text, which is not echoed into the channel.
     */
    private static String resolutionDetail(HitlDecision decision) {
        boolean edited = decision.getEditedAnswer() != null
                || decision.getToolDecisions() != null && decision.getToolDecisions().values().stream()
                        .anyMatch(d -> d != null && d.getAmendedArguments() != null);
        if (decision.getVerdict() == HitlVerdict.APPROVED) {
            return edited ? " (edit submitted)" : null;
        }
        return decision.getReasonCode() != null ? " (" + decision.getReasonCode() + ")" : null;
    }

    /**
     * Writes the decision and the approver on the card, and then drops the card's
     * record: the card now says what happened, and a tracked record would let the
     * pause-card sweep ({@code SlackPauseNotifier}) overwrite that with its neutral
     * "no longer waiting" text. A card whose update failed keeps its record, so the
     * sweep still replaces its buttons.
     *
     * @return whether the card now shows the decision instead of its buttons
     */
    private boolean finalizeMessage(String auth, String channelId, String messageTs,
                                    HitlVerdict verdict, String slackUserId, String detail, SlackApprovalRecord card) {
        if (auth == null || messageTs == null) {
            return false; // cannot update without a token/message ts
        }
        String suffix = detail != null ? detail : "";
        String text = verdict == HitlVerdict.APPROVED
                ? "✅ Approved" + suffix + " by <@" + slackUserId + ">"
                : "⛔ Rejected" + suffix + " by <@" + slackUserId + ">";
        try {
            if (slackApi.updateMessage(auth, channelId, messageTs, text, SlackHitlSupport.buildResolvedBlocks(text))) {
                if (card != null) {
                    settleOlderGroupCards(auth, card);
                    forgetCard(card);
                }
                return true;
            }
        } catch (SlackDeliveryException e) {
            LOGGER.warnf("Failed to update HITL approval message %s: %s", sanitize(messageTs), e.getMessage());
        }
        return false;
    }

    /**
     * Before a decided group card's record goes: the sweep reads the records of
     * LATER pauses as proof that an older pause was approved
     * ({@code SlackPauseNotifier#movedOnSince}), and this record is about to be
     * deleted. A group can only have a later pause because the older one was
     * approved, so a card still tracked for an older pause is settled here with the
     * "decided" text instead of being left for a sweep that would no longer know.
     * An older card whose update fails keeps its record and is settled by the sweep
     * as before (only an unreadable transcript and a failed update together can
     * then mislabel it).
     */
    private void settleOlderGroupCards(String auth, SlackApprovalRecord card) {
        if (card.subject() == null || !card.subject().startsWith(SlackHitlSupport.GROUP_VALUE_PREFIX)) {
            return;
        }
        try {
            long epoch = Long.parseLong(card.pauseEpoch());
            for (SlackApprovalRecord older : approvalRecords.findBySubject(card.integrationName(), card.subject())) {
                if (older.messageTs() == null || older.approvalChannelId() == null || older.pauseEpoch() == null) {
                    continue;
                }
                long olderEpoch;
                try {
                    olderEpoch = Long.parseLong(older.pauseEpoch());
                } catch (NumberFormatException e) {
                    continue;
                }
                if (olderEpoch >= epoch) {
                    continue;
                }
                try {
                    slackApi.updateMessage(auth, older.approvalChannelId(), older.messageTs(), SlackPauseNotifier.GROUP_DECIDED_TEXT,
                            SlackHitlSupport.buildResolvedBlocks(SlackPauseNotifier.GROUP_DECIDED_TEXT));
                    forgetCard(older);
                } catch (SlackDeliveryException e) {
                    LOGGER.debugf("Could not settle the older Slack approval card for %s: %s", sanitize(card.subject()), e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Older Slack approval cards of %s not settled: %s", sanitize(card.subject()), e.getMessage());
        }
    }

    private void forgetCard(SlackApprovalRecord card) {
        try {
            approvalRecords.delete(card.integrationName(), card.subject(), card.pauseEpoch());
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not drop the record of the decided Slack approval card for %s: %s", sanitize(card.subject()),
                    e.getMessage());
        }
    }

    /**
     * Drops this card's record and no other: a card posted for the same pause
     * meanwhile keeps its own.
     */
    private void forgetCardOnly(SlackApprovalRecord card) {
        try {
            approvalRecords.deleteCard(card.integrationName(), card.subject(), card.pauseEpoch(), card.cardId());
        } catch (RuntimeException e) {
            // a stale record only suppresses the next card for this pause
            LOGGER.warnf("Could not drop the record of the Slack approval card for %s: %s", sanitize(card.subject()), e.getMessage());
        }
    }

    /** Text of a card whose pause is over. */
    private static final String ALREADY_RESOLVED_TEXT = "☑️ This request has already been resolved.";

    /**
     * Posted under a card whose click could not be applied. The card keeps its
     * buttons.
     */
    static final String NOT_APPLIED_TEXT = "⚠️ <@%s>, your decision was not applied: EDDI could not resume this request. "
            + "Unless it has been decided elsewhere, it is still waiting. Use the buttons again, or decide it in the Manager.";

    /**
     * Replaces "Approved by" on a card whose accepted decision was dropped before
     * it ran.
     */
    static final String DROPPED_TEXT = "⚠️ Not applied: EDDI could not carry out the decision of <@%s>, so the request may still be "
            + "waiting. Decide it in the Manager. If the conversation runs in a Slack thread, its user can also write there again to get "
            + "a new card.";

    private void finalizeAlreadyResolved(String auth, String channelId, String messageTs) {
        replaceCard(auth, channelId, messageTs, ALREADY_RESOLVED_TEXT);
    }

    /** @return whether the card now shows {@code text} instead of its buttons */
    private boolean replaceCard(String auth, String channelId, String messageTs, String text) {
        if (auth == null || messageTs == null) {
            return false;
        }
        try {
            return slackApi.updateMessage(auth, channelId, messageTs, text, SlackHitlSupport.buildResolvedBlocks(text));
        } catch (SlackDeliveryException e) {
            LOGGER.warnf("Failed to update resolved HITL message %s: %s", sanitize(messageTs), e.getMessage());
            return false;
        }
    }

    private void postInCardThread(String auth, String channelId, String messageTs, String text) {
        if (auth == null || channelId == null || channelId.isBlank()) {
            return;
        }
        try {
            slackApi.postMessage(auth, channelId, messageTs, text);
        } catch (SlackDeliveryException e) {
            LOGGER.warnf("Could not tell the approver that a decision was not applied: %s", e.getMessage());
        }
    }

    /** Text of a card whose plan is no longer the pending one. */
    static final String PLAN_CHANGED_TEXT = "⚠️ Not applied: the request this card was posted for has changed since. "
            + "Nothing was run and the request is still waiting — review the current request in the Manager.";

    /**
     * Replaces a card whose plan is no longer the pending one: its buttons carry
     * the old plan hash and could only be refused again. The pause itself is left
     * as it is, still awaiting a decision.
     */
    private void finalizePlanChanged(String auth, String channelId, String messageTs) {
        finalizeRefused(auth, channelId, messageTs, PLAN_CHANGED_TEXT);
    }

    private void finalizeRefused(String auth, String channelId, String messageTs, String text) {
        if (auth == null || messageTs == null) {
            return;
        }
        try {
            slackApi.updateMessage(auth, channelId, messageTs, text, SlackHitlSupport.buildResolvedBlocks(text));
        } catch (SlackDeliveryException e) {
            LOGGER.warnf("Failed to update refused HITL message %s: %s", sanitize(messageTs), e.getMessage());
        }
    }

    private void postAuthzDenied(String botToken, String channelId, String slackUserId) {
        if (botToken == null || botToken.isBlank() || channelId == null || channelId.isBlank()) {
            return;
        }
        try {
            slackApi.postMessage("Bearer " + botToken, channelId, null,
                    "⚠️ <@" + slackUserId + "> is not authorized to approve or reject this request.");
        } catch (SlackDeliveryException e) {
            LOGGER.debugf("Failed to post authz-denied notice: %s", e.getMessage());
        }
    }
}
