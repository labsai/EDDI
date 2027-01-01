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
     * account, whose password is the content of {@code state}.
     */
    private static InstallerReleaseRefTest.Run appUser(Path dir, String inDatabase, String rootUser, String configured, String... extra)
            throws Exception {
        Path stub = Files.createDirectories(dir.resolve("stub"));
        Files.writeString(dir.resolve("state"), inDatabase, StandardCharsets.UTF_8);
        Files.writeString(stub.resolve("mongosh"), """
                #!/usr/bin/env bash
                echo "ARGV $*" >> argv.log
                state=$(cat state)
                case "$*" in
                  *changeUserPassword*)
                    [[ -z "${STUB_KILL:-}" && "$state" == changeme && "$LOGIN_USERNAME" == "${STUB_USER:-eddi}" ]] || exit 1
                    printf '%s' "$MONGO_ROOT_PASSWORD" > state ;;
                  *createUser*)
                    [[ "$state" == "$MONGO_ROOT_PASSWORD" ]] || { echo "Authentication failed."; exit 1; }
                    echo "APP_USER_READY" ;;
                  *) [[ "$state" == "$LOGIN_PASSWORD" && "$LOGIN_USERNAME" == "${STUB_USER:-eddi}" ]] ;;
                esac
                """, StandardCharsets.US_ASCII);
        stub.resolve("mongosh").toFile().setExecutable(true, false);
        Map<String, String> env = new HashMap<>(Map.of("MONGO_ROOT_USERNAME", rootUser, "MONGO_ROOT_PASSWORD", configured,
                "MONGO_APP_USERNAME", "eddi_app", "MONGO_APP_PASSWORD", "app-secret"));
        for (int i = 0; i < extra.length; i += 2) {
            env.put(extra[i], extra[i + 1]);
        }
        return runScript(dir, script(COMPOSE, "mongodb-app-user"), env);
    }

    private static String state(Path dir) throws IOException {
        return Files.readString(dir.resolve("state"), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("mongodb-app-user moves a volume off the default root password, once, and survives an interruption")
    void defaultRootPasswordIsRotated() throws Exception {
        Path dir = sandbox("mongo-root-rotate");

        // Interrupted before the change: the database still accepts the default, .env
        // already has the new value, EDDI does not start.
        var killed = appUser(dir, "changeme", "eddi", "new-secret", "STUB_KILL", "1");
        assertNotEquals(0, killed.exit(), killed.toString());
        assertEquals("changeme", state(dir), "nothing changed");

        var rotated = appUser(dir, "changeme", "eddi", "new-secret");
        assertEquals(0, rotated.exit(), rotated.toString());
        assertEquals("new-secret", state(dir), rotated.toString());
        assertTrue(rotated.output().contains("still had the default password") && rotated.output().contains("APP_USER_READY"),
                rotated.toString());

        // The next `up`, and one interrupted right after the change.
        var again = appUser(dir, "new-secret", "eddi", "new-secret");
        assertEquals(0, again.exit(), again.toString());
        assertFalse(again.output().contains("still had the default password"), again.toString());

        // No password may be on a mongosh command line (ps, /proc/<pid>/cmdline), and
        // none is printed.
        String argv = Files.readString(dir.resolve("argv.log"), StandardCharsets.UTF_8);
        assertFalse(argv.contains("new-secret") || argv.contains("app-secret"), argv);
        assertFalse(rotated.output().contains("new-secret"), rotated.toString());
    }

    @Test
    @DisplayName("mongodb-app-user leaves the default alone when nothing else is configured, and a third password too")
    void otherPasswordsAreNotTouched() throws Exception {
        Path dir = sandbox("mongo-root-keep");
        var quickStart = appUser(dir, "changeme", "eddi", "changeme");
        assertEquals(0, quickStart.exit(), quickStart.toString());
        assertEquals("changeme", state(dir), "the quick start without an .env keeps working");

        var third = appUser(dir, "lost-password", "eddi", "new-secret");
        assertNotEquals(0, third.exit(), third.toString());
        assertEquals("lost-password", state(dir));
        assertTrue(third.output().contains("Could not log in to MongoDB as 'eddi'") && third.output().contains("put that one back in .env"),
                third.toString());
        assertFalse(third.output().contains("new-secret"), third.toString());
    }

    // ── installers ───────────────────────────────────────────────

    private static final String ROTATING = "services: {} # rotate_default_root\n";
    private static final String OLD = "services: {}\n";

    private static void homes(Path dir) throws IOException {
        for (String home : new String[]{"fresh", "existing", "explicit", "own", "pinned"}) {
            Files.createDirectories(dir.resolve(home));
            Files.writeString(dir.resolve(home).resolve("docker-compose.yml"), home.equals("pinned") ? OLD : ROTATING,
                    StandardCharsets.UTF_8);
        }
        Files.writeString(dir.resolve("existing/.env"), "EDDI_PORT=7070\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("pinned/.env"), "EDDI_PORT=7070\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("explicit/.env"), "MONGO_INITDB_ROOT_PASSWORD=changeme\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("own/.env"), "MONGO_INITDB_ROOT_PASSWORD='my-own'\n", StandardCharsets.UTF_8);
    }

    private static void checkInstaller(String output) {
        assertTrue(Pattern.compile("(?m)^fresh=[A-Za-z0-9]{32}\\r?$").matcher(output).find(), output);
        assertTrue(Pattern.compile("(?m)^existing=[A-Za-z0-9]{32}\\r?$").matcher(output).find(), output);
        assertTrue(Pattern.compile("(?m)^explicit=[A-Za-z0-9]{32}\\r?$").matcher(output).find(), output);
        assertTrue(Pattern.compile("(?m)^own=my-own\\r?$").matcher(output).find(), "a stored password is carried forward: " + output);
        assertTrue(Pattern.compile("(?m)^pinned=\\r?$").matcher(output).find(),
                "a release that cannot change the database must not get a password it does not answer to: " + output);
        assertTrue(output.contains("WARN: MongoDB keeps the public default root password"), output);
    }

    @Test
    @DisplayName("install.sh generates the root password for a fresh install, and for an existing one only when the stack can change it")
    void shellInstallerGenerates() throws Exception {
        Path dir = sandbox("mongo-root-sh");
        homes(dir);
        var run = InstallerScripts.runBash(dir, InstallerScripts.shFunctions("generate_password", "env_file_value", "ensure_mongo_root_password")
                + """
                        EDDI_BRANCH=6.7.1; DB_CHOICE=1
                        for home in fresh existing explicit own pinned; do
                          EDDI_DIR=$home; MONGO_INITDB_ROOT_PASSWORD=$(env_file_value MONGO_INITDB_ROOT_PASSWORD)
                          ensure_mongo_root_password "$EDDI_DIR/docker-compose.yml"
                          [[ "$MONGO_INITDB_ROOT_PASSWORD" != changeme ]] || MONGO_INITDB_ROOT_PASSWORD=""
                          echo "$home=$MONGO_INITDB_ROOT_PASSWORD"
                        done
                        """);
        assertEquals(0, run.exit(), run.toString());
        checkInstaller(run.output());

        // Written once into .env, single-quoted, and never echoed anywhere else.
        String sh = InstallerScripts.read(Path.of("install.sh"));
        String write = "echo \"MONGO_INITDB_ROOT_PASSWORD='${MONGO_INITDB_ROOT_PASSWORD}'\" >> \"$EDDI_DIR/.env\"";
        assertEquals(1, sh.split(Pattern.quote(write), -1).length - 1, "the value must be written to .env exactly once");
        assertTrue(sh.indexOf("  ensure_mongo_root_password \"$EDDI_DIR/docker-compose.yml\"") < sh
                .indexOf("install -m 600 /dev/null \"$EDDI_DIR/.env\""), "decided while the old .env still exists");
        assertTrue(sh.contains("for value in \"$MONGO_INITDB_ROOT_USERNAME\" \"$MONGO_INITDB_ROOT_PASSWORD\""),
                "the single-quote check must cover it");
    }

    @Test
    @DisplayName("install.ps1 generates the root password the same way")
    void powerShellInstallerGenerates() throws Exception {
        Path dir = sandbox("mongo-root-ps1");
        homes(dir);
        var run = InstallerScripts.runPowerShell(dir,
                InstallerScripts.psFunctions("Get-StackPassword {", "Get-EnvFileValue(", "Resolve-MongoRootCredential(") + """
                        $env:MONGO_INITDB_ROOT_PASSWORD = ''
                        $EddiBranch = '6.7.1'; $Database = 'mongodb'
                        foreach ($name in 'fresh', 'existing', 'explicit', 'own', 'pinned') {
                            $EddiDir = Join-Path $PSScriptRoot $name
                            $MongoRootSecret = Get-EnvFileValue 'MONGO_INITDB_ROOT_PASSWORD'
                            Resolve-MongoRootCredential (Join-Path $EddiDir 'docker-compose.yml')
                            if ($MongoRootSecret -eq 'changeme') { $MongoRootSecret = '' }
                            "$name=$MongoRootSecret"
                        }
                        """);
        assertEquals(0, run.exit(), run.toString());
        checkInstaller(run.output());

        String ps1 = InstallerScripts.read(Path.of("install.ps1"));
        assertTrue(ps1.contains("$publishedPorts[\"MONGO_INITDB_ROOT_PASSWORD\"] = \"'$($script:MongoRootSecret)'\""));
        assertTrue(ps1.contains("foreach ($value in @($script:MongoRootUser, $script:MongoRootSecret,"), "the single-quote check must cover it");
        assertTrue(ps1.indexOf("    Resolve-MongoRootCredential (Join-Path") < ps1.indexOf("    Initialize-SensitiveFile $envPath"),
                "decided while the old .env still exists");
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
        var run = InstallerScripts.runBash(dir, InstallerScripts.shFunctions("_set_kv", "_replace_default_mongo_root") + """
                for home in existing explicit own pinned; do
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
        var run = InstallerScripts.runPowerShell(dir, InstallerScripts.psFunctions("Get-StackPassword {", "Add-MongoRootSecret(")
                + """
                        $env:MONGO_INITDB_ROOT_PASSWORD = ''
                        foreach ($name in 'existing', 'explicit', 'own', 'pinned', 'existing') {
                            "$name=$(Add-MongoRootSecret -EnvFile (Join-Path $PSScriptRoot "$name/.env") -ComposePath (Join-Path $PSScriptRoot "$name/docker-compose.yml"))"
                        }
                        """);
        assertEquals(0, run.exit(), run.toString());
        assertTrue(Pattern.compile("existing=True\\s+explicit=True\\s+own=False\\s+pinned=False\\s+existing=False").matcher(run.output()).find(),
                run.toString());
        checkUpdatedEnv(dir.resolve("existing/.env"), before + "\n", run.output());
        checkUpdatedEnv(dir.resolve("explicit/.env"), "", run.output());
        assertEquals("EDDI_PORT=7070\n", Files.readString(dir.resolve("pinned/.env"), StandardCharsets.UTF_8));
        assertTrue(InstallerScripts.read(Path.of("install.ps1")).contains("'Get-StackPassword', 'Add-MongoRootSecret'"),
                "eddi-fetch.ps1 must embed both functions");
    }

    @Test
    @DisplayName("the compose file carries the marker the installers look for")
    void composeCarriesTheMarker() throws IOException {
        assertTrue(script(COMPOSE, "mongodb-app-user").contains("rotate_default_root() {"));
    }
}
