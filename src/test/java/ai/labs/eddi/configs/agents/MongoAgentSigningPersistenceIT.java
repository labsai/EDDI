/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.engine.audit.AuditStore;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentSigningPersistence} against a real MongoDB: the agent, the group
 * conversation and the audit ledger are read back from the database before
 * anything is verified, and the storage a signature of each algorithm takes is
 * measured there.
 */
@DisplayName("Agent signing through MongoDB")
class MongoAgentSigningPersistenceIT extends MongoTestBase {

    /** MongoDB's limit on one document, which a group conversation is. */
    private static final long MAX_DOCUMENT_BYTES = 16L * 1024 * 1024;

    private AgentSigningPersistence scenarios;

    @BeforeEach
    void setUp() throws Exception {
        scenarios = new AgentSigningPersistence(new MongoResourceStorageFactory(getDatabase()), documentBuilder, new AuditStore(getDatabase()),
                new MongoSizes());
    }

    /** BSON bytes of the documents of a collection: what the 16 MB limit counts. */
    private static final class MongoSizes implements AgentSigningPersistence.SizeProbe {

        @Override
        public String database() {
            return "mongodb";
        }

        @Override
        public void clear() {
            dropCollections("agents", "agents.history", "groupconversations", "groupconversations.history", "audit_ledger");
        }

        @Override
        public long[] groupConversationBytes() {
            return bytesOf("groupconversations");
        }

        @Override
        public long[] auditBytes() {
            return bytesOf("audit_ledger");
        }

        @Override
        public long[] agentBytes() {
            return bytesOf("agents");
        }

        /** BSON size of every document, and the size of the same documents as JSON. */
        private static long[] bytesOf(String collection) {
            long bson = 0;
            long json = 0;
            for (RawBsonDocument document : getDatabase().getCollection(collection, RawBsonDocument.class).find()) {
                bson += document.getByteBuffer().remaining();
                json += Document.parse(document.toJson()).toJson().getBytes(StandardCharsets.UTF_8).length;
            }
            return new long[]{bson, json};
        }
    }

    @Test
    @DisplayName("an agent's algorithm, superseded state and minimum algorithm survive a store and a load")
    void agentFieldsRoundTrip() throws Exception {
        scenarios.agentFieldsRoundTrip();
    }

    @Test
    @DisplayName("signed transcript entries of every algorithm verify after a load, and a stored supersession or minimum withholds them")
    void groupTranscriptRoundTripAndKeyStanding() throws Exception {
        scenarios.groupTranscriptRoundTripAndKeyStanding();
    }

    @Test
    @DisplayName("signed audit rows of every algorithm verify after a load, and a stored supersession makes them legacy")
    void auditRowsRoundTripAndKeyStanding() throws Exception {
        scenarios.auditRowsRoundTripAndKeyStanding();
    }

    @Test
    @DisplayName("measures what a signature of each algorithm costs in a transcript, an audit row and an agent document")
    void measuresStorage() throws Exception {
        Map<String, long[]> report = scenarios.measureStorage();

        long perMlDsa87Entry = report.get("transcript entry, ML-DSA-87")[0];
        long perUnsignedEntry = report.get("transcript entry, unsigned")[0];
        assertTrue(perMlDsa87Entry > perUnsignedEntry + 6172, "an ML-DSA-87 entry carries its 6,172-character signature");
        // The one hard limit: a conversation is one document. Far more signed turns
        // fit than any discussion runs.
        assertTrue(MAX_DOCUMENT_BYTES / perMlDsa87Entry > 1_500, "entries of this size that fit one document: "
                + MAX_DOCUMENT_BYTES / perMlDsa87Entry);
    }

    @Test
    @DisplayName("a transcript of 1,500 ML-DSA-87-signed entries stores and loads")
    void aLongMlDsa87TranscriptStoresAndLoads() throws Exception {
        scenarios.aLongMlDsa87TranscriptStoresAndLoads(1_500);
    }
}
