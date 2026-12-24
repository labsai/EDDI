/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.memory.ConversationMemory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ReadTime: what a turn leaves for reading documents")
class ReadTimeTest {

    private static final Duration STANDARD = Duration.ofSeconds(60);
    private static final Duration DEADLINE = Duration.ofSeconds(600);

    private static ReadTime endingIn(long seconds) {
        return new ReadTime(null, Instant.now().plusSeconds(seconds));
    }

    private static void assertAbout(long seconds, Duration actual) {
        assertTrue(actual.compareTo(Duration.ofSeconds(seconds)) <= 0 && actual.compareTo(Duration.ofSeconds(seconds - 5)) > 0,
                "about " + seconds + " s: " + actual);
    }

    @Test
    @DisplayName("a pass takes the standard 60 s, or the rest of a longer turn, and never more than the operator's deadline")
    void pass() {
        assertEquals(STANDARD, ReadTime.NO_TURN.forPass(STANDARD, DEADLINE));
        assertEquals(STANDARD, endingIn(50).forPass(STANDARD, DEADLINE), "unchanged in a turn of the default length");
        assertEquals(STANDARD, endingIn(-5).forPass(STANDARD, DEADLINE));
        assertAbout(300, endingIn(300).forPass(STANDARD, DEADLINE));
        assertEquals(DEADLINE, endingIn(3600).forPass(STANDARD, DEADLINE));
        assertEquals(Duration.ofSeconds(20), ReadTime.NO_TURN.forPass(STANDARD, Duration.ofSeconds(20)));
        assertEquals(Duration.ofSeconds(20), endingIn(300).forPass(STANDARD, Duration.ofSeconds(20)));
    }

    @Test
    @DisplayName("half of the turn is for renderings, counted once from when it was asked")
    void ofATurn() throws Exception {
        var memory = new ConversationMemory("64b7f0c2a1d3e4f5a6b7c8d9", "64b7f0c2a1d3e4f5a6b7c8e0", 1, "user-1");
        assertSame(ReadTime.NO_TURN, ReadTime.of(memory));
        assertNull(ReadTime.of(null).forRenders());
        memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() + 100_000);
        ReadTime time = ReadTime.of(memory);
        assertAbout(50, time.forRenders());
        assertAbout(100, time.forPass(STANDARD, DEADLINE));
        Duration before = time.forRenders();
        Thread.sleep(20);
        assertTrue(time.forRenders().compareTo(before) < 0, "one file's drawing leaves less for the next");
    }
}
