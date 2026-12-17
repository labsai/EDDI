/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.bootstrap;

import ai.labs.eddi.datastore.mongo.MongoDriverInfoFactory;
import ai.labs.eddi.datastore.mongo.PoolWaitListener;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.mongo.codec.StoredDateDeserializer;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoDriverInformation;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import jakarta.annotation.PreDestroy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.mongodb.MongoMetricsConnectionPoolListener;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.Produces;
import org.bson.BsonInvalidOperationException;
import org.bson.BsonReader;
import org.bson.BsonWriter;
import org.bson.codecs.*;
import org.bson.codecs.configuration.CodecRegistry;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Date;
import java.util.concurrent.TimeUnit;
import io.quarkus.arc.DefaultBean;

import static org.bson.codecs.configuration.CodecRegistries.*;

/**
 * MongoDB persistence module. Produces the {@link MongoDatabase} CDI bean.
 * <p>
 * Annotated {@code @DefaultBean} so it yields to the PostgreSQL datastore layer
 * when the {@code postgres} profile is active. CDI lazy initialization ensures
 * {@code MongoDatabase} is never created if no active bean injects it.
 * <p>
 * <b>Every read goes to the replica-set primary</b>
 * ({@link ReadPreference#primary()}), whatever the connection string says. The
 * client used to read from the nearest member, and on a replica set with
 * readable secondaries any read could land on a member that had not yet applied
 * a write made a moment earlier: a conversation created a moment ago resolved
 * as soft-deleted and was ended (HTTP 410), and the vault refused to start
 * because its own salt upsert read back as absent. Dozens of stores had opted
 * into primary reads one at a time; reading one's own writes is the rule in
 * EDDI, not the exception, so it is the default. A read that may be stale and
 * is worth taking off the primary names its read preference explicitly, and
 * {@code MongoReadPreferenceGuardTest} requires that to be allow-listed with
 * the reason.
 *
 * @author ginccc
 */
@ApplicationScoped
@DefaultBean
public class PersistenceModule {

    private static final MongoDriverInformation DRIVER_INFO = MongoDriverInfoFactory.build();
    private static final Logger LOGGER = Logger.getLogger(PersistenceModule.class);

    private volatile MongoClient mongoClient;

    /**
     * How long an operation waits for a pooled connection before it fails. The
     * driver's own default is two minutes, twice the turn timeout: a saturated pool
     * then holds turns long after their callers have given up. A
     * {@code waitQueueTimeoutMS} in the connection string wins over this.
     */
    @ConfigProperty(name = "eddi.mongodb.max-wait-time-ms", defaultValue = "10000")
    long maxWaitTimeMs = 10000;

    @Produces
    @ApplicationScoped
    @DefaultBean
    public MongoDatabase provideMongoDB(@ConfigProperty(name = "mongodb.connectionString") String connectionString,
                                        @ConfigProperty(name = "mongodb.database") String database,
                                        MeterRegistry meterRegistry) {
        MongoClient client = MongoClients.create(buildMongoClientOptions(ReadPreference.primary(), connectionString, meterRegistry),
                DRIVER_INFO);
        this.mongoClient = client;

        return client.getDatabase(database);
    }

    /**
     * Closes the client when the CDI container shuts down — AFTER every
     * {@code ShutdownEvent} observer has returned, so the graceful drain
     * ({@code GracefulShutdownService}) still has a database to finish its turns
     * against.
     * <p>
     * It used to be a JVM shutdown hook. JVM hooks run concurrently with Quarkus'
     * own, so SIGTERM closed the client at the very moment the drain began: every
     * turn still running failed with "state should be: open", the drain waited out
     * its whole timeout for turns that could no longer finish, and a rolling update
     * turned in-flight requests into 500s.
     */
    @PreDestroy
    void closeMongoClient() {
        MongoClient client = this.mongoClient;
        if (client == null) {
            return;
        }
        try {
            client.close();
        } catch (RuntimeException e) {
            LOGGER.warn("MongoClient did not stop as expected", e);
        }
    }

    /**
     * The mapper behind every Jackson-encoded MongoDB document: BSON via
     * bson4jackson, dates written as ISO-8601 strings. Public so tests and
     * benchmarks run against exactly this configuration instead of a copy of it.
     */
    public static ObjectMapper createBsonObjectMapper() {
        BsonFactory bsonFactory = new BsonFactory();
        bsonFactory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        var objectMapper = new ObjectMapper(bsonFactory);
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(objectMapper);
        objectMapper.registerModule(storedDateModule());
        return objectMapper;
    }

    /**
     * Reads the dates this mapper writes with a fixed-format fast path
     * ({@link StoredDateDeserializer}); every other date form falls back to
     * Jackson's own deserializer. Writing is unchanged.
     */
    public static SimpleModule storedDateModule() {
        return new SimpleModule("eddi-stored-dates").addDeserializer(Date.class, new StoredDateDeserializer());
    }

    /** The client's codec registry around {@code bsonObjectMapper}. */
    public static CodecRegistry createCodecRegistry(ObjectMapper bsonObjectMapper) {
        return fromRegistries(MongoClientSettings.getDefaultCodecRegistry(),
                fromCodecs(new URIStringCodec(), new RawBsonDocumentCodec()), fromProviders(new ValueCodecProvider(), new BsonValueCodecProvider(),
                        new DocumentCodecProvider(), new IterableCodecProvider(), new MapCodecProvider(), new JacksonProvider(bsonObjectMapper)));
    }

    private MongoClientSettings buildMongoClientOptions(ReadPreference readPreference, String connectionString, MeterRegistry meterRegistry) {

        CodecRegistry codecRegistry = createCodecRegistry(createBsonObjectMapper());

        ConnectionString parsedConnectionString = new ConnectionString(connectionString);
        return MongoClientSettings.builder().applyConnectionString(parsedConnectionString).codecRegistry(codecRegistry)
                .writeConcern(WriteConcern.MAJORITY).readPreference(readPreference)
                // This client is built here, not by the quarkus-mongodb-client
                // extension, so quarkus.mongodb.metrics.enabled never reached it and
                // the dashboards' connection-pool panels had no series to show. The
                // pool listener adds a handful of gauges per server (size,
                // checked out, wait queue); the per-command listener is left out on
                // purpose — it adds a timer per command and collection.
                .applyToConnectionPoolSettings(pool -> {
                    pool.addConnectionPoolListener(new MongoMetricsConnectionPoolListener(meterRegistry));
                    pool.addConnectionPoolListener(new PoolWaitListener(meterRegistry));
                    if (parsedConnectionString.getMaxWaitTime() == null && maxWaitTimeMs > 0) {
                        pool.maxWaitTime(maxWaitTimeMs, TimeUnit.MILLISECONDS);
                    }
                })
                .build();
    }

    public static class URIStringCodec implements Codec<URI> {

        @Override
        public Class<URI> getEncoderClass() {
            return URI.class;
        }

        @Override
        public void encode(BsonWriter writer, URI value, EncoderContext encoderContext) {
            writer.writeString(value.toString());
        }

        @Override
        public URI decode(BsonReader reader, DecoderContext decoderContext) {
            String uriString = reader.readString();
            try {
                return new URI(uriString);
            } catch (URISyntaxException e) {
                throw new BsonInvalidOperationException(String.format("Cannot create URI from string '%s'", uriString));

            }
        }
    }
}
