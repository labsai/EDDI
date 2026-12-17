/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import java.util.HashMap;
import java.util.Map;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Signs and verifies the {@code X-EDDI-Change-Context} header that carries a
 * {@link ChangeContext} across the internal loopback.
 * <p>
 * MCP tools, the cascade, imports, syncs and dynamic agents write configuration
 * by calling this process's own REST API, so the store write happens in an
 * inner request. The header lets that request keep the outer origin
 * ({@code MCP}, {@code AGENT}, …) and actor. It is signed with HMAC-SHA256
 * under a key generated at startup and never stored or shared: the loopback
 * only ever calls this process, so no other replica has to verify it. Without a
 * valid signature the header is ignored and the write is an ordinary
 * {@code API} write, so an outside client cannot claim a server-established
 * origin.
 * <p>
 * Format: {@code v1.<base64url JSON>.<base64url HMAC of the JSON>}. The JSON
 * holds an issue time, and a header older than {@link #MAX_AGE} is refused,
 * which keeps a header that leaked into a log from being replayed later. It
 * also holds the context's admission time ({@code adm}), separate from the
 * issue time: a loopback call can be issued well after the outer request was
 * admitted, and the erasure check measures from the admission.
 */
@ApplicationScoped
public class ChangeContextCodec {

    public static final String HEADER = "X-EDDI-Change-Context";

    static final Duration MAX_AGE = Duration.ofMinutes(5);
    /**
     * Clock skew tolerated for an issue time in the future: none is expected, it is
     * one process.
     */
    private static final Duration MAX_FUTURE = Duration.ofSeconds(5);
    private static final String VERSION = "v1";
    private static final String HMAC = "HmacSHA256";
    private static final int MAX_HEADER_LENGTH = 16 * 1024;

    private static final Logger LOGGER = Logger.getLogger(ChangeContextCodec.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final byte[] key;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    /**
     * The ids of the headers already accepted, with the time each stops being
     * valid. Every loopback request gets a header of its own, so a header is used
     * once; one seen again was captured somewhere (a proxy, a trace, a log) and is
     * refused, rather than letting whoever holds it write as its actor for five
     * minutes.
     * <p>
     * Guarded by its own monitor, together with {@link #nextSweepAt}: the freshness
     * check, the sweep and the redemption of an id are one step, so a sweep can
     * never drop the id of a header that a stalled request is about to redeem.
     */
    private final Map<String, Long> used = new HashMap<>();

    /** When expired ids are next swept out of {@link #used}. */
    private long nextSweepAt;

    public ChangeContextCodec() {
        this(randomKey(), Clock.systemUTC());
    }

    ChangeContextCodec(byte[] key, Clock clock) {
        this.key = key.clone();
        this.clock = clock;
    }

    private static byte[] randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    /** The header value for {@code context}. */
    public String encode(ChangeContext context) {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("iat", clock.millis());
        byte[] id = new byte[16];
        random.nextBytes(id);
        json.put("jti", Base64.getUrlEncoder().withoutPadding().encodeToString(id));
        json.put("actor", context.actor());
        json.put("origin", context.origin() == null ? null : context.origin().name());
        json.put("client", context.client());
        json.put("via", context.via());
        json.put("note", context.note());
        json.put("changeset", context.changesetId());
        if (context.restoredFrom() != null) {
            json.put("restoredFrom", context.restoredFrom());
        }
        if (context.admittedAt() != null) {
            json.put("adm", context.admittedAt().toEpochMilli());
        }
        byte[] payload = json.toString().getBytes(StandardCharsets.UTF_8);
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        return VERSION + "." + b64.encodeToString(payload) + "." + b64.encodeToString(mac(payload));
    }

    /**
     * The context a header carries, or empty when it is missing, malformed, signed
     * under another key or too old.
     */
    public Optional<ChangeContext> decode(String header) {
        if (header == null || header.isBlank() || header.length() > MAX_HEADER_LENGTH) {
            return Optional.empty();
        }
        String[] parts = header.trim().split("[.]");
        if (parts.length != 3 || !VERSION.equals(parts[0])) {
            return Optional.empty();
        }
        try {
            Base64.Decoder b64 = Base64.getUrlDecoder();
            byte[] payload = b64.decode(parts[1]);
            byte[] signature = b64.decode(parts[2]);
            if (!MessageDigest.isEqual(mac(payload), signature)) {
                LOGGER.debug("Ignoring a change context with an invalid signature");
                return Optional.empty();
            }
            JsonNode json = MAPPER.readTree(payload);
            long issuedAt = json.path("iat").asLong(0);
            String origin = text(json, "origin");
            String jti = text(json, "jti");
            if (issuedAt <= 0 || origin == null || jti == null) {
                return Optional.empty();
            }
            if (!redeem(jti, issuedAt)) {
                return Optional.empty();
            }
            return Optional.of(new ChangeContext(text(json, "actor"), ChangeOrigin.valueOf(origin), text(json, "client"), text(json, "via"),
                    text(json, "note"), text(json, "changeset"), json.hasNonNull("restoredFrom") ? json.get("restoredFrom").asInt() : null,
                    null, json.hasNonNull("adm") ? Instant.ofEpochMilli(json.get("adm").asLong()) : null));
        } catch (IllegalArgumentException | IOException e) {
            // The header is caller-supplied, so the parser's message can quote it.
            LOGGER.debugf("Ignoring a malformed change context: %s", sanitize(e.getMessage()));
            return Optional.empty();
        }
    }

    /**
     * Whether the header issued at {@code issuedAt} with id {@code jti} is fresh
     * and seen for the first time, recording it if so.
     * <p>
     * One step under the lock, read against one clock reading: an id is swept out
     * only once its header has expired, and an expired header is refused here
     * before its id is looked up, so a swept id can never be redeemed again.
     * Expired ids are swept at most once per {@link #MAX_AGE}, which bounds the map
     * to the headers of about two such windows without scanning it on every
     * request.
     */
    private boolean redeem(String jti, long issuedAt) {
        synchronized (used) {
            long now = clock.millis();
            if (now - issuedAt > MAX_AGE.toMillis() || issuedAt - now > MAX_FUTURE.toMillis()) {
                LOGGER.debug("Ignoring an expired change context");
                return false;
            }
            if (now >= nextSweepAt) {
                used.values().removeIf(expiry -> expiry < now);
                nextSweepAt = now + MAX_AGE.toMillis();
            }
            if (used.putIfAbsent(jti, issuedAt + MAX_AGE.toMillis()) != null) {
                LOGGER.debug("Ignoring a change context that was already used");
                return false;
            }
            return true;
        }
    }

    /** The number of ids remembered, for tests. */
    int rememberedIds() {
        synchronized (used) {
            return used.size();
        }
    }

    private static String text(JsonNode json, String field) {
        JsonNode node = json.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }

    private byte[] mac(byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac.doFinal(payload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(HMAC + " not available", e);
        }
    }
}
