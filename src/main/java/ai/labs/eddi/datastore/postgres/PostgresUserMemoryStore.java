/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.MemorySearchTerms;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.datastore.IResourceStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import ai.labs.eddi.engine.audit.AuditHmac;
import ai.labs.eddi.utils.RuntimeUtilities;

/**
 * PostgreSQL implementation of {@link IUserMemoryStore}. All data lives in a
 * single {@code usermemories} table with JSONB value column. Flat property
 * methods operate on {@code global} entries.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresUserMemoryStore implements IUserMemoryStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresUserMemoryStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * SQL predicate excluding {@linkplain IUserMemoryStore#isReservedKey reserved
     * keys}. The underscores are escaped because {@code _} is LIKE's
     * single-character wildcard: the unescaped {@code '_gdpr_%'} this replaced also
     * matched any key whose second to fifth characters spell "gdpr" (say
     * {@code agdpr1}), so the retention sweep silently never pruned those. The
     * escape character is {@code !}, not a backslash: a backslash inside a string
     * literal means something else again under
     * {@code standard_conforming_strings=off}.
     */
    static final String NOT_RESERVED_KEY = "key NOT LIKE '!_gdpr!_%' ESCAPE '!'";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS usermemories (
                id VARCHAR(64) PRIMARY KEY DEFAULT gen_random_uuid()::text,
                user_id VARCHAR(255) NOT NULL,
                key VARCHAR(255) NOT NULL,
                value JSONB,
                category VARCHAR(50) NOT NULL DEFAULT 'fact',
                visibility VARCHAR(20) NOT NULL DEFAULT 'self',
                source_agent_id VARCHAR(255),
                group_ids JSONB DEFAULT '[]'::jsonb,
                source_conversation_id VARCHAR(255),
                conflicted BOOLEAN DEFAULT FALSE,
                assessment VARCHAR(20) NOT NULL DEFAULT 'ACCEPTED',
                superseded_by VARCHAR(64),
                source_entry_ids JSONB DEFAULT '[]'::jsonb,
                origin VARCHAR(32),
                access_count INTEGER DEFAULT 0,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """;

    /**
     * Columns added after the table first shipped. {@code CREATE TABLE IF NOT
     * EXISTS} leaves an existing table as it is, so they are added separately; the
     * {@code DEFAULT} fills every existing row, which is what makes a row written
     * before contradiction resolution read as {@code ACCEPTED}.
     */
    private static final String UPGRADE_COLUMNS = """
            ALTER TABLE usermemories ADD COLUMN IF NOT EXISTS assessment VARCHAR(20) NOT NULL DEFAULT 'ACCEPTED';
            ALTER TABLE usermemories ADD COLUMN IF NOT EXISTS superseded_by VARCHAR(64);
            ALTER TABLE usermemories ADD COLUMN IF NOT EXISTS source_entry_ids JSONB DEFAULT '[]'::jsonb;
            ALTER TABLE usermemories ADD COLUMN IF NOT EXISTS origin VARCHAR(32);
            """;

    /**
     * The agent whose write produced the stored value, {@code ''} for a write no
     * agent made (the user's, an admin's). Set on every write, unlike
     * {@code source_agent_id}, which a global row keeps from its insert. NULL on a
     * row stored before the column existed, which then reads back with its owner as
     * writer.
     */
    private static final String ADD_LAST_WRITER_COLUMN = "ALTER TABLE usermemories ADD COLUMN IF NOT EXISTS last_writer_agent_id VARCHAR(255)";

    /** What {@code last_writer_agent_id} holds for a write no agent made. */
    private static final String NO_AGENT_WRITER = "";

    /**
     * The rows whose value the bound agent or no agent wrote: the SQL form of
     * {@code !UserMemoryEntry.writtenByAgentOtherThan(agentId)}. Binds the agent id
     * twice.
     */
    static final String WRITTEN_BY_THIS_OR_NO_AGENT = "(last_writer_agent_id = ? OR last_writer_agent_id = ''"
            + " OR (last_writer_agent_id IS NULL AND (source_agent_id = ? OR source_agent_id IS NULL OR source_agent_id = '')))";

    /**
     * Run by {@link #ensureSchema()} on first use, so a plain {@code CREATE INDEX}
     * here holds a lock that blocks writes to the table while it builds. A new
     * entry therefore costs an existing deployment a blocking build on its first
     * memory request after the upgrade. Paging ({@link #getEntriesPage}) orders by
     * {@code updated_at DESC, id DESC} on {@code idx_um_user_updated} alone: the
     * index yields one user's entries in recency order and only rows with an equal
     * {@code updated_at} are sorted by id, so no index of that exact order is
     * added.
     */
    private static final String CREATE_INDEXES = """
            CREATE INDEX IF NOT EXISTS idx_um_user_vis_agent_key
                ON usermemories (user_id, visibility, source_agent_id, key);
            CREATE INDEX IF NOT EXISTS idx_um_user_updated
                ON usermemories (user_id, updated_at DESC);
            CREATE INDEX IF NOT EXISTS idx_um_user_category
                ON usermemories (user_id, category);
            CREATE UNIQUE INDEX IF NOT EXISTS idx_um_upsert_global
                ON usermemories (user_id, key) WHERE visibility = 'global';
            CREATE UNIQUE INDEX IF NOT EXISTS idx_um_upsert_agent
                ON usermemories (user_id, key, source_agent_id) WHERE visibility != 'global';
            CREATE INDEX IF NOT EXISTS idx_um_user_access_count
                ON usermemories (user_id, access_count DESC);
            CREATE INDEX IF NOT EXISTS idx_um_document_cards
                ON usermemories (id) WHERE category = 'document';
            """;

    /**
     * Visibility-filtered SELECT, left deliberately un-closed: callers append the
     * optional group clause, the closing parenthesis, an ORDER BY and a LIMIT.
     */
    private static final String VISIBILITY_SELECT = """
            SELECT * FROM usermemories WHERE ((user_id = ? AND (
                (visibility = 'self' AND source_agent_id = ?)
                OR (visibility = 'global')
            """;

    /** Appended to a recall's visibility query: memory cards are loaded apart. */
    static final String NOT_A_DOCUMENT_CARD = " AND category <> '" + UserMemoryWriteRules.DOCUMENT_CATEGORY + "'";

    /** Leaves out the rows whose ids are bound as one array. */
    private static final String NOT_YET_RECALLED = " AND id <> ALL (?)";

    private static final String ORDER_BY_ACCESS_COUNT = " ORDER BY access_count DESC";
    private static final String ORDER_BY_RECENCY = " ORDER BY updated_at DESC";

    /**
     * Global upsert whose UPDATE arm only fires when the existing row is owned by
     * the writer. {@code ON CONFLICT} runs against the unique
     * {@code idx_um_upsert_global} index, so a concurrent insert of the same key
     * waits for the other transaction and then evaluates the {@code WHERE} against
     * the committed row: exactly one agent can claim a free key. A NULL owner never
     * equals the writer, and a blank one never equals a non-blank writer, so both
     * count as not owned. When the {@code WHERE} fails, no row is written and
     * {@code RETURNING} yields nothing.
     */
    private static final String UPSERT_GLOBAL_IF_OWNED = """
            INSERT INTO usermemories (user_id, key, value, category, visibility, source_agent_id,
                group_ids, source_conversation_id, conflicted, assessment, superseded_by, source_entry_ids, last_writer_agent_id, origin)
            VALUES (?, ?, ?::jsonb, ?, 'global', ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb, ?, ?)
            ON CONFLICT (user_id, key) WHERE visibility = 'global'
            DO UPDATE SET value = EXCLUDED.value, category = EXCLUDED.category,
                group_ids = EXCLUDED.group_ids,
                source_conversation_id = EXCLUDED.source_conversation_id,
                conflicted = EXCLUDED.conflicted, assessment = EXCLUDED.assessment,
                superseded_by = EXCLUDED.superseded_by, source_entry_ids = EXCLUDED.source_entry_ids,
                last_writer_agent_id = EXCLUDED.last_writer_agent_id, origin = EXCLUDED.origin,
                updated_at = CURRENT_TIMESTAMP
            WHERE usermemories.source_agent_id = EXCLUDED.source_agent_id
            RETURNING id
            """;

    /** Recall order that ranks entries by how often they have been recalled. */
    private static final String RECALL_ORDER_MOST_ACCESSED = "most_accessed";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresUserMemoryStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            // A runtime role without DDL rights keeps using the provisioned table, as it
            // did before the schema step was shared; a missing table or column still fails.
            PostgresSchema.runOnceOrUseExisting(dataSourceInstance.get(), "PostgresUserMemoryStore", "usermemories",
                    PostgresSchema.addedColumns(ADD_LAST_WRITER_COLUMN, UPGRADE_COLUMNS), stmt -> {
                        stmt.execute(CREATE_TABLE);
                        stmt.execute(ADD_LAST_WRITER_COLUMN);
                        for (String sql : (UPGRADE_COLUMNS + CREATE_INDEXES).split(";")) {
                            sql = sql.trim();
                            if (!sql.isEmpty()) {
                                stmt.execute(sql);
                            }
                        }
                    });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize usermemories table", e);
        }
    }

    // === Flat property view (reads/writes global entries in usermemories) ===

    @Override
    public Properties readProperties(String userId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT key, value FROM usermemories WHERE user_id = ? AND visibility = 'global'";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            Properties props = new Properties();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String key = rs.getString("key");
                    String valueJson = rs.getString("value");
                    if (key != null && valueJson != null) {
                        Object value = MAPPER.readValue(valueJson, Object.class);
                        props.put(key, value);
                    }
                }
            }
            return props.isEmpty() ? null : props;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to read properties for userId=" + userId, e);
        }
    }

    @Override
    public void mergeProperties(String userId, Properties properties) throws IResourceStore.ResourceStoreException {
        mergeProperties(userId, properties, null);
    }

    @Override
    public void mergeProperties(String userId, Properties properties, String origin) throws IResourceStore.ResourceStoreException {
        if (properties == null || properties.isEmpty())
            return;
        // Refused before the batch is built, so a rejected call writes nothing.
        properties.keySet().forEach(IUserMemoryStore::rejectReservedKey);
        ensureSchema();

        // Upsert each key-value pair as a global entry
        String sql = """
                INSERT INTO usermemories (user_id, key, value, category, visibility, last_writer_agent_id, origin)
                VALUES (?, ?, ?::jsonb, 'property', 'global', '', ?)
                ON CONFLICT (user_id, key) WHERE visibility = 'global'
                DO UPDATE SET value = EXCLUDED.value, assessment = 'ACCEPTED', superseded_by = NULL,
                    source_entry_ids = '[]'::jsonb, conflicted = FALSE, last_writer_agent_id = '', origin = EXCLUDED.origin,
                    updated_at = CURRENT_TIMESTAMP
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            for (Map.Entry<String, Object> entry : properties.entrySet()) {
                String key = entry.getKey();
                if ("_id".equals(key) || "userId".equals(key))
                    continue;
                ps.setString(1, userId);
                ps.setString(2, key);
                ps.setString(3, PostgresText.json(MAPPER.writeValueAsString(entry.getValue())));
                ps.setString(4, origin == null || origin.isBlank() ? null : origin);
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to merge properties for userId=" + userId, e);
        }
    }

    @Override
    public void deleteProperties(String userId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // GDPR bookkeeping keys are kept: only the admin unrestrict path and the
        // erasure cascade may remove them. So are a document library's memory cards,
        // which go with their documents.
        String sql = "DELETE FROM usermemories WHERE user_id = ? AND visibility = 'global' AND " + NOT_RESERVED_KEY + NOT_A_DOCUMENT_CARD;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete properties for userId=" + userId, e);
        }
    }

    // === Structured entries ===

    @Override
    public String upsert(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        IUserMemoryStore.rejectReservedKey(entry.key());
        return write(entry);
    }

    @Override
    public String upsertReserved(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        if (!IUserMemoryStore.isReservedKey(entry.key())) {
            throw new IllegalArgumentException("upsertReserved accepts only reserved keys, got '" + entry.key() + "'");
        }
        return write(entry);
    }

    private static final String INSERT_IF_ABSENT_GLOBAL = """
            INSERT INTO usermemories (user_id, key, value, category, visibility, source_agent_id,
                group_ids, source_conversation_id, conflicted, assessment, superseded_by, source_entry_ids, last_writer_agent_id, origin,
                access_count, created_at, updated_at)
            VALUES (?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb, ?, ?, ?,
                COALESCE(?, CURRENT_TIMESTAMP), COALESCE(?, CURRENT_TIMESTAMP))
            ON CONFLICT (user_id, key) WHERE visibility = 'global'
            DO NOTHING
            RETURNING id
            """;

    private static final String INSERT_IF_ABSENT_SCOPED = """
            INSERT INTO usermemories (user_id, key, value, category, visibility, source_agent_id,
                group_ids, source_conversation_id, conflicted, assessment, superseded_by, source_entry_ids, last_writer_agent_id, origin,
                access_count, created_at, updated_at)
            VALUES (?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb, ?, ?, ?,
                COALESCE(?, CURRENT_TIMESTAMP), COALESCE(?, CURRENT_TIMESTAMP))
            ON CONFLICT (user_id, key, source_agent_id) WHERE visibility != 'global'
            DO NOTHING
            RETURNING id
            """;

    /**
     * Atomic: {@code ON CONFLICT ... DO NOTHING} against the same unique partial
     * indexes {@link #upsert} targets, so an entry another writer created in the
     * meantime is left exactly as it is and no row comes back.
     */
    @Override
    public String insertIfAbsent(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        IUserMemoryStore.rejectReservedKey(entry.key());
        return insertIfAbsent(entry.asStatement(), 0, null, null);
    }

    @Override
    public String insertCopyIfAbsent(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        IUserMemoryStore.rejectReservedKey(entry.key());
        return insertIfAbsent(entry.withAssessment(entry.assessment(), entry.supersededBy()), entry.accessCount(), entry.createdAt(),
                entry.updatedAt());
    }

    /** A {@code null} time is the time of the insert. */
    private String insertIfAbsent(UserMemoryEntry entry, int accessCount, Instant createdAt, Instant updatedAt)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = entry.visibility() == Visibility.global ? INSERT_IF_ABSENT_GLOBAL : INSERT_IF_ABSENT_SCOPED;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.userId());
            ps.setString(2, entry.key());
            ps.setString(3, PostgresText.json(MAPPER.writeValueAsString(entry.value())));
            ps.setString(4, entry.category());
            ps.setString(5, entry.visibility() != null ? entry.visibility().name() : "self");
            ps.setString(6, entry.sourceAgentId());
            ps.setString(7, PostgresText.json(MAPPER.writeValueAsString(entry.groupIds())));
            ps.setString(8, entry.sourceConversationId());
            ps.setBoolean(9, entry.conflicted());
            ps.setString(10, entry.assessment().name());
            ps.setString(11, entry.supersededBy());
            ps.setString(12, PostgresText.json(MAPPER.writeValueAsString(entry.sourceEntryIds())));
            ps.setString(13, writerOf(entry));
            ps.setString(14, entry.origin());
            ps.setInt(15, accessCount);
            ps.setTimestamp(16, createdAt != null ? Timestamp.from(createdAt) : null);
            ps.setTimestamp(17, updatedAt != null ? Timestamp.from(updatedAt) : null);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("id") : null;
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to insert memory entry", e);
        }
    }

    @Override
    public boolean upsertIfOwnedBy(UserMemoryEntry entry, String agentId) throws IResourceStore.ResourceStoreException {
        IUserMemoryStore.checkOwnedWrite(entry, agentId);
        entry = entry.asStatement();
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(UPSERT_GLOBAL_IF_OWNED)) {
            ps.setString(1, entry.userId());
            ps.setString(2, entry.key());
            ps.setString(3, PostgresText.json(MAPPER.writeValueAsString(entry.value())));
            ps.setString(4, entry.category());
            ps.setString(5, agentId);
            ps.setString(6, PostgresText.json(MAPPER.writeValueAsString(entry.groupIds())));
            ps.setString(7, entry.sourceConversationId());
            ps.setBoolean(8, entry.conflicted());
            ps.setString(9, entry.assessment().name());
            ps.setString(10, entry.supersededBy());
            ps.setString(11, PostgresText.json(MAPPER.writeValueAsString(entry.sourceEntryIds())));
            // The writer the entry names, as MongoUserMemoryStore records it: not always
            // the owner.
            ps.setString(12, writerOf(entry));
            ps.setString(13, entry.origin());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to upsert memory entry", e);
        }
    }

    private String write(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        entry = entry.asStatement();
        ensureSchema();
        String visibility = entry.visibility() != null ? entry.visibility().name() : "self";

        // Check for cross-agent global overwrite
        if (entry.visibility() == Visibility.global) {
            String checkSql = "SELECT source_agent_id FROM usermemories WHERE user_id = ? AND key = ? AND visibility = 'global'";
            try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(checkSql)) {
                ps.setString(1, entry.userId());
                ps.setString(2, entry.key());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String existingAgent = rs.getString("source_agent_id");
                        if (existingAgent != null && !existingAgent.equals(entry.sourceAgentId())) {
                            LOGGER.infof(
                                    "[MEMORY] Cross-agent global write: key='%s', user='%s', "
                                            + "owning agent='%s' (preserved), writing agent='%s'",
                                    LogSanitizer.sanitize(entry.key()), LogSanitizer.sanitize(entry.userId()),
                                    LogSanitizer.sanitize(existingAgent), LogSanitizer.sanitize(entry.sourceAgentId()));
                        }
                    }
                }
            } catch (SQLException e) {
                throw new IResourceStore.ResourceStoreException("Failed to check global override", e);
            }
        }

        // Build upsert SQL based on visibility
        String upsertSql;
        if (entry.visibility() == Visibility.global) {
            // A global entry is keyed on (user_id, key) ONLY — it is shared across
            // agents, so any agent that merely RECALLS and rewrites it would otherwise
            // take over source_agent_id and silently steal ownership. Leaving
            // source_agent_id out of the DO UPDATE SET list is the SQL equivalent of
            // MongoDB's $setOnInsert: the INSERT still stamps the creating agent, later
            // updates keep it. Self/group entries are keyed per agent, so there
            // source_agent_id is part of the identity and updating it is correct.
            upsertSql = """
                    INSERT INTO usermemories (user_id, key, value, category, visibility, source_agent_id,
                        group_ids, source_conversation_id, conflicted, assessment, superseded_by, source_entry_ids, last_writer_agent_id, origin)
                    VALUES (?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb, ?, ?)
                    ON CONFLICT (user_id, key) WHERE visibility = 'global'
                    DO UPDATE SET value = EXCLUDED.value, category = EXCLUDED.category,
                        group_ids = EXCLUDED.group_ids,
                        source_conversation_id = EXCLUDED.source_conversation_id,
                        conflicted = EXCLUDED.conflicted, assessment = EXCLUDED.assessment,
                        superseded_by = EXCLUDED.superseded_by, source_entry_ids = EXCLUDED.source_entry_ids,
                        last_writer_agent_id = EXCLUDED.last_writer_agent_id,
                        origin = CASE WHEN EXCLUDED.category = 'document'
                            THEN COALESCE(EXCLUDED.origin, usermemories.origin) ELSE EXCLUDED.origin END,
                        updated_at = CURRENT_TIMESTAMP
                    RETURNING id
                    """;
        } else {
            upsertSql = """
                    INSERT INTO usermemories (user_id, key, value, category, visibility, source_agent_id,
                        group_ids, source_conversation_id, conflicted, assessment, superseded_by, source_entry_ids, last_writer_agent_id, origin)
                    VALUES (?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb, ?, ?)
                    ON CONFLICT (user_id, key, source_agent_id) WHERE visibility != 'global'
                    DO UPDATE SET value = EXCLUDED.value, category = EXCLUDED.category,
                        visibility = EXCLUDED.visibility, group_ids = EXCLUDED.group_ids,
                        source_conversation_id = EXCLUDED.source_conversation_id,
                        conflicted = EXCLUDED.conflicted, assessment = EXCLUDED.assessment,
                        superseded_by = EXCLUDED.superseded_by, source_entry_ids = EXCLUDED.source_entry_ids,
                        last_writer_agent_id = EXCLUDED.last_writer_agent_id,
                        origin = CASE WHEN EXCLUDED.category = 'document'
                            THEN COALESCE(EXCLUDED.origin, usermemories.origin) ELSE EXCLUDED.origin END,
                        updated_at = CURRENT_TIMESTAMP
                    RETURNING id
                    """;
        }

        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(upsertSql)) {
            ps.setString(1, entry.userId());
            ps.setString(2, entry.key());
            ps.setString(3, PostgresText.json(MAPPER.writeValueAsString(entry.value())));
            ps.setString(4, entry.category());
            ps.setString(5, visibility);
            ps.setString(6, entry.sourceAgentId());
            ps.setString(7, PostgresText.json(MAPPER.writeValueAsString(entry.groupIds())));
            ps.setString(8, entry.sourceConversationId());
            ps.setBoolean(9, entry.conflicted());
            ps.setString(10, entry.assessment().name());
            ps.setString(11, entry.supersededBy());
            ps.setString(12, PostgresText.json(MAPPER.writeValueAsString(entry.sourceEntryIds())));
            ps.setString(13, writerOf(entry));
            ps.setString(14, entry.origin());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("id");
                }
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to upsert memory entry", e);
        }
        return null;
    }

    @Override
    public void deleteEntry(String entryId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "DELETE FROM usermemories WHERE id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entryId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete memory entry", e);
        }
    }

    /**
     * One conditional {@code DELETE}. {@code IS NOT DISTINCT FROM} lets a null
     * expectation match a row stored without a timestamp.
     */
    @Override
    public boolean deleteEntryIfUnchanged(String entryId, Instant expectedUpdatedAt) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "DELETE FROM usermemories WHERE id = ? AND updated_at IS NOT DISTINCT FROM ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entryId);
            ps.setTimestamp(2, expectedUpdatedAt != null ? Timestamp.from(expectedUpdatedAt) : null);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to conditionally delete memory entry", e);
        }
    }

    @Override
    public boolean replaceIfUnchanged(String entryId, UserMemoryEntry entry, Instant expectedUpdatedAt)
            throws IResourceStore.ResourceStoreException {
        IUserMemoryStore.rejectReservedKey(entry.key());
        entry = entry.asStatement();
        ensureSchema();
        String sql = "UPDATE usermemories SET value = ?::jsonb, category = ?, visibility = ?, group_ids = ?::jsonb,"
                + " source_conversation_id = ?, conflicted = ?, assessment = ?, superseded_by = ?, source_entry_ids = ?::jsonb,"
                + " last_writer_agent_id = ?, origin = ?, updated_at = CURRENT_TIMESTAMP"
                + " WHERE id = ? AND updated_at IS NOT DISTINCT FROM ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, PostgresText.json(MAPPER.writeValueAsString(entry.value())));
            ps.setString(2, entry.category());
            ps.setString(3, entry.visibility() != null ? entry.visibility().name() : Visibility.self.name());
            ps.setString(4, PostgresText.json(MAPPER.writeValueAsString(entry.groupIds())));
            ps.setString(5, entry.sourceConversationId());
            ps.setBoolean(6, entry.conflicted());
            ps.setString(7, entry.assessment().name());
            ps.setString(8, entry.supersededBy());
            ps.setString(9, PostgresText.json(MAPPER.writeValueAsString(entry.sourceEntryIds())));
            ps.setString(10, writerOf(entry));
            ps.setString(11, entry.origin());
            ps.setString(12, entryId);
            ps.setTimestamp(13, expectedUpdatedAt != null ? Timestamp.from(expectedUpdatedAt) : null);
            return ps.executeUpdate() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to conditionally replace memory entry", e);
        }
    }

    /**
     * One conditional {@code UPDATE} that leaves {@code updated_at} alone — the
     * only write here that does.
     */
    @Override
    public boolean setAssessmentIfUnchanged(String entryId, UserMemoryEntry.Assessment assessment, String supersededBy,
                                            Instant expectedUpdatedAt)
            throws IResourceStore.ResourceStoreException {
        if (assessment == null) {
            throw new IllegalArgumentException("assessment must not be null");
        }
        ensureSchema();
        String sql = "UPDATE usermemories SET assessment = ?, superseded_by = ?, conflicted = ?"
                + " WHERE id = ? AND updated_at IS NOT DISTINCT FROM ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, assessment.name());
            ps.setString(2, assessment == UserMemoryEntry.Assessment.SUPERSEDED ? supersededBy : null);
            ps.setBoolean(3, assessment == UserMemoryEntry.Assessment.CONTESTED);
            ps.setString(4, entryId);
            ps.setTimestamp(5, expectedUpdatedAt != null ? Timestamp.from(expectedUpdatedAt) : null);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to set the assessment of a memory entry", e);
        }
    }

    @Override
    public Optional<UserMemoryEntry> findEntryById(String entryId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT * FROM usermemories WHERE id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entryId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(resultSetToEntry(rs));
                }
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to find memory entry by id", e);
        }
        return Optional.empty();
    }

    // === Queries ===

    @Override
    public List<UserMemoryEntry> getVisibleEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries)
            throws IResourceStore.ResourceStoreException {
        return visibleEntries(userId, agentId, groupIds, recallOrder, maxEntries, false, false, false);
    }

    @Override
    public List<UserMemoryEntry> getVisibleEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries,
                                                   boolean includeTainted)
            throws IResourceStore.ResourceStoreException {
        return visibleEntries(userId, agentId, groupIds, recallOrder, maxEntries, false, includeTainted, false);
    }

    @Override
    public List<UserMemoryEntry> getVisibleEntriesForVerifyingReader(String userId, String agentId, List<String> groupIds, String recallOrder,
                                                                     int maxEntries)
            throws IResourceStore.ResourceStoreException {
        return visibleEntries(userId, agentId, groupIds, recallOrder, maxEntries, true, false, false);
    }

    @Override
    public List<UserMemoryEntry> getVisibleEntriesForVerifyingReader(String userId, String agentId, List<String> groupIds, String recallOrder,
                                                                     int maxEntries, boolean includeTainted)
            throws IResourceStore.ResourceStoreException {
        return visibleEntries(userId, agentId, groupIds, recallOrder, maxEntries, true, includeTainted, false);
    }

    @Override
    public List<UserMemoryEntry> getGroupEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries,
                                                 boolean includeTainted, boolean verifyingReader)
            throws IResourceStore.ResourceStoreException {
        if (groupIds == null || groupIds.isEmpty()) {
            return new ArrayList<>();
        }
        return visibleEntries(userId, agentId, groupIds, recallOrder, maxEntries, verifyingReader, includeTainted, true);
    }

    @Override
    public List<UserMemoryEntry> searchGroupEntries(String userId, String agentId, List<String> groupIds, String query, boolean includeTainted,
                                                    boolean verifyingReader)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        if (groupIds == null || groupIds.isEmpty()) {
            return new ArrayList<>();
        }
        boolean everything = query == null || query.isBlank();
        List<String> terms = everything ? List.of() : MemorySearchTerms.tokenize(query);
        if (!everything && terms.isEmpty()) {
            return new ArrayList<>();
        }
        // A plain select: a search raises no access count. One page, also for a blank
        // query: what a model is handed stays bounded.
        String sql = groupEntriesQuery(groupIds, verifyingReader, includeTainted) + (" AND " + TERM_MATCH).repeat(terms.size()) + ORDER_BY_RECENCY
                + " LIMIT " + MAX_FILTER_RESULTS;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int parameterIndex = bindVisibility(ps, 1, userId, agentId, groupIds, verifyingReader);
            for (String term : terms) {
                String pattern = "%" + term + "%";
                for (int i = 0; i < TERM_MATCH_PARAMETERS; i++) {
                    ps.setString(parameterIndex++, pattern);
                }
            }
            List<UserMemoryEntry> entries = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(resultSetToEntry(rs));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to search group entries", e);
        }
    }

    /** Keeps only the rows the groups share; binds nothing. */
    static final String GROUP_ENTRIES_ONLY = " AND visibility = 'group'";

    /**
     * The recall query of {@link #buildVisibilityQuery} narrowed to the rows the
     * groups share: the user's own {@code group} rows and the team's lessons,
     * without document cards. Part of the query, so every {@code LIMIT} after it
     * counts those alone. Binds what {@link #buildVisibilityQuery} binds.
     * Package-private static so the SQL shape is directly assertable.
     */
    static String groupEntriesQuery(List<String> groupIds, boolean verifyingReader, boolean includeTainted) {
        return withOriginClause(buildVisibilityQuery(groupIds, verifyingReader) + NOT_A_DOCUMENT_CARD + GROUP_ENTRIES_ONLY, includeTainted);
    }

    /**
     * {@code visibilityQuery} restricted to untainted rows unless
     * {@code includeTainted} — in the query, so the {@code LIMIT} counts only rows
     * the reader is shown. A row stored before the column existed is NULL there,
     * untainted. Binds nothing.
     */
    static String withOriginClause(String visibilityQuery, boolean includeTainted) {
        return includeTainted ? visibilityQuery : visibilityQuery + " AND origin IS NULL";
    }

    private List<UserMemoryEntry> visibleEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries,
                                                 boolean verifyingReader, boolean includeTainted, boolean groupEntriesOnly)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // A document library's memory cards are not recalled as memories: they would
        // take places in the recall window, and Conversation loads them on their own,
        // capped, through getEntriesByCategory (WP-5a.3). Same rule as the MongoDB
        // store. The origin clause still applies on top.
        String visibilityQuery = groupEntriesOnly
                ? groupEntriesQuery(groupIds, verifyingReader, includeTainted)
                : withOriginClause(buildVisibilityQuery(groupIds, verifyingReader) + NOT_A_DOCUMENT_CARD, includeTainted);

        try (Connection conn = dataSourceInstance.get().getConnection()) {
            if (!RECALL_ORDER_MOST_ACCESSED.equals(recallOrder)) {
                List<UserMemoryEntry> entries = new ArrayList<>();
                collectInto(conn, new LinkedHashSet<>(), entries, visibilityQuery, userId, agentId, groupIds, verifyingReader, ORDER_BY_RECENCY,
                        maxEntries > 0 ? maxEntries : -1);
                return entries;
            }

            return mostAccessedWithRecencyReservation(conn, visibilityQuery, userId, agentId, groupIds, verifyingReader, maxEntries);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to get visible entries", e);
        }
    }

    /**
     * Visibility filter for a recall: the user's own scope — self(agentId) OR
     * group(groupIds) OR global — plus, additively, the TEAM-OWNED scope (I8):
     * entries whose owner is the synthetic {@code "group:"+groupId} user with
     * {@code group} visibility. Mirrors the Mongo store's
     * {@code buildVisibilityFilter} exactly; the two must not drift.
     * Package-private static so the SQL shape is directly assertable.
     * <p>
     * The {@code ??|} is the JDBC escape for PostgreSQL's {@code ?|} JSONB overlap
     * operator — a single {@code ?} would be parsed as a bind parameter. Bind order
     * (see {@code collectInto}): userId, agentId, then — only when groups are
     * supplied — the group ids (user scope), the derived team owner ids, and the
     * group ids again (team overlap).
     * <p>
     * For a reader that requires peer verification ({@code verifyingReader}) the
     * user's scope keeps only the rows whose value this agent or no agent wrote
     * ({@link #WRITTEN_BY_THIS_OR_NO_AGENT}, bound with the agent id twice after
     * the user scope's group ids), in the query, so the {@code LIMIT} counts only
     * rows the reader is shown. The team scope is left as it is: a team's lessons
     * are the engine's.
     */
    static String buildVisibilityQuery(List<String> groupIds, boolean verifyingReader) {
        StringBuilder sql = new StringBuilder(VISIBILITY_SELECT);
        boolean hasGroups = groupIds != null && !groupIds.isEmpty();
        if (hasGroups) {
            // `??|` is pgjdbc's escape for the jsonb `?|` overlap operator — a bare `?`
            // would be parsed by the driver as a bind placeholder.
            sql.append(" OR (visibility = 'group' AND group_ids ??| ARRAY[");
            appendPlaceholders(sql, groupIds.size());
            sql.append("])");
        }
        sql.append(")");
        if (verifyingReader) {
            sql.append(" AND ").append(WRITTEN_BY_THIS_OR_NO_AGENT);
        }
        sql.append(")");
        if (hasGroups) {
            // I8: team-owned lessons. Owner ids are DERIVED from the supplied
            // group ids at bind time, never caller-supplied strings.
            sql.append(" OR (visibility = 'group' AND user_id IN (");
            appendPlaceholders(sql, groupIds.size());
            sql.append(") AND group_ids ??| ARRAY[");
            appendPlaceholders(sql, groupIds.size());
            sql.append("])");
        }
        return sql.append(")").toString();
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            sql.append(i > 0 ? ",?" : "?");
        }
    }

    /**
     * {@code most_accessed} recall: the bulk of the window is filled by access
     * count, a reserved slice by recency (the split is computed by the shared
     * {@link RecallWindow}, so both backends mean the same thing by the recall
     * order), and the {@code access_count} increments are applied in ONE set-based
     * statement AFTER both result sets are drained.
     * <p>
     * The reserved recency slice stops {@code most_accessed} from being
     * self-reinforcing: without it only entries already inside the window ever get
     * incremented, so a freshly written entry (count 0) could never climb in once
     * the window is full. The recency query leaves out what the access query
     * already recalled (see {@code collectInto}), so an entry that tops both
     * rankings does not cost the window a slot. Mirrors
     * {@code MongoUserMemoryStore.mostAccessedWithRecencyReservation}.
     */
    private List<UserMemoryEntry> mostAccessedWithRecencyReservation(Connection conn, String visibilityQuery, String userId, String agentId,
                                                                     List<String> groupIds, boolean verifyingReader, int maxEntries)
            throws SQLException {
        var window = RecallWindow.forMaxEntries(maxEntries);

        Set<String> recalled = new LinkedHashSet<>();
        List<UserMemoryEntry> ordered = new ArrayList<>();
        collectInto(conn, recalled, ordered, visibilityQuery, userId, agentId, groupIds, verifyingReader, ORDER_BY_ACCESS_COUNT,
                window.accessSlots());
        collectInto(conn, recalled, ordered, visibilityQuery, userId, agentId, groupIds, verifyingReader, ORDER_BY_RECENCY,
                window.recencySlots());
        incrementAccessCounts(conn, recalled);

        return ordered;
    }

    /**
     * One set-based write for the whole recall — never a per-row update issued
     * while a result set is still open.
     */
    private void incrementAccessCounts(Connection conn, Collection<String> entryIds) throws SQLException {
        if (entryIds.isEmpty()) {
            return;
        }
        String updateSql = "UPDATE usermemories SET access_count = access_count + 1 WHERE id = ANY (?)";
        try (PreparedStatement up = conn.prepareStatement(updateSql)) {
            up.setArray(1, conn.createArrayOf("varchar", entryIds.toArray(new String[0])));
            up.executeUpdate();
        }
    }

    /**
     * Drains one sorted query into {@code ordered}, leaving out the rows already in
     * {@code seen} (keyed by row id). They are left out in the query, so the
     * {@code LIMIT} counts only rows that are added.
     *
     * @param limit
     *            {@code < 0} means "no limit" — the {@code LIMIT} clause is left
     *            off entirely, because neither {@code LIMIT 0} (returns nothing)
     *            nor a negative {@code LIMIT} (an outright error) can carry the
     *            "unlimited" sentinel the MongoDB store honours for
     *            {@code maxEntries <= 0}. {@code limit == 0} skips the query
     *            entirely — a zero-slot budget means there is no work to do.
     */
    private void collectInto(Connection conn, Set<String> seen, List<UserMemoryEntry> ordered, String visibilityQuery, String userId,
                             String agentId, List<String> groupIds, boolean verifyingReader, String orderBy, int limit)
            throws SQLException {
        if (limit == 0) {
            return;
        }
        String sql = visibilityQuery + (seen.isEmpty() ? "" : NOT_YET_RECALLED) + orderBy + (limit > 0 ? " LIMIT ?" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int paramIndex = bindVisibility(ps, 1, userId, agentId, groupIds, verifyingReader);
            if (!seen.isEmpty()) {
                ps.setArray(paramIndex++, conn.createArrayOf("varchar", seen.toArray(new String[0])));
            }
            if (limit > 0) {
                ps.setInt(paramIndex, limit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    var entry = resultSetToEntry(rs);
                    if (entry.id() == null || seen.add(entry.id())) {
                        ordered.add(entry);
                    }
                }
            }
        }
    }

    /**
     * Binds what {@link #buildVisibilityQuery} leaves open, from {@code paramIndex}
     * on, and returns the index after the last one.
     */
    private static int bindVisibility(PreparedStatement ps, int paramIndex, String userId, String agentId, List<String> groupIds,
                                      boolean verifyingReader)
            throws SQLException {
        ps.setString(paramIndex++, userId);
        ps.setString(paramIndex++, agentId);
        boolean hasGroups = groupIds != null && !groupIds.isEmpty();
        // Bind order must mirror buildVisibilityQuery exactly: the user scope's
        // group overlap, the writer clause of a verifying reader, then the
        // derived team owners (I8) and the team scope's group overlap.
        if (hasGroups) {
            for (String gid : groupIds) {
                ps.setString(paramIndex++, gid);
            }
        }
        if (verifyingReader) {
            ps.setString(paramIndex++, agentId);
            ps.setString(paramIndex++, agentId);
        }
        if (hasGroups) {
            for (String gid : groupIds) {
                ps.setString(paramIndex++, IUserMemoryStore.TEAM_OWNER_PREFIX + gid);
            }
            for (String gid : groupIds) {
                ps.setString(paramIndex++, gid);
            }
        }
        return paramIndex;
    }

    /**
     * One search term against an entry: its key, its value when that is a JSON
     * string, or a string element of its value when that is an array — what a
     * MongoDB {@code $regex} on the same two fields matches, and nothing more. It
     * used to be {@code value::text ILIKE ?}, the value's JSON text: {@code "true"}
     * found every boolean, a number matched by its digits, and the field names of
     * an object value matched as if they were content, so the same search answered
     * differently on the two datastores. The {@code CASE} keeps
     * {@code jsonb_array_elements} off non-arrays — SQL does not promise that the
     * {@code jsonb_typeof} test is evaluated first.
     */
    static final String TERM_MATCH = "(key ILIKE ?"
            + " OR (jsonb_typeof(value) = 'string' AND value #>> '{}' ILIKE ?)"
            + " OR EXISTS (SELECT 1 FROM jsonb_array_elements(CASE WHEN jsonb_typeof(value) = 'array' THEN value ELSE '[]'::jsonb END) e"
            + " WHERE jsonb_typeof(e) = 'string' AND e #>> '{}' ILIKE ?))";

    /** How many times {@link #TERM_MATCH} binds the term's pattern. */
    private static final int TERM_MATCH_PARAMETERS = 3;

    @Override
    public List<UserMemoryEntry> filterEntries(String userId, String query) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        if (query == null || query.isBlank()) {
            return getAllEntries(userId);
        }
        // Every term must appear in the key or the value — see MemorySearchTerms. The
        // raw query used to be the LIKE pattern, so "dog name" missed "dog_name" and a
        // "%" or "_" typed by the model acted as a wildcard. Terms are letters and
        // digits only, so nothing in them needs escaping.
        List<String> terms = MemorySearchTerms.tokenize(query);
        if (terms.isEmpty()) {
            return new ArrayList<>();
        }
        String sql = "SELECT * FROM usermemories WHERE user_id = ?" + (" AND " + TERM_MATCH).repeat(terms.size())
                + " ORDER BY updated_at DESC LIMIT " + MAX_FILTER_RESULTS;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            int parameterIndex = 2;
            for (String term : terms) {
                String pattern = "%" + term + "%";
                for (int i = 0; i < TERM_MATCH_PARAMETERS; i++) {
                    ps.setString(parameterIndex++, pattern);
                }
            }
            List<UserMemoryEntry> entries = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(resultSetToEntry(rs));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to filter entries", e);
        }
    }

    @Override
    public List<UserMemoryEntry> getEntriesByCategory(String userId, String category) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT * FROM usermemories WHERE user_id = ? AND category = ? ORDER BY updated_at DESC";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, category);
            List<UserMemoryEntry> entries = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(resultSetToEntry(rs));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to get entries by category", e);
        }
    }

    @Override
    public List<UserMemoryEntry> pageOfDocumentCards(String afterEntryIdOrNull, int limit) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // The category as a literal, so that the partial index idx_um_document_cards
        // serves the query.
        String sql = "SELECT * FROM usermemories WHERE category = '" + UserMemoryWriteRules.DOCUMENT_CATEGORY + "' AND id > ? ORDER BY id LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, afterEntryIdOrNull == null ? "" : afterEntryIdOrNull);
            ps.setInt(2, limit);
            List<UserMemoryEntry> entries = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(resultSetToEntry(rs));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to page through the document cards", e);
        }
    }

    @Override
    public Optional<UserMemoryEntry> getByKey(String userId, String key) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT * FROM usermemories WHERE user_id = ? AND key = ? LIMIT 1";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(resultSetToEntry(rs));
                }
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to get entry by key", e);
        }
        return Optional.empty();
    }

    @Override
    public List<UserMemoryEntry> getAllEntries(String userId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT * FROM usermemories WHERE user_id = ? ORDER BY updated_at DESC, id DESC";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            List<UserMemoryEntry> entries = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(resultSetToEntry(rs));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to get all entries", e);
        }
    }

    @Override
    public List<UserMemoryEntry> getEntriesPage(String userId, int offset, int limit) throws IResourceStore.ResourceStoreException {
        if (limit < 1) {
            return new ArrayList<>();
        }
        ensureSchema();
        String sql = "SELECT * FROM usermemories WHERE user_id = ? ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setInt(2, limit);
            ps.setInt(3, Math.max(offset, 0));
            List<UserMemoryEntry> entries = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(resultSetToEntry(rs));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to get a page of entries", e);
        }
    }

    // === GDPR ===

    @Override
    public void deleteAllForUser(String userId) throws IResourceStore.ResourceStoreException {
        // Parity with MongoUserMemoryStore, which has always guarded this. Erasing
        // "all entries for user null" is not a request anyone means, and the pseudonym
        // derived below refuses a null identifier rather than hashing one.
        RuntimeUtilities.checkNotNull(userId, "userId");
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM usermemories WHERE user_id = ?")) {
                ps.setString(1, userId);
                int count = ps.executeUpdate();
                // The pseudonym, not the identifier. This line records an ERASURE, so
                // writing the raw userId would leave in the log exactly the identifier
                // the erasure exists to remove (CWE-532) - and logs outlive the database
                // and travel further. AuditHmac.pseudonymFor is the same deterministic
                // SHA-256 the erasure cascade substitutes into the audit ledger, so an
                // operator can still correlate the two without either holding the id.
                LOGGER.infof("[MEMORY] GDPR delete-all for user '%s': %d entries removed",
                        AuditHmac.pseudonymFor(userId), count);
            }
        } catch (SQLException e) {
            // Pseudonymised for the same reason as the success log above: a caller that
            // logs or serialises this exception would otherwise persist the identifier
            // the erasure exists to remove (CWE-532).
            //
            // The sibling methods above deliberately keep the raw userId in their
            // messages. On a read, merge or property delete the user's data legitimately
            // exists and their identifier appears throughout the system, so the
            // identifier is diagnostics rather than a leak. Erasure is the one path where
            // the whole point is that the identifier stops existing - do not "even these
            // up" without that distinction in mind.
            throw new IResourceStore.ResourceStoreException(
                    "Failed to delete all data for user=" + AuditHmac.pseudonymFor(userId), e);
        }
    }

    @Override
    public long countEntries(String userId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT COUNT(*) FROM usermemories WHERE user_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next())
                    return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to count entries", e);
        }
        return 0;
    }

    @Override
    public long deleteOlderThan(int olderThanDays) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // Exclude GDPR system keys (e.g. _gdpr_processing_restricted) from retention
        // cleanup
        String sql = "DELETE FROM usermemories WHERE updated_at < CURRENT_TIMESTAMP - INTERVAL '1 day' * ? AND " + NOT_RESERVED_KEY;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, olderThanDays);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete old memory entries", e);
        }
    }

    // === ResultSet conversion ===

    @SuppressWarnings("unchecked")
    private UserMemoryEntry resultSetToEntry(ResultSet rs) throws SQLException {
        String visStr = rs.getString("visibility");
        Visibility vis;
        try {
            vis = visStr != null ? Visibility.valueOf(visStr) : Visibility.self;
        } catch (IllegalArgumentException e) {
            vis = Visibility.self;
        }

        Object value = null;
        String valueJson = rs.getString("value");
        if (valueJson != null) {
            try {
                value = MAPPER.readValue(valueJson, Object.class);
            } catch (Exception ignored) {
                value = valueJson;
            }
        }

        List<String> groupIds = List.of();
        String groupIdsJson = rs.getString("group_ids");
        if (groupIdsJson != null) {
            try {
                groupIds = MAPPER.readValue(groupIdsJson, List.class);
            } catch (Exception ignored) {
                // keep empty
            }
        }

        List<String> sourceEntryIds = List.of();
        String sourceEntryIdsJson = rs.getString("source_entry_ids");
        if (sourceEntryIdsJson != null) {
            try {
                sourceEntryIds = MAPPER.readValue(sourceEntryIdsJson, List.class);
            } catch (Exception ignored) {
                // keep empty
            }
        }

        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp updatedTs = rs.getTimestamp("updated_at");

        String owner = rs.getString("source_agent_id");
        return new UserMemoryEntry(rs.getString("id"), rs.getString("user_id"), rs.getString("key"), value, rs.getString("category"), vis,
                owner, groupIds, rs.getString("source_conversation_id"), rs.getBoolean("conflicted"), rs.getInt("access_count"),
                createdTs != null ? createdTs.toInstant() : null, updatedTs != null ? updatedTs.toInstant() : null,
                UserMemoryEntry.Assessment.parse(rs.getString("assessment")), rs.getString("superseded_by"), sourceEntryIds,
                lastWriterOf(rs.getString("last_writer_agent_id"), owner), rs.getString("origin"));
    }

    /**
     * What {@code last_writer_agent_id} stores for {@code entry}'s write: the
     * writer it names, which is not always its owner — a rewrite of another agent's
     * global row, a Dream merge of the user's keys.
     */
    private static String writerOf(UserMemoryEntry entry) {
        return entry.lastWriterAgentId() != null && !entry.lastWriterAgentId().isBlank() ? entry.lastWriterAgentId() : NO_AGENT_WRITER;
    }

    /**
     * The entry's {@link UserMemoryEntry#lastWriterAgentId} from the stored column:
     * {@code null} for {@link #NO_AGENT_WRITER}, the owner when the column is NULL
     * (a row stored before writers were recorded).
     */
    private static String lastWriterOf(String stored, String owner) {
        if (stored == null) {
            return owner;
        }
        return stored.isEmpty() ? null : stored;
    }
}
