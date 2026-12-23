/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code swapConversationState} on PostgreSQL: one statement that sets the
 * state (column and JSONB copy) and returns the state it replaced. The end of a
 * conversation decides its HITL clean-up on that value.
 */
@DisplayName("PostgreSQL swapConversationState")
class PostgresConversationStateSwapIT extends PostgresTestBase {

    @Test
    @DisplayName("sets the state, returns the previous one, leaves the revision alone")
    void swapReturnsThePreviousState() throws Exception {
        var dataSource = createDataSource();
        var store = new PostgresConversationMemoryStore(createDataSourceInstance(dataSource),
                new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false)));
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId("agent-swap");
        snapshot.setAgentVersion(1);
        snapshot.setUserId("user-1");
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setEnvironment(Deployment.Environment.production);
        var output = new ConversationOutput();
        output.put("input", "hello");
        snapshot.setConversationOutputs(new ArrayList<>(List.of(output)));
        String id = store.storeConversationMemorySnapshot(snapshot);
        Long revision = store.getRevision(id);

        assertEquals(ConversationState.READY, store.swapConversationState(id, ConversationState.AWAITING_HUMAN));
        assertEquals(ConversationState.AWAITING_HUMAN, store.swapConversationState(id, ConversationState.ENDED));
        assertEquals(ConversationState.ENDED, store.getConversationState(id));
        // The JSONB copy moves with the column, as setConversationState keeps it.
        assertEquals(ConversationState.ENDED, store.loadConversationMemorySnapshot(id).getConversationState());
        try (var conn = dataSource.getConnection();
                var ps = conn.prepareStatement("SELECT data->>'conversationState' FROM conversation_memories WHERE id = ?::uuid")) {
            ps.setString(1, id);
            try (var rs = ps.executeQuery()) {
                rs.next();
                assertEquals("ENDED", rs.getString(1), "the JSONB copy of the state");
            }
        }
        assertEquals(revision, store.getRevision(id));
        assertNull(store.swapConversationState("00000000-0000-4000-8000-000000000000", ConversationState.ENDED));
        assertNull(store.swapConversationState("xyz", ConversationState.ENDED));
    }
}
