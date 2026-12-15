/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.McpServerConfig;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantGate;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.mcp.client.McpClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An MCP discovery whose static vault apiKey is read for the transport takes
 * the value only from the secret state its agent grant was checked on (#1179):
 * a rotation between the check and the transport build is refused, never sent.
 */
@DisplayName("McpToolProviderManager — static vault key bound to the checked state")
class McpVaultBoundGrantTest {

    private static final String KEY = "${vault:mcp-token}";
    private static final SecretAccess AGENT = SecretAccess.agent("agent-a");

    private GlobalVariableResolver globals;
    private SecretResolver secrets;
    private McpToolProviderManager manager;

    @BeforeEach
    void setUp() {
        globals = mock(GlobalVariableResolver.class);
        secrets = mock(SecretResolver.class);
        when(globals.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        when(secrets.grantEnforcement()).thenReturn(VaultGrantGate.Mode.ENFORCE);
        manager = new McpToolProviderManager(globals, secrets);
    }

    private static McpServerConfig config() {
        var config = new McpServerConfig();
        config.setName("crm");
        config.setUrl("https://mcp.example.com/mcp");
        config.setTransport("http");
        config.setApiKey(KEY);
        return config;
    }

    private void buildTransport(McpServerConfig config) throws Exception {
        Method createTransport = McpToolProviderManager.class.getDeclaredMethod("createTransport", McpServerConfig.class, Duration.class);
        createTransport.setAccessible(true);
        try {
            createTransport.invoke(manager, config, Duration.ofSeconds(1));
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }

    @Test
    @DisplayName("the grant is checked on one snapshot of the secret and the config carries its fingerprint")
    void grantIsBoundToTheSnapshot() {
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        when(secrets.bindingAdmits(eq(KEY), eq("v1:abc"), eq(AGENT), anyString())).thenReturn(true);

        var bound = manager.grantBound(config(), AGENT);

        var vaultBound = assertInstanceOf(McpToolProviderManager.VaultBoundConfig.class, bound);
        assertEquals("v1:abc", vaultBound.vaultBinding());
        assertEquals(KEY, vaultBound.getApiKey());
    }

    @Test
    @DisplayName("a secret that moved while its grant was checked is not used on this turn")
    void grantCheckedOnAMovingSecretIsRefused() {
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        when(secrets.bindingAdmits(eq(KEY), eq("v1:abc"), eq(AGENT), anyString())).thenReturn(false);

        assertThrows(IllegalArgumentException.class, () -> manager.grantBound(config(), AGENT));
    }

    @Test
    @DisplayName("a grant that excludes the agent on the snapshot is a configuration refusal")
    void grantRefusalIsAConfigurationRefusal() {
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        when(secrets.bindingAdmits(eq(KEY), eq("v1:abc"), eq(AGENT), anyString()))
                .thenThrow(new SecretResolver.SecretNotGrantedException("not granted"));

        assertThrows(IllegalArgumentException.class, () -> manager.grantBound(config(), AGENT));
    }

    @Test
    @DisplayName("a rotation between the grant check and the transport build is refused with SECRET_CHANGING, and the new value is not used")
    void rotationBeforeTheTransportBuildIsRefused() throws Exception {
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        when(secrets.bindingAdmits(eq(KEY), eq("v1:abc"), eq(AGENT), anyString())).thenReturn(true);
        var bound = manager.grantBound(config(), AGENT);
        // The secret was replaced (and its grant narrowed to exclude this agent) after
        // the check.
        when(secrets.resolveWithBinding(eq(KEY), any())).thenReturn(new SecretResolver.BoundValue("replacement", "v1:def"));

        var refused = assertThrows(ConnectionException.class, () -> buildTransport(bound));

        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
        assertNotNull(refused.getMessage());
        verify(secrets, never()).resolveValue(eq(KEY), any());
    }

    @Test
    @DisplayName("the transport is built when the secret is still in the state the grant was checked on")
    void unchangedSecretBuildsTheTransport() throws Exception {
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        when(secrets.bindingAdmits(eq(KEY), eq("v1:abc"), eq(AGENT), anyString())).thenReturn(true);
        var bound = manager.grantBound(config(), AGENT);
        when(secrets.resolveWithBinding(eq(KEY), any())).thenReturn(new SecretResolver.BoundValue("live", "v1:abc"));

        buildTransport(bound);

        verify(secrets).resolveWithBinding(eq(KEY), eq(McpToolProviderManager.MCP_SESSION));
    }

    @Test
    @DisplayName("without an agent grant (or a single vault reference) nothing is bound and the key is read as before")
    void noGrantNoBinding() {
        var plain = config();
        assertSame(plain, manager.grantBound(plain, SecretAccess.outsideAgentGrants("test")));

        // Not exactly one vault reference: there is no single state to bind to.
        when(secrets.credentialBinding(KEY, false)).thenReturn(null);
        assertSame(plain, manager.grantBound(plain, AGENT));
    }

    @Test
    @DisplayName("under warn the grant refuses nothing, so nothing is bound")
    void warnModeBindsNothing() {
        when(secrets.grantEnforcement()).thenReturn(VaultGrantGate.Mode.WARN);
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        var plain = config();

        assertSame(plain, manager.grantBound(plain, AGENT));
    }

    @Test
    @DisplayName("a config kept by cached executors for later client builds does not demand the state one discovery checked")
    void retainedConfigIsNotBound() throws Exception {
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        when(secrets.bindingAdmits(eq(KEY), eq("v1:abc"), eq(AGENT), anyString())).thenReturn(true);
        var bound = manager.grantBound(config(), AGENT);
        Method retained = McpToolProviderManager.class.getDeclaredMethod("retained", McpServerConfig.class);
        retained.setAccessible(true);

        var kept = (McpServerConfig) retained.invoke(null, bound);

        assertEquals(KEY, kept.getApiKey());
        assertEquals(McpServerConfig.class, kept.getClass());
        assertEquals(McpToolProviderManager.cacheKey(bound), McpToolProviderManager.cacheKey(kept), "the cache key is unchanged");
        // A rebuild after a rotation reads whatever the secret is now, as it always
        // did.
        when(secrets.resolveValue(eq(KEY), any())).thenReturn("rotated");
        buildTransport(kept);
        verify(secrets, never()).resolveWithBinding(eq(KEY), any());
    }

    private static InvocationContext agentContext() {
        return InvocationContext.builder()
                .invocationParameters(InvocationParameters.from(Map.of(McpToolProviderManager.SECRET_ACCESS_PARAMETER, AGENT))).build();
    }

    @Test
    @DisplayName("a cold client build is pinned to the calling agent's grant, and a rotation after the check is refused, unsent")
    void coldBuildIsPinnedToTheCallingAgent() throws Exception {
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        when(secrets.bindingAdmits(eq(KEY), eq("v1:abc"), eq(AGENT), anyString())).thenReturn(true);

        var pinned = manager.coldBuildConfig(config(), McpToolProviderManager.cacheKey(config()), agentContext());

        var vaultBound = assertInstanceOf(McpToolProviderManager.VaultBoundConfig.class, pinned);
        assertEquals("v1:abc", vaultBound.vaultBinding());
        assertEquals(McpToolProviderManager.cacheKey(config()), McpToolProviderManager.cacheKey(pinned), "same cache key");
        // The secret was replaced after the check: the handshake's read is refused.
        when(secrets.resolveWithBinding(eq(KEY), any())).thenReturn(new SecretResolver.BoundValue("replacement", "v1:def"));
        var refused = assertThrows(ConnectionException.class, () -> buildTransport(pinned));
        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
        verify(secrets, never()).resolveValue(eq(KEY), any());
    }

    @Test
    @DisplayName("a cold build for an agent the grant no longer admits is refused as a tool failure")
    void coldBuildRefusesAnAgentTheGrantExcludes() {
        when(secrets.credentialBinding(KEY, false)).thenReturn("v1:abc");
        when(secrets.bindingAdmits(eq(KEY), eq("v1:abc"), eq(AGENT), anyString()))
                .thenThrow(new SecretResolver.SecretNotGrantedException("not granted"));

        assertThrows(McpToolProviderManager.McpGrantRefusedException.class,
                () -> manager.coldBuildConfig(config(), McpToolProviderManager.cacheKey(config()), agentContext()));
    }

    @Test
    @DisplayName("a cold build of a connection-bound server checks the calling agent's grant, not the assembling agent's")
    void coldBuildOfAConnectionChecksTheCallingAgent() {
        String reference = "${connection:crm}";
        var connections = mock(ConnectionResolver.class);
        var withConnections = new McpToolProviderManager(globals, secrets, mock(CallerIdentityResolver.class), mock(CallerIdentityContext.class),
                false, 1024, 8192, 65536L, 300000L, connections);
        SecretAccess assembler = SecretAccess.agent("assembler");
        when(connections.requireGrantedBinding(reference, assembler)).thenReturn("B1");
        when(connections.requireGrantedBinding(reference, AGENT)).thenReturn("B1");
        var assembled = config();
        assembled.setApiKey(reference);
        var retained = withConnections.grantBound(assembled, assembler);
        assertEquals("B1", assertInstanceOf(McpToolProviderManager.ConnectionBoundConfig.class, retained).connectionBinding());

        var pinned = withConnections.coldBuildConfig(retained, McpToolProviderManager.cacheKey(retained), agentContext());

        var bound = assertInstanceOf(McpToolProviderManager.ConnectionBoundConfig.class, pinned);
        assertEquals("B1", bound.connectionBinding());
        assertSame(AGENT, bound.grantedTo(), "the handshake reads the calling agent's grant");
        assertEquals(McpToolProviderManager.cacheKey(retained), McpToolProviderManager.cacheKey(pinned), "same cache key");
        verify(connections).requireGrantedBinding(reference, AGENT);

        // The calling agent's grant is gone while the assembling agent's still holds:
        // refused, nothing built.
        when(connections.requireGrantedBinding(reference, AGENT))
                .thenThrow(new ConnectionException(ConnectionException.Reason.SECRET_NOT_GRANTED, "not granted"));
        assertThrows(McpToolProviderManager.McpGrantRefusedException.class,
                () -> withConnections.coldBuildConfig(retained, McpToolProviderManager.cacheKey(retained), agentContext()));
    }

    @Test
    @DisplayName("a warm client, or a call without an agent, keeps the retained config")
    void warmOrAgentlessCallKeepsTheRetainedConfig() {
        var warmed = new McpToolProviderManager(globals, secrets) {
            @Override
            McpClient buildClient(McpServerConfig config) {
                return mock(McpClient.class);
            }
        };
        var retained = config();
        assertSame(retained, warmed.coldBuildConfig(retained, McpToolProviderManager.cacheKey(retained), null));

        warmed.getOrCreateClient(retained);
        assertSame(retained, warmed.coldBuildConfig(retained, McpToolProviderManager.cacheKey(retained), agentContext()),
                "a warm client needs no pin");
        verify(secrets, never()).credentialBinding(anyString(), anyBoolean());
    }
}
