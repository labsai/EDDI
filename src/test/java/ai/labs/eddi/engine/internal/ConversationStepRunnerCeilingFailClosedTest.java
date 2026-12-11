/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.runtime.IRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A turn under a tool ceiling never runs on a snapshot whose currency could not
 * be established: the ceiling it carries may have been narrowed by a turn
 * queued ahead.
 */
@DisplayName("ConversationStepRunner.reloadIfSuperseded - fails closed under a tool ceiling")
class ConversationStepRunnerCeilingFailClosedTest {

    private static final String ID = "6ac11c7a3dc075f0b3dbb8ec";

    private IConversationMemoryStore store;
    private ConversationStepRunner runner;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        ConversationService service = mock(ConversationService.class);
        Field logger = ConversationService.class.getDeclaredField("contextLogger");
        logger.setAccessible(true);
        logger.set(service, mock(IContextLogger.class));
        store = mock(IConversationMemoryStore.class);
        runner = new ConversationStepRunner(service, store, mock(IConversationDescriptorStore.class), mock(IRuntime.class), mock(ICache.class),
                new ConcurrentHashMap<>(), 0);
    }

    private static IConversationMemory memory(Set<String> ceiling) {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getToolCeiling()).thenReturn(ceiling);
        when(memory.getRevision()).thenReturn(3L);
        return memory;
    }

    @Test
    @DisplayName("an unreadable stored revision under a ceiling refuses the turn")
    void unknownRevisionUnderCeiling() {
        when(store.getRevision(ID)).thenReturn(null);
        assertThrows(ConversationStepRunner.CeilingRefreshFailedException.class,
                () -> runner.reloadIfSuperseded(ID, memory(Set.of("tool")), Map.of()));
    }

    @Test
    @DisplayName("a failed revision read under a ceiling refuses the turn")
    void failedReadUnderCeiling() {
        when(store.getRevision(ID)).thenThrow(new IllegalStateException("store down"));
        assertThrows(ConversationStepRunner.CeilingRefreshFailedException.class,
                () -> runner.reloadIfSuperseded(ID, memory(Set.of("tool")), Map.of()));
    }

    @Test
    @DisplayName("without a ceiling an unknown revision still runs the turn on its snapshot")
    void unknownRevisionWithoutCeiling() {
        when(store.getRevision(ID)).thenReturn(null);
        assertNull(runner.reloadIfSuperseded(ID, memory(null), Map.of()));
    }

    @Test
    @DisplayName("an empty ceiling is still a ceiling: an unknown revision refuses the turn")
    void unknownRevisionWithEmptyCeiling() {
        when(store.getRevision(ID)).thenReturn(null);
        assertThrows(ConversationStepRunner.CeilingRefreshFailedException.class,
                () -> runner.reloadIfSuperseded(ID, memory(Set.of()), Map.of()));
    }

    @Test
    @DisplayName("without a ceiling a failed revision read still refuses the turn")
    void failedReadWithoutCeiling() {
        when(store.getRevision(ID)).thenThrow(new IllegalStateException("store down"));
        assertThrows(ConversationStepRunner.CeilingRefreshFailedException.class, () -> runner.reloadIfSuperseded(ID, memory(null), Map.of()));
    }

    @Test
    @DisplayName("without a ceiling a superseded revision whose reload fails refuses the turn")
    void supersededReloadFailsWithoutCeiling() {
        when(store.getRevision(ID)).thenReturn(4L);
        assertThrows(ConversationStepRunner.CeilingRefreshFailedException.class, () -> runner.reloadIfSuperseded(ID, memory(null), Map.of()));
    }

    @Test
    @DisplayName("without a ceiling an absent stored revision is the normal state and the turn runs")
    void absentRevisionWithoutCeilingRuns() {
        when(store.getRevision(ID)).thenReturn(null);
        assertNull(runner.reloadIfSuperseded(ID, memory(null), Map.of()));
    }
}
