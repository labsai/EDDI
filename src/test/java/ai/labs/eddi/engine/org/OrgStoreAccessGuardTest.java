/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Build guard (plan Phase 1 task 5, §8.1-§8.3): a class that reaches MongoDB or
 * PostgreSQL directly routes its filters and writes through
 * {@link OrgCollections} or {@link OrgSql}, which stamp every write with the
 * bound org and, from the marker on, limit every read to it.
 * <p>
 * A ratchet. The generic resource storage under every configuration store is
 * routed. The {@link #NOT_YET_ROUTED} classes still reach the database on their
 * own: the direct stores of plan A.2 and A.3, which later packages route one by
 * one, and the platform and infrastructure classes (migrations, schema locks,
 * health, the marker's neighbours), which the {@code OrgDataCatalog}
 * classification (task 8) moves to a list of their own. A new class with direct
 * access fails; a routed class must leave the list.
 */
class OrgStoreAccessGuardTest {

    private static final Path MAIN = Path.of("src", "main", "java");
    private static final Pattern DIRECT_ACCESS = Pattern.compile("MongoCollection<|GridFSBucket|\\bDataSource\\b");
    private static final Pattern ROUTED = Pattern.compile("\\bOrgCollections\\.|\\bOrgSql\\.");

    /**
     * Must stay routed: the storage every configuration store writes through, and
     * the conversation memory and checkpoint stores.
     */
    private static final Set<String> ROUTED_FLOOR = Set.of("MongoResourceStorage", "PostgresResourceStorage", "ConversationMemoryStore",
            "PostgresConversationMemoryStore", "MongoConversationCheckpointStore", "PostgresConversationCheckpointStore");

    private static final Set<String> NOT_YET_ROUTED = Set.of(
            "AgentTriggerStore", "AlertEventStore", "AlertRuleStore", "AuditStore", "BrandingStore", "ConversationRatingStore", "DatabaseLogs",
            "EmbeddingStoreFactory", "GlobalVariableStore", "GridFsAttachmentStore",
            "HitlToolJournalStore", "MigrationLogStore", "MigrationManager", "MongoApprovalDecisionStore", "MongoAuditSampleStore",
            "MongoAutonomyStateStore", "MongoConnectionGrantStore", "MongoConnectionNameClaimStore", "MongoConnectionSettingsStore",
            "MongoDeploymentStorage", "MongoEmailMailboxStateStore", "MongoEmailMessageLedger",
            "MongoEmailSuppressionStore", "MongoIngestedFileStore", "MongoIngestionStateStore", "MongoLessonHistoryStore",
            "MongoModelPriceCatalogStore", "MongoOAuthStateStore", "MongoOutcomeEventStore", "MongoScheduleStore",
            "MongoSecretPersistence", "MongoSlackApprovalRecordStore", "MongoSpendControlChangeStore", "MongoSystemSettingStore",
            "MongoTeamBudgetStore", "MongoTenantQuotaStore", "MongoToolQuotaStore", "MongoUserDirectoryStore", "MongoUserMemoryStore",
            "MongoWorkspaceNotificationStore", "MongoWorkspaceSettingsStore", "PgVectorConnectionPools", "PgVectorPoolHandle",
            "PostgresAgentTriggerStore", "PostgresAlertEventStore", "PostgresAlertRuleStore", "PostgresApprovalDecisionStore",
            "PostgresAttachmentStore", "PostgresAuditSampleStore", "PostgresAuditStore", "PostgresAutonomyStateStore",
            "PostgresBrandingStore", "PostgresConnectionGrantStore", "PostgresConnectionNameClaimStore", "PostgresConnectionSettingsStore",
            "PostgresConversationRatingStore",
            "PostgresDatabaseLogs", "PostgresDeploymentStorage", "PostgresEmailMailboxStateStore", "PostgresEmailMessageLedger",
            "PostgresEmailSuppressionStore", "PostgresFieldIndexSwaps", "PostgresGlobalVariableStore", "PostgresHealthCheck",
            "PostgresHitlToolJournalStore", "PostgresIngestedFileStore", "PostgresIngestionStateStore", "PostgresLessonHistoryStore",
            "PostgresMigrationLogStore", "PostgresModelPriceCatalogStore", "PostgresOAuthStateStore", "PostgresOutcomeEventStore",
            "PostgresResourceStorageFactory", "PostgresScheduleStore", "PostgresSecretPersistence", "PostgresSlackApprovalRecordStore",
            "PostgresSpendControlChangeStore", "PostgresStartupSchemaLock", "PostgresSubstringSearchIndexes", "PostgresSystemSettingStore",
            "PostgresTeamBudgetStore", "PostgresTenantQuotaStore", "PostgresToolQuotaStore", "PostgresUserConversationStore",
            "PostgresUserDirectoryStore", "PostgresUserMemoryStore", "PostgresWorkspaceNotificationStore",
            "PostgresWorkspaceSettingsStore", "PropertiesMigrationService", "UserConversationStore", "UserMemoryIdentityIndexes",
            "V6QuteMigration", "V6RenameMigration");

    @Test
    void directDatabaseAccessGoesThroughTheOrgHelpers() throws IOException {
        Set<String> direct = new TreeSet<>();
        Set<String> routed = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                if (f.toString().replace('\\', '/').contains("/engine/org/")) {
                    continue; // the helpers themselves, and the platform-plane marker stores
                }
                String text = read(f);
                if (!DIRECT_ACCESS.matcher(text).find()) {
                    continue;
                }
                String name = f.getFileName().toString().replace(".java", "");
                (ROUTED.matcher(text).find() ? routed : direct).add(name);
            }
        }
        assertTrue(routed.containsAll(ROUTED_FLOOR), "These classes must route through OrgCollections / OrgSql: " + ROUTED_FLOOR
                + "; routed now: " + routed);
        assertTrue(direct.size() + routed.size() > 90, "the scan found only " + (direct.size() + routed.size())
                + " classes with direct database access; the pattern is probably broken");

        Set<String> added = new TreeSet<>(direct);
        added.removeAll(NOT_YET_ROUTED);
        assertTrue(added.isEmpty(), "Route this database access through OrgCollections (MongoDB) or OrgSql (PostgreSQL): stamp every "
                + "write with the bound org and pass every filter through the helper (plan §8.1-§8.3): " + added);

        Set<String> done = new TreeSet<>(NOT_YET_ROUTED);
        done.removeAll(direct);
        assertTrue(done.isEmpty(), "These classes route through the org helpers now, or no longer reach the database; remove them from "
                + "NOT_YET_ROUTED: " + done);
    }

    private static String read(Path f) {
        try {
            return Files.readString(f);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
