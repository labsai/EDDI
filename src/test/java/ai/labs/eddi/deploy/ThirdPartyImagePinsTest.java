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
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The third-party images EDDI ships next to itself — MongoDB and Keycloak — are
 * pinned to ONE full patch version across every delivery path: the compose
 * files (root and the Manager's), the Kustomize manifests and the Helm chart.
 * <p>
 * They had drifted three ways: compose pinned {@code mongo:7.0.14} while Helm
 * and Kustomize floated on {@code mongo:7.0}, the Manager's stacks ran
 * {@code mongo:6.0} (end of life), and Keycloak was {@code 26.0} — a minor line
 * that no longer receives fixes — in the user-facing stacks but {@code 26.7} in
 * the auth E2E tier, so the gate tested a different identity provider from the
 * one users ran. A floating minor tag also changes under a deployment without a
 * diff.
 * <p>
 * The same class pins the single-writer update strategy: EDDI runs one replica,
 * and a surge pod during a rollout would be a second JVM against the same
 * database.
 */
class ThirdPartyImagePinsTest {

    private static final Pattern MONGO_IMAGE = Pattern.compile("(?<![\\w./-])mongo:([\\w.\\-]+)");
    /**
     * The whole reference after the repository, up to whitespace or a quote, as for
     * NATS.
     */
    private static final Pattern KEYCLOAK_IMAGE = Pattern.compile("quay\\.io/keycloak/keycloak:(\\w[^\\s\"'#]*)");
    private static final Pattern KEYCLOAK_PINNED = Pattern.compile("\\d+\\.\\d+\\.\\d+@sha256:[0-9a-f]{64}");
    private static final Pattern PATCH_VERSION = Pattern.compile("\\d+\\.\\d+\\.\\d+");
    /**
     * The whole image reference after {@code nats:}, up to whitespace or a quote —
     * not a valid-looking prefix of it, so a malformed suffix is part of what is
     * checked. A word character must follow the colon, which leaves out
     * {@code nats://} URLs.
     */
    private static final Pattern NATS_IMAGE = Pattern.compile("(?<![\\w./-])nats:(\\w[^\\s\"'#]*)");
    private static final Pattern NATS_PINNED = Pattern.compile("(\\d+\\.\\d+\\.\\d+)(?:-[a-z0-9]+)?@sha256:[0-9a-f]{64}");
    /** The first Keycloak release with the fix for CVE-2026-127227. */
    private static final List<Integer> KEYCLOAK_FLOOR = List.of(26, 8, 3);
    private static final Pattern GRAFANA_IMAGE = Pattern.compile("grafana/grafana:(\\w[^\\s\"'#]*)");
    /** The default behind {@code ${OPEN_WEBUI_VERSION:-…}}, up to the brace. */
    private static final Pattern OPEN_WEBUI_IMAGE = Pattern.compile("open-webui/open-webui:(?:\\$\\{OPEN_WEBUI_VERSION:-)?([^\\s\"'#}]+)");
    private static final Pattern COMPANION_PINNED = Pattern.compile("v?\\d+\\.\\d+\\.\\d+@sha256:[0-9a-f]{64}");
    private static final YAMLMapper YAML = new YAMLMapper();

    @Test
    @DisplayName("MongoDB is one full patch version on every delivery path and release gate")
    void mongoIsPinnedOnce() throws IOException {
        TreeMap<String, TreeSet<String>> versions = collect(MONGO_IMAGE, true);
        JsonNode helm = helmValues().path("mongodb").path("image");
        assertEquals("mongo", helm.path("repository").asText(), "helm mongodb.image.repository");
        versions.computeIfAbsent(helm.path("tag").asText(), v -> new TreeSet<>()).add("helm/eddi/values.yaml");
        assertSinglePatchVersion("MongoDB", versions);
    }

    /**
     * Keycloak decodes attacker-controlled Base64 before any login, and its image
     * tags are rebuilt in place (26.8.2 was, for the Java4Shell JDK fix), so a tag
     * alone can resolve to a different build on each node. It is pinned like NATS:
     * one full patch version and its digest, on every path.
     */
    @Test
    @DisplayName("Keycloak is one full patch version, pinned by digest, on every delivery path")
    void keycloakIsPinnedOnceByDigest() throws IOException {
        TreeMap<String, TreeSet<String>> references = collect(KEYCLOAK_IMAGE, false);
        JsonNode helm = helmValues().path("keycloak").path("image");
        assertEquals("quay.io/keycloak/keycloak", helm.path("repository").asText(), "helm keycloak.image.repository");
        references.computeIfAbsent(helm.path("tag").asText() + "@" + helm.path("digest").asText(), v -> new TreeSet<>())
                .add("helm/eddi/values.yaml");
        assertTrue(references.values().stream().anyMatch(files -> files.stream().anyMatch(f -> f.startsWith("k8s/"))),
                "the Kustomize Keycloak overlay must be part of the sweep: " + references);
        assertEquals(1, references.size(), "Keycloak is pinned to more than one reference: " + references);
        String reference = references.firstKey();
        assertTrue(KEYCLOAK_PINNED.matcher(reference).matches(), "Keycloak is referenced as `" + reference + "` in "
                + references.get(reference) + " — pin a full MAJOR.MINOR.PATCH tag AND its @sha256 digest");
        assertAtLeast("Keycloak", reference, KEYCLOAK_FLOOR);
    }

    /**
     * Grafana and Open WebUI are started next to EDDI by the shipped compose files
     * and the Kustomize overlay. They had drifted (two Grafana versions) and stood
     * still while their own fixes moved on, so they are held like the others: one
     * full patch version with its digest.
     */
    @Test
    @DisplayName("Grafana and Open WebUI are one full patch version each, pinned by digest")
    void companionImagesArePinnedOnceByDigest() throws IOException {
        for (Pattern image : List.of(GRAFANA_IMAGE, OPEN_WEBUI_IMAGE)) {
            TreeMap<String, TreeSet<String>> references = collect(image, false);
            assertEquals(1, references.size(), image + " must be pinned to exactly one reference: " + references);
            assertTrue(COMPANION_PINNED.matcher(references.firstKey()).matches(),
                    "`" + references.firstKey() + "` in " + references.firstEntry().getValue()
                            + " — pin a full MAJOR.MINOR.PATCH tag AND its @sha256 digest");
        }
    }

    @Test
    @DisplayName("a weekly workflow reports newer Keycloak releases, with the least rights and no secret")
    void keycloakReleasesAreWatched() throws IOException {
        Path file = Path.of(".github", "workflows", "keycloak-release-check.yml");
        String text = read(file);
        JsonNode workflow = YAML.readTree(text);
        assertEquals("{\"contents\":\"read\"}", workflow.path("permissions").toString(), "workflow permissions");
        JsonNode job = workflow.path("jobs").path("check-keycloak-release");
        assertEquals("{\"contents\":\"read\",\"issues\":\"write\"}", job.path("permissions").toString(), "job permissions");
        assertFalse(text.contains("secrets."), "the check needs no secret");
        Matcher uses = Pattern.compile("uses: *(\\S+)").matcher(text);
        while (uses.find()) {
            assertTrue(uses.group(1).matches("[\\w./-]+@[0-9a-f]{40}"), uses.group(1) + " must be pinned to a commit");
        }
        assertTrue(text.contains("cron:"), "the check must run on a schedule");
        assertTrue(text.contains("--json title,body"), "the issue text names the pinned version, so it is compared as well as the title");
        assertTrue(withoutComments(read(Path.of("docker-compose.auth.yml"))).lines()
                .anyMatch(line -> line.matches(".*image: *quay\\.io/keycloak/keycloak:[0-9.]*@sha256:.*")),
                "the workflow reads the pinned version from docker-compose.auth.yml in this form");
    }

    private static int versionPart(String what, String reference, String part) {
        try {
            return Integer.parseInt(part);
        } catch (NumberFormatException e) {
            return fail(what + " has a version part that is not a usable number, `" + part + "`, in " + reference
                    + " — pin a MAJOR.MINOR.PATCH release tag", e);
        }
    }

    private static void assertAtLeast(String what, String reference, List<Integer> floor) {
        Matcher version = PATCH_VERSION.matcher(reference);
        assertTrue(version.lookingAt(), what + " has no version: " + reference);
        List<Integer> actual = Arrays.stream(version.group().split("\\.")).map(part -> versionPart(what, reference, part)).toList();
        for (int i = 0; i < floor.size(); i++) {
            int order = Integer.compare(actual.get(i), floor.get(i));
            assertTrue(order >= 0, what + " " + version.group() + " is older than the required " + floor);
            if (order > 0) {
                return;
            }
        }
    }

    /**
     * C10: the NATS image of cluster mode floated on {@code nats:2.11-alpine} in
     * the chart, the Kustomize component and the compose files. It is pinned like
     * the other third-party images — one full patch version — and, as the
     * coordination backbone of every replica, by digest as well, so a re-tagged
     * image cannot change under a deployment.
     */
    @Test
    @DisplayName("NATS is one full patch version, pinned by digest, on every delivery path")
    void natsIsPinnedOnceByDigest() throws IOException {
        TreeMap<String, TreeSet<String>> references = collect(NATS_IMAGE, false);
        JsonNode helm = helmValues().path("nats").path("image");
        assertEquals("nats", helm.path("repository").asText(), "helm nats.image.repository");
        references.computeIfAbsent(helm.path("tag").asText() + "@" + helm.path("digest").asText(), v -> new TreeSet<>())
                .add("helm/eddi/values.yaml");
        assertTrue(references.values().stream().anyMatch(files -> files.stream().anyMatch(f -> f.startsWith("k8s/"))),
                "the Kustomize NATS component must be part of the sweep: " + references);
        assertEquals(1, references.size(), "NATS is pinned to more than one reference: " + references);
        String reference = references.firstKey();
        Matcher pinned = NATS_PINNED.matcher(reference);
        assertTrue(pinned.matches(), "NATS is referenced as `" + reference + "` in " + references.get(reference)
                + " — pin a full MAJOR.MINOR.PATCH tag AND its @sha256 digest");
    }

    @Test
    @DisplayName("the NATS pin check sees a malformed suffix instead of accepting the valid prefix")
    void natsReferenceIsCheckedWhole() {
        String digest = "0".repeat(64);
        Matcher valid = NATS_IMAGE.matcher("    image: nats:2.11.17-alpine@sha256:" + digest + "\n");
        assertTrue(valid.find());
        assertTrue(NATS_PINNED.matcher(valid.group(1)).matches(), valid.group(1));

        Matcher malformed = NATS_IMAGE.matcher("    image: \"nats:2.11.17-alpine@sha256:" + digest + "oops\"\n");
        assertTrue(malformed.find());
        assertEquals("2.11.17-alpine@sha256:" + digest + "oops", malformed.group(1));
        assertFalse(NATS_PINNED.matcher(malformed.group(1)).matches(), "a malformed suffix must fail the pin check");

        assertFalse(NATS_IMAGE.matcher("url: nats://eddi-nats:4222").find(), "a nats:// URL is not an image");
    }

    @Test
    @DisplayName("an upgrade never runs a second EDDI JVM next to the first")
    void eddiIsRecreatedNotSurged() throws IOException {
        // Cluster stack (chart 2.7.0): the value is empty by default and the chart
        // picks per
        // messaging type — Recreate for in-memory (one JVM against the database at a
        // time),
        // RollingUpdate for nats, where the replicas coordinate through NATS.
        // RollingUpdate
        // with in-memory messaging is refused at render time.
        JsonNode strategy = helmValues().path("eddi").path("updateStrategy");
        assertTrue(strategy.isMissingNode() || strategy.asText().isEmpty() || "Recreate".equals(strategy.path("type").asText()),
                "helm eddi.updateStrategy must default to Recreate for in-memory messaging (empty picks per messaging "
                        + "type): a RollingUpdate surge pod is a second EDDI JVM against the same database for the "
                        + "length of every rollout, but was " + strategy);
        String helpers = read(Path.of("helm", "eddi", "templates", "_helpers.tpl"));
        assertTrue(helpers.contains("else if eq (include \"eddi.messagingType\" .) \"nats\" }}RollingUpdate{{ else }}Recreate{{ end }}"),
                "an empty or absent eddi.updateStrategy must resolve to Recreate unless the chart runs in cluster mode — "
                        + "`helm upgrade --reuse-values` from chart 2.4.0 or older carries no updateStrategy, and "
                        + "`strategy: null` is a 25% RollingUpdate to Kubernetes");
        String template = read(Path.of("helm", "eddi", "templates", "deployment.yaml"));
        assertTrue(template.contains("type: {{ $strategy }}"),
                "the Helm Deployment must render the resolved strategy type, never a hard-coded one");
        assertTrue(template.contains("eddi.updateStrategy=RollingUpdate needs eddi.messagingType=nats"),
                "the Helm Deployment must refuse a RollingUpdate with in-memory messaging");

        for (Path manifest : List.of(Path.of("k8s", "base", "eddi-deployment.yaml"), Path.of("k8s", "quickstart.yaml"))) {
            JsonNode deployment = null;
            for (JsonNode document : YAML.readValues(YAML.createParser(manifest.toFile()), JsonNode.class).readAll()) {
                if ("Deployment".equals(document.path("kind").asText()) && "eddi".equals(document.path("metadata").path("name").asText())) {
                    deployment = document;
                }
            }
            assertTrue(deployment != null, manifest + " has no `eddi` Deployment");
            assertEquals("Recreate", deployment.path("spec").path("strategy").path("type").asText(),
                    manifest + ": the eddi Deployment must use the Recreate strategy");
        }
    }

    private static void assertSinglePatchVersion(String what, TreeMap<String, TreeSet<String>> versions) {
        assertFalse(versions.isEmpty(), "no " + what + " image reference found — the sweep would be vacuous");
        assertEquals(1, versions.size(), what + " is pinned to more than one version: " + versions
                + ". Users, the Helm chart, the Kustomize manifests and the release gates have to run the same one.");
        String version = versions.firstKey();
        assertTrue(PATCH_VERSION.matcher(version).matches(), what + " is pinned to `" + version + "` in "
                + versions.get(version) + " — a floating tag that moves under a deployment without a diff. Pin a full "
                + "MAJOR.MINOR.PATCH release.");
    }

    /**
     * Every image reference in the compose files (root and {@code ui/*}), the
     * Kustomize manifests and, when {@code includeWorkflows}, the workflows —
     * comments excluded, since they describe history.
     */
    private static TreeMap<String, TreeSet<String>> collect(Pattern image, boolean includeWorkflows) throws IOException {
        List<Path> sources = new ArrayList<>();
        sources.addAll(list(Path.of(""), 1, "docker-compose", ".yml"));
        sources.addAll(list(Path.of("ui"), 2, "docker-compose", ".yml"));
        sources.addAll(list(Path.of("k8s"), 10, "", ".yaml"));
        if (includeWorkflows) {
            sources.addAll(list(Path.of(".github", "workflows"), 1, "", ".yml"));
        }
        TreeMap<String, TreeSet<String>> versions = new TreeMap<>();
        for (Path file : sources) {
            Matcher matcher = image.matcher(withoutComments(read(file)));
            while (matcher.find()) {
                versions.computeIfAbsent(matcher.group(1), v -> new TreeSet<>()).add(file.toString().replace('\\', '/'));
            }
        }
        return versions;
    }

    private static List<Path> list(Path root, int depth, String prefix, String suffix) throws IOException {
        try (Stream<Path> files = Files.walk(root, depth)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("node_modules"))
                    .filter(p -> p.getFileName().toString().startsWith(prefix) && p.getFileName().toString().endsWith(suffix))
                    .sorted()
                    .toList();
        }
    }

    private static String withoutComments(String yaml) {
        StringBuilder out = new StringBuilder();
        for (String line : yaml.split("\n", -1)) {
            out.append(line.strip().startsWith("#") ? "" : line).append('\n');
        }
        return out.toString();
    }

    private static JsonNode helmValues() throws IOException {
        return YAML.readTree(Path.of("helm", "eddi", "values.yaml").toFile());
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
