/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import org.bson.BsonDocument;
import org.bson.RawBsonDocument;
import org.bson.conversions.Bson;

/**
 * Package-private store internals for the tests outside its package and the
 * microbenchmarks in {@code ai.labs.eddi.perf}. Test sources only.
 */
public final class ConversationMemoryStoreTestAccess {

    private ConversationMemoryStoreTestAccess() {
    }

    public static BsonDocument encodeWithTailOnly(ConversationMemoryStore store, ConversationMemorySnapshot snapshot, int baseline) {
        return store.encodeWithTailOnly(snapshot, baseline);
    }

    public static RawBsonDocument encodeWithTailOnlyRaw(ConversationMemoryStore store, ConversationMemorySnapshot snapshot, int baseline) {
        return store.encodeWithTailOnlyRaw(snapshot, baseline);
    }

    public static Bson treeAppendUpdate(BsonDocument encoded, Long fenceToken) {
        return ConversationMemoryStore.treeAppendUpdate(encoded, fenceToken);
    }

    public static RawBsonDocument rawAppendUpdate(RawBsonDocument encoded, Long fenceToken) {
        return ConversationMemoryStore.rawAppendUpdate(encoded, fenceToken).update();
    }

    /** The {@code tailBytes} the raw append computes for {@code snapshot}. */
    public static long rawAppendTailBytes(ConversationMemoryStore store, ConversationMemorySnapshot snapshot, int baseline) {
        return ConversationMemoryStore.rawAppendUpdate(store.encodeWithTailOnlyRaw(snapshot, baseline), snapshot.getFenceToken()).tailBytes();
    }

    /**
     * The tail size as the tree path computed it ({@code bsonSize} of the two
     * encoded tails): an expectation independent of the raw path's arithmetic.
     */
    public static long treeTailBytes(ConversationMemoryStore store, ConversationMemorySnapshot snapshot, int baseline) {
        return ConversationMemoryStore.treeTailBytes(store.encodeWithTailOnly(snapshot, baseline));
    }
}
