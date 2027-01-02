/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.rest;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.attachments.AttachmentUrlFetcher;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentRejectedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.LargeUploadSettings;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.rest.RestAttachmentUpload.UrlUploadRequest;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.RequestBodyLimitGuard;
import ai.labs.eddi.modules.llm.impl.DocumentUploadPolicy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.jboss.resteasy.reactive.multipart.FileUpload;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link RestAttachmentUpload}'s large path (WP-4.5): multipart uploads above
 * {@code eddi.attachments.max-size-bytes} streamed with
 * {@link QuotaMode#LARGE_PER_USER}, and uploads by URL.
 * <p>
 * The ordinary limit is 1 KiB and the large one 64 KiB here, so no test writes
 * a big file.
 */
class RestAttachmentLargeUploadTest {

    private static final long MAX_UPLOAD_BYTES = 1024;
    private static final long LARGE_MAX = 64 * 1024;
    private static final String CONVERSATION = "0123456789abcdef01234567";
    private static final String OWNER = "fedcba9876543210fedcba98";
    private static final String AGENT = "aaaaaaaaaaaaaaaaaaaaaaaa";

    @TempDir
    Path tmp;

    private IAttachmentStore store;
    private ConversationAccessGuard guard;
    private IConversationDescriptorStore descriptors;
    private ConversationDescriptor descriptor;
    private ManagedExecutor executor;
    private DocumentProcessing processing;
    private DocumentUploadPolicy policy;
    private OutboundHttp http;
    private DocumentWorkDir workDir;
    private RestAttachmentUpload endpoint;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IAttachmentStore.class);
        guard = mock(ConversationAccessGuard.class);
        when(guard.requireExistingConversationOwner(CONVERSATION)).thenReturn(OWNER);
        descriptors = mock(IConversationDescriptorStore.class);
        descriptor = mock(ConversationDescriptor.class);
        when(descriptor.getAgentResource()).thenReturn(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT + "?version=3"));
        when(descriptors.readDescriptor(any(), any())).thenReturn(descriptor);
        when(descriptors.readDescriptorFromPrimary(any(), any())).thenReturn(descriptor);
        executor = ManagedExecutor.builder().build();
        processing = mock(DocumentProcessing.class);
        when(processing.status(any())).thenReturn(new Status(Phase.NOT_STARTED, 0, null, List.of(), "not started yet."));
        when(processing.request(any(), any(), any())).thenReturn(new Status(Phase.QUEUED, 0, null, List.of(), "queued."));
        policy = mock(DocumentUploadPolicy.class);
        http = mock(OutboundHttp.class);
        workDir = new DocumentWorkDir(tmp.resolve("work"), "node", "boot", 10 * LARGE_MAX);

        endpoint = new RestAttachmentUpload(store, guard, descriptors, executor, MAX_UPLOAD_BYTES, 10 * 1024 * 1024, new SimpleMeterRegistry());
        endpoint.documentProcessing = processing;
        endpoint.uploadPolicy = policy;
        on(LARGE_MAX);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private void on(long largeMax) {
        LargeUploadSettings settings = new LargeUploadSettings(largeMax, List.of("application/pdf"), 1, 150, MAX_UPLOAD_BYTES);
        endpoint.largeUploads = settings;
        endpoint.urlFetcher = new AttachmentUrlFetcher(http, workDir, settings);
    }

    private Response capture(Call call) throws Exception {
        AsyncResponse async = mock(AsyncResponse.class);
        ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);
        CountDownLatch latch = new CountDownLatch(1);
        doAnswer(inv -> {
            latch.countDown();
            return true;
        }).when(async).resume(captor.capture());
        call.invoke(async);
        assertTrue(latch.await(10, TimeUnit.SECONDS), "not resumed");
        return captor.getValue();
    }

    @FunctionalInterface
    interface Call {
        void invoke(AsyncResponse async) throws Exception;
    }

    /** A file that starts like a PDF, {@code size} bytes long. */
    private Path pdfFile(int size) throws Exception {
        byte[] bytes = new byte[size];
        byte[] header = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(header, 0, bytes, 0, header.length);
        for (int i = header.length; i < size; i++) {
            bytes[i] = (byte) ('a' + i % 26);
        }
        Path file = Files.createTempFile(tmp, "upload", ".pdf");
        Files.write(file, bytes);
        return file;
    }

    /** A PNG — content matching its declared type, so only our check refuses it. */
    private Path pngFile(int size) throws Exception {
        byte[] bytes = new byte[size];
        byte[] signature = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        System.arraycopy(signature, 0, bytes, 0, signature.length);
        Path file = Files.createTempFile(tmp, "upload", ".png");
        Files.write(file, bytes);
        return file;
    }

    private static FileUpload upload(Path file, String name, String contentType) {
        FileUpload upload = mock(FileUpload.class);
        when(upload.fileName()).thenReturn(name);
        when(upload.contentType()).thenReturn(contentType);
        when(upload.uploadedFile()).thenReturn(file);
        return upload;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(Response response) {
        return (Map<String, Object>) response.getEntity();
    }

    private void verifyNothingStored() throws Exception {
        verify(store, never()).store(any(byte[].class), any(), any(), any(), any(), any());
        verify(store, never()).store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any());
    }

    @Nested
    class Multipart {

        @Test
        void aLargePdfIsStreamedWithItsExactLengthAsALargePerUserUpload() throws Exception {
            Path file = pdfFile(20_000);
            byte[] expected = Files.readAllBytes(file);
            String[] streamedHash = new String[1];
            when(store.store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
                streamedHash[0] = sha256(((InputStream) inv.getArgument(0)).readAllBytes());
                return new Attachment("ref-large", "big.pdf", "application/pdf", 20_000, CONVERSATION);
            });

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.pdf", "application/pdf"), null, a));

            assertEquals(201, response.getStatus(), String.valueOf(response.getEntity()));
            verify(store).store(any(InputStream.class), eq(20_000L), eq("application/pdf"), eq("big.pdf"), eq(CONVERSATION), isNull(),
                    eq(OWNER), isNull(), eq(QuotaMode.LARGE_PER_USER));
            verify(store, never()).store(any(byte[].class), any(), any(), any(), any(), any());
            assertEquals(sha256(expected), streamedHash[0], "the stored bytes are the uploaded bytes");
            assertEquals("ref-large", body(response).get("storageRef"));
            assertEquals("not_started", body(response).get("processingState"));
            verify(processing, never()).request(any(), any(), any());
        }

        @Test
        void aStoreFailureIsAServerErrorAndARefusalStaysA400() throws Exception {
            Path file = pdfFile(20_000);
            when(store.store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any()))
                    .thenThrow(new AttachmentStoreException("no connection to db-7.internal"))
                    .thenThrow(new AttachmentRejectedException("Attachment is shorter than its declared length"));

            Response failed = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.pdf", "application/pdf"), null, a));
            Response refused = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.pdf", "application/pdf"), null, a));

            assertEquals(500, failed.getStatus());
            assertEquals(Map.of("error", "Failed to store attachment", "code", "ATTACHMENT_UPLOAD_FAILED"), body(failed));
            assertEquals(400, refused.getStatus());
            assertEquals(Map.of("error", "Attachment is shorter than its declared length", "code", "ATTACHMENT_REJECTED"), body(refused));
        }

        @Test
        void aLargeNonPdfIsRefusedAfterItsFirstBytesWithNothingStored() throws Exception {
            // A PNG declared as one: the store's own declared-vs-content check would let
            // it through, so only the large path's type check refuses it.
            Path file = pngFile(20_000);

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.png", "image/png"), null, a));

            assertEquals(400, response.getStatus());
            assertEquals("ATTACHMENT_TYPE_NOT_ALLOWED", body(response).get("code"));
            verifyNothingStored();
        }

        @Test
        void anUndeclaredLargeNonPdfIsRefusedToo() throws Exception {
            Path file = pngFile(20_000);

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.bin", null), null, a));

            assertEquals(400, response.getStatus());
            verifyNothingStored();
        }

        @Test
        void aPdfDeclaredAsAnotherTypeIsRefused() throws Exception {
            Path file = pdfFile(20_000);

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "x.pdf", "image/png"), null, a));

            assertEquals(400, response.getStatus());
            verifyNothingStored();
        }

        @Test
        void aFileAboveTheLargeLimitIsRefusedNamingIt() throws Exception {
            Path file = pdfFile((int) LARGE_MAX + 1);

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "huge.pdf", "application/pdf"), null, a));

            assertEquals(400, response.getStatus());
            assertEquals("ATTACHMENT_TOO_LARGE", body(response).get("code"));
            assertTrue(String.valueOf(body(response).get("error")).contains(String.valueOf(LARGE_MAX)));
            verifyNothingStored();
        }

        @Test
        void offRefusesAboveTheOrdinaryLimitAsBefore() throws Exception {
            on(0);
            Path file = pdfFile(20_000);

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.pdf", "application/pdf"), null, a));

            assertEquals(400, response.getStatus());
            assertEquals("ATTACHMENT_TOO_LARGE", body(response).get("code"));
            assertTrue(String.valueOf(body(response).get("error")).contains("max " + MAX_UPLOAD_BYTES));
            verifyNothingStored();
        }

        @Test
        void aSmallFileKeepsTheOrdinaryPath() throws Exception {
            Path file = pdfFile(500);
            when(store.store(any(byte[].class), any(), any(), any(), any(), any()))
                    .thenReturn(new Attachment("ref-small", "s.pdf", "application/pdf", 500, CONVERSATION));

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "s.pdf", "application/pdf"), null, a));

            assertEquals(201, response.getStatus());
            verify(store, never()).store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any());
            assertFalse(body(response).containsKey("processingState"), "the ordinary answer is unchanged");
        }

        @Test
        void aConversationWithoutAUserCannotTakeALargeUpload() throws Exception {
            when(guard.requireExistingConversationOwner(CONVERSATION)).thenReturn(null);
            when(descriptor.getUserId()).thenReturn(null);
            Path file = pdfFile(20_000);

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.pdf", "application/pdf"), null, a));

            assertEquals(400, response.getStatus());
            verifyNothingStored();
        }

        @Test
        void aFullUserQuotaIsA400NamingTheQuota() throws Exception {
            Path file = pdfFile(20_000);
            when(store.store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any()))
                    .thenThrow(new AttachmentQuotaExceededException("user", "Per-user quota exceeded"));

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.pdf", "application/pdf"), null, a));

            assertEquals(400, response.getStatus());
            assertEquals("user", body(response).get("quota"));
        }

        @Test
        void processingIsRequestedWhenTheAgentAsksForItOnUpload() throws Exception {
            when(policy.processOnUpload(AGENT, 3)).thenReturn(true);
            Path file = pdfFile(20_000);
            when(store.store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(new Attachment("ref-large", "big.pdf", "application/pdf", 20_000, CONVERSATION));

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "big.pdf", "application/pdf"), null, a));

            assertEquals(201, response.getStatus());
            verify(processing).request("ref-large", CONVERSATION, OWNER);
            assertEquals("queued", body(response).get("processingState"));
        }
    }

    /**
     * A permanent delete records the conversation's tombstone, then removes its
     * attachments. A file committed after that scan would survive the delete.
     */
    @Nested
    class DeletedWhileStoring {

        private ErasureGuard erasure;

        @BeforeEach
        void guardAndStore() throws Exception {
            erasure = mock(ErasureGuard.class);
            endpoint.erasureGuard = erasure;
            when(policy.processOnUpload(AGENT, 3)).thenReturn(true);
            when(store.store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
                // The tombstone and the attachment scan happen while the bytes stream.
                when(erasure.isConversationErased(CONVERSATION)).thenReturn(true);
                return new Attachment("ref-late", "a.pdf", "application/pdf", 20_000, CONVERSATION);
            });
            when(store.store(any(byte[].class), any(), any(), any(), any(), any())).thenAnswer(inv -> {
                when(erasure.isConversationErased(CONVERSATION)).thenReturn(true);
                return new Attachment("ref-late", "a.pdf", "application/pdf", 500, CONVERSATION);
            });
            when(store.delete("ref-late", CONVERSATION)).thenReturn(true);
        }

        private void assertDropped(Response response) throws Exception {
            assertEquals(404, response.getStatus(), String.valueOf(response.getEntity()));
            assertEquals("CONVERSATION_NOT_FOUND", body(response).get("code"));
            verify(store).delete("ref-late", CONVERSATION);
            verify(processing, never()).request(any(), any(), any());
            verify(store, never()).setPageCount(any(), anyInt());
        }

        @ParameterizedTest
        @ValueSource(ints = {500, 20_000})
        void aMultipartUploadIsRemovedAgain(int size) throws Exception {
            Path file = pdfFile(size);

            assertDropped(capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "a.pdf", "application/pdf"), null, a)));
        }

        @ParameterizedTest
        @ValueSource(ints = {500, 20_000})
        void anUploadByUrlIsRemovedAgain(int size) throws Exception {
            byte[] pdf = Files.readAllBytes(pdfFile(size));
            when(http.send(any(), any())).thenAnswer(inv -> {
                Path target = workDir.directory().resolve("late-" + System.nanoTime() + ".part");
                Files.write(target, pdf);
                return new OutboundResponse<>(200, "OK", Map.of(), URI.create("https://files.example.com/a.pdf"), List.of(), target, false);
            });

            assertDropped(capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("https://files.example.com/a.pdf", null), null, a)));
        }

        @Test
        void anUnreadableTombstoneStoreKeepsNothing() throws Exception {
            when(store.store(any(byte[].class), any(), any(), any(), any(), any()))
                    .thenReturn(new Attachment("ref-late", "a.pdf", "application/pdf", 500, CONVERSATION));
            when(erasure.isConversationErased(CONVERSATION)).thenThrow(new IllegalStateException("store down"));
            Path file = pdfFile(500);

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "a.pdf", "application/pdf"), null, a));

            assertEquals(503, response.getStatus(), String.valueOf(response.getEntity()));
            verify(store).delete("ref-late", CONVERSATION);
        }

        @Test
        void aFileThatCannotBeRemovedIsNotReportedAsDropped() throws Exception {
            when(store.delete("ref-late", CONVERSATION)).thenThrow(new IAttachmentStore.AttachmentStoreException("down"));
            Path file = pdfFile(500);

            Response response = capture(a -> endpoint.uploadAttachment(CONVERSATION, upload(file, "a.pdf", "application/pdf"), null, a));

            assertEquals(500, response.getStatus(), String.valueOf(response.getEntity()));
        }
    }

    @Nested
    class FromUrl {

        private void serve(byte[] bytes) throws Exception {
            when(http.send(any(), any())).thenAnswer(inv -> {
                Path target = workDir.directory().resolve("served-" + System.nanoTime() + ".part");
                Files.write(target, bytes);
                return new OutboundResponse<>(200, "OK", Map.of("content-type", List.of("application/pdf")),
                        URI.create("https://files.example.com/report.pdf"), List.of(), target, false);
            });
        }

        @Test
        void offAnswers404AndFetchesNothing() throws Exception {
            on(0);

            Response response = capture(
                    a -> endpoint.uploadAttachmentFromUrl(CONVERSATION, new UrlUploadRequest("https://files.example.com/a.pdf", null), null, a));

            assertEquals(404, response.getStatus());
            verifyNoInteractions(http);
        }

        @Test
        void aLargeFetchedPdfIsStoredAsALargeUploadAndTheDownloadDeleted() throws Exception {
            byte[] pdf = Files.readAllBytes(pdfFile(20_000));
            serve(pdf);
            when(store.store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(new Attachment("ref-url", "report.pdf", "application/pdf", 20_000, CONVERSATION));

            Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("https://files.example.com/docs/report.pdf?token=secret", null), null, a));

            assertEquals(201, response.getStatus(), String.valueOf(response.getEntity()));
            verify(store).store(any(InputStream.class), eq(20_000L), eq("application/pdf"), eq("report.pdf"), eq(CONVERSATION), isNull(),
                    eq(OWNER), isNull(), eq(QuotaMode.LARGE_PER_USER));
            assertEquals(0, workDir.usedBytes(), "the disk budget is given back");
            try (var left = Files.list(workDir.directory())) {
                assertTrue(left.noneMatch(p -> p.getFileName().toString().endsWith(".part")), "the download is deleted");
            }
        }

        @Test
        void aSmallFetchedPdfTakesTheOrdinaryStore() throws Exception {
            serve(Files.readAllBytes(pdfFile(500)));
            when(store.store(any(byte[].class), any(), any(), any(), any(), any()))
                    .thenReturn(new Attachment("ref-small", "named.pdf", "application/pdf", 500, CONVERSATION));

            Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("https://files.example.com/x", "named.pdf"), null, a));

            assertEquals(201, response.getStatus());
            verify(store).store(any(byte[].class), eq("application/pdf"), eq("named.pdf"), eq(CONVERSATION), isNull(), eq(OWNER));
        }

        @Test
        void aStoreFailureIsAServerErrorForASmallAndALargeFile() throws Exception {
            when(store.store(any(byte[].class), any(), any(), any(), any(), any()))
                    .thenThrow(new AttachmentStoreException("no connection to db-7.internal"));
            when(store.store(any(InputStream.class), anyLong(), any(), any(), any(), any(), any(), any(), any()))
                    .thenThrow(new AttachmentStoreException("no connection to db-7.internal"));
            for (int size : new int[]{500, 20_000}) {
                serve(Files.readAllBytes(pdfFile(size)));

                Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                        new UrlUploadRequest("https://files.example.com/x", "named.pdf"), null, a));

                assertEquals(500, response.getStatus());
                assertEquals(Map.of("error", "Failed to store attachment", "code", "ATTACHMENT_UPLOAD_FAILED"), body(response));
            }
        }

        @Test
        void theResponseContentTypeIsNotTrusted() throws Exception {
            // Served as application/pdf, but the bytes are an HTML page.
            serve("<html><body>login</body></html>".repeat(100).getBytes(StandardCharsets.UTF_8));

            Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("https://files.example.com/a.pdf", null), null, a));

            assertEquals(400, response.getStatus());
            assertEquals("ATTACHMENT_TYPE_NOT_ALLOWED", body(response).get("code"));
            verifyNothingStored();
        }

        @Test
        void aRefusedAddressIsA400WithNothingStored() throws Exception {
            when(http.send(any(), any())).thenThrow(new OutboundBlockedException("Blocked: loopback"));

            Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("http://internal.example.com/a.pdf", null), null, a));

            assertEquals(400, response.getStatus());
            assertEquals("URL_UPLOAD_REFUSED", body(response).get("code"));
            verifyNothingStored();
        }

        @Test
        void aNonHttpUrlIsRefusedBeforeAnyFetch() throws Exception {
            Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("file:///etc/passwd", null), null, a));

            assertEquals(400, response.getStatus());
            verifyNoInteractions(http);
        }

        @Test
        void aSecondConcurrentFetchBySameUserIsRefused() throws Exception {
            CountDownLatch inside = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            byte[] pdf = Files.readAllBytes(pdfFile(500));
            when(http.send(any(), any())).thenAnswer(inv -> {
                inside.countDown();
                release.await(10, TimeUnit.SECONDS);
                Path target = workDir.directory().resolve("slow.part");
                Files.write(target, pdf);
                return new OutboundResponse<>(200, "OK", Map.of(), URI.create("https://files.example.com/a.pdf"), List.of(), target, false);
            });
            when(store.store(any(byte[].class), any(), any(), any(), any(), any()))
                    .thenReturn(new Attachment("ref-1", "a.pdf", "application/pdf", 500, CONVERSATION));
            AsyncResponse first = mock(AsyncResponse.class);
            CountDownLatch firstDone = new CountDownLatch(1);
            doAnswer(inv -> {
                firstDone.countDown();
                return true;
            }).when(first).resume(any(Response.class));

            endpoint.uploadAttachmentFromUrl(CONVERSATION, new UrlUploadRequest("https://files.example.com/a.pdf", null), null, first);
            assertTrue(inside.await(10, TimeUnit.SECONDS));
            Response second = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("https://files.example.com/b.pdf", null), null, a));
            release.countDown();
            assertTrue(firstDone.await(10, TimeUnit.SECONDS));

            assertEquals(429, second.getStatus());
            assertEquals("URL_UPLOAD_BUSY", body(second).get("code"));
            // the slot is given back: a third fetch is admitted
            serve(pdf);
            Response third = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("https://files.example.com/c.pdf", null), null, a));
            assertEquals(201, third.getStatus());
        }

        @Test
        void aFullWorkDirectoryIsA503AndFetchesNothing() throws Exception {
            try (var taken = workDir.reserve(10 * LARGE_MAX, Duration.ZERO)) {
                Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                        new UrlUploadRequest("https://files.example.com/a.pdf", null), null, a));

                assertEquals(503, response.getStatus());
                assertEquals("URL_UPLOAD_BUSY", body(response).get("code"));
            }
            verifyNoInteractions(http);
        }

        @ParameterizedTest
        @ValueSource(ints = {500, 20_000})
        void aConversationDeletedDuringTheDownloadStoresNothing(int size) throws Exception {
            serve(Files.readAllBytes(pdfFile(size)));
            when(descriptors.readDescriptorFromPrimary(any(), any())).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));

            Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("https://files.example.com/a.pdf", null), null, a));

            assertEquals(404, response.getStatus());
            assertEquals("CONVERSATION_NOT_FOUND", body(response).get("code"));
            verifyNothingStored();
            assertEquals(0, workDir.usedBytes(), "the disk budget is given back");
        }

        @Test
        void aConversationWithoutAUserCannotFetch() throws Exception {
            when(guard.requireExistingConversationOwner(CONVERSATION)).thenReturn(null);
            when(descriptor.getUserId()).thenReturn(null);

            Response response = capture(a -> endpoint.uploadAttachmentFromUrl(CONVERSATION,
                    new UrlUploadRequest("https://files.example.com/a.pdf", null), null, a));

            assertEquals(400, response.getStatus());
            verifyNoInteractions(http);
        }

        @Test
        void theFileNameComesFromTheUrlPathWithoutItsQuery() {
            assertEquals("report.pdf", RestAttachmentUpload.fileNameFor(null, URI.create("https://h/a/report.pdf?sig=abc")));
            assertEquals("document", RestAttachmentUpload.fileNameFor(" ", URI.create("https://h/")));
            assertEquals("a_b.pdf", RestAttachmentUpload.fileNameFor("a/b.pdf", URI.create("https://h/")));
        }
    }

    /** {@code GET /conversations/attachment-limits}: what a file picker checks. */
    @Nested
    @DisplayName("the attachment limits")
    class Limits {

        @Test
        @DisplayName("on: both sizes, the types and uploads by URL")
        void on() {
            assertEquals(new RestAttachmentUpload.AttachmentLimits(MAX_UPLOAD_BYTES, 5, LARGE_MAX, List.of("application/pdf"), true, 0),
                    endpoint.getAttachmentLimits());
        }

        @Test
        @DisplayName("off: the ordinary limit only")
        void off() {
            RestAttachmentLargeUploadTest.this.on(0);

            assertEquals(new RestAttachmentUpload.AttachmentLimits(MAX_UPLOAD_BYTES, 5, 0, List.of(), false, 0),
                    endpoint.getAttachmentLimits());
        }

        @Test
        @DisplayName("a large size the HTTP layer cannot carry is reported as none; uploads by URL stay available")
        void cappedByTheHttpLayer() {
            endpoint.bodyLimitGuard = mock(RequestBodyLimitGuard.class);
            when(endpoint.bodyLimitGuard.reachableUploadBytes(MAX_UPLOAD_BYTES, false)).thenReturn((long) MAX_UPLOAD_BYTES);
            when(endpoint.bodyLimitGuard.reachableUploadBytes(LARGE_MAX, true)).thenReturn((long) MAX_UPLOAD_BYTES);

            var limits = endpoint.getAttachmentLimits();

            assertEquals(0, limits.largeMaxSizeBytes());
            assertEquals(MAX_UPLOAD_BYTES, limits.maxSizeBytes());
            assertTrue(limits.urlUploads());
        }

        @Test
        @DisplayName("the body an endpoint taking files inline accepts, as the guard enforces it")
        void inlineBodyLimit() {
            endpoint.bodyLimitGuard = mock(RequestBodyLimitGuard.class);
            when(endpoint.bodyLimitGuard.effectiveLimit()).thenReturn(29_010_604L);

            assertEquals(29_010_604L, endpoint.getAttachmentLimits().maxJsonBodyBytes());
        }

        @Test
        @DisplayName("the operator's cap per message; a non-positive one means no cap")
        void maxPerTurn() {
            endpoint.maxPerTurn = 12;
            assertEquals(12, endpoint.getAttachmentLimits().maxPerTurn());
            endpoint.maxPerTurn = -1;
            assertEquals(0, endpoint.getAttachmentLimits().maxPerTurn());
        }
    }
}
