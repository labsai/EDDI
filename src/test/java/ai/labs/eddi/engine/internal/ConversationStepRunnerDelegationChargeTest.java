/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.delegation.DelegationLedger;
import ai.labs.eddi.engine.delegation.InMemoryDelegationAllowanceStore;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.DelegationCharges;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ConversationStepRunner — a delegation's record goes with the write that carries its charge")
class ConversationStepRunnerDelegationChargeTest {

    private static final String ID = "6ac11c7a3dc075f0b3dbb8ec";

    private final InMemoryDelegationAllowanceStore allowances = new InMemoryDelegationAllowanceStore();
    private final IConversationMemoryStore store = mock(IConversationMemoryStore.class);
    private DelegationLedger ledger;
    private ConversationStepRunner runner;
    private ConversationMemory memory;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ledger = new DelegationLedger(allowances, store, Duration.ofHours(1), Clock.systemUTC());
        DelegationLedger.install(ledger);
        runner = new ConversationStepRunner(mock(ConversationService.class), store, mock(IConversationDescriptorStore.class), mock(IRuntime.class),
                mock(ICache.class), new ConcurrentHashMap<>(), 0);
        memory = new ConversationMemory(ID, "agent-a", 1, "user-1");
        memory.setConversationState(ConversationState.READY);
        String id = ledger.open(memory, 0.8);
        DelegationCharges.record(memory.getCurrentStep(), id, 0.3);
        ledger.finished(memory, id, null, 0.3);
    }

    @AfterEach
    void tearDown() {
        DelegationLedger.install(null);
    }

    @Test
    @DisplayName("a refused write keeps the record, a stored one removes it")
    void unconditionalWrite() throws Exception {
        when(store.storeConversationMemorySnapshot(any())).thenThrow(new ResourceStoreException("refused")).thenReturn(ID);
        assertThrows(ResourceStoreException.class, () -> runner.storeOnly(memory, Environment.production, false));
        assertEquals(1, allowances.rows().size());

        runner.storeOnly(memory, Environment.production, false);
        assertTrue(allowances.rows().isEmpty());
    }

    @Test
    @DisplayName("the turn is marked stored before the delegation records are touched, and not at all for a refused write")
    void markedStoredBeforeTheRecords() throws Exception {
        when(store.storeConversationMemorySnapshot(any())).thenThrow(new ResourceStoreException("refused")).thenReturn(ID);
        var recordsAtMark = new ArrayList<Integer>();
        Runnable mark = () -> recordsAtMark.add(allowances.rows().size());

        assertThrows(ResourceStoreException.class, () -> runner.storeOnly(memory, Environment.production, false, mark));
        runner.storeOnly(memory, Environment.production, false, mark);

        assertEquals(List.of(1), recordsAtMark);
    }

    @Test
    @DisplayName("the same for a conditional write")
    void conditionalWrite() throws Exception {
        when(store.storeConversationMemorySnapshotIfState(any(), any())).thenReturn(false, true);
        assertFalse(runner.storeConversationMemoryIfState(memory, Environment.production, ConversationState.READY));
        assertEquals(1, allowances.rows().size());

        assertTrue(runner.storeConversationMemoryIfState(memory, Environment.production, ConversationState.READY));
        assertTrue(allowances.rows().isEmpty());
    }

    @Test
    @DisplayName("an allowance store that is down does not fail the stored turn")
    void allowanceStoreDown() throws Exception {
        when(store.storeConversationMemorySnapshot(any())).thenReturn(ID);
        allowances.down = true;
        assertEquals(ID, runner.storeOnly(memory, Environment.production, false));
    }
}
