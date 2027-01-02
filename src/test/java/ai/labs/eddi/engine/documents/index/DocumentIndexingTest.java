/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.ConfigurationReferenceAccess;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexing.Availability;
import ai.labs.eddi.engine.documents.index.DocumentIndexing.State;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DocumentIndexing")
class DocumentIndexingTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String OWNER_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String ROOT = "65a1b2c3d4e5f60718293a4b";
    private static final String INDEX_ID = "65f0aa11bb22cc33dd44ee77";
    private static final String STRUCTURE = "structure-v1:window-pages=50";
    private static final Reference INDEX = new Reference(INDEX_ID, null);
    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    private DocumentJobService jobs;
    private IAttachmentStore store;
    private RagConfiguration config;
    private DocumentIndexing indexing;

    @BeforeEach
    void setUp() throws Exception {
        jobs = mock(DocumentJobService.class);
        store = mock(IAttachmentStore.class);
        config = new RagConfiguration();
        config.setStoreType("in-memory");
        config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        config.setDocumentIndex(true);
        indexing = new DocumentIndexing(() -> jobs, () -> store, () -> STRUCTURE, reference -> config, Optional::empty);
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of());
        // A grantee conversation reads a file another conversation owns.
        when(store.ownerOf(ROOT, CONV)).thenReturn(new OwnerRef(OwnerScope.CONVERSATION, OWNER_CONV, "owner"));
    }

    private static DocumentJob indexJob(String ownerKey, String hashOwner, DocumentJob.State state) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, ownerKey, ROOT, DocumentIndexJobs.STAGES,
                DocumentIndexJobs.configHash(STRUCTURE, INDEX, hashOwner), state, new ActingAs("owner", List.of(), null), "owner", null, null, 0,
                0, new Progress(3, List.of(), 120, 120, 0.0), null, NOW, NOW);
    }

    @Test
    @DisplayName("a READY index job for the root's current owner makes the root semantic, keyed by the ROOT's owner")
    void readyForTheRootsOwner() {
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(indexJob(OWNER_CONV, OWNER_CONV, DocumentJob.State.READY)));

        Availability availability = indexing.availability(ROOT, CONV, INDEX);

        assertEquals(State.READY, availability.state());
        assertEquals(OWNER_CONV, availability.ownerKey(), "a grantee searches under the root owner's key, never its own conversation's");
    }

    @ParameterizedTest
    @EnumSource(value = OwnerScope.class, names = {"USER", "TEAM"})
    @DisplayName("after a promotion or a team move the moved READY job no longer counts: search is lexical until a job for the new owner is ready")
    void movedJobDoesNotCount(OwnerScope library) throws Exception {
        // the job listener moved the job to the new owner; its hash still names the old
        // one
        when(store.ownerOf(ROOT, CONV)).thenReturn(new OwnerRef(library, "tenant-x", "owner"));
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(indexJob("tenant-x", OWNER_CONV, DocumentJob.State.READY)));

        Availability availability = indexing.availability(ROOT, CONV, INDEX);

        assertEquals(State.UNAVAILABLE, availability.state());
        assertTrue(availability.sentence().contains("library"), availability.sentence());
    }

    @Test
    @DisplayName("a soft-removed document is never searched semantically, even with a READY index job for its owner")
    void removedDocumentIsNotReady() throws Exception {
        when(store.ownerOf(ROOT, CONV)).thenReturn(new OwnerRef(OwnerScope.USER, "tenant-x", "owner"));
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(indexJob("tenant-x", "tenant-x", DocumentJob.State.READY)));
        assertEquals(State.READY, indexing.availability(ROOT, CONV, INDEX).state(), "before the removal");

        // What both stores answer while a library document is removed.
        when(store.ownerOf(ROOT, CONV)).thenThrow(new AttachmentNotFoundException("Attachment not found"));

        assertEquals(State.UNAVAILABLE, indexing.availability(ROOT, CONV, INDEX).state());
        assertEquals(State.UNAVAILABLE, indexing.request(ROOT, CONV, "user-1", INDEX).state());
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("a reading job (no INDEX stage) never counts as an index")
    void readingJobIsNotAnIndex() {
        DocumentJob reading = new DocumentJob("65a1b2c3d4e5f60718293a98", OwnerScope.CONVERSATION, OWNER_CONV, ROOT,
                List.of(Stage.OUTLINE, Stage.STRUCTURE), STRUCTURE, DocumentJob.State.READY, ActingAs.NOBODY, null, null, null, 0, 0,
                Progress.NONE, null, NOW, NOW);
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(reading));

        assertEquals(State.NOT_REQUESTED, indexing.availability(ROOT, CONV, INDEX).state());
    }

    @Test
    @DisplayName("a ready index whose configuration is no longer eligible is not searched")
    void ineligibleIndexIsUnavailable() {
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(indexJob(OWNER_CONV, OWNER_CONV, DocumentJob.State.READY)));
        config.setDocumentIndex(false);

        assertEquals(State.UNAVAILABLE, indexing.availability(ROOT, CONV, INDEX).state());
    }

    @Test
    @DisplayName("a request asks for the index stages for the root's owner, acting as the conversation's user")
    void requestIsForTheRootsOwner() {
        when(jobs.request(any())).thenReturn(
                new DocumentJobService.RequestResult(indexJob(OWNER_CONV, OWNER_CONV, DocumentJob.State.QUEUED), null, null));

        Availability availability = indexing.request(ROOT, CONV, "user-1", INDEX);

        ArgumentCaptor<DocumentJobService.Request> request = ArgumentCaptor.forClass(DocumentJobService.Request.class);
        verify(jobs).request(request.capture());
        assertEquals(OWNER_CONV, request.getValue().ownerKey());
        assertEquals(DocumentIndexJobs.STAGES, List.copyOf(request.getValue().stages()));
        assertEquals(DocumentIndexJobs.configHash(STRUCTURE, INDEX, OWNER_CONV), request.getValue().configHash());
        assertEquals("user-1", request.getValue().actingAs().userId());
        assertEquals(State.PENDING, availability.state());
    }

    @Test
    @DisplayName("an index job parked by the daily page limit says so, and when it continues")
    void waitsForTomorrow() {
        DocumentJob parked = indexJob(OWNER_CONV, OWNER_CONV, DocumentJob.State.QUEUED);
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(parked));
        when(jobs.waitsForDailyPages(parked)).thenReturn(true);

        Availability availability = indexing.request(ROOT, CONV, "user-1", INDEX);

        assertEquals(State.PENDING, availability.state());
        assertTrue(availability.sentence().contains("max-pages-per-user-per-day"), availability.sentence());
        assertTrue(availability.sentence().contains("continues after midnight UTC"), availability.sentence());
    }

    @Test
    @DisplayName("an index job that failed for good is reported and not re-opened by a search")
    void failedJobIsNotReopened() {
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(indexJob(OWNER_CONV, OWNER_CONV, DocumentJob.State.FAILED)));

        assertEquals(State.UNAVAILABLE, indexing.request(ROOT, CONV, "user-1", INDEX).state());
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("a search asks again only for the end it judged, and reports the index unavailable when that end is gone")
    void lostRaceIsNotPending() {
        DocumentJob judged = indexJob(OWNER_CONV, OWNER_CONV, DocumentJob.State.FAILED);
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(judged));
        when(jobs.mayRunAgain(judged)).thenReturn(true);
        when(jobs.request(any())).thenReturn(
                new DocumentJobService.RequestResult(indexJob(OWNER_CONV, OWNER_CONV, DocumentJob.State.FAILED), null, null));

        Availability availability = indexing.request(ROOT, CONV, "user-1", INDEX);

        ArgumentCaptor<DocumentJobService.Request> request = ArgumentCaptor.forClass(DocumentJobService.Request.class);
        verify(jobs).request(request.capture());
        assertEquals(judged, request.getValue().judged());
        assertEquals(State.UNAVAILABLE, availability.state());
    }

    @Test
    @DisplayName("a library owner is never requested: a job cannot read it in this version")
    void libraryOwnerIsNotRequested() {
        assertNull(indexing.requestFor(OwnerScope.USER, "tenant-x", ROOT, INDEX, ActingAs.NOBODY, null));
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("the task's index wins over the deployment's default, which applies when the task names none")
    void indexFor() {
        var withDefault = new DocumentIndexing(() -> jobs, () -> store, () -> STRUCTURE, reference -> config,
                () -> Optional.of("65f0aa11bb22cc33dd44ee88"));
        assertEquals(INDEX_ID, withDefault.indexFor(INDEX_ID, "agent-1").orElseThrow().id());
        assertEquals("65f0aa11bb22cc33dd44ee88", withDefault.indexFor(null, "agent-1").orElseThrow().id());
        assertTrue(indexing.indexFor(null, "agent-1").isEmpty());
    }

    @Test
    @DisplayName("an index the agent may not use is not used; the deployment's default needs no access")
    void indexForAgent() {
        var withDefault = new DocumentIndexing(() -> jobs, () -> store, () -> STRUCTURE, reference -> config,
                () -> Optional.of("65f0aa11bb22cc33dd44ee88"));
        withDefault.referenceAccess = mock(ConfigurationReferenceAccess.class);
        when(withDefault.referenceAccess.agentMayUse("agent-1", INDEX_ID)).thenReturn(true);

        assertEquals(INDEX_ID, withDefault.indexFor(INDEX_ID, "agent-1").orElseThrow().id());
        assertTrue(withDefault.indexFor(INDEX_ID, "agent-2").isEmpty());
        assertEquals("65f0aa11bb22cc33dd44ee88", withDefault.indexFor(null, "agent-2").orElseThrow().id());
    }
}
