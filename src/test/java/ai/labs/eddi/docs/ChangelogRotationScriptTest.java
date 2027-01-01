/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.docs;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs {@code scripts/rotate-changelog.py} (and the collator that feeds it)
 * against a small synthetic repository.
 * <p>
 * The nightly job runs both unattended, and what they do to the running
 * registers cannot be seen in {@link ChangelogRotationTest}: that one grades
 * the repository's files, this one the transformation. It needs a Python 3
 * interpreter; on CI a missing one fails the class rather than skipping it.
 */
@DisplayName("scripts/rotate-changelog.py")
class ChangelogRotationScriptTest {

    private static final Path ROTATE = Path.of("scripts", "rotate-changelog.py").toAbsolutePath();
    private static final Path COLLATE = Path.of("scripts", "collate-changelog.py").toAbsolutePath();

    /** Mirrors changelog_common.TARGET_BYTES and REGISTER_SHARE_BYTES. */
    private static final int TARGET_BYTES = 200 * 1024;
    private static final int REGISTER_SHARE_BYTES = TARGET_BYTES / 8;

    private static final String ANCHOR_ROW = "| 2025-02-02 | see [the notes](#regression-notes) | why | alternative |";
    private static final String UNDATED_ROW = "| unknown | an undated decision | why | alternative |";
    private static final String BROKEN_ROW = "| 2025-01-01 | a row broken over";
    private static final String BROKEN_ROW_REST = "two lines | why | alternative |";

    private static String python;

    @TempDir
    Path repo;

    @BeforeAll
    static void findPython() {
        for (String candidate : List.of("python3", "python")) {
            try {
                Run version = finish(new ProcessBuilder(candidate, "--version"), 30);
                if (version.exit == 0 && version.output.startsWith("Python 3")) {
                    python = candidate;
                    return;
                }
            } catch (IOException | InterruptedException ignored) {
                // try the next name
            }
        }
    }

    @BeforeEach
    void requirePython() {
        if (System.getenv("CI") != null) {
            assertNotNull(python, "no Python 3 interpreter on PATH, and the nightly job runs these scripts unattended");
        }
        assumeTrue(python != null, "no Python 3 interpreter on PATH");
    }

    @Test
    @DisplayName("registers over their share lose their oldest rows by date, and nothing is lost or reordered")
    void oldRegisterRowsMoveToTheirMonth() throws Exception {
        List<String> decisions = decisionRows(240);
        List<String> regressions = regressionRows(120);
        fixture(entries(30), decisions, regressions);

        Run run = run(ROTATE);

        assertEquals(0, run.exit, run.output);
        String live = read("docs/changelog.md");
        assertTrue(size(live) <= TARGET_BYTES, "live file is " + size(live));
        assertTrue(size(section(live, "## Decision Log")) <= REGISTER_SHARE_BYTES + 100);
        assertTrue(size(section(live, "## Regression Notes")) <= REGISTER_SHARE_BYTES + 100);

        for (List<String> before : List.of(decisions, regressions)) {
            List<String> kept = rowsIn(live, before);
            List<String> moved = new ArrayList<>();
            for (var archive : archives().entrySet()) {
                for (String row : rowsIn(undepth(archive.getValue()), before)) {
                    assertTrue(archive.getKey().startsWith(row.substring(2, 9)), row + " is in " + archive.getKey());
                    moved.add(row);
                }
            }
            assertFalse(kept.isEmpty(), "a register keeps its newest rows");
            assertFalse(moved.isEmpty(), "a register over its share gives rows up");
            List<String> all = new ArrayList<>(kept);
            all.addAll(moved);
            assertEquals(sorted(before), sorted(all), "every row exactly once");
            String oldestKept = kept.stream().map(r -> r.substring(2, 12)).min(Comparator.naturalOrder()).orElseThrow();
            moved.forEach(r -> assertTrue(r.substring(2, 12).compareTo(oldestKept) <= 0, "newer than a kept row: " + r));
            assertEquals(before.stream().filter(kept::contains).toList(), kept, "kept rows keep their order");
            for (var archive : archives().values()) {
                List<String> here = rowsIn(undepth(archive), before);
                assertEquals(before.stream().filter(here::contains).toList(), here, "moved rows keep their order");
            }
        }
        for (String archive : archives().values()) {
            int registers = archive.indexOf("\n## Decision Log\n");
            assertTrue(registers < 0 || archive.lastIndexOf("\n## Old ") < registers, "registers close an archive");
        }
        assertTrue(live.contains("| [March 2025](changelog/2025-03.md) | 0 |"),
                "register headings are not entries in the Archive table:\n" + live.substring(0, 600));
    }

    @Test
    @DisplayName("relative links in moved rows gain one '../', and code spans are left alone")
    void movedRowsAreReDepthed() throws Exception {
        List<String> decisions = decisionRows(240);
        decisions.add("| 2025-02-02 | see [a](../architecture.md), not `[b](../x.md)` | why | alternative |");
        fixture(entries(30), decisions, regressionRows(3));

        Run run = run(ROTATE);

        assertEquals(0, run.exit, run.output);
        assertTrue(read("docs/changelog/2025-02.md").contains("see [a](../../architecture.md), not `[b](../x.md)`"));
    }

    @Test
    @DisplayName("undated rows, multi-line rows and rows with a same-page link stay where they are")
    void odditiesAreNeverMoved() throws Exception {
        List<String> decisions = decisionRows(240);
        decisions.add(UNDATED_ROW);
        decisions.add(BROKEN_ROW);
        decisions.add(BROKEN_ROW_REST);
        decisions.add(ANCHOR_ROW);
        fixture(entries(30), decisions, regressionRows(3));

        Run run = run(ROTATE);

        assertEquals(0, run.exit, run.output);
        String live = read("docs/changelog.md");
        assertTrue(live.contains(UNDATED_ROW), live);
        assertTrue(live.contains(ANCHOR_ROW), live);
        assertTrue(live.contains(BROKEN_ROW + "\n" + BROKEN_ROW_REST), live);
    }

    @Test
    @DisplayName("a second run changes nothing")
    void rotationIsIdempotent() throws Exception {
        fixture(entries(30), decisionRows(240), regressionRows(120));
        assertEquals(0, run(ROTATE).exit);
        Map<String, String> first = snapshot();

        Run second = run(ROTATE);

        assertEquals(0, second.exit, second.output);
        assertEquals(first, snapshot());
    }

    @Test
    @DisplayName("collating after a rotation and rotating again adds to the archives' existing registers")
    void laterRotationAddsToAnArchiveWithRows() throws Exception {
        List<String> decisions = decisionRows(240);
        fixture(entries(30), decisions, regressionRows(3));
        assertEquals(0, run(ROTATE).exit);
        String before = read("docs/changelog/2025-03.md");

        // Newer rows arrive, one of them dated into a month that is archived already.
        StringBuilder fragment = new StringBuilder("## Entry late (2026-06-01)\n\n" + "x".repeat(60_000)
                + "\n\n```decision-log\n| 2025-03-01 | late [row](../architecture.md) | why | alternative |\n");
        decisionRows(100).forEach(r -> fragment.append(r.replace("| 2025-", "| 2026-")).append('\n'));
        write("docs/changelog.d/2026-06-01-late.md", fragment + "```\n");
        Run collate = run(COLLATE);
        assertEquals(0, collate.exit, collate.output);
        assertTrue(read("docs/changelog.md").contains("late [row](architecture.md)"), "rows move up with their links");

        Run run = run(ROTATE);

        assertEquals(0, run.exit, run.output);
        String after = read("docs/changelog/2025-03.md");
        assertNotEquals(before, after);
        assertEquals(1, after.split("\n## Decision Log\n", -1).length - 1, after);
        assertTrue(after.contains("late [row](../architecture.md)"), after);
        for (String row : rowsIn(before, decisions)) {
            assertTrue(after.contains(row), "lost on the second rotation: " + row);
            assertTrue(after.indexOf(row) > after.indexOf("late [row]"), "newly archived rows go on top");
        }
    }

    @Test
    @DisplayName("when nothing can fit, the error gives the sizes and nothing is written")
    void theErrorStatesTheCause() throws Exception {
        List<String> decisions = decisionRows(5);
        decisions.add("| undated | " + "y".repeat(TARGET_BYTES) + " |");
        fixture(entries(3), decisions, regressionRows(1));
        Map<String, String> before = snapshot();

        Run run = run(ROTATE);

        assertNotEquals(0, run.exit, run.output);
        assertTrue(run.output.contains("does not fit under the 204,800-byte target"), run.output);
        assertTrue(run.output.matches("(?s).*header: [\\d,]+ bytes.*running registers[^\\n]*: 2\\d\\d,\\d{3} bytes.*"
                + "newest entry: 8,\\d{3} bytes.*"), run.output);
        assertFalse(run.output.contains("TARGET_BYTES"), run.output);
        assertEquals(before, snapshot());
    }

    // --- fixture ---

    private void fixture(String entries, List<String> decisions, List<String> regressions) throws IOException {
        write("pom.xml", "<project/>\n");
        write("docs/SUMMARY.md", "- [Changelog](changelog.md)\n  - [January 2025](changelog/2025-01.md)\n");
        write("docs/changelog/2025-01.md", "# Changelog — January 2025\n\n---\n\n## Old (2025-01-05)\n\ntext\n");
        write("docs/changelog.md", "# Changelog\n\n## Archive\n\n| Period | Entries | Size |\n|---|---|---|\n"
                + "| [January 2025](changelog/2025-01.md) | 1 | 0 KB |\n\n---\n\n" + entries
                + "## Decision Log\n\n| Date | Decision | Context | Alternative |\n| ---- | ---- | ---- | ---- |\n"
                + String.join("\n", decisions) + "\n\n---\n\n## Regression Notes\n\n| Date | Regression | Fix |\n"
                + "| ---- | ---- | ---- |\n" + String.join("\n", regressions) + "\n");
    }

    private static String entries(int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) {
            out.append("## Entry ").append(i).append(" (").append(LocalDate.of(2026, 5, 30).minusDays(i)).append(")\n\n")
                    .append("z".repeat(8_000)).append("\n\n---\n\n");
        }
        return out.toString();
    }

    /** Rows dated through 2025, deliberately not in date order. */
    private static List<String> decisionRows(int count) {
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add("| " + LocalDate.of(2025, 1, 1).plusDays((i * 97L) % 340) + " | decision " + i + " | "
                    + "c".repeat(300) + " | none |");
        }
        return rows;
    }

    private static List<String> regressionRows(int count) {
        return new ArrayList<>(decisionRows(count).stream().map(r -> r.replace("| decision ", "| regression ")).toList());
    }

    // --- helpers ---

    private Map<String, String> archives() throws IOException {
        Map<String, String> found = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(repo.resolve("docs/changelog"))) {
            files.sorted().forEach(p -> found.put(p.getFileName().toString(), read("docs/changelog/" + p.getFileName())));
        }
        return found;
    }

    private Map<String, String> snapshot() throws IOException {
        Map<String, String> files = new LinkedHashMap<>(archives());
        files.put("changelog.md", read("docs/changelog.md"));
        files.put("SUMMARY.md", read("docs/SUMMARY.md"));
        return files;
    }

    /** The lines of {@code text} that are one of {@code rows}, in file order. */
    private static List<String> rowsIn(String text, List<String> rows) {
        return text.lines().filter(rows::contains).toList();
    }

    private static List<String> sorted(List<String> rows) {
        return rows.stream().sorted().toList();
    }

    private static String undepth(String text) {
        return text.replace("](../../", "](../");
    }

    private static String section(String live, String heading) {
        int start = live.indexOf("\n" + heading + "\n") + 1;
        int end = live.indexOf("\n## ", start + 1);
        return end < 0 ? live.substring(start) : live.substring(start, end);
    }

    private static int size(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private record Run(int exit, String output) {
    }

    private Run run(Path script) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(python, script.toString()).directory(repo.toFile());
        builder.environment().put("PYTHONUTF8", "1");
        return finish(builder, 60);
    }

    /**
     * Output goes to a file, not a pipe: reading a pipe to its end first would wait
     * for a hung process without ever reaching the timeout.
     */
    private static Run finish(ProcessBuilder builder, int seconds) throws IOException, InterruptedException {
        Path log = Files.createTempFile("changelog-script", ".log");
        try {
            Process process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            boolean finished = process.waitFor(seconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
            String output = Files.readString(log, StandardCharsets.UTF_8);
            if (!finished) {
                throw new AssertionError(builder.command() + " did not finish:\n" + output);
            }
            return new Run(process.exitValue(), output);
        } finally {
            Files.deleteIfExists(log);
        }
    }

    private void write(String relative, String content) throws IOException {
        Path path = repo.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private String read(String relative) {
        try {
            return Files.readString(repo.resolve(relative), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
