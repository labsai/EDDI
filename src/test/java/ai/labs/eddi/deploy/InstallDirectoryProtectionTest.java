/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

import static ai.labs.eddi.deploy.InstallerReleaseRefTest.WINDOWS;
import static ai.labs.eddi.deploy.InstallerReleaseRefTest.sandbox;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The install folder holds scripts and compose files the installing user runs
 * later, so only that user and the system's administrators may change it. The
 * installers repair a folder that is open to others and stop, before changing
 * anything, where they cannot do so safely.
 */
class InstallDirectoryProtectionTest {

    private static final String[] FUNCTIONS = {"Get-TrustedSid {", "Test-AdministrativeSid(", "Get-PathSecurity(", "Get-UntrustedRule(",
            "Get-LinkTarget(", "Get-ParentFolderProblem(", "Get-InstallFolderState(", "Get-AccountName(", "Get-OwnerOnlySecurity(",
            "Set-PathSecurity {", "Protect-SensitiveFile(",
            "New-PrivateFolder {", "Protect-InstallDirectory {"};

    /** Works in a private folder of the profile, away from the build tree. */
    private static final String SETUP = """
            $base = Join-Path $env:LOCALAPPDATA "Temp\\eddi-dir-$([guid]::NewGuid().ToString('N').Substring(0,8))"
            New-Item -ItemType Directory $base | Out-Null
            function Open-Folder($p) { icacls $p /grant '*S-1-5-11:(OI)(CI)M' | Out-Null }
            function Get-Sddl { Get-ChildItem $EddiDir -Recurse -Force | ForEach-Object { (Get-Acl -LiteralPath $_.FullName).Sddl }
                (Get-Acl -LiteralPath $EddiDir).Sddl }
            function Show-Foreign($p) {
                $me = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
                @($p) + @(Get-ChildItem $p -Recurse -Force | ForEach-Object FullName) | ForEach-Object {
                    $item = $_
                    (Get-Acl -LiteralPath $item).GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier]) |
                        Where-Object { $_.IdentityReference.Value -notin $me, 'S-1-5-18', 'S-1-5-32-544' } |
                        ForEach-Object { "FOREIGN $(Split-Path $item -Leaf) $($_.IdentityReference.Value)" }
                }
            }
            function Invoke-Refused {
                $before = (Get-Sddl) -join '|'
                try { Protect-InstallDirectory; 'NOT REFUSED' } catch { "REFUSED: $($_.Exception.Message)" }
                "UNCHANGED=$(((Get-Sddl) -join '|') -eq $before)"
            }
            try {
            """;
    private static final String TEARDOWN = "\n} finally { Remove-Item -LiteralPath $base -Recurse -Force }\n";

    private static String windows(String name, String body) throws Exception {
        assumeTrue(WINDOWS, "Windows permissions; not run on CI's Linux runners");
        Path dir = sandbox("install-dir-" + name);
        var run = InstallerScripts.runPowerShell(dir, InstallerScripts.psFunctions(FUNCTIONS) + SETUP + body + TEARDOWN);
        assertEquals(0, run.exit(), run.toString());
        return run.output();
    }

    @Test
    @DisplayName("Windows: an install folder open to others becomes private, with a warning, and stays quiet afterwards")
    void exposedInstallIsRepaired() throws Exception {
        String out = windows("repair",
                """
                        $EddiDir = Join-Path $base 'eddi'
                        New-Item -ItemType Directory "$EddiDir\\keycloak" -Force | Out-Null
                        Open-Folder $EddiDir
                        foreach ($f in '.env', '.eddi-config', 'eddi.cmd', 'docker-compose.override.yml', 'keycloak\\realm.json') { Set-Content "$EddiDir\\$f" 'x' }
                        icacls "$EddiDir\\.env" /grant '*S-1-1-0:F' | Out-Null
                        "BEFORE=$(@(Show-Foreign $EddiDir).Count)"
                        Protect-InstallDirectory
                        Show-Foreign $EddiDir
                        Set-Content "$EddiDir\\new.txt" 'still writable'
                        "CONTENT=$(Get-Content "$EddiDir\\.env")"
                        $sddl = (Get-Sddl) -join '|'
                        'SECOND'; Protect-InstallDirectory; "SAME=$(((Get-Sddl) -join '|') -eq $sddl)"
                        """);
        assertFalse(out.contains("BEFORE=0"), "the control must start exposed: " + out);
        assertFalse(out.contains("FOREIGN"), "only the user, SYSTEM and Administrators may remain: " + out);
        assertTrue(out.contains("WARN:") && out.contains("docker-compose.override.yml") && out.contains("keycloak"), out);
        assertTrue(out.contains("CONTENT=x"), out);
        assertTrue(out.replace("\r\n", "\n").contains("SECOND\nSAME=True"), "a private folder is left alone, silently: " + out);
    }

    @Test
    @DisplayName("Windows: a missing folder is created private, with its missing parents; -WhatIf creates nothing")
    void missingFolderIsCreatedPrivate() throws Exception {
        String out = windows("create", """
                $EddiDir = Join-Path $base 'a\\b\\eddi'
                $WhatIfPreference = $true; Protect-InstallDirectory; "WHATIF=$(Test-Path "$base\\a")"; $WhatIfPreference = $false
                Protect-InstallDirectory
                "EXISTS=$(Test-Path $EddiDir)"; Show-Foreign "$base\\a"
                # The default permissions of the system drive must not stop an install there.
                $EddiDir = "$env:SystemDrive\\eddi-not-there"; $WhatIfPreference = $true; Protect-InstallDirectory; 'ROOT OK'
                $WhatIfPreference = $false
                """);
        assertTrue(out.contains("WHATIF=False") && out.contains("EXISTS=True") && out.contains("ROOT OK"), out);
        assertFalse(out.contains("FOREIGN") || out.contains("WARN"), out);
    }

    @Test
    @DisplayName("Windows: what cannot be repaired safely is refused untouched, with the command to run")
    void unsafeFoldersAreRefused() throws Exception {
        String out = windows("refuse",
                """
                        'UNRELATED'; $EddiDir = Join-Path $base 'tools'; New-Item -ItemType Directory $EddiDir | Out-Null
                        Open-Folder $EddiDir; Set-Content "$EddiDir\\someone.exe" 'x'; Invoke-Refused
                        'LINKED'; $EddiDir = Join-Path $base 'link'; New-Item -ItemType Junction $EddiDir -Target "$base\\tools" | Out-Null; Invoke-Refused
                        'INSIDE'; $EddiDir = Join-Path $base 'eddi'; New-Item -ItemType Directory $EddiDir | Out-Null; Open-Folder $EddiDir
                        Set-Content "$EddiDir\\.eddi-config" 'x'; New-Item -ItemType Junction "$EddiDir\\docs" -Target "$base\\tools" | Out-Null
                        $tools = (Get-Acl "$base\\tools").Sddl; Invoke-Refused; "TARGET=$((Get-Acl "$base\\tools").Sddl -eq $tools)"
                        'DRIVE'; foreach ($EddiDir in "$env:SystemDrive\\", $env:SystemDrive) { try { Protect-InstallDirectory } catch { "REFUSED: $($_.Exception.Message)" } }
                        'PARENT'; $parent = Join-Path $base 'shared'; New-Item -ItemType Directory $parent | Out-Null; Open-Folder $parent
                        $EddiDir = Join-Path $parent 'eddi'; New-Item -ItemType Directory $EddiDir | Out-Null; Set-Content "$EddiDir\\.eddi-config" 'x'
                        try { Protect-InstallDirectory; 'NOT REFUSED' } catch { $text = $_.Exception.Message; "REFUSED: $text" }
                        # The printed commands are what the user pastes: run them, then try again.
                        $text -split "`n" | Where-Object { $_ -match '^\\s+icacls ' } | ForEach-Object { Invoke-Expression $_ | Out-Null }
                        Protect-InstallDirectory; Show-Foreign $EddiDir; Set-Content "$parent\\mine.txt" 'x'; 'REPAIRED'
                        'OWNER'; function Get-TrustedSid { 'S-1-5-18' }; function Test-AdministrativeSid($s) { $s -eq 'S-1-5-18' }; Invoke-Refused
                        """)
                .replace("\r\n", "\n");
        for (String section : new String[]{"UNRELATED", "LINKED", "INSIDE", "OWNER"}) {
            String part = out.substring(out.indexOf(section + "\n"));
            part = part.substring(0, part.indexOf("UNCHANGED=") + 15);
            assertTrue(part.contains("REFUSED: ") && part.contains("UNCHANGED=True") && part.contains("-EddiDir"), section + ": " + out);
        }
        assertFalse(out.contains("NOT REFUSED"), out);
        assertTrue(out.contains("TARGET=True"), "a linked folder's permissions must not change: " + out);
        String drive = out.substring(out.indexOf("DRIVE\n"), out.indexOf("PARENT\n"));
        assertEquals(3, drive.split("cannot be a whole drive", -1).length, "both spellings of a drive: " + out);
        assertTrue(out.contains("REPAIRED") && !out.contains("FOREIGN"), out);
    }

    @Test
    @DisplayName("Linux and macOS: the folder must be the user's own, and loses write access for others")
    void posixFolderIsProtected() throws Exception {
        assumeFalse(WINDOWS, "NTFS has no POSIX modes");
        Path dir = sandbox("install-dir-posix");
        String functions = InstallerScripts.shFunctions("protect_install_dir");
        var run = InstallerScripts.runBash(dir, functions + """
                umask 022
                EDDI_DIR=$PWD/new/eddi; protect_install_dir; ls -ld "$EDDI_DIR" | cut -c1-10
                echo SHARED; EDDI_DIR=$PWD/shared; mkdir -p shared/keycloak; touch shared/.eddi-config shared/.env shared/keycloak/x
                chmod -R 777 shared; protect_install_dir
                find shared -perm -0002 -o -perm -0020; ls -ld shared | cut -c1-10
                echo AGAIN; protect_install_dir; echo END
                """);
        assertEquals(0, run.exit(), run.toString());
        assertTrue(run.output().contains("drwxr-xr-x\nSHARED\nWARN: "), "containers still read the folder: " + run);
        assertTrue(run.output().contains("\ndrwxr-xr-x\nAGAIN\nEND"), "nothing stays writable, and a re-run is silent: " + run);

        var foreign = InstallerScripts.runBash(dir, functions + "id() { echo 4242; }\nEDDI_DIR=/usr/lib; protect_install_dir; echo RAN\n");
        if (!"root".equals(System.getProperty("user.name"))) {
            assertTrue(foreign.exit() != 0 && foreign.output().contains("EDDI_DIR=") && !foreign.output().contains("RAN"), foreign.toString());
        }
    }

    @Test
    @DisplayName("both installers check the folder before they read or run anything from it")
    void checkedBeforeUse() throws IOException {
        String sh = InstallerScripts.shFunctions("main");
        int check = sh.indexOf("\n  protect_install_dir\n");
        assertTrue(check > 0 && check < sh.indexOf("EDDI_ALREADY_RUNNING"), "install.sh main()");
        String ps1 = InstallerScripts.read(InstallerScripts.INSTALL_PS1);
        String main = ps1.substring(ps1.indexOf("\n# -- Main ---"));
        check = main.indexOf("\n    Protect-InstallDirectory\n");
        assertTrue(check > 0 && check < main.indexOf("if ($EddiAlreadyRunning)"), "install.ps1 main flow");
        assertFalse(ps1.contains("Authenticated Users)$"), "permissions are compared by SID; group names are translated");
        assertFalse(ps1.replace("Protect-InstallDirectory", "").contains("-InstallDir"), "the parameter is -EddiDir");
        assertTrue(ps1.contains("@echo off\nsetlocal EnableDelayedExpansion\n") && ps1.contains("\nset \"NoDefaultCurrentDirectoryInExePath=1\"\n"),
                "eddi.cmd must not start programs from the current folder");
    }
}
