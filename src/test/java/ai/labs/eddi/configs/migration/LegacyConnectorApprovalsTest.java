/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.migration;

import ai.labs.eddi.configs.migration.model.MigrationLog;
import ai.labs.eddi.datastore.postgres.PostgresMigrationLogStore;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.model.SecretMetadata;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("LegacyConnectorApprovals — which legacy connectors may be served")
public class LegacyConnectorApprovalsTest {

    private final InMemoryMigrationLog log = new InMemoryMigrationLog();
    private final ISecretProvider vault = mock(ISecretProvider.class);
    private final WorkspaceSettings settings = mock(WorkspaceSettings.class);
    private final LegacyConnectorApprovals approvals = new LegacyConnectorApprovals(log, vault, settings);

    /** The migration log as both datastores keep it. */
    public static class InMemoryMigrationLog implements IMigrationLogStore {
        private final Map<String, MigrationLog> entries = new HashMap<>();

        @Override
        public MigrationLog readMigrationLog(String name) {
            return entries.get(name);
        }

        @Override
        public void createMigrationLog(MigrationLog entry) {
            entries.put(entry.getName(), entry);
        }

        public void completeTheConnectorMigration() {
            createMigrationLog(new MigrationLog(ChannelConnectorMigration.MIGRATION_KEY));
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        when(settings.isEnforcing()).thenReturn(true);
        when(settings.isStampingOwnership()).thenReturn(true);
        when(vault.isAvailable()).thenReturn(true);
        when(vault.getStoredMetadata(any())).thenReturn(mock(SecretMetadata.class));
    }

    private static Map<String, String> connector(String signingSecret) {
        return new HashMap<>(Map.of("channelId", "C1", "botToken", "${vault:bot}", "signingSecret", signingSecret));
    }

    @ParameterizedTest
    @CsvSource({"channelId,C2", "botToken,xoxb-other", "signingSecret,my-own", "teamId,T1", "groupId,group-1"})
    @DisplayName("the mark is for exactly this connector on exactly this agent: any other setting is another connector")
    void markIsForExactlyThisConnector(String key, String value) {
        log.completeTheConnectorMigration();
        assertFalse(approvals.mayServe("agent-1", connector("${vault:signing}")), "not even a shared-vault one without a mark");
        assertTrue(approvals.approve("agent-1", connector("${vault:signing}")));
        assertFalse(approvals.approve("agent-1", connector("${vault:signing}")), "once");
        assertTrue(approvals.mayServe("agent-1", connector("${vault:signing}")));

        assertFalse(approvals.mayServe("agent-2", connector("${vault:signing}")));
        var changed = connector("${vault:signing}");
        changed.put(key, value);
        assertFalse(approvals.mayServe("agent-1", changed));
    }

    @Test
    @DisplayName("until the migration is complete, one that its author cannot sign for is served; a self-held one is not")
    void beforeTheMigrationIsComplete() {
        assertTrue(approvals.mayServe("agent-1", connector("${vault:signing}")));
        assertFalse(approvals.mayServe("agent-1", connector("my-own-secret")));
        when(settings.isEnforcing()).thenReturn(false);
        assertTrue(approvals.mayServe("agent-1", connector("my-own-secret")));
        log.completeTheConnectorMigration();
        assertFalse(approvals.mayServe("agent-1", connector("my-own-secret")));
    }

    @ParameterizedTest(name = "{0} signed with {1}")
    @CsvSource({"${vault:space-x/bot},my-own,false", "${vars:bot},my-own,false", "xoxb-${vault:half},my-own,false",
            "${vault:space-x/bot},${vault:space-x/signing},false", "xoxb-literal,my-own,true", "${vault:bot},my-own,true",
            "${vault:space-x/bot},${vault:signing},true"})
    @DisplayName("an approved connector its author could move to another workspace is not served")
    void botTokenItsAuthorCanChange(String botToken, String signingSecret, boolean served) {
        log.completeTheConnectorMigration();
        var connector = connector(signingSecret);
        connector.put("botToken", botToken);
        approvals.approve("agent-1", connector);

        assertEquals(!served, approvals.isBarred(connector));
        assertEquals(served, approvals.mayServe("agent-1", connector));
        when(settings.isStampingOwnership()).thenReturn(false);
        assertTrue(approvals.mayServe("agent-1", connector), "without authorization nobody is less than an administrator");
    }

    @ParameterizedTest
    @ValueSource(strings = {"literal", "${vars:signing}", "${vault:other-tenant/signing}", "x${vault:signing}", "${vault:a}${vault:b}"})
    @DisplayName("only one whole reference to the shared vault is an administrator's secret")
    void selfHeldSigningSecrets(String signingSecret) {
        assertFalse(approvals.signedByAdministratorsSecret(connector(signingSecret)));
        assertTrue(approvals.signedByAdministratorsSecret(connector("${eddivault:default/signing}")));
    }

    @Test
    @DisplayName("nor is one EDDI vaulted for an editor, or one that does not exist yet")
    void secretsAnEditorCanWrite() throws Exception {
        var metadata = mock(SecretMetadata.class);
        when(metadata.description()).thenReturn("Auto-vaulted by AgentSetupService for agent: mine");
        when(vault.getStoredMetadata(any())).thenReturn(metadata);
        assertFalse(approvals.signedByAdministratorsSecret(connector("${vault:signing}")));

        when(vault.getStoredMetadata(any())).thenThrow(mock(ISecretProvider.SecretNotFoundException.class));
        assertFalse(approvals.signedByAdministratorsSecret(connector("${vault:signing}")));
    }

    @Test
    @DisplayName("on PostgreSQL a mark that could not be written is an error, and one that cannot be read approves nothing")
    @SuppressWarnings("unchecked")
    void failuresOnPostgres() throws Exception {
        Instance<DataSource> dataSources = mock(Instance.class);
        var dataSource = mock(DataSource.class);
        var connection = mock(Connection.class);
        when(dataSources.get()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        var insert = mock(PreparedStatement.class);
        when(insert.executeUpdate()).thenThrow(new SQLException("disk full"));
        var select = mock(PreparedStatement.class);
        when(select.executeQuery()).thenReturn(mock(ResultSet.class));
        when(connection.prepareStatement(anyString())).thenReturn(select);
        when(connection.prepareStatement(contains("INSERT"))).thenReturn(insert);
        var onPostgres = new LegacyConnectorApprovals(new PostgresMigrationLogStore(dataSources), vault, settings);

        assertThrows(IllegalStateException.class, () -> onPostgres.approve("agent-1", connector("my-own")));
        assertFalse(onPostgres.mayServe("agent-1", connector("my-own")));
        when(select.executeQuery()).thenThrow(new SQLException("down"));
        assertThrows(IllegalStateException.class, () -> onPostgres.mayServe("agent-1", connector("my-own")));
        assertEquals(0, log.entries.size());
    }
}
