/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A repository secret is handed to every workflow run on every branch, and a
 * run executes the workflow file of the branch it runs on. The conditions a
 * workflow puts in front of publishing are lines in that file, so they cannot
 * protect a credential from a run that carries another copy of it. An
 * environment can: its secrets reach only a job that names it, on a ref it
 * allows.
 * <p>
 * So every job that reads a publishing credential or a bot PAT names the
 * environment that holds it, and the one workflow that approves pull requests
 * runs only from the default branch's copy. The environments themselves, their
 * branch policies and where each secret is stored are repository settings
 * ({@code docs/release-versioning.md}, "Environments"); this test keeps the
 * workflow half from drifting away from them.
 */
class WorkflowSecretEnvironmentTest {

    private static final Path WORKFLOWS = Path.of(".github", "workflows");
    private static final YAMLMapper YAML = new YAMLMapper();
    /**
     * A secret is only ever read inside an expression; elsewhere "secrets.sh" is a
     * file name.
     */
    private static final Pattern EXPRESSION = Pattern.compile("\\$\\{\\{(.*?)}}", Pattern.DOTALL);
    private static final Pattern SECRET = Pattern.compile("\\bsecrets\\.([A-Za-z0-9_]+)");

    private static final String RELEASE = "release";
    private static final String AUTOMATION = "repo-automation";
    private static final String AUTO_APPROVE = "auto-approve";

    /** Which environment holds which secret. */
    private static final Map<String, String> ENVIRONMENT_OF = Map.ofEntries(
            Map.entry("DOCKER_USERNAME", RELEASE),
            Map.entry("DOCKER_PASSWORD", RELEASE),
            Map.entry("REDHAT_CERT_PROJECT_ID", RELEASE),
            Map.entry("REDHAT_REGISTRY_USERNAME", RELEASE),
            Map.entry("REDHAT_REGISTRY_KEY", RELEASE),
            Map.entry("REDHAT_API_TOKEN", RELEASE),
            Map.entry("CHANGELOG_BOT_TOKEN", AUTOMATION),
            Map.entry("BASE_IMAGE_BOT_TOKEN", AUTOMATION),
            Map.entry("RELEASE_BOT_TOKEN", AUTOMATION),
            Map.entry("AUTO_APPROVE_BOT_TOKEN", AUTO_APPROVE));

    /**
     * Secrets that stay at repository level: the run's own token, a webhook that
     * pull-request runs post failures to, and the inputs of the metrics tracker.
     * None of them is meant to publish, push or approve. METRICS_PAT is meant to
     * read the traffic API only; its scope is a token setting this test cannot see.
     */
    private static final Set<String> REPOSITORY_LEVEL = Set.of("GITHUB_TOKEN", "SLACK_WEBHOOK_URL", "METRICS_PAT", "GA4_API_SECRET");

    @Test
    @DisplayName("every job that reads a publishing credential or a bot PAT names the environment that holds it")
    void secretReadingJobsNameTheirEnvironment() throws IOException {
        List<String> problems = new ArrayList<>();
        Set<String> seen = new TreeSet<>();
        for (Map.Entry<Path, JsonNode> workflow : workflows().entrySet()) {
            JsonNode jobs = workflow.getValue().path("jobs");
            for (Map.Entry<String, JsonNode> job : iterable(jobs)) {
                String where = workflow.getKey().getFileName() + ", job `" + job.getKey() + "`";
                String environment = environmentOf(job.getValue());
                Set<String> required = new TreeSet<>();
                for (String secret : secretsIn(job.getValue().toString())) {
                    seen.add(secret);
                    if (ENVIRONMENT_OF.containsKey(secret)) {
                        required.add(ENVIRONMENT_OF.get(secret));
                    } else if (!REPOSITORY_LEVEL.contains(secret)) {
                        problems.add(where + " reads secrets." + secret + ", which this test does not know. Decide where it is"
                                + " stored: add it to ENVIRONMENT_OF (and name that environment on the job) or, if it can"
                                + " neither publish, push nor approve, to REPOSITORY_LEVEL");
                    }
                }
                if (required.size() > 1) {
                    problems.add(where + " reads secrets of more than one environment (" + required + "); a job names one");
                } else if (required.size() == 1 && !required.iterator().next().equals(environment)) {
                    problems.add(where + " reads a secret of the `" + required.iterator().next() + "` environment but "
                            + (environment == null ? "names no environment" : "names `" + environment + "`")
                            + ". Once the secret is stored in its environment the job would get an empty value");
                } else if (required.isEmpty() && environment != null) {
                    problems.add(where + " names the `" + environment + "` environment but reads none of its secrets:"
                            + " it would hold credentials it has no use for");
                }
            }
            // A workflow-level `env:` would hand the value to every job, named environment
            // or not.
            for (String secret : secretsIn(workflow.getValue().path("env").toString())) {
                if (ENVIRONMENT_OF.containsKey(secret)) {
                    problems.add(workflow.getKey().getFileName() + " puts secrets." + secret + " in its workflow-level env");
                }
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
        assertTrue(seen.containsAll(ENVIRONMENT_OF.keySet()),
                "ENVIRONMENT_OF lists secrets no workflow reads any more: remove them here and from"
                        + " docs/release-versioning.md. Read: " + seen);
    }

    /**
     * The approving job's gates are lines in its workflow file, so they hold only
     * for a run of the default branch's copy. {@code workflow_run} always is one;
     * {@code pull_request_review}, {@code pull_request} and a manual dispatch run
     * the copy of the ref they are started on.
     */
    @Test
    @DisplayName("the auto-approve workflow runs only from the default branch's copy")
    void autoApproveRunsOnlyFromTheDefaultBranch() throws IOException {
        Map<Path, JsonNode> workflows = workflows();
        JsonNode approve = workflows.get(WORKFLOWS.resolve("auto-approve-copilot.yml"));
        JsonNode triggers = triggersOf(approve);
        List<String> events = new ArrayList<>();
        triggers.fieldNames().forEachRemaining(events::add);
        assertEquals(List.of("workflow_run"), events,
                "auto-approve-copilot.yml must be triggered by workflow_run alone: any other event runs the workflow file of"
                        + " the ref it is started on, and that copy decides what the bot token approves");

        Map<String, Path> byName = new LinkedHashMap<>();
        for (Map.Entry<Path, JsonNode> workflow : workflows.entrySet()) {
            byName.put(workflow.getValue().path("name").asText(), workflow.getKey());
        }
        List<String> watched = new ArrayList<>();
        triggers.path("workflow_run").path("workflows").forEach(name -> watched.add(name.asText()));
        for (String name : watched) {
            assertTrue(byName.containsKey(name), "auto-approve-copilot.yml waits for a workflow named `" + name
                    + "`, and no workflow has that name: the trigger would never fire");
        }

        JsonNode signal = workflows.get(WORKFLOWS.resolve("auto-approve-review-signal.yml"));
        assertTrue(watched.contains(signal.path("name").asText()),
                "auto-approve-copilot.yml no longer waits for the review signal, so a clean Copilot review that arrives"
                        + " after CI finished is never evaluated");
        assertTrue(triggersOf(signal).has("pull_request_review"), "the review signal must be triggered by pull_request_review");

        // The signal runs the pull request's own copy of its file. It must stay
        // unable to do anything with that: no secret, no token permission, no checkout.
        String text = Files.readString(WORKFLOWS.resolve("auto-approve-review-signal.yml"), StandardCharsets.UTF_8);
        String code = text.lines().filter(line -> !line.strip().startsWith("#")).reduce("", (a, b) -> a + b + "\n");
        assertFalse(code.contains("secrets."), "auto-approve-review-signal.yml must not read a secret");
        assertFalse(code.contains("uses:"), "auto-approve-review-signal.yml must not run an action or check out code");
        assertTrue(signal.has("permissions") && signal.get("permissions").isObject() && signal.get("permissions").isEmpty(),
                "auto-approve-review-signal.yml must keep `permissions: {}`: it needs no token permission at all");
        for (Map.Entry<String, JsonNode> job : iterable(signal.path("jobs"))) {
            assertFalse(job.getValue().has("permissions") || job.getValue().has("environment"),
                    "auto-approve-review-signal.yml, job `" + job.getKey() + "` must not take permissions or an environment");
        }
        String approveText = Files.readString(WORKFLOWS.resolve("auto-approve-copilot.yml"), StandardCharsets.UTF_8);
        for (Map.Entry<String, JsonNode> job : iterable(signal.path("jobs"))) {
            assertTrue(approveText.contains("const SIGNAL_CHECK_NAME = '" + job.getValue().path("name").asText() + "';"),
                    "auto-approve-copilot.yml must exclude the signal's check-run (`" + job.getValue().path("name").asText()
                            + "`) from its CI gate by name; SIGNAL_CHECK_NAME no longer matches the job's name");
        }
    }

    private static Map<Path, JsonNode> workflows() throws IOException {
        Map<Path, JsonNode> workflows = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(WORKFLOWS)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".yml") || f.toString().endsWith(".yaml")).sorted().toList()) {
                workflows.put(file, YAML.readTree(file.toFile()));
            }
        }
        assertTrue(workflows.size() >= 10, "found only " + workflows.size() + " workflows under " + WORKFLOWS);
        return workflows;
    }

    /**
     * {@code on:} is the boolean true to a YAML 1.1 reader, so a parser may key it
     * either way.
     */
    private static JsonNode triggersOf(JsonNode workflow) {
        JsonNode on = workflow.has("on") ? workflow.get("on") : workflow.path("true");
        assertTrue(on.isObject(), "the workflow's `on:` is not a mapping of events");
        return on;
    }

    private static String environmentOf(JsonNode job) {
        JsonNode environment = job.path("environment");
        if (environment.isMissingNode() || environment.isNull()) {
            return null;
        }
        return environment.isObject() ? environment.path("name").asText() : environment.asText();
    }

    private static Set<String> secretsIn(String text) {
        Set<String> names = new TreeSet<>();
        Matcher expression = EXPRESSION.matcher(text);
        while (expression.find()) {
            Matcher matcher = SECRET.matcher(expression.group(1));
            while (matcher.find()) {
                names.add(matcher.group(1));
            }
        }
        return names;
    }

    private static Iterable<Map.Entry<String, JsonNode>> iterable(JsonNode object) {
        return object::fields;
    }
}
