/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link TeamsSigningKeys} over {@link OutboundHttp}, with the size cap of each
 * request enforced as the HTTP layer does.
 */
class TeamsSigningKeysTest {

    /**
     * What login.botframework.com served on 2026-12-23: 217 keys, each with its
     * certificate chain.
     */
    private static final int PUBLISHED_BYTES = 765_063;
    private static final String KID = "key-1";

    private final ObjectMapper mapper = new ObjectMapper();
    private String keysDocument;
    private TeamsSigningKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        OutboundHttp http = mock(OutboundHttp.class);
        when(http.send(any(), any())).thenAnswer(invocation -> {
            OutboundRequest request = invocation.getArgument(0);
            BodyMode<?> mode = invocation.getArgument(1);
            String body = request.uri().toString().equals(TeamsSigningKeys.OPENID_CONFIGURATION)
                    ? "{\"jwks_uri\":\"https://login.botframework.com/v1/.well-known/keys\"}"
                    : keysDocument;
            assertEquals(BodyMode.OnOverflow.FAIL, mode.onOverflow());
            if (body.getBytes(StandardCharsets.UTF_8).length > mode.maxBytes()) {
                throw new BodyTooLargeException(mode.maxBytes());
            }
            return new OutboundResponse<>(200, "OK", Map.of(), request.uri(), List.<URI>of(), body, false);
        });
        keys = new TeamsSigningKeys(http, mapper);
    }

    @Test
    @DisplayName("a key document twice the size Microsoft publishes today is loaded")
    void loadsADocumentOfPublishedSize() throws Exception {
        keysDocument = documentOf(2 * PUBLISHED_BYTES);
        assertTrue(keysDocument.length() >= 2 * PUBLISHED_BYTES);

        TeamsSigningKeys.SigningKey key = keys.find(KID);

        assertNotNull(key);
        assertTrue(key.endorsements().contains("msteams"));
    }

    @Test
    @DisplayName("a document over the cap is refused, not read in part")
    void refusesADocumentOverTheCap() throws Exception {
        keysDocument = documentOf((int) TeamsSigningKeys.MAX_DOCUMENT_BYTES + 1);

        assertNull(keys.find(KID));
    }

    /**
     * One RSA key whose certificate chain is padded to at least {@code size} bytes.
     */
    private String documentOf(int size) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        RSAPublicKey key = (RSAPublicKey) generator.generateKeyPair().getPublic();
        return mapper.writeValueAsString(Map.of("keys", List.of(Map.of(
                "kty", "RSA", "use", "sig", "kid", KID,
                "n", unsigned(key.getModulus()), "e", unsigned(key.getPublicExponent()),
                "x5c", List.of("A".repeat(size)),
                "endorsements", List.of("msteams")))));
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        int start = bytes.length > 1 && bytes[0] == 0 ? 1 : 0;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOfRange(bytes, start, bytes.length));
    }
}
