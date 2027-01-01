/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.OwedAt;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.MediaSourceSettings;
import ai.labs.eddi.configs.rag.model.MultimodalSettings;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore.StoredFile;
import ai.labs.eddi.modules.ingestion.files.InMemoryIngestedFileStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.RunStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RagSourceIngestionService} — when a source runs, and keeping its
 * schedule in step with its configuration.
 */
class RagSourceIngestionServiceTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String SOURCE_ID = "src-1";
    private static final IJsonSerialization JSON = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());

    private IngestionPipeline pipeline;
    private InMemoryIngestionStateStore stateStore;
    private IScheduleStore scheduleStore;
    private IRagStore ragStore;
    private InMemoryIngestedFileStore fileStore;
    private RagSourceIngestionService service;

    @BeforeEach
    void setUp() {
        pipeline = mock(IngestionPipeline.class);
        stateStore = new InMemoryIngestionStateStore();
        scheduleStore = mock(IScheduleStore.class);
        ragStore = mock(IRagStore.class);
        fileStore = new InMemoryIngestedFileStore();
        service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
        // The reservation is the real one, against the real store: with a bare mock it
        // returns an empty Optional and every runAsync assertion below passes for the
        // wrong reason.
        when(pipeline.reserveRun(anyString(), any())).thenAnswer(invocation -> stateStore
                .startRun(IngestionPipeline.stateKey(invocation.getArgument(0), invocation.getArgument(1))));
        // The maintenance claim too: a purge is decided under it.
        when(pipeline.claimForMaintenance(anyString(), any())).thenAnswer(invocation -> stateStore
                .startRun(IngestionPipeline.stateKey(invocation.getArgument(0), invocation.getArgument(1))));
        doAnswer(invocation -> {
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(invocation.getArgument(2),
                    IngestionPipeline.stateKey(invocation.getArgument(0), invocation.getArgument(1)),
                    IIngestionStateStore.IngestionRun.Status.MAINTENANCE, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));
            return null;
        }).when(pipeline).releaseClaim(anyString(), any(), anyString());
        // Every knowledge base at one destination unless a test says otherwise; a
        // retry pins it with its binding, as the pipeline does.
        when(pipeline.destinationOf(anyString(), any())).thenReturn("dest:default");
        when(pipeline.pinDestination(anyString(), any())).thenAnswer(invocation -> new IngestionPipeline.PinnedDestination(
                pipeline.destinationOf(invocation.getArgument(0), invocation.getArgument(1)), Map.of()));
        // The claim's heartbeat, as the pipeline renews it, against the real store; its
        // ticks are driven by the tests that need them.
        when(pipeline.claimLease(any())).thenReturn(CLAIM_LEASE);
        when(pipeline.renewClaim(anyString(), any(), anyString())).thenAnswer(invocation -> {
            Instant deadline = Instant.now().plus(CLAIM_LEASE);
            return stateStore.renewRun(IngestionPipeline.stateKey(invocation.getArgument(0), invocation.getArgument(1)),
                    invocation.getArgument(2), deadline) ? Optional.of(deadline) : Optional.empty();
        });
        heartbeats = new ManualHeartbeat();
        service.useHeartbeat(heartbeats);
        // A retry asked for by a run's admission runs inline unless a test holds it.
        service.useCleanupDispatcher(Runnable::run);
    }

    /** The store of a run that wrote to the one destination there is. */
    private static RunStore wroteThere() {
        var runStore = new RunStore();
        runStore.opened(new IngestionPipeline.PinnedDestination("dest:default", Map.of()));
        runStore.writing();
        return runStore;
    }

    private static final Duration CLAIM_LEASE = Duration.ofMinutes(25);

    /**
     * A file store whose first version-checked delete fails, as an unwell store
     * would; the cleanup lists the files and deletes each by version, so this is
     * where a failure has to be injected. Later calls behave as the in-memory store
     * does.
     */
    private static final class FailsOnceOnDeleteVersion extends InMemoryIngestedFileStore {
        private boolean failed;

        @Override
        public synchronized boolean deleteVersion(String sourceKey, StoredFile listed) {
            if (!failed) {
                failed = true;
                throw new IllegalStateException("file store unwell");
            }
            return super.deleteVersion(sourceKey, listed);
        }
    }

    private ManualHeartbeat heartbeats;

    /** The claims' heartbeat, ticked by hand. */
    private static final class ManualHeartbeat implements MaintenanceClaimLease.Heartbeat {

        private final List<Runnable> ticks = new ArrayList<>();

        @Override
        public AutoCloseable every(Duration interval, Runnable tick) {
            ticks.add(tick);
            return () -> ticks.remove(tick);
        }

        void tick() {
            List.copyOf(ticks).forEach(Runnable::run);
        }
    }

    private static IngestionSource source(String cron) {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");

        var source = new IngestionSource();
        source.setId(SOURCE_ID);
        source.setName("docs");
        source.setWeb(web);
        source.setCron(cron);
        return source;
    }

    @Nested
    @DisplayName("a run whose process died")
    class AbandonedRuns {

        private String runStartedAgo(Duration ago) {
            String runId = stateStore.startRun(IngestionPipeline.stateKey(KB_ID, source(null))).orElseThrow();
            stateStore.backdateRun(runId, Instant.now().minus(ago));
            return runId;
        }

        /**
         * Observed live: a crawl killed by a restart stayed RUNNING in the history an
         * hour after its 25-minute threshold, because only claiming a new run reaped.
         */
        @Test
        @DisplayName("reads as failed in the history once past the stale threshold, without a new run")
        void historyShowsItFailed() {
            String runId = runStartedAgo(Duration.ofHours(1));

            var runs = service.listRuns(KB_ID, source(null), 20);

            assertEquals(1, runs.size());
            assertEquals(runId, runs.getFirst().runId());
            assertEquals(IIngestionStateStore.IngestionRun.Status.FAILED, runs.getFirst().status());
            assertTrue(runs.getFirst().error().contains("abandoned"), runs.getFirst().error());
        }

        /** activeRun is the guard purge and file delete answer 409 on. */
        @Test
        @DisplayName("no longer counts as active, so purge and file delete are not refused")
        void noLongerActive() {
            runStartedAgo(Duration.ofHours(1));

            assertTrue(service.activeRun(KB_ID, source(null)).isEmpty());
        }

        @Test
        @DisplayName("a run inside its time budget is left running")
        void liveRunUntouched() {
            String runId = runStartedAgo(Duration.ofMinutes(5));

            assertEquals(runId, service.activeRun(KB_ID, source(null)).orElseThrow().runId());
            assertEquals(IIngestionStateStore.IngestionRun.Status.RUNNING,
                    service.listRuns(KB_ID, source(null), 20).getFirst().status());
        }

        @Test
        @DisplayName("the threshold follows the source's own time budget")
        void thresholdFollowsTheBudget() {
            var longRunning = source(null);
            var settings = new IngestionSource.IngestionSettings();
            settings.setTimeBudgetMinutes(180);
            longRunning.setSettings(settings);
            String runId = stateStore.startRun(IngestionPipeline.stateKey(KB_ID, longRunning)).orElseThrow();
            stateStore.backdateRun(runId, Instant.now().minus(Duration.ofHours(1)));

            assertEquals(runId, service.activeRun(KB_ID, longRunning).orElseThrow().runId(),
                    "an hour into a three-hour budget is a slow run, not a dead one");
        }

        /**
         * The claim records the deadline from the budget the run started under. A read
         * judged it by the source's current settings instead — lowering the budget
         * mid-run declared the live run dead, and purge and file delete could then
         * proceed underneath its worker.
         */
        @Test
        @DisplayName("lowering the budget mid-run does not have the live run reaped")
        void loweredBudgetDoesNotReapALiveRun() {
            String runId = stateStore.startRun(IngestionPipeline.stateKey(KB_ID, source(null)),
                    Instant.now().plus(Duration.ofMinutes(180 + 15))).orElseThrow();
            stateStore.backdateRun(runId, Instant.now().minus(Duration.ofMinutes(20)));
            var lowered = source(null);
            var settings = new IngestionSource.IngestionSettings();
            settings.setTimeBudgetMinutes(1);
            lowered.setSettings(settings);

            assertEquals(runId, service.activeRun(KB_ID, lowered).orElseThrow().runId());
        }

        @Test
        @DisplayName("a reap that fails does not fail the read")
        void failingReapDoesNotBreakTheRead() {
            var failing = new InMemoryIngestionStateStore() {
                @Override
                public synchronized int reapStaleRuns(String sourceId, Instant startedBefore) {
                    throw new IngestionStateStoreException("store unavailable", new RuntimeException());
                }
            };
            var withFailingStore = new RagSourceIngestionService(pipeline, failing, scheduleStore, ragStore, fileStore, JSON);
            failing.startRun(IngestionPipeline.stateKey(KB_ID, source(null)));

            assertEquals(1, assertDoesNotThrow(() -> withFailingStore.listRuns(KB_ID, source(null), 20)).size());
            assertTrue(assertDoesNotThrow(() -> withFailingStore.activeRun(KB_ID, source(null))).isPresent());
        }
    }

    @Test
    @DisplayName("a record that owes files only keeps no store parameters, which may hold literal credentials")
    void aFilesOnlyRecordKeepsNoStoreParameters() {
        var config = knowledgeBase();
        config.setStoreParameters(Map.of("password", "literal-secret"));

        assertEquals("literal-secret", RagSourceIngestionService.deletionTarget(config).getStoreParameters().get("password"));
        assertNull(RagSourceIngestionService.filesOnlyTarget(config).getStoreParameters());
    }

    private static RagConfiguration knowledgeBase(IngestionSource... sources) {
        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setSources(List.of(sources));
        return config;
    }

    @Nested
    @DisplayName("schedules")
    class Schedules {

        /** A fire names the current version unless a test saves a newer one. */
        @BeforeEach
        void theFiredVersionIsCurrent() throws Exception {
            var currentVersion = mock(IResourceStore.IResourceId.class);
            lenient().when(currentVersion.getVersion()).thenReturn(1);
            lenient().when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(currentVersion);
        }

        @Test
        @DisplayName("creates one schedule per source that has a cron, under its deterministic name")
        void createsScheduleForCron() throws Exception {
            var source = source("0 2 * * *");

            service.syncSchedules(KB_ID, 1, knowledgeBase(source), Set.of());

            ArgumentCaptor<ScheduleConfiguration> captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore).createSchedule(captor.capture());
            ScheduleConfiguration schedule = captor.getValue();
            assertEquals(RagIngestionSchedules.scheduleName(KB_ID, SOURCE_ID), schedule.getName());
            assertEquals("0 2 * * *", schedule.getCronExpression());
            assertTrue(RagIngestionSchedules.isIngestionSchedule(schedule.getMetadata()));
            assertEquals(KB_ID, RagIngestionSchedules.ragConfigId(schedule.getMetadata()));
            assertEquals(SOURCE_ID, RagIngestionSchedules.sourceId(schedule.getMetadata()));
        }

        @Test
        @DisplayName("a cron more frequent than the deployment allows is refused, naming the source")
        void refusesACronBelowTheMinimumInterval() {
            // Ingestion schedules are written to the store directly, not through the
            // schedule API that enforces eddi.schedule.min-interval-seconds — so the
            // operator's minimum held for every schedule but these.
            service.minIntervalSeconds = 3600;
            var knowledgeBase = knowledgeBase(source("*/5 * * * *"));

            var failure = assertThrows(IllegalArgumentException.class,
                    () -> service.requireAllowedIntervals(knowledgeBase));

            assertTrue(failure.getMessage().contains("docs"), failure.getMessage());
            assertTrue(failure.getMessage().contains("min-interval-seconds"), failure.getMessage());
            assertDoesNotThrow(() -> service.requireAllowedIntervals(knowledgeBase(source("0 2 * * *"))));
        }

        @Test
        @DisplayName("a writer that skipped the check still does not get a too-frequent schedule")
        void syncSkipsACronBelowTheMinimumInterval() throws Exception {
            service.minIntervalSeconds = 3600;

            service.syncSchedules(KB_ID, 1, knowledgeBase(source("*/5 * * * *")), Set.of());

            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("deletes the old schedule first, so syncing twice leaves exactly one")
        void syncIsAnUpsert() throws Exception {
            // Deterministic name + delete-then-create. The draft searched
            // readAllSchedules(1000) instead, which past a thousand schedules failed to
            // find the row and created a duplicate.
            var source = source("0 2 * * *");

            service.syncSchedules(KB_ID, 1, knowledgeBase(source), Set.of());
            service.syncSchedules(KB_ID, 1, knowledgeBase(source), Set.of());

            verify(scheduleStore, times(2))
                    .deleteSchedulesByName(RagIngestionSchedules.scheduleName(KB_ID, SOURCE_ID));
        }

        @Test
        @DisplayName("a source with no cron gets no schedule, but any old one is still removed")
        void noCronMeansNoSchedule() throws Exception {
            service.syncSchedules(KB_ID, 1, knowledgeBase(source(null)), Set.of());

            verify(scheduleStore).deleteSchedulesByName(RagIngestionSchedules.scheduleName(KB_ID, SOURCE_ID));
            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("a disabled source stops running rather than keeping its schedule")
        void disabledSourceIsUnscheduled() throws Exception {
            var source = source("0 2 * * *");
            source.setEnabled(false);

            service.syncSchedules(KB_ID, 1, knowledgeBase(source), Set.of());

            verify(scheduleStore).deleteSchedulesByName(RagIngestionSchedules.scheduleName(KB_ID, SOURCE_ID));
            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("a schedule that could not be written is surfaced, not swallowed")
        void scheduleFailureIsSurfaced() throws Exception {
            // The draft returned 201 with its schedule creation silently failed, leaving
            // a source that looked scheduled and never ran.
            when(scheduleStore.createSchedule(any())).thenThrow(new IResourceStore.ResourceStoreException("nope"));

            assertThrows(IllegalStateException.class,
                    () -> service.syncSchedules(KB_ID, 1, knowledgeBase(source("0 2 * * *")), Set.of()));
        }

        @Test
        @DisplayName("deleting a knowledge base removes its sources' schedules")
        void removesSchedulesOnDelete() throws Exception {
            service.removeSchedules(KB_ID, knowledgeBase(source("0 2 * * *")));

            verify(scheduleStore).deleteSchedulesByName(RagIngestionSchedules.scheduleName(KB_ID, SOURCE_ID));
        }

        @Test
        @DisplayName("removing schedules tolerates a store failure rather than blocking the delete")
        void removeToleratesStoreFailure() throws Exception {
            when(scheduleStore.deleteSchedulesByName(anyString()))
                    .thenThrow(new IResourceStore.ResourceStoreException("nope"));

            service.removeSchedules(KB_ID, knowledgeBase(source("0 2 * * *")));
        }

        @Test
        @DisplayName("a knowledge base with no sources needs no schedule work")
        void noSourcesIsANoOp() throws Exception {
            var empty = new RagConfiguration();
            empty.setSources(null);

            service.syncSchedules(KB_ID, 1, empty, Set.of());
            service.removeSchedules(KB_ID, empty);

            verify(scheduleStore, never()).createSchedule(any());
        }
    }

    @Nested
    @DisplayName("review findings")
    class ReviewFindings {

        @Test
        @DisplayName("a source removed from the knowledge base loses its schedule")
        void removedSourceLosesItsSchedule() throws Exception {
            // syncSchedules only walked the NEW document's sources, so a source deleted
            // from sources[] kept its schedule — still naming the old version, still
            // crawling a third party on a cron, with nothing in the configuration left
            // to show for it or to switch it off.
            var remaining = source("0 2 * * *");
            remaining.setId("src-keep");

            service.syncSchedules(KB_ID, 2, knowledgeBase(remaining), Set.of("src-keep", "src-removed"));

            verify(scheduleStore).deleteSchedulesByName(RagIngestionSchedules.scheduleName(KB_ID, "src-removed"));
        }

        @Test
        @DisplayName("a source that is still present keeps exactly one schedule")
        void survivingSourceIsNotDoubleDeleted() throws Exception {
            var source = source("0 2 * * *");

            service.syncSchedules(KB_ID, 2, knowledgeBase(source), Set.of(SOURCE_ID));

            // Once for the upsert, and NOT a second time as a supposed removal.
            verify(scheduleStore, times(1))
                    .deleteSchedulesByName(RagIngestionSchedules.scheduleName(KB_ID, SOURCE_ID));
        }

        @Test
        @DisplayName("a preview cannot block its caller for the source's full time budget")
        void previewIsCapped() {
            // Preview is synchronous and unguarded by the single-in-flight rule, so an
            // uncapped one holds a request thread for up to a day per click while
            // sending that much traffic to a third party.
            var generous = source(null);
            var settings = new IngestionSource.IngestionSettings();
            settings.setTimeBudgetMinutes(1440);
            generous.setSettings(settings);
            when(pipeline.run(anyString(), any(), any(), eq(Mode.PREVIEW)))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));

            service.preview(KB_ID, knowledgeBase(generous), generous);

            ArgumentCaptor<IngestionSource> used = ArgumentCaptor.forClass(IngestionSource.class);
            verify(pipeline).run(anyString(), any(), used.capture(), eq(Mode.PREVIEW));
            assertTrue(used.getValue().settings().timeBudgetMinutesOrDefault() <= 2,
                    "preview budget was " + used.getValue().settings().timeBudgetMinutesOrDefault() + " minutes");
        }

        @Test
        @DisplayName("a preview never runs against the source's own schedule or identity")
        void previewDoesNotInheritCron() {
            var scheduled = source("0 2 * * *");
            when(pipeline.run(anyString(), any(), any(), eq(Mode.PREVIEW)))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));

            service.preview(KB_ID, knowledgeBase(scheduled), scheduled);

            ArgumentCaptor<IngestionSource> used = ArgumentCaptor.forClass(IngestionSource.class);
            verify(pipeline).run(anyString(), any(), used.capture(), eq(Mode.PREVIEW));
            assertEquals(null, used.getValue().getCron());
            assertEquals(SOURCE_ID, used.getValue().getId(), "state must still be keyed the same way");
        }
    }

    /**
     * The rows {@code createSchedule} was handed, and what {@code findDueSchedules}
     * would make of them.
     *
     * <p>
     * The filter below is the one both stores run, transcribed: {@code enabled =
     * true AND nextFire <= now AND fireStatus = PENDING}. It is spelled out here
     * rather than mocked away because the whole defect lives in that comparison — a
     * schedule created without a {@code nextFire} is stored looking enabled and is
     * never selected, on either backend, for ever.
     */
    private static final class StoredSchedules {

        private final List<ScheduleConfiguration> rows = new ArrayList<>();

        String record(ScheduleConfiguration schedule) {
            schedule.setId(UUID.randomUUID().toString());
            rows.add(schedule);
            return schedule.getId();
        }

        ScheduleConfiguration only() {
            assertEquals(1, rows.size(), "expected exactly one schedule to have been created");
            return rows.get(0);
        }

        List<ScheduleConfiguration> due(Instant now) {
            return rows.stream()
                    .filter(row -> row.isEnabled()
                            && row.getNextFire() != null
                            && !row.getNextFire().isAfter(now)
                            && row.getFireStatus() == ScheduleConfiguration.FireStatus.PENDING)
                    .toList();
        }
    }

    private StoredSchedules recordingStore() throws Exception {
        var stored = new StoredSchedules();
        when(scheduleStore.createSchedule(any()))
                .thenAnswer(invocation -> stored.record(invocation.getArgument(0)));
        return stored;
    }

    @Nested
    @DisplayName("arming the schedule")
    class Arming {

        @Test
        @DisplayName("a source with a cron is due once its fire time arrives")
        void scheduledSourceBecomesDue() throws Exception {
            var stored = recordingStore();

            service.syncSchedules(KB_ID, 1, knowledgeBase(source("0 2 * * *")), Set.of());

            ScheduleConfiguration schedule = stored.only();
            Instant fireTime = schedule.getNextFire();
            assertNotNull(fireTime, "a schedule stored without a next fire time can never be selected by a poll");
            assertTrue(stored.due(fireTime.minusSeconds(60)).isEmpty(), "it must not be due before its time");
            assertEquals(List.of(schedule), stored.due(fireTime),
                    "the schedule must come back from findDueSchedules once its time arrives");
            assertEquals(List.of(schedule), stored.due(fireTime.plusSeconds(3600)),
                    "a poll that ran late must still find it");
        }

        @Test
        @DisplayName("the fire time is the cron read in UTC, and the schedule says so")
        void armedInUtc() throws Exception {
            // The poller re-arms in resolveTimeZone(schedule.getTimeZone()), which falls
            // back to eddi.schedule.default-timezone. Leaving the zone unset would mean
            // the first fire and every later one were computed in different zones on any
            // deployment that sets it.
            var stored = recordingStore();

            service.syncSchedules(KB_ID, 1, knowledgeBase(source("0 2 * * *")), Set.of());

            ScheduleConfiguration schedule = stored.only();
            assertEquals("UTC", schedule.getTimeZone());
            var fireTime = schedule.getNextFire().atZone(ZoneId.of("UTC"));
            assertEquals(2, fireTime.getHour());
            assertEquals(0, fireTime.getMinute());
            assertTrue(schedule.getNextFire().isAfter(Instant.now()), "the first fire is in the future");
        }

        @Test
        @DisplayName("a cron that can never match is refused rather than stored unfired")
        void unsatisfiableCronIsRefused() throws Exception {
            // "0 0 30 2 *" parses — CronParser.validate accepts it — and matches no day
            // in any year. Stored, it is a source that shows as scheduled for ever.
            var source = source("0 0 30 2 *");

            assertThrows(IllegalArgumentException.class,
                    () -> service.syncSchedules(KB_ID, 1, knowledgeBase(source), Set.of()));
            verify(scheduleStore, never()).createSchedule(any());
        }
    }

    @Nested
    @DisplayName("startup repair of schedules stored before they were armed")
    class StartupRepair {

        private ScheduleConfiguration unarmedIngestionSchedule() {
            var schedule = new ScheduleConfiguration();
            schedule.setId("sched-1");
            schedule.setName(RagIngestionSchedules.scheduleName(KB_ID, SOURCE_ID));
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
            schedule.setCronExpression("0 2 * * *");
            schedule.setEnabled(true);
            schedule.setMetadata(RagIngestionSchedules.metadata(KB_ID, 1, SOURCE_ID));
            return schedule;
        }

        private void storeHolds(ScheduleConfiguration... schedules) throws Exception {
            when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean()))
                    .thenAnswer(invocation -> (int) invocation.getArgument(1) == 0
                            ? List.of(schedules)
                            : List.of());
            // The conditional write succeeds by default — Mockito's own default for a
            // boolean is false, which would model a store where every node always
            // loses the race and nothing is ever armed. The test that cares about
            // losing it overrides this.
            when(scheduleStore.armIfUnarmed(anyString(), any())).thenReturn(true);
        }

        @Test
        @DisplayName("an ingestion schedule with no fire time is given one")
        void armsTheBrokenRow() throws Exception {
            storeHolds(unarmedIngestionSchedule());

            service.repairUnarmedSchedules();

            ArgumentCaptor<Instant> fireTime = ArgumentCaptor.forClass(Instant.class);
            verify(scheduleStore).armIfUnarmed(eq("sched-1"), fireTime.capture());
            assertNotNull(fireTime.getValue());
            assertEquals(2, fireTime.getValue().atZone(ZoneId.of("UTC")).getHour());
        }

        @Test
        @DisplayName("the write is conditional, so a second node cannot move a fire time already set")
        void armsOnlyWhileStillUnarmed() throws Exception {
            // Each node computes its own occurrence from its own clock, so across a
            // cron boundary they differ — an unconditional write let the slower node
            // replace the earlier fire with the later one and skip it. The condition
            // belongs in the store's predicate, which is the only place both nodes
            // meet.
            storeHolds(unarmedIngestionSchedule());

            service.repairUnarmedSchedules();

            verify(scheduleStore).armIfUnarmed(eq("sched-1"), any());
            verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
        }

        @Test
        @DisplayName("running it again changes nothing, because nothing is unarmed any more")
        void isIdempotent() throws Exception {
            var repaired = unarmedIngestionSchedule();
            repaired.setNextFire(Instant.now().plusSeconds(3600));
            storeHolds(repaired);

            service.repairUnarmedSchedules();

            verify(scheduleStore, never()).armIfUnarmed(anyString(), any());
        }

        @Test
        @DisplayName("schedules that are not this feature's are left alone")
        void leavesOtherSchedulesAlone() throws Exception {
            var foreign = unarmedIngestionSchedule();
            foreign.setMetadata(Map.of("hitlType", "hitl_timeout"));
            var disabled = unarmedIngestionSchedule();
            disabled.setId("sched-2");
            disabled.setEnabled(false);
            var cronless = unarmedIngestionSchedule();
            cronless.setId("sched-3");
            cronless.setCronExpression(null);
            storeHolds(foreign, disabled, cronless);

            service.repairUnarmedSchedules();

            verify(scheduleStore, never()).armIfUnarmed(anyString(), any());
        }

        @Test
        @DisplayName("a store that cannot be read does not stop the application starting")
        void survivesAStoreFailure() throws Exception {
            when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean()))
                    .thenThrow(new IResourceStore.ResourceStoreException("nope"));

            service.repairUnarmedSchedules();

            verify(scheduleStore, never()).armIfUnarmed(anyString(), any());
        }

        @Test
        @DisplayName("the sweep can be turned off")
        void canBeDisabled() throws Exception {
            service.scheduleRepairEnabled = false;
            storeHolds(unarmedIngestionSchedule());

            service.repairUnarmedSchedules();

            verify(scheduleStore, never()).readAllSchedules(anyInt(), anyInt(), anyBoolean());
            assertFalse(service.scheduleRepairEnabled);
        }

        /**
         * Review finding (Copilot, #818): the listing this sweep walks is a snapshot,
         * and {@code setScheduleEnabled} overwrote {@code nextFire} unconditionally.
         * Two nodes booting together both see the row as unarmed, and the slower one's
         * later {@code Instant.now()} replaced the first node's occurrence with the
         * following one — a skipped fire. The condition now lives in the store's write
         * predicate, so the second node's write matches nothing and it is told so.
         */
        @Test
        @DisplayName("a row another node armed while the sweep was listing is left alone")
        void doesNotOverwriteARowAnotherNodeAlreadyArmed() throws Exception {
            storeHolds(unarmedIngestionSchedule());
            // What the store reports when its "still unarmed" predicate matched nothing
            // — the row acquired a fire time between the listing and this write.
            when(scheduleStore.armIfUnarmed(anyString(), any())).thenReturn(false);

            var result = assertDoesNotThrow(() -> service.repairUnarmedSchedules());

            verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
            assertEquals(0, result.armed(),
                    "a row somebody else armed is not one this sweep repaired, and counting it would "
                            + "report work that did not happen");
            assertTrue(result.complete(), "losing the race is not a reason to call the sweep unfinished");
        }

        /**
         * Review finding (Copilot, #818): the page bound is a deliberate safety limit,
         * but it used to stop the walk without saying so — an operator read "armed 12
         * schedules" and could not tell a finished repair from one that stopped a page
         * short of the row they were waiting on.
         */
        @Test
        @DisplayName("stopping at the page bound is reported, not swallowed")
        void aTruncatedSweepSaysSo() throws Exception {
            var armed = unarmedIngestionSchedule();
            armed.setNextFire(Instant.now().plusSeconds(3600));
            // Every page full, for ever: the walk can only end at its own bound.
            when(scheduleStore.readAllSchedules(anyInt(), anyInt(), anyBoolean()))
                    .thenReturn(Collections.nCopies(RagSourceIngestionService.REPAIR_PAGE_SIZE, armed));

            var result = service.repairUnarmedSchedules();

            assertFalse(result.complete(),
                    "the sweep stopped at its own bound rather than at the end of the data, and the "
                            + "difference is the whole point: rows beyond it were never examined");
            verify(scheduleStore, times(RagSourceIngestionService.REPAIR_MAX_PAGES))
                    .readAllSchedules(anyInt(), anyInt(), anyBoolean());
        }

        /**
         * Review finding (CodeRabbit, #818): the repair arms through
         * {@code armIfUnarmed}, which writes {@code nextFire} and nothing else — a
         * legacy row's null {@code timeZone} stays null. Every fire after the first is
         * therefore re-armed by the poller through {@code resolveTimeZone(null)}, the
         * deployment default, so arming the first one in UTC regardless would hand a
         * non-UTC deployment exactly one interval of the wrong length. That is the same
         * drift {@code buildSchedule}'s {@code setTimeZone} was fixed for, arriving by
         * the back door.
         */
        @Test
        @DisplayName("a legacy row with no zone is armed in the zone the poller will use, not in UTC")
        void armsLegacyRowsInThePollerZone() throws Exception {
            service.defaultTimeZone = "Asia/Tokyo";
            var schedule = unarmedIngestionSchedule();
            schedule.setCronExpression("0 2 * * *");
            schedule.setTimeZone(null);
            storeHolds(schedule);

            service.repairUnarmedSchedules();

            var fireTime = ArgumentCaptor.forClass(Instant.class);
            verify(scheduleStore).armIfUnarmed(eq("sched-1"), fireTime.capture());
            assertEquals(2, fireTime.getValue().atZone(ZoneId.of("Asia/Tokyo")).getHour(),
                    "02:00 means 02:00 in the zone this row will be re-armed in; computing it in UTC "
                            + "would make the first interval the odd one out on every deployment that "
                            + "sets a time zone");
        }

        @Test
        @DisplayName("a row that names its own zone is armed in that zone")
        void armsInTheRowsOwnZoneWhenItHasOne() throws Exception {
            service.defaultTimeZone = "Asia/Tokyo";
            var schedule = unarmedIngestionSchedule();
            schedule.setCronExpression("0 2 * * *");
            schedule.setTimeZone("UTC");
            storeHolds(schedule);

            service.repairUnarmedSchedules();

            var fireTime = ArgumentCaptor.forClass(Instant.class);
            verify(scheduleStore).armIfUnarmed(eq("sched-1"), fireTime.capture());
            assertEquals(2, fireTime.getValue().atZone(ZoneId.of("UTC")).getHour(),
                    "the row's own zone is what the poller resolves first, so it is what the repair "
                            + "must arm in");
        }

        @Test
        @DisplayName("reaching the end of the data is reported as a complete sweep")
        void aFullSweepSaysSo() throws Exception {
            storeHolds(unarmedIngestionSchedule());

            var result = service.repairUnarmedSchedules();

            assertTrue(result.complete(), "a short page is the end of the data, and that is a finished sweep");
            assertEquals(1, result.armed());
        }
    }

    @Nested
    @DisplayName("scheduled fire")
    class ScheduledFire {

        /** A fire names the current version unless a test saves a newer one. */
        @BeforeEach
        void theFiredVersionIsCurrent() throws Exception {
            var currentVersion = mock(IResourceStore.IResourceId.class);
            lenient().when(currentVersion.getVersion()).thenReturn(1);
            lenient().when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(currentVersion);
        }

        @Test
        @DisplayName("held back while the last run's throttle lasts: no run claimed, nothing listed")
        void heldBackByTheThrottleGate() throws Exception {
            var source = source("*/10 * * * *");
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(source));
            Instant until = Instant.parse("2026-11-22T08:00:00Z");
            when(pipeline.throttledUntil(eq(KB_ID), any(IngestionSource.class))).thenReturn(Optional.of(until));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.THROTTLED, report.outcome());
            assertNull(report.runId(), "no run was started");
            assertEquals(until, report.resumeAfter());
            verify(pipeline, never()).reserveRun(anyString(), any());
            verify(pipeline, never()).run(anyString(), any(), any(), any(), anyString(), any(), any());
        }

        @Test
        @DisplayName("loads the knowledge base, claims a run and starts it on its own worker")
        void runsTheNamedSource() throws Exception {
            var source = source("0 2 * * *");
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(source));
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.STARTED, report.outcome());
            assertTrue(report.isSuccess(), "a started run is a successful fire");
            verify(pipeline, timeout(5_000)).run(eq(KB_ID), any(RagConfiguration.class),
                    any(IngestionSource.class), eq(Mode.INGEST), eq(report.runId()), eq(IIngestionStateStore.IngestionRun.Trigger.SCHEDULED),
                    any());
        }

        @Test
        @DisplayName("an old schedule left behind by a failed sync runs under the newest version's ceilings")
        void newestCeilingsApplyToTheFire() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(source("0 2 * * *")));
            var capped = source("0 2 * * *");
            var settings = new IngestionSource.IngestionSettings();
            settings.setMaxCostPerRunUsd(2.0);
            settings.setMaxCostPerDayUsd(1.0);
            settings.setCostPerMillionTokens(0.5);
            settings.setMediaCostPerItemUsd(0.25);
            capped.setSettings(settings);
            newestVersionIs(knowledgeBase(capped));
            var ran = ArgumentCaptor.forClass(IngestionSource.class);
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));

            service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            verify(pipeline, timeout(5_000)).run(eq(KB_ID), any(RagConfiguration.class), ran.capture(), eq(Mode.INGEST),
                    anyString(), any(), any());
            var effective = ran.getValue().settings();
            assertEquals(2.0, effective.getMaxCostPerRunUsd());
            assertEquals(1.0, effective.getMaxCostPerDayUsd());
            assertEquals(0.5, effective.getCostPerMillionTokens(), "a ceiling needs the price that goes with it");
            assertEquals(0.25, effective.getMediaCostPerItemUsd(), "the price of a media call goes with it too");
        }

        private IngestionSource firedSource(IngestionSource scheduled, IngestionSource newest) throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(scheduled));
            newestVersionIs(knowledgeBase(newest));
            return fire();
        }

        private IngestionSource fire() throws Exception {
            var ran = ArgumentCaptor.forClass(IngestionSource.class);
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));
            service.processScheduledFire(KB_ID, 1, SOURCE_ID);
            verify(pipeline, timeout(5_000)).run(eq(KB_ID), any(RagConfiguration.class), ran.capture(), eq(Mode.INGEST),
                    anyString(), any(), any());
            return ran.getValue();
        }

        private IngestionSource priced(Double perMillion, double perMediaCall) {
            var source = source("0 2 * * *");
            var settings = new IngestionSource.IngestionSettings();
            settings.setCostPerMillionTokens(perMillion);
            settings.setMediaCostPerItemUsd(perMediaCall);
            source.setSettings(settings);
            return source;
        }

        @Test
        @DisplayName("a stale fire keeps the older version's price where the newest is lower or absent")
        void aStaleFireNeverUnderstatesThePrice() throws Exception {
            var cheaper = firedSource(priced(1.0, 0.05), priced(0.01, 0.01)).settings();

            assertEquals(1.0, cheaper.getCostPerMillionTokens(), "it embeds with the older model");
            assertEquals(0.05, cheaper.getMediaCostPerItemUsd());
        }

        @Test
        @DisplayName("a stale fire whose newest version names no price keeps the older one")
        void aStaleFireKeepsItsPriceWhenTheNewestHasNone() throws Exception {
            assertEquals(1.0, firedSource(priced(1.0, 0.05), priced(null, 0.05)).settings().getCostPerMillionTokens());
        }

        @Test
        @DisplayName("an unpriced older model is not given the price of the newest version's other model")
        void aStaleFireDoesNotPriceAnOlderModelAtAnothersPrice() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(priced(null, 0.05)));
            var otherModel = knowledgeBase(priced(0.01, 0.05));
            otherModel.setEmbeddingParameters(Map.of("model", "text-embedding-3-large"));
            otherModel.setEmbeddingProvider("openai");
            newestVersionIs(otherModel);

            assertNull(fire().settings().getCostPerMillionTokens(), "left unpriced, as the older version was");
        }

        @Test
        @DisplayName("another Azure deployment is another model, and an omitted one is the default deployment")
        void aStaleFireComparesAzureDeployments() throws Exception {
            var older = knowledgeBase(priced(null, 0.05));
            older.setEmbeddingProvider("azure-openai");
            older.setEmbeddingParameters(Map.of("deploymentName", "a"));
            when(ragStore.read(KB_ID, 1)).thenReturn(older);
            var newer = knowledgeBase(priced(0.01, 0.05));
            newer.setEmbeddingProvider("azure-openai");
            newer.setEmbeddingParameters(Map.of("deploymentName", "text-embedding-3-small"));
            newestVersionIs(newer);

            assertNull(fire().settings().getCostPerMillionTokens(), "deployment a stays unpriced");

            older.setEmbeddingParameters(Map.of());
            assertEquals(0.01, fire().settings().getCostPerMillionTokens(), "the omitted deployment is the default one");
        }

        @Test
        @DisplayName("an omitted model is the provider's default: naming it later is not another model")
        void aStaleFireTreatsAnOmittedModelAsTheDefault() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(priced(null, 0.05)));
            var named = knowledgeBase(priced(0.01, 0.05));
            named.setEmbeddingProvider("openai");
            named.setEmbeddingParameters(Map.of("model", "text-embedding-3-small"));
            newestVersionIs(named);

            assertEquals(0.01, fire().settings().getCostPerMillionTokens());
        }

        @Test
        @DisplayName("an old schedule is skipped while the newest version cannot be read, and runs once it can")
        void aStaleFireWaitsForAReadableNewestVersion() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(source("0 2 * * *")));
            newestVersionIs(knowledgeBase(source("0 2 * * *")));
            when(ragStore.read(KB_ID, 2)).thenThrow(new IResourceStore.ResourceStoreException("database down"));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome(), String.valueOf(report));
            assertTrue(report.message().contains("could not be read"), report.message());
            verify(pipeline, never()).run(anyString(), any(), any(), any(), anyString(), any(), any());

            when(ragStore.getCurrentResourceId(KB_ID)).thenThrow(new IllegalStateException("database down"));
            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());

            newestVersionIs(knowledgeBase(source("0 2 * * *")));
            fire();
        }

        @Test
        @DisplayName("an unpriced older version takes the newest price of the same model")
        void aStaleFireTakesTheSameModelsNewPrice() throws Exception {
            assertEquals(0.01, firedSource(priced(null, 0.05), priced(0.01, 0.05)).settings().getCostPerMillionTokens());
        }

        @Test
        @DisplayName("a stale fire lists no more files than its schedule named, and no more than the newest allows")
        void aStaleFireNeverRaisesTheFileLimit() throws Exception {
            var scheduled = driveSource("folderA", "0 2 * * *");
            scheduled.getGoogleDrive().setMaxFiles(100);
            var newest = driveSource("folderA", "0 2 * * *");
            newest.getGoogleDrive().setMaxFiles(1_000);
            newest.getGoogleDrive().setMaxQuotaUnitsPerDay(1_000L);

            var fired = firedSource(scheduled, newest);

            assertEquals(100, fired.getGoogleDrive().getMaxFiles());
            assertEquals(1_000L, fired.getGoogleDrive().getMaxQuotaUnitsPerDay());
            fired.validate();
        }

        @Test
        @DisplayName("a stale fire takes a lower file limit from the newest version, with or without a unit ceiling")
        void aStaleFireTakesALowerFileLimit() throws Exception {
            var scheduled = driveSource("folderA", "0 2 * * *");
            scheduled.getGoogleDrive().setMaxFiles(1_000);
            var newest = driveSource("folderA", "0 2 * * *");
            newest.getGoogleDrive().setMaxFiles(100);

            assertEquals(100, firedSource(scheduled, newest).getGoogleDrive().getMaxFiles());
        }

        private void newestVersionIs(RagConfiguration newest) throws Exception {
            var currentVersion = mock(IResourceStore.IResourceId.class);
            when(currentVersion.getVersion()).thenReturn(2);
            // doReturn: a test may have made either lookup throw before.
            doReturn(currentVersion).when(ragStore).getCurrentResourceId(KB_ID);
            doReturn(newest).when(ragStore).read(KB_ID, 2);
        }

        @Test
        @DisplayName("an old schedule left behind by a failed sync does not run a source the newest version disabled")
        void aNewerVersionThatDisabledTheSourceStopsTheFire() throws Exception {
            // The save committed version 2 and then failed to replace the schedule,
            // which still names version 1 with the source enabled.
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(source("0 2 * * *")));
            var disabled = source("0 2 * * *");
            disabled.setEnabled(false);
            newestVersionIs(knowledgeBase(disabled));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            verify(pipeline, never()).reserveRun(anyString(), any());
        }

        @Test
        @DisplayName("nor one whose cron the newest version cleared, nor one it removed")
        void aNewerVersionThatUnscheduledOrRemovedTheSourceStopsTheFire() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(source("0 2 * * *")));
            newestVersionIs(knowledgeBase(source(null)));

            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());

            newestVersionIs(knowledgeBase());
            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());
            verify(pipeline, never()).reserveRun(anyString(), any());
        }

        @Test
        @DisplayName("an old schedule whose source the newest version still runs on a cron fires as before")
        void aNewerVersionThatKeepsTheSourceScheduledLetsItRun() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(source("0 2 * * *")));
            newestVersionIs(knowledgeBase(source("0 4 * * *")));
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));

            assertEquals(IngestionReport.Outcome.STARTED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());
        }

        private IngestionSource driveSource(String folder, String cron) {
            var drive = new IngestionSource.GoogleDriveSource();
            drive.setConnection("drive-reader");
            drive.setSharedDriveId("0AbCdEfGhIjKlMnOp");
            drive.setFolderIds(List.of(folder));
            var source = new IngestionSource();
            source.setId(SOURCE_ID);
            source.setName("company drive");
            source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
            source.setGoogleDrive(drive);
            source.setCron(cron);
            return source;
        }

        @Test
        @DisplayName("an old schedule whose Drive size cap the newest version changed does not fire")
        void aChangedSizeCapStopsTheFire() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(driveSource("folderA", "0 2 * * *")));
            IngestionSource raised = driveSource("folderA", "0 2 * * *");
            raised.getGoogleDrive().setMaxFileBytes(1024L * 1024);
            newestVersionIs(knowledgeBase(raised));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            verify(pipeline, never()).reserveRun(anyString(), any());
        }

        private RagConfiguration mediaKnowledgeBase(boolean acknowledged) {
            var source = driveSource("folderA", "0 2 * * *");
            var settings = new IngestionSource.IngestionSettings();
            var media = new MediaSourceSettings();
            media.setEnabled(true);
            media.setAcknowledgeProviderProcessing(acknowledged);
            settings.setMedia(media);
            source.setSettings(settings);
            RagConfiguration config = knowledgeBase(source);
            var multimodal = new MultimodalSettings();
            multimodal.setEnabled(true);
            config.setMultimodal(multimodal);
            return config;
        }

        private IngestionPipeline.MediaPolicy wiredPolicy() {
            ArgumentCaptor<IngestionPipeline.MediaPolicy> policy = ArgumentCaptor.forClass(IngestionPipeline.MediaPolicy.class);
            verify(pipeline).useMediaPolicy(policy.capture());
            return policy.getValue();
        }

        @Test
        @DisplayName("the policy a run asks answers from the current version, not the one it was given")
        void mediaPolicyReadsTheCurrentVersion() throws Exception {
            var policy = wiredPolicy();

            newestVersionIs(mediaKnowledgeBase(true));
            assertEquals(Set.of(MediaModality.IMAGE), policy.current(KB_ID, SOURCE_ID).modalities());

            newestVersionIs(mediaKnowledgeBase(false));
            assertEquals(Set.of(), policy.current(KB_ID, SOURCE_ID).modalities());

            newestVersionIs(new RagConfiguration());
            assertEquals(IngestionPipeline.MediaPermit.NONE, policy.current(KB_ID, SOURCE_ID));

            when(ragStore.getCurrentResourceId(KB_ID)).thenThrow(new IllegalStateException("database down"));
            assertThrows(IllegalStateException.class, () -> policy.current(KB_ID, SOURCE_ID));
        }

        @Test
        @DisplayName("an upload against an older version admits only what the current one allows too")
        void admissibleMediaFollowsTheCurrentVersion() throws Exception {
            RagConfiguration selected = mediaKnowledgeBase(true);
            IngestionSource source = selected.findSource(SOURCE_ID);

            RagConfiguration stricter = mediaKnowledgeBase(true);
            stricter.findSource(SOURCE_ID).settings().getMedia().setMaxMediaBytes(1000L);
            newestVersionIs(stricter);
            var allowed = service.admissibleMedia(KB_ID, selected, source);
            assertEquals(Set.of(MediaModality.IMAGE), allowed.modalities());
            assertEquals(1000L, allowed.maxMediaBytes());

            newestVersionIs(mediaKnowledgeBase(false));
            assertEquals(Set.of(), service.admissibleMedia(KB_ID, selected, source).modalities());

            when(ragStore.getCurrentResourceId(KB_ID)).thenThrow(new IllegalStateException("database down"));
            assertEquals(Set.of(), service.admissibleMedia(KB_ID, selected, source).modalities());
        }

        @Test
        @DisplayName("an old schedule does not send images to a provider once the newest version withdrew media")
        void aNewerVersionThatWithdrewMediaStopsTheFire() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(mediaKnowledgeBase(true));
            newestVersionIs(mediaKnowledgeBase(false));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            verify(pipeline, never()).reserveRun(anyString(), any());

            newestVersionIs(mediaKnowledgeBase(true));
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));
            assertEquals(IngestionReport.Outcome.STARTED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());
        }

        private RagConfiguration mediaBase(boolean media, boolean paidTier, String captionModel) {
            IngestionSource source = driveSource("folderA", "0 2 * * *");
            var settings = new IngestionSource.IngestionSettings();
            var mediaSettings = new MediaSourceSettings();
            mediaSettings.setEnabled(media);
            mediaSettings.setAcknowledgeProviderProcessing(true);
            mediaSettings.setAcknowledgePaidTier(paidTier);
            settings.setMedia(mediaSettings);
            source.setSettings(settings);
            var companion = new MultimodalSettings.CompanionText();
            companion.setProvider("gemini");
            companion.setParameters(Map.of("modelName", captionModel));
            var multimodal = new MultimodalSettings();
            multimodal.setEnabled(true);
            multimodal.setCompanionText(companion);
            RagConfiguration base = knowledgeBase(source);
            base.setMultimodal(multimodal);
            return base;
        }

        @Test
        @DisplayName("an old schedule does not send images once the newest version withdrew media or changed its models")
        void aStaleMediaPermissionStopsTheFire() throws Exception {
            when(pipeline.requiresPaidTierAck()).thenReturn(true);
            when(ragStore.read(KB_ID, 1)).thenReturn(mediaBase(true, true, "caption-1"));

            for (RagConfiguration newest : List.of(mediaBase(false, true, "caption-1"), mediaBase(true, false, "caption-1"),
                    mediaBase(true, true, "caption-2"))) {
                newestVersionIs(newest);
                IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);
                assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            }
            RagConfiguration raised = mediaBase(true, true, "caption-1");
            raised.getSources().getFirst().settings().getMedia().setMaxMediaBytes(1_000_000L);
            newestVersionIs(raised);
            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome(),
                    "another size limit");

            when(ragStore.read(KB_ID, 1)).thenReturn(mediaBase(false, true, "caption-1"));
            newestVersionIs(mediaBase(true, true, "caption-1"));
            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome(),
                    "from before media was on, it would remove the indexed images");

            when(ragStore.read(KB_ID, 1)).thenReturn(mediaBase(true, false, "caption-1"));
            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome(),
                    "from before the acknowledgement the deployment requires, it would remove them too");
            verify(pipeline, never()).reserveRun(anyString(), any());

            when(ragStore.read(KB_ID, 1)).thenReturn(mediaBase(true, true, "caption-1"));
            newestVersionIs(mediaBase(true, true, "caption-1"));
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));
            assertEquals(IngestionReport.Outcome.STARTED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());
        }

        @Test
        @DisplayName("with the paid-tier acknowledgement required, withdrawing only that one stops the fire too")
        void aWithdrawnPaidTierAcknowledgementStopsTheFire() throws Exception {
            when(pipeline.requiresPaidTierAck()).thenReturn(true);
            RagConfiguration acknowledged = mediaKnowledgeBase(true);
            acknowledged.findSource(SOURCE_ID).settings().getMedia().setAcknowledgePaidTier(true);
            when(ragStore.read(KB_ID, 1)).thenReturn(acknowledged);
            newestVersionIs(mediaKnowledgeBase(true));

            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());
            verify(pipeline, never()).reserveRun(anyString(), any());
        }

        private IngestionSource sharePointSource(String site, Long maxFileBytes) {
            var library = new IngestionSource.Microsoft365FilesSource();
            library.setConnection("graph-app");
            library.setSite(site);
            library.setMaxFileBytes(maxFileBytes);
            var source = new IngestionSource();
            source.setId(SOURCE_ID);
            source.setName("policies");
            source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
            source.setMicrosoft365Files(library);
            source.setCron("0 2 * * *");
            return source;
        }

        @Test
        @DisplayName("an old SharePoint schedule does not fire once the newest version reads another library or another size cap")
        void aStaleSharePointScheduleStopsTheFire() throws Exception {
            String hr = "contoso.sharepoint.com:/sites/HR";
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(sharePointSource(hr, null)));

            newestVersionIs(knowledgeBase(sharePointSource("contoso.sharepoint.com:/sites/Legal", null)));
            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());

            newestVersionIs(knowledgeBase(sharePointSource(hr, 1024L * 1024)));
            assertEquals(IngestionReport.Outcome.SKIPPED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome(),
                    "under the old cap a run would delete the files the new cap indexed");
            verify(pipeline, never()).reserveRun(anyString(), any());
        }

        @Test
        @DisplayName("an old schedule that still lists a Drive folder the newest version moved off does not fire, a cron-only change does")
        void aStaleDriveScopeStopsTheFire() throws Exception {
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(driveSource("folderA", "0 2 * * *")));
            newestVersionIs(knowledgeBase(driveSource("folderB", "0 2 * * *")));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            verify(pipeline, never()).reserveRun(anyString(), any());

            newestVersionIs(knowledgeBase(driveSource("folderA", "0 4 * * *")));
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));
            assertEquals(IngestionReport.Outcome.STARTED, service.processScheduledFire(KB_ID, 1, SOURCE_ID).outcome());
        }

        @Test
        @DisplayName("an old website schedule does not fire for a source the newest version made a sitemap source")
        void aWebToSitemapSwitchStopsTheFire() throws Exception {
            // One family for what was ingested, but the crawl lists other pages than the
            // sitemaps: run as the old type, it would count the sitemap's pages missing.
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(source("0 2 * * *")));
            var sitemap = source("0 2 * * *");
            sitemap.setType(IngestionSource.TYPE_SITEMAP);
            var block = new IngestionSource.SitemapSource();
            block.setSitemapUrls(List.of("https://example.com/sitemap.xml"));
            sitemap.setSitemap(block);
            newestVersionIs(knowledgeBase(sitemap));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            verify(pipeline, never()).reserveRun(anyString(), any());
        }

        @Test
        @DisplayName("the crawl does not run on the scheduler's thread, which cancels a fire after its lease")
        void theFireReturnsWhileTheRunGoesOn() throws Exception {
            // The scheduler waits a lease (five minutes) for a fire and then
            // interrupts it; a crawl's default budget is ten. Run on that thread,
            // every sizeable scheduled crawl was interrupted mid-run and never
            // reconciled a deletion.
            var source = source("0 2 * * *");
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(source));
            var release = new CountDownLatch(1);
            var runThread = new AtomicReference<Thread>();
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any())).thenAnswer(invocation -> {
                runThread.set(Thread.currentThread());
                release.await(10, TimeUnit.SECONDS);
                return IngestionReport.skipped(SOURCE_ID, "stub");
            });

            try {
                IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

                assertEquals(IngestionReport.Outcome.STARTED, report.outcome());
                verify(pipeline, timeout(5_000)).run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any());
                assertNotEquals(Thread.currentThread(), runThread.get(), "the run needs a thread of its own");
            } finally {
                release.countDown();
            }
        }

        @Test
        @DisplayName("the fire's caller hears how the run it started ended")
        void theFireLearnsTheOutcome() throws Exception {
            var source = source("0 2 * * *");
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(source));
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.failed("r", SOURCE_ID, "site unreachable"));
            var outcome = new AtomicReference<IngestionReport>();
            var done = new CountDownLatch(1);

            service.processScheduledFire(KB_ID, 1, SOURCE_ID, report -> {
                outcome.set(report);
                done.countDown();
            });

            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(IngestionReport.Outcome.FAILED, outcome.get().outcome());
        }

        @Test
        @DisplayName("the fire's caller hears the outcome even when settling the source afterwards fails")
        void theOutcomeIsReportedWhenCleanUpThrows() throws Exception {
            // Settling a source that changed under its run touches the state store. A
            // failure there used to escape the worker before the report, so a failed
            // scheduled run left no FAILED entry in the fire log.
            var source = source("0 2 * * *");
            var renamed = knowledgeBase(source("0 2 * * *"));
            renamed.setName("renamed-while-running");
            var currentVersion = mock(IResourceStore.IResourceId.class);
            when(currentVersion.getVersion()).thenReturn(3);
            when(ragStore.read(KB_ID, 1)).thenReturn(knowledgeBase(source));
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(currentVersion);
            when(ragStore.read(KB_ID, 3)).thenReturn(renamed);
            // doThrow, not when(...): the setUp stub would run on when()'s own call.
            doThrow(new IngestionStateStoreException("database unwell", null))
                    .when(pipeline).claimForMaintenance(anyString(), any());
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any()))
                    .thenReturn(IngestionReport.failed("r", SOURCE_ID, "site unreachable"));
            var outcome = new AtomicReference<IngestionReport>();
            var done = new CountDownLatch(1);

            service.processScheduledFire(KB_ID, 1, SOURCE_ID, report -> {
                outcome.set(report);
                done.countDown();
            });

            assertTrue(done.await(5, TimeUnit.SECONDS), "the outcome must be reported");
            assertEquals(IngestionReport.Outcome.FAILED, outcome.get().outcome());
            verify(pipeline).claimForMaintenance(eq(KB_ID), any());
        }

        @Test
        @DisplayName("a shutdown closes the runs in flight instead of leaving them to be reaped")
        void shutdownClosesRunsInFlight() throws Exception {
            // A worker is a virtual thread that just stops with the JVM, leaving its
            // run RUNNING for its budget plus a quarter of an hour: 25 minutes of 409s
            // for "Run now" after every rolling restart.
            var source = source(null);
            String sourceKey = IngestionPipeline.stateKey(KB_ID, source);
            var release = new CountDownLatch(1);
            var running = new CountDownLatch(1);
            when(pipeline.run(anyString(), any(), any(), eq(Mode.INGEST), anyString(), any(), any())).thenAnswer(invocation -> {
                running.countDown();
                release.await(10, TimeUnit.SECONDS);
                return IngestionReport.skipped(SOURCE_ID, "stub");
            });

            try {
                String runId = service.runAsync(KB_ID, knowledgeBase(source), source).orElseThrow();
                assertTrue(running.await(5, TimeUnit.SECONDS));
                stateStore.reportProgress(new IIngestionStateStore.IngestionRun(runId, sourceKey,
                        IIngestionStateStore.IngestionRun.Status.RUNNING, null, null, 12, 5, 6, 1, 0, 30, 0.0, null, 0,
                        null, IIngestionStateStore.IngestionRun.Trigger.MANUAL));

                assertEquals(1, service.cancelInFlightRuns());

                assertTrue(stateStore.activeRun(sourceKey).isEmpty(), "the source is free again at once");
                var closed = stateStore.listRuns(sourceKey, 5).stream()
                        .filter(run -> run.runId().equals(runId)).findFirst().orElseThrow();
                assertEquals(IIngestionStateStore.IngestionRun.Status.CANCELLED, closed.status());
                // Closed with how far it got, not a row of zeroes.
                assertEquals(12, closed.documentsSeen());
                assertEquals(5, closed.documentsIngested());
                assertEquals("CANCELLED", closed.stopReason());
                assertEquals(IIngestionStateStore.IngestionRun.Trigger.MANUAL, closed.trigger());
            } finally {
                release.countDown();
            }
        }

        @Test
        @DisplayName("a fire while a run holds the source is reported as already running, not started")
        void aFireWhileRunningIsAlreadyRunning() throws Exception {
            var source = source("0 2 * * *");
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(source));
            stateStore.startRun(IngestionPipeline.stateKey(KB_ID, source));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.ALREADY_RUNNING, report.outcome());
            verify(pipeline, never()).run(anyString(), any(), any(), any(), anyString(), any(), any());
        }

        @Test
        @DisplayName("a source deleted while its schedule was in flight fails the fire loudly")
        void missingSourceFailsTheFire() throws Exception {
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(source("0 2 * * *")));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, "gone");

            assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
            assertTrue(report.message().contains("gone"), report.message());
        }

        @Test
        @DisplayName("a deleted knowledge base fails the fire rather than throwing into the scheduler")
        void missingKnowledgeBaseFailsTheFire() throws Exception {
            when(ragStore.read(eq(KB_ID), anyInt()))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            IngestionReport report = service.processScheduledFire(KB_ID, 1, SOURCE_ID);

            assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        }
    }

    @Nested
    @DisplayName("manual runs")
    class ManualRuns {

        @Test
        @DisplayName("refuses a run while one is already in flight")
        void refusesConcurrentRun() {
            var source = source(null);
            stateStore.startRun(IngestionPipeline.stateKey(KB_ID, source));

            assertTrue(service.runAsync(KB_ID, knowledgeBase(source), source).isEmpty(),
                    "five clicks on 'run now' must not become five crawls");
        }

        @Test
        @DisplayName("the run is claimed before the worker starts, and its id is returned")
        void reservesBeforeStartingTheWorker() {
            // The claim used to happen inside the worker, so two requests arriving
            // together were both told "started" and one of them crawled nothing.
            var source = source(null);
            String sourceKey = IngestionPipeline.stateKey(KB_ID, source);

            var runId = service.runAsync(KB_ID, knowledgeBase(source), source);

            assertTrue(runId.isPresent());
            var active = stateStore.activeRun(sourceKey);
            assertTrue(active.isPresent(), "the run must be claimed by the time the caller is answered");
            assertEquals(runId.get(), active.get().runId(), "the caller gets the run id, not the source key");
            assertTrue(service.runAsync(KB_ID, knowledgeBase(source), source).isEmpty(),
                    "a second request must be refused by the reservation, not by a later claim");
        }

        @Test
        @DisplayName("a preview delegates to the pipeline in preview mode")
        void previewUsesPreviewMode() {
            var source = source(null);
            when(pipeline.run(anyString(), any(), any(), eq(Mode.PREVIEW)))
                    .thenReturn(IngestionReport.skipped(SOURCE_ID, "stub"));

            service.preview(KB_ID, knowledgeBase(source), source);

            verify(pipeline).run(eq(KB_ID), any(), any(), eq(Mode.PREVIEW));
        }

        @Test
        @DisplayName("purging forgets only this source's state")
        void purgeIsScopedToTheSource() {
            var source = source(null);
            String key = IngestionPipeline.stateKey(KB_ID, source);
            String otherKey = IngestionPipeline.stateKey("other-kb", source);
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, "doc", "hash", null, null, runId);
            String otherRunId = stateStore.startRun(otherKey).orElseThrow();
            stateStore.recordIngested(otherKey, "doc", "hash", null, null, otherRunId);

            stateStore.finishRun(new IIngestionStateStore.IngestionRun(runId, key,
                    IIngestionStateStore.IngestionRun.Status.COMPLETED, null, Instant.now(),
                    0, 0, 0, 0, 0, 0, 0.0, null));

            assertTrue(service.purge(KB_ID, source));

            assertTrue(stateStore.lookup(key, "doc").isEmpty());
            assertTrue(stateStore.lookup(otherKey, "doc").isPresent(), "another knowledge base must be untouched");
            assertTrue(stateStore.activeRun(key).isEmpty(), "the purge's own claim goes with the state");
        }

        @Test
        @DisplayName("a purge is refused while a run holds the source, and purges nothing")
        void purgeIsRefusedWhileARunHoldsTheSource() {
            // Decided under the run claim. A check made first let a run start in
            // between; the purge then deleted its RUNNING row — the one thing stopping
            // a second crawl — and the worker wrote its state back over the purge.
            var source = source(null);
            String key = IngestionPipeline.stateKey(KB_ID, source);
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, "doc", "hash", null, null, runId);

            assertFalse(service.purge(KB_ID, source));

            assertTrue(stateStore.lookup(key, "doc").isPresent());
            assertEquals(runId, stateStore.activeRun(key).orElseThrow().runId(), "the run keeps its claim");
        }

        @Test
        @DisplayName("a rename clears the state even while a run is in flight, and stops that run")
        void renameClearsStateUnderARun() {
            var source = source(null);
            String key = IngestionPipeline.stateKey(KB_ID, source);
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, "doc", "hash", null, null, runId);

            service.forgetStateAfterRename(KB_ID, source);

            assertTrue(stateStore.lookup(key, "doc").isEmpty());
            assertTrue(stateStore.activeRun(key).isEmpty(),
                    "the running row goes too, which is what tells the run to stop");
        }

        @Test
        @DisplayName("run history is read for this source's key")
        void listsRunsForTheSource() {
            var source = source(null);
            String key = IngestionPipeline.stateKey(KB_ID, source);
            stateStore.startRun(key);

            assertEquals(1, service.listRuns(KB_ID, source, 10).size());
        }
    }

    @Nested
    @DisplayName("a source that stops owning its documents")
    class RemovedSources {

        private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

        private IngestionSource uploadSource(String id) {
            var source = new IngestionSource();
            source.setId(id);
            source.setName("handbooks");
            source.setType(IngestionSource.TYPE_UPLOAD);
            return source;
        }

        private RagConfiguration knowledgeBase(IngestionSource... sources) {
            var config = new RagConfiguration();
            config.setName("product-docs");
            config.setSources(List.of(sources));
            return config;
        }

        private String keyOf(IngestionSource source) {
            return IngestionPipeline.stateKey(KB_ID, source);
        }

        @Test
        @DisplayName("the grant of an update's removal is asked for the store parameters the caller was judged by")
        void theGrantIsAskedForTheJudgedParameters() {
            var judged = new IngestionPipeline.PinnedDestination("dest:judged", Map.of("password", "${vault:db-pass}"));
            RagConfiguration before = knowledgeBase(crawlSource("src-web"));

            service.requireRemovalAuthorized(before, before, judged);
            verify(pipeline, never()).requireCanForget(any(), any());

            service.requireRemovalAuthorized(before, knowledgeBase(), judged);
            verify(pipeline).requireCanForget(before, judged);
            verify(pipeline, never()).requireCanForget(any());
        }

        @Test
        @DisplayName("removing it takes its files AND what the knowledge base learned from them")
        void removingASourceTakesBoth() {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            var before = knowledgeBase(source);

            service.discardRemovedSources(KB_ID, before, knowledgeBase(), List.of());

            // Deleting the files and leaving the vectors is the worst of the three
            // outcomes: agents keep citing a document the operator believes is gone,
            // and no endpoint can list or delete it, because the source it belonged
            // to is no longer in the configuration.
            verify(pipeline).forgetSource(eq(KB_ID), any(), argThat(s -> "src-files".equals(s.getId())));
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
        }

        @Test
        @DisplayName("a file accepted while the vectors are being removed is the re-added source's and is kept; the ones listed before go (#1179)")
        void anUploadAcceptedDuringTheRemovalIsKept() {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            // Another update re-adds the source while the vectors come out, and an
            // upload is accepted for it.
            when(pipeline.forgetSource(eq(KB_ID), any(), any())).thenAnswer(_ -> {
                fileStore.store(keyOf(source), "new.pdf", "application/pdf", "y".getBytes(UTF_8));
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            var left = fileStore.list(keyOf(source));
            assertEquals(1, left.size(), left.toString());
            assertEquals("new.pdf", left.getFirst().fileName());
        }

        @Test
        @DisplayName("a cleanup the vault grant refuses keeps the files, since the chunks they produced are still there (#1179)")
        void refusedCleanupKeepsTheFiles() {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            // The check before the save passed; the cleanup's own store lookup refuses.
            when(pipeline.forgetSource(eq(KB_ID), any(), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"));

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            assertEquals(1, fileStore.list(keyOf(source)).size(), "deleting them would strand chunks nothing lists");
        }

        /**
         * The knowledge base as the store holds it now — what a retry reads under its
         * claim.
         */
        private void currentIs(RagConfiguration current) throws Exception {
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(9));
            when(ragStore.read(KB_ID, 9)).thenReturn(current);
        }

        private void currentIsGone() throws Exception {
            when(ragStore.getCurrentResourceId(KB_ID)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        }

        private void refusedOnce() {
            when(pipeline.forgetSource(eq(KB_ID), any(), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"));
        }

        private IIngestionStateStore.PendingCleanup owed() {
            List<IIngestionStateStore.PendingCleanup> owed = stateStore.pendingCleanups(KB_ID);
            assertEquals(1, owed.size(), owed.toString());
            return owed.get(0);
        }

        @Test
        @DisplayName("a refused cleanup is owed where the refused attempt addressed, not where a variable points by the time it is recorded (#1179)")
        void refusedCleanupIsOwedAtTheAddressedDestination() {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            // The refused attempt addressed store A; the variable now expands to B.
            when(pipeline.destinationOf(anyString(), any())).thenReturn("dest:B");
            when(pipeline.forgetSource(eq(KB_ID), any(), any()))
                    .thenThrow(new IngestionPipeline.ForgetRefusedException(
                            new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"),
                            "dest:A"));

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            assertEquals("dest:A", owed().destination());
        }

        @Test
        @DisplayName("a vector store that failed removing a crawl source owes the removal, though no file is owed")
        void aFailedVectorRemovalWithNoFilesIsStillOwed() throws Exception {
            var crawl = crawlSource("src-web");
            when(pipeline.forgetSource(eq(KB_ID), any(), any()))
                    .thenThrow(new IngestionPipeline.VectorRemovalFailedException("store timed out", "dest:A"));
            // The failed attempt addressed store A; the variable now expands to B.
            when(pipeline.destinationOf(anyString(), any())).thenReturn("dest:B");

            service.discardRemovedSources(KB_ID, knowledgeBase(crawl), knowledgeBase(), List.of());

            var record = owed();
            assertFalse(record.vectorsRemoved(), "the vectors are still owed");
            assertEquals("dest:A", record.destination(), "owed where the failed removal addressed, not where a variable points now");
        }

        @Test
        @DisplayName("a store that cannot delete at all owes nothing: its false is final")
        void anUnsupportedStoreOwesNothing() throws Exception {
            var crawl = crawlSource("src-web");
            when(pipeline.forgetSource(eq(KB_ID), any(), any())).thenReturn(false);

            service.discardRemovedSources(KB_ID, knowledgeBase(crawl), knowledgeBase(), List.of());

            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a refused cleanup is recorded and retried on the next update, once the grant allows (#1179)")
        void refusedCleanupIsRetriedOnTheNextUpdate() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            assertEquals(1, stateStore.pendingCleanups(KB_ID).size(), "the saved configuration no longer lists the source");

            // A later update that removes nothing: the configuration it reads as
            // "previous" does not list the source either, so only the record asks again.
            currentIs(knowledgeBase());
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, times(1)).forgetSource(anyString(), any(), any());
            verify(pipeline).removeSourceVectors(eq(KB_ID),
                    argThat(kb -> kb != null && "product-docs".equals(kb.getName())), any(),
                    argThat(s -> "src-files".equals(s.getId()) && s.isUpload()));
            assertTrue(fileStore.list(keyOf(source)).isEmpty(), "the files go once their chunks have");
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("the record keeps only what the removal needs, not the knowledge base's other credentials (#1179)")
        void theRecordIsMinimal() {
            var source = crawlSource("src-web");
            source.getWeb().setStartUrl("https://intranet.example.com/private");
            var other = crawlSource("src-other");
            var before = knowledgeBase(source, other);
            before.setEmbeddingProvider("openai");
            before.setEmbeddingParameters(Map.of("apiKey", "sk-literal-embedding-key"));
            before.setStoreType("qdrant");
            before.setStoreParameters(Map.of("host", "qdrant.internal", "apiKey", "${vault:store-key}"));
            refusedOnce();

            service.discardRemovedSources(KB_ID, before, knowledgeBase(other), List.of());

            var cleanup = owed();
            assertFalse(cleanup.knowledgeBase().contains("sk-literal-embedding-key"), cleanup.knowledgeBase());
            assertFalse(cleanup.knowledgeBase().contains("src-other"), "other sources are not the removal's business");
            assertTrue(cleanup.knowledgeBase().contains("qdrant.internal"), "where the vectors are is kept");
            assertTrue(cleanup.knowledgeBase().contains("${vault:store-key}"), "the store's own key reference is kept");
            assertFalse(cleanup.source().contains("intranet.example.com"), cleanup.source());
            assertTrue(cleanup.source().contains("src-web"));
        }

        @Test
        @DisplayName("a retry the grant still refuses keeps the record and the files, and notes the attempt")
        void stillRefusedRetryStaysOwed() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"));
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline).removeSourceVectors(eq(KB_ID), any(), any(), any());
            assertEquals(1, owed().attempts());
            assertNotNull(owed().lastAttemptAt());
            assertFalse(owed().vectorsRemoved());
            assertEquals(1, fileStore.list(keyOf(source)).size());
        }

        @Test
        @DisplayName("a retry that does not confirm the removal keeps the record")
        void unconfirmedRetryStaysOwed() throws Exception {
            var crawl = crawlSource("src-web");
            refusedOnce();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(false);
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(crawl), knowledgeBase(), List.of());
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertEquals(1, owed().attempts());
        }

        @Test
        @DisplayName("a source added back under the same id, kind and location drops the owed removal without taking its documents")
        void reAddedSourceDropsTheOwedRemoval() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            // Same id, same kind: it owns the same state key, and the removal would take
            // what it holds now.
            currentIs(knowledgeBase(uploadSource("src-files")));
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(uploadSource("src-files")), List.of());

            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertEquals(1, fileStore.list(keyOf(source)).size());
        }

        @Test
        @DisplayName("ownership is decided against the knowledge base read under the source's claim, not the caller's snapshot (#1179)")
        void ownershipIsReadUnderTheClaim() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            // The caller's configuration does not list the source; an authorized edit
            // has re-added it since. The store says so.
            currentIs(knowledgeBase(uploadSource("src-files")));
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            var order = inOrder(pipeline, ragStore);
            order.verify(pipeline).claimForMaintenance(eq(KB_ID), any());
            order.verify(ragStore).getCurrentResourceId(KB_ID);
            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertEquals(1, fileStore.list(keyOf(source)).size(), "the re-added source's files stay");
        }

        @Test
        @DisplayName("a run holding the source keeps the removal owed rather than deleting under it")
        void aRunHoldingTheSourceDefersTheRetry() throws Exception {
            var source = uploadSource("src-files");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            stateStore.startRun(keyOf(source)).orElseThrow();
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertEquals(1, owed().attempts());
        }

        @Test
        @DisplayName("a file uploaded after the retry read the configuration is not deleted with the removed source's files")
        void aLaterUploadIsNotDeleted() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "old.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            // Read with the source absent — and right after, the source is re-added and a
            // file uploaded to it.
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(9));
            when(ragStore.read(KB_ID, 9)).thenAnswer(invocation -> {
                fileStore.store(keyOf(source), "new.pdf", "application/pdf", "y".getBytes(UTF_8));
                return knowledgeBase();
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertEquals(List.of("new.pdf"), fileStore.list(keyOf(source)).stream().map(f -> f.fileName()).toList());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("files that could not be deleted keep the removal owed, and the retry does not ask for the vectors again")
        void filesAreAcknowledgedApartFromVectors() throws Exception {
            var source = uploadSource("src-files");
            fileStore = new InMemoryIngestedFileStore() {
                boolean broken = true;

                @Override
                public synchronized boolean deleteVersion(String sourceKey, StoredFile listed) {
                    if (broken) {
                        broken = false;
                        throw new IllegalStateException("file store unwell");
                    }
                    return super.deleteVersion(sourceKey, listed);
                }
            };
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());
            assertTrue(owed().vectorsRemoved(), "the vectors are acknowledged on their own");
            assertEquals(1, fileStore.list(keyOf(source)).size());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, times(1)).removeSourceVectors(anyString(), any(), any(), any());
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a file listing that fails while the vectors' removal is unconfirmed still records the removal, vectors owed")
        void aFailedListingWithUnconfirmedVectorsRecordsTheRemoval() throws Exception {
            var source = uploadSource("src-files");
            fileStore = new InMemoryIngestedFileStore() {
                @Override
                public synchronized List<StoredFile> list(String sourceKey) {
                    throw new IllegalStateException("file store unwell");
                }
            };
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            when(pipeline.forgetSource(eq(KB_ID), any(), any())).thenReturn(false);

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            assertEquals(1, stateStore.pendingCleanups(KB_ID).size(), "nothing would ever retry the files otherwise");
            assertFalse(owed().vectorsRemoved(), "an unconfirmed removal is never recorded as done");
        }

        @Test
        @DisplayName("a file listing that fails does not hold back the vectors' removal; the files stay owed on their own (#1179)")
        void aFailedFileListingDoesNotBlockTheVectors() throws Exception {
            var source = uploadSource("src-files");
            var failing = new AtomicBoolean(false);
            fileStore = new InMemoryIngestedFileStore() {
                @Override
                public synchronized List<StoredFile> list(String sourceKey) {
                    if (failing.get()) {
                        failing.set(false);
                        throw new IllegalStateException("file store unwell");
                    }
                    return super.list(sourceKey);
                }
            };
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            failing.set(true);

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, times(1)).removeSourceVectors(anyString(), any(), any(), any());
            assertTrue(owed().vectorsRemoved(), "the vectors are acknowledged though the files could not be listed");
            assertEquals(1, fileStore.list(keyOf(source)).size(), "the files wait for a retry that can list them");

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertTrue(fileStore.list(keyOf(source)).isEmpty());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a source handed back after its vectors went loses its stale state, so its runs embed again")
        void aHandoffAfterTheVectorsWentForgetsTheState() throws Exception {
            var source = uploadSource("src-files");
            fileStore = new InMemoryIngestedFileStore() {
                @Override
                public synchronized boolean deleteVersion(String sourceKey, StoredFile listed) {
                    throw new IllegalStateException("file store unwell");
                }
            };
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            var stored = fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            String runId = stateStore.startRun(keyOf(source)).orElseThrow();
            stateStore.recordIngested(keyOf(source), stored.fileId(), "hash", null, null, runId);
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(runId, keyOf(source), IIngestionStateStore.IngestionRun.Status.COMPLETED,
                    null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));
            refusedOnce();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());
            assertTrue(owed().vectorsRemoved());

            // Re-added under the same id, kind and location: handed over.
            currentIs(knowledgeBase(uploadSource("src-files")));
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(uploadSource("src-files")), List.of());

            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertTrue(stateStore.lookup(keyOf(source), stored.fileId()).isEmpty(),
                    "its state vouched for vectors that are gone, and would have read 'unchanged' over an empty store");
        }

        @Test
        @DisplayName("a removal the grant still refuses takes no claim on the removed source")
        void aStillRefusedRemovalTakesNoClaim() throws Exception {
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(crawlSource("src-web")), knowledgeBase(), List.of());
            doThrow(new SecretResolver.SecretNotGrantedException("refused")).when(pipeline).requireCanForget(any(), any());
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, never()).claimForMaintenance(anyString(), any());
            assertEquals(1, owed().attempts());
        }

        @Test
        @DisplayName("files a removal could not delete are recorded, though the vectors went")
        void undeletedFilesOfASettledRemovalAreRecorded() throws Exception {
            var source = uploadSource("src-files");
            fileStore = new FailsOnceOnDeleteVersion();
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            doReturn(true).when(pipeline).forgetSource(eq(KB_ID), any(), any());

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            assertTrue(owed().vectorsRemoved());

            currentIs(knowledgeBase());
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a source re-added at another vector location has only the old location's vectors removed (#1179)")
        void reAddedElsewhereRemovesOnlyTheOldLocation() throws Exception {
            when(pipeline.destinationOf(anyString(), any()))
                    .thenAnswer(invocation -> "dest:" + ((RagConfiguration) invocation.getArgument(1)).getName());
            // Each destination with a binding of its own, as an expansion of its
            // parameters.
            doAnswer(invocation -> {
                RagConfiguration kb = invocation.getArgument(1);
                return new IngestionPipeline.PinnedDestination("dest:" + kb.getName(), Map.of("collectionName", kb.getName()));
            }).when(pipeline).pinDestination(anyString(), any());
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            ranAt(keyOf(source), "handbook.pdf", "gen-a", "dest:product-docs");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            assertEquals("dest:product-docs", owed().destination());
            assertEquals("gen-a", owed().stateGeneration());

            // Renamed in the name layout — the vectors now live elsewhere — and the source
            // added back under its id, and run there: a new generation of state.
            var moved = knowledgeBase(uploadSource("src-files"));
            moved.setName("product-docs-2024");
            currentIs(moved);
            ranAt(keyOf(source), "handbook-2.pdf", "gen-b", "dest:product-docs-2024");
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            service.discardRemovedSources(KB_ID, knowledgeBase(), moved, List.of());

            verify(pipeline).removeSourceVectors(eq(KB_ID), argThat(kb -> "product-docs".equals(kb.getName())),
                    argThat(pinned -> "dest:product-docs".equals(pinned.destination())
                            && "product-docs".equals(pinned.binding().get("collectionName"))),
                    any());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty(), "settled: the old location is empty");
            assertEquals(1, fileStore.list(keyOf(source)).size(), "the re-added source's files are its own");
            assertTrue(stateStore.lookup(keyOf(source), "handbook-2.pdf").isPresent(), "and so is its state");
            assertEquals("gen-b", stateStore.stateGeneration(keyOf(source)).orElseThrow().generation());
        }

        /**
         * A completed run of the source, as the pipeline leaves it: a document recorded
         * and the generation of the state it wrote.
         */
        private void ranAt(String key, String documentId, String generation, String destination) {
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, documentId, "hash-" + documentId, null, null, runId);
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(runId, key, IIngestionStateStore.IngestionRun.Status.COMPLETED,
                    null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));
            stateStore.recordStateGeneration(key, new IIngestionStateStore.StateGeneration(generation, destination));
        }

        @Test
        @DisplayName("a source re-added elsewhere that has not run yet loses the old location's state with its vectors (#1179)")
        void reAddedElsewhereBeforeItsFirstRunLosesTheOldState() throws Exception {
            when(pipeline.destinationOf(anyString(), any()))
                    .thenAnswer(invocation -> "dest:" + ((RagConfiguration) invocation.getArgument(1)).getName());
            var source = crawlSource("src-web");
            ranAt(keyOf(source), "https://example.com/a", "gen-a", "dest:product-docs");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            var moved = knowledgeBase(crawlSource("src-web"));
            moved.setName("product-docs-2024");
            currentIs(moved);
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            service.discardRemovedSources(KB_ID, knowledgeBase(), moved, List.of());

            assertTrue(stateStore.lookup(keyOf(source), "https://example.com/a").isEmpty(),
                    "it vouched for vectors at the old location, which are gone");
            assertTrue(stateStore.stateGeneration(keyOf(source)).isEmpty());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a retry decides from the record read under the claim: vectors another retry removed are not removed again (#1179)")
        void aRetryRereadsTheRecordUnderTheClaim() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            ranAt(keyOf(source), "handbook.pdf", "gen-a", "dest:default");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            // Between this retry's listing and its claim, another retry removed the
            // vectors, purged their state and acknowledged it — and a re-added source
            // ran and wrote state of its own.
            doAnswer(invocation -> {
                String key = IngestionPipeline.stateKey(invocation.getArgument(0), invocation.getArgument(1));
                var listed = owed();
                if (!listed.vectorsRemoved()) {
                    stateStore.purgeSource(key);
                    stateStore.markPendingCleanupVectorsRemoved(listed);
                    ranAt(key, "handbook-new.pdf", "gen-b", "dest:default");
                }
                return stateStore.startRun(key);
            }).when(pipeline).claimForMaintenance(anyString(), any());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertTrue(stateStore.lookup(keyOf(source), "handbook-new.pdf").isPresent(), "a later run's state is not purged");
            assertEquals("gen-b", stateStore.stateGeneration(keyOf(source)).orElseThrow().generation());
            assertTrue(fileStore.list(keyOf(source)).isEmpty(), "the files it owed are deleted");
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a removal that outlives its claim purges nothing of the run that replaced it, and stays owed (#1179)")
        void aRemovalThatLostItsClaimPurgesNothing() throws Exception {
            var source = crawlSource("src-web");
            ranAt(keyOf(source), "https://example.com/old", "gen-a", "dest:product-docs");
            refusedOnce();
            when(pipeline.destinationOf(anyString(), any()))
                    .thenAnswer(invocation -> "dest:" + ((RagConfiguration) invocation.getArgument(1)).getName());
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            var moved = knowledgeBase(crawlSource("src-web"));
            moved.setName("product-docs-2024");
            currentIs(moved);
            // The removal takes longer than the claim's lease: the claim is reaped, and a
            // run of the re-added source at the new location claims the source and
            // finishes before the retry gets on.
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                String key = keyOf(source);
                stateStore.reapStaleRuns(key, Instant.now().plusSeconds(60));
                stateStore.invalidateContent(key);
                ranAt(key, "https://example.com/new", "gen-b", "dest:product-docs-2024");
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), moved, List.of());

            assertTrue(stateStore.lookup(keyOf(source), "https://example.com/new").isPresent(), "the replacement's tracking stays");
            assertEquals("gen-b", stateStore.stateGeneration(keyOf(source)).orElseThrow().generation());
            assertEquals(2, stateStore.listRuns(keyOf(source), 10).stream()
                    .filter(run -> run.status() == IIngestionStateStore.IngestionRun.Status.COMPLETED).count(),
                    "the run history stays too");
            assertFalse(owed().vectorsRemoved(), "acknowledged only by a retry that still held its claim");
            assertEquals(1, owed().attempts());
        }

        @Test
        @DisplayName("a removal that outlives its claim makes the old generation's state embed again (#1179)")
        void aLostClaimInvalidatesTheStateThatVouchedForTheVectors() throws Exception {
            var source = crawlSource("src-web");
            ranAt(keyOf(source), "https://example.com/a", "gen-a", "dest:default");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                stateStore.reapStaleRuns(keyOf(source), Instant.now().plusSeconds(60));
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertNull(stateStore.lookup(keyOf(source), "https://example.com/a").orElseThrow().contentHash(),
                    "its vectors were just removed; it must not read as unchanged");
            assertFalse(owed().vectorsRemoved());
        }

        @Test
        @DisplayName("a record of files only purges nothing, even when a source of the same id has run since (#1179)")
        void aFilesOnlyRecordKeepsTheStateOfALaterRun() throws Exception {
            var source = uploadSource("src-files");
            fileStore = new FailsOnceOnDeleteVersion();
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            when(pipeline.forgetSource(eq(KB_ID), any(), any())).thenReturn(true);
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            assertTrue(owed().vectorsRemoved());
            assertNull(owed().stateGeneration(), "the removal that took the vectors took their state");

            // Re-added as an upload source and run before the retry.
            currentIs(knowledgeBase(uploadSource("src-files")));
            ranAt(keyOf(source), "handbook.pdf", "gen-new", "dest:default");
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(uploadSource("src-files")), List.of());

            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertEquals("hash-handbook.pdf", stateStore.lookup(keyOf(source), "handbook.pdf").orElseThrow().contentHash(),
                    "the later run's tracking of the vectors it wrote stays");
            assertEquals(1, fileStore.list(keyOf(source)).size(), "and the files are the re-added source's");
        }

        @Test
        @DisplayName("a record of files only reaches the file store when its store parameters no longer resolve (#1179)")
        void aFilesOnlyRecordNeedsNoDestination() throws Exception {
            var source = uploadSource("src-files");
            fileStore = new FailsOnceOnDeleteVersion();
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            when(pipeline.forgetSource(eq(KB_ID), any(), any())).thenReturn(true);
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            assertTrue(owed().vectorsRemoved(), "the files are owed, so the retry has something to do");
            // The global variable its store parameters use was deleted, or repointed.
            doThrow(new IllegalStateException("${vars:store-host} is not defined")).when(pipeline).pinDestination(anyString(), any());
            doThrow(new IllegalStateException("${vars:store-host} is not defined")).when(pipeline).destinationOf(anyString(), any());
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertTrue(fileStore.list(keyOf(source)).isEmpty());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("a source re-added at a destination that may or may not be the recorded one holds the removal (#1179)")
        void anAmbiguousDestinationHoldsTheRemoval() throws Exception {
            // The recorded table was "public.docs"; the re-added configuration says "docs".
            when(pipeline.destinationOf(anyString(), any())).thenAnswer(invocation -> "product-docs"
                    .equals(((RagConfiguration) invocation.getArgument(1)).getName()) ? "sha256:named:table:q" : "sha256:bare:table:u");
            var source = crawlSource("src-web");
            ranAt(keyOf(source), "https://example.com/a", "gen-a", "sha256:named:table:q");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            var readded = knowledgeBase(crawlSource("src-web"));
            readded.setName("product-docs-bare");
            currentIs(readded);
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            service.discardRemovedSources(KB_ID, knowledgeBase(), readded, List.of());

            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertEquals(1, owed().attempts());
            assertTrue(stateStore.lookup(keyOf(source), "https://example.com/a").isPresent());
        }

        @Test
        @DisplayName("a refused removal records no state generation written at another destination (#1179)")
        void aGenerationOfAnotherDestinationIsNotRecorded() throws Exception {
            when(pipeline.destinationOf(anyString(), any()))
                    .thenAnswer(invocation -> "dest:" + ((RagConfiguration) invocation.getArgument(1)).getName());
            var source = crawlSource("src-web");
            // A run at another destination completed between the save and this record.
            ranAt(keyOf(source), "https://example.com/b", "gen-b", "dest:product-docs-2024");
            refusedOnce();

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            assertEquals("dest:product-docs", owed().destination());
            assertNull(owed().stateGeneration(), "gen-b vouches for vectors elsewhere; a purge of this record must never match it");
        }

        @Test
        @DisplayName("while a removal at the old location keeps failing, a source running at the new one does not forget its content")
        void aFailingRemovalElsewhereForgetsNothingHere() throws Exception {
            when(pipeline.destinationOf(anyString(), any()))
                    .thenAnswer(invocation -> "dest:" + ((RagConfiguration) invocation.getArgument(1)).getName());
            var source = crawlSource("src-web");
            ranAt(keyOf(source), "https://example.com/b", "gen-b", "dest:product-docs-2024");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            assertNull(owed().stateGeneration());
            var moved = knowledgeBase(crawlSource("src-web"));
            moved.setName("product-docs-2024");
            currentIs(moved);
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(false);

            service.discardRemovedSources(KB_ID, knowledgeBase(), moved, List.of());

            verify(pipeline).removeSourceVectors(eq(KB_ID), any(), any(), any());
            assertEquals(1, owed().attempts());
            assertEquals("hash-https://example.com/b",
                    stateStore.lookup(keyOf(source), "https://example.com/b").orElseThrow().contentHash());
        }

        @Test
        @DisplayName("a files-only record from before ids forgets the content once, however often its files fail")
        void aFilesOnlyRecordWithoutAnIdForgetsOnce() throws Exception {
            fileStore = new FailsOnceOnDeleteVersion();
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            var upload = uploadSource("src-1");
            var crawl = crawlSource("src-1");
            fileStore.store(keyOf(upload), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            stateStore.recordPendingCleanup(new IIngestionStateStore.PendingCleanup(keyOf(upload) + "@dest:default", KB_ID,
                    JSON.serialize(knowledgeBase()), JSON.serialize(upload), Instant.now(), "dest:default", 0, null, true));
            currentIs(knowledgeBase(crawl));
            ranAt(keyOf(crawl), "https://example.com/a", "gen-a", "dest:default");

            service.retryAllPendingCleanups();
            assertEquals(1, owed().attempts(), "the file could not be deleted");
            assertNull(stateStore.lookup(keyOf(crawl), "https://example.com/a").orElseThrow().contentHash());

            ranAt(keyOf(crawl), "https://example.com/a", "gen-a", "dest:default");
            service.retryAllPendingCleanups();
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertEquals("hash-https://example.com/a",
                    stateStore.lookup(keyOf(crawl), "https://example.com/a").orElseThrow().contentHash());
        }

        @Test
        @DisplayName("a retry pinned elsewhere after another retry pinned the record removes nothing there (#1179)")
        void aRecordPinnedByAnotherRetryIsNotRemovedHere() throws Exception {
            var source = crawlSource("src-web");
            // Written before records were pinned: no destination.
            stateStore.recordPendingCleanup(new IIngestionStateStore.PendingCleanup(keyOf(source) + "@legacy", KB_ID,
                    JSON.serialize(RagSourceIngestionService.deletionTarget(knowledgeBase())),
                    JSON.serialize(RagSourceIngestionService.sourceIdentity(source)), Instant.now(), null, 0, null, false,
                    UUID.randomUUID().toString(), null));
            currentIs(knowledgeBase());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            // This retry resolves to B; another one that listed the record before it pins
            // it to A while this one waits for the claim.
            when(pipeline.destinationOf(anyString(), any())).thenReturn("dest:B");
            doAnswer(invocation -> {
                var listed = owed();
                stateStore.notePendingCleanupAttempt(listed.rewritten(listed.knowledgeBase(), listed.source(), "dest:A"), Instant.now());
                return stateStore.startRun(IngestionPipeline.stateKey(invocation.getArgument(0), invocation.getArgument(1)));
            }).when(pipeline).claimForMaintenance(anyString(), any());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertEquals("dest:A", owed().destination(), "still owed where the other retry pinned it");
            assertFalse(owed().vectorsRemoved());
        }

        @Test
        @DisplayName("a generation lookup that fails still records the owed removal, without a generation to purge")
        void aFailedGenerationLookupStillRecordsTheDebt() throws Exception {
            stateStore = new InMemoryIngestionStateStore() {
                @Override
                public synchronized Optional<StateGeneration> stateGeneration(String sourceId) {
                    throw new IngestionStateStoreException("state store unwell", new IllegalStateException());
                }
            };
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            var source = crawlSource("src-web");
            refusedOnce();

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            assertFalse(owed().vectorsRemoved(), "the vectors are still owed");
            assertNull(owed().stateGeneration(), "no purge is authorized for state that could not be read");
        }

        @Test
        @DisplayName("a generation read that failed once: the retry forgets the source's content before it deletes the vectors")
        void aRecordWithoutAGenerationInvalidatesBeforeTheDelete() throws Exception {
            var failNext = new AtomicBoolean(true);
            stateStore = new InMemoryIngestionStateStore() {
                @Override
                public synchronized Optional<StateGeneration> stateGeneration(String sourceId) {
                    if (failNext.compareAndSet(true, false)) {
                        throw new IngestionStateStoreException("state store unwell", new IllegalStateException());
                    }
                    return super.stateGeneration(sourceId);
                }
            };
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            var source = crawlSource("src-web");
            ranAt(keyOf(source), "https://example.com/a", "gen-a", "dest:default");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            assertNull(owed().stateGeneration());
            currentIs(knowledgeBase());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                assertNull(stateStore.lookup(keyOf(source), "https://example.com/a").orElseThrow().contentHash(),
                        "forgotten as content before the vectors went");
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertNull(stateStore.lookup(keyOf(source), "https://example.com/a").orElseThrow().contentHash(),
                    "a source re-added here must re-embed, not read as unchanged");
        }

        @Test
        @DisplayName("vectors removed and then the purge fails: the state no longer vouches for them (#1179)")
        void aFailedPurgeLeavesStateThatEmbedsAgain() throws Exception {
            stateStore = new InMemoryIngestionStateStore() {
                @Override
                public synchronized PurgeOutcome purgeSourceGeneration(String sourceId, String expectedGeneration, String claimId) {
                    throw new IngestionStateStoreException("state store unwell", new IllegalStateException());
                }
            };
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            var source = crawlSource("src-web");
            ranAt(keyOf(source), "https://example.com/a", "gen-a", "dest:default");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                // Forgotten as content before the vectors went, not after.
                assertNull(stateStore.lookup(keyOf(source), "https://example.com/a").orElseThrow().contentHash());
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertNull(stateStore.lookup(keyOf(source), "https://example.com/a").orElseThrow().contentHash(),
                    "the generation still vouched for vectors that are gone: a same-kind source re-added here would skip it");
            assertFalse(owed().vectorsRemoved(), "still owed");
        }

        @Test
        @DisplayName("a removal that outlives its claim: a same-destination run's state embeds again, whatever its generation (#1179)")
        void aLostClaimInvalidatesAReplacementAtTheSameDestination() throws Exception {
            var source = crawlSource("src-web");
            ranAt(keyOf(source), "https://example.com/a", "gen-a", "dest:default");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            // The claim lapses during the delete; a re-added source of the same kind runs
            // at the same destination under a generation of its own, and the delete by
            // source key takes what it wrote.
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                stateStore.reapStaleRuns(keyOf(source), Instant.now().plusSeconds(60));
                ranAt(keyOf(source), "https://example.com/new", "gen-b", "dest:default");
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertNull(stateStore.lookup(keyOf(source), "https://example.com/new").orElseThrow().contentHash(),
                    "its chunks may have gone with the delete; it must not read as unchanged");
            assertFalse(owed().vectorsRemoved());
        }

        /**
         * The maintenance claim as one taken a lease ago would be now: its recorded
         * deadline has passed, and only nobody has reaped it yet.
         */
        private void claimsArePastTheirDeadline() {
            doAnswer(invocation -> stateStore.startRun(IngestionPipeline.stateKey(invocation.getArgument(0), invocation.getArgument(1)),
                    Instant.now().minusSeconds(1))).when(pipeline).claimForMaintenance(anyString(), any());
        }

        @Test
        @DisplayName("the heartbeat holds the claim through a delete that outlasts its deadline: no run is admitted, and the removal completes (#1179)")
        void theHeartbeatKeepsARunOutWhileTheDeleteRuns() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            ranAt(keyOf(source), "handbook.pdf", "gen-a", "dest:default");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            claimsArePastTheirDeadline();
            var admitted = new AtomicReference<Optional<String>>();
            var reaped = new AtomicInteger(-1);
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                // The delete is still running when the heartbeat ticks, and then a run of
                // a source re-added meanwhile tries to take the source, reaping first as
                // every claimant does.
                heartbeats.tick();
                reaped.set(stateStore.reapStaleRuns(keyOf(source), Instant.now().plusSeconds(60)));
                admitted.set(stateStore.startRun(keyOf(source)));
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertEquals(0, reaped.get(), "renewed, the claim is not stale");
            assertTrue(admitted.get().isEmpty(), "no run is admitted while the delete runs");
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty(), "the removal completes under the claim it held");
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
            assertTrue(stateStore.lookup(keyOf(source), "handbook.pdf").isEmpty(), "the owed generation's state is purged");
            assertTrue(stateStore.activeRun(keyOf(source)).isEmpty(), "and the claim released");
        }

        @Test
        @DisplayName("without a heartbeat tick the same delete loses its claim to the run, and acknowledges nothing (#1179)")
        void withoutARenewalTheRunIsAdmittedAndTheRemovalStaysOwed() throws Exception {
            // The control for the test above: the same delete, the same claimant, no tick.
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            ranAt(keyOf(source), "handbook.pdf", "gen-a", "dest:default");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            claimsArePastTheirDeadline();
            var admitted = new AtomicReference<Optional<String>>();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                stateStore.reapStaleRuns(keyOf(source), Instant.now().plusSeconds(60));
                admitted.set(stateStore.startRun(keyOf(source)));
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertTrue(admitted.get().isPresent(), "reaped and taken over");
            assertFalse(owed().vectorsRemoved(), "nothing acknowledged on a claim it no longer held");
            assertEquals(1, fileStore.list(keyOf(source)).size(), "and no file deleted");
            assertNull(stateStore.lookup(keyOf(source), "handbook.pdf").orElseThrow().contentHash(),
                    "the state that may vouch for deleted chunks embeds again");
            assertEquals(admitted.get().orElseThrow(), stateStore.activeRun(keyOf(source)).orElseThrow().runId(),
                    "the run that took over keeps its claim");
        }

        @Test
        @DisplayName("a heartbeat that finds the claim reaped mid-delete ends the removal before any write under it (#1179)")
        void aHeartbeatThatFindsTheClaimGoneEndsTheRemoval() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            ranAt(keyOf(source), "handbook.pdf", "gen-a", "dest:default");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                // Reaped while the delete ran (this process stalled past the lease); the
                // next tick finds it so. Whatever the store says afterwards, the lease
                // stays lost.
                stateStore.reapStaleRuns(keyOf(source), Instant.now().plusSeconds(60));
                heartbeats.tick();
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, times(1)).renewClaim(anyString(), any(), anyString());
            assertFalse(owed().vectorsRemoved());
            assertEquals(1, owed().attempts());
            assertEquals(1, fileStore.list(keyOf(source)).size());
            assertNull(stateStore.lookup(keyOf(source), "handbook.pdf").orElseThrow().contentHash());
        }

        @Test
        @DisplayName("a renewal the state store cannot answer does not end a removal whose lease still runs (#1179)")
        void anUnansweredRenewalDoesNotEndTheRemoval() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            doThrow(new IngestionStateStoreException("state store unwell", new IllegalStateException()))
                    .when(pipeline).renewClaim(anyString(), any(), anyString());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                heartbeats.tick();
                return true;
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
        }

        @Test
        @DisplayName("a claim that cannot be counted on before the delete starts deletes nothing (#1179)")
        void aClaimThatRanOutBeforeTheDeleteDeletesNothing() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            currentIs(knowledgeBase());
            // A lease shorter than the margin: never counted on.
            when(pipeline.claimLease(any())).thenReturn(Duration.ofSeconds(1));

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertEquals(1, owed().attempts());
            assertEquals(1, fileStore.list(keyOf(source)).size());
        }

        @Test
        @DisplayName("a file-only record is kept when the destination cannot be told as it is recorded, and its retry needs none (#1179)")
        void aFilesOnlyRecordSurvivesAnUnresolvableDestination() throws Exception {
            var source = uploadSource("src-files");
            fileStore = new FailsOnceOnDeleteVersion();
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            when(pipeline.forgetSource(eq(KB_ID), any(), any())).thenReturn(true);
            doThrow(new IllegalStateException("${vars:store-host} is not defined")).when(pipeline).destinationOf(anyString(), any());

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            assertTrue(owed().vectorsRemoved(), "the files are still owed");
            currentIs(knowledgeBase());
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertTrue(fileStore.list(keyOf(source)).isEmpty());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            verify(pipeline, never()).pinDestination(anyString(), any());
        }

        @Test
        @DisplayName("a same-name file uploaded after the retry listed the files survives it with its own bytes (#1179)")
        void aSameNameReplacementIsNotDeleted() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "old.pdf", "application/pdf", "x".getBytes(UTF_8));
            fileStore.store(keyOf(source), "gone.pdf", "application/pdf", "z".getBytes(UTF_8));
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            // Read with the source absent — and right after, the source is re-added and a
            // file of the same name uploaded to it: same id, other bytes.
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(9));
            when(ragStore.read(KB_ID, 9)).thenAnswer(invocation -> {
                fileStore.store(keyOf(source), "old.pdf", "application/pdf", "replacement".getBytes(UTF_8));
                return knowledgeBase();
            });

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            var left = fileStore.list(keyOf(source));
            assertEquals(List.of("old.pdf"), left.stream().map(f -> f.fileName()).toList(), "the listed file of another name went");
            assertEquals(new String(fileStore.load(keyOf(source), left.get(0).fileId()).orElseThrow(), UTF_8), "replacement");
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a same-name upload of identical bytes landing right at the delete survives it (#1179)")
        void anIdenticalReplacementAtTheDeleteIsNotDeleted() throws Exception {
            var source = uploadSource("src-files");
            var replacement = new AtomicReference<StoredFile>();
            fileStore = new InMemoryIngestedFileStore() {
                @Override
                public synchronized boolean deleteVersion(String sourceKey, StoredFile listed) {
                    // The source is re-added and the same file uploaded again — same name,
                    // same bytes, same content hash — after every check a caller could
                    // make, right before the delete. Only the store's own conditional
                    // delete can still tell the two uploads apart.
                    if (replacement.get() == null) {
                        replacement.set(store(sourceKey, listed.fileName(), listed.mimeType(), "x".getBytes(UTF_8)));
                    }
                    return super.deleteVersion(sourceKey, listed);
                }
            };
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            var left = fileStore.list(keyOf(source));
            assertEquals(1, left.size(), "the replacement is kept");
            assertEquals(replacement.get().version(), left.get(0).version());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty(), "what the removal owed is gone");
        }

        @Test
        @DisplayName("a run is refused at the destination of the store it acquired when a conflicting removal is owed there (#1179)")
        void theRunsOwnDestinationIsCheckedForConflictingRemovals() throws Exception {
            var upload = uploadSource("src-x");
            refusedOnce();
            var crawl = crawlSource("src-x");
            service.discardRemovedSources(KB_ID, knowledgeBase(upload), knowledgeBase(crawl), List.of());
            assertEquals("dest:default", owed().destination());

            assertThrows(SourceCleanupPendingException.class, () -> service.requireNoConflictAt(KB_ID, crawl, "dest:default"));
            assertDoesNotThrow(() -> service.requireNoConflictAt(KB_ID, crawl, "dest:elsewhere"),
                    "nothing it writes elsewhere is touched by the owed removal");
            assertDoesNotThrow(() -> service.requireNoConflictAt(KB_ID, uploadSource("src-x"), "dest:default"),
                    "a source of the same kind takes the removal over");
            verify(pipeline).useRemovalGate(any());
        }

        @Test
        @DisplayName("a record of files only written before records had ids makes the state under its key embed again")
        void aLegacyFilesOnlyRecordInvalidatesTheState() throws Exception {
            var source = uploadSource("src-files");
            ranAt(keyOf(source), "handbook.pdf", "gen-a", "dest:default");
            stateStore.recordPendingCleanup(new IIngestionStateStore.PendingCleanup(keyOf(source) + "@dest:default", KB_ID,
                    JSON.serialize(RagSourceIngestionService.deletionTarget(knowledgeBase())),
                    JSON.serialize(RagSourceIngestionService.sourceIdentity(source)), Instant.now(), "dest:default", 0, null, true));
            currentIs(knowledgeBase(uploadSource("src-files")));

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(uploadSource("src-files")), List.of());

            assertNull(stateStore.lookup(keyOf(source), "handbook.pdf").orElseThrow().contentHash());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a node that lost its claim to a handoff deletes no file version: the store refuses, and the files stay owed")
        void aStaleHoldersFileDeletesAreRefusedAfterALeaseHandoff() throws Exception {
            var source = uploadSource("src-files");
            String key = keyOf(source);
            var handedOff = new AtomicBoolean(false);
            var refusals = new AtomicInteger();
            var stale = new InMemoryIngestedFileStore() {
                @Override
                public synchronized boolean deleteVersionUnderClaim(String sourceKey, StoredFile listed, String claimId) {
                    try {
                        return super.deleteVersionUnderClaim(sourceKey, listed, claimId);
                    } catch (ClaimNotHeldException e) {
                        refusals.incrementAndGet();
                        throw e;
                    }
                }

                @Override
                public synchronized List<StoredFile> list(String sourceKey) {
                    var listed = super.list(sourceKey);
                    if (handedOff.compareAndSet(false, true)) {
                        // The lease is reaped while the holder works through its list, and
                        // another node claims the source — after the holder's last lease check.
                        stateStore.reapStaleRuns(key, Instant.now().plusSeconds(60));
                        stateStore.startRun(key).orElseThrow();
                    }
                    return listed;
                }
            };
            stale.useClaimCheck((sourceKey, claimId) -> stateStore.activeRun(sourceKey).map(run -> run.runId().equals(claimId))
                    .orElse(false));
            fileStore = stale;
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            service.useHeartbeat(heartbeats);
            stale.store(key, "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            stale.store(key, "manual.pdf", "application/pdf", "y".getBytes(UTF_8));
            stateStore.recordPendingCleanup(new IIngestionStateStore.PendingCleanup(key + "@dest:default", KB_ID,
                    JSON.serialize(RagSourceIngestionService.deletionTarget(knowledgeBase())),
                    JSON.serialize(RagSourceIngestionService.sourceIdentity(source)), Instant.now(), "dest:default", 0, null, true));
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertTrue(handedOff.get());
            assertEquals(1, refusals.get(), "the store refused the stale holder's first delete, and it stopped there");
            assertEquals(2, stale.list(key).size(), "the stale holder deleted nothing");
            assertEquals(1, stateStore.pendingCleanups(KB_ID).size(), "the removal stays owed for the new holder");
        }

        @Test
        @DisplayName("with its claim still held, the same removal deletes the files under the store's claim check")
        void aHeldClaimStillDeletesItsFiles() throws Exception {
            var source = uploadSource("src-files");
            String key = keyOf(source);
            var store = new InMemoryIngestedFileStore();
            store.useClaimCheck((sourceKey, claimId) -> stateStore.activeRun(sourceKey).map(run -> run.runId().equals(claimId))
                    .orElse(false));
            fileStore = store;
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            service.useHeartbeat(heartbeats);
            store.store(key, "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            stateStore.recordPendingCleanup(new IIngestionStateStore.PendingCleanup(key + "@dest:default", KB_ID,
                    JSON.serialize(RagSourceIngestionService.deletionTarget(knowledgeBase())),
                    JSON.serialize(RagSourceIngestionService.sourceIdentity(source)), Instant.now(), "dest:default", 0, null, true));
            currentIs(knowledgeBase());

            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            assertTrue(store.list(key).isEmpty());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a retry whose store parameters now resolve elsewhere removes nothing and stays owed (#1179)")
        void aRepointedDestinationHoldsTheRemoval() throws Exception {
            AtomicReference<String> resolvesTo = new AtomicReference<>("dest:original");
            when(pipeline.destinationOf(anyString(), any())).thenAnswer(invocation -> resolvesTo.get());
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(crawlSource("src-web")), knowledgeBase(), List.of());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            currentIs(knowledgeBase());

            // A ${vars:...} the saved parameters use was repointed.
            resolvesTo.set("dest:elsewhere");
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());

            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            assertEquals("dest:original", owed().destination());
            assertEquals(1, owed().attempts());

            // Pointing back, the removal goes through.
            resolvesTo.set("dest:original");
            service.discardRemovedSources(KB_ID, knowledgeBase(), knowledgeBase(), List.of());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a scheduled fire that finds a removal owed is skipped, not failed, so it cannot dead-letter the schedule")
        void aScheduledFireWaitingForARemovalIsSkipped() throws Exception {
            var upload = uploadSource("src-x");
            fileStore.store(keyOf(upload), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            var crawl = crawlSource("src-x");
            var current = knowledgeBase(crawl);
            service.discardRemovedSources(KB_ID, knowledgeBase(upload), current, List.of());
            currentIs(current);
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"));

            when(ragStore.read(KB_ID, 1)).thenReturn(current);
            var report = service.processScheduledFire(KB_ID, 1, "src-x");

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
        }

        @Test
        @DisplayName("a replacement of the other kind cannot run, or be deleted, while the old source's removal is owed (#1179)")
        void aReplacementOfTheOtherKindWaitsForTheRemoval() throws Exception {
            var upload = uploadSource("src-x");
            fileStore.store(keyOf(upload), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            var crawl = crawlSource("src-x");
            var current = knowledgeBase(crawl);
            service.discardRemovedSources(KB_ID, knowledgeBase(upload), current, List.of());
            currentIs(current);
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:store-key} is not resolved for no agent"))
                    .thenReturn(true);

            // Refused: the crawl would write under the key the owed removal deletes by.
            assertThrows(SourceCleanupPendingException.class, () -> service.runAsync(KB_ID, current, crawl));
            verify(pipeline, never()).reserveRun(anyString(), any());
            assertEquals(1, fileStore.list(keyOf(upload)).size());

            // The grant comes back: the run settles the removal first, then starts.
            assertTrue(service.runAsync(KB_ID, current, crawl).isPresent());
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertTrue(fileStore.list(keyOf(upload)).isEmpty(), "the old upload source's files went with it");
        }

        @Test
        @DisplayName("a run's admission does not wait for the vector store: the removal is dispatched and the run is refused promptly")
        void anOwedRemovalIsDispatchedNotRunInline() throws Exception {
            var upload = uploadSource("src-x");
            refusedOnce();
            var crawl = crawlSource("src-x");
            var current = knowledgeBase(crawl);
            service.discardRemovedSources(KB_ID, knowledgeBase(upload), current, List.of());
            currentIs(current);
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            var held = new ArrayList<Runnable>();
            service.useCleanupDispatcher(held::add);

            assertThrows(SourceCleanupPendingException.class, () -> service.runAsync(KB_ID, current, crawl));
            assertThrows(SourceCleanupPendingException.class, () -> service.runAsync(KB_ID, current, crawl));

            assertEquals(1, held.size(), "one retry in flight per owed removal");
            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
            verify(pipeline, never()).reserveRun(anyString(), any());

            // The dispatched retry settles it; the next request is admitted.
            held.get(0).run();
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertTrue(service.runAsync(KB_ID, current, crawl).isPresent());
        }

        @Test
        @DisplayName("a run's cleanup reads the configuration after the retry, so a source the retry handed over is not discarded")
        void aRunCleanupReadsTheConfigurationAfterTheRetry() throws Exception {
            var removed = crawlSource("src-web");
            var running = uploadSource("src-files");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(removed, running), knowledgeBase(running), List.of());
            var retried = new AtomicBoolean();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                retried.set(true);
                return true;
            });
            doReturn(true).when(pipeline).forgetSource(eq(KB_ID), any(), any());
            // Without the running source until the retry has happened, with it after.
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(9));
            when(ragStore.read(eq(KB_ID), eq(9))).thenAnswer(invocation -> retried.get() ? knowledgeBase(running) : knowledgeBase());

            service.cleanUpAfterRun(KB_ID, knowledgeBase(running), running, "run-1", wroteThere());

            assertTrue(retried.get(), "the owed removal was retried");
            verify(pipeline, never()).forgetSource(eq(KB_ID), any(), argThat(s -> "src-files".equals(s.getId())));
            verify(pipeline, never()).forgetSource(eq(KB_ID), any(), argThat(s -> "src-files".equals(s.getId())), any());
        }

        @Test
        @DisplayName("a second removal under the same key keeps the first one's upload payload, so its files are still deleted")
        void aSecondRemovalKeepsTheOwedFileWork() throws Exception {
            var upload = uploadSource("src-x");
            fileStore.store(keyOf(upload), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            var crawl = crawlSource("src-x");
            // The upload is replaced by a crawl: the upload's removal is refused and owed.
            // Then
            // the crawl is removed: refused too, at the same key.
            service.discardRemovedSources(KB_ID, knowledgeBase(upload), knowledgeBase(crawl), List.of());
            service.discardRemovedSources(KB_ID, knowledgeBase(crawl), knowledgeBase(), List.of());
            assertEquals(1, stateStore.pendingCleanups(KB_ID).size(), "one record per key");
            assertTrue(JSON.deserialize(owed().source(), IngestionSource.class).isUpload(), "the file obligation was not replaced by a crawl's");
            currentIsGone();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            service.retryAllPendingCleanups();

            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertTrue(fileStore.list(keyOf(upload)).isEmpty(), "the upload's files went with it");
        }

        @Test
        @DisplayName("a checkpoint that cannot be written leaves the files and the record alone; the next retry acknowledges and deletes")
        void aFailedCheckpointIsNotReportedAsDurable() throws Exception {
            var flaky = new InMemoryIngestionStateStore() {
                volatile boolean failMark = true;

                @Override
                public synchronized boolean markPendingCleanupVectorsRemoved(IIngestionStateStore.PendingCleanup cleanup) {
                    if (failMark) {
                        throw new IngestionStateStoreException("checkpoint failed", new RuntimeException("down"));
                    }
                    return super.markPendingCleanupVectorsRemoved(cleanup);
                }
            };
            stateStore = flaky;
            service = new RagSourceIngestionService(pipeline, flaky, scheduleStore, ragStore, fileStore, JSON);
            service.useHeartbeat(heartbeats);
            service.useCleanupDispatcher(Runnable::run);
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            service.removeSchedules(KB_ID, knowledgeBase(source));
            currentIsGone();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            service.retryAllPendingCleanups();

            assertFalse(owed().vectorsRemoved(), "nothing durable was acknowledged");
            assertEquals(1, fileStore.list(keyOf(source)).size(), "the files wait for the checkpoint");

            flaky.failMark = false;
            service.retryAllPendingCleanups();

            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
        }

        @Test
        @DisplayName("the recurring sweep retries what the startup sweep did not reach")
        void theRecurringSweepRetriesOwedRemovals() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            service.removeSchedules(KB_ID, knowledgeBase(source));
            currentIsGone();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            service.sweepPendingCleanups();

            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
        }

        @Test
        @DisplayName("a scheduled fire of a replacement that has to wait reports why")
        void aScheduledReplacementReportsTheWait() throws Exception {
            var upload = uploadSource("src-x");
            refusedOnce();
            var crawl = crawlSource("src-x");
            // Scheduled, as the fire is: a newest version without a schedule stops it.
            crawl.setCron("0 2 * * *");
            var current = knowledgeBase(crawl);
            service.discardRemovedSources(KB_ID, knowledgeBase(upload), current, List.of());
            currentIs(current);
            when(ragStore.read(KB_ID, 4)).thenReturn(current);
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("refused"));

            IngestionReport report = service.processScheduledFire(KB_ID, 4, "src-x");

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            assertTrue(report.message().contains("still owed a removal"), report.message());
        }

        @Test
        @DisplayName("a source of the same kind is not held up by an owed removal")
        void aSameKindSourceIsNotHeldUp() throws Exception {
            var crawl = crawlSource("src-web");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(crawl), knowledgeBase(), List.of());

            assertTrue(service.runAsync(KB_ID, knowledgeBase(crawl), crawl).isPresent());
            verify(pipeline, never()).removeSourceVectors(anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("an owed removal is retried after a run of the knowledge base")
        void owedRemovalIsRetriedAfterARun() throws Exception {
            var removed = crawlSource("src-web");
            var remaining = uploadSource("src-files");
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(removed, remaining), knowledgeBase(remaining), List.of());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            var current = knowledgeBase(remaining);
            currentIs(current);
            service.cleanUpAfterRun(KB_ID, current, remaining, "run-1", wroteThere());

            verify(pipeline).removeSourceVectors(eq(KB_ID), any(), any(), argThat(s -> "src-web".equals(s.getId())));
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("deleting the knowledge base says that a removal waits for the grant, also of a source it no longer lists and when it lists none")
        void deletionReportsAnOwedRemovalOfAnUnlistedSource() throws Exception {
            refusedOnce();
            service.discardRemovedSources(KB_ID, knowledgeBase(crawlSource("src-old")), knowledgeBase(), List.of());
            currentIsGone();
            doThrow(new SecretResolver.SecretNotGrantedException("refused")).when(pipeline).requireCanForget(any(), any());
            var withoutSources = new RagConfiguration();
            withoutSources.setSources(null);

            assertEquals(Set.of(OwedAt.ITS_STORE), service.removeSchedules(KB_ID, knowledgeBase()), "no longer listed");
            assertEquals(Set.of(OwedAt.ITS_STORE), service.removeSchedules(KB_ID, withoutSources), "no source list at all");

            // Granted again: made now, so there is nothing to report.
            doNothing().when(pipeline).requireCanForget(any(), any());
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);
            assertEquals(Set.of(), service.removeSchedules(KB_ID, withoutSources));
            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
        }

        @Test
        @DisplayName("a removal owed at a store the knowledge base used earlier is told apart from one at its store")
        void owedAtTheStoreItWasRecordedFor() throws Exception {
            when(pipeline.destinationOf(anyString(), any())).thenAnswer(inv -> {
                Map<String, String> parameters = inv.<RagConfiguration>getArgument(1).getStoreParameters();
                return "dest:" + (parameters == null ? "none" : parameters.get("table"));
            });
            when(pipeline.forgetSource(eq(KB_ID), any(), any()))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("refused"));
            service.discardRemovedSources(KB_ID, at("first", crawlSource("src-old")), at("first"), List.of());
            currentIsGone();
            doThrow(new SecretResolver.SecretNotGrantedException("refused")).when(pipeline).requireCanForget(any(), any());

            assertEquals(Set.of(OwedAt.ANOTHER_STORE), service.removeSchedules(KB_ID, at("second")));
            assertEquals(Set.of(OwedAt.ITS_STORE, OwedAt.ANOTHER_STORE), service.removeSchedules(KB_ID, at("second", crawlSource("src-new"))));
            assertEquals(Set.of(OwedAt.ANOTHER_STORE), service.removeSchedules(KB_ID, null), "a store that cannot be told");
        }

        @Test
        @DisplayName("a removal refused now is placed where it was refused, not where a variable changed meanwhile leads")
        void refusedRemovalIsPlacedWhereItWasRefused() throws Exception {
            when(pipeline.forgetSource(eq(KB_ID), any(), any())).thenThrow(new IngestionPipeline.ForgetRefusedException(
                    new SecretResolver.SecretNotGrantedException("refused"), "dest:before"));
            doReturn("dest:after").when(pipeline).destinationOf(anyString(), any());
            currentIsGone();

            assertEquals(Set.of(OwedAt.ANOTHER_STORE), service.removeSchedules(KB_ID, knowledgeBase(crawlSource("src-web"))));

            assertEquals("dest:before", stateStore.pendingCleanups(KB_ID).get(0).destination());
        }

        @Test
        @DisplayName("a refusal now does not hide an earlier removal on record at the same store that waits for something else")
        void earlierFailureAtTheRefusingStoreIsSaid() throws Exception {
            var upload = uploadSource("src-files");
            doReturn(true).when(pipeline).forgetSource(eq(KB_ID), any(), any());
            fileStore = new FailsOnceOnDeleteVersion();
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            service.useHeartbeat(heartbeats);
            fileStore.store(keyOf(upload), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            service.discardRemovedSources(KB_ID, knowledgeBase(upload), knowledgeBase(), List.of());
            assertEquals("dest:default", stateStore.pendingCleanups(KB_ID).get(0).destination());
            // Cannot be retried now, so it stays on record beside the refusal below.
            doReturn(Optional.empty()).when(pipeline).claimForMaintenance(anyString(), any());
            doThrow(new IngestionPipeline.ForgetRefusedException(new SecretResolver.SecretNotGrantedException("refused"), "dest:default"))
                    .when(pipeline).forgetSource(eq(KB_ID), any(), any());
            currentIsGone();

            assertEquals(Set.of(OwedAt.ITS_STORE, OwedAt.UNKNOWN),
                    service.removeSchedules(KB_ID, knowledgeBase(crawlSource("src-web"))));
            assertEquals(2, stateStore.pendingCleanups(KB_ID).size());
        }

        @Test
        @DisplayName("the deletion says that it could not tell what is left when a removal fails or the records cannot be read")
        void whatCannotBeToldIsSaid() throws Exception {
            stateStore = spy(stateStore);
            service = new RagSourceIngestionService(pipeline, stateStore, scheduleStore, ragStore, fileStore, JSON);
            service.useHeartbeat(heartbeats);
            when(pipeline.forgetSource(eq(KB_ID), any(), any())).thenReturn(true);
            currentIsGone();
            assertEquals(Set.of(), service.removeSchedules(KB_ID, knowledgeBase(crawlSource("src-web"))));

            doThrow(new IllegalStateException("database down")).when(stateStore).pendingCleanups(KB_ID);
            assertEquals(Set.of(OwedAt.UNKNOWN), service.removeSchedules(KB_ID, knowledgeBase()), "unreadable records");

            doReturn(List.of()).when(stateStore).pendingCleanups(KB_ID);
            doThrow(new IllegalStateException("store down")).when(pipeline).forgetSource(eq(KB_ID), any(), any());
            assertEquals(Set.of(OwedAt.UNKNOWN), service.removeSchedules(KB_ID, knowledgeBase(crawlSource("src-web"))), "a failed removal");
        }

        private RagConfiguration at(String table, IngestionSource... sources) {
            RagConfiguration config = knowledgeBase(sources);
            config.setStoreParameters(Map.of("table", table));
            return config;
        }

        @Test
        @DisplayName("the startup sweep retries the owed removals of a knowledge base that was deleted")
        void startupSweepReachesADeletedKnowledgeBase() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            refusedOnce();
            service.removeSchedules(KB_ID, knowledgeBase(source));
            assertEquals(1, stateStore.pendingCleanups(KB_ID).size());
            currentIsGone();
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenReturn(true);

            assertEquals(1, service.retryAllPendingCleanups());

            assertTrue(stateStore.pendingCleanups(KB_ID).isEmpty());
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
        }

        @Test
        @DisplayName("the startup sweep reaches past a full page of records that stay refused (#1179)")
        void startupSweepAdvancesPastRefusedRecords() throws Exception {
            currentIsGone();
            int owed = RagSourceIngestionService.PENDING_CLEANUP_SWEEP_LIMIT + 1;
            Instant first = Instant.parse("2026-01-01T00:00:00Z");
            for (int i = 0; i < owed; i++) {
                var source = crawlSource("src-" + i);
                stateStore.recordPendingCleanup(new IIngestionStateStore.PendingCleanup(keyOf(source) + "@loc", KB_ID,
                        JSON.serialize(knowledgeBase()), JSON.serialize(source), first.plusSeconds(i)));
            }
            String last = "src-" + (owed - 1);
            // Every one but the newest stays refused; the newest one's grant allows it.
            when(pipeline.removeSourceVectors(eq(KB_ID), any(), any(), any())).thenAnswer(invocation -> {
                if (last.equals(((IngestionSource) invocation.getArgument(3)).getId())) {
                    return true;
                }
                throw new SecretResolver.SecretNotGrantedException("refused");
            });

            service.retryAllPendingCleanups();
            assertEquals(owed, stateStore.pendingCleanups(KB_ID).size(), "the first boot did not reach the newest");

            service.retryAllPendingCleanups();

            assertEquals(owed - 1, stateStore.pendingCleanups(KB_ID).size());
            assertTrue(stateStore.pendingCleanups(KB_ID).stream().noneMatch(c -> c.cleanupKey().startsWith(KB_ID + ":" + last + "@")));
        }

        @Test
        @DisplayName("turning it into a crawl takes them too")
        void changingItsTypeTakesBoth() {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));

            var web = new IngestionSource.WebSource();
            web.setStartUrl("https://example.com/");
            var nowACrawl = new IngestionSource();
            nowACrawl.setId("src-files");
            nowACrawl.setName("handbooks");
            nowACrawl.setWeb(web);

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(nowACrawl), List.of());

            // The id survives the change, so nothing else notices — and the files
            // become unreachable, since the file endpoints refuse a source that is
            // not an upload source.
            verify(pipeline).forgetSource(eq(KB_ID), any(), any());
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
        }

        @Test
        @DisplayName("leaves a source that is still there alone")
        void keepsWhatIsStillThere() {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(uploadSource("src-files")), List.of());

            verify(pipeline, never()).forgetSource(anyString(), any(), any());
            assertEquals(1, fileStore.list(keyOf(source)).size());
        }

        private IngestionSource crawlSource(String id) {
            var web = new IngestionSource.WebSource();
            web.setStartUrl("https://example.com/");
            var crawl = new IngestionSource();
            crawl.setId(id);
            crawl.setName("docs");
            crawl.setWeb(web);
            return crawl;
        }

        @Test
        @DisplayName("removing a crawl takes what it ingested out of the knowledge base")
        void removingACrawlTakesItsVectors() {
            // A crawl's documents were left in place on the theory that they "come back
            // on the next run" — but a removed source has no next run. Its chunks
            // stayed retrievable for good, and nothing could list or delete them.
            var crawl = crawlSource("src-web");

            service.discardRemovedSources(KB_ID, knowledgeBase(crawl), knowledgeBase(), List.of());

            verify(pipeline).forgetSource(eq(KB_ID), any(), argThat(s -> "src-web".equals(s.getId())));
        }

        @Test
        @DisplayName("turning a crawl into a file source takes the crawled pages too")
        void changingACrawlIntoFilesTakesItsVectors() {
            service.discardRemovedSources(KB_ID, knowledgeBase(crawlSource("src-x")),
                    knowledgeBase(uploadSource("src-x")), List.of());

            verify(pipeline).forgetSource(eq(KB_ID), any(), argThat(s -> "src-x".equals(s.getId())));
        }

        @Test
        @DisplayName("leaves a crawl that is still there alone")
        void keepsACrawlThatIsStillThere() {
            service.discardRemovedSources(KB_ID, knowledgeBase(crawlSource("src-web")),
                    knowledgeBase(crawlSource("src-web")), List.of());

            verify(pipeline, never()).forgetSource(anyString(), any(), any());
        }

        @Test
        @DisplayName("deleting the knowledge base takes what its crawls ingested")
        void deletingTheKnowledgeBaseTakesCrawledVectors() {
            service.removeSchedules(KB_ID, knowledgeBase(crawlSource("src-web")));

            verify(pipeline).forgetSource(eq(KB_ID), any(), argThat(s -> "src-web".equals(s.getId())));
        }

        @Test
        @DisplayName("a run that outlived its source's removal has what it wrote afterwards removed")
        void aRunThatOutlivedItsSourceIsCleanedUp() throws Exception {
            // The save removed what the source had ingested, then the run — which
            // stops only at its next check — embedded a document or two more under a
            // source nobody lists any more.
            // The save already removed the source's files and chunks and purged its
            // state; what is left is what this run wrote, by its id.
            var source = uploadSource("src-files");
            String key = keyOf(source);
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenReturn(knowledgeBase());
            when(pipeline.forgetRun(anyString(), any(), any(), anyString(), any())).thenReturn(IngestionPipeline.ForgetOutcome.REMOVED);

            service.cleanUpAfterRun(KB_ID, knowledgeBase(source), source, "run-ended", wroteThere());

            verify(pipeline).forgetRun(eq(KB_ID), any(), argThat(s -> "src-files".equals(s.getId())), eq("run-ended"), any());
            verify(pipeline, never()).forgetSource(anyString(), any(), any());
            verify(pipeline, never()).forgetSource(anyString(), any(), any(), any());
            assertTrue(stateStore.activeRun(key).isEmpty(), "the cleanup's claim went with the purge");
            // The purge took the claim's row; releasing it again only logs a "reaped"
            // warning.
            verify(pipeline, never()).releaseClaim(anyString(), any(), anyString());
        }

        @Test
        @DisplayName("when the run's chunks could not be removed, the state is kept for the orphan sweep and the claim is released")
        void aFailedChunkRemovalKeepsTheState() throws Exception {
            var source = uploadSource("src-files");
            String key = keyOf(source);
            // The save purged the state, then the run recorded a document before it
            // stopped.
            stateStore.recordIngested(key, "late.md", "hash", null, null, "run-ended");
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenReturn(knowledgeBase());
            when(pipeline.forgetRun(anyString(), any(), any(), anyString(), any())).thenReturn(IngestionPipeline.ForgetOutcome.FAILED);

            service.cleanUpAfterRun(KB_ID, knowledgeBase(source), source, "run-ended", wroteThere());

            assertTrue(stateStore.lookup(key, "late.md").isPresent(),
                    "state that still describes retrievable chunks must not be purged");
            verify(pipeline).releaseClaim(eq(KB_ID), any(), anyString());
        }

        @Test
        @DisplayName("a run whose save never got to remove the source has the whole source removed afterwards")
        void aRunWhoseSaveFailedIsRetried() throws Exception {
            var source = uploadSource("src-files");
            String key = keyOf(source);
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(runId, key,
                    IIngestionStateStore.IngestionRun.Status.COMPLETED, null, Instant.now(),
                    0, 0, 0, 0, 0, 0, 0.0, null));
            fileStore.store(key, "late.md", "text/markdown", "x".getBytes(UTF_8));
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenReturn(knowledgeBase());

            service.cleanUpAfterRun(KB_ID, knowledgeBase(source), source, runId, wroteThere());

            verify(pipeline).forgetSource(eq(KB_ID), any(), argThat(s -> "src-files".equals(s.getId())), any());
            assertTrue(fileStore.list(key).isEmpty());
        }

        @Test
        @DisplayName("a run of a source that is still there is left alone afterwards")
        void aRunOfALiveSourceIsLeftAlone() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "kept.md", "text/markdown", "x".getBytes(UTF_8));
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenReturn(knowledgeBase(uploadSource("src-files")));

            service.cleanUpAfterRun(KB_ID, knowledgeBase(source), source, "run-ended", wroteThere());

            verify(pipeline, never()).forgetSource(anyString(), any(), any());
            verify(pipeline, never()).forgetSource(anyString(), any(), any(), any());
            assertEquals(1, fileStore.list(keyOf(source)).size());
        }

        @Test
        @DisplayName("a knowledge base that cannot be read after a run is not mistaken for a deleted one")
        void anUnreadableKnowledgeBaseDeletesNothing() throws Exception {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "kept.md", "text/markdown", "x".getBytes(UTF_8));
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenThrow(new IResourceStore.ResourceStoreException("down"));

            service.cleanUpAfterRun(KB_ID, knowledgeBase(source), source, "run-ended", wroteThere());

            verify(pipeline, never()).forgetSource(anyString(), any(), any());
            verify(pipeline, never()).forgetSource(anyString(), any(), any(), any());
            assertEquals(1, fileStore.list(keyOf(source)).size());
        }

        @Test
        @DisplayName("a run that wrote into a renamed knowledge base's old store leaves no state behind")
        void aRunAcrossARenameIsPurgedAfterwards() throws Exception {
            // The rename cleared the state so the next run would fill the new store;
            // the run then recorded documents it had written into the old one, and the
            // next run found them "unchanged" and never embedded them where retrieval
            // now looks.
            var source = uploadSource("src-files");
            String key = keyOf(source);
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, "late.md", "hash", null, null, runId);
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(runId, key,
                    IIngestionStateStore.IngestionRun.Status.COMPLETED, null, Instant.now(),
                    0, 0, 0, 0, 0, 0, 0.0, null));
            var renamed = knowledgeBase(uploadSource("src-files"));
            renamed.setName("new-name");
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenReturn(renamed);

            service.cleanUpAfterRun(KB_ID, knowledgeBase(source), source, "run-ended", wroteThere());

            assertTrue(stateStore.lookup(key, "late.md").isEmpty());
            verify(pipeline, never()).forgetSource(anyString(), any(), any());
            verify(pipeline, never()).forgetSource(anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("a run across a switch to the id layout is purged too, although the name did not change")
        void aRunAcrossALayoutSwitchIsPurgedAfterwards() throws Exception {
            var source = uploadSource("src-files");
            String key = keyOf(source);
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, "late.md", "hash", null, null, runId);
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(runId, key,
                    IIngestionStateStore.IngestionRun.Status.COMPLETED, null, Instant.now(),
                    0, 0, 0, 0, 0, 0, 0.0, null));
            var switched = knowledgeBase(uploadSource("src-files"));
            switched.setStoreNamespace("id");
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenReturn(switched);

            service.cleanUpAfterRun(KB_ID, knowledgeBase(source), source, "run-ended", wroteThere());

            assertTrue(stateStore.lookup(key, "late.md").isEmpty());
        }

        @Test
        @DisplayName("renaming a knowledge base in the id layout does not touch what a run wrote")
        void aRunAcrossAnIdLayoutRenameKeepsItsState() throws Exception {
            var source = uploadSource("src-files");
            String key = keyOf(source);
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, "kept.md", "hash", null, null, runId);
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(runId, key,
                    IIngestionStateStore.IngestionRun.Status.COMPLETED, null, Instant.now(),
                    0, 0, 0, 0, 0, 0, 0.0, null));
            var ranWith = knowledgeBase(source);
            ranWith.setStoreNamespace("id");
            var renamed = knowledgeBase(uploadSource("src-files"));
            renamed.setStoreNamespace("id");
            renamed.setName("new-name");
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenReturn(renamed);

            service.cleanUpAfterRun(KB_ID, ranWith, source, "run-ended", wroteThere());

            assertTrue(stateStore.lookup(key, "kept.md").isPresent());
        }

        @Test
        @DisplayName("a run across a rename leaves nothing another run can call unchanged, even when that run holds the source")
        void aRunAcrossARenameIsSettledWhenANewerRunHoldsTheSource() throws Exception {
            // The rename's purge took the running row with it, so the source was free:
            // a new run claimed it while the old one was between its ownership check
            // and recording a document it had just embedded into the OLD store. That
            // insert has no row to be fenced by, so it lands — and the new run reads
            // its hash as "unchanged" and never embeds the page where retrieval now
            // looks. The purge that used to settle this is refused, because the new
            // run holds the source, and its refusal was ignored.
            var source = uploadSource("src-files");
            String key = keyOf(source);
            String oldRun = stateStore.startRun(key).orElseThrow();
            service.forgetStateAfterRename(KB_ID, source);
            String newRun = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, "late.md", "hash", "\"etag\"", null, oldRun);
            var renamed = knowledgeBase(uploadSource("src-files"));
            renamed.setName("new-name");
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(3));
            when(ragStore.read(KB_ID, 3)).thenReturn(renamed);

            service.cleanUpAfterRun(KB_ID, knowledgeBase(source), source, "run-ended", wroteThere());

            var state = stateStore.lookup(key, "late.md").orElseThrow();
            assertTrue(state.hasChanged("hash"), "the next look at the page must embed it into the renamed store");
            assertNull(state.etag(), "nor may a conditional request earn a 304 that skips it");
            // The newer run noting the page as seen must not restore the old verdict.
            stateStore.recordSeen(key, "late.md", newRun);
            assertTrue(stateStore.lookup(key, "late.md").orElseThrow().hasChanged("hash"));
            assertEquals(newRun, stateStore.activeRun(key).orElseThrow().runId(), "the newer run keeps its claim");
        }

        private IResourceStore.IResourceId resourceId(int version) {
            return new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return KB_ID;
                }

                @Override
                public Integer getVersion() {
                    return version;
                }
            };
        }

        @Test
        @DisplayName("deleting the knowledge base takes its upload sources with it")
        void deletingTheKnowledgeBaseTakesFilesToo() {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));

            service.removeSchedules(KB_ID, knowledgeBase(source));

            verify(pipeline).forgetSource(eq(KB_ID), any(), any());
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
        }

        @Test
        @DisplayName("a vector store that refuses still lets the files go, loudly")
        void survivesAVectorStoreThatRefuses() {
            var source = uploadSource("src-files");
            fileStore.store(keyOf(source), "handbook.pdf", "application/pdf", "x".getBytes(UTF_8));
            doThrow(new IllegalStateException("vector store is unwell"))
                    .when(pipeline).forgetSource(anyString(), any(), any());

            service.discardRemovedSources(KB_ID, knowledgeBase(source), knowledgeBase(), List.of());

            // Refusing to delete the files because the vectors could not go would
            // leave the operator with neither the content removed nor a way to try
            // again — the configuration has already been written.
            assertTrue(fileStore.list(keyOf(source)).isEmpty());
        }
    }

    @Nested
    @DisplayName("which source holds a document by name")
    class SourceHoldingDocument {

        private IngestionSource upload() {
            var source = new IngestionSource();
            source.setId("src-files");
            source.setName("handbooks");
            source.setType(IngestionSource.TYPE_UPLOAD);
            return source;
        }

        private RagConfiguration knowledgeBase(IngestionSource... sources) {
            var config = new RagConfiguration();
            config.setName("product-docs");
            config.setSources(List.of(sources));
            return config;
        }

        @Test
        @DisplayName("an upload source holds its files, by name and by id")
        void uploadedFile() {
            var upload = upload();
            var file = fileStore.store(IngestionPipeline.stateKey(KB_ID, upload), "handbook.pdf", "application/pdf",
                    "x".getBytes(UTF_8));
            var kb = knowledgeBase(source(null), upload);

            assertEquals("src-files",
                    service.sourceHoldingDocument(KB_ID, kb, "handbook.pdf").map(IngestionSource::getId).orElse(null));
            assertEquals("src-files",
                    service.sourceHoldingDocument(KB_ID, kb, file.fileId()).map(IngestionSource::getId).orElse(null));
            assertTrue(service.sourceHoldingDocument(KB_ID, kb, "pricing.md").isEmpty());
        }

        @Test
        @DisplayName("a crawling source holds the pages its state records, until they are tombstoned")
        void crawledPage() {
            var crawl = source(null);
            String key = IngestionPipeline.stateKey(KB_ID, crawl);
            String runId = stateStore.startRun(key).orElseThrow();
            stateStore.recordIngested(key, "https://example.com/pricing", "hash", null, null, runId);
            var kb = knowledgeBase(crawl);

            assertEquals(SOURCE_ID, service.sourceHoldingDocument(KB_ID, kb, "https://example.com/pricing")
                    .map(IngestionSource::getId).orElse(null));

            stateStore.markTombstoned(key, runId, List.of("https://example.com/pricing"));
            assertTrue(service.sourceHoldingDocument(KB_ID, kb, "https://example.com/pricing").isEmpty(),
                    "a tombstoned page's vectors are already gone");
        }

        @Test
        @DisplayName("a knowledge base without sources holds nothing")
        void noSources() {
            assertTrue(service.sourceHoldingDocument(KB_ID, new RagConfiguration(), "pricing.md").isEmpty());
        }
    }

    @Nested
    @DisplayName("a continuation fire")
    class ContinuationFires {

        private final List<Instant> armed = new ArrayList<>();

        private RagConfiguration knowledgeBase(boolean enabled) throws Exception {
            var source = source(null);
            source.setEnabled(enabled);
            var kb = new RagConfiguration();
            kb.setName("kb");
            kb.setSources(List.of(source));
            var current = mock(IResourceStore.IResourceId.class);
            when(current.getVersion()).thenReturn(3);
            when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(current);
            when(ragStore.read(KB_ID, 3)).thenReturn(kb);
            service.continuations = new RagIngestionContinuations(scheduleStore) {
                @Override
                public void arm(String ragConfigId, String sourceId, Instant at) {
                    armed.add(at);
                }
            };
            return kb;
        }

        private void queueWork() {
            String key = IngestionPipeline.stateKey(KB_ID, source(null));
            String run = stateStore.startRun(key).orElseThrow();
            stateStore.enqueueWork(key, run, new IngestionWorkQueue.WorkRequest("doc", "v1", "{}"), Instant.now());
            stateStore.finishRun(new IIngestionStateStore.IngestionRun(run, key,
                    IIngestionStateStore.IngestionRun.Status.COMPLETED, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0,
                    null));
        }

        @Test
        @DisplayName("starts no run when nothing is queued")
        void nothingQueuedStartsNothing() throws Exception {
            knowledgeBase(true);

            IngestionReport report = service.processContinuationFire(KB_ID, SOURCE_ID, r -> {
            });

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            verify(pipeline, never()).reserveRun(anyString(), any());
        }

        @Test
        @DisplayName("a transient knowledge-base read failure arms the next fire, so a source without a cron is not stranded")
        void transientReadFailureIsArmedAgain() throws Exception {
            knowledgeBase(true);
            when(ragStore.read(KB_ID, 3)).thenThrow(new IResourceStore.ResourceStoreException("db down"));

            IngestionReport report = service.processContinuationFire(KB_ID, SOURCE_ID, r -> {
            });

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            assertEquals(1, armed.size());
        }

        @Test
        @DisplayName("a knowledge base that is gone arms nothing")
        void goneKnowledgeBaseArmsNothing() throws Exception {
            knowledgeBase(true);
            when(ragStore.read(KB_ID, 3)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            IngestionReport report = service.processContinuationFire(KB_ID, SOURCE_ID, r -> {
            });

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            assertTrue(armed.isEmpty());
        }

        @Test
        @DisplayName("skips a disabled source")
        void disabledSourceIsSkipped() throws Exception {
            knowledgeBase(false);
            queueWork();

            assertEquals(IngestionReport.Outcome.SKIPPED,
                    service.processContinuationFire(KB_ID, SOURCE_ID, r -> {
                    }).outcome());
        }

        @Test
        @DisplayName("held by the throttle gate, arms itself again for when the gate opens")
        void heldFireIsArmedAgain() throws Exception {
            knowledgeBase(true);
            queueWork();
            Instant until = Instant.now().plusSeconds(600);
            when(pipeline.throttledUntil(eq(KB_ID), any())).thenReturn(Optional.of(until));

            IngestionReport report = service.processContinuationFire(KB_ID, SOURCE_ID, r -> {
            });

            assertEquals(IngestionReport.Outcome.THROTTLED, report.outcome());
            assertEquals(List.of(until), armed, "the only wake-up of a source without a cron is not lost");
        }

        @Test
        @DisplayName("finding the slot held by a file delete, arms itself again instead of being consumed")
        void slotHeldByMaintenanceIsArmedAgain() throws Exception {
            knowledgeBase(true);
            queueWork();
            when(pipeline.throttledUntil(eq(KB_ID), any())).thenReturn(Optional.empty());
            // A maintenance claim (a file delete) holds the run slot; it never re-arms.
            stateStore.startRun(IngestionPipeline.stateKey(KB_ID, source(null))).orElseThrow();
            Instant before = Instant.now();

            IngestionReport report = service.processContinuationFire(KB_ID, SOURCE_ID, r -> {
            });

            assertEquals(IngestionReport.Outcome.ALREADY_RUNNING, report.outcome());
            assertEquals(1, armed.size(), "the only wake-up of a source without a cron is not lost");
            assertTrue(!armed.get(0).isBefore(before.plus(IngestionPipeline.CONTINUATION_DELAY)));
        }

        @Test
        @DisplayName("a removal still owed refuses the drain as a skip and arms the next fire, so the wake-up is not lost")
        void ownedRemovalSkipsAndIsArmedAgain() throws Exception {
            knowledgeBase(true);
            queueWork();
            when(pipeline.throttledUntil(eq(KB_ID), any())).thenReturn(Optional.empty());
            var spied = spy(service);
            doThrow(new SourceCleanupPendingException("a removal is owed")).when(spied).runAsync(eq(KB_ID), any(), any(),
                    eq(IIngestionStateStore.IngestionRun.Trigger.CONTINUATION), any());
            Instant before = Instant.now();

            IngestionReport report = spied.processContinuationFire(KB_ID, SOURCE_ID, r -> {
            });

            assertEquals(IngestionReport.Outcome.SKIPPED, report.outcome());
            assertEquals(1, armed.size());
            assertTrue(!armed.get(0).isBefore(before.plus(IngestionPipeline.CONTINUATION_DELAY)));
        }

        @Test
        @DisplayName("drains under the current version, as a CONTINUATION run")
        void startsAContinuationRun() throws Exception {
            RagConfiguration kb = knowledgeBase(true);
            queueWork();
            when(pipeline.throttledUntil(eq(KB_ID), any())).thenReturn(Optional.empty());

            IngestionReport report = service.processContinuationFire(KB_ID, SOURCE_ID, r -> {
            });

            assertEquals(IngestionReport.Outcome.STARTED, report.outcome());
            verify(pipeline, timeout(5000)).run(eq(KB_ID), eq(kb), any(), eq(Mode.INGEST), anyString(),
                    eq(IIngestionStateStore.IngestionRun.Trigger.CONTINUATION), any());
        }
    }
}
