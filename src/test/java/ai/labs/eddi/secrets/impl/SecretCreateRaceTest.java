/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantImpactAnalyzer;
import ai.labs.eddi.secrets.crypto.VaultSaltManager;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.rest.IRestSecretStore.SecretRequest;
import ai.labs.eddi.secrets.rest.RestSecretStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Two requests create the same secret at once: the other one stores its row
 * after this one has read "not there" and before this one writes. Real provider
 * over a stateful persistence, so the race is deterministic.
 */
@DisplayName("Secret store: a create that lost the race")
class SecretCreateRaceTest {

    private static final SecretReference REF = new SecretReference("default", "raced");

    private InMemorySecretPersistence persistence;
    private VaultSecretProvider provider;
    private RestSecretStore rest;

    @BeforeEach
    void setUp() {
        persistence = new InMemorySecretPersistence();
        VaultSaltManager saltManager = mock(VaultSaltManager.class);
        when(saltManager.getSalt()).thenReturn(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16});
        provider = new VaultSecretProvider(Optional.of("test-master-key-12345678901234"), persistence, saltManager, new SimpleMeterRegistry());
        provider.initMetrics();
        provider.onStartup(mock(StartupEvent.class));
        VaultGrantImpactAnalyzer analyzer = mock(VaultGrantImpactAnalyzer.class);
        when(analyzer.checkCreate(any(), any(), any(), any())).thenReturn(new VaultGrantImpactAnalyzer.CreateCheck(false, null));
        // warn: the mode in which a create may leave the grant out
        rest = new RestSecretStore(provider, mock(SecretResolver.class), analyzer, "warn");
    }

    private void otherRequestCreatesMeanwhile() {
        persistence.afterNextFind = () -> {
            try {
                provider.store(REF, "winner-value", "winner", List.of("agentOne"), List.of("api.example.com"));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
    }

    @Test
    @DisplayName("answers 200, not 201: it replaced the row, it did not create it")
    void loserIsAnUpdate() {
        otherRequestCreatesMeanwhile();

        Response response = rest.storeSecret("default", "raced", new SecretRequest("loser-value", null, null));

        assertEquals(200, response.getStatus());
    }

    @Test
    @DisplayName("keeps the winner's grant when it named none: the default belongs to a create only")
    void loserKeepsTheWinnersGrant() throws Exception {
        otherRequestCreatesMeanwhile();

        rest.storeSecret("default", "raced", new SecretRequest("loser-value", null, null));

        assertEquals(List.of("agentOne"), provider.getStoredMetadata(REF).allowedAgents());
        assertEquals(List.of("api.example.com"), provider.getStoredMetadata(REF).allowedHosts());
        assertEquals("loser-value", provider.resolve(REF));
    }

    @Test
    @DisplayName("an uncontested create without a grant still gets the wildcard and 201")
    void uncontestedCreate() throws Exception {
        Response response = rest.storeSecret("default", "raced", new SecretRequest("only-value", null, null));

        assertEquals(201, response.getStatus());
        assertEquals(List.of("*"), provider.getStoredMetadata(REF).allowedAgents());
    }
}
