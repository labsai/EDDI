/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DeployedConfigurationsTest {

    private static final String WORKFLOW = "68a1b2c3d4e5f60718293a4c";
    private static final URI LLM = URI.create("eddi://ai.labs.llm/llmstore/llms/68a1b2c3d4e5f60718293a4d?version=1");
    private static final URI OLD = URI.create("eddi://ai.labs.apicalls/apicallstore/apicalls/68a1b2c3d4e5f60718293a4b?version=3");

    private final IDeploymentStore deployments = mock(IDeploymentStore.class);
    private final IAgentFactory running = mock(IAgentFactory.class);
    private final IAgentStore agents = mock(IAgentStore.class);
    private final IWorkflowStore workflows = mock(IWorkflowStore.class);
    private final DeployedConfigurations deployed = new DeployedConfigurations(deployments, running, agents, workflows);

    @BeforeEach
    void setUp() throws Exception {
        when(running.getAllDeployedAgents(any())).thenReturn(List.of());
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW + "?version=2")));
        when(agents.read("agent-a", 7)).thenReturn(agent);
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step("eddi://ai.labs.llm/llmstore/llms/68a1b2c3d4e5f60718293a4d?version=1"),
                step("eddi://ai.labs.output/outputstore/outputsets/68a1b2c3d4e5f60718293a4e?version=1"), step(" " + OLD)));
        when(workflows.read(WORKFLOW, 2)).thenReturn(workflow);
    }

    private static WorkflowConfiguration.WorkflowStep step(String uri) {
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setConfig(new HashMap<>(Map.of("uri", uri)));
        return step;
    }

    @Test
    @DisplayName("the version the deployed agent pins, from the records and from the running agents, each once")
    void pinnedVersion() throws Exception {
        var record = new DeploymentInfo();
        record.setAgentId("agent-a");
        record.setAgentVersion(7);
        when(deployments.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(record));
        assertEquals(new DeployedConfigurations.Found(List.of(LLM, OLD), true), deployed.find());

        when(deployments.readDeploymentInfos(any())).thenReturn(List.of());
        var agent = mock(IAgent.class);
        when(agent.getAgentId()).thenReturn("agent-a");
        when(agent.getAgentVersion()).thenReturn(7);
        when(running.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(List.of(agent));
        assertEquals(List.of(LLM, OLD), deployed.find().resources());
    }

    @Test
    @DisplayName("what cannot be read makes the answer incomplete and does not stop it")
    void incomplete() throws Exception {
        when(deployments.readDeploymentInfos(any())).thenThrow(new IllegalStateException("down"));
        var found = deployed.find();
        assertTrue(found.resources().isEmpty());
        assertFalse(found.complete());
    }
}
