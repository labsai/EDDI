/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.deployment.IDeploymentStorage;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.ReadableDeploymentInfos;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static java.lang.String.format;

/**
 * PostgreSQL implementation of {@link IDeploymentStorage}.
 * <p>
 * Uses a dedicated {@code deployments} table with composite PK.
 */
@ApplicationScoped
@DefaultBean
public class PostgresDeploymentStorage implements IDeploymentStorage {

    private static final Logger LOGGER = Logger.getLogger(PostgresDeploymentStorage.class);

    /** A row by its primary key, with the stored (raw) environment name. */
    private record RowKey(String environment, String agentId, int agentVersion) {
    }

    /** Why a row could not be read, and the raw status it was stored with. */
    private record Unreadable(String status, String reason) {
    }

    /**
     * The rows this node has met that it cannot read. A row is logged at WARN when
     * it first turns up here (or its reason changes) and at DEBUG on every later
     * read: the sweep reads every ten seconds, and one bad row used to log one WARN
     * per sweep. An entry leaves when its row reads cleanly, is deleted, or is no
     * longer returned by a read that would have returned it, so the map holds at
     * most the bad rows currently in the table.
     */
    private final Map<RowKey, Unreadable> unreadableRows = new ConcurrentHashMap<>();

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS deployments (
                environment TEXT NOT NULL,
                AGENT_ID TEXT NOT NULL,
                AGENT_VERSION INTEGER NOT NULL,
                deployment_status TEXT NOT NULL,
                write_token TEXT,
                PRIMARY KEY (environment, AGENT_ID, AGENT_VERSION)
            )
            """;

    /**
     * For a table created before {@code write_token} existed: the token a sub-agent
     * teardown stamps on the records it marks undeployed (see
     * {@link IDeploymentStorage#setDeployedIfUnchanged}).
     */
    static final String ADD_WRITE_TOKEN = "ALTER TABLE deployments ADD COLUMN IF NOT EXISTS write_token TEXT";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresDeploymentStorage(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresDeploymentStorage", stmt -> {
                stmt.execute(CREATE_TABLE);
                // Only when missing: an ALTER TABLE locks this busy table even when it
                // changes nothing.
                if (PostgresSchema.columnMissing(stmt, "deployments", "write_token")) {
                    stmt.execute(ADD_WRITE_TOKEN);
                }
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize deployments table", e);
        }
    }

    /**
     * The upsert always clears {@code write_token}: every ordinary deploy or
     * undeploy is newer than a teardown's stamp.
     */
    @Override
    public void setDeploymentInfo(String environment, String agentId, Integer agentVersion, DeploymentInfo.DeploymentStatus deploymentStatus) {
        ensureSchema();
        String sql = """
                INSERT INTO deployments (environment, AGENT_ID, AGENT_VERSION, deployment_status, write_token)
                VALUES (?, ?, ?, ?, NULL)
                ON CONFLICT (environment, AGENT_ID, AGENT_VERSION) DO UPDATE
                SET deployment_status = EXCLUDED.deployment_status, write_token = NULL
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

    /**
     * One conditional {@code UPDATE}: the row lock orders it with any other write.
     */
    @Override
    public boolean setUndeployedIfDeployed(String environment, String agentId, Integer agentVersion, String writeToken) {
        if (writeToken == null) {
            return false;
        }
        ensureSchema();
        String sql = """
                UPDATE deployments SET deployment_status = ?, write_token = ?
                WHERE environment = ? AND AGENT_ID = ? AND AGENT_VERSION = ? AND deployment_status = ?
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DeploymentInfo.DeploymentStatus.undeployed.toString());
            ps.setString(2, writeToken);
            ps.setString(3, environment);
            ps.setString(4, agentId);
            ps.setInt(5, agentVersion);
            ps.setString(6, DeploymentInfo.DeploymentStatus.deployed.toString());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to set deployment info", e);
        }
    }

    /**
     * One conditional {@code UPDATE}: the row lock orders it with any other write.
     */
    @Override
    public boolean setDeployedIfUnchanged(String environment, String agentId, Integer agentVersion, String writeToken) {
        if (writeToken == null) {
            return false;
        }
        ensureSchema();
        String sql = """
                UPDATE deployments SET deployment_status = ?, write_token = NULL
                WHERE environment = ? AND AGENT_ID = ? AND AGENT_VERSION = ? AND deployment_status = ? AND write_token = ?
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, DeploymentInfo.DeploymentStatus.deployed.toString());
            ps.setString(2, environment);
            ps.setString(3, agentId);
            ps.setInt(4, agentVersion);
            ps.setString(5, DeploymentInfo.DeploymentStatus.undeployed.toString());
            ps.setString(6, writeToken);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to restore deployment info", e);
        }
    }

    /** One conditional {@code UPDATE}; the status is not changed. */
    @Override
    public long clearWriteTokensOfUndeployed(String agentId) {
        ensureSchema();
        String sql = """
                UPDATE deployments SET write_token = NULL
                WHERE AGENT_ID = ? AND deployment_status = ? AND write_token IS NOT NULL
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, agentId);
            ps.setString(2, DeploymentInfo.DeploymentStatus.undeployed.toString());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to clear deployment write tokens", e);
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
                DeploymentInfo info = toDeploymentInfo(rs, null, null);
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

    @Override
    public List<DeploymentInfo> readReadableDeploymentInfos() throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(null, true);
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
            Set<RowKey> seen = new HashSet<>();
            List<ReadableDeploymentInfos.SkippedRow> skipped = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    DeploymentInfo info = toDeploymentInfo(rs, seen, skipped);
                    if (info != null) {
                        results.add(info);
                    } else {
                        unreadable++;
                    }
                }
            }
            // A bad row this read would have returned and did not is gone (deleted or
            // rewritten out of band): forget it.
            unreadableRows.entrySet().removeIf(entry -> (deploymentStatus == null || deploymentStatus.equals(entry.getValue().status()))
                    && !seen.contains(entry.getKey()));
            if (unreadable > 0 && !skipUnreadable) {
                throw unreadable(unreadable);
            }
            // The skipped rows come from this read's own loop, never from
            // unreadableRows: another read may prune that before the caller looks.
            return skipUnreadable ? new ReadableDeploymentInfos(results, skipped) : results;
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
            int deleted = ps.executeUpdate();
            unreadableRows.keySet().removeIf(key -> Objects.equals(key.agentId(), agentId));
            return deleted;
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
            int deleted = ps.executeUpdate();
            unreadableRows.remove(new RowKey(environment, agentId, agentVersion));
            return deleted;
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
    private DeploymentInfo toDeploymentInfo(ResultSet rs, Set<RowKey> seen, List<ReadableDeploymentInfos.SkippedRow> skipped) throws SQLException {
        String environment = rs.getString("environment");
        String agentId = rs.getString("AGENT_ID");
        int agentVersion = rs.getInt("AGENT_VERSION");
        String status = rs.getString("deployment_status");
        RowKey key = new RowKey(environment, agentId, agentVersion);
        if (seen != null) {
            seen.add(key);
        }
        DeploymentInfo.DeploymentStatus deploymentStatus = parseStatus(status);
        Environment deploymentEnvironment = parseEnvironment(environment);
        if (deploymentStatus == null || deploymentEnvironment == null) {
            if (skipped != null) {
                skipped.add(new ReadableDeploymentInfos.SkippedRow(environment, agentId, agentVersion, status));
            }
            if (deploymentStatus == null) {
                noteUnreadable(key, status,
                        format("Skipping deployment row agentId=%s version=%d: unknown deployment_status '%s' (expected one of %s)",
                                sanitize(agentId), agentVersion, sanitize(status), Arrays.toString(DeploymentInfo.DeploymentStatus.values())));
            } else {
                noteUnreadable(key, status, format("Skipping deployment row agentId=%s version=%d: unknown environment '%s' (expected one of %s)",
                        sanitize(agentId), agentVersion, sanitize(environment), Arrays.toString(Environment.values())));
            }
            return null;
        }
        if (unreadableRows.remove(key) != null) {
            LOGGER.infof("Deployment row agentId=%s version=%d is readable again", sanitize(agentId), agentVersion);
        }
        DeploymentInfo info = new DeploymentInfo();
        info.setEnvironment(deploymentEnvironment);
        info.setAgentId(agentId);
        info.setAgentVersion(agentVersion);
        info.setDeploymentStatus(deploymentStatus);
        return info;
    }

    /**
     * WARN the first time a row is unreadable for this reason, DEBUG after that.
     */
    private void noteUnreadable(RowKey key, String status, String message) {
        Unreadable previous = unreadableRows.put(key, new Unreadable(status, message));
        if (previous == null || !Objects.equals(previous.reason(), message)) {
            LOGGER.warn(message + " — logged once; later reads log it at DEBUG until the row is readable again");
        } else {
            LOGGER.debug(message);
        }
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
