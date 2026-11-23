/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Verifies a Discord interaction or webhook event: an Ed25519 signature
 * ({@code X-Signature-Ed25519}, 64 bytes hex) over the
 * {@code X-Signature-Timestamp} header followed by the raw body, checked with
 * the application's public key (32 bytes hex). The JDK verifies Ed25519 itself.
 * <p>
 * Also refuses a timestamp more than {@link #MAX_SKEW} away from now, in either
 * direction: Discord does not require it, but without it a captured request
 * verifies forever, and the interaction-id de-duplication only remembers ten
 * minutes.
 * <p>
 * Everything malformed — a missing header, non-hex input, a key of the wrong
 * length, a timestamp that is not a number — is a failed verification, never an
 * exception: the caller answers 401 to all of it alike.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordSignatureVerifier {

    /** How far a request's timestamp may be from the clock. */
    public static final Duration MAX_SKEW = Duration.ofMinutes(5);

    /**
     * The DER prefix of an X.509 SubjectPublicKeyInfo for an Ed25519 key (RFC
     * 8410): the raw 32 key bytes follow it.
     */
    private static final byte[] ED25519_SPKI_PREFIX = HexFormat.of().parseHex("302a300506032b6570032100");

    private static final Pattern HEX_KEY = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern HEX_SIGNATURE = Pattern.compile("^[0-9a-fA-F]{128}$");
    private static final Pattern TIMESTAMP = Pattern.compile("^[0-9]{1,12}$");

    /** Why a verification failed, for the refusal counter. */
    public enum Outcome {
        VALID, MISSING_HEADER, MALFORMED, STALE_TIMESTAMP, BAD_SIGNATURE
    }

    private final Clock clock;

    @Inject
    public DiscordSignatureVerifier() {
        this(Clock.systemUTC());
    }

    DiscordSignatureVerifier(Clock clock) {
        this.clock = clock;
    }

    /**
     * Verifies {@code rawBody} as signed by the holder of {@code publicKeyHex}.
     *
     * @return {@link Outcome#VALID} or why not
     */
    public Outcome verify(String publicKeyHex, String signatureHex, String timestamp, byte[] rawBody) {
        if (signatureHex == null || signatureHex.isBlank() || timestamp == null || timestamp.isBlank()) {
            return Outcome.MISSING_HEADER;
        }
        if (publicKeyHex == null || !HEX_KEY.matcher(publicKeyHex).matches() || !HEX_SIGNATURE.matcher(signatureHex).matches()
                || !TIMESTAMP.matcher(timestamp).matches() || rawBody == null) {
            return Outcome.MALFORMED;
        }
        long seconds = Long.parseLong(timestamp);
        long now = clock.instant().getEpochSecond();
        if (Math.abs(now - seconds) > MAX_SKEW.toSeconds()) {
            return Outcome.STALE_TIMESTAMP;
        }
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey(publicKeyHex));
            verifier.update(timestamp.getBytes(StandardCharsets.US_ASCII));
            verifier.update(rawBody);
            return verifier.verify(HexFormat.of().parseHex(signatureHex)) ? Outcome.VALID : Outcome.BAD_SIGNATURE;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // An invalid point encoding, for one: not a signature by this key.
            return Outcome.BAD_SIGNATURE;
        }
    }

    static PublicKey publicKey(String publicKeyHex) throws GeneralSecurityException {
        byte[] raw = HexFormat.of().parseHex(publicKeyHex.toLowerCase(Locale.ROOT));
        byte[] encoded = new byte[ED25519_SPKI_PREFIX.length + raw.length];
        System.arraycopy(ED25519_SPKI_PREFIX, 0, encoded, 0, ED25519_SPKI_PREFIX.length);
        System.arraycopy(raw, 0, encoded, ED25519_SPKI_PREFIX.length, raw.length);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
    }
}
