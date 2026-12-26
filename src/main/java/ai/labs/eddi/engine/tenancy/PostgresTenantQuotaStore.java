/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy;

import java.util.HashMap;
import java.util.Map;
import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import ai.labs.eddi.engine.tenancy.model.UsageSnapshot;
import static ai.labs.eddi.engine.tenancy.ITenantQuotaStore.accountingUnavailable;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.*;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PostgreSQL-backed tenant quota store. Uses
 * {@code UPDATE ... WHERE ... RETURNING} for atomic counter operations — safe
 * for multi-instance deployments.
 * <p>
 * Schema is auto-created via {@code CREATE TABLE IF NOT EXISTS} on first
 * access, following the established pattern from
 * {@code PostgresGlobalVariableStore}.
 * <p>
 * Tables:
 * <ul>
 * <li>{@code tenant_quotas} — quota configuration</li>
 * <li>{@code tenant_usage} — usage counters in wall-clock-aligned windows (day,
 * minute, calendar month)</li>
 * <li>{@code tenant_agent_reservations} — agents being deployed, until their
 * deployment is recorded</li>
 * </ul>
 *
 * @since 6.0.0
 */
@DefaultBean
@ApplicationScoped
public class PostgresTenantQuotaStore implements ITenantQuotaStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresTenantQuotaStore.class);

    private static final String CREATE_QUOTAS_TABLE = """
            CREATE TABLE IF NOT EXISTS tenant_quotas (
                tenant_id VARCHAR(255) PRIMARY KEY,
                max_conversations_per_day INT NOT NULL DEFAULT -1,
                max_agents_per_tenant INT NOT NULL DEFAULT -1,
                max_api_calls_per_minute INT NOT NULL DEFAULT -1,
                max_monthly_cost_usd DOUBLE PRECISION NOT NULL DEFAULT -1.0,
                enabled BOOLEAN NOT NULL DEFAULT TRUE
            )
            """;

    private static final String CREATE_USAGE_TABLE = """
            CREATE TABLE IF NOT EXISTS tenant_usage (
                tenant_id VARCHAR(255) PRIMARY KEY,
                conversations_today INT NOT NULL DEFAULT 0,
                day_start BIGINT NOT NULL DEFAULT 0,
                api_calls_this_minute INT NOT NULL DEFAULT 0,
                minute_start BIGINT NOT NULL DEFAULT 0,
                monthly_cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0,
                cost_month VARCHAR(10),
                reserved_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0,
                reserved_since BIGINT NOT NULL DEFAULT 0,
                reserved_last_at BIGINT NOT NULL DEFAULT 0
            )
            """;

    /** One row per deployment that is being recorded. */
    private static final String CREATE_AGENT_RESERVATIONS_TABLE = """
            CREATE TABLE IF NOT EXISTS tenant_agent_reservations (
                token VARCHAR(64) PRIMARY KEY,
                tenant_id VARCHAR(255) NOT NULL,
                agent_id VARCHAR(255) NOT NULL,
                expires_at BIGINT NOT NULL
            )
            """;

    /** Tables created before cost reservations existed get the columns. */
    private static final String ADD_RESERVATION_COLUMNS = """
            ALTER TABLE tenant_usage
                ADD COLUMN IF NOT EXISTS reserved_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0,
                ADD COLUMN IF NOT EXISTS reserved_since BIGINT NOT NULL DEFAULT 0,
                ADD COLUMN IF NOT EXISTS reserved_last_at BIGINT NOT NULL DEFAULT 0
            """;

    /**
     * Held total as an expression: 0 when its newest hold is older than the stale
     * bound (parameter) — so every hold in it is — else the stored value. Not the
     * epoch alone: overlapping turns keep the total held longer than any one turn,
     * and expiring by epoch dropped holds still running. Takes one parameter, used
     * three times by {@link #RESERVE_COST}.
     */
    private static final String EFFECTIVE_RESERVED = "(CASE WHEN reserved_since > 0 AND GREATEST(reserved_since, reserved_last_at) < ? "
            + "THEN 0.0 ELSE reserved_usd END)";

    /**
     * One atomic statement: the {@code WHERE} checks {@code cost + held + amount <=
     * limit} on the current row and the {@code SET} adds the hold. Every SET
     * expression reads the row as it was before the update.
     */
    private static final String RESERVE_COST = """
            UPDATE tenant_usage SET
                reserved_since = CASE WHEN %1$s <= 0 THEN ? ELSE reserved_since END,
                reserved_usd = %1$s + ?,
                reserved_last_at = ?
            WHERE tenant_id = ? AND cost_month >= ?
              AND monthly_cost_usd + %1$s + ? <= ?
            RETURNING reserved_since
            """.formatted(EFFECTIVE_RESERVED);

    /**
     * Rolls an earlier month, or none, but never a later one: a call that read its
     * clock just before the month turned, or a node whose clock lags, would zero
     * what others already spent in the new month. Such a call counts into the later
     * month instead, as for {@link #INCREMENT_CONVERSATIONS}. {@code yyyy-MM} sorts
     * as text.
     */
    private static final String ROLL_MONTH = """
            UPDATE tenant_usage SET monthly_cost_usd = 0.0, cost_month = ?
            WHERE tenant_id = ? AND (cost_month IS NULL OR cost_month < ?)
            """;

    private static final String RELEASE_COST = """
            UPDATE tenant_usage SET
                reserved_usd = GREATEST(0.0, reserved_usd - ?),
                reserved_since = CASE WHEN reserved_usd - ? <= 0.000000001 THEN 0 ELSE reserved_since END
            WHERE tenant_id = ? AND reserved_since = ?
            """;

    /**
     * Materialises the single usage row for a tenant with neutral counters and
     * correctly truncated window starts. Never touches an existing row.
     */
    private static final String ENSURE_USAGE_ROW = """
            INSERT INTO tenant_usage
                (tenant_id, conversations_today, day_start,
                 api_calls_this_minute, minute_start,
                 monthly_cost_usd, cost_month)
            VALUES (?, 0, ?, 0, ?, 0.0, NULL)
            ON CONFLICT (tenant_id) DO NOTHING
            """;

    /**
     * {@code day_start >= ?}, not {@code =}, matching
     * {@code MongoTenantQuotaStore}'s {@code Filters.gte}.
     * <p>
     * Exact equality made a stored window that is <em>ahead</em> of the caller's
     * clock unmatchable in every direction: the fast path missed (M+1 != M), the
     * materialise-or-roll missed (its guard is {@code stored < now}), and the retry
     * missed — so a node whose clock stepped backwards (NTP correction, VM
     * suspend/resume) or lagged another instance by a minute denied every single
     * request with "limit reached" until wall-clock time caught up. A window ahead
     * of us is still a current window; counting into it is the conservative answer
     * and it is what the MongoDB backend already did for the same input.
     */
    private static final String INCREMENT_CONVERSATIONS = """
            UPDATE tenant_usage SET conversations_today = conversations_today + 1
            WHERE tenant_id = ? AND day_start >= ? AND conversations_today < ?
            RETURNING conversations_today
            """;

    /**
     * Materialise-or-roll for the daily window. The {@code WHERE} on the
     * {@code DO UPDATE} is load-bearing: without it a row whose window is still
     * current is rewritten (or reported as updated) even when the counter has
     * already reached the limit, which silently voids the cap.
     */
    private static final String ENSURE_AND_ROLL_DAY_WINDOW = """
            INSERT INTO tenant_usage
                (tenant_id, conversations_today, day_start,
                 api_calls_this_minute, minute_start,
                 monthly_cost_usd, cost_month)
            VALUES (?, 0, ?, 0, ?, 0.0, NULL)
            ON CONFLICT (tenant_id) DO UPDATE SET
                conversations_today = 0,
                day_start = ?
            WHERE tenant_usage.day_start < ?
            """;

    /**
     * See {@link #INCREMENT_CONVERSATIONS} for why the window match is {@code >=}.
     */
    private static final String INCREMENT_API_CALLS = """
            UPDATE tenant_usage SET api_calls_this_minute = api_calls_this_minute + 1
            WHERE tenant_id = ? AND minute_start >= ? AND api_calls_this_minute < ?
            RETURNING api_calls_this_minute
            """;

    /**
     * Materialise-or-roll for the per-minute window. See
     * {@link #ENSURE_AND_ROLL_DAY_WINDOW} for why the {@code WHERE} matters.
     */
    private static final String ENSURE_AND_ROLL_MINUTE_WINDOW = """
            INSERT INTO tenant_usage
                (tenant_id, conversations_today, day_start,
                 api_calls_this_minute, minute_start,
                 monthly_cost_usd, cost_month)
            VALUES (?, 0, ?, 0, ?, 0.0, NULL)
            ON CONFLICT (tenant_id) DO UPDATE SET
                api_calls_this_minute = 0,
                minute_start = ?
            WHERE tenant_usage.minute_start < ?
            """;

    /** The ids of the charges {@link #tryAddCostOnce} has added. */
    private static final String CREATE_CHARGES_TABLE = """
            CREATE TABLE IF NOT EXISTS tenant_cost_charges (
                tenant_id TEXT NOT NULL,
                charge_id TEXT NOT NULL,
                expires_at BIGINT NOT NULL,
                PRIMARY KEY (tenant_id, charge_id)
            )
            """;

    /** For the sweep of expired ids. */
    private static final String CREATE_CHARGES_INDEX = """
            CREATE INDEX IF NOT EXISTS idx_tenant_cost_charges_expiry ON tenant_cost_charges (expires_at)
            """;

    /** See {@link #ROLL_MONTH} for why a later month is kept. */
    private static final String ADD_COST = """
            UPDATE tenant_usage SET
                monthly_cost_usd = CASE WHEN cost_month >= ? THEN monthly_cost_usd + ? ELSE ? END,
                cost_month = GREATEST(cost_month, ?)
            WHERE tenant_id = ?
            RETURNING monthly_cost_usd
            """;

    private final Instance<DataSource> dataSourceInstance;

    /**
     * The source of "now" for every rolling window. See
     * {@code MongoTenantQuotaStore#clock} — same windows, same wall-clock
     * alignment, same reason a test cannot assert two increments add up without
     * pinning it.
     * <p>
     * Production always gets {@link Clock#systemUTC()}. Only tests pass anything
     * else.
     */
    private final Clock clock;
    private volatile boolean schemaInitialized = false;

    // Bootstrap config — stored as fields for lazy initialization in ensureSchema()
    private final String defaultTenantId;
    private final TenantQuota defaultQuota;

    @Inject
    public PostgresTenantQuotaStore(Instance<DataSource> dataSourceInstance,
            @ConfigProperty(name = "eddi.tenant.default-id", defaultValue = "default") String defaultTenantId,
            @ConfigProperty(name = "eddi.tenant.quota.enabled", defaultValue = "false") boolean enabled,
            @ConfigProperty(name = "eddi.tenant.quota.max-conversations-per-day", defaultValue = "-1") int maxConvPerDay,
            @ConfigProperty(name = "eddi.tenant.quota.max-agents-per-tenant", defaultValue = "-1") int maxAgents,
            @ConfigProperty(name = "eddi.tenant.quota.max-api-calls-per-minute", defaultValue = "-1") int maxApiCalls,
            @ConfigProperty(name = "eddi.tenant.quota.max-monthly-cost-usd", defaultValue = "-1") double maxCost) {

        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
        this.defaultTenantId = defaultTenantId;
        this.defaultQuota = new TenantQuota(defaultTenantId, maxConvPerDay, maxAgents, maxApiCalls, maxCost, enabled);
        this.clock = Clock.systemUTC();
    }

    /**
     * Test-only constructor — no CDI injection, no bootstrap.
     */
    PostgresTenantQuotaStore(Instance<DataSource> dataSourceInstance) {
        this(dataSourceInstance, Clock.systemUTC());
    }

    /**
     * Test-only constructor taking the clock, so a test can pin "now".
     */
    public PostgresTenantQuotaStore(Instance<DataSource> dataSourceInstance, Clock clock) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
        this.defaultTenantId = null;
        this.defaultQuota = null;
        this.clock = clock;
    }

    /**
     * Every public method calls this first, and until the first call succeeds it
     * takes a connection — so on a database that has been unreachable since
     * startup, this is where the outage surfaces rather than in the method that
     * called it. It therefore raises the same refusal the rest of the store does; a
     * plain {@code RuntimeException} here escaped {@code TenantQuotaService}'s
     * gates (which match the refusal type) and left that window answering an opaque
     * 500 while the identical outage a moment later answered 503.
     */
    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresTenantQuotaStore", stmt -> {
                stmt.execute(CREATE_QUOTAS_TABLE);
                // one round trip: a table created before cost reservations existed gets its two
                // columns
                stmt.execute(CREATE_USAGE_TABLE + ";\n" + ADD_RESERVATION_COLUMNS);
                stmt.execute(CREATE_AGENT_RESERVATIONS_TABLE);
                stmt.execute(CREATE_CHARGES_TABLE);
                stmt.execute(CREATE_CHARGES_INDEX);
            });
            LOGGER.info("PostgresTenantQuotaStore initialized (tables=tenant_quotas, tenant_usage)");

            // Bootstrap default tenant quota if none exists (parity with
            // InMemoryTenantQuotaStore).
            // Uses INSERT ... ON CONFLICT DO NOTHING so an existing quota is never
            // overwritten.
            if (defaultTenantId != null && defaultQuota != null) {
                try (Connection conn = dataSourceInstance.get().getConnection()) {
                    bootstrapDefaultQuota(conn, defaultQuota);
                }
            }

            schemaInitialized = true;
        } catch (SQLException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    // ─── Quota Configuration ───

    /**
     * Bootstrap-only insert using ON CONFLICT DO NOTHING — never overwrites an
     * existing quota.
     */
    private void bootstrapDefaultQuota(Connection conn, TenantQuota quota) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                """
                        INSERT INTO tenant_quotas (tenant_id, max_conversations_per_day, max_agents_per_tenant,
                                                   max_api_calls_per_minute, max_monthly_cost_usd, enabled)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id) DO NOTHING
                        """)) {
            ps.setString(1, quota.tenantId());
            ps.setInt(2, quota.maxConversationsPerDay());
            ps.setInt(3, quota.maxAgentsPerTenant());
            ps.setInt(4, quota.maxApiCallsPerMinute());
            ps.setDouble(5, quota.maxMonthlyCostUsd());
            ps.setBoolean(6, quota.enabled());
            int inserted = ps.executeUpdate();
            if (inserted > 0) {
                LOGGER.infof("Bootstrapped default tenant quota: tenantId=%s, enabled=%s, maxConv=%d, maxAgents=%d, maxApi=%d, maxCost=%.2f",
                        quota.tenantId(), quota.enabled(), quota.maxConversationsPerDay(),
                        quota.maxAgentsPerTenant(), quota.maxApiCallsPerMinute(), quota.maxMonthlyCostUsd());
            } else {
                // ON CONFLICT DO NOTHING fired: the row predates this start, so the
                // properties changed nothing. Re-read it and tell the operator when it
                // no longer describes what they configured. Costs one extra SELECT per
                // start, and only on the branch where a row already exists.
                TenantQuotaBootstrapCheck.warnIfStoredQuotaDiffersFromConfig(
                        getQuotaInternal(conn, quota.tenantId()), quota);
            }
        }
    }

    /**
     * Internal quota lookup reusing an existing connection. Serves
     * {@link #getQuota}; bootstrap uses {@link #bootstrapDefaultQuota}.
     */
    private TenantQuota getQuotaInternal(Connection conn, String tenantId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM tenant_quotas WHERE tenant_id = ?")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return toQuota(rs);
                }
            }
        }
        return null;
    }

    /**
     * Internal quota upsert reusing an existing connection. Serves
     * {@link #setQuota}; bootstrap uses {@link #bootstrapDefaultQuota}.
     */
    private void setQuotaInternal(Connection conn, TenantQuota quota) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                """
                        INSERT INTO tenant_quotas (tenant_id, max_conversations_per_day, max_agents_per_tenant,
                                                   max_api_calls_per_minute, max_monthly_cost_usd, enabled)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id) DO UPDATE SET
                            max_conversations_per_day = EXCLUDED.max_conversations_per_day,
                            max_agents_per_tenant = EXCLUDED.max_agents_per_tenant,
                            max_api_calls_per_minute = EXCLUDED.max_api_calls_per_minute,
                            max_monthly_cost_usd = EXCLUDED.max_monthly_cost_usd,
                            enabled = EXCLUDED.enabled
                        """)) {
            ps.setString(1, quota.tenantId());
            ps.setInt(2, quota.maxConversationsPerDay());
            ps.setInt(3, quota.maxAgentsPerTenant());
            ps.setInt(4, quota.maxApiCallsPerMinute());
            ps.setDouble(5, quota.maxMonthlyCostUsd());
            ps.setBoolean(6, quota.enabled());
            ps.executeUpdate();
        }
    }

    /**
     * Fails <em>closed</em> on a store error, like the accounting writes below.
     * <p>
     * It used to return null, which {@code TenantQuotaService} reads as "no quota
     * configured" and therefore as unlimited. That made the same outage produce
     * opposite policies depending on which call happened to fail first: the read
     * half silently disabled enforcement for every tenant, the write half refused
     * the request with an honest 503. It cannot be both. The read is the one that
     * runs first on every gate, so fail-open won in practice and the write-side
     * refusal was mostly unreachable.
     * <p>
     * The "a database blip should not become a total outage" argument for fail-open
     * does not survive contact with the deployment: {@code tenant_quotas} lives in
     * the same database as conversation memory, so a store that cannot answer this
     * query cannot serve the turn either. All that changed is the error the caller
     * sees — an honest 503 with {@code Retry-After} and a tick on
     * {@code eddi.tenant.quota.unavailable} instead of a bypassed limit.
     * <p>
     * A {@code null} return still means exactly one thing: this tenant has no quota
     * row. Hence the exception rather than a sentinel.
     */
    @Override
    public TenantQuota getQuota(String tenantId) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            return getQuotaInternal(conn, tenantId);
        } catch (SQLException e) {
            LOGGER.errorf("Failed to read quota for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    @Override
    public void setQuota(TenantQuota quota) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            setQuotaInternal(conn, quota);
        } catch (SQLException e) {
            LOGGER.errorf("Failed to set quota for tenant '%s': %s", sanitize(quota.tenantId()), sanitize(e.getMessage()));
            // Propagated, as the MongoDB store does: swallowing it answered the admin's
            // PUT with 200 and the quota they asked for, while the previous — possibly
            // laxer — policy stayed in force.
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    /**
     * One statement, so atomic: an insert that does nothing on conflict when no
     * quota was expected, otherwise an update filtered on every column of the
     * expected quota.
     */
    @Override
    public boolean compareAndSetQuota(TenantQuota expected, TenantQuota next) {
        ensureSchema();
        String sql = expected == null
                ? """
                        INSERT INTO tenant_quotas (tenant_id, max_conversations_per_day, max_agents_per_tenant,
                                                   max_api_calls_per_minute, max_monthly_cost_usd, enabled)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id) DO NOTHING
                        """
                : """
                        UPDATE tenant_quotas SET max_conversations_per_day = ?, max_agents_per_tenant = ?,
                            max_api_calls_per_minute = ?, max_monthly_cost_usd = ?, enabled = ?
                        WHERE tenant_id = ? AND max_conversations_per_day = ? AND max_agents_per_tenant = ?
                            AND max_api_calls_per_minute = ? AND max_monthly_cost_usd = ? AND enabled = ?
                        """;
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            if (expected == null) {
                ps.setString(1, next.tenantId());
                ps.setInt(2, next.maxConversationsPerDay());
                ps.setInt(3, next.maxAgentsPerTenant());
                ps.setInt(4, next.maxApiCallsPerMinute());
                ps.setDouble(5, next.maxMonthlyCostUsd());
                ps.setBoolean(6, next.enabled());
            } else {
                ps.setInt(1, next.maxConversationsPerDay());
                ps.setInt(2, next.maxAgentsPerTenant());
                ps.setInt(3, next.maxApiCallsPerMinute());
                ps.setDouble(4, next.maxMonthlyCostUsd());
                ps.setBoolean(5, next.enabled());
                ps.setString(6, next.tenantId());
                ps.setInt(7, expected.maxConversationsPerDay());
                ps.setInt(8, expected.maxAgentsPerTenant());
                ps.setInt(9, expected.maxApiCallsPerMinute());
                ps.setDouble(10, expected.maxMonthlyCostUsd());
                ps.setBoolean(11, expected.enabled());
            }
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            LOGGER.errorf("Failed to compare-and-set quota for tenant '%s': %s", sanitize(next.tenantId()), sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    @Override
    public List<TenantQuota> listQuotas() {
        ensureSchema();
        List<TenantQuota> result = new ArrayList<>();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT * FROM tenant_quotas");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(toQuota(rs));
            }
        } catch (SQLException e) {
            LOGGER.errorf("Failed to list quotas: %s", sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(NOT_READ, e);
        }
        return result;
    }

    @Override
    public void deleteQuota(String tenantId) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM tenant_quotas WHERE tenant_id = ?")) {
                    ps.setString(1, tenantId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM tenant_usage WHERE tenant_id = ?")) {
                    ps.setString(1, tenantId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM tenant_agent_reservations WHERE tenant_id = ?")) {
                    ps.setString(1, tenantId);
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOGGER.errorf("Failed to delete quota for tenant '%s': %s",
                    sanitize(tenantId), sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(NOT_CHANGED, e);
        }
    }

    // ─── Atomic Usage Operations ───
    //
    // All three mutating operations share the same shape, mirroring
    // MongoTenantQuotaStore so that the two backends cannot drift apart:
    //
    // 1. FAST PATH — one conditional UPDATE ... RETURNING (window current AND
    // counter below the limit). In steady state this is the only statement.
    // 2. MATERIALISE-OR-ROLL — INSERT ... ON CONFLICT DO UPDATE ... WHERE <window
    // expired>, which creates the row or resets an expired window to zero, and is
    // a strict no-op for a row whose window is still current.
    // 3. RETRY — re-run the fast-path statement.
    //
    // Because step 2 resets to ZERO (never to 1) and step 3 does the counting, the
    // limit is enforced by exactly one predicate — `counter < limit` — in every
    // path. An at-limit request with a current window falls through both steps and
    // is denied. `limit == 0` therefore denies without a special case.

    @Override
    public QuotaCheckResult tryIncrementConversations(String tenantId, int limit) {
        if (limit < 0) {
            return QuotaCheckResult.OK;
        }

        long dayStartMs = clock.instant().truncatedTo(ChronoUnit.DAYS).toEpochMilli();
        long minuteStartMs = clock.instant().truncatedTo(ChronoUnit.MINUTES).toEpochMilli();

        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            if (tryConsumeSlot(conn, INCREMENT_CONVERSATIONS, tenantId, dayStartMs, limit)) {
                return QuotaCheckResult.OK;
            }

            // Row missing, window expired, or limit reached — materialise / roll, then
            // retry. A row whose window is still current is left untouched.
            try (PreparedStatement ps = conn.prepareStatement(ENSURE_AND_ROLL_DAY_WINDOW)) {
                ps.setString(1, tenantId);
                ps.setLong(2, dayStartMs);
                ps.setLong(3, minuteStartMs);
                ps.setLong(4, dayStartMs);
                ps.setLong(5, dayStartMs);
                ps.executeUpdate();
            }

            if (tryConsumeSlot(conn, INCREMENT_CONVERSATIONS, tenantId, dayStartMs, limit)) {
                return QuotaCheckResult.OK;
            }
        } catch (SQLException e) {
            LOGGER.errorf("Failed to increment conversations for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            // Still fail closed (matching tryAddCost), but do not dress an
            // infrastructure fault as a quota breach: the caller used to receive
            // "Daily conversation limit reached (1000)" with Retry-After for a
            // SQLException, and the denied-counter metric spiked as if the tenant
            // were over quota.
            return accountingUnavailable();
        }

        return QuotaCheckResult.denied("Daily conversation limit reached (" + limit + ")");
    }

    @Override
    public QuotaCheckResult tryIncrementApiCalls(String tenantId, int limit) {
        if (limit < 0) {
            return QuotaCheckResult.OK;
        }

        long minuteStartMs = clock.instant().truncatedTo(ChronoUnit.MINUTES).toEpochMilli();
        long dayStartMs = clock.instant().truncatedTo(ChronoUnit.DAYS).toEpochMilli();

        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            if (tryConsumeSlot(conn, INCREMENT_API_CALLS, tenantId, minuteStartMs, limit)) {
                return QuotaCheckResult.OK;
            }

            try (PreparedStatement ps = conn.prepareStatement(ENSURE_AND_ROLL_MINUTE_WINDOW)) {
                ps.setString(1, tenantId);
                ps.setLong(2, dayStartMs);
                ps.setLong(3, minuteStartMs);
                ps.setLong(4, minuteStartMs);
                ps.setLong(5, minuteStartMs);
                ps.executeUpdate();
            }

            if (tryConsumeSlot(conn, INCREMENT_API_CALLS, tenantId, minuteStartMs, limit)) {
                return QuotaCheckResult.OK;
            }
        } catch (SQLException e) {
            LOGGER.errorf("Failed to increment API calls for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            // See tryIncrementConversations: fail closed, but say what actually
            // happened.
            return accountingUnavailable();
        }

        return QuotaCheckResult.denied("API rate limit reached (" + limit + "/min)");
    }

    private static final long CHARGE_ID_SWEEP_MS = Duration.ofMinutes(10).toMillis();

    private final AtomicLong nextChargeSweepAt = new AtomicLong();

    @Override
    public CostPosting tryAddCostOnce(String tenantId, String chargeId, YearMonth month, double cost, double limit) {
        if (ITenantQuotaStore.tooLate(month, clock.instant())) {
            return CostPosting.PERIOD_CLOSED;
        }
        try {
            ensureSchema();
            try (Connection conn = dataSourceInstance.get().getConnection()) {
                boolean autoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                CostPosting posting;
                try {
                    posting = addCostOnce(conn, tenantId, chargeId, month, cost, limit);
                    conn.commit();
                } catch (SQLException e) {
                    conn.rollback();
                    throw e;
                } finally {
                    conn.setAutoCommit(autoCommit);
                }
                forgetExpiredCharges(conn);
                return posting;
            }
        } catch (SQLException | QuotaAccountingUnavailableException e) {
            LOGGER.errorf("Failed to add a charge for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            return CostPosting.UNAVAILABLE;
        }
    }

    /** In one transaction; the usage row's lock serialises postings per tenant. */
    private CostPosting addCostOnce(Connection conn, String tenantId, String chargeId, YearMonth month, double cost, double limit)
            throws SQLException {
        String monthKey = month.toString();
        try (PreparedStatement ps = conn.prepareStatement(ENSURE_USAGE_ROW)) {
            ps.setString(1, tenantId);
            ps.setLong(2, clock.instant().truncatedTo(ChronoUnit.DAYS).toEpochMilli());
            ps.setLong(3, clock.instant().truncatedTo(ChronoUnit.MINUTES).toEpochMilli());
            ps.executeUpdate();
        }
        String counterMonth;
        try (PreparedStatement ps = conn.prepareStatement("SELECT cost_month FROM tenant_usage WHERE tenant_id = ? FOR UPDATE")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    // resetUsage or deleteQuota removed it in between; posted again later.
                    return CostPosting.UNAVAILABLE;
                }
                counterMonth = rs.getString(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM tenant_cost_charges WHERE tenant_id = ? AND charge_id = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, chargeId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return CostPosting.ALREADY_RECORDED;
                }
            }
        }
        if (counterMonth != null && counterMonth.compareTo(monthKey) > 0) {
            return CostPosting.PERIOD_CLOSED;
        }
        try (PreparedStatement ps = conn
                .prepareStatement("INSERT INTO tenant_cost_charges (tenant_id, charge_id, expires_at) VALUES (?, ?, ?)")) {
            ps.setString(1, tenantId);
            ps.setString(2, chargeId);
            ps.setLong(3, ITenantQuotaStore.chargeIdsExpireAt(month).toEpochMilli());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(ADD_COST)) {
            ps.setString(1, monthKey);
            ps.setDouble(2, cost);
            ps.setDouble(3, cost);
            ps.setString(4, monthKey);
            ps.setString(5, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && limit >= 0 && rs.getDouble(1) >= limit ? CostPosting.RECORDED_OVER_BUDGET : CostPosting.RECORDED;
            }
        }
    }

    /** After the posting has committed: a failure is only logged. */
    private void forgetExpiredCharges(Connection conn) {
        long now = clock.millis();
        long due = nextChargeSweepAt.get();
        if (now < due || !nextChargeSweepAt.compareAndSet(due, now + CHARGE_ID_SWEEP_MS)) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM tenant_cost_charges WHERE expires_at < ?")) {
            ps.setLong(1, now);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.debugf("Could not delete expired charge ids; retried later: %s", sanitize(e.getMessage()));
        }
    }

    @Override
    public QuotaCheckResult tryAddCost(String tenantId, double cost, double limit) {
        String monthKey = YearMonth.now(clock.withZone(ZoneOffset.UTC)).toString();
        long dayStartMs = clock.instant().truncatedTo(ChronoUnit.DAYS).toEpochMilli();
        long minuteStartMs = clock.instant().truncatedTo(ChronoUnit.MINUTES).toEpochMilli();

        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            // Materialise the shared usage row first, with correctly truncated window
            // starts. Seeding raw wall-clock timestamps here would leave day_start /
            // minute_start ahead of every truncated window value the increment paths
            // compare against, permanently denying that tenant's conversations.
            try (PreparedStatement ps = conn.prepareStatement(ENSURE_USAGE_ROW)) {
                ps.setString(1, tenantId);
                ps.setLong(2, dayStartMs);
                ps.setLong(3, minuteStartMs);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement(ADD_COST)) {
                ps.setString(1, monthKey);
                ps.setDouble(2, cost);
                ps.setDouble(3, cost);
                ps.setString(4, monthKey);
                ps.setString(5, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        double totalCost = rs.getDouble(1);
                        // >=, not >, to agree with TenantQuotaService.checkCostBudget
                        // (currentCost >= limit) and InMemoryTenantQuotaStore. With > the
                        // pre-call gate denied at exactly the limit while post-call
                        // accounting allowed.
                        if (limit >= 0 && totalCost >= limit) {
                            return QuotaCheckResult.denied(
                                    "Monthly cost budget exceeded ($%.2f / $%.2f)".formatted(totalCost, limit));
                        }
                    }
                }
            }
        } catch (SQLException e) {
            LOGGER.errorf("Failed to add cost for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            // Fail closed — if cost accounting fails, deny the request rather than
            // silently bypassing budget enforcement. Flagged as an outage rather
            // than a budget breach, for the reason accountingUnavailable() gives —
            // and with its wording, not a second one of this method's own. The
            // reason reaches the client verbatim (ConversationService puts it into
            // the QuotaAccountingUnavailableException the 503 body is built from),
            // so a private phrasing here meant one outage produced two different
            // messages depending on which gate failed first.
            return ITenantQuotaStore.accountingUnavailable();
        }
        return QuotaCheckResult.OK;
    }

    /**
     * Conditional increment: succeeds only when the tenant's window is current and
     * the counter is still below the limit. Never inserts.
     */
    private boolean tryConsumeSlot(Connection conn, String sql, String tenantId, long windowStart, int limit)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setLong(2, windowStart);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ─── Cost reservations ───

    @Override
    public CostReservationResult tryReserveCost(String tenantId, double amountUsd, double limit, long ttlMillis) {
        String monthKey = YearMonth.now(clock.withZone(ZoneOffset.UTC)).toString();
        long dayStartMs = clock.instant().truncatedTo(ChronoUnit.DAYS).toEpochMilli();
        long minuteStartMs = clock.instant().truncatedTo(ChronoUnit.MINUTES).toEpochMilli();
        long now = clock.millis();
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            Long since = reserveOnce(conn, tenantId, monthKey, amountUsd, limit, now, now - ttlMillis);
            if (since == null) {
                // Denied, or the row is missing / still on last month's cost: materialise
                // and roll it, then ask once more.
                try (PreparedStatement ps = conn.prepareStatement(ENSURE_USAGE_ROW)) {
                    ps.setString(1, tenantId);
                    ps.setLong(2, dayStartMs);
                    ps.setLong(3, minuteStartMs);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(ROLL_MONTH)) {
                    ps.setString(1, monthKey);
                    ps.setString(2, tenantId);
                    ps.setString(3, monthKey);
                    ps.executeUpdate();
                }
                since = reserveOnce(conn, tenantId, monthKey, amountUsd, limit, now, now - ttlMillis);
            }
            if (since == null) {
                return CostReservationResult.refused(QuotaCheckResult
                        .denied("Monthly cost budget ($%.2f) cannot take this call's reservation for tenant '%s'".formatted(limit, tenantId)));
            }
            return CostReservationResult.granted(new CostReservation(amountUsd, since));
        } catch (SQLException e) {
            LOGGER.errorf("Failed to reserve cost for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            return CostReservationResult.refused(ITenantQuotaStore.accountingUnavailable());
        }
    }

    private Long reserveOnce(Connection conn, String tenantId, String monthKey, double amount, double limit, long now, long staleBefore)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(RESERVE_COST)) {
            int i = 1;
            ps.setLong(i++, staleBefore); // reserved_since CASE
            ps.setLong(i++, now);
            ps.setLong(i++, staleBefore); // reserved_usd
            ps.setDouble(i++, amount);
            ps.setLong(i++, now); // reserved_last_at
            ps.setString(i++, tenantId);
            ps.setString(i++, monthKey);
            ps.setLong(i++, staleBefore); // budget check
            ps.setDouble(i++, amount);
            ps.setDouble(i, limit);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    @Override
    public void releaseCost(String tenantId, long generation, double amountUsd) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(RELEASE_COST)) {
            ps.setDouble(1, amountUsd);
            ps.setDouble(2, amountUsd);
            ps.setString(3, tenantId);
            ps.setLong(4, generation);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    // ─── Agent slots ───

    /**
     * The lock on the tenant's usage row orders the reservations of all nodes: the
     * next one reads only after this transaction has committed its row.
     */
    @Override
    public Map<String, String> reserveAgentSlot(String tenantId, String agentId, String token, Duration ttl) {
        ensureSchema();
        long now = clock.millis();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Map<String, String> earlier = reserveAgentSlot(conn, tenantId, agentId, token, now, now + ttl.toMillis());
                conn.commit();
                return earlier;
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            LOGGER.errorf("Failed to reserve an agent slot for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    private Map<String, String> reserveAgentSlot(Connection conn, String tenantId, String agentId, String token, long now, long expiresAt)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(ENSURE_USAGE_ROW)) {
            ps.setString(1, tenantId);
            ps.setLong(2, Instant.ofEpochMilli(now).truncatedTo(ChronoUnit.DAYS).toEpochMilli());
            ps.setLong(3, Instant.ofEpochMilli(now).truncatedTo(ChronoUnit.MINUTES).toEpochMilli());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT tenant_id FROM tenant_usage WHERE tenant_id = ? FOR UPDATE")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    // Removed in between (deleteQuota): without the row there is no lock.
                    throw new SQLException("no usage row to lock");
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM tenant_agent_reservations WHERE tenant_id = ? AND expires_at <= ?")) {
            ps.setString(1, tenantId);
            ps.setLong(2, now);
            ps.executeUpdate();
        }
        Map<String, String> earlier = unexpiredSlots(conn, tenantId, now);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO tenant_agent_reservations (token, tenant_id, agent_id, expires_at) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, token);
            ps.setString(2, tenantId);
            ps.setString(3, agentId);
            ps.setLong(4, expiresAt);
            ps.executeUpdate();
        }
        return earlier;
    }

    private static Map<String, String> unexpiredSlots(Connection conn, String tenantId, long now) throws SQLException {
        Map<String, String> slots = new HashMap<>();
        try (PreparedStatement ps = conn
                .prepareStatement("SELECT token, agent_id FROM tenant_agent_reservations WHERE tenant_id = ? AND expires_at > ?")) {
            ps.setString(1, tenantId);
            ps.setLong(2, now);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    slots.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        return slots;
    }

    @Override
    public boolean renewAgentSlot(String tenantId, String token, Duration ttl) {
        ensureSchema();
        long now = clock.millis();
        long heldUntil;
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        WITH held AS (
                            SELECT token, expires_at FROM tenant_agent_reservations
                            WHERE token = ? AND tenant_id = ? AND expires_at > ? FOR UPDATE
                        )
                        UPDATE tenant_agent_reservations r SET expires_at = ? FROM held
                        WHERE r.token = held.token RETURNING held.expires_at
                        """)) {
            ps.setString(1, token);
            ps.setString(2, tenantId);
            ps.setLong(3, now);
            ps.setLong(4, now + ttl.toMillis());
            try (ResultSet before = ps.executeQuery()) {
                if (!before.next()) {
                    return false;
                }
                heldUntil = before.getLong(1);
            }
        } catch (SQLException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
        if (heldUntil > clock.millis()) {
            return true;
        }
        // It lapsed while the call was under way, so another deployment may not have
        // counted it.
        releaseAgentSlot(tenantId, token);
        return false;
    }

    @Override
    public Map<String, String> agentSlots(String tenantId) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            return unexpiredSlots(conn, tenantId, clock.millis());
        } catch (SQLException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    @Override
    public void releaseAgentSlot(String tenantId, String token) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM tenant_agent_reservations WHERE token = ? AND tenant_id = ?")) {
            ps.setString(1, token);
            ps.setString(2, tenantId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
    }

    // ─── Usage Reporting ───

    @Override
    public UsageSnapshot getUsage(String tenantId) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT * FROM tenant_usage WHERE tenant_id = ?")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return toSnapshot(tenantId, rs);
                }
            }
        } catch (SQLException e) {
            LOGGER.errorf("Failed to read usage for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(NOT_READ, e);
        }
        return UsageSnapshot.empty(tenantId);
    }

    @Override
    public double getMonthlyCost(String tenantId) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT monthly_cost_usd, cost_month FROM tenant_usage WHERE tenant_id = ?")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String monthKey = rs.getString("cost_month");
                    // A later month counts, see ROLL_MONTH.
                    if (monthKey != null && monthKey.compareTo(YearMonth.now(clock.withZone(ZoneOffset.UTC)).toString()) >= 0) {
                        return rs.getDouble("monthly_cost_usd");
                    }
                }
            }
        } catch (SQLException e) {
            // Returning 0.0 told the pre-call cost gate the tenant had spent nothing, so
            // an outage let every model and tool call through (fail OPEN), while the
            // MongoDB store failed the same read. Raise the outage the way getQuota does;
            // TenantQuotaService refuses it as accounting-unavailable.
            LOGGER.errorf("Failed to read monthly cost for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(ACCOUNTING_UNAVAILABLE, e);
        }
        return 0.0;
    }

    @Override
    public void resetUsage(String tenantId) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM tenant_usage WHERE tenant_id = ?")) {
            ps.setString(1, tenantId);
            ps.executeUpdate();
            LOGGER.infof("Reset usage counters for tenant '%s'", sanitize(tenantId));
        } catch (SQLException e) {
            LOGGER.errorf("Failed to reset usage for tenant '%s': %s", sanitize(tenantId), sanitize(e.getMessage()));
            throw new QuotaAccountingUnavailableException(NOT_CHANGED, e);
        }
    }

    // ─── Mapping ───

    private TenantQuota toQuota(ResultSet rs) throws SQLException {
        return new TenantQuota(
                rs.getString("tenant_id"),
                rs.getInt("max_conversations_per_day"),
                rs.getInt("max_agents_per_tenant"),
                rs.getInt("max_api_calls_per_minute"),
                rs.getDouble("max_monthly_cost_usd"),
                rs.getBoolean("enabled"));
    }

    /**
     * Map a stored usage row to a snapshot, zeroing every counter whose window has
     * already expired — see {@code MongoTenantQuotaStore#toSnapshot} for why the
     * read has to do this and why it must not write.
     */
    private UsageSnapshot toSnapshot(String tenantId, ResultSet rs) throws SQLException {
        Instant now = clock.instant();
        long currentMinuteStartMs = now.truncatedTo(ChronoUnit.MINUTES).toEpochMilli();
        long currentDayStartMs = now.truncatedTo(ChronoUnit.DAYS).toEpochMilli();
        YearMonth currentMonth = YearMonth.now(clock.withZone(ZoneOffset.UTC));

        long minuteStartMs = rs.getLong("minute_start");
        long dayStartMs = rs.getLong("day_start");
        YearMonth costMonth = rs.getString("cost_month") != null
                ? YearMonth.parse(rs.getString("cost_month"))
                : currentMonth;

        return new UsageSnapshot(
                tenantId,
                dayStartMs < currentDayStartMs ? 0 : rs.getInt("conversations_today"),
                minuteStartMs < currentMinuteStartMs ? 0 : rs.getInt("api_calls_this_minute"),
                costMonth.isBefore(currentMonth) ? 0.0 : rs.getDouble("monthly_cost_usd"),
                Instant.ofEpochMilli(minuteStartMs),
                Instant.ofEpochMilli(dayStartMs),
                costMonth,
                rs.getDouble("reserved_usd"));
    }
}
