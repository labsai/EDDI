/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.spend;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.DaySpend;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link IDocumentSpendStore} contract, run against a real database by each
 * implementation's {@code *IT} (and against the in-memory double by
 * {@code InMemoryDocumentSpendStoreTest}). Every test uses subjects of its own,
 * so the tests do not need an empty store.
 */
public interface DocumentSpendStoreContract {

    /**
     * A UTC epoch day (2100-01-01) far enough ahead that no bucket a test writes,
     * even {@code TODAY - 100} with its retention, has an {@code expiresAt} in the
     * past: MongoDB's TTL monitor would otherwise delete rows in the middle of a
     * test.
     */
    long TODAY = 47_482L;

    IDocumentSpendStore store();

    static String fresh(String prefix) {
        return prefix + UUID.randomUUID();
    }

    @Test
    @DisplayName("charges add up per (kind, subject, day) and each counts one call")
    default void chargesAddUp() {
        String user = fresh("user-");
        store().add(SubjectKind.USER, user, TODAY, 0.25, TODAY - 34);
        DaySpend after = store().add(SubjectKind.USER, user, TODAY, 0.5, TODAY - 34);
        assertEquals(0.75, after.spentUsd(), 1e-12);
        assertEquals(2L, after.calls());
        assertEquals(TODAY, after.epochDay());
        assertEquals(0.75, store().spent(SubjectKind.USER, user, TODAY), 1e-12);
        assertEquals(0.0, store().spent(SubjectKind.USER, user, TODAY - 1), "another day is another bucket");
        assertEquals(0.0, store().spent(SubjectKind.TEAM, user, TODAY), "another kind is another bucket");
        assertEquals(0.0, store().spent(SubjectKind.USER, fresh("user-"), TODAY), "no bucket reads as 0");
    }

    @Test
    @DisplayName("a charge posted again under its id changes nothing, in that bucket only")
    default void aChargeIdCountsOnce() {
        String user = fresh("user-");
        String id = UUID.randomUUID().toString();
        store().add(SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);
        assertTrue(store().addOnce(id, SubjectKind.USER, user, TODAY, 0.25, TODAY - 34).added());
        var again = store().addOnce(id, SubjectKind.USER, user, TODAY, 0.25, TODAY - 34);
        assertFalse(again.added());
        assertEquals(1.25, again.after().spentUsd(), 1e-12);
        assertEquals(2L, again.after().calls());
        assertEquals(1.25, store().spent(SubjectKind.USER, user, TODAY), 1e-12);
        assertTrue(store().addOnce(id, SubjectKind.TEAM, user, TODAY, 0.25, TODAY - 34).added(), "another counter takes the same id");
    }

    @Test
    @DisplayName("a charge that creates its bucket is remembered too")
    default void theFirstChargeCountsOnce() {
        String user = fresh("user-");
        String id = UUID.randomUUID().toString();
        assertTrue(store().addOnce(id, SubjectKind.USER, user, TODAY, 0.25, TODAY - 34).added());
        assertFalse(store().addOnce(id, SubjectKind.USER, user, TODAY, 0.25, TODAY - 34).added());
        assertEquals(0.25, store().spent(SubjectKind.USER, user, TODAY), 1e-12);
    }

    @Test
    @DisplayName("an unpriced or invalid amount adds no dollars but still counts the call")
    default void unpricedCountsTheCall() {
        String user = fresh("user-");
        store().add(SubjectKind.USER, user, TODAY, 0.0, TODAY - 34);
        store().add(SubjectKind.USER, user, TODAY, Double.NaN, TODAY - 34);
        DaySpend after = store().add(SubjectKind.USER, user, TODAY, -5.0, TODAY - 34);
        assertEquals(0.0, after.spentUsd(), 1e-12);
        assertEquals(3L, after.calls());
    }

    @Test
    @DisplayName("concurrent charges for one bucket add up exactly (atomic increments)")
    default void concurrentChargesAddUpExactly() throws Exception {
        String user = fresh("user-");
        String team = fresh("team:");
        int threads = 8;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        // 0.25 is exact in binary, so the sum must be exact too
                        store().add(SubjectKind.USER, user, TODAY, 0.25, TODAY - 34);
                        store().add(SubjectKind.TEAM, team, TODAY, 0.25, TODAY - 34);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        double expected = threads * perThread * 0.25;
        assertEquals(expected, store().spent(SubjectKind.USER, user, TODAY), 0.0);
        assertEquals(expected, store().spent(SubjectKind.TEAM, team, TODAY), 0.0);
        DaySpend bucket = store().findBySubject(SubjectKind.USER, user, 10).getFirst();
        assertEquals((long) threads * perThread, bucket.calls(), "no lost increment");
    }

    @Test
    @DisplayName("a write deletes the same subject's buckets before the oldest retained day")
    default void retentionOnWrite() {
        String user = fresh("user-");
        String other = fresh("user-");
        store().add(SubjectKind.USER, user, TODAY - 40, 1.0, TODAY - 40 - 34);
        store().add(SubjectKind.USER, user, TODAY - 34, 1.0, TODAY - 34 - 34);
        store().add(SubjectKind.USER, other, TODAY - 40, 1.0, TODAY - 40 - 34);

        store().add(SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);

        assertEquals(0.0, store().spent(SubjectKind.USER, user, TODAY - 40), "older than the retention: gone");
        assertEquals(1.0, store().spent(SubjectKind.USER, user, TODAY - 34), 1e-12, "the oldest retained day stays");
        assertEquals(1.0, store().spent(SubjectKind.USER, user, TODAY), 1e-12);
        assertEquals(1.0, store().spent(SubjectKind.USER, other, TODAY - 40), 1e-12,
                "another subject's old bucket is left to the sweep, not deleted by this write");
    }

    @Test
    @DisplayName("a repeated posting applies the retention, too")
    default void retentionOnARepeatedPosting() {
        String user = fresh("user-");
        String charge = fresh("charge-");
        store().add(SubjectKind.USER, user, TODAY - 34, 1.0, TODAY - 34);
        store().addOnce(charge, SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);

        assertFalse(store().addOnce(charge, SubjectKind.USER, user, TODAY, 1.0, TODAY - 33).added());

        assertEquals(0.0, store().spent(SubjectKind.USER, user, TODAY - 34), "older than the retention: gone");
        assertEquals(1.0, store().spent(SubjectKind.USER, user, TODAY), 1e-12);
    }

    @Test
    @DisplayName("taking back a charge a bucket never took does nothing")
    default void takingBackAnUnknownChargeDoesNothing() {
        String user = fresh("user-");
        store().add(SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);

        store().removeUserCharge(fresh("charge-"), TODAY, 1.0);

        assertEquals(1.0, store().spent(SubjectKind.USER, user, TODAY), 1e-12);
    }

    @Test
    @DisplayName("deleteBefore removes every subject's expired buckets and keeps the rest")
    default void deleteBeforeSweepsAllSubjects() {
        String a = fresh("user-");
        String b = fresh("team:");
        store().add(SubjectKind.USER, a, TODAY - 100, 1.0, TODAY - 134);
        store().add(SubjectKind.TEAM, b, TODAY - 100, 1.0, TODAY - 134);
        store().add(SubjectKind.TEAM, b, TODAY, 1.0, TODAY - 134);

        assertTrue(store().deleteBefore(TODAY - 34) >= 2);

        assertEquals(0.0, store().spent(SubjectKind.USER, a, TODAY - 100));
        assertEquals(0.0, store().spent(SubjectKind.TEAM, b, TODAY - 100));
        assertEquals(1.0, store().spent(SubjectKind.TEAM, b, TODAY), 1e-12);
    }

    @Test
    @DisplayName("findBySubject returns the subject's buckets newest first, at most max")
    default void findBySubjectNewestFirst() {
        String user = fresh("user-");
        store().add(SubjectKind.USER, user, TODAY - 2, 1.0, TODAY - 36);
        store().add(SubjectKind.USER, user, TODAY, 3.0, TODAY - 34);
        store().add(SubjectKind.USER, user, TODAY - 1, 2.0, TODAY - 35);
        store().add(SubjectKind.TEAM, user, TODAY, 9.0, TODAY - 34);

        List<DaySpend> all = store().findBySubject(SubjectKind.USER, user, 10);
        assertEquals(List.of(TODAY, TODAY - 1, TODAY - 2), all.stream().map(DaySpend::epochDay).toList());
        assertEquals(3.0, all.getFirst().spentUsd(), 1e-12);
        assertEquals(SubjectKind.USER, all.getFirst().kind());
        assertEquals(user, all.getFirst().subject());
        assertEquals(2, store().findBySubject(SubjectKind.USER, user, 2).size());
        // "at most max": none for 0 or less, on every store (MongoDB's limit(0) means
        // no limit)
        assertTrue(store().findBySubject(SubjectKind.USER, user, 0).isEmpty());
        assertTrue(store().findBySubject(SubjectKind.USER, user, -1).isEmpty());
    }

    @Test
    @DisplayName("taking a charge back undoes that one alone, once, and removes a bucket left without charges")
    default void takesOneChargeBack() throws Exception {
        String user = fresh("user-");
        String first = fresh("charge-");
        String second = fresh("charge-");
        store().addOnce(first, SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);
        store().addOnce(second, SubjectKind.USER, user, TODAY, 2.0, TODAY - 34);
        store().addOnce(first, SubjectKind.TEAM, user, TODAY, 1.0, TODAY - 34);

        store().removeUserCharge(first, TODAY, 1.0);
        store().removeUserCharge(first, TODAY, 1.0);

        assertEquals(2.0, store().spent(SubjectKind.USER, user, TODAY), 1e-12);
        assertEquals(1, store().findBySubject(SubjectKind.USER, user, 1).getFirst().calls());
        assertTrue(store().addOnce(first, SubjectKind.USER, user, TODAY, 1.0, TODAY - 34).added(), "can be posted again");
        store().removeUserCharge(first, TODAY, 1.0);
        store().removeUserCharge(second, TODAY, 2.0);
        assertTrue(store().findBySubject(SubjectKind.USER, user, 1).isEmpty());
        assertEquals(1.0, store().spent(SubjectKind.TEAM, user, TODAY), 1e-12, "a team's charge is not a user's");
    }

    @Test
    @DisplayName("a charge posted again after a thousand others in its bucket still counts once")
    default void aBucketNeverForgetsACharge() {
        String user = fresh("user-");
        String first = fresh("charge-");
        store().addOnce(first, SubjectKind.USER, user, TODAY, 0.25, TODAY - 34);
        for (int i = 0; i < 1_000; i++) {
            store().addOnce(fresh("charge-"), SubjectKind.USER, user, TODAY, 0.25, TODAY - 34);
        }

        assertFalse(store().addOnce(first, SubjectKind.USER, user, TODAY, 0.25, TODAY - 34).added());

        DaySpend day = store().findBySubject(SubjectKind.USER, user, 1).getFirst();
        assertEquals(1_001 * 0.25, day.spentUsd(), 0.0);
        assertEquals(1_001L, day.calls());
    }

    @Test
    @DisplayName("a bucket's charge ids are deleted with it, by whichever deletion")
    default void idsGoWithTheBucket() {
        String user = fresh("user-");
        String charge = fresh("charge-");
        long old = TODAY - 90;
        store().addOnce(charge, SubjectKind.USER, user, old, 1.0, old - 34);
        store().deleteBySubject(SubjectKind.USER, user);
        assertTrue(store().addOnce(charge, SubjectKind.USER, user, old, 1.0, old - 34).added(), "after deleteBySubject");
        assertEquals(1.0, store().spent(SubjectKind.USER, user, old), 1e-12);

        store().deleteBefore(old + 1);
        assertTrue(store().addOnce(charge, SubjectKind.USER, user, old, 1.0, old - 34).added(), "after deleteBefore");

        store().add(SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);
        assertTrue(store().addOnce(charge, SubjectKind.USER, user, old, 1.0, old - 34).added(), "after the retention of a write");
        assertFalse(store().addOnce(charge, SubjectKind.USER, user, old, 1.0, old - 34).added());
    }

    @Test
    @DisplayName("an amount that was added as 0 is taken back as 0")
    default void takesAnInvalidAmountBackAsZero() {
        String user = fresh("user-");
        store().addOnce(fresh("charge-"), SubjectKind.USER, user, TODAY, 2.0, TODAY - 34);
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -5.0}) {
            String charge = fresh("charge-");
            store().addOnce(charge, SubjectKind.USER, user, TODAY, invalid, TODAY - 34);
            store().removeUserCharge(charge, TODAY, invalid);
        }
        DaySpend day = store().findBySubject(SubjectKind.USER, user, 1).getFirst();
        assertEquals(2.0, day.spentUsd(), 1e-12);
        assertEquals(1L, day.calls());
    }

    @Test
    @DisplayName("taking a user's charge back leaves a document's bucket alone, even one whose calls were all given back")
    default void documentBucketsSurviveATakenBackCharge() {
        String root = fresh("6560a1b2c3d4e5f6a7ba");
        String user = fresh("user-");
        String charge = fresh("charge-");
        store().add(SubjectKind.DOCUMENT, root, TODAY, 0.5, TODAY - 34);
        store().removeCall(SubjectKind.DOCUMENT, root, TODAY);
        store().addOnce(charge, SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);

        store().removeUserCharge(charge, TODAY, 1.0);

        assertTrue(store().findBySubject(SubjectKind.USER, user, 1).isEmpty());
        DaySpend document = store().findBySubject(SubjectKind.DOCUMENT, root, 1).getFirst();
        assertEquals(0L, document.calls());
        assertEquals(1L, store().add(SubjectKind.DOCUMENT, root, TODAY, 0.0, TODAY - 34).calls(), "and it goes on counting");
    }

    @Test
    @DisplayName("a document bucket counts calls per day, apart from user and team buckets of the same subject, and survives a user's erasure")
    default void documentBucketsCountCalls() throws Exception {
        String root = fresh("6560a1b2c3d4e5f6a7b8");
        store().add(SubjectKind.DOCUMENT, root, TODAY, 0.0, TODAY - 34);
        DaySpend after = store().add(SubjectKind.DOCUMENT, root, TODAY, 0.0, TODAY - 34);
        store().add(SubjectKind.USER, root, TODAY, 1.0, TODAY - 34);

        assertEquals(2L, after.calls());
        assertEquals(SubjectKind.DOCUMENT, after.kind());
        List<DaySpend> found = store().findBySubject(SubjectKind.DOCUMENT, root, 1);
        assertEquals(1, found.size());
        assertEquals(2L, found.getFirst().calls());
        assertEquals(TODAY, found.getFirst().epochDay());
        assertEquals(SubjectKind.DOCUMENT, found.getFirst().kind(), "read back as a document bucket");

        new DocumentSpendGdprParticipant(store()).erase(root);

        assertEquals(2L, store().findBySubject(SubjectKind.DOCUMENT, root, 1).getFirst().calls(), "not a user's personal data");
    }

    @Test
    @DisplayName("erasing a user removes every bucket of that user and nothing else; team buckets stay")
    default void erasureRemovesTheUsersBuckets() throws Exception {
        String user = fresh("user-");
        String other = fresh("user-");
        String team = fresh("team:");
        store().add(SubjectKind.USER, user, TODAY - 1, 1.0, TODAY - 35);
        store().add(SubjectKind.USER, user, TODAY, 2.0, TODAY - 34);
        store().add(SubjectKind.USER, other, TODAY, 4.0, TODAY - 34);
        store().add(SubjectKind.TEAM, team, TODAY, 3.0, TODAY - 34);
        // a team whose space id happens to equal the user id is still a team bucket
        store().add(SubjectKind.TEAM, user, TODAY, 5.0, TODAY - 34);

        var participant = new DocumentSpendGdprParticipant(store());
        @SuppressWarnings("unchecked")
        Map<String, Object> exported = (Map<String, Object>) participant.export(user);
        assertEquals(2, ((List<?>) exported.get("days")).size());

        assertEquals(2L, participant.erase(user));

        assertTrue(store().findBySubject(SubjectKind.USER, user, 10).isEmpty(), "zero rows for the user");
        assertNull(participant.export(user));
        assertEquals(4.0, store().spent(SubjectKind.USER, other, TODAY), 1e-12);
        assertEquals(3.0, store().spent(SubjectKind.TEAM, team, TODAY), 1e-12);
        assertEquals(5.0, store().spent(SubjectKind.TEAM, user, TODAY), 1e-12);
        assertEquals(0L, participant.erase(user), "a second erasure finds nothing");
    }

    @Test
    @DisplayName("a counted call can be given back, never below zero, and its dollars stay")
    default void removeCall() throws Exception {
        String root = fresh("6560a1b2c3d4e5f6a7b9");
        store().removeCall(SubjectKind.DOCUMENT, root, TODAY);
        store().add(SubjectKind.DOCUMENT, root, TODAY, 0.5, TODAY - 34);

        store().removeCall(SubjectKind.DOCUMENT, root, TODAY);
        store().removeCall(SubjectKind.DOCUMENT, root, TODAY);

        DaySpend day = store().findBySubject(SubjectKind.DOCUMENT, root, 1).getFirst();
        assertEquals(0L, day.calls());
        assertEquals(0.5, day.spentUsd());
    }
}
