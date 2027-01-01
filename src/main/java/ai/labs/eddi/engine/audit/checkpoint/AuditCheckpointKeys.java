/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.secrets.ISecretProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.security.AsymmetricKey;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.NamedParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The deployment's checkpoint signing keys: one ML-DSA-87 key pair per key
 * version, generated the first time the version is used and kept in the secrets
 * vault.
 * <p>
 * <strong>Where a key lives.</strong> Both halves are pinned as one vault
 * system value named {@code audit-checkpoint-key:v<version>}, the same
 * mechanism that holds the ledger's HMAC key ({@code AuditKeyring}): sealed,
 * outside every tenant's secrets, not readable or deletable over the secrets
 * API, and written insert-if-absent, so replicas that generate a key at the
 * same moment all end up with the one that was stored first. One value for both
 * halves, because two values could be written by two different nodes.
 * <p>
 * <strong>Why the vault record is the trust anchor here.</strong> A system
 * value is authenticated by its sealing, so someone who can write to the
 * database but does not hold the vault's keys cannot replace a public key. That
 * is what lets the deployment verify its own checkpoints. An auditor outside
 * the deployment does not rely on it: they pin the public key out of band and
 * compare its id with the {@code key-id} every checkpoint signs.
 * <p>
 * <strong>Rotation.</strong> A new version is a new key pair; old versions stay
 * readable so their checkpoints keep verifying. See
 * {@code docs/audit-ledger.md}.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class AuditCheckpointKeys {

    /** Prefix of the vault system value holding one key version. */
    static final String KEY_NAME_PREFIX = "audit-checkpoint-key:v";

    private static final String ALGORITHM = "ML-DSA-87";
    private static final String VALUE_SEPARATOR = ":";

    private final Instance<ISecretProvider> secretProvider;

    /** Keys read or pinned so far. A key version never changes once pinned. */
    private final Map<Integer, CheckpointKey> cache = new ConcurrentHashMap<>();

    @Inject
    public AuditCheckpointKeys(Instance<ISecretProvider> secretProvider) {
        this.secretProvider = secretProvider;
    }

    /**
     * One key version.
     *
     * @param version
     *            the key version
     * @param keyId
     *            SHA-256 of {@code publicKey}'s SubjectPublicKeyInfo encoding, hex
     * @param publicKey
     *            the public half
     * @param privateKey
     *            the private half; never leaves this package, which is why the
     *            record and every method that hands it out are package-private.
     *            Callers outside get a {@link PublicCheckpointKey}
     */
    record CheckpointKey(int version, String keyId, PublicKey publicKey, PrivateKey privateKey) {

        /** The public half as Base64 X.509 SubjectPublicKeyInfo (DER). */
        String publicKeyBase64() {
            return Base64.getEncoder().encodeToString(publicKey.getEncoded());
        }

        /** This key without its private half. */
        PublicCheckpointKey publicView() {
            return new PublicCheckpointKey(version, keyId, publicKey);
        }

        @Override
        public String toString() {
            return "CheckpointKey[version=" + version + ", keyId=" + keyId + "]";
        }
    }

    /**
     * The public half of one key version: what leaves the checkpoint package, for
     * the REST API and for verifiers. It has no private half to expose, whatever
     * serialises it.
     *
     * @param version
     *            the key version
     * @param keyId
     *            SHA-256 of {@code publicKey}'s SubjectPublicKeyInfo encoding, hex
     * @param publicKey
     *            the public half
     */
    public record PublicCheckpointKey(int version, String keyId, PublicKey publicKey) {

        /** The public half as Base64 X.509 SubjectPublicKeyInfo (DER). */
        public String publicKeyBase64() {
            return Base64.getEncoder().encodeToString(publicKey.getEncoded());
        }
    }

    /** Raised when a key cannot be read, created or used. */
    public static class CheckpointKeyException extends RuntimeException {
        public CheckpointKeyException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The key of {@code version}, generated and pinned if the vault holds none.
     *
     * @throws CheckpointKeyException
     *             if the vault is unavailable or the stored key is unusable
     */
    CheckpointKey signingKey(int version) {
        // Signing needs the vault whether or not the key is cached: a warm node must
        // fail a run while the vault is down, exactly as a cold one does. The cache
        // only saves decoding.
        provider();
        Optional<CheckpointKey> existing = existingKey(version);
        if (existing.isPresent()) {
            return existing.get();
        }
        try {
            KeyPair candidate = KeyPairGenerator.getInstance("ML-DSA-87").generateKeyPair();
            String stored = provider().pinSystemValue(KEY_NAME_PREFIX + version, encode(candidate));
            CheckpointKey key = decode(version, stored);
            cache.put(version, key);
            return key;
        } catch (CheckpointKeyException e) {
            throw e;
        } catch (Exception e) {
            throw new CheckpointKeyException("Could not load or create checkpoint key version " + version + ": " + e.getMessage(), e);
        }
    }

    /**
     * The key of {@code version} if the vault holds one. Never creates a key.
     *
     * @throws CheckpointKeyException
     *             if the vault is unavailable or the stored key is unusable
     */
    Optional<CheckpointKey> existingKey(int version) {
        CheckpointKey cached = cache.get(version);
        if (cached != null) {
            return Optional.of(cached);
        }
        try {
            Optional<String> stored = provider().readSystemValue(KEY_NAME_PREFIX + version);
            if (stored.isEmpty()) {
                return Optional.empty();
            }
            CheckpointKey key = decode(version, stored.get());
            cache.put(version, key);
            return Optional.of(key);
        } catch (CheckpointKeyException e) {
            throw e;
        } catch (Exception e) {
            throw new CheckpointKeyException("Could not read checkpoint key version " + version + ": " + e.getMessage(), e);
        }
    }

    /**
     * The key of {@code version} as the vault holds it now, bypassing the decoded
     * cache. A write must be authorised by the live record: a cached pair is not
     * proof the vault still holds it, and a warm node would otherwise sign where a
     * cold one refuses. The cache is refreshed from the record, or emptied if the
     * record is gone. Never creates a key.
     *
     * @throws CheckpointKeyException
     *             if the vault is unavailable or the stored key is unusable
     */
    Optional<CheckpointKey> liveKey(int version) {
        try {
            Optional<String> stored = provider().readSystemValue(KEY_NAME_PREFIX + version);
            if (stored.isEmpty()) {
                cache.remove(version);
                return Optional.empty();
            }
            CheckpointKey key = decode(version, stored.get());
            cache.put(version, key);
            return Optional.of(key);
        } catch (CheckpointKeyException e) {
            throw e;
        } catch (Exception e) {
            throw new CheckpointKeyException("Could not read checkpoint key version " + version + ": " + e.getMessage(), e);
        }
    }

    /**
     * The public half of key {@code version} if the vault holds one. Never creates
     * a key.
     *
     * @throws CheckpointKeyException
     *             if the vault is unavailable or the stored key is unusable
     */
    public Optional<PublicCheckpointKey> existingPublicKey(int version) {
        return existingKey(version).map(CheckpointKey::publicView);
    }

    /** Signs {@code statement} with the private half of {@code key}, Base64. */
    String sign(CheckpointKey key, byte[] statement) {
        try {
            Signature signature = Signature.getInstance("ML-DSA-87");
            signature.initSign(key.privateKey());
            signature.update(statement);
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new CheckpointKeyException("Could not sign with checkpoint key version " + key.version(), e);
        }
    }

    /**
     * Whether {@code signatureBase64} is {@code publicKey}'s signature over
     * {@code statement}. Anything malformed is simply not a valid signature.
     */
    public static boolean verify(PublicKey publicKey, byte[] statement, String signatureBase64) {
        if (publicKey == null || signatureBase64 == null) {
            return false;
        }
        try {
            Signature signature = Signature.getInstance("ML-DSA-87");
            signature.initVerify(publicKey);
            signature.update(statement);
            return signature.verify(Base64.getDecoder().decode(signatureBase64));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    private ISecretProvider provider() {
        if (secretProvider == null || secretProvider.isUnsatisfied()) {
            throw new CheckpointKeyException("The secrets vault is not available; audit checkpoints need it to hold their signing key", null);
        }
        ISecretProvider provider = secretProvider.get();
        if (!provider.isAvailable()) {
            throw new CheckpointKeyException(
                    "The secrets vault is not available (no eddi.vault.master-key?); audit checkpoints need it to hold their signing key", null);
        }
        return provider;
    }

    private static String encode(KeyPair pair) {
        Base64.Encoder base64 = Base64.getEncoder();
        return ALGORITHM + VALUE_SEPARATOR + base64.encodeToString(pair.getPrivate().getEncoded()) + VALUE_SEPARATOR
                + base64.encodeToString(pair.getPublic().getEncoded());
    }

    /**
     * Signs a fixed challenge and verifies it: the two halves must belong together.
     */
    private static void requirePair(int version, PrivateKey privateKey, PublicKey publicKey) throws GeneralSecurityException {
        byte[] challenge = "eddi-audit-checkpoint-key-pair-check".getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("ML-DSA-87");
        signer.initSign(privateKey);
        signer.update(challenge);
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance("ML-DSA-87");
        verifier.initVerify(publicKey);
        verifier.update(challenge);
        if (!verifier.verify(signature)) {
            throw new CheckpointKeyException("Checkpoint key version " + version + " in the vault is not a matching key pair", null);
        }
    }

    private static CheckpointKey decode(int version, String stored) {
        String[] parts = stored == null ? new String[0] : stored.split(VALUE_SEPARATOR);
        if (parts.length != 3 || !ALGORITHM.equals(parts[0])) {
            throw new CheckpointKeyException("Checkpoint key version " + version + " in the vault is not an " + ALGORITHM + " key record", null);
        }
        try {
            byte[] spki = Base64.getDecoder().decode(parts[2]);
            KeyFactory factory = KeyFactory.getInstance("ML-DSA-87");
            PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(parts[1])));
            PublicKey publicKey = factory.generatePublic(new X509EncodedKeySpec(spki));
            requireParameterSet(version, privateKey);
            requireParameterSet(version, publicKey);
            requirePair(version, privateKey, publicKey);
            return new CheckpointKey(version, AuditCheckpointFormat.sha256Hex(spki), publicKey, privateKey);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new CheckpointKeyException("Checkpoint key version " + version + " in the vault cannot be read: " + e.getMessage(), e);
        }
    }

    /**
     * A key factory asked for one ML-DSA parameter set must not be trusted to
     * refuse another, so the key says which one it is.
     */
    private static void requireParameterSet(int version, AsymmetricKey key) {
        if (!(key.getParams() instanceof NamedParameterSpec spec) || !ALGORITHM.equalsIgnoreCase(spec.getName())) {
            throw new CheckpointKeyException("Checkpoint key version " + version + " is not an " + ALGORITHM + " key", null);
        }
    }
}
