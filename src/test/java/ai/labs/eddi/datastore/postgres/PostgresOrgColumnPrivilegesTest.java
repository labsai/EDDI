/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.connections.names.PostgresConnectionNameClaimStore;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.connections.grants.PostgresConnectionGrantStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.groups.budget.PostgresTeamBudgetStore;
import ai.labs.eddi.engine.memory.model.MemoryCheckpoint;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgSql;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.RatingConfig.Scale;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The upgrade from 6.7.1 to a release with the {@code org_id} column, run as a
 * database role that does not own EDDI's tables (Testcontainers): what the
 * error tells the operator, and that the statements in the upgrade guide are
 * enough.
 * <p>
 * The tables are created from the DDL of the 6.7.1 tag, not by today's stores:
 * a column this release adds and nobody documented would otherwise be there.
 */
@DisplayName("Adding org_id with a restricted PostgreSQL role (Testcontainers)")
class PostgresOrgColumnPrivilegesTest extends PostgresTestBase {

    /**
     * From the stores at tag 6.7.1: the tables and indexes this test upgrades.
     */
    private static final String[] TABLES_OF_6_7_1 = {"""
            CREATE TABLE connection_name_claims (
                tenant_id VARCHAR(255) NOT NULL,
                connection_name VARCHAR(255) NOT NULL,
                claim_token VARCHAR(64) NOT NULL,
                connection_id VARCHAR(64),
                claimed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                CONSTRAINT uq_connection_name_claims_tenant_name UNIQUE (tenant_id, connection_name)
            )
            """, """
            CREATE TABLE connection_grants (
                id VARCHAR(64) PRIMARY KEY DEFAULT gen_random_uuid()::text,
                tenant_id VARCHAR(255) NOT NULL,
                connection_name VARCHAR(255) NOT NULL,
                principal VARCHAR(255) NOT NULL,
                encrypted_access_token TEXT,
                access_token_iv VARCHAR(255),
                encrypted_refresh_token TEXT,
                refresh_token_iv VARCHAR(255),
                dek_id VARCHAR(255),
                expires_at TIMESTAMP,
                scopes JSONB,
                status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                last_refresh_at TIMESTAMP,
                version BIGINT NOT NULL DEFAULT 0,
                refresh_in_progress VARCHAR(128),
                refresh_lease_expires_at TIMESTAMP,
                UNIQUE (tenant_id, connection_name, principal)
            )
            """, "CREATE INDEX idx_cg_tenant_principal ON connection_grants (tenant_id, principal)",
            "CREATE INDEX idx_cg_principal ON connection_grants (principal)", """
                    CREATE TABLE global_variables (
                        tenant_id VARCHAR(255) NOT NULL DEFAULT 'default',
                        "key" VARCHAR(255) NOT NULL,
                        "value" TEXT NOT NULL,
                        description TEXT,
                        exportable BOOLEAN DEFAULT TRUE,
                        PRIMARY KEY (tenant_id, "key")
                    )
                    """, """
                    CREATE TABLE conversation_memories (
                        id UUID PRIMARY KEY,
                        AGENT_ID TEXT NOT NULL,
                        AGENT_VERSION INTEGER NOT NULL,
                        conversation_state TEXT NOT NULL DEFAULT 'IN_PROGRESS',
                        data JSONB NOT NULL
                    )
                    """, "CREATE INDEX idx_conv_state ON conversation_memories (conversation_state)",
            "CREATE INDEX idx_conv_agent ON conversation_memories (AGENT_ID, AGENT_VERSION)", """
                    CREATE TABLE conversation_checkpoints (
                        checkpoint_id TEXT PRIMARY KEY,
                        conversation_id TEXT NOT NULL,
                        parent_conversation_id TEXT,
                        step_index INTEGER NOT NULL,
                        created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                        triggered_by TEXT,
                        triggered_by_class TEXT,
                        data JSONB NOT NULL
                    )
                    """, "CREATE INDEX idx_ckpt_conv ON conversation_checkpoints (conversation_id, created_at DESC)", """
                    CREATE TABLE conversation_ratings (
                        id VARCHAR(64) PRIMARY KEY,
                        conversation_id VARCHAR(255) NOT NULL,
                        step_index INTEGER NOT NULL,
                        agent_id VARCHAR(255),
                        agent_version INTEGER,
                        environment VARCHAR(64),
                        channel VARCHAR(32),
                        user_id VARCHAR(255),
                        scale VARCHAR(16) NOT NULL,
                        score INTEGER NOT NULL,
                        normalized_score DOUBLE PRECISION NOT NULL,
                        tags TEXT[] NOT NULL DEFAULT '{}',
                        comment TEXT,
                        created_at TIMESTAMPTZ NOT NULL,
                        updated_at TIMESTAMPTZ NOT NULL,
                        review_status VARCHAR(16) NOT NULL DEFAULT 'NEW',
                        reviewed_by VARCHAR(255),
                        reviewed_at TIMESTAMPTZ,
                        review_note TEXT,
                        CONSTRAINT uq_conversation_rating UNIQUE (conversation_id, step_index)
                    )
                    """, "CREATE INDEX idx_conversation_ratings_agent_created ON conversation_ratings (agent_id, created_at DESC)",
            "CREATE INDEX idx_conversation_ratings_agent_version ON conversation_ratings (agent_id, agent_version)",
            "CREATE INDEX idx_conversation_ratings_user ON conversation_ratings (user_id)",
            "CREATE INDEX idx_conversation_ratings_attention ON conversation_ratings (agent_id, normalized_score) WHERE review_status = 'NEW'",
            """
                    CREATE TABLE user_conversations (
                        intent VARCHAR(255) NOT NULL,
                        user_id VARCHAR(255) NOT NULL,
                        data JSONB NOT NULL,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                        PRIMARY KEY (intent, user_id)
                    )
                    """, "CREATE INDEX idx_user_conv_conversation_id ON user_conversations ((data->>'conversationId'))", """
                    CREATE TABLE team_budget_months (
                        group_id VARCHAR(255) NOT NULL,
                        month VARCHAR(7) NOT NULL,
                        spent_usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                        adjustment_usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                        applied_transfer_ids TEXT NOT NULL DEFAULT '[]',
                        adjustments TEXT NOT NULL DEFAULT '[]',
                        expires_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (group_id, month)
                    )
                    """, "CREATE INDEX idx_team_budget_expires ON team_budget_months (expires_at_ms)", """
                    CREATE TABLE resources (
                        id UUID NOT NULL,
                        collection_name TEXT NOT NULL,
                        version INTEGER NOT NULL DEFAULT 1,
                        data JSONB NOT NULL,
                        created_at TIMESTAMP NOT NULL DEFAULT NOW(),
                        PRIMARY KEY (collection_name, id)
                    )
                    """, """
                    CREATE TABLE resources_history (
                        id UUID NOT NULL,
                        collection_name TEXT NOT NULL,
                        version INTEGER NOT NULL,
                        data JSONB NOT NULL,
                        deleted BOOLEAN NOT NULL DEFAULT FALSE,
                        created_at TIMESTAMP NOT NULL DEFAULT NOW(),
                        PRIMARY KEY (id, collection_name, version)
                    )
                    """, "CREATE INDEX idx_resources_history_id_collection ON resources_history (id, collection_name)",
            "CREATE INDEX idx_resources_collection_name ON resources (collection_name)",
            "CREATE INDEX idx_resources_history_collection_name ON resources_history (collection_name)",
            "CREATE INDEX idx_resources_data_gin ON resources USING gin (data jsonb_path_ops)",
            "CREATE INDEX idx_resources_history_data_gin ON resources_history USING gin (data jsonb_path_ops)"};

    private static final IJsonSerialization JSON = new JsonSerialization(new ObjectMapper().registerModule(new JavaTimeModule()));
    private static final Pattern DOCUMENTED = Pattern.compile("ALTER TABLE (\\w+) ADD COLUMN IF NOT EXISTS (\\w+) [^;\\n]*");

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

        asOwner(owner, TABLES_OF_6_7_1);
        asOwner(owner, "INSERT INTO connection_name_claims (tenant_id, connection_name, claim_token) VALUES ('tenant', 'crm', 'token')",
                "INSERT INTO global_variables (tenant_id, \"key\", \"value\") VALUES ('default', 'one', 'value')");
        asOwner(owner, "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA " + schema + " TO " + role);
        PostgresSchemaTestSupport.reset();
    }

    @AfterEach
    void dropTheDatabaseObjects() throws SQLException {
        PostgresSchemaTestSupport.reset();
        asOwner(createDataSource(), "DROP SCHEMA " + schema + " CASCADE", "DROP ROLE " + role);
    }

    @Test
    @DisplayName("a role without DDL rights is given every missing column's statement, and served once the owner ran the documented ones")
    void aRoleWithoutDdlRightsIsServedOnceTheColumnsAreThere() throws Exception {
        assertNamesTheFix("connection_grants", 2, () -> inDefault(() -> grants(app).find("tenant", "crm", "user")));
        assertNamesTheFix("connection_name_claims", 5, () -> inDefault(() -> claims(app).claim("tenant", "other", "token")));

        asOwner(owner, documented("connection_grants"));
        asOwner(owner, documented("connection_name_claims"));
        PostgresSchemaTestSupport.reset();

        inDefault(() -> assertTrue(grants(app).find("tenant", "crm", "user").isEmpty()));
        inDefault(() -> {
            assertTrue(claims(app).claim("tenant", "other", "token"), "a write that names the column works");
            assertFalse(claims(app).claim("tenant", "crm", "token-2"), "the row from before the upgrade still holds its name");
        });
    }

    @Test
    @DisplayName("the statements the error gives are enough as well")
    void theStatementsInTheErrorAreEnough() throws Exception {
        String message = refusal(() -> inDefault(() -> claims(app).claim("tenant", "other", "token")));
        List<String> given = new ArrayList<>();
        DOCUMENTED.matcher(message).results().forEach(match -> given.add(match.group()));

        asOwner(owner, given.toArray(String[]::new));
        PostgresSchemaTestSupport.reset();

        inDefault(() -> assertTrue(claims(app).claim("tenant", "other", "token")));
    }

    @Test
    @DisplayName("a refusal that already gives the statement for every missing column is passed on as it is")
    void aRefusalThatSaysItIsNotRepeated() {
        String statement = OrgSql.addColumnStatement("global_variables");
        var refused = new AtomicReference<SQLException>();

        SQLException thrown = assertThrows(SQLException.class,
                () -> PostgresSchema.runOnceOrUseExisting(app, "PostgresOrgColumnPrivilegesTest", "global_variables", (conn, stmt) -> {
                    try {
                        OrgSql.ensureOrgColumn(conn, "global_variables");
                    } catch (SQLException e) {
                        refused.set(e);
                        throw e;
                    }
                }, statement));

        assertSame(refused.get(), thrown);
        assertEquals(1, thrown.getMessage().split(Pattern.quote(statement), -1).length - 1, thrown.getMessage());
    }

    static List<Arguments> storesWithIndexes() {
        return List.of(
                store("conversation_memories", ds -> new PostgresConversationMemoryStore(instanceOf(ds), JSON)
                        .getActiveConversationCount("agent", 1)),
                store("conversation_checkpoints", ds -> new PostgresConversationCheckpointStore(instanceOf(ds), JSON)
                        .create(new MemoryCheckpoint("checkpoint", "conversation", null, 0, Map.of(), Instant.now(), null, null))),
                store("conversation_ratings", ds -> new PostgresConversationRatingStore(instanceOf(ds)).upsert(new ConversationRating(null,
                        "conversation", 0, "agent", 1, "production", "web", "user", Scale.THUMBS, 1, 1, List.of(), null, Instant.now(),
                        Instant.now()))),
                store("user_conversations", ds -> new PostgresUserConversationStore(instanceOf(ds), JSON)
                        .createUserConversation(new UserConversation("intent", "user", Environment.production, "agent", "conversation"))),
                store("team_budget_months", ds -> new PostgresTeamBudgetStore(instanceOf(ds)).addSpend("group", "2026-12", 1.0, Instant.now())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("storesWithIndexes")
    @DisplayName("a role that may create tables but does not own this one works once the documented column is there")
    void aRoleThatDoesNotOwnATableWithIndexesStarts(String table, StoreCall call) throws Exception {
        asOwner(createDataSource(), "GRANT CREATE ON SCHEMA " + schema + " TO " + role);
        assertNamesTheFix(table, 1, () -> inDefaultCall(call));

        asOwner(owner, documented(table));
        PostgresSchemaTestSupport.reset();

        assertDoesNotThrow(() -> inDefaultCall(call));
    }

    @Test
    @DisplayName("the two resource tables: such a role is told about each, and stores and reads once both documented columns are there")
    void theResourceTablesNeedTheirColumnToo() throws Exception {
        asOwner(createDataSource(), "GRANT CREATE ON SCHEMA " + schema + " TO " + role);
        StoreCall call = ds -> {
            var storage = new PostgresResourceStorage<>(ds, "fixtures", JSON, Map.class);
            var resource = storage.newResource(Map.of("name", "one"));
            storage.store(resource);
            assertEquals(Map.of("name", "one"), storage.read(resource.getId(), resource.getVersion()).getData());
        };
        assertNamesTheFix("resources", 1, () -> inDefaultCall(call));
        asOwner(owner, documented("resources"));
        PostgresSchemaTestSupport.reset();
        assertNamesTheFix("resources_history", 1, () -> inDefaultCall(call));
        asOwner(owner, documented("resources_history"));
        PostgresSchemaTestSupport.reset();

        assertDoesNotThrow(() -> inDefaultCall(call));
    }

    @Test
    @DisplayName("tables that have their columns are not locked: a store starts while a dump holds them")
    void aDumpDoesNotDelayAStartOnCompleteTables() throws Exception {
        asOwner(owner, documented("connection_grants"));
        asOwner(owner, documented("connection_name_claims"));
        try (Connection dump = owner.getConnection(); Statement statement = dump.createStatement()) {
            dump.setAutoCommit(false);
            statement.execute("LOCK TABLE connection_grants, connection_name_claims IN ACCESS SHARE MODE");

            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> inDefault(() -> {
                assertTrue(grants(owner).find("tenant", "crm", "user").isEmpty());
                assertTrue(claims(owner).claim("tenant", "other", "token"));
            }));
            dump.rollback();
        }
    }

    @Test
    @DisplayName("such a role is refused CREATE INDEX even for an index that exists; only one of the same table counts as there")
    void anExistingIndexIsFoundAfterTheRefusal() throws Exception {
        try (Connection conn = app.getConnection(); Statement statement = conn.createStatement()) {
            String existing = "CREATE INDEX IF NOT EXISTS idx_team_budget_expires ON team_budget_months (expires_at_ms)";
            assertEquals(OrgSql.INSUFFICIENT_PRIVILEGE, assertThrows(SQLException.class, () -> statement.execute(existing)).getSQLState());
            assertTrue(PostgresSchema.ensureIndex(conn, statement, "team_budget_months", existing));

            String ofAnotherTable = "CREATE INDEX IF NOT EXISTS idx_team_budget_expires ON user_conversations (user_id)";
            assertFalse(PostgresSchema.ensureIndex(conn, statement, "user_conversations", ofAnotherTable));
        }
    }

    @Test
    @DisplayName("an index such a role may not create is left out: the store works without it")
    void aMissingIndexDoesNotStopTheStore() throws Exception {
        asOwner(createDataSource(), "GRANT CREATE ON SCHEMA " + schema + " TO " + role);
        asOwner(owner, documented("team_budget_months"));
        asOwner(owner, "DROP INDEX idx_team_budget_expires");

        assertDoesNotThrow(() -> inDefaultCall(ds -> new PostgresTeamBudgetStore(instanceOf(ds)).addSpend("group", "2026-12", 1.0,
                Instant.now())));

        PostgresSchemaTestSupport.reset();
        inDefaultCall(ds -> new PostgresTeamBudgetStore(instanceOf(owner)).addSpend("group", "2026-12", 1.0, Instant.now()));
        try (Connection conn = owner.getConnection();
                Statement statement = conn.createStatement();
                ResultSet index = statement.executeQuery("SELECT to_regclass('idx_team_budget_expires')")) {
            assertTrue(index.next());
            assertNotNull(index.getString(1), "the owner's next start creates it");
        }
    }

    @Test
    @DisplayName("a role that may create tables but owns none of them is told the same, and starts once the column is there")
    void aRoleThatOwnsNoTableIsToldWhatToRun() throws Exception {
        asOwner(createDataSource(), "GRANT CREATE ON SCHEMA " + schema + " TO " + role);

        assertNamesTheFix("global_variables", 1, () -> inDefault(() -> variables(app).upsert(variable("two"))));

        asOwner(owner, documented("global_variables"));
        PostgresSchemaTestSupport.reset();
        assertDoesNotThrow(() -> inDefault(() -> variables(app).upsert(variable("two"))));
    }

    /**
     * The error gives the documented statement of every column 6.7.1 did not have.
     */
    private static void assertNamesTheFix(String table, int columns, Executable firstCall) throws IOException {
        String messages = refusal(firstCall);
        String[] statements = documented(table);
        assertEquals(columns, statements.length, "documented for " + table + ": " + List.of(statements));
        for (String statement : statements) {
            assertTrue(messages.contains(statement), "gives '" + statement + "': " + messages);
        }
    }

    private static String refusal(Executable firstCall) {
        StringBuilder messages = new StringBuilder();
        for (Throwable t = assertThrows(RuntimeException.class, firstCall); t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append('\n');
        }
        return messages.toString();
    }

    /** What the upgrade guide tells the owner of {@code table} to run. */
    private static String[] documented(String table) throws IOException {
        Set<String> statements = new LinkedHashSet<>();
        Matcher documented = DOCUMENTED.matcher(Files.readString(Path.of("docs", "upgrading-from-6.5.md")));
        while (documented.find()) {
            if (documented.group(1).equals(table)) {
                statements.add(documented.group());
            }
        }
        return statements.toArray(String[]::new);
    }

    private interface StoreCall {
        void on(DataSource ds) throws Exception;
    }

    private static Arguments store(String table, StoreCall call) {
        return Arguments.of(table, call);
    }

    private void inDefaultCall(StoreCall call) throws Exception {
        OrgContext.callAs(OrgId.DEFAULT, () -> {
            call.on(app);
            return null;
        });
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
