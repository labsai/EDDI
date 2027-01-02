/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.secrets.ResolvedCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

/**
 * The failure texts kept outside the log — a schedule's fire log, a dead letter
 * — are scrubbed of resolved credentials as the log is.
 */
class RedactedFailureTextTest {

    private static final String VALUE = "opaque" + "7Qz".repeat(6);
    /** A secret of somebody else, resolved on this node. */
    private static final String OTHER = "guessed" + "8Kv".repeat(6);

    @BeforeEach
    void setUp() {
        var credentials = new ResolvedCredentials();
        credentials.activate();
        credentials.record(List.of(VALUE));
        credentials.rememberConfigured(OTHER, null);
    }

    @AfterEach
    void tearDown() {
        ResolvedCredentials.deactivate();
    }

    @Test
    @DisplayName("a schedule's fire log")
    void fireLog() {
        var executor = mock(ScheduleFireExecutor.class, CALLS_REAL_METHODS);

        assertEquals("IllegalStateException: rejected <REDACTED>", executor.failureMessage(new IllegalStateException("rejected " + VALUE)));
        assertEquals("IllegalStateException: no " + OTHER, executor.failureMessage(new IllegalStateException("no " + OTHER)),
                "an editor reads this: it must not confirm a guess of another secret");
        assertEquals("IllegalStateException: null", executor.failureMessage(new IllegalStateException()), "as before");
    }

    @Test
    @DisplayName("a dead letter")
    void deadLetter() {
        assertEquals("rejected <REDACTED>",
                AbstractQueuedConversationCoordinator.deadLetterError(new IllegalStateException("rejected " + VALUE), "fallback"));
        assertEquals("no <REDACTED>",
                AbstractQueuedConversationCoordinator.deadLetterError(new IllegalStateException("no " + OTHER), "fallback"),
                "only administrators read dead letters");
        assertEquals("fallback", AbstractQueuedConversationCoordinator.deadLetterError(new IllegalStateException(), "fallback"));
    }
}
