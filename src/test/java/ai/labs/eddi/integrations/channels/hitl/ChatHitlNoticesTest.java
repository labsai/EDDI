/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels.hitl;

import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices.ApprovalCard;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices.CardOutcome;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices.CardVerdict;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices.NoActionsReason;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices.PauseState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The contract every chat adapter's HITL support relies on. A change here
 * changes Slack, Teams and Discord at once.
 */
class ChatHitlNoticesTest {

    static final Instant PAUSED_AT = Instant.ofEpochMilli(1_700_000_000_123L);

    static ConversationMemorySnapshot bookmark(Instant pausedAt, String reason) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setHitlPausedAt(pausedAt);
        snapshot.setHitlPauseReason(reason);
        return snapshot;
    }

    @Nested
    class Texts {

        @Test
        @DisplayName("the pause notice carries the reason through the adapter's own quoting")
        void pauseNotice() {
            assertEquals(ChatHitlNotices.PAUSE_NOTICE, ChatHitlNotices.pauseNotice(null, r -> fail("no reason to quote")));
            assertEquals(ChatHitlNotices.PAUSE_NOTICE, ChatHitlNotices.pauseNotice(bookmark(PAUSED_AT, " "), r -> fail("blank reason")));
            assertEquals(ChatHitlNotices.PAUSE_NOTICE + "[<x>]", ChatHitlNotices.pauseNotice(bookmark(PAUSED_AT, "<x>"), r -> "[" + r + "]"));
        }

        @Test
        void timeoutInfo() {
            assertNull(ChatHitlNotices.timeoutInfo(null, "PT1H"));
            assertNull(ChatHitlNotices.timeoutInfo(" ", "PT1H"));
            assertEquals("APPROVE", ChatHitlNotices.timeoutInfo("APPROVE", null));
            assertEquals("APPROVE (PT1H)", ChatHitlNotices.timeoutInfo("APPROVE", "PT1H"));
            var snapshot = bookmark(PAUSED_AT, null);
            snapshot.setHitlTimeoutPolicy(HitlTimeoutPolicy.values()[0]);
            snapshot.setHitlApprovalTimeout("PT5M");
            assertEquals(HitlTimeoutPolicy.values()[0].name() + " (PT5M)", ChatHitlNotices.timeoutInfo(snapshot));
            assertNull(ChatHitlNotices.timeoutInfo((ConversationMemorySnapshot) null));
        }

        @Test
        @DisplayName("the decision summary names a human through the adapter, an automated decider as is")
        void decisionSummary() {
            assertEquals("✅ Approved by @u — continuing.", ChatHitlNotices.decisionSummary(HitlVerdict.APPROVED, "x:u", false, d -> "@u"));
            assertEquals("⛔ Approval rejected by @u — the paused action was not performed.",
                    ChatHitlNotices.decisionSummary(HitlVerdict.REJECTED, "x:u", false, d -> "@u"));
            assertEquals("⛔ The pending approval was cancelled or expired (system:timeout) — the paused action was not performed.",
                    ChatHitlNotices.decisionSummary(null, "system:timeout", false, d -> fail("automated deciders are not mentioned")));
            assertEquals("⚠️ Approval processed by @u — but the continuation failed. Please check the agent configuration or logs.",
                    ChatHitlNotices.decisionSummary(HitlVerdict.APPROVED, "x:u", true, d -> "@u"));
            assertEquals("✅ Approved — continuing.", ChatHitlNotices.decisionSummary(HitlVerdict.APPROVED, null, false, d -> "@u"));
        }

        @Test
        void cardIdsAreUniqueAndSafeInActionValues() {
            String a = ChatHitlNotices.newCardId();
            assertEquals(22, a.length());
            assertTrue(a.matches("[A-Za-z0-9_-]+"));
            assertNotEquals(a, ChatHitlNotices.newCardId());
            assertEquals("1700000000123", ChatHitlNotices.pauseEpochOf(PAUSED_AT));
            assertEquals(ChatHitlNotices.UNKNOWN_PAUSE, ChatHitlNotices.pauseEpochOf(null));
        }
    }

    @Nested
    class PlanApprovalCard {

        private final List<String> recorded = new ArrayList<>();

        private ChatHitlNotices.CardRecorder recorder(boolean result) {
            return (cardId, pauseEpoch) -> {
                recorded.add(cardId + "@" + pauseEpoch);
                return result;
            };
        }

        @Test
        @DisplayName("no approval target: nothing posted, nothing recorded")
        void noTarget() {
            var plan = ChatHitlNotices.planApprovalCard(" ", true, true, bookmark(PAUSED_AT, "r"), recorder(true));
            assertEquals(CardOutcome.NO_TARGET, plan.outcome());
            assertFalse(plan.post());
            assertTrue(recorded.isEmpty());
        }

        @Test
        @DisplayName("the card is recorded for its pause before posting, and gets actions with approvers")
        void recordedWithActions() {
            var plan = ChatHitlNotices.planApprovalCard("C1", true, true, bookmark(PAUSED_AT, "because"), recorder(true));
            assertTrue(plan.post());
            assertTrue(plan.withActions());
            assertTrue(plan.recorded());
            assertEquals(NoActionsReason.NONE, plan.noActionsReason());
            assertEquals(List.of(plan.cardId() + "@1700000000123"), recorded);
            assertEquals("because", plan.pauseReason());
        }

        @Test
        @DisplayName("without approvers the card is still recorded (one per pause) but has no actions")
        void noApprovers() {
            var plan = ChatHitlNotices.planApprovalCard("C1", false, true, bookmark(PAUSED_AT, null), recorder(true));
            assertTrue(plan.post());
            assertFalse(plan.withActions());
            assertTrue(plan.recorded());
            assertEquals(NoActionsReason.NO_APPROVERS, plan.noActionsReason());
            assertEquals(1, recorded.size());
        }

        @Test
        @DisplayName("a pause already carded is not posted again")
        void alreadyPosted() {
            var plan = ChatHitlNotices.planApprovalCard("C1", true, true, bookmark(PAUSED_AT, null), recorder(false));
            assertEquals(CardOutcome.ALREADY_POSTED, plan.outcome());
            assertFalse(plan.post());
        }

        @Test
        @DisplayName("a failed record posts a notification only: no record, no actions")
        void recordFailed() {
            var plan = ChatHitlNotices.planApprovalCard("C1", true, true, bookmark(PAUSED_AT, null), (c, p) -> {
                throw new IllegalStateException("down");
            });
            assertTrue(plan.post());
            assertFalse(plan.withActions());
            assertFalse(plan.recorded());
            assertEquals(NoActionsReason.RECORD_FAILED, plan.noActionsReason());
        }

        @Test
        @DisplayName("an unknown pause gets neither actions nor a record; approvers see why")
        void unknownPause() {
            var plan = ChatHitlNotices.planApprovalCard("C1", true, true, bookmark(null, null), recorder(true));
            assertTrue(plan.post());
            assertFalse(plan.withActions());
            assertFalse(plan.recorded());
            assertEquals(NoActionsReason.UNKNOWN_PAUSE, plan.noActionsReason());
            assertEquals(ChatHitlNotices.UNKNOWN_PAUSE_NOTE, plan.note());
            assertTrue(recorded.isEmpty());
            var withoutApprovers = ChatHitlNotices.planApprovalCard("C1", false, true, null, recorder(true));
            assertNull(withoutApprovers.note());
            assertEquals(NoActionsReason.NO_APPROVERS, withoutApprovers.noActionsReason());
        }

        @Test
        @DisplayName("an unbindable integration name gets no actions and no record")
        void unbindable() {
            var plan = ChatHitlNotices.planApprovalCard("C1", true, false, bookmark(PAUSED_AT, null), recorder(true));
            assertTrue(plan.post());
            assertFalse(plan.withActions());
            assertEquals(NoActionsReason.UNBINDABLE_INTEGRATION, plan.noActionsReason());
            assertTrue(recorded.isEmpty());
        }
    }

    @Nested
    class CheckCard {

        record Card(String cardId, String pauseEpoch) implements ApprovalCard {
            @Override
            public boolean matchesCard(String presented) {
                return ApprovalCard.cardIdsMatch(cardId, presented);
            }

            @Override
            public boolean matchesPause(Instant pausedAt) {
                return ApprovalCard.pauseEpochMatches(pauseEpoch, pausedAt);
            }
        }

        private final Card card = new Card("card-1", ChatHitlNotices.pauseEpochOf(PAUSED_AT));

        @Test
        @DisplayName("the right card for the current pause is accepted, bound to that pause")
        void accepted() {
            var check = ChatHitlNotices.checkCard("card-1", () -> List.of(card), () -> PauseState.pausedSince(PAUSED_AT));
            assertTrue(check.accepted());
            assertEquals(HitlDecision.pauseIdOf(PAUSED_AT), check.pauseId());
        }

        @Test
        void refusals() {
            assertEquals(CardVerdict.NOT_BOUND, ChatHitlNotices.checkCard(null, () -> fail("not read"), () -> fail("not read")).verdict());
            assertEquals(CardVerdict.RECORDS_UNREADABLE, ChatHitlNotices.checkCard("card-1", () -> {
                throw new IllegalStateException("down");
            }, () -> fail("not read")).verdict());
            assertEquals(CardVerdict.NO_CARD_POSTED, ChatHitlNotices.checkCard("card-1", List::of, () -> fail("not read")).verdict());
            assertEquals(CardVerdict.UNKNOWN_CARD,
                    ChatHitlNotices.checkCard("card-2", () -> List.of(card), () -> fail("not read")).verdict());
            assertEquals(CardVerdict.PAUSE_UNREADABLE,
                    ChatHitlNotices.checkCard("card-1", () -> List.of(card), () -> PauseState.UNREADABLE).verdict());
            var notPaused = ChatHitlNotices.checkCard("card-1", () -> List.of(card), () -> PauseState.NOT_PAUSED);
            assertEquals(CardVerdict.NOT_PAUSED, notPaused.verdict());
            assertTrue(notPaused.cardIsStale());
            var earlier = ChatHitlNotices.checkCard("card-1", () -> List.of(card), () -> PauseState.pausedSince(PAUSED_AT.plusSeconds(1)));
            assertEquals(CardVerdict.EARLIER_PAUSE, earlier.verdict());
            assertTrue(earlier.cardIsStale());
            assertNull(earlier.pauseId());
        }

        @Test
        @DisplayName("an unknown-pause record and a missing id never match")
        void neverMatch() {
            assertFalse(new Card("card-1", ChatHitlNotices.UNKNOWN_PAUSE).matchesPause(PAUSED_AT));
            assertFalse(new Card(null, "1").matchesCard(null));
            assertFalse(new Card("", "1").matchesCard(""));
            assertFalse(card.matchesPause(null));
        }
    }
}
