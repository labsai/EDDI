/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.refs;

import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TeamsConversationReferenceStorePostgresContainerTest extends PostgresTestBase {

    @Test
    @DisplayName("PostgreSQL: deleting a conversation removes its thread rows and nothing a wildcard reading of the id would match")
    void deleteConversation() {
        TeamsReferenceDeletionContract.check(new PostgresTeamsConversationReferenceStore(createDataSourceInstance()));
    }
}
