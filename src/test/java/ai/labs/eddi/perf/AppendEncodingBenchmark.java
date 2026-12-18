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
import com.mongodb.internal.connection.FieldTrackingBsonWriter;
import com.mongodb.internal.validator.MappedFieldNameValidator;
import com.mongodb.internal.validator.NoOpFieldNameValidator;
import com.mongodb.internal.validator.UpdateFieldNameValidator;
import org.bson.BsonBinaryWriter;
import org.bson.BsonBinaryWriterSettings;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.BsonWriterSettings;
import org.bson.RawBsonDocument;
import org.bson.codecs.Codec;
import org.bson.codecs.EncoderContext;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.io.BasicOutputBuffer;

import java.util.Map;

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

        int rounds = BenchmarkArgs.rounds(args, 7, AppendEncodingBenchmark.class);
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
            // End to end: the update object the collection hands the driver, encoded as the
            // sync driver 5.14 encodes the "u" field of an update command
            // (SplittablePayload.WriteRequestEncoder): codecRegistry.get(update.getClass())
            // into a FieldTrackingBsonWriter around the command's BsonBinaryWriter, whose
            // validator checks the update's top-level names (UpdateFieldNameValidator).
            Runnable e2eTree = () -> {
                BsonDocument encoded = ConversationMemoryStoreTestAccess.encodeWithTailOnly(store, snapshot, baseline);
                // Operations.bulkWrite: toBsonDocument(update) of the combined updates.
                BsonDocument update = ConversationMemoryStoreTestAccess.treeAppendUpdate(encoded, null).toBsonDocument(BsonDocument.class, registry);
                sink += driverEncode(registry, update);
            };
            Runnable e2eRaw = () -> {
                // A RawBsonDocument is its own toBsonDocument().
                BsonDocument update = ConversationMemoryStoreTestAccess
                        .rawAppendUpdate(ConversationMemoryStoreTestAccess.encodeWithTailOnlyRaw(store, snapshot, baseline), null)
                        .toBsonDocument(BsonDocument.class, registry);
                sink += driverEncode(registry, update);
            };
            int iterations = 20_000;
            for (int w = 0; w < 3; w++) {
                time(tree, iterations);
                time(raw, iterations);
                time(e2eTree, iterations);
                time(e2eRaw, iterations);
            }
            for (int r = 1; r <= rounds; r++) {
                double t = time(tree, iterations);
                double n = time(raw, iterations);
                double et = time(e2eTree, iterations);
                double en = time(e2eRaw, iterations);
                System.out.printf("  round %d: tree %.2f, raw %.2f us/op (%.1f%%); end-to-end tree %.2f, raw %.2f us/op (%.1f%%)%n", r, t, n,
                        100.0 * (t - n) / t, et, en, 100.0 * (et - en) / et);
            }
        }
        System.out.println("sink " + sink);
    }

    /** Writes {q: {}, u: update} the way the driver writes one update statement. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int driverEncode(CodecRegistry registry, BsonDocument update) {
        BasicOutputBuffer out = new BasicOutputBuffer();
        try (BsonBinaryWriter writer = new BsonBinaryWriter(new BsonWriterSettings(), new BsonBinaryWriterSettings(), out,
                new MappedFieldNameValidator(NoOpFieldNameValidator.INSTANCE, Map.of("u", new UpdateFieldNameValidator())))) {
            writer.writeStartDocument();
            writer.writeName("q");
            writer.writeStartDocument();
            writer.writeEndDocument();
            writer.writeName("u");
            Codec codec = registry.get(update.getClass());
            FieldTrackingBsonWriter tracking = new FieldTrackingBsonWriter(writer);
            codec.encode(tracking, update, EncoderContext.builder().build());
            if (!tracking.hasWrittenField()) {
                throw new IllegalStateException("empty update");
            }
            writer.writeEndDocument();
        }
        return out.getPosition();
    }

    private static double time(Runnable task, int iterations) {
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            task.run();
        }
        return (System.nanoTime() - start) / 1000.0 / iterations;
    }
}
