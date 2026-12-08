/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.model.Deployment.Environment;
import org.junit.jupiter.api.*;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link PostgresDeploymentStorage} using Testcontainers.
 *
 * @since 6.0.0
 */
@DisplayName("PostgresDeploymentStorage IT")
class PostgresDeploymentStorageTest extends PostgresTestBase {

    private static PostgresDeploymentStorage storage;
    private static DataSource ds;

    @BeforeAll
    static void init() {
        var dsInstance = createDataSourceInstance();
        ds = dsInstance.get();
        storage = new PostgresDeploymentStorage(dsInstance);
    }

    @BeforeEach
    void clean() {
        try {
            truncateTables(ds, "deployments");
        } catch (SQLException ignored) {
        }
    }

    // ─── CRUD ───────────────────────────────────────────────────

    @Nested
    @DisplayName("CRUD")
    class Crud {

        @Test
        @DisplayName("setDeploymentInfo + readDeploymentInfo round-trip")
        void setAndRead() throws IResourceStore.ResourceStoreException {
            storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.deployed);

            DeploymentInfo info = storage.readDeploymentInfo("production", "agent1", 1);
            assertNotNull(info);
            assertEquals(Environment.production, info.getEnvironment());
            assertEquals("agent1", info.getAgentId());
            assertEquals(1, info.getAgentVersion());
            assertEquals(DeploymentStatus.deployed, info.getDeploymentStatus());
        }

        @Test
        @DisplayName("readDeploymentInfo non-existent — returns null")
        void readNonExistent() throws IResourceStore.ResourceStoreException {
            assertNull(storage.readDeploymentInfo("production", "ghost", 99));
        }

        @Test
        @DisplayName("upsert — updates status on conflict")
        void upsert() throws IResourceStore.ResourceStoreException {
            storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.deployed);
            storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.undeployed);

            DeploymentInfo info = storage.readDeploymentInfo("production", "agent1", 1);
            assertEquals(DeploymentStatus.undeployed, info.getDeploymentStatus());
        }
    }

    // ─── List Queries ───────────────────────────────────────────

    @Nested
    @DisplayName("List Queries")
    class ListQueries {

        @Test
        @DisplayName("readDeploymentInfos — returns all")
        void readAll() throws IResourceStore.ResourceStoreException {
            storage.setDeploymentInfo("production", "a1", 1, DeploymentStatus.deployed);
            storage.setDeploymentInfo("production", "a2", 1, DeploymentStatus.deployed);
            storage.setDeploymentInfo("test", "a3", 1, DeploymentStatus.deployed);

            List<DeploymentInfo> all = storage.readDeploymentInfos();
            assertEquals(3, all.size());
        }

        @Test
        @DisplayName("readDeploymentInfos with status filter")
        void filterByStatus() throws IResourceStore.ResourceStoreException {
            storage.setDeploymentInfo("production", "a1", 1, DeploymentStatus.deployed);
            storage.setDeploymentInfo("production", "a2", 1, DeploymentStatus.undeployed);
            storage.setDeploymentInfo("production", "a3", 1, DeploymentStatus.deployed);

            List<DeploymentInfo> deployed = storage.readDeploymentInfos("deployed");
            assertEquals(2, deployed.size());

            List<DeploymentInfo> undeployed = storage.readDeploymentInfos("undeployed");
            assertEquals(1, undeployed.size());
        }

        @Test
        @DisplayName("readDeploymentInfos empty — returns empty list")
        void readEmpty() throws IResourceStore.ResourceStoreException {
            assertTrue(storage.readDeploymentInfos().isEmpty());
        }
    }

    @Test
    @DisplayName("setUndeployedIfDeployed — stamps only a record that still says deployed")
    void setUndeployedIfDeployedNeedsADeployedRecord() throws IResourceStore.ResourceStoreException {
        storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.deployed);
        assertTrue(storage.setUndeployedIfDeployed("production", "agent1", 1, "t1"));
        assertEquals(DeploymentStatus.undeployed, storage.readDeploymentInfo("production", "agent1", 1).getDeploymentStatus(),
                "the token does not disturb the reader");
        assertFalse(storage.setUndeployedIfDeployed("production", "agent1", 1, "t2"), "already undeployed: not stamped again");
        assertFalse(storage.setUndeployedIfDeployed("production", "ghost", 1, "t1"));
        assertFalse(storage.setDeployedIfUnchanged("production", "agent1", 1, "t2"), "t1 still holds it");
    }

    @Test
    @DisplayName("setDeployedIfUnchanged — puts back a record that still carries the token, once")
    void setDeployedIfUnchangedAppliesOnce() throws IResourceStore.ResourceStoreException {
        storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.deployed);
        assertTrue(storage.setUndeployedIfDeployed("production", "agent1", 1, "t1"));

        assertTrue(storage.setDeployedIfUnchanged("production", "agent1", 1, "t1"));
        assertEquals(DeploymentStatus.deployed, storage.readDeploymentInfo("production", "agent1", 1).getDeploymentStatus());
        assertFalse(storage.setDeployedIfUnchanged("production", "agent1", 1, "t1"), "the token went with the write");
    }

    @Test
    @DisplayName("setDeployedIfUnchanged — a deploy and undeploy decided since stand")
    void setDeployedIfUnchangedLosesToANewerDecision() throws IResourceStore.ResourceStoreException {
        storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.deployed);
        assertTrue(storage.setUndeployedIfDeployed("production", "agent1", 1, "t1"));
        storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.deployed);
        storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.undeployed);

        assertFalse(storage.setDeployedIfUnchanged("production", "agent1", 1, "t1"));
        assertEquals(DeploymentStatus.undeployed, storage.readDeploymentInfo("production", "agent1", 1).getDeploymentStatus());
    }

    @Test
    @DisplayName("setDeployedIfUnchanged — another token, no token, a missing record: nothing written")
    void setDeployedIfUnchangedNeedsItsOwnToken() throws IResourceStore.ResourceStoreException {
        storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.deployed);
        assertTrue(storage.setUndeployedIfDeployed("production", "agent1", 1, "t1"));
        assertFalse(storage.setDeployedIfUnchanged("production", "agent1", 1, "t2"));
        assertFalse(storage.setDeployedIfUnchanged("production", "agent1", 1, null));
        assertFalse(storage.setDeployedIfUnchanged("production", "ghost", 1, "t1"));
        assertEquals(DeploymentStatus.undeployed, storage.readDeploymentInfo("production", "agent1", 1).getDeploymentStatus());
        assertTrue(storage.setDeployedIfUnchanged("production", "agent1", 1, "t1"));
    }

    @Test
    @DisplayName("clearWriteTokensOfUndeployed — an earlier teardown's token no longer restores; status and other records untouched")
    void clearWriteTokensOfUndeployedSupersedesEarlierRestores() throws IResourceStore.ResourceStoreException {
        storage.setDeploymentInfo("production", "agent1", 1, DeploymentStatus.deployed);
        storage.setDeploymentInfo("test", "agent1", 1, DeploymentStatus.deployed);
        storage.setDeploymentInfo("production", "agent1", 2, DeploymentStatus.deployed);
        storage.setDeploymentInfo("production", "other", 1, DeploymentStatus.deployed);
        assertTrue(storage.setUndeployedIfDeployed("production", "agent1", 1, "t1"));
        assertTrue(storage.setUndeployedIfDeployed("test", "agent1", 1, "t1"));
        assertTrue(storage.setUndeployedIfDeployed("production", "other", 1, "t1"));

        assertEquals(2, storage.clearWriteTokensOfUndeployed("agent1"));

        assertFalse(storage.setDeployedIfUnchanged("production", "agent1", 1, "t1"));
        assertFalse(storage.setDeployedIfUnchanged("test", "agent1", 1, "t1"));
        assertEquals(DeploymentStatus.undeployed, storage.readDeploymentInfo("production", "agent1", 1).getDeploymentStatus());
        assertEquals(DeploymentStatus.deployed, storage.readDeploymentInfo("production", "agent1", 2).getDeploymentStatus(),
                "a deployed record is left as it is");
        assertTrue(storage.setDeployedIfUnchanged("production", "other", 1, "t1"), "another agent's token stands");
        assertEquals(0, storage.clearWriteTokensOfUndeployed("agent1"));
    }

    @Test
    @DisplayName("a deployments table from before write_token gains the column; its rows read and restore")
    void migratesATableWithoutTheWriteToken() throws Exception {
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS deployments");
            stmt.execute("CREATE TABLE deployments (environment TEXT NOT NULL, AGENT_ID TEXT NOT NULL, AGENT_VERSION INTEGER NOT NULL, "
                    + "deployment_status TEXT NOT NULL, PRIMARY KEY (environment, AGENT_ID, AGENT_VERSION))");
            stmt.execute("INSERT INTO deployments VALUES ('production', 'legacy', 1, 'deployed')");
        }
        PostgresSchema.resetForTests();
        var migrated = new PostgresDeploymentStorage(createDataSourceInstance());

        assertEquals(DeploymentStatus.deployed, migrated.readDeploymentInfo("production", "legacy", 1).getDeploymentStatus());
        assertFalse(migrated.setDeployedIfUnchanged("production", "legacy", 1, "t1"));
        assertTrue(migrated.setUndeployedIfDeployed("production", "legacy", 1, "t1"));
        assertTrue(migrated.setDeployedIfUnchanged("production", "legacy", 1, "t1"));
    }
}
