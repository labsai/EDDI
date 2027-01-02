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
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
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
import jakarta.enterprise.inject.Instance;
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
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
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
        return integration(name, appId, conversationId, agentId, Map.of());
    }

    private ChannelIntegrationConfiguration integration(String name, String appId, String conversationId, String agentId,
                                                        Map<String, String> extra)
            throws Exception {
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
        pc.putAll(extra);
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
        verify(connector, times(2)).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), eq(TeamsActivityHandler.AWAITING_NOTICE));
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
                new TeamsMetrics(registry), 5, 200);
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

    private static final byte[] PDF = "%PDF-1.7".getBytes();

    private static JsonNode withFiles(JsonNode message, String... names) {
        var node = (ObjectNode) message;
        var attachments = node.putArray("attachments");
        attachments.addObject().put("contentType", "text/html").put("content", "<p></p>");
        for (String name : names) {
            var file = attachments.addObject();
            file.put("contentType", TeamsFileDownloader.FILE_DOWNLOAD_INFO).put("name", name);
            file.putObject("content").put("downloadUrl", "https://contoso-my.sharepoint.com/x?tempauth=t").put("fileType", "pdf");
        }
        return node;
    }

    private TeamsFileDownloader filesHandler(IAttachmentStore store) {
        TeamsFileDownloader downloader = mock(TeamsFileDownloader.class);
        Instance<IAttachmentStore> stores = mock(Instance.class);
        when(stores.isResolvable()).thenReturn(true);
        when(stores.get()).thenReturn(store);
        handler = new TeamsActivityHandler(router, new TeamsChannelType(), credentials, threads, conversationService, connector, references,
                TeamsMetrics.none(), downloader, stores, 5, 200);
        return downloader;
    }

    @Test
    @DisplayName("files in a personal chat are stored in the conversation and passed as attachment context; skipped ones are named")
    void filesInAPersonalChat() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.store(any(), any(), anyString(), anyString(), any(), anyString()))
                .thenReturn(new IAttachmentStore.Attachment("ref-1", "a.pdf", "application/pdf", PDF.length, "conv-1"));
        TeamsFileDownloader downloader = filesHandler(store);
        when(downloader.download(any(), any(), anyLong())).thenAnswer(inv -> {
            TeamsFileDownloader.FileRef file = inv.getArgument(1);
            return "a.pdf".equals(file.name())
                    ? new TeamsFileDownloader.Outcome("a.pdf", PDF, null)
                    : new TeamsFileDownloader.Outcome(file.name(), null, "too_large");
        });
        integration("dm", APP, null, "agent-dm", Map.of("files", "true"));

        handler.handle(APP, withFiles(message("a:personal-1", "personal", TENANT, ""), "a.pdf", "big.pdf"));

        verify(store).store(PDF, "application/pdf", "a.pdf", "conv-1", null, "teams:" + APP + ":" + TENANT + ":" + USER);
        var input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(eq("conv-1"), any(), any(), any(), input.capture(), anyBoolean(), any());
        assertEquals("Attached: a.pdf, big.pdf", input.getValue().getInput());
        var attachment = (Map<String, Object>) input.getValue().getContext().get("attachment_0").getValue();
        assertEquals("ref-1", attachment.get("storageRef"));
        assertEquals("a.pdf", attachment.get("fileName"));
        assertNull(input.getValue().getContext().get("attachment_1"));
        var described = (List<Map<String, Object>>) input.getValue().getContext().get("teamsFiles").getValue();
        assertEquals("too_large", described.get(1).get("skipped"));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), contains("big.pdf (too large)"));
    }

    @Test
    @DisplayName("a file whose download fails unexpectedly is named, and the others still reach the agent; each slot is given back after storing")
    void oneFailingDownload() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        List<String> order = new ArrayList<>();
        when(store.store(any(), any(), anyString(), anyString(), any(), anyString())).thenAnswer(inv -> {
            order.add("stored");
            return new IAttachmentStore.Attachment("ref-1", "a.pdf", "application/pdf", PDF.length, "conv-1");
        });
        TeamsFileDownloader downloader = filesHandler(store);
        when(downloader.download(any(), any(), anyLong())).thenThrow(new IllegalStateException("connection store down"))
                .thenReturn(new TeamsFileDownloader.Outcome("a.pdf", PDF, null, () -> order.add("released")));
        integration("dm", APP, null, "agent-dm", Map.of("files", "true"));
        handler.handle(APP, withFiles(message("a:personal-1", "personal", TENANT, "read"), "bad.pdf", "a.pdf"));
        assertEquals(List.of("stored", "released"), order);
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), contains("bad.pdf (network)"));
        var input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(eq("conv-1"), any(), any(), any(), input.capture(), anyBoolean(), any());
        var described = (List<Map<String, Object>>) input.getValue().getContext().get("teamsFiles").getValue();
        assertEquals("network", described.get(0).get("skipped"));
        assertEquals("ref-1", described.get(1).get("attachmentId"));
    }

    @Test
    @DisplayName("when fetching the files used up the time, no turn starts and the files are removed again")
    void deadlinePassedWhileFetching() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        AtomicLong now = new AtomicLong(1_000_000L);
        when(store.store(any(), any(), anyString(), anyString(), any(), anyString())).thenAnswer(inv -> {
            now.addAndGet(60_000);
            return new IAttachmentStore.Attachment("ref-1", "a.pdf", "application/pdf", PDF.length, "conv-1");
        });
        TeamsFileDownloader downloader = filesHandler(store);
        handler.clock = now::get;
        when(downloader.download(any(), any(), anyLong())).thenReturn(new TeamsFileDownloader.Outcome("a.pdf", PDF, null));
        integration("dm", APP, null, "agent-dm", Map.of("files", "true"));
        handler.handle(APP, withFiles(message("a:personal-1", "personal", TENANT, "read"), "a.pdf"));
        verify(conversationService, never()).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        verify(store).delete("ref-1", "conv-1");
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), contains("did not get your message"));
    }

    @Test
    @DisplayName("files of an ended conversation are removed when its replacement fails or comes too late")
    void replacementFailsOrIsLate() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        AtomicLong now = new AtomicLong(1_000_000L);
        when(store.store(any(), any(), anyString(), eq("conv-1"), any(), anyString()))
                .thenReturn(new IAttachmentStore.Attachment("ref-1", "a.pdf", "application/pdf", PDF.length, "conv-1"));
        when(store.store(any(), any(), anyString(), eq("conv-2"), any(), anyString()))
                .thenReturn(new IAttachmentStore.Attachment("ref-2", "a.pdf", "application/pdf", PDF.length, "conv-2"));
        when(store.load("ref-1", "conv-1")).thenReturn(PDF);
        TeamsFileDownloader downloader = filesHandler(store);
        handler.clock = now::get;
        when(downloader.download(any(), any(), anyLong())).thenReturn(new TeamsFileDownloader.Outcome("a.pdf", PDF, null));
        integration("dm", APP, null, "agent-dm", Map.of("files", "true"));
        doAnswer(inv -> {
            var ended = new SimpleConversationMemorySnapshot();
            ended.setConversationState(ConversationState.ENDED);
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onSkipped(ended);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        when(threads.replaceEnded(anyString(), anyString(), anyString(), eq("conv-1"), any())).thenThrow(new IllegalStateException("store down"))
                .thenAnswer(inv -> {
                    now.addAndGet(60_000);
                    return new ChatThreadConversations.ThreadConversation("conv-2", true, null);
                });

        handler.handle(APP, withFiles(message("a:personal-1", "personal", TENANT, "read"), "a.pdf"));
        verify(store).delete("ref-1", "conv-1");

        handler.handle(APP, withFiles(message("a:personal-1", "personal", TENANT, "read"), "a.pdf"));
        verify(store).delete("ref-2", "conv-2");
        verify(conversationService, never()).say(eq("conv-2"), any(), any(), any(), any(), anyBoolean(), any());
        verify(connector).sendText(any(), eq(SERVICE_URL), eq("a:personal-1"), eq("act-1"), contains("did not get your message"));
    }

    @Test
    @DisplayName("files are ignored in a channel and while files is off")
    void filesOnlyInPersonalChatsWhenOn() throws Exception {
        TeamsFileDownloader downloader = filesHandler(mock(IAttachmentStore.class));
        integration("dm", APP, null, "agent-dm");
        handler.handle(APP, withFiles(message("a:personal-1", "personal", TENANT, "hello"), "a.pdf"));
        var channel = integration("chan", APP, CHANNEL, "agent-chan", Map.of("files", "true"));
        handler.handle(APP, withFiles(message(CHANNEL, "channel", TENANT, "<at>Bot</at> hello"), "a.pdf"));
        verify(downloader, never()).download(any(), any(), anyLong());
        assertEquals(List.of(), handler.sentFiles(channel,
                TeamsActivityHandler.parse(withFiles(message(CHANNEL, "channel", TENANT, "hello"), "a.pdf"))));
        assertEquals(1, handler.sentFiles(channel,
                TeamsActivityHandler.parse(withFiles(message("a:personal-1", "personal", TENANT, "hello"), "a.pdf"))).size());
    }

    @Test
    @DisplayName("files moved to the replacement of an ended conversation are removed from the ended one; a failed copy is named")
    void filesMoveToTheReplacement() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.load("ref-1", "old")).thenReturn(PDF);
        when(store.store(PDF, "application/pdf", "a.pdf", "new", null, "u"))
                .thenReturn(new IAttachmentStore.Attachment("ref-2", "a.pdf", null, 8, "new"));
        when(store.load("ref-3", "old")).thenThrow(new IAttachmentStore.AttachmentStoreException("gone"));
        var before = new TeamsActivityHandler.StoredFiles(List.of(new HashMap<>(Map.of("fileName", "a.pdf", "attachmentId", "ref-1")),
                new HashMap<>(Map.of("fileName", "b.pdf", "attachmentId", "ref-3")),
                new HashMap<>(Map.of("fileName", "c.pdf", "skipped", "too_large"))));
        var after = before.copyTo(store, "old", "new", "u");
        assertEquals("ref-2", after.described().get(0).get("attachmentId"));
        verify(store).delete("ref-1", "old");
        assertEquals("store_refused", after.described().get(1).get("skipped"));
        assertEquals(List.of("b.pdf (store refused)"), after.newlySkipped(before));
    }

    @Test
    @DisplayName("files of a message the conversation did not take are removed again; after a timeout they stay")
    void filesOfAMessageNotTaken() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.store(any(), any(), anyString(), anyString(), any(), anyString()))
                .thenReturn(new IAttachmentStore.Attachment("ref-1", "a.pdf", "application/pdf", PDF.length, "conv-1"));
        TeamsFileDownloader downloader = filesHandler(store);
        when(downloader.download(any(), any(), anyLong())).thenReturn(new TeamsFileDownloader.Outcome("a.pdf", PDF, null));
        integration("dm", APP, null, "agent-dm", Map.of("files", "true"));
        JsonNode sent = withFiles(message("a:personal-1", "personal", TENANT, "read this"), "a.pdf");

        handler.handle(APP, sent);
        verify(store, never()).delete(any(), any());

        AtomicLong now = new AtomicLong(1_000_000L);
        handler.clock = now::get;
        doAnswer(inv -> {
            now.addAndGet(60_000);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, sent);
        verify(store, never()).delete(any(), any());

        doAnswer(inv -> {
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onCallerGone(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, sent);
        verify(store).delete("ref-1", "conv-1");

        doAnswer(inv -> {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onSkipped(snapshot);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, sent);
        verify(store, times(2)).delete("ref-1", "conv-1");

        doThrow(mock(IConversationService.ConversationAwaitingApprovalException.class)).when(conversationService).say(anyString(), any(), any(),
                any(), any(), anyBoolean(), any());
        handler.handle(APP, sent);
        verify(store, times(3)).delete("ref-1", "conv-1");

        // Refused before any turn exists: over quota, not deployed, restricted ...
        doThrow(new IllegalStateException("over quota")).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, sent);
        verify(store, times(4)).delete("ref-1", "conv-1");

        // Dropped or skipped only when its place in the queue comes up, after the wait.
        AtomicReference<IConversationService.ConversationResponseHandler> late = new AtomicReference<>();
        doAnswer(inv -> {
            now.addAndGet(60_000);
            late.set(inv.getArgument(6));
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, sent);
        verify(store, times(4)).delete("ref-1", "conv-1");
        late.get().onCallerGone(new SimpleConversationMemorySnapshot());
        verify(store, times(5)).delete("ref-1", "conv-1");
        handler.handle(APP, sent);
        late.get().onSkipped(new SimpleConversationMemorySnapshot());
        verify(store, times(6)).delete("ref-1", "conv-1");
    }

    @Test
    @DisplayName("files moved to a replacement that has ended as well are removed")
    void replacementEndedToo() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.store(any(), any(), anyString(), anyString(), any(), anyString()))
                .thenReturn(new IAttachmentStore.Attachment("ref-1", "a.pdf", "application/pdf", PDF.length, "conv-1"));
        when(store.load("ref-1", "conv-1")).thenReturn(PDF);
        TeamsFileDownloader downloader = filesHandler(store);
        when(downloader.download(any(), any(), anyLong())).thenReturn(new TeamsFileDownloader.Outcome("a.pdf", PDF, null));
        integration("dm", APP, null, "agent-dm", Map.of("files", "true"));
        when(threads.replaceEnded(anyString(), anyString(), anyString(), eq("conv-1"), any()))
                .thenReturn(new ChatThreadConversations.ThreadConversation("conv-2", true, null));
        doAnswer(inv -> {
            var ended = new SimpleConversationMemorySnapshot();
            ended.setConversationState(ConversationState.ENDED);
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onSkipped(ended);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        handler.handle(APP, withFiles(message("a:personal-1", "personal", TENANT, "read"), "a.pdf"));
        verify(store).delete("ref-1", "conv-2");
    }
}
