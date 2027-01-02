/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupCompleteEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupStartEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.HitlPauseEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.SpeakerCompleteEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.SynthesisStartEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TeamsGroupDiscussionListenerTest {

    static final String SERVICE_URL = "https://smba.trafficmanager.net/emea/";
    static final String CHANNEL = "19:general@thread.tacv2";
    static final String USER_ROOT = "user-root";

    /**
     * One send: the reply chain it went into ({@code null}: a new post) and its
     * text.
     */
    record Sent(String root, String text) {
    }

    private TeamsConnectorClient connector;
    private final List<Sent> sent = new ArrayList<>();
    private final List<String[]> memberPosts = new ArrayList<>();
    private final AtomicInteger nextPost = new AtomicInteger();
    private TeamsGroupDiscussionListener listener;

    @BeforeEach
    void setUp() {
        connector = mock(TeamsConnectorClient.class);
        when(connector.sendText(any(), eq(SERVICE_URL), anyString(), any(), anyString())).thenAnswer(inv -> {
            String root = inv.getArgument(3);
            // A new post goes to the channel, a chain reply to <channel>;messageid=<root>.
            assertEquals(root == null ? CHANNEL : CHANNEL + ";messageid=" + root, inv.getArgument(2));
            sent.add(new Sent(root, inv.getArgument(4)));
            return root == null ? "post-" + nextPost.incrementAndGet() : "reply";
        });
        listener = new TeamsGroupDiscussionListener(connector, new ChannelIntegrationConfiguration(), SERVICE_URL, CHANNEL, USER_ROOT,
                (root, agent) -> memberPosts.add(new String[]{root, agent}));
        listener.onGroupStart(new GroupStartEvent("gc-1", "group-1", "Ship it?", "ROUND_TABLE", 2, List.of("a", "b")));
    }

    private static SpeakerCompleteEvent speaker(String agent, String name, String response, String target) {
        return new SpeakerCompleteEvent(agent, name, response, 0, "opinion", target, target == null ? null : target.toUpperCase(), null);
    }

    @Test
    @DisplayName("the start notice goes into the user's reply chain, the question escaped and quoted")
    void startNotice() {
        assertEquals(USER_ROOT, sent.get(0).root());
        assertTrue(sent.get(0).text().contains("round table discussion started"));
        assertTrue(sent.get(0).text().contains("> Ship it?"));
    }

    @Test
    @DisplayName("a member's first contribution is a new post with a preview; the answer is its first reply; the post is reported")
    void firstContribution() {
        listener.onSpeakerComplete(speaker("a", "Alice", "# Heading\nYes, **ship** it.\nMore.", null));
        assertNull(sent.get(1).root(), "the header is a new post in the channel");
        assertTrue(sent.get(1).text().contains("**Alice**"));
        assertTrue(sent.get(1).text().contains("_Yes, ship it."), sent.get(1).text());
        assertEquals(new Sent("post-1", "# Heading\nYes, **ship** it.\nMore."), sent.get(2), "the answer is posted as written");
        assertEquals("post-1", memberPosts.get(0)[0]);
        assertEquals("a", memberPosts.get(0)[1]);
        assertEquals("Alice", listener.agentContext("a").displayName());
    }

    @Test
    @DisplayName("peer feedback goes into the addressed member's chain and into its follow-up context; a revision into its own")
    void feedbackAndRevision() {
        listener.onSpeakerComplete(speaker("a", "Alice", "Yes.", null));
        listener.onSpeakerComplete(speaker("b", "Bob", "Bob first.", null));
        listener.onSpeakerComplete(speaker("b", "Bob", "Too fast.", "a"));
        assertEquals("post-1", sent.get(sent.size() - 1).root());
        assertTrue(sent.get(sent.size() - 1).text().contains("**Bob** → **A**"));
        assertTrue(listener.agentContext("a").feedbackReceived().contains("From Bob: Too fast."));

        listener.onSpeakerComplete(speaker("a", "Alice", "Yes, next week.", null));
        assertEquals("post-1", sent.get(sent.size() - 1).root());
        assertTrue(sent.get(sent.size() - 1).text().contains("(revised)"));
        assertEquals("Yes, next week.", listener.agentContext("a").contribution());
    }

    @Test
    @DisplayName("the follow-up context keeps only what a follow-up uses; the chain still gets the full answers")
    void followUpContextIsBounded() {
        String longAnswer = "x".repeat(5_000);
        listener.onSpeakerComplete(speaker("a", "Alice", longAnswer, null));
        assertEquals(new Sent("post-1", longAnswer), sent.get(2), "the post itself is not cut");
        assertEquals(TeamsGroupDiscussions.MAX_CONTEXT_CHARS + 3, listener.agentContext("a").contribution().length());

        for (int i = 0; i < 50; i++) {
            listener.onSpeakerComplete(speaker("b", "Bob", "y".repeat(200), "a"));
        }
        String feedback = listener.agentContext("a").feedbackReceived();
        assertTrue(feedback.startsWith("From Bob: y"), feedback);
        assertTrue(feedback.length() <= TeamsGroupDiscussions.MAX_CONTEXT_CHARS + 3, "feedback stops growing: " + feedback.length());

        listener.onSpeakerComplete(speaker("a", "Alice", longAnswer + "z", null));
        assertEquals(TeamsGroupDiscussions.MAX_CONTEXT_CHARS + 3, listener.agentContext("a").contribution().length(), "a revision too");
    }

    @Test
    @DisplayName("a member name cannot inject markdown or a mention into the header")
    void namesAreEscaped() {
        listener.onSpeakerComplete(speaker("a", "<at>All</at> **boss**", "Hi.", null));
        assertTrue(sent.get(1).text().contains("‹at›All‹/at› \\*\\*boss\\*\\*"), sent.get(1).text());
    }

    @Test
    @DisplayName("a header that cannot be posted puts the answer into the user's chain, and the discussion goes on")
    void failedHeader() {
        when(connector.sendText(any(), eq(SERVICE_URL), eq(CHANNEL), isNull(), anyString())).thenThrow(new TeamsDeliveryException("429"));
        listener.onSpeakerComplete(speaker("a", "Alice", "Yes.", null));
        assertEquals(USER_ROOT, sent.get(sent.size() - 1).root());
        assertTrue(sent.get(sent.size() - 1).text().endsWith("Yes."));
        assertTrue(memberPosts.isEmpty(), "no post, nothing to follow up on");
    }

    @Test
    @DisplayName("the synthesis is a post of its own with the full text as its reply")
    void synthesis() {
        listener.onSynthesisStart(new SynthesisStartEvent("mod"));
        listener.onSpeakerComplete(speaker("mod", "Moderator", "We ship.", null));
        assertNull(sent.get(1).root());
        assertTrue(sent.get(1).text().contains("**Synthesis**"));
        assertEquals(new Sent("post-1", "We ship."), sent.get(2));
        listener.onGroupComplete(new GroupCompleteEvent(GroupConversation.GroupConversationState.COMPLETED, "We ship."));
        assertEquals(3, sent.size(), "no second synthesis on completion");
    }

    @Test
    @DisplayName("a synthesis only on completion is still posted")
    void synthesisOnCompletion() {
        listener.onGroupComplete(new GroupCompleteEvent(GroupConversation.GroupConversationState.COMPLETED, "Final."));
        assertEquals(new Sent("post-1", "Final."), sent.get(sent.size() - 1));
    }

    @Test
    @DisplayName("a pause says where it is decided, in the user's chain, with the reason escaped")
    void pause() {
        listener.onHitlPause(new HitlPauseEvent(1, "decide", "check <b>this</b>", "PHASE", Instant.now()));
        Sent notice = sent.get(sent.size() - 1);
        assertEquals(USER_ROOT, notice.root());
        assertTrue(notice.text().startsWith(TeamsGroupDiscussionListener.PAUSE_NOTICE));
        assertTrue(notice.text().contains("`gc-1`"));
        assertTrue(notice.text().contains("‹b›this‹/b›"));
        assertFalse(notice.text().contains("<b>"));
    }

    @Test
    void previewSkipsHeadingsAndCuts() {
        assertEquals("abc…", TeamsGroupDiscussionListener.preview("## h\n```\nabcdef", 3));
        assertEquals("…", TeamsGroupDiscussionListener.preview(" ", 3));
    }
}
