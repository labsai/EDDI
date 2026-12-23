/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link DocumentUploadPolicy} — whether an upload asks for processing: only
 * when an LLM task of the agent has the document tools and
 * {@code large.processOnUpload}.
 */
class DocumentUploadPolicyTest {

    private static final URI LLM = URI.create("eddi://ai.labs.llm/llmstore/llms/aaaaaaaaaaaaaaaaaaaaaaaa?version=1");

    private IAgentStore agentStore;
    private IWorkflowStore workflowStore;
    private IResourceClientLibrary resources;
    private DocumentUploadPolicy policy;

    @BeforeEach
    void setUp() throws Exception {
        WorkflowTraversal.clearCache();
        agentStore = mock(IAgentStore.class);
        workflowStore = mock(IWorkflowStore.class);
        resources = mock(IResourceClientLibrary.class);
        policy = new DocumentUploadPolicy(agentStore, workflowStore, resources, DocumentSettings.none());

        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/bbbbbbbbbbbbbbbbbbbbbbbb?version=1")));
        when(agentStore.read("cccccccccccccccccccccccc", 1)).thenReturn(agent);
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.llm"));
        step.setConfig(Map.of("uri", LLM.toString()));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(new ArrayList<>(List.of(step)));
        when(workflowStore.read("bbbbbbbbbbbbbbbbbbbbbbbb", 1)).thenReturn(workflow);
    }

    @AfterEach
    void tearDown() {
        WorkflowTraversal.clearCache();
    }

    private static LlmConfiguration.Task task(String structure, Boolean processOnUpload) {
        var task = new LlmConfiguration.Task();
        task.setParameters(Map.of());
        if (structure != null || processOnUpload != null) {
            var documents = new DocumentsConfig();
            documents.setStructure(structure);
            if (processOnUpload != null) {
                var large = new DocumentsConfig.Large();
                large.setProcessOnUpload(processOnUpload);
                documents.setLarge(large);
            }
            task.setDocuments(documents);
        }
        return task;
    }

    private void tasks(LlmConfiguration.Task... tasks) throws Exception {
        when(resources.getResource(eq(LLM), eq(LlmConfiguration.class))).thenReturn(new LlmConfiguration(List.of(tasks)));
    }

    private boolean ask() {
        return policy.processOnUpload("cccccccccccccccccccccccc", 1);
    }

    @Test
    void aTaskWithoutADocumentsBlockDoesNotAsk() throws Exception {
        tasks(task(null, null));
        assertFalse(ask());
    }

    @Test
    void theFlagWithoutTheDocumentToolsDoesNotAsk() throws Exception {
        tasks(task("OFF", true));
        assertFalse(ask());
    }

    @Test
    void theDocumentToolsWithoutTheFlagDoNotAsk() throws Exception {
        tasks(task("ON_DEMAND", false));
        assertFalse(ask());
    }

    @Test
    void oneQualifyingTaskOfTwoAsks() throws Exception {
        tasks(task(null, null), task("ON_DEMAND", true));
        assertTrue(ask());
    }

    @Test
    void anUnreadableConfigurationDoesNotAsk() throws Exception {
        when(resources.getResource(eq(LLM), eq(LlmConfiguration.class))).thenThrow(new ServiceException("store down"));
        assertFalse(ask());
    }

    @Test
    void noAgentDoesNotAsk() {
        assertFalse(policy.processOnUpload(null, 1));
        assertFalse(policy.processOnUpload("cccccccccccccccccccccccc", null));
        assertFalse(policy.processOnUpload("dddddddddddddddddddddddd", 1), "an agent that cannot be read");
    }
}
