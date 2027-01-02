/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.cluster.events.IClusterEventBus;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.secrets.model.ReferenceScanner;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Resolves vault references in parameter maps and strings. Supports both the
 * <b>short form</b> ({@code ${vault:keyName}}) and <b>full form</b>
 * ({@code ${vault:tenantId/keyName}}).
 * <p>
 * This is the central integration point between the vault and the execution
 * workflow. It is called <b>after</b> Qute template processing and
 * <b>before</b> the final API call (late-binding resolution).
 * <p>
 * <b>Access model:</b> every resolution names a {@link SecretAccess}, on whose
 * behalf the value is handed out, and the secret's agent grant
 * ({@code SecretMetadata.allowedAgents}) is checked against it here, on every
 * resolution, before the cache is consulted. The deploy-time gate
 * ({@link VaultGrantGate}) still runs and still reports a misconfiguration
 * before an agent serves traffic; this check is what makes the grant hold on a
 * cluster, where a deployment can pass the gate on one node after a grant was
 * written on another, or be made with {@code autoDeploy=false} where no shared
 * record names it (#1179). Follows {@code eddi.vault.grant-enforcement}:
 * {@code enforce} refuses, {@code warn} logs once per secret and asker and
 * resolves, {@code off} does not read the grant.
 * <p>
 * Includes two Caffeine caches with the same TTL: the plaintext, and the grant.
 * Both are keyed on the secret alone. The grant is checked for the asking
 * access on every resolution, so a value cached for one agent is never handed
 * to another the grant leaves out. Each entry carries the revision (the row's
 * checksum) it was read with, and under {@code enforce} a cached value is
 * released only on a grant of the same revision, so a value and a grant cached
 * at different times are never paired (see {@code resolveHit}). Both are
 * invalidated by {@link #invalidateCache(SecretReference)}, which every value
 * and grant write calls and which reaches the other nodes of a cluster. Failed
 * resolutions (not-found, provider errors) are <b>never cached</b> so that
 * newly created secrets resolve immediately.
 * <p>
 * Callers that keep a client built from resolved values in a cache of their own
 * (models, embedding stores, MCP and A2A clients, connection credentials) call
 * {@link #requireGranted} before their own lookup, for the same reason.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class SecretResolver {

    private static final Logger LOGGER = Logger.getLogger(SecretResolver.class);
    /**
     * The linear-time finder, not {@code SecretReference.compiledPattern()}: the
     * regex's {@code find()} rescans the rest of a value at every unterminated
     * opener, and these values are editor-written parameters.
     */
    private static final ReferenceScanner VAULT_REFERENCES = SecretReference.scanner();

    private final ISecretProvider secretProvider;
    private final MeterRegistry meterRegistry;
    private final int cacheTtlMinutes;
    private final int cacheMaxSize;

    private final VaultGrantGate.Mode grantEnforcement;

    private Cache<String, CachedValue> cache;

    /**
     * The grant of each secret, canonicalised ({@code ["*"]} for open). Separate
     * from the plaintext so {@link #requireGranted} can answer a caller whose own
     * cache holds the built client, without decrypting anything.
     */
    private Cache<String, CachedGrant> grantCache;

    /**
     * A cached plaintext and the revision it was read from: the checksum of the
     * very record it was decrypted from, read with it in one read of that record
     * ({@link #resolveRecord}), in every mode and for every access. So a cached
     * value is always paired with the revision, and the grant, of its own record.
     * {@code bound} is {@code false} only for an entry whose revision is unknown,
     * which is read again on its next hit.
     */
    private record CachedValue(String value, boolean bound, String revision) {
    }

    /**
     * A cached grant and the revision (the row's checksum) it was read with. A
     * grant-only edit keeps the checksum, so a value cached before it stays paired
     * with the grant read after it. {@code publishedAt} is the value
     * {@link #grantPublishes} took when the entry was cached (see
     * {@link #publishGrant}); {@code 0} for one that is never cached.
     */
    private record CachedGrant(List<String> agents, String revision, long publishedAt) {
    }

    /**
     * Counts the grant entries this node has cached. A read samples it as it
     * starts, so when it publishes it can tell an entry cached before it started
     * (an older observation, which it replaces) from one cached while it ran (an
     * overlapping read, whose order against this one is unknown); see
     * {@link #publishGrant}.
     */
    private final AtomicLong grantPublishes = new AtomicLong();

    /**
     * The {@code warn}-mode log lines already written, one per secret and asker, so
     * a turn loop does not repeat the same line on every resolution.
     */
    private Cache<String, Boolean> grantWarnings;

    /**
     * Bumped by every invalidation, so a resolution that was in flight across one
     * can tell that the value it read may be stale; see {@code resolveReference}.
     */
    private final AtomicLong invalidations = new AtomicLong();

    /**
     * Per-secret generations for binding a grant check to the value it releases
     * (see {@code resolveReference}): bumped by an invalidation of a secret that
     * hashes to the stripe, and all of them at once (through
     * {@link #allInvalidations}) by a full invalidation. Striped rather than per
     * key, so it is bounded; a collision costs only a retry. The global
     * {@link #invalidations} would make every resolution retry during a bulk grant
     * edit of unrelated secrets.
     */
    private final AtomicLongArray keyInvalidations = new AtomicLongArray(64);

    /**
     * The invalidations of {@link #keyInvalidations} that have finished evicting.
     * An invalidation bumps its started count before it evicts and its finished
     * count after, so while the two differ the caches are part-way through it: the
     * value may be gone while the old grant is still cached. A resolution waits
     * that out rather than pair the old grant with the new value.
     */
    private final AtomicLongArray keyInvalidationsFinished = new AtomicLongArray(64);

    /** Bumped by {@link #invalidateAllLocal}; see {@link #keyInvalidations}. */
    private final AtomicLong allInvalidations = new AtomicLong();

    /** The finished half of {@link #allInvalidations}. */
    private final AtomicLong allInvalidationsFinished = new AtomicLong();

    /**
     * The generation of {@code cacheKey}: changes whenever an invalidation covering
     * it starts.
     */
    private long generationOf(String cacheKey) {
        return allInvalidations.get() + keyInvalidations.get(stripeOf(cacheKey));
    }

    /**
     * Whether every invalidation covering {@code cacheKey} that started up to
     * {@code generation} has finished evicting. Started counts never trail finished
     * ones, so the sums are equal exactly when both pairs are.
     */
    private boolean settled(String cacheKey, long generation) {
        return allInvalidationsFinished.get() + keyInvalidationsFinished.get(stripeOf(cacheKey)) == generation;
    }

    /**
     * How long a resolution waits for an invalidation in progress to finish
     * evicting.
     */
    static final long INVALIDATION_WAIT_NANOS = 1_000_000_000L;

    /**
     * The generation of {@code cacheKey} once no invalidation of it is part-way
     * through, or {@code -1} when one is still evicting after
     * {@link #INVALIDATION_WAIT_NANOS}. The window is two cache evictions long.
     */
    private long settledGenerationOf(String cacheKey) {
        long deadline = System.nanoTime() + INVALIDATION_WAIT_NANOS;
        while (true) {
            long generation = generationOf(cacheKey);
            Runnable sampled = generationSampledHook;
            if (sampled != null) {
                sampled.run();
            }
            if (settled(cacheKey, generation)) {
                return generation;
            }
            Runnable hook = awaitingInvalidationHook;
            if (hook != null) {
                hook.run();
            }
            if (System.nanoTime() - deadline > 0) {
                return -1;
            }
            LockSupport.parkNanos(50_000);
        }
    }

    private void startInvalidationOf(String cacheKey) {
        keyInvalidations.incrementAndGet(stripeOf(cacheKey));
    }

    private void finishInvalidationOf(String cacheKey) {
        keyInvalidationsFinished.incrementAndGet(stripeOf(cacheKey));
    }

    /**
     * Test seam: runs inside an invalidation, after its start and (for a value
     * invalidation) after the value's eviction but before the grant's, so a test
     * can resolve while the caches are part-way through it. Never set in
     * production.
     */
    volatile Runnable invalidationStartedHook;

    /**
     * Test seam: runs each time a resolution finds an invalidation of its secret in
     * progress and waits for it, so a test can prove the overlap. Never set in
     * production.
     */
    volatile Runnable awaitingInvalidationHook;

    /**
     * Test seam: runs between sampling a secret's generation and comparing it with
     * the finished count, so a test can start an invalidation exactly there. Never
     * set in production.
     */
    volatile Runnable generationSampledHook;

    /**
     * Test seam: runs in {@link #resolveRecord} after the value and its record were
     * read and checked and before the value is cached, so a test can let another
     * resolution publish a newer revision first. Never set in production.
     */
    volatile Runnable valueCheckedHook;

    private void invalidationStarted() {
        Runnable hook = invalidationStartedHook;
        if (hook != null) {
            hook.run();
        }
    }

    private int stripeOf(String cacheKey) {
        return Math.floorMod(cacheKey.hashCode(), keyInvalidations.length());
    }

    /**
     * Listeners notified when cached secrets are invalidated. Used by downstream
     * caches (e.g., ChatModelRegistry) to evict stale model instances that were
     * built with old API keys. Receives the specific {@link SecretReference} that
     * changed, or {@code null} when all secrets are invalidated (e.g., DEK/KEK
     * rotation). Thread-safe via CopyOnWriteArrayList.
     */
    private final List<Consumer<SecretReference>> invalidationListeners = new CopyOnWriteArrayList<>();

    /**
     * Cluster mode: tells the other nodes that a secret rotated here, so they drop
     * their cached plaintext and every model built with it. A no-op on a single
     * node. Field-injected so the tests that build this class with {@code new} keep
     * working; null there.
     */
    @Inject
    IClusterEventBus clusterEvents;

    /**
     * Told every plaintext handed out, so log records can be scrubbed of it by
     * value. Field-injected for the same reason as {@link #clusterEvents}.
     */
    @Inject
    ResolvedCredentials resolvedCredentials;

    // ─── Metrics ───
    private Counter cacheHitCounter;
    private Counter cacheMissCounter;
    private Counter resolveErrorCounter;
    private Counter grantRefusalCounter;
    private Timer resolveTimer;

    @Inject
    public SecretResolver(ISecretProvider secretProvider, MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.vault.cache-ttl-minutes", defaultValue = "5") int cacheTtlMinutes,
            @ConfigProperty(name = "eddi.vault.cache-max-size", defaultValue = "1000") int cacheMaxSize,
            @ConfigProperty(name = "eddi.vault.grant-enforcement", defaultValue = VaultGrantGate.DEFAULT_MODE_NAME) String grantEnforcement) {
        this.secretProvider = secretProvider;
        this.meterRegistry = meterRegistry;
        this.cacheTtlMinutes = cacheTtlMinutes;
        this.cacheMaxSize = cacheMaxSize;
        // Parsed here, strictly, as the deploy gate does: a typo must fail startup,
        // not quietly turn the check off.
        this.grantEnforcement = VaultGrantGate.Mode.parseStrict(grantEnforcement);
    }

    /** With the shipped grant enforcement ({@code enforce}). */
    public SecretResolver(ISecretProvider secretProvider, MeterRegistry meterRegistry, int cacheTtlMinutes, int cacheMaxSize) {
        this(secretProvider, meterRegistry, cacheTtlMinutes, cacheMaxSize, VaultGrantGate.DEFAULT_MODE_NAME);
    }

    /**
     * Builds the caches and metrics. Public so that the tests of a collaborator can
     * build a real resolver, grant checks included, with {@code new}.
     */
    @PostConstruct
    public void init() {
        this.cache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(cacheTtlMinutes)).maximumSize(cacheMaxSize).build();
        this.grantCache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(cacheTtlMinutes)).maximumSize(cacheMaxSize).build();
        this.grantWarnings = Caffeine.newBuilder().expireAfterWrite(Duration.ofHours(1)).maximumSize(cacheMaxSize).build();

        this.cacheHitCounter = meterRegistry.counter("eddi.vault.cache.hits");
        this.cacheMissCounter = meterRegistry.counter("eddi.vault.cache.misses");
        this.resolveErrorCounter = meterRegistry.counter("eddi.vault.resolve.errors");
        this.grantRefusalCounter = meterRegistry.counter("eddi.vault.grant.refusals");
        this.resolveTimer = meterRegistry.timer("eddi.vault.resolve.time");

        if (clusterEvents != null) {
            clusterEvents.subscribe(ClusterEvent.SECRET_CHANGED, event -> {
                if (Boolean.TRUE.equals(event.get("all"))) {
                    invalidateAllLocal();
                } else if (event.getString("tenantId") != null && event.getString("keyName") != null) {
                    var reference = new SecretReference(event.getString("tenantId"), event.getString("keyName"));
                    if (Boolean.TRUE.equals(event.get(GRANT_ONLY))) {
                        invalidateGrantLocal(reference);
                    } else {
                        invalidateLocal(reference);
                        if (Boolean.TRUE.equals(event.get(DELETED))) {
                            ResolvedCredentials.forget(resolvedCredentials, ResolvedCredentials.ownerOf(reference));
                        }
                    }
                }
            });
            clusterEvents.onResync(this::invalidateAllLocal);
        }

        if (secretProvider.isAvailable()) {
            LOGGER.infof("SecretResolver initialized (cache TTL=%dmin, maxSize=%d)", cacheTtlMinutes, cacheMaxSize);
        } else {
            LOGGER.info("SecretResolver initialized in passthrough mode (vault not configured)");
        }
    }

    /**
     * Resolve all vault references in a parameter map. Values not containing vault
     * references pass through unchanged.
     * <p>
     * If the vault is not available, all values pass through unchanged (backward
     * compatibility with plaintext configs).
     *
     * @param params
     *            the parameter map (may contain ${vault:...} values)
     * @param access
     *            on whose behalf the values are resolved; see {@link SecretAccess}
     * @return a new map with vault references replaced by plaintext values
     * @throws SecretNotGrantedException
     *             when a referenced secret's grant does not admit {@code access}
     *             (under {@code eddi.vault.grant-enforcement=enforce})
     */
    public Map<String, String> resolveSecrets(Map<String, String> params, SecretAccess access) {
        if (params == null || params.isEmpty()) {
            return params;
        }

        if (!secretProvider.isAvailable()) {
            return params; // Passthrough — vault not configured
        }

        var resolved = new HashMap<>(params);
        resolved.replaceAll((key, value) -> resolveValue(value, access));
        return resolved;
    }

    /**
     * Fail closed on a vault reference that survived resolution.
     * <p>
     * {@link #resolveSecrets} leaves a reference it cannot resolve in place (the
     * secret does not exist, the provider failed, or the vault is not configured at
     * all). For a parameter map about to configure an outbound client — an LLM,
     * embedding model or vector store — that means the literal
     * {@code ${vault:name}} is sent to the provider as the credential, and the
     * failure surfaces as the provider's "invalid API key" instead of EDDI's own,
     * actionable reason. Call this on the RESOLVED map before building the client.
     * <p>
     * The message names the parameter and the reference, never a value: a reference
     * is a name, not a secret.
     *
     * @param resolvedParams
     *            the output of {@link #resolveSecrets}
     * @param usedFor
     *            what the parameters configure, for the message (e.g.
     *            {@code "embedding model 'openai'"})
     * @return {@code resolvedParams}, for chaining
     * @throws UnresolvedSecretReferenceException
     *             when any value still carries a vault reference
     */
    public static Map<String, String> requireResolved(Map<String, String> resolvedParams, String usedFor) {
        if (resolvedParams == null) {
            return null;
        }
        for (var entry : resolvedParams.entrySet()) {
            if (SecretReference.isVaultReference(entry.getValue())) {
                ReferenceScanner.Match match = VAULT_REFERENCES.findFirst(entry.getValue());
                String reference = match != null ? match.text() : "a vault reference";
                throw new UnresolvedSecretReferenceException(String.format(
                        "Parameter '%s' of %s references %s, which could not be resolved — the secret does not exist, the vault "
                                + "failed, or the vault is not configured (EDDI_VAULT_MASTER_KEY). Refusing to send the "
                                + "unresolved reference to the provider.",
                        entry.getKey(), usedFor, SecretReference.describe(reference)));
            }
        }
        return resolvedParams;
    }

    /**
     * A vault reference is still present after resolution. See
     * {@link #requireResolved}.
     */
    public static class UnresolvedSecretReferenceException extends IllegalStateException {
        public UnresolvedSecretReferenceException(String message) {
            super(message);
        }
    }

    /**
     * Why {@link #resolveValue} left a reference in place. Only
     * {@link #PROVIDER_FAILED} can be the server's fault; the others are fixed in
     * the configuration or the vault.
     */
    public enum UnresolvedReason {
        /** No vault is configured ({@code EDDI_VAULT_MASTER_KEY} unset). */
        VAULT_NOT_CONFIGURED,
        /** The name is in an EDDI-internal namespace no configuration may read. */
        RESERVED,
        /** No secret of that name exists in the tenant the reference names. */
        NOT_FOUND,
        /** The secret exists, or may, but the vault could not be read. */
        PROVIDER_FAILED
    }

    /**
     * Why {@code reference} did not resolve, for an error message and for telling a
     * configuration error from a vault outage. Reads the secret's metadata only,
     * never its value, and only on the failure path. A secret that exists now
     * counts as {@link UnresolvedReason#PROVIDER_FAILED}: either the vault could
     * not decrypt it, or it was created since — neither is the configuration's
     * fault.
     */
    public UnresolvedReason diagnoseUnresolved(SecretReference reference) {
        if (!secretProvider.isAvailable()) {
            return UnresolvedReason.VAULT_NOT_CONFIGURED;
        }
        if (SecretReference.isReservedKeyName(reference.keyName())) {
            return UnresolvedReason.RESERVED;
        }
        try {
            secretProvider.getMetadata(reference);
            return UnresolvedReason.PROVIDER_FAILED;
        } catch (ISecretProvider.SecretNotFoundException e) {
            return UnresolvedReason.NOT_FOUND;
        } catch (ISecretProvider.SecretProviderException | RuntimeException e) {
            return UnresolvedReason.PROVIDER_FAILED;
        }
    }

    /**
     * The exception for a request that would carry an unresolved vault reference: a
     * {@link MisconfiguredVaultReferenceException} when {@code reason} says the
     * configuration (or the vault's contents) is at fault, a plain
     * {@link IllegalArgumentException} otherwise — a vault outage is not a
     * misconfiguration, and must not be reported as one. The message names the
     * reference and the tenant it was looked up in, never a value.
     *
     * @param location
     *            where the reference sits, e.g. {@code "header 'X-Api-Key'"}
     * @param reference
     *            the reference as written
     * @param reason
     *            from {@link #diagnoseUnresolved}; {@code null} when unknown
     */
    public static IllegalArgumentException unresolvedReferenceFailure(String location, String reference, UnresolvedReason reason) {
        String prefix = location + " references " + SecretReference.describe(reference) + ", which could not be resolved";
        String suffix = ". Refusing to send the unresolved reference.";
        if (reason == null) {
            return new IllegalArgumentException(prefix
                    + " — the secret does not exist, the vault failed, or the vault is not configured (EDDI_VAULT_MASTER_KEY)" + suffix);
        }
        String message = prefix + switch (reason) {
            case VAULT_NOT_CONFIGURED -> ": the vault is not configured (set EDDI_VAULT_MASTER_KEY)";
            case RESERVED -> ": the name is reserved for EDDI-internal keys and cannot be referenced from a configuration";
            case NOT_FOUND -> notFoundExplanation(reference);
            case PROVIDER_FAILED -> ": the vault could not read it (see the server log)";
        } + suffix;
        return reason == UnresolvedReason.PROVIDER_FAILED ? new IllegalArgumentException(message) : new MisconfiguredVaultReferenceException(message);
    }

    private static String notFoundExplanation(String reference) {
        ReferenceScanner.Match match = VAULT_REFERENCES.findFirst(reference);
        if (match == null) {
            return ": no such secret exists";
        }
        SecretReference ref = SecretReference.of(match);
        String explanation = ": no secret named '" + ref.keyName() + "' exists in tenant '" + ref.tenantId() + "'";
        if (match.tenant() == null) {
            explanation += ". A reference without a tenant always looks in tenant '" + SecretReference.DEFAULT_TENANT
                    + "'; for a secret stored in another tenant write ${vault:<tenant>/" + ref.keyName() + "}";
        }
        return explanation;
    }

    /**
     * A vault reference in a configuration that cannot be resolved because of the
     * configuration or the vault's contents — no such secret in the tenant looked
     * up, a reserved name, or no vault at all — rather than because the vault
     * failed. An {@link IllegalArgumentException}, as the unmarked refusal it
     * replaces was. See {@link #unresolvedReferenceFailure}.
     */
    public static class MisconfiguredVaultReferenceException extends IllegalArgumentException implements AgentConfigurationRefusal {
        public MisconfiguredVaultReferenceException(String message) {
            super(message);
        }

        public MisconfiguredVaultReferenceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Resolve vault references in a single string value. Supports both the short
     * form ({@code ${vault:keyName}}) and full form
     * ({@code ${vault:tenantId/keyName}}), and multiple references within the same
     * string.
     * <p>
     * If the vault is not available, the value passes through unchanged.
     * <p>
     * <b>Caching strategy:</b> Only successful resolutions are cached. Failed
     * resolutions (secret not found or provider error) are <b>never cached</b>,
     * ensuring that newly created secrets resolve immediately without waiting for
     * cache expiry.
     *
     * @param value
     *            the value that may contain ${vault:...} references
     * @param access
     *            on whose behalf the value is resolved; see {@link SecretAccess}.
     *            {@code null} is read as an agent whose id is unknown, which fails
     *            closed
     * @return the value with vault references replaced by plaintext
     * @throws SecretNotGrantedException
     *             when a referenced secret's grant does not admit {@code access}
     *             (under {@code eddi.vault.grant-enforcement=enforce});
     *             {@link SecretChangingException} when the secret kept changing
     *             while its grant was to be bound to the value read (transient)
     */
    public String resolveValue(String value, SecretAccess access) {
        if (value == null || !SecretReference.isVaultReference(value)) {
            return value;
        }

        if (!secretProvider.isAvailable()) {
            return value; // Passthrough
        }

        SecretAccess asking = access != null ? access : SecretAccess.agent(null);
        return VAULT_REFERENCES.replaceAll(value, match -> {
            String resolved = resolveReference(match, asking);
            if (!resolved.equals(match.text())) {
                rememberForLogs(SecretReference.of(match), resolved);
            }
            return resolved;
        });
    }

    /**
     * So log records can be scrubbed of {@code plaintext}: a secret a configuration
     * references everywhere, a user's own (auto-vaulted from a
     * {@code scope: "secret"} property) in that conversation's records only.
     */
    private void rememberForLogs(SecretReference ref, String plaintext) {
        if (AutoVaultedSecrets.isReservedName(ref.keyName())) {
            ResolvedCredentials.rememberForTurn(resolvedCredentials, plaintext, ResolvedCredentials.ownerOf(ref));
        } else {
            ResolvedCredentials.rememberConfigured(resolvedCredentials, plaintext, ResolvedCredentials.ownerOf(ref));
        }
    }

    /**
     * The plaintext for one reference found by {@link #resolveValue}, or the
     * reference itself when it may not or cannot be resolved.
     */
    private String resolveReference(ReferenceScanner.Match match, SecretAccess access) {
        String fullMatch = match.text();
        SecretReference ref = SecretReference.of(match);

        // Refuse EDDI-internal namespaces (e.g. agents' Ed25519 signing keys).
        // These are granted to the agent itself, so the deploy-time grant check
        // would pass a config that referenced one — but the only legitimate reader
        // goes through ISecretProvider directly, never through this resolver. Left
        // in place unresolved (never sent as a credential) and logged, so an LLM
        // parameter carrying one fails closed via requireResolved().
        if (SecretReference.isReservedKeyName(ref.keyName())) {
            LOGGER.warnf("Refusing to resolve reserved vault reference %s via a configuration/template — this namespace is "
                    + "readable only by the internal service that owns it", sanitize(fullMatch));
            resolveErrorCounter.increment();
            return fullMatch;
        }

        // The grant and the value are bound to one state of the vault: the generation
        // is sampled before the grant is checked, and a value read after an
        // invalidation moved it is not returned on the strength of that check — the
        // grant may have changed in between and admit only the new value's readers
        // (#1179). The resolution is retried against the new state; a vault that
        // keeps changing under it is refused rather than raced. Only an invalidation
        // of this secret counts; a resolution that reads no grant has none to bind.
        if (grantEnforcement == VaultGrantGate.Mode.OFF || !access.checksGrant()) {
            return resolveOnce(ref, fullMatch, access);
        }
        String key = cacheKey(ref);
        for (int attempt = 0; attempt < GRANT_BINDING_ATTEMPTS; attempt++) {
            // Not while an invalidation of this secret is part-way through: its value
            // may already be evicted while its old grant is still cached, and the two
            // would be read as one state.
            long generation = settledGenerationOf(key);
            if (generation < 0) {
                continue;
            }
            String resolved;
            try {
                resolved = resolveOnce(ref, fullMatch, access);
            } catch (SecretNotGrantedException refused) {
                // As in requireGranted: a refusal read from a grant that changed
                // meanwhile is no answer; only one bound to a settled state is final.
                if (generationOf(key) == generation) {
                    throw refused;
                }
                continue;
            }
            if (generationOf(key) == generation) {
                return resolved;
            }
        }
        if (grantEnforcement == VaultGrantGate.Mode.ENFORCE) {
            LOGGER.warnf("Vault reference %s not resolved: the vault changed during each of %d attempts, so its grant could not be "
                    + "bound to the value read", sanitize(SecretReference.describe(fullMatch)), GRANT_BINDING_ATTEMPTS);
            resolveErrorCounter.increment();
            // Transient, not a missing secret: a retry once the change settles succeeds,
            // so a caller answers 503 rather than reporting a broken configuration.
            throw new SecretChangingException(SecretReference.describe(fullMatch)
                    + " is being changed, so its grant cannot be bound to the value read. Retry shortly.");
        }
        // Warn mode refuses nothing, so a binding it could not make refuses nothing
        // either: one more read, checked against the grant as it is now and released
        // whatever that grant says (with its own warning), as requireGranted does. Left
        // in place only if that read cannot produce a value either.
        LOGGER.warnf("Vault reference %s: the vault changed during each of %d attempts, so its grant is not bound to the value read; "
                + "under eddi.vault.grant-enforcement=warn it is resolved against the grant read now",
                sanitize(SecretReference.describe(fullMatch)), GRANT_BINDING_ATTEMPTS);
        return resolveOnce(ref, fullMatch, access);
    }

    /**
     * Attempts {@link #resolveReference} makes to bind a grant check to the value
     * it releases.
     */
    static final int GRANT_BINDING_ATTEMPTS = 3;

    /**
     * One grant check and one read, cache or provider; see
     * {@link #resolveReference}.
     *
     * @return the value, or the reference itself when it cannot be resolved
     */
    private String resolveOnce(SecretReference ref, String fullMatch, SecretAccess access) {
        String cacheKey = cacheKey(ref);
        CachedValue cached = cache.getIfPresent(cacheKey);
        if (grantEnforcement == VaultGrantGate.Mode.ENFORCE && access.checksGrant()) {
            return cached == null ? resolveRecord(ref, fullMatch, access) : resolveHit(ref, fullMatch, access, cached);
        }
        // Not only a grant-checked access needs the value of the current revision: a
        // rotation must reach a caller outside agent grants too (an A2A session, a
        // token endpoint). This node may have missed the rotation's invalidation while
        // its grant cache has since learned the new revision, from any fresh read of
        // the row; a cached value of another revision is then read again.
        if (cached != null && !revisionStillCurrent(ref, cached)) {
            cache.asMap().remove(cacheKey, cached);
            cached = null;
        }
        if (cached == null) {
            // Read from the vault with its own record's grant, checked on that record
            // before anything is decrypted (warn logs and resolves).
            return resolveRecord(ref, fullMatch, access);
        }

        // The grant before anything is released: the cache is keyed on the secret, not
        // on who asks, so a value one agent put there must not reach another that the
        // grant leaves out (#1179).
        if (!grantAdmits(ref, access, null)) {
            // Absent secret: left in place exactly as a failed resolution is.
            return absent(fullMatch);
        }
        cacheHitCounter.increment();
        return cached.value();
    }

    /**
     * Whether {@code cached} holds the revision the grant cache knows as current:
     * recorded with its value, and the same checksum. The grant cache is the state
     * this node learned last, from an invalidation or a fresh read of the row, so
     * this costs no vault read on a warm entry.
     *
     * @return {@code true} when the current revision cannot be read: as before, the
     *         cached value is served rather than a vault outage turning into an
     *         unresolved reference; {@code false} when the secret is gone
     */
    private boolean revisionStillCurrent(SecretReference ref, CachedValue cached) {
        CachedGrant known;
        try {
            known = grantEntry(ref, false);
        } catch (ISecretProvider.SecretNotFoundException e) {
            return false;
        } catch (ISecretProvider.SecretProviderException | RuntimeException e) {
            return true;
        }
        return cached.bound() && Objects.equals(cached.revision(), known.revision());
    }

    /**
     * A cached value, released under {@code enforce} only on a grant of the
     * revision it was read from.
     * <p>
     * The value and the grant are cached apart and evicted apart: a grant-only edit
     * evicts the grant alone, and an invalidation from another node may not have
     * reached this one. So a grant read now may belong to a later revision than the
     * value cached here, and admit an agent the value's own grant left out; and a
     * resolution that read an older revision may cache its value after a newer
     * one's grant was cached (#1179). The cached value is released only when the
     * grant it is checked against carries the same revision; otherwise it is
     * dropped and read again from the vault, bound to its grant. A grant-only edit
     * keeps the checksum, so it costs no read of the value. A value cached without
     * a known revision is read again too.
     */
    private String resolveHit(SecretReference ref, String fullMatch, SecretAccess access, CachedValue cached) {
        CachedGrant grant;
        try {
            grant = grantEntry(ref, false);
        } catch (ISecretProvider.SecretNotFoundException e) {
            return absent(fullMatch);
        } catch (ISecretProvider.SecretProviderException | RuntimeException e) {
            // Fail closed: a grant that cannot be read is not a grant that admits.
            LOGGER.errorf("Could not read the grant of %s for %s: %s", sanitize(ref.toReferenceString()), sanitize(access.describe()),
                    sanitize(e.getMessage()));
            refuse(ref, access, null, "its grant could not be read", true);
            return fullMatch; // not reached under enforce, the only mode that comes here
        }
        if (!cached.bound() || !Objects.equals(cached.revision(), grant.revision())) {
            // Removed only if still the entry read: a newer one may already be there.
            cache.asMap().remove(cacheKey(ref), cached);
            return resolveRecord(ref, fullMatch, access);
        }
        if (!access.permits(grant.agents())) {
            refuse(ref, access, null, "its grant (allowedAgents) does not include it");
        }
        cacheHitCounter.increment();
        return cached.value();
    }

    /**
     * A value read from the vault, released only on the grant of the record it was
     * decrypted from, and cached with that record's revision.
     * <p>
     * One read of the stored record ({@link ISecretProvider#resolveWithMetadata})
     * answers the value, its checksum and its grant together, and the grant is
     * checked on that record before anything is decrypted (#1179). Two reads of the
     * row on either side of a separate value read would not bind them: a write that
     * replaced the value and then put the old one back within the read leaves both
     * metadata reads equal while the value read in between is the other one, and
     * that value would be cached as the restored revision's, to be released later,
     * on a node that had not applied the invalidations, to agents the restored
     * grant admits. Every mode and every access fills the value cache through here,
     * so a cached value always carries the revision of its own record.
     * <p>
     * A read that fails before the record's metadata was seen is a grant that could
     * not be read: refused under {@code enforce} for an access the grant governs,
     * and otherwise left in place as an unresolved reference. One that fails after
     * (the value could not be decrypted) is left in place, as before.
     */
    private String resolveRecord(SecretReference ref, String fullMatch, SecretAccess access) {
        boolean checksGrant = grantEnforcement != VaultGrantGate.Mode.OFF && access.checksGrant();
        AtomicBoolean recordSeen = new AtomicBoolean();
        // What the check throws is its verdict and leaves unchanged; anything else
        // thrown out of the provider is a read that failed.
        AtomicReference<RuntimeException> refusal = new AtomicReference<>();
        cacheMissCounter.increment();
        long generationBefore = invalidations.get();
        long publishesBefore = grantPublishes.get();
        Consumer<SecretMetadata> check = metadata -> {
            recordSeen.set(true);
            if (!checksGrant) {
                return;
            }
            try {
                admitOrRefuse(ref, access, metadata);
            } catch (RuntimeException e) {
                // The record's grant is this node's newest view of it whether or not it
                // admits the caller: published before the refusal propagates (and so
                // before anything is decrypted), or a grant cached from before would
                // keep admitting on hits what this record just refused.
                publishGrant(ref, metadata, publishesBefore, generationBefore);
                refusal.set(e);
                throw e;
            }
        };
        Timer.Sample sample = Timer.start(meterRegistry);
        ISecretProvider.ResolvedSecret read;
        try {
            read = secretProvider.resolveWithMetadata(ref, check);
        } catch (ISecretProvider.SecretNotFoundException e) {
            return absent(fullMatch);
        } catch (RuntimeException e) {
            if (e == refusal.get()) {
                throw e;
            }
            return unreadable(ref, fullMatch, access, recordSeen.get(), e);
        } catch (ISecretProvider.SecretProviderException e) {
            return unreadable(ref, fullMatch, access, recordSeen.get(), e);
        } finally {
            sample.stop(resolveTimer);
        }
        if (read == null || read.metadata() == null || read.plaintext() == null) {
            return unreadable(ref, fullMatch, access, recordSeen.get(),
                    new ISecretProvider.SecretProviderException("No value with metadata returned"));
        }
        SecretMetadata metadata = read.metadata();
        // The grant of the record read is this node's newest view of it, as a fresh
        // metadata read's is.
        publishGrant(ref, metadata, publishesBefore, generationBefore);
        Runnable hook = valueCheckedHook;
        if (hook != null) {
            hook.run();
        }
        // Only successful resolutions are cached, and not a value read while an
        // invalidation (a delete or rotation) ran: it may be the old one, and would
        // otherwise live for the whole TTL. The check and the insertion are one atomic
        // step on the entry, which the invalidation's eviction of the same key waits
        // for; the invalidation bumps the counter BEFORE evicting, so either the check
        // sees it or the eviction lands after the insertion. Cached with its record's
        // revision, so a hit releases it only on a grant of the same one (see
        // resolveHit) and is served outside grants only while that revision is current
        // (see revisionStillCurrent).
        putUnlessInvalidated(cache, cacheKey(ref), new CachedValue(read.plaintext(), true, metadata.checksum()), generationBefore);
        return read.plaintext();
    }

    /**
     * A record {@link #resolveRecord} could not read. Before its metadata was seen
     * the grant could not be read either: refused under {@code enforce} for an
     * access the grant governs (fail closed). Otherwise the reference is left in
     * place, as a failed resolution always was.
     */
    private String unreadable(SecretReference ref, String fullMatch, SecretAccess access, boolean recordSeen, Exception cause) {
        resolveErrorCounter.increment();
        if (!recordSeen && grantEnforcement == VaultGrantGate.Mode.ENFORCE && access.checksGrant()) {
            LOGGER.errorf("Could not read the grant of %s for %s: %s", sanitize(ref.toReferenceString()), sanitize(access.describe()),
                    sanitize(cause.getMessage()));
            refuse(ref, access, null, "its grant could not be read", true);
        }
        LOGGER.errorf("Failed to resolve vault reference: %s — %s", sanitize(SecretReference.describe(fullMatch)), sanitize(cause.getMessage()));
        return fullMatch;
    }

    /** Refuses {@code access} unless {@code metadata}'s grant admits it. */
    private void admitOrRefuse(SecretReference ref, SecretAccess access, SecretMetadata metadata) {
        if (!access.permits(SecretMetadata.canonicalGrant(metadata.allowedAgents()))) {
            refuse(ref, access, null, "its grant (allowedAgents) does not include it");
        }
    }

    /** A reference to a secret that does not exist, left in place. */
    private String absent(String fullMatch) {
        LOGGER.warnf("Vault reference not found: %s — passing through unchanged", sanitize(fullMatch));
        resolveErrorCounter.increment();
        return fullMatch;
    }

    /**
     * Refuse {@code access} every vault reference in {@code references} whose grant
     * does not admit it, without resolving anything.
     * <p>
     * For a caller that keeps a client built from resolved values in a cache of its
     * own: a chat or embedding model, an embedding store, an MCP or A2A client, a
     * connection's credential. Such a cache is keyed on the configuration, so a hit
     * never reaches {@link #resolveValue} and would hand one agent a client built
     * with a secret granted to another. Call this before that lookup.
     * <p>
     * A secret that does not exist is refused for an access the grant governs: it
     * has no grant to read, and a cached client may still carry its old value. A
     * reserved name is skipped; {@link #resolveValue} refuses it outright. With the
     * vault not configured, or {@code eddi.vault.grant-enforcement=off}, this does
     * nothing.
     *
     * @param references
     *            the {@code ${vault:…}} strings, e.g. from
     *            {@link VaultHostAllowlist#referencesIn}
     * @param usedFor
     *            what is being built, for the message (e.g. {@code "LLM provider
     *            'openai'"})
     * @throws SecretNotGrantedException
     *             when one is refused; {@link SecretMissingException} when one does
     *             not exist
     */
    public void requireGranted(Iterable<String> references, SecretAccess access, String usedFor) {
        if (references == null || grantEnforcement == VaultGrantGate.Mode.OFF || !secretProvider.isAvailable()) {
            return;
        }
        SecretAccess asking = access != null ? access : SecretAccess.agent(null);
        if (!asking.checksGrant()) {
            return;
        }
        for (String reference : references) {
            SecretReference ref;
            try {
                ref = SecretReference.parse(reference);
            } catch (IllegalArgumentException e) {
                continue; // Not a vault reference: nothing to check.
            }
            if (SecretReference.isReservedKeyName(ref.keyName())) {
                continue;
            }
            // The grant read is bound to one settled state of this secret, as a resolution
            // is: not while an invalidation of it is part-way through (the value may
            // already be evicted, and a caller fetching with it, while the old grant is
            // still cached), and not kept if one started while the grant was read (#1179).
            String key = cacheKey(ref);
            boolean admitted = false;
            boolean bound = false;
            for (int attempt = 0; attempt < GRANT_BINDING_ATTEMPTS && !bound; attempt++) {
                long generation = settledGenerationOf(key);
                if (generation < 0) {
                    continue;
                }
                try {
                    admitted = grantAdmits(ref, asking, usedFor);
                } catch (SecretNotGrantedException refused) {
                    // A refusal read from a grant that changed meanwhile is no answer
                    // either: only one bound to a settled state is final.
                    if (generationOf(key) == generation) {
                        throw refused;
                    }
                    continue;
                }
                bound = generationOf(key) == generation;
            }
            if (!bound) {
                String changing = (usedFor != null ? usedFor + " uses " : "") + ref.toReferenceString()
                        + ", which is being changed; its grant cannot be checked for " + asking.describe()
                        + " until the change has settled";
                if (grantEnforcement == VaultGrantGate.Mode.ENFORCE) {
                    // Transient, so not counted as a grant refusal: a retry is checked
                    // against the settled grant.
                    throw new SecretChangingException(changing + ", so it is refused. Retry shortly.");
                }
                // Warn mode refuses nothing; it says that the check it made is not bound.
                // Names nothing taken from the reference or the caller (CodeQL treats both as
                // sensitive); the grant warning the check below may log names the secret.
                LOGGER.warn("A vault secret is being changed, so its grant check is not bound to a settled state; under "
                        + "eddi.vault.grant-enforcement=warn it is checked against the grant read now");
                admitted = grantAdmits(ref, asking, usedFor);
            }
            if (!admitted) {
                // Not a grant refusal (not counted as one, refused under warn too): there
                // is nothing to admit, and a cached client may still carry the old value.
                throw new SecretMissingException((usedFor != null ? usedFor + " uses " : "") + ref.toReferenceString()
                        + ", which does not exist (it may just have been deleted), so its grant cannot be checked for "
                        + asking.describe() + " and it is refused.");
            }
        }
    }

    /**
     * {@link #requireGranted(Iterable, SecretAccess, String)} for every vault
     * reference in the values of {@code params}.
     */
    public void requireGranted(Map<String, String> params, SecretAccess access, String usedFor) {
        if (params == null || params.isEmpty()) {
            return;
        }
        requireGranted(VaultHostAllowlist.referencesIn(params.values()), access, usedFor);
    }

    /** The configured grant enforcement mode. */
    public VaultGrantGate.Mode grantEnforcement() {
        return grantEnforcement;
    }

    /**
     * Version tag of {@link #credentialBinding}'s input; a change of what goes into
     * the fingerprint changes it, so every token bound under the old scheme is
     * renewed once rather than compared against a hash of something else.
     */
    private static final String CREDENTIAL_BINDING_SCHEME = "eddi.credential-binding.v1";

    /**
     * A fingerprint of the stored state of the one secret {@code reference} names:
     * which secret it is, its revision (the row's checksum) and its agent grant.
     * Nothing is decrypted, and the result contains neither the value nor the
     * checksum: it is a SHA-256 over them. A keyed checksum ({@code h1:}) cannot be
     * tested against a guessed value without the vault's checksum key, so neither
     * can a fingerprint taken over it. A legacy checksum is an unkeyed SHA-256 of
     * the value, and a fingerprint taken over one can be tested offline, together
     * with the reference and the grant, against guesses of a low-entropy secret, as
     * the checksum itself can, until the checksum is upgraded to the keyed form (on
     * the value's next read or a DEK rotation sweep).
     * <p>
     * For a cache that holds something derived from the secret outside this class:
     * an OAuth access token minted with a client secret is bound to the fingerprint
     * the secret had when the token was obtained, and handed out only while the
     * secret still has it. A rotated value, a {@code ${vars:…}} repointed to
     * another secret and a changed grant each change the fingerprint (#1179). So
     * does a checksum rewritten for an unchanged value (a legacy checksum upgraded
     * by a DEK rotation sweep), which costs one renewal and nothing else.
     *
     * @param reference
     *            exactly one {@code ${vault:…}} reference, after {@code ${vars:…}}
     *            expansion
     * @param fresh
     *            read the metadata from the provider rather than the grant cache;
     *            the fresh read refreshes the cache. The cached read sees a change
     *            made on another node when its invalidation event arrives here, or
     *            when the cache entry expires
     * @return the fingerprint, or {@code null} when there is none to take: the
     *         vault is not available, {@code reference} is not one vault reference
     *         or names a reserved key, or the secret does not exist. A caller
     *         treats {@code null} as matching nothing
     * @throws CredentialBindingUnavailableException
     *             when the metadata could not be read
     */
    public String credentialBinding(String reference, boolean fresh) {
        if (reference == null || !secretProvider.isAvailable()) {
            return null;
        }
        SecretReference ref;
        try {
            ref = SecretReference.parse(reference.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (SecretReference.isReservedKeyName(ref.keyName())) {
            return null;
        }
        CachedGrant entry;
        try {
            entry = grantEntry(ref, fresh);
        } catch (ISecretProvider.SecretNotFoundException e) {
            return null;
        } catch (ISecretProvider.SecretProviderException | RuntimeException e) {
            throw bindingUnavailable(ref, e);
        }
        return fingerprint(ref, entry.revision(), entry.agents());
    }

    /**
     * Whether a credential derived from the secret {@code reference} names and
     * obtained under {@code binding} (a fingerprint {@link #credentialBinding}
     * returned) may be handed to {@code access}: the secret has a stored state with
     * that fingerprint, and the grant of that same state admits {@code access}.
     * <p>
     * For an OAuth access token served from the grant store (#1179). Matching the
     * token's binding against one read of the secret's state and checking the grant
     * on another read lets the two disagree: a grant narrowed between them, the
     * reference unchanged, would release the token on a grant that admitted the
     * agent and a fingerprint of a state that does not. So both come from one
     * snapshot of the grant cache (the agents and the revision are one entry), the
     * cached one first and then one read fresh from the vault, and a snapshot whose
     * fingerprint is not {@code binding} decides nothing. The decision is bound to
     * a settled state of the secret, as {@link #requireGranted} binds its check.
     *
     * @param reference
     *            exactly one {@code ${vault:…}} reference, after {@code ${vars:…}}
     *            expansion
     * @param binding
     *            the fingerprint the credential was obtained under; {@code null}
     *            matches nothing
     * @param usedFor
     *            what the credential is for, for the refusal's message
     * @return {@code true} when a snapshot with that fingerprint admits
     *         {@code access} (or the grant does not govern it); {@code false} when
     *         neither the cached nor a fresh snapshot has that fingerprint, or
     *         there is none to take (see {@link #credentialBinding})
     * @throws SecretNotGrantedException
     *             under {@code enforce}, when the snapshot with that fingerprint
     *             does not admit {@code access}; {@link SecretChangingException}
     *             when the secret kept changing during each attempt
     * @throws CredentialBindingUnavailableException
     *             when the secret's metadata could not be read
     */
    public boolean bindingAdmits(String reference, String binding, SecretAccess access, String usedFor) {
        if (binding == null || reference == null || !secretProvider.isAvailable()) {
            return false;
        }
        SecretReference ref;
        try {
            ref = SecretReference.parse(reference.strip());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (SecretReference.isReservedKeyName(ref.keyName())) {
            return false;
        }
        SecretAccess asking = access != null ? access : SecretAccess.agent(null);
        if (grantEnforcement == VaultGrantGate.Mode.OFF || !asking.checksGrant()) {
            return snapshotAdmits(ref, binding, asking, usedFor, false);
        }
        String key = cacheKey(ref);
        for (int attempt = 0; attempt < GRANT_BINDING_ATTEMPTS; attempt++) {
            long generation = settledGenerationOf(key);
            if (generation < 0) {
                continue;
            }
            boolean admitted;
            try {
                admitted = snapshotAdmits(ref, binding, asking, usedFor, true);
            } catch (SecretNotGrantedException refused) {
                // As in requireGranted: only a refusal bound to a settled state is final.
                if (generationOf(key) == generation) {
                    throw refused;
                }
                continue;
            }
            if (generationOf(key) == generation) {
                return admitted;
            }
        }
        if (grantEnforcement == VaultGrantGate.Mode.ENFORCE) {
            throw new SecretChangingException((usedFor != null ? usedFor + " uses " : "") + ref.toReferenceString()
                    + ", which is being changed; the credential obtained with it cannot be checked for " + asking.describe()
                    + " until the change has settled, so it is refused. Retry shortly.");
        }
        // Warn mode refuses nothing; checked against the snapshots as they are now.
        return snapshotAdmits(ref, binding, asking, usedFor, true);
    }

    /**
     * One step of {@link #bindingAdmits}: the cached snapshot, then a fresh one;
     * the first whose fingerprint is {@code binding} decides, on its own grant.
     */
    private boolean snapshotAdmits(SecretReference ref, String binding, SecretAccess access, String usedFor, boolean checksGrant) {
        for (boolean fresh : new boolean[]{false, true}) {
            CachedGrant snapshot;
            try {
                snapshot = grantEntry(ref, fresh);
            } catch (ISecretProvider.SecretNotFoundException e) {
                return false;
            } catch (ISecretProvider.SecretProviderException | RuntimeException e) {
                throw bindingUnavailable(ref, e);
            }
            if (!binding.equals(fingerprint(ref, snapshot.revision(), snapshot.agents()))) {
                continue;
            }
            if (checksGrant && !access.permits(snapshot.agents())) {
                // Throws under enforce; warn logs it and admits.
                return refuse(ref, access, usedFor, "the grant (allowedAgents) of the state the credential was obtained under does not include it");
            }
            return true;
        }
        return false;
    }

    /**
     * The fingerprint {@link #credentialBinding} returns for {@code ref} at
     * {@code revision} with {@code agents} as its grant. The one place it is
     * computed, so a binding taken with a value ({@link #resolveWithBinding}) and
     * one read on its own compare equal for the same state.
     */
    private static String fingerprint(SecretReference ref, String revision, List<String> agents) {
        List<String> grant = new ArrayList<>(agents);
        Collections.sort(grant);
        StringBuilder input = new StringBuilder(CREDENTIAL_BINDING_SCHEME).append('\n').append(cacheKey(ref)).append('\n')
                .append(revision == null ? "" : revision).append('\n');
        for (String agent : grant) {
            input.append(agent).append('\n');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.toString().getBytes(StandardCharsets.UTF_8));
            return "v1:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static CredentialBindingUnavailableException bindingUnavailable(SecretReference ref, Exception cause) {
        return new CredentialBindingUnavailableException("The stored state of " + ref.toReferenceString()
                + " could not be read, so a credential derived from it cannot be checked against it: " + cause.getClass().getSimpleName(),
                cause);
    }

    /**
     * A secret's plaintext and the fingerprint ({@link #credentialBinding}) of the
     * revision that plaintext was read from.
     *
     * @param value
     *            the plaintext; the reference itself when it could not be resolved,
     *            as {@link #resolveValue} leaves one
     * @param binding
     *            {@code null} when there is no fingerprint to take (see
     *            {@link #credentialBinding}), which matches no stored binding
     */
    public record BoundValue(String value, String binding) {
    }

    /**
     * Resolves the one secret {@code reference} names together with the fingerprint
     * of the revision the value was read from, for a caller that stores something
     * derived from the value under that fingerprint: an OAuth token minted with a
     * client secret (#1179).
     * <p>
     * {@link #resolveValue} followed by {@link #credentialBinding} cannot give that
     * pair. For an access the grant does not govern, the value may come from this
     * node's plaintext cache, while the fingerprint is read fresh from the vault:
     * after a replacement on another node whose invalidation has not reached this
     * one, the old value would be paired with the new fingerprint, and a token
     * minted with the old value stored as belonging to the new revision. Nor does
     * reading the row's metadata on both sides of the value give it: a write that
     * replaced the value and then put the old one back within the read leaves the
     * two metadata reads equal while the value read in between is the other one,
     * and a token minted with that value would be stored, durably, under the
     * restored state's fingerprint. So the value, its checksum and its grant are
     * taken from one read of the stored record
     * ({@link ISecretProvider#resolveWithMetadata}), never from the cache, and the
     * fingerprint is computed from that record's metadata (#1179).
     * <p>
     * The grant is checked as {@link #resolveValue} checks it, on that record's
     * grant, before anything is decrypted.
     *
     * @param reference
     *            exactly one {@code ${vault:…}} reference, after {@code ${vars:…}}
     *            expansion; anything else is resolved by {@link #resolveValue} and
     *            bound to nothing
     * @throws CredentialBindingUnavailableException
     *             when the secret could not be read
     * @throws SecretNotGrantedException
     *             as {@link #resolveValue}
     */
    public BoundValue resolveWithBinding(String reference, SecretAccess access) {
        return resolveWithBinding(reference, access, null);
    }

    /**
     * {@link #resolveWithBinding(String, SecretAccess)}, holding the record the
     * value is read from to {@code revisionCheck} as well as to the grant, before
     * anything is decrypted: the revision the value and its fingerprint come from
     * is the one checked, and nothing is decrypted for a revision the check
     * refuses. For a check over metadata the checksum does not cover, such as the
     * secret's {@code allowedHosts}: a list narrowed before the value was read is
     * seen here, where a check made before this call would have passed the value
     * on, and one narrowed in the same write as a replaced value is the list of
     * that value.
     *
     * @param revisionCheck
     *            throws to refuse the revision whose metadata it is given;
     *            {@code null} checks nothing
     */
    public BoundValue resolveWithBinding(String reference, SecretAccess access, Consumer<SecretMetadata> revisionCheck) {
        if (reference == null || !secretProvider.isAvailable()) {
            return new BoundValue(revisionCheck == null ? resolveValue(reference, access) : reference, null);
        }
        SecretReference ref;
        try {
            ref = SecretReference.parse(reference.strip());
        } catch (IllegalArgumentException e) {
            // With a revision check there is no revision to check it on: left
            // unresolved rather than resolved past it.
            return new BoundValue(revisionCheck == null ? resolveValue(reference, access) : reference, null);
        }
        if (SecretReference.isReservedKeyName(ref.keyName())) {
            // Refused and left in place by resolveValue, with its log line.
            return new BoundValue(resolveValue(reference, access), null);
        }
        SecretAccess asking = access != null ? access : SecretAccess.agent(null);
        boolean checksGrant = grantEnforcement != VaultGrantGate.Mode.OFF && asking.checksGrant();
        if (!checksGrant) {
            return bindOnce(reference, ref, asking, false, revisionCheck);
        }
        // As resolveReference: the grant and the value are bound to one state of the
        // vault. A value read after an invalidation of this secret moved the
        // generation is not released on the strength of a grant checked before it:
        // the grant may have changed in between and left this caller out. Retried
        // against the new state, and refused when the vault keeps changing.
        String key = cacheKey(ref);
        for (int attempt = 0; attempt < GRANT_BINDING_ATTEMPTS; attempt++) {
            long generation = settledGenerationOf(key);
            if (generation < 0) {
                continue;
            }
            BoundValue bound;
            try {
                bound = bindOnce(reference, ref, asking, true, revisionCheck);
            } catch (SecretNotGrantedException refused) {
                if (generationOf(key) == generation) {
                    throw refused;
                }
                continue;
            }
            if (generationOf(key) == generation) {
                return bound;
            }
        }
        if (grantEnforcement == VaultGrantGate.Mode.ENFORCE) {
            LOGGER.warnf("Vault reference %s not resolved: the vault changed during each of %d attempts, so its grant could not be "
                    + "bound to the value read", sanitize(SecretReference.describe(reference)), GRANT_BINDING_ATTEMPTS);
            resolveErrorCounter.increment();
            throw new SecretChangingException(SecretReference.describe(reference)
                    + " is being changed, so its grant cannot be bound to the value read. Retry shortly.");
        }
        return bindOnce(reference, ref, asking, true, revisionCheck);
    }

    /** One grant check and one read of {@link #resolveWithBinding}. */
    private BoundValue bindOnce(String reference, SecretReference ref, SecretAccess asking, boolean checksGrant,
                                Consumer<SecretMetadata> revisionCheck) {
        // What the checks throw is their verdict and leaves unchanged; anything else
        // thrown out of the provider is a read that failed.
        AtomicReference<RuntimeException> refusal = new AtomicReference<>();
        Consumer<SecretMetadata> checks = metadata -> {
            try {
                if (checksGrant) {
                    admitOrRefuse(ref, asking, metadata);
                }
                if (revisionCheck != null) {
                    revisionCheck.accept(metadata);
                }
            } catch (RuntimeException e) {
                refusal.set(e);
                throw e;
            }
        };
        long generationBefore = invalidations.get();
        long publishesBefore = grantPublishes.get();
        Timer.Sample sample = Timer.start(meterRegistry);
        ISecretProvider.ResolvedSecret read;
        try {
            read = secretProvider.resolveWithMetadata(ref, checks);
        } catch (ISecretProvider.SecretNotFoundException e) {
            return new BoundValue(absent(reference), null);
        } catch (RuntimeException e) {
            if (e == refusal.get()) {
                throw e;
            }
            resolveErrorCounter.increment();
            throw bindingUnavailable(ref, e);
        } catch (ISecretProvider.SecretProviderException e) {
            resolveErrorCounter.increment();
            throw bindingUnavailable(ref, e);
        } finally {
            sample.stop(resolveTimer);
        }
        if (read == null || read.metadata() == null || read.plaintext() == null) {
            resolveErrorCounter.increment();
            throw bindingUnavailable(ref, new ISecretProvider.SecretProviderException("No value with metadata returned"));
        }
        SecretMetadata metadata = read.metadata();
        // The grant of the record read is this node's newest view of it, as a fresh
        // metadata read's is.
        publishGrant(ref, metadata, publishesBefore, generationBefore);
        rememberForLogs(ref, read.plaintext());
        return new BoundValue(read.plaintext(), fingerprint(ref, metadata.checksum(), SecretMetadata.canonicalGrant(metadata.allowedAgents())));
    }

    /**
     * The revision (the stored row's checksum) of the one secret {@code reference}
     * names, as the grant cache holds it: the revision of the grant a grant check
     * reads now, the same one a cached value is matched against before it is
     * released ({@link #resolveHit}).
     * <p>
     * For a cache outside this class that holds something fetched with the secret,
     * and must not hand it to an agent granted a later revision only: the A2A agent
     * card. A grant-only edit keeps the checksum, so it keeps the revision.
     *
     * @param reference
     *            exactly one {@code ${vault:…}} reference, after {@code ${vars:…}}
     *            expansion
     * @return the revision, or {@code null} when there is none to take: the vault
     *         is not available, {@code reference} is not one vault reference or
     *         names a reserved key, the secret does not exist, or its row carries
     *         no checksum
     * @throws CredentialBindingUnavailableException
     *             when the metadata could not be read
     */
    public String grantRevision(String reference) {
        if (reference == null || !secretProvider.isAvailable()) {
            return null;
        }
        SecretReference ref;
        try {
            ref = SecretReference.parse(reference.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (SecretReference.isReservedKeyName(ref.keyName())) {
            return null;
        }
        try {
            return grantEntry(ref, false).revision();
        } catch (ISecretProvider.SecretNotFoundException e) {
            return null;
        } catch (ISecretProvider.SecretProviderException | RuntimeException e) {
            throw new CredentialBindingUnavailableException("The stored state of " + ref.toReferenceString()
                    + " could not be read, so something fetched with it cannot be checked against it: " + e.getClass().getSimpleName(), e);
        }
    }

    /**
     * {@link #credentialBinding} could not read the secret's stored state.
     * Transient for the caller: the binding is neither confirmed nor refuted.
     */
    public static class CredentialBindingUnavailableException extends IllegalStateException {
        public CredentialBindingUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Whether {@code access} may have {@code ref}, by its grant.
     *
     * @return {@code false} only when the secret does not exist (the caller decides
     *         what that means); {@code true} when admitted, when the mode or the
     *         access does not check grants, or in {@code warn} mode after logging
     * @throws SecretNotGrantedException
     *             when refused under {@code enforce}, including when the grant
     *             could not be read
     */
    private boolean grantAdmits(SecretReference ref, SecretAccess access, String usedFor) {
        return grantAdmits(ref, access, usedFor, false);
    }

    /**
     * {@link #grantAdmits(SecretReference, SecretAccess, String)}, reading the
     * grant from the provider rather than the grant cache when {@code fresh}.
     */
    private boolean grantAdmits(SecretReference ref, SecretAccess access, String usedFor, boolean fresh) {
        if (grantEnforcement == VaultGrantGate.Mode.OFF || !access.checksGrant()) {
            return true;
        }
        List<String> grant;
        try {
            grant = grantOf(ref, fresh);
        } catch (ISecretProvider.SecretNotFoundException e) {
            return false;
        } catch (ISecretProvider.SecretProviderException | RuntimeException e) {
            // Fail closed: a grant that cannot be read is not a grant that admits.
            LOGGER.errorf("Could not read the grant of %s for %s: %s", sanitize(ref.toReferenceString()), sanitize(access.describe()),
                    sanitize(e.getMessage()));
            return refuse(ref, access, usedFor, "its grant could not be read", true);
        }
        if (access.permits(grant)) {
            return true;
        }
        return refuse(ref, access, usedFor, "its grant (allowedAgents) does not include it");
    }

    /** Refuses under {@code enforce}; logs once and admits under {@code warn}. */
    private boolean refuse(SecretReference ref, SecretAccess access, String usedFor, String why) {
        return refuse(ref, access, usedFor, why, false);
    }

    /**
     * @param unavailable
     *            the grant could not be read at all (a provider outage), which says
     *            nothing about what it allows: still refused, but as a condition
     *            that may pass ({@link SecretChangingException}: 503, not counted
     *            as a refusal, retried by background work instead of dead-lettered)
     */
    private boolean refuse(SecretReference ref, SecretAccess access, String usedFor, String why, boolean unavailable) {
        String message = "Vault secret " + ref.toReferenceString() + " is not resolved for " + access.describe()
                + (usedFor != null ? " (" + usedFor + ")" : "") + ": " + why + ". " + (unavailable
                        // Says nothing about what the grant allows, so nobody is told to widen it.
                        ? "Try again later. If it stays so, an administrator checks the vault and this secret's access list; the server "
                                + "log has the reason."
                        : "The grant is checked whenever a secret is resolved, not only when an agent is deployed. " + fixFor(ref, access));
        if (grantEnforcement == VaultGrantGate.Mode.WARN) {
            String warnedKey = cacheKey(ref) + "|" + access.kind() + "|" + access.agentId() + "|" + access.purpose();
            if (grantWarnings.asMap().putIfAbsent(warnedKey, Boolean.TRUE) == null) {
                LOGGER.warn(sanitize(message) + " Resolved anyway (eddi.vault.grant-enforcement=warn); set it to 'enforce' to refuse.");
            }
            return true;
        }
        if (unavailable) {
            LOGGER.warn(sanitize(message));
            throw new SecretChangingException(message);
        }
        grantRefusalCounter.increment();
        LOGGER.warn(sanitize(message));
        throw new SecretNotGrantedException(message);
    }

    private static String fixFor(SecretReference ref, SecretAccess access) {
        if (access.kind() == SecretAccess.Kind.AGENT && access.agentId() != null) {
            return "Fix (eddi-admin): " + VaultGrantGate.appendEndpoint(ref, access.agentId()) + ", or remove the reference.";
        }
        return "Only a secret granted to every agent (allowedAgents [\"*\"]) may be used here: widen its grant, or use another secret.";
    }

    /**
     * The grant of {@code ref}, from the grant cache or the provider; from the
     * provider only when {@code fresh}.
     */
    private List<String> grantOf(SecretReference ref, boolean fresh)
            throws ISecretProvider.SecretNotFoundException, ISecretProvider.SecretProviderException {
        return grantEntry(ref, fresh).agents();
    }

    /**
     * {@link #grantOf} with the revision the grant was read with.
     */
    private CachedGrant grantEntry(SecretReference ref, boolean fresh)
            throws ISecretProvider.SecretNotFoundException, ISecretProvider.SecretProviderException {
        CachedGrant grant = fresh ? null : grantCache.getIfPresent(cacheKey(ref));
        if (grant != null) {
            return grant;
        }
        SecretMetadata metadata = freshMetadata(ref);
        return new CachedGrant(SecretMetadata.canonicalGrant(metadata.allowedAgents()), metadata.checksum(), 0);
    }

    /**
     * The metadata of {@code ref} from the provider, never {@code null}; its grant
     * is cached unless a write raced the read.
     */
    private SecretMetadata freshMetadata(SecretReference ref)
            throws ISecretProvider.SecretNotFoundException, ISecretProvider.SecretProviderException {
        long generationBefore = invalidations.get();
        long publishesBefore = grantPublishes.get();
        SecretMetadata metadata = secretProvider.getMetadata(ref);
        if (metadata == null) {
            throw new ISecretProvider.SecretProviderException("No metadata returned for " + ref.toReferenceString());
        }
        publishGrant(ref, metadata, publishesBefore, generationBefore);
        return metadata;
    }

    /**
     * Caches the grant of {@code metadata}, read by a read that started when
     * {@link #grantPublishes} stood at {@code publishesBefore}, unless that could
     * put an older observation over a newer one.
     * <p>
     * A grant write that raced the read keeps it out of the cache, by the same
     * atomic rule as the value's: inserted and then removed, an old grant was
     * readable in between, by a resolution that then read the new value. That rule
     * sees only this node's invalidations. A rotation on another node is learnt
     * here from a fresh read, and two reads that overlap it can finish in either
     * order and see either state, whichever of them started first: cached over the
     * newer entry, the older state would undo the rotation this node had observed,
     * and {@code revisionStillCurrent} would serve the old value again (#1179). So
     * the order of two observations is taken only where it is known: an entry
     * cached before this read started is older, and is replaced. One cached while
     * this read ran came from an overlapping read; it is kept when this read saw
     * the same state, and dropped when it saw another, whichever read started
     * first: which of the two states is newer is not known, and the next lookup
     * reads the row again.
     */
    private void publishGrant(SecretReference ref, SecretMetadata metadata, long publishesBefore, long generationBefore) {
        List<String> agents = SecretMetadata.canonicalGrant(metadata.allowedAgents());
        grantCache.asMap().compute(cacheKey(ref), (k, previous) -> {
            if (invalidations.get() != generationBefore) {
                return previous;
            }
            if (previous == null || previous.publishedAt() <= publishesBefore) {
                return new CachedGrant(agents, metadata.checksum(), grantPublishes.incrementAndGet());
            }
            boolean sameState = Objects.equals(previous.revision(), metadata.checksum()) && previous.agents().equals(agents);
            return sameState ? previous : null;
        });
    }

    /**
     * Caches {@code value} under {@code key} unless an invalidation started since
     * {@code generationBefore}; the check and the insertion are one atomic step on
     * the entry.
     */
    private <V> void putUnlessInvalidated(Cache<String, V> target, String key, V value, long generationBefore) {
        target.asMap().compute(key, (k, previous) -> invalidations.get() == generationBefore ? value : previous);
    }

    private static String cacheKey(SecretReference ref) {
        return ref.tenantId() + "/" + ref.keyName();
    }

    /**
     * A secret's agent grant does not admit the access it was resolved for. Never
     * carries a value: the message names the reference, the asker and the fix.
     */
    public static class SecretNotGrantedException extends IllegalStateException {
        public SecretNotGrantedException(String message) {
            super(message);
        }
    }

    /**
     * {@link #requireGranted} met a reference to a secret that does not exist. A
     * {@link SecretNotGrantedException} so that every caller fails closed on it the
     * same way, but a configuration error rather than a refusal: it is raised in
     * {@code warn} mode too, and is not counted in
     * {@code eddi.vault.grant.refusals}.
     */
    public static class SecretMissingException extends SecretNotGrantedException {
        public SecretMissingException(String message) {
            super(message);
        }
    }

    /**
     * A secret whose invalidation did not settle while its grant was to be checked:
     * refused, but transient (a retry succeeds), so a REST caller gets 503 rather
     * than 403 and the grant refusal counter is not touched (#1179).
     */
    public static class SecretChangingException extends SecretNotGrantedException {
        public SecretChangingException(String message) {
            super(message);
        }
    }

    /**
     * Invalidate a specific cache entry (called on secret rotation).
     */
    public void invalidateCache(SecretReference reference) {
        invalidateLocal(reference);
        if (clusterEvents != null) {
            clusterEvents.publish(ClusterEvent.SECRET_CHANGED, Map.of("tenantId", reference.tenantId(), "keyName", reference.keyName()));
        }
    }

    /**
     * The local half of {@link #invalidateCache}: evicts this node's cache and
     * notifies the local listeners, without announcing it — what a node does when
     * ANOTHER node rotated the secret (a received event must never be
     * re-published).
     */
    public void invalidateLocal(SecretReference reference) {
        String cacheKey = cacheKey(reference);
        invalidations.incrementAndGet();
        startInvalidationOf(cacheKey);
        List<InvalidationInterval> intervals = List.copyOf(invalidationIntervals);
        try {
            intervalsStarted(intervals);
            cache.invalidate(cacheKey);
            invalidationStarted();
            grantCache.invalidate(cacheKey);
        } finally {
            finishInvalidationOf(cacheKey);
            intervalsFinished(intervals);
        }
        LOGGER.infof("Cache invalidated for: %s", sanitize(cacheKey));
        fireInvalidationListeners(reference);
    }

    /**
     * Event field marking a {@code SECRET_CHANGED} that changed the agent grant
     * only.
     */
    static final String GRANT_ONLY = "grantOnly";

    /**
     * Event field marking a {@code SECRET_CHANGED} that deleted the secret, so the
     * other nodes also stop keeping its value for their log scrub. After a rotation
     * they keep it: a call still in flight may quote the old value.
     */
    public static final String DELETED = "deleted";

    /**
     * Evicts the cached agent grant of {@code reference}, on every node, and
     * nothing else: for a write that changed {@code allowedAgents} alone. The value
     * and the host list are unchanged, so the plaintext cache and every client
     * built from the secret stay valid; the grant is read again at the next
     * resolution and at the next pre-cache check (#1179). Unlike
     * {@link #invalidateCache}, no invalidation listener runs, so a grant edit does
     * not close the MCP sessions or drop the models that other agents are using. A
     * node of an older version reads the event as a full invalidation, which is
     * merely more than needed.
     */
    public void invalidateGrant(SecretReference reference) {
        invalidateGrantLocal(reference);
        if (clusterEvents != null) {
            clusterEvents.publish(ClusterEvent.SECRET_CHANGED,
                    Map.of("tenantId", reference.tenantId(), "keyName", reference.keyName(), GRANT_ONLY, true));
        }
    }

    /** The local half of {@link #invalidateGrant}. */
    public void invalidateGrantLocal(SecretReference reference) {
        String cacheKey = cacheKey(reference);
        // The generation moves too, so a grant read racing this write is not kept
        // (see grantOf).
        invalidations.incrementAndGet();
        startInvalidationOf(cacheKey);
        try {
            invalidationStarted();
            grantCache.invalidate(cacheKey);
        } finally {
            finishInvalidationOf(cacheKey);
        }
        LOGGER.infof("Grant cache invalidated for: %s", sanitize(cacheKey));
    }

    /**
     * Invalidate all cached secrets (e.g., on master key rotation).
     */
    public void invalidateAll() {
        invalidateAllLocal();
        if (clusterEvents != null) {
            clusterEvents.publish(ClusterEvent.SECRET_CHANGED, Map.of("all", true));
        }
    }

    /** The local half of {@link #invalidateAll}; see {@link #invalidateLocal}. */
    public void invalidateAllLocal() {
        invalidations.incrementAndGet();
        allInvalidations.incrementAndGet();
        List<InvalidationInterval> intervals = List.copyOf(invalidationIntervals);
        try {
            intervalsStarted(intervals);
            cache.invalidateAll();
            grantCache.invalidateAll();
        } finally {
            allInvalidationsFinished.incrementAndGet();
            intervalsFinished(intervals);
        }
        LOGGER.info("All cached secrets invalidated");
        fireInvalidationListeners(null);
    }

    /**
     * Register a listener that is called whenever cached secrets are invalidated.
     * The listener receives the specific {@link SecretReference} that changed, or
     * {@code null} when all secrets are being invalidated. This allows downstream
     * caches to perform surgical eviction.
     *
     * @param listener
     *            a callback that receives the affected SecretReference (or null for
     *            all)
     */
    public void registerInvalidationListener(Consumer<SecretReference> listener) {
        invalidationListeners.add(listener);
    }

    /**
     * Told when a value invalidation (a rotation, a delete, or all secrets) starts,
     * before any cache is evicted, and when its evictions have finished. Unlike an
     * {@link #registerInvalidationListener invalidation listener}, which runs after
     * the evictions, this lets a cache of things fetched with a secret treat the
     * whole interval as in progress: something fetched with the new value while the
     * old grant may still be cached is never served on that grant's strength
     * (#1179). Grant-only writes are not reported.
     */
    public interface InvalidationInterval {
        void started();

        void finished();
    }

    /** Registers {@code interval}; see {@link InvalidationInterval}. */
    public void registerInvalidationInterval(InvalidationInterval interval) {
        invalidationIntervals.add(interval);
    }

    private final List<InvalidationInterval> invalidationIntervals = new CopyOnWriteArrayList<>();

    private static void intervalsStarted(List<InvalidationInterval> intervals) {
        for (InvalidationInterval interval : intervals) {
            try {
                interval.started();
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "A secret invalidation interval failed to start");
            }
        }
    }

    private static void intervalsFinished(List<InvalidationInterval> intervals) {
        for (InvalidationInterval interval : intervals) {
            try {
                interval.finished();
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "A secret invalidation interval failed to finish");
            }
        }
    }

    private void fireInvalidationListeners(SecretReference reference) {
        for (Consumer<SecretReference> listener : invalidationListeners) {
            try {
                listener.accept(reference);
            } catch (Exception e) {
                LOGGER.warnf("Invalidation listener failed: %s", e.getMessage());
            }
        }
    }
}
