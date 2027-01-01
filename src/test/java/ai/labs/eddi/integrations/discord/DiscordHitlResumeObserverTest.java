/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.engine.events.HitlPauseCommittedEvent;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordHitlResumeObserver")
class DiscordHitlResumeObserverTest {

    static final String APP = "111222333444555666";
    static final String CHANNEL = "987654321098765432";
    static final String THREAD = "444444444444444444";
    static final String USER = "discord:555555555555555555";

    private IUserConversationStore mappings;
    private ChannelTargetRouter router;
    private DiscordApiClient api;
    private DiscordHitlSupport hitl;
    private DiscordHitlResumeObserver observer;
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    void setUp() throws Exception {
        mappings = mock(IUserConversationStore.class);
        router = mock(ChannelTargetRouter.class);
        api = mock(DiscordApiClient.class);
        hitl = mock(DiscordHitlSupport.class);
        observer = new DiscordHitlResumeObserver(mappings, router, api, hitl);
        integration = new ChannelIntegrationConfiguration();
        integration.setName("dev");
        Map<String, String> pc = new HashMap<>();
        pc.put("applicationId", APP);
        pc.put("channelId", CHANNEL);
        integration.setPlatformConfig(pc);
        integration.setTargets(List.of(agentTarget("agent-1")));
        when(router.getIntegration("discord", CHANNEL)).thenReturn(Optional.of(integration));
        when(api.createMessage(any(), anyString(), anyString())).thenReturn(new DiscordResponse(200, new ObjectMapper().createObjectNode(), 0));
        mapping(USER, DiscordHitlResumeObserver.intent(APP, CHANNEL, THREAD, "agent-1"));
    }

    private static ChannelTarget agentTarget(String agentId) {
        var target = new ChannelTarget();
        target.setName("helper");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId(agentId);
        return target;
    }

    private void mapping(String userId, String intent) throws Exception {
        var mapping = new UserConversation();
        mapping.setUserId(userId);
        mapping.setIntent(intent);
        when(mappings.readUserConversationByConversationId("conv-1")).thenReturn(mapping);
    }

    private static SimpleConversationMemorySnapshot snapshot(ConversationState state, String answer) {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(state);
        var output = new ConversationOutput();
        output.put("output", List.of(answer));
        snapshot.setConversationOutputs(List.of(output));
        return snapshot;
    }

    @Test
    void intentRoundTrip() {
        var route = DiscordHitlResumeObserver.parseIntent(DiscordHitlResumeObserver.intent(APP, CHANNEL, THREAD, "agent-1"));
        assertEquals(new DiscordHitlResumeObserver.Route(APP, CHANNEL, THREAD, "agent-1"), route);
        assertNull(DiscordHitlResumeObserver.parseIntent("channel:slack:C1:agent:main"));
        assertNull(DiscordHitlResumeObserver.parseIntent("channel:discord:" + APP + ":" + CHANNEL + ":agent-1"));
        assertNull(DiscordHitlResumeObserver.parseIntent("channel:discord:x:" + CHANNEL + ":" + THREAD + ":agent-1"));
    }

    @Test
    @DisplayName("an approval that continued posts the summary and the continuation into the thread")
    void approvedPostsContinuation() throws Exception {
        observer.deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "discord:222222222222222222",
                snapshot(ConversationState.READY, "Invoice sent.")));
        var text = ArgumentCaptor.forClass(String.class);
        verify(api).createMessage(eq(integration), eq(THREAD), text.capture());
        assertTrue(text.getValue().startsWith("✅ Approved by <@222222222222222222>"), text.getValue());
        assertTrue(text.getValue().endsWith("Invoice sent."));
    }

    @Test
    @DisplayName("the outcome is posted without the answer once the agent is no longer a target of the integration")
    void agentNoLongerATarget() throws Exception {
        integration.setTargets(List.of(agentTarget("agent-2")));
        observer.deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "discord:222222222222222222",
                snapshot(ConversationState.READY, "Invoice sent.")));
        var text = ArgumentCaptor.forClass(String.class);
        verify(api).createMessage(eq(integration), eq(THREAD), text.capture());
        assertTrue(text.getValue().startsWith("✅ Approved by <@222222222222222222>"), text.getValue());
        assertFalse(text.getValue().contains("Invoice sent."), text.getValue());
    }

    @Test
    @DisplayName("an answer that starts with an underscore (italics) is the agent's, not the no-response placeholder")
    void italicAnswerIsKept() throws Exception {
        observer.deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "discord:222222222222222222",
                snapshot(ConversationState.READY, "_Invoice sent._")));
        var text = ArgumentCaptor.forClass(String.class);
        verify(api).createMessage(eq(integration), eq(THREAD), text.capture());
        assertTrue(text.getValue().endsWith("_Invoice sent._"), text.getValue());
    }

    private static final Instant PAUSED_AT = Instant.parse("2026-12-06T10:00:00Z");

    private ConversationMemorySnapshot pausedBookmark() {
        var bookmark = new ConversationMemorySnapshot();
        bookmark.setConversationState(ConversationState.AWAITING_HUMAN);
        bookmark.setHitlPausedAt(PAUSED_AT);
        when(hitl.loadBookmark("conv-1")).thenReturn(bookmark);
        return bookmark;
    }

    @Test
    @DisplayName("a resumed turn that paused again — the engine announces that as a committed pause — gets its card in the same thread")
    void aNewPauseGetsACard() throws Exception {
        var bookmark = pausedBookmark();
        observer.onPauseCommitted(new HitlPauseCommittedEvent("conv-1", HitlDecision.pauseIdOf(PAUSED_AT)));
        verify(hitl).notifyApprovers(integration, THREAD, "conv-1", "agent-1", bookmark);
        verify(api, never()).createMessage(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("both observers run under the org of the thread that fired their event, though they run on another thread")
    void observersRunUnderTheFiringOrg() throws Exception {
        var seen = new AtomicReference<Optional<OrgId>>(Optional.empty());
        when(mappings.readUserConversationByConversationId("conv-1")).thenAnswer(inv -> {
            seen.set(OrgContext.current());
            return null;
        });
        OrgId acme = OrgId.DEFAULT;
        var resumed = new AtomicReference<HitlResumeCompletedEvent>();
        var paused = new AtomicReference<HitlPauseCommittedEvent>();
        OrgContext.runAs(acme, () -> {
            resumed.set(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "discord:222222222222222222",
                    snapshot(ConversationState.READY, "ok")));
            paused.set(new HitlPauseCommittedEvent("conv-1", "p1"));
        });

        var worker = Thread.ofPlatform().start(() -> observer.onResumeCompleted(resumed.get()));
        worker.join();
        assertEquals(Optional.of(acme), seen.get(), "the resume outcome read the mapping unbound");

        seen.set(Optional.empty());
        worker = Thread.ofPlatform().start(() -> observer.onPauseCommitted(paused.get()));
        worker.join();
        assertEquals(Optional.of(acme), seen.get(), "the replacement approval card read the mapping unbound");
    }

    @Test
    @DisplayName("a committed pause that is no longer the stored one (decided meanwhile, or paused again) gets no card")
    void aStalePauseGetsNoCard() throws Exception {
        pausedBookmark();
        observer.onPauseCommitted(new HitlPauseCommittedEvent("conv-1", HitlDecision.pauseIdOf(PAUSED_AT.minusSeconds(5))));
        var settled = new ConversationMemorySnapshot();
        settled.setConversationState(ConversationState.READY);
        settled.setHitlPausedAt(PAUSED_AT);
        when(hitl.loadBookmark("conv-1")).thenReturn(settled);
        observer.onPauseCommitted(new HitlPauseCommittedEvent("conv-1", HitlDecision.pauseIdOf(PAUSED_AT)));
        verify(hitl, never()).notifyApprovers(any(), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("a committed pause of a conversation that is not a Discord user's gets no card")
    void aPauseOfAnotherOwnerGetsNoCard() throws Exception {
        pausedBookmark();
        mapping("slack:U123", DiscordHitlResumeObserver.intent(APP, CHANNEL, THREAD, "agent-1"));
        observer.onPauseCommitted(new HitlPauseCommittedEvent("conv-1", HitlDecision.pauseIdOf(PAUSED_AT)));
        verify(hitl, never()).notifyApprovers(any(), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("a settled outcome posts no card: a resume that paused again is not announced as completed")
    void aSettledOutcomePostsNoCard() throws Exception {
        // Even a completion whose snapshot reads as paused, with a paused bookmark to
        // card: the outcome is posted, and the card is the pause event's alone.
        pausedBookmark();
        observer.onResumeCompleted(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "discord:222222222222222222",
                snapshot(ConversationState.AWAITING_HUMAN, "Done.")));
        var text = ArgumentCaptor.forClass(String.class);
        verify(api).createMessage(eq(integration), eq(THREAD), text.capture());
        assertTrue(text.getValue().startsWith("✅ Approved by <@222222222222222222>"), text.getValue());
        verify(hitl, never()).notifyApprovers(any(), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("an approval whose turn produced outputs but no text posts the summary only, not a placeholder")
    void noTextContinuationIsNotPosted() throws Exception {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        var output = new ConversationOutput();
        output.put("output", List.of());
        snapshot.setConversationOutputs(List.of(output));
        observer.deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "discord:222222222222222222", snapshot));
        var text = ArgumentCaptor.forClass(String.class);
        verify(api).createMessage(eq(integration), eq(THREAD), text.capture());
        assertTrue(text.getValue().startsWith("✅ Approved by <@222222222222222222>"), text.getValue());
        assertTrue(!text.getValue().contains("\n\n"), "no continuation appended: " + text.getValue());
    }

    @Test
    void bothPlaceholdersAreRecognised() {
        assertTrue(SlackHitlSupport.producedNoText(SlackHitlSupport.NO_RESPONSE_TEXT));
        assertTrue(SlackHitlSupport.producedNoText(SlackHitlSupport.NO_TEXT_OUTPUT));
        assertTrue(!SlackHitlSupport.producedNoText("_Invoice sent._"));
        assertTrue(!SlackHitlSupport.producedNoText(null));
    }

    @Test
    @DisplayName("a rejection posts the summary only")
    void rejectedPostsSummaryOnly() throws Exception {
        observer.deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.REJECTED, "rest:someone",
                snapshot(ConversationState.READY, "should not show")));
        var text = ArgumentCaptor.forClass(String.class);
        verify(api).createMessage(eq(integration), eq(THREAD), text.capture());
        assertTrue(text.getValue().startsWith("⛔ Approval rejected"), text.getValue());
        assertTrue(text.getValue().contains("rest\\:someone"), "a non-Discord decider is escaped, not a mention");
        assertTrue(!text.getValue().contains("should not show"));
    }

    @Test
    @DisplayName("a conversation with a Discord-shaped intent but another owner gets nothing")
    void ownerMustBeDiscord() throws Exception {
        mapping("someone-else", DiscordHitlResumeObserver.intent(APP, CHANNEL, THREAD, "agent-1"));
        observer.deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, null, snapshot(ConversationState.READY, "x")));
        verify(api, never()).createMessage(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("an intent naming another application's channel gets nothing")
    void applicationMustMatch() throws Exception {
        mapping(USER, DiscordHitlResumeObserver.intent("999999999999999999", CHANNEL, THREAD, "agent-1"));
        observer.deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, null, snapshot(ConversationState.READY, "x")));
        verify(api, never()).createMessage(any(), anyString(), anyString());
    }

    @Test
    void otherChannelsAreIgnored() throws Exception {
        mapping(USER, "channel:slack:C123:agent-1:main");
        observer.deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, null, snapshot(ConversationState.READY, "x")));
        verify(api, never()).createMessage(any(), anyString(), anyString());
    }

    @Test
    void deciderRendering() {
        assertEquals("<@222222222222222222>", DiscordHitlResumeObserver.decider("discord:222222222222222222"));
        assertEquals("discord\\:x\\@y", DiscordHitlResumeObserver.decider("discord:x@y"));
    }
}
