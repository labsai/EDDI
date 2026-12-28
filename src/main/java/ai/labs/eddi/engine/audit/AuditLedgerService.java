/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.cluster.KvKeys;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.interceptor.Interceptor;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.time.Duration;
import java.time.Instant;
import com.fasterxml.jackson.core.type.TypeReference;
import ai.labs.eddi.utils.LogSanitizer;
import java.util.Map;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Async batch writer for the immutable audit ledger.
 * <p>
 * Follows the same pattern as
 * {@link ai.labs.eddi.engine.runtime.BoundedLogStore}: capture into a bounded
 * {@link ConcurrentLinkedQueue}, with a {@link ScheduledExecutorService}
 * flushing entries to {@link IAuditStore} at a configurable interval.
 * <p>
 * <strong>{@link #submit} is not free, and it is not I/O-free either.</strong>
 * Before an entry is queued the caller's thread scrubs it, assigns its chain
 * position, hashes it and signs it — CPU-bound work proportional to the size of
 * the prompts and responses being recorded. On top of that, the <em>first</em>
 * entry of a conversation (and the first after its counter is evicted) still
 * pays one synchronous store read to seed the chain counter — see
 * {@link #seedSequence}. What changed is only <em>where</em> that read happens:
 * it used to run inside {@code ConcurrentHashMap.computeIfAbsent} while holding
 * the sequence read lock, so one slow query stalled every other submitter that
 * hashed to the same bin as well as any eviction waiting for the write lock (a
 * {@code ReentrantReadWriteLock} refuses new readers once a writer has queued).
 * {@link #prewarmSequenceCounter} now resolves the seed before either is taken,
 * so a slow seed costs the calling turn and nothing else. Moving it off the
 * caller thread entirely (assign {@link AuditEntry#UNSEQUENCED} on submit and
 * back-fill on the flush thread before signing) is still open.
 * <p>
 * Before persisting, each entry passes through:
 * <ol>
 * <li>{@link SecretRedactionFilter} — scrubs potential secrets from string
 * values</li>
 * <li>{@link AuditHmac} — computes the HMAC-SHA256 integrity hash with the
 * signing key from {@link AuditKeyring} (none when signing is disabled)</li>
 * <li>{@link AuditAgentSigner} — the agent's own signature over that HMAC, when
 * the agent version that produced the entry signs</li>
 * </ol>
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class AuditLedgerService implements UserErasureParticipant {

    private static final Logger LOGGER = Logger.getLogger(AuditLedgerService.class);
    private static final int MAX_FLUSH_RETRIES = 3;

    /**
     * How many consecutive refusals the per-entry fallback tolerates before it
     * declares the store unavailable and stops calling it for the rest of the
     * batch. See {@link #appendIndividually}.
     * <p>
     * Three, not ten: telling a poison row from a dead store needs <em>one</em>
     * success, not ten failures, and every attempt against an unreachable store
     * costs a full connection-acquisition timeout on the writer thread.
     */
    static final int MAX_CONSECUTIVE_ENTRY_FAILURES = 3;

    /**
     * Wall-clock budget for one per-entry retry pass, on top of
     * {@link #MAX_CONSECUTIVE_ENTRY_FAILURES}.
     * <p>
     * The failure cap alone bounds the number of <em>calls</em>, not the time they
     * take: against a store that is unreachable rather than refusing, each call
     * blocks for the pool's acquisition timeout (Agroal's default is 5s), so even a
     * small cap turns one flush into tens of seconds on the monitor the
     * {@code @PreDestroy} final flush waits on. The budget is checked before every
     * call, so a pass costs at most one in-flight call beyond it.
     */
    static final Duration ENTRY_RETRY_BUDGET = Duration.ofSeconds(2);

    /** Default bound for {@code eddi.audit.max-queue-size}. */
    static final int DEFAULT_MAX_QUEUE_SIZE = 100_000;

    /**
     * Fallback for {@code eddi.audit.flush-interval-seconds} when the configured
     * value is not a usable period. Mirrors the {@code defaultValue} on the config
     * property. An operator setting 0 in the hope of "flush immediately" used to
     * take the whole application down at {@code @PostConstruct} with an
     * {@code IllegalArgumentException("period <= 0")} thrown from inside the
     * executor API — a stack trace that never names the property responsible.
     */
    static final int DEFAULT_FLUSH_INTERVAL_SECONDS = 3;

    /**
     * Threshold at which sequence-counter eviction kicks in. On overflow, counters
     * whose positions are all accounted for are evicted and re-seeded from the
     * store on next use — see {@link #evictSequenceCountersIfFull} for why only
     * those are safe to drop.
     * <p>
     * A threshold, not a hard ceiling: the check in {@link #nextSequence} is not
     * atomic with the insert that follows it, so concurrent submitters can
     * overshoot it slightly. See the comment there for why that is the right trade.
     * <p>
     * Package-visible so the eviction tests can reach the threshold instead of
     * hard-coding a copy of it that would drift.
     */
    static final int MAX_TRACKED_CONVERSATIONS = 50_000;

    /** Re-reads of a pre-warm seed when an eviction pass ran during the read. */
    private static final int MAX_PREWARM_ATTEMPTS = 3;

    /**
     * Cap on how many chain positions are remembered as "consumed but never
     * persisted". Bounded so a permanently broken store cannot turn the attribution
     * table itself into the leak the queue bound was added to prevent. Once the cap
     * is hit the remaining drops go unattributed and the verifier falls back to
     * reporting them as {@code BROKEN} — the conservative verdict.
     */
    static final int MAX_TRACKED_UNDELIVERED = 10_000;

    /**
     * Cap on entries the store refused on their own content whose dead-letter
     * record neither sink accepted yet. They are held, not dropped, and offered to
     * the sink again on every flush; bounded for the same reason as
     * {@link #MAX_TRACKED_UNDELIVERED}.
     */
    static final int MAX_PENDING_DEAD_LETTERS = 1_000;

    private final IAuditStore auditStore;

    /**
     * Whether verification reconstructs the timestamp precision pre-v4 rows lost in
     * storage. On by default: without it every entry written before the v4
     * canonical form reports INVALID, which is what made the ledger's
     * tamper-evidence emit no usable signal at all. Set
     * {@code eddi.audit.verify.recover-legacy=false} to hold legacy rows to their
     * literal stored form.
     */
    private final boolean recoverLegacyTimestamps;

    /**
     * How many legacy rows one sweep may search before it stops trying. A search is
     * only spent on a row whose direct check already failed, so a healthy ledger
     * never touches this; a ledger verified with the wrong key would otherwise
     * spend one on every row. 500 bounds the worst case at a second or two of HMAC
     * work per request.
     */
    private final int recoverLegacyMaxRows;
    private final boolean enabled;
    private final int flushIntervalSeconds;
    private final Optional<String> masterKeyConfig;
    private final Counter droppedCounter;
    /**
     * Conversations observed with chain positions this node did not allocate — see
     * {@link #detectForeignSequenceAllocation}. Non-zero means the deployment is
     * running multiple replicas without conversation affinity, and
     * {@code /auditstore/verify} will grade the affected conversations
     * {@code BROKEN}.
     */
    private final Counter sequenceCollisionCounter;
    /**
     * Cluster mode: shared chain positions, the shared dead-letter sink and the
     * erasure broadcast; inert (or null, in tests) on a single node. Replaces an
     * {@code Instance<Connection>} that nothing ever produced — a NATS connection
     * bean added later would otherwise have silently switched the dead-letter path.
     */
    private final IAuditClusterSupport clusterSupport;
    private final String deadLetterPath;
    private final boolean agentSigningEnabled;
    private final String defaultTenantId;
    private final AuditAgentSigner agentSigner;
    private final ObjectMapper objectMapper;

    /** Target shape for {@link #normalizePayloadsForStorage}. */
    private static final TypeReference<Map<String, Object>> MAP_OF_OBJECT = new TypeReference<>() {
    };
    private final int maxQueueSize;

    /**
     * The signing and verification keys. Null until {@link #init()} when the
     * service was built outside CDI, which derives one from the master key exactly
     * as this service always did.
     */
    private AuditKeyring keyring;
    // package-private: the eviction ordering test moves an entry the way a flush
    // does
    final ConcurrentLinkedQueue<AuditEntry> queue = new ConcurrentLinkedQueue<>();
    /**
     * Tracks {@link #queue}'s length. {@link ConcurrentLinkedQueue#size()} is an
     * O(n) traversal, so it cannot be consulted on every submit to enforce the
     * bound.
     */
    private final AtomicInteger queueSize = new AtomicInteger(0);
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);

    /**
     * Refused entries whose dead-letter record no sink has accepted yet. Only
     * touched under the {@link #flush()} monitor.
     */
    private final List<RejectedEntry> pendingDeadLetters = new ArrayList<>();
    private final ConcurrentHashMap<String, AtomicLong> conversationSequences = new ConcurrentHashMap<>();

    /**
     * Bumped (under the write lock) before every eviction pass that may drop
     * counters. {@link #prewarmSequenceCounter} reads the store outside the lock,
     * so a seed read before an eviction may be stale by the time it is installed:
     * another submitter can have installed the counter, handed out and flushed
     * position 0, and had the idle counter evicted in between. A seed is installed
     * only if this value is unchanged since before the read.
     */
    private final AtomicLong evictionEpoch = new AtomicLong();
    /**
     * Chain positions that were handed out but never reached the store, keyed by
     * conversation. See {@link #undeliveredSequences(String)}.
     */
    private final ConcurrentHashMap<String, Set<Long>> undelivered = new ConcurrentHashMap<>();
    private final AtomicInteger undeliveredTracked = new AtomicInteger(0);
    /**
     * Serialises sequence-table eviction against sequence assignment. Submitters
     * take the read lock (shared, so they never contend with one another) for the
     * whole span between consuming a chain position and making the entry visible in
     * {@link #queue}; {@link #evictSequenceCountersIfFull} takes the write lock.
     * Without it, eviction could drop a counter in that window and the next entry
     * would re-seed from a store that has not yet seen the outstanding one.
     */
    private final ReentrantReadWriteLock sequenceLock = new ReentrantReadWriteLock();
    /**
     * The batch {@link #flush()} has polled off the queue but not yet persisted.
     * Those entries own chain positions that are in neither the queue nor the
     * store, so eviction has to treat their conversations as live.
     */
    // package-private: see queue
    volatile List<AuditEntry> inFlightBatch = List.of();

    /** Test seam: runs once between the first and second eviction scan. */
    volatile Runnable evictionScanHook;

    boolean tracksSequenceFor(String conversationId) {
        return conversationSequences.containsKey(conversationId);
    }
    /**
     * Bumped once per completed {@link #flush()}. The only event that can change
     * whether a counter is evictable, so it is what
     * {@link #evictSequenceCountersIfFull} uses to decide a rescan is worthwhile.
     */
    private final AtomicLong flushGeneration = new AtomicLong();
    /**
     * The {@link #flushGeneration} at which an eviction scan last found nothing to
     * evict. Equal values mean "already tried, nothing has moved since".
     */
    private final AtomicLong evictionBarrier = new AtomicLong(-1L);
    /**
     * Counts scans that evicted nothing — see {@link #getFutileEvictionScans()}.
     */
    private final AtomicLong futileEvictionScans = new AtomicLong();
    /**
     * Set by {@link #shutdown()} before the final flush. A failure after this point
     * has no later attempt, so {@link #flush()} dead-letters instead of re-queuing.
     */
    private volatile boolean shuttingDown = false;
    private ScheduledExecutorService flushExecutor;

    @Inject
    public AuditLedgerService(IAuditStore auditStore, @ConfigProperty(name = "eddi.audit.enabled", defaultValue = "true") boolean enabled,
            @ConfigProperty(name = "eddi.audit.flush-interval-seconds", defaultValue = "3") int flushIntervalSeconds,
            @ConfigProperty(name = "eddi.vault.master-key") Optional<String> masterKeyConfig,
            @ConfigProperty(name = "eddi.audit.dead-letter-path", defaultValue = "/opt/eddi/data/eddi-audit-deadletter.jsonl") String deadLetterPath,
            @ConfigProperty(name = "eddi.audit.agent-signing-enabled", defaultValue = "true") boolean agentSigningEnabled,
            @ConfigProperty(name = "eddi.tenant.default-id", defaultValue = "default") String defaultTenantId,
            @ConfigProperty(name = "eddi.audit.max-queue-size", defaultValue = "100000") int maxQueueSize,
            @ConfigProperty(name = "eddi.audit.verify.recover-legacy", defaultValue = "true") boolean recoverLegacyTimestamps,
            @ConfigProperty(name = "eddi.audit.verify.recover-legacy-max-rows", defaultValue = "500") int recoverLegacyMaxRows,
            @ConfigProperty(name = "eddi.audit.erasure-mode", defaultValue = ERASURE_MODE_REDACT) String erasureMode,
            MeterRegistry meterRegistry, IAuditClusterSupport clusterSupport,
            AuditAgentSigner agentSigner, ObjectMapper objectMapper, AuditKeyring keyring) {
        this(auditStore, enabled, flushIntervalSeconds, masterKeyConfig, deadLetterPath, agentSigningEnabled, defaultTenantId, maxQueueSize,
                recoverLegacyTimestamps, recoverLegacyMaxRows, meterRegistry, clusterSupport, agentSigner, objectMapper);
        this.keyring = keyring;
        setErasureMode(erasureMode);
    }

    /**
     * Without a keyring: {@link #init()} derives one from {@code masterKeyConfig},
     * with no independent key, no retired keys and no vault pin.
     */
    public AuditLedgerService(IAuditStore auditStore, boolean enabled,
            int flushIntervalSeconds,
            Optional<String> masterKeyConfig,
            String deadLetterPath,
            boolean agentSigningEnabled,
            String defaultTenantId,
            int maxQueueSize,
            boolean recoverLegacyTimestamps,
            int recoverLegacyMaxRows,
            MeterRegistry meterRegistry, IAuditClusterSupport clusterSupport,
            AuditAgentSigner agentSigner, ObjectMapper objectMapper) {
        this.recoverLegacyTimestamps = recoverLegacyTimestamps;
        this.recoverLegacyMaxRows = recoverLegacyMaxRows;
        this.auditStore = auditStore;
        this.enabled = enabled;
        if (flushIntervalSeconds > 0) {
            this.flushIntervalSeconds = flushIntervalSeconds;
        } else {
            this.flushIntervalSeconds = DEFAULT_FLUSH_INTERVAL_SECONDS;
            LOGGER.warnv("eddi.audit.flush-interval-seconds must be a positive number of seconds; {0} is not a period. "
                    + "Falling back to the default of {1}s.", flushIntervalSeconds, DEFAULT_FLUSH_INTERVAL_SECONDS);
        }
        this.masterKeyConfig = masterKeyConfig;
        this.deadLetterPath = deadLetterPath;
        this.agentSigningEnabled = agentSigningEnabled;
        this.defaultTenantId = defaultTenantId;
        this.maxQueueSize = maxQueueSize > 0 ? maxQueueSize : DEFAULT_MAX_QUEUE_SIZE;
        this.droppedCounter = meterRegistry.counter("eddi_audit_entries_dropped_total");
        this.sequenceCollisionCounter = meterRegistry.counter("eddi_audit_sequence_collisions_total");
        // The drop counter only moves once the queue is already full. Depth against
        // capacity is the warning that comes before it: a store that has stopped
        // keeping up shows here minutes before the first entry is lost.
        meterRegistry.gauge("eddi_audit_queue_depth", queueSize, AtomicInteger::get);
        // A supplier, not gauge(name, Integer): that overload holds the boxed value
        // weakly, and an Integer above the box cache is collected and reads NaN.
        final int capacity = this.maxQueueSize;
        Gauge.builder("eddi_audit_queue_capacity", () -> capacity).register(meterRegistry);
        this.clusterSupport = clusterSupport;
        this.agentSigner = agentSigner;
        this.objectMapper = objectMapper;
    }

    /**
     * Factory method for unit testing — creates a service without CDI. Call
     * {@link #init()} after construction.
     */
    static AuditLedgerService createForTesting(IAuditStore auditStore, boolean enabled, int flushIntervalSeconds, String masterKeyConfig,
                                               MeterRegistry meterRegistry) {
        return createForTesting(auditStore, enabled, flushIntervalSeconds, masterKeyConfig, meterRegistry, DEFAULT_MAX_QUEUE_SIZE);
    }

    /**
     * Factory method for unit testing with an explicit queue bound.
     */
    static AuditLedgerService createForTesting(IAuditStore auditStore, boolean enabled, int flushIntervalSeconds, String masterKeyConfig,
                                               MeterRegistry meterRegistry, int maxQueueSize) {
        return createForTesting(auditStore, enabled, flushIntervalSeconds, masterKeyConfig, meterRegistry, maxQueueSize,
                defaultTestDeadLetterPath());
    }

    /**
     * As above, with the dead-letter sink chosen by the caller — for a test that
     * wants to read the file back, and so has to own where it lives.
     */
    static AuditLedgerService createForTesting(IAuditStore auditStore, boolean enabled, int flushIntervalSeconds, String masterKeyConfig,
                                               MeterRegistry meterRegistry, int maxQueueSize, String deadLetterPath) {
        return new AuditLedgerService(auditStore, enabled, flushIntervalSeconds, Optional.ofNullable(masterKeyConfig), deadLetterPath,
                false, "default", maxQueueSize, true, 500, meterRegistry, null, null, new ObjectMapper());
    }

    /**
     * Where {@link #createForTesting} drops batches it could not persist. Absolute
     * and under the JVM's temp directory: it used to be the bare relative
     * {@code "eddi-audit-deadletter.jsonl"}, which resolves against the process CWD
     * — the repository root during a test run — so unit tests wrote a file into the
     * source tree that {@code mvn clean} could not remove and {@code .gitignore}
     * had to hide. The CDI constructor above defaults to an absolute
     * {@code /opt/eddi/data/...}; this matches that shape.
     * <p>
     * The process id is in the name, and computed rather than stored in a constant,
     * because a single fixed filename under {@code java.io.tmpdir} is one file per
     * <em>machine</em>: two test runs on the same host — two git worktrees, or two
     * CI executors sharing {@code /tmp} — would append to each other's sink. No
     * test reads it back today, so that is a latent fixture collision rather than a
     * live flake, which is exactly when it is cheap to close.
     * <p>
     * {@code java.io.tmpdir} is validated rather than trusted: it is an ordinary
     * writable system property, and a relative value (or an empty one, which
     * {@code Path.of} turns into the empty path) resolves against the process CWD —
     * the repository root under Maven. That is the precise state this method exists
     * to prevent, so it fails loudly instead of quietly recreating the source-tree
     * artifact.
     * <p>
     * Absoluteness alone is not enough. {@code -Djava.io.tmpdir=/…/EDDI} is
     * absolute and would be accepted, and the sink would land in the source tree
     * again — the artifact removed here, reachable through a JVM flag rather than a
     * code change. So an absolute temp directory that <em>is</em> the project
     * directory, or sits under it, is rejected too. The project directory is the
     * process working directory: Surefire and Failsafe run the JVM in the module
     * basedir, which for this single-module build is the repository root, and it is
     * the same directory a relative path would have resolved against — so the two
     * checks reject exactly one location, named two ways. The comparison is
     * {@link Path#startsWith(Path)} on normalised paths, which matches whole name
     * elements: a sibling temp directory that merely shares a textual prefix with
     * the project ({@code /build/eddi-tmp} beside {@code /build/eddi}) is not
     * inside it and stays allowed.
     */
    static String defaultTestDeadLetterPath() {
        Path temporaryDirectory = Path.of(System.getProperty("java.io.tmpdir", ""));
        if (!temporaryDirectory.isAbsolute()) {
            throw new IllegalStateException("java.io.tmpdir must be an absolute path, but is '" + temporaryDirectory
                    + "'. A relative temp directory resolves against the process working directory — the repository"
                    + " root under Maven — so the test dead-letter sink would be written back into the source tree.");
        }
        Path projectDirectory = Path.of("").toAbsolutePath().normalize();
        if (temporaryDirectory.normalize().startsWith(projectDirectory)) {
            throw new IllegalStateException("java.io.tmpdir must be outside the project directory, but is '"
                    + temporaryDirectory + "', which is '" + projectDirectory + "' or below it. The test dead-letter"
                    + " sink would be written into the source tree, where mvn clean does not remove it.");
        }
        return temporaryDirectory.resolve("eddi-audit-deadletter-" + ProcessHandle.current().pid() + ".jsonl").toString();
    }

    @PostConstruct
    void init() {
        if (clusterSupport != null) {
            clusterSupport.onUserErased(this::markUserErasedByEvent);
        }
        if (!enabled) {
            LOGGER.info("Audit Ledger is DISABLED (eddi.audit.enabled=false)");
            return;
        }

        if (keyring == null) {
            keyring = AuditKeyring.fromMasterKey(masterKeyConfig.filter(key -> !key.isBlank()).orElse(null));
        }
        if (keyring.signingKey() != null) {
            LOGGER.info("Audit Ledger: HMAC integrity signing enabled.");
        } else {
            LOGGER.info("Audit Ledger: HMAC signing disabled (no vault master key and no eddi.audit.hmac-key).");
        }

        checkDeadLetterSinkReachable();

        flushExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "audit-ledger-writer");
            t.setDaemon(true);
            return t;
        });
        // Guarded: a ScheduledExecutorService cancels every later run once one throws,
        // so
        // a single failure used to end audit writing until restart while the queue
        // filled and every further entry was dropped (m01-1).
        flushExecutor.scheduleAtFixedRate(this::flushGuarded, flushIntervalSeconds, flushIntervalSeconds, TimeUnit.SECONDS);

        LOGGER.infov("Audit Ledger initialized (flush every {0}s)", flushIntervalSeconds);
    }

    /**
     * Report at startup whether the last-resort sink can actually be written.
     * <p>
     * The default path lives under {@code /opt/eddi/data}, which only the
     * Kubernetes manifests mount — the shipped container image never creates it and
     * the runtime user cannot create it under {@code /opt}. So on the documented
     * docker/docker-compose quick start every dead-letter write threw
     * {@code NoSuchFileException} into a swallowed catch, and the entries the
     * ledger abandoned were gone outright rather than recoverable. Discovering that
     * during the incident, from an error line nested inside the error line that
     * reported the drop, is the wrong time; {@link #writeToDeadLetter} now also
     * creates the directory, and this says so up front if it cannot.
     * <p>
     * <strong>Existence is not writability.</strong> Checking only that the
     * directory is there passed every case where it exists but cannot be written —
     * a root-owned mount, {@code readOnlyRootFilesystem: true} without a volume at
     * the path (a common CIS hardening setting), an {@code emptyDir} with the wrong
     * {@code fsGroup}, or a {@code dead-letter-path} that names a directory rather
     * than a file. So the check performs the exact operation
     * {@link #writeToDeadLetter} performs: open the sink for append. A file the
     * probe itself had to create is removed again, so a healthy deployment does not
     * grow an empty dead-letter file that monitoring would read as an incident.
     *
     * @return true when the sink was proven writable — package-visible so a test
     *         can assert the verdict instead of scraping the log
     */
    boolean checkDeadLetterSinkReachable() {
        Path dlPath = Path.of(deadLetterPath).toAbsolutePath();
        try {
            Path parent = dlPath.getParent();
            if (parent != null && !Files.isDirectory(parent)) {
                Files.createDirectories(parent);
                LOGGER.infov("Created audit dead-letter directory {0}", parent);
            }
            // notExists, not !exists: both are false when the answer cannot be
            // determined (an I/O error while reading attributes — a network mount
            // hiccup, or a Windows ACL granting FILE_APPEND_DATA without
            // FILE_READ_ATTRIBUTES), and this guard has to fail in one direction
            // only. Read as "exists, or we cannot prove otherwise", an undeterminable
            // answer leaves the file alone; read as "does not exist" it would delete a
            // real dead-letter file — the one place abandoned evidence is recoverable
            // from — after an append-open that happened to succeed.
            boolean existedBefore = !Files.notExists(dlPath);
            try (var probe = Files.newOutputStream(dlPath, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                probe.flush(); // opening is the check; nothing is written
            }
            if (!existedBefore) {
                Files.deleteIfExists(dlPath);
            }
            return true;
        } catch (Exception e) {
            LOGGER.warnv("Audit dead-letter sink {0} is not writable ({1}). Entries the ledger has to abandon "
                    + "will be lost rather than recoverable — point eddi.audit.dead-letter-path at a writable "
                    + "location or mount a volume there.", deadLetterPath, e.getMessage());
            return false;
        }
    }

    /**
     * Stores what is queued while every bean still exists. CDI destroys beans in no
     * defined order, so by the time {@link #shutdown()} runs the connection pool
     * may already be closed, and the last entries of a healthy deployment would
     * then go to the dead-letter sink. Ordered after the graceful-shutdown drain,
     * whose turns submit their entries first. A flush that fails here re-queues,
     * and {@link #shutdown()} still has its own attempt.
     */
    void onShutdown(@Observes(notifyObserver = Reception.IF_EXISTS)
    @Priority(Interceptor.Priority.APPLICATION + 2000) ShutdownEvent event) {
        if (flushExecutor != null) {
            flushGuarded();
        }
    }

    @PreDestroy
    void shutdown() {
        if (flushExecutor != null) {
            // Tells flush() that a failure has no next attempt: re-queuing would put
            // entries into a queue nothing will ever drain again, losing them with
            // neither a dead-letter record nor a dropped-counter increment.
            shuttingDown = true;
            // Guarded: a throw here used to skip the executor shutdown and the
            // dead-letter drain below, losing every queued entry without a record.
            flushGuarded(); // Final flush
            flushExecutor.shutdown();
            try {
                if (!flushExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    flushExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                flushExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            // Anything submitted while the final flush was running is still storable
            // — the drain below records it as dropped, so try the store once more
            // first. On a healthy store this persists it; on a failing one
            // shuttingDown makes flush() dead-letter it directly, and the drain then
            // finds nothing.
            flushGuarded();
            // Anything submitted during THAT flush has no flush left — the executor
            // is down and the scheduled task will never run again — so the sink is
            // the only thing between it and silent loss.
            drainQueueToDeadLetter();
        }
    }

    /**
     * Move anything still queued after the final flush to the dead-letter sink.
     * Covers entries submitted while the last flush was running, which no scheduled
     * flush will ever pick up — and which a healthy store would have accepted, so
     * {@link #shutdown()} attempts one more flush before calling this rather than
     * recording them as dropped without ever offering them.
     */
    private void drainQueueToDeadLetter() {
        List<AuditEntry> remaining = new ArrayList<>();
        AuditEntry entry;
        while ((entry = queue.poll()) != null) {
            queueSize.decrementAndGet();
            remaining.add(entry);
        }
        if (!remaining.isEmpty()) {
            LOGGER.errorv("Audit ledger shut down with {0} unflushed entries — writing them to the dead-letter sink", remaining.size());
            droppedCounter.increment(remaining.size());
            writeToDeadLetter(remaining);
        }
        // No flush follows: refused entries no sink accepted are lost now. Name them.
        synchronized (this) {
            for (RejectedEntry r : pendingDeadLetters) {
                AuditEntry e = r.entry();
                LOGGER.errorv("Audit ledger shut down before a dead-letter sink accepted refused entry {0} (conversation {1}, sequence {2}); "
                        + "it is lost", sanitize(e.id()), sanitize(e.conversationId()), e.sequence());
            }
            pendingDeadLetters.clear();
        }
    }

    /**
     * Enqueue an audit entry for async persistence. Applies secret redaction and
     * HMAC signing before queuing.
     *
     * @param entry
     *            the entry to persist (hmac field will be computed)
     * @return true when the entry was queued; false when the ledger is disabled or
     *         dropped it because its queue was full
     */
    public boolean submit(AuditEntry entry) {
        if (!enabled || entry == null)
            return false;
        entry = pseudonymiseIfErased(entry, false);

        // A store that cannot hold some characters (PostgreSQL and U+0000) stores a
        // replacement; sign that, not the original, or the row would read back as
        // tampered. Same rule as the payload and timestamp normalisation below. The
        // identifiers (every one the canonical form reads) are replaced first, so the
        // queue reservation and the sequence counters are keyed by what is stored; the
        // payload once it has been reduced to its JSON-native tree (below). After the
        // erasure check, which compares the id as the caller gave it.
        UnaryOperator<String> storableText = auditStore.storableText();
        if (storableText != null) {
            String callerUserId = entry.userId();
            entry = withStorableIdentifiers(entry, storableText);
            rememberCallerUserId(callerUserId, entry.userId());
        }

        // Take the queue slot BEFORE a chain position is consumed. G18 puts the
        // sequence inside the signed payload so a deleted row leaves a gap that
        // cannot be closed; G20 drops entries once the queue is full. Assigning
        // the sequence first made those two collide: every entry the ledger
        // itself dropped burned a number, and /auditstore/verify then reported
        // ChainStatus.BROKEN — the ledger accusing the deployment of deleting
        // records it had discarded on its own. Reserving first means a refused
        // entry never occupies a position in the chain at all.
        if (!reserveQueueSlot(entry.conversationId())) {
            return false;
        }

        // Make room in the sequence table BEFORE taking the assignment lock —
        // eviction needs the write lock and this thread is about to hold the read
        // lock, which a ReentrantReadWriteLock cannot upgrade.
        evictSequenceCountersIfFull(entry.conversationId());

        // Seed this conversation's counter BEFORE taking the lock. Seeding reads the
        // store, and doing that under the read lock stalled every other submitter
        // (a ReentrantReadWriteLock refuses new readers once eviction has queued for
        // the write lock) as well as eviction itself.
        prewarmSequenceCounter(entry.conversationId());

        boolean queued = false;
        // Read lock (shared — submitters never contend with each other) spans
        // "position consumed" → "entry visible in the queue". Eviction takes the
        // write lock, so it can never observe a conversation as idle while this
        // thread holds a number for it that nothing can see yet.
        sequenceLock.readLock().lock();
        try {
            // Scrub secrets from string values in maps
            AuditEntry scrubbed = scrubSecrets(entry);

            // Assign the conversation chain position BEFORE signing — the sequence is
            // part of the signed payload, which is what makes a deleted entry's gap
            // impossible to close by renumbering its neighbours.
            scrubbed = scrubbed.withSequence(nextSequence(scrubbed.conversationId()));

            // Payload maps must be reduced to their STORED shape before signing, for
            // exactly the same reason as the timestamp below: sign what is stored.
            scrubbed = normalizePayloadsForStorage(scrubbed);
            if (storableText != null) {
                // on the fully normalised tree: a POJO, record, array or JsonNode value is
                // a Map, List or String by now, so no U+0000 can survive into the signature
                scrubbed = withStorablePayload(scrubbed, storableText);
            }

            // A null timestamp must be stamped BEFORE signing, not by the store. v4
            // signs the empty string for null, but PostgresAuditStore substitutes
            // now() on write — so a null-timestamped entry read back would carry a
            // timestamp the signature never covered and report INVALID forever.
            // (MongoDB stores the field as absent, which round-trips; only the
            // Postgres fallback diverges.) Stamping here makes the two agree and the
            // signature honest.
            if (scrubbed.timestamp() == null) {
                scrubbed = scrubbed.withTimestamp(Instant.now());
            }

            // Floor the timestamp to what the signature covers and the backends can
            // store, BEFORE signing — so the row that lands in the database is
            // byte-for-byte the row that was signed and nothing downstream can round it.
            scrubbed = AuditHmac.withStorablePrecision(scrubbed);

            // Compute HMAC if key is available
            AuditEntry signed;
            AuditHmac.SigningKey signingKey = keyring != null ? keyring.signingKey() : null;
            if (signingKey != null) {
                String hmac = AuditHmac.computeHmac(scrubbed, signingKey);
                signed = scrubbed.withHmac(hmac);
            } else {
                signed = scrubbed;
            }

            // The agent's own signature, over the HMAC just computed.
            signed = signAsAgent(signed);

            queue.offer(signed);
            queued = true;
        } finally {
            sequenceLock.readLock().unlock();
            if (!queued) {
                // Signing/scrubbing blew up: give the reservation back rather than
                // leaking capacity that no entry occupies.
                queueSize.decrementAndGet();
            }
        }
        return true;
    }

    /**
     * Claim one slot in the bounded queue, or refuse (loudly, and counted on
     * {@code eddi_audit_entries_dropped_total}) when it is full.
     * <p>
     * The queue used to be unbounded while a failed flush re-offered its whole
     * batch back into it: a store that slows down or stops therefore turned every
     * subsequent turn's entries into permanently retained heap, and the retry path
     * fed itself. The bound keeps a broken ledger from taking the process down with
     * it.
     *
     * @return true when capacity was reserved (the caller MUST either enqueue an
     *         entry or release the reservation)
     */
    private boolean reserveQueueSlot(String conversationId) {
        while (true) {
            int current = queueSize.get();
            if (current >= maxQueueSize) {
                droppedCounter.increment();
                LOGGER.warnv("Audit queue is full ({0} entries) — dropping entry for conversation {1}. "
                        + "The audit store is not keeping up; raise eddi.audit.max-queue-size or fix the store.", maxQueueSize,
                        sanitize(conversationId));
                return false;
            }
            if (queueSize.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /**
     * Enqueue an already-sequenced entry, refusing it once the queue is at its
     * bound. Used by the flush retry path, where the entry's chain position has
     * already been consumed — a refusal there is recorded through
     * {@link #writeToDeadLetter} so the verifier can attribute the gap.
     *
     * @return true if the entry was queued, false if it was dropped
     */
    // package-private: a test queues an already-signed entry through it, the way
    // the retry path re-queues one
    boolean offerBounded(AuditEntry entry) {
        if (!reserveQueueSlot(entry.conversationId())) {
            return false;
        }
        queue.offer(entry);
        return true;
    }

    /**
     * Drop sequence counters for conversations that can be re-seeded from the store
     * without risk, once the table reaches {@link #MAX_TRACKED_CONVERSATIONS}.
     * <p>
     * The table used to be {@code clear()}ed wholesale, on the reasoning that
     * "re-seeding is correct, only slower". It is not: the counter is re-seeded
     * from the store (see {@link #seedSequence}), which sees only what it already
     * holds. Entries sit in {@link #queue} for up to one flush interval — longer
     * while a failing store is being retried — so clearing mid-flight re-issued
     * positions those entries had already consumed. Duplicates are graded exactly
     * like gaps ({@code ChainStatus.BROKEN}), and unlike a gap there is no
     * exculpatory record for them: the ledger would report the deployment as
     * tampered because its own bookkeeping wrapped around.
     * <p>
     * A counter is safe to drop only when every position it handed out is already
     * accounted for somewhere the re-seed can see: persisted in the store, or
     * attributed in {@link #undelivered}. So conversations still represented in the
     * queue, in the in-flight flush batch, or in the undelivered table are retained
     * and everything else goes. Called under no lock and takes the write lock
     * itself, so it cannot run while a submitter holds an assigned-but-not-
     * yet-queued position.
     * <p>
     * One residual case is deliberate: past {@link #MAX_TRACKED_UNDELIVERED} the
     * undelivered table stops recording, so a dead-lettered position may be reused.
     * That window already reports {@code BROKEN} by the documented fail-strict
     * rule, so the verdict is unchanged — only its reason is.
     * <p>
     * <b>Conversations with dead-lettered positions stay pinned for the process
     * lifetime, and that cannot starve the table.</b> The pin is now
     * belt-and-braces rather than the only thing holding the chain together:
     * {@link #seedSequence} re-seeds from {@link IAuditStore#maxSequence} + 1, so
     * even an evicted counter resumes past its dead-lettered positions instead of
     * reusing them. (It used to seed from {@code countByConversation}, which counts
     * persisted rows: with sequences 0-9 where 3 and 5 never landed the count is 8
     * while the next position is 10, so a re-seed handed out 8 and 9 a second time
     * — and duplicates are graded {@code BROKEN}.) Retaining them keeps the
     * attribution table and the counter consistent for the process's lifetime, and
     * it is bounded: {@link #undeliveredTracked} counts <em>sequences</em>, so at
     * most {@link #MAX_TRACKED_UNDELIVERED} conversations can be pinned (one
     * sequence each, the worst case) out of a {@link #MAX_TRACKED_CONVERSATIONS}
     * table — leaving 80% of it evictable.
     * {@code undeliveredPinCannotExhaustTheTable} exercises that end to end: a
     * dead-lettered conversation stays pinned while the persisted ones around it
     * are reclaimed, a later conversation still receives a real position rather
     * than {@code UNSEQUENCED}, and the pinned chain resumes past its dead-lettered
     * position instead of reusing it.
     */
    private void evictSequenceCountersIfFull(String conversationId) {
        // Fast path: nothing to do until the table is full, and a conversation
        // already tracked does not grow it.
        if (conversationSequences.size() < MAX_TRACKED_CONVERSATIONS || conversationSequences.containsKey(conversationId)) {
            return;
        }

        // A scan that evicted nothing will evict nothing again until a flush has
        // moved entries out of the queue. Without this guard, a table full of
        // genuinely live conversations makes EVERY submit for an unseen
        // conversation take the write lock and traverse the whole queue (bounded
        // at maxQueueSize, 100_000 by default) to reach the same conclusion —
        // and because submitters hold the read lock, they all queue behind it.
        // The barrier turns a per-submit scan into at most one per flush cycle.
        if (evictionBarrier.get() == flushGeneration.get()) {
            return;
        }

        sequenceLock.writeLock().lock();
        try {
            if (conversationSequences.size() < MAX_TRACKED_CONVERSATIONS) {
                return;
            }
            long generation = flushGeneration.get();

            // ORDER MATTERS. A failed flush moves its entries in this order: re-queue (or
            // record in `undelivered`), THEN clear `inFlightBatch`; it does not take this
            // lock. So read the in-flight batch FIRST: if it is still set, its
            // conversations are retained; if it is already clear, the re-queue before the
            // clear is visible to the scans that follow (volatile read), and the queue is
            // read next, `undelivered` last. Scanning the queue first let an entry be
            // re-queued after that scan and the batch cleared before this read, so a
            // counter whose retry still owned its position was evicted and re-seeded from
            // an empty store, duplicating the position.
            Set<String> retain = new HashSet<>();
            collectConversationIds(inFlightBatch, retain);
            Runnable hook = evictionScanHook;
            if (hook != null) {
                hook.run();
            }
            collectConversationIds(queue, retain);
            retain.addAll(undelivered.keySet());

            evictionEpoch.incrementAndGet();
            int before = conversationSequences.size();
            conversationSequences.keySet().removeIf(id -> !retain.contains(id));
            int evicted = before - conversationSequences.size();

            if (evicted > 0) {
                LOGGER.infov("Audit sequence table hit {0} conversations — evicted {1} fully-persisted counters; "
                        + "{2} retained as in flight", MAX_TRACKED_CONVERSATIONS, evicted, conversationSequences.size());
            } else {
                // Read AFTER the scan: a flush that completed while we scanned
                // must not be recorded as already-accounted-for, or the next
                // genuinely useful scan would be skipped.
                evictionBarrier.set(generation);
                futileEvictionScans.incrementAndGet();
                LOGGER.warnv("Audit sequence table is full ({0}) and every counter is in flight; not rescanning "
                        + "until the next flush. New conversations are recorded unsequenced meanwhile.",
                        MAX_TRACKED_CONVERSATIONS);
            }
        } finally {
            sequenceLock.writeLock().unlock();
        }
    }

    /** Add every non-null conversation id in {@code entries} to {@code target}. */
    private static void collectConversationIds(Iterable<AuditEntry> entries, Set<String> target) {
        for (AuditEntry entry : entries) {
            if (entry != null && entry.conversationId() != null) {
                target.add(entry.conversationId());
            }
        }
    }

    /**
     * Next 0-based position for {@code conversationId}, or
     * {@link AuditEntry#UNSEQUENCED} when the entry cannot be chained.
     * <p>
     * Entries without a conversation (compliance events) and stores that do not
     * round-trip the field are left unsequenced rather than signed with a value the
     * store would drop — that would make every row read as tampered.
     */
    private long nextSequence(String conversationId) {
        if (conversationId == null || conversationId.isBlank() || !auditStore.supportsSequence()) {
            return AuditEntry.UNSEQUENCED;
        }
        if (clusterSupport != null && clusterSupport.isClustered()) {
            // Cluster mode: one shared counter per conversation, so two replicas never
            // hand out the same position (which verification grades BROKEN). NATS
            // unreachable: unsequenced — honest UNAVAILABLE, never a guessed position.
            try {
                return clusterSupport.nextSequence(conversationId, () -> {
                    try {
                        return seedSequence(conversationId);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }).orElse(AuditEntry.UNSEQUENCED);
            } catch (IllegalStateException e) {
                // The seed could not be read from the store: unsequenced, exactly as the
                // single-node path below answers a failed seed — never an exception out of
                // submit.
                LOGGER.warnv("Could not seed the clustered audit sequence for conversation {0}: {1}", sanitize(conversationId),
                        e.getMessage());
                return AuditEntry.UNSEQUENCED;
            }
        }

        // Still full after eviction means every remaining counter belongs to a
        // conversation with entries in flight. Re-seeding one of those from the
        // store would hand out a position it already used, and a DUPLICATE is
        // reported as BROKEN — the ledger accusing the deployment of tampering
        // because its own table filled up. An unsequenced entry instead degrades
        // the window to UNAVAILABLE ("cannot be established"), which is honest.
        // Deliberately NOT atomic with the computeIfAbsent below. Submitters share
        // the read lock, so N concurrent unseen conversations can all observe
        // "one slot left" and all insert, overshooting by up to the number of
        // concurrent callers. That is why MAX_TRACKED_CONVERSATIONS is a
        // threshold that triggers eviction rather than a hard ceiling: the
        // overshoot is bounded by concurrency, self-corrects at the next
        // eviction, and costs one AtomicLong per excess conversation. Making it
        // exact would mean serialising the insert path — a lock on every submit
        // for a new conversation — to enforce a bound that is a memory heuristic,
        // not a correctness property.
        if (!conversationSequences.containsKey(conversationId) && conversationSequences.size() >= MAX_TRACKED_CONVERSATIONS) {
            LOGGER.warnv("Audit sequence table is at its {0}-conversation threshold with every counter in flight — "
                    + "new conversations are recorded unsequenced until it drains", MAX_TRACKED_CONVERSATIONS);
            return AuditEntry.UNSEQUENCED;
        }

        try {
            // Normally already present — prewarmSequenceCounter resolved the seed
            // outside this lock. The inline path only runs when an eviction landed in
            // between, and it still resolves the seed OUTSIDE the mapping function:
            // ConcurrentHashMap holds a bin lock for the duration of computeIfAbsent,
            // and its contract forbids long-running work there. A store round trip
            // inside it blocked every other submitter that hashed to the same bin.
            AtomicLong counter = conversationSequences.get(conversationId);
            if (counter == null) {
                long seed = seedSequence(conversationId);
                counter = conversationSequences.computeIfAbsent(conversationId, id -> new AtomicLong(seed));
            }
            return counter.getAndIncrement();
        } catch (Exception e) {
            // A failed seed must not fabricate a duplicate sequence — an unsequenced
            // entry still verifies, it just does not participate in the chain.
            LOGGER.warnv("Could not seed audit sequence for conversation {0}: {1}", sanitize(conversationId), e.getMessage());
            return AuditEntry.UNSEQUENCED;
        }
    }

    /**
     * Resolve a conversation's sequence counter ahead of the assignment lock, so
     * the store round trip the seed needs happens on no lock and inside no
     * {@code ConcurrentHashMap} mapping function.
     * <p>
     * Two submitters racing here both compute the same seed and one insert wins, so
     * the duplicate work is harmless. An eviction that runs <em>between the read
     * and the install</em> is not: the seed may predate a position another
     * submitter handed out and flushed, so the install checks
     * {@link #evictionEpoch} and re-reads when it moved.
     */
    private void prewarmSequenceCounter(String conversationId) {
        if (conversationId == null || conversationId.isBlank() || !auditStore.supportsSequence()) {
            return;
        }
        if (clusterSupport != null && clusterSupport.isClustered()) {
            return; // positions come from the shared counter
        }
        if (conversationSequences.containsKey(conversationId) || conversationSequences.size() >= MAX_TRACKED_CONVERSATIONS) {
            return;
        }
        try {
            // The store read runs on no lock; the install runs under the read lock, which
            // eviction's write lock excludes. If an eviction pass ran since before the
            // read, the seed may predate a position another submitter handed out and had
            // evicted, so it is read again. An absent counter with an unchanged epoch
            // means nobody has allocated for this conversation since the read.
            for (int attempt = 0; attempt < MAX_PREWARM_ATTEMPTS; attempt++) {
                long epoch = evictionEpoch.get();
                long seed = seedSequence(conversationId);
                if (installSeedIfNoEviction(conversationId, epoch, seed)) {
                    return;
                }
            }
            // Left unseeded: nextSequence re-seeds under the read lock, where no eviction
            // can interleave.
        } catch (Exception e) {
            // Left unseeded on purpose: nextSequence retries and, if that fails too,
            // records the entry as UNSEQUENCED rather than guessing a position.
            LOGGER.warnv("Could not pre-seed audit sequence for conversation {0}: {1}", sanitize(conversationId), e.getMessage());
        }
    }

    /**
     * Installs {@code seed} as the conversation's counter, under the read lock that
     * eviction's write lock excludes, unless an eviction pass ran since
     * {@code epoch} was read. Returns whether the epoch was unchanged (the counter
     * is then present, installed here or by a racing submitter).
     */
    private boolean installSeedIfNoEviction(String conversationId, long epoch, long seed) {
        boolean unchanged;
        sequenceLock.readLock().lock();
        try {
            unchanged = evictionEpoch.get() == epoch;
            if (unchanged) {
                conversationSequences.computeIfAbsent(conversationId, id -> new AtomicLong(seed));
            }
        } finally {
            sequenceLock.readLock().unlock();
        }
        return unchanged;
    }

    /**
     * The next free chain position for a conversation, as the store sees it.
     * <p>
     * {@code max(sequence) + 1}, not {@code countByConversation()}. The count is
     * the number of rows that landed, which stops matching the next free position
     * the moment one was handed out and never persisted — a dead-lettered entry, a
     * dropped batch. Seeding from the count then re-issues positions that are
     * already spoken for, and {@code /auditstore/verify} grades duplicates as
     * {@code BROKEN}: the ledger reporting the deployment as tampered because of
     * its own bookkeeping. The in-memory {@code undelivered} pin only held that off
     * within one process lifetime and on one node.
     * <p>
     * Falls back to the count for a store that does not implement
     * {@link IAuditStore#maxSequence} (legacy rows that predate the sequence column
     * report {@link AuditEntry#UNSEQUENCED}, and counting them is what the chain
     * verifier already expects — see {@code RestAuditStore.checkChain}).
     */
    private long seedSequence(String conversationId) {
        // The read runs on the submitting thread, and a turn the watchdog abandoned
        // submits its entries from an interrupted one. An interrupt set when the JDBC
        // read starts closes its socket (a virtual thread's socket I/O is
        // interruptible), so on PostgreSQL every entry of a timed-out turn was
        // recorded unsequenced. The flag is cleared for this one read and restored.
        boolean interrupted = Thread.interrupted();
        try {
            long max = auditStore.maxSequenceOrNoEntries(conversationId);
            if (max >= 0) {
                return max + 1;
            }
            // No row at all (a new conversation): the count could only say 0, so it
            // is not read. Rows without a sequence still seed from the count.
            return max == IAuditStore.NO_ENTRIES ? 0 : auditStore.countByConversation(conversationId);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Flush pending entries to the audit store in a batch.
     */
    // synchronized: the scheduled writer thread and the @PreDestroy final flush
    // can otherwise poll interleaved halves of the queue into two batches, and
    // `inFlightBatch` below would only describe one of them.
    /**
     * {@link #flush()} for the scheduler: whatever escapes it is logged, never
     * thrown, because one throw would cancel every later scheduled run.
     */
    void flushGuarded() {
        try {
            flush();
        } catch (Throwable t) {
            LOGGER.errorf(t, "Audit flush failed (a scheduled run retries; at shutdown what is left goes to the dead-letter sink): %s",
                    t.getMessage());
        }
    }

    synchronized void flush() {
        // Fresh records first: the held backlog does synchronous sink I/O, so it is
        // offered after this flush's entries, and only the entries held before this
        // flush began - one this flush has just failed to dead-letter waits for the
        // next one instead of being retried at once.
        int heldBefore = pendingDeadLetters.size();
        try {
            flushQueue();
        } finally {
            retryPendingDeadLetters(heldBefore);
        }
    }

    private void flushQueue() {
        if (queue.isEmpty())
            return;

        List<AuditEntry> batch = new ArrayList<>();
        // Draining and publishing must be atomic WITH RESPECT TO EVICTION: an
        // entry that has been polled but not yet published is in neither `queue`
        // nor `inFlightBatch`, and an eviction landing in that window would read
        // its conversation as fully persisted and re-seed it — reintroducing the
        // duplicate this whole mechanism exists to prevent. The read lock is the
        // same one submitters hold, so this only ever contends with eviction, and
        // no I/O happens inside it.
        sequenceLock.readLock().lock();
        try {
            AuditEntry entry;
            while ((entry = queue.poll()) != null) {
                queueSize.decrementAndGet();
                // Again at drain time: an entry queued before the erasure and flushed
                // after the store-side pseudonymisation would otherwise land raw.
                batch.add(pseudonymiseOnDrain(entry));
            }
            inFlightBatch = batch;
        } finally {
            sequenceLock.readLock().unlock();
        }

        if (!batch.isEmpty()) {
            try {
                auditStore.appendBatch(batch);
                consecutiveFailures.set(0);
            } catch (Exception e) {
                LOGGER.errorv("Failed to flush {0} audit entries as a batch ({1}) — retrying them individually", batch.size(), e.getMessage());
                // A bulk write is not atomic in either backend, so re-offering the
                // whole batch punished every entry for one bad row: the retry carried
                // the rows that HAD landed back into the store (duplicate keys), so
                // nothing new was written, and after MAX_FLUSH_RETRIES three flush
                // windows of unrelated conversations' records were dead-lettered
                // together. Retry per entry instead — both stores' single-entry
                // inserts are idempotent — so only the entry that genuinely cannot
                // be stored is abandoned.
                IndividualRetryOutcome outcome = appendIndividually(batch);
                // Deferred entries were never offered to the store, so they are not
                // evidence of anything: re-queue them and let the next pass continue
                // where the budget cut this one off.
                requeueDeferred(outcome.deferred());
                // Entries the store refused on their own are not evidence of an outage: they
                // go to the sink with their reason and never touch the failure counter.
                deadLetterRejected(outcome.rejected());
                if (outcome.unstorable().isEmpty()) {
                    consecutiveFailures.set(0);
                } else {
                    handlePersistentFailures(outcome.unstorable());
                }
            } finally {
                // Every outcome has put these positions somewhere eviction can see
                // again: persisted, re-queued, or recorded in `undelivered`.
                inFlightBatch = List.of();
                // Entries have moved, so a previously futile eviction scan may now
                // find something. Bump last, once the move is visible.
                flushGeneration.incrementAndGet();
            }
            // Last, and outside the try: the rows this node wrote are now visible, so
            // anything the store holds ABOVE them was written by somebody else.
            detectForeignSequenceAllocation(batch);
        }
    }

    /**
     * Report a second writer allocating chain positions for a conversation this
     * node is also allocating for — the multi-replica-without-affinity failure
     * described on {@link IAuditStore#maxSequence}, made visible in metrics instead
     * of at {@code /auditstore/verify} time.
     * <p>
     * The predicate is exact and has no false positives: if the store already holds
     * a position greater than or equal to this node's <em>next free</em> one, then
     * every position this node still has to hand out for that conversation is
     * already taken, and handing it out produces the duplicate that
     * {@code /auditstore/verify} grades {@code BROKEN}. In the healthy
     * single-writer case the stored maximum is always below the next free position,
     * because this node is the only source of those numbers. Reading the counter
     * after the store can only make the check <em>less</em> sensitive (a concurrent
     * submitter may have advanced it), never falsely positive.
     * <p>
     * It is not a complete detector, and must not be sold as one: two nodes that
     * hand out exactly the same range leave a stored maximum that matches both of
     * their counters, and only {@code /auditstore/verify} sees that duplicate.
     * Complete detection at allocation time needs the atomic reservation this
     * deliberately does not implement.
     * <p>
     * On a hit the counter is also advanced past the foreign rows. That is the
     * correct chain position to continue from — the intervening positions exist, so
     * nothing is skipped — and it keeps a permanently misconfigured deployment from
     * re-reporting the same conversation on every flush.
     * <p>
     * Cost: one {@link IAuditStore#maxSequences} round trip per flush for all
     * conversations in the batch (index probes), on the writer thread, never on the
     * pipeline thread — it shares the connection pool with the turns, which is why
     * it is not one query per conversation. Skipped entirely for stores that do not
     * sequence, during shutdown, and for conversations whose counter has been
     * evicted (the next entry re-seeds from the store anyway).
     */
    private void detectForeignSequenceAllocation(List<AuditEntry> batch) {
        if (shuttingDown || conversationSequences.isEmpty() || !auditStore.supportsSequence()) {
            return;
        }
        var conversationIds = new LinkedHashSet<String>();
        collectConversationIds(batch, conversationIds);
        conversationIds.removeIf(id -> !conversationSequences.containsKey(id));
        if (conversationIds.isEmpty()) {
            return;
        }
        Map<String, Long> storedMaxima;
        try {
            // One round trip for the whole batch — it used to be one per conversation,
            // i.e. about one read per turn competing with the turns for connections.
            storedMaxima = auditStore.maxSequences(conversationIds);
        } catch (Exception e) {
            // A store that cannot answer is the flush's problem, not this
            // check's: it has already been reported by the append above.
            LOGGER.debugv("Could not read the stored audit sequences of {0} conversation(s): {1}", conversationIds.size(), e.getMessage());
            return;
        }
        for (String conversationId : conversationIds) {
            AtomicLong counter = conversationSequences.get(conversationId);
            Long stored = storedMaxima.get(conversationId);
            if (counter == null || stored == null) {
                continue;
            }
            long nextFree = counter.get();
            long storedMax = stored;
            if (storedMax < nextFree) {
                continue;
            }
            sequenceCollisionCounter.increment();
            LOGGER.warnv("Audit chain position {0} for conversation {1} is already stored, but this node''s next "
                    + "free position is {2} — another replica is allocating positions for the same conversation. "
                    + "Sequence allocation is not cluster-safe: route every turn of a conversation to the same "
                    + "node (conversation affinity), or /auditstore/verify will grade this conversation BROKEN. "
                    + "Continuing from {3}.", storedMax, sanitize(conversationId), nextFree, storedMax + 1);
            // accumulateAndGet, not set: submitters increment this concurrently, and
            // the counter must only ever move forward.
            counter.accumulateAndGet(storedMax + 1, Math::max);
        }
    }

    /**
     * Persist a failed batch one entry at a time.
     * <p>
     * Both stores make a single-entry insert idempotent (MongoDB ignores
     * {@code E11000}, PostgreSQL uses {@code ON CONFLICT (id) DO NOTHING}), so the
     * rows an aborted bulk write already committed are simply re-accepted here and
     * only the genuinely unstorable ones come back.
     *
     * <b>The pass gives up after {@link #MAX_CONSECUTIVE_ENTRY_FAILURES}
     * consecutive refusals or {@link #ENTRY_RETRY_BUDGET} of wall clock, and it
     * does not run at all during shutdown.</b> The fallback exists to isolate a
     * poison entry from the batch around it, which needs only enough attempts to
     * tell one bad row from a bad store. An outage refuses every one of them, and
     * this method runs on the writer thread inside {@code synchronized flush()} —
     * the same monitor the {@code @PreDestroy} final flush waits on. A cap on the
     * <em>number</em> of calls is not enough on its own: against a store that is
     * unreachable rather than refusing, every call blocks for the connection pool's
     * acquisition timeout, so the cap alone multiplied one flush's cost by itself.
     * On the shutdown path that was fatal in a way the old whole-batch retry was
     * not — {@link #shutdown()} runs two flushes around a 5s
     * {@code awaitTermination} before {@link #drainQueueToDeadLetter}, and
     * {@code terminationGracePeriodSeconds} is 35 in the shipped Kubernetes
     * manifests, so a rolling deploy during a store failover was SIGKILLed inside
     * this loop and the drain never ran. There is no later attempt to protect once
     * {@link #shuttingDown} is set, so the whole batch goes straight back for
     * dead-lettering instead; the sink carries the full entry, so nothing is lost
     * that the store would have taken.
     *
     * <b>Running out of budget is not a store failure — unless the store took
     * nothing.</b> A pass that stops on the clock having stored at least one entry
     * has met a store that is merely slow, so the tail it never offered is
     * {@code deferred} — never offered, therefore not failed. Both groups used to
     * come back as one list, and one poison row inside a large backlog on a
     * healthy-but-slow store then dead-lettered thousands of storable entries after
     * three flushes and counted them on {@code eddi_audit_entries_dropped_total},
     * while the store had been accepting everything it was handed. But a pass that
     * stops on the clock having stored <em>nothing</em> and refused at least one
     * entry has met a store that is unavailable, and that it learned this from the
     * clock rather than from {@link #MAX_CONSECUTIVE_ENTRY_FAILURES} is an accident
     * of how long that store takes to say no: against a store whose per-call
     * timeout exceeds {@link #ENTRY_RETRY_BUDGET} (Agroal's acquisition default is
     * 5s, the budget is 2s) the failure cap is unreachable, because the pass never
     * reaches a second call. Deferring that tail made the backlog circulate forever
     * — one entry reached the sink per three flushes while the rest went round
     * again — and once the queue reached its bound every newly submitted entry was
     * discarded at {@code submit()} with no dead-letter record at all. The tail is
     * therefore classified by what the pass <em>observed</em>, not by which stop
     * condition fired; see {@link #abandonedTailReason}.
     *
     * @return what the store refused, and what this pass ran out of time to offer
     */
    private IndividualRetryOutcome appendIndividually(List<AuditEntry> batch) {
        if (shuttingDown) {
            LOGGER.errorv("Audit ledger is shutting down — not retrying {0} entries one by one; they go to the "
                    + "dead-letter sink so the shutdown stays inside its grace period", batch.size());
            // Not deferred: deferral means "the next flush takes these", and during
            // shutdown there is no next flush.
            return new IndividualRetryOutcome(new ArrayList<>(batch), List.of(), List.of());
        }

        List<AuditEntry> unstorable = new ArrayList<>();
        List<RejectedEntry> rejected = new ArrayList<>();
        int consecutiveEntryFailures = 0;
        int stored = 0;
        long deadline = System.nanoTime() + ENTRY_RETRY_BUDGET.toNanos();
        for (int i = 0; i < batch.size(); i++) {
            AuditEntry entry = batch.get(i);
            // Re-read shuttingDown every iteration: a SIGTERM can land while a
            // scheduled flush is already inside this loop, and that flush holds the
            // monitor the final flush is waiting on.
            boolean shutdownStarted = shuttingDown;
            boolean outOfBudget = System.nanoTime() - deadline >= 0;
            boolean storeRefusing = consecutiveEntryFailures >= MAX_CONSECUTIVE_ENTRY_FAILURES;
            if (storeRefusing || outOfBudget || shutdownStarted) {
                List<AuditEntry> remaining = List.copyOf(batch.subList(i, batch.size()));
                // An entry the store answered with a refusal of its content shows the store
                // is there, so it counts with the accepted ones here.
                String abandonReason = abandonedTailReason(storeRefusing, shutdownStarted, stored + rejected.size(), unstorable.size(),
                        remaining.size());
                if (abandonReason != null) {
                    LOGGER.error(abandonReason);
                    unstorable.addAll(remaining);
                    return new IndividualRetryOutcome(unstorable, List.of(), rejected);
                }
                LOGGER.warn(budgetExhaustedMessage(unstorable.size(), remaining.size()));
                return new IndividualRetryOutcome(unstorable, remaining, rejected);
            }
            try {
                auditStore.appendEntry(entry);
                consecutiveEntryFailures = 0;
                stored++;
            } catch (Exception e) {
                if (AuditStoreFailures.isAlreadyStored(e)) {
                    // a duplicate key: the entry is in the store (written by the failed batch
                    // or an earlier attempt), so it is neither lost nor poison
                    consecutiveEntryFailures = 0;
                    stored++;
                    continue;
                }
                if (AuditStoreFailures.isEntryRejected(e)) {
                    // The store is reachable and refused THIS entry's content (a data error or
                    // a constraint, by SQLState / exception class, not by counting): isolate it.
                    // Everything after it in the batch still gets its own attempt.
                    consecutiveEntryFailures = 0;
                    rejected.add(new RejectedEntry(entry, AuditStoreFailures.describe(e)));
                    LOGGER.errorv("Audit entry {0} (conversation {1}, sequence {2}) was refused by the store and is dead-lettered on its own: {3}",
                            sanitize(entry.id()), sanitize(entry.conversationId()), entry.sequence(), AuditStoreFailures.describe(e));
                    continue;
                }
                consecutiveEntryFailures++;
                LOGGER.errorv("Audit entry {0} (conversation {1}, sequence {2}) could not be stored: {3}", sanitize(entry.id()),
                        sanitize(entry.conversationId()), entry.sequence(), e.getMessage());
                unstorable.add(entry);
            }
        }
        return new IndividualRetryOutcome(unstorable, List.of(), rejected);
    }

    /**
     * Why a stopped per-entry pass hands its unoffered tail to
     * {@link #handlePersistentFailures} rather than to the next flush — or
     * {@code null} when deferral is the honest answer.
     * <p>
     * Deferral is only safe when a next flush exists and can be expected to do
     * better than this one. Three cases say it cannot:
     * <ul>
     * <li><b>The failure cap fired.</b> The store is refusing, so the tail it never
     * reached is at the same risk as the entries that were refused.</li>
     * <li><b>A SIGTERM landed mid-pass.</b> There is no next flush to defer to —
     * the same reason the pre-loop check dead-letters the whole batch. Re-queuing
     * here was rescued only by {@link #shutdown()}'s own drain, while the log told
     * the operator the entries had been deferred "to the next flush" that would
     * never run.</li>
     * <li><b>The budget expired and the store had accepted nothing.</b> Against a
     * store whose per-call timeout exceeds {@link #ENTRY_RETRY_BUDGET} the failure
     * cap cannot be reached — one call spends the whole budget — so this is the
     * only signal that separates "unavailable" from "slow", and without it the
     * backlog never escalates to the sink.</li>
     * </ul>
     *
     * @param storeRefusing
     *            whether {@link #MAX_CONSECUTIVE_ENTRY_FAILURES} was reached
     * @param shutdownStarted
     *            whether {@link #shuttingDown} was set while the loop was running
     * @param stored
     *            entries this pass offered and the store accepted
     * @param refused
     *            entries this pass offered and the store rejected
     * @param remaining
     *            entries the pass stopped before offering
     * @return the sentence to log at ERROR, or {@code null} to defer the tail
     */
    static String abandonedTailReason(boolean storeRefusing, boolean shutdownStarted, int stored, int refused, int remaining) {
        if (storeRefusing) {
            return "Audit store refused " + MAX_CONSECUTIVE_ENTRY_FAILURES + " entries in a row — treating it as unavailable "
                    + "and abandoning the per-entry retry for the remaining " + remaining + " of this batch";
        }
        if (shutdownStarted) {
            return "Audit ledger started shutting down mid-pass — abandoning the per-entry retry for the remaining " + remaining
                    + " entries of this batch. There is no next flush, so they are dead-lettered rather than deferred";
        }
        if (stored == 0 && refused > 0) {
            return "Audit store refused every one of the " + refused + " entries this pass offered and the "
                    + ENTRY_RETRY_BUDGET.toSeconds() + "s per-entry retry budget ran out before the remaining " + remaining
                    + " could be offered — a store that has accepted nothing is unavailable rather than slow, so the tail is "
                    + "escalated with the refusals instead of being deferred back onto the queue";
        }
        return null;
    }

    /**
     * The sentence a budget-exhausted pass logs.
     * <p>
     * Refusing and running out of wall clock are not alternatives — a pass can
     * refuse an entry, keep going, and only then hit the deadline. The message used
     * to open with "accepted what it was offered" in every such case, so an
     * operator reading it had no reason to look for the rows that the very same
     * flush was re-queueing or dead-lettering two lines later in
     * {@code handlePersistentFailures}. The verb is therefore chosen from
     * {@code refused}, and both counts are named, because the two groups leave this
     * flush by different doors.
     * <p>
     * This message covers deferral only. The stop conditions that abandon the tail
     * instead — a refusing store, a SIGTERM mid-pass, or a budget that expired
     * against a store which had accepted nothing — are worded by
     * {@link #abandonedTailReason}, so no case reaches here that a "deferring to
     * the next flush" sentence would misdescribe.
     *
     * @param refused
     *            entries this pass offered and the store rejected
     * @param deferred
     *            entries the deadline stopped it from offering at all
     */
    static String budgetExhaustedMessage(int refused, int deferred) {
        if (refused == 0) {
            return "Audit store accepted what it was offered but the " + ENTRY_RETRY_BUDGET.toSeconds()
                    + "s per-entry retry budget ran out — deferring the remaining " + deferred
                    + " entries of this batch to the next flush";
        }
        return "Audit store refused " + refused + " of the entries it was offered and the "
                + ENTRY_RETRY_BUDGET.toSeconds() + "s per-entry retry budget ran out"
                + " before the remaining " + deferred + " could be offered — the " + refused
                + " refused are re-queued or dead-lettered by this same flush, the " + deferred
                + " unoffered are deferred to the next one";
    }

    /**
     * What one per-entry retry pass produced.
     *
     * @param unstorable
     *            entries the store refused, plus — when the pass stopped because
     *            the store was refusing everything — the tail it did not get to
     * @param deferred
     *            entries the pass ran out of wall clock before offering. They have
     *            failed at nothing, so they are re-queued without touching
     *            {@code consecutiveFailures} and cannot be dead-lettered on the
     *            strength of someone else's poison row.
     * @param rejected
     *            entries the store refused on their own content (see
     *            {@link AuditStoreFailures}); dead-lettered individually, never
     *            re-queued, and not counted as an outage
     */
    private record IndividualRetryOutcome(List<AuditEntry> unstorable, List<AuditEntry> deferred, List<RejectedEntry> rejected) {
    }

    /**
     * An entry the store answered with a refusal of its own content, and why. It is
     * dead-lettered by itself and does not count against the store's availability.
     */
    private record RejectedEntry(AuditEntry entry, String reason, boolean erasureOwed) {
        RejectedEntry(AuditEntry entry, String reason) {
            this(entry, reason, false);
        }

        /**
         * This entry, still unprepared, with the erasure it must undergo before any
         * sink sees it: preparing it failed while its user's erasure applied, and the
         * user-level mark expires after {@link #ERASED_USER_REWRITE_WINDOW} while the
         * entry can wait longer than that.
         */
        RejectedEntry owingErasure() {
            return erasureOwed ? this : new RejectedEntry(entry, reason, true);
        }
    }

    /**
     * Put entries the retry budget never reached back on the queue.
     * <p>
     * Deliberately silent about {@code consecutiveFailures}: the store accepted
     * everything it was offered in this pass, so there is nothing to escalate. The
     * queue bound still applies — an overflow goes to the sink rather than the
     * heap, exactly as on the failure path.
     */
    private void requeueDeferred(List<AuditEntry> deferred) {
        if (deferred.isEmpty()) {
            return;
        }
        List<AuditEntry> rejected = new ArrayList<>();
        for (AuditEntry entry : deferred) {
            if (!offerBounded(entry)) {
                rejected.add(entry);
            }
        }
        LOGGER.warnv("Re-queued {0} audit entries the retry budget did not reach", deferred.size() - rejected.size());
        if (!rejected.isEmpty()) {
            // Not counted here: reserveQueueSlot already increments droppedCounter
            // once per refusal.
            LOGGER.errorv("Audit queue full — dead-lettering {0} entries that did not fit when deferred", rejected.size());
            writeToDeadLetter(rejected);
        }
    }

    /**
     * Decide what happens to entries the per-entry retry could not store either:
     * one more pass through the queue while attempts remain, the dead-letter sink
     * once they are exhausted — and always the sink during shutdown, because there
     * is no later flush to retry them.
     */
    private void handlePersistentFailures(List<AuditEntry> unstorable) {
        if (shuttingDown) {
            LOGGER.errorv("Audit ledger is shutting down — dead-lettering {0} entries that could not be stored", unstorable.size());
            droppedCounter.increment(unstorable.size());
            writeToDeadLetter(unstorable);
            return;
        }

        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= MAX_FLUSH_RETRIES) {
            LOGGER.errorv("Dropping {0} audit entries after {1} consecutive failures — writing to dead-letter log", unstorable.size(),
                    MAX_FLUSH_RETRIES);
            droppedCounter.increment(unstorable.size());
            writeToDeadLetter(unstorable);
            // The budget restarts deliberately: it counts attempts spent on THESE
            // entries, and they are now durably in the sink. Leaving it exhausted
            // would dead-letter every subsequent flush on its first failure, so a
            // store that recovers between two flushes would never get the two
            // retries the policy promises. The cost of restarting it is bounded by
            // ENTRY_RETRY_BUDGET per flush, not by the queue length.
            consecutiveFailures.set(0);
            return;
        }

        // Appended for retry — a ConcurrentLinkedQueue has no front insertion, so
        // these go behind whatever was submitted meanwhile. (The loop used to run
        // backwards under a comment claiming front insertion, which only reversed
        // the batch.) The re-offer respects the queue bound: whatever no longer
        // fits goes straight to the dead-letter sink instead of growing the heap.
        List<AuditEntry> rejected = new ArrayList<>();
        for (AuditEntry entry : unstorable) {
            if (!offerBounded(entry)) {
                rejected.add(entry);
            }
        }
        LOGGER.warnv("Re-queued {0} audit entries for retry (attempt {1}/{2})", unstorable.size() - rejected.size(), failures, MAX_FLUSH_RETRIES);
        if (!rejected.isEmpty()) {
            // Not counted here: reserveQueueSlot already increments droppedCounter
            // once per refusal.
            LOGGER.errorv("Audit queue full — dead-lettering {0} entries that did not fit on retry", rejected.size());
            writeToDeadLetter(rejected);
        }
    }

    /**
     * Check if the audit ledger is enabled.
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Whether entries are being written with an HMAC integrity signature. False
     * when neither a vault master key nor {@code eddi.audit.hmac-key} is configured
     * — the ledger is then a plain log, not evidence.
     */
    public boolean isSigningEnabled() {
        return keyring != null && keyring.signingKey() != null;
    }

    /** See {@link AuditKeyring#signingSince()}. */
    public Optional<Instant> signingSince() {
        return keyring != null ? keyring.signingSince() : Optional.empty();
    }

    /**
     * Re-check a stored entry's HMAC against the deployment's verification keys
     * (the signing key and every retired or pinned key, see {@link AuditKeyring}).
     * <p>
     * This is the only place the keys are used for verification; it is deliberately
     * kept inside the service so no caller has to hold key material. Backs the
     * admin verification endpoint — without it {@link AuditHmac#verifyHmac} had no
     * production caller at all, and the ledger shipped with tamper detection that
     * nothing ever ran.
     *
     * @param entry
     *            a stored entry, as read back from {@link IAuditStore}
     * @return the verification outcome for that entry
     */
    public AuditVerificationStatus verifyEntry(AuditEntry entry) {
        return verifyEntry(entry, newRecoveryBudget());
    }

    /**
     * Re-check a stored entry, spending legacy-recovery searches from a budget the
     * caller's whole sweep shares. An entry whose HMAC verifies is also checked for
     * its agent signature (see {@link AuditAgentSigner}): a signature that does not
     * verify is {@link AuditVerificationStatus#AGENT_SIGNATURE_INVALID}; one that
     * is missing where its agent version would have signed, was made with a key
     * revoked since, or cannot be checked (its agent was deleted permanently, or no
     * legacy key is declared for a signature in the form 6.7.0 and earlier wrote)
     * is {@link AuditVerificationStatus#AGENT_SIGNATURE_MISSING},
     * {@link AuditVerificationStatus#AGENT_KEY_REVOKED} or
     * {@link AuditVerificationStatus#AGENT_KEY_UNAVAILABLE}; one that verifies
     * under a key the agent has superseded since, or one weaker than the minimum
     * signature algorithm now in force, is
     * {@link AuditVerificationStatus#AGENT_KEY_LEGACY}. An unsigned entry is only
     * looked at while {@code eddi.audit.agent-signing-enabled} is on: with it off,
     * no entry is expected to carry a signature.
     *
     * @param entry
     *            a stored entry, as read back from {@link IAuditStore}
     * @param recoveryBudget
     *            from {@link #newRecoveryBudget()}, created once per sweep
     * @return the verification outcome for that entry
     */
    public AuditVerificationStatus verifyEntry(AuditEntry entry, AuditRecoveryBudget recoveryBudget) {
        return withAgentSignature(entry, verifyHmac(entry, recoveryBudget));
    }

    /**
     * {@code hmacStatus} refined by the entry's agent signature, the second half of
     * {@link #verifyEntry}.
     *
     * @throws IllegalStateException
     *             if the agent store could not be read
     */
    private AuditVerificationStatus withAgentSignature(AuditEntry entry, AuditVerificationStatus hmacStatus) {
        boolean hmacVerified = hmacStatus == AuditVerificationStatus.VALID || hmacStatus == AuditVerificationStatus.VALID_RECOVERED;
        // Before the entry is touched: a null entry has no verified HMAC and stays
        // INVALID.
        if (!hmacVerified || agentSigner == null) {
            return hmacStatus;
        }
        // A signature an erasure dropped is checked like one the row still carries, so
        // with new signing off too: that setting only stops new signatures.
        Map<?, ?> marker = entry.agentSignature() == null ? retainedSignatureMarker(entry) : null;
        if (marker != null) {
            AuditVerificationStatus retained = retainedSignatureStatus(entry, marker);
            if (retained != null) {
                return retained;
            }
        }
        if (entry.agentSignature() == null && !agentSigningEnabled) {
            return hmacStatus;
        }
        // The agent signature covers the HMAC, so it is only worth checking on an entry
        // whose HMAC verified — and on one that did, a bad signature is the finding.
        return switch (agentSigner.verify(entry)) {
            case NOT_SIGNED, VALID -> hmacStatus;
            case INVALID -> AuditVerificationStatus.AGENT_SIGNATURE_INVALID;
            case MISSING -> AuditVerificationStatus.AGENT_SIGNATURE_MISSING;
            case KEY_REVOKED -> AuditVerificationStatus.AGENT_KEY_REVOKED;
            case KEY_UNAVAILABLE -> AuditVerificationStatus.AGENT_KEY_UNAVAILABLE;
            case KEY_LEGACY -> AuditVerificationStatus.AGENT_KEY_LEGACY;
        };
    }

    /**
     * The verdict of a redacted row from the signature its marker retained: the
     * agent's signature over the HMAC the row had before the erasure, checked by
     * the same rules as one still on the row. The marker alone proves nothing —
     * whoever holds the audit HMAC key can write any marker — but that key does not
     * make this signature.
     *
     * @return the verdict, or {@code null} when the retained signature is of a
     *         current key, which vouches for nothing on the redacted row: an
     *         erasure signs such a row afresh, so it is judged as the unsigned row
     *         it is
     */
    private AuditVerificationStatus retainedSignatureStatus(AuditEntry entry, Map<?, ?> marker) {
        if (!(marker.get(MARKER_ORIGINAL_HMAC) instanceof String originalHmac)
                || !(marker.get(MARKER_ORIGINAL_AGENT_SIGNATURE) instanceof String signature)) {
            return AuditVerificationStatus.AGENT_SIGNATURE_INVALID;
        }
        return switch (agentSigner.verify(entry.withHmac(originalHmac).withAgentSignature(signature))) {
            case KEY_LEGACY -> AuditVerificationStatus.AGENT_KEY_LEGACY;
            case INVALID -> AuditVerificationStatus.AGENT_SIGNATURE_INVALID;
            case KEY_REVOKED -> AuditVerificationStatus.AGENT_KEY_REVOKED;
            case KEY_UNAVAILABLE -> AuditVerificationStatus.AGENT_KEY_UNAVAILABLE;
            case VALID, NOT_SIGNED, MISSING -> null;
        };
    }

    /**
     * The HMAC half of {@link #verifyEntry}. A GDPR erasure decides with it whether
     * a row may be re-signed: that question is whether the content is intact, which
     * only the HMAC answers. The reseal then decides about the agent signature
     * itself (see {@link #reseal}).
     */
    private AuditVerificationStatus verifyHmac(AuditEntry entry, AuditRecoveryBudget recoveryBudget) {
        if (entry == null) {
            return AuditVerificationStatus.INVALID;
        }
        if (!isSigningEnabled()) {
            return AuditVerificationStatus.SIGNING_DISABLED;
        }
        if (entry.hmac() == null || entry.hmac().isBlank()) {
            return AuditVerificationStatus.UNSIGNED;
        }
        return switch (AuditHmac.verify(entry, keyring.verificationKeys(), recoveryBudget)) {
            case MATCH -> AuditVerificationStatus.VALID;
            case MATCH_RECOVERED -> AuditVerificationStatus.VALID_RECOVERED;
            case MISMATCH -> AuditVerificationStatus.INVALID;
            // The id is text in the row, so it proves nothing on its own: only an id
            // this deployment recorded as having signed is reported as a missing key.
            // Any other is what a forged row would say, and is treated as one.
            case UNKNOWN_KEY -> keyring.isRecordedKeyId(AuditHmac.keyIdOf(entry.hmac()))
                    ? AuditVerificationStatus.UNKNOWN_KEY
                    : AuditVerificationStatus.INVALID;
        };
    }

    /**
     * A recovery budget for one verification sweep, sized by
     * {@code eddi.audit.verify.recover-legacy-max-rows}.
     */
    public AuditRecoveryBudget newRecoveryBudget() {
        return recoverLegacyTimestamps ? new AuditRecoveryBudget(recoverLegacyMaxRows) : AuditRecoveryBudget.none();
    }

    /**
     * Reduces an entry's payload maps to the JSON-native shape the stores persist.
     * <p>
     * The pipeline hands this service <em>live Java objects</em>: a turn's
     * {@code output} is a list of {@code TextOutputItem} POJOs, not of Maps. The
     * signature was computed over those objects while verification later ran over
     * whatever JSON gave back — and the two canonicalize completely differently, a
     * POJO as {@code s:<toString()>} and its round-tripped form as
     * {@code m&#123;…&#125;}. Verified against a real PostgreSQL container, a
     * single output item signed as {@code {output=[Hi there!]}} came back as
     * {@code {output=[{text=Hi there!, type=text, delay=0}]}} and could never
     * verify.
     * <p>
     * This is the same defect class as the nanosecond timestamp, and it takes the
     * same cure: normalise first, then sign, so the row that lands in the database
     * is byte-for-byte the row that was signed. Fixing only the timestamp left
     * every entry carrying rendered output — on a rule-based turn, the majority of
     * them — still reporting as tampered.
     * <p>
     * Deliberately non-fatal: an audit write must never break the turn it records.
     * A value the mapper cannot convert keeps its original form, which verifies no
     * worse than it did before and is visible in the ledger's own verify report.
     */
    private AuditEntry normalizePayloadsForStorage(AuditEntry entry) {
        Map<String, Object> input = normalizeMap(entry.input(), entry.id());
        Map<String, Object> output = normalizeMap(entry.output(), entry.id());
        Map<String, Object> llmDetail = normalizeMap(entry.llmDetail(), entry.id());
        Map<String, Object> toolCalls = normalizeMap(entry.toolCalls(), entry.id());

        if (input == entry.input() && output == entry.output()
                && llmDetail == entry.llmDetail() && toolCalls == entry.toolCalls()) {
            return entry;
        }
        return new AuditEntry(entry.id(), entry.conversationId(), entry.agentId(), entry.agentVersion(),
                entry.userId(), entry.environment(), entry.stepIndex(), entry.taskId(), entry.taskType(),
                entry.taskIndex(), entry.durationMs(), input, output, llmDetail, toolCalls, entry.actions(),
                entry.cost(), entry.timestamp(), entry.hmac(), entry.agentSignature(), entry.sequence());
    }

    /**
     * @return the JSON-native form of {@code map}, or {@code map} itself if it
     *         cannot be converted
     */
    private Map<String, Object> normalizeMap(Map<String, Object> map, String entryId) {
        if (map == null || map.isEmpty()) {
            return map;
        }
        try {
            return objectMapper.convertValue(map, MAP_OF_OBJECT);
        } catch (IllegalArgumentException e) {
            LOGGER.warnf("Audit entry %s carries a payload value that cannot be normalised (%s); "
                    + "it is stored as-is and will not verify.", LogSanitizer.sanitize(entryId), e.getMessage());
            return map;
        }
    }

    /**
     * How long after an erasure this node keeps rewriting the erased user's id in
     * new audit entries. It covers entries still produced by work the erasure
     * cancelled (a turn blocked in an LLM or HTTP call flushes its audit buffer
     * when it unwinds) and entries already queued. An hour is far longer than any
     * turn; a user who comes back within it has their first hour of new records
     * pseudonymised too, which errs in the privacy-preserving direction.
     */
    static final Duration ERASED_USER_REWRITE_WINDOW = Duration.ofHours(1);

    /**
     * userId -> until when this node rewrites it; node-local, see markUserErased.
     */
    private final ConcurrentHashMap<String, Instant> recentlyErasedUsers = new ConcurrentHashMap<>();

    /**
     * {@code gdpr.user-erased} event id -> end of the window its first delivery
     * here opened. See {@link #markUserErasedByEvent}. Kept far longer than the bus
     * redelivers an event, so that the bound is reached only by 10,000 erasures in
     * that time.
     */
    private final Cache<String, Instant> erasureEventWindows = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterAccess(Duration.ofDays(30)).build();

    /**
     * Per erased user, how many of their queued entries were redacted on their way
     * out of the queue, split by whether they verified and were re-signed — so
     * {@link #eraseUser} can report them exactly as it reports stored rows. Cleared
     * with {@link #recentlyErasedUsers}.
     */
    private final ConcurrentHashMap<String, DrainCounts> redactedOnDrain = new ConcurrentHashMap<>();

    /**
     * Queued entries redacted on drain: re-signed, and kept with their old HMAC.
     */
    private record DrainCounts(AtomicLong resealed, AtomicLong keptUnverified) {
        DrainCounts() {
            this(new AtomicLong(), new AtomicLong());
        }
    }

    /**
     * Tells the ledger a GDPR erasure of {@code userId} has started, so audit
     * entries for that user written from now on — by work the erasure cancelled but
     * which is still unwinding, or already queued — carry the pseudonym instead of
     * the raw id. The erasure pseudonymises the stored rows once; without this,
     * anything flushed after that step landed with the raw id and stayed that way.
     * <p>
     * The signature is unaffected: since the v3 canonical form the HMAC covers
     * {@code AuditHmac.identityToken}, which maps an id and its pseudonym to the
     * same value, and the agent signature signs the HMAC.
     * <p>
     * The pseudonym is the <em>keyed</em> one whenever the ledger signs, as the
     * stores write into v5 rows — new entries are signed v5 — so a late entry does
     * not carry the unkeyed hash an offline guess could be tested against.
     * <p>
     * On a single node this covers every late entry. In cluster mode the user is
     * announced to the other nodes as well (by hash), which pseudonymise and redact
     * that user's late entries the same way ({@link #markUserErasedHash}); see
     * docs/clustering.md for the window before a slow node hears of it.
     */
    public void markUserErased(String userId) {
        if (userId == null) {
            return;
        }
        String key = erasureKey(userId);
        Instant now = Instant.now();
        recentlyErasedUsers.entrySet().removeIf(e -> {
            boolean expired = e.getValue().isBefore(now);
            if (expired) {
                redactedOnDrain.remove(e.getKey());
            }
            return expired;
        });
        recentlyErasedUsers.put(key, now.plus(ERASED_USER_REWRITE_WINDOW));
        if (clusterSupport != null) {
            // Cluster mode: every other node rewrites this user's late entries too. A
            // queued entry there carries the stored form of the id, so that is announced
            // as well when it differs (see erasureKey).
            clusterSupport.announceUserErased(userId);
            if (!key.equals(userId)) {
                clusterSupport.announceUserErased(key);
            }
        }
        // Counting starts at the mark, not at the erasure's own flush: the GDPR cascade
        // marks the user first and only reaches the ledger step after every other
        // store, and the scheduled flush drains (and redacts) the user's queued entries
        // in between.
        redactedOnDrain.computeIfAbsent(key, k -> new DrainCounts());
    }

    /**
     * The form of a user id the erasure bookkeeping is keyed by: what the store
     * holds for it ({@link IAuditStore#storableText()}), the id itself on a store
     * that keeps every character.
     * <p>
     * {@link #submit} replaces the identifiers of an entry with their stored form
     * before it is signed and queued, so an entry drained from the queue - or
     * re-queued after a failed flush - no longer carries the id the erasure was
     * started with when that id contains U+0000 or an unpaired surrogate on
     * PostgreSQL. Marks, counters, the pseudonym and the drain-time check all use
     * this one form, so the check finds such an entry and the pseudonym it gets is
     * the one {@link #eraseUser} sweeps for. Ids that differ only in those
     * characters are one id in that store anyway: its lookups apply the same
     * replacement.
     */
    private String erasureKey(String userId) {
        UnaryOperator<String> storable = auditStore.storableText();
        return storable == null || userId == null ? userId : storable.apply(userId);
    }

    /**
     * Stored user id -> hashes ({@code KvKeys.sha256}) of the ids callers submitted
     * that the store turned into it. Only filled for an id the store changes, which
     * is rare. Cluster mode: a {@code gdpr-stop} from another node names the erased
     * user by the hash of the id as that node was asked to erase it, and an entry
     * this node queued carries the stored form; this is what connects the two, on
     * the node that queued the entry. Bounded twice: at most 10,000 stored ids, and
     * at most {@value #MAX_CALLER_IDS_PER_STORED_ID} submitted ids per stored id
     * (any number of ids collapse onto one, a lone surrogate at any position does).
     * Past either bound, an entry queued before the erasure under an id that is not
     * remembered is still caught once the erasing node's {@code gdpr.user-erased}
     * event for the stored form arrives ({@link #markUserErased}), and by the
     * {@code gdpr-stop} handshake itself when the erasing node also names the
     * stored form ({@link #noteStoredUserIdHash}; an older release does not).
     */
    private final Cache<String, Set<String>> callerUserIdHashes = Caffeine.newBuilder().maximumSize(10_000).build();

    static final int MAX_CALLER_IDS_PER_STORED_ID = 16;

    private void rememberCallerUserId(String callerUserId, String storedUserId) {
        if (callerUserId != null && storedUserId != null && !callerUserId.equals(storedUserId)) {
            Set<String> hashes = callerUserIdHashes.get(storedUserId, k -> ConcurrentHashMap.newKeySet());
            if (hashes.size() < MAX_CALLER_IDS_PER_STORED_ID) {
                hashes.add(KvKeys.sha256(callerUserId));
            }
        }
    }

    /**
     * Cluster mode: users erased on other nodes, by hash ({@code KvKeys.sha256}) —
     * the raw id never travels between nodes.
     */
    private final ConcurrentHashMap<String, Instant> recentlyErasedUserHashes = new ConcurrentHashMap<>();

    @Override
    public String erasureStepName() {
        return "auditLateEntries";
    }

    /**
     * On the erasing node the cascade marks the user itself, before this step
     * ({@link #markUserErased}); nothing more to do.
     */
    @Override
    public int stopInFlightWork(String userId) {
        return 0;
    }

    /**
     * Cluster mode: part of the {@code gdpr-stop} the erasing node sends every node
     * and waits for before it pseudonymises the stored audit rows. Marking the user
     * here, before the reply, means an entry this node writes after that scrub is
     * pseudonymised when it is queued or drained — not only once the
     * {@code gdpr.user-erased} event happens to arrive.
     */
    @Override
    public int stopInFlightWorkByHash(String userIdHash) {
        markUserErasedHash(userIdHash);
        // A batch drained before the mark above went up is already past the
        // pseudonymisation check and may still be committing; the erasing node sweeps
        // the stored rows as soon as every node replied, so replying before that batch
        // is in the store would let it land raw after the sweep.
        awaitInFlightFlush();
        return 0;
    }

    /**
     * Returns once a flush that is running has finished. {@link #flush} is
     * synchronized, and every flush that starts after the user was marked
     * pseudonymises their entries itself.
     */
    synchronized void awaitInFlightFlush() {
        // intentionally empty: acquiring the monitor is the wait
    }

    /**
     * Cluster mode: the erasing node's {@code gdpr-stop} also names the stored form
     * of the id when its store changes it. An entry this node queued carries that
     * form, and the alias cache ({@code callerUserIdHashes}) is bounded, so the
     * stored form is marked here, before {@link #stopInFlightWorkByHash} waits for
     * the running flush, rather than only once the {@code gdpr.user-erased} event
     * for it arrives.
     */
    @Override
    public void noteStoredUserIdHash(String storedUserIdHash) {
        markUserErasedHash(storedUserIdHash);
    }

    /** An erasure started on another node; see {@link #markUserErased}. */
    public void markUserErasedHash(String userIdHash) {
        if (userIdHash != null) {
            markUserErasedHashUntil(userIdHash, Instant.now().plus(ERASED_USER_REWRITE_WINDOW));
        }
    }

    /**
     * A {@code gdpr.user-erased} event. The bus hands the same event over again
     * when it could not remember its nonce, so the window ends where the first
     * delivery put it: a redelivery must not open it again. Counted from that
     * delivery, not from the event's timestamp, so that a peer's slow clock or an
     * event replayed after a disconnect does not leave the user without a window.
     */
    private void markUserErasedByEvent(String userIdHash, String eventId) {
        markUserErasedHashUntil(userIdHash, erasureEventWindows.get(eventId, id -> Instant.now().plus(ERASED_USER_REWRITE_WINDOW)));
    }

    /** Never shortens a window that is already open. */
    private void markUserErasedHashUntil(String userIdHash, Instant until) {
        Instant now = Instant.now();
        recentlyErasedUserHashes.values().removeIf(end -> end.isBefore(now));
        recentlyErasedUserHashes.merge(userIdHash, until, (open, other) -> open.isAfter(other) ? open : other);
    }

    /**
     * Whether another node announced the erasure of {@code userId}: under its own
     * hash, the hash of its stored form ({@code key}), or the hash of an id a
     * caller submitted that the store turned into it.
     */
    private boolean erasedElsewhere(String userId, String key) {
        if (recentlyErasedUserHashes.isEmpty()) {
            return false;
        }
        if (erasedElsewhereByHash(KvKeys.sha256(userId))) {
            return true;
        }
        if (!key.equals(userId) && erasedElsewhereByHash(KvKeys.sha256(key))) {
            return true;
        }
        Set<String> callerHashes = callerUserIdHashes.getIfPresent(key);
        if (callerHashes != null) {
            for (String hash : callerHashes) {
                if (erasedElsewhereByHash(hash)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean erasedElsewhereByHash(String userIdHash) {
        Instant until = recentlyErasedUserHashes.get(userIdHash);
        return until != null && !until.isBefore(Instant.now());
    }

    /**
     * Rewrites an entry of a user erased on this node within
     * {@link #ERASED_USER_REWRITE_WINDOW}: the keyed pseudonym in place of the id
     * and, unless the deployment runs {@code eddi.audit.erasure-mode=pseudonymize},
     * the redaction marker in place of the content. Two call sites, two states:
     * {@link #submit} calls it before the entry is signed, {@link #flush} on an
     * entry this node signed moments ago and has held in memory ever since — so
     * re-signing that one launders nothing, and an entry that was queued before the
     * erasure does not reach the store with the erased user's content in it.
     */
    AuditEntry pseudonymiseIfErased(AuditEntry entry, boolean queued) {
        String userId = entry.userId();
        if (userId == null || (recentlyErasedUsers.isEmpty() && recentlyErasedUserHashes.isEmpty())) {
            return entry;
        }
        // the caller's id on the submit path, its stored form on the drain path: both
        // map to the same key
        String key = erasureKey(userId);
        if (!erasureApplies(userId, key)) {
            return entry;
        }
        return rewriteForErasure(entry, key, queued);
    }

    /**
     * {@link #pseudonymiseIfErased} for the drain loop of {@link #flush}, where
     * nothing may be thrown: the entries polled before this one are in neither the
     * queue nor the store yet, so a throw there lost the whole batch in hand,
     * unrecorded. Re-signing a redacted entry verifies it first, and that can throw
     * (a signing agent's key cannot be read). Such an entry lands redacted and
     * unsealed, with no verdict recorded — what the stored-row sweep does with a
     * row it cannot verify — and is counted as kept unverified. Never raw: that
     * would store an erased user's content.
     * <p>
     * Only here. A held dead letter that cannot be prepared stays held and is
     * prepared again on the next flush ({@link #retryPendingDeadLetters}), which
     * the throwing form is for.
     */
    AuditEntry pseudonymiseOnDrain(AuditEntry entry) {
        try {
            return pseudonymiseIfErased(entry, true);
        } catch (RuntimeException e) {
            if (!erasureApplies(entry)) {
                // Not a failure of the rewrite: nothing here knows what to store instead.
                throw e;
            }
            String key = erasureKey(entry.userId());
            AuditEntry rewritten = entry.withUserId(pseudonymForErasure(key));
            if (!redactContentOnErasure || isComplianceRecord(entry)) {
                return rewritten;
            }
            LOGGER.warnf("Could not verify or re-sign a queued audit entry while redacting it for an erasure; it is stored redacted "
                    + "and unsealed: %s", e.getMessage());
            drainCountsFor(key).keptUnverified().incrementAndGet();
            return rewritten.withPayload(redactionMarker(entry.hmac(), null), null, null, null);
        }
    }

    /**
     * Whether an erasure applies to entries of {@code userId} right now: one
     * started on this node within {@link #ERASED_USER_REWRITE_WINDOW}, or announced
     * by another.
     */
    private boolean erasureApplies(String userId, String key) {
        Instant until = recentlyErasedUsers.get(key);
        return (until != null && !until.isBefore(Instant.now())) || erasedElsewhere(userId, key);
    }

    /**
     * {@link #erasureApplies} for an entry; {@code false} for one without a user.
     */
    private boolean erasureApplies(AuditEntry entry) {
        String userId = entry.userId();
        if (userId == null || (recentlyErasedUsers.isEmpty() && recentlyErasedUserHashes.isEmpty())) {
            return false;
        }
        return erasureApplies(userId, erasureKey(userId));
    }

    /**
     * The rewrite {@link #pseudonymiseIfErased} applies once it found the erasure
     * applies. The counters move only after the entry was prepared: a failure (the
     * re-signing below verifies first, and that can throw) leaves the entry as it
     * was, so it must not be reported as redacted.
     */
    AuditEntry rewriteForErasure(AuditEntry entry, String key, boolean queued) {
        AuditEntry rewritten = entry.withUserId(pseudonymForErasure(key));
        if (!redactContentOnErasure || isComplianceRecord(entry)) {
            return rewritten;
        }
        if (!queued) {
            // The submit path: nothing is signed yet, and the entry is signed right after
            // this — so it lands redacted and the sweep never sees its content. Count it
            // for the erasure that caused it.
            DrainCounts counts = drainCountsFor(key);
            (isSigningEnabled() ? counts.resealed() : counts.keptUnverified()).incrementAndGet();
            return rewritten.withPayload(redactionMarker(null, null), null, null, null);
        }
        // A queued entry was signed by this node, but it is still verified like a
        // stored row before it is re-signed, and the marker records the verdict that
        // was actually observed — never VALID on trust.
        AuditVerificationStatus before = entry.hmac() != null ? verifyHmac(entry, newRecoveryBudget()) : null;
        boolean verified = before == AuditVerificationStatus.VALID || before == AuditVerificationStatus.VALID_RECOVERED;
        // Before the marker is built: it records what becomes of the agent signature,
        // and it is part of what the new HMAC covers.
        AuditVerificationStatus agentBefore = verified ? agentSignatureStatus(entry) : null;
        AuditEntry prepared = verified
                ? redactAndReseal(entry, rewritten, before, agentBefore)
                : rewritten.withPayload(redactionMarker(entry.hmac(), before), null, null, null);
        DrainCounts counts = drainCountsFor(key);
        (verified ? counts.resealed() : counts.keptUnverified()).incrementAndGet();
        return prepared;
    }

    /**
     * The counters an erasure of {@code userId} reports for its late entries. Kept
     * only for a user erased on this node: one erased on another node (cluster
     * mode, {@link #erasedElsewhere}) is redacted just the same, but no erasure
     * here reports or clears its counts, so keeping them would only leak.
     */
    private DrainCounts drainCountsFor(String userId) {
        return recentlyErasedUsers.containsKey(userId) ? redactedOnDrain.computeIfAbsent(userId, k -> new DrainCounts()) : new DrainCounts();
    }

    // ==================== GDPR Art. 17: content redaction ====================

    /** {@code eddi.audit.erasure-mode} value: redact content and pseudonymise. */
    public static final String ERASURE_MODE_REDACT = "redact";

    /** {@code eddi.audit.erasure-mode} value: pseudonymise the user id only. */
    public static final String ERASURE_MODE_PSEUDONYMIZE = "pseudonymize";

    /**
     * Key of the marker map that replaces a redacted entry's {@code input}. The
     * marker is inside the signed payload of a resealed entry, so it cannot be
     * stripped or edited without failing verification.
     */
    public static final String REDACTION_MARKER_KEY = "gdprRedaction";

    /** Task id of the GDPR compliance events, which are kept as they are. */
    static final String COMPLIANCE_TASK_ID = "ai.labs.compliance";

    /**
     * Task id of the administrative-action records written by
     * {@code AdminActionAuditFilter}. Like the compliance events they hold no
     * conversation content — method, path, status — and an erasure of the admin who
     * acted pseudonymises them without destroying the accountability record.
     */
    public static final String ADMIN_ACTION_TASK_ID = "ai.labs.admin";

    /** Page size of the redaction sweep. */
    static final int REDACTION_PAGE_SIZE = 500;

    /**
     * Whether erasure replaces content as well as the user id — see
     * {@code eddi.audit.erasure-mode}.
     */
    private volatile boolean redactContentOnErasure = true;

    /**
     * Sets {@code eddi.audit.erasure-mode}. An unknown value falls back to
     * {@value #ERASURE_MODE_REDACT}: the setting exists to let an operator keep
     * content under a legal hold, so a typo must not quietly do that.
     */
    void setErasureMode(String mode) {
        boolean pseudonymizeOnly = mode != null && ERASURE_MODE_PSEUDONYMIZE.equalsIgnoreCase(mode.trim());
        if (mode != null && !pseudonymizeOnly && !ERASURE_MODE_REDACT.equalsIgnoreCase(mode.trim())) {
            LOGGER.warnv("eddi.audit.erasure-mode=''{0}'' is not one of ''{1}'' or ''{2}''; using ''{1}''.", sanitize(mode), ERASURE_MODE_REDACT,
                    ERASURE_MODE_PSEUDONYMIZE);
        }
        this.redactContentOnErasure = !pseudonymizeOnly;
        if (pseudonymizeOnly) {
            LOGGER.warn("Audit Ledger: eddi.audit.erasure-mode=pseudonymize — a GDPR erasure replaces the user id only and KEEPS the "
                    + "erased user's prompts, responses and tool calls in the ledger. Make sure a legal hold covers that.");
        }
    }

    /** Whether erasure redacts content — false only under {@code pseudonymize}. */
    public boolean isRedactingContentOnErasure() {
        return redactContentOnErasure;
    }

    /**
     * Outcome of {@link #eraseUser}.
     *
     * @param redacted
     *            rows whose content was replaced by the redaction marker
     * @param resealed
     *            of those, rows that verified before redaction and were re-signed,
     *            so they verify as {@code VALID} afterwards
     * @param keptUnverified
     *            of those, rows that did not verify before redaction (tampered,
     *            signed with a key this deployment does not hold, or unsigned) and
     *            were redacted without being re-signed — redaction never turns a
     *            row that failed verification into one that passes
     * @param pseudonymized
     *            rows whose raw user id was replaced by a pseudonym in the process
     * @param failed
     *            rows that could not be redacted; non-zero means the erasure is not
     *            complete
     * @param contentRedaction
     *            false when {@code eddi.audit.erasure-mode=pseudonymize}
     */
    public record ErasureResult(long redacted, long resealed, long keptUnverified, long pseudonymized, long failed, boolean contentRedaction) {
        public boolean complete() {
            return failed == 0;
        }
    }

    /**
     * Erase a user's personal data from the ledger (GDPR Art. 17) while keeping
     * every row, its chain position and its verifiability.
     * <ol>
     * <li><b>Queue first.</b> Marks the user erased and flushes the write queue
     * synchronously. Entries of the user that were still queued used to reach the
     * store <em>after</em> the store-side pseudonymisation and were missed by it —
     * the "{@code auditEntriesPseudonymized: 0}" seen live. Anything that cannot be
     * stored now stays queued and is redacted when it is drained.</li>
     * <li><b>Redact.</b> Every row of the user — under the raw id and under any
     * pseudonym an earlier erasure gave it, so re-running an erasure after this
     * release cleans up rows an older release only pseudonymised — is rewritten:
     * the keyed pseudonym replaces the id, and a marker replaces {@code input}
     * while {@code output}, {@code llmDetail} and {@code toolCalls} are removed.
     * The GDPR compliance events themselves carry no content and are kept.</li>
     * <li><b>Reseal, but only what verified.</b> A row is checked before it is
     * touched. One that verified is re-signed over its redacted form with the
     * current key and verifies as {@code VALID} afterwards; the marker, which names
     * the original HMAC, is inside that signature. One that did not verify keeps
     * its old HMAC and therefore keeps failing — re-signing it would launder
     * whatever made it fail.</li>
     * </ol>
     * In {@code pseudonymize} mode only the queue flush runs here; the caller's
     * {@link IAuditStore#pseudonymizeByUserId} does the rest.
     *
     * @return what was done; {@link ErasureResult#complete()} is false when any row
     *         could not be redacted
     */
    public ErasureResult eraseUser(String userId) {
        if (userId == null) {
            throw new IllegalArgumentException("userId must not be null");
        }
        markUserErased(userId);
        // From here on the stored form: it is what the rows, the marks and the
        // counters carry (see erasureKey), and the store's own lookups apply the same
        // replacement to a raw id. The pseudonyms other code derived from the id as
        // given are still swept for (identitiesOf).
        String callerUserId = userId;
        userId = erasureKey(userId);
        DrainCounts drained = redactedOnDrain.computeIfAbsent(userId, k -> new DrainCounts());
        if (enabled) {
            flush();
        }
        if (!redactContentOnErasure) {
            return new ErasureResult(0, 0, 0, 0, 0, false);
        }

        // Entries redacted in memory since the user was marked — drained from the queue
        // by this flush or by a scheduled one that ran first, or submitted after the
        // mark — count as redacted and pseudonymised by this erasure, as re-signed only
        // when they verified. Taken, not read: an entry redacted after this point is
        // reported by the next erasure (a re-run), never twice.
        long resealed = drained.resealed().getAndSet(0);
        long keptUnverified = drained.keptUnverified().getAndSet(0);
        long redacted = resealed + keptUnverified;
        long pseudonymized = redacted;
        long failed = 0;
        String target = pseudonymForErasure(userId);
        var budget = newRecoveryBudget();
        for (String identity : identitiesOf(callerUserId, userId)) {
            int skip = 0;
            while (true) {
                List<AuditEntry> page = auditStore.getEntriesByUserId(identity, skip, REDACTION_PAGE_SIZE);
                if (page.isEmpty()) {
                    break;
                }
                // Rows of this page that still match `identity` once processed. A row
                // that was redacted under its raw id moves to the pseudonym and leaves
                // the filter, shifting the rows after it down — so only the rows that
                // stay are skipped over on the next read.
                int stayInFilter = 0;
                for (AuditEntry entry : page) {
                    if (isComplianceRecord(entry) || isRedacted(entry)) {
                        stayInFilter++;
                        continue;
                    }
                    AuditVerificationStatus before = verifyHmac(entry, budget);
                    boolean verified = before == AuditVerificationStatus.VALID || before == AuditVerificationStatus.VALID_RECOVERED;
                    AuditEntry rewritten;
                    if (verified && isSigningEnabled()) {
                        try {
                            // Before the marker is built: it records what becomes of the agent
                            // signature, and it is part of what the new HMAC covers.
                            AuditVerificationStatus agentBefore = agentSignatureStatus(entry);
                            rewritten = redactAndReseal(entry, entry.withUserId(target), before, agentBefore);
                        } catch (RuntimeException e) {
                            // Agent verification hit a store failure: leave the row untouched
                            // (count it failed) rather than rewrite it without its signature.
                            LOGGER.errorv("[GDPR] Could not verify the agent signature of audit entry {0}, left unredacted: {1}",
                                    sanitize(entry.id()), sanitize(e.getMessage()));
                            failed++;
                            stayInFilter++;
                            continue;
                        }
                    } else {
                        rewritten = entry.withUserId(target).withPayload(redactionMarker(entry.hmac(), before), null, null, null);
                    }
                    boolean replaced;
                    try {
                        replaced = auditStore.redactEntry(rewritten, entry.hmac());
                    } catch (UnsupportedOperationException e) {
                        throw e;
                    } catch (Exception e) {
                        LOGGER.errorv("[GDPR] Could not redact audit entry {0}: {1}", sanitize(entry.id()), e.getMessage());
                        replaced = false;
                    }
                    if (!replaced) {
                        failed++;
                        stayInFilter++;
                        continue;
                    }
                    redacted++;
                    if (verified && isSigningEnabled()) {
                        resealed++;
                    } else {
                        keptUnverified++;
                    }
                    if (!Objects.equals(entry.userId(), target)) {
                        pseudonymized++;
                    }
                    if (identity.equals(target)) {
                        stayInFilter++;
                    }
                }
                if (page.size() < REDACTION_PAGE_SIZE) {
                    break; // a short page held every remaining row
                }
                skip += stayInFilter;
            }
        }
        // The sweep pages by offset over a timestamp-sorted filter that its own writes
        // shrink; rows with identical timestamps can swap places between two reads and
        // be stepped over. Nothing may be reported complete on trust: whatever still
        // carries the raw id and was not redacted is a failure.
        if (failed == 0 && hasUnredactedRows(userId)) {
            failed++;
        }
        if (failed > 0) {
            LOGGER.errorv("[GDPR] Audit redaction INCOMPLETE: {0} entr(y/ies) could not be redacted ({1} redacted).", failed, redacted);
        }
        return new ErasureResult(redacted, resealed, keptUnverified, pseudonymized, failed, true);
    }

    /**
     * Whether a row under the raw id is neither redacted nor a kept compliance
     * record.
     */
    private boolean hasUnredactedRows(String userId) {
        int skip = 0;
        while (true) {
            List<AuditEntry> page = auditStore.getEntriesByUserId(userId, skip, REDACTION_PAGE_SIZE);
            for (AuditEntry entry : page) {
                if (!isComplianceRecord(entry) && !isRedacted(entry)) {
                    return true;
                }
            }
            if (page.size() < REDACTION_PAGE_SIZE) {
                return false;
            }
            skip += page.size();
        }
    }

    /**
     * Every user id a row of {@code userId} can carry: the keyed pseudonyms
     * (current and retired keys), the unkeyed pseudonym of v1–v4 erasures, and the
     * raw id — in that order, so the raw rows, which move into the current
     * pseudonym when redacted, are read last and not twice.
     */
    private List<String> identitiesOf(String callerUserId, String userId) {
        var identities = new LinkedHashSet<String>();
        // The pseudonyms of the id as the caller gave it too, when the store changes
        // it:
        // the GDPR cascade's pseudonymize step derives its pseudonym from that form.
        for (String form : new LinkedHashSet<>(List.of(callerUserId, userId))) {
            if (keyring != null) {
                identities.addAll(keyring.keyedPseudonymsFor(form).values());
            }
            identities.add(AuditHmac.pseudonymFor(form));
        }
        identities.add(pseudonymForErasure(userId));
        identities.remove(userId);
        identities.remove(callerUserId);
        var ordered = new ArrayList<>(identities);
        ordered.add(userId);
        return ordered;
    }

    /**
     * The pseudonym this ledger writes for {@code userId} — for a record that has
     * to name a person who is not its actor (the subject of an administrative
     * action), so their raw id never enters the immutable ledger.
     */
    public String pseudonymOf(String userId) {
        return pseudonymForErasure(userId);
    }

    /** The event type of the compliance record a GDPR erasure writes. */
    public static final String GDPR_ERASURE_EVENT = "GDPR_ERASURE";

    /** Compliance records read per page, and at most, when looking one up. */
    static final int ERASURE_LOOKUP_PAGE_SIZE = 100;
    static final int ERASURE_LOOKUP_LIMIT = 2_000;

    /**
     * When this ledger last recorded a GDPR erasure of {@code userId}: the time of
     * the newest {@value #GDPR_ERASURE_EVENT} compliance record filed under one of
     * the pseudonyms an erasure can have named them by — the keyed pseudonym under
     * the signing key or any retired key still held, the unkeyed hash of earlier
     * releases, and {@code otherPseudonyms} — or empty when there is none.
     * <p>
     * An erasure writes that record whatever else it kept, so the ledger knows of
     * erasures no other record does: those run by a release that kept no
     * erased-subject record yet ({@code ErasedSubjects}). A record written under a
     * key this deployment no longer holds cannot be found.
     *
     * @param otherPseudonyms
     *            pseudonyms of {@code userId} this ledger does not derive itself
     *            (the per-deployment salted one, which erasure names the person by
     *            when the ledger does not sign); may be null
     * @throws RuntimeException
     *             the store could not be read: the answer is unknown, not "never"
     */
    public Optional<Instant> lastRecordedErasure(String userId, Collection<String> otherPseudonyms) {
        if (userId == null) {
            return Optional.empty();
        }
        Set<String> pseudonyms = new LinkedHashSet<>();
        for (String form : new LinkedHashSet<>(List.of(userId, erasureKey(userId)))) {
            if (keyring != null) {
                pseudonyms.addAll(keyring.keyedPseudonymsFor(form).values());
            }
            pseudonyms.add(AuditHmac.pseudonymFor(form));
        }
        if (otherPseudonyms != null) {
            pseudonyms.addAll(otherPseudonyms);
        }
        pseudonyms.remove(null);
        Instant latest = null;
        for (String pseudonym : pseudonyms) {
            Instant recorded = newestErasureRecord(pseudonym);
            if (recorded != null && (latest == null || recorded.isAfter(latest))) {
                latest = recorded;
            }
        }
        return Optional.ofNullable(latest);
    }

    /**
     * The time of the newest erasure record filed under {@code pseudonym}, or null.
     * The store answers newest first, so the first page holding one holds the
     * newest. A search that ends at the scan bound with every page full is
     * inconclusive and throws, it is not "none". Only an entry that names exactly
     * this pseudonym counts, whatever the store returned: another person's erasure
     * taken for this one's would have a rebuild pseudonymise decisions of somebody
     * who was never erased.
     */
    private Instant newestErasureRecord(String pseudonym) {
        for (int skip = 0; skip < ERASURE_LOOKUP_LIMIT; skip += ERASURE_LOOKUP_PAGE_SIZE) {
            List<AuditEntry> page = auditStore.getEntriesByTask(COMPLIANCE_TASK_ID, pseudonym, skip, ERASURE_LOOKUP_PAGE_SIZE);
            Instant newest = null;
            for (AuditEntry entry : page) {
                boolean erasure = entry.actions() != null && entry.actions().contains(GDPR_ERASURE_EVENT)
                        || entry.input() != null && GDPR_ERASURE_EVENT.equals(entry.input().get("eventType"));
                if (erasure && pseudonym.equals(entry.userId()) && entry.timestamp() != null
                        && (newest == null || entry.timestamp().isAfter(newest))) {
                    newest = entry.timestamp();
                }
            }
            if (newest != null || page.size() < ERASURE_LOOKUP_PAGE_SIZE) {
                return newest;
            }
        }
        // Every page up to the bound was full and held no erasure: the search was cut
        // short, not exhausted. Answering "none" would let a caller cache a negative
        // for a person who was erased, so the answer is unknown.
        throw new IllegalStateException("erasure lookup for a pseudonym is inconclusive: " + ERASURE_LOOKUP_LIMIT
                + " newer compliance records were scanned without reaching an erasure record");
    }

    /**
     * The keyed digest of a configuration change note for an administrative-action
     * record ({@link AuditHmac#noteDigest}), or {@code null} when there is no note
     * or the ledger does not sign: an unkeyed hash of a short note could be guessed
     * and would outlive the note's erasure.
     */
    public String noteDigest(String note, String changesetId) {
        if (note == null || note.isEmpty()) {
            return null;
        }
        AuditHmac.SigningKey signingKey = keyring != null ? keyring.signingKey() : null;
        return signingKey != null ? AuditHmac.noteDigest(note, changesetId, signingKey) : null;
    }

    /**
     * Whether a change note, as the change log holds it, is the one an
     * administrative-action record's {@code noteDigest} was computed from, under
     * the signing key or any retired key still accepted for verification.
     */
    public boolean noteDigestMatches(String note, String changesetId, String digest) {
        return keyring != null && AuditHmac.noteDigestMatches(note, changesetId, digest, keyring.verificationKeys());
    }

    /**
     * The pseudonym an erased user's rows carry: keyed under the current signing
     * key whenever the ledger signs (what the v5 signature covers), the unkeyed
     * hash otherwise.
     */
    private String pseudonymForErasure(String userId) {
        userId = erasureKey(userId);
        AuditHmac.SigningKey signingKey = keyring != null ? keyring.signingKey() : null;
        return signingKey != null ? AuditHmac.keyedPseudonymFor(userId, signingKey.pseudonymKey()) : AuditHmac.pseudonymFor(userId);
    }

    /**
     * Re-sign an entry whose HMAC this service verified, with the current key. The
     * agent signs the new HMAC afresh, unless the entry's agent signature is itself
     * the finding: one that does not verify, or none where its agent version signs
     * — a row forged by someone holding the HMAC key. A fresh signature would have
     * the agent vouch for a row it never signed, and remove the only trace of the
     * forgery; kept as it is, the entry reports the same verdict over its new HMAC.
     * Nor does it sign a row whose old signature nothing could check
     * ({@link AuditVerificationStatus#AGENT_KEY_UNAVAILABLE}): any Base64 in the
     * plain form 6.7.0 and earlier wrote would otherwise become a genuine
     * signature. Nor does a superseded key sign the redacted row, whether or not
     * its private half is still in the vault; a key that is only below the minimum
     * algorithm does, as it signs new entries of a deployed version. Whenever the
     * row ends up without the signature it had, {@link #redactAndReseal} records
     * that signature in the marker.
     *
     * @param agentStatus
     *            what {@link #agentSignatureStatus} found for the row before it was
     *            redacted. Computed by the caller, once, because the marker it
     *            builds first records it
     */
    AuditEntry reseal(AuditEntry entry, AuditVerificationStatus agentStatus) {
        AuditHmac.SigningKey signingKey = keyring != null ? keyring.signingKey() : null;
        if (signingKey == null) {
            return entry;
        }
        AuditEntry resealed = entry.withHmac(AuditHmac.computeHmac(entry, signingKey));
        return switch (agentStatus) {
            case AGENT_SIGNATURE_INVALID, AGENT_SIGNATURE_MISSING -> resealed;
            // Nothing could check the old signature, so nothing shows the agent vouched
            // for the row: it is dropped, being over the old HMAC, and not made afresh.
            case AGENT_KEY_UNAVAILABLE -> resealed.withAgentSignature(null);
            // A legacy key's signature did verify. A superseded key signs nothing new;
            // a key that is only below the minimum algorithm signs on, as it does for
            // new entries, so no verdict rests on a minimum that can be lowered again.
            case AGENT_KEY_LEGACY -> agentSigner.involvesSupersededKey(entry)
                    ? resealed.withAgentSignature(null)
                    : signAsAgent(resealed.withAgentSignature(null));
            default -> signAsAgent(resealed.withAgentSignature(null));
        };
    }

    /**
     * {@code renamed} with its content replaced by the redaction marker and
     * re-signed. When that leaves it without the agent signature {@code original}
     * carried, the marker records the signature itself, next to the HMAC it covers,
     * so that verification can still check it.
     */
    private AuditEntry redactAndReseal(AuditEntry original, AuditEntry renamed, AuditVerificationStatus before,
                                       AuditVerificationStatus agentBefore) {
        AuditEntry resealed = reseal(renamed.withPayload(redactionMarker(original.hmac(), before), null, null, null), agentBefore);
        AuditHmac.SigningKey signingKey = keyring != null ? keyring.signingKey() : null;
        if (original.agentSignature() == null || resealed.agentSignature() != null || signingKey == null) {
            return resealed;
        }
        Map<String, Object> marker = redactionMarker(original.hmac(), before);
        recordDroppedSignature(marker, original.agentSignature(), agentBefore);
        AuditEntry recorded = renamed.withPayload(marker, null, null, null).withAgentSignature(null);
        return recorded.withHmac(AuditHmac.computeHmac(recorded, signingKey));
    }

    /**
     * The agent-signature half of a verification, for a row whose HMAC verified:
     * {@link AuditVerificationStatus#VALID} when the signature verifies or none is
     * expected, otherwise the agent-signature status.
     * <p>
     * A store failure propagates: the signature may be the finding, it covers the
     * old HMAC and cannot be restored onto the new one, so rewriting the row
     * without it would erase that evidence for a transient outage. The row stays as
     * it was and the erasure can be retried.
     */
    private AuditVerificationStatus agentSignatureStatus(AuditEntry entry) {
        return withAgentSignature(entry, AuditVerificationStatus.VALID);
    }

    /**
     * The map that replaces a redacted entry's {@code input}. It names the HMAC the
     * row carried before, so an auditor holding an earlier copy of the row can
     * match the two, and the verification result at the time of redaction. The
     * marker is inside the payload the new HMAC covers. When the reseal drops the
     * row's agent signature, {@link #recordDroppedSignature} adds it.
     */
    private static Map<String, Object> redactionMarker(String originalHmac, AuditVerificationStatus before) {
        var details = new LinkedHashMap<String, Object>();
        details.put("reason", "GDPR Art. 17 erasure");
        details.put("redactedAt", Instant.now().truncatedTo(AuditHmac.SIGNED_TIMESTAMP_PRECISION).toString());
        details.put("redactedFields", List.of("input", "output", "llmDetail", "toolCalls"));
        if (originalHmac != null) {
            details.put(MARKER_ORIGINAL_HMAC, originalHmac);
        }
        if (before != null) {
            details.put("integrityBeforeRedaction", before.name());
        }
        var marker = new LinkedHashMap<String, Object>();
        marker.put(REDACTION_MARKER_KEY, details);
        return marker;
    }

    /**
     * Adds to {@code marker} the agent signature the redaction drops, what its
     * check found and why it is gone. The signature covers the HMAC the marker
     * names, so it remains checkable; it carries no personal data.
     */
    @SuppressWarnings("unchecked")
    static void recordDroppedSignature(Map<String, Object> marker, String signature, AuditVerificationStatus agentBefore) {
        var details = (Map<String, Object>) marker.get(REDACTION_MARKER_KEY);
        details.put(MARKER_AGENT_SIGNATURE_BEFORE, agentBefore.name());
        details.put(MARKER_AGENT_SIGNATURE_DROPPED, agentSignatureDropReason(agentBefore));
        details.put(MARKER_ORIGINAL_AGENT_SIGNATURE, signature);
    }

    /**
     * Why {@link #reseal} left a redacted row without the agent signature it
     * carried, which covered the HMAC the redaction replaced.
     */
    static String agentSignatureDropReason(AuditVerificationStatus agentBefore) {
        if (agentBefore == AuditVerificationStatus.AGENT_KEY_LEGACY) {
            return "It verified under a legacy key and no new signature was made: a superseded key signs nothing new.";
        }
        if (agentBefore == AuditVerificationStatus.AGENT_KEY_UNAVAILABLE) {
            return "It could not be checked: the key that made it is no longer available.";
        }
        return "It covered the HMAC this redaction replaced, and no new signature could be made.";
    }

    /**
     * The marker of a redacted row that records a dropped agent signature, or
     * {@code null}.
     */
    private static Map<?, ?> retainedSignatureMarker(AuditEntry entry) {
        return entry.input() != null && entry.input().get(REDACTION_MARKER_KEY) instanceof Map<?, ?> marker
                && marker.containsKey(MARKER_ORIGINAL_AGENT_SIGNATURE) ? marker : null;
    }

    /** Marker field: the HMAC the row had before the redaction. */
    static final String MARKER_ORIGINAL_HMAC = "originalHmac";

    /** Marker field: what the agent-signature check found before redaction. */
    static final String MARKER_AGENT_SIGNATURE_BEFORE = "agentSignatureBeforeRedaction";

    /** Marker field: why the redaction dropped the agent signature. */
    static final String MARKER_AGENT_SIGNATURE_DROPPED = "agentSignatureDropped";

    /** Marker field: the dropped agent signature, over the original HMAC. */
    static final String MARKER_ORIGINAL_AGENT_SIGNATURE = "originalAgentSignature";

    /** Whether an entry already carries the redaction marker. */
    public static boolean isRedacted(AuditEntry entry) {
        return entry.input() != null && entry.input().get(REDACTION_MARKER_KEY) instanceof Map<?, ?>;
    }

    private static boolean isComplianceRecord(AuditEntry entry) {
        return COMPLIANCE_TASK_ID.equals(entry.taskId()) || ADMIN_ACTION_TASK_ID.equals(entry.taskId());
    }

    /**
     * The entry with its agent's signature when
     * {@code eddi.audit.agent-signing-enabled} is on and the agent version that
     * produced it signs; see {@link AuditAgentSigner}. Null only for a service
     * built without CDI.
     */
    private AuditEntry signAsAgent(AuditEntry entry) {
        return agentSigningEnabled && agentSigner != null ? agentSigner.sign(defaultTenantId, entry) : entry;
    }

    /**
     * Chain positions this node handed out to entries that never reached the store
     * (a full queue on the retry path, or a batch dead-lettered after
     * {@code MAX_FLUSH_RETRIES} consecutive store failures).
     * <p>
     * Without this, the back-pressure protection manufactures the tamper verdict:
     * the missing numbers look exactly like deleted rows to
     * {@code /auditstore/verify}. A gap listed here is attributable to the ledger
     * itself and is reported as {@code ChainStatus.INCOMPLETE} rather than
     * {@code BROKEN}.
     * <p>
     * Node-local and non-persistent by design — it is an <em>exculpatory</em>
     * record, so losing it on restart or on another cluster node can only make the
     * verdict stricter, never laxer. The dead-letter sink (NATS or the JSONL file)
     * remains the durable evidence.
     *
     * @param conversationId
     *            the conversation to ask about
     * @return the undelivered positions, or an empty set
     */
    public Set<Long> undeliveredSequences(String conversationId) {
        if (conversationId == null) {
            return Set.of();
        }
        UnaryOperator<String> storableText = auditStore.storableText();
        Set<Long> tracked = undelivered.get(storableText == null ? conversationId : storableText.apply(conversationId));
        return tracked == null ? Set.of() : Set.copyOf(tracked);
    }

    /**
     * Remember the chain positions of entries that are being abandoned. Bounded by
     * {@link #MAX_TRACKED_UNDELIVERED}; past that the drops go unattributed and the
     * verifier reports them as {@code BROKEN} (fail-strict).
     */
    private void recordUndelivered(List<AuditEntry> entries) {
        for (AuditEntry entry : entries) {
            if (entry == null || entry.conversationId() == null || entry.sequence() == AuditEntry.UNSEQUENCED) {
                continue;
            }
            if (undeliveredTracked.get() >= MAX_TRACKED_UNDELIVERED) {
                LOGGER.errorv("Undelivered-sequence table is full ({0}) — further dropped audit entries cannot be "
                        + "distinguished from deleted ones by /auditstore/verify", MAX_TRACKED_UNDELIVERED);
                return;
            }
            if (undelivered.computeIfAbsent(entry.conversationId(), id -> ConcurrentHashMap.newKeySet()).add(entry.sequence())) {
                undeliveredTracked.incrementAndGet();
            }
        }
    }

    // ==================== Visible for Testing ====================

    int getQueueSize() {
        return queueSize.get();
    }

    /**
     * The period the flush task actually runs at, after the constructor has
     * replaced an unusable configured value with
     * {@link #DEFAULT_FLUSH_INTERVAL_SECONDS}.
     */
    int getFlushIntervalSeconds() {
        return flushIntervalSeconds;
    }

    /** Conversations currently holding a sequence counter. */
    int getTrackedConversationCount() {
        return conversationSequences.size();
    }

    /**
     * How many eviction scans found nothing to evict. The barrier exists so this
     * stays near-constant under a full table of live conversations rather than
     * growing once per submit, which is what the test asserts.
     */
    long getFutileEvictionScans() {
        return futileEvictionScans.get();
    }

    byte[] getHmacKey() {
        AuditHmac.SigningKey signingKey = keyring != null ? keyring.signingKey() : null;
        return signingKey != null ? signingKey.hmacKey() : null;
    }

    // ==================== Private Helpers ====================

    /**
     * Scrub potential secrets from string values in the entry's maps, and stamp an
     * id if the caller did not supply one.
     * <p>
     * The id has to be minted exactly once, here, because it is the conflict key
     * both stores' idempotent single-entry inserts rest on ({@code ON CONFLICT (id)
     * DO NOTHING}, {@code E11000} tolerated). {@code PostgresAuditStore} used to
     * mint one per <em>attempt</em> instead, so a null-id entry that landed in an
     * aborted batch was inserted a second time under a different primary key by the
     * per-entry retry — and a duplicate sequence is graded {@code BROKEN}, exactly
     * like a deletion. Stamping before the HMAC is computed also keeps the id
     * inside what the signature covers.
     */
    private static AuditEntry scrubSecrets(AuditEntry entry) {
        String id = entry.id() != null ? entry.id() : UUID.randomUUID().toString();
        return new AuditEntry(id, entry.conversationId(), entry.agentId(), entry.agentVersion(), entry.userId(), entry.environment(),
                entry.stepIndex(), entry.taskId(), entry.taskType(), entry.taskIndex(), entry.durationMs(), scrubMap(entry.input()),
                scrubMap(entry.output()), scrubMap(entry.llmDetail()), scrubMap(entry.toolCalls()), entry.actions(), entry.cost(), entry.timestamp(),
                null, // HMAC not yet computed
                null, // agentSignature
                entry.sequence());
    }

    private static Map<String, Object> scrubMap(Map<String, Object> map) {
        if (map == null || map.isEmpty())
            return map;

        Map<String, Object> scrubbed = new LinkedHashMap<>(map.size());
        for (Map.Entry<String, Object> e : map.entrySet()) {
            scrubbed.put(e.getKey(), scrubValue(e.getValue()));
        }
        return scrubbed;
    }

    @SuppressWarnings("unchecked")
    private static Object scrubValue(Object value) {
        if (value instanceof String s) {
            return SecretRedactionFilter.redact(s);
        } else if (value instanceof Map<?, ?> nested) {
            return scrubMap((Map<String, Object>) nested);
        } else if (value instanceof List<?> list) {
            return list.stream().map(AuditLedgerService::scrubValue).toList();
        }
        return value;
    }

    /**
     * Write dropped entries to a dead-letter destination. Tries NATS JetStream
     * first (when nats profile is active and connection is available), falls back
     * to a local file-based dead-letter log.
     */
    private void writeToDeadLetter(List<AuditEntry> entries) {
        writeToDeadLetter(entries, entry -> null);
    }

    /**
     * Dead-letters entries the store refused individually, each with the reason in
     * its record.
     */
    private void deadLetterRejected(List<RejectedEntry> rejected) {
        if (rejected.isEmpty()) {
            return;
        }
        LOGGER.errorv("Dead-lettering {0} audit entries the store refused on their own; the rest of their batch was stored", rejected.size());
        droppedCounter.increment(rejected.size());
        retainUndelivered(deliverRejected(rejected));
    }

    /**
     * Writes the records of refused entries and answers those neither sink
     * accepted.
     */
    private List<RejectedEntry> deliverRejected(List<RejectedEntry> rejected) {
        Map<AuditEntry, String> reasons = new IdentityHashMap<>();
        List<AuditEntry> entries = new ArrayList<>(rejected.size());
        for (RejectedEntry r : rejected) {
            reasons.put(r.entry(), r.reason());
            entries.add(r.entry());
        }
        Set<AuditEntry> notWritten = Collections.newSetFromMap(new IdentityHashMap<>());
        notWritten.addAll(writeToDeadLetter(entries, reasons::get));
        if (notWritten.isEmpty()) {
            return List.of();
        }
        List<RejectedEntry> undelivered = new ArrayList<>(notWritten.size());
        for (RejectedEntry r : rejected) {
            if (notWritten.contains(r.entry())) {
                undelivered.add(r);
            }
        }
        return undelivered;
    }

    /**
     * Holds refused entries whose dead-letter record was not accepted, so the next
     * flush offers them to the sink again. The store will refuse them again (their
     * content is the problem), so they are not put back on the queue; they wait
     * here until a sink takes them. Beyond {@link #MAX_PENDING_DEAD_LETTERS} an
     * entry is lost, and its identity is logged at ERROR.
     */
    private void retainUndelivered(List<RejectedEntry> undelivered) {
        for (RejectedEntry r : undelivered) {
            if (pendingDeadLetters.size() < MAX_PENDING_DEAD_LETTERS) {
                pendingDeadLetters.add(r);
            } else {
                AuditEntry e = r.entry();
                LOGGER.errorv("Audit entry {0} (conversation {1}, sequence {2}) was refused by the store and no dead-letter sink accepted it; "
                        + "{3} entries are already waiting for the sink, so it is lost", sanitize(e.id()), sanitize(e.conversationId()),
                        e.sequence(), MAX_PENDING_DEAD_LETTERS);
            }
        }
        if (!pendingDeadLetters.isEmpty()) {
            LOGGER.errorv("{0} refused audit entries are held until a dead-letter sink accepts them", pendingDeadLetters.size());
        }
    }

    /**
     * Offers the first {@code count} held refused entries to the sink again. An
     * erasure that landed while they waited applies to them as it does at drain
     * time. Preparing an entry can fail (re-signing a redacted entry verifies it
     * first, and that can throw when the agent's key cannot be read): such an entry
     * stays held as it was, never offered unredacted, and the others go on. If the
     * erasure applied when it failed, the entry keeps that obligation itself, so
     * the erasure mark expiring later cannot make it deliverable unredacted.
     * Nothing escapes to {@link #flush()}, whose scheduled task would otherwise
     * stop running.
     */
    private void retryPendingDeadLetters(int count) {
        int n = Math.min(count, pendingDeadLetters.size());
        if (n == 0) {
            return;
        }
        List<RejectedEntry> held = pendingDeadLetters.subList(0, n);
        List<RejectedEntry> pending = new ArrayList<>(n);
        List<RejectedEntry> unprepared = new ArrayList<>();
        for (RejectedEntry r : held) {
            // Decided before the attempt: the user-level mark can expire while this entry
            // waits, but an entry whose preparation failed while it applied still owes it.
            boolean owed = r.erasureOwed() || erasureApplies(r.entry());
            try {
                AuditEntry prepared = r.erasureOwed()
                        ? rewriteForErasure(r.entry(), erasureKey(r.entry().userId()), true)
                        : pseudonymiseIfErased(r.entry(), true);
                pending.add(new RejectedEntry(prepared, r.reason()));
            } catch (RuntimeException e) {
                unprepared.add(owed ? r.owingErasure() : r);
                AuditEntry entry = r.entry();
                LOGGER.errorv("Could not prepare held audit entry {0} (conversation {1}, sequence {2}) for the dead-letter sink ({3}); "
                        + "it stays held", sanitize(entry.id()), sanitize(entry.conversationId()), entry.sequence(), e.getMessage());
            }
        }
        held.clear();
        pendingDeadLetters.addAll(0, unprepared);
        if (pending.isEmpty()) {
            return;
        }
        try {
            retainUndelivered(deliverRejected(pending));
        } catch (RuntimeException e) {
            LOGGER.errorv("Offering {0} held audit entries to the dead-letter sink failed ({1}); they stay held", pending.size(), e.getMessage());
            retainUndelivered(pending);
        }
    }

    /** Refused entries still waiting for a dead-letter sink (tests). */
    int getPendingDeadLetterCount() {
        return pendingDeadLetters.size();
    }

    /**
     * @return the entries neither the cluster stream nor the file accepted (empty
     *         when every record was written)
     */
    private List<AuditEntry> writeToDeadLetter(List<AuditEntry> entries, Function<AuditEntry, String> reasonOf) {
        // These entries already own a chain position, so their absence from the
        // store is a real gap. Remember it, so the verification endpoint can say
        // "this ledger never persisted these" instead of "someone deleted them".
        recordUndelivered(entries);

        // Cluster mode: the shared dead-letter stream, readable from every node.
        if (clusterSupport != null && clusterSupport.isClustered()) {
            int published = 0;
            for (AuditEntry entry : entries) {
                if (!clusterSupport.publishDeadLetter(serializeDeadLetterEntry(entry, "audit_dead_letter", reasonOf.apply(entry)))) {
                    break;
                }
                published++;
            }
            if (published == entries.size()) {
                LOGGER.infov("Published {0} audit dead-letter entries to the cluster dead-letter stream", entries.size());
                return List.of();
            }
            LOGGER.warn("Cluster dead-letter stream unavailable — writing the audit dead letters to the file instead");
            entries = entries.subList(published, entries.size());
        }

        // Fallback: file-based dead-letter log
        try {
            Path dlPath = Path.of(deadLetterPath);
            // StandardOpenOption.CREATE creates the file, never its parent — and the
            // default path's parent does not exist in the shipped container image.
            Path parent = dlPath.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            // One line at a time, each encoded leniently: a malformed character (an
            // unpaired surrogate in a payload) becomes U+FFFD in that line instead of
            // throwing, so it can neither lose the lines after it nor itself. A record
            // that cannot be serialised is skipped before any of its bytes are written.
            List<AuditEntry> notWritten = new ArrayList<>();
            List<AuditEntry> serialised = new ArrayList<>(entries.size());
            List<byte[]> records = new ArrayList<>(entries.size());
            for (AuditEntry entry : entries) {
                try {
                    records.add(lenientUtf8(serializeDeadLetterEntry(entry, null, reasonOf.apply(entry)) + "\n"));
                    serialised.add(entry);
                } catch (RuntimeException e) {
                    notWritten.add(entry);
                    LOGGER.errorv("Could not write audit entry {0} (conversation {1}, sequence {2}) to the dead-letter log: {3}",
                            sanitize(entry.id()), sanitize(entry.conversationId()), entry.sequence(), e.getMessage());
                }
            }
            if (!records.isEmpty()) {
                DeadLetterAppend appended;
                try (FileChannel channel = FileChannel.open(dlPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                    appended = appendDeadLetterRecords(channel, records, deadLetterTailTorn);
                }
                deadLetterTailTorn = appended.tailTorn();
                for (int i : appended.notWritten()) {
                    AuditEntry entry = serialised.get(i);
                    notWritten.add(entry);
                    LOGGER.errorv("Could not write audit entry {0} (conversation {1}, sequence {2}) to the dead-letter log", sanitize(entry.id()),
                            sanitize(entry.conversationId()), entry.sequence());
                }
            }
            LOGGER.infov("Wrote {0} of {1} entries to dead-letter log: {2}", entries.size() - notWritten.size(), entries.size(),
                    dlPath.toAbsolutePath());
            return notWritten;
        } catch (Exception e) {
            LOGGER.errorv("Failed to write to dead-letter log: {0}", e.getMessage());
            return entries;
        }
    }

    /**
     * The dead-letter file ends in the partial bytes of a record whose write failed
     * and that could not be cut off again: the next record written there starts on
     * a new line, so the fragment stays a line of its own instead of running into
     * the record appended after it. Only touched by the flush, which is
     * synchronized.
     */
    private boolean deadLetterTailTorn;

    /**
     * What {@link #appendDeadLetterRecords} wrote.
     *
     * @param notWritten
     *            indexes of the records not confirmed as written, in order
     * @param tailTorn
     *            whether the file now ends in a partial record
     */
    record DeadLetterAppend(List<Integer> notWritten, boolean tailTorn) {
    }

    /**
     * Appends each record (a complete line) to {@code channel}, keeping record
     * boundaries intact. A write that fails part-way is cut back to where its
     * record began, and the next record goes on. When the cut fails as well, the
     * file ends in a fragment, so nothing more is written through this channel:
     * that record and every one after it are reported not written, and the next
     * write starts with a line break ({@code tailTorn}).
     */
    static DeadLetterAppend appendDeadLetterRecords(SeekableByteChannel channel, List<byte[]> records, boolean tailTorn) {
        List<Integer> notWritten = new ArrayList<>();
        if (tailTorn) {
            try {
                writeFully(channel, new byte[]{'\n'});
            } catch (IOException e) {
                addRange(notWritten, 0, records.size());
                return new DeadLetterAppend(notWritten, true);
            }
        }
        for (int i = 0; i < records.size(); i++) {
            long start;
            try {
                start = channel.size();
            } catch (IOException e) {
                addRange(notWritten, i, records.size());
                return new DeadLetterAppend(notWritten, false);
            }
            try {
                writeFully(channel, records.get(i));
            } catch (IOException e) {
                notWritten.add(i);
                try {
                    channel.truncate(start);
                } catch (IOException cut) {
                    addRange(notWritten, i + 1, records.size());
                    return new DeadLetterAppend(notWritten, true);
                }
            }
        }
        return new DeadLetterAppend(notWritten, false);
    }

    private static void addRange(List<Integer> into, int from, int to) {
        for (int i = from; i < to; i++) {
            into.add(i);
        }
    }

    private static void writeFully(SeekableByteChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    /**
     * Serializes a dead-letter record as a JSON string using Jackson for correct
     * escaping of all field values.
     * <p>
     * The record carries the <em>whole</em> entry, not a five-field summary. The
     * summary was neither replayable nor the "durable evidence"
     * {@link #undeliveredSequences} rests its INCOMPLETE-not-BROKEN verdict on:
     * with no {@code sequence} in it, an operator who restarted after a dead-letter
     * event had no way to prove which positions the ledger itself dropped, so every
     * self-inflicted gap read as {@code BROKEN} forever — and the audit content,
     * the HMAC and the agent signature were gone outright.
     * <p>
     * Fields are written individually rather than by serializing the record, so the
     * output does not depend on the injected mapper having a JSR-310 module
     * registered. {@code timestamp} keeps its original meaning — the moment the
     * record was abandoned — and the entry's own timestamp is
     * {@code entryTimestamp} so existing sink consumers keep reading what they read
     * before.
     *
     * @param entry
     *            the audit entry to serialize
     * @param type
     *            optional type field (e.g. "audit_dead_letter" for NATS), null for
     *            file output
     * @return JSON string
     */
    String serializeDeadLetterEntry(AuditEntry entry, String type) {
        return serializeDeadLetterEntry(entry, type, null);
    }

    /**
     * As {@link #serializeDeadLetterEntry(AuditEntry, String)}, with the reason the
     * entry is being dead-lettered when it is known (the store refused it on its
     * own content); written as {@code reason}, absent otherwise.
     */
    String serializeDeadLetterEntry(AuditEntry entry, String type, String reason) {
        Map<String, Object> dlMap = metadataOnlyDeadLetterRecord(entry, type);
        if (reason != null) {
            dlMap.put("reason", reason);
        }
        // userId, input and output make the sink a personal-data location that the
        // GDPR erasure cascade does not reach — deliberately, because without them
        // the record is neither replayable nor evidence of what was lost. See
        // docs/gdpr-compliance.md, "The audit dead-letter sink holds personal data".
        dlMap.put("userId", entry.userId());
        dlMap.put("actions", entry.actions());
        dlMap.put("input", entry.input());
        dlMap.put("output", entry.output());
        dlMap.put("llmDetail", entry.llmDetail());
        dlMap.put("toolCalls", entry.toolCalls());

        try {
            return escapeUnpairedSurrogates(objectMapper.writeValueAsString(dlMap));
        } catch (JsonProcessingException e) {
            // Degrade to the metadata, do not vanish. The entry most likely to reach
            // this branch is the one carrying a payload Jackson cannot render — which
            // is also the one the store most likely rejected, so it is exactly the
            // entry an operator needs to attribute a chain gap and to replay. The old
            // {"error":"serialization_failed"} threw away its id, sequence and
            // conversationId along with the payload that caused the failure, leaving
            // the gap indistinguishable from a deletion.
            LOGGER.errorv("Jackson serialization failed for dead-letter entry {0}: {1} — writing metadata only",
                    sanitize(entry.id()), e.getMessage());
            return serializeMetadataOnly(entry, type, reason, e);
        }
    }

    /**
     * JSON text with every unpaired UTF-16 surrogate written as its six-character
     * JSON escape (backslash, u, four hex digits) instead of the raw code unit; the
     * same instance when there is none. Jackson writes the raw unit, which no UTF-8
     * encoder can represent: the lenient one below would turn it into U+FFFD, and
     * the record would no longer carry the value the HMAC was computed over. The
     * escape is plain ASCII, so the line is valid UTF-8, and a JSON parser reading
     * it back restores the original code unit, so a replayed entry verifies. Raw
     * surrogates can only occur inside JSON strings (every structural character is
     * ASCII), where the escape is legal, and never as part of an existing escape.
     */
    static String escapeUnpairedSurrogates(String json) {
        int length = json.length();
        StringBuilder out = null;
        for (int i = 0; i < length; i++) {
            char c = json.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < length && Character.isLowSurrogate(json.charAt(i + 1))) {
                if (out != null) {
                    out.append(c).append(json.charAt(i + 1));
                }
                i++;
            } else if (Character.isSurrogate(c)) {
                if (out == null) {
                    out = new StringBuilder(length + 8).append(json, 0, i);
                }
                out.append(String.format("\\u%04X", (int) c));
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? json : out.toString();
    }

    /**
     * UTF-8 bytes of {@code text} that cannot fail on content: a malformed or
     * unmappable character is written as U+FFFD. {@code Files.write} of a line list
     * uses a strict encoder and threw on the first unpaired surrogate.
     */
    static byte[] lenientUtf8(String text) {
        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE).replaceWith(new byte[]{(byte) 0xEF, (byte) 0xBF, (byte) 0xBD});
        try {
            ByteBuffer encoded = encoder.encode(CharBuffer.wrap(text));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException e) {
            // not reachable with REPLACE; keep the line rather than lose it
            return text.getBytes(StandardCharsets.UTF_8);
        }
    }

    /**
     * The entry with every identifier the canonical form reads replaced by what the
     * store will hold for it, see {@link IAuditStore#storableText()}. The same
     * instance when nothing changes.
     */
    static AuditEntry withStorableIdentifiers(AuditEntry entry, UnaryOperator<String> storable) {
        String id = storable.apply(entry.id());
        String conversationId = storable.apply(entry.conversationId());
        String agentId = storable.apply(entry.agentId());
        String userId = storable.apply(entry.userId());
        String environment = storable.apply(entry.environment());
        String taskId = storable.apply(entry.taskId());
        String taskType = storable.apply(entry.taskType());
        if (Objects.equals(id, entry.id()) && Objects.equals(conversationId, entry.conversationId()) && Objects.equals(agentId, entry.agentId())
                && Objects.equals(userId, entry.userId()) && Objects.equals(environment, entry.environment())
                && Objects.equals(taskId, entry.taskId()) && Objects.equals(taskType, entry.taskType())) {
            return entry;
        }
        return new AuditEntry(id, conversationId, agentId, entry.agentVersion(), userId, environment, entry.stepIndex(), taskId, taskType,
                entry.taskIndex(), entry.durationMs(), entry.input(), entry.output(), entry.llmDetail(), entry.toolCalls(), entry.actions(),
                entry.cost(), entry.timestamp(), entry.hmac(), entry.agentSignature(), entry.sequence());
    }

    /**
     * The entry with every string of its (already normalised) payload, map keys
     * included, replaced by what the store will hold for it. The same instance when
     * nothing changes.
     */
    @SuppressWarnings("unchecked")
    static AuditEntry withStorablePayload(AuditEntry entry, UnaryOperator<String> storable) {
        Map<String, Object> input = (Map<String, Object>) storableValue(entry.input(), storable);
        Map<String, Object> output = (Map<String, Object>) storableValue(entry.output(), storable);
        Map<String, Object> llmDetail = (Map<String, Object>) storableValue(entry.llmDetail(), storable);
        Map<String, Object> toolCalls = (Map<String, Object>) storableValue(entry.toolCalls(), storable);
        List<String> actions = (List<String>) storableValue(entry.actions(), storable);
        if (input == entry.input() && output == entry.output() && llmDetail == entry.llmDetail() && toolCalls == entry.toolCalls()
                && actions == entry.actions()) {
            return entry;
        }
        return new AuditEntry(entry.id(), entry.conversationId(), entry.agentId(), entry.agentVersion(), entry.userId(), entry.environment(),
                entry.stepIndex(), entry.taskId(), entry.taskType(), entry.taskIndex(), entry.durationMs(), input, output, llmDetail, toolCalls,
                actions, entry.cost(), entry.timestamp(), entry.hmac(), entry.agentSignature(), entry.sequence());
    }

    /**
     * {@code value} with {@code storable} applied to every String in it (map keys
     * too), descending into Maps and Lists; the same instance when nothing changes.
     * Anything else (numbers, booleans, null) is returned as it is: after
     * normalisation that is all a payload can contain.
     */
    private static Object storableValue(Object value, UnaryOperator<String> storable) {
        if (value instanceof String s) {
            String replaced = storable.apply(s);
            return s.equals(replaced) ? s : replaced;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> result = null;
            int index = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                Object key = storableValue(e.getKey(), storable);
                Object nested = storableValue(e.getValue(), storable);
                if (result == null && (key != e.getKey() || nested != e.getValue())) {
                    // first change: copy what came before, in order
                    result = new LinkedHashMap<>(map.size());
                    int copied = 0;
                    for (Map.Entry<?, ?> before : map.entrySet()) {
                        if (copied++ == index) {
                            break;
                        }
                        result.put(before.getKey(), before.getValue());
                    }
                }
                if (result != null) {
                    result.put(key, nested);
                }
                index++;
            }
            return result == null ? value : result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = null;
            for (int i = 0; i < list.size(); i++) {
                Object element = list.get(i);
                Object replaced = storableValue(element, storable);
                if (result == null && replaced != element) {
                    result = new ArrayList<>(list.subList(0, i));
                }
                if (result != null) {
                    result.add(replaced);
                }
            }
            return result == null ? value : result;
        }
        return value;
    }

    /**
     * The fixed-shape half of a dead-letter record: identity, chain position and
     * signatures. Everything here is a String, a number or null, so it cannot fail
     * to serialize — which is what makes it a usable fallback for the payload half.
     */
    private Map<String, Object> metadataOnlyDeadLetterRecord(AuditEntry entry, String type) {
        Map<String, Object> dlMap = new LinkedHashMap<>();
        if (type != null) {
            dlMap.put("type", type);
        }
        dlMap.put("timestamp", Instant.now().toString());
        dlMap.put("conversationId", entry.conversationId());
        dlMap.put("agentId", entry.agentId());
        dlMap.put("taskId", entry.taskId());
        dlMap.put("taskType", entry.taskType());
        dlMap.put("id", entry.id());
        dlMap.put("sequence", entry.sequence());
        dlMap.put("agentVersion", entry.agentVersion());
        dlMap.put("environment", entry.environment());
        dlMap.put("stepIndex", entry.stepIndex());
        dlMap.put("taskIndex", entry.taskIndex());
        dlMap.put("durationMs", entry.durationMs());
        dlMap.put("cost", entry.cost());
        dlMap.put("entryTimestamp", entry.timestamp() != null ? entry.timestamp().toString() : null);
        dlMap.put("hmac", entry.hmac());
        dlMap.put("agentSignature", entry.agentSignature());
        return dlMap;
    }

    /**
     * The last-resort record: everything except the payload maps, plus a marker
     * naming why the payload is missing. Still carries the id, the sequence and the
     * conversation, which is what {@link #undeliveredSequences} needs to grade the
     * gap {@code INCOMPLETE} rather than {@code BROKEN}, and what a replay needs to
     * find the turn again.
     */
    private String serializeMetadataOnly(AuditEntry entry, String type, String reason, JsonProcessingException cause) {
        Map<String, Object> dlMap = metadataOnlyDeadLetterRecord(entry, type);
        if (reason != null) {
            dlMap.put("reason", reason);
        }
        dlMap.put("userId", entry.userId());
        dlMap.put("actions", entry.actions());
        dlMap.put("payloadError", "serialization_failed: " + cause.getOriginalMessage());
        try {
            return escapeUnpairedSurrogates(objectMapper.writeValueAsString(dlMap));
        } catch (JsonProcessingException e) {
            // Absolute fallback — should never happen, every value above is a String,
            // a number or null. Do NOT embed entry fields here by hand: we'd
            // reintroduce the escaping bug Jackson is used to avoid.
            LOGGER.errorv("Jackson serialization failed even for the dead-letter metadata: {0}", e.getMessage());
            return "{\"error\":\"serialization_failed\"}";
        }
    }
}
