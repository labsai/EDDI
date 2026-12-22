/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A secret's {@code allowedHosts} applies to a vault reference held inside a
 * connection, not only to one written directly into an httpcall: the
 * connection's own allowlist is its author's list, not the secret owner's.
 */
class CredentialReferenceResolverHostsTest {

    private GlobalVariableResolver globalVariableResolver;
    private SecretResolver secretResolver;
    private VaultHostAllowlist allowlist;
    private CredentialReferenceResolver resolver;

    @BeforeEach
    void setUp() {
        globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveValue(anyString(), any())).thenReturn("plaintext");
        allowlist = mock(VaultHostAllowlist.class);
        // The record a value is read from: each reference is read once, and the check
        // handed to the read is run on that record's metadata before the value is
        // released.
        when(secretResolver.resolveWithBinding(anyString(), any(), any())).thenAnswer(i -> {
            Consumer<SecretMetadata> check = i.getArgument(2);
            if (check != null) {
                check.accept(withHosts(List.of()));
            }
            return new SecretResolver.BoundValue("plaintext", "binding");
        });
        resolver = new CredentialReferenceResolver(secretResolver, globalVariableResolver, allowlist);
    }

    @Test
    @DisplayName("a destination the secret does not allow is refused as TARGET_NOT_ALLOWED, before anything is resolved")
    void refusedDestination() {
        doThrow(new VaultHostAllowlist.HostNotAllowedException("not on allowedHosts")).when(allowlist)
                .requireAllowed(eq("${vault:jira-token}"), any(SecretMetadata.class), eq("https://attacker.example/api"), anyString());

        var error = assertThrows(ConnectionException.class,
                () -> resolver.resolveVaultBackedFor("${vault:jira-token}", "https://attacker.example/api", "jira", "client secret",
                        SecretAccess.outsideAgentGrants("test")));

        assertEquals(ConnectionException.Reason.TARGET_NOT_ALLOWED, error.getReason());
        verify(secretResolver, never()).resolveValue(anyString(), any());
    }

    @Test
    @DisplayName("a reference behind a ${vars:…} is checked in its expanded form")
    void expandedVariableIsChecked() {
        when(globalVariableResolver.resolveValue("Bearer ${vars:jira}")).thenReturn("Bearer ${vault:jira-token}");

        resolver.requireHostsAllowed("Bearer ${vars:jira}", "https://jira.example.com", "jira", "credential");

        verify(allowlist).requireAllowed(eq(Set.of("${vault:jira-token}")), eq("https://jira.example.com"), anyString());
    }

    @Test
    @DisplayName("the value that is host-checked is the value that is resolved, even if a variable changes in between")
    void oneExpansionServesTheCheckAndTheResolution() {
        // The variable answers differently on its second read, as if an editor changed
        // it
        // between the allowlist check and the resolution.
        when(globalVariableResolver.resolveValue("${vars:cred}")).thenReturn("${vault:allowed-key}").thenReturn("${vault:other-key}");

        resolver.resolveVaultBackedFor("${vars:cred}", "https://api.example.com", "jira", "client secret", SecretAccess.outsideAgentGrants("test"));

        verify(allowlist).requireAllowed(eq("${vault:allowed-key}"), any(SecretMetadata.class), eq("https://api.example.com"), anyString());
        verify(secretResolver).resolveWithBinding(eq("${vault:allowed-key}"), any(), any());
        verify(secretResolver, never()).resolveWithBinding(eq("${vault:other-key}"), any(), any());
    }

    @Test
    @DisplayName("resolveRequiredFor likewise resolves exactly what it checked")
    void requiredFlowUsesOneExpansion() {
        when(globalVariableResolver.resolveValue("Bearer ${vars:cred}")).thenReturn("Bearer ${vault:allowed-key}")
                .thenReturn("Bearer ${vault:other-key}");

        resolver.resolveRequiredFor("Bearer ${vars:cred}", "https://api.example.com", "jira", "credential", SecretAccess.outsideAgentGrants("test"));

        verify(secretResolver).resolveWithBinding(eq("${vault:allowed-key}"), any(), any());
        verify(secretResolver, never()).resolveWithBinding(eq("${vault:other-key}"), any(), any());
    }

    @Test
    @DisplayName("the literal text around each vault reference is kept, and each reference is read with its own record check")
    void surroundingTextIsPreserved() {
        when(secretResolver.resolveWithBinding(eq("${vault:user}"), any(), any())).thenReturn(new SecretResolver.BoundValue("alice", "b1"));
        when(secretResolver.resolveWithBinding(eq("${vault:pw}"), any(), any())).thenReturn(new SecretResolver.BoundValue("s3cret", "b2"));

        String resolved = resolver.resolveRequiredFor("Basic ${vault:user}:${vault:pw}!", "https://api.example.com", "jira", "credential",
                SecretAccess.outsideAgentGrants("test"));

        assertEquals("Basic alice:s3cret!", resolved);
    }

    @Test
    @DisplayName("a template with no vault reference asks nothing")
    void noReferenceNoCheck() {
        assertDoesNotThrow(() -> resolver.requireHostsAllowed("alice", "https://jira.example.com", "jira", "username"));
        verify(allowlist, never()).requireAllowed(any(Iterable.class), anyString(), anyString());
    }

    @Test
    @DisplayName("an OAuth client secret is host-checked on the revision it is read from: a list narrowed during the read refuses")
    void boundResolutionChecksTheRevisionRead() {
        var checking = new CredentialReferenceResolver(secretResolver, globalVariableResolver, new VaultHostAllowlist(mock(ISecretProvider.class)));
        when(secretResolver.resolveWithBinding(eq("${vault:client-secret}"), any(), any())).thenAnswer(i -> {
            Consumer<SecretMetadata> check = i.getArgument(2);
            check.accept(withHosts(List.of("idp.example.com"))); // before the value is read
            check.accept(withHosts(List.of("other.example.com"))); // narrowed while it was read
            return new SecretResolver.BoundValue("plaintext", "v1:binding");
        });

        var error = assertThrows(ConnectionException.class, () -> checking.resolveVaultBackedWithBindingFor("${vault:client-secret}",
                "https://idp.example.com/token", "crm", "client secret", SecretAccess.outsideAgentGrants("test")));

        assertEquals(ConnectionException.Reason.TARGET_NOT_ALLOWED, error.getReason());
    }

    @Test
    @DisplayName("metadata that cannot be read, allowedHosts included, is a retryable outage at the token endpoint, not a refusal")
    void unreadableHostsAreTransientForTheBoundResolution() {
        when(secretResolver.resolveWithBinding(anyString(), any(), any()))
                .thenThrow(new SecretResolver.CredentialBindingUnavailableException("vault sealed", null));

        var error = assertThrows(ConnectionException.class, () -> resolver.resolveVaultBackedWithBindingFor("${vault:client-secret}",
                "https://idp.example.com/token", "crm", "client secret", SecretAccess.outsideAgentGrants("test")));

        assertEquals(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, error.getReason());
        verify(allowlist, never()).requireAllowed(any(Iterable.class), anyString(), anyString());
    }

    private static SecretMetadata withHosts(List<String> allowedHosts) {
        return new SecretMetadata("default", "client-secret", Instant.now(), null, null, "h1:checksum", null, List.of(), allowedHosts);
    }
}
