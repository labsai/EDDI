/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Verifies an export of EDDI's audit checkpoints without EDDI: one file, JDK 25
 * and nothing else. See README.md next to this file and
 * {@code docs/audit-ledger.md#verifying-without-eddi}.
 *
 * <pre>
 * java VerifyAuditCheckpoints.java fetch  --url https://eddi.example.com --out export [--ledger-conversation ID]...
 * java VerifyAuditCheckpoints.java verify --dir export --key checkpoint-key-v1.pem [--head 41:&lt;hash&gt;] [--ledger]
 * </pre>
 *
 * Exit code 0: every check passed. 1: a check failed. 2: wrong arguments or an
 * unreadable export.
 * <p>
 * It trusts only the public key file(s) given with {@code --key} and the
 * {@code key-id} inside each signed statement. Everything else in the export,
 * including the {@code hash} and {@code /keys} the deployment served, is
 * recomputed or ignored.
 */
public class VerifyAuditCheckpoints {

    static final String FORMAT = "eddi-audit-checkpoint-v1";
    static final String ALGORITHM = "ML-DSA-87";
    static final String GENESIS = "0".repeat(64);
    static final String REDACTION_MARKER_KEY = "gdprRedaction";

    static final int LIST_PAGE = 500;
    static final int LEAF_PAGE = 10_000;
    static final int LEDGER_PAGE = 1_000;

    private static final HexFormat HEX = HexFormat.of();

    public static void main(String[] args) {
        System.exit(run(args, System.out));
    }

    /** The whole program; returns the exit code. */
    public static int run(String[] args, PrintStream out) {
        if (args.length == 0) {
            return usage(out, null);
        }
        try {
            return switch (args[0]) {
                case "fetch" -> fetch(Args.parse(args, 1, List.of("--url", "--out", "--token-env", "--token-file", "--ledger-conversation",
                        "--ledger-agent"), List.of("--ledger-admin-actions")), out);
                case "verify" -> verify(Args.parse(args, 1, List.of("--dir", "--key", "--head"), List.of("--ledger")), out);
                default -> usage(out, "Unknown command '" + args[0] + "'");
            };
        } catch (UsageException e) {
            return usage(out, e.getMessage());
        } catch (IOException | RuntimeException e) {
            out.println("ERROR: " + e.getMessage());
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.println("ERROR: interrupted");
            return 2;
        }
    }

    private static int usage(PrintStream out, String problem) {
        if (problem != null) {
            out.println("ERROR: " + problem);
        }
        out.println("""
                Usage:
                  java VerifyAuditCheckpoints.java fetch --url <EDDI base URL> --out <empty directory>
                        [--token-env <VARIABLE> | --token-file <file>]   bearer token (default: the variable EDDI_TOKEN, if set)
                        [--ledger-conversation <id>]... [--ledger-agent <id>]... [--ledger-admin-actions]
                  java VerifyAuditCheckpoints.java verify --dir <export directory> --key <public key .pem or .der>...
                        [--head <number>:<statement hash>]   the head published outside the deployment
                        [--ledger]                           also recompute leaves from exported ledger rows
                Exit code: 0 all checks passed, 1 a check failed, 2 usage or input error.""");
        return 2;
    }

    // =====================================================================
    // fetch
    // =====================================================================

    private static int fetch(Args args, PrintStream out) throws IOException, InterruptedException {
        String base = args.required("--url").replaceAll("/+$", "");
        URI baseUri = URI.create(base);
        if (baseUri.getScheme() == null || !(baseUri.getScheme().equals("https") || baseUri.getScheme().equals("http"))) {
            throw new UsageException("--url must be an http(s) URL");
        }
        Path dir = Path.of(args.required("--out"));
        if (Files.exists(dir)) {
            try (Stream<Path> entries = Files.list(dir)) {
                if (entries.findAny().isPresent()) {
                    throw new UsageException("--out must be a new or empty directory: " + dir);
                }
            }
        }
        String token = token(args);
        if (token != null && baseUri.getScheme().equals("http") && !isLoopback(baseUri.getHost())) {
            throw new UsageException("a bearer token is never sent over plain http; use an https --url (http is accepted only for a loopback host)");
        }
        Http http = new Http(base, token);
        Files.createDirectories(dir.resolve("checkpoints"));

        List<Long> numbers = new ArrayList<>();
        for (int skip = 0;; skip += LIST_PAGE) {
            List<Object> page = Json.array(Json.parse(http.get("/auditstore/checkpoints?skip=" + skip + "&limit=" + LIST_PAGE)), "list");
            for (Object row : page) {
                numbers.add(Json.longField(Json.object(row, "checkpoint"), "number"));
            }
            if (page.size() < LIST_PAGE) {
                break;
            }
        }
        numbers.sort(null);
        for (long number : numbers) {
            byte[] view = http.get("/auditstore/checkpoints/" + number);
            Files.write(dir.resolve("checkpoints").resolve(checkpointFile(number)), view);
            List<Object> leaves = new ArrayList<>();
            for (long skip = 0;; skip += LEAF_PAGE) {
                List<Object> page = Json.array(Json.parse(http.get("/auditstore/checkpoints/" + number + "/leaves?skip=" + skip + "&limit=" + LEAF_PAGE)),
                        "leaves");
                leaves.addAll(page);
                if (page.size() < LEAF_PAGE) {
                    break;
                }
            }
            Files.writeString(dir.resolve("checkpoints").resolve(leavesFile(number)), Json.write(leaves));
        }
        out.println("Fetched " + numbers.size() + " checkpoint(s) from " + base + " into " + dir);

        int rows = 0;
        List<String[]> ledgerReads = new ArrayList<>();
        for (String id : args.all("--ledger-conversation")) {
            ledgerReads.add(new String[]{"conversation-" + safe(id), "/auditstore/" + encode(id)});
        }
        for (String id : args.all("--ledger-agent")) {
            ledgerReads.add(new String[]{"agent-" + safe(id), "/auditstore/agent/" + encode(id)});
        }
        if (args.flag("--ledger-admin-actions")) {
            ledgerReads.add(new String[]{"admin-actions", "/auditstore/admin-actions"});
        }
        if (!ledgerReads.isEmpty()) {
            Files.createDirectories(dir.resolve("ledger"));
        }
        for (String[] read : ledgerReads) {
            List<Object> all = new ArrayList<>();
            for (int skip = 0;; skip += LEDGER_PAGE) {
                String separator = read[1].contains("?") ? "&" : "?";
                List<Object> page = Json.array(Json.parse(http.get(read[1] + separator + "skip=" + skip + "&limit=" + LEDGER_PAGE)), "ledger rows");
                all.addAll(page);
                if (page.size() < LEDGER_PAGE) {
                    break;
                }
            }
            Files.writeString(dir.resolve("ledger").resolve(read[0] + ".json"), Json.write(all));
            rows += all.size();
        }
        if (!ledgerReads.isEmpty()) {
            out.println("Fetched " + rows + " ledger row(s) into " + dir.resolve("ledger"));
        }
        Files.writeString(dir.resolve("fetch.txt"), "Fetched from " + base + " at " + Instant.now() + "\nThis note is not evidence.\n");
        return 0;
    }

    /** Whether the host is this machine, where a token cannot be read on the way. */
    static boolean isLoopback(String host) {
        if (host == null) {
            return false;
        }
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        return h.equalsIgnoreCase("localhost") || h.equals("::1") || h.matches("127(\\.\\d{1,3}){3}");
    }

    private static String token(Args args) throws IOException {
        if (args.one("--token-file") != null) {
            return Files.readString(Path.of(args.one("--token-file"))).strip();
        }
        String variable = args.one("--token-env") != null ? args.one("--token-env") : "EDDI_TOKEN";
        String value = System.getenv(variable);
        if (args.one("--token-env") != null && (value == null || value.isBlank())) {
            throw new UsageException("The environment variable " + variable + " is not set");
        }
        return value == null || value.isBlank() ? null : value.strip();
    }

    static String checkpointFile(long number) {
        return String.format(Locale.ROOT, "%012d.json", number);
    }

    static String leavesFile(long number) {
        return String.format(Locale.ROOT, "%012d.leaves.json", number);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String safe(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** GET with an optional bearer token; no redirects, so the token goes nowhere else. */
    private static final class Http {
        private final String base;
        private final String token;
        private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(30))
                .build();

        Http(String base, String token) {
            this.base = base;
            this.token = token;
        }

        byte[] get(String path) throws IOException, InterruptedException {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofMinutes(2)).header("Accept",
                    "application/json");
            if (token != null) {
                request.header("Authorization", "Bearer " + token);
            }
            HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new IOException("GET " + path + " answered HTTP " + response.statusCode());
            }
            return response.body();
        }
    }

    // =====================================================================
    // verify
    // =====================================================================

    /** One checkpoint of the export: its fields and the verbatim statement. */
    record Checkpoint(String id, long number, String previous, long from, long to, long leaves, String root, long created, long keyVersion,
            String keyId, String algorithm, String signature, String format, String exportedStatement, String exportedHash) {
    }

    record Leaf(String checkpointId, long index, String entryId, String leafHash, String signatureDigest) {
    }

    /** Collects check results and prints them. */
    static final class Report {
        private final PrintStream out;
        int failures;
        int passes;
        /** What this run did not check, named in the RESULT line. */
        final List<String> caveats = new ArrayList<>();

        Report(PrintStream out) {
            this.out = out;
        }

        void pass(String message) {
            passes++;
            out.println("PASS  " + message);
        }

        void fail(String message) {
            failures++;
            out.println("FAIL  " + message);
        }

        void info(String message) {
            out.println("INFO  " + message);
        }

        void check(boolean ok, String passMessage, String failMessage) {
            if (ok) {
                pass(passMessage);
            } else {
                fail(failMessage);
            }
        }
    }

    private static int verify(Args args, PrintStream out) throws IOException {
        Path dir = Path.of(args.required("--dir"));
        List<String> keyFiles = args.all("--key");
        if (keyFiles.isEmpty()) {
            throw new UsageException("At least one --key (the pinned public key) is required");
        }
        Head head = parseHead(args.one("--head"));
        Report report = new Report(out);

        // The pinned keys: the only trusted input.
        Map<String, PublicKey> pinned = new LinkedHashMap<>();
        for (String file : keyFiles) {
            PublicKey key = loadKey(Path.of(file));
            String keyId = sha256Hex(key.getEncoded());
            pinned.put(keyId, key);
            report.info("Pinned key " + file + ": ML-DSA-87, key-id " + keyId);
        }

        Path checkpointDir = dir.resolve("checkpoints");
        if (!Files.isDirectory(checkpointDir)) {
            throw new IOException("No checkpoints directory in " + dir);
        }
        TreeMap<Long, Checkpoint> checkpoints = new TreeMap<>();
        try (Stream<Path> files = Files.list(checkpointDir)) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("\\d+\\.json")).sorted().toList()) {
                Checkpoint checkpoint = readCheckpoint(Json.parse(Files.readAllBytes(file)), file);
                if (checkpoints.put(checkpoint.number(), checkpoint) != null) {
                    report.fail("Two files hold checkpoint " + checkpoint.number());
                }
                if (!file.getFileName().toString().equals(checkpointFile(checkpoint.number()))) {
                    report.fail(file.getFileName() + " holds checkpoint " + checkpoint.number());
                }
            }
        }
        if (checkpoints.isEmpty()) {
            report.fail("The export holds no checkpoint");
            return finish(report, null);
        }

        Map<Long, List<Leaf>> leavesByNumber = new TreeMap<>();
        Map<Long, String> hashes = new TreeMap<>();
        Checkpoint previous = null;
        String previousHash = null;
        for (Checkpoint checkpoint : checkpoints.values()) {
            String label = "checkpoint " + checkpoint.number() + ": ";
            String statement = verifyStatement(checkpoint, pinned, report, label);
            String hash = statement == null ? null : sha256Hex(statement.getBytes(StandardCharsets.US_ASCII));
            hashes.put(checkpoint.number(), hash);
            verifyChain(checkpoint, previous, previousHash, report, label);
            List<Leaf> leaves = verifyLeaves(checkpoint, checkpointDir.resolve(leavesFile(checkpoint.number())), report, label);
            if (leaves != null) {
                leavesByNumber.put(checkpoint.number(), leaves);
            }
            previous = checkpoint;
            previousHash = hash;
        }

        if (head != null) {
            verifyHead(head, checkpoints, hashes, report);
        } else {
            report.info("No --head given: the removal of the newest checkpoints cannot be detected. Compare the last hash below with the head "
                    + "published outside the deployment (log line or webhook receiver).");
            report.caveats.add("head not checked");
        }

        if (args.flag("--ledger")) {
            verifyLedger(dir.resolve("ledger"), checkpoints, leavesByNumber, report);
        } else {
            report.info("Ledger rows not checked (no --ledger): this run shows the checkpoints are signed, chained and match their leaf lists, "
                    + "not that the ledger still holds the entries.");
            report.caveats.add("ledger not checked");
        }
        Checkpoint last = checkpoints.lastEntry().getValue();
        return finish(report, "checkpoints " + checkpoints.firstKey() + " to " + last.number() + ", newest hash " + hashes.get(last.number()));
    }

    private static int finish(Report report, String summary) {
        String details = (summary == null ? "" : "; " + summary) + report.caveats.stream().map(caveat -> "; " + caveat).reduce("", String::concat);
        if (report.failures == 0) {
            report.out.println("RESULT: PASS (" + report.passes + " checks" + details + ")");
            return 0;
        }
        report.out.println("RESULT: FAIL (" + report.failures + " failed, " + report.passes + " passed" + details + ")");
        return 1;
    }

    /**
     * Format, fields, statement re-rendered from the fields against the verbatim
     * text, key id pinned, ML-DSA-87 signature.
     *
     * @return the statement, or null when it could not be rendered
     */
    static String verifyStatement(Checkpoint c, Map<String, PublicKey> pinned, Report report, String label) {
        if (!FORMAT.equals(c.format())) {
            report.fail(label + "unknown format '" + c.format() + "' (this tool reads " + FORMAT + ")");
            return null;
        }
        if (!ALGORITHM.equals(c.algorithm())) {
            report.fail(label + "algorithm '" + c.algorithm() + "' is not " + ALGORITHM);
            return null;
        }
        for (String[] field : new String[][]{{"previous", c.previous()}, {"root", c.root()}, {"key-id", c.keyId()}}) {
            if (!isHash(field[1])) {
                report.fail(label + field[0] + " is not 64 lower-case hex characters");
                return null;
            }
        }
        String statement = statement(c);
        report.check(statement.equals(c.exportedStatement()), label + "statement matches its fields",
                label + "the exported statement text differs from the statement its fields give");
        String hash = sha256Hex(statement.getBytes(StandardCharsets.US_ASCII));
        if (c.exportedHash() != null && !c.exportedHash().equals(hash)) {
            report.fail(label + "the exported hash is not the SHA-256 of the statement");
        }
        PublicKey key = pinned.get(c.keyId());
        if (key == null) {
            report.fail(label + "signed with key-id " + c.keyId() + ", which is not a pinned key");
            return statement;
        }
        report.check(verifySignature(key, statement.getBytes(StandardCharsets.US_ASCII), c.signature()), label + "ML-DSA-87 signature verifies",
                label + "the signature does not verify under the pinned key " + c.keyId());
        return statement;
    }

    /** The signed statement of format v1, rendered from the fields. */
    static String statement(Checkpoint c) {
        return FORMAT + "\n"
                + "number=" + c.number() + "\n"
                + "previous=" + c.previous() + "\n"
                + "from=" + c.from() + "\n"
                + "to=" + c.to() + "\n"
                + "leaves=" + c.leaves() + "\n"
                + "root=" + c.root() + "\n"
                + "created=" + c.created() + "\n"
                + "key-version=" + c.keyVersion() + "\n"
                + "key-id=" + c.keyId() + "\n"
                + "algorithm=" + c.algorithm() + "\n";
    }

    static void verifyChain(Checkpoint c, Checkpoint previous, String previousHash, Report report, String label) {
        if (c.to() < c.from()) {
            report.fail(label + "the window ends before it starts");
        }
        if (previous == null) {
            if (c.number() != 0) {
                report.fail(label + "the export does not start at checkpoint 0 (checkpoints 0 to " + (c.number() - 1) + " are missing)");
                return;
            }
            report.check(GENESIS.equals(c.previous()) && c.from() == 0, label + "starts the chain (previous all zeros, from 0)",
                    label + "checkpoint 0 must have previous all zeros and from 0");
            return;
        }
        if (c.number() != previous.number() + 1) {
            report.fail(label + "checkpoint(s) " + (previous.number() + 1) + " to " + (c.number() - 1) + " are missing from the export");
            return;
        }
        report.check(previousHash != null && previousHash.equals(c.previous()), label + "previous is the hash of checkpoint " + previous.number(),
                label + "previous is not the hash of checkpoint " + previous.number() + "'s statement");
        report.check(c.from() == previous.to(), label + "window starts where checkpoint " + previous.number() + " ended",
                label + "window does not start where checkpoint " + previous.number() + " ended (from=" + c.from() + ", previous to=" + previous.to()
                        + ")");
    }

    /** Leaf list complete, in order, of this checkpoint, and hashing to its root. */
    static List<Leaf> verifyLeaves(Checkpoint c, Path file, Report report, String label) throws IOException {
        if (!Files.exists(file)) {
            report.fail(label + "no leaf list (" + file.getFileName() + ")");
            return null;
        }
        List<Leaf> leaves = new ArrayList<>();
        for (Object row : Json.array(Json.parse(Files.readAllBytes(file)), file.getFileName().toString())) {
            Map<String, Object> leaf = Json.object(row, "leaf");
            leaves.add(new Leaf(Json.string(leaf, "checkpointId"), Json.longField(leaf, "index"), Json.string(leaf, "entryId"),
                    Json.string(leaf, "leafHash"), Json.string(leaf, "signatureDigest")));
        }
        if (leaves.size() != c.leaves()) {
            report.fail(label + "the statement signs " + c.leaves() + " leaves, the export holds " + leaves.size());
            return null;
        }
        List<byte[]> hashes = new ArrayList<>(leaves.size());
        for (int i = 0; i < leaves.size(); i++) {
            Leaf leaf = leaves.get(i);
            if (leaf.index() != i) {
                report.fail(label + "leaf " + i + " is missing or out of order");
                return null;
            }
            if (!c.id().equals(leaf.checkpointId())) {
                report.fail(label + "leaf " + i + " belongs to another checkpoint id");
                return null;
            }
            if (!isHash(leaf.leafHash()) || leaf.signatureDigest() != null && !isHash(leaf.signatureDigest())) {
                report.fail(label + "leaf " + i + " has a malformed hash");
                return null;
            }
            hashes.add(HEX.parseHex(leaf.leafHash()));
        }
        report.check(HEX.formatHex(merkleRoot(hashes)).equals(c.root()), label + leaves.size() + " leaves hash to the signed root",
                label + "the exported leaves do not hash to the signed root");
        return leaves;
    }

    /** The checkpoint published outside the deployment: {@code --head <number>:<hash>}. */
    record Head(long number, String hash) {
    }

    static void verifyHead(Head head, TreeMap<Long, Checkpoint> checkpoints, Map<Long, String> hashes, Report report) {
        long number = head.number();
        String expected = head.hash();
        if (!checkpoints.containsKey(number)) {
            report.fail("head: the published head is checkpoint " + number + ", the export "
                    + (checkpoints.lastKey() < number ? "ends at " + checkpoints.lastKey() + ": newer checkpoints are missing" : "does not contain it"));
            return;
        }
        report.check(expected.equals(hashes.get(number)), "head: checkpoint " + number + " has the published hash",
                "head: checkpoint " + number + " in the export does not have the published hash " + expected);
        if (checkpoints.lastKey() > number) {
            report.info("head: the export continues past the published head to checkpoint " + checkpoints.lastKey());
        }
    }

    static Head parseHead(String value) {
        if (value == null) {
            return null;
        }
        String[] parts = value.split(":", -1);
        if (parts.length != 2 || !parts[0].matches("\\d{1,18}") || !isHash(parts[1].toLowerCase())) {
            throw new UsageException("--head must be <number>:<64 hex statement hash>");
        }
        return new Head(Long.parseLong(parts[0]), parts[1].toLowerCase());
    }

    /**
     * The optional step: recompute each leaf from the exported ledger row, the
     * way EDDI does, accepting a row in the exact shape a GDPR erasure leaves.
     */
    static void verifyLedger(Path ledgerDir, TreeMap<Long, Checkpoint> checkpoints, Map<Long, List<Leaf>> leavesByNumber, Report report)
            throws IOException {
        if (!Files.isDirectory(ledgerDir)) {
            report.fail("ledger: --ledger was given, but the export has no ledger directory (fetch with --ledger-conversation or --ledger-agent)");
            return;
        }
        // Every copy of a row is kept: the same entry can be in a conversation export and
        // an agent export, and a bad second copy must not hide behind a good first one.
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(ledgerDir)) {
            for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList()) {
                for (Object row : Json.array(Json.parse(Files.readAllBytes(file)), file.getFileName().toString())) {
                    Map<String, Object> entry = Json.object(row, "ledger row");
                    String id = Json.string(entry, "id");
                    List<Map<String, Object>> copies = rows.computeIfAbsent(id, k -> new ArrayList<>());
                    if (!copies.isEmpty() && !Objects.equals(copies.getFirst().get("hmac"), entry.get("hmac"))) {
                        report.fail("ledger: two different rows for entry " + id);
                    }
                    if (!copies.contains(entry)) {
                        copies.add(entry);
                    }
                }
            }
        }
        long intact = 0, redacted = 0, changed = 0, notExported = 0;
        Set<String> covered = new HashSet<>();
        for (Map.Entry<Long, List<Leaf>> checkpoint : leavesByNumber.entrySet()) {
            for (Leaf leaf : checkpoint.getValue()) {
                covered.add(leaf.entryId());
                List<Map<String, Object>> copies = rows.get(leaf.entryId());
                if (copies == null) {
                    notExported++;
                    continue;
                }
                String verdict = null;
                for (Map<String, Object> row : copies) {
                    String copyVerdict = matchLeaf(leaf, row);
                    if (!copyVerdict.equals("intact") && !copyVerdict.equals("redacted")) {
                        verdict = copyVerdict;
                        break;
                    }
                    if (verdict == null) {
                        verdict = copyVerdict;
                    }
                }
                if (verdict == null) {
                    // No copy at all (an empty list): nothing was exported for this leaf.
                    notExported++;
                    continue;
                }
                switch (verdict) {
                    case "intact" -> intact++;
                    case "redacted" -> redacted++;
                    default -> {
                        changed++;
                        report.fail("ledger: entry " + leaf.entryId() + " (checkpoint " + checkpoint.getKey() + ", leaf " + leaf.index()
                                + ") does not match its leaf");
                    }
                }
            }
        }
        if (intact + redacted == 0) {
            report.fail("ledger: no exported ledger row matched any leaf; nothing was checked (export the conversations or agents the "
                    + "checkpoints cover)");
        } else if (changed == 0) {
            report.pass("ledger: " + intact + " exported row(s) match their leaf, " + redacted + " match as redacted after the checkpoint");
        }
        if (notExported > 0) {
            report.info("ledger: " + notExported + " leaf/leaves have no row in the export and were NOT checked");
            report.caveats.add(notExported + " leaf/leaves not checked against a ledger row");
        }
        // A row that no checkpoint lists, with a timestamp inside a signed window, was not
        // in the ledger when the scan closed that window: it arrived later than the
        // look-back, or it was inserted afterwards with an old timestamp. The checkpoints
        // cannot tell which. Like the service's uncoveredEntries, it is reported and does
        // not make any checkpoint invalid.
        long newer = 0;
        long uncovered = 0;
        for (Map.Entry<String, List<Map<String, Object>>> row : rows.entrySet()) {
            if (covered.contains(row.getKey())) {
                continue;
            }
            long timestamp;
            try {
                timestamp = Instant.parse(Json.string(row.getValue().getFirst(), "timestamp")).toEpochMilli();
            } catch (RuntimeException unreadable) {
                report.fail("ledger: entry " + row.getKey() + " has no readable ISO-8601 timestamp, so its window cannot be checked");
                continue;
            }
            Checkpoint window = checkpoints.values().stream().filter(c -> c.from() <= timestamp && timestamp < c.to()).findFirst().orElse(null);
            if (window != null) {
                uncovered++;
                report.out.println("UNCOVERED  ledger: entry " + row.getKey() + " (timestamp " + Instant.ofEpochMilli(timestamp)
                        + ") is a leaf of no checkpoint but lies in the window of checkpoint " + window.number() + " [" + window.from() + ", "
                        + window.to() + "): it reached the ledger after that window was closed (later than the look-back), or it was "
                        + "inserted afterwards; the checkpoints cannot tell which. It does not make the checkpoint invalid");
            } else {
                newer++;
            }
        }
        if (uncovered > 0) {
            report.caveats.add(uncovered + " uncovered row(s) inside signed windows");
        }
        if (newer > 0) {
            report.info("ledger: " + newer + " exported row(s) lie outside every signed window (newer than the newest checkpoint)");
        }
        report.info("ledger: a leaf binds an entry's id, conversation, sequence, HMAC and agent signature, not its content; the content is "
                + "bound by the HMAC, which only the deployment's key can check (/auditstore/verify)");
    }

    /** "intact", "redacted" or "changed", exactly as AuditCheckpointService#matchLeaf. */
    static String matchLeaf(Leaf leaf, Map<String, Object> row) {
        try {
            String id = Json.string(row, "id");
            String conversationId = Json.string(row, "conversationId");
            long sequence = Json.longField(row, "sequence");
            String current = leafHash(id, conversationId, sequence, Json.string(row, "hmac"), signatureDigest(Json.string(row, "agentSignature")));
            if (current.equals(leaf.leafHash())) {
                return "intact";
            }
            if (hasErasureShape(row) && Json.object(row.get("input"), "input").get(REDACTION_MARKER_KEY) instanceof Map<?, ?> marker
                    && marker.get("originalHmac") instanceof String originalHmac) {
                String original = leafHash(id, conversationId, sequence, originalHmac, leaf.signatureDigest());
                if (original.equals(leaf.leafHash())) {
                    return "redacted";
                }
            }
        } catch (RuntimeException malformed) {
            return "changed";
        }
        return "changed";
    }

    /** The marker is all of {@code input}; {@code output}, {@code llmDetail} and {@code toolCalls} are gone. */
    static boolean hasErasureShape(Map<String, Object> row) {
        return row.get("input") instanceof Map<?, ?> input && input.size() == 1 && input.containsKey(REDACTION_MARKER_KEY) && isEmpty(row.get("output"))
                && isEmpty(row.get("llmDetail")) && isEmpty(row.get("toolCalls"));
    }

    private static boolean isEmpty(Object value) {
        return value == null || value instanceof Map<?, ?> map && map.isEmpty();
    }

    static Checkpoint readCheckpoint(Object json, Path file) {
        Map<String, Object> view = Json.object(json, file.getFileName().toString());
        Map<String, Object> c = Json.object(view.get("checkpoint"), "checkpoint");
        return new Checkpoint(Json.string(c, "id"), Json.longField(c, "number"), Json.string(c, "previousHash"), Json.longField(c, "fromInclusive"),
                Json.longField(c, "toExclusive"), Json.longField(c, "leafCount"), Json.string(c, "merkleRoot"), Json.longField(c, "createdAt"),
                Json.longField(c, "keyVersion"), Json.string(c, "keyId"), Json.string(c, "algorithm"), Json.string(c, "signature"),
                Json.string(c, "format"), Json.string(view, "statement"), Json.string(view, "hash"));
    }

    // =====================================================================
    // Format v1 (docs/audit-ledger.md#format-version-1)
    // =====================================================================

    static String signatureDigest(String agentSignature) {
        if (agentSignature == null) {
            return null;
        }
        MessageDigest digest = sha256();
        digest.update((FORMAT + ":agent-signature\n").getBytes(StandardCharsets.US_ASCII));
        digest.update(agentSignature.getBytes(StandardCharsets.UTF_8));
        return HEX.formatHex(digest.digest());
    }

    static String leafHash(String id, String conversationId, long sequence, String hmac, String signatureDigestHex) {
        ByteArrayOutputStream data = new ByteArrayOutputStream(256);
        data.write(0x00);
        data.writeBytes((FORMAT + ":leaf\n").getBytes(StandardCharsets.US_ASCII));
        text(data, id);
        text(data, conversationId);
        data.writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(sequence).array());
        text(data, hmac);
        if (signatureDigestHex == null) {
            data.write(0x00);
        } else {
            byte[] raw = HEX.parseHex(signatureDigestHex);
            if (raw.length != 32) {
                throw new IllegalArgumentException("A signature digest is 32 bytes");
            }
            data.write(0x01);
            data.writeBytes(raw);
        }
        return HEX.formatHex(sha256().digest(data.toByteArray()));
    }

    private static void text(ByteArrayOutputStream out, String value) {
        if (value == null) {
            out.write(0x00);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write(0x01);
        out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        out.writeBytes(bytes);
    }

    /** RFC 6962 Merkle tree hash. */
    static byte[] merkleRoot(List<byte[]> leaves) {
        if (leaves.isEmpty()) {
            return sha256().digest();
        }
        return subtree(leaves, 0, leaves.size());
    }

    private static byte[] subtree(List<byte[]> leaves, int from, int count) {
        if (count == 1) {
            return leaves.get(from);
        }
        int split = Integer.highestOneBit(count - 1);
        MessageDigest digest = sha256();
        digest.update((byte) 0x01);
        digest.update(subtree(leaves, from, split));
        digest.update(subtree(leaves, from + split, count - split));
        return digest.digest();
    }

    static PublicKey loadKey(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        String text = new String(bytes, StandardCharsets.US_ASCII);
        byte[] der = bytes;
        if (text.contains("-----BEGIN PUBLIC KEY-----")) {
            int start = text.indexOf("-----BEGIN PUBLIC KEY-----") + "-----BEGIN PUBLIC KEY-----".length();
            int end = text.indexOf("-----END PUBLIC KEY-----", start);
            if (end < 0) {
                throw new IOException(file + ": unterminated PEM block");
            }
            der = Base64.getMimeDecoder().decode(text.substring(start, end));
        }
        PublicKey key;
        try {
            key = KeyFactory.getInstance("ML-DSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception e) {
            throw new IOException(file + " is not an ML-DSA public key (X.509 SubjectPublicKeyInfo, PEM or DER): " + e.getMessage());
        }
        if (!(key.getParams() instanceof NamedParameterSpec spec) || !ALGORITHM.equalsIgnoreCase(spec.getName())) {
            throw new IOException(file + " is not an " + ALGORITHM + " key");
        }
        return key;
    }

    static boolean verifySignature(PublicKey key, byte[] statement, String signatureBase64) {
        if (signatureBase64 == null) {
            return false;
        }
        try {
            Signature signature = Signature.getInstance(ALGORITHM);
            signature.initVerify(key);
            signature.update(statement);
            return signature.verify(Base64.getDecoder().decode(signatureBase64));
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isHash(String value) {
        return value != null && value.length() == 64 && value.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f');
    }

    static String sha256Hex(byte[] bytes) {
        return HEX.formatHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // =====================================================================
    // Arguments
    // =====================================================================

    static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }

    static final class Args {
        private final Map<String, List<String>> values = new LinkedHashMap<>();

        static Args parse(String[] args, int from, List<String> withValue, List<String> flags) {
            Args parsed = new Args();
            for (int i = from; i < args.length; i++) {
                String name = args[i];
                if (flags.contains(name)) {
                    parsed.values.computeIfAbsent(name, k -> new ArrayList<>()).add("true");
                } else if (withValue.contains(name)) {
                    if (i + 1 >= args.length) {
                        throw new UsageException(name + " needs a value");
                    }
                    parsed.values.computeIfAbsent(name, k -> new ArrayList<>()).add(args[++i]);
                } else {
                    throw new UsageException("Unknown argument '" + name + "'");
                }
            }
            return parsed;
        }

        String one(String name) {
            List<String> all = all(name);
            if (all.size() > 1) {
                throw new UsageException(name + " may be given once");
            }
            return all.isEmpty() ? null : all.getFirst();
        }

        String required(String name) {
            String value = one(name);
            if (value == null) {
                throw new UsageException(name + " is required");
            }
            return value;
        }

        List<String> all(String name) {
            return values.getOrDefault(name, List.of());
        }

        boolean flag(String name) {
            return values.containsKey(name);
        }
    }

    // =====================================================================
    // JSON: a small strict reader (fail closed) and a writer for fetch
    // =====================================================================

    static final class Json {
        private static final int MAX_DEPTH = 64;
        private final String text;
        private int pos;

        private Json(String text) {
            this.text = text;
        }

        /** Parses one JSON document; anything malformed, duplicated or trailing is an error. */
        static Object parse(byte[] bytes) {
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException e) {
                throw new IllegalArgumentException("The JSON is not valid UTF-8");
            }
            Json json = new Json(text);
            json.skipWhitespace();
            Object value = json.value(0);
            json.skipWhitespace();
            if (json.pos != text.length()) {
                throw json.error("trailing characters");
            }
            return value;
        }

        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException("Malformed JSON at offset " + pos + ": " + message);
        }

        private void skipWhitespace() {
            while (pos < text.length() && (text.charAt(pos) == ' ' || text.charAt(pos) == '\t' || text.charAt(pos) == '\n' || text.charAt(pos) == '\r')) {
                pos++;
            }
        }

        private Object value(int depth) {
            if (depth > MAX_DEPTH) {
                throw error("nested too deeply");
            }
            if (pos >= text.length()) {
                throw error("unexpected end");
            }
            char c = text.charAt(pos);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Object literal(String word, Object value) {
            if (!text.startsWith(word, pos)) {
                throw error("unexpected token");
            }
            pos += word.length();
            return value;
        }

        private Map<String, Object> object(int depth) {
            Map<String, Object> result = new LinkedHashMap<>();
            pos++;
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                return result;
            }
            while (true) {
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != '"') {
                    throw error("expected a member name");
                }
                String name = string();
                skipWhitespace();
                expect(':');
                skipWhitespace();
                Object value = value(depth + 1);
                if (result.containsKey(name)) {
                    throw error("duplicate member '" + name + "'");
                }
                result.put(name, value);
                skipWhitespace();
                if (pos < text.length() && text.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                expect('}');
                return result;
            }
        }

        private List<Object> array(int depth) {
            List<Object> result = new ArrayList<>();
            pos++;
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                return result;
            }
            while (true) {
                skipWhitespace();
                result.add(value(depth + 1));
                skipWhitespace();
                if (pos < text.length() && text.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                expect(']');
                return result;
            }
        }

        private void expect(char c) {
            if (pos >= text.length() || text.charAt(pos) != c) {
                throw error("expected '" + c + "'");
            }
            pos++;
        }

        private String string() {
            pos++;
            StringBuilder out = new StringBuilder();
            while (true) {
                if (pos >= text.length()) {
                    throw error("unterminated string");
                }
                char c = text.charAt(pos++);
                if (c == '"') {
                    return requirePairedSurrogates(out.toString());
                }
                if (c < 0x20) {
                    throw error("control character in a string");
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                if (pos >= text.length()) {
                    throw error("unterminated escape");
                }
                char e = text.charAt(pos++);
                switch (e) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (pos + 4 > text.length() || !text.substring(pos, pos + 4).matches("[0-9A-Fa-f]{4}")) {
                            throw error("bad \\u escape");
                        }
                        out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw error("bad escape");
                }
            }
        }

        private static boolean isAsciiDigit(char c) {
            return c >= '0' && c <= '9';
        }

        /** A lone surrogate (a high or low surrogate escape without its pair) is not text. */
        private String requirePairedSurrogates(String value) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (Character.isHighSurrogate(c) && i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                    i++;
                } else if (Character.isSurrogate(c)) {
                    throw error("unpaired surrogate in a string");
                }
            }
            return value;
        }

        private BigDecimal number() {
            int start = pos;
            if (pos < text.length() && text.charAt(pos) == '-') {
                pos++;
            }
            if (pos < text.length() && text.charAt(pos) == '0') {
                pos++;
            } else if (pos < text.length() && text.charAt(pos) >= '1' && text.charAt(pos) <= '9') {
                while (pos < text.length() && isAsciiDigit(text.charAt(pos))) {
                    pos++;
                }
            } else {
                throw error("unexpected character");
            }
            if (pos < text.length() && text.charAt(pos) == '.') {
                pos++;
                int digits = pos;
                while (pos < text.length() && isAsciiDigit(text.charAt(pos))) {
                    pos++;
                }
                if (pos == digits) {
                    throw error("digits expected after '.'");
                }
            }
            if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                pos++;
                if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
                    pos++;
                }
                int digits = pos;
                while (pos < text.length() && isAsciiDigit(text.charAt(pos))) {
                    pos++;
                }
                if (pos == digits) {
                    throw error("digits expected in the exponent");
                }
            }
            return new BigDecimal(text.substring(start, pos));
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> object(Object value, String what) {
            if (!(value instanceof Map<?, ?>)) {
                throw new IllegalArgumentException(what + " is not a JSON object");
            }
            return (Map<String, Object>) value;
        }

        @SuppressWarnings("unchecked")
        static List<Object> array(Object value, String what) {
            if (!(value instanceof List<?>)) {
                throw new IllegalArgumentException(what + " is not a JSON array");
            }
            return (List<Object>) value;
        }

        /** A string member, or null when it is absent or null; anything else is an error. */
        static String string(Map<String, Object> object, String name) {
            Object value = object.get(name);
            if (value != null && !(value instanceof String)) {
                throw new IllegalArgumentException("'" + name + "' is not a string");
            }
            return (String) value;
        }

        /** A required integer member that fits a long exactly. */
        static long longField(Map<String, Object> object, String name) {
            if (!(object.get(name) instanceof BigDecimal number)) {
                throw new IllegalArgumentException("'" + name + "' is missing or not a number");
            }
            try {
                return number.longValueExact();
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException("'" + name + "' is not an integer that fits 64 bits");
            }
        }

        static String write(Object value) {
            StringBuilder out = new StringBuilder();
            write(value, out);
            return out.toString();
        }

        private static void write(Object value, StringBuilder out) {
            switch (value) {
                case null -> out.append("null");
                case String s -> {
                    out.append('"');
                    for (int i = 0; i < s.length(); i++) {
                        char c = s.charAt(i);
                        switch (c) {
                            case '"' -> out.append("\\\"");
                            case '\\' -> out.append("\\\\");
                            default -> {
                                if (c < 0x20) {
                                    out.append(String.format("\\u%04x", (int) c));
                                } else {
                                    out.append(c);
                                }
                            }
                        }
                    }
                    out.append('"');
                }
                case BigDecimal n -> out.append(n.toString());
                case Boolean b -> out.append(b);
                case Map<?, ?> map -> {
                    out.append('{');
                    boolean first = true;
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        if (!first) {
                            out.append(',');
                        }
                        first = false;
                        write(String.valueOf(entry.getKey()), out);
                        out.append(':');
                        write(entry.getValue(), out);
                    }
                    out.append('}');
                }
                case List<?> list -> {
                    out.append('[');
                    for (int i = 0; i < list.size(); i++) {
                        if (i > 0) {
                            out.append(',');
                        }
                        write(list.get(i), out);
                    }
                    out.append(']');
                }
                default -> throw new IllegalArgumentException("Cannot write " + value.getClass());
            }
        }
    }
}
