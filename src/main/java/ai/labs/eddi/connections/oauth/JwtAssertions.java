/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.oauth;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.ClientAssertionAlgorithm;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.connections.ConnectionException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Builds and signs the two JWTs an OAuth client may present (RFC 7523).
 * <ul>
 * <li>{@link #jwtBearerGrant} — the assertion IS the grant (§2.1): a service
 * account asking for a token in its own name. Google service accounts.</li>
 * <li>{@link #clientAssertion} — the assertion authenticates the client (§2.2,
 * OpenID Connect {@code private_key_jwt}) on an ordinary
 * {@code client_credentials}, {@code authorization_code} or
 * {@code refresh_token} request, in place of a client secret. Microsoft Entra
 * apps with a certificate credential.</li>
 * </ul>
 * RS256 — and, for a client assertion whose connection asks for it, PS256 —
 * with the JDK's own {@link Signature}; no JOSE library. The format is three
 * base64url segments and the primitives are RSASSA-PKCS1-v1_5 and RSASSA-PSS
 * over SHA-256, both in the JDK — a dependency would add more surface than it
 * removes. The grant assertion is always RS256: it is what Google accepts.
 */
public final class JwtAssertions {

    /**
     * How long an assertion is valid. Short on purpose: it is presented once,
     * immediately, and an intercepted one is replayable until it expires. RFC 7523
     * sets no figure; Google caps it at one hour and Entra accepts this.
     */
    static final Duration ASSERTION_LIFETIME = Duration.ofMinutes(5);

    /** RFC 7523 §2.1. */
    public static final String JWT_BEARER_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer";

    /** RFC 7523 §2.2. */
    public static final String CLIENT_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    /**
     * PS256 per RFC 7518 §3.5: SHA-256 as the message digest and as the MGF1
     * digest, a salt as long as the digest (32 bytes), trailer field 1.
     */
    static final PSSParameterSpec PS256_PARAMETERS = new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

    private JwtAssertions() {
    }

    /**
     * The assertion of a {@link AuthType#OAUTH2_JWT_BEARER} grant:
     * {@code iss = sub =} the service account, {@code aud =} {@code oauth.audience}
     * or the token URL, {@code scope} space-joined.
     */
    public static String jwtBearerGrant(ConnectionConfiguration connection, SigningKey key, Instant now) {
        OAuthConfig oauth = connection.getOauth();
        String issuer = issuer(connection, key);
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        // sub = iss: the service account acts as itself. Acting as a Workspace user
        // (domain-wide delegation) puts that user here, and is a separate decision.
        claims.put("sub", issuer);
        claims.put("aud", isBlank(oauth.getAudience()) ? oauth.getTokenUrl() : oauth.getAudience());
        if (oauth.getScopes() != null && !oauth.getScopes().isEmpty()) {
            claims.put("scope", String.join(" ", oauth.getScopes()));
        }
        timeClaims(claims, now);
        ClientAssertionAlgorithm algorithm = ClientAssertionAlgorithm.RS256;
        return sign(algorithm, header(oauth, key, algorithm, false, connection.getName()), claims, key, connection.getName());
    }

    /**
     * The {@code client_assertion} of a {@code private_key_jwt} client:
     * {@code iss = sub = client_id}, {@code aud =} the token URL, a fresh
     * {@code jti} each time. Signed with {@code oauth.clientAssertionAlgorithm}:
     * RS256 when it is unset, else RS256 or PS256.
     */
    public static String clientAssertion(ConnectionConfiguration connection, SigningKey key, Instant now) {
        OAuthConfig oauth = connection.getOauth();
        if (isBlank(oauth.getClientId())) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' authenticates with private_key_jwt but has no oauth.clientId. Nothing was sent.");
        }
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", oauth.getClientId());
        claims.put("sub", oauth.getClientId());
        claims.put("aud", oauth.getTokenUrl());
        timeClaims(claims, now);
        ClientAssertionAlgorithm algorithm = clientAssertionAlgorithm(oauth, connection.getName());
        return sign(algorithm, header(oauth, key, algorithm, true, connection.getName()), claims, key, connection.getName());
    }

    /**
     * {@code iat}, {@code nbf}, {@code exp} and a unique {@code jti}. Entra
     * requires {@code nbf} and {@code jti}; Google ignores both. A unique
     * {@code jti} is what lets a provider refuse a replayed assertion.
     */
    private static void timeClaims(Map<String, Object> claims, Instant now) {
        long issuedAt = now.getEpochSecond();
        claims.put("iat", issuedAt);
        claims.put("nbf", issuedAt);
        claims.put("exp", issuedAt + ASSERTION_LIFETIME.toSeconds());
        claims.put("jti", UUID.randomUUID().toString());
    }

    /**
     * The service account the assertion speaks for: {@code oauth.clientId}, or the
     * key file's {@code client_email}. When both are present they must agree — a
     * mismatch means the vault holds another account's key, and the provider's
     * answer to that ({@code invalid_grant}) would name nothing.
     */
    static String issuer(ConnectionConfiguration connection, SigningKey key) {
        String configured = connection.getOauth().getClientId();
        String fromKey = key.clientEmail();
        if (!isBlank(configured) && !isBlank(fromKey) && !configured.equals(fromKey)) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "Connection '" + connection.getName()
                    + "' names oauth.clientId '" + configured + "', but the key file in the vault belongs to '" + fromKey
                    + "'. Correct one of them. Nothing was sent.");
        }
        String issuer = isBlank(configured) ? fromKey : configured;
        if (isBlank(issuer)) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "Connection '" + connection.getName()
                    + "' has no oauth.clientId, and its private key is a bare PEM rather than a key file naming its client_email. Set "
                    + "oauth.clientId to the service account's email. Nothing was sent.");
        }
        return issuer;
    }

    /**
     * The algorithm of a client assertion. Save-time validation already refuses
     * anything else; this is the backstop for a document stored before it did.
     */
    static ClientAssertionAlgorithm clientAssertionAlgorithm(OAuthConfig oauth, String connectionName) {
        String algorithm = oauth.getClientAssertionAlgorithm();
        return ClientAssertionAlgorithm.fromJwsName(algorithm)
                .orElseThrow(() -> new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "Connection '" + connectionName
                        + "' names oauth.clientAssertionAlgorithm '" + algorithm + "'; only " + ClientAssertionAlgorithm.jwsNames()
                        + " are supported. Nothing was sent."));
    }

    private static Map<String, Object> header(OAuthConfig oauth, SigningKey key, ClientAssertionAlgorithm algorithm, boolean withThumbprint,
                                              String connectionName) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", algorithm.jwsName());
        header.put("typ", "JWT");
        String kid = isBlank(oauth.getPrivateKeyId()) ? key.keyId() : oauth.getPrivateKeyId();
        if (!isBlank(kid)) {
            header.put("kid", kid);
        }
        if (withThumbprint && !isBlank(oauth.getCertificateThumbprint())) {
            String headerName = isBlank(oauth.getCertificateThumbprintHeader())
                    ? OAuthConfig.THUMBPRINT_X5T_S256
                    : oauth.getCertificateThumbprintHeader();
            try {
                header.put(headerName, ConnectionConfiguration.canonicalThumbprint(oauth.getCertificateThumbprint(), headerName));
            } catch (IllegalArgumentException e) {
                throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                        "Connection '" + connectionName + "': " + e.getMessage() + " Nothing was sent.");
            }
        }
        return header;
    }

    private static String sign(ClientAssertionAlgorithm algorithm, Map<String, Object> header, Map<String, Object> claims, SigningKey key,
                               String connectionName) {
        try {
            String signingInput = segment(header) + "." + segment(claims);
            // One value wrote the header's alg and picks the signer, so the two cannot
            // disagree.
            Signature signature = signer(algorithm);
            signature.initSign(key.privateKey());
            signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + BASE64URL.encodeToString(signature.sign());
        } catch (GeneralSecurityException | JsonProcessingException e) {
            // The exception names an algorithm or a key class, never key material.
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "Could not sign the assertion for connection '"
                    + connectionName + "' (" + e.getClass().getSimpleName() + "). Nothing was sent.");
        }
    }

    /**
     * The JDK signer for an algorithm. Exhaustive on purpose: a new
     * {@link ClientAssertionAlgorithm} member does not compile until it has a case
     * here. The JCA names stay literal so {@code CryptoInventoryTest} can read
     * them. Both members need an RSA key, and RFC 7518 §3.5 requires at least 2048
     * bits for PS256: {@link SigningKey#parse} refuses any other key before it can
     * reach here.
     */
    static Signature signer(ClientAssertionAlgorithm algorithm) throws GeneralSecurityException {
        return switch (algorithm) {
            case RS256 -> Signature.getInstance("SHA256withRSA");
            case PS256 -> {
                Signature pss = Signature.getInstance("RSASSA-PSS");
                pss.setParameter(PS256_PARAMETERS);
                yield pss;
            }
        };
    }

    private static String segment(Map<String, Object> json) throws JsonProcessingException {
        return BASE64URL.encodeToString(MAPPER.writeValueAsBytes(json));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
