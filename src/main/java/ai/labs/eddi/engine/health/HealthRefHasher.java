/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Hashes business references for agents with {@code healthConfig.hashRefs}:
 * HMAC-SHA256 of {@code name NUL value} under a per-deployment random salt,
 * hex-encoded.
 * <p>
 * The salt is the HMAC key, so it is kept <em>sealed</em> in the secrets vault
 * as a system value ({@link ISecretProvider#pinSystemValue}, under
 * {@value #SALT_NAME}), the way the audit ledger keeps its HMAC key: a database
 * dump or backup alone does not hold it, so it cannot be used to try
 * low-entropy references (phone numbers, order numbers) offline. The pin is an
 * insert-if-absent, so every replica agrees on one salt, and it is read once
 * per node. Without it (no vault, the vault unavailable, or the pin failing)
 * {@link #hash} answers {@code null}: the caller then records nothing rather
 * than the plain value (fail closed), and tries again on the next turn. The
 * salt is never exported or logged; a deployment whose vault metadata is reset
 * gets a new salt, after which references hashed before no longer match
 * (counted as unmatched events).
 * <p>
 * Builds before the sealed salt kept theirs in the vault's metadata under
 * {@value #LEGACY_SALT_META_KEY}. The sealed salt is a new value, not seeded
 * from it, so that row is of no further use: once this node has its sealed salt
 * it deletes the row; an absent row is not an error, and a failed delete is
 * logged and retried, never a reason to stop hashing. The delete repeats every
 * {@value #LEGACY_SWEEP_INTERVAL_MS} ms while the node hashes, because a
 * replica of an earlier build still running during a rolling upgrade can write
 * the row again; the row is gone for good only once the last such replica has
 * stopped.
 */
@ApplicationScoped
public class HealthRefHasher {

    private static final Logger LOGGER = Logger.getLogger(HealthRefHasher.class);

    /** System-value name of the per-deployment reference salt. */
    static final String SALT_NAME = "health-ref-salt";

    /** Metadata key of the salt of earlier builds, deleted once replaced. */
    static final String LEGACY_SALT_META_KEY = "health-ref-salt";

    static final int SALT_LENGTH = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final long RETRY_AFTER_MS = 60_000L;

    /** How often a node that has its sealed salt deletes the legacy row again. */
    static final long LEGACY_SWEEP_INTERVAL_MS = 600_000L;

    private final Instance<ISecretProvider> secrets;
    private final Instance<ISecretPersistence> persistence;
    private volatile byte[] salt;
    private volatile long lastFailure;
    volatile long lastLegacySweep;

    @Inject
    public HealthRefHasher(Instance<ISecretProvider> secrets, Instance<ISecretPersistence> persistence) {
        this.secrets = secrets;
        this.persistence = persistence;
    }

    /** With a fixed salt — for tests. */
    HealthRefHasher(byte[] salt) {
        this.secrets = null;
        this.persistence = null;
        this.salt = salt == null ? null : salt.clone();
    }

    /** For tests: a hasher with the given salt. */
    public static HealthRefHasher withSalt(byte[] salt) {
        return new HealthRefHasher(salt);
    }

    /**
     * The hex HMAC of a reference, or {@code null} when no salt is available.
     */
    public String hash(String name, String value) {
        if (name == null || value == null) {
            return null;
        }
        byte[] key = salt();
        if (key == null) {
            return null;
        }
        sweepLegacySalt();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(name.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    private byte[] salt() {
        byte[] cached = salt;
        if (cached != null) {
            return cached;
        }
        if (System.currentTimeMillis() - lastFailure < RETRY_AFTER_MS) {
            return null;
        }
        synchronized (this) {
            if (salt != null) {
                return salt;
            }
            try {
                if (secrets == null || !secrets.isResolvable()) {
                    fail("no secrets vault to keep the reference salt in");
                    return null;
                }
                ISecretProvider provider = secrets.get();
                if (!provider.isAvailable()) {
                    fail("the secrets vault is not available");
                    return null;
                }
                byte[] candidate = new byte[SALT_LENGTH];
                SECURE_RANDOM.nextBytes(candidate);
                String stored = provider.pinSystemValue(SALT_NAME, Base64.getEncoder().encodeToString(candidate));
                byte[] pinned = stored == null ? null : Base64.getDecoder().decode(stored);
                if (pinned == null || pinned.length < SALT_LENGTH) {
                    fail("the secrets vault kept no usable reference salt");
                    return null;
                }
                salt = pinned;
                deleteLegacySalt();
                return salt;
            } catch (SecretProviderException | RuntimeException e) {
                fail("the reference salt could not be read or created (" + e.getClass().getSimpleName() + ")");
                return null;
            }
        }
    }

    /** Deletes the legacy row again when the sweep interval has passed. */
    private void sweepLegacySalt() {
        if (persistence == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastLegacySweep >= LEGACY_SWEEP_INTERVAL_MS) {
            deleteLegacySalt();
        }
    }

    /**
     * Deletes the salt of earlier builds. Never throws: the sealed salt is already
     * in use, and the row is retried at the next sweep.
     */
    private void deleteLegacySalt() {
        lastLegacySweep = System.currentTimeMillis();
        try {
            if (persistence != null && persistence.isResolvable()) {
                persistence.get().deleteMetaValue(LEGACY_SALT_META_KEY);
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Agent Health: could not delete the reference salt of an earlier version from the vault metadata (%s); "
                    + "the next sweep tries again", e.getClass().getSimpleName());
        }
    }

    private void fail(String why) {
        lastFailure = System.currentTimeMillis();
        LOGGER.warnf("Agent Health: %s — hashed business references (healthConfig.hashRefs) are not recorded until it is available", why);
    }
}
