/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.rest;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.library.team.TeamGrantPruner;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentRejectedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.CompletionCallback;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.jboss.resteasy.reactive.multipart.FileUpload;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestAttachmentUpload}.
 */
class RestAttachmentUploadTest {

    private static final long MAX_UPLOAD_BYTES = 20 * 1024 * 1024; // 20MB
    private static final long MAX_FORWARD_BYTES = 10 * 1024 * 1024; // 10MB

    private IAttachmentStore attachmentStore;
    private ConversationAccessGuard conversationAccessGuard;
    private IConversationDescriptorStore conversationDescriptorStore;
    private ManagedExecutor managedExecutor;
    private RestAttachmentUpload endpoint;

    @BeforeEach
    void setUp() throws Exception {
        attachmentStore = mock(IAttachmentStore.class);
        conversationAccessGuard = mock(ConversationAccessGuard.class);
        conversationDescriptorStore = mock(IConversationDescriptorStore.class);
        // Every fixture below drives an EXISTING conversation.
        when(conversationDescriptorStore.readDescriptor(anyString(), any()))
                .thenReturn(mock(ConversationDescriptor.class));
        managedExecutor = ManagedExecutor.builder().build();
        endpoint = new RestAttachmentUpload(attachmentStore, conversationAccessGuard, conversationDescriptorStore,
                managedExecutor, MAX_UPLOAD_BYTES, MAX_FORWARD_BYTES, new SimpleMeterRegistry());
    }

    /**
     * Helper: calls an async endpoint and captures the resumed Response.
     */
    private Response captureAsync(AsyncEndpointCall call) throws Exception {
        AsyncResponse asyncResponse = mock(AsyncResponse.class);
        ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);
        CountDownLatch latch = new CountDownLatch(1);

        doAnswer(inv -> {
            latch.countDown();
            return true;
        }).when(asyncResponse).resume(captor.capture());

        call.invoke(asyncResponse);
        assertTrue(latch.await(5, TimeUnit.SECONDS), "Async response not resumed within timeout");
        return captor.getValue();
    }

    @FunctionalInterface
    interface AsyncEndpointCall {
        void invoke(AsyncResponse asyncResponse) throws Exception;
    }

    // ==================== Upload Tests ====================

    @Nested
    class UploadTests {

        @Test
        void shouldReturn400WhenNoFileProvided() throws Exception {
            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", null, null, ar));
            assertEquals(400, response.getStatus());
        }

        @Test
        void shouldReturn400WhenFileNameIsNull() throws Exception {
            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn(null);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));
            assertEquals(400, response.getStatus());
        }

        @Test
        void shouldReturn201OnSuccessfulUpload() throws Exception {
            var attachment = new Attachment(
                    "ref-123", "photo.png", "image/png", 42, "conv-1");
            when(attachmentStore.store(any(byte[].class), eq("image/png"),
                    eq("photo.png"), eq("conv-1"), isNull(), any()))
                    .thenReturn(attachment);

            Path tempFile = Files.createTempFile("test-upload", ".png");
            Files.write(tempFile, new byte[42]);

            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("photo.png");
            when(file.contentType()).thenReturn("image/png");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(201, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("ref-123", body.get("storageRef"));
            assertEquals("photo.png", body.get("fileName"));
            assertEquals("image/png", body.get("mimeType"));
            assertEquals(42L, body.get("sizeBytes"));
            assertEquals("conv-1", body.get("conversationId"));
            assertEquals(true, body.get("forwardableInline"));

            Files.deleteIfExists(tempFile);
        }

        @Test
        void anUploadedPdfHasItsPageCountRecorded() throws Exception {
            // WP-4.4a: the card rule compares the recorded count with
            // large.thresholdPages; without it only the size decides.
            byte[] pdf;
            try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                for (int i = 0; i < 3; i++) {
                    document.addPage(new PDPage());
                }
                document.save(out);
                pdf = out.toByteArray();
            }
            var attachment = new Attachment("ref-pdf", "report.pdf", "application/pdf", pdf.length, "conv-1");
            when(attachmentStore.store(any(byte[].class), eq("application/pdf"), eq("report.pdf"), eq("conv-1"), isNull(), any()))
                    .thenReturn(attachment);
            endpoint.pageCounter = new AttachmentTextExtractor(10_000);
            Path tempFile = Files.createTempFile("test-upload", ".pdf");
            Files.write(tempFile, pdf);
            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("report.pdf");
            when(file.contentType()).thenReturn("application/pdf");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(201, response.getStatus());
            verify(attachmentStore).setPageCount("ref-pdf", 3);
            Files.deleteIfExists(tempFile);
        }

        @Test
        void anUnreadablePdfIsStoredWithoutAPageCount() throws Exception {
            var attachment = new Attachment("ref-bad", "broken.pdf", "application/pdf", 9, "conv-1");
            when(attachmentStore.store(any(byte[].class), eq("application/pdf"), eq("broken.pdf"), eq("conv-1"), isNull(), any()))
                    .thenReturn(attachment);
            endpoint.pageCounter = new AttachmentTextExtractor(10_000);
            Path tempFile = Files.createTempFile("test-upload", ".pdf");
            Files.write(tempFile, "not a pdf".getBytes(StandardCharsets.UTF_8));
            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("broken.pdf");
            when(file.contentType()).thenReturn("application/pdf");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(201, response.getStatus());
            verify(attachmentStore, never()).setPageCount(any(), anyInt());
            Files.deleteIfExists(tempFile);
        }

        @Test
        void shouldMarkOversizeUploadNotForwardableInline() throws Exception {
            // store reports an 11 MB blob (> 10 MB forward cap) though the temp file is
            // tiny
            var attachment = new Attachment(
                    "ref-big", "huge.png", "image/png", 11L * 1024 * 1024, "conv-1");
            when(attachmentStore.store(any(byte[].class), eq("image/png"),
                    eq("huge.png"), eq("conv-1"), isNull(), any()))
                    .thenReturn(attachment);

            Path tempFile = Files.createTempFile("test-upload", ".png");
            Files.write(tempFile, new byte[10]);

            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("huge.png");
            when(file.contentType()).thenReturn("image/png");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(201, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals(false, body.get("forwardableInline"));

            Files.deleteIfExists(tempFile);
        }

        @Test
        void legacyConversationQuotaCountsAgainstTheOwnerTheGuardResolved() throws Exception {
            // A pre-v5.1.6 descriptor records no owner; the guard resolves it from memory.
            when(conversationAccessGuard.requireExistingConversationOwner("conv-1")).thenReturn("legacy-owner");
            var attachment = new Attachment("ref-789", "data.bin", "application/octet-stream", 10, "conv-1");
            when(attachmentStore.store(any(byte[].class), isNull(), anyString(), eq("conv-1"), any(), any())).thenReturn(attachment);
            Path tempFile = Files.createTempFile("test-upload", ".bin");
            Files.write(tempFile, new byte[10]);
            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("data.bin");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(201, response.getStatus());
            verify(attachmentStore).store(any(byte[].class), isNull(), anyString(), eq("conv-1"), any(), eq("legacy-owner"));
            Files.deleteIfExists(tempFile);
        }

        @Test
        void shouldPassNoDeclaredTypeForAPartWithoutOne() throws Exception {
            // A part without a Content-Type used to be handed on as
            // application/octet-stream, which the store compared with the detected type
            // like any specific one: a PNG was refused as a "MIME type mismatch".
            // Null lets the store record the type it detects.
            var attachment = new Attachment(
                    "ref-456", "data.bin",
                    "image/png", 10, "conv-1");
            when(attachmentStore.store(any(byte[].class),
                    isNull(), eq("data.bin"),
                    eq("conv-1"), isNull(), any()))
                    .thenReturn(attachment);

            Path tempFile = Files.createTempFile("test-upload", ".bin");
            Files.write(tempFile, new byte[10]);

            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("data.bin");
            when(file.contentType()).thenReturn(null); // no content type
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(201, response.getStatus());
            verify(attachmentStore).store(any(byte[].class),
                    isNull(), eq("data.bin"),
                    eq("conv-1"), isNull(), any());

            Files.deleteIfExists(tempFile);
        }

        @Test
        void shouldPassNoDeclaredTypeForTheGenericOne() throws Exception {
            var attachment = new Attachment("ref-457", "photo.png", "image/png", 10, "conv-1");
            when(attachmentStore.store(any(byte[].class), isNull(), eq("photo.png"), eq("conv-1"), isNull(), any()))
                    .thenReturn(attachment);

            Path tempFile = Files.createTempFile("test-upload", ".png");
            Files.write(tempFile, new byte[10]);

            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("photo.png");
            when(file.contentType()).thenReturn("Application/Octet-Stream; name=photo.png");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(201, response.getStatus());
            verify(attachmentStore).store(any(byte[].class), isNull(), eq("photo.png"), eq("conv-1"), isNull(), any());

            Files.deleteIfExists(tempFile);
        }

        @Test
        void shouldReturn400WhenStoreRejects() throws Exception {
            when(attachmentStore.store(any(byte[].class), anyString(),
                    anyString(), anyString(), any(), any()))
                    .thenThrow(new AttachmentRejectedException(
                            "File too large"));

            Path tempFile = Files.createTempFile("test-upload", ".exe");
            Files.write(tempFile, new byte[100]);

            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("malware.exe");
            when(file.contentType()).thenReturn("application/x-executable");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(400, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("ATTACHMENT_REJECTED", body.get("code"));
            assertEquals("File too large", body.get("error"));

            Files.deleteIfExists(tempFile);
        }

        @Test
        void anUploadTheStoreIsTooBusyForKeepsItsReason() throws Exception {
            Response response = uploadFailingWith(new IAttachmentStore.AttachmentBusyException("Another upload is running; try again"));

            assertEquals(400, response.getStatus());
            assertEquals(Map.of("error", "Another upload is running; try again", "code", "ATTACHMENT_REJECTED"), response.getEntity());
        }

        @Test
        void aStoreThatFailsIsAServerErrorWithoutItsDetail() throws Exception {
            Response response = uploadFailingWith(
                    new AttachmentStoreException("Failed to store attachment", new SQLException("relation \"attachments\" does not exist")));

            assertEquals(500, response.getStatus());
            assertEquals(Map.of("error", "Failed to store attachment", "code", "ATTACHMENT_UPLOAD_FAILED"), response.getEntity());
        }

        @Test
        void theStoresOwnWordsForAFailureAreNotShown() throws Exception {
            Response response = uploadFailingWith(new AttachmentStoreException("could not reach db-7.internal:5432"));

            assertEquals(500, response.getStatus());
            assertFalse(String.valueOf(response.getEntity()).contains("db-7"), String.valueOf(response.getEntity()));
        }

        private Response uploadFailingWith(AttachmentStoreException failure) throws Exception {
            when(attachmentStore.store(any(byte[].class), any(), any(), any(), any(), any())).thenThrow(failure);
            Path tempFile = Files.createTempFile("test-upload", ".txt");
            Files.write(tempFile, "hello".getBytes());
            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("a.txt");
            when(file.contentType()).thenReturn("text/plain");
            when(file.uploadedFile()).thenReturn(tempFile);
            try {
                return captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));
            } finally {
                Files.deleteIfExists(tempFile);
            }
        }

        @Test
        void shouldPassSanitizedTenantIdToStore() throws Exception {
            var attachment = new Attachment(
                    "ref-789", "doc.pdf",
                    "application/pdf", 50, "conv-1");
            when(attachmentStore.store(any(byte[].class),
                    eq("application/pdf"), eq("doc.pdf"),
                    eq("conv-1"), eq("tenant-42"), any()))
                    .thenReturn(attachment);

            Path tempFile = Files.createTempFile("test-upload", ".pdf");
            Files.write(tempFile, new byte[50]);

            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("doc.pdf");
            when(file.contentType()).thenReturn("application/pdf");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, "tenant-42", ar));

            assertEquals(201, response.getStatus());
            verify(attachmentStore).store(any(byte[].class),
                    eq("application/pdf"), eq("doc.pdf"),
                    eq("conv-1"), eq("tenant-42"), any());

            Files.deleteIfExists(tempFile);
        }

        @Test
        void shouldRejectInvalidTenantId() throws Exception {
            var attachment = new Attachment(
                    "ref-999", "file.txt",
                    "text/plain", 5, "conv-1");
            // Expect null tenantId (sanitized away)
            when(attachmentStore.store(any(byte[].class),
                    eq("text/plain"), eq("file.txt"),
                    eq("conv-1"), isNull(), any()))
                    .thenReturn(attachment);

            Path tempFile = Files.createTempFile("test-upload", ".txt");
            Files.write(tempFile, new byte[5]);

            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("file.txt");
            when(file.contentType()).thenReturn("text/plain");
            when(file.uploadedFile()).thenReturn(tempFile);

            // Invalid tenantId (contains injection characters)
            Response response = captureAsync(ar -> endpoint.uploadAttachment(
                    "conv-1", file, "'; DROP TABLE--", ar));

            assertEquals(201, response.getStatus());
            // tenantId should have been sanitized to null
            verify(attachmentStore).store(any(byte[].class),
                    eq("text/plain"), eq("file.txt"),
                    eq("conv-1"), isNull(), any());

            Files.deleteIfExists(tempFile);
        }

        @Test
        void shouldReturn500WhenFileReadFails() throws Exception {
            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("broken.dat");
            when(file.contentType()).thenReturn("application/octet-stream");
            // Return a path that does not exist → IOException
            when(file.uploadedFile()).thenReturn(
                    Path.of("nonexistent-path-" + System.nanoTime()));

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(500, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("ATTACHMENT_UPLOAD_FAILED", body.get("code"));
        }

        @Test
        void shouldReturn400WhenFileTooLarge() throws Exception {
            // Create endpoint with very small max size
            var smallEndpoint = new RestAttachmentUpload(attachmentStore, conversationAccessGuard,
                    conversationDescriptorStore, managedExecutor, 100, MAX_FORWARD_BYTES, new SimpleMeterRegistry());

            Path tempFile = Files.createTempFile("test-large", ".bin");
            Files.write(tempFile, new byte[200]); // Exceeds 100 byte limit

            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("large.bin");
            when(file.contentType()).thenReturn("application/octet-stream");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> smallEndpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(400, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("ATTACHMENT_TOO_LARGE", body.get("code"));

            // Verify store was never called
            verifyNoInteractions(attachmentStore);

            Files.deleteIfExists(tempFile);
        }
    }

    // ==================== List Tests ====================

    @Nested
    class ListTests {

        @Test
        void shouldReturnAttachmentList() throws Exception {
            var att1 = new Attachment(
                    "ref-1", "a.png", "image/png", 100, "conv-1");
            var att2 = new Attachment(
                    "ref-2", "b.jpg", "image/jpeg", 200, "conv-1");
            when(attachmentStore.listByConversation("conv-1"))
                    .thenReturn(List.of(att1, att2));

            Response response = captureAsync(ar -> endpoint.listAttachments("conv-1", ar));

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var list = (List<Attachment>) response.getEntity();
            assertEquals(2, list.size());
        }

        @Test
        void shouldReturnEmptyListWhenNoAttachments() throws Exception {
            when(attachmentStore.listByConversation("conv-empty"))
                    .thenReturn(List.of());

            Response response = captureAsync(ar -> endpoint.listAttachments("conv-empty", ar));

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var list = (List<Attachment>) response.getEntity();
            assertTrue(list.isEmpty());
        }

        @Test
        void shouldReturn500WhenListFails() throws Exception {
            when(attachmentStore.listByConversation("conv-err")).thenThrow(new RuntimeException("db down"));

            Response response = captureAsync(ar -> endpoint.listAttachments("conv-err", ar));

            assertEquals(500, response.getStatus());
            assertEquals(Map.of("error", "Failed to list attachments", "code", "ATTACHMENT_STORE_ERROR"), response.getEntity());
        }
    }

    // ==================== Delete Tests ====================

    @Nested
    class DeleteTests {

        @Test
        void shouldDeleteAttachmentsAndReturnCount() throws Exception {
            when(attachmentStore.deleteByConversation("conv-1"))
                    .thenReturn(3L);

            Response response = captureAsync(ar -> endpoint.deleteAttachments("conv-1", ar));

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("conv-1", body.get("conversationId"));
            assertEquals(3L, body.get("deletedCount"));
        }

        @Test
        void shouldReturnZeroWhenNoAttachmentsToDelete() throws Exception {
            when(attachmentStore.deleteByConversation("conv-none"))
                    .thenReturn(0L);

            Response response = captureAsync(ar -> endpoint.deleteAttachments("conv-none", ar));

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals(0L, body.get("deletedCount"));
        }

        @Test
        void shouldReturn500WhenDeleteAllFails() throws Exception {
            when(attachmentStore.deleteByConversation("conv-err")).thenThrow(new RuntimeException("db down"));

            Response response = captureAsync(ar -> endpoint.deleteAttachments("conv-err", ar));

            assertEquals(500, response.getStatus());
        }
    }

    // ==================== Download Tests ====================

    @Nested
    class DownloadTests {

        @Test
        void shouldStreamBytesWithHeaders() throws Exception {
            var meta = new Attachment("ref-1", "doc.pdf", "application/pdf", 4, "conv-1");
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(meta);
            when(attachmentStore.load("ref-1", "conv-1")).thenReturn(new byte[]{1, 2, 3, 4});

            Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

            assertEquals(200, response.getStatus());
            assertInstanceOf(byte[].class, response.getEntity());
            assertEquals("application/pdf", response.getHeaderString("Content-Type"));
            assertTrue(response.getHeaderString("Content-Disposition").contains("doc.pdf"));
        }

        @Test
        void shouldStreamAFileAboveALoweredMemoryGuard() throws Exception {
            var meta = new Attachment("ref-1", "doc.pdf", "application/pdf", 4, "conv-1");
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(meta);
            when(attachmentStore.load("ref-1", "conv-1")).thenThrow(new AttachmentTooLargeForMemoryException(4, 2));
            when(attachmentStore.open("ref-1", "conv-1")).thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3, 4}));

            Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

            assertEquals(200, response.getStatus());
            var body = new ByteArrayOutputStream();
            ((StreamingOutput) response.getEntity()).write(body);
            assertArrayEquals(new byte[]{1, 2, 3, 4}, body.toByteArray());
        }

        @Test
        void shouldAnnounceTheLengthOfAStreamedFileAndFailWhenItEndsEarly() throws Exception {
            var meta = new Attachment("ref-1", "doc.pdf", "application/pdf", 4, "conv-1");
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(meta);
            when(attachmentStore.load("ref-1", "conv-1")).thenThrow(new AttachmentTooLargeForMemoryException(4, 2));

            for (byte[] stored : List.of(new byte[]{1, 2, 3, 4}, new byte[]{1, 2, 3, 4, 5})) {
                when(attachmentStore.open("ref-1", "conv-1")).thenReturn(new ByteArrayInputStream(stored));
                Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));
                assertEquals("4", response.getHeaderString("Content-Length"));
                var body = new ByteArrayOutputStream();
                ((StreamingOutput) response.getEntity()).write(body);
                assertArrayEquals(new byte[]{1, 2, 3, 4}, body.toByteArray(), "never more than announced");
            }

            when(attachmentStore.open("ref-1", "conv-1")).thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));
            Response cut = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));
            assertEquals("4", cut.getHeaderString("Content-Length"), "the client sees that a byte is missing, however the body ends");
            assertThrows(IOException.class, () -> ((StreamingOutput) cut.getEntity()).write(new ByteArrayOutputStream()));
        }

        @Test
        void shouldStreamAFileOfUnknownSizeWithoutALength() throws Exception {
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(new Attachment("ref-1", "doc.pdf", "application/pdf", 0, "conv-1"));
            when(attachmentStore.load("ref-1", "conv-1")).thenThrow(new AttachmentTooLargeForMemoryException(4, 2));
            when(attachmentStore.open("ref-1", "conv-1")).thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));

            Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

            assertNull(response.getHeaderString("Content-Length"));
            var body = new ByteArrayOutputStream();
            ((StreamingOutput) response.getEntity()).write(body);
            assertArrayEquals(new byte[]{1, 2, 3}, body.toByteArray());
        }

        @Test
        void shouldCloseTheStreamOfAHeadRequest() throws Exception {
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(new Attachment("ref-1", "doc.pdf", "application/pdf", 1, "conv-1"));
            when(attachmentStore.load("ref-1", "conv-1")).thenThrow(new AttachmentTooLargeForMemoryException(4, 2));
            InputStream opened = mock(InputStream.class);
            when(opened.read()).thenReturn(1);
            when(opened.read(any(), anyInt(), anyInt())).thenReturn(1);
            when(attachmentStore.open("ref-1", "conv-1")).thenReturn(opened);
            AsyncResponse asyncResponse = mock(AsyncResponse.class);
            when(asyncResponse.resume(any(Object.class))).thenReturn(true);

            endpoint.downloadAttachment("conv-1", "ref-1", asyncResponse);

            verify(asyncResponse, timeout(5000)).resume(any(Object.class));
            verify(opened, never()).close();
            var done = ArgumentCaptor.forClass(Object.class);
            verify(asyncResponse).register(done.capture());
            ((CompletionCallback) done.getValue()).onComplete(null);
            verify(opened).close();
        }

        @Test
        void shouldNameAStoreErrorWhenAStreamedFileHasLostItsBytes() throws Exception {
            var meta = new Attachment("ref-1", "doc.pdf", "application/pdf", 4, "conv-1");
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(meta);
            when(attachmentStore.load("ref-1", "conv-1")).thenThrow(new AttachmentTooLargeForMemoryException(4, 2));
            for (Exception lost : List.of(new IllegalStateException("no chunk"), new IOException("no chunk"))) {
                var closed = new CountDownLatch(1);
                when(attachmentStore.open("ref-1", "conv-1")).thenReturn(new InputStream() {
                    @Override
                    public int read() throws IOException {
                        if (lost instanceof IOException io) {
                            throw io;
                        }
                        throw (RuntimeException) lost;
                    }

                    @Override
                    public void close() {
                        closed.countDown();
                    }
                });

                Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

                assertEquals(500, response.getStatus());
                assertEquals("ATTACHMENT_STORE_ERROR", ((Map<?, ?>) response.getEntity()).get("code"));
                assertTrue(closed.await(5, TimeUnit.SECONDS), "the stream is closed");
            }
        }

        @Test
        void shouldCloseAStreamTheResponseNeverSends() throws Exception {
            var meta = new Attachment("ref-1", "doc.pdf", "application/pdf", 4, "conv-1");
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(meta);
            when(attachmentStore.load("ref-1", "conv-1")).thenThrow(new AttachmentTooLargeForMemoryException(4, 2));
            var closed = new CountDownLatch(1);
            when(attachmentStore.open("ref-1", "conv-1")).thenReturn(new ByteArrayInputStream(new byte[]{1}) {
                @Override
                public void close() {
                    closed.countDown();
                }
            });
            AsyncResponse asyncResponse = mock(AsyncResponse.class);
            // The request is gone (timed out or cancelled): the response is not accepted.
            when(asyncResponse.resume(any(Object.class))).thenReturn(false);

            endpoint.downloadAttachment("conv-1", "ref-1", asyncResponse);

            assertTrue(closed.await(5, TimeUnit.SECONDS), "the stream opened for a response that was never sent must be closed");
        }

        @Test
        void shouldReturn404WhenNotFound() throws Exception {
            when(attachmentStore.getMetadata("missing", "conv-1"))
                    .thenThrow(new AttachmentNotFoundException("Attachment not found: missing"));

            Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "missing", ar));

            assertEquals(404, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("ATTACHMENT_NOT_FOUND", body.get("code"));
        }

        @Test
        void shouldAnswerDeniedExactlyLikeMissing() throws Exception {
            // "not yours" must be indistinguishable from "does not exist" (existence
            // oracle),
            // and must not name the owning conversation.
            when(attachmentStore.getMetadata("ref-1", "conv-other"))
                    .thenThrow(new IAttachmentStore.AttachmentAccessDeniedException(
                            "Cross-conversation access denied: requested from 'conv-other'"));
            when(attachmentStore.getMetadata("missing", "conv-other"))
                    .thenThrow(new AttachmentNotFoundException("Attachment not found: missing"));

            Response denied = captureAsync(ar -> endpoint.downloadAttachment("conv-other", "ref-1", ar));
            Response missing = captureAsync(ar -> endpoint.downloadAttachment("conv-other", "missing", ar));

            assertEquals(404, denied.getStatus());
            assertEquals(missing.getStatus(), denied.getStatus());
            assertEquals(missing.getEntity(), denied.getEntity());
            assertFalse(String.valueOf(denied.getEntity()).contains("conv-1"));
        }

        @Test
        void shouldReturn500OnUnexpectedError() throws Exception {
            when(attachmentStore.getMetadata("ref-1", "conv-1"))
                    .thenThrow(new RuntimeException("unexpected"));

            Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

            assertEquals(500, response.getStatus());
            assertEquals(Map.of("error", "Failed to download attachment", "code", "ATTACHMENT_STORE_ERROR"), response.getEntity());
        }

        @Test
        void everyOtherServerErrorNamesACode() throws Exception {
            when(attachmentStore.rootOf("ref-1", "conv-1")).thenThrow(new RuntimeException("unexpected"));
            when(attachmentStore.delete("ref-1", "conv-1")).thenThrow(new RuntimeException("unexpected"));
            when(attachmentStore.deleteByConversation("conv-1")).thenThrow(new RuntimeException("unexpected"));

            for (Response response : List.of(captureAsync(ar -> endpoint.getStructure("conv-1", "ref-1", ar)),
                    captureAsync(ar -> endpoint.deleteAttachment("conv-1", "ref-1", ar)),
                    captureAsync(ar -> endpoint.deleteAttachments("conv-1", ar)))) {
                assertEquals(500, response.getStatus());
                assertEquals("ATTACHMENT_STORE_ERROR", ((Map<?, ?>) response.getEntity()).get("code"), String.valueOf(response.getEntity()));
            }
        }

        @Test
        void aLoadedFileAnnouncesItsLength() throws Exception {
            // The server adds the header to a GET by itself, but not to a HEAD.
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(new Attachment("ref-1", "a.txt", "text/plain", 3, "conv-1"));
            for (int length : new int[]{3, 0}) {
                when(attachmentStore.load("ref-1", "conv-1")).thenReturn(new byte[length]);

                Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

                assertEquals(List.of(String.valueOf(length)), response.getHeaders().get("Content-Length"));
            }
        }

        @Test
        void shouldReturn500OnStoreError() throws Exception {
            // A backend/store failure (not a missing blob) must be a 500, not a 404.
            when(attachmentStore.getMetadata("ref-1", "conv-1"))
                    .thenThrow(new AttachmentStoreException("Failed to load attachment"));

            Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

            assertEquals(500, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("ATTACHMENT_STORE_ERROR", body.get("code"));
        }

        @Test
        void shouldSanitizeContentDispositionFilename() throws Exception {
            var meta = new Attachment("ref-1", "bad\"name\r\n.png", "image/png", 2, "conv-1");
            when(attachmentStore.getMetadata("ref-1", "conv-1")).thenReturn(meta);
            when(attachmentStore.load("ref-1", "conv-1")).thenReturn(new byte[]{1, 2});

            Response response = captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

            String cd = response.getHeaderString("Content-Disposition");
            assertFalse(cd.contains("\"" + "name"), "quotes must be stripped from filename");
            assertFalse(cd.contains("\r") || cd.contains("\n"), "CR/LF must be stripped");
        }
    }

    // ==================== Delete-One Tests ====================

    @Nested
    class DeleteOneTests {

        @Test
        void shouldDeleteAndReturnTrue() throws Exception {
            when(attachmentStore.delete("ref-1", "conv-1")).thenReturn(true);

            Response response = captureAsync(ar -> endpoint.deleteAttachment("conv-1", "ref-1", ar));

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals(true, body.get("deleted"));
        }

        @Test
        void shouldReturn404WhenNotFound() throws Exception {
            when(attachmentStore.delete("missing", "conv-1")).thenReturn(false);

            Response response = captureAsync(ar -> endpoint.deleteAttachment("conv-1", "missing", ar));

            assertEquals(404, response.getStatus());
        }

        @Test
        void shouldAnswerNotOwnerLikeMissing() throws Exception {
            when(attachmentStore.delete("ref-1", "conv-other"))
                    .thenThrow(new IAttachmentStore.AttachmentAccessDeniedException("Delete denied: requested from 'conv-other'"));
            when(attachmentStore.delete("missing", "conv-other")).thenReturn(false);

            Response denied = captureAsync(ar -> endpoint.deleteAttachment("conv-other", "ref-1", ar));
            Response missing = captureAsync(ar -> endpoint.deleteAttachment("conv-other", "missing", ar));

            assertEquals(404, denied.getStatus());
            assertEquals(missing.getEntity(), denied.getEntity());
        }
    }

    // ==================== Caller-ownership Tests (finding A2) ====================

    /**
     * A2 — {@code IAttachmentStore} only verifies that the conversation NAMED in
     * the path owns the blob, and the caller picks that name, so the check is
     * self-satisfying. Every endpoint must therefore assert that the CALLER owns
     * the conversation, and must do so before touching the store.
     */
    @Nested
    class CallerOwnershipTests {

        private static final String FOREIGN = "conversation-of-user-a";

        @BeforeEach
        void denyForeignConversation() {
            doThrow(new ForbiddenException("Access denied: you do not own this conversation"))
                    .when(conversationAccessGuard).requireExistingConversationOwner(FOREIGN);
        }

        /**
         * requireConversationOwner returns null both when the descriptor is MISSING and
         * when the conversation exists but is unowned (a legacy row the validator
         * deliberately admits). Calling it purely for its side effect therefore could
         * not tell those apart, and a deleted conversation's id still reached the store
         * — which matters here because attachment blobs can outlive the conversation
         * that owned them. The endpoints use the variant that turns a missing
         * conversation into a 404 instead.
         */
        @Test
        void unknownConversationIsNotFoundAndNeverReachesTheStore() {
            doThrow(new NotFoundException("Conversation not found"))
                    .when(conversationAccessGuard).requireExistingConversationOwner("deleted-conv");

            assertThrows(NotFoundException.class,
                    () -> endpoint.listAttachments("deleted-conv", mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void uploadToForeignConversationIsDenied() {
            FileUpload file = mock(FileUpload.class);

            assertThrows(ForbiddenException.class,
                    () -> endpoint.uploadAttachment(FOREIGN, file, null, mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void listOfForeignConversationIsDenied() {
            assertThrows(ForbiddenException.class,
                    () -> endpoint.listAttachments(FOREIGN, mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void downloadFromForeignConversationIsDenied() {
            assertThrows(ForbiddenException.class,
                    () -> endpoint.downloadAttachment(FOREIGN, "ref-1", mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void deleteOneInForeignConversationIsDenied() {
            assertThrows(ForbiddenException.class,
                    () -> endpoint.deleteAttachment(FOREIGN, "ref-1", mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void deleteAllInForeignConversationIsDenied() {
            assertThrows(ForbiddenException.class,
                    () -> endpoint.deleteAttachments(FOREIGN, mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void ownedConversationIsAdmittedAndStillChecked() throws Exception {
            when(attachmentStore.listByConversation("conv-1")).thenReturn(List.of());

            Response response = captureAsync(ar -> endpoint.listAttachments("conv-1", ar));

            assertEquals(200, response.getStatus());
            verify(conversationAccessGuard).requireExistingConversationOwner("conv-1");
        }

        @Test
        void attachmentEndpointsAreNotAnonymous() {
            RolesAllowed roles = RestAttachmentUpload.class.getAnnotation(RolesAllowed.class);

            assertNotNull(roles, "RestAttachmentUpload must declare @RolesAllowed");
            assertFalse(List.of(roles.value()).isEmpty());
        }
    }

    // ============ Unknown-conversation Tests (fail-closed) ============

    /**
     * The ownership guard deliberately ADMITS a conversation whose descriptor is
     * missing (legacy data without an owner). On {@code RestAgentEngine} that is
     * harmless — the operation itself 404s. The attachment store has no such
     * backstop: it creates a record for any id and serves it back, so an unknown
     * conversationId was a shared cross-user blob namespace. These endpoints must
     * fail closed on an id that was never a conversation.
     */
    @Nested
    class UnknownConversationTests {

        private static final String INVENTED = "not-a-real-conversation";

        @BeforeEach
        void noDescriptorForInventedId() throws Exception {
            when(conversationDescriptorStore.readDescriptor(eq(INVENTED), any())).thenReturn(null);
        }

        @Test
        void uploadUnderAnUnknownConversationIs404() {
            FileUpload file = mock(FileUpload.class);

            assertThrows(NotFoundException.class,
                    () -> endpoint.uploadAttachment(INVENTED, file, null, mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void listingAnUnknownConversationIs404() {
            assertThrows(NotFoundException.class,
                    () -> endpoint.listAttachments(INVENTED, mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void aDownloadWithdrawsTheGrantsOfTeamsLeftBeforeItReads() throws Exception {
            when(conversationAccessGuard.requireExistingConversationOwner("conv-1")).thenReturn("owner-7");
            endpoint.teamGrantPruner = mock(TeamGrantPruner.class);
            when(endpoint.teamGrantPruner.beforeDownload("conv-1", "owner-7")).thenReturn(true);

            captureAsync(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar));

            var order = inOrder(endpoint.teamGrantPruner, attachmentStore);
            order.verify(endpoint.teamGrantPruner).beforeDownload("conv-1", "owner-7");
            order.verify(attachmentStore).getMetadata("ref-1", "conv-1");
        }

        @Test
        void nothingIsReadWhenTheGrantsOfTeamsLeftCannotBeWithdrawn() {
            when(conversationAccessGuard.requireExistingConversationOwner("conv-1")).thenReturn("owner-7");
            endpoint.teamGrantPruner = mock(TeamGrantPruner.class);

            for (var call : List.<Consumer<AsyncResponse>>of(ar -> endpoint.downloadAttachment("conv-1", "ref-1", ar),
                    ar -> endpoint.getStructure("conv-1", "ref-1", ar))) {
                var response = mock(AsyncResponse.class);
                call.accept(response);
                var answered = ArgumentCaptor.forClass(Response.class);
                verify(response).resume(answered.capture());
                assertEquals(503, answered.getValue().getStatus());
                assertEquals("UNAVAILABLE", ((Map<?, ?>) answered.getValue().getEntity()).get("code"));
            }

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void downloadingFromAnUnknownConversationIs404() {
            assertThrows(NotFoundException.class,
                    () -> endpoint.downloadAttachment(INVENTED, "ref-1", mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void deletingOneInAnUnknownConversationIs404() {
            assertThrows(NotFoundException.class,
                    () -> endpoint.deleteAttachment(INVENTED, "ref-1", mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void deletingAllInAnUnknownConversationIs404() {
            assertThrows(NotFoundException.class,
                    () -> endpoint.deleteAttachments(INVENTED, mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void aDescriptorLookupFailureIsDeniedRatherThanAdmitted() throws Exception {
            when(conversationDescriptorStore.readDescriptor(eq("conv-flaky"), any()))
                    .thenThrow(new IResourceStore.ResourceStoreException("db down"));

            assertThrows(ForbiddenException.class,
                    () -> endpoint.listAttachments("conv-flaky", mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }

        @Test
        void anUnreachableDatabaseIsAServerErrorWithACodeAndNeverReachesTheStore() {
            when(conversationAccessGuard.requireExistingConversationOwner("conv-away"))
                    .thenThrow(new IllegalStateException("connection to db-host:5432 refused"));
            AsyncResponse unused = mock(AsyncResponse.class);

            assertDatabaseAway("ATTACHMENT_UPLOAD_FAILED", () -> endpoint.uploadAttachment("conv-away", mock(FileUpload.class), null, unused));
            assertDatabaseAway("ATTACHMENT_UPLOAD_FAILED", () -> endpoint.uploadAttachmentFromUrl("conv-away", null, null, unused));
            assertDatabaseAway("ATTACHMENT_STORE_ERROR", () -> endpoint.listAttachments("conv-away", unused));
            assertDatabaseAway("ATTACHMENT_STORE_ERROR", () -> endpoint.downloadAttachment("conv-away", "ref-1", unused));
            assertDatabaseAway("ATTACHMENT_STORE_ERROR", () -> endpoint.getStructure("conv-away", "ref-1", unused));
            assertDatabaseAway("ATTACHMENT_STORE_ERROR", () -> endpoint.deleteAttachment("conv-away", "ref-1", unused));
            assertDatabaseAway("ATTACHMENT_STORE_ERROR", () -> endpoint.deleteAttachments("conv-away", unused));

            verifyNoInteractions(attachmentStore, unused);
        }

        private void assertDatabaseAway(String code, Executable operation) {
            Response response = assertThrows(InternalServerErrorException.class, operation).getResponse();

            assertEquals(500, response.getStatus());
            assertEquals(Map.of("error", "The conversation could not be read. Please try again.", "code", code), response.getEntity());
        }

        /** Mapped to a 400 of its own; it must not turn into an outage. */
        @Test
        void anIdThatCannotBeOneKeepsItsOwnAnswer() {
            when(conversationAccessGuard.requireExistingConversationOwner("not an id")).thenThrow(new IllegalArgumentException("invalid id"));

            assertThrows(IllegalArgumentException.class, () -> endpoint.listAttachments("not an id", mock(AsyncResponse.class)));
        }

        @Test
        void aResourceNotFoundExceptionIs404Too() throws Exception {
            when(conversationDescriptorStore.readDescriptor(eq("conv-gone"), any()))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            assertThrows(NotFoundException.class,
                    () -> endpoint.deleteAttachments("conv-gone", mock(AsyncResponse.class)));

            verifyNoInteractions(attachmentStore);
        }
    }

    @Nested
    class QuotaTests {

        @Test
        void theConversationOwner_isWhoTheBlobCountsAgainst() throws Exception {
            ConversationDescriptor descriptor = mock(ConversationDescriptor.class);
            when(descriptor.getUserId()).thenReturn("owner-7");
            when(conversationDescriptorStore.readDescriptor(eq("conv-1"), any())).thenReturn(descriptor);
            when(attachmentStore.store(any(byte[].class), any(), any(), any(), any(), any()))
                    .thenReturn(new Attachment("ref", "a.txt", "text/plain", 5, "conv-1"));
            Path tempFile = Files.createTempFile("test-upload", ".txt");
            Files.write(tempFile, "hello".getBytes());
            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("a.txt");
            when(file.contentType()).thenReturn("text/plain");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> endpoint.uploadAttachment("conv-1", file, null, ar));

            assertEquals(201, response.getStatus());
            verify(attachmentStore).store(any(byte[].class), eq("text/plain"), eq("a.txt"), eq("conv-1"), isNull(),
                    eq("owner-7"));
            Files.deleteIfExists(tempFile);
        }

        @Test
        void overQuota_namesTheQuota_andIsCounted() throws Exception {
            var meters = new SimpleMeterRegistry();
            var counted = new RestAttachmentUpload(attachmentStore, conversationAccessGuard, conversationDescriptorStore,
                    managedExecutor, MAX_UPLOAD_BYTES, MAX_FORWARD_BYTES, meters);
            when(attachmentStore.store(any(byte[].class), any(), any(), any(), any(), any()))
                    .thenThrow(new IAttachmentStore.AttachmentQuotaExceededException("user", "Attachment quota exceeded for user"));
            Path tempFile = Files.createTempFile("test-upload", ".txt");
            Files.write(tempFile, "hello".getBytes());
            FileUpload file = mock(FileUpload.class);
            when(file.fileName()).thenReturn("a.txt");
            when(file.contentType()).thenReturn("text/plain");
            when(file.uploadedFile()).thenReturn(tempFile);

            Response response = captureAsync(ar -> counted.uploadAttachment("conv-1", file, null, ar));

            assertEquals(400, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("ATTACHMENT_REJECTED", body.get("code"));
            assertEquals("user", body.get("quota"));
            assertEquals(1.0, meters.counter("eddi.attachments.quota.rejected", "scope", "user").count());
            Files.deleteIfExists(tempFile);
        }
    }
}
