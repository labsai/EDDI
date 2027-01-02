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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.labs.eddi.deploy.InstallerReleaseRefTest.sandbox;
import static ai.labs.eddi.deploy.InstallerReleaseRefTest.slashed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An install with sign-in on ran MongoDB with the public root login
 * {@code eddi}/{@code changeme} on the host's loopback port, so every local
 * account could read and change what Keycloak protects. The installers now
 * generate that password, {@code mongodb-app-user} changes it in a volume that
 * still has the default, and {@code bind-guard} names (and, off loopback,
 * refuses) the default while sign-in is on.
 */
class MongoRootPasswordTest {

    private static final Path COMPOSE = Path.of("docker-compose.yml");
    private static final Pattern GENERATED = Pattern.compile("(?m)^MONGO_INITDB_ROOT_PASSWORD='([A-Za-z0-9]{32})'$");

    /** A one-shot service's script, as the container's shell sees it. */
    private static String script(Path file, String service) throws IOException {
        JsonNode command = new YAMLMapper().readTree(Files.readString(file, StandardCharsets.UTF_8)).path("services").path(service)
                .path("command");
        return command.get(0).asText().replace("$$", "$");
    }

    private static InstallerReleaseRefTest.Run runScript(Path dir, String script, Map<String, String> env) throws Exception {
        Path bash = InstallerReleaseRefTest.locateBash();
        assumeTrue(bash != null, "no non-WSL bash available; CI's ubuntu-latest runner has one");
        Files.writeString(dir.resolve("service.sh"), script, StandardCharsets.UTF_8);
        StringBuilder exports = new StringBuilder("PATH=\"$PWD/stub:$PATH\"");
        env.forEach((key, value) -> exports.append(' ').append(key).append("='").append(value).append('\''));
        return InstallerReleaseRefTest.execute(bash, "cd \"" + slashed(dir) + "\" && export " + exports + " && sh service.sh", dir, null);
    }

    // ── bind-guard ───────────────────────────────────────────────

    private static InstallerReleaseRefTest.Run guard(String bind, String allowUnauthenticated, String rootPassword) throws Exception {
        return runScript(sandbox("mongo-root-guard"), script(COMPOSE, "bind-guard"), Map.of("EDDI_BIND", bind,
                "EDDI_SECURITY_ALLOW_UNAUTHENTICATED", allowUnauthenticated, "EDDI_I_UNDERSTAND_PUBLIC", "false", "MONGO_ROOT_PASSWORD",
                rootPassword));
    }

    @Test
    @DisplayName("bind-guard: sign-in on with the default root password warns on loopback and refuses a wider bind")
    void guardJudgesTheDefaultRootPassword() throws Exception {
        var loopback = guard("127.0.0.1", "false", "changeme");
        assertEquals(0, loopback.exit(), loopback.toString());
        assertTrue(loopback.output().contains("[SECURITY] Sign-in is on, but MongoDB still has the public default root password"),
                loopback.toString());

        assertTrue(loopback.output().contains("provision-vm.sh update"), "a GCP VM needs its startup script refreshed first: " + loopback);

        for (String off : new String[]{"false", "FALSE", "0", "no"}) {
            var published = guard("0.0.0.0", off, "changeme");
            assertEquals(1, published.exit(), published.toString());
            assertTrue(published.output().contains("Refusing to start EDDI on EDDI_BIND=0.0.0.0"), published.toString());
        }
        var generated = guard("0.0.0.0", "false", "a-generated-secret");
        assertEquals(0, generated.exit(), generated.toString());
        assertFalse(generated.output().contains("[SECURITY]"), generated.toString());

        // The quick start without sign-in is unchanged: silent on loopback, and the
        // old refusal off it.
        var open = guard("127.0.0.1", "true", "changeme");
        assertEquals(0, open.exit(), open.toString());
        assertFalse(open.output().contains("[SECURITY]"), open.toString());
        var openPublished = guard("0.0.0.0", "true", "changeme");
        assertEquals(1, openPublished.exit(), openPublished.toString());
        assertTrue(openPublished.output().contains("while EDDI_SECURITY_ALLOW_UNAUTHENTICATED=true"), openPublished.toString());
    }

    @Test
    @DisplayName("the auth overlay tells bind-guard that sign-in is on, and bind-guard sees the password mongod gets")
    void guardSeesTheRealValues() throws IOException {
        String base = InstallerScripts.read(COMPOSE);
        assertTrue(base.contains("- \"MONGO_ROOT_PASSWORD=${MONGO_INITDB_ROOT_PASSWORD:-changeme}\"\n    command:"), "bind-guard's input");
        assertTrue(base.contains("- \"MONGO_INITDB_ROOT_PASSWORD=${MONGO_INITDB_ROOT_PASSWORD:-changeme}\""), "mongod's input");
        assertTrue(InstallerScripts.read(Path.of("docker-compose.auth.yml"))
                .contains("  bind-guard:\n    environment:\n      EDDI_SECURITY_ALLOW_UNAUTHENTICATED: \"false\""));
    }

    // ── mongodb-app-user ─────────────────────────────────────────

    /**
     * Runs the real service script against a stub mongosh that knows one root
     * account, whose password is the content of {@code state}. The database volume
     * is {@code volume/}.
     */
    private static InstallerReleaseRefTest.Run appUser(Path dir, String inDatabase, String rootUser, String configured, String... extra)
            throws Exception {
        Path stub = Files.createDirectories(dir.resolve("stub"));
        Files.createDirectories(dir.resolve("volume"));
        Files.writeString(dir.resolve("state"), inDatabase, StandardCharsets.UTF_8);
        Files.writeString(stub.resolve("mongosh"), """
                #!/usr/bin/env bash
                echo "ARGV $*" >> argv.log
                [[ -z "${STUB_DOWN:-}" ]] || { echo "MongoNetworkError: connect ECONNREFUSED"; exit 1; }
                state=$(cat state)
                known() { [[ "$state" == "$LOGIN_PASSWORD" && "$LOGIN_USERNAME" == "${STUB_USER:-eddi}" ]]; }
                case "$*" in
                  *changeUserPassword*)
                    [[ -z "${STUB_KILL:-}" ]] && known || exit 1
                    grep -qx "$MONGO_ROOT_PASSWORD" volume/.eddi-root-password || { echo "NO COPY BEFORE THE CHANGE"; exit 1; }
                    printf '%s' "$MONGO_ROOT_PASSWORD" > state ;;
                  *createUser*)
                    [[ "$state" == "$MONGO_ROOT_PASSWORD" ]] || { echo "Authentication failed."; exit 1; }
                    echo "APP_USER_READY" ;;
                  *) if known; then echo LOGIN_OK; else echo LOGIN_REFUSED; fi ;;
                esac
                """, StandardCharsets.US_ASCII);
        stub.resolve("mongosh").toFile().setExecutable(true, false);
        Map<String, String> env = new HashMap<>(Map.of("MONGO_ROOT_USERNAME", rootUser, "MONGO_ROOT_PASSWORD", configured,
                "MONGO_APP_USERNAME", "eddi_app", "MONGO_APP_PASSWORD", "app-secret", "MONGO_DATA_DIR", "volume", "LOGIN_ATTEMPTS", "1"));
        for (int i = 0; i < extra.length; i += 2) {
            env.put(extra[i], extra[i + 1]);
        }
        return runScript(dir, script(COMPOSE, "mongodb-app-user"), env);
    }

    private static String state(Path dir) throws IOException {
        return Files.readString(dir.resolve("state"), StandardCharsets.UTF_8);
    }

    private static String kept(Path dir) throws IOException {
        return Files.readString(dir.resolve("volume/.eddi-root-password"), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("mongodb-app-user moves a volume off the default root password, once, and survives an interruption")
    void defaultRootPasswordIsRotated() throws Exception {
        Path dir = sandbox("mongo-root-rotate");

        // Interrupted before the change: the database still accepts the default, .env
        // and the copy in the volume already have the new value, EDDI does not start.
        var killed = appUser(dir, "changeme", "eddi", "new-secret", "STUB_KILL", "1");
        assertNotEquals(0, killed.exit(), killed.toString());
        assertEquals("changeme", state(dir), "nothing changed");
        assertEquals("new-secret\nchangeme\n", kept(dir), "both candidates are kept until the change is known to have worked");

        var rotated = appUser(dir, "changeme", "eddi", "new-secret");
        assertEquals(0, rotated.exit(), rotated.toString());
        assertEquals("new-secret", state(dir), rotated.toString());
        assertEquals("new-secret\n", kept(dir));
        assertTrue(rotated.output().contains("it now uses MONGO_INITDB_ROOT_PASSWORD") && rotated.output().contains("APP_USER_READY"),
                rotated.toString());

        // The next `up`, and one interrupted right after the change.
        var again = appUser(dir, "new-secret", "eddi", "new-secret");
        assertEquals(0, again.exit(), again.toString());
        assertFalse(again.output().contains("it now uses"), again.toString());

        // No password may be on a mongosh command line (ps, /proc/<pid>/cmdline), and
        // none is printed.
        String argv = Files.readString(dir.resolve("argv.log"), StandardCharsets.UTF_8);
        assertFalse(argv.contains("new-secret") || argv.contains("app-secret") || argv.contains("\"changeme\""), argv);
        assertFalse(rotated.output().contains("new-secret"), rotated.toString());
    }

    /**
     * An installer from before this change rewrites .env without the password, and
     * at every boot of an existing GCP VM it does so unasked. The password was
     * stored nowhere else, so the database stayed locked.
     */
    @Test
    @DisplayName("a password that .env lost is recovered from the copy in the database volume")
    void lostEnvLineIsRecovered() throws Exception {
        Path dir = sandbox("mongo-root-lost-env");
        appUser(dir, "changeme", "eddi", "first-secret");
        assertEquals("first-secret", state(dir));

        // The line is gone, compose falls back to `changeme`; EDDI's own login is still
        // there: it starts, and the log says where the password is.
        var lost = appUser(dir, "first-secret", "eddi", "changeme");
        assertEquals(0, lost.exit(), lost.toString());
        assertEquals("first-secret", state(dir), "never back to the default");
        assertTrue(lost.output().contains("cat /data/db/.eddi-root-password") && !lost.output().contains("first-secret"), lost.toString());

        // EDDI's login is gone too: starting would give it the public default.
        var both = appUser(dir, "first-secret", "eddi", "changeme", "MONGO_APP_PASSWORD", "changeme");
        assertNotEquals(0, both.exit(), both.toString());
        assertTrue(both.output().contains("cat /data/db/.eddi-root-password") && !both.output().contains("APP_USER_READY"),
                both.toString());

        // The next installer run generated another one: the database follows.
        var other = appUser(dir, "first-secret", "eddi", "second-secret");
        assertEquals(0, other.exit(), other.toString());
        assertEquals("second-secret", state(dir));
        assertEquals("second-secret\n", kept(dir));
    }

    @Test
    @DisplayName("mongodb-app-user leaves the default alone when nothing else is configured, and an unknown password too")
    void otherPasswordsAreNotTouched() throws Exception {
        Path dir = sandbox("mongo-root-keep");
        var quickStart = appUser(dir, "changeme", "eddi", "changeme");
        assertEquals(0, quickStart.exit(), quickStart.toString());
        assertEquals("changeme", state(dir), "the quick start without an .env keeps working");
        assertFalse(Files.exists(dir.resolve("volume/.eddi-root-password")), "nothing to keep");

        var unknown = appUser(dir, "lost-password", "eddi", "new-secret");
        assertNotEquals(0, unknown.exit(), unknown.toString());
        assertEquals("lost-password", state(dir));
        assertTrue(unknown.output().contains("MongoDB refuses 'eddi'") && unknown.output().contains("put that one back in .env"),
                unknown.toString());
        assertFalse(unknown.output().contains("new-secret"), unknown.toString());
    }

    @Test
    @DisplayName("a volume that takes no copy stops a change of the password, but not a start with the right one")
    void unwritableVolume() throws Exception {
        Path dir = sandbox("mongo-root-unwritable");
        var right = appUser(dir, "my-own", "eddi", "my-own", "MONGO_DATA_DIR", "no-such-folder");
        assertEquals(0, right.exit(), right.toString());
        assertTrue(right.output().contains("Could not keep a copy") && right.output().contains("APP_USER_READY"), right.toString());

        var change = appUser(dir, "changeme", "eddi", "new-secret", "MONGO_DATA_DIR", "no-such-folder");
        assertNotEquals(0, change.exit(), change.toString());
        assertTrue(change.output().contains("root password was not changed"), change.toString());
        assertEquals("changeme", state(dir), "no change without a copy");
    }

    @Test
    @DisplayName("an unreachable database is not reported as a wrong password")
    void unreachableDatabaseIsSaid() throws Exception {
        Path dir = sandbox("mongo-root-down");
        var down = appUser(dir, "changeme", "eddi", "new-secret", "STUB_DOWN", "1");
        assertNotEquals(0, down.exit(), down.toString());
        assertTrue(down.output().contains("Could not reach MongoDB") && down.output().contains("ECONNREFUSED"), down.toString());
        assertFalse(down.output().contains("put that one back") || down.output().contains("refuses"), down.toString());
    }

    // ── installers ───────────────────────────────────────────────

    private static final String ROTATING = "services: {} # rotate_root_password\n";
    private static final String OLD = "services: {}\n";

    /** Every way to write a line that Compose accepts, and what has to survive. */
    private static final Map<String, String> OWN_LINES = Map.of(
            "own", "MONGO_INITDB_ROOT_PASSWORD='my-own'\n",
            "duplicate", "MONGO_INITDB_ROOT_PASSWORD=\nMONGO_INITDB_ROOT_PASSWORD=changeme\nMONGO_INITDB_ROOT_PASSWORD='my-own'\n",
            "exported", "  export MONGO_INITDB_ROOT_PASSWORD = 'my-own'\r\n",
            "colon", "MONGO_INITDB_ROOT_PASSWORD: 'my-own'\n",
            "escaped", "MONGO_INITDB_ROOT_PASSWORD=\"a$$b\\\"c\" # note\n");

    private static void homes(Path dir) throws IOException {
        for (String home : new String[]{"fresh", "existing", "explicit", "commented", "pinned", "kept", "new"}) {
            Files.createDirectories(dir.resolve(home));
            Files.writeString(dir.resolve(home).resolve("docker-compose.yml"),
                    home.equals("pinned") || home.equals("kept") || home.equals("new") ? OLD : ROTATING, StandardCharsets.UTF_8);
        }
        Files.writeString(dir.resolve("existing/.env"), "EDDI_PORT=7070\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("pinned/.env"), "EDDI_PORT=7070\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("explicit/.env"), "MONGO_INITDB_ROOT_PASSWORD=real\nMONGO_INITDB_ROOT_PASSWORD=changeme\n",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("commented/.env"), "MONGO_INITDB_ROOT_PASSWORD=\"changeme\" # the default\n", StandardCharsets.UTF_8);
        for (var own : OWN_LINES.entrySet()) {
            Files.createDirectories(dir.resolve(own.getKey()));
            Files.writeString(dir.resolve(own.getKey()).resolve("docker-compose.yml"), ROTATING, StandardCharsets.UTF_8);
            Files.writeString(dir.resolve(own.getKey()).resolve(".env"), own.getValue(), StandardCharsets.UTF_8);
        }
    }

    private static void checkInstaller(Path dir, String output) throws IOException {
        // `new`: an older release into an empty folder without a database volume.
        for (String home : new String[]{"fresh", "existing", "explicit", "commented", "new"}) {
            assertTrue(Pattern.compile("(?m)^" + home + "=[A-Za-z0-9]{32}\\r?$").matcher(output).find(), home + ": " + output);
        }
        for (String home : new String[]{"own", "duplicate", "exported", "colon"}) {
            assertTrue(Pattern.compile("(?m)^" + home + "='my-own'\\r?$").matcher(output).find(), home + " must be carried forward: " + output);
        }
        assertTrue(output.contains("escaped=\"a$$b\\\"c\" # note"), "character for character: " + output);
        // `pinned`: an existing install. `kept`: the folder is gone, the volume is not.
        assertTrue(Pattern.compile("(?m)^pinned=\\r?$").matcher(output).find() && Pattern.compile("(?m)^kept=\\r?$").matcher(output).find(),
                "a release that cannot change the database must not get a password it does not answer to: " + output);
        assertEquals(2, output.split("WARN: MongoDB keeps the public default root password", -1).length - 1, output);

        // The previous .env stays, whenever a password is put into an existing one.
        for (String home : new String[]{"existing", "explicit", "commented"}) {
            assertEquals(Files.readString(dir.resolve(home).resolve(".env")), Files.readString(backup(dir.resolve(home))), home);
        }
        for (String home : new String[]{"fresh", "own", "duplicate", "pinned"}) {
            assertEquals(null, backup(dir.resolve(home)), home);
        }
    }

    private static Path backup(Path home) throws IOException {
        try (var files = Files.list(home)) {
            return files.filter(file -> file.getFileName().toString().startsWith(".env.bak-")).findFirst().orElse(null);
        }
    }

    private static final String HOMES = "fresh existing explicit commented own duplicate exported colon escaped pinned kept new";

    @Test
    @DisplayName("install.sh generates the root password only where the database can follow, and carries an own one over as written")
    void shellInstallerGenerates() throws Exception {
        Path dir = sandbox("mongo-root-sh");
        homes(dir);
        var run = InstallerScripts.runBash(dir, InstallerScripts.shFunctions("generate_password", "stored_env_text", "is_default_mongo_root",
                "spans_lines", "names_variable", "backup_env_file", "compose_project_name", "ensure_mongo_root_password") + """
                        docker() { [[ "$*" == "volume inspect kept_mongodb-db" ]]; }
                        gcp_startup_drops_mongo_root() { return 1; }
                        EDDI_BRANCH=6.7.1; DB_CHOICE=1
                        for home in %s; do
                          EDDI_DIR=$PWD/$home; unset MONGO_INITDB_ROOT_PASSWORD
                          MONGO_ROOT_PASSWORD_STORED=$(stored_env_text MONGO_INITDB_ROOT_PASSWORD "$EDDI_DIR/.env")
                          ensure_mongo_root_password "$EDDI_DIR/docker-compose.yml"
                          if is_default_mongo_root "$MONGO_ROOT_PASSWORD_STORED"; then MONGO_ROOT_PASSWORD_STORED=""; fi
                          printf '%%s=%%s\\n' "$home" "${MONGO_INITDB_ROOT_PASSWORD:-$MONGO_ROOT_PASSWORD_STORED}"
                        done
                        for text in '"open' "'open" '"closed"' plain; do if spans_lines "$text"; then echo "spans $text"; fi; done
                        for text in '$PW' '"a${PW}"' 'a$$b' '"a\\$b"' "'\\$PW'" 'a$1'; do
                          if names_variable "$text"; then echo "names $text"; fi
                        done
                        """.formatted(HOMES));
        assertEquals(0, run.exit(), run.toString());
        checkInstaller(dir, run.output());
        assertTrue(run.output().contains("spans \"open\nspans 'open\n") && !run.output().contains("spans \"closed"), run.toString());
        assertEquals(List.of("names $PW", "names \"a${PW}\""), run.output().lines().filter(line -> line.startsWith("names ")).toList(),
                "a reference to another variable cannot be carried over, a literal dollar sign can");

        String sh = InstallerScripts.read(Path.of("install.sh"));
        assertTrue(sh.contains("echo \"MONGO_INITDB_ROOT_PASSWORD='${MONGO_INITDB_ROOT_PASSWORD}'\" >> \"$EDDI_DIR/.env\"")
                && sh.contains("printf 'MONGO_INITDB_ROOT_PASSWORD=%s\\n' \"$MONGO_ROOT_PASSWORD_STORED\" >> \"$EDDI_DIR/.env\""));
        assertTrue(sh.indexOf("  ensure_mongo_root_password \"$EDDI_DIR/docker-compose.yml\"") < sh
                .indexOf("install -m 600 /dev/null \"$EDDI_DIR/.env\""), "decided while the old .env still exists");
    }

    @Test
    @DisplayName("install.ps1 generates the root password the same way")
    void powerShellInstallerGenerates() throws Exception {
        Path dir = sandbox("mongo-root-ps1");
        homes(dir);
        var run = InstallerScripts.runPowerShell(dir, InstallerScripts.psFunctions("Get-StackPassword {", "Get-StoredEnvText(",
                "Test-DefaultMongoRoot(", "Backup-EnvFile(", "Get-ComposeProjectName {", "Resolve-MongoRootCredential(") + """
                        function docker { if ("$args" -like '*name=kept_mongodb-db') { 'kept_mongodb-db' } }
                        function Initialize-SensitiveFile($p) { [IO.File]::WriteAllBytes($p, [byte[]]@()) }
                        $EddiBranch = '6.7.1'; $Database = 'mongodb'
                        foreach ($name in '%s' -split ' ') {
                            $EddiDir = Join-Path $PSScriptRoot $name; $MongoRootSecret = ''
                            $MongoRootSecretStored = Get-StoredEnvText 'MONGO_INITDB_ROOT_PASSWORD' (Join-Path $EddiDir '.env')
                            Resolve-MongoRootCredential (Join-Path $EddiDir 'docker-compose.yml')
                            if (Test-DefaultMongoRoot $MongoRootSecretStored) { $MongoRootSecretStored = '' }
                            "$name=$(if ($MongoRootSecret) { $MongoRootSecret } else { $MongoRootSecretStored })"
                        }
                        """.formatted(HOMES));
        assertEquals(0, run.exit(), run.toString());
        checkInstaller(dir, run.output());

        String ps1 = InstallerScripts.read(Path.of("install.ps1"));
        assertTrue(ps1.contains("$publishedPorts[\"MONGO_INITDB_ROOT_PASSWORD\"] = \"'$($script:MongoRootSecret)'\"")
                && ps1.contains("$publishedPorts[\"MONGO_INITDB_ROOT_PASSWORD\"] = $script:MongoRootSecretStored"));
        assertTrue(ps1.indexOf("    Resolve-MongoRootCredential (Join-Path") < ps1.indexOf("    Initialize-SensitiveFile $envPath"),
                "decided while the old .env still exists");
    }

    // ── GCP VMs ──────────────────────────────────────────────────

    /**
     * The startup script of such a VM runs the install.sh of the release it names
     * at every boot. One that does not know the password deletes it from .env.
     */
    @Test
    @DisplayName("on a Google VM whose startup script names an older installer no password is generated")
    void oldGcpStartupScriptBlocksTheRotation() throws Exception {
        Path dir = sandbox("mongo-root-gcp");
        homes(dir);
        String stubs = """
                cat() { if [[ "$1" == /sys/class/dmi/* ]]; then echo "$PRODUCT"; else command cat "$@"; fi; }
                curl() {
                  case "$*" in
                    *startup-script*) [[ "$META" != down ]] || return 7
                      printf '#!/usr/bin/env bash\\nexport EDDI_BRANCH="%s"\\ncurl https://x/labsai/EDDI/\\n%s' "$REF" "$META" ;;
                    */6.7.1/install.sh) echo old ;;
                    */install.sh) echo MONGO_INITDB_ROOT_PASSWORD ;;
                  esac
                }
                answer() { if %sgcp_startup_drops_mongo_root; then echo "$1=blocked"; else echo "$1=free"; fi; }
                PRODUCT='KVM' META=200 REF=6.7.1; answer elsewhere
                PRODUCT='Google Compute Engine'; answer old
                REF=main; answer main
                REF=6.8.0; answer current
                META=404; answer none
                META=down; answer unknown
                """;
        String expected = "elsewhere=free\nold=blocked\nmain=free\ncurrent=free\nnone=free\nunknown=blocked\n";
        var installer = InstallerScripts.runBash(dir, InstallerScripts.shFunctions("valid_git_ref", "gcp_startup_drops_mongo_root")
                + stubs.replace("%sgcp", "gcp"));
        assertTrue(installer.output().contains(expected), installer.toString());
        var cli = InstallerScripts.runBash(dir, InstallerScripts.shFunctions("_valid_ref", "_stored_env_text", "_is_default_mongo_root",
                "_gcp_startup_drops_mongo_root", "_default_mongo_root", "_refuse_root_on_old_gcp_vm") + stubs.replace("%sgcp", "_gcp") + """
                        META=200 REF=6.7.1 ENV_FILE=existing/.env
                        (_refuse_root_on_old_gcp_vm pinned/docker-compose.yml; echo "old files pass")
                        (ENV_FILE=own/.env; _refuse_root_on_old_gcp_vm existing/docker-compose.yml; echo "own password passes")
                        _refuse_root_on_old_gcp_vm existing/docker-compose.yml; echo NOT_REACHED
                        """);
        assertNotEquals(0, cli.exit(), cli.toString());
        assertTrue(cli.output().contains(expected) && cli.output().contains("old files pass") && cli.output().contains("own password passes"),
                cli.toString());
        assertTrue(cli.output().contains("put MONGO_INITDB_ROOT_PASSWORD=<openssl rand -hex 24> into"), "the way out by hand: " + cli);
        assertTrue(cli.output().contains("provision-vm.sh update") && !cli.output().contains("NOT_REACHED"), cli.toString());

        String eddi = InstallerScripts.read(Path.of("install.sh"));
        assertTrue(eddi.indexOf("do _refuse_root_on_old_gcp_vm \"${f}${stage_ext}\"; done") < eddi.indexOf("    replaced=()\n"),
                "before any file is replaced");
    }

    @Test
    @DisplayName("provision-vm.sh update moves the VM's startup script to the new release, or changes nothing")
    void provisionerRefreshesTheStartupScript() throws Exception {
        Path dir = sandbox("mongo-root-provision");
        String vm = InstallerScripts.read(Path.of("gcp", "provision-vm.sh"));
        int start = vm.indexOf("refresh_startup_script() {\n");
        String driver = vm.substring(start, vm.indexOf("\n}\n", start) + 3)
                + """
                                ZONE=z GCP_PROJECT=p
                                mktemp() { mkdir -p work; echo work; }
                                curl() { case "$*" in */6.7.1/*) echo old ;; *) echo MONGO_INITDB_ROOT_PASSWORD ;; esac; }
                                gcloud() {
                                  case "$*" in
                                    *"sudo grep"*) [[ "$ROTATED" == yes ]] ;;
                                    *"compute ssh"*) printf '%s\\n' '#!/usr/bin/env bash' 'echo keep "$me"' "export EDDI_BRANCH=\\"6.6.0\\"" 'export EDDI_VERSION="latest"' ;;
                                    *add-metadata*) cp work/new "stored-$CASE" ;;
                                  esac
                                }
                                CASE=release ROTATED=yes; refresh_startup_script vm 6.8.0; cat stored-release
                                CASE=build; EDDI_BRANCH=main; refresh_startup_script vm 6.9.0-b7; grep EDDI_ stored-build; EDDI_BRANCH=
                        CASE=unasked; for tag in 6.9 6 latest 6.9.0-b7; do (refresh_startup_script vm $tag; echo NOT_REACHED) || echo "refused $tag"; done
                                CASE=downgrade ROTATED=no; refresh_startup_script vm 6.7.1; grep EDDI_ stored-downgrade
                                CASE=refused ROTATED=yes; refresh_startup_script vm 6.7.1; echo NOT_REACHED
                                """;
        var run = InstallerScripts.runBash(dir, driver);
        assertNotEquals(0, run.exit(), run.toString());
        String out = run.output();
        assertTrue(out.contains("echo keep \"$me\"\nexport EDDI_BRANCH=\"6.8.0\"\nexport EDDI_VERSION=\"6.8.0\"\n"), out);
        assertTrue(out.contains("export EDDI_BRANCH=\"main\"\nexport EDDI_VERSION=\"6.9.0-b7\"\n"), out);
        assertTrue(out.contains("export EDDI_BRANCH=\"6.7.1\"\nexport EDDI_VERSION=\"6.7.1\"\n"), out);
        assertTrue(out.contains("FAIL: The installer of 6.7.1 deletes MongoDB's root password") && !out.contains("NOT_REACHED"), out);
        assertTrue(out.contains("refused 6.9\n") && out.contains("refused 6\n") && out.contains("refused latest\n")
                && out.contains("add --eddi-branch=main") && out.contains("refused 6.9.0-b7\n"), "main is never a guess: " + out);
        assertFalse(Files.exists(dir.resolve("stored-refused")) || Files.exists(dir.resolve("stored-unasked")));
        String update = vm.substring(vm.indexOf("\ncmd_update() {\n"), vm.indexOf("\ncmd_list() {\n"));
        assertFalse(update.contains("/.eddi/eddi update"), "the eddi command on the VM can still be the old one");
        assertTrue(update.contains("sudo reboot"));
        assertTrue(vm.indexOf("  refresh_startup_script \"$name\" \"$version\"\n") < vm.indexOf("<< REMOTE_SCRIPT"), "before the image is swapped");
    }

    // ── eddi update ──────────────────────────────────────────────

    private static void checkUpdatedEnv(Path env, String before, String output) throws IOException {
        String text = Files.readString(env, StandardCharsets.UTF_8).replace("\r\n", "\n");
        Matcher generated = GENERATED.matcher(text);
        assertTrue(generated.find(), text + output);
        assertEquals(1, text.split("MONGO_INITDB_ROOT_PASSWORD=", -1).length - 1, "one line, not two: " + text);
        assertTrue(text.startsWith(before), "the other lines stay as they were: " + text);
        assertFalse(output.contains(generated.group(1)), "the password must not be printed: " + output);
    }

    @Test
    @DisplayName("eddi update (bash) records a generated root password once, and only beside a compose file that can apply it")
    void shellUpdateReplacesTheDefault() throws Exception {
        Path dir = sandbox("mongo-root-update-sh");
        homes(dir);
        Files.writeString(dir.resolve("existing/.env"), "EDDI_VAULT_MASTER_KEY=\"ü$\\\"\"", StandardCharsets.UTF_8);
        var run = InstallerScripts.runBash(dir, InstallerScripts.shFunctions("_set_kv", "_stored_env_text", "_is_default_mongo_root",
                "_default_mongo_root", "_replace_default_mongo_root") + """
                        for home in existing explicit own duplicate pinned; do
                          ENV_FILE=$home/.env; COMPOSE_FILE_LIST=("$home/docker-compose.yml")
                          _replace_default_mongo_root
                        done
                        cp existing/.env first.env
                        ENV_FILE=existing/.env; COMPOSE_FILE_LIST=("existing/docker-compose.yml"); _replace_default_mongo_root
                        cmp existing/.env first.env && echo "SECOND_RUN_KEPT"
                        export MONGO_INITDB_ROOT_PASSWORD=from-the-shell
                        printf 'A=1\\n' > pinned/.env; ENV_FILE=pinned/.env; _replace_default_mongo_root; cat pinned/.env
                        """);
        assertEquals(0, run.exit(), run.toString());
        assertTrue(run.output().contains("SECOND_RUN_KEPT"), run.toString());
        assertTrue(Files.readString(backup(dir.resolve("existing"))).startsWith("EDDI_VAULT_MASTER_KEY="), "the previous file is kept");
        assertEquals(OWN_LINES.get("duplicate"), Files.readString(dir.resolve("duplicate/.env"), StandardCharsets.UTF_8));
        checkUpdatedEnv(dir.resolve("existing/.env"), "EDDI_VAULT_MASTER_KEY=\"ü$\\\"\"\n", run.output());
        checkUpdatedEnv(dir.resolve("explicit/.env"), "", run.output());
        assertEquals("MONGO_INITDB_ROOT_PASSWORD='my-own'\n", Files.readString(dir.resolve("own/.env"), StandardCharsets.UTF_8));
        assertEquals("A=1\n", Files.readString(dir.resolve("pinned/.env"), StandardCharsets.UTF_8),
                "a value exported in the shell is what compose uses, so .env is left alone");
    }

    @Test
    @DisplayName("eddi update (PowerShell) records a generated root password once, and only beside a compose file that can apply it")
    void powerShellUpdateReplacesTheDefault() throws Exception {
        Path dir = sandbox("mongo-root-update-ps1");
        homes(dir);
        String before = "EDDI_VAULT_MASTER_KEY=\"ü$\\\"\"";
        Files.writeString(dir.resolve("existing/.env"), before, StandardCharsets.UTF_8);
        var run = InstallerScripts.runPowerShell(dir, InstallerScripts.psFunctions("Get-StackPassword {", "Get-StoredEnvText(",
                "Test-DefaultMongoRoot(", "Add-MongoRootSecret(")
                + """
                        $env:MONGO_INITDB_ROOT_PASSWORD = ''
                        foreach ($name in 'existing', 'explicit', 'own', 'pinned', 'existing') {
                            "$name=$(Add-MongoRootSecret -EnvFile (Join-Path $PSScriptRoot "$name/.env") -ComposePath (Join-Path $PSScriptRoot "$name/docker-compose.yml"))"
                        }
                        """);
        assertEquals(0, run.exit(), run.toString());
        assertTrue(Pattern.compile("existing=True\\s+explicit=True\\s+own=False\\s+pinned=False\\s+existing=False").matcher(run.output()).find(),
                run.toString());
        assertEquals(before, Files.readString(backup(dir.resolve("existing")), StandardCharsets.UTF_8), "the previous file is kept");
        checkUpdatedEnv(dir.resolve("existing/.env"), before + "\n", run.output());
        checkUpdatedEnv(dir.resolve("explicit/.env"), "", run.output());
        assertEquals("EDDI_PORT=7070\n", Files.readString(dir.resolve("pinned/.env"), StandardCharsets.UTF_8));
        assertTrue(
                InstallerScripts.read(Path.of("install.ps1"))
                        .contains("'Get-StackPassword', 'Get-StoredEnvText', 'Test-DefaultMongoRoot', 'Add-MongoRootSecret'"),
                "eddi-fetch.ps1 must embed all of them");
    }

    @Test
    @DisplayName("git ignores every backup of .env, which holds the vault key")
    void envBackupsAreIgnored() throws IOException {
        List<String> ignored = InstallerScripts.read(Path.of(".gitignore")).lines().toList();
        assertTrue(ignored.contains(".env") && ignored.contains(".env.bak*"));
    }

    @Test
    @DisplayName("the compose file carries the marker the installers look for")
    void composeCarriesTheMarker() throws IOException {
        assertTrue(script(COMPOSE, "mongodb-app-user").contains("rotate_root_password() {"));
    }
}
