/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs single functions of install.sh and install.ps1 without installing. */
final class InstallerScripts {

    static final Path INSTALL_SH = Path.of("install.sh");
    static final Path INSTALL_PS1 = Path.of("install.ps1");

    private InstallerScripts() {
    }

    static String read(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** The named functions of install.ps1, as script text. */
    static String psFunctions(String... names) throws IOException {
        String ps1 = read(INSTALL_PS1);
        StringBuilder out = new StringBuilder();
        for (String name : names) {
            out.append(InstallerReleaseRefTest.psFunction(ps1, "function " + name)).append('\n');
        }
        return out.toString();
    }

    /** The named functions of install.sh, as script text. */
    static String shFunctions(String... names) throws IOException {
        String sh = read(INSTALL_SH);
        StringBuilder out = new StringBuilder();
        for (String name : names) {
            int start = sh.indexOf("\n" + name + "() {\n");
            assertTrue(start >= 0, "install.sh no longer declares " + name + "()");
            out.append(sh, start + 1, sh.indexOf("\n}\n", start) + 3);
        }
        return out.toString();
    }

    static InstallerReleaseRefTest.Run runPowerShell(Path dir, String script) throws Exception {
        Path pwsh = InstallerReleaseRefTest.locateOnPath(InstallerReleaseRefTest.WINDOWS ? "pwsh.exe" : "pwsh");
        assumeTrue(pwsh != null, "pwsh is not on PATH; CI's ubuntu-latest runner has it");
        Path driver = dir.resolve("driver.ps1");
        Files.writeString(driver, "$ErrorActionPreference = 'Stop'\n$InformationPreference = 'Continue'\n"
                + "function Write-Fail($msg) { throw $msg }\nfunction Write-Warn($msg) { \"WARN: $msg\" }\n"
                + "function Write-Ok($msg) { \"OK: $msg\" }\n" + script, StandardCharsets.UTF_8);
        ProcessBuilder builder = new ProcessBuilder(pwsh.toString(), "-NoProfile", "-NonInteractive", "-File", driver.toString());
        builder.redirectErrorStream(true);
        return InstallerReleaseRefTest.finish(builder.start(), null);
    }

    static InstallerReleaseRefTest.Run runBash(Path dir, String script) throws Exception {
        Path bash = InstallerReleaseRefTest.locateBash();
        assumeTrue(bash != null, "no non-WSL bash available; CI's ubuntu-latest runner has one");
        Files.writeString(dir.resolve("driver.sh"), "set -euo pipefail\nBOLD='' DIM='' RESET='' YELLOW='' GREEN=''\n"
                + "info() { echo \"OK: $*\"; }\nwarn() { echo -e \"WARN: $*\"; }\nfail() { echo -e \"FAIL: $*\"; exit 1; }\n"
                + script, StandardCharsets.UTF_8);
        return InstallerReleaseRefTest.execute(bash, "cd \"" + InstallerReleaseRefTest.slashed(dir) + "\" && bash driver.sh", dir, null);
    }
}
