/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseSizing;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.DriveFolder;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import ai.labs.eddi.integrations.microsoft.graph.GraphException;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.microsoft.Microsoft365FilesSourceConnector;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A SharePoint source with a folder scope, through the real pipeline and state
 * store, against a small in-memory library. The deletion grace is left at its
 * default, so what a changed scope removes at once is really the scope's doing.
 */
class Microsoft365FolderScopePipelineTest {

    private static final String KB = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String DRIVE = "b!lib";
    private static final String BASE = "/drives/" + DRIVE;
    private static final String GRAPH = "https://graph.microsoft.com/v1.0";
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Entry(String id, String parent, String name, boolean folder, String hash) {
    }

    /** id to entry; the root is {@code ROOT}. */
    private final Map<String, Entry> library = new LinkedHashMap<>();
    private final Set<String> unlistable = new HashSet<>();
    private final Set<String> shortcuts = new HashSet<>();
    private final List<String> downloads = new ArrayList<>();
    private final List<String> requests = new ArrayList<>();
    private int pageSize = 100;

    private InMemoryIngestionStateStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private IngestionPipeline pipeline;
    private IngestionSource source;

    @BeforeEach
    void setUp() throws Exception {
        folder("ROOT", null, "root");
        folder("POL", "ROOT", "Policies");
        folder("HR", "POL", "HR");
        folder("SEC", "HR", "Secret");
        folder("FIN", "ROOT", "Finance");
        file("top", "ROOT", "top.txt");
        file("pol", "POL", "policy.txt");
        file("leave", "HR", "leave.txt");
        file("salary", "SEC", "salary.txt");
        file("budget", "FIN", "budget.txt");

        stateStore = new InMemoryIngestionStateStore();
        embeddingStore = new RecordingEmbeddingStore();
        var storeFactory = mock(EmbeddingStoreFactory.class);
        var modelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(Collections.nCopies(segments.size(), Embedding.from(new float[]{0.1f})));
        });
        GraphClient graph = mock(GraphClient.class);
        when(graph.getJson(any(), anyString())).thenAnswer(invocation -> answer(invocation.getArgument(1)));
        when(graph.downloadContent(any(), anyString(), anyLong())).thenAnswer(invocation -> {
            String path = invocation.getArgument(1);
            downloads.add(path.replaceAll(".*/items/([^/]+)/content", "$1"));
            return ("Text of " + path).getBytes(StandardCharsets.UTF_8);
        });
        var extractors = new DocumentExtractors(List.of(new PlainTextExtractor()));
        pipeline = new IngestionPipeline(SourceConnectors.of(new Microsoft365FilesSourceConnector(graph, extractors, JSON)),
                new HtmlToMarkdownConverter(), stateStore, extractors, modelFactory, storeFactory, new SimpleMeterRegistry());

        var block = new IngestionSource.Microsoft365FilesSource();
        block.setConnection("graph-app");
        block.setDriveId(DRIVE);
        source = new IngestionSource();
        source.setId("sp");
        source.setName("policies");
        source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
        source.setMicrosoft365Files(block);
    }

    private void folder(String id, String parent, String name) {
        library.put(id, new Entry(id, parent, name, true, null));
    }

    private void file(String id, String parent, String name) {
        library.put(id, new Entry(id, parent, name, false, "h-" + id));
    }

    private void move(String id, String parent) {
        Entry old = library.get(id);
        library.put(id, new Entry(id, parent, old.name(), old.folder(), old.hash()));
    }

    private void rename(String id, String name) {
        Entry old = library.get(id);
        library.put(id, new Entry(id, old.parent(), name, old.folder(), old.hash()));
    }

    private JsonNode answer(String path) throws GraphException {
        requests.add(path);
        String local = path.startsWith(GRAPH) ? path.substring(GRAPH.length()) : path;
        String address = local.replaceAll("\\?.*", "");
        if (address.equals(BASE)) {
            return JSON.createObjectNode().put("id", DRIVE);
        }
        if (address.equals(BASE + "/root")) {
            return json(library.get("ROOT"));
        }
        if (address.equals(BASE + "/root/delta")) {
            ObjectNode page = JSON.createObjectNode();
            var value = page.putArray("value");
            if (!local.contains("token=")) {
                library.values().forEach(entry -> value.add(json(entry)));
            }
            page.put("@odata.deltaLink", GRAPH + BASE + "/root/delta?token=one");
            return page;
        }
        if (address.startsWith(BASE + "/root:/")) {
            Entry at = library.get("ROOT");
            for (String segment : address.substring((BASE + "/root:/").length()).split("/")) {
                String name = URLDecoder.decode(segment, StandardCharsets.UTF_8);
                String parent = at.id();
                at = library.values().stream().filter(e -> parent.equals(e.parent()) && e.name().equalsIgnoreCase(name)).findFirst()
                        .orElseThrow(Microsoft365FolderScopePipelineTest::notFound);
            }
            return json(at);
        }
        String item = address.substring((BASE + "/items/").length());
        if (!item.endsWith("/children")) {
            Entry entry = library.get(item);
            if (entry == null) {
                throw notFound();
            }
            return json(entry);
        }
        String parent = item.substring(0, item.indexOf('/'));
        if (unlistable.contains(parent)) {
            throw new GraphException(GraphException.Kind.SERVER, 500, null, null, "server error", null);
        }
        List<Entry> children = library.values().stream().filter(e -> parent.equals(e.parent())).toList();
        int from = local.contains("skip=") ? Integer.parseInt(local.replaceAll(".*skip=(\\d+).*", "$1")) : 0;
        int to = Math.min(children.size(), from + pageSize);
        ObjectNode page = JSON.createObjectNode();
        var value = page.putArray("value");
        children.subList(from, to).forEach(entry -> value.add(json(entry)));
        if (to < children.size()) {
            page.put("@odata.nextLink", GRAPH + BASE + "/items/" + parent + "/children?skip=" + to);
        }
        return page;
    }

    private static GraphException notFound() {
        return new GraphException(GraphException.Kind.NOT_FOUND, 404, "itemNotFound", null, "not found", null);
    }

    private ObjectNode json(Entry entry) {
        ObjectNode node = JSON.createObjectNode().put("id", entry.id()).put("name", entry.name());
        if (entry.parent() == null) {
            node.putObject("root");
        } else {
            node.putObject("parentReference").put("id", entry.parent());
        }
        if (shortcuts.contains(entry.id())) {
            node.putObject("remoteItem");
        }
        if (entry.folder()) {
            node.putObject("folder");
        } else {
            node.put("size", 20).put("webUrl", "https://contoso.sharepoint.com/" + entry.id());
            node.putObject("file").putObject("hashes").put("quickXorHash", entry.hash());
        }
        return node;
    }

    private static List<DriveFolder> paths(String... paths) {
        return Stream.of(paths).map(DriveFolder::ofPath).toList();
    }

    private IngestionSource.Microsoft365FilesSource files() {
        return source.getMicrosoft365Files();
    }

    private IngestionReport run() {
        var config = new RagConfiguration();
        config.setName("kb");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        downloads.clear();
        requests.clear();
        return pipeline.run(KB, config, source, Mode.INGEST);
    }

    private IngestionReport completed() {
        IngestionReport report = run();
        assertEquals(IngestionReport.Outcome.COMPLETED, report.outcome(), report.message());
        return report;
    }

    /** The documents whose chunks the store holds. */
    private Set<String> held() {
        Set<String> held = new HashSet<>();
        for (Entry entry : library.values()) {
            if (!embeddingStore.segmentsOf(entry.id()).isEmpty()) {
                held.add(entry.id());
            }
        }
        return held;
    }

    private String chain(String id) {
        return embeddingStore.segmentsOf(id).getFirst().metadata().getString(SourceMetadataKeys.FOLDER_IDS);
    }

    private boolean retrievable(String id) {
        var knowledgeBase = new RagConfiguration();
        knowledgeBase.setSources(List.of(source));
        var scopes = new FolderScopeRetrievalFilter(stateStore).forKnowledgeBase(KB, knowledgeBase);
        return scopes.admits(embeddingStore.segmentsOf(id).getFirst().metadata());
    }

    @Test
    @DisplayName("only the named folder and its subfolders are read, minus the excluded one, each chunk with its folder chain")
    void readsTheFoldersInScope() {
        files().setFolders(paths("Policies"));
        files().setExcludeFolders(paths("policies/hr/SECRET"));

        completed();

        assertEquals(Set.of("pol", "leave"), held());
        assertEquals("/POL/", chain("pol"));
        assertEquals("/POL/HR/", chain("leave"));
    }

    @Test
    @DisplayName("without subfolders only the named folder's own files are read; with no folder named, the library's top level")
    void withoutSubfolders() {
        files().setIncludeSubfolders(false);
        completed();
        assertEquals(Set.of("top"), held());
        assertEquals("/", chain("top"));
        assertTrue(retrievable("top"));

        files().setFolders(paths("Policies/HR"));
        completed();
        assertEquals(Set.of("leave"), held());
    }

    @Test
    @DisplayName("narrowing a library read whole forgets its delta cursor and removes what left the scope in the same run")
    void narrowingAWholeLibrary() {
        completed();
        assertEquals(Set.of("top", "pol", "leave", "salary", "budget"), held());
        assertNull(chain("leave"), "delta does not report folders");

        files().setFolders(paths("Policies"));
        IngestionReport narrowed = completed();

        assertEquals(Set.of("pol", "leave", "salary"), held());
        assertEquals(2, narrowed.documentsTombstoned());
        assertTrue(downloads.isEmpty(), "unchanged files are not downloaded again");
        assertEquals("/POL/HR/", chain("leave"), "chunks written before get their chain in place");
        assertTrue(stateStore.cursors(IngestionPipeline.stateKey(KB, source)).isEmpty());
    }

    @Test
    @DisplayName("a library ingested before scopes were recorded is narrowed at once too, not after the deletion grace")
    void narrowingALibraryWithoutARecordedScope() {
        completed();
        stateStore.recordScopeSignature(IngestionPipeline.stateKey(KB, source), null);

        files().setFolders(paths("Policies"));
        completed();

        assertEquals(Set.of("pol", "leave", "salary"), held());
    }

    @Test
    @DisplayName("widening back to the whole library lists it in full and follows its delta again")
    void wideningBack() {
        files().setFolders(paths("Finance"));
        completed();
        files().setFolders(List.of());
        completed();

        assertEquals(Set.of("top", "pol", "leave", "salary", "budget"), held());
        assertNull(chain("budget"), "a chain no listing keeps up to date must not stay");
        assertEquals(1, stateStore.cursors(IngestionPipeline.stateKey(KB, source)).size());
    }

    @Test
    @DisplayName("an excluded folder stops answering at once, before any run")
    void exclusionAppliesToRetrievalAtOnce() {
        files().setFolders(List.of(DriveFolder.ofId("POL")));
        completed();
        assertTrue(retrievable("salary"));

        files().setExcludeFolders(List.of(DriveFolder.ofId("SEC")));

        assertFalse(retrievable("salary"));
        assertTrue(retrievable("leave"));
    }

    @Test
    @DisplayName("a file moved between folders in scope gets its new chain without a download; one moved out is removed after the grace")
    void movedFiles() {
        files().setFolders(paths("Policies"));
        completed();
        move("leave", "SEC");
        move("pol", "FIN");

        completed();
        assertEquals("/POL/HR/SEC/", chain("leave"));
        assertTrue(downloads.isEmpty());
        assertTrue(held().contains("pol"), "missed once");

        completed();
        assertEquals(Set.of("leave", "salary"), held());
    }

    @Test
    @DisplayName("moving a folder out of the scope takes everything below it along; Graph's delta would not have reported those files")
    void movedFolder() {
        files().setFolders(paths("Policies"));
        completed();
        move("HR", "FIN");
        completed();
        completed();

        assertEquals(Set.of("pol"), held());
    }

    @Test
    @DisplayName("a renamed folder stays in scope and stays excluded, by its recorded id")
    void renamedFolders() {
        files().setFolders(paths("Policies"));
        files().setExcludeFolders(paths("Policies/HR"));
        completed();
        rename("POL", "Rules");
        rename("HR", "People");

        completed();
        completed();

        assertEquals(Set.of("pol"), held());
    }

    @Test
    @DisplayName("a named folder that is gone fails the run and removes nothing")
    void missingFolderFailsTheRun() {
        files().setFolders(paths("Policies"));
        completed();
        Set<String> before = held();
        library.remove("POL");

        for (int i = 0; i < 3; i++) {
            assertEquals(IngestionReport.Outcome.FAILED, run().outcome());
        }
        assertEquals(before, held());
    }

    @Test
    @DisplayName("an exclusion never found fails the run; one found before and deleted since stays excluded")
    void missingExclusion() {
        files().setExcludeFolders(paths("Policies/Typo"));
        IngestionReport typo = run();
        assertEquals(IngestionReport.Outcome.FAILED, typo.outcome());
        assertTrue(held().isEmpty());

        files().setExcludeFolders(paths("Policies/HR"));
        completed();
        library.remove("HR");
        completed();
    }

    @Test
    @DisplayName("a named folder inside an excluded one is not read, and a source left with nothing to read is refused")
    void exclusionWins() {
        files().setExcludeFolders(paths("Policies"));
        files().setFolders(paths("Policies/HR", "Finance"));
        completed();
        assertEquals(Set.of("budget"), held());

        files().setFolders(paths("Policies/HR"));
        assertEquals(IngestionReport.Outcome.FAILED, run().outcome());
        assertEquals(Set.of("budget"), held());
    }

    @Test
    @DisplayName("a folder that cannot be listed makes the run partial, so nothing in it is taken for deleted")
    void unlistableFolderIsNotEmpty() {
        files().setFolders(paths("Policies"));
        completed();
        unlistable.add("HR");

        run();
        run();
        run();

        assertEquals(Set.of("pol", "leave", "salary"), held());
    }

    @Test
    @DisplayName("maxFiles counts downloads, so a scope larger than one run completes over several, then removes what is gone")
    void largerThanOneRun() {
        pageSize = 1;
        files().setFolders(paths("Policies"));
        files().setMaxFiles(1);

        assertEquals(WebCrawler.StopReason.PAGE_LIMIT, run().stopReason());
        assertEquals(1, held().size());
        run();
        run();
        assertEquals(Set.of("pol", "leave", "salary"), held());

        library.remove("leave");
        completed();
        completed();
        assertEquals(Set.of("pol", "salary"), Set.copyOf(held()));
        assertTrue(embeddingStore.segmentsOf("leave").isEmpty());
    }

    @Test
    @DisplayName("a source refused for its size lists its folders past maxFiles, and removes what is gone")
    void aRefusedSizeListsFoldersPastMaxFiles() {
        pageSize = 1;
        files().setFolders(paths("Policies"));
        completed();
        assertEquals(Set.of("pol", "leave", "salary"), held());

        library.remove("leave");
        // A changed file on the first page, which the refused run never settles.
        library.put("pol", new Entry("pol", "POL", "policy.txt", false, "h-pol-2"));
        files().setMaxFiles(1);
        // A second source too large for the in-memory store refuses the whole knowledge
        // base.
        var large = new IngestionSource();
        large.setId("large");
        large.setName("large");
        large.setWeb(new IngestionSource.WebSource());
        large.getWeb().setStartUrl("https://example.com/");
        large.getWeb().setMaxPages(KnowledgeBaseSizing.LARGE_SOURCE_DOCUMENTS + 1);
        var refused = new RagConfiguration();
        refused.setName("kb");
        refused.setChunkSize(400);
        refused.setChunkOverlap(0);
        refused.setSources(List.of(large));

        for (int i = 0; i < 2; i++) {
            IngestionReport report = pipeline.run(KB, refused, source, Mode.INGEST);
            assertEquals(IngestionReport.Outcome.FAILED, report.outcome(), report.message());
        }

        assertTrue(embeddingStore.segmentsOf("leave").isEmpty());
        assertEquals(Set.of("pol", "salary"), held());
    }

    @Test
    @DisplayName("excluding the library's root excludes everything, also with folders named below it")
    void rootExclusionAppliesToNamedFolders() {
        files().setFolders(paths("Policies"));
        files().setExcludeFolders(List.of(DriveFolder.ofId("ROOT")));

        assertEquals(IngestionReport.Outcome.FAILED, run().outcome());
        assertEquals(Set.of(), held());
    }

    @Test
    @DisplayName("the library's root named by its id is the root at retrieval too")
    void rootNamedByIdIsRetrievable() {
        files().setFolders(List.of(DriveFolder.ofId("ROOT")));
        completed();

        assertTrue(retrievable("top"));
        assertTrue(retrievable("pol"));

        files().setIncludeSubfolders(false);
        completed();
        assertTrue(retrievable("top"));
    }

    @Test
    @DisplayName("an unreadable ingestion state does not lift a restriction that rests on a path")
    void unreadableStateFailsClosed() {
        files().setFolders(paths("Policies"));
        completed();
        var chunk = embeddingStore.segmentsOf("pol").getFirst().metadata();
        var knowledgeBase = new RagConfiguration();
        knowledgeBase.setSources(List.of(source));
        var broken = mock(IIngestionStateStore.class);
        when(broken.resolvedScope(anyString())).thenThrow(new IllegalStateException("database down"));

        var scopes = new FolderScopeRetrievalFilter(broken).forKnowledgeBase(KB, knowledgeBase);
        assertFalse(scopes.admits(chunk));
        assertFalse(scopes.admits(chunk.copy().remove(SourceMetadataKeys.FOLDER_IDS)), "a chunk without a chain too");

        files().setFolders(List.of(DriveFolder.ofId("POL")));
        assertTrue(new FolderScopeRetrievalFilter(broken).forKnowledgeBase(KB, knowledgeBase).admits(chunk),
                "folders to read by id need no state");
        files().setExcludeFolders(List.of(DriveFolder.ofId("ROOT")));
        assertFalse(new FolderScopeRetrievalFilter(broken).forKnowledgeBase(KB, knowledgeBase).admits(chunk),
                "which id the root has cannot be told, so an exclusion cannot be checked");
    }

    @Test
    @DisplayName("after the state is purged a scoped source answers nothing until a run resolves its folders again")
    void purgedStateFailsClosed() {
        files().setFolders(paths("Policies"));
        files().setExcludeFolders(paths("Policies/HR"));
        completed();
        assertTrue(retrievable("pol"));
        var chunk = embeddingStore.segmentsOf("pol").getFirst().metadata();

        stateStore.purgeSource(IngestionPipeline.stateKey(KB, source));

        assertFalse(retrievable("pol"));
        var knowledgeBase = new RagConfiguration();
        knowledgeBase.setSources(List.of(source));
        var scopes = new FolderScopeRetrievalFilter(stateStore).forKnowledgeBase(KB, knowledgeBase);
        assertFalse(scopes.admits(chunk.copy().remove(SourceMetadataKeys.FOLDER_IDS)), "a chunk without a chain too");

        completed();
        assertTrue(retrievable("pol"));
    }

    @Test
    @DisplayName("a path added since the last run opens nothing until it is resolved: an include adds nothing, an exclude closes")
    void unresolvedPathNeverWidens() {
        files().setFolders(paths("Policies"));
        completed();
        files().setFolders(paths("Finance"));
        assertFalse(retrievable("pol"), "no longer in scope, and the new folder is not resolved yet");

        files().setFolders(paths("Policies", "Finance"));
        assertTrue(retrievable("pol"), "the resolved folder keeps answering");

        files().setExcludeFolders(paths("Policies/HR"));
        assertFalse(retrievable("pol"), "what to leave out cannot be told yet");
    }

    @Test
    @DisplayName("a source that never had a folder scope needs no recorded state")
    void unscopedSourceIsUnaffected() {
        completed();
        stateStore.purgeSource(IngestionPipeline.stateKey(KB, source));
        assertTrue(retrievable("pol"));
    }

    @Test
    @DisplayName("excluding the library's root by its id stops retrieval at once")
    void rootExclusionAppliesToRetrieval() {
        files().setFolders(List.of(DriveFolder.ofId("POL")));
        completed();
        assertTrue(retrievable("leave"));

        files().setExcludeFolders(List.of(DriveFolder.ofId("ROOT")));

        assertFalse(retrievable("leave"));
        assertFalse(retrievable("pol"));
    }

    @Test
    @DisplayName("a shortcut into another library is not followed")
    void shortcutsAreNotFollowed() {
        shortcuts.add("HR");
        files().setFolders(paths("Policies"));
        completed();
        assertEquals(Set.of("pol"), held());
    }
}
