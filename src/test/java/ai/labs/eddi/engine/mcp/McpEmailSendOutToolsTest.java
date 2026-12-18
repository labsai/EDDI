/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.channels.IRestChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.schedule.IRestScheduleStore;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The MCP tools {@code list_email_send_out} and {@code update_email_send_out}:
 * parity with the REST edit.
 */
@DisplayName("McpAdminTools — email send-out")
class McpEmailSendOutToolsTest {

    private static final String ID = "aabbccddee1122334455aabb";

    private IRestChannelIntegrationStore store;
    private IJsonSerialization json;
    private StrictConfigurationParser configParser;
    private McpAdminTools tools;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IRestChannelIntegrationStore.class);
        json = mock(IJsonSerialization.class);
        configParser = mock(StrictConfigurationParser.class);
        when(json.serialize(any())).thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)));
        var factory = mock(IRestInterfaceFactory.class);
        when(factory.get(IRestChannelIntegrationStore.class)).thenReturn(store);
        var identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(true);
        var admin = mock(IRestAgentAdministration.class);
        tools = new McpAdminTools(factory, admin, json, configParser, mock(IRestScheduleStore.class), identity, false,
                new AgentCascadeService(factory, admin));
    }

    @Test
    @DisplayName("list_email_send_out answers the version, the settings and the internal domains")
    void list() throws Exception {
        var sendOut = new EmailControl.SendOut(true, List.of("jane@c.com"), null, null, null, null, null, null);
        when(store.readEmailSendOut(ID)).thenReturn(new EmailSendOut.View(3, sendOut, List.of("company.com")));

        tools.listEmailSendOut(ID);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> answer = ArgumentCaptor.forClass(Map.class);
        verify(json).serialize(answer.capture());
        assertEquals(3, answer.getValue().get("version"));
        assertEquals(sendOut, answer.getValue().get("sendOut"));
        assertEquals(List.of("company.com"), answer.getValue().get("internalDomains"));
    }

    @Test
    @DisplayName("update_email_send_out sends the parsed settings with the expected version, the domains and the reason")
    void update() throws Exception {
        var sendOut = new EmailControl.SendOut(true, List.of("*@c.com"), null, "every", 5, null, null, null);
        when(configParser.parse(anyString(), eq(EmailControl.SendOut.class))).thenReturn(sendOut);
        when(store.updateEmailSendOut(eq(ID), any())).thenReturn(Response.ok("ok").build());

        String result = tools.updateEmailSendOut(ID, 3, "{\"enabled\": true}", "company.com, *.company.de", "customer C");

        var request = ArgumentCaptor.forClass(EmailSendOut.UpdateRequest.class);
        verify(store).updateEmailSendOut(eq(ID), request.capture());
        assertEquals(3, request.getValue().expectedVersion());
        assertEquals(sendOut, request.getValue().sendOut());
        assertEquals(List.of("company.com", "*.company.de"), request.getValue().internalDomains());
        assertEquals("customer C", request.getValue().reason());
        assertTrue(result.contains("updated"), result);
    }

    @Test
    @DisplayName("a misspelled field is refused, never dropped: nothing is sent")
    void unknownFieldIsRefused() throws Exception {
        when(configParser.parse(anyString(), eq(EmailControl.SendOut.class))).thenThrow(new IOException("Unrecognized field \"maxPerday\""));

        String result = tools.updateEmailSendOut(ID, 3, "{\"maxPerday\": 1}", null, null);

        assertTrue(result.contains("maxPerday") || result.toLowerCase().contains("error"), result);
        verify(store, never()).updateEmailSendOut(eq(ID), any());
    }

    @Test
    @DisplayName("an omitted sendOut changes nothing; a stale version is a CONFLICT; without a version nothing is sent")
    void offConflictAndRequired() throws Exception {
        when(store.updateEmailSendOut(eq(ID), any())).thenReturn(Response.status(409).entity("current").build());

        assertTrue(tools.updateEmailSendOut(ID, 3, null, null, null).contains("CONFLICT"));
        var request = ArgumentCaptor.forClass(EmailSendOut.UpdateRequest.class);
        verify(store).updateEmailSendOut(eq(ID), request.capture());
        assertNull(request.getValue().sendOut());
        assertNull(request.getValue().internalDomains(), "omitted domains are kept");

        assertTrue(tools.updateEmailSendOut(ID, null, "{}", null, null).contains("expectedVersion"));
        verify(store, never()).updateEmailSendOut(eq("other"), any());
    }

    @Test
    @DisplayName("internalDomains [] clears the domains")
    void emptyDomainsClear() throws Exception {
        when(store.updateEmailSendOut(eq(ID), any())).thenReturn(Response.ok("ok").build());

        tools.updateEmailSendOut(ID, 3, null, "[]", null);

        var request = ArgumentCaptor.forClass(EmailSendOut.UpdateRequest.class);
        verify(store).updateEmailSendOut(eq(ID), request.capture());
        assertEquals(List.of(), request.getValue().internalDomains());
    }
}
