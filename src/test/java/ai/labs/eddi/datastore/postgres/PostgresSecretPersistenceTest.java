/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.persistence.PostgresSecretPersistence;
import org.junit.jupiter.api.*;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link PostgresSecretPersistence} using Testcontainers.
 * <p>
 * Tests run against a real PostgreSQL instance. Named *IT.java so Maven
 * Failsafe picks them up with {@code mvn verify -DskipITs=false}.
 *
 * @since 6.0.0
 */
@DisplayName("PostgresSecretPersistence IT")
class PostgresSecretPersistenceTest extends PostgresTestBase {

    private static PostgresSecretPersistence persistence;
    private static DataSource ds;

    @BeforeAll
    static void initPersistence() {
        var dsInstance = createDataSourceInstance();
        ds = dsInstance.get();
        persistence = new PostgresSecretPersistence(dsInstance);
    }

    @BeforeEach
    void cleanTables() throws SQLException {
        // Tables are created lazily by ensureSchema() on first call.
        // After the first test runs, tables exist and we can truncate.
        try {
            truncateTables(ds, "secret_vault_secrets", "secret_vault_deks", "secret_vault_meta");
        } catch (SQLException e) {
            // Tables don't exist yet on the very first test — that's fine,
            // ensureSchema() will create them.
        }
    }

    // ─── Create-if-absent (#700) ────────────────────────────────

    @Nested
    @DisplayName("insertSecretIfAbsent")
    class InsertIfAbsent {

        private static final int WRITERS = 8;
        private static final int ROUNDS = 25;

        @Test
        @DisplayName("inserts a missing secret and reports it")
        void insertsWhenAbsent() {
            assertTrue(persistence.insertSecretIfAbsent(createSecret("t1", "k1", "v1", "iv", "d1")));

            assertEquals("v1", persistence.findSecret("t1", "k1").orElseThrow().getEncryptedValue());
        }

        @Test
        @DisplayName("an existing secret is reported and left exactly as it was")
        void leavesAnExistingSecretAlone() {
            persistence.upsertSecret(createSecret("t1", "k1", "original", "iv-original", "d1"));

            assertFalse(persistence.insertSecretIfAbsent(createSecret("t1", "k1", "intruder", "iv-intruder", "d2")));

            var found = persistence.findSecret("t1", "k1").orElseThrow();
            assertEquals("original", found.getEncryptedValue());
            assertEquals("iv-original", found.getIv());
            assertEquals("d1", found.getDekId());
        }

        @Test
        @DisplayName("the same key name in another tenant is a different secret")
        void tenantsAreIndependent() {
            assertTrue(persistence.insertSecretIfAbsent(createSecret("t1", "k1", "v1", "iv", "d1")));
            assertTrue(persistence.insertSecretIfAbsent(createSecret("t2", "k1", "v2", "iv", "d1")));
        }

        @Test
        @DisplayName("after an insert, upsertSecret still replaces (rotation keeps working)")
        void upsertStillReplaces() {
            persistence.insertSecretIfAbsent(createSecret("t1", "k1", "v1", "iv", "d1"));

            persistence.upsertSecret(createSecret("t1", "k1", "v2", "iv", "d1"));

            assertEquals("v2", persistence.findSecret("t1", "k1").orElseThrow().getEncryptedValue());
        }

        @Test
        @DisplayName("concurrent inserts of one key: exactly one wins, and its value is the one stored")
        void concurrentInsertsHaveOneWinner() throws Exception {
            for (int round = 0; round < ROUNDS; round++) {
                String key = "contended-" + round;
                var winners = new ConcurrentLinkedQueue<Integer>();
                var pool = Executors.newFixedThreadPool(WRITERS);
                try {
                    var start = new CountDownLatch(1);
                    var futures = new ArrayList<Future<?>>();
                    for (int i = 0; i < WRITERS; i++) {
                        int writer = i;
                        futures.add(pool.submit(() -> {
                            start.await();
                            if (persistence.insertSecretIfAbsent(createSecret("t1", key, "value-" + writer, "iv", "d1"))) {
                                winners.add(writer);
                            }
                            return null;
                        }));
                    }
                    start.countDown();
                    for (var f : futures) {
                        f.get(30, TimeUnit.SECONDS);
                    }
                } finally {
                    pool.shutdownNow();
                }

                assertEquals(1, winners.size(), "round " + round + ": winners " + winners);
                assertEquals("value-" + winners.peek(), persistence.findSecret("t1", key).orElseThrow().getEncryptedValue(),
                        "round " + round + ": the stored value must be the winner's");
            }
        }
    }

    // ─── Secrets ────────────────────────────────────────────────

    @Nested
    @DisplayName("Secrets CRUD")
    class SecretsCrud {

        @Test
        @DisplayName("upsert + find round-trip")
        void upsertAndFind() {
            var secret = createSecret("tenant1", "API_KEY", "enc_val_1", "iv1", "dek1");
            persistence.upsertSecret(secret);

            Optional<EncryptedSecret> found = persistence.findSecret("tenant1", "API_KEY");
            assertTrue(found.isPresent());
            assertEquals("tenant1", found.get().getTenantId());
            assertEquals("API_KEY", found.get().getKeyName());
            assertEquals("enc_val_1", found.get().getEncryptedValue());
            assertEquals("iv1", found.get().getIv());
            assertEquals("dek1", found.get().getDekId());
        }

        @Test
        @DisplayName("upsert existing — updates value")
        void upsertExisting() {
            var secret = createSecret("tenant1", "API_KEY", "old_value", "iv1", "dek1");
            persistence.upsertSecret(secret);

            // Update with new value
            var updated = createSecret("tenant1", "API_KEY", "new_value", "iv2", "dek1");
            persistence.upsertSecret(updated);

            Optional<EncryptedSecret> found = persistence.findSecret("tenant1", "API_KEY");
            assertTrue(found.isPresent());
            assertEquals("new_value", found.get().getEncryptedValue());
            assertEquals("iv2", found.get().getIv());
        }

        @Test
        @DisplayName("find non-existent — returns empty")
        void findNonExistent() {
            Optional<EncryptedSecret> found = persistence.findSecret("ghost", "ghost_key");
            assertTrue(found.isEmpty());
        }

        @Test
        @DisplayName("delete existing — returns true")
        void deleteExisting() {
            persistence.upsertSecret(createSecret("tenant1", "TO_DELETE", "val", "iv", "dek"));
            boolean deleted = persistence.deleteSecret("tenant1", "TO_DELETE");
            assertTrue(deleted);
            assertTrue(persistence.findSecret("tenant1", "TO_DELETE").isEmpty());
        }

        @Test
        @DisplayName("delete non-existent — returns false")
        void deleteNonExistent() {
            boolean deleted = persistence.deleteSecret("ghost", "ghost_key");
            assertFalse(deleted);
        }

        @Test
        @DisplayName("listSecretsByTenant — returns all secrets for tenant")
        void listByTenant() {
            persistence.upsertSecret(createSecret("tenant1", "KEY_A", "a", "iv", "dek"));
            persistence.upsertSecret(createSecret("tenant1", "KEY_B", "b", "iv", "dek"));
            persistence.upsertSecret(createSecret("tenant2", "KEY_C", "c", "iv", "dek"));

            List<EncryptedSecret> tenant1Secrets = persistence.listSecretsByTenant("tenant1");
            assertEquals(2, tenant1Secrets.size());

            List<EncryptedSecret> tenant2Secrets = persistence.listSecretsByTenant("tenant2");
            assertEquals(1, tenant2Secrets.size());
        }

        @Test
        @DisplayName("allowedAgents — JSONB round-trip preserves list")
        void allowedAgentsJsonb() {
            var secret = createSecret("tenant1", "RESTRICTED", "val", "iv", "dek");
            secret.setAllowedAgents(List.of("agent-1", "agent-2"));
            persistence.upsertSecret(secret);

            var found = persistence.findSecret("tenant1", "RESTRICTED");
            assertTrue(found.isPresent());
            assertEquals(List.of("agent-1", "agent-2"), found.get().getAllowedAgents());
        }

        @Test
        @DisplayName("null allowedAgents — defaults to [*]")
        void nullAllowedAgents() {
            var secret = createSecret("tenant1", "OPEN", "val", "iv", "dek");
            secret.setAllowedAgents(null);
            persistence.upsertSecret(secret);

            var found = persistence.findSecret("tenant1", "OPEN");
            assertTrue(found.isPresent());
            assertEquals(List.of("*"), found.get().getAllowedAgents());
        }

        @Test
        @DisplayName("timestamps round-trip")
        void timestampsRoundTrip() {
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            var secret = createSecret("tenant1", "TIMED", "val", "iv", "dek");
            secret.setCreatedAt(now);
            secret.setLastAccessedAt(now);
            secret.setLastRotatedAt(now);
            persistence.upsertSecret(secret);

            var found = persistence.findSecret("tenant1", "TIMED");
            assertTrue(found.isPresent());
            // Postgres TIMESTAMP has microsecond precision — compare truncated
            assertEquals(now.truncatedTo(ChronoUnit.MILLIS),
                    found.get().getCreatedAt().truncatedTo(ChronoUnit.MILLIS));
        }
    }

    // ─── DEKs ───────────────────────────────────────────────────

    @Nested
    @DisplayName("DEK CRUD")
    class DekCrud {

        @Test
        @DisplayName("upsert + find round-trip")
        void upsertAndFind() {
            var dek = new EncryptedDek(null, "tenant1", "enc_dek_data", "dek_iv", Instant.now());
            persistence.upsertDek(dek);

            Optional<EncryptedDek> found = persistence.findDek("tenant1");
            assertTrue(found.isPresent());
            assertEquals("tenant1", found.get().getTenantId());
            assertEquals("enc_dek_data", found.get().getEncryptedDek());
            assertEquals("dek_iv", found.get().getIv());
            assertNotNull(found.get().getId()); // auto-generated
        }

        @Test
        @DisplayName("upsert existing — updates DEK value")
        void upsertExisting() {
            persistence.upsertDek(new EncryptedDek(null, "tenant1", "old_dek", "iv1", Instant.now()));
            persistence.upsertDek(new EncryptedDek(null, "tenant1", "new_dek", "iv2", Instant.now()));

            var found = persistence.findDek("tenant1");
            assertTrue(found.isPresent());
            assertEquals("new_dek", found.get().getEncryptedDek());
            assertEquals("iv2", found.get().getIv());
        }

        @Test
        @DisplayName("find non-existent — returns empty")
        void findNonExistent() {
            assertTrue(persistence.findDek("ghost_tenant").isEmpty());
        }

        @Test
        @DisplayName("delete — removes DEK")
        void deleteDek() {
            persistence.upsertDek(new EncryptedDek(null, "tenant_del", "dek", "iv", Instant.now()));
            persistence.deleteDek("tenant_del");
            assertTrue(persistence.findDek("tenant_del").isEmpty());
        }

        @Test
        @DisplayName("listAllDeks — returns all DEKs")
        void listAll() {
            persistence.upsertDek(new EncryptedDek(null, "t1", "d1", "iv1", Instant.now()));
            persistence.upsertDek(new EncryptedDek(null, "t2", "d2", "iv2", Instant.now()));

            List<EncryptedDek> all = persistence.listAllDeks();
            assertEquals(2, all.size());
        }
    }

    // ─── Metadata ───────────────────────────────────────────────

    @Nested
    @DisplayName("Metadata CRUD")
    class MetadataCrud {

        @Test
        @DisplayName("keeps metadata, by its type")
        void keepsMetadata() {
            assertTrue(persistence.keepsMetadata());
        }

        @Test
        @DisplayName("set + get round-trip")
        void setAndGet() {
            persistence.setMetaValue("vault.version", "2");
            assertEquals("2", persistence.getMetaValue("vault.version"));
        }

        @Test
        @DisplayName("set existing — upserts value")
        void setExistingUpserts() {
            persistence.setMetaValue("vault.version", "1");
            persistence.setMetaValue("vault.version", "3");
            assertEquals("3", persistence.getMetaValue("vault.version"));
        }

        @Test
        @DisplayName("set-if-absent — first value wins, a later one never replaces it")
        void setIfAbsentKeepsFirst() {
            assertEquals("first", persistence.setMetaValueIfAbsent("once.key", "first"));
            assertEquals("first", persistence.setMetaValueIfAbsent("once.key", "second"));
            assertEquals("first", persistence.getMetaValue("once.key"));
        }

        @Test
        @DisplayName("get non-existent — returns null")
        void getNonExistent() {
            assertNull(persistence.getMetaValue("nonexistent.key"));
        }

        @Test
        @DisplayName("delete-if-equals — keeps a value that has changed, removes only the exact one")
        void deleteIfEqualsKeepsADifferentValue() {
            // The case the method exists for: a KEK rotation re-wrapped the value after
            // this node wrote it, and the stale node's take-back must not delete it.
            persistence.setMetaValue("vault.checksum-key", "rewrapped");

            assertFalse(persistence.deleteMetaValueIfEquals("vault.checksum-key", "written-by-stale-node"));
            assertEquals("rewrapped", persistence.getMetaValue("vault.checksum-key"));

            assertTrue(persistence.deleteMetaValueIfEquals("vault.checksum-key", "rewrapped"));
            assertNull(persistence.getMetaValue("vault.checksum-key"));
        }
    }

    // ─── Schema ─────────────────────────────────────────────────

    @Test
    @DisplayName("ensureSchema is idempotent — second call does not throw")
    void ensureSchemaIdempotent() {
        // First call creates tables (implicitly via any operation)
        persistence.getMetaValue("test");
        // Second call should be a no-op
        assertDoesNotThrow(() -> persistence.getMetaValue("test2"));
    }

    // ─── Grant tags ─────────────────────────────────────────────

    @Nested
    @DisplayName("grant tags")
    class GrantTags {

        private EncryptedSecret tagged(String key, List<String> agents, List<String> hosts) {
            EncryptedSecret secret = createSecret("t1", key, "v1", "iv", "d1");
            secret.setAllowedAgents(agents);
            secret.setAllowedHosts(hosts);
            secret.setAllowedAgentsTag("g1:agents");
            secret.setAllowedHostsTag("g1:hosts");
            return secret;
        }

        private EncryptedSecret row(String key) {
            return persistence.findSecret("t1", key).orElseThrow();
        }

        /** Puts JSON in place of the two lists, as another tool could. */
        private void writeRaw(String key, String agents, String hosts) throws SQLException {
            try (var conn = ds.getConnection();
                    var ps = conn.prepareStatement(
                            "UPDATE secret_vault_secrets SET allowed_agents = ?::jsonb, allowed_hosts = ?::jsonb WHERE key_name = ?")) {
                ps.setString(1, agents);
                ps.setString(2, hosts);
                ps.setString(3, key);
                assertEquals(1, ps.executeUpdate());
            }
        }

        @Test
        @DisplayName("an insert and a create-if-absent store both tags, and they are read back")
        void insertStoresTags() {
            persistence.upsertSecret(tagged("k1", List.of("agent-a"), List.of("api.example.com")));
            assertTrue(persistence.insertSecretIfAbsent(tagged("k2", List.of("*"), null)));

            assertEquals("g1:agents", row("k1").getAllowedAgentsTag());
            assertEquals("g1:hosts", row("k1").getAllowedHostsTag());
            assertEquals("g1:agents", row("k2").getAllowedAgentsTag());
            assertEquals("g1:hosts", row("k2").getAllowedHostsTag());
        }

        @Test
        @DisplayName("an entry that is not text reads as null, a value that is not a list as one null, and each can be replaced")
        void unreadableListsAreShownAndReplaced() throws Exception {
            persistence.upsertSecret(tagged("k1", List.of("agent-a"), List.of("api.example.com")));
            writeRaw("k1", "[\"agent-a\", null, 7]", "\"api.example.com\"");

            List<String> agents = Arrays.asList("agent-a", null, null);
            List<String> hosts = Collections.singletonList(null);
            assertEquals(1, persistence.listSecretsByTenant("t1").size());
            assertEquals(agents, row("k1").getAllowedAgents());
            assertEquals(hosts, row("k1").getAllowedHosts());

            // As an editor sends it back, and unconditionally.
            writeRaw("k1", "[\"agent-a\", null]", "\"api.example.com\"");
            assertTrue(persistence.updateSecretGrantIfUnchanged("t1", "k1", Arrays.asList("agent-a", null), List.of("agent-a"), null, "g1:a")
                    .isPresent());
            assertTrue(persistence.updateSecretAllowedHosts("t1", "k1", List.of("api.example.com"), "g1:h").isPresent());
            writeRaw("k1", "[\"agent-a\"]", "[\"api.example.com\", null]");
            assertTrue(persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", Arrays.asList("api.example.com", null),
                    List.of("api.example.com"), "g1:h").isPresent());
            assertEquals(List.of("agent-a"), row("k1").getAllowedAgents());
            assertEquals(List.of("api.example.com"), row("k1").getAllowedHosts());
        }

        @Test
        @DisplayName("a list that holds a null is not an absent or empty list: no guarded write that expects one of those lands on it")
        void aListWithANullIsNotAnOpenList() throws Exception {
            persistence.upsertSecret(tagged("k1", List.of("agent-a"), List.of("api.example.com")));
            for (String list : List.of("[null]", "[\"x\", null]")) {
                writeRaw("k1", list, list);

                for (List<String> open : Arrays.asList(null, List.<String>of())) {
                    assertFalse(persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", open, List.of("eu.example.com"), "g1:x").isPresent());
                    assertFalse(persistence.updateSecretGrantIfUnchanged("t1", "k1", open, List.of("agent-b"), null, "g1:x").isPresent());
                    assertFalse(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.HOSTS, open, "g1:hosts", "g1:x"));
                    assertFalse(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.AGENTS, open, "g1:agents", "g1:x"));
                    assertFalse(persistence.confirmSecretGrantTags("t1", "k1", open, "g1:agents", "g1:x", open, "g1:hosts", "g1:x"));
                }
                assertFalse(persistence.updateSecretGrantIfUnchanged("t1", "k1", List.of("*"), List.of("agent-b"), null, "g1:x").isPresent());
                assertFalse(persistence.updateSecretGrantIfUnchanged("t1", "k1", List.of("x"), List.of("agent-b"), null, "g1:x").isPresent());
                assertFalse(persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", List.of("x"), List.of("eu.example.com"), "g1:x").isPresent());
            }
            assertEquals("g1:agents", row("k1").getAllowedAgentsTag());
            assertEquals("g1:hosts", row("k1").getAllowedHostsTag());
        }

        @Test
        @DisplayName("a stored JSON null is an absent list, and a value that is not a list matches no expectation and fails no statement")
        void aNullListAndAValueThatIsNoList() throws Exception {
            persistence.upsertSecret(tagged("k1", List.of("agent-a"), List.of("api.example.com")));
            writeRaw("k1", "null", "null");
            assertTrue(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.AGENTS, List.of("*"), "g1:agents", "g1:a"));
            assertTrue(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.HOSTS, null, "g1:hosts", "g1:h"));

            writeRaw("k1", "\"*\"", "\"x\"");
            for (List<String> expected : Arrays.asList(List.of("*"), List.of("x"), Collections.<String>singletonList(null))) {
                assertFalse(persistence.updateSecretGrantIfUnchanged("t1", "k1", expected, List.of("agent-b"), null, "g1:x").isPresent());
                assertFalse(persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", expected, List.of("eu.example.com"), "g1:x").isPresent());
            }
        }

        @Test
        @DisplayName("a row written without tags reads back with none")
        void untaggedRowHasNoTags() {
            persistence.upsertSecret(createSecret("t1", "old", "v1", "iv", "d1"));

            assertNull(row("old").getAllowedAgentsTag());
            assertNull(row("old").getAllowedHostsTag());
        }

        @Test
        @DisplayName("an update that keeps the stored lists keeps their tags; one that restates a list replaces its tag only")
        void updateKeepsOrReplacesWithTheList() {
            persistence.upsertSecret(tagged("k1", List.of("agent-a"), List.of("api.example.com")));

            EncryptedSecret rotation = createSecret("t1", "k1", "v2", "iv2", "d1");
            rotation.setAllowedAgents(null);
            rotation.setAllowedHosts(null);
            rotation.setAllowedAgentsTag("g1:must-not-land");
            rotation.setAllowedHostsTag("g1:must-not-land");
            assertTrue(persistence.updateSecretIfPresent(rotation).isPresent());
            assertEquals("v2", row("k1").getEncryptedValue());
            assertEquals(List.of("agent-a"), row("k1").getAllowedAgents());
            assertEquals("g1:agents", row("k1").getAllowedAgentsTag());
            assertEquals("g1:hosts", row("k1").getAllowedHostsTag());

            // The same through the upsert, whose insert branch must not fire here.
            persistence.upsertSecret(rotation);
            assertEquals("g1:agents", row("k1").getAllowedAgentsTag());
            assertEquals("g1:hosts", row("k1").getAllowedHostsTag());

            EncryptedSecret restated = createSecret("t1", "k1", "v3", "iv3", "d1");
            restated.setAllowedAgents(List.of("agent-b"));
            restated.setAllowedHosts(null);
            restated.setAllowedAgentsTag("g1:agents-b");
            restated.setAllowedHostsTag("g1:must-not-land");
            assertTrue(persistence.updateSecretIfPresent(restated).isPresent());
            assertEquals(List.of("agent-b"), row("k1").getAllowedAgents());
            assertEquals("g1:agents-b", row("k1").getAllowedAgentsTag());
            assertEquals("g1:hosts", row("k1").getAllowedHostsTag());
        }

        @Test
        @DisplayName("each write of a secret answers with the row exactly as it replaced it; a write that matches nothing answers with none")
        void writesAnswerWithTheReplacedRow() {
            persistence.upsertSecret(tagged("k1", List.of("agent-a"), List.of("a.example.com")));

            var first = persistence.updateSecretGrant("t1", "k1", List.of("agent-b"), "d", "g1:2").orElseThrow();
            assertEquals(List.of("agent-a"), first.getAllowedAgents());
            assertEquals(List.of("a.example.com"), first.getAllowedHosts());
            assertEquals("g1:agents", first.getAllowedAgentsTag());
            assertEquals("t1", first.getTenantId());
            assertEquals("k1", first.getKeyName());

            var second = persistence.updateSecretAllowedHosts("t1", "k1", List.of("b.example.com"), "g1:3").orElseThrow();
            assertEquals(List.of("agent-b"), second.getAllowedAgents());
            assertEquals(List.of("a.example.com"), second.getAllowedHosts());

            var third = persistence.updateSecretGrantIfUnchanged("t1", "k1", List.of("agent-b"), List.of("agent-c"), null, "g1:4").orElseThrow();
            assertEquals(List.of("agent-b"), third.getAllowedAgents());
            assertEquals(List.of("b.example.com"), third.getAllowedHosts());

            var fourth = persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", List.of("b.example.com"), List.of(), "g1:5").orElseThrow();
            assertEquals(List.of("agent-c"), fourth.getAllowedAgents());
            assertEquals(List.of("b.example.com"), fourth.getAllowedHosts());

            EncryptedSecret rotation = createSecret("t1", "k1", "v2", "iv2", "d1");
            rotation.setAllowedAgents(List.of("agent-d"));
            rotation.setAllowedHosts(null);
            var fifth = persistence.updateSecretIfPresent(rotation).orElseThrow();
            assertEquals("v1", fifth.getEncryptedValue());
            assertEquals(List.of("agent-c"), fifth.getAllowedAgents());
            assertEquals(List.of(), fifth.getAllowedHosts());
            assertEquals(List.of("agent-d"), row("k1").getAllowedAgents());

            assertTrue(persistence.updateSecretGrant("t1", "missing", List.of("*"), null, "g1:x").isEmpty());
            assertTrue(persistence.updateSecretAllowedHosts("t1", "missing", List.of(), "g1:x").isEmpty());
            assertTrue(persistence.updateSecretIfPresent(createSecret("t1", "missing", "v", "iv", "d1")).isEmpty());
            assertTrue(persistence.findSecret("t1", "missing").isEmpty());
        }

        @Test
        @DisplayName("of concurrent edits each names the list it replaced: the answers form one chain without a gap or a repeat")
        void concurrentWritesFormOneChain() throws Exception {
            persistence.upsertSecret(tagged("k1", List.of("start"), null));
            int writers = 8;
            int rounds = 15;
            var replaced = new ConcurrentLinkedQueue<String>();
            var pool = Executors.newFixedThreadPool(writers);
            try {
                var start = new CountDownLatch(1);
                var done = new ArrayList<Future<?>>();
                for (int w = 0; w < writers; w++) {
                    int writer = w;
                    done.add(pool.submit(() -> {
                        start.await();
                        for (int r = 0; r < rounds; r++) {
                            replaced.add(persistence.updateSecretGrant("t1", "k1", List.of("a" + writer + "-" + r), "d", "g1:x").orElseThrow()
                                    .getAllowedAgents().getFirst());
                        }
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> future : done) {
                    future.get(60, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
            replaced.add(row("k1").getAllowedAgents().getFirst());

            var all = new ArrayList<>(List.of("start"));
            for (int w = 0; w < writers; w++) {
                for (int r = 0; r < rounds; r++) {
                    all.add("a" + w + "-" + r);
                }
            }
            assertEquals(all.stream().sorted().toList(), replaced.stream().sorted().toList());
        }

        @Test
        @DisplayName("each grant edit writes its list and that list's tag, and leaves the other tag alone")
        void editsWriteTheirOwnTag() {
            persistence.upsertSecret(tagged("k1", List.of("agent-a"), List.of("api.example.com")));

            assertTrue(persistence.updateSecretGrant("t1", "k1", List.of("agent-b"), "d", "g1:agents-2").isPresent());
            assertEquals("g1:agents-2", row("k1").getAllowedAgentsTag());
            assertEquals("g1:hosts", row("k1").getAllowedHostsTag());

            assertTrue(persistence.updateSecretGrantIfUnchanged("t1", "k1", List.of("agent-b"), List.of("agent-c"), null, "g1:agents-3").isPresent());
            assertEquals("g1:agents-3", row("k1").getAllowedAgentsTag());
            assertFalse(
                    persistence.updateSecretGrantIfUnchanged("t1", "k1", List.of("agent-b"), List.of("agent-d"), null, "g1:agents-4").isPresent());
            assertEquals("g1:agents-3", row("k1").getAllowedAgentsTag(), "a refused edit writes no tag either");

            assertTrue(persistence.updateSecretAllowedHosts("t1", "k1", List.of("eu.example.com"), "g1:hosts-2").isPresent());
            assertEquals("g1:hosts-2", row("k1").getAllowedHostsTag());
            assertEquals("g1:agents-3", row("k1").getAllowedAgentsTag());
        }

        @Test
        @DisplayName("binding a tag is guarded on the tag that was read: none, the same one, another one")
        void bindIsGuardedOnTheTag() {
            persistence.upsertSecret(createSecret("t1", "old", "v1", "iv", "d1"));

            assertFalse(persistence.bindSecretGrantTag("t1", "old", VaultGrantBinding.Field.AGENTS, List.of("*"), "g1:stale", "g1:new"),
                    "the row has no tag, so a read that saw one is stale");
            assertTrue(persistence.bindSecretGrantTag("t1", "old", VaultGrantBinding.Field.AGENTS, List.of("*"), null, "g1:new"));
            assertEquals("g1:new", row("old").getAllowedAgentsTag());
            assertFalse(persistence.bindSecretGrantTag("t1", "old", VaultGrantBinding.Field.AGENTS, List.of("*"), null, "g1:other"),
                    "tagged meanwhile: 'no tag' no longer holds");
            assertTrue(persistence.bindSecretGrantTag("t1", "old", VaultGrantBinding.Field.AGENTS, List.of("*"), "g1:new", "g1:newer"));
            assertEquals("g1:newer", row("old").getAllowedAgentsTag());
            assertNull(row("old").getAllowedHostsTag(), "only the list that was named");
            assertEquals("v1", row("old").getEncryptedValue());
            assertFalse(persistence.bindSecretGrantTag("t1", "missing", VaultGrantBinding.Field.AGENTS, List.of("*"), null, "g1:x"));
        }

        @Test
        @DisplayName("binding a tag is guarded on what the list means: order and duplicates do not matter, a different list does")
        void bindIsGuardedOnTheList() {
            persistence.upsertSecret(tagged("k1", List.of("agent-a", "agent-b"), List.of("api.example.com", "eu.example.com")));

            assertFalse(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.AGENTS, List.of("agent-a"), "g1:agents", "g1:x"));
            assertFalse(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.AGENTS, List.of("*"), "g1:agents", "g1:x"));
            assertTrue(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.AGENTS, List.of("agent-b", "agent-a", "agent-b"),
                    "g1:agents", "g1:agents-2"));

            assertFalse(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.HOSTS, List.of("api.example.com"), "g1:hosts", "g1:x"));
            assertFalse(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.HOSTS, null, "g1:hosts", "g1:x"));
            assertTrue(persistence.bindSecretGrantTag("t1", "k1", VaultGrantBinding.Field.HOSTS, List.of("eu.example.com", "api.example.com"),
                    "g1:hosts", "g1:hosts-2"));
            assertEquals("g1:agents-2", row("k1").getAllowedAgentsTag());
            assertEquals("g1:hosts-2", row("k1").getAllowedHostsTag());
        }

        @Test
        @DisplayName("an absent host list, an empty one and null are one list; so are the spellings of 'all agents'")
        void openListsAreOneList() {
            persistence.upsertSecret(createSecret("t1", "absent", "v1", "iv", "d1"));
            assertTrue(persistence.bindSecretGrantTag("t1", "absent", VaultGrantBinding.Field.HOSTS, List.of(), null, "g1:h"));
            assertTrue(persistence.bindSecretGrantTag("t1", "absent", VaultGrantBinding.Field.HOSTS, null, "g1:h", "g1:h2"));

            persistence.upsertSecret(createSecret("t1", "empty", "v1", "iv", "d1"));
            assertTrue(persistence.updateSecretAllowedHosts("t1", "empty", List.of(), null).isPresent());
            assertTrue(persistence.bindSecretGrantTag("t1", "empty", VaultGrantBinding.Field.HOSTS, null, null, "g1:h"));
            assertFalse(persistence.bindSecretGrantTag("t1", "empty", VaultGrantBinding.Field.HOSTS, List.of("api.example.com"), "g1:h", "g1:x"));

            // "*" as stored, matched by null, by empty and by a list that contains it.
            assertTrue(persistence.bindSecretGrantTag("t1", "empty", VaultGrantBinding.Field.AGENTS, null, null, "g1:a"));
            assertTrue(persistence.bindSecretGrantTag("t1", "empty", VaultGrantBinding.Field.AGENTS, List.of(), "g1:a", "g1:a2"));
            assertTrue(persistence.bindSecretGrantTag("t1", "empty", VaultGrantBinding.Field.AGENTS, List.of("*", "agent-a"), "g1:a2", "g1:a3"));
            assertFalse(persistence.bindSecretGrantTag("t1", "empty", VaultGrantBinding.Field.AGENTS, List.of("agent-a"), "g1:a3", "g1:x"));
        }

        @Test
        @DisplayName("confirming a grant writes both tags or neither, guarded on both lists and both tags")
        void confirmIsOneDecision() {
            persistence.upsertSecret(tagged("k1", List.of("agent-a", "agent-b"), List.of("api.example.com", "eu.example.com")));
            List<String> agents = List.of("agent-b", "agent-a");
            List<String> hosts = List.of("eu.example.com", "api.example.com");

            assertFalse(persistence.confirmSecretGrantTags("t1", "k1", List.of("agent-a"), "g1:agents", "g1:a2", hosts, "g1:hosts", "g1:h2"));
            assertFalse(persistence.confirmSecretGrantTags("t1", "k1", null, "g1:agents", "g1:a2", hosts, "g1:hosts", "g1:h2"));
            assertFalse(
                    persistence.confirmSecretGrantTags("t1", "k1", agents, "g1:agents", "g1:a2", List.of("api.example.com"), "g1:hosts", "g1:h2"));
            assertFalse(persistence.confirmSecretGrantTags("t1", "k1", agents, "g1:agents", "g1:a2", null, "g1:hosts", "g1:h2"));
            assertFalse(persistence.confirmSecretGrantTags("t1", "k1", agents, null, "g1:a2", hosts, "g1:hosts", "g1:h2"));
            assertFalse(persistence.confirmSecretGrantTags("t1", "k1", agents, "g1:agents", "g1:a2", hosts, "g1:stale", "g1:h2"));
            assertEquals("g1:agents", row("k1").getAllowedAgentsTag(), "a refused confirmation writes neither tag");
            assertEquals("g1:hosts", row("k1").getAllowedHostsTag());

            assertTrue(persistence.confirmSecretGrantTags("t1", "k1", agents, "g1:agents", "g1:a2", hosts, "g1:hosts", "g1:h2"));
            assertEquals("g1:a2", row("k1").getAllowedAgentsTag());
            assertEquals("g1:h2", row("k1").getAllowedHostsTag());

            // All agents, any destination, no tag yet: the shape of a row from before the
            // tags.
            persistence.upsertSecret(createSecret("t1", "old", "v1", "iv", "d1"));
            assertTrue(persistence.confirmSecretGrantTags("t1", "old", List.of("*"), null, "g1:a", null, null, "g1:h"));
            assertEquals("g1:a", row("old").getAllowedAgentsTag());
            assertEquals("g1:h", row("old").getAllowedHostsTag());
            assertEquals("v1", row("old").getEncryptedValue());
            assertFalse(persistence.confirmSecretGrantTags("t1", "missing", List.of("*"), null, "g1:a", null, null, "g1:h"));
        }

        @Test
        @DisplayName("a conditional host edit is written only over the list that was read")
        void hostEditIsConditional() {
            persistence.upsertSecret(tagged("k1", List.of("agent-a"), List.of("api.example.com", "eu.example.com")));

            assertFalse(persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", List.of("api.example.com"), List.of("x.example.com"), "g1:x")
                    .isPresent());
            assertFalse(persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", List.of(), List.of("x.example.com"), "g1:x").isPresent());
            assertEquals("g1:hosts", row("k1").getAllowedHostsTag());

            assertTrue(persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", List.of("eu.example.com", "api.example.com"), List.of(), "g1:h2")
                    .isPresent());
            assertEquals("g1:h2", row("k1").getAllowedHostsTag());
            assertEquals("g1:agents", row("k1").getAllowedAgentsTag());
            assertTrue(persistence.updateSecretAllowedHostsIfUnchanged("t1", "k1", List.of(), List.of("us.example.com"), "g1:h3").isPresent());
            assertEquals(List.of("us.example.com"), row("k1").getAllowedHosts());

            persistence.upsertSecret(createSecret("t1", "absent", "v1", "iv", "d1"));
            assertTrue(persistence.updateSecretAllowedHostsIfUnchanged("t1", "absent", List.of(), List.of("us.example.com"), "g1:h").isPresent());
            assertFalse(persistence.updateSecretAllowedHostsIfUnchanged("t1", "missing", List.of(), List.of("us.example.com"), "g1:h").isPresent());
        }
    }

    // ─── Helpers ────────────────────────────────────────────────

    private static EncryptedSecret createSecret(String tenant, String key, String value, String iv, String dekId) {
        var secret = new EncryptedSecret();
        secret.setTenantId(tenant);
        secret.setKeyName(key);
        secret.setEncryptedValue(value);
        secret.setIv(iv);
        secret.setDekId(dekId);
        secret.setChecksum("sha256_check");
        secret.setDescription("Test secret");
        secret.setAllowedAgents(List.of("*"));
        secret.setCreatedAt(Instant.now());
        return secret;
    }
}
