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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three CI controls that a later edit could drop while every other check stays
 * green: the gitleaks pass over merge commits, the signature check in front of
 * the Red Hat catalog publish, and the Slack notification grading every job
 * that gates the image. Each test reads the workflow as YAML and checks the
 * control is present, wired to the right input and in the right order.
 */
class CiControlPinsTest {

    private static final Path WORKFLOWS = Path.of(".github", "workflows");
    private static final YAMLMapper YAML = new YAMLMapper();

    /**
     * {@code git log -p --no-merges} never shows what a merge commit itself adds (a
     * conflict resolved by hand, a file added while merging main in), so a secret
     * written there passed the scan. The second pass scans those merges with
     * {@code --remerge-diff}. gitleaks exits 0 when git rejects a log option, so
     * the options must go through {@code git log} first, or a typo turns the pass
     * into one that scans nothing and succeeds.
     */
    @Test
    @DisplayName("the gitleaks job also scans what merge commits add, and fails closed on a bad option")
    void gitleaksScansMergeCommits() throws IOException {
        String scan = stepRun(job("ci.yml", "gitleaks"), "Scan commits in this event");
        int first = scan.indexOf("./gitleaks git --redact=100 --no-banner --ignore-gitleaks-allow --exit-code 1 --log-opts=\"$LOG_OPTS\" .");
        int options = scan.indexOf("MERGE_OPTS=\"--merges --remerge-diff ${LOG_OPTS#--no-merges }\"");
        int tipOnly = scan.indexOf("MERGE_OPTS=\"--merges --remerge-diff --no-walk $PUSH_AFTER\"");
        int precheck = scan.indexOf("git log --format=%H $MERGE_OPTS > /dev/null");
        int second = scan.indexOf("./gitleaks git --redact=100 --no-banner --ignore-gitleaks-allow --exit-code 1 --log-opts=\"$MERGE_OPTS\" .");
        assertTrue(first >= 0, "the first gitleaks scan is gone");
        assertTrue(options > first && second > options,
                "the gitleaks job no longer scans merge commits with --remerge-diff after its first scan: a secret"
                        + " written only in a merge commit passes again");
        assertTrue(tipOnly > options && tipOnly < second,
                "a tip-only scan must look at the tip alone (--no-walk); -n 1 walks back to the nearest merge");
        assertTrue(precheck > tipOnly && precheck < second,
                "the merge options must be run through git log before gitleaks: gitleaks exits 0 when git rejects an"
                        + " option, so a bad option would make the pass scan nothing and succeed");
        assertTrue(scan.contains("set -euo pipefail"), "the scan step must stop on the first failing command");
    }

    /**
     * {@code gh pr list --head} matches the branch name in every fork, so a fork
     * pull request from a branch called like a bot's stopped that bot: it took the
     * pull request for its own.
     */
    @Test
    @DisplayName("the maintenance bots look only at pull requests from this repository")
    void botLookupsIgnoreForkPullRequests() throws IOException {
        for (String workflow : List.of("changelog-collate.yml", "post-release.yml", "base-image-check.yml")) {
            String text = Files.readString(Path.of(".github", "workflows", workflow), StandardCharsets.UTF_8).replace("\r\n", "\n");
            String lookup = "gh pr list --head \"$BRANCH\"";
            assertEquals(1, text.split(Pattern.quote(lookup), -1).length - 1, workflow + " should have one lookup");
            String command = text.substring(text.indexOf(lookup), text.indexOf(")", text.indexOf("// empty'")));
            assertTrue(command.contains("--json number,isCrossRepository")
                    && command.contains("-q '[.[] | select(.isCrossRepository == false)][0].number // empty'"), workflow + ": " + command);
        }
    }

    /**
     * The Red Hat publish pushed whatever the mutable Docker Hub tag served. The
     * tag must be read once, its digest verified against ci.yml's signature on that
     * release tag, and only then pulled and pushed, by that digest, before any Red
     * Hat credential is used.
     */
    @Test
    @DisplayName("the Red Hat publish verifies the release signature, then pulls and pushes that same digest")
    void redHatPublishWorksOnTheVerifiedDigest() throws IOException {
        JsonNode certify = job("redhat-certify.yml", "certify");
        List<String> names = new ArrayList<>();
        certify.path("steps").forEach(step -> names.add(step.path("name").asText()));
        int resolve = names.indexOf("Resolve the release digest");
        int verify = names.indexOf("Verify the release signature");
        int pull = names.indexOf("Pull the verified image");
        int login = names.indexOf("Login to the Red Hat hosted registry");
        int publish = names.indexOf("Publish to the hosted repository");
        assertTrue(resolve >= 0 && verify > resolve && pull > verify && login > pull && publish > login,
                "redhat-certify.yml must resolve the digest, verify its signature, pull it, and only then log in and"
                        + " push; steps are " + names);

        String resolveRun = stepRun(certify, "Resolve the release digest");
        assertTrue(resolveRun.contains("echo \"pinned=${RELEASED%:*}@${DIGEST}\""),
                "the resolve step must output the digest reference everything after it uses");
        String verifyRun = stepRun(certify, "Verify the release signature");
        assertTrue(verifyRun.contains("cosign verify")
                && verifyRun.contains("--certificate-identity \"https://github.com/labsai/EDDI/.github/workflows/ci.yml@refs/tags/${VERSION}\"")
                && verifyRun.contains("\"${PINNED}\""),
                "the signature check must verify the resolved digest against ci.yml on that release tag");

        // After the resolve step nothing may address the image by its tag again: a
        // second read of the tag is what let a moved tag get pushed.
        String released = "steps.image.outputs.released";
        for (JsonNode step : certify.path("steps")) {
            String name = step.path("name").asText();
            if (names.indexOf(name) > resolve) {
                assertTrue(!step.toString().contains(released),
                        "step `" + name + "` reads the image by tag again; it must use steps.pull.outputs.pinned");
            }
        }
        for (String step : List.of("Pull the verified image", "Verify Red Hat labels", "Verify /licenses in container",
                "Publish to the hosted repository")) {
            JsonNode found = step(certify, step);
            assertEquals("${{ steps.pull.outputs.pinned }}", found.path("env").path("PINNED").asText(),
                    "step `" + step + "` must work on the verified digest (env PINNED)");
        }
        String publishRun = stepRun(certify, "Publish to the hosted repository");
        int pushCertified = publishRun.indexOf("docker push \"${CERTIFIED}\"");
        int compare = publishRun.indexOf("if [ \"${PUSHED}\" != \"${EXPECTED}\" ]; then");
        int pushHosted = publishRun.indexOf("docker push \"${HOSTED}\"");
        assertTrue(publishRun.contains("docker tag \"${PINNED}\" \"${CERTIFIED}\"") && pushCertified >= 0 && compare > pushCertified
                && pushHosted > compare,
                "the attempt's own tag must be pushed and compared with the verified digest before the customer-facing"
                        + " <version> tag is written");
    }

    /**
     * A job that gates {@code docker} and fails on its own leaves docker skipped,
     * not failed, which notify-slack graded as "Build Passed": a red main sent no
     * message. Every job docker needs has to be in notify-slack's needs and has to
     * be read in its script.
     */
    @Test
    @DisplayName("the Slack notification grades every job that gates the image")
    void slackGradesEveryDockerGate() throws IOException {
        Set<String> gates = needs(job("ci.yml", "docker"));
        JsonNode notify = job("ci.yml", "notify-slack");
        Set<String> listed = needs(notify);
        Set<String> missing = new LinkedHashSet<>(gates);
        missing.removeAll(listed);
        assertTrue(missing.isEmpty(), "notify-slack does not need " + missing + ", which gate docker: when one fails alone,"
                + " docker is skipped and the run is announced as passed");
        String script = stepRun(notify, "Send build notification");
        for (String job : listed) {
            assertTrue(script.contains("needs." + job + "."), "notify-slack needs `" + job + "` but never reads its result");
        }
        for (String job : List.of("release", "post-release", "smoke-test", "preflight-push")) {
            assertTrue(listed.contains(job), "notify-slack must also grade `" + job + "`");
        }
    }

    private static JsonNode job(String workflow, String id) throws IOException {
        JsonNode job = YAML.readTree(WORKFLOWS.resolve(workflow).toFile()).path("jobs").path(id);
        assertTrue(job.isObject(), workflow + " has no job `" + id + "`");
        return job;
    }

    private static JsonNode step(JsonNode job, String name) {
        for (JsonNode step : job.path("steps")) {
            if (name.equals(step.path("name").asText())) {
                return step;
            }
        }
        throw new AssertionError("no step named `" + name + "`");
    }

    private static String stepRun(JsonNode job, String name) {
        String run = step(job, name).path("run").asText();
        assertTrue(!run.isBlank(), "step `" + name + "` has no run script");
        return run;
    }

    private static Set<String> needs(JsonNode job) {
        Set<String> needs = new LinkedHashSet<>();
        JsonNode node = job.path("needs");
        if (node.isArray()) {
            node.forEach(n -> needs.add(n.asText()));
        } else if (node.isTextual()) {
            needs.add(node.asText());
        }
        assertTrue(!needs.isEmpty(), "job has no needs");
        return needs;
    }
}
