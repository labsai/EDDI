/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionRecord;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.configs.groups.model.GroupConversation.Dissent;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.InMemorySlackApprovalRecordStore;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests for {@link SlackGroupDiscussionListener}.
 * <p>
 * All discussion styles now use EXPANDED mode (channel-level messages with
 * per-agent threads). There is no compact mode.
 */
class SlackGroupDiscussionListenerTest {

    private SlackWebApiClient slackApi;
    private SlackGroupDiscussionListener listener;

    private static final String AUTH_TOKEN = "Bearer xoxb-test";
    private static final String CHANNEL = "C0123";
    private static final String USER_THREAD = "1234567890.000";

    @BeforeEach
    void setUp() {
        slackApi = mock(SlackWebApiClient.class);
        // A delivered card: a null ts means Slack rejected the post.
        when(slackApi.postBlocksMessage(any(), any(), any(), anyList(), anyString())).thenReturn("1.1");
        when(slackApi.postBlocksMessage(any(), any(), any(), anyList(), anyString(), anyBoolean())).thenReturn("1.1");
        listener = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD);
    }

    // ─── UX Mode Detection — all styles use expanded ───

    @Test
    void onGroupStart_roundTable_setsExpandedMode() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        assertTrue(listener.isExpandedMode());
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD),
                contains("round table"));
    }

    @Test
    void onGroupStart_peerReview_setsExpandedMode() {
        listener.onGroupStart(groupStart("PEER_REVIEW", 3));
        assertTrue(listener.isExpandedMode());
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD),
                contains("peer review"));
    }

    @Test
    void onGroupStart_debate_setsExpandedMode() {
        listener.onGroupStart(groupStart("DEBATE", 3));
        assertTrue(listener.isExpandedMode());
    }

    @Test
    void onGroupStart_devilAdvocate_setsExpandedMode() {
        listener.onGroupStart(groupStart("DEVIL_ADVOCATE", 2));
        assertTrue(listener.isExpandedMode());
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD),
                contains("devil advocate"));
    }

    @Test
    void onGroupStart_delphi_setsExpandedMode() {
        listener.onGroupStart(groupStart("DELPHI", 3));
        assertTrue(listener.isExpandedMode());
    }

    @Test
    void onGroupStart_messageContainsAgentCount() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD),
                contains("2 agents"));
    }

    @Test
    void onGroupStart_messageContainsQuestionInBlockquote() {
        listener.onGroupStart(new GroupConversationEventSink.GroupStartEvent(
                "gc1", "g1", "What is EDDI?", "ROUND_TABLE", 2, List.of("a1", "a2")));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD),
                contains("> _What is EDDI?_"));
    }

    // ─── Primary Contributions (EXPANDED mode) ───

    @Test
    void expandedMode_firstContribution_postsHeaderAndThread() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Alice")))
                .thenReturn("ts-alice");

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "My opinion...", null, null));

        // Header at channel level
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Alice"));
        // Full response in thread
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq("ts-alice"), eq("My opinion..."));
        // ts is tracked
        assertEquals("ts-alice", listener.getAgentMessageTsMap().get("agent1"));
    }

    @Test
    void expandedMode_secondAgent_postsOwnHeader() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Alice")))
                .thenReturn("ts-alice");
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Bob")))
                .thenReturn("ts-bob");

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "Opinion A", null, null));
        listener.onSpeakerComplete(speakerEvent("agent2", "Bob", "Opinion B", null, null));

        assertEquals("ts-alice", listener.getAgentMessageTsMap().get("agent1"));
        assertEquals("ts-bob", listener.getAgentMessageTsMap().get("agent2"));
    }

    // ─── Peer Feedback ───

    @Test
    void expandedMode_peerFeedback_postedUnderTargetMessage() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Alice")))
                .thenReturn("ts-alice");

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "My opinion...", null, null));
        listener.onSpeakerComplete(speakerEvent("agent2", "Bob", "I disagree...", "agent1", "Alice"));

        // Bob's feedback threads under Alice's message
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq("ts-alice"),
                contains("Bob"));
    }

    @Test
    void expandedMode_peerFeedback_containsArrowNotation() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Alice")))
                .thenReturn("ts-alice");

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "My opinion...", null, null));
        listener.onSpeakerComplete(speakerEvent("agent2", "Bob", "I disagree...", "agent1", "Alice"));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq("ts-alice"),
                contains("→"));
    }

    @Test
    void expandedMode_peerFeedback_fallbackToThread_whenNoTargetTs() {
        initExpanded();
        // No agent2 message posted yet, so no ts in map
        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "Feedback...", "agent2", "Bob"));

        // Falls back to user thread since agent2 has no ts
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD), contains("Alice"));
    }

    // ─── Revisions ───

    @Test
    void expandedMode_revision_threadsUnderOwnMessage() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Alice")))
                .thenReturn("ts-alice");

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "My opinion...", null, null));
        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "Revised opinion...", null, null));

        // Revision threads under Alice's own message
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq("ts-alice"),
                contains("revised"));
    }

    // ─── Synthesis (header + thread pattern) ───

    @Test
    void expandedMode_synthesis_postsHeaderAndThread() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Synthesis")))
                .thenReturn("ts-synth");

        listener.onSynthesisStart(new GroupConversationEventSink.SynthesisStartEvent("mod1"));
        listener.onSpeakerComplete(speakerEvent("mod1", "Moderator", "The panel agrees...", null, null));

        // Header at channel level
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Panel Synthesis"));
        // Full content in thread
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq("ts-synth"),
                eq("The panel agrees..."));
    }

    @Test
    void synthesis_headerContainsModerator() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), any()))
                .thenReturn("ts-synth");

        listener.onSynthesisStart(new GroupConversationEventSink.SynthesisStartEvent("mod1"));
        listener.onSpeakerComplete(speakerEvent("mod1", "Moderator", "The panel agrees...", null, null));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(),
                contains("Moderator"));
    }

    // ─── Context Tracking ───

    @Test
    void agentContext_trackedForFollowUp() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), any()))
                .thenReturn("ts1");

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "My contribution...", null, null));

        var ctx = listener.getAgentContext("agent1");
        assertNotNull(ctx);
        assertEquals("agent1", ctx.agentId());
        assertEquals("Alice", ctx.displayName());
        assertEquals("My contribution...", ctx.contribution());
    }

    @Test
    void agentContext_feedbackAccumulated() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), any()))
                .thenReturn("ts1");

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "My opinion...", null, null));
        listener.onSpeakerComplete(speakerEvent("agent2", "Bob", "I disagree...", "agent1", "Alice"));
        listener.onSpeakerComplete(speakerEvent("agent3", "Carol", "I agree with Alice...", "agent1", "Alice"));

        var ctx = listener.getAgentContext("agent1");
        assertNotNull(ctx);
        assertTrue(ctx.feedbackReceived().contains("Bob"));
        assertTrue(ctx.feedbackReceived().contains("Carol"));
    }

    @Test
    void getAgentIdForMessageTs_returnsCorrectAgent() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Alice")))
                .thenReturn("ts-alice");
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Bob")))
                .thenReturn("ts-bob");

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "Opinion A", null, null));
        listener.onSpeakerComplete(speakerEvent("agent2", "Bob", "Opinion B", null, null));

        assertEquals("agent1", listener.getAgentIdForMessageTs("ts-alice"));
        assertEquals("agent2", listener.getAgentIdForMessageTs("ts-bob"));
        assertNull(listener.getAgentIdForMessageTs("ts-unknown"));
    }

    // ─── Edge Cases ───

    @Test
    void blankResponse_notPosted() {
        initExpanded();

        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", "  ", null, null));
        listener.onSpeakerComplete(speakerEvent("agent1", "Alice", null, null, null));

        // No additional postMessage calls beyond the onGroupStart one
        verify(slackApi, times(1)).postMessage(any(), any(), any(), any());
    }

    @Test
    void onGroupError_postsErrorMessage() {
        initExpanded();

        listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent("timeout"));

        // Error posted at channel level in expanded mode
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("error"));
    }

    // ─── Completion Latch ───

    @Test
    void awaitCompletion_returnsTrueAfterGroupComplete() {
        initExpanded();
        listener.onGroupComplete(new GroupConversationEventSink.GroupCompleteEvent(
                GroupConversation.GroupConversationState.COMPLETED, null));

        assertTrue(listener.awaitCompletion(1, TimeUnit.SECONDS));
    }

    @Test
    void awaitCompletion_returnsTrueAfterGroupError() {
        initExpanded();
        listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent("fail"));

        assertTrue(listener.awaitCompletion(1, TimeUnit.SECONDS));
    }

    @Test
    void awaitCompletion_returnsFalseOnTimeout() {
        initExpanded();
        assertFalse(listener.awaitCompletion(50, TimeUnit.MILLISECONDS));
    }

    // ─── Synthesis Fallback ───

    @Test
    void onGroupComplete_postsSynthesisFallback_whenNotPostedDuringSpeakerComplete() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Synthesis")))
                .thenReturn("ts-synth");

        listener.onGroupComplete(new GroupConversationEventSink.GroupCompleteEvent(
                GroupConversation.GroupConversationState.COMPLETED,
                "Final synthesis answer"));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Synthesis"));
    }

    @Test
    void onGroupComplete_doesNotDuplicateSynthesis_whenAlreadyPosted() {
        initExpanded();
        when(slackApi.postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Synthesis")))
                .thenReturn("ts-synth");

        listener.onSynthesisStart(new GroupConversationEventSink.SynthesisStartEvent("mod1"));
        listener.onSpeakerComplete(speakerEvent("mod1", "Moderator", "Synthesis via speaker", null, null));

        // Now onGroupComplete also has a synthesis — should NOT post again
        listener.onGroupComplete(new GroupConversationEventSink.GroupCompleteEvent(
                GroupConversation.GroupConversationState.COMPLETED,
                "Duplicate synthesis"));

        // Only one synthesis header posted
        verify(slackApi, times(1)).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(),
                contains("Synthesis"));
    }

    // ─── Helpers ───

    private void initExpanded() {
        listener.onGroupStart(groupStart("PEER_REVIEW", 3));
    }

    private GroupConversationEventSink.GroupStartEvent groupStart(String style, int memberCount) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < memberCount; i++)
            ids.add("a" + i);
        return new GroupConversationEventSink.GroupStartEvent(
                "gc1", "g1", "Test?", style, memberCount, ids);
    }

    private GroupConversationEventSink.SpeakerCompleteEvent speakerEvent(
                                                                         String agentId, String displayName, String response,
                                                                         String targetAgentId, String targetDisplayName) {
        return new GroupConversationEventSink.SpeakerCompleteEvent(
                agentId, displayName, response, 0, "Opinion",
                targetAgentId, targetDisplayName);
    }

    // ─── HITL ───

    @Test
    void onHitlPause_postsThreadNotice() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        listener.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "needs sign-off", "phase"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD), contains("awaiting approval"));
    }

    @Test
    void onHitlPause_withApprovalChannelAndApprovers_postsButtons() {
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2");
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase"));

        // Interactive block message posted to the approval channel with group value
        verify(slackApi).postBlocksMessage(eq(AUTH_TOKEN), eq("C_APPROVAL"), isNull(), anyList(), anyString());
    }

    @Test
    void onHitlPause_unknownPause_noButtonsAndSaysToUseTheApi() {
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", new InMemorySlackApprovalRecordStore());
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase"));

        var blocksCaptor = ArgumentCaptor.forClass(List.class);
        verify(slackApi).postBlocksMessage(eq(AUTH_TOKEN), eq("C_APPROVAL"), isNull(), blocksCaptor.capture(), anyString());
        String posted = blocksCaptor.getValue().toString();
        assertFalse(posted.contains("\"actions\"") || posted.contains("type=actions"), posted);
        assertTrue(posted.contains(SlackHitlSupport.UNKNOWN_GROUP_PAUSE_NOTE), posted);
    }

    @Test
    void onHitlPause_approversNotEntitled_noButtonsAndSaysSo() {
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", new InMemorySlackApprovalRecordStore());
        withHitl.setApproversEntitled(() -> false);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase", Instant.ofEpochMilli(7_000L)));

        var blocksCaptor = ArgumentCaptor.forClass(List.class);
        verify(slackApi).postBlocksMessage(eq(AUTH_TOKEN), eq("C_APPROVAL"), isNull(), blocksCaptor.capture(), anyString());
        String posted = blocksCaptor.getValue().toString();
        assertFalse(posted.contains("type=actions"), posted);
        assertTrue(posted.contains(ChannelApproverAuthority.NOT_ENTITLED_NOTE), posted);
    }

    @Test
    void onHitlPause_withIntegrationName_buttonValueBindsIntegration() {
        // H2/H1: the group approval button value carries
        // "<integrationName>|group:<gcId>|<cardId>"
        // so the decision binds to that integration and to this card at the
        // interactivity endpoint.
        var records = new InMemorySlackApprovalRecordStore();
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", records);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        // With its pause identity: a card that does not know its pause gets no buttons.
        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase", Instant.ofEpochMilli(7_000L)));

        var blocksCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(slackApi).postBlocksMessage(eq(AUTH_TOKEN), eq("C_APPROVAL"), isNull(), blocksCaptor.capture(), anyString());
        @SuppressWarnings("unchecked")
        var blocks = (List<Map<String, Object>>) blocksCaptor.getValue();
        var actions = blocks.stream().filter(b -> "actions".equals(b.get("type"))).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        var elements = (List<Map<String, Object>>) actions.get("elements");
        String value = (String) elements.get(0).get("value");
        var parsed = SlackHitlSupport.parseActionValue(value);
        assertEquals("acme-int", parsed.integrationName());
        assertTrue(parsed.isGroup());
        // The button carries the card id that was recorded for this pause.
        var recorded = records.findBySubject("acme-int", SlackHitlSupport.GROUP_VALUE_PREFIX + "gc1");
        assertEquals(1, recorded.size());
        assertNotNull(parsed.cardId());
        assertTrue(recorded.get(0).matchesCard(parsed.cardId()));
    }

    @Test
    void onHitlPause_recordsTheCardForThisPause_andPostsItOnce() {
        var records = new InMemorySlackApprovalRecordStore();
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", records);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));
        Instant pausedAt = Instant.ofEpochMilli(42_000L);

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase", pausedAt));
        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase", pausedAt));

        verify(slackApi, times(1)).postBlocksMessage(eq(AUTH_TOKEN), eq("C_APPROVAL"), isNull(), anyList(), anyString());
        var recorded = records.findBySubject("acme-int", SlackHitlSupport.GROUP_VALUE_PREFIX + "gc1");
        assertEquals(1, recorded.size());
        assertTrue(recorded.get(0).matchesPause(pausedAt));
    }

    @Test
    void onHitlPause_withoutApprovers_recordsTheCardSoNoSecondOneIsPosted() {
        // A button-less card (no hitlApproverUserIds) used to be posted without a
        // record, so the pause notifier recorded and posted a second card for the
        // same pause and integration.
        var records = new InMemorySlackApprovalRecordStore();
        when(slackApi.postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString())).thenReturn("1763193600.000200");
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", null, "acme-int", records);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));
        Instant pausedAt = Instant.ofEpochMilli(42_000L);

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase", pausedAt));

        String subject = SlackHitlSupport.GROUP_VALUE_PREFIX + "gc1";
        var recorded = records.findBySubject("acme-int", subject);
        assertEquals(1, recorded.size());
        assertNull(recorded.get(0).messageTs(), "not tracked by the sweep: a group card is finalized at IN_PROGRESS");
        assertFalse(records.tryRecord("acme-int", subject, ISlackApprovalRecordStore.pauseEpochOf(pausedAt),
                ISlackApprovalRecordStore.newCardId(), "C_APPROVAL"), "the notifier finds the card and posts no second one");
    }

    @Test
    void onHitlPause_failedDelivery_dropsTheRecord() {
        var records = new InMemorySlackApprovalRecordStore();
        doThrow(new SlackDeliveryException("HTTP 503"))
                .when(slackApi).postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString());
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", records);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase",
                Instant.ofEpochMilli(42_000L)));

        assertEquals(0, records.size(), "an undelivered card must not block a retry, nor be decidable");
    }

    @Test
    void onHitlPause_transientFailure_isRetriedAndKeepsTheRecord() {
        var records = new InMemorySlackApprovalRecordStore();
        when(slackApi.postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString()))
                .thenThrow(new SlackDeliveryException("HTTP 503")).thenReturn("1763193600.000200");
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", records);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase",
                Instant.ofEpochMilli(42_000L)));

        verify(slackApi, times(2)).postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString());
        assertEquals(1, records.size());
        assertNull(records.findBySubject("acme-int", SlackHitlSupport.GROUP_VALUE_PREFIX + "gc1").get(0).messageTs(),
                "still not tracked by the sweep");
    }

    @Test
    void onHitlPause_lostConnection_isNotRetried() {
        // Slack may have accepted the card: a second post would leave two.
        when(slackApi.postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString()))
                .thenThrow(new SlackDeliveryException("Network error", new IOException("reset")));
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", new InMemorySlackApprovalRecordStore());
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase",
                Instant.ofEpochMilli(42_000L)));

        verify(slackApi, times(1)).postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString());
    }

    @Test
    void onHitlPause_doesNotHoldTheDiscussionWhileTheCardIsPosted() {
        var posts = new ArrayList<Runnable>();
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", new InMemorySlackApprovalRecordStore());
        withHitl.deliverApprovalCardsWith(null, posts::add);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase",
                Instant.ofEpochMilli(42_000L)));

        verify(slackApi, never()).postBlocksMessage(any(), any(), any(), anyList(), anyString());
        assertEquals(1, posts.size());
        posts.get(0).run();
        verify(slackApi).postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString());
    }

    @Test
    void onHitlPause_postsTheCardUnderTheDiscussionsOrg() {
        var posts = new ArrayList<Runnable>();
        var org = new AtomicReference<Optional<OrgId>>();
        when(slackApi.postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString())).thenAnswer(inv -> {
            org.set(OrgContext.current());
            return "1763193600.000200";
        });
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", new InMemorySlackApprovalRecordStore());
        withHitl.deliverApprovalCardsWith(null, posts::add);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        OrgContext.runAs(OrgId.DEFAULT, () -> withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off",
                "phase", Instant.ofEpochMilli(42_000L))));
        posts.get(0).run();

        assertEquals(Optional.of(OrgId.DEFAULT), org.get());
    }

    @Test
    void onHitlPause_executorShutDown_stillPostsTheCard() {
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int", new InMemorySlackApprovalRecordStore());
        withHitl.deliverApprovalCardsWith(null, post -> {
            throw new RejectedExecutionException("shutting down");
        });
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase",
                Instant.ofEpochMilli(42_000L)));

        verify(slackApi).postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString());
    }

    @Test
    void onHitlPause_rejectedPost_dropsTheRecord() {
        // A null ts is a non-retryable API error: the card never reached Slack.
        var records = new InMemorySlackApprovalRecordStore();
        when(slackApi.postBlocksMessage(any(), eq("C_APPROVAL"), any(), anyList(), anyString())).thenReturn(null);
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", null, "acme-int", records);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));
        Instant pausedAt = Instant.ofEpochMilli(42_000L);

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase", pausedAt));

        assertEquals(0, records.size(), "a card Slack rejected must not hold the slot");
        assertTrue(records.tryRecord("acme-int", SlackHitlSupport.GROUP_VALUE_PREFIX + "gc1", ISlackApprovalRecordStore.pauseEpochOf(pausedAt),
                ISlackApprovalRecordStore.newCardId(), "C_APPROVAL"), "the notifier's own attempt still runs");
    }

    @Test
    void onHitlPause_withoutRecordStore_postsNoButtons() {
        // A card nobody can decide on (no record → every decision refused) must not
        // offer buttons.
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme-int");
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase"));

        var blocksCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(slackApi).postBlocksMessage(eq(AUTH_TOKEN), eq("C_APPROVAL"), isNull(), blocksCaptor.capture(), anyString());
        assertFalse(blocksCaptor.getValue().toString().contains(SlackHitlSupport.ACTION_APPROVE));
    }

    @Test
    void onHitlPause_integrationNameContainingSeparator_postsNoButtonsAndRecordsNothing() {
        // A name stored before '|' was refused would split the button value, so every
        // click would be refused: the card is notification-only.
        var records = new InMemorySlackApprovalRecordStore();
        var withHitl = new SlackGroupDiscussionListener(slackApi, AUTH_TOKEN, CHANNEL, USER_THREAD,
                "C_APPROVAL", "U1,U2", "acme|victim", records);
        withHitl.onGroupStart(groupStart("ROUND_TABLE", 2));

        withHitl.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase",
                Instant.ofEpochMilli(42_000L)));

        var blocksCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(slackApi).postBlocksMessage(eq(AUTH_TOKEN), eq("C_APPROVAL"), isNull(), blocksCaptor.capture(), anyString());
        assertFalse(blocksCaptor.getValue().toString().contains(SlackHitlSupport.ACTION_APPROVE));
        assertEquals(0, records.size());
    }

    @Test
    void onHitlPause_noApprovalChannel_noBlockMessage() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        listener.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase"));
        verify(slackApi, never()).postBlocksMessage(any(), any(), any(), anyList(), anyString());
    }

    @Test
    void onHitlPause_countsDownCompletionLatch() {
        // A HITL pause is terminal for this listener: resume runs through a different
        // listener instance, so onGroupComplete/onCancelled never arrive here. The
        // latch MUST be released or registerAgentThreadMappings() parks for the full
        // awaitCompletion timeout and leaks a virtual thread on every paused
        // expanded-mode discussion.
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        listener.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Phase 1", "sign-off", "phase"));

        assertTrue(listener.awaitCompletion(1, TimeUnit.SECONDS),
                "onHitlPause must release the completion latch so follow-up registration does not block");
    }

    @Test
    void onHitlResume_postsVerdict() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        listener.onHitlResume(new GroupConversationEventSink.HitlResumeEvent("APPROVED", "looks good", "slack:U1"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD), contains("approved"));
    }

    @Test
    void onMemberPauseSkipped_postsWarning() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        listener.onMemberPauseSkipped(new GroupConversationEventSink.MemberPauseSkippedEvent(
                "a1", "Alice", 0, "Phase 1", "gated action"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD), contains("skipped"));
    }

    // ─── Decision reached (Wave 0, F3) ───

    @Test
    void onDecisionReached_verdict_postsTypeOutcomeAndWinner() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        var decision = new DecisionRecord(DecisionType.VERDICT, "PRO wins on argument quality", "PRO",
                Map.of("PRO", 8, "CON", 5), List.of(), "debate-judgment", "Judgment", "raw text");

        listener.onDecisionReached(new GroupConversationEventSink.DecisionReachedEvent(decision));

        // ROUND_TABLE is an EXPANDED style, so this posts channel-level (null
        // thread) — verified three times against the same single invocation.
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("VERDICT"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("PRO wins on argument quality"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Winner: *PRO*"));
    }

    @Test
    void onDecisionReached_withDissents_includesDissentCount() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        var dissents = List.of(new Dissent("a1", "Alice", "I still disagree"));
        var decision = new DecisionRecord(DecisionType.AGREEMENT, "Compromise reached", null, null, dissents, "negotiation", "Bargain", null);

        listener.onDecisionReached(new GroupConversationEventSink.DecisionReachedEvent(decision));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Dissents: 1"));
    }

    @Test
    void onDecisionReached_noneType_doesNotPost() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        var decision = new DecisionRecord(DecisionType.NONE, null, null, null, List.of(), "debate-judgment", "Judgment", "unparseable text");

        listener.onDecisionReached(new GroupConversationEventSink.DecisionReachedEvent(decision));

        // Only the onGroupStart post — a NONE decision (parse-failure fallback) is
        // the producing feature's own concern, not something to surface in Slack.
        verify(slackApi, times(1)).postMessage(any(), any(), any(), any());
    }

    @Test
    void onDecisionReached_nullDecision_doesNotThrowOrPost() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));

        assertDoesNotThrow(() -> listener.onDecisionReached(new GroupConversationEventSink.DecisionReachedEvent(null)));

        verify(slackApi, times(1)).postMessage(any(), any(), any(), any());
    }

    // ─── Vote tally block (I14) ───

    @Test
    void onDecisionReached_voteWithTally_postsTheTallyBlock() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        var tally = Map.<String, Object>of(
                "totals", Map.of("Ship it", 2.0, "Hold it", 1.0),
                "validBallots", 3, "participants", 3);
        var decision = new DecisionRecord(DecisionType.VOTE, "\"Ship it\" wins.", "Ship it", tally, List.of(),
                "vote", "Ballot", null);

        listener.onDecisionReached(new GroupConversationEventSink.DecisionReachedEvent(decision));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Tally:"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Ship it — 2.0"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Ballots: 3 of 3"));
    }

    @Test
    void onDecisionReached_voteWithMalformedTally_stillPostsWithoutThrowing() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));
        var decision = new DecisionRecord(DecisionType.VOTE, "outcome", "X",
                Map.of("totals", "not-a-map"), List.of(), "vote", "Ballot", null);

        assertDoesNotThrow(() -> listener.onDecisionReached(new GroupConversationEventSink.DecisionReachedEvent(decision)));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("Winner: *X*"));
    }

    // ─── Artifact updated (I17) ───

    @Test
    void onArtifactUpdated_created_postsNameVersionAndEditor() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));

        listener.onArtifactUpdated(new GroupConversationEventSink.ArtifactUpdatedEvent(
                "art-1", "design-doc", "MARKDOWN", 1, "agent-a", "DRAFT", true));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("design-doc"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("created"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), isNull(), contains("v1"));
    }

    @Test
    void onArtifactUpdated_finalUpdate_marksFinal_inCompactThread() {
        listener.onGroupStart(groupStart("SINGLE", 1));

        listener.onArtifactUpdated(new GroupConversationEventSink.ArtifactUpdatedEvent(
                "art-1", "design-doc", "MARKDOWN", 4, "agent-b", "FINAL", false));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD), contains("FINAL"));
        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), eq(USER_THREAD), contains("updated"));
    }

    @Test
    void onArtifactUpdated_degeneratePayload_doesNotThrowOrPost() {
        listener.onGroupStart(groupStart("ROUND_TABLE", 2));

        assertDoesNotThrow(() -> listener.onArtifactUpdated(null));
        assertDoesNotThrow(() -> listener.onArtifactUpdated(new GroupConversationEventSink.ArtifactUpdatedEvent(
                null, null, null, 0, null, null, false)));

        verify(slackApi, times(1)).postMessage(any(), any(), any(), any());
    }

    // ─── mrkdwn escaping of member output ───

    @Test
    void memberContribution_withChannelBroadcast_isEscaped() {
        initExpanded();
        listener.onSpeakerComplete(speakerEvent("a0", "Agent <!here>", "Done. <!channel> look & see <https://evil|bank>", null, null));

        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(slackApi, atLeastOnce()).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), any(), texts.capture());
        for (String text : texts.getAllValues()) {
            assertFalse(text.contains("<!channel>"), text);
            assertFalse(text.contains("<!here>"), text);
            assertFalse(text.contains("<https://"), text);
        }
        assertTrue(texts.getAllValues().stream().anyMatch(t -> t.contains("&lt;!channel&gt; look &amp; see")), texts.getAllValues().toString());
    }

    @Test
    void artifactName_isEscapedOnce_notTwice() {
        initExpanded();
        listener.onArtifactUpdated(
                new GroupConversationEventSink.ArtifactUpdatedEvent("art-2", "plan <!channel> & co", "MARKDOWN", 1, "a0", "DRAFT", true));

        verify(slackApi).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), any(), contains("plan &lt;!channel&gt; &amp; co"));
    }

    @Test
    void longContribution_isSplitIntoMessagesSlackWillNotTruncate() {
        initExpanded();
        // The header's ts is what the full contribution is threaded under.
        when(slackApi.postMessage(any(), any(), any(), any())).thenReturn("1700.1");
        String response = "<b> & ".repeat(3000);
        listener.onSpeakerComplete(speakerEvent("a0", "Agent", response, null, null));

        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(slackApi, atLeast(3)).postMessage(eq(AUTH_TOKEN), eq(CHANNEL), any(), texts.capture());
        for (String text : texts.getAllValues()) {
            assertTrue(text.length() <= SlackMrkdwn.MAX_MESSAGE_LENGTH, "message of " + text.length());
        }
        assertTrue(String.join("", texts.getAllValues()).contains(SlackMrkdwn.escape(response)), "the contribution arrives whole");
    }

    @Test
    void failedChunk_stopsTheRestOfTheMessage() {
        initExpanded();
        // header delivered, then the first chunk of the contribution fails
        when(slackApi.postMessage(any(), any(), any(), any())).thenReturn("1700.1").thenReturn(null);
        listener.onSpeakerComplete(speakerEvent("a0", "Agent", "y".repeat(20_000), null, null));

        // the group-start message, the header and the one failed chunk — nothing after
        // it
        verify(slackApi, times(3)).postMessage(any(), any(), any(), any());
    }
}
