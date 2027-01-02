/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.groups.evidence;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IEvidenceSheetStore;
import ai.labs.eddi.configs.groups.InMemoryEvidenceSheetStore;
import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.TestErasureGuards;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.Status;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** A sheet written while its user is being erased does not survive. */
class EvidenceSheetErasureWriterTest {

    private IEvidenceSheetStore store;
    private ErasureGuard guard;
    private EvidenceService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        store = spy(new InMemoryEvidenceSheetStore());
        Instance<ErasureGuard> instance = mock(Instance.class);
        var writer = new EvidenceSheetErasureWriter(store, instance);
        guard = TestErasureGuards.withoutWritersButCleanup(() -> writer);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(guard);
        service = new EvidenceService(store, mock(IAgentGroupStore.class), mock(TeamHandoffService.class), new SimpleMeterRegistry());
        service.erasureWriter = writer;
    }

    @Test
    void workThatBeganBeforeTheErasureCreatesNothing() throws Exception {
        Instant began = Instant.now().minus(1, ChronoUnit.HOURS);
        guard.tombstoneUser("alice", List.of());

        assertEquals(Status.UNAVAILABLE, service.create("g1", "Late", "alice", began).status());
        assertTrue(store.listByOwnerGroupId("g1").isEmpty());
        // A later discussion of the same user is not held back.
        assertEquals(Status.OK, service.create("g1", "New", "alice", Instant.now().plus(1, ChronoUnit.HOURS)).status());
    }

    @Test
    void theErasureWaitsForACreateUnderWayAndTheSheetRemovesItself() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(store).create(any(EvidenceSheet.class));
        var outcome = new AtomicReference<Status>();
        var create = Thread.ofVirtual().start(() -> outcome.set(service.create("g1", "Budget", "alice", Instant.now()).status()));
        assertTrue(entered.await(10, TimeUnit.SECONDS));

        guard.tombstoneUser("alice", List.of());
        // The barrier does not pass while the create is still writing.
        assertEquals(List.of(EvidenceSheetErasureWriter.NAME), guard.drainLocal());

        release.countDown();
        create.join();
        assertTrue(guard.drainLocal().isEmpty());
        assertEquals(Status.UNAVAILABLE, outcome.get());
        assertTrue(store.listByOwnerGroupId("g1").isEmpty(), "the sheet outlived the erasure");
    }
}
