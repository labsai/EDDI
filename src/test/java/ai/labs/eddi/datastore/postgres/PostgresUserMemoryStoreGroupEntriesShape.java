/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import java.util.List;

/** Hands the PostgreSQL store's package-private queries to a test elsewhere. */
public final class PostgresUserMemoryStoreGroupEntriesShape {

    private PostgresUserMemoryStoreGroupEntriesShape() {
    }

    /** The query of the group's entries. */
    public static String query(List<String> groupIds, boolean verifyingReader, boolean includeTainted) {
        return PostgresUserMemoryStore.groupEntriesQuery(groupIds, verifyingReader, includeTainted);
    }

    /** The ordinary recall query the group's is built on. */
    public static String recallQuery(List<String> groupIds, boolean verifyingReader, boolean includeTainted) {
        return PostgresUserMemoryStore.withOriginClause(
                PostgresUserMemoryStore.buildVisibilityQuery(groupIds, verifyingReader) + PostgresUserMemoryStore.NOT_A_DOCUMENT_CARD,
                includeTainted);
    }
}
