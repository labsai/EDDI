/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.microsoft.graph;

import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.secrets.SecretAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GraphClientTest {

    private OutboundHttp http;
    private ConnectionResolver resolver;
    private Instance<ConnectionResolver> resolvers;
    private SimpleMeterRegistry meters;
    private List<Duration> slept;
    private GraphClient client;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        http = mock(OutboundHttp.class);
        resolver = mock(ConnectionResolver.class);
        resolvers = mock(Instance.class);
        when(resolvers.isResolvable()).thenReturn(true);
        when(resolvers.get()).thenReturn(resolver);
        when(resolver.resolveService(anyString(), any(), any())).thenReturn(new ResolvedCredential("Authorization", "Bearer app-token"));
        when(resolver.resolve(anyString(), any(), anyString(), any())).thenReturn(new ResolvedCredential("Authorization", "Bearer user-token"));
        meters = new SimpleMeterRegistry();
        slept = new ArrayList<>();
        client = client(2, Duration.ofSeconds(30), 3);
    }

    private GraphClient client(int retries, Duration maxWait, int permits) {
        return new GraphClient(http, resolvers, new ObjectMapper(), meters, GraphClient.DEFAULT_BASE_URL, "Acme Corp", "6.6.0", retries, maxWait,
                permits, Duration.ofMillis(200), slept::add);
    }

    private static OutboundResponse<Object> response(int status, String body, Map<String, List<String>> headers) {
        return new OutboundResponse<>(status, "", headers, URI.create("https://graph.microsoft.com/v1.0/x"), List.of(), body, false);
    }

    private static OutboundResponse<Object> ok(String body) {
        return response(200, body, Map.of());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void answer(OutboundResponse<?>... responses) throws Exception {
        var stub = when(http.send(any(OutboundRequest.class), any(BodyMode.class)));
        for (OutboundResponse<?> response : responses) {
            stub = stub.thenReturn((OutboundResponse) response);
        }
    }

    @SuppressWarnings("unchecked")
    private List<OutboundRequest> sent(int times) throws Exception {
        ArgumentCaptor<OutboundRequest> captor = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http, times(times)).send(captor.capture(), any(BodyMode.class));
        return captor.getAllValues();
    }

    private static GraphCall call() {
        return GraphCall.service("graph-mail", "mailbox@example.com", "test.op");
    }

    @Nested
    class Requests {
        @Test
        void sendsTokenUserAgentAndCallHeadersToTheBaseAndNeverRedirects() throws Exception {
            answer(ok("{\"id\":\"1\"}"));
            JsonNode node = client.getJson(call().withHeader("Prefer", "IdType=\"ImmutableId\""), "/users/a%40b/mailFolders/inbox");
            assertEquals("1", node.path("id").asText());
            OutboundRequest request = sent(1).getFirst();
            assertEquals(URI.create("https://graph.microsoft.com/v1.0/users/a%40b/mailFolders/inbox"), request.uri());
            assertEquals(List.of("Bearer app-token"), request.headers().get("Authorization"));
            assertEquals(List.of("ISV|AcmeCorp|EDDI/6.6.0"), request.headers().get("User-Agent"));
            assertEquals(List.of("IdType=\"ImmutableId\""), request.headers().get("Prefer"));
            assertEquals(RedirectPolicy.NEVER, request.redirectOverride());
        }

        @Test
        void aServiceCallAcceptsClientCredentialsOnlyAndChecksTheTarget() throws Exception {
            answer(ok("{}"));
            client.getJson(call(), "/me");
            verify(resolver).resolveService(eq("${connection:graph-mail}"), eq(URI.create("https://graph.microsoft.com/v1.0/me")),
                    eq(GraphClient.SERVICE_AUTH_TYPES));
            verify(resolver, never()).resolve(anyString(), any(), any(), any());
        }

        @Test
        void aRefusedStoredTokenIsReplacedOnce() throws Exception {
            var stale = new ResolvedCredential("Authorization", "Bearer stale");
            when(resolver.resolveService(anyString(), any(), any())).thenReturn(stale, new ResolvedCredential("Authorization", "Bearer fresh"));
            when(resolver.discardRejectedServiceToken("${connection:graph-mail}", stale)).thenReturn(true);
            answer(response(401, "", Map.of()), ok("{}"));

            client.getJson(call(), "/me");

            assertEquals(List.of("Bearer fresh"), sent(2).get(1).headers().get("Authorization"));
        }

        @Test
        void replacingATokenTakesNoRetry() throws Exception {
            client = client(1, Duration.ofSeconds(60), 3);
            when(resolver.discardRejectedServiceToken(anyString(), any())).thenReturn(true);
            answer(response(401, "", Map.of()), response(503, "", Map.of("Retry-After", List.of("1"))), ok("{}"));

            client.getJson(call(), "/me");

            sent(3);
        }

        @Test
        void aSecondRefusalIsReportedAndNotTriedAgain() throws Exception {
            when(resolver.discardRejectedServiceToken(anyString(), any())).thenReturn(true);
            answer(response(401, "", Map.of()));

            assertEquals(GraphException.Kind.UNAUTHORIZED, assertThrows(GraphException.class, () -> client.getJson(call(), "/me")).kind());
            sent(2);
        }

        @Test
        void aUsersRefusedTokenIsNeverDropped() throws Exception {
            answer(response(401, "", Map.of()));

            assertThrows(GraphException.class, () -> client.getJson(GraphCall.perUser("graph-onedrive", "user-1", null, "drive.list"), "/me/drive"));
            sent(1);
            verify(resolver, never()).discardRejectedServiceToken(anyString(), any());
        }

        @Test
        void aPerUserCallResolvesAsThePrincipal() throws Exception {
            answer(ok("{}"));
            client.getJson(GraphCall.perUser("graph-onedrive", "user-1", null, "drive.list"), "/me/drive");
            verify(resolver).resolve("${connection:graph-onedrive}", URI.create("https://graph.microsoft.com/v1.0/me/drive"), "user-1",
                    SecretAccess.withoutAgent("Microsoft Graph per-user call"));
            verify(resolver, never()).resolveService(anyString(), any(), any());
            assertEquals(List.of("Bearer user-token"), sent(1).getFirst().headers().get("Authorization"));
        }

        @Test
        void aCredentialFailureSendsNothing() throws Exception {
            when(resolver.resolveService(anyString(), any(), any()))
                    .thenThrow(new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT, "bound PER_USER"));
            GraphException e = assertThrows(GraphException.class, () -> client.getJson(call(), "/me"));
            assertEquals(GraphException.Kind.CREDENTIAL, e.kind());
            sent(0);
        }

        @Test
        void rawBytesAreNotRequestedAsJson() throws Exception {
            answer(response(200, null, Map.of()));
            client.getBytes(call(), "/users/x/messages/m/$value", 100);
            assertEquals(List.of("*/*"), sent(1).getFirst().headers().get("Accept"));
        }

        @Test
        void jsonCallsAcceptJson() throws Exception {
            answer(ok("{}"));
            client.getJson(call(), "/me");
            assertEquals(List.of("application/json"), sent(1).getFirst().headers().get("Accept"));
        }

        @Test
        void postTextSendsTheBodyWithItsContentType() throws Exception {
            answer(response(202, "", Map.of()));
            assertEquals(202, client.postText(call(), "/users/x/sendMail", "TUlNRQ==", "text/plain"));
            OutboundRequest request = sent(1).getFirst();
            assertEquals("POST", request.method());
            assertEquals(List.of("text/plain"), request.headers().get("Content-Type"));
            assertEquals("TUlNRQ==", new String(request.body().toBytes()));
        }
    }

    @Nested
    class Links {
        @Test
        void followsALinkOnTheGraphHostUnderTheBase() throws Exception {
            answer(ok("{}"));
            String link = "https://graph.microsoft.com/v1.0/users/x/mailFolders/y/messages/delta?$deltatoken=abc";
            client.getJson(call(), link);
            assertEquals(URI.create(link), sent(1).getFirst().uri());
        }

        @Test
        void refusesEveryLinkOffTheBaseBeforeResolvingACredential() throws Exception {
            for (String link : List.of("https://evil.example.com/v1.0/users", "http://graph.microsoft.com/v1.0/users",
                    "https://graph.microsoft.com/beta/users", "https://graph.microsoft.com/v1.0evil/users",
                    "https://user@graph.microsoft.com/v1.0/users", "https://graph.microsoft.com:8443/v1.0/users",
                    "https://graph.microsoft.com/v1.0/../beta/users", "not a uri at all")) {
                GraphException e = assertThrows(GraphException.class, () -> client.getJson(call(), link), link);
                assertEquals(GraphException.Kind.POLICY, e.kind(), link);
            }
            sent(0);
            verify(resolver, never()).resolveService(anyString(), any(), any());
        }

        @Test
        void aNationalCloudBaseMovesTheHost() throws Exception {
            GraphClient usGov = new GraphClient(http, resolvers, new ObjectMapper(), meters, "https://graph.microsoft.us/v1.0/", "x", "1", 0,
                    Duration.ZERO, 3, Duration.ofMillis(10), slept::add);
            assertEquals(URI.create("https://graph.microsoft.us"), usGov.origin());
            assertThrows(GraphException.class, () -> usGov.getJson(call(), "https://graph.microsoft.com/v1.0/users"));
        }

        @Test
        void refusesAPlaintextBase() {
            assertThrows(IllegalArgumentException.class, () -> new GraphClient(http, resolvers, new ObjectMapper(), meters,
                    "http://graph.microsoft.com/v1.0", "x", "1", 0, Duration.ZERO, 3, Duration.ofMillis(10), slept::add));
        }
    }

    @Nested
    class Throttling {
        @Test
        void waitsExactlyRetryAfterThenSucceeds() throws Exception {
            answer(response(429, "", Map.of("Retry-After", List.of("7"))), ok("{\"ok\":true}"));
            JsonNode node = client.getJson(call(), "/me");
            assertTrue(node.path("ok").asBoolean());
            assertEquals(List.of(Duration.ofSeconds(7)), slept);
            sent(2);
            assertEquals(1.0, meters.counter("eddi.microsoft.graph.throttled", "operation", "test.op").count());
        }

        @Test
        void a503IsRetriedLikeA429() throws Exception {
            answer(response(503, "", Map.of("Retry-After", List.of("2"))), ok("{}"));
            client.getJson(call(), "/me");
            assertEquals(List.of(Duration.ofSeconds(2)), slept);
        }

        @Test
        void aWaitBeyondTheBudgetFailsThrottledWithoutSleeping() throws Exception {
            answer(response(429, "{\"error\":{\"code\":\"ApplicationThrottled\"}}", Map.of("Retry-After", List.of("120"))));
            GraphException e = assertThrows(GraphException.class, () -> client.getJson(call(), "/me"));
            assertEquals(GraphException.Kind.THROTTLED, e.kind());
            assertEquals(Duration.ofSeconds(120), e.retryAfter());
            assertEquals("ApplicationThrottled", e.graphCode());
            assertTrue(e.transientFailure());
            assertTrue(slept.isEmpty());
            sent(1);
        }

        @Test
        void stopsAfterTheRetryCount() throws Exception {
            var throttled = response(429, "", Map.of("Retry-After", List.of("1")));
            answer(throttled, throttled, throttled, ok("{}"));
            GraphException e = assertThrows(GraphException.class, () -> client.getJson(call(), "/me"));
            assertEquals(GraphException.Kind.THROTTLED, e.kind());
            assertEquals(2, slept.size());
            sent(3);
        }

        @Test
        void readsAnHttpDate() {
            Instant now = Instant.parse("2026-11-29T10:00:00Z");
            assertEquals(Duration.ofSeconds(30), GraphClient.retryAfter("Sun, 29 Nov 2026 10:00:30 GMT", now));
            assertEquals(Duration.ZERO, GraphClient.retryAfter("Sun, 29 Nov 2026 09:00:00 GMT", now));
            assertNull(GraphClient.retryAfter("soon", now));
            assertNull(GraphClient.retryAfter(null, now));
        }

        @Test
        void callsForOneKeyShareTheLimit() throws Exception {
            GraphClient single = client(0, Duration.ZERO, 1);
            CountDownLatch inside = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger calls = new AtomicInteger();
            // Only the first request waits; every later one answers at once.
            when(http.send(any(OutboundRequest.class), any(BodyMode.class))).thenAnswer(invocation -> {
                if (calls.getAndIncrement() == 0) {
                    inside.countDown();
                    release.await(5, TimeUnit.SECONDS);
                }
                return ok("{}");
            });
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<JsonNode> first = executor.submit(() -> single.getJson(call(), "/me"));
                assertTrue(inside.await(5, TimeUnit.SECONDS));
                GraphException e = assertThrows(GraphException.class, () -> single.getJson(call(), "/me"));
                assertEquals(GraphException.Kind.THROTTLED, e.kind());
                // Another mailbox is not blocked by this one, while the first still holds its
                // permit: one global semaphore would refuse it here.
                single.getJson(GraphCall.service("graph-mail", "OTHER@example.com", "test.op"), "/me");
                release.countDown();
                first.get(5, TimeUnit.SECONDS);
                // The permit came back.
                single.getJson(call(), "/me");
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }
    }

    @Nested
    class Errors {
        private GraphException failWith(int status, String body) throws Exception {
            answer(response(status, body, Map.of()));
            return assertThrows(GraphException.class, () -> client.getJson(call(), "/me"));
        }

        @Test
        void mapsEachStatus() throws Exception {
            assertEquals(GraphException.Kind.UNAUTHORIZED, failWith(401, "").kind());
        }

        @Test
        void forbiddenKeepsGraphsCodeAndMessage() throws Exception {
            GraphException e = failWith(403, "{\"error\":{\"code\":\"ErrorAccessDenied\",\"message\":\"Access is denied.\"}}");
            assertEquals(GraphException.Kind.FORBIDDEN, e.kind());
            assertEquals("ErrorAccessDenied", e.graphCode());
            assertTrue(e.getMessage().contains("Access is denied."));
        }

        @Test
        void notFound() throws Exception {
            assertEquals(GraphException.Kind.NOT_FOUND, failWith(404, "").kind());
        }

        @Test
        void goneIsAnInvalidCursor() throws Exception {
            assertEquals(GraphException.Kind.CURSOR_INVALID, failWith(410, "").kind());
            assertTrue(GraphClient.isResyncCode("resyncChangesApplyDifferences"));
            assertTrue(GraphClient.isResyncCode("resyncChangesUploadDifferences"));
        }

        @Test
        void aResyncCodeIsAnInvalidCursorWhateverTheStatus() throws Exception {
            assertEquals(GraphException.Kind.CURSOR_INVALID, failWith(400, "{\"error\":{\"code\":\"resyncRequired\"}}").kind());
            assertTrue(GraphClient.isResyncCode("SyncStateNotFound"));
        }

        @Test
        void otherStatuses() throws Exception {
            assertEquals(GraphException.Kind.BAD_REQUEST, failWith(400, "{\"error\":{\"code\":\"BadRequest\"}}").kind());
        }

        @Test
        void serverErrorIsTransient() throws Exception {
            GraphException e = failWith(500, "");
            assertEquals(GraphException.Kind.SERVER, e.kind());
            assertTrue(e.transientFailure());
        }

        @Test
        @SuppressWarnings("unchecked")
        void aTimeoutIsTransportAndNotRetried() throws Exception {
            when(http.send(any(OutboundRequest.class), any(BodyMode.class))).thenThrow(new HttpTimeoutException("slow"));
            GraphException e = assertThrows(GraphException.class, () -> client.postText(call(), "/x", "y", "text/plain"));
            assertEquals(GraphException.Kind.TRANSPORT, e.kind());
            sent(1);
        }

        @Test
        @SuppressWarnings("unchecked")
        void anOversizedBodyIsTooLarge() throws Exception {
            when(http.send(any(OutboundRequest.class), any(BodyMode.class))).thenThrow(new BodyTooLargeException(10));
            GraphException e = assertThrows(GraphException.class, () -> client.getBytes(call(), "/x/$value", 10));
            assertEquals(GraphException.Kind.TOO_LARGE, e.kind());
        }

        @Test
        void neverPutsTheLinkQueryInTheMessage() {
            GraphException e = assertThrows(GraphException.class,
                    () -> client.getJson(call(), "https://evil.example.com/v1.0/x?$deltatoken=SECRET"));
            assertTrue(!e.getMessage().contains("SECRET"), e.getMessage());
        }
    }

    @Nested
    class ContentDownload {

        private static final String CDN = "https://contoso.sharepoint.com/sites/HR/_layouts/15/download.aspx?UniqueId=1&tempauth=secret";

        private OutboundResponse<Object> redirect(String location) {
            return response(302, "", location == null ? Map.of() : Map.of("Location", List.of(location)));
        }

        private OutboundResponse<Object> bytes(int status, byte[] body) {
            return new OutboundResponse<>(status, "", Map.of(), URI.create(CDN), List.of(), body, false);
        }

        @Test
        void holdsThePermitUntilTheRedirectedDownloadEnds() throws Exception {
            GraphClient single = client(0, Duration.ZERO, 1);
            CountDownLatch downloading = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger calls = new AtomicInteger();
            when(http.send(any(OutboundRequest.class), any(BodyMode.class))).thenAnswer(invocation -> {
                int n = calls.getAndIncrement();
                if (n == 0) {
                    return redirect(CDN);
                }
                if (n == 1) {
                    downloading.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return bytes(200, new byte[]{1, 2, 3});
                }
                return ok("{}");
            });
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<byte[]> first = executor.submit(() -> single.downloadContent(call(), "/drives/d1/items/i1/content", 1024));
                assertTrue(downloading.await(5, TimeUnit.SECONDS));
                // The redirected transfer is still running, so the drive's only permit is
                // taken.
                GraphException e = assertThrows(GraphException.class, () -> single.getJson(call(), "/me"));
                assertEquals(GraphException.Kind.THROTTLED, e.kind());
                release.countDown();
                assertEquals(3, first.get(5, TimeUnit.SECONDS).length);
                single.getJson(call(), "/me");
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }

        @Test
        void followsTheOneRedirectWithoutTheToken() throws Exception {
            answer(redirect(CDN), bytes(200, new byte[]{1, 2, 3}));

            byte[] content = client.downloadContent(call(), "/drives/d1/items/i1/content", 1024);

            assertEquals(3, content.length);
            List<OutboundRequest> requests = sent(2);
            OutboundRequest graph = requests.get(0);
            assertEquals(List.of("Bearer app-token"), graph.headers().get("Authorization"));
            assertEquals(List.of("*/*"), graph.headers().get("Accept"));
            OutboundRequest download = requests.get(1);
            assertEquals(URI.create(CDN), download.uri());
            assertNull(download.headers().get("Authorization"), "the pre-authenticated URL must never see the Graph token");
            assertEquals(List.of("ISV|AcmeCorp|EDDI/6.6.0"), download.headers().get("User-Agent"));
            assertEquals(List.of("*/*"), download.headers().get("Accept"));
            assertEquals(RedirectPolicy.NEVER, download.redirectOverride());
            verify(resolver, times(1)).resolveService(anyString(), any(), any());
        }

        @Test
        void sendsNoHeaderOfTheCallToTheDownloadHost() throws Exception {
            answer(redirect(CDN), bytes(200, new byte[]{1}));

            client.downloadContent(call().withHeader("Prefer", "x"), "/drives/d1/items/i1/content", 1024);

            assertNull(sent(2).get(1).headers().get("Prefer"));
        }

        @Test
        void acceptsTheContentStraightFromGraph() throws Exception {
            answer(bytes(200, new byte[]{7}));

            assertEquals(1, client.downloadContent(call(), "/drives/d1/items/i1/content", 1024).length);
            sent(1);
        }

        @Test
        void refusesARedirectThatIsNotHttps() throws Exception {
            answer(redirect("http://contoso.sharepoint.com/file"));

            GraphException e = assertThrows(GraphException.class,
                    () -> client.downloadContent(call(), "/drives/d1/items/i1/content", 1024));
            assertEquals(GraphException.Kind.POLICY, e.kind());
            sent(1);
        }

        @Test
        void refusesARedirectWithUserInfo() throws Exception {
            answer(redirect("https://user:pass@contoso.sharepoint.com/file"));

            GraphException e = assertThrows(GraphException.class,
                    () -> client.downloadContent(call(), "/drives/d1/items/i1/content", 1024));
            assertEquals(GraphException.Kind.POLICY, e.kind());
            sent(1);
        }

        @Test
        void aRedirectWithoutLocationFails() throws Exception {
            answer(redirect(null));

            GraphException e = assertThrows(GraphException.class,
                    () -> client.downloadContent(call(), "/drives/d1/items/i1/content", 1024));
            assertEquals(GraphException.Kind.SERVER, e.kind());
        }

        @Test
        void aMissingDownloadUrlIsRetriedNextRunAndAThrottledOneIsThrottled() throws Exception {
            answer(redirect(CDN), bytes(404, null), redirect(CDN), bytes(429, null));

            assertEquals(GraphException.Kind.SERVER, assertThrows(GraphException.class,
                    () -> client.downloadContent(call(), "/drives/d1/items/i1/content", 1024)).kind(),
                    "Graph just said the file exists; a 404 of its download URL must not let the cursor pass it");
            assertEquals(GraphException.Kind.THROTTLED, assertThrows(GraphException.class,
                    () -> client.downloadContent(call(), "/drives/d1/items/i1/content", 1024)).kind());
        }

        @Test
        void aGoneDownloadUrlIsRetriedNotAnInvalidCursor() throws Exception {
            answer(redirect(CDN), bytes(410, null));

            assertEquals(GraphException.Kind.SERVER, assertThrows(GraphException.class,
                    () -> client.downloadContent(call(), "/drives/d1/items/i1/content", 1024)).kind());
        }

        @Test
        void aGoneFileIsNotFoundNotAnInvalidCursor() throws Exception {
            answer(response(410, "{\"error\":{\"code\":\"itemNotFound\"}}", Map.of()));

            assertEquals(GraphException.Kind.NOT_FOUND, assertThrows(GraphException.class,
                    () -> client.downloadContent(call(), "/drives/d1/items/i1/content", 1024)).kind());
        }

        @Test
        void aDownloadHostThatWantsCredentialsNamesTheTempauthRetirement() throws Exception {
            answer(redirect(CDN), bytes(401, null));

            GraphException e = assertThrows(GraphException.class,
                    () -> client.downloadContent(call(), "/drives/d1/items/i1/content", 1024));
            assertEquals(GraphException.Kind.POLICY, e.kind(), "not the connection's credential, which Graph just accepted");
            assertTrue(e.getMessage().contains("2027-04-01"), e.getMessage());
            assertNull(sent(2).get(1).headers().get("Authorization"));
        }

        @Test
        void contentStraightFromGraphHasTheDownloadDeadline() throws Exception {
            long cap = 25L * 1024 * 1024;
            answer(bytes(200, new byte[]{1}));

            client.downloadContent(call(), "/drives/d1/items/i1/content", cap);

            assertEquals(Duration.ofSeconds(130), sent(1).get(0).timeoutOverride(),
                    "from 2027-04-01 the bytes come on this request, not on a redirect");
        }

        @Test
        void theDownloadHopHasATimeoutForItsSize() throws Exception {
            long cap = 25L * 1024 * 1024;
            answer(redirect(CDN), bytes(200, new byte[]{1}));

            client.downloadContent(call(), "/drives/d1/items/i1/content", cap);

            assertEquals(Duration.ofSeconds(130), GraphClient.downloadTimeout(cap));
            assertEquals(Duration.ofSeconds(130), sent(2).get(1).timeoutOverride());
        }

        @Test
        void otherCallsStillFailOnARedirect() throws Exception {
            answer(redirect(CDN));

            assertThrows(GraphException.class, () -> client.getBytes(call(), "/drives/d1/items/i1/content", 1024));
            sent(1);
        }
    }

    @Test
    void segmentsAreEncoded() {
        assertEquals("a%40b.com", GraphClient.segment("a@b.com"));
        assertEquals("Sent%20Items%2Fx", GraphClient.segment("Sent Items/x"));
    }
}
