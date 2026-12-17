/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.perf;

import ai.labs.eddi.datastore.bootstrap.PersistenceModule;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;

import java.util.Arrays;
import java.util.List;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;

/**
 * Item 5 microbenchmark: decoding a stored conversation document with the Mongo
 * codec's mapper. Variants, alternated per round:
 * <ul>
 * <li>{@code std} — Jackson's date deserializer, bson4jackson's string decoding
 * (the path before item 5);</li>
 * <li>{@code date} — the production mapper (item 5's date fast path).</li>
 * </ul>
 * Run with
 * {@code java -cp <test classpath> ai.labs.eddi.perf.DecodeBenchmark [rounds]}.
 * Not a test.
 */
public final class DecodeBenchmark {

    private static volatile long sink;

    public static void main(String[] args) throws Exception {
        ObjectMapper production = PersistenceModule.createBsonObjectMapper();
        ObjectReader std = configure(new ObjectMapper(bsonFactory(new BsonFactory())), false).readerFor(ConversationMemorySnapshot.class);
        ObjectReader date = production.readerFor(ConversationMemorySnapshot.class);

        int rounds = BenchmarkArgs.rounds(args, 7, DecodeBenchmark.class);
        for (int steps : new int[]{10, 80}) {
            byte[] bytes = production.writeValueAsBytes(convertConversationMemory(ConversationCorpus.memory(steps, 42)));
            System.out.printf("%d steps, document %d bytes%n", steps, bytes.length);
            // Equality: both decode to the same snapshot, re-encoded byte for byte.
            byte[] a = production.writeValueAsBytes(std.readValue(bytes));
            byte[] b = production.writeValueAsBytes(date.readValue(bytes));
            System.out.printf("  equal: %s%n", Arrays.equals(a, b));
            int iterations = steps == 10 ? 4000 : 500;
            List<ObjectReader> readers = List.of(std, date);
            for (int w = 0; w < 3; w++) {
                for (ObjectReader reader : readers) {
                    time(reader, bytes, iterations);
                }
            }
            for (int r = 1; r <= rounds; r++) {
                double ts = time(std, bytes, iterations);
                double td = time(date, bytes, iterations);
                System.out.printf("  round %d: std %.1f us, date %.1f us (%.1f%%)%n", r, ts, td, 100.0 * (ts - td) / ts);
            }
        }
        System.out.println("sink " + sink);
    }

    static BsonFactory bsonFactory(BsonFactory factory) {
        factory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        return factory;
    }

    /** The production configuration, with or without the date fast path. */
    static ObjectMapper configure(ObjectMapper mapper, boolean fastDates) {
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(mapper);
        if (fastDates) {
            mapper.registerModule(PersistenceModule.storedDateModule());
        }
        return mapper;
    }

    private static double time(ObjectReader reader, byte[] bytes, int iterations) throws Exception {
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            ConversationMemorySnapshot snapshot = reader.readValue(bytes);
            sink += snapshot.getConversationSteps().size();
        }
        return (System.nanoTime() - start) / 1000.0 / iterations;
    }
}
