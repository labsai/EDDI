/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.rest;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.hitl.model.HitlNotifyConfig;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.slack.SlackNotifyAccess;
import ai.labs.eddi.secrets.VaultGrantService;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@DisplayName("RestAgentStore — the Slack integration in hitlConfig.notify needs USE at save time")
class RestAgentStoreSlackNotifyTest {

    private IAgentStore agentStore;
    private SlackNotifyAccess access;
    private RestAgentStore sut;

    @BeforeEach
    void setUp() {
        agentStore = mock(IAgentStore.class);
        access = mock(SlackNotifyAccess.class);
        sut = new RestAgentStore(agentStore, mock(IRestWorkflowStore.class), mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(IScheduleStore.class), mock(CapabilityRegistryService.class), mock(IDeploymentStore.class), mock(ResourceAccessGuard.class),
                mock(AgentSigningService.class), mock(IAgentFactory.class), "default", mock(AgentCascadeService.class),
                mock(VaultGrantService.class));
        sut.slackNotifyAccess = access;
    }

    @Test
    @DisplayName("an integration the caller may not use is refused on create, and nothing is stored")
    void refusedOnCreate() throws Exception {
        var config = new AgentConfiguration();
        config.setWorkflows(new ArrayList<>());
        var notify = new HitlNotifyConfig();
        var slack = new HitlNotifyConfig.Slack();
        slack.setIntegration("someone-elses-slack");
        notify.setSlack(slack);
        var hitl = new AgentConfiguration.HitlConfig();
        hitl.setNotify(notify);
        config.setHitlConfig(hitl);
        doThrow(new ForbiddenException("Access denied")).when(access).requireUseAtSave(notify);

        assertThrows(ForbiddenException.class, () -> sut.createAgent(config));
        verify(agentStore, never()).create(any());
    }
}
