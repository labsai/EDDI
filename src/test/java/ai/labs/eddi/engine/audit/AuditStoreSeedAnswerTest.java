/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The MongoDB store's answer to the ledger's seed read, from the document its
 * one query returned: {@link IAuditStore#NO_ENTRIES} only when there was none.
 */
class AuditStoreSeedAnswerTest {

    @Test
    @DisplayName("no document is NO_ENTRIES")
    void noDocumentIsNoEntries() {
        assertEquals(IAuditStore.NO_ENTRIES, AuditStore.seedAnswer(null));
    }

    @Test
    @DisplayName("a stored position is returned as it is")
    void aPositionIsReturned() {
        assertEquals(0L, AuditStore.seedAnswer(new Document("sequence", 0L)));
        assertEquals(7L, AuditStore.seedAnswer(new Document("sequence", 7)));
    }

    @Test
    @DisplayName("a legacy row without a sequence, or holding -1, is UNSEQUENCED")
    void legacyRowsAreUnsequenced() {
        assertEquals(AuditEntry.UNSEQUENCED, AuditStore.seedAnswer(new Document("conversationId", "c")));
        assertEquals(AuditEntry.UNSEQUENCED, AuditStore.seedAnswer(new Document("sequence", -1L)));
        assertEquals(AuditEntry.UNSEQUENCED, AuditStore.seedAnswer(new Document("sequence", "3")));
    }

    /**
     * A corrupt or hand-edited row holding the sentinel's own value (-2) or any
     * other negative must not read as "no rows": the ledger would re-seed at 0 and
     * re-issue positions the conversation's rows already hold.
     */
    @Test
    @DisplayName("a stored -2 or -5 is UNSEQUENCED, never NO_ENTRIES")
    void aStoredNegativeBelowMinusOneIsUnsequenced() {
        assertEquals(AuditEntry.UNSEQUENCED, AuditStore.seedAnswer(new Document("sequence", -2L)));
        assertEquals(AuditEntry.UNSEQUENCED, AuditStore.seedAnswer(new Document("sequence", -5L)));
    }
}
