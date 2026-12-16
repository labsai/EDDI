/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.bootstrap;

import com.mongodb.ReadPreference;
import com.mongodb.client.MongoDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Every MongoDB read goes to the replica-set primary unless a store says, for a
 * named reason, that a stale answer is harmless.
 * <p>
 * The client used to default to {@code ReadPreference.nearest()} and left each
 * store to opt into primary reads. Dozens did, one at a time, each after a
 * failure — and three more read-your-own-write paths still went to secondaries
 * that had not applied the write: live conversations ended as "soft-deleted"
 * (HTTP 410), and the vault refused to start ("no metadata store"). Whether a
 * read depends on a write made a moment earlier is not something a source scan
 * can decide, so the guard is turned around: the default is primary (checked
 * against the client {@link PersistenceModule} builds), and a read that goes
 * anywhere else is a deliberate, reviewable entry in
 * {@link #ALLOWED_NON_PRIMARY}.
 */
@DisplayName("MongoDB reads go to the primary unless allow-listed")
class MongoReadPreferenceGuardTest {

    private static final Path MAIN_SOURCES = Path.of("src", "main", "java");

    /**
     * {@code ReadPreference.<anything but primary>} — {@code nearest},
     * {@code secondary}, {@code secondaryPreferred}, {@code primaryPreferred},
     * {@code valueOf}. A read preference from a variable is not caught here; the
     * client default below covers every read that names none.
     */
    private static final Pattern NON_PRIMARY = Pattern.compile("\\bReadPreference\\s*\\.\\s*(?!primary\\s*\\()([A-Za-z]+)\\s*\\(");

    /**
     * The same factories through a static import: {@code import static
     * com.mongodb.ReadPreference.nearest;} (or {@code .*}), then a bare
     * {@code nearest()}.
     */
    private static final Pattern NON_PRIMARY_STATIC_IMPORT = Pattern
            .compile("\\bimport\\s+static\\s+com\\.mongodb\\.ReadPreference\\s*\\.\\s*(\\*|(?!primary\\b)[A-Za-z]+)\\s*;");

    /**
     * A MongoDB client built anywhere but {@link PersistenceModule} does not get
     * its primary default.
     */
    private static final Pattern CLIENT_FACTORY = Pattern.compile("\\bMongoClients\\s*\\.\\s*create\\s*\\(");

    /**
     * Source files allowed to build their own MongoDB client, with the reason.
     */
    private static final Map<String, String> ALLOWED_CLIENT_FACTORIES = Map.of(
            "ai/labs/eddi/datastore/bootstrap/PersistenceModule.java", "the datastore client this guard is about",
            "ai/labs/eddi/modules/llm/impl/EmbeddingStoreFactory.java",
            "an agent designer's own MongoDB Atlas vector store; its connection string decides, and the driver default is primary");

    /**
     * Source files (relative to {@code src/main/java}, forward slashes) allowed to
     * read from secondaries, each with the reason a stale answer is harmless there.
     * Empty: every read goes to the primary.
     */
    private static final Map<String, String> ALLOWED_NON_PRIMARY = Map.of();

    private PersistenceModule module;

    @AfterEach
    void close() {
        if (module != null) {
            module.closeMongoClient();
        }
    }

    @Test
    @DisplayName("the client PersistenceModule builds reads from the primary")
    void clientDefaultIsPrimary() {
        module = new PersistenceModule();
        // MongoClients.create connects lazily, so no server is needed for this.
        MongoDatabase database = module.provideMongoDB("mongodb://localhost:1/?serverSelectionTimeoutMS=100", "guard", new SimpleMeterRegistry());
        assertEquals(ReadPreference.primary(), database.getReadPreference());
    }

    @Test
    @DisplayName("a readPreference in the connection string does not move reads off the primary")
    void connectionStringCannotOverrideTheDefault() {
        module = new PersistenceModule();
        MongoDatabase database = module.provideMongoDB("mongodb://localhost:1/?readPreference=nearest&serverSelectionTimeoutMS=100", "guard",
                new SimpleMeterRegistry());
        assertEquals(ReadPreference.primary(), database.getReadPreference());
    }

    @Test
    @DisplayName("no main source names a non-primary read preference outside the allow-list")
    void noUnlistedNonPrimaryReadPreference() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN_SOURCES)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String relative = MAIN_SOURCES.relativize(file).toString().replace('\\', '/');
                String code = stripCommentsAndStrings(Files.readString(file, StandardCharsets.UTF_8));
                if (!ALLOWED_NON_PRIMARY.containsKey(relative)) {
                    collect(NON_PRIMARY.matcher(code), relative + ": ReadPreference.%s()", offenders);
                    collect(NON_PRIMARY_STATIC_IMPORT.matcher(code), relative + ": import static com.mongodb.ReadPreference.%s", offenders);
                }
                if (!ALLOWED_CLIENT_FACTORIES.containsKey(relative)) {
                    collect(CLIENT_FACTORY.matcher(code), relative + ": builds its own MongoClient%s", offenders);
                }
            }
        }
        if (!offenders.isEmpty()) {
            fail("MongoDB reads must go to the primary: a secondary may not have applied a write made a moment earlier. "
                    + "If a stale answer is provably harmless for this read, add the file to ALLOWED_NON_PRIMARY with the reason; "
                    + "a new MongoClient belongs in PersistenceModule, or in ALLOWED_CLIENT_FACTORIES with the reason.\n  "
                    + String.join("\n  ", offenders));
        }
    }

    @Test
    @DisplayName("the scan finds a non-primary read preference — it is not vacuous")
    void patternMatchesNonPrimaryOnly() {
        assertTrue(NON_PRIMARY.matcher("db.withReadPreference(ReadPreference.nearest())").find());
        assertTrue(NON_PRIMARY.matcher("ReadPreference.secondaryPreferred()").find());
        assertTrue(NON_PRIMARY.matcher("ReadPreference . primaryPreferred ()").find());
        assertTrue(!NON_PRIMARY.matcher("db.withReadPreference(ReadPreference.primary())").find());
        assertTrue(NON_PRIMARY_STATIC_IMPORT.matcher("import static com.mongodb.ReadPreference.nearest;").find());
        assertTrue(NON_PRIMARY_STATIC_IMPORT.matcher("import static com.mongodb.ReadPreference.*;").find());
        assertTrue(!NON_PRIMARY_STATIC_IMPORT.matcher("import static com.mongodb.ReadPreference.primary;").find());
        assertTrue(CLIENT_FACTORY.matcher("MongoClients.create(settings)").find());
        // A char literal holding a quote must not swallow the code after it.
        assertTrue(NON_PRIMARY.matcher(stripCommentsAndStrings("char q = '\"'; db.withReadPreference(ReadPreference.nearest());")).find());
        assertTrue(!NON_PRIMARY.matcher(stripCommentsAndStrings("String t = \"\"\"\n  ReadPreference.nearest()\n  \"\"\";")).find());
        assertTrue(Files.isDirectory(MAIN_SOURCES), "run from the repository root");
    }

    private static void collect(Matcher matcher, String format, List<String> offenders) {
        while (matcher.find()) {
            offenders.add(String.format(format, matcher.groupCount() > 0 ? matcher.group(1) : ""));
        }
    }

    /**
     * Blanks comments and string literals, so Javadoc that names nearest() is not a
     * finding.
     */
    static String stripCommentsAndStrings(String source) {
        // Text blocks, then char literals ('"' would otherwise open a string), then
        // string literals ("mongodb://host" would otherwise read as a comment).
        return source.replaceAll("(?s)\"\"\".*?\"\"\"", "\"\"").replaceAll("'(?:\\\\.|[^'\\\\\\n])'", "' '")
                .replaceAll("\"(?:\\\\.|[^\"\\\\\\n])*\"", "\"\"").replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\\n]*", " ");
    }
}
