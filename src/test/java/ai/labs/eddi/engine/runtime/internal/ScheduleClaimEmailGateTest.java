/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresScheduleStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.mongo.MongoScheduleStore;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * A mail-tainted edit that lands between the read of a cadence's schedule and
 * its claim: the fire must run under the gate the edit stored, on MongoDB and
 * PostgreSQL alike.
 */
@DisplayName("Email approval gate of a schedule edited between read and claim (MongoDB and PostgreSQL)")
class ScheduleClaimEmailGateTest extends MongoTestBase {

    static Stream<Arguments> scheduleStores() {
        Supplier<IScheduleStore> mongo = () -> new MongoScheduleStore(getDatabase(), jsonSerialization, documentBuilder, 100);
        Supplier<IScheduleStore> postgres = () -> new PostgresScheduleStore(PostgresTestBase.createDataSourceInstance(), jsonSerialization, 100);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static SchedulePollerService poller(IScheduleStore store, ScheduleFireExecutor executor) {
        var poller = new SchedulePollerService(store, executor, new SimpleMeterRegistry(), true, Duration.ofMinutes(5), 5, 15, 4,
                Optional.of("test-instance"), "UTC", Duration.ofDays(90));
        poller.init();
        return poller;
    }

    private static String dueCadence(IScheduleStore store) throws Exception {
        var schedule = new ScheduleConfiguration();
        schedule.setName("cadence");
        schedule.setTriggerType(TriggerType.CRON);
        schedule.setCronExpression("0 9 * * *");
        schedule.setTimeZone("UTC");
        schedule.setEnvironment("production");
        schedule.setEnabled(true);
        schedule.setNextFire(Instant.now().minusSeconds(60));
        schedule.setMetadata(Map.of(TeamCadenceService.METADATA_TYPE_KEY, TeamCadenceService.METADATA_TYPE_CADENCE,
                TeamCadenceService.METADATA_GROUP_ID_KEY, "g-1"));
        return store.createSchedule(schedule);
    }

    /**
     * What {@code RestScheduleStore.updateSchedule} writes for a tainted request.
     */
    private static void mailTaintedEdit(IScheduleStore store, String id) throws Exception {
        var edited = store.readSchedule(id);
        edited.setMetadata(EmailApprovalGate.gateEditedSchedule(TurnOrigin.stampMetadata(edited.getMetadata(), TurnOrigin.EMAIL), true, null));
        store.updateSchedule(id, edited);
    }

    private static void assertGated(ScheduleConfiguration fired, String backend) {
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(fired.getMetadata()), backend);
        assertEquals(EmailApprovalGate.failClosedCarried(), EmailApprovalGate.carriedIn(fired.getMetadata()), backend);
        assertEquals("g-1", fired.getMetadata().get(TeamCadenceService.METADATA_GROUP_ID_KEY), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scheduleStores")
    @DisplayName("manual fire: the copy read before the edit is claimed with the gate")
    void manualFire(String backend, Supplier<IScheduleStore> factory) throws Exception {
        IScheduleStore store = factory.get();
        String id = dueCadence(store);
        ScheduleConfiguration readBefore = store.readSchedule(id);
        mailTaintedEdit(store, id);

        assertTrue(poller(store, mock(ScheduleFireExecutor.class)).claimForManualFire(readBefore), backend);

        assertGated(readBefore, backend);
        store.deleteSchedule(id);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scheduleStores")
    @DisplayName("scheduled fire: an edit between the poll's read and its claim reaches the fire")
    void scheduledFire(String backend, Supplier<IScheduleStore> factory) throws Exception {
        IScheduleStore store = spy(factory.get());
        // The poll claims whatever is due, and the PostgreSQL container is shared: a
        // test class that ran before in this JVM may have left schedules behind.
        for (ScheduleConfiguration leftover : store.readAllSchedules(1000)) {
            store.deleteSchedule(leftover.getId());
        }
        String id = dueCadence(store);
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            var due = (List<ScheduleConfiguration>) inv.callRealMethod();
            mailTaintedEdit(store, id);
            return due;
        }).when(store).findDueSchedules(any(), any(), anyInt());
        var executor = mock(ScheduleFireExecutor.class);

        poller(store, executor).pollAndAwait();

        var fired = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(executor).fire(fired.capture(), any(), anyInt());
        assertEquals(id, fired.getValue().getId(), backend);
        assertGated(fired.getValue(), backend);
        store.deleteSchedule(id);
    }
}
