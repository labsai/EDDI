/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A large source refuses a store that cannot hold or index it — at save time,
 * through {@link KnowledgeBaseSizing#findProblem}, which the REST save and a
 * run start apply.
 */
class KnowledgeBaseSizingTest {

    private static IngestionSource drive(int maxFiles) {
        var drive = new GoogleDriveSource();
        drive.setConnection("google-drive-sa");
        drive.setSharedDriveId("0AdriveAAA");
        drive.setMaxFiles(maxFiles);
        var source = new IngestionSource();
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        return source;
    }

    private static IngestionSource crawl(int maxPages) {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://docs.example.com/");
        web.setMaxPages(maxPages);
        var source = new IngestionSource();
        source.setName("docs");
        source.setWeb(web);
        return source;
    }

    private static RagConfiguration kb(String storeType, Map<String, String> store, String provider,
                                       Map<String, String> embedding, IngestionSource source) {
        RagConfiguration kb = new RagConfiguration();
        kb.setName("kb");
        kb.setStoreType(storeType);
        kb.setStoreParameters(store == null ? null : new HashMap<>(store));
        kb.setEmbeddingProvider(provider);
        kb.setEmbeddingParameters(embedding == null ? null : new HashMap<>(embedding));
        kb.setSources(new ArrayList<>(List.of(source)));
        return kb;
    }

    private static String refusal(RagConfiguration kb) {
        String problem = KnowledgeBaseSizing.findProblem(kb);
        assertNotNull(problem, "expected the store to be refused");
        return problem;
    }

    @Test
    @DisplayName("every source type counts its effective limit, block or no block")
    void everyTypeCounts() {
        var library = new IngestionSource.Microsoft365FilesSource();
        library.setMaxFiles(100_000);
        var sharePoint = new IngestionSource();
        sharePoint.setName("library");
        sharePoint.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
        sharePoint.setMicrosoft365Files(library);
        assertTrue(refusal(kb("in-memory", null, "openai", null, sharePoint)).contains("100000"));

        var uploads = new ArrayList<IngestionSource>();
        for (int i = 0; i < 41; i++) {
            var upload = new IngestionSource();
            upload.setName("upload-" + i);
            upload.setType(IngestionSource.TYPE_UPLOAD);
            uploads.add(upload);
        }
        RagConfiguration many = kb("in-memory", null, "openai", null, uploads.get(0));
        many.setSources(uploads);
        assertTrue(refusal(many).contains("together"));
    }

    @Test
    @DisplayName("dimensions a provider ignores do not count, and a v1 table has no index to outgrow")
    void onlyWhatTheStoreAndModelDoCounts() {
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of("dimension", "1024"), "mistral",
                Map.of("model", "mistral-embed", "dimensions", "1536"), drive(30_000))));
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of("dimension", "3072", "layout", "v1"),
                "openai", Map.of("model", "text-embedding-3-large"), drive(30_000))));
    }

    @Test
    @DisplayName("a large source on the in-memory store is refused, and the message says what to do")
    void largeSourceOnInMemoryIsRefused() {
        String message = refusal(kb("in-memory", null, "openai", null, drive(20_001)));
        assertTrue(message.contains("in-memory vector store cannot hold"), message);
        assertTrue(message.contains("pgvector"), message);

        RagConfiguration unset = kb(null, null, "openai", null, crawl(30_000));
        assertTrue(refusal(unset).contains("in-memory"), "no store type means in-memory, the default");
    }

    @Test
    @DisplayName("a source at the threshold or below keeps the in-memory store")
    void smallSourceKeepsInMemory() {
        assertNull(KnowledgeBaseSizing.findProblem(kb("in-memory", null, "openai", null, drive(20_000))));
        assertNull(KnowledgeBaseSizing.findProblem(kb("in-memory", null, "openai", null, crawl(200))));
    }

    @Test
    @DisplayName("pgvector wider than HNSW can index is refused for a large source, unless the index is off")
    void unindexableDimensionsAreRefused() {
        String message = refusal(kb("pgvector", Map.of("dimension", "3072"), "openai",
                Map.of("dimensions", "3072"), drive(50_000)));
        assertTrue(message.contains("cannot index more than 2000"), message);

        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of("dimension", "3072", "vectorIndex", "none"), "openai",
                Map.of("dimensions", "3072"), drive(50_000))),
                "an operator who turned the index off has chosen the scan");
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of("dimension", "3072"), "openai", Map.of("dimensions", "3072"),
                drive(1_000))), "a small source keeps today's behaviour: slow, not refused");
    }

    @Test
    @DisplayName("a Gemini model on default pgvector — 3072 against 1536 — is refused for a large source")
    void geminiDefaultsMismatch() {
        String message = refusal(kb("pgvector", Map.of(), "gemini", Map.of(), drive(50_000)));
        assertTrue(message.contains("3072") && message.contains("1536"), message);

        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of("dimension", "1536"), "gemini",
                Map.of("outputDimensionality", "1536"), drive(50_000))));
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of(), "gemini", Map.of("outputDimensionality", "1536"),
                drive(50_000))), "pgvector's default is 1536");
    }

    @Test
    @DisplayName("sources that are each small but large together are judged as the knowledge base they fill")
    void totalsAcrossSourcesCount() {
        RagConfiguration kb = kb("in-memory", null, "openai", null, crawl(15_000));
        kb.getSources().add(drive(15_000));
        assertTrue(refusal(kb).contains("may together ingest up to 30000"), refusal(kb));
    }

    @Test
    @DisplayName("text-embedding-3-large without dimensions is 3,072 wide: refused on default pgvector")
    void nativeModelSizesAreJudged() {
        String message = refusal(kb("pgvector", Map.of(), "openai", Map.of("model", "text-embedding-3-large"),
                drive(50_000)));
        assertTrue(message.contains("3072") && message.contains("1536"), message);
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of(), "openai",
                Map.of("model", "text-embedding-3-large", "dimensions", "1536"), drive(50_000))));
        assertTrue(refusal(kb("pgvector", Map.of(), "ollama", Map.of(), drive(50_000))).contains("768"),
                "nomic-embed-text, Ollama's default, is 768 wide");
    }

    @Test
    @DisplayName("what a knowledge base already holds counts at run start, however small each run's limit")
    void storedSizeIsJudged() {
        RagConfiguration kb = kb("in-memory", null, "openai", null, crawl(200));
        assertNull(KnowledgeBaseSizing.findProblemAtSize(kb, 20_000));
        assertTrue(KnowledgeBaseSizing.findProblemAtSize(kb, 20_001).contains("holds or has queued"));
        assertNull(KnowledgeBaseSizing.findProblemAtSize(kb("qdrant", null, "openai", null, crawl(200)), 1_000_000));
    }

    @Test
    @DisplayName("a size written as a template, or one the model does not state, is not guessed at")
    void unknownSizesAreNotJudged() {
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of("dimension", "${vars.dim}"), "gemini", Map.of(),
                drive(50_000))));
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of(), "openai", Map.of(), drive(50_000))),
                "OpenAI's default model, text-embedding-3-small, is 1536 wide like the table");
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", Map.of(), "openai", Map.of("model", "my-finetune"),
                drive(50_000))), "a model whose size is not documented is not guessed at");
        assertNull(KnowledgeBaseSizing.findProblem(kb("qdrant", Map.of(), "gemini", Map.of(), drive(50_000))));
    }

    @Test
    @DisplayName("a crawl with no page limit set counts the crawler's default")
    void anUnsetPageLimitCounts() {
        IngestionSource unset = crawl(1);
        unset.getWeb().setMaxPages(null);
        var config = kb("in-memory", null, "openai", null, drive(19_900));
        config.setSources(List.of(drive(19_900), unset));

        assertTrue(refusal(config).contains("20100"));
    }

    @Test
    @DisplayName("Azure builds from its deployment name: a model name says nothing about the output size")
    void azureIsJudgedByExplicitDimensionsOnly() {
        assertNull(KnowledgeBaseSizing.findProblem(kb("pgvector", null, "azure-openai",
                Map.of("modelName", "text-embedding-3-large", "deploymentName", "small"), drive(50_000))));
        assertNotNull(KnowledgeBaseSizing.findProblem(kb("pgvector", null, "azure-openai",
                Map.of("dimensions", "768"), drive(50_000))));
    }
}
