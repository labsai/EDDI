/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Metadata filters applied by pgvector while it searches, in both layouts. */
@Testcontainers
@DisplayName("pgvector metadata filters (Testcontainers)")
class KnowledgeBaseFilterPgVectorIT {

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("eddi_vectors")
            .withUsername("test")
            .withPassword("test");

    private static EmbeddingStoreFactory factory;

    @BeforeAll
    static void setUp() {
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        SecretResolver secrets = mock(SecretResolver.class);
        when(variables.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(secrets.resolveSecrets(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        factory = new EmbeddingStoreFactory(variables, secrets);
    }

    @AfterAll
    static void tearDown() {
        if (factory != null) {
            factory.clearCache();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"v1", "v2"})
    void searchHonoursTheFilter(String layout) {
        var config = new RagConfiguration();
        config.setName("filters-" + layout);
        config.setStoreType("pgvector");
        config.setStoreNamespace("id");
        config.setStoreParameters(new HashMap<>(Map.of("host", PG.getHost(), "port", String.valueOf(PG.getMappedPort(5432)),
                "database", "eddi_vectors", "user", "test", "password", "test", "dimension", "3", "layout", layout)));
        String id = "v1".equals(layout) ? "65f0aa11bb22cc33dd44ef11" : "65f0aa11bb22cc33dd44ef12";

        KnowledgeBaseFilterScenario.verify(factory.getOrCreateForIngestion(id, config, SecretAccess.outsideAgentGrants("test")));
    }
}
