/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * WP-4b.2: {@code summarizeDocument} is offered only to a task that names a
 * summary model, and only where summary jobs can run — otherwise it is absent,
 * not a tool that always says no.
 */
@DisplayName("DocumentToolsProvider — summarizeDocument gate")
class DocumentToolsProviderSummaryGateTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String BOOK = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String LLM = "eddi://ai.labs.llm/llmstore/llms/65f0aa11bb22cc33dd44ee01?version=1";

    private IAttachmentStore store;
    private DocumentStructureService structure;
    private DocumentSummaryService summaries;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        store = mock(IAttachmentStore.class);
        structure = mock(DocumentStructureService.class);
        summaries = mock(DocumentSummaryService.class);
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("application/pdf", "book.pdf", 1, BOOK))));
    }

    private static LlmConfiguration.Task task(String llm) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        var documents = new DocumentsConfig();
        documents.setStructure("ON_DEMAND");
        if (llm != null) {
            var large = new DocumentsConfig.Large();
            var summary = new DocumentsConfig.Large.Summary();
            summary.setLlm(llm);
            large.setSummary(summary);
            documents.setLarge(large);
        }
        task.setDocuments(documents);
        return task;
    }

    private List<String> names(DocumentToolsProvider provider, LlmConfiguration.Task task) {
        ToolContribution contribution = provider.contribute(new ToolAssemblyContext(memory, task, null, null, "user-1", "agent-a", null));
        return new ArrayList<>(contribution.specs().stream().map(ToolSpecification::name).sorted().toList());
    }

    private DocumentToolsProvider provider() {
        return new DocumentToolsProvider(store, structure, new AttachmentTextExtractor(10_000), DocumentSettings.none());
    }

    @Test
    @DisplayName("a task naming a summary model, with jobs available: summarizeDocument with file, instruction and units")
    void offered() {
        var provider = provider().withProcessing(mock(DocumentProcessing.class)).withSummaries(summaries);
        ToolContribution contribution = provider.contribute(new ToolAssemblyContext(memory, task(LLM), null, null, "user-1", "agent-a", null));

        ToolSpecification spec = contribution.specs().stream().filter(s -> s.name().equals("summarizeDocument")).findFirst().orElseThrow();
        assertEquals(List.of("file", "instruction", "units"), new ArrayList<>(spec.parameters().properties().keySet()));
        assertEquals(List.of("file"), spec.parameters().required());
        assertEquals("builtin", contribution.toolSources().get("summarizeDocument"));
        verifyNoInteractions(store, structure, summaries);
    }

    @Test
    @DisplayName("no summary model, no summary service or no background jobs: no summarizeDocument, the other tools stay")
    void absent() {
        assertFalse(
                names(provider().withProcessing(mock(DocumentProcessing.class)).withSummaries(summaries), task(null)).contains("summarizeDocument"));
        assertFalse(names(provider().withProcessing(mock(DocumentProcessing.class)), task(LLM)).contains("summarizeDocument"));
        List<String> withoutJobs = names(provider().withSummaries(summaries), task(LLM));
        assertFalse(withoutJobs.contains("summarizeDocument"));
        assertTrue(withoutJobs.contains("describeDocument"));
    }
}
