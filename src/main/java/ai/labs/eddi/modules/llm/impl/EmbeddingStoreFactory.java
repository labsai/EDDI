/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.EmbeddingParameters;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.model.StoreParameters;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionParameterGuard;
import ai.labs.eddi.datastore.mongo.MongoDriverInfoFactory;
import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.modules.llm.impl.builder.BoundedJdkHttpClient;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.SecretCapture;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.github.benmanes.caffeine.cache.Ticker;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.chroma.ChromaEmbeddingStore;
import dev.langchain4j.store.embedding.chroma.ChromaApiVersion;
import dev.langchain4j.store.embedding.elasticsearch.ElasticsearchEmbeddingStore;
import dev.langchain4j.store.embedding.mongodb.MongoDbEmbeddingStore;
import dev.langchain4j.store.embedding.pgvector.PgVectorEmbeddingStore;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoDriverInformation;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import javax.sql.DataSource;

/**
 * Creates and caches {@link EmbeddingStore} instances based on
 * {@link RagConfiguration}.
 * <p>
 * Each knowledge base gets its own store instance (collection-per-KB
 * isolation). Supported store types: {@code in-memory}, {@code pgvector},
 * {@code mongodb-atlas}, {@code elasticsearch}, {@code qdrant}, {@code chroma}.
 * <p>
 * <h2>Clients and data are kept apart</h2>
 * <p>
 * An external store (pgvector, MongoDB Atlas, Elasticsearch, Qdrant, Chroma) is
 * only a <em>client</em>: its data lives in the database. Those clients sit in
 * a bounded cache (max {@value #MAX_STORES} entries, 30-minute idle TTL) that
 * is also flushed whenever a vault secret or a global variable changes, because
 * their parameters carry credentials. Evicting one costs a reconnect, nothing
 * more.
 * <p>
 * An {@code in-memory} store <em>is</em> its data, so it is never in that
 * cache. It lives in a registry with no TTL, no size eviction and no reaction
 * to secret or variable changes — it holds no credential. The registry is keyed
 * the way every other store is addressed ({@link #inMemoryKey}): by the RAG
 * configuration's id, plus, for a knowledge base still in the 6.5.0 name
 * layout, its name. So two knowledge bases never share an in-memory store,
 * whatever their names, and deleting one cannot empty another. Its
 * {@code storeParameters} are not part of the key, because an in-memory store
 * has none that mean anything. An entry is dropped only when:
 * <ul>
 * <li>the knowledge base is deleted and no readable version is left
 * ({@link #dropInMemoryStore});</li>
 * <li>an update moves it to another key — a rename in the name layout, a
 * {@code storeNamespace} switch to {@code id} — moves it off {@code in-memory},
 * or changes its {@linkplain #embeddingSignature embedding configuration}: the
 * old store is unreachable or its vectors are meaningless to the new
 * model;</li>
 * <li>a write arrives under a different embedding configuration than the one
 * the store was built with ({@link #getOrCreateForIngestion}) — the same rule,
 * for writes that did not come through the REST update (an import, a store
 * written directly). Retrieval never replaces a store.</li>
 * </ul>
 * A new version of a knowledge base with the same key and the same embedding
 * configuration keeps its data: versions are not part of the key, because the
 * vectors depend on nothing else a version can change (chunking settings only
 * shape what the next run writes).
 * <p>
 * The process still loses every in-memory store on restart. Each store carries
 * an epoch that ingestion records with its per-source state
 * ({@link #ingestionFingerprint}), so the next run recognises a store that is
 * not the one its content hashes describe and re-embeds everything instead of
 * reporting it "unchanged".
 * <p>
 * The total number of segments across all in-memory stores is capped by
 * {@value #MAX_IN_MEMORY_SEGMENTS_PROPERTY}. Reaching it fails the write with
 * an {@link InMemoryStoreFullException}; nothing is evicted to make room.
 */
@ApplicationScoped
public class EmbeddingStoreFactory {

    private static final Logger LOGGER = Logger.getLogger(EmbeddingStoreFactory.class);
    private static final MongoDriverInformation DRIVER_INFO = MongoDriverInfoFactory.build();

    /** Ceiling on cached external-store clients across every knowledge base. */
    static final int MAX_STORES = 50;

    /** The store type whose store is its data. */
    static final String IN_MEMORY = "in-memory";

    /**
     * Deployment-wide cap on segments held by all in-memory stores together. Zero
     * or negative disables it.
     */
    static final String MAX_IN_MEMORY_SEGMENTS_PROPERTY = "eddi.rag.in-memory.max-segments";

    /**
     * Fifty thousand segments of a 1536-dimension model is roughly 300 MB of
     * vectors before their text — room for development and demos, and small enough
     * that in-memory knowledge bases cannot quietly take a production heap down.
     */
    static final int DEFAULT_MAX_IN_MEMORY_SEGMENTS = 50_000;

    /**
     * What ingestion records about a store starts with its epoch. The part is named
     * rather than the epoch standing alone so that further components — an
     * embedding-model fingerprint is planned — can be appended to the same string,
     * and any change to any of them reads as a different store.
     */
    static final String FINGERPRINT_EPOCH_PREFIX = "store-epoch=";

    /**
     * Returned by {@link #previewIngestionFingerprint} when a write would start a
     * fresh store. Never recorded, so it never equals a stored fingerprint.
     */
    static final String FINGERPRINT_NO_STORE = FINGERPRINT_EPOCH_PREFIX + "<none>";

    /**
     * Ceiling on distinct MongoDB deployments a single EDDI instance keeps clients
     * for.
     * <p>
     * Deliberately LARGER than {@link #MAX_STORES}. A size eviction here closes the
     * client, and a live {@code MongoDbEmbeddingStore} built from it keeps using it
     * — every distinct connection string reachable from the store cache therefore
     * needs a client slot, or the crude fallback breaks the very stores it is
     * bounding. With one client per store at worst, the bound cannot bite until
     * more distinct deployments exist than the store cache can hold stores.
     * <p>
     * This was 20 against a 50-entry store cache, i.e. a bound that fires while 30
     * cached stores still hold clients.
     */
    static final int MAX_MONGO_CLIENTS = MAX_STORES + 14;

    /** External-store clients only — see the class comment. */
    private final Cache<StoreCacheKey, EmbeddingStore<TextSegment>> cache;

    /**
     * In-memory stores, keyed by knowledge base id. Never evicted — the class
     * comment lists the only ways an entry leaves.
     */
    private final Map<String, InMemoryKnowledgeBase> inMemoryStores = new ConcurrentHashMap<>();

    /** Held while checking the cap and writing, across every in-memory store. */
    private final Object inMemoryWriteLock = new Object();

    private final int maxInMemorySegments;

    /**
     * An in-memory store and the embedding configuration its vectors are made with.
     */
    private record InMemoryKnowledgeBase(CappedInMemoryEmbeddingStore store, String embeddingSignature) {
    }

    /**
     * MongoClients shared by every Atlas-backed store pointing at the same
     * deployment.
     * <p>
     * Bounded, keyed on a SHA-256 digest of the connection string rather than the
     * string itself, and closing the client (and therefore its connection pool)
     * when an entry leaves. The previous plain {@code ConcurrentHashMap} did none
     * of the three: it grew one never-closed client per distinct RAG config for the
     * lifetime of the process, and every one of those map keys was a live
     * credential-bearing URI sitting in the heap.
     * <p>
     * Deliberately size-bounded only — no idle TTL. The key is consulted on the
     * store <em>build</em> path, so an actively used store would not refresh it,
     * and an expiring entry would close a client that a live
     * {@code MongoDbEmbeddingStore} still holds.
     * <p>
     * Size eviction has exactly the same hazard — it also closes a client a live
     * store may still hold; the bound is not "safe" where a TTL is not. What makes
     * it tolerable is that it is unreachable in normal operation:
     * {@link #MAX_MONGO_CLIENTS} exceeds {@link #MAX_STORES}, so it cannot fire
     * while every client is reachable from a cached store. Reaching it at all is
     * logged, because the symptom otherwise is an inexplicable "state should be:
     * open" from a store that used to work.
     */
    private final Cache<String, MongoClient> mongoClientCache = Caffeine.newBuilder()
            .maximumSize(MAX_MONGO_CLIENTS)
            .removalListener((String key, MongoClient client, RemovalCause cause) -> {
                if (cause == RemovalCause.SIZE) {
                    LOGGER.warnf("Closing a pooled MongoClient because more than %d distinct MongoDB deployments are in use by "
                            + "vector stores. Any embedding store still holding this client will start failing; reduce the number of "
                            + "distinct connection strings across knowledge bases.", MAX_MONGO_CLIENTS);
                }
                closeQuietly(client);
            })
            .build();

    /**
     * pgvector connection pools, one per server and login — see
     * {@link PgVectorConnectionPools}. Like the MongoClients, not closed when a
     * secret changes; a rotated password is a new key and a new pool, and the
     * superseded one empties itself when idle.
     */
    private final PgVectorConnectionPools pgVectorPools = new PgVectorConnectionPools();

    /** Most connections one pgvector pool opens. */
    static final String PGVECTOR_POOL_MAX_SIZE_PROPERTY = "eddi.rag.pgvector.pool.max-size";

    static final int DEFAULT_PGVECTOR_POOL_MAX_SIZE = 10;

    /**
     * Field-injected so the constructors keep their shape; the initializer is the
     * value for tests that construct the factory directly.
     */
    @Inject
    @ConfigProperty(name = PGVECTOR_POOL_MAX_SIZE_PROPERTY, defaultValue = "10")
    int pgVectorPoolMaxSize = DEFAULT_PGVECTOR_POOL_MAX_SIZE;

    private final GlobalVariableResolver globalVariableResolver;
    private final SecretResolver secretResolver;
    /**
     * Applies {@code eddi.security.ssrf-protection.enabled} to every store address
     * built here. A vector store is opened as a raw connection to whatever
     * host:port the knowledge base names — EDDI's own MongoDB or PostgreSQL
     * included — so with protection on a private host is refused before a client is
     * built (and before pgvector would {@code CREATE TABLE} there).
     */
    private final OutboundTargetPolicy targetPolicy;

    /**
     * Enforces a referenced secret's {@code allowedHosts} against the hosts a store
     * connects to. Field-injected so the constructor keeps its shape; null only in
     * tests that construct the factory directly.
     */
    @Inject
    VaultHostAllowlist vaultHostAllowlist;

    /**
     * Where the credentials handed to a store client are recorded for by-value
     * error scrubbing. Field-injected; null in tests built with {@code new}.
     */
    @Inject
    ResolvedCredentials resolvedCredentials;

    /** Store parameters naming who authenticates: resolved, never captured. */
    private static final Set<String> IDENTITY_PARAMETERS = Set.of("user", "userName");

    @Inject
    public EmbeddingStoreFactory(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver,
            @ConfigProperty(name = MAX_IN_MEMORY_SEGMENTS_PROPERTY, defaultValue = "50000") int maxInMemorySegments,
            OutboundTargetPolicy targetPolicy) {
        this(globalVariableResolver, secretResolver, maxInMemorySegments, Ticker.systemTicker(), targetPolicy);
    }

    /**
     * With the default cap and protection off (as before the policy existed) — for
     * tests.
     */
    EmbeddingStoreFactory(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver) {
        this(globalVariableResolver, secretResolver, DEFAULT_MAX_IN_MEMORY_SEGMENTS, Ticker.systemTicker(), OutboundTargetPolicy.permissive());
    }

    /**
     * With a cap and protection off — for tests outside this package, which cannot
     * see the package-private constructors.
     */
    public EmbeddingStoreFactory(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, int maxInMemorySegments) {
        this(globalVariableResolver, secretResolver, maxInMemorySegments, Ticker.systemTicker(), OutboundTargetPolicy.permissive());
    }

    /** With the default cap and a given target policy — for tests. */
    EmbeddingStoreFactory(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, OutboundTargetPolicy targetPolicy) {
        this(globalVariableResolver, secretResolver, DEFAULT_MAX_IN_MEMORY_SEGMENTS, Ticker.systemTicker(), targetPolicy);
    }

    /** With a controllable clock for the client cache's idle TTL — for tests. */
    EmbeddingStoreFactory(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, int maxInMemorySegments,
            Ticker ticker) {
        this(globalVariableResolver, secretResolver, maxInMemorySegments, ticker, OutboundTargetPolicy.permissive());
    }

    private EmbeddingStoreFactory(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, int maxInMemorySegments,
            Ticker ticker, OutboundTargetPolicy targetPolicy) {
        this.globalVariableResolver = globalVariableResolver;
        this.secretResolver = secretResolver;
        this.maxInMemorySegments = maxInMemorySegments;
        this.targetPolicy = targetPolicy;
        this.cache = Caffeine.newBuilder().maximumSize(MAX_STORES)
                .expireAfterAccess(Duration.ofMinutes(30))
                .ticker(ticker)
                .build();
    }

    /**
     * Evict cached stores when a vault secret or a global variable changes.
     * <p>
     * Store parameters carry credentials — {@code password}, {@code apiKey},
     * {@code connectionString} — and the cache had no invalidation hook at all:
     * {@code expireAfterAccess} resets on every read, so a store serving traffic
     * never reached its TTL, and {@link #clearCache()} had no production caller.
     * Rotating a vector store's credential therefore kept the pre-rotation one
     * alive for the lifetime of the process.
     */
    @PostConstruct
    void registerInvalidation() {
        secretResolver.registerInvalidationListener(reference -> invalidateStores());
        globalVariableResolver.registerInvalidationListener(this::invalidateStores);
        LOGGER.info("EmbeddingStoreFactory registered for secret and global variable invalidation events");
    }

    /**
     * Drop cached store clients so the next lookup rebuilds them from current
     * credentials.
     * <p>
     * In-memory stores are deliberately untouched: they hold no credential, and
     * dropping one deletes every document ingested into it. They used to share this
     * cache, so rotating any secret in the deployment silently emptied every
     * in-memory knowledge base.
     * <p>
     * Deliberately does <em>not</em> close pooled MongoClients: an invalidation
     * fires for any secret in the deployment, including ones no vector store uses,
     * and closing a client would break a RAG query that is in flight on a store
     * another thread already holds. A rotated connection string simply hashes to a
     * new key and gets a new client; the superseded one is closed when the bounded
     * client cache evicts it.
     */
    private void invalidateStores() {
        cache.invalidateAll();
    }

    /**
     * Returns the embedding store to <em>read</em> from — retrieval, and removals —
     * for a knowledge base.
     * <p>
     * The store is addressed by the RAG configuration's <em>id</em>, never by a
     * name or by anything a request carries. Up to 6.5.0 this took a free-form
     * {@code kbId} — the knowledge base's name, or whatever {@code ?kbId=} an
     * ingestion request named — so two knowledge bases with one name shared a
     * store, and an editor of one could write into another's by naming it. Where
     * the vectors physically live is decided by {@link KnowledgeBaseStorage}.
     * <p>
     * For an in-memory knowledge base this never replaces an existing store, even
     * when the embedding configuration differs from {@code config}: only a write
     * decides that stored vectors are obsolete (see
     * {@link #getOrCreateForIngestion}).
     *
     * @param ragConfigId
     *            the RAG configuration's id (the same for every version)
     */
    public EmbeddingStore<TextSegment> getOrCreate(String ragConfigId, RagConfiguration config, SecretAccess access) {
        requireId(ragConfigId);
        if (isInMemory(config)) {
            return inMemoryStores.computeIfAbsent(inMemoryKey(ragConfigId, config), key -> newInMemoryStore(config, key)).store();
        }
        // Include storeParameters in cache key (different connection params = different
        // store). A structural key, not a concatenated string: TreeMap.toString() has
        // no unambiguous entry boundaries ({a='x, b=y'} renders like {a='x', b='y'}),
        // so two configurations could share one store.
        // Before the cache, which is keyed on the configuration and so shared by every
        // agent using it: a store one agent opened with its secret must not serve
        // another the secret's grant leaves out (#1179). One expansion of the global
        // variables serves the check, the key and the build, so a variable repointed
        // to another secret is another key rather than a hit on the old store.
        Map<String, String> expanded = expandedStoreParams(config);
        secretResolver.requireGranted(expanded, access, "vector store '" + config.getStoreType() + "'");
        var cacheKey = new StoreCacheKey(config.getStoreType(), ragConfigId, namespaceOf(config), expanded);
        return cache.get(cacheKey, k -> build(ragConfigId, config, expanded, access));
    }

    /**
     * The grant check of {@link #getOrCreate}, without opening anything: for a
     * caller that must know whether the store may be used before it changes state
     * (tombstoning a document, committing a source removal) or pays for another
     * call (embedding a search query). An in-memory store holds no secret.
     *
     * @throws SecretResolver.SecretNotGrantedException
     *             when a referenced secret is not granted to {@code access}
     */
    public void requireGranted(RagConfiguration config, SecretAccess access) {
        requireGranted(config, isInMemory(config) ? Map.of() : expandedStoreParams(config), access);
    }

    /**
     * The store parameters with their global variables expanded and their vault
     * references not: what a store is built from and cached under. A caller that
     * holds a store across many calls records this when it acquires the store and
     * re-checks it with
     * {@link #requireGranted(RagConfiguration, Map, SecretAccess)}.
     */
    public Map<String, String> credentialBinding(RagConfiguration config) {
        return isInMemory(config) ? Map.of() : expandedStoreParams(config);
    }

    /**
     * The binding {@code store} was built with: the expanded parameters of the
     * cache entry that holds it, so exactly what the store's credential came from,
     * not a second expansion that a variable edit may have changed meanwhile.
     * {@code null} for a store this factory does not cache (in-memory), which holds
     * no secret.
     */
    public Map<String, String> bindingOf(EmbeddingStore<TextSegment> store) {
        for (var entry : cache.asMap().entrySet()) {
            if (entry.getValue() == store) {
                return entry.getKey().storeParameters();
            }
        }
        return null;
    }

    /**
     * The grant check against a binding recorded earlier (see
     * {@link #credentialBinding}), so a variable repointed since then cannot make
     * the check pass for a secret the held store does not use.
     */
    public void requireGranted(RagConfiguration config, Map<String, String> binding, SecretAccess access) {
        if (isInMemory(config)) {
            return;
        }
        // No recorded binding (the cache entry was invalidated before it could be read
        // back) is never "nothing to check": the current expansion is checked instead.
        secretResolver.requireGranted(binding != null ? binding : expandedStoreParams(config), access,
                "vector store '" + config.getStoreType() + "'");
    }

    /**
     * Returns the embedding store to <em>write</em> to. The same as
     * {@link #getOrCreate} for an external store. For an in-memory knowledge base
     * it replaces a store built under a different embedding configuration: adding
     * another model's vectors to it would make every search over it meaningless.
     */
    public EmbeddingStore<TextSegment> getOrCreateForIngestion(String ragConfigId, RagConfiguration config, SecretAccess access) {
        requireId(ragConfigId);
        if (isInMemory(config)) {
            return inMemoryStoreForWrite(ragConfigId, config).store();
        }
        return getOrCreate(ragConfigId, config, access);
    }

    /**
     * {@link #getOrCreateForIngestion} for a write that must not cost the store its
     * other documents — a document index, whose chunks are prepared text that
     * nothing re-embeds. An in-memory store built under a different embedding
     * configuration is not replaced but refused: replacing it would discard every
     * other document in the index. The store is left as it is. The same as
     * {@link #getOrCreate} for an external store.
     *
     * @throws IllegalStateException
     *             when the in-memory store holds vectors of another embedding
     *             configuration
     */
    public EmbeddingStore<TextSegment> getOrCreateKeepingDocuments(String ragConfigId, RagConfiguration config, SecretAccess access) {
        requireId(ragConfigId);
        if (!isInMemory(config)) {
            return getOrCreate(ragConfigId, config, access);
        }
        String signature = signatureOf(config);
        return inMemoryStores.compute(inMemoryKey(ragConfigId, config), (key, existing) -> {
            if (existing == null) {
                return newInMemoryStore(config, key);
            }
            if (!existing.embeddingSignature().equals(signature)) {
                throw new IllegalStateException("Knowledge base " + sanitize(ragConfigId) + " holds vectors of another embedding "
                        + "configuration; writing under this one would discard its other documents, so the write is refused");
            }
            return existing;
        }).store();
    }

    /**
     * What ingestion records about the store a write to this knowledge base lands
     * in now, so that a later run can tell whether that store is still the one its
     * state describes.
     * <p>
     * For an in-memory knowledge base this is the store's epoch. Like
     * {@link #getOrCreateForIngestion} it creates the store, or replaces one built
     * under another embedding configuration, so the epoch returned is the one the
     * run's writes go to. For an external store it is {@code null}: its data
     * outlives the process, and its client has no identity worth comparing.
     *
     * @return the fingerprint, or {@code null} when there is nothing to compare
     */
    public String ingestionFingerprint(String ragConfigId, RagConfiguration config) {
        if (!isInMemory(config)) {
            return null;
        }
        requireId(ragConfigId);
        return fingerprintOf(inMemoryStoreForWrite(ragConfigId, config).store());
    }

    /**
     * The fingerprint of this very store instance, as {@link #ingestionFingerprint}
     * reports it; {@code null} for an external store. Lets a run check the store it
     * actually holds: a run takes its write store once, from
     * {@link #getOrCreateForIngestion}, and compares <em>that</em> instance's
     * fingerprint. Looking the fingerprint up separately could describe another
     * store if the knowledge base were dropped or remodelled in between, and the
     * run would then judge every document "unchanged" against the wrong state.
     */
    public static String fingerprintOf(EmbeddingStore<TextSegment> store) {
        return store instanceof CappedInMemoryEmbeddingStore capped ? FINGERPRINT_EPOCH_PREFIX + capped.epoch() : null;
    }

    /**
     * Whether {@code store} is an in-memory store that was replaced or dropped and
     * now refuses writes. A run bound to such a store did not write to the
     * knowledge base's current one, whatever else it reports.
     */
    public static boolean isRetired(EmbeddingStore<TextSegment> store) {
        return store instanceof CappedInMemoryEmbeddingStore capped && capped.isRetired();
    }

    /**
     * {@link #ingestionFingerprint} without its side effects, for a preview: it
     * creates and replaces nothing. When a write would start a fresh store it
     * returns {@link #FINGERPRINT_NO_STORE}, which no recorded fingerprint equals.
     */
    public String previewIngestionFingerprint(String ragConfigId, RagConfiguration config) {
        if (!isInMemory(config)) {
            return null;
        }
        requireId(ragConfigId);
        InMemoryKnowledgeBase existing = inMemoryStores.get(inMemoryKey(ragConfigId, config));
        if (existing == null || !existing.embeddingSignature().equals(signatureOf(config))) {
            return FINGERPRINT_NO_STORE;
        }
        return FINGERPRINT_EPOCH_PREFIX + existing.store().epoch();
    }

    /**
     * Forgets an in-memory knowledge base's store, and with it every document in it
     * — for a knowledge base that was deleted, or that an update moved away from
     * this store. Addressed exactly as {@link #getOrCreate} addresses it, so it can
     * only ever drop this knowledge base's own store. Does nothing for a
     * configuration that is not in-memory.
     *
     * @return whether a store was dropped
     */
    public boolean dropInMemoryStore(String ragConfigId, RagConfiguration config) {
        if (config == null || !isInMemory(config) || ragConfigId == null || ragConfigId.isBlank()) {
            return false;
        }
        String key = inMemoryKey(ragConfigId, config);
        InMemoryKnowledgeBase[] removed = new InMemoryKnowledgeBase[1];
        // Retired before it leaves the registry, inside the map's own atomic step: a
        // run that took this store must not keep writing into it (nothing reads it any
        // more), and no write may land between "the cap stops counting it" and "it
        // refuses writes". Taking inMemoryWriteLock around remove() instead would
        // invert the lock order of the replacement in inMemoryStoreForWrite, which
        // retires under the map's lock, and could deadlock against it.
        inMemoryStores.computeIfPresent(key, (k, existing) -> {
            existing.store().retire();
            removed[0] = existing;
            return null;
        });
        InMemoryKnowledgeBase dropped = removed[0];
        if (dropped != null) {
            LOGGER.infof("Dropped the in-memory vector store of knowledge base %s (%d segments)", sanitize(key),
                    dropped.store().size());
        }
        return dropped != null;
    }

    /**
     * Drops the in-memory store of {@code previous} when an update leaves it
     * behind: the knowledge base moved to another key (a rename in the 6.5.0 name
     * layout, a {@code storeNamespace} switch to {@code id}), to another store
     * type, or to another embedding model. An update that changes none of these — a
     * new version with other chunking, sources or retrieval settings, or a rename
     * in the id layout — keeps the data.
     *
     * @return whether a store was dropped
     */
    public boolean dropSupersededInMemoryStore(String ragConfigId, RagConfiguration previous, RagConfiguration updated) {
        if (previous == null || updated == null || !isInMemory(previous) || ragConfigId == null || ragConfigId.isBlank()) {
            return false;
        }
        boolean sameStore = isInMemory(updated) && inMemoryKey(ragConfigId, previous).equals(inMemoryKey(ragConfigId, updated))
                && signatureOf(previous).equals(signatureOf(updated));
        return !sameStore && dropInMemoryStore(ragConfigId, previous);
    }

    /** Segments held by every in-memory store together. */
    long inMemorySegmentCount() {
        long total = 0;
        for (InMemoryKnowledgeBase knowledgeBase : inMemoryStores.values()) {
            total += knowledgeBase.store().size();
        }
        return total;
    }

    /**
     * The registry key of an in-memory store: the knowledge base's id and its
     * namespace, exactly the parts {@link #getOrCreate} keys every other store type
     * on (store parameters aside, which an in-memory store has none of). In the id
     * layout that is the id alone; a knowledge base still in the 6.5.0 name layout
     * adds its name, so a rename there moves it to a new, empty store — as it does
     * for every external store type.
     */
    static String inMemoryKey(String ragConfigId, RagConfiguration config) {
        return ragConfigId + ":" + namespaceOf(config);
    }

    private static String namespaceOf(RagConfiguration config) {
        return KnowledgeBaseStorage.usesIdNamespace(config)
                ? KnowledgeBaseStorage.NAMESPACE_ID
                : KnowledgeBaseStorage.NAMESPACE_NAME + "=" + config.getName();
    }

    /**
     * The part of a knowledge base's configuration that decides whether vectors
     * already stored are comparable with new ones:
     * <ul>
     * <li>the store type and the embedding provider;</li>
     * <li>the model, as the embedding factory resolves it —
     * {@link EmbeddingParameters#modelName}, so {@code model} and its alias
     * {@code modelName} are one setting — and Azure's {@code deploymentName};</li>
     * <li>the endpoint ({@code baseUrl}, or Vertex's and Azure's {@code endpoint}):
     * an OpenAI-compatible server decides for itself what a model name means, so
     * another endpoint is another model as far as the vectors are concerned;</li>
     * <li>the output size ({@code dimensions}, Gemini's
     * {@code outputDimensionality}): vectors of two sizes cannot be compared at
     * all.</li>
     * </ul>
     * Credentials, timeouts, retries and task types are left out — rotating a key
     * does not change a vector.
     * <p>
     * This form compares the configured text: a value given as a global-variable
     * reference is compared as the reference. The factory compares
     * {@linkplain #signatureOf resolved} values instead.
     */
    public static String embeddingSignature(RagConfiguration config) {
        return embeddingSignature(config, config.getEmbeddingParameters());
    }

    /**
     * {@link #embeddingSignature(RagConfiguration)} over the parameters as the
     * embedding model is actually built from them: {@code ${vars:...}} references
     * resolved, exactly as {@code EmbeddingModelFactory} resolves them. A global
     * variable that changes the model therefore changes the signature, and the next
     * write replaces the store instead of adding another model's vectors to it. If
     * a reference cannot be resolved, the configured text is compared, as before.
     */
    String signatureOf(RagConfiguration config) {
        Map<String, String> params = config.getEmbeddingParameters();
        if (params != null && !params.isEmpty()) {
            try {
                Map<String, String> resolved = globalVariableResolver.resolveAll(params);
                if (resolved != null) {
                    params = resolved;
                }
            } catch (RuntimeException e) {
                LOGGER.debugf("Comparing the configured embedding parameters: global variables could not be resolved (%s)",
                        sanitize(e.getMessage()));
            }
        }
        return embeddingSignature(config, params);
    }

    private static String embeddingSignature(RagConfiguration config, Map<String, String> embeddingParameters) {
        Map<String, String> params = embeddingParameters != null ? embeddingParameters : Map.of();
        String provider = config.getEmbeddingProvider() == null ? "" : config.getEmbeddingProvider().trim();
        return String.join("|", String.valueOf(config.getStoreType()), provider,
                EmbeddingParameters.modelName(params, ""),
                trimmed(params.get("deploymentName")),
                firstNonBlank(params.get("baseUrl"), params.get("endpoint")),
                firstNonBlank(params.get("dimensions"), params.get("outputDimensionality")));
    }

    private static String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first.trim() : trimmed(second);
    }

    private static boolean isInMemory(RagConfiguration config) {
        return IN_MEMORY.equals(config.getStoreType());
    }

    private static void requireId(String ragConfigId) {
        if (ragConfigId == null || ragConfigId.isBlank()) {
            throw new IllegalArgumentException("An embedding store is addressed by its knowledge base's id, and none was given");
        }
    }

    private InMemoryKnowledgeBase inMemoryStoreForWrite(String ragConfigId, RagConfiguration config) {
        String signature = signatureOf(config);
        return inMemoryStores.compute(inMemoryKey(ragConfigId, config), (key, existing) -> {
            if (existing == null) {
                return newInMemoryStore(config, key);
            }
            if (existing.embeddingSignature().equals(signature)) {
                return existing;
            }
            LOGGER.warnf("Knowledge base %s is being written with a different embedding configuration; its in-memory "
                    + "vectors (%d segments) were made by another model and are discarded. Every source re-embeds on "
                    + "its next run.", sanitize(key), existing.store().size());
            // Same reason as a drop: a run still holding the old store would
            // otherwise fill an orphan the cap does not count.
            existing.store().retire();
            return newInMemoryStore(config, key);
        });
    }

    private InMemoryKnowledgeBase newInMemoryStore(RagConfiguration config, String key) {
        LOGGER.infof("Building embedding store: type=%s, knowledgeBase=%s", IN_MEMORY, sanitize(key));
        CappedInMemoryEmbeddingStore.CapacityGuard guard = new CappedInMemoryEmbeddingStore.CapacityGuard() {
            @Override
            public Object lock() {
                return inMemoryWriteLock;
            }

            @Override
            public void reserve(String knowledgeBaseId, int incoming) {
                reserveInMemorySegments(knowledgeBaseId, incoming);
            }
        };
        return new InMemoryKnowledgeBase(new CappedInMemoryEmbeddingStore(key, guard), signatureOf(config));
    }

    private void reserveInMemorySegments(String knowledgeBaseId, int incoming) {
        if (maxInMemorySegments <= 0 || incoming <= 0) {
            return;
        }
        long held = inMemorySegmentCount();
        if (held + incoming > maxInMemorySegments) {
            throw new InMemoryStoreFullException(String.format(
                    "Cannot store %d more segments in the in-memory vector store of knowledge base %s: in-memory "
                            + "knowledge bases already hold %d of the %d segments this deployment allows (%s). Nothing "
                            + "was evicted to make room. Move large knowledge bases to a persistent store such as "
                            + "pgvector, delete in-memory knowledge bases that are no longer needed, or raise %s.",
                    incoming, sanitize(knowledgeBaseId), held, maxInMemorySegments, MAX_IN_MEMORY_SEGMENTS_PROPERTY,
                    MAX_IN_MEMORY_SEGMENTS_PROPERTY));
        }
    }

    /**
     * The filter retrieval applies so a knowledge base only ever sees its own
     * chunks, or {@code null} for a knowledge base in the 6.5.0 layout — whose
     * chunks carry no id tag, see {@link KnowledgeBaseStorage#filtersRetrieval}.
     */
    public static Filter retrievalFilter(String ragConfigId, RagConfiguration config) {
        if (!KnowledgeBaseStorage.filtersRetrieval(config)) {
            return null;
        }
        return metadataKey(KnowledgeBaseStorage.METADATA_KB_ID).isEqualTo(KnowledgeBaseStorage.chunkKbId(ragConfigId, config));
    }

    /**
     * Builds an external store's client. Package-private so a test can stand in for
     * it: an external client may open sockets as it is built, which a unit test of
     * the cache around it does not need.
     */
    EmbeddingStore<TextSegment> build(String ragConfigId, RagConfiguration config, SecretAccess access) {
        return build(ragConfigId, config, expandedStoreParams(config), access);
    }

    /**
     * The store parameters with global variables expanded, vault references not.
     */
    private Map<String, String> expandedStoreParams(RagConfiguration config) {
        Map<String, String> rawParams = config.getStoreParameters() != null ? config.getStoreParameters() : Map.of();
        Map<String, String> expanded = globalVariableResolver.resolveAll(rawParams);
        return expanded != null ? expanded : rawParams;
    }

    // Package-private: the seam a test overrides to build no real client.
    EmbeddingStore<TextSegment> build(String ragConfigId, RagConfiguration config, Map<String, String> expanded, SecretAccess access) {
        String storeType = config.getStoreType();
        LOGGER.infof("Building embedding store: type=%s, knowledgeBase=%s, namespace=%s", sanitize(storeType), sanitize(ragConfigId),
                KnowledgeBaseStorage.usesIdNamespace(config) ? KnowledgeBaseStorage.NAMESPACE_ID : KnowledgeBaseStorage.NAMESPACE_NAME);

        List<String> captured = new ArrayList<>();
        List<String> heldOnly = new ArrayList<>();
        EmbeddingStore<TextSegment> store = switch (storeType) {
            case "pgvector" -> buildPgVector(config, ragConfigId, expanded, access, captured, heldOnly);
            case "mongodb-atlas" -> buildMongoDbAtlas(config, ragConfigId, expanded, access, captured, heldOnly);
            case "elasticsearch" -> buildElasticsearch(config, ragConfigId, expanded, access, captured, heldOnly);
            case "qdrant" -> buildQdrant(config, ragConfigId, expanded, access, captured, heldOnly);
            case "chroma" -> buildChroma(config, ragConfigId, expanded, access, captured, heldOnly);
            default -> throw new IllegalArgumentException(
                    "Unsupported store type: " + storeType + ". Supported: in-memory, pgvector, mongodb-atlas, elasticsearch, qdrant, chroma");
        };
        // What the client holds, for a caller that holds it to pin to its failure
        // (ResolvedCredentials#heldBy): a failure after a rotation echoes this value.
        // heldOnly (short members of a vaulted header map) is held by this client only,
        // never recorded process-wide.
        if (resolvedCredentials != null) {
            resolvedCredentials.record(store, captured);
            resolvedCredentials.recordHeld(store, heldOnly);
        }
        return store;
    }

    // ──────────────────────────────────────────────────
    // pgvector
    // ──────────────────────────────────────────────────

    /**
     * Builds a pgvector-backed {@link EmbeddingStore} from configuration
     * parameters.
     * <p>
     * Supported storeParameters:
     * <ul>
     * <li>{@code host} — PostgreSQL host (default: "localhost")</li>
     * <li>{@code port} — PostgreSQL port (default: 5432)</li>
     * <li>{@code database} — database name (default: "eddi")</li>
     * <li>{@code user} — database user (default: "eddi")</li>
     * <li>{@code password} — database password, supports {@code ${vault:...}}
     * (required)</li>
     * <li>{@code table} — table name (default: derived per knowledge base, see
     * KnowledgeBaseStorage)</li>
     * <li>{@code dimension} — embedding vector dimension (default: 1536 for OpenAI
     * text-embedding-3-small)</li>
     * <li>{@code layout}, {@code vectorIndex}, {@code hnswM},
     * {@code hnswEfConstruction}, {@code hnswEfSearch}, {@code insertBatchSize} —
     * see {@link PgVectorSchema}</li>
     * </ul>
     * Connections come from a pool shared per server and login
     * ({@link PgVectorConnectionPools}).
     */
    private EmbeddingStore<TextSegment> buildPgVector(RagConfiguration config, String ragConfigId, Map<String, String> expanded,
                                                      SecretAccess access, List<String> captured, List<String> heldOnly) {
        Map<String, String> params = resolveParams(config, expanded, access, captured, heldOnly);

        String host = requirePlainHost(params.getOrDefault("host", "localhost"), "pgvector");
        int port = parseIntParam(params, "port", 5432);
        guardStoreHost(host + ":" + port, "pgvector");
        String database = params.getOrDefault("database", "eddi");
        String user = params.getOrDefault("user", "eddi");
        String password = requireParam(params, "password", "pgvector");
        int dimension = parseIntParam(params, "dimension", 1536);

        String table = physicalName(params, "table", ragConfigId, config);
        PgVectorSchema.Settings settings = PgVectorSchema.settings(params);

        DataSource dataSource = pgVectorPools.get(host, port, database, user, password, pgVectorPoolMaxSize);
        PgVectorSchema.Layout layout;
        try (Connection connection = dataSource.getConnection()) {
            PgVectorSchema.ensureExtension(connection);
            layout = PgVectorSchema.resolveLayout(settings.layout(), PgVectorSchema.inspect(connection, table), table);
        } catch (SQLException e) {
            throw new IllegalStateException("pgvector: could not prepare table " + sanitize(table) + ": " + sanitize(e.getMessage()), e);
        }
        boolean indexed = layout == PgVectorSchema.Layout.V2 && settings.hnsw();

        LOGGER.infof("Building pgvector store: host=%s, port=%d, database=%s, table=%s, dimension=%d, layout=%s, hnsw=%s", sanitize(host), port,
                sanitize(database), sanitize(table), dimension, layout, indexed);

        var builder = PgVectorEmbeddingStore.datasourceBuilder().datasource(dataSource).table(table).dimension(dimension)
                .useIndex(false).createTable(true).dropTableFirst(false).skipCreateVectorExtension(true)
                .metadataStorageConfig(PgVectorSchema.metadataStorageConfig(layout));
        var store = new EddiPgVectorEmbeddingStore(builder, indexed ? settings.efSearch() : null, settings.insertBatchSize());

        // The layout above was resolved before the store created the table, with no
        // lock between the two: a build racing this one for the same table may have
        // created it in another layout. Look again, now that it exists.
        try (Connection connection = dataSource.getConnection()) {
            PgVectorSchema.resolveLayout(layout, PgVectorSchema.inspect(connection, table), table);
        } catch (SQLException e) {
            throw new IllegalStateException("pgvector: could not check table " + sanitize(table) + ": " + sanitize(e.getMessage()), e);
        }

        if (layout == PgVectorSchema.Layout.V2) {
            try (Connection connection = dataSource.getConnection()) {
                PgVectorSchema.createIndexes(connection, table, settings, dimension);
            } catch (SQLException e) {
                throw new IllegalStateException(
                        "pgvector: could not create the indexes of table " + sanitize(table) + ": " + sanitize(e.getMessage()),
                        e);
            }
        }
        return store;
    }

    // ──────────────────────────────────────────────────
    // MongoDB Atlas
    // ──────────────────────────────────────────────────

    /**
     * Builds a MongoDB Atlas Vector Search-backed embedding store.
     * <p>
     * Supported storeParameters:
     * <ul>
     * <li>{@code connectionString} — MongoDB connection string (required, supports
     * {@code ${vault:...}})</li>
     * <li>{@code databaseName} — database name (default: "eddi")</li>
     * <li>{@code collectionName} — collection name (default: auto-generated from
     * the knowledge base, see KnowledgeBaseStorage)</li>
     * <li>{@code indexName} — Atlas Search index name (default:
     * "vector_index")</li>
     * </ul>
     */
    private EmbeddingStore<TextSegment> buildMongoDbAtlas(RagConfiguration config, String ragConfigId, Map<String, String> expanded,
                                                          SecretAccess access, List<String> captured, List<String> heldOnly) {
        Map<String, String> params = resolveParams(config, expanded, access, captured, heldOnly);

        String connectionString = requireParam(params, "connectionString", "mongodb-atlas");
        guardConnectionStringHosts(connectionString);
        String databaseName = params.getOrDefault("databaseName", "eddi");
        String collectionName = physicalName(params, "collectionName", ragConfigId, config);
        String indexName = params.getOrDefault("indexName", "vector_index");

        LOGGER.infof("Building MongoDB Atlas store: database=%s, collection=%s, index=%s", sanitize(databaseName), sanitize(collectionName),
                sanitize(indexName));

        // Keyed on a digest, never on the connection string itself: the string is a
        // credential and a cache key outlives the call that produced it.
        MongoClient mongoClient = mongoClientCache.get(connectionKey(connectionString), key -> {
            MongoClientSettings settings = MongoClientSettings.builder()
                    .applyConnectionString(new ConnectionString(connectionString))
                    .build();
            return MongoClients.create(settings, DRIVER_INFO);
        });

        return MongoDbEmbeddingStore.builder().fromClient(mongoClient).databaseName(databaseName).collectionName(collectionName).indexName(indexName)
                .build();
    }

    // ──────────────────────────────────────────────────
    // Elasticsearch
    // ──────────────────────────────────────────────────

    /**
     * Builds an Elasticsearch-backed embedding store.
     * <p>
     * Supported storeParameters:
     * <ul>
     * <li>{@code serverUrl} — Elasticsearch URL (default:
     * "http://localhost:9200")</li>
     * <li>{@code apiKey} — API key (optional, supports {@code ${vault:...}})</li>
     * <li>{@code userName} and {@code password} — basic authentication (optional;
     * used only when both are set)</li>
     * <li>{@code indexName} — index name (default: derived per knowledge base, see
     * KnowledgeBaseStorage)</li>
     * </ul>
     */
    @SuppressWarnings("removal") // serverUrl/apiKey/userName/password deprecated in favor of
                                 // restClient(RestClient), but usable without direct ES REST client dependency
    private EmbeddingStore<TextSegment> buildElasticsearch(RagConfiguration config, String ragConfigId, Map<String, String> expanded,
                                                           SecretAccess access, List<String> captured, List<String> heldOnly) {
        Map<String, String> params = resolveParams(config, expanded, access, captured, heldOnly);

        String serverUrl = params.getOrDefault("serverUrl", "http://localhost:9200");
        targetPolicy.validateUrl(serverUrl);
        String indexName = physicalName(params, "indexName", ragConfigId, config);

        var builder = ElasticsearchEmbeddingStore.builder().serverUrl(serverUrl).indexName(indexName);

        if (params.containsKey("apiKey")) {
            builder.apiKey(params.get("apiKey"));
        }
        if (params.containsKey("userName") && params.containsKey("password")) {
            builder.userName(params.get("userName"));
            builder.password(params.get("password"));
        }

        LOGGER.infof("Building Elasticsearch store: serverUrl=%s, index=%s", endpointForLog(serverUrl), sanitize(indexName));

        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Qdrant
    // ──────────────────────────────────────────────────

    /**
     * Builds a Qdrant-backed embedding store.
     * <p>
     * Supported storeParameters:
     * <ul>
     * <li>{@code host} — Qdrant host (default: "localhost")</li>
     * <li>{@code port} — Qdrant gRPC port (default: 6334)</li>
     * <li>{@code collectionName} — collection name (default: auto-generated from
     * the knowledge base, see KnowledgeBaseStorage)</li>
     * <li>{@code apiKey} — Qdrant API key (optional, supports
     * {@code ${vault:...}})</li>
     * <li>{@code useTls} — use TLS (default: "false")</li>
     * </ul>
     */
    private EmbeddingStore<TextSegment> buildQdrant(RagConfiguration config, String ragConfigId, Map<String, String> expanded,
                                                    SecretAccess access, List<String> captured, List<String> heldOnly) {
        Map<String, String> params = resolveParams(config, expanded, access, captured, heldOnly);

        String host = requirePlainHost(params.getOrDefault("host", "localhost"), "qdrant");
        int port = parseIntParam(params, "port", 6334);
        guardStoreHost(host + ":" + port, "qdrant");
        String collectionName = physicalName(params, "collectionName", ragConfigId, config);
        boolean useTls = Boolean.parseBoolean(params.getOrDefault("useTls", "false"));

        LOGGER.infof("Building Qdrant store: host=%s, port=%d, collection=%s, tls=%b", sanitize(host), port, sanitize(collectionName), useTls);

        var builder = QdrantEmbeddingStore.builder().host(host).port(port).collectionName(collectionName).useTls(useTls);

        if (params.containsKey("apiKey")) {
            builder.apiKey(params.get("apiKey"));
        }

        return builder.build();
    }

    // ──────────────────────────────────────────────────
    // Chroma
    // ──────────────────────────────────────────────────

    /**
     * Builds a Chroma-backed embedding store.
     * <p>
     * Supported storeParameters:
     * <ul>
     * <li>{@code baseUrl} — Chroma server URL (default:
     * "http://localhost:8000")</li>
     * <li>{@code tenantName} — tenant name (default: "default_tenant")</li>
     * <li>{@code databaseName} — database name (default: "default_database")</li>
     * <li>{@code collectionName} — collection name (default: auto-generated from
     * the knowledge base, see KnowledgeBaseStorage)</li>
     * <li>{@code apiVersion} — Chroma API version, {@code V1} or {@code V2}
     * (default: "V2")</li>
     * </ul>
     */
    private EmbeddingStore<TextSegment> buildChroma(RagConfiguration config, String ragConfigId, Map<String, String> expanded,
                                                    SecretAccess access, List<String> captured, List<String> heldOnly) {
        Map<String, String> params = resolveParams(config, expanded, access, captured, heldOnly);

        String baseUrl = params.getOrDefault("baseUrl", "http://localhost:8000");
        targetPolicy.validateUrl(baseUrl);
        String tenantName = params.getOrDefault("tenantName", "default_tenant");
        String databaseName = params.getOrDefault("databaseName", "default_database");
        String collectionName = physicalName(params, "collectionName", ragConfigId, config);

        ChromaApiVersion version = parseChromaApiVersion(params.getOrDefault("apiVersion", "V2"));

        LOGGER.infof("Building Chroma store: baseUrl=%s, tenant=%s, database=%s, collection=%s, apiVersion=%s", endpointForLog(baseUrl),
                sanitize(tenantName), sanitize(databaseName), sanitize(collectionName), version.toString());

        return ChromaEmbeddingStore.builder()
                .baseUrl(baseUrl)
                .tenantName(tenantName)
                .databaseName(databaseName)
                .collectionName(collectionName)
                .apiVersion(version)
                // The store is cached; its JDK client re-checks the destination on every
                // request, so a baseUrl validated once above cannot be re-resolved to a
                // private address later (DNS rebinding).
                .httpClientBuilder(BoundedJdkHttpClient.builder(targetPolicy))
                .build();
    }

    // ──────────────────────────────────────────────────
    // Utility methods
    // ──────────────────────────────────────────────────

    /**
     * Resolves global variable and vault references in store parameters.
     */
    private Map<String, String> resolveParams(RagConfiguration config, Map<String, String> expanded, SecretAccess access,
                                              List<String> captured, List<String> heldOnly) {
        Map<String, String> resolved = expanded;
        ConnectionParameterGuard.rejectConnectionReferences(resolved);
        // A vault reference only in the store's credential parameters, checked after
        // variable expansion and before anything is resolved: resolved into
        // 'database' or 'indexName' it comes back in the store's own error, which RAG
        // search and the ingestion status return to the caller.
        StoreParameters.requireCredentialsOnly(config.getStoreType(), resolved);
        String usedFor = "vector store '" + config.getStoreType() + "'";
        Set<String> references = VaultHostAllowlist.referencesIn(resolved.values());
        // Each secret captured as substituted (SecretCapture). Who authenticates is
        // not a secret: captured, a short user name would withhold every failure that
        // mentions it.
        Map<String, String> params = SecretResolver.requireResolved(
                SecretCapture.resolve(secretResolver, resolved, captured, heldOnly, IDENTITY_PARAMETERS, access),
                usedFor);
        if (vaultHostAllowlist != null && !references.isEmpty()) {
            // After resolution, not before: a MongoDB connection string is commonly the
            // secret itself, so its hosts are only known once it is decrypted. Nothing
            // has been opened yet — resolving is local — so the check still runs before
            // any credential leaves this process.
            for (String destination : destinationsOf(config.getStoreType(), params)) {
                vaultHostAllowlist.requireAllowed(references, destination, usedFor);
            }
        }
        return params;
    }

    /**
     * Every host the store builder below will connect to for {@code storeType},
     * with the same defaults it applies. A {@code mongodb-atlas} connection string
     * can name several hosts, and each is a destination. An unparseable string
     * yields a destination that matches no list, so a restricted secret is refused
     * rather than sent to wherever the driver makes of it.
     */
    static List<String> destinationsOf(String storeType, Map<String, String> params) {
        if (storeType == null) {
            return List.of();
        }
        return switch (storeType) {
            case "pgvector" -> List.of(params.getOrDefault("host", "localhost") + ":" + params.getOrDefault("port", "5432").trim());
            case "qdrant" -> List.of(params.getOrDefault("host", "localhost") + ":" + params.getOrDefault("port", "6334").trim());
            case "elasticsearch" -> List.of(params.getOrDefault("serverUrl", "http://localhost:9200"));
            case "chroma" -> List.of(params.getOrDefault("baseUrl", "http://localhost:8000"));
            case "mongodb-atlas" -> mongoHosts(params.get("connectionString"));
            default -> List.of();
        };
    }

    private static List<String> mongoHosts(String connectionString) {
        if (connectionString == null || connectionString.isBlank()) {
            return List.of();
        }
        try {
            ConnectionString parsed = new ConnectionString(connectionString);
            List<String> hosts = new ArrayList<>(parsed.getHosts());
            // The driver dials a proxyHost and hands it proxyUsername/proxyPassword, so
            // it is a destination of the secrets in the string like any seed.
            String proxyHost = parsed.getProxyHost();
            if (proxyHost != null && !proxyHost.isBlank()) {
                Integer proxyPort = parsed.getProxyPort();
                hosts.add(proxyPort != null ? proxyHost + ":" + proxyPort : proxyHost);
            }
            return List.copyOf(hosts);
        } catch (RuntimeException e) {
            return List.of("");
        }
    }

    private ChromaApiVersion parseChromaApiVersion(String apiVersionStr) {
        try {
            ChromaApiVersion chromaApiVersion = (apiVersionStr == null || apiVersionStr.isBlank())
                    ? ChromaApiVersion.V2
                    : ChromaApiVersion.valueOf(apiVersionStr);
            return chromaApiVersion;
        } catch (IllegalArgumentException e) {
            // Neither the value nor the cause (whose message quotes it): vault
            // references are resolved by now and this message reaches ingestion
            // status and RAG search responses.
            throw new IllegalArgumentException(
                    "Invalid storeParameters.apiVersion for chroma. Valid values: " + Arrays.toString(ChromaApiVersion.values()));
        }
    }

    /**
     * Requires a parameter to be present and non-blank. Fails fast with a clear
     * error message.
     */
    private String requireParam(Map<String, String> params, String key, String storeType) {
        String value = params.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(storeType + " requires '" + key + "' in storeParameters (use ${vault:...} for secrets)");
        }
        return value;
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
            // references are resolved by now and this message reaches ingestion
            // status and RAG search responses.
            throw new IllegalArgumentException("Invalid integer value for storeParameters." + key);
        }
    }

    /**
     * A store URL as it may be logged: scheme, host and port. A URL in
     * {@code storeParameters} can carry credentials — {@code user:password@}, a
     * token in the query, or one in the path — and
     * {@link ai.labs.eddi.utils.LogSanitizer#sanitize} only neutralises control
     * characters, so it left both in the log line.
     */
    static String endpointForLog(String url) {
        if (url == null) {
            return "null";
        }
        try {
            URI parsed = URI.create(url.trim());
            if (parsed.getHost() == null) {
                return "<unparseable URL>";
            }
            String port = parsed.getPort() >= 0 ? ":" + parsed.getPort() : "";
            return sanitize(parsed.getScheme() + "://" + parsed.getHost() + port);
        } catch (IllegalArgumentException e) {
            return "<unparseable URL>";
        }
    }

    /**
     * The 6.5.0 Qdrant/Chroma collection name — see {@link KnowledgeBaseStorage}.
     */
    static String sanitizeCollection(String kbId) {
        return KnowledgeBaseStorage.legacyCollectionName(kbId);
    }

    /**
     * The physical location: the explicit storeParameters value (after variable and
     * vault resolution) when there is one, otherwise the knowledge base's default
     * from {@link KnowledgeBaseStorage#defaultPhysicalName}.
     * <p>
     * The location must be literal here too, not only when it is saved. A
     * configuration stored before the save-time rule can still carry a
     * {@code ${vars:...}} reference, and global variables are editable by any
     * editor, without EDIT on the knowledge bases that use them: re-pointing one at
     * another knowledge base's table — reserved name or not — would make this
     * knowledge base read (and, unfiltered in the 6.5.0 layout, answer from) that
     * one's chunks. So a reference is refused outright rather than judged by what
     * it currently resolves to, and the knowledge base has to be saved once with
     * the name written out. A pgvector table must also be a plain identifier: the
     * store puts it into SQL unquoted. A literal reserved name stored before the
     * save-time rule existed is left alone.
     */
    static String physicalName(Map<String, String> resolvedParams, String key, String ragConfigId, RagConfiguration config) {
        String raw = config.getStoreParameters() == null ? null : config.getStoreParameters().get(key);
        if (raw != null && raw.contains("${")) {
            throw new IllegalArgumentException("storeParameters." + key + " is a ${...} reference. The location decides whose documents "
                    + "this knowledge base reads, so it must be written out: save the knowledge base with the literal name");
        }
        String explicit = resolvedParams.get(key);
        String name = explicit != null && !explicit.isBlank() ? explicit : KnowledgeBaseStorage.defaultPhysicalName(ragConfigId, config);
        if ("pgvector".equals(config.getStoreType()) && !KnowledgeBaseStorage.isPlainPgIdentifier(name)) {
            throw new IllegalArgumentException("pgvector storeParameters." + key + " must be a plain table name, optionally "
                    + "qualified with a schema; it is put into SQL as it is");
        }
        return name;
    }

    /**
     * A DNS name: dot-separated labels of letters, digits, hyphens and (for Docker
     * service names) underscores, no label starting or ending with a hyphen. An
     * IPv4 literal matches this too.
     */
    private static final Pattern PLAIN_HOSTNAME = Pattern
            .compile("(?=.{1,253}$)[A-Za-z0-9_](?:[A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?(?:\\.[A-Za-z0-9_](?:[A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?)*\\.?");

    /**
     * An IPv6 literal, bare or bracketed (hex digits, colons, embedded IPv4 dots).
     */
    private static final Pattern IPV6_LITERAL = Pattern.compile("\\[?[0-9A-Fa-f]*:[0-9A-Fa-f:.]*\\]?");

    /**
     * Refuses a store {@code host} that is anything but one hostname or IP literal.
     * pgjdbc's {@code PGSimpleDataSource} splices server names into its JDBC URL
     * unencoded, so a host such as {@code db.example.com/eddi?sslfactory=...&x=}
     * injected driver properties ({@code socketFactory}, {@code sslfactory},
     * {@code authenticationPluginClassName}, ...) and {@code a.com,10.0.0.5}
     * dialled a second host that {@link #guardStoreHost} never saw. The port has
     * its own parameter and is not accepted here. Security review M9.2.
     */
    static String requirePlainHost(String host, String storeType) {
        String candidate = host == null ? "" : host.trim();
        boolean bracketed = candidate.startsWith("[") || candidate.endsWith("]");
        boolean ipv6 = IPV6_LITERAL.matcher(candidate).matches()
                && (!bracketed || (candidate.startsWith("[") && candidate.endsWith("]")));
        if (candidate.isEmpty() || !(PLAIN_HOSTNAME.matcher(candidate).matches() || ipv6)) {
            throw new IllegalArgumentException(storeType + " storeParameters.host must be a single hostname or IP address "
                    + "(no scheme, path, query, port or comma-separated list; set the port in storeParameters.port)");
        }
        return candidate;
    }

    /**
     * Refuses a vector-store host that is, or resolves to, the cloud
     * instance-metadata service — always — and, with
     * {@code eddi.security.ssrf-protection.enabled}, one that is or resolves to any
     * private, loopback or link-local address. The value is a bare host (no
     * scheme), opened as a raw connection, so
     * {@link OutboundTargetPolicy#validateHost} is the check, not the URL one. The
     * message names the store type so an operator sees which knowledge base setting
     * to change.
     */
    private void guardStoreHost(String host, String storeType) {
        try {
            targetPolicy.validateHost(host);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(storeType + " storeParameters.host refused: " + e.getMessage(), e);
        }
    }

    /**
     * {@link #guardStoreHost} for every host a MongoDB connection string names,
     * {@code mongodb+srv://} seed names included. Parsed by the driver's own
     * {@link ConnectionString} so what is checked is what the client will dial; a
     * string the driver cannot parse is left for the client to refuse.
     */
    private void guardConnectionStringHosts(String connectionString) {
        ConnectionString parsed;
        try {
            parsed = new ConnectionString(connectionString);
        } catch (IllegalArgumentException e) {
            return;
        }
        for (String hostAndPort : parsed.getHosts()) {
            guardStoreHost(hostAndPort, "mongodb-atlas");
        }
        // A proxyHost option makes the driver dial the proxy, not the seeds: it is a
        // destination of its own.
        String proxyHost = parsed.getProxyHost();
        if (proxyHost != null && !proxyHost.isBlank()) {
            Integer proxyPort = parsed.getProxyPort();
            guardStoreHost(proxyPort != null ? proxyHost + ":" + proxyPort : proxyHost, "mongodb-atlas");
        }
    }

    /** The 6.5.0 pgvector table name — see {@link KnowledgeBaseStorage}. */
    static String sanitizeTableName(String kbId) {
        return KnowledgeBaseStorage.legacyTableName(kbId);
    }

    /**
     * Stable, non-reversible cache key for a connection string. SHA-256 rather than
     * {@code hashCode()} so that two distinct clusters cannot collide onto one
     * shared client.
     */
    static String connectionKey(String connectionString) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(connectionString.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the JLS for every conforming JRE.
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void closeQuietly(MongoClient client) {
        if (client == null) {
            return;
        }
        try {
            client.close();
        } catch (Exception e) {
            LOGGER.warnf("Failed to close MongoClient: %s", e.getMessage());
        }
    }

    /**
     * Clears the external-store client cache and closes every pooled MongoClient.
     * In-memory stores are kept: they are data, not clients — see
     * {@link #dropInMemoryStore}.
     */
    public void clearCache() {
        cache.invalidateAll();
        // invalidateAll fires the removal listener, which closes each client.
        mongoClientCache.invalidateAll();
        mongoClientCache.cleanUp();
        pgVectorPools.closeAll();
    }

    /** Open pgvector connection pools — for tests. */
    long pgVectorPoolCount() {
        return pgVectorPools.size();
    }

    /** Closes the pooled MongoDB clients and pgvector connection pools. */
    @PreDestroy
    void shutdown() {
        mongoClientCache.invalidateAll();
        mongoClientCache.cleanUp();
        pgVectorPools.closeAll();
    }

    /**
     * Store cache key: equal only when every field compares equal. Absent
     * parameters ({@code null}) stay distinct from an empty map, as they were under
     * the string key.
     */
    private record StoreCacheKey(String storeType, String ragConfigId, String namespace, Map<String, String> storeParameters) {
        private StoreCacheKey {
            storeParameters = storeParameters == null ? null : Collections.unmodifiableMap(new TreeMap<>(storeParameters));
        }
    }
}
