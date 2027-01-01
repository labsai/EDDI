/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.AuditRecoveryBudget;
import ai.labs.eddi.engine.audit.AuditVerificationStatus;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys.CheckpointKey;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys.PublicCheckpointKey;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys.CheckpointKeyException;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification.Result;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification.Status;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditEntryRef;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Writes and verifies the audit ledger's checkpoints.
 * <p>
 * <strong>What a checkpoint is for.</strong> The ledger's HMAC proves integrity
 * only to someone holding its key, and an agent's Ed25519 signature only as
 * long as Ed25519 cannot be forged. A checkpoint signs, with a post-quantum key
 * (ML-DSA-87), a Merkle root over a digest of each entry that anyone can
 * recompute from an exported row. A checkpoint made before a break of Ed25519
 * is then the proof that an entry, and the agent signature on it, already
 * existed at that time.
 * <p>
 * <strong>Which entries a checkpoint covers.</strong> The ledger has no global
 * order: an entry's timestamp is the time of the event, and rows reach the
 * store later, from several nodes. So a run does not trust a watermark alone.
 * It reads every entry between the previous window's end (less a look-back) and
 * the clock (less a settle delay), in {@code (timestamp, id)} order, and takes
 * those that are not yet a leaf of any checkpoint. An entry that arrived after
 * its window had closed is therefore covered by the next checkpoint, as long as
 * it is not later than the look-back. The window a checkpoint signs,
 * {@code [from, to)}, says the opposite thing: every entry of that period the
 * ledger held at the time is covered by this checkpoint or an earlier one, so
 * an uncovered entry found there later was not in the ledger then.
 * <p>
 * <strong>One writer.</strong> The schedule that drives this runs on one node
 * at a time, but that is a lease, not a guarantee. The guarantee is the store's
 * unique checkpoint number: see {@link IAuditCheckpointStore}.
 * <p>
 * <strong>It never touches the ledger's write path.</strong> Nothing here is
 * called while an entry is recorded; a failed run is counted, logged and tried
 * again by the next one.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class AuditCheckpointService {

    private static final Logger LOGGER = Logger.getLogger(AuditCheckpointService.class);

    /** Rows read from the ledger per page. */
    static final int PAGE = 1_000;

    /**
     * Largest page ever asked for. Reached only when more than this many entries
     * share one millisecond, which cannot be cut into pages.
     */
    static final int MAX_PAGE = 256_000;

    /** Checkpoints one run writes at most while it works off a backlog. */
    static final int MAX_CHECKPOINTS_PER_RUN = 50;

    /** Leaves and entries handled per round trip during verification. */
    static final int VERIFY_BATCH = 500;

    /**
     * Leaves one {@link #verify} call checks at most, after its first checkpoint.
     * Every leaf is a ledger row read in full and checked under the ledger's keys.
     */
    static final long MAX_VERIFY_LEAVES = 50_000;

    /**
     * The ledger verdicts that mean a row does not verify, as
     * {@code /auditstore/verify} counts them. An unsigned row and an agent
     * signature that merely cannot vouch (missing, revoked or unavailable key) are
     * not among them: the content of such a row is not shown to be altered.
     */
    private static final Set<AuditVerificationStatus> LEDGER_FAILURES = EnumSet.of(AuditVerificationStatus.INVALID,
            AuditVerificationStatus.UNKNOWN_KEY, AuditVerificationStatus.AGENT_SIGNATURE_INVALID);

    /**
     * How far past this node's horizon the newest checkpoint's window may end
     * before a run refuses to continue after it: the clock difference between two
     * nodes that is still taken for ordinary.
     */
    static final Duration HEAD_CLOCK_TOLERANCE = Duration.ofMinutes(2);

    static final String METRIC_RUNS = "eddi_audit_checkpoint_runs_total";
    static final String METRIC_ENTRIES = "eddi_audit_checkpoint_entries_total";
    static final String METRIC_DURATION = "eddi_audit_checkpoint_run_duration";
    static final String METRIC_LAST_CREATED = "eddi_audit_checkpoint_last_created_seconds";

    private static final Comparator<AuditEntryRef> LEAF_ORDER = Comparator.<AuditEntryRef>comparingLong(ref -> ref.timestamp().toEpochMilli())
            .thenComparing((a, b) -> Arrays.compareUnsigned(a.id().getBytes(StandardCharsets.UTF_8), b.id().getBytes(StandardCharsets.UTF_8)));

    private final IAuditStore auditStore;
    private final IAuditCheckpointStore checkpointStore;
    private final AuditCheckpointKeys keys;
    private final AuditCheckpointSettings settings;
    private final AuditLedgerService ledger;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final Timer runTimer;
    private final AtomicLong lastCreatedSeconds = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean();

    /**
     * Checkpoints whose signed leaves one run or verification call keeps at once
     * ({@link #signedLeaves}). The scans go forward in time, so the checkpoints
     * they need come in order; a checkpoint dropped from the cache is read and
     * checked again if it is needed again. The cap bounds the memory a run holds:
     * at most this many checkpoints of {@code max-entries} leaves.
     */
    static final int SIGNED_LEAVES_HELD = 8;

    /**
     * Sends committed checkpoints outside the deployment at the end of every run
     * ({@link AuditCheckpointPublisher}). Set by CDI; null when a test builds the
     * service by hand.
     */
    @Inject
    AuditCheckpointPublisher publisher;

    /** {@link #MAX_VERIFY_LEAVES}; a field so a test can lower it. */
    long verifyLeafBudget = MAX_VERIFY_LEAVES;

    @Inject
    public AuditCheckpointService(IAuditStore auditStore, IAuditCheckpointStore checkpointStore, AuditCheckpointKeys keys,
            AuditCheckpointSettings settings, AuditLedgerService ledger, MeterRegistry meterRegistry) {
        this(auditStore, checkpointStore, keys, settings, ledger, meterRegistry, Clock.systemUTC());
    }

    AuditCheckpointService(IAuditStore auditStore, IAuditCheckpointStore checkpointStore, AuditCheckpointKeys keys,
            AuditCheckpointSettings settings, AuditLedgerService ledger, MeterRegistry meterRegistry, Clock clock) {
        this.auditStore = auditStore;
        this.checkpointStore = checkpointStore;
        this.keys = keys;
        this.settings = settings;
        this.ledger = ledger;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        this.runTimer = meterRegistry.timer(METRIC_DURATION);
        Gauge.builder(METRIC_LAST_CREATED, lastCreatedSeconds, AtomicLong::get).register(meterRegistry);
    }

    /** How a run ended. A run that fails throws instead. */
    public enum Outcome {
        /** At least one checkpoint was written. */
        CREATED,
        /** No entry was waiting to be covered. */
        IDLE,
        /** Another node wrote the next checkpoint first; nothing was written here. */
        LOST_RACE,
        /** A run is already in progress on this node. */
        BUSY,
        /** {@code eddi.audit.checkpoints.enabled} is false. */
        DISABLED
    }

    /**
     * @param outcome
     *            how the run ended
     * @param checkpoints
     *            checkpoints written
     * @param entries
     *            ledger entries they cover
     * @param latestNumber
     *            number of the newest checkpoint afterwards, or -1 when there is
     *            none
     */
    public record RunResult(Outcome outcome, int checkpoints, long entries, long latestNumber) {
    }

    /**
     * One run: checkpoints every entry waiting to be covered, in as many
     * checkpoints as {@code eddi.audit.checkpoints.max-entries} asks for.
     *
     * @param lookbackOverride
     *            look-back for this run instead of the configured one, or null. A
     *            long one picks up entries that arrived too late for the regular
     *            runs
     * @throws RuntimeException
     *             if the run failed; counted as {@code outcome="failed"}
     */
    public RunResult run(Duration lookbackOverride) {
        if (!settings.enabled()) {
            return new RunResult(Outcome.DISABLED, 0, 0, -1);
        }
        if (!running.compareAndSet(false, true)) {
            return new RunResult(Outcome.BUSY, 0, 0, -1);
        }
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            RunResult result = writeCheckpoints(lookbackOverride != null && !lookbackOverride.isNegative() ? lookbackOverride : settings.lookback());
            count(result.outcome().name().toLowerCase(Locale.ROOT));
            if (result.entries() > 0) {
                meterRegistry.counter(METRIC_ENTRIES).increment(result.entries());
            }
            return result;
        } catch (RuntimeException e) {
            count("failed");
            LOGGER.warnf("Audit checkpoint run failed; the next run retries: %s", e.getMessage());
            throw e;
        } finally {
            try {
                sample.stop(runTimer);
                // Also after an idle or failed run: a delivery that failed before is retried.
                // The publisher never throws an exception; the inner finally covers an Error.
                // The pass is bounded (max-per-run, a time budget), and a manual POST waits for
                // it.
                if (publisher != null) {
                    publisher.publishPending(this::publicationRefusal);
                }
            } finally {
                running.set(false);
            }
        }
    }

    /**
     * Whether a stored checkpoint may be published: null when its signature
     * verifies under this deployment's key and it continues {@code predecessor}
     * (null for number 0), else what is wrong. The same checks a writer applies to
     * the head before chaining onto it.
     */
    public String publicationRefusal(AuditCheckpoint checkpoint, AuditCheckpoint predecessor) {
        Verdict signature = checkSignature(checkpoint);
        if (signature != null) {
            return signature.status() + ": " + signature.detail();
        }
        return checkChain(checkpoint, predecessor);
    }

    private void count(String outcome) {
        meterRegistry.counter(METRIC_RUNS, "outcome", outcome).increment();
    }

    private RunResult writeCheckpoints(Duration lookback) {
        long horizon = clock.millis() - settings.settleDelay().toMillis();
        int written = 0;
        long entries = 0;
        boolean lostRace = false;
        heldKeyOrRefuse();
        Optional<AuditCheckpoint> previous = checkpointStore.latest();
        // The leaves each checkpoint row signs, as far as this run had to find out
        // (see covered). Only those cover an entry.
        Map<Long, Map<String, AuditCheckpointLeaf>> trusted = signedLeavesCache();
        if (previous.isPresent()) {
            requireTrustworthyHead(previous.get(), horizon);
            lastCreatedSeconds.set(previous.get().createdAt() / 1000);
        }
        long readUpTo = 0;
        for (int i = 0; i < MAX_CHECKPOINTS_PER_RUN; i++) {
            long previousTo = previous.map(AuditCheckpoint::toExclusive).orElse(0L);
            // The first checkpoint of a run looks back. Each one after it continues where
            // the one before stopped reading. That is still inside the look-back region
            // when the region held more late entries than one checkpoint takes, and the
            // start of the new window otherwise.
            long scanFrom = i == 0 ? Math.max(0L, previousTo - lookback.toMillis()) : Math.min(previousTo, readUpTo);
            if (horizon <= scanFrom) {
                break;
            }
            Pending pending = collectUncovered(scanFrom, horizon, trusted);
            if (pending.refs().isEmpty()) {
                break;
            }
            AuditCheckpoint checkpoint = sign(previous, previousTo, Math.max(previousTo, pending.readUpTo()), pending.refs());
            if (checkpoint == null) {
                lostRace = true;
                break;
            }
            written++;
            entries += checkpoint.leafCount();
            previous = Optional.of(checkpoint);
            lastCreatedSeconds.set(checkpoint.createdAt() / 1000);
            readUpTo = pending.readUpTo();
            if (readUpTo >= horizon) {
                break;
            }
        }
        Outcome outcome = written > 0 ? Outcome.CREATED : lostRace ? Outcome.LOST_RACE : Outcome.IDLE;
        // After a lost race the newest checkpoint is the other node's. It is reported,
        // and nothing else is done with it: the next run verifies it before use.
        Optional<AuditCheckpoint> newest = lostRace ? checkpointStore.latest() : previous;
        return new RunResult(outcome, written, entries, newest.map(AuditCheckpoint::number).orElse(-1L));
    }

    /**
     * Refuses to continue a chain whose newest row this node cannot stand behind.
     * <p>
     * The row comes from a database someone may be able to write to, and the next
     * checkpoint signs its hash and starts its window where that row says. So it is
     * checked first:
     * <ul>
     * <li><b>its signature</b> (format, key id, ML-DSA-87). A row without a valid
     * one is not a checkpoint. Chaining onto it would have the real key vouch for
     * it, and a row claiming a window far in the future would otherwise make every
     * run find nothing to do, quietly, for good;</li>
     * <li><b>its window end against this node's clock.</b> A properly signed
     * checkpoint whose window ends later than this node could have closed it was
     * signed by a node whose clock runs ahead. Entries written since then lie
     * inside a window that is already closed; continuing after it would leave them
     * uncovered and looking back-dated.</li>
     * </ul>
     * Either way the run fails, which is counted, logged and written to the
     * schedule's fire log, until someone has looked at the row.
     */
    private void requireTrustworthyHead(AuditCheckpoint head, long horizon) {
        // The live vault record, not the cache: a write must be authorised by what the
        // vault holds now, as heldKeyOrRefuse does for the configured version.
        Verdict signature = checkSignature(head, true);
        if (signature != null) {
            throw new IllegalStateException("Audit checkpoint " + head.number() + ", the newest row in the checkpoint store, does not verify ("
                    + signature.status() + ": " + signature.detail() + "). No checkpoint is chained onto it. If the row was not written by this "
                    + "deployment, remove it and its leaves from the checkpoint store; GET /auditstore/checkpoints/verify shows the state of "
                    + "the chain.");
        }
        long ahead = head.toExclusive() - horizon;
        if (ahead > HEAD_CLOCK_TOLERANCE.toMillis()) {
            throw new IllegalStateException("Audit checkpoint " + head.number() + " closes its window at " + Instant.ofEpochMilli(head.toExclusive())
                    + ", " + Duration.ofMillis(ahead) + " ahead of where this node's clock puts the end of a window. The node that signed it has a "
                    + "clock that runs ahead, or this node's runs behind. No checkpoint is written until this node's clock has passed that time; "
                    + "fix the clocks, and cover the entries written in between with POST /auditstore/checkpoints?lookback=<duration>.");
        }
    }

    /**
     * @param refs
     *            entries to cover, in leaf order
     * @param readUpTo
     *            every entry before this time (epoch milliseconds) was read
     */
    private record Pending(List<AuditEntryRef> refs, long readUpTo) {
    }

    private Pending collectUncovered(long fromMs, long toMs, Map<Long, Map<String, AuditCheckpointLeaf>> trusted) {
        List<AuditEntryRef> uncovered = new ArrayList<>();
        long readUpTo = scan(fromMs, toMs, page -> {
            Set<String> covered = covered(page, trusted);
            for (AuditEntryRef ref : page) {
                if (!covered.contains(ref.id())) {
                    uncovered.add(ref);
                }
            }
            return uncovered.size() < settings.maxEntries();
        });
        return new Pending(uncovered, readUpTo);
    }

    /**
     * Which of these entries are a leaf that a checkpoint signs.
     * <p>
     * The store can only say which rows list an entry, and those rows are in a
     * database someone may be able to write to. An entry counts as covered only
     * when all of this holds:
     * <ul>
     * <li>the checkpoint row's signature verifies, so the row is a checkpoint;</li>
     * <li>its stored leaves are exactly the ones its signed root commits to: the
     * signed count, at positions 0 to count less one, hashing to the root
     * ({@link #signedLeaves});</li>
     * <li>the leaf recomputes from the entry as it is stored now, or from the
     * entry's erasure marker ({@link #matchLeaf}). The root binds the leaf hash,
     * not the {@code entryId} column next to it, so a leaf row pointed at another
     * entry recomputes to another hash and covers nothing.</li>
     * </ul>
     * A covered entry that was altered after its checkpoint therefore counts as
     * uncovered here. A later run whose look-back reaches it signs it again, as it
     * is now; the earlier checkpoint keeps reporting it as changed
     * ({@code ENTRIES_CHANGED}), so the alteration stays on record.
     *
     * @param trusted
     *            the signed leaves read so far, by checkpoint number; added to
     */
    private Set<String> covered(List<AuditEntryRef> page, Map<Long, Map<String, AuditCheckpointLeaf>> trusted) {
        Set<String> covered = new HashSet<>();
        Map<String, AuditEntryRef> refs = new HashMap<>();
        for (AuditEntryRef ref : page) {
            refs.putIfAbsent(ref.id(), ref);
        }
        // Leaves that did not recompute from the row's current HMAC: an erasure
        // changes it, and only the full row (its marker) tells.
        Map<String, List<AuditCheckpointLeaf>> unmatched = new HashMap<>();
        checkpointStore.coveringCheckpoints(refs.keySet()).forEach((entryId, numbers) -> {
            AuditEntryRef ref = refs.get(entryId);
            if (ref == null) {
                return;
            }
            String current = currentLeafHash(ref);
            for (Long number : numbers) {
                AuditCheckpointLeaf leaf = signedLeaves(number, trusted).get(entryId);
                if (leaf == null) {
                    continue;
                }
                if (leaf.leafHash().equals(current)) {
                    covered.add(entryId);
                    unmatched.remove(entryId);
                    return;
                }
                unmatched.computeIfAbsent(entryId, k -> new ArrayList<>()).add(leaf);
            }
        });
        if (!unmatched.isEmpty()) {
            for (AuditEntry entry : auditStore.getEntriesByIds(new ArrayList<>(unmatched.keySet()))) {
                List<AuditCheckpointLeaf> leaves = unmatched.get(entry.id());
                if (leaves != null && leaves.stream().anyMatch(leaf -> matchLeaf(leaf, entry) == LeafMatch.REDACTED)) {
                    covered.add(entry.id());
                }
            }
        }
        return covered;
    }

    /** The leaf hash of the entry as it is stored now, or null if it has none. */
    private static String currentLeafHash(AuditEntryRef ref) {
        try {
            return AuditCheckpointFormat.leafHash(ref.id(), ref.conversationId(), ref.sequence(), ref.hmac(),
                    AuditCheckpointFormat.signatureDigest(ref.agentSignature()));
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /**
     * The leaves checkpoint {@code number} signs, by entry id, read once per run or
     * verification call: empty when the row is not a checkpoint (no such row, or
     * its signature does not verify), or when its stored leaves are not exactly the
     * ones its signed root commits to. Reads at most the signed leaf count plus
     * one, and only after the signature has authenticated that count.
     */
    private Map<String, AuditCheckpointLeaf> signedLeaves(long number, Map<Long, Map<String, AuditCheckpointLeaf>> trusted) {
        Map<String, AuditCheckpointLeaf> known = trusted.get(number);
        if (known != null) {
            return known;
        }
        Map<String, AuditCheckpointLeaf> leaves = checkpointStore.byNumber(number).map(this::readSignedLeaves).orElse(Map.of());
        trusted.put(number, leaves);
        return leaves;
    }

    /**
     * An access-ordered cache of {@link #SIGNED_LEAVES_HELD} checkpoints' signed
     * leaves.
     */
    private static Map<Long, Map<String, AuditCheckpointLeaf>> signedLeavesCache() {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Map<String, AuditCheckpointLeaf>> eldest) {
                return size() > SIGNED_LEAVES_HELD;
            }
        };
    }

    private Map<String, AuditCheckpointLeaf> readSignedLeaves(AuditCheckpoint checkpoint) {
        if (checkSignature(checkpoint) != null) {
            return Map.of();
        }
        return signedSubset(checkpoint, readLeaves(checkpoint));
    }

    /**
     * The leaves at the positions the checkpoint signs, by entry id, when they are
     * exactly the ones its root commits to; empty otherwise. A row past the signed
     * count is left out here (verification reports it), so it neither covers an
     * entry nor takes coverage away from the signed ones.
     */
    private static Map<String, AuditCheckpointLeaf> signedSubset(AuditCheckpoint checkpoint, List<AuditCheckpointLeaf> leaves) {
        List<AuditCheckpointLeaf> signed = leaves.size() > checkpoint.leafCount() ? leaves.subList(0, (int) checkpoint.leafCount()) : leaves;
        return checkRoot(checkpoint, signed) == null ? byEntry(signed) : Map.of();
    }

    private static Map<String, AuditCheckpointLeaf> byEntry(List<AuditCheckpointLeaf> leaves) {
        Map<String, AuditCheckpointLeaf> byEntry = new HashMap<>(leaves.size() * 2);
        for (AuditCheckpointLeaf leaf : leaves) {
            byEntry.putIfAbsent(leaf.entryId(), leaf);
        }
        return byEntry;
    }

    /** Receives one page of whole timestamp groups; false stops the scan. */
    interface PageConsumer {
        boolean accept(List<AuditEntryRef> page);
    }

    /**
     * Walks the ledger entries with a timestamp in {@code [fromMs, toMs)} in leaf
     * order, never handing a millisecond over in two pieces.
     * <p>
     * The store pages by timestamp only, so a full page may end in the middle of
     * the entries of one millisecond. Those are held back and read again at the
     * start of the next page; a millisecond with more entries than a page is read
     * with a larger page.
     *
     * @return the time up to which everything was handed over: {@code toMs}, or the
     *         start of the first millisecond not handed over when the consumer
     *         stopped
     */
    long scan(long fromMs, long toMs, PageConsumer consumer) {
        long cursor = fromMs;
        int limit = PAGE;
        while (cursor < toMs) {
            // At the cap, ask for one row more: a group of exactly MAX_PAGE rows fills the
            // page but is complete, and only a MAX_PAGE + 1st row proves it is too large.
            int queryLimit = limit >= MAX_PAGE ? MAX_PAGE + 1 : limit;
            List<AuditEntryRef> page = auditStore.getEntryRefsByTimeRange(Instant.ofEpochMilli(cursor), Instant.ofEpochMilli(toMs), queryLimit);
            if (page.isEmpty()) {
                return toMs;
            }
            boolean full = page.size() >= queryLimit;
            long next = toMs;
            List<AuditEntryRef> whole = page;
            if (full) {
                long lastMs = page.stream().mapToLong(ref -> ref.timestamp().toEpochMilli()).max().orElseThrow();
                whole = page.stream().filter(ref -> ref.timestamp().toEpochMilli() < lastMs).toList();
                next = lastMs;
                if (whole.isEmpty()) {
                    if (limit >= MAX_PAGE) {
                        throw new IllegalStateException("More than " + MAX_PAGE + " audit entries share the timestamp "
                                + Instant.ofEpochMilli(lastMs) + "; they cannot be checkpointed");
                    }
                    limit = Math.min(MAX_PAGE, limit * 4);
                    continue;
                }
            }
            List<AuditEntryRef> ordered = new ArrayList<>(whole);
            ordered.sort(LEAF_ORDER);
            if (!consumer.accept(ordered)) {
                return next;
            }
            cursor = next;
            limit = PAGE;
        }
        return toMs;
    }

    /**
     * Builds, signs and stores the checkpoint after {@code previous}.
     *
     * @return the stored checkpoint, or null when another writer's checkpoint has
     *         that number
     */
    private AuditCheckpoint sign(Optional<AuditCheckpoint> previous, long from, long to, List<AuditEntryRef> refs) {
        CheckpointKey key = signingKey();
        String id = UUID.randomUUID().toString();
        List<AuditCheckpointLeaf> leaves = new ArrayList<>(refs.size());
        List<String> hashes = new ArrayList<>(refs.size());
        for (AuditEntryRef ref : refs) {
            String signatureDigest = AuditCheckpointFormat.signatureDigest(ref.agentSignature());
            String hash = AuditCheckpointFormat.leafHash(ref.id(), ref.conversationId(), ref.sequence(), ref.hmac(), signatureDigest);
            leaves.add(new AuditCheckpointLeaf(id, leaves.size(), ref.id(), hash, signatureDigest));
            hashes.add(hash);
        }
        long number = previous.map(p -> p.number() + 1).orElse(0L);
        String previousHash = previous.map(AuditCheckpointFormat::statementHash).orElse(AuditCheckpointFormat.GENESIS_PREVIOUS);
        AuditCheckpoint unsigned = new AuditCheckpoint(id, number, previousHash, from, to, leaves.size(), AuditCheckpointFormat.merkleRoot(hashes),
                clock.millis(), key.version(), key.keyId(), AuditCheckpointFormat.ALGORITHM, null, AuditCheckpointFormat.VERSION);
        AuditCheckpoint checkpoint = unsigned.withSignature(keys.sign(key, AuditCheckpointFormat.statement(unsigned)));

        try {
            checkpointStore.insertLeaves(leaves);
        } catch (RuntimeException e) {
            // Nothing was committed, so whatever part of the leaves was stored is no
            // checkpoint's.
            discardAttempt(id);
            throw e;
        }
        // A commit that throws is not a commit that failed: the insert may have landed
        // and only its acknowledgement been lost. The leaves are removed on a definite
        // "no" alone. Otherwise they stay: if the checkpoint is there they are its
        // leaves, and if it is not they belong to no checkpoint and cover nothing.
        if (!checkpointStore.commit(checkpoint)) {
            discardAttempt(id);
            LOGGER.infof("Audit checkpoint %d was written by another node first; this node's attempt is discarded", number);
            return null;
        }
        LOGGER.infof("Audit checkpoint %d signed: %d entr(y/ies), root %s, key version %d", number, leaves.size(), checkpoint.merkleRoot(),
                key.version());
        return checkpoint;
    }

    /**
     * The key new checkpoints are signed with, created if the configured version
     * has never been used.
     * <p>
     * A version that already signed a checkpoint is never created again. If the
     * vault no longer holds it (restored from a backup taken before the key was
     * made, say), a fresh pair under the same version number would sign checkpoints
     * the pinned public key does not verify, and every earlier checkpoint of that
     * version would stop verifying here. The run fails instead, and says what to
     * do.
     *
     * @throws CheckpointKeyException
     *             if the vault is unavailable, or holds no key, or another key, for
     *             a version that has signed checkpoints
     */
    CheckpointKey signingKey() {
        return heldKeyOrRefuse().orElseGet(() -> keys.signingKey(settings.keyVersion()));
    }

    /**
     * The public half of {@link #signingKey()}, created like it if the configured
     * version has never been used.
     *
     * @throws CheckpointKeyException
     *             as {@link #signingKey()} does
     */
    public PublicCheckpointKey signingPublicKey() {
        return signingKey().publicView();
    }

    /**
     * The key of the configured version if the vault holds it, after refusing the
     * case described on {@link #signingKey()}. Creates nothing.
     */
    private Optional<CheckpointKey> heldKeyOrRefuse() {
        int version = settings.keyVersion();
        // The live record, not the cache: see AuditCheckpointKeys#liveKey.
        Optional<CheckpointKey> held = keys.liveKey(version);
        Optional<AuditCheckpoint> signed = checkpointStore.anySignedWithKeyVersion(version);
        if (signed.isPresent() && (held.isEmpty() || !held.get().keyId().equals(signed.get().keyId()))) {
            throw new CheckpointKeyException("Checkpoint " + signed.get().number() + " was signed with key version " + version + " (key id "
                    + signed.get().keyId() + "), and the vault " + (held.isEmpty() ? "holds no key of that version" : "holds another key under it")
                    + ". No new key is created under a version that has signed checkpoints. Restore the vault's system values: the head "
                    + "checkpoint can only be extended while its own key is held, so another key version does not recover this. A new "
                    + "key version (eddi.audit.checkpoints.key-version, with its public key pinned) is for rotation while the old key is intact.",
                    null);
        }
        return held;
    }

    private void discardAttempt(String checkpointId) {
        try {
            checkpointStore.deleteLeaves(checkpointId);
        } catch (RuntimeException e) {
            // Harmless to leave: leaves of an attempt that never committed cover nothing.
            LOGGER.debugf("Could not remove the leaves of checkpoint attempt %s: %s", checkpointId, e.getMessage());
        }
    }

    // === Verification ===

    /**
     * Re-checks checkpoints against the ledger: the signature, the chain, the root
     * over the stored leaves, every covered entry, and the entries of each window
     * that no checkpoint covers.
     *
     * @param fromNumber
     *            first checkpoint to verify
     * @param limit
     *            how many checkpoints to verify
     */
    public AuditCheckpointVerification verify(long fromNumber, int limit) {
        long from = Math.max(0, fromNumber);
        List<AuditCheckpoint> range = checkpointStore.range(from, limit);
        List<Result> results = new ArrayList<>(range.size());
        AuditCheckpoint predecessor = null;
        long uncovered = 0;
        long leaves = 0;
        boolean truncated = false;
        long strayCheckpointRows = checkpointStore.countOutsideChain();
        Map<Long, Map<String, AuditCheckpointLeaf>> trusted = signedLeavesCache();
        boolean allValid = strayCheckpointRows == 0;
        for (AuditCheckpoint checkpoint : range) {
            // Verifying loads every covered entry. One checkpoint is always verified,
            // whatever its size; after that the call stops at its budget.
            // The signature is checked once and its verdict reused. Only an authenticated
            // count is charged: a forged one is never read (see verifyOne), and a negative
            // one must not credit the page.
            Verdict signature = checkSignature(checkpoint);
            long cost = signature == null ? Math.max(0L, checkpoint.leafCount()) : 0L;
            if (!results.isEmpty() && leaves + cost > verifyLeafBudget) {
                truncated = true;
                break;
            }
            leaves += cost;
            if (predecessor == null || predecessor.number() != checkpoint.number() - 1) {
                predecessor = checkpoint.number() == 0 ? null : checkpointStore.byNumber(checkpoint.number() - 1).orElse(null);
            }
            Result result = verifyOne(checkpoint, predecessor, trusted, signature);
            results.add(result);
            uncovered += result.uncoveredEntries();
            allValid &= result.status() == Status.VALID;
            predecessor = checkpoint;
        }
        Long nextFrom = null;
        if (!results.isEmpty()) {
            long last = results.getLast().number();
            long after = last == Long.MAX_VALUE ? last : last + 1;
            if (last != Long.MAX_VALUE && (truncated || checkpointStore.latest().map(AuditCheckpoint::number).orElse(-1L) >= after)) {
                nextFrom = after;
            }
        }
        return new AuditCheckpointVerification(clock.millis(), checkpointStore.count(), from, results.size(), allValid, uncovered,
                strayCheckpointRows, truncated, nextFrom, results);
    }

    private Result verifyOne(AuditCheckpoint checkpoint, AuditCheckpoint predecessor, Map<Long, Map<String, AuditCheckpointLeaf>> trusted,
                             Verdict signature) {
        EntryCheck entries = new EntryCheck();
        Status status = Status.VALID;
        String detail = null;

        if (signature != null) {
            status = signature.status();
            detail = signature.detail();
        }
        if (status == Status.VALID) {
            detail = checkChain(checkpoint, predecessor);
            if (detail != null) {
                status = Status.CHAIN_BROKEN;
            }
        }
        // The leaves are checked against the root whatever the verdict of the chain
        // so far: they decide whether the entries can be checked at all. Not when the
        // signature failed: then the leaf count is not authenticated, and reading as
        // many leaves as a forged row claims would be work its author chose.
        List<AuditCheckpointLeaf> leaves = signature == null ? readLeaves(checkpoint) : List.of();
        // Entries are checked on the signed prefix, so a stray row after it does not
        // hide
        // a missing or changed entry among the signed leaves; the stray row is reported
        // as a root problem of its own.
        List<AuditCheckpointLeaf> signedPrefix = signature == null && leaves.size() > checkpoint.leafCount() && checkpoint.leafCount() >= 0
                ? leaves.subList(0, (int) checkpoint.leafCount())
                : leaves;
        String rootProblem = signature == null ? checkRoot(checkpoint, signedPrefix) : null;
        if (signature == null && rootProblem == null) {
            rootProblem = checkRoot(checkpoint, leaves);
        }
        // What this checkpoint covers, for the window scans of this call: its signed
        // leaves when the stored ones are exactly those, nothing otherwise.
        trusted.put(checkpoint.number(), signature == null ? signedSubset(checkpoint, leaves) : Map.of());
        if (signature == null && checkRoot(checkpoint, signedPrefix) == null) {
            checkEntries(signedPrefix, entries);
            // The signed leaves are all there. A leaf row beside them, at a position the
            // checkpoint does not sign, is bound by nothing and was not written by EDDI.
            long stray = checkpointStore.strayLeafCount(checkpoint.id(), checkpoint.leafCount());
            if (rootProblem == null && stray > 0) {
                rootProblem = stray + " leaf row(s) are stored at positions the checkpoint does not sign";
            }
        }
        if (status == Status.VALID) {
            if (rootProblem != null) {
                status = Status.ROOT_MISMATCH;
                detail = rootProblem;
            } else if (entries.missing > 0 || entries.changed > 0) {
                status = Status.ENTRIES_CHANGED;
                detail = entries.missing + " covered entr(y/ies) missing from the ledger, " + entries.changed + " changed";
            } else if (entries.ledgerFailed > 0) {
                status = Status.LEDGER_CHECK_FAILED;
                detail = entries.ledgerFailed + " covered entr(y/ies) match their leaf but fail the ledger's own check";
            }
        }
        // The window is only a window if the checkpoint is one. A row with no valid
        // signature may claim any range, and a claim of "everything" must not make this
        // call read the whole ledger.
        if (signature == null) {
            countUncovered(checkpoint, entries, trusted);
        }
        return new Result(checkpoint.number(), status, detail, checkpoint.createdAt(), checkpoint.leafCount(), entries.intact, entries.redacted,
                entries.missing, entries.changed, entries.uncovered, entries.ledgerFailed, entries.ledgerIntegrity, entries.missingIds,
                entries.changedIds, entries.uncoveredIds, entries.ledgerFailedIds);
    }

    private record Verdict(Status status, String detail) {
    }

    /** Null when the signature verifies; otherwise what is wrong. */
    private Verdict checkSignature(AuditCheckpoint checkpoint) {
        return checkSignature(checkpoint, false);
    }

    private Verdict checkSignature(AuditCheckpoint checkpoint, boolean live) {
        if (!AuditCheckpointFormat.VERSION.equals(checkpoint.format())) {
            return new Verdict(Status.SIGNATURE_INVALID, "Unknown checkpoint format '" + checkpoint.format() + "'");
        }
        byte[] statement;
        try {
            statement = AuditCheckpointFormat.statement(checkpoint);
        } catch (IllegalArgumentException e) {
            return new Verdict(Status.SIGNATURE_INVALID, e.getMessage());
        }
        Optional<CheckpointKey> key;
        try {
            key = live ? keys.liveKey(checkpoint.keyVersion()) : keys.existingKey(checkpoint.keyVersion());
        } catch (CheckpointKeyException e) {
            return new Verdict(Status.KEY_UNAVAILABLE, e.getMessage());
        }
        if (key.isEmpty()) {
            return new Verdict(Status.KEY_UNAVAILABLE, "The vault holds no checkpoint key version " + checkpoint.keyVersion());
        }
        if (!key.get().keyId().equals(checkpoint.keyId())) {
            return new Verdict(Status.SIGNATURE_INVALID, "The checkpoint names key id " + checkpoint.keyId() + ", but key version "
                    + checkpoint.keyVersion() + " of this deployment is " + key.get().keyId());
        }
        if (!AuditCheckpointKeys.verify(key.get().publicKey(), statement, checkpoint.signature())) {
            return new Verdict(Status.SIGNATURE_INVALID, "The signature does not verify under checkpoint key version " + checkpoint.keyVersion());
        }
        return null;
    }

    /** Null when the checkpoint continues its predecessor. */
    private static String checkChain(AuditCheckpoint checkpoint, AuditCheckpoint predecessor) {
        if (checkpoint.toExclusive() < checkpoint.fromInclusive()) {
            return "The window ends before it starts";
        }
        if (checkpoint.number() == 0) {
            if (!AuditCheckpointFormat.GENESIS_PREVIOUS.equals(checkpoint.previousHash()) || checkpoint.fromInclusive() != 0) {
                return "Checkpoint 0 must start the chain: previous all zeros, window from 0";
            }
            return null;
        }
        if (predecessor == null) {
            return "Checkpoint " + (checkpoint.number() - 1) + " is missing";
        }
        String expected;
        try {
            expected = AuditCheckpointFormat.statementHash(predecessor);
        } catch (IllegalArgumentException e) {
            return "Checkpoint " + predecessor.number() + " is malformed: " + e.getMessage();
        }
        if (!expected.equals(checkpoint.previousHash())) {
            return "previous does not match the statement of checkpoint " + predecessor.number();
        }
        if (checkpoint.fromInclusive() != predecessor.toExclusive()) {
            return "The window does not start where checkpoint " + predecessor.number() + " ended";
        }
        return null;
    }

    private List<AuditCheckpointLeaf> readLeaves(AuditCheckpoint checkpoint) {
        List<AuditCheckpointLeaf> leaves = new ArrayList<>();
        // One more than signed is enough to see that there are too many.
        int wanted = (int) Math.min(checkpoint.leafCount() + 1L, Integer.MAX_VALUE);
        while (leaves.size() < wanted) {
            List<AuditCheckpointLeaf> page = checkpointStore.leaves(checkpoint.id(), leaves.size(), PAGE);
            leaves.addAll(page);
            if (page.size() < PAGE) {
                break;
            }
        }
        return leaves;
    }

    /** Null when the stored leaves are the ones the checkpoint signs. */
    private static String checkRoot(AuditCheckpoint checkpoint, List<AuditCheckpointLeaf> leaves) {
        if (leaves.size() != checkpoint.leafCount()) {
            return "The checkpoint signs " + checkpoint.leafCount() + " leaves, the store holds " + (leaves.size() > checkpoint.leafCount()
                    ? "more"
                    : String.valueOf(leaves.size()));
        }
        List<String> hashes = new ArrayList<>(leaves.size());
        for (int i = 0; i < leaves.size(); i++) {
            if (leaves.get(i).index() != i) {
                return "Leaf " + i + " is missing";
            }
            String leafHash = leaves.get(i).leafHash();
            if (leafHash == null) {
                return "A stored leaf hash is missing";
            }
            hashes.add(leafHash);
        }
        String root;
        try {
            root = AuditCheckpointFormat.merkleRoot(hashes);
        } catch (IllegalArgumentException e) {
            return "A stored leaf hash is malformed";
        }
        return root.equals(checkpoint.merkleRoot()) ? null : "The stored leaves do not hash to the signed root";
    }

    /** Running totals of one checkpoint's entry checks. */
    private static final class EntryCheck {
        long intact;
        long redacted;
        long missing;
        long changed;
        long uncovered;
        long ledgerFailed;
        final List<String> ledgerFailedIds = new ArrayList<>();
        final Map<String, Long> ledgerIntegrity = new TreeMap<>();
        final List<String> missingIds = new ArrayList<>();
        final List<String> changedIds = new ArrayList<>();
        final List<String> uncoveredIds = new ArrayList<>();

        static void sample(List<String> ids, String id) {
            if (ids.size() < Result.SAMPLE) {
                ids.add(id);
            }
        }
    }

    private void checkEntries(List<AuditCheckpointLeaf> leaves, EntryCheck check) {
        boolean checkLedgerIntegrity = ledger != null && ledger.isSigningEnabled();
        AuditRecoveryBudget budget = checkLedgerIntegrity ? ledger.newRecoveryBudget() : null;
        for (int start = 0; start < leaves.size(); start += VERIFY_BATCH) {
            List<AuditCheckpointLeaf> batch = leaves.subList(start, Math.min(leaves.size(), start + VERIFY_BATCH));
            Map<String, AuditEntry> stored = new HashMap<>();
            for (AuditEntry entry : auditStore.getEntriesByIds(batch.stream().map(AuditCheckpointLeaf::entryId).toList())) {
                stored.put(entry.id(), entry);
            }
            for (AuditCheckpointLeaf leaf : batch) {
                AuditEntry entry = stored.get(leaf.entryId());
                if (entry == null) {
                    check.missing++;
                    EntryCheck.sample(check.missingIds, leaf.entryId());
                    continue;
                }
                LeafMatch match = matchLeaf(leaf, entry);
                switch (match) {
                    case INTACT -> check.intact++;
                    case REDACTED -> check.redacted++;
                    case CHANGED -> {
                        check.changed++;
                        EntryCheck.sample(check.changedIds, leaf.entryId());
                    }
                }
                if (checkLedgerIntegrity) {
                    AuditVerificationStatus verdict = ledger.verifyEntry(entry, budget);
                    check.ledgerIntegrity.merge(verdict.name(), 1L, Long::sum);
                    // A changed row is reported as changed. One that still matches its leaf
                    // and fails here is the case the leaf cannot see: the leaf binds the
                    // HMAC, and only the ledger's key binds the HMAC to the content.
                    // A redaction names the HMAC the row had, and a real erasure reseals the
                    // row with a new one: an erasure-shaped row with no HMAC of its own is a
                    // rewritten row, not an unsigned one (unless it was unsigned when it was
                    // covered).
                    String original = match == LeafMatch.REDACTED ? originalHmacOf(entry) : null;
                    boolean forgedErasure = verdict == AuditVerificationStatus.UNSIGNED && original != null && !original.isBlank();
                    if (match != LeafMatch.CHANGED && (forgedErasure || LEDGER_FAILURES.contains(verdict))) {
                        check.ledgerFailed++;
                        EntryCheck.sample(check.ledgerFailedIds, leaf.entryId());
                    }
                }
            }
        }
    }

    enum LeafMatch {
        INTACT, REDACTED, CHANGED
    }

    /**
     * Compares a stored entry with the leaf that covers it.
     * <p>
     * An erasure is the one change a covered entry may undergo: it replaces the
     * content with a marker, signs the redacted row afresh and so changes the HMAC
     * and the agent signature. The marker names the HMAC the row had before, and
     * the leaf record kept the digest of the signature it had; together they give
     * the leaf back. A row that claims to be redacted but whose marker does not
     * lead back to the leaf is {@code CHANGED}, like any other row that does not
     * match.
     */
    static LeafMatch matchLeaf(AuditCheckpointLeaf leaf, AuditEntry entry) {
        String current = AuditCheckpointFormat.leafHash(entry.id(), entry.conversationId(), entry.sequence(), entry.hmac(),
                AuditCheckpointFormat.signatureDigest(entry.agentSignature()));
        if (current.equals(leaf.leafHash())) {
            return LeafMatch.INTACT;
        }
        String originalHmac = hasErasureShape(entry) ? originalHmacOf(entry) : null;
        if (originalHmac != null) {
            try {
                String original = AuditCheckpointFormat.leafHash(entry.id(), entry.conversationId(), entry.sequence(), originalHmac,
                        leaf.signatureDigest());
                if (original.equals(leaf.leafHash())) {
                    return LeafMatch.REDACTED;
                }
            } catch (IllegalArgumentException malformedDigest) {
                return LeafMatch.CHANGED;
            }
        }
        return LeafMatch.CHANGED;
    }

    /**
     * Whether the row looks exactly as an erasure leaves it: the marker is all
     * there is in {@code input}, and {@code output}, {@code llmDetail} and
     * {@code toolCalls} are gone ({@code withPayload(marker, null, null, null)} in
     * {@code AuditLedgerService}). A row that carries a marker next to content of
     * its own was not redacted, whatever the marker says, and is reported as
     * changed: otherwise someone holding the ledger's HMAC key could replace an
     * entry's content, add a marker and re-sign, and the checkpoint would call it a
     * redaction.
     */
    private static boolean hasErasureShape(AuditEntry entry) {
        return entry.input() != null && entry.input().size() == 1 && entry.input().containsKey(AuditLedgerService.REDACTION_MARKER_KEY)
                && isEmpty(entry.output()) && isEmpty(entry.llmDetail()) && isEmpty(entry.toolCalls());
    }

    private static boolean isEmpty(Map<String, Object> map) {
        return map == null || map.isEmpty();
    }

    /** The HMAC a redacted entry's marker says the row carried before, or null. */
    private static String originalHmacOf(AuditEntry entry) {
        return entry.input() != null && entry.input().get(AuditLedgerService.REDACTION_MARKER_KEY) instanceof Map<?, ?> marker
                && marker.get("originalHmac") instanceof String original ? original : null;
    }

    private void countUncovered(AuditCheckpoint checkpoint, EntryCheck check, Map<Long, Map<String, AuditCheckpointLeaf>> trusted) {
        if (checkpoint.toExclusive() <= checkpoint.fromInclusive()) {
            return;
        }
        // An entry this checkpoint signs a leaf for is already counted as intact,
        // redacted or changed above; one that was altered since no longer matches any
        // leaf, but it is not an entry nobody covered.
        Map<String, AuditCheckpointLeaf> own = trusted.getOrDefault(checkpoint.number(), Map.of());
        scan(checkpoint.fromInclusive(), checkpoint.toExclusive(), page -> {
            Set<String> covered = covered(page, trusted);
            for (AuditEntryRef ref : page) {
                if (!covered.contains(ref.id()) && !own.containsKey(ref.id())) {
                    check.uncovered++;
                    EntryCheck.sample(check.uncoveredIds, ref.id());
                }
            }
            return true;
        });
    }
}
