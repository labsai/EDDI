/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TeamsReplyStoreMongoContainerTest extends MongoTestBase {

    @Test
    @DisplayName("MongoDB: a reply is found by its key until it expires, replaced in place, and erased by user")
    void contract() {
        TeamsReplyStoreContract.check(new MongoTeamsReplyStore(getDatabase()));
    }
}
