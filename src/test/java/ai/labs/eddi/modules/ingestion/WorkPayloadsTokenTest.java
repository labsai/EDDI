/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("WorkPayloads stored tokens")
class WorkPayloadsTokenTest {

    private static WorkItem item(String token, Map<String, String> hints) {
        return WorkItem.upsert("doc", token, Partition.IMPLICIT, hints);
    }

    @Test
    @DisplayName("the item's own token survives the round trip, and none stays none")
    void roundTrip() {
        assertEquals("v1", WorkPayloads.itemToken(WorkPayloads.storedToken(item("v1", Map.of()), "version", 100)));
        assertNull(WorkPayloads.itemToken(WorkPayloads.storedToken(item(null, Map.of("version", "r1")), "version", 100)));
        assertEquals("legacy", WorkPayloads.itemToken("legacy"));
        assertNull(WorkPayloads.itemToken(null));
    }

    @Test
    @DisplayName("a new validator or a new segment limit is different work")
    void validatorAndLimitMakeNewWork() {
        String first = WorkPayloads.storedToken(item(null, Map.of("version", "r1")), "version", 100);
        assertNotEquals(first, WorkPayloads.storedToken(item(null, Map.of("version", "r2")), "version", 100));
        assertNotEquals(first, WorkPayloads.storedToken(item(null, Map.of("version", "r1")), "version", 150));
        assertEquals(first, WorkPayloads.storedToken(item(null, Map.of("version", "r1")), "version", 100));
    }
}
