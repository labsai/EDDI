/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.mongo;

import com.mongodb.MongoClientSettings;
import org.bson.BsonDocument;
import org.bson.conversions.Bson;

import java.util.List;

/** Renders the MongoDB store's package-private filters for a test elsewhere. */
public final class MongoUserMemoryStoreGroupEntriesShape {

    private MongoUserMemoryStoreGroupEntriesShape() {
    }

    private static String render(Bson filter) {
        return filter.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
    }

    /** The filter of the group's entries. */
    public static String filter(String userId, String agentId, List<String> groupIds, boolean includeTainted, boolean verifyingReader) {
        return render(MongoUserMemoryStore.groupEntriesFilter(userId, agentId, groupIds, includeTainted, verifyingReader));
    }

    /** The ordinary recall filter the group's is built on. */
    public static String recallFilter(String userId, String agentId, List<String> groupIds, boolean includeTainted, boolean verifyingReader) {
        return render(MongoUserMemoryStore.withOriginFilter(MongoUserMemoryStore.buildVisibilityFilter(userId, agentId, groupIds, verifyingReader),
                includeTainted));
    }
}
