/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.documents.search.SemanticDocumentSearch;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import java.util.Optional;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.DocumentsConfigValidator;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.DocumentImageTools;
import ai.labs.eddi.modules.llm.tools.impl.DocumentTableTools;
import ai.labs.eddi.modules.llm.tools.impl.DocumentTools;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * WP-2a.6, I8: the document tools exist only when the task's
 * {@code documents.structure} is not {@code OFF} and the conversation's memory
 * holds a stored PDF — decided without a single store or structure call.
 */
@DisplayName("DocumentToolsProvider — the gate")
class DocumentToolsProviderGateTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String NOTES = "6560a1b2c3d4e5f6a7b8c9d2";

    private IAttachmentStore store;
    private DocumentStructureService structure;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        store = mock(IAttachmentStore.class);
        structure = mock(DocumentStructureService.class);
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
    }

    private DocumentToolsProvider provider(DocumentSettings settings) {
        return new DocumentToolsProvider(store, structure, new AttachmentTextExtractor(10_000), settings);
    }

    private static LlmConfiguration.Task task(String structureValue) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        if (structureValue != null) {
            var documents = new DocumentsConfig();
            documents.setStructure(structureValue);
            task.setDocuments(documents);
        }
        return task;
    }

    private void attach(String mime, String name, String ref) {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment(mime, name, 1, ref))));
    }

    private List<Object> assemble(DocumentToolsProvider provider, LlmConfiguration.Task task) {
        List<Object> tools = new ArrayList<>();
        provider.addDocumentToolsIfEnabled(tools, task, memory);
        return tools;
    }

    @Test
    @DisplayName("ON_DEMAND and a PDF on this turn: the document tools and exportTable, under the built-in source tag, without touching the store")
    void onDemandWithAPdf() {
        attach("application/pdf", "book.pdf", BOOK);

        ToolContribution contribution = provider(DocumentSettings.none())
                .contribute(new ToolAssemblyContext(memory, task("ON_DEMAND"), null, null, "user-1", "agent-a", null));

        assertEquals(List.of("describeDocument", "exportTable", "readDocumentUnit", "searchDocument"),
                contribution.specs().stream().map(ToolSpecification::name).sorted().toList());
        assertEquals(Map.of("describeDocument", "builtin", "exportTable", "builtin", "readDocumentUnit", "builtin", "searchDocument", "builtin"),
                contribution.toolSources());
        ToolSpecification read = contribution.specs().stream().filter(s -> s.name().equals("readDocumentUnit")).findFirst().orElseThrow();
        assertEquals(List.of("file", "unit"), new ArrayList<>(read.parameters().properties().keySet()));
        ToolSpecification search = contribution.specs().stream().filter(s -> s.name().equals("searchDocument")).findFirst().orElseThrow();
        assertEquals(List.of("file", "query", "maxResults"), new ArrayList<>(search.parameters().properties().keySet()));
        assertEquals(List.of("file", "query"), search.parameters().required(), "maxResults is optional");
        verifyNoInteractions(store, structure);
    }

    @Test
    @DisplayName("a PDF of an earlier turn counts, read from memory")
    void pdfOfAnEarlierTurn() {
        attach("application/pdf", "book.pdf", BOOK);
        memory.startNextStep();

        List<Object> tools = assemble(provider(DocumentSettings.none()), task("ON_DEMAND"));

        assertEquals(2, tools.size());
        assertInstanceOf(DocumentTools.class, tools.get(0));
        assertInstanceOf(DocumentTableTools.class, tools.get(1));
        verifyNoInteractions(store, structure);
    }

    @Test
    @DisplayName("documents absent, structure absent or OFF: no tools")
    void offOrAbsent() {
        attach("application/pdf", "book.pdf", BOOK);
        var noStructure = new LlmConfiguration.Task();
        noStructure.setDocuments(new DocumentsConfig());

        for (LlmConfiguration.Task task : List.of(task(null), task("OFF"), noStructure)) {
            assertTrue(assemble(provider(DocumentSettings.none()), task).isEmpty());
            assertTrue(provider(DocumentSettings.none()).contribute(new ToolAssemblyContext(memory, task, null, null, null, null, null))
                    .specs().isEmpty());
        }
        verifyNoInteractions(store, structure);
    }

    @Test
    @DisplayName("AUTO_EXPAND (WP-2b.3) opens the gate like ON_DEMAND, and saves")
    void autoExpandOpensTheGate() {
        attach("application/pdf", "book.pdf", BOOK);

        List<Object> tools = assemble(provider(DocumentSettings.none()), task("AUTO_EXPAND"));

        assertEquals(2, tools.size());
        assertInstanceOf(DocumentTools.class, tools.get(0));
        var expand = new DocumentsConfig();
        expand.setStructure("AUTO_EXPAND");
        expand.setUnitForm("BLOCKS");
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(expand, "task.documents"));
        var onDemand = new DocumentsConfig();
        onDemand.setStructure("ON_DEMAND");
        var split = new DocumentsConfig.Split();
        split.setStrategy("HEADINGS");
        split.setPagesPerUnit(5);
        split.setMaxUnitTokens(8000);
        split.setMinUnitTokens(100);
        split.setMaxUnits(30);
        onDemand.setSplit(split);
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(onDemand, "task.documents"));
    }

    @Test
    @DisplayName("images.mode set: extractDocumentImages joins the document tools; without it the tool is absent")
    void imageToolOnlyWithImages() {
        attach("application/pdf", "book.pdf", BOOK);
        var withImages = task("ON_DEMAND");
        var images = new DocumentsConfig.Images();
        images.setMode("EMBEDDED");
        withImages.getDocuments().setImages(images);

        ToolContribution contribution = provider(DocumentSettings.none())
                .contribute(new ToolAssemblyContext(memory, withImages, null, null, "user-1", "agent-a", null));

        assertEquals(List.of("describeDocument", "exportTable", "extractDocumentImages", "readDocumentUnit", "searchDocument"),
                contribution.specs().stream().map(ToolSpecification::name).sorted().toList());
        assertEquals("builtin", contribution.toolSources().get("extractDocumentImages"));
        List<Object> tools = assemble(provider(DocumentSettings.none()), withImages);
        assertInstanceOf(DocumentImageTools.class, tools.get(1));
        assertEquals(2, assemble(provider(DocumentSettings.none()), task("ON_DEMAND")).size(), "no image tool without images.mode");
        verifyNoInteractions(store, structure);
    }

    @Test
    @DisplayName("a file-less turn: no tools, and no store or structure call at all")
    void fileLessTurn() {
        assertTrue(assemble(provider(DocumentSettings.none()), task("ON_DEMAND")).isEmpty());
        verifyNoInteractions(store, structure);
    }

    @Test
    @DisplayName("only files that are not PDFs, or a PDF that is not stored: no tools")
    void noStoredPdf() {
        attach("text/plain", "notes.txt", NOTES);
        assertTrue(assemble(provider(DocumentSettings.none()), task("ON_DEMAND")).isEmpty());

        var inline = new Attachment("application/pdf", "inline.pdf", 1, null);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(inline)));
        assertTrue(assemble(provider(DocumentSettings.none()), task("ON_DEMAND")).isEmpty());
        verifyNoInteractions(store, structure);
    }

    @Test
    @DisplayName("a PDF of a turn an input guardrail refused does not open the gate")
    void withheldTurnDoesNotCount() {
        attach("application/pdf", "book.pdf", BOOK);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        memory.startNextStep();

        assertTrue(assemble(provider(DocumentSettings.none()), task("ON_DEMAND")).isEmpty());
    }

    @Test
    @DisplayName("an operator default turns the tools on for a task that leaves structure unset")
    void operatorDefault() {
        attach("application/pdf", "book.pdf", BOOK);
        var settings = DocumentSettings.of(Map.of("structure", "ON_DEMAND"), DocumentBounds.none());

        assertEquals(2, assemble(provider(settings), task(null)).size());
    }

    @Test
    @DisplayName("eddi.documents.tables.enabled=false: no exportTable; the other document tools stay")
    void tablesOff() {
        attach("application/pdf", "book.pdf", BOOK);
        var settings = spy(DocumentSettings.none());
        doReturn(false).when(settings).tablesEnabled();

        List<Object> tools = assemble(provider(settings), task("ON_DEMAND"));

        assertEquals(1, tools.size());
        assertInstanceOf(DocumentTools.class, tools.get(0));
    }

    @Test
    @DisplayName("nothing wired (no store, no structure service): no tools")
    void unwired() {
        attach("application/pdf", "book.pdf", BOOK);

        assertTrue(assemble(new DocumentToolsProvider(null, structure, new AttachmentTextExtractor(10), null), task("ON_DEMAND")).isEmpty());
        assertTrue(assemble(new DocumentToolsProvider(store, null, new AttachmentTextExtractor(10), null), task("ON_DEMAND")).isEmpty());
    }

    @Test
    @DisplayName("the document index is asked for as the conversation's agent, so the access check has somebody to check")
    void indexIsResolvedForTheAgent() {
        attach("application/pdf", "book.pdf", BOOK);
        var indexing = mock(DocumentIndexing.class);
        when(indexing.indexFor("65f0aa11bb22cc33dd44ee77", "agent-a")).thenReturn(Optional.empty());
        var task = task("ON_DEMAND");
        var index = new DocumentsConfig.Index();
        index.setRag("65f0aa11bb22cc33dd44ee77");
        task.getDocuments().setIndex(index);

        assemble(provider(DocumentSettings.none()).withSemanticSearch(mock(SemanticDocumentSearch.class), indexing), task);

        verify(indexing).indexFor("65f0aa11bb22cc33dd44ee77", "agent-a");
    }
}
