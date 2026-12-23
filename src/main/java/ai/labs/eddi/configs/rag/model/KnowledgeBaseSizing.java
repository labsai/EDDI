/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Whether a knowledge base's vector store can hold what its sources may ingest:
 * refused, not warned about, for a large source.
 *
 * <p>
 * A source that may bring in more than {@value #LARGE_SOURCE_DOCUMENTS}
 * documents per run — a crawl's {@code maxPages}, a Drive source's
 * {@code maxFiles} — is <em>large</em>. For a large source, three
 * configurations are refused, when the knowledge base is saved or imported and
 * again when a run starts:
 * <ul>
 * <li>the {@code in-memory} store, which holds every vector on the heap and
 * loses them all on a restart;</li>
 * <li>a pgvector table of more than {@value #PGVECTOR_MAX_HNSW_DIMENSIONS}
 * dimensions with its HNSW index on (the default): pgvector cannot build that
 * index, and every query scans the whole table;</li>
 * <li>an embedding model whose output size differs from the pgvector table's
 * {@code dimension} — every write would fail. A Gemini model on pgvector with
 * neither set is exactly that: 3,072 against 1,536.</li>
 * </ul>
 * Only sizes that are known are judged: an explicit {@code dimensions} or
 * {@code outputDimensionality}, the Gemini factory default, an explicit
 * pgvector {@code dimension} or its default. A size written as a template
 * ({@code ${vars...}}) is not guessed at. A small source keeps today's
 * behaviour: an unindexed table works, it is only slow, and a warning says so
 * when the store is built.
 *
 * <p>
 * The constants here are the ones the store and model factories build with.
 */
public final class KnowledgeBaseSizing {

    /** Above this many documents per run, a source is large. */
    public static final int LARGE_SOURCE_DOCUMENTS = 20_000;

    /**
     * pgvector builds no HNSW index over a {@code vector} column wider than this.
     */
    public static final int PGVECTOR_MAX_HNSW_DIMENSIONS = 2000;

    /** The pgvector {@code dimension} when {@code storeParameters} set none. */
    public static final int PGVECTOR_DEFAULT_DIMENSION = 1536;

    /** Gemini's {@code outputDimensionality} when the parameters set none. */
    public static final int GEMINI_DEFAULT_OUTPUT_DIMENSIONALITY = 3072;

    static final String STORE_IN_MEMORY = "in-memory";
    static final String STORE_PGVECTOR = "pgvector";

    private KnowledgeBaseSizing() {
    }

    /**
     * Why {@code knowledgeBase}'s store cannot take what its sources may ingest, or
     * null when it can: one large source, or sources that together may ingest more
     * than {@value #LARGE_SOURCE_DOCUMENTS} documents per run.
     */
    public static String findProblem(RagConfiguration knowledgeBase) {
        if (knowledgeBase == null || knowledgeBase.getSources() == null) {
            return null;
        }
        long total = 0;
        for (IngestionSource source : knowledgeBase.getSources()) {
            String problem = findProblem(knowledgeBase, source);
            if (problem != null) {
                return problem;
            }
            if (source != null) {
                total += documentsPerRun(source).orElse(0);
            }
        }
        if (total > LARGE_SOURCE_DOCUMENTS) {
            return storeProblem(knowledgeBase, "The ingestion sources of knowledge base '" + knowledgeBase.getName()
                    + "' may together ingest up to " + total + " documents per run (more than " + LARGE_SOURCE_DOCUMENTS
                    + ")", "lower their limits to " + LARGE_SOURCE_DOCUMENTS + " in total");
        }
        return null;
    }

    /** Why {@code knowledgeBase}'s store cannot take {@code source}, or null. */
    public static String findProblem(RagConfiguration knowledgeBase, IngestionSource source) {
        if (knowledgeBase == null || source == null) {
            return null;
        }
        OptionalInt cap = documentsPerRun(source);
        if (cap.isEmpty() || cap.getAsInt() <= LARGE_SOURCE_DOCUMENTS) {
            return null;
        }
        return storeProblem(knowledgeBase, "Ingestion source '" + source.getName() + "' may ingest up to "
                + cap.getAsInt() + " documents per run (more than " + LARGE_SOURCE_DOCUMENTS + ")",
                "lower the source's limit to " + LARGE_SOURCE_DOCUMENTS);
    }

    /**
     * Why {@code knowledgeBase}'s store cannot take the {@code documents} its
     * sources already hold — a backfill under way, or a corpus a change feed has
     * grown past any one run's limit — or null. What a run checks at its start.
     */
    public static String findProblemAtSize(RagConfiguration knowledgeBase, long documents) {
        if (knowledgeBase == null || documents <= LARGE_SOURCE_DOCUMENTS) {
            return null;
        }
        return storeProblem(knowledgeBase, "Knowledge base '" + knowledgeBase.getName() + "' holds or has queued "
                + "more than " + LARGE_SOURCE_DOCUMENTS + " documents", "move it to a store that can hold them");
    }

    private static String storeProblem(RagConfiguration knowledgeBase, String what, String smaller) {
        String storeType = storeType(knowledgeBase);
        if (STORE_IN_MEMORY.equals(storeType)) {
            return what + ", which the in-memory vector store cannot hold: it keeps every vector on the heap and "
                    + "loses them all on a restart. Use pgvector, mongodb-atlas, elasticsearch, qdrant or chroma, or "
                    + smaller;
        }
        if (!STORE_PGVECTOR.equals(storeType)) {
            return null;
        }
        Map<String, String> store = knowledgeBase.getStoreParameters() == null
                ? Map.of()
                : knowledgeBase.getStoreParameters();
        OptionalInt tableDimension = literalInt(store.get("dimension"), PGVECTOR_DEFAULT_DIMENSION);
        if (tableDimension.isPresent() && tableDimension.getAsInt() > PGVECTOR_MAX_HNSW_DIMENSIONS && hnsw(store)) {
            return what + ", and its pgvector table has " + tableDimension.getAsInt() + " dimensions: pgvector "
                    + "cannot index more than " + PGVECTOR_MAX_HNSW_DIMENSIONS + ", so every query would scan the whole "
                    + "table. Set storeParameters.dimension, and the embedding model's output size "
                    + "(dimensions, or outputDimensionality for Gemini), to " + PGVECTOR_MAX_HNSW_DIMENSIONS
                    + " or less — 1536 or 768 — before the first run";
        }
        OptionalInt modelDimension = modelDimensions(knowledgeBase);
        if (tableDimension.isPresent() && modelDimension.isPresent()
                && tableDimension.getAsInt() != modelDimension.getAsInt()) {
            return what + ", and its embedding model makes vectors of " + modelDimension.getAsInt()
                    + " dimensions while the pgvector table holds " + tableDimension.getAsInt()
                    + ": every write would fail. Set storeParameters.dimension and the model's output size "
                    + "(dimensions, or outputDimensionality for Gemini) to the same value — 1536 or 768 — before "
                    + "the first run";
        }
        return null;
    }

    /**
     * How many documents a run of {@code source} may bring in, as configured; empty
     * for a source with no such limit.
     */
    static OptionalInt documentsPerRun(IngestionSource source) {
        String type = source.getType();
        if (IngestionSource.TYPE_GOOGLE_DRIVE.equals(type)) {
            return source.getGoogleDrive() == null
                    ? OptionalInt.empty()
                    : OptionalInt.of(source.getGoogleDrive().maxFilesOrDefault());
        }
        if (IngestionSource.TYPE_UPLOAD.equals(type)) {
            // No block means the default limit, not no limit.
            var upload = source.getUpload() == null ? new IngestionSource.UploadSource() : source.getUpload();
            return OptionalInt.of(upload.maxFilesOrDefault());
        }
        if (IngestionSource.TYPE_MICROSOFT_365_FILES.equals(type)) {
            return source.getMicrosoft365Files() == null
                    ? OptionalInt.empty()
                    : OptionalInt.of(source.getMicrosoft365Files().maxFilesOrDefault());
        }
        if (IngestionSource.TYPE_SITEMAP.equals(type)) {
            return source.getSitemap() == null
                    ? OptionalInt.empty()
                    : OptionalInt.of(source.getSitemap().maxUrlsOrDefault());
        }
        if (source.getWeb() != null) {
            Integer maxPages = source.getWeb().getMaxPages();
            return OptionalInt.of(maxPages == null ? IngestionSource.WebSource.DEFAULT_MAX_PAGES : maxPages);
        }
        return OptionalInt.empty();
    }

    /**
     * The providers whose model builder applies {@code dimensions} — see
     * {@code EmbeddingModelFactory}.
     */
    private static final Set<String> PROVIDERS_HONORING_DIMENSIONS = Set.of("openai", "azure-openai", "bedrock");

    /**
     * The output size of known embedding models when no {@code dimensions} is set,
     * as each provider documents it. A model not listed is not judged.
     */
    static final Map<String, Integer> NATIVE_DIMENSIONS = Map.of(
            "text-embedding-3-small", 1536,
            "text-embedding-3-large", 3072,
            "text-embedding-ada-002", 1536,
            "gemini-embedding-2", GEMINI_DEFAULT_OUTPUT_DIMENSIONALITY,
            "nomic-embed-text", 768,
            "mistral-embed", 1024,
            "embed-english-v3.0", 1024,
            "text-embedding-005", 768,
            "amazon.titan-embed-text-v2:0", 1024);

    /**
     * The output size of the knowledge base's embedding model, when it is known: an
     * explicit {@code dimensions} or {@code outputDimensionality}, Gemini's
     * default, or the documented native size of the model
     * ({@link #NATIVE_DIMENSIONS}) — {@code text-embedding-3-large} without
     * {@code dimensions} is 3,072.
     */
    static OptionalInt modelDimensions(RagConfiguration knowledgeBase) {
        Map<String, String> params = knowledgeBase.getEmbeddingParameters() == null
                ? Map.of()
                : knowledgeBase.getEmbeddingParameters();
        String provider = knowledgeBase.getEmbeddingProvider() == null
                ? "openai"
                : knowledgeBase.getEmbeddingProvider().trim();
        if ("gemini".equals(provider)) {
            return literalInt(params.get("outputDimensionality"), GEMINI_DEFAULT_OUTPUT_DIMENSIONALITY);
        }
        String explicit = params.get("dimensions");
        // A provider that ignores the parameter makes its model's native size.
        if (explicit != null && !explicit.isBlank() && PROVIDERS_HONORING_DIMENSIONS.contains(provider)) {
            return literalInt(explicit, -1);
        }
        // Azure builds from its deployment name, which says nothing about the model
        // behind it: only an explicit size is known.
        if ("azure-openai".equals(provider)) {
            return OptionalInt.empty();
        }
        String model = EmbeddingParameters.modelName(params, EmbeddingParameters.defaultModel(provider));
        Integer nativeSize = model == null ? null : NATIVE_DIMENSIONS.get(model.trim());
        return nativeSize == null ? OptionalInt.empty() : OptionalInt.of(nativeSize);
    }

    private static String storeType(RagConfiguration knowledgeBase) {
        String type = knowledgeBase.getStoreType();
        return type == null || type.isBlank() ? STORE_IN_MEMORY : type.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean hnsw(Map<String, String> store) {
        // The v1 layout has no index at all, whatever vectorIndex says.
        String layout = store.get("layout");
        if (layout != null && "v1".equalsIgnoreCase(layout.trim())) {
            return false;
        }
        String index = store.get("vectorIndex");
        return index == null || index.isBlank() || !"none".equalsIgnoreCase(index.trim());
    }

    /**
     * {@code raw} as a number, {@code fallback} when it is absent, and empty when
     * it is a template or not a number — not judged.
     */
    private static OptionalInt literalInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback > 0 ? OptionalInt.of(fallback) : OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }
}
