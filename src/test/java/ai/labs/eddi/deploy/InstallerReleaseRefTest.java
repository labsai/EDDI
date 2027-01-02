/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Which git ref the installers download the compose and support files from.
 * <p>
 * Two defects: the default {@code EDDI_VERSION=latest} pulled the newest
 * released image but fetched the compose files from {@code main}, which can be
 * ahead of it; and the "prevent path traversal" check was a character class
 * that admits {@code .} and {@code /}, so
 * {@code EDDI_BRANCH=../../someone/else/main} passed and curl, which resolves
 * dot segments, fetched another repository's files.
 * <p>
 * Everything here runs the real scripts — {@code install.sh --dry-run}, the
 * {@code eddi} wrapper it installs, and {@code install.ps1 -DryRun} — against a
 * stand-in {@code curl} that plays the GitHub releases API, so nothing is
 * downloaded, installed or started.
 */
class InstallerReleaseRefTest {

    private static final Path INSTALL_SH = Path.of("install.sh");
    private static final Path INSTALL_PS1 = Path.of("install.ps1");
    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    /** A tag no real release has, so a pass proves the API answer was used. */
    private static final String STUB_TAG = "9.8.7";

    private static final List<String> TRAVERSALS = List.of("../../someone/else/main", "main/../../../evil", "release..x", "a//b", "/abs",
            "trailing/", ".hidden", "a/.hidden", "x.lock", "-x", "ends.");

    @Test
    @DisplayName("install.sh: latest fetches the newest release's files, and a failed lookup falls back loudly")
    void shellResolvesTheRef() throws Exception {
        Run latest = installSh(Map.of(), false);
        assertEquals(0, latest.exit(), latest.toString());
        assertTrue(latest.output().contains("Compose files:  " + STUB_TAG + " (latest-release)"),
                "EDDI_VERSION=latest must fetch the files from the newest release's tag, not main. " + latest);
        assertTrue(latest.output().contains("https://raw.githubusercontent.com/labsai/EDDI/" + STUB_TAG), latest.toString());

        Run offline = installSh(Map.of(), true);
        assertEquals(0, offline.exit(), offline.toString());
        assertTrue(offline.output().contains("Compose files:  main (fallback-main)") && offline.output().contains("WARNING"),
                "a failed release lookup must fall back to main AND say so. " + offline);

        Run pinned = installSh(Map.of("EDDI_VERSION", "6.4.0"), false);
        assertTrue(pinned.output().contains("Compose files:  6.4.0 (version)"), pinned.toString());

        Run explicit = installSh(Map.of("EDDI_BRANCH", "feature/x"), false);
        assertTrue(explicit.output().contains("Compose files:  feature/x (explicit)"), explicit.toString());
    }

    @Test
    @DisplayName("install.sh refuses a ref that would leave the EDDI repository")
    void shellRefusesTraversal() throws Exception {
        for (String ref : TRAVERSALS) {
            Run run = installSh(Map.of("EDDI_BRANCH", ref), false);
            assertNotEquals(0, run.exit(), "install.sh accepted EDDI_BRANCH=" + ref + ". " + run);
            assertTrue(run.output().contains("Invalid EDDI_BRANCH"), run.toString());
            assertFalse(run.output().contains("Download from"), run.toString());
        }
        Run version = installSh(Map.of("EDDI_VERSION", "../x"), false);
        assertNotEquals(0, version.exit(), "a version that is a traversal must be refused too. " + version);
        for (String ref : List.of("feature/x", "release-6.5", "6.5.0", "dependabot/npm_and_yarn/x-1.2")) {
            Run run = installSh(Map.of("EDDI_BRANCH", ref), false);
            assertEquals(0, run.exit(), "install.sh refused the legitimate ref " + ref + ". " + run);
        }
    }

    @Test
    @DisplayName("eddi update fetches the files that match the image it is about to pull")
    void cliUpdateResolvesTheRef() throws Exception {
        String files = "COMPOSE_FILES=%s/docker-compose.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\n";

        Run legacy = cliUpdate(files + "EDDI_BRANCH=main\n", "EDDI_VERSION=latest\n", List.of(), Map.of(), false);
        assertEquals(0, legacy.exit(), legacy.toString());
        assertTrue(legacy.output().contains("/EDDI/" + STUB_TAG + "/docker-compose.yml"),
                "an install on `latest` must refresh its files from the newest release, not main. " + legacy);
        assertTrue(legacy.config().contains("EDDI_BRANCH_SOURCE=latest-release"), legacy.toString());

        Run moved = cliUpdate(files + "EDDI_BRANCH=6.4.0\nEDDI_BRANCH_SOURCE=latest-release\n", "EDDI_VERSION=latest\n",
                List.of(), Map.of(), false);
        assertTrue(moved.output().contains("/EDDI/" + STUB_TAG + "/docker-compose.yml"),
                "`latest` must be looked up again on update — the release it resolved to at install time is stale. " + moved);

        Run pinned = cliUpdate(files + "EDDI_BRANCH=main\n", "EDDI_VERSION=6.3.0\n", List.of(), Map.of(), false);
        assertTrue(pinned.output().contains("/EDDI/6.3.0/docker-compose.yml"), pinned.toString());

        Run repin = cliUpdate(files + "EDDI_BRANCH=main\n", "EDDI_VERSION=latest\n", List.of("--eddi-version=6.4.0"), Map.of(),
                false);
        assertTrue(repin.output().contains("/EDDI/6.4.0/docker-compose.yml"), repin.toString());
        assertTrue(repin.env().contains("EDDI_VERSION=6.4.0") && !repin.env().contains("EDDI_VERSION=latest"), repin.toString());

        Run explicit = cliUpdate(files + "EDDI_BRANCH=feature/x\nEDDI_BRANCH_SOURCE=explicit\n", "EDDI_VERSION=latest\n",
                List.of(), Map.of(), false);
        assertTrue(explicit.output().contains("/EDDI/feature/x/docker-compose.yml"), explicit.toString());

        Run offline = cliUpdate(files + "EDDI_BRANCH=main\n", "EDDI_VERSION=latest\n", List.of(), Map.of(), true);
        assertTrue(offline.output().contains("/EDDI/main/docker-compose.yml") && offline.output().contains("WARNING"),
                offline.toString());

        Run traversal = cliUpdate(files + "EDDI_BRANCH=main\n", "EDDI_VERSION=latest\n", List.of(),
                Map.of("EDDI_BRANCH", "../../someone/else/main"), false);
        assertNotEquals(0, traversal.exit(), traversal.toString());
        assertFalse(traversal.output().contains("raw.githubusercontent.com"), traversal.toString());

        // Installed before EDDI_BRANCH_SOURCE existed, on a ref set by hand: the old
        // installer only ever chose `main` or the version tag itself, so this ref was
        // the operator's and must survive the first update under the new wrapper.
        Run legacyExplicit = cliUpdate(files + "EDDI_BRANCH=feature/x\n", "EDDI_VERSION=latest\n", List.of(), Map.of(), false);
        assertTrue(legacyExplicit.output().contains("/EDDI/feature/x/docker-compose.yml"), legacyExplicit.toString());
        assertTrue(legacyExplicit.config().contains("EDDI_BRANCH_SOURCE=explicit"), legacyExplicit.toString());
    }

    private static final String IMAGE_DIGEST = "sha256:" + "ab".repeat(32);

    /**
     * The compose files were verified and the image, which gets the vault key, was
     * then pulled by mutable tag. With cosign the tag is resolved to a digest, that
     * digest must be signed by the release workflow, and exactly it is pulled.
     */
    @Test
    @DisplayName("eddi update verifies the image signature, pulls that digest, and changes nothing when it does not verify")
    void cliUpdateVerifiesTheImage() throws Exception {
        String files = "COMPOSE_FILES=%s/docker-compose.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        Path box = Path.of("target", "installer-ref", "eddi-cli");

        Run latest = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of(), false);
        assertEquals(0, latest.exit(), latest.toString());
        String cosign = Files.readString(box.resolve("stub/cosign.log"), StandardCharsets.UTF_8);
        assertTrue(cosign.contains("verify --certificate-identity " + SIGNER_IDENTITY_PREFIX + STUB_TAG + " --certificate-oidc-issuer "
                + SIGNER_ISSUER + " labsai/eddi@" + IMAGE_DIGEST), "`latest` must be the release the files come from: " + cosign);
        assertTrue(latest.output().contains("pull [EDDI_VERSION=latest@" + IMAGE_DIGEST + "]"), latest.toString());
        assertTrue(latest.output().contains("/v2/labsai/eddi/manifests/" + STUB_TAG + "\n"),
                "`latest` is looked up as that release, not as Docker Hub's `latest`, which may be newer: " + latest);
        int tagged = latest.output().indexOf("DOCKER tag labsai/eddi@" + IMAGE_DIGEST + " labsai/eddi:latest");
        assertTrue(tagged > latest.output().indexOf(" pull [") && latest.output().indexOf(" up -d") > tagged, latest.toString());

        cliUpdate(files, "EDDI_VERSION=latest\n", List.of("--eddi-version=6.7.1"), Map.of(), false);
        assertTrue(Files.readString(box.resolve("stub/cosign.log"), StandardCharsets.UTF_8)
                .contains("verify --certificate-identity " + SIGNER_IDENTITY_PREFIX + "6.7.1 "));

        for (Map<String, String> bad : List.of(Map.of("STUB_IMAGE_SIGNATURE", "1"), Map.of("STUB_DIGEST", "not-a-digest"))) {
            Run refused = cliUpdate(files, "EDDI_VERSION=latest\n", List.of("--eddi-version=6.7.1"), bad, false);
            assertNotEquals(0, refused.exit(), refused.toString());
            assertTrue(refused.output().contains("Nothing was changed"), refused.toString());
            assertFalse(refused.output().contains(" pull [") || refused.output().contains(" up -d"), refused.toString());
            assertEquals("services: {}\n", Files.readString(box.resolve("eddi-home/docker-compose.yml"), StandardCharsets.UTF_8));
            assertTrue(refused.env().contains("EDDI_VERSION=latest") && !refused.config().contains("6.7.1"), refused.toString());
        }

        // A failed start names the two logs that say why.
        Run notStarted = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of("STUB_UP", "1"), false);
        assertNotEquals(0, notStarted.exit(), notStarted.toString());
        assertTrue(notStarted.output().contains("eddi logs bind-guard mongodb-app-user") && !notStarted.output().contains("EDDI updated"),
                notStarted.toString());

        // A release from before the first signed one, and a tag that is no release,
        // have
        // nothing to check against: said, and pulled by tag as before.
        Run old = cliUpdate(files, "EDDI_VERSION=6.5.0\n", List.of(), Map.of("STUB_IMAGE_SIGNATURE", "1"), false);
        assertEquals(0, old.exit(), old.toString());
        assertTrue(old.output().contains("the signature of its image is not checked") && old.output().contains("pull [EDDI_VERSION=]"),
                old.toString());
    }

    /** The installers' own copies of the same check, executed with stubs. */
    @Test
    @DisplayName("both installers verify the image before anything is downloaded, and do nothing new without cosign")
    void installersVerifyTheImage() throws Exception {
        Path dir = sandbox("image-signature");
        String sh = InstallerScripts.shFunctions("release_is_signed", "image_digest", "verify_image_signature", "pull_images") + """
                FIRST_SIGNED_RELEASE=6.6.0 RELEASE_SIGNER_IDENTITY_PREFIX='%1$s' RELEASE_SIGNER_ISSUER='%2$s'
                docker() { echo "DOCKER $*"; }
                curl() {
                  echo "$*" >> asked.log
                  case "$*" in *auth.docker.io*) echo '{"token": "t"}' ;; *) printf 'Docker-Content-Digest: %%s\\r\\n' '%3$s' ;; esac
                }
                compose_cmd() { echo "COMPOSE $* $EDDI_VERSION"; }
                EDDI_VERSION=latest EDDI_BRANCH=6.8.0 EDDI_BRANCH_SOURCE=latest-release
                verify_image_signature; echo "without=[$IMAGE_PIN]"; pull_images
                cosign() { echo "COSIGN $*" >&2; [[ "$*" == *"$GOOD"* ]]; } 2>&1
                GOOD='refs/tags/6.8.0 '; verify_image_signature; echo "with=[$IMAGE_PIN]"; pull_images; echo "after=$EDDI_VERSION"
                EDDI_BRANCH=main EDDI_BRANCH_SOURCE=explicit GOOD='identity-regexp'; verify_image_signature; echo "any=[$IMAGE_PIN]"
                EDDI_VERSION=6.8.0-b42; verify_image_signature; echo "build=[$IMAGE_PIN]"
                GOOD=nothing EDDI_VERSION=6.8.0; verify_image_signature; echo NOT_REACHED
                """.formatted(SIGNER_IDENTITY_PREFIX, SIGNER_ISSUER, IMAGE_DIGEST);
        Run shell = InstallerScripts.runBash(dir, sh);
        assumeTrue(!shell.output().contains("without=[latest@"), "a real cosign is installed system-wide");
        checkImageVerification(shell);
        assertTrue(shell.output().contains("COMPOSE pull latest\n"), "without cosign the pull is as before: " + shell);
        assertTrue(shell.output().contains("COMPOSE pull latest@" + IMAGE_DIGEST + "\nDOCKER tag labsai/eddi@" + IMAGE_DIGEST
                + " labsai/eddi:latest\nafter=latest"), shell.toString());

        String ps = InstallerScripts.psFunctions("Get-VerifiedImagePin {")
                + """
                        $FirstSignedRelease = [version]'6.6.0'; $ReleaseSignerIdentityPrefix = '%1$s'; $ReleaseSignerIssuer = '%2$s'
                        function Invoke-RestMethod { @{ token = 't' } }
                        function Invoke-WebRequest { param($Method, $Uri, $Headers, [switch]$UseBasicParsing, $TimeoutSec) Write-Host "ASKED $Uri"; @{ Headers = @{ 'Docker-Content-Digest' = @('%3$s') } } }
                        function Write-Warn($msg) { Write-Host "WARN: $msg" }
                        function Write-Fail($msg) { Write-Host "FAIL: $msg"; exit 1 }
                        $EddiBranch = '6.8.0'
                        $path = $env:PATH; $env:PATH = ''; "without=[$(Get-VerifiedImagePin 'latest' 'latest-release')]"; $env:PATH = $path
                        function cosign { $global:LASTEXITCODE = if ("$args".Contains($good)) { 0 } else { 1 } }
                        $good = 'refs/tags/6.8.0 '; "with=[$(Get-VerifiedImagePin 'latest' 'latest-release')]"
                        $EddiBranch = 'main'; $good = 'identity-regexp'; "any=[$(Get-VerifiedImagePin 'latest' 'explicit')]"
                        "build=[$(Get-VerifiedImagePin '6.8.0-b42' 'explicit')]"
                        $good = 'nothing'; "$(Get-VerifiedImagePin '6.8.0' 'explicit')"; 'NOT_REACHED'
                        """
                        .formatted(SIGNER_IDENTITY_PREFIX, SIGNER_ISSUER, IMAGE_DIGEST);
        Run powerShell = InstallerScripts.runPowerShell(dir, ps);
        checkImageVerification(powerShell);
        assertTrue(powerShell.output().contains("manifests/6.8.0") && powerShell.output().contains("manifests/latest"), powerShell.toString());
        String asked = Files.readString(dir.resolve("asked.log"), StandardCharsets.UTF_8);
        assertTrue(asked.contains("manifests/6.8.0") && asked.contains("manifests/latest"), asked);

        String installSh = InstallerScripts.read(INSTALL_SH);
        assertTrue(installSh.indexOf("then verify_image_signature; fi\n  resolve_compose_files\n") > 0, "before the first download");
        String installPs1 = InstallerScripts.read(INSTALL_PS1);
        assertTrue(installPs1.indexOf("$ImagePin = Get-VerifiedImagePin") > 0
                && installPs1.indexOf("$ImagePin = Get-VerifiedImagePin") < installPs1.indexOf("\n    Get-ComposeFiles\n"),
                "before the first download");
        assertTrue(installPs1.contains("'Get-VerifiedImagePin', "), "eddi-fetch.ps1 must embed the same check");
    }

    private static void checkImageVerification(Run run) {
        assertNotEquals(0, run.exit(), run.toString());
        assertTrue(run.output().contains("without=[]"), run.toString());
        assertTrue(run.output().contains("with=[latest@" + IMAGE_DIGEST + "]"), run.toString());
        assertTrue(run.output().contains("any=[latest@" + IMAGE_DIGEST + "]"), run.toString());
        assertTrue(run.output().contains("WARN: The image tag '6.8.0-b42' is not a release") && run.output().contains("build=[]"), run.toString());
        assertTrue(run.output().contains("FAIL: The image labsai/eddi:6.8.0 (" + IMAGE_DIGEST + ") is not signed")
                && !run.output().contains("NOT_REACHED"), run.toString());
    }

    @Test
    @DisplayName("eddi update restores every file it already replaced when a later move fails")
    void cliUpdateRollsBackAPartialReplacement() throws Exception {
        String files = "COMPOSE_FILES=%1$s/docker-compose.yml %1$s/docker-compose.b.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        Prepare second = eddiDir -> Files.writeString(eddiDir.resolve("docker-compose.b.yml"), "b: original\n",
                StandardCharsets.UTF_8);

        Run failed = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of("STUB_MV_FAIL", "docker-compose.b.yml"), false,
                second);
        Path eddiDir = Path.of("target", "installer-ref", "eddi-cli", "eddi-home");
        assertNotEquals(0, failed.exit(), failed.toString());
        assertTrue(failed.output().contains("every file already replaced was restored"), failed.toString());
        assertEquals("services: {}\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8),
                "the compose file replaced before the failed move must be put back: " + failed);
        assertEquals("b: original\n", Files.readString(eddiDir.resolve("docker-compose.b.yml"), StandardCharsets.UTF_8),
                failed.toString());
        try (var listing = Files.list(eddiDir)) {
            List<String> leftovers = listing.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".eddi-old") || n.endsWith(".tmp")).toList();
            assertEquals(List.of(), leftovers, "a clean rollback leaves no backup or staged file: " + failed);
        }
        assertFalse(failed.config().contains("EDDI_BRANCH=" + STUB_TAG), "no ref may be recorded: " + failed);

        Run replaced = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of(), false, second);
        assertEquals(0, replaced.exit(), replaced.toString());
        assertEquals("stub\n", Files.readString(eddiDir.resolve("docker-compose.b.yml"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(eddiDir.resolve("docker-compose.yml.eddi-old")), "backups are removed once all moves succeeded");
        assertTrue(replaced.config().contains("EDDI_BRANCH=" + STUB_TAG), replaced.toString());
    }

    @Test
    @DisplayName("eddi update refuses after an interrupted swap and never overwrites the backup it left")
    void cliUpdateRefusesAfterAnInterruptedSwap() throws Exception {
        String files = "COMPOSE_FILES=%1$s/docker-compose.yml %1$s/docker-compose.b.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        Path eddiDir = Path.of("target", "installer-ref", "eddi-cli", "eddi-home");

        // Killed between moving b's original aside and moving the new file in: the
        // backup
        // is the only copy. Recovery is manual (docs/security.md); the update must not
        // touch anything until the operator has moved it back.
        Run missing = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of(), false, home -> Files
                .writeString(home.resolve("docker-compose.b.yml.eddi-old"), "b: original\n", StandardCharsets.UTF_8));
        assertNotEquals(0, missing.exit(), missing.toString());
        assertTrue(missing.output().contains("failed or was interrupted"), missing.toString());
        assertEquals("b: original\n", Files.readString(eddiDir.resolve("docker-compose.b.yml.eddi-old"), StandardCharsets.UTF_8),
                "the backup must survive: " + missing);
        assertEquals("services: {}\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8),
                "nothing may be replaced: " + missing);
        assertFalse(Files.exists(eddiDir.resolve("docker-compose.b.yml")),
                "the missing target must stay absent until the operator restores the backup: " + missing);
        assertFalse(missing.config().contains("EDDI_BRANCH=" + STUB_TAG), "no ref may be recorded: " + missing);
        try (var listing = Files.list(eddiDir)) {
            assertEquals(List.of(), listing.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".tmp")).toList(),
                    "this run's staged files are removed: " + missing);
        }

        // Both copies present: which one is right is the operator's call, so refuse.
        Run refused = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of(), false, home -> {
            Files.writeString(home.resolve("docker-compose.b.yml"), "b: new\n", StandardCharsets.UTF_8);
            Files.writeString(home.resolve("docker-compose.b.yml.eddi-old"), "b: original\n", StandardCharsets.UTF_8);
        });
        assertNotEquals(0, refused.exit(), refused.toString());
        assertTrue(refused.output().contains("failed or was interrupted"), refused.toString());
        assertEquals("b: original\n", Files.readString(eddiDir.resolve("docker-compose.b.yml.eddi-old"), StandardCharsets.UTF_8),
                "the backup must survive: " + refused);
        assertEquals("b: new\n", Files.readString(eddiDir.resolve("docker-compose.b.yml"), StandardCharsets.UTF_8), refused.toString());
    }

    @Test
    @DisplayName("eddi update refuses when an optional file the ref lacks (404) has a backup from an interrupted swap")
    void cliUpdateRefusesABackupOfASkippedOptionalFile() throws Exception {
        String files = "COMPOSE_FILES=%1$s/docker-compose.yml %1$s/docker-compose.monitoring.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        String provisioning = "docs/monitoring/grafana-provisioning/dashboards/dashboards.yml";
        Map<String, String> monitoring = Map.of("STUB_HTTP_CODE", "200", "STUB_404_URL", provisioning, "STUB_MONITORING_COMPOSE",
                "volumes: [./docs/monitoring/grafana-provisioning/dashboards:/etc/grafana/provisioning/dashboards]");
        Path eddiDir = Path.of("target", "installer-ref", "eddi-cli", "eddi-home");

        // Killed after moving the provisioning file aside: its backup is the only copy,
        // and the newly selected ref does not have the file at all.
        Run refused = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), monitoring, false, home -> {
            Files.writeString(home.resolve("docker-compose.monitoring.yml"), "services: {}\n", StandardCharsets.UTF_8);
            Path backup = home.resolve(provisioning + ".eddi-old");
            Files.createDirectories(backup.getParent());
            Files.writeString(backup, "dashboards: original\n", StandardCharsets.UTF_8);
        });
        assertNotEquals(0, refused.exit(), refused.toString());
        assertTrue(refused.output().contains("HTTP 404"), "the file must have been skipped as absent: " + refused);
        assertTrue(refused.output().contains("failed or was interrupted"), refused.toString());
        assertEquals("dashboards: original\n", Files.readString(eddiDir.resolve(provisioning + ".eddi-old"), StandardCharsets.UTF_8),
                "the backup must survive: " + refused);
        assertEquals("services: {}\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8),
                "nothing may be replaced: " + refused);
        assertFalse(refused.config().contains("EDDI_BRANCH=" + STUB_TAG), "no ref may be recorded: " + refused);
    }

    @Test
    @DisplayName("eddi update refuses a directory at a compose file's path before anything moves")
    void cliUpdateRefusesADirectoryAtAComposePath() throws Exception {
        String files = "COMPOSE_FILES=%1$s/docker-compose.yml %1$s/docker-compose.b.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        Path eddiDir = Path.of("target", "installer-ref", "eddi-cli", "eddi-home");

        // Renamed to docker-compose.b.yml.eddi-old by the swap, the directory could not
        // be removed by `rm -f` afterwards and would block every later update.
        Run refused = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of(), false,
                home -> Files.createDirectories(home.resolve("docker-compose.b.yml")));
        assertNotEquals(0, refused.exit(), refused.toString());
        assertTrue(refused.output().contains("is a directory where a compose file belongs"), refused.toString());
        assertTrue(Files.isDirectory(eddiDir.resolve("docker-compose.b.yml")), "the directory must stay as it was: " + refused);
        assertEquals("services: {}\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8),
                "nothing may be replaced: " + refused);
        try (var listing = Files.list(eddiDir)) {
            assertEquals(List.of(), listing.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".eddi-old") || n.endsWith(".tmp")).toList(),
                    "no backup and no staged file may be left: " + refused);
        }
        assertFalse(refused.config().contains("EDDI_BRANCH=" + STUB_TAG), "no ref may be recorded: " + refused);
    }

    /**
     * Initialize-SensitiveFile empties .env and .eddi-config before they are
     * rewritten. Under -WhatIf the rewrite is skipped, so emptying them would erase
     * the vault master key; it must not touch them, and on a normal run it still
     * empties (and restricts) the file before anything is written.
     */
    @Test
    @DisplayName("install.ps1 -WhatIf neither empties nor creates the sensitive files")
    void powerShellWhatIfKeepsTheSensitiveFiles() throws Exception {
        Path pwsh = locateOnPath(WINDOWS ? "pwsh.exe" : "pwsh");
        assumeTrue(pwsh != null, "pwsh is not on PATH; CI's ubuntu-latest runner has it");
        String ps1 = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8).replace("\r\n", "\n");
        Path dir = sandbox("sensitive-file-whatif");
        Files.writeString(dir.resolve("driver.ps1"), "$ErrorActionPreference = 'Stop'\n"
                + "function Write-Fail($msg) { throw $msg }\n"
                // Protect-SensitiveFile (ACLs / chmod) is stood in for: this test is about
                // whether the file is touched at all.
                + "function Protect-SensitiveFile([string]$SecurePath) { \"PROTECT_CALLED_WHATIF=$WhatIfPreference\" }\n"
                + psFunction(ps1, "function Initialize-SensitiveFile(")
                + """
                        $existing = Join-Path $PSScriptRoot 'existing.env'
                        Set-Content -LiteralPath $existing -Value 'EDDI_VAULT_MASTER_KEY="keep-me"'
                        $fresh = Join-Path $PSScriptRoot 'fresh.env'
                        $WhatIfPreference = $true
                        Initialize-SensitiveFile $existing
                        Initialize-SensitiveFile $fresh
                        "WHATIF_CONTENT=$((Get-Content -LiteralPath $existing -Raw).Trim())"
                        "WHATIF_FRESH=$(Test-Path -LiteralPath $fresh)"
                        $WhatIfPreference = $false
                        Initialize-SensitiveFile $existing
                        "REAL_LENGTH=$((Get-Item -LiteralPath $existing).Length)"
                        """,
                StandardCharsets.UTF_8);
        ProcessBuilder builder = new ProcessBuilder(pwsh.toString(), "-NoProfile", "-NonInteractive", "-File",
                dir.resolve("driver.ps1").toString());
        builder.redirectErrorStream(true);
        Run run = finish(builder.start(), null);
        assertEquals(0, run.exit(), run.toString());
        assertTrue(run.output().contains("WHATIF_CONTENT=EDDI_VAULT_MASTER_KEY=\"keep-me\""),
                "-WhatIf must leave the existing file as it is: " + run);
        assertTrue(run.output().contains("WHATIF_FRESH=False"), "-WhatIf must not create the file: " + run);
        assertTrue(run.output().contains("REAL_LENGTH=0"), "a normal run still empties the file before writing: " + run);
        assertFalse(run.output().contains("PROTECT_CALLED_WHATIF=True"), "-WhatIf must not reach the ACL change: " + run);
        assertTrue(run.output().contains("PROTECT_CALLED_WHATIF=False"), "a normal run restricts the file: " + run);
    }

    /**
     * The admin passwords go to 127.0.0.1:<port>. Docker's publish filter matches
     * the host port on any address, so the container's own binding must cover
     * 127.0.0.1 — bound there or on 0.0.0.0 — for the port that was asked for.
     */
    @Test
    @DisplayName("install.ps1 trusts a container's port only when it is bound on 127.0.0.1 or 0.0.0.0")
    void powerShellRequiresALoopbackBinding() throws Exception {
        Path pwsh = locateOnPath(WINDOWS ? "pwsh.exe" : "pwsh");
        assumeTrue(pwsh != null, "pwsh is not on PATH; CI's ubuntu-latest runner has it");
        String ps1 = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8).replace("\r\n", "\n");
        Path dir = sandbox("loopback-binding");
        Files.writeString(dir.resolve("driver.ps1"), "$ErrorActionPreference = 'Stop'\n"
                + psFunction(ps1, "function Test-LoopbackBinding(")
                + """
                        "LOOPBACK=$(Test-LoopbackBinding -PortLines @('8080/tcp -> 127.0.0.1:8180') -Port 8180)"
                        "ANY=$(Test-LoopbackBinding -PortLines @('8080/tcp -> 0.0.0.0:8180', '8080/tcp -> [::]:8180') -Port 8180)"
                        "OTHER_ADDRESS=$(Test-LoopbackBinding -PortLines @('8080/tcp -> 192.0.2.7:8180') -Port 8180)"
                        "IPV6_ONLY=$(Test-LoopbackBinding -PortLines @('8080/tcp -> [::1]:8180') -Port 8180)"
                        "OTHER_PORT=$(Test-LoopbackBinding -PortLines @('8080/tcp -> 127.0.0.1:18180') -Port 8180)"
                        "CONTAINER_PORT_ONLY=$(Test-LoopbackBinding -PortLines @('8180/tcp -> 127.0.0.1:9000') -Port 8180)"
                        "UDP=$(Test-LoopbackBinding -PortLines @('8080/udp -> 127.0.0.1:8180') -Port 8180)"
                        "NONE=$(Test-LoopbackBinding -PortLines @() -Port 8180)"
                        """,
                StandardCharsets.UTF_8);
        ProcessBuilder builder = new ProcessBuilder(pwsh.toString(), "-NoProfile", "-NonInteractive", "-File",
                dir.resolve("driver.ps1").toString());
        builder.redirectErrorStream(true);
        Run run = finish(builder.start(), null);
        assertEquals(0, run.exit(), run.toString());
        for (String accepted : List.of("LOOPBACK", "ANY")) {
            assertTrue(run.output().contains(accepted + "=True"), accepted + " must be accepted: " + run);
        }
        for (String refused : List.of("OTHER_ADDRESS", "IPV6_ONLY", "OTHER_PORT", "CONTAINER_PORT_ONLY", "UDP", "NONE")) {
            assertTrue(run.output().contains(refused + "=False"), refused + " must be refused: " + run);
        }
    }

    /**
     * Port-conflict detection: a listener on a host port belongs to this project
     * when one of its containers binds that HOST port, on any address. Docker's
     * {@code publish} filter is not used (Docker documents it as matching the
     * container-side port), so the stub answers it the documented way and only the
     * bindings say which host port a container holds.
     */
    @Test
    @DisplayName("install.sh: a port belongs to this project when one of its containers binds that host port")
    void shellPortOwnershipReadsTheHostBinding() throws Exception {
        Path bash = locateBash();
        assumeTrue(bash != null, "bash is not available");
        String sh = Files.readString(INSTALL_SH, StandardCharsets.UTF_8).replace("\r\n", "\n");
        int start = sh.indexOf("\nport_owned_by_project() {");
        assertTrue(start >= 0, "install.sh no longer declares port_owned_by_project");
        String function = sh.substring(start + 1, sh.indexOf("\n}\n", start + 1) + 3);
        Path dir = sandbox("port-owned");
        Files.writeString(dir.resolve("driver.sh"), """
                set -euo pipefail
                compose_project_name() { echo eddi; }
                docker() {
                  case "$1" in
                    ps)
                      # Docker's documented publish filter: the CONTAINER port (8080).
                      for arg in "$@"; do
                        case "$arg" in publish=8080) ;; publish=*) return 0 ;; esac
                      done
                      echo 0a1b2c ;;
                    port) printf '8080/tcp -> 0.0.0.0:8180\\n8080/tcp -> [::]:8180\\n' ;;
                  esac
                }
                """ + function + """
                for p in 8180 8080 9000; do
                  if port_owned_by_project "$p"; then echo "P$p=owned"; else echo "P$p=free"; fi
                done
                """, StandardCharsets.UTF_8);
        Run run = execute(bash, ". '" + slashed(dir.resolve("driver.sh")) + "'", dir, null);
        assertEquals(0, run.exit(), run.toString());
        assertTrue(run.output().contains("P8180=owned"), "the project's Keycloak holds host port 8180: " + run);
        assertTrue(run.output().contains("P8080=free"), "8080 is Keycloak's container port, not a host port: " + run);
        assertTrue(run.output().contains("P9000=free"), run.toString());
    }

    @Test
    @DisplayName("install.ps1 counts a host port as this project's on any address, never by the container port")
    void powerShellPortOwnershipReadsTheHostBinding() throws Exception {
        Path pwsh = locateOnPath(WINDOWS ? "pwsh.exe" : "pwsh");
        assumeTrue(pwsh != null, "pwsh is not on PATH; CI's ubuntu-latest runner has it");
        String ps1 = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8).replace("\r\n", "\n");
        Path dir = sandbox("host-port-binding");
        Files.writeString(dir.resolve("driver.ps1"), "$ErrorActionPreference = 'Stop'\n"
                + psFunction(ps1, "function Test-HostPortBinding(")
                + """
                        "ANY=$(Test-HostPortBinding -PortLines @('8080/tcp -> 0.0.0.0:8180') -Port 8180)"
                        "IPV6=$(Test-HostPortBinding -PortLines @('8080/tcp -> [::]:8180') -Port 8180)"
                        "LOOPBACK=$(Test-HostPortBinding -PortLines @('8080/tcp -> 127.0.0.1:8180') -Port 8180)"
                        "CONTAINER_PORT_ONLY=$(Test-HostPortBinding -PortLines @('8180/tcp -> 0.0.0.0:9000') -Port 8180)"
                        "OTHER_PORT=$(Test-HostPortBinding -PortLines @('8080/tcp -> 0.0.0.0:18180') -Port 8180)"
                        "NONE=$(Test-HostPortBinding -PortLines @() -Port 8180)"
                        """,
                StandardCharsets.UTF_8);
        ProcessBuilder builder = new ProcessBuilder(pwsh.toString(), "-NoProfile", "-NonInteractive", "-File",
                dir.resolve("driver.ps1").toString());
        builder.redirectErrorStream(true);
        Run run = finish(builder.start(), null);
        assertEquals(0, run.exit(), run.toString());
        for (String owned : List.of("ANY", "IPV6", "LOOPBACK")) {
            assertTrue(run.output().contains(owned + "=True"), owned + " must count: " + run);
        }
        for (String free : List.of("CONTAINER_PORT_ONLY", "OTHER_PORT", "NONE")) {
            assertTrue(run.output().contains(free + "=False"), free + " must not count: " + run);
        }
    }

    /**
     * Local Keycloak / Grafana requests carry admin credentials. With HTTP_PROXY
     * set and NO_PROXY=localhost (which does not cover the literal 127.0.0.1), a
     * plain Invoke-RestMethod would hand them to the proxy; Invoke-LocalRestMethod
     * goes direct.
     */
    @Test
    @DisplayName("install.ps1 sends local credential requests directly, never through a configured proxy")
    void powerShellLocalRequestsBypassTheProxy() throws Exception {
        Path pwsh = locateOnPath(WINDOWS ? "pwsh.exe" : "pwsh");
        assumeTrue(pwsh != null, "pwsh is not on PATH; CI's ubuntu-latest runner has it");
        String ps1 = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8).replace("\r\n", "\n");
        AtomicInteger hits = new AtomicInteger();
        HttpServer server;
        try {
            // The literal the request below targets: getLoopbackAddress() may be ::1 on an
            // IPv6-preferring JVM, where a request to 127.0.0.1 would never arrive.
            server = HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 0);
        } catch (IOException e) {
            // Some sandboxed agent shells forbid loopback sockets in the JVM; CI has them.
            assumeTrue(false, "no loopback socket available here: " + e.getMessage());
            return;
        }
        server.createContext("/token", exchange -> {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"ok\":1}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            Path dir = sandbox("local-no-proxy");
            Files.writeString(dir.resolve("driver.ps1"), "$ErrorActionPreference = 'Stop'\n"
                    + psFunction(ps1, "function Invoke-LocalRestMethod {")
                    + "try { $r = Invoke-LocalRestMethod -Method Post -Uri 'http://127.0.0.1:" + port
                    + "/token' -Body 'password=x' -TimeoutSec 10 -ErrorAction Stop; \"RESULT=$($r.ok)\" }\n"
                    + "catch { \"FAILED: $($_.Exception.Message)\" }\n",
                    StandardCharsets.UTF_8);
            ProcessBuilder builder = new ProcessBuilder(pwsh.toString(), "-NoProfile", "-NonInteractive", "-File",
                    dir.resolve("driver.ps1").toString());
            builder.redirectErrorStream(true);
            // A proxy nothing listens on: a request sent through it fails. Both spellings,
            // because curl and .NET read the lower-case ones first: an inherited
            // no_proxy=127.0.0.1 would otherwise let a plain Invoke-RestMethod go direct
            // and pass this test without the helper's bypass.
            for (String name : List.of("HTTP_PROXY", "HTTPS_PROXY")) {
                builder.environment().put(name, "http://127.0.0.1:9");
                builder.environment().put(name.toLowerCase(Locale.ROOT), "http://127.0.0.1:9");
            }
            builder.environment().put("NO_PROXY", "localhost");
            builder.environment().put("no_proxy", "localhost");
            Run run = finish(builder.start(), null);
            assertTrue(run.output().contains("RESULT=1"), "the request must reach 127.0.0.1 directly: " + run);
            assertEquals(1, hits.get(), run.toString());
        } finally {
            server.stop(0);
        }
    }

    /**
     * The text of the PowerShell function declared by the line starting with
     * {@code header}, through its closing brace at column 0.
     */
    static String psFunction(String ps1, String header) {
        int start = ps1.indexOf("\n" + header);
        assertTrue(start >= 0, "install.ps1 no longer declares " + header);
        int end = ps1.indexOf("\n}\n", start + 1);
        assertTrue(end > start, header + " has no closing brace at column 0");
        return ps1.substring(start + 1, end + 3);
    }

    @Test
    @DisplayName("eddi update keeps the GCP-generated docker-compose.override.yml instead of requiring it from GitHub")
    void cliUpdateKeepsTheGeneratedOverride() throws Exception {
        String files = "COMPOSE_FILES=%1$s/docker-compose.yml %1$s/docker-compose.override.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        Path eddiDir = Path.of("target", "installer-ref", "eddi-cli", "eddi-home");
        String override = "services:\n  eddi:\n    environment:\n      QUARKUS_OIDC_AUTH_SERVER_URL: https://kc.example.com/realms/eddi\n";

        // GitHub has no such file (as for every real ref): the update must still go
        // through.
        Run run = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of("STUB_FAIL_URL", "docker-compose.override.yml"), false,
                home -> Files.writeString(home.resolve("docker-compose.override.yml"), override, StandardCharsets.UTF_8));
        assertEquals(0, run.exit(), run.toString());
        assertEquals(override, Files.readString(eddiDir.resolve("docker-compose.override.yml"), StandardCharsets.UTF_8),
                "the generated override must be kept as it is: " + run);
        assertEquals("stub\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8), run.toString());
        assertFalse(run.output().contains("docker-compose.override.yml\n"), "the override must not even be fetched: " + run);
        assertTrue(run.config().contains("EDDI_BRANCH=" + STUB_TAG), run.toString());
    }

    @Test
    @DisplayName("eddi update stops on an empty docker-compose.override.yml and says how to recover")
    void cliUpdateExplainsAnEmptyOverride() throws Exception {
        String files = "COMPOSE_FILES=%1$s/docker-compose.yml %1$s/docker-compose.override.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        Path eddiDir = Path.of("target", "installer-ref", "eddi-cli", "eddi-home");

        Run run = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of("STUB_FAIL_URL", "docker-compose.override.yml"), false,
                home -> Files.writeString(home.resolve("docker-compose.override.yml"), "", StandardCharsets.UTF_8));
        assertNotEquals(0, run.exit(), run.toString());
        assertTrue(run.output().contains("docker-compose.override.yml is listed in COMPOSE_FILES but is empty or missing"),
                "an empty override is not a download failure: " + run);
        assertTrue(run.output().contains("remove it from the COMPOSE_FILES line of"), "the error must say how to recover: " + run);
        assertFalse(run.output().contains("Fetching docker-compose.override.yml"), "the override must not be fetched: " + run);
        assertEquals("services: {}\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8),
                "nothing may be replaced: " + run);
        assertTrue(run.config().contains("EDDI_BRANCH=main"), "nothing may be recorded: " + run);
    }

    /**
     * gcp/provision-vm.sh looks the newest release up when no ref is given. A
     * failed lookup used to fall back to {@code main}, whose install.sh the VM then
     * ran as root with TLS as the only check; it now stops before anything is
     * created.
     */
    @Test
    @DisplayName("the GCP provisioner refuses to fall back to main when the release lookup fails")
    void provisionerRefusesAFailedReleaseLookup() throws Exception {
        Path bash = locateBash();
        assumeTrue(bash != null, "no non-WSL bash available; CI's ubuntu-latest runner has one");
        Path dir = sandbox("provisioner-ref");
        Files.writeString(dir.resolve("driver.sh"), """
                set -u
                warn() { echo "WARN: $*"; }
                fail() { echo "FAIL: $*"; exit 1; }
                require_eddi_ref_exists() { :; }
                eval "$(sed -n '/^resolve_eddi_branch() {$/,/^}$/p' "$PROVISIONER")"
                curl() { if [[ "$STUB_API" == fail ]]; then return 22; fi; echo '{"tag_name": "9.8.7"}'; }
                EDDI_BRANCH="" EDDI_VERSION=latest
                resolve_eddi_branch
                echo "RESOLVED=$EDDI_BRANCH"
                """, StandardCharsets.US_ASCII);
        String base = "cd \"" + slashed(dir) + "\" && PROVISIONER=\"" + slashed(Path.of("gcp", "provision-vm.sh").toAbsolutePath()) + "\" ";

        Run ok = execute(bash, base + "STUB_API=ok bash driver.sh", dir, null);
        assertEquals(0, ok.exit(), ok.output());
        assertTrue(ok.output().contains("RESOLVED=" + STUB_TAG), ok.output());

        Run offline = execute(bash, base + "STUB_API=fail bash driver.sh", dir, null);
        assertNotEquals(0, offline.exit(), "a failed lookup must stop the provisioner: " + offline.output());
        assertFalse(offline.output().contains("RESOLVED=main"), "no silent fallback to main: " + offline.output());
        assertTrue(offline.output().contains("FAIL: Could not look up the newest EDDI release")
                && offline.output().contains("--eddi-branch=main"), offline.output());
    }

    /**
     * A checksum mismatch in a LATER download (a monitoring asset, after every
     * compose file passed) stops {@code eddi update}: no file is replaced, nothing
     * staged is left behind, and neither the ref nor the version is recorded. The
     * same update with a matching list goes through.
     */
    @Test
    @DisplayName("eddi update stops on a checksum mismatch after the compose files passed, and changes nothing")
    void cliUpdateStopsOnAChecksumMismatch() throws Exception {
        String files = "COMPOSE_FILES=%1$s/docker-compose.yml %1$s/docker-compose.monitoring.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        String monitoringCompose = "volumes: [./docs/monitoring/board.json:/etc/board.json]";
        String composeSums = sha256("stub\n") + "  docker-compose.yml\n" + sha256(monitoringCompose + "\n") + "  docker-compose.monitoring.yml\n";
        Prepare installed = eddiHome -> Files.writeString(eddiHome.resolve("docker-compose.monitoring.yml"), "services: {}\n",
                StandardCharsets.UTF_8);
        Path eddiDir = Path.of("target", "installer-ref", "eddi-cli", "eddi-home");

        Run refused = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of("STUB_HTTP_CODE", "200", "STUB_MONITORING_COMPOSE",
                monitoringCompose, "STUB_SUMS", composeSums + "0".repeat(64) + "  docs/monitoring/board.json"), false, installed);
        assertNotEquals(0, refused.exit(), refused.toString());
        assertTrue(refused.output().contains("Checksum mismatch for docs/monitoring/board.json"), refused.toString());
        assertFalse(refused.output().contains("Checksum mismatch for docker-compose"), "the compose files must pass: " + refused);
        assertEquals("services: {}\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8),
                "no compose file may be replaced: " + refused);
        assertEquals("services: {}\n", Files.readString(eddiDir.resolve("docker-compose.monitoring.yml"), StandardCharsets.UTF_8),
                "no compose file may be replaced: " + refused);
        assertFalse(Files.exists(eddiDir.resolve("docs/monitoring/board.json")), "the refused asset must not be installed: " + refused);
        try (var walk = Files.walk(eddiDir)) {
            List<String> leftovers = walk.map(f -> f.getFileName().toString())
                    .filter(n -> n.endsWith(".eddi-old") || n.endsWith(".tmp")).toList();
            assertEquals(List.of(), leftovers, "nothing staged may be left behind: " + refused);
        }
        assertTrue(refused.config().contains("EDDI_BRANCH=main") && !refused.config().contains("EDDI_BRANCH=" + STUB_TAG),
                "no ref may be recorded: " + refused);
        assertTrue(refused.env().contains("EDDI_VERSION=latest"), "no version may be recorded: " + refused);

        Run accepted = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), Map.of("STUB_HTTP_CODE", "200", "STUB_MONITORING_COMPOSE",
                monitoringCompose, "STUB_SUMS", composeSums + sha256("stub\n") + "  docs/monitoring/board.json"), false, installed);
        assertEquals(0, accepted.exit(), accepted.toString());
        assertEquals("stub\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8), accepted.toString());
        assertEquals("stub\n", Files.readString(eddiDir.resolve("docs/monitoring/board.json"), StandardCharsets.UTF_8),
                accepted.toString());
        assertTrue(accepted.config().contains("EDDI_BRANCH=" + STUB_TAG), accepted.toString());
    }

    /**
     * The GCP startup script (gcp/provision-vm.sh's STARTUP_SCRIPT heredoc) runs
     * install.sh as root. The block that downloads and checks it is extracted and
     * expanded the way that unquoted heredoc expands it, then run with a stub curl:
     * a mismatch stops the script before install.sh is invoked, a match invokes it.
     */
    @Test
    @DisplayName("the GCP startup script runs install.sh only when it matches the release's SHA256SUMS")
    void provisionerStartupRunsOnlyAVerifiedInstaller() throws Exception {
        Path bash = locateBash();
        assumeTrue(bash != null, "no non-WSL bash available; CI's ubuntu-latest runner has one");
        Path dir = sandbox("provisioner-installer");
        String sh = Files.readString(Path.of("gcp", "provision-vm.sh"), StandardCharsets.UTF_8).replace("\r\n", "\n");
        String first = "ALLOW_UNVERIFIED_INSTALLER=\"${p_allow_unverified}\"\n";
        int from = sh.indexOf(first);
        assertTrue(from > 0, "gcp/provision-vm.sh no longer sets ALLOW_UNVERIFIED_INSTALLER in the startup script");
        int to = sh.indexOf("\ntrap - EXIT\n", from);
        assertTrue(to > from, "the installer block no longer ends with `trap - EXIT`");
        String block = sh.substring(from, to + "\ntrap - EXIT\n".length());
        assertTrue(block.contains("bash \"\\${INSTALL_SH}\" ${p_flags}"), "the block no longer runs the downloaded install.sh");

        String installer = "echo INSTALLER_RAN \"$@\"\n";
        // Stubs first: mktemp ignores the /root path the VM uses, curl serves the
        // installer and a SHA256SUMS listing STUB_SHA for it.
        Files.writeString(dir.resolve("stubs.sh"), """
                #!/usr/bin/env bash
                set -euo pipefail
                mktemp() { command mktemp -d "$WORK/eddi-install.XXXXXX"; }
                curl() {
                  local out="" url=""
                  while [[ $# -gt 0 ]]; do
                    case "$1" in -o) out="$2"; shift ;; http*) url="$1" ;; esac
                    shift
                  done
                  case "$url" in
                    */install.sh) printf '%s\\n' 'echo INSTALLER_RAN "$@"' > "$out" ;;
                    */SHA256SUMS) [[ "${STUB_LIST:-ok}" == ok ]] || return 22; printf '%s  install.sh\\n' "$STUB_SHA" > "$out" ;;
                    */SHA256SUMS.sigstore.json) [[ "${STUB_BUNDLE:-ok}" == ok ]] || return 22; echo bundle > "$out" ;;
                    */cosign-linux-*) echo "not the pinned program" > "$out" ;;
                    *) return 22 ;;
                  esac
                }
                if [[ "${STUB_COSIGN:-ok}" != absent ]]; then
                  cosign() { echo "COSIGN $*"; [[ "${STUB_COSIGN:-ok}" == ok ]]; }
                fi
                """, StandardCharsets.US_ASCII);
        Files.writeString(dir.resolve("gen.sh"), "cat stubs.sh\np_allow_unverified=false\np_flags=--from-provisioner\n"
                + "cat <<STARTUP_SCRIPT\n" + block + "STARTUP_SCRIPT\n", StandardCharsets.US_ASCII);
        String base = "cd \"" + slashed(dir) + "\" && bash gen.sh > startup.sh && WORK=\"$PWD\" EDDI_BRANCH=9.8.7 ";

        Run mismatch = execute(bash, base + "STUB_SHA=" + "0".repeat(64) + " bash startup.sh", dir, null);
        assertNotEquals(0, mismatch.exit(), "a mismatching install.sh must stop the startup script: " + mismatch.output());
        assertTrue(mismatch.output().contains("does not match the release's SHA256SUMS"), mismatch.output());
        assertFalse(mismatch.output().contains("INSTALLER_RAN"), "install.sh ran despite the mismatch: " + mismatch.output());

        Run match = execute(bash, base + "STUB_SHA=" + sha256(installer) + " bash startup.sh", dir, null);
        assertEquals(0, match.exit(), match.output());
        assertTrue(match.output().contains("INSTALLER_RAN --from-provisioner"), "a matching install.sh must run: " + match.output());
        assertTrue(match.output().contains("signature of release 9.8.7 is valid"), match.output());

        // The list itself has to be signed by the release workflow at this tag.
        String signed = base + "STUB_SHA=" + sha256(installer) + " ";
        for (String broken : List.of("STUB_COSIGN=refuse", "STUB_COSIGN=absent", "STUB_BUNDLE=missing")) {
            Run refused = execute(bash, signed + broken + " bash startup.sh", dir, null);
            assertNotEquals(0, refused.exit(), broken + " must stop the startup script: " + refused.output());
            assertFalse(refused.output().contains("INSTALLER_RAN"), broken + ": " + refused.output());
        }
        // The opt-in is for releases that never had a usable list, not for these.
        execute(bash, "cd \"" + slashed(dir) + "\" && sed -i s/p_allow_unverified=false/p_allow_unverified=true/ gen.sh", dir, null);
        for (String broken : List.of("STUB_COSIGN=refuse", "STUB_COSIGN=absent", "STUB_BUNDLE=missing", "STUB_LIST=missing")) {
            Run refused = execute(bash, signed + broken + " bash startup.sh", dir, null);
            assertNotEquals(0, refused.exit(), broken + " must stop the startup script despite the opt-in: " + refused.output());
            assertFalse(refused.output().contains("INSTALLER_RAN"), broken + ": " + refused.output());
        }
        Run old = execute(bash, signed.replace("EDDI_BRANCH=9.8.7", "EDDI_BRANCH=6.4.0") + "STUB_LIST=missing bash startup.sh", dir, null);
        assertTrue(old.output().contains("INSTALLER_RAN"), "an old release without a list runs with the opt-in: " + old.output());
        // A branch needs no cosign itself, but later updates on the VM do.
        Run branch = execute(bash, signed.replace("EDDI_BRANCH=9.8.7", "EDDI_BRANCH=main") + "STUB_COSIGN=absent bash startup.sh", dir, null);
        assertEquals(0, branch.exit(), branch.output());
        assertTrue(branch.output().contains("cosign could not be installed") && branch.output().contains("INSTALLER_RAN"),
                "a branch install tries to install cosign and goes on without it: " + branch.output());
        // Releases before 6.6.0 were published without a signature.
        Run unsigned = execute(bash, signed.replace("EDDI_BRANCH=9.8.7", "EDDI_BRANCH=6.5.0") + "STUB_BUNDLE=missing bash startup.sh", dir, null);
        assertEquals(0, unsigned.exit(), unsigned.output());
        assertTrue(unsigned.output().contains("WARNING: release 6.5.0 predates signed checksums"), unsigned.output());
    }

    @Test
    @DisplayName("gcp create reports a finished setup only when EDDI answered, and fails when it did not")
    void provisionerReportsReadiness() throws Exception {
        String sh = Files.readString(Path.of("gcp", "provision-vm.sh"), StandardCharsets.UTF_8).replace("\r\n", "\n");
        StringBuilder functions = new StringBuilder();
        for (String name : List.of("wait_for_eddi", "print_success", "cmd_create")) {
            int start = sh.indexOf("\n" + name + "() {\n");
            functions.append(sh, start + 1, sh.indexOf("\n}\n", start) + 3);
        }
        String driver = functions + """
                CYAN=''
                for f in resolve_eddi_branch require_auth_or_public_ack check_prerequisites resolve_project resolve_source_ranges \\
                    print_config_summary maybe_reserve_static_ip setup_firewall_rules create_vm step; do eval "$f() { :; }"; done
                VM_NAME=vm
                ZONE=z
                GCP_PROJECT=p
                EXTERNAL_IP=192.0.2.1
                EDDI_PORT=7070
                WITH_AUTH=false
                WITH_MONITORING=false
                SETUP_HTTPS=false
                SOURCE_RANGES=192.0.2.0/24
                # Every wait counts as the whole budget.
                sleep() { SECONDS=$((SECONDS + 1000)); }
                curl() { [[ "$ANSWERS" == true ]]; }
                (NO_WAIT=false; ANSWERS=true; cmd_create; echo EXIT=0) | grep -E 'Setup Complete|does not answer|EXIT'
                (NO_WAIT=true; ANSWERS=false; cmd_create; echo EXIT=0) | grep -E 'Setup Complete|still installing|EXIT'
                (NO_WAIT=false; ANSWERS=false; cmd_create; echo EXIT=0) || echo FAILED
                """;
        Run run = InstallerScripts.runBash(sandbox("provisioner-ready"), driver);
        String out = run.output();
        assertTrue(out.startsWith("─── Setup Complete!"), out);
        String notWaited = out.substring(out.indexOf("EXIT=0") + 6);
        assertTrue(notWaited.stripLeading().startsWith("─── VM created; it is still installing"), out);
        String late = notWaited.substring(notWaited.indexOf("EXIT=0") + 6);
        assertTrue(late.contains("does not answer yet") && late.contains("FAIL: ") && late.contains("logs vm") && late.contains("FAILED"), out);
        assertFalse(late.contains("Setup Complete") || late.contains("EXIT=0"), out);
    }

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("eddi update replaces an empty directory at an asset path but never one with files in it")
    void cliUpdateRemovesOnlyAnEmptyAssetDirectory() throws Exception {
        String files = "COMPOSE_FILES=%1$s/docker-compose.yml %1$s/docker-compose.monitoring.yml\nEDDI_PORT=7070\nEDDI_HTTPS_PORT=7443\nEDDI_BRANCH=main\n";
        Map<String, String> monitoring = Map.of("STUB_HTTP_CODE", "200", "STUB_MONITORING_COMPOSE",
                "volumes: [./docs/monitoring/board.json:/etc/board.json]");
        Prepare savedFile = eddiDir -> {
            Files.writeString(eddiDir.resolve("docker-compose.monitoring.yml"), "services: {}\n", StandardCharsets.UTF_8);
            Path board = Files.createDirectories(eddiDir.resolve("docs/monitoring/board.json"));
            Files.writeString(board.resolve("saved.txt"), "keep me\n", StandardCharsets.UTF_8);
        };
        Path eddiDir = Path.of("target", "installer-ref", "eddi-cli", "eddi-home");

        Run refused = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), monitoring, false, savedFile);
        assertNotEquals(0, refused.exit(), refused.toString());
        assertTrue(refused.output().contains("is a directory with files in it"), refused.toString());
        assertEquals("keep me\n",
                Files.readString(eddiDir.resolve("docs/monitoring/board.json/saved.txt"), StandardCharsets.UTF_8),
                "a file inside the directory must survive: " + refused);
        assertEquals("services: {}\n", Files.readString(eddiDir.resolve("docker-compose.yml"), StandardCharsets.UTF_8),
                "nothing may be replaced: " + refused);

        Run replaced = cliUpdate(files, "EDDI_VERSION=latest\n", List.of(), monitoring, false, eddiHome -> {
            Files.writeString(eddiHome.resolve("docker-compose.monitoring.yml"), "services: {}\n", StandardCharsets.UTF_8);
            Files.createDirectories(eddiHome.resolve("docs/monitoring/board.json"));
        });
        assertEquals(0, replaced.exit(), replaced.toString());
        assertTrue(Files.isRegularFile(eddiDir.resolve("docs/monitoring/board.json")),
                "the empty directory Docker left must be replaced by the file: " + replaced);
    }

    /**
     * A file whose hash cannot be computed (sha256sum failing on it after the
     * startup probe passed) is refused like a mismatch, by the fresh install and by
     * the {@code eddi update} wrapper, instead of being installed unchecked.
     */
    @Test
    @DisplayName("both installers refuse a listed file whose checksum cannot be computed")
    void shellRefusesAFileItCannotHash() throws Exception {
        Path bash = locateBash();
        assumeTrue(bash != null, "no non-WSL bash available; CI's ubuntu-latest runner has one");
        Path dir = sandbox("unhashable");
        Files.writeString(dir.resolve("sums"), "0".repeat(64) + "  docker-compose.yml\n", StandardCharsets.US_ASCII);
        Files.writeString(dir.resolve("file"), "x\n", StandardCharsets.US_ASCII);
        Files.writeString(dir.resolve("driver.sh"), """
                set -u
                warn() { echo "WARN: $*"; }
                fail() { echo "FAIL: $*"; exit 1; }
                EDDI_BRANCH=9.8.7
                eval "$(sed -n -e '/^verify_download() {$/,/^}$/p' -e '/^_verify_download() {$/,/^}$/p' "$INSTALL_SH")"
                sha256_of() { return 1; }
                _sha256_of() { return 1; }
                RELEASE_CHECKSUMS=sums
                if _verify_download docker-compose.yml file; then echo WRAPPER_ACCEPTED; else echo WRAPPER_REFUSED; fi
                verify_download docker-compose.yml file
                echo FRESH_ACCEPTED
                """, StandardCharsets.US_ASCII);
        Run run = execute(bash, "cd \"" + slashed(dir) + "\" && INSTALL_SH=\"" + slashed(INSTALL_SH.toAbsolutePath())
                + "\" bash driver.sh", dir, null);
        assertTrue(run.output().contains("WRAPPER_REFUSED") && !run.output().contains("WRAPPER_ACCEPTED"),
                "eddi update must refuse a file it cannot hash: " + run.output());
        assertNotEquals(0, run.exit(), run.output());
        assertTrue(run.output().contains("FAIL: Cannot compute the checksum of docker-compose.yml")
                && !run.output().contains("FRESH_ACCEPTED"), "the fresh install must refuse it too: " + run.output());
    }

    /**
     * Save-VerifiedDownload moves the verified file onto its target. Where Docker
     * left a DIRECTORY (a bind-mount source that was missing), Move-Item would put
     * the file INTO it and report success; an empty one is replaced, one with files
     * is refused and left as it is.
     */
    @Test
    @DisplayName("install.ps1 replaces an empty directory at a download target but never one with files in it")
    void powerShellReplacesOnlyAnEmptyDirectory() throws Exception {
        Path pwsh = locateOnPath(WINDOWS ? "pwsh.exe" : "pwsh");
        assumeTrue(pwsh != null, "pwsh is not on PATH; CI's ubuntu-latest runner has it");
        String ps1 = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8).replace("\r\n", "\n");
        int start = ps1.indexOf("function Save-VerifiedDownload {");
        assertTrue(start >= 0, "install.ps1 no longer defines Save-VerifiedDownload");
        String function = ps1.substring(start, ps1.indexOf("\n}\n", start) + 3);
        Path dir = sandbox("save-verified-download");
        Files.writeString(dir.resolve("driver.ps1"),
                """
                        $ErrorActionPreference = 'Stop'
                        function Invoke-WebRequest { [CmdletBinding()] param($Uri, $OutFile, [switch]$UseBasicParsing) Set-Content -LiteralPath $OutFile -Value 'new' }
                        function Confirm-DownloadChecksum { param($RelativePath, $Path) }
                        function Write-Fail($msg) { throw $msg }
                        """
                        + function + """
                                $full = Join-Path $PSScriptRoot 'full'
                                New-Item -ItemType Directory -Path $full | Out-Null
                                Set-Content -LiteralPath (Join-Path $full 'saved.txt') -Value 'keep'
                                try { Save-VerifiedDownload -Uri 'https://x' -RelativePath 'docs/monitoring/a.json' -Target $full; 'FULL_ACCEPTED' }
                                catch { "FULL_REFUSED: $_" }
                                $empty = Join-Path $PSScriptRoot 'empty'
                                New-Item -ItemType Directory -Path $empty | Out-Null
                                Save-VerifiedDownload -Uri 'https://x' -RelativePath 'docs/monitoring/b.json' -Target $empty
                                if (Test-Path -LiteralPath $empty -PathType Leaf) { 'EMPTY_REPLACED' }
                                """,
                StandardCharsets.UTF_8);
        ProcessBuilder builder = new ProcessBuilder(pwsh.toString(), "-NoProfile", "-NonInteractive", "-File",
                dir.resolve("driver.ps1").toString());
        builder.redirectErrorStream(true);
        Run run = finish(builder.start(), null);
        assertTrue(run.output().contains("FULL_REFUSED") && run.output().contains("is a directory with files in it"), run.toString());
        assertEquals("keep", Files.readString(dir.resolve("full").resolve("saved.txt"), StandardCharsets.UTF_8).strip(),
                "the files in the directory must be left as they were: " + run);
        assertFalse(Files.exists(dir.resolve("full").resolve("a.json")) || Files.exists(dir.resolve("full").resolve("full.download")),
                "nothing may be moved into the directory: " + run);
        assertTrue(run.output().contains("EMPTY_REPLACED") && Files.isRegularFile(dir.resolve("empty")), run.toString());
    }

    @Test
    @DisplayName("eddi.cmd validates the ref without letting cmd.exe parse it")
    void cmdWrapperRefCheck() throws Exception {
        assumeTrue(WINDOWS, "eddi.cmd is a Windows batch file");
        // :check_ref exactly as install.ps1 writes it into eddi.cmd. It used to pipe
        // the value into findstr, and each side of a pipe is re-parsed by a child
        // cmd.exe: an `&` ran what followed it, and only the part before it was
        // checked, so a traversal hidden behind it was accepted too.
        String ps1 = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8).replace("\r\n", "\n");
        int start = ps1.indexOf("\n:check_ref\n");
        int bad = ps1.indexOf("\n:check_ref_bad\n", start);
        int end = ps1.indexOf("exit /b 1\n", bad);
        assertTrue(start >= 0 && bad > start && end > bad, "install.ps1 no longer writes a :check_ref subroutine into eddi.cmd");
        String subroutine = ps1.substring(start + 1, end + "exit /b 1\n".length());
        assertFalse(Pattern.compile("[^|]\\|\\s*findstr").matcher(subroutine).find(),
                "eddi.cmd's :check_ref pipes the ref into a child cmd.exe again");

        Path dir = sandbox("eddi-cmd");
        Path marker = dir.resolve("pwned.txt");
        String harness = "@echo off\nsetlocal EnableDelayedExpansion\ncall :check_ref || exit /b 1\necho ACCEPTED\nexit /b 0\n"
                + subroutine;
        Path script = dir.resolve("check-ref.cmd");
        Files.writeString(script, harness.replace("\n", "\r\n"), StandardCharsets.US_ASCII);

        List<String> refused = new ArrayList<>(TRAVERSALS);
        refused.addAll(List.of("x&echo pwned>\"" + marker + "\"&rem /../../../evil/repo/main",
                "x|echo pwned>\"" + marker + "\"", "a\"b", "a!PATH!b", "a b", "x^&y", "main;x"));
        for (String ref : refused) {
            Run run = runCmd(script, ref);
            assertNotEquals(0, run.exit(), "eddi.cmd accepted EDDI_BRANCH=" + ref + ". " + run);
            assertFalse(Files.exists(marker), "EDDI_BRANCH=" + ref + " ran a command inside eddi.cmd. " + run);
        }
        for (String ref : List.of("main", "6.5.0", "feature/x", "release-6.5", "dependabot/npm_and_yarn/x-1.2")) {
            Run run = runCmd(script, ref);
            assertEquals(0, run.exit(), "eddi.cmd refused the legitimate ref " + ref + ". " + run);
        }
    }

    private static Run runCmd(Path script, String ref) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("cmd.exe", "/d", "/c", script.toString());
        builder.redirectErrorStream(true);
        builder.environment().put("EDDI_BRANCH", ref);
        return finish(builder.start(), null);
    }

    @Test
    @DisplayName("install.ps1 resolves the ref the same way and refuses traversal")
    void powerShellResolvesTheRef() throws Exception {
        Path pwsh = locateOnPath(WINDOWS ? "pwsh.exe" : "pwsh");
        assumeTrue(pwsh != null, "pwsh is not on PATH; CI's ubuntu-latest runner has it");

        // HTTPS_PROXY at a closed port: PowerShell 7 honours it, so the release lookup
        // fails deterministically.
        Map<String, String> offline = Map.of("HTTPS_PROXY", "http://127.0.0.1:9");
        Run fallback = installPs1(pwsh, offline);
        assertEquals(0, fallback.exit(), fallback.toString());
        assertTrue(fallback.output().contains("Compose files:  main (fallback-main)"), fallback.toString());

        Run pinned = installPs1(pwsh, Map.of("EDDI_VERSION", "6.4.0", "HTTPS_PROXY", "http://127.0.0.1:9"));
        assertTrue(pinned.output().contains("Compose files:  6.4.0 (version)"), pinned.toString());

        for (String ref : TRAVERSALS) {
            Run run = installPs1(pwsh, Map.of("EDDI_BRANCH", ref, "HTTPS_PROXY", "http://127.0.0.1:9"));
            assertNotEquals(0, run.exit(), "install.ps1 accepted EDDI_BRANCH=" + ref + ". " + run);
        }
        String ps1 = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8);
        assertTrue(ps1.contains("EDDI_BRANCH_SOURCE=$EddiBranchSource"), "install.ps1 must record why it chose the ref");
        assertTrue(ps1.contains("call :check_ref || exit /b 1") && ps1.contains("releases/latest).tag_name"),
                "eddi.cmd must validate the ref and look `latest` up again on update");
    }

    record Run(int exit, String output, String config, String env) {
        @Override
        public String toString() {
            return "exit " + exit + "; output:\n" + output + (config.isEmpty() ? "" : "\n.eddi-config:\n" + config + "\n.env:\n" + env);
        }
    }

    private Run installSh(Map<String, String> env, boolean apiFails) throws Exception {
        Path bash = locateBash();
        assumeTrue(bash != null, "no non-WSL bash available; CI's ubuntu-latest runner has one");
        Path dir = sandbox("install-sh");
        writeCurlStub(dir);
        List<String> exports = new ArrayList<>();
        env.forEach((k, v) -> exports.add(k + "='" + v + "'"));
        String command = "cd \"" + slashed(dir) + "\" && export HOME=\"$PWD/home\" && unset EDDI_BRANCH EDDI_VERSION EDDI_DIR && "
                + "export PATH=\"$PWD/stub:$PATH\" STUB_API_FAIL=" + (apiFails ? 1 : 0) + " " + String.join(" ", exports)
                + " && bash \"" + slashed(INSTALL_SH.toAbsolutePath()) + "\" --dry-run < /dev/null";
        return execute(bash, command, dir, null);
    }

    private Run cliUpdate(String config, String env, List<String> args, Map<String, String> procEnv, boolean apiFails)
            throws Exception {
        return cliUpdate(config, env, args, procEnv, apiFails, eddiDir -> {
        });
    }

    /**
     * Lays out extra files in the sandboxed EDDI_DIR before {@code eddi update}
     * runs.
     */
    @FunctionalInterface
    private interface Prepare {
        void accept(Path eddiDir) throws IOException;
    }

    private Run cliUpdate(String config, String env, List<String> args, Map<String, String> procEnv, boolean apiFails,
                          Prepare prepare)
            throws Exception {
        Path bash = locateBash();
        assumeTrue(bash != null, "no non-WSL bash available; CI's ubuntu-latest runner has one");
        Path dir = sandbox("eddi-cli");
        writeCurlStub(dir);
        Files.writeString(dir.resolve("stub").resolve("docker"), """
                #!/usr/bin/env bash
                echo "DOCKER $* [EDDI_VERSION=${EDDI_VERSION:-}]"
                [[ "$*" != *" up -d" ]] || exit "${STUB_UP:-0}"
                """, StandardCharsets.US_ASCII);
        dir.resolve("stub").resolve("docker").toFile().setExecutable(true, false);
        // The stub curl writes "stub" as SHA256SUMS.sigstore.json, which a real cosign
        // on
        // the host PATH would reject, failing the update before any ref is checked. A
        // cosign the fixture controls shadows it, so the result never depends on what
        // the developer has installed.
        Files.writeString(dir.resolve("stub").resolve("cosign"), """
                #!/usr/bin/env bash
                echo "$*" >> "$(dirname "$0")/cosign.log"
                [[ "$1" != verify ]] || exit "${STUB_IMAGE_SIGNATURE:-0}"
                """, StandardCharsets.US_ASCII);
        dir.resolve("stub").resolve("cosign").toFile().setExecutable(true, false);
        // An mv that fails ONCE when its destination ends with STUB_MV_FAIL (a full
        // disk or
        // a locked file part-way through the replacement), and is the real mv
        // otherwise.
        Files.writeString(dir.resolve("stub").resolve("mv"), """
                #!/usr/bin/env bash
                for last; do :; done
                marker="$(dirname "$0")/mv.failed"
                if [[ -n "${STUB_MV_FAIL:-}" && "$last" == *"$STUB_MV_FAIL" && ! -e "$marker" ]]; then
                  : > "$marker"
                  echo "mv: cannot move to '$last': Permission denied" >&2
                  exit 1
                fi
                command -p mv "$@"
                """, StandardCharsets.US_ASCII);
        dir.resolve("stub").resolve("mv").toFile().setExecutable(true, false);

        String installer = Files.readString(INSTALL_SH, StandardCharsets.UTF_8);
        String open = "<< 'EDDI_CLI'\n";
        int start = installer.indexOf(open);
        assertTrue(start >= 0, "install.sh no longer writes the eddi wrapper from an 'EDDI_CLI' heredoc");
        int end = installer.indexOf("\nEDDI_CLI\n", start);
        Path eddiDir = Files.createDirectories(dir.resolve("eddi-home"));
        Files.writeString(eddiDir.resolve("eddi"), installer.substring(start + open.length(), end + 1), StandardCharsets.UTF_8);
        Files.writeString(eddiDir.resolve("docker-compose.yml"), "services: {}\n", StandardCharsets.UTF_8);
        Files.writeString(eddiDir.resolve(".eddi-config"), config.formatted(slashed(eddiDir)), StandardCharsets.UTF_8);
        Files.writeString(eddiDir.resolve(".env"), env, StandardCharsets.UTF_8);
        prepare.accept(eddiDir);

        List<String> exports = new ArrayList<>();
        procEnv.forEach((k, v) -> exports.add(k + "='" + v + "'"));
        String command = "cd \"" + slashed(dir) + "\" && unset EDDI_BRANCH EDDI_VERSION && export EDDI_DIR=\"$PWD/eddi-home\" "
                + "PATH=\"$PWD/stub:$PATH\" STUB_API_FAIL=" + (apiFails ? 1 : 0) + " " + String.join(" ", exports)
                + " && bash eddi-home/eddi update " + String.join(" ", args) + " < /dev/null";
        return execute(bash, command, dir, eddiDir);
    }

    private Run installPs1(Path pwsh, Map<String, String> env) throws Exception {
        Path dir = sandbox("install-ps1");
        ProcessBuilder builder = new ProcessBuilder(pwsh.toString(), "-NoProfile", "-NonInteractive", "-File",
                INSTALL_PS1.toAbsolutePath().toString(), "-DryRun");
        builder.redirectErrorStream(true);
        builder.environment().remove("EDDI_BRANCH");
        builder.environment().remove("EDDI_VERSION");
        builder.environment().put("EDDI_DIR", dir.resolve("eddi-home").toString());
        builder.environment().putAll(env);
        // .NET reads either spelling; set the lowercase one too so an inherited value
        // cannot win.
        if (env.containsKey("HTTPS_PROXY")) {
            builder.environment().put("https_proxy", env.get("HTTPS_PROXY"));
            builder.environment().remove("NO_PROXY");
            builder.environment().remove("no_proxy");
        }
        return finish(builder.start(), null);
    }

    /**
     * Security review 2026-10-17, L8: every file the installers download at install
     * time is checked against the release's SHA256SUMS before it is used, and the
     * release job publishes that asset. Text-level, so a new download added without
     * the check fails here rather than shipping unverified.
     */
    @Test
    @DisplayName("every install-time download is checked against the release's SHA256SUMS")
    void everyDownloadIsChecksumVerified() throws IOException {
        String shell = Files.readString(INSTALL_SH, StandardCharsets.UTF_8).replace("\r\n", "\n");
        String resolve = shell.substring(shell.indexOf("resolve_compose_files() {"),
                shell.indexOf("\n}\n", shell.indexOf("resolve_compose_files() {")));
        assertTrue(resolve.indexOf("load_release_checksums") < resolve.indexOf("if curl "), "install.sh must load the checksums before downloading");
        var shellDownloads = Pattern
                .compile("if curl -fsSL \"\\$\\{(\\w+)\\}\" -o \"\\$(\\w+)\"; then\\n\\s+verify_download \"\\$(\\w+)\" \"\\$(\\w+)\"")
                .matcher(resolve);
        int verified = 0;
        while (shellDownloads.find()) {
            assertEquals(shellDownloads.group(2), shellDownloads.group(4), "verify_download must check the file just written");
            verified++;
        }
        // The monitoring files are fetched with the HTTP status (an optional
        // provisioning file is
        // skipped only on a 404) into a temp file, and verified before they replace the
        // target.
        var statusDownloads = Pattern
                .compile(
                        "curl -sSL -w '%\\{http_code\\}' -o \"\\$(\\w+)\" \"\\$\\{\\w+\\}\"[^\\n]*\\n\\s+if \\[\\[[^\\n]*\\]\\]; then\\n\\s+verify_download \"\\$\\w+\" \"\\$(\\w+)\"")
                .matcher(resolve);
        while (statusDownloads.find()) {
            assertEquals(statusDownloads.group(1), statusDownloads.group(2), "verify_download must check the file just written");
            verified++;
        }
        assertEquals(resolve.split("curl -fsSL", -1).length - 1 + resolve.split("curl -sSL -w", -1).length - 1, verified,
                "install.sh: every curl download in resolve_compose_files must be followed by verify_download");
        assertTrue(verified >= 3, "expected the compose, monitoring and Keycloak downloads, found " + verified);

        String ps = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8).replace("\r\n", "\n");
        String getCompose = ps.substring(ps.indexOf("function Get-ComposeFiles {"),
                ps.indexOf("\n}\n", ps.indexOf("function Get-ComposeFiles {")));
        assertTrue(getCompose.contains("Initialize-ReleaseChecksums"), "install.ps1 must load the checksums before downloading");
        // Every download in Get-ComposeFiles goes through Save-VerifiedDownload, which
        // writes to a temporary path, verifies it and only then moves it into place —
        // a mismatch never replaces a file that is already installed.
        assertFalse(getCompose.contains("Invoke-WebRequest"),
                "install.ps1: Get-ComposeFiles must download through Save-VerifiedDownload, never Invoke-WebRequest directly");
        int psVerified = getCompose.split("Save-VerifiedDownload -Uri ", -1).length - 1;
        assertTrue(psVerified >= 3, "expected the compose, monitoring and Keycloak downloads, found " + psVerified);
        String saveVerified = ps.substring(ps.indexOf("function Save-VerifiedDownload {"),
                ps.indexOf("\n}\n", ps.indexOf("function Save-VerifiedDownload {")));
        assertTrue(Pattern.compile("Invoke-WebRequest -Uri \\$Uri -OutFile \\$temporary [^\\n]*\\n\\s+"
                + "Confirm-DownloadChecksum -RelativePath \\$RelativePath -Path \\$temporary\\n[\\s\\S]*?"
                + "Move-Item -Path \\$temporary -Destination \\$Target").matcher(saveVerified).find(),
                "Save-VerifiedDownload must download to the temporary path, verify that path, then move it to the target");

        String ci = Files.readString(Path.of(".github", "workflows", "ci.yml"), StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(ci.contains("> SHA256SUMS") && ci.contains("files: |\n            SHA256SUMS\n"),
                "the release job must generate SHA256SUMS and attach it to the GitHub release");
    }

    private static final String SIGNER_IDENTITY_PREFIX = "https://github.com/labsai/EDDI/.github/workflows/ci.yml@refs/tags/";
    private static final String SIGNER_ISSUER = "https://token.actions.githubusercontent.com";

    /**
     * Security review 2026-10-17, leftover 3: SHA256SUMS only proves the downloads
     * match whatever list the release carries, so it is signed. The release job
     * signs it keyless (the image's identity setup: OIDC token, Fulcio, Rekor),
     * verifies the bundle against the identity the installers will demand, and
     * attaches it; both installers check it — before trusting any hash in the list
     * — whenever cosign is installed.
     */
    @Test
    @DisplayName("the release signs SHA256SUMS with cosign keyless and both installers verify it against the release workflow")
    void checksumListIsSignedAndVerified() throws IOException {
        String ci = Files.readString(Path.of(".github", "workflows", "ci.yml"), StandardCharsets.UTF_8).replace("\r\n", "\n");
        String release = ci.substring(ci.indexOf("\n  release:\n"), ci.indexOf("body: |", ci.indexOf("\n  release:\n")));
        assertTrue(release.contains("id-token: write"), "the release job needs id-token: write to sign keyless");
        assertTrue(release.contains("uses: sigstore/cosign-installer@"), "the release job must install cosign");
        assertTrue(release.contains("cosign sign-blob --yes --bundle SHA256SUMS.sigstore.json SHA256SUMS"),
                "the release job must sign SHA256SUMS into a Sigstore bundle");
        assertTrue(release.contains("SIGNER_IDENTITY: https://github.com/${{ github.repository }}/.github/workflows/ci.yml@${{ github.ref }}")
                && release.contains("cosign verify-blob --bundle SHA256SUMS.sigstore.json")
                && release.contains("--certificate-oidc-issuer " + SIGNER_ISSUER),
                "the release job must verify the bundle against the identity the installers demand before publishing it");
        assertTrue(release.contains("files: |\n            SHA256SUMS\n            SHA256SUMS.sigstore.json\n"),
                "the bundle must be attached to the GitHub release next to SHA256SUMS");

        String shell = Files.readString(INSTALL_SH, StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(shell.contains("RELEASE_SIGNER_IDENTITY_PREFIX=\"" + SIGNER_IDENTITY_PREFIX + "\"")
                && shell.contains("RELEASE_SIGNER_ISSUER=\"" + SIGNER_ISSUER + "\""),
                "install.sh must pin the release workflow identity and the GitHub Actions issuer");
        String load = shell.substring(shell.indexOf("load_release_checksums() {"));
        assertTrue(load.indexOf("verify_release_checksums_signature \"$sums\"") > 0
                && load.indexOf("verify_release_checksums_signature \"$sums\"") < load.indexOf("RELEASE_CHECKSUMS=\"$sums\""),
                "install.sh must verify the signature BEFORE it trusts the list");

        String ps = Files.readString(INSTALL_PS1, StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(ps.contains("$script:ReleaseSignerIdentityPrefix = \"" + SIGNER_IDENTITY_PREFIX + "\"")
                && ps.contains("$script:ReleaseSignerIssuer = \"" + SIGNER_ISSUER + "\""),
                "install.ps1 must pin the release workflow identity and the GitHub Actions issuer");
        String init = ps.substring(ps.indexOf("function Initialize-ReleaseChecksums {"));
        assertTrue(init.indexOf("Confirm-ReleaseChecksumsSignature -Bytes $bytes") > 0
                && init.indexOf("Confirm-ReleaseChecksumsSignature -Bytes $bytes") < init.indexOf("$script:ReleaseChecksums = $table"),
                "install.ps1 must verify the signature BEFORE it trusts the list");
        String confirm = ps.substring(ps.indexOf("function Confirm-ReleaseChecksumsSignature {"),
                ps.indexOf("\n}\n", ps.indexOf("function Confirm-ReleaseChecksumsSignature {")));
        assertTrue(confirm.contains("& cosign verify-blob --bundle $bundleFile") && confirm.contains("Write-Fail"),
                "install.ps1 must run cosign verify-blob and refuse a list that does not verify");
    }

    /**
     * The shell half, executed: install.sh's own functions with a stub curl and a
     * stub cosign. Without cosign exactly one warning; with cosign the exact
     * identity and issuer are demanded, a verified list is used, and a list that
     * fails verification stops the install.
     */
    @Test
    @DisplayName("install.sh checks the SHA256SUMS signature only when cosign is installed, and refuses a bad one")
    void shellVerifiesTheChecksumSignature() throws Exception {
        Path bash = locateBash();
        assumeTrue(bash != null, "no non-WSL bash available; CI's ubuntu-latest runner has one");
        Path dir = sandbox("sums-signature");
        writeCurlStub(dir);
        Path cosignDir = Files.createDirectories(dir.resolve("cosign"));
        Path cosign = cosignDir.resolve("cosign");
        Files.writeString(cosign, """
                #!/usr/bin/env bash
                printf '%s\\n' "$@" > "$(dirname "$0")/cosign.args"
                exit "${STUB_COSIGN_EXIT:-0}"
                """, StandardCharsets.US_ASCII);
        cosign.toFile().setExecutable(true, false);
        Path driver = dir.resolve("driver.sh");
        Files.writeString(driver, """
                set -u
                warn() { echo "WARN: $*"; }
                info() { echo "INFO: $*"; }
                fail() { echo "FAIL: $*"; exit 1; }
                EDDI_BRANCH="${STUB_BRANCH:-9.8.7}"
                export PATH="$(pwd)/stub${WITH_COSIGN:+:$(pwd)/cosign}:/usr/bin:/bin"
                if [[ -z "${WITH_COSIGN:-}" ]] && command -v cosign >/dev/null; then echo REAL_COSIGN; exit 0; fi
                eval "$(sed -n -e '/^RELEASE_CHECKSUMS=""$/,/^RELEASE_SIGNER_ISSUER=/p' \\
                  -e '/^sha256_of() {$/,/^}$/p' \\
                  -e '/^release_is_signed() {$/,/^}$/p' \\
                  -e '/^verify_release_checksums_signature() {$/,/^}$/p' \\
                  -e '/^load_release_checksums() {$/,/^}$/p' "$INSTALL_SH")"
                load_release_checksums
                echo "LOADED=${RELEASE_CHECKSUMS:+yes}"
                """, StandardCharsets.US_ASCII);
        String base = "cd \"" + slashed(dir) + "\" && INSTALL_SH=\"" + slashed(INSTALL_SH.toAbsolutePath()) + "\" ";

        Run without = execute(bash, base + "bash driver.sh", dir, null);
        assumeTrue(!without.output().contains("REAL_COSIGN"), "a real cosign is installed system-wide");
        assertEquals(0, without.exit(), without.output());
        assertEquals(1, without.output().lines().filter(line -> line.contains("cosign is not installed")).count(),
                "without cosign there must be exactly one warning line: " + without.output());
        assertTrue(without.output().contains("LOADED=yes"), "the checksums are still used: " + without.output());

        String withCosign = base + "WITH_COSIGN=1 ";
        Run verified = execute(bash, withCosign + "bash driver.sh", dir, null);
        assertEquals(0, verified.exit(), verified.output());
        assertTrue(verified.output().contains("SHA256SUMS signature verified") && verified.output().contains("LOADED=yes"),
                verified.output());
        assertTrue(verified.output().contains("/releases/download/9.8.7/SHA256SUMS.sigstore.json"),
                "the bundle must be fetched from the same release: " + verified.output());
        List<String> args = Files.readAllLines(cosignDir.resolve("cosign.args"), StandardCharsets.UTF_8);
        assertEquals("verify-blob", args.getFirst());
        assertEquals(SIGNER_IDENTITY_PREFIX + "9.8.7", args.get(args.indexOf("--certificate-identity") + 1),
                "the certificate must name the release workflow at exactly this tag: " + args);
        assertEquals(SIGNER_ISSUER, args.get(args.indexOf("--certificate-oidc-issuer") + 1));

        Run refused = execute(bash, withCosign + "STUB_COSIGN_EXIT=1 bash driver.sh", dir, null);
        assertNotEquals(0, refused.exit(), refused.output());
        assertTrue(refused.output().contains("FAIL: The SHA256SUMS of release 9.8.7 is not signed")
                && !refused.output().contains("LOADED="), "a list that fails verification must stop the install: " + refused.output());

        Run missing = execute(bash, withCosign + "STUB_FAIL_URL=SHA256SUMS.sigstore.json bash driver.sh", dir, null);
        assertNotEquals(0, missing.exit(), missing.output());
        assertTrue(missing.output().contains("should carry SHA256SUMS.sigstore.json") && !missing.output().contains("LOADED="),
                "a release from the first signed one on with no bundle must be refused, not taken for an old"
                        + " unsigned one: " + missing.output());

        Run unsigned = execute(bash, withCosign + "STUB_BRANCH=6.5.0 STUB_FAIL_URL=SHA256SUMS.sigstore.json bash driver.sh", dir,
                null);
        assertEquals(0, unsigned.exit(), unsigned.output());
        assertTrue(unsigned.output().contains("predates signed checksums") && unsigned.output().contains("LOADED=yes"),
                "a release from before the first signed one is used unsigned, with a warning: " + unsigned.output());

        Run noSums = execute(bash, base + "STUB_FAIL_URL=SHA256SUMS bash driver.sh", dir, null);
        assertNotEquals(0, noSums.exit(), noSums.output());
        assertTrue(noSums.output().contains("should publish SHA256SUMS") && !noSums.output().contains("LOADED="),
                "a signed release without its checksum list must be refused even without cosign: " + noSums.output());
        Run oldNoSums = execute(bash, base + "STUB_BRANCH=6.5.0 STUB_FAIL_URL=SHA256SUMS bash driver.sh", dir, null);
        assertEquals(0, oldNoSums.exit(), oldNoSums.output());
        assertTrue(oldNoSums.output().contains("publishes no SHA256SUMS"), oldNoSums.output());

        Run candidate = execute(bash, withCosign + "STUB_BRANCH=6.6.0-RC1 STUB_FAIL_URL=SHA256SUMS.sigstore.json bash driver.sh",
                dir, null);
        assertNotEquals(0, candidate.exit(), "a pre-release of the first signed version is signed too: " + candidate.output());
    }

    /**
     * A curl that answers the releases API with {@link #STUB_TAG} (or fails like an
     * unreachable host when STUB_API_FAIL=1), writes "stub" for any {@code -o}
     * download, and logs every URL it was asked for to stub/curl.log.
     */
    private static void writeCurlStub(Path dir) throws IOException {
        Path stub = Files.createDirectories(dir.resolve("stub"));
        Path curl = stub.resolve("curl");
        Files.writeString(curl, """
                #!/usr/bin/env bash
                out=""; url=""; w=""; head=""
                while [[ $# -gt 0 ]]; do
                  case "$1" in
                    -o) out="$2"; shift ;;
                    -w) w=1; shift ;;
                    -H|--max-time) shift ;;
                    -I) head=1 ;;
                    http*) url="$1" ;;
                  esac
                  shift
                done
                echo "$url" >> "$(dirname "$0")/curl.log"
                if [[ -n "${STUB_FAIL_URL:-}" && "$url" == *"$STUB_FAIL_URL"* ]]; then
                  echo "curl: (22) The requested URL returned error: 404" >&2; exit 22
                fi
                if [[ -n "${STUB_404_URL:-}" && "$url" == *"$STUB_404_URL" ]]; then
                  # A plain 404 (no -f): curl succeeds, writes no file and reports the status.
                  if [[ -n "$w" ]]; then printf '404'; fi
                  exit 0
                fi
                case "$url" in
                  *auth.docker.io/token*) echo '{"token":"anonymous","expires_in":300}' ;;
                  *registry-1.docker.io*)
                    if [[ -n "$head" ]]; then printf 'HTTP/2 200\\r\\ndocker-content-digest: %%s\\r\\n\\r\\n' "${STUB_DIGEST-%s}"; fi ;;
                  *api.github.com*)
                    if [[ "$STUB_API_FAIL" == "1" ]]; then echo "curl: (6) Could not resolve host" >&2; exit 6; fi
                    printf '{\\n  "url": "https://api.github.com/x",\\n  "tag_name": "%s",\\n  "prerelease": false\\n}\\n' "%s" ;;
                  *docker-compose.monitoring.yml)
                    if [[ -n "$out" ]]; then printf '%%s\\n' "${STUB_MONITORING_COMPOSE:-stub}" > "$out"; fi ;;
                  */SHA256SUMS)
                    if [[ -n "$out" ]]; then printf '%%s\\n' "${STUB_SUMS:-stub}" > "$out"; fi ;;
                  *) if [[ -n "$out" ]]; then echo stub > "$out"; fi ;;
                esac
                if [[ -n "$w" && -n "${STUB_HTTP_CODE:-}" ]]; then printf '%%s' "$STUB_HTTP_CODE"; fi
                exit 0
                """.formatted(IMAGE_DIGEST, "%s", STUB_TAG), StandardCharsets.US_ASCII);
        curl.toFile().setExecutable(true, false);
    }

    static Run execute(Path bash, String command, Path dir, Path eddiDir) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(bash.toString(), "-c", command);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        Run run = finish(process, eddiDir);
        Path log = dir.resolve("stub").resolve("curl.log");
        String fetched = Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
        return new Run(run.exit(), run.output() + "\n[curl log]\n" + fetched, run.config(), run.env());
    }

    static Run finish(Process process, Path eddiDir) throws Exception {
        String output;
        try (var stream = process.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (!process.waitFor(2, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("the installer did not finish; it printed:\n" + output);
        }
        String config = eddiDir == null ? "" : Files.readString(eddiDir.resolve(".eddi-config"), StandardCharsets.UTF_8);
        String env = eddiDir == null ? "" : Files.readString(eddiDir.resolve(".env"), StandardCharsets.UTF_8);
        return new Run(process.exitValue(), output, config, env);
    }

    static Path sandbox(String name) throws IOException {
        Path dir = Path.of("target", "installer-ref", name).toAbsolutePath();
        if (Files.exists(dir)) {
            try (var walk = Files.walk(dir)) {
                walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> p.toFile().delete());
            }
        }
        return Files.createDirectories(dir);
    }

    static String slashed(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    /**
     * Git for Windows' bash; System32\bash.exe is the WSL launcher and cannot see
     * these files.
     */
    static Path locateBash() {
        if (!WINDOWS) {
            return locateOnPath("bash");
        }
        for (String programFiles : List.of("ProgramFiles", "ProgramW6432", "ProgramFiles(x86)")) {
            String root = System.getenv(programFiles);
            if (root == null) {
                continue;
            }
            Path candidate = Path.of(root, "Git", "bin", "bash.exe");
            if (Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        Path onPath = locateOnPath("bash.exe");
        return onPath != null && !onPath.toString().toLowerCase(Locale.ROOT).contains("system32") ? onPath : null;
    }

    static Path locateOnPath(String executable) {
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String entry : path.split(Pattern.quote(File.pathSeparator))) {
            if (entry.isBlank()) {
                continue;
            }
            try {
                Path candidate = Path.of(entry, executable);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate;
                }
            } catch (InvalidPathException ignored) {
                // A PATH entry that is not a path cannot hold the executable.
            }
        }
        return null;
    }
}
