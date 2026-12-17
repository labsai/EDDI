/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.datastore.DescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for {@link ConversationDescriptorStore} — verifying delegation and the
 * updateTimeStamp error-swallowing behavior.
 */
@SuppressWarnings("unchecked")
@DisplayName("ConversationDescriptorStore")
class ConversationDescriptorStoreTest {

    private ConversationDescriptorStore store;
    private DescriptorStore<ConversationDescriptor> internalStore;

    @BeforeEach
    void setUp() throws Exception {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        IDocumentBuilder documentBuilder = mock(IDocumentBuilder.class);
        IResourceStorage<ConversationDescriptor> storage = mock(IResourceStorage.class);
        doReturn(storage).when(storageFactory).create(anyString(), any(), any());

        store = new ConversationDescriptorStore(storageFactory, documentBuilder);

        // Replace internal descriptorStore with a mock for test isolation
        internalStore = mock(DescriptorStore.class);
        var field = ConversationDescriptorStore.class.getDeclaredField("descriptorStore");
        field.setAccessible(true);
        field.set(store, internalStore);
    }

    private IResourceStore.IResourceId mockResourceId(String id, int version) {
        IResourceStore.IResourceId resourceId = mock(IResourceStore.IResourceId.class);
        doReturn(id).when(resourceId).getId();
        doReturn(version).when(resourceId).getVersion();
        return resourceId;
    }

    // ==================== updateTimeStamp ====================

    @Nested
    @DisplayName("updateTimeStamp")
    class UpdateTimeStampTests {

        @Test
        @DisplayName("one update of lastModifiedOn — no read, no rewrite of the descriptor")
        void stampsWithOneUpdate() throws Exception {
            doReturn(true).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            long before = System.currentTimeMillis();

            store.updateTimeStamp("conv-1");

            verify(internalStore).touchLastModified(eq("conv-1"), longThat(t -> t >= before && t <= System.currentTimeMillis()));
            verify(internalStore, never()).getCurrentResourceId(anyString());
            verify(internalStore, never()).readDescriptor(anyString(), anyInt());
            verify(internalStore, never()).setDescriptor(anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("no live descriptor — nothing else is tried")
        void noLiveDescriptor() throws Exception {
            doReturn(false).when(internalStore).touchLastModified(eq("gone"), anyLong());

            assertDoesNotThrow(() -> store.updateTimeStamp("gone"));
            verify(internalStore, never()).setDescriptor(anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("a store failure is swallowed: the turn is already stored")
        void swallowsStoreFailure() {
            doThrow(new IllegalStateException("db down")).when(internalStore).touchLastModified(eq("error"), anyLong());

            assertDoesNotThrow(() -> store.updateTimeStamp("error"));
        }

        @Test
        @DisplayName("a backend without single-field updates falls back to reading and rewriting the descriptor")
        void fallsBackToRewrite() throws Exception {
            doThrow(new UnsupportedOperationException()).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            IResourceStore.IResourceId resourceId = mockResourceId("conv-1", 1);
            doReturn(resourceId).when(internalStore).getCurrentResourceId("conv-1");
            ConversationDescriptor descriptor = new ConversationDescriptor();
            doReturn(descriptor).when(internalStore).readDescriptor("conv-1", 1);

            store.updateTimeStamp("conv-1");

            assertNotNull(descriptor.getLastModifiedOn());
            verify(internalStore).setDescriptor(eq("conv-1"), eq(1), eq(descriptor));
        }

        @Test
        @DisplayName("the fallback never moves the stamp backwards: a later stored value is kept and not rewritten")
        void fallbackKeepsALaterStoredValue() throws Exception {
            doThrow(new UnsupportedOperationException()).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            IResourceStore.IResourceId resourceId = mockResourceId("conv-1", 1);
            doReturn(resourceId).when(internalStore).getCurrentResourceId("conv-1");
            ConversationDescriptor descriptor = new ConversationDescriptor();
            Date later = new Date(System.currentTimeMillis() + 3_600_000L);
            descriptor.setLastModifiedOn(later);
            doReturn(descriptor).when(internalStore).readDescriptor("conv-1", 1);

            store.updateTimeStamp("conv-1");

            assertEquals(later, descriptor.getLastModifiedOn());
            verify(internalStore, never()).setDescriptor(anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("the fallback raises an earlier stored value")
        void fallbackRaisesAnEarlierStoredValue() throws Exception {
            doThrow(new UnsupportedOperationException()).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            IResourceStore.IResourceId resourceId = mockResourceId("conv-1", 1);
            doReturn(resourceId).when(internalStore).getCurrentResourceId("conv-1");
            ConversationDescriptor descriptor = new ConversationDescriptor();
            descriptor.setLastModifiedOn(new Date(1_000L));
            doReturn(descriptor).when(internalStore).readDescriptor("conv-1", 1);
            long before = System.currentTimeMillis();

            store.updateTimeStamp("conv-1");

            assertTrue(descriptor.getLastModifiedOn().getTime() >= before);
            verify(internalStore).setDescriptor(eq("conv-1"), eq(1), eq(descriptor));
        }

        @Test
        @DisplayName("the fallback swallows a missing descriptor")
        void fallbackSwallowsNotFound() throws Exception {
            doThrow(new UnsupportedOperationException()).when(internalStore).touchLastModified(eq("missing"), anyLong());
            doThrow(new IResourceStore.ResourceNotFoundException("not found"))
                    .when(internalStore).getCurrentResourceId("missing");

            assertDoesNotThrow(() -> store.updateTimeStamp("missing"));
        }
    }

    // ==================== stamp throttle ====================

    @Nested
    @DisplayName("updateTimeStamp with eddi.conversations.last-modified-min-interval-seconds")
    class StampThrottleTests {

        private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

        private void advanceSeconds(long seconds) {
            nanos.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
        }

        /** Ten turns, one second apart; returns how many stamps reached the store. */
        private int tenTurnsOneSecondApart() {
            for (int turn = 0; turn < 10; turn++) {
                store.updateTimeStamp("conv-1");
                advanceSeconds(1);
            }
            return mockingDetails(internalStore).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("touchLastModified")).toList().size();
        }

        @Test
        @DisplayName("interval 0 (the default): every turn stamps")
        void intervalZeroStampsEveryTurn() {
            doReturn(true).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            store.configureStampThrottle(0, nanos::get);

            assertEquals(10, tenTurnsOneSecondApart());
        }

        @Test
        @DisplayName("the configured property takes effect through the bean's @PostConstruct")
        void configuredPropertyIsApplied() {
            doReturn(true).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            store.lastModifiedMinIntervalSeconds = 60;
            store.initStampThrottle();

            store.updateTimeStamp("conv-1");
            store.updateTimeStamp("conv-1");

            verify(internalStore, times(1)).touchLastModified(eq("conv-1"), anyLong());
        }

        @Test
        @DisplayName("a directly constructed store has no throttle")
        void noThrottleWithoutConfiguration() {
            doReturn(true).when(internalStore).touchLastModified(eq("conv-1"), anyLong());

            assertEquals(10, tenTurnsOneSecondApart());
        }

        @Test
        @DisplayName("interval 4: ten turns a second apart stamp on turns 1, 5 and 9")
        void intervalSkipsStampsWithinIt() {
            doReturn(true).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            store.configureStampThrottle(4, nanos::get);

            assertEquals(3, tenTurnsOneSecondApart());
        }

        @Test
        @DisplayName("each conversation is throttled on its own")
        void perConversation() {
            doReturn(true).when(internalStore).touchLastModified(anyString(), anyLong());
            store.configureStampThrottle(60, nanos::get);

            store.updateTimeStamp("conv-1");
            store.updateTimeStamp("conv-2");
            store.updateTimeStamp("conv-1");

            verify(internalStore, times(1)).touchLastModified(eq("conv-1"), anyLong());
            verify(internalStore, times(1)).touchLastModified(eq("conv-2"), anyLong());
        }

        @Test
        @DisplayName("the interval runs from before the write, so a slow write does not stretch the lag")
        void intervalStartsBeforeTheWrite() {
            doAnswer(inv -> {
                advanceSeconds(3); // the write takes 3 s to acknowledge
                return true;
            }).doReturn(true).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            store.configureStampThrottle(4, nanos::get);

            store.updateTimeStamp("conv-1"); // sampled at t0, acknowledged at t0+3
            advanceSeconds(1); // t0+4: a full interval since the sampled stamp
            store.updateTimeStamp("conv-1");

            verify(internalStore, times(2)).touchLastModified(eq("conv-1"), anyLong());
        }

        @Test
        @DisplayName("a failed stamp does not start the interval: the next turn stamps")
        void failedStampIsRetried() {
            doThrow(new IllegalStateException("db down")).doReturn(true).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            store.configureStampThrottle(60, nanos::get);

            store.updateTimeStamp("conv-1");
            store.updateTimeStamp("conv-1");
            store.updateTimeStamp("conv-1");

            verify(internalStore, times(2)).touchLastModified(eq("conv-1"), anyLong());
        }

        @Test
        @DisplayName("a missing live descriptor does not start the interval either")
        void missingDescriptorIsRetried() {
            doReturn(false).when(internalStore).touchLastModified(eq("conv-1"), anyLong());
            store.configureStampThrottle(60, nanos::get);

            store.updateTimeStamp("conv-1");
            store.updateTimeStamp("conv-1");

            verify(internalStore, times(2)).touchLastModified(eq("conv-1"), anyLong());
        }
    }

    // ==================== readDescriptors ====================

    @Test
    @DisplayName("readDescriptors delegates to internal store")
    void readDescriptors() throws Exception {
        List<ConversationDescriptor> expected = List.of(new ConversationDescriptor());
        doReturn(expected).when(internalStore).readDescriptors("conversations", "filter", 0, 10, false);

        List<ConversationDescriptor> result = store.readDescriptors("conversations", "filter", 0, 10, false);

        assertSame(expected, result);
        verify(internalStore).readDescriptors("conversations", "filter", 0, 10, false);
    }

    // ==================== readDescriptor ====================

    @Test
    @DisplayName("readDescriptor delegates to internal store")
    void readDescriptor() throws Exception {
        ConversationDescriptor expected = new ConversationDescriptor();
        doReturn(expected).when(internalStore).readDescriptor("conv-1", 1);

        ConversationDescriptor result = store.readDescriptor("conv-1", 1);

        assertSame(expected, result);
    }

    // ==================== readDescriptorWithHistory ====================

    @Test
    @DisplayName("readDescriptorWithHistory delegates to internal store")
    void readDescriptorWithHistory() throws Exception {
        ConversationDescriptor expected = new ConversationDescriptor();
        doReturn(expected).when(internalStore).readDescriptorWithHistory("conv-1", 1);

        ConversationDescriptor result = store.readDescriptorWithHistory("conv-1", 1);

        assertSame(expected, result);
    }

    // ==================== updateDescriptor ====================

    @Test
    @DisplayName("updateDescriptor delegates and returns new version")
    void updateDescriptor() throws Exception {
        ConversationDescriptor descriptor = new ConversationDescriptor();
        doReturn(2).when(internalStore).updateDescriptor("conv-1", 1, descriptor);

        Integer version = store.updateDescriptor("conv-1", 1, descriptor);

        assertEquals(2, version);
    }

    // ==================== setDescriptor ====================

    @Test
    @DisplayName("setDescriptor delegates to internal store")
    void setDescriptor() throws Exception {
        ConversationDescriptor descriptor = new ConversationDescriptor();

        store.setDescriptor("conv-1", 1, descriptor);

        verify(internalStore).setDescriptor("conv-1", 1, descriptor);
    }

    // ==================== createDescriptor ====================

    @Test
    @DisplayName("createDescriptor delegates to internal store")
    void createDescriptor() throws Exception {
        ConversationDescriptor descriptor = new ConversationDescriptor();

        store.createDescriptor("conv-1", 1, descriptor);

        verify(internalStore).createDescriptor("conv-1", 1, descriptor);
    }

    // ==================== getCurrentResourceId ====================

    @Test
    @DisplayName("getCurrentResourceId delegates to internal store")
    void getCurrentResourceId() throws Exception {
        IResourceStore.IResourceId expected = mockResourceId("conv-1", 1);
        doReturn(expected).when(internalStore).getCurrentResourceId("conv-1");

        IResourceStore.IResourceId result = store.getCurrentResourceId("conv-1");

        assertSame(expected, result);
    }

    // ==================== deleteDescriptor ====================

    @Test
    @DisplayName("deleteDescriptor delegates to internal store")
    void deleteDescriptor() throws Exception {
        store.deleteDescriptor("conv-1", 1);

        verify(internalStore).deleteDescriptor("conv-1", 1);
    }

    // ==================== deleteAllDescriptor ====================

    @Test
    @DisplayName("deleteAllDescriptor delegates to internal store")
    void deleteAllDescriptor() throws Exception {
        store.deleteAllDescriptor("conv-1");

        verify(internalStore).deleteAllDescriptor("conv-1");
    }

    // ==================== findByOriginId ====================

    @Test
    @DisplayName("findByOriginId delegates to internal store")
    void findByOriginId() throws Exception {
        List<ConversationDescriptor> expected = List.of(new ConversationDescriptor());
        doReturn(expected).when(internalStore).findByOriginId("origin-1");

        List<ConversationDescriptor> result = store.findByOriginId("origin-1");

        assertSame(expected, result);
    }
}
