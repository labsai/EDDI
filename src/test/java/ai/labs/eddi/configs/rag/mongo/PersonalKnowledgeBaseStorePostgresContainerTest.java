/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.mongo;

import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PersonalKnowledgeBaseStorePostgresContainerTest extends PostgresTestBase {

    private RagStore store;
    private PostgresResourceStorageFactory factory;
    private DocumentBuilder documentBuilder;

    @BeforeEach
    void setUp() {
        var json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        factory = new PostgresResourceStorageFactory(createDataSourceInstance(), json);
        documentBuilder = new DocumentBuilder(json);
        store = new RagStore(factory, documentBuilder);
    }

    @Test
    @DisplayName("audience, owner and drive are stored, and an update cannot change whose it is")
    void roundTripAndInvariant() throws Exception {
        PersonalKnowledgeBaseStoreChecks.roundTripAndInvariant(store);
    }

    @Test
    @DisplayName("an erasure leaves no version naming the person, and the versions stay readable")
    void erasure() throws Exception {
        PersonalKnowledgeBaseStoreChecks.erasure(store);
    }

    @Test
    @DisplayName("a stale update cannot undo an erasure running on another node")
    void staleUpdate() throws Exception {
        PersonalKnowledgeBaseStoreChecks.staleUpdate(new PersonalKnowledgeBaseStoreChecks.Racing(factory, documentBuilder), store);
    }

    @Test
    @DisplayName("an erasure does not roll back an update that landed while it read")
    void holdAfterAnUpdate() throws Exception {
        PersonalKnowledgeBaseStoreChecks.holdAfterAnUpdate(new PersonalKnowledgeBaseStoreChecks.Racing(factory, documentBuilder), store);
    }
}
