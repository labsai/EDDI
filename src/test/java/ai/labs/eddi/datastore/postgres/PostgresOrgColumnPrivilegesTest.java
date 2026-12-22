/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.connections.names.PostgresConnectionNameClaimStore;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.connections.grants.PostgresConnectionGrantStore;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgSql;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The upgrade to a release with the {@code org_id} column, run as a database
 * role that does not own EDDI's tables (Testcontainers): what the error tells
 * the operator, and that the statement it and the upgrade guide name is enough.
 */
@DisplayName("Adding org_id with a restricted PostgreSQL role (Testcontainers)")
class PostgresOrgColumnPrivilegesTest extends PostgresTestBase {

    private String schema;
    private String role;
    private PGSimpleDataSource owner;
    private PGSimpleDataSource app;

    @BeforeEach
    void anUpgradedDatabaseWithARestrictedRole() throws Exception {
        PostgresSchemaTestSupport.reset();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        schema = "org_priv_" + suffix;
        role = "org_app_" + suffix;
        asOwner(createDataSource(), "CREATE SCHEMA " + schema, "CREATE ROLE " + role + " LOGIN PASSWORD 'fixture'",
                "GRANT USAGE ON SCHEMA " + schema + " TO " + role);
        owner = inSchema((PGSimpleDataSource) createDataSource());
        app = inSchema((PGSimpleDataSource) createDataSource());
        app.setUser(role);
        app.setPassword("fixture");

        // the owner's own start creates the tables; without the column they are what
        // the previous release left behind
        inDefault(() -> {
            grants(owner).find("tenant", "crm", "user");
            claims(owner).claim("tenant", "crm", "token");
            variables(owner).upsert(variable("one"));
        });
        for (String table : new String[]{"connection_grants", "connection_name_claims", "global_variables"}) {
            asOwner(owner, "ALTER TABLE " + table + " DROP COLUMN org_id");
        }
        asOwner(owner, "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA " + schema + " TO " + role);
        PostgresSchemaTestSupport.reset();
    }

    @AfterEach
    void dropTheDatabaseObjects() throws SQLException {
        PostgresSchemaTestSupport.reset();
        asOwner(createDataSource(), "DROP SCHEMA " + schema + " CASCADE", "DROP ROLE " + role);
    }

    @Test
    @DisplayName("a role without DDL rights is refused by name, and served once the owner ran the documented statement")
    void aRoleWithoutDdlRightsIsServedOnceTheColumnsAreThere() throws Exception {
        assertNamesTheFix("connection_grants", () -> inDefault(() -> grants(app).find("tenant", "crm", "user")));
        assertNamesTheFix("connection_name_claims", () -> inDefault(() -> claims(app).claim("tenant", "other", "token")));

        asOwner(owner, OrgSql.addColumnStatement("connection_grants"), OrgSql.addColumnStatement("connection_name_claims"));
        PostgresSchemaTestSupport.reset();

        inDefault(() -> assertTrue(grants(app).find("tenant", "crm", "user").isEmpty()));
        inDefault(() -> {
            assertTrue(claims(app).claim("tenant", "other", "token"), "a write that names the column works");
            assertFalse(claims(app).claim("tenant", "crm", "token-2"), "the row from before the upgrade still holds its name");
        });
    }

    @Test
    @DisplayName("a role that may create tables but owns none of them is told the same, and starts once the column is there")
    void aRoleThatOwnsNoTableIsToldWhatToRun() throws Exception {
        asOwner(createDataSource(), "GRANT CREATE ON SCHEMA " + schema + " TO " + role);

        assertNamesTheFix("global_variables", () -> inDefault(() -> variables(app).upsert(variable("two"))));

        asOwner(owner, OrgSql.addColumnStatement("global_variables"));
        PostgresSchemaTestSupport.reset();
        assertDoesNotThrow(() -> inDefault(() -> variables(app).upsert(variable("two"))));
    }

    private static void assertNamesTheFix(String table, Executable firstCall) {
        Throwable refused = assertThrows(RuntimeException.class, firstCall);
        StringBuilder messages = new StringBuilder();
        for (Throwable t = refused; t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains("org_id"), "names the missing column: " + messages);
        assertTrue(messages.toString().contains(OrgSql.addColumnStatement(table)), "names the statement to run: " + messages);
    }

    private static PostgresConnectionGrantStore grants(DataSource ds) {
        return new PostgresConnectionGrantStore(instanceOf(ds));
    }

    private static PostgresConnectionNameClaimStore claims(DataSource ds) {
        return new PostgresConnectionNameClaimStore(instanceOf(ds));
    }

    private static PostgresGlobalVariableStore variables(DataSource ds) {
        return new PostgresGlobalVariableStore(instanceOf(ds));
    }

    private static GlobalVariable variable(String key) {
        return new GlobalVariable("default", key, "value", null, null);
    }

    private PGSimpleDataSource inSchema(PGSimpleDataSource ds) {
        ds.setCurrentSchema(schema);
        return ds;
    }

    private static void asOwner(DataSource ds, String... statements) throws SQLException {
        try (Connection conn = ds.getConnection(); Statement statement = conn.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static void inDefault(Runnable work) {
        OrgContext.runAs(OrgId.DEFAULT, work);
    }
}
