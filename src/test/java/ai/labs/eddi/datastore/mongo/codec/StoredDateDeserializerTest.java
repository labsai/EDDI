/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo.codec;

import ai.labs.eddi.datastore.bootstrap.PersistenceModule;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.deser.DefaultDeserializationContext;
import com.fasterxml.jackson.databind.util.StdDateFormat;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import org.bson.BsonDateTime;
import org.bson.BsonDocument;
import org.bson.BsonInt64;
import org.bson.BsonNull;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fast path of {@link StoredDateDeserializer} must answer exactly what the
 * standard date deserializer answers — same instant, or the same exception type
 * — for the shape the BSON mapper writes and for everything else.
 */
class StoredDateDeserializerTest {

    /** The production BSON mapper, with the fast path. */
    private static final ObjectMapper FAST = PersistenceModule.createBsonObjectMapper();
    /** The same configuration without it: Jackson's own date deserializer. */
    private static final ObjectMapper STANDARD = standardBsonMapper();

    public static class Holder {
        public Date d;
    }

    public static class Formatted {
        @JsonFormat(pattern = "dd.MM.yyyy HH:mm", timezone = "Europe/Vienna")
        public Date d;
    }

    private static ObjectMapper standardBsonMapper() {
        BsonFactory bsonFactory = new BsonFactory();
        bsonFactory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        var mapper = new ObjectMapper(bsonFactory);
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(mapper);
        return mapper;
    }

    private static final Pattern WRITTEN = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\+00:00");

    @Test
    @DisplayName("the mapper writes dates in exactly the shape the fast path reads, and the fast path takes it")
    void writtenShapeIsTheFastShape() throws Exception {
        for (long millis : new long[]{0L, 1_765_000_000_000L, 1_765_000_000_123L, -1L, 253_402_300_799_999L, -11_000_000_000_000L}) {
            Holder holder = new Holder();
            holder.d = new Date(millis);
            String written = FAST.readTree(FAST.writeValueAsBytes(holder)).get("d").asText();
            assertTrue(WRITTEN.matcher(written).matches(), written);
            assertEquals(millis, StoredDateDeserializer.parse(written), written);
        }
    }

    @Test
    @DisplayName("the year-1600 boundary: the first millisecond of 1600 takes the fast path, the last of 1599 delegates; both as Jackson reads them")
    void yearSixteenHundredBoundary() {
        long first = -11_676_096_000_000L;
        assertEquals(first, StoredDateDeserializer.parse("1600-01-01T00:00:00.000+00:00"));
        assertEquals(first + 1, StoredDateDeserializer.parse("1600-01-01T00:00:00.001+00:00"));
        assertEquals(Long.MIN_VALUE, StoredDateDeserializer.parse("1599-12-31T23:59:59.999+00:00"));
        for (String text : List.of("1600-01-01T00:00:00.000+00:00", "1600-01-01T00:00:00.001+00:00", "1599-12-31T23:59:59.999+00:00")) {
            assertSame(new BsonDocument("d", new BsonString(text)), Holder.class);
        }
        assertEquals(first - 1, outcome(FAST, bytes(new RawBsonDocument(new BsonDocument("d", new BsonString("1599-12-31T23:59:59.999+00:00")),
                new BsonDocumentCodec())), Holder.class));
    }

    @Test
    @DisplayName("the production BSON mapper reads java.util.Date with the fast-path deserializer")
    void productionMapperUsesTheFastPath() throws Exception {
        var context = ((DefaultDeserializationContext) FAST.getDeserializationContext()).createInstance(FAST.getDeserializationConfig(),
                null, null);
        assertInstanceOf(StoredDateDeserializer.class, context.findRootValueDeserializer(FAST.constructType(Date.class)));
        Holder holder = FAST.readValue(FAST.writeValueAsBytes(Map.of("d", "2026-11-18T11:47:19.620+00:00")), Holder.class);
        assertEquals(1_795_002_439_620L, holder.d.getTime());
    }

    @Test
    @DisplayName("what the production mapper writes is written the same with or without the fast path")
    void writingIsUnchanged() throws Exception {
        Holder holder = new Holder();
        holder.d = new Date(1_765_000_000_123L);
        assertEquals(new String(STANDARD.writeValueAsBytes(holder), StandardCharsets.ISO_8859_1),
                new String(FAST.writeValueAsBytes(holder), StandardCharsets.ISO_8859_1));
    }

    static Stream<String> strings() {
        List<String> corpus = new ArrayList<>(List.of(
                "2026-11-18T11:47:19.620+00:00", "2026-11-18T11:47:19.000+00:00", "2024-02-29T23:59:59.999+00:00",
                "1970-01-01T00:00:00.000+00:00", "1969-12-31T23:59:59.999+00:00", "1600-01-01T00:00:00.000+00:00",
                "9999-12-31T23:59:59.999+00:00",
                // other ISO forms the standard accepts
                "2026-11-18T11:47:19+00:00", "2026-11-18T11:47:19.620Z", "2026-11-18T11:47:19Z", "2026-11-18T11:47:19.620+0000",
                "2026-11-18T11:47:19.620+01:00", "2026-11-18T11:47:19.620-05:30", "2026-11-18T11:47:19.62+00:00",
                "2026-11-18T11:47:19.6200+00:00", "2026-11-18", "2026-11-18T11:47:19.620",
                // lenient or out of range
                "2023-02-29T10:00:00.000+00:00", "2026-02-30T10:00:00.000+00:00", "2026-13-01T10:00:00.000+00:00",
                "2026-00-10T10:00:00.000+00:00", "2026-11-00T10:00:00.000+00:00", "2026-11-18T24:00:00.000+00:00",
                "2026-11-18T23:60:00.000+00:00", "2026-11-18T23:59:60.000+00:00", "1582-10-10T00:00:00.000+00:00",
                "1500-01-01T00:00:00.000+00:00", "0001-01-01T00:00:00.000+00:00",
                // not a date
                "", "   ", " 2026-11-18T11:47:19.620+00:00", "2026-11-18T11:47:19.620+00:00 ", "garbage", "2026-1a-18T11:47:19.620+00:00",
                "2026-11-18T11:47:19.6x0+00:00", "2026-11-18T-1:47:19.620+00:00", "2026-11-18X11:47:19.620+00:00",
                "２026-11-18T11:47:19.620+00:00", "1765000000000"));
        Random random = new Random(7);
        for (int i = 0; i < 2000; i++) {
            long millis = -10_000_000_000_000L + (long) (random.nextDouble() * 260_000_000_000_000L);
            corpus.add(new StdDateFormat().format(new Date(millis)));
        }
        return corpus.stream();
    }

    @ParameterizedTest
    @MethodSource("strings")
    @DisplayName("a string decodes to the same instant, or fails with the same exception type")
    void sameAsStandardForStrings(String text) {
        assertSame(new BsonDocument("d", new BsonString(text)), Holder.class);
    }

    static Stream<BsonValue> nonStrings() {
        return Stream.of(new BsonInt64(1_765_000_000_123L), new BsonInt64(-5L), new BsonDateTime(1_765_000_000_123L), new BsonDateTime(-1L),
                new BsonNull(), new BsonDocument("x", new BsonInt64(1)));
    }

    @ParameterizedTest
    @MethodSource("nonStrings")
    @DisplayName("numbers, BSON datetimes, null and documents decode as before")
    void sameAsStandardForOtherTokens(BsonValue value) {
        assertSame(new BsonDocument("d", value), Holder.class);
    }

    @Test
    @DisplayName("a @JsonFormat pattern still goes through the standard deserializer")
    void customFormatUntouched() {
        assertSame(new BsonDocument("d", new BsonString("18.11.2026 12:47")), Formatted.class);
        assertSame(new BsonDocument("d", new BsonString("2026-11-18T11:47:19.620+00:00")), Formatted.class);
    }

    @Test
    @DisplayName("the fast path is taken for the written shape and refuses everything it would get wrong")
    void fastPathScope() {
        assertNotEquals(Long.MIN_VALUE, StoredDateDeserializer.parse("2026-11-18T11:47:19.620+00:00"));
        for (String text : List.of("2026-02-30T10:00:00.000+00:00", "2026-11-18T24:00:00.000+00:00", "1500-01-01T00:00:00.000+00:00",
                "2026-11-18T11:47:19.620+01:00", "2026-11-18T11:47:19.620Z", "2026-11-18T-1:47:19.620+00:00")) {
            assertEquals(Long.MIN_VALUE, StoredDateDeserializer.parse(text), text);
        }
    }

    private static void assertSame(BsonDocument document, Class<?> type) {
        byte[] bytes = bytes(new RawBsonDocument(document, new BsonDocumentCodec()));
        Object expected = outcome(STANDARD, bytes, type);
        Object actual = outcome(FAST, bytes, type);
        assertEquals(expected, actual, document.toJson());
    }

    /** The decoded epoch millis (or null), or the exception class. */
    private static Object outcome(ObjectMapper mapper, byte[] bytes, Class<?> type) {
        try {
            Object value = mapper.readValue(bytes, type);
            Date date = value instanceof Holder h ? h.d : ((Formatted) value).d;
            return date == null ? "null" : date.getTime();
        } catch (Exception e) {
            return e.getClass();
        }
    }

    private static byte[] bytes(RawBsonDocument document) {
        ByteBuffer buffer = document.getByteBuffer().asNIO();
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }
}
