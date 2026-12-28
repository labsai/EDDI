/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.AuditHmac.SigningKey;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.secrets.ISecretProvider;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The audit ledger's signing keys: the one new entries are signed with, and
 * every key an older entry may have been signed with.
 * <p>
 * <b>Why it exists.</b> The ledger's HMAC key used to be derived from the vault
 * master key and nothing else. Rotating the master key — the documented KEK
 * rotation — therefore silently changed the audit key too, and after the
 * restart every entry ever written failed verification: an operator following
 * the key-rotation runbook turned the whole historic ledger into "tampered".
 * The key was also the only one there was, so a key rotated on purpose had the
 * same effect.
 * <p>
 * <b>Where the signing key comes from</b>, first match wins:
 * <ol>
 * <li>{@code eddi.audit.hmac-key} ({@code EDDI_AUDIT_HMAC_KEY}) — a secret for
 * the ledger alone, independent of the vault master key. Rotating the master
 * key never touches it.</li>
 * <li>The key <em>pinned in the vault</em>. When the vault is available, the
 * key derived from the master key at the time is stored there, sealed, the
 * first time the ledger starts (an insert-if-absent, so every replica pins the
 * same one). From then on that pinned key is used, whatever the master key is:
 * KEK rotation re-wraps the vault's keys, so the pinned value survives it and
 * the ledger's key does not change.</li>
 * <li>The key derived from the current vault master key — the behaviour before
 * this class existed, and what a deployment signs with until the vault is
 * up.</li>
 * </ol>
 * <p>
 * <b>What verifies.</b> Every v5 entry names the key that signed it (see
 * {@link AuditHmac#V5_PREFIX}), and is checked with exactly that key. The
 * verification set is the signing key plus every other key this deployment can
 * derive: the configured one, the pinned one, the one from the current master
 * key, and any retired keys listed in {@code eddi.audit.hmac-previous-keys}.
 * <p>
 * <b>What an unknown key means.</b> The key id is text in the row, so anyone
 * who can write to the ledger can put any id there. An id is therefore reported
 * as {@code UNKNOWN_KEY} — "signed by a key this deployment used and no longer
 * holds" — only when the id is <em>recorded</em>: every key this keyring pins
 * or signs with is recorded in the vault as a sealed system value, which cannot
 * be forged without the vault's keys. An id that is neither held nor recorded
 * is {@code INVALID}, exactly like any other row that does not verify.
 */
@ApplicationScoped
public class AuditKeyring {

    private static final Logger LOGGER = Logger.getLogger(AuditKeyring.class);

    /** Name the master-derived key is pinned under in the vault. */
    static final String PINNED_KEY_NAME = "audit-hmac-key";

    /** Prefix of the system values recording each key id that has signed. */
    static final String KEY_ID_RECORD_PREFIX = "audit-key-id:";

    /** System value holding the instant this deployment first recorded signing. */
    static final String SIGNING_SINCE_NAME = "audit-signing-since";

    private static final long MIN_PIN_RETRY_MILLIS = 30_000L;
    private static final long MAX_PIN_RETRY_MILLIS = 600_000L;

    private final Optional<String> masterKey;
    private final Optional<String> configuredKey;
    private final List<String> previousKeys;
    private final Instance<ISecretProvider> secretProvider;

    private SigningKey masterDerived;
    private SigningKey configured;
    private final List<SigningKey> retired = new ArrayList<>();
    private volatile SigningKey pinned;
    private volatile SigningKey signing;
    private volatile List<SigningKey> verification = List.of();
    private volatile boolean initialized;

    /** Key ids known to be recorded in the vault — a positive cache only. */
    private final Set<String> recordedKeyIds = ConcurrentHashMap.newKeySet();
    /**
     * Whether every key this keyring holds is recorded. Cleared until a recording
     * pass succeeds for all of them, so a failed write is retried from
     * {@link #signingKey()} instead of leaving that key unrecorded until restart.
     */
    private volatile boolean keyIdsRecorded;

    /** What {@link #SIGNING_SINCE_NAME} holds; null until it was pinned or read. */
    private volatile Instant signingSince;

    /**
     * When the next pin attempt may run, in {@link System#currentTimeMillis()}.
     * Zero until the first attempt fails.
     */
    private final AtomicLong nextPinAttempt = new AtomicLong();
    private volatile long pinRetryMillis = MIN_PIN_RETRY_MILLIS;
    private final AtomicBoolean pinInProgress = new AtomicBoolean();

    /** Where {@link #deriveEarly} runs the derivation; replaced only by tests. */
    private ThreadFactory derivationThreads = Thread.ofVirtual().name("audit-keyring-derive").factory();

    @Inject
    public AuditKeyring(@ConfigProperty(name = "eddi.vault.master-key") Optional<String> masterKey,
            @ConfigProperty(name = "eddi.audit.hmac-key") Optional<String> configuredKey,
            @ConfigProperty(name = "eddi.audit.hmac-previous-keys") Optional<List<String>> previousKeys,
            Instance<ISecretProvider> secretProvider) {
        this.masterKey = masterKey.filter(key -> !key.isBlank());
        this.configuredKey = configuredKey.filter(key -> !key.isBlank());
        this.previousKeys = previousKeys.map(keys -> keys.stream().filter(key -> key != null && !key.isBlank()).toList()).orElse(List.of());
        this.secretProvider = secretProvider;
    }

    /**
     * A keyring derived from a master key alone, with no vault to pin in — the
     * shape every deployment had before this class, and what a service built
     * outside CDI uses.
     */
    public static AuditKeyring fromMasterKey(String masterKey) {
        AuditKeyring keyring = new AuditKeyring(Optional.ofNullable(masterKey), Optional.empty(), Optional.empty(), null);
        keyring.initialize();
        return keyring;
    }

    /**
     * Starts deriving the keys on a virtual thread, ahead of the vault's own
     * startup observer.
     * <p>
     * Both derivations are 600,000-iteration PBKDF2 — this one and the vault's KEK
     * in {@code VaultSecretProvider} — and they used to run one after the other on
     * the main thread, a few hundred milliseconds each. They share no input, so the
     * audit keys are derived while the vault loads its salt and derives the KEK.
     * Nothing about the keys changes: the same {@link #initialize()} runs, only on
     * another thread. {@link #onStartup} joins it before readiness by calling
     * {@link #initialize()}, which waits on this object's monitor until the
     * derivation holding it is done. A derivation that fails here is not lost:
     * {@code initialized} stays false, and the next caller derives again on its own
     * thread and sees the failure.
     */
    void deriveEarly(@Observes
    @Priority(Interceptor.Priority.APPLICATION - 100) StartupEvent event) {
        OrgJobs.run("startup:AuditKeyring.deriveEarly", () -> deriveEarlyBound(event));
    }

    private void deriveEarlyBound(StartupEvent event) {
        if (initialized) {
            return;
        }
        derivationThreads.newThread(() -> {
            try {
                initialize();
            } catch (RuntimeException e) {
                LOGGER.debugf("Audit Ledger: early key derivation failed, retried on first use: %s", e.getMessage());
            }
        }).start();
    }

    /**
     * Derives every configured key. PBKDF2 at 600,000 iterations per key, so this
     * runs once. Every method that reads a key calls it first; it is deliberately
     * not a {@code @PostConstruct}, which would run the derivation on whichever
     * thread first touched the bean — {@link #deriveEarly}'s, the main one.
     */
    void initialize() {
        // Volatile fast path: this is reached for every audit entry signed, and must
        // not take a lock once the keys exist.
        if (initialized) {
            return;
        }
        synchronized (this) {
            if (initialized) {
                return;
            }
            masterDerived = masterKey.map(key -> AuditHmac.signingKey(AuditHmac.deriveHmacKey(key))).orElse(null);
            configured = configuredKey.map(key -> AuditHmac.signingKey(AuditHmac.deriveHmacKey(key))).orElse(null);
            for (String previous : previousKeys) {
                retired.add(AuditHmac.signingKey(AuditHmac.deriveHmacKey(previous)));
            }
            signing = configured != null ? configured : masterDerived;
            rebuildVerificationSet();
            initialized = true;
        }
        if (configured != null) {
            LOGGER.infof("Audit Ledger: signing with the independent audit key (eddi.audit.hmac-key, key id %s).", configured.id());
        }
    }

    /**
     * Pins the master-derived key in the vault, or adopts the one pinned earlier.
     * <p>
     * Runs after the vault's own startup observer, which is what makes the vault's
     * availability settled here. A failure is not final: {@link #signingKey()}
     * retries with backoff, so a transient database error at boot does not leave
     * the node signing with a master-derived key until its next restart.
     */
    void onStartup(@Observes
    @Priority(Interceptor.Priority.APPLICATION + 100) StartupEvent event) {
        OrgJobs.run("startup:AuditKeyring.onStartup", () -> onStartupBound(event));
    }

    private void onStartupBound(StartupEvent event) {
        pinWithVault();
    }

    /**
     * Whether a pin is still owed: there is a key to pin and a vault to pin it in.
     */
    private boolean pinOutstanding() {
        return pinned == null && masterDerived != null && secretProvider != null && !secretProvider.isUnsatisfied();
    }

    /**
     * One pin attempt, unless another is running or the backoff has not elapsed.
     *
     * @return whether the key is pinned when this returns
     */
    boolean pinWithVault() {
        initialize();
        if (!pinOutstanding()) {
            return pinned != null;
        }
        if (System.currentTimeMillis() < nextPinAttempt.get() || !pinInProgress.compareAndSet(false, true)) {
            return false;
        }
        try {
            ISecretProvider provider = secretProvider.get();
            if (!provider.isAvailable()) {
                scheduleRetry();
                return false;
            }
            String stored = provider.pinSystemValue(PINNED_KEY_NAME, Base64.getEncoder().encodeToString(masterDerived.hmacKey()));
            SigningKey pinnedKey = AuditHmac.signingKey(Base64.getDecoder().decode(stored));
            synchronized (this) {
                pinned = pinnedKey;
                if (configured == null) {
                    signing = pinnedKey;
                }
                rebuildVerificationSet();
            }
            pinRetryMillis = MIN_PIN_RETRY_MILLIS;
            if (!recordKeyIds(provider)) {
                scheduleRetry();
            }
            if (!pinnedKey.id().equals(masterDerived.id())) {
                LOGGER.infof("Audit Ledger: using the audit key pinned in the vault (key id %s); the vault master key has been rotated since "
                        + "it was pinned, and the ledger's key deliberately has not.", pinnedKey.id());
            }
            return true;
        } catch (Exception e) {
            scheduleRetry();
            LOGGER.warnf("Audit Ledger: could not pin the audit key in the vault (%s). Entries are signed with the key derived from the "
                    + "current master key, id %s, until a retry succeeds (next in %ds).", e.getMessage(), masterDerived.id(), pinRetryMillis / 1000);
            return false;
        } finally {
            pinInProgress.set(false);
        }
    }

    private void scheduleRetry() {
        nextPinAttempt.set(System.currentTimeMillis() + pinRetryMillis);
        pinRetryMillis = Math.min(pinRetryMillis * 2, MAX_PIN_RETRY_MILLIS);
    }

    /**
     * Test seam: observe the thread {@link #deriveEarly} hands the derivation to.
     */
    void setDerivationThreadsForTesting(ThreadFactory threads) {
        this.derivationThreads = threads;
    }

    /** Test seam: retry without waiting. */
    void resetPinBackoffForTesting() {
        nextPinAttempt.set(0);
        pinRetryMillis = 0;
    }

    /**
     * Records every key this keyring signs with, or signed with before the pin, as
     * a sealed system value — the proof {@link #isRecordedKeyId} needs.
     * Best-effort: an unrecorded key only means its rows would report INVALID
     * rather than UNKNOWN_KEY if the key were ever lost.
     */
    private boolean recordKeyIds(ISecretProvider provider) {
        boolean all = true;
        for (SigningKey key : new SigningKey[]{signing, pinned, masterDerived, configured}) {
            if (key == null || recordedKeyIds.contains(key.id())) {
                continue;
            }
            try {
                provider.pinSystemValue(KEY_ID_RECORD_PREFIX + key.id(), key.id());
                recordedKeyIds.add(key.id());
            } catch (Exception e) {
                all = false;
                LOGGER.debugf("Audit Ledger: could not record key id %s: %s", key.id(), e.getMessage());
            }
        }
        if (signing != null && signingSince == null) {
            try {
                // The first writer wins, so this is the first start that recorded it, and
                // every node reads the same instant.
                signingSince = Instant.parse(provider.pinSystemValue(SIGNING_SINCE_NAME, Instant.now().toString()));
            } catch (Exception e) {
                all = false;
                LOGGER.debugf("Audit Ledger: could not record when signing began: %s", e.getMessage());
            }
        }
        keyIdsRecorded = all;
        return all;
    }

    /**
     * One more recording pass after the pin succeeded but a key id did not get
     * recorded, under the same backoff and single-flight guard as the pin retry.
     */
    private void retryRecordKeyIds() {
        if (System.currentTimeMillis() < nextPinAttempt.get() || !pinInProgress.compareAndSet(false, true)) {
            return;
        }
        try {
            ISecretProvider provider = secretProvider.get();
            if (provider.isAvailable() && recordKeyIds(provider)) {
                pinRetryMillis = MIN_PIN_RETRY_MILLIS;
            } else {
                scheduleRetry();
            }
        } catch (Exception e) {
            scheduleRetry();
            LOGGER.debugf("Audit Ledger: could not record key ids: %s", e.getMessage());
        } finally {
            pinInProgress.set(false);
        }
    }

    /**
     * Whether {@code keyId} is a key this deployment recorded as having signed.
     * Consulted only for a v5 entry naming a key the deployment does not hold; see
     * the class comment for why an unrecorded id is reported as INVALID.
     */
    public boolean isRecordedKeyId(String keyId) {
        if (keyId == null) {
            return false;
        }
        if (recordedKeyIds.contains(keyId)) {
            return true;
        }
        if (secretProvider == null || secretProvider.isUnsatisfied()) {
            return false;
        }
        try {
            ISecretProvider provider = secretProvider.get();
            // The value must be the id itself. System values are sealed bound to their
            // name, so a copied or hand-written row cannot produce it.
            boolean recorded = provider.isAvailable() && provider.readSystemValue(KEY_ID_RECORD_PREFIX + keyId).filter(keyId::equals).isPresent();
            if (recorded) {
                recordedKeyIds.add(keyId);
            }
            return recorded;
        } catch (Exception e) {
            LOGGER.debugf("Audit Ledger: could not look up key id %s: %s", keyId, e.getMessage());
            return false;
        }
    }

    private void rebuildVerificationSet() {
        Map<String, SigningKey> byId = new LinkedHashMap<>();
        for (SigningKey key : new SigningKey[]{signing, configured, pinned, masterDerived}) {
            if (key != null) {
                byId.putIfAbsent(key.id(), key);
            }
        }
        for (SigningKey key : retired) {
            byId.putIfAbsent(key.id(), key);
        }
        verification = List.copyOf(byId.values());
    }

    /**
     * The key new entries are signed with, or null when signing is disabled. Also
     * where a failed pin, or a key id that failed to be recorded after the pin, is
     * retried, with backoff, off the lock.
     */
    public SigningKey signingKey() {
        initialize();
        if (pinned == null) {
            if (pinOutstanding()) {
                pinWithVault();
            }
        } else if (!keyIdsRecorded) {
            retryRecordKeyIds();
        }
        return signing;
    }

    /**
     * Since when every entry of this deployment is signed, as sealed in the vault:
     * an entry written later that carries no signature lost it. Empty without a
     * vault, or while the vault could not be asked.
     */
    public Optional<Instant> signingSince() {
        return Optional.ofNullable(signingSince);
    }

    /** Every key an entry may be verified with, the signing key first. */
    public List<SigningKey> verificationKeys() {
        initialize();
        return verification;
    }

    /**
     * The keyed pseudonym of {@code userId} under every verification key, by key id
     * — what GDPR erasure writes into the v5 rows each key signed, so that erasing
     * a user leaves those signatures intact.
     */
    public Map<String, String> keyedPseudonymsFor(String userId) {
        Map<String, String> pseudonyms = new LinkedHashMap<>();
        for (SigningKey key : verificationKeys()) {
            pseudonyms.put(key.id(), AuditHmac.keyedPseudonymFor(userId, key.pseudonymKey()));
        }
        return pseudonyms;
    }
}
