/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.engine.internal.TurnNotStored;
import ai.labs.eddi.engine.model.TurnError;
import java.time.Instant;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;

import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ChatThreadConversations;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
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
    private ChannelConnectionCredentials credentials;
    private ChatThreadConversations threads;
    private IConversationService conversationService;
    private TeamsConnectorClient connector;
    private ITeamsConversationReferenceStore references;
    private TeamsActivityHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        channelStore = mock(IChannelIntegrationStore.class);
        IDocumentDescriptorStore descriptorStore = mock(IDocumentDescriptorStore.class);
        when(descriptorStore.readDescriptors(eq("ai.labs.channel"), anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(descriptors);
        IDeploymentStatusReader agentAdmin = mock(IDeploymentStatusReader.class);
        when(agentAdmin.readAllDeploymentStatuses(any())).thenReturn(List.of());
        ICacheFactory cacheFactory = mock(ICacheFactory.class);
        ICache<String, ChannelTarget> locks = mock(ICache.class);
        Map<String, ChannelTarget> lockMap = new ConcurrentHashMap<>();
        when(locks.get(any())).thenAnswer(inv -> lockMap.get(inv.getArgument(0)));
        when(locks.put(any(), any())).thenAnswer(inv -> lockMap.put(inv.getArgument(0), inv.getArgument(1)));
        when(cacheFactory.<String, ChannelTarget>getCache(anyString(), any(Duration.class))).thenReturn(locks);
        router = new ChannelTargetRouter(channelStore, descriptorStore, agentAdmin, mock(IAgentStore.class), mock(SecretResolver.class), null,
                cacheFactory, TeamsChannelTypeTest.registry());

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
        handler = new TeamsActivityHandler(router, new TeamsChannelType(), credentials, threads, conversationService, connector, references,
                TeamsMetrics.none(), 5, 200);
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
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq("agent says hi"), eq(false), eq(false));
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
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq("fresh answer"), anyBoolean(), anyBoolean());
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

        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq("_Checking with a colleague._"), anyBoolean(),
                anyBoolean());
        verify(connector, times(2)).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq(TeamsActivityHandler.AWAITING_NOTICE));
        verify(connector, never()).sendText(any(), any(), any(), any(), eq(SlackHitlSupport.NO_TEXT_OUTPUT));
        verify(connector, never()).sendText(any(), any(), any(), any(), eq(SlackHitlSupport.NO_TEXT_OUTPUT), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("an answer whose post was cut off is not reported as undelivered: it may be there")
    void unknownDeliveryGetsItsOwnNotice() throws Exception {
        integration("dm", APP, null, "agent-dm");
        doAnswer(inv -> {
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(answer("The answer"));
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        when(connector.sendText(any(), any(), any(), any(), eq("The answer"), anyBoolean(), anyBoolean()))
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
        verify(connector, never()).sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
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
        verify(connector, never()).sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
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
        verify(connector, never()).sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("an identity that cannot be proven right now is dropped too, but counted apart from a mismatch")
    void identityUnverified() throws Exception {
        var registry = new SimpleMeterRegistry();
        handler = new TeamsActivityHandler(router, new TeamsChannelType(), credentials, threads, conversationService, connector, references,
                new TeamsMetrics(registry), 5, 200);
        integration("dm", APP, null, "agent-dm");
        when(credentials.checkRequiredIdentity(any(), any())).thenReturn(ChannelConnectionCredentials.IdentityCheck.UNVERIFIED);
        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        verify(threads, never()).open(anyString(), anyString(), anyString());
        assertEquals(1.0, registry.counter("eddi_teams_activities_total", "outcome", TeamsMetrics.IDENTITY_UNVERIFIED).count());
        assertEquals(0.0, registry.counter("eddi_teams_activities_total", "outcome", TeamsMetrics.IDENTITY_MISMATCH).count());

        // A click's sender waits for the result, so they are told.
        var click = (ObjectNode) message("a:personal-1", "personal", TENANT, "");
        click.put("type", "invoke").put("name", TeamsFeedback.INVOKE_NAME);
        assertThrows(IllegalStateException.class, () -> handler.handleNow(APP, click));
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
        verify(connector, never()).sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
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
        verify(connector, never()).sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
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
        verify(connector, never()).sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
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
        verify(connector, never()).sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("an answer is posted with the feedback options, and the posted message is remembered for its conversation and owner")
    void answerWithFeedback() throws Exception {
        integration("dm", APP, null, "agent-dm");
        TeamsFeedback feedback = mock(TeamsFeedback.class);
        var options = new TeamsFeedback.ReplyOptions(true, true, 24, 2, Instant.now());
        when(feedback.optionsFor(any(), eq("conv-1"), any())).thenReturn(options);
        when(connector.sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean())).thenReturn("msg-9");
        handler.feedback = feedback;

        handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));

        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq("agent says hi"), eq(true), eq(true));
        verify(feedback).remember(eq(APP), any(), eq("msg-9"), eq("conv-1"), eq("teams:" + APP + ":" + TENANT + ":" + USER), eq(options));
    }

    @Test
    @DisplayName("a turn that was not stored, or that gave no text, is answered without the AI label and buttons")
    void noticesAreNotAnswers() throws Exception {
        integration("dm", APP, null, "agent-dm");
        handler.feedback = mock(TeamsFeedback.class);
        var notStored = new SimpleConversationMemorySnapshot();
        notStored.setError(new TurnError(TurnNotStored.ERROR_CODE, false, null, "not stored"));
        for (var snapshot : List.of(notStored, new SimpleConversationMemorySnapshot())) {
            doAnswer(inv -> {
                inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            handler.handle(APP, message("a:personal-1", "personal", TENANT, "hello"));
        }
        verify(connector, times(2)).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), anyString());
        verify(connector, never()).sendText(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean());
        verify(handler.feedback, never()).remember(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a feedback invoke goes to the feedback handler, after the same tenant and identity checks as a message")
    void feedbackInvoke() throws Exception {
        integration("dm", APP, null, "agent-dm");
        TeamsFeedback feedback = mock(TeamsFeedback.class);
        handler.feedback = feedback;
        Map<String, Object> invoke = new HashMap<>(MAPPER.convertValue(message("a:personal-1", "personal", TENANT, ""), Map.class));
        invoke.put("type", "invoke");
        invoke.put("name", "message/submitAction");

        handler.handle(APP, MAPPER.valueToTree(invoke));
        verify(feedback).handleFeedback(eq(APP), eq(TENANT), any());

        invoke.put("conversation", Map.of("id", "a:personal-1", "conversationType", "personal", "tenantId", FOREIGN_TENANT));
        invoke.put("channelData", Map.of("tenant", Map.of("id", FOREIGN_TENANT)));
        handler.handle(APP, MAPPER.valueToTree(invoke));
        verify(feedback, times(1)).handleFeedback(any(), any(), any());
    }

    @Test
    @DisplayName("two bots in one conversation lock their targets under different keys")
    void threadKeyCarriesTheApp() throws Exception {
        var activity = TeamsActivityHandler.parse(message(CHANNEL + ";messageid=1", "channel", TENANT, "hi"));
        assertNotEquals(TeamsActivityHandler.threadKey(APP, activity), TeamsActivityHandler.threadKey(OTHER_APP, activity));
        assertTrue(TeamsActivityHandler.threadKey(APP, activity).endsWith(CHANNEL + ";messageid=1"));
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
}
