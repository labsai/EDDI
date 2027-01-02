/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.EmbeddingParameters;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseSizing;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.model.VectorSpace;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionParameterGuard;
import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.modules.llm.impl.builder.BoundedJdkHttpClient;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.LiteralCredentialGuard;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.SecretCapture;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.utils.EndpointParameters;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.langchain4j.model.bedrock.BedrockTitanEmbeddingModel;
import dev.langchain4j.model.cohere.CohereEmbeddingModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.googleai.GoogleAiEmbeddingModel;
import dev.langchain4j.model.googleai.GoogleAiEmbeddingModel.TaskType;
import dev.langchain4j.model.mistralai.MistralAiEmbeddingModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.model.vertexai.VertexAiEmbeddingModel;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import software.amazon.awssdk.regions.Region;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import dev.langchain4j.model.azure.AzureOpenAiEmbeddingModel;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Creates and caches {@link EmbeddingModel} instances based on
 * {@link RagConfiguration}. Follows the same pattern as
 * {@link ChatModelRegistry} for LLM models.
 * <p>
 * Supported providers: {@code openai}, {@code azure-openai}, {@code ollama},
 * {@code mistral}, {@code bedrock}, {@code cohere}, {@code gemini},
 * {@code vertex}.
 * <p>
 * Cache is bounded (max 50 entries, 30-minute idle TTL) to prevent memory leaks
 * in multi-tenant or dynamic-config environments.
 */
@ApplicationScoped
public class EmbeddingModelFactory {

    private static final Logger LOGGER = Logger.getLogger(EmbeddingModelFactory.class);

    /**
     * Named in both rejections below — an absent provider and an unrecognised one
     * are the same problem to whoever has to fix the configuration, so they get the
     * same list rather than two that can drift apart.
     */
    private static final String SUPPORTED_PROVIDERS_HINT = "Supported: openai, azure-openai, ollama, mistral, bedrock, cohere, gemini, vertex";

    private final Cache<ModelCacheKey, EmbeddingModel> cache = Caffeine.newBuilder().maximumSize(50).expireAfterAccess(Duration.ofMinutes(30))
            .build();
    /**
     * How often the cache was cleared: read before a lookup and again after it, so
     * a model whose build overlapped a clear is not left in the cache.
     */
    private final AtomicLong invalidations = new AtomicLong();
    /**
     * The vector space each model this factory built embeds in, as its parameters
     * resolved when it was built. Weak keys, so compared by identity and gone with
     * the model.
     */
    private final Cache<EmbeddingModel, VectorSpace> spaces = Caffeine.newBuilder().weakKeys().build();
    /**
     * The binding — expanded parameters, what the model was cached under — each
     * model this factory built holds its credential by. Kept beside the model, not
     * read back from {@link #cache}: an entry invalidated (a rotation, a variable
     * edit) while a caller still holds its model would otherwise leave that model
     * with no binding to re-check, and the current expansion may name another
     * secret than the one the model carries (#1179). Weak keys, so compared by
     * identity and gone with the model.
     */
    private final Cache<EmbeddingModel, Map<String, String>> bindings = Caffeine.newBuilder().weakKeys().build();
    private final GlobalVariableResolver globalVariableResolver;
    private final SecretResolver secretResolver;
    /**
     * Applies {@code eddi.security.ssrf-protection.enabled} to every endpoint built
     * here.
     */
    private final OutboundTargetPolicy targetPolicy;

    /** Field-injected; null in tests that construct the factory directly. */
    @Inject
    LiteralCredentialGuard literalCredentialGuard;

    /**
     * Direct construction (tests): protection off, as before the policy existed.
     */
    public EmbeddingModelFactory(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver) {
        this(globalVariableResolver, secretResolver, OutboundTargetPolicy.permissive());
    }

    /**
     * Enforces a referenced secret's {@code allowedHosts} against the configured
     * endpoint before the reference is resolved. Field-injected so the constructor
     * keeps its shape; null only in tests that construct the factory directly.
     */
    @Inject
    VaultHostAllowlist vaultHostAllowlist;

    /**
     * Where each provider that reads {@code baseUrl} sends a request when it is not
     * set: langchain4j's defaults, and EDDI's own for Ollama (see
     * {@link #buildOllama}).
     */
    static final Map<String, String> DEFAULT_BASE_URLS = Map.of(
            "openai", "https://api.openai.com/v1",
            "mistral", "https://api.mistral.ai/v1",
            "cohere", "https://api.cohere.ai/v1/",
            "gemini", "https://generativelanguage.googleapis.com/v1beta",
            "ollama", "http://localhost:11434");

    /** The Bedrock and Vertex region when none is configured, as built below. */
    static final String DEFAULT_BEDROCK_REGION = "us-east-1";
    static final String DEFAULT_VERTEX_LOCATION = "us-central1";

    /**
     * The endpoint {@code provider} uses when the configuration names none of its
     * own endpoint key, or {@code null} when it has no default (Azure requires an
     * {@code endpoint}).
     */
    static String defaultEndpoint(String provider, Map<String, String> params) {
        return switch (provider) {
            case "openai", "mistral", "cohere", "gemini", "ollama" -> isBlank(params.get("baseUrl")) ? DEFAULT_BASE_URLS.get(provider) : null;
            case "bedrock" -> "https://bedrock-runtime." + valueOr(params.get("region"), DEFAULT_BEDROCK_REGION) + ".amazonaws.com";
            case "vertex" -> isBlank(params.get("endpoint"))
                    ? "https://" + valueOr(params.get("location"), DEFAULT_VERTEX_LOCATION) + "-aiplatform.googleapis.com"
                    : null;
            default -> null;
        };
    }

    private static String valueOr(String value, String fallback) {
        return isBlank(value) ? fallback : value.trim();
    }

    /**
     * Where the credentials handed to a client are recorded for by-value error
     * scrubbing. Field-injected; null in tests built with {@code new}.
     */
    @Inject
    ResolvedCredentials resolvedCredentials;

    /** See {@link #resolvedCredentials}; for a factory built with {@code new}. */
    public void useResolvedCredentials(ResolvedCredentials resolvedCredentials) {
        this.resolvedCredentials = resolvedCredentials;
    }

    /**
     * Times the waits {@link ThrottledEmbeddingModel} sits out. Field-injected for
     * the same reason as {@link #vaultHostAllowlist}; null in tests that construct
     * the factory directly, which then records nothing.
     */
    @Inject
    MeterRegistry meterRegistry;

    /**
     * The longest an ingestion call with no deadline of its own waits on a
     * provider's rate limit, in total. Short by default: such a caller may be a
     * request thread. A background caller binds its own deadline instead
     * ({@link ThrottledEmbeddingModel#boundTo}). Field-injected with its default
     * for tests that construct the factory directly.
     */
    @ConfigProperty(name = "eddi.ingestion.throttle.unbound-max-wait", defaultValue = "10s")
    Duration unboundMaxWait = ThrottledEmbeddingModel.DEFAULT_UNBOUND_MAX_WAIT;

    /**
     * The most segments one ingestion call sends to the provider. Each batch is
     * throttled on its own, so a retry repeats only the batch the provider refused.
     */
    @ConfigProperty(name = "eddi.ingestion.embed-batch-size", defaultValue = "100")
    int embedBatchSize = ThrottledEmbeddingModel.DEFAULT_BATCH_SIZE;

    /**
     * The providers whose client is langchain4j's own HTTP client, so a 429 reaches
     * {@link ThrottledEmbeddingModel} as a {@code RateLimitException} carrying the
     * response body. For these the provider's retries are switched off on the
     * ingestion side and the decorator does the retrying, because langchain4j's
     * retry ignores the provider's {@code retryDelay}: the defect behind 49 of 68
     * documents failing on a free-tier quota.
     * <p>
     * Not Azure, Vertex, Bedrock or Cohere: their SDKs retry in their own way (the
     * Azure SDK honours {@code Retry-After}, which langchain4j's client cannot see)
     * and do not all surface a throttle the decorator can read. They keep their
     * retries; the decorator still waits out a throttle it recognises after them.
     */
    private static final Set<String> RETRIES_OWNED_BY_DECORATOR = Set.of("openai", "ollama", "mistral", "gemini");

    @Inject
    public EmbeddingModelFactory(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver,
            OutboundTargetPolicy targetPolicy) {
        this.globalVariableResolver = globalVariableResolver;
        this.secretResolver = secretResolver;
        this.targetPolicy = targetPolicy;
    }

    /**
     * Evict cached models when a vault secret or a global variable changes.
     * <p>
     * Without this the cache was effectively permanent for anything in active use:
     * {@code expireAfterAccess} resets on every read, so a model serving traffic
     * never reached its TTL, and {@link #clearCache()} had no production caller at
     * all. Rotating an embedding provider's API key therefore kept authenticating
     * with the old one for the lifetime of the process.
     * <p>
     * The invalidation is deliberately total rather than scanning cache keys for
     * the changed reference the way {@link ChatModelRegistry} does: at most 50
     * entries are involved and rebuilding one is a constructor call, so the extra
     * bookkeeping buys nothing.
     */
    @PostConstruct
    void registerInvalidation() {
        secretResolver.registerInvalidationListener(reference -> clearCache());
        globalVariableResolver.registerInvalidationListener(this::clearCache);
        LOGGER.info("EmbeddingModelFactory registered for secret and global variable invalidation events");
    }

    /**
     * Returns a cached or newly created embedding model for the given
     * configuration, tagged for the role it will be used in.
     *
     * <h4>Why the role is a required argument</h4>
     *
     * Asymmetric embedding models produce a different vector for the same text
     * depending on whether it is being stored or searched with, and they have to be
     * told which. Ingestion and retrieval previously called a single-argument
     * {@code getOrCreate} with the same configuration, so they shared one cache
     * entry and therefore one instance — and Gemini bakes its {@code taskType} in
     * at construction, defaulting to {@code RETRIEVAL_DOCUMENT}. Every Gemini
     * knowledge base was embedding its queries as documents.
     * <p>
     * Making the role a required parameter rather than adding an optional overload
     * is the point: a caller cannot forget it, and the compiler names every site
     * that has to choose. There are three: retrieval, and the two ingestion paths.
     *
     * @param config
     *            the knowledge base's embedding configuration
     * @param inputType
     *            {@link EmbeddingInputType#DOCUMENT} when ingesting,
     *            {@link EmbeddingInputType#QUERY} when retrieving
     *
     * @param access
     *            the agent (or other caller) the model is for. Checked against
     *            every vault secret the embedding parameters name BEFORE the cache,
     *            which is keyed on the configuration and so shared by every agent
     *            using it (#1179)
     * @return a model for that role; for the providers that do not accept an input
     *         type this is the provider's model unchanged
     * @throws SecretResolver.SecretNotGrantedException
     *             when a referenced secret is not granted to {@code access}
     *
     * @see InputTypedEmbeddingModel
     */
    public EmbeddingModel getOrCreate(RagConfiguration config, EmbeddingInputType inputType, SecretAccess access) {
        Map<String, String> rawParams = config.getEmbeddingParameters() != null ? config.getEmbeddingParameters() : Map.of();
        if (literalCredentialGuard != null) {
            literalCredentialGuard.requireFixedDestination(config.getEmbeddingProvider(), rawParams,
                    "embedding model '" + config.getEmbeddingProvider() + "'");
        }
        // One expansion for the grant check, the cache key and the build: a variable
        // repointed to another secret is another key, so a model built with the old
        // secret is never handed to an agent checked against the new one (#1179).
        Map<String, String> params = globalVariableResolver.resolveAll(rawParams);
        secretResolver.requireGranted(params, access, "embedding model '" + config.getEmbeddingProvider() + "'");
        // The role is part of the key: to an asymmetric provider the two roles are
        // two different models, and sharing one entry is precisely the defect.
        // A structural key, not a concatenated TreeMap.toString(): that rendering has
        // no unambiguous entry boundaries ({a='x, b=y'} looks like {a='x', b='y'}), so
        // two configurations could share one client — and its endpoint.
        var cacheKey = new ModelCacheKey(config.getEmbeddingProvider(), params, inputType);
        long invalidationsBefore = invalidations.get();
        EmbeddingModel model = cache.get(cacheKey, k -> {
            EmbeddingModel built = build(config, params, inputType, access);
            bindings.put(built, k.parameters() != null ? k.parameters() : Map.of());
            return built;
        });
        if (invalidations.get() != invalidationsBefore) {
            // A secret or a variable changed while this model was looked up or built.
            // The key holds the unresolved reference, so a model built with the value
            // from before the change would be cached under the very key the next
            // caller asks for, and every read would renew it. It serves this one call
            // and is not kept; removed only if it is still the entry.
            cache.asMap().remove(cacheKey, model);
        }
        return model;
    }

    /**
     * The vector space {@code model} embeds in: its configuration's embedding
     * parameters as they resolved when this factory built it. A {@code ${vars:...}}
     * in them can change after that — while a document is being embedded, say — and
     * resolving the configuration again then names a model other than the one that
     * made the vectors. What judges or records the space of those vectors asks
     * here.
     *
     * @return the space, or {@code null} for a model this factory did not build or
     *         whose space could not be told (a reference that did not resolve)
     */
    public VectorSpace spaceOf(EmbeddingModel model) {
        return model == null ? null : spaces.getIfPresent(model);
    }

    private static VectorSpace spaceOrNull(RagConfiguration config, Map<String, String> params) {
        try {
            return VectorSpace.ofResolved(config, params);
        } catch (RuntimeException e) {
            // Unknown, and then the guard resolves the configuration itself.
            return null;
        }
    }

    /**
     * The grant check of {@link #getOrCreate}, without building or looking up a
     * model: for a caller that holds a model across many calls (an ingestion run)
     * and must notice a grant narrowed meanwhile.
     *
     * @throws SecretResolver.SecretNotGrantedException
     *             when a referenced secret is not granted to {@code access}
     */
    public void requireGranted(RagConfiguration config, SecretAccess access) {
        requireGranted(config, credentialBinding(config), access);
    }

    /**
     * The embedding parameters with their global variables expanded: what a model
     * is built from and cached under. See
     * {@link EmbeddingStoreFactory#credentialBinding}.
     */
    public Map<String, String> credentialBinding(RagConfiguration config) {
        Map<String, String> rawParams = config.getEmbeddingParameters() != null ? config.getEmbeddingParameters() : Map.of();
        Map<String, String> expanded = globalVariableResolver.resolveAll(rawParams);
        return expanded != null ? expanded : rawParams;
    }

    /**
     * The binding {@code model} was built with — the expanded parameters it was
     * cached under — for as long as the model is alive, whether or not its cache
     * entry still is; {@code null} for a model this factory did not build. See
     * {@link EmbeddingStoreFactory#bindingOf}.
     */
    public Map<String, String> bindingOf(EmbeddingModel model) {
        return model == null ? null : bindings.getIfPresent(model);
    }

    /**
     * The grant check against a binding recorded earlier; see
     * {@link #credentialBinding}.
     *
     * @throws SecretResolver.SecretNotGrantedException
     *             when a referenced secret is not granted to {@code access}, or
     *             when {@code binding} is {@code null}
     */
    public void requireGranted(RagConfiguration config, Map<String, String> binding, SecretAccess access) {
        if (binding == null) {
            // Never the current expansion instead: a ${vars:...} repointed since the
            // model was built names another secret than the one it carries, and its
            // grant says nothing about the credential the caller is about to use
            // (#1179). Every model this factory builds keeps its binding, so this is a
            // model it did not build.
            throw new SecretResolver.SecretNotGrantedException("The credential the embedding model '" + config.getEmbeddingProvider()
                    + "' was built with could not be verified (no binding is recorded for it). Retry the ingestion.");
        }
        secretResolver.requireGranted(binding, access, "embedding model '" + config.getEmbeddingProvider() + "'");
    }

    private EmbeddingModel build(RagConfiguration config, Map<String, String> expandedParams, EmbeddingInputType inputType, SecretAccess access) {
        Map<String, String> params = expandedParams;
        // Before vault references are resolved, as VectorSpaceGuard resolves them.
        VectorSpace space = spaceOrNull(config, params);
        ConnectionParameterGuard.rejectConnectionReferences(params);
        // Trimmed, as RagConfiguration validates it: " openai" must not save and then
        // fail here as an unsupported provider.
        String provider = config.getEmbeddingProvider() != null ? config.getEmbeddingProvider().trim() : null;
        // RagConfiguration.validate() only rejects providers it does not RECOGNISE —
        // `embeddingProvider != null && !isBlank()` guards its own check, so a
        // knowledge base saved with an explicit null provider passes validation and
        // arrives here. The switch below would then throw a bare NullPointerException
        // from deep inside the factory instead of naming the field the operator has to
        // fix; a blank provider already reaches the switch's `default` and is reported
        // properly, so say the same thing for null.
        if (provider == null || provider.isEmpty()) {
            throw new IllegalArgumentException("No embedding provider configured for this knowledge base. " + SUPPORTED_PROVIDERS_HINT);
        }
        // A secret's allowedHosts is judged first, against every endpoint key the
        // configuration names — an unsupported key included — so a refused
        // destination is reported as that, not as a parameter problem.
        requireSecretsAllowedAt(provider, params);
        // Checked again here, not only at save time: a knowledge base stored before
        // the save-time check existed must not keep sending its documents to the
        // provider's public endpoint because a baseUrl it carries is ignored.
        // Checked BEFORE vault references are resolved: the conflict message quotes
        // the model values, and an editor must not be able to read a secret's
        // plaintext back by putting its reference into 'model' (RAG search and
        // ingestion status return this message to the caller). For the same reason
        // findProblem refuses a vault reference in any parameter but the provider's
        // credential (apiKey) — after variable expansion, so a ${vars:} holding one
        // is caught: resolved into 'model' it comes back in the provider's own
        // "model does not exist" error.
        String problem = EmbeddingParameters.findProblem(provider, params);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        // Each secret captured as substituted (SecretCapture), so a failure echoing it
        // after a rotation is still scrubbed of exactly what this client holds.
        List<String> captured = new ArrayList<>();
        List<String> heldOnly = new ArrayList<>();
        params = SecretResolver.requireResolved(SecretCapture.resolve(secretResolver, params, captured, heldOnly, Set.of(), access),
                "embedding model '" + provider + "'");
        Set<String> unrecognised = EmbeddingParameters.unrecognised(provider, params);
        if (!unrecognised.isEmpty()) {
            LOGGER.warnf("Embedding provider %s ignores embeddingParameters %s (supported: %s)", provider,
                    sanitize(unrecognised.toString()), new TreeSet<>(EmbeddingParameters.honoured(provider)));
        }
        LOGGER.infof("Building embedding model for provider: %s", provider);

        boolean ingestion = inputType == EmbeddingInputType.DOCUMENT;
        int ingestionRetries = ingestion ? ingestionMaxRetries(params) : 0;
        // From the resolved parameters, so two references to one key share a quota;
        // the key itself is only ever hashed into it.
        String throttleKey = ingestion ? ProviderThrottleKey.of(provider, params) : null;
        params = providerParameters(provider, params, inputType);

        EmbeddingModel model = switch (provider) {
            case "openai" -> buildOpenAi(params);
            case "azure-openai" -> buildAzureOpenAi(params);
            case "ollama" -> buildOllama(params);
            case "mistral" -> buildMistral(params);
            case "bedrock" -> buildBedrock(params);
            case "cohere" -> buildCohere(params);
            case "gemini" -> buildGemini(params);
            case "vertex" -> buildVertex(params);
            default -> throw new IllegalArgumentException("Unsupported embedding provider: " + provider + ". " + SUPPORTED_PROVIDERS_HINT);
        };
        EmbeddingModel returned;
        if (pinsNonRetrievalTaskType(provider, params)) {
            LOGGER.infof("Embedding provider %s pins taskType=%s; leaving the %s role unset so the configured task type stands",
                    provider, params.get("taskType"), inputType);
            returned = model;
        } else {
            returned = InputTypedEmbeddingModel.wrapIfSupported(model, inputType);
        }
        // What the client holds, for a caller that holds it to pin to its failure
        // (ResolvedCredentials#heldBy): a failure after a rotation echoes this value.
        // Recorded against the object callers receive — a Gemini or Cohere model comes
        // back wrapped — and against the provider model inside it. heldOnly (short
        // members of a vaulted header map) is held by this client only, never recorded
        // process-wide.
        if (resolvedCredentials != null) {
            resolvedCredentials.record(model, captured);
            resolvedCredentials.recordHeld(model, heldOnly);
            if (returned != model) {
                resolvedCredentials.record(returned, captured);
                resolvedCredentials.recordHeld(returned, heldOnly);
            }
        }
        // Outside the role decorator, and for ingestion only: a query answers a user
        // who is waiting, so retrieval never sleeps on a throttle.
        // The cooldown is shared across runs and nodes: the first throttle any of
        // them meets stops the others asking (IProviderCooldownStore).
        EmbeddingModel result = returned;
        if (ingestion) {
            result = ThrottledEmbeddingModel.wrap(returned, provider, ingestionRetries,
                    RETRIES_OWNED_BY_DECORATOR.contains(provider), meterRegistry, unboundMaxWait, embedBatchSize)
                    .sharingCooldown(providerCooldowns, throttleKey);
            if (resolvedCredentials != null) {
                resolvedCredentials.record(result, captured);
                resolvedCredentials.recordHeld(result, heldOnly);
            }
        }
        if (space != null) {
            spaces.put(result, space);
        }
        return result;
    }

    /**
     * The shared provider cooldowns. Field-injected like {@link #meterRegistry};
     * null in tests that construct the factory directly, which then share nothing.
     */
    @Inject
    ProviderCooldowns providerCooldowns;

    /**
     * The retries {@link ThrottledEmbeddingModel} allows one ingestion call: the
     * configured {@code maxRetries}, or
     * {@link ThrottledEmbeddingModel#DEFAULT_MAX_RETRIES}.
     */
    private int ingestionMaxRetries(Map<String, String> params) {
        return Math.max(0, parseIntParam(params, "maxRetries", ThrottledEmbeddingModel.DEFAULT_MAX_RETRIES));
    }

    /**
     * The parameters the provider's builder is given for a role. For ingestion on a
     * provider whose retries the decorator takes over, {@code maxRetries} is
     * {@code 0}: langchain4j would otherwise spend the quota on retries half a
     * second apart before the decorator could wait for the delay the provider asked
     * for. The query role gets the configuration unchanged.
     * <p>
     * Package-private and static so it is graded without building a client.
     */
    static Map<String, String> providerParameters(String provider, Map<String, String> params,
                                                  EmbeddingInputType inputType) {
        if (inputType != EmbeddingInputType.DOCUMENT || !RETRIES_OWNED_BY_DECORATOR.contains(provider)) {
            return params;
        }
        Map<String, String> withoutRetries = new HashMap<>(params);
        withoutRetries.put("maxRetries", "0");
        return withoutRetries;
    }

    /**
     * Refuses the build when a referenced secret's {@code allowedHosts} does not
     * name the configured endpoint, before any reference is resolved. A
     * configuration with no endpoint parameter ({@link EndpointParameters}) uses
     * the provider's own endpoint ({@link #defaultEndpoint}), which is checked too:
     * the editor chooses the provider, so a key restricted to one vendor must not
     * reach another vendor's fixed host — as in {@link ChatModelRegistry}.
     *
     * @param params
     *            the embedding parameters with global variables resolved and vault
     *            references still in place
     */
    private void requireSecretsAllowedAt(String provider, Map<String, String> params) {
        if (vaultHostAllowlist == null) {
            return;
        }
        // Every key present, not the first: which one a provider reads is the
        // builder's business (Azure reads endpoint, OpenAI baseUrl), and a config
        // carrying both must not pass on the one that is ignored.
        for (Map.Entry<String, String> parameter : params.entrySet()) {
            String endpoint = parameter.getValue();
            if (EndpointParameters.isEndpointKey(parameter.getKey()) && !isBlank(endpoint)) {
                vaultHostAllowlist.requireAllowed(params, endpoint.trim(), "embedding model '" + provider + "'");
            }
        }
        // And the provider's own default, which the editor chose by choosing the
        // provider. A secret without allowedHosts passes as before.
        String defaultEndpoint = defaultEndpoint(provider, params);
        if (defaultEndpoint != null) {
            vaultHostAllowlist.requireAllowed(params, defaultEndpoint, "embedding model '" + provider + "'");
        }
    }

    /**
     * True when the configuration deliberately pins a Gemini {@code taskType} that
     * is not about retrieval, and that choice would be overridden by the
     * per-request role.
     *
     * <h4>Why the role does not simply always win</h4>
     *
     * {@code GoogleAiEmbeddingModel.toTaskType} falls back to the build-time
     * {@code taskType} <em>only when no input type is given</em>; a
     * {@link EmbeddingInputType#QUERY} or {@link EmbeddingInputType#DOCUMENT} maps
     * unconditionally onto {@code RETRIEVAL_QUERY} / {@code RETRIEVAL_DOCUMENT}. So
     * tagging every RAG call with its role — the fix for embedding queries as
     * documents — would also silently retire a {@code taskType} of
     * {@code SEMANTIC_SIMILARITY}, {@code CLASSIFICATION} or {@code CLUSTERING}
     * that an operator had set on purpose. Vectors already in the store would keep
     * that task type while everything ingested afterwards used
     * {@code RETRIEVAL_DOCUMENT}: two incompatible geometries in one index, with
     * nothing failing to say so.
     * <p>
     * {@code RETRIEVAL_DOCUMENT} and {@code RETRIEVAL_QUERY} are not treated as
     * pinned. {@code RETRIEVAL_DOCUMENT} is the default this factory applies when
     * nothing is configured, and it is exactly the value that produced the defect;
     * honouring it would leave the bug in place for anyone who had written the
     * default out explicitly. Both values say "this knowledge base is for
     * retrieval", which is the statement the role refines rather than contradicts.
     *
     * <h4>Why the model name matters</h4>
     *
     * Gemini Embedding 2 does not accept {@code task_type} at all — langchain4j
     * sends {@code null} for any model whose name contains {@code embedding-2} and
     * applies a role-specific <em>prompt instruction</em> instead. A pinned task
     * type is already inert there, so skipping the role would cost the instruction
     * and buy nothing. The name test mirrors that library rule; if a dependency
     * bump changes it, the symptom is this method going quiet for a model that does
     * honour the task type, which {@code EmbeddingModelFactoryTest} pins by name.
     * <p>
     * Package-private, and tested directly, because every path through
     * {@link #build} constructs a live provider client — which needs a socket, so
     * the model-level tests only run where one is available. This predicate is the
     * whole decision and it can be graded anywhere.
     */
    static boolean pinsNonRetrievalTaskType(String provider, Map<String, String> params) {
        if (!"gemini".equals(provider)) {
            return false;
        }
        String configured = params.get("taskType");
        if (configured == null || configured.isBlank()) {
            return false;
        }
        String modelName = EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel("gemini"));
        if (modelName.contains("embedding-2")) {
            return false;
        }
        TaskType taskType = parseTaskType(configured);
        return taskType != TaskType.RETRIEVAL_DOCUMENT && taskType != TaskType.RETRIEVAL_QUERY;
    }

    // ──────────────────────────────────────────────────
    // OpenAI
    // ──────────────────────────────────────────────────

    /**
     * Builds an OpenAI-backed {@link EmbeddingModel} from configuration parameters.
     * <p>
     * Supported embeddingParameters:
     * <ul>
     * <li>{@code apiKey} — OpenAI API key, supports {@code ${vault:...}}
     * (required)</li>
     * <li>{@code model} / {@code modelName} — model name (default:
     * "text-embedding-3-small")</li>
     * <li>{@code baseUrl} — an OpenAI-compatible endpoint (default: OpenAI's). Used
     * to be ignored, which sent documents meant for a private endpoint to
     * api.openai.com</li>
     * <li>{@code timeout} (ms), {@code organizationId}, {@code projectId},
     * {@code dimensions}, {@code maxRetries}</li>
     * </ul>
     */
    private EmbeddingModel buildOpenAi(Map<String, String> params) {
        // The bounded client re-checks the destination on every request: the model is
        // cached, and a baseUrl validated once at build would otherwise be re-resolved
        // unchecked on each new connection (DNS rebinding).
        var builder = OpenAiEmbeddingModel.builder().modelName(EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel("openai")))
                .apiKey(params.get("apiKey")).httpClientBuilder(BoundedJdkHttpClient.builder(targetPolicy));
        String baseUrl = params.get("baseUrl");
        if (!isBlank(baseUrl)) {
            targetPolicy.validateUrl(baseUrl);
            builder.baseUrl(baseUrl);
        }
        applyTimeout(params, builder::timeout);
        applyString(params, "organizationId", builder::organizationId);
        applyString(params, "projectId", builder::projectId);
        applyInt(params, "dimensions", builder::dimensions);
        applyInt(params, "maxRetries", builder::maxRetries);
        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Azure OpenAI
    // ──────────────────────────────────────────────────

    /**
     * Builds an Azure OpenAI-backed {@link EmbeddingModel} from configuration
     * parameters.
     * <p>
     * Supported embeddingParameters:
     * <ul>
     * <li>{@code apiKey} — Azure API key, supports {@code ${vault:...}}
     * (required)</li>
     * <li>{@code deploymentName} — deployment name (default:
     * "text-embedding-3-small")</li>
     * <li>{@code endpoint} — Azure endpoint</li>
     * <li>{@code timeout} (ms), {@code dimensions}, {@code maxRetries}</li>
     * </ul>
     */
    private EmbeddingModel buildAzureOpenAi(Map<String, String> params) {
        var builder = AzureOpenAiEmbeddingModel.builder()
                .deploymentName(params.getOrDefault("deploymentName", EmbeddingParameters.AZURE_DEFAULT_DEPLOYMENT)).apiKey(params.get("apiKey"));

        String endpoint = params.get("endpoint");
        if (!isBlank(endpoint)) {
            targetPolicy.validateUrl(endpoint);
            builder.endpoint(endpoint);
        }
        applyTimeout(params, builder::timeout);
        applyInt(params, "dimensions", builder::dimensions);
        applyInt(params, "maxRetries", builder::maxRetries);
        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Ollama
    // ──────────────────────────────────────────────────

    /**
     * Builds an Ollama-backed {@link EmbeddingModel} from configuration parameters.
     * <p>
     * Supported embeddingParameters:
     * <ul>
     * <li>{@code model} / {@code modelName} — model name (default:
     * "nomic-embed-text")</li>
     * <li>{@code baseUrl} — Ollama server URL (default:
     * "http://localhost:11434")</li>
     * <li>{@code timeout} (ms), {@code maxRetries}</li>
     * </ul>
     */
    private EmbeddingModel buildOllama(Map<String, String> params) {
        // Blank is omitted, as for every other provider and as egressTarget reads it:
        // a blank kept as the URL failed only when the model was first used.
        String baseUrl = isBlank(params.get("baseUrl")) ? DEFAULT_BASE_URLS.get("ollama") : params.get("baseUrl");
        // Never the cloud instance-metadata service; with
        // eddi.security.ssrf-protection.enabled no private address either.
        targetPolicy.validateUrl(baseUrl);
        var builder = OllamaEmbeddingModel.builder().modelName(EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel("ollama")))
                .baseUrl(baseUrl).httpClientBuilder(BoundedJdkHttpClient.builder(targetPolicy));
        applyTimeout(params, builder::timeout);
        applyInt(params, "maxRetries", builder::maxRetries);
        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Gemini
    // ──────────────────────────────────────────────────

    /**
     * Builds a Google Gemini-backed {@link EmbeddingModel} from configuration
     * parameters.
     * <p>
     * Supported embeddingParameters:
     * <ul>
     * <li>{@code apiKey} — Google AI API key, supports {@code ${vault:...}}
     * (required)</li>
     * <li>{@code model} / {@code modelName} — model name (default:
     * "gemini-embedding-2")</li>
     * <li>{@code taskType} — task type (default: "RETRIEVAL_DOCUMENT")</li>
     * <li>{@code outputDimensionality} — output dimension (default: 3072)</li>
     * <li>{@code baseUrl}, {@code timeout} (ms), {@code maxRetries}</li>
     * </ul>
     */
    private EmbeddingModel buildGemini(Map<String, String> params) {
        TaskType taskType = parseTaskType(params.getOrDefault("taskType", "RETRIEVAL_DOCUMENT"));
        Integer outputDimensionality = parseIntParam(params, "outputDimensionality", KnowledgeBaseSizing.GEMINI_DEFAULT_OUTPUT_DIMENSIONALITY);

        var builder = GoogleAiEmbeddingModel.builder()
                .modelName(EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel("gemini")))
                .apiKey(params.get("apiKey"))
                .outputDimensionality(outputDimensionality)
                .taskType(taskType);
        // Re-checks the destination per request, as for OpenAI (DNS rebinding).
        builder.httpClientBuilder(BoundedJdkHttpClient.builder(targetPolicy));
        applyBaseUrl(params, builder::baseUrl);
        applyTimeout(params, builder::timeout);
        applyInt(params, "maxRetries", builder::maxRetries);
        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Mistral
    // ──────────────────────────────────────────────────

    /**
     * Builds a Mistral AI-backed {@link EmbeddingModel} from configuration
     * parameters.
     * <p>
     * Supported embeddingParameters:
     * <ul>
     * <li>{@code apiKey} — Mistral API key, supports {@code ${vault:...}}
     * (required)</li>
     * <li>{@code model} / {@code modelName} — model name (default:
     * "mistral-embed")</li>
     * <li>{@code baseUrl}, {@code timeout} (ms), {@code maxRetries}</li>
     * </ul>
     */
    private EmbeddingModel buildMistral(Map<String, String> params) {
        var builder = MistralAiEmbeddingModel.builder().modelName(EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel("mistral")))
                .apiKey(params.get("apiKey"));
        // Re-checks the destination per request, as for OpenAI (DNS rebinding).
        builder.httpClientBuilder(BoundedJdkHttpClient.builder(targetPolicy));
        applyBaseUrl(params, builder::baseUrl);
        applyTimeout(params, builder::timeout);
        applyInt(params, "maxRetries", builder::maxRetries);
        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Bedrock
    // ──────────────────────────────────────────────────

    /**
     * Builds an AWS Bedrock-backed {@link EmbeddingModel} from configuration
     * parameters.
     * <p>
     * Supported embeddingParameters:
     * <ul>
     * <li>{@code model} / {@code modelName} — model name (default:
     * "amazon.titan-embed-text-v2:0")</li>
     * <li>{@code region} — AWS region (default: "us-east-1")</li>
     * <li>{@code dimensions}</li>
     * </ul>
     */
    private EmbeddingModel buildBedrock(Map<String, String> params) {
        String model = EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel("bedrock"));
        String region = params.getOrDefault("region", DEFAULT_BEDROCK_REGION);
        var builder = BedrockTitanEmbeddingModel.builder().model(model).region(Region.of(region));
        applyInt(params, "dimensions", builder::dimensions);
        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Cohere
    // ──────────────────────────────────────────────────

    /**
     * Builds a Cohere-backed {@link EmbeddingModel} from configuration parameters.
     * <p>
     * Supported embeddingParameters:
     * <ul>
     * <li>{@code apiKey} — Cohere API key, supports {@code ${vault:...}}
     * (required)</li>
     * <li>{@code model} / {@code modelName} — model name (default:
     * "embed-english-v3.0")</li>
     * <li>{@code baseUrl}, {@code timeout} (ms)</li>
     * </ul>
     */
    private EmbeddingModel buildCohere(Map<String, String> params) {
        var builder = CohereEmbeddingModel.builder().modelName(EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel("cohere")))
                .apiKey(params.get("apiKey"));
        applyBaseUrl(params, builder::baseUrl);
        applyTimeout(params, builder::timeout);
        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Vertex AI
    // ──────────────────────────────────────────────────

    /**
     * Builds a Google Vertex AI-backed {@link EmbeddingModel} from configuration
     * parameters.
     * <p>
     * Supported embeddingParameters:
     * <ul>
     * <li>{@code project} — GCP project ID (required)</li>
     * <li>{@code location} — GCP location (default: "us-central1")</li>
     * <li>{@code model} / {@code modelName} — model name (default:
     * "text-embedding-005")</li>
     * <li>{@code endpoint} — a host[:port] or URL; {@code maxRetries}</li>
     * </ul>
     */
    private EmbeddingModel buildVertex(Map<String, String> params) {
        String project = params.get("project");
        String location = params.getOrDefault("location", DEFAULT_VERTEX_LOCATION);
        String model = EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel("vertex"));
        if (project == null || project.isBlank()) {
            throw new IllegalArgumentException("Vertex AI embedding requires 'project' parameter");
        }
        var builder = VertexAiEmbeddingModel.builder().project(project).location(location).modelName(model);
        String endpoint = params.get("endpoint") == null ? null : params.get("endpoint").trim();
        if (!isBlank(endpoint)) {
            // A bare host[:port], not a URL: wrapped so the same metadata guard applies
            // as for every other endpoint this factory accepts. The value checked is the
            // value the client gets.
            targetPolicy.validateUrl(endpoint.contains("://") ? endpoint : "https://" + endpoint);
            builder.endpoint(endpoint);
        }
        applyInt(params, "maxRetries", builder::maxRetries);
        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Parameter helpers
    // ──────────────────────────────────────────────────

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private void applyBaseUrl(Map<String, String> params, Consumer<String> setter) {
        String baseUrl = params.get("baseUrl");
        if (!isBlank(baseUrl)) {
            targetPolicy.validateUrl(baseUrl);
            setter.accept(baseUrl);
        }
    }

    private static void applyString(Map<String, String> params, String key, Consumer<String> setter) {
        String value = params.get(key);
        if (!isBlank(value)) {
            setter.accept(value);
        }
    }

    private void applyInt(Map<String, String> params, String key, IntConsumer setter) {
        if (!isBlank(params.get(key))) {
            setter.accept(parseIntParam(params, key, 0));
        }
    }

    /** {@code timeout} in milliseconds — the unit the LLM task uses. */
    private static void applyTimeout(Map<String, String> params, Consumer<Duration> setter) {
        String raw = params.get("timeout");
        if (isBlank(raw)) {
            return;
        }
        // The value is never echoed: parameters arrive here with vault references
        // already resolved, and this message reaches RAG search responses and
        // ingestion status. Neither is the NumberFormatException kept as the cause —
        // its own message quotes the input.
        long millis;
        try {
            millis = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("embeddingParameters.timeout must be a number of milliseconds");
        }
        if (millis <= 0) {
            throw new IllegalArgumentException("embeddingParameters.timeout must be a positive number of milliseconds");
        }
        setter.accept(Duration.ofMillis(millis));
    }

    private static TaskType parseTaskType(String taskTypeStr) {
        try {
            TaskType taskType = (taskTypeStr == null || taskTypeStr.isBlank())
                    ? TaskType.RETRIEVAL_DOCUMENT
                    : TaskType.valueOf(taskTypeStr);
            return taskType;
        } catch (IllegalArgumentException e) {
            // The rejected value is not quoted (vault references are resolved by now).
            throw new IllegalArgumentException(String.format("Invalid embeddingParameters.taskType. Valid TaskTypes '%s'",
                    Arrays.toString(TaskType.values())));
        }
    }

    /**
     * Parses an integer parameter with a default, providing a clear error on
     * invalid values.
     */
    private int parseIntParam(Map<String, String> params, String key, int defaultValue) {
        String raw = params.get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }

        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            // Neither the value nor the cause (whose message quotes it): vault
            // references are resolved by now and this message reaches the caller.
            throw new IllegalArgumentException("Invalid integer value for embeddingParameters." + key);
        }
    }

    /**
     * Clears the model cache. Called on secret rotation and global-variable edits
     * (see {@link #registerInvalidation()}), and by tests.
     */
    public void clearCache() {
        // Counted first: a build in flight ends after invalidateAll and would put its
        // model back; the count is how its caller knows not to keep it.
        invalidations.incrementAndGet();
        cache.invalidateAll();
    }

    /**
     * Model cache key: equal only when provider, every parameter and the role
     * compare equal.
     */
    private record ModelCacheKey(String provider, Map<String, String> parameters, EmbeddingInputType inputType) {
        private ModelCacheKey {
            parameters = parameters == null ? null : Collections.unmodifiableMap(new TreeMap<>(parameters));
        }
    }
}
