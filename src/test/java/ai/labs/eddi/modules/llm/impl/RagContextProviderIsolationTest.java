/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.RestUtilities;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Retrieval reads the knowledge base the workflow binds — by its id — and, in
 * the per-id layout, only that knowledge base's chunks.
 *
 * <p>
 * The live defect: an agent bound only to "alpha" answered with text that an
 * editor of "beta" had ingested with {@code ?kbId=alpha}, because the store was
 * addressed by the name and nothing at read time checked whose chunk it was.
 */
@DisplayName("RAG retrieval is isolated per knowledge base")
class RagContextProviderIsolationTest {

    private static final String ALPHA_ID = "65f0aa11bb22cc33dd44ee55";
    private static final String BETA_ID = "65f0aa11bb22cc33dd44ee66";
    /** The digests of the approvals a search went by. */
    private static final List<String> GIVEN = List.of("current", "rendered");

    private IResourceClientLibrary resourceClientLibrary;
    private IWorkflowStore workflowStore;
    private IAgentStore agentStore;
    private EmbeddingStoreFactory embeddingStoreFactory;
    private RagContextProvider provider;
    private IConversationMemory memory;
    private IDataFactory dataFactory;
    private final InMemoryEmbeddingStore<TextSegment> sharedStore = new InMemoryEmbeddingStore<>();

    @BeforeEach
    void setUp() throws Exception {
        WorkflowTraversal.clearCache();
        agentStore = mock(IAgentStore.class);
        workflowStore = mock(IWorkflowStore.class);
        resourceClientLibrary = mock(IResourceClientLibrary.class);
        // The version a step pins is the current one unless a test says otherwise.
        lenient().when(resourceClientLibrary.getCurrentResourceId(any(URI.class)))
                .thenAnswer(invocation -> RestUtilities.extractResourceId(invocation.getArgument(0)));
        var embeddingModelFactory = mock(EmbeddingModelFactory.class);
        embeddingStoreFactory = mock(EmbeddingStoreFactory.class);
        dataFactory = mock(IDataFactory.class);
        @SuppressWarnings("unchecked")
        IData<Object> data = mock(IData.class);
        lenient().when(dataFactory.createData(anyString(), any())).thenReturn(data);

        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{1f, 0f})));
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(model);
        // Both knowledge bases resolve to one physical store — a shared explicit table.
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(sharedStore);

        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.rag"));
        step.setConfig(Map.of("uri", "eddi://ai.labs.rag/ragstore/rags/" + ALPHA_ID + "?version=1"));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-iso?version=1")));
        when(agentStore.read("agent-iso", 1)).thenReturn(agent);
        when(workflowStore.read("wf-iso", 1)).thenReturn(workflow);

        provider = new RagContextProvider(agentStore, workflowStore, resourceClientLibrary, embeddingModelFactory, embeddingStoreFactory,
                dataFactory);

        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IConversationMemory.IWritableConversationStep.class));
        when(memory.getAgentId()).thenReturn("agent-iso");
        when(memory.getAgentVersion()).thenReturn(1);

        add("ALPHA-LEGIT about apples", "alpha");
        add("POISON-123 from beta", BETA_ID);
    }

    @AfterEach
    void tearDown() {
        WorkflowTraversal.clearCache();
    }

    private void add(String text, String kbTag) {
        sharedStore.add(Embedding.from(new float[]{1f, 0f}), TextSegment.from(text, Metadata.from(KnowledgeBaseStorage.METADATA_KB_ID, kbTag)));
    }

    private String retrieve(RagConfiguration alpha) throws Exception {
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class))).thenReturn(alpha);
        var task = new LlmConfiguration.Task();
        task.setEnableWorkflowRag(true);
        return provider.retrieveContext(memory, task, "apples");
    }

    private static RagConfiguration alpha(String namespace) {
        var config = new RagConfiguration();
        config.setName("alpha");
        config.setStoreType("in-memory");
        config.setStoreNamespace(namespace);
        config.setMaxResults(10);
        config.setMinScore(0.0);
        return config;
    }

    @Test
    @DisplayName("the store is asked for by the bound configuration's id, not by its name")
    void storeIsAddressedById() throws Exception {
        retrieve(alpha("id"));
        verify(embeddingStoreFactory).getOrCreate(eq(ALPHA_ID), any(RagConfiguration.class), any());
    }

    @Test
    @DisplayName("an id-layout knowledge base sees only chunks tagged with its own id")
    void idLayoutFiltersOtherKnowledgeBasesOut() throws Exception {
        add("ALPHA-BY-ID about apples", ALPHA_ID);

        String context = retrieve(alpha("id"));

        assertNotNull(context);
        assertTrue(context.contains("ALPHA-BY-ID"), context);
        assertFalse(context.contains("POISON-123"), context);
        assertFalse(context.contains("ALPHA-LEGIT"), "a chunk tagged with a name is not this knowledge base's in the id layout");
    }

    @Test
    @DisplayName("a 6.5.0-layout knowledge base is not filtered, so the chunks it already has stay retrievable")
    void legacyLayoutIsNotFiltered() throws Exception {
        String context = retrieve(alpha(null));

        assertNotNull(context);
        assertTrue(context.contains("ALPHA-LEGIT"), context);
    }

    @Test
    @DisplayName("an ordinary knowledge base never retrieves a document chunk, even from a store it shares")
    void documentChunksAreInvisibleToOrdinaryRetrieval() throws Exception {
        add("ALPHA-BY-ID about apples", ALPHA_ID);
        add("DOCLIB-SECRET about apples", KnowledgeBaseStorage.docLibKbId(ALPHA_ID));

        String context = retrieve(alpha("id"));

        assertNotNull(context);
        assertTrue(context.contains("ALPHA-BY-ID"), context);
        assertFalse(context.contains("DOCLIB-SECRET"), context);
    }

    @Test
    @DisplayName("a workflow step naming a document index is skipped — its store is never opened")
    void documentIndexStepIsSkippedOnWorkflowDiscovery() throws Exception {
        add("ALPHA-BY-ID about apples", ALPHA_ID);
        add("DOCLIB-SECRET about apples", KnowledgeBaseStorage.docLibKbId(ALPHA_ID));
        var forced = alpha("id");
        forced.setDocumentIndex(true);

        assertNull(retrieve(forced));
        verify(embeddingStoreFactory, never()).getOrCreate(anyString(), any(), any());
    }

    @Test
    @DisplayName("a knowledge-base reference by name cannot reach a document index either")
    void documentIndexStepIsSkippedForAnExplicitReference() throws Exception {
        add("ALPHA-BY-ID about apples", ALPHA_ID);
        var forced = alpha("id");
        forced.setDocumentIndex(true);
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class))).thenReturn(forced);
        var reference = new LlmConfiguration.KnowledgeBaseReference();
        reference.setName("alpha");
        var task = new LlmConfiguration.Task();
        task.setKnowledgeBases(List.of(reference));

        assertNull(provider.retrieveContext(memory, task, "apples"));
        verify(embeddingStoreFactory, never()).getOrCreate(anyString(), any(), any());
    }

    @Test
    @DisplayName("a step pinned to an earlier, ordinary version of a configuration that is now a document index is skipped")
    void earlierVersionOfAPromotedIndexIsSkipped() throws Exception {
        add("DOCLIB-SECRET about apples", KnowledgeBaseStorage.docLibKbId(ALPHA_ID));
        // v1: the 6.5.0 name layout, which retrieves without a tag filter; v2: the
        // same configuration promoted to a document index.
        var legacy = alpha(null);
        var promoted = alpha("id");
        promoted.setDocumentIndex(true);
        when(resourceClientLibrary.getCurrentResourceId(any(URI.class)))
                .thenReturn(RestUtilities.extractResourceId(URI.create("eddi://ai.labs.rag/ragstore/rags/" + ALPHA_ID + "?version=2")));
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class)))
                .thenAnswer(invocation -> String.valueOf(invocation.getArgument(0, URI.class)).endsWith("version=2") ? promoted : legacy);
        var task = new LlmConfiguration.Task();
        task.setEnableWorkflowRag(true);

        assertNull(provider.retrieveContext(memory, task, "apples"));
        verify(embeddingStoreFactory, never()).getOrCreate(anyString(), any(), any());
    }

    @Test
    @DisplayName("a step without a version is judged on the current version, read afresh, not on the traversal's copy")
    void unversionedStepIsJudgedOnTheCurrentVersion() throws Exception {
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.rag"));
        step.setConfig(Map.of("uri", "eddi://ai.labs.rag/ragstore/rags/" + ALPHA_ID));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));
        when(workflowStore.read("wf-iso", 1)).thenReturn(workflow);
        var cachedBeforePromotion = alpha(null);
        var promoted = alpha("id");
        promoted.setDocumentIndex(true);
        when(resourceClientLibrary.getCurrentResourceId(any(URI.class)))
                .thenReturn(RestUtilities.extractResourceId(URI.create("eddi://ai.labs.rag/ragstore/rags/" + ALPHA_ID + "?version=2")));
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class)))
                .thenAnswer(
                        invocation -> String.valueOf(invocation.getArgument(0, URI.class)).endsWith("version=2") ? promoted : cachedBeforePromotion);
        var task = new LlmConfiguration.Task();
        task.setEnableWorkflowRag(true);

        assertNull(provider.retrieveContext(memory, task, "apples"));
        verify(embeddingStoreFactory, never()).getOrCreate(anyString(), any(), any());
    }

    @Test
    @DisplayName("a step whose configuration's current version cannot be determined is not searched")
    void unresolvableCurrentVersionIsNotSearched() throws Exception {
        when(resourceClientLibrary.getCurrentResourceId(any(URI.class))).thenReturn(null);

        assertNull(retrieve(alpha(null)));
        verify(embeddingStoreFactory, never()).getOrCreate(anyString(), any(), any());
    }

    @Test
    void stepWithoutAnIdIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> RagContextProvider.ragConfigIdOf(Map.of("uri", "eddi://ai.labs.rag")));
        assertThrows(IllegalArgumentException.class, () -> RagContextProvider.ragConfigIdOf(Map.of()));
        assertEquals(ALPHA_ID, RagContextProvider.ragConfigIdOf(Map.of("uri", "eddi://ai.labs.rag/ragstore/rags/" + ALPHA_ID + "?version=3")));
    }

    private RagConfiguration alices() {
        RagConfiguration config = alpha("id");
        config.setAudience(KnowledgeBaseAudience.OWNER);
        config.setOwner("alice");
        when(memory.getUserId()).thenReturn("alice");
        when(memory.getResolutionProvenance()).thenReturn(ResolutionPrincipal.Provenance.VERIFIED);
        provider.callerIdentityContext = mock(CallerIdentityContext.class);
        speaking("alice");
        provider.approvals = mock(KnowledgeBaseApprovals.class);
        when(provider.approvals.approvedBy(eq(ALPHA_ID), eq("alice"), eq("agent-iso"), eq(1), any())).thenReturn(GIVEN);
        when(provider.approvals.isApproved(eq(ALPHA_ID), eq("alice"), eq("agent-iso"), eq(1), any())).thenReturn(true);
        when(provider.approvals.isStillApproved(ALPHA_ID, "alice", "agent-iso", GIVEN)).thenReturn(true);
        sharedStore.removeAll();
        add("ALICES NOTES about apples", ALPHA_ID);
        return config;
    }

    private void speaking(String user) {
        when(provider.callerIdentityContext.current())
                .thenReturn(user == null ? null : new CallerIdentity("t", user, null, Map.of(), true, List.of()));
    }

    @Test
    @DisplayName("nor an administrator speaking in the owner's conversation, nor a turn nobody sends")
    void onlyWhenTheOwnerSpeaks() throws Exception {
        RagConfiguration config = alices();
        speaking("admin");
        withheld(config);
        speaking(null);
        withheld(config);
        provider.callerIdentityContext = null;
        withheld(config);
    }

    @Test
    @DisplayName("an older bound version that was owner-only stays so")
    void boundVersionCounts() throws Exception {
        RagConfiguration bound = alices();
        when(memory.getUserId()).thenReturn("bob");
        var newer = mock(IResourceStore.IResourceId.class);
        when(newer.getId()).thenReturn(ALPHA_ID);
        when(newer.getVersion()).thenReturn(2);
        when(resourceClientLibrary.getCurrentResourceId(any(URI.class))).thenReturn(newer);
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class)))
                .thenAnswer(call -> call.getArgument(0).toString().contains("version=1") ? bound : alpha("id"));
        var task = new LlmConfiguration.Task();
        task.setEnableWorkflowRag(true);
        assertTrue(provider.retrieveContext(memory, task, "apples").startsWith("Not searched"));
    }

    private void withheld(RagConfiguration config) throws Exception {
        String context = retrieve(config);
        assertTrue(context.startsWith("Not searched") && context.contains("alpha") && !context.contains("NOTES"), context);
    }

    @Test
    @DisplayName("a knowledge base with audience OWNER answers its verified owner on a version they approved")
    void ownerOnAnApprovedVersionIsAnswered() throws Exception {
        assertTrue(retrieve(alices()).contains("ALICES NOTES"));
    }

    @Test
    @DisplayName("on a version they have not approved it is not opened, and the notice says who can approve what, and how")
    void ownerOnAnUnapprovedAgentVersionIsNotAnswered() throws Exception {
        RagConfiguration config = alices();
        when(provider.approvals.approvedBy(eq(ALPHA_ID), eq("alice"), eq("agent-iso"), eq(1), any())).thenReturn(List.of());

        String context = retrieve(config);

        assertFalse(context.contains("NOTES"), context);
        assertTrue(context.startsWith("Not searched: the owner of knowledge base 'alpha' has not approved version 1 of this agent as it is now."),
                context);
        assertTrue(context.contains("PUT /ragstore/rags/" + ALPHA_ID + "/approvals/agent-iso?agentVersion=1"), context);
        verify(embeddingStoreFactory, never()).requireGranted(any(), any());
        verify(embeddingStoreFactory, never()).getOrCreate(anyString(), any(), any());
    }

    @Test
    void approvalOfVersion1DoesNotCoverVersion2() throws Exception {
        RagConfiguration config = alices();
        when(memory.getAgentVersion()).thenReturn(2);
        when(provider.approvals.approvedBy(eq(ALPHA_ID), eq("alice"), eq("agent-iso"), eq(2), any())).thenReturn(List.of());
        when(agentStore.read("agent-iso", 2)).thenAnswer(call -> agentStore.read("agent-iso", 1));

        String context = retrieve(config);

        assertFalse(context.contains("NOTES"), context);
        assertTrue(context.contains("version 2 of this agent"), context);
    }

    @Test
    @DisplayName("what a turn found in a personal knowledge base is remembered, and its approval can be asked for again")
    void remembersWhatNeedsTheApprovalAgain() throws Exception {
        var step = memory.getCurrentStep();
        List<IData<Object>> stored = new ArrayList<>();
        when(dataFactory.createData(anyString(), any())).thenAnswer(call -> new Data<>(call.getArgument(0), call.getArgument(1)));
        doAnswer(call -> {
            IData<Object> data = call.getArgument(0);
            if (data.getKey().startsWith("rag:trace:")) {
                stored.add(data);
            }
            return null;
        }).when(step).storeData(any());
        when(step.<Object>getAllData("rag:trace:")).thenReturn(stored);
        Map<String, Object> rendered = Map.of("vars", Map.of());
        assertEquals(List.of(), provider.noLongerApproved(memory, rendered));

        assertNotNull(retrieve(alices()));
        assertEquals(List.of(), provider.noLongerApproved(memory, rendered));

        when(provider.approvals.isApproved(eq(ALPHA_ID), eq("alice"), eq("agent-iso"), eq(1), same(rendered))).thenReturn(false);
        assertEquals(List.of("alpha"), provider.noLongerApproved(memory, rendered));

        when(provider.approvals.isApproved(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("down"));
        assertEquals(List.of("alpha"), provider.noLongerApproved(memory, rendered));
        provider.approvals = null;
        assertEquals(List.of("alpha"), provider.noLongerApproved(memory, rendered));
    }

    @Test
    @DisplayName("what was found is still known when a stored turn is read back to go on")
    void remembersAcrossAPause() throws Exception {
        RagConfiguration config = alices();
        when(dataFactory.createData(anyString(), any())).thenAnswer(call -> new Data<>(call.getArgument(0), call.getArgument(1)));
        var live = new ConversationMemory("conversation", "agent-iso", 1, "alice");
        live.setResolutionProvenance(ResolutionPrincipal.Provenance.VERIFIED);
        memory = live;
        String found = retrieve(config);
        assertTrue(found.contains("ALICES NOTES"), found);

        var stored = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());
        IConversationMemory readBack = ConversationMemoryUtilities.convertConversationMemorySnapshot(stored
                .deserialize(stored.serialize(ConversationMemoryUtilities.convertConversationMemory(live)), ConversationMemorySnapshot.class));
        assertEquals(List.of(), provider.noLongerApproved(readBack, Map.of()));
        when(provider.approvals.isStillApproved(ALPHA_ID, "alice", "agent-iso", GIVEN)).thenReturn(false);
        assertEquals(List.of("alpha"), provider.noLongerApproved(readBack, Map.of()));
    }

    private static Map<String, Object> onlyEntry(List<IData<Object>> stored) {
        assertEquals(1, stored.size());
        @SuppressWarnings("unchecked")
        var entries = (List<Map<String, Object>>) stored.getFirst().getResult();
        assertEquals(1, entries.size());
        return entries.getFirst();
    }

    private List<IData<Object>> keepingTraces() {
        var step = memory.getCurrentStep();
        List<IData<Object>> stored = new ArrayList<>();
        when(dataFactory.createData(anyString(), any())).thenAnswer(call -> new Data<>(call.getArgument(0), call.getArgument(1)));
        doAnswer(call -> {
            IData<Object> data = call.getArgument(0);
            if (data.getKey().startsWith("rag:trace:")) {
                stored.clear();
                stored.add(data);
            }
            return null;
        }).when(step).storeData(any());
        when(step.<Object>getAllData("rag:trace:")).thenReturn(stored);
        return stored;
    }

    @Test
    @DisplayName("a turn goes on only while the very approvals its search went by are stored")
    void asksForTheApprovalsTheSearchWentBy() throws Exception {
        var stored = keepingTraces();
        retrieve(alices());
        assertEquals(GIVEN, onlyEntry(stored).get("approvedBy"));
        assertEquals(List.of(), provider.noLongerApproved(memory, Map.of()));

        // The agent as it is now is approved, what the turn went by is not any more.
        when(provider.approvals.isStillApproved(ALPHA_ID, "alice", "agent-iso", GIVEN)).thenReturn(false);
        assertEquals(List.of("alpha"), provider.noLongerApproved(memory, Map.of()));

        when(provider.approvals.isStillApproved(any(), any(), any(), any())).thenReturn(true);
        onlyEntry(stored).remove("approvedBy");
        assertEquals(List.of("alpha"), provider.noLongerApproved(memory, Map.of()));
    }

    @Test
    @DisplayName("what one task found is still known when another task of the turn has the same id")
    void twoTasksWithOneId() throws Exception {
        RagConfiguration personal = alices();
        when(dataFactory.createData(anyString(), any())).thenAnswer(call -> new Data<>(call.getArgument(0), call.getArgument(1)));
        var live = new ConversationMemory("conversation", "agent-iso", 1, "alice");
        live.setResolutionProvenance(ResolutionPrincipal.Provenance.VERIFIED);
        memory = live;
        live.getCurrentStep().storeData(new Data<>("rag:trace:default", "not a list"));
        retrieve(personal);
        Object first = live.getCurrentStep().getData("rag:trace:default").getResult();
        WorkflowTraversal.clearCache();
        RagConfiguration ordinary = alpha("id");
        ordinary.setName("ordinary");
        retrieve(ordinary);

        assertEquals(1, ((List<?>) first).size());
        assertEquals(List.of(), provider.noLongerApproved(live, Map.of()));
        when(provider.approvals.isStillApproved(ALPHA_ID, "alice", "agent-iso", GIVEN)).thenReturn(false);
        assertEquals(List.of("alpha"), provider.noLongerApproved(live, Map.of()));
        assertEquals(2, ((List<?>) live.getCurrentStep().getData("rag:trace:default").getResult()).size());
    }

    @Test
    @DisplayName("every trace entry says whether the knowledge base is a personal one")
    void everyEntrySaysWhetherItIsPersonal() throws Exception {
        var stored = keepingTraces();
        retrieve(alpha("id"));
        assertEquals(false, onlyEntry(stored).get("personal"));

        WorkflowTraversal.clearCache();
        RagConfiguration index = alpha("id");
        index.setDocumentIndex(true);
        retrieve(index);
        assertEquals(false, onlyEntry(stored).get("personal"));

        WorkflowTraversal.clearCache();
        RagConfiguration config = alices();
        retrieve(config);
        assertEquals(true, onlyEntry(stored).get("personal"));
        when(provider.approvals.approvedBy(any(), any(), any(), any(), any())).thenReturn(List.of());
        retrieve(config);
        assertEquals(true, onlyEntry(stored).get("personal"));
        speaking("bob");
        retrieve(config);
        assertEquals(true, onlyEntry(stored).get("personal"));
        // Nothing of it is in the turn.
        assertEquals(List.of(), provider.noLongerApproved(memory, Map.of()));
        verify(provider.approvals, never()).notApprovedFor(any(), any(), any(), any());

        speaking("alice");
        when(provider.approvals.approvedBy(any(), any(), any(), any(), any())).thenReturn(GIVEN);
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenThrow(new IllegalStateException("down"));
        retrieve(config);
        assertEquals(true, onlyEntry(stored).get("personal"));
        when(resourceClientLibrary.getCurrentResourceId(any(URI.class))).thenThrow(new IllegalStateException("down"));
        retrieve(config);
        assertEquals(true, onlyEntry(stored).get("personal"));
    }

    @Test
    @DisplayName("a trace that does not say it asks for all personal knowledge bases of the agent")
    void anEntryOfAnOlderVersion() throws Exception {
        var stored = keepingTraces();
        retrieve(alpha("id"));
        provider.approvals = mock(KnowledgeBaseApprovals.class);
        when(memory.getUserId()).thenReturn("alice");
        when(provider.approvals.notApprovedFor(any(), any(), any(), any())).thenReturn(List.of("Notes"));
        assertEquals(List.of(), provider.noLongerApproved(memory, Map.of()));

        onlyEntry(stored).remove("personal");
        assertEquals(List.of("Notes"), provider.noLongerApproved(memory, Map.of()));
        when(provider.approvals.notApprovedFor("agent-iso", 1, "alice", Map.of())).thenReturn(List.of());
        assertEquals(List.of(), provider.noLongerApproved(memory, Map.of()));
        when(provider.approvals.notApprovedFor(any(), any(), any(), any())).thenThrow(new IllegalStateException("down"));
        assertEquals(List.of("alpha"), provider.noLongerApproved(memory, Map.of()));
    }

    @Test
    @DisplayName("the approval is asked for with what the turn has rendered")
    void asksWithWhatTheTurnRendered() throws Exception {
        RagConfiguration config = alices();
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class))).thenReturn(config);
        var task = new LlmConfiguration.Task();
        task.setEnableWorkflowRag(true);
        Map<String, Object> rendered = Map.of("snippets", Map.of("tone", "kind"));

        provider.retrieveContext(memory, task, "apples", rendered);

        verify(provider.approvals).approvedBy(eq(ALPHA_ID), eq("alice"), eq("agent-iso"), eq(1), same(rendered));
    }

    @Test
    @DisplayName("nor when the approvals cannot be read, nor without them")
    void unreadableApprovalStoreWithholds() throws Exception {
        RagConfiguration config = alices();
        when(provider.approvals.approvedBy(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("down"));
        withheld(config);
        provider.approvals = null;
        withheld(config);
        verify(embeddingStoreFactory, never()).getOrCreate(anyString(), any(), any());
    }

    @Test
    @DisplayName("a knowledge base named by the task needs the approval too")
    void explicitReferenceNeedsTheApprovalToo() throws Exception {
        RagConfiguration config = alices();
        when(provider.approvals.approvedBy(eq(ALPHA_ID), eq("alice"), eq("agent-iso"), eq(1), any())).thenReturn(List.of());
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class))).thenReturn(config);
        var reference = new LlmConfiguration.KnowledgeBaseReference();
        reference.setName("alpha");
        var task = new LlmConfiguration.Task();
        task.setKnowledgeBases(List.of(reference));

        String context = provider.retrieveContext(memory, task, "apples");

        assertFalse(context.contains("NOTES"), context);
    }

    @Test
    @DisplayName("a knowledge base for every user of its agents asks nobody")
    void ordinaryKnowledgeBasesNeedNoApproval() throws Exception {
        provider.approvals = mock(KnowledgeBaseApprovals.class);
        assertTrue(retrieve(alpha(null)).contains("ALPHA-LEGIT"));
        verifyNoInteractions(provider.approvals);
    }

    @Test
    @DisplayName("and nobody else: another user, an unverified name, no owner, an unknown audience")
    void othersAreNot() throws Exception {
        RagConfiguration config = alices();
        when(memory.getUserId()).thenReturn("bob");
        withheld(config);
        when(memory.getUserId()).thenReturn("alice");
        when(memory.getResolutionProvenance()).thenReturn(null);
        withheld(config);
        when(memory.getResolutionProvenance()).thenReturn(ResolutionPrincipal.Provenance.VERIFIED);
        config.setOwner(null);
        withheld(config);
        config.setOwner("bob");
        config.setAudience("SOMETHING_NEW");
        withheld(config);
    }

    @ParameterizedTest
    @ValueSource(strings = {"context:groupId", "context:groupConversationId", "context:originGroupConversationId", "context:delegationDepth",
            "context:openedByAgent"})
    @DisplayName("nor its owner where others read the answer: in a group discussion, or for another agent")
    void ownerInCompanyIsNot(String marker) throws Exception {
        RagConfiguration config = alices();
        IData<Object> data = new Data<>(marker, new Context(Context.ContextType.string, "1"));
        when(memory.getCurrentStep().getData(marker)).thenReturn(data);
        withheld(config);

        // Carried by an earlier step only: a later turn without the marker.
        when(memory.getCurrentStep().getData(marker)).thenReturn(null);
        var steps = mock(IConversationMemory.IConversationStepStack.class);
        when(memory.getAllSteps()).thenReturn(steps);
        when(steps.getExactDataPerStep(marker)).thenReturn(List.of(data));
        withheld(config);
    }
}
