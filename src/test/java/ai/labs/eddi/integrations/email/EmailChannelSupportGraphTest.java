/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import ai.labs.eddi.integrations.email.transport.GraphMailTransport;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Save time of a {@code transport: graph} integration: no socket policy, the
 * connection checked as a SERVICE client-credentials connection against the
 * Graph origin, one live read of the mailbox, and the canary warnings after the
 * save.
 */
class EmailChannelSupportGraphTest {

    private static final URI GRAPH = URI.create("https://graph.microsoft.com");

    private SafeSocketConnector connector;
    private ConnectionResolver resolver;
    private GraphMailTransport graph;
    private EmailChannelSupport support;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        connector = mock(SafeSocketConnector.class);
        resolver = mock(ConnectionResolver.class);
        Instance<ConnectionResolver> resolvers = mock(Instance.class);
        when(resolvers.isResolvable()).thenReturn(true);
        when(resolvers.get()).thenReturn(resolver);
        EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
        when(directory.scan()).thenReturn(List.of());
        EmailAgentToolsInspector tools = mock(EmailAgentToolsInspector.class);
        when(tools.targetsWithUngatedTools(any())).thenReturn(List.of());
        support = new EmailChannelSupport(connector, resolvers, directory, mock(EmailPollScheduler.class), tools);
        graph = mock(GraphMailTransport.class);
        when(graph.graphOrigin()).thenReturn(GRAPH);
        when(graph.checkReadable(any())).thenReturn(Optional.empty());
        Instance<GraphMailTransport> transports = mock(Instance.class);
        when(transports.isResolvable()).thenReturn(true);
        when(transports.get()).thenReturn(graph);
        support.graphTransport = transports;
    }

    private static ChannelIntegrationConfiguration integration(Map<String, String> extra) {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "conversation", "transport", "graph", "connection", "graph-mail", "address",
                "support@example.com", "processedAction", "move:EDDI Processed"));
        pc.putAll(extra);
        ChannelIntegrationConfiguration configuration = new ChannelIntegrationConfiguration();
        configuration.setName("support");
        configuration.setChannelType(EmailChannelSettings.CHANNEL_TYPE);
        configuration.setPlatformConfig(pc);
        return configuration;
    }

    @Test
    void checksTheConnectionAgainstTheGraphOriginAndOpensNoSocket() throws Exception {
        assertDoesNotThrow(() -> support.validateAgainstDeployment(integration(Map.of()), null));
        verify(resolver).requireServiceTarget("${connection:graph-mail}", GRAPH, GraphClient.SERVICE_AUTH_TYPES);
        verify(resolver, never()).requireMailLoginTarget(anyString(), any());
        verify(connector, never()).resolve(any(), anyInt(), any());
        verify(graph).checkReadable(any());
    }

    @Test
    void aConnectionThatMayNotReachGraphRefusesTheSaveWithoutAMailboxRead() {
        doThrow(new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "not allowed")).when(resolver).requireServiceTarget(
                anyString(),
                any(), any());
        BadRequestException e = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(integration(Map.of()), null));
        assertTrue(e.getMessage().contains("https://graph.microsoft.com"), e.getMessage());
        verify(graph, never()).checkReadable(any());
    }

    @Test
    void anUnreadableMailboxRefusesTheSave() {
        when(graph.checkReadable(any())).thenReturn(Optional.of("may not read mailbox (403)"));
        BadRequestException e = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(integration(Map.of()), null));
        assertTrue(e.getMessage().contains("may not read mailbox"), e.getMessage());
    }

    @Test
    void aReadableCanaryWarnsAndARefusedOneDoesNot() {
        ChannelIntegrationConfiguration withCanary = integration(Map.of("canaryMailbox", "ceo@example.com"));
        when(graph.checkCanary(any())).thenReturn(GraphMailTransport.CanaryResult.READABLE);
        assertTrue(support.warnings(withCanary).contains(EmailChannelSettings.WARNING_GRAPH_CANARY_READABLE));
        when(graph.checkCanary(any())).thenReturn(GraphMailTransport.CanaryResult.REFUSED);
        List<String> refused = support.warnings(withCanary);
        assertFalse(refused.contains(EmailChannelSettings.WARNING_GRAPH_CANARY_READABLE));
        assertFalse(refused.contains(EmailChannelSettings.WARNING_GRAPH_CANARY_UNCHECKED));
        when(graph.checkCanary(any())).thenReturn(GraphMailTransport.CanaryResult.UNCHECKED);
        assertTrue(support.warnings(withCanary).contains(EmailChannelSettings.WARNING_GRAPH_CANARY_UNCHECKED));
    }

    @Test
    void noCanaryMeansNoReadAndItsOwnWarning() {
        List<String> warnings = support.warnings(integration(Map.of()));
        assertTrue(warnings.contains(EmailChannelSettings.WARNING_GRAPH_NO_CANARY));
        verify(graph, never()).checkCanary(any());
    }
}
