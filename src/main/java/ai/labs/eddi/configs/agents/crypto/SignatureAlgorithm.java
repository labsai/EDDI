/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.crypto;

import java.security.AsymmetricKey;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.NamedParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * The signature algorithms an agent signing key can use, weakest first: the
 * declaration order is the strength order a minimum-algorithm floor compares
 * by.
 *
 * <p>
 * <strong>The key is the authority, not a label.</strong> A public key is
 * stored as a Base64 X.509 SubjectPublicKeyInfo, whose algorithm identifier
 * names the algorithm and, for ML-DSA, the parameter set. {@link #ofPublicKey}
 * reads it from there; the {@code algorithm} an {@link AgentPublicKey} declares
 * is for readers, and a key whose declaration disagrees with its own bytes is
 * refused on save.
 * </p>
 *
 * <p>
 * <strong>Parameter sets are told apart.</strong> Every JCA object is requested
 * by the parameter set's own name ({@code ML-DSA-65}, not the family
 * {@code ML-DSA}), which refuses a key of another set, and the parsed key's
 * {@link NamedParameterSpec} is compared with the name as well. So an ML-DSA-44
 * key is no key here, and an ML-DSA-65 key never passes as ML-DSA-87.
 * </p>
 *
 * <p>
 * The algorithm names are literals at each {@code getInstance} call on purpose:
 * {@code CryptoInventoryTest} resolves only literals, and fails the build on an
 * algorithm that {@code docs/cryptography.md} does not list.
 * </p>
 *
 * @since 6.8.0
 */
public enum SignatureAlgorithm {

    /** Ed25519 (RFC 8032): classical. */
    ED25519("Ed25519"),
    /**
     * ML-DSA-65 (FIPS 204, NIST category 3): post-quantum, and the default for a
     * new key.
     */
    ML_DSA_65("ML-DSA-65"),
    /** ML-DSA-87 (FIPS 204, NIST category 5): post-quantum. */
    ML_DSA_87("ML-DSA-87");

    /**
     * The algorithm of a new key when the caller names none. Existing keys are
     * never rotated because this changes, and a key stored without an algorithm is
     * {@link #ED25519}, whatever this says.
     */
    public static final SignatureAlgorithm DEFAULT_FOR_NEW_KEYS = ML_DSA_65;

    private final String id;

    SignatureAlgorithm(String id) {
        this.id = id;
    }

    /**
     * The name used in configuration, in the REST API and as the JCA algorithm
     * name.
     */
    public String id() {
        return id;
    }

    /** Every {@link #id()}, weakest first, for messages that list the choices. */
    public static List<String> ids() {
        return Arrays.stream(values()).map(SignatureAlgorithm::id).toList();
    }

    /**
     * The algorithm named {@code id}, compared without regard to case, or
     * {@code null} when it names none. {@code null} is "not one of ours", never
     * "the default": a caller that reads a policy must not take it for "no policy".
     */
    public static SignatureAlgorithm parse(String id) {
        if (id == null) {
            return null;
        }
        String trimmed = id.trim();
        for (SignatureAlgorithm algorithm : values()) {
            if (algorithm.id.equalsIgnoreCase(trimmed)) {
                return algorithm;
            }
        }
        return null;
    }

    /**
     * Whether a key of this algorithm satisfies {@code floor}; {@code null} is no
     * floor.
     */
    public boolean atLeast(SignatureAlgorithm floor) {
        return floor == null || compareTo(floor) >= 0;
    }

    /** The stricter of two floors, either of which may be {@code null} (none). */
    public static SignatureAlgorithm stricter(SignatureAlgorithm a, SignatureAlgorithm b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) >= 0 ? a : b;
    }

    /**
     * The algorithm of a Base64 X.509 public key, read from the key itself, or
     * {@code null} when it is not a well-formed key of one of these algorithms.
     */
    public static SignatureAlgorithm ofPublicKey(String publicKeyB64) {
        if (publicKeyB64 == null) {
            return null;
        }
        byte[] encoded;
        try {
            encoded = Base64.getDecoder().decode(publicKeyB64);
        } catch (IllegalArgumentException e) {
            return null;
        }
        for (SignatureAlgorithm algorithm : values()) {
            try {
                algorithm.publicKey(encoded);
                return algorithm;
            } catch (GeneralSecurityException e) {
                // Not a key of this algorithm: try the next.
            }
        }
        return null;
    }

    /**
     * The algorithm of a PKCS#8 private key, read from the key itself, or
     * {@code null} when it is not a well-formed key of one of these algorithms.
     */
    public static SignatureAlgorithm ofPrivateKey(byte[] pkcs8) {
        for (SignatureAlgorithm algorithm : values()) {
            try {
                algorithm.privateKey(pkcs8);
                return algorithm;
            } catch (GeneralSecurityException e) {
                // Not a key of this algorithm: try the next.
            }
        }
        return null;
    }

    /** A new key pair of this algorithm. */
    public KeyPair generateKeyPair() throws NoSuchAlgorithmException {
        KeyPairGenerator generator = switch (this) {
            case ED25519 -> KeyPairGenerator.getInstance("Ed25519");
            case ML_DSA_65 -> KeyPairGenerator.getInstance("ML-DSA-65");
            case ML_DSA_87 -> KeyPairGenerator.getInstance("ML-DSA-87");
        };
        return generator.generateKeyPair();
    }

    /**
     * Parses an X.509 SubjectPublicKeyInfo as a key of exactly this algorithm.
     *
     * @throws GeneralSecurityException
     *             if it is not one: another algorithm, another ML-DSA parameter
     *             set, or not a key at all
     */
    public PublicKey publicKey(byte[] spki) throws GeneralSecurityException {
        return ofThisAlgorithm(keyFactory().generatePublic(new X509EncodedKeySpec(spki)));
    }

    /**
     * Parses a PKCS#8 private key as a key of exactly this algorithm.
     *
     * @throws GeneralSecurityException
     *             if it is not one
     */
    public PrivateKey privateKey(byte[] pkcs8) throws GeneralSecurityException {
        return ofThisAlgorithm(keyFactory().generatePrivate(new PKCS8EncodedKeySpec(pkcs8)));
    }

    /**
     * A {@link Signature} of this algorithm; it refuses a key of any other, another
     * ML-DSA parameter set included.
     */
    public Signature signature() throws NoSuchAlgorithmException {
        return switch (this) {
            case ED25519 -> Signature.getInstance("Ed25519");
            case ML_DSA_65 -> Signature.getInstance("ML-DSA-65");
            case ML_DSA_87 -> Signature.getInstance("ML-DSA-87");
        };
    }

    private KeyFactory keyFactory() throws NoSuchAlgorithmException {
        return switch (this) {
            case ED25519 -> KeyFactory.getInstance("Ed25519");
            case ML_DSA_65 -> KeyFactory.getInstance("ML-DSA-65");
            case ML_DSA_87 -> KeyFactory.getInstance("ML-DSA-87");
        };
    }

    /**
     * {@code key} when its own parameters name this algorithm. The key factories
     * above already refuse another parameter set; this does not rely on that.
     */
    private <K extends AsymmetricKey> K ofThisAlgorithm(K key) throws GeneralSecurityException {
        if (key.getParams() instanceof NamedParameterSpec named && id.equalsIgnoreCase(named.getName())) {
            return key;
        }
        throw new GeneralSecurityException("Not a " + id + " key");
    }
}
