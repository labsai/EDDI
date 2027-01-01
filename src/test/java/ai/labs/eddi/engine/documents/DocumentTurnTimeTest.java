/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.memory.ConversationMemory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DocumentTurnTime")
class DocumentTurnTimeTest {

    private static final Duration LIMIT = Duration.ofSeconds(120);

    private static ConversationMemory turnOf(long ms) {
        var memory = new ConversationMemory("64b7f0c2a1d3e4f5a6b7c8d9", "64b7f0c2a1d3e4f5a6b7c8e0", 1, "user-1");
        memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() + ms);
        return memory;
    }

    private static void assertAbout(long expectedMs, Duration actual) {
        assertTrue(actual.toMillis() <= expectedMs && actual.toMillis() > expectedMs - 2_000, "expected about " + expectedMs + ": " + actual);
    }

    @Test
    @DisplayName("half of what the turn has left, and the work's own limit when that is shorter")
    void halfOfTheTurn() {
        assertAbout(30_000, DocumentTurnTime.atMost(LIMIT, turnOf(60_000)));
        assertEquals(LIMIT, DocumentTurnTime.atMost(LIMIT, turnOf(600_000)));
        assertEquals(Duration.ZERO, DocumentTurnTime.share(turnOf(-5_000)));
    }

    @Test
    @DisplayName("the deadline a caller or an agent asked for counts when it is earlier")
    void askedDeadline() {
        var memory = turnOf(600_000);
        memory.setTurnDeadline(TurnDeadline.of(Clock.systemUTC(), System.currentTimeMillis(), 21_500, 1_500L));
        assertAbout(10_000, DocumentTurnTime.share(memory));
        var alone = new ConversationMemory("64b7f0c2a1d3e4f5a6b7c8d9", "64b7f0c2a1d3e4f5a6b7c8e0", 1, "user-1");
        alone.setTurnDeadline(TurnDeadline.of(Clock.systemUTC(), System.currentTimeMillis(), 21_500, 1_500L));
        assertAbout(10_000, DocumentTurnTime.share(alone));
    }

    @Test
    @DisplayName("nothing says how long the turn has: the work's own limit")
    void unknown() {
        assertNull(DocumentTurnTime.share(null));
        var memory = turnOf(60_000);
        memory.setTurnAbandonedAtEpochMs(0);
        assertNull(DocumentTurnTime.share(memory));
        assertEquals(LIMIT, DocumentTurnTime.atMost(LIMIT, memory));
    }
}
