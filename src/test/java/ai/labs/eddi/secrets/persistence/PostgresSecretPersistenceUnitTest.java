/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.persistence;

import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import javax.sql.DataSource;
import java.sql.*;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class PostgresSecretPersistenceUnitTest {

    @Mock
    private Instance<DataSource> dataSourceInstance;
    @Mock
    private DataSource dataSource;
    @Mock
    private Connection connection;
    @Mock
    private Statement statement;
    @Mock
    private PreparedStatement preparedStatement;
    @Mock
    private ResultSet resultSet;

    private PostgresSecretPersistence persistence;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        lenient().when(dataSourceInstance.get()).thenReturn(dataSource);
        lenient().when(dataSource.getConnection()).thenReturn(connection);
        lenient().when(connection.createStatement()).thenReturn(statement);
        lenient().when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        lenient().when(preparedStatement.executeQuery()).thenReturn(resultSet);

        persistence = new PostgresSecretPersistence(dataSourceInstance);
    }

    // ─── upsertSecret ───

    @Test
    void upsertSecret_happyPath() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        EncryptedSecret secret = createTestSecret();
        assertDoesNotThrow(() -> persistence.upsertSecret(secret));

        verify(preparedStatement).setString(1, "tenant-1");
        verify(preparedStatement).setString(2, "api-key");
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void upsertSecret_nullAllowedAgents_defaultsToWildcard() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        EncryptedSecret secret = createTestSecret();
        secret.setAllowedAgents(null);
        persistence.upsertSecret(secret);

        verify(preparedStatement).setString(eq(8), contains("*"));
    }

    @Test
    void upsertSecret_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        EncryptedSecret secret = createTestSecret();
        assertThrows(PersistenceException.class, () -> persistence.upsertSecret(secret));
    }

    // ─── findSecret ───

    @Test
    void findSecret_found() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        mockSecretResultSet();

        Optional<EncryptedSecret> result = persistence.findSecret("tenant-1", "api-key");

        assertTrue(result.isPresent());
        assertEquals("tenant-1", result.get().getTenantId());
        assertEquals("api-key", result.get().getKeyName());
    }

    @Test
    void findSecret_notFound_returnsEmpty() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        Optional<EncryptedSecret> result = persistence.findSecret("tenant-1", "missing-key");
        assertTrue(result.isEmpty());
    }

    @Test
    void findSecret_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        assertThrows(PersistenceException.class, () -> persistence.findSecret("t", "k"));
    }

    // ─── deleteSecret ───

    @Test
    void deleteSecret_exists_returnsTrue() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        assertTrue(persistence.deleteSecret("tenant-1", "api-key"));
    }

    @Test
    void deleteSecret_notExists_returnsFalse() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);
        assertFalse(persistence.deleteSecret("tenant-1", "missing"));
    }

    @Test
    void deleteSecret_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));
        assertThrows(PersistenceException.class, () -> persistence.deleteSecret("t", "k"));
    }

    // ─── listSecretsByTenant ───

    @Test
    void listSecretsByTenant_returnsList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, false);
        mockSecretResultSet();

        List<EncryptedSecret> secrets = persistence.listSecretsByTenant("tenant-1");
        assertEquals(2, secrets.size());
    }

    @Test
    void listSecretsByTenant_empty() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        List<EncryptedSecret> secrets = persistence.listSecretsByTenant("tenant-empty");
        assertTrue(secrets.isEmpty());
    }

    @Test
    void listSecretsByTenant_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));
        assertThrows(PersistenceException.class, () -> persistence.listSecretsByTenant("t"));
    }

    // ─── upsertDek ───

    @Test
    void upsertDek_happyPath() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        EncryptedDek dek = new EncryptedDek("dek-1", "tenant-1", 3, "encDek", "dekIv", Instant.now());
        assertDoesNotThrow(() -> persistence.upsertDek(dek));

        verify(preparedStatement).setString(1, "tenant-1");
        // The generation is part of the row's identity now — the conflict target is
        // (tenant_id, generation), so it has to be bound, not assumed.
        verify(preparedStatement).setInt(2, 3);
        verify(preparedStatement).setString(3, "encDek");
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void upsertDek_legacyConstructor_writesGenerationOne() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        persistence.upsertDek(new EncryptedDek("dek-1", "tenant-1", "encDek", "dekIv", Instant.now()));

        verify(preparedStatement).setInt(2, EncryptedDek.FIRST_GENERATION);
    }

    // ─── insertDek ───

    @Test
    void insertDek_freshGeneration_returnsTrue() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(persistence.insertDek(new EncryptedDek("dek-2", "tenant-1", 2, "encDek", "iv", Instant.now())));
    }

    @Test
    void insertDek_generationAlreadyTaken_returnsFalse() throws Exception {
        // ON CONFLICT DO NOTHING, so the loser gets zero rows back and a live
        // connection rather than an aborted transaction to unwind.
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(persistence.insertDek(new EncryptedDek("dek-2", "tenant-1", 2, "encDek", "iv", Instant.now())));
    }

    @Test
    void insertDek_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        assertThrows(PersistenceException.class,
                () -> persistence.insertDek(new EncryptedDek("dek-2", "tenant-1", 2, "encDek", "iv", Instant.now())));
    }

    // ─── updateSecretSealing ───

    @Test
    void updateSecretSealing_guardHeld_returnsTrue() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(persistence.updateSecretSealing(createTestSecret(), "dek-0"));

        verify(preparedStatement).setString(8, "dek-0");
    }

    @Test
    void updateSecretSealing_guardLost_returnsFalse() throws Exception {
        // Another writer re-sealed the row first. Nothing was written, and forcing
        // it through would replace their ciphertext with a re-seal of what they
        // already replaced.
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(persistence.updateSecretSealing(createTestSecret(), "dek-0"));
    }

    @Test
    void updateSecretSealing_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        assertThrows(PersistenceException.class, () -> persistence.updateSecretSealing(createTestSecret(), "dek-0"));
    }

    // ─── resealSecretInPlace (L10) ───

    @Test
    void resealSecretInPlace_guardsOnTheIv_andRewritesOnlyCiphertextAndIv() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(persistence.resealSecretInPlace("tenant-1", "key-1", "dek-0", "old-iv", "new-ciphertext", "new-iv"));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String statement = sql.getAllValues().getLast();
        assertTrue(statement.contains("SET encrypted_value = ?, iv = ?"), statement);
        assertTrue(statement.contains("AND iv = ?"), statement);
        assertFalse(statement.contains("last_rotated_at"), statement);
        verify(preparedStatement).setString(1, "new-ciphertext");
        verify(preparedStatement).setString(2, "new-iv");
        verify(preparedStatement).setString(5, "dek-0");
        verify(preparedStatement).setString(6, "old-iv");
    }

    @Test
    void resealSecretInPlace_withChecksum_writesItAndKeepsTheGuardLast() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(persistence.resealSecretInPlace("tenant-1", "key-1", "dek-0", "old-iv", "new-ciphertext", "new-iv", "keyed-checksum"));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String statement = sql.getAllValues().getLast();
        assertTrue(statement.contains("SET encrypted_value = ?, iv = ?, checksum = ?"), statement);
        verify(preparedStatement).setString(1, "new-ciphertext");
        verify(preparedStatement).setString(2, "new-iv");
        verify(preparedStatement).setString(3, "keyed-checksum");
        verify(preparedStatement).setString(4, "tenant-1");
        verify(preparedStatement).setString(5, "key-1");
        verify(preparedStatement).setString(6, "dek-0");
        verify(preparedStatement).setString(7, "old-iv");
    }

    // ─── updateSecretIfPresent ───

    @Test
    void updateSecretIfPresent_isAnUpdateScopedToTenantAndKey_andKeepsANullGrant() throws Exception {
        when(resultSet.next()).thenReturn(true);
        EncryptedSecret secret = createTestSecret();
        secret.setAllowedAgents(null);

        assertTrue(persistence.updateSecretIfPresent(secret).isPresent());

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String statement = sql.getAllValues().getLast();
        assertTrue(statement.strip().startsWith("UPDATE secret_vault_secrets"), statement);
        assertFalse(statement.contains("INSERT"), statement);
        assertTrue(statement.contains("WHERE tenant_id = ? AND key_name = ?"), statement);
        verify(preparedStatement).setString(1, "encVal");
        verify(preparedStatement).setBoolean(7, false); // allowed_agents kept as stored
        verify(preparedStatement).setString(8, null);
        // A grant that is kept keeps its tag: the same flag guards both columns.
        verify(preparedStatement).setBoolean(13, false);
        assertTrue(statement.contains("allowed_agents_tag = CASE WHEN ? THEN ? ELSE s.allowed_agents_tag END"), statement);
        verify(preparedStatement).setString(17, "tenant-1");
        verify(preparedStatement).setString(18, "api-key");
    }

    @Test
    void updateSecretIfPresent_vanishedRow_returnsFalse() throws Exception {
        when(resultSet.next()).thenReturn(false);

        assertFalse(persistence.updateSecretIfPresent(createTestSecret()).isPresent());
    }

    @Test
    void updateSecretIfPresent_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        assertThrows(PersistenceException.class, () -> persistence.updateSecretIfPresent(createTestSecret()));
    }

    @Test
    void resealSecretInPlace_guardLost_returnsFalse() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(persistence.resealSecretInPlace("tenant-1", "key-1", "dek-0", "old-iv", "new-ciphertext", "new-iv"));
    }

    @Test
    void resealSecretInPlace_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        assertThrows(PersistenceException.class,
                () -> persistence.resealSecretInPlace("tenant-1", "key-1", "dek-0", "old-iv", "new-ciphertext", "new-iv"));
    }

    // ─── updateSecretGrant ───

    @Test
    void updateSecretGrant_setsExactlyTheTwoGrantColumns_andNeverInserts() throws Exception {
        when(resultSet.next()).thenReturn(true);

        assertTrue(persistence.updateSecretGrant("tenant-1", "key-1", List.of("agent-a"), "desc", "g1:agents-tag").isPresent());

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String statement = sql.getAllValues().getLast();
        // The value columns must be unreachable from a grant edit, and a grant for a
        // missing key must not create a row.
        assertTrue(statement.contains("SET allowed_agents = ?::jsonb, description = ?"), statement);
        for (String column : List.of("encrypted_value", "iv", "dek_id", "checksum", "last_rotated_at", "created_at", "INSERT")) {
            assertFalse(statement.contains(column), () -> "grant update must not name " + column + ": " + statement);
        }
        verify(preparedStatement).setString(1, "[\"agent-a\"]");
        verify(preparedStatement).setString(2, "desc");
    }

    @Test
    void updateSecretGrant_noRow_returnsFalse() throws Exception {
        when(resultSet.next()).thenReturn(false);

        assertFalse(persistence.updateSecretGrant("tenant-1", "missing", List.of("*"), null, "g1:agents-tag").isPresent());
    }

    // ─── touchLastAccessed ───

    @Test
    void touchLastAccessed_writesOnlyLastAccessedAt() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        persistence.touchLastAccessed("tenant-1", "key-1", Instant.parse("2026-01-01T00:00:00Z"));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String statement = sql.getAllValues().getLast();
        // A resolve records its access with this. Naming any other column is how a
        // stale read would write back over a concurrent grant edit or rotation.
        assertTrue(statement.contains("SET last_accessed_at = ? WHERE"), statement);
        for (String column : List.of("allowed_agents", "description", "encrypted_value", "iv", "dek_id", "INSERT")) {
            assertFalse(statement.contains(column), () -> "touch must not name " + column + ": " + statement);
        }
    }

    @Test
    void touchLastAccessed_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        assertThrows(PersistenceException.class, () -> persistence.touchLastAccessed("tenant-1", "key-1", Instant.now()));
    }

    @Test
    void upsertDek_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        EncryptedDek dek = new EncryptedDek("dek-1", "tenant-1", "encDek", "iv", Instant.now());
        assertThrows(PersistenceException.class, () -> persistence.upsertDek(dek));
    }

    // ─── findDek ───

    @Test
    void findDek_found() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        mockDekResultSet(3);

        Optional<EncryptedDek> result = persistence.findDek("tenant-1");
        assertTrue(result.isPresent());
        assertEquals("tenant-1", result.get().getTenantId());
        assertEquals("encDek", result.get().getEncryptedDek());
        assertEquals(3, result.get().getGeneration());
        assertEquals("tenant-1#g3", result.get().dekId(), "this is the name ciphertext records, so it has to carry the generation");
    }

    @Test
    void findDek_rowPredatingTheGenerationColumn_readsAsGenerationOne() throws Exception {
        // A row written before the column existed reads back as 0 until the default
        // takes effect. Generation 0 names no key, so it is understood as 1 — the
        // same rule that governs a bare-tenant-id dekId.
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        mockDekResultSet(0);

        assertEquals(EncryptedDek.FIRST_GENERATION, persistence.findDek("tenant-1").orElseThrow().getGeneration());
    }

    @Test
    void findDekByGeneration_bindsTheGeneration() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        mockDekResultSet(2);

        Optional<EncryptedDek> result = persistence.findDek("tenant-1", 2);

        assertTrue(result.isPresent());
        assertEquals(2, result.get().getGeneration());
        verify(preparedStatement).setString(1, "tenant-1");
        verify(preparedStatement).setInt(2, 2);
    }

    @Test
    void listDeks_returnsEveryGeneration() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, false);
        mockDekResultSet(1);
        when(resultSet.getInt("generation")).thenReturn(1, 2);

        List<EncryptedDek> result = persistence.listDeks("tenant-1");

        assertEquals(List.of(1, 2), result.stream().map(EncryptedDek::getGeneration).toList(),
                "KEK rotation and the pre-commit verify both have to see every generation, not just the newest");
    }

    @Test
    void findDek_found_nullTimestamp() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("dek-id-1");
        when(resultSet.getString("tenant_id")).thenReturn("tenant-1");
        when(resultSet.getString("encrypted_dek")).thenReturn("encDek");
        when(resultSet.getString("iv")).thenReturn("dekIv");
        when(resultSet.getTimestamp("created_at")).thenReturn(null);

        Optional<EncryptedDek> result = persistence.findDek("tenant-1");
        assertTrue(result.isPresent());
        assertNull(result.get().getCreatedAt());
    }

    @Test
    void findDek_notFound() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        Optional<EncryptedDek> result = persistence.findDek("tenant-missing");
        assertTrue(result.isEmpty());
    }

    @Test
    void findDek_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));
        assertThrows(PersistenceException.class, () -> persistence.findDek("t"));
    }

    // ─── deleteDek ───

    @Test
    void deleteDek_happyPath() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        assertDoesNotThrow(() -> persistence.deleteDek("tenant-1"));
        verify(preparedStatement).setString(1, "tenant-1");
    }

    @Test
    void deleteDek_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));
        assertThrows(PersistenceException.class, () -> persistence.deleteDek("t"));
    }

    // ─── listAllDeks ───

    @Test
    void listAllDeks_returnsList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("id")).thenReturn("dek-1");
        when(resultSet.getString("tenant_id")).thenReturn("tenant-1");
        when(resultSet.getString("encrypted_dek")).thenReturn("encDek");
        when(resultSet.getString("iv")).thenReturn("iv");
        when(resultSet.getTimestamp("created_at")).thenReturn(Timestamp.from(Instant.now()));

        List<EncryptedDek> deks = persistence.listAllDeks();
        assertEquals(1, deks.size());
    }

    @Test
    void listAllDeks_empty() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        List<EncryptedDek> deks = persistence.listAllDeks();
        assertTrue(deks.isEmpty());
    }

    @Test
    void listAllDeks_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));
        assertThrows(PersistenceException.class, () -> persistence.listAllDeks());
    }

    // ─── getMetaValue ───

    @Test
    void getMetaValue_found() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("value")).thenReturn("meta-val");

        assertEquals("meta-val", persistence.getMetaValue("salt"));
    }

    @Test
    void getMetaValue_notFound_returnsNull() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertNull(persistence.getMetaValue("missing-key"));
    }

    @Test
    void getMetaValue_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));
        assertThrows(PersistenceException.class, () -> persistence.getMetaValue("k"));
    }

    // ─── deleteMetaValue (H6a) ───

    @Test
    void deleteMetaValue_deletesTheKey() throws Exception {
        persistence.deleteMetaValue("vault-kek-salt-pending");
        verify(preparedStatement).setString(1, "vault-kek-salt-pending");
        verify(preparedStatement).executeUpdate();
    }

    // ─── upsertSecret "not supplied" (S1) / updateDekWrapping (H6c) / conditional
    // grant (S6) ───

    @Test
    void upsertSecret_unsuppliedGrantAndDescription_areKeptOnConflict() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        EncryptedSecret secret = createTestSecret();
        secret.setAllowedAgents(null);
        secret.setDescription(null);

        persistence.upsertSecret(secret);

        // The CASE guards in the ON CONFLICT branch: false keeps the stored column.
        verify(preparedStatement).setBoolean(15, false);
        verify(preparedStatement).setBoolean(16, false);
        // allowedHosts not supplied either: kept on conflict.
        verify(preparedStatement).setBoolean(17, false);
        // And a list that is kept keeps its tag.
        verify(preparedStatement).setBoolean(18, false);
        verify(preparedStatement).setBoolean(19, false);
    }

    @Test
    void upsertSecret_suppliedGrantAndDescription_areWritten() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        EncryptedSecret secret = createTestSecret();
        secret.setAllowedAgentsTag("g1:agents-tag");

        persistence.upsertSecret(secret);

        verify(preparedStatement).setBoolean(15, true);
        verify(preparedStatement).setBoolean(16, true);
        // The supplied grant brings its tag: stored on insert, replaced on conflict.
        verify(preparedStatement).setString(13, "g1:agents-tag");
        verify(preparedStatement).setBoolean(18, true);
    }

    @Test
    void upsertSecret_suppliedAllowedHosts_areWritten() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        EncryptedSecret secret = createTestSecret();
        secret.setAllowedHosts(List.of("api.openai.com"));

        persistence.upsertSecret(secret);

        verify(preparedStatement).setString(9, "[\"api.openai.com\"]");
        verify(preparedStatement).setBoolean(17, true);
    }

    @Test
    void updateDekWrapping_isGuardedOnTheIvAndNeverInserts() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(persistence.updateDekWrapping(new EncryptedDek("id", "tenant-1", 2, "newEnc", "newIv", Instant.now()), "oldIv"));

        verify(preparedStatement).setString(5, "oldIv");
        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().noneMatch(s -> s.contains("INSERT INTO secret_vault_deks")));
    }

    @Test
    void updateSecretGrantIfUnchanged_preconditionIsSetEqualityInTheWhereClause() throws Exception {
        when(resultSet.next()).thenReturn(true);

        assertTrue(
                persistence.updateSecretGrantIfUnchanged("tenant-1", "api-key", List.of("a", "b"), List.of("a"), null, "g1:agents-tag").isPresent());

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("allowed_agents @> ?::jsonb AND allowed_agents <@ ?::jsonb")),
                sql.getAllValues().toString());
        verify(preparedStatement).setString(6, "[\"a\",\"b\"]");
        verify(preparedStatement).setString(3, "g1:agents-tag");
        // A null description must keep the stored one, in the same statement.
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("description = COALESCE(?, s.description)")), sql.getAllValues().toString());
    }

    @Test
    void bindSecretGrantTag_writesOnlyTheTag_guardedOnTheListAndTheTagThatWereRead() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(persistence.bindSecretGrantTag("tenant-1", "api-key", VaultGrantBinding.Field.AGENTS, List.of("a", "b"), null, "g1:new"));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String statement = sql.getAllValues().getLast();
        assertTrue(statement.startsWith("UPDATE secret_vault_secrets SET allowed_agents_tag = ? WHERE"), statement);
        assertTrue(statement.contains("allowed_agents_tag IS NOT DISTINCT FROM ?"), statement);
        assertTrue(statement.contains("allowed_agents @> ?::jsonb AND allowed_agents <@ ?::jsonb"), statement);
        for (String column : List.of("encrypted_value", "dek_id", "checksum", "allowed_hosts", "INSERT")) {
            assertFalse(statement.contains(column), () -> "binding a tag must not name " + column + ": " + statement);
        }
        verify(preparedStatement).setString(1, "g1:new");
        verify(preparedStatement).setString(4, null);
        verify(preparedStatement).setString(5, "[\"a\",\"b\"]");
    }

    @Test
    void bindSecretGrantTag_anOpenHostListMatchesAbsentAndEmpty() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(persistence.bindSecretGrantTag("tenant-1", "api-key", VaultGrantBinding.Field.HOSTS, null, "g1:old", "g1:new"));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String statement = sql.getAllValues().getLast();
        assertTrue(statement.contains("SET allowed_hosts_tag = ?"), statement);
        assertTrue(statement.contains("allowed_hosts IS NULL") && statement.contains("allowed_hosts = '[]'::jsonb"), statement);
        verify(preparedStatement).setString(4, "g1:old");
    }

    @Test
    void updateSecretSendAsData_writesOneColumnOfAnExistingRow() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertTrue(persistence.updateSecretSendAsData("tenant-1", "api-key", "g1:tag").isEmpty());

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String statement = sql.getAllValues().getLast();
        assertTrue(statement.startsWith("UPDATE secret_vault_secrets s SET send_as_data_tag = ? FROM"), statement);
        assertFalse(statement.contains("INSERT"), statement);
        verify(preparedStatement).setString(1, "g1:tag");
        verify(preparedStatement).setString(2, "tenant-1");
        verify(preparedStatement).setString(3, "api-key");
    }

    @Test
    void deleteDekIfWrappedWith_isGuardedOnTheIv() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(persistence.deleteDekIfWrappedWith("tenant-1", 2, "theIv"));

        verify(preparedStatement).setString(3, "theIv");
    }

    @Test
    void deleteMetaValuesWithPrefix_usesStartsWithNotLike() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(2);

        assertEquals(2, persistence.deleteMetaValuesWithPrefix("system-value:"));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(q -> q.contains("starts_with(key, ?)")), sql.getAllValues().toString());
    }

    // ─── setMetaValue ───

    @Test
    void setMetaValue_happyPath() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        assertDoesNotThrow(() -> persistence.setMetaValue("salt", "abc123"));
        verify(preparedStatement).setString(1, "salt");
        verify(preparedStatement).setString(2, "abc123");
    }

    @Test
    void setMetaValue_sqlException_throwsPersistenceException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));
        assertThrows(PersistenceException.class, () -> persistence.setMetaValue("k", "v"));
    }

    // ─── setMetaValueIfAbsent ───

    @Test
    void setMetaValueIfAbsent_insertsWithDoNothing_andReturnsStoredValue() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("value")).thenReturn("winner");

        assertEquals("winner", persistence.setMetaValueIfAbsent("k", "mine"));
        verify(resultSet).close();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("ON CONFLICT (key) DO NOTHING")), sql.getAllValues().toString());
        assertTrue(sql.getAllValues().stream().noneMatch(s -> s.contains("DO UPDATE")), "an existing value must never be replaced");
    }

    // ─── ensureSchema idempotency ───

    @Test
    void ensureSchema_calledOnlyOnce() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        persistence.findSecret("t", "k");
        persistence.findSecret("t", "k");

        // Schema init creates Statement once, subsequent calls skip
        verify(connection, times(1)).createStatement();
    }

    @Test
    void ensureSchema_migratesTheDekTableToOneRowPerGeneration() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        persistence.findSecret("t", "k");

        verify(statement).execute(contains("ADD COLUMN IF NOT EXISTS generation"));
        // While the column-level UNIQUE on tenant_id stands, a tenant cannot hold a
        // second generation and rotation has nowhere to write.
        verify(statement).execute(contains("DROP CONSTRAINT IF EXISTS secret_vault_deks_tenant_id_key"));
        // A unique INDEX rather than a constraint: only an index can be declared IF
        // NOT EXISTS, and ON CONFLICT accepts one just the same.
        verify(statement).execute(contains("uq_svd_tenant_generation"));
    }

    // ─── resultSetToSecret — allowed_agents JSON parsing ───

    @Test
    void findSecret_invalidAllowedAgentsJson_isNotTheWildcard() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("sec-1");
        when(resultSet.getString("tenant_id")).thenReturn("t");
        when(resultSet.getString("key_name")).thenReturn("k");
        when(resultSet.getString("encrypted_value")).thenReturn("ev");
        when(resultSet.getString("iv")).thenReturn("iv");
        when(resultSet.getString("dek_id")).thenReturn("dek");
        when(resultSet.getString("checksum")).thenReturn("chk");
        when(resultSet.getString("description")).thenReturn("desc");
        when(resultSet.getString("allowed_agents")).thenReturn("not-json");
        when(resultSet.getTimestamp("created_at")).thenReturn(null);
        when(resultSet.getTimestamp("last_accessed_at")).thenReturn(null);
        when(resultSet.getTimestamp("last_rotated_at")).thenReturn(null);

        Optional<EncryptedSecret> result = persistence.findSecret("t", "k");
        assertTrue(result.isPresent());
        assertEquals(Collections.singletonList(null), result.get().getAllowedAgents(), "a list that cannot be read is not 'every agent'");
    }

    @Test
    void findSecret_nullAllowedAgentsJson_defaultsToWildcard() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("sec-1");
        when(resultSet.getString("tenant_id")).thenReturn("t");
        when(resultSet.getString("key_name")).thenReturn("k");
        when(resultSet.getString("encrypted_value")).thenReturn("ev");
        when(resultSet.getString("iv")).thenReturn("iv");
        when(resultSet.getString("dek_id")).thenReturn("dek");
        when(resultSet.getString("checksum")).thenReturn("chk");
        when(resultSet.getString("description")).thenReturn("desc");
        when(resultSet.getString("allowed_agents")).thenReturn(null);
        when(resultSet.getTimestamp("created_at")).thenReturn(null);
        when(resultSet.getTimestamp("last_accessed_at")).thenReturn(null);
        when(resultSet.getTimestamp("last_rotated_at")).thenReturn(null);

        Optional<EncryptedSecret> result = persistence.findSecret("t", "k");
        assertTrue(result.isPresent());
        assertEquals(List.of("*"), result.get().getAllowedAgents());
    }

    // ─── Helpers ───

    private EncryptedSecret createTestSecret() {
        Instant now = Instant.now();
        return new EncryptedSecret("sec-1", "tenant-1", "api-key", "encVal", "iv123",
                "dek-1", "chk", "Test secret", List.of("agent-1"), now, now, now);
    }

    private void mockDekResultSet(int generation) throws SQLException {
        when(resultSet.getString("id")).thenReturn("dek-id-1");
        when(resultSet.getString("tenant_id")).thenReturn("tenant-1");
        when(resultSet.getInt("generation")).thenReturn(generation);
        when(resultSet.getString("encrypted_dek")).thenReturn("encDek");
        when(resultSet.getString("iv")).thenReturn("dekIv");
        when(resultSet.getTimestamp("created_at")).thenReturn(Timestamp.from(Instant.now()));
    }

    private void mockSecretResultSet() throws SQLException {
        Timestamp now = Timestamp.from(Instant.now());
        when(resultSet.getString("id")).thenReturn("sec-1");
        when(resultSet.getString("tenant_id")).thenReturn("tenant-1");
        when(resultSet.getString("key_name")).thenReturn("api-key");
        when(resultSet.getString("encrypted_value")).thenReturn("encVal");
        when(resultSet.getString("iv")).thenReturn("iv123");
        when(resultSet.getString("dek_id")).thenReturn("dek-1");
        when(resultSet.getString("checksum")).thenReturn("chk");
        when(resultSet.getString("description")).thenReturn("desc");
        when(resultSet.getString("allowed_agents")).thenReturn("[\"agent-1\"]");
        when(resultSet.getTimestamp("created_at")).thenReturn(now);
        when(resultSet.getTimestamp("last_accessed_at")).thenReturn(now);
        when(resultSet.getTimestamp("last_rotated_at")).thenReturn(now);
    }
}
