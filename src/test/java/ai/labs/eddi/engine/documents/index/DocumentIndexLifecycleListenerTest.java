/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory.Index;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.gdpr.LibraryDocumentsGdprParticipant;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.PreparedSegment;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DeleteOutcome;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Document index chunks follow their root: delete, owner change, erasure")
class DocumentIndexLifecycleListenerTest {

    private static final String ROOT = "65a1b2c3d4e5f60718293a4b";
    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String INDEX_A = "65f0aa11bb22cc33dd44ee77";
    private static final String INDEX_B = "65f0aa11bb22cc33dd44ee88";
    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    private static RagConfiguration config() {
        var config = new RagConfiguration();
        config.setName("documents");
        config.setStoreType("in-memory");
        config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        config.setDocumentIndex(true);
        return config;
    }

    private static DocumentJob indexJob(String index, String ownerKey) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, ownerKey, ROOT, DocumentIndexJobs.STAGES,
                DocumentIndexJobs.configHash("s", new Reference(index, null), ownerKey), DocumentJob.State.READY,
                new ActingAs("user-1", List.of(), null), "user-1", null, null, 0, 0, Progress.NONE, null, NOW, NOW);
    }

    @Nested
    @DisplayName("with collaborators mocked")
    class Mocked {

        private final DocumentIndexDirectory directory = mock(DocumentIndexDirectory.class);
        private final RagIngestionService ingestion = mock(RagIngestionService.class);
        private final IDocumentJobStore jobs = mock(IDocumentJobStore.class);
        private final DocumentIndexing indexing = mock(DocumentIndexing.class);
        private final DocumentIndexLifecycleListener listener = new DocumentIndexLifecycleListener(directory, ingestion, jobs, indexing,
                Runnable::run, Duration.ZERO);

        @Test
        @DisplayName("a deleted root's chunks are deleted by documentId in every listed index and every index its jobs name")
        void rootDeletedEverywhere() {
            RagConfiguration a = config();
            RagConfiguration b = config();
            when(directory.cached()).thenReturn(List.of(new Index(INDEX_A, a)));
            when(directory.read(INDEX_B)).thenReturn(new Index(INDEX_B, b));
            when(jobs.findByRootWithout(eq(ROOT), eq(Set.of(DocumentJob.Stage.SUMMARY)), anyInt())).thenReturn(List.of(indexJob(INDEX_B, CONV)));
            when(ingestion.deleteByDocumentId(anyString(), any(), anyString())).thenReturn(DeleteOutcome.DELETED);

            listener.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.CONVERSATION, CONV, "user-1"));

            verify(ingestion).deleteByDocumentId(INDEX_A, a, ROOT);
            verify(ingestion).deleteByDocumentId(INDEX_B, b, ROOT);
            verify(ingestion, never()).deleteByOwner(anyString(), any(), anyString());
        }

        @Test
        @DisplayName("a busy delete is tried again")
        void busyIsRetried() {
            RagConfiguration a = config();
            when(directory.cached()).thenReturn(List.of(new Index(INDEX_A, a)));
            when(jobs.findByRootWithout(eq(ROOT), eq(Set.of(DocumentJob.Stage.SUMMARY)), anyInt())).thenReturn(List.of());
            when(ingestion.deleteByDocumentId(INDEX_A, a, ROOT)).thenReturn(DeleteOutcome.BUSY, DeleteOutcome.DELETED);

            listener.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.CONVERSATION, CONV, "user-1"));

            verify(ingestion, times(2)).deleteByDocumentId(INDEX_A, a, ROOT);
        }

        @Test
        @DisplayName("an owner change deletes the root's chunks and asks for an index for the new owner, as the job acted")
        void ownerChangedReindexes() {
            RagConfiguration a = config();
            when(directory.cached()).thenReturn(List.of(new Index(INDEX_A, a)));
            when(jobs.findByRootWithout(eq(ROOT), eq(Set.of(DocumentJob.Stage.SUMMARY)), anyInt())).thenReturn(List.of(indexJob(INDEX_A, CONV)));
            when(ingestion.deleteByDocumentId(anyString(), any(), anyString())).thenReturn(DeleteOutcome.DELETED);

            listener.onOwnerChanged(new AttachmentOwnerChanged(ROOT, CONV, "conv-2", OwnerScope.CONVERSATION));

            verify(ingestion).deleteByDocumentId(INDEX_A, a, ROOT);
            verify(indexing).requestFor(eq(OwnerScope.CONVERSATION), eq("conv-2"), eq(ROOT), eq(new Reference(INDEX_A, null)), any(),
                    eq("user-1"));
        }

        @Test
        @DisplayName("an index that cannot be read does not keep the chunks in another, and is tried again")
        void unreadableIndexDoesNotStopTheOthers() {
            RagConfiguration a = config();
            RagConfiguration b = config();
            when(directory.cached()).thenReturn(List.of(new Index(INDEX_A, a)));
            when(directory.read(INDEX_B)).thenThrow(new IllegalStateException("store down")).thenReturn(new Index(INDEX_B, b));
            when(jobs.findByRootWithout(eq(ROOT), eq(Set.of(DocumentJob.Stage.SUMMARY)), anyInt())).thenReturn(List.of(indexJob(INDEX_B, CONV)));
            when(ingestion.deleteByDocumentId(anyString(), any(), anyString())).thenReturn(DeleteOutcome.DELETED);

            listener.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.TEAM, "t.engineering", "user-1"));

            verify(ingestion, times(1)).deleteByDocumentId(INDEX_A, a, ROOT);
            verify(ingestion, times(1)).deleteByDocumentId(INDEX_B, b, ROOT);
        }

        @Test
        @DisplayName("a listing that fails is tried again: the chunks go once the indexes can be listed")
        void failedListingIsRetried() {
            RagConfiguration a = config();
            when(directory.cached()).thenThrow(new IllegalStateException("store down")).thenReturn(List.of(new Index(INDEX_A, a)));
            when(jobs.findByRootWithout(eq(ROOT), eq(Set.of(DocumentJob.Stage.SUMMARY)), anyInt())).thenReturn(List.of());
            when(ingestion.deleteByDocumentId(INDEX_A, a, ROOT)).thenReturn(DeleteOutcome.DELETED);

            listener.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.USER, "tenant-x", "user-1"));

            verify(ingestion).deleteByDocumentId(INDEX_A, a, ROOT);
        }

        @Test
        @DisplayName("a deleted root's job records go only once every index confirmed the delete")
        void recordsGoLast() {
            RagConfiguration a = config();
            when(directory.cached()).thenReturn(List.of(new Index(INDEX_A, a)));
            when(ingestion.deleteByDocumentId(INDEX_A, a, ROOT)).thenReturn(DeleteOutcome.BUSY, DeleteOutcome.DELETED);
            List<Runnable> waiting = new ArrayList<>();
            var stoppable = new DocumentIndexLifecycleListener(directory, ingestion, jobs, indexing, waiting::add, Duration.ZERO);

            stoppable.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.CONVERSATION, CONV, "user-1"));
            verify(jobs, never()).deleteByRoot(any());
            assertEquals(1, waiting.size(), "the retry a stopping node loses");

            waiting.getFirst().run();
            verify(jobs).deleteByRoot(ROOT);
        }

        @Test
        @DisplayName("the sweep's cleanup keeps the job records while an index is busy or unreachable, or the jobs cannot be read")
        void sweepKeepsTheRecords() {
            RagConfiguration a = config();
            when(directory.cached()).thenReturn(List.of(new Index(INDEX_A, a)));
            when(ingestion.deleteByDocumentId(INDEX_A, a, ROOT)).thenReturn(DeleteOutcome.BUSY).thenThrow(new IllegalStateException("down"))
                    .thenReturn(DeleteOutcome.DELETED);

            assertFalse(listener.removeDeletedRoot(ROOT));
            assertFalse(listener.removeDeletedRoot(ROOT));
            when(jobs.findByRootWithout(eq(ROOT), any(), anyInt())).thenThrow(new IllegalStateException("store down")).thenReturn(List.of());
            assertFalse(listener.removeDeletedRoot(ROOT), "an index only its jobs name would be missed");
            verify(jobs, never()).deleteReadableByRoot(any());

            assertTrue(listener.removeDeletedRoot(ROOT));
            verify(jobs).deleteReadableByRoot(ROOT);
            verify(jobs, never()).deleteByRoot(any());
        }

        @Test
        @DisplayName("a retry still cleans the index a job named after the job's record was erased with its user")
        void namedIndexSurvivesAnErasure() {
            RagConfiguration b = config();
            when(directory.read(INDEX_B)).thenReturn(new Index(INDEX_B, b));
            when(jobs.findByRootWithout(eq(ROOT), any(), anyInt())).thenReturn(List.of(indexJob(INDEX_B, CONV))).thenReturn(List.of());
            when(ingestion.deleteByDocumentId(INDEX_B, b, ROOT)).thenReturn(DeleteOutcome.BUSY, DeleteOutcome.DELETED);

            listener.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.CONVERSATION, CONV, "user-1"));

            verify(ingestion, times(2)).deleteByDocumentId(INDEX_B, b, ROOT);
        }

        @Test
        @DisplayName("an observer never throws, even when the index listing fails")
        void neverThrows() {
            when(directory.cached()).thenThrow(new IllegalStateException("store down"));
            when(jobs.findByRootWithout(eq(ROOT), eq(Set.of(DocumentJob.Stage.SUMMARY)), anyInt())).thenReturn(List.of());

            listener.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.CONVERSATION, CONV, "user-1"));
            listener.onOwnerChanged(new AttachmentOwnerChanged(ROOT, CONV, "tenant-x", OwnerScope.USER));
        }
    }

    @Nested
    @DisplayName("on a real in-memory index")
    class EndToEnd {

        private final InMemoryEmbeddingStore<TextSegment> vectors = new InMemoryEmbeddingStore<>();
        private final RagConfiguration index = config();

        private RagIngestionService ingestion() {
            var models = mock(EmbeddingModelFactory.class);
            var stores = mock(EmbeddingStoreFactory.class);
            EmbeddingModel model = new EmbeddingModel() {
                @Override
                public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                    return Response.from(segments.stream().map(s -> Embedding.from(new float[]{1f, 0f})).toList());
                }
            };
            when(models.getOrCreate(any(), any(), any())).thenReturn(model);
            when(stores.getOrCreateKeepingDocuments(anyString(), any(), any())).thenReturn(vectors);
            when(stores.getOrCreate(anyString(), any(), any())).thenReturn(vectors);
            return new RagIngestionService(models, stores, new CacheFactory());
        }

        private List<TextSegment> chunks() {
            return vectors.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1f, 0f})).maxResults(100)
                    .minScore(0.0).build()).matches().stream().map(EmbeddingMatch::embedded).toList();
        }

        @Test
        @DisplayName("promote after indexing: no chunk remains under the old sourceKey, and erasing the user afterwards leaves zero chunks")
        void promoteThenErase() throws Exception {
            RagIngestionService ingestion = ingestion();
            var directory = mock(DocumentIndexDirectory.class);
            when(directory.cached()).thenReturn(List.of(new Index(INDEX_A, index)));
            when(directory.all()).thenReturn(List.of(new Index(INDEX_A, index)));
            var jobs = mock(IDocumentJobStore.class);
            when(jobs.findByRootWithout(eq(ROOT), eq(Set.of(DocumentJob.Stage.SUMMARY)), anyInt())).thenReturn(List.of(indexJob(INDEX_A, CONV)));
            var listener = new DocumentIndexLifecycleListener(directory, ingestion, jobs, mock(DocumentIndexing.class), Runnable::run,
                    Duration.ZERO);
            var participant = new DocumentIndexGdprParticipant(directory, ingestion);
            String personal = LibraryIdentity.ownerKeyOf("user-1");

            ingestion.ingestPrepared(INDEX_A, index, List.of(new PreparedSegment("page one", Map.of("page", 1)),
                    new PreparedSegment("page two", Map.of("page", 2))), "doclib|" + CONV, ROOT);
            assertEquals(2, chunks().size());

            listener.onOwnerChanged(new AttachmentOwnerChanged(ROOT, CONV, personal, OwnerScope.USER));
            assertTrue(chunks().stream().noneMatch(c -> ("doclib|" + CONV).equals(c.metadata().getString(IngestionPipeline.METADATA_SOURCE_KEY))),
                    "no chunk under the old sourceKey");
            assertTrue(chunks().isEmpty());

            // a chunk written under the personal key (a library index, a missed event)
            ingestion.ingestPrepared(INDEX_A, index, List.of(new PreparedSegment("library text", null)), "doclib|" + personal, ROOT);
            participant.erase("user-1");
            assertEquals(0, chunks().size());
        }

        @Test
        @DisplayName("the erasure sweep fails the step when an index cannot be swept")
        void erasureFailsLoudly() {
            var directory = mock(DocumentIndexDirectory.class);
            when(directory.all()).thenReturn(List.of(new Index(INDEX_A, index)));
            var ingestion = mock(RagIngestionService.class);
            when(ingestion.deleteByOwner(anyString(), any(), anyString())).thenReturn(DeleteOutcome.UNSUPPORTED);

            assertThrows(IllegalStateException.class, () -> new DocumentIndexGdprParticipant(directory, ingestion).erase("user-1"));
        }

        @Test
        @DisplayName("the erasure sweep deletes by the user's personal owner key only")
        void erasureUsesThePersonalKey() {
            var directory = mock(DocumentIndexDirectory.class);
            when(directory.all()).thenReturn(List.of(new Index(INDEX_A, index)));
            var ingestion = mock(RagIngestionService.class);
            when(ingestion.deleteByOwner(anyString(), any(), anyString())).thenReturn(DeleteOutcome.DELETED);

            var participant = new DocumentIndexGdprParticipant(directory, ingestion);
            assertTrue(participant.order() > new LibraryDocumentsGdprParticipant((IAttachmentStore) null).order(),
                    "after the library was deleted, so the sweep catches what that left");
            assertEquals(1L, participant.erase("user-1"));
            verify(ingestion).deleteByOwner(INDEX_A, index, LibraryIdentity.ownerKeyOf("user-1"));
        }
    }
}
