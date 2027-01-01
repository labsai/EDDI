/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static ai.labs.eddi.deploy.InstallerReleaseRefTest.sandbox;
import static ai.labs.eddi.deploy.InstallerReleaseRefTest.slashed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The installers download every compose and support file and compare it with
 * the release's checksums. A file of the same name beside the script (a
 * downloads folder, an old checkout) is used only when the caller asks for it.
 */
class InstallerLocalFilesTest {

    @Test
    @DisplayName("install.sh uses files beside itself only with --local or EDDI_LOCAL_FILES=true, and says so otherwise")
    void shellUsesNeighbouringFilesOnRequest() throws Exception {
        Path dir = sandbox("local-files-sh");
        Files.writeString(dir.resolve("docker-compose.yml"), "services: {}\n", StandardCharsets.UTF_8);
        String driver = InstallerScripts.shFunctions("local_file_source") + """
                SCRIPT_DIR="$PWD" LOCAL_FILES_NOTED=false
                EDDI_LOCAL_FILES=''
                show() { local_file_source "$1"; echo "[${LOCAL_FILE_SOURCE##*/}]"; }
                echo default; LOCAL_IMAGE=false; show docker-compose.yml; show docker-compose.yml
                echo local; LOCAL_IMAGE=true; show docker-compose.yml; show missing.yml
                echo optin; LOCAL_IMAGE=false; EDDI_LOCAL_FILES=true; show docker-compose.yml
                """;
        var run = InstallerScripts.runBash(dir, driver);
        assertEquals(0, run.exit(), run.toString());
        checkOutput(run.output());

        String sh = InstallerScripts.read(InstallerScripts.INSTALL_SH).replace(InstallerScripts.shFunctions("local_file_source"), "");
        assertFalse(sh.contains("$SCRIPT_DIR/$") || sh.contains("$SCRIPT_DIR/keycloak"),
                "every neighbouring file must be resolved by local_file_source");
    }

    @Test
    @DisplayName("install.ps1 uses files beside itself only with -Local or EDDI_LOCAL_FILES=true, and says so otherwise")
    void powerShellUsesNeighbouringFilesOnRequest() throws Exception {
        Path dir = sandbox("local-files-ps1");
        Files.writeString(dir.resolve("docker-compose.yml"), "services: {}\n", StandardCharsets.UTF_8);
        String driver = InstallerScripts.psFunctions("Get-LocalFileSource(") + """
                $env:EDDI_LOCAL_FILES = ''
                $ScriptDir = '%s'
                function Show($f) { $script:found = Get-LocalFileSource $ScriptDir $f; "[$(if ($found) { Split-Path $found -Leaf })]" }
                'default'; $Local = $false; Show 'docker-compose.yml'; Show 'docker-compose.yml'
                'local'; $Local = $true; Show 'docker-compose.yml'; Show 'missing.yml'
                'optin'; $Local = $false; $env:EDDI_LOCAL_FILES = 'true'; Show 'docker-compose.yml'
                """.formatted(slashed(dir));
        var run = InstallerScripts.runPowerShell(dir, driver);
        assertEquals(0, run.exit(), run.toString());
        checkOutput(run.output());

        String files = InstallerScripts.psFunctions("Get-ComposeFiles {");
        assertFalse(files.matches("(?s).*Join-Path -Path \\$ScriptDir -ChildPath \\$\\w*f\\b.*"),
                "every neighbouring file must be resolved by Get-LocalFileSource");
    }

    @Test
    @DisplayName("the checksum list is fetched for a download, and not when every file lies beside the installer")
    void checksumListOnlyForDownloads() throws Exception {
        Path dir = sandbox("local-files-list");
        Files.writeString(dir.resolve("docker-compose.yml"), "services: {}\n", StandardCharsets.UTF_8);
        var sh = InstallerScripts.runBash(dir, InstallerScripts.shFunctions("local_file_source", "resolve_compose_files") + """
                SCRIPT_DIR="$PWD"
                LOCAL_FILES_NOTED=false
                LOCAL_IMAGE=false
                WITH_MONITORING=false
                WITH_AUTH=false
                COMPOSE_BASE_URL=https://example.invalid
                EDDI_BRANCH=9.8.7
                load_release_checksums() { echo LIST; }
                ensure_mongo_root_password() { :; }
                verify_download() { echo "VERIFIED $1"; }
                curl() { echo DOWNLOAD; }
                install() { exit 0; }
                echo beside
                EDDI_LOCAL_FILES=true
                (EDDI_DIR=$PWD/one; resolve_compose_files)
                echo missing
                (EDDI_DIR=$PWD/two; DB_CHOICE=2; resolve_compose_files)
                """);
        assertEquals(0, sh.exit(), sh.toString());
        checkList(sh.output());

        var ps = InstallerScripts.runPowerShell(dir, InstallerScripts.psFunctions("Get-LocalFileSource(", "Get-ComposeFiles {") + """
                $Local = $false; $WithAuth = $false; $WithMonitoring = $false
                $ComposeBaseUrl = 'https://example.invalid'; $EddiBranch = '9.8.7'; $env:EDDI_LOCAL_FILES = 'true'
                function Initialize-ReleaseChecksums { Write-Host 'LIST' }
                function Resolve-MongoRootCredential { }
                function Save-VerifiedDownload { param($Uri, $RelativePath, $Target) Write-Host 'DOWNLOAD'; Write-Host "VERIFIED $RelativePath" }
                function Initialize-SensitiveFile($p) { throw 'STOP' }
                function Set-Content { throw 'STOP' }
                function Show-Files { try { Get-ComposeFiles } catch { if ($_.Exception.Message -ne 'STOP') { throw } } }
                $script:ComposeFiles = @()
                Write-Host 'beside'; $Database = 'mongodb'; $EddiDir = Join-Path $PSScriptRoot 'three'; Show-Files
                Write-Host 'missing'; $Database = 'postgres'; $EddiDir = Join-Path $PSScriptRoot 'four'; Show-Files
                """);
        assertEquals(0, ps.exit(), ps.toString());
        checkList(ps.output());

        // A refused list has to end the install, so it may not be fetched inside a
        // block whose handler carries on (the login theme, an optional dashboard).
        String files = InstallerScripts.psFunctions("Get-ComposeFiles {");
        assertEquals(files.split("Save-VerifiedDownload -Uri ", -1).length,
                files.split("Initialize-ReleaseChecksums\\n +try \\{\\n +Save-VerifiedDownload -Uri ", -1).length, "install.ps1");
        String shell = InstallerScripts.shFunctions("resolve_compose_files");
        assertEquals(shell.split("curl -", -1).length, shell.split("\\n +load_release_checksums\\n", -1).length, "install.sh");
    }

    @Test
    @DisplayName("without the network, EDDI_LOCAL_FILES=true starts the images already on the machine; otherwise a failed pull stops")
    void localImagesWhenThePullFails() throws Exception {
        Path dir = sandbox("local-files-images");
        var sh = InstallerScripts.runBash(dir, InstallerScripts.shFunctions("pull_images", "start_eddi") + """
                IMAGE_PIN=""
                section() { :; }
                compose_cmd() { echo "COMPOSE $1" >&2; [[ "$1" != pull ]]; }
                LOCAL_IMAGE=false
                WITH_AUTH=false
                EDDI_PORT=7070
                EDDI_HTTPS_PORT=7443
                EDDI_DIR=$PWD
                EDDI_BIND=''
                echo offline
                (EDDI_LOCAL_FILES=true; start_eddi; echo "STARTED=$CONTAINERS_STARTED")
                echo usual
                (EDDI_LOCAL_FILES=''; start_eddi; echo "STARTED=$CONTAINERS_STARTED") || echo STOPPED
                """);
        assertEquals(0, sh.exit(), sh.toString());
        checkPull(sh.output());

        var ps = InstallerScripts.runPowerShell(dir, InstallerScripts.psFunctions("Start-Eddi {") + """
                function Write-Section($t) { }
                function docker { if ($args -contains 'pull') { $global:LASTEXITCODE = 1 } else { $global:LASTEXITCODE = 0 } }
                $Local = $false; $WithAuth = $false; $EddiDir = $PSScriptRoot; $ComposeFiles = @('docker-compose.yml')
                $EddiPort = 7070; $EddiHttpsPort = 7443; $env:EDDI_BIND = ''
                'offline'; $env:EDDI_LOCAL_FILES = 'true'; Start-Eddi; "STARTED=$($script:ContainersStarted)".ToLower().Replace('started', 'STARTED')
                'usual'; $env:EDDI_LOCAL_FILES = ''; try { Start-Eddi } catch { "FAIL: $($_.Exception.Message)"; 'STOPPED' }
                """);
        assertEquals(0, ps.exit(), ps.toString());
        checkPull(ps.output());
    }

    private static void checkPull(String output) {
        String offline = output.substring(output.indexOf("offline"), output.indexOf("usual"));
        String usual = output.substring(output.indexOf("usual"));
        assertTrue(offline.contains("WARN: Could not pull the images") && offline.contains("STARTED=true"), output);
        assertTrue(usual.contains("FAIL: Failed to pull images") && usual.contains("STOPPED") && !usual.contains("STARTED="), output);
    }

    private static void checkList(String output) {
        String text = output.replace("\r\n", "\n");
        String beside = text.substring(text.indexOf("beside\n"), text.indexOf("missing\n"));
        assertFalse(beside.contains("LIST") || beside.contains("DOWNLOAD"), "nothing to download, so no list: " + text);
        String missing = text.substring(text.indexOf("missing\n"));
        assertTrue(missing.contains("LIST") && missing.indexOf("LIST") < missing.indexOf("DOWNLOAD")
                && missing.contains("VERIFIED docker-compose.postgres-only.yml"), "a missing file is downloaded and checked: " + text);
    }

    private static void checkOutput(String output) {
        String text = output.replace("\r\n", "\n");
        String byDefault = text.substring(text.indexOf("default"), text.indexOf("local\n["));
        assertEquals(3, byDefault.split("\\[\\]", -1).length, "both calls must resolve to nothing: " + text);
        assertEquals(2, byDefault.split("EDDI_LOCAL_FILES=true", -1).length, "the notice names the opt-in, once: " + text);
        assertTrue(text.contains("local\n[docker-compose.yml]\n[]\noptin\n[docker-compose.yml]"), text);
    }
}
