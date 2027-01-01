/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.model;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The JWS algorithms a {@code private_key_jwt} client assertion can be signed
 * with, named as they travel in the JOSE {@code alg} header and as
 * {@link OAuthConfig#getClientAssertionAlgorithm()} stores them.
 * <p>
 * The stored field is a plain string, so a new member — {@code ML-DSA-65} (RFC
 * 9964) once an identity provider accepts it — needs no schema change: a
 * constant here, a case in the signer's exhaustive {@code switch}
 * ({@code JwtAssertions.signer}), which will not compile without it, and a key
 * type {@code SigningKey} can read. The JCA names stay literal in that switch,
 * because {@code CryptoInventoryTest} only resolves literals.
 */
public enum ClientAssertionAlgorithm {

    /**
     * RSASSA-PKCS1-v1_5 with SHA-256 (RFC 7518 §3.3). The default: every connection
     * signed with it before the choice existed.
     */
    RS256("RS256"),

    /**
     * RSASSA-PSS with SHA-256, MGF1 with SHA-256 and a 32-byte salt (RFC 7518
     * §3.5). What Microsoft Entra's certificate-credentials page names.
     */
    PS256("PS256");

    /** The algorithm of a connection that names none. */
    public static final ClientAssertionAlgorithm DEFAULT = RS256;

    private final String jwsName;

    ClientAssertionAlgorithm(String jwsName) {
        this.jwsName = jwsName;
    }

    /** The JOSE {@code alg} value, which is also the stored value. */
    public String jwsName() {
        return jwsName;
    }

    /**
     * The member a stored value names: case-sensitive, as JWS {@code alg} values
     * are (RFC 7515 §4.1.1). Null reads as {@link #DEFAULT}; any other unknown
     * value is empty.
     */
    public static Optional<ClientAssertionAlgorithm> fromJwsName(String value) {
        if (value == null) {
            return Optional.of(DEFAULT);
        }
        return Arrays.stream(values()).filter(algorithm -> algorithm.jwsName.equals(value)).findFirst();
    }

    /** Every stored value this build accepts, for messages and the UI. */
    public static List<String> jwsNames() {
        return Arrays.stream(values()).map(ClientAssertionAlgorithm::jwsName).toList();
    }
}
