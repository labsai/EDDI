/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An operator whose database role may not alter EDDI's tables adds the columns
 * by hand, from the blocks in the upgrade guide. They must name every table a
 * store adds {@code org_id} to, with the statement the store would run, and
 * every other column the two connection stores need: those stores accept a
 * table prepared by its owner only when none is missing.
 */
class OrgColumnUpgradeDocsTest {

    private static final Pattern ENSURED = Pattern.compile("OrgSql\\.ensureOrgColumn\\(\\w+, (?:\"(\\w+)\"|(\\w+))(?:,[\\sA-Z_,]+)?\\)");
    private static final Pattern DOCUMENTED = Pattern.compile("ALTER TABLE (\\w+) ADD COLUMN IF NOT EXISTS [^;\\n]*");
    /** The same statement as a string constant of a store. */
    private static final Pattern IN_THE_CODE = Pattern.compile("\"(ALTER TABLE \\w+ ADD COLUMN IF NOT EXISTS [^\"]*)\"");
    private static final Path GRANTS = Path.of("src/main/java/ai/labs/eddi/connections/grants/PostgresConnectionGrantStore.java");
    private static final Path CLAIMS = Path.of("src/main/java/ai/labs/eddi/configs/connections/names/PostgresConnectionNameClaimStore.java");

    @Test
    void theUpgradeGuideListsEveryTableWithTheStatementTheStoresRun() throws IOException {
        Set<String> expected = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src", "main", "java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String text = Files.readString(file);
                Matcher ensured = ENSURED.matcher(text);
                while (ensured.find()) {
                    String table = ensured.group(1) != null ? ensured.group(1) : constant(text, ensured.group(2));
                    expected.add(OrgSql.addColumnStatement(table));
                }
            }
        }
        assertTrue(expected.size() >= 16, "the scan for ensureOrgColumn calls is probably broken: " + expected);

        Set<String> tables = new TreeSet<>();
        expected.forEach(statement -> tables.add(statement.split(" ")[2]));
        Set<String> connections = columnsOfTheConnectionStores();
        expected.addAll(connections);

        assertEquals(expected, documented("upgrading-from-6.5.md", tables));
        assertEquals(connections, documented("connections.md", tables), "connections.md covers its own two tables");
    }

    @Test
    void theBlockForARoleWithoutDdlRightsIsCompleteOnItsOwn() throws IOException {
        String guide = Files.readString(Path.of("docs", "upgrading-from-6.5.md"));
        String section = guide.substring(guide.indexOf("### PostgreSQL: 16 tables get an"));
        String firstBlock = section.split("```")[1];

        assertEquals(columnsOfTheConnectionStores(), statements(firstBlock, Set.of("connection_grants", "connection_name_claims")));
    }

    private static Set<String> columnsOfTheConnectionStores() throws IOException {
        Set<String> statements = new TreeSet<>(Set.of(OrgSql.addColumnStatement("connection_grants"),
                OrgSql.addColumnStatement("connection_name_claims")));
        for (Path store : List.of(GRANTS, CLAIMS)) {
            Matcher added = IN_THE_CODE.matcher(Files.readString(store));
            while (added.find()) {
                statements.add(added.group(1));
            }
        }
        assertEquals(7, statements.size(), "the scan for the stores' own columns is probably broken: " + statements);
        return statements;
    }

    private static Set<String> documented(String doc, Set<String> tables) throws IOException {
        return statements(Files.readString(Path.of("docs", doc)), tables);
    }

    private static Set<String> statements(String text, Set<String> tables) {
        Set<String> statements = new TreeSet<>();
        Matcher documented = DOCUMENTED.matcher(text);
        while (documented.find()) {
            if (tables.contains(documented.group(1))) {
                statements.add(documented.group());
            }
        }
        return statements;
    }

    private static String constant(String text, String name) {
        Matcher value = Pattern.compile("String " + name + " = \"(\\w+)\"").matcher(text);
        assertTrue(value.find(), "no constant " + name);
        return value.group(1);
    }
}
