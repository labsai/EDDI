/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * <p>
 * The list does not gate multi mode: {@link OrgConfig} refuses that in every
 * release so far, whatever is listed here. The enablement step has to check the
 * list itself (plan §5.3).
 */
class OrgStoreAccessGuardTest {

    private static final Path MAIN = Path.of("src", "main", "java");
    /**
     * What a class needs to reach a database: a collection, a bucket, the MongoDB
     * database or client it gets them from, a JDBC data source, or a connection
     * handed to it. {@code javax.sql.DataSource} is spelled out: an email
     * attachment's {@code jakarta.activation.DataSource} reaches no database.
     */
    private static final Pattern DIRECT_ACCESS = Pattern.compile("MongoCollection<|GridFSBucket|\\bMongoDatabase\\b|\\bMongoClient\\b"
            + "|\\bjavax\\.sql\\.(DataSource\\b|\\*)|\\bjava\\.sql\\.(Connection\\b|DriverManager\\b|\\*)");
    /**
     * A call that scopes or stamps, or a reference to such a method. Naming a
     * constant of the helper is not one: the schema runner tells an operator which
     * column is missing and routes nothing. Adding the column scopes nothing
     * either. {@link #everyScopingMethodOfTheHelpersIsKnown} fails when a helper
     * gains a method that neither this pattern nor {@link #NOT_SCOPING} names.
     */
    private static final Pattern ROUTED = Pattern.compile("\\bOrgCollections(?:\\.|::)(?:filter|stamp|stampUpdate)\\b(?=\\s*[(,;)])"
            + "|\\bOrgSql\\.(?:predicate|stampValue)\\(");
    /**
     * Public methods of the helpers that neither scope a read nor stamp a write.
     */
    private static final Set<String> NOT_SCOPING = Set.of("addColumnStatement", "ensureOrgColumn");
    /** Block and line comments; "://" is skipped so a URL in a string survives. */
    private static final Pattern COMMENT = Pattern.compile("/\\*.*?\\*/|(?<!:)//[^\\n]*", Pattern.DOTALL);
    private static final Pattern PREDICATE_BIND = Pattern.compile("\\b\\w+\\.bind\\(\\s*\\w+\\s*,");
    private static final Pattern PREDICATE_FRAGMENT = Pattern.compile("\\b\\w+\\.(sql|where)\\(");

    /**
     * Must stay routed: the storage every configuration store writes through, and
     * the conversation memory and checkpoint stores.
     */
    private static final Set<String> ROUTED_FLOOR = Set.of("MongoResourceStorage", "PostgresResourceStorage", "ConversationMemoryStore",
            "PostgresConversationMemoryStore", "MongoConversationCheckpointStore", "PostgresConversationCheckpointStore", "AgentTriggerStore",
            "UserConversationStore", "HitlToolJournalStore", "PostgresAgentTriggerStore", "PostgresUserConversationStore",
            "PostgresHitlToolJournalStore", "MongoConnectionGrantStore", "PostgresConnectionGrantStore", "MongoConnectionNameClaimStore",
            "PostgresConnectionNameClaimStore", "MongoConnectionSettingsStore", "PostgresConnectionSettingsStore",
            "MongoWorkspaceSettingsStore", "PostgresWorkspaceSettingsStore", "BrandingStore", "PostgresBrandingStore", "GlobalVariableStore",
            "PostgresGlobalVariableStore", "ConversationRatingStore", "PostgresConversationRatingStore", "MongoTeamBudgetStore",
            "PostgresTeamBudgetStore", "MongoDelegationAllowanceStore", "PostgresDelegationAllowanceStore", "MongoKnowledgeBaseApprovalStore",
            "PostgresKnowledgeBaseApprovalStore");

    private static final Set<String> NOT_YET_ROUTED = Set.of("AlertEventStore", "AlertRuleStore", "AuditStore", "DatabaseLogs",
            "EmbeddingStoreFactory", "GridFsAttachmentStore", "MigrationLogStore",
            "MigrationManager", "MongoApprovalDecisionStore", "MongoAuditSampleStore", "MongoAutonomyStateStore", "MongoDeploymentStorage",
            "MongoEmailMailboxStateStore",
            "MongoEmailMessageLedger", "MongoEmailSuppressionStore", "MongoIngestedFileStore", "MongoIngestionStateStore", "MongoLessonHistoryStore",
            "MongoModelPriceCatalogStore", "MongoOAuthStateStore", "MongoOutcomeEventStore", "MongoScheduleStore", "MongoSecretPersistence",
            "MongoSlackApprovalRecordStore", "MongoSpendControlChangeStore", "MongoSystemSettingStore", "MongoTenantQuotaStore",
            "MongoToolQuotaStore", "MongoUserDirectoryStore", "MongoUserMemoryStore", "MongoWorkspaceNotificationStore",
            "PgVectorConnectionPools", "PgVectorPoolHandle", "PostgresAlertEventStore", "PostgresAlertRuleStore",
            "PostgresApprovalDecisionStore", "PostgresAttachmentStore", "PostgresAuditSampleStore", "PostgresAuditStore",
            "PostgresAutonomyStateStore", "PostgresDatabaseLogs",
            "PostgresDeploymentStorage",
            "PostgresEmailMailboxStateStore", "PostgresEmailMessageLedger", "PostgresEmailSuppressionStore", "PostgresFieldIndexSwaps",
            "PostgresHealthCheck", "PostgresIngestedFileStore", "PostgresIngestionStateStore",
            "PostgresLessonHistoryStore", "PostgresMigrationLogStore", "PostgresModelPriceCatalogStore", "PostgresOAuthStateStore",
            "PostgresOutcomeEventStore", "PostgresResourceStorageFactory", "PostgresScheduleStore", "PostgresSecretPersistence",
            "PostgresSlackApprovalRecordStore", "PostgresSpendControlChangeStore", "PostgresStartupSchemaLock", "PostgresSubstringSearchIndexes",
            "PostgresSystemSettingStore", "PostgresTenantQuotaStore", "PostgresToolQuotaStore",
            "PostgresUserDirectoryStore", "PostgresUserMemoryStore", "PostgresWorkspaceNotificationStore", "PropertiesMigrationService",
            "UserMemoryIdentityIndexes", "V6QuteMigration", "V6RenameMigration",
            // came with main while packages 7a-7f were in review; routed with the later
            // packages, beside the stores each one belongs to
            // configuration change log
            "ConfigChangeStore", "PostgresConfigChangeStore",
            // attachments, their documents and team libraries: with the attachment stores
            "GridFsBlobBackend", "PgChunksBlobBackend", "MongoDocumentJobStore", "PostgresDocumentJobStore", "MongoDocumentSpendStore",
            "PostgresDocumentSpendStore", "MongoTeamLibrarySettingsStore", "PostgresTeamLibrarySettingsStore",
            // ingestion cost ceilings: with the ingestion state stores
            "MongoIngestionBudgetStore", "PostgresIngestionBudgetStore",
            // charges waiting for a tenant's or a day's counter: with the tenant quota
            // stores; its sweep posts those of every org
            "MongoSpendOutboxStore", "PostgresSpendOutboxStore",
            // audit checkpoints: with the audit ledger
            "MongoAuditCheckpointStore", "PostgresAuditCheckpointStore", "MongoAuditCheckpointPublicationStore",
            "PostgresAuditCheckpointPublicationStore",
            // erasure records: with the user-data stores
            "MongoErasedSubjectStore", "PostgresErasedSubjectStore", "ErasureTombstoneStore", "PostgresErasureTombstoneStore",
            // agent health
            "MongoHealthAlertStateStore", "MongoHealthDailyStore", "MongoHealthDirtyDayStore", "MongoHealthEventStore", "MongoHealthMarkerStore",
            "MongoHealthOutcomeStore", "MongoHealthProfileStore", "MongoHealthReportLinkStore", "MongoHealthTurnStore",
            "PostgresHealthAlertStateStore", "PostgresHealthDailyStore", "PostgresHealthDirtyDayStore", "PostgresHealthEventStore",
            "PostgresHealthMarkerStore", "PostgresHealthOutcomeStore", "PostgresHealthProfileStore", "PostgresHealthReportLinkStore",
            "PostgresHealthRollupState", "PostgresHealthTurnStore",
            // Teams conversation references, pending sub-agent deletes, provider cooldowns
            "MongoTeamsConversationReferenceStore", "PostgresTeamsConversationReferenceStore", "MongoPendingSubAgentDeleteStore",
            "PostgresPendingSubAgentDeleteStore", "MongoProviderCooldownStore", "PostgresProviderCooldownStore",
            // infrastructure: a text-sanitizing wrapper and the schema runner, no store
            "PostgresSanitizingDataSource", "PostgresSchema",
            // infrastructure: they open the MongoDB client and hand its database out
            "PersistenceModule", "MongoResourceStorageFactory",
            // attachments: the blob backends' shared interface, which passes a connection
            // on
            "BlobBackend",
            // source watch state and item ledger: rows belong to a channel integration
            "MongoWatchItemLedger", "MongoWatchStateStore", "PostgresWatchItemLedger", "PostgresWatchStateStore",
            // the email ledger's index builder
            "PostgresLateIndexes",
            // the pgvector embedding store and its schema: with the vector stores
            "EddiPgVectorEmbeddingStore", "PgVectorSchema");

    static boolean reachesTheDatabase(String text) {
        return DIRECT_ACCESS.matcher(text).find();
    }

    /**
     * Each planted class reaches the database through one type only, so a way in
     * that the pattern forgets fails here by name.
     */
    @Test
    void everyWayIntoADatabaseIsSeen() {
        List<String> reaching = List.of("import java.sql.Connection;\nclass Planted { void write(Connection c) { } }",
                "import java.sql.*;\nclass Planted { }",
                "class Planted { java.sql.Connection open() { return null; } }",
                "import java.sql.DriverManager;\nclass Planted { }",
                "import javax.sql.DataSource;\nclass Planted { DataSource ds; }",
                "import com.mongodb.client.MongoDatabase;\nclass Planted { MongoDatabase db; }",
                "import com.mongodb.client.MongoClient;\nclass Planted { MongoClient client; }",
                "class Planted { MongoCollection<Document> rows; }",
                "class Planted { GridFSBucket files; }");
        for (String planted : reaching) {
            assertTrue(reachesTheDatabase(planted), "not seen: " + planted);
        }
        List<String> harmless = List.of("import jakarta.activation.DataSource;\nclass Attachment { DataSource content; }",
                "import java.sql.Timestamp;\nclass Times { Timestamp at; }",
                "import java.net.http.HttpClient;\nclass Caller { Connection connection; }");
        for (String planted : harmless) {
            assertFalse(reachesTheDatabase(planted), "taken for database access: " + planted);
        }
    }

    @Test
    void onlyACallThatScopesOrStampsCountsAsRouted() {
        List<String> routed = List.of("rows.find(OrgCollections.filter(query));", "rows.insertOne(OrgCollections.stamp(row));",
                "rows.updateOne(query, OrgCollections.stampUpdate(update));", "documents.stream().map(OrgCollections::stamp).toList();",
                "OrgSql.Predicate org = OrgSql.predicate();", "ps.setString(1, OrgSql.stampValue());");
        for (String planted : routed) {
            assertTrue(isRouted("class Planted { void run() { " + planted + " } }"), "not seen: " + planted);
        }
        List<String> unrouted = List.of("document.remove(OrgCollections.ORG_ID_FIELD);", "row.append(OrgCollections.ORG_ID_FIELD, org);",
                "columns.contains(OrgSql.ORG_ID_COLUMN);", "error.append(OrgSql.addColumnStatement(table));",
                "OrgSql.ensureOrgColumn(connection, TABLE);",
                "rows.find(query); // OrgCollections.filter(query) comes later", "/** See {@link OrgCollections#filter}. */ rows.find(query);",
                "/* OrgSql.predicate() */ run();");
        for (String planted : unrouted) {
            assertFalse(isRouted("class Planted { void run() { " + planted + " } }"), "taken for a scoping call: " + planted);
        }
    }

    @Test
    void aScopedMarkerDoesNotExcuseAnUnstampedWrite() {
        String mark = "// org-scoped: the query already carries the org\n";
        for (String unstamped : List.of("rows.replaceOne(query, document);", "rows.findOneAndReplace(query, document);",
                "rows.updateOne(query, update, new UpdateOptions().upsert(true));")) {
            var violations = new ArrayList<String>();
            checkMongo("Planted", mark + unstamped, violations);
            assertEquals(1, violations.size(), unstamped + " -> " + violations);
            assertTrue(violations.get(0).contains("without the org"), violations.get(0));
        }
        var violations = new ArrayList<String>();
        checkMongo("Planted", mark + "rows.replaceOne(query, stamped(document));", violations);
        assertEquals(List.of(), violations);
    }

    @Test
    void everyScopingMethodOfTheHelpersIsKnown() {
        for (Class<?> helper : List.of(OrgCollections.class, OrgSql.class)) {
            for (Method method : helper.getDeclaredMethods()) {
                if (!Modifier.isPublic(method.getModifiers()) || method.isSynthetic() || NOT_SCOPING.contains(method.getName())) {
                    continue;
                }
                String call = helper.getSimpleName() + "." + method.getName() + "(x);";
                assertTrue(isRouted("class Planted { void run() { " + call + " } }"),
                        "ROUTED does not know " + call + " Add it there, or to NOT_SCOPING when it scopes nothing.");
            }
        }
    }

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
                if (!reachesTheDatabase(text)) {
                    continue;
                }
                String name = f.getFileName().toString().replace(".java", "");
                (isRouted(text) ? routed : direct).add(name);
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

    /**
     * Comments do not count: a class that only mentions the helper scopes nothing.
     */
    private static boolean isRouted(String text) {
        return ROUTED.matcher(COMMENT.matcher(text).replaceAll(" ")).find();
    }

    /** A filtering MongoDB call: its first argument is the filter. */
    private static final Pattern MONGO_FILTERED = Pattern.compile(
            "\\.(find|updateOne|updateMany|deleteOne|deleteMany|countDocuments|replaceOne|findOneAndUpdate|findOneAndReplace|findOneAndDelete)\\(");
    /** A MongoDB write whose document must carry the org. */
    private static final Pattern MONGO_INSERT = Pattern.compile("\\.(insertOne|insertMany|bulkWrite)\\(");
    /**
     * Marks a call the syntax cannot show is scoped or stamped; the reason follows
     * the marker.
     */
    private static final String SCOPED_MARK = "// org-scoped:";
    private static final String STAMPED_MARK = "// org-stamped:";
    private static final Pattern METHOD = Pattern.compile(
            "(?m)^    (?:public |protected |private |static |final |synchronized |default )*[\\w<>\\[\\], ?.]+ \\w+\\([^;{]*\\)\\s*(?:throws [\\w., ]+)?\\s*\\{");

    /**
     * One mention of a helper is not enough: in a routed class every filtering
     * MongoDB call passes its filter through {@code scoped(...)} or
     * {@link OrgCollections#filter}, every insert, replace and upsert writes a
     * stamped document, and every method that prepares SQL uses the org predicate
     * or names {@code org_id}. A call the syntax cannot judge (an aggregation built
     * elsewhere, a snapshot stamped earlier in the method) carries an
     * {@code // org-scoped:} or {@code // org-stamped:} marker with the reason, on
     * its line or the line above. A routed store is also skipped for fallback
     * attribution ({@link OrgContext#STORAGE_CLASSES}): it reads the binding and
     * never makes one.
     */
    @Test
    void everyCallInARoutedClassIsScopedAndStamped() throws IOException {
        List<String> violations = new ArrayList<>();
        Set<String> routedNames = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                if (f.toString().replace('\\', '/').contains("/engine/org/")) {
                    continue;
                }
                String text = read(f);
                if (!reachesTheDatabase(text) || !isRouted(text)) {
                    continue;
                }
                String name = f.getFileName().toString().replace(".java", "");
                routedNames.add(name);
                checkMongo(name, text, violations);
                checkSql(name, text, violations);
            }
        }
        assertTrue(routedNames.containsAll(ROUTED_FLOOR), "the routed classes were not found: " + routedNames);
        assertTrue(violations.isEmpty(), "Unscoped or unstamped database access in a routed class (plan §8.1-§8.3):\n  "
                + String.join("\n  ", violations));

        Set<String> skipped = new TreeSet<>();
        OrgContext.STORAGE_CLASSES.forEach(c -> skipped.add(c.substring(c.lastIndexOf('.') + 1)));
        Set<String> missing = new TreeSet<>(routedNames);
        missing.removeAll(skipped);
        assertTrue(missing.isEmpty(), "Add the routed stores to OrgContext.STORAGE_CLASSES, so an unbound call through them is named "
                + "after their caller: " + missing);
    }

    private static void checkMongo(String name, String text, List<String> violations) {
        Matcher filtered = MONGO_FILTERED.matcher(text);
        while (filtered.find()) {
            List<String> args = arguments(text, filtered.end());
            // The marker answers for the filter only: what a replace or an upsert writes
            // is checked below either way.
            if (!marked(text, filtered.start(), SCOPED_MARK) && (args.isEmpty() || !isScoped(args.get(0)))) {
                violations.add(name + ":" + line(text, filtered.start()) + " " + filtered.group(1) + " without scoped(...)");
            }
            boolean replace = filtered.group(1).equals("replaceOne") || filtered.group(1).equals("findOneAndReplace");
            // Options passed as a variable, or an upsert flag computed at run time, may
            // upsert: only an inline upsert(false), or options without upsert(...), may
            // not.
            boolean upsert = args.size() > 2 && mayUpsert(args.get(2));
            if ((replace && args.size() > 1 && !isStamped(args.get(1)) || upsert && !isStamped(args.get(1)))
                    && !marked(text, filtered.start(), STAMPED_MARK)) {
                violations.add(name + ":" + line(text, filtered.start()) + " " + filtered.group(1) + (upsert ? " upsert" : "")
                        + " writes a document without the org");
            }
        }
        Matcher distinct = Pattern.compile("\\.distinct\\(").matcher(text);
        while (distinct.find()) {
            List<String> args = arguments(text, distinct.end());
            if (args.size() >= 2 && !isScoped(args.get(1)) && !marked(text, distinct.start(), SCOPED_MARK)) {
                violations.add(name + ":" + line(text, distinct.start()) + " distinct without scoped(...)");
            }
        }
        Matcher aggregate = Pattern.compile("\\.aggregate\\(").matcher(text);
        while (aggregate.find()) {
            List<String> args = arguments(text, aggregate.end());
            if ((args.isEmpty() || !args.get(0).contains("scoped(")) && !marked(text, aggregate.start(), SCOPED_MARK)) {
                violations.add(name + ":" + line(text, aggregate.start()) + " aggregate without a scoped leading $match");
            }
        }
        Matcher insert = MONGO_INSERT.matcher(text);
        while (insert.find()) {
            List<String> args = arguments(text, insert.end());
            if ((args.isEmpty() || !isStamped(args.get(0))) && !marked(text, insert.start(), STAMPED_MARK)) {
                violations.add(name + ":" + line(text, insert.start()) + " " + insert.group(1) + " without a stamp");
            }
        }
    }

    private static void checkSql(String name, String text, List<String> violations) {
        // An upsert on a key that is still global (plan B.2) overwrites whatever row it
        // collides with, another org's included, unless its DO UPDATE carries the
        // conflict guard. The SQL often sits in a constant away from the method that
        // runs it, so this counts per file: one guard per unmarked DO UPDATE.
        // A DO UPDATE that a comment only mentions runs nothing, so it needs no guard.
        List<int[]> comments = new ArrayList<>();
        Matcher comment = COMMENT.matcher(text);
        while (comment.find()) {
            comments.add(new int[]{comment.start(), comment.end()});
        }
        Matcher doUpdate = Pattern.compile("DO UPDATE").matcher(text);
        int unmarked = 0;
        while (doUpdate.find()) {
            int at = doUpdate.start();
            boolean inComment = comments.stream().anyMatch(c -> c[0] <= at && at < c[1]);
            if (!inComment && !marked(text, at, SCOPED_MARK)) {
                unmarked++;
            }
        }
        // Guards are counted in code only: a Javadoc that names conflictGuard(...)
        // guards
        // nothing. A DO UPDATE in a comment still counts, which errs on the strict
        // side.
        int guards = count(COMMENT.matcher(text).replaceAll(""), "conflictGuard(");
        if (guards < unmarked) {
            violations.add(name + " has " + unmarked + " ON CONFLICT ... DO UPDATE but only " + guards + " conflictGuard(...)");
        }
        Matcher method = METHOD.matcher(text);
        List<Integer> starts = new ArrayList<>();
        while (method.find()) {
            starts.add(method.start());
        }
        starts.add(text.length());
        for (int i = 0; i + 1 < starts.size(); i++) {
            String body = text.substring(starts.get(i), starts.get(i + 1));
            if (!body.contains("prepareStatement(")) {
                continue;
            }
            if (body.contains(SCOPED_MARK)) {
                continue;
            }
            // Naming the helper is not enough: a predicate appended but never bound passes
            // every single-mode test and fails only after the marker, on a missing
            // parameter.
            boolean bound = PREDICATE_BIND.matcher(body).find();
            boolean stampedInsert = body.contains("OrgSql.stampValue()");
            boolean schema = body.contains("OrgSql.ensureOrgColumn(");
            if (!(bound || stampedInsert || schema)) {
                violations.add(name + ":" + line(text, starts.get(i)) + " prepares SQL without binding the org predicate or stamp");
            } else if (PREDICATE_FRAGMENT.matcher(body).find() && !bound) {
                violations.add(name + ":" + line(text, starts.get(i)) + " appends the org predicate but never binds it");
            }
        }
    }

    private static boolean mayUpsert(String options) {
        String trimmed = options.trim();
        if (trimmed.matches("[A-Za-z_$][\\w$]*")) {
            return true;
        }
        return trimmed.contains("upsert(") && !trimmed.contains("upsert(false)");
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }

    private static boolean isScoped(String argument) {
        String a = argument.strip();
        return a.startsWith("scoped(") || a.startsWith("OrgCollections.filter(");
    }

    private static boolean isStamped(String argument) {
        String a = argument.strip();
        return a.startsWith("stamped(") || a.startsWith("OrgCollections.stamp") || a.contains("OrgCollections.stampUpdate(")
                || a.startsWith("stampedUpdate(");
    }

    /** The marker on the call's own line or the line above. */
    private static boolean marked(String text, int at, String marker) {
        int lineStart = text.lastIndexOf('\n', at - 1) + 1;
        int previousStart = lineStart > 0 ? text.lastIndexOf('\n', lineStart - 2) + 1 : 0;
        int lineEnd = text.indexOf('\n', at);
        return text.substring(previousStart, lineEnd < 0 ? text.length() : lineEnd).contains(marker);
    }

    private static int line(String text, int at) {
        int line = 1;
        for (int i = 0; i < at; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /**
     * The top-level arguments of the call whose '(' ends just before {@code from}.
     */
    static List<String> arguments(String text, int from) {
        List<String> args = new ArrayList<>();
        int depth = 0;
        int start = from;
        boolean inString = false;
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                if (depth == 0) {
                    String last = text.substring(start, i);
                    if (!last.isBlank() || !args.isEmpty()) {
                        args.add(last);
                    }
                    return args;
                }
                depth--;
            } else if (c == ',' && depth == 0) {
                args.add(text.substring(start, i));
                start = i + 1;
            }
        }
        return args;
    }

    private static String read(Path f) {
        try {
            return Files.readString(f);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
