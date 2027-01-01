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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Docker Compose changes {@code $} and {@code \\} inside the double quotes the
 * vault key is stored in. The prompt therefore names the usable characters and
 * asks again, while a key that is already in use keeps its exact stored form:
 * another encoding would be another key.
 */
class InstallerVaultPassphraseTest {

    private static final String GOOD = "Correct-Horse \"Battery\"";

    @Test
    @DisplayName("install.sh: the prompt refuses $ and \\, and existing keys keep their stored form")
    void shellPassphrases() throws Exception {
        Path dir = sandbox("vault-passphrase-sh");
        Files.writeString(dir.resolve("double.env"), "EDDI_VAULT_MASTER_KEY=\"Correct$Horse-Battery\"\n", StandardCharsets.UTF_8);
        String driver = InstallerScripts.shFunctions("vault_passphrase_problem", "compose_rewrites_vault_value", "stored_vault_key_value",
                "vault_key_env_value", "warn_rewritten_vault_key", "generate_vault_key", "wizard_security") + """
                        step() { echo "STEP"; }
                        p() { echo "problem=[$(vault_passphrase_problem "$1")]"; }
                        p 'Correct$Horse-Battery'; p 'Correct\\Horse-Battery'; p short; p '%1$s'
                        r() { if compose_rewrites_vault_value "$1"; then echo "rewritten=yes"; else echo "rewritten=no"; fi; }
                        r '"Correct$Horse"'; r '"back\\slash"'; r '"quo\\"te"'; r "'Correct\\$Horse'"; r '"plain"'
                        NON_INTERACTIVE=true; EDDI_DIR=nowhere
                        EDDI_VAULT_MASTER_KEY=''
                        EDDI_VAULT_KEY_STORED=''
                        EDDI_VAULT_KEY=''
                        VAULT_KEY_ARG='Correct$Horse-Battery'; wizard_security; echo "arg=$(vault_key_env_value)"
                        VAULT_KEY_ARG=''; EDDI_VAULT_KEY='from-the-environment'; wizard_security
                        echo "env=$(vault_key_env_value) left=[${EDDI_VAULT_KEY:-}]"
                        mkdir -p home; cp double.env home/.env; EDDI_DIR=home; EDDI_VAULT_MASTER_KEY=''
                        EDDI_VAULT_KEY='another-key-another-key'; wizard_security; echo "stored=$(vault_key_env_value)"
                        """.replace("%1$s", GOOD);
        var run = InstallerScripts.runBash(dir, driver);
        assertEquals(0, run.exit(), run.toString());
        check(run.output());
        assertPromptNamesTheRuleFirst(InstallerScripts.shFunctions("wizard_security"), "read -rs");
    }

    @Test
    @DisplayName("install.ps1: the prompt refuses $ and \\, and existing keys keep their stored form")
    void powerShellPassphrases() throws Exception {
        Path dir = sandbox("vault-passphrase-ps1");
        Files.createDirectories(dir.resolve("home"));
        Files.writeString(dir.resolve("home/.env"), "EDDI_VAULT_MASTER_KEY=\"Correct$Horse-Battery\"\n", StandardCharsets.UTF_8);
        String driver = InstallerScripts.psFunctions("Get-VaultPassphraseProblem(", "Test-ComposeRewritesVaultValue(",
                "Get-StoredVaultKeyValue(", "Get-VaultKeyEnvValue {", "Write-RewrittenVaultKeyWarning(", "Step-Security {")
                + """
                        function Write-Step { 'STEP' }
                        function New-VaultKey { 'generated-generated' }
                        foreach ($p in 'Correct$Horse-Battery', 'Correct\\Horse-Battery', 'short', '%1$s') { "problem=[$(Get-VaultPassphraseProblem $p)]" }
                        foreach ($v in '"Correct$Horse"', '"back\\slash"', '"quo\\"te"', "'Correct`$Horse'", '"plain"') {
                            "rewritten=$(if (Test-ComposeRewritesVaultValue $v) { 'yes' } else { 'no' })"
                        }
                        $Defaults = $true; $EddiDir = Join-Path $PSScriptRoot 'nowhere'; $env:EDDI_VAULT_KEY = ''
                        $VaultKey = 'Correct$Horse-Battery'; Step-Security; "arg=$(Get-VaultKeyEnvValue)"
                        $VaultKey = ''; $env:EDDI_VAULT_KEY = 'from-the-environment'; Step-Security
                        "env=$(Get-VaultKeyEnvValue) left=[$env:EDDI_VAULT_KEY]"
                        $EddiDir = Join-Path $PSScriptRoot 'home'; $script:EddiVaultMasterKey = ''
                        $env:EDDI_VAULT_KEY = 'another-key-another-key'; Step-Security; "stored=$(Get-VaultKeyEnvValue)"
                        """
                        .replace("%1$s", GOOD);
        var run = InstallerScripts.runPowerShell(dir, driver);
        assertEquals(0, run.exit(), run.toString());
        check(run.output());
        assertPromptNamesTheRuleFirst(InstallerScripts.psFunctions("Step-Security {"), "Read-Host");
    }

    private static void check(String output) {
        String text = output.replace("\r\n", "\n");
        assertEquals(1, text.split("problem=\\[\\]", -1).length - 1, "only the last passphrase is usable: " + text);
        assertTrue(text.contains("problem=[]\nrewritten=yes\nrewritten=yes\nrewritten=no\nrewritten=no\nrewritten=no\n"), text);
        assertTrue(text.contains("arg=\"Correct$Horse-Battery\"\n"), "a passed key keeps the form every installer wrote: " + text);
        assertTrue(text.contains("env=\"from-the-environment\" left=[]"), "EDDI_VAULT_KEY is used, then removed: " + text);
        assertTrue(text.contains("stored=\"Correct$Horse-Battery\"\n"), "a stored key wins over the variable: " + text);
        assertTrue(text.contains("EDDI_VAULT_KEY is ignored"), text);
        assertEquals(2, text.split("WARN: Docker Compose changes", -1).length - 1, "one warning for the passed and one for the stored key: " + text);
        assertFalse(text.contains("STEP"), "no prompt when a key is given or stored: " + text);
    }

    private static void assertPromptNamesTheRuleFirst(String step, String prompt) {
        int rule = step.lastIndexOf("except $ and \\");
        assertTrue(rule >= 0 && rule < step.indexOf(prompt), "the usable characters are named before the passphrase is asked for");
    }
}
