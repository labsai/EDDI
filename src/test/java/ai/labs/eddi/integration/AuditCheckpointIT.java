/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointFormat;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSchedules;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Audit checkpoints in a running EDDI, through the real HTTP stack, the real
 * vault and the real schedule poller: entries are written by the ledger, a
 * checkpoint is requested over REST, read back and verified by an outside
 * verifier (this test, with the public key the API serves), and then the
 * {@code audit-checkpoints} system schedule writes the next one on its own.
 * <p>
 * The unit tests cannot show three things this does: that
 * {@code /auditstore/checkpoints} is not swallowed by the ledger's
 * {@code /auditstore/{conversationId}} route, that the key survives the vault's
 * sealing, and that the poller's dispatch reaches the checkpoint service.
 */
@QuarkusTest
@TestProfile(AuditCheckpointTestProfile.class)
// The round trip needs the system schedule, which each test removes afterwards:
// it goes first.
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class AuditCheckpointIT extends BaseIntegrationIT {

    private static final String CHECKPOINTS = "/auditstore/checkpoints";

    @Inject
    AuditLedgerService ledger;

    @Inject
    IAuditStore auditStore;

    @Inject
    IScheduleStore scheduleStore;

    private String writeTurns(int count) {
        String conversation = "checkpoint-it-" + UUID.randomUUID();
        for (int i = 0; i < count; i++) {
            assertTrue(ledger.submit(new AuditEntry(UUID.randomUUID().toString(), conversation, null, null, "user-checkpoint-it",
                    "production", i, "ai.labs.llm", "llm", 0, 5L, Map.of("input", "hello " + i), Map.of("output", "hi"), null, null,
                    List.of("reply"), 0.0, Instant.now(), null, null)));
        }
        // The ledger flushes every few seconds.
        await("the ledger to store the entries", 30, () -> auditStore.countByConversation(conversation) == count);
        return conversation;
    }

    private static void await(String what, int seconds, BooleanSupplier condition) {
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while waiting for " + what);
            }
        }
        fail("timed out after " + seconds + " s waiting for " + what);
    }

    /**
     * How many of {@code entryIds} are a leaf of a checkpoint numbered
     * {@code fromNumber} or later.
     */
    private static int coveredBy(List<String> entryIds, long fromNumber) {
        List<Long> numbers = given().queryParam("limit", 500).get(CHECKPOINTS).then().statusCode(200).extract().jsonPath().getList("number",
                Long.class);
        int covered = 0;
        for (long number : numbers) {
            if (number < fromNumber) {
                continue;
            }
            List<String> leafEntryIds = given().queryParam("limit", 10_000).get(CHECKPOINTS + "/" + number + "/leaves").then().statusCode(200)
                    .extract().jsonPath().getList("entryId");
            covered += (int) entryIds.stream().filter(leafEntryIds::contains).count();
        }
        return covered;
    }

    private static long checkpointCount() {
        return given().get(CHECKPOINTS + "/status").then().statusCode(200).extract().jsonPath().getLong("checkpoints");
    }

    @Test
    @Order(1)
    @DisplayName("write, checkpoint over REST, verify as an outsider, then let the system schedule write the next one")
    public void checkpointsRoundTripThroughRestAndTheSchedule() throws Exception {
        // --- The key can be pinned before any checkpoint exists.
        JsonPath keys = given().get(CHECKPOINTS + "/keys").then().statusCode(200).extract().jsonPath();
        assertEquals(1, keys.getList("$").size());
        assertEquals("ML-DSA-87", keys.getString("[0].algorithm"));
        assertEquals(1, keys.getInt("[0].version"));
        assertTrue(keys.getBoolean("[0].current"));
        String keyId = keys.getString("[0].keyId");
        byte[] publicKeyDer = Base64.getDecoder().decode(keys.getString("[0].publicKey"));
        assertEquals(AuditCheckpointFormat.sha256Hex(publicKeyDer), keyId, "the key id is the hash of the served key");
        assertTrue(keys.getString("[0].publicKeyPem").startsWith("-----BEGIN PUBLIC KEY-----\n"));
        PublicKey pinned = KeyFactory.getInstance("ML-DSA-87").generatePublic(new X509EncodedKeySpec(publicKeyDer));

        JsonPath status = given().get(CHECKPOINTS + "/status").then().statusCode(200).extract().jsonPath();
        assertTrue(status.getBoolean("enabled"));
        assertEquals(60, status.getLong("intervalSeconds"));
        long before = status.getLong("checkpoints");

        // --- Entries written by the ledger, then a checkpoint on request.
        String conversation = writeTurns(5);
        JsonPath run = given().post(CHECKPOINTS).then().statusCode(200).extract().jsonPath();
        // Usually CREATED. The schedule may have fired in between and taken the
        // entries, or be writing right now; either way they end up covered.
        assertNotNull(run.getString("outcome"), run.prettify());
        List<String> entryIds = given().get("/auditstore/" + conversation).then().extract().jsonPath().getList("id");
        await("the entries to be covered", 90, () -> coveredBy(entryIds, 0) == 5);
        assertTrue(checkpointCount() > before);

        // --- The list is the checkpoint list, not the ledger's conversation route.
        JsonPath list = given().get(CHECKPOINTS).then().statusCode(200).extract().jsonPath();
        long newest = list.getLong("[0].number");
        assertEquals("eddi-audit-checkpoint-v1", list.getString("[0].format"));
        assertNotNull(list.getString("[0].merkleRoot"));
        // And the ledger's own routes still answer next to it.
        given().get("/auditstore/" + conversation).then().statusCode(200);
        assertEquals(5, given().get("/auditstore/" + conversation + "/count").then().statusCode(200).extract().as(Long.class));
        given().get(CHECKPOINTS + "/999999").then().statusCode(404);

        // --- Every one of the five entries is a leaf of some checkpoint, and each
        // checkpoint verifies with nothing but the pinned key and what REST serves.
        int found = 0;
        for (long number = 0; number <= newest; number++) {
            JsonPath view = given().get(CHECKPOINTS + "/" + number).then().statusCode(200).extract().jsonPath();
            String statement = view.getString("statement");
            assertTrue(statement.startsWith("eddi-audit-checkpoint-v1\nnumber=" + number + "\n"), statement);
            assertTrue(statement.contains("\nkey-id=" + keyId + "\n"), "the checkpoint names the pinned key");
            assertEquals(AuditCheckpointFormat.sha256Hex(statement.getBytes(StandardCharsets.US_ASCII)), view.getString("hash"));
            assertTrue(AuditCheckpointKeys.verify(pinned, statement.getBytes(StandardCharsets.US_ASCII), view.getString("checkpoint.signature")),
                    "checkpoint " + number + " verifies under the pinned public key");

            JsonPath leaves = given().queryParam("limit", 10_000).get(CHECKPOINTS + "/" + number + "/leaves").then().statusCode(200).extract()
                    .jsonPath();
            List<String> hashes = leaves.getList("leafHash");
            assertEquals(view.getLong("checkpoint.leafCount"), hashes.size());
            assertEquals(view.getString("checkpoint.merkleRoot"), AuditCheckpointFormat.merkleRoot(hashes), "the root recomputes from the leaves");
            List<String> leafEntryIds = leaves.getList("entryId");
            for (int i = 0; i < leafEntryIds.size(); i++) {
                if (!entryIds.contains(leafEntryIds.get(i))) {
                    continue;
                }
                found++;
                // The leaf recomputes from the row as the ledger's REST API returns it.
                JsonPath rows = given().get("/auditstore/" + conversation).then().extract().jsonPath();
                int row = rows.getList("id").indexOf(leafEntryIds.get(i));
                assertEquals(AuditCheckpointFormat.leafHash(rows.getString("[" + row + "].id"), rows.getString("[" + row + "].conversationId"),
                        rows.getLong("[" + row + "].sequence"), rows.getString("[" + row + "].hmac"),
                        AuditCheckpointFormat.signatureDigest(rows.getString("[" + row + "].agentSignature"))), hashes.get(i));
            }
        }
        assertEquals(5, found, "every entry is covered exactly once");

        // --- The deployment's own verification agrees.
        assertVerified(conversation, entryIds);

        // --- The system schedule exists, is the server's, and cannot be taken over.
        ScheduleConfiguration schedule = scheduleStore.readScheduleByName(AuditCheckpointSchedules.SCHEDULE_NAME).orElseThrow();
        assertTrue(AuditCheckpointSchedules.isCheckpoint(schedule.getMetadata()));
        assertEquals(60L, schedule.getHeartbeatIntervalSeconds());
        given().contentType(ContentType.JSON)
                .body(Map.of("name", AuditCheckpointSchedules.SCHEDULE_NAME, "triggerType", "HEARTBEAT", "heartbeatIntervalSeconds", 60))
                .post("/schedulestore/schedules").then().statusCode(400).body(containsString("cannot be created or updated"));
        given().delete("/schedulestore/schedules/" + schedule.getId()).then().statusCode(409)
                .body(containsString("it writes the audit ledger's checkpoints"));
        assertTrue(scheduleStore.readScheduleByName(AuditCheckpointSchedules.SCHEDULE_NAME).isPresent());

        // --- New entries; nobody asks for a checkpoint. The poller fires the schedule
        // (every minute in this profile) and the next checkpoint appears.
        String later = writeTurns(3);
        List<String> laterIds = given().get("/auditstore/" + later).then().extract().jsonPath().getList("id");
        await("the audit-checkpoints schedule to cover the new entries", 200, () -> coveredBy(laterIds, newest + 1) == 3);

        assertVerified(later, laterIds);
    }

    /**
     * With the log sink on (this profile), every checkpoint is published after its
     * run; and the offline verifier in {@code tools/}, launched as a real
     * {@code java} process, fetches the chain over REST and verifies it with only
     * the pinned key, the head the publication named, and the exported rows.
     */
    @Test
    @Order(2)
    @DisplayName("checkpoints are published, and the offline verifier fetches and verifies them against the published head")
    public void checkpointsArePublished_andVerifyOfflineAgainstThePublishedHead() throws Exception {
        String conversation = writeTurns(4);
        List<String> entryIds = given().get("/auditstore/" + conversation).then().extract().jsonPath().getList("id");
        given().post(CHECKPOINTS).then().statusCode(200);
        await("the entries to be covered", 90, () -> coveredBy(entryIds, 0) == 4);

        // The publication pass runs at the end of every run; the schedule's next run
        // catches up whatever a concurrent run left.
        await("the log sink to reach the newest checkpoint", 120, () -> {
            JsonPath status = given().get(CHECKPOINTS + "/status").then().statusCode(200).extract().jsonPath();
            Object delivered = status.get("publications.find { it.sink == 'log' }.lastDeliveredNumber");
            return delivered != null && ((Number) delivered).longValue() == status.getLong("latest.number");
        });
        JsonPath status = given().get(CHECKPOINTS + "/status").then().statusCode(200).extract().jsonPath();
        assertTrue(status.getBoolean("publications.find { it.sink == 'log' }.enabled"));
        assertEquals(Boolean.FALSE, status.get("publications.find { it.sink == 'webhook' }.enabled"));
        // The newest checkpoint the log sink has published: a run since the poll above
        // may have made a newer one that has not been published yet.
        long head = status.getLong("publications.find { it.sink == 'log' }.lastDeliveredNumber");
        String headHash = given().get(CHECKPOINTS + "/" + head).then().statusCode(200).extract().jsonPath().getString("hash");

        Path work = Files.createTempDirectory("checkpoint-verifier-it");
        Path pem = work.resolve("key.pem");
        Files.writeString(pem, given().get(CHECKPOINTS + "/keys").then().statusCode(200).extract().jsonPath().getString("[0].publicKeyPem"));
        Path export = work.resolve("export");
        String base = "http://localhost:" + RestAssured.port;

        assertEquals(0, verifier("fetch", "--url", base, "--out", export.toString(), "--ledger-conversation", conversation));
        assertEquals(0, verifier("verify", "--dir", export.toString(), "--key", pem.toString(), "--head", head + ":" + headHash, "--ledger"));
        // A head the export does not reach fails: what publication is for.
        assertEquals(1, verifier("verify", "--dir", export.toString(), "--key", pem.toString(), "--head", (head + 1) + ":" + headHash));
    }

    private static int verifier(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "tools/audit-checkpoint-verifier/VerifyAuditCheckpoints.java"));
        command.addAll(List.of(args));
        // The output goes to a file, so that a child that stalls with its output open
        // is stopped at the deadline instead of blocking the read.
        Path log = Files.createTempFile("verifier-output", ".log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        boolean finished = process.waitFor(3, TimeUnit.MINUTES);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
        }
        String output = Files.readString(log, StandardCharsets.UTF_8);
        Files.deleteIfExists(log);
        assertTrue(finished, output);
        System.out.println("VerifyAuditCheckpoints " + args[0] + " exited " + process.exitValue() + ":\n" + output);
        return process.exitValue();
    }

    /**
     * No checkpoint is broken, and none of {@code ownEntryIds} is reported.
     * <p>
     * The database is shared with the other integration tests, whose rows are
     * covered too. A checkpoint may therefore be {@code LEDGER_CHECK_FAILED} over a
     * row another test left failing the ledger's own check; what must hold is that
     * every checkpoint is intact and that the rows written here are not among the
     * reported ones.
     */
    private static void assertVerified(String conversation, List<String> ownEntryIds) {
        // Every page of the chain: a call stops at its budget and says where to go on.
        Long from = 0L;
        int pages = 0;
        while (from != null) {
            JsonPath report = given().queryParam("from", from).queryParam("limit", 100).get(CHECKPOINTS + "/verify").then().statusCode(200)
                    .extract().jsonPath();
            assertEquals(0, report.getLong("strayCheckpointRows"), report.prettify());
            List<Map<String, Object>> results = report.getList("checkpoints");
            assertTrue(results.size() > 0);
            for (Map<String, Object> result : results) {
                assertTrue(List.of("VALID", "LEDGER_CHECK_FAILED").contains(result.get("status")), report.prettify());
                for (String list : List.of("missingEntryIds", "changedEntryIds", "ledgerFailedEntryIds")) {
                    @SuppressWarnings("unchecked")
                    List<String> reported = (List<String>) result.get(list);
                    assertTrue(reported.stream().noneMatch(ownEntryIds::contains), list + ": " + reported);
                }
            }
            Number next = report.get("nextFrom");
            from = next == null ? null : next.longValue();
            assertTrue(++pages < 1_000, "verification does not converge");
        }
        // The ledger's own verdict on exactly the rows written here, not a total that
        // other tests' rows could make up: every one VALID (an UNSIGNED row is not
        // among the checkpoint's ledger failures, so the report above would miss it).
        JsonPath ledgerReport = given().get("/auditstore/verify/" + conversation).then().statusCode(200).extract().jsonPath();
        assertEquals(ownEntryIds.size(), ledgerReport.getInt("entriesChecked"), ledgerReport.prettify());
        assertEquals(ownEntryIds.size(), ledgerReport.getInt("valid"), ledgerReport.prettify());
    }

    /**
     * The system schedule goes with the test: the tests that run after it share the
     * database and run with checkpoints switched off.
     */
    @AfterEach
    public void removeTheSystemSchedule() throws Exception {
        Optional<ScheduleConfiguration> schedule = scheduleStore.readScheduleByName(AuditCheckpointSchedules.SCHEDULE_NAME);
        if (schedule.isPresent()) {
            scheduleStore.deleteSchedule(schedule.get().getId());
        }
    }
}
