/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrgCollisionExceptionTest {

    /**
     * The import service and others put an exception's message in the response, so
     * the message must not say that the key exists in another org.
     */
    @Test
    void theRefusedRecordIsInTheLogAndNotInTheMessage() {
        List<String> logged = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord entry) {
                logged.add(entry.getLevel() + " " + entry.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        // logging.properties turns ai.labs.eddi OFF for plain unit tests
        Logger logger = Logger.getLogger(OrgCollisionException.class.getName());
        Level previous = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        OrgCollisionException refused;
        try {
            refused = OrgCollisionException.refused("resource 0123 of agents\nforged line");
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }

        assertEquals("the record could not be written", refused.getMessage());
        assertNull(refused.getCause());
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().contains("[SECURITY]"), logged.toString());
        assertTrue(logged.getFirst().contains("resource 0123 of agents"), logged.toString());
        assertFalse(logged.getFirst().contains("\n"), "the log line is sanitized: " + logged);
    }

    /**
     * EDDI catches {@code IllegalStateException} in many places and carries on.
     */
    @Test
    void itIsNoIllegalStateException() {
        Throwable refused = OrgCollisionException.refused("x");

        assertInstanceOf(OrgSecurityException.class, refused);
        assertFalse(refused instanceof IllegalStateException);
    }
}
