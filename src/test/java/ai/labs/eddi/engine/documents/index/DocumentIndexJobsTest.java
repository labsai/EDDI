/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DocumentIndexJobs")
class DocumentIndexJobsTest {

    private static final String STRUCTURE = "structure-v1:window-pages=50";

    @Test
    @DisplayName("the hash names the index, with or without a version, and fits a job's hash")
    void roundTrip() {
        Reference current = new Reference("65f0aa11bb22cc33dd44ee77", null);
        Reference pinned = new Reference("65f0aa11bb22cc33dd44ee77", 3);
        String hash = DocumentIndexJobs.configHash(STRUCTURE, current, "64b7f0c2a1d3e4f5a6b7c8d9");

        assertEquals(current, DocumentIndexJobs.indexOf(hash).orElseThrow());
        assertEquals(pinned, DocumentIndexJobs.indexOf(DocumentIndexJobs.configHash(STRUCTURE, pinned, "o")).orElseThrow());
        assertTrue(hash.startsWith(STRUCTURE), hash);
        assertTrue(hash.length() <= DocumentJob.MAX_CONFIG_HASH_LENGTH, hash);
        assertTrue(DocumentIndexJobs.configHash(STRUCTURE, new Reference("0f8fad5b-d9cb-469f-a165-70867728950e", 12), "x")
                .length() <= DocumentJob.MAX_CONFIG_HASH_LENGTH);
    }

    @Test
    @DisplayName("a different owner gives a different hash, so a job moved to a new owner no longer matches")
    void ownerIsPartOfTheHash() {
        Reference index = new Reference("65f0aa11bb22cc33dd44ee77", null);
        assertNotEquals(DocumentIndexJobs.configHash(STRUCTURE, index, "conversation-a"),
                DocumentIndexJobs.configHash(STRUCTURE, index, "tenant-b"));
    }

    @Test
    @DisplayName("a reading job's hash names no index")
    void readingHashNamesNoIndex() {
        assertTrue(DocumentIndexJobs.indexOf(STRUCTURE).isEmpty());
        assertTrue(DocumentIndexJobs.indexOf(null).isEmpty());
    }
}
