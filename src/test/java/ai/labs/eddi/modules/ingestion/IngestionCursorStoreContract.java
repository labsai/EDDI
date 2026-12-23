/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PartitionCursor;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PurgeOutcome;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.StateGeneration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cursor half of the {@link IIngestionStateStore} contract, run against
 * MongoDB, PostgreSQL and the in-memory double alike.
 *
 * <p>
 * Its own interface rather than more methods on
 * {@link IngestionStateStoreContract}, so the two grow without colliding.
 */
public interface IngestionCursorStoreContract {

    /** A store with no state for the ids this test uses. */
    IIngestionStateStore store();

    String CURSOR_SOURCE = "cursor-src-1";
    String CURSOR_OTHER_SOURCE = "cursor-src-2";
    String PARTITION = "b!drive.id$1";
    String OTHER_PARTITION = "b!drive.id$2";

    private String claim(String sourceId) {
        return store().startRun(sourceId).orElseThrow(() -> new AssertionError("expected to claim a run"));
    }

    private void close(String runId, String sourceId) {
        store().finishRun(new IngestionRun(runId, sourceId, IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
    }

    private Optional<PartitionCursor> cursorOf(String sourceId, String partitionId) {
        return store().cursors(sourceId).stream().filter(c -> c.partitionId().equals(partitionId)).findFirst();
    }

    @Test
    @DisplayName("cursors: none until one is stored")
    default void noCursorUntilStored() {
        assertTrue(store().cursors(CURSOR_SOURCE).isEmpty());
    }

    @Test
    @DisplayName("cursors: stored per partition and replaced in place, with awkward ids intact")
    default void storedPerPartitionAndReplaced() {
        String run = claim(CURSOR_SOURCE);
        Instant listingStarted = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        // A cursor that starts with "$" and ids with "." and "$" are exactly what a
        // field path or a field name would mangle.
        assertTrue(store().saveCursor(CURSOR_SOURCE, PARTITION, "$first.page", listingStarted, run));
        assertTrue(store().saveCursor(CURSOR_SOURCE, OTHER_PARTITION, "other", listingStarted, run));
        assertTrue(store().saveCursor(CURSOR_SOURCE, PARTITION, "{\"v\":1,\"deltaLink\":\"x\"}",
                listingStarted, run));

        List<PartitionCursor> cursors = store().cursors(CURSOR_SOURCE);
        assertEquals(2, cursors.size(), "one row per partition, the second save replacing the first");
        PartitionCursor cursor = cursorOf(CURSOR_SOURCE, PARTITION).orElseThrow();
        assertEquals("{\"v\":1,\"deltaLink\":\"x\"}", cursor.cursor());
        assertEquals(listingStarted.toEpochMilli(), cursor.listingStartedAt().toEpochMilli());
        assertEquals("other", cursorOf(CURSOR_SOURCE, OTHER_PARTITION).orElseThrow().cursor());
        assertTrue(store().cursors(CURSOR_OTHER_SOURCE).isEmpty(), "cursors are scoped per source");
    }

    @Test
    @DisplayName("cursors: a reaped run cannot store one, not even the first")
    default void reapedRunCannotStoreACursor() {
        // Unlike a document row, a cursor written by a run nobody owns has no benign
        // direction: it moves the change feed past work the fence discarded.
        String stale = store().startRun(CURSOR_SOURCE, Instant.now().minusSeconds(1)).orElseThrow();
        assertEquals(1, store().reapStaleRuns(CURSOR_SOURCE, Instant.now()));

        assertFalse(store().saveCursor(CURSOR_SOURCE, PARTITION, "stale", Instant.now(), stale));
        assertTrue(store().cursors(CURSOR_SOURCE).isEmpty());

        String replacement = claim(CURSOR_SOURCE);
        assertFalse(store().saveCursor(CURSOR_SOURCE, PARTITION, "stale", Instant.now(), stale));
        assertTrue(store().saveCursor(CURSOR_SOURCE, PARTITION, "live", Instant.now(), replacement));
        assertEquals("live", cursorOf(CURSOR_SOURCE, PARTITION).orElseThrow().cursor());
    }

    @Test
    @DisplayName("cursors: a finished run cannot move one")
    default void finishedRunCannotStoreACursor() {
        String run = claim(CURSOR_SOURCE);
        assertTrue(store().saveCursor(CURSOR_SOURCE, PARTITION, "kept", Instant.now(), run));
        close(run, CURSOR_SOURCE);

        assertFalse(store().saveCursor(CURSOR_SOURCE, PARTITION, "late", Instant.now(), run));
        assertEquals("kept", cursorOf(CURSOR_SOURCE, PARTITION).orElseThrow().cursor());
    }

    @Test
    @DisplayName("cursors: a run of another source cannot store one here")
    default void runOfAnotherSourceCannotStoreACursor() {
        claim(CURSOR_SOURCE);
        String other = claim(CURSOR_OTHER_SOURCE);

        assertFalse(store().saveCursor(CURSOR_SOURCE, PARTITION, "wrong source", Instant.now(), other));
        assertTrue(store().cursors(CURSOR_SOURCE).isEmpty());
    }

    @Test
    @DisplayName("cursors: one longer than the limit is refused")
    default void overLongCursorIsRefused() {
        String run = claim(CURSOR_SOURCE);
        String tooLong = "x".repeat(IIngestionStateStore.MAX_CURSOR_LENGTH + 1);

        assertFalse(store().saveCursor(CURSOR_SOURCE, PARTITION, tooLong, Instant.now(), run));
        assertTrue(store().saveCursor(CURSOR_SOURCE, PARTITION, "x".repeat(IIngestionStateStore.MAX_CURSOR_LENGTH),
                Instant.now(), run));
    }

    @Test
    @DisplayName("cursors: clearing one partition leaves the others")
    default void clearOnePartition() {
        String run = claim(CURSOR_SOURCE);
        store().saveCursor(CURSOR_SOURCE, PARTITION, "a", Instant.now(), run);
        store().saveCursor(CURSOR_SOURCE, OTHER_PARTITION, "b", Instant.now(), run);

        store().clearCursor(CURSOR_SOURCE, PARTITION);

        assertTrue(cursorOf(CURSOR_SOURCE, PARTITION).isEmpty());
        assertEquals("b", cursorOf(CURSOR_SOURCE, OTHER_PARTITION).orElseThrow().cursor());
    }

    @Test
    @DisplayName("cursors: cleared by clearCursors, invalidateContent and purgeSource")
    default void clearedByEverythingThatForgetsState() {
        String run = claim(CURSOR_SOURCE);
        store().saveCursor(CURSOR_SOURCE, PARTITION, "a", Instant.now(), run);
        store().clearCursors(CURSOR_SOURCE);
        assertTrue(store().cursors(CURSOR_SOURCE).isEmpty(), "clearCursors");

        store().saveCursor(CURSOR_SOURCE, PARTITION, "a", Instant.now(), run);
        // A store rebuild invalidates content; a change feed resuming afterwards would
        // re-embed only the changes into a store that has lost the rest.
        store().invalidateContent(CURSOR_SOURCE);
        assertTrue(store().cursors(CURSOR_SOURCE).isEmpty(), "invalidateContent");

        store().saveCursor(CURSOR_SOURCE, PARTITION, "a", Instant.now(), run);
        String otherRun = claim(CURSOR_OTHER_SOURCE);
        store().saveCursor(CURSOR_OTHER_SOURCE, PARTITION, "kept", Instant.now(), otherRun);
        store().purgeSource(CURSOR_SOURCE);
        assertTrue(store().cursors(CURSOR_SOURCE).isEmpty(), "purgeSource");
        assertEquals(1, store().cursors(CURSOR_OTHER_SOURCE).size(), "a purge must not touch another source");
    }

    @Test
    @DisplayName("cursors: a fenced clear takes them only while the run owns the source")
    default void fencedClearNeedsTheRun() {
        String first = claim(CURSOR_SOURCE);
        store().saveCursor(CURSOR_SOURCE, PARTITION, "a", Instant.now(), first);
        close(first, CURSOR_SOURCE);
        String second = claim(CURSOR_SOURCE);
        store().saveCursor(CURSOR_SOURCE, PARTITION, "b", Instant.now(), second);

        assertFalse(store().clearCursorsOwnedBy(CURSOR_SOURCE, first), "a closed run clears nothing");
        assertEquals("b", cursorOf(CURSOR_SOURCE, PARTITION).orElseThrow().cursor());

        assertTrue(store().clearCursorsOwnedBy(CURSOR_SOURCE, second));
        assertTrue(store().cursors(CURSOR_SOURCE).isEmpty());
        close(second, CURSOR_SOURCE);
    }

    @Test
    @DisplayName("cursors: a fenced clear of one partition needs the run that owns the source")
    default void fencedPartitionClearNeedsTheRun() {
        String first = claim(CURSOR_SOURCE);
        close(first, CURSOR_SOURCE);
        String second = claim(CURSOR_SOURCE);
        store().saveCursor(CURSOR_SOURCE, PARTITION, "a", Instant.now(), second);
        store().saveCursor(CURSOR_SOURCE, OTHER_PARTITION, "other", Instant.now(), second);

        assertFalse(store().clearCursorOwnedBy(CURSOR_SOURCE, PARTITION, first), "a closed run clears nothing");
        assertEquals("a", cursorOf(CURSOR_SOURCE, PARTITION).orElseThrow().cursor());

        assertTrue(store().clearCursorOwnedBy(CURSOR_SOURCE, PARTITION, second));
        assertTrue(cursorOf(CURSOR_SOURCE, PARTITION).isEmpty());
        assertEquals("other", cursorOf(CURSOR_SOURCE, OTHER_PARTITION).orElseThrow().cursor());
        close(second, CURSOR_SOURCE);
    }

    @Test
    @DisplayName("cursors: cleared by a generation purge, with the state they vouched for")
    default void clearedByAGenerationPurge() {
        String run = claim(CURSOR_SOURCE);
        store().recordStateGeneration(CURSOR_SOURCE, new StateGeneration("gen-1", "sha256:a"));
        assertTrue(store().saveCursor(CURSOR_SOURCE, PARTITION, "a", Instant.now(), run));
        close(run, CURSOR_SOURCE);
        String otherRun = claim(CURSOR_OTHER_SOURCE);
        store().saveCursor(CURSOR_OTHER_SOURCE, PARTITION, "kept", Instant.now(), otherRun);

        String purge = claim(CURSOR_SOURCE);
        assertEquals(PurgeOutcome.PURGED, store().purgeSourceGeneration(CURSOR_SOURCE, "gen-1", purge));

        // Kept, the next run would resume a change feed over a source whose documents
        // were just forgotten, and never list what came before the cursor.
        assertTrue(store().cursors(CURSOR_SOURCE).isEmpty());
        assertEquals(1, store().cursors(CURSOR_OTHER_SOURCE).size(), "a purge must not touch another source");
    }

    @Test
    @DisplayName("spend: added per source and month, zero for a month with none")
    default void spendAccumulatesPerSourceAndMonth() {
        YearMonth december = YearMonth.of(2026, 12);
        assertEquals(0.0, store().monthlySpend(CURSOR_SOURCE, december));

        store().addSpend(CURSOR_SOURCE, december, 0.25);
        store().addSpend(CURSOR_SOURCE, december, 0.5);
        store().addSpend(CURSOR_SOURCE, december.plusMonths(1), 1.0);
        store().addSpend(CURSOR_OTHER_SOURCE, december, 2.0);

        assertEquals(0.75, store().monthlySpend(CURSOR_SOURCE, december), 1e-9);
        assertEquals(1.0, store().monthlySpend(CURSOR_SOURCE, december.plusMonths(1)), 1e-9);
        assertEquals(2.0, store().monthlySpend(CURSOR_OTHER_SOURCE, december), 1e-9);
    }

    @Test
    @DisplayName("spend: ignores nothing-spent and nonsense amounts")
    default void spendIgnoresNonPositiveAmounts() {
        YearMonth december = YearMonth.of(2026, 12);
        store().addSpend(CURSOR_SOURCE, december, 0.0);
        store().addSpend(CURSOR_SOURCE, december, -5.0);
        store().addSpend(CURSOR_SOURCE, december, Double.NaN);
        store().addSpend(CURSOR_SOURCE, december, Double.POSITIVE_INFINITY);
        assertEquals(0.0, store().monthlySpend(CURSOR_SOURCE, december));
    }

    @Test
    @DisplayName("spend: survives a purge, so purging and re-ingesting cannot reset the monthly ceiling")
    default void spendSurvivesPurge() {
        YearMonth december = YearMonth.of(2026, 12);
        store().addSpend(CURSOR_SOURCE, december, 3.0);

        store().purgeSource(CURSOR_SOURCE);
        store().invalidateContent(CURSOR_SOURCE);

        assertEquals(3.0, store().monthlySpend(CURSOR_SOURCE, december), 1e-9);
    }

    @Test
    @DisplayName("cursors: a source's first run can store one after a purge")
    default void firstRunAfterPurgeCanStoreACursor() {
        // The purge deletes the source row that carries the fence on MongoDB; the
        // next claim must recreate it, or no cursor is ever stored again.
        String first = claim(CURSOR_SOURCE);
        close(first, CURSOR_SOURCE);
        store().purgeSource(CURSOR_SOURCE);

        String next = claim(CURSOR_SOURCE);
        assertTrue(store().saveCursor(CURSOR_SOURCE, PARTITION, "fresh", Instant.now(), next));
    }
}
