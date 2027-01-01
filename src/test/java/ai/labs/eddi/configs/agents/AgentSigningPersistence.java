/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.AgentIdentity;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.SecurityConfig;
import ai.labs.eddi.configs.agents.mongo.AgentStore;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.mongo.GroupConversationStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.audit.AuditAgentSigner;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.internal.groups.GroupSigningGuard;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent signing through the persistence boundary, written once and run against
 * each database by {@code MongoAgentSigningPersistenceIT} and
 * {@code PostgresAgentSigningPersistenceIT}.
 *
 * <p>
 * Everything a verifier decides by is read back from the store before it is
 * used: the agent with its keys (algorithm, superseded state, the legacy key's
 * superseded state, the minimum signature algorithm), the group conversation
 * with its signed transcript, and the audit rows. A field that an in-memory
 * test "round-trips" by holding the same object can be dropped by a store's
 * loader without any such test noticing; here it cannot.
 * </p>
 *
 * <p>
 * It also measures what a signature of each algorithm costs in storage, per
 * signed transcript entry and per signed audit row.
 * </p>
 */
final class AgentSigningPersistence {

    static final String TENANT = "default";
    /** A realistic turn: about a paragraph of text. */
    private static final String CONTENT = "The latency regression is in the retrieval step, not in the model call. ".repeat(8).trim();
    private static final int ENTRIES = 40;

    /** How many bytes a database holds, asked right after a write. */
    interface SizeProbe {

        /** The database's name, for the report. */
        String database();

        /** Empties everything this scenario writes, so a size is of one thing only. */
        void clear() throws Exception;

        /** Bytes the stored group conversations take: stored size and raw size. */
        long[] groupConversationBytes() throws Exception;

        /** Bytes the stored audit rows take: stored size and raw size. */
        long[] auditBytes() throws Exception;

        /**
         * Bytes the current versions of the stored agents take: stored size and raw
         * size.
         */
        long[] agentBytes() throws Exception;
    }

    private final IAgentStore agentStore;
    private final GroupConversationStore conversationStore;
    private final IAuditStore auditStore;
    private final SizeProbe sizes;
    private final ISecretProvider vault;
    private final AgentSigningService signing;

    AgentSigningPersistence(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder, IAuditStore auditStore, SizeProbe sizes)
            throws Exception {
        this.agentStore = new AgentStore(storageFactory, documentBuilder, null, null);
        this.conversationStore = new GroupConversationStore(storageFactory, documentBuilder);
        this.auditStore = auditStore;
        this.sizes = sizes;
        this.vault = SigningTestSupport.inMemoryVault();
        this.signing = SigningTestSupport.signingService(vault, new SimpleMeterRegistry(), "none", Duration.ofMinutes(2));
    }

    // ------------------------------------------------------------------ helpers

    private static AgentConfiguration agent(boolean signs, boolean verifies, String minimum) {
        var config = new AgentConfiguration();
        config.setWorkflows(new ArrayList<>());
        var security = new SecurityConfig();
        security.setSignInterAgentMessages(signs);
        security.setRequirePeerVerification(verifies);
        security.setMinimumSignatureAlgorithm(minimum);
        config.setSecurity(security);
        config.setIdentity(new AgentIdentity());
        return config;
    }

    private AgentPublicKey generate(String agentId, int version, SignatureAlgorithm algorithm) throws Exception {
        var generated = signing.generateKey(TENANT, agentId, version, algorithm);
        return new AgentPublicKey(generated.version(), generated.publicKeyB64(), 0, 0, false, algorithm.id(), null);
    }

    private AgentConfiguration current(String agentId) throws Exception {
        return agentStore.read(agentId, agentStore.getCurrentResourceId(agentId).getVersion());
    }

    /**
     * Saves {@code config} as the agent's next version and returns it as stored.
     */
    private AgentConfiguration save(String agentId, AgentConfiguration config) throws Exception {
        int version = agentStore.getCurrentResourceId(agentId).getVersion();
        agentStore.update(agentId, version, config, true);
        return current(agentId);
    }

    private GroupSigningGuard guard() {
        return new GroupSigningGuard(agentStore, signing, TENANT);
    }

    private static GroupConversation conversation() {
        var gc = new GroupConversation();
        gc.setGroupId("0a1b2c3d4e5f60718293a4b5");
        gc.setRound(1);
        gc.setCreated(Instant.now().minusSeconds(60));
        return gc;
    }

    private static TranscriptEntry entry(String speaker, String content) {
        return new TranscriptEntry(speaker, "Speaker", content, 0, "opinion", TranscriptEntryType.OPINION, Instant.now(), null, null);
    }

    /**
     * An entry of conversation {@code conversationId}. Its id is a UUID, as
     * PostgreSQL stores it.
     */
    private static AuditEntry auditEntry(String conversationId, String agentId, int agentVersion, String hmac) {
        String id = UUID.randomUUID().toString();
        return new AuditEntry(id, conversationId, agentId, agentVersion, "user-1", "production", 0, "ai.labs.llm", "llm", 0, 1200L,
                Map.of("input", CONTENT), Map.of("output", CONTENT), null, null, List.of("send_message"), 0.0021, Instant.now(), hmac, null, 0L);
    }

    /**
     * The reader's view of {@code stored}: how many of its entries are withheld.
     */
    private long withheld(String readerId, GroupConversation stored) {
        return guard().visibleTo(readerId, stored, stored.getTranscript()).stream().filter(GroupSigningGuard::isWithheld).count();
    }

    // ---------------------------------------------------------------- scenarios

    /**
     * The new fields of an agent survive a store and a load, an agent stored
     * without them reads as before, and a key read back still verifies what its
     * private half signed.
     */
    void agentFieldsRoundTrip() throws Exception {
        sizes.clear();
        String agentId = agentStore.create(agent(false, false, null)).getId();

        // An agent as every agent was stored before: one key, no new field at all.
        AgentPublicKey plain = generate(agentId, 1, SignatureAlgorithm.ED25519);
        var before = agent(true, false, null);
        before.getIdentity().setKeys(new ArrayList<>(List.of(new AgentPublicKey(1, plain.publicKeyB64(), 5L, 0))));
        AgentConfiguration readBefore = save(agentId, before);
        AgentPublicKey readPlain = readBefore.getIdentity().getKeys().getFirst();
        assertNull(readPlain.algorithm(), "no algorithm was stored, and none is invented by the store");
        assertNull(readPlain.supersededAtMs());
        assertNull(readBefore.getIdentity().getPublicKeySupersededAtMs());
        assertNull(readBefore.getSecurity().getMinimumSignatureAlgorithm());
        assertEquals(5L, readPlain.validFromMs());

        // The same agent after a migration: every new field set.
        KeyPair legacy = SignatureAlgorithm.ED25519.generateKeyPair();
        vault.storeIfAbsent(new SecretReference(TENANT, SecretReference.AGENT_SIGNING_KEY_PREFIX + agentId),
                Base64.getEncoder().encodeToString(legacy.getPrivate().getEncoded()), "legacy", List.of(agentId));
        AgentPublicKey of65 = generate(agentId, 2, SignatureAlgorithm.ML_DSA_65);
        AgentPublicKey of87 = generate(agentId, 3, SignatureAlgorithm.ML_DSA_87);
        var after = agent(true, true, "ML-DSA-65");
        after.getIdentity().setPublicKey(Base64.getEncoder().encodeToString(legacy.getPublic().getEncoded()));
        after.getIdentity().setPublicKeySupersededAtMs(1_700_000_000_123L);
        after.getIdentity().setKeys(new ArrayList<>(List.of(plain.supersede(1_700_000_000_456L).withExpiry(1_700_000_120_456L),
                of65.revoke(), of87)));

        AgentConfiguration read = save(agentId, after);

        AgentIdentity identity = read.getIdentity();
        assertEquals(after.getIdentity().getKeys(), identity.getKeys(), "every key field survives the store");
        assertEquals("Ed25519", identity.getKeys().get(0).algorithm());
        assertEquals(1_700_000_000_456L, identity.getKeys().get(0).supersededAtMs());
        assertEquals(1_700_000_120_456L, identity.getKeys().get(0).validUntilMs());
        assertTrue(identity.getKeys().get(1).revoked());
        assertEquals("ML-DSA-87", identity.getKeys().get(2).algorithm());
        assertEquals(1_700_000_000_123L, identity.getPublicKeySupersededAtMs());
        assertEquals(1_700_000_000_123L, identity.supersededAtMs(0));
        assertEquals(1_700_000_000_456L, identity.supersededAtMs(1));
        assertNull(identity.supersededAtMs(3));
        assertEquals("ML-DSA-65", read.getSecurity().getMinimumSignatureAlgorithm());
        assertEquals(SignatureAlgorithm.ML_DSA_65, signing.effectiveFloor(read));
        assertTrue(read.getSecurity().isSignInterAgentMessages());
        assertTrue(read.getSecurity().isRequirePeerVerification());

        // The keys as read back are the keys: each still verifies its own signature.
        assertEquals(SignatureAlgorithm.ML_DSA_87, signing.algorithmOf(identity.getKeys().get(2).publicKeyB64()));
        assertTrue(signing.verify(identity.getKeys().get(2).publicKeyB64(), "payload", signing.sign(TENANT, agentId, 3, "payload")));
        assertTrue(signing.verify(identity.getKeys().get(1).publicKeyB64(), "payload", signing.sign(TENANT, agentId, 2, "payload")));
        assertTrue(signing.verify(identity.getPublicKey(), "payload", signing.sign(TENANT, agentId, 0, "payload")));
        assertEquals(AgentSigningService.SigningKeyStatus.USABLE,
                signing.checkSigningKey(TENANT, agentId, 3, identity.getKeys().get(2).publicKeyB64()));

        // And the version before is still what it was: versions are immutable.
        AgentConfiguration older = agentStore.read(agentId, agentStore.getCurrentResourceId(agentId).getVersion() - 1);
        assertNull(older.getIdentity().getKeys().getFirst().supersededAtMs(), "the older version still declares the key as current");
        assertNull(older.getSecurity().getMinimumSignatureAlgorithm());
    }

    /**
     * Entries signed with each algorithm are stored with their conversation, read
     * back, and verify for a reader that requires it; superseding a key and raising
     * the minimum, each saved to the store and read from it, then withhold them.
     */
    void groupTranscriptRoundTripAndKeyStanding() throws Exception {
        sizes.clear();
        String reader = agentStore.create(agent(false, true, null)).getId();
        String speaker = agentStore.create(agent(false, false, null)).getId();
        var gc = conversation();
        gc.setId(conversationStore.create(gc));

        List<AgentPublicKey> keys = new ArrayList<>();
        int version = 0;
        for (SignatureAlgorithm algorithm : SignatureAlgorithm.values()) {
            keys.add(generate(speaker, ++version, algorithm));
            var config = agent(true, false, null);
            config.getIdentity().setKeys(new ArrayList<>(keys));
            save(speaker, config);
            TranscriptEntry signed = guard().sign(gc, entry(speaker, "signed with " + algorithm.id()));
            assertNotNull(signed.signature(), "signed with " + algorithm.id());
            assertEquals(version, signed.signatureKeyVersion());
            gc.getTranscript().add(signed);
        }
        conversationStore.update(gc);

        GroupConversation stored = conversationStore.read(gc.getId());
        assertEquals(3, stored.getTranscript().size());
        for (int i = 0; i < 3; i++) {
            // Field by field: the entry's own Instant is stored at the database's
            // precision.
            TranscriptEntry written = gc.getTranscript().get(i);
            TranscriptEntry read = stored.getTranscript().get(i);
            assertEquals(written.signature(), read.signature(), "the signature survives the store unchanged");
            assertEquals(written.signatureNonce(), read.signatureNonce());
            assertEquals(written.signatureTimestampMs(), read.signatureTimestampMs());
            assertEquals(written.signatureKeyVersion(), read.signatureKeyVersion());
            assertEquals(written.signatureRound(), read.signatureRound());
            assertEquals(written.content(), read.content());
        }
        assertEquals(88, stored.getTranscript().get(0).signature().length());
        assertEquals(4412, stored.getTranscript().get(1).signature().length());
        assertEquals(6172, stored.getTranscript().get(2).signature().length());
        assertEquals(0, withheld(reader, stored), "all three verify for a reader that requires it");

        // The Ed25519 key is superseded, long enough ago that the grace has passed.
        var superseded = agent(true, false, null);
        superseded.getIdentity().setKeys(new ArrayList<>(List.of(keys.get(0).supersede(System.currentTimeMillis() - 600_000L), keys.get(1),
                keys.get(2))));
        save(speaker, superseded);
        var afterSupersession = guard().visibleTo(reader, stored, stored.getTranscript());
        assertTrue(GroupSigningGuard.isWithheld(afterSupersession.get(0)), "the superseded key's entry is withheld");
        assertFalse(GroupSigningGuard.isWithheld(afterSupersession.get(1)));
        assertFalse(GroupSigningGuard.isWithheld(afterSupersession.get(2)));
        assertTrue(afterSupersession.get(0).content().contains("superseded"), afterSupersession.get(0).content());

        // The minimum is raised to ML-DSA-87: the ML-DSA-65 entry is refused too.
        var raised = agent(true, false, "ML-DSA-87");
        raised.getIdentity().setKeys(new ArrayList<>(List.of(keys.get(0), keys.get(1), keys.get(2))));
        save(speaker, raised);
        var afterRaise = guard().visibleTo(reader, stored, stored.getTranscript());
        assertTrue(GroupSigningGuard.isWithheld(afterRaise.get(0)));
        assertTrue(GroupSigningGuard.isWithheld(afterRaise.get(1)));
        assertTrue(afterRaise.get(1).content().contains("minimum signature algorithm"), afterRaise.get(1).content());
        assertFalse(GroupSigningGuard.isWithheld(afterRaise.get(2)), "ML-DSA-87 meets the minimum");
    }

    /**
     * Audit rows signed with each algorithm are stored, read back and verify;
     * superseding the key in the store turns them into a legacy key.
     */
    void auditRowsRoundTripAndKeyStanding() throws Exception {
        sizes.clear();
        var signer = new AuditAgentSigner(signing, new AgentConfigurationCache(agentStore), agentStore);
        for (SignatureAlgorithm algorithm : SignatureAlgorithm.values()) {
            String agentId = agentStore.create(agent(false, false, null)).getId();
            AgentPublicKey key = generate(agentId, 1, algorithm);
            var config = agent(true, false, null);
            config.getIdentity().setKeys(new ArrayList<>(List.of(key)));
            save(agentId, config);
            int agentVersion = agentStore.getCurrentResourceId(agentId).getVersion();
            String conversationId = "conversation-" + algorithm.id();

            AuditEntry signed = signer.sign(TENANT, auditEntry(conversationId, agentId, agentVersion, "v5:key-id:" + "ab".repeat(32)));
            assertNotNull(signed.agentSignature(), algorithm.id());
            auditStore.appendEntry(signed);

            AuditEntry stored = auditStore.getEntries(conversationId, 0, 10).getFirst();
            assertEquals(signed.agentSignature(), stored.agentSignature(), "the " + algorithm.id() + " signature survives the store");
            assertEquals(AuditAgentSigner.Verdict.VALID, signer.verify(stored));

            // A newer key, and the old one superseded, both saved to the store.
            AgentPublicKey newer = generate(agentId, 2, SignatureAlgorithm.ML_DSA_87);
            var migrated = agent(true, false, null);
            migrated.getIdentity().setKeys(new ArrayList<>(List.of(key.supersede(System.currentTimeMillis()), newer)));
            save(agentId, migrated);
            assertEquals(AuditAgentSigner.Verdict.KEY_LEGACY, new AuditAgentSigner(signing, new AgentConfigurationCache(agentStore), agentStore)
                    .verify(stored), algorithm.id() + " under a superseded key, read from the store");
        }
    }

    /**
     * What a signature of each algorithm costs in storage, written to
     * {@code target/agent-signing-storage-<database>.txt} and returned.
     */
    Map<String, long[]> measureStorage() throws Exception {
        Map<String, long[]> report = new LinkedHashMap<>();

        // --- group transcript: ENTRIES signed entries in one conversation
        for (String label : List.of("unsigned", "Ed25519", "ML-DSA-65", "ML-DSA-87")) {
            sizes.clear();
            String speaker = agentStore.create(agent(false, false, null)).getId();
            if (!"unsigned".equals(label)) {
                var config = agent(true, false, null);
                config.getIdentity().setKeys(new ArrayList<>(List.of(generate(speaker, 1, SignatureAlgorithm.parse(label)))));
                save(speaker, config);
            }
            var gc = conversation();
            gc.setId(conversationStore.create(gc));
            for (int i = 0; i < ENTRIES; i++) {
                TranscriptEntry entry = guard().sign(gc, entry(speaker, CONTENT + " (" + i + ")"));
                assertEquals(!"unsigned".equals(label), entry.signature() != null, label);
                gc.getTranscript().add(entry);
            }
            conversationStore.update(gc);
            assertEquals(ENTRIES, conversationStore.read(gc.getId()).getTranscript().size());
            long[] bytes = sizes.groupConversationBytes();
            report.put("transcript entry, " + label, new long[]{bytes[0] / ENTRIES, bytes[1] / ENTRIES});
        }

        // --- audit ledger: one row
        var signer = new AuditAgentSigner(signing, new AgentConfigurationCache(agentStore), agentStore);
        for (String label : List.of("unsigned", "Ed25519", "ML-DSA-65", "ML-DSA-87")) {
            sizes.clear();
            String agentId = agentStore.create(agent(false, false, null)).getId();
            if (!"unsigned".equals(label)) {
                var config = agent(true, false, null);
                config.getIdentity().setKeys(new ArrayList<>(List.of(generate(agentId, 1, SignatureAlgorithm.parse(label)))));
                save(agentId, config);
            }
            int agentVersion = agentStore.getCurrentResourceId(agentId).getVersion();
            AuditEntry row = signer.sign(TENANT, auditEntry("conversation-size", agentId, agentVersion, "v5:key-id:" + "ab".repeat(32)));
            assertEquals(!"unsigned".equals(label), row.agentSignature() != null, label);
            auditStore.appendEntry(row);
            report.put("audit row, " + label, sizes.auditBytes());
        }

        // --- the agent document: one key of each algorithm
        for (String label : List.of("no key", "Ed25519", "ML-DSA-65", "ML-DSA-87")) {
            sizes.clear();
            String agentId = agentStore.create(agent(false, false, null)).getId();
            if (!"no key".equals(label)) {
                var config = agent(true, false, null);
                config.getIdentity().setKeys(new ArrayList<>(List.of(generate(agentId, 1, SignatureAlgorithm.parse(label)))));
                save(agentId, config);
            }
            report.put("agent document, " + label, sizes.agentBytes());
        }

        writeReport(report);
        return report;
    }

    /**
     * A discussion far longer than any turn cap allows, every entry signed with the
     * largest signature: it stores and loads.
     */
    void aLongMlDsa87TranscriptStoresAndLoads(int entries) throws Exception {
        sizes.clear();
        String speaker = agentStore.create(agent(false, false, null)).getId();
        var config = agent(true, false, null);
        config.getIdentity().setKeys(new ArrayList<>(List.of(generate(speaker, 1, SignatureAlgorithm.ML_DSA_87))));
        save(speaker, config);
        var gc = conversation();
        gc.setId(conversationStore.create(gc));
        TranscriptEntry signed = guard().sign(gc, entry(speaker, CONTENT));
        assertNotNull(signed.signature());
        for (int i = 0; i < entries; i++) {
            // The same signed entry repeated: this is about size, not verification.
            gc.getTranscript().add(signed);
        }

        conversationStore.update(gc);

        GroupConversation stored = conversationStore.read(gc.getId());
        assertEquals(entries, stored.getTranscript().size());
        assertEquals(signed.signature(), stored.getTranscript().get(entries - 1).signature());
        long[] bytes = sizes.groupConversationBytes();
        Files.writeString(Path.of("target", "agent-signing-storage-" + sizes.database() + "-long-transcript.txt"),
                entries + " ML-DSA-87-signed entries of " + CONTENT.length() + " characters: " + bytes[0] + " bytes stored, " + bytes[1]
                        + " bytes raw\n");
    }

    private void writeReport(Map<String, long[]> report) throws IOException {
        var text = new StringBuilder("Agent signing storage on " + sizes.database() + " (bytes: stored / raw)\n");
        text.append("Transcript entry: content of ").append(CONTENT.length()).append(" characters, averaged over ").append(ENTRIES)
                .append(" entries of one conversation.\n");
        report.forEach((what, bytes) -> text.append(String.format("%-32s %8d / %8d%n", what, bytes[0], bytes[1])));
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "agent-signing-storage-" + sizes.database() + ".txt"), text.toString());
        System.out.println(text);
    }
}
