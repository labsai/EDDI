/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.ScriptedEngine;
import ai.labs.eddi.engine.httpclient.outbound.TestOutbound;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.drive.DriveTransport.DriveResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The transport over the real outbound facade, with a scripted engine in place
 * of the network: what a body over the cap becomes depends on the status.
 */
@DisplayName("OutboundDriveTransport — the body cap")
class OutboundDriveTransportTest {

    private static final URI FILE = URI.create("https://203.0.113.10/drive/v3/files/f1?alt=media");
    private static final ResolvedCredential CREDENTIAL = new ResolvedCredential("Authorization", "Bearer fixture-token");
    private static final int CAP = 16;

    private static DriveResponse get(ScriptedEngine engine) throws Exception {
        return new OutboundDriveTransport(TestOutbound.facade(engine)).get(FILE, CREDENTIAL, CAP);
    }

    private static byte[] bytes(int count) {
        return "x".repeat(count).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("an error answer over the cap keeps its status, so it is classified and retried rather than skipped")
    void oversizedErrorKeepsItsStatus() throws Exception {
        ScriptedEngine engine = new ScriptedEngine().respond(503, Map.of(), bytes(CAP * 4));

        DriveResponse response = get(engine);

        assertEquals(503, response.status());
        assertFalse(response.tooLarge(), "an error answer must not become a size skip");
        assertEquals(SourceError.Kind.TRANSIENT, DriveApi.classify(response).error().kind());
    }

    @Test
    @DisplayName("an error body longer than a small file cap still carries its reason: a 403 rate limit is retried, not an access failure")
    void errorReasonSurvivesASmallFileCap() throws Exception {
        byte[] rateLimited = ("{\"error\":{\"code\":403,\"message\":\"User Rate Limit Exceeded\",\"errors\":"
                + "[{\"domain\":\"usageLimits\",\"reason\":\"userRateLimitExceeded\",\"message\":\"User Rate Limit "
                + "Exceeded\"}]}}").getBytes(StandardCharsets.UTF_8);
        ScriptedEngine engine = new ScriptedEngine().respond(403, Map.of(), rateLimited);

        DriveResponse response = get(engine);

        assertTrue(rateLimited.length > CAP);
        assertEquals(403, response.status());
        assertArrayEquals(rateLimited, response.body());
        assertEquals(SourceError.Kind.THROTTLED, DriveApi.classify(response).error().kind());
    }

    @Test
    @DisplayName("an error body over its own allowance keeps its status, without the body")
    void errorBodyOverItsAllowanceKeepsItsStatus() throws Exception {
        ScriptedEngine engine = new ScriptedEngine().respond(403, Map.of(),
                bytes((int) OutboundDriveTransport.ERROR_BODY_BYTES + 1));

        DriveResponse response = get(engine);

        assertEquals(403, response.status());
        assertFalse(response.tooLarge());
        assertEquals(0, response.body().length);
        assertEquals(SourceError.Kind.AUTH, DriveApi.classify(response).error().kind());
    }

    @Test
    @DisplayName("with a file cap larger than the error allowance, an error body is still cut at the allowance")
    void errorBodyIsCutAtItsAllowanceUnderALargeFileCap() throws Exception {
        ScriptedEngine engine = new ScriptedEngine().respond(503, Map.of(),
                bytes((int) OutboundDriveTransport.ERROR_BODY_BYTES * 4));

        DriveResponse response = new OutboundDriveTransport(TestOutbound.facade(engine)).get(FILE, CREDENTIAL,
                OutboundDriveTransport.ERROR_BODY_BYTES * 64);

        assertEquals(503, response.status());
        assertFalse(response.tooLarge());
        assertEquals(0, response.body().length, "an over-allowance error body is discarded, not retained");
    }

    private static InputStream failingBody() {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };
    }

    @Test
    @DisplayName("an error answer whose body cannot be read keeps its status and Retry-After")
    void unreadableErrorBodyKeepsItsHeaders() throws Exception {
        ScriptedEngine engine = new ScriptedEngine().respond(429, Map.of("Retry-After", List.of("120")),
                failingBody());

        DriveResponse response = get(engine);

        assertEquals(429, response.status());
        assertEquals(SourceError.Kind.THROTTLED, DriveApi.classify(response).error().kind());
        assertEquals(Duration.ofSeconds(120), DriveApi.classify(response).error().retryAfter().orElseThrow());
    }

    @Test
    @DisplayName("a successful answer whose body cannot be read is a transport failure")
    void unreadableSuccessBodyIsTransient() {
        ScriptedEngine engine = new ScriptedEngine().respond(200, Map.of(), failingBody());

        var failure = assertThrows(SourceException.class, () -> get(engine));

        assertEquals(SourceError.Kind.TRANSIENT, failure.error().kind());
    }

    @Test
    @DisplayName("a successful answer over the cap is a size skip with its own status")
    void oversizedSuccessIsTooLarge() throws Exception {
        ScriptedEngine engine = new ScriptedEngine().respond(200, Map.of(), bytes(CAP + 1));

        DriveResponse response = get(engine);

        assertTrue(response.tooLarge());
        assertEquals(200, response.status());
        assertEquals(0, response.body().length);
    }

    @Test
    @DisplayName("a successful answer declared over the cap is not read at all")
    void declaredOversizedSuccessIsNotRead() throws Exception {
        InputStream neverRead = new InputStream() {
            @Override
            public int read() {
                throw new AssertionError("an oversized body must not be read");
            }
        };
        ScriptedEngine engine = new ScriptedEngine()
                .respond(200, Map.of("Content-Length", List.of(String.valueOf(CAP + 1))), neverRead);

        DriveResponse response = get(engine);

        assertTrue(response.tooLarge());
        assertEquals(200, response.status());
    }

    @Test
    @DisplayName("a body at the cap is returned whole, with the credential sent")
    void bodyAtTheCapIsReturned() throws Exception {
        ScriptedEngine engine = new ScriptedEngine().respond(200, Map.of(), bytes(CAP));

        DriveResponse response = get(engine);

        assertFalse(response.tooLarge());
        assertArrayEquals(bytes(CAP), response.body());
        assertEquals("Bearer fixture-token", engine.lastHop().headers().get("Authorization").getFirst());
    }

    @Test
    @DisplayName("an unparsable Content-Length is treated as absent: a body within the cap is returned whole")
    void unparsableDeclaredLengthWithinTheCapIsReturned() throws Exception {
        ScriptedEngine engine = new ScriptedEngine()
                .respond(200, Map.of("Content-Length", List.of("not-a-number")), bytes(CAP));

        DriveResponse response = get(engine);

        assertFalse(response.tooLarge());
        assertEquals(200, response.status());
        assertArrayEquals(bytes(CAP), response.body());
    }

    @Test
    @DisplayName("a Content-Length too large for a long is treated as absent: the stream cap still skips an oversized body")
    void overflowingDeclaredLengthStillHitsTheStreamCap() throws Exception {
        ScriptedEngine engine = new ScriptedEngine()
                .respond(200, Map.of("Content-Length", List.of("99999999999999999999")), bytes(CAP + 1));

        DriveResponse response = get(engine);

        assertTrue(response.tooLarge());
        assertEquals(200, response.status());
        assertEquals(0, response.body().length);
    }

    @Test
    @DisplayName("a successful answer is read only one byte past the cap, so a later stream failure is not met")
    void successIsReadOnlyOneByteOverTheCap() throws Exception {
        int[] served = {0};
        InputStream failsAfterTheCap = new InputStream() {
            @Override
            public int read() throws IOException {
                if (served[0] > CAP + 1) {
                    throw new IOException("connection reset");
                }
                served[0]++;
                return 'x';
            }
        };
        ScriptedEngine engine = new ScriptedEngine().respond(200, Map.of(), failsAfterTheCap);

        DriveResponse response = get(engine);

        assertTrue(response.tooLarge());
        assertEquals(200, response.status());
    }
}
