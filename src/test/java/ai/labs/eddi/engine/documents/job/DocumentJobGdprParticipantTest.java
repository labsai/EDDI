/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.gdpr.UserDataExport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;

@DisplayName("DocumentJobGdprParticipant")
class DocumentJobGdprParticipantTest {

    static final String USER = "user-erased";

    InMemoryDocumentJobStore store;
    DocumentJobGdprParticipant participant;

    @BeforeEach
    void setUp() {
        store = new InMemoryDocumentJobStore();
        participant = new DocumentJobGdprParticipant(store);
    }

    DocumentJob job(String root, ActingAs actingAs, String requestedBy) {
        return store.create(DocumentJob.queued(OwnerScope.CONVERSATION, "conv-" + root, root, List.of(Stage.OUTLINE), "cfg", actingAs,
                requestedBy, Instant.now()));
    }

    @Test
    @DisplayName("names: documentJobs for both SPIs")
    void names() {
        assertEquals("documentJobs", participant.name());
        assertEquals("documentJobs", participant.erasureStepName());
    }

    @Test
    @DisplayName("the early stop cancels the user's queued and running jobs, and a runner's next write fails")
    void stopCancelsInFlight() {
        DocumentJob queued = job("r1", new ActingAs(USER, List.of(), null), USER);
        DocumentJob running = job("r2", new ActingAs(USER, List.of(), null), USER);
        DocumentJob claimed = store.claim(running.id(), "node", Instant.now()).orElseThrow();
        DocumentJob other = job("r3", new ActingAs("someone", List.of(), null), "someone");

        assertEquals(2, participant.stopInFlightWork(USER));
        assertEquals(State.CANCELLED, store.read(queued.id()).orElseThrow().state());
        assertEquals(State.CANCELLED, store.read(running.id()).orElseThrow().state());
        assertFalse(store.heartbeat(running.id(), "node", claimed.claims(), Progress.NONE, Instant.now()));
        assertEquals(State.QUEUED, store.read(other.id()).orElseThrow().state());
        assertEquals(0, participant.stopInFlightWork(null));
    }

    @Test
    @DisplayName("erase leaves zero rows for the user — acting as or requested by — and returns the count")
    void eraseDeletesEverything() {
        job("r1", new ActingAs(USER, List.of("team:x"), null), USER);
        job("r2", new ActingAs("admin", List.of(), null), USER);
        DocumentJob running = job("r3", new ActingAs(USER, List.of(), null), null);
        store.claim(running.id(), "node", Instant.now());
        DocumentJob other = job("r4", new ActingAs("someone", List.of(), null), "someone");

        assertEquals(3L, participant.erase(USER));
        assertTrue(store.findByUser(USER, 10).isEmpty());
        assertTrue(store.read(other.id()).isPresent());
        assertEquals(0L, participant.erase(""));
    }

    @Test
    @DisplayName("erase cancels before it deletes")
    void eraseCancelsFirst() {
        IDocumentJobStore mocked = mock(IDocumentJobStore.class);
        new DocumentJobGdprParticipant(mocked).erase(USER);
        var order = inOrder(mocked);
        order.verify(mocked).cancelByUser(USER);
        order.verify(mocked).deleteByUser(USER);
    }

    @Test
    @DisplayName("export lists state, stages and timestamps, never references or owner keys")
    @SuppressWarnings("unchecked")
    void exportCarriesNoRefs() {
        DocumentJob job = job("65a1b2c3d4e5f6a7b8c9d0e1", new ActingAs(USER, List.of("team:x"), "t1"), USER);
        Map<String, Object> section = (Map<String, Object>) participant.export(USER);
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) section.get("jobs");
        assertEquals(1, jobs.size());
        Map<String, Object> row = jobs.get(0);
        assertEquals("QUEUED", row.get("state"));
        assertEquals(List.of("OUTLINE"), row.get("stages"));
        assertEquals(List.of("team:x"), row.get("teams"));
        assertEquals(job.createdAt().toString(), row.get("createdAt"));
        assertFalse(row.toString().contains("65a1b2c3d4e5f6a7b8c9d0e1"), "no storage reference");
        assertFalse(row.toString().contains("conv-"), "no owner key");
        assertEquals(false, section.get(UserDataExport.SECTION_TRUNCATED));
        assertNull(participant.export("nobody"));
        assertNull(participant.export(null));
    }

    @Test
    @DisplayName("the user's daily page counts are exported and erased with the jobs")
    @SuppressWarnings("unchecked")
    void pageCounts() {
        LocalDate day = LocalDate.of(2026, 12, 5);
        store.chargePages(USER, day, 50, 1_000);
        store.chargePages("someone", day, 50, 1_000);

        Map<String, Object> section = (Map<String, Object>) participant.export(USER);
        assertEquals(Map.of("2026-12-05", 50L), section.get("pagesProcessedPerDay"));
        assertEquals(List.of(), section.get("jobs"));

        assertEquals(1L, participant.erase(USER));
        assertEquals(0L, store.pagesCharged(USER, day));
        assertEquals(50L, store.pagesCharged("someone", day));
        assertNull(participant.export(USER));
    }
}
