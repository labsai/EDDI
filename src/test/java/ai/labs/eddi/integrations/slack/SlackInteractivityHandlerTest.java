/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.internal.GroupApprovalRequest;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore.SlackApprovalRecord;
import ai.labs.eddi.integrations.slack.hitl.InMemorySlackApprovalRecordStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link SlackInteractivityHandler}: integration binding via the
 * button value (IDOR-safe), signing-secret resolution, authorization
 * (fail-closed), decidedBy derivation, idempotency (single + group
 * double-click), and group routing.
 */
class SlackInteractivityHandlerTest {

    private static final String INT_NAME = "acme-int";
    private static final Instant PAUSED_AT = Instant.parse("2026-09-01T10:00:00Z");
    private static final String GROUP_SUBJECT = SlackHitlSupport.GROUP_VALUE_PREFIX + "gc-7";
    /** The message ts every payload's card has. */
    private static final String CARD_TS = "1700000000.000100";

    private ChannelTargetRouter router;
    private IConversationService conversationService;
    private IGroupConversationService groupConversationService;
    private SlackWebApiClient slackApi;
    private InMemorySlackApprovalRecordStore approvalRecords;
    /** Card id of the latest card each {@code integration|subject} posted. */
    private final Map<String, String> cardIds = new HashMap<>();
    private SlackInteractivityHandler handler;

    @BeforeEach
    void setUp() {
        router = mock(ChannelTargetRouter.class);
        conversationService = mock(IConversationService.class);
        groupConversationService = mock(IGroupConversationService.class);
        slackApi = mock(SlackWebApiClient.class);
        approvalRecords = new InMemorySlackApprovalRecordStore();
        handler = new SlackInteractivityHandler(router, conversationService,
                groupConversationService, slackApi, new ObjectMapper(), approvalRecords);
        // Default fixture: both subjects are paused, and INT_NAME posted a card for
        // exactly that pause — the state a genuine button click arrives in.
        notified(INT_NAME, "conv-1", PAUSED_AT);
        notified(INT_NAME, GROUP_SUBJECT, PAUSED_AT);
        conversationPausedAt("conv-1", PAUSED_AT);
        groupPausedAt("gc-7", PAUSED_AT);
    }

    /** Record a card as the posting path does; returns the card's id. */
    private String notified(String integrationName, String subject, Instant pausedAt) {
        String cardId = ISlackApprovalRecordStore.newCardId();
        approvalRecords.tryRecord(integrationName, subject, ISlackApprovalRecordStore.pauseEpochOf(pausedAt), cardId,
                "C_APPROVAL");
        cardIds.put(integrationName + "|" + subject, cardId);
        return cardId;
    }

    private void conversationPausedAt(String conversationId, Instant pausedAt) {
        try {
            when(conversationService.getConversationMemorySnapshot(conversationId))
                    .thenReturn(conversationSnapshot(ConversationState.AWAITING_HUMAN, pausedAt));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Another approver's decision lands between this click's pause check and its
     * resume.
     */
    private void conversationResumedAfterTheCheck(String conversationId) throws Exception {
        when(conversationService.getConversationMemorySnapshot(conversationId))
                .thenReturn(conversationSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT),
                        conversationSnapshot(ConversationState.IN_PROGRESS, null));
    }

    private static ConversationMemorySnapshot conversationSnapshot(ConversationState state, Instant pausedAt) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(state);
        snapshot.setHitlPausedAt(pausedAt);
        return snapshot;
    }

    private void groupPausedAt(String groupConversationId, Instant pausedAt) {
        try {
            when(groupConversationService.readGroupConversation(groupConversationId))
                    .thenReturn(groupConversation(GroupConversationState.AWAITING_APPROVAL, pausedAt));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** As {@link #conversationResumedAfterTheCheck}, for a group. */
    private void groupResumedAfterTheCheck(String groupConversationId) throws Exception {
        when(groupConversationService.readGroupConversation(groupConversationId))
                .thenReturn(groupConversation(GroupConversationState.AWAITING_APPROVAL, PAUSED_AT),
                        groupConversation(GroupConversationState.IN_PROGRESS, null));
    }

    private static GroupConversation groupConversation(GroupConversationState state, Instant pausedAt) {
        var gc = new GroupConversation();
        gc.setState(state);
        gc.setPausedAt(pausedAt);
        return gc;
    }

    private ChannelIntegrationConfiguration integrationWith(String name, String approverIds, String signingSecret) {
        var cfg = new ChannelIntegrationConfiguration();
        cfg.setName(name);
        cfg.setChannelType("slack");
        var pc = new HashMap<String, String>();
        pc.put("channelId", "C_MAIN");
        pc.put("botToken", "xoxb-token");
        pc.put("signingSecret", signingSecret);
        pc.put(SlackHitlSupport.CFG_HITL_APPROVAL_CHANNEL, "C_APPROVAL");
        if (approverIds != null) {
            pc.put(SlackHitlSupport.CFG_HITL_APPROVER_USER_IDS, approverIds);
        }
        cfg.setPlatformConfig(pc);
        return cfg;
    }

    /**
     * Value of the latest card INT_NAME posted for {@code subject}:
     * {@code <name>|<subject>|<cardId>}. A subject INT_NAME never posted a card for
     * gets a card id no record holds.
     */
    private String value(String subject) {
        return value(subject, cardIds.getOrDefault(INT_NAME + "|" + subject, ISlackApprovalRecordStore.newCardId()));
    }

    private String value(String subject, String cardId) {
        return SlackHitlSupport.buildActionValue(INT_NAME, subject, cardId);
    }

    private String approvePayload(String slackUserId, String value) {
        return """
                {"type":"block_actions",
                 "user":{"id":"%s"},
                 "channel":{"id":"C_APPROVAL"},
                 "message":{"ts":"1700000000.000100"},
                 "actions":[{"action_id":"hitl_approve","value":"%s"}]}
                """.formatted(slackUserId, value);
    }

    private String rejectPayload(String slackUserId, String value) {
        return """
                {"type":"block_actions",
                 "user":{"id":"%s"},
                 "channel":{"id":"C_APPROVAL"},
                 "message":{"ts":"1700000000.000100"},
                 "actions":[{"action_id":"hitl_reject","value":"%s"}]}
                """.formatted(slackUserId, value);
    }

    private void bindIntegration(ChannelIntegrationConfiguration cfg) {
        when(router.getIntegrationByName("slack", INT_NAME)).thenReturn(Optional.of(cfg));
    }

    // ─── Signing-secret resolution (H1 binding) ───

    @Test
    void resolveSigningSecretForDecision_returnsOwningSecret() {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "owning-secret"));
        assertEquals("owning-secret",
                handler.resolveSigningSecretForDecision(approvePayload("U_APPROVER", value("conv-1"))));
    }

    @Test
    void resolveSigningSecretForDecision_legacyBareValue_isUnbindable() {
        // No integration name in the value → cannot bind → null (endpoint rejects).
        // With no by-approval-channel integration configured either, this is null.
        assertNull(handler.resolveSigningSecretForDecision(approvePayload("U_APPROVER", "conv-1")));
    }

    @Test
    void resolveSigningSecretForDecision_bareValue_neverFallsBackToApprovalChannel() {
        // Proves the removed fallback: even with a by-approval-channel integration
        // CONFIGURED (which the old code would have bound the decision to), a bare
        // value with no integration name resolves to null/unbindable and the
        // channel lookup is NEVER consulted — closing the cross-integration
        // ambiguity in a shared approval channel.
        var byChannel = integrationWith("channel-owner", "U_APPROVER", "channel-secret");
        when(router.getIntegrationByApprovalChannel(any(), any())).thenReturn(Optional.of(byChannel));

        assertNull(handler.resolveSigningSecretForDecision(approvePayload("U_APPROVER", "conv-1")),
                "a bare value must remain unbindable, not be routed by approval channel");

        verify(router, never()).getIntegrationByApprovalChannel(any(), any());
        verify(router, never()).getIntegrationByName(any(), any());
    }

    @Test
    void resolveSigningSecretForDecision_unknownIntegration_returnsNull() {
        when(router.getIntegrationByName("slack", INT_NAME)).thenReturn(Optional.empty());
        assertNull(handler.resolveSigningSecretForDecision(approvePayload("U_APPROVER", value("conv-1"))));
    }

    @Test
    void resolveSigningSecretForDecision_nonBlockActions_returnsNull() {
        assertNull(handler.resolveSigningSecretForDecision("{\"type\":\"view_submission\"}"));
    }

    // ─── Authorization ───

    @Test
    void unauthorizedUser_cannotDecide() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));

        handler.handlePayload(approvePayload("U_INTRUDER", value("conv-1")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(slackApi).postMessage(anyString(), eq("C_APPROVAL"), isNull(), contains("not authorized"));
    }

    @Test
    void authorizedUser_resumesWithSlackDecidedBy() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        ArgumentCaptor<HitlDecision> captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq("conv-1"), captor.capture(), notNull());
        HitlDecision decision = captor.getValue();
        assertEquals(HitlDecision.HitlVerdict.APPROVED, decision.getVerdict());
        assertEquals("slack:U_APPROVER", decision.getDecidedBy());
        assertTrue(decision.getNote().contains("U_APPROVER"));
        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), eq("1700000000.000100"),
                contains("Approved"), any());
    }

    /**
     * A decision through an integration that may not (any more) speak for the agent
     * is refused, and the pause and the card stay.
     */
    @Test
    void approversNotEntitled_cannotDecide() throws Exception {
        var cfg = integrationWith(INT_NAME, "U_APPROVER", "s");
        bindIntegration(cfg);
        var paused = conversationSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT);
        paused.setAgentId("agent-p");
        paused.setAgentVersion(3);
        when(conversationService.getConversationMemorySnapshot("conv-1")).thenReturn(paused);
        handler.approverAuthority = mock(ChannelApproverAuthority.class);

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(slackApi).postMessage(anyString(), eq("C_APPROVAL"), eq("1700000000.000100"),
                contains(ChannelApproverAuthority.NOT_ENTITLED_REFUSAL));
        verify(slackApi, never()).updateMessage(any(), any(), any(), any(), any());

        when(handler.approverAuthority.mayDecideForAgent(cfg, "agent-p", 3)).thenReturn(true);
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));
        verify(conversationService).resumeConversation(eq("conv-1"), any(), notNull());
    }

    @Test
    void approversNotEntitled_cannotDecideForAGroup() throws Exception {
        var cfg = integrationWith(INT_NAME, "U_APPROVER", "s");
        bindIntegration(cfg);
        var gc = groupConversation(GroupConversationState.AWAITING_APPROVAL, PAUSED_AT);
        gc.setGroupId("group-1");
        when(groupConversationService.readGroupConversation("gc-7")).thenReturn(gc);
        handler.approverAuthority = mock(ChannelApproverAuthority.class);

        handler.handlePayload(approvePayload("U_APPROVER", value(GROUP_SUBJECT)));
        verify(groupConversationService, never()).resumeDiscussion(any(), any(), any());

        when(handler.approverAuthority.mayDecideForGroup(cfg, "group-1")).thenReturn(true);
        handler.handlePayload(approvePayload("U_APPROVER", value(GROUP_SUBJECT)));
        verify(groupConversationService).resumeDiscussion(eq("gc-7"), any(), isNull());
    }

    /** The workspace is Slack's answer for the token, never the payload's word. */
    @ParameterizedTest(name = "clicker of {0}, token of {1}: {2}")
    @CsvSource(nullValues = "-", value = {"T024BE7LD, T024BE7LD, slack:T024BE7LD:U0APPROVER", "T0VICTIM0, T024BE7LD, slack:U0APPROVER",
            "T024BE7LD, -, slack:U0APPROVER"})
    void decidedByNamesTheConfirmedWorkspace(String claimed, String confirmed, String decidedBy) throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U0APPROVER", "s"));
        handler.workspaceVerifier = mock(SlackWorkspaceVerifier.class);
        when(handler.workspaceVerifier.workspaceOf("xoxb-token")).thenReturn(new SlackWorkspaceVerifier.Workspace(
                confirmed == null ? SlackWorkspaceVerifier.Outcome.REFUSED : SlackWorkspaceVerifier.Outcome.VERIFIED, confirmed));

        handler.handlePayload(approvePayload("U0APPROVER", value("conv-1")).replace("\"id\":\"U0APPROVER\"",
                "\"id\":\"U0APPROVER\",\"team_id\":\"" + claimed + "\""));

        ArgumentCaptor<HitlDecision> captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq("conv-1"), captor.capture(), notNull());
        assertEquals(decidedBy, captor.getValue().getDecidedBy());
    }

    @Test
    void rejectVerdict_isPassedThrough() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));

        handler.handlePayload(rejectPayload("U_APPROVER", value("conv-1")));

        ArgumentCaptor<HitlDecision> captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq("conv-1"), captor.capture(), notNull());
        assertEquals(HitlDecision.HitlVerdict.REJECTED, captor.getValue().getVerdict());
    }

    // ─── Approver identity is scoped to the integration's workspace ───

    private String approvePayloadFromTeam(String slackUserId, String slackTeamId, String value) {
        return """
                {"type":"block_actions",
                 "user":{"id":"%s","team_id":"%s"},
                 "channel":{"id":"C_APPROVAL"},
                 "message":{"ts":"1700000000.000100"},
                 "actions":[{"action_id":"hitl_approve","value":"%s"}]}
                """.formatted(slackUserId, slackTeamId, value);
    }

    private static void declareTeam(ChannelIntegrationConfiguration cfg, String teamId) {
        var platformConfig = cfg.getPlatformConfig(); // a copy
        platformConfig.put("teamId", teamId);
        cfg.setPlatformConfig(platformConfig);
    }

    @Test
    void approverOfAnotherWorkspace_isRefused_whenTheIntegrationDeclaresItsTeam() throws Exception {
        // A bare Slack user id is unique within one workspace only. In a shared
        // (Slack Connect) approval channel a user of another workspace may carry the
        // same id as a listed approver; with the integration's workspace declared,
        // only that workspace's user is the approver.
        var cfg = integrationWith(INT_NAME, "U_APPROVER", "s");
        declareTeam(cfg, "T1");
        bindIntegration(cfg);

        handler.handlePayload(approvePayloadFromTeam("U_APPROVER", "T_OTHER", value("conv-1")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(slackApi).postMessage(anyString(), eq("C_APPROVAL"), isNull(), contains("not authorized"));
    }

    @Test
    void approverOfTheDeclaredWorkspace_decides() throws Exception {
        var cfg = integrationWith(INT_NAME, "U_APPROVER", "s");
        declareTeam(cfg, "T1");
        bindIntegration(cfg);

        handler.handlePayload(approvePayloadFromTeam("U_APPROVER", "T1", value("conv-1")));

        verify(conversationService).resumeConversation(eq("conv-1"), any(), notNull());
    }

    // ─── The decision names the pause its card was checked against ───

    @Test
    void conversationDecision_carriesThePauseIdTheCardWasCheckedAgainst() throws Exception {
        // The handler reads the pause, matches the card to it, then resumes. The
        // resume must be bound to THAT pause, so a resume and re-pause landing in
        // between is refused by the engine under its CAS instead of approving the
        // newer request with this card.
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        ArgumentCaptor<HitlDecision> captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq("conv-1"), captor.capture(), notNull());
        assertEquals(HitlDecision.pauseIdOf(PAUSED_AT), captor.getValue().getPauseId());
    }

    @Test
    void groupDecision_carriesThePauseIdTheCardWasCheckedAgainst() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));

        handler.handlePayload(approvePayload("U_APPROVER",
                value(SlackHitlSupport.GROUP_VALUE_PREFIX + "gc-7")));

        ArgumentCaptor<GroupApprovalRequest> captor = ArgumentCaptor.forClass(GroupApprovalRequest.class);
        verify(groupConversationService).resumeDiscussion(eq("gc-7"), captor.capture(), isNull());
        assertEquals(HitlDecision.pauseIdOf(PAUSED_AT), captor.getValue().getDecision().getPauseId());
    }

    @Test
    void pauseChangedBeforeTheResume_isMarkedResolved() throws Exception {
        // The engine refuses the decision because the pause changed after the
        // handler's check: the card is stale, so it reads as resolved, not as an error.
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        doThrow(new IConversationService.PauseMismatchException("pause changed"))
                .when(conversationService).resumeConversation(eq("conv-1"), any(), any());

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                contains("already been resolved"), any());
    }

    @Test
    void buttonCarriesThePlanHashIntoTheDecision() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        String plan = "v1:" + "c".repeat(64);
        String cardId = cardIds.get(INT_NAME + "|conv-1");

        handler.handlePayload(approvePayload("U_APPROVER", SlackHitlSupport.buildActionValue(INT_NAME, "conv-1", cardId, plan)));

        ArgumentCaptor<HitlDecision> captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq("conv-1"), captor.capture(), notNull());
        assertEquals(plan, captor.getValue().getPlanHash());
    }

    @Test
    void planChanged_cardSaysSoInsteadOfKeepingDeadButtons() throws Exception {
        // The card's plan is not the pending one: nothing ran, the pause stays, and the
        // card's buttons (which carry the old plan) could only be refused again.
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        doThrow(new IConversationService.PlanMismatchException("plan changed"))
                .when(conversationService).resumeConversation(eq("conv-1"), any(), any());

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                eq(SlackInteractivityHandler.PLAN_CHANGED_TEXT), any());
        verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), contains("already been resolved"), any());
    }

    @Test
    void groupLostEmailGate_cardSaysSo() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        doThrow(new IGroupConversationService.GroupEmailGateLostException())
                .when(groupConversationService).resumeDiscussion(eq("gc-7"), any(), isNull());

        handler.handlePayload(approvePayload("U_APPROVER", value(SlackHitlSupport.GROUP_VALUE_PREFIX + "gc-7")));

        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(), contains("lost its approval gate"), any());
    }

    @Test
    void groupPlanChanged_cardSaysSo() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        doThrow(new IGroupConversationService.GroupPlanMismatchException("plan changed"))
                .when(groupConversationService).resumeDiscussion(eq("gc-7"), any(), isNull());

        handler.handlePayload(approvePayload("U_APPROVER", value(SlackHitlSupport.GROUP_VALUE_PREFIX + "gc-7")));

        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                eq(SlackInteractivityHandler.PLAN_CHANGED_TEXT), any());
    }

    // ─── H1: cross-integration IDOR — decision binds to the value's integration
    // ───

    @Test
    void decisionBindsToValueIntegration_notApprovalChannel() throws Exception {
        // The button value names integration B; the by-approval-channel lookup would
        // return integration A. The handler MUST authorize against B (by name).
        var integrationB = integrationWith(INT_NAME, "U_APPROVER", "s");
        bindIntegration(integrationB);
        // A different integration owns the same approval channel — must be ignored.
        var integrationA = integrationWith("other-int", "U_OTHER_ONLY", "s2");
        when(router.getIntegrationByApprovalChannel(any(), any())).thenReturn(Optional.of(integrationA));

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        // Authorized by B's approver list → resume proceeds.
        verify(conversationService).resumeConversation(eq("conv-1"), any(), notNull());
        // The channel-lookup integration A was never consulted for authz.
        verify(router, never()).getIntegrationByApprovalChannel(any(), any());
    }

    @Test
    void ambiguousIntegrationName_isRefused() throws Exception {
        // Finding C: two integrations share the display name INT_NAME, so
        // getIntegrationByName refuses (empty). A decision naming that name can then
        // be neither authenticated (no owning secret) nor resumed — an attacker who
        // copies the victim integration's name cannot approve the victim's pause.
        when(router.getIntegrationByName("slack", INT_NAME)).thenReturn(Optional.empty());

        assertNull(handler.resolveSigningSecretForDecision(approvePayload("U_APPROVER", value("conv-1"))),
                "an ambiguous integration name must not resolve to a signing secret");
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));
        verify(conversationService, never()).resumeConversation(any(), any(), any());
    }

    @Test
    void unknownIntegrationName_ignored() throws Exception {
        when(router.getIntegrationByName("slack", INT_NAME)).thenReturn(Optional.empty());

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verifyNoInteractions(slackApi);
    }

    // ─── Idempotency: single-conversation double-click ───

    @Test
    void doubleClick_alreadyResolved_noErrorSpam() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        conversationResumedAfterTheCheck("conv-1");
        doThrow(new IllegalStateException("not AWAITING_HUMAN"))
                .when(conversationService).resumeConversation(eq("conv-1"), any(), any());

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                contains("already been resolved"), any());
        verify(slackApi, never()).postMessage(anyString(), anyString(), any(), contains("error"));
    }

    // ─── A decision that was not applied ───

    @Test
    void resumeRefusedWhileThePauseStillWaits_keepsTheCardUsable() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        // The engine puts the pause back and throws an IllegalStateException when the
        // agent is not deployed: the same type as "not paused any more".
        doThrow(new IllegalStateException("Agent not deployed for resume")).doNothing()
                .when(conversationService).resumeConversation(eq("conv-1"), any(), any());

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        // Nobody decided anything: the card says neither "resolved" nor "approved" and
        // keeps its buttons; the approver is told next to it.
        verify(slackApi, never()).updateMessage(any(), any(), any(), any(), any());
        verify(slackApi).postMessage(eq("Bearer xoxb-token"), eq("C_APPROVAL"), eq(CARD_TS), contains("not applied"));

        // The agent is deployed again, and the same card decides the request.
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));
        verify(conversationService, times(2)).resumeConversation(eq("conv-1"), any(), any());
        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("Approved"), any());
    }

    @Test
    void failedResumeWhosePauseCannotBeRead_isNotCalledResolved() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        when(conversationService.getConversationMemorySnapshot("conv-1"))
                .thenReturn(conversationSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT))
                .thenThrow(new IResourceStore.ResourceStoreException("store down"));
        doThrow(new IllegalStateException("Agent not deployed for resume"))
                .when(conversationService).resumeConversation(eq("conv-1"), any(), any());

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(slackApi, never()).updateMessage(any(), any(), any(), any(), any());
        verify(slackApi).postMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("not applied"));
    }

    @Test
    void groupResumeRefusedWhileThePauseStillWaits_keepsTheCardUsable() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        // Refused, not resolved: gc-7 still waits for its approval.
        doThrow(new GroupDiscussionException("document written by a newer version"))
                .when(groupConversationService).resumeDiscussion(eq("gc-7"), any(), isNull());

        handler.handlePayload(approvePayload("U_APPROVER", value(GROUP_SUBJECT)));

        verify(slackApi, never()).updateMessage(any(), any(), any(), any(), any());
        verify(slackApi).postMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("not applied"));
        assertEquals(1, approvalRecords.findBySubject(INT_NAME, GROUP_SUBJECT).size());
    }

    @Test
    void resumeDroppedAfterTheCardSaidApproved_correctsTheCard() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        when(slackApi.updateMessage(any(), any(), any(), any(), any())).thenReturn(true);
        var engine = acceptedResume();

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));
        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("Approved"), any());
        dropped(engine.get());

        verify(slackApi, timeout(2000)).updateMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("Not applied"), any());
        // The card has no buttons left, so its record must not suppress the next one.
        assertTrue(approvalRecords.tryRecord(INT_NAME, "conv-1", ISlackApprovalRecordStore.pauseEpochOf(PAUSED_AT), "card-new", "C_APPROVAL"));
    }

    @Test
    void resumeDroppedBeforeTheCardWasWritten_neverSaysApproved() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        var corrected = new CountDownLatch(1);
        when(slackApi.updateMessage(any(), any(), any(), contains("Not applied"), any())).thenAnswer(inv -> {
            corrected.countDown();
            return true;
        });
        // The resume runs on another thread and can be dropped before the call returns.
        doAnswer(inv -> {
            dropped(inv.getArgument(2));
            corrected.await(2, TimeUnit.SECONDS);
            return null;
        }).when(conversationService).resumeConversation(eq("conv-1"), any(), any());

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(slackApi, never()).updateMessage(any(), any(), any(), contains("Approved"), any());
        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("Not applied"), any());
        assertEquals(List.of(), approvalRecords.findBySubject(INT_NAME, "conv-1"));
    }

    @Test
    void droppedResumeWhoseCardCannotBeCorrected_isSaidNextToTheCard() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        when(slackApi.updateMessage(any(), any(), any(), contains("Approved"), any())).thenReturn(true);
        when(slackApi.updateMessage(any(), any(), any(), contains("Not applied"), any())).thenReturn(false);
        var engine = acceptedResume();

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));
        dropped(engine.get());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("Not applied"));
        // The card already lost its buttons: no record is left to suppress a new one.
        assertEquals(List.of(), approvalRecords.findBySubject(INT_NAME, "conv-1"));
    }

    @Test
    void droppedResumeWhoseCardKeepsItsButtons_keepsItsRecordSoTheyStillWork() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        // Neither "Approved by" nor the correction reaches the card.
        when(slackApi.updateMessage(any(), any(), any(), any(), any())).thenReturn(false);
        var engine = acceptedResume();
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        dropped(engine.get());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("Use the buttons again"));
        assertEquals(1, approvalRecords.findBySubject(INT_NAME, "conv-1").size());

        // And the same card does decide the request.
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));
        verify(conversationService, times(2)).resumeConversation(eq("conv-1"), any(), any());
    }

    @Test
    void resumeDroppedWhileTheEngineStillSettlesIt_isNotCalledResolved() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        when(slackApi.updateMessage(any(), any(), any(), any(), any())).thenReturn(true);
        var engine = acceptedResume();
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        // A resume that lost its cluster lease is reported before its pause is put
        // back.
        doReturn(conversationSnapshot(ConversationState.IN_PROGRESS, PAUSED_AT)).when(conversationService).getConversationMemorySnapshot("conv-1");
        dropped(engine.get());

        verify(slackApi, timeout(2000)).updateMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("Not applied"), any());
        verify(slackApi, never()).updateMessage(any(), any(), any(), contains("already been resolved"), any());
    }

    @Test
    void resumeDroppedBecauseTheConversationEnded_isCalledResolved() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        when(slackApi.updateMessage(any(), any(), any(), any(), any())).thenReturn(true);
        var engine = acceptedResume();
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        doReturn(conversationSnapshot(ConversationState.ENDED, null)).when(conversationService).getConversationMemorySnapshot("conv-1");
        dropped(engine.get());

        verify(slackApi, timeout(2000)).updateMessage(anyString(), eq("C_APPROVAL"), eq(CARD_TS), contains("already been resolved"), any());
        verify(slackApi, never()).updateMessage(any(), any(), any(), contains("Not applied"), any());
    }

    /**
     * The engine accepts the resume; the reference holds what it was given to
     * answer.
     */
    private AtomicReference<IConversationService.ConversationResponseHandler> acceptedResume() throws Exception {
        var responseHandler = new AtomicReference<IConversationService.ConversationResponseHandler>();
        doAnswer(inv -> {
            responseHandler.set(inv.getArgument(2));
            return null;
        }).when(conversationService).resumeConversation(eq("conv-1"), any(), any());
        return responseHandler;
    }

    /** What the engine does with a resume it accepted and then could not run. */
    private static void dropped(IConversationService.ConversationResponseHandler responseHandler) {
        if (responseHandler != null) {
            responseHandler.onSkipped(new SimpleConversationMemorySnapshot());
        }
    }

    // ─── Group routing + idempotency (H3) ───

    @Test
    void groupValue_routesToResumeDiscussion() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));

        handler.handlePayload(approvePayload("U_APPROVER",
                value(SlackHitlSupport.GROUP_VALUE_PREFIX + "gc-7")));

        ArgumentCaptor<GroupApprovalRequest> captor = ArgumentCaptor.forClass(GroupApprovalRequest.class);
        verify(groupConversationService).resumeDiscussion(eq("gc-7"), captor.capture(), isNull());
        verify(conversationService, never()).resumeConversation(any(), any(), any());
        assertEquals("slack:U_APPROVER", captor.getValue().getDecision().getDecidedBy());
    }

    @Test
    void groupDoubleClick_notAwaitingApproval_noErrorSpam() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        // resumeDiscussion signals a non-paused group with a CHECKED
        // GroupDiscussionException — it must be treated as already-resolved, not a
        // generic failure (no warn-spam, no live buttons left behind).
        groupResumedAfterTheCheck("gc-7");
        doThrow(new GroupDiscussionException("Group conversation is not awaiting approval"))
                .when(groupConversationService).resumeDiscussion(eq("gc-7"), any(), isNull());

        handler.handlePayload(approvePayload("U_APPROVER",
                value(SlackHitlSupport.GROUP_VALUE_PREFIX + "gc-7")));

        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                contains("already been resolved"), any());
        verify(slackApi, never()).postMessage(anyString(), anyString(), any(), contains("error"));
    }

    @Test
    void groupDoubleClick_casLost_noErrorSpam() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        groupResumedAfterTheCheck("gc-7");
        doThrow(new IResourceStore.ResourceModifiedException("CAS lost"))
                .when(groupConversationService).resumeDiscussion(eq("gc-7"), any(), isNull());

        handler.handlePayload(approvePayload("U_APPROVER",
                value(SlackHitlSupport.GROUP_VALUE_PREFIX + "gc-7")));

        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                contains("already been resolved"), any());
    }

    // ─── Subject binding: the decision must name a subject THIS integration
    // posted a card for, for the pause it is in now ───

    @Test
    void subjectNeverNotified_isRefused() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        conversationPausedAt("conv-foreign", PAUSED_AT);

        // A signed, authorized click whose value names a paused conversation this
        // integration never posted a card for — e.g. an edited button value.
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-foreign")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void subjectNotifiedByAnotherIntegration_isRefused() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        notified("other-int", "conv-other", PAUSED_AT);
        conversationPausedAt("conv-other", PAUSED_AT);

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-other")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
    }

    @Test
    void cardFromEarlierPause_doesNotResolveTheCurrentOne() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        // conv-1 was resumed and paused again: the old card must not approve the
        // new pause.
        conversationPausedAt("conv-1", PAUSED_AT.plusSeconds(60));

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                contains("already been resolved"), any());
    }

    @Test
    void subjectNoLongerPaused_isMarkedResolvedWithoutResuming() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        when(conversationService.getConversationMemorySnapshot("conv-1")).thenReturn(snapshot);

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                contains("already been resolved"), any());
    }

    @Test
    void unknownPauseRecord_resolvesNoPause() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        Instant now = Instant.now();
        // A record stored without a pause epoch (older releases wrote one when the
        // bookmark was not readable yet). It cannot tell which pause it was for: the
        // record is written after delivery work, so a pause that began before it may
        // be a later one than the card shows.
        approvalRecords.put(new SlackApprovalRecord(INT_NAME, "conv-2", ISlackApprovalRecordStore.UNKNOWN_PAUSE,
                "card-2", "C_APPROVAL", now, now.plus(Duration.ofDays(1))));

        conversationPausedAt("conv-2", now.minusMillis(200));
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-2", "card-2")));
        conversationPausedAt("conv-2", now.plusSeconds(30));
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-2", "card-2")));

        verify(conversationService, never()).resumeConversation(eq("conv-2"), any(), any());
    }

    @Test
    void expiredRecord_isRefused() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        Instant longAgo = PAUSED_AT.minus(Duration.ofDays(60));
        approvalRecords.put(new SlackApprovalRecord(INT_NAME, "conv-3", ISlackApprovalRecordStore.pauseEpochOf(longAgo),
                "card-3", "C_APPROVAL", longAgo, longAgo.plus(Duration.ofDays(30))));
        conversationPausedAt("conv-3", longAgo);

        handler.handlePayload(approvePayload("U_APPROVER", value("conv-3", "card-3")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
    }

    @Test
    void recordStoreFailure_failsClosed() throws Exception {
        var failing = mock(ISlackApprovalRecordStore.class);
        when(failing.findBySubject(any(), any())).thenThrow(new IllegalStateException("db down"));
        var failingHandler = new SlackInteractivityHandler(router, conversationService,
                groupConversationService, slackApi, new ObjectMapper(), failing);
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));

        failingHandler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        // The card is left intact so the approver can retry.
        verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void groupNeverNotified_isRefused() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        groupPausedAt("gc-foreign", PAUSED_AT);

        handler.handlePayload(approvePayload("U_APPROVER",
                value(SlackHitlSupport.GROUP_VALUE_PREFIX + "gc-foreign")));

        verify(groupConversationService, never()).resumeDiscussion(any(), any(), any());
    }

    @Test
    void groupCardFromEarlierPause_isRefused() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        groupPausedAt("gc-7", PAUSED_AT.plusSeconds(5));

        handler.handlePayload(approvePayload("U_APPROVER", value(GROUP_SUBJECT)));

        verify(groupConversationService, never()).resumeDiscussion(any(), any(), any());
        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                contains("already been resolved"), any());
    }

    @Test
    void matchesPause_exactEpochOnly() {
        var exact = new SlackApprovalRecord(INT_NAME, "c", ISlackApprovalRecordStore.pauseEpochOf(PAUSED_AT), "card",
                null, PAUSED_AT, PAUSED_AT.plusSeconds(10));
        assertTrue(exact.matchesPause(PAUSED_AT));
        assertFalse(exact.matchesPause(PAUSED_AT.plusMillis(1)));
        assertFalse(exact.matchesPause(null));

        var unknown = new SlackApprovalRecord(INT_NAME, "c", ISlackApprovalRecordStore.UNKNOWN_PAUSE, "card",
                null, PAUSED_AT, PAUSED_AT.plusSeconds(10));
        assertFalse(unknown.matchesPause(PAUSED_AT));
        assertFalse(unknown.matchesPause(PAUSED_AT.minusSeconds(1)));
        assertFalse(unknown.matchesPause(PAUSED_AT.plusSeconds(1)));
        assertEquals(List.of(), approvalRecords.findBySubject(INT_NAME, "nothing"));
    }

    @Test
    void matchesCard_exactIdOnly_andNeverWithoutOne() {
        var record = new SlackApprovalRecord(INT_NAME, "c", "1", "card-a", null, PAUSED_AT, PAUSED_AT.plusSeconds(10));
        assertTrue(record.matchesCard("card-a"));
        assertFalse(record.matchesCard("card-b"));
        assertFalse(record.matchesCard("card-a2"));
        assertFalse(record.matchesCard(null));
        assertFalse(record.matchesCard(""));
        var noId = new SlackApprovalRecord(INT_NAME, "c", "1", null, null, PAUSED_AT, PAUSED_AT.plusSeconds(10));
        assertFalse(noId.matchesCard(null));
        assertFalse(noId.matchesCard("card-a"));
    }

    // --- Card binding: a click is bound to the card it was made on ---

    @Test
    void staleCardOfSameConversation_cannotResolveTheCurrentPause_butTheCurrentCardCan() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        // conv-1's first card ("delete file A") is still in the channel. That pause
        // was resolved, the conversation paused again ("delete everything"), and a
        // NEW card was posted for the new pause.
        String staleValue = value("conv-1");
        Instant secondPause = PAUSED_AT.plusSeconds(60);
        conversationPausedAt("conv-1", secondPause);
        notified(INT_NAME, "conv-1", secondPause);

        // Clicking the OLD card must not approve an action the approver never saw.
        handler.handlePayload(approvePayload("U_APPROVER", staleValue));
        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), anyString(),
                contains("already been resolved"), any());

        // The card posted for the current pause does resolve it.
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1")));
        verify(conversationService).resumeConversation(eq("conv-1"), any(), notNull());
    }

    @Test
    void staleCardOfSameGroup_cannotResolveTheCurrentPause_butTheCurrentCardCan() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        String staleValue = value(GROUP_SUBJECT);
        Instant secondPause = PAUSED_AT.plusSeconds(60);
        groupPausedAt("gc-7", secondPause);
        notified(INT_NAME, GROUP_SUBJECT, secondPause);

        handler.handlePayload(approvePayload("U_APPROVER", staleValue));
        verify(groupConversationService, never()).resumeDiscussion(any(), any(), any());

        handler.handlePayload(approvePayload("U_APPROVER", value(GROUP_SUBJECT)));
        verify(groupConversationService).resumeDiscussion(eq("gc-7"), any(), isNull());
    }

    @Test
    void decidedGroupCard_settlesAnOlderTrackedCardBeforeItsRecordGoes() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        when(slackApi.updateMessage(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(true);
        // An older pause of the group whose card is still tracked, and a later pause
        // that is now decided: the sweep reads the later record as proof the older
        // pause was approved, so that evidence must not vanish unanswered.
        String currentValue = value(GROUP_SUBJECT);
        Instant olderPause = PAUSED_AT.minusSeconds(60);
        notified(INT_NAME, GROUP_SUBJECT, olderPause);
        approvalRecords.markPosted(INT_NAME, GROUP_SUBJECT, ISlackApprovalRecordStore.pauseEpochOf(olderPause), "1600000000.000100");

        handler.handlePayload(approvePayload("U_APPROVER", currentValue));

        verify(slackApi).updateMessage(anyString(), eq("C_APPROVAL"), eq("1600000000.000100"),
                eq(SlackPauseNotifier.GROUP_DECIDED_TEXT), any());
        assertEquals(List.of(), approvalRecords.findBySubject(INT_NAME, GROUP_SUBJECT));
    }

    @Test
    void unboundLegacyValue_isRefused() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        // "<integration>|<subject>" with no card id: a card posted before card
        // binding. It cannot be tied to one card, so it must not resolve the pause
        // even though a live record for the current pause exists.
        handler.handlePayload(approvePayload("U_APPROVER", INT_NAME + "|conv-1"));
        handler.handlePayload(approvePayload("U_APPROVER", INT_NAME + "|" + GROUP_SUBJECT));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(groupConversationService, never()).resumeDiscussion(any(), any(), any());
    }

    @Test
    void unknownCardId_isRefused() throws Exception {
        bindIntegration(integrationWith(INT_NAME, "U_APPROVER", "s"));
        // A live record exists for conv-1's current pause, but the click names a
        // card id no record holds (an edited or hand-built button).
        handler.handlePayload(approvePayload("U_APPROVER", value("conv-1", ISlackApprovalRecordStore.newCardId())));

        verify(conversationService, never()).resumeConversation(any(), any(), any());
        verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
    }

    // ─── Ignored payloads ───

    @Test
    void nonBlockActions_ignored() throws Exception {
        handler.handlePayload("{\"type\":\"view_submission\"}");
        verifyNoInteractions(conversationService, groupConversationService, slackApi);
        verify(router, never()).getIntegrationByName(any(), any());
    }
}
