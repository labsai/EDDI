/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import io.quarkus.runtime.configuration.MemorySize;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.quarkus.vertx.http.runtime.filters.Filters;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigInteger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RequestBodyLimitGuard} — the global body limit was raised to 60 MB for
 * knowledge-base file uploads, and with it for every other endpoint.
 */
@DisplayName("RequestBodyLimitGuard")
class RequestBodyLimitGuardTest {

    private static final long MB = 1024L * 1024;

    private static RequestBodyLimitGuard guard() {
        var guard = new RequestBodyLimitGuard();
        guard.defaultMaxBodySize = new MemorySize(BigInteger.valueOf(25 * MB));
        guard.globalMaxBodySize = new MemorySize(BigInteger.valueOf(60 * MB));
        return guard;
    }

    private static RoutingContext request(String method, String path, Long contentLength) {
        return request(method, path, contentLength, null, HttpVersion.HTTP_1_1, true);
    }

    private static RoutingContext request(String method, String path, Long contentLength, String transferEncoding,
                                          HttpVersion version, boolean ended) {
        RoutingContext context = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        HttpServerResponse response = mock(HttpServerResponse.class);
        when(context.request()).thenReturn(request);
        when(context.response()).thenReturn(response);
        when(context.normalizedPath()).thenReturn(path);
        when(request.method()).thenReturn(HttpMethod.valueOf(method));
        when(request.getHeader(HttpHeaders.CONTENT_LENGTH))
                .thenReturn(contentLength == null ? null : contentLength.toString());
        when(request.getHeader(HttpHeaders.TRANSFER_ENCODING)).thenReturn(transferEncoding);
        when(request.version()).thenReturn(version);
        when(request.isEnded()).thenReturn(ended);
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(response.putHeader(any(CharSequence.class), any(CharSequence.class))).thenReturn(response);
        return context;
    }

    @Test
    @DisplayName("refuses a chunked body on an ordinary endpoint, before any of it is read")
    void refusesAChunkedBody() {
        // Content-Length was the only thing judged, so a client that simply omitted
        // it was buffered up to the global 60 MB on every endpoint.
        RoutingContext context = request("POST", "/agentstore/agents", null, "chunked", HttpVersion.HTTP_1_1,
                false);

        guard().handle(context);

        verify(context.response()).setStatusCode(411);
        verify(context.response()).putHeader(HttpHeaders.CONNECTION, "close");
        verify(context, never()).next();
    }

    @Test
    @DisplayName("an HTTP/2 GET that has not ended yet when the filter runs is not taken for an unsized body")
    void allowsAnUnendedHttp2Get() {
        // A bodyless GET is not yet ended when a filter sees it, so "HTTP/2 and not
        // ended" refused ordinary reads: agent sync's GETs to another instance, sent
        // over h2c by the JDK client, came back 411 and the sync failed with 502.
        RoutingContext context = request("GET", "/agentstore/agents/abc/currentversion", null, null,
                HttpVersion.HTTP_2, false);

        guard().handle(context);

        verify(context).next();
        verify(context.response(), never()).setStatusCode(anyInt());
    }

    @Test
    @DisplayName("an HTTP/2 refusal carries no Connection header, which HTTP/2 forbids")
    void anHttp2RefusalHasNoConnectionHeader() {
        // The JDK client discards a response carrying one as malformed, so the
        // caller saw a protocol error instead of the 413.
        RoutingContext context = request("PUT", "/agentstore/agents/abc", 40 * MB, null, HttpVersion.HTTP_2, false);

        guard().handle(context);

        verify(context.response()).setStatusCode(413);
        verify(context.response(), never()).putHeader(eq(HttpHeaders.CONNECTION), any(CharSequence.class));
        verify(context.response()).end(anyString());
    }

    @Test
    @DisplayName("an HTTP/2 request with no body at all passes")
    void allowsABodylessHttp2Request() {
        RoutingContext context = request("POST", "/agents/abc/end", null, null, HttpVersion.HTTP_2, true);

        guard().handle(context);

        verify(context).next();
    }

    @Test
    @DisplayName("the upload may stream its body without a length, under the global ceiling")
    void theUploadMayBeChunked() {
        RoutingContext context = request("POST", "/ragstore/rags/5a8b1c2d/sources/src-1/files", null, "chunked",
                HttpVersion.HTTP_1_1, false);

        guard().handle(context);

        verify(context).next();
    }

    @Test
    @DisplayName("refusing unsized bodies can be turned off for a client that cannot send a length")
    void unsizedRefusalCanBeTurnedOff() {
        var guard = guard();
        guard.refuseUnsizedBodies = false;
        RoutingContext context = request("POST", "/agentstore/agents", null, "chunked", HttpVersion.HTTP_1_1,
                false);

        guard.handle(context);

        verify(context).next();
    }

    @Test
    @DisplayName("a refusal closes the connection rather than draining the body")
    void aRefusalClosesTheConnection() {
        RoutingContext context = request("PUT", "/agentstore/agents/abc", 40 * MB);

        guard().handle(context);

        verify(context.response()).putHeader(HttpHeaders.CONNECTION, "close");
    }

    @Test
    @DisplayName("an attachment at the attachment limit fits, base64 and all")
    void theLimitMakesRoomForTheLargestAttachment() {
        // 20 MiB base64-encoded is about 27.96 M characters: a 25 MB limit refused
        // inline attachments the attachment validator itself accepts.
        var guard = guard();
        long base64Of20MiB = (20L * MB / 3 + 1) * 4;

        assertTrue(guard.effectiveLimit() > base64Of20MiB, "limit " + guard.effectiveLimit());
        assertTrue(guard.effectiveLimit() <= guard.globalMaxBodySize.asLongValue(),
                "and the HTTP layer's own ceiling lets it through");
        assertNull(guard.ceilingConflict(), "the shipped settings agree");
    }

    @Test
    @DisplayName("an attachment limit the HTTP ceiling cannot carry is reported, naming both settings")
    void anAttachmentLimitAboveTheCeilingIsReported() {
        // 60 MiB base64-encoded is over 80 MB, and quarkus.http.limits.max-body-size
        // (60M) refuses the request before this guard, or the attachment validator
        // with its advice, is ever reached: raising the attachment limit alone buys
        // a bare 413.
        var guard = guard();
        guard.attachmentMaxBytes = 60 * MB;

        String conflict = guard.ceilingConflict();

        assertNotNull(conflict);
        assertTrue(conflict.contains("eddi.attachments.max-size-bytes"), conflict);
        assertTrue(conflict.contains("quarkus.http.limits.max-body-size"), conflict);
        assertTrue(conflict.contains("at least 82M"), "the ceiling it would take: " + conflict);
        assertEquals(guard.globalMaxBodySize.asLongValue(), guard.effectiveLimit(),
                "the guard never claims more than the ceiling lets through");
    }

    @Test
    @DisplayName("the upload exemption holds under quarkus.http.root-path")
    void theExemptionHoldsUnderARootPath() {
        var guard = guard();
        guard.rootPath = "/eddi";
        RoutingContext upload = request("POST", "/eddi/ragstore/rags/5a8b1c2d/sources/src-1/files", 40 * MB);
        RoutingContext other = request("PUT", "/eddi/agentstore/agents/abc", 40 * MB);

        guard.handle(upload);
        guard.handle(other);

        verify(upload).next();
        verify(other.response()).setStatusCode(413);
    }

    @Test
    @DisplayName("it is registered as a Vert.x filter, which Quarkus runs before any route reads a body")
    void isRegisteredAsAFilter() {
        // Quarkus runs every handler registered through Filters ahead of the
        // application's routes, the REST layer's body reading among them — the
        // same mechanism HttpMethodGuard relies on. Proving that ordering end to end
        // needs a booted application (a @QuarkusTest), which needs the Docker-backed
        // dev services this unit suite does not have; what can be proven here is that
        // the guard puts itself in that chain, below HttpMethodGuard. Both register
        // on one Filters, and the order is read from what each actually passed —
        // higher runs first — rather than from the two constants, which says
        // nothing about what register() does with them.
        Filters filters = mock(Filters.class);

        new HttpMethodGuard().register(filters);
        guard().register(filters);

        ArgumentCaptor<Integer> priorities = ArgumentCaptor.forClass(Integer.class);
        verify(filters, times(2)).register(any(), priorities.capture());
        int methodGuard = priorities.getAllValues().get(0);
        int bodyGuard = priorities.getAllValues().get(1);
        assertEquals(RequestBodyLimitGuard.PRIORITY, bodyGuard);
        assertTrue(bodyGuard < methodGuard, "a refused method must be turned away before its body is sized: "
                + bodyGuard + " is not below " + methodGuard);
    }

    @Test
    @DisplayName("refuses a large body on an ordinary endpoint before it is read")
    void refusesALargeJsonBody() {
        RoutingContext context = request("PUT", "/agentstore/agents/abc", 40 * MB);

        guard().handle(context);

        verify(context.response()).setStatusCode(413);
        verify(context.response()).end(anyString());
        verify(context, never()).next();
    }

    @Test
    @DisplayName("lets a knowledge base's file upload carry a large body")
    void allowsTheFileUpload() {
        RoutingContext context = request("POST", "/ragstore/rags/5a8b1c2d/sources/src-1/files", 40 * MB);

        guard().handle(context);

        verify(context).next();
        verify(context.response(), never()).setStatusCode(anyInt());
    }

    @Test
    @DisplayName("only the upload itself: another method on the same path is held to the default")
    void onlyThePostIsExempt() {
        RoutingContext context = request("PUT", "/ragstore/rags/5a8b1c2d/sources/src-1/files", 40 * MB);

        guard().handle(context);

        verify(context.response()).setStatusCode(413);
    }

    @Test
    @DisplayName("lets an ordinary body through")
    void allowsASmallBody() {
        RoutingContext context = request("PUT", "/agentstore/agents/abc", 10 * MB);

        guard().handle(context);

        verify(context).next();
    }

    @Test
    @DisplayName("the public Slack webhooks are held to eddi.slack.max-body-bytes before their body is read")
    void slackWebhooksHaveASmallLimit() {
        RoutingContext events = request("POST", "/integrations/slack/events", 2 * MB);
        RoutingContext interactive = request("POST", "/eddi/integrations/slack/interactive", 2 * MB);
        RoutingContext small = request("POST", "/integrations/slack/events", 4096L);
        RoutingContext other = request("POST", "/integrations/webhook/abc", 2 * MB);
        RequestBodyLimitGuard rooted = guard();
        rooted.rootPath = "/eddi";

        guard().handle(events);
        rooted.handle(interactive);
        guard().handle(small);
        guard().handle(other);

        verify(events.response()).setStatusCode(413);
        verify(events, never()).next();
        verify(interactive.response()).setStatusCode(413);
        verify(small).next();
        verify(other).next();
    }

    @Test
    @DisplayName("leaves a request without a declared length to the global ceiling")
    void leavesChunkedRequestsAlone() {
        RoutingContext context = request("POST", "/agentstore/agents", null);

        guard().handle(context);

        verify(context).next();
    }

    /**
     * WP-4.5: the multipart attachment route's size carve-out, active only while
     * large uploads are on; unsized bodies stay refused (plan decision P19).
     */
    @Nested
    @DisplayName("large attachment uploads")
    class LargeAttachmentUploads {

        private static final String UPLOAD = "/conversations/0123456789abcdef01234567/attachments";

        private RequestBodyLimitGuard largeGuard(long largeMaxBytes) {
            RequestBodyLimitGuard guard = guard();
            guard.globalMaxBodySize = new MemorySize(BigInteger.valueOf(600 * MB));
            guard.largeUploadMaxBytes = largeMaxBytes;
            return guard;
        }

        @Test
        @DisplayName("off, sized: a body above the ordinary limit is refused with 413, as on main")
        void offSizedIsRefused() {
            RoutingContext context = request("POST", UPLOAD, 100 * MB);

            largeGuard(0).handle(context);

            verify(context.response()).setStatusCode(413);
            verify(context, never()).next();
        }

        @Test
        @DisplayName("off: the large framing allowance does not apply either, even where it would exceed the ordinary limit")
        void offAddsNoFramingAllowance() {
            RequestBodyLimitGuard guard = largeGuard(0);
            guard.defaultMaxBodySize = new MemorySize(BigInteger.valueOf(512 * 1024));
            guard.attachmentMaxBytes = 0;
            RoutingContext context = request("POST", UPLOAD, 800L * 1024);

            guard.handle(context);

            verify(context.response()).setStatusCode(413);
            verify(context, never()).next();
        }

        @Test
        @DisplayName("off, unsized: a chunked body is refused with 411, as on main")
        void offUnsizedIsRefused() {
            RoutingContext context = request("POST", UPLOAD, null, "chunked", HttpVersion.HTTP_1_1, false);

            largeGuard(0).handle(context);

            verify(context.response()).setStatusCode(411);
            verify(context, never()).next();
        }

        @Test
        @DisplayName("on, sized: a body up to the large limit plus the multipart framing passes")
        void onSizedPasses() {
            RoutingContext context = request("POST", UPLOAD, 500 * MB + 512 * 1024);

            largeGuard(500 * MB).handle(context);

            verify(context).next();
            verify(context.response(), never()).setStatusCode(anyInt());
        }

        @Test
        @DisplayName("on, sized: a body above the large limit plus 1 MB is refused with 413")
        void onSizedAboveTheLargeLimitIsRefused() {
            RoutingContext context = request("POST", UPLOAD, 501 * MB + 1);

            largeGuard(500 * MB).handle(context);

            verify(context.response()).setStatusCode(413);
            verify(context, never()).next();
        }

        @Test
        @DisplayName("on, unsized: a chunked body is still refused with 411 — the reservation needs a length")
        void onUnsizedIsRefused() {
            RoutingContext context = request("POST", UPLOAD, null, "chunked", HttpVersion.HTTP_1_1, false);

            largeGuard(500 * MB).handle(context);

            verify(context.response()).setStatusCode(411);
            verify(context, never()).next();
        }

        @Test
        @DisplayName("on: from-url, other attachment paths and other methods keep the ordinary limit")
        void onlyThePostToTheUploadRouteIsCarvedOut() {
            RequestBodyLimitGuard guard = largeGuard(500 * MB);
            for (RoutingContext context : new RoutingContext[]{request("POST", UPLOAD + "/from-url", 100 * MB),
                    request("PUT", UPLOAD, 100 * MB), request("POST", UPLOAD + "/abc/structure", 100 * MB),
                    request("POST", "/agentstore/agents", 100 * MB)}) {
                guard.handle(context);
                verify(context.response()).setStatusCode(413);
                verify(context, never()).next();
            }
        }

        @Test
        @DisplayName("on: never above the HTTP layer's ceiling")
        void neverAboveTheCeiling() {
            RequestBodyLimitGuard guard = largeGuard(500 * MB);
            guard.globalMaxBodySize = new MemorySize(BigInteger.valueOf(60 * MB));

            assertEquals(60 * MB, guard.largeUploadLimit());
        }

        @Test
        @DisplayName("the file size a client is told leaves room for the multipart framing under every body limit")
        void reachableUploadBytes() {
            RequestBodyLimitGuard guard = largeGuard(500 * MB);
            assertEquals(500 * MB, guard.reachableUploadBytes(500 * MB, true));
            assertEquals(20 * MB, guard.reachableUploadBytes(20 * MB, false));

            guard.globalMaxBodySize = new MemorySize(BigInteger.valueOf(60 * MB));
            assertEquals(59 * MB, guard.reachableUploadBytes(500 * MB, true), "the ceiling refuses anything larger");
            assertEquals(0, guard.reachableUploadBytes(0, false));
        }

        @Test
        @DisplayName("a large limit the HTTP ceiling cannot carry is reported, naming both settings")
        void reportsACeilingConflict() {
            RequestBodyLimitGuard guard = largeGuard(500 * MB);
            guard.globalMaxBodySize = new MemorySize(BigInteger.valueOf(60 * MB));

            String conflict = guard.largeUploadCeilingConflict();

            assertNotNull(conflict);
            assertTrue(conflict.contains("eddi.attachments.large.max-size-bytes"), conflict);
            assertTrue(conflict.contains("quarkus.http.limits.max-body-size"), conflict);
            assertTrue(conflict.contains("501M"), conflict);
            assertNull(largeGuard(500 * MB).largeUploadCeilingConflict(), "600 MB carries 501 MB");
            assertNull(largeGuard(0).largeUploadCeilingConflict(), "off: nothing to report");
        }
    }
}
