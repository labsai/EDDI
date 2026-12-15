/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.memory.model.MemoryCheckpoint;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The PostgreSQL checkpoint store against a real database, with the mapper
 * production uses: a checkpoint is written before every tool call of a model.
 */
@DisplayName("PostgresConversationCheckpointStore IT")
class PostgresConversationCheckpointStoreIT extends PostgresTestBase {

    private static PostgresConversationCheckpointStore store;
    private static DataSource ds;

    @BeforeAll
    static void init() {
        var dsInstance = createDataSourceInstance();
        ds = dsInstance.get();
        store = new PostgresConversationCheckpointStore(dsInstance, new JsonSerialization(new PersistenceMapperProducer().persistenceMapper()));
    }

    @BeforeEach
    void clean() {
        try {
            truncateTables(ds, "conversation_checkpoints");
        } catch (SQLException ignored) {
            // the table does not exist yet: the first write creates it
        }
    }

    @Test
    @DisplayName("a checkpoint taken before a tool call is stored and read back")
    void checkpointBeforeAToolCallRoundTrips() {
        String conversationId = "0dc9df1c-162f-44d4-908e-56a497169aca";
        var checkpoint = MemoryCheckpoint.create(conversationId, 2, Map.of(), "before_tool:logs", "AgentOrchestrator");

        store.create(checkpoint);

        var read = store.findById(checkpoint.checkpointId());
        assertNotNull(read);
        assertEquals(conversationId, read.conversationId());
        assertEquals(1, store.findByConversationId(conversationId, 10).size());
    }

    @Test
    @DisplayName("a checkpoint with properties is stored and read back")
    void checkpointWithPropertiesRoundTrips() {
        var properties = Map.of("city", new Property("city", "Vienna", Property.Scope.conversation), "score",
                new Property("score", 4.2f, Property.Scope.longTerm));
        var checkpoint = MemoryCheckpoint.create("conv-with-properties", 1, properties, "before_tool:weather", "AgentOrchestrator");

        store.create(checkpoint);

        var read = store.findById(checkpoint.checkpointId());
        assertNotNull(read);
        assertEquals("Vienna", read.propertiesCopy().get("city").getValueString());
    }
}
