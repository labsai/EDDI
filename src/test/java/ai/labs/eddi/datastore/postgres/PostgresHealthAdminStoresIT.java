/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.health.HealthAdminStoresContract;
import ai.labs.eddi.engine.health.IHealthAlertStateStore;
import ai.labs.eddi.engine.health.IHealthProfileStore;
import ai.labs.eddi.engine.health.IHealthReportLinkStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthAlertStateStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthProfileStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthReportLinkStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HealthAdminStoresContract} against PostgreSQL (Testcontainers).
 */
@DisplayName("Agent Health profile, alert-state and report-link stores (PostgreSQL)")
class PostgresHealthAdminStoresIT extends PostgresTestBase implements HealthAdminStoresContract {

    private static final DataSource DATA_SOURCE = createDataSource();

    private IHealthProfileStore profiles;
    private IHealthAlertStateStore alertStates;
    private IHealthReportLinkStore reportLinks;

    @BeforeEach
    void setUp() throws Exception {
        profiles = new PostgresHealthProfileStore(createDataSourceInstance());
        alertStates = new PostgresHealthAlertStateStore(createDataSourceInstance());
        reportLinks = new PostgresHealthReportLinkStore(createDataSourceInstance());
        // The first call of each store creates its schema; then start from empty
        // tables.
        profiles.read("nobody");
        alertStates.deleteEvaluatedBefore(Instant.EPOCH);
        reportLinks.listByAgent("nobody");
        truncateTables(DATA_SOURCE, "health_profiles", "health_alert_state", "health_report_links");
    }

    @Test
    @DisplayName("delete waits for the per-agent lock a write holds, so it cannot interleave with it")
    void deleteWaitsForTheWritersLock() throws Exception {
        profiles.write(HealthAdminStoresContract.profile("a", "alice"));
        try (Connection writer = DATA_SOURCE.getConnection()) {
            writer.setAutoCommit(false);
            try (PreparedStatement lock = writer.prepareStatement("SELECT pg_advisory_xact_lock(hashtext('health_profiles:' || ?))")) {
                lock.setString(1, "a");
                lock.execute();
            }
            CompletableFuture<?> delete = CompletableFuture.supplyAsync(() -> profiles.delete("a"));
            assertThrows(TimeoutException.class, () -> delete.get(750, TimeUnit.MILLISECONDS), "delete must block on the lock");
            assertTrue(profiles.read("a").isPresent(), "the row is untouched while the writer holds the lock");
            writer.commit();
            assertTrue(((Optional<?>) delete.get(10, TimeUnit.SECONDS)).isPresent());
        }
        assertFalse(profiles.read("a").isPresent());
        assertEquals(0, profiles.readAll(List.of("a")).size());
    }

    @Override
    public IHealthProfileStore profiles() {
        return profiles;
    }

    @Override
    public IHealthAlertStateStore alertStates() {
        return alertStates;
    }

    @Override
    public IHealthReportLinkStore reportLinks() {
        return reportLinks;
    }
}
