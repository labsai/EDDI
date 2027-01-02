/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.org.OrgJobs;
import java.util.concurrent.ConcurrentHashMap;
import io.quarkus.scheduler.Scheduled;
import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionParameterGuard;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.ModelParameterCatalog;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleEndpoint;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.LiteralCredentialGuard;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.SecretCapture;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.VaultReferencePlacement;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.utils.EndpointParameters;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages ChatModel creation, caching, and lookup by type and parameters.
 * <p>
 * Models are cached by (type, parameters) tuple so that identical configs reuse
 * the same model instance. Thread-safe: both caches are Caffeine caches used
 * through their {@code ConcurrentMap} view.
 * <p>
 * Supports both synchronous ({@link ChatModel}) and streaming
 * ({@link StreamingChatModel}) models with separate caches.
 * <p>
 * <b>Both caches are bounded</b> (see {@link #MAX_CACHED_MODELS} /
 * {@link #IDLE_TTL}), like the sibling {@code EmbeddingModelFactory} and
 * {@code EmbeddingStoreFactory}. They must be: the parameter map is the cache
 * key, and {@code LlmTask} has already resolved its Qute templates by the time
 * it gets here, so a task configured with {@code "modelName":
 * "{properties.preferredModel}"} mints one entry — one {@code ChatModel} and
 * its HTTP client — per distinct conversation-derived value. On plain
 * {@code ConcurrentHashMap}s that grew without limit for the lifetime of the
 * process. Eviction only costs a rebuild.
 */
@ApplicationScoped
public class ChatModelRegistry {
    private static final String KEY_INCLUDE_FIRST_AGENT_MESSAGE = "includeFirstAgentMessage";
    private static final String KEY_SYSTEM_MESSAGE = "systemMessage";
    private static final String KEY_PROMPT = "prompt";
    private static final String KEY_LOG_SIZE_LIMIT = "logSizeLimit";
    private static final String KEY_ADD_TO_OUTPUT = "addToOutput";
    private static final String KEY_CONVERT_TO_OBJECT = "convertToObject";
    private static final String KEY_TIMEOUT = "timeout";
    private static final String KEY_LOG_REQUESTS = "logRequests";
    private static final String KEY_LOG_RESPONSES = "logResponses";

    private static final Logger LOGGER = Logger.getLogger(ChatModelRegistry.class);

    /**
     * Per-cache entry ceiling. Higher than the 50 the two sibling factories use
     * because their key is a knowledge base and this one is an LLM <em>task</em> —
     * a deployment has many more of those — while an entry here is a thin client
     * object rather than a database connection.
     */
    static final int MAX_CACHED_MODELS = 200;

    /** Idle time after which a cached model is dropped and rebuilt on next use. */
    static final Duration IDLE_TTL = Duration.ofMinutes(30);

    private final Map<String, Provider<ILanguageModelBuilder>> languageModelApiConnectorBuilders;
    private final GlobalVariableResolver globalVariableResolver;
    private final SecretResolver secretResolver;
    private final VaultHostAllowlist vaultHostAllowlist;

    /**
     * Attached to every model this registry builds, sync and streaming alike. It is
     * the single hook through which an LLM call becomes a span and a set of meters
     * — see {@link LlmTelemetryListener} for why that hook is a listener rather
     * than code inside the decorators.
     */
    private final LlmTelemetryListener telemetryListener;
    private final Cache<ModelCacheKey, ChatModel> modelCacheStore = newModelCache();
    private final Cache<ModelCacheKey, StreamingChatModel> streamingModelCacheStore = newModelCache();
    /**
     * The {@code ConcurrentMap} views of the two caches above. Everything below
     * reads and writes through these — the view honours the size bound, the TTL and
     * the removal listener, and keeps {@code keySet().iterator().remove()}
     * available for the targeted secret eviction in {@link #evictMatching}.
     */
    private final Map<ModelCacheKey, ChatModel> modelCache = modelCacheStore.asMap();
    private final Map<ModelCacheKey, StreamingChatModel> streamingModelCache = streamingModelCacheStore.asMap();

    private static <T> Cache<ModelCacheKey, T> newModelCache() {
        return Caffeine.newBuilder()
                .maximumSize(MAX_CACHED_MODELS)
                .expireAfterAccess(IDLE_TTL)
                .<ModelCacheKey, T>removalListener((key, value, cause) -> closeIfCloseable(value, cause))
                .build();
    }

    /**
     * Release provider resources held by a model that has just left a cache.
     * <p>
     * No langchain4j chat model implements {@link AutoCloseable} today, so this is
     * inert — but a bounded cache that drops a model holding an HTTP connection
     * pool would leak it, and this is the one place that knows the model is gone.
     * {@link RemovalCause#REPLACED} is deliberately excluded: the caller that
     * received the superseded instance may still be mid-turn with it.
     */
    private static void closeIfCloseable(Object value, RemovalCause cause) {
        if (cause == RemovalCause.REPLACED || !(value instanceof AutoCloseable closeable)) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            LOGGER.debugf("Failed to close evicted model (%s): %s", cause, e.getMessage());
        }
    }

    /**
     * Bumped by every cache invalidation — secret rotation, targeted secret
     * eviction, and global-variable edits. A build snapshots this before it
     * resolves any global or vault value and re-checks it before publishing, so a
     * model built from values that a concurrent invalidation has since made stale
     * is never cached. This is process-wide registry state, not per-conversation
     * state, so it is safe on this singleton.
     */
    private final AtomicLong invalidationGeneration = new AtomicLong();

    /**
     * Serializes a build's publish decision against a concurrent invalidation. The
     * publish path holds it for "re-check the generation, then {@code put}"; every
     * invalidation path holds it for "bump the generation, then
     * {@code clear}/evict". Without it the re-check would itself be a
     * check-then-act — an invalidation landing between the check and the
     * {@code put} would leave a stale model cached — which is exactly the defect
     * this guards against.
     */
    private final Object publishLock = new Object();

    /**
     * Cluster mode only: when each cached model was built. A model is otherwise
     * kept for as long as it is used ({@code expireAfterAccess}), so a busy model
     * built with a since-rotated key lived for ever on a node that missed the
     * rotation event. {@link #expireOldModels} rebuilds every model older than
     * {@code eddi.cluster.model-cache.max-age} (15 min) — the bound on how long a
     * lost event can matter. Empty, and never consulted, on a single node.
     */
    private final Map<ModelCacheKey, Long> builtAtMillis = new ConcurrentHashMap<>();

    /** Field-injected; null in tests built with {@code new}. */
    @Inject
    ClusterConfig clusterConfig;

    /**
     * Where the credentials handed to a client are recorded for by-value error
     * scrubbing. Field-injected; null in tests built with {@code new}.
     */
    @Inject
    ResolvedCredentials resolvedCredentials;

    /**
     * Which parameters each model version rejects or ignores. Loaded with the
     * registry, so a malformed catalog fails startup rather than a turn.
     */
    private final ModelParameterCatalog parameterCatalog = ModelParameterCatalog.defaultCatalog();

    /**
     * When true (the default), a parameter the catalog says the configured model
     * rejects is removed before the model is built, with a warning; when false it
     * is only warned about and still sent. Field-injected so that registries
     * constructed directly (tests) get the production default.
     */
    @Inject
    @ConfigProperty(name = "eddi.llm.parameter-catalog.drop-rejected", defaultValue = "true")
    boolean dropRejectedParameters = true;

    /**
     * Says whether the deployment-wide variables are administrator-only; see
     * {@link RestrictedProviderPointing}. Field-injected: a registry constructed
     * directly (tests) has none and treats every variable as editor-writable.
     */
    @Inject
    WorkspaceSettings workspaceSettings;

    /** Field-injected; null in a registry constructed directly (tests). */
    @Inject
    LiteralCredentialGuard literalCredentialGuard;

    @Inject
    ChatModelRegistry(Map<String, Provider<ILanguageModelBuilder>> languageModelApiConnectorBuilders,
            GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver,
            LlmTelemetryListener telemetryListener, VaultHostAllowlist vaultHostAllowlist) {
        this.languageModelApiConnectorBuilders = languageModelApiConnectorBuilders;
        this.globalVariableResolver = globalVariableResolver;
        this.secretResolver = secretResolver;
        this.telemetryListener = telemetryListener;
        this.vaultHostAllowlist = vaultHostAllowlist;
    }

    /**
     * Task parameters that never reach a builder: the prompts, and settings the
     * task itself consumes. Removed before the cache key is built, so they are
     * neither resolved nor subject to {@link VaultReferencePlacement} — a prompt
     * may quote reference-shaped text.
     */
    public static final Set<String> NON_MODEL_PARAMETERS = Set.of(KEY_INCLUDE_FIRST_AGENT_MESSAGE, "emptyInputPrompt", KEY_SYSTEM_MESSAGE, KEY_PROMPT,
            KEY_LOG_SIZE_LIMIT, KEY_ADD_TO_OUTPUT, KEY_CONVERT_TO_OBJECT);

    /**
     * Refuses the build when a referenced secret's {@code allowedHosts} does not
     * name a configured endpoint. Checked before the vault references are resolved,
     * so that a secret restricted to {@code api.openai.com} is never handed to a
     * builder pointed elsewhere.
     * <p>
     * Every parameter that names an endpoint ({@link EndpointParameters}) and is
     * set is checked, not only the one the builder reads: which key that is depends
     * on the provider, so a configuration carrying an allowed {@code baseUrl} and
     * an attacker's {@code endpoint} must not pass on the strength of the one it
     * does not use. A configuration with none still has a destination: the
     * provider's own default endpoint, which
     * {@link ILanguageModelBuilder#defaultEndpoint} names and which is checked the
     * same way. The editor chooses the provider {@code type}, so a vendor's fixed
     * host is an editor-chosen destination too.
     *
     * @param params
     *            the builder parameters with global variables resolved and vault
     *            references still in place
     */
    private void requireSecretsAllowedAt(String type, ILanguageModelBuilder modelBuilder, Map<String, String> params) {
        for (Map.Entry<String, String> parameter : params.entrySet()) {
            String endpoint = parameter.getValue();
            if (EndpointParameters.isEndpointKey(parameter.getKey()) && endpoint != null && !endpoint.isBlank()) {
                vaultHostAllowlist.requireAllowed(params, endpoint, "LLM provider '" + type + "'");
            }
        }
        // The builder's own default: the vendor's fixed host, or the host a parameter
        // selects (an OpenAI-compatible preset's region, Bedrock's region). Checked
        // even when an endpoint key is set: a key the builder does not read (an
        // OpenAI-compatible preset reads only baseUrl) must not stand in for the URL
        // it does use. A builder reports no default once the key it reads is set.
        // A fixed vendor host is not exempt: the editor picks the type, so a key
        // restricted to one vendor must not go to another by switching the type and
        // leaving the endpoint out. A secret without allowedHosts passes as before.
        String defaultEndpoint = modelBuilder.defaultEndpoint(params);
        if (defaultEndpoint != null && !defaultEndpoint.isBlank()) {
            vaultHostAllowlist.requireAllowed(params, defaultEndpoint, "LLM provider '" + type + "'");
        }
    }

    /**
     * The parameters with every {@code ${vars:…}} expanded and every
     * {@code ${vault:…}} still a reference: what the grant is checked against, what
     * the model is cached under and what it is built from. Using one snapshot for
     * all three binds a cached model to the credential it was checked for, so an
     * edit that repoints a variable to another secret misses the cache instead of
     * handing out a model built with the old one (#1179). Parameters that carry no
     * reference at all skip the expansion.
     */
    private Map<String, String> expandVariables(Map<String, String> filteredParams) {
        for (String value : filteredParams.values()) {
            if (value != null && value.contains("${")) {
                return globalVariableResolver.resolveAll(filteredParams);
            }
        }
        return filteredParams;
    }

    /**
     * Refuses a restricted provider that a variable an editor can write points
     * somewhere. On the parameters as written, before the expansion hides where a
     * value came from, and before the cache lookup.
     */
    private void requireNotSteerable(String type, Map<String, String> filteredParams) throws RestrictedProviderPointing.SteerableException {
        RestrictedProviderPointing.require(type, filteredParams, workspaceSettings != null && workspaceSettings.isEnforcing());
    }

    /**
     * Refuses a restricted provider pointed by a template that reads a variable an
     * editor can write. For the caller that templates parameters, on the text the
     * configuration writes: {@link #getOrCreate} sees only what it rendered to.
     * Refuses, for any provider, a literal credential whose endpoint such a
     * variable decides ({@link LiteralCredentialGuard}) — here for the same reason:
     * a rendered credential looks like a literal.
     */
    void requireNotSteeredByTemplate(String type, Map<String, String> configured) throws RestrictedProviderPointing.SteerableException {
        requireNotSteeredByTemplate(type, type, configured);
    }

    /**
     * For a caller that already resolved the type.
     *
     * @param configuredType
     *            the type as the configuration writes it, where a variable still
     *            shows
     */
    void requireNotSteeredByTemplate(String type, String configuredType, Map<String, String> configured)
            throws RestrictedProviderPointing.SteerableException {
        RestrictedProviderPointing.requireNoTemplatedVariable(type, configured, workspaceSettings != null && workspaceSettings.isEnforcing());
        requireLiteralCredentialStays(configuredType, configured);
    }

    /**
     * Refuses a literal credential whose destination an editor's variable decides,
     * on the text the configuration writes. For a caller that passes its parameters
     * to {@link #getOrCreate} without templating them: a model-backed guardrail, a
     * knowledge base's companion-text model.
     */
    public void requireLiteralCredentialStays(String type, Map<String, String> configured) throws RestrictedProviderPointing.SteerableException {
        Optional<String> steered = literalCredentialGuard == null ? Optional.empty() : literalCredentialGuard.steeredDestination(type, configured);
        if (steered.isPresent()) {
            throw new RestrictedProviderPointing.SteerableException(LiteralCredentialGuard.refusal("LLM provider \"" + type + "\"", steered.get()));
        }
    }

    /**
     * {@code params} with their {@code ${vars:…}} expanded as a build expands them
     * ({@link #expandVariables}), vault references left as references: for a caller
     * that prices or keys on the model before it is built (the modality bridge).
     * Pass the parameters that name the model and its endpoint, never a credential.
     * <p>
     * The one place an expansion leaves the registry, so it asks first what a build
     * asks: once expanded, a value no longer shows that a variable held it.
     *
     * @throws RestrictedProviderPointing.SteerableException
     *             when {@code type} is restricted and a variable an editor can
     *             write points it
     */
    Map<String, String> withVariablesExpanded(String type, Map<String, String> params) throws RestrictedProviderPointing.SteerableException {
        requireNotSteerable(type, params);
        return expandVariables(params);
    }

    /**
     * Refuses {@code access} a model whose expanded parameters name a vault secret
     * it is not granted. Runs before the cache lookup; see {@link #getOrCreate}.
     */
    private void requireGranted(String type, Map<String, String> expandedParams, SecretAccess access) {
        secretResolver.requireGranted(builderParams(expandedParams), access, "LLM provider '" + type + "'");
    }

    /**
     * Refuses the build when a vault reference sits in a parameter the builder does
     * not treat as a credential — see {@link VaultReferencePlacement}. Runs after
     * global variables are expanded (a variable may hold a reference) and before
     * anything is resolved, so neither the model nor its telemetry ever sees the
     * plaintext.
     */
    private static void requireReferencesInCredentialKeys(String type, ILanguageModelBuilder modelBuilder, Map<String, String> params) {
        VaultReferencePlacement.require(params, modelBuilder.secretParameters(), "LLM provider '" + type + "'");
    }

    /**
     * Resolves the vault references of {@code params} and puts the plaintext of
     * each into {@code captured}, and the short members of a vaulted header or
     * query map into {@code heldOnly}, at the point of substitution — see
     * {@link SecretCapture}, shared with the embedding-model and store factories.
     */
    private Map<String, String> resolveCapturing(Map<String, String> params, List<String> captured, List<String> heldOnly,
                                                 SecretAccess access) {
        return SecretCapture.resolve(secretResolver, params, captured, heldOnly, Set.of(), access);
    }

    /**
     * Remembers the plaintexts just handed to a client, so the task-error and
     * fallback paths can scrub a provider error of them by value. See
     * {@link ResolvedCredentials}.
     */
    private void recordCredentials(List<String> captured) {
        if (resolvedCredentials != null) {
            resolvedCredentials.record(captured);
        }
    }

    /**
     * Builds the model with the plaintexts it holds: every failure it raises is
     * pinned to them ({@code ResolvedCredentials#pin}), so the task-error digest,
     * the fallback summary and the lifecycle error output, each handed that
     * failure, remove them — also after this model was evicted or its reference
     * rotated, and without depending on when the model is collected.
     * {@code heldOnly} — short members of a vaulted header or query map — is pinned
     * and recorded against the model too, but never process-wide, so it withholds
     * this model's failures and no other agent's.
     */
    private void recordCredentials(Object model, List<String> captured, List<String> heldOnly) {
        if (resolvedCredentials != null) {
            resolvedCredentials.record(model, captured);
            resolvedCredentials.recordHeld(model, heldOnly);
        }
        List<String> held = new ArrayList<>(captured);
        held.addAll(heldOnly);
        if (model instanceof ObservableChatModel observable) {
            observable.pinFailuresTo(resolvedCredentials, held);
        } else if (model instanceof ObservableStreamingChatModel observable) {
            observable.pinFailuresTo(resolvedCredentials, held);
        }
    }

    /**
     * Cluster mode: evicts models built longer ago than
     * {@code eddi.cluster.model-cache.max-age}, busy or not, so a rotated key
     * reaches every node within that bound even if its event was lost.
     */
    @Scheduled(every = "60s", delayed = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void expireOldModels() {
        OrgJobs.run("job:ChatModelRegistry.expireOldModels", () -> expireOldModelsBound());
    }

    private void expireOldModelsBound() {
        if (clusterConfig == null || !clusterConfig.isNats() || builtAtMillis.isEmpty()) {
            return;
        }
        long cutoff = System.currentTimeMillis() - clusterConfig.modelCacheMaxAge().toMillis();
        int evicted = 0;
        synchronized (publishLock) {
            for (var entry : builtAtMillis.entrySet()) {
                ModelCacheKey key = entry.getKey();
                boolean cached = modelCache.containsKey(key) || streamingModelCache.containsKey(key);
                if (!cached) {
                    builtAtMillis.remove(key, entry.getValue());
                } else if (entry.getValue() < cutoff) {
                    modelCache.remove(key);
                    streamingModelCache.remove(key);
                    builtAtMillis.remove(key, entry.getValue());
                    evicted++;
                }
            }
        }
        if (evicted > 0) {
            LOGGER.infof("Rebuilding %d cached model(s) older than %s (eddi.cluster.model-cache.max-age)", evicted,
                    clusterConfig.modelCacheMaxAge());
        }
    }

    /**
     * Register for write-through cache invalidation: when vault secrets are written
     * or rotated, evict affected model instances so they are rebuilt with the new
     * API key on next use. Surgical: only models whose parameters contain the
     * changed vault reference are evicted.
     */
    @PostConstruct
    void registerSecretInvalidation() {
        secretResolver.registerInvalidationListener(this::invalidateForSecret);
        globalVariableResolver.registerInvalidationListener(() -> {
            synchronized (publishLock) {
                invalidationGeneration.incrementAndGet();
                int total = modelCache.size() + streamingModelCache.size();
                modelCache.clear();
                streamingModelCache.clear();
                if (total > 0) {
                    LOGGER.infof("Invalidated all %d model(s) due to global variable change", total);
                }
            }
        });
        LOGGER.info("ChatModelRegistry registered for secret and global variable invalidation events");
    }

    /**
     * Get or create a ChatModel for the given type and processed parameters.
     * Parameters are filtered to remove non-model keys before cache lookup.
     * <p>
     * The filtered map is the cache key, so anything that shapes the constructed
     * model necessarily shapes its identity. {@code timeout}, {@code logRequests}
     * and {@code logResponses} are part of that map: {@code timeout} is consumed by
     * the provider builders and all three are consumed by
     * {@link ObservableChatModel}, so two tasks differing only in those settings
     * must get two different model instances.
     * <p>
     * The lookup is a single {@code get} rather than {@code containsKey} followed
     * by {@code get}: the cache is cleared from other threads (secret rotation,
     * global variable edits), and a clear landing between the two calls made this
     * method return {@code null} to callers that hand the result straight to
     * {@code chat(...)}. A miss simply falls through to construction.
     * <p>
     * A freshly built model is published to the cache only if no invalidation raced
     * the build — see {@link #publishIfCurrent}.
     * <p>
     * The cache is keyed on the parameters with their global variables expanded and
     * their vault references unresolved, so two agents whose configurations name
     * the same key share one model, built with whichever asked first.
     * {@code access} is therefore checked against every vault secret those
     * parameters name BEFORE the lookup, on every call, hit or miss (#1179); a
     * variable repointed to another secret is another key.
     *
     * @param access
     *            the agent (or other caller) the model is for; see
     *            {@link SecretAccess}
     * @throws SecretResolver.SecretNotGrantedException
     *             when a referenced secret is not granted to {@code access}
     */
    public ChatModel getOrCreate(String type, Map<String, String> processedParams, SecretAccess access) throws UnsupportedLlmTaskException {

        var filteredParams = filterParams(processedParams);
        var timeoutMs = filteredParams.get(KEY_TIMEOUT);

        requireNotSteerable(type, filteredParams);
        var expandedParams = expandVariables(filteredParams);
        requireGranted(type, expandedParams, access);
        var cacheKey = new ModelCacheKey(type, cacheKeyParams(type, expandedParams));
        // The logging flags as the cache key sees them: a "${vars:…}" flag and the
        // literal it expands to share one cached model, so the model must honour the
        // expanded value, not the raw reference (which parses as false).
        var logReq = expandedParams.get(KEY_LOG_REQUESTS);
        var logResp = expandedParams.get(KEY_LOG_RESPONSES);

        ChatModel cached = modelCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        if (!languageModelApiConnectorBuilders.containsKey(type)) {
            throw new UnsupportedLlmTaskException(String.format("Type \"%s\" is not supported", type));
        }

        warnAboutRejectedTimeout(type, processedParams.get(KEY_TIMEOUT), timeoutMs);

        // Snapshot the invalidation generation BEFORE resolving values: it is the
        // resolved global/secret values that a concurrent rotation or edit makes stale,
        // so publishIfCurrent refuses to cache this model if the generation moves while
        // it is being built.
        long generationAtBuildStart = invalidationGeneration.get();

        // Vault secrets of the expansion the grant was checked against and the model
        // is cached under (late-binding: after Qute, before builder.build())
        var resolvedParams = builderParams(expandedParams);
        ConnectionParameterGuard.rejectConnectionReferences(resolvedParams);
        var modelBuilder = languageModelApiConnectorBuilders.get(type).get();
        requireReferencesInCredentialKeys(type, modelBuilder, resolvedParams);
        requireSecretsAllowedAt(type, modelBuilder, resolvedParams);
        List<String> captured = new ArrayList<>();
        List<String> heldOnly = new ArrayList<>();
        resolvedParams = SecretResolver.requireResolved(resolveCapturing(resolvedParams, captured, heldOnly, access),
                "LLM provider '" + type + "'");
        recordCredentials(captured);
        resolvedParams = adaptToModel(type, resolvedParams);
        modelBuilder.warnAboutUnrecognisedParameters(type, resolvedParams);
        var rawModel = modelBuilder.build(resolvedParams);
        var model = ObservableChatModel.wrap(rawModel, type, timeoutMs, logReq, logResp, telemetryListener,
                telemetryProvider(type, resolvedParams));
        recordCredentials(model, captured, heldOnly);
        publishIfCurrent(modelCache, cacheKey, model, generationAtBuildStart);

        return model;
    }

    /**
     * The parameters of a model this registry does not build itself — the modality
     * bridge's transcription model — with the same guards {@link #getOrCreate}
     * applies before a build, in the same order: the grant check for
     * {@code access}, no connection references, vault references only in the
     * credential keys of {@code type}'s chat builder, the secrets' host allow-lists
     * for the endpoint, then resolution. The plaintexts are recorded with
     * {@link ResolvedCredentials} so a provider error that echoes one is scrubbed.
     * Never cached: the caller builds and drops its model per use.
     *
     * @param type
     *            a registered chat provider type whose credential keys and default
     *            endpoint apply (e.g. {@code openai})
     * @return the builder parameters with every reference resolved
     * @throws UnsupportedLlmTaskException
     *             when {@code type} is not a registered provider
     * @throws SecretResolver.SecretNotGrantedException
     *             when a referenced secret is not granted to {@code access}
     */
    public Map<String, String> resolveForSideModel(String type, Map<String, String> processedParams, SecretAccess access)
            throws UnsupportedLlmTaskException {
        if (!languageModelApiConnectorBuilders.containsKey(type)) {
            throw new UnsupportedLlmTaskException(String.format("Type \"%s\" is not supported", type));
        }
        var filteredParams = filterParams(processedParams);
        requireNotSteerable(type, filteredParams);
        var expandedParams = expandVariables(filteredParams);
        requireGranted(type, expandedParams, access);
        var resolvedParams = builderParams(expandedParams);
        ConnectionParameterGuard.rejectConnectionReferences(resolvedParams);
        var modelBuilder = languageModelApiConnectorBuilders.get(type).get();
        requireReferencesInCredentialKeys(type, modelBuilder, resolvedParams);
        requireSecretsAllowedAt(type, modelBuilder, resolvedParams);
        List<String> captured = new ArrayList<>();
        List<String> heldOnly = new ArrayList<>();
        resolvedParams = SecretResolver.requireResolved(resolveCapturing(resolvedParams, captured, heldOnly, access),
                "LLM provider '" + type + "'");
        recordCredentials(captured);
        return resolvedParams;
    }

    /**
     * Get or create a StreamingChatModel for the given type and parameters. Returns
     * {@code null} if the builder does not support streaming.
     * <p>
     * As on the sync path, {@code timeout}/{@code logRequests}/{@code logResponses}
     * are part of the cache key. {@code timeout} reaches the streaming builder and
     * becomes the provider's streaming HTTP request/read timeout; the logging flags
     * wrap the model in {@link ObservableStreamingChatModel} so they are honoured
     * uniformly, including for providers whose streaming builder has no logging
     * switch of its own.
     * <p>
     * The lookup is a single {@code get} for the same reason as on the sync path —
     * a concurrent cache clear must never turn a hit into a {@code null} return,
     * which callers would mistake for "streaming unsupported".
     * <p>
     * {@code access} is checked before the lookup, as on the sync path.
     */
    StreamingChatModel getOrCreateStreaming(String type, Map<String, String> processedParams, SecretAccess access)
            throws UnsupportedLlmTaskException {

        var filteredParams = filterParams(processedParams);
        requireNotSteerable(type, filteredParams);
        var expandedParams = expandVariables(filteredParams);
        requireGranted(type, expandedParams, access);
        var cacheKey = new ModelCacheKey(type, cacheKeyParams(type, expandedParams));
        // Expanded, as on the sync path, so the wrapper matches the cache key.
        var logReq = expandedParams.get(KEY_LOG_REQUESTS);
        var logResp = expandedParams.get(KEY_LOG_RESPONSES);

        StreamingChatModel cached = streamingModelCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        if (!languageModelApiConnectorBuilders.containsKey(type)) {
            throw new UnsupportedLlmTaskException(String.format("Type \"%s\" is not supported", type));
        }

        warnAboutRejectedTimeout(type, processedParams.get(KEY_TIMEOUT), filteredParams.get(KEY_TIMEOUT));

        try {
            // Snapshot the invalidation generation before resolving values a concurrent
            // invalidation could make stale (see publishIfCurrent), as on the sync path.
            long generationAtBuildStart = invalidationGeneration.get();

            // Vault secrets of the expansion the grant was checked against and the model
            // is cached under (late-binding: after Qute, before builder.build())
            var resolvedParams = builderParams(expandedParams);
            ConnectionParameterGuard.rejectConnectionReferences(resolvedParams);
            var modelBuilder = languageModelApiConnectorBuilders.get(type).get();
            requireReferencesInCredentialKeys(type, modelBuilder, resolvedParams);
            requireSecretsAllowedAt(type, modelBuilder, resolvedParams);
            List<String> captured = new ArrayList<>();
            List<String> heldOnly = new ArrayList<>();
            resolvedParams = SecretResolver.requireResolved(resolveCapturing(resolvedParams, captured, heldOnly, access),
                    "LLM provider '" + type + "'");
            recordCredentials(captured);
            resolvedParams = adaptToModel(type, resolvedParams);
            modelBuilder.warnAboutUnrecognisedParameters(type, resolvedParams);
            var rawModel = modelBuilder.buildStreaming(resolvedParams);
            var model = ObservableStreamingChatModel.wrap(rawModel, type, logReq, logResp, telemetryListener,
                    telemetryProvider(type, resolvedParams));
            recordCredentials(model, captured, heldOnly);
            publishIfCurrent(streamingModelCache, cacheKey, model, generationAtBuildStart);
            return model;
        } catch (UnsupportedOperationException e) {
            LOGGER.debugf("Streaming not supported for type '%s', falling back to sync", type);
            return null;
        }
    }

    /**
     * Apply {@link ModelParameterCatalog} to the resolved parameters of one build:
     * remove what the configured model rejects (unless
     * {@code eddi.llm.parameter-catalog.drop-rejected=false}) and warn once per
     * finding. Runs on the cache miss only, so the warnings do not repeat on every
     * turn. Only keys, the model id and the rule's note are logged — never a
     * parameter value, which can be a credential.
     */
    private Map<String, String> adaptToModel(String type, Map<String, String> resolvedParams) {
        var adapted = parameterCatalog.adapt(type, resolvedParams, dropRejectedParameters);
        for (var finding : adapted.findings()) {
            if (finding.migratedTo() != null) {
                LOGGER.warnv("LLM parameter ''{0}'' is not accepted by {1} model ''{2}'': {3} (sent as ''{4}'' instead)",
                        sanitize(finding.key()), sanitize(type), sanitize(finding.model()), finding.note(),
                        sanitize(finding.migratedTo()));
            } else if (finding.removed()) {
                LOGGER.warnv("LLM parameter ''{0}'' was not sent to {1} model ''{2}'': {3} "
                        + "(set eddi.llm.parameter-catalog.drop-rejected=false to send it anyway)",
                        sanitize(finding.key()), sanitize(type), sanitize(finding.model()), finding.note());
            } else if (finding.effect() == ModelParameterCatalog.Effect.REJECTED) {
                LOGGER.warnv("LLM parameter ''{0}'' is rejected by {1} model ''{2}'' and will likely fail the request: {3}",
                        sanitize(finding.key()), sanitize(type), sanitize(finding.model()), finding.note());
            } else {
                LOGGER.warnv("LLM parameter ''{0}'' has no effect on {1} model ''{2}'': {3}",
                        sanitize(finding.key()), sanitize(type), sanitize(finding.model()), finding.note());
            }
        }
        return adapted.parameters();
    }

    /**
     * Publish a freshly built model to its cache only if no invalidation has
     * occurred since the build started.
     * <p>
     * The model was constructed from global-variable and vault-secret values
     * resolved after {@code generationAtBuildStart} was snapshotted. If the
     * generation has moved since, a secret rotation or global-variable edit landed
     * while the model was being built, so those resolved values — and therefore
     * this model — may be stale: it must not enter the cache, where later turns
     * would keep reusing it until the next unrelated invalidation. The current
     * caller still receives this instance for its own turn (its build began before
     * the rotation committed — an unavoidable, one-turn window); the next lookup
     * misses and rebuilds from current values.
     * <p>
     * The re-check and the {@code put} run under {@link #publishLock}, which every
     * invalidation path also holds around its generation bump and clear/evict, so
     * the two cannot interleave — closing the check-then-act window that a bare
     * re-check would leave open. The generation is a coarse, registry-wide signal:
     * an unrelated invalidation may cause a model to be rebuilt needlessly, which
     * is wasteful but always correct.
     */
    private <T> void publishIfCurrent(Map<ModelCacheKey, T> cache, ModelCacheKey cacheKey, T model,
                                      long generationAtBuildStart) {
        synchronized (publishLock) {
            if (invalidationGeneration.get() == generationAtBuildStart) {
                cache.put(cacheKey, model);
                if (clusterConfig != null && clusterConfig.isNats()) {
                    builtAtMillis.put(cacheKey, System.currentTimeMillis());
                }
            } else {
                LOGGER.debugf("Model built while an invalidation landed — not caching it; the next use rebuilds");
            }
        }
    }

    /**
     * Build the cache key / model-identity map: remove all props that do not shape
     * the constructed model, and normalise {@code timeout}.
     * <p>
     * Only keys that shape nothing may be removed here. {@code timeout},
     * {@code logRequests} and {@code logResponses} are <em>not</em> among them:
     * {@code timeout} is read by every provider builder and all three are read by
     * {@link ObservableChatModel}/{@link ObservableStreamingChatModel}. Stripping
     * them dropped them from the cache key, so a task configured with a
     * {@code timeout} silently received a timeout-free model whenever a task with
     * otherwise identical parameters happened to be built first.
     */
    private Map<String, String> filterParams(Map<String, String> processedParams) {
        var returnMap = new HashMap<>(processedParams);
        NON_MODEL_PARAMETERS.forEach(returnMap::remove);
        normalizeTimeout(returnMap);
        return returnMap;
    }

    /**
     * The parameters a model is cached under. An {@code openai-compatible}
     * endpoint's capability flags ({@code jsonMode}, {@code jsonModeWithTools},
     * {@code vision}) shape each request, never the model instance, so two tasks on
     * one endpoint that differ only in those flags share one model. Everything else
     * — including {@code serverName}, which the telemetry decorator bakes in —
     * stays in the key.
     */
    static Map<String, String> cacheKeyParams(String type, Map<String, String> filteredParams) {
        if (!OpenAiCompatibleEndpoint.isType(type)) {
            return filteredParams;
        }
        var keyParams = new HashMap<>(filteredParams);
        OpenAiCompatibleEndpoint.CAPABILITY_KEYS.forEach(keyParams::remove);
        return keyParams;
    }

    /**
     * The provider name telemetry reports: an {@code openai-compatible} endpoint's
     * bounded {@code serverName}; {@code null} (the default resolution) for every
     * other type.
     */
    static String telemetryProvider(String type, Map<String, String> resolvedParams) {
        return OpenAiCompatibleEndpoint.isType(type) ? OpenAiCompatibleEndpoint.telemetryName(resolvedParams) : null;
    }

    /**
     * Normalise a stored {@code timeout} at the single boundary that feeds both the
     * cache key and the provider builders.
     * <p>
     * The builders parse the value with an unguarded {@code Long.parseLong}, so a
     * stored {@code " "}, {@code "30s"} or {@code "0"} would abort {@code build()}
     * on every turn of that agent. Those values were previously tolerated (their
     * only consumer, {@link ObservableChatModel#wrap}, guards blank, swallows
     * {@link NumberFormatException} and drops non-positive durations), and stored
     * configs get no migration — so the same tolerance is applied here: trim, and
     * drop the key entirely when it is blank, non-numeric or non-positive.
     * <p>
     * Normalising before the key is built also means {@code "5000"} and
     * {@code " 5000 "} are one cached model rather than two.
     */
    private static void normalizeTimeout(Map<String, String> params) {
        String raw = params.get(KEY_TIMEOUT);
        if (raw == null) {
            return;
        }
        String trimmed = raw.trim();
        if (!trimmed.isEmpty()) {
            try {
                long millis = Long.parseLong(trimmed);
                if (millis > 0) {
                    params.put(KEY_TIMEOUT, Long.toString(millis));
                    return;
                }
            } catch (NumberFormatException ignored) {
                // falls through to removal below
            }
        }
        params.remove(KEY_TIMEOUT);
    }

    /**
     * Warn once per constructed model when a stored {@code timeout} was rejected by
     * {@link #normalizeTimeout}. Deliberately emitted on the build path only — a
     * warning on every cache hit would repeat on every turn. The registry has no
     * task identity, so the model type is the most specific context available.
     */
    private static void warnAboutRejectedTimeout(String type, String rawTimeout, String normalizedTimeout) {
        if (rawTimeout != null && normalizedTimeout == null) {
            LOGGER.warnf("Ignoring unusable 'timeout' parameter '%s' for model type '%s' — expected a positive number of "
                    + "milliseconds; the model is built without a provider timeout", sanitize(rawTimeout), sanitize(type));
        }
    }

    /**
     * The parameter map actually handed to a provider builder.
     * <p>
     * {@code logRequests}/{@code logResponses} are removed: the provider builders
     * turn them into langchain4j's {@code LoggingHttpClient}, which writes the
     * entire request and response body to the application log at INFO with no
     * truncation — full prompts, full conversation history, full model output.
     * EDDI's own {@link ObservableChatModel}/{@link ObservableStreamingChatModel}
     * already honour both flags and deliberately truncate to 200/500 chars, so they
     * stay the single logging path. The flags remain part of the cache key above,
     * because they still change which model instance a task gets.
     */
    private static Map<String, String> builderParams(Map<String, String> filteredParams) {
        var builderMap = new HashMap<>(filteredParams);
        builderMap.remove(KEY_LOG_REQUESTS);
        builderMap.remove(KEY_LOG_RESPONSES);
        return builderMap;
    }

    /**
     * Evict cached model instances affected by a secret change.
     * <p>
     * When {@code reference} is non-null (single secret changed), scan cache
     * entries and evict only those whose parameter values contain a vault reference
     * to the changed secret — either short form ({@code ${vault:keyName}}) or full
     * form ({@code ${vault:tenantId/keyName}}). Also matches the legacy
     * {@code ${eddivault:...}} prefix for backward compatibility.
     * <p>
     * When {@code reference} is null (DEK/KEK rotation — all secrets affected),
     * clear everything.
     * <p>
     * The whole event runs under {@link #publishLock} and first bumps
     * {@link #invalidationGeneration}, so a build whose secret resolution overlaps
     * this rotation cannot publish its now-stale model afterwards (see
     * {@link #publishIfCurrent}). One bump covers both the full-clear and the
     * targeted {@link #evictMatching} paths.
     *
     * @param reference
     *            the changed secret, or null for full invalidation
     */
    void invalidateForSecret(SecretReference reference) {
        synchronized (publishLock) {
            invalidationGeneration.incrementAndGet();

            if (reference == null) {
                // Full invalidation (DEK/KEK rotation)
                int total = modelCache.size() + streamingModelCache.size();
                modelCache.clear();
                streamingModelCache.clear();
                if (total > 0) {
                    LOGGER.infof("Invalidated all %d model(s) due to bulk secret rotation", total);
                }
                return;
            }

            // Build the vault reference forms to search for in cached parameters.
            // New canonical form: ${vault:tenantId/keyName} — always valid
            String fullRef = "${vault:" + reference.tenantId() + "/" + reference.keyName() + "}";
            // Legacy form: ${eddivault:tenantId/keyName} — for backward compat
            String legacyFullRef = "${eddivault:" + reference.tenantId() + "/" + reference.keyName() + "}";
            // Short form: ${vault:keyName} — only valid for the default tenant.
            // The short form always resolves to "default", so a non-default tenant's
            // secret must NOT match short-form references (that would be a false positive).
            String shortRef = SecretReference.DEFAULT_TENANT.equals(reference.tenantId())
                    ? "${vault:" + reference.keyName() + "}"
                    : null;
            String legacyShortRef = SecretReference.DEFAULT_TENANT.equals(reference.tenantId())
                    ? "${eddivault:" + reference.keyName() + "}"
                    : null;

            int evicted = evictMatching(modelCache, fullRef, legacyFullRef, shortRef, legacyShortRef)
                    + evictMatching(streamingModelCache, fullRef, legacyFullRef, shortRef, legacyShortRef);

            if (evicted > 0) {
                LOGGER.infof("Evicted %d model(s) using secret '%s/%s'",
                        evicted, sanitize(reference.tenantId()), sanitize(reference.keyName()));
            }
        }
    }

    /**
     * Scan a cache and remove entries whose parameter values contain any of the
     * given vault reference forms (new and legacy prefixes) — or any
     * {@code ${vars:...}} reference.
     * <p>
     * The cache key holds the parameters with global variables expanded, so a vault
     * reference reached through a variable is matched here directly. A variable the
     * expansion left unresolved still evicts its model: not knowing which secret it
     * stands for, a rebuild is cheap and a stale credentialed client is not.
     */
    private <T> int evictMatching(Map<ModelCacheKey, T> cache, String... refs) {
        int count = 0;
        Iterator<ModelCacheKey> it = cache.keySet().iterator();
        while (it.hasNext()) {
            ModelCacheKey key = it.next();
            if (parametersContainRef(key.parameters(), refs)) {
                it.remove();
                count++;
            }
        }
        return count;
    }

    private static boolean parametersContainRef(Map<String, String> params, String... refs) {
        for (String value : params.values()) {
            if (value == null)
                continue;
            if (GlobalVariableResolver.containsReference(value)) {
                return true;
            }
            for (String ref : refs) {
                if (ref != null && value.contains(ref)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Test hook: run Caffeine's pending maintenance (eviction is amortised onto
     * later operations, so a freshly over-filled cache reports its pre-eviction
     * size until this happens) and report the resulting entry counts.
     */
    int[] cachedModelCounts() {
        modelCacheStore.cleanUp();
        streamingModelCacheStore.cleanUp();
        return new int[]{modelCache.size(), streamingModelCache.size()};
    }

    /**
     * Cache key for model lookup — defensive copy of parameters for immutability.
     */
    record ModelCacheKey(String type, Map<String, String> parameters) {
        ModelCacheKey(String type, Map<String, String> parameters) {
            this.type = type;
            this.parameters = new HashMap<>(parameters);
        }
    }

    /**
     * Thrown when a requested model type has no registered builder.
     */
    public static class UnsupportedLlmTaskException extends Exception {
        public UnsupportedLlmTaskException(String message) {
            super(message);
        }
    }
}
