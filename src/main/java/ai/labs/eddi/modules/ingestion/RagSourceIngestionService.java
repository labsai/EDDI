/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.EmbeddingParameters;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.runtime.internal.CronParser;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PendingCleanup;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkCounts;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.RunStore;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore.StoredFile;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.utils.LogSanitizer;
import dev.langchain4j.exception.UnsupportedFeatureException;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Runs a knowledge base's ingestion sources, on demand or on a cron, and keeps
 * their schedules in step with their configuration.
 *
 * <p>
 * A thin layer over {@link IngestionPipeline}: it decides <em>when</em> and
 * <em>on which thread</em>, never <em>what</em>.
 */
@ApplicationScoped
public class RagSourceIngestionService {

    private static final Logger LOGGER = Logger.getLogger(RagSourceIngestionService.class);

    /**
     * For a removal whose cause may be a grant that could not be checked: then
     * nobody is asked to open it.
     */
    public static final String CHECK_ACCESS_LIST = " If the server log says that the vault, or the access list of the store's secret, "
            + "could not be checked, and it stays so, an administrator looks at that secret's access list.";

    /**
     * Follows every sentence that asks to open a store secret's grant: maintenance
     * runs for no agent, so only a grant open to every agent covers it.
     */
    public static final String NARROW_GRANT_AGAIN = " The global variables in the store's parameters must still lead to the store the "
            + "vectors are in. Narrow the grant again once they are removed and nothing else waits for the same secret: while it is open, "
            + "every agent that names the secret can use it.";

    /** Ceiling on how long a preview may block its caller. */
    private static final int PREVIEW_TIME_BUDGET_MINUTES = 2;

    /** Scheduled runs are not a user's action. */
    private static final String SCHEDULE_USER_ID = "system:scheduler";

    /**
     * How many schedules the startup repair reads per page, and how many pages it
     * is willing to walk. Both stores page this listing deterministically (sorted
     * by {@code createdAt} then id), so the walk cannot skip or repeat a row.
     */
    static final int REPAIR_PAGE_SIZE = 500;

    static final int REPAIR_MAX_PAGES = 40;

    /**
     * How many owed cleanups the startup sweep retries — see
     * {@link #retryAllPendingCleanups()}.
     */
    static final int PENDING_CLEANUP_SWEEP_LIMIT = 500;

    private final IngestionPipeline pipeline;
    private final IIngestionStateStore stateStore;
    private final IScheduleStore scheduleStore;
    private final IRagStore ragStore;
    private final IIngestedFileStore fileStore;
    /**
     * Serializes the knowledge base and source of a refused cleanup, so it can be
     * retried after the configuration no longer lists the source.
     */
    private final IJsonSerialization jsonSerialization;

    /**
     * Whether the startup repair below runs. There to be turned off, not tuned —
     * see {@link #repairUnarmedSchedules()}.
     */
    @ConfigProperty(name = "eddi.rag.ingestion.schedule-repair.enabled", defaultValue = "true")
    boolean scheduleRepairEnabled = true;

    /**
     * The zone the poller reads a schedule's cron in when the row does not name
     * one. Read here so the startup repair below can compute a first fire the
     * poller will agree with — see {@link #armIfUnarmed}.
     */
    @ConfigProperty(name = "eddi.schedule.default-timezone", defaultValue = "UTC")
    String defaultTimeZone = RagIngestionSchedules.ZONE.getId();

    /**
     * The shortest interval the schedule API accepts, applied to ingestion crons
     * too. Their schedules are written straight to the store rather than through
     * that API, so without this an operator's minimum held for every schedule but
     * these.
     */
    @ConfigProperty(name = "eddi.schedule.min-interval-seconds", defaultValue = "60")
    long minIntervalSeconds = 60;

    @Inject
    public RagSourceIngestionService(IngestionPipeline pipeline, IIngestionStateStore stateStore,
            IScheduleStore scheduleStore, IRagStore ragStore, IIngestedFileStore fileStore,
            IJsonSerialization jsonSerialization) {
        this.pipeline = pipeline;
        this.stateStore = stateStore;
        this.scheduleStore = scheduleStore;
        this.ragStore = ragStore;
        this.fileStore = fileStore;
        this.jsonSerialization = jsonSerialization;
        // Asked again by every run under its claim, for the store it acquired.
        pipeline.useRemovalGate(this::requireNoConflictAt);
        pipeline.useMediaPolicy(this::currentMediaPermit);
    }

    /**
     * Renews the claims an owed removal runs under — see
     * {@link MaintenanceClaimLease}.
     */
    private MaintenanceClaimLease.Heartbeat heartbeat = MaintenanceClaimLease.SCHEDULED;

    private final Clock clock = Clock.systemUTC();

    /**
     * Starts an owed removal's retry off the caller's thread. A run's admission
     * asks for the retry; the vector store's delete can be slow and must not hold
     * the request, or the scheduled fire, that asked.
     */
    private volatile Consumer<Runnable> cleanupDispatcher = task -> Thread.ofVirtual().name("rag-pending-cleanup").start(task);

    /**
     * The cleanups with a dispatched retry in flight, so a hammered endpoint starts
     * one each.
     */
    private final Set<String> dispatchedCleanups = ConcurrentHashMap.newKeySet();

    /** Replaces the dispatch of a retry — for tests, which run it inline. */
    void useCleanupDispatcher(Consumer<Runnable> dispatcher) {
        this.cleanupDispatcher = dispatcher;
    }

    /**
     * Replaces the scheduler of the claims' heartbeats — for tests, which drive the
     * renewals themselves rather than wait for them.
     */
    void useHeartbeat(MaintenanceClaimLease.Heartbeat heartbeat) {
        this.heartbeat = heartbeat;
    }

    /**
     * Arms and withdraws the one-shot that drains a source's work table.
     * Field-injected so the constructor keeps its shape; null in tests that build
     * the service by hand.
     */
    @Inject
    RagIngestionContinuations continuations;

    /**
     * How many previews may crawl at once across this instance. Small on purpose:
     * each one holds a request thread and sends traffic to somebody else's site.
     */
    private static final int MAX_CONCURRENT_PREVIEWS = 3;

    private final Semaphore previewSlots = new Semaphore(MAX_CONCURRENT_PREVIEWS);

    /**
     * The runs this instance's workers are carrying, by run id, so a shutdown can
     * close them instead of leaving each {@code RUNNING} until it is reaped.
     */
    private final Map<String, InFlight> inFlight = new ConcurrentHashMap<>();

    private record InFlight(String sourceKey, Thread worker) {
    }

    /**
     * Starts a run on a virtual thread and returns immediately.
     *
     * <p>
     * A crawl takes minutes; holding an HTTP request open for it would tie up a
     * worker and time out anyway. Progress is followed through {@link #listRuns}.
     *
     * @return the reserved run id, or empty when a run is already in flight for
     *         this source
     * @throws SourceCleanupPendingException
     *             when a removal is still owed for an earlier source of this id but
     *             the other kind, at the location the run would write to, or what
     *             the run may come to owe could not be linked to the owner now
     */
    public Optional<String> runAsync(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        return runAsync(ragConfigId, knowledgeBase, source, report -> {
        });
    }

    /**
     * As {@link #runAsync(String, RagConfiguration, IngestionSource)}, telling
     * {@code onFinished} what the run did once it is over.
     */
    public Optional<String> runAsync(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source,
                                     Consumer<IngestionReport> onFinished) {
        return runAsync(ragConfigId, knowledgeBase, source, IngestionRun.Trigger.MANUAL, onFinished);
    }

    /**
     * As above, recording what started the run so the history can tell a cron's
     * runs from an operator's.
     */
    public Optional<String> runAsync(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source,
                                     IngestionRun.Trigger trigger, Consumer<IngestionReport> onFinished) {
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        requireNoConflictingRemoval(ragConfigId, knowledgeBase, source);
        requireOwnerLink(knowledgeBase, source);
        // Reserved here, not inside the worker: two requests arriving together both
        // used to be answered "started", and whichever worker lost the claim crawled
        // nothing while its caller believed a run had begun.
        Optional<String> reserved = pipeline.reserveRun(ragConfigId, source);
        if (reserved.isEmpty()) {
            return Optional.empty();
        }
        String runId = reserved.get();

        // One virtual thread per run, as the existing RagIngestionService does for
        // single-document ingestion. Crawls block by design — on the fetch and on the
        // politeness delay — so they must never run on a shared pool.
        // One virtual thread, started directly: an ExecutorService per call was never
        // closed. Throwable rather than RuntimeException so an Error is logged instead
        // of disappearing into a dead thread.
        try {
            startWorker(ragConfigId, knowledgeBase, source, sourceKey, runId, trigger, onFinished);
        } catch (RuntimeException e) {
            // The reservation is claimed but nothing will work on it, and a claimed run
            // blocks the source until it is reaped.
            pipeline.abandonReservation(ragConfigId, source, runId, "the ingestion worker could not be started");
            throw e;
        }
        return Optional.of(runId);
    }

    private void startWorker(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source,
                             String sourceKey, String runId, IngestionRun.Trigger trigger,
                             Consumer<IngestionReport> onFinished) {

        Thread worker = Thread.ofVirtual().name("rag-ingestion-" + sourceKey).unstarted(OrgPropagation.wrap(() -> {
            IngestionReport report = null;
            var runStore = new RunStore();
            try {
                report = pipeline.run(ragConfigId, knowledgeBase, source, Mode.INGEST, runId, trigger, runStore);
                LOGGER.infof("Ingestion of source '%s' finished: %s, %d ingested, %d unchanged, %d tombstoned",
                        LogSanitizer.sanitize(source.getName()), report.outcome(),
                        report.documentsIngested(), report.documentsUnchanged(), report.documentsTombstoned());
            } catch (Throwable t) {
                LOGGER.errorf(t, "Ingestion of source '%s' threw", LogSanitizer.sanitize(source.getName()));
                report = IngestionReport.failed(runId, source.effectiveId(), "The run threw: " + t);
            } finally {
                inFlight.remove(runId);
                try {
                    cleanUpAfterRun(ragConfigId, knowledgeBase, source, runId, runStore);
                } catch (RuntimeException e) {
                    // Its own guard: settling a source that changed under the run touches
                    // the state store, and a failure there used to skip the report below
                    // — so a scheduled run that failed left no FAILED entry in the fire
                    // log, only a stack trace from a dead virtual thread.
                    LOGGER.warnf(e, "Could not settle source '%s' after ingestion run %s",
                            LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(runId));
                }
                try {
                    onFinished.accept(report);
                } catch (RuntimeException e) {
                    LOGGER.warnf(e, "Could not report the outcome of ingestion run %s", LogSanitizer.sanitize(runId));
                }
            }
        }));
        inFlight.put(runId, new InFlight(sourceKey, worker));
        try {
            worker.start();
        } catch (RuntimeException e) {
            inFlight.remove(runId);
            throw e;
        }
    }

    /**
     * Closes the runs this instance was carrying when it shuts down.
     *
     * <p>
     * A worker is a virtual thread that simply stops with the JVM, leaving its run
     * {@code RUNNING} until the next claim reaps it — its time budget plus a
     * quarter of an hour, so by default twenty-five minutes in which "Run now"
     * answers 409 and every scheduled fire reports the run as already going. On a
     * rolling restart that was every crawl in flight. Each is closed here as
     * {@code CANCELLED}, and its worker interrupted; a worker that wakes up after
     * this finds its run no longer active and stops before its next embedding.
     */
    void onShutdown(@Observes ShutdownEvent event) {
        cancelInFlightRuns();
    }

    int cancelInFlightRuns() {
        int cancelled = 0;
        for (var run : Map.copyOf(inFlight).entrySet()) {
            try {
                // Closed with the counters its last progress write recorded, so the
                // history says how far the run got rather than showing zeroes.
                String runId = run.getKey();
                IngestionRun progress = stateStore.activeRun(run.getValue().sourceKey())
                        .filter(active -> runId.equals(active.runId()))
                        .orElse(null);
                stateStore.finishRun(progress == null
                        ? new IngestionRun(runId, run.getValue().sourceKey(), IngestionRun.Status.CANCELLED, null,
                                Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, "Stopped because the server shut down")
                        : new IngestionRun(runId, progress.sourceId(), IngestionRun.Status.CANCELLED, null,
                                Instant.now(), progress.documentsSeen(), progress.documentsIngested(),
                                progress.documentsUnchanged(), progress.documentsFailed(),
                                progress.documentsTombstoned(), progress.segmentsStored(), progress.costUsd(),
                                "Stopped because the server shut down", progress.documentsSkipped(),
                                WebCrawler.StopReason.CANCELLED.name(), progress.trigger()));
                cancelled++;
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not close ingestion run %s at shutdown; it will be reaped",
                        LogSanitizer.sanitize(run.getKey()));
            }
            run.getValue().worker().interrupt();
        }
        if (cancelled > 0) {
            LOGGER.infof("Closed %d ingestion run(s) that were in flight at shutdown", cancelled);
        }
        return cancelled;
    }

    /**
     * Takes back what a run wrote for a source that changed under it.
     *
     * <p>
     * A run holds the configuration it started with. If the source was removed
     * while it ran, the save removed what the source had put into the knowledge
     * base — and then the run, which stops only at its next check, embedded a
     * document or two more under a source nobody lists any more. If the knowledge
     * base was renamed, the save cleared the source's state so the next run would
     * fill the new store, and then the run recorded documents it had just written
     * into the old one, so the next run found them "unchanged" and never embedded
     * them where retrieval now looks. If a Drive source's scope changed, the run
     * went on listing the old one — see {@link #withdrawWhatTheRunWrote}. All three
     * are settled here, once the run is over and cannot add more.
     *
     * @param runId
     *            the run that just ended — what a removed source's cleanup is
     *            fenced on, see {@link #discardWhatTheRunWrote}
     * @param runStore
     *            the store that run held: its chunks are there, wherever the store
     *            parameters lead by now
     */
    void cleanUpAfterRun(String ragConfigId, RagConfiguration ranWith, IngestionSource source, String runId, RunStore runStore) {
        // A run is one of the moments a refused cleanup gets another try. Before the
        // configuration is read: a retry can hand a re-added source's files and
        // vectors over to it, and a decision made on a configuration read before that
        // would then discard what it just handed over.
        retryPendingCleanups(ragConfigId);
        RagConfiguration current;
        try {
            current = keepingItsSources(ragConfigId).orElse(null);
        } catch (RuntimeException e) {
            if (!runStore.written()) {
                LOGGER.warnf(e, "Could not re-read knowledge base %s after a run of source '%s', which wrote nothing",
                        LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(source.getName()));
                return;
            }
            // On record, so that a retry decides once it can be read: it drops the record
            // when the source is still there. Of this run: the source may have been
            // replaced by one of another kind, which has written under the same key.
            boolean owed = recordRunCleanup(ragConfigId, ranWith, source, runId, runStore.destination().destination());
            LOGGER.warnf(e, "Could not re-read knowledge base %s after a run of source '%s'; if the source was "
                    + "removed while it ran, what it wrote in the meantime %s",
                    LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(source.getName()),
                    owed ? "is removed by a retry" : "stays");
            return;
        }
        IngestionSource now = current == null ? null : current.findSource(sourceIdOf(source));
        if (now == null || !now.sameTypeAs(source)) {
            LOGGER.warnf("Source '%s' of knowledge base %s was removed while it was running; removing what the "
                    + "run wrote after that", LogSanitizer.sanitize(source.getName()),
                    LogSanitizer.sanitize(ragConfigId));
            discardWhatTheRunWrote(ragConfigId, ranWith, source, runId, now == null ? null : current, runStore);
            return;
        }
        // Compared by where the vectors live, the same test the save used to clear
        // the state (RestRagStore): a name-layout knowledge base switched to
        // storeNamespace "id" keeps its name and still moved.
        if (!Objects.equals(KnowledgeBaseStorage.locationKey(ragConfigId, ranWith), KnowledgeBaseStorage.locationKey(ragConfigId, current))) {
            settleAfterMove(ragConfigId, source);
            return;
        }
        // Same type, same place: the scope is what can still have changed.
        if (!now.sameScopeAs(source) && runStore.written()) {
            withdrawWhatTheRunWrote(ragConfigId, ranWith, current, source, runId, runStore.destination());
        }
    }

    /**
     * The state left by a run whose knowledge base moved its vectors while it ran.
     */
    private void settleAfterMove(String ragConfigId, IngestionSource source) {
        if (!purge(ragConfigId, source)) {
            // Refused: another run holds the source — the rename's purge freed it while
            // this one was still going. That run can already have read a row this one
            // wrote into the old store and called the page "unchanged"; its inserts
            // are the one write the fence cannot stop. So every row's hash and
            // validators are forgotten instead, which makes the next look at each page
            // embed it where the new name points. Unfenced, since that run owns the
            // rows; not a tombstone, which would keep it from removing vectors it did
            // write should the page later disappear.
            stateStore.invalidateContent(IngestionPipeline.stateKey(ragConfigId, source));
            LOGGER.warnf("Source '%s' of knowledge base %s was renamed while a run was in flight, and another run "
                    + "holds it now; its documents will be embedded again rather than purged",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
        }
    }

    /**
     * Takes back what a run wrote under a scope the source no longer has.
     *
     * <p>
     * A Drive source narrowed or pointed elsewhere while it ran keeps its id, its
     * type and its vector location, so nothing above tells the two configurations
     * apart — and the run, which lists with the scope it started with, kept
     * publishing files the new scope never lists: a folder taken out of the source,
     * a format no longer wanted. They stayed retrievable until enough later
     * complete runs had missed them, and only if such runs came.
     *
     * <p>
     * So the chunks tagged with this run's id are removed, and every document's
     * content is forgotten, because some of the removed chunks belong to files the
     * new scope still lists, and their rows would otherwise call them unchanged
     * with nothing in the store. The next run embeds what the new scope lists. Not
     * the source's whole state: what earlier runs wrote under the old scope is
     * reconciled like any other file that stopped being listed. The cost is one
     * re-embedding of the source, in a race that needs a scope change during a run.
     */
    private void withdrawWhatTheRunWrote(String ragConfigId, RagConfiguration ranWith, RagConfiguration current,
                                         IngestionSource source, String runId, IngestionPipeline.PinnedDestination wroteTo) {
        LOGGER.warnf("The scope of source '%s' of knowledge base %s changed while run %s was in flight; removing "
                + "what that run wrote, and its documents will be embedded again", LogSanitizer.sanitize(source.getName()),
                LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(runId));
        // Content first, chunks second: chunks removed under rows that still carry
        // their hashes would be called "unchanged" by every later run, and files the
        // new scope still lists would stay missing from the store. The other way
        // round, a failed delete leaves the chunks retrievable and the next run
        // re-embeds over them.
        if (!forgetContent(ragConfigId, source, runId)) {
            // The retry forgets the content first, too.
            recordRunCleanup(ragConfigId, ranWith, source, WITHDRAWN + runId, wroteTo.destination());
            return;
        }
        if (pipeline.forgetRun(ragConfigId, current, source, runId, wroteTo) == IngestionPipeline.ForgetOutcome.FAILED) {
            if (leadsTo(ragConfigId, current, wroteTo)) {
                oweRunRemoval(ragConfigId, source, runId);
            } else {
                // With the parameters that lead there: the update may have changed those too.
                recordRunCleanup(ragConfigId, ranWith, source, WITHDRAWN + runId, wroteTo.destination());
            }
        }
    }

    /**
     * Whether the source's next run would open the store {@code wroteTo} names, so
     * that it can take out there what an earlier run left.
     */
    private boolean leadsTo(String ragConfigId, RagConfiguration knowledgeBase, IngestionPipeline.PinnedDestination wroteTo) {
        IngestionPipeline.PinnedDestination now = pinnedOrNull(ragConfigId, knowledgeBase);
        return now != null && wroteTo != null && IngestionPipeline.compareDestinations(wroteTo.destination(),
                now.destination()) == IngestionPipeline.DestinationMatch.SAME;
    }

    /**
     * Records that what an ended run wrote is still to be removed, for the source's
     * next run to finish, and wakes one for a source without a schedule.
     */
    private void oweRunRemoval(String ragConfigId, IngestionSource source, String runId) {
        boolean owed = false;
        try {
            owed = stateStore.oweRemovals(IngestionPipeline.stateKey(ragConfigId, source), null,
                    List.of(IIngestionStateStore.OwedRemoval.run(runId)));
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not record the owed removal of run %s", LogSanitizer.sanitize(runId));
        }
        if (owed) {
            LOGGER.warnf("Source '%s' of knowledge base %s: what run %s wrote could not be removed yet and stays retrievable; "
                    + "the source's next run removes it", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(runId));
            if (continuations != null) {
                continuations.arm(ragConfigId, sourceIdOf(source), Instant.now().plus(IngestionPipeline.MAX_WORK_RETRY_BACKOFF));
            }
        } else {
            LOGGER.errorf("Source '%s' of knowledge base %s: what run %s wrote could NOT be removed, nor recorded for a retry; it "
                    + "stays retrievable until the source's state is purged "
                    + "(DELETE /ragstore/rags/{id}/sources/{sourceId}/documents) and later complete runs sweep it",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(runId));
        }
    }

    /**
     * Forgets every document's content hash for a source, before the chunks a run
     * wrote are removed.
     *
     * @return false when that failed, in which case the chunks must stay: removing
     *         them under rows that still call their documents unchanged would leave
     *         those documents out of the store for good
     */
    private boolean forgetContent(String ragConfigId, IngestionSource source, String runId) {
        try {
            stateStore.invalidateContent(IngestionPipeline.stateKey(ragConfigId, source));
            return true;
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Source '%s' of knowledge base %s: could not forget what its documents were embedded as, "
                    + "so what run %s wrote is kept for now rather than removed (removing it would leave documents the "
                    + "state still calls unchanged out of the store); it stays retrievable until a retry removes it",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(runId));
            return false;
        }
    }

    /** How many runs of a source {@link #historySince} reads, newest first. */
    private static final int NEWER_RUN_LOOKBACK = 10;

    /**
     * Takes back what one run wrote for a source that was removed, or changed type,
     * while it ran — and never what another run wrote under the same key.
     *
     * <p>
     * The save that removed the source cleared its state, and with it the running
     * row that held the run slot. A new run with the same source key could
     * therefore start before this one stopped: after a crawl is switched to Google
     * Drive, the first Drive run is the obvious one. Forgetting the whole source
     * key here deleted that run's chunks and its state, the running row included,
     * and its next documents went into a knowledge base that no longer listed them.
     *
     * <p>
     * So the source's slot is claimed first, and the run history read under the
     * claim. The whole key is forgotten as before only when this run's own row is
     * still the newest: then the save's removal never happened (it failed, and this
     * retries it), and everything under the key is this run's or older. Otherwise
     * only the chunks tagged with this run's id are removed — an empty history is
     * not proof that nobody else wrote, since a purge erases the run rows and keeps
     * the chunks. The state is then purged when no other run is listed, its rows
     * being this run's late inserts, and otherwise left to the run that owns it
     * with every row's content forgotten: that run may already have found one of
     * this run's documents "unchanged", and its chunks are the ones just removed.
     * The cost is one re-embedding of what that run holds, in a race that needs a
     * save during a run.
     *
     * <p>
     * A delete that fails is recorded: for a retry of its own where nothing that is
     * still wanted shares the key and the place ({@link #recordRunCleanup}), and
     * otherwise as this run's chunks, which the source's next run removes. So is
     * one that was not tried because the content could not be forgotten first, in
     * the former case only: that retry forgets it before it deletes
     * ({@link #removeOwed}).
     *
     * @param replacedBy
     *            the current configuration when it has a source of that id, of
     *            another kind; {@code null} when the source is gone
     * @param runStore
     *            the store the run held: the only one anything is removed from here
     */
    private void discardWhatTheRunWrote(String ragConfigId, RagConfiguration ranWith, IngestionSource source,
                                        String runId, RagConfiguration replacedBy, RunStore runStore) {
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        Optional<String> claim = pipeline.claimForMaintenance(ragConfigId, source);
        boolean purged = false;
        try {
            History history = claim.map(claimId -> historySince(sourceKey, runId, claimId)).orElse(History.ANOTHER_RUN);
            if (history == History.THIS_RUN_NEWEST) {
                purged = discardSourceContent(ragConfigId, ranWith, source, runStore.destination()).vectors();
                return;
            }
            if (history == History.ANOTHER_RUN && !runStore.written()) {
                return;
            }
            // Another run owns the state: its rows are forgotten before this run's
            // chunks go, for the reason withdrawWhatTheRunWrote gives. With no other run
            // listed the state is purged after the delete instead, below — but its content
            // is forgotten first all the same: a purge that then fails would leave late
            // rows with valid hashes over chunks that are gone.
            boolean forgotten = forgetContent(ragConfigId, source, runId);
            // With no run listed too: a purge erases the run rows and keeps the chunks.
            boolean shared = replacedBy != null
                    && Objects.equals(KnowledgeBaseStorage.locationKey(ragConfigId, ranWith),
                            KnowledgeBaseStorage.locationKey(ragConfigId, replacedBy))
                    && leadsTo(ragConfigId, replacedBy, runStore.destination());
            if (!forgotten && shared) {
                if (runStore.written()) {
                    // The retry forgets the content first, too.
                    recordRunCleanup(ragConfigId, ranWith, source, runId, runStore.destination().destination());
                }
                return;
            }
            IngestionPipeline.ForgetOutcome outcome;
            if (!runStore.written()) {
                outcome = IngestionPipeline.ForgetOutcome.REMOVED;
            } else if (forgotten) {
                outcome = pipeline.forgetRun(ragConfigId, ranWith, source, runId, runStore.destination());
            } else {
                outcome = IngestionPipeline.ForgetOutcome.FAILED;
            }
            boolean removed = outcome == IngestionPipeline.ForgetOutcome.REMOVED;
            if (outcome == IngestionPipeline.ForgetOutcome.FAILED) {
                if (shared) {
                    oweRunRemoval(ragConfigId, source, runId);
                    return;
                }
                if (recordRunCleanup(ragConfigId, ranWith, source, runId, runStore.destination().destination())) {
                    LOGGER.warnf("Source '%s' of knowledge base %s: what run %s wrote could not be removed yet; the removal is "
                            + "recorded and retried on the knowledge base's next update or run, and at startup",
                            LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                            LogSanitizer.sanitize(runId));
                    return;
                }
            }
            if (history == History.NO_RUNS) {
                if (removed) {
                    // Takes the claim's own row with it, which is what releases the claim.
                    stateStore.purgeSource(sourceKey);
                    purged = true;
                } else {
                    // The chunks are still there: purging the state now would leave them
                    // retrievable and unlisted, so the state stays. Nothing schedules a
                    // sweep for it: a removed source has no next run, and a source created
                    // later under the same key finds this row and gets no sweep marker.
                    LOGGER.errorf("Source '%s' of knowledge base %s: could not remove what run %s wrote; those chunks "
                            + "may stay retrievable and no cleanup is scheduled (purge the source's state with "
                            + "DELETE /ragstore/rags/{id}/sources/{sourceId}/documents to retry)",
                            LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                            LogSanitizer.sanitize(runId));
                }
                return;
            }
            if (removed) {
                LOGGER.warnf("Source '%s' of knowledge base %s has been run again since it changed; removed only what "
                        + "run %s wrote, and its documents will be embedded again",
                        LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                        LogSanitizer.sanitize(runId));
            } else {
                // The store cannot delete by metadata, or the removal could not be recorded:
                // say so, rather than report a cleanup.
                LOGGER.errorf("Source '%s' of knowledge base %s has been run again since it changed, and what run %s "
                        + "wrote could NOT be removed: those chunks stay retrievable until the source's state is purged "
                        + "(DELETE /ragstore/rags/{id}/sources/{sourceId}/documents) and later complete runs sweep "
                        + "them", LogSanitizer.sanitize(source.getName()),
                        LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(runId));
            }
        } finally {
            // Skipped once a purge took the claim's row with it: releasing a row that is
            // gone only logs a misleading "reaped" warning. Still done when the purge
            // did not happen, which would otherwise leave the source blocked until the
            // claim is reaped.
            if (!purged) {
                claim.ifPresent(claimId -> pipeline.releaseClaim(ragConfigId, source, claimId));
            }
        }
    }

    /** What a source's run history says about the runs since one of them. */
    private enum History {
        /** That run's row is the newest, apart from the caller's own claim. */
        THIS_RUN_NEWEST,
        /** Nothing is listed apart from the claim. */
        NO_RUNS,
        /** Another run is listed before it, or it is gone and another is there. */
        ANOTHER_RUN
    }

    /**
     * Reads the newest runs of a source, skipping the caller's own claim. When the
     * run's row is gone — the save that removed the source purged it — every run
     * listed is newer.
     */
    private History historySince(String sourceKey, String runId, String claimId) {
        boolean claimHeld = false;
        IngestionRun first = null;
        List<IngestionRun> others = new ArrayList<>();
        for (IngestionRun run : stateStore.listRuns(sourceKey, NEWER_RUN_LOOKBACK)) {
            if (run.runId().equals(claimId)) {
                claimHeld = true;
            } else if (first == null) {
                first = run;
            } else {
                others.add(run);
            }
        }
        if (first == null) {
            return History.NO_RUNS;
        }
        if (!first.runId().equals(runId)) {
            return History.ANOTHER_RUN;
        }
        // Whole-source deletion is authorised only on proof that nothing else owns the
        // key. The claim's row going missing means a save purged the source's state
        // after the claim was taken, so a replacement may already hold the slot. And
        // started_at is a wall clock: a run on another node can start later and record
        // an earlier time, so a run listed that close to this one is not shown to be
        // older.
        if (!claimHeld) {
            return History.ANOTHER_RUN;
        }
        for (IngestionRun other : others) {
            if (other.startedAt() == null || first.startedAt() == null
                    || other.startedAt().isAfter(first.startedAt().minus(CLOCK_SKEW_ALLOWANCE))) {
                return History.ANOTHER_RUN;
            }
        }
        return History.THIS_RUN_NEWEST;
    }

    /** How far apart two nodes' clocks may be before run order is not trusted. */
    private static final Duration CLOCK_SKEW_ALLOWANCE = Duration.ofMinutes(10);

    /**
     * The knowledge base as it is now, or empty when no version of it is left.
     *
     * @throws IllegalStateException
     *             when the store cannot say — which must not be mistaken for
     *             "gone", since the answer to "gone" is deleting what the source
     *             ingested
     */
    private Optional<RagConfiguration> currentKnowledgeBase(String ragConfigId) {
        IResourceStore.IResourceId currentId;
        try {
            currentId = ragStore.getCurrentResourceId(ragConfigId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Optional.empty();
        }
        if (currentId == null || currentId.getVersion() == null) {
            throw new IllegalStateException("The store named no current version of knowledge base " + ragConfigId);
        }
        try {
            return Optional.of(ragStore.read(ragConfigId, currentId.getVersion()));
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Optional.empty();
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * {@link #currentKnowledgeBase} for deciding what happens to content that was
     * ingested: one whose owner is being erased still lists its sources, but keeps
     * nothing of theirs.
     */
    private Optional<RagConfiguration> keepingItsSources(String ragConfigId) {
        return currentKnowledgeBase(ragConfigId).filter(current -> !KnowledgeBaseAudience.isBeingErased(current));
    }

    /**
     * The run in flight for this source, if there is one — a dead one is reaped
     * first.
     * <p>
     * Purge and file delete refuse with 409 while this returns a run. Reaping used
     * to happen only when a new run was claimed, so a run whose process died kept
     * refusing both for as long as nobody started another — for a source with no
     * cron, indefinitely.
     */
    public Optional<IIngestionStateStore.IngestionRun> activeRun(String ragConfigId, IngestionSource source) {
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        reapAbandoned(sourceKey, source);
        return stateStore.activeRun(sourceKey);
    }

    /**
     * The ingestion source of this knowledge base that holds a document by this
     * name, if one does: an upload source with a file of that name (or id), or a
     * crawling source whose state records the name as a document it has ingested
     * and not since tombstoned (a crawled document is identified by its canonical
     * URL).
     * <p>
     * What a source ingested is removed through the source — deleting the file, or
     * excluding the page and re-running — because its state would otherwise still
     * claim the document and the next run would report it "unchanged" over an empty
     * store. The document-delete endpoint asks this first, so a name the client
     * shares with a source's document is refused with a pointer to the right
     * endpoint rather than answered "deleted" while the source's text stays
     * retrievable. (That endpoint's own filter could not touch a source's chunks
     * anyway: they carry {@code sourceName} and {@code sourceKey}, never the
     * {@code source} key it matches on.)
     */
    public Optional<IngestionSource> sourceHoldingDocument(String ragConfigId, RagConfiguration knowledgeBase,
                                                           String documentName) {
        if (knowledgeBase == null || knowledgeBase.getSources() == null || documentName == null) {
            return Optional.empty();
        }
        for (IngestionSource source : knowledgeBase.getSources()) {
            if (source == null) {
                continue;
            }
            String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
            boolean holds = source.isUpload()
                    ? fileStore.list(sourceKey).stream()
                            .anyMatch(file -> documentName.equals(file.fileName()) || documentName.equals(file.fileId()))
                    : stateStore.lookup(sourceKey, documentName).filter(state -> !state.tombstoned()).isPresent();
            if (holds) {
                return Optional.of(source);
            }
        }
        return Optional.empty();
    }

    /** How many past fires {@link #scheduleStatus} reports. */
    static final int RECENT_FIRES = 5;

    /**
     * What the scheduler holds for a source: whether its cron is armed, when it
     * fires next, and how its last fires went.
     *
     * @param schedule
     *            the source's schedule row; null when nothing is scheduled — no
     *            cron, a disabled source, or a cron the deployment refused
     * @param recentFires
     *            newest first; empty when nothing is scheduled
     */
    public record SourceSchedule(ScheduleConfiguration schedule, List<ScheduleFireLog> recentFires) {
    }

    /**
     * The scheduler's view of one source. The source card showed only the cron
     * string, so a schedule that had never been armed, kept failing or had been
     * dead-lettered looked exactly like a healthy one.
     */
    public SourceSchedule scheduleStatus(String ragConfigId, IngestionSource source)
            throws IResourceStore.ResourceStoreException {
        String name = RagIngestionSchedules.scheduleName(ragConfigId, sourceIdOf(source));
        Optional<ScheduleConfiguration> schedule = scheduleStore.readScheduleByName(name);
        if (schedule.isEmpty()) {
            return new SourceSchedule(null, List.of());
        }
        return new SourceSchedule(schedule.get(), scheduleStore.readFireLogs(schedule.get().getId(), RECENT_FIRES));
    }

    /**
     * Whether a cron would be accepted for an ingestion source, and when it would
     * fire.
     *
     * @param error
     *            why it would be refused; null when it would be accepted
     * @param nextFires
     *            the next fire times, in UTC; empty when refused
     */
    public record CronPreview(String cron, String error, List<Instant> nextFires, String zone) {
    }

    /**
     * Previews a cron with the same checks a save applies — parseable, able to
     * match a real date, and no more frequent than this deployment allows — so the
     * editor can answer while the operator types instead of on save.
     */
    public CronPreview previewCron(String cron, int count) {
        String zone = RagIngestionSchedules.ZONE.getId();
        if (cron == null || cron.isBlank()) {
            return new CronPreview(cron, "No cron expression was given", List.of(), zone);
        }
        try {
            CronParser.validate(cron);
            List<Instant> fires = new ArrayList<>();
            Instant after = Instant.now();
            for (int i = 0; i < Math.max(1, Math.min(count, 10)); i++) {
                after = CronParser.computeNextFire(cron, after, RagIngestionSchedules.ZONE);
                fires.add(after);
            }
            var probe = new IngestionSource();
            probe.setCron(cron);
            String tooFrequent = intervalRefusal(probe);
            if (tooFrequent != null) {
                return new CronPreview(cron, "This schedule would be refused: " + tooFrequent, List.of(), zone);
            }
            return new CronPreview(cron, null, fires, zone);
        } catch (IllegalStateException e) {
            return new CronPreview(cron, "This cron never matches a date", List.of(), zone);
        } catch (IllegalArgumentException e) {
            return new CronPreview(cron, e.getMessage(), List.of(), zone);
        }
    }

    /**
     * Crawls and reports what would change, embedding and recording nothing.
     *
     * <p>
     * Deliberately capped well below the source's own limits. A preview blocks the
     * caller for the length of the crawl, and an uncapped one would hold a request
     * thread for up to the source time budget (a day, at the maximum) while sending
     * that much traffic to a third party — for every click, since nothing stops
     * previews running concurrently.
     */
    public IngestionReport preview(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        // A preview blocks a request thread for the length of a crawl, and nothing
        // stops an operator (or a script) starting them faster than they finish.
        // Bounded so a handful of previews cannot take the request pool with them;
        // a run is bounded instead by its own one-per-source claim.
        if (!previewSlots.tryAcquire()) {
            throw new PreviewBusyException(
                    "Too many previews are running. Try again in a moment, or run the source instead.");
        }
        try {
            return pipeline.run(ragConfigId, knowledgeBase, cappedForPreview(source), Mode.PREVIEW);
        } finally {
            previewSlots.release();
        }
    }

    /** A copy of the source with limits an operator can wait for. */
    private static IngestionSource cappedForPreview(IngestionSource source) {
        var capped = new IngestionSource();
        capped.setId(source.getId());
        capped.setName(source.getName());
        capped.setEnabled(true);
        capped.setType(source.getType());
        capped.setWeb(source.getWeb());
        capped.setUpload(source.getUpload());
        capped.setSitemap(source.getSitemap());
        capped.setGoogleDrive(source.getGoogleDrive());
        capped.setMicrosoft365Files(source.getMicrosoft365Files());
        capped.setCron(null);

        var settings = new IngestionSource.IngestionSettings();
        var original = source.settings();
        settings.setMaxContentLength(original.getMaxContentLength());
        settings.setMaxBytesPerPage(original.getMaxBytesPerPage());
        settings.setTombstoneAfterMissedRuns(original.getTombstoneAfterMissedRuns());
        settings.setMaxSegmentsPerRun(original.getMaxSegmentsPerRun());
        settings.setFullResyncEveryDays(original.getFullResyncEveryDays());
        // So the preview projects the cost the run would have.
        settings.setCostPerThousandSegments(original.getCostPerThousandSegments());
        settings.setCostPerMillionTokens(original.getCostPerMillionTokens());
        settings.setTimeBudgetMinutes(Math.min(original.timeBudgetMinutesOrDefault(), PREVIEW_TIME_BUDGET_MINUTES));
        capped.setSettings(settings);
        return capped;
    }

    /**
     * Run history for a source, newest first — with any run that has outlived the
     * stale threshold reaped, so a dead run reads as failed rather than as
     * {@code RUNNING} until the source is next claimed.
     */
    public List<IngestionRun> listRuns(String ragConfigId, IngestionSource source, int limit) {
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        reapAbandoned(sourceKey, source);
        return stateStore.listRuns(sourceKey, limit);
    }

    /**
     * The same reap a claim performs — same per-source threshold, same fencing — on
     * a read. Best effort: a read must not fail because the repair it attempted
     * did, and a run left RUNNING is what the caller saw before.
     */
    private void reapAbandoned(String sourceKey, IngestionSource source) {
        try {
            stateStore.reapStaleRuns(sourceKey, IngestionPipeline.staleBefore(source));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not reap abandoned ingestion runs of source '%s': %s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(String.valueOf(e.getMessage())));
        }
    }

    /**
     * Forgets everything ingested from a source. The caller is expected to have
     * checked EDIT access: this discards content every agent using the knowledge
     * base retrieves from.
     *
     * <p>
     * Done under the source's run claim. Checking for a run first and purging
     * afterwards let a run start in between; the purge then deleted its
     * {@code RUNNING} row — the one thing stopping a second run — and the worker,
     * still going, wrote its state back over the purge.
     *
     * @return false when a run holds the source, and nothing was purged
     */
    public boolean purge(String ragConfigId, IngestionSource source) {
        Optional<String> claim = pipeline.claimForMaintenance(ragConfigId, source);
        if (claim.isEmpty()) {
            return false;
        }
        try {
            // Takes the claim's own row with it, which is what releases the claim —
            // and the source's work table, which is its document rows.
            stateStore.purgeSource(IngestionPipeline.stateKey(ragConfigId, source));
        } catch (RuntimeException e) {
            pipeline.releaseClaim(ragConfigId, source, claim.get());
            throw e;
        }
        if (continuations != null) {
            continuations.disarm(ragConfigId, sourceIdOf(source));
        }
        return true;
    }

    /**
     * Forgets where a source's change feed resumes, so its next run lists it in
     * full and reconciles deletions. The caller is expected to have checked EDIT
     * access.
     *
     * <p>
     * Under the run claim, like {@link #purge}: a run in flight would otherwise
     * write its next checkpoint straight back over the reset.
     *
     * @return false when a run holds the source, and nothing was reset
     */
    public boolean resetCursors(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        return pipeline.resetCursors(ragConfigId, knowledgeBase, source);
    }

    /**
     * Forgets what a source has ingested because its knowledge base was renamed,
     * whether or not a run is in flight.
     *
     * <p>
     * Not {@link #purge}: a rename cannot wait for a run to end, and the state has
     * to go either way, or the next run finds every document "unchanged" and never
     * fills the store the new name addresses. Purging takes the running row with
     * it, so a run in flight stops before its next embedding, and what it recorded
     * in between is cleared again once it has stopped — see
     * {@link #cleanUpAfterRun}.
     */
    public void forgetStateAfterRename(String ragConfigId, IngestionSource source) {
        stateStore.purgeSource(IngestionPipeline.stateKey(ragConfigId, source));
    }

    /**
     * Fired by the scheduler. Loads the source from its knowledge base, claims a
     * run and starts it on its own worker, then returns.
     *
     * <p>
     * It used to run the crawl on the scheduler's thread. The scheduler waits at
     * most {@code eddi.schedule.fire-timeout} (five minutes by default) for a fire
     * and then cancels it with an interrupt, while a crawl's default budget is ten:
     * every scheduled crawl of any size was interrupted mid-run, stopped as
     * {@code CANCELLED}, and never reconciled a deletion — and an interrupt landing
     * in a database call left its run {@code RUNNING} until it was reaped. A run
     * owns its time budget and its one-per-source claim already; the fire only has
     * to start it. Its outcome is in the source's run history, like a manual run's.
     *
     * @return {@code STARTED}, or {@code ALREADY_RUNNING} when a run holds the
     *         source, or {@code FAILED}/{@code SKIPPED} when there is nothing to
     *         run
     */
    public IngestionReport processScheduledFire(String ragConfigId, Integer version, String sourceId) {
        return processScheduledFire(ragConfigId, version, sourceId, report -> {
        });
    }

    /**
     * As above, telling {@code onFinished} what the started run did once it is over
     * — how the fire log learns that a crawl it started failed.
     */
    public IngestionReport processScheduledFire(String ragConfigId, Integer version, String sourceId,
                                                Consumer<IngestionReport> onFinished) {
        RagConfiguration knowledgeBase;
        try {
            knowledgeBase = ragStore.read(ragConfigId, version == null ? 1 : version);
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            // The knowledge base was deleted while its schedule was in flight.
            return IngestionReport.failed(null, sourceId,
                    "Knowledge base " + ragConfigId + " v" + version + " could not be read: " + e.getMessage());
        }

        IngestionSource source = knowledgeBase.findSource(sourceId);
        if (source == null) {
            // The source was deleted while its schedule was in flight. Reported as a
            // failure so the fire log says what happened rather than silently
            // succeeding.
            return IngestionReport.failed(null, sourceId,
                    "Source " + sourceId + " no longer exists on this knowledge base");
        }
        if (!source.isEnabled()) {
            return IngestionReport.skipped(source.effectiveId(), "Source is disabled");
        }
        String stopped = stoppedSince(ragConfigId, version, knowledgeBase, source);
        if (stopped != null) {
            return IngestionReport.skipped(source.effectiveId(), stopped);
        }
        try {
            source.validateStored();
        } catch (IllegalArgumentException e) {
            return IngestionReport.failed(null, source.effectiveId(), e.getMessage());
        }
        // Before the run is claimed, the source listed or the provider called: a
        // cron firing every ten minutes would otherwise re-list the whole source and
        // spend the provider's quota on every fire until it came back. Only scheduled
        // fires are held: "Run now" is an operator's explicit choice, and overrides it.
        var heldUntil = pipeline.throttledUntil(ragConfigId, source);
        if (heldUntil.isPresent()) {
            return IngestionReport.heldBackByThrottle(source.effectiveId(), heldUntil.get());
        }
        try {
            return runAsync(ragConfigId, knowledgeBase, source, IngestionRun.Trigger.SCHEDULED, onFinished)
                    .map(runId -> IngestionReport.started(runId, source.effectiveId()))
                    .orElseGet(() -> IngestionReport.alreadyRunning(source.effectiveId()));
        } catch (SourceCleanupPendingException e) {
            // Skipped, not failed: the removal that is still owed is not this schedule's
            // fault, and a failed fire counts toward dead-lettering the schedule, which
            // then stays off until an operator requeues it, long after the removal
            // finished. A skipped fire is a completed one; the next cron fire runs the
            // source once the removal is done.
            return IngestionReport.skipped(source.effectiveId(), e.getMessage());
        }
    }

    /**
     * What the current version lets this source read as media. Throws when that
     * version cannot be read.
     */
    private IngestionPipeline.MediaPermit currentMediaPermit(String ragConfigId, String sourceId) {
        Optional<RagConfiguration> current = currentKnowledgeBase(ragConfigId);
        IngestionSource now = current.map(knowledgeBase -> knowledgeBase.findSource(sourceId)).orElse(null);
        if (now == null) {
            return IngestionPipeline.MediaPermit.NONE;
        }
        return new IngestionPipeline.MediaPermit(
                now.mediaModalities(current.get().getMultimodal(), pipeline.requiresPaidTierAck()),
                now.settings().mediaOrDefault().maxMediaBytesOrDefault());
    }

    /**
     * What an upload against {@code selected}, a version the editor chose, may
     * store as media: what both it and the current version allow, under the smaller
     * size limit. Nothing when the current version cannot be read.
     */
    public IngestionPipeline.MediaPermit admissibleMedia(String ragConfigId, RagConfiguration selected,
                                                         IngestionSource source) {
        Set<MediaModality> modalities = source.mediaModalities(selected.getMultimodal(), pipeline.requiresPaidTierAck());
        if (modalities.isEmpty()) {
            return IngestionPipeline.MediaPermit.NONE;
        }
        IngestionPipeline.MediaPermit current;
        try {
            current = currentMediaPermit(ragConfigId, source.effectiveId());
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the current media settings of knowledge base %s; no image is admitted",
                    LogSanitizer.sanitize(ragConfigId));
            return IngestionPipeline.MediaPermit.NONE;
        }
        return new IngestionPipeline.MediaPermit(
                modalities.stream().filter(current.modalities()::contains).collect(Collectors.toSet()),
                Math.min(source.settings().mediaOrDefault().maxMediaBytesOrDefault(), current.maxMediaBytes()));
    }

    /**
     * Why a schedule that names an older version must not fire, if a newer version
     * stopped it.
     *
     * <p>
     * A save commits the new version before it synchronises the schedules. If that
     * synchronisation fails, the old schedule stays and keeps naming the version it
     * was made for, in which the source may still be enabled with a cron — while
     * the knowledge base as an operator sees it has the source disabled,
     * unscheduled or gone. For a source that reads with a connection's account (a
     * Drive service account), that is unattended reading nobody can see in the
     * configuration. So the newest version gets a veto: it can stop the fire, never
     * widen what it reads. An old schedule whose source is still enabled and
     * scheduled, and reads media the same way, runs under the newest version's
     * ceilings ({@link #adoptBudgetCeilings}).
     *
     * @return the reason to skip, or {@code null} to run. When the newest version
     *         cannot be read, only a schedule of the current version runs: an older
     *         one would spend under ceilings that may since have been lowered, and
     *         its next fire tries again
     */
    private String stoppedSince(String ragConfigId, Integer version, RagConfiguration scheduledBase,
                                IngestionSource scheduled) {
        String sourceId = scheduled.effectiveId();
        Optional<RagConfiguration> current;
        try {
            current = currentKnowledgeBase(ragConfigId);
        } catch (RuntimeException e) {
            boolean stale = !isCurrentVersion(ragConfigId, version);
            LOGGER.warnf(e, "Could not read the newest version of knowledge base %s before a scheduled run of source "
                    + "'%s'; %s", LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(sourceId),
                    stale ? "the run is skipped" : "running the scheduled version, which is the current one");
            return stale
                    ? "The newest version of knowledge base " + ragConfigId + " could not be read; skipped, the next "
                            + "scheduled fire tries again"
                    : null;
        }
        if (current.isEmpty()) {
            return "Knowledge base " + ragConfigId + " no longer exists";
        }
        IngestionSource now = current.get().findSource(sourceId);
        String newest = "the newest version of knowledge base " + ragConfigId;
        if (now == null) {
            return "Source " + sourceId + " was removed in " + newest;
        }
        if (!now.isEnabled()) {
            return "Source is disabled in " + newest;
        }
        if (now.getCron() == null || now.getCron().isBlank()) {
            return "Source has no schedule in " + newest + " (scheduled version " + version + ")";
        }
        // A web source switched to sitemap keeps its ingested pages (same family), but
        // a stale web
        // schedule must not crawl beyond what the sitemap lists: the concrete type
        // counts here.
        if (!scheduled.typeOrDefault().equals(now.typeOrDefault()) || !scheduled.sameScopeAs(now)) {
            // A schedule that survived a failed synchronisation would list the old
            // scope in full and tombstone, as missing, what the newer version's runs
            // indexed from the new one. A cron-only change keeps the same scope and runs.
            return "Source reads something else in " + newest + " (scheduled version " + version
                    + "); the schedule is stale";
        }
        Long scheduledCap = scheduled.maxFileBytesOrNull();
        if (scheduledCap != null && !scheduledCap.equals(now.maxFileBytesOrNull())) {
            // The size cap is not scope, but a scheduled run under the old cap skips files
            // the newer cap indexes without marking them seen, and a whole-source run would
            // then count them as missing and tombstone their chunks. A SharePoint run goes
            // further: it sends an explicit delete for a known file over its cap.
            return "Source has a different maxFileBytes in " + newest + " (scheduled version " + version
                    + "); the schedule is stale";
        }
        if (mediaDiffers(scheduledBase, scheduled, current.get(), now, pipeline.requiresPaidTierAck())) {
            // Media leaves the deployment: a schedule from before media was switched off,
            // or its models changed, must not send files to the providers it named then.
            // One from before it was switched on would remove what the newest indexed.
            return "Source reads media differently in " + newest + " (scheduled version " + version
                    + "); the schedule is stale";
        }
        adoptBudgetCeilings(scheduledBase, scheduled, current.get(), now);
        return null;
    }

    /**
     * Whether a scheduled configuration reads media differently from the newest
     * one: other modalities (as a run works them out, so with the paid-tier
     * acknowledgement where the deployment requires it), another size limit, or
     * another companion model or vector mode.
     */
    private static boolean mediaDiffers(RagConfiguration scheduledBase, IngestionSource scheduled,
                                        RagConfiguration currentBase, IngestionSource now, boolean paidTierRequired) {
        Set<MediaModality> read = scheduled.mediaModalities(scheduledBase.getMultimodal(), paidTierRequired);
        if (!read.equals(now.mediaModalities(currentBase.getMultimodal(), paidTierRequired))) {
            return true;
        }
        if (read.isEmpty()) {
            return false;
        }
        var then = scheduled.settings().mediaOrDefault();
        var current = now.settings().mediaOrDefault();
        return then.maxMediaBytesOrDefault() != current.maxMediaBytesOrDefault()
                || !IngestionPipeline.mediaSignature(scheduledBase.getMultimodal())
                        .equals(IngestionPipeline.mediaSignature(currentBase.getMultimodal()));
    }

    /**
     * Whether {@code version} is known to be the current one; unknown counts as no.
     */
    private boolean isCurrentVersion(String ragConfigId, Integer version) {
        try {
            var current = ragStore.getCurrentResourceId(ragConfigId);
            return current != null && Objects.equals(current.getVersion(), version == null ? 1 : version);
        } catch (IResourceStore.ResourceNotFoundException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Makes a fire of a stale schedule spend under the newest version's ceilings.
     * Skipping the fire instead would delay the deletions only its listing finds;
     * that is accepted only where running would do harm ({@link #stoppedSince}).
     * The prices are the higher of the two versions': the fire embeds with the
     * scheduled version's models, which the newest price may not be for, and a cost
     * must not be understated. A Drive source takes the lower file limit of the
     * two.
     */
    private static void adoptBudgetCeilings(RagConfiguration scheduledKnowledgeBase, IngestionSource scheduled,
                                            RagConfiguration newestKnowledgeBase, IngestionSource newest) {
        // Each version's price is read with its own knowledge base, before anything
        // is overwritten.
        Double own = IngestionBudgets.pricePerMillionTokens(scheduledKnowledgeBase, scheduled);
        Double newer = IngestionBudgets.pricePerMillionTokens(newestKnowledgeBase, newest);
        // An older version with no price of its own takes the newest one only for the
        // same model; another model's price says nothing about it, and it stays
        // unpriced, so that a run with a dollar ceiling is refused.
        Double price = own != null
                ? higher(own, newer)
                : sameEmbeddingModel(scheduledKnowledgeBase, newestKnowledgeBase) ? newer : null;
        double mediaPrice = Math.max(scheduled.settings().mediaCostPerItemUsdOrDefault(),
                newest.settings().mediaCostPerItemUsdOrDefault());
        if (scheduled.getSettings() == null) {
            // settings() hands out a throwaway default when the block is absent.
            scheduled.setSettings(new IngestionSource.IngestionSettings());
        }
        var settings = scheduled.getSettings();
        settings.setMaxCostPerRunUsd(newest.settings().getMaxCostPerRunUsd());
        settings.setMaxCostPerDayUsd(newest.settings().getMaxCostPerDayUsd());
        settings.setCostPerMillionTokens(price);
        settings.setMediaCostPerItemUsd(mediaPrice);
        var drive = scheduled.getGoogleDrive();
        if (drive != null && newest.getGoogleDrive() != null) {
            // The newest unit ceiling was validated against the newest file limit; the
            // lower of the two only needs fewer units.
            drive.setMaxQuotaUnitsPerDay(newest.getGoogleDrive().getMaxQuotaUnitsPerDay());
            drive.setMaxFiles(Math.min(drive.maxFilesOrDefault(), newest.getGoogleDrive().maxFilesOrDefault()));
        }
    }

    private static Double higher(Double one, Double other) {
        return other == null || one >= other ? one : other;
    }

    private static boolean sameEmbeddingModel(RagConfiguration one, RagConfiguration other) {
        return embeddingProviderOf(one).equalsIgnoreCase(embeddingProviderOf(other))
                && Objects.equals(effectiveModelOf(one), effectiveModelOf(other));
    }

    private static String embeddingProviderOf(RagConfiguration knowledgeBase) {
        String provider = knowledgeBase.getEmbeddingProvider();
        return provider == null ? "openai" : provider.trim();
    }

    /** The named model, or the one the factory builds when none is named. */
    private static String effectiveModelOf(RagConfiguration knowledgeBase) {
        if ("azure-openai".equalsIgnoreCase(embeddingProviderOf(knowledgeBase))) {
            // Azure names its model by deployment; it takes no model parameter.
            Map<String, String> parameters = knowledgeBase.getEmbeddingParameters();
            String deployment = parameters == null ? null : parameters.get("deploymentName");
            return deployment == null || deployment.isBlank() ? EmbeddingParameters.AZURE_DEFAULT_DEPLOYMENT : deployment;
        }
        String model = IngestionPipeline.embeddingModelName(knowledgeBase);
        return model == null || model.isBlank()
                ? EmbeddingParameters.defaultModel(embeddingProviderOf(knowledgeBase))
                : model;
    }

    /**
     * Fired by a source's continuation: drains the documents an earlier run left in
     * its work table, under the knowledge base's current configuration, and lists
     * nothing.
     *
     * <p>
     * Starts no run when there is nothing to drain — a continuation armed as a
     * safety net before a run that then finished everything — so the run history
     * does not fill with empty runs. One the throttle gate holds is armed again for
     * when the gate opens: it is the only wake-up a source without a cron has.
     */
    public IngestionReport processContinuationFire(String ragConfigId, String sourceId,
                                                   Consumer<IngestionReport> onFinished) {
        RagConfiguration knowledgeBase;
        try {
            Integer version = ragStore.getCurrentResourceId(ragConfigId).getVersion();
            knowledgeBase = ragStore.read(ragConfigId, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return IngestionReport.skipped(sourceId, "Knowledge base " + ragConfigId + " is gone; nothing to drain");
        } catch (IResourceStore.ResourceStoreException e) {
            // A transient read failure: this one-shot is consumed by the skip, and a source
            // without a cron has no other wake-up, so arm the next one.
            if (continuations != null) {
                continuations.arm(ragConfigId, sourceId, Instant.now().plus(IngestionPipeline.CONTINUATION_DELAY));
            }
            return IngestionReport.skipped(sourceId, "Knowledge base " + ragConfigId
                    + " could not be read; the drain is retried");
        }
        IngestionSource source = knowledgeBase.findSource(sourceId);
        if (source == null || !source.isEnabled()) {
            return IngestionReport.skipped(sourceId, source == null
                    ? "Source " + sourceId + " no longer exists on this knowledge base"
                    : "Source is disabled");
        }
        try {
            // A stored source: a value saved before its bound existed must not stop it.
            source.validateStored();
        } catch (IllegalArgumentException e) {
            return IngestionReport.failed(null, source.effectiveId(), e.getMessage());
        }
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        if (stateStore.workCounts(sourceKey, Instant.now()).outstanding() == 0 && stateStore.owedRemovals(sourceKey).isEmpty()) {
            return IngestionReport.skipped(source.effectiveId(), "Nothing is queued for this source");
        }
        var heldUntil = pipeline.throttledUntil(ragConfigId, source);
        if (heldUntil.isPresent()) {
            if (continuations != null) {
                continuations.arm(ragConfigId, sourceIdOf(source), heldUntil.get());
            }
            return IngestionReport.heldBackByThrottle(source.effectiveId(), heldUntil.get());
        }
        Optional<String> admitted;
        try {
            admitted = runAsync(ragConfigId, knowledgeBase, source, IngestionRun.Trigger.CONTINUATION, onFinished);
        } catch (SourceCleanupPendingException e) {
            // Skipped, not failed, as for a scheduled fire. This fire is consumed, so it
            // arms the next one itself: a source without a cron has no other wake-up.
            if (continuations != null) {
                continuations.arm(ragConfigId, sourceIdOf(source), Instant.now().plus(IngestionPipeline.CONTINUATION_DELAY));
            }
            return IngestionReport.skipped(source.effectiveId(), e.getMessage());
        }
        return admitted
                .map(runId -> IngestionReport.started(runId, source.effectiveId()))
                .orElseGet(() -> {
                    // The slot is held — by a run, which re-arms when it ends, or by a
                    // maintenance claim (a file delete), which never does. This fire is
                    // consumed either way, so it arms the next one itself: without it, a
                    // source with no cron waits for "Run now".
                    if (continuations != null) {
                        continuations.arm(ragConfigId, sourceIdOf(source),
                                Instant.now().plus(IngestionPipeline.CONTINUATION_DELAY));
                    }
                    return IngestionReport.alreadyRunning(source.effectiveId());
                });
    }

    /** What a source's work table holds now — the drain's progress. */
    public WorkCounts workProgress(String ragConfigId, IngestionSource source) {
        return stateStore.workCounts(IngestionPipeline.stateKey(ragConfigId, source), Instant.now());
    }

    /**
     * Re-arms a source's poisoned documents and wakes its drain. The caller is
     * expected to have checked EDIT access.
     *
     * @return how many documents were re-armed
     */
    public int retryFailed(String ragConfigId, IngestionSource source) {
        Instant now = Instant.now();
        int rearmed = stateStore.retryFailedWork(IngestionPipeline.stateKey(ragConfigId, source), now);
        if (rearmed > 0 && continuations != null) {
            continuations.arm(ragConfigId, sourceIdOf(source), now.plusSeconds(5));
        }
        return rearmed;
    }

    /**
     * Makes the stored schedules match the knowledge base's sources.
     *
     * <p>
     * Delete-by-name then create, per source with a cron. Deterministic names make
     * this an upsert with no scan and no orphans — see
     * {@link RagIngestionSchedules} for what the alternative cost the draft.
     */
    public void syncSchedules(String ragConfigId, Integer version, RagConfiguration knowledgeBase,
                              Collection<String> previousSourceIds) {

        // Sources that existed before and do not now must lose their schedules.
        // Walking only the new document left the removed source's schedule in place,
        // still naming the old version, still crawling a third party on a cron with
        // nothing in the configuration to show for it.
        Set<String> currentIds = new HashSet<>();
        if (knowledgeBase.getSources() != null) {
            for (IngestionSource source : knowledgeBase.getSources()) {
                currentIds.add(sourceIdOf(source));
            }
        }
        if (previousSourceIds != null) {
            for (String previousId : previousSourceIds) {
                if (previousId != null && !currentIds.contains(previousId)) {
                    deleteScheduleQuietly(ragConfigId, previousId);
                }
            }
        }

        if (knowledgeBase.getSources() == null) {
            return;
        }
        for (IngestionSource source : knowledgeBase.getSources()) {
            String sourceId = sourceIdOf(source);
            String name = RagIngestionSchedules.scheduleName(ragConfigId, sourceId);
            try {
                scheduleStore.deleteSchedulesByName(name);
                if (!source.isEnabled()) {
                    // A disabled source drains nothing either; its queued work stays in
                    // the table for when it is enabled and listed again.
                    scheduleStore.deleteSchedulesByName(RagIngestionSchedules.continuationName(ragConfigId,
                            sourceId));
                }
                if (source.getCron() == null || source.getCron().isBlank() || !source.isEnabled()) {
                    continue;
                }
                String tooFrequent = intervalRefusal(source);
                if (tooFrequent != null) {
                    // Reached only by a writer that skipped requireAllowedIntervals —
                    // an import. Its other sources still get their schedules.
                    LOGGER.errorf("Ingestion source '%s' of knowledge base %s was NOT scheduled: %s",
                            LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                            tooFrequent);
                    continue;
                }
                scheduleStore.createSchedule(buildSchedule(ragConfigId, version, sourceId, name, source));
            } catch (IResourceStore.ResourceStoreException e) {
                // Surfaced, never swallowed: the draft returned 201 on create while its
                // schedule creation had failed, leaving a source that looked scheduled
                // and never ran.
                throw new IllegalStateException(
                        "Could not synchronise the ingestion schedule for source '" + source.getName() + "'", e);
            }
        }
    }

    /**
     * Refuses a cron that fires more often than the deployment allows
     * ({@code eddi.schedule.min-interval-seconds}), at the write boundary where the
     * operator is waiting for an answer.
     *
     * @throws IllegalArgumentException
     *             naming the source, for the caller to turn into a 400
     */
    public void requireAllowedIntervals(RagConfiguration knowledgeBase) {
        if (knowledgeBase == null || knowledgeBase.getSources() == null) {
            return;
        }
        for (IngestionSource source : knowledgeBase.getSources()) {
            if (source == null || source.getCron() == null || source.getCron().isBlank()) {
                continue;
            }
            String refusal = intervalRefusal(source);
            if (refusal != null) {
                throw new IllegalArgumentException("Ingestion source '" + source.getName() + "': " + refusal);
            }
        }
    }

    /** Why this source's cron is too frequent, or null when it is not. */
    private String intervalRefusal(IngestionSource source) {
        long interval;
        try {
            interval = CronParser.computeMinIntervalSeconds(source.getCron(), RagIngestionSchedules.ZONE);
        } catch (RuntimeException e) {
            // An unparseable cron is requireValidCrons' to report, with its own message.
            return null;
        }
        if (interval < minIntervalSeconds) {
            return "its cron fires every " + interval + "s, more often than the minimum of " + minIntervalSeconds
                    + "s this deployment allows (eddi.schedule.min-interval-seconds)";
        }
        return null;
    }

    void onStartup(@Observes StartupEvent event) {
        OrgJobs.run("startup:RagSourceIngestionService.onStartup", () -> onStartupBound(event));
    }

    private void onStartupBound(StartupEvent event) {
        repairUnarmedSchedules();
        // Off the startup thread: a retry talks to the vector store, which must not
        // hold up the boot. Its failures are logged by the sweep itself.
        Thread.ofVirtual().name("rag-pending-cleanups").start(OrgPropagation.wrap(() -> {
            try {
                retryAllPendingCleanups();
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not retry the owed cleanups of removed ingestion sources at startup");
            }
        }));
    }

    /**
     * The recurring form of the startup sweep: a record beyond the first page, or
     * one whose grant came back after the sweep, is reached by a later pass instead
     * of waiting for the next boot. Quarkus' scheduler like the other maintenance
     * sweeps; every node may run it, since each retry takes the source's
     * maintenance claim and a node that finds it taken skips the record.
     */
    @Scheduled(every = "${eddi.rag.ingestion.cleanup-sweep-interval:15m}", delayed = "10m", identity = "rag-pending-cleanup-sweep",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweepPendingCleanups() {
        OrgJobs.run("job:RagSourceIngestionService.sweepPendingCleanups", () -> sweepPendingCleanupsBound());
    }

    private void sweepPendingCleanupsBound() {
        try {
            retryAllPendingCleanups();
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not retry the owed cleanups of removed ingestion sources; the next sweep tries again");
        }
    }

    /**
     * Retries owed cleanups of every knowledge base — what reaches one whose
     * knowledge base was deleted, which sees no later update or run.
     *
     * <p>
     * Bounded by {@link #PENDING_CLEANUP_SWEEP_LIMIT}, least recently attempted
     * first. Every retry that does not settle its record notes the attempt, which
     * moves the record behind the others, so the next boot reaches the ones this
     * one did not, however many stay refused — a fixed "oldest 500" would have kept
     * selecting the same refused records while a later one, whose grant would allow
     * it, was never tried. What a sweep does not reach is also retried on the next
     * update or run of its knowledge base.
     *
     * @return how many owed cleanups were looked at
     */
    int retryAllPendingCleanups() {
        List<PendingCleanup> owed;
        try {
            owed = stateStore.listPendingCleanups(PENDING_CLEANUP_SWEEP_LIMIT);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not list the owed cleanups of removed ingestion sources");
            return 0;
        }
        for (PendingCleanup cleanup : owed) {
            retryPendingCleanup(cleanup);
        }
        return owed.size();
    }

    /**
     * Arms the ingestion schedules that were stored before their creator computed a
     * {@code nextFire}.
     *
     * <p>
     * Fixing {@code buildSchedule} only helps schedules written after the fix. The
     * rows already in the database read back {@code enabled=true} with a null
     * {@code nextFire}, which no poll can ever match, so without this an operator's
     * nightly crawl stays dead until somebody happens to re-save the knowledge base
     * — and nothing tells them to.
     *
     * <p>
     * Safe to run on every boot and on every node of a cluster: it only touches
     * rows that are enabled, marked as ingestion schedules, carry a cron and have
     * no {@code nextFire} at all, so after the first pass nothing matches.
     *
     * <p>
     * Two nodes do <em>not</em> compute the same occurrence: each uses its own
     * {@code Instant.now()}, so across a cron boundary one computes 10:01 and the
     * other 10:02, and an unconditional write let the slower node replace the
     * earlier fire with the later one — the schedule skips an occurrence. Arming
     * therefore goes through {@link IScheduleStore#armIfUnarmed}, which carries the
     * "still unarmed" condition in the write predicate itself. That is the only
     * place the nodes meet, so the first writer wins and every other one is a
     * no-op; a re-read before writing would only have narrowed the window, not
     * closed it.
     *
     * <p>
     * Failures are logged, never thrown: a repair that cannot read the store must
     * not stop the application from starting.
     *
     * @return what the sweep did, and whether it reached the end of the data —
     *         returned rather than only logged so a test can tell a finished sweep
     *         from a truncated one without reading log output
     */
    RepairResult repairUnarmedSchedules() {
        if (!scheduleRepairEnabled) {
            return new RepairResult(0, true);
        }
        int repaired = 0;
        boolean walkedEverything = false;
        try {
            for (int page = 0; page < REPAIR_MAX_PAGES; page++) {
                List<ScheduleConfiguration> batch = scheduleStore.readAllSchedules(REPAIR_PAGE_SIZE, page * REPAIR_PAGE_SIZE, true);
                if (batch == null || batch.isEmpty()) {
                    walkedEverything = true;
                    break;
                }
                for (ScheduleConfiguration schedule : batch) {
                    if (armIfUnarmed(schedule)) {
                        repaired++;
                    }
                }
                if (batch.size() < REPAIR_PAGE_SIZE) {
                    walkedEverything = true;
                    break;
                }
            }
        } catch (Exception e) {
            LOGGER.errorf(e, "Could not check stored ingestion schedules for a missing next fire time — "
                    + "any that were stored unarmed will not run until their knowledge base is saved again");
            return new RepairResult(repaired, false);
        }
        if (repaired > 0) {
            LOGGER.warnf("Armed %d ingestion schedule(s) that had been stored without a next fire time and "
                    + "could never have run", repaired);
        }
        if (!walkedEverything) {
            // Say so. A cap that truncates silently is worse than no cap: the
            // operator reads "armed 12 schedules" and has no way to tell a finished
            // repair from one that stopped a page short of the row they are waiting
            // on.
            LOGGER.warnf("Stopped checking stored schedules for a missing next fire time after %d rows (the "
                    + "startup sweep's own bound, not the end of the data). Any ingestion schedule beyond "
                    + "that point that was stored unarmed is still unarmed and will not run until its "
                    + "knowledge base is saved again. Re-run with a larger bound, or re-save the affected "
                    + "knowledge bases.", REPAIR_MAX_PAGES * REPAIR_PAGE_SIZE);
        }
        return new RepairResult(repaired, walkedEverything);
    }

    /**
     * What one startup sweep did.
     *
     * @param armed
     *            how many unarmed ingestion schedules were given a fire time
     * @param complete
     *            whether the walk reached the end of the data. {@code false} means
     *            it stopped at its own page bound (or on a store failure) and rows
     *            beyond that point were never examined — the difference between
     *            "there was nothing left to repair" and "we stopped looking", which
     *            a count alone cannot express
     */
    record RepairResult(int armed, boolean complete) {
    }

    /** @return whether this schedule was one of the broken ones, and was armed */
    private boolean armIfUnarmed(ScheduleConfiguration schedule) {
        if (schedule == null || schedule.getId() == null
                || !RagIngestionSchedules.isIngestionSchedule(schedule.getMetadata())
                || !schedule.isEnabled() || schedule.getNextFire() != null) {
            return false;
        }
        String cron = schedule.getCronExpression();
        if (cron == null || cron.isBlank()) {
            // No cron and no nextFire is a schedule that was never meant to fire on
            // its own; inventing a time for it would start crawling a third party
            // on a cadence nobody configured.
            return false;
        }
        try {
            // Read the cron in the zone the POLLER will use for this row, not in
            // RagIngestionSchedules.ZONE. armIfUnarmed writes only nextFire, so a
            // legacy row's null timeZone stays null, and every fire after the first
            // is re-armed through resolveTimeZone(null) — the deployment's
            // eddi.schedule.default-timezone. Arming in UTC regardless would hand a
            // non-UTC deployment exactly one interval of the wrong length, which is
            // the drift buildSchedule's setTimeZone fixed, moved onto the repair
            // path. The zone is read from the listed row rather than re-read: it is
            // the same field the poller resolves, and unlike nextFire nothing races
            // to change it.
            Instant nextFire = RagIngestionSchedules.firstFire(cron, pollerZoneOf(schedule));
            // No re-read first: the store's own predicate carries the "still unarmed"
            // condition, so a second round-trip would only narrow a window this write
            // already closes — and would still be reading a snapshot.
            //
            // A lost race is a success: another node armed the row a moment ago, so it
            // is armed. Only the count of rows THIS node repaired is affected, and that
            // number is a log line, not a decision.
            return scheduleStore.armIfUnarmed(schedule.getId(), nextFire);
        } catch (IllegalArgumentException | IResourceStore.ResourceStoreException e) {
            // One unrepairable row must not stop the sweep: the next one may be the
            // schedule somebody is waiting on.
            LOGGER.errorf(e, "Ingestion schedule %s has no next fire time and could not be given one — "
                    + "it will not run", LogSanitizer.sanitize(schedule.getId()));
            return false;
        }
    }

    /**
     * The zone {@code SchedulePollerService.resolveTimeZone} will read this
     * schedule's cron in: its own, when it names one, and otherwise the
     * deployment's default. Same fallback, same invalid-zone tolerance — a row
     * naming a zone the JDK does not know is re-armed by the poller in the default,
     * so arming it here in the default is what keeps the two agreeing.
     */
    private ZoneId pollerZoneOf(ScheduleConfiguration schedule) {
        String zone = schedule.getTimeZone();
        if (zone != null && !zone.isBlank()) {
            try {
                return ZoneId.of(zone);
            } catch (Exception e) {
                LOGGER.warnf("Ingestion schedule %s names time zone '%s', which is not a zone; arming it in %s, "
                        + "the same fallback the poller uses", LogSanitizer.sanitize(schedule.getId()),
                        LogSanitizer.sanitize(zone), defaultTimeZone);
            }
        }
        try {
            return ZoneId.of(defaultTimeZone);
        } catch (Exception e) {
            return RagIngestionSchedules.ZONE;
        }
    }

    /**
     * The id a source is addressed and keyed by.
     *
     * <p>
     * Delegates rather than repeating the rule: ingestion state, the schedule name
     * and the run reports all have to agree on it, and two copies of "id, or name
     * when it has none" is how they stop agreeing.
     */
    public static String sourceIdOf(IngestionSource source) {
        return source.effectiveId();
    }

    private void deleteScheduleQuietly(String ragConfigId, String sourceId) {
        try {
            scheduleStore.deleteSchedulesByName(RagIngestionSchedules.scheduleName(ragConfigId, sourceId));
            // And its continuation: a removed source has nothing left to drain.
            scheduleStore.deleteSchedulesByName(RagIngestionSchedules.continuationName(ragConfigId, sourceId));
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.errorf(e, "Could not remove the ingestion schedule for a removed source of knowledge base %s — "
                    + "it may keep crawling", LogSanitizer.sanitize(ragConfigId));
        }
    }

    /**
     * Removes every ingestion schedule belonging to a knowledge base's sources, and
     * everything its sources put into it — called once the knowledge base itself
     * has no readable version left.
     *
     * @return where content may still be, also of a source removed earlier; empty
     *         when everything is gone
     */
    public Set<OwedAt> removeSchedules(String ragConfigId, RagConfiguration knowledgeBase) {
        return removeSchedules(ragConfigId, knowledgeBase, null);
    }

    /**
     * Expands the store parameters of a knowledge base once, for a request that is
     * authorised for the binding and then has the removal use it.
     */
    public IngestionPipeline.PinnedDestination pinStore(String ragConfigId, RagConfiguration knowledgeBase) {
        return pipeline.pinDestination(ragConfigId, knowledgeBase);
    }

    /**
     * {@link #removeSchedules(String, RagConfiguration)} at the store
     * {@code pinned} names ({@link #pinStore}); {@code null} expands the store
     * parameters when they are needed.
     */
    public Set<OwedAt> removeSchedules(String ragConfigId, RagConfiguration knowledgeBase, IngestionPipeline.PinnedDestination pinned) {
        // The knowledge base is gone: every owed cleanup is due.
        retryPendingCleanups(ragConfigId);
        Set<OwedAt> owedAt = EnumSet.noneOf(OwedAt.class);
        // The records this call's refusals wrote: judged by the refusal, not again.
        Set<String> refused = new HashSet<>();
        String here = pinned != null ? pinned.destination() : destinationOrNull(ragConfigId, knowledgeBase);
        if (knowledgeBase != null && knowledgeBase.getSources() != null) {
            for (IngestionSource source : knowledgeBase.getSources()) {
                deleteScheduleQuietly(ragConfigId, sourceIdOf(source));
                Discarded discarded = discardSourceContent(ragConfigId, knowledgeBase, source, pinned);
                if (discarded.refusedAt() != null) {
                    refused.add(pendingCleanupKey(ragConfigId, knowledgeBase, source, discarded.refusedAt()));
                    owedAt.add(discarded.grantUnchecked() ? OwedAt.UNKNOWN : placeOf(discarded.refusedAt(), here));
                } else if (!discarded.vectors() || !discarded.files()) {
                    owedAt.add(OwedAt.UNKNOWN);
                }
            }
        }
        try {
            // Also those of sources the knowledge base no longer lists.
            for (PendingCleanup owed : stateStore.pendingCleanups(ragConfigId)) {
                if (!owed.isByHand() && !refused.contains(owed.cleanupKey())) {
                    owedAt.add(waitsForGrantOnly(owed) ? placeOf(owed.destination(), here) : OwedAt.UNKNOWN);
                }
            }
        } catch (RuntimeException e) {
            owedAt.add(OwedAt.UNKNOWN);
            LOGGER.warnf(e, "Could not read the cleanups knowledge base %s is owed, so its deletion cannot say what is left",
                    LogSanitizer.sanitize(ragConfigId));
        }
        return owedAt;
    }

    /**
     * Whether a removal is on record for a knowledge base that a retry makes, so
     * not one that waits for a permitted caller. Read from the records only:
     * nothing is judged or opened.
     *
     * @throws RuntimeException
     *             when the records cannot be read
     */
    public boolean owesARemoval(String ragConfigId) {
        return stateStore.pendingCleanups(ragConfigId).stream().anyMatch(owed -> !owed.isByHand());
    }

    /** Where content is that a deletion or an erasure did not remove. */
    public enum OwedAt {
        /**
         * The store the given configuration names. The removal waits for the vault
         * grant.
         */
        ITS_STORE,
        /**
         * Another one, which the knowledge base used earlier. The removal waits for the
         * vault grant.
         */
        ANOTHER_STORE,
        /**
         * It could not be told whether anything is left: a removal failed for another
         * reason than the grant, the grant could not be checked, or the removals on
         * record could not be read. The server log has the reason.
         */
        UNKNOWN
    }

    /**
     * Where a removal due at {@code destination} is, for a configuration whose
     * store is {@code here}. One that cannot be told to be the same counts as
     * another.
     */
    private static OwedAt placeOf(String destination, String here) {
        return IngestionPipeline.compareDestinations(destination, here) == IngestionPipeline.DestinationMatch.SAME
                ? OwedAt.ITS_STORE
                : OwedAt.ANOTHER_STORE;
    }

    /**
     * Removes everything a knowledge base holds: its sources' schedules, state,
     * files and vectors, and what was ingested directly. For an erasure, so unlike
     * {@link #removeSchedules} it throws when something could not be removed.
     *
     * <p>
     * One case does not throw: the vault grant of the store's secret refuses
     * knowledge-base work, or it could not be checked. Nothing connects then, the
     * removal is recorded (per source, and once for the knowledge base as a whole,
     * which also covers what was ingested directly) and retried like any owed one,
     * and the answer says where the vectors are, so that the deletion or erasure
     * this is part of can finish and say what is left. A store that is merely
     * unreachable still throws.
     *
     * <p>
     * Only for a knowledge base that can no longer be written to: deleted, or held
     * with {@link IRagStore#holdForErasure}. A recorded removal takes everything
     * under the knowledge base's tag whenever it is made.
     *
     * @return empty when everything is gone; otherwise where the vectors are whose
     *         removal waits for the vault grant; {@link OwedAt#UNKNOWN} when that
     *         grant could not be checked
     */
    public Set<OwedAt> eraseContent(String ragConfigId, RagConfiguration knowledgeBase) {
        return eraseContent(ragConfigId, knowledgeBase, null);
    }

    /**
     * {@link #eraseContent(String, RagConfiguration)} at the store
     * {@code authorised} names ({@link #pinStore}); {@code null} expands the store
     * parameters when they are needed.
     */
    public Set<OwedAt> eraseContent(String ragConfigId, RagConfiguration knowledgeBase, IngestionPipeline.PinnedDestination authorised) {
        // What earlier removals still owe is part of what has to be gone.
        retryPendingCleanups(ragConfigId);
        boolean complete = true;
        if (knowledgeBase.getSources() != null) {
            for (IngestionSource source : knowledgeBase.getSources()) {
                deleteScheduleQuietly(ragConfigId, sourceIdOf(source));
                Discarded discarded = discardSourceContent(ragConfigId, knowledgeBase, source, authorised);
                complete &= discarded.refusedAt() != null || (discarded.vectors() && discarded.files());
            }
        }
        // One expansion of the store parameters for the attempt and for the record of a
        // refused one: a variable repointed in between must not put another store on
        // record than the one the vectors are in.
        IngestionPipeline.PinnedDestination pinned = authorised != null ? authorised : pipeline.pinDestination(ragConfigId, knowledgeBase);
        try {
            pipeline.removeAllVectors(ragConfigId, knowledgeBase, pinned);
            clearOwedByHandAt(ragConfigId, pinned.destination());
        } catch (SecretResolver.SecretNotGrantedException e) {
            // Refused before anything was opened. On record for the whole knowledge
            // base: what was ingested directly belongs to no source, so no source's
            // record would ever remove it.
            if (!recordWholeRemoval(WHOLE_KNOWLEDGE_BASE, ragConfigId, knowledgeBase, pinned.destination(), linkOf(ragConfigId, knowledgeBase))) {
                throw new IllegalStateException("The removal of what knowledge base " + ragConfigId + " holds was refused by the vault "
                        + "grant and could not be recorded for a retry", e);
            }
            LOGGER.errorf("The vectors of knowledge base %s were not removed: %s. The removal is on record and is made once the "
                    + "grant allows it (retried at startup, every few minutes, and on the knowledge base's next change).",
                    LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(e.getMessage()));
        }
        // Settles what only the removal above was needed for.
        retryPendingCleanups(ragConfigId);
        // Every source of an update that was not stored was removed above.
        dropUnstoredAnnouncements(ragConfigId);
        // One owed by hand at another destination is not this removal's to make: it is
        // reported from its record.
        List<PendingCleanup> left = stateStore.pendingCleanups(ragConfigId).stream().filter(cleanup -> !cleanup.isByHand()).toList();
        Set<OwedAt> owedAt = EnumSet.noneOf(OwedAt.class);
        for (PendingCleanup owed : left) {
            Optional<SecretResolver.SecretNotGrantedException> refusal = grantRefusal(owed);
            complete &= refusal.isPresent();
            refusal.ifPresent(e -> owedAt.add(grantUnchecked(e) ? OwedAt.UNKNOWN : placeOf(owed.destination(), pinned.destination())));
        }
        if (!complete) {
            throw new IllegalStateException("Not everything knowledge base " + ragConfigId + " ingested could be removed");
        }
        return owedAt;
    }

    /**
     * {@link #eraseContent} for a request that may not open the knowledge base's
     * vector store (its caller is not a member of a space whose secret the store
     * uses): schedules, ingestion state and uploaded files go, which are EDDI's own
     * to remove; the store is never asked and no removal of vectors is recorded,
     * because a retry runs with no caller to hold to that rule. Files that could
     * not be deleted are recorded on their own: that retry opens no vector store.
     * Removals already on record for this knowledge base are left as they are. Who
     * makes the last configuration go records what is left with
     * {@link #oweRemovalByHand}.
     *
     * @throws IllegalStateException
     *             when a file or a source's state could not be removed
     */
    public void eraseContentWithoutStore(String ragConfigId, RagConfiguration knowledgeBase) {
        boolean complete = true;
        if (knowledgeBase.getSources() != null) {
            for (IngestionSource source : knowledgeBase.getSources()) {
                deleteScheduleQuietly(ragConfigId, sourceIdOf(source));
                try {
                    // First, so a run in flight loses its row and writes nothing more.
                    pipeline.forgetSourceState(ragConfigId, source);
                } catch (RuntimeException e) {
                    complete = false;
                    LOGGER.errorf(e, "Could not remove the state of source %s of knowledge base %s",
                            LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
                }
                if (source.isUpload() && !deleteFiles(ragConfigId, source, listFilesOrNull(ragConfigId, source), null)) {
                    complete = false;
                    recordPendingCleanup(ragConfigId, knowledgeBase, source, true, null);
                }
            }
        }
        if (!complete) {
            throw new IllegalStateException("Not everything knowledge base " + ragConfigId + " ingested could be removed");
        }
    }

    /**
     * The knowledge bases whose content is still owed a removal as a whole: the
     * ones an erasure or a permanent delete finished while the vault grant refused
     * the removal. Ids only.
     */
    public List<String> knowledgeBasesOwedARemoval() {
        return stateStore.knowledgeBasesOwed(PendingCleanup.WHOLE_KNOWLEDGE_BASE).stream().sorted().toList();
    }

    /**
     * What the removals the knowledge base is owed wait for, those left aside that
     * only a permitted caller settles; empty when none is on record any more.
     */
    public Set<WaitsFor> owedRemovalsWaitFor(String ragConfigId) {
        Set<WaitsFor> reasons = EnumSet.noneOf(WaitsFor.class);
        stateStore.pendingCleanups(ragConfigId).stream().filter(owed -> !owed.isByHand()).forEach(owed -> reasons.add(waitsFor(owed)));
        return reasons;
    }

    /**
     * The knowledge bases whose vectors wait for somebody who may open their store
     * ({@link #oweRemovalByHand}). Ids only.
     */
    public List<String> knowledgeBasesOwedByHand() {
        return stateStore.knowledgeBasesOwed(PendingCleanup.BY_HAND).stream().sorted().toList();
    }

    /**
     * Puts on record that the vectors of a personal knowledge base are still in its
     * store, for a permanent delete whose caller may not make the server open it.
     * No retry acts on the record; {@link #settleOwedByHand} does, for a caller who
     * may.
     *
     * @param pinned
     *            the store the caller was judged for ({@link #pinStore}); recorded
     *            as it is, never expanded again
     * @throws RuntimeException
     *             when it could not be recorded, or not linked to the owner; the
     *             caller must not finish then
     */
    public void oweRemovalByHand(String ragConfigId, RagConfiguration knowledgeBase, IngestionPipeline.PinnedDestination pinned) {
        String person = KnowledgeBaseAudience.personOf(knowledgeBase);
        String token = person == null ? null : erasureTokenOf(person);
        if (!recordWholeRemoval(PendingCleanup.BY_HAND, ragConfigId, knowledgeBase, pinned.destination(), token)) {
            throw new IllegalStateException("What is left in the vector store of knowledge base " + ragConfigId + " could not be recorded");
        }
    }

    /**
     * What {@link #settleOwedByHand} could not remove.
     *
     * @param knowledgeBase
     *            the store, as recorded: no owner, sources or embedding settings
     * @param notGranted
     *            the vault grant refused it; otherwise the caller may not open it
     * @param retried
     *            refused by the grant, but a removal of everything at the same
     *            store is on record too: its retry settles this one
     */
    public record StillByHand(RagConfiguration knowledgeBase, boolean notGranted, boolean retried) {
    }

    /**
     * Makes the removals {@link #oweRemovalByHand} recorded, for a request whose
     * caller may open the store concerned, and drops each record once its removal
     * succeeded. Entries somebody already deleted in the store are no obstacle: the
     * removal then finds none. One that fails does not keep the others from being
     * tried.
     *
     * @param mayOpenStore
     *            whether the caller may open the store of a recorded knowledge
     *            base; asked before anything connects, of the parameters as
     *            recorded and as expanded for the removal
     * @throws IllegalStateException
     *             when a permitted removal failed, once every other one was tried;
     *             it stays on record
     */
    public List<StillByHand> settleOwedByHand(String ragConfigId, Predicate<RagConfiguration> mayOpenStore) {
        List<StillByHand> left = new ArrayList<>();
        RuntimeException failed = null;
        for (PendingCleanup owed : stateStore.pendingCleanups(ragConfigId)) {
            if (!owed.isByHand()) {
                continue;
            }
            try {
                settleOneOwedByHand(owed, mayOpenStore).ifPresent(left::add);
            } catch (RuntimeException e) {
                LOGGER.warnf("A removal owed by hand for knowledge base %s failed (%s); it stays owed", LogSanitizer.sanitize(ragConfigId),
                        e.getClass().getSimpleName());
                failed = failed == null ? e : failed;
            }
        }
        if (failed != null) {
            throw new IllegalStateException("Not everything knowledge base " + ragConfigId + " left in its stores could be removed", failed);
        }
        return left;
    }

    /** @return what could not be removed; empty when nothing is left to say */
    private Optional<StillByHand> settleOneOwedByHand(PendingCleanup owed, Predicate<RagConfiguration> mayOpenStore) {
        String ragConfigId = owed.ragConfigId();
        RagConfiguration target = readTargetOrNull(owed);
        if (target != null && !mayOpenStore.test(target)) {
            return Optional.of(new StillByHand(target, false, false));
        }
        IngestionPipeline.PinnedDestination pinned = null;
        if (target != null) {
            try {
                pinned = pipeline.pinDestination(ragConfigId, target);
            } catch (RuntimeException e) {
                noteAttempt(owed);
                throw new IllegalStateException("The store of what knowledge base " + ragConfigId + " left could not be determined", e);
            }
            // The very binding the removal uses: a variable may have been changed
            // since the parameters were judged as recorded.
            RagConfiguration bound = readTargetOrNull(owed);
            bound.setStoreParameters(pinned.binding());
            if (!mayOpenStore.test(bound)) {
                return Optional.of(new StillByHand(target, false, false));
            }
        }
        settleWholeKnowledgeBase(owed, pinned);
        if (stillRecorded(owed).isEmpty()) {
            return Optional.empty();
        }
        Optional<SecretResolver.SecretNotGrantedException> refusal = grantRefusal(owed);
        boolean retried = stateStore.pendingCleanups(ragConfigId).stream().filter(PendingCleanup::isWholeKnowledgeBase)
                .anyMatch(whole -> IngestionPipeline.compareDestinations(whole.destination(),
                        owed.destination()) == IngestionPipeline.DestinationMatch.SAME);
        boolean unchecked = refusal.filter(RagSourceIngestionService::grantUnchecked).isPresent();
        if (refusal.isEmpty() || unchecked && !retried) {
            throw new IllegalStateException("The vectors knowledge base " + ragConfigId + " left in its store could not be removed");
        }
        return unchecked ? Optional.empty() : Optional.of(new StillByHand(target, true, retried));
    }

    /** Drops what is owed by hand at a destination that has just been emptied. */
    private void clearOwedByHandAt(String ragConfigId, String destination) {
        stateStore.pendingCleanups(ragConfigId).stream().filter(PendingCleanup::isByHand)
                .filter(owed -> owed.destination() != null && IngestionPipeline.compareDestinations(owed.destination(),
                        destination) == IngestionPipeline.DestinationMatch.SAME)
                .forEach(this::clearPendingCleanup);
    }

    /**
     * Derives the token an owed removal is linked to an erased person by. Set by
     * the container; without it nothing can be linked or looked up, and both fail.
     */
    private GdprPseudonymizer pseudonymizer;

    @Inject
    void usePseudonymizer(GdprPseudonymizer gdprPseudonymizer) {
        this.pseudonymizer = gdprPseudonymizer;
    }

    private String erasureTokenOf(String userId) {
        if (pseudonymizer == null) {
            throw new IllegalStateException("No GDPR pseudonymizer: owed removals cannot be linked to an erasure");
        }
        return pseudonymizer.stableTokenFor(userId);
    }

    /**
     * The {@link PendingCleanup#erasureToken} a removal is recorded with, from the
     * configuration it is about: a run still going when its knowledge base was
     * erased holds that configuration, so what it records afterwards is found as
     * well.
     */
    private String linkOf(String ragConfigId, RagConfiguration knowledgeBase) {
        String person = KnowledgeBaseAudience.personOf(knowledgeBase);
        if (person == null) {
            return KnowledgeBaseAudience.isOwnerOnly(knowledgeBase) ? null : PendingCleanup.NOBODYS;
        }
        try {
            return erasureTokenOf(person);
        } catch (RuntimeException e) {
            // The debt matters more than its link: without a record nothing would ever
            // make the removal.
            LOGGER.errorf(e, "An owed removal of knowledge base %s is recorded without the link to its owner; once the "
                    + "knowledge base is gone an erasure lists it for review only", LogSanitizer.sanitize(ragConfigId));
            return null;
        }
    }

    /**
     * Derives the owner's token before a run of a personal knowledge base starts.
     * The pseudonymizer keeps the salt it needs from then on for as long as this
     * server runs, so what the run comes to owe can be linked to the owner whatever
     * state the database is in when it ends.
     */
    private void requireOwnerLink(RagConfiguration knowledgeBase, IngestionSource source) {
        try {
            requireOwnerLink(knowledgeBase);
        } catch (RuntimeException e) {
            LOGGER.warnf("Source '%s' is not run: the token that links what it ingests to the knowledge base's owner could not be "
                    + "derived (%s)", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(e.getMessage()));
            throw new SourceCleanupPendingException("Source '" + source.getName() + "' cannot run yet: EDDI could not read what it needs "
                    + "to link this personal knowledge base's content to its owner for a later erasure. This passes once the "
                    + "database answers; run the source again. A scheduled source runs at its next time.");
        }
    }

    /**
     * The same before a single document is written into a personal knowledge base.
     *
     * @throws RuntimeException
     *             when the token could not be derived
     */
    public void requireOwnerLink(RagConfiguration knowledgeBase) {
        String person = KnowledgeBaseAudience.personOf(knowledgeBase);
        if (person != null) {
            erasureTokenOf(person);
        }
    }

    /**
     * Records that the chunks one direct ingestion wrote are owed a removal, in the
     * store it wrote to, linked to the owner in the configuration it ran with. A
     * retry removes them as it does everything else that is owed.
     *
     * @param storeBinding
     *            the store parameters the ingestion wrote with
     * @return whether it is on record
     */
    public boolean oweIngestionRemoval(String ragConfigId, RagConfiguration knowledgeBase, Map<String, String> storeBinding,
                                       String ingestionId) {
        String destination;
        try {
            destination = pipeline.destinationOf(ragConfigId, knowledgeBase, storeBinding);
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not tell which store an ingestion into knowledge base %s wrote to", LogSanitizer.sanitize(ragConfigId));
            return false;
        }
        return recordWholeRemoval(PendingCleanup.ONE_INGESTION + ingestionId + "/", ragConfigId, knowledgeBase, destination,
                linkOf(ragConfigId, knowledgeBase));
    }

    /**
     * Links what {@code ragConfigId} still owes to {@code userId}, whose personal
     * knowledge base it was, by a keyed token: for records written before
     * {@link #linkOf} was. Called before the knowledge base stops naming them. The
     * link goes with the owed removal.
     *
     * @throws RuntimeException
     *             when it could not be stored; the caller must not finish then
     */
    public void linkOwedRemovalsTo(String ragConfigId, String userId) {
        stateStore.linkPendingCleanupsToErasure(ragConfigId, erasureTokenOf(userId));
    }

    /**
     * The knowledge bases that name nobody any more and still owe the removal of
     * what one of their sources ingested, on a record that does not say whose they
     * were. One that still has a configuration naming its owner is left out: that
     * person's erasure removes everything it holds. Ids only.
     */
    public List<String> knowledgeBasesOwedUnlinked() throws IResourceStore.ResourceStoreException {
        List<String> unlinked = new ArrayList<>();
        for (String id : stateStore.knowledgeBasesOwedWithoutLink()) {
            RagConfiguration newest = ragStore.readNewestIncludingDeleted(id);
            if (newest == null || KnowledgeBaseAudience.isOrphaned(newest)) {
                unlinked.add(id);
            }
        }
        return unlinked.stream().sorted().toList();
    }

    /** What an owed removal waits for. */
    public enum WaitsFor {
        /** The vault grant of the store's secret; then EDDI makes it by itself. */
        GRANT,
        /** A caller who may open the store: {@link #settleOwedByHand}. */
        PERMITTED_CALLER,
        /** The next retry: the last attempt failed. */
        RETRY
    }

    /**
     * The knowledge bases that were {@code userId}'s and still owe a removal, by
     * id, with what each waits for. A removal recorded without the link to its
     * owner is not among them; {@link #knowledgeBasesOwedARemoval} or
     * {@link #knowledgeBasesOwedUnlinked} has it.
     */
    public Map<String, Set<WaitsFor>> knowledgeBasesOwedTo(String userId) {
        Map<String, Set<WaitsFor>> owed = new TreeMap<>();
        for (String id : stateStore.knowledgeBasesOwedToErasure(erasureTokenOf(userId))) {
            for (PendingCleanup cleanup : stateStore.pendingCleanups(id)) {
                owed.computeIfAbsent(id, key -> EnumSet.noneOf(WaitsFor.class)).add(waitsFor(cleanup));
            }
        }
        return owed;
    }

    private WaitsFor waitsFor(PendingCleanup owed) {
        return owed.isByHand() ? WaitsFor.PERMITTED_CALLER : waitsForGrantOnly(owed) ? WaitsFor.GRANT : WaitsFor.RETRY;
    }

    /** See {@link PendingCleanup#WHOLE_KNOWLEDGE_BASE}. */
    static final String WHOLE_KNOWLEDGE_BASE = PendingCleanup.WHOLE_KNOWLEDGE_BASE;

    static boolean isWholeKnowledgeBase(PendingCleanup cleanup) {
        return cleanup.isWholeKnowledgeBase();
    }

    /**
     * Records that every vector of the knowledge base — or, with
     * {@link PendingCleanup#ONE_INGESTION}, those of one ingestion — is owed a
     * removal, pinned to the {@code destination} the attempt addressed. It names no
     * source and nobody's id: the store's type, parameters, name and layout
     * ({@link #deletionTarget}) and the destination digest, which is all the
     * removal needs once the knowledge base itself is gone.
     */
    private boolean recordWholeRemoval(String keyPrefix, String ragConfigId, RagConfiguration knowledgeBase, String destination,
                                       String erasureToken) {
        try {
            RagConfiguration target = deletionTarget(knowledgeBase);
            if (KnowledgeBaseStorage.usesIdNamespace(knowledgeBase)) {
                // In the per-id layout the store is addressed by the id alone. The name
                // is the owner's own words, and this record outlives the erasure.
                target.setName(null);
            }
            stateStore.recordPendingCleanup(new PendingCleanup(keyPrefix + ragConfigId + "@" + destination, ragConfigId,
                    jsonSerialization.serialize(target), null, Instant.now(), destination, 0, null, false, UUID.randomUUID().toString(),
                    null, erasureToken));
            return true;
        } catch (IOException | RuntimeException e) {
            LOGGER.errorf(e, "Could not record the refused removal of what knowledge base %s holds for a retry",
                    LogSanitizer.sanitize(ragConfigId));
            return false;
        }
    }

    /**
     * Whether {@code cleanup} still owes vectors for no other reason than the vault
     * grant refusing knowledge-base work at the destination it is pinned to. Asked
     * of the grant only: nothing is opened.
     */
    private boolean waitsForGrantOnly(PendingCleanup cleanup) {
        return grantRefusal(cleanup).filter(e -> !grantUnchecked(e)).isPresent();
    }

    /**
     * Whether {@code refusal} says that the grant could not be checked (the vault
     * did not answer, or the stored grant is not believed) and so nothing about
     * what it allows: opening the grant is then not the remedy.
     */
    public static boolean grantUnchecked(SecretResolver.SecretNotGrantedException refusal) {
        return refusal instanceof SecretResolver.SecretChangingException
                || refusal.getCause() instanceof SecretResolver.SecretChangingException;
    }

    /**
     * Why the store's secret is withheld from the removal {@code cleanup} owes;
     * empty when it is not, or the removal waits for something else.
     */
    private Optional<SecretResolver.SecretNotGrantedException> grantRefusal(PendingCleanup cleanup) {
        if (cleanup.vectorsRemoved()) {
            return Optional.empty();
        }
        try {
            RagConfiguration target = jsonSerialization.deserialize(cleanup.knowledgeBase(), RagConfiguration.class);
            if (target == null) {
                return Optional.empty();
            }
            IngestionPipeline.PinnedDestination pinned = pipeline.pinDestination(cleanup.ragConfigId(), target);
            if (cleanup.destination() != null && IngestionPipeline.compareDestinations(cleanup.destination(),
                    pinned.destination()) != IngestionPipeline.DestinationMatch.SAME) {
                return Optional.empty();
            }
            pipeline.requireCanForget(target, pinned);
            return Optional.empty();
        } catch (SecretResolver.SecretNotGrantedException e) {
            return Optional.of(e);
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Settles a removal owed for a knowledge base as a whole: every vector that
     * carries its tag, at the destination the record is pinned to, once the grant
     * allows it. Only personal knowledge bases have such a record, and only once
     * they are deleted or held for an erasure ({@link #eraseContent}): nobody may
     * give one new settings or content from then on
     * ({@code KnowledgeBaseOwnerGuard#requireOwner}). A server of an earlier
     * version does not know that rule, and its save turns the knowledge base into
     * an ordinary one under the same id: then the removal is held
     * ({@link #isInOrdinaryUse}). It runs under a claim of its own, one per
     * knowledge base, and only while the record is there when read under that
     * claim.
     * <p>
     * What one direct ingestion left ({@link PendingCleanup#ingestionId}) is
     * settled the same way, by its own id as well as the tag: its knowledge base
     * may still be in use.
     *
     * @param authorised
     *            the binding a caller was authorised for; {@code null} expands the
     *            store parameters now
     */
    private void settleWholeKnowledgeBase(PendingCleanup recorded, IngestionPipeline.PinnedDestination authorised) {
        String ragConfigId = recorded.ragConfigId();
        RagConfiguration target = readTargetOrNull(recorded);
        if (target == null) {
            LOGGER.errorf("The owed removal %s of knowledge base %s cannot be read; it stays owed",
                    LogSanitizer.sanitize(recorded.cleanupKey()), LogSanitizer.sanitize(ragConfigId));
            noteAttempt(recorded);
            return;
        }
        IngestionPipeline.PinnedDestination pinned;
        try {
            pinned = authorised != null ? authorised : pipeline.pinDestination(ragConfigId, target);
            if (recorded.destination() != null && IngestionPipeline.compareDestinations(recorded.destination(),
                    pinned.destination()) != IngestionPipeline.DestinationMatch.SAME) {
                LOGGER.errorf("The owed removal of what knowledge base %s holds is held: its store parameters now resolve to "
                        + "another destination than the one its vectors are in. It stays owed until they resolve there again.",
                        LogSanitizer.sanitize(ragConfigId));
                noteAttempt(recorded);
                return;
            }
            // Asked first, of the expansion just compared: a removal the grant still
            // refuses opens nothing.
            pipeline.requireCanForget(target, pinned);
        } catch (SecretResolver.SecretNotGrantedException e) {
            LOGGER.warnf("The owed removal of what knowledge base %s holds is still refused: %s. It stays owed",
                    LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(e.getMessage()));
            noteAttempt(recorded);
            return;
        } catch (RuntimeException e) {
            LOGGER.warnf("The owed removal of what knowledge base %s holds failed (%s); it stays owed",
                    LogSanitizer.sanitize(ragConfigId), e.getClass().getSimpleName());
            noteAttempt(recorded);
            return;
        }
        underClaim(recorded, wholeKnowledgeBaseClaim(), lease -> settleWholeUnderClaim(recorded, target, pinned, lease));
    }

    private RagConfiguration readTargetOrNull(PendingCleanup recorded) {
        try {
            return jsonSerialization.deserialize(recorded.knowledgeBase(), RagConfiguration.class);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * What the claim of a whole knowledge base's removal is held on: a source key
     * no configured source has (the marker ends in a slash, and starts no source's
     * key).
     */
    private static IngestionSource wholeKnowledgeBaseClaim() {
        var claim = new IngestionSource();
        claim.setId(WHOLE_KNOWLEDGE_BASE);
        claim.setName("(everything)");
        return claim;
    }

    /**
     * @return the record when it is still owed, {@code null} once it is settled
     */
    private PendingCleanup settleWholeUnderClaim(PendingCleanup recorded, RagConfiguration target,
                                                 IngestionPipeline.PinnedDestination pinned, MaintenanceClaimLease lease) {
        String ragConfigId = recorded.ragConfigId();
        if (stillRecorded(recorded).isEmpty()) {
            // Settled by another retry since it was listed: what carries the tag now is
            // the knowledge base's new content.
            return null;
        }
        String ingestionId = recorded.ingestionId();
        if (ingestionId == null && isInOrdinaryUse(ragConfigId)) {
            return recorded;
        }
        if (!lease.held()) {
            return recorded;
        }
        if (ingestionId != null) {
            pipeline.removeIngestion(ragConfigId, target, pinned, ingestionId);
        } else {
            pipeline.removeAllVectors(ragConfigId, target, pinned);
        }
        if (!lease.confirm()) {
            LOGGER.warnf("The claim on the owed removal of what knowledge base %s holds was lost while it ran; it stays owed",
                    LogSanitizer.sanitize(ragConfigId));
            return recorded;
        }
        LOGGER.infof("The vectors knowledge base %s still owed a removal were removed (%s)", LogSanitizer.sanitize(ragConfigId),
                ingestionId != null ? "one ingestion's" : "all of them");
        clearPendingCleanup(recorded);
        if (ingestionId == null) {
            clearOwedByHandAt(ragConfigId, pinned.destination());
        }
        return null;
    }

    /**
     * Whether the newest version of a knowledge base that owes the removal of
     * everything it held is no personal one any more. What carries its tag may then
     * be newer content, which that removal must not take. {@code false} for a
     * knowledge base that no longer exists; deleting it for good is also what lets
     * a held removal go on.
     *
     * @throws IllegalStateException
     *             when it cannot be read; nothing may be removed then
     */
    private boolean isInOrdinaryUse(String ragConfigId) {
        RagConfiguration newest;
        try {
            newest = ragStore.readNewestIncludingDeleted(ragConfigId);
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("The newest version of knowledge base " + ragConfigId + " could not be read", e);
        }
        if (newest == null || KnowledgeBaseAudience.isOwnerOnly(newest)) {
            return false;
        }
        LOGGER.errorf("The owed removal of what knowledge base %s held is held: it was erased or deleted as a personal knowledge base, but "
                + "a server of an earlier version has stored it as an ordinary one since, and the removal would take what was added. It "
                + "stays owed until that knowledge base is deleted permanently.", LogSanitizer.sanitize(ragConfigId));
        return true;
    }

    /**
     * Whether storing {@code updated} over {@code previous} takes content out of
     * the vector store: a source was removed, or changed into a kind that cannot
     * own what it ingested.
     */
    public boolean removesSourceContent(RagConfiguration previous, RagConfiguration updated) {
        return !sourcesToDiscard(previous, updated).isEmpty();
    }

    /**
     * Refuses an update whose removed sources could not be cleaned up: when the
     * vault grant withholds the store key from knowledge-base work, the update
     * would save, the cleanup would fail, and the removed sources' content would
     * stay retrievable with nothing left to list it (#1179). Called before the
     * write. Throws {@code SecretResolver.SecretNotGrantedException} when the
     * cleanup could not run.
     */
    public void requireRemovalAuthorized(RagConfiguration previous, RagConfiguration updated) {
        requireRemovalAuthorized(previous, updated, null);
    }

    /**
     * @param authorised
     *            the store parameters the caller was judged by, for this check,
     *            {@link #announceRemovals} and {@link #discardRemovedSources}
     *            alike; {@code null} expands them in each
     */
    public void requireRemovalAuthorized(RagConfiguration previous, RagConfiguration updated,
                                         IngestionPipeline.PinnedDestination authorised) {
        if (sourcesToDiscard(previous, updated).isEmpty()) {
            return;
        }
        if (authorised == null) {
            pipeline.requireCanForget(previous);
        } else {
            pipeline.requireCanForget(previous, authorised);
        }
    }

    /**
     * A removal on record for an update that is about to be stored.
     *
     * @param activeRunId
     *            the run, or other claim, that held the source before the update
     *            was stored; {@code null} for none
     */
    public record Announced(PendingCleanup cleanup, String activeRunId) {
    }

    /**
     * Records the removals an update is about to owe, before it is stored.
     *
     * <p>
     * From the moment the update is stored, a run of a source that replaced a
     * removed one can start. While the removal is on record such a run is refused,
     * so it cannot write what the removal, which matches by the source's key, would
     * take. And a server that stops between storing the update and the removal
     * leaves the record behind for a later retry.
     *
     * <p>
     * An announcement alone deletes nothing: a retry acts on it only when the
     * version that followed {@code version} no longer has the source
     * ({@link #removalIsDue}). It is a record of its own, so it changes no removal
     * already owed for the source.
     *
     * <p>
     * Written first and confirmed once {@code version} has been read as the newest
     * one again. A confirmed record is therefore older than the version that
     * follows, and no source that took the place in it has written anything yet. An
     * unconfirmed one belongs to an update that was never stored.
     *
     * @param version
     *            the version the update replaces; nothing is recorded when it is no
     *            longer the newest, since the update is then refused
     * @return what was recorded, for {@link #discardRemovedSources} or
     *         {@link #withdrawAnnounced}; a removal that could not be recorded is
     *         missing and handled without a record
     */
    public List<Announced> announceRemovals(String ragConfigId, Integer version, RagConfiguration previous,
                                            RagConfiguration updated) {
        return announceRemovals(ragConfigId, version, previous, updated, null);
    }

    /**
     * @param authorised
     *            as for {@link #requireRemovalAuthorized}
     */
    public List<Announced> announceRemovals(String ragConfigId, Integer version, RagConfiguration previous,
                                            RagConfiguration updated, IngestionPipeline.PinnedDestination authorised) {
        List<Announced> announced = new ArrayList<>();
        for (IngestionSource source : sourcesToDiscard(previous, updated)) {
            PendingCleanup recorded = null;
            try {
                if (!isNewest(ragConfigId, version)) {
                    break;
                }
                recorded = announcement(ragConfigId, version, previous, source, authorised);
                stateStore.recordPendingCleanup(recorded);
                // Before the version is confirmed: a run seen here is older than the update.
                String activeRunId = holderOf(ragConfigId, source);
                if (isNewest(ragConfigId, version) && stateStore.notePendingCleanupAttempt(recorded, Instant.now())) {
                    announced.add(new Announced(recorded, activeRunId));
                    continue;
                }
            } catch (IOException | RuntimeException e) {
                LOGGER.warnf(e, "Could not record the removal of source %s of knowledge base %s before the update that causes it",
                        LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            }
            if (recorded != null) {
                clearPendingCleanup(recorded);
            }
        }
        return announced;
    }

    /**
     * The run, or other claim, that holds the source; {@code null} for none, and
     * when it cannot be read: the removal then stops nothing and waits for whatever
     * holds the source.
     */
    private String holderOf(String ragConfigId, IngestionSource source) {
        try {
            return stateStore.activeRun(IngestionPipeline.stateKey(ragConfigId, source)).map(IngestionRun::runId).orElse(null);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read which run holds source %s of knowledge base %s; its removal waits for that run",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            return null;
        }
    }

    /**
     * Takes back what {@link #announceRemovals} recorded for an update that was
     * refused.
     */
    public void withdrawAnnounced(List<Announced> announced) {
        announced.forEach(removal -> clearPendingCleanup(removal.cleanup()));
    }

    private boolean isNewest(String ragConfigId, Integer version) {
        try {
            return version != null && version.equals(ragStore.getNewestVersionIncludingDeleted(ragConfigId));
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        }
    }

    /**
     * Starts the {@link PendingCleanup#recordId} of an announced removal, followed
     * by the version its update replaces.
     */
    private static final String ANNOUNCED = "update:";

    /** How long an announced removal is left to the update that announced it. */
    private static final Duration ANNOUNCEMENT_GRACE = Duration.ofMinutes(1);

    /**
     * The record of a removal an update will owe, not confirmed yet
     * ({@code attempts} is 0). Under a key of its own.
     */
    private PendingCleanup announcement(String ragConfigId, Integer version, RagConfiguration previous, IngestionSource source,
                                        IngestionPipeline.PinnedDestination authorised)
            throws IOException {
        String destination = authorised != null ? authorised.destination() : pipeline.destinationOf(ragConfigId, previous);
        String recordId = ANNOUNCED + version + ":" + UUID.randomUUID();
        return new PendingCleanup(pendingCleanupKey(ragConfigId, previous, source, destination) + "#" + recordId, ragConfigId,
                jsonSerialization.serialize(deletionTarget(previous)), jsonSerialization.serialize(sourceIdentity(source)),
                Instant.now(), destination, 0, null, false, recordId, generationAt(ragConfigId, source, destination),
                linkOf(ragConfigId, previous));
    }

    private static boolean isAnnounced(PendingCleanup cleanup) {
        return cleanup.recordId() != null && cleanup.recordId().startsWith(ANNOUNCED);
    }

    /**
     * Starts the {@link PendingCleanup#recordId} of a removal owed for what one run
     * wrote, followed by the run.
     */
    private static final String OF_RUN = "run:";

    /**
     * Before the run in such a record when its source is still there with another
     * scope: what the run wrote is removed all the same.
     */
    private static final String WITHDRAWN = "withdrawn:";

    /**
     * Records what an ended run may have left, under a key of its own: beside a
     * removal of the whole source, which it neither replaces nor becomes. Its retry
     * settles it as any other, except where a source of another kind has taken the
     * key over: then only what the run wrote is removed.
     *
     * @param destination
     *            the store the run wrote to
     * @return whether it was recorded
     */
    private boolean recordRunCleanup(String ragConfigId, RagConfiguration ranWith, IngestionSource source, String runId,
                                     String destination) {
        try {
            String recordId = OF_RUN + runId;
            stateStore.recordPendingCleanup(new PendingCleanup(pendingCleanupKey(ragConfigId, ranWith, source, destination) + "#" + recordId,
                    ragConfigId, jsonSerialization.serialize(deletionTarget(ranWith)), jsonSerialization.serialize(sourceIdentity(source)),
                    Instant.now(), destination, 0, null, false, recordId, generationAt(ragConfigId, source, destination),
                    linkOf(ragConfigId, ranWith)));
            return true;
        } catch (IOException | RuntimeException e) {
            LOGGER.errorf(e, "Could not record for a retry what run %s of source %s of knowledge base %s wrote",
                    LogSanitizer.sanitize(runId), LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            return false;
        }
    }

    /** The run whose content alone {@code cleanup} may owe, or {@code null}. */
    private static String runOf(PendingCleanup cleanup) {
        if (cleanup.recordId() == null || !cleanup.recordId().startsWith(OF_RUN)) {
            return null;
        }
        return cleanup.recordId().substring((isWithdrawn(cleanup) ? OF_RUN + WITHDRAWN : OF_RUN).length());
    }

    private static boolean isWithdrawn(PendingCleanup cleanup) {
        return cleanup.recordId() != null && cleanup.recordId().startsWith(OF_RUN + WITHDRAWN);
    }

    private IngestionPipeline.PinnedDestination pinnedOrNull(String ragConfigId, RagConfiguration knowledgeBase) {
        try {
            return pipeline.pinDestination(ragConfigId, knowledgeBase);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not tell which vector store knowledge base %s uses: %s", LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Whether a retry may act on {@code cleanup}. Always for a removal that is
     * owed. An announced one is dropped here when its update was not stored, and
     * left alone while that is open.
     */
    private boolean removalIsDue(PendingCleanup cleanup) {
        if (!isAnnounced(cleanup)) {
            return true;
        }
        String ragConfigId = cleanup.ragConfigId();
        try {
            int replaced = replacedVersion(cleanup);
            Integer current = currentVersion(ragConfigId);
            if (current != null && current <= replaced) {
                // Not stored, or not yet. The source is still there, and only a source of
                // another kind would have to wait for the record.
                return false;
            }
            // Read again, after the version: the listing may be older than the
            // confirmation. An update confirms before it is stored, so one still
            // unconfirmed once the version has moved on can no longer be stored.
            Optional<PendingCleanup> stored = stillRecorded(cleanup);
            if (stored.isEmpty()) {
                return false;
            }
            IngestionSource source = readSource(cleanup);
            if (stored.get().attempts() == 0 || source == null || current != null && hasStill(ragConfigId, replaced + 1, source)) {
                LOGGER.infof("The update that was to remove a source of knowledge base %s was not stored; its removal is dropped",
                        LogSanitizer.sanitize(ragConfigId));
                clearPendingCleanup(cleanup);
                return false;
            }
            // Left to the server that stored the update for a moment.
            return cleanup.recordedAt() == null || !Instant.now().isBefore(cleanup.recordedAt().plus(ANNOUNCEMENT_GRACE));
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.warnf(e, "Could not tell whether the update that announced the removal %s was stored; it is decided later",
                    LogSanitizer.sanitize(cleanup.cleanupKey()));
            return false;
        }
    }

    private static int replacedVersion(PendingCleanup announced) {
        return Integer.parseInt(announced.recordId().split(":", 3)[1]);
    }

    /** The current version, or null when the knowledge base is gone. */
    private Integer currentVersion(String ragConfigId) throws IResourceStore.ResourceStoreException {
        try {
            return ragStore.getCurrentResourceId(ragConfigId).getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        }
    }

    /**
     * Drops the announcements of updates that were not stored. They owe nothing and
     * would never become due on a knowledge base that no update moves on, and an
     * erasure waits for every record.
     */
    private void dropUnstoredAnnouncements(String ragConfigId) {
        List<PendingCleanup> announced = stateStore.pendingCleanups(ragConfigId).stream()
                .filter(RagSourceIngestionService::isAnnounced).toList();
        if (announced.isEmpty()) {
            return;
        }
        try {
            Integer current = currentVersion(ragConfigId);
            for (PendingCleanup cleanup : announced) {
                if (current != null && current <= replacedVersion(cleanup)) {
                    clearPendingCleanup(cleanup);
                }
            }
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Could not read knowledge base " + ragConfigId, e);
        }
    }

    /**
     * Whether {@code version} of the knowledge base, or the current one when that
     * version is not kept, has {@code source} in the same kind.
     */
    private boolean hasStill(String ragConfigId, int version, IngestionSource source) throws IResourceStore.ResourceStoreException {
        RagConfiguration stored;
        try {
            stored = ragStore.read(ragConfigId, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            stored = currentKnowledgeBase(ragConfigId).orElse(null);
        }
        IngestionSource now = stored == null ? null : stored.findSource(sourceIdOf(source));
        return now != null && now.sameTypeAs(source);
    }

    /**
     * The sources of {@code previous} that {@code updated} removes or changes in
     * kind.
     */
    private static List<IngestionSource> sourcesToDiscard(RagConfiguration previous, RagConfiguration updated) {
        if (previous == null || previous.getSources() == null) {
            return List.of();
        }
        List<IngestionSource> discarded = new ArrayList<>();
        for (IngestionSource source : previous.getSources()) {
            if (source == null) {
                continue;
            }
            IngestionSource now = updated == null ? null : updated.findSource(sourceIdOf(source));
            if (now == null || !now.sameTypeAs(source)) {
                discarded.add(source);
            }
        }
        return discarded;
    }

    /**
     * Takes back everything sources that are no longer there put into the knowledge
     * base.
     *
     * <p>
     * Two ways a source stops owning its documents: it is removed from
     * {@code sources[]}, or it stays but changes type — a file source becoming a
     * crawl, or the reverse. An upload source used to lose its files and leave
     * every vector they produced in the knowledge base, and a web source was
     * skipped altogether on the theory that its documents "come back on the next
     * run" — but a removed source has no next run. Either way the chunks stayed
     * retrievable by every agent and unreachable by every endpoint, because the
     * source they belong to was gone: an operator who removes "HR policies 2023",
     * or the crawl of a site that should never have been ingested, had agents keep
     * citing it with no way to list or delete what was left.
     *
     * <p>
     * The <em>previous</em> configuration is what says where those vectors are: the
     * store is addressed by the knowledge base's name, and that name may be part of
     * what just changed.
     *
     * <p>
     * A run in flight for the source is not waited for. Removing the source's state
     * takes its running row, so the run stops before its next embedding, and what
     * it wrote in between is removed once it has stopped — see
     * {@link #cleanUpAfterRun}.
     *
     * <p>
     * A removal {@linkplain #announceRemovals announced} before the update was
     * stored is settled like any owed one: under the source's claim, against the
     * configuration as it is by then, so it cannot take what a source re-added in
     * between has written. One that cannot be settled now waits for a retry.
     */
    public void discardRemovedSources(String ragConfigId, RagConfiguration previous, RagConfiguration updated,
                                      List<Announced> announced) {
        discardRemovedSources(ragConfigId, previous, updated, announced, null);
    }

    /**
     * @param authorised
     *            as for {@link #requireRemovalAuthorized}
     */
    public void discardRemovedSources(String ragConfigId, RagConfiguration previous, RagConfiguration updated,
                                      List<Announced> announced, IngestionPipeline.PinnedDestination authorised) {
        // Before this update's own removals, so one refused just now is not retried in
        // the same breath.
        retryPendingCleanups(ragConfigId);
        for (IngestionSource source : sourcesToDiscard(previous, updated)) {
            IngestionSource now = updated == null ? null : updated.findSource(sourceIdOf(source));
            LOGGER.warnf("Source '%s' of knowledge base %s %s. Everything the knowledge base learned from it%s "
                    + "is being removed.", LogSanitizer.sanitize(source.getName()),
                    LogSanitizer.sanitize(ragConfigId),
                    now == null ? "was removed" : "changed type",
                    source.isUpload() ? ", and its uploaded files," : "");
            String prefix = IngestionPipeline.stateKey(ragConfigId, source) + "@";
            Announced recorded = announced.stream()
                    .filter(removal -> IngestionPipeline.isCleanupOf(removal.cleanup().cleanupKey(), prefix)).findFirst().orElse(null);
            if (recorded != null) {
                settleAnnounced(ragConfigId, recorded, source, authorised);
            } else {
                discardSourceContent(ragConfigId, previous, source, authorised);
            }
        }
    }

    /**
     * Settles a removal its update announced, now that the update is stored. What
     * cannot be settled now stays on record for a retry: a removal by the source's
     * key without its claim could take what a source in its place writes meanwhile.
     */
    private void settleAnnounced(String ragConfigId, Announced announced, IngestionSource source,
                                 IngestionPipeline.PinnedDestination authorised) {
        PendingCleanup recorded = announced.cleanup();
        try {
            if (stillRecorded(recorded).isEmpty()) {
                // Settled by a retry elsewhere; the source's key may be in use again.
                return;
            }
            stopRunOf(ragConfigId, announced, source);
            settleOwed(recorded, authorised);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not settle the removal of source %s of knowledge base %s; it stays owed",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
        }
    }

    /**
     * Stops the run that was still working for a removed source, as purging its
     * state would. What it writes until it notices is taken back when it ends
     * ({@link #cleanUpAfterRun}).
     *
     * <p>
     * Only the run seen before the update was stored, so never one of a source that
     * took the place, and only once it has reported what started it: a maintenance
     * claim never does. Any other holder keeps its claim, and the removal waits for
     * a retry.
     */
    private void stopRunOf(String ragConfigId, Announced announced, IngestionSource source) {
        IngestionRun run = stateStore.activeRun(IngestionPipeline.stateKey(ragConfigId, source))
                .filter(active -> active.runId().equals(announced.activeRunId()) && active.trigger() != null).orElse(null);
        if (run == null) {
            return;
        }
        RagConfiguration current = keepingItsSources(ragConfigId).orElse(null);
        IngestionSource now = current == null ? null : current.findSource(sourceIdOf(source));
        if (now != null && now.sameTypeAs(source)) {
            return;
        }
        stateStore.finishRun(new IngestionRun(run.runId(), run.sourceId(), IngestionRun.Status.CANCELLED,
                null, Instant.now(), run.documentsSeen(), run.documentsIngested(), run.documentsUnchanged(),
                run.documentsFailed(), run.documentsTombstoned(), run.segmentsStored(), run.costUsd(),
                "Stopped because its source was removed or changed type", run.documentsSkipped(),
                WebCrawler.StopReason.CANCELLED.name(), run.trigger()));
    }

    /**
     * What a removal got rid of: the source's vectors, and its uploaded files (true
     * when it has none). {@code refusedAt}: nothing was removed because the vault
     * grant refused it, and the removal is on record for a retry at this
     * destination; {@code null} otherwise. {@code grantUnchecked}: that grant could
     * not be checked.
     */
    private record Discarded(boolean vectors, boolean files, String refusedAt, boolean grantUnchecked) {
        Discarded(boolean vectors, boolean files) {
            this(vectors, files, null, false);
        }
    }

    /**
     * Vectors and ingestion state first, then — for a file source — the files that
     * produced them.
     */
    private Discarded discardSourceContent(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source,
                                           IngestionPipeline.PinnedDestination pinned) {
        boolean removed = false;
        // The store failed (or the removal could not be confirmed): owed whatever the
        // files
        // say. A store that cannot delete at all is not this: its false is final.
        boolean removalFailed = false;
        String failedAt = pinned == null ? null : pinned.destination();
        // The files this removal is for, listed before the vectors come out: a source
        // re-added by another update while that runs can take an upload, and deleting
        // "every file under the key" afterwards would delete it too. Only these, each
        // in
        // the version listed (#1179). A listing that fails leaves the files owed.
        List<StoredFile> listed = List.of();
        boolean listingFailed = false;
        if (source.isUpload()) {
            try {
                listed = fileStore.list(IngestionPipeline.stateKey(ragConfigId, source));
            } catch (RuntimeException e) {
                listingFailed = true;
                LOGGER.errorf(e, "Could not list the uploaded files of source %s of knowledge base %s",
                        LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            }
        }
        try {
            removed = pinned == null
                    ? pipeline.forgetSource(ragConfigId, knowledgeBase, source)
                    : pipeline.forgetSource(ragConfigId, knowledgeBase, source, pinned);
        } catch (SecretResolver.SecretNotGrantedException e) {
            // The grant was narrowed between the check before the save and this cleanup.
            // The chunks are still in the store, so the files that produced them are kept
            // too: deleting them would leave content retrievable that nothing lists, while
            // kept they are evidence. The removal is recorded, because the saved
            // configuration no longer lists the source and nothing else would ever ask
            // for it again.
            // The destination the refused attempt addressed, not a fresh expansion: a
            // variable
            // repointed since would pin the record to a store the vectors are not in.
            String refusedAt = e instanceof IngestionPipeline.ForgetRefusedException refused
                    ? refused.destination()
                    : destinationOrNull(ragConfigId, knowledgeBase);
            boolean owed = recordPendingCleanup(ragConfigId, knowledgeBase, source, false, refusedAt);
            LOGGER.errorf("Could not remove what source %s put into knowledge base %s: %s. Its chunks stay retrievable "
                    + "and its uploaded files (state key %s) are kept %s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(e.getMessage()),
                    LogSanitizer.sanitize(IngestionPipeline.stateKey(ragConfigId, source)),
                    owed
                            ? "until the removal succeeds: it is retried on the knowledge base's next update or ingestion "
                                    + "run, and at startup, once the grant allows it."
                            : "— and the removal could not be recorded for a retry, so it has to be repeated by hand.");
            return new Discarded(false, false, owed ? refusedAt : null, grantUnchecked(e));
        } catch (RuntimeException e) {
            removalFailed = true;
            // Where the failed removal addressed, not a fresh expansion: a variable
            // repointed since would owe the removal at a store the chunks are not in.
            failedAt = e instanceof IngestionPipeline.VectorRemovalFailedException failed ? failed.destination() : failedAt;
            LOGGER.errorf(e, "Could not remove what source %s put into knowledge base %s; its chunks stay "
                    + "retrievable", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
        }
        boolean filesRemoved = !listingFailed && deleteFiles(ragConfigId, source, listed, null);
        boolean filesOwed = !filesRemoved;
        if (filesOwed) {
            if (removed) {
                // The vectors are gone and the files are not. Recorded with the vectors
                // acknowledged, so a retry deletes the files — the file store used to fail
                // into a log line, leaving files nothing would ever ask for again.
                recordPendingCleanup(ragConfigId, knowledgeBase, source, true, null);
            } else {
                // The files are unfinished and the removal of the vectors is not confirmed:
                // the saved configuration no longer lists the source, so without a record
                // nothing would ever ask for either again. Recorded with the vectors still
                // owed (never acknowledged unconfirmed); the retry removes them, then
                // deletes the files it lists itself, each in the version listed.
                recordPendingCleanup(ragConfigId, knowledgeBase, source, false, failedAt);
            }
        } else if (removalFailed) {
            // No file is owed (a crawl, or an upload with none left), but the vectors are:
            // the saved configuration no longer lists the source, so without a record
            // nothing would ever ask for them again once the store recovers.
            recordPendingCleanup(ragConfigId, knowledgeBase, source, false, failedAt);
        }
        return new Discarded(removed, filesRemoved);
    }

    /**
     * Records a removal that could not be completed, so that it is retried — see
     * {@link #retryPendingCleanup}.
     *
     * <p>
     * What is recorded is what the removal needs and no more: the knowledge base's
     * store type, store parameters, name and layout ({@link #deletionTarget}), the
     * source's id, name and kind ({@link #sourceIdentity}), and a digest of the
     * destination its vectors were in ({@link IngestionPipeline#destinationOf}).
     * The whole configuration used to be kept, embedding credentials and other
     * sources included, in a row that can outlive the knowledge base. A literal
     * credential in the store parameters is still kept: the removal cannot open the
     * store without it.
     *
     * <p>
     * With the generation of the source's state
     * ({@link PendingCleanup#stateGeneration}) when the vectors are owed: the state
     * that vouches for those vectors, and the only state the retry that removes
     * them may purge. A record of files only carries none — the removal that took
     * the vectors took that state too — and purges nothing.
     *
     * @param vectorsRemoved
     *            whether the vectors are gone already and only the files are owed
     * @param addressedDestination
     *            the destination the refused removal addressed, when it is known:
     *            recorded as it is, never replaced by a fresh expansion of the
     *            variables; {@code null} to expand now
     * @return whether it was recorded
     */
    private boolean recordPendingCleanup(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source,
                                         boolean vectorsRemoved, String addressedDestination) {
        try {
            String destination;
            try {
                destination = addressedDestination != null
                        ? addressedDestination
                        : pipeline.destinationOf(ragConfigId, knowledgeBase);
            } catch (RuntimeException e) {
                if (!vectorsRemoved) {
                    throw e;
                }
                // Only files are owed: their retry resolves no destination, so one that
                // cannot be told now must not cost the record, or nothing would ever
                // delete the files.
                destination = null;
            }
            String generation = vectorsRemoved ? null : generationAt(ragConfigId, source, destination);
            String key = pendingCleanupKey(ragConfigId, knowledgeBase, source, destination);
            // A removal already owed under this key keeps what it owes: the record is an
            // upsert, and a second removal of the same id at the same store (an upload
            // replaced by a crawl, then the crawl removed) would otherwise replace the
            // upload's payload and its file obligation with a crawl that lists none.
            IngestionSource identity = sourceIdentity(source);
            boolean remaining = vectorsRemoved;
            String owedGeneration = generation;
            Optional<PendingCleanup> earlier = stateStore.pendingCleanup(key);
            if (earlier.isPresent()) {
                IngestionSource earlierSource = readSource(earlier.get());
                if (earlierSource != null && earlierSource.isUpload() && !source.isUpload()
                        && sourceIdOf(earlierSource).equals(sourceIdOf(source))) {
                    identity = sourceIdentity(earlierSource);
                }
                // Vectors are owed again unless both removals have taken theirs out.
                remaining = vectorsRemoved && earlier.get().vectorsRemoved();
                if (owedGeneration == null && !remaining) {
                    owedGeneration = earlier.get().stateGeneration();
                }
            }
            PendingCleanup owed = new PendingCleanup(key,
                    ragConfigId, jsonSerialization.serialize(remaining ? filesOnlyTarget(knowledgeBase) : deletionTarget(knowledgeBase)),
                    jsonSerialization.serialize(identity), Instant.now(), destination, 0, null, remaining,
                    UUID.randomUUID().toString(), owedGeneration, linkOf(ragConfigId, knowledgeBase));
            stateStore.recordPendingCleanup(owed);
            return true;
        } catch (IOException | RuntimeException e) {
            LOGGER.errorf(e, "Could not record the refused removal of source %s of knowledge base %s for a retry",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            return false;
        }
    }

    /**
     * The generation of the source's state, when it was written at
     * {@code destination}: a run at another destination since the save has its own
     * state there, which a purge of a record owed here must never match (#1179).
     */
    private String generationAt(String ragConfigId, IngestionSource source, String destination) {
        try {
            return stateStore.stateGeneration(IngestionPipeline.stateKey(ragConfigId, source))
                    .filter(state -> IngestionPipeline.compareDestinations(state.destination(),
                            destination) == IngestionPipeline.DestinationMatch.SAME)
                    .map(IIngestionStateStore.StateGeneration::generation).orElse(null);
        } catch (RuntimeException e) {
            // The debt is still recorded, at the destination known: the saved
            // configuration no longer lists the source, so a record that is not
            // written here is never asked for again. Without a generation it
            // authorizes no purge of state it could not read.
            LOGGER.warnf(e, "Could not read the state generation of source %s while recording its owed removal; "
                    + "recording the removal without one", LogSanitizer.sanitize(source.getName()));
            return null;
        }
    }

    /**
     * The source's state key and where its vectors are: a source removed from one
     * location and, after a move, from another is owed two removals.
     */
    static String pendingCleanupKey(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source, String destination) {
        return IngestionPipeline.stateKey(ragConfigId, source) + "@"
                + (destination != null ? destination : KnowledgeBaseStorage.locationKey(ragConfigId, knowledgeBase));
    }

    /**
     * What of a knowledge base configuration a removal needs to open its vector
     * store — the fields the store is built and addressed from, and nothing else.
     */
    static RagConfiguration deletionTarget(RagConfiguration knowledgeBase) {
        var target = new RagConfiguration();
        target.setName(knowledgeBase.getName());
        target.setStoreType(knowledgeBase.getStoreType());
        target.setStoreNamespace(knowledgeBase.getStoreNamespace());
        target.setStoreParameters(knowledgeBase.getStoreParameters() == null ? null : new LinkedHashMap<>(knowledgeBase.getStoreParameters()));
        target.setSources(new ArrayList<>());
        // Not the embedding settings: a removal embeds nothing, and their credentials
        // have no business in a record that can outlive the knowledge base.
        target.setEmbeddingProvider(null);
        target.setEmbeddingParameters(null);
        return target;
    }

    /**
     * {@link #deletionTarget} for a record that owes files only: the retry opens no
     * vector store, so the store parameters (which may hold literal credentials)
     * are not kept.
     */
    static RagConfiguration filesOnlyTarget(RagConfiguration knowledgeBase) {
        RagConfiguration target = deletionTarget(knowledgeBase);
        target.setStoreParameters(null);
        return target;
    }

    /**
     * Who the removed source was: its id, name and kind. Not its crawl or upload
     * settings, which may carry request headers.
     */
    static IngestionSource sourceIdentity(IngestionSource source) {
        var identity = new IngestionSource();
        identity.setId(source.getId());
        identity.setName(source.getName());
        identity.setType(source.getType());
        identity.setWeb(null);
        identity.setUpload(null);
        identity.setCron(null);
        return identity;
    }

    /**
     * Retries the removals this knowledge base is owed. Logged, never thrown: the
     * callers are an update that has already saved, a run that is over, and a
     * deletion. Each retry reads the knowledge base itself, under the source's
     * claim — see {@link #retryPendingCleanup}.
     */
    private void retryPendingCleanups(String ragConfigId) {
        List<PendingCleanup> owed;
        try {
            owed = stateStore.pendingCleanups(ragConfigId);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the cleanups knowledge base %s is owed; they are retried later",
                    LogSanitizer.sanitize(ragConfigId));
            return;
        }
        for (PendingCleanup cleanup : owed) {
            retryPendingCleanup(cleanup);
        }
    }

    /**
     * One owed removal, cleared only once what it owes is gone — or once a source
     * that owns the same state key at the same destination has taken it over.
     *
     * <p>
     * A record whose vectors are still owed is pinned before anything is deleted:
     * <ol>
     * <li><b>The destination, and the parameters that reach it.</b> The saved store
     * parameters are expanded once, here
     * ({@link IngestionPipeline#pinDestination}), and that one expansion is
     * compared with the recorded destination, checked against the grant, and used
     * to open the store and delete. A {@code ${vars:...}} repointed since the
     * removal was owed — or between the check and the delete — cannot send it to
     * another store, where it would delete what is not owed and acknowledge what
     * still is. When the destination is not the recorded one, or cannot be told
     * from it, the removal stays owed, untouched.</li>
     * <li><b>Who owns the source key now.</b> Decided under the source's claim —
     * the one a run takes — against the knowledge base read again under that claim,
     * not against a snapshot: an update re-adding the source between a snapshot and
     * the delete used to have its data deleted. Holding the claim, no run of a
     * re-added source can write anything until the removal is done.</li>
     * <li><b>The record itself</b>, read again under the claim: another retry may
     * have settled it, acknowledged its vectors, or a new removal replaced it under
     * the same key since it was listed.</li>
     * <li><b>The files.</b> Listed before the configuration is read, and only those
     * are deleted: a file uploaded to a source re-added after the read is not one
     * of them.</li>
     * </ol>
     * Then, by who owns the key:
     * <ul>
     * <li>nobody — the source is still gone: vectors, files and state are
     * removed;</li>
     * <li>a source of that id at <em>another</em> destination: only the vectors at
     * the recorded destination are removed; its files are the re-added source's if
     * it takes files;</li>
     * <li>a source of that id and kind at the same destination: its runs reconcile
     * the documents from now on, and the record is dropped;</li>
     * <li>a source of that id but the other kind at the same destination: removed
     * like an absent one — its runs are refused while this removal is owed (see
     * {@link #requireNoConflictingRemoval}), so nothing under the key is its own
     * yet, and sharing the key it could never tell its chunks from these. A record
     * of one run ({@link #recordRunCleanup}) holds no run up: only what that run
     * wrote is removed;</li>
     * <li>a source of that id at a destination that may or may not be the recorded
     * one (a pgvector table named once with a schema and once without): held, since
     * either reading could delete the re-added source's vectors.</li>
     * </ul>
     * In every case where vectors are removed, the state that vouched for them goes
     * with them — and only that state: the
     * {@linkplain PendingCleanup#stateGeneration generation} the record was written
     * against, purged under the claim
     * ({@link IIngestionStateStore#purgeSourceGeneration}), so the state of a
     * re-added source that has run since is never taken.
     *
     * <p>
     * A record of files only — its vectors and their state are gone — is settled
     * without resolving its store parameters at all: nothing is done at the vector
     * store, so a variable repointed since, or no longer resolvable, cannot hold up
     * the files once the file store has recovered.
     *
     * <p>
     * Every retry that does not settle its record notes the attempt, which is what
     * moves the startup sweep past it.
     */
    private void retryPendingCleanup(PendingCleanup recorded) {
        if (removalIsDue(recorded)) {
            settleOwed(recorded, null);
        }
    }

    /**
     * @param authorised
     *            as for {@link #settleWholeKnowledgeBase}
     */
    private void settleOwed(PendingCleanup recorded, IngestionPipeline.PinnedDestination authorised) {
        if (recorded.isByHand()) {
            // Looked at, not tried: moves it behind the others in the bounded sweep.
            noteAttempt(recorded);
            return;
        }
        if (isWholeKnowledgeBase(recorded) || recorded.ingestionId() != null) {
            settleWholeKnowledgeBase(recorded, authorised);
            return;
        }
        String ragConfigId = recorded.ragConfigId();
        RagConfiguration target;
        IngestionSource source;
        try {
            target = jsonSerialization.deserialize(recorded.knowledgeBase(), RagConfiguration.class);
            source = jsonSerialization.deserialize(recorded.source(), IngestionSource.class);
        } catch (IOException | RuntimeException e) {
            LOGGER.errorf(e, "Could not read the owed cleanup %s of knowledge base %s; it stays owed",
                    LogSanitizer.sanitize(recorded.cleanupKey()), LogSanitizer.sanitize(ragConfigId));
            noteAttempt(recorded);
            return;
        }
        if (target == null || source == null) {
            LOGGER.errorf("The owed cleanup %s of knowledge base %s is incomplete; it stays owed",
                    LogSanitizer.sanitize(recorded.cleanupKey()), LogSanitizer.sanitize(ragConfigId));
            noteAttempt(recorded);
            return;
        }
        if (recorded.vectorsRemoved()) {
            // Checked first: nothing below touches the vector store.
            PendingCleanup filesOnly = minimised(recorded, target, source, recorded.destination());
            underClaim(filesOnly, source, lease -> settleFilesUnderClaim(filesOnly, source, lease));
            return;
        }
        IngestionPipeline.PinnedDestination pinned;
        try {
            pinned = authorised != null ? authorised : pipeline.pinDestination(ragConfigId, target);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not tell where the owed removal of source %s of knowledge base %s is to happen: %s. It "
                    + "stays owed", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(String.valueOf(e.getMessage())));
            noteAttempt(recorded);
            return;
        }
        if (recorded.destination() != null
                && IngestionPipeline.compareDestinations(recorded.destination(), pinned.destination()) != IngestionPipeline.DestinationMatch.SAME) {
            LOGGER.errorf("The owed removal of what source %s put into knowledge base %s is held: its store parameters now "
                    + "resolve to another destination than the one its vectors are in — a global variable they use was "
                    + "changed. It stays owed until they resolve there again; removing at the new destination would "
                    + "acknowledge a removal still owed at the old one.", LogSanitizer.sanitize(source.getName()),
                    LogSanitizer.sanitize(ragConfigId));
            noteAttempt(recorded);
            return;
        }
        // Kept in its minimal form from now on, and pinned: a record written before
        // either was rewritten at its first retry. (A record that was never pinned is
        // pinned to where its parameters point now — the best that is left to know.)
        PendingCleanup cleanup = minimised(recorded, target, source, pinned.destination());
        // Asked before the claim, of the same expansion the removal will use: a removal
        // the grant still refuses — the usual case on every update, run and boot until
        // the grant changes — takes no claim and leaves no maintenance row behind for a
        // source that no longer exists.
        try {
            pipeline.requireCanForget(target, pinned);
        } catch (SecretResolver.SecretNotGrantedException e) {
            LOGGER.warnf("The owed removal of what source %s put into knowledge base %s is still refused: %s. It stays "
                    + "owed", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(e.getMessage()));
            noteAttempt(cleanup);
            return;
        }
        underClaim(cleanup, source, lease -> settleUnderClaim(cleanup, target, source, pinned, lease));
    }

    /**
     * Takes the source's claim, runs {@code settle} under it and releases it; notes
     * an attempt unless {@code settle} reports the record settled ({@code null}).
     *
     * <p>
     * The claim is held by a heartbeat for as long as {@code settle} runs
     * ({@link MaintenanceClaimLease}): a delete at the vector store can outlast the
     * deadline the claim was taken with, and a claim reaped while it ran would
     * admit a run whose chunks the delete then takes. {@code settle} writes nothing
     * under the claim once the lease says it is no longer held.
     */
    private void underClaim(PendingCleanup cleanup, IngestionSource source, Function<MaintenanceClaimLease, PendingCleanup> settle) {
        String ragConfigId = cleanup.ragConfigId();
        Optional<String> claim;
        Instant claimedNotBefore = clock.instant();
        try {
            claim = pipeline.claimForMaintenance(ragConfigId, source);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not claim source %s of knowledge base %s to retry the removal it is owed; it stays owed",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            noteAttempt(cleanup);
            return;
        }
        if (claim.isEmpty()) {
            LOGGER.debugf("A run holds source %s of knowledge base %s; the removal it is owed is retried later",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            noteAttempt(cleanup);
            return;
        }
        PendingCleanup stillOwed;
        MaintenanceClaimLease lease = null;
        try {
            String claimId = claim.get();
            Duration leaseLength = pipeline.claimLease(source);
            lease = new MaintenanceClaimLease(claimId, claimedNotBefore,
                    leaseLength != null ? leaseLength : Duration.ZERO,
                    () -> pipeline.renewClaim(ragConfigId, source, claimId), heartbeat, clock,
                    "source " + source.getName() + " of knowledge base " + ragConfigId);
            stillOwed = settle.apply(lease);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "The owed removal of what source %s put into knowledge base %s failed; it stays owed",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            stillOwed = cleanup;
        } finally {
            if (lease != null) {
                lease.close();
            }
            try {
                pipeline.releaseClaim(ragConfigId, source, claim.get());
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not release the claim on source %s of knowledge base %s; it is reaped",
                        LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            }
        }
        if (stillOwed != null) {
            noteAttempt(stillOwed);
        }
    }

    /** The record in its minimal form, pinned to {@code destination}. */
    private PendingCleanup minimised(PendingCleanup recorded, RagConfiguration target, IngestionSource source, String destination) {
        try {
            return recorded.rewritten(
                    jsonSerialization.serialize(recorded.vectorsRemoved() ? filesOnlyTarget(target) : deletionTarget(target)),
                    jsonSerialization.serialize(sourceIdentity(source)), destination);
        } catch (IOException | RuntimeException e) {
            return recorded.rewritten(recorded.knowledgeBase(), recorded.source(), destination);
        }
    }

    /**
     * The record as it is now, if it is still {@code cleanup}'s — not settled by
     * another retry, and not replaced by a new removal under the same key.
     */
    private Optional<PendingCleanup> stillRecorded(PendingCleanup cleanup) {
        return stateStore.pendingCleanup(cleanup.cleanupKey()).filter(cleanup::sameRecord);
    }

    /**
     * The decision and the removal, under the source's claim, for a record whose
     * vectors were owed when it was listed.
     *
     * @return the record when it is still owed, {@code null} once it is settled
     */
    private PendingCleanup settleUnderClaim(PendingCleanup cleanup, RagConfiguration target, IngestionSource source,
                                            IngestionPipeline.PinnedDestination pinned, MaintenanceClaimLease lease) {
        String ragConfigId = cleanup.ragConfigId();
        // Decided from the record as it is now, not as it was listed: another retry may
        // have removed the vectors (and their state) in between, and deciding from the
        // listing would remove them again and purge by a generation already gone.
        Optional<PendingCleanup> current = stillRecorded(cleanup);
        if (current.isEmpty()) {
            return null;
        }
        if (current.get().vectorsRemoved()) {
            return settleFilesUnderClaim(cleanup.withVectorsRemoved(), source, lease);
        }
        if (current.get().destination() != null && IngestionPipeline.compareDestinations(current.get().destination(),
                pinned.destination()) != IngestionPipeline.DestinationMatch.SAME) {
            // Pinned elsewhere by another retry after this one listed the record (a record
            // from before destinations were pinned, and a variable repointed in between):
            // the vectors are owed where the record now says, and removing them here would
            // acknowledge that removal without making it (#1179). The stored record is
            // what is noted, so nothing of this retry's pin is written.
            LOGGER.errorf("The owed removal of what source %s put into knowledge base %s is held: another retry pinned it to "
                    + "another destination than this one resolved to. It stays owed", LogSanitizer.sanitize(source.getName()),
                    LogSanitizer.sanitize(ragConfigId));
            return current.get();
        }
        // Before the configuration is read: a file uploaded after the read belongs to
        // a source re-added after it, and must not be among those deleted.
        List<StoredFile> files = source.isUpload()
                ? listFilesOrNull(ragConfigId, source)
                : List.of();
        RagConfiguration knowledgeBase = keepingItsSources(ragConfigId).orElse(null);
        IngestionSource now = knowledgeBase == null ? null : knowledgeBase.findSource(sourceIdOf(source));
        if (now == null) {
            return removeOwed(cleanup, target, pinned, source, files, lease, true);
        }
        // Against the recorded destination, which the pinned parameters were verified
        // to address.
        IngestionPipeline.DestinationMatch match = IngestionPipeline.compareDestinations(pinned.destination(),
                pipeline.destinationOf(ragConfigId, knowledgeBase));
        if (runOf(cleanup) != null && (isWithdrawn(cleanup) || !now.sameTypeAs(source)) && match != IngestionPipeline.DestinationMatch.DIFFERENT) {
            return removeOwedOfRun(cleanup, current.get(), target, pinned, source, files, lease);
        }
        switch (match) {
            case DIFFERENT -> {
                LOGGER.infof("Source %s is part of knowledge base %s again, at another vector location; only the vectors left at "
                        + "the old one are removed", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
                // The account record stays: it is the re-added source's now.
                return removeOwed(cleanup, target, pinned, source, now.isUpload() ? List.of() : files, lease, false);
            }
            case AMBIGUOUS -> {
                LOGGER.errorf("Source %s is part of knowledge base %s again, at a vector location that may or may not be the one "
                        + "the removal it is owed was recorded at (a pgvector table named with a schema in one and without "
                        + "in the other, or named without a schema under two logins). Neither removing nor handing over is "
                        + "safe; it stays owed. Name the table the same way, with its schema, in both, or remove the "
                        + "source's chunks by hand.", LogSanitizer.sanitize(source.getName()),
                        LogSanitizer.sanitize(ragConfigId));
                return cleanup;
            }
            case SAME -> {
                if (now.sameTypeAs(source)) {
                    LOGGER.infof("Source %s is part of knowledge base %s again; its runs own its documents, so the removal "
                            + "owed from before is dropped", LogSanitizer.sanitize(source.getName()),
                            LogSanitizer.sanitize(ragConfigId));
                    clearPendingCleanup(cleanup);
                    return null;
                }
                return removeOwed(cleanup, target, pinned, source, files, lease, true);
            }
            default -> throw new IllegalStateException("Unknown destination match");
        }
    }

    /**
     * Removes what one run wrote, and the files of its source, beside a source of
     * another kind that uses the same key: its own chunks stay. The content is
     * forgotten first, as {@link #withdrawWhatTheRunWrote} explains, and once: that
     * source embeds everything again each time.
     *
     * @param current
     *            the record as it is stored now
     * @return the record when it is still owed, {@code null} once it is settled
     */
    private PendingCleanup removeOwedOfRun(PendingCleanup cleanup, PendingCleanup current, RagConfiguration target,
                                           IngestionPipeline.PinnedDestination pinned, IngestionSource source, List<StoredFile> files,
                                           MaintenanceClaimLease lease) {
        String ragConfigId = cleanup.ragConfigId();
        if (!lease.held()) {
            return cleanup;
        }
        if (!forgetContentOnce(current, IngestionPipeline.stateKey(ragConfigId, source))) {
            return null;
        }
        IngestionPipeline.ForgetOutcome outcome = pipeline.forgetRun(ragConfigId, target, source, runOf(cleanup), pinned);
        if (outcome == IngestionPipeline.ForgetOutcome.FAILED || !lease.confirm()) {
            return cleanup;
        }
        // Before the files, as in removeOwed: a retry after this deals with them alone.
        PendingCleanup owed = cleanup.withVectorsRemoved();
        if (!stateStore.markPendingCleanupVectorsRemoved(owed)) {
            return null;
        }
        if (outcome == IngestionPipeline.ForgetOutcome.REMOVED) {
            LOGGER.infof("Removed what run %s of the replaced source %s had left in knowledge base %s",
                    LogSanitizer.sanitize(runOf(cleanup)), LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
        } else {
            // Final, as in discardWhatTheRunWrote: another try would only make the source
            // that is there now embed everything again.
            LOGGER.errorf("What run %s of the replaced source %s wrote into knowledge base %s could NOT be removed, because its "
                    + "vector store cannot delete by metadata; those chunks stay retrievable",
                    LogSanitizer.sanitize(runOf(cleanup)), LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
        }
        if (!deleteFiles(ragConfigId, source, files, lease.claimId())) {
            return owed;
        }
        clearPendingCleanup(owed);
        return null;
    }

    /**
     * Forgets the source's content unless that was done for this record before.
     * Noted right after, so a stop in between only repeats it.
     *
     * @return {@code false} when the record is gone
     */
    private boolean forgetContentOnce(PendingCleanup current, String sourceKey) {
        if (current.contentForgotten()) {
            return true;
        }
        stateStore.invalidateContent(sourceKey);
        return stateStore.markPendingCleanupContentForgotten(current);
    }

    /**
     * Whether the source's state was written for a destination that is certainly
     * another than {@code pinned}, so that a delete there takes none of the chunks
     * it describes.
     */
    private boolean stateIsElsewhere(String sourceKey, IngestionPipeline.PinnedDestination pinned) {
        return stateStore.stateGeneration(sourceKey)
                .map(state -> IngestionPipeline.compareDestinations(state.destination(),
                        pinned.destination()) == IngestionPipeline.DestinationMatch.DIFFERENT)
                .orElse(false);
    }

    /** The generation the source's state is written under now, or {@code null}. */
    private String currentGeneration(String sourceKey) {
        return stateStore.stateGeneration(sourceKey).map(IIngestionStateStore.StateGeneration::generation).orElse(null);
    }

    /**
     * The owed generation's content forgotten, then vectors, then the state that
     * vouched for them, then files, each only once the one before is done; the
     * record cleared last. Each only while the claim is
     * {@linkplain MaintenanceClaimLease#held() held}: its heartbeat keeps it from
     * being reaped while the delete runs, and once it cannot be shown to be held
     * nothing more is written under it.
     *
     * @return the record when it is still owed, {@code null} once it is settled
     */
    private PendingCleanup removeOwed(PendingCleanup cleanup, RagConfiguration target, IngestionPipeline.PinnedDestination pinned,
                                      IngestionSource source, List<StoredFile> files, MaintenanceClaimLease lease,
                                      boolean forgetAccount) {
        String ragConfigId = cleanup.ragConfigId();
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        if (!lease.held()) {
            // Nothing written yet: the deciding reads took longer than the claim can be
            // counted on. The next retry decides again under a claim of its own.
            LOGGER.warnf("The claim on source %s of knowledge base %s ran out before its owed removal started; it stays owed",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            return cleanup;
        }
        // Before the vectors go, not after: once they are deleted, the state of the
        // generation the record owes vouches for vectors that are gone, and a purge
        // that then fails (or a worker that stops before it) left it vouching durably.
        // A same-kind source re-added at this destination trusts that generation, so
        // its documents read "unchanged" with no chunks behind them, and a later retry
        // hands the record over to it. Forgotten as content first, it re-embeds
        // instead. Only while the state is still the generation this record owes:
        // another generation is a later run's, whose vectors this removal does not
        // touch (#1179).
        // A record with no generation is one whose generation could not be told when it
        // was written (the read failed): the state now present may be the very one that
        // vouches for the vectors about to go, so its content is forgotten too, unless
        // it was written elsewhere: a source running there would embed everything again
        // at every retry. So is a newer generation at this destination: the source
        // purged and rebuilt after an announced removal read the generation and before
        // its update was stored. The delete matches by source key and takes its chunks
        // too.
        if (!stateIsElsewhere(sourceKey, pinned) || cleanup.stateGeneration() != null
                && cleanup.stateGeneration().equals(currentGeneration(sourceKey))) {
            stateStore.invalidateContent(sourceKey);
        }
        boolean removed;
        boolean unsupported = false;
        try {
            removed = pipeline.removeSourceVectors(ragConfigId, target, pinned, source);
        } catch (UnsupportedFeatureException e) {
            // Logged by the pipeline. Final for a removal its update announced, as for one
            // made without a record: the state and the files go, the chunks stay.
            unsupported = isAnnounced(cleanup);
            removed = false;
        } catch (SecretResolver.SecretNotGrantedException e) {
            LOGGER.warnf("The owed removal of what source %s put into knowledge base %s is still refused: %s. It stays "
                    + "owed", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(e.getMessage()));
            return cleanup;
        }
        if (!removed && !unsupported) {
            // The pipeline has logged why; nothing says the chunks are gone.
            return cleanup;
        }
        // The delete can take long. Renewed now, before anything is written on the
        // strength of the claim: a heartbeat that found it reaped, or a claim that can
        // no longer be confirmed, ends the removal here.
        if (!lease.confirm()) {
            return claimLost(cleanup, pinned, source, sourceKey);
        }
        // Right away, not after the files: from here the state vouches for vectors that
        // are gone, and a source re-added and run before the record settles would
        // report every document "unchanged" over them. Only the generation the record
        // owes, and only while the claim holds — never the state of a run since.
        IIngestionStateStore.PurgeOutcome purged = stateStore.purgeSourceGeneration(sourceKey, cleanup.stateGeneration(),
                lease.claimId());
        if (purged == IIngestionStateStore.PurgeOutcome.CLAIM_LOST) {
            return claimLost(cleanup, pinned, source, sourceKey);
        }
        if (!lease.held()) {
            // The state went under the claim; acknowledging the vectors and deleting the
            // files waits for a retry that holds one. Repeating the delete then is
            // harmless.
            return cleanup;
        }
        if (forgetAccount) {
            // As forgetSource does for a removal made at once. Whatever the source's
            // kind: the record kept of a removed source no longer says.
            stateStore.purgeSource(IngestionPipeline.accountKey(sourceKey));
        }
        PendingCleanup owed = cleanup.withVectorsRemoved();
        try {
            if (!stateStore.markPendingCleanupVectorsRemoved(owed)) {
                // Settled, or replaced by a new removal, meanwhile; this one is done.
                return null;
            }
        } catch (RuntimeException e) {
            // Not durable, so the files are not touched and the in-memory "vectors removed"
            // is not returned: a later retry would load the unacknowledged record and
            // check the vector grant again, and a files-only result that no store holds
            // would only hide that. The next retry removes the vectors again, which is
            // harmless, and then acknowledges.
            LOGGER.warnf(e, "Could not note that the owed removal %s has removed its vectors; the files wait for the next retry",
                    LogSanitizer.sanitize(owed.cleanupKey()));
            return cleanup;
        }
        if (!deleteFiles(ragConfigId, source, files, lease.claimId())) {
            return owed;
        }
        if (removed) {
            LOGGER.infof("Removed what source %s had put into knowledge base %s, a removal owed since %s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId), owed.recordedAt());
        }
        clearPendingCleanup(owed);
        return null;
    }

    /**
     * A removal whose claim was lost while its delete ran — reaped, or no longer
     * confirmable by its heartbeat.
     *
     * <p>
     * A run may hold the source now. Its state is not ours to purge; but the delete
     * matched by source key at this destination, so it may have taken chunks that
     * run wrote while it ran, under whatever generation that run trusts. So any
     * state that may describe vectors here stops vouching for them, and every
     * document embeds again; only state written for a destination that is certainly
     * another is left (#1179). The vectors are not acknowledged and no file is
     * deleted: the next retry, under a claim it holds, decides again.
     *
     * @return the record, still owed
     */
    private PendingCleanup claimLost(PendingCleanup cleanup, IngestionPipeline.PinnedDestination pinned, IngestionSource source,
                                     String sourceKey) {
        if (!stateIsElsewhere(sourceKey, pinned)) {
            stateStore.invalidateContent(sourceKey);
        }
        LOGGER.warnf("The claim on source %s of knowledge base %s was lost while its owed removal ran; it stays owed",
                LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(cleanup.ragConfigId()));
        return cleanup;
    }

    /**
     * A record whose vectors — and the state that vouched for them — are gone, and
     * only the uploaded files are owed. Decided under the source's claim without
     * resolving the record's store parameters: no destination matters to files.
     *
     * <ul>
     * <li>An upload source of that id is part of the knowledge base again: the
     * files under its key are its own now — the same hand-over as a re-added source
     * of the same kind, wherever its vectors are — and the record is dropped.</li>
     * <li>Otherwise the files listed before the configuration was read are
     * deleted.</li>
     * </ul>
     * No state is purged: it went with the vectors, and any state under the key now
     * is a later run's.
     *
     * @return the record when it is still owed, {@code null} once it is settled
     */
    private PendingCleanup settleFilesUnderClaim(PendingCleanup cleanup, IngestionSource source, MaintenanceClaimLease lease) {
        String ragConfigId = cleanup.ragConfigId();
        Optional<PendingCleanup> current = stillRecorded(cleanup);
        if (current.isEmpty()) {
            return null;
        }
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        List<StoredFile> files = source.isUpload()
                ? listFilesOrNull(ragConfigId, source)
                : List.of();
        RagConfiguration knowledgeBase = keepingItsSources(ragConfigId).orElse(null);
        IngestionSource now = knowledgeBase == null ? null : knowledgeBase.findSource(sourceIdOf(source));
        if (cleanup.recordId() == null && !forgetContentOnce(current.get(), sourceKey)) {
            // Written before records carried ids — and before the state was purged with
            // the vectors rather than after the files: the state under the key may still
            // vouch for the removed vectors. Not purged, since it may be a re-added
            // source's by now; forgotten as content, which re-embeds rather than loses.
            return null;
        }
        if (now != null && now.isUpload() && source.isUpload()) {
            LOGGER.infof("Source %s is part of knowledge base %s again; the uploaded files a removal still owed are its own "
                    + "now, so the removal is dropped", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            clearPendingCleanup(cleanup);
            return null;
        }
        if (!lease.held()) {
            return cleanup;
        }
        if (!deleteFiles(ragConfigId, source, files, lease.claimId())) {
            return cleanup;
        }
        LOGGER.infof("Deleted the uploaded files of removed source %s of knowledge base %s, owed since %s",
                LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId), cleanup.recordedAt());
        clearPendingCleanup(cleanup);
        return null;
    }

    /**
     * Notes a retry that did not settle {@code cleanup}, moving it behind the
     * others. Writes the attempt and nothing of the record's progress — see
     * {@link IIngestionStateStore#notePendingCleanupAttempt}.
     */
    private void noteAttempt(PendingCleanup cleanup) {
        try {
            stateStore.notePendingCleanupAttempt(cleanup, Instant.now());
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not note a retry of the owed cleanup %s of knowledge base %s",
                    LogSanitizer.sanitize(cleanup.cleanupKey()), LogSanitizer.sanitize(cleanup.ragConfigId()));
        }
    }

    private void clearPendingCleanup(PendingCleanup cleanup) {
        try {
            stateStore.clearPendingCleanup(cleanup.cleanupKey(), cleanup.recordId());
        } catch (RuntimeException e) {
            // Retried again later: the removal is idempotent.
            LOGGER.warnf(e, "Could not clear the owed cleanup %s of knowledge base %s",
                    LogSanitizer.sanitize(cleanup.cleanupKey()), LogSanitizer.sanitize(cleanup.ragConfigId()));
        }
    }

    /**
     * Refuses a run of {@code source} while a removal is owed, at the location the
     * run would write to, for an earlier source of the same id but the other kind —
     * after trying to settle it first.
     *
     * <p>
     * The two share one state key, and every chunk is tagged by that key alone.
     * Once the replacement had written anything, the owed removal could no longer
     * tell its chunks from the old source's: deleting by the key would take the
     * replacement's, and not deleting would leave the old ones retrievable for
     * good. So the replacement waits until the old source's content is gone — which
     * takes the vault grant that refused the removal. A source of the same kind is
     * not held up: its runs take the removal over (see
     * {@link #retryPendingCleanup}), and so is one at another location, where
     * nothing it writes is touched.
     *
     * @throws SourceCleanupPendingException
     *             when such a removal is still owed
     */
    private void requireNoConflictingRemoval(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        List<PendingCleanup> conflicting = conflictingRemovals(ragConfigId, knowledgeBase, source);
        if (conflicting.isEmpty()) {
            return;
        }
        // Dispatched, not run here: a slow vector-store delete would hold the manual
        // request or the scheduled fire open. The worker's own destination check
        // (requireNoConflictAt) still stops a run from writing before the removal has
        // settled, so a run that is refused now is simply asked again.
        for (PendingCleanup cleanup : conflicting) {
            dispatchRetry(cleanup);
        }
        if (!conflictingRemovals(ragConfigId, knowledgeBase, source).isEmpty()) {
            throw new SourceCleanupPendingException("Source '" + source.getName() + "' cannot run yet: the content of an "
                    + "earlier " + (source.isUpload() ? "crawl" : "upload") + " source with the same id is still owed a removal "
                    + "that has not finished. It is retried on every update and run; common causes are a vault grant that does "
                    + "not yet allow knowledge-base work on the vector store key, or another run still holding the source. Once "
                    + "the removal has run, so can this source; or give this source another id.");
        }
    }

    private void dispatchRetry(PendingCleanup cleanup) {
        String key = cleanup.cleanupKey();
        if (key == null || !dispatchedCleanups.add(key)) {
            return;
        }
        try {
            cleanupDispatcher.accept(OrgPropagation.wrap(() -> {
                try {
                    retryPendingCleanup(cleanup);
                } catch (RuntimeException e) {
                    LOGGER.warnf(e, "Could not retry the owed cleanup %s", LogSanitizer.sanitize(key));
                } finally {
                    dispatchedCleanups.remove(key);
                }
            }));
        } catch (RuntimeException e) {
            dispatchedCleanups.remove(key);
            LOGGER.warnf(e, "Could not start the retry of the owed cleanup %s", LogSanitizer.sanitize(key));
        }
    }

    private List<PendingCleanup> conflictingRemovals(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        return conflictingRemovals(ragConfigId, source, () -> destinationOrNull(ragConfigId, knowledgeBase));
    }

    /**
     * {@link #requireNoConflictingRemoval} for a run that holds its claim and has
     * acquired its store: the same rule, against the destination of that store
     * rather than one resolved again from the configuration. Nothing is retried
     * here, since the retry needs the claim the run holds.
     *
     * @throws SourceCleanupPendingException
     *             when such a removal is owed at {@code destination}
     */
    void requireNoConflictAt(String ragConfigId, IngestionSource source, String destination) {
        if (!conflictingRemovals(ragConfigId, source, () -> destination).isEmpty()) {
            throw new SourceCleanupPendingException("Source '" + source.getName() + "' cannot run yet: the content of an earlier "
                    + (source.isUpload() ? "crawl" : "upload") + " source with the same id is still owed a removal at the vector "
                    + "store this run writes to. Once the removal has run, so can this source; or give this source another id.");
        }
    }

    private List<PendingCleanup> conflictingRemovals(String ragConfigId, IngestionSource source, Supplier<String> liveDestination) {
        String prefix = IngestionPipeline.stateKey(ragConfigId, source) + "@";
        List<PendingCleanup> conflicting = new ArrayList<>();
        String live = null;
        boolean liveKnown = false;
        for (PendingCleanup cleanup : stateStore.pendingCleanups(ragConfigId)) {
            if (cleanup.cleanupKey() == null || !cleanup.cleanupKey().startsWith(prefix)) {
                continue;
            }
            if (cleanup.vectorsRemoved() || runOf(cleanup) != null) {
                // Only files are owed, under a key a source of the other kind takes no
                // files under, or only what one run wrote; nothing this source writes
                // could be mistaken for what is owed.
                continue;
            }
            IngestionSource removed = readSource(cleanup);
            if (removed != null && (!sourceIdOf(source).equals(sourceIdOf(removed)) || removed.sameTypeAs(source))) {
                continue;
            }
            if (cleanup.destination() != null) {
                if (!liveKnown) {
                    live = liveDestination.get();
                    liveKnown = true;
                }
                if (IngestionPipeline.compareDestinations(live, cleanup.destination()) == IngestionPipeline.DestinationMatch.DIFFERENT) {
                    continue;
                }
            }
            // Unreadable, or of the other kind at this destination (or one that cannot
            // be told apart from it, or not known at all): the run waits.
            conflicting.add(cleanup);
        }
        return conflicting;
    }

    private IngestionSource readSource(PendingCleanup cleanup) {
        try {
            return jsonSerialization.deserialize(cleanup.source(), IngestionSource.class);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private String destinationOrNull(String ragConfigId, RagConfiguration knowledgeBase) {
        try {
            return pipeline.destinationOf(ragConfigId, knowledgeBase);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * These files of a removed file source, one by one — never "every file under
     * the key", which would include one uploaded to a source re-added meanwhile.
     * And each only in the version it was listed in
     * ({@link IIngestedFileStore#deleteVersion}): a file id is derived from the
     * file's name, so a same-name upload to a source re-added after the listing
     * replaces the listed file under the same id, and deleting by the id alone took
     * the replacement (#1179). The version check is part of the store's delete, in
     * one step, so no upload can land between the check and the delete; a
     * replacement — identical bytes included — is a version of its own and is left,
     * as the re-added source's.
     *
     * @param files
     *            what was listed, or {@code null} when the listing failed (they
     *            stay owed)
     * @param claimId
     *            the source's maintenance claim the caller holds, or {@code null}
     *            for the immediate removal, which holds none. With a claim every
     *            delete is fenced by the store on that claim still being the
     *            source's running one
     *            ({@link IIngestedFileStore#deleteVersionUnderClaim}): a node that
     *            lost its lease while it worked through the list deletes nothing
     *            more, and the files stay owed for the new holder.
     * @return whether they are all gone
     */
    private boolean deleteFiles(String ragConfigId, IngestionSource source, List<StoredFile> files, String claimId) {
        if (files == null) {
            // The listing failed: which files are owed is not known, so they stay owed.
            return false;
        }
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        int deleted = 0;
        for (StoredFile file : files) {
            try {
                boolean removed = claimId == null
                        ? fileStore.deleteVersion(sourceKey, file)
                        : fileStore.deleteVersionUnderClaim(sourceKey, file, claimId);
                if (removed) {
                    deleted++;
                } else {
                    LOGGER.infof("An uploaded file of source %s was gone or replaced after the owed removal listed it; a "
                            + "replacement is kept", LogSanitizer.sanitize(source.getName()));
                }
            } catch (IIngestedFileStore.ClaimNotHeldException e) {
                // A lease handoff: the new holder of the source decides what is still owed.
                LOGGER.warnf("The claim on source %s of knowledge base %s was lost while its uploaded files were deleted; "
                        + "the rest stay owed", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
                return false;
            } catch (RuntimeException e) {
                LOGGER.errorf(e, "Could not delete an uploaded file of removed source %s of knowledge base %s; the removal "
                        + "stays owed", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
                return false;
            }
        }
        if (deleted > 0) {
            LOGGER.infof("Deleted %d uploaded file(s) of source %s", deleted, LogSanitizer.sanitize(source.getName()));
        }
        return true;
    }

    /**
     * The uploaded files of {@code source}, or {@code null} when the file store
     * could not list them. A failed listing must not stop the vectors' removal: the
     * files then stay owed on their own (a files-only record), and the version
     * checks run on the listing of the retry that finds the store well again.
     */
    private List<StoredFile> listFilesOrNull(String ragConfigId, IngestionSource source) {
        try {
            return fileStore.list(IngestionPipeline.stateKey(ragConfigId, source));
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not list the uploaded files of removed source %s of knowledge base %s; they stay owed",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
            return null;
        }
    }

    private static ScheduleConfiguration buildSchedule(String ragConfigId, Integer version, String sourceId,
                                                       String name, IngestionSource source) {

        var schedule = new ScheduleConfiguration();
        schedule.setName(name);
        schedule.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
        schedule.setCronExpression(source.getCron());
        schedule.setTimeZone(RagIngestionSchedules.ZONE.getId());
        schedule.setEnabled(true);
        schedule.setUserId(SCHEDULE_USER_ID);
        // Armed here, exactly as every other creator that writes to the store
        // directly does (RestGroupWorkspace, ConversationHitlService,
        // GroupHitlCoordinator, HitlCrashRecoveryObserver). Neither store's
        // createSchedule computes one, and findDueSchedules never matches a null
        // nextFire, so an unarmed row is stored looking enabled and never fires.
        schedule.setNextFire(RagIngestionSchedules.firstFire(source.getCron()));
        schedule.setMetadata(RagIngestionSchedules.metadata(ragConfigId, version, sourceId));
        return schedule;
    }
}
