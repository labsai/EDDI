/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.mongo;

import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PersonalKnowledgeBaseStoreMongoContainerTest extends MongoTestBase {

    private RagStore store;

    @BeforeEach
    void setUp() {

        store = new RagStore(new MongoResourceStorageFactory(getDatabase()), documentBuilder);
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
        PersonalKnowledgeBaseStoreChecks
                .staleUpdate(new PersonalKnowledgeBaseStoreChecks.Racing(new MongoResourceStorageFactory(getDatabase()), documentBuilder), store);
    }

    @Test
    @DisplayName("an erasure does not roll back an update that landed while it read")
    void holdAfterAnUpdate() throws Exception {
        PersonalKnowledgeBaseStoreChecks.holdAfterAnUpdate(
                new PersonalKnowledgeBaseStoreChecks.Racing(new MongoResourceStorageFactory(getDatabase()), documentBuilder), store);
    }
}
