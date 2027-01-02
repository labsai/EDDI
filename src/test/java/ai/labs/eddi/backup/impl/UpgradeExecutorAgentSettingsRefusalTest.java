/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.backup.IResourceSource;
import ai.labs.eddi.backup.IResourceSource.AgentSourceData;
import ai.labs.eddi.backup.IResourceSource.ExtensionSourceData;
import ai.labs.eddi.backup.IResourceSource.WorkflowSourceData;
import ai.labs.eddi.backup.model.ImportPreview;
import ai.labs.eddi.backup.model.ImportPreview.DiffAction;
import ai.labs.eddi.backup.model.ImportPreview.ResourceDiff;
import ai.labs.eddi.backup.model.UpgradeResult;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.rest.RestAgentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.StoredCredentialGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Agent settings an upgrade would adopt and the caller may not author: refused
 * with the 403 the authoring policy and the agent store throw
 * ({@link ForbiddenException}, JAX-RS), before anything is written where the
 * check can run up front; at the agent write otherwise, where the refusal is
 * reported in the result.
 */
@DisplayName("UpgradeExecutor — refused agent settings")
class UpgradeExecutorAgentSettingsRefusalTest {

    private static final String AGENT_ID = "aabbccddeeff112233445566";
    private static final String WF2_ID = "bbccddeeff112233445566ab";

    private IRestAgentStore agentStore;
    private IDocumentDescriptorStore descriptorStore;
    private StructuralMatcher structuralMatcher;
    private IJsonSerialization jsonSerialization;
    private LlmProviderAuthorPolicy policy;
    private UpgradeExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IRestAgentStore.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        structuralMatcher = mock(StructuralMatcher.class);
        jsonSerialization = mock(IJsonSerialization.class);
        policy = mock(LlmProviderAuthorPolicy.class);
        executor = new UpgradeExecutor(agentStore, mock(IRestWorkflowStore.class), mock(IRestPromptSnippetStore.class), jsonSerialization,
                structuralMatcher, descriptorStore, mock(BackupMetrics.class), mock(ResourceAccessGuard.class));
        executor.useLlmProviderAuthorPolicy(policy);
        lenient().when(descriptorStore.readDescriptor(anyString(), anyInt()))
                .thenAnswer(invocation -> descriptorAt(invocation.getArgument(0), invocation.getArgument(1)));
        lenient().when(descriptorStore.readCurrentDescriptor(AGENT_ID)).thenReturn(descriptorAt(AGENT_ID, 1));
    }

    @Test
    @DisplayName("refused by the policy up front: 403, and no workflow, extension or descriptor is created")
    void refusedAgentSettingsLeaveNoOrphans() throws Exception {
        when(jsonSerialization.deserialize(eq("{\"rag\":1}"), eq(RagConfiguration.class))).thenReturn(new RagConfiguration());
        var restricted = new AgentConfiguration();
        when(jsonSerialization.deserialize(eq("{\"restricted\":1}"), eq(AgentConfiguration.class))).thenReturn(restricted);
        doThrow(forbidden()).when(policy).requireMayAuthor(same(restricted), any(), eq("agent"));
        var ragStore = mock(IRagStore.class);
        lenient().when(ragStore.create(any())).thenReturn(resourceIdAt("ff112233445566aabbccddee", 1));
        var wfStore = mock(IWorkflowStore.class);
        lenient().when(wfStore.create(any())).thenReturn(resourceIdAt(WF2_ID, 1));
        givenAgent();
        // The agent store refuses the write the same way, as RestAgentStore does.
        lenient().when(agentStore.updateAgent(eq(AGENT_ID), eq(1), any(), any())).thenThrow(forbidden());

        // A new workflow, and agent settings the caller may not author.
        var source = newWorkflowWithRag();
        givenPreview(List.of(agentUpdate(),
                new ResourceDiff("src-wf", "workflow", "WF", DiffAction.CREATE, null, null, null, null, null, 0),
                new ResourceDiff("src-rag", "rag", "KB", DiffAction.CREATE, null, null, null, null, null, 0)));

        assertThrows(ForbiddenException.class, () -> withStoresInCdi(Map.of(IRagStore.class, ragStore, IWorkflowStore.class, wfStore),
                () -> executor.executeUpgrade(source, AGENT_ID, null, null)));

        verify(ragStore, never()).create(any());
        verify(wfStore, never()).create(any());
        verify(descriptorStore, never()).createDescriptor(anyString(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("refused only by the agent store (the up-front read failed): reported as the agent's failure, not a 500")
    void agentStoreRefusalIsReported() throws Exception {
        var settings = new AgentConfiguration();
        when(jsonSerialization.deserialize(eq("{\"restricted\":1}"), eq(AgentConfiguration.class))).thenReturn(settings);
        var agentConfig = new AgentConfiguration();
        agentConfig.setWorkflows(new ArrayList<>());
        // The preflight's read fails, so the check is left to the agent write; the
        // write's own read succeeds.
        when(agentStore.readAgent(AGENT_ID, 1)).thenThrow(new IllegalStateException("store blip")).thenReturn(agentConfig);
        var refusal = forbidden();
        when(agentStore.updateAgent(eq(AGENT_ID), eq(1), any(), any())).thenThrow(refusal);
        var source = source(List.of());
        givenPreview(List.of(agentUpdate()));

        // As every refused agent write since main's refusedAgentWrite: the workflows
        // and
        // extensions written by then are listed as not deployed, the run is not
        // aborted.
        UpgradeResult result = withStoresInCdi(Map.of(), () -> executor.executeUpgrade(source, AGENT_ID, null, null));

        assertTrue(result.failures().stream().anyMatch(f -> "agent".equals(f.resourceType()) && f.reason().contains("refused")),
                "a refused agent write must be reported, got: " + result.failures());
        verify(agentStore).updateAgent(eq(AGENT_ID), eq(1), any(), any());
    }

    @Test
    @DisplayName("the preflight compares against the stored agent unredacted, as the agent store's own check does")
    void preflightReadsTheStoredAgentUnredacted() throws Exception {
        RestAgentStore restAgentStore = mock(RestAgentStore.class);
        executor = new UpgradeExecutor(restAgentStore, mock(IRestWorkflowStore.class), mock(IRestPromptSnippetStore.class), jsonSerialization,
                structuralMatcher, descriptorStore, mock(BackupMetrics.class), mock(ResourceAccessGuard.class));
        executor.useLlmProviderAuthorPolicy(policy);
        var settings = new AgentConfiguration();
        when(jsonSerialization.deserialize(eq("{\"restricted\":1}"), eq(AgentConfiguration.class))).thenReturn(settings);
        // What an editor reads (credentials replaced by the marker) and what is stored.
        var redacted = new AgentConfiguration();
        var stored = new AgentConfiguration();
        lenient().when(restAgentStore.readAgent(AGENT_ID, 1)).thenReturn(redacted);
        when(restAgentStore.readUnredacted(AGENT_ID, 1)).thenReturn(stored);
        doThrow(forbidden()).when(policy).requireMayAuthor(any(), any(), eq("agent"));
        givenPreview(List.of(agentUpdate()));
        var source = source(List.of());

        assertThrows(ForbiddenException.class, () -> withStoresInCdi(Map.of(), () -> executor.executeUpgrade(source, AGENT_ID, null, null)));

        verify(policy).requireMayAuthor(same(settings), same(stored), eq("agent"));
    }

    @Test
    @DisplayName("a target the preflight cannot read is checked with no carry-over, so a refusal still comes before any write")
    void unreadableTargetIsCheckedWithoutCarryOver() throws Exception {
        var settings = new AgentConfiguration();
        when(jsonSerialization.deserialize(eq("{\"restricted\":1}"), eq(AgentConfiguration.class))).thenReturn(settings);
        when(agentStore.readAgent(AGENT_ID, 1)).thenThrow(new IllegalStateException("store blip"));
        doThrow(forbidden()).when(policy).requireMayAuthor(same(settings), isNull(), eq("agent"));
        var ragStore = writableRagStore();
        var wfStore = writableWorkflowStore();
        givenPreview(withNewWorkflowAndRag(agentUpdate()));
        // A workflow and a knowledge base the executor could write, so a preflight run
        // after the dependency writes would show here.
        var source = newWorkflowWithRag();

        assertThrows(ForbiddenException.class, () -> withStoresInCdi(Map.of(IRagStore.class, ragStore, IWorkflowStore.class, wfStore),
                () -> executor.executeUpgrade(source, AGENT_ID, null, null)));

        verify(ragStore, never()).create(any());
        verify(wfStore, never()).create(any());
        verify(agentStore, never()).updateAgent(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("an agent saved after the preview compared against it: 409 before anything is written, and no carry-over check")
    void stalePreviewIsRefusedBeforeAnyWrite() throws Exception {
        var settings = new AgentConfiguration();
        lenient().when(jsonSerialization.deserialize(eq("{\"restricted\":1}"), eq(AgentConfiguration.class))).thenReturn(settings);
        // The preview compared against v1; an administrator has saved v2 since.
        when(descriptorStore.readCurrentDescriptor(AGENT_ID)).thenReturn(descriptorAt(AGENT_ID, 2));
        var ragStore = writableRagStore();
        var wfStore = writableWorkflowStore();
        givenPreview(withNewWorkflowAndRag(agentUpdate()));
        var source = newWorkflowWithRag();

        var refused = assertThrows(ClientErrorException.class, () -> withStoresInCdi(
                Map.of(IRagStore.class, ragStore, IWorkflowStore.class, wfStore), () -> executor.executeUpgrade(source, AGENT_ID, null, null)));

        assertEquals(Response.Status.CONFLICT.getStatusCode(), refused.getResponse().getStatus());
        verify(policy, never()).requireMayAuthor(any(AgentConfiguration.class), any(), anyString());
        verify(ragStore, never()).create(any());
        verify(wfStore, never()).create(any());
        verify(agentStore, never()).updateAgent(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("a knowledge base an upgrade creates does not store two sources under one redacted id")
    void createdKnowledgeBaseGetsSourceIds() throws Exception {
        var ragStore = writableRagStore();
        var config = new RagConfiguration();
        config.setSources(List.of(redactedSource("one"), redactedSource("two")));
        when(jsonSerialization.deserialize(eq("{\"rag\":1}"), eq(RagConfiguration.class))).thenReturn(config);
        givenAgent();
        when(agentStore.updateAgent(eq(AGENT_ID), eq(1), any(), any())).thenReturn(Response.ok().build());
        givenPreview(withNewWorkflowAndRag(agentUpdate()));
        var source = newWorkflowWithRag();

        try {
            withStoresInCdi(Map.of(IRagStore.class, ragStore, IWorkflowStore.class, writableWorkflowStore()),
                    () -> executor.executeUpgrade(source, AGENT_ID, null, null));
        } catch (RuntimeException e) {
            // What follows the create is not this test's subject.
        }

        verify(ragStore).create(config);
        assertFalse(config.getSources().get(0).getId().contains(SecretScrubber.REDACTED));
        assertNotEquals(config.getSources().get(0).getId(), config.getSources().get(1).getId());
    }

    @Test
    @DisplayName("a new workflow that would run another's stored credential is not created, nor are its extensions")
    void storedCredentialRuleAppliesToCreates() throws Exception {
        var ragStore = writableRagStore();
        var wfStore = writableWorkflowStore();
        givenAgent();
        when(jsonSerialization.deserialize(eq("{\"restricted\":1}"), eq(AgentConfiguration.class))).thenReturn(new AgentConfiguration());
        lenient().when(agentStore.updateAgent(eq(AGENT_ID), eq(1), any(), any())).thenReturn(Response.ok().build());
        givenPreview(withNewWorkflowAndRag(agentUpdate()));
        var source = newWorkflowWithRag();
        var guard = mock(StoredCredentialGuard.class);
        doThrow(forbidden()).when(guard)
                .requireMayReference(any(WorkflowConfiguration.class), isNull());
        executor.useStoredCredentialGuard(guard);

        UpgradeResult result = withStoresInCdi(Map.of(IRagStore.class, ragStore, IWorkflowStore.class, wfStore),
                () -> executor.executeUpgrade(source, AGENT_ID, null, null));

        assertTrue(result.failures().stream().anyMatch(f -> "workflow".equals(f.resourceType())), String.valueOf(result.failures()));
        verify(ragStore, never()).create(any());
        verify(wfStore, never()).create(any());
    }

    private static IngestionSource redactedSource(String name) {
        var source = new IngestionSource();
        source.setName(name);
        source.setId(SecretScrubber.REDACTED);
        return source;
    }

    // ==================== fixtures ====================

    /** The preview rows of {@link #newWorkflowWithRag()}'s two creates. */
    private static List<ResourceDiff> withNewWorkflowAndRag(ResourceDiff agentRow) {
        return List.of(agentRow, new ResourceDiff("src-wf", "workflow", "WF", DiffAction.CREATE, null, null, null, null, null, 0),
                new ResourceDiff("src-rag", "rag", "KB", DiffAction.CREATE, null, null, null, null, null, 0));
    }

    private IRagStore writableRagStore() throws Exception {
        lenient().when(jsonSerialization.deserialize(eq("{\"rag\":1}"), eq(RagConfiguration.class))).thenReturn(new RagConfiguration());
        var ragStore = mock(IRagStore.class);
        lenient().when(ragStore.create(any())).thenReturn(resourceIdAt("ff112233445566aabbccddee", 1));
        return ragStore;
    }

    private IWorkflowStore writableWorkflowStore() throws Exception {
        var wfStore = mock(IWorkflowStore.class);
        lenient().when(wfStore.create(any())).thenReturn(resourceIdAt(WF2_ID, 1));
        return wfStore;
    }

    private static ForbiddenException forbidden() {
        return new ForbiddenException("restricted setting", Response.status(Response.Status.FORBIDDEN).build());
    }

    private static ResourceDiff agentUpdate() {
        return new ResourceDiff("src-agent", "agent", "Agent", DiffAction.UPDATE, AGENT_ID, 1, "targetAgent", "{\"restricted\":1}", "{}", -1);
    }

    private void givenAgent() {
        var agentConfig = new AgentConfiguration();
        agentConfig.setWorkflows(new ArrayList<>());
        when(agentStore.readAgent(AGENT_ID, 1)).thenReturn(agentConfig);
    }

    private IResourceSource newWorkflowWithRag() throws Exception {
        WorkflowConfiguration config = ragWorkflow();
        String key = WorkflowExtensions.scan(config).getFirst().key();
        when(jsonSerialization.serialize(config)).thenReturn("wf-json");
        // A fresh copy per call, like the real deserializer: the executor edits the
        // copy.
        when(jsonSerialization.deserialize("wf-json", WorkflowConfiguration.class))
                .thenAnswer(inv -> new ObjectMapper().convertValue(config, WorkflowConfiguration.class));
        return source(List.of(new WorkflowSourceData("src-wf", "WF", 0, config,
                Map.of(key, new ExtensionSourceData("src-rag", "KB", "rag", "eddi://ai.labs.rag", "{\"rag\":1}")))));
    }

    private static WorkflowConfiguration ragWorkflow() {
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.rag"));
        step.setConfig(new LinkedHashMap<>(Map.of("uri", "eddi://ai.labs.rag/ragstore/rags/112233445566aabbccddeeff?version=1")));
        var config = new WorkflowConfiguration();
        config.setWorkflowSteps(new ArrayList<>(List.of(step)));
        return config;
    }

    private void givenPreview(List<ResourceDiff> diffs) {
        when(structuralMatcher.buildPreview(any(), eq(AGENT_ID), eq(true)))
                .thenReturn(new ImportPreview("src-agent", "Agent", AGENT_ID, "Agent", diffs));
    }

    private static IResourceSource source(List<WorkflowSourceData> workflows) {
        var source = mock(IResourceSource.class);
        var agentConfig = new AgentConfiguration();
        agentConfig.setWorkflows(new ArrayList<>());
        when(source.readAgent()).thenReturn(new AgentSourceData("src-agent", "Agent", agentConfig));
        when(source.readSnippets()).thenReturn(List.of());
        when(source.readWorkflows()).thenReturn(workflows);
        return source;
    }

    private static IResourceId resourceIdAt(String id, int version) {
        return new IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    private static DocumentDescriptor descriptorAt(String resourceId, Integer version) {
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + resourceId + "?version=" + version));
        return descriptor;
    }

    /**
     * Runs {@code action} with CDI answering the LLM REST store and the given
     * in-process stores.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> T withStoresInCdi(Map<Class<?>, Object> stores, Supplier<T> action) {
        MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
        try (cdiMock) {
            var cdiInstance = mock(CDI.class);
            cdiMock.when(CDI::current).thenReturn(cdiInstance);
            var llmInstance = (Instance) mock(Instance.class);
            when(cdiInstance.select(IRestLlmStore.class)).thenReturn(llmInstance);
            when(llmInstance.get()).thenReturn(mock(IRestLlmStore.class));
            for (Map.Entry<Class<?>, Object> store : stores.entrySet()) {
                var instance = (Instance) mock(Instance.class);
                when(cdiInstance.select(store.getKey())).thenReturn(instance);
                when(instance.get()).thenReturn(store.getValue());
            }
            return action.get();
        }
    }
}
