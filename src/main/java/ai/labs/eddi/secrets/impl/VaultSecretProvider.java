/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.cluster.events.IClusterEventBus;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.SealedDataRotationParticipant;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultStartupBanner;
import ai.labs.eddi.secrets.crypto.EnvelopeCrypto;
import ai.labs.eddi.secrets.crypto.VaultChecksum;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.crypto.VaultMasterKeyStrength;
import ai.labs.eddi.secrets.crypto.VaultSaltManager;
import io.quarkus.runtime.LaunchMode;
import ai.labs.eddi.secrets.model.*;
import ai.labs.eddi.secrets.persistence.DamagedMetadataException;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import ai.labs.eddi.secrets.persistence.PersistenceException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.AbstractMap.SimpleEntry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Production-grade {@link ISecretProvider} using envelope encryption with
 * persistent storage.
 * <p>
 * <b>Architecture:</b>
 * <ul>
 * <li>Secrets are encrypted with a tenant-scoped DEK (Data Encryption Key)</li>
 * <li>DEKs are encrypted with the KEK (Key Encryption Key) derived from the
 * master key</li>
 * <li>Both secrets and DEKs are persisted via {@link ISecretPersistence}
 * (MongoDB or PostgreSQL)</li>
 * <li>Secrets are stored at the <b>tenant level</b>; which agents may use one
 * is governed by {@code allowedAgents} (see below)</li>
 * </ul>
 * <p>
 * <b>Key rotation:</b> Supports both DEK rotation and KEK rotation. DEK
 * rotation is per-tenant and <b>additive</b>: it installs a new DEK generation
 * and then sweeps existing rows onto it, rather than replacing a key underneath
 * data that names it. Every ciphertext records the generation that sealed it,
 * so a sweep that stops halfway leaves every row readable and the rotation safe
 * to re-run. KEK rotation re-wraps every generation of every tenant with a new
 * master key and does not touch any ciphertext.
 * <p>
 * <b>Access model:</b> {@code allowedAgents} is not consulted here — this class
 * resolves secrets and does not police who asked. It is checked one level up:
 * when an agent is deployed, by {@link ai.labs.eddi.secrets.VaultGrantGate},
 * and whenever a reference is resolved, by
 * {@link ai.labs.eddi.secrets.SecretResolver} for the {@code SecretAccess} the
 * caller names. Both block or merely log according to
 * {@code eddi.vault.grant-enforcement}. Internal readers that call this class
 * directly (agent signing keys) read a namespace the resolver refuses.
 * <p>
 * The KEK (Master Key) is supplied via the {@code EDDI_VAULT_MASTER_KEY}
 * environment variable. If not set, the provider is disabled and all operations
 * throw exceptions.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class VaultSecretProvider implements ISecretProvider {

    private static final Logger LOGGER = Logger.getLogger(VaultSecretProvider.class);

    private final Optional<String> masterKeyConfig;
    private final ISecretPersistence persistence;
    private final VaultSaltManager saltManager;
    private final MeterRegistry meterRegistry;

    /**
     * Everything else that stores data sealed with a tenant DEK. Discovered through
     * CDI so this package stays a leaf - see {@link SealedDataRotationParticipant}.
     */
    private final Instance<SealedDataRotationParticipant> rotationParticipants;

    /**
     * Meta key of the KEK check value: a known constant sealed under the vault's
     * current KEK.
     * <p>
     * It answers one question cheaply — "is the KEK this node holds still the
     * vault's KEK?" — and is consulted before a node wraps a new DEK or creates the
     * checksum key. After a KEK rotation every other replica keeps running on the
     * old master key until it is restarted; before this check such a replica would
     * happily wrap a new tenant's DEK under the retired KEK, and that DEK — and
     * every secret sealed with it — became unreadable the moment the replica
     * restarted with the new key.
     */
    static final String KEK_CHECK_META_KEY = "vault-kek-check";

    /**
     * The tenant whose DEKs seal EDDI's own system values — see
     * {@link #pinSystemValue}. Its name is a valid tenant id, so it is refused
     * explicitly where destroying its DEKs would destroy those values.
     */
    public static final String SYSTEM_TENANT = "__eddi-system";

    static final String SYSTEM_VALUE_META_PREFIX = "system-value:";

    private static final String KEK_CHECK_PLAINTEXT = "eddi-vault-kek-check";
    private static final byte[] KEK_CHECK_AAD = "eddi-kek-check|v1".getBytes(StandardCharsets.UTF_8);

    /**
     * How many catch-up passes a KEK rotation makes for DEKs created mid-rotation.
     */
    private static final int KEK_CATCH_UP_PASSES = 3;

    private volatile byte[] kek; // Key Encryption Key derived from master key

    /**
     * A second KEK this node can open DEKs with, or null: the one derived from the
     * pending salt of a legacy-salt KEK rotation that did not finish. Some DEKs may
     * already be wrapped under it, and they must keep opening until the rotation is
     * re-run.
     */
    private volatile byte[] fallbackKek;
    private volatile boolean available = false;

    /**
     * Deployment-wide HMAC key for keyed secret checksums. Random, generated once
     * and persisted <em>KEK-wrapped</em> (and re-wrapped on KEK rotation) so it
     * survives rotation (see {@link #checksumKey()}); loaded lazily.
     * Package-private for tests.
     */
    volatile byte[] checksumKey;

    /**
     * Production opt-out for the master-key strength gate, mirroring
     * {@code eddi.security.allow-unauthenticated}. When {@code true}, a weak master
     * key downgrades the production boot failure to a WARN so a brownfield
     * deployment can boot, rotate to a strong key, and then remove the flag —
     * rather than being wedged (a weak-but-functional key cannot be changed without
     * a booted vault to run {@code rotate-kek}). Field-injected so the test seam
     * constructor need not carry it. Package-private for tests.
     */
    @ConfigProperty(name = "eddi.vault.allow-weak-master-key", defaultValue = "false")
    boolean allowWeakMasterKey;

    /**
     * The operator's choice about values sealed before ciphertexts were bound to
     * their rows (no AAD): {@code true} always opens them, {@code false} never
     * does. Unset — the default — the vault decides for itself: it re-seals such
     * values, and stops opening them once a pass over everything found none left
     * (see {@link VaultUnboundRetirement}). Field-injected, like
     * {@link #allowWeakMasterKey}; unset when built without a container.
     */
    @ConfigProperty(name = "eddi.vault.accept-unbound-legacy-data")
    Optional<Boolean> acceptUnboundLegacyData = Optional.empty();

    /**
     * Whether a secret's grant lists are checked against their keyed tags:
     * {@code auto} (check, with an upgrade window), {@code enforce} (check, no
     * window ever) or {@code off}. See {@link VaultGrantGuard}. Read once, at
     * startup.
     */
    @ConfigProperty(name = "eddi.vault.grant-binding", defaultValue = "auto")
    String grantBinding = "auto";

    /** {@link #grantBinding} as parsed at startup. */
    volatile VaultGrantGuard.Mode grantMode = VaultGrantGuard.Mode.AUTO;

    /**
     * How long after the first start with these checks a row from before them, or
     * one an older node wrote, is still accepted. Longer than any rolling upgrade.
     */
    @ConfigProperty(name = "eddi.vault.binding-settle-period", defaultValue = "PT24H")
    Duration bindingSettlePeriod = Duration.ofHours(24);

    /** The time, for the two migrations. Package-private for tests. */
    Supplier<Instant> clock = Instant::now;

    /** Package-private for the tests of its pass. */
    final VaultGrantGuard grantGuard;
    private final VaultUnboundRetirement unboundRetirement;

    /** Which node runs the last pass; a courtesy, never what makes it correct. */
    private final VaultStateMarker lastPassClaim;

    /**
     * The claim this node wrote last, so that its own repeat is not turned away.
     */
    private volatile Instant ownClaim;

    /** How long a claim on the last pass keeps other nodes waiting. */
    private static final Duration LAST_PASS_CLAIM = Duration.ofMinutes(10);

    /**
     * Every open that needed the unbound fallback — what tells an operator it is
     * safe to retire.
     */
    private Counter legacyUnboundOpenedCounter;

    // ─── Metrics ───
    private Counter resolveCounter;
    private Counter storeCounter;
    private Counter deleteCounter;
    private Counter rotateCounter;
    private Counter grantUpdateCounter;
    private Counter errorCounter;
    private Timer resolveTimer;
    private Timer storeTimer;

    /**
     * Told of every deletion, whatever asked for it (an administrator, a user's
     * erasure, a deleted conversation), so the value is not kept for the log scrub.
     * Field-injected, like {@link #clusterEvents}; null in tests built with
     * {@code new}.
     */
    @Inject
    ResolvedCredentials resolvedCredentials;

    @Inject
    IClusterEventBus clusterEvents;

    @Inject
    public VaultSecretProvider(@ConfigProperty(name = "eddi.vault.master-key") Optional<String> masterKeyConfig, ISecretPersistence persistence,
            VaultSaltManager saltManager, MeterRegistry meterRegistry, Instance<SealedDataRotationParticipant> rotationParticipants) {
        this.masterKeyConfig = masterKeyConfig;
        this.persistence = persistence;
        this.saltManager = saltManager;
        this.meterRegistry = meterRegistry;
        this.rotationParticipants = rotationParticipants;
        Supplier<byte[]> tagKey = () -> deploymentSubkey(VaultGrantBinding.KEY_LABEL);
        this.grantGuard = new VaultGrantGuard(persistence, tagKey, this::holdsStoredChecksumKey, () -> grantMode, () -> bindingSettlePeriod,
                () -> clock.get(), meterRegistry);
        this.unboundRetirement = new VaultUnboundRetirement(persistence, tagKey, () -> acceptUnboundLegacyData, () -> bindingSettlePeriod,
                () -> clock.get());
        this.lastPassClaim = new VaultStateMarker(persistence, tagKey, "vault-binding-last-pass-claim");
    }

    /**
     * Test seam: no sealed-data participants.
     * <p>
     * Rotation then re-seals only the secret collection, which is exactly what the
     * pre-participant behaviour was — fine for a test that is not about rotation,
     * and never what production wires up.
     */
    VaultSecretProvider(Optional<String> masterKeyConfig, ISecretPersistence persistence, VaultSaltManager saltManager,
            MeterRegistry meterRegistry) {
        this(masterKeyConfig, persistence, saltManager, meterRegistry, null);
    }

    @PostConstruct
    void initMetrics() {
        this.resolveCounter = meterRegistry.counter("eddi.vault.resolve.count");
        this.storeCounter = meterRegistry.counter("eddi.vault.store.count");
        this.deleteCounter = meterRegistry.counter("eddi.vault.delete.count");
        this.rotateCounter = meterRegistry.counter("eddi.vault.rotate.count");
        // Counted separately from stores, not folded into them: a spike in grant
        // widening is a different operational signal from a spike in key rotation,
        // and folding the two would hide it.
        this.grantUpdateCounter = meterRegistry.counter("eddi.vault.grant.update.count");
        this.errorCounter = meterRegistry.counter("eddi.vault.errors.count");
        this.legacyUnboundOpenedCounter = meterRegistry.counter("eddi.vault.legacy.unbound.opened.count");
        this.resolveTimer = meterRegistry.timer("eddi.vault.resolve.duration");
        this.storeTimer = meterRegistry.timer("eddi.vault.store.duration");
    }

    /**
     * Turns the vault on.
     * <p>
     * The priority orders this <em>among {@link StartupEvent} observers only</em>:
     * {@link Interceptor.Priority#APPLICATION} is below the CDI default of
     * {@code APPLICATION + 500}, so every observer that does not name a lower
     * priority of its own sees {@link #isAvailable()} already settled. It orders
     * nothing else. {@code @PostConstruct} callbacks are outside that sequence
     * entirely — {@link ai.labs.eddi.secrets.SecretResolver} reads
     * {@code isAvailable()} from one, which fires whenever that bean is first
     * instantiated and may well be before this observer has run. Callers on that
     * side must tolerate a not-yet-available vault rather than rely on ordering.
     */
    void onStartup(@Observes
    @Priority(Interceptor.Priority.APPLICATION) StartupEvent event) {
        OrgJobs.run("startup:VaultSecretProvider.onStartup", () -> onStartupBound(event));
    }

    private void onStartupBound(StartupEvent event) {
        // Before anything else, and also without a master key: an unusable value fails
        // the start, as it does for eddi.vault.grant-enforcement.
        this.grantMode = VaultGrantGuard.Mode.parseStrict(grantBinding);

        if (masterKeyConfig.isEmpty() || masterKeyConfig.get().isBlank()) {
            VaultStartupBanner.printDisabled();
            return;
        }

        // Refuse to protect real secrets with a weak or publicly-known master key.
        // Fails startup in production, warns (and continues) in development/test —
        // the same production-only enforcement AuthStartupGuard applies to OIDC. The
        // eddi.vault.allow-weak-master-key opt-out downgrades the production failure to
        // a WARN so a brownfield deployment on a weak key can boot, rotate to a strong
        // key, and remove the flag — instead of being wedged (the key cannot be changed
        // without a booted vault).
        VaultMasterKeyStrength.weakness(masterKeyConfig.get()).ifPresent(reason -> {
            boolean prod = getLaunchMode() == LaunchMode.NORMAL;
            if (prod && !allowWeakMasterKey) {
                throw new IllegalStateException("[VAULT] Refusing to start: " + reason + ". "
                        + "Set EDDI_VAULT_MASTER_KEY to a strong, unique passphrase (at least " + VaultMasterKeyStrength.MIN_LENGTH
                        + " characters); the installer can generate one. If you must boot on the current key to migrate off it, set "
                        + "eddi.vault.allow-weak-master-key=true, then rotate the key (POST /secretstore/secrets/admin/rotate-kek) and "
                        + "remove the flag.");
            }
            if (prod) {
                LOGGER.warnf("[VAULT] %s. Booting anyway because eddi.vault.allow-weak-master-key=true — rotate to a strong key via "
                        + "POST /secretstore/secrets/admin/rotate-kek and remove the flag.", reason);
            } else {
                LOGGER.warnf("[VAULT] %s. This is tolerated in %s mode but would FAIL startup in production. "
                        + "Set EDDI_VAULT_MASTER_KEY to a strong, unique passphrase.", reason, getLaunchMode().name().toLowerCase());
            }
        });

        // Initialize per-deployment salt (generates on first boot, loads on
        // subsequent). Throws when the salt cannot be established, which fails the
        // start: every fall-back would derive a KEK that may not be the one the DEKs
        // are wrapped with.
        saltManager.initialize();

        this.kek = EnvelopeCrypto.deriveKeyFromString(masterKeyConfig.get(), saltManager.getSalt());
        // The keyed-checksum key is loaded lazily (see checksumKey()), not derived from
        // the KEK here: it must survive KEK rotation, so it is a random deployment key
        // persisted sealed rather than a function of the rotating master key.

        if (saltManager.isUsingLegacySalt()) {
            LOGGER.warn("[VAULT] Using legacy fixed salt for KEK derivation. "
                    + "Run KEK rotation to migrate to a per-deployment random salt.");
            try {
                byte[] pendingSalt = saltManager.getPendingSalt();
                if (pendingSalt != null) {
                    this.fallbackKek = EnvelopeCrypto.deriveKeyFromString(masterKeyConfig.get(), pendingSalt);
                }
            } catch (PersistenceException e) {
                LOGGER.warn("[VAULT] Could not check for an unfinished salt migration: " + e.getMessage());
            }
        }

        this.available = true;
        reconcileKekCheck();

        VaultStartupBanner.printEnabled();
    }

    @Override
    public String resolve(SecretReference reference) throws SecretNotFoundException, SecretProviderException {
        return resolveRecord(reference, null).plaintext();
    }

    /**
     * One read of the stored row: {@code beforeDecrypt} sees its metadata, and the
     * plaintext is decrypted from the same row, so the two are one state of the
     * secret (#1179). A legacy row re-sealed by this read reports the keyed
     * checksum the guarded write just gave it, which is what the row holds from
     * then on.
     */
    @Override
    public ResolvedSecret resolveWithMetadata(SecretReference reference, Consumer<SecretMetadata> beforeDecrypt)
            throws SecretNotFoundException, SecretProviderException {
        return resolveRecord(reference, beforeDecrypt);
    }

    private ResolvedSecret resolveRecord(SecretReference reference, Consumer<SecretMetadata> beforeDecrypt)
            throws SecretNotFoundException, SecretProviderException {
        ensureAvailable();
        resolveCounter.increment();
        Timer.Sample sample = Timer.start(meterRegistry);

        try {
            var secretOpt = persistence.findSecret(reference.tenantId(), reference.keyName());
            if (secretOpt.isEmpty()) {
                throw new SecretNotFoundException("Secret not found: " + describe(reference));
            }

            EncryptedSecret secret = secretOpt.get();
            // Before the grant is shown to anybody who decides by it, and before a data
            // key is fetched: a grant this deployment did not write is not believed.
            try {
                grantGuard.requireVerified(secret);
            } catch (VaultGrantGuard.TagKeyUnavailableException e) {
                // The key the tags are checked with does not open. On a node with the
                // wrong master key the data key does not open either, and that failure
                // says what to do about the master key; otherwise the refusal stands.
                dekFor(reference.tenantId(), secret.getDekId());
                throw e;
            }
            SecretMetadata metadata = metadataOf(secret);
            if (beforeDecrypt != null) {
                beforeDecrypt.accept(metadata);
            }

            // Decrypt: KEK → the DEK generation this row names → plaintext. Not the
            // newest generation: a row the last rotation's sweep has not reached yet is
            // still sealed with an older one, and that one still exists.
            byte[] dek = dekFor(reference.tenantId(), secret.getDekId());
            Opened opened = openSecret(secret, dek);
            String plaintext = opened.plaintext();
            if (opened.legacy()) {
                String upgradedChecksum = retireLegacySealing(secret, dek, plaintext);
                if (upgradedChecksum != null) {
                    metadata = new SecretMetadata(metadata.tenantId(), metadata.keyName(), metadata.createdAt(), metadata.lastAccessedAt(),
                            metadata.lastRotatedAt(), upgradedChecksum, metadata.description(), metadata.allowedAgents(), metadata.allowedHosts());
                }
            }

            // Update last accessed timestamp (best-effort, fire-and-forget)
            updateLastAccessed(secret);

            return new ResolvedSecret(plaintext, metadata);
        } catch (SecretNotFoundException e) {
            // Not a vault failure: the store answered, and the answer is "no such
            // key". Counting it made eddi.vault.errors.count useless as a signal —
            // AgentSigningService probes for a signing key on every signing attempt,
            // most agents never have one, and the counter climbed by one per turn
            // on a healthy deployment, so the EddiVaultErrors alert could only ever
            // be on. A missing ${eddivault:...} reference is still counted, by
            // SecretResolver as eddi.vault.resolve.errors.
            throw e;
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while resolving " + describe(reference), e);
        } catch (EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Decryption failure for " + describe(reference), e);
        } finally {
            sample.stop(resolveTimer);
        }
    }

    /**
     * Update lastAccessedAt in a best-effort manner. Failures are logged but do not
     * propagate — a failed timestamp update should never break secret resolution.
     */
    private void updateLastAccessed(EncryptedSecret secret) {
        try {
            // A single-field write, never upsertSecret(secret): re-upserting the row
            // read at the start of resolve() wrote back every field as it was then, so a
            // grant edit (or rotation) landing in between was silently reverted.
            persistence.touchLastAccessed(secret.getTenantId(), secret.getKeyName(), Instant.now());
        } catch (PersistenceException e) {
            LOGGER.debugf("Failed to update lastAccessedAt for %s/%s: %s", sanitize(secret.getTenantId()), sanitize(secret.getKeyName()),
                    e.getMessage());
        }
    }

    @Override
    public GrantWrite store(SecretReference reference, String plaintext, String description, List<String> allowedAgents, List<String> allowedHosts)
            throws SecretProviderException {
        return write(reference, plaintext, description, allowedAgents, allowedAgents, allowedHosts);
    }

    @Override
    public GrantWrite storeGrantingAllOnCreate(SecretReference reference, String plaintext, String description, List<String> allowedHosts)
            throws SecretProviderException {
        return write(reference, plaintext, description, null, List.of(SecretMetadata.WILDCARD_AGENT), allowedHosts);
    }

    /**
     * @param allowedAgents
     *            the grant of an existing row; null keeps it
     * @param agentsOnCreate
     *            the grant of a row this call inserts
     */
    private GrantWrite write(SecretReference reference, String plaintext, String description, List<String> allowedAgents,
                             List<String> agentsOnCreate, List<String> allowedHosts)
            throws SecretProviderException {
        ensureAvailable();
        storeCounter.increment();
        Timer.Sample sample = Timer.start(meterRegistry);

        try {
            // Check if this is an update (rotation) or new secret
            var existingOpt = persistence.findSecret(reference.tenantId(), reference.keyName());
            Instant now = Instant.now();
            if (existingOpt.isEmpty()) {
                requireExplicitGrant(reference, agentsOnCreate);
            }

            // A null grant, host list or description is passed through as null — "not
            // supplied" — rather than defaulted here. The store keeps what the row
            // already has on an update and writes the defaults only on an insert.
            // Defaulting here reset a narrowed grant to ["*"] and wiped the description
            // on every value rotation that did not restate them, and the whole-row write
            // also reverted any grant edit that landed between the read above and the
            // write below.
            EncryptedSecret secret = seal(reference, plaintext, description, existingOpt.isPresent() ? allowedAgents : agentsOnCreate,
                    allowedHosts, existingOpt.map(EncryptedSecret::getId).orElse(null), existingOpt.map(EncryptedSecret::getCreatedAt).orElse(now),
                    existingOpt.isPresent() ? now : null);

            // A rotation is an update and never an insert. As an upsert, a row deleted
            // between the read above and this write was re-created with the insert
            // defaults, the wildcard grant included, from a call that supplied no grant
            // at all. Turning it into a create instead was not enough either: the
            // caller decided "this is a rotation" before the delete, so the create
            // checks its endpoint runs (an explicit host list, the agents already
            // deployed against the key) never ran, and a rotation sending only the
            // stored agent grant re-created the key sendable to any host. The delete
            // wins; storing the key again is a create, made as one.
            // A create that lost the race for the key is an update of the winner's row,
            // so what it replaces is known as well.
            EncryptedSecret replaced = null;
            if (existingOpt.isPresent() || !written(reference, false, () -> persistence.insertSecretIfAbsent(secret))) {
                // The insert lost the race: what was meant for a new row only must not
                // replace the winner's grant.
                secret.setAllowedAgents(allowedAgents);
                replaced = written(reference, true, () -> persistence.updateSecretIfPresent(secret))
                        .orElseThrow(() -> new SecretProviderException(describe(reference)
                                + " was deleted while it was being rotated; nothing was written. Store it again to create it anew."));
            }
            LOGGER.infof("Secret stored: %s (description: %s)", describe(reference), description != null ? sanitize(description) : "none");
            SecretMetadata stored = metadataOf(secret);
            if (replaced == null) {
                return new GrantWrite(null, stored);
            }
            SecretMetadata before = metadataOf(replaced);
            return new GrantWrite(before, new SecretMetadata(stored.tenantId(), stored.keyName(), before.createdAt(), stored.lastAccessedAt(),
                    stored.lastRotatedAt(), stored.checksum(), description != null ? description : before.description(),
                    allowedAgents != null ? allowedAgents : before.allowedAgents(), allowedHosts != null ? allowedHosts : before.allowedHosts()));
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while storing " + describe(reference), e);
        } catch (EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Encryption failure for " + describe(reference), e);
        } finally {
            sample.stop(storeTimer);
        }
    }

    /**
     * Runs one write of a secret. A failure of it is told apart from every failure
     * before it, after which certainly nothing is stored.
     */
    private <T> T written(SecretReference reference, boolean update, Supplier<T> write) throws WriteOutcomeUnknownException {
        try {
            return write.get();
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new WriteOutcomeUnknownException("Persistence failure while writing " + describe(reference), e, update);
        }
    }

    @Override
    public boolean storeIfAbsent(SecretReference reference, String plaintext, String description, List<String> allowedAgents)
            throws SecretProviderException {
        return storeIfAbsent(reference, plaintext, description, allowedAgents, null);
    }

    @Override
    public boolean storeIfAbsent(SecretReference reference, String plaintext, String description, List<String> allowedAgents,
                                 List<String> allowedHosts)
            throws SecretProviderException {
        ensureAvailable();
        storeCounter.increment();
        Timer.Sample sample = Timer.start(meterRegistry);

        try {
            // No findSecret first: the existence check IS the insert. A read here would
            // reopen the window this method exists to close.
            // Always an insert, so the grant is required outright — the pass-through
            // in store() exists to protect a row that already has one.
            requireExplicitGrant(reference, allowedAgents);
            EncryptedSecret secret = seal(reference, plaintext, description, allowedAgents, allowedHosts, null, Instant.now(), null);

            boolean created = persistence.insertSecretIfAbsent(secret);
            if (created) {
                LOGGER.infof("Secret created: %s (description: %s)", describe(reference), description != null ? sanitize(description) : "none");
            } else {
                LOGGER.debugf("Secret already exists, left untouched: %s", describe(reference));
            }
            return created;
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while storing " + describe(reference), e);
        } catch (EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Encryption failure for " + describe(reference), e);
        } finally {
            sample.stop(storeTimer);
        }
    }

    /**
     * A new row needs a grant the caller chose. The persistence layer still carries
     * a {@code ["*"]} default for rows written before grants existed, but no code
     * path is allowed to reach it: the wildcard is an access-control decision, and
     * every caller — the REST store, the setup wizard, auto-vaulting — writes it
     * out ({@code List.of("*")}) where the reason can be read next to it.
     */
    private static void requireExplicitGrant(SecretReference reference, List<String> allowedAgents) {
        if (allowedAgents == null) {
            throw new IllegalArgumentException("Creating " + describe(reference) + " needs an allowedAgents list: the agent ids that may use "
                    + "it, or [\"*\"] to say explicitly that every agent may. No default is applied.");
        }
    }

    /**
     * Seals {@code plaintext} under the tenant's active DEK into the row both write
     * paths persist.
     */
    private EncryptedSecret seal(SecretReference reference, String plaintext, String description, List<String> allowedAgents,
                                 List<String> allowedHosts, String existingId, Instant createdAt, Instant lastRotatedAt)
            throws SecretProviderException, EnvelopeCrypto.CryptoException {
        ActiveDek dek = activeDek(reference.tenantId());

        // Encrypt the plaintext with the tenant's DEK, binding the row identity
        // (tenant|key|dekId) as GCM AAD so the ciphertext cannot be swapped onto a
        // different key by someone with DB write access.
        EnvelopeCrypto.EncryptionResult result = EnvelopeCrypto.encrypt(plaintext, dek.key(),
                secretAad(reference.tenantId(), reference.keyName(), dek.dekId()));
        // Keyed, tenant-bound checksum — never a plain SHA-256 an attacker with DB
        // read access could brute-force offline or use to link equal values across
        // rows/tenants. Legacy bare-SHA-256 rows keep verifying via matchesChecksum
        // and migrate to this form the next time they are written.
        String checksum = VaultChecksum.compute(checksumKey(), reference.tenantId(), plaintext);

        EncryptedSecret sealed = new EncryptedSecret(existingId != null ? existingId : UUID.randomUUID().toString(), reference.tenantId(),
                reference.keyName(), result.ciphertext(), result.iv(), dek.dekId(), checksum, description, allowedAgents, allowedHosts,
                createdAt, null, lastRotatedAt);
        // The tag of each list as it will be stored: of the insert default when none
        // is supplied. The store writes a tag only where it writes its list, so on a
        // rotation that keeps the stored grant these two go nowhere.
        sealed.setAllowedAgentsTag(grantGuard.agentsTag(reference.tenantId(), reference.keyName(), allowedAgents));
        sealed.setAllowedHostsTag(grantGuard.hostsTag(reference.tenantId(), reference.keyName(), allowedHosts));
        return sealed;
    }

    @Override
    public GrantWrite updateAllowedHosts(SecretReference reference, List<String> allowedHosts)
            throws SecretNotFoundException, SecretProviderException {
        return updateAllowedHosts(reference, allowedHosts, null);
    }

    @Override
    public GrantWrite updateAllowedHosts(SecretReference reference, List<String> allowedHosts, List<String> expectedAllowedHosts)
            throws SecretNotFoundException, SecretProviderException {
        ensureAvailable();
        try {
            List<String> hosts = allowedHosts == null ? List.of() : List.copyOf(allowedHosts);
            // No DEK, no read of the value: the signature cannot touch it, as with
            // updateGrant.
            String hostsTag = grantGuard.hostsTag(reference.tenantId(), reference.keyName(), hosts);
            Optional<EncryptedSecret> replaced;
            if (expectedAllowedHosts != null) {
                // The precondition is part of the write: a host somebody removed since
                // the caller read the list must not be put back by this one.
                replaced = written(reference, true, () -> persistence.updateSecretAllowedHostsIfUnchanged(reference.tenantId(), reference.keyName(),
                        expectedAllowedHosts, hosts, hostsTag));
                if (replaced.isEmpty()) {
                    var now = persistence.findSecret(reference.tenantId(), reference.keyName());
                    if (now.isEmpty()) {
                        throw new SecretNotFoundException("Secret not found: " + describe(reference));
                    }
                    throw new HostsConflictException("The allowed hosts of " + describe(reference)
                            + " were changed by somebody else since they were read; nothing was written. Review the current list and apply "
                            + "the edit again.", now.get().getAllowedHosts());
                }
            } else {
                replaced = written(reference, true,
                        () -> persistence.updateSecretAllowedHosts(reference.tenantId(), reference.keyName(), hosts, hostsTag));
            }
            SecretMetadata before = metadataOf(
                    replaced.orElseThrow(() -> new SecretNotFoundException("Secret not found: " + describe(reference))));
            // Hosts are not secrets; both lists are logged so a change in where a key
            // may be sent can be reconstructed afterwards.
            LOGGER.infof("Secret allowed hosts updated: %s (%s -> %s)", describe(reference), sanitize(String.valueOf(before.allowedHosts())),
                    sanitize(String.valueOf(hosts)));
            return new GrantWrite(before, new SecretMetadata(before.tenantId(), before.keyName(), before.createdAt(), before.lastAccessedAt(),
                    before.lastRotatedAt(), before.checksum(), before.description(), before.allowedAgents(), hosts));
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while updating the allowed hosts of " + describe(reference), e);
        }
    }

    @Override
    public GrantWrite updateGrant(SecretReference reference, List<String> allowedAgents, String description)
            throws SecretNotFoundException, SecretProviderException {
        return updateGrant(reference, allowedAgents, description, null);
    }

    @Override
    public GrantWrite updateGrant(SecretReference reference, List<String> allowedAgents, String description,
                                  List<String> expectedAllowedAgents)
            throws SecretNotFoundException, SecretProviderException {
        ensureAvailable();

        try {
            var existingOpt = persistence.findSecret(reference.tenantId(), reference.keyName());
            if (existingOpt.isEmpty()) {
                throw new SecretNotFoundException("Secret not found: " + describe(reference));
            }
            EncryptedSecret existing = existingOpt.get();

            List<String> grant = SecretMetadata.canonicalGrant(allowedAgents);
            // Null means "keep", so the existing value is passed back down: the
            // persistence call sets both fields unconditionally and knows nothing
            // about request semantics.
            String effectiveDescription = description != null ? description : existing.getDescription();
            // Stored in the same statement as the list it is the tag of.
            String grantTag = grantGuard.agentsTag(reference.tenantId(), reference.keyName(), grant);

            // No activeDek() call anywhere on this path. The DEK is only needed to seal
            // or open a value, and this method does neither — which is also why a grant
            // edit does not care whether the tenant's newest DEK generation is the one
            // its row names.
            Optional<EncryptedSecret> replaced;
            if (expectedAllowedAgents != null) {
                List<String> expected = SecretMetadata.canonicalGrant(expectedAllowedAgents);
                // Checked here for the common case, and again by the write itself: the
                // read above and the write below are two statements, and only the guarded
                // write can see an edit that lands in between.
                if (!SecretMetadata.sameGrant(existing.getAllowedAgents(), expected)) {
                    throw grantConflict(reference, existing.getAllowedAgents());
                }
                replaced = written(reference, true,
                        () -> persistence.updateSecretGrantIfUnchanged(reference.tenantId(), reference.keyName(), expected,
                                grant, description, grantTag));
                if (replaced.isEmpty()) {
                    var now = persistence.findSecret(reference.tenantId(), reference.keyName());
                    if (now.isEmpty()) {
                        throw new SecretNotFoundException("Secret not found: " + describe(reference));
                    }
                    throw grantConflict(reference, now.get().getAllowedAgents());
                }
            } else {
                replaced = written(reference, true, () -> persistence.updateSecretGrant(reference.tenantId(), reference.keyName(), grant,
                        effectiveDescription, grantTag));
            }
            // The row was there a moment ago and is not now: a concurrent delete.
            // Reported as not-found rather than as a server error, because that is what
            // the caller should now believe about the secret.
            SecretMetadata before = metadataOf(
                    replaced.orElseThrow(() -> new SecretNotFoundException("Secret not found: " + describe(reference))));

            // Logged at INFO with both lists: the grant is a security control, and
            // "who may use this key" changing is the kind of thing an operator needs to
            // be able to reconstruct afterwards. Agent IDs are not secrets.
            // Counted only once written: a 404 or a persistence failure is not a grant
            // update, and counting it as one would hide a spike of failed attempts.
            grantUpdateCounter.increment();
            LOGGER.infof("Secret grant updated: %s (allowedAgents %s -> %s)", describe(reference),
                    sanitize(String.valueOf(before.allowedAgents())), sanitize(String.valueOf(grant)));

            // Built from the row this write replaced plus the two fields it wrote, rather
            // than re-read. createdAt, lastRotatedAt, lastAccessedAt and the checksum
            // are carried through unchanged — visible proof, in the response the
            // operator sees, that a grant edit did not touch the value.
            return new GrantWrite(before, new SecretMetadata(before.tenantId(), before.keyName(), before.createdAt(), before.lastAccessedAt(),
                    before.lastRotatedAt(), before.checksum(),
                    description != null || expectedAllowedAgents == null ? effectiveDescription : before.description(), grant,
                    before.allowedHosts()));
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while updating the grant of " + describe(reference), e);
        }
    }

    private GrantConflictException grantConflict(SecretReference reference, List<String> current) {
        return new GrantConflictException("The grant of " + describe(reference)
                + " was changed by somebody else since it was read; nothing was written. Review the current grant and apply the edit again.",
                SecretMetadata.canonicalGrant(current));
    }

    @Override
    public void delete(SecretReference reference) throws SecretNotFoundException, SecretProviderException {
        ensureAvailable();
        deleteCounter.increment();

        try {
            boolean deleted = persistence.deleteSecret(reference.tenantId(), reference.keyName());
            if (!deleted) {
                throw new SecretNotFoundException("Secret not found: " + describe(reference));
            }
            LOGGER.infof("Secret deleted: %s", describe(reference));
            forgetDeleted(reference);
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while deleting " + describe(reference), e);
        }
    }

    /**
     * Ends the log scrub of a deleted secret's value, here and on the other nodes.
     */
    private void forgetDeleted(SecretReference reference) {
        ResolvedCredentials.forget(resolvedCredentials, ResolvedCredentials.ownerOf(reference));
        if (clusterEvents != null) {
            clusterEvents.publish(ClusterEvent.SECRET_CHANGED,
                    Map.of("tenantId", reference.tenantId(), "keyName", reference.keyName(), SecretResolver.DELETED, true));
        }
    }

    @Override
    public SecretMetadata getMetadata(SecretReference reference) throws SecretNotFoundException, SecretProviderException {
        ensureAvailable();
        try {
            var secretOpt = persistence.findSecret(reference.tenantId(), reference.keyName());
            if (secretOpt.isEmpty()) {
                throw new SecretNotFoundException("Secret not found: " + describe(reference));
            }
            // Callers decide by this grant (the deploy-time check, the host check after
            // a cached resolution), so it is checked like a resolution's.
            grantGuard.requireVerified(secretOpt.get());
            return metadataOf(secretOpt.get());
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while reading metadata for " + describe(reference),
                    e);
        }
    }

    @Override
    public SecretMetadata getStoredMetadata(SecretReference reference) throws SecretNotFoundException, SecretProviderException {
        ensureAvailable();
        try {
            return metadataOf(persistence.findSecret(reference.tenantId(), reference.keyName())
                    .orElseThrow(() -> new SecretNotFoundException("Secret not found: " + describe(reference))));
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while reading metadata for " + describe(reference), e);
        }
    }

    @Override
    public Set<String> unverifiedGrantKeys(String tenantId) throws SecretProviderException {
        ensureAvailable();
        try {
            Set<String> keys = new LinkedHashSet<>();
            for (EncryptedSecret secret : persistence.listSecretsByTenant(tenantId)) {
                if (grantGuard.wouldRefuse(secret)) {
                    keys.add(secret.getKeyName());
                }
            }
            return keys;
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Could not check the grants of tenant " + sanitize(tenantId), e);
        }
    }

    @Override
    public boolean isGrantUnverified(SecretReference reference) {
        if (!available) {
            return false;
        }
        try {
            return persistence.findSecret(reference.tenantId(), reference.keyName()).map(grantGuard::wouldRefuse).orElse(false);
        } catch (RuntimeException e) {
            return true;
        }
    }

    @Override
    public StoredGrantConfirmations acceptStoredGrants(String tenantId, String keyName) throws SecretProviderException {
        ensureAvailable();
        try {
            return confirmations(grantGuard.acceptStored(tenantId, keyName));
        } catch (PersistenceException | EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Could not confirm the stored grants", e);
        }
    }

    private StoredGrantConfirmations confirmations(VaultGrantGuard.Confirmed result) {
        if (result.interruptedBy() != null) {
            errorCounter.increment();
            LOGGER.errorf(result.interruptedBy(), "[VAULT] Confirming the stored grants stopped after %d secret(s)", result.confirmed().size());
        }
        return new StoredGrantConfirmations(grantsOf(result.confirmed()), grantsOf(result.unresolved()), result.interruptedBy() != null);
    }

    /**
     * The rows as the guard holds them, nothing read again: for a confirmed row
     * these are the lists its tags were written for.
     */
    private static List<SecretMetadata> grantsOf(List<EncryptedSecret> rows) {
        return rows.stream().map(VaultSecretProvider::metadataOf).toList();
    }

    @Override
    public GrantConfirmation acceptStoredGrant(SecretReference reference, ShownGrant shown)
            throws SecretNotFoundException, SecretProviderException {
        ensureAvailable();
        try {
            VaultGrantGuard.AcceptedOne result = grantGuard.acceptOne(reference.tenantId(), reference.keyName(), shown != null,
                    shown == null ? null : shown.allowedAgents(), shown == null ? null : shown.allowedHosts());
            return switch (result.outcome()) {
                case ACCEPTED -> new GrantConfirmation(GrantAcceptance.ACCEPTED, metadataOf(result.confirmed()));
                case NOTHING_TO_CONFIRM -> new GrantConfirmation(GrantAcceptance.NOTHING_TO_CONFIRM, null);
                case CHANGED -> new GrantConfirmation(GrantAcceptance.CHANGED, null);
                case MALFORMED -> new GrantConfirmation(GrantAcceptance.MALFORMED, null);
                case NOT_FOUND -> throw new SecretNotFoundException("Secret not found: " + describe(reference));
            };
        } catch (PersistenceException | EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Could not confirm the stored grant of " + describe(reference), e);
        }
    }

    /**
     * What {@link #migrateBindings} found and did.
     *
     * @param grantsTagged
     *            secrets whose grant lists were given their tags by this pass
     * @param grantsRefused
     *            secrets that are not handed out because a grant list has no valid
     *            tag and the upgrade window is closed
     * @param grantWindowEnds
     *            when the upgrade period ends and the last pass over the grant
     *            lists is due; null once refusals have started, or when no window
     *            is used
     * @param unboundResealed
     *            values re-sealed bound to their row by this pass
     * @param unboundLeft
     *            rows this pass cannot call bound: still sealed without binding
     *            (not re-sealed, or the operator's setting refuses to open them),
     *            or not inspected because the store or a value failed
     * @param unboundRetiresAt
     *            when the last pass over sealed values is due, after which unbound
     *            values are no longer opened; null when the operator's setting
     *            decides, values are still left, or that pass has run
     * @param nextPassDue
     *            when this pass should run again because a last pass is owed (in
     *            the past when it was due and could not finish, or when that could
     *            not be told); null when none is
     * @param grantLists
     *            whether a last pass over the grant lists is still owed after this
     *            one
     */
    public record BindingMigration(int grantsTagged, List<SecretReference> grantsRefused, Instant grantWindowEnds, int unboundResealed,
            int unboundLeft, Instant unboundRetiresAt, Instant nextPassDue, LastPass grantLists) {

        /** A pass whose answer about the grant lists follows from its window. */
        public BindingMigration(int grantsTagged, List<SecretReference> grantsRefused, Instant grantWindowEnds, int unboundResealed,
                int unboundLeft, Instant unboundRetiresAt, Instant nextPassDue) {
            this(grantsTagged, grantsRefused, grantWindowEnds, unboundResealed, unboundLeft, unboundRetiresAt, nextPassDue,
                    grantWindowEnds != null ? LastPass.OWED : LastPass.NOT_OWED);
        }

        /** A pass after which no last pass is owed. */
        public BindingMigration(int grantsTagged, List<SecretReference> grantsRefused, Instant grantWindowEnds, int unboundResealed,
                int unboundLeft, Instant unboundRetiresAt) {
            this(grantsTagged, grantsRefused, grantWindowEnds, unboundResealed, unboundLeft, unboundRetiresAt, null);
        }
    }

    /**
     * One pass over everything the vault seals, bringing rows from before the two
     * bindings onto them: grant lists get their tags, and values sealed without row
     * binding are re-sealed with it — named secrets and, through
     * {@link SealedDataRotationParticipant#rebindAll}, sealed runtime data. Run by
     * {@link VaultBindingMigration}, off the startup thread: once per start, and
     * once more when the settle period ends. That last pass is what starts the
     * refusals (see {@link VaultGrantGuard} and {@link VaultUnboundRetirement}); a
     * pass that could not finish records nothing and is repeated.
     * <p>
     * Idempotent and safe on several nodes at once: every write is guarded on what
     * was read. Nothing here can make a value unreadable — a row that cannot be
     * moved keeps opening the way it did.
     */
    public BindingMigration migrateBindings() throws SecretProviderException {
        ensureAvailable();
        try {
            Instant started = clock.get();
            VaultGrantGuard.Sweep grants = grantGuard.sweep();
            int resealed = 0;
            int left = 0;
            for (String tenantId : listTenants()) {
                for (EncryptedSecret secret : persistence.listSecretsByTenant(tenantId)) {
                    switch (rebindSecret(secret)) {
                        case RESEALED -> resealed++;
                        case LEFT -> left++;
                        default -> {
                        }
                    }
                }
                int[] participantCounts = rebindParticipants(tenantId);
                resealed += participantCounts[0];
                left += participantCounts[1];
            }
            Instant retiresAt = left == 0
                    ? unboundRetirement.recordClean(started).filter(clean -> !clean.retired()).map(VaultUnboundRetirement.Clean::lastPassDue)
                            .orElse(null)
                    : null;
            Instant unboundDue;
            try {
                unboundDue = unboundRetirement.lastPassDue().orElse(null);
            } catch (RuntimeException e) {
                unboundDue = started; // Cannot tell: asked again, like a pass that was due.
            }
            Instant grantsDue = switch (grants.lastPass()) {
                case OWED -> grants.windowEnds();
                case UNKNOWN -> grants.windowEnds() != null ? grants.windowEnds() : started;
                case NOT_OWED -> null;
            };
            Instant nextPassDue = grantsDue == null || unboundDue != null && unboundDue.isBefore(grantsDue) ? unboundDue : grantsDue;
            return new BindingMigration(grants.tagged(), grants.refused().stream().map(VaultGrantGuard.Unverified::reference).toList(),
                    grants.windowEnds(), resealed, left, retiresAt, nextPassDue, grants.lastPass());
        } catch (PersistenceException | EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("The vault's binding migration did not finish; it runs again at the next start", e);
        }
    }

    /**
     * Who to tell that a last pass is owed: called from a read that accepted a row
     * only because that pass has not finished, so it must return at once.
     */
    public void onLastPassOwed(Runnable request) {
        grantGuard.onLastPassOwed(request);
        unboundRetirement.onLastPassOwed(request);
    }

    /**
     * Asks for the last pass on behalf of this node, so that the nodes of a cluster
     * do not all walk every row at the same moment. Every write of the pass is
     * guarded on what was read, so two nodes that both believe they hold the claim
     * do no harm.
     *
     * @return false when another node claimed it within the last ten minutes
     */
    public boolean claimLastPass() {
        try {
            Instant now = Instant.ofEpochMilli(clock.get().toEpochMilli());
            VaultStateMarker.Read held = lastPassClaim.read();
            boolean fresh = held.present() && now.isBefore(held.since().plus(LAST_PASS_CLAIM)) && !now.isBefore(held.since());
            if (fresh && !held.since().equals(ownClaim)) {
                return false;
            }
            if (held.absent()) {
                VaultStateMarker.Read written = lastPassClaim.writeIfAbsent(now);
                if (written.present() && !written.since().equals(now)) {
                    return false; // Another node wrote first.
                }
            } else {
                lastPassClaim.overwrite(now);
            }
            ownClaim = now;
            return true;
        } catch (RuntimeException e) {
            return true; // Cannot tell: run it, the pass is safe to repeat.
        }
    }

    /** The answer to "is a last pass still owed?", for whoever runs it. */
    public enum LastPass {
        /** The period is running, or it ended and the pass has not finished. */
        OWED,
        /** The records, or the clock, say that none is. */
        NOT_OWED,
        /** A record could not be read. Never taken for {@link #NOT_OWED}. */
        UNKNOWN
    }

    /**
     * Whether a last pass is still owed, for grant lists or for sealed values.
     * Reads the records only: what a node asks after it stood back for another one,
     * before it walks every row itself. Never throws.
     */
    public LastPass lastPass() {
        LastPass grants = grantGuard.lastPass();
        if (grants == LastPass.OWED) {
            return LastPass.OWED;
        }
        try {
            if (unboundRetirement.lastPassDue().isPresent()) {
                return LastPass.OWED;
            }
        } catch (RuntimeException e) {
            return LastPass.UNKNOWN;
        }
        return grants;
    }

    /** As {@link #lastPass()}, for the grant lists alone. Never throws. */
    public LastPass grantListsLastPass() {
        return grantGuard.lastPass();
    }

    /** The time the two migrations go by. */
    public Instant bindingClock() {
        return clock.get();
    }

    /**
     * Whether the operator's setting or the vault's own record now refuses unbound
     * values.
     */
    public boolean unboundDataRetired() {
        return unboundRetirement.explicitSetting().map(accepts -> !accepts).orElseGet(unboundRetirement::retiredByRecord);
    }

    private enum Rebind {
        /**
         * Bound already, or proven unreadable in both forms: not this pass's business.
         */
        NOTHING,
        /** Was unbound and is bound now. */
        RESEALED,
        /** Still unbound, or could not be looked at: the pass is not clean. */
        LEFT
    }

    /**
     * Re-seals one named secret bound to its row if it is still sealed without
     * binding. Never throws for a row it cannot open: such a row was unreadable
     * before this pass and says nothing about unbound data.
     */
    private Rebind rebindSecret(EncryptedSecret secret) {
        try {
            byte[] dek = dekFor(secret.getTenantId(), secret.getDekId());
            byte[] aad = secretAad(secret.getTenantId(), secret.getKeyName(), secret.getDekId());
            try {
                EnvelopeCrypto.decrypt(secret.getEncryptedValue(), secret.getIv(), dek, aad);
                return Rebind.NOTHING;
            } catch (EnvelopeCrypto.CryptoException boundFailed) {
                String plaintext;
                try {
                    plaintext = EnvelopeCrypto.decrypt(secret.getEncryptedValue(), secret.getIv(), dek);
                } catch (EnvelopeCrypto.CryptoException neither) {
                    return Rebind.NOTHING;
                }
                if (!unboundRetirement.accepts()) {
                    return Rebind.LEFT;
                }
                // retireLegacySealing answers with the upgraded checksum only; whether
                // the row is bound now is what the re-read says.
                retireLegacySealing(secret, dek, plaintext);
                return persistence.findSecret(secret.getTenantId(), secret.getKeyName()).map(now -> {
                    try {
                        EnvelopeCrypto.decrypt(now.getEncryptedValue(), now.getIv(), dekFor(now.getTenantId(), now.getDekId()),
                                secretAad(now.getTenantId(), now.getKeyName(), now.getDekId()));
                        return Rebind.RESEALED;
                    } catch (EnvelopeCrypto.CryptoException | SecretProviderException stillUnbound) {
                        return Rebind.LEFT;
                    }
                }).orElse(Rebind.NOTHING);
            }
        } catch (SecretProviderException e) {
            // The data key could not be had. If the store failed, the row was not looked
            // at, and a row that was not looked at is not a clean row: counting it as
            // one would let this pass announce that nothing unbound is left. A key that
            // is there and does not open is the other case: unreadable before this pass.
            return causedByStore(e) ? Rebind.LEFT : Rebind.NOTHING;
        } catch (RuntimeException e) {
            return Rebind.LEFT;
        }
    }

    private static boolean causedByStore(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof PersistenceException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Asks every participant to bind what it still holds unbound for the tenant.
     *
     * @return {@code [re-sealed, left unbound]}
     */
    private int[] rebindParticipants(String tenantId) {
        int[] counts = new int[2];
        if (rotationParticipants == null || rotationParticipants.isUnsatisfied()) {
            return counts;
        }
        SealedDataRotationParticipant.Resealer rebinder = (sealed, context) -> {
            if (sealed == null || sealed.ciphertext() == null || context == null) {
                return sealed;
            }
            try {
                byte[] dek = dekFor(tenantId, sealed.dekId());
                try {
                    EnvelopeCrypto.decrypt(sealed.ciphertext(), sealed.iv(), dek, sealedDataAad(tenantId, sealed.dekId(), context));
                    return sealed;
                } catch (EnvelopeCrypto.CryptoException boundFailed) {
                    String plaintext = EnvelopeCrypto.decrypt(sealed.ciphertext(), sealed.iv(), dek);
                    if (!unboundRetirement.accepts()) {
                        throw new IllegalStateException("A value sealed without binding is not opened under the current setting");
                    }
                    counts[0]++;
                    // The same generation: this pass binds, it does not rotate.
                    return sealUnder(tenantId, sealed.dekId(), dek, plaintext, context);
                }
            } catch (SecretProviderException | EnvelopeCrypto.CryptoException e) {
                // Never quotes the ciphertext: this runs over refresh tokens.
                throw new IllegalStateException("A sealed value of tenant " + sanitize(tenantId) + " could not be opened to bind it", e);
            }
        };
        for (SealedDataRotationParticipant participant : rotationParticipants) {
            int before = counts[0];
            try {
                counts[1] += participant.rebindAll(tenantId, rebinder);
            } catch (RuntimeException e) {
                counts[0] = before;
                counts[1]++;
                LOGGER.warnf("[VAULT] %s of tenant '%s' could not be checked for values sealed without binding: %s",
                        participant.sealedDataDescription(), sanitize(tenantId), sanitize(e.getMessage()));
            }
        }
        return counts;
    }

    private static SecretMetadata metadataOf(EncryptedSecret s) {
        return new SecretMetadata(s.getTenantId(), s.getKeyName(), s.getCreatedAt(), s.getLastAccessedAt(), s.getLastRotatedAt(), s.getChecksum(),
                s.getDescription(), s.getAllowedAgents(), s.getAllowedHosts());
    }

    @Override
    public List<SecretMetadata> listKeys(String tenantId) throws SecretProviderException {
        ensureAvailable();
        try {
            return persistence.listSecretsByTenant(tenantId).stream().map(s -> new SecretMetadata(s.getTenantId(), s.getKeyName(), s.getCreatedAt(),
                    s.getLastAccessedAt(), s.getLastRotatedAt(), s.getChecksum(), s.getDescription(), s.getAllowedAgents(), s.getAllowedHosts()))
                    .toList();
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while listing secrets for tenant " + sanitize(tenantId), e);
        }
    }

    /**
     * The default tenant plus every tenant holding a DEK. A secret is sealed under
     * its tenant's DEK, so a tenant with any secret has one — the DEK listing is
     * the tenant registry this store already keeps.
     */
    @Override
    public List<String> listTenants() throws SecretProviderException {
        ensureAvailable();
        try {
            Set<String> tenants = new LinkedHashSet<>();
            tenants.add(SecretReference.DEFAULT_TENANT);
            for (EncryptedDek dek : persistence.listAllDeks()) {
                if (dek.getTenantId() != null && !dek.getTenantId().isBlank()) {
                    tenants.add(dek.getTenantId());
                }
            }
            return List.copyOf(tenants);
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Persistence failure while listing the vault's tenants", e);
        }
    }

    @Override
    public boolean matchesChecksum(String tenantId, String storedChecksum, String plaintext) {
        // Holds the keyed-checksum key, so it can verify both the current keyed form
        // and legacy bare SHA-256 rows written before the upgrade.
        // The key is fetched only for a keyed checksum: a legacy row verifies without
        // it,
        // so it needs no metadata read.
        boolean keyed = storedChecksum != null && storedChecksum.startsWith(VaultChecksum.KEYED_PREFIX);
        return VaultChecksum.matches(keyed ? checksumKey() : null, tenantId, storedChecksum, plaintext);
    }

    @Override
    public boolean isAvailable() {
        return available;
    }

    /**
     * A 32-byte key for another feature, derived with HKDF-Expand (RFC 5869,
     * HMAC-SHA256, one block) from the deployment's keyed-checksum key under the
     * fixed {@code label}. Never stored: it is recomputed from the KEK-wrapped
     * checksum key, which survives KEK rotation, so the subkey does too — and a
     * database dump without the master key does not reveal it.
     * <p>
     * It does <b>not</b> survive a replaced checksum key. When the checksum key
     * cannot be opened and is discarded — {@link #adoptCurrentMasterKey} after a
     * lost master key ({@code checksumKeyReset}), or an empty vault at startup — a
     * new random one is created and every subkey changes with it. For the erasure
     * tombstone key ({@code ErasureGuard}) that means its stored check value no
     * longer matches: guarded writes and erasures fail closed until the operator
     * resolves it as {@code docs/gdpr-compliance.md} describes.
     *
     * @throws IllegalStateException
     *             when the vault is not available
     * @throws PersistenceException
     *             when the checksum key cannot be read or stored
     * @throws EnvelopeCrypto.CryptoException
     *             when the stored checksum key cannot be unwrapped
     */
    public byte[] deploymentSubkey(String label) {
        if (!available) {
            throw new IllegalStateException("The secrets vault is not available");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(checksumKey(), "HmacSHA256"));
            mac.update(label.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 1);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    // ─── Key Rotation ───

    /**
     * {@inheritDoc}
     * <p>
     * Three phases, and only the middle one is irreversible:
     * <ol>
     * <li><b>Verify</b> — every existing generation is opened with the current KEK,
     * so a wrong master key is discovered before anything is written.</li>
     * <li><b>Commit</b> — the next generation is <em>inserted</em>. One statement,
     * guarded by a unique key on (tenant, generation), so two racing rotations
     * produce one winner and one clean refusal. From here on new values seal with
     * the new key while every existing row still names a generation that exists and
     * decrypts.</li>
     * <li><b>Sweep</b> — rows are moved onto the new generation one at a time, each
     * write guarded on the state the row was read in. A row the sweep cannot move
     * is reported, not lost: it keeps working, and re-running the rotation picks it
     * up.</li>
     * </ol>
     * Old generations are never deleted here. Deleting one is what would make a
     * partially swept tenant unreadable, which is the failure this design exists to
     * remove.
     */
    @Override
    public int rotateDek(String tenantId) throws SecretProviderException {
        ensureAvailable();
        rotateCounter.increment();

        int nextGeneration;
        byte[] newDek;
        try {
            // 1. Verify. Every generation, not just the newest: the sweep below has to
            // open older ones, and finding out mid-sweep that the KEK cannot is a
            // discovery that belongs before the commit point.
            List<EncryptedDek> generations = persistence.listDeks(tenantId);
            if (generations.isEmpty()) {
                throw new SecretProviderException("No DEK found for tenant '" + sanitize(tenantId) + "' — nothing to rotate");
            }
            int highest = 0;
            for (EncryptedDek generation : generations) {
                unwrap(generation);
                highest = Math.max(highest, generation.getGeneration());
            }

            // 2. Commit. The single atomic step in the whole operation.
            ensureKekCurrent(tenantId);
            nextGeneration = highest + 1;
            newDek = EnvelopeCrypto.generateDek();
            EnvelopeCrypto.EncryptionResult enc = EnvelopeCrypto.encryptDek(newDek, kek);
            EncryptedDek entity = new EncryptedDek(UUID.randomUUID().toString(), tenantId, nextGeneration, enc.ciphertext(), enc.iv(),
                    Instant.now());
            if (!persistence.insertDek(entity)) {
                throw new SecretProviderException("Generation " + nextGeneration + " already exists for tenant '" + sanitize(tenantId)
                        + "'. Another rotation installed it first; nothing was changed by this one.");
            }
            // Before the sweep moves a single row onto it.
            takeBackIfKekRetired(entity);
        } catch (PersistenceException | EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("DEK rotation failed for tenant '" + sanitize(tenantId) + "'", e);
        }

        // 3. Sweep. Past the commit point, so a failure here is incomplete rather
        // than destructive and is reported as such.
        String activeDekId = EncryptedDek.dekId(tenantId, nextGeneration);
        Instant now = Instant.now();
        int migrated = 0;
        int outstanding = 0;

        List<EncryptedSecret> secrets;
        try {
            secrets = persistence.listSecretsByTenant(tenantId);
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("DEK rotation for tenant '" + sanitize(tenantId) + "': generation " + nextGeneration
                    + " is now the active key, but the secrets could not be listed to migrate them. Nothing is lost and the operation is safe to"
                    + " re-run.", e);
        }
        for (EncryptedSecret secret : secrets) {
            // Per row, so one secret nobody can open does not strand the rest of the
            // tenant on an older generation for every future rotation as well.
            try {
                if (migrateSecret(tenantId, secret, activeDekId, newDek, now)) {
                    migrated++;
                } else {
                    outstanding++;
                }
            } catch (SecretProviderException | PersistenceException | EnvelopeCrypto.CryptoException e) {
                outstanding++;
                LOGGER.errorf(e, "DEK rotation for tenant '%s': secret '%s' could not be moved to generation %d", sanitize(tenantId),
                        sanitize(secret.getKeyName()), nextGeneration);
            }
        }

        outstanding += resealParticipants(tenantId, activeDekId, newDek);

        if (outstanding > 0) {
            errorCounter.increment();
            throw new SecretProviderException("DEK rotation for tenant '" + sanitize(tenantId) + "': generation " + nextGeneration
                    + " is now the active key and every new value is sealed with it, but at least " + outstanding
                    + " sealed row(s) still name an older generation. A row left behind by a concurrent write still decrypts with the"
                    + " generation it names, which has not been deleted; the operation is safe to re-run, and a re-run moves it. A row that could not be"
                    + " opened at all (logged at ERROR for a secret, at WARN with its connection name for an OAuth grant, and counted in"
                    + " eddi_vault_reseal_failures_total) was already unreadable before this rotation and stays outstanding on every"
                    + " re-run: store such a secret again with its value, and have the user of such a grant reconnect the account"
                    + " (DELETE /connections/{name}/grant, then link it again).");
        }

        LOGGER.infof("DEK rotated for tenant '%s': generation %d is active, %d secret(s) migrated", sanitize(tenantId), nextGeneration, migrated);
        return migrated;
    }

    /**
     * Moves one secret onto the active generation, tolerating a concurrent writer.
     * <p>
     * The write is guarded on the dekId the row was read with, so a {@code store}
     * that landed in between is never overwritten with a re-seal of the value it
     * replaced. On a lost guard the row is re-read once: if it now names the active
     * generation somebody else already did the work, and otherwise one retry is
     * enough — a row losing twice is a row being written continuously, and leaving
     * it costs nothing because the generation it names still opens it.
     *
     * @return whether the row is on the active generation when this returns
     */
    private boolean migrateSecret(String tenantId, EncryptedSecret secret, String activeDekId, byte[] activeDek, Instant now)
            throws SecretProviderException {
        EncryptedSecret current = secret;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (current == null) {
                // Deleted mid-sweep. There is nothing left to migrate, which is not a
                // failure.
                return true;
            }
            String rowDekId = current.getDekId();
            if (activeDekId.equals(rowDekId)) {
                return true;
            }
            String plaintext = openSecret(current, dekFor(tenantId, rowDekId)).plaintext();
            EnvelopeCrypto.EncryptionResult enc = EnvelopeCrypto.encrypt(plaintext, activeDek,
                    secretAad(tenantId, current.getKeyName(), activeDekId));
            current.setEncryptedValue(enc.ciphertext());
            current.setIv(enc.iv());
            current.setDekId(activeDekId);
            current.setLastRotatedAt(now);
            // A legacy bare SHA-256 checksum is an offline guessing oracle for anyone
            // who can read the row or a backup. The plaintext is in hand and was just
            // authenticated by the decryption, so the rotation replaces it with the
            // keyed, tenant-bound form in the same guarded write — the next guess
            // against this row needs the KEK-wrapped checksum key.
            if (current.getChecksum() != null && !current.getChecksum().startsWith(VaultChecksum.KEYED_PREFIX)) {
                current.setChecksum(VaultChecksum.compute(checksumKey(), tenantId, plaintext));
            }
            if (persistence.updateSecretSealing(current, rowDekId)) {
                return true;
            }
            current = persistence.findSecret(tenantId, secret.getKeyName()).orElse(null);
        }
        return false;
    }

    /**
     * Asks every {@link SealedDataRotationParticipant} to move its rows onto the
     * new generation.
     * <p>
     * Runs AFTER the new generation is committed, which is what makes it safe to
     * fail: every older generation still exists, so a row this sweep does not reach
     * still names a key that opens it. The re-sealer decrypts with the generation
     * each value names rather than with one assumed key, so a participant holding a
     * mix of generations — the normal state after an interrupted rotation — is
     * migrated correctly.
     *
     * @return how many rows are known to still be on an older generation, counting
     *         a participant that failed outright as at least one
     */
    private int resealParticipants(String tenantId, String activeDekId, byte[] activeDek) {
        if (rotationParticipants == null || rotationParticipants.isUnsatisfied()) {
            return 0;
        }
        SealedDataRotationParticipant.Resealer resealer = (sealed, context) -> {
            if (sealed == null || sealed.ciphertext() == null) {
                return sealed;
            }
            try {
                // Opened bound-or-legacy, re-sealed bound: a rotation is what moves every
                // value written before context binding onto the bound form.
                String plaintext = openSealedData(tenantId, sealed, context);
                return sealUnder(tenantId, activeDekId, activeDek, plaintext, context);
            } catch (SecretProviderException | EnvelopeCrypto.CryptoException e) {
                // Never quotes the ciphertext or the participant's row: this runs over
                // refresh tokens.
                throw new IllegalStateException("Failed to re-seal a value during DEK rotation for tenant " + sanitize(tenantId), e);
            }
        };
        int outstanding = 0;
        for (SealedDataRotationParticipant participant : rotationParticipants) {
            try {
                int left = participant.resealAll(tenantId, activeDekId, resealer);
                outstanding += left;
                LOGGER.infof("DEK rotation for tenant '%s': %d row(s) of %s still on an older generation", sanitize(tenantId), left,
                        participant.sealedDataDescription());
            } catch (RuntimeException e) {
                // Participants signal a re-seal failure with an unchecked exception, and
                // one that gave up mid-sweep cannot say how much it left behind. Counted
                // as one so the caller reports "at least N" honestly rather than
                // reporting success.
                outstanding++;
                LOGGER.errorf(e, "DEK rotation for tenant '%s': %s could not be fully migrated", sanitize(tenantId),
                        participant.sealedDataDescription());
            }
        }
        return outstanding;
    }

    /**
     * Rotate the KEK (Master Key). Re-encrypts all tenant DEKs, and the
     * deployment's keyed-checksum key, with a new master key. The actual secret
     * ciphertexts are NOT modified — only the DEK wrappers change.
     * <p>
     * Every generation is re-wrapped, not just the newest. A tenant part-way
     * through a DEK sweep still has rows depending on an older generation, and
     * leaving one behind on the old KEK is exactly the orphaned-key failure DEK
     * generations exist to prevent.
     * <p>
     * Neither store can re-wrap every DEK atomically, so the rotation rolls back
     * what it can and is ordered so that whatever it cannot roll back, a re-run
     * with the same two keys completes:
     * <ol>
     * <li><b>New salt first.</b> A legacy-salt deployment migrates to a random salt
     * as part of the rotation, and that salt is persisted as <em>pending</em>
     * before anything is wrapped under it. Kept only in memory, a rotation that
     * stopped half-way would leave DEKs wrapped under a KEK derived from a salt
     * nobody had kept.</li>
     * <li><b>Verify</b> — every DEK, and the checksum key, must open with the old
     * KEK <em>or already with the new one</em>. The second is what an interrupted
     * run leaves behind; refusing it would make the documented retry fail every
     * time. Nothing has been written, so anything else is a clean refusal.</li>
     * <li><b>Announce</b> — the KEK check value is switched to the new KEK before
     * any DEK is re-wrapped, so no replica still on the old master key wraps a new
     * DEK under it from here on (see {@link #KEK_CHECK_META_KEY}).</li>
     * <li><b>Commit</b> — each DEK is re-wrapped, guarded on the wrapping it was
     * read with; a bounded catch-up sweep re-wraps any DEK another replica created
     * between the listing and the announcement; the checksum key is re-wrapped
     * last. Any failure here rolls every DEK this run re-wrapped back to the KEK it
     * came from, and the announcement with them, so the vault is still readable
     * under the master key it is configured with. Only if that rollback cannot
     * finish does the announcement stay, and then every DEK opens with one of the
     * two keys and a re-run completes the rotation.</li>
     * <li><b>Promote</b> the pending salt to the deployment's salt.</li>
     * </ol>
     * <p>
     * <b>Usage:</b>
     * <ol>
     * <li>Call this method with both the old and new master keys</li>
     * <li>Restart <em>every</em> replica with the new master key in the
     * environment. Until they are restarted, replicas other than this one cannot
     * open the re-wrapped DEKs, and refuse to create new ones</li>
     * </ol>
     *
     * @param oldMasterKey
     *            the current master key (to decrypt existing DEKs)
     * @param newMasterKey
     *            the new master key (to re-encrypt DEKs)
     * @return the number of DEKs wrapped under the new master key when this returns
     * @throws SecretProviderException
     *             if rotation fails
     */
    public int rotateKek(String oldMasterKey, String newMasterKey) throws SecretProviderException {
        if (!available) {
            throw new SecretProviderException("Secrets Vault is not available. Cannot rotate KEK.");
        }
        requireAcceptableNewMasterKey(newMasterKey);
        rotateCounter.increment();

        List<byte[]> oldKeks = new ArrayList<>();
        byte[] newKek;
        byte[] newSalt;
        boolean migratingFromLegacy;
        List<SimpleEntry<EncryptedDek, byte[]>> toRewrap = new ArrayList<>();
        int alreadyOnNewKek = 0;
        boolean reservedFreshPendingSalt = false;
        String previousCheck;
        try {
            // 1. Derive old KEK with current salt (legacy or random)
            oldKeks.add(EnvelopeCrypto.deriveKeyFromString(oldMasterKey, saltManager.getSalt()));

            // 2. Determine new salt — migrate from legacy if needed. A pending salt an
            // interrupted rotation persisted is reused, so this run derives the same
            // new KEK that run wrapped some DEKs under.
            migratingFromLegacy = saltManager.isUsingLegacySalt();
            if (migratingFromLegacy) {
                byte[] earlierPending = saltManager.getPendingSalt();
                if (earlierPending != null) {
                    // An earlier legacy migration announced the pending-salt KEK and
                    // stopped, and the nodes adopted it at restart (reconcileKekCheck). DEKs
                    // it re-wrapped, and DEKs created since, are under the OLD master key
                    // with the PENDING salt — which the legacy-salt derivation above
                    // cannot open.
                    oldKeks.add(EnvelopeCrypto.deriveKeyFromString(oldMasterKey, earlierPending));
                }
                newSalt = saltManager.reservePendingSalt();
                // No earlier pending salt: this run created the reservation, so nothing
                // can be wrapped under it yet, and a refusal below must take it back.
                reservedFreshPendingSalt = earlierPending == null;
                LOGGER.info("[VAULT] KEK rotation will also migrate from legacy salt to per-deployment random salt.");
            } else {
                newSalt = saltManager.getSalt();
            }
            newKek = EnvelopeCrypto.deriveKeyFromString(newMasterKey, newSalt);

            // 3. Verify — every DEK must open with the old KEK, or already with the new
            // one. Nothing has been written yet, so a DEK that opens with neither is a
            // clean refusal.
            for (EncryptedDek encDek : persistence.listAllDeks()) {
                byte[] opening = openingKek(encDek, oldKeks);
                if (opening != null) {
                    toRewrap.add(new SimpleEntry<>(encDek, opening));
                } else if (opensWith(encDek, newKek)) {
                    alreadyOnNewKek++;
                } else {
                    throw new SecretProviderException("KEK rotation failed: DEK generation " + encDek.getGeneration() + " of tenant '"
                            + sanitize(encDek.getTenantId()) + "' opens with neither the old nor the new master key. Nothing was changed."
                            + (migratingFromLegacy
                                    ? " If an earlier KEK rotation from a previous master key never finished, this DEK is still under that "
                                            + "previous key: first re-run rotate-kek from the previous key to the current one, then rotate again."
                                    : ""),
                            unwrapFailure(encDek, oldKeks.get(0)));
                }
            }

            // 3b. Verify the checksum key the same way, BEFORE any write. It is re-wrapped
            // with the new KEK exactly like a DEK, so it decrypts to the SAME random value
            // after rotation and every stored h1: checksum keeps verifying. A malformed or
            // unwrappable checksum key therefore aborts the rotation here, with nothing
            // written, instead of after every DEK has already moved to the new KEK.
            // Absent (never created yet) → nothing to do.
            String storedChecksumKey = persistence.getMetaValue(CHECKSUM_KEY_META);
            if (storedChecksumKey != null && !checksumKeyOpens(storedChecksumKey, newKek)) {
                unwrapChecksumKeyWithAny(storedChecksumKey, oldKeks);
            }

            previousCheck = persistence.getMetaValue(KEK_CHECK_META_KEY);
        } catch (SecretProviderException e) {
            discardFreshPendingSalt(reservedFreshPendingSalt);
            throw e;
        } catch (RuntimeException e) {
            // Covers PersistenceException and CryptoException as well as any unchecked
            // store error, so a failed rotation always surfaces as the documented
            // SecretProviderException rather than a raw unchecked exception.
            errorCounter.increment();
            discardFreshPendingSalt(reservedFreshPendingSalt);
            throw new SecretProviderException("KEK rotation failed before anything was changed", e);
        }

        // Every DEK this run re-wrapped, as written, with the wrapping it had before —
        // what a failed commit rolls back.
        List<SimpleEntry<EncryptedDek, EncryptedDek>> rewritten = new ArrayList<>();
        int movedToNewKek = 0;
        try {
            // 4. Announce, BEFORE the first re-wrap: from here on a replica still on the
            // old master key refuses to wrap a new DEK instead of wrapping it under a
            // KEK that is on its way out.
            persistence.setMetaValue(KEK_CHECK_META_KEY, kekCheckValue(newKek));

            // 5. Re-wrap.
            for (var entry : toRewrap) {
                movedToNewKek += rewrap(entry.getKey(), entry.getValue(), newKek, rewritten);
            }

            // 6. Catch up: a replica that read the old check value just before step 4 may
            // have wrapped a DEK under the old KEK after the listing in step 3.
            for (int pass = 0; pass < KEK_CATCH_UP_PASSES; pass++) {
                int caughtUp = 0;
                for (EncryptedDek encDek : persistence.listAllDeks()) {
                    byte[] opening = opensWith(encDek, newKek) ? null : openingKek(encDek, oldKeks);
                    if (opening != null) {
                        caughtUp += rewrap(encDek, opening, newKek, rewritten);
                    }
                }
                movedToNewKek += caughtUp;
                if (caughtUp == 0) {
                    break;
                }
            }

            // 7. The checksum key, last — so nothing written before it has to be taken back
            // on its account — and re-read, not taken from step 3b, so a key a replica
            // created in between is re-wrapped too.
            String currentChecksumKey = persistence.getMetaValue(CHECKSUM_KEY_META);
            if (currentChecksumKey != null && !checksumKeyOpens(currentChecksumKey, newKek)) {
                persistence.setMetaValue(CHECKSUM_KEY_META, wrapChecksumKey(unwrapChecksumKeyWithAny(currentChecksumKey, oldKeks), newKek));
            }
        } catch (RuntimeException e) {
            // Any failure, not only a PersistenceException: an unchecked error from a
            // store call (a driver/pool exception the implementation does not wrap)
            // after DEKs were written must still roll them back, or the stored DEKs
            // would sit on the new KEK while this node keeps using the old one.
            errorCounter.increment();
            if (rollBackDeks(rewritten)) {
                restoreKekCheck(previousCheck);
                discardFreshPendingSalt(reservedFreshPendingSalt);
                throw new SecretProviderException("KEK rotation failed; every DEK it had re-wrapped was rolled back to the old master key, "
                        + "so nothing changed and the rotation can be retried.", e);
            }
            throw new SecretProviderException("KEK rotation failed and could not be fully rolled back: some DEKs are wrapped under the new "
                    + "master key and the rest still under the old one. Nothing is lost — every DEK opens with one of the two keys — and "
                    + "re-running the rotation with the same old and new master keys completes it.", e);
        }

        // 8. Promote the pending salt. If this write fails every DEK is already on the
        // new KEK and the pending salt is persisted, so a re-run only has this step
        // left
        // to do.
        try {
            if (migratingFromLegacy) {
                saltManager.migrateSalt(newSalt);
            }
        } catch (RuntimeException e) {
            errorCounter.increment();
            throw new SecretProviderException("KEK rotation incomplete: every DEK is wrapped under the new master key, but the new "
                    + "per-deployment salt could not be promoted. Nothing is lost — re-running the rotation with the same old and new "
                    + "master keys completes it.", e);
        }

        // Update our in-memory KEK and drop the cached checksum key so the next use
        // re-reads it (now wrapped with the new KEK). It unwraps to the same value.
        this.kek = newKek;
        this.fallbackKek = null;
        this.checksumKey = null;

        int total = alreadyOnNewKek + movedToNewKek;
        LOGGER.infof("KEK rotated: %d DEKs re-encrypted%s. Restart every replica with the new EDDI_VAULT_MASTER_KEY.", total,
                migratingFromLegacy ? " + salt migrated to per-deployment random" : "");
        return total;
    }

    private static byte[] openingKek(EncryptedDek encDek, List<byte[]> candidates) {
        for (byte[] candidate : candidates) {
            if (opensWith(encDek, candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Re-wraps one DEK from the old KEK to the new one, guarded on the wrapping it
     * was read with, and records what it wrote in {@code rewritten} for a rollback.
     * On a lost guard the row is re-read once: gone (a tenant reset) or already on
     * the new KEK (a concurrent rotation) both count as done.
     * <p>
     * Never an upsert: re-wrapping a generation a tenant reset deleted a moment
     * earlier must not bring it back.
     *
     * @return 1 if the DEK is under the new KEK when this returns, 0 if it is gone
     */
    private int rewrap(EncryptedDek encDek, byte[] oldKek, byte[] newKek, List<SimpleEntry<EncryptedDek, EncryptedDek>> rewritten) {
        EncryptedDek current = encDek;
        for (int attempt = 0; attempt < 2; attempt++) {
            EncryptedDek previous = copyOf(current);
            byte[] rawDek = EnvelopeCrypto.decryptDek(current.getEncryptedDek(), current.getIv(), oldKek);
            EnvelopeCrypto.EncryptionResult reEnc = EnvelopeCrypto.encryptDek(rawDek, newKek);
            current.setEncryptedDek(reEnc.ciphertext());
            current.setIv(reEnc.iv());
            if (persistence.updateDekWrapping(current, previous.getIv())) {
                rewritten.add(new SimpleEntry<>(current, previous));
                return 1;
            }
            current = persistence.findDek(encDek.getTenantId(), encDek.getGeneration()).orElse(null);
            if (current == null) {
                return 0;
            }
            if (opensWith(current, newKek)) {
                return 1;
            }
        }
        throw new PersistenceException("DEK generation " + encDek.getGeneration() + " of tenant '" + sanitize(encDek.getTenantId())
                + "' kept changing while it was being re-wrapped");
    }

    /**
     * Why {@code encDek} does not open with {@code candidateKek}, for a refusal's
     * cause.
     */
    private static EnvelopeCrypto.CryptoException unwrapFailure(EncryptedDek encDek, byte[] candidateKek) {
        try {
            EnvelopeCrypto.decryptDek(encDek.getEncryptedDek(), encDek.getIv(), candidateKek);
            return null;
        } catch (EnvelopeCrypto.CryptoException e) {
            return e;
        }
    }

    private static EncryptedDek copyOf(EncryptedDek dek) {
        return new EncryptedDek(dek.getId(), dek.getTenantId(), dek.getGeneration(), dek.getEncryptedDek(), dek.getIv(), dek.getCreatedAt());
    }

    /**
     * Refuse a KEK rotation to a master key the startup gate would refuse on the
     * next production boot — otherwise the rotation reports success and the restart
     * the operator is told to do next fails. Stricter than the startup gate on
     * purpose: {@code eddi.vault.allow-weak-master-key} exists to let a deployment
     * BOOT on a weak key so it can rotate off it, never to rotate onto one. Outside
     * production the key is accepted with a warning, as at startup.
     */
    private void requireAcceptableNewMasterKey(String newMasterKey) throws SecretProviderException {
        Optional<String> weakness = VaultMasterKeyStrength.weakness(newMasterKey);
        if (weakness.isEmpty()) {
            return;
        }
        if (getLaunchMode() == LaunchMode.NORMAL) {
            throw new SecretProviderException("Refusing to rotate to a weak master key: " + weakness.get()
                    + ". Nothing was changed. Choose a strong, unique passphrase (at least " + VaultMasterKeyStrength.MIN_LENGTH
                    + " characters).");
        }
        LOGGER.warnf("[VAULT] Rotating to a weak master key: %s. Tolerated in %s mode; a production boot would refuse it.",
                weakness.get(), getLaunchMode().name().toLowerCase());
    }

    /**
     * Best-effort restore of DEKs to the wrapping they had before a failed KEK
     * rotation commit. Each is attempted independently so one failed restore does
     * not strand the rest; any that cannot be restored are named in the log, since
     * those alone now need the NEW master key.
     * <p>
     * Guarded on the wrapping this rotation wrote: a DEK a tenant reset deleted, or
     * another rotation re-wrapped, since is not this rotation's to restore.
     *
     * @return whether every DEK was restored (or no longer needed restoring)
     */
    private boolean rollBackDeks(List<SimpleEntry<EncryptedDek, EncryptedDek>> rewritten) {
        int failed = 0;
        for (var entry : rewritten) {
            EncryptedDek written = entry.getKey();
            try {
                persistence.updateDekWrapping(entry.getValue(), written.getIv());
            } catch (RuntimeException rollbackFailure) {
                failed++;
                LOGGER.errorf("[VAULT] KEK rotation rollback could not restore the DEK of tenant %s (generation %d); it is now "
                        + "wrapped with the NEW master key. Retry the rotation with the same keys once the store is reachable.",
                        sanitize(written.getTenantId()), written.getGeneration());
            }
        }
        if (failed == 0) {
            LOGGER.warnf("[VAULT] KEK rotation failed during commit; rolled %d DEK(s) back to the old master key. Nothing changed.",
                    rewritten.size());
        }
        return failed == 0;
    }

    /**
     * Puts the KEK check value back to what it was before a rotation that was
     * rolled back announced its new KEK. Best-effort: left announced, it only makes
     * nodes on the old master key refuse to create DEKs until the rotation is
     * retried.
     */
    private void restoreKekCheck(String previousCheck) {
        try {
            if (previousCheck != null) {
                persistence.setMetaValue(KEK_CHECK_META_KEY, previousCheck);
            } else {
                persistence.deleteMetaValue(KEK_CHECK_META_KEY);
            }
        } catch (RuntimeException e) {
            LOGGER.warn("[VAULT] Could not restore the KEK check value after a rolled-back KEK rotation; nodes on the old master key "
                    + "will refuse to create DEKs until the rotation is retried: " + sanitize(e.getMessage()));
        }
    }

    @Override
    public int resetTenant(String tenantId) throws SecretProviderException {
        ensureAvailable();
        if (SYSTEM_TENANT.equals(tenantId)) {
            // Its DEKs seal the system values (the audit ledger's pinned key), and
            // nothing a reset is for — recovering from a lost master key — is fixed by
            // destroying them.
            throw new SecretProviderException("Tenant '" + SYSTEM_TENANT + "' holds EDDI's own sealed system values and cannot be reset.");
        }

        try {
            // Delete all secrets first, then the DEK
            var secrets = persistence.listSecretsByTenant(tenantId);
            int deletedCount = 0;

            for (var secret : secrets) {
                if (persistence.deleteSecret(tenantId, secret.getKeyName())) {
                    deletedCount++;
                    forgetDeleted(new SecretReference(tenantId, secret.getKeyName()));
                }
            }

            // Everything else sealed with the tenant's DEKs goes too, BEFORE the DEKs do.
            // Left in place it is not merely unreadable: the next DEK this tenant gets is
            // generation 1 again, with the same dekId the stranded rows name, so every
            // later read opened them with the wrong key and failed GCM authentication on
            // every request instead of reporting the data as gone.
            int discarded = discardParticipantData(tenantId, false);

            persistence.deleteDek(tenantId);

            // And once more after: a value sealed between the discard above and the
            // delete (an OAuth callback landing mid-reset) names a generation-1 dekId the
            // tenant's next DEK reuses — the stranded row this discard exists to prevent.
            discarded += discardParticipantData(tenantId, true);

            LOGGER.infof("[VAULT] Tenant '%s' reset: %d secret(s) deleted, %d other sealed value(s) discarded, DEK removed.", sanitize(tenantId),
                    deletedCount, discarded);
            return deletedCount;
        } catch (PersistenceException e) {
            throw new SecretProviderException("Failed to reset vault for tenant " + sanitize(tenantId), e);
        }
    }

    /**
     * Asks every {@link SealedDataRotationParticipant} to drop what it sealed for a
     * tenant whose DEKs are about to be deleted.
     *
     * @throws SecretProviderException
     *             if any participant fails — before the DEKs are deleted, so the
     *             reset can be re-run rather than leaving rows stranded
     */
    private int discardParticipantData(String tenantId, boolean deksAlreadyDeleted) throws SecretProviderException {
        if (rotationParticipants == null || rotationParticipants.isUnsatisfied()) {
            return 0;
        }
        int discarded = 0;
        for (SealedDataRotationParticipant participant : rotationParticipants) {
            try {
                discarded += participant.discardAll(tenantId);
            } catch (RuntimeException e) {
                errorCounter.increment();
                throw new SecretProviderException("Vault reset for tenant '" + sanitize(tenantId) + "' stopped: "
                        + participant.sealedDataDescription() + " could not be discarded. "
                        + (deksAlreadyDeleted
                                ? "The tenant's secrets and DEKs are deleted; re-run the reset to discard what is left."
                                : "The tenant's secrets are deleted but its DEKs are not, so nothing is stranded; re-run the reset."),
                        e);
            }
        }
        return discarded;
    }

    @Override
    public SealedValue seal(String tenantId, String plaintext) throws SecretProviderException {
        ensureAvailable();
        if (plaintext == null) {
            return null;
        }
        try {
            ActiveDek dek = activeDek(tenantId);
            EnvelopeCrypto.EncryptionResult result = EnvelopeCrypto.encrypt(plaintext, dek.key());
            // The caller persists the dekId next to the ciphertext; without it the value
            // would only ever be openable by whatever generation happened to be newest
            // at read time.
            return new SealedValue(result.ciphertext(), result.iv(), dek.dekId());
        } catch (EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Encryption failure while sealing data for tenant " + sanitize(tenantId), e);
        }
    }

    @Override
    public SealedValue seal(String tenantId, String plaintext, String context) throws SecretProviderException {
        return sealAll(tenantId, Collections.singletonList(plaintext), Collections.singletonList(context)).getFirst();
    }

    @Override
    public List<SealedValue> sealAll(String tenantId, List<String> plaintexts, List<String> contexts) throws SecretProviderException {
        ensureAvailable();
        if (plaintexts.size() != contexts.size()) {
            throw new IllegalArgumentException("sealAll needs one context per value");
        }
        try {
            // ONE active-DEK lookup for every field of the row: see
            // ISecretProvider.sealAll.
            ActiveDek dek = activeDek(tenantId);
            List<SealedValue> sealed = new ArrayList<>(plaintexts.size());
            for (int i = 0; i < plaintexts.size(); i++) {
                String plaintext = plaintexts.get(i);
                if (plaintext == null) {
                    sealed.add(null);
                    continue;
                }
                EnvelopeCrypto.EncryptionResult result = EnvelopeCrypto.encrypt(plaintext, dek.key(),
                        sealedDataAad(tenantId, dek.dekId(), contexts.get(i)));
                sealed.add(new SealedValue(result.ciphertext(), result.iv(), dek.dekId()));
            }
            return sealed;
        } catch (EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Encryption failure while sealing data for tenant " + sanitize(tenantId), e);
        }
    }

    @Override
    public String unseal(String tenantId, SealedValue sealed, String context) throws SecretProviderException {
        ensureAvailable();
        if (sealed == null || sealed.ciphertext() == null) {
            return null;
        }
        try {
            return openSealedData(tenantId, sealed, context);
        } catch (EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Decryption failure while unsealing data for tenant " + sanitize(tenantId), e);
        }
    }

    /** Tenants already announced as holding unbound sealed data. */
    private final Set<String> legacySealedDataLogged = ConcurrentHashMap.newKeySet();

    /**
     * Opens a value sealed through the generic {@code seal} API: bound form first,
     * then — for a value sealed before context binding existed — the unbound form.
     * A {@code null} context means the caller has none to give, so only the unbound
     * form is tried.
     */
    private String openSealedData(String tenantId, SealedValue sealed, String context) throws SecretProviderException {
        byte[] dek = dekFor(tenantId, sealed.dekId());
        if (context == null) {
            return EnvelopeCrypto.decrypt(sealed.ciphertext(), sealed.iv(), dek);
        }
        try {
            return EnvelopeCrypto.decrypt(sealed.ciphertext(), sealed.iv(), dek, sealedDataAad(tenantId, sealed.dekId(), context));
        } catch (EnvelopeCrypto.CryptoException boundFailed) {
            String opened;
            try {
                opened = EnvelopeCrypto.decrypt(sealed.ciphertext(), sealed.iv(), dek);
            } catch (EnvelopeCrypto.CryptoException legacyFailed) {
                throw boundFailed;
            }
            requireUnboundAccepted("sealed data of tenant " + tenantId, boundFailed);
            // The provider does not own these rows (a participant does), so it cannot
            // re-seal them here; the pass at each start does, and so does a DEK
            // rotation. Said once per tenant.
            if (legacySealedDataLogged.add(tenantId)) {
                LOGGER.infof("[VAULT] Tenant '%s' holds sealed data written before context binding (no AAD). It still opens; the next "
                        + "start re-seals it bound, and so does POST /secretstore/secrets/%s/rotate-dek.", sanitize(tenantId),
                        sanitize(tenantId));
            }
            return opened;
        }
    }

    /**
     * Seals {@code plaintext} under the given generation, bound to {@code context}
     * when there is one.
     */
    private static SealedValue sealUnder(String tenantId, String dekId, byte[] dek, String plaintext, String context) {
        EnvelopeCrypto.EncryptionResult result = context == null
                ? EnvelopeCrypto.encrypt(plaintext, dek)
                : EnvelopeCrypto.encrypt(plaintext, dek, sealedDataAad(tenantId, dekId, context));
        return new SealedValue(result.ciphertext(), result.iv(), dekId);
    }

    /**
     * The AAD of a value sealed through the generic API. A distinct prefix from a
     * named secret's ({@link #secretAad}) and a system value's
     * ({@link #systemValueAad}), so no sealed value of one kind can be presented as
     * another. The context is length-prefixed with its UTF-8 <em>byte</em> length —
     * the unit the AAD is encoded in — because it is caller-supplied and may itself
     * contain the separator or non-ASCII characters.
     */
    static byte[] sealedDataAad(String tenantId, String dekId, String context) {
        int contextBytes = context.getBytes(StandardCharsets.UTF_8).length;
        return ("eddi-sealed-data|v1|" + tenantId + "|" + dekId + "|" + contextBytes + ":" + context)
                .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Sealed with a DEK of {@link #SYSTEM_TENANT} and kept in vault metadata, not
     * in the secret collection. Sealing under a DEK rather than straight under the
     * KEK is what carries the value through a KEK rotation with no extra step: the
     * rotation re-wraps every DEK, and the ciphertext itself never needs touching.
     * A DEK rotation of the system tenant leaves the value on an older generation,
     * which is never deleted.
     */
    @Override
    public String pinSystemValue(String name, String candidate) throws SecretProviderException {
        ensureAvailable();
        String metaKey = SYSTEM_VALUE_META_PREFIX + name;
        try {
            String stored = persistence.getMetaValue(metaKey);
            if (stored == null) {
                stored = persistence.setMetaValueIfAbsent(metaKey, encodeSealed(sealSystemValue(name, candidate)));
                if (stored == null) {
                    throw new SecretProviderException("The secret persistence layer has no metadata store; system value '" + sanitize(name)
                            + "' cannot be kept.");
                }
            }
            return unsealSystemValue(name, decodeSealed(stored));
        } catch (DamagedMetadataException e) {
            throw damagedSystemValue(name, e);
        } catch (PersistenceException | IllegalArgumentException | EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Could not pin system value '" + sanitize(name) + "'", e);
        }
    }

    @Override
    public Optional<String> readSystemValue(String name) throws SecretProviderException {
        ensureAvailable();
        try {
            String stored = persistence.getMetaValue(SYSTEM_VALUE_META_PREFIX + name);
            return stored == null ? Optional.empty() : Optional.of(unsealSystemValue(name, decodeSealed(stored)));
        } catch (DamagedMetadataException e) {
            throw damagedSystemValue(name, e);
        } catch (PersistenceException | IllegalArgumentException | EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            throw new SecretProviderException("Could not read system value '" + sanitize(name) + "'", e);
        }
    }

    private SecretProviderException damagedSystemValue(String name, DamagedMetadataException cause) {
        errorCounter.increment();
        return new SecretProviderException("System value '" + sanitize(name) + "' cannot be read: the vault metadata entry '"
                + SYSTEM_VALUE_META_PREFIX + sanitize(name) + "' is damaged. Restore that entry from a backup and restart. If there is no backup, "
                + "delete the entry: EDDI then creates a new value, and what was made with the lost one (an audit signature, for instance) can "
                + "no longer be checked.", cause);
    }

    /**
     * Takes back the pending salt a refused legacy-salt rotation reserved, so the
     * deployment does not go on reporting an unfinished rotation that never wrote
     * anything. Best-effort: the refusal is what the caller needs to see.
     */
    private void discardFreshPendingSalt(boolean reservedFresh) {
        if (!reservedFresh) {
            return;
        }
        try {
            saltManager.discardPendingSalt();
        } catch (PersistenceException e) {
            LOGGER.warn("[VAULT] Could not remove the pending salt of a refused KEK rotation: " + sanitize(e.getMessage()));
        }
    }

    /**
     * Seals a system value bound to its name, so a sealed value copied under
     * another name in the metadata store fails authentication instead of reading as
     * that name's value.
     */
    private SealedValue sealSystemValue(String name, String value) throws SecretProviderException {
        ActiveDek dek = activeDek(SYSTEM_TENANT);
        EnvelopeCrypto.EncryptionResult result = EnvelopeCrypto.encrypt(value, dek.key(), systemValueAad(name));
        return new SealedValue(result.ciphertext(), result.iv(), dek.dekId());
    }

    private String unsealSystemValue(String name, SealedValue sealed) throws SecretProviderException {
        return EnvelopeCrypto.decrypt(sealed.ciphertext(), sealed.iv(), dekFor(SYSTEM_TENANT, sealed.dekId()), systemValueAad(name));
    }

    /**
     * System values are new with this binding, so unlike a secret there is no
     * unbound legacy form to fall back to: a value that does not authenticate with
     * its own name is refused.
     */
    static byte[] systemValueAad(String name) {
        return ("eddi-system-value|v1|" + name).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * What {@link #adoptCurrentMasterKey()} did.
     *
     * @param tenantsNeedingReset
     *            tenants whose DEKs this node's master key cannot open. Their
     *            secrets are unrecoverable without the previous key; {@code POST
     *            /{tenantId}/reset} clears each one
     * @param systemValuesReset
     *            whether the system tenant's DEKs and every pinned system value
     *            were discarded — they were sealed under the lost key and are
     *            re-created on next use (the audit ledger pins a new key)
     * @param checksumKeyReset
     *            whether the keyed-checksum key was discarded because the adopted
     *            key cannot unwrap it. A new one is created on the next store; the
     *            {@code h1:} checksums written under the old one no longer verify,
     *            which costs nothing once the secrets they describe are lost too
     * @param grantsNeedConfirmation
     *            whether a secret is left whose stored grant has to be confirmed
     *            before it is handed out: tagging the grant lists anew did not
     *            reach it, now or in an earlier adoption that was interrupted
     * @param grants
     *            the secrets whose grant lists were tagged anew, each with the
     *            lists it was tagged with, and those that were not; empty when the
     *            checksum key was kept
     */
    public record MasterKeyAdoption(List<String> tenantsNeedingReset, boolean systemValuesReset, boolean checksumKeyReset,
            boolean grantsNeedConfirmation, StoredGrantConfirmations grants) {

        /** An adoption that left no grant to confirm. */
        public MasterKeyAdoption(List<String> tenantsNeedingReset, boolean systemValuesReset, boolean checksumKeyReset) {
            this(tenantsNeedingReset, systemValuesReset, checksumKeyReset, false, new StoredGrantConfirmations(List.of(), List.of()));
        }
    }

    /**
     * Makes this node's master key the vault's master key, for the case a KEK
     * rotation cannot cover: the previous master key is <b>lost</b>.
     * <p>
     * The KEK check value records which KEK the vault uses, and every node refuses
     * to wrap a new DEK under any other — that is what keeps a replica still on a
     * retired key from stranding a tenant after a rotation. It cannot tell that
     * case apart from an operator who lost the key and set a new one: from a node's
     * side the two look identical. So after a lost key every DEK creation was
     * refused, for every tenant, forever — the documented "reset the tenant and
     * start fresh" recovery included. This is the explicit operator decision that
     * resolves it:
     * <ol>
     * <li>the check value is re-announced with this node's KEK;</li>
     * <li>if the system tenant's DEKs do not open with it, they and every pinned
     * system value are discarded (they are re-created on next use);</li>
     * <li>the keyed-checksum key is discarded if it does not open with it (it is
     * re-created on next use);</li>
     * <li>every other tenant whose DEKs do not open is reported, not touched — its
     * secrets are gone, and resetting it is a separate, deliberate step.</li>
     * </ol>
     * <b>Never call this while a KEK rotation is merely unfinished</b>, or on a
     * replica that simply has not been restarted with a rotated key: in those cases
     * the previous key still exists, {@code rotate-kek} recovers everything, and
     * adopting the wrong key makes every other replica refuse DEK creation instead.
     */
    public MasterKeyAdoption adoptCurrentMasterKey() throws SecretProviderException {
        ensureAvailable();
        try {
            Set<String> unreadable = new TreeSet<>();
            for (EncryptedDek dek : persistence.listAllDeks()) {
                if (!opensWith(dek, kek)) {
                    unreadable.add(dek.getTenantId());
                }
            }
            persistence.setMetaValue(KEK_CHECK_META_KEY, kekCheckValue(kek));
            this.fallbackKek = null;

            boolean systemReset = unreadable.remove(SYSTEM_TENANT);
            if (systemReset) {
                persistence.deleteMetaValuesWithPrefix(SYSTEM_VALUE_META_PREFIX);
                persistence.deleteDek(SYSTEM_TENANT);
                // A pinned value sealed in the gap between the two deletes would name a
                // generation the next DEK reuses; clear once more now the DEKs are gone.
                persistence.deleteMetaValuesWithPrefix(SYSTEM_VALUE_META_PREFIX);
            } else if (persistence.findDek(SYSTEM_TENANT).isEmpty()) {
                // No system DEK, so no system value can be opened. This is what an
                // adoption interrupted between the delete of the DEKs and the second clear
                // leaves behind; without this, a re-run finds no unreadable system DEK,
                // skips the cleanup, and every later pin fails on the orphaned value.
                systemReset = persistence.deleteMetaValuesWithPrefix(SYSTEM_VALUE_META_PREFIX) > 0;
            }
            // The checksum key is wrapped straight under the KEK, so under a lost key it
            // no longer opens, and every store() — which writes a keyed checksum — would
            // fail on it for good.
            boolean checksumReset = discardUnopenableChecksumKey();
            boolean grantsOpen = false;
            StoredGrantConfirmations grants = new StoredGrantConfirmations(List.of(), List.of());
            if (checksumReset) {
                // Grant tags are made with a key derived from the checksum key, so every
                // tag died with it. Adopting a master key is the administrator's decision
                // to go on with what the store holds: the grants are tagged as they stand.
                try {
                    grants = confirmations(grantGuard.retagAfterKeyReplaced());
                    grantsOpen = grants.interrupted() || !grants.unresolved().isEmpty();
                    LOGGER.warnf("[VAULT] The grant lists of %d secret(s) were tagged anew as they are stored. Review who may use each "
                            + "secret and where it may be sent (GET /secretstore/secrets/{tenantId}). Restart every other EDDI server: one "
                            + "that still holds the replaced key in memory does not accept these tags.", grants.confirmed().size());
                } catch (GrantIntegrityException | RuntimeException e) {
                    grantsOpen = true;
                    LOGGER.error("[VAULT] The grant lists could not be tagged anew after the master key was adopted.", e);
                }
                if (grantsOpen) {
                    LOGGER.error("[VAULT] Not every secret's grant lists were tagged anew; confirm the rest with "
                            + "POST /secretstore/secrets/admin/accept-stored-grants.");
                }
            }
            // From the rows as they are, not only from what this call did: an earlier
            // adoption may have replaced the key and stopped before every row was tagged.
            grantsOpen = grantsOpen || anyGrantRefused();
            LOGGER.warnf("[VAULT] The configured master key was adopted as the vault's master key.%s%s %d tenant(s) hold DEKs it cannot open "
                    + "and need POST /secretstore/secrets/{tenantId}/reset?confirm=true: %s", systemReset ? " System values were reset." : "",
                    checksumReset ? " The checksum key was reset." : "", unreadable.size(), sanitize(String.valueOf(unreadable)));
            return new MasterKeyAdoption(List.copyOf(unreadable), systemReset, checksumReset, grantsOpen, grants);
        } catch (PersistenceException e) {
            errorCounter.increment();
            throw new SecretProviderException("Adopting the master key failed", e);
        }
    }

    /** True also when that cannot be told: the caller is asked to confirm. */
    private boolean anyGrantRefused() {
        try {
            return grantGuard.refusesAny();
        } catch (RuntimeException e) {
            LOGGER.warnf("[VAULT] Could not check whether every grant is confirmed: %s", sanitize(e.getMessage()));
            return true;
        }
    }

    private static String encodeSealed(SealedValue sealed) {
        return sealed.dekId() + "|" + sealed.iv() + "|" + sealed.ciphertext();
    }

    private static SealedValue decodeSealed(String encoded) {
        String[] parts = encoded.split("\\|", 3);
        if (parts.length != 3) {
            throw new IllegalArgumentException("Malformed sealed system value");
        }
        return new SealedValue(parts[2], parts[1], parts[0]);
    }

    @Override
    public String unseal(String tenantId, SealedValue sealed) throws SecretProviderException {
        ensureAvailable();
        if (sealed == null || sealed.ciphertext() == null) {
            return null;
        }
        try {
            return EnvelopeCrypto.decrypt(sealed.ciphertext(), sealed.iv(), dekFor(tenantId, sealed.dekId()));
        } catch (EnvelopeCrypto.CryptoException e) {
            errorCounter.increment();
            // The message deliberately says nothing about the ciphertext. A failed
            // authentication tag means either a changed master key or tampering, and
            // both are answered the same way: refuse and say which tenant.
            throw new SecretProviderException("Decryption failure while unsealing data for tenant " + sanitize(tenantId), e);
        }
    }

    // === Private helpers ===

    /**
     * A tenant/key pair as it may appear in a message.
     * <p>
     * Both halves are caller-controlled and every message built here is eventually
     * logged by somebody, so a newline in either would forge log records (CWE-117).
     * Going through one helper is what keeps that true of the next message somebody
     * adds.
     */
    private static String describe(SecretReference reference) {
        return sanitize(reference.tenantId()) + "/" + sanitize(reference.keyName());
    }

    /**
     * A usable DEK together with the name ciphertext must record for it.
     */
    private record ActiveDek(byte[] key, String dekId) {
    }

    /**
     * The generation new values are sealed with — the newest one — creating it on
     * first use.
     * <p>
     * Read from the store on every call, deliberately un-cached. That is the
     * behaviour this class already had, and a cache here would need invalidating
     * the instant another replica installs a generation.
     */
    private ActiveDek activeDek(String tenantId) throws SecretProviderException {
        try {
            var dekOpt = persistence.findDek(tenantId);
            if (dekOpt.isPresent()) {
                EncryptedDek encryptedDek = dekOpt.get();
                return new ActiveDek(unwrap(encryptedDek), encryptedDek.dekId());
            }

            return firstDek(tenantId);
        } catch (PersistenceException e) {
            throw new SecretProviderException("Persistence failure while managing DEK for tenant '" + sanitize(tenantId) + "'", e);
        }
    }

    /**
     * The key that a stored dekId names.
     * <p>
     * Never creates one: a missing generation means ciphertext exists that nothing
     * can open, and minting a fresh key would answer that with a decryption failure
     * one layer further down instead of saying what actually happened.
     */
    private byte[] dekFor(String tenantId, String dekId) throws SecretProviderException {
        int generation = EncryptedDek.generationOf(tenantId, dekId);
        try {
            var dekOpt = persistence.findDek(tenantId, generation);
            if (dekOpt.isEmpty()) {
                throw new SecretProviderException("DEK generation " + generation + " for tenant '" + sanitize(tenantId)
                        + "' is missing, but stored data is still sealed with it. Old generations must never be deleted while any row names them.");
            }
            return unwrap(dekOpt.get());
        } catch (PersistenceException e) {
            throw new SecretProviderException(
                    "Persistence failure while reading DEK generation " + generation + " for tenant '" + sanitize(tenantId) + "'", e);
        }
    }

    /**
     * Handles the case where an existing DEK cannot be decrypted — typically
     * because EDDI_VAULT_MASTER_KEY changed since the DEK was created.
     * <p>
     * Never auto-recovers. Always fails with a clear, actionable error so the user
     * can choose the appropriate recovery path.
     */
    private byte[] handleDekDecryptionFailure(String tenantId, EnvelopeCrypto.CryptoException cause) throws SecretProviderException {
        int secretCount;
        try {
            secretCount = persistence.listSecretsByTenant(tenantId).size();
        } catch (PersistenceException e) {
            secretCount = -1; // unknown
        }

        String secretInfo = secretCount == 0
                ? "No secrets are stored for this tenant, so no data would be lost by resetting."
                : secretCount > 0
                        ? secretCount + " secret(s) are stored for this tenant and would be permanently lost if you reset."
                        : "Unable to determine how many secrets are stored for this tenant.";

        String safeTenantId = sanitize(tenantId);
        boolean pendingMigration = false;
        boolean checkIsOurs = false;
        try {
            // Meaningful only while this deployment is still on the legacy salt. Once a
            // random salt is persisted the migration it belonged to has been promoted, and
            // a marker left behind (its delete failed) says nothing about unreached DEKs —
            // honouring it would drop the reset and adopt-master-key guidance for good.
            pendingMigration = saltManager.isUsingLegacySalt() && saltManager.getPendingSalt() != null;
            String check = persistence.getMetaValue(KEK_CHECK_META_KEY);
            checkIsOurs = check != null && kekCheckOpens(check, kek);
        } catch (PersistenceException | IllegalStateException e) {
            // Fall through to the general message.
        }
        if (pendingMigration || checkIsOurs) {
            // This node's key IS the vault's key, so this DEK was simply not reached by a
            // KEK rotation. One re-run recovers it; a reset would destroy it.
            throw new SecretProviderException("Cannot decrypt the Data Encryption Key (DEK) for tenant '" + safeTenantId + "': it is still "
                    + "wrapped under a previous master key, while this node's EDDI_VAULT_MASTER_KEY is the vault's current one. A KEK rotation "
                    + "did not finish. Re-run POST /secretstore/secrets/admin/rotate-kek with the previous and the current master key — nothing "
                    + "is lost. " + (pendingMigration
                            ? ""
                            : "Only if the previous master key is lost for good: " + secretInfo + " POST /secretstore/secrets/" + safeTenantId
                                    + "/reset?confirm=true clears this tenant."),
                    cause);
        }
        throw new SecretProviderException(
                "Cannot decrypt the Data Encryption Key (DEK) for tenant '" + safeTenantId + "'. "
                        + "This means the EDDI_VAULT_MASTER_KEY has changed since the DEK was created. "
                        + secretInfo + " "
                        + "Recovery options: "
                        + "(1) Set EDDI_VAULT_MASTER_KEY back to the original value and restart. "
                        + "(2) If you have both old and new keys, use POST /secretstore/secrets/admin/rotate-kek "
                        + "to migrate all encrypted data to the new key. "
                        + "(3) To start fresh (deletes all secrets for this tenant), use "
                        + "POST /secretstore/secrets/" + safeTenantId + "/reset?confirm=true to clear the vault for this tenant. "
                        + "(4) If the previous master key is lost for good, POST /secretstore/secrets/admin/adopt-master-key?confirm=true "
                        + "makes the current key the vault's key, so new DEKs can be created again.",
                cause);
    }

    /**
     * Creates a tenant's first DEK generation — with an <em>insert</em>, so two
     * concurrent first stores for a tenant cannot both believe they created it.
     * <p>
     * This used to be an upsert. Both callers generated a key, both wrote
     * generation 1, the second write replaced the first, and the secret the first
     * caller had already sealed with its key was lost for good. The loser of the
     * insert now reads back and uses the winner's key.
     */
    private ActiveDek firstDek(String tenantId) throws SecretProviderException {
        ensureKekCurrent(tenantId);
        byte[] newDek = EnvelopeCrypto.generateDek();
        EnvelopeCrypto.EncryptionResult encResult = EnvelopeCrypto.encryptDek(newDek, kek);

        EncryptedDek dek = new EncryptedDek(UUID.randomUUID().toString(), tenantId, EncryptedDek.FIRST_GENERATION, encResult.ciphertext(),
                encResult.iv(), Instant.now());

        if (persistence.insertDek(dek)) {
            takeBackIfKekRetired(dek);
            LOGGER.infof("Generated new DEK for tenant: %s", sanitize(tenantId));
            return new ActiveDek(newDek, dek.dekId());
        }

        // Somebody else created it first. Use theirs — whatever is now newest, since a
        // rotation may even have followed.
        EncryptedDek winner = persistence.findDek(tenantId)
                .orElseThrow(() -> new SecretProviderException("DEK for tenant '" + sanitize(tenantId)
                        + "' was created concurrently but cannot be read back"));
        return new ActiveDek(unwrap(winner), winner.dekId());
    }

    /**
     * Opens a stored DEK with this node's KEK — or, after an interrupted
     * legacy-salt rotation, with the KEK derived from the pending salt.
     */
    private byte[] unwrap(EncryptedDek encryptedDek) throws SecretProviderException {
        try {
            return EnvelopeCrypto.decryptDek(encryptedDek.getEncryptedDek(), encryptedDek.getIv(), kek);
        } catch (EnvelopeCrypto.CryptoException e) {
            byte[] fallback = fallbackKek;
            if (fallback != null) {
                try {
                    return EnvelopeCrypto.decryptDek(encryptedDek.getEncryptedDek(), encryptedDek.getIv(), fallback);
                } catch (EnvelopeCrypto.CryptoException ignored) {
                    // Reported below with the original cause.
                }
            }
            return handleDekDecryptionFailure(encryptedDek.getTenantId(), e);
        }
    }

    private static boolean opensWith(EncryptedDek encryptedDek, byte[] candidateKek) {
        try {
            EnvelopeCrypto.decryptDek(encryptedDek.getEncryptedDek(), encryptedDek.getIv(), candidateKek);
            return true;
        } catch (EnvelopeCrypto.CryptoException e) {
            return false;
        }
    }

    /**
     * Refuses to wrap a new DEK when this node's KEK is no longer the vault's — a
     * KEK rotation ran elsewhere and this replica has not been restarted with the
     * new master key yet. A deployment that predates the check value has none, and
     * is not refused.
     */
    private void ensureKekCurrent(String tenantId) throws SecretProviderException {
        String check;
        try {
            check = persistence.getMetaValue(KEK_CHECK_META_KEY);
        } catch (DamagedMetadataException e) {
            errorCounter.increment();
            throw new SecretProviderException("No DEK was created for tenant '" + sanitize(tenantId) + "': the vault's record of its master key "
                    + "(vault metadata '" + KEK_CHECK_META_KEY + "') is damaged, so this node's EDDI_VAULT_MASTER_KEY cannot be confirmed. If "
                    + "this node runs on the right master key and no master key rotation is unfinished, POST "
                    + "/secretstore/secrets/admin/adopt-master-key?confirm=true records it again.", e);
        } catch (PersistenceException e) {
            throw new SecretProviderException("Could not confirm this node's master key before creating a DEK for tenant '" + sanitize(tenantId)
                    + "'", e);
        }
        if (check != null && !kekCheckOpens(check, kek)) {
            errorCounter.increment();
            throw new SecretProviderException("This node's EDDI_VAULT_MASTER_KEY is no longer the vault's master key — a KEK rotation has run. "
                    + "Restart this node with the new master key. No DEK was created for tenant '" + sanitize(tenantId)
                    + "', so nothing was sealed under the retired key.");
        }
    }

    /**
     * Checks the KEK again <em>after</em> a DEK was inserted, and takes the DEK
     * back if a KEK rotation announced a new KEK in between.
     * <p>
     * {@link #ensureKekCurrent} before the insert leaves a window: a node on the
     * old master key reads the old check value, stalls (a GC pause, a slow
     * database) past the rotation's catch-up sweeps, and then inserts a DEK wrapped
     * under the retired KEK, which becomes unreadable once every node restarts with
     * the new one. Reading the check after the insert closes it: if the check still
     * matches, the insert happened before the announcement, and the rotation's
     * catch-up sweep — which lists DEKs after announcing — sees it and re-wraps it.
     * If it does not match, the DEK is deleted before anything is sealed with it.
     */
    private void takeBackIfKekRetired(EncryptedDek inserted) throws SecretProviderException {
        String check;
        try {
            check = persistence.getMetaValue(KEK_CHECK_META_KEY);
        } catch (PersistenceException e) {
            check = null;
        }
        if (check == null || kekCheckOpens(check, kek)) {
            return;
        }
        try {
            persistence.deleteDekIfWrappedWith(inserted.getTenantId(), inserted.getGeneration(), inserted.getIv());
        } catch (PersistenceException e) {
            LOGGER.errorf(e, "[VAULT] Could not take back DEK generation %d of tenant '%s', wrapped under a retired KEK",
                    inserted.getGeneration(), sanitize(inserted.getTenantId()));
        }
        errorCounter.increment();
        throw new SecretProviderException("A KEK rotation ran while this node was creating a DEK for tenant '" + sanitize(inserted.getTenantId())
                + "'. The DEK was taken back before anything was sealed with it. Restart this node with the new master key.");
    }

    /**
     * Records the KEK check value on a deployment that has none, and reports a
     * master key that does not match the one recorded. Best-effort: a problem here
     * is logged, never fatal — the DEK paths report the same problem with the
     * recovery options when they meet it.
     */
    private void reconcileKekCheck() {
        try {
            String check = persistence.getMetaValue(KEK_CHECK_META_KEY);
            if (check == null) {
                // Recorded only when this KEK demonstrably is the vault's KEK. Pinning a
                // mistyped master key as the reference would make the correct one look
                // wrong at the next restart.
                List<EncryptedDek> deks = persistence.listAllDeks();
                if (deks.isEmpty() || deks.stream().anyMatch(dek -> opensWith(dek, kek))) {
                    persistence.setMetaValueIfAbsent(KEK_CHECK_META_KEY, kekCheckValue(kek));
                } else {
                    LOGGER.error("[VAULT] The configured EDDI_VAULT_MASTER_KEY opens none of the stored DEKs. Every secret operation will fail "
                            + "until the original master key is restored.");
                }
                return;
            }
            if (kekCheckOpens(check, kek)) {
                return;
            }
            byte[] fallback = fallbackKek;
            if (fallback != null && kekCheckOpens(check, fallback)) {
                // An interrupted legacy-salt rotation announced the new KEK — this node's
                // master key with the PENDING salt — and then stopped. That KEK is the
                // vault's KEK now, so new DEKs must be wrapped with it. The DEKs the
                // rotation did not reach are still under the PREVIOUS master key, which
                // this node does not have; they fail with a message that says to re-run
                // the rotation. The legacy-salt derivation kept as the fallback opens
                // nothing that exists in that scenario; it is kept only so a DEK some
                // replica wrapped under it before restarting still opens.
                this.fallbackKek = this.kek;
                this.kek = fallback;
                LOGGER.warn("[VAULT] Using the KEK of an unfinished KEK rotation. Re-run POST /secretstore/secrets/admin/rotate-kek with the "
                        + "same old and new master keys to complete it.");
                return;
            }
            if (persistence.listAllDeks().isEmpty()) {
                // No DEK exists anywhere, so no key the check could be protecting: nothing
                // is stranded by adopting this node's key. This is the "started once with
                // key X, restarted with key Y before storing anything" dev case.
                persistence.setMetaValue(KEK_CHECK_META_KEY, kekCheckValue(kek));
                // A checksum key left under the previous key (its tenants were all reset)
                // would otherwise fail every store() from here on.
                discardUnopenableChecksumKey();
                LOGGER.warn("[VAULT] The vault holds no DEKs; adopted the configured EDDI_VAULT_MASTER_KEY as its master key.");
                return;
            }
            LOGGER.error("[VAULT] The configured EDDI_VAULT_MASTER_KEY is not the vault's current master key (a KEK rotation has run since "
                    + "it was set, or it was mistyped). New DEKs will not be created on this node until it is restarted with the current key. "
                    + "If the previous master key is lost for good, POST /secretstore/secrets/admin/adopt-master-key?confirm=true adopts this "
                    + "one — see the Secrets Vault guide, 'Lost master key'.");
        } catch (PersistenceException e) {
            LOGGER.warn("[VAULT] Could not check the master key against the vault's KEK check value: " + e.getMessage());
        }
    }

    private static String kekCheckValue(byte[] candidateKek) {
        EnvelopeCrypto.EncryptionResult enc = EnvelopeCrypto.encrypt(KEK_CHECK_PLAINTEXT, candidateKek, KEK_CHECK_AAD);
        // The IV is Base64 and never contains a colon, so the first colon separates it
        // from the ciphertext.
        return enc.iv() + ":" + enc.ciphertext();
    }

    private static boolean kekCheckOpens(String checkValue, byte[] candidateKek) {
        int separator = checkValue.indexOf(':');
        if (separator <= 0) {
            return false;
        }
        try {
            return KEK_CHECK_PLAINTEXT.equals(
                    EnvelopeCrypto.decrypt(checkValue.substring(separator + 1), checkValue.substring(0, separator), candidateKek, KEK_CHECK_AAD));
        } catch (EnvelopeCrypto.CryptoException e) {
            return false;
        }
    }

    /**
     * The current launch mode. Package-private so a test can exercise the
     * production-vs-development branch of the master-key strength gate without
     * booting a container ({@link LaunchMode#current()} is static and not
     * mockable).
     */
    LaunchMode getLaunchMode() {
        return LaunchMode.current();
    }

    /** Meta key under which the sealed deployment checksum key is persisted. */
    private static final String CHECKSUM_KEY_META = "vault-checksum-key";

    /**
     * The deployment-wide keyed-checksum HMAC key, loaded (or created) on first
     * use.
     * <p>
     * It is a <b>random</b> key, generated once and persisted <b>wrapped by the
     * KEK</b> (like a DEK), never derived from the KEK. Wrapping — rather than
     * deriving — is what lets it survive KEK rotation: {@link #rotateKek} re-wraps
     * it with the new KEK just as it re-wraps the DEKs, so it unwraps to the same
     * value before and after rotation and every {@code h1:} checksum keeps
     * verifying. A KEK-<em>derived</em> key would change on rotation and turn a
     * legitimate same-value re-setup into a spurious "value does not match"
     * failure.
     * <p>
     * It is kept secret from a database-read attacker (the whole point of a keyed
     * checksum) precisely because it is stored KEK-wrapped, not in the clear like
     * the salt. Unlike a DEK-sealed key, wrapping touches no tenant DEK, so first
     * use does not create a default-tenant DEK as a side effect.
     */
    private byte[] checksumKey() {
        byte[] k = checksumKey;
        if (k != null) {
            return k;
        }
        synchronized (this) {
            if (checksumKey == null) {
                checksumKey = loadOrCreateChecksumKey();
            }
            return checksumKey;
        }
    }

    /**
     * Load the KEK-wrapped checksum key from the meta store, or create, wrap and
     * persist a fresh random one.
     * <p>
     * A new key is created ONLY when the store confirms none exists. Every
     * {@code h1:} checksum in the vault was written with the stored key, so
     * replacing it would make all of them unverifiable — permanently, because the
     * old key would be gone. A failed read (a transient database error) or a failed
     * unwrap of an existing key (a KEK mismatch) therefore propagates instead of
     * falling through to creation; nothing is cached, so the next use retries. The
     * create itself is an insert-if-absent, so racing creators on several nodes
     * converge on the one key that won the insert rather than the last writer
     * replacing a key another node has already used. There is no fallback key: a
     * checksum written under any other key would be unverifiable later, which is
     * the damage this method exists to prevent.
     */
    private byte[] loadOrCreateChecksumKey() {
        String stored = persistence.getMetaValue(CHECKSUM_KEY_META);
        if (stored != null) {
            return unwrapChecksumKey(stored);
        }
        // Wrapped under this node's KEK, so only while that is still the vault's KEK: a
        // replica a KEK rotation left on the retired master key would otherwise create
        // a key no restarted node can open (see KEK_CHECK_META_KEY).
        String check;
        try {
            check = persistence.getMetaValue(KEK_CHECK_META_KEY);
        } catch (DamagedMetadataException e) {
            check = ""; // Recorded, and opens with no key.
        }
        if (check != null && !kekCheckOpens(check, kek)) {
            throw new VaultGrantGuard.MasterKeyMismatchException(
                    "This node's EDDI_VAULT_MASTER_KEY is no longer the vault's master key — a KEK rotation has run. "
                            + "Restart this node with the new master key; the keyed-checksum key was not created.");
        }
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        String wrapped = wrapChecksumKey(raw, kek);
        String winner = persistence.setMetaValueIfAbsent(CHECKSUM_KEY_META, wrapped);
        if (winner == null) {
            // A store that keeps no metadata cannot hold the key durably. A key that
            // lived only for this process would make every h1: checksum it wrote
            // unverifiable after the next restart, so refuse rather than write one.
            throw new PersistenceException("The secret store does not keep the vault metadata it was given, so the keyed-checksum key cannot be "
                    + "persisted; refusing to write a checksum no restart could verify");
        }
        if (winner.equals(wrapped)) {
            takeBackChecksumKeyIfKekRetired(wrapped);
        }
        return unwrapChecksumKey(winner);
    }

    /**
     * Checks the KEK again <em>after</em> this node inserted the checksum key, and
     * takes the key back if a KEK rotation announced a new KEK in between — the
     * checksum-key twin of {@link #takeBackIfKekRetired}.
     * <p>
     * The check before the insert leaves the same window as for a DEK: a node on
     * the old master key reads the old check value, stalls past
     * {@link #rotateKek}'s final read of the checksum key, and then inserts a key
     * wrapped under the retired KEK, which no node restarted with the new master
     * key can open — every later store would fail. If the check still matches here,
     * the insert preceded the announcement, and the rotation's last step, which
     * re-reads the checksum key after announcing, re-wraps it. If it does not, the
     * key is deleted — only while it is still the value this node wrote, so a key
     * the rotation has already re-wrapped is kept — before anything is computed
     * with it.
     */
    private void takeBackChecksumKeyIfKekRetired(String inserted) {
        String check;
        try {
            check = persistence.getMetaValue(KEK_CHECK_META_KEY);
        } catch (PersistenceException e) {
            check = null;
        }
        if (check == null || kekCheckOpens(check, kek)) {
            return;
        }
        try {
            persistence.deleteMetaValueIfEquals(CHECKSUM_KEY_META, inserted);
        } catch (PersistenceException e) {
            LOGGER.error("[VAULT] Could not take back the keyed-checksum key, wrapped under a retired KEK", e);
        }
        errorCounter.increment();
        throw new VaultGrantGuard.MasterKeyMismatchException(
                "A KEK rotation ran while this node was creating the keyed-checksum key. The key was taken back "
                        + "before any checksum was computed with it. Restart this node with the new master key.");
    }

    /**
     * {@code iv|ciphertext} (both base64) of the checksum key wrapped by
     * {@code wrapKek}.
     */
    private static String wrapChecksumKey(byte[] rawKey, byte[] wrapKek) {
        EnvelopeCrypto.EncryptionResult enc = EnvelopeCrypto.encryptDek(rawKey, wrapKek);
        return enc.iv() + "|" + enc.ciphertext();
    }

    /**
     * Unwraps with this node's KEK — or, after an interrupted legacy-salt rotation,
     * with the KEK derived from the pending salt, exactly as {@link #unwrap} does
     * for a DEK.
     */
    private byte[] unwrapChecksumKey(String serialized) {
        byte[] fallback = fallbackKek;
        return unwrapChecksumKeyWithAny(serialized, fallback == null ? List.of(kek) : List.of(kek, fallback));
    }

    /**
     * The checksum key opened with the first of {@code candidates} that opens it.
     *
     * @throws EnvelopeCrypto.CryptoException
     *             if none does, or the stored value is malformed
     */
    private static byte[] unwrapChecksumKeyWithAny(String serialized, List<byte[]> candidates) {
        EnvelopeCrypto.CryptoException failure = new EnvelopeCrypto.CryptoException("No KEK to open the checksum key with");
        for (byte[] candidate : candidates) {
            try {
                return unwrapChecksumKeyWith(serialized, candidate);
            } catch (EnvelopeCrypto.CryptoException e) {
                failure = e;
            }
        }
        throw failure;
    }

    /**
     * Whether the checksum key this node holds is the one stored now. False on a
     * node that was not restarted after that key, or the master key, was replaced.
     */
    private boolean holdsStoredChecksumKey() {
        try {
            String stored = persistence.getMetaValue(CHECKSUM_KEY_META);
            return stored != null && MessageDigest.isEqual(unwrapChecksumKey(stored), checksumKey());
        } catch (EnvelopeCrypto.CryptoException | DamagedMetadataException e) {
            return false;
        }
    }

    private static boolean checksumKeyOpens(String serialized, byte[] candidateKek) {
        try {
            unwrapChecksumKeyWith(serialized, candidateKek);
            return true;
        } catch (EnvelopeCrypto.CryptoException e) {
            return false;
        }
    }

    /**
     * Deletes a stored checksum key this node's KEK cannot open — only for the two
     * paths that establish this node's key as the vault's key after the previous
     * one is gone ({@link #adoptCurrentMasterKey} and an empty vault at startup).
     *
     * @return whether a key was discarded
     */
    private boolean discardUnopenableChecksumKey() {
        String stored;
        try {
            stored = persistence.getMetaValue(CHECKSUM_KEY_META);
        } catch (DamagedMetadataException e) {
            stored = ""; // Opens with no key.
        }
        if (stored == null || checksumKeyOpens(stored, kek)) {
            return false;
        }
        grantGuard.closeBeforeKeyReplaced(); // If it fails, the key is still the old one and a retry starts over.
        persistence.deleteMetaValue(CHECKSUM_KEY_META);
        this.checksumKey = null;
        LOGGER.warn("[VAULT] The keyed-checksum key was wrapped under a master key that is no longer the vault's; it was discarded and "
                + "will be re-created on the next store. Checksums written under it no longer verify.");
        return true;
    }

    /**
     * As {@link #unwrapChecksumKey} but with an explicit KEK — used during KEK
     * rotation.
     */
    private static byte[] unwrapChecksumKeyWith(String serialized, byte[] kekToUse) {
        String[] parts = serialized.split("\\|", 2);
        if (parts.length != 2) {
            throw new EnvelopeCrypto.CryptoException("Malformed persisted checksum key");
        }
        return EnvelopeCrypto.decryptDek(parts[1], parts[0], kekToUse);
    }

    /**
     * The GCM AAD that binds a secret's ciphertext to the row it belongs to:
     * {@code tenantId|keyName|dekId}. All three are stored on the row and so are
     * reconstructable at decrypt time, and none of them can change without a
     * re-seal (a grant edit touches neither), so binding them cannot break a later
     * legitimate read. The grant list is deliberately NOT bound —
     * {@code updateGrant} rewrites it without re-encrypting, so binding it would
     * make every post-grant-edit read fail.
     */
    private static byte[] secretAad(String tenantId, String keyName, String dekId) {
        return (tenantId + "|" + keyName + "|" + dekId).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** A decrypted secret and whether it only opened through the legacy path. */
    private record Opened(String plaintext, boolean legacy) {
    }

    /**
     * Decrypt a stored secret, verifying the row-identity AAD, and falling back to
     * a no-AAD decrypt for rows written before AAD binding existed, saying which
     * path opened the row.
     * <p>
     * GCM authenticates or fails, so a legacy (no-AAD) row cannot be read with the
     * AAD and vice versa; trying the AAD first and the legacy form only on failure
     * lets both coexist without a schema flag. A tampered row — ciphertext swapped
     * from another key — fails both and surfaces as a decryption failure, which is
     * the intended outcome.
     */
    private Opened openSecret(EncryptedSecret secret, byte[] dek) {
        byte[] aad = secretAad(secret.getTenantId(), secret.getKeyName(), secret.getDekId());
        try {
            return new Opened(EnvelopeCrypto.decrypt(secret.getEncryptedValue(), secret.getIv(), dek, aad), false);
        } catch (EnvelopeCrypto.CryptoException withAadFailed) {
            // Legacy row written before AAD binding — retry without AAD. If this also
            // fails, the original (AAD) failure is the more informative one to surface.
            String opened;
            try {
                opened = EnvelopeCrypto.decrypt(secret.getEncryptedValue(), secret.getIv(), dek);
            } catch (EnvelopeCrypto.CryptoException legacyFailed) {
                throw withAadFailed;
            }
            requireUnboundAccepted("secret " + secret.getTenantId() + "/" + secret.getKeyName(), withAadFailed);
            return new Opened(opened, true);
        }
    }

    /**
     * Counts an open through the unbound fallback, or refuses it — by the
     * operator's setting, or because a pass has found no such value left
     * ({@link VaultUnboundRetirement}) — by rethrowing the bound failure, so the
     * value fails exactly as a tampered one does.
     */
    private void requireUnboundAccepted(String what, EnvelopeCrypto.CryptoException boundFailure) {
        if (legacyUnboundOpenedCounter != null) {
            legacyUnboundOpenedCounter.increment();
        }
        if (!unboundRetirement.accepts()) {
            LOGGER.errorf("[VAULT] Refused to open %s: it is sealed without row binding (no AAD), and %s. If it is data of yours — a "
                    + "restored copy from before the binding, say — set eddi.vault.accept-unbound-legacy-data=true and restart: the "
                    + "start re-seals it, and the setting can be removed again afterwards.", sanitize(what),
                    unboundRetirement.explicitSetting().isPresent()
                            ? "eddi.vault.accept-unbound-legacy-data=false"
                            : "this vault stopped opening such values after a pass found none left");
            throw boundFailure;
        }
    }

    /**
     * Rows already announced as legacy-sealed, as {@code tenant/key}, so each is
     * logged once per node rather than on every read.
     */
    private final Set<String> legacySealingLogged = ConcurrentHashMap.newKeySet();

    /**
     * Re-seals a row that opened only without AAD, bound to its row identity, so
     * the legacy fallback retires itself (L10 of the 2026-10-17 security review).
     * <p>
     * <b>Why on read.</b> The fallback exists for rows written before AAD binding;
     * while one exists, the ciphertexts of two such rows can be swapped by anyone
     * with database write access and each still decrypts. A DEK rotation re-seals
     * every row bound, but a deployment that never rotates kept the fallback
     * forever. Re-sealing the first time a row is read closes it for every row in
     * use without an operator action.
     * <p>
     * <b>Concurrency.</b> Same value, same DEK generation, so the plaintext the
     * caller gets is unaffected either way. The write is guarded on the IV the row
     * was read with ({@link ISecretPersistence#resealSecretInPlace}): a concurrent
     * {@code store} draws a fresh IV and wins, a concurrent DEK rotation moves the
     * row to a new generation and IV and wins, and two nodes re-sealing at once
     * leave one bound row. A lost guard, an unsupported store or a failure only
     * leaves the row on the legacy path, where the next read or rotation retries —
     * resolution never fails because of this.
     */
    /**
     * @return the keyed checksum the row was given when this read re-sealed it and
     *         upgraded a legacy checksum; {@code null} when the row's checksum is
     *         unchanged (already keyed, absent, or the write did not land)
     */
    private String retireLegacySealing(EncryptedSecret secret, byte[] dek, String plaintext) {
        String id = secret.getTenantId() + "/" + secret.getKeyName();
        try {
            EnvelopeCrypto.EncryptionResult bound = EnvelopeCrypto.encrypt(plaintext, dek,
                    secretAad(secret.getTenantId(), secret.getKeyName(), secret.getDekId()));
            // A row this old usually carries a bare SHA-256 checksum too: an offline
            // guessing oracle for anyone who can read the row or a backup. The
            // plaintext was just authenticated, so the same guarded write replaces it
            // with the keyed form, as a DEK rotation does. Null leaves it as it is.
            String keyedChecksum = secret.getChecksum() != null && !secret.getChecksum().startsWith(VaultChecksum.KEYED_PREFIX)
                    ? VaultChecksum.compute(checksumKey(), secret.getTenantId(), plaintext)
                    : null;
            boolean written = persistence.resealSecretInPlace(secret.getTenantId(), secret.getKeyName(), secret.getDekId(), secret.getIv(),
                    bound.ciphertext(), bound.iv(), keyedChecksum);
            if (legacySealingLogged.add(id)) {
                if (written) {
                    LOGGER.infof("[VAULT] Secret '%s' was sealed before row binding (no AAD); re-sealed it bound on read.", sanitize(id));
                } else {
                    LOGGER.infof("[VAULT] Secret '%s' was sealed before row binding (no AAD) and was not re-sealed on read (changed "
                            + "concurrently, or the store does not support it); POST /secretstore/secrets/{tenantId}/rotate-dek "
                            + "re-seals every such row.", sanitize(id));
                }
            }
            return written ? keyedChecksum : null;
        } catch (RuntimeException e) {
            // PersistenceException, CryptoException, or an unchecked error a store did
            // not wrap (a driver or pool exception): the write-back is best effort and
            // the plaintext is already in hand, so none of them may fail the read.
            if (legacySealingLogged.add(id)) {
                LOGGER.warnf("[VAULT] Secret '%s' was sealed before row binding (no AAD) and could not be re-sealed on read: %s. "
                        + "POST /secretstore/secrets/{tenantId}/rotate-dek re-seals every such row.", sanitize(id), sanitize(e.getMessage()));
            }
            return null;
        }
    }

    private void ensureAvailable() throws SecretProviderException {
        if (!available) {
            throw new SecretProviderException("Secrets Vault is not available. Set EDDI_VAULT_MASTER_KEY environment variable.");
        }
    }
}
