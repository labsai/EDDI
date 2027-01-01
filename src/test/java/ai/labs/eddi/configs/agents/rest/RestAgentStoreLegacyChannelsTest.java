/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.rest;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.ChannelConnector;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.LegacyChannelAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.secrets.VaultGrantService;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Whoever holds the signing secret of a legacy Slack connector can run turns as
 * any user of its workspace, so only an administrator may write one.
 */
@DisplayName("RestAgentStore — only an administrator writes legacy channel connectors")
@SuppressWarnings("removal")
class RestAgentStoreLegacyChannelsTest {

    private static final String AGENT_ID = "aabbccddeeff112233445566";

    private IAgentStore agentStore;
    private ResourceAccessGuard accessGuard;
    private SecurityIdentity caller;
    private RestAgentStore sut;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IAgentStore.class);
        var created = mock(IResourceId.class);
        when(created.getId()).thenReturn("ccddee00112233445566aabb");
        when(created.getVersion()).thenReturn(1);
        when(agentStore.create(any())).thenReturn(created);
        when(agentStore.update(any(), anyInt(), any(), anyBoolean())).thenReturn(2);
        var descriptorStore = mock(IDocumentDescriptorStore.class);
        when(descriptorStore.readDescriptor(any(), any())).thenReturn(new DocumentDescriptor());
        accessGuard = mock(ResourceAccessGuard.class);
        caller = mock(SecurityIdentity.class);
        sut = new RestAgentStore(agentStore, mock(IRestWorkflowStore.class), descriptorStore, mock(IJsonSchemaCreator.class),
                mock(IScheduleStore.class), mock(CapabilityRegistryService.class), mock(IDeploymentStore.class), accessGuard,
                mock(AgentSigningService.class), mock(IAgentFactory.class), "default", mock(AgentCascadeService.class),
                mock(VaultGrantService.class));
        sut.legacyChannelAuthorPolicy = new LegacyChannelAuthorPolicy(caller, true);
    }

    private void admin() {
        when(caller.hasRole("eddi-admin")).thenReturn(true);
        when(accessGuard.isAdmin()).thenReturn(true);
    }

    private static AgentConfiguration agent(String... botTokenAndSigningSecret) {
        var agent = new AgentConfiguration();
        agent.setWorkflows(new ArrayList<>());
        if (botTokenAndSigningSecret.length > 0) {
            var connector = new ChannelConnector();
            connector.setType(URI.create("slack"));
            connector.setConfig(new HashMap<>(Map.of("channelId", "CATTACK01", "botToken", botTokenAndSigningSecret[0], "signingSecret",
                    botTokenAndSigningSecret[1])));
            agent.setChannels(new ArrayList<>(List.of(connector)));
        }
        return agent;
    }

    private void stored(AgentConfiguration agent) throws Exception {
        when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
    }

    private AgentConfiguration written() throws Exception {
        var written = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).update(eq(AGENT_ID), eq(1), written.capture(), anyBoolean());
        return written.getValue();
    }

    @Test
    @DisplayName("create with a connector: 403 that names 'channels' and the supported way, nothing stored; an administrator may")
    void create() throws Exception {
        var refused = assertThrows(ForbiddenException.class, () -> sut.createAgent(agent("xoxb-b", "b-known-secret-0123456789")));
        assertTrue(refused.getMessage().contains("'channels'") && refused.getMessage().contains("/channelstore/channels"), refused.getMessage());
        verify(agentStore, never()).create(any());

        assertEquals(201, sut.createAgent(agent()).getStatus());
        admin();
        assertEquals(201, sut.createAgent(agent("xoxb-b", "b-known-secret-0123456789")).getStatus());
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"xoxb-mine,${vault:corp-signing}", "${vault:corp-bot},my-own-signing-secret", "${vault:other-bot},${vault:corp-signing}"})
    @DisplayName("update that changes a credential of the stored connector: 403, also when one plaintext would replace the reference")
    void changed(String botToken, String signingSecret) throws Exception {
        stored(agent("${vault:corp-bot}", "${vault:corp-signing}"));

        assertThrows(ForbiddenException.class, () -> sut.updateAgent(AGENT_ID, 1, agent(botToken, signingSecret), false));
        verify(agentStore, never()).update(any(), anyInt(), any(), anyBoolean());

        admin();
        assertEquals(200, sut.updateAgent(AGENT_ID, 1, agent(botToken, signingSecret), false).getStatus());
    }

    @Test
    @DisplayName("update that adds a connector, or replaces one plaintext signing secret by another: 403")
    void added() throws Exception {
        stored(agent());
        assertThrows(ForbiddenException.class, () -> sut.updateAgent(AGENT_ID, 1, agent("xoxb-b", "s"), false));
        stored(agent("xoxb-corp-token", "corp-signing-secret"));
        assertThrows(ForbiddenException.class, () -> sut.updateAgent(AGENT_ID, 1, agent("xoxb-corp-token", "my-signing-secret"), false));
        verify(agentStore, never()).update(any(), anyInt(), any(), anyBoolean());
    }

    @Test
    @DisplayName("an unchanged connector carries over, so an editor can edit the rest of the agent")
    void unchanged() throws Exception {
        stored(agent("${vault:corp-bot}", "${vault:corp-signing}"));
        var edited = agent("${vault:corp-bot}", "${vault:corp-signing}");
        edited.setA2aEnabled(true);

        assertEquals(200, sut.updateAgent(AGENT_ID, 1, edited, false).getStatus());
        assertTrue(written().isA2aEnabled());
    }

    @Test
    @DisplayName("an editor saves what they read: the plaintext credentials they saw as the marker stay as stored")
    void roundTripOfARedactedRead() throws Exception {
        stored(agent("xoxb-corp-token", "corp-signing-secret"));
        AgentConfiguration asRead = sut.readAgent(AGENT_ID, 1);
        assertTrue(asRead.getChannels().get(0).getConfig().get("signingSecret").startsWith("<redacted"));

        assertEquals(200, sut.updateAgent(AGENT_ID, 1, asRead, false).getStatus());

        assertEquals("corp-signing-secret", written().getChannels().get(0).getConfig().get("signingSecret"));
        assertEquals("xoxb-corp-token", written().getChannels().get(0).getConfig().get("botToken"));
    }

    @Test
    @DisplayName("the marker with anything else changed is still refused for the marker")
    void markerWithAChange() throws Exception {
        stored(agent("xoxb-corp-token", "corp-signing-secret"));
        AgentConfiguration asRead = sut.readAgent(AGENT_ID, 1);
        asRead.getChannels().get(0).getConfig().put("channelId", "COTHER01");

        assertThrows(BadRequestException.class, () -> sut.updateAgent(AGENT_ID, 1, asRead, false));
        verify(agentStore, never()).update(any(), anyInt(), any(), anyBoolean());
    }

    @ParameterizedTest(name = "deepCopy={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a duplicate comes out without the connector and says so; an administrator's keeps it")
    void duplicate(boolean deepCopy) throws Exception {
        stored(agent("${vault:corp-bot}", "${vault:corp-signing}"));
        Response response = sut.duplicateAgent(AGENT_ID, 1, deepCopy);

        assertEquals(RestAgentStore.LEGACY_CHANNELS_NOT_COPIED, response.getHeaderString(RestAgentStore.WARNINGS_HEADER));
        var copies = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).create(copies.capture());
        assertTrue(copies.getValue().getChannels().isEmpty());

        admin();
        stored(agent("${vault:corp-bot}", "${vault:corp-signing}"));
        assertNull(sut.duplicateAgent(AGENT_ID, 1, deepCopy).getHeaderString(RestAgentStore.WARNINGS_HEADER));
        verify(agentStore, times(2)).create(copies.capture());
        assertEquals(1, copies.getValue().getChannels().size());
    }

    @Test
    @DisplayName("with authorization off every caller may, as with the other authoring rules")
    void authorizationOff() {
        sut.legacyChannelAuthorPolicy = new LegacyChannelAuthorPolicy(caller, false);
        assertEquals(201, sut.createAgent(agent("xoxb-b", "s")).getStatus());
    }
}
