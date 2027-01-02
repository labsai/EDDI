/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.EvidenceSheetStoreContract;
import ai.labs.eddi.configs.groups.IEvidenceSheetStore;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class EvidenceSheetStoreMongoIT extends EvidenceSheetStoreContract {

    @Container
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");

    private static MongoClient client;
    private static EvidenceSheetStore store;

    @BeforeAll
    static void start() {
        client = MongoClients.create(MONGO.getConnectionString());
        var mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        SerializationCustomizer.configureObjectMapper(mapper, false);
        store = new EvidenceSheetStore(new MongoResourceStorageFactory(client.getDatabase("eddi_test")),
                new DocumentBuilder(new JsonSerialization(mapper)));
    }

    @AfterAll
    static void stop() {
        client.close();
    }

    @Override
    protected IEvidenceSheetStore store() {
        return store;
    }
}
