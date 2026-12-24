/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.connections.ConnectionException.Reason;
import ai.labs.eddi.connections.PersonalSourceLookup.PersonalSource;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ConnectionResolver#resolveForIngestion} spends a person's grant while
 * they are away, so it takes the person from the saved source and refuses
 * everything else before any token is fetched.
 */
class ConnectionResolverIngestionTest {

    private static final URI GRAPH = URI.create("https://graph.microsoft.com/v1.0/me/drive");
    private static final IngestionSourceRef SOURCE = new IngestionSourceRef("kb", "src");

    private final ConnectionRegistry registry = mock(ConnectionRegistry.class);
    private final AccessTokenSupplier tokens = mock(AccessTokenSupplier.class, Answers.CALLS_REAL_METHODS);
    private final ResolutionPrincipalContext conversation = new ResolutionPrincipalContext();
    private final PersonalSourceLookup lookup = mock(PersonalSourceLookup.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private ConnectionResolver resolver;
    private ConnectionConfiguration connection;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        connection = ConnectionResolverMailboxTest.mailboxConnection(Binding.PER_USER);
        connection.setName("my-onedrive");
        connection.setBaseUrlAllowlist(List.of("https://graph.microsoft.com", "http://graph.microsoft.com"));
        when(registry.require(any(ConnectionReference.class))).thenReturn(connection);
        when(registry.find(any(ConnectionReference.class))).thenReturn(Optional.of(connection));
        when(tokens.accessToken(any(), anyString())).thenReturn("alices-token");
        when(lookup.require(SOURCE)).thenReturn(new PersonalSource("alice", "my-onedrive"));
        resolver = new ConnectionResolver(registry,
                new CredentialReferenceResolver(mock(SecretResolver.class), mock(GlobalVariableResolver.class)), mock(CallerIdentityContext.class),
                meters, tokens, true);
        resolver.resolutionPrincipalContext = conversation;
        resolver.personalSources = mock(Instance.class);
        when(resolver.personalSources.isResolvable()).thenReturn(true);
        when(resolver.personalSources.get()).thenReturn(lookup);
    }

    @AfterEach
    void unbind() {
        conversation.clear();
    }

    private ResolvedCredential resolve(URI target, IngestionSourceRef source) {
        return resolver.resolveForIngestion("${connection:my-onedrive}", target, source, SecretAccess.outsideAgentGrants("test"));
    }

    private void refused(Reason reason, URI target, IngestionSourceRef source) {
        assertEquals(reason, assertThrows(ConnectionException.class, () -> resolve(target, source)).getReason());
        verifyNoInteractions(tokens);
        assertEquals(1.0, meters.counter("eddi.connection.resolve.count", "authType", connection.getAuthType().name(), "binding",
                connection.getBinding().name(), "outcome", reason.name().toLowerCase(Locale.ROOT), "purpose", "ingestion").count());
    }

    @Test
    @DisplayName("a connection that cannot be found is counted as an ingestion failure")
    void lookupFailureKeepsThePurpose() {
        when(registry.require(any(ConnectionReference.class))).thenThrow(new ConnectionException(Reason.NOT_CONNECTED, "removed"));

        assertThrows(ConnectionException.class, () -> resolve(GRAPH, SOURCE));
        assertEquals(1.0, meters.counter("eddi.connection.resolve.count", "authType", "unknown", "binding", "unknown", "outcome",
                "not_connected", "purpose", "ingestion").count());
    }

    @Test
    @DisplayName("uses the grant of the person who saved the source")
    void usesTheOwnersGrant() {
        assertEquals("Bearer alices-token", resolve(GRAPH, SOURCE).headerValue());
        verify(tokens).accessToken(any(), eq("alice"));
    }

    @Test
    @DisplayName("refuses a connection that is not PER_USER, before asking who the owner is")
    void refusesOtherBindings() {
        connection.setBinding(Binding.SERVICE);
        refused(Reason.UNSUPPORTED_PLACEMENT, GRAPH, SOURCE);
        verifyNoInteractions(lookup);
    }

    @Test
    @DisplayName("refuses a connection that is not an authorization-code one")
    void refusesOtherAuthTypes() {
        connection.setAuthType(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        refused(Reason.UNSUPPORTED_PLACEMENT, GRAPH, SOURCE);
    }

    @Test
    @DisplayName("refuses inside a conversation turn, even the owner's own")
    void refusesInAConversation() {
        conversation.bind(new ResolutionPrincipal("alice", ResolutionPrincipal.Provenance.VERIFIED));
        refused(Reason.NO_VERIFIED_PRINCIPAL, GRAPH, SOURCE);
    }

    @Test
    @DisplayName("refuses a run that names no saved source")
    void refusesWithoutASource() {
        refused(Reason.NO_VERIFIED_PRINCIPAL, GRAPH, null);
    }

    @Test
    @DisplayName("refuses a source saved with another connection")
    void refusesAnotherConnection() {
        when(lookup.require(SOURCE)).thenReturn(new PersonalSource("alice", "other"));
        refused(Reason.NO_VERIFIED_PRINCIPAL, GRAPH, SOURCE);
    }

    @Test
    @DisplayName("never the service grant")
    void refusesTheServicePrincipal() {
        when(lookup.require(SOURCE)).thenReturn(new PersonalSource(ConnectionResolver.SERVICE_PRINCIPAL, "my-onedrive"));
        refused(Reason.NO_VERIFIED_PRINCIPAL, GRAPH, SOURCE);
    }

    @Test
    @DisplayName("refuses http, and a host outside the allowlist")
    void refusesOtherTargets() {
        refused(Reason.TARGET_NOT_ALLOWED, URI.create("http://graph.microsoft.com/v1.0/me/drive"), SOURCE);
        assertEquals(Reason.TARGET_NOT_ALLOWED,
                assertThrows(ConnectionException.class, () -> resolve(URI.create("https://evil.example/"), SOURCE)).getReason());
        verifyNoInteractions(tokens);
    }

    @Test
    @DisplayName("an unlinked account fails the run; nothing stands in for it")
    void unlinkedFails() {
        when(tokens.accessToken(any(), anyString())).thenThrow(new ConnectionException(Reason.NOT_CONNECTED, "not linked"));
        assertEquals(Reason.NOT_CONNECTED, assertThrows(ConnectionException.class, () -> resolve(GRAPH, SOURCE)).getReason());
    }
}
