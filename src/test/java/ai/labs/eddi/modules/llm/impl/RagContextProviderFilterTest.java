/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.utils.RestUtilities;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("RAG retrieval applies a reference's metadata filters")
class RagContextProviderFilterTest {

    private static final String KB_ID = "65f0aa11bb22cc33dd44ee55";

    private RagContextProvider provider;
    private IConversationMemory memory;
    private EmbeddingModel model;
    private EmbeddingStore<TextSegment> store;
    private final List<Object> traces = new ArrayList<>();
    private final InMemoryEmbeddingStore<TextSegment> backing = new InMemoryEmbeddingStore<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        WorkflowTraversal.clearCache();
        var agentStore = mock(IAgentStore.class);
        var workflowStore = mock(IWorkflowStore.class);
        var resourceClientLibrary = mock(IResourceClientLibrary.class);
        lenient().when(resourceClientLibrary.getCurrentResourceId(any(URI.class)))
                .thenAnswer(invocation -> RestUtilities.extractResourceId(invocation.getArgument(0)));
        var embeddingModelFactory = mock(EmbeddingModelFactory.class);
        var embeddingStoreFactory = mock(EmbeddingStoreFactory.class);
        var dataFactory = mock(IDataFactory.class);
        lenient().when(dataFactory.createData(anyString(), any())).thenAnswer(invocation -> {
            traces.add(invocation.getArgument(1));
            return mock(IData.class);
        });

        model = mock(EmbeddingModel.class);
        lenient().when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{1f, 0f})));
        lenient().when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(model);
        store = mock(EmbeddingStore.class);
        lenient().when(store.search(any())).thenAnswer(invocation -> backing.search((EmbeddingSearchRequest) invocation.getArgument(0)));
        lenient().doReturn(store).when(embeddingStoreFactory).getOrCreate(anyString(), any(), any());

        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.rag"));
        step.setConfig(Map.of("uri", "eddi://ai.labs.rag/ragstore/rags/" + KB_ID + "?version=1"));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-f?version=1")));
        when(agentStore.read("agent-f", 1)).thenReturn(agent);
        when(workflowStore.read("wf-f", 1)).thenReturn(workflow);

        var config = new RagConfiguration();
        config.setName("news");
        config.setStoreType("in-memory");
        config.setStoreNamespace("id");
        config.setMaxResults(10);
        config.setMinScore(0.0);
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class))).thenReturn(config);

        provider = new RagContextProvider(agentStore, workflowStore, resourceClientLibrary, embeddingModelFactory, embeddingStoreFactory,
                dataFactory);

        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IConversationMemory.IWritableConversationStep.class));
        when(memory.getAgentId()).thenReturn("agent-f");
        when(memory.getAgentVersion()).thenReturn(1);

        add("WIRE-STORY", "wire", KB_ID);
        add("BLOG-STORY", "blog", KB_ID);
        add("FOREIGN-WIRE-STORY", "wire", "somebody-else");
    }

    @AfterEach
    void tearDown() {
        WorkflowTraversal.clearCache();
    }

    private void add(String text, String source, String kbId) {
        backing.add(Embedding.from(new float[]{1f, 0f}),
                TextSegment.from(text, Metadata.from("kbId", kbId).put("sourceName", source)));
    }

    private static LlmConfiguration.Task task(String value) {
        var reference = new LlmConfiguration.KnowledgeBaseReference();
        reference.setName("news");
        if (value != null) {
            var condition = new LlmConfiguration.RetrievalFilterCondition();
            condition.setKey("sourceName");
            condition.setEquals(value);
            reference.setFilters(List.of(condition));
        }
        var task = new LlmConfiguration.Task();
        task.setKnowledgeBases(List.of(reference));
        return task;
    }

    @Test
    @DisplayName("without filters the search request is what it was, and no template data is built")
    void unchangedWithoutFilters() {
        provider.memoryItemConverter = mock(IMemoryItemConverter.class);
        provider.templatingEngine = mock(ITemplatingEngine.class);

        String context = provider.retrieveContext(memory, task(null), "q");

        assertTrue(context.contains("WIRE-STORY") && context.contains("BLOG-STORY"), context);
        var request = ArgumentCaptor.forClass(EmbeddingSearchRequest.class);
        verify(store).search(request.capture());
        assertEquals(EmbeddingStoreFactory.retrievalFilter(KB_ID, idLayout()), request.getValue().filter());
        verifyNoInteractions(provider.memoryItemConverter, provider.templatingEngine);
        assertFalse(traces.toString().contains("filter"), traces.toString());
    }

    @Test
    @DisplayName("the filter narrows the knowledge base's own chunks and the trace names the keys only")
    void filtersInsideTheIsolation() {
        String context = provider.retrieveContext(memory, task("wire"), "q");

        assertTrue(context.contains("WIRE-STORY"), context);
        assertFalse(context.contains("BLOG-STORY"), context);
        assertFalse(context.contains("FOREIGN-WIRE-STORY"), context);
        assertTrue(traces.toString().contains("filterKeys=[sourceName]"), traces.toString());
    }

    @Test
    @DisplayName("a templated value is rendered from the turn's data")
    void rendersFromTheTurn() throws Exception {
        provider.memoryItemConverter = mock(IMemoryItemConverter.class);
        provider.templatingEngine = mock(ITemplatingEngine.class);
        doReturn(Map.of()).when(provider.memoryItemConverter).convert(memory);
        when(provider.templatingEngine.processTemplate(eq("{context.source}"), any())).thenReturn("blog");

        String context = provider.retrieveContext(memory, task("{context.source}"), "q");

        assertTrue(context.contains("BLOG-STORY"), context);
        assertFalse(context.contains("WIRE-STORY"), context);
        assertFalse(traces.toString().contains("blog"), "the trace holds no values");
    }

    @Test
    @DisplayName("a value is rendered from the data the turn renders its prompts with, which an approval was judged by")
    void rendersFromTheDataItIsGiven() throws Exception {
        provider.memoryItemConverter = mock(IMemoryItemConverter.class);
        provider.templatingEngine = mock(ITemplatingEngine.class);
        Map<String, Object> given = Map.of("vars", Map.of("source", "blog"));
        when(provider.templatingEngine.processTemplate("{vars.source}", given)).thenReturn("blog");

        String context = provider.retrieveContext(memory, task("{vars.source}"), "q", given);

        assertTrue(context.contains("BLOG-STORY"), context);
        assertFalse(context.contains("WIRE-STORY"), context);
        verifyNoInteractions(provider.memoryItemConverter);
    }

    @Test
    @DisplayName("an empty value searches nothing and embeds nothing")
    void emptyValueReturnsNothing() throws Exception {
        provider.memoryItemConverter = mock(IMemoryItemConverter.class);
        provider.templatingEngine = mock(ITemplatingEngine.class);
        when(provider.templatingEngine.processTemplate(anyString(), any())).thenReturn("");

        assertNull(provider.retrieveContext(memory, task("{context.source}"), "q"));

        verify(store, never()).search(any());
        verify(model, never()).embed(anyString());
        assertTrue(traces.toString().contains("filtered=emptyValue"), traces.toString());
        // Without it, a resumed turn takes the entry for one of an older version and
        // asks for approvals that nothing it read needs.
        assertTrue(traces.toString().contains("personal=false"), traces.toString());
    }

    private static RagConfiguration idLayout() {
        var config = new RagConfiguration();
        config.setName("news");
        config.setStoreType("in-memory");
        config.setStoreNamespace("id");
        return config;
    }
}
