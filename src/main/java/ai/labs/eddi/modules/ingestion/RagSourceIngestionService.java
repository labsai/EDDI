/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.runtime.internal.CronParser;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkCounts;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.utils.LogSanitizer;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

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

    private final IngestionPipeline pipeline;
    private final IIngestionStateStore stateStore;
    private final IScheduleStore scheduleStore;
    private final IRagStore ragStore;
    private final IIngestedFileStore fileStore;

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
            IScheduleStore scheduleStore, IRagStore ragStore, IIngestedFileStore fileStore) {
        this.pipeline = pipeline;
        this.stateStore = stateStore;
        this.scheduleStore = scheduleStore;
        this.ragStore = ragStore;
        this.fileStore = fileStore;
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

        Thread worker = Thread.ofVirtual().name("rag-ingestion-" + sourceKey).unstarted(() -> {
            IngestionReport report = null;
            try {
                report = pipeline.run(ragConfigId, knowledgeBase, source, Mode.INGEST, runId, trigger);
                LOGGER.infof("Ingestion of source '%s' finished: %s, %d ingested, %d unchanged, %d tombstoned",
                        LogSanitizer.sanitize(source.getName()), report.outcome(),
                        report.documentsIngested(), report.documentsUnchanged(), report.documentsTombstoned());
            } catch (Throwable t) {
                LOGGER.errorf(t, "Ingestion of source '%s' threw", LogSanitizer.sanitize(source.getName()));
                report = IngestionReport.failed(runId, source.effectiveId(), "The run threw: " + t);
            } finally {
                inFlight.remove(runId);
                try {
                    cleanUpAfterRun(ragConfigId, knowledgeBase, source, runId);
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
        });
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
     */
    void cleanUpAfterRun(String ragConfigId, RagConfiguration ranWith, IngestionSource source, String runId) {
        RagConfiguration current;
        try {
            current = currentKnowledgeBase(ragConfigId).orElse(null);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not re-read knowledge base %s after a run of source '%s'; if the source was "
                    + "removed while it ran, what it wrote in the meantime stays",
                    LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(source.getName()));
            return;
        }
        IngestionSource now = current == null ? null : current.findSource(sourceIdOf(source));
        if (now == null || !now.sameTypeAs(source)) {
            LOGGER.warnf("Source '%s' of knowledge base %s was removed while it was running; removing what the "
                    + "run wrote after that", LogSanitizer.sanitize(source.getName()),
                    LogSanitizer.sanitize(ragConfigId));
            discardWhatTheRunWrote(ragConfigId, ranWith, source, runId);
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
        if (!now.sameScopeAs(source)) {
            withdrawWhatTheRunWrote(ragConfigId, current, source, runId);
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
    private void withdrawWhatTheRunWrote(String ragConfigId, RagConfiguration current, IngestionSource source,
                                         String runId) {
        LOGGER.warnf("The scope of source '%s' of knowledge base %s changed while run %s was in flight; removing "
                + "what that run wrote, and its documents will be embedded again", LogSanitizer.sanitize(source.getName()),
                LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(runId));
        // Content first, chunks second: chunks removed under rows that still carry
        // their hashes would be called "unchanged" by every later run, and files the
        // new scope still lists would stay missing from the store. The other way
        // round, a failed delete leaves the chunks retrievable and the next run
        // re-embeds over them.
        if (!forgetContent(ragConfigId, source, runId)) {
            return;
        }
        if (!pipeline.forgetRun(ragConfigId, current, source, runId)) {
            LOGGER.errorf("Source '%s' of knowledge base %s: what run %s wrote under its previous scope could NOT be "
                    + "removed and stays retrievable until later complete runs stop listing it; purging the source's "
                    + "state (DELETE /ragstore/rags/{id}/sources/{sourceId}/documents) and later complete runs sweep it",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(runId));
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
                    + "so what run %s wrote is kept rather than removed (removing it would leave documents the "
                    + "state still calls unchanged out of the store); it stays retrievable until later complete runs "
                    + "stop listing it", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId),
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
     */
    private void discardWhatTheRunWrote(String ragConfigId, RagConfiguration ranWith, IngestionSource source,
                                        String runId) {
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        Optional<String> claim = pipeline.claimForMaintenance(ragConfigId, source);
        boolean purged = false;
        try {
            History history = claim.map(claimId -> historySince(sourceKey, runId, claimId)).orElse(History.ANOTHER_RUN);
            if (history == History.THIS_RUN_NEWEST) {
                purged = discardSourceContent(ragConfigId, ranWith, source);
                return;
            }
            // Another run owns the state: its rows are forgotten before this run's
            // chunks go, for the reason withdrawWhatTheRunWrote gives. With no other run
            // listed the state is purged after the delete instead, below — but its content
            // is forgotten first all the same: a purge that then fails would leave late
            // rows with valid hashes over chunks that are gone.
            if (!forgetContent(ragConfigId, source, runId)) {
                return;
            }
            boolean removed = pipeline.forgetRun(ragConfigId, ranWith, source, runId);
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
                // Nothing records the delete as owed: the source belongs to the newer
                // run now, and the orphan sweep only reaches these chunks if a later run
                // starts from cleared state. Say so, rather than report a cleanup.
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
        capped.setGoogleDrive(source.getGoogleDrive());
        capped.setCron(null);

        var settings = new IngestionSource.IngestionSettings();
        var original = source.settings();
        settings.setMaxContentLength(original.getMaxContentLength());
        settings.setMaxBytesPerPage(original.getMaxBytesPerPage());
        settings.setTombstoneAfterMissedRuns(original.getTombstoneAfterMissedRuns());
        settings.setMaxSegmentsPerRun(original.getMaxSegmentsPerRun());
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
        String stopped = stoppedSince(ragConfigId, version, source);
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
        return runAsync(ragConfigId, knowledgeBase, source, IngestionRun.Trigger.SCHEDULED, onFinished)
                .map(runId -> IngestionReport.started(runId, source.effectiveId()))
                .orElseGet(() -> IngestionReport.alreadyRunning(source.effectiveId()));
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
     * widen it, and an old schedule whose source is still enabled and scheduled
     * runs as before.
     *
     * @return the reason to skip, or {@code null} to run; also {@code null} when
     *         the newest version cannot be read, so a store hiccup does not drop a
     *         run
     */
    private String stoppedSince(String ragConfigId, Integer version, IngestionSource scheduled) {
        String sourceId = scheduled.effectiveId();
        Optional<RagConfiguration> current;
        try {
            current = currentKnowledgeBase(ragConfigId);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the newest version of knowledge base %s before a scheduled run of source "
                    + "'%s'; running the scheduled version", LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(sourceId));
            return null;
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
        if (!scheduled.sameScopeAs(now)) {
            // A schedule that survived a failed synchronisation would list the old
            // scope in full and tombstone, as missing, what the newer version's runs
            // indexed from the new one. A cron-only change keeps the same scope and runs.
            return "Source reads something else in " + newest + " (scheduled version " + version
                    + "); the schedule is stale";
        }
        if (scheduled.getGoogleDrive() != null && now.getGoogleDrive() != null
                && scheduled.getGoogleDrive().maxFileBytesOrDefault() != now.getGoogleDrive().maxFileBytesOrDefault()) {
            // The size cap is not scope, but a scheduled run under the old cap skips files
            // the newer cap indexes without marking them seen, and a whole-source run would
            // then count them as missing and tombstone their chunks.
            return "Source has a different maxFileBytes in " + newest + " (scheduled version " + version
                    + "); the schedule is stale";
        }
        return null;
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
            source.validate();
        } catch (IllegalArgumentException e) {
            return IngestionReport.failed(null, source.effectiveId(), e.getMessage());
        }
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        if (stateStore.workCounts(sourceKey, Instant.now()).outstanding() == 0) {
            return IngestionReport.skipped(source.effectiveId(), "Nothing is queued for this source");
        }
        var heldUntil = pipeline.throttledUntil(ragConfigId, source);
        if (heldUntil.isPresent()) {
            if (continuations != null) {
                continuations.arm(ragConfigId, sourceIdOf(source), heldUntil.get());
            }
            return IngestionReport.heldBackByThrottle(source.effectiveId(), heldUntil.get());
        }
        return runAsync(ragConfigId, knowledgeBase, source, IngestionRun.Trigger.CONTINUATION, onFinished)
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
        repairUnarmedSchedules();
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
     */
    public void removeSchedules(String ragConfigId, RagConfiguration knowledgeBase) {
        if (knowledgeBase == null || knowledgeBase.getSources() == null) {
            return;
        }
        for (IngestionSource source : knowledgeBase.getSources()) {
            deleteScheduleQuietly(ragConfigId, sourceIdOf(source));
            discardSourceContent(ragConfigId, knowledgeBase, source);
        }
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
     */
    public void discardRemovedSources(String ragConfigId, RagConfiguration previous, RagConfiguration updated) {
        if (previous == null || previous.getSources() == null) {
            return;
        }
        for (IngestionSource source : previous.getSources()) {
            if (source == null) {
                continue;
            }
            IngestionSource now = updated == null ? null : updated.findSource(sourceIdOf(source));
            if (now != null && now.sameTypeAs(source)) {
                continue;
            }
            LOGGER.warnf("Source '%s' of knowledge base %s %s. Everything the knowledge base learned from it%s "
                    + "is being removed.", LogSanitizer.sanitize(source.getName()),
                    LogSanitizer.sanitize(ragConfigId),
                    now == null ? "was removed" : "changed type",
                    source.isUpload() ? ", and its uploaded files," : "");
            discardSourceContent(ragConfigId, previous, source);
        }
    }

    /**
     * Vectors and ingestion state first, then — for a file source — the files that
     * produced them.
     */
    private boolean discardSourceContent(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        boolean forgotten = false;
        try {
            forgotten = pipeline.forgetSource(ragConfigId, knowledgeBase, source);
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not remove what source %s put into knowledge base %s; its chunks stay "
                    + "retrievable", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
        }
        if (!source.isUpload()) {
            return forgotten;
        }
        try {
            long deleted = fileStore.deleteAll(IngestionPipeline.stateKey(ragConfigId, source));
            if (deleted > 0) {
                LOGGER.infof("Deleted %d uploaded file(s) of source %s", deleted,
                        LogSanitizer.sanitize(source.getName()));
            }
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not delete the uploaded files of source %s of knowledge base %s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(ragConfigId));
        }
        return forgotten;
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
