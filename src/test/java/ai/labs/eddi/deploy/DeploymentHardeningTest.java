/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the deployment, installer and CI hardening of the 2026-11 security
 * review. The files are not executed by the unit run, so the checks are on
 * their text: each one fails if the weaker construct comes back.
 */
class DeploymentHardeningTest {

    private static final YAMLMapper YAML = new YAMLMapper();

    /**
     * The NetworkPolicy called {@code name} among the documents of {@code file}.
     */
    private static JsonNode networkPolicy(String file, String name) throws IOException {
        try (MappingIterator<JsonNode> documents = YAML.readerFor(JsonNode.class).readValues(read(file))) {
            while (documents.hasNext()) {
                JsonNode document = documents.next();
                if ("NetworkPolicy".equals(document.path("kind").asText()) && name.equals(document.path("metadata").path("name").asText())) {
                    return document;
                }
            }
        }
        throw new AssertionError("no NetworkPolicy " + name + " in " + file);
    }

    /**
     * The EDDI server pod selector, compared as a whole tree: an added
     * {@code matchExpressions} that excludes the server fails, a different key
     * order does not.
     */
    private static final String SERVER_POD_SELECTOR = "{\"matchLabels\":{\"app.kubernetes.io/name\":\"eddi\",\"app.kubernetes.io/component\":\"server\"}}";

    private static JsonNode tree(String yamlOrJson) throws IOException {
        return YAML.readTree(yamlOrJson);
    }

    private static void assertIsolatesTheEddiPod(JsonNode policy, String where) throws IOException {
        JsonNode spec = policy.path("spec");
        assertEquals(tree(SERVER_POD_SELECTOR), spec.path("podSelector"), where + ": must select the EDDI server pod, and only by its labels");
        assertEquals("[\"Ingress\"]", spec.path("policyTypes").toString(), where + ": ingress only");
        assertEquals(1, spec.path("ingress").size(), where + ": exactly one ingress rule");
        JsonNode rule = spec.path("ingress").get(0);
        assertEquals("[{\"podSelector\":{}}]", rule.path("from").toString(),
                where + ": the only peer is a bare podSelector, i.e. the policy's own namespace");
        assertEquals("[{\"protocol\":\"TCP\",\"port\":7070}]", rule.path("ports").toString(), where + ": TCP 7070 only");
    }

    /**
     * Fails unless {@code entry} is an active item of the {@code resources} list of
     * the kustomization (or component) in {@code file}. Parsed, not searched: a
     * commented-out {@code # - entry} line is text, not a resource.
     */
    private static void assertKustomizeResource(String file, String entry) throws IOException {
        JsonNode resources = YAML.readTree(read(file)).path("resources");
        assertTrue(resources.isArray(), file + ": no resources list");
        for (JsonNode resource : resources) {
            if (entry.equals(resource.asText())) {
                return;
            }
        }
        throw new AssertionError(file + ": " + entry + " is not an active resources entry: " + resources);
    }

    private static String read(String file) throws IOException {
        return Files.readString(Path.of(file), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /**
     * Both markers must exist, and {@code first} must come before {@code second}: a
     * missing marker is a failure, never a pass.
     */
    private static void assertBefore(String text, String first, String second, String message) {
        int firstAt = text.indexOf(first);
        int secondAt = text.indexOf(second);
        assertTrue(firstAt >= 0, "missing marker: " + first);
        assertTrue(secondAt >= 0, "missing marker: " + second);
        assertTrue(firstAt < secondAt, message);
    }

    /** The text between {@code from} and the first {@code to} after it. */
    private static String between(String text, String from, String to) {
        int start = text.indexOf(from);
        assertTrue(start >= 0, "missing marker: " + from);
        int end = text.indexOf(to, start + from.length());
        assertTrue(end > start, "missing end marker: " + to);
        return text.substring(start, end);
    }

    @Nested
    @DisplayName("Kubernetes")
    class Kubernetes {

        @Test
        @DisplayName("the unauthenticated base and quickstart isolate the EDDI pod to its own namespace")
        void eddiPodHasAnIngressPolicy() throws IOException {
            assertIsolatesTheEddiPod(networkPolicy("k8s/base/eddi-networkpolicy.yaml", "eddi-ingress"), "k8s/base");
            assertKustomizeResource("k8s/base/kustomization.yaml", "eddi-networkpolicy.yaml");

            String quickstart = read("k8s/quickstart.yaml");
            assertIsolatesTheEddiPod(networkPolicy("k8s/quickstart.yaml", "eddi-ingress"), "k8s/quickstart.yaml");
            assertTrue(quickstart.contains("enforces NetworkPolicy"), "the quickstart must say the policy needs an enforcing CNI");
        }

        @Test
        @DisplayName("the ingress component admits its controller and says that TLS is required with OIDC")
        void ingressComponentKeepsTheControllerReachable() throws IOException {
            assertKustomizeResource("k8s/overlays/ingress/kustomization.yaml", "ingress-networkpolicy.yaml");
            JsonNode spec = networkPolicy("k8s/overlays/ingress/ingress-networkpolicy.yaml", "eddi-ingress-controller").path("spec");
            assertEquals(tree(SERVER_POD_SELECTOR), spec.path("podSelector"), "must admit the controller to the EDDI server pod");
            assertEquals("[\"Ingress\"]", spec.path("policyTypes").toString(), "ingress only");
            assertEquals(1, spec.path("ingress").size(), "exactly one ingress rule");
            // Peer and port on the SAME rule: the controller namespace, selected by the
            // unforgeable kubernetes.io/metadata.name label, reaches TCP 7070 and nothing
            // else.
            JsonNode rule = spec.path("ingress").get(0);
            assertEquals(tree("[{namespaceSelector: {matchLabels: {kubernetes.io/metadata.name: ingress-nginx}},"
                    + " podSelector: {matchLabels: {app.kubernetes.io/name: ingress-nginx}}}]"), rule.path("from"),
                    "the controller is selected by the unforgeable namespace label");
            assertEquals(tree("[{protocol: TCP, port: 7070}]"), rule.path("ports"), "the controller reaches TCP 7070 only");
            assertTrue(read("k8s/overlays/ingress/ingress.yaml").contains("Required once OIDC is on"));
        }

        @Test
        @DisplayName("the production component turns SSRF protection on with the Platform Operator self-call allowed")
        void productionComponentEnablesSsrfProtection() throws IOException {
            JsonNode component = YAML.readTree(read("k8s/overlays/production/kustomization.yaml"));
            JsonNode configPatch = null;
            for (JsonNode patch : component.path("patches")) {
                if ("ConfigMap".equals(patch.path("target").path("kind").asText())
                        && "eddi-config".equals(patch.path("target").path("name").asText())) {
                    assertTrue(configPatch == null, "one eddi-config patch, so no later one can undo it");
                    configPatch = patch;
                }
            }
            assertTrue(configPatch != null, "no patch targets the eddi-config ConfigMap");
            // Each value is read from the operation that writes that key, so an unrelated
            // `value: "true"` elsewhere cannot stand in for it.
            JsonNode enabled = null;
            JsonNode allowed = null;
            for (JsonNode op : YAML.readTree(configPatch.path("patch").asText())) {
                String path = op.path("path").asText();
                if (path.equals("/data/EDDI_SECURITY_SSRF_PROTECTION_ENABLED")) {
                    assertTrue(enabled == null, "EDDI_SECURITY_SSRF_PROTECTION_ENABLED is written twice");
                    enabled = op;
                } else if (path.equals("/data/EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS")) {
                    assertTrue(allowed == null, "EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS is written twice");
                    allowed = op;
                }
            }
            assertTrue(enabled != null && allowed != null, "both SSRF keys must be patched: " + configPatch);
            assertEquals("add", enabled.path("op").asText());
            assertTrue(enabled.path("value").isTextual() && enabled.path("value").asText().equals("true"),
                    "a ConfigMap value is a string, and it must be \"true\": " + enabled);
            assertEquals("add", allowed.path("op").asText());
            assertEquals("127.0.0.1:7070,localhost:7070", allowed.path("value").asText(),
                    "the Platform Operator's and the reference agent's self-calls: " + allowed);
        }

        @Test
        @DisplayName("the secret helpers print the vault key only when the operator opts in")
        void vaultKeyIsNotPrintedToAPipe() throws IOException {
            String sh = read("k8s/create-secrets.sh");
            String box = between(sh, "# The key is printed only on request", "Next steps:");
            int optIn = box.indexOf("if [[ \"$SHOW_KEY\" == \"true\" ]]; then");
            assertTrue(optIn > 0, "the key box must be guarded by an explicit opt-in");
            assertFalse(box.contains("[[ -t 1 ]]"), "a terminal test cannot tell a log from a screen (tee, script, ptys)");
            assertTrue(box.indexOf("${VAULT_KEY}") > optIn, "the key may only appear inside the opt-in branch");
            assertTrue(box.contains("NOT printed"));

            String ps = read("k8s/create-secrets.ps1");
            assertTrue(ps.contains("[switch]$ShowKey"));
            assertFalse(ps.contains("IsOutputRedirected"), "`*>` and `6>` leave that false while the key is logged");
            int guard = ps.indexOf("if (-not $ShowKey) {");
            assertTrue(guard > 0, "the PowerShell twin needs the same opt-in");
            assertTrue(ps.lastIndexOf("$VaultKey\"") > guard, "the key may only be written in the opt-in branch");
            assertTrue(ps.contains("[Convert]::FromBase64String"), "base64 -d does not exist on a Windows host");
            assertFalse(ps.substring(guard, guard + 1200).contains("| base64 -d"));
        }
    }

    @Nested
    @DisplayName("Helm")
    class Helm {

        @Test
        @DisplayName("SSRF protection is rendered, follows the install and keeps the operator's self-call")
        void chartRendersSsrfProtection() throws IOException {
            String configmap = read("helm/eddi/templates/configmap.yaml");
            assertTrue(configmap.contains("EDDI_SECURITY_SSRF_PROTECTION_ENABLED"));
            assertTrue(configmap.contains("EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS"));
            assertTrue(configmap.contains("or .Values.eddi.oidc.enabled .Values.ingress.enabled"),
                    "empty must follow OIDC or an Ingress");
            assertTrue(configmap.contains("kindIs \"bool\" $ssrf.enabled"), "an explicit false must survive");
            // Checked by kind: `default ""` maps a numeric 0 or an empty map to "", i.e.
            // to "follow the install", so the old check let both through (ci.yml asserts
            // the refusal by rendering).
            assertTrue(configmap.contains("{{- if kindIs \"string\" $ssrf.enabled }}"), "only a string may be compared as text");
            assertFalse(configmap.contains("(toString (default \"\" $ssrf.enabled))) (list"),
                    "the validity check must not run the value through default first");
            // helm upgrade --reuse-values from a chart without the block: the self-call
            // hosts are the template's own default (ci.yml renders both cases).
            assertTrue(configmap.contains("{{- $ssrfHosts := list \"127.0.0.1:7070\" \"localhost:7070\" }}"),
                    "an absent allowedHosts must keep the self-call hosts");
            assertTrue(configmap.contains("{{- if hasKey $ssrf \"allowedHosts\" }}"), "an explicit [] must stay empty");

            String values = read("helm/eddi/values.yaml");
            assertTrue(values.contains("ssrfProtection:"));
            assertTrue(values.contains("- \"127.0.0.1:7070\""), "the Platform Operator's self-call");
        }

        @Test
        @DisplayName("an OIDC-enabled Ingress without TLS fails the render unless acknowledged")
        void oidcIngressNeedsTls() throws IOException {
            String configmap = read("helm/eddi/templates/configmap.yaml");
            assertTrue(configmap.contains(
                    "{{- if and .Values.ingress.enabled .Values.eddi.oidc.enabled (not .Values.ingress.tls) (not .Values.ingress.allowPlainHttp) }}"));
            assertTrue(configmap.contains("over plain HTTP"));
            // A non-empty string is truthy in a Go template: "false" must not switch the
            // refusal off.
            String strict = "{{- if and (not (kindIs \"invalid\" .Values.ingress.allowPlainHttp)) (not (kindIs \"bool\" .Values.ingress.allowPlainHttp)) }}";
            int typeCheck = configmap.indexOf(strict);
            assertTrue(typeCheck > 0, "allowPlainHttp must be rejected unless it is a real boolean");
            assertTrue(typeCheck < configmap.indexOf("(not .Values.ingress.allowPlainHttp) }}"),
                    "the type check must come before the guard it protects");
            assertTrue(configmap.contains("eddi.security.ssrfProtection.enabled must be true, false or empty"),
                    "a string such as \"no\" must not silently pick a side");
            assertTrue(read("helm/eddi/values.yaml").contains("allowPlainHttp: false"), "the acknowledgement defaults to off");
        }
    }

    @Nested
    @DisplayName("Installers")
    class Installers {

        @Test
        @DisplayName("eddi update checks every file against the release checksums before moving any into place")
        void bashUpdateVerifiesDownloads() throws IOException {
            String sh = read("install.sh");
            String update = between(sh, "    # Same checks as a fresh install:", "    # An install from before docker-compose.postgres-only.yml");
            assertTrue(update.contains("_load_release_checksums"));
            assertTrue(update.contains("_verify_download \"$local_name\" \"$tmp_file\""));
            int verify = update.indexOf("_verify_download");
            int move = update.indexOf("_replace_or_roll_back \"$s\"");
            assertTrue(verify > 0 && move > verify, "nothing is moved into place before every file passed");
            assertFalse(update.contains("mv -f \"$tmp_file\" \"$f\""), "the unverified in-place move is gone");

            // Both groups are verified before either is replaced.
            String assets = between(sh, "Fetching monitoring assets...", "Pulling images...");
            assertTrue(assets.contains("_verify_download \"$asset\" \"$tmp_asset\""));
            int assetCheck = assets.indexOf("_verify_download \"$asset\"");
            assertTrue(assetCheck > 0 && assetCheck < assets.indexOf("_replace_or_roll_back \"$s\""),
                    "compose files may only be replaced after the monitoring assets were verified too");
            assertBefore(assets, "_replace_or_roll_back \"$s\"", "_set_kv EDDI_VERSION",
                    "the recorded tag may only change after the files are in place");
            assertBefore(assets, "_replace_or_roll_back \"$s\"", "_set_kv EDDI_BRANCH \"$EDDI_BRANCH\"",
                    "the recorded ref may only change after the files are in place");
            String beforeFiles = sh.substring(sh.indexOf("  update)\n"), sh.indexOf("    # Same checks as a fresh install:"));
            assertFalse(beforeFiles.contains("_set_kv EDDI_VERSION \"$NEW_VERSION\""), "persisted before verification");
            assertFalse(beforeFiles.contains("_set_kv EDDI_BRANCH \"$EDDI_BRANCH\""), "persisted before verification");
        }

        @Test
        @DisplayName("an install pinned to a release refuses to fall back to main when the release lookup fails")
        void bashUpdateDoesNotFallBackToMainForAPinnedInstall() throws IOException {
            String sh = read("install.sh");
            String fallback = between(sh, "# An install that tracks releases must not slide onto `main`", "EDDI_BRANCH_SOURCE=\"fallback-main\"");
            assertTrue(fallback.contains("\"$EDDI_BRANCH_SOURCE\" == \"version\""));
            assertTrue(fallback.contains("_is_release_tag \"$EDDI_BRANCH\""));
            assertTrue(fallback.contains("exit 1"));
            assertBefore(fallback, "exit 1", "EDDI_BRANCH=\"main\"", "the refusal comes before the fallback");
        }

        @Test
        @DisplayName("a file that cannot be downloaded refuses the whole update on both platforms")
        void everyUpdateFileIsRequired() throws IOException {
            String sh = read("install.sh");
            String update = between(sh, "    # Same checks as a fresh install:", "Pulling images...");
            assertFalse(update.contains("keeping existing file"), "keeping an old file while recording the new version");
            assertTrue(update.contains("could not be downloaded from ${EDDI_BRANCH}. Nothing was changed"));
            assertTrue(sh.contains("eddi update --eddi-version=<version>"), "the hint must use the flag the parser reads");
            assertFalse(sh.contains("eddi update <version>"));
            String ps = read("install.ps1");
            String helper = between(ps, "$fetchMain = @'", "'@\n    $fetchFunctions");
            assertFalse(helper.contains("keeping the existing file"));
            assertTrue(helper.contains("$missing += $rel"));
            // Rollback: originals are set aside and restored when a later move fails
            // (text-level
            // here; the behaviour was also run by hand against a locked file).
            assertTrue(helper.contains(".eddi-old") && helper.contains("Move-Item -LiteralPath $m[1] -Destination $m[0] -Force"),
                    "a failure after the first move must restore what was already replaced");
            assertBefore(helper, "Move-Item -LiteralPath $s[0] -Destination $s[1] -Force", "[Array]::Reverse($moved)",
                    "ordering: " + "Move-Item -LiteralPath $s[0] -Destination $s[1] -Force" + " must come before " + "[Array]::Reverse($moved)");
            assertTrue(ps.contains("set \"EDDI_BRANCH=main\" ^& eddi update"), "the printed cmd form must be quoted");
            assertFalse(ps.contains("run: set EDDI_BRANCH=main"));
            assertTrue(read("docs/security.md").contains("set \"EDDI_BRANCH=main\" & eddi update & set \"EDDI_BRANCH=\""));
            assertTrue(ps.contains(":trim_branch"), "a trailing space from `set X=main & eddi update` must not be rejected");
        }

        @Test
        @DisplayName("a signed release is refused, not used unverified, when no SHA-256 utility exists")
        void missingHashUtilityFailsClosedForSignedReleases() throws IOException {
            String sh = read("install.sh");
            String cli = between(sh, "_load_release_checksums() {", "local sums bundle");
            assertTrue(cli.contains("if _release_is_signed \"$EDDI_BRANCH\"; then"));
            assertBefore(cli, "exit 1", "downloaded files are not checksum-verified",
                    "ordering: " + "exit 1" + " must come before " + "downloaded files are not checksum-verified");
            String installer = between(sh, "if ! sha256_of /dev/null &>/dev/null; then", "local sums\n");
            assertTrue(installer.contains("release_is_signed \"$EDDI_BRANCH\"") && installer.contains("fail \""));
        }

        @Test
        @DisplayName("the CLI's signed-release rule matches the installer's")
        void cliAndInstallerAgreeOnTheFirstSignedRelease() throws IOException {
            String sh = read("install.sh");
            long declarations = sh.lines().filter(l -> l.equals("FIRST_SIGNED_RELEASE=\"6.6.0\"")).count();
            assertEquals(2, declarations, "install.sh and the CLI it writes must name the same first signed release");
        }

        @Test
        @DisplayName("eddi.cmd delegates the update download to a verifying helper and refuses the main fallback")
        void windowsUpdateVerifiesDownloads() throws IOException {
            String ps = read("install.ps1");
            String cmd = between(ps, ":cmd_update", ":cmd_uninstall");
            assertFalse(cmd.contains("curl -fsSL"), "the update path must not download with plain curl");
            assertTrue(cmd.contains("eddi-fetch.ps1"));
            assertTrue(cmd.contains("goto update_refused"));
            // One call stages compose files and assets; the ref is recorded only after it
            // succeeded.
            assertTrue(cmd.contains("\"::monitoring::"), "the assets are read by the same helper call as the compose files");
            assertFalse(cmd.contains("-Assets"), "a second helper call would replace the compose files before the assets pass");
            assertBefore(cmd, "eddi-fetch.ps1\" -Ref", "if defined PERSIST_REF (", "the recorded ref may only change after the files are in place");
            assertBefore(cmd, "set \"PERSIST_REF=1\"", "if defined PERSIST_REF (",
                    "ordering: " + "set \"PERSIST_REF=1\"" + " must come before " + "if defined PERSIST_REF (");
            assertFalse(cmd.substring(0, cmd.indexOf("eddi-fetch.ps1\" -Ref")).contains("echo EDDI_BRANCH=!EDDI_BRANCH!"),
                    ".eddi-config must not be rewritten before the fetch");
            assertTrue(cmd.contains("if defined PINNED ("), "a release-pinned install must not fall back to main");
            assertBefore(cmd, "if defined PINNED (", "set \"EDDI_BRANCH=main\"\n",
                    "ordering: " + "if defined PINNED (" + " must come before " + "set \"EDDI_BRANCH=main\"\n");

            // The helper embeds the installer's own verification, so the two cannot drift.
            assertTrue(ps.contains("'Confirm-ReleaseChecksumsSignature', 'Initialize-ReleaseChecksums', 'Confirm-DownloadChecksum'"));
            assertTrue(ps.contains("$script:FirstSignedRelease = [version]\"6.6.0\""));

            // The helper never removes a directory recursively, and only after
            // verification.
            String helper = between(ps, "$fetchMain = @'", "'@\n    $fetchFunctions");
            assertFalse(helper.contains("-Recurse"), "a directory at an asset path may hold content");
            assertBefore(helper, "if ($missing.Count -gt 0) { throw", "Remove-Item -LiteralPath $s[1] -Force",
                    "an empty directory is removed only once every item passed");
        }

        @Test
        @DisplayName("a failed rollback is reported and keeps the backups, with its own exit code")
        void rollbackFailuresAreReportedSeparately() throws IOException {
            String ps = read("install.ps1");
            String helper = between(ps, "$fetchMain = @'", "'@\n    $fetchFunctions");
            assertFalse(helper.contains("-ErrorAction SilentlyContinue }\n            elseif"), "restore errors must not be swallowed");
            assertTrue(helper.contains("Move-Item -LiteralPath $m[1] -Destination $m[0] -Force -ErrorAction Stop"));
            // A new file the failed move never created is already rolled back; only one
            // that exists and cannot be removed is a rollback failure.
            assertTrue(helper.contains(
                    "elseif (-not $m[1] -and (Test-Path -LiteralPath $m[0])) { Remove-Item -LiteralPath $m[0] -Force -ErrorAction Stop }"));
            assertTrue(helper.contains("ROLLBACK FAILED") && helper.contains("the original is kept at"));
            assertTrue(helper.contains("$script:rollbackFailed = $true") && helper.contains("exit 4"));
            String cmd = between(ps, ":cmd_update", ":cmd_uninstall");
            assertTrue(cmd.contains("if \"!errorlevel!\"==\"4\" goto update_rollback_failed"));
            assertTrue(cmd.contains(":update_rollback_failed") && cmd.contains("COULD NOT BE ROLLED BACK"));
        }

        @Test
        @DisplayName("an existing sensitive file is protected before it is emptied, and the cluster dashboard is a monitoring asset")
        void sensitiveFileIsNotEmptiedBeforeProtection() throws IOException {
            String ps = read("install.ps1");
            String initialise = between(ps, "function Initialize-SensitiveFile", "# Owner-only access to a file holding secrets.");
            int existing = initialise.indexOf("Test-Path -LiteralPath $SecurePath -PathType Leaf");
            assertTrue(existing > 0 && existing < initialise.indexOf("& install -m 600"), "the re-run branch comes first");
            String rerun = initialise.substring(existing, initialise.indexOf("return", existing));
            assertBefore(rerun, "Protect-SensitiveFile $SecurePath", "WriteAllBytes",
                    "protect first, empty second: a failed ACL change must leave the old content");
        }

        @Test
        @DisplayName("the required monitoring assets are read from the selected ref's compose file, not from a fixed list")
        void monitoringAssetsComeFromTheSelectedComposeFile() throws IOException {
            // No static list is left in either installer, or in the generated wrapper.
            String sh = read("install.sh");
            String ps = read("install.ps1");
            assertFalse(sh.contains("\"docs/monitoring/eddi-grafana-dashboard.json\""),
                    "a fixed list would require a file an older release does not have");
            assertFalse(ps.contains("$script:MonitoringFiles"));
            assertFalse(ps.contains("$monAssets"));
            assertTrue(sh.contains("done < <(monitoring_assets \"$EDDI_DIR/docker-compose.monitoring.yml\")"));
            assertTrue(sh.contains("done < <(_monitoring_assets \"$asset_source\")"), "the update reader is the same function");
            assertTrue(ps.contains("function Get-MonitoringAssets"));
            assertTrue(ps.contains("'Get-MonitoringAssets')"), "eddi-fetch.ps1 must embed the same reader");
            assertTrue(ps.contains("\"::monitoring::!MON_DIR!\""));
            // The reader's pattern, applied to the real compose file, yields every file
            // mount
            // (the cluster dashboard included) and nothing else; applied to an older
            // release's
            // compose text it does not yield a dashboard that release does not mount.
            Pattern mount = Pattern.compile("\\./(docs/monitoring/[A-Za-z0-9._/-]+\\.(?:json|ya?ml))");
            assertTrue(sh.contains("[A-Za-z0-9._/-]+\\.(json|ya?ml)") && ps.contains("[A-Za-z0-9._/-]+\\.(?:json|ya?ml)"));
            Set<String> current = new TreeSet<>();
            Matcher matcher = mount.matcher(read("docker-compose.monitoring.yml"));
            while (matcher.find()) {
                current.add(matcher.group(1));
            }
            assertTrue(current.contains("docs/monitoring/eddi-cluster-dashboard.json"));
            assertTrue(current.contains("docs/monitoring/prometheus.yml"));
            assertFalse(current.stream().anyMatch(path -> path.endsWith("datasources") || path.endsWith("dashboards")),
                    "directory mounts are not downloaded");
            Set<String> older = new TreeSet<>();
            matcher = mount.matcher(
                    "      - ./docs/monitoring/prometheus.yml:/etc/p.yml:ro\n      - ./docs/monitoring/grafana-provisioning/datasources:/etc/ds:ro\n");
            while (matcher.find()) {
                older.add(matcher.group(1));
            }
            assertEquals(Set.of("docs/monitoring/prometheus.yml"), older);
            // Untrusted content: a path with .. or an absolute one is skipped.
            assertTrue(sh.contains("\"\"|*..*|/*) continue ;;"));
            assertTrue(ps.contains("-match '(^|/)\\.\\.(/|$)' -or $rel.StartsWith('/')"));
        }

        @Test
        @DisplayName("an update is refused while backups from a failed rollback exist, and a directory in the way goes first")
        void recoveryBackupsAreNeverOverwritten() throws IOException {
            String ps = read("install.ps1");
            String helper = between(ps, "$fetchMain = @'", "'@\n    $fetchFunctions");
            int guard = helper.indexOf("recovery backups present");
            assertTrue(guard > 0 && guard < helper.indexOf("$backup = \"$($s[1]).eddi-old\""),
                    "the check must run before any file is set aside");
            assertTrue(helper.contains("$script:backupBlocked = $true") && helper.contains("exit 5"));
            // An optional file the ref does not have (404) is never staged, but its
            // .eddi-old may be the only copy of the original: it must block too.
            assertBefore(helper, "$skipped += $target", "recovery backups present",
                    "a skipped optional file must be collected before the backup check");
            assertTrue(helper.contains("$blocking += @($skipped | Where-Object { Test-Path -LiteralPath \"$_.eddi-old\" }"),
                    "the backup check must cover skipped optional files");
            String cmd = between(ps, ":cmd_update", ":cmd_uninstall");
            assertTrue(cmd.contains("if \"!errorlevel!\"==\"5\" goto update_backup_present") && cmd.contains(":update_backup_present"));

            String sh = read("install.sh");
            String update = between(sh, "    # Every group passed. FIRST clear what is in the way", "    # Record the version and ref");
            assertBefore(update, "rmdir \"$t\"", "_replace_or_roll_back \"$s\"",
                    "an empty directory at an asset path is removed before the first replacement");
            assertFalse(update.contains("rm -rf"), "a directory with files in it must never be deleted by the update");
            String bashGuard = between(sh, "    # An earlier failed rollback, or an update killed", "    # Record the version and ref");
            assertBefore(bashGuard, "if [[ -e \"${t}.eddi-old\" ]]", "rmdir \"$t\"",
                    "the bash update must refuse leftover backups before it changes anything");
            // The PowerShell twin already removes (empty) directories before its first
            // Move-Item.
            assertBefore(helper, "Remove-Item -LiteralPath $s[1] -Force", "Move-Item -LiteralPath $s[1] -Destination $backup -Force",
                    "an empty directory is removed before the first Move-Item");
        }

        @Test
        @DisplayName("an update stages under its own name and cleans it up; there is no update lock to go stale")
        void updatesStagePerRun() throws IOException {
            String sh = read("install.sh");
            String update = between(sh, "  update)\n", "Pulling images...");
            assertTrue(update.contains("stage_ext=\".$$.tmp\"") && update.contains("tmp_file=\"${f}${stage_ext}\"")
                    && update.contains("tmp_asset=\"${target}${stage_ext}\""), "staged files carry this run's pid");
            assertFalse(update.contains("\"${f}.tmp\"") || update.contains("\"${target}.tmp\""), "a shared staging name is back");
            assertBefore(update, "trap _discard_staged EXIT", "_load_release_checksums",
                    "this run's staged files are removed however it ends, armed before the first download");
            // Concurrent updates are documented as unsupported (docs/security.md); a lock
            // that is half right is worse than none.
            assertFalse(update.contains(".eddi-update.lock"), "the update lock was removed on purpose");
            assertFalse(update.contains("INT TERM HUP"), "the interrupt rollback was removed on purpose");

            String ps = read("install.ps1");
            String helper = between(ps, "$fetchMain = @'", "'@\n    $fetchFunctions");
            assertTrue(helper.contains("$temporary = \"$target.$PID.download\""), "staged files carry this run's pid");
            assertFalse(helper.contains(".eddi-update.lock") || helper.contains("exit 6"), "the update lock was removed on purpose");
            assertTrue(read("docs/security.md").contains("Running two `eddi update`s at the same time is not supported."),
                    "the security docs must say concurrent updates are unsupported");
        }

        @Test
        @DisplayName("eddi-fetch.ps1 refuses a directory at a compose file's path before anything moves")
        void composePathDirectoryIsRefused() throws IOException {
            String ps = read("install.ps1");
            String helper = between(ps, "$fetchMain = @'", "'@\n    $fetchFunctions");
            assertBefore(helper, "is a directory where a compose file belongs", "Move-Item -LiteralPath $s[1] -Destination $backup -Force",
                    "the refusal comes before the first file is set aside");
            assertTrue(helper.contains("if (-not $s[3] -and (Test-Path -LiteralPath $s[1] -PathType Container)) {"),
                    "only compose files (not assets) are refused outright");
        }

        @Test
        @DisplayName("eddi-fetch.ps1 prints the error of every failure once, not only Write-Fail's")
        void fetchHelperPrintsTheUnderlyingError() throws IOException {
            String ps = read("install.ps1");
            String head = between(ps, "$fetchHead = @'", "'@");
            assertTrue(head.contains("function Write-Fail($msg) { throw $msg }"), "Write-Fail must not print as well");
            String helper = between(ps, "$fetchMain = @'", "'@\n    $fetchFunctions");
            String outerCatch = between(helper, "\n}\ncatch {", "\n}\nfinally {");
            assertTrue(outerCatch.contains("[Console]::Error.WriteLine($_.Exception.Message)"),
                    "a Move-Item or Remove-Item failure must reach the user");
        }

        @Test
        @DisplayName("every file under a mounted Grafana provisioning directory is in the fixed download table of all three readers")
        void provisioningDirectoryFilesAreInTheFixedTable() throws IOException {
            // A directory mount's files are not named in the compose text and
            // raw.githubusercontent.com
            // has no directory listing, so each reader carries a small fixed table. A file
            // added under a
            // mounted directory without a table entry would never be downloaded (Grafana
            // would start
            // without it), so this walks the real directories.
            String compose = read("docker-compose.monitoring.yml");
            Matcher mount = Pattern.compile("\\./(docs/monitoring/[A-Za-z0-9_/-]+):").matcher(compose);
            Set<String> directories = new TreeSet<>();
            while (mount.find()) {
                directories.add(mount.group(1));
            }
            assertFalse(directories.isEmpty(), "the monitoring compose file mounts provisioning directories");
            String sh = read("install.sh");
            String ps = read("install.ps1");
            for (String directory : directories) {
                Path onDisk = Path.of(directory);
                assertTrue(Files.isDirectory(onDisk), "mounted directory missing on disk: " + directory);
                try (Stream<Path> files = Files.walk(onDisk)) {
                    for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                        String relative = onDisk.relativize(file).toString().replace('\\', '/');
                        assertFalse(relative.contains("/"), "nested provisioning files need a table that walks subdirectories: " + file);
                        String entry = directory + ") echo \"?${dir}/" + relative + "\"";
                        assertEquals(2, sh.split(Pattern.quote(entry), -1).length - 1,
                                directory + "/" + relative + " must be in install.sh's installer table AND the generated CLI's");
                        assertTrue(ps.lines().anyMatch(line -> line.contains("'" + directory + "'") && line.contains("'" + relative + "'")),
                                directory + "/" + relative + " must be in Get-MonitoringAssets' table in install.ps1");
                    }
                }
            }
        }

        @Test
        @DisplayName("an optional provisioning file is skipped only on a confirmed HTTP 404, and a failed download never touches an existing file")
        void optionalFilesAreSkippedOnlyOnA404() throws IOException {
            String sh = read("install.sh");
            // Installer loop and the generated update loop each key off the status code.
            assertEquals(1, sh.split(Pattern.quote("elif [[ \"$mf_optional\" == \"true\" && \"$mf_code\" == \"404\" ]]; then"), -1).length - 1);
            assertEquals(1, sh.split(Pattern.quote("elif [[ \"$asset_optional\" == \"true\" && \"$asset_code\" == \"404\" ]]; then"), -1).length - 1);
            assertEquals(2, sh.split(Pattern.quote("curl -sSL -w '%{http_code}' -o"), -1).length - 1, "both loops must read the HTTP status");
            // Never "optional" alone: a network error, a timeout or a 5xx would skip the
            // file as well.
            assertFalse(sh.contains("elif [[ \"$mf_optional\" == \"true\" ]]; then"), "optional must also require the 404");
            assertFalse(sh.contains("elif [[ \"$asset_optional\" == \"true\" ]]; then"), "optional must also require the 404");
            // The installer downloads into a temp file and replaces the target only after
            // verification;
            // a failure must not delete what is installed.
            assertBefore(sh, "verify_download \"$mf\" \"$mf_tmp\"", "mv -f \"$mf_tmp\" \"$mf_target\"",
                    "the target is replaced only after the download was verified");
            assertFalse(sh.contains("rm -rf \"$mf_target\""), "a failed download must never delete an existing file or directory with content");

            String ps = read("install.ps1");
            assertTrue(ps.contains("if ($mfOptional -and $mfStatus -eq 404) {"), "install.ps1 must key off the 404 status");
            assertTrue(ps.contains("$mfStatus = [int]$_.Exception.Response.StatusCode"));
            assertFalse(ps.contains("$mfOptional -and $_.Exception.Message"), "an exception message is not a status");
            String helper = between(ps, "$fetchMain = @'", "'@\n    $fetchFunctions");
            assertTrue(helper.contains("if ($entryOptional -and $status -eq 404) {"), "eddi-fetch.ps1 must key off the 404 status");
            assertTrue(helper.contains("$status = [int]$_.Exception.Response.StatusCode"));
            assertFalse(helper.contains("if ($entryOptional) {"), "optional alone would skip a 5xx or a network error");
        }

        @Test
        @DisplayName("only the locally generated overlays (--local, GCP override) are kept instead of downloaded")
        void onlyLocallyGeneratedComposeFilesAreKept() throws IOException {
            String sh = read("install.sh");
            String update = between(sh, "    # Same checks as a fresh install:", "Pulling images...");
            assertTrue(update.contains("        docker-compose.local.yml|docker-compose.override.yml)\n          if [[ -s \"$f\" ]]; then"));
            assertEquals(1, update.split("generated locally, not a release file", -1).length - 1);
            assertBefore(update, "generated locally, not a release file", "curl -fsSL \"${download_url}\"",
                    "a kept file is never downloaded");
            String ps = read("install.ps1");
            assertTrue(ps.contains(
                    "if (-not $Assets -and ($rel -eq 'docker-compose.local.yml' -or $rel -eq 'docker-compose.override.yml') -and"));
        }

        @Test
        @DisplayName("install.ps1 stops when chmod 600 fails on a POSIX filesystem")
        void windowsInstallerChecksChmod() throws IOException {
            String ps = read("install.ps1");
            String protect = between(ps, "function Protect-SensitiveFile", "try {");
            assertTrue(protect.contains("& chmod 600 $SecurePath 2>$null") && protect.contains("$LASTEXITCODE -ne 0"));
            String initialise = between(ps, "function Initialize-SensitiveFile",
                    "[System.IO.File]::WriteAllBytes($SecurePath, [byte[]]@())\n    Protect-SensitiveFile");
            int chmod = initialise.indexOf("chmod 600");
            assertTrue(chmod >= 0, "missing marker: chmod 600");
            assertTrue(initialise.substring(chmod).contains("$LASTEXITCODE -ne 0"), "the chmod result must be checked");
        }

        @Test
        @DisplayName("install.ps1 sends admin passwords only to 127.0.0.1 and only after Docker names this project's container")
        void windowsCredentialsGoToTheVerifiedListener() throws IOException {
            String ps = read("install.ps1");
            assertTrue(ps.contains("function Test-ComposeServiceRunning"));
            assertTrue(ps.contains("label=com.docker.compose.project=$project"));
            assertTrue(ps.contains("--filter status=running"));
            assertFalse(ps.contains("$kcBase = \"http://localhost:"), "localhost can resolve to ::1");
            assertFalse(ps.contains("$gBase = \"http://localhost:"), "localhost can resolve to ::1");
            // The selected container's own binding must be the port on the 127.0.0.1 the
            // passwords go to; publish= (host or container port, by Docker version) is
            // not trusted (InstallerReleaseRefTest runs Test-LoopbackBinding itself).
            assertFalse(between(ps, "function Test-ComposeServiceRunning", "\n}\n").contains("--filter publish="));
            assertTrue(between(ps, "function Test-ComposeServiceRunning", "\n}\n")
                    .contains("Test-LoopbackBinding -PortLines @(cmd /c \"docker port $id 2>nul\") -Port $Port"));
            // No local credential request may go through a proxy (InstallerReleaseRefTest
            // runs Invoke-LocalRestMethod against a dead proxy).
            assertFalse(Pattern.compile("Invoke-RestMethod [^\n]*\\$(KcBase|kcBase|gBase|GrafanaBase|tokenUri)").matcher(ps).find(),
                    "a local Keycloak/Grafana request bypasses Invoke-LocalRestMethod");
            String connect = between(ps, "function Connect-KeycloakAdmin", "$tokenUri =");
            assertTrue(connect.contains("Test-ComposeServiceRunning \"keycloak\""));
            assertTrue(between(ps, "function Update-LegacyGrafanaLogin", "$legacyAuth").contains("Test-ComposeServiceRunning \"grafana\""));
            assertTrue(between(ps, "function Confirm-GrafanaLogin", "$up = $false").contains("Test-ComposeServiceRunning \"grafana\""));
        }

        @Test
        @DisplayName("no installer or provisioner selects a container with Docker's publish filter, which can match the container port")
        void hostPortIsReadFromTheBindings() throws IOException {
            // Keycloak is published 8180 -> 8080. Docker documents its publish filter as
            // matching the container-side port, so filtering by the host port reported
            // this project's own Keycloak as a port conflict. Comments may name the
            // filter; code may not.
            for (String file : new String[]{"install.sh", "install.ps1", "gcp/provision-vm.sh"}) {
                assertFalse(read(file).lines().map(String::trim).filter(line -> !line.startsWith("#"))
                        .anyMatch(line -> line.contains("publish=")), file + " filters containers by a published port");
            }
            assertTrue(between(read("install.sh"), "port_owned_by_project() {", "\n}\n").contains("docker port \"$id\""));
            assertTrue(between(read("install.ps1"), "function Test-PortOwnedByProject", "\n}\n")
                    .contains("Test-HostPortBinding -PortLines @(cmd /c \"docker port $id 2>nul\") -Port $Port"));
        }

        @Test
        @DisplayName("install.ps1 creates .env, .eddi-config and first-login.txt owner-only before writing them")
        void windowsSensitiveFilesAreCreatedRestricted() throws IOException {
            String ps = read("install.ps1");
            assertTrue(ps.contains("function Initialize-SensitiveFile"));
            assertTrue(ps.contains("& install -m 600 /dev/null $SecurePath"));
            assertTrue(ps.indexOf("Initialize-SensitiveFile $envPath") > 0);
            assertBefore(ps, "Initialize-SensitiveFile $envPath", "$envContent | Set-Content -Path $envPath",
                    "ordering: " + "Initialize-SensitiveFile $envPath" + " must come before " + "$envContent | Set-Content -Path $envPath");
            assertBefore(ps, "Initialize-SensitiveFile $configPath", "COMPOSE_FILES=$($ComposeFiles -join",
                    "ordering: " + "Initialize-SensitiveFile $configPath" + " must come before " + "COMPOSE_FILES=$($ComposeFiles -join");
            assertFalse(ps.contains("Set-Content -Path $secretsFile -Value $null"));

            // first-login.txt: positively, from its assignment on, the file is created
            // owner-only before ANY write names it, whatever cmdlet or operator writes.
            int assigned = ps.indexOf("$secretsFile = Join-Path");
            assertTrue(assigned > 0, "missing marker: $secretsFile = Join-Path");
            int initialised = ps.indexOf("Initialize-SensitiveFile $secretsFile", assigned);
            assertTrue(initialised > assigned, "first-login.txt must be created owner-only after it is named");
            Matcher use = Pattern.compile("\\$secretsFile\\b").matcher(ps);
            use.region(ps.indexOf('\n', assigned), ps.length());
            assertTrue(use.find(), "first-login.txt is never used");
            assertEquals(initialised + "Initialize-SensitiveFile ".length(), use.start(),
                    "the first use of $secretsFile after its assignment must be Initialize-SensitiveFile");
            Matcher write = Pattern
                    .compile(
                            "(Add-Content|Set-Content|Out-File|Write(All)?(Text|Lines|Bytes)|Append(All)?(Text|Lines))[^\n]*\\$secretsFile|>>?\\s*\\$secretsFile")
                    .matcher(ps);
            int writes = 0;
            while (write.find()) {
                writes++;
                assertTrue(write.start() > initialised, "first-login.txt written before it was made owner-only: " + write.group());
            }
            assertTrue(writes > 0, "no write to first-login.txt found; the matcher no longer sees install.ps1's writes");
        }
    }

    @Nested
    @DisplayName("GCP provisioner")
    class Gcp {

        @Test
        @DisplayName("the GCP provisioner refuses --https with --open-access, which would leave a VM nothing can reach")
        void httpsNeedsKeycloak() throws IOException {
            String gcp = read("gcp/provision-vm.sh");
            assertTrue(gcp.contains("if [[ \"$SETUP_HTTPS\" == \"true\" && \"$WITH_AUTH\" != \"true\" ]]; then"));
            assertBefore(gcp, "--https cannot be combined with --open-access", "case \"$COMMAND\" in",
                    "the combination must be refused before any command runs");
            assertBefore(gcp, "--https)                SETUP_HTTPS=\"true\"", "--https cannot be combined with --open-access",
                    "the check must run after every flag has been applied, so the order of the flags does not matter");
        }

        @Test
        @DisplayName("with --https no direct EDDI port is opened and EDDI stays on the loopback")
        void httpsLeavesNoPlainHttpPath() throws IOException {
            String sh = read("gcp/provision-vm.sh");
            String firewall = between(sh, "setup_firewall_rules() {", "# No rule for Keycloak");
            assertTrue(firewall.contains("if [[ \"$SETUP_HTTPS\" != \"true\" ]]; then"));
            assertBefore(firewall, "if [[ \"$SETUP_HTTPS\" != \"true\" ]]", "ensure_firewall_rule \"$FIREWALL_RULE_HTTP\"",
                    "ordering: " + "if [[ \"$SETUP_HTTPS\" != \"true\" ]]" + " must come before " + "ensure_firewall_rule \"$FIREWALL_RULE_HTTP\"");
            assertTrue(sh.contains("export EDDI_BIND=\"127.0.0.1\""));
            assertFalse(sh.contains("Direct HTTP (always available)"), "the banner must not advertise a plain-http URL");
            assertTrue(sh.contains("proxy_pass         http://127.0.0.1:__EDDI_PORT__;"));
        }

        @Test
        @DisplayName("the VM has no service account, and the version and branch are validated before reaching a root script")
        void vmHasNoServiceAccountAndValidatedInputs() throws IOException {
            String sh = read("gcp/provision-vm.sh");
            assertTrue(sh.contains("--no-service-account"));
            assertTrue(sh.contains("--no-scopes"));
            assertFalse(sh.contains("--scopes=\"default\""));
            int validation = sh.indexOf("if [[ ! \"$EDDI_VERSION\" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]*$ ]]; then");
            assertTrue(validation > 0, "--eddi-version needs install.sh's pattern");
            assertTrue(validation < sh.indexOf("case \"$COMMAND\" in\n  create)"), "validated before any command runs");
            assertTrue(sh.contains("valid_git_ref \"$EDDI_BRANCH\""));
        }

        @Test
        @DisplayName("the startup script checks install.sh against the release checksums before running it as root")
        void installShIsVerifiedBeforeItRuns() throws IOException {
            String sh = read("gcp/provision-vm.sh");
            assertFalse(sh.contains("| bash -s -- ${p_flags}"), "piping the download straight into bash skips the check");
            String block = between(sh, "INSTALL_DIR=", "trap - EXIT");
            assertTrue(block.contains("SHA256SUMS"));
            assertBefore(block, "ACTUAL_SHA", "bash \"\\${INSTALL_SH}\"",
                    "ordering: " + "ACTUAL_SHA" + " must come before " + "bash \"\\${INSTALL_SH}\"");
            // The temporary directory goes however the script ends.
            assertBefore(block, "trap 'rm -rf \"\\${INSTALL_DIR}\"' EXIT", "curl -fsSL", "cleanup armed before the first download");
            // Fail closed: a missing or unlisted checksum stops the script unless the
            // operator
            // opted in when provisioning.
            String unverified = between(block, "_unverified_installer() {", "\n}\n");
            assertBefore(unverified, "if [[ \"\\${ALLOW_UNVERIFIED_INSTALLER}\" == \"true\" ]]; then", "exit 1", "opt-in or stop");
            assertTrue(block.contains("_unverified_installer \"install.sh is not listed in the SHA256SUMS"), "an unlisted install.sh");
            assertTrue(block.contains("_unverified_installer \"release \\${EDDI_BRANCH} has no downloadable SHA256SUMS\""),
                    "a missing SHA256SUMS");
            assertFalse(block.contains("not verified.\" >&2\n"), "the old warn-and-run path is back");
            assertTrue(sh.contains("if [[ \"${EDDI_ALLOW_UNVERIFIED_INSTALLER:-}\" == \"true\" ]]; then p_allow_unverified=\"true\"; fi"));
            assertTrue(read(".github/workflows/ci.yml").contains("'docs/monitoring' 'install.sh'"),
                    "the release job must list install.sh in SHA256SUMS");
        }

        @Test
        @DisplayName("the public nginx site goes live only after the Keycloak client was restricted")
        void publicSiteWaitsForTheClientUpdate() throws IOException {
            String sh = read("gcp/provision-vm.sh");
            String enableSite = "ln -sf /etc/nginx/sites-available/eddi /etc/nginx/sites-enabled/eddi\n  if !";
            assertTrue(sh.indexOf(enableSite) > 0, "the public site must be enabled in the HTTPS step");
            assertBefore(sh, "KC_CLIENT_RESTRICTED=true", enableSite, "the client update must come before the site is enabled");
            String gate = "if [[ \"\\${KC_CLIENT_RESTRICTED}\" != \"true\" ]]; then";
            assertBefore(sh, gate, enableSite, "an unrestricted client stops the run before the site is enabled");
            assertTrue(between(sh, gate, "\n  fi\n").contains("exit 1"), "an unrestricted client must stop the run");
            assertFalse(
                    sh.substring(0, sh.indexOf("KC_CLIENT_RESTRICTED=false"))
                            .contains("ln -sf /etc/nginx/sites-available/eddi /etc/nginx/sites-enabled/eddi"),
                    "nginx must not publish 443 before the client update");
            // The public issuer and Keycloak hostname are written and applied only after
            // the client was restricted and the site went live, so a run that stops on
            // either leaves them (and the running stack) as they were; a site nginx
            // rejects puts the client's previous redirects back.
            String override = "cat > \"\\${EDDI_DIR}/docker-compose.override.yml\"";
            assertEquals(sh.indexOf(override), sh.lastIndexOf(override), "the override is written once");
            assertBefore(sh, enableSite, override, "the override must not be applied before the public site is live");
            assertBefore(sh, "KC_CLIENT_RESTRICTED=true", "docker compose --env-file \"\\${EDDI_DIR}/.env\" \\${COMPOSE_ARGS[*]} down",
                    "the HTTPS restart must not come before the client update");
            assertBefore(sh, "mapfile -t COMPOSE_ARGS", "KC_CLIENT_RESTRICTED=false", "the Keycloak checks need the compose files");
            assertTrue(between(sh, enableSite, "\n  fi\n").contains("kc_restore_client\n"),
                    "a rejected site must restore the client's previous redirects");
            // A first run never has a public site before the client is restricted; a re-run
            // (every boot) KEEPS the one an earlier run enabled through the installer
            // download and the Keycloak recheck, so a transient failure there does not take
            // a configured VM offline.
            String keep = "if [[ -L /etc/nginx/sites-enabled/eddi && -s \"/etc/letsencrypt/live/\\${EDDI_DOMAIN}/fullchain.pem\" ]]; then\n"
                    + "    PUBLIC_SITE_WAS_LIVE=true\n";
            assertTrue(sh.contains(keep), "a re-run must recognise the public site an earlier run enabled");
            assertTrue(between(sh, keep, "systemctl enable nginx").contains("  else\n    rm -f /etc/nginx/sites-enabled/eddi\n  fi\n"),
                    "only a run without an earlier public site unlinks it before the startup restart");
            String step4 = between(sh, "[4/6] Requesting Let's Encrypt certificate", "# ── [5/6] EDDI install");
            assertEquals(step4.indexOf("rm -f /etc/nginx/sites-enabled/eddi\n"), step4.lastIndexOf("rm -f /etc/nginx/sites-enabled/eddi\n"),
                    "no unconditional unlink of the public site before the installer download");
            // The site stays only while the recheck is UNCONFIRMED (admin API unreachable,
            // client unreadable, or a failed update of a client without loopback entries);
            // a client READ with loopback entries that could not be removed, or a first
            // run, leaves nothing public.
            String unconfirmed = "if [[ \"\\${PUBLIC_SITE_WAS_LIVE}\" == \"true\" && \"\\${KC_CLIENT_SEEN_UNRESTRICTED}\" != \"true\" ]]; then";
            String gateBody = between(sh, gate, "\n  fi\n");
            assertTrue(gateBody.contains(unconfirmed), "an unconfirmed recheck on a re-run must keep the earlier site");
            String kept = between(gateBody, unconfirmed, "\n    fi\n");
            assertTrue(kept.contains("exit 1") && !kept.contains("rm -f /etc/nginx/sites-enabled/eddi"),
                    "an unconfirmed recheck stops the run and leaves the earlier site as it was");
            assertTrue(between(gateBody, "\n    fi\n", "exit 1").contains("rm -f /etc/nginx/sites-enabled/eddi\n"),
                    "a confirmed refusal takes the public site down");
            String seen = between(sh, "KC_CLIENT_SEEN_UNRESTRICTED=false", "STATUS=");
            assertTrue(seen.contains("jq -e") && seen.contains(". == \"+\" or test(") && seen.contains("KC_CLIENT_SEEN_UNRESTRICTED=true"),
                    "the confirmation comes from the client as read: loopback redirects or web origins, or \"+\"");
            assertFalse(sh.contains("2>/dev/null) || STATUS=\"000\""), "curl -f would turn every 4xx into 000");
            // A failed external-IP lookup (no domain, step 4 skipped) keeps a configured
            // site.
            String skippedBranch = between(sh, "[6/6] Skipping HTTPS config", "\nfi\n");
            assertBefore(skippedBranch, "-z \"\\${EDDI_DOMAIN}\" && -L /etc/nginx/sites-enabled/eddi ]]; then", "rm -f /etc/nginx/sites-enabled/eddi",
                    "a failed IP lookup must be handled before the stale-site removal");
            // A readiness timeout after the HTTPS restart is not a success: no banner.
            String ready = between(sh, "EDDI_READY=false", "=== HTTPS Setup Complete ===");
            assertTrue(between(ready, "if [[ \"\\${EDDI_READY}\" != \"true\" ]]; then", "\n  fi\n").contains("exit 1"),
                    "a readiness timeout must stop before the success banner");
            // A failed validation or reload takes the new link back out, and a run without
            // HTTPS removes a stale one.
            String failed = between(sh, enableSite, "\n  fi\n");
            assertTrue(failed.contains("rm -f /etc/nginx/sites-enabled/eddi\n"), "a rejected site must not stay linked");
            assertFalse(failed.contains("{ nginx -t && systemctl reload nginx; } || true"), "a failed restore reload must not be silent");
            assertTrue(failed.contains("reloading the ACME-only site afterwards FAILED"), "a failed restore reload is reported");
            // nginx must actually serve 443 before the site counts as live.
            assertTrue(sh.contains("if ! { nginx -t && systemctl reload nginx && public_site_answers; }; then"));
            assertTrue(between(sh, "public_site_answers() {", "\n  }\n").contains("--resolve \"\\${EDDI_DOMAIN}:443:127.0.0.1\""));
            // A re-run puts the previous working site back instead of going ACME-only.
            assertBefore(sh, "cp -f /etc/nginx/sites-available/eddi /etc/nginx/sites-available/eddi.eddi-prev",
                    "/tmp/nginx-eddi.tmpl > /etc/nginx/sites-available/eddi.eddi-next", "the working site is kept before it is re-rendered");
            // The new site is rendered beside the enabled file and moved over it only when
            // it goes live: a run that stops at the Keycloak recheck leaves the enabled
            // file
            // as the earlier run left it.
            assertFalse(sh.contains("/tmp/nginx-eddi.tmpl > /etc/nginx/sites-available/eddi\n"), "never render over the enabled site");
            assertBefore(sh, "could not recheck the eddi-frontend Keycloak client",
                    "mv -f /etc/nginx/sites-available/eddi.eddi-next /etc/nginx/sites-available/eddi",
                    "the unconfirmed exit must come before the new site replaces the enabled one");
            assertTrue(sh.contains("mv -f /etc/nginx/sites-available/eddi.eddi-next /etc/nginx/sites-available/eddi\n  " + enableSite),
                    "the new site is moved into place right before it is enabled");
            // A run without HTTPS that withdraws an earlier site stops nginx when it cannot
            // reload, and does not report the site gone while workers may still serve it.
            String skip = between(sh, "Skipping HTTPS config", "=== Install complete at");
            assertFalse(skip.contains("{ nginx -t && systemctl reload nginx; } || true"), "a failed withdrawal reload must not be silent");
            assertBefore(skip, "if nginx -t && systemctl reload nginx; then", "systemctl stop nginx || true",
                    "stop nginx when it cannot drop the site");
            assertTrue(skip.contains("Browser sign-in over an SSH tunnel will not work"), "say what the withdrawal does not undo");
            assertBefore(failed, "cp -f /etc/nginx/sites-available/eddi.eddi-prev /etc/nginx/sites-available/eddi",
                    "rm -f /etc/nginx/sites-enabled/eddi\n", "a re-run restores the previous site before withdrawing anything");
            // The site is withdrawn (or nginx stopped) before the client gets its localhost
            // redirects back, and that happens on a first run only.
            assertBefore(failed, "systemctl stop nginx", "kc_restore_client\n", "withdraw nginx before restoring the client");
            // A reload returns before the old workers exit: the client is restored
            // only once 443 stops answering, and not at all if it keeps answering.
            assertTrue(between(sh, "public_site_withdrawn() {", "\n  }\n").contains("--resolve \"\\${EDDI_DOMAIN}:443:127.0.0.1\""));
            assertBefore(failed, "&& ! public_site_withdrawn; then", "kc_restore_client\n",
                    "wait for the withdrawn site to stop answering before restoring the client");
            assertTrue(between(failed, "&& ! public_site_withdrawn; then", "\n    fi\n").contains("exit 1"),
                    "a site that still answers must not get the client restored");
            assertTrue(failed.contains("if [[ \"\\${PUBLIC_SITE_WAS_LIVE}\" != \"true\" ]]; then\n      kc_restore_client\n"),
                    "only a first run restores the client");
            // A confirmed takedown that nginx cannot reload stops nginx.
            assertTrue(between(gateBody, "\n    fi\n", "exit 1").contains("systemctl stop nginx || true"),
                    "a public site that cannot be dropped must not keep serving");
            // A lost acknowledgement is reconciled by reading the client back.
            assertTrue(sh.contains("echo \"Read back the eddi-frontend client: the update was applied.\""));
            // Readiness is checked through nginx, not on EDDI's loopback port.
            assertTrue(between(ready, "for i in", "done").contains("\"https://\\${EDDI_DOMAIN}/q/health/ready\""),
                    "the readiness probe must go through the public site");
            String skipped = between(sh, "[6/6] Skipping HTTPS config", "\nfi\n");
            assertTrue(skipped.contains("rm -f /etc/nginx/sites-enabled/eddi\n"), "a stale public site must be removed without HTTPS");
        }

        @Test
        @DisplayName("every health probe has a total timeout and the wait loops count wall-clock time")
        void healthProbesAreBounded() throws IOException {
            String sh = read("gcp/provision-vm.sh");
            // Every curl invocation, joined across line continuations (`\` and, inside the
            // startup-script heredoc, `\\`), whatever its flag order.
            String joined = sh.replaceAll("\\\\{1,2}\n", " ");
            Matcher curl = Pattern.compile("\\bcurl\\b[^\n;|]*").matcher(joined);
            // A probe is recognised by what it asks for (a health endpoint, or the public
            // site's root that public_site_answers / public_site_withdrawn poll), not by
            // its timeout flags, so a probe that lost both flags is still checked.
            Pattern probeTarget = Pattern.compile("/q/health|health_url|https_health|https://\\\\?\\$\\{EDDI_DOMAIN}/\"");
            int probes = 0;
            while (curl.find()) {
                int lineStart = joined.lastIndexOf('\n', curl.start()) + 1;
                if (joined.substring(lineStart, curl.start()).contains("echo ")) {
                    continue; // a command printed for the operator to run, not one this script runs
                }
                if (probeTarget.matcher(curl.group()).find() || curl.group().contains("--connect-timeout")) {
                    probes++;
                    assertTrue(curl.group().contains("--max-time"), "unbounded health probe: " + curl.group().strip());
                }
            }
            assertTrue(probes >= 8, "expected the 8 health and public-site probes, found " + probes
                    + "; the matcher no longer sees the script's curl calls");
            assertFalse(Pattern.compile("elapsed\\s*=\\s*\\$\\(\\(\\s*elapsed\\s*\\+").matcher(sh).find(),
                    "a fixed increment of elapsed would let a slow probe stretch the budget");
            assertFalse(Pattern.compile("\\(\\(\\s*elapsed\\s*(\\+=|\\+\\+)").matcher(sh).find(), "a fixed increment of elapsed");
            assertTrue(sh.contains("--max-time \"$probe\""), "each probe is capped to the time left");
            assertFalse(between(sh, "wait_for_eddi() {", "# ── Success banner").contains("sleep 10"), "an uncapped sleep can run past the budget");
            assertTrue(sh.contains("elapsed=$((SECONDS - started))"));
        }

        @Test
        @DisplayName("print_success gives tunnel commands for an HTTPS setup that is not reachable")
        void httpsBannerHasRecoveryGuidance() throws IOException {
            String sh = read("gcp/provision-vm.sh");
            assertTrue(sh.contains("If the HTTPS URLs do not answer"));
            assertTrue(sh.contains("A browser sign-in through an SSH tunnel does NOT work here"));
            assertTrue(sh.contains("sudo certbot certificates") && sh.contains("google_metadata_script_runner startup"));
        }

        @Test
        @DisplayName("the public Keycloak client replaces its loopback entries instead of adding to them")
        void keycloakClientDropsLoopbackEntries() throws IOException {
            String sh = read("gcp/provision-vm.sh");
            assertFalse(sh.contains(".redirectUris += "), "appending leaves http://localhost:* on an internet-facing realm");
            assertTrue(sh.contains(".redirectUris = ([.redirectUris[] | select(test(\"^https?://localhost(:|/|\\$)\") | not)]"));
            assertTrue(sh.contains("select(. != \"+\" and"), "the wildcard web origin goes too");
        }
    }

    @Nested
    @DisplayName("Continuous integration")
    class Ci {

        @Test
        @DisplayName("cache-restored metrics are coerced to integers and reach the delta step through env")
        void metricsAreNotSplicedIntoScripts() throws IOException {
            String workflow = read(".github/workflows/docker-pull-notify.yml");
            assertFalse(workflow.contains("jq -r '.docker_pulls // 0' metrics.json"), "an uncoerced field reached GITHUB_OUTPUT");
            assertTrue(workflow.contains("tonumber? // 0"));
            String delta = between(workflow, "- name: Compute deltas", "# ── Push to analytics");
            String script = delta.substring(delta.indexOf("run: |"));
            assertFalse(script.contains("${{"), "no expression may be pasted into the script source");
            assertTrue(delta.contains("PREV_PULLS: ${{ steps.prev.outputs.docker_pulls }}"));
            assertTrue(delta.contains("*[!0-9]*"), "digits only before any arithmetic");
        }

        @Test
        @DisplayName("values parsed from the Dockerfile reach the base-image scripts through env")
        void dockerfileValuesAreNotSplicedIntoScripts() throws IOException {
            String workflow = read(".github/workflows/base-image-check.yml");
            for (String line : workflow.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.contains("=\"${{ steps.")) {
                    throw new AssertionError("a step output is spliced into a shell assignment: " + trimmed);
                }
            }
            assertTrue(workflow.contains("IMAGE: ${{ steps.parse.outputs.image }}"));
            assertTrue(workflow.contains("NEW_DIGEST: ${{ steps.remote.outputs.digest }}"));
        }

        @Test
        @DisplayName("tag builds restore the Maven cache by exact key only")
        void releaseBuildsDoNotRestoreAPrefixCache() throws IOException {
            String ci = read(".github/workflows/ci.yml");
            assertFalse(ci.contains("restore-keys: |\n            maven-v1-"), "a prefix restore feeds a poisoned cache into a release");
            long guarded = ci.lines()
                    .filter(l -> l.contains("restore-keys: ${{ !startsWith(github.ref, 'refs/tags/') && format('maven-v1-{0}-', runner.os) || '' }}"))
                    .count();
            // Counted against every restore-keys line rather than a fixed number, so a
            // job added later (Coverage Gate came after this test) cannot slip through.
            long restores = ci.lines().filter(l -> l.trim().startsWith("restore-keys:")).count();
            assertTrue(guarded > 0, "the Maven cache restores are no longer recognised");
            assertEquals(restores, guarded, "every Maven cache restore must drop the prefix fallback on tags");
            // actions/cache also prefix-matches the primary key itself. Every key that can
            // be saved or restored ends at the full hashFiles digest, so a prefix hit
            // would need a saved key that extends that digest, and no workflow writes
            // one: the primary key matches exactly or not at all.
            String keyShape = "key: maven-v1-${{ runner.os }}-${{ hashFiles('**/pom.xml', '.mvn/wrapper/maven-wrapper.properties') }}";
            try (Stream<Path> workflows = Files.list(Path.of(".github", "workflows"))) {
                // GitHub Actions runs both spellings.
                for (Path workflow : workflows.filter(f -> f.toString().endsWith(".yml") || f.toString().endsWith(".yaml")).toList()) {
                    for (String line : read(workflow.toString()).split("\n")) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith("key:") && trimmed.contains("maven-v1-")) {
                            assertEquals(keyShape, trimmed, workflow + ": a Maven cache key must end at the hashFiles digest");
                        }
                    }
                }
            }
        }
    }

    @Nested
    @DisplayName("Environment reference")
    class Environment {

        @Test
        @DisplayName(".env.example and the compose files say that an empty vault key disables the vault")
        void vaultKeyDefaultIsDocumentedCorrectly() throws IOException {
            String env = read(".env.example");
            assertFalse(env.contains("the compose file supplies a demo default"), "docker-compose.yml defaults the key to empty");
            assertTrue(env.contains("DISABLED"));
            assertTrue(read("docker-compose.yml").contains("Empty DISABLES the vault"));
            assertTrue(read("docker-compose.postgres-only.yml").contains("Empty DISABLES the vault"));
        }

        @Test
        @DisplayName("the SSRF switches are documented where operators configure the stack")
        void ssrfSwitchesAreDocumented() throws IOException {
            for (String file : new String[]{".env.example", "docker-compose.yml", "docker-compose.postgres-only.yml", "docker-compose.cluster.yml"}) {
                String text = read(file);
                assertTrue(text.contains("EDDI_SECURITY_SSRF_PROTECTION_ENABLED"), file);
                assertTrue(text.contains("EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS"), file);
            }
        }

        /**
         * .env.example tells the operator to set the switch in .env. Compose reads .env
         * only to interpolate the compose file, so a variable the eddi service does not
         * list in its environment never reaches the container: with the lines commented
         * out, "turning SSRF protection on" left it off without a word. The parsed
         * environment, not the text, decides: a comment would satisfy a contains().
         */
        @Test
        @DisplayName("the compose files pass the SSRF switches from .env to the container")
        void composeFilesPassTheSsrfSwitches() throws IOException {
            for (String file : new String[]{"docker-compose.yml", "docker-compose.postgres-only.yml", "docker-compose.cluster.yml"}) {
                JsonNode environment = YAML.readTree(read(file)).path("services").path("eddi").path("environment");
                Set<String> passed = new TreeSet<>();
                if (environment.isArray()) {
                    environment.forEach(entry -> passed.add(entry.asText()));
                } else {
                    environment.properties().forEach(e -> passed.add(e.getKey() + "=" + e.getValue().asText()));
                }
                assertTrue(passed.contains("EDDI_SECURITY_SSRF_PROTECTION_ENABLED=${EDDI_SECURITY_SSRF_PROTECTION_ENABLED:-false}"),
                        file + " must pass EDDI_SECURITY_SSRF_PROTECTION_ENABLED (default false) to the eddi service: " + passed);
                assertTrue(passed.contains(
                        "EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS=${EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS:-127.0.0.1:7070,localhost:7070}"),
                        file + " must pass EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS to the eddi service: " + passed);
            }
        }
    }
}
