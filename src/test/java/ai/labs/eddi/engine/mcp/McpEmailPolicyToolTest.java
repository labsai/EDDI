/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.channels.IRestChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailPolicySummary;
import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.schedule.IRestScheduleStore;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The MCP tool {@code read_email_policy}: parity with
 * {@code GET .../email-policy}.
 */
@DisplayName("McpAdminTools — read_email_policy")
class McpEmailPolicyToolTest {

    private static final String ID = "aabbccddee1122334455aabb";

    private IRestChannelIntegrationStore store;
    private IJsonSerialization json;
    private McpAdminTools tools;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IRestChannelIntegrationStore.class);
        json = mock(IJsonSerialization.class);
        when(json.serialize(any())).thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)));
        var factory = mock(IRestInterfaceFactory.class);
        when(factory.get(IRestChannelIntegrationStore.class)).thenReturn(store);
        var identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(true);
        var admin = mock(IRestAgentAdministration.class);
        tools = new McpAdminTools(factory, admin, json, mock(StrictConfigurationParser.class), mock(IRestScheduleStore.class), identity, false,
                new AgentCascadeService(factory, admin));
    }

    @Test
    @DisplayName("answers the resolved control, each target's approvalPolicy and readOnlyTools, and the summary")
    void reads() throws Exception {
        var config = new ChannelIntegrationConfiguration();
        config.setChannelType("email");
        config.setPlatformConfig(Map.of("mode", "trigger"));
        var desk = new ChannelTarget();
        desk.setName("desk");
        desk.setApprovalPolicy(ChannelTarget.ApprovalPolicy.ACTIONS);
        desk.setReadOnlyTools(List.of("kb_search"));
        config.setTargets(List.of(desk));
        EmailPolicySummary.View view = EmailPolicySummary.of(5, config);
        when(store.readEmailPolicy(ID)).thenReturn(view);

        tools.readEmailPolicy(ID);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> answer = ArgumentCaptor.forClass(Map.class);
        verify(json).serialize(answer.capture());
        Map<String, Object> result = answer.getValue();
        assertEquals(ID, result.get("integrationId"));
        assertEquals(5, result.get("version"));
        assertEquals("trigger", result.get("mode"));
        assertEquals(view.effective(), result.get("effective"));
        assertEquals(view.targets(), result.get("targets"));
        assertEquals("actions", view.targets().get(0).approvalPolicy());
        assertEquals(view.summary(), result.get("summary"));
        assertTrue(result.containsKey("emailControl"));
    }

    @Test
    @DisplayName("without an id nothing is read; a failed read answers an error")
    void requiredAndFailure() throws Exception {
        assertTrue(tools.readEmailPolicy(" ").contains("integrationId is required"));
        verify(store, never()).readEmailPolicy(anyString());

        when(store.readEmailPolicy(ID)).thenThrow(new NotFoundException("Channel integration " + ID + " is not an email integration."));
        String answer = tools.readEmailPolicy(ID);
        assertTrue(answer.contains("error"), answer);
    }
}
