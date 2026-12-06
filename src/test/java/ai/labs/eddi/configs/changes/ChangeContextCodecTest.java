/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ChangeContextCodec: the signed loopback header")
class ChangeContextCodecTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    private static final byte[] KEY = new byte[32];
    private static final byte[] OTHER_KEY = new byte[32];

    static {
        Arrays.fill(KEY, (byte) 7);
        Arrays.fill(OTHER_KEY, (byte) 9);
    }

    private static final ChangeContext MCP = new ChangeContext("alice", ChangeOrigin.MCP, "manager", "update_resource", "fix the prompt",
            "cs-1", 3, Boolean.TRUE);

    private static ChangeContextCodec codec(byte[] key, Instant at) {
        return new ChangeContextCodec(key, Clock.fixed(at, ZoneOffset.UTC));
    }

    @Test
    void aSignedContextRoundTripsWithoutTheRequestOnlyCompatibleFlag() {
        String header = codec(KEY, NOW).encode(MCP);

        Optional<ChangeContext> decoded = codec(KEY, NOW.plusSeconds(1)).decode(header);

        assertEquals(Optional.of(new ChangeContext("alice", ChangeOrigin.MCP, "manager", "update_resource", "fix the prompt", "cs-1", 3, null)),
                decoded, "compatible belongs to the inner request, so it is not carried");
    }

    @Test
    void aHeaderIsAcceptedOnceAndRefusedWhenReplayed() {
        ChangeContextCodec codec = codec(KEY, NOW);
        String header = codec.encode(MCP);

        assertTrue(codec.decode(header).isPresent());
        assertTrue(codec.decode(header).isEmpty(), "a captured header cannot be used again");
        assertTrue(codec.decode(codec.encode(MCP)).isPresent(), "every encode is a fresh header");
    }

    @Test
    void aContextSignedUnderAnotherKeyIsIgnored() {
        String header = codec(OTHER_KEY, NOW).encode(MCP);

        assertTrue(codec(KEY, NOW).decode(header).isEmpty());
    }

    @Test
    void aForgedPayloadWithTheOriginalSignatureIsIgnored() {
        String header = codec(KEY, NOW).encode(MCP);
        String[] parts = header.split("[.]");
        String forged = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8).replace("\"MCP\"", "\"IMPORT\"");
        String tampered = parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(forged.getBytes(StandardCharsets.UTF_8)) + "."
                + parts[2];

        assertTrue(codec(KEY, NOW).decode(tampered).isEmpty());
    }

    @Test
    void aClientWrittenHeaderWithoutSignatureIsIgnored() {
        String unsigned = "v1." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"iat\":" + NOW.toEpochMilli() + ",\"actor\":\"x\",\"origin\":\"IMPORT\"}").getBytes(StandardCharsets.UTF_8))
                + ".AAAA";

        assertTrue(codec(KEY, NOW).decode(unsigned).isEmpty());
    }

    @Test
    void anExpiredOrFutureContextIsIgnored() {
        String header = codec(KEY, NOW).encode(MCP);

        assertTrue(codec(KEY, NOW.plus(ChangeContextCodec.MAX_AGE).plus(Duration.ofSeconds(1))).decode(header).isEmpty(), "expired");
        assertTrue(codec(KEY, NOW.minus(Duration.ofMinutes(1))).decode(header).isEmpty(), "issued in the future");
        assertTrue(codec(KEY, NOW.plus(ChangeContextCodec.MAX_AGE).minusSeconds(1)).decode(header).isPresent(), "within the window");
    }

    @Test
    void malformedHeadersAreIgnored() {
        ChangeContextCodec codec = codec(KEY, NOW);
        for (String header : new String[]{null, "", "v1", "v1.a", "v2.a.b", "v1.!!!.???", "v1.a.b.c", "x".repeat(20_000)}) {
            assertTrue(codec.decode(header).isEmpty(), String.valueOf(header).length() > 40 ? "long header" : String.valueOf(header));
        }
    }

    @Test
    void twoCodecsWithFreshKeysDoNotTrustEachOther() {
        String header = new ChangeContextCodec().encode(MCP);

        assertTrue(new ChangeContextCodec().decode(header).isEmpty(), "every process generates its own key");
    }
}
