/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AgentGroupStore on PostgreSQL — allowedGroupTargets round trip")
class AllowedGroupTargetsPostgresContainerTest extends PostgresTestBase {

    private AgentGroupStore store;
    private DocumentBuilder documentBuilder;

    @BeforeEach
    void setUp() {
        var json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        documentBuilder = new DocumentBuilder(json);
        store = new AgentGroupStore(new PostgresResourceStorageFactory(createDataSourceInstance(), json), documentBuilder);
    }

    @Test
    @DisplayName("stored and read back; an old document without the field loads")
    void roundTrip() throws Exception {
        AllowedGroupTargetsRoundTrip.assertRoundTrip(store, documentBuilder);
    }
}
