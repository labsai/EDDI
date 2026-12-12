/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.engine.health.IHealthOutcomeStore.PendingMark;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The MongoDB pending-mark trim racing another writer, against a real MongoDB
 * (Testcontainers): another writer acts between a trim round's read and its
 * delete ({@link MongoHealthOutcomeStore#afterTrimRead}), where MongoDB holds
 * nothing off.
 */
@DisplayName("MongoHealthOutcomeStore — the pending-mark trim racing another writer (MongoDB)")
class MongoHealthOutcomeStoreTrimIT extends MongoTestBase {

    private static final Instant T0 = Instant.parse("2026-11-10T10:00:00Z");

    private MongoHealthOutcomeStore store;

    @BeforeEach
    void setUp() {
        dropCollections(MongoHealthOutcomeStore.COLLECTION, MongoHealthOutcomeStore.STATE_COLLECTION, MongoHealthOutcomeStore.PENDING_COLLECTION);
        store = new MongoHealthOutcomeStore(getDatabase());
        Map<String, Instant> marks = new LinkedHashMap<>();
        for (int i = 0; i < 10; i++) {
            marks.put("c" + i, T0.plusSeconds(i));
        }
        store.savePendingMarks(marks);
    }

    private List<String> left() {
        return store.pendingMarks(20).stream().map(PendingMark::conversationId).toList();
    }

    @Test
    @DisplayName("a newest mark removed by another writer during a round shortens the trim instead of costing another newest mark")
    void aMarkRemovedMeanwhileIsNotOneTooMany() {
        AtomicBoolean once = new AtomicBoolean();
        store.afterTrimRead(() -> {
            if (once.compareAndSet(false, true)) {
                // A conversation delete takes the newest mark between the read and the delete.
                store.deleteByConversationId("c9");
            }
        });

        long removed = store.trimPendingMarks(2, null);

        assertEquals(List.of("c7", "c8"), left(), "exactly the bound is left: the newest two of what remains");
        assertEquals(7, removed);
    }

    @Test
    @DisplayName("a mark kept again during a round is not removed by it, and the trim still ends at the bound")
    void aMarkKeptAgainMeanwhileStays() {
        AtomicBoolean once = new AtomicBoolean();
        store.afterTrimRead(() -> {
            if (once.compareAndSet(false, true)) {
                // c0 was selected (the oldest); a shutdown keeps it again, later.
                store.savePendingMarks(Map.of("c0", T0.plusSeconds(100)));
            }
        });

        store.trimPendingMarks(2, null);

        assertEquals(List.of("c9", "c0"), left());
    }

    @Test
    @DisplayName("a second trim and a replay's removal wait for the removal lease: a concurrent trim removes nothing, a replay leaves "
            + "its marks, and the bound is kept exactly")
    void removalsTakeTurns() {
        MongoHealthOutcomeStore otherNode = new MongoHealthOutcomeStore(getDatabase());
        long[] concurrent = {-1};
        AtomicBoolean once = new AtomicBoolean();
        store.afterTrimRead(() -> {
            if (once.compareAndSet(false, true)) {
                // Another shutdown trims, and a pass replays the newest marks, during the
                // first round.
                concurrent[0] = otherNode.trimPendingMarks(2, Duration.ofMillis(300));
                otherNode.deletePendingMarks(otherNode.pendingMarks(20).subList(7, 10));
            }
        });

        store.trimPendingMarks(2, null);

        assertEquals(0, concurrent[0], "the concurrent trim did not get the lease");
        assertEquals(List.of("c8", "c9"), left(), "exactly the newest two are left");
        otherNode.deletePendingMarks(otherNode.pendingMarks(20));
        assertEquals(List.of(), left(), "once the lease is free, a replay's removal goes through");
    }
}
