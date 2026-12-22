/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An operator whose database role may not alter EDDI's tables adds the
 * {@code org_id} columns by hand, from the block in the upgrade guide. The
 * block must name every table a store adds the column to, with the statement
 * the store would run.
 */
class OrgColumnUpgradeDocsTest {

    private static final Pattern ENSURED = Pattern.compile("OrgSql\\.ensureOrgColumn\\(\\w+, (?:\"(\\w+)\"|(\\w+))\\)");
    private static final Pattern DOCUMENTED = Pattern.compile("ALTER TABLE \\w+ ADD COLUMN IF NOT EXISTS org_id [^;\\n]*");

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

        assertEquals(expected, documented("upgrading-from-6.5.md"));
        assertEquals(Set.of(OrgSql.addColumnStatement("connection_grants"), OrgSql.addColumnStatement("connection_name_claims")),
                documented("connections.md"), "connections.md covers its own two tables");
    }

    private static Set<String> documented(String doc) throws IOException {
        Set<String> statements = new TreeSet<>();
        Matcher documented = DOCUMENTED.matcher(Files.readString(Path.of("docs", doc)));
        while (documented.find()) {
            statements.add(documented.group());
        }
        return statements;
    }

    private static String constant(String text, String name) {
        Matcher value = Pattern.compile("String " + name + " = \"(\\w+)\"").matcher(text);
        assertTrue(value.find(), "no constant " + name);
        return value.group(1);
    }
}
