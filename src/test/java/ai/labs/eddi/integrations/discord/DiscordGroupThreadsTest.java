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
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.groups.budget.TeamBudgetRefusedException;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupErrorEvent;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupCompleteEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        // the primary read answers as the plain read unless a test says otherwise
        doAnswer(inv -> groups.readGroupConversation(inv.getArgument(0))).when(groups).readGroupConversationFromPrimary(any());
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
    @DisplayName("a continuation whose claim cannot be read back is counted as cluster_unavailable, not failed")
    void anUnreadableClaimIsAClusterOutage() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doAnswer(inv -> {
            String value = mapping.get(inv.getArgument(0));
            if (value != null && value.startsWith(DiscordGroupThreads.CLAIM_PREFIX)) {
                throw new ClusterUnavailableException("NATS is down (test)");
            }
            return value;
        }).when(cache).get(any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(1, runs("cluster_unavailable"));
        assertEquals(0, runs("failed"));
        assertEquals(List.of(DiscordGroupThreads.CLUSTER_UNAVAILABLE), posted);
    }

    @Test
    @DisplayName("a continuation refused before it ran (no listener callback) is reported once, not as busy")
    void continuationFailureIsNotBusy() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doThrow(new IGroupConversationService.GroupExecutionException("no phases")).when(groups).continueDiscussion(eq("gc-1"), anyString(),
                any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreadListener.FAILED_NOTICE), posted);
        assertEquals(1, runs("failed"));
        assertEquals(0, runs("busy"));
        assertEquals("gc-1", mapping.get(THREAD), "the continuation's claim is swapped back");
    }

    @Test
    @DisplayName("a continuation that ran and failed, reported by the listener already, is not reported twice")
    void aReportedContinuationFailureIsNotRepeated() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doAnswer(inv -> {
            inv.getArgument(2, GroupDiscussionEventListener.class).onGroupError(new GroupErrorEvent("boom"));
            throw new IGroupConversationService.GroupExecutionException("boom");
        }).when(groups).continueDiscussion(eq("gc-1"), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreadListener.FAILED_NOTICE), posted);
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
    void aContinuationThatLostItsEmailGateSaysWhy() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doThrow(new IGroupConversationService.GroupEmailGateLostException()).when(groups).continueDiscussion(eq("gc-1"), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of("⚠️ " + IGroupConversationService.GroupEmailGateLostException.MESSAGE), posted);
    }

    @Test
    @DisplayName("a continuation longer than the timeout is reported and keeps running")
    void continuationTimeout() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        doAnswer(inv -> {
            release.await();
            finished.countDown();
            return null;
        }).when(groups).continueDiscussion(eq("gc-1"), anyString(), any());
        var quick = new DiscordGroupThreads(groups, cache, null, new DiscordMetrics(meters), 0);
        try {
            quick.run(THREAD, "g", USER, "q", posted::add);
            assertEquals(List.of(DiscordGroupThreads.TOOK_TOO_LONG.formatted(0)), posted);
            assertEquals(1, runs("timeout"));
            assertTrue(mapping.get(THREAD).startsWith(DiscordGroupThreads.CLAIM_PREFIX), "the round still holds the thread");
            release.countDown();
            assertTrue(finished.await(5, TimeUnit.SECONDS), "the round runs on after the notice");
            for (int i = 0; i < 100 && !"gc-1".equals(mapping.get(THREAD)); i++) {
                Thread.sleep(20);
            }
            assertEquals("gc-1", mapping.get(THREAD), "and gives the thread back when it ends");
        } finally {
            release.countDown();
            quick.shutdown();
        }
    }

    @Test
    void aStartFailureIsReported() throws Exception {
        doThrow(new IGroupConversationService.GroupDiscussionException("no such group")).when(groups)
                .startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreads.START_FAILED), posted);
        assertEquals(DiscordGroupThreads.RELEASED, mapping.get(THREAD), "the claim is released");
        assertTrue(threads.staleClaim(DiscordGroupThreads.RELEASED), "and the next command takes it over");
        threads.run(THREAD, "g", USER, "again", posted::add);
        assertEquals(2, runs("start_failed"), "taken over, not refused as busy");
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
        // Both read the link before either claimed it: the first reads of the outer and
        // of the nested command see it empty; the outer one's look before launching
        // (the second read) sees its own claim.
        var reads = new AtomicInteger();
        doAnswer(inv -> {
            int n = reads.incrementAndGet();
            return n == 1 || n == 3 ? null : mapping.get(inv.<String>getArgument(0));
        }).when(cache).get(any());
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

    @Test
    @DisplayName("while the shared links cannot be reached, the command is refused and starts nothing")
    void aDegradedCacheRefuses() throws Exception {
        doThrow(new ClusterUnavailableException("NATS is down (test)")).when(cache).get(any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verifyNoStart();
        assertEquals(List.of(DiscordGroupThreads.CLUSTER_UNAVAILABLE), posted);
        assertEquals(1, runs("cluster_unavailable"));

        posted.clear();
        doReturn(null).when(cache).get(any());
        doThrow(new ClusterUnavailableException("NATS is down (test)")).when(cache).putIfAbsent(any(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verifyNoStart();
        assertEquals(List.of(DiscordGroupThreads.CLUSTER_UNAVAILABLE), posted);
    }

    @Test
    @DisplayName("a start so slow that another command took the thread over cancels the discussion it started")
    void aSupersededStartCancelsItsDiscussion() throws Exception {
        String other = DiscordGroupThreads.CLAIM_PREFIX + "9999999999999:other-node";
        doAnswer(inv -> {
            // The claim went stale while this start ran, and another node took it over.
            mapping.put(THREAD, other);
            return conversation("gc-slow", "g", USER, GroupConversationState.IN_PROGRESS);
        }).when(groups).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups).cancelDiscussion("gc-slow", ControlSignal.CANCEL_IMMEDIATE);
        assertEquals(other, mapping.get(THREAD), "the other command's claim stays");
        assertEquals(1, runs("superseded"));
        assertEquals(0, runs("started"));
    }

    @Test
    @DisplayName("a failed start releases only its own claim, not one that replaced it")
    void aFailedStartKeepsAClaimThatReplacedItsOwn() throws Exception {
        String other = DiscordGroupThreads.CLAIM_PREFIX + "9999999999999:other-node";
        doAnswer(inv -> {
            mapping.put(THREAD, other);
            throw new IGroupConversationService.GroupDiscussionException("no such group");
        }).when(groups).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(other, mapping.get(THREAD));
        assertEquals(List.of(DiscordGroupThreads.START_FAILED), posted);
    }

    @Test
    @DisplayName("a round in progress holds the thread: a command that would replace its discussion waits")
    void aContinuationIsSerializedWithReplacement() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        var during = new CopyOnWriteArrayList<String>();
        doAnswer(inv -> {
            // The thread's target changed to another group while this round runs: the
            // discussion would be replaced, were the thread not claimed.
            threads.run(THREAD, "other-group", USER, "replace it", during::add);
            return null;
        }).when(groups).continueDiscussion(eq("gc-1"), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), during);
        verifyNoStart();
        assertEquals("gc-1", mapping.get(THREAD));
    }

    @Test
    @DisplayName("a stale continuation claim is judged by the discussion it names, not taken over")
    void aStaleContinuationClaimIsJudged() throws Exception {
        linked("g", USER, GroupConversationState.IN_PROGRESS);
        mapping.put(THREAD, DiscordGroupThreads.CLAIM_PREFIX + "0:abandoned:gc-1");
        threads.run(THREAD, "other-group", USER, "q", posted::add);
        verifyNoStart();
        assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), posted);

        posted.clear();
        doReturn(conversation("gc-1", "g", USER, GroupConversationState.COMPLETED)).when(groups).readGroupConversation("gc-1");
        threads.run(THREAD, "g", USER, "again", posted::add);
        verify(groups).continueDiscussion(eq("gc-1"), eq("again"), any());
        assertEquals("gc-1", mapping.get(THREAD));
    }

    @Test
    @DisplayName("the links fail closed in a cluster and sit far below their single-node cap")
    void theLinkCacheIsFailClosedAndSized() {
        assertTrue(CacheFactory.failsClosed(CacheFactory.DISCORD_GROUP_THREADS));
        assertEquals(100_000L, CacheFactory.maximumSizeFor(CacheFactory.DISCORD_GROUP_THREADS, DiscordGroupThreads.MAPPING_TTL));
        // The thread's target lock is the same kind of state: a node-local copy could
        // give
        // another node's command a different target for the same thread.
        assertTrue(CacheFactory.failsClosed(CacheFactory.DISCORD_THREAD_TARGETS));
        assertEquals(100_000L, CacheFactory.maximumSizeFor(CacheFactory.DISCORD_THREAD_TARGETS, DiscordGroupThreads.MAPPING_TTL));
    }

    @Test
    @DisplayName("a discussion whose start lost the thread says nothing in it, even what it posted before the takeover was seen")
    void aSupersededStartIsSilent() throws Exception {
        String other = DiscordGroupThreads.CLAIM_PREFIX + "9999999999999:other-node";
        doAnswer(inv -> {
            // The discussion is already running and posting when the takeover is found.
            inv.getArgument(3, GroupDiscussionEventListener.class)
                    .onGroupComplete(new GroupCompleteEvent(GroupConversationState.COMPLETED, "from the loser"));
            mapping.put(THREAD, other);
            return conversation("gc-slow", "g", USER, GroupConversationState.IN_PROGRESS);
        }).when(groups).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups).cancelDiscussion("gc-slow", ControlSignal.CANCEL_IMMEDIATE);
        assertEquals(List.of(), posted, "the losing discussion must not speak in the thread");
    }

    @Test
    @DisplayName("a start whose claim was taken over before it launched launches nothing")
    void aStartHeldUpBeforeLaunchDoesNotLaunch() throws Exception {
        String other = DiscordGroupThreads.CLAIM_PREFIX + "9999999999999:other-node";
        // Read once to find the thread free, then the other node's claim stands there.
        doReturn(null, other).when(cache).get(any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verifyNoStart();
        assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), posted);
        assertEquals(1, runs("superseded"));
    }

    @Test
    @DisplayName("a continuation whose claim was taken over before the round began does not continue the discussion")
    void aFencedContinuationDoesNotContinue() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        String other = DiscordGroupThreads.CLAIM_PREFIX + "9999999999999:other-node";
        doAnswer(inv -> {
            boolean swapped = mapping.replace(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            if (swapped && "gc-1".equals(inv.getArgument(1))) {
                // The round is delayed; its claim goes stale and a command for another
                // group takes the thread over before the service is reached.
                mapping.put(THREAD, other);
            }
            return swapped;
        }).when(cache).replace(any(), any(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups, never()).continueDiscussion(anyString(), anyString(), any());
        assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), posted);
        assertEquals(other, mapping.get(THREAD), "the other command's claim stays");
        assertEquals(1, runs("superseded"));
        assertEquals(0, runs("continued"));
    }

    @Test
    void aClaimNamesItsDiscussionOnlyForAContinuation() {
        assertNull(DiscordGroupThreads.claimedDiscussion(DiscordGroupThreads.CLAIM_PREFIX + "1:uuid"));
        assertNull(DiscordGroupThreads.claimedDiscussion(DiscordGroupThreads.CLAIM_PREFIX + "abandoned"));
        assertEquals("gc-1", DiscordGroupThreads.claimedDiscussion(DiscordGroupThreads.CLAIM_PREFIX + "1:uuid:gc-1"));
    }

    @Test
    @DisplayName("a discussion that went back to waiting while a replacement held the link keeps the thread")
    void aReplacementRechecksTheDiscussionAfterTakingTheLink() throws Exception {
        // Read as COMPLETED (another group's, so the verdict is REPLACE) before the
        // claim; by the time the claim is held, a continuation has paused it for a
        // reviewer and restored the same discussion id, so the compare-and-set still
        // landed. The second read decides.
        mapping.put(THREAD, "gc-1");
        doReturn(conversation("gc-1", "other-group", USER, GroupConversationState.COMPLETED)).when(groups).readGroupConversation("gc-1");
        // the replica keeps showing COMPLETED; only the primary knows it is waiting
        doReturn(conversation("gc-1", "other-group", USER, GroupConversationState.AWAITING_APPROVAL)).when(groups)
                .readGroupConversationFromPrimary("gc-1");
        threads.run(THREAD, "g", USER, "q", posted::add);
        verifyNoStart();
        assertEquals("gc-1", mapping.get(THREAD), "the link of the waiting discussion is put back");
        assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), posted);
        assertEquals(1, runs("busy"));
        assertEquals(0, runs("started"));
    }

    @Test
    @DisplayName("when the link cannot be put back during an outage, the replacement's claim still names the waiting discussion")
    void aFailedRestoreKeepsTheOldDiscussionReachable() throws Exception {
        mapping.put(THREAD, "gc-1");
        doReturn(conversation("gc-1", "other-group", USER, GroupConversationState.COMPLETED)).when(groups).readGroupConversation("gc-1");
        // the replica keeps showing COMPLETED; only the primary knows it is waiting
        doReturn(conversation("gc-1", "other-group", USER, GroupConversationState.AWAITING_APPROVAL)).when(groups)
                .readGroupConversationFromPrimary("gc-1");
        doAnswer(inv -> {
            if ("gc-1".equals(inv.getArgument(2))) {
                throw new ClusterUnavailableException("NATS is down (test)");
            }
            return mapping.replace(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
        }).when(cache).replace(any(), any(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verifyNoStart();
        String left = mapping.get(THREAD);
        assertEquals(true, left.startsWith(DiscordGroupThreads.CLAIM_PREFIX), "the claim is still in the mapping");
        assertEquals("gc-1", DiscordGroupThreads.claimedDiscussion(left), "and it names the discussion that was replaced");
        assertEquals(List.of(DiscordGroupThreads.STILL_RUNNING), posted);
    }

    @Test
    @DisplayName("a replacement whose discussion is still finished after the claim replaces it, as before")
    void aReplacementStillHappensWhenNothingChanged() throws Exception {
        linked("other-group", USER, GroupConversationState.COMPLETED);
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups).startAndDiscussAsync(eq("g"), eq("q"), eq(USER), any());
        assertEquals("gc-new", mapping.get(THREAD));
    }

    @Test
    @DisplayName("a link write that was applied but whose reply was lost does not cancel the discussion it links")
    void aLostReplyOfAnAppliedLinkKeepsTheDiscussion() throws Exception {
        doAnswer(inv -> {
            boolean replaced = mapping.replace(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            if ("gc-new".equals(inv.getArgument(2))) {
                throw new ClusterUnavailableException("the reply was lost (test)");
            }
            return replaced;
        }).when(cache).replace(any(), any(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups, never()).cancelDiscussion(anyString(), any());
        assertEquals("gc-new", mapping.get(THREAD), "the thread still names the discussion");
        assertEquals(1, runs("started"));
    }

    @Test
    @DisplayName("a lost reply whose read-back finds a follow-up's claim on the discussion does not cancel it")
    void aFollowUpClaimOnTheDiscussionProvesTheLink() throws Exception {
        doAnswer(inv -> {
            mapping.replace(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            if ("gc-new".equals(inv.getArgument(2))) {
                // the follow-up claimed the thread before the lost reply was noticed
                mapping.put(THREAD, DiscordGroupThreads.CLAIM_PREFIX + "1:uuid:gc-new");
                throw new ClusterUnavailableException("the reply was lost (test)");
            }
            return true;
        }).when(cache).replace(any(), any(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups, never()).cancelDiscussion(anyString(), any());
        assertTrue(posted.stream().anyMatch(m -> m.contains("answer")), "the first round's synthesis is kept: " + posted);
        assertFalse(posted.contains(DiscordGroupThreads.CLUSTER_UNAVAILABLE), "and no outage notice replaces it: " + posted);
    }

    @Test
    @DisplayName("a refusal for the month's budget is said as such, not as a discussion still running")
    void aBudgetRefusalIsNotBusy() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doThrow(new TeamBudgetRefusedException("budget 12.34 spent", "exhausted", null)).when(groups).continueDiscussion(eq("gc-1"),
                anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreads.BUDGET_REFUSED), posted);
        assertEquals(1, runs("budget_refused"));
    }

    @Test
    @DisplayName("a continuation that fails after the caller stopped waiting still tells the thread")
    void aLateFailureIsReported() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        var release = new CountDownLatch(1);
        doAnswer(inv -> {
            release.await();
            throw new IGroupConversationService.GroupExecutionException("failed before the listener was called");
        }).when(groups).continueDiscussion(eq("gc-1"), anyString(), any());
        var quick = new DiscordGroupThreads(groups, cache, null, new DiscordMetrics(meters), 0);
        try {
            quick.run(THREAD, "g", USER, "q", posted::add);
            assertEquals(List.of(DiscordGroupThreads.TOOK_TOO_LONG.formatted(0)), posted);
            release.countDown();
            for (int i = 0; i < 100 && (posted.size() < 2 || runs("failed") < 1); i++) {
                Thread.sleep(20);
            }
            assertEquals(List.of(DiscordGroupThreads.TOOK_TOO_LONG.formatted(0), DiscordGroupThreadListener.FAILED_NOTICE), posted);
            assertEquals(1, runs("failed"));
        } finally {
            release.countDown();
            quick.shutdown();
        }
    }

    @Test
    @DisplayName("linkedDiscussionActive: running and unreadable discussions are active, stopped and absent ones are not")
    void linkedDiscussionActive() throws Exception {
        assertFalse(threads.linkedDiscussionActive(THREAD), "no link");
        linked("g", USER, GroupConversationState.AWAITING_APPROVAL);
        assertTrue(threads.linkedDiscussionActive(THREAD));
        linked("g", USER, GroupConversationState.COMPLETED);
        assertFalse(threads.linkedDiscussionActive(THREAD));
        doThrow(new IResourceStore.ResourceStoreException("down")).when(groups).readGroupConversationFromPrimary("gc-1");
        assertTrue(threads.linkedDiscussionActive(THREAD), "unknown state counts as active");
        mapping.put(THREAD, DiscordGroupThreads.CLAIM_PREFIX + "1:uuid");
        assertTrue(threads.linkedDiscussionActive(THREAD), "a start under way");
    }

    @Test
    @DisplayName("a link write whose outcome cannot be read back does not cancel the discussion either")
    void anUnreadableLinkIsNotCancelled() throws Exception {
        AtomicBoolean linking = new AtomicBoolean();
        doAnswer(inv -> {
            if ("gc-new".equals(inv.getArgument(2))) {
                linking.set(true);
                throw new ClusterUnavailableException("NATS is down (test)");
            }
            return mapping.replace(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
        }).when(cache).replace(any(), any(), any());
        doAnswer(inv -> {
            if (linking.get()) {
                throw new ClusterUnavailableException("NATS is down (test)");
            }
            return mapping.get(inv.getArgument(0));
        }).when(cache).get(any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups, never()).cancelDiscussion(anyString(), any());
        assertEquals(List.of(DiscordGroupThreads.CLUSTER_UNAVAILABLE), posted);
    }

    @Test
    @DisplayName("a replacement start that fails puts the previous discussion's link back")
    void aFailedReplacementKeepsThePreviousLink() throws Exception {
        linked("other-group", USER, GroupConversationState.COMPLETED);
        doThrow(new IGroupConversationService.GroupDiscussionException("no such group")).when(groups)
                .startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        assertEquals(List.of(DiscordGroupThreads.START_FAILED), posted);
        assertEquals("gc-1", mapping.get(THREAD), "the thread keeps the discussion it had, not an empty release");
    }

    @Test
    @DisplayName("a cache outage while linking a started discussion says so, and cancels what it started")
    void anOutageWhileLinkingIsReported() throws Exception {
        doAnswer(inv -> {
            if ("gc-new".equals(inv.getArgument(2))) {
                throw new ClusterUnavailableException("NATS is down (test)");
            }
            return mapping.replace(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
        }).when(cache).replace(any(), any(), any());
        threads.run(THREAD, "g", USER, "q", posted::add);
        verify(groups).cancelDiscussion("gc-new", ControlSignal.CANCEL_IMMEDIATE);
        assertEquals(List.of(DiscordGroupThreads.CLUSTER_UNAVAILABLE), posted, "the discussion's own output is dropped, the outage is not");
        assertEquals(1, runs("cluster_unavailable"));
        assertEquals(0, runs("started"));
    }

    @Test
    @DisplayName("while the backlog is sent, a reply that arrives joins the queue behind it")
    void theGateDrainsInOrder() throws Exception {
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch inHeader = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var gate = new DiscordGroupThreads.GatedPoster(text -> {
            if (text.equals("header")) {
                inHeader.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            order.add(text);
        });
        gate.post("header");
        Thread opener = new Thread(gate::open);
        opener.start();
        assertTrue(inHeader.await(5, TimeUnit.SECONDS));
        // A speaker's callback, on another thread, while the header is being sent.
        gate.post("reply");
        assertEquals(List.of(), order, "nothing overtakes the header");
        release.countDown();
        opener.join(5000);
        assertEquals(List.of("header", "reply"), order);
        gate.post("later");
        assertEquals(List.of("header", "reply", "later"), order, "once drained the gate is open");
    }

    @Test
    @DisplayName("a discard while the backlog is being sent drops the rest of it")
    void discardStopsTheDrain() throws Exception {
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch inFirst = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var gate = new DiscordGroupThreads.GatedPoster(text -> {
            if (text.equals("one")) {
                inFirst.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            order.add(text);
        });
        gate.post("one");
        gate.post("two");
        Thread opener = new Thread(gate::open);
        opener.start();
        assertTrue(inFirst.await(5, TimeUnit.SECONDS));
        gate.discard();
        release.countDown();
        opener.join(5000);
        assertEquals(List.of("one"), order);
    }

    @Test
    @DisplayName("a shared-state outage after the claim is reported as such, not as another command owning the discussion")
    void anOutageAfterTheClaimIsNotATakeover() throws Exception {
        linked("g", USER, GroupConversationState.COMPLETED);
        doAnswer(inv -> {
            String value = mapping.get(inv.<String>getArgument(0));
            if (value != null && value.startsWith(DiscordGroupThreads.CLAIM_PREFIX)) {
                throw new ClusterUnavailableException("NATS is down (test)");
            }
            return value;
        }).when(cache).get(any());
        threads.run(THREAD, "g", USER, "and now?", posted::add);
        verify(groups, never()).continueDiscussion(anyString(), anyString(), any());
        assertEquals(List.of(DiscordGroupThreads.CLUSTER_UNAVAILABLE), posted);
        assertEquals(0, runs("superseded"));
    }

    @Test
    @DisplayName("a link not found on a secondary is confirmed on the primary before the thread counts as unlinked")
    void linkedGroupIdConfirmsOnThePrimary() throws Exception {
        mapping.put(THREAD, "gc-1");
        doThrow(new IResourceStore.ResourceNotFoundException("lagging secondary")).when(groups).readGroupConversation("gc-1");
        doReturn(conversation("gc-1", "g-linked", USER, GroupConversationState.COMPLETED)).when(groups).readGroupConversationFromPrimary("gc-1");
        assertEquals(Optional.of("g-linked"), threads.linkedGroupId(THREAD));
        doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(groups).readGroupConversationFromPrimary("gc-1");
        assertEquals(Optional.empty(), threads.linkedGroupId(THREAD), "absence confirmed on the primary");
    }

    @Test
    @DisplayName("the group a thread's link names, for routing a follow-up after the target lock expired")
    void linkedGroupId() throws Exception {
        assertEquals(Optional.empty(), threads.linkedGroupId(THREAD));
        linked("g-linked", USER, GroupConversationState.COMPLETED);
        assertEquals(Optional.of("g-linked"), threads.linkedGroupId(THREAD));
        mapping.put(THREAD, DiscordGroupThreads.CLAIM_PREFIX + "1:uuid");
        assertEquals(Optional.empty(), threads.linkedGroupId(THREAD), "a start under way has no discussion yet");
        mapping.put(THREAD, DiscordGroupThreads.CLAIM_PREFIX + "1:uuid:gc-1");
        assertEquals(Optional.of("g-linked"), threads.linkedGroupId(THREAD), "a continuation's claim names its discussion");
        doThrow(new ClusterUnavailableException("NATS is down (test)")).when(cache).get(any());
        assertThrows(ClusterUnavailableException.class, () -> threads.linkedGroupId(THREAD),
                "an unreadable link is not an absent one: the caller refuses instead of routing to the default target");
    }
}
