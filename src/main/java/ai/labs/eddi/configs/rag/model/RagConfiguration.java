/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * First-class versioned knowledge base configuration — analogous to
 * {@link ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration}.
 *
 * <p>
 * Defines HOW to embed and store documents, and default retrieval parameters.
 * Referenced in workflows and consumed by the LLM task at execution time.
 * </p>
 */
public class RagConfiguration {

    /** Display name for this knowledge base */
    private String name;

    // --- Embedding Model ---

    /**
     * Embedding model provider. Values:
     * <ul>
     * <li>{@code "openai"} — OpenAI (default). Params: {@code model},
     * {@code apiKey}</li>
     * <li>{@code "azure-openai"} — Azure OpenAI. Params: {@code endpoint},
     * {@code apiKey}, {@code deploymentName}</li>
     * <li>{@code "ollama"} — Ollama (local). Params: {@code model},
     * {@code baseUrl}</li>
     * <li>{@code "mistral"} — Mistral AI. Params: {@code model},
     * {@code apiKey}</li>
     * <li>{@code "bedrock"} — Amazon Bedrock Titan. Params: {@code model},
     * {@code region}</li>
     * <li>{@code "cohere"} — Cohere. Params: {@code model}, {@code apiKey}</li>
     * <li>{@code "gemini"} — Google Gemini. Params: {@code model}, {@code apiKey},
     * {@code taskType}</li>
     * <li>{@code "vertex"} — Google Vertex AI. Params: {@code project},
     * {@code location}, {@code model}</li>
     * </ul>
     */
    private String embeddingProvider = "openai";

    /**
     * Provider-specific parameters. Keys vary by provider:
     * <ul>
     * <li>OpenAI: {"model": "text-embedding-3-small", "apiKey":
     * "${vault:tenant/agent/openai-key}"}</li>
     * <li>Azure OpenAI: {"endpoint": "https://my.openai.azure.com/", "apiKey":
     * "${vault:...}", "deploymentName": "text-embedding-3-small"}</li>
     * <li>Ollama: {"model": "nomic-embed-text", "baseUrl":
     * "http://localhost:11434"}</li>
     * <li>Mistral: {"model": "mistral-embed", "apiKey": "${vault:...}"}</li>
     * <li>Bedrock: {"model": "amazon.titan-embed-text-v2:0", "region":
     * "us-east-1"}</li>
     * <li>Cohere: {"model": "embed-english-v3.0", "apiKey": "${vault:...}"}</li>
     * <li>Gemini: {"model": "gemini-embedding-2", "apiKey": "${vault:...}",
     * "taskType": "RETRIEVAL_DOCUMENT"}</li>
     * <li>Vertex: {"project": "my-project", "location": "us-central1", "model":
     * "text-embedding-005"}</li>
     * </ul>
     */
    private Map<String, String> embeddingParameters;

    // --- Vector Store ---

    /**
     * Vector store type. Values:
     * <ul>
     * <li>{@code "in-memory"} (default) — Ephemeral, for dev/test</li>
     * <li>{@code "pgvector"} — PostgreSQL + pgvector extension</li>
     * <li>{@code "mongodb-atlas"} — MongoDB Atlas Vector Search</li>
     * <li>{@code "elasticsearch"} — Elasticsearch vector search</li>
     * <li>{@code "qdrant"} — Qdrant vector database</li>
     * <li>{@code "chroma"} — ChromaDB vector database</li>
     * </ul>
     */
    private String storeType = "in-memory";

    /**
     * Store-specific connection parameters:
     * <ul>
     * <li>pgvector: {"host", "port", "database", "user", "password", "table",
     * "dimension"}</li>
     * <li>mongodb-atlas: {"connectionString", "databaseName", "collectionName",
     * "indexName"}</li>
     * <li>elasticsearch: {"serverUrl", "indexName", "apiKey", "userName",
     * "password"}</li>
     * <li>qdrant: {"host", "port", "collectionName", "apiKey", "useTls"}</li>
     * <li>chroma: {"baseUrl", "tenantName", "databaseName", "collectionName",
     * "apiVersion"}</li>
     * <li>in-memory: {} (no params needed)</li>
     * </ul>
     */
    private Map<String, String> storeParameters;

    /**
     * How the vector store is addressed — see {@link KnowledgeBaseStorage}.
     * <ul>
     * <li>{@code "id"} — by the RAG configuration's id: a dedicated default
     * location ({@code eddi_kbid_<id>}), every chunk tagged with the id and
     * retrieval filtered on it. Stamped on every knowledge base created, imported
     * or duplicated from 6.6 on.</li>
     * <li>{@code "name"} or absent — the 6.5.0 layout, addressed by the name. Kept
     * for knowledge bases that existed before the upgrade, so their stored vectors
     * stay reachable. Cannot be chosen for a new knowledge base, and a knowledge
     * base cannot be switched back to it.</li>
     * </ul>
     */
    private String storeNamespace;

    // --- Chunking (for ingestion) ---

    /** The only chunking strategy the ingestion pipeline implements. */
    public static final String DEFAULT_CHUNK_STRATEGY = "recursive";

    /**
     * Chunking strategies the ingestion pipeline actually implements. Anything else
     * is either normalized (see {@link #LEGACY_CHUNK_STRATEGIES}) or rejected by
     * {@link #validate()} instead of being silently downgraded to recursive
     * splitting (finding I3).
     */
    public static final Set<String> SUPPORTED_CHUNK_STRATEGIES = Set.of(DEFAULT_CHUNK_STRATEGY);

    /**
     * Strategies this class' javadoc used to advertise as valid. They never had a
     * reader — ingestion has always built a recursive splitter — so configurations
     * carrying them are rewritten to {@code "recursive"} on write instead of being
     * rejected. Rejecting them would make knowledge bases that were created against
     * the old documentation (and that work perfectly) impossible to update, import
     * or duplicate.
     */
    public static final Set<String> LEGACY_CHUNK_STRATEGIES = Set.of("paragraph", "sentence");

    /**
     * Chunking strategy for ingestion. Only {@code "recursive"} is implemented —
     * ingestion builds a {@code DocumentSplitters.recursive} splitter
     * unconditionally.
     * <p>
     * Finding I3: {@code "paragraph"} and {@code "sentence"} were documented and
     * accepted but had zero readers, so they silently produced recursive chunking.
     * They are now {@linkplain #normalizeLegacyChunkStrategy() normalized} to
     * {@code "recursive"} when a configuration is written, and any other
     * unimplemented value is rejected by {@link #validate()} at the create/update
     * boundary. Retrieval never fails on this field — it is an ingestion-time
     * setting and already-embedded documents stay queryable regardless.
     */
    private String chunkStrategy = DEFAULT_CHUNK_STRATEGY;

    static final int DEFAULT_CHUNK_SIZE = 512;
    static final int DEFAULT_CHUNK_OVERLAP = 64;

    /**
     * Largest chunk size accepted. Far beyond what an embedding model reads in one
     * input; it exists so that a chunk size and an overlap close to it cannot turn
     * one document into a near-copy of itself per few characters of new text.
     */
    public static final int MAX_CHUNK_SIZE = 32_768;

    /** Chunk size in characters (default: 512) */
    private Integer chunkSize = DEFAULT_CHUNK_SIZE;

    /**
     * Chunk overlap in characters (default: 64), at most half the chunk size. Every
     * chunk repeats this much of the one before it, so an overlap close to the
     * chunk size multiplies a document's stored text by chunk size over the
     * difference.
     */
    private Integer chunkOverlap = DEFAULT_CHUNK_OVERLAP;

    // --- Default Retrieval Parameters (overridable per LLM task) ---

    /** Default max results to return (top-K) */
    private Integer maxResults = 5;

    /** Default minimum similarity score (0.0–1.0) */
    private Double minScore = 0.6;

    /**
     * Describes every setting the engine cannot honour as written.
     * <p>
     * Read paths log this and carry on — a knowledge base whose documents are
     * already embedded stays fully retrievable no matter what {@code chunkStrategy}
     * says. {@link #validate()} turns the same finding into an exception, but only
     * at the create/update boundary.
     *
     * @return an actionable message, or {@code null} when the configuration is
     *         implementable as written
     */
    public String findUnsupportedSettings() {
        // Checked first: an unknown provider makes the knowledge base unusable, where
        // an unknown chunkStrategy only changes how new documents are split.
        if (embeddingProvider != null && !embeddingProvider.isBlank()
                && !SUPPORTED_EMBEDDING_PROVIDERS.contains(embeddingProvider.trim())) {
            return "Unsupported embeddingProvider '" + embeddingProvider + "' for knowledge base '" + name + "' (supported: "
                    + SUPPORTED_EMBEDDING_PROVIDERS.stream().sorted().toList() + ").";
        }
        if (chunkStrategy == null || chunkStrategy.isBlank()) {
            return null;
        }
        if (SUPPORTED_CHUNK_STRATEGIES.contains(chunkStrategy.trim().toLowerCase(Locale.ROOT))) {
            return null;
        }

        return "Unsupported chunkStrategy '" + chunkStrategy + "' for knowledge base '" + name
                + "'. Only recursive splitting is implemented (supported: " + SUPPORTED_CHUNK_STRATEGIES
                + "); documents are chunked recursively regardless.";
    }

    /**
     * The providers {@code EmbeddingModelFactory} can build — keep in step with its
     * {@code switch}. An unknown provider used to save fine and fail only at the
     * first ingestion, long after the author left.
     */
    public static final Set<String> SUPPORTED_EMBEDDING_PROVIDERS = Set.of("openai", "azure-openai", "ollama", "mistral", "bedrock",
            "cohere", "gemini", "vertex");

    /**
     * Rewrites a historically documented but never implemented
     * {@code chunkStrategy} to the behavior ingestion has always applied.
     *
     * @return a message describing what was rewritten, or {@code null} when nothing
     *         changed
     */
    public String normalizeLegacyChunkStrategy() {
        if (chunkStrategy == null || chunkStrategy.isBlank()) {
            return null;
        }
        if (!LEGACY_CHUNK_STRATEGIES.contains(chunkStrategy.trim().toLowerCase(Locale.ROOT))) {
            return null;
        }

        String legacyValue = chunkStrategy;
        chunkStrategy = DEFAULT_CHUNK_STRATEGY;
        return "chunkStrategy '" + legacyValue + "' is not implemented and has always produced recursive splitting"
                + " — stored as '" + DEFAULT_CHUNK_STRATEGY + "'.";
    }

    /**
     * Validate settings that the engine cannot honour as written. Called at the
     * create/update boundary so an unusable configuration can never be persisted;
     * read paths use {@link #findUnsupportedSettings()} and degrade gracefully
     * instead.
     *
     * @throws IllegalArgumentException
     *             with an actionable message when {@code chunkStrategy} names a
     *             strategy that is not implemented
     */
    public void validate() {
        validate(true);
    }

    /**
     * {@link #validate()} without the checks added for settings that could only
     * fail later — for a knowledge base that arrives in an archive, a sync or an
     * upgrade, which its owner cannot edit first. What those checks would refuse is
     * listed by {@link #findStrictProblems()}, for the caller to log.
     */
    public void validateLenient() {
        validate(false);
    }

    private void validate(boolean interactive) {
        String unsupported = findUnsupportedSettings();
        if (unsupported != null) {
            throw new IllegalArgumentException(unsupported);
        }
        if (storeNamespace != null && !KnowledgeBaseStorage.NAMESPACE_ID.equals(storeNamespace)
                && !KnowledgeBaseStorage.NAMESPACE_NAME.equals(storeNamespace)) {
            throw new IllegalArgumentException("Unsupported storeNamespace '" + storeNamespace + "' (supported: '"
                    + KnowledgeBaseStorage.NAMESPACE_ID + "', or '" + KnowledgeBaseStorage.NAMESPACE_NAME
                    + "' for a knowledge base created before 6.6)");
        }
        // A provider that cannot be pointed at the endpoint the operator configured
        // must not save: building it would send every document to the provider's
        // public default instead.
        String embeddingProblem = EmbeddingParameters.findProblem(embeddingProvider, embeddingParameters);
        if (embeddingProblem != null) {
            throw new IllegalArgumentException(embeddingProblem);
        }
        // The same rule for the vector store: a vault reference only in a parameter the
        // store takes as a credential. Lenient or not, like the embedding rule above:
        // it keeps a secret out of the store's own error.
        String misplacedStoreReference = StoreParameters.findMisplacedVaultReference(storeType, storeParameters);
        if (misplacedStoreReference != null) {
            throw new IllegalArgumentException(misplacedStoreReference);
        }
        if (interactive) {
            // What can only fail later — a store type nothing implements, a port that is
            // not
            // one, a vector size that is not a size, an endpoint that is not http(s) — is
            // refused here, where the author is looking. Writes only: a stored
            // configuration is never judged by this.
            String endpointProblem = StoreParameterChecks.findEndpointProblem(embeddingProvider, embeddingParameters);
            if (endpointProblem != null) {
                throw new IllegalArgumentException(endpointProblem);
            }
            String storeProblem = StoreParameterChecks.findProblem(storeType, storeParameters);
            if (storeProblem != null) {
                throw new IllegalArgumentException(storeProblem);
            }
            if (name != null && name.isBlank()) {
                throw new IllegalArgumentException("name must not be empty");
            }
            if (maxResults != null && maxResults < 1) {
                throw new IllegalArgumentException("maxResults must be at least 1, was " + maxResults);
            }
            if (minScore != null && (minScore.isNaN() || minScore < 0.0 || minScore > 1.0)) {
                throw new IllegalArgumentException("minScore must be between 0.0 and 1.0");
            }
        }
        if (chunkSize != null && (chunkSize < 1 || chunkSize > MAX_CHUNK_SIZE)) {
            throw new IllegalArgumentException("chunkSize must be between 1 and " + MAX_CHUNK_SIZE + ", was " + chunkSize);
        }
        if (chunkOverlap != null && (chunkOverlap < 0 || chunkOverlap > chunkSizeOrDefault() / 2)) {
            throw new IllegalArgumentException("chunkOverlap must be between 0 and half the chunk size ("
                    + chunkSizeOrDefault() / 2 + "), was " + chunkOverlap);
        }
        if (multimodal != null) {
            multimodal.validate(name, embeddingProvider, embeddingParameters);
        }
        if (sources != null) {
            Set<String> keys = new HashSet<>();
            for (IngestionSource source : sources) {
                if (source == null) {
                    // A JSON array may hold a literal null. Said here rather than as the
                    // NullPointerException the next line would throw.
                    throw new IllegalArgumentException("The sources list contains a null entry");
                }
                source.validate();
                // Here rather than in the source: it needs the knowledge base's multimodal
                // block, which a source cannot see.
                source.settings().mediaOrDefault().validate(source.getName(), source.typeOrDefault(), multimodal);
                // Ingestion state is keyed by this. Two sources sharing it would share
                // one document history, so each run would tombstone the other's pages.
                if (!keys.add(source.effectiveId())) {
                    throw new IllegalArgumentException("Two ingestion sources share the id or name '"
                            + source.effectiveId() + "' — each source needs its own");
                }
            }
        }
    }

    /**
     * What an interactive save refuses beyond {@link #validateLenient()}: settings
     * that could only fail later. Never throws.
     */
    public List<String> findStrictProblems() {
        List<String> problems = new ArrayList<>();
        addIfNotNull(problems, StoreParameterChecks.findEndpointProblem(embeddingProvider, embeddingParameters));
        addIfNotNull(problems, StoreParameterChecks.findProblem(storeType, storeParameters));
        if (name != null && name.isBlank()) {
            problems.add("name must not be empty");
        }
        if (maxResults != null && maxResults < 1) {
            problems.add("maxResults must be at least 1, was " + maxResults);
        }
        if (minScore != null && (minScore.isNaN() || minScore < 0.0 || minScore > 1.0)) {
            problems.add("minScore must be between 0.0 and 1.0");
        }
        return problems;
    }

    private static void addIfNotNull(List<String> problems, String problem) {
        if (problem != null) {
            problems.add(problem);
        }
    }

    /**
     * Brings retrieval settings written before they were checked into range: a
     * {@code minScore} outside 0-1 to the nearest bound, a {@code maxResults} below
     * one to the default. For an archive that cannot be edited first.
     *
     * @return whether either changed
     */
    public boolean clampRetrievalSettings() {
        boolean changed = false;
        if (minScore != null && (minScore.isNaN() || minScore < 0.0 || minScore > 1.0)) {
            minScore = minScore.isNaN() ? 0.6 : Math.max(0.0, Math.min(1.0, minScore));
            changed = true;
        }
        if (maxResults != null && maxResults < 1) {
            maxResults = 5;
            changed = true;
        }
        return changed;
    }

    // --- Media ---

    /**
     * How media is indexed — see {@link MultimodalSettings}. Absent means no media:
     * a source's {@code settings.media} is refused until this is enabled.
     */
    private MultimodalSettings multimodal;

    public MultimodalSettings getMultimodal() {
        return multimodal;
    }

    public void setMultimodal(MultimodalSettings multimodal) {
        this.multimodal = multimodal;
    }

    /** Whether media is indexed at all. */
    public boolean multimodalEnabled() {
        return multimodal != null && multimodal.isEnabled();
    }

    // --- Ingestion sources ---

    /**
     * Where this knowledge base's documents come from.
     *
     * <p>
     * Sources live on the knowledge base rather than as a resource of their own
     * because the vector store is keyed by the knowledge base. A standalone source
     * would have to name its target by string, which is how the draft this replaces
     * came to write crawled content into a table keyed on the <em>source's</em>
     * name while retrieval read one keyed on the knowledge base's — an ingestion
     * that reported success and a knowledge base that stayed empty.
     */
    private List<IngestionSource> sources = new ArrayList<>();

    // --- Document index ---

    /**
     * Whether this RAG configuration is a <em>document index</em>: the store of
     * users' and conversations' document chunks, never an agent's knowledge base.
     * {@code null} (the default, not serialized) means {@code false}. A flagged
     * configuration must be eligible
     * ({@code ai.labs.eddi.engine.documents.index.DocumentIndexEligibility}), may
     * not be a workflow's RAG step, and is skipped by retrieval; once set, it
     * cannot be switched off and its storage cannot be moved. See
     * {@code docs/rag.md}, "Document index".
     */
    private Boolean documentIndex;

    // --- Audience ---

    /**
     * Who may read this knowledge base: {@code "AGENT_USERS"} (absent means this),
     * every user of an agent that binds it, or {@code "OWNER"}, only the signed-in
     * person who created it. Fixed at creation. See {@link KnowledgeBaseAudience}.
     */
    private String audience;

    /**
     * The principal who created an {@code OWNER} knowledge base, and whose account
     * its personal sources read. Set by the server; a different value in a request
     * is refused.
     */
    private String owner;

    // --- Getters and Setters ---

    public String getAudience() {
        return audience;
    }

    public void setAudience(String audience) {
        this.audience = audience;
    }

    public String getOwner() {
        return owner;
    }

    public void setOwner(String owner) {
        this.owner = owner;
    }

    public Boolean getDocumentIndex() {
        return documentIndex;
    }

    public void setDocumentIndex(Boolean documentIndex) {
        this.documentIndex = documentIndex;
    }

    public List<IngestionSource> getSources() {
        return sources;
    }

    public void setSources(List<IngestionSource> sources) {
        this.sources = sources == null ? new ArrayList<>() : sources;
    }

    /**
     * The source addressed by this id, or null.
     *
     * <p>
     * Matches {@link IngestionSource#effectiveId()} — the id, or the name when
     * there is none — because that is what schedules, ingestion state and the REST
     * paths are keyed by. Matching on the id alone meant an id-less source (a ZIP
     * import goes straight to the store and never passes the REST layer that
     * assigns ids) could be scheduled and have its state recorded, yet never be
     * found again: every scheduled fire failed and every REST call answered 404.
     */
    public IngestionSource findSource(String sourceId) {
        if (sourceId == null || sources == null) {
            return null;
        }
        return sources.stream()
                .filter(source -> source != null && sourceId.equals(source.effectiveId()))
                .findFirst()
                .orElse(null);
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getEmbeddingProvider() {
        return embeddingProvider;
    }

    public void setEmbeddingProvider(String embeddingProvider) {
        this.embeddingProvider = embeddingProvider;
    }

    public Map<String, String> getEmbeddingParameters() {
        return embeddingParameters;
    }

    public void setEmbeddingParameters(Map<String, String> embeddingParameters) {
        this.embeddingParameters = embeddingParameters;
    }

    public String getStoreType() {
        return storeType;
    }

    public void setStoreType(String storeType) {
        this.storeType = storeType;
    }

    public Map<String, String> getStoreParameters() {
        return storeParameters;
    }

    public void setStoreParameters(Map<String, String> storeParameters) {
        this.storeParameters = storeParameters;
    }

    public String getStoreNamespace() {
        return storeNamespace;
    }

    public void setStoreNamespace(String storeNamespace) {
        this.storeNamespace = storeNamespace;
    }

    public String getChunkStrategy() {
        return chunkStrategy;
    }

    public void setChunkStrategy(String chunkStrategy) {
        this.chunkStrategy = chunkStrategy;
    }

    public Integer getChunkSize() {
        return chunkSize;
    }

    /**
     * The chunk size ingestion splits with: the default when unset, and within
     * {@code 1..}{@value #MAX_CHUNK_SIZE} for a configuration stored before
     * {@link #validate()} checked it.
     */
    public int chunkSizeOrDefault() {
        int size = chunkSize == null ? DEFAULT_CHUNK_SIZE : chunkSize;
        return Math.clamp(size, 1, MAX_CHUNK_SIZE);
    }

    /**
     * The overlap ingestion splits with: the default when unset, and never more
     * than half of {@link #chunkSizeOrDefault()}.
     */
    public int chunkOverlapOrDefault() {
        int overlap = chunkOverlap == null ? DEFAULT_CHUNK_OVERLAP : chunkOverlap;
        return Math.clamp(overlap, 0, chunkSizeOrDefault() / 2);
    }

    /**
     * Brings chunk settings written before {@link #validate()} bounded them into
     * range, as ingestion already reads them. For an archive being imported: its
     * owner cannot edit it first, and refusing it would make an export from an
     * earlier release impossible to import. An unset value stays unset.
     *
     * @return whether either setting changed
     */
    public boolean clampChunkSettings() {
        boolean changed = false;
        if (chunkSize != null && chunkSize != chunkSizeOrDefault()) {
            chunkSize = chunkSizeOrDefault();
            changed = true;
        }
        if (chunkOverlap != null && chunkOverlap != chunkOverlapOrDefault()) {
            chunkOverlap = chunkOverlapOrDefault();
            changed = true;
        }
        return changed;
    }

    public void setChunkSize(Integer chunkSize) {
        this.chunkSize = chunkSize;
    }

    public Integer getChunkOverlap() {
        return chunkOverlap;
    }

    public void setChunkOverlap(Integer chunkOverlap) {
        this.chunkOverlap = chunkOverlap;
    }

    public Integer getMaxResults() {
        return maxResults;
    }

    public void setMaxResults(Integer maxResults) {
        this.maxResults = maxResults;
    }

    public Double getMinScore() {
        return minScore;
    }

    public void setMinScore(Double minScore) {
        this.minScore = minScore;
    }
}
