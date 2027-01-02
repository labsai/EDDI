/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.refs;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TeamsConversationReferenceStoreMongoContainerTest extends MongoTestBase {

    @Test
    @DisplayName("MongoDB: deleting a conversation removes its thread rows and nothing a pattern reading of the id would match")
    void deleteConversation() {
        TeamsReferenceDeletionContract.check(new MongoTeamsConversationReferenceStore(getDatabase()));
    }
}
