/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.memory.model.MemoryCheckpoint;
import ai.labs.eddi.engine.org.OrgCollections;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.BsonDocument;
import org.bson.BsonDocumentWrapper;
import org.bson.conversions.Bson;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * MongoDB implementation of {@link IConversationCheckpointStore}.
 * <p>
 * Stores checkpoints in a dedicated {@code conversation_checkpoints} collection
 * with one compound index on {@code conversationId} (ascending) and
 * {@code createdAt} (descending). Lookups by {@code checkpointId} are not
 * indexed.
 *
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class MongoConversationCheckpointStore implements IConversationCheckpointStore {

    private static final Logger LOGGER = Logger.getLogger(MongoConversationCheckpointStore.class);
    private static final String COLLECTION_NAME = "conversation_checkpoints";
    private static final String KEY_CHECKPOINT_ID = "checkpointId";
    private static final String KEY_CONVERSATION_ID = "conversationId";
    private static final String KEY_CREATED_AT = "createdAt";

    private final MongoCollection<MemoryCheckpoint> collection;

    @Inject
    public MongoConversationCheckpointStore(MongoDatabase database) {
        this.collection = database.getCollection(COLLECTION_NAME, MemoryCheckpoint.class);
        collection.createIndex(Indexes.compoundIndex(
                Indexes.ascending(KEY_CONVERSATION_ID),
                Indexes.descending(KEY_CREATED_AT)));
    }

    @Override
    public void create(MemoryCheckpoint checkpoint) {
        // The record has no org field: encode it as the typed insert would, then stamp
        // the bound org on the document (plan §8.1).
        BsonDocument document = BsonDocumentWrapper.asBsonDocument(checkpoint, collection.getCodecRegistry());
        collection.withDocumentClass(BsonDocument.class).insertOne(OrgCollections.stamp(document.clone()));
    }

    /**
     * Every filter on the checkpoints goes through {@link OrgCollections#filter}.
     */
    private static Bson scoped(Bson filter) {
        return OrgCollections.filter(filter);
    }

    @Override
    public List<MemoryCheckpoint> findByConversationId(String conversationId, int limit) {
        List<MemoryCheckpoint> results = new ArrayList<>();
        collection.find(scoped(Filters.eq(KEY_CONVERSATION_ID, conversationId)))
                .sort(Sorts.descending(KEY_CREATED_AT))
                .limit(limit)
                .forEach(results::add);
        return results;
    }

    @Override
    public MemoryCheckpoint findById(String checkpointId) {
        return collection.find(scoped(Filters.eq(KEY_CHECKPOINT_ID, checkpointId))).first();
    }

    @Override
    public void deleteById(String checkpointId) {
        collection.deleteOne(scoped(Filters.eq(KEY_CHECKPOINT_ID, checkpointId)));
    }

    @Override
    public int pruneOldest(String conversationId, int keepCount) {
        // Find the IDs to keep (newest N)
        List<String> keepIds = new ArrayList<>();
        collection.find(scoped(Filters.eq(KEY_CONVERSATION_ID, conversationId)))
                .sort(Sorts.descending(KEY_CREATED_AT))
                .limit(keepCount)
                .forEach(ckpt -> keepIds.add(ckpt.checkpointId()));

        if (keepIds.isEmpty()) {
            return 0;
        }

        // Delete all except the kept ones
        long deleted = collection.deleteMany(scoped(
                Filters.and(
                        Filters.eq(KEY_CONVERSATION_ID, conversationId),
                        Filters.nin(KEY_CHECKPOINT_ID, keepIds))))
                .getDeletedCount();

        if (deleted > 0) {
            LOGGER.debugf("Pruned %d checkpoints for conversation '%s' (keeping %d)", (Object) deleted, sanitize(conversationId), keepCount);
        }

        return (int) deleted;
    }

    @Override
    public long deleteByConversationId(String conversationId) {
        return collection.deleteMany(scoped(Filters.eq(KEY_CONVERSATION_ID, conversationId))).getDeletedCount();
    }
}
