/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import ai.labs.eddi.backup.IResourceSource;
import ai.labs.eddi.backup.IResourceSource.AgentSourceData;
import ai.labs.eddi.backup.IResourceSource.ExtensionSourceData;
import ai.labs.eddi.backup.IResourceSource.WorkflowSourceData;
import ai.labs.eddi.backup.model.ImportPreview;
import ai.labs.eddi.backup.model.ImportPreview.DiffAction;
import ai.labs.eddi.backup.model.ImportPreview.ResourceDiff;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Runs the real {@link StructuralMatcher} against a workflow shaped the way
 * {@code AgentSetupService} writes one and the way the shipped reference config
 * looks — step {@code type} is the {@code eddi://} step-type URI and the
 * extension reference lives in {@code config.uri}.
 * <p>
 * Three independent breaks in the flagship sync capability met here:
 * <ul>
 * <li>the URI was read from {@code step.getExtensions()}, which no real
 * workflow populates, so the matcher saw zero target extensions;</li>
 * <li>source and target keyed their extension maps in two different namespaces,
 * so nothing could join even once the URI was found;</li>
 * <li>the {@link DiffAction} was decided from content the matcher had been told
 * not to load, so every matched resource compared equal and every sync silently
 * updated nothing.</li>
 * </ul>
 */
@DisplayName("StructuralMatcher — against a real-shaped workflow")
class StructuralMatcherRealWorkflowTest {

    private static final String TARGET_AGENT_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String TARGET_WF_ID = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String TARGET_LLM_ID = "cccccccccccccccccccccccc";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private IRestAgentStore agentStore;
    private IDocumentDescriptorStore documentDescriptorStore;
    private IRestWorkflowStore workflowStore;
    private IRestInterfaceFactory restInterfaceFactory;
    private IRestLlmStore llmStore;
    private StructuralMatcher matcher;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IRestAgentStore.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        IRestPromptSnippetStore snippetStore = mock(IRestPromptSnippetStore.class);
        workflowStore = mock(IRestWorkflowStore.class);
        restInterfaceFactory = mock(IRestInterfaceFactory.class);
        llmStore = mock(IRestLlmStore.class);

        matcher = new StructuralMatcher(agentStore, documentDescriptorStore, snippetStore,
                workflowStore, restInterfaceFactory, new JacksonJsonSerialization());

        // The matcher resolves the target's current version from its descriptor and
        // refuses to guess when it cannot — previewing version 1 of a target that
        // may be at any version is what showed operators pre-sync content labelled
        // "target". These fixtures are about matching, not versioning, so every
        // resource simply reports version 1.
        lenient().when(documentDescriptorStore.readCurrentDescriptor(anyString()))
                .thenAnswer(invocation -> descriptorAtVersionOne(invocation.getArgument(0)));

        doReturn(Collections.emptyList()).when(snippetStore).readSnippetDescriptors(anyString(), anyInt(), anyInt());
        doReturn(llmStore).when(restInterfaceFactory).get(IRestLlmStore.class);

        var agentConfig = new AgentConfiguration();
        agentConfig.setWorkflows(List.of(
                URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + TARGET_WF_ID + "?version=1")));
        doReturn(agentConfig).when(agentStore).readAgent(TARGET_AGENT_ID, 1);

        stubDescriptor(TARGET_AGENT_ID, "eddi://ai.labs.agent/agentstore/agents/" + TARGET_AGENT_ID + "?version=1");
        stubDescriptor(TARGET_WF_ID, "eddi://ai.labs.workflow/workflowstore/workflows/" + TARGET_WF_ID + "?version=1");

        doReturn(realShapedWorkflow()).when(workflowStore).readWorkflow(TARGET_WF_ID, 1);
    }

    @Test
    @DisplayName("target extensions are found and matched — not reported as CREATE")
    void matchesExtensionAgainstRealWorkflow() throws Exception {
        doReturn(llm("answer questions")).when(llmStore).readLlm(TARGET_LLM_ID, 1);

        ImportPreview preview = matcher.buildPreview(sourceWith(llmJson("answer questions")), TARGET_AGENT_ID, true);

        ResourceDiff llmDiff = diffOfType(preview, "langchain");
        // CREATE here meant executeUpgrade called createExtension for every
        // extension, duplicating the whole configuration tree on every sync.
        assertEquals(DiffAction.SKIP, llmDiff.action());
        assertEquals(TARGET_LLM_ID, llmDiff.targetId());
        assertEquals("type", llmDiff.matchStrategy());
    }

    /**
     * Each instance numbers its own compatibility generations, and the import
     * writes neither side's value. Compared as content it made an unchanged agent
     * UPDATE on every sync — a new agent version each time, and an undeclared one
     * is a breaking change, which cut the agent's running conversations off from
     * every later compatible version.
     */
    @Test
    @DisplayName("an agent that differs only in its compatibility generation SKIPs")
    void compatibilityGenerationIsNotContent() throws Exception {
        doReturn(llm("answer questions")).when(llmStore).readLlm(TARGET_LLM_ID, 1);
        doReturn(agentWith("support agent", 4)).when(agentStore).readAgent(TARGET_AGENT_ID, 1);

        ImportPreview preview = matcher.buildPreview(sourceWith(agentWith("support agent", 1), llmJson("answer questions")),
                TARGET_AGENT_ID, true);

        assertEquals(DiffAction.SKIP, diffOfType(preview, "agent").action());
    }

    /**
     * {@code callerTokenAuthor} records who saved a version on this instance; a
     * source document cannot speak for it and the import never writes it. Compared
     * as content, a source's mark against the target's made the agent and the
     * workflow UPDATE on every sync.
     */
    @Test
    @DisplayName("an agent and a workflow that differ only in the caller-token author mark SKIP")
    void callerTokenAuthorMarkIsNotContent() throws Exception {
        doReturn(llm("answer questions")).when(llmStore).readLlm(TARGET_LLM_ID, 1);
        AgentConfiguration targetAgent = agentWith("support agent", 4);
        targetAgent.setCallerTokenAuthor(false);
        doReturn(targetAgent).when(agentStore).readAgent(TARGET_AGENT_ID, 1);
        WorkflowConfiguration targetWorkflow = realShapedWorkflow();
        targetWorkflow.setCallerTokenAuthor(false);
        doReturn(targetWorkflow).when(workflowStore).readWorkflow(TARGET_WF_ID, 1);
        AgentConfiguration sourceAgent = agentWith("support agent", 4);
        sourceAgent.setCallerTokenAuthor(true);

        ImportPreview preview = matcher.buildPreview(sourceWith(sourceAgent, llmJson("answer questions")), TARGET_AGENT_ID, true);

        assertEquals(DiffAction.SKIP, diffOfType(preview, "agent").action());
        assertEquals(DiffAction.SKIP, diffOfType(preview, "workflow").action());
    }

    @Test
    @DisplayName("an agent that differs in content as well still UPDATEs")
    void realAgentChangeStillUpdates() throws Exception {
        doReturn(llm("answer questions")).when(llmStore).readLlm(TARGET_LLM_ID, 1);
        doReturn(agentWith("support agent", 4)).when(agentStore).readAgent(TARGET_AGENT_ID, 1);

        ImportPreview preview = matcher.buildPreview(sourceWith(agentWith("sales agent", 4), llmJson("answer questions")),
                TARGET_AGENT_ID, true);

        assertEquals(DiffAction.UPDATE, diffOfType(preview, "agent").action());
    }

    @Test
    @DisplayName("differing content is UPDATE even when the diff view is not requested")
    void decidesActionWithoutIncludeContent() throws Exception {
        doReturn(llm("answer questions")).when(llmStore).readLlm(TARGET_LLM_ID, 1);

        // includeContent=false is what UpgradeExecutor passed. Deciding the action
        // from content that was not loaded compared null against null, so every
        // matched resource was SKIP and a sync updated nothing while still bumping
        // the agent version and answering 201 CREATED.
        ImportPreview preview = matcher.buildPreview(sourceWith(llmJson("summarise tickets")), TARGET_AGENT_ID, false);

        ResourceDiff llmDiff = diffOfType(preview, "langchain");
        assertEquals(DiffAction.UPDATE, llmDiff.action());
        assertEquals(TARGET_LLM_ID, llmDiff.targetId());
        // includeContent still governs whether the JSON is returned for the UI.
        assertNull(llmDiff.sourceContent());
        assertNull(llmDiff.targetContent());
    }

    @Test
    @DisplayName("identical content differing only in whitespace and key order still SKIPs")
    void normalizesBeforeComparing() throws Exception {
        doReturn(llm("answer questions")).when(llmStore).readLlm(TARGET_LLM_ID, 1);

        // Source content is verbatim ZIP text or a verbatim HTTP body; target
        // content is a fresh serialization. Comparing them as strings made every
        // resource look modified, so SKIP effectively never fired.
        String reordered = prettyWithReversedKeys(llmJson("answer questions"));
        assertNotEquals(reordered, llmJson("answer questions"), "the fixture must actually differ as text");

        ImportPreview preview = matcher.buildPreview(sourceWith(reordered), TARGET_AGENT_ID, true);

        assertEquals(DiffAction.SKIP, diffOfType(preview, "langchain").action());
    }

    @Test
    @DisplayName("a target agent that does not exist is a 404, not a silent switch to create-everything")
    void missingTargetIsNotFound() throws Exception {
        // doThrow refuses a checked exception the method does not declare; the store
        // reaches this frame through SneakyThrow, so an answer is how it is simulated.
        doAnswer(inv -> {
            throw new IResourceStore.ResourceNotFoundException("no such agent");
        }).when(agentStore).readAgent(eq(TARGET_AGENT_ID), anyInt());

        var ex = assertThrows(NotFoundException.class,
                () -> matcher.buildPreview(sourceWith(llmJson("answer questions")), TARGET_AGENT_ID, true));
        assertTrue(ex.getMessage().contains(TARGET_AGENT_ID), ex.getMessage());
    }

    @Test
    @DisplayName("a target agent that cannot be read is a 5xx — a store outage is not 'not found'")
    void unreadableTargetIsServerError() throws Exception {
        doThrow(new RuntimeException("datastore down")).when(agentStore).readAgent(eq(TARGET_AGENT_ID), anyInt());

        // Reporting an outage as 404 sends the operator looking for an agent that is
        // there, and a client that reacts to 404 by creating the agent duplicates it.
        var ex = assertThrows(InternalServerErrorException.class,
                () -> matcher.buildPreview(sourceWith(llmJson("answer questions")), TARGET_AGENT_ID, true));
        assertTrue(ex.getMessage().contains(TARGET_AGENT_ID), ex.getMessage());
    }

    @Test
    @DisplayName("content differing only by an exported secret placeholder still SKIPs")
    void scrubbedSecretsDoNotCountAsAChange() throws Exception {
        // Everything in an export ZIP (and everything a remote instance hands out) has
        // been through the secret scrubber, so a config holding a credential arrives as
        // ${vault:REDACTED} while the target still carries the live value. Comparing
        // those raw made every agent WITH a credential compare unequal, so it could
        // never SKIP: a nightly sync that changed nothing still wrote the resource,
        // bumped its version, repointed the workflow and bumped the agent version.
        LlmConfiguration target = llm("answer questions");
        target.tasks().getFirst().setParameters(new LinkedHashMap<>(Map.of("apiKey", "sk-live-abc")));
        doReturn(target).when(llmStore).readLlm(TARGET_LLM_ID, 1);

        LlmConfiguration exported = llm("answer questions");
        exported.tasks().getFirst().setParameters(new LinkedHashMap<>(Map.of("apiKey", SecretScrubber.REDACTED)));
        String scrubbedSource = MAPPER.writeValueAsString(exported);
        assertTrue(scrubbedSource.contains(SecretScrubber.REDACTED), scrubbedSource);

        ImportPreview preview = matcher.buildPreview(sourceWith(scrubbedSource), TARGET_AGENT_ID, true);

        assertEquals(DiffAction.SKIP, diffOfType(preview, "langchain").action());
    }

    // ==================== Fixtures ====================

    /**
     * A workflow step in the shape AgentSetupService writes and the shipped
     * reference config uses: an {@code eddi://} step type and {@code config.uri}.
     */
    private static WorkflowConfiguration realShapedWorkflow() {
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.llm"));
        step.setConfig(new HashMap<>(Map.of("uri",
                "eddi://ai.labs.llm/llmstore/llms/" + TARGET_LLM_ID + "?version=1")));
        step.setExtensions(new HashMap<>());

        var config = new WorkflowConfiguration();
        config.setWorkflowSteps(new ArrayList<>(List.of(step)));
        return config;
    }

    /**
     * The source content an export or a remote read would carry: the same config
     * class serialized, not a hand-written subset.
     */
    private static String llmJson(String description) throws Exception {
        return MAPPER.writeValueAsString(llm(description));
    }

    /**
     * The same document rendered by a different producer — indented, and with every
     * object's keys in the opposite order.
     */
    private static String prettyWithReversedKeys(String json) throws Exception {
        Object tree = MAPPER.readValue(json, Object.class);
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(reverseKeys(tree));
    }

    private static Object reverseKeys(Object node) {
        if (node instanceof Map<?, ?> map) {
            List<?> keys = new ArrayList<>(map.keySet());
            Collections.reverse(keys);
            Map<String, Object> reversed = new LinkedHashMap<>();
            for (Object key : keys) {
                reversed.put(String.valueOf(key), reverseKeys(map.get(key)));
            }
            return reversed;
        }
        if (node instanceof List<?> list) {
            return list.stream().map(StructuralMatcherRealWorkflowTest::reverseKeys).toList();
        }
        return node;
    }

    private static LlmConfiguration llm(String description) {
        var task = new LlmConfiguration.Task();
        task.setId("main");
        task.setType("llm");
        task.setDescription(description);
        return new LlmConfiguration(new ArrayList<>(List.of(task)));
    }

    private IResourceSource sourceWith(String llmContentJson) {
        return sourceWith(new AgentConfiguration(), llmContentJson);
    }

    private static AgentConfiguration agentWith(String description, Integer compatibilityGeneration) {
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + TARGET_WF_ID + "?version=1")));
        agent.setDescription(description);
        agent.setCompatibilityGeneration(compatibilityGeneration);
        return agent;
    }

    private IResourceSource sourceWith(AgentConfiguration sourceAgent, String llmContentJson) {
        var sourceWfConfig = realShapedWorkflow();
        String extensionKey = WorkflowExtensions.scan(sourceWfConfig).getFirst().key();

        var extension = new ExtensionSourceData("src-llm", "GPT Config", "langchain",
                "eddi://ai.labs.llm", llmContentJson);
        var workflow = new WorkflowSourceData("src-wf", "Workflow", 0, sourceWfConfig,
                Map.of(extensionKey, extension));

        return new IResourceSource() {
            @Override
            public AgentSourceData readAgent() {
                return new AgentSourceData("src-agent", "Source Agent", sourceAgent);
            }

            @Override
            public List<WorkflowSourceData> readWorkflows() {
                return List.of(workflow);
            }

            @Override
            public List<SnippetSourceData> readSnippets() {
                return List.of();
            }
        };
    }

    private void stubDescriptor(String id, String resourceUri) throws Exception {
        var descriptor = new DocumentDescriptor();
        descriptor.setName("Target " + id);
        descriptor.setResource(URI.create(resourceUri));
        doReturn(descriptor).when(documentDescriptorStore).readDescriptor(eq(id), isNull());
    }

    private static ResourceDiff diffOfType(ImportPreview preview, String resourceType) {
        return preview.resources().stream()
                .filter(d -> resourceType.equals(d.resourceType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "no '" + resourceType + "' diff in preview: " + preview.resources()));
    }

    /** A real serializer — the comparison under test is about JSON, not mocks. */
    private static final class JacksonJsonSerialization implements IJsonSerialization {
        private final ObjectMapper mapper = MAPPER;

        @Override
        public String serialize(Object model) throws IOException {
            return mapper.writeValueAsString(model);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T deserialize(String json) throws IOException {
            return (T) mapper.readValue(json, Object.class);
        }

        @Override
        public <T> T deserialize(String json, Class<T> type) throws IOException {
            return mapper.readValue(json, type);
        }
    }

    /** A descriptor naming version 1 of {@code resourceId}. */
    private static DocumentDescriptor descriptorAtVersionOne(String resourceId) {
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + resourceId + "?version=1"));
        return descriptor;
    }
}
