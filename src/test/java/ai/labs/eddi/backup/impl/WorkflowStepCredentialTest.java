/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.backup.IResourceSource;
import ai.labs.eddi.backup.IResourceSource.AgentSourceData;
import ai.labs.eddi.backup.IResourceSource.SnippetSourceData;
import ai.labs.eddi.backup.IResourceSource.WorkflowSourceData;
import ai.labs.eddi.backup.model.ImportPreview.DiffAction;
import ai.labs.eddi.backup.model.ImportPreview.ResourceDiff;
import ai.labs.eddi.backup.model.UpgradeResult;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.rest.RestWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.runtime.client.configuration.ResourceClientLibrary;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Preview and upgrade of a workflow whose parser step holds a credential of its
 * own, run by an editor against the real workflow store endpoint. The source is
 * what an export carries: the real scrubber has been over it.
 */
class WorkflowStepCredentialTest {

    private static final String TARGET_AGENT = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String TARGET_WF = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String TARGET_WF2 = "cccccccccccccccccccccccc";
    private static final String KEY = "sk-target-plaintext-key-0001";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final IRestAgentStore agentStore = mock(IRestAgentStore.class);
    private final IDocumentDescriptorStore descriptorStore = mock(IDocumentDescriptorStore.class);
    private final IWorkflowStore workflowStore = mock(IWorkflowStore.class);
    private StructuralMatcher matcher;
    private UpgradeExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        var editor = mock(ResourceAccessGuard.class);
        when(editor.isAdmin()).thenReturn(false);
        var restWorkflowStore = new RestWorkflowStore(workflowStore, mock(ResourceClientLibrary.class), descriptorStore,
                mock(IJsonSchemaCreator.class), editor);
        var snippetStore = mock(IRestPromptSnippetStore.class);
        var json = new JacksonJsonSerialization();
        matcher = new StructuralMatcher(agentStore, descriptorStore, snippetStore, restWorkflowStore, mock(IRestInterfaceFactory.class), json);
        executor = new UpgradeExecutor(agentStore, restWorkflowStore, snippetStore, json, matcher, descriptorStore, mock(BackupMetrics.class),
                editor);

        when(descriptorStore.readCurrentDescriptor(anyString())).thenAnswer(inv -> descriptor(inv.getArgument(0), 1, null));
        when(descriptorStore.readDescriptor(anyString(), anyInt()))
                .thenAnswer(inv -> descriptor(inv.getArgument(0), inv.getArgument(1), null));
        when(descriptorStore.readDescriptor(eq(TARGET_AGENT), isNull())).thenReturn(descriptor(TARGET_AGENT, 1, null));
        when(agentStore.updateAgent(anyString(), anyInt(), any(), any(Boolean.class))).thenReturn(Response.ok().build());
        targetAgentHas(TARGET_WF);
    }

    @Test
    @DisplayName("a difference only in the credential is no change: the preview says SKIP and the upgrade writes nothing")
    void onlyTheCredentialDiffers() throws Exception {
        stored(TARGET_WF, 1, workflow(parser(KEY, "hello")));
        for (String sourceKey : List.of("sk-source-plaintext-key-9999", "${vault:other}")) {
            IResourceSource source = exported(workflow(parser(sourceKey, "hello")));

            ResourceDiff row = workflowRow(source, 0);
            assertEquals(DiffAction.SKIP, row.action(), row.sourceContent());
            assertEquals(List.of(), executor.executeUpgrade(source, TARGET_AGENT, null, null).failures());
        }
        verify(workflowStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("a vault reference of the source replaces a placeholder left here, and the preview says so")
    void vaultReferenceReplacesAPlaceholder() throws Exception {
        stored(TARGET_WF, 1, workflow(parser(SecretScrubber.REDACTED, "hello")));
        IResourceSource source = exported(workflow(parser("${vault:openai-key}", "hello")));

        ResourceDiff row = workflowRow(source, 0);
        assertEquals(DiffAction.UPDATE, row.action());
        assertTrue(row.sourceContent().contains("${vault:openai-key}"), row.sourceContent());
        UpgradeResult result = executor.executeUpgrade(source, TARGET_AGENT, null, null);

        assertEquals(List.of(), result.failures());
        assertEquals(List.of(), result.warnings());
        assertEquals("${vault:openai-key}", keyOf(lastWritten(TARGET_WF), 0));
    }

    @Test
    @DisplayName("a real change of the steps is written with the target's own credential, as the preview shows it")
    void changedStepsKeepTheCredential() throws Exception {
        stored(TARGET_WF, 1, workflow(parser(KEY, "hello")));
        for (String sourceKey : List.of("sk-source-plaintext-key-9999", "${vault:other}")) {
            targetAgentHas(TARGET_WF);
            IResourceSource source = exported(workflow(parser(sourceKey, "good morning"), step("eddi://ai.labs.templating", Map.of())));

            ResourceDiff row = workflowRow(source, 0);
            assertEquals(DiffAction.UPDATE, row.action());
            UpgradeResult result = executor.executeUpgrade(source, TARGET_AGENT, null, null);

            assertEquals(List.of(), result.failures());
            assertEquals(List.of(), result.warnings());
            WorkflowConfiguration written = lastWritten(TARGET_WF);
            assertEquals(KEY, keyOf(written, 0));
            assertEquals(2, written.getWorkflowSteps().size());
            assertTrue(MAPPER.writeValueAsString(written).contains("good morning"));
            assertEquals(MAPPER.readTree(row.sourceContent()), MAPPER.readTree(MAPPER.writeValueAsString(written)));
        }
    }

    @Test
    @DisplayName("the preview an editor gets shows neither side's credential")
    void previewHidesTheCredential() throws Exception {
        stored(TARGET_WF, 1, workflow(parser(KEY, "hello")));

        var preview = matcher.buildPreview(exported(workflow(parser("sk-source-plaintext-key-9999", "good morning"))), TARGET_AGENT, true);

        assertTrue(preview.resources().stream().anyMatch(row -> row.sourceContent() != null && row.sourceContent().contains(KEY)),
                "what would be written holds the target's own credential");
        assertFalse(MAPPER.writeValueAsString(PreviewRedaction.forNonAdmin(preview).resources()).contains(KEY));
    }

    @Test
    @DisplayName("a credential the target has no value for is written as the placeholder, and a warning names the step")
    void leftoverPlaceholderNamesTheStep() throws Exception {
        stored(TARGET_WF, 1, workflow(step("eddi://ai.labs.templating", Map.of())));

        UpgradeResult result = executor.executeUpgrade(
                exported(workflow(step("eddi://ai.labs.templating", Map.of()), parser("sk-source-plaintext-key-9999", "hello"))),
                TARGET_AGENT, null, null);

        assertEquals(SecretScrubber.REDACTED, keyOf(lastWritten(TARGET_WF), 1));
        assertTrue(result.warnings().stream()
                .anyMatch(warning -> warning.contains("apiKey (step 2, eddi://ai.labs.parser)")), result.warnings().toString());
    }

    @Test
    @DisplayName("a hidden credential of the source is refused only where this instance has no value of its own")
    void hiddenCredentialOfTheSource() throws Exception {
        stored(TARGET_WF, 1, workflow(parser(KEY, "hello")));

        UpgradeResult kept = executor.executeUpgrade(source(workflow(parser(ConfigSecretRedactor.REDACTED, "good morning"))), TARGET_AGENT, null,
                null);
        assertEquals(List.of(), kept.failures());
        assertEquals(KEY, keyOf(lastWritten(TARGET_WF), 0));

        targetAgentHas(TARGET_WF);
        UpgradeResult refused = executor.executeUpgrade(
                source(workflow(parser(KEY, "hello"), parser(ConfigSecretRedactor.REDACTED, "good evening"))), TARGET_AGENT, null, null);
        assertEquals(1, refused.failures().size());
        assertTrue(refused.failures().getFirst().toString().contains("apiKey (step 2, eddi://ai.labs.parser)"), refused.failures().toString());
    }

    @Test
    @DisplayName("a workflow the source names at two positions keeps each target workflow's own credential")
    void sharedSourceWorkflow() throws Exception {
        targetAgentHas(TARGET_WF, TARGET_WF2);
        stored(TARGET_WF, 1, workflow(parser(KEY, "hello")));
        stored(TARGET_WF2, 1, workflow(parser("${vault:second}", "hello")));
        WorkflowConfiguration shared = scrubbed(workflow(parser("sk-source-plaintext-key-9999", "good morning")));

        executor.executeUpgrade(source(shared, shared), TARGET_AGENT, null, null);

        assertEquals(KEY, keyOf(lastWritten(TARGET_WF), 0));
        assertEquals("${vault:second}", keyOf(lastWritten(TARGET_WF2), 0));
        assertEquals(SecretScrubber.REDACTED, keyOf(shared, 0), "the source's document is left as it is");
    }

    @Test
    @DisplayName("setting the credential here after a sync is no local change; another edit is")
    void credentialSetHereIsNoConflict() throws Exception {
        when(descriptorStore.readDescriptor(TARGET_WF, 2)).thenReturn(descriptor(TARGET_WF, 2, 1));
        when(descriptorStore.readCurrentDescriptor(TARGET_WF)).thenReturn(descriptor(TARGET_WF, 2, 1));
        when(agentStore.readAgent(TARGET_AGENT, 1)).thenReturn(agent(uri(TARGET_WF, 2)));
        // Two steps of the type, so that the synced version's are told apart, too.
        stored(TARGET_WF, 1, workflow(parser(SecretScrubber.REDACTED, "hello"), parser("${vault:b}", "bye")));
        IResourceSource source = exported(workflow(parser("sk-source-plaintext-key-9999", "good morning"), parser("${vault:b}", "bye")));

        stored(TARGET_WF, 2, workflow(parser(KEY, "hello"), parser("${vault:b}", "bye")));
        assertEquals(DiffAction.UPDATE, workflowRow(source, 0).action());

        stored(TARGET_WF, 2, workflow(parser(KEY, "hi"), parser("${vault:b}", "bye")));
        assertEquals(DiffAction.CONFLICT, workflowRow(source, 0).action());
    }

    // ==================== Fixtures ====================

    private static WorkflowConfiguration.WorkflowStep parser(String apiKey, String example) {
        return step("eddi://ai.labs.parser", Map.of("semanticFallback", Map.of(
                "embeddingProvider", "openai",
                "embeddingParameters", Map.of("apiKey", apiKey, "model", "text-embedding-3-small"),
                "examples", List.of(Map.of("text", example, "expressions", "greeting(hello)")))));
    }

    private static WorkflowConfiguration.WorkflowStep step(String type, Map<String, Object> config) {
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create(type));
        step.setConfig(config);
        return step;
    }

    private static WorkflowConfiguration workflow(WorkflowConfiguration.WorkflowStep... steps) {
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(steps));
        return workflow;
    }

    private static WorkflowConfiguration scrubbed(WorkflowConfiguration workflow) throws IOException {
        return MAPPER.readValue(new SecretScrubber(MAPPER).scrubJson(MAPPER.writeValueAsString(workflow)), WorkflowConfiguration.class);
    }

    private static IResourceSource exported(WorkflowConfiguration workflow) throws IOException {
        return source(scrubbed(workflow));
    }

    private static IResourceSource source(WorkflowConfiguration... workflows) {
        List<WorkflowSourceData> data = new ArrayList<>();
        for (int i = 0; i < workflows.length; i++) {
            data.add(new WorkflowSourceData("src-wf", "Workflow", i, workflows[i], Map.of()));
        }
        AgentConfiguration agent = agent(data.stream().map(wf -> uri("dddddddddddddddddddddddd", 1)).toArray(URI[]::new));
        return new IResourceSource() {
            @Override
            public AgentSourceData readAgent() {
                return new AgentSourceData("src-agent", "Agent", agent);
            }

            @Override
            public List<WorkflowSourceData> readWorkflows() {
                return data;
            }

            @Override
            public List<SnippetSourceData> readSnippets() {
                return List.of();
            }
        };
    }

    private ResourceDiff workflowRow(IResourceSource source, int position) {
        return matcher.buildPreview(source, TARGET_AGENT, true).resources().stream()
                .filter(row -> "workflow".equals(row.resourceType()) && row.workflowIndex() == position).findFirst().orElseThrow();
    }

    private WorkflowConfiguration lastWritten(String workflowId) throws Exception {
        var written = ArgumentCaptor.forClass(WorkflowConfiguration.class);
        verify(workflowStore, atLeastOnce()).update(eq(workflowId), eq(1), written.capture());
        return written.getValue();
    }

    private static Object keyOf(WorkflowConfiguration workflow, int step) {
        return MAPPER.valueToTree(workflow).at("/workflowSteps/" + step + "/config/semanticFallback/embeddingParameters/apiKey").asText();
    }

    private void stored(String id, int version, WorkflowConfiguration workflow) throws Exception {
        doReturn(workflow).when(workflowStore).read(id, version);
        doReturn(version + 1).when(workflowStore).update(eq(id), eq(version), any());
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(id);
        when(current.getVersion()).thenReturn(version);
        doReturn(current).when(workflowStore).getCurrentResourceId(id);
    }

    private void targetAgentHas(String... workflowIds) {
        when(agentStore.readAgent(TARGET_AGENT, 1)).thenReturn(agent(List.of(workflowIds).stream().map(id -> uri(id, 1)).toArray(URI[]::new)));
    }

    private static AgentConfiguration agent(URI... workflows) {
        var agent = new AgentConfiguration();
        agent.setWorkflows(new ArrayList<>(List.of(workflows)));
        return agent;
    }

    private static URI uri(String workflowId, int version) {
        return URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + workflowId + "?version=" + version);
    }

    private static DocumentDescriptor descriptor(String id, int version, Integer syncedVersion) {
        var descriptor = new DocumentDescriptor();
        descriptor.setName(id);
        descriptor.setResource(TARGET_AGENT.equals(id)
                ? URI.create("eddi://ai.labs.agent/agentstore/agents/" + id + "?version=" + version)
                : uri(id, version));
        descriptor.setSyncedVersion(syncedVersion);
        return descriptor;
    }

    private static final class JacksonJsonSerialization implements IJsonSerialization {
        @Override
        public String serialize(Object model) throws IOException {
            return MAPPER.writeValueAsString(model);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T deserialize(String json) throws IOException {
            return (T) MAPPER.readValue(json, Object.class);
        }

        @Override
        public <T> T deserialize(String json, Class<T> type) throws IOException {
            return MAPPER.readValue(json, type);
        }
    }
}
