/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.EvidenceSheetStoreContract;
import ai.labs.eddi.configs.groups.IEvidenceSheetStore;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeAll;

class EvidenceSheetStorePostgresIT extends EvidenceSheetStoreContract {

    private static EvidenceSheetStore store;

    @BeforeAll
    static void start() {
        var mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        SerializationCustomizer.configureObjectMapper(mapper, false);
        var json = new JsonSerialization(mapper);
        store = new EvidenceSheetStore(new PostgresResourceStorageFactory(PostgresTestBase.createDataSourceInstance(), json),
                new DocumentBuilder(json));
    }

    @Override
    protected IEvidenceSheetStore store() {
        return store;
    }
}
