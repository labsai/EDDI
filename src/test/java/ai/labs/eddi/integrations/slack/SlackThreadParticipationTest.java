/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter.ResolvedTarget;
import ai.labs.eddi.integrations.channels.ObserveGate;
import ai.labs.eddi.integrations.slack.hitl.InMemorySlackApprovalRecordStore;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which Slack messages the bot answers.
 * <p>
 * The event shapes are those {@code slackprobe.py} posted to a live instance:
 * with {@code message.channels} subscribed (the setup guide asks for it), Slack
 * delivers every message of a channel, so a reply in a thread of humans reached
 * the model, and a message that mentioned the bot in mid-sentence got two
 * answers — one per event Slack sends for it.
 */
@DisplayName("Slack: which messages the bot answers")
class SlackThreadParticipationTest {

    private static final String CHANNEL = "C0REVIEW";
    private static final String BOT = "UBOT";
    private static final String SECRET = "secret-a";
    private static final String AGENT = "agent-A";
    private static final String GROUP = "group-G";
    /** The EDDI ids of the two Slack users in workspace T1. */
    private static final String ALICE = "slack:T1:U0ALICE";
    private static final String BOB = "slack:T1:U0BOB";
    private static final AtomicInteger IDS = new AtomicInteger();

    private ChannelTargetRouter router;
    private IConversationService conversationService;
    private IGroupConversationService groupService;
    private IUserConversationStore userConversationStore;
    private SlackWebApiClient slackApi;
    private SimpleMeterRegistry meters;
    private SlackEventHandler handler;
    private final Map<String, FakeCache<Object, Object>> caches = new ConcurrentHashMap<>();
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() throws Exception {
        router = mock(ChannelTargetRouter.class);
        conversationService = mock(IConversationService.class);
        groupService = mock(IGroupConversationService.class);
        userConversationStore = mock(IUserConversationStore.class);
        slackApi = mock(SlackWebApiClient.class);
        meters = new SimpleMeterRegistry();
        var cacheFactory = mock(ICacheFactory.class);
        doAnswer(inv -> caches.computeIfAbsent(inv.getArgument(0), k -> new FakeCache<>()))
                .when(cacheFactory).getCache(anyString(), any(Duration.class));
        handler = new SlackEventHandler(router, mock(ObserveGate.class), mock(ToolCostTracker.class), slackApi,
                conversationService, groupService, userConversationStore, cacheFactory,
                new SlackConfig(5, SlackConfig.DEFAULT_GROUP_COMPLETION_TIMEOUT_SECONDS, 1,
                        SlackConfig.DEFAULT_API_RETRY_BASE_MS),
                new InMemorySlackApprovalRecordStore(), mock(IUserMemoryStore.class), meters);
        when(conversationService.startConversation(any(), anyString(), anyString(), any()))
                .thenReturn(new ConversationResult("conv-new", URI.create("eddi://conv-new")));
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(6)).onComplete(answer("hello"));
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        when(slackApi.postMessage(anyString(), anyString(), any(), anyString())).thenReturn("1.1");

        integration = new ChannelIntegrationConfiguration();
        integration.setName("int-a");
        integration.setChannelType("slack");
        integration.setPlatformConfig(new HashMap<>(Map.of("signingSecret", SECRET, "botToken", "xoxb-a")));
        integration.setTargets(List.of(target()));
        when(router.integrationFor("slack", CHANNEL)).thenReturn(integration);
        // The events here come from U0ALICE, who also started every discussion unless a
        // test says otherwise.
        when(groupService.readGroupConversation(anyString())).thenReturn(startedBy(ALICE));
    }

    // ─── A thread locked to a group ───

    @Test
    @DisplayName("an unmentioned reply in a thread a group discussion started in continues that discussion, it starts no new one")
    void unmentionedReplyInAGroupThread_continuesTheDiscussion() throws Exception {
        var discussion = new GroupConversation();
        discussion.setId("gc-1");
        when(groupService.startAndDiscussAsync(eq(GROUP), anyString(), anyString(), any())).thenReturn(discussion);
        when(router.resolveTarget(eq("slack"), eq(CHANNEL), anyString()))
                .thenReturn(new ResolvedTarget(groupTarget(), "plan the launch", integration, null, null));
        var mention = mentionEvent("300.1", "300.1", "<@UBOT> plan the launch");
        mention.remove("thread_ts");

        handler.handleEventAsync(id(), mention, BOT, origin());
        verify(groupService, timeout(2000)).startAndDiscussAsync(eq(GROUP), eq("plan the launch"), anyString(), any());
        // The mapping is stored after the start call returns: wait for it, or the reply
        // can overtake it.
        waitFor(() -> "gc-1".equals(caches.get(SlackEventHandler.THREAD_DISCUSSIONS_CACHE)
                .get(SlackEventHandler.threadDiscussionKey("int-a", GROUP, CHANNEL, "300.1"))));

        when(router.resolveThreadTarget("slack", CHANNEL, "300.1")).thenReturn(lockedToGroup());
        handler.handleEventAsync(id(), threadReply("300.1", "300.5", "and the budget?"), BOT, origin());

        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-1"), eq("and the budget?"), any());
        verify(groupService, after(300).times(1)).startAndDiscussAsync(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a continued discussion keeps its event's concurrency slot until it finishes: another event is refused meanwhile")
    void continuationStaysInsideTheEventBound() throws Exception {
        var cacheFactory = mock(ICacheFactory.class);
        doAnswer(inv -> caches.computeIfAbsent(inv.getArgument(0), k -> new FakeCache<>()))
                .when(cacheFactory).getCache(anyString(), any(Duration.class));
        // One running event, no queue.
        handler = new SlackEventHandler(router, mock(ObserveGate.class), mock(ToolCostTracker.class), slackApi,
                conversationService, groupService, userConversationStore, cacheFactory,
                new SlackConfig(5, SlackConfig.DEFAULT_GROUP_COMPLETION_TIMEOUT_SECONDS, 1, SlackConfig.DEFAULT_API_RETRY_BASE_MS, 1, 0),
                new InMemorySlackApprovalRecordStore(), mock(IUserMemoryStore.class), meters);
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(groupService.continueDiscussion(eq("gc-9"), anyString(), any())).thenAnswer(inv -> {
            running.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        });
        // The discussion's mapping is seeded directly: starting it through a mention
        // would leave that event's worker holding the only slot for an unknown time.
        caches.get(SlackEventHandler.THREAD_DISCUSSIONS_CACHE)
                .put(SlackEventHandler.threadDiscussionKey("int-a", GROUP, CHANNEL, "900.1"), "gc-9");
        when(router.resolveThreadTarget("slack", CHANNEL, "900.1")).thenReturn(lockedToGroup());
        try {
            assertEquals(SlackEventHandler.Admission.ACCEPTED,
                    handler.handleEventAsync(id(), threadReply("900.1", "900.5", "and the budget?"), BOT, origin()));
            assertTrue(running.await(5, TimeUnit.SECONDS));

            assertEquals(SlackEventHandler.Admission.OVERLOADED,
                    handler.handleEventAsync(id(), threadReply("900.1", "900.6", "and the timeline?"), BOT, origin()));
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("a group thread whose discussion cannot take a follow-up now gets a notice, not a new discussion")
    void unmentionedReplyWhileTheDiscussionRuns_getsANotice() throws Exception {
        var discussion = new GroupConversation();
        discussion.setId("gc-2");
        when(groupService.startAndDiscussAsync(eq(GROUP), anyString(), anyString(), any())).thenReturn(discussion);
        when(groupService.continueDiscussion(eq("gc-2"), anyString(), any()))
                .thenThrow(new IGroupConversationService.GroupDiscussionException("Cannot continue: not COMPLETED"));
        when(router.resolveTarget(eq("slack"), eq(CHANNEL), anyString()))
                .thenReturn(new ResolvedTarget(groupTarget(), "plan the launch", integration, null, null));
        var mention = mentionEvent("400.1", "400.1", "<@UBOT> plan the launch");
        mention.remove("thread_ts");
        handler.handleEventAsync(id(), mention, BOT, origin());
        verify(groupService, timeout(2000)).startAndDiscussAsync(any(), any(), any(), any());
        waitFor(() -> "gc-2".equals(caches.get(SlackEventHandler.THREAD_DISCUSSIONS_CACHE)
                .get(SlackEventHandler.threadDiscussionKey("int-a", GROUP, CHANNEL, "400.1"))));

        when(router.resolveThreadTarget("slack", CHANNEL, "400.1")).thenReturn(lockedToGroup());
        handler.handleEventAsync(id(), threadReply("400.1", "400.5", "status?"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("400.1"), eq(SlackEventHandler.DISCUSSION_NOT_CONTINUABLE_TEXT));
        verify(groupService, after(300).times(1)).startAndDiscussAsync(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a group thread whose discussion lost its email gate says why, not \"reply again\"")
    void unmentionedReplyToADiscussionThatLostItsEmailGate_saysWhy() throws Exception {
        var discussion = new GroupConversation();
        discussion.setId("gc-3");
        when(groupService.startAndDiscussAsync(eq(GROUP), anyString(), anyString(), any())).thenReturn(discussion);
        when(groupService.continueDiscussion(eq("gc-3"), anyString(), any()))
                .thenThrow(new IGroupConversationService.GroupEmailGateLostException());
        when(router.resolveTarget(eq("slack"), eq(CHANNEL), anyString()))
                .thenReturn(new ResolvedTarget(groupTarget(), "plan the launch", integration, null, null));
        var mention = mentionEvent("410.1", "410.1", "<@UBOT> plan the launch");
        mention.remove("thread_ts");
        handler.handleEventAsync(id(), mention, BOT, origin());
        verify(groupService, timeout(2000)).startAndDiscussAsync(any(), any(), any(), any());
        waitFor(() -> "gc-3".equals(caches.get(SlackEventHandler.THREAD_DISCUSSIONS_CACHE)
                .get(SlackEventHandler.threadDiscussionKey("int-a", GROUP, CHANNEL, "410.1"))));

        when(router.resolveThreadTarget("slack", CHANNEL, "410.1")).thenReturn(new ResolvedTarget(groupTarget(), null, integration, null, null));
        handler.handleEventAsync(id(), threadReply("410.1", "410.5", "status?"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("410.1"),
                eq("⚠️ " + IGroupConversationService.GroupEmailGateLostException.MESSAGE));
        verify(groupService, after(300).times(1)).startAndDiscussAsync(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a reply signed for another integration cannot continue a discussion the previous integration of the channel started")
    void replacedIntegration_cannotContinueThePreviousDiscussion() throws Exception {
        var first = new GroupConversation();
        first.setId("gc-old");
        var second = new GroupConversation();
        second.setId("gc-new");
        when(groupService.startAndDiscussAsync(eq(GROUP), anyString(), anyString(), any())).thenReturn(first, second);
        when(router.resolveTarget(eq("slack"), eq(CHANNEL), anyString()))
                .thenReturn(new ResolvedTarget(groupTarget(), "plan the launch", integration, null, null));
        var mention = mentionEvent("600.1", "600.1", "<@UBOT> plan the launch");
        mention.remove("thread_ts");
        handler.handleEventAsync(id(), mention, BOT, origin());
        verify(groupService, timeout(2000)).startAndDiscussAsync(any(), any(), any(), any());
        waitFor(() -> "gc-old".equals(caches.get(SlackEventHandler.THREAD_DISCUSSIONS_CACHE)
                .get(SlackEventHandler.threadDiscussionKey("int-a", GROUP, CHANNEL, "600.1"))));

        var replacement = new ChannelIntegrationConfiguration();
        replacement.setName("int-b");
        replacement.setChannelType("slack");
        replacement.setPlatformConfig(new HashMap<>(Map.of("signingSecret", SECRET, "botToken", "xoxb-b")));
        replacement.setTargets(List.of(groupTarget()));
        when(router.integrationFor("slack", CHANNEL)).thenReturn(replacement);
        when(router.resolveThreadTarget("slack", CHANNEL, "600.1")).thenReturn(new ResolvedTarget(groupTarget(), null, replacement, null, null));
        handler.handleEventAsync(id(), threadReply("600.1", "600.5", "and the budget?"), BOT, origin());

        verify(groupService, timeout(2000).times(2)).startAndDiscussAsync(any(), any(), any(), any());
        verify(groupService, never()).continueDiscussion(eq("gc-old"), anyString(), any());
    }

    @Test
    @DisplayName("a continuation that finds its discussion deleted removes only its own mapping, not a newer discussion's")
    void deletedDiscussionDoesNotRemoveASuccessorsMapping() throws Exception {
        var discussion = new GroupConversation();
        discussion.setId("gc-old");
        when(groupService.startAndDiscussAsync(eq(GROUP), anyString(), anyString(), any())).thenReturn(discussion);
        when(router.resolveTarget(eq("slack"), eq(CHANNEL), anyString()))
                .thenReturn(new ResolvedTarget(groupTarget(), "plan the launch", integration, null, null));
        var mention = mentionEvent("700.1", "700.1", "<@UBOT> plan the launch");
        mention.remove("thread_ts");
        handler.handleEventAsync(id(), mention, BOT, origin());
        verify(groupService, timeout(2000)).startAndDiscussAsync(any(), any(), any(), any());

        var cache = caches.get(SlackEventHandler.THREAD_DISCUSSIONS_CACHE);
        var key = SlackEventHandler.threadDiscussionKey("int-a", GROUP, CHANNEL, "700.1");
        waitFor(() -> "gc-old".equals(cache.get(key)));
        doAnswer(inv -> {
            // A mention started a successor while this continuation was queued.
            cache.put(key, "gc-successor");
            throw new IResourceStore.ResourceNotFoundException("deleted");
        }).when(groupService).continueDiscussion(eq("gc-old"), anyString(), any());
        when(router.resolveThreadTarget("slack", CHANNEL, "700.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReply("700.1", "700.5", "status?"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("700.1"), eq(SlackEventHandler.DISCUSSION_NOT_CONTINUABLE_TEXT));
        assertEquals("gc-successor", cache.get(key));
    }

    @Test
    @DisplayName("a continuation whose mapping was replaced by a mention meanwhile continues the current discussion, not its predecessor")
    void supersededMapping_continuesTheCurrentDiscussion() throws Exception {
        var cache = caches.computeIfAbsent(SlackEventHandler.THREAD_DISCUSSIONS_CACHE, k -> new FakeCache<>());
        var key = SlackEventHandler.threadDiscussionKey("int-a", GROUP, CHANNEL, "950.1");
        cache.put(key, "gc-old");
        cache.afterNextGet = () -> cache.put(key, "gc-successor");
        when(router.resolveThreadTarget("slack", CHANNEL, "950.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReply("950.1", "950.5", "status?"), BOT, origin());

        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-successor"), eq("status?"), any());
        verify(groupService, never()).continueDiscussion(eq("gc-old"), anyString(), any());
    }

    @Test
    @DisplayName("a threaded direct message that mentions the bot starts a new discussion; one that does not continues the remembered one")
    void directMessageMention_startsANewDiscussion() throws Exception {
        var started = new GroupConversation();
        started.setId("gc-dm-new");
        when(groupService.startAndDiscussAsync(eq(GROUP), anyString(), anyString(), any())).thenReturn(started);
        var cache = caches.computeIfAbsent(SlackEventHandler.THREAD_DISCUSSIONS_CACHE, k -> new FakeCache<>());
        cache.put(SlackEventHandler.threadDiscussionKey("int-a", GROUP, "D0DM", "500.1"), "gc-dm-old");
        when(router.resolveThreadTarget("slack", "D0DM", "500.1")).thenReturn(lockedToGroup());
        var dmOrigin = new SlackEventHandler.EventOrigin("T1", "int-a", SECRET);

        var mention = dmReply("500.1", "500.5", "<@UBOT> start over");
        handler.handleEventAsync(id(), mention, BOT, dmOrigin);
        verify(groupService, timeout(2000)).startAndDiscussAsync(eq(GROUP), anyString(), anyString(), any());
        verify(groupService, never()).continueDiscussion(anyString(), anyString(), any());
        var dmKey = SlackEventHandler.threadDiscussionKey("int-a", GROUP, "D0DM", "500.1");
        waitFor(() -> "gc-dm-new".equals(cache.get(dmKey)));

        cache.put(SlackEventHandler.threadDiscussionKey("int-a", GROUP, "D0DM", "500.1"), "gc-dm-old");
        handler.handleEventAsync(id(), dmReply("500.1", "500.6", "and the budget?"), BOT, dmOrigin);
        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-dm-old"), eq("and the budget?"), any());
    }

    // ─── Only the person who started a discussion continues it ───

    @Test
    @DisplayName("another person's unmentioned reply in a discussion's thread runs nothing, posts nothing and extends nothing")
    void replyByAnotherPerson_isIgnoredSilently() throws Exception {
        var cache = threadDiscussion("920.1", "gc-1");
        when(router.resolveThreadTarget("slack", CHANNEL, "920.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReplyBy("U0BOB", "920.1", "920.5", "Carol, shall we meet at three?"), BOT, origin());

        // A round here would run the member agents as Alice, with her memory.
        verify(groupService, after(700).never()).continueDiscussion(any(), any(), any());
        verify(groupService, never()).startAndDiscussAsync(any(), any(), any(), any());
        // Two people talking to each other must not get a bot message per comment.
        verify(slackApi, never()).postMessage(any(), any(), any(), any());
        // Neither the discussion's record nor the thread lock lives longer because
        // somebody else wrote: were only the lock renewed, the record would end first
        // and the next comment would start a whole new discussion.
        assertEquals(0, cache.renewals.get());
        verify(router, never()).lockThreadTarget(any(), any(), any(), any());
        assertEquals("gc-1", cache.get(discussionKey("920.1")));
        // The reply was looked at, not lost on the way.
        verify(groupService).readGroupConversation("gc-1");
    }

    @Test
    @DisplayName("the starter's unmentioned reply continues the discussion and renews its record and the thread lock")
    void replyByTheStarter_continuesAndRenews() throws Exception {
        var cache = threadDiscussion("930.1", "gc-1");
        when(router.resolveThreadTarget("slack", CHANNEL, "930.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReplyBy("U0ALICE", "930.1", "930.5", "and the budget?"), BOT, origin());

        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-1"), eq("and the budget?"), any());
        assertEquals(1, cache.renewals.get());
        verify(router).lockThreadTarget(eq("slack"), eq(CHANNEL), eq("930.1"), argThat(t -> GROUP.equals(t.getTargetId())));
    }

    @ParameterizedTest(name = "stored under {0}")
    @ValueSource(strings = {"slack:U0ALICE", "U0ALICE"})
    @DisplayName("a discussion stored under its starter's older id goes on for that person, and for nobody else")
    void replyByTheStarterStoredUnderAnOlderId(String storedOwner) throws Exception {
        threadDiscussion("931.1", "gc-1");
        when(groupService.readGroupConversation("gc-1")).thenReturn(startedBy(storedOwner));
        when(router.resolveThreadTarget("slack", CHANNEL, "931.1")).thenReturn(lockedToGroup());
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);

        handler.handleEventAsync(id(), threadReplyBy("U0BOB", "931.1", "931.4", "nice one"), BOT, origin());
        verify(groupService, after(700).never()).continueDiscussion(any(), any(), any());

        handler.handleEventAsync(id(), threadReplyBy("U0ALICE", "931.1", "931.5", "and the budget?"), BOT, origin());
        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-1"), eq("and the budget?"), any());
    }

    @Test
    @DisplayName("an older id continues nothing in a channel nobody owns, nor through a legacy connector")
    void olderIdNeedsAnOwnedChannelAndAnIntegration() throws Exception {
        threadDiscussion("932.1", "gc-1");
        when(groupService.readGroupConversation(anyString())).thenReturn(startedBy("slack:U0ALICE"));
        when(router.resolveThreadTarget("slack", CHANNEL, "932.1")).thenReturn(lockedToGroup());
        handler.handleEventAsync(id(), threadReplyBy("U0ALICE", "932.1", "932.5", "and the budget?"), BOT, origin());
        // Judged before the channel becomes owned below.
        verify(groupService, after(700).never()).continueDiscussion(any(), any(), any());

        // A legacy connector has no name its thread record could be bound to.
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);
        caches.get(SlackEventHandler.THREAD_DISCUSSIONS_CACHE)
                .put(SlackEventHandler.threadDiscussionKey(null, GROUP, CHANNEL, "933.1"), "gc-2");
        when(router.resolveThreadTarget("slack", CHANNEL, "933.1"))
                .thenReturn(new ResolvedTarget(groupTarget(), null, null, "xoxb-a", SECRET));
        handler.handleEventAsync(id(), threadReplyBy("U0ALICE", "933.1", "933.5", "and the budget?"), BOT, origin());

        verify(groupService, after(700).never()).continueDiscussion(any(), any(), any());
        verify(groupService).readGroupConversation("gc-1");
        verify(groupService).readGroupConversation("gc-2");
    }

    @ParameterizedTest(name = "team id {0}")
    @ValueSource(strings = {"T1", "T024BE7LD"})
    @DisplayName("the id a discussion is started under is the id its starter's reply carries")
    void starterIsRecognised_withAndWithoutATeamId(String teamId) throws Exception {
        var origin = new SlackEventHandler.EventOrigin(teamId, null, SECRET);
        var storedOwner = new AtomicReference<String>();
        when(groupService.startAndDiscussAsync(eq(GROUP), anyString(), any(), any())).thenAnswer(inv -> {
            storedOwner.set(inv.getArgument(2));
            var started = startedBy(inv.getArgument(2));
            started.setId("gc-1");
            return started;
        });
        when(groupService.readGroupConversation("gc-1")).thenAnswer(inv -> startedBy(storedOwner.get()));
        when(router.resolveTarget(eq("slack"), eq(CHANNEL), anyString()))
                .thenReturn(new ResolvedTarget(groupTarget(), "plan the launch", integration, null, null));
        var mention = mentionEvent("935.1", "935.1", "<@UBOT> plan the launch");
        mention.remove("thread_ts");
        handler.handleEventAsync(id(), mention, BOT, origin);
        waitFor(() -> "gc-1".equals(caches.get(SlackEventHandler.THREAD_DISCUSSIONS_CACHE).get(discussionKey("935.1"))));
        when(router.resolveThreadTarget("slack", CHANNEL, "935.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReplyBy("U0BOB", "935.1", "935.4", "nice one"), BOT, origin);
        verify(groupService, after(700).never()).continueDiscussion(any(), any(), any());

        handler.handleEventAsync(id(), threadReplyBy("U0ALICE", "935.1", "935.5", "and the budget?"), BOT, origin);
        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-1"), eq("and the budget?"), any());
    }

    @Test
    @DisplayName("the check applies to the discussion that is continued: having started its predecessor does not open somebody else's successor")
    void starterOfThePredecessor_cannotContinueASuccessorOfSomebodyElse() throws Exception {
        var cache = threadDiscussion("940.1", "gc-bob");
        cache.afterNextGet = () -> cache.put(discussionKey("940.1"), "gc-alice");
        when(groupService.readGroupConversation("gc-bob")).thenReturn(startedBy(BOB));
        when(groupService.readGroupConversation("gc-alice")).thenReturn(startedBy(ALICE));
        when(router.resolveThreadTarget("slack", CHANNEL, "940.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReplyBy("U0BOB", "940.1", "940.5", "status?"), BOT, origin());

        verify(groupService, after(700).never()).continueDiscussion(any(), any(), any());
        verify(slackApi, never()).postMessage(any(), any(), any(), any());
        verify(groupService).readGroupConversation("gc-alice");
        assertEquals("gc-alice", cache.get(discussionKey("940.1")));
    }

    @Test
    @DisplayName("a reply that overtook its own mention's discussion continues that one, though somebody else started the predecessor")
    void starterOfTheSuccessor_continuesIt() throws Exception {
        var cache = threadDiscussion("945.1", "gc-alice");
        cache.afterNextGet = () -> cache.put(discussionKey("945.1"), "gc-bob");
        when(groupService.readGroupConversation("gc-alice")).thenReturn(startedBy(ALICE));
        when(groupService.readGroupConversation("gc-bob")).thenReturn(startedBy(BOB));
        when(router.resolveThreadTarget("slack", CHANNEL, "945.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReplyBy("U0BOB", "945.1", "945.5", "and the budget?"), BOT, origin());

        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-bob"), eq("and the budget?"), any());
        verify(groupService, never()).continueDiscussion(eq("gc-alice"), any(), any());
    }

    @Test
    @DisplayName("another person's mention in the thread starts their own discussion, and the thread's discussion is then theirs")
    void mentionByAnotherPerson_startsTheirOwnDiscussion() throws Exception {
        var cache = threadDiscussion("955.1", "gc-alice");
        var started = startedBy(BOB);
        started.setId("gc-bob");
        when(groupService.readGroupConversation("gc-bob")).thenReturn(started);
        when(groupService.startAndDiscussAsync(eq(GROUP), anyString(), anyString(), any())).thenReturn(started);
        when(router.resolveThreadTarget("slack", CHANNEL, "955.1")).thenReturn(lockedToGroup());
        var mention = threadReplyBy("U0BOB", "955.1", "955.5", "<@UBOT> look at the risks");
        mention.put("type", "app_mention");

        handler.handleEventAsync(id(), mention, BOT, origin());

        verify(groupService, timeout(2000)).startAndDiscussAsync(eq(GROUP), eq("look at the risks"), eq(BOB), any());
        waitFor(() -> "gc-bob".equals(cache.get(discussionKey("955.1"))));

        // From here on Bob continues without a mention, and Alice no longer does.
        handler.handleEventAsync(id(), threadReplyBy("U0BOB", "955.1", "955.6", "and the budget?"), BOT, origin());
        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-bob"), eq("and the budget?"), any());
        handler.handleEventAsync(id(), threadReplyBy("U0ALICE", "955.1", "955.7", "interesting"), BOT, origin());
        verify(groupService, after(700).times(1)).continueDiscussion(any(), any(), any());
        verify(groupService, times(2)).readGroupConversation("gc-bob");
    }

    @Test
    @DisplayName("a discussion stored without an owner is continued by nobody")
    void discussionWithoutAnOwner_isNotContinued() throws Exception {
        threadDiscussion("960.1", "gc-1");
        when(groupService.readGroupConversation("gc-1")).thenReturn(startedBy(null));
        when(router.resolveThreadTarget("slack", CHANNEL, "960.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReply("960.1", "960.5", "status?"), BOT, origin());

        verify(groupService, after(700).never()).continueDiscussion(any(), any(), any());
        verify(groupService).readGroupConversation("gc-1");
    }

    @Test
    @DisplayName("a discussion found deleted by the owner check is forgotten and answered with the notice")
    void discussionDeletedBeforeTheCheck_isForgotten() throws Exception {
        var cache = threadDiscussion("965.1", "gc-1");
        when(groupService.readGroupConversation("gc-1")).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));
        when(router.resolveThreadTarget("slack", CHANNEL, "965.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReply("965.1", "965.5", "status?"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("965.1"), eq(SlackEventHandler.DISCUSSION_NOT_CONTINUABLE_TEXT));
        verify(groupService, never()).continueDiscussion(any(), any(), any());
        assertNull(cache.get(discussionKey("965.1")));
    }

    @Test
    @DisplayName("a deleted predecessor does not stop the reply from continuing the thread's current discussion")
    void deletedPredecessor_continuesTheSuccessor() throws Exception {
        var cache = threadDiscussion("970.1", "gc-old");
        cache.afterNextGet = () -> cache.put(discussionKey("970.1"), "gc-successor");
        when(groupService.readGroupConversation("gc-old")).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));
        when(router.resolveThreadTarget("slack", CHANNEL, "970.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReply("970.1", "970.5", "status?"), BOT, origin());

        verify(groupService, timeout(2000)).continueDiscussion(eq("gc-successor"), eq("status?"), any());
        verify(slackApi, never()).postMessage(any(), any(), any(), eq(SlackEventHandler.DISCUSSION_NOT_CONTINUABLE_TEXT));
        assertEquals("gc-successor", cache.get(discussionKey("970.1")));
    }

    @Test
    @DisplayName("a discussion whose owner cannot be read is not continued; the reply gets the error notice")
    void unreadableDiscussion_isNotContinued() throws Exception {
        var cache = threadDiscussion("975.1", "gc-1");
        when(groupService.readGroupConversation("gc-1")).thenThrow(new IResourceStore.ResourceStoreException("store down"));
        when(router.resolveThreadTarget("slack", CHANNEL, "975.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReply("975.1", "975.5", "status?"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("975.1"), contains("couldn't continue the group discussion"));
        verify(groupService, never()).continueDiscussion(any(), any(), any());
        assertEquals("gc-1", cache.get(discussionKey("975.1")));
    }

    @Test
    @DisplayName("a reply in a group thread whose discussion is no longer remembered starts one and locks the thread")
    void replyWithoutARememberedDiscussion_startsOneAndLocks() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "980.1")).thenReturn(lockedToGroup());

        handler.handleEventAsync(id(), threadReply("980.1", "980.5", "plan the launch"), BOT, origin());

        verify(groupService, timeout(2000)).startAndDiscussAsync(eq(GROUP), eq("plan the launch"), eq(ALICE), any());
        verify(router).lockThreadTarget(eq("slack"), eq(CHANNEL), eq("980.1"), argThat(t -> GROUP.equals(t.getTargetId())));
    }

    private static GroupConversation startedBy(String eddiUserId) {
        var discussion = new GroupConversation();
        discussion.setUserId(eddiUserId);
        return discussion;
    }

    private static String discussionKey(String threadTs) {
        return SlackEventHandler.threadDiscussionKey("int-a", GROUP, CHANNEL, threadTs);
    }

    /** Remembers {@code discussionId} as the discussion of a thread. */
    private FakeCache<Object, Object> threadDiscussion(String threadTs, String discussionId) {
        var cache = caches.computeIfAbsent(SlackEventHandler.THREAD_DISCUSSIONS_CACHE, k -> new FakeCache<>());
        cache.put(discussionKey(threadTs), discussionId);
        return cache;
    }

    /**
     * The lock of a thread that belongs to the group, which is among the
     * integration's targets, as it is for a real lock.
     */
    private ResolvedTarget lockedToGroup() {
        integration.setTargets(List.of(target(), groupTarget()));
        return new ResolvedTarget(groupTarget(), null, integration, null, null);
    }

    private static Map<String, Object> dmReply(String threadTs, String ts, String text) {
        var event = threadReply(threadTs, ts, text);
        event.put("channel", "D0DM");
        event.put("channel_type", "im");
        return event;
    }

    private static ChannelTarget groupTarget() {
        var target = new ChannelTarget();
        target.setName("panel");
        target.setType(ChannelTarget.TargetType.GROUP);
        target.setTargetId(GROUP);
        return target;
    }

    // ─── An unmentioned thread reply ───

    @Test
    @DisplayName("a reply in a thread of humans — the bot never took part — runs no turn and calls no model")
    void humanOnlyThread_isIgnored() throws Exception {
        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "any update on the release?"), BOT, origin());

        verify(router, timeout(2000)).resolveThreadTarget("slack", CHANNEL, "100.1");
        verify(router, after(500).never()).resolveTarget(any(), any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(conversationService, never()).say(any(), any(), any(), any(), any(), anyBoolean(), any());
        assertEquals(1.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("a second reply in the same human thread is ignored as well")
    void secondHumanReply_isIgnored() throws Exception {
        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "first"), BOT, origin());
        handler.handleEventAsync(id(), threadReply("100.1", "100.6", "second"), BOT, origin());

        verify(router, after(700).never()).resolveTarget(any(), any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        assertEquals(2.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("a thread the bot was mentioned in (it holds the thread lock) is answered")
    void threadWithLock_isAnswered() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "and the second part?"), BOT, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
        assertEquals(0.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("after a restart the lock is gone, but the user's own conversation mapping in the thread still counts")
    void threadWithOnlyAMapping_isAnsweredAndRelocked() throws Exception {
        // The lock is in memory (24 h); the mapping is in the database.
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(null, locked());
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        when(userConversationStore.readUserConversation(intent, "slack:T1:U0ALICE"))
                .thenReturn(new UserConversation(intent, "slack:T1:U0ALICE", Deployment.Environment.production, AGENT,
                        "conv-1"));

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "continuing"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
        // The write-back is the lock written BETWEEN the participation check's read of
        // the lock and routing's read of it — routing's own lock comes after both.
        InOrder order = inOrder(router);
        order.verify(router).resolveThreadTarget("slack", CHANNEL, "100.1");
        order.verify(router).lockThreadTarget(eq("slack"), eq(CHANNEL), eq("100.1"), any(ChannelTarget.class));
        order.verify(router).resolveThreadTarget("slack", CHANNEL, "100.1");
        order.verify(router).lockThreadTarget(eq("slack"), eq(CHANNEL), eq("100.1"), any(ChannelTarget.class));
    }

    @Test
    @DisplayName("a mapping written under the id without a workspace still counts in an owned channel, and its conversation continues")
    void threadWithOnlyATeamlessMapping_isAnswered() throws Exception {
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        when(userConversationStore.readUserConversation(intent, "slack:U0ALICE"))
                .thenReturn(new UserConversation(intent, "slack:U0ALICE", Deployment.Environment.production, AGENT, "conv-teamless"));
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(null, locked());
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "continuing"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
        verify(conversationService).say(eq("conv-teamless"), any(), any(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a mapping written before namespacing (raw Slack id) still counts, and is re-keyed rather than ignored")
    void threadWithOnlyALegacyMapping_isAnswered() throws Exception {
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        when(userConversationStore.readUserConversation(intent, "U0ALICE"))
                .thenReturn(new UserConversation(intent, "U0ALICE", Deployment.Environment.production, AGENT, "conv-1"));
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(null, locked());
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "continuing"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
        verify(router, timeout(2000).atLeastOnce()).lockThreadTarget(eq("slack"), eq(CHANNEL), eq("100.1"), any(ChannelTarget.class));
        // The legacy conversation is reused, not replaced, and re-keyed under the
        // namespaced id with the same conversation.
        verify(conversationService).say(eq("conv-1"), any(), any(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(userConversationStore).createUserConversation(argThat(m -> intent.equals(m.getIntent())
                && "slack:T1:U0ALICE".equals(m.getUserId()) && "conv-1".equals(m.getConversationId())));
        assertEquals(0.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"slack:U0ALICE", "U0ALICE"})
    @DisplayName("an older mapping whose conversation ended: the reply is answered in a fresh conversation under the current id")
    void olderMappingWithAnEndedConversation_isAnsweredAfresh(String olderId) throws Exception {
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        when(userConversationStore.readUserConversation(intent, olderId))
                .thenReturn(new UserConversation(intent, olderId, Deployment.Environment.production, AGENT, "conv-ended"));
        when(conversationService.getConversationState("conv-ended")).thenReturn(ConversationState.ENDED);
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(null, locked());
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "continuing"), BOT, origin());

        verify(conversationService, timeout(2000)).say(eq("conv-new"), any(), any(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).say(eq("conv-ended"), any(), any(), any(), any(), anyBoolean(), any());
        verify(userConversationStore).deleteUserConversationIfMatches(intent, ALICE, "conv-ended");
        verify(userConversationStore).createUserConversation(argThat(m -> ALICE.equals(m.getUserId()) && "conv-new".equals(m.getConversationId())));
    }

    @Test
    @DisplayName("an older mapping another app started is no participation: the reply is ignored, no lock, no conversation")
    void olderMappingOfAnotherApp_doesNotCount() throws Exception {
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        var older = new UserConversation(intent, "slack:U0ALICE", Deployment.Environment.production, AGENT, "conv-other");
        older.setChannelSigner("other-app");
        when(userConversationStore.readUserConversation(intent, "slack:U0ALICE")).thenReturn(older);
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);
        when(router.threadRoute(eq("slack"), eq(CHANNEL), any())).thenReturn(locked());
        when(router.signerKeyOf(any())).thenReturn("int-a");

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "continuing"), BOT, origin());

        verify(userConversationStore, timeout(2000)).readUserConversation(intent, "slack:U0ALICE");
        verify(router, after(500).never()).lockThreadTarget(any(), any(), any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        assertEquals(1.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("a legacy-only channel: an older mapping its own connector signed counts, and its conversation continues")
    void legacyOnlyChannel_olderMappingOfItsConnectorCounts() throws Exception {
        when(router.integrationFor("slack", CHANNEL)).thenReturn(null);
        when(router.legacyTargetFor("slack", CHANNEL)).thenReturn(target());
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);
        var legacyRoute = new ResolvedTarget(target(), null, null, "xoxb-legacy", SECRET);
        when(router.threadRoute(eq("slack"), eq(CHANNEL), any())).thenReturn(legacyRoute);
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(null, legacyRoute);
        when(router.signerKeyOf(legacyRoute)).thenReturn("legacy:" + CHANNEL);
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        var older = new UserConversation(intent, "slack:U0ALICE", Deployment.Environment.production, AGENT, "conv-1");
        older.setChannelSigner("legacy:" + CHANNEL);
        when(userConversationStore.readUserConversation(intent, "slack:U0ALICE")).thenReturn(older);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "continuing"), BOT, origin());

        verify(conversationService, timeout(2000)).say(eq("conv-1"), any(), any(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a raw-id mapping without a conversation does not count: it is never adopted, so the reply is ignored")
    void legacyMappingWithoutConversation_doesNotCount() throws Exception {
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        when(userConversationStore.readUserConversation(intent, "U0ALICE"))
                .thenReturn(new UserConversation(intent, "U0ALICE", Deployment.Environment.production, AGENT, null));

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "continuing"), BOT, origin());

        verify(userConversationStore, timeout(2000)).readUserConversation(intent, "U0ALICE");
        verify(router, after(500).never()).lockThreadTarget(any(), any(), any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        assertEquals(1.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("a silent observer's mapping (its turn timed out, failed or still runs) is no participation: ignored, no lock")
    void silentObserverMapping_doesNotCount() throws Exception {
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        var mapping = new UserConversation(intent, "slack:T1:U0ALICE", Deployment.Environment.production, AGENT, "conv-1");
        mapping.setSilentObserver(true);
        when(userConversationStore.readUserConversation(intent, "slack:T1:U0ALICE")).thenReturn(mapping);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "thanks, anyone else seen this?"), BOT, origin());

        verify(userConversationStore, timeout(2000)).readUserConversation(intent, "slack:T1:U0ALICE");
        verify(router, after(500).never()).lockThreadTarget(any(), any(), any(), any());
        verify(conversationService, never()).say(any(), any(), any(), any(), any(), anyBoolean(), any());
        assertEquals(1.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("a mention that reuses a silent observer's mapping records the bot's part in the thread durably")
    void mentionReusingASilentObserverMapping_confirmsIt() throws Exception {
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        var mapping = new UserConversation(intent, "slack:T1:U0ALICE", Deployment.Environment.production, AGENT, "conv-1");
        mapping.setSilentObserver(true);
        when(userConversationStore.readUserConversation(intent, "slack:T1:U0ALICE")).thenReturn(mapping);
        when(router.resolveTarget(eq("slack"), eq(CHANNEL), anyString())).thenReturn(locked());

        handler.handleEventAsync(id(), mentionEvent("100.1", "100.5", "<@UBOT> what did you find?"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
        verify(userConversationStore).confirmThreadParticipation(intent, "slack:T1:U0ALICE");
        // The observer's conversation is kept, not replaced.
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a thread with a lock reads the lock once per reply: routing reuses the participation check's read")
    void threadWithLock_readsTheLockOnce() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "next"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
        verify(router, times(1)).resolveThreadTarget("slack", CHANNEL, "100.1");
    }

    // ─── A trigger word with nothing after it ───

    @ParameterizedTest(name = "{0}")
    @EnumSource(ChannelTarget.TargetType.class)
    @DisplayName("a trigger word with nothing after it gets the help text: no turn, no discussion, no thread lock")
    void triggerWithoutAMessage_getsHelp(ChannelTarget.TargetType type) throws Exception {
        var target = type == ChannelTarget.TargetType.GROUP ? groupTarget() : target();
        when(router.resolveTarget("slack", CHANNEL, "architect:")).thenReturn(new ResolvedTarget(target, "", integration, null, null));
        var mention = mentionEvent("990.1", "990.1", "<@UBOT> architect:");
        mention.remove("thread_ts");

        handler.handleEventAsync(id(), mention, BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(eq("Bearer xoxb-a"), eq(CHANNEL), eq("990.1"), contains("Send me a message"));
        verify(conversationService, after(300).never()).startConversation(any(), any(), any(), any());
        verify(conversationService, never()).say(any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(groupService, never()).startAndDiscussAsync(any(), any(), any(), any());
        // The question that follows may still choose another target.
        verify(router, never()).lockThreadTarget(any(), any(), any(), any());
    }

    // ─── A thread whose target was removed from the channel ───

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"message", "app_mention"})
    @DisplayName("a thread locked to an agent the integration no longer has gets the channel's current target, not that agent")
    void threadOfARemovedAgent_isResolvedAfresh(String eventType) throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1"))
                .thenReturn(new ResolvedTarget(agentTarget("agent-removed"), null, integration, null, null));
        when(router.resolveTarget("slack", CHANNEL, "and the second part?"))
                .thenReturn(new ResolvedTarget(target(), "and the second part?", integration, null, null));
        var event = threadReply("100.1", "100.5", "and the second part?");
        event.put("type", eventType);

        handler.handleEventAsync(id(), event, BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
        verify(conversationService).startConversation(any(), eq(AGENT), eq(ALICE), any());
        verify(conversationService, never()).startConversation(any(), eq("agent-removed"), any(), any());
        // The thread follows the new target from here on.
        verify(router).lockThreadTarget(eq("slack"), eq(CHANNEL), eq("100.1"), argThat(t -> AGENT.equals(t.getTargetId())));
        verify(router, never()).lockThreadTarget(any(), any(), any(), argThat(t -> "agent-removed".equals(t.getTargetId())));
    }

    @Test
    @DisplayName("a thread locked to a group the integration no longer has neither continues its discussion nor starts one")
    void threadOfARemovedGroup_isResolvedAfresh() throws Exception {
        threadDiscussion("985.1", "gc-1");
        var locked = lockedToGroup();
        integration.setTargets(List.of(target()));
        when(router.resolveThreadTarget("slack", CHANNEL, "985.1")).thenReturn(locked);
        when(router.resolveTarget("slack", CHANNEL, "and the budget?"))
                .thenReturn(new ResolvedTarget(target(), "and the budget?", integration, null, null));

        handler.handleEventAsync(id(), threadReply("985.1", "985.5", "and the budget?"), BOT, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), eq(ALICE), any());
        verify(groupService, never()).continueDiscussion(any(), any(), any());
        verify(groupService, never()).startAndDiscussAsync(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a target that was only edited keeps its threads: it is recognised by type and id")
    void threadOfAnEditedTarget_keepsIt() throws Exception {
        var edited = target();
        edited.setName("renamed");
        edited.setTriggers(List.of("ask"));
        integration.setTargets(List.of(agentTarget("agent-other"), edited));
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "next"), BOT, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), eq(ALICE), any());
        verify(router, never()).resolveTarget(any(), any(), any());
    }

    @Test
    @DisplayName("a channel only a legacy connector serves: a thread leaves an agent whose connector was replaced by another agent's")
    void threadOfAReplacedLegacyConnector_isResolvedAfresh() throws Exception {
        when(router.integrationFor("slack", CHANNEL)).thenReturn(null);
        when(router.legacyTargetFor("slack", CHANNEL)).thenReturn(target());
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1"))
                .thenReturn(new ResolvedTarget(agentTarget("agent-removed"), null, null, "xoxb-legacy", SECRET));
        when(router.resolveTarget("slack", CHANNEL, "next")).thenReturn(new ResolvedTarget(target(), "next", null, "xoxb-legacy", SECRET));

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "next"), BOT, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), eq(ALICE), any());
        verify(conversationService, never()).startConversation(any(), eq("agent-removed"), any(), any());
    }

    private static ChannelTarget agentTarget(String agentId) {
        var target = new ChannelTarget();
        target.setName(agentId);
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId(agentId);
        return target;
    }

    // ─── Cost of an ignored reply ───

    @Test
    @DisplayName("the second and later ignored replies of a user in a thread read no mapping from the database")
    void repeatedIgnoredReplies_readTheDatabaseOnce() throws Exception {
        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "first"), BOT, origin());
        verify(userConversationStore, timeout(2000).times(6)).readUserConversation(anyString(), anyString());
        waitFor(() -> caches.get(SlackEventHandler.NON_PARTICIPATION_CACHE).size() == 1);

        handler.handleEventAsync(id(), threadReply("100.1", "100.6", "second"), BOT, origin());
        handler.handleEventAsync(id(), threadReply("100.1", "100.7", "third"), BOT, origin());

        // Three reads per channel target (the namespaced id, then the two older
        // forms a mapping may have been written under: the raw id and the id without
        // a workspace) and three for the follow-up mapping, for the first reply only.
        verify(userConversationStore, after(700).times(6)).readUserConversation(anyString(), anyString());
        verify(router, times(3)).resolveThreadTarget("slack", CHANNEL, "100.1");
        assertEquals(3.0, meters.counter("eddi.slack.thread.replies.ignored").count());
        assertEquals("slack-thread-nonparticipants", SlackEventHandler.NON_PARTICIPATION_CACHE);
    }

    @Test
    @DisplayName("a store error is not remembered as 'no part in the thread'")
    void storeErrorIsNotCachedAsNonParticipation() throws Exception {
        when(userConversationStore.readUserConversation(anyString(), anyString()))
                .thenThrow(new IllegalStateException("db down"))
                .thenReturn(null);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "first"), BOT, origin());
        verify(userConversationStore, timeout(2000).times(4)).readUserConversation(anyString(), anyString());
        handler.handleEventAsync(id(), threadReply("100.1", "100.6", "second"), BOT, origin());

        // The second reply reads again: namespaced id, the two older forms, and the
        // same of the follow-up.
        verify(userConversationStore, timeout(2000).times(10)).readUserConversation(anyString(), anyString());
    }

    @Test
    @DisplayName("a user's non-participation is forgotten when a mapping for them in the thread is created")
    void newMappingForgetsNonParticipation() throws Exception {
        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "first"), BOT, origin());
        verify(userConversationStore, timeout(2000).times(6)).readUserConversation(anyString(), anyString());
        waitFor(() -> caches.get(SlackEventHandler.NON_PARTICIPATION_CACHE).size() == 1);
        var negatives = caches.get(SlackEventHandler.NON_PARTICIPATION_CACHE);

        // The bot is then mentioned in the thread: routing creates the user's mapping.
        when(router.resolveTarget("slack", CHANNEL, "now you")).thenReturn(locked());
        handler.handleEventAsync(id(), mentionEvent("100.1", "100.8", "<@UBOT> now you"), BOT, origin());

        verify(userConversationStore, timeout(2000)).createUserConversation(any());
        waitFor(negatives::isEmpty);
    }

    // ─── Group follow-ups across nodes and restarts (S4) ───

    @Test
    @DisplayName("without the node-local listener, the user's own follow-up mapping keeps a group thread alive")
    void followUpMappingWithoutListener_isAnsweredByThatAgent() throws Exception {
        String intent = "channel:followup:" + CHANNEL + ":100.1";
        when(userConversationStore.readUserConversation(intent, "slack:T1:U0ALICE"))
                .thenReturn(new UserConversation(intent, "slack:T1:U0ALICE", Deployment.Environment.production, "agent-member",
                        "conv-fu"));
        when(conversationService.getConversationState("conv-fu")).thenReturn(ConversationState.READY);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "and the risks?"), BOT, origin());

        verify(conversationService, timeout(2000)).say(eq("conv-fu"), any(), any(), any(), any(), anyBoolean(), any());
        verify(slackApi, timeout(2000)).postMessage(eq("Bearer xoxb-a"), eq(CHANNEL), eq("100.1"), anyString());
        verify(router, never()).resolveTarget(any(), any(), any());
        assertEquals(0.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("a follow-up lookup that fails after participation found the mapping does not route to the default target")
    void followUpReadFailure_doesNotLockTheDefaultTarget() throws Exception {
        String intent = "channel:followup:" + CHANNEL + ":100.1";
        // The participation check reads the mapping; the follow-up path's own read
        // fails.
        when(userConversationStore.readUserConversation(intent, "slack:T1:U0ALICE"))
                .thenReturn(new UserConversation(intent, "slack:T1:U0ALICE", Deployment.Environment.production, "agent-member",
                        "conv-fu"))
                .thenThrow(new IllegalStateException("db down"));
        when(router.resolveTarget(eq("slack"), eq(CHANNEL), anyString())).thenReturn(locked());

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "and the risks?"), BOT, origin());

        verify(userConversationStore, timeout(2000).times(2)).readUserConversation(intent, "slack:T1:U0ALICE");
        // handleEvent's error notice handles it — not the channel's default agent.
        verify(router, after(700).never()).resolveTarget(any(), any(), any());
        verify(router, never()).lockThreadTarget(any(), any(), any(), any());
        verify(conversationService, never()).say(any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("a follow-up stored under an older id goes on for the same person when it records the app that started it, and moves to the current id")
    void followUpMappingUnderAnOlderId_isContinued() throws Exception {
        String intent = "channel:followup:" + CHANNEL + ":100.1";
        var older = new UserConversation(intent, "slack:U0ALICE", Deployment.Environment.production, "agent-member", "conv-fu");
        older.setChannelSigner("integration:int-a");
        when(router.signerKeyOf(any())).thenReturn("integration:int-a");
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);
        when(userConversationStore.readUserConversation(intent, "slack:U0ALICE")).thenReturn(older);
        when(conversationService.getConversationState("conv-fu")).thenReturn(ConversationState.READY);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "and the risks?"), BOT, origin());

        verify(conversationService, timeout(2000)).say(eq("conv-fu"), any(), any(), any(), any(), anyBoolean(), any());
        verify(userConversationStore).createUserConversation(argThat(m -> ALICE.equals(m.getUserId()) && "conv-fu".equals(m.getConversationId())));
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @ParameterizedTest(name = "started by {0}")
    @NullSource
    @ValueSource(strings = "integration:int-b")
    @DisplayName("a follow-up stored under an older id by another app, or by an app nobody recorded, is not continued")
    void followUpMappingUnderAnOlderId_ofAnUnknownApp_isNotContinued(String startedBy) throws Exception {
        String intent = "channel:followup:" + CHANNEL + ":100.1";
        var older = new UserConversation(intent, "slack:U0ALICE", Deployment.Environment.production, "agent-member", "conv-fu");
        older.setChannelSigner(startedBy);
        when(router.signerKeyOf(any())).thenReturn("integration:int-a");
        when(router.isChannelOwned("slack", CHANNEL)).thenReturn(true);
        when(userConversationStore.readUserConversation(intent, "slack:U0ALICE")).thenReturn(older);

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "and the risks?"), BOT, origin());

        verify(conversationService, after(700).never()).say(any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(userConversationStore, never()).createUserConversation(any());
    }

    @Test
    @DisplayName("a stored follow-up is not continued for an event another app signed")
    void followUpMappingFromAnotherApp_isRefused() throws Exception {
        String intent = "channel:followup:" + CHANNEL + ":100.1";
        when(userConversationStore.readUserConversation(intent, "slack:T1:U0ALICE"))
                .thenReturn(new UserConversation(intent, "slack:T1:U0ALICE", Deployment.Environment.production, "agent-member",
                        "conv-fu"));

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "and the risks?"), BOT,
                new SlackEventHandler.EventOrigin("T1", null, "secret-other"));

        verify(conversationService, after(700).never()).say(any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    // ─── The bot's own messages ───

    @Test
    @DisplayName("an event whose sender is this bot's own user — without a bot_id — runs no turn")
    void selfMessage_isIgnored() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());
        var event = threadReply("100.1", "100.5", "my own answer");
        event.put("user", BOT);

        handler.handleEventAsync(id(), event, BOT, origin());

        verify(conversationService, after(700).never()).say(any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(router, never()).resolveThreadTarget(any(), any(), any());
    }

    // ─── One message, one turn ───

    @Test
    @DisplayName("the message key is scoped by the pinned workspace")
    void messageKeyIsScopedByWorkspace() {
        assertEquals("msg:T1:C1:100.5",
                SlackEventHandler.messageDedupKey(new SlackEventHandler.EventOrigin("T1", null, "s"), "C1", "100.5"));
        assertEquals("msg:-:C1:100.5",
                SlackEventHandler.messageDedupKey(new SlackEventHandler.EventOrigin(null, null, "s"), "C1", "100.5"));
    }

    @Test
    @DisplayName("a thread under a group discussion's agent message counts as one the bot is in")
    void groupDiscussionThread_isAnswered() throws Exception {
        var listener = mock(SlackGroupDiscussionListener.class);
        when(listener.getAgentIdForMessageTs("100.1")).thenReturn(AGENT);
        when(listener.getAgentContext(AGENT)).thenReturn(new SlackGroupDiscussionListener.AgentContext(AGENT, "Alice",
                "contribution", "", "question", "gc-1"));
        caches.computeIfAbsent("slack-group-listeners", k -> new FakeCache<>()).put("100.1",
                new SlackEventHandler.GroupFollowUp(listener, new ResolvedTarget(null, null, integration, null, null),
                        CHANNEL));

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "why that choice?"), BOT, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
    }

    @Test
    @DisplayName("a direct message is answered, thread or not")
    void directMessage_isAnswered() throws Exception {
        when(router.resolveDefaultForDm("slack", "hi there", "int-a"))
                .thenReturn(new ResolvedTarget(target(), "hi there", integration, null, null));
        var event = threadReply("100.1", "100.5", "hi there");
        event.put("channel", "D0DM");
        event.put("channel_type", "im");
        event.remove("thread_ts");

        // A DM channel is owned by nobody: the webhook names the integration that
        // signed it.
        handler.handleEventAsync(id(), event, BOT, new SlackEventHandler.EventOrigin("T1", "int-a", SECRET));

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
        assertEquals(0.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("an unmentioned top-level channel message is never answered")
    void topLevelMessage_isIgnored() throws Exception {
        var event = threadReply("100.1", "100.1", "just chatting among humans");
        event.remove("thread_ts");

        handler.handleEventAsync(id(), event, BOT, origin());

        verify(router, after(700).never()).resolveTarget(any(), any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    // ─── One mention predicate ───

    @Test
    @DisplayName("a mid-sentence mention of the bot in a thread: the message event steps aside, app_mention answers once")
    void midSentenceMention_messageThenAppMention_oneTurn() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());
        when(router.resolveTarget("slack", CHANNEL, "thanks <@UBOT> can you check")).thenReturn(locked());
        String text = "thanks <@UBOT> can you check";

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", text), BOT, origin());
        handler.handleEventAsync(id(), mentionEvent("100.1", "100.5", text), BOT, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
        verify(conversationService, after(700).times(1)).startConversation(any(), any(), any(), any());
        verify(slackApi, times(1)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
    }

    @Test
    @DisplayName("the same pair delivered in the other order is one turn as well")
    void midSentenceMention_appMentionThenMessage_oneTurn() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());
        when(router.resolveTarget("slack", CHANNEL, "thanks <@UBOT> can you check")).thenReturn(locked());
        String text = "thanks <@UBOT> can you check";

        handler.handleEventAsync(id(), mentionEvent("100.1", "100.5", text), BOT, origin());
        handler.handleEventAsync(id(), threadReply("100.1", "100.5", text), BOT, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
        verify(conversationService, after(700).times(1)).startConversation(any(), any(), any(), any());
    }

    @Test
    @DisplayName("without the bot's id in the envelope the same ts still yields one turn (the net under the predicate)")
    void sameTimestamp_withoutBotId_oneTurn() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());
        when(router.resolveTarget(any(), any(), any())).thenReturn(locked());

        handler.handleEventAsync(id(), mentionEvent("100.1", "100.5", "hello <@UBOT>"), null, origin());
        handler.handleEventAsync(id(), mentionEvent("100.1", "100.5", "hello <@UBOT>"), null, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
        verify(conversationService, after(700).times(1)).startConversation(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a reply that starts with another user's mention is not a mention of the bot: processed when the bot is in the thread")
    void otherUsersMention_inABotThread_isProcessed() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "<@U0CAROL> look at this"), BOT, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
    }

    @Test
    @DisplayName("...and ignored when the bot is not in the thread")
    void otherUsersMention_inAHumanThread_isIgnored() throws Exception {
        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "<@U0CAROL> look at this"), BOT, origin());

        verify(router, after(700).never()).resolveTarget(any(), any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    @DisplayName("without the bot's id, another user's mention in a bot thread is still answered — Slack sends no app_mention for it")
    void otherUsersMention_withoutBotId_inABotThread_isProcessed() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "Thanks <@U0CAROL>, can you check this?"), null,
                origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
        verify(slackApi, timeout(2000)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
    }

    @Test
    @DisplayName("without the bot's id, a reply that is only another user's mention gets no help text")
    void bareOtherUsersMention_withoutBotId_postsNothing() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());
        // A token the help text could be posted with, so "nothing posted" is the
        // guard's doing.
        when(router.getBotToken("slack", CHANNEL)).thenReturn("xoxb-a");

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "<@U0CAROL>"), null, origin());

        verify(router, timeout(2000)).resolveThreadTarget("slack", CHANNEL, "100.1");
        verify(slackApi, after(700).never()).postMessage(anyString(), anyString(), any(), anyString());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    @DisplayName("without the bot's id, a mention of the bot sent as message and app_mention is still one turn")
    void botMention_withoutBotId_messageAndAppMention_oneTurn() throws Exception {
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(locked());
        when(router.resolveTarget(any(), any(), any())).thenReturn(locked());
        String text = "thanks <@UBOT> can you check";

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", text), null, origin());
        handler.handleEventAsync(id(), mentionEvent("100.1", "100.5", text), null, origin());

        verify(conversationService, timeout(2000)).startConversation(any(), eq(AGENT), anyString(), any());
        verify(conversationService, after(700).times(1)).startConversation(any(), any(), any(), any());
        verify(slackApi, times(1)).postMessage(anyString(), eq(CHANNEL), eq("100.1"), anyString());
    }

    // ─── A channel only a legacy connector serves ───

    @Test
    @DisplayName("a legacy-only channel: the user's mapping for the legacy agent's thread intent counts as taking part")
    void legacyOnlyChannel_mappingCounts() throws Exception {
        when(router.integrationFor("slack", CHANNEL)).thenReturn(null);
        when(router.legacyTargetFor("slack", CHANNEL)).thenReturn(target());
        var legacyRoute = new ResolvedTarget(target(), null, null, "xoxb-legacy", SECRET);
        when(router.resolveThreadTarget("slack", CHANNEL, "100.1")).thenReturn(null, legacyRoute);
        String intent = "channel:slack:" + CHANNEL + ":" + AGENT + ":100.1";
        when(userConversationStore.readUserConversation(intent, "slack:T1:U0ALICE"))
                .thenReturn(new UserConversation(intent, "slack:T1:U0ALICE", Deployment.Environment.production, AGENT,
                        "conv-1"));

        handler.handleEventAsync(id(), threadReply("100.1", "100.5", "continuing"), BOT, origin());

        verify(slackApi, timeout(2000)).postMessage(eq("Bearer xoxb-legacy"), eq(CHANNEL), eq("100.1"), anyString());
        verify(router, atLeastOnce()).lockThreadTarget(eq("slack"), eq(CHANNEL), eq("100.1"), any(ChannelTarget.class));
        assertEquals(0.0, meters.counter("eddi.slack.thread.replies.ignored").count());
    }

    @Test
    @DisplayName("an app_mention that opens with another user's mention keeps it in the text the agent gets")
    void stripBotMention_onlyStripsTheBotsOwn() {
        assertEquals("what is EDDI?", SlackEventHandler.stripBotMention("<@UBOT> what is EDDI?", BOT));
        assertEquals("what is EDDI?", SlackEventHandler.stripBotMention("<@UBOT|eddi>   what is EDDI?", BOT));
        assertEquals("<@U0CAROL> what is EDDI?", SlackEventHandler.stripBotMention("<@U0CAROL> what is EDDI?", BOT));
        assertEquals("ask <@UBOT> now", SlackEventHandler.stripBotMention("ask <@UBOT> now", BOT));
        // Without the bot's id, the old behaviour: any leading mention goes.
        assertEquals("what is EDDI?", SlackEventHandler.stripBotMention("<@U0CAROL> what is EDDI?", null));
    }

    // ─── Helpers ───

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not reached within 5 s");
            }
            Thread.sleep(10);
        }
    }

    private ResolvedTarget locked() {
        return new ResolvedTarget(target(), null, integration, null, null);
    }

    private static ChannelTarget target() {
        var target = new ChannelTarget();
        target.setName("default");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId(AGENT);
        return target;
    }

    private static SlackEventHandler.EventOrigin origin() {
        return new SlackEventHandler.EventOrigin("T1", null, SECRET);
    }

    private static String id() {
        return "Ev" + IDS.incrementAndGet();
    }

    private static Map<String, Object> threadReply(String threadTs, String ts, String text) {
        var event = new HashMap<String, Object>();
        event.put("type", "message");
        event.put("channel", CHANNEL);
        event.put("channel_type", "channel");
        event.put("thread_ts", threadTs);
        event.put("ts", ts);
        event.put("user", "U0ALICE");
        event.put("text", text);
        return event;
    }

    private static Map<String, Object> threadReplyBy(String slackUserId, String threadTs, String ts, String text) {
        var event = threadReply(threadTs, ts, text);
        event.put("user", slackUserId);
        return event;
    }

    private static Map<String, Object> mentionEvent(String threadTs, String ts, String text) {
        var event = threadReply(threadTs, ts, text);
        event.put("type", "app_mention");
        return event;
    }

    private static SimpleConversationMemorySnapshot answer(String text) {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        var output = new ConversationOutput();
        output.put("output", List.of(text));
        snapshot.getConversationOutputs().add(output);
        return snapshot;
    }

    private static final class FakeCache<K, V> extends ConcurrentHashMap<K, V> implements ICache<K, V> {
        private static final long serialVersionUID = 1L;

        /**
         * Runs once, right after the next {@code get}: a write that lands in between.
         */
        volatile Runnable afterNextGet;

        /** How often an entry was written again to extend its life. */
        final transient AtomicInteger renewals = new AtomicInteger();

        @Override
        public boolean replace(K key, V oldValue, V newValue) {
            renewals.incrementAndGet();
            return super.replace(key, oldValue, newValue);
        }

        @Override
        public V get(Object key) {
            V value = super.get(key);
            Runnable hook = afterNextGet;
            if (hook != null) {
                afterNextGet = null;
                hook.run();
            }
            return value;
        }

        @Override
        public String getCacheName() {
            return "fake";
        }

        @Override
        public V put(K key, V value, long lifespan, TimeUnit unit) {
            return put(key, value);
        }

        @Override
        public V putIfAbsent(K key, V value, long lifespan, TimeUnit unit) {
            return putIfAbsent(key, value);
        }

        @Override
        public void putAll(Map<? extends K, ? extends V> map, long lifespan, TimeUnit unit) {
            putAll(map);
        }

        @Override
        public V replace(K key, V value, long lifespan, TimeUnit unit) {
            return replace(key, value);
        }

        @Override
        public boolean replace(K key, V oldValue, V value, long lifespan, TimeUnit unit) {
            return replace(key, oldValue, value);
        }

        @Override
        public V put(K key, V value, long lifespan, TimeUnit lifespanUnit, long maxIdleTime, TimeUnit maxIdleTimeUnit) {
            return put(key, value);
        }

        @Override
        public V putIfAbsent(K key, V value, long lifespan, TimeUnit lifespanUnit, long maxIdleTime,
                             TimeUnit maxIdleTimeUnit) {
            return putIfAbsent(key, value);
        }
    }
}
