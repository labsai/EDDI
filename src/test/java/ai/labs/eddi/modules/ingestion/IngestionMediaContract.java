/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.MediaCounts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a run records about media — the segments it stored, those stored without
 * their companion text, the files it skipped — through the persistence boundary
 * of MongoDB, PostgreSQL and the in-memory double alike.
 */
public interface IngestionMediaContract {

    /** A store with no state for the ids this test uses. */
    IIngestionStateStore store();

    String MEDIA_SOURCE = "media-src-1";
    String MEDIA_OTHER_SOURCE = "media-src-2";

    private String openRun(String sourceId) {
        return store().startRun(sourceId).orElseThrow(() -> new AssertionError("expected to claim a run"));
    }

    private static IngestionRun run(String runId, String sourceId, IngestionRun.Status status, MediaCounts media) {
        return new IngestionRun(runId, sourceId, status, null, Instant.now(), 2, 2, 0, 0, 0, 3, 0.0, null, 1,
                "COMPLETED", IngestionRun.Trigger.MANUAL, 0, null, null, 0, media);
    }

    @Test
    @DisplayName("a finished run keeps its media counts, and a run without media reads as none")
    default void finishedRunKeepsMediaCounts() {
        String run = openRun(MEDIA_SOURCE);
        store().finishRun(run(run, MEDIA_SOURCE, IngestionRun.Status.COMPLETED, new MediaCounts(2, 1, 1, 1, 3, 2)));
        String plain = openRun(MEDIA_OTHER_SOURCE);
        store().finishRun(new IngestionRun(plain, MEDIA_OTHER_SOURCE, IngestionRun.Status.COMPLETED, null,
                Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));

        assertEquals(new MediaCounts(2, 1, 1, 1, 3, 2), store().listRuns(MEDIA_SOURCE, 1).get(0).media());
        assertEquals(MediaCounts.NONE, store().listRuns(MEDIA_OTHER_SOURCE, 1).get(0).media());
    }

    @Test
    @DisplayName("progress written while a run works carries its media counts so far")
    default void progressCarriesMediaCounts() {
        String run = openRun(MEDIA_SOURCE);
        store().reportProgress(run(run, MEDIA_SOURCE, IngestionRun.Status.RUNNING, new MediaCounts(5, 0, 2, 1, 6, 4)));

        IngestionRun active = store().activeRun(MEDIA_SOURCE).orElseThrow();
        assertEquals(new MediaCounts(5, 0, 2, 1, 6, 4), active.media());
    }

    @Test
    @DisplayName("a reaped run keeps the media counts it had reported: those calls were paid for")
    default void reapedRunKeepsMediaCounts() {
        String run = openRun(MEDIA_SOURCE);
        store().reportProgress(run(run, MEDIA_SOURCE, IngestionRun.Status.RUNNING, new MediaCounts(5, 0, 2, 1, 6, 4)));

        assertEquals(1, store().reapStaleRuns(MEDIA_SOURCE, Instant.now().plusSeconds(60)));

        assertEquals(new MediaCounts(5, 0, 2, 1, 6, 4), store().listRuns(MEDIA_SOURCE, 1).get(0).media());
    }
}
