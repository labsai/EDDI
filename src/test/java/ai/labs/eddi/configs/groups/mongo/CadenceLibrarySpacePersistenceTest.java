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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The team whose library a cadence run may read, through the real stores: the
 * run is created without it, and a leg that goes on after an approval reads
 * what the pause stored, on MongoDB and PostgreSQL alike.
 */
@DisplayName("Library space of a cadence run — store round trip (MongoDB and PostgreSQL)")
class CadenceLibrarySpacePersistenceTest extends MongoTestBase {

    static Stream<Arguments> conversationStores() {
        Supplier<GroupConversationStore> mongo = () -> new GroupConversationStore(new MongoResourceStorageFactory(getDatabase()), documentBuilder);
        Supplier<GroupConversationStore> postgres = () -> new GroupConversationStore(
                new PostgresResourceStorageFactory(PostgresTestBase.createDataSourceInstance(), jsonSerialization), null);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("the space survives a pause's conditional write; a run without one reads none")
    void spaceSurvivesThePause(String backend, Supplier<GroupConversationStore> factory) throws Exception {
        GroupConversationStore store = factory.get();
        for (String space : new String[]{"team:engineering%2Fbackend", null}) {
            var running = new GroupConversation();
            running.setGroupId("g-1");
            running.setState(GroupConversationState.IN_PROGRESS);
            store.create(running);
            assertNull(store.read(running.getId()).getCadenceLibrarySpace(), backend);

            running.setRequiresGroupLease(true);
            running.setCadenceLibrarySpace(space);
            running.setState(GroupConversationState.AWAITING_APPROVAL);
            store.updateIfState(running, GroupConversationState.IN_PROGRESS);

            GroupConversation resumed = store.read(running.getId());
            assertTrue(resumed.isRequiresGroupLease(), backend);
            assertEquals(space, resumed.getCadenceLibrarySpace(), backend);
        }
    }
}
