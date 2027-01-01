/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.rest;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.rest.RestAttachmentUpload.StructureResponse;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code GET
 * /conversations/{conversationId}/attachments/{storageRef}/structure}
 * (WP-4.4a): owner, grantee, stranger and another user; a non-reader gets the
 * same 404 as a missing file, and the response carries no storage reference.
 */
class RestAttachmentStructureTest {

    private static final String OWNER_CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String GRANTEE_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String STRANGER_CONV = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String OTHER_USERS_CONV = "64b7f0c2a1d3e4f5a6b7c8dc";
    private static final String ROOT = "65a1b2c3d4e5f60718293a4b";
    private static final String PART_REF = "65a1b2c3d4e5f60718293a4c";
    private static final String JOB_ID = "65a1b2c3d4e5f60718293a99";

    private IAttachmentStore store;
    private ConversationAccessGuard guard;
    private DocumentJobService jobs;
    private RestAttachmentUpload endpoint;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IAttachmentStore.class);
        guard = mock(ConversationAccessGuard.class);
        jobs = mock(DocumentJobService.class);
        IConversationDescriptorStore descriptors = mock(IConversationDescriptorStore.class);
        when(descriptors.readDescriptor(anyString(), any())).thenReturn(mock(ConversationDescriptor.class));
        endpoint = new RestAttachmentUpload(store, guard, descriptors, ManagedExecutor.builder().build(), 20L << 20, 10L << 20,
                new SimpleMeterRegistry());
        endpoint.documentStructureService = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        endpoint.documentProcessing = new DocumentProcessing(() -> jobs, () -> store, () -> 50);

        // The owner's conversation and the grantee's may read the file; nobody else.
        for (String conv : List.of(OWNER_CONV, GRANTEE_CONV)) {
            when(store.rootOf(ROOT, conv)).thenReturn(ROOT);
            when(store.getMetadata(ROOT, conv)).thenReturn(new Attachment(ROOT, "big.pdf", "application/pdf", 300L << 20, OWNER_CONV));
            when(store.ownerOf(ROOT, conv)).thenReturn(new OwnerRef(OwnerScope.CONVERSATION, OWNER_CONV, "owner"));
            when(store.pageCount(ROOT, conv)).thenReturn(1200);
        }
        when(store.rootOf(ROOT, STRANGER_CONV)).thenThrow(new AttachmentNotFoundException("Attachment not found: " + ROOT));
        when(store.getMetadata(ROOT, STRANGER_CONV)).thenThrow(new AttachmentNotFoundException("Attachment not found: " + ROOT));
        when(store.findDerived(anyString(), any(), anyString(), anyString())).thenReturn(Optional.empty());
        when(store.listDerived(anyString(), any(), anyString())).thenReturn(List.of());
        Instant now = Instant.parse("2026-12-07T10:00:00Z");
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(new DocumentJob(JOB_ID, OwnerScope.CONVERSATION, OWNER_CONV, ROOT,
                DocumentProcessing.STAGES, "h", State.RUNNING, new ActingAs("owner", List.of("team:x"), "tenant-1"), "owner", "node-7", now, 1,
                1, new Progress(6, List.of("w51-100"), 300, 1200, 0.0), null, now, now)));
        doThrow(new ForbiddenException("Access denied")).when(guard).requireExistingConversationOwner(OTHER_USERS_CONV);
    }

    private Response call(String conversationId) throws Exception {
        AsyncResponse async = mock(AsyncResponse.class);
        ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);
        CountDownLatch latch = new CountDownLatch(1);
        doAnswer(inv -> {
            latch.countDown();
            return null;
        }).when(async).resume(captor.capture());
        endpoint.getStructure(conversationId, ROOT, async);
        assertTrue(latch.await(5, TimeUnit.SECONDS), "not resumed");
        return captor.getValue();
    }

    @Test
    void theOwnerReadsTheStateAndNoReference() throws Exception {
        Response response = call(OWNER_CONV);

        assertEquals(200, response.getStatus());
        StructureResponse body = assertInstanceOf(StructureResponse.class, response.getEntity());
        assertEquals("running", body.state());
        assertEquals(300, body.pagesDone());
        assertEquals(1200, body.pageCount());
        assertEquals(List.of("w51-100"), body.failedWindows());
        String json = new ObjectMapper().writeValueAsString(body);
        for (String forbidden : List.of(ROOT, PART_REF, JOB_ID, OWNER_CONV, "node-7", "tenant-1", "team:x", "owner\"")) {
            assertFalse(json.contains(forbidden), forbidden + " in " + json);
        }
        verify(store, never()).load(eq(ROOT), any());
        verify(store, never()).open(eq(ROOT), any());
    }

    @Test
    void aGranteeReadsItToo() throws Exception {
        assertEquals(200, call(GRANTEE_CONV).getStatus());
    }

    @Test
    void aStrangerConversationGetsTheSame404AsAMissingFileAndTheJobStoreIsNotAsked() throws Exception {
        Response response = call(STRANGER_CONV);

        assertEquals(404, response.getStatus());
        assertEquals(Map.of("error", "Attachment not found", "code", "ATTACHMENT_NOT_FOUND"), response.getEntity());
        verify(jobs, never()).statusOfRootWithout(any(), any());
    }

    @Test
    void aConversationTheStoreDeniesGetsTheSame404() throws Exception {
        doThrow(new AttachmentAccessDeniedException("denied")).when(store).rootOf(ROOT, STRANGER_CONV);

        Response response = call(STRANGER_CONV);

        assertEquals(404, response.getStatus());
        assertEquals(Map.of("error", "Attachment not found", "code", "ATTACHMENT_NOT_FOUND"), response.getEntity());
        verify(jobs, never()).statusOfRootWithout(any(), any());
    }

    @Test
    void noRootForTheConversationIsA404() throws Exception {
        doReturn(null).when(store).rootOf(ROOT, STRANGER_CONV);
        // Were the missing root ignored, the metadata would answer: the 404 must come
        // first.
        doReturn(new Attachment(ROOT, "big.pdf", "application/pdf", 300L << 20, OWNER_CONV)).when(store).getMetadata(any(), eq(STRANGER_CONV));

        assertEquals(404, call(STRANGER_CONV).getStatus());
        verify(jobs, never()).statusOfRootWithout(any(), any());
    }

    @Test
    void noMetadataForTheConversationIsA404() throws Exception {
        doReturn(ROOT).when(store).rootOf(ROOT, STRANGER_CONV);
        doReturn(null).when(store).getMetadata(ROOT, STRANGER_CONV);
        when(store.pageCount(ROOT, STRANGER_CONV)).thenReturn(1200);

        assertEquals(404, call(STRANGER_CONV).getStatus());
        verify(jobs, never()).statusOfRootWithout(any(), any());
    }

    @Test
    void anotherUserIsStoppedByTheGuardBeforeAnything() throws Exception {
        assertThrows(ForbiddenException.class, () -> endpoint.getStructure(OTHER_USERS_CONV, ROOT, mock(AsyncResponse.class)));
        verify(store, never()).rootOf(any(), any());
        verify(jobs, never()).statusOfRootWithout(any(), any());
    }

    @Test
    void aFileThatIsNotAPdfIsRefused() throws Exception {
        when(store.getMetadata(ROOT, OWNER_CONV)).thenReturn(new Attachment(ROOT, "notes.txt", "text/plain", 10, OWNER_CONV));

        assertEquals(400, call(OWNER_CONV).getStatus());
    }
}
