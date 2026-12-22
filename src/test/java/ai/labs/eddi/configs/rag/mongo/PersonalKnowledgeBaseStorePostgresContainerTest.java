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

    @BeforeEach
    void setUp() {
        var json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        store = new RagStore(new PostgresResourceStorageFactory(createDataSourceInstance(), json), new DocumentBuilder(json));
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
}
