/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.bootstrap;

import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.memory.ConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.ConversationDescriptorMemo;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.secrets.persistence.MongoSecretPersistence;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Read-your-own-write on a three-member replica set whose secondaries clients
 * can read from — the production topology — through the client
 * {@link PersistenceModule} builds.
 * <p>
 * One secondary has its replication frozen (the {@code stopReplProducer}
 * failpoint), so it is a readable member that never sees a write made during
 * the test: the worst case of replication lag, made deterministic. Writes still
 * get their majority from the primary and the other secondary. Each check
 * repeats {@value #ATTEMPTS} times, so a client that routes reads to any
 * secondary meets the frozen one: with {@code ReadPreference.nearest()} a third
 * of all reads go there, and every check below failed on that client.
 * <p>
 * The three {@code mongod} processes run in one container on fixed host ports
 * equal to their container ports, so the member names the replica set announces
 * ({@code localhost:<port>}) resolve from this JVM as well as between the
 * members.
 * <p>
 * That needs the Docker daemon on the machine running the tests (a local Docker
 * or a CI runner); a remote {@code DOCKER_HOST} would not work. The free ports
 * are chosen just before the container binds them, so another process could
 * take one in between; the window is short.
 */
@DisplayName("Read-your-own-write on a three-member replica set with readable secondaries")
class ReplicaSetReadYourOwnWritesIT {

    private static final int ATTEMPTS = 40;
    private static final String DB_NAME = "eddi_rs_test";

    private static GenericContainer<?> mongo;
    private static int[] ports;
    private static PersistenceModule persistenceModule;
    private static MongoDatabase database;
    private static DocumentBuilder documentBuilder;

    @BeforeAll
    static void startReplicaSet() throws Exception {
        ports = freePorts(3);
        String script = String.join(" && ", "mkdir -p /data/m0 /data/m1 /data/m2",
                mongod(0) + " --fork --logpath /data/m0.log",
                mongod(1) + " --fork --logpath /data/m1.log",
                "exec " + mongod(2));
        mongo = new GenericContainer<>("mongo:7.0.43").withCommand("bash", "-c", script)
                .waitingFor(Wait.forLogMessage(".*Waiting for connections.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
        List<String> bindings = new ArrayList<>();
        for (int port : ports) {
            bindings.add(port + ":" + port);
        }
        mongo.setPortBindings(bindings);
        mongo.start();

        // Member 0 is the primary; member 2 never stands for election, so freezing it
        // cannot cost the set its primary.
        shell(0, "rs.initiate({_id:'rs0',members:[{_id:0,host:'localhost:" + ports[0] + "',priority:2},{_id:1,host:'localhost:" + ports[1]
                + "',priority:1},{_id:2,host:'localhost:" + ports[2] + "',priority:0}]})");
        awaitState("PRIMARY,SECONDARY,SECONDARY");
        shell(2, "db.adminCommand({configureFailPoint:'stopReplProducer',mode:'alwaysOn'})");

        persistenceModule = new PersistenceModule();
        database = persistenceModule.provideMongoDB(
                "mongodb://localhost:" + ports[0] + ",localhost:" + ports[1] + ",localhost:" + ports[2] + "/?replicaSet=rs0", DB_NAME,
                new SimpleMeterRegistry());

        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        SerializationCustomizer.configureObjectMapper(objectMapper, false);
        documentBuilder = new DocumentBuilder(new JsonSerialization(objectMapper));
    }

    @AfterAll
    static void stopReplicaSet() {
        if (persistenceModule != null) {
            persistenceModule.closeMongoClient();
        }
        if (mongo != null) {
            mongo.stop();
        }
    }

    @Test
    @DisplayName("the frozen secondary really is readable and stale — otherwise every check below would pass vacuously")
    void frozenSecondaryIsStale() {
        String id = new ObjectId().toHexString();
        database.getCollection("rs_probe").insertOne(new Document("_id", id));
        try (MongoClient direct = MongoClients.create("mongodb://localhost:" + ports[2] + "/?directConnection=true&readPreference=secondary")) {
            assertNull(direct.getDatabase(DB_NAME).getCollection("rs_probe").find(new Document("_id", id)).first(),
                    "the frozen member replicated a write: the lag these tests depend on is gone");
        }
        try (MongoClient direct = MongoClients.create("mongodb://localhost:" + ports[1] + "/?directConnection=true&readPreference=secondary")) {
            assertTrue(awaitPresent(direct.getDatabase(DB_NAME), id), "the live secondary never replicated the write");
        }
    }

    @Test
    @DisplayName("a document is found right after it was written")
    void readsItsOwnInsert() {
        for (int i = 0; i < ATTEMPTS; i++) {
            String id = new ObjectId().toHexString();
            database.getCollection("rs_ryow").insertOne(new Document("_id", id));
            assertTrue(database.getCollection("rs_ryow").find(new Document("_id", id)).first() != null,
                    "attempt " + i + ": a document written a moment ago was not found");
        }
    }

    @Test
    @DisplayName("vault setMetaValueIfAbsent returns the value it just stored — the fresh-start 'no metadata store' failure")
    void vaultMetaInsertIsReadBack() {
        MongoSecretPersistence persistence = new MongoSecretPersistence(database);
        for (int i = 0; i < ATTEMPTS; i++) {
            String key = "rs-ryow-" + i + "-" + new ObjectId().toHexString();
            assertEquals("value-" + i, persistence.setMetaValueIfAbsent(key, "value-" + i),
                    "attempt " + i + ": the upsert was not read back; VaultSaltManager refuses to start on this");
        }
    }

    @Test
    @DisplayName("a live conversation is never resolved as soft-deleted — the HTTP 410 that ended live conversations")
    void liveConversationIsNotArchived() throws Exception {
        ConversationDescriptorStore store = new ConversationDescriptorStore(new MongoResourceStorageFactory(database), documentBuilder);
        for (int i = 0; i < ATTEMPTS; i++) {
            String conversationId = new ObjectId().toHexString();
            ConversationDescriptor descriptor = new ConversationDescriptor();
            descriptor.setUserId("rs-user");
            descriptor.setConversationState(ConversationState.READY);
            store.createDescriptor(conversationId, 0, descriptor);

            ConversationDescriptorMemo.Resolved resolved = ConversationDescriptorMemo.resolve(store, null, conversationId);
            assertFalse(resolved.archived(), "attempt " + i + ": a conversation created a moment ago was taken for a soft-deleted one; "
                    + "ConversationService.refuseIfSoftDeleted ends it and answers 410");
            assertTrue(resolved.descriptor() != null, "attempt " + i + ": a conversation created a moment ago was not found");
        }
    }

    private static String mongod(int member) {
        return "mongod --replSet rs0 --bind_ip_all --port " + ports[member] + " --dbpath /data/m" + member
                + " --oplogSize 64 --wiredTigerCacheSizeGB 0.25 --setParameter enableTestCommands=1";
    }

    private static String shell(int member, String js) throws IOException, InterruptedException {
        ExecResult result = mongo.execInContainer("mongosh", "--quiet", "--port", String.valueOf(ports[member]), "--eval", js);
        if (result.getExitCode() != 0) {
            throw new IllegalStateException("mongosh on member " + member + " failed: " + result.getStderr() + result.getStdout());
        }
        return result.getStdout().trim();
    }

    private static void awaitState(String expected) throws IOException, InterruptedException {
        String last = "";
        for (int i = 0; i < 120; i++) {
            try {
                last = shell(0, "rs.status().members.map(m => m.stateStr).join(',')");
                if (expected.equals(last)) {
                    return;
                }
            } catch (IllegalStateException e) {
                last = e.getMessage();
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("replica set did not reach " + expected + "; last: " + last);
    }

    private static boolean awaitPresent(MongoDatabase db, String id) {
        for (int i = 0; i < 100; i++) {
            if (db.getCollection("rs_probe").find(new Document("_id", id)).first() != null) {
                return true;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static int[] freePorts(int count) throws IOException {
        int[] result = new int[count];
        List<ServerSocket> sockets = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                ServerSocket socket = new ServerSocket(0);
                sockets.add(socket);
                result[i] = socket.getLocalPort();
            }
        } finally {
            for (ServerSocket socket : sockets) {
                socket.close();
            }
        }
        return result;
    }
}
