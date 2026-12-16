/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.perf;

import ai.labs.eddi.datastore.bootstrap.PersistenceModule;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.ConversationMemoryStoreTestAccess;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.BsonBinaryWriter;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.bson.codecs.Codec;
import org.bson.codecs.EncoderContext;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.io.BasicOutputBuffer;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Item 1 microbenchmark: the append's update from the snapshot to the bytes the
 * driver puts on the wire — today's tree path (encode into a BsonDocument tree,
 * Updates.combine, render, encode the rendered tree) against the raw path
 * (encode to bytes once, cut the update out, pipe it). Run from the test
 * classpath with
 * {@code java -cp ... ai.labs.eddi.perf.AppendEncodingBenchmark}. Not a test.
 */
@SuppressWarnings("unchecked")
public final class AppendEncodingBenchmark {

    private static volatile long sink;

    public static void main(String[] args) {
        CodecRegistry registry = PersistenceModule.createCodecRegistry(PersistenceModule.createBsonObjectMapper());
        MongoDatabase database = mock(MongoDatabase.class);
        when(database.withReadPreference(ReadPreference.primary())).thenReturn(database);
        MongoCollection<Document> documents = mock(MongoCollection.class);
        MongoCollection<ConversationMemorySnapshot> objects = mock(MongoCollection.class);
        when(database.getCollection("conversationmemories", Document.class)).thenReturn(documents);
        when(database.getCollection("conversationmemories", ConversationMemorySnapshot.class)).thenReturn(objects);
        when(objects.getCodecRegistry()).thenReturn(registry);
        ConversationMemoryStore store = new ConversationMemoryStore(database);
        Codec<BsonDocument> documentCodec = registry.get(BsonDocument.class);
        Codec<RawBsonDocument> rawCodec = registry.get(RawBsonDocument.class);
        Codec<ConversationMemorySnapshot> snapshotCodec = registry.get(ConversationMemorySnapshot.class);

        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 7;
        for (int steps : new int[]{10, 80}) {
            ConversationMemorySnapshot snapshot = convertConversationMemory(ConversationCorpus.memory(steps, 42));
            int baseline = steps - 1;
            int docBytes = new RawBsonDocument(snapshot, snapshotCodec).getByteBuffer().remaining();
            System.out.printf("%d steps, full document %d bytes%n", steps, docBytes);
            Runnable tree = () -> {
                BsonDocument encoded = ConversationMemoryStoreTestAccess.encodeWithTailOnly(store, snapshot, baseline);
                BsonDocument update = ConversationMemoryStoreTestAccess.treeAppendUpdate(encoded, null).toBsonDocument(BsonDocument.class, registry);
                BasicOutputBuffer out = new BasicOutputBuffer();
                documentCodec.encode(new BsonBinaryWriter(out), update, EncoderContext.builder().build());
                sink += out.getPosition();
            };
            Runnable raw = () -> {
                var update = ConversationMemoryStoreTestAccess
                        .rawAppendUpdate(ConversationMemoryStoreTestAccess.encodeWithTailOnlyRaw(store, snapshot, baseline), null);
                BasicOutputBuffer out = new BasicOutputBuffer();
                rawCodec.encode(new BsonBinaryWriter(out), update, EncoderContext.builder().build());
                sink += out.getPosition();
            };
            int iterations = 20_000;
            for (int w = 0; w < 3; w++) {
                time(tree, iterations);
                time(raw, iterations);
            }
            for (int r = 1; r <= rounds; r++) {
                double t = time(tree, iterations);
                double n = time(raw, iterations);
                System.out.printf("  round %d: tree %.2f us/op, raw %.2f us/op (%.1f%%)%n", r, t, n, 100.0 * (t - n) / t);
            }
        }
        System.out.println("sink " + sink);
    }

    private static double time(Runnable task, int iterations) {
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            task.run();
        }
        return (System.nanoTime() - start) / 1000.0 / iterations;
    }
}
