/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;
import ai.labs.eddi.datastore.IResourceStore;

import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import org.mockito.ArgumentCaptor;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link SlackHitlResumeObserver}: intent parsing, decision
 * summary formatting, delivery to the right channel/thread, and ignoring
 * non-Slack conversations.
 */
class SlackHitlResumeObserverTest {

    private IUserConversationStore userConversationStore;
    private ChannelTargetRouter router;
    private SlackWebApiClient slackApi;
    private SlackHitlResumeObserver observer;

    @BeforeEach
    void setUp() {
        userConversationStore = mock(IUserConversationStore.class);
        router = mock(ChannelTargetRouter.class);
        when(router.channelTargetsAgent("slack", "C123", "agent-1")).thenReturn(true);
        slackApi = mock(SlackWebApiClient.class);
        observer = new SlackHitlResumeObserver(userConversationStore, router, slackApi);
    }

    // ─── Intent parsing ───

    @Test
    void parseIntent_threadedConversation() {
        var route = SlackHitlResumeObserver.parseIntent("channel:slack:C123:agent-1:1700.0001");
        assertNotNull(route);
        assertEquals("C123", route.channelId());
        assertEquals("1700.0001", route.threadTs());
    }

    @Test
    void parseIntent_mainThreadKey_meansNoThread() {
        var route = SlackHitlResumeObserver.parseIntent("channel:slack:C123:agent-1:main");
        assertNotNull(route);
        assertEquals("C123", route.channelId());
        assertNull(route.threadTs());
    }

    @Test
    void parseIntent_nonSlack_returnsNull() {
        assertNull(SlackHitlResumeObserver.parseIntent("channel:teams:C123:agent-1:main"));
        assertNull(SlackHitlResumeObserver.parseIntent("some:other:intent"));
        assertNull(SlackHitlResumeObserver.parseIntent("channel:slack:::main"));
    }

    @Test
    void parseIntent_followupShape_channelAndThread() {
        // channel:followup:{channelId}:{parentTs} — the parentTs is the thread (H9).
        var route = SlackHitlResumeObserver.parseIntent("channel:followup:C123:1700.0001");
        assertNotNull(route);
        assertEquals("C123", route.channelId());
        assertEquals("1700.0001", route.threadTs());
    }

    @Test
    void parseIntent_followupMalformed_returnsNull() {
        assertNull(SlackHitlResumeObserver.parseIntent("channel:followup:C123"));
        assertNull(SlackHitlResumeObserver.parseIntent("channel:followup::1700.0001"));
    }

    // ─── Decision summary ───

    @Test
    void decisionSummary_nonSlackApprover_isEscaped() {
        String s = SlackHitlResumeObserver.decisionSummary(HitlVerdict.APPROVED, "<!channel>", snapshotWithText("x"));
        assertTrue(s.contains("by &lt;!channel&gt;"), s);
        assertFalse(s.contains("<!channel>"), s);
    }

    @Test
    void decisionSummary_malformedSlackId_isNotWrappedIntoAMention() {
        String s = SlackHitlResumeObserver.decisionSummary(HitlVerdict.APPROVED, "slack:U1> <!here", snapshotWithText("x"));
        assertFalse(s.contains("<!here"), s);
        assertFalse(s.contains("<@U1>"), s);
    }

    @Test
    void decisionSummary_approvedHuman_mentionsUser() {
        String s = SlackHitlResumeObserver.decisionSummary(HitlVerdict.APPROVED, "slack:U9", snapshotWithText("x"));
        assertTrue(s.contains("Approved"));
        assertTrue(s.contains("<@U9>"));
    }

    @Test
    void decisionSummary_rejected() {
        assertEquals("<@U9>", SlackHitlResumeObserver.slackMention("slack:T024BE7LD:U9"));
        String s = SlackHitlResumeObserver.decisionSummary(HitlVerdict.REJECTED, "slack:U9", snapshotWithText("x"));
        assertTrue(s.contains("rejected"));
    }

    @Test
    void decisionSummary_automatedTimeout_labelled() {
        String s = SlackHitlResumeObserver.decisionSummary(HitlVerdict.REJECTED, "system:timeout", snapshotWithText("x"));
        assertTrue(s.contains("system:timeout"));
    }

    @Test
    void decisionSummary_errorState_rendersFailure_notContinuing() {
        // H5: an approved resume that ended in ERROR must NOT claim "continuing".
        String s = SlackHitlResumeObserver.decisionSummary(HitlVerdict.APPROVED, "slack:U9",
                snapshotWithState(ConversationState.ERROR));
        assertTrue(s.contains("failed"));
        assertFalse(s.contains("continuing"));
    }

    @Test
    void decisionSummary_nullVerdict_rendersCancellation() {
        // H-consume: a verdict-less event (cancel/timeout-abort/end) →
        // cancelled/expired.
        String s = SlackHitlResumeObserver.decisionSummary(null, "system:timeout",
                snapshotWithState(ConversationState.EXECUTION_INTERRUPTED));
        assertTrue(s.toLowerCase().contains("cancelled") || s.toLowerCase().contains("expired"));
        assertTrue(s.contains("system:timeout"));
    }

    // ─── Delivery ───

    @Test
    void onResumeCompleted_slackConversation_postsToChannelAndThread() throws Exception {
        var mapping = new UserConversation("channel:slack:C123:agent-1:1700.0001", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-1");
        when(userConversationStore.readUserConversationByConversationId("conv-1")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-1", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("Order placed.")));

        verify(slackApi).postMessage(eq("Bearer xoxb-token"), eq("C123"), eq("1700.0001"),
                contains("Order placed."));
    }

    @Test
    void onResumeCompleted_agentNoLongerATargetOfTheChannel_postsTheOutcomeWithoutTheAnswer() throws Exception {
        var mapping = new UserConversation("channel:slack:C123:agent-1:1700.0001", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-1");
        when(userConversationStore.readUserConversationByConversationId("conv-1")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");
        when(router.channelTargetsAgent("slack", "C123", "agent-1")).thenReturn(false);

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-1", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("Order placed.")));

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(slackApi).postMessage(eq("Bearer xoxb-token"), eq("C123"), eq("1700.0001"), text.capture());
        assertTrue(text.getValue().contains("Approved"), text.getValue());
        assertFalse(text.getValue().contains("Order placed."), text.getValue());
    }

    // ─── Direct messages: a DM's channel id belongs to no integration ───

    @Test
    void parseIntent_carriesTheAgent_followUpDoesNot() {
        assertEquals("agent-1", SlackHitlResumeObserver.parseIntent("channel:slack:D123:agent-1:1700.0001").agentId());
        assertNull(SlackHitlResumeObserver.parseIntent("channel:followup:C123:1700.0001").agentId());
    }

    @Test
    void teamOf_readsTheWorkspaceOutOfTheEddiUserId() {
        assertEquals("T1", SlackHitlResumeObserver.teamOf("slack:T1:U1"));
        assertNull(SlackHitlResumeObserver.teamOf("slack:U1"));
        assertNull(SlackHitlResumeObserver.teamOf("alice"));
        assertNull(SlackHitlResumeObserver.teamOf(null));
    }

    @Test
    void onResumeCompleted_dm_isPostedWithTheTokenOfTheAppServingTheAgent() throws Exception {
        var mapping = new UserConversation("channel:slack:D123:agent-1:1700.0001", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-dm");
        when(userConversationStore.readUserConversationByConversationId("conv-dm")).thenReturn(mapping);
        when(router.getBotToken("slack", "D123")).thenReturn(null);
        when(router.getBotTokenForTarget("slack", "agent-1", "T1")).thenReturn("xoxb-dm-app");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-dm", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("Order placed.")));

        verify(slackApi).postMessage(eq("Bearer xoxb-dm-app"), eq("D123"), eq("1700.0001"), contains("Order placed."));
    }

    /**
     * S5: the app that signed the DM is recorded on the mapping, so the outcome is
     * posted with exactly its token — the "one app serves the agent" guess is not
     * consulted at all.
     */
    @Test
    void onResumeCompleted_dm_usesTheRecordedSigningAppsToken() throws Exception {
        var mapping = new UserConversation("channel:slack:D123:agent-1:1700.0001", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-dm");
        mapping.setChannelSigner("integration:app-a");
        when(userConversationStore.readUserConversationByConversationId("conv-dm")).thenReturn(mapping);
        when(router.getBotTokenForSignerKey("slack", "integration:app-a")).thenReturn("xoxb-app-a");
        when(router.getBotTokenForTarget("slack", "agent-1", "T1")).thenReturn("xoxb-app-b");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-dm", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("Order placed.")));

        verify(slackApi).postMessage(eq("Bearer xoxb-app-a"), eq("D123"), eq("1700.0001"), contains("Order placed."));
        verify(router, never()).getBotTokenForTarget(any(), any(), any());
    }

    @Test
    void onResumeCompleted_dm_recordedAppWithoutAToken_postsNothing() throws Exception {
        var mapping = new UserConversation("channel:slack:D123:agent-1:main", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-dm");
        mapping.setChannelSigner("integration:app-a");
        when(userConversationStore.readUserConversationByConversationId("conv-dm")).thenReturn(mapping);
        when(router.getBotTokenForSignerKey("slack", "integration:app-a")).thenReturn(null);
        when(router.getBotTokenForTarget("slack", "agent-1", "T1")).thenReturn("xoxb-app-b");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-dm", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("x")));

        verifyNoInteractions(slackApi);
    }

    @Test
    void onResumeCompleted_dmFollowUp_fallsBackToTheMappingsAgent() throws Exception {
        // A follow-up intent carries no agent; the mapping does.
        var mapping = new UserConversation("channel:followup:D123:1700.0001", "slack:T1:U1",
                Deployment.Environment.production, "agent-7", "conv-fu");
        when(userConversationStore.readUserConversationByConversationId("conv-fu")).thenReturn(mapping);
        when(router.getBotTokenForTarget("slack", "agent-7", "T1")).thenReturn("xoxb-only-app");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-fu", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("done")));

        verify(slackApi).postMessage(eq("Bearer xoxb-only-app"), eq("D123"), eq("1700.0001"), contains("done"));
    }

    @Test
    void onResumeCompleted_dmServedByTwoApps_isNotGuessed() throws Exception {
        var mapping = new UserConversation("channel:slack:D123:agent-1:main", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-dm");
        when(userConversationStore.readUserConversationByConversationId("conv-dm")).thenReturn(mapping);
        // The router answers null when the candidates are ambiguous.
        when(router.getBotTokenForTarget("slack", "agent-1", "T1")).thenReturn(null);

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-dm", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("x")));

        verifyNoInteractions(slackApi);
    }

    @Test
    void onResumeCompleted_channelAnIntegrationOwnsButLeftTokenless_doesNotBorrowAnotherAppsToken() throws Exception {
        var mapping = new UserConversation("channel:slack:C123:agent-1:main", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-9");
        when(userConversationStore.readUserConversationByConversationId("conv-9")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn(null);
        when(router.isChannelOwned("slack", "C123")).thenReturn(true);
        when(router.getBotTokenForTarget("slack", "agent-1", "T1")).thenReturn("xoxb-other-app");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-9", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("x")));

        verifyNoInteractions(slackApi);
        verify(router, never()).getBotTokenForTarget(any(), any(), any());
    }

    /**
     * The integration that owned the channel was removed while the approval was
     * pending: the channel is no longer owned, but it is still a channel, not a DM.
     * Another app serving the same agent must not post into it with its token.
     */
    @Test
    void onResumeCompleted_channelWhoseIntegrationWasRemoved_doesNotBorrowAnotherAppsToken() throws Exception {
        var mapping = new UserConversation("channel:slack:C123:agent-1:1700.0001", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-9");
        mapping.setChannelSigner("integration:app-b");
        when(userConversationStore.readUserConversationByConversationId("conv-9")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn(null);
        when(router.isChannelOwned("slack", "C123")).thenReturn(false);
        when(router.getBotTokenForSignerKey("slack", "integration:app-b")).thenReturn("xoxb-app-b");
        when(router.getBotTokenForTarget("slack", "agent-1", "T1")).thenReturn("xoxb-app-b");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-9", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("x")));

        verifyNoInteractions(slackApi);
    }

    @Test
    void onResumeCompleted_slackShapedIntentNotOwnedByASlackUser_isNotPosted() throws Exception {
        // An editor's own trigger named after someone else's Slack channel: the
        // managed conversation is owned by the REST caller, not a Slack principal.
        var mapping = new UserConversation("channel:slack:C123:agent-1:main", "alice",
                Deployment.Environment.production, "agent-1", "conv-9");
        when(userConversationStore.readUserConversationByConversationId("conv-9")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-9", HitlVerdict.APPROVED, "alice", snapshotWithText("injected")));

        verifyNoInteractions(slackApi);
        verify(router, never()).getBotToken(any(), any());
    }

    @Test
    void onResumeCompleted_ownerWithOnlyASlackShapedName_isNotPosted() throws Exception {
        // An OIDC user whose principal happens to look like a raw Slack id owns the
        // conversation behind a hand-made channel:slack trigger: the shape of a name
        // is not evidence that Slack started the conversation.
        var mapping = new UserConversation("channel:slack:C123:agent-1:main", "U123ABC",
                Deployment.Environment.production, "agent-1", "conv-9");
        when(userConversationStore.readUserConversationByConversationId("conv-9")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-9", HitlVerdict.APPROVED, "U123ABC", snapshotWithText("injected")));

        verifyNoInteractions(slackApi);
        verify(router, never()).getBotToken(any(), any());
    }

    @Test
    void onResumeCompleted_nonSlackConversation_ignored() throws Exception {
        var mapping = new UserConversation("intent:mcp:something", "U1",
                Deployment.Environment.production, "agent-1", "conv-2");
        when(userConversationStore.readUserConversationByConversationId("conv-2")).thenReturn(mapping);

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-2", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("x")));

        verifyNoInteractions(slackApi);
        verify(router, never()).getBotToken(any(), any());
    }

    @Test
    void onResumeCompleted_noMapping_ignored() throws Exception {
        when(userConversationStore.readUserConversationByConversationId("conv-3")).thenReturn(null);

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-3", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("x")));

        verifyNoInteractions(slackApi);
    }

    @Test
    void onResumeCompleted_storeError_swallowed() throws Exception {
        when(userConversationStore.readUserConversationByConversationId(any()))
                .thenThrow(new IResourceStore.ResourceStoreException("boom"));

        // Must not throw — observer failures are best-effort.
        assertDoesNotThrow(() -> observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-4", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("x"))));
        verifyNoInteractions(slackApi);
    }

    @Test
    void onResumeCompleted_followupIntent_postsToParentThread() throws Exception {
        // H9: follow-up conversations (channel:followup:...) also receive the push.
        var mapping = new UserConversation("channel:followup:C123:1700.9999", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-5");
        when(userConversationStore.readUserConversationByConversationId("conv-5")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-5", HitlVerdict.APPROVED, "slack:U9", snapshotWithText("Done.")));

        verify(slackApi).postMessage(eq("Bearer xoxb-token"), eq("C123"), eq("1700.9999"),
                contains("Done."));
    }

    @Test
    void onResumeCompleted_errorState_postsFailure_notContinuationOutput() throws Exception {
        // H5: an ERROR resume must render a failure and NOT append the (stale) output.
        var mapping = new UserConversation("channel:slack:C123:agent-1:main", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-6");
        when(userConversationStore.readUserConversationByConversationId("conv-6")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");
        var errored = snapshotWithText("stale previous output");
        errored.setConversationState(ConversationState.ERROR);

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-6", HitlVerdict.APPROVED, "slack:U9", errored));

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(slackApi).postMessage(anyString(), eq("C123"), isNull(), text.capture());
        assertTrue(text.getValue().contains("failed"));
        assertFalse(text.getValue().contains("stale previous output"));
    }

    @Test
    void onResumeCompleted_nullVerdictCancellation_postsCancelledMessage() throws Exception {
        // H-consume: verdict-less cancellation still informs the thread.
        var mapping = new UserConversation("channel:slack:C123:agent-1:main", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-7");
        when(userConversationStore.readUserConversationByConversationId("conv-7")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");
        var interrupted = new SimpleConversationMemorySnapshot();
        interrupted.setConversationState(ConversationState.EXECUTION_INTERRUPTED);

        observer.onResumeCompleted(new HitlResumeCompletedEvent(
                "conv-7", null, "system:cancel", interrupted));

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(slackApi).postMessage(anyString(), eq("C123"), isNull(), text.capture());
        assertTrue(text.getValue().toLowerCase().contains("cancelled")
                || text.getValue().toLowerCase().contains("expired"));
    }

    private static SimpleConversationMemorySnapshot snapshotWithText(String text) {
        var snapshot = new SimpleConversationMemorySnapshot();
        var output = new ConversationOutput();
        output.put("output", List.of(Map.of("text", text)));
        snapshot.setConversationOutputs(List.of(output));
        return snapshot;
    }

    private static SimpleConversationMemorySnapshot snapshotWithState(ConversationState state) {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(state);
        return snapshot;
    }

    @Test
    void onResumeCompleted_longContinuation_isChunkedAndKeepsTheMentionInTheFirstMessage() throws Exception {
        var mapping = new UserConversation("channel:slack:C123:agent-1:1700.0001", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-1");
        when(userConversationStore.readUserConversationByConversationId("conv-1")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");
        String continuation = "<!channel> " + "&".repeat(5000);
        when(slackApi.postMessage(anyString(), anyString(), anyString(), anyString())).thenReturn("1700.2");

        observer.onResumeCompleted(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "slack:U9", snapshotWithText(continuation)));

        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(slackApi, atLeast(2)).postMessage(eq("Bearer xoxb-token"), eq("C123"), eq("1700.0001"), texts.capture());
        for (String text : texts.getAllValues()) {
            assertTrue(text.length() <= SlackMrkdwn.MAX_MESSAGE_LENGTH, "message of " + text.length());
            assertFalse(text.contains("<!channel>"), text);
        }
        assertTrue(texts.getAllValues().getFirst().contains("<@U9>"), texts.getAllValues().getFirst());
        assertEquals(5000, String.join("", texts.getAllValues()).split("&amp;", -1).length - 1, "no part of the continuation was lost");
    }

    @Test
    void onResumeCompleted_failedFirstMessage_stopsTheContinuation() throws Exception {
        var mapping = new UserConversation("channel:slack:C123:agent-1:1700.0001", "slack:T1:U1",
                Deployment.Environment.production, "agent-1", "conv-1");
        when(userConversationStore.readUserConversationByConversationId("conv-1")).thenReturn(mapping);
        when(router.getBotToken("slack", "C123")).thenReturn("xoxb-token");
        // Slack refuses the first message (non-retryable error: null)
        when(slackApi.postMessage(anyString(), anyString(), anyString(), anyString())).thenReturn(null);

        observer.onResumeCompleted(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "slack:U9",
                snapshotWithText("x".repeat(20_000))));

        verify(slackApi, times(1)).postMessage(anyString(), anyString(), anyString(), anyString());
    }
}
