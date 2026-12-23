/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys.CheckpointKey;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryLedger;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.TestClock;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import ai.labs.eddi.engine.audit.checkpoint.rest.IRestAuditCheckpoints.CheckpointView;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The offline verifier in {@code tools/audit-checkpoint-verifier}, run against
 * exports of checkpoints the real {@link AuditCheckpointService} signed, in the
 * JSON shape the REST endpoints serve. Every tampered export must fail.
 */
class VerifyAuditCheckpointsToolTest {

    private static final Path SOURCE = Path.of("tools/audit-checkpoint-verifier/VerifyAuditCheckpoints.java");
    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    /**
     * The REST shape: timestamps as ISO-8601 strings, as the REST endpoints serve
     * them.
     */
    private static final ObjectMapper JSON = SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static Method run;

    @TempDir
    Path temp;

    private InMemoryLedger ledger;
    private InMemoryCheckpointStore checkpoints;
    private AuditCheckpointKeys keys;
    private Path export;
    private Path pem;
    private String output;

    @BeforeAll
    static void compileTheTool() throws Exception {
        Path classes = Files.createTempDirectory("verifier-classes");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "the tests run on a JDK");
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int status = compiler.run(null, errors, errors, "-d", classes.toString(), SOURCE.toString());
        assertEquals(0, status, errors.toString(StandardCharsets.UTF_8));
        URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()}, null);
        run = loader.loadClass("VerifyAuditCheckpoints").getMethod("run", String[].class, PrintStream.class);
    }

    @BeforeEach
    void setUp() throws Exception {
        ledger = new InMemoryLedger();
        checkpoints = new InMemoryCheckpointStore();
        keys = CheckpointTestSupport.keys();
        TestClock clock = new TestClock(T0);
        AuditCheckpointService service = new AuditCheckpointService(ledger, checkpoints, keys,
                CheckpointTestSupport.settings(Duration.ZERO, Duration.ZERO, 3), null, new SimpleMeterRegistry(), clock);
        for (int i = 0; i < 10; i++) {
            ledger.appendEntry(CheckpointTestSupport.entry(i % 2 == 0 ? "conv-a" : null, i, clock.instant(), "v5:k:hmac-" + i,
                    i % 3 == 0 ? null : "v1:agent-signature-" + i));
            clock.advance(Duration.ofMillis(i % 4 == 0 ? 0 : 7));
            if (i % 3 == 2 || i == 9) {
                clock.advance(Duration.ofSeconds(1));
                service.run(null);
            }
        }
        assertEquals(3, checkpoints.latest().orElseThrow().number(), "four checkpoints: 3 + 3 + 3 + 1 entries");
        export = temp.resolve("export");
        writeExport(export);
        pem = temp.resolve("key.pem");
        Files.writeString(pem, pem(keys.existingKey(1).orElseThrow()));
    }

    /** Writes the export as {@code fetch} does: the REST views, verbatim. */
    private void writeExport(Path dir) throws IOException {
        Files.createDirectories(dir.resolve("checkpoints"));
        Files.createDirectories(dir.resolve("ledger"));
        for (AuditCheckpoint checkpoint : checkpoints.range(0, 100)) {
            byte[] statement = AuditCheckpointFormat.statement(checkpoint);
            CheckpointView view = new CheckpointView(checkpoint, new String(statement, StandardCharsets.US_ASCII),
                    AuditCheckpointFormat.sha256Hex(statement));
            Files.writeString(dir.resolve("checkpoints").resolve(String.format(Locale.ROOT, "%012d.json", checkpoint.number())),
                    JSON.writeValueAsString(view));
            Files.writeString(dir.resolve("checkpoints").resolve(String.format(Locale.ROOT, "%012d.leaves.json", checkpoint.number())),
                    JSON.writeValueAsString(checkpoints.leaves(checkpoint.id(), 0, 100_000)));
        }
        Files.writeString(dir.resolve("ledger").resolve("conversation-all.json"), JSON.writeValueAsString(ledger.rows()));
    }

    private static String pem(CheckpointKey key) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.publicKey()
                .getEncoded()) + "\n-----END PUBLIC KEY-----\n";
    }

    private int verify(String... extra) throws Exception {
        List<String> args = new ArrayList<>(List.of("verify", "--dir", export.toString(), "--key", pem.toString()));
        args.addAll(List.of(extra));
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int code = (int) run.invoke(null, args.toArray(String[]::new), new PrintStream(buffer, true, StandardCharsets.UTF_8));
        output = buffer.toString(StandardCharsets.UTF_8);
        return code;
    }

    private String head() {
        AuditCheckpoint last = checkpoints.latest().orElseThrow();
        return last.number() + ":" + AuditCheckpointFormat.statementHash(last);
    }

    private Path checkpointFile(long number) {
        return export.resolve("checkpoints").resolve(String.format(Locale.ROOT, "%012d.json", number));
    }

    private Path leavesFile(long number) {
        return export.resolve("checkpoints").resolve(String.format(Locale.ROOT, "%012d.leaves.json", number));
    }

    private void edit(Path file, String from, String to) throws IOException {
        String text = Files.readString(file);
        assertTrue(text.contains(from), "the export contains " + from);
        Files.writeString(file, text.replace(from, to));
    }

    // === what passes ===

    @Test
    @DisplayName("an untouched export verifies: signatures, chain, windows, roots, head and ledger rows")
    void anUntouchedExportVerifies() throws Exception {
        assertEquals(0, verify("--head", head(), "--ledger"), output);
        assertTrue(output.contains("RESULT: PASS"), output);
        assertTrue(output.contains("checkpoint 3: ML-DSA-87 signature verifies"), output);
        assertTrue(output.contains("ledger: 10 exported row(s) match their leaf, 0 match as redacted"), output);
        assertTrue(output.contains("newest hash " + AuditCheckpointFormat.statementHash(checkpoints.latest().orElseThrow())), output);
    }

    @Test
    @DisplayName("without --head the report says that the newest checkpoints could have been removed")
    void withoutHeadTheLimitIsStated() throws Exception {
        assertEquals(0, verify(), output);
        assertTrue(output.contains("No --head given: the removal of the newest checkpoints cannot be detected"), output);
        assertTrue(output.contains("Ledger rows not checked"), output);
    }

    @Test
    @DisplayName("a row erased after its checkpoint matches as redacted, exactly as the service reads it")
    void anErasedRowMatchesAsRedacted() throws Exception {
        AuditEntry row = ledger.rows().get(1);
        ledger.tamper(row.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, Map.of("originalHmac", row.hmac())), null, null, null)
                .withHmac("v5:k:resealed").withAgentSignature("v1:new-signature"));
        writeExport(export);

        assertEquals(0, verify("--ledger"), output);
        assertTrue(output.contains("9 exported row(s) match their leaf, 1 match as redacted"), output);
    }

    @Test
    @DisplayName("a second pinned key (a rotation) is accepted alongside the first")
    void twoPinnedKeys() throws Exception {
        Path other = temp.resolve("other.pem");
        Files.writeString(other, pem(CheckpointTestSupport.keys().signingKey(1)));
        assertEquals(0, verify("--key", other.toString()), output);
    }

    @Test
    @DisplayName("the right key is found whatever its position among the pinned keys")
    void theRightKeyMayComeAfterAWrongOne() throws Exception {
        Path other = temp.resolve("other.pem");
        Files.writeString(other, pem(CheckpointTestSupport.keys().signingKey(1)));
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int code = (int) run.invoke(null, new String[]{"verify", "--dir", export.toString(), "--key", other.toString(), "--key", pem.toString()},
                new PrintStream(buffer, true, StandardCharsets.UTF_8));
        output = buffer.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, output);
    }

    // === what fails ===

    @Test
    @DisplayName("an altered statement text fails")
    void alteredStatementFails() throws Exception {
        edit(checkpointFile(1), "\\nleaves=3\\n", "\\nleaves=4\\n");
        assertEquals(1, verify(), output);
        assertTrue(output.contains("checkpoint 1: the exported statement text differs"), output);
    }

    @Test
    @DisplayName("an altered signed field fails the signature, even with a statement rewritten to match")
    void alteredFieldFailsTheSignature() throws Exception {
        AuditCheckpoint one = checkpoints.byNumber(1).orElseThrow();
        edit(checkpointFile(1), "\"createdAt\":" + one.createdAt(), "\"createdAt\":" + (one.createdAt() - 86_400_000L));
        edit(checkpointFile(1), "created=" + one.createdAt(), "created=" + (one.createdAt() - 86_400_000L));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("checkpoint 1: the signature does not verify"), output);
    }

    @Test
    @DisplayName("an altered leaf fails the root")
    void alteredLeafFailsTheRoot() throws Exception {
        AuditCheckpointLeaf leaf = checkpoints.leaves(checkpoints.byNumber(2).orElseThrow().id(), 1, 1).getFirst();
        edit(leavesFile(2), leaf.leafHash(), "0".repeat(64));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("checkpoint 2: the exported leaves do not hash to the signed root"), output);
    }

    @Test
    @DisplayName("a missing leaf fails")
    void missingLeafFails() throws Exception {
        List<AuditCheckpointLeaf> leaves = new ArrayList<>(checkpoints.leaves(checkpoints.byNumber(0).orElseThrow().id(), 0, 100));
        leaves.remove(1);
        Files.writeString(leavesFile(0), JSON.writeValueAsString(leaves));
        assertEquals(1, verify(), output);
    }

    @Test
    @DisplayName("a deleted checkpoint in the middle fails the chain")
    void deletedMiddleCheckpointFails() throws Exception {
        Files.delete(checkpointFile(1));
        Files.delete(leavesFile(1));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("checkpoint 2: checkpoint(s) 1 to 1 are missing from the export"), output);
    }

    @Test
    @DisplayName("an export that ends before the published head fails --head, and only --head notices")
    void truncatedExportFailsAgainstTheHead() throws Exception {
        String head = head();
        Files.delete(checkpointFile(3));
        Files.delete(leavesFile(3));
        assertEquals(0, verify(), "without the published head, the truncation is invisible: " + output);
        assertEquals(1, verify("--head", head), output);
        assertTrue(output.contains("ends at 2: newer checkpoints are missing"), output);
    }

    @Test
    @DisplayName("a head published with another hash fails")
    void headWithAnotherHashFails() throws Exception {
        assertEquals(1, verify("--head", "3:" + "ab".repeat(32)), output);
    }

    /**
     * Replaces a checkpoint in the export by one signed with the real key: a key
     * holder's forgery.
     */
    private void resign(AuditCheckpoint forged) throws IOException {
        AuditCheckpoint signed = forged.withSignature(keys.sign(keys.existingKey(1).orElseThrow(), AuditCheckpointFormat.statement(forged)));
        byte[] statement = AuditCheckpointFormat.statement(signed);
        Files.writeString(checkpointFile(signed.number()), JSON.writeValueAsString(new CheckpointView(signed,
                new String(statement, StandardCharsets.US_ASCII), AuditCheckpointFormat.sha256Hex(statement))));
    }

    @Test
    @DisplayName("a validly signed checkpoint that does not name its predecessor's hash fails the chain")
    void aSignedCheckpointOffTheChainFails() throws Exception {
        AuditCheckpoint two = checkpoints.byNumber(2).orElseThrow();
        resign(new AuditCheckpoint(two.id(), 2, "ab".repeat(32), two.fromInclusive(), two.toExclusive(), two.leafCount(), two.merkleRoot(),
                two.createdAt(), two.keyVersion(), two.keyId(), two.algorithm(), null, two.format()));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("checkpoint 2: ML-DSA-87 signature verifies"), "the forgery is signed: " + output);
        assertTrue(output.contains("checkpoint 2: previous is not the hash of checkpoint 1's statement"), output);
    }

    @Test
    @DisplayName("a validly signed checkpoint whose window does not join the previous one fails")
    void aSignedCheckpointWithAGapInTimeFails() throws Exception {
        AuditCheckpoint two = checkpoints.byNumber(2).orElseThrow();
        resign(new AuditCheckpoint(two.id(), 2, two.previousHash(), two.fromInclusive() + 1, two.toExclusive(), two.leafCount(),
                two.merkleRoot(), two.createdAt(), two.keyVersion(), two.keyId(), two.algorithm(), null, two.format()));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("checkpoint 2: window does not start where checkpoint 1 ended"), output);
    }

    @Test
    @DisplayName("a pinned key that did not sign fails every checkpoint")
    void wrongPinnedKeyFails() throws Exception {
        Files.writeString(pem, pem(CheckpointTestSupport.keys().signingKey(1)));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("which is not a pinned key"), output);
    }

    @Test
    @DisplayName("a key-id that names the pinned key over a statement it did not sign fails")
    void forgedStatementUnderThePinnedKeyIdFails() throws Exception {
        // Re-sign checkpoint 0 with another key, but claim the pinned key's id.
        AuditCheckpoint zero = checkpoints.byNumber(0).orElseThrow();
        AuditCheckpointKeys otherKeys = CheckpointTestSupport.keys();
        String signature = otherKeys.sign(otherKeys.signingKey(1), AuditCheckpointFormat.statement(zero));
        edit(checkpointFile(0), zero.signature(), signature);
        assertEquals(1, verify(), output);
        assertTrue(output.contains("checkpoint 0: the signature does not verify"), output);
    }

    @Test
    @DisplayName("a key-id in the statement that is not the pinned key's fails, even when the statement is consistent")
    void wrongKeyIdFails() throws Exception {
        String keyId = checkpoints.byNumber(0).orElseThrow().keyId();
        edit(checkpointFile(0), keyId, "ab".repeat(32));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("checkpoint 0: signed with key-id " + "ab".repeat(32) + ", which is not a pinned key"), output);
    }

    @Test
    @DisplayName("an unknown format version fails")
    void unknownFormatFails() throws Exception {
        edit(checkpointFile(0), "\"format\":\"eddi-audit-checkpoint-v1\"", "\"format\":\"eddi-audit-checkpoint-v2\"");
        assertEquals(1, verify(), output);
        assertTrue(output.contains("unknown format 'eddi-audit-checkpoint-v2'"), output);
    }

    @Test
    @DisplayName("a changed ledger row fails --ledger; a row dressed as an erasure next to content fails too")
    void changedLedgerRowsFail() throws Exception {
        AuditEntry row = ledger.rows().get(4);
        ledger.tamper(row.withHmac("v5:k:rewritten"));
        AuditEntry dressed = ledger.rows().get(5);
        ledger.tamper(dressed.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, Map.of("originalHmac", dressed.hmac())),
                Map.of("output", "still here"), null, null).withHmac("v5:k:resealed"));
        writeExport(export);

        assertEquals(1, verify("--ledger"), output);
        assertTrue(output.contains("entry " + row.id()), output);
        assertTrue(output.contains("entry " + dressed.id()), output);
    }

    @Test
    @DisplayName("a second, different copy of a ledger row in another export file is checked too")
    void aBadSecondCopyOfARowFails() throws Exception {
        AuditEntry row = ledger.rows().get(4);
        String copy = JSON.writeValueAsString(List.of(row)).replace("\"sequence\":" + row.sequence(), "\"sequence\":" + (row.sequence() + 7));
        assertNotEquals(JSON.writeValueAsString(List.of(row)), copy, "the copy differs");
        // The good copy (conversation-all.json) sorts after this one, and before "zz".
        Files.writeString(export.resolve("ledger").resolve("agent-copy.json"), copy);
        assertEquals(1, verify("--ledger"), output);
        assertTrue(output.contains("entry " + row.id()), output);
        Files.move(export.resolve("ledger").resolve("agent-copy.json"), export.resolve("ledger").resolve("zz-copy.json"));
        assertEquals(1, verify("--ledger"), "the order of the files does not matter: " + output);
    }

    @Test
    @DisplayName("fetch refuses to send a bearer token over plain http to a host that is not this machine, before any request")
    void aTokenIsNeverSentOverPlainHttp() throws Exception {
        Path tokenFile = temp.resolve("token");
        Files.writeString(tokenFile, "secret-token");
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int code = (int) run.invoke(null,
                new String[]{"fetch", "--url", "http://audit.invalid", "--out", temp.resolve("fetched").toString(), "--token-file",
                        tokenFile.toString()},
                new PrintStream(buffer, true, StandardCharsets.UTF_8));
        output = buffer.toString(StandardCharsets.UTF_8);
        assertEquals(2, code, output);
        assertTrue(output.contains("never sent over plain http"), output);
    }

    @Test
    @DisplayName("malformed JSON is an input error, not a pass")
    void malformedJsonIsAnError() throws Exception {
        Files.writeString(checkpointFile(0), Files.readString(checkpointFile(0)) + " trailing");
        assertEquals(2, verify(), output);
        Files.writeString(checkpointFile(0), "{\"checkpoint\":{},\"checkpoint\":{}}");
        assertEquals(2, verify(), output);
    }

    // === as a real program ===

    @Test
    @DisplayName("launched as `java VerifyAuditCheckpoints.java`, it exits 0 on a good export and 1 on a tampered one")
    void runsAsASingleFileProgram() throws Exception {
        assertEquals(0, launch("verify", "--dir", export.toString(), "--key", pem.toString(), "--head", head(), "--ledger"), output);
        edit(leavesFile(1), checkpoints.leaves(checkpoints.byNumber(1).orElseThrow().id(), 0, 1).getFirst().leafHash(), "1".repeat(64));
        assertEquals(1, launch("verify", "--dir", export.toString(), "--key", pem.toString()), output);
    }

    private int launch(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), SOURCE.toString()));
        command.addAll(List.of(args));
        // The output goes to a file, so that a child that stalls with its output open
        // is stopped at the deadline instead of blocking the read.
        Path log = Files.createTempFile("verify-output", ".log");
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            boolean finished = process.waitFor(2, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
            output = Files.readString(log, StandardCharsets.UTF_8);
            assertTrue(finished, output);
            return process.exitValue();
        } finally {
            Files.deleteIfExists(log);
        }
    }

    // === JSON strictness ===

    @Test
    @DisplayName("a duplicate member in an otherwise valid document is an input error")
    void duplicateMemberIsAnError() throws Exception {
        edit(checkpointFile(0), "{\"checkpoint\":{", "{\"checkpoint\":{\"number\":0,");
        assertEquals(2, verify(), output);
        assertTrue(output.contains("duplicate member 'number'"), output);
    }

    @Test
    @DisplayName("an integer that does not fit 64 bits is an input error, not a wrapped value")
    void numericOverflowIsAnError() throws Exception {
        edit(checkpointFile(0), "\"leafCount\":3", "\"leafCount\":18446744073709551619");
        assertEquals(2, verify(), output);
        assertTrue(output.contains("fits 64 bits"), output);
    }

    @Test
    @DisplayName("a lone surrogate escape and a non-ASCII digit are input errors")
    void loneSurrogateAndNonAsciiDigitsAreErrors() throws Exception {
        String original = Files.readString(checkpointFile(0));
        edit(checkpointFile(0), "\"statement\":\"", "\"statement\":\"\\ud800");
        assertEquals(2, verify(), output);
        assertTrue(output.contains("unpaired surrogate"), output);

        Files.writeString(checkpointFile(0), original);
        // "3" followed by ARABIC-INDIC DIGIT THREE: read as 33 by a reader that takes
        // any
        // Unicode digit (and then fails only as a leaf-count mismatch, exit 1).
        edit(checkpointFile(0), "\"leafCount\":3", "\"leafCount\":3" + (char) 0x0663);
        assertEquals(2, verify(), output);
        assertTrue(output.contains("Malformed JSON"), output);
    }

    // === chain shape ===

    @Test
    @DisplayName("two files for one checkpoint number (a fork) fail")
    void aForkFails() throws Exception {
        Files.copy(checkpointFile(1), export.resolve("checkpoints").resolve("1.json"));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("Two files hold checkpoint 1"), output);
    }

    @Test
    @DisplayName("an export that does not start at checkpoint 0 fails")
    void anExportThatDoesNotStartAtZeroFails() throws Exception {
        Files.delete(checkpointFile(0));
        Files.delete(leavesFile(0));
        assertEquals(1, verify(), output);
        assertTrue(output.contains("the export does not start at checkpoint 0"), output);
    }

    // === what the RESULT line admits ===

    @Test
    @DisplayName("the RESULT line names what was not checked")
    void theResultLineNamesWhatWasNotChecked() throws Exception {
        assertEquals(0, verify(), output);
        assertTrue(output.contains("; head not checked; ledger not checked)"), output);

        assertEquals(0, verify("--head", head(), "--ledger"), output);
        assertTrue(!output.contains("not checked)"), output);

        List<AuditEntry> rows = new ArrayList<>(ledger.rows());
        rows.removeFirst();
        Files.writeString(export.resolve("ledger").resolve("conversation-all.json"), JSON.writeValueAsString(rows));
        assertEquals(0, verify("--head", head(), "--ledger"), output);
        assertTrue(output.contains("; 1 leaf/leaves not checked against a ledger row)"), output);
    }

    // === the ledger step ===

    @Test
    @DisplayName("--ledger with no exported row that matches any leaf fails instead of passing on nothing")
    void aLedgerStepThatCheckedNothingFails() throws Exception {
        Files.writeString(export.resolve("ledger").resolve("conversation-all.json"), "[]");
        assertEquals(1, verify("--ledger"), output);
        assertTrue(output.contains("no exported ledger row matched any leaf"), output);
    }

    @Test
    @DisplayName("an exported row inside a signed window that no checkpoint lists is reported as uncovered, as the service does, not failed")
    void aRowInsideASignedWindowThatNoCheckpointListsIsReportedUncovered() throws Exception {
        AuditCheckpoint one = checkpoints.byNumber(1).orElseThrow();
        AuditEntry inserted = CheckpointTestSupport.entry("conv-a", 99, Instant.ofEpochMilli(one.fromInclusive()), "v5:k:back-dated", null);
        ledger.appendEntry(inserted);
        writeExport(export);

        assertEquals(0, verify("--ledger"), output);
        assertTrue(output.contains("UNCOVERED  ledger: entry " + inserted.id() + " (timestamp " + Instant.ofEpochMilli(one.fromInclusive())
                + ") is a leaf of no checkpoint but lies in the window of checkpoint 1 [" + one.fromInclusive() + ", " + one.toExclusive() + ")"),
                output);
        assertTrue(output.contains("RESULT: PASS") && output.contains("; 1 uncovered row(s) inside signed windows)"), output);
    }

    @Test
    @DisplayName("an exported row newer than every signed window is reported, not failed")
    void aRowNewerThanEveryWindowIsInformation() throws Exception {
        AuditCheckpoint last = checkpoints.latest().orElseThrow();
        ledger.appendEntry(CheckpointTestSupport.entry("conv-a", 100, Instant.ofEpochMilli(last.toExclusive() + 1), "v5:k:new", null));
        writeExport(export);

        assertEquals(0, verify("--ledger"), output);
        assertTrue(output.contains("1 exported row(s) lie outside every signed window"), output);
    }

}
