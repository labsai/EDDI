/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionRecord;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.configs.groups.model.GroupConversation.DiscussionOutcome;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.CancelledEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.DecisionReachedEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupCompleteEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupErrorEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupStartEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.HitlPauseEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.HumanInputRequestedEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.PhaseStartEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.SpeakerCompleteEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DiscordGroupThreadListener")
class DiscordGroupThreadListenerTest {

    private final List<String> posted = new ArrayList<>();
    private final DiscordGroupThreadListener listener = new DiscordGroupThreadListener(posted::add, null);

    private static SpeakerCompleteEvent speaker(String name, String response, String target, String outcome) {
        return new SpeakerCompleteEvent("agent-1", name, response, 0, "Opinions", "agent-2", target, outcome);
    }

    @Test
    @DisplayName("each contribution is a message headed by the member's name; the synthesis ends the run")
    void streamsContributionsAndSynthesis() throws Exception {
        listener.onGroupStart(new GroupStartEvent("gc-1", "g", "q", "ROUND_TABLE", 2, List.of("a", "b")));
        listener.onPhaseStart(new PhaseStartEvent(0, "Opinions", "OPINION", "all"));
        listener.onSpeakerComplete(speaker("Ada", "I think so.", null, null));
        listener.onSpeakerComplete(speaker("Bob", "I disagree.", "Ada", null));
        assertNull(listener.awaitStop(Duration.ZERO));
        listener.onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, "We agree to differ."));

        assertEquals("gc-1", listener.groupConversationId());
        assertEquals(List.of("🧑‍🤝‍🧑 Group discussion (ROUND TABLE) with 2 members.", "**Opinions**", "**Ada**\nI think so.",
                "**Bob** → Ada\nI disagree.", "**Synthesis**\nWe agree to differ."), posted);
        assertEquals("completed", listener.awaitStop(Duration.ZERO));
    }

    @Test
    void timedOutAndSkippedMembersAreNamed() {
        listener.onSpeakerComplete(speaker("Ada", null, null, SpeakerCompleteEvent.OUTCOME_TIMEOUT));
        listener.onSpeakerComplete(speaker("Bob", "", null, SpeakerCompleteEvent.OUTCOME_SKIPPED));
        listener.onSpeakerComplete(speaker("Cy", " ", null, null));
        assertEquals(List.of("_Ada did not answer (timed out)._", "_Bob did not answer (skipped)._"), posted);
    }

    @Test
    @DisplayName("a failure posts a generic notice, never the error text")
    void failureIsGeneric() throws Exception {
        listener.onGroupError(new GroupErrorEvent("NullPointerException in GroupLifecycleOps line 42"));
        assertEquals(List.of(DiscordGroupThreadListener.FAILED_NOTICE), posted);
        assertEquals("failed", listener.awaitStop(Duration.ZERO));
    }

    @Test
    @DisplayName("a failure reported twice by the service is posted once")
    void failureIsPostedOnce() {
        listener.onGroupError(new GroupErrorEvent("x"));
        listener.onGroupError(new GroupErrorEvent("x"));
        assertEquals(List.of(DiscordGroupThreadListener.FAILED_NOTICE), posted);
    }

    @Test
    void cancellationStops() throws Exception {
        listener.onCancelled(new CancelledEvent("user", "x"));
        assertEquals(List.of(DiscordGroupThreadListener.CANCELLED_NOTICE), posted);
        assertEquals("cancelled", listener.awaitStop(Duration.ZERO));
    }

    @Test
    @DisplayName("a pause and a human turn go through the pause notices and stop the run")
    void pausesGoThroughTheNotices() throws Exception {
        List<String> seen = new ArrayList<>();
        var notices = new DiscordGroupPauseNotices() {
            @Override
            public void groupPaused(String id, HitlPauseEvent event, Poster thread) {
                seen.add("paused " + id + " " + event.phaseName());
                thread.post("card");
            }

            @Override
            public void humanInputRequested(String id, HumanInputRequestedEvent event, Poster thread) {
                seen.add("human " + event.displayName());
            }
        };
        var withNotices = new DiscordGroupThreadListener(posted::add, notices);
        withNotices.onGroupStart(new GroupStartEvent("gc-9", "g", "q", null, 1, List.of()));
        withNotices.onHitlPause(new HitlPauseEvent(1, "Decide", "review", "PHASE", Instant.EPOCH, null));
        assertEquals("paused", withNotices.awaitStop(Duration.ZERO));
        withNotices.onHumanInputRequested(new HumanInputRequestedEvent("m", "Dana", 1, "Decide"));
        assertEquals(List.of("paused gc-9 Decide", "human Dana"), seen);
        assertTrue(posted.contains("card"));
        assertEquals("paused", withNotices.awaitStop(Duration.ZERO), "the first stop reason is kept");
    }

    @Test
    @DisplayName("the plain notices name the phase and the member, with their labels flattened")
    void plainNotices() {
        listener.onHitlPause(new HitlPauseEvent(1, "Final\n@everyone", "r", "PHASE", Instant.EPOCH, null));
        listener.onHumanInputRequested(new HumanInputRequestedEvent("m", "<@123> Dana", 1, "x"));
        assertTrue(posted.get(0).contains("(phase Final everyone)"), posted.get(0));
        assertEquals(DiscordGroupPauseNotices.HUMAN_INPUT_NOTICE, posted.get(1), "the display name may be a principal id: not posted");
    }

    @Test
    @DisplayName("a message that cannot be posted does not stop the listener")
    void postingFailureIsContained() throws Exception {
        var failing = new DiscordGroupThreadListener(text -> {
            throw new DiscordDeliveryException("down");
        }, null);
        failing.onSpeakerComplete(speaker("Ada", "x", null, null));
        failing.onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, "y"));
        assertEquals("completed", failing.awaitStop(Duration.ZERO));
    }

    @Test
    @DisplayName("an answered round without a synthesis (unanimous negotiation) posts the decision")
    void theDecisionIsTheAnswerWhenThereIsNoSynthesis() throws Exception {
        listener.onDecisionReached(
                new DecisionReachedEvent(
                        new DecisionRecord(DecisionType.AGREEMENT, "Ship on Friday.", null, null, null, "negotiation", "Negotiate", null)));
        listener.onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, null, DiscussionOutcome.ANSWERED, null));
        assertEquals(List.of("**Decision**\nShip on Friday."), posted);
        assertEquals("completed", listener.awaitStop(Duration.ZERO));
    }

    @Test
    void aRoundWithoutAnswerSaysHowItEnded() throws Exception {
        listener.onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, null, DiscussionOutcome.NO_ANSWER, "timeout"));
        assertEquals(List.of(DiscordGroupThreadListener.NO_ANSWER_NOTICE), posted);
        assertEquals("no_answer", listener.awaitStop(Duration.ZERO));
    }

    @Test
    void aFailedRoundOfACompletedDiscussionIsReportedOnce() throws Exception {
        listener.onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, null, DiscussionOutcome.FAILED, "x"));
        assertEquals(List.of(DiscordGroupThreadListener.FAILED_NOTICE), posted);
        assertEquals("failed", listener.awaitStop(Duration.ZERO));
    }

    @Test
    @DisplayName("a failed continuation does not post the earlier round's synthesis as its answer")
    void aFailedContinuationDoesNotPostTheOldSynthesis() throws Exception {
        listener.onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, "the old answer", DiscussionOutcome.FAILED, "x"));
        assertEquals(List.of(DiscordGroupThreadListener.FAILED_NOTICE), posted);
        assertEquals("failed", listener.awaitStop(Duration.ZERO));
    }

    @Test
    @DisplayName("a human-input request on a fresh listener stops it with human_input")
    void humanInputStopsAFreshListener() throws Exception {
        var fresh = new DiscordGroupThreadListener(text -> {
        }, DiscordGroupPauseNotices.PLAIN);
        fresh.onGroupStart(new GroupStartEvent("gc-10", "g", "q", null, 1, List.of()));
        fresh.onHumanInputRequested(new HumanInputRequestedEvent("m", "Dana", 1, "Decide"));
        assertEquals("human_input", fresh.awaitStop(Duration.ZERO));
    }

    @Test
    void aFailureAlreadyReportedByOnGroupErrorIsNotRepeated() throws Exception {
        listener.onGroupError(new GroupErrorEvent("boom"));
        listener.onGroupComplete(new GroupCompleteEvent(GroupConversationState.FAILED, null, DiscussionOutcome.FAILED, "x"));
        assertEquals(List.of(DiscordGroupThreadListener.FAILED_NOTICE), posted);
    }

    @Test
    void labelsAreFlattened() {
        assertEquals("a b", DiscordGroupThreadListener.plain("a\n**b**"));
        assertEquals("", DiscordGroupThreadListener.plain(null));
        assertEquals(80, DiscordGroupThreadListener.plain("x".repeat(200)).length());
        assertFalse(DiscordGroupThreadListener.plain("# heading").contains("#"));
        // an emoji straddling the cut is dropped whole, never left as a lone high
        // surrogate
        String label = DiscordGroupThreadListener.plain("a".repeat(78) + "\uD83D\uDE00" + "bbb");
        assertTrue(label.length() <= 80);
        assertFalse(Character.isHighSurrogate(label.charAt(label.length() - 2)), label);
    }
}
