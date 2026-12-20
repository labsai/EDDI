/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory.Index;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.PreparedSegment;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DocumentScope;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The document index on a real pgvector server: chunks are written with the
 * server's tags, a search returns one owner's chunks of one document only, an
 * agent's ordinary retrieval filter never matches a document chunk, and after a
 * promotion and an erasure nothing of the document remains.
 */
@Testcontainers
@DisplayName("Document index on pgvector (Testcontainers)")
class DocumentIndexPgVectorIT {

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("eddi_vectors")
            .withUsername("test")
            .withPassword("test");

    private static final String ROOT = "65a1b2c3d4e5f60718293a4b";
    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final SecretAccess ACCESS = RagIngestionService.KNOWLEDGE_BASE_INGESTION;

    private static EmbeddingStoreFactory stores;
    private static RagIngestionService ingestion;

    @BeforeAll
    static void setUp() {
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        SecretResolver secrets = mock(SecretResolver.class);
        when(variables.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(secrets.resolveSecrets(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        stores = new EmbeddingStoreFactory(variables, secrets, 10_000);
        var models = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                return Response.from(segments.stream().map(s -> vector(s.text())).toList());
            }
        };
        when(models.getOrCreate(any(), any(), any())).thenReturn(model);
        ingestion = new RagIngestionService(models, stores, new CacheFactory());
    }

    @AfterAll
    static void tearDown() {
        if (stores != null) {
            stores.clearCache();
        }
    }

    /** Valve texts point one way, everything else another. */
    private static Embedding vector(String text) {
        return text.toLowerCase().contains("valve") ? Embedding.from(new float[]{1f, 0f, 0f}) : Embedding.from(new float[]{0f, 1f, 0f});
    }

    private static RagConfiguration index(String name) {
        var config = new RagConfiguration();
        config.setName(name);
        config.setStoreType("pgvector");
        config.setStoreNamespace("id");
        config.setDocumentIndex(true);
        config.setStoreParameters(new HashMap<>(Map.of("host", PG.getHost(), "port", String.valueOf(PG.getMappedPort(5432)), "database",
                "eddi_vectors", "user", "test", "password", "test", "dimension", "3")));
        return config;
    }

    /** Every row of the index's table, unfiltered. */
    private static List<TextSegment> rows(String id, RagConfiguration config) {
        EmbeddingStore<TextSegment> store = stores.getOrCreate(id, config, ACCESS);
        return store.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 1f, 0f})).maxResults(1000)
                .minScore(0.0).build()).matches().stream().map(EmbeddingMatch::embedded).toList();
    }

    private static Set<String> texts(List<TextSegment> segments) {
        return segments.stream().map(TextSegment::text).collect(Collectors.toSet());
    }

    private static DocumentJob indexJob(String id, String ownerKey) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, ownerKey, ROOT, DocumentIndexJobs.STAGES,
                DocumentIndexJobs.configHash("s", new Reference(id, null), ownerKey), DocumentJob.State.READY,
                new ActingAs("user-1", List.of(), null), "user-1", null, null, 0, 0, Progress.NONE, null, Instant.now(), Instant.now());
    }

    @Test
    @DisplayName("windows appended under one ingestion all remain; finalising replaces the previous index")
    void windowsAndReplacement() {
        String id = "65f0aa11bb22cc33dd44ef11";
        RagConfiguration config = index("windows");
        ingestion.ingestPrepared(id, config, List.of(new PreparedSegment("previous index", Map.of("page", 1))), "doclib|" + CONV, ROOT);

        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("window one", Map.of("page", 1))), "doclib|" + CONV, ROOT, "run-1");
        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("window two", Map.of("page", 51))), "doclib|" + CONV, ROOT, "run-1");
        assertEquals(Set.of("previous index", "window one", "window two"), texts(rows(id, config)));

        ingestion.finalizePrepared(id, config, ROOT, "run-1");
        assertEquals(Set.of("window one", "window two"), texts(rows(id, config)));
        assertEquals(51, rows(id, config).stream().filter(s -> "window two".equals(s.text())).findFirst().orElseThrow().metadata()
                .getInteger("page"));
    }

    @Test
    @DisplayName("owner A's search never returns owner B's chunk of the same PDF, nor another document's")
    void ownerAndDocumentFilter() {
        String id = "65f0aa11bb22cc33dd44ef12";
        RagConfiguration config = index("owners");
        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("valve text of owner A", Map.of("page", 1))), "doclib|tenant-a", ROOT,
                "a");
        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("valve text of owner B", Map.of("page", 1))), "doclib|tenant-b", ROOT,
                "b");
        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("valve text elsewhere", Map.of("page", 1))), "doclib|tenant-a",
                "65a1b2c3d4e5f60718293a4c", "c");

        List<EmbeddingMatch<TextSegment>> found = ingestion.searchPrepared(id, config, List.of(new DocumentScope(ROOT, "tenant-a")),
                "valve", 10, 0.0, null, null, ACCESS);

        assertEquals(List.of("valve text of owner A"), found.stream().map(m -> m.embedded().text()).toList());
    }

    @Test
    @DisplayName("the asked pages bound the query on pgvector")
    void pageRange() {
        String id = "65f0aa11bb22cc33dd44ef16";
        RagConfiguration config = index("pages");
        for (int page = 1; page <= 12; page++) {
            ingestion.appendPrepared(id, config, List.of(new PreparedSegment("valve page " + page, Map.of("page", page))), "doclib|" + CONV,
                    ROOT, "run");
        }
        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("valve page 700", Map.of("page", 700))), "doclib|" + CONV, ROOT,
                "run");

        List<EmbeddingMatch<TextSegment>> found = ingestion.searchPrepared(id, config, List.of(new DocumentScope(ROOT, CONV)), "valve", 3,
                0.0, 641, 1200, ACCESS);

        assertEquals(List.of("valve page 700"), found.stream().map(m -> m.embedded().text()).toList());
    }

    @Test
    @DisplayName("an agent's ordinary retrieval filter never matches a document chunk")
    void ordinaryRetrievalSeesNoDocumentChunk() {
        String id = "65f0aa11bb22cc33dd44ef13";
        RagConfiguration config = index("isolation");
        ingestion.ingestPrepared(id, config, List.of(new PreparedSegment("valve text", Map.of("page", 1))), "doclib|" + CONV, ROOT);

        Filter ordinary = EmbeddingStoreFactory.retrievalFilter(id, config);
        EmbeddingStore<TextSegment> store = stores.getOrCreate(id, config, ACCESS);
        List<EmbeddingMatch<TextSegment>> retrieved = store.search(EmbeddingSearchRequest.builder()
                .queryEmbedding(Embedding.from(new float[]{1f, 0f, 0f})).maxResults(10).minScore(0.0).filter(ordinary).build()).matches();

        assertEquals(1, rows(id, config).size(), "the chunk is stored");
        assertTrue(retrieved.isEmpty(), "an ordinary knowledge-base filter returns no document chunk");
    }

    @Test
    @DisplayName("promote after indexing: no chunk remains under the old sourceKey, and erasing the user afterwards leaves zero chunks")
    void promoteThenErase() {
        String id = "65f0aa11bb22cc33dd44ef14";
        RagConfiguration config = index("promote");
        var directory = mock(DocumentIndexDirectory.class);
        when(directory.cached()).thenReturn(List.of(new Index(id, config)));
        when(directory.all()).thenReturn(List.of(new Index(id, config)));
        var jobs = mock(IDocumentJobStore.class);
        when(jobs.findByRoot(eq(ROOT), anyInt())).thenReturn(List.of(indexJob(id, CONV)));
        var listener = new DocumentIndexLifecycleListener(directory, ingestion, jobs, mock(DocumentIndexing.class), Runnable::run,
                Duration.ZERO);
        var participant = new DocumentIndexGdprParticipant(directory, ingestion);
        String personal = LibraryIdentity.ownerKeyOf("user-1");

        ingestion.ingestPrepared(id, config, List.of(new PreparedSegment("page one", Map.of("page", 1)),
                new PreparedSegment("page two", Map.of("page", 2))), "doclib|" + CONV, ROOT);
        assertEquals(2, rows(id, config).size());

        listener.onOwnerChanged(new AttachmentOwnerChanged(ROOT, CONV, personal, OwnerScope.USER));
        assertTrue(rows(id, config).stream()
                .noneMatch(s -> ("doclib|" + CONV).equals(s.metadata().getString(IngestionPipeline.METADATA_SOURCE_KEY))));

        // a chunk under the personal key, as a library index would write it
        ingestion.ingestPrepared(id, config, List.of(new PreparedSegment("library text", null)), "doclib|" + personal, ROOT);
        participant.erase("user-1");
        assertEquals(0, rows(id, config).size());
    }

    @Test
    @DisplayName("a deleted root's chunks are deleted, whoever owned them")
    void rootDeleted() {
        String id = "65f0aa11bb22cc33dd44ef15";
        RagConfiguration config = index("deleted");
        var directory = mock(DocumentIndexDirectory.class);
        when(directory.cached()).thenReturn(List.of(new Index(id, config)));
        var listener = new DocumentIndexLifecycleListener(directory, ingestion, mock(IDocumentJobStore.class), mock(DocumentIndexing.class),
                Runnable::run, Duration.ZERO);
        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("old owner", null)), "doclib|old", ROOT, "a");
        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("new owner", null)), "doclib|new", ROOT, "b");
        ingestion.appendPrepared(id, config, List.of(new PreparedSegment("kept", null)), "doclib|new", "65a1b2c3d4e5f60718293a4c", "c");

        listener.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.CONVERSATION, CONV, "user-1"));

        assertEquals(Set.of("kept"), texts(rows(id, config)));
    }
}
