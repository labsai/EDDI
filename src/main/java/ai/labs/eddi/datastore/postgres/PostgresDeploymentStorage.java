/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.deployment.IDeploymentStorage;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.model.Deployment.Environment;
import io.quarkus.arc.DefaultBean;
import org.jboss.logging.Logger;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.sql.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * PostgreSQL implementation of {@link IDeploymentStorage}.
 * <p>
 * Uses a dedicated {@code deployments} table with composite PK.
 */
@ApplicationScoped
@DefaultBean
public class PostgresDeploymentStorage implements IDeploymentStorage {

    private static final Logger LOGGER = Logger.getLogger(PostgresDeploymentStorage.class);

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS deployments (
                environment TEXT NOT NULL,
                AGENT_ID TEXT NOT NULL,
                AGENT_VERSION INTEGER NOT NULL,
                deployment_status TEXT NOT NULL,
                PRIMARY KEY (environment, AGENT_ID, AGENT_VERSION)
            )
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresDeploymentStorage(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try (Connection conn = dataSourceInstance.get().getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(CREATE_TABLE);
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize deployments table", e);
        }
    }

    @Override
    public void setDeploymentInfo(String environment, String agentId, Integer agentVersion, DeploymentInfo.DeploymentStatus deploymentStatus) {
        ensureSchema();
        String sql = """
                INSERT INTO deployments (environment, AGENT_ID, AGENT_VERSION, deployment_status)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (environment, AGENT_ID, AGENT_VERSION) DO UPDATE
                SET deployment_status = EXCLUDED.deployment_status
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, environment);
            ps.setString(2, agentId);
            ps.setInt(3, agentVersion);
            ps.setString(4, deploymentStatus.toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to set deployment info", e);
        }
    }

    @Override
    public DeploymentInfo readDeploymentInfo(String environment, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT environment, AGENT_ID, AGENT_VERSION, deployment_status FROM deployments "
                + "WHERE environment = ? AND AGENT_ID = ? AND AGENT_VERSION = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, environment);
            ps.setString(2, agentId);
            ps.setInt(3, agentVersion);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                // An unreadable row is not "no row": a caller deciding whether this
                // version is deployed must not be told it is not.
                DeploymentInfo info = toDeploymentInfo(rs);
                if (info == null) {
                    throw unreadable(1);
                }
                return info;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read deployment info", e);
        }
    }

    @Override
    public List<DeploymentInfo> readDeploymentInfos() throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(null);
    }

    @Override
    public List<DeploymentInfo> readDeploymentInfos(String deploymentStatus) throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(deploymentStatus, false);
    }

    @Override
    public List<DeploymentInfo> readReadableDeploymentInfos(String deploymentStatus) throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(deploymentStatus, true);
    }

    /**
     * @param skipUnreadable
     *            leave out a row {@link #toDeploymentInfo} cannot read (it logs
     *            it); otherwise fail the whole read, so a caller that reads absence
     *            as "not deployed" never gets a partial list
     */
    private List<DeploymentInfo> readDeploymentInfos(String deploymentStatus, boolean skipUnreadable)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        List<DeploymentInfo> results = new ArrayList<>();
        String sql = deploymentStatus != null
                ? "SELECT environment, AGENT_ID, AGENT_VERSION, deployment_status FROM deployments WHERE deployment_status = ?"
                : "SELECT environment, AGENT_ID, AGENT_VERSION, deployment_status FROM deployments";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            if (deploymentStatus != null) {
                ps.setString(1, deploymentStatus);
            }
            int unreadable = 0;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    DeploymentInfo info = toDeploymentInfo(rs);
                    if (info != null) {
                        results.add(info);
                    } else {
                        unreadable++;
                    }
                }
            }
            if (unreadable > 0 && !skipUnreadable) {
                throw unreadable(unreadable);
            }
            return results;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read deployment infos", e);
        }
    }

    @Override
    public int deleteDeploymentInfos(String agentId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM deployments WHERE AGENT_ID = ?")) {
            ps.setString(1, agentId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete deployment infos", e);
        }
    }

    @Override
    public int deleteDeploymentInfo(String environment, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "DELETE FROM deployments WHERE environment = ? AND AGENT_ID = ? AND AGENT_VERSION = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, environment);
            ps.setString(2, agentId);
            ps.setInt(3, agentVersion);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete deployment info", e);
        }
    }

    /**
     * One row as a {@link DeploymentInfo}, or {@code null} when its status or its
     * environment is not one this release knows, logged. Both used to go through
     * {@code Enum.valueOf}, which threw an unchecked exception for such a row. The
     * reads now fail with a {@link IResourceStore.ResourceStoreException} instead
     * (fail closed: the orphan scan and the purge re-check rely on it), except
     * {@link #readReadableDeploymentInfos}, which leaves the row out so one bad row
     * cannot stop the startup redeploy of every other agent.
     * <p>
     * Neither is guessed. Reading an unknown status as {@code deployed} or
     * {@code undeployed} would deploy or drop an agent nobody asked for. And the
     * environment is part of the primary key that every later write uses: a row
     * read as {@code production} while it is stored as, say, {@code unrestricted}
     * would be redeployed by the sweep, while the undeploy write and the cleanup
     * delete, keyed on {@code production}, would never reach it. So only the exact
     * name of an {@link Environment} constant — what {@link #setDeploymentInfo}
     * stores — is accepted.
     * <p>
     * This differs from {@code MongoDeploymentStorage}, which reads through
     * {@link Environment#fromString} (v5 names and unknown names become
     * {@code production}); there {@code V6RenameMigration} rewrites v5 rows in
     * place first. EDDI 5 never ran on PostgreSQL, so this table holds v5 names
     * only if it was written by a pre-6.0 development build.
     */
    private DeploymentInfo toDeploymentInfo(ResultSet rs) throws SQLException {
        String environment = rs.getString("environment");
        String agentId = rs.getString("AGENT_ID");
        int agentVersion = rs.getInt("AGENT_VERSION");
        String status = rs.getString("deployment_status");
        DeploymentInfo.DeploymentStatus deploymentStatus = parseStatus(status);
        if (deploymentStatus == null) {
            LOGGER.warnf("Skipping deployment row agentId=%s version=%d: unknown deployment_status '%s' (expected one of %s)",
                    sanitize(agentId), agentVersion, sanitize(status), Arrays.toString(DeploymentInfo.DeploymentStatus.values()));
            return null;
        }
        Environment deploymentEnvironment = parseEnvironment(environment);
        if (deploymentEnvironment == null) {
            LOGGER.warnf("Skipping deployment row agentId=%s version=%d: unknown environment '%s' (expected one of %s)",
                    sanitize(agentId), agentVersion, sanitize(environment), Arrays.toString(Environment.values()));
            return null;
        }
        DeploymentInfo info = new DeploymentInfo();
        info.setEnvironment(deploymentEnvironment);
        info.setAgentId(agentId);
        info.setAgentVersion(agentVersion);
        info.setDeploymentStatus(deploymentStatus);
        return info;
    }

    /** A read that met rows it cannot read; each was logged by toDeploymentInfo. */
    private static IResourceStore.ResourceStoreException unreadable(int rows) {
        return new IResourceStore.ResourceStoreException(rows + " deployment row(s) have a status or environment this release "
                + "does not know (logged above); refusing to answer with them left out, since a missing row reads as \"not deployed\"");
    }

    /** The environment whose name is exactly {@code environment}, else null. */
    private static Environment parseEnvironment(String environment) {
        for (Environment candidate : Environment.values()) {
            if (candidate.name().equals(environment)) {
                return candidate;
            }
        }
        return null;
    }

    private static DeploymentInfo.DeploymentStatus parseStatus(String status) {
        if (status == null) {
            return null;
        }
        try {
            return DeploymentInfo.DeploymentStatus.valueOf(status);
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }
}
