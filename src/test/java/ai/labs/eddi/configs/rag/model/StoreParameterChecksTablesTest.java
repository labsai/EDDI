/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The list of EDDI's own tables that a knowledge base may not be pointed at is
 * derived from the code, so a table added later cannot be missed.
 */
@DisplayName("StoreParameterChecks.EDDI_TABLES follows the CREATE TABLE statements")
class StoreParameterChecksTablesTest {

    /**
     * {@code CREATE TABLE [IF NOT EXISTS] name}, across any SQL whitespace (a text
     * block breaks lines). The name is never {@code IF}: a Javadoc that wraps "IF
     * NOT EXISTS" over a line leaves the clause unmatched, and its first word is
     * not a table.
     */
    static final Pattern CREATE = Pattern.compile(
            "CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?!IF\\b)([A-Za-z_][A-Za-z0-9_]*)", Pattern.CASE_INSENSITIVE);

    @Test
    @DisplayName("every table EDDI creates by a literal statement is on the list")
    void everyCreatedTableIsListed() throws IOException {
        Set<String> created = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                Matcher matcher = CREATE.matcher(Files.readString(file));
                while (matcher.find()) {
                    created.add(matcher.group(1).toLowerCase(Locale.ROOT));
                }
            }
        }
        assertFalse(created.isEmpty(), "the scan found no statements: it is looking in the wrong place");

        Set<String> missing = new TreeSet<>(created);
        missing.removeAll(StoreParameterChecks.EDDI_TABLES);
        assertEquals(Set.of(), missing, "tables EDDI creates that a knowledge base could be pointed at");
    }

    @Test
    @DisplayName("the scan recognises a declaration on one line, across a line break, and without IF NOT EXISTS")
    void patternRecognisesEveryForm() {
        assertEquals(List.of("one_line"), names("CREATE TABLE IF NOT EXISTS one_line (id text)"));
        assertEquals(List.of("broken"), names("CREATE TABLE IF NOT EXISTS\n        broken (\n id text)"));
        assertEquals(List.of("plain"), names("create table\tplain (id text)"));
        // Prose and a clause wrapped in a comment are not tables.
        assertEquals(List.of(), names("{@code CREATE TABLE IF NOT\n * EXISTS} and {@code CREATE TABLE} or \"CREATE TABLE \" + quoted"));
    }

    private static List<String> names(String source) {
        List<String> found = new ArrayList<>();
        Matcher matcher = CREATE.matcher(source);
        while (matcher.find()) {
            found.add(matcher.group(1));
        }
        return found;
    }
}
