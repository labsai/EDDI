/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupCompleteEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordGroupThreads")
class DiscordGroupThreadsTest {

    private static final String THREAD = "111222333444555666|444444444444444444";
    private static final String USER = "discord:555555555555555555";

    private IGroupConversationService groups;
    private Map<String, String> mapping;
    private ICache<String, String> cache;
    private SimpleMeterRegistry meters;
    private DiscordGroupThreads threads;
    private final List<String> posted = new CopyOnWriteArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        groups = mock(IGroupConversationService.class);
        mapping = new ConcurrentHashMap<>();
        cache = mock(ICache.class);
        when(cache.get(any())).thenAnswer(inv -> mapping.get(inv.getArgument(0)));
        when(cache.putIfAbsent(any(), any())).thenAnswer(inv -> mapping.putIfAbsent(inv.getArgument(0), inv.getArgument(1)));
        when(cache.remove(any(), any())).thenAnswer(inv -> mapping.remove(inv.getArgument(0), inv.getArgument(1)));
        when(cache.replace(any(), any(), any())).thenAnswer(inv -> mapping.replace(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
        meters = new SimpleMeterRegistry();
        threads = new DiscordGroupThreads(groups, cache, null, new DiscordMetrics(meters), 5);
        doAnswer(inv -> {
            inv.getArgument(3, GroupDiscussionEventListener.class)
                    .onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, "answer"));
            return conversation("gc-new", "g", USER, GroupConversationState.IN_PROGRESS);
        }).when(groups).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
    }

    @AfterEach
    void tearDown() {
        threads.shutdown();
    }

    private static GroupConversation conversation(String id, String groupId, String userId, GroupConversationState state) {
        var gc = new GroupConversation();
        gc.setId(id);
        gc.setGroupId(groupId);
        gc.setUserId(userId);
        gc.setState(state);
        return gc;
    }

    private void linked(String groupId, String userId, GroupConversationState state) throws Exception {
        mapping.put(THREAD, "gc-1");
        doReturn(conversation("gc-1", groupId, userId, state)).when(groups).readGroupConversation("gc-1");
    }

    private double runs(String outcome) {
        var counter = meters.find("eddi_discord_group_runs_total").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private void verifyNoStart() throws Exception {
        verify(groups, never()).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("the first command starts a discussion as the Discord user and links it to the thread")
    void startsAndLinks() throws Exception {
        threads.run(THREAD, "g", USER, "question", posted::add);
        verify(groups).startAndDiscussAsync(eq("g"), eq("question"), eq(USER), any());
        assertEquals("gc-new", mapping.get(THREAD));
        assertEquals(List.of("**Synthesis**\nanswer"), posted);
        assertEquals(1, runs("started"));
    }

    @Test
    @DisplayName("the owner's next command in the thread continues the completed discussion")
    void ownerContinues() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doAnswer(inv -> {
            inv.getArgument(2, GroupDiscussionEventListener.class)
                    .onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, "round two"));
            return null;
        }).when(groups).continueDiscussion(eq("gc-1"), eq("and now?"), any());
        threads.run(THREAD, "g", USER, "and now?", posted::add);
        verifyNoStart();
        assertEquals(List.of("**Synthesis**\nround two"), posted);
        assertEquals(1, runs("continued"));
    }

    @Test
    @DisplayName("someone else's discussion is not continued")
    void othersCannotContinue() throws Exception {
        linked("g", "discord:999999999999999999", GroupConversationState.COMPLETED);
        threads.run(THREAD, "g", USER, "hijack", posted::add);
        verify(groups, never()).continueDiscussion(anyString(), anyString(), any());
        verifyNoStart();
        assertEquals(List.of(DiscordGroupThreads.NOT_YOURS), posted);
        assertEquals("gc-1", mapping.get(THREAD));
    }

    @Test
    @DisplayName("a discussion still running or waiting for a person is not split")
    void runningIsNotSplit() throws Exception {
        for (var state : List.of(GroupConversationState.IN_PROGRESS, GroupConversationState.AWAITING_APPROVAL,
                GroupConversationState.AWAITING_HUMAN_INPUT, GroupConversationState.SYNTHESIZING)) {
            posted.clear();
            linked("g", USER, state);
            threads.run(THREAD, "g", USER, "and now?", posted::add);
            assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), posted, state.name());
        }
        verify(groups, never()).continueDiscussion(anyString(), anyString(), any());
        verifyNoStart();
    }

    @Test
    @DisplayName("a discussion that ended without completing is replaced, not reported as running")
    void terminalIsReplaced() throws Exception {
        for (var state : List.of(GroupConversationState.FAILED, GroupConversationState.CANCELLED, GroupConversationState.REJECTED,
                GroupConversationState.CLOSED)) {
            linked("g", USER, state);
            threads.run(THREAD, "g", USER, "retry", posted::add);
            assertEquals("gc-new", mapping.get(THREAD), state.name());
        }
        assertEquals(4, runs("started"));
        assertTrue(posted.stream().noneMatch(DiscordGroupThreads.STILL_RUNNING::equals));
    }

    @Test
    @DisplayName("a link to another group's discussion is replaced")
    void otherGroupIsReplaced() throws Exception {
        linked("other-group", USER, GroupConversationState.COMPLETED);
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups, never()).continueDiscussion(anyString(), anyString(), any());
        verify(groups).startAndDiscussAsync(eq("g"), eq("q"), eq(USER), any());
    }

    @Test
    void aGoneDiscussionIsReplaced() throws Exception {
        mapping.put(THREAD, "gc-1");
        doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(groups).readGroupConversation("gc-1");
        threads.run(THREAD, "g", USER, "fresh", posted::add);
        assertEquals("gc-new", mapping.get(THREAD));
    }

    @Test
    @DisplayName("a continuation that runs and fails is reported once, by the listener, not as busy")
    void continuationFailureIsNotBusy() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doThrow(new IGroupConversationService.GroupExecutionException("boom")).when(groups).continueDiscussion(eq("gc-1"), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertTrue(posted.isEmpty(), posted.toString());
        assertEquals(1, runs("failed"));
        assertEquals(0, runs("busy"));
    }

    @Test
    void aContinuationRaceIsBusy() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doThrow(new IGroupConversationService.GroupDiscussionException("not COMPLETED")).when(groups).continueDiscussion(eq("gc-1"),
                anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), posted);
    }

    @Test
    @DisplayName("a continuation longer than the timeout is reported and keeps running")
    void continuationTimeout() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        var release = new CountDownLatch(1);
        doAnswer(inv -> {
            release.await();
            return null;
        }).when(groups).continueDiscussion(eq("gc-1"), anyString(), any());
        var quick = new DiscordGroupThreads(groups, cache, null, new DiscordMetrics(meters), 0);
        quick.run(THREAD, "g", USER, "q", posted::add);
        release.countDown();
        assertEquals(List.of(DiscordGroupThreads.TOOK_TOO_LONG.formatted(0)), posted);
        assertEquals(1, runs("timeout"));
        quick.shutdown();
    }

    @Test
    void aStartFailureIsReported() throws Exception {
        doThrow(new IGroupConversationService.GroupDiscussionException("no such group")).when(groups)
                .startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreads.START_FAILED), posted);
        assertTrue(mapping.isEmpty());
        assertEquals(1, runs("start_failed"));
    }

    @Test
    @DisplayName("a started discussion that does not stop in time is reported and keeps running")
    void startTimeout() throws Exception {
        doReturn(conversation("gc-2", "g", USER, GroupConversationState.IN_PROGRESS)).when(groups)
                .startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        var quick = new DiscordGroupThreads(groups, cache, null, new DiscordMetrics(meters), 0);
        quick.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreads.TOOK_TOO_LONG.formatted(0)), posted);
        quick.shutdown();
    }

    @Test
    @DisplayName("the thread is claimed before the start: a second first command waits and starts nothing")
    void aClaimedThreadIsNotStartedTwice() throws Exception {
        doAnswer(inv -> {
            // While this start is under way, a second command arrives in the thread.
            threads.run(THREAD, "g", "discord:999999999999999999", "me too", posted::add);
            inv.getArgument(3, GroupDiscussionEventListener.class).onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, ""));
            return conversation("gc-new", "g", USER, GroupConversationState.IN_PROGRESS);
        }).when(groups).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        assertEquals(DiscordGroupThreads.STILL_RUNNING, posted.getFirst());
        assertEquals("gc-new", mapping.get(THREAD));
    }

    @Test
    @DisplayName("two commands that both read an empty link: only the one whose claim lands starts a discussion")
    void theClaimItselfDecidesARace() throws Exception {
        doReturn(null).when(cache).get(any()); // both read the link before either claimed it
        var nested = new AtomicBoolean();
        doAnswer(inv -> {
            if (nested.compareAndSet(false, true)) {
                threads.run(THREAD, "g", "discord:999999999999999999", "me too", posted::add);
            }
            inv.getArgument(3, GroupDiscussionEventListener.class).onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, ""));
            return conversation("gc-new", "g", USER, GroupConversationState.IN_PROGRESS);
        }).when(groups).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        assertEquals(DiscordGroupThreads.STILL_RUNNING, posted.getFirst());
    }

    @Test
    @DisplayName("a claim its node never swapped for a discussion is given up after a while")
    void aStaleClaimIsGivenUp() throws Exception {
        mapping.put(THREAD, DiscordGroupThreads.CLAIM_PREFIX + "0:abandoned");
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals("gc-new", mapping.get(THREAD));
        assertEquals(1, runs("started"));
    }

    @Test
    @DisplayName("a stale claim another node took over first is not taken over again")
    void aStaleClaimIsTakenOverOnce() throws Exception {
        String stale = DiscordGroupThreads.CLAIM_PREFIX + "0:abandoned";
        // This node read the stale claim; another node has since replaced it with its
        // own.
        mapping.put(THREAD, DiscordGroupThreads.CLAIM_PREFIX + "9999999999999:fresh");
        doReturn(stale).when(cache).get(THREAD);
        // The shared cache's remove(key, value) compares against a read, then deletes
        // unconditionally: it would clear the other node's fresh claim.
        doAnswer(inv -> stale.equals(inv.getArgument(1)) && mapping.remove(inv.getArgument(0)) != null).when(cache).remove(any(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verifyNoStart();
        assertEquals(DiscordGroupThreads.STILL_RUNNING, posted.getFirst());
    }

    @Test
    @DisplayName("a target change does not abandon a discussion that is still going")
    void aTargetChangeKeepsARunningDiscussion() throws Exception {
        linked("other-group", USER, GroupConversationState.AWAITING_APPROVAL);
        threads.run(THREAD, "g", USER, "q", posted::add);
        verifyNoStart();
        assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), posted);
        assertEquals("gc-1", mapping.get(THREAD));
    }
}
