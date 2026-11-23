/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.integrations.discord.DiscordSignatureVerifier.Outcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DiscordSignatureVerifier")
class DiscordSignatureVerifierTest {

    private static final long NOW = 1_800_000_000L;
    private static final String BODY = "{\"type\":1,\"application_id\":\"111222333444555666\"}";

    private final DiscordTestKeys keys = DiscordTestKeys.generate();
    private final DiscordSignatureVerifier verifier = new DiscordSignatureVerifier(
            Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));

    private Outcome verify(String key, String signature, String timestamp, String body) {
        return verifier.verify(key, signature, timestamp, body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void acceptsADiscordStyleSignature() {
        String ts = String.valueOf(NOW);
        assertEquals(Outcome.VALID, verify(keys.publicKeyHex(), keys.sign(ts, BODY), ts, BODY));
    }

    @Test
    void acceptsAnUpperCaseKey() {
        String ts = String.valueOf(NOW);
        assertEquals(Outcome.VALID, verify(keys.publicKeyHex().toUpperCase(), keys.sign(ts, BODY), ts, BODY));
    }

    @Test
    @DisplayName("Discord's probe: a well-formed signature over other data fails")
    void refusesTheInvalidSignatureProbe() {
        String ts = String.valueOf(NOW);
        String signatureOfOtherBody = keys.sign(ts, "{\"type\":1}");
        assertEquals(Outcome.BAD_SIGNATURE, verify(keys.publicKeyHex(), signatureOfOtherBody, ts, BODY));
    }

    @Test
    void refusesASignatureByAnotherKey() {
        String ts = String.valueOf(NOW);
        assertEquals(Outcome.BAD_SIGNATURE, verify(keys.publicKeyHex(), DiscordTestKeys.generate().sign(ts, BODY), ts, BODY));
    }

    @Test
    void refusesATamperedBody() {
        String ts = String.valueOf(NOW);
        assertEquals(Outcome.BAD_SIGNATURE, verify(keys.publicKeyHex(), keys.sign(ts, BODY), ts, BODY + " "));
    }

    @Test
    @DisplayName("the timestamp is part of the signed data")
    void refusesAnotherTimestampWithTheSameSignature() {
        String ts = String.valueOf(NOW);
        assertEquals(Outcome.BAD_SIGNATURE, verify(keys.publicKeyHex(), keys.sign(ts, BODY), String.valueOf(NOW - 1), BODY));
    }

    @Test
    void refusesATimestampOlderThanFiveMinutes() {
        String ts = String.valueOf(NOW - 301);
        assertEquals(Outcome.STALE_TIMESTAMP, verify(keys.publicKeyHex(), keys.sign(ts, BODY), ts, BODY));
    }

    @Test
    void refusesATimestampMoreThanFiveMinutesAhead() {
        String ts = String.valueOf(NOW + 301);
        assertEquals(Outcome.STALE_TIMESTAMP, verify(keys.publicKeyHex(), keys.sign(ts, BODY), ts, BODY));
    }

    @Test
    void acceptsATimestampAtTheEdgeOfTheWindow() {
        String ts = String.valueOf(NOW - 300);
        assertEquals(Outcome.VALID, verify(keys.publicKeyHex(), keys.sign(ts, BODY), ts, BODY));
    }

    @Test
    void missingHeadersAreRefused() {
        String ts = String.valueOf(NOW);
        assertEquals(Outcome.MISSING_HEADER, verify(keys.publicKeyHex(), null, ts, BODY));
        assertEquals(Outcome.MISSING_HEADER, verify(keys.publicKeyHex(), keys.sign(ts, BODY), null, BODY));
        assertEquals(Outcome.MISSING_HEADER, verify(keys.publicKeyHex(), " ", ts, BODY));
    }

    @Test
    void malformedInputIsRefusedWithoutAnException() {
        String ts = String.valueOf(NOW);
        String sig = keys.sign(ts, BODY);
        assertEquals(Outcome.MALFORMED, verify("zz" + keys.publicKeyHex().substring(2), sig, ts, BODY));
        assertEquals(Outcome.MALFORMED, verify(keys.publicKeyHex().substring(2), sig, ts, BODY));
        assertEquals(Outcome.MALFORMED, verify(null, sig, ts, BODY));
        assertEquals(Outcome.MALFORMED, verify(keys.publicKeyHex(), sig.substring(2), ts, BODY));
        assertEquals(Outcome.MALFORMED, verify(keys.publicKeyHex(), "g" + sig.substring(1), ts, BODY));
        assertEquals(Outcome.MALFORMED, verify(keys.publicKeyHex(), sig, "12a", BODY));
        assertEquals(Outcome.MALFORMED, verify(keys.publicKeyHex(), sig, "-1", BODY));
        assertEquals(Outcome.MALFORMED, verifier.verify(keys.publicKeyHex(), sig, ts, null));
    }

    @Test
    @DisplayName("an all-zero signature of the right length is a bad signature, not an error")
    void zeroSignatureIsBad() {
        String ts = String.valueOf(NOW);
        assertEquals(Outcome.BAD_SIGNATURE, verify(keys.publicKeyHex(), "0".repeat(128), ts, BODY));
    }

    @Test
    @DisplayName("an invalid point as the key is a bad signature, not an error")
    void invalidKeyPointIsBad() {
        String ts = String.valueOf(NOW);
        assertEquals(Outcome.BAD_SIGNATURE, verify("f".repeat(64), keys.sign(ts, BODY), ts, BODY));
    }

    /**
     * RFC 8032 §7.1, TEST 2 (one-byte message 0x72): proves the raw-key encoding
     * the verifier builds is the standard one, not just consistent with itself.
     */
    @Test
    void rfc8032Test2VerifiesThroughTheRawKeyEncoding() throws Exception {
        String vectorA = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c";
        String vectorSig = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
                + "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00";
        Signature signature = Signature.getInstance("Ed25519");
        signature.initVerify(DiscordSignatureVerifier.publicKey(vectorA));
        signature.update(new byte[]{0x72});
        assertTrue(signature.verify(HexFormat.of().parseHex(vectorSig)));
        signature.initVerify(DiscordSignatureVerifier.publicKey(vectorA));
        signature.update(new byte[]{0x73});
        assertEquals(false, signature.verify(HexFormat.of().parseHex(vectorSig)));
    }
}
