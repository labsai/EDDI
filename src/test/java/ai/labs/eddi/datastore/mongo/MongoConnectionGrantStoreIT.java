/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.connections.grants.ConnectionGrantCredentialBindingContract;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.connections.grants.MongoConnectionGrantStore;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link MongoConnectionGrantStore}'s credential binding against a real
 * MongoDB.
 */
@DisplayName("Connection grant credential binding (MongoDB)")
class MongoConnectionGrantStoreIT extends MongoTestBase implements ConnectionGrantCredentialBindingContract {

    private IConnectionGrantStore store;

    @BeforeEach
    void setUp() {
        dropCollections("connection_grants");
        store = new MongoConnectionGrantStore(getDatabase());
    }

    @Override
    public IConnectionGrantStore grants() {
        return store;
    }

    @Test
    @DisplayName("a document written before the binding existed reads as unbound")
    void legacyDocumentReadsAsUnbound() {
        getDatabase().getCollection("connection_grants")
                .insertOne(new Document("tenantId", TENANT).append("connectionName", CONNECTION).append("principal", PRINCIPAL)
                        .append("encryptedAccessToken", "cipher-legacy").append("accessTokenIv", "iv-legacy").append("status", "ACTIVE")
                        .append("version", 3L));

        assertNull(store.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow().getCredentialBinding());
    }
}
