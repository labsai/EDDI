/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.IngestionSourceRef;
import ai.labs.eddi.connections.PersonalSourceLookup.PersonalSource;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.integrations.microsoft.graph.GraphCall;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import ai.labs.eddi.integrations.microsoft.graph.GraphException;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.microsoft.Microsoft365FilesSourceConnector;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A source with {@code drive: "me"}, from the saved configuration to the stored
 * chunks.
 */
class PersonalOneDrivePipelineTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<GraphCall> calls = new ArrayList<>();
    private final RecordingEmbeddingStore vectors = new RecordingEmbeddingStore();
    private final AuditLedgerService ledger = mock(AuditLedgerService.class);
    private final RagConfiguration mine = PersonalKnowledgeBases.ownedBy("alice");
    private Microsoft365FilesSourceConnector connector;
    private IngestionPipeline pipeline;
    private String drive = "alice-drive";
    private GraphException refusal;
    private String unreadable;
    private final InMemoryIngestionStateStore stateStore = new InMemoryIngestionStateStore();
    private Runnable whileStoreIsAcquired;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() throws Exception {
        var stores = mock(EmbeddingStoreFactory.class);
        var models = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(stores.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(vectors);
        doAnswer(invocation -> {
            if (whileStoreIsAcquired != null) {
                whileStoreIsAcquired.run();
            }
            return null;
        }).when(stores).requireGranted(any(), any(), any());
        when(stores.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenAnswer(invocation -> {
            if (whileStoreIsAcquired != null) {
                whileStoreIsAcquired.run();
            }
            return vectors;
        });
        when(models.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> Response
                .from(Collections.nCopies(((List<TextSegment>) invocation.getArgument(0)).size(), Embedding.from(new float[]{0.1f}))));
        GraphClient graph = mock(GraphClient.class);
        when(graph.getJson(any(), anyString())).thenAnswer(invocation -> answer(invocation.getArgument(0), invocation.getArgument(1)));
        when(graph.downloadContent(any(), anyString(), anyLong())).thenAnswer(invocation -> {
            calls.add(invocation.getArgument(0));
            return "some text".getBytes(StandardCharsets.UTF_8);
        });
        var extractors = new DocumentExtractors(List.of(new PlainTextExtractor()));
        connector = new Microsoft365FilesSourceConnector(graph, extractors, JSON);
        pipeline = new IngestionPipeline(SourceConnectors.of(connector), new HtmlToMarkdownConverter(), stateStore,
                extractors, models, stores, new SimpleMeterRegistry());
        Instance<AuditLedgerService> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(ledger);
        when(ledger.isEnabled()).thenReturn(true);
        pipeline.personalSourceAudit = new PersonalSourceAudit(instance);
        mine.setChunkSize(400);
        mine.setChunkOverlap(0);
    }

    private JsonNode answer(GraphCall call, String path) throws Exception {
        calls.add(call);
        if (refusal != null) {
            throw refusal;
        }
        String at = path.replaceAll("\\?.*", "");
        if (unreadable != null && at.endsWith(unreadable)) {
            throw new GraphException(GraphException.Kind.SERVER, 500, null, null, "server error", null);
        }
        if (at.equals("/me/drive")) {
            return JSON.readTree("{\"id\":\"" + drive + "\"}");
        }
        if (at.endsWith("/root/delta")) {
            String file = ",\"size\":9,\"webUrl\":\"https://contoso-my.sharepoint.com/x\",\"parentReference\":{\"id\":\"R\"},\"file\":{\"hashes\":{\"quickXorHash\":\"h\"}}";
            return JSON.readTree("{\"value\":[{\"id\":\"R\",\"name\":\"root\",\"root\":{},\"folder\":{}},{\"id\":\"" + drive
                    + "-doc\",\"name\":\"notes.txt\"" + file + "},{\"id\":\"shared\",\"name\":\"bobs.txt\",\"remoteItem\":{}" + file
                    + "}],\"@odata.deltaLink\":\"https://graph.microsoft.com/v1.0/drives/" + drive + "/root/delta?token=1\"}");
        }
        if (at.endsWith("/children")) {
            return JSON.readTree("{\"value\":[{\"id\":\"" + drive + "-doc\",\"name\":\"notes.txt\",\"size\":9,\"webUrl\":\"https://contoso/x\","
                    + "\"file\":{\"hashes\":{\"quickXorHash\":\"h\"}}}]}");
        }
        return JSON.readTree("{\"id\":\"" + (at.endsWith("/root") ? "R" : drive) + "\"}");
    }

    private IngestionReport run(Mode mode) {
        return pipeline.run(KB, mine, mine.getSources().getFirst(), mode);
    }

    @Test
    @DisplayName("reads the owner's drive, every request as the saved source, and leaves other people's shared files out")
    void readsTheOwnersDrive() {
        IngestionReport report = run(Mode.INGEST);

        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), report.message());
        assertFalse(vectors.segmentsOf("alice-drive-doc").isEmpty());
        assertTrue(vectors.segmentsOf("shared").isEmpty(), "a shortcut to somebody else's file");
        assertTrue(calls.stream().allMatch(c -> new IngestionSourceRef(KB, PersonalKnowledgeBases.SOURCE_ID).equals(c.source())
                && !c.perUser() && c.principal() == null), calls.toString());
    }

    @Test
    @DisplayName("linking another account drops the first account's documents")
    void relinkingDropsTheOldAccount() {
        run(Mode.INGEST);
        drive = "work-drive";
        IngestionReport report = run(Mode.INGEST);

        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), report.message());
        assertFalse(vectors.segmentsOf("work-drive-doc").isEmpty());
        assertTrue(vectors.segmentsOf("alice-drive-doc").isEmpty());
    }

    @Test
    @DisplayName("the first account's documents go even when the second drive cannot be read")
    void relinkingRemovesFirst() {
        run(Mode.INGEST);
        drive = "work-drive";
        unreadable = "/root/delta";
        run(Mode.INGEST);
        assertTrue(vectors.segmentsOf("alice-drive-doc").isEmpty());

        // Back to the first account: read again in full, not from its old cursor.
        drive = "alice-drive";
        unreadable = null;
        run(Mode.INGEST);
        assertFalse(vectors.segmentsOf("alice-drive-doc").isEmpty());
    }

    @Test
    @DisplayName("also for a source with a folder scope, which keeps no cursor")
    void relinkingWithAFolderScope() {
        mine.getSources().getFirst().getMicrosoft365Files().setIncludeSubfolders(false);
        run(Mode.INGEST);
        assertFalse(vectors.segmentsOf("alice-drive-doc").isEmpty());
        drive = "work-drive";
        unreadable = "/children";
        run(Mode.INGEST);
        assertTrue(vectors.segmentsOf("alice-drive-doc").isEmpty());
    }

    @Test
    @DisplayName("a continuation run notices a new account before it drains anything")
    void continuationChecksTheAccountFirst() {
        run(Mode.INGEST);
        String sourceKey = IngestionPipeline.stateKey(KB, mine.getSources().getFirst());
        String runId = stateStore.startRun(sourceKey).orElseThrow();
        stateStore.enqueueWork(sourceKey, runId, new IngestionWorkQueue.WorkRequest("alice-drive-queued", "v", "{}"), Instant.now());
        stateStore.releaseClaims(sourceKey, runId);
        stateStore.finishRun(new IngestionRun(runId, sourceKey, IngestionRun.Status.COMPLETED,
                Instant.now(), Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null, 0, null, IngestionRun.Trigger.MANUAL, 0, null));
        drive = "work-drive";

        pipeline.run(KB, mine, mine.getSources().getFirst(), Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);

        assertTrue(vectors.segmentsOf("alice-drive-doc").isEmpty(), "nothing of the previous account stays answerable");
        assertEquals(0, stateStore.workCounts(sourceKey, Instant.now()).outstanding(), "and nothing of it is queued");
    }

    @Test
    @DisplayName("a continuation run whose account check fails drains nothing and keeps the queue")
    void failedAccountCheckDrainsNothing() {
        run(Mode.INGEST);
        String sourceKey = IngestionPipeline.stateKey(KB, mine.getSources().getFirst());
        String runId = stateStore.startRun(sourceKey).orElseThrow();
        stateStore.enqueueWork(sourceKey, runId, new IngestionWorkQueue.WorkRequest("queued", "v", "{}"), Instant.now());
        stateStore.releaseClaims(sourceKey, runId);
        stateStore.finishRun(new IngestionRun(runId, sourceKey, IngestionRun.Status.COMPLETED,
                Instant.now(), Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null, 0, null, IngestionRun.Trigger.MANUAL, 0, null));
        refusal = new GraphException(GraphException.Kind.FORBIDDEN, 403, "accessDenied", null, "denied", null);

        pipeline.run(KB, mine, mine.getSources().getFirst(), Mode.INGEST, null, IngestionRun.Trigger.CONTINUATION);

        assertEquals(1, stateStore.workCounts(sourceKey, Instant.now()).outstanding());
    }

    @Test
    @DisplayName("a run that lost the source while it acquired the store removes nothing")
    void takeoverDuringStoreAcquisition() {
        run(Mode.INGEST);
        String sourceKey = IngestionPipeline.stateKey(KB, mine.getSources().getFirst());
        drive = "work-drive";
        var takenOver = new AtomicBoolean();
        // Only while the account check asks for the store: earlier the run itself
        // would notice, and the test would prove nothing.
        whileStoreIsAcquired = () -> {
            if (StackWalker.getInstance().walk(frames -> frames.anyMatch(f -> f.getMethodName().equals("startOverForAnotherAccount")))) {
                takenOver.set(true);
                stateStore.purgeSource(sourceKey);
            }
        };

        run(Mode.INGEST);

        assertTrue(takenOver.get(), "the takeover happened while the store was being acquired");
        assertFalse(vectors.segmentsOf("alice-drive-doc").isEmpty());
    }

    @Test
    @DisplayName("linking another account withdraws what a closed run still held claimed for the old one")
    void relinkingWithdrawsHeldClaims() {
        run(Mode.INGEST);
        String sourceKey = IngestionPipeline.stateKey(KB, mine.getSources().getFirst());
        String runId = stateStore.startRun(sourceKey).orElseThrow();
        stateStore.enqueueWork(sourceKey, runId, new IngestionWorkQueue.WorkRequest("alice-drive-queued", "v", "{}"), Instant.now());
        stateStore.finishRun(new IngestionRun(runId, sourceKey, IngestionRun.Status.COMPLETED,
                Instant.now(), Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null, 0, null, IngestionRun.Trigger.MANUAL, 0, null));
        // Claimed by a run that is closed and released nothing, as a reaped one.
        assertEquals(1, stateStore.claimWork(sourceKey, runId, 10, Instant.now(), Instant.now().plusSeconds(1800)).size());
        drive = "work-drive";
        var queuedAtRemoval = new ArrayList<Long>();
        vectors.beforeRemoval = () -> queuedAtRemoval.add(stateStore.workCounts(sourceKey, Instant.now()).outstanding());

        IngestionReport report = run(Mode.INGEST);

        assertEquals(0L, queuedAtRemoval.getFirst(), "withdrawn before the new account reads anything");
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), report.message());
        assertEquals(0, report.documentsFailed(), report.message());
        assertEquals(0, stateStore.workCounts(sourceKey, Instant.now()).outstanding());
    }

    @Test
    @DisplayName("a takeover while the old account's chunks are removed still leaves no document called unchanged")
    void takeoverDuringRemoval() {
        run(Mode.INGEST);
        String sourceKey = IngestionPipeline.stateKey(KB, mine.getSources().getFirst());
        assertNotNull(stateStore.lookup(sourceKey, "alice-drive-doc").orElseThrow().contentHash());
        drive = "work-drive";
        vectors.beforeRemoval = () -> {
            vectors.beforeRemoval = null;
            String stale = stateStore.activeRun(sourceKey).orElseThrow().runId();
            stateStore.finishRun(new IngestionRun(stale, sourceKey, IngestionRun.Status.CANCELLED,
                    Instant.now(), Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null, 0, null, IngestionRun.Trigger.MANUAL, 0, null));
            stateStore.startRun(sourceKey).orElseThrow();
        };

        run(Mode.INGEST);

        assertTrue(stateStore.lookup(sourceKey, "alice-drive-doc").orElseThrow().contentHash() == null,
                "its chunks are gone, so the next run must embed it again");
    }

    @Test
    @DisplayName("a refusal names the delegated permission, not Sites.Selected")
    void refusalNamesTheDelegatedPermission() {
        refusal = new GraphException(GraphException.Kind.FORBIDDEN, 403, "accessDenied", null, "denied", null);
        IngestionReport report = run(Mode.INGEST);
        assertTrue(report.message().contains("Files.Read") && !report.message().contains("Sites.Selected"), report.message());
    }

    @Test
    @DisplayName("a run that names no saved source reads nothing")
    void needsTheSavedSource() {
        var context = new SourceContext(mine.getSources().getFirst(), "key", null, true);
        assertThrows(SourceException.class, () -> connector.listPartitions(context));
        assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("each run and each preview writes one audit entry under the owner")
    void audited() {
        run(Mode.INGEST);
        run(Mode.PREVIEW);
        ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger, times(2)).submit(entries.capture());
        assertEquals("alice", entries.getAllValues().getFirst().userId());
        assertEquals(PersonalKnowledgeBases.SOURCE_ID, entries.getAllValues().getFirst().input().get("sourceId"));
    }

    @Test
    @DisplayName("the lookup answers from the saved knowledge base, and for an owned personal source only")
    void lookup() throws Exception {
        IRagStore store = mock(IRagStore.class);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(7);
        when(store.getCurrentResourceId(KB)).thenReturn(current);
        when(store.read(KB, 7)).thenReturn(mine);
        var lookup = new StoredPersonalSources(store);
        var ref = new IngestionSourceRef(KB, PersonalKnowledgeBases.SOURCE_ID);

        assertEquals(new PersonalSource("alice", PersonalKnowledgeBases.CONNECTION), lookup.require(ref));
        assertThrows(ConnectionException.class, () -> lookup.require(new IngestionSourceRef(KB, "gone")));

        mine.setOwner(null);
        assertThrows(ConnectionException.class, () -> lookup.require(ref));
        mine.setOwner("alice");
        mine.setAudience(KnowledgeBaseAudience.AGENT_USERS);
        assertThrows(ConnectionException.class, () -> lookup.require(ref));
        mine.setAudience(KnowledgeBaseAudience.OWNER);
        mine.getSources().getFirst().getMicrosoft365Files().setDrive(null);
        assertThrows(ConnectionException.class, () -> lookup.require(ref));
        when(store.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        assertNotNull(assertThrows(ConnectionException.class, () -> lookup.require(ref)).getMessage());
    }
}
