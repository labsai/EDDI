/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The email approval gate of a group discussion through the real stores: a leg
 * that resumes after a pause reads the discussion from the database, and its
 * member turns must still be gated — on MongoDB and PostgreSQL alike.
 */
@DisplayName("Email approval gate of a discussion — store round trip (MongoDB and PostgreSQL)")
class GroupEmailGatePersistenceTest extends MongoTestBase {

    static Stream<Arguments> conversationStores() {
        Supplier<GroupConversationStore> mongo = () -> new GroupConversationStore(new MongoResourceStorageFactory(getDatabase()), documentBuilder);
        Supplier<GroupConversationStore> postgres = () -> new GroupConversationStore(
                new PostgresResourceStorageFactory(PostgresTestBase.createDataSourceInstance(), jsonSerialization), null);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static GroupConversation discussion() {
        var gc = new GroupConversation();
        gc.setGroupId("g-1");
        gc.setState(GroupConversationState.IN_PROGRESS);
        return gc;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("the gate survives the create and a pause's conditional write; a discussion without one reads none")
    void gateSurvivesTheStores(String backend, Supplier<GroupConversationStore> factory) throws Exception {
        GroupConversationStore store = factory.get();
        for (Map<String, Object> gate : List.of(EmailApprovalGate.failClosedCarried(),
                Map.<String, Object>of("policy", "actions", "readOnlyTools", List.of("http.get:*", "lookup")))) {
            var gc = discussion();
            gc.setOrigin(TurnOrigin.EMAIL);
            gc.setEmailApprovalGate(gate);
            store.create(gc);

            GroupConversation paused = store.read(gc.getId());
            paused.setState(GroupConversationState.AWAITING_APPROVAL);
            store.updateIfState(paused, GroupConversationState.IN_PROGRESS);

            GroupConversation resumed = store.read(gc.getId());
            assertEquals(gate, resumed.getEmailApprovalGate(), backend);
            assertInstanceOf(List.class, resumed.getEmailApprovalGate().get("readOnlyTools"), backend);
            Map<String, Context> member = new HashMap<>();
            EmailApprovalGate.putGate(member, resumed.getEmailApprovalGate());
            assertEquals(EmailApprovalGate.startContextValue(gate).getValue(), member.get(EmailApprovalGate.CONTEXT_KEY).getValue(), backend);
        }

        var plain = discussion();
        store.create(plain);
        assertNull(store.read(plain.getId()).getEmailApprovalGate(), backend);
    }
}
