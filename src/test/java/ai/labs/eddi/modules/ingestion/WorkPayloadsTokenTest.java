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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    @DisplayName("only work queued under a compared key counts as queued for media")
    void comparedKey() {
        WorkItem item = item("v1", Map.of());
        assertFalse(WorkPayloads.hasComparedKey(WorkPayloads.storedToken(item, "version", 100)));
        assertTrue(WorkPayloads.hasComparedKey(WorkPayloads.storedToken(item, "v1|media:abc|def", "version", 100)));
        assertFalse(WorkPayloads.hasComparedKey("legacy"));
        assertFalse(WorkPayloads.hasComparedKey(null));
    }

    @Test
    @DisplayName("a queued media withdrawal still says it is one after the round trip; a plain deletion does not")
    void mediaWithdrawalSurvivesTheQueue() {
        for (WorkItem item : new WorkItem[]{WorkItem.withdrawMedia("img", Partition.IMPLICIT, "image", null),
                WorkItem.delete("img", Partition.IMPLICIT)}) {
            WorkItem back = WorkPayloads.decode(new IngestionWorkQueue.WorkClaim("img", 1, IngestionWorkQueue.DELETE_TOKEN,
                    WorkPayloads.encode(item), 0, false));
            assertEquals(WorkItem.Action.DELETE, back.action());
            assertEquals(item.hints(), back.hints());
        }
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
