/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupStartEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.SpeakerCompleteEvent;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;

import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ChatThreadConversations;
import ai.labs.eddi.integrations.channels.ObserveGate;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import ai.labs.eddi.secrets.SecretResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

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
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class TeamsActivityHandlerTest {

    static final String APP = "11111111-2222-3333-4444-555555555555";
    static final String OTHER_APP = "22222222-2222-3333-4444-555555555555";
    static final String TENANT = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    static final String FOREIGN_TENANT = "ffffffff-bbbb-cccc-dddd-eeeeeeeeeeee";
    static final String USER = "33333333-2222-3333-4444-555555555555";
    static final String SERVICE_URL = "https://smba.trafficmanager.net/emea/";
    static final String CHANNEL = "19:general@thread.tacv2";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private IChannelIntegrationStore channelStore;
    private final List<DocumentDescriptor> descriptors = new ArrayList<>();
    private int nextId;
    private ChannelTargetRouter router;
    private Supplier<ChannelTargetRouter> routers;
    private ChannelConnectionCredentials credentials;
    private ChatThreadConversations threads;
    private IConversationService conversationService;
    private TeamsConnectorClient connector;
    private ITeamsConversationReferenceStore references;
    private TeamsActivityHandler handler;
    private TeamsHitlSupport hitl;
    private TeamsGroupDiscussions discussions;
    private IGroupConversationService groupService;
    private ObserveGate observeGate;
    private ToolCostTracker costs;
    private Map<String, ChannelTarget> lockMap;

    @BeforeEach
    void setUp() throws Exception {
        channelStore = mock(IChannelIntegrationStore.class);
        IDocumentDescriptorStore descriptorStore = mock(IDocumentDescriptorStore.class);
        when(descriptorStore.readDescriptors(eq("ai.labs.channel"), anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(descriptors);
        IDeploymentStatusReader agentAdmin = mock(IDeploymentStatusReader.class);
        when(agentAdmin.readAllDeploymentStatuses(any())).thenReturn(List.of());
        ICacheFactory cacheFactory = mock(ICacheFactory.class);
        ICache<String, ChannelTarget> locks = mock(ICache.class);
        lockMap = new ConcurrentHashMap<>();
        when(locks.get(any())).thenAnswer(inv -> lockMap.get(inv.getArgument(0)));
        when(locks.put(any(), any())).thenAnswer(inv -> lockMap.put(inv.getArgument(0), inv.getArgument(1)));
        when(cacheFactory.<String, ChannelTarget>getCache(anyString(), any(Duration.class))).thenReturn(locks);
        routers = () -> new ChannelTargetRouter(channelStore, descriptorStore, agentAdmin, mock(IAgentStore.class), mock(SecretResolver.class),
                null, cacheFactory, TeamsChannelTypeTest.registry());
        router = routers.get();

        credentials = mock(ChannelConnectionCredentials.class);
        when(credentials.checkRequiredIdentity(any(), any())).thenReturn(ChannelConnectionCredentials.IdentityCheck.HELD);
        threads = mock(ChatThreadConversations.class);
        when(threads.open(anyString(), anyString(), anyString())).thenReturn(new ChatThreadConversations.ThreadConversation("conv-1", false, null));
        conversationService = mock(IConversationService.class);
        doAnswer(inv -> {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output", List.of("agent says hi"));
            snapshot.setConversationOutputs(List.of(output));
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        connector = mock(TeamsConnectorClient.class);
        references = mock(ITeamsConversationReferenceStore.class);
        hitl = mock(TeamsHitlSupport.class);
        groupService = mock(IGroupConversationService.class);
        observeGate = mock(ObserveGate.class);
        costs = mock(ToolCostTracker.class);
        discussions = new TeamsGroupDiscussions(groupService, mock(IAgentGroupStore.class), connector, TeamsMetrics.none());
        handler = newHandler();
    }

    private TeamsActivityHandler newHandler() {
        return new TeamsActivityHandler(router, new TeamsChannelType(), credentials, threads, conversationService, connector, references,
                hitl, discussions, observeGate, costs, TeamsMetrics.none(), 5, 200);
    }

    /**
     * The router caches the integrations; a fresh one reads them as a save would
     * make it.
     */
    private void integrationsChanged() {
        router = routers.get();
        handler = newHandler();
    }

    private ChannelIntegrationConfiguration integration(String name, String appId, String conversationId, String agentId) throws Exception {
        String id = String.format("5262b802dc6c4008b5%02x", nextId++);
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/" + id + "?version=1"));
        descriptors.add(descriptor);
        var config = new ChannelIntegrationConfiguration();
        config.setName(name);
        config.setChannelType("teams");
        config.setDefaultTargetName("assistant");
        var target = new ChannelTarget();
        target.setName("assistant");
        target.setTargetId(agentId);
        target.setType(ChannelTarget.TargetType.AGENT);
        config.setTargets(List.of(target));
        Map<String, String> pc = new HashMap<>();
        pc.put("appId", appId);
        pc.put("tenantId", TENANT);
        pc.put("connection", "teams-bot");
        if (conversationId != null) {
            pc.put("conversationId", conversationId);
        }
        config.setPlatformConfig(pc);
        when(channelStore.read(id, 1)).thenReturn(config);
        return config;
    }

    private static JsonNode message(String conversationId, String conversationType, String tenant, String text) throws Exception {
        Map<String, Object> activity = new HashMap<>();
        activity.put("type", "message");
        activity.put("id", "act-1");
        activity.put("channelId", "msteams");
        activity.put("serviceUrl", SERVICE_URL);
        activity.put("text", text);
        activity.put("from", Map.of("id", "29:user", "aadObjectId", USER));
        activity.put("recipient", Map.of("id", "28:" + APP, "name", "Bot"));
        activity.put("conversation", Map.of("id", conversationId, "conversationType", conversationType, "tenantId", tenant));
        activity.put("channelData", Map.of("tenant", Map.of("id", tenant)));
        activity.put("entities", List.of(Map.of("type", "mention", "text", "<at>Bot</at>", "mentioned", Map.of("id", "28:" + APP))));
        return MAPPER.valueToTree(activity);
    }

    @Test
    @DisplayName("a personal chat reaches the app's channel-less integration, with a teams: identity")
    void personalChat() throws Exception {
        integration("dm", APP, null, "agent-dm");
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(threads).open(eq("agent-dm"), eq("teams:" + APP + ":" + TENANT + ":" + USER), anyString());
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq("agent says hi"));
        verify(references).upsert(any());
    }

    @Test
    @DisplayName("a channel thread goes to the integration bound to the channel, the bot mention stripped")
    void channelThread() throws Exception {
        integration("dm", APP, null, "agent-dm");
        integration("general", APP, CHANNEL, "agent-general");
        doAnswer(inv -> {
            assertEquals("what's up", inv.getArgument(4, InputData.class).getInput());
            var snapshot = new SimpleConversationMemorySnapshot();
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, message(CHANNEL + ";messageid=1700000000000", "channel", TENANT, "<at>Bot</at> what's up"));
        verify(threads).open(eq("agent-general"), anyString(), anyString());
    }

    @Test
    @DisplayName("the conversation a message opens leads back to the reference stored for it, so an approval's outcome finds its way")
    void intentLeadsToTheStoredReference() throws Exception {
        integration("dm", APP, null, "agent-dm");
        integration("general", APP, CHANNEL, "agent-general");
        doAnswer(inv -> {
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(answer("hi"));
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

        handler.handle(APP, message(CHANNEL + ";messageid=17", "channel", TENANT, "<at>Bot</at> hello"));
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));

        var userIds = ArgumentCaptor.forClass(String.class);
        var intents = ArgumentCaptor.forClass(String.class);
        var stored = ArgumentCaptor.forClass(TeamsConversationReference.class);
        verify(threads, times(2)).open(anyString(), userIds.capture(), intents.capture());
        verify(references, times(2)).upsert(stored.capture());
        for (int i = 0; i < 2; i++) {
            var route = TeamsHitlResumeObserver.parseIntent(intents.getAllValues().get(i));
            assertEquals(stored.getAllValues().get(i).appId(), route.appId());
            assertEquals(stored.getAllValues().get(i).conversationId(), route.conversationId());
            assertEquals(stored.getAllValues().get(i).tenantId(), TeamsUserIdentity.tenantOf(userIds.getAllValues().get(i)));
        }
        assertEquals(CHANNEL + ";messageid=17", stored.getAllValues().get(0).conversationId(), "the thread, not only its channel");
    }

    @Test
    @DisplayName("the turn carries the moment the handler stops waiting, so a turn still queued then is dropped")
    void turnCarriesTheCallerDeadline() throws Exception {
        integration("dm", APP, null, "agent-dm");
        var input = new AtomicReference<InputData>();
        doAnswer(inv -> {
            input.set(inv.getArgument(4, InputData.class));
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        long before = System.currentTimeMillis();
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        long after = System.currentTimeMillis();
        Long givesUpAt = input.get().getCallerGivesUpAtEpochMs();
        assertNotNull(givesUpAt);
        assertTrue(givesUpAt >= before + 5_000 && givesUpAt <= after + 5_000, "deadline " + givesUpAt);
    }

    @Test
    @DisplayName("no more activities are accepted than there are slots; a finished one frees its slot")
    void acceptedWorkIsBounded() throws Exception {
        handler = new TeamsActivityHandler(router, new TeamsChannelType(), credentials, threads, conversationService, connector, references,
                hitl, new TeamsGroupDiscussions(groupService, mock(IAgentGroupStore.class), connector, TeamsMetrics.none()), observeGate, costs,
                TeamsMetrics.none(), 5, 1);
        integration("dm", APP, null, "agent-dm");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(inv -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

        handler.handleAsync(APP, message("a:personal-1", "personal", TENANT, "first"));
        assertTrue(started.await(10, TimeUnit.SECONDS));
        assertEquals(0, handler.freeSlots());
        assertThrows(RejectedExecutionException.class, () -> handler.handleAsync(APP, message("a:personal-1", "personal", TENANT, "second")));

        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (handler.freeSlots() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, handler.freeSlots());
    }

    @Test
    @DisplayName("a turn the engine dropped at the caller deadline ends as the timeout, not as an ended conversation")
    void droppedAtTheDeadlineIsTheTimeout() throws Exception {
        integration("dm", APP, null, "agent-dm");
        doAnswer(inv -> {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.ENDED);
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onCallerGone(snapshot);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), contains("took longer"));
        verify(threads, never()).replaceEnded(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("the wait ends at the stamped deadline, even when say() itself took part of it")
    void waitEndsAtTheStampedDeadline() throws Exception {
        AtomicLong now = new AtomicLong(1_000_000L);
        handler.clock = now::get;
        integration("dm", APP, null, "agent-dm");
        CountDownLatch noticePosted = new CountDownLatch(1);
        doAnswer(inv -> {
            noticePosted.countDown();
            return null;
        }).when(connector).sendText(any(), any(), any(), any(), contains("took longer"));
        doAnswer(inv -> {
            // say() itself uses up the whole 5 s budget on the controlled clock. The answer
            // comes only after the timeout notice was posted (or after 2 s of real time,
            // which a wait measured afresh instead of from the deadline would still catch).
            now.addAndGet(5_001);
            var responseHandler = inv.getArgument(6, IConversationService.ConversationResponseHandler.class);
            var late = new Thread(() -> {
                try {
                    noticePosted.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                responseHandler.onComplete(answer("too late"));
            });
            late.setDaemon(true);
            late.start();
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), contains("took longer"));
        verify(connector, never()).sendText(any(), any(), any(), any(), eq("too late"));
    }

    @Test
    @DisplayName("an ended conversation is replaced within the first budget, under the same deadline")
    void replacementSharesTheFirstDeadline() throws Exception {
        AtomicLong now = new AtomicLong(1_000_000L);
        handler.clock = now::get;
        integration("dm", APP, null, "agent-dm");
        when(threads.replaceEnded(anyString(), anyString(), anyString(), eq("conv-1"), any()))
                .thenReturn(new ChatThreadConversations.ThreadConversation("conv-2", true, null));
        List<Long> deadlines = new ArrayList<>();
        doAnswer(inv -> {
            deadlines.add(inv.getArgument(4, InputData.class).getCallerGivesUpAtEpochMs());
            now.addAndGet(1_000);
            var responseHandler = inv.getArgument(6, IConversationService.ConversationResponseHandler.class);
            if ("conv-1".equals(inv.getArgument(0))) {
                var ended = new SimpleConversationMemorySnapshot();
                ended.setConversationState(ConversationState.ENDED);
                responseHandler.onSkipped(ended);
            } else {
                responseHandler.onComplete(answer("fresh answer"));
            }
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq("fresh answer"));
        assertEquals(List.of(1_005_000L, 1_005_000L), deadlines, "the replacement must not get a fresh budget");
    }

    @Test
    @DisplayName("an ended conversation found after the budget ran out is not replaced: the user gets the timeout notice")
    void noReplacementOnceTheBudgetIsSpent() throws Exception {
        AtomicLong now = new AtomicLong(1_000_000L);
        handler.clock = now::get;
        integration("dm", APP, null, "agent-dm");
        doAnswer(inv -> {
            now.addAndGet(5_000);
            var ended = new SimpleConversationMemorySnapshot();
            ended.setConversationState(ConversationState.ENDED);
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onSkipped(ended);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), contains("took longer"));
        verify(threads, never()).replaceEnded(anyString(), anyString(), anyString(), anyString(), any());
        verify(conversationService, times(1)).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("text in italics said before a pause is posted; the no-text placeholder is not")
    void italicTextBeforeAPauseIsPosted() throws Exception {
        integration("dm", APP, null, "agent-dm");
        var said = new AtomicReference<>("_Checking with a colleague._");
        doAnswer(inv -> {
            var snapshot = answer(said.get());
            snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        said.set(SlackHitlSupport.NO_TEXT_OUTPUT);
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello again"));

        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq("_Checking with a colleague._"));
        verify(connector, times(2)).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq(ChatHitlNotices.PAUSE_NOTICE));
        verify(connector, never()).sendText(any(), any(), any(), any(), eq(SlackHitlSupport.NO_TEXT_OUTPUT));
    }

    @Test
    @DisplayName("an answer whose post was cut off is not reported as undelivered: it may be there")
    void unknownDeliveryGetsItsOwnNotice() throws Exception {
        integration("dm", APP, null, "agent-dm");
        doAnswer(inv -> {
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(answer("The answer"));
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        when(connector.sendText(any(), any(), any(), any(), eq("The answer")))
                .thenThrow(new TeamsDeliveryException("connection lost", new IOException("reset"), true));

        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));

        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq(TeamsActivityHandler.DELIVERY_UNKNOWN_TEXT));
        verify(connector, never()).sendText(any(), any(), any(), any(), eq(TeamsActivityHandler.DELIVERY_FAILED_TEXT));
    }

    @Test
    @DisplayName("an answer whose text renders blank is replaced by a short notice, not posted as nothing")
    void blankAnswerGetsANotice() throws Exception {
        integration("dm", APP, null, "agent-dm");
        doAnswer(inv -> {
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(answer("   "));
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq(TeamsActivityHandler.NO_TEXT_REPLY));
        verify(connector, never()).sendText(any(), any(), any(), any(), eq("   "));
    }

    private static SimpleConversationMemorySnapshot answer(String text) {
        var snapshot = new SimpleConversationMemorySnapshot();
        var output = new ConversationOutput();
        output.put("output", List.of(text));
        snapshot.setConversationOutputs(List.of(output));
        return snapshot;
    }

    @Test
    @DisplayName("a submission the executor refuses gives its slot back")
    void refusedSubmissionFreesItsSlot() throws Exception {
        handler.shutdown();
        assertThrows(RejectedExecutionException.class, () -> handler.handleAsync(APP, message("a:personal-1", "personal", TENANT, "hello")));
        assertEquals(200, handler.freeSlots());
    }

    @Test
    @DisplayName("a tenant the integration does not accept is dropped, before anything is stored or answered")
    void foreignTenant() throws Exception {
        integration("dm", APP, null, "agent-dm");
        handler.handle(APP, message("a:personal-1", "personal", FOREIGN_TENANT, "hello"));
        verify(threads, never()).open(anyString(), anyString(), anyString());
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
        verify(references, never()).upsert(any());
    }

    @Test
    @DisplayName("a missing tenant is dropped: fail closed")
    void missingTenant() throws Exception {
        integration("dm", APP, null, "agent-dm");
        var activity = (ObjectNode) message("a:personal-1", "personal", TENANT, "hello");
        activity.remove("channelData");
        ((ObjectNode) activity.get("conversation")).remove("tenantId");
        handler.handle(APP, activity);
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a channel bound to another app's integration is not answered by this app")
    void channelOfAnotherApp() throws Exception {
        integration("general-other", OTHER_APP, CHANNEL, "agent-other");
        handler.handle(APP, message(CHANNEL, "channel", TENANT, "<at>Bot</at> hi"));
        verify(threads, never()).open(eq("agent-other"), anyString(), anyString());
    }

    @Test
    @DisplayName("an integration whose connection is not the app's own is ignored")
    void connectionNotTheAppsOwn() throws Exception {
        integration("dm", APP, null, "agent-dm");
        when(credentials.checkRequiredIdentity(any(), any())).thenReturn(ChannelConnectionCredentials.IdentityCheck.MISMATCH);
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(threads, never()).open(anyString(), anyString(), anyString());
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("an identity that cannot be proven right now is dropped too, but counted apart from a mismatch")
    void identityUnverified() throws Exception {
        var registry = new SimpleMeterRegistry();
        handler = new TeamsActivityHandler(router, new TeamsChannelType(), credentials, threads, conversationService, connector, references,
                hitl, new TeamsGroupDiscussions(groupService, mock(IAgentGroupStore.class), connector, TeamsMetrics.none()), observeGate, costs,
                new TeamsMetrics(registry), 5,
                200);
        integration("dm", APP, null, "agent-dm");
        when(credentials.checkRequiredIdentity(any(), any())).thenReturn(ChannelConnectionCredentials.IdentityCheck.UNVERIFIED);
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(threads, never()).open(anyString(), anyString(), anyString());
        assertEquals(1.0, registry.counter("eddi_teams_activities_total", "outcome", TeamsMetrics.IDENTITY_UNVERIFIED).count());
        assertEquals(0.0, registry.counter("eddi_teams_activities_total", "outcome", TeamsMetrics.IDENTITY_MISMATCH).count());
    }

    @Test
    @DisplayName("a conversation locked to a target the integration no longer has is routed afresh")
    void lockedTargetRemoved() throws Exception {
        integration("general", APP, CHANNEL, "agent-general");
        var removed = new ChannelTarget();
        removed.setName("assistant");
        removed.setTargetId("agent-removed");
        removed.setType(ChannelTarget.TargetType.AGENT);
        var activity = message(CHANNEL + ";messageid=r1", "channel", TENANT, "<at>Bot</at> hi");
        router.lockThreadTarget("teams", CHANNEL, TeamsActivityHandler.threadKey(APP, TeamsActivityHandler.parse(activity)), removed);
        handler.handle(APP, activity);
        verify(threads, never()).open(eq("agent-removed"), anyString(), anyString());
        verify(threads).open(eq("agent-general"), anyString(), anyString());
    }

    @Test
    void servesComparesNameTypeAndTargetId() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        ChannelTarget same = new ChannelTarget();
        same.setName("assistant");
        same.setTargetId("agent-general");
        same.setType(ChannelTarget.TargetType.AGENT);
        assertTrue(TeamsActivityHandler.serves(config, same));
        same.setTargetId("agent-other");
        assertFalse(TeamsActivityHandler.serves(config, same));
    }

    @Test
    @DisplayName("an app no integration declares has nothing to answer")
    void unknownApp() throws Exception {
        integration("dm", APP, null, "agent-dm");
        assertTrue(handler.isKnownApp(APP));
        assertFalse(handler.isKnownApp(OTHER_APP));
        handler.handle(OTHER_APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(threads, never()).open(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("the bot's own messages are ignored")
    void ownMessage() throws Exception {
        integration("dm", APP, null, "agent-dm");
        var activity = (ObjectNode) message("a:personal-1", "personal", TENANT, "hello");
        activity.set("from", MAPPER.valueToTree(Map.of("id", "28:" + APP)));
        handler.handle(APP, activity);
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
        // Ignored, not processed without a reply: no conversation reference is written.
        verify(references, never()).upsert(any());
    }

    @Test
    @DisplayName("a mention-only message gets the help text")
    void mentionOnly() throws Exception {
        integration("dm", APP, null, "agent-dm");
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "<at>Bot</at>"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq(TeamsActivityHandler.HELP_TEXT));
    }

    @Test
    @DisplayName("being added to a conversation posts the welcome")
    void welcome() throws Exception {
        integration("dm", APP, null, "agent-dm");
        Map<String, Object> activity = new HashMap<>();
        activity.put("type", "conversationUpdate");
        activity.put("serviceUrl", SERVICE_URL);
        activity.put("recipient", Map.of("id", "28:" + APP));
        activity.put("conversation", Map.of("id", "a:personal-1", "conversationType", "personal"));
        activity.put("channelData", Map.of("tenant", Map.of("id", TENANT)));
        activity.put("membersAdded", List.of(Map.of("id", "28:" + APP)));
        handler.handle(APP, MAPPER.valueToTree(activity));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), any(), eq(TeamsActivityHandler.WELCOME_TEXT));
    }

    @Test
    @DisplayName("two tenant ids that disagree leave the activity without a tenant: refused")
    void conflictingTenants() throws Exception {
        integration("dm", APP, null, "agent-dm");
        var activity = (ObjectNode) message("a:personal-1", "personal", TENANT, "hello");
        ((ObjectNode) activity.get("conversation")).put("tenantId", FOREIGN_TENANT);
        handler.handle(APP, activity);
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
        verify(references, never()).upsert(any());
    }

    @Test
    @DisplayName("a targeted (private) message is never answered in the open")
    void targetedIgnored() throws Exception {
        integration("dm", APP, null, "agent-dm");
        var activity = (ObjectNode) message(CHANNEL, "channel", TENANT, "<at>Bot</at> secret question");
        activity.set("recipient", MAPPER.valueToTree(Map.of("id", "28:" + APP, "isTargeted", true)));
        handler.handle(APP, activity);
        verify(threads, never()).open(anyString(), anyString(), anyString());
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("the bot being removed deletes the conversation reference and sends nothing")
    void botRemoved() throws Exception {
        integration("dm", APP, null, "agent-dm");
        Map<String, Object> activity = new HashMap<>();
        activity.put("type", "conversationUpdate");
        activity.put("serviceUrl", SERVICE_URL);
        activity.put("recipient", Map.of("id", "28:" + APP));
        activity.put("conversation", Map.of("id", CHANNEL, "conversationType", "channel"));
        activity.put("channelData", Map.of("tenant", Map.of("id", TENANT)));
        activity.put("membersRemoved", List.of(Map.of("id", "28:" + APP)));
        handler.handle(APP, MAPPER.valueToTree(activity));
        verify(references).delete(APP, CHANNEL);
        verify(references, never()).upsert(any());
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("two bots in one conversation lock their targets under different keys")
    void threadKeyCarriesTheApp() throws Exception {
        var activity = TeamsActivityHandler.parse(message(CHANNEL + ";messageid=1", "channel", TENANT, "hi"));
        assertNotEquals(TeamsActivityHandler.threadKey(APP, activity), TeamsActivityHandler.threadKey(OTHER_APP, activity));
        assertEquals(APP + "|" + CHANNEL + "|1", TeamsActivityHandler.threadKey(APP, activity));
    }

    @Test
    @DisplayName("a turn that pauses posts the pause notice with its reason and hands the pause to the approval card")
    void pauseNotifiesApprovers() throws Exception {
        integration("dm", APP, null, "agent-dm");
        doAnswer(inv -> {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        var bookmark = new ConversationMemorySnapshot();
        bookmark.setHitlPauseReason("needs *sign-off*");
        when(hitl.loadBookmark("conv-1")).thenReturn(bookmark);
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "delete it"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"),
                eq(ChatHitlNotices.PAUSE_NOTICE + "\n\n> needs \\*sign-off\\*"));
        verify(hitl).notifyApprovers(any(), eq(APP), eq("conv-1"), eq("agent-dm"), eq(bookmark));
    }

    @Test
    @DisplayName("a message to an already paused conversation says so and makes sure the pause has its card")
    void alreadyPaused() throws Exception {
        integration("dm", APP, null, "agent-dm");
        doThrow(new IConversationService.ConversationAwaitingApprovalException("paused")).when(conversationService)
                .say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        var bookmark = new ConversationMemorySnapshot();
        when(hitl.loadBookmark("conv-1")).thenReturn(bookmark);
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello?"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq(ChatHitlNotices.STILL_AWAITING_NOTICE));
        verify(hitl).notifyApprovers(any(), eq(APP), eq("conv-1"), eq("agent-dm"), eq(bookmark));
    }

    @Test
    @DisplayName("the approval conversation of a channel-bound integration is remembered, without being answered")
    void approvalConversationIsRemembered() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        var pc = config.getPlatformConfig();
        pc.put("hitlApprovalConversationId", "19:approvers@thread.tacv2");
        config.setPlatformConfig(pc);
        Map<String, Object> added = new HashMap<>();
        added.put("type", "conversationUpdate");
        added.put("serviceUrl", SERVICE_URL);
        added.put("recipient", Map.of("id", "28:" + APP));
        added.put("conversation", Map.of("id", "19:approvers@thread.tacv2", "conversationType", "channel"));
        added.put("channelData", Map.of("tenant", Map.of("id", TENANT)));
        added.put("membersAdded", List.of(Map.of("id", "28:" + APP)));
        handler.handle(APP, MAPPER.valueToTree(added));
        var stored = ArgumentCaptor.forClass(ITeamsConversationReferenceStore.TeamsConversationReference.class);
        verify(references).upsert(stored.capture());
        assertEquals("19:approvers@thread.tacv2", stored.getValue().conversationId());
        verify(connector, never()).sendText(any(), any(), any(), any(), any());

        // Written again only when something a card needs has changed.
        when(references.find(APP, "19:approvers@thread.tacv2")).thenReturn(Optional.of(stored.getValue()));
        handler.handle(APP, MAPPER.valueToTree(added));
        verify(references, times(1)).upsert(any());
        added.put("serviceUrl", "https://smba.trafficmanager.net/amer/");
        handler.handle(APP, MAPPER.valueToTree(added));
        verify(references, times(2)).upsert(any());
    }

    @Test
    @DisplayName("an approval conversation in a foreign tenant is not remembered")
    void approvalConversationForeignTenant() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        var pc = config.getPlatformConfig();
        pc.put("hitlApprovalConversationId", "19:approvers@thread.tacv2");
        config.setPlatformConfig(pc);
        handler.handle(APP, message("19:approvers@thread.tacv2;messageid=1", "channel", FOREIGN_TENANT, "hi"));
        verify(references, never()).upsert(any());
    }

    @Test
    void onlyTheBotsMentionIsStripped() throws Exception {
        var activity = MAPPER.valueToTree(Map.of("entities", List.of(Map.of("type", "mention", "text", "<at>Bot</at>", "mentioned", Map.of(
                "id", "28:bot")), Map.of("type", "mention", "text", "<at>Ann</at>", "mentioned", Map.of("id", "29:ann")))));
        assertEquals("ask <at>Ann</at>", TeamsActivityHandler.stripBotMentions("<at>Bot</at> ask <at>Ann</at>", (JsonNode) activity,
                "28:bot"));
    }

    @Test
    @DisplayName("the configuration that runs the target must itself declare the app and accept the tenant")
    void stillAccepts() throws Exception {
        var config = integration("dm", APP, null, "agent-dm");
        assertTrue(handler.stillAccepts(config, config, APP, TENANT));
        assertFalse(handler.stillAccepts(config, config, OTHER_APP, TENANT), "another app");
        assertFalse(handler.stillAccepts(config, config, APP, FOREIGN_TENANT), "a tenant it does not accept");
        var newer = integration("dm", APP, null, "agent-dm");
        assertTrue(handler.stillAccepts(newer, config, APP, TENANT), "a newer configuration holding the connection");
        when(credentials.checkRequiredIdentity(any(), eq(newer))).thenReturn(ChannelConnectionCredentials.IdentityCheck.MISMATCH);
        assertFalse(handler.stillAccepts(newer, config, APP, TENANT), "a newer configuration naming another connection");
        assertTrue(handler.stillAccepts(config, config, APP, TENANT));
        verify(credentials, never()).checkRequiredIdentity(any(), eq(config));
        Map<String, String> widened = new HashMap<>(config.getPlatformConfig());
        widened.put("allowedTenantIds", FOREIGN_TENANT);
        config.setPlatformConfig(widened);
        assertTrue(handler.stillAccepts(config, config, APP, FOREIGN_TENANT));
    }

    // ─── T2: group discussions, follow-ups, unaddressed messages and observers ───

    /**
     * A channel or group-chat message that does not mention the bot (delivered
     * under RSC).
     */
    private static JsonNode unaddressed(String conversationId, String conversationType, String text, String replyChainId) throws Exception {
        ObjectNode node = (ObjectNode) message(conversationId, conversationType, TENANT, text);
        node.remove("entities");
        if (replyChainId != null) {
            node.set("channelData", MAPPER.valueToTree(Map.of("tenant", Map.of("id", TENANT), "replyChain", Map.of("id", replyChainId))));
        }
        return node;
    }

    private static ChannelTarget target(String name, String targetId, ChannelTarget.TargetType type, boolean observe) {
        var target = new ChannelTarget();
        target.setName(name);
        target.setTargetId(targetId);
        target.setType(type);
        target.setObserveMode(observe);
        return target;
    }

    private ChannelIntegrationConfiguration groupChannel() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        config.setDefaultTargetName("panel");
        config.setTargets(List.of(target("panel", "group-1", ChannelTarget.TargetType.GROUP, false)));
        return config;
    }

    private static ObserveGate.Match observed(ChannelTarget target) {
        return new ObserveGate.Match(target, new ObserveGate.Verdict(true, ObserveGate.Reason.MATCHED));
    }

    @Test
    @DisplayName("a group target in a channel starts the discussion in the user's reply chain")
    void groupInChannel() throws Exception {
        groupChannel();
        handler.handle(APP, message(CHANNEL + ";messageid=r1", "channel", TENANT, "<at>Bot</at> ship it?"));
        verify(groupService).startAndDiscussAsync(eq("group-1"), eq("ship it?"), eq("teams:" + APP + ":" + TENANT + ":" + USER), any());
        verify(threads, never()).open(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("a group target in a group chat is refused with a message: there are no reply chains")
    void groupInGroupChat() throws Exception {
        groupChannel();
        handler.handle(APP, message(CHANNEL, "groupChat", TENANT, "<at>Bot</at> ship it?"));
        verify(groupService, never()).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
        verify(connector).sendText(any(), eq(SERVICE_URL), eq(CHANNEL), eq("act-1"), eq(TeamsGroupDiscussions.NOT_IN_A_CHANNEL));
        assertTrue(lockMap.isEmpty(), "a refused discussion binds nothing, so the next mention is routed afresh");
    }

    /**
     * Starts a discussion and lets member agent-a post its first contribution, as
     * post "post-a".
     */
    private ChannelIntegrationConfiguration discussionWithMemberA() throws Exception {
        var config = groupChannel();
        when(connector.sendText(any(), eq(SERVICE_URL), eq(CHANNEL), isNull(), anyString())).thenReturn("post-a");
        handler.handle(APP, message(CHANNEL + ";messageid=r1", "channel", TENANT, "<at>Bot</at> ship it?"));
        ArgumentCaptor<GroupDiscussionEventListener> listener = ArgumentCaptor.forClass(GroupDiscussionEventListener.class);
        verify(groupService).startAndDiscussAsync(anyString(), anyString(), anyString(), listener.capture());
        listener.getValue().onGroupStart(new GroupStartEvent("gc-1", "group-1", "ship it?", "ROUND_TABLE", 1, List.of("agent-a")));
        listener.getValue().onSpeakerComplete(new SpeakerCompleteEvent("agent-a", "Alice", "Yes, ship.", 0, "p", null, null, null));
        return config;
    }

    @Test
    @DisplayName("a reply in a member's chain goes to that member with the discussion context, even without a mention")
    void followUpWithoutMention() throws Exception {
        discussionWithMemberA();
        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=post-a", "channel", "why?", "post-a"));
        verify(threads).open(eq("agent-a"), anyString(), anyString());
        verify(conversationService).say(anyString(), any(), any(), any(), input.capture(), anyBoolean(), any());
        assertTrue(input.getValue().getInput().contains("Your contribution: \"Yes, ship.\""));
        assertTrue(input.getValue().getInput().endsWith("User follow-up question: why?"));
    }

    @Test
    @DisplayName("an @mention in a member's chain is a follow-up too, not a new discussion")
    void followUpWithMention() throws Exception {
        discussionWithMemberA();
        ObjectNode reply = (ObjectNode) message(CHANNEL + ";messageid=post-a", "channel", TENANT, "<at>Bot</at> why?");
        reply.set("channelData", MAPPER.valueToTree(Map.of("tenant", Map.of("id", TENANT), "replyChain", Map.of("id", "post-a"))));
        handler.handle(APP, reply);
        verify(threads).open(eq("agent-a"), anyString(), anyString());
        verify(groupService).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("once the group is no longer a target of the integration, its members take no more follow-ups")
    void followUpOfARemovedGroup() throws Exception {
        var config = discussionWithMemberA();
        config.setTargets(List.of(target("panel", "group-2", ChannelTarget.TargetType.GROUP, false)));
        integrationsChanged();
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=post-a", "channel", "why?", "post-a"));
        verify(threads, never()).open(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("an unaddressed reply in a chain bound to a target the integration no longer has is ignored")
    void unaddressedReplyToARemovedTarget() throws Exception {
        integration("general", APP, CHANNEL, "agent-general");
        JsonNode activity = unaddressed(CHANNEL + ";messageid=r1", "channel", "and then?", "r1");
        router.lockThreadTarget("teams", CHANNEL, TeamsActivityHandler.threadKey(APP, TeamsActivityHandler.parse(activity)),
                target("assistant", "agent-removed", ChannelTarget.TargetType.AGENT, false));
        handler.handle(APP, activity);
        verify(threads, never()).open(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("another app's reply in the same chain is not a follow-up")
    void followUpOfAnotherApp() throws Exception {
        discussionWithMemberA();
        integration("other", OTHER_APP, CHANNEL, "agent-other");
        handler.handle(OTHER_APP, unaddressed(CHANNEL + ";messageid=post-a", "channel", "why?", "post-a"));
        verify(threads, never()).open(eq("agent-a"), anyString(), anyString());
    }

    @Test
    @DisplayName("an unaddressed channel message without an observer is ignored without a word")
    void unaddressedIgnored() throws Exception {
        integration("general", APP, CHANNEL, "agent-general");
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=r1", "channel", "lunch?", "r1"));
        verify(threads, never()).open(anyString(), anyString(), anyString());
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
        verify(references, never()).upsert(any());
        verify(observeGate, never()).select(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a personal chat needs no mention")
    void personalChatWithoutMention() throws Exception {
        integration("dm", APP, null, "agent-dm");
        handler.handle(APP, unaddressed("a:personal-1", "personal", "hello", null));
        verify(threads).open(eq("agent-dm"), anyString(), anyString());
    }

    @Test
    @DisplayName("an observer the gate lets through answers in the message's chain, keyword-only, and binds the chain afterwards")
    void observerAnswers() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        ChannelTarget watcher = target("watcher", "agent-watch", ChannelTarget.TargetType.AGENT, true);
        config.setTargets(List.of(config.getTargets().get(0), watcher));
        when(observeGate.select(eq("teams"), eq(CHANNEL), any(), eq("invoice overdue"), eq(List.of()))).thenReturn(Optional.of(observed(watcher)));
        JsonNode activity = unaddressed(CHANNEL + ";messageid=r1", "channel", "invoice overdue", "r1");
        handler.handle(APP, activity);
        verify(threads).open(eq("agent-watch"), anyString(), anyString());
        verify(connector).sendText(any(), eq(SERVICE_URL), eq(CHANNEL + ";messageid=r1"), eq("act-1"), eq("agent says hi"));
        verify(references).upsert(any());
        assertEquals(watcher, lockMap.get("teams:" + CHANNEL + ":" + TeamsActivityHandler.threadKey(APP, TeamsActivityHandler.parse(activity))));
    }

    @Test
    @DisplayName("only this integration's agent observers are candidates")
    void observerCandidates() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        config.setTargets(List.of(config.getTargets().get(0), target("watcher", "agent-watch", ChannelTarget.TargetType.AGENT, true),
                target("panel", "group-1", ChannelTarget.TargetType.GROUP, true)));
        ArgumentCaptor<List<ChannelTarget>> candidates = ArgumentCaptor.forClass(List.class);
        when(observeGate.select(any(), any(), candidates.capture(), any(), any())).thenReturn(Optional.empty());
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=r1", "channel", "hi", "r1"));
        assertEquals(List.of("watcher"), candidates.getValue().stream().map(ChannelTarget::getName).toList());
        verify(threads, never()).open(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("an observer whose turn fails stays silent and binds nothing")
    void observerFailsQuietly() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        ChannelTarget watcher = target("watcher", "agent-watch", ChannelTarget.TargetType.AGENT, true);
        config.setTargets(List.of(config.getTargets().get(0), watcher));
        when(observeGate.select(any(), any(), any(), any(), any())).thenReturn(Optional.of(observed(watcher)));
        doThrow(new RuntimeException("boom")).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=r1", "channel", "invoice", "r1"));
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
        assertTrue(lockMap.isEmpty());
    }

    @Test
    @DisplayName("an observer whose turn returns nothing posts nothing and does not bind the chain")
    void observerWithNothingToSay() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        ChannelTarget watcher = target("watcher", "agent-watch", ChannelTarget.TargetType.AGENT, true);
        config.setTargets(List.of(config.getTargets().get(0), watcher));
        when(observeGate.select(any(), any(), any(), any(), any())).thenReturn(Optional.of(observed(watcher)));
        doAnswer(inv -> {
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=r1", "channel", "invoice", "r1"));
        verify(threads).open(eq("agent-watch"), anyString(), anyString());
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
        assertTrue(lockMap.isEmpty());
    }

    @Test
    @DisplayName("an observer that outlives the wait posts nothing, and is charged the rest when its turn ends")
    void observerTimeoutChargedLater() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        ChannelTarget watcher = target("watcher", "agent-watch", ChannelTarget.TargetType.AGENT, true);
        config.setTargets(List.of(config.getTargets().get(0), watcher));
        when(observeGate.select(any(), any(), any(), any(), any())).thenReturn(Optional.of(observed(watcher)));
        AtomicLong now = new AtomicLong(1_000_000L);
        handler.clock = now::get;
        var pending = new ArrayList<IConversationService.ConversationResponseHandler>();
        doAnswer(inv -> {
            pending.add(inv.getArgument(6));
            now.addAndGet(600_000);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        var spent = mock(ToolCostTracker.ConversationCostMetrics.class);
        when(spent.getTotalCost()).thenReturn(0.0, 0.25, 1.0);
        when(costs.getConversationCosts("conv-1")).thenReturn(spent);
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=r1", "channel", "invoice", "r1"));
        verify(observeGate).addCost("teams", CHANNEL, watcher, 0.25);
        pending.get(0).onComplete(new SimpleConversationMemorySnapshot());
        verify(observeGate).addCost("teams", CHANNEL, watcher, 0.75);
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
        assertTrue(lockMap.isEmpty());
    }

    @Test
    @DisplayName("an observer's tool spend is charged to its daily budget")
    void observerCostCharged() throws Exception {
        var config = integration("general", APP, CHANNEL, "agent-general");
        ChannelTarget watcher = target("watcher", "agent-watch", ChannelTarget.TargetType.AGENT, true);
        config.setTargets(List.of(config.getTargets().get(0), watcher));
        when(observeGate.select(any(), any(), any(), any(), any())).thenReturn(Optional.of(observed(watcher)));
        var before = new ToolCostTracker.ConversationCostMetrics("conv-1");
        var after = mock(ToolCostTracker.ConversationCostMetrics.class);
        when(after.getTotalCost()).thenReturn(0.25);
        when(costs.getConversationCosts("conv-1")).thenReturn(before, after);
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=r1", "channel", "invoice", "r1"));
        verify(observeGate).addCost("teams", CHANNEL, watcher, 0.25);
    }

    @Test
    @DisplayName("an unaddressed reply in a chain the bot answered in goes on with that agent")
    void lockedChainContinues() throws Exception {
        integration("general", APP, CHANNEL, "agent-general");
        ObjectNode first = (ObjectNode) message(CHANNEL + ";messageid=r1", "channel", TENANT, "<at>Bot</at> hi");
        first.set("channelData", MAPPER.valueToTree(Map.of("tenant", Map.of("id", TENANT), "replyChain", Map.of("id", "r1"))));
        handler.handle(APP, first);
        handler.handle(APP, unaddressed(CHANNEL + ";messageid=r1", "channel", "and then?", "r1"));
        verify(threads, times(2)).open(eq("agent-general"), anyString(), anyString());
        verify(observeGate, never()).select(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("an unaddressed message in a conversation the integration is not bound to is ignored")
    void unaddressedUnbound() throws Exception {
        var config = integration("dm", APP, null, "agent-dm");
        config.setTargets(List.of(config.getTargets().get(0), target("watcher", "agent-watch", ChannelTarget.TargetType.AGENT, true)));
        handler.handle(APP, unaddressed("19:other@thread.v2", "groupChat", "invoice", null));
        verify(threads, never()).open(anyString(), anyString(), anyString());
        verify(observeGate, never()).select(any(), any(), any(), any(), any());
    }

    @Test
    void replyChainFromConversationIdWhenChannelDataLacksIt() throws Exception {
        assertEquals("1700", TeamsActivityHandler.parse(message(CHANNEL + ";messageid=1700", "channel", TENANT, "x")).replyChainId());
        assertNull(TeamsActivityHandler.parse(message("a:personal", "personal", TENANT, "x")).replyChainId());
    }

    @Test
    void mentionIsReadFromEntities() throws Exception {
        assertTrue(TeamsActivityHandler.mentionsBot(message(CHANNEL, "channel", TENANT, "x"), "28:" + APP));
        assertFalse(TeamsActivityHandler.mentionsBot(message(CHANNEL, "channel", TENANT, "<at>Bot</at>"), "28:someone-else"));
    }

    @Test
    @DisplayName("an observer in a group chat answers but binds nothing: a chat has no reply chain, and binding it would capture every mention")
    void observerInGroupChat() throws Exception {
        String chat = "19:chat@thread.v2";
        var config = integration("chat", APP, chat, "agent-general");
        ChannelTarget watcher = target("watcher", "agent-watch", ChannelTarget.TargetType.AGENT, true);
        config.setTargets(List.of(config.getTargets().get(0), watcher));
        when(observeGate.select(any(), any(), any(), any(), any())).thenReturn(Optional.of(observed(watcher)));
        handler.handle(APP, unaddressed(chat, "groupChat", "invoice", null));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq(chat), eq("act-1"), eq("agent says hi"));
        assertTrue(lockMap.isEmpty());
    }

    @Test
    @DisplayName("a chain named only in channelData is answered, and its conversation keyed, under <channel>;messageid=<root>")
    void chainFromChannelDataOnly() throws Exception {
        integration("general", APP, CHANNEL, "agent-general");
        ObjectNode activity = (ObjectNode) message(CHANNEL, "channel", TENANT, "<at>Bot</at> hi");
        activity.set("channelData", MAPPER.valueToTree(Map.of("tenant", Map.of("id", TENANT), "replyChain", Map.of("id", "r9"))));
        handler.handle(APP, activity);
        verify(threads).open(eq("agent-general"), anyString(), eq("channel:teams:" + APP + ":" + CHANNEL + ";messageid=r9:agent-general"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq(CHANNEL + ";messageid=r9"), eq("act-1"), eq("agent says hi"));
    }
}
