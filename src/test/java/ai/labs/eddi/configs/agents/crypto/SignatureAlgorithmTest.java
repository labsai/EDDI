/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.SignatureException;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SignatureAlgorithm}: the order a floor compares by, and that a key's
 * algorithm is read from the key — parameter set included.
 */
class SignatureAlgorithmTest {

    private static String spki(KeyPair pair) {
        return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
    }

    @Test
    @DisplayName("the strength order is Ed25519 < ML-DSA-65 < ML-DSA-87")
    void strengthOrder() {
        assertEquals(List.of("Ed25519", "ML-DSA-65", "ML-DSA-87"), SignatureAlgorithm.ids());
        assertTrue(SignatureAlgorithm.ML_DSA_65.atLeast(SignatureAlgorithm.ED25519));
        assertTrue(SignatureAlgorithm.ML_DSA_87.atLeast(SignatureAlgorithm.ML_DSA_65));
        assertTrue(SignatureAlgorithm.ML_DSA_65.atLeast(SignatureAlgorithm.ML_DSA_65));
        assertFalse(SignatureAlgorithm.ED25519.atLeast(SignatureAlgorithm.ML_DSA_65));
        assertFalse(SignatureAlgorithm.ML_DSA_65.atLeast(SignatureAlgorithm.ML_DSA_87));
        assertTrue(SignatureAlgorithm.ED25519.atLeast(null), "no floor is met by every key");
    }

    @Test
    @DisplayName("the stricter of two floors; no floor loses to any")
    void stricter() {
        assertSame(SignatureAlgorithm.ML_DSA_87, SignatureAlgorithm.stricter(SignatureAlgorithm.ML_DSA_65, SignatureAlgorithm.ML_DSA_87));
        assertSame(SignatureAlgorithm.ML_DSA_87, SignatureAlgorithm.stricter(SignatureAlgorithm.ML_DSA_87, SignatureAlgorithm.ED25519));
        assertSame(SignatureAlgorithm.ML_DSA_65, SignatureAlgorithm.stricter(null, SignatureAlgorithm.ML_DSA_65));
        assertSame(SignatureAlgorithm.ED25519, SignatureAlgorithm.stricter(SignatureAlgorithm.ED25519, null));
        assertNull(SignatureAlgorithm.stricter(null, null));
    }

    @Test
    @DisplayName("a name that is none of the three parses to null, never to a default")
    void parse() {
        assertSame(SignatureAlgorithm.ML_DSA_65, SignatureAlgorithm.parse("ML-DSA-65"));
        assertSame(SignatureAlgorithm.ML_DSA_87, SignatureAlgorithm.parse(" ml-dsa-87 "));
        assertSame(SignatureAlgorithm.ED25519, SignatureAlgorithm.parse("ed25519"));
        assertNull(SignatureAlgorithm.parse("ML-DSA"), "the family names no parameter set");
        assertNull(SignatureAlgorithm.parse("ML-DSA-44"));
        assertNull(SignatureAlgorithm.parse("RSA"));
        assertNull(SignatureAlgorithm.parse(""));
        assertNull(SignatureAlgorithm.parse(null));
    }

    @ParameterizedTest
    @EnumSource(SignatureAlgorithm.class)
    @DisplayName("a generated key names its own algorithm, signs, and verifies")
    void generatedKeyRoundTrip(SignatureAlgorithm algorithm) throws Exception {
        KeyPair pair = algorithm.generateKeyPair();

        assertSame(algorithm, SignatureAlgorithm.ofPublicKey(spki(pair)));
        assertSame(algorithm, SignatureAlgorithm.ofPrivateKey(pair.getPrivate().getEncoded()));

        byte[] message = "hello".getBytes(StandardCharsets.UTF_8);
        Signature signer = algorithm.signature();
        signer.initSign(algorithm.privateKey(pair.getPrivate().getEncoded()));
        signer.update(message);
        byte[] signature = signer.sign();
        Signature verifier = algorithm.signature();
        verifier.initVerify(algorithm.publicKey(pair.getPublic().getEncoded()));
        verifier.update(message);
        assertTrue(verifier.verify(signature));
    }

    /**
     * {@code KeyFactory.getInstance("ML-DSA")} parses a key of every parameter set,
     * so a check that only parses would take an ML-DSA-65 key for ML-DSA-87 — and a
     * floor of ML-DSA-87 would then be met by the weaker key.
     */
    @Test
    @DisplayName("an ML-DSA-65 key is never read as ML-DSA-87, nor the other way round")
    void parameterSetsAreToldApart() throws Exception {
        KeyPair of65 = SignatureAlgorithm.ML_DSA_65.generateKeyPair();
        KeyPair of87 = SignatureAlgorithm.ML_DSA_87.generateKeyPair();

        assertSame(SignatureAlgorithm.ML_DSA_65, SignatureAlgorithm.ofPublicKey(spki(of65)));
        assertSame(SignatureAlgorithm.ML_DSA_87, SignatureAlgorithm.ofPublicKey(spki(of87)));
        assertThrows(GeneralSecurityException.class, () -> SignatureAlgorithm.ML_DSA_87.publicKey(of65.getPublic().getEncoded()));
        assertThrows(GeneralSecurityException.class, () -> SignatureAlgorithm.ML_DSA_65.publicKey(of87.getPublic().getEncoded()));
        assertThrows(GeneralSecurityException.class, () -> SignatureAlgorithm.ML_DSA_87.privateKey(of65.getPrivate().getEncoded()));
        assertThrows(GeneralSecurityException.class, () -> SignatureAlgorithm.ED25519.publicKey(of65.getPublic().getEncoded()));
        // And the Signature object refuses the other parameter set's key too.
        Signature of87Signature = SignatureAlgorithm.ML_DSA_87.signature();
        assertThrows(GeneralSecurityException.class, () -> of87Signature.initVerify(of65.getPublic()));
    }

    @Test
    @DisplayName("an ML-DSA-44 key, an RSA key and text that is no key at all are no key of a supported algorithm")
    void unsupportedKeysAreRefused() throws Exception {
        KeyPair of44 = KeyPairGenerator.getInstance("ML-DSA-44").generateKeyPair();
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);

        assertNull(SignatureAlgorithm.ofPublicKey(spki(of44)), "ML-DSA-44 is below the weakest parameter set offered");
        assertNull(SignatureAlgorithm.ofPrivateKey(of44.getPrivate().getEncoded()));
        assertNull(SignatureAlgorithm.ofPublicKey(spki(rsa.generateKeyPair())));
        assertNull(SignatureAlgorithm.ofPublicKey("not base64 !!"));
        assertNull(SignatureAlgorithm.ofPublicKey("base64key=="));
        assertNull(SignatureAlgorithm.ofPublicKey(""));
        assertNull(SignatureAlgorithm.ofPublicKey(null));
    }

    @Test
    @DisplayName("a signature of another length is an error to the verifier, not a match")
    void aSignatureOfTheWrongLengthNeverVerifies() throws Exception {
        KeyPair pair = SignatureAlgorithm.ML_DSA_65.generateKeyPair();
        Signature verifier = SignatureAlgorithm.ML_DSA_65.signature();
        verifier.initVerify(pair.getPublic());
        verifier.update("hello".getBytes(StandardCharsets.UTF_8));

        // 64 bytes: the length of an Ed25519 signature.
        assertThrows(SignatureException.class, () -> verifier.verify(new byte[64]));
    }
}
