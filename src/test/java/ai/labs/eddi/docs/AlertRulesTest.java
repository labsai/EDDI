/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.docs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.labs.eddi.docs.MonitoringSeries.knownSeries;
import static ai.labs.eddi.docs.MonitoringSeries.metricNames;
import static ai.labs.eddi.docs.MonitoringSeries.read;
import static ai.labs.eddi.docs.MonitoringSeries.repoRoot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The shipped Prometheus alert rules: well-formed, loaded, documented, and
 * about series that exist.
 * <p>
 * Until 6.5.0 no rule was shipped or loaded anywhere — the monitoring guide
 * carried a sample block for operators to paste, two of whose six rules named
 * series that do not exist. This guards the structure and the wiring without
 * cluster tooling. CI additionally runs {@code promtool check rules} and the
 * behavioural cases in {@code docs/monitoring/eddi-alerts.test.yml} (which fire
 * and silence each essential rule against synthetic series).
 *
 * @see MonitoringSeries
 */
@DisplayName("prometheus alert rules")
class AlertRulesTest {

    private static final YAMLMapper YAML = new YAMLMapper();
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private static final Path RULES = Path.of("docs", "monitoring", "eddi-alerts.yml");
    private static final Path RULE_TESTS = Path.of("docs", "monitoring", "eddi-alerts.test.yml");
    private static final Path GUIDE = Path.of("docs", "monitoring", "monitoring-guide.md");
    private static final Path PROMETHEUS_CONFIG = Path.of("docs", "monitoring", "prometheus.yml");
    private static final Path COMPOSE = Path.of("docker-compose.monitoring.yml");

    private static final Set<String> SEVERITIES = Set.of("critical", "warning", "info");

    private static final String RUNBOOK_PREFIX = "https://github.com/labsai/EDDI/blob/main/docs/monitoring/monitoring-guide.md#";

    /**
     * The essentials REVIEW-2026-10-02 §4.9 asked for, by the alert that covers
     * each. Removing one is a decision to stop watching that failure.
     */
    private static final Set<String> ESSENTIAL = Set.of(
            "EddiDown", // up == 0
            "EddiHighHttp5xxRatio", // 5xx ratio
            "EddiCoordinatorQueueBacklog", // coordinator queue depth
            "EddiAuditEntriesDropped", "EddiAuditSequenceCollisions", // audit dropped / collisions
            "EddiPipelineTaskErrors", // pipeline errors
            "EddiLlmErrorRatio", "EddiLlmLatencyHigh", // LLM error ratio and p95
            "EddiToolFailureRatio", // tool failure ratio
            "EddiVaultErrors", // vault errors
            "EddiQuotaStoreUnavailable", // quota unavailable
            // Schedule and turn dead letters. The NATS rule went with the
            // build-profile NATS coordinator: a cluster counts its dead letters
            // with the same meter as a single node
            // (EddiConversationTurnsDeadLettered), and the cluster rules ship in
            // eddi-cluster-alerts.yml.
            "EddiScheduleFiresDeadLettered", "EddiConversationTurnsDeadLettered",
            "EddiOperatorGateRegressed", // gate verified
            "EddiHeapAfterGcHigh", // heap after GC
            "EddiRestartLoop"); // restart loop

    private static final Pattern DURATION = Pattern.compile("\\d+[smhdwy]");

    private static final Pattern HEADING = Pattern.compile("(?m)^#{2,6}\\s+(.+?)\\s*$");

    record Rule(String group, JsonNode node) {

        String name() {
            return node.path("alert").asText();
        }

        String expr() {
            return node.path("expr").asText();
        }
    }

    private static List<Rule> rules() {
        try {
            JsonNode root = YAML.readTree(repoRoot().resolve(RULES).toFile());
            List<Rule> rules = new ArrayList<>();
            for (JsonNode group : root.path("groups")) {
                for (JsonNode rule : group.path("rules")) {
                    rules.add(new Rule(group.path("name").asText(), rule));
                }
            }
            assertTrue(rules.size() >= ESSENTIAL.size(), "parsed only " + rules.size() + " rules from " + RULES);
            return rules;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @DisplayName("every rule is a complete alerting rule")
    void everyRuleIsWellFormed() {
        var problems = new ArrayList<String>();
        var names = new TreeSet<String>();
        for (Rule rule : rules()) {
            String id = rule.group() + "/" + rule.name();
            if (rule.name().isBlank()) {
                problems.add(rule.group() + ": a rule without `alert:` (recording rules belong elsewhere)");
            }
            if (!names.add(rule.name())) {
                problems.add(id + ": duplicate alert name");
            }
            if (rule.expr().isBlank()) {
                problems.add(id + ": no expr");
            }
            if (rule.node().has("for") && !DURATION.matcher(rule.node().path("for").asText()).matches()) {
                problems.add(id + ": `for: " + rule.node().path("for").asText() + "` is not a Prometheus duration");
            }
            String severity = rule.node().path("labels").path("severity").asText();
            if (!SEVERITIES.contains(severity)) {
                problems.add(id + ": severity '" + severity + "' is not one of " + SEVERITIES);
            }
            for (String annotation : List.of("summary", "description", "runbook_url")) {
                if (rule.node().path("annotations").path(annotation).asText().isBlank()) {
                    problems.add(id + ": no " + annotation + " annotation");
                }
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    @Test
    @DisplayName("the essentials from the 6.5.0 review are all covered")
    void essentialsAreCovered() {
        var present = new TreeSet<String>();
        rules().forEach(rule -> present.add(rule.name()));
        var missing = new TreeSet<>(ESSENTIAL);
        missing.removeAll(present);
        assertTrue(missing.isEmpty(), "no rule for: " + missing);
    }

    @Test
    @DisplayName("every rule reads series a scrape can contain")
    void everyRuleReadsSeriesThatExist() {
        Set<String> known = knownSeries(repoRoot());
        var unknown = new TreeSet<String>();
        for (Rule rule : rules()) {
            for (String metric : metricNames(rule.expr())) {
                if (!known.contains(metric)) {
                    unknown.add(rule.name() + ": " + metric);
                }
            }
        }
        assertTrue(unknown.isEmpty(),
                "These rules name series that nothing registers, so they can never fire:\n  " + String.join("\n  ", unknown));
    }

    /**
     * eddi_* series are unique to EDDI and need no job selector. Generic ones are
     * not: {@code up == 0} with no selector pages for every target the Prometheus
     * scrapes.
     */
    @Test
    @DisplayName("rules over generic series select the eddi job")
    void genericSeriesAreScopedToEddi() {
        var unscoped = new TreeSet<String>();
        for (Rule rule : rules()) {
            boolean generic = metricNames(rule.expr()).stream().anyMatch(m -> !m.startsWith("eddi_"));
            if (generic && !rule.expr().contains("job=\"eddi\"")) {
                unscoped.add(rule.name());
            }
        }
        assertTrue(unscoped.isEmpty(), "rules over up/http_*/jvm_*/process_* without job=\"eddi\": " + unscoped);
    }

    @Test
    @DisplayName("every runbook link lands on a heading of the monitoring guide")
    void runbooksExist() {
        String guide = read(repoRoot().resolve(GUIDE));
        var anchors = new TreeSet<String>();
        Matcher heading = HEADING.matcher(guide);
        while (heading.find()) {
            anchors.add(slug(heading.group(1)));
        }
        var broken = new TreeSet<String>();
        for (Rule rule : rules()) {
            String url = rule.node().path("annotations").path("runbook_url").asText();
            if (!url.startsWith(RUNBOOK_PREFIX) || !anchors.contains(url.substring(RUNBOOK_PREFIX.length()))) {
                broken.add(rule.name() + " -> " + url);
            }
            if (!url.endsWith("#" + rule.name().toLowerCase(Locale.ROOT))) {
                broken.add(rule.name() + " -> " + url + " (expected the runbook heading to be the alert name)");
            }
        }
        assertTrue(broken.isEmpty(), "runbook_url must point at a heading in " + GUIDE + ":\n  " + String.join("\n  ", broken));
    }

    /**
     * The rules shipped and were loaded nowhere: Prometheus only evaluates a file
     * named under {@code rule_files}, and the compose stack only sees what it
     * mounts.
     */
    @Test
    @DisplayName("the compose monitoring stack mounts and loads the rules")
    void composeStackLoadsTheRules() throws IOException {
        JsonNode config = YAML.readTree(repoRoot().resolve(PROMETHEUS_CONFIG).toFile());
        List<String> ruleFiles = new ArrayList<>();
        config.path("rule_files").forEach(f -> ruleFiles.add(f.asText()));
        assertEquals(List.of("/etc/prometheus/eddi-alerts.yml"), ruleFiles);

        JsonNode compose = YAML.readTree(repoRoot().resolve(COMPOSE).toFile());
        List<String> mounts = new ArrayList<>();
        compose.path("services").path("prometheus").path("volumes").forEach(v -> mounts.add(v.asText()));
        assertTrue(mounts.contains("./docs/monitoring/eddi-alerts.yml:/etc/prometheus/eddi-alerts.yml:ro"),
                "docker-compose.monitoring.yml must mount the rules where rule_files expects them: " + mounts);

        // Both installers download every regular file the SELECTED ref's overlay
        // bind-mounts (they read the list out of that compose file instead of
        // naming files); a missing source makes Docker create a DIRECTORY there and
        // Prometheus refuses to start. So the guarantee is two facts: the overlay
        // mounts the rules file as a regular file, and the installers derive their
        // download list from the compose mounts with exactly this extraction.
        Pattern fileMount = Pattern.compile("\\./(docs/monitoring/[A-Za-z0-9._/-]+\\.(?:json|ya?ml))");
        Set<String> derived = new TreeSet<>();
        Matcher mounted = fileMount.matcher(read(repoRoot().resolve(COMPOSE)));
        while (mounted.find()) {
            derived.add(mounted.group(1));
        }
        assertTrue(derived.contains("docs/monitoring/eddi-alerts.yml"),
                "the derivation must pick the rules file up from the compose mounts: " + derived);
        assertTrue(read(repoRoot().resolve("install.sh")).contains("[A-Za-z0-9._/-]+\\.(json|ya?ml)")
                && read(repoRoot().resolve("install.sh")).contains("monitoring_assets \"$EDDI_DIR/docker-compose.monitoring.yml\""),
                "install.sh must derive the monitoring downloads from the compose file's mounts");
        assertTrue(read(repoRoot().resolve("install.ps1")).contains("[A-Za-z0-9._/-]+\\.(?:json|ya?ml)")
                && read(repoRoot().resolve("install.ps1")).contains("Get-MonitoringAssets $monitoringComposePath"),
                "install.ps1 must derive the monitoring downloads from the compose file's mounts");
        assertTrue(read(repoRoot().resolve(RULE_TESTS)).contains("eddi-alerts.yml"),
                RULE_TESTS + " must test the shipped rule file");
    }

    /**
     * The text checks above prove the installers mention the right extraction, not
     * that it yields the rules file: a reader whose search prefix drifted (say to
     * {@code docs/metrics}) would still pass them. So run each installer's own
     * asset reader on the checked-in overlay: install.sh's fresh-install
     * {@code monitoring_assets}, the {@code _monitoring_assets} copy in its
     * {@code eddi update} wrapper, and install.ps1's {@code Get-MonitoringAssets}
     * (which eddi-fetch.ps1 embeds).
     */
    @Test
    @DisplayName("each installer's asset reader downloads the rules file for the checked-in overlay")
    void installerAssetReadersDeriveTheRules() throws Exception {
        String compose = slashed(repoRoot().resolve(COMPOSE));
        String expected = "docs/monitoring/eddi-alerts.yml";
        boolean ran = false;
        // Scripts go to files: Windows' command-line quoting mangles a multi-line -c
        // argument.
        Path scripts = Files.createDirectories(Path.of("target", "asset-readers"));

        Path bash = locateBash();
        if (bash != null) {
            String script = "eval \"$(sed -n -e '/^monitoring_assets() {$/,/^}$/p' -e '/^_monitoring_assets() {$/,/^}$/p' \"$1\")\"\n"
                    + "monitoring_assets \"$2\"; echo '--- update'; _monitoring_assets \"$2\"\n";
            Path file = Files.writeString(scripts.resolve("readers.sh"), script, StandardCharsets.US_ASCII);
            String out = run(List.of(bash.toString(), slashed(file), slashed(repoRoot().resolve("install.sh")), compose));
            String[] halves = out.split("--- update", 2);
            assertEquals(2, halves.length, "install.sh no longer defines both asset readers: " + out);
            assertTrue(halves[0].lines().anyMatch(expected::equals), "install.sh's monitoring_assets misses " + expected + ":\n" + out);
            assertTrue(halves[1].lines().anyMatch(expected::equals), "eddi update's _monitoring_assets misses " + expected + ":\n" + out);
            ran = true;
        }

        Path pwsh = locateOnPath(WINDOWS ? "pwsh.exe" : "pwsh");
        if (pwsh != null) {
            String ps1 = read(repoRoot().resolve("install.ps1")).replace("\r\n", "\n");
            int start = ps1.indexOf("function Get-MonitoringAssets(");
            assertTrue(start >= 0, "install.ps1 no longer defines Get-MonitoringAssets");
            String function = ps1.substring(start, ps1.indexOf("\n}\n", start) + 3);
            Path file = Files.writeString(scripts.resolve("readers.ps1"),
                    function + "\nGet-MonitoringAssets '" + compose.replace("'", "''") + "'\n", StandardCharsets.UTF_8);
            String out = run(List.of(pwsh.toString(), "-NoProfile", "-NonInteractive", "-File", file.toAbsolutePath().toString()));
            assertTrue(out.lines().anyMatch(expected::equals), "install.ps1's Get-MonitoringAssets misses " + expected + ":\n" + out);
            ran = true;
        }
        assumeTrue(ran, "neither a non-WSL bash nor pwsh is available; CI's ubuntu-latest runner has both");
    }

    private static String run(List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out;
        try (var stream = process.getInputStream()) {
            out = new String(stream.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
        assertTrue(process.waitFor(1, TimeUnit.MINUTES), "the asset reader did not finish: " + out);
        assertEquals(0, process.exitValue(), String.join(" ", command.subList(0, 1)) + " failed:\n" + out);
        return out;
    }

    private static String slashed(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    /**
     * Git for Windows' bash; System32\bash.exe is the WSL launcher and cannot see
     * these files.
     */
    private static Path locateBash() {
        if (!WINDOWS) {
            return locateOnPath("bash");
        }
        for (String programFiles : List.of("ProgramFiles", "ProgramW6432", "ProgramFiles(x86)")) {
            String root = System.getenv(programFiles);
            if (root != null && Files.isExecutable(Path.of(root, "Git", "bin", "bash.exe"))) {
                return Path.of(root, "Git", "bin", "bash.exe");
            }
        }
        Path onPath = locateOnPath("bash.exe");
        return onPath != null && !onPath.toString().toLowerCase(Locale.ROOT).contains("system32") ? onPath : null;
    }

    private static Path locateOnPath(String executable) {
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String entry : path.split(Pattern.quote(File.pathSeparator))) {
            try {
                Path candidate = Path.of(entry, executable);
                if (!entry.isBlank() && Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate;
                }
            } catch (InvalidPathException ignored) {
                // A PATH entry that is not a path cannot hold the executable.
            }
        }
        return null;
    }

    /**
     * GitHub's heading anchor: lower case, punctuation dropped, spaces to dashes.
     */
    static String slug(String heading) {
        return heading.toLowerCase(Locale.ROOT)
                .replaceAll("`", "")
                .replaceAll("[^a-z0-9 _-]", "")
                .trim()
                .replace(' ', '-');
    }
}
