/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Metadata filters applied by Chroma while it searches. */
@Testcontainers
@DisplayName("Chroma metadata filters (Testcontainers)")
class KnowledgeBaseFilterChromaIT {

    /** Keep in step with docker-compose.chroma.yml. */
    @Container
    static final GenericContainer<?> CHROMA = new GenericContainer<>("chromadb/chroma:1.1.0")
            .withExposedPorts(8000)
            .withEnv("ANONYMIZED_TELEMETRY", "false")
            .waitingFor(Wait.forHttp("/api/v2/heartbeat").forPort(8000).forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(2)));

    @Test
    void searchHonoursTheFilter() {
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        SecretResolver secrets = mock(SecretResolver.class);
        when(variables.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(secrets.resolveSecrets(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        // Permissive target policy: the container is on loopback.
        var factory = new EmbeddingStoreFactory(variables, secrets, 50_000);
        var config = new RagConfiguration();
        config.setName("filters-chroma");
        config.setStoreType("chroma");
        config.setStoreNamespace("id");
        config.setStoreParameters(Map.of("baseUrl", "http://" + CHROMA.getHost() + ":" + CHROMA.getMappedPort(8000),
                "collectionName", "eddi_it_filters"));

        KnowledgeBaseFilterScenario
                .verify(factory.getOrCreateForIngestion("65f0aa11bb22cc33dd44ef13", config, SecretAccess.outsideAgentGrants("test")));
    }
}
