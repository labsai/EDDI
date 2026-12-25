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

    private static void checkOutput(String output) {
        String text = output.replace("\r\n", "\n");
        String byDefault = text.substring(text.indexOf("default"), text.indexOf("local\n["));
        assertEquals(3, byDefault.split("\\[\\]", -1).length, "both calls must resolve to nothing: " + text);
        assertEquals(2, byDefault.split("EDDI_LOCAL_FILES=true", -1).length, "the notice names the opt-in, once: " + text);
        assertTrue(text.contains("local\n[docker-compose.yml]\n[]\noptin\n[docker-compose.yml]"), text);
    }
}
