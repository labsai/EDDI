/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.rag.model.VectorSpace;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException;
import ai.labs.eddi.engine.cluster.lease.LocalLeaseManager;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.modules.llm.impl.ThrottledEmbeddingModel;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.IngestionResult;
import dev.langchain4j.store.embedding.filter.Filter;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Async document ingestion into knowledge base vector stores. Uses virtual
 * threads. Ingestion status is kept for one hour in the
 * {@code rag-ingestion-status} cache, which a cluster shares between its nodes
 * (see {@code CacheFactory.SHARED_BUCKETS}), so the instance that answers a
 * poll need not be the one that runs the ingestion.
 * <p>
 * <b>Cluster</b>: everything that removes a document's chunks by name — a
 * replacing ingestion, and a delete — runs under that document's lease (see
 * {@link #underDocumentLease}), which is cluster-wide in NATS mode, so two
 * instances sharing one vector store do not interleave them while their leases
 * are held (best-effort: see {@link #storeAndReplace}).
 */
@ApplicationScoped
public class RagIngestionService {

    /**
     * Ingestion runs for a knowledge base, not for an agent, whether it is started
     * from REST, a schedule or a file upload. There is no agent to check a grant
     * against, so only a secret granted to every agent may embed or store here: the
     * rule {@code ServiceJudgeVaultGrants} applies to group-level models. Otherwise
     * an editor could put a key granted to one agent behind an embedding endpoint
     * of their choosing and ingest (#1179).
     */
    public static final SecretAccess KNOWLEDGE_BASE_INGESTION = SecretAccess.withoutAgent("knowledge base ingestion");

    private static final Logger LOGGER = Logger.getLogger(RagIngestionService.class);

    /**
     * How long one direct ingestion may wait out the embedding provider's rate
     * limit, in total, before it fails as throttled.
     */
    static final Duration DIRECT_INGESTION_MAX_WAIT = Duration.ofMinutes(10);

    private final EmbeddingModelFactory embeddingModelFactory;
    private final EmbeddingStoreFactory embeddingStoreFactory;

    /**
     * What {@link #getStatus} answers for an id it holds no status for — never
     * issued, or expired.
     */
    public static final String STATUS_UNKNOWN = "unknown";

    /**
     * The cache holding each ingestion's status and, for one that left a caveat,
     * its warning — the two under different keys, see {@link #statusKey}.
     */
    public static final String INGESTION_CACHE_NAME = "rag-ingestion-status";

    /** How long a status, and its warning, can still be polled. */
    static final Duration STATUS_TTL = Duration.ofHours(1);

    /**
     * Status and warning of every recent ingestion, under {@link #statusKey} and
     * {@link #warningKey}. In a cluster, shared by every node.
     */
    private final ICache<String, String> ingestionState;

    /**
     * One lock per document being replaced, so two replacements of one name cannot
     * delete each other. Each stores its chunks and then removes every other
     * ingestion's under that name — run concurrently, both can store before either
     * deletes, each deletion then matches the other's new chunks, and the document
     * is left with none. {@link #delete} takes the same lock. Weak values: an entry
     * lives only while a replacement or delete holds or waits for its lock. This
     * lock is per instance: it is the whole exclusion in in-memory mode, and what
     * keeps one instance from asking the lease manager twice for one key. Between
     * instances the document's cluster lease does that (see
     * {@link #underDocumentLease}).
     */
    private final Cache<ReplaceKey, ReentrantLock> replaceLocks = Caffeine.newBuilder().weakValues().build();

    private record ReplaceKey(String kbId, String documentName) {
    }

    /** Chunk metadata: the document name the chunk was ingested under. */
    static final String METADATA_SOURCE = "source";
    /** Chunk metadata: the knowledge base the chunk belongs to. */
    static final String METADATA_KB_ID = KnowledgeBaseStorage.METADATA_KB_ID;
    /** Chunk metadata: the ingestion that wrote the chunk. */
    static final String METADATA_INGESTION_ID = "ingestionId";

    /** The chunks one ingestion wrote into a knowledge base, by their two tags. */
    public static Filter chunksOf(String kbId, String ingestionId) {
        return metadataKey(METADATA_KB_ID).isEqualTo(kbId).and(metadataKey(METADATA_INGESTION_ID).isEqualTo(ingestionId));
    }

    /**
     * Refuses a write into a vector space other than the one the store holds. Field
     * injection keeps the constructor's shape; null in tests that build the service
     * directly, which then skip the check.
     */
    @Inject
    VectorSpaceGuard vectorSpaceGuard;

    /** Tells whether one person's knowledge base still exists after a write. */
    @Inject
    Instance<IRagStore> ragStore;

    /** Puts on record what could not be taken out of a personal knowledge base. */
    @Inject
    Instance<RagSourceIngestionService> owedRemovals;

    /**
     * Redacts a failed ingestion for the server log; the status a caller reads is a
     * fixed sentence ({@link RagFailures}). Field-injected; null in tests built
     * with {@code new}, which then redact credential shapes only.
     */
    @Inject
    KnowledgeBaseFailureRedactor failureRedactor;

    /** Field-injected; null in tests built with {@code new}. */
    @Inject
    ResolvedCredentials resolvedCredentials;

    private final IConversationLeaseManager leases;

    /**
     * How long a replacement waits for the document's lock and lease before it
     * gives up and reports {@code failed}. Generous: the holder is another
     * replacement that is embedding. Not final only so a test can shorten it.
     */
    Duration replaceLeaseWait = Duration.ofMinutes(30);

    /**
     * Slack on top of a lease wait for the answer to come back: the lease manager
     * enforces the wait itself, this only covers its scheduling. A manager that
     * never answers is given up on at the wait plus this, not later.
     */
    private static final Duration ACQUIRE_SLACK = Duration.ofMillis(250);

    /**
     * The least the lease wait is given, even when the lock wait used up the
     * caller's time: one lease round trip, so a free lease is still granted.
     * Together with {@link #ACQUIRE_SLACK} it is the most a caller's bound can be
     * overshot by: about 1.25 seconds, plus ordinary scheduling overhead.
     */
    private static final Duration MIN_LEASE_WAIT = Duration.ofSeconds(1);

    @Inject
    public RagIngestionService(EmbeddingModelFactory embeddingModelFactory, EmbeddingStoreFactory embeddingStoreFactory,
            ICacheFactory cacheFactory, IConversationLeaseManager leases) {
        this.embeddingModelFactory = embeddingModelFactory;
        this.embeddingStoreFactory = embeddingStoreFactory;
        this.ingestionState = cacheFactory.getCache(INGESTION_CACHE_NAME, STATUS_TTL);
        this.leases = leases;
    }

    /** Single-instance wiring: the lease is the local lock and nothing more. */
    public RagIngestionService(EmbeddingModelFactory embeddingModelFactory, EmbeddingStoreFactory embeddingStoreFactory,
            ICacheFactory cacheFactory) {
        this(embeddingModelFactory, embeddingStoreFactory, cacheFactory, new LocalLeaseManager());
    }

    /**
     * An ingestion's status and its warning live in one cache — one shared bucket
     * in a cluster — so each kind gets a prefix of its own: neither can overwrite
     * the other, and an id polled as {@code warning:<id>} finds no status.
     * <p>
     * The key also names the knowledge base (its RAG configuration id) the
     * ingestion ran for. The ingestion id alone is global, and the status endpoint
     * checks access on the configuration in its <i>path</i>: without the binding,
     * an editor of knowledge base B who holds an ingestion id of knowledge base A
     * could poll it through B and read A's document name or failure message — on
     * any node, now that the cache is shared. With it, an id polled through any
     * other knowledge base finds nothing and is answered as unknown.
     */
    private static String statusKey(String ragConfigId, String ingestionId) {
        return "status:" + ragConfigId + ":" + ingestionId;
    }

    private static String warningKey(String ragConfigId, String ingestionId) {
        return "warning:" + ragConfigId + ":" + ingestionId;
    }

    /**
     * Ingest a document into a knowledge base, adding to whatever is already stored
     * under its name. Runs on a virtual thread.
     *
     * @see #ingest(String, String, String, RagConfiguration, boolean)
     */
    public String ingest(String ragConfigId, String documentContent, String documentName, RagConfiguration ragConfig) {
        return ingest(ragConfigId, documentContent, documentName, ragConfig, false);
    }

    /**
     * Ingest a document into a knowledge base. Runs on a virtual thread.
     * <p>
     * The knowledge base is identified by its RAG configuration id and nothing
     * else: the store it writes to and the {@code kbId} tag its chunks carry are
     * both derived from that id and the configuration (see
     * {@link KnowledgeBaseStorage}). Up to 6.5.0 this took a caller-chosen
     * {@code kbId}, which is how one knowledge base's endpoint could write into —
     * and with {@code replace} delete from — another's store.
     *
     * @param ragConfigId
     *            the RAG configuration's id
     * @param documentContent
     *            raw text content of the document
     * @param documentName
     *            display name / source of the document
     * @param ragConfig
     *            the RAG configuration defining embedding + store
     * @param replace
     *            whether this document supersedes what was previously ingested
     *            under the same {@code documentName} in this knowledge base. Off,
     *            ingesting a name twice stores both copies and retrieval returns
     *            both
     * @return ingestion ID for status polling
     */
    public String ingest(String ragConfigId, String documentContent, String documentName, RagConfiguration ragConfig, boolean replace) {
        // Resolved before the thread starts, so a configuration that cannot be
        // addressed is refused to the caller rather than reported as "failed" later.
        String kbId = KnowledgeBaseStorage.chunkKbId(ragConfigId, ragConfig);
        String ingestionId = UUID.randomUUID().toString();
        ingestionState.put(statusKey(ragConfigId, ingestionId), "pending");

        // The ingestion writes the knowledge base's stores under the org of the request
        // that started it, not on the virtual thread's own (unbound) one.
        Thread.startVirtualThread(OrgPropagation
                .wrap(() -> processIngestion(ragConfigId, kbId, ingestionId, documentContent, documentName, ragConfig, replace)));

        return ingestionId;
    }

    private void processIngestion(String ragConfigId, String kbId, String ingestionId, String documentContent, String documentName,
                                  RagConfiguration ragConfig, boolean replace) {
        // What the clients this run uses were built with, read while holding them: a
        // failure is scrubbed of exactly these, even if a rotation has since evicted
        // the clients and their references resolve to something else.
        Set<String> clientCredentials = new HashSet<>();
        try {
            ingestionState.put(statusKey(ragConfigId, ingestionId), "processing");
            LOGGER.infof("Starting ingestion %s for KB '%s', document '%s' (replace=%b)", ingestionId, sanitize(kbId), sanitize(documentName),
                    replace);

            // 1. Parse document. Every chunk carries the ingestion that wrote it, which
            // is what lets a replacing ingestion tell its own chunks from the ones it
            // supersedes.
            Document document = Document.from(documentContent, Metadata.from(METADATA_SOURCE, documentName)
                    .put(METADATA_KB_ID, kbId)
                    .put(METADATA_INGESTION_ID, ingestionId)
                    .put(IngestionPipeline.METADATA_INGESTED_AT_MILLIS, Instant.now().toEpochMilli()));

            // 2. Chunk
            DocumentSplitter splitter = DocumentSplitters.recursive(ragConfig.chunkSizeOrDefault(), ragConfig.chunkOverlapOrDefault());

            // Before the store is even built — building may create its table at the
            // configured size — and before a single document is embedded: a knowledge
            // base whose embedding model changed would otherwise add new vectors next to
            // the old ones.
            // The store's grant first: the vector-space check may read the store's
            // catalogue, with the store's credential and no grant check of its own.
            embeddingStoreFactory.requireGranted(ragConfig, KNOWLEDGE_BASE_INGESTION);
            if (vectorSpaceGuard != null) {
                // Not recorded yet for a knowledge base with no record: the embedding
                // may still fail. The writer records it once the provider has answered.
                vectorSpaceGuard.requireCompatibleBeforeEmbedding(ragConfigId, ragConfig);
                vectorSpaceGuard.requireNoReembedInFlight(ragConfigId, ragConfig);
            }
            // 3. Embed + Store
            // DOCUMENT: these vectors are being stored. An asymmetric model embeds a
            // document differently from a query, and gets to know which.
            EmbeddingModel built = embeddingModelFactory.getOrCreate(ragConfig, EmbeddingInputType.DOCUMENT, KNOWLEDGE_BASE_INGESTION);
            clientCredentials.addAll(ResolvedCredentials.heldBy(resolvedCredentials, built));
            // Bound to a deadline of its own: this runs on its own virtual thread, not a
            // request thread, so it may wait out a provider's rate limit for longer than
            // an unbound caller is allowed to.
            EmbeddingModel model = ThrottledEmbeddingModel.boundTo(built, Instant.now().plus(DIRECT_INGESTION_MAX_WAIT));
            Embedder ingestor = new Embedder(splitter, model, built, ragConfigId, ragConfig);

            if (replace) {
                // The factory records its binding against the model it built, not against the
                // deadline-bound copy of it.
                Map<String, String> modelBinding = embeddingModelFactory.bindingOf(built);
                // The lease is held from before embedding until the cleanup is done, so
                // a delete arriving meanwhile — on any instance — waits and then removes
                // these chunks too, instead of answering "deleted" and being undone by
                // them a moment later.
                underDocumentLease(kbId, documentName, replaceLeaseWait, lease -> {
                    // The model was taken before the wait for the lease: a grant narrowed
                    // meanwhile must stop the run before the document reaches the provider
                    // (and before an in-memory store is replaced below).
                    embeddingModelFactory.requireGranted(ragConfig, modelBinding, KNOWLEDGE_BASE_INGESTION);
                    // Looked up only once the lease is held: for an in-memory store built
                    // under another embedding configuration this replaces it, which a
                    // replacement that is then refused the lease must not have done.
                    EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreateForIngestion(ragConfigId, ragConfig,
                            KNOWLEDGE_BASE_INGESTION);
                    clientCredentials.addAll(ResolvedCredentials.heldBy(resolvedCredentials, store));
                    storeAndReplace(ingestor, document, store, storeBinding(ragConfig, store), ragConfig, ragConfigId, kbId, documentName,
                            ingestionId, lease);
                    return null;
                });
            } else {
                // For writing: an in-memory store built under another embedding
                // configuration is replaced rather than mixed with these vectors.
                EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreateForIngestion(ragConfigId, ragConfig,
                        KNOWLEDGE_BASE_INGESTION);
                clientCredentials.addAll(ResolvedCredentials.heldBy(resolvedCredentials, store));
                storeAndReplace(ingestor, document, store, storeBinding(ragConfig, store), ragConfig, ragConfigId, kbId, documentName,
                        ingestionId, null);
            }

            ingestionState.put(statusKey(ragConfigId, ingestionId), "completed");
            LOGGER.infof("Ingestion %s completed for KB '%s'", ingestionId, sanitize(kbId));

        } catch (LeaseUnavailableException e) {
            ingestionState.put(statusKey(ragConfigId, ingestionId), "failed: " + e.getMessage());
            LOGGER.warnf("Ingestion %s for KB '%s' did not run: %s", ingestionId, sanitize(kbId), sanitize(e.getMessage()));
        } catch (Exception e) {
            // The status is returned to anyone with VIEW on the knowledge base — on any
            // node, the cache being shared — so it is a fixed sentence, never the
            // provider's or the driver's text (SQL, host names, echoed input).
            ingestionState.put(statusKey(ragConfigId, ingestionId), "failed: " + RagFailures.clientMessage(e));
            // Never the exception object: the log gets the cause chain redacted of the
            // knowledge base's secrets (or only its classes), and causes or suppressed
            // exceptions nothing inspected are named, not printed.
            var redacted = KnowledgeBaseFailureRedactor.redactFailure(failureRedactor, ragConfig, e, clientCredentials);
            LOGGER.errorf("Ingestion %s failed for KB '%s': %s", ingestionId, sanitize(kbId), redacted.logText());
        }
    }

    /**
     * Splits, embeds and stores one document — what {@code EmbeddingStoreIngestor}
     * does, except that the first embedding is checked against the knowledge base's
     * vector space before anything is written.
     */
    private final class Embedder {
        private final DocumentSplitter splitter;
        private final EmbeddingModel model;
        /**
         * The model as the factory built it: the one its binding and space are recorded
         * for.
         */
        private final EmbeddingModel built;
        private final String ragConfigId;
        private final RagConfiguration ragConfig;
        /**
         * The space {@link #model} was built in. The guard judges and records this, not
         * the configuration resolved again at check time: a {@code ${vars:...}} that
         * changes while a document is being embedded would otherwise be recorded over
         * vectors of the model it used to name.
         */
        private final VectorSpace embeddedWith;

        private Embedder(DocumentSplitter splitter, EmbeddingModel model, EmbeddingModel built, String ragConfigId, RagConfiguration ragConfig) {
            this.splitter = splitter;
            this.model = model;
            this.built = built;
            this.ragConfigId = ragConfigId;
            this.ragConfig = ragConfig;
            this.embeddedWith = embeddingModelFactory != null ? embeddingModelFactory.spaceOf(built) : null;
        }

        void ingest(Document document, EmbeddingStore<TextSegment> store, Map<String, String> storeBinding, LeaseHandle lease,
                    String documentName) {
            List<TextSegment> segments = splitter.split(document);
            if (segments.isEmpty()) {
                return;
            }
            requireOwnerLink();
            // The held model's grant, right before the document text reaches the provider:
            // the model was taken before the store was opened, which can take a while.
            embeddingModelFactory.requireGranted(ragConfig, embeddingModelFactory.bindingOf(built), KNOWLEDGE_BASE_INGESTION);
            List<Embedding> embeddings = model.embedAll(segments).content();
            // The store's grant, against the binding it was built with, before anything
            // below records the knowledge base's model or vector size: a refusal must
            // leave an empty knowledge base unbound, not tied to this run's model (#1179).
            // The embedding call can take long enough for the grant to be narrowed.
            embeddingStoreFactory.requireGranted(ragConfig, storeBinding, KNOWLEDGE_BASE_INGESTION);
            if (vectorSpaceGuard != null && !embeddings.isEmpty()) {
                // The size first, recording nothing: the check below records the model
                // for a knowledge base with none, and an embedding of the wrong size
                // must not leave a model recorded that would refuse the corrected
                // configuration of a knowledge base that still holds no vectors.
                vectorSpaceGuard.verifyDimension(ragConfigId, ragConfig, embeddings.get(0).dimension(), false);
            }
            if (vectorSpaceGuard != null) {
                // Again, now that the provider has answered: a re-embed may have started
                // while this document was being embedded — on any node, so the record is
                // read from the store, not from this node's cache.
                vectorSpaceGuard.requireCompatibleForWrite(ragConfigId, ragConfig, embeddedWith);
                // And the re-embed claim, which a re-embed takes before it probes the
                // model, scans the other knowledge bases and marks the record: a re-embed
                // that has started but not marked yet is seen here too.
                vectorSpaceGuard.requireNoReembedInFlight(ragConfigId, ragConfig);
            }
            if (vectorSpaceGuard != null && !embeddings.isEmpty()) {
                vectorSpaceGuard.verifyDimension(ragConfigId, ragConfig, embeddings.get(0).dimension(), true);
            }
            // The grant lookup can wait (a metadata read), so it comes BEFORE the lease
            // check: a lease that lapsed during the lookup is seen immediately before
            // the write, not after it. A refusal here stores nothing and keeps the
            // previous version.
            embeddingStoreFactory.requireGranted(ragConfig, storeBinding, KNOWLEDGE_BASE_INGESTION);
            requireHeld(lease, documentName, "storing the new version");
            try {
                store.addAll(embeddings, segments);
            } catch (RuntimeException failed) {
                // Some of them may be in the store all the same.
                try {
                    requireStillOwned(store, storeBinding, segments);
                } catch (RuntimeException gone) {
                    failed.addSuppressed(gone);
                }
                throw failed;
            }
            if (vectorSpaceGuard != null) {
                verifyAfterWrite(store, storeBinding, segments);
            }
            requireStillOwned(store, storeBinding, segments);
        }

        /**
         * Before anything is written: what this ingestion may come to owe has to be
         * linked to the owner, whatever state the database is in then.
         */
        private void requireOwnerLink() {
            if (owedRemovals == null || !owedRemovals.isResolvable()) {
                return;
            }
            try {
                owedRemovals.get().requireOwnerLink(ragConfig);
            } catch (RuntimeException e) {
                throw new OperatorFailureException("Nothing was ingested: EDDI could not read what it needs to link this personal knowledge "
                        + "base's content to its owner for a later erasure. This passes once the database answers; ingest the document "
                        + "again.", e);
            }
        }

        /**
         * Takes this ingestion's own chunks out again. For one person's knowledge base,
         * what could not be removed is put on record: an erasure that already answered
         * did not see it.
         */
        private void withdraw(EmbeddingStore<TextSegment> store, Map<String, String> storeBinding, List<TextSegment> segments) {
            Metadata tags = segments.get(0).metadata();
            String ingestionId = tags.getString(METADATA_INGESTION_ID);
            try {
                store.removeAll(chunksOf(tags.getString(METADATA_KB_ID), ingestionId));
            } catch (RuntimeException e) {
                if (KnowledgeBaseAudience.isOwnerOnly(ragConfig)) {
                    boolean recorded = owedRemovals != null && owedRemovals.isResolvable()
                            && owedRemovals.get().oweIngestionRemoval(ragConfigId, ragConfig, storeBinding, ingestionId);
                    LOGGER.errorf("What ingestion %s wrote into knowledge base %s could not be removed again (%s). %s", ingestionId,
                            sanitize(ragConfigId), KnowledgeBaseFailureRedactor.logText(failureRedactor, ragConfig, e),
                            recorded
                                    ? "The removal is on record and retried."
                                    : "Nor could the removal be recorded: remove the entries tagged with that id from the vector store by hand.");
                }
                throw e;
            }
        }

        /**
         * One person's knowledge base may have been deleted, erased or moved while the
         * provider answered. Its vectors were removed then, and these came after: they
         * are taken out again.
         */
        private void requireStillOwned(EmbeddingStore<TextSegment> store, Map<String, String> storeBinding, List<TextSegment> segments) {
            if (!KnowledgeBaseAudience.isOwnerOnly(ragConfig) || ragStore == null || !ragStore.isResolvable()) {
                return;
            }
            try {
                RagConfiguration now = ragStore.get().read(ragConfigId, ragStore.get().getCurrentResourceId(ragConfigId).getVersion());
                if (Objects.equals(now.getOwner(), ragConfig.getOwner()) && Objects.equals(KnowledgeBaseStorage.locationKey(ragConfigId, now),
                        KnowledgeBaseStorage.locationKey(ragConfigId, ragConfig))) {
                    return;
                }
            } catch (IResourceStore.ResourceNotFoundException e) {
                LOGGER.debugf("Knowledge base %s was deleted during an ingestion", sanitize(ragConfigId));
            } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                LOGGER.warnf("Knowledge base %s could not be read after an ingestion; its chunks are removed again", sanitize(ragConfigId));
            }
            withdraw(store, storeBinding, segments);
            throw new IllegalStateException("The knowledge base was deleted or moved while this document was being ingested");
        }

        /**
         * The checks above cannot stop a re-embed that claims the knowledge base after
         * them and removes its vectors before this write lands: the delete does not see
         * rows not yet committed, so they would stay — vectors of the model this
         * ingestion was configured with, in a knowledge base rebuilt for another. So
         * the same checks run again once the write is in. A re-embed marks the record
         * (and holds its claim) before it removes anything, so a write its removal
         * missed is committed after the mark and meets it here; then this ingestion's
         * own chunks — tagged with its ingestion id — are taken out again and the
         * ingestion fails. A re-embed that has already finished is met as its record:
         * the same model, and the vectors are right; another one, and they are removed.
         */
        private void verifyAfterWrite(EmbeddingStore<TextSegment> store, Map<String, String> storeBinding, List<TextSegment> segments) {
            try {
                vectorSpaceGuard.requireCompatibleForWrite(ragConfigId, ragConfig, embeddedWith);
                vectorSpaceGuard.requireNoReembedInFlight(ragConfigId, ragConfig);
            } catch (RuntimeException refused) {
                try {
                    withdraw(store, storeBinding, segments);
                } catch (RuntimeException withdrawal) {
                    refused.addSuppressed(withdrawal);
                    LOGGER.errorf("Ingestion into knowledge base %s was refused after its chunks were written (a re-embed or a model "
                            + "change met it), and they could not be removed again; re-embed the knowledge base: %s",
                            sanitize(ragConfigId), KnowledgeBaseFailureRedactor.logText(failureRedactor, ragConfig, withdrawal));
                }
                throw refused;
            }
        }
    }

    /**
     * Embeds and stores the document and, given a {@code lease} (a replacement),
     * then removes what was stored under its name before.
     * <p>
     * Embedding and storing are separate steps so the lease can be checked between
     * them. A vector store cannot check a fencing token, so the closest this gets
     * to a fenced write is refusing to start one once the lease is known to be lost
     * — and a lease is reported lost while there is still margin before any other
     * node can take it over (see {@code KvLeaseManager}), which is the time a write
     * started on a held lease has to finish in.
     */
    private void storeAndReplace(Embedder ingestor, Document document, EmbeddingStore<TextSegment> store, Map<String, String> storeBinding,
                                 RagConfiguration ragConfig, String ragConfigId, String kbId, String documentName, String ingestionId,
                                 LeaseHandle lease) {
        ingestor.ingest(document, store, storeBinding, lease, documentName);

        // 4. Replace: remove what the document had before, AFTER the new version is
        // stored — a failure above leaves the previous version retrievable rather
        // than leaving the document with no vectors at all. Chunks written before
        // chunks were tagged with an ingestion id carry no such key, and
        // isNotEqualTo matches them too, so they are superseded as well.
        if (lease != null) {
            try {
                // The grant lookup first, the lease check right before the removal: a
                // lease lost during the lookup must stop the delete, which would match a
                // successor's chunks. A refusal leaves both versions retrievable, which
                // the warning below reports.
                embeddingStoreFactory.requireGranted(ragConfig, storeBinding, KNOWLEDGE_BASE_INGESTION);
                requireHeld(lease, documentName, "removing the previous version");
                store.removeAll(metadataKey(METADATA_SOURCE).isEqualTo(documentName)
                        .and(metadataKey(METADATA_KB_ID).isEqualTo(kbId))
                        .and(metadataKey(METADATA_INGESTION_ID).isNotEqualTo(ingestionId)));
            } catch (UnsupportedOperationException e) {
                String warning = "The new version is stored, but this knowledge base's vector store cannot delete by metadata, "
                        + "so the previous version of '" + documentName + "' is still retrievable alongside it.";
                ingestionState.put(warningKey(ragConfigId, ingestionId), warning);
                LOGGER.warnf("Ingestion %s for KB '%s': %s", ingestionId, sanitize(kbId), sanitize(warning));
            } catch (RuntimeException e) {
                // The new chunks are already stored, so a failed delete (pgvector wraps
                // its SQLException in a RuntimeException), or a lease lost or a grant refused
                // before it,
                // leaves both versions retrievable. Still a failure — the operator should
                // retry, and a retry removes every version but its own — but the status
                // says what state it left, rather than a bare "failed".
                ingestionState.put(warningKey(ragConfigId, ingestionId),
                        "The new version of '" + documentName + "' is stored, but removing the previous "
                                + "version failed, so both may be retrievable until the replacement is retried.");
                throw e;
            }
        }
    }

    /**
     * The binding {@code store} was built with, to re-check its grant against: the
     * factory's own cache key, never a fresh expansion, which a variable repointed
     * meanwhile could make name another secret than the store's credential. A store
     * the factory does not cache (in-memory) holds no secret. When the cache entry
     * changed before it could be read back, a configuration with a credential is
     * refused rather than checked against a fresh expansion.
     */
    private Map<String, String> storeBinding(RagConfiguration ragConfig, EmbeddingStore<TextSegment> store) {
        Map<String, String> builtWith = embeddingStoreFactory.bindingOf(store);
        if (builtWith != null) {
            return builtWith;
        }
        Map<String, String> current = embeddingStoreFactory.credentialBinding(ragConfig);
        if (current == null || current.isEmpty()) {
            return Map.of();
        }
        throw new SecretResolver.SecretNotGrantedException("The credential the vector store of knowledge base '" + sanitize(ragConfig.getName())
                + "' was built with could not be verified (its cache entry changed while the ingestion started). Retry the ingestion.");
    }

    /**
     * The lock that serializes everything that removes a document's chunks by name:
     * a replacing ingestion and {@link #delete}. Shared, so the two are ordered: a
     * delete never lands between a replacement's store and its cleanup, where it
     * would take the new chunks along with the old and leave a replacement that
     * reports "completed" over a document with no text, and a delete answered while
     * a replacement is still embedding cannot be undone by that replacement's
     * chunks arriving a moment later — the delete waits, and then removes them too.
     */
    ReentrantLock documentLock(String kbId, String documentName) {
        return replaceLocks.get(new ReplaceKey(kbId, documentName), key -> new ReentrantLock());
    }

    /**
     * Refuses to go on once the document's lease is lost: another instance may hold
     * it by now, and this write would undo what it did.
     */
    private static void requireHeld(LeaseHandle lease, String documentName, String step) {
        if (lease != null && lease.isLost()) {
            throw new LeaseLostException("This instance lost the lease on document '" + sanitize(documentName) + "' before " + step
                    + ", so it stopped rather than overwrite what another instance may have done meanwhile. Retry the ingestion.");
        }
    }

    /**
     * The lease key of a document: the {@code rag.} prefix and a hash of the chunk
     * {@code kbId} tag and the name — exactly the scope a cleanup deletes by. Not
     * the RAG configuration id: two configurations whose names collide share their
     * table and their tag, and so must share the lease. A name is caller-chosen
     * text and never lands in a key in clear.
     */
    public static String documentLeaseKey(String kbId, String documentName) {
        return IConversationLeaseManager.RAG_DOCUMENT + KvKeys.hashed(kbId + "|" + documentName);
    }

    /**
     * Runs {@code work} while this instance holds the document's lock and its
     * lease, and releases both afterwards, whether {@code work} returns or throws.
     * Everything that removes a document's chunks by name runs under it: a
     * replacing ingestion (from before it embeds until its cleanup is done) and a
     * delete. In NATS mode the lease is cluster-wide, renewed by the lease
     * manager's heartbeat for as long as {@code work} runs, and reported through
     * {@link LeaseHandle#isLost()} once it could not be renewed; in in-memory mode
     * the local lock is the whole exclusion.
     *
     * @param maxWait
     *            how long to wait for the lock and the lease together
     * @param work
     *            runs with the held lease; check {@link LeaseHandle#isLost()}
     *            before each write to the vector store
     * @return what {@code work} returned
     * @throws LeaseUnavailableException
     *             when the document was still held by somebody else when
     *             {@code maxWait} passed, or its lease could not be had at all
     *             (NATS unreachable under the {@code reject} degraded policy, the
     *             node shutting down or drained); {@code work} has not run
     */
    public <T> T underDocumentLease(String kbId, String documentName, Duration maxWait, Function<LeaseHandle, T> work) {
        long deadline = System.nanoTime() + maxWait.toNanos();
        ReentrantLock lock = documentLock(kbId, documentName);
        try {
            if (!lock.tryLock(maxWait.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new LeaseUnavailableException(LeaseUnavailableException.Reason.TIMEOUT, null,
                        "Document '" + sanitize(documentName) + "' is being replaced or deleted on this instance");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LeaseUnavailableException(LeaseUnavailableException.Reason.SHUTTING_DOWN, null,
                    "Interrupted while waiting for document '" + sanitize(documentName) + "'");
        }
        try {
            Duration remaining = Duration.ofNanos(Math.max(MIN_LEASE_WAIT.toNanos(), deadline - System.nanoTime()));
            LeaseHandle lease = acquire(documentLeaseKey(kbId, documentName), remaining, documentName);
            try {
                return work.apply(lease);
            } finally {
                leases.release(lease);
            }
        } finally {
            lock.unlock();
        }
    }

    private LeaseHandle acquire(String key, Duration maxWait, String documentName) {
        long deadlineNanos = System.nanoTime() + maxWait.toNanos();
        CompletableFuture<LeaseHandle> pending = leases.acquireKey(key, maxWait).toCompletableFuture();
        try {
            LeaseHandle granted = pending.get(maxWait.plus(ACQUIRE_SLACK).toMillis(), TimeUnit.MILLISECONDS);
            // A grant that arrives after the wait is released unused, so a delete keeps
            // its documented bound.
            if (System.nanoTime() > deadlineNanos) {
                leases.release(granted);
                throw new LeaseUnavailableException(LeaseUnavailableException.Reason.TIMEOUT, null,
                        "Document '" + sanitize(documentName) + "' is being replaced or deleted on another instance");
            }
            return granted;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof LeaseUnavailableException unavailable) {
                throw new LeaseUnavailableException(unavailable.reason(), unavailable.holderNode(), describe(unavailable, documentName));
            }
            throw new IllegalStateException("Could not acquire the lease on document '" + sanitize(documentName) + "': " + e.getCause(),
                    e.getCause());
        } catch (TimeoutException e) {
            releaseWhenGranted(pending);
            throw new LeaseUnavailableException(LeaseUnavailableException.Reason.TIMEOUT, null,
                    "Document '" + sanitize(documentName) + "' is being replaced or deleted on another instance");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            releaseWhenGranted(pending);
            throw new LeaseUnavailableException(LeaseUnavailableException.Reason.SHUTTING_DOWN, null,
                    "Interrupted while waiting for document '" + sanitize(documentName) + "'");
        }
    }

    /**
     * A lease granted after its caller stopped waiting must not stay held — and
     * renewed by the heartbeat — with nobody to release it.
     */
    private void releaseWhenGranted(CompletableFuture<LeaseHandle> pending) {
        pending.whenComplete((handle, failure) -> {
            if (handle != null) {
                leases.release(handle);
            }
        });
    }

    private static String describe(LeaseUnavailableException e, String documentName) {
        return switch (e.reason()) {
            case TIMEOUT -> "Document '" + sanitize(documentName) + "' is being replaced or deleted on another instance"
                    + (e.holderNode() != null ? " (" + sanitize(e.holderNode()) + ")" : "");
            case DEGRADED -> "The cluster lease on document '" + sanitize(documentName) + "' cannot be taken while NATS is unreachable";
            case SHUTTING_DOWN -> "This instance is shutting down";
            case DRAINING -> "This instance is drained and takes no new work";
        };
    }

    /**
     * A write stopped because its document's lease could not be renewed: NATS went
     * away, or another instance took it over. Nothing was written after that; the
     * same write may succeed later.
     */
    public static final class LeaseLostException extends OperatorFailureException {

        LeaseLostException(String message) {
            super(message);
        }
    }

    /**
     * Whether this instance takes no new document lease now, because it is drained
     * or shutting down: every write to an index would be refused here.
     */
    public boolean refusesNewWrites() {
        return leases.refusesNewLeases();
    }

    /** What {@link #delete} did. */
    public enum DeleteOutcome {
        /** Every chunk ingested under the name was removed (zero is not an error). */
        DELETED,
        /**
         * The vector store cannot delete by metadata, so nothing was removed and the
         * text is still retrievable.
         */
        UNSUPPORTED,
        /**
         * The document stayed held — by a replacement or delete of this name, here or
         * on another instance — for longer than {@link #deleteLockTimeout}, or its
         * cluster lease could not be had at all (NATS unreachable under the
         * {@code reject} degraded policy, the node shutting down or drained), or was
         * lost before the removal; nothing was removed and the call can be retried.
         */
        BUSY
    }

    /**
     * How long {@link #delete} waits for a replacement of the same name to finish.
     * A replacement holds the lock while it embeds, which for a large document can
     * take a while; a request thread should not wait indefinitely. Not final only
     * so a test can shorten it.
     */
    Duration deleteLockTimeout = Duration.ofSeconds(30);

    /**
     * Shortens or lengthens the wait of {@link #delete}; for tests and tuning. The
     * wait can run over by up to {@code MIN_LEASE_WAIT} plus {@code ACQUIRE_SLACK}.
     */
    public void setDeleteLockTimeout(Duration deleteLockTimeout) {
        this.deleteLockTimeout = deleteLockTimeout;
    }

    /**
     * Removes what {@link #ingest} stored under {@code documentName} in this
     * knowledge base — the same chunks {@code replace=true} supersedes: those
     * tagged with the name as {@code source} and with this knowledge base's
     * {@code kbId}, whichever ingestion wrote them. Synchronous; runs under the
     * per-document lock and cluster lease a replacement takes (see
     * {@link #underDocumentLease}).
     * <p>
     * Chunks written by an ingestion source are never matched: they carry the
     * source's name as {@code sourceName} and are owned by a {@code sourceKey}, and
     * no {@code source} key — the filter below cannot select them. They are removed
     * through the source.
     *
     * @param ragConfigId
     *            the RAG configuration's id
     * @param documentName
     *            the name the document was ingested under; required — and never the
     *            {@code unnamed} default, which every unnamed document shares
     * @param ragConfig
     *            the RAG configuration, which decides the store and the chunk tag
     * @return what was done
     * @throws IllegalArgumentException
     *             when the name is missing, or the configuration cannot be
     *             addressed
     * @throws RuntimeException
     *             when the store fails to delete; the client should retry
     */
    public DeleteOutcome delete(String ragConfigId, String documentName, RagConfiguration ragConfig) {
        if (documentName == null || documentName.isBlank()) {
            throw new IllegalArgumentException("A document name is required to delete a document");
        }
        String kbId = KnowledgeBaseStorage.chunkKbId(ragConfigId, ragConfig);

        try {
            return underDocumentLease(kbId, documentName, deleteLockTimeout, lease -> {
                try {
                    // Not getOrCreateForIngestion: for an in-memory knowledge base that would
                    // replace a store built under another embedding configuration, and a
                    // delete has no say in which vectors are current.
                    EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreate(ragConfigId, ragConfig, KNOWLEDGE_BASE_INGESTION);
                    // After the lookup, which can open a connection: a lease lost meanwhile
                    // means another node may have replaced the document by now.
                    if (lease.isLost()) {
                        LOGGER.warnf("Delete of document '%s' from KB '%s' not run: the lease was lost before the removal", sanitize(documentName),
                                sanitize(kbId));
                        return DeleteOutcome.BUSY;
                    }
                    store.removeAll(metadataKey(METADATA_SOURCE).isEqualTo(documentName)
                            .and(metadataKey(METADATA_KB_ID).isEqualTo(kbId)));
                    LOGGER.infof("Deleted document '%s' from KB '%s'", sanitize(documentName), sanitize(kbId));
                    return DeleteOutcome.DELETED;
                } catch (UnsupportedOperationException e) {
                    LOGGER.warnf("KB '%s' cannot delete by metadata, so document '%s' was not deleted: %s", sanitize(kbId),
                            sanitize(documentName), e.getMessage());
                    return DeleteOutcome.UNSUPPORTED;
                }
            });
        } catch (LeaseUnavailableException e) {
            LOGGER.infof("Delete of document '%s' from KB '%s' not run (%s): %s", sanitize(documentName), sanitize(kbId), e.reason(),
                    sanitize(e.getMessage()));
            return DeleteOutcome.BUSY;
        }
    }

    /**
     * Stores prepared document text in a <em>document index</em>, replacing what
     * the index held for the same document. Synchronous: the caller — a background
     * document job — owns the thread and needs the failure.
     *
     * <p>
     * The chunks are told apart from everything else in the index's store by
     * metadata this method sets and no caller can choose:
     * <ul>
     * <li>{@code kbId} = {@link KnowledgeBaseStorage#docLibKbId} of the
     * configuration — derived from its id, never passed in, so a caller cannot
     * write under another knowledge base's tag (the 6.5.0 mistake this class's
     * {@link #ingest} Javadoc records);</li>
     * <li>{@code sourceKey} = the document owner, {@code doclib|<ownerKey>};</li>
     * <li>{@code documentId} = the root attachment's storage reference.</li>
     * </ul>
     * pgvector indexes {@code (documentId, sourceKey)}, which serves the owner
     * filter retrieval builds.
     *
     * <p>
     * The configuration must be eligible
     * ({@link DocumentIndexEligibility#ineligibility}) at the moment of the write:
     * the check runs here, before anything is embedded, whatever the caller checked
     * earlier.
     *
     * <p>
     * Replacement: the new chunks are stored first and then every older chunk of
     * the document — whatever its {@code sourceKey}, so a re-index after an owner
     * change leaves nothing under the previous owner — is removed, under the
     * document's lock and cluster lease ({@link #underDocumentLease}, keyed by the
     * {@code doclib:} tag and the document id).
     *
     * @param ragConfigId
     *            the document index's RAG configuration id
     * @param ragConfig
     *            that configuration
     * @param segments
     *            the prepared text; at least one
     * @param sourceKey
     *            the owner, {@code doclib|<ownerKey>}
     * @param documentId
     *            the root's storage reference
     * @return what langchain4j reports for the ingestion (token usage)
     * @throws IllegalStateException
     *             when the configuration is not an eligible document index, or the
     *             store cannot delete the document's previous chunks (the new ones
     *             are then stored alongside them), or the lease was lost, or an
     *             in-memory index holds vectors of another embedding configuration
     *             (nothing is stored, and its documents are kept)
     * @throws LeaseUnavailableException
     *             when the document stayed held by another replacement or delete
     *             past the wait, or its lease could not be had at all; nothing was
     *             stored
     * @throws IllegalArgumentException
     *             when an argument is missing or malformed
     */
    public IngestionResult ingestPrepared(String ragConfigId, RagConfiguration ragConfig, List<PreparedSegment> segments, String sourceKey,
                                          String documentId) {
        PreparedWrite write = preparedWrite(ragConfigId, ragConfig, segments, sourceKey, documentId, UUID.randomUUID().toString());
        // The document's lock and cluster lease, keyed by the doclib: tag and the
        // document id: exactly the scope the cleanup below deletes by.
        return underDocumentLease(write.kbId(), documentId, replaceLeaseWait, lease -> {
            EmbeddingStore<TextSegment> store = embedAndAdd(write, lease);
            IngestionResult result = new IngestionResult(write.tokenUsage);
            removeOtherIngestions(write.ragConfigId(), ragConfig, store, write.storeBinding, write.kbId(), documentId, write.ingestionId(), lease,
                    () -> true);
            LOGGER.infof("Indexed %d prepared segment(s) of a document into document index %s", segments.size(), sanitize(ragConfigId));
            return result;
        });
    }

    /**
     * Adds prepared text to a document index <b>without</b> removing anything: the
     * first part of a replacement that is written in several calls — a background
     * job that indexes a large document a window of pages at a time, heartbeating
     * and admitting its spend between windows. Every call of one replacement passes
     * the same {@code ingestionId}; {@link #finalizePrepared} then removes every
     * other chunk of the document. Until then, the document's previous chunks and
     * the ones added so far are both stored.
     * <p>
     * The tags, the eligibility check, the grants and the lease are those of
     * {@link #ingestPrepared}; the lease is held for this call only.
     *
     * @param ingestionId
     *            the replacement's id, chosen by the caller and the same for all
     *            its calls; at most {@value #MAX_INGESTION_ID_LENGTH} characters
     * @return what langchain4j reports for this call (token usage)
     * @throws IllegalStateException
     *             as {@link #ingestPrepared}
     * @throws LeaseUnavailableException
     *             as {@link #ingestPrepared}
     * @throws IllegalArgumentException
     *             when an argument is missing or malformed
     */
    public IngestionResult appendPrepared(String ragConfigId, RagConfiguration ragConfig, List<PreparedSegment> segments, String sourceKey,
                                          String documentId, String ingestionId) {
        requireIngestionId(ingestionId);
        PreparedWrite write = preparedWrite(ragConfigId, ragConfig, segments, sourceKey, documentId, ingestionId);
        return underDocumentLease(write.kbId(), documentId, replaceLeaseWait, lease -> {
            embedAndAdd(write, lease);
            return new IngestionResult(write.tokenUsage);
        });
    }

    /**
     * Ends a replacement written with {@link #appendPrepared}: removes every chunk
     * of the document in this index — whatever its {@code sourceKey} — that was not
     * written under {@code ingestionId}. Not refused for eligibility: it only
     * removes.
     *
     * @return what was done; {@link DeleteOutcome#UNSUPPORTED} when the store
     *         cannot delete by metadata
     * @throws LeaseUnavailableException
     *             when the document stayed held past the wait
     */
    public DeleteOutcome finalizePrepared(String ragConfigId, RagConfiguration ragConfig, String documentId, String ingestionId) {
        return finalizePrepared(ragConfigId, ragConfig, documentId, ingestionId, () -> true);
    }

    /**
     * {@link #finalizePrepared(String, RagConfiguration, String, String)} for a
     * caller that can be superseded. {@code stillCurrent} is asked once the
     * document's lease is held, however long that took: a later run that has
     * indexed the document in the meantime is then not removed by this one.
     *
     * @return {@link DeleteOutcome#BUSY} and nothing removed when
     *         {@code stillCurrent} says no
     */
    public DeleteOutcome finalizePrepared(String ragConfigId, RagConfiguration ragConfig, String documentId, String ingestionId,
                                          BooleanSupplier stillCurrent) {
        requireDocumentId(documentId);
        requireIngestionId(ingestionId);
        String kbId = KnowledgeBaseStorage.docLibKbId(ragConfigId);
        return underDocumentLease(kbId, documentId, replaceLeaseWait, lease -> {
            EmbeddingStore<TextSegment> store = VectorStoreUnreachableException
                    .during(() -> embeddingStoreFactory.getOrCreate(ragConfigId, ragConfig, KNOWLEDGE_BASE_INGESTION));
            try {
                return removeOtherIngestions(ragConfigId, ragConfig, store, storeBinding(ragConfig, store), kbId, documentId, ingestionId, lease,
                        stillCurrent) ? DeleteOutcome.DELETED : DeleteOutcome.BUSY;
            } catch (IllegalStateException e) {
                if (e.getCause() instanceof UnsupportedOperationException || e.getCause() instanceof UnsupportedFeatureException) {
                    LOGGER.warnf("%s", sanitize(e.getMessage()));
                    return DeleteOutcome.UNSUPPORTED;
                }
                throw e;
            }
        });
    }

    /**
     * Abandons a replacement written with {@link #appendPrepared}: removes the
     * chunks of the document written under {@code ingestionId}, and nothing else.
     * Called by a job that stops before {@link #finalizePrepared} — its root was
     * deleted, its user erased, its spend postponed — so a partial index neither
     * outlives the root nor sits beside the document's complete previous one. Never
     * throws: a failure is logged, and the chunks go with the root.
     */
    public void discardPrepared(String ragConfigId, RagConfiguration ragConfig, String documentId, String ingestionId) {
        try {
            requireDocumentId(documentId);
            requireIngestionId(ingestionId);
            String kbId = KnowledgeBaseStorage.docLibKbId(ragConfigId);
            EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreate(ragConfigId, ragConfig, KNOWLEDGE_BASE_INGESTION);
            store.removeAll(documentChunks(kbId, documentId).and(metadataKey(METADATA_INGESTION_ID).isEqualTo(ingestionId)));
        } catch (RuntimeException e) {
            LOGGER.warnf("The partial chunks of a document in document index %s could not be removed: %s", sanitize(ragConfigId),
                    sanitize(e.getMessage()));
        }
    }

    /**
     * Removes every chunk an owner holds in a document index: those tagged
     * {@link KnowledgeBaseStorage#docLibKbId} of the configuration whose
     * {@code sourceKey} is {@code doclib|<ownerKey>}. The GDPR safety net for a
     * user's personal documents; chunks of a document are otherwise removed by
     * {@link #deleteByDocumentId}, because a filter by the current owner misses
     * chunks written before an owner change. Never refused for eligibility.
     *
     * @param ownerKey
     *            the owner key, without the {@code doclib|} prefix
     * @return what was done
     * @throws IllegalArgumentException
     *             when the owner key is blank
     * @throws RuntimeException
     *             when the store fails to delete; the caller should retry
     */
    public DeleteOutcome deleteByOwner(String ragConfigId, RagConfiguration ragConfig, String ownerKey) {
        if (ownerKey == null || ownerKey.isBlank()) {
            throw new IllegalArgumentException("An owner key is required");
        }
        String kbId = KnowledgeBaseStorage.docLibKbId(ragConfigId);
        EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreate(ragConfigId, ragConfig, KNOWLEDGE_BASE_INGESTION);
        try {
            store.removeAll(metadataKey(METADATA_KB_ID).isEqualTo(kbId)
                    .and(metadataKey(IngestionPipeline.METADATA_SOURCE_KEY).isEqualTo(DOCLIB_SOURCE_KEY_PREFIX + ownerKey)));
            return DeleteOutcome.DELETED;
        } catch (UnsupportedOperationException | UnsupportedFeatureException e) {
            LOGGER.warnf("Document index %s cannot delete by metadata, so an owner's chunks were not deleted: %s", sanitize(ragConfigId),
                    e.getMessage());
            return DeleteOutcome.UNSUPPORTED;
        }
    }

    /**
     * One document a semantic search may return chunks of, with the key of its
     * owner — the <b>root's</b> owner, never the asking conversation's.
     *
     * @param documentId
     *            the root's storage reference
     * @param ownerKey
     *            the root's owner key, without the {@code doclib|} prefix
     */
    public record DocumentScope(String documentId, String ownerKey) {

        public DocumentScope {
            if (documentId == null || documentId.isBlank()) {
                throw new IllegalArgumentException("A document scope needs the root's storage reference");
            }
            if (ownerKey == null || ownerKey.isBlank()) {
                throw new IllegalArgumentException("A document scope needs the root's owner key");
            }
        }
    }

    /**
     * The grant check of the knowledge base's vector store for {@code access},
     * without opening anything: for a caller that is about to ask something that
     * may read the store's catalogue (the vector-space check) before it searches.
     *
     * @throws SecretResolver.SecretNotGrantedException
     *             when a referenced secret is not granted to {@code access}
     */
    public void requireStoreGranted(RagConfiguration ragConfig, SecretAccess access) {
        embeddingStoreFactory.requireGranted(ragConfig, access);
    }

    /**
     * Searches a document index for the chunks closest in meaning to {@code query},
     * among the documents in {@code scopes} only. The filter is built here and
     * nowhere else: the index's tag, and for each document its id <b>and</b> its
     * owner's {@code sourceKey}. A caller names documents and owners; it never
     * supplies a filter, and the query string is the only thing a model
     * contributes.
     *
     * @param scopes
     *            the documents to search, each with its root's owner key; at least
     *            one
     * @param query
     *            the text to search for; must not be blank
     * @param maxResults
     *            the most chunks to return, at least 1
     * @param minScore
     *            the lowest similarity returned, from 0 to 1
     * @param firstPage
     *            the first page whose chunks may be returned
     *            ({@link #PREPARED_PAGE_KEY}), or {@code null} for no lower bound
     * @param lastPage
     *            the last such page, or {@code null} for no upper bound
     * @param access
     *            whom the embedding model's and the store's secrets are resolved
     *            for
     * @return the matches, best first
     * @throws IllegalStateException
     *             when the configuration is not an eligible document index
     * @throws IllegalArgumentException
     *             when an argument is missing or malformed
     */
    public List<EmbeddingMatch<TextSegment>> searchPrepared(String ragConfigId, RagConfiguration ragConfig, List<DocumentScope> scopes,
                                                            String query, int maxResults, double minScore, Integer firstPage, Integer lastPage,
                                                            SecretAccess access) {
        String ineligible = DocumentIndexEligibility.ineligibility(ragConfig);
        if (ineligible != null) {
            throw new IllegalStateException("Knowledge base " + sanitize(ragConfigId) + " is not a document index: " + ineligible);
        }
        if (scopes == null || scopes.isEmpty() || scopes.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("A document search names at least one document");
        }
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("A document search needs a query");
        }
        if (maxResults < 1) {
            throw new IllegalArgumentException("A document search returns at least one chunk");
        }
        Filter filter = documentQueryFilter(KnowledgeBaseStorage.docLibKbId(ragConfigId), scopes);
        // The pages asked for are bounds of the query, not a filter of its results: a
        // range far into the document must not be crowded out by better pages
        // elsewhere.
        if (firstPage != null) {
            filter = filter.and(metadataKey(PREPARED_PAGE_KEY).isGreaterThanOrEqualTo(firstPage));
        }
        if (lastPage != null) {
            filter = filter.and(metadataKey(PREPARED_PAGE_KEY).isLessThanOrEqualTo(lastPage));
        }
        EmbeddingModel model = embeddingModelFactory.getOrCreate(ragConfig, EmbeddingInputType.QUERY, access);
        EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreate(ragConfigId, ragConfig, access);
        // As retrieval does: the model is held across opening the store, which can read
        // grant metadata, so a grant revoked meanwhile stops the call.
        embeddingModelFactory.requireGranted(ragConfig, embeddingModelFactory.bindingOf(model), access);
        Embedding queryEmbedding = model.embed(query).content();
        EmbeddingSearchRequest request = EmbeddingSearchRequest.builder().queryEmbedding(queryEmbedding).maxResults(maxResults)
                .minScore(Math.max(0.0, Math.min(1.0, minScore))).filter(filter).build();
        return store.search(request).matches();
    }

    /**
     * The filter of a document search: the index's tag, and any of the documents
     * each with its own owner's {@code sourceKey}. Built from server-side values
     * only; package-private so a test can inspect it.
     */
    static Filter documentQueryFilter(String docLibKbId, List<DocumentScope> scopes) {
        Filter documents = null;
        for (DocumentScope scope : scopes) {
            Filter one = metadataKey(IngestionPipeline.METADATA_DOCUMENT_ID).isEqualTo(scope.documentId())
                    .and(metadataKey(IngestionPipeline.METADATA_SOURCE_KEY).isEqualTo(DOCLIB_SOURCE_KEY_PREFIX + scope.ownerKey()));
            documents = documents == null ? one : documents.or(one);
        }
        return metadataKey(METADATA_KB_ID).isEqualTo(docLibKbId).and(documents);
    }

    /**
     * The metadata key a prepared segment's page is stored under, which
     * {@link #searchPrepared} bounds by.
     */
    public static final String PREPARED_PAGE_KEY = "page";

    /** The most characters of an {@link #appendPrepared} ingestion id. */
    public static final int MAX_INGESTION_ID_LENGTH = 128;

    private static void requireIngestionId(String ingestionId) {
        if (ingestionId == null || ingestionId.isBlank() || ingestionId.length() > MAX_INGESTION_ID_LENGTH) {
            throw new IllegalArgumentException("An ingestion id of 1 to " + MAX_INGESTION_ID_LENGTH + " characters is required");
        }
    }

    /**
     * A validated write of prepared text: the documents with their tags, the
     * splitter and the model it is embedded with. Mutable only in what one write
     * learns on its way: the store's binding and the token usage.
     */
    private static final class PreparedWrite {
        private final String ragConfigId;
        private final RagConfiguration ragConfig;
        private final String kbId;
        private final String documentId;
        private final String ingestionId;
        private final List<Document> documents;
        private final DocumentSplitter splitter;
        private final EmbeddingModel model;
        private final Map<String, String> modelBinding;
        private Map<String, String> storeBinding;
        private TokenUsage tokenUsage;

        private PreparedWrite(String ragConfigId, RagConfiguration ragConfig, String kbId, String documentId, String ingestionId,
                List<Document> documents, DocumentSplitter splitter, EmbeddingModel model, Map<String, String> modelBinding) {
            this.ragConfigId = ragConfigId;
            this.ragConfig = ragConfig;
            this.kbId = kbId;
            this.documentId = documentId;
            this.ingestionId = ingestionId;
            this.documents = documents;
            this.splitter = splitter;
            this.model = model;
            this.modelBinding = modelBinding;
        }

        String ragConfigId() {
            return ragConfigId;
        }

        String kbId() {
            return kbId;
        }

        String ingestionId() {
            return ingestionId;
        }
    }

    /**
     * Checks a write of prepared text — eligibility first, before anything is
     * embedded — and tags its documents.
     */
    private PreparedWrite preparedWrite(String ragConfigId, RagConfiguration ragConfig, List<PreparedSegment> segments, String sourceKey,
                                        String documentId, String ingestionId) {
        String ineligible = DocumentIndexEligibility.ineligibility(ragConfig);
        if (ineligible != null) {
            throw new IllegalStateException("Knowledge base " + sanitize(ragConfigId) + " cannot hold document chunks: " + ineligible);
        }
        String kbId = KnowledgeBaseStorage.docLibKbId(ragConfigId);
        if (sourceKey == null || !sourceKey.startsWith(DOCLIB_SOURCE_KEY_PREFIX) || sourceKey.length() == DOCLIB_SOURCE_KEY_PREFIX.length()) {
            throw new IllegalArgumentException("A document chunk's sourceKey is '" + DOCLIB_SOURCE_KEY_PREFIX + "<ownerKey>'");
        }
        requireDocumentId(documentId);
        if (segments == null || segments.isEmpty()) {
            throw new IllegalArgumentException("Nothing to index; use deleteByDocumentId to remove a document");
        }
        List<Document> documents = new ArrayList<>(segments.size());
        long ingestedAtMillis = Instant.now().toEpochMilli();
        for (PreparedSegment segment : segments) {
            if (segment == null) {
                throw new IllegalArgumentException("A prepared segment is null");
            }
            // The segment's own metadata first, the identifying keys last: a key set
            // here wins, whatever the segment carried (PreparedSegment refuses them too).
            Metadata metadata = Metadata.from(segment.metadata());
            metadata.put(METADATA_KB_ID, kbId)
                    .put(IngestionPipeline.METADATA_SOURCE_KEY, sourceKey)
                    .put(IngestionPipeline.METADATA_DOCUMENT_ID, documentId)
                    .put(METADATA_INGESTION_ID, ingestionId)
                    .put(IngestionPipeline.METADATA_INGESTED_AT_MILLIS, ingestedAtMillis);
            documents.add(Document.from(segment.text(), metadata));
        }
        DocumentSplitter splitter = DocumentSplitters.recursive(ragConfig.chunkSizeOrDefault(), ragConfig.chunkOverlapOrDefault());
        EmbeddingModel model = embeddingModelFactory.getOrCreate(ragConfig, EmbeddingInputType.DOCUMENT, KNOWLEDGE_BASE_INGESTION);
        return new PreparedWrite(ragConfigId, ragConfig, kbId, documentId, ingestionId, documents, splitter, model,
                embeddingModelFactory.bindingOf(model));
    }

    /**
     * Splits, embeds and stores a prepared write while its lease is held. Returns
     * the store it was written to.
     */
    private EmbeddingStore<TextSegment> embedAndAdd(PreparedWrite write, LeaseHandle lease) {
        RagConfiguration ragConfig = write.ragConfig;
        // The model was taken before the wait for the lease: a grant narrowed
        // meanwhile must stop the write before the text reaches the provider (#1179).
        embeddingModelFactory.requireGranted(ragConfig, write.modelBinding, KNOWLEDGE_BASE_INGESTION);
        // Never the replacing lookup: an in-memory store built under another
        // embedding configuration (a ${vars:...} model that changed, a stale
        // configuration) would be replaced, discarding the index's other
        // documents, which nothing re-embeds. The write is refused instead and the
        // store keeps them. Saving such a change is refused by the RAG store.
        EmbeddingStore<TextSegment> store = VectorStoreUnreachableException
                .during(() -> embeddingStoreFactory.getOrCreateKeepingDocuments(write.ragConfigId, ragConfig, KNOWLEDGE_BASE_INGESTION));
        write.storeBinding = storeBinding(ragConfig, store);
        // Split, embed and store as separate steps, as storeAndReplace does, so the
        // lease is checked after the slow part and before the write: a lease known
        // to be lost by then stops the write instead of restoring chunks that a
        // delete on another instance has removed meanwhile.
        List<TextSegment> textSegments = write.splitter.splitAll(write.documents);
        if (!textSegments.isEmpty()) {
            embeddingModelFactory.requireGranted(ragConfig, write.modelBinding, KNOWLEDGE_BASE_INGESTION);
            Response<List<Embedding>> embedded = EmbeddingProviderUnreachableException.during(() -> write.model.embedAll(textSegments));
            write.tokenUsage = embedded.tokenUsage();
            // The store's grant again, against the binding it was built with: the
            // embedding call can take long enough for the grant to be narrowed (#1179).
            // Before the lease check, which stays immediately ahead of the write: the
            // lookup can wait on a metadata read, and a lease lost meanwhile must stop
            // the write, not be discovered after it.
            embeddingStoreFactory.requireGranted(ragConfig, write.storeBinding, KNOWLEDGE_BASE_INGESTION);
            requireHeld(lease, write.documentId, "storing its chunks");
            VectorStoreUnreachableException.during(() -> {
                store.addAll(embedded.content(), textSegments);
                return null;
            });
        }
        return store;
    }

    /**
     * Removes the document's chunks of every other ingestion, while its lease is
     * held, unless {@code stillCurrent} says no.
     *
     * @return whether they were removed
     * @throws IllegalStateException
     *             when the store cannot delete by metadata (its cause says so)
     */
    private boolean removeOtherIngestions(String ragConfigId, RagConfiguration ragConfig, EmbeddingStore<TextSegment> store,
                                          Map<String, String> storeBinding, String kbId, String documentId, String ingestionId, LeaseHandle lease,
                                          BooleanSupplier stillCurrent) {
        // The grant first, then the lease right before the delete: a lease lost while
        // the lookup waited would otherwise let this delete match a successor's chunks
        // (its filter excludes only this ingestion's id).
        embeddingStoreFactory.requireGranted(ragConfig, storeBinding, KNOWLEDGE_BASE_INGESTION);
        // The caller's own check can read a database, so it comes before the lease
        // check, which stays immediately ahead of the delete.
        if (!stillCurrent.getAsBoolean()) {
            return false;
        }
        requireHeld(lease, documentId, "removing its previous chunks");
        try {
            VectorStoreUnreachableException.during(() -> {
                store.removeAll(documentChunks(kbId, documentId).and(metadataKey(METADATA_INGESTION_ID).isNotEqualTo(ingestionId)));
                return null;
            });
        } catch (UnsupportedOperationException | UnsupportedFeatureException e) {
            throw new IllegalStateException("The vector store of document index " + sanitize(ragConfigId)
                    + " cannot delete by metadata, so the document's previous chunks are still stored", e);
        }
        return true;
    }

    /**
     * Removes every chunk of one document from a document index: those tagged
     * {@link KnowledgeBaseStorage#docLibKbId} of the configuration with this
     * {@code documentId}, <b>whatever their {@code sourceKey}</b> — a filter built
     * from the document's current owner would miss chunks written before an owner
     * change. Never refused for eligibility: removing a user's chunks must always
     * be possible. Synchronous; takes the document's lock and cluster lease, as
     * {@link #ingestPrepared} does.
     *
     * @param ragConfigId
     *            the document index's RAG configuration id
     * @param ragConfig
     *            that configuration, which decides the store
     * @param documentId
     *            the root's storage reference
     * @return what was done
     * @throws IllegalArgumentException
     *             when the document id is missing
     * @throws RuntimeException
     *             when the store fails to delete; the caller should retry
     */
    public DeleteOutcome deleteByDocumentId(String ragConfigId, RagConfiguration ragConfig, String documentId) {
        requireDocumentId(documentId);
        String kbId = KnowledgeBaseStorage.docLibKbId(ragConfigId);
        try {
            return underDocumentLease(kbId, documentId, deleteLockTimeout, lease -> {
                try {
                    EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreate(ragConfigId, ragConfig, KNOWLEDGE_BASE_INGESTION);
                    if (lease != null && lease.isLost()) {
                        return DeleteOutcome.BUSY;
                    }
                    store.removeAll(documentChunks(kbId, documentId));
                    return DeleteOutcome.DELETED;
                } catch (UnsupportedOperationException | UnsupportedFeatureException e) {
                    LOGGER.warnf("Document index %s cannot delete by metadata, so a document's chunks were not deleted: %s", sanitize(ragConfigId),
                            e.getMessage());
                    return DeleteOutcome.UNSUPPORTED;
                }
            });
        } catch (LeaseUnavailableException e) {
            LOGGER.infof("Delete of a document from document index %s not run (%s)", sanitize(ragConfigId), e.reason());
            return DeleteOutcome.BUSY;
        }
    }

    /**
     * Prefix of a document chunk's {@code sourceKey}: {@code doclib|<ownerKey>}.
     */
    public static final String DOCLIB_SOURCE_KEY_PREFIX = "doclib|";

    /** One document's chunks in one document index. Built here only. */
    private static Filter documentChunks(String docLibKbId, String documentId) {
        return metadataKey(METADATA_KB_ID).isEqualTo(docLibKbId).and(metadataKey(IngestionPipeline.METADATA_DOCUMENT_ID).isEqualTo(documentId));
    }

    private static void requireDocumentId(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("A document id (the root's storage reference) is required");
        }
    }

    /**
     * A caveat on an ingestion that completed, or {@code null} when there is none —
     * currently only a replacement the vector store could not carry out. Also
     * {@code null} when the ingestion belongs to another knowledge base.
     *
     * @param ragConfigId
     *            the RAG configuration the ingestion was started for
     */
    public String getWarning(String ragConfigId, String ingestionId) {
        return ingestionState.get(warningKey(ragConfigId, ingestionId));
    }

    /**
     * Get the status of an ingestion operation.
     *
     * @param ragConfigId
     *            the RAG configuration the ingestion was started for; an ingestion
     *            of any other knowledge base is {@link #STATUS_UNKNOWN}
     * @param ingestionId
     *            the ingestion ID returned by {@link #ingest}
     * @return status string ("pending", "processing", "completed", "failed: ...",
     *         or {@link #STATUS_UNKNOWN} when no status is held for the id: never
     *         started, expired, or started for another knowledge base)
     */
    public String getStatus(String ragConfigId, String ingestionId) {
        String status = ingestionState.get(statusKey(ragConfigId, ingestionId));
        return status != null ? status : STATUS_UNKNOWN;
    }
}
