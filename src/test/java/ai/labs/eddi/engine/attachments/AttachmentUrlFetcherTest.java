/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.attachments.AttachmentUrlFetcher.Download;
import ai.labs.eddi.engine.attachments.AttachmentUrlFetcher.FetchRefused;
import ai.labs.eddi.engine.attachments.AttachmentUrlFetcher.Reason;
import ai.labs.eddi.engine.attachments.AttachmentUrlFetcher.Slot;
import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AttachmentUrlFetcher} — the by-URL download of WP-4.5: STRICT SSRF on
 * every hop, a body cap, a disk budget and a per-user concurrency limit.
 */
class AttachmentUrlFetcherTest {

    private static final long MB = 1024L * 1024;
    private static final long LARGE_MAX = 100 * MB;
    private static final String USER = "0123456789abcdef01234567";

    @TempDir
    Path base;

    private OutboundHttp http;
    private DocumentWorkDir workDir;
    private AttachmentUrlFetcher fetcher;

    @BeforeEach
    void setUp() {
        http = mock(OutboundHttp.class);
        workDir = new DocumentWorkDir(base, "test-node", "boot-1", 4L * 1024 * MB);
        fetcher = new AttachmentUrlFetcher(http, workDir, settings(LARGE_MAX, 1));
    }

    @AfterEach
    void tearDown() {
        assertEquals(0, workDir.usedBytes(), "every download gives its disk budget back");
    }

    private static LargeUploadSettings settings(long largeMax, int perUser) {
        return new LargeUploadSettings(largeMax, List.of("application/pdf"), perUser, 150, 20 * MB);
    }

    private static OutboundResponse<Path> response(int status, Path body) {
        return new OutboundResponse<>(status, "", Map.of(), URI.create("https://files.example.com/a.pdf"), List.of(), body, false);
    }

    @Nested
    class Parse {

        @ParameterizedTest
        @ValueSource(strings = {"https://files.example.com/report.pdf", "http://files.example.com/a.pdf?x=1", "HTTPS://Files.Example.com/"})
        void acceptsHttpAndHttps(String url) {
            assertEquals(URI.create(url.strip()), AttachmentUrlFetcher.parse(url));
        }

        @ParameterizedTest
        @ValueSource(strings = {"file:///etc/passwd", "ftp://files.example.com/a.pdf", "jar:file:/x!/y", "gopher://h/",
                "/relative/path.pdf", "https:///no-host", "not a url", "   "})
        void refusesEverythingElse(String url) {
            assertThrows(FetchRefused.class, () -> AttachmentUrlFetcher.parse(url));
        }

        @Test
        void refusesNullAndOverlongUrls() {
            assertThrows(FetchRefused.class, () -> AttachmentUrlFetcher.parse(null));
            assertThrows(FetchRefused.class,
                    () -> AttachmentUrlFetcher.parse("https://files.example.com/" + "a".repeat(AttachmentUrlFetcher.MAX_URL_LENGTH)));
        }
    }

    @Nested
    class Fetch {

        @Test
        @SuppressWarnings("unchecked")
        void goesThroughTheDefaultProfileWithItsStrictSsrfPolicyAndTheCap() throws Exception {
            ArgumentCaptor<OutboundRequest> request = ArgumentCaptor.forClass(OutboundRequest.class);
            ArgumentCaptor<BodyMode<Path>> mode = ArgumentCaptor.forClass(BodyMode.class);
            when(http.send(request.capture(), mode.capture())).thenAnswer(invocation -> {
                Path target = workDir.directory().resolve("captured.part");
                Files.write(target, "%PDF-1.7 body".getBytes());
                return response(200, target);
            });

            try (Download download = fetcher.fetch(URI.create("https://files.example.com/a.pdf"))) {
                assertEquals(13, download.size());
                assertTrue(Files.exists(download.path()));
                assertTrue(download.path().startsWith(workDir.directory()), "downloads land in the work directory");
                assertEquals(LARGE_MAX, workDir.usedBytes(), "the cap is reserved from the disk budget while the file exists");
            }

            OutboundRequest sent = request.getValue();
            assertEquals(Profile.DEFAULT, sent.profile(), "STRICT on the URL and every redirect hop comes with the DEFAULT profile");
            assertNull(sent.ssrfOverride(), "the policy is never weakened");
            assertNull(sent.hopValidator(), "the hop check is never replaced");
            assertNull(sent.redirectOverride(), "redirects follow the profile's policy, every hop checked");
            assertNull(sent.additionalHopCheck());
            assertEquals("GET", sent.method());
            assertEquals(Duration.ofSeconds(150), sent.timeoutOverride());
            assertEquals(LARGE_MAX, mode.getValue().maxBytes(), "the body is capped at the large limit");
        }

        @Test
        void closingTheDownloadDeletesTheFile() throws Exception {
            Path[] written = new Path[1];
            when(http.send(any(), any())).thenAnswer(invocation -> {
                written[0] = workDir.directory().resolve("closing.part");
                Files.write(written[0], new byte[]{1, 2, 3});
                return response(200, written[0]);
            });

            fetcher.fetch(URI.create("https://files.example.com/a.pdf")).close();

            assertFalse(Files.exists(written[0]));
        }

        @Test
        void aDownloadThatCannotBeDeletedKeepsItsDiskBudgetUntilItIsGone() throws Exception {
            // A directory with something in it cannot be deleted, on any file system.
            Path stuck = Files.createDirectories(workDir.directory().resolve("stuck.part"));
            Path inside = Files.writeString(stuck.resolve("open"), "x");
            when(http.send(any(), any())).thenAnswer(invocation -> response(200, stuck));

            fetcher.fetch(URI.create("https://files.example.com/a.pdf")).close();

            assertEquals(LARGE_MAX, workDir.usedBytes(), "the bytes are still on disk, so they stay accounted for");

            Files.delete(inside);
            workDir.reserve(1, Duration.ZERO).close();
            assertFalse(Files.exists(stuck), "the next reservation retries the deletion");
        }

        @Test
        void aRefusedDownloadThatCannotBeDeletedKeepsItsDiskBudgetToo() throws Exception {
            Path stuck = Files.createDirectories(workDir.directory().resolve("stuck.part"));
            Path inside = Files.writeString(stuck.resolve("open"), "x");
            when(http.send(any(), any())).thenAnswer(invocation -> response(404, stuck));

            assertThrows(FetchRefused.class, () -> fetcher.fetch(URI.create("https://files.example.com/a.pdf")));

            assertEquals(LARGE_MAX, workDir.usedBytes());

            Files.delete(inside);
            workDir.reserve(1, Duration.ZERO).close();
        }

        @Test
        void aBlockedAddressIsRefusedAndLeavesNothing() throws Exception {
            when(http.send(any(), any())).thenThrow(new OutboundBlockedException("Blocked: 169.254.169.254 is link-local"));

            FetchRefused refused = assertThrows(FetchRefused.class, () -> fetcher.fetch(URI.create("http://metadata.example.com/")));

            assertTrue(refused.getMessage().contains("not allowed"), refused.getMessage());
            assertEquals(Reason.REFUSED, refused.reason());
            assertNoFilesLeft();
        }

        @Test
        void aBodyOverTheCapIsRefusedNamingTheLimit() throws Exception {
            when(http.send(any(), any())).thenThrow(new BodyTooLargeException(LARGE_MAX));

            FetchRefused refused = assertThrows(FetchRefused.class, () -> fetcher.fetch(URI.create("https://files.example.com/big.pdf")));

            assertTrue(refused.getMessage().contains("eddi.attachments.large.max-size-bytes"), refused.getMessage());
            assertNoFilesLeft();
        }

        @Test
        void aStatusOtherThan200IsRefusedAndItsBodyDeleted() throws Exception {
            Path[] written = new Path[1];
            when(http.send(any(), any())).thenAnswer(invocation -> {
                written[0] = workDir.directory().resolve("error.part");
                Files.write(written[0], "<html>not found</html>".getBytes());
                return response(404, written[0]);
            });

            FetchRefused refused = assertThrows(FetchRefused.class, () -> fetcher.fetch(URI.create("https://files.example.com/missing.pdf")));

            assertTrue(refused.getMessage().contains("404"), refused.getMessage());
            assertFalse(Files.exists(written[0]));
        }

        @Test
        void aFullWorkDirectoryIsABusyRefusalAndSendsNothing() throws Exception {
            DocumentWorkDir small = new DocumentWorkDir(base.resolve("small"), "n", "b", 10 * MB);
            AttachmentUrlFetcher tight = new AttachmentUrlFetcher(http, small, settings(LARGE_MAX, 1));

            FetchRefused refused = assertThrows(FetchRefused.class, () -> tight.fetch(URI.create("https://files.example.com/a.pdf")));

            assertEquals(Reason.DISK_BUDGET, refused.reason());
            verify(http, never()).send(any(), any());
        }

        @Test
        void offMeansNoFetch() throws Exception {
            AttachmentUrlFetcher off = new AttachmentUrlFetcher(http, workDir, settings(0, 1));

            assertThrows(FetchRefused.class, () -> off.fetch(URI.create("https://files.example.com/a.pdf")));
            verify(http, never()).send(any(), any());
        }

        private void assertNoFilesLeft() throws Exception {
            try (var files = Files.list(workDir.directory())) {
                assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".part")), "no partial download is left");
            }
        }
    }

    /**
     * The real facade, not a mock: the SSRF policy refuses these before a
     * connection is made.
     */
    @Nested
    class RealSsrfPolicy {

        @ParameterizedTest
        @ValueSource(strings = {"http://127.0.0.1:1/a.pdf", "http://localhost/a.pdf", "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.1/a.pdf", "http://192.168.1.10/a.pdf", "http://[::1]/a.pdf"})
        void privateLoopbackAndMetadataAddressesAreRefused(String url) {
            AttachmentUrlFetcher real = new AttachmentUrlFetcher(OutboundHttp.standalone(Duration.ofSeconds(2)), workDir,
                    settings(LARGE_MAX, 1));

            FetchRefused refused = assertThrows(FetchRefused.class, () -> real.fetch(AttachmentUrlFetcher.parse(url)));

            assertTrue(refused.getMessage().contains("not allowed"), refused.getMessage());
        }
    }

    @Nested
    class PerUserSlots {

        @Test
        void aSecondConcurrentFetchBySameUserIsRefused() {
            try (Slot first = fetcher.acquireSlot(USER)) {
                FetchRefused refused = assertThrows(FetchRefused.class, () -> fetcher.acquireSlot(USER));
                assertEquals(Reason.USER_LIMIT, refused.reason());
                assertTrue(refused.getMessage().contains("max-concurrent-url-fetches-per-user"), refused.getMessage());
            }
            // given back: the next one is admitted, and the map does not keep the user
            try (Slot again = fetcher.acquireSlot(USER)) {
                assertEquals(1, fetcher.inFlight(USER));
            }
            assertEquals(0, fetcher.inFlight(USER));
        }

        @Test
        void otherUsersAreNotAffected() {
            try (Slot first = fetcher.acquireSlot(USER); Slot other = fetcher.acquireSlot("fedcba9876543210fedcba98")) {
                assertEquals(1, fetcher.inFlight(USER));
            }
        }

        @Test
        void theLimitIsConfigurableAndClosingTwiceReleasesOnce() {
            AttachmentUrlFetcher two = new AttachmentUrlFetcher(http, workDir, settings(LARGE_MAX, 2));
            Slot a = two.acquireSlot(USER);
            Slot b = two.acquireSlot(USER);
            assertThrows(FetchRefused.class, () -> two.acquireSlot(USER));
            a.close();
            a.close();
            assertEquals(1, two.inFlight(USER));
            b.close();
            assertEquals(0, two.inFlight(USER));
        }
    }
}
