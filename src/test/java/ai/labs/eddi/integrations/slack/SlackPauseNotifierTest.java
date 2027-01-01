/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.hitl.model.HitlNotifyConfig;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.events.GroupHitlPauseCommittedEvent;
import ai.labs.eddi.engine.events.HitlPauseCommittedEvent;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext.Item;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore.SlackApprovalRecord;
import ai.labs.eddi.integrations.slack.hitl.InMemorySlackApprovalRecordStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("SlackPauseNotifier — Slack approval cards for every configured pause")
@SuppressWarnings({"unchecked", "rawtypes"})
class SlackPauseNotifierTest {

    private static final String INT = "ops-slack";
    private static final String CONV = "conv-1";
    private static final String GC = "gc-7";
    private static final String GROUP_SUBJECT = SlackHitlSupport.GROUP_VALUE_PREFIX + GC;
    private static final Instant PAUSED_AT = Instant.parse("2026-11-15T08:00:00Z");
    private static final String PAUSE_ID = HitlDecision.pauseIdOf(PAUSED_AT);
    private static final String TS = "1763193600.000100";

    private IConversationMemoryStore memoryStore;
    private IGroupConversationStore groupConversationStore;
    private IAgentStore agentStore;
    private IAgentGroupStore groupStore;
    private IDocumentDescriptorStore descriptorStore;
    private ChannelTargetRouter router;
    private SlackWebApiClient slackApi;
    private InMemorySlackApprovalRecordStore records;
    private SimpleMeterRegistry meters;
    private AgentConfiguration agent;
    private ChannelIntegrationConfiguration integration;
    private ResourceAccessGuard guard;
    private WorkspaceSettings workspaces;
    private SlackNotifyAccess notifyAccess;

    @BeforeEach
    void setUp() throws Exception {
        memoryStore = mock(IConversationMemoryStore.class);
        groupConversationStore = mock(IGroupConversationStore.class);
        agentStore = mock(IAgentStore.class);
        groupStore = mock(IAgentGroupStore.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        router = mock(ChannelTargetRouter.class);
        slackApi = mock(SlackWebApiClient.class);
        records = new InMemorySlackApprovalRecordStore();
        meters = new SimpleMeterRegistry();
        guard = mock(ResourceAccessGuard.class);
        workspaces = mock(WorkspaceSettings.class); // enforcement off unless a test turns it on
        notifyAccess = new SlackNotifyAccess(router, guard, workspaces, descriptorStore);

        agent = agentNotifying(INT);
        when(agentStore.read("agent-1", 3)).thenReturn(agent);
        // the interface's default: the tail of whatever the full read is stubbed with
        when(memoryStore.loadConversationMemoryTail(anyString())).thenCallRealMethod();
        conversationPaused(PAUSED_AT);
        integration = integration(INT, "U_APPROVER");
        when(router.getIntegrationByName("slack", INT)).thenReturn(Optional.of(integration));
        when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString())).thenReturn(TS);
        when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString(), eq(false))).thenReturn(TS);
        when(slackApi.updateMessage(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(true); // ok:true
    }

    /**
     * The platform config is handed out as a copy: change it by setting it again.
     */
    private void changeConfig(Consumer<Map<String, String>> change) {
        var pc = new HashMap<>(integration.getPlatformConfig());
        change.accept(pc);
        integration.setPlatformConfig(pc);
    }

    private SlackPauseNotifier notifier() {
        return notifier(null);
    }

    /** The snapshot a resume event carries for the agent the tests configure. */
    private static SimpleConversationMemorySnapshot resumedSnapshot() {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(3);
        snapshot.setConversationState(ConversationState.READY);
        return snapshot;
    }

    private SlackPauseNotifier notifier(String defaultIntegration) {
        var notifier = new SlackPauseNotifier(memoryStore, groupConversationStore, agentStore, groupStore, descriptorStore, router, slackApi,
                records, meters, notifyAccess, Optional.ofNullable(defaultIntegration));
        notifier.registerMeters();
        return notifier;
    }

    private static AgentConfiguration agentNotifying(String integrationName) {
        var agent = new AgentConfiguration();
        var hitl = new AgentConfiguration.HitlConfig();
        if (integrationName != null) {
            var notify = new HitlNotifyConfig();
            var slack = new HitlNotifyConfig.Slack();
            slack.setIntegration(integrationName);
            notify.setSlack(slack);
            hitl.setNotify(notify);
        }
        agent.setHitlConfig(hitl);
        return agent;
    }

    private static ChannelIntegrationConfiguration integration(String name, String approvers) {
        var cfg = new ChannelIntegrationConfiguration();
        cfg.setName(name);
        cfg.setChannelType("slack");
        var pc = new HashMap<String, String>();
        pc.put("botToken", "xoxb-ops");
        pc.put("signingSecret", "secret");
        pc.put(SlackHitlSupport.CFG_HITL_APPROVAL_CHANNEL, "C_APPROVALS");
        if (approvers != null) {
            pc.put(SlackHitlSupport.CFG_HITL_APPROVER_USER_IDS, approvers);
        }
        cfg.setPlatformConfig(pc);
        return cfg;
    }

    private ConversationMemorySnapshot conversationPaused(Instant pausedAt) throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(3);
        snapshot.setHitlPausedAt(pausedAt);
        snapshot.setHitlPauseReason("Send the weekly outreach batch");
        when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.AWAITING_HUMAN);
        when(memoryStore.loadConversationMemorySnapshot(CONV)).thenReturn(snapshot);
        return snapshot;
    }

    private GroupConversation groupPaused(Instant pausedAt) throws Exception {
        var gc = new GroupConversation();
        gc.setId(GC);
        gc.setGroupId("group-1");
        gc.setState(GroupConversationState.AWAITING_APPROVAL);
        gc.setPausedAt(pausedAt);
        gc.setPausedPhaseName("Review");
        gc.setHitlPauseReason("Requires human approval (PHASE) — phase: Review");
        when(groupConversationStore.read(GC)).thenReturn(gc);
        var group = new AgentGroupConfiguration();
        group.setName("Content team");
        var hitl = new AgentGroupConfiguration.HitlConfig();
        var notify = new HitlNotifyConfig();
        var slack = new HitlNotifyConfig.Slack();
        slack.setIntegration(INT);
        notify.setSlack(slack);
        hitl.setNotify(notify);
        group.setHitlConfig(hitl);
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getVersion()).thenReturn(2);
        when(groupStore.getCurrentResourceId("group-1")).thenReturn(resourceId);
        when(groupStore.read("group-1", 2)).thenReturn(group);
        return gc;
    }

    private List<Map<String, Object>> postedBlocks() {
        ArgumentCaptor<List> blocks = ArgumentCaptor.forClass(List.class);
        verify(slackApi).postBlocksMessage(eq("Bearer xoxb-ops"), eq("C_APPROVALS"), isNull(), blocks.capture(), anyString());
        return blocks.getValue();
    }

    private static String buttonValue(List<Map<String, Object>> blocks) {
        for (Map<String, Object> block : blocks) {
            if ("actions".equals(block.get("type"))) {
                var elements = (List<Map<String, Object>>) block.get("elements");
                return (String) elements.get(0).get("value");
            }
        }
        return null;
    }

    private static String flatten(Object value) {
        StringBuilder sb = new StringBuilder();
        if (value instanceof Map<?, ?> map) {
            map.values().forEach(v -> sb.append(flatten(v)));
        } else if (value instanceof List<?> list) {
            list.forEach(v -> sb.append(flatten(v)));
        } else if (value instanceof String s) {
            sb.append(s).append('\n');
        }
        return sb.toString();
    }

    private double count(String outcome) {
        return meters.counter(SlackPauseNotifier.METER, "outcome", outcome).count();
    }

    @Nested
    @DisplayName("conversation pauses")
    class Conversations {

        @Test
        @DisplayName("without a default and without any Slack integration, a pause or resume reads nothing")
        void noSlackReadsNothing() {
            when(router.hasNoIntegrations("slack")).thenReturn(true);
            var notifier = notifier();

            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            notifier.onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));
            notifier.onResumeCompleted(new HitlResumeCompletedEvent(CONV, null, "system:timeout", resumedSnapshot(), PAUSE_ID));

            verifyNoInteractions(memoryStore, agentStore, groupConversationStore, slackApi);
        }

        @Test
        @DisplayName("a configured agent's pause posts the card with buttons bound to this integration, card and pause")
        void postsBoundCard() {
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            List<Map<String, Object>> blocks = postedBlocks();
            String value = buttonValue(blocks);
            assertNotNull(value, "approvers are configured, so the card has buttons");
            SlackHitlSupport.ActionValue parsed = SlackHitlSupport.parseActionValue(value);
            assertEquals(INT, parsed.integrationName());
            assertEquals(CONV, parsed.subject());

            SlackApprovalRecord record = records.get(INT, CONV, PAUSE_ID);
            assertNotNull(record, "the card is recorded for exactly this pause");
            assertTrue(record.matchesCard(parsed.cardId()));
            assertTrue(record.matchesPause(PAUSED_AT));
            assertEquals(TS, record.messageTs(), "the card's ts is kept for the resolution update");
            assertEquals("C_APPROVALS", record.approvalChannelId());
            assertTrue(flatten(blocks).contains("Send the weekly outreach batch"));
            assertEquals(1.0, count("posted"));
        }

        @Test
        @DisplayName("the agent's name is on the card when its descriptor has one")
        void agentNameOnCard() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setName("Weekly outreach");
            when(descriptorStore.readDescriptor("agent-1", 3)).thenReturn(descriptor);

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertTrue(flatten(postedBlocks()).contains("Weekly outreach (agent-1)"));
        }

        @Test
        @DisplayName("nothing configured and no deployment default: off — no card, no record")
        void offByDefault() throws Exception {
            when(agentStore.read("agent-1", 3)).thenReturn(agentNotifying(null));

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("an agent that cannot be read gets no card: unreadable is not 'no override', so the deployment default must not apply")
        void unreadableAgentSkipsCard() throws Exception {
            when(agentStore.read("agent-1", 3)).thenThrow(new IResourceStore.ResourceStoreException("down"));

            notifier(INT).onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("the deployment default applies when the agent names no integration")
        void deploymentDefault() throws Exception {
            when(agentStore.read("agent-1", 3)).thenReturn(agentNotifying(null));

            notifier(" " + INT + " ").onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertNotNull(buttonValue(postedBlocks()));
            assertNotNull(records.get(INT, CONV, PAUSE_ID));
        }

        @Test
        @DisplayName("the agent's own integration wins over the deployment default")
        void agentWinsOverDefault() {
            notifier("other-slack").onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertNotNull(records.get(INT, CONV, PAUSE_ID));
            verify(router, never()).getIntegrationByName("slack", "other-slack");
        }

        @Test
        @DisplayName("a pause decided before the observer ran gets no card")
        void stalePause() throws Exception {
            conversationPaused(PAUSED_AT.plusSeconds(60));

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("a conversation that is no longer paused gets no card")
        void notPaused() {
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.READY);

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
        }

        @Test
        @DisplayName("one card per pause and integration: a second announcement (or the Slack thread path) posts nothing")
        void onePerPause() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(1.0, count("duplicate"));
        }

        @Test
        @DisplayName("without approver ids the card is a notification without buttons")
        void noApproversNoButtons() {
            changeConfig(pc -> pc.remove(SlackHitlSupport.CFG_HITL_APPROVER_USER_IDS));

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            List<Map<String, Object>> blocks = postedBlocks();
            assertNull(buttonValue(blocks));
            assertTrue(flatten(blocks).contains(SlackHitlSupport.NO_APPROVERS_NOTE));
        }

        @Test
        @DisplayName("an unknown integration name posts nothing and is counted")
        void unknownIntegration() throws Exception {
            when(agentStore.read("agent-1", 3)).thenReturn(agentNotifying("nobody"));
            when(router.getIntegrationByName("slack", "nobody")).thenReturn(Optional.empty());

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(1.0, count("no_integration"));
        }

        @Test
        @DisplayName("an integration without an approval channel posts nothing and writes no record")
        void noApprovalChannel() {
            changeConfig(pc -> pc.remove(SlackHitlSupport.CFG_HITL_APPROVAL_CHANNEL));

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(0, records.size());
            assertEquals(1.0, count("no_channel"));
        }

        @Test
        @DisplayName("an integration without a bot token posts nothing — no other integration's token is used")
        void noToken() {
            changeConfig(pc -> pc.remove("botToken"));

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(0, records.size());
            assertEquals(1.0, count("no_token"));
        }

        @Test
        @DisplayName("a refused post gives the record back, so a later announcement can retry")
        void failedPostForgetsRecord() {
            when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString())).thenReturn(null);

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertEquals(0, records.size());
            assertEquals(1.0, count("failed"));
        }

        @Test
        @DisplayName("a retryable delivery failure is retried, and the card is posted and tracked")
        void deliveryExceptionIsRetried() {
            when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString()))
                    .thenThrow(new SlackDeliveryException("429")).thenReturn(TS);

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, times(2)).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(1.0, count("posted"));
            assertEquals(0.0, count("failed"));
            assertEquals(TS, records.findBySubject(INT, CONV).get(0).messageTs());
        }

        @Test
        @DisplayName("a rate-limited card is posted again only after the wait Slack asked for")
        void rateLimitedPostWaitsForRetryAfter() {
            var refusedAt = new AtomicLong();
            var retriedAt = new AtomicLong();
            when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString())).thenAnswer(inv -> {
                refusedAt.set(System.nanoTime());
                throw new SlackDeliveryException("HTTP 429", 400);
            }).thenAnswer(inv -> {
                retriedAt.set(System.nanoTime());
                return TS;
            });

            // The notifier's own backoff is zero here.
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertEquals(TS, records.findBySubject(INT, CONV).get(0).messageTs());
            long gapMillis = Duration.ofNanos(retriedAt.get() - refusedAt.get()).toMillis();
            assertTrue(gapMillis >= 390, "retried after " + gapMillis + " ms, Slack asked for 400");
        }

        @Test
        @DisplayName("a lost connection is not retried: Slack may have accepted the card, and a copy would go untracked")
        void networkErrorIsNotRetried() {
            when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString()))
                    .thenThrow(new SlackDeliveryException("Network error", new IOException("reset"))).thenReturn(TS);

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, times(1)).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("a connection that was never made is retried")
        void refusedConnectionIsRetried() {
            when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString()))
                    .thenThrow(new SlackDeliveryException("Network error", new ConnectException("refused"))).thenReturn(TS);

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            verify(slackApi, times(2)).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(TS, records.findBySubject(INT, CONV).get(0).messageTs());
        }

        @Test
        @DisplayName("a delivery exception gives the record back too")
        void deliveryExceptionForgetsRecord() {
            when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString()))
                    .thenThrow(new SlackDeliveryException("503"));

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("a record store failure posts the card without buttons (fail closed)")
        void recordFailureFailsClosed() {
            var failing = mock(ISlackApprovalRecordStore.class);
            when(failing.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("db"));
            var notifier = new SlackPauseNotifier(memoryStore, groupConversationStore, agentStore, groupStore, descriptorStore, router,
                    slackApi, failing, meters, notifyAccess, Optional.empty());

            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertNull(buttonValue(postedBlocks()));
            verify(failing, never()).markPosted(anyString(), anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("approval context: only for an opted-in integration, and then with unfurling off")
        void approvalContextOptIn() throws Exception {
            var snapshot = conversationPaused(PAUSED_AT);
            snapshot.setHitlApprovalContext(
                    RenderedApprovalContext.of(List.of(new Item("Draft", "Hello <!channel>", false, "agent", null, null)), false));

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            assertFalse(flatten(postedBlocks()).contains("Hello <!channel>"), "not opted in: no conversation text");

            records = new InMemorySlackApprovalRecordStore();
            changeConfig(pc -> pc.put(SlackHitlSupport.CFG_HITL_APPROVAL_CONTEXT, "true"));
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            ArgumentCaptor<List> blocks = ArgumentCaptor.forClass(List.class);
            verify(slackApi).postBlocksMessage(eq("Bearer xoxb-ops"), eq("C_APPROVALS"), isNull(), blocks.capture(), anyString(), eq(false));
            assertTrue(flatten(blocks.getValue()).contains("Hello <!channel>"));
        }
    }

    @Nested
    @DisplayName("group pauses")
    class Groups {

        @Test
        @DisplayName("a configured group's pause posts a group card bound to group:<id>")
        void postsGroupCard() throws Exception {
            groupPaused(PAUSED_AT);

            notifier().onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));

            List<Map<String, Object>> blocks = postedBlocks();
            SlackHitlSupport.ActionValue parsed = SlackHitlSupport.parseActionValue(buttonValue(blocks));
            assertEquals(GROUP_SUBJECT, parsed.subject());
            SlackApprovalRecord record = records.get(INT, GROUP_SUBJECT, PAUSE_ID);
            assertTrue(record.matchesCard(parsed.cardId()));
            assertEquals(TS, record.messageTs());
            assertTrue(flatten(blocks).contains("Content team — Review"));
        }

        @Test
        @DisplayName("a group discussion that moved on before the observer ran gets no card")
        void staleGroupPause() throws Exception {
            groupPaused(PAUSED_AT).setState(GroupConversationState.IN_PROGRESS);

            notifier().onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
        }

        @Test
        @DisplayName("a group that cannot be read gets no card, not the deployment default")
        void unreadableGroupSkipsCard() throws Exception {
            groupPaused(PAUSED_AT);
            when(groupStore.read("group-1", 2)).thenThrow(new IResourceStore.ResourceStoreException("down"));

            notifier(INT).onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));

            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("a group without notify uses the deployment default; without one it is off")
        void groupDefault() throws Exception {
            groupPaused(PAUSED_AT);
            groupStore.read("group-1", 2).getHitlConfig().setNotify(null);

            notifier().onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));
            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());

            notifier(INT).onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));
            assertNotNull(records.get(INT, GROUP_SUBJECT, PAUSE_ID));
        }
    }

    @Nested
    @DisplayName("the owner needs USE on the integration it names (workspaces enforced)")
    class OwnerAccess {

        private ChannelIntegrationConfiguration other;

        @BeforeEach
        void enforce() throws Exception {
            when(workspaces.isEnforcing()).thenReturn(true);
            when(router.resourceIdOf(integration)).thenReturn(Optional.of("int-ops"));
            other = integration(INT, "U_OTHER");
            when(router.resourceIdOf(other)).thenReturn(Optional.of("int-other"));
            var agentDescriptor = new DocumentDescriptor();
            agentDescriptor.setOwnerId("alice");
            when(descriptorStore.readCurrentDescriptor("agent-1")).thenReturn(agentDescriptor);
            var groupDescriptor = new DocumentDescriptor();
            groupDescriptor.setOwnerId("alice");
            when(descriptorStore.readCurrentDescriptor("group-1")).thenReturn(groupDescriptor);
            when(guard.principalMayUse("int-ops", "alice")).thenReturn(true);
            when(guard.principalMayUse("int-other", "alice")).thenReturn(false);
        }

        private void assertNoCard() throws Exception {
            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString());
            verify(slackApi, never()).postBlocksMessage(anyString(), anyString(), any(), any(), anyString(), anyBoolean());
            assertEquals(0, records.size());
            assertEquals(1.0, count("not_permitted"));
            // The pause is only read, never touched: approving it elsewhere is unaffected.
            verify(memoryStore, never()).storeConversationMemorySnapshot(any());
        }

        @Test
        @DisplayName("an owner with USE gets the card")
        void ownerWithUse() {
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertNotNull(buttonValue(postedBlocks()));
            assertEquals(0.0, count("not_permitted"));
        }

        @Test
        @DisplayName("an owner without USE gets no card, and the pause stays as it is")
        void ownerWithoutUse() throws Exception {
            when(guard.principalMayUse("int-ops", "alice")).thenReturn(false);

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertNoCard();
        }

        @Test
        @DisplayName("an integration created under the name after the agent was saved, by someone else, gets no card")
        void createdLaterByAnotherOwner() throws Exception {
            // Saved while the name matched nothing; at pause time it resolves to another
            // owner's integration.
            when(router.getIntegrationByName("slack", INT)).thenReturn(Optional.of(other));

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertNoCard();
            verify(guard).principalMayUse("int-other", "alice");
        }

        @Test
        @DisplayName("an integration renamed to the referenced name gets no card: the check follows the name to what it resolves to now")
        void renamedToTheName() throws Exception {
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            assertEquals(1.0, count("posted"));

            // The original is renamed away and another owner's integration takes its name.
            when(router.getIntegrationByName("slack", INT)).thenReturn(Optional.of(other));
            Instant later = PAUSED_AT.plusSeconds(60);
            conversationPaused(later);
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, HitlDecision.pauseIdOf(later)));

            assertEquals(1.0, count("posted"), "no second card");
            assertEquals(1.0, count("not_permitted"));
            verify(slackApi, never()).postBlocksMessage(eq("Bearer xoxb-ops"), eq("C_APPROVALS"), isNull(), any(), anyString(), anyBoolean());
        }

        @Test
        @DisplayName("a group's owner is checked the same way")
        void groupOwnerWithoutUse() throws Exception {
            groupPaused(PAUSED_AT);
            when(guard.principalMayUse("int-ops", "alice")).thenReturn(false);

            notifier().onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));

            assertNoCard();
        }

        @Test
        @DisplayName("an integration the router cannot name fails closed")
        void unknownIdFailsClosed() throws Exception {
            when(router.resourceIdOf(integration)).thenReturn(Optional.empty());

            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertNoCard();
        }

        @Test
        @DisplayName("the deployment default is the operator's choice and is not checked")
        void deploymentDefaultNotChecked() throws Exception {
            when(agentStore.read("agent-1", 3)).thenReturn(agentNotifying(null));
            when(guard.principalMayUse("int-ops", "alice")).thenReturn(false);

            notifier(INT).onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            assertNotNull(records.get(INT, CONV, PAUSE_ID));
            verify(guard, never()).principalMayUse(anyString(), anyString());
        }
    }

    @Nested
    @DisplayName("deciding on the card")
    class Deciding {

        private IConversationService conversationService;
        private SlackInteractivityHandler handler;

        @BeforeEach
        void handler() {
            conversationService = mock(IConversationService.class);
            handler = new SlackInteractivityHandler(router, conversationService, mock(IGroupConversationService.class), slackApi,
                    new ObjectMapper(), records);
        }

        private String approve(String value) {
            return """
                    {"type":"block_actions","user":{"id":"U_APPROVER"},"channel":{"id":"C_APPROVALS"},
                     "message":{"ts":"%s"},"actions":[{"action_id":"hitl_approve","value":"%s"}]}
                    """.formatted(TS, value);
        }

        @Test
        @DisplayName("an approver's click on the posted card resumes the scheduled run's conversation")
        void clickResumes() throws Exception {
            var snapshot = conversationPaused(PAUSED_AT);
            when(conversationService.getConversationMemorySnapshot(CONV)).thenReturn(snapshot);
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            handler.handlePayload(approve(buttonValue(postedBlocks())));

            ArgumentCaptor<HitlDecision> decision = ArgumentCaptor.forClass(HitlDecision.class);
            verify(conversationService).resumeConversation(eq(CONV), decision.capture(), notNull());
            assertEquals(HitlVerdict.APPROVED, decision.getValue().getVerdict());
            assertEquals(PAUSE_ID, decision.getValue().getPauseId());
        }

        @Test
        @DisplayName("a card a click has finalized keeps 'Approved by' — the sweep does not overwrite it")
        void clickedCardIsNotRewrittenBySweep() throws Exception {
            var snapshot = conversationPaused(PAUSED_AT);
            when(conversationService.getConversationMemorySnapshot(CONV)).thenReturn(snapshot);
            when(slackApi.updateMessage(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(true);
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            handler.handlePayload(approve(buttonValue(postedBlocks())));
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.READY); // the resume committed
            notifier.sweepOnce();

            ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), text.capture(), any());
            assertTrue(text.getValue().startsWith("✅ Approved by <@U_APPROVER>"), text.getValue());
            assertEquals(0, records.size(), "the click dropped the record of the card it finalized");
        }

        @Test
        @DisplayName("the card cannot approve a later pause of the same conversation")
        void cardBoundToItsPause() throws Exception {
            conversationPaused(PAUSED_AT);
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            String value = buttonValue(postedBlocks());
            var later = conversationPaused(PAUSED_AT.plusSeconds(3600));
            when(conversationService.getConversationMemorySnapshot(CONV)).thenReturn(later);

            handler.handlePayload(approve(value));

            verify(conversationService, never()).resumeConversation(any(), any(), any());
        }

        @Test
        @DisplayName("a user who is not on the integration's approver list cannot decide")
        void nonApproverRefused() throws Exception {
            var snapshot = conversationPaused(PAUSED_AT);
            when(conversationService.getConversationMemorySnapshot(CONV)).thenReturn(snapshot);
            notifier().onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            handler.handlePayload(approve(buttonValue(postedBlocks())).replace("U_APPROVER", "U_SOMEONE"));

            verify(conversationService, never()).resumeConversation(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("a pause the Slack thread announces too")
    class SharedPause {

        @Test
        @DisplayName("a group card the discussion's listener recorded first is retried by it: the notifier has left by then")
        void listenerRetriesTheCardItOwns() throws Exception {
            groupPaused(PAUSED_AT);
            var notifier = notifier();
            when(slackApi.postBlocksMessage(anyString(), eq("C_APPROVALS"), any(), any(), anyString())).thenAnswer(inv -> {
                // the committed pause reaches the notifier while the listener's post is on its
                // way
                notifier.onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));
                throw new SlackDeliveryException("HTTP 503");
            }).thenReturn(TS);
            var listener = new SlackGroupDiscussionListener(slackApi, "Bearer xoxb-ops", "C1", "1.0", "C_APPROVALS", "U_APPROVER", INT, records);
            listener.onGroupStart(new GroupConversationEventSink.GroupStartEvent(GC, "group-1", "Ship it?", "ROUND_TABLE", 1, List.of("a")));

            listener.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(0, "Review", "sign-off", "phase", PAUSED_AT));

            assertEquals(1.0, count("duplicate"), "the notifier found the listener's record and posted nothing");
            verify(slackApi, times(2)).postBlocksMessage(anyString(), eq("C_APPROVALS"), any(), any(), anyString());
            assertNotNull(records.get(INT, GROUP_SUBJECT, PAUSE_ID), "the posted card can be decided on");
        }
    }

    @Nested
    @DisplayName("resolution")
    class Resolution {

        private SimpleConversationMemorySnapshot resumed() {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setAgentId("agent-1");
            snapshot.setAgentVersion(3);
            snapshot.setConversationState(ConversationState.READY);
            return snapshot;
        }

        @Test
        @DisplayName("a resume decided anywhere replaces the card's buttons with the outcome and drops the record")
        void resumeUpdatesCard() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.READY); // the pause has ended
            notifier.onResumeCompleted(new HitlResumeCompletedEvent(CONV, HitlVerdict.REJECTED, "admin", resumed(), PAUSE_ID));

            ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
            verify(slackApi).updateMessage(eq("Bearer xoxb-ops"), eq("C_APPROVALS"), eq(TS), text.capture(), any());
            assertTrue(text.getValue().startsWith("⛔ Approval rejected by admin"), text.getValue());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("a late resume event finalizes the ended pause's card, never the card of a newer pause")
        void lateResumeKeepsNewerPauseCard() throws Exception {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            // the first pause was resumed and the conversation paused again before the
            // event reached its observer
            Instant later = PAUSED_AT.plusSeconds(600);
            conversationPaused(later);
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, HitlDecision.pauseIdOf(later)));
            assertEquals(2, records.size());

            notifier.onResumeCompleted(new HitlResumeCompletedEvent(CONV, HitlVerdict.APPROVED, "admin", resumed(), PAUSE_ID));

            verify(slackApi, times(1)).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertNull(records.get(INT, CONV, PAUSE_ID), "the ended pause's card is finalized");
            assertNotNull(records.get(INT, CONV, HitlDecision.pauseIdOf(later)), "the newer pause's card stays live");
        }

        @Test
        @DisplayName("a late event never puts one pause's outcome on the card of another pause that also ended")
        void lateResumeKeepsOutcomeOfItsOwnPause() throws Exception {
            String laterTs = "1763194200.000200";
            when(slackApi.postBlocksMessage(anyString(), anyString(), any(), any(), anyString())).thenReturn(TS, laterTs);
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            Instant later = PAUSED_AT.plusSeconds(600);
            String laterId = HitlDecision.pauseIdOf(later);
            conversationPaused(later);
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, laterId));
            // both pauses are over by the time the first one's event is observed
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.READY);

            notifier.onResumeCompleted(new HitlResumeCompletedEvent(CONV, HitlVerdict.APPROVED, "admin", resumed(), PAUSE_ID));

            // the event finalizes its own pause's card, and only that one
            ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), text.capture(), any());
            assertTrue(text.getValue().startsWith("✅"), text.getValue());
            verify(slackApi, never()).updateMessage(anyString(), anyString(), eq(laterTs), anyString(), any());
            assertNotNull(records.get(INT, CONV, laterId), "the later pause's card waits for its own event or the sweep");

            // the later pause's own event shows its own verdict on its own card
            notifier.onResumeCompleted(new HitlResumeCompletedEvent(CONV, HitlVerdict.REJECTED, "admin", resumed(), laterId));

            ArgumentCaptor<String> laterText = ArgumentCaptor.forClass(String.class);
            verify(slackApi).updateMessage(anyString(), anyString(), eq(laterTs), laterText.capture(), any());
            assertTrue(laterText.getValue().startsWith("⛔"), laterText.getValue());
            verify(slackApi, times(2)).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("an event that names no pause leaves the card to the sweep, which puts neutral text on it")
        void resumeWithoutPauseIdIsNeutral() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.READY);

            notifier.onResumeCompleted(new HitlResumeCompletedEvent(CONV, HitlVerdict.APPROVED, "admin", resumed()));
            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(1, records.size());

            notifier.sweepOnce();
            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), eq(SlackPauseNotifier.RESOLVED_TEXT), any());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("the sweep keeps the card while the conversation runs: a failing resume restores the pause, which still needs it")
        void sweepKeepsCardWhileResumeRuns() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.IN_PROGRESS); // the resume runs
            notifier.sweepOnce();
            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(1, records.size());

            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.AWAITING_HUMAN); // it failed: pause restored
            notifier.sweepOnce();
            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(1, records.size(), "the restored pause keeps its card");

            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.READY); // decided after all
            notifier.sweepOnce();
            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), eq(SlackPauseNotifier.RESOLVED_TEXT), any());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("the resume event finalizes its card even when the conversation already runs again")
        void resumeEventFinalizesWhileRunning() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.IN_PROGRESS); // a continuation

            notifier.onResumeCompleted(new HitlResumeCompletedEvent(CONV, HitlVerdict.APPROVED, "admin", resumed(), PAUSE_ID));

            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), anyString(), any());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("a card Slack refused to update (ok:false) is not counted as resolved; its record still goes")
        void refusedUpdateNotCounted() {
            when(slackApi.updateMessage(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(false);
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.ENDED);

            notifier.sweepOnce();

            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), anyString(), any());
            assertEquals(0.0, count("resolved"));
            assertEquals(0, records.size(), "no retry changes a refusal");
        }

        @Test
        @DisplayName("a card update Slack could not take (retryable) keeps the record, and the next sweep retries it")
        void retryableUpdateKeepsRecord() {
            when(slackApi.updateMessage(anyString(), anyString(), anyString(), anyString(), any()))
                    .thenThrow(new SlackDeliveryException("HTTP 503"))
                    .thenReturn(true);
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.ENDED);

            notifier.sweepOnce();
            assertEquals(1, records.size(), "kept for a retry");
            assertEquals(0.0, count("resolved"));

            notifier.sweepOnce();
            verify(slackApi, times(2)).updateMessage(anyString(), anyString(), eq(TS), anyString(), any());
            assertEquals(0, records.size());
            assertEquals(1.0, count("resolved"));
        }

        @Test
        @DisplayName("a page of cards kept for a retry does not hide a later card from the sweep")
        void sweepWalksPastKeptRecords() {
            when(memoryStore.getConversationState(anyString())).thenReturn(ConversationState.ENDED);
            doThrow(new SlackDeliveryException("HTTP 429")).when(slackApi).updateMessage(anyString(), anyString(), anyString(), anyString(),
                    any());
            doReturn(true).when(slackApi).updateMessage(anyString(), anyString(), eq("ts-done"), anyString(), any());
            Instant base = Instant.parse("2026-11-15T09:00:00Z");
            for (int i = 0; i < SlackPauseNotifier.SWEEP_BATCH; i++) {
                records.add(new SlackApprovalRecord(INT, "stuck-" + i, PAUSE_ID, "card-" + i, "C_APPROVALS", base.plusSeconds(i),
                        Instant.now().plus(Duration.ofDays(30)), "ts-" + i));
            }
            records.add(new SlackApprovalRecord(INT, "done", PAUSE_ID, "card-done", "C_APPROVALS", base.plusSeconds(1000),
                    Instant.now().plus(Duration.ofDays(30)), "ts-done"));

            notifier().sweepOnce();

            verify(slackApi).updateMessage(eq("Bearer xoxb-ops"), eq("C_APPROVALS"), eq("ts-done"), anyString(), any());
            assertEquals(SlackPauseNotifier.SWEEP_BATCH, records.size(), "the cards Slack could not take are kept");
        }

        @Test
        @DisplayName("50 older pending cards do not hide a newer resolved one from the sweep")
        void sweepReachesPastPendingPage() throws Exception {
            when(memoryStore.getConversationState(anyString())).thenReturn(ConversationState.AWAITING_HUMAN);
            when(memoryStore.getConversationState("done")).thenReturn(ConversationState.ENDED);
            var snapshot = conversationPaused(PAUSED_AT);
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.AWAITING_HUMAN);
            when(memoryStore.loadConversationMemorySnapshot(anyString())).thenReturn(snapshot);
            Instant base = Instant.parse("2026-11-15T09:00:00Z");
            for (int i = 0; i < SlackPauseNotifier.SWEEP_BATCH; i++) {
                records.add(new SlackApprovalRecord(INT, "pending-" + i, PAUSE_ID, "card-" + i, "C_APPROVALS", base.plusSeconds(i),
                        Instant.now().plus(Duration.ofDays(30)), "ts-" + i));
            }
            records.add(new SlackApprovalRecord(INT, "done", PAUSE_ID, "card-done", "C_APPROVALS", base.plusSeconds(1000),
                    Instant.now().plus(Duration.ofDays(30)), "ts-done"));

            notifier().sweepOnce();

            verify(slackApi).updateMessage(eq("Bearer xoxb-ops"), eq("C_APPROVALS"), eq("ts-done"), anyString(), any());
            assertEquals(SlackPauseNotifier.SWEEP_BATCH, records.size(), "the pending cards are kept");
        }

        @Test
        @DisplayName("a timeout shows as cancelled or expired")
        void timeoutUpdatesCard() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.READY); // the pause has ended
            notifier.onResumeCompleted(new HitlResumeCompletedEvent(CONV, null, "system:timeout", resumed(), PAUSE_ID));

            ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), text.capture(), any());
            assertTrue(text.getValue().contains("cancelled or expired"), text.getValue());
        }

        @Test
        @DisplayName("a resume in flight (IN_PROGRESS, the card's pause still stored) keeps the card live; a rolled-back one still can be decided")
        void sweepKeepsCardWhileResumeInFlight() throws Exception {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.IN_PROGRESS); // the resume's CAS, not yet committed

            notifier.sweepOnce();

            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(1, records.size());

            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.AWAITING_HUMAN); // rolled back: the same pause
            notifier.sweepOnce();
            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(1, records.size(), "the pause is pending again, and so is its card");
        }

        @Test
        @DisplayName("the sweep leaves a card whose pause is still current")
        void sweepKeepsLiveCard() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));

            notifier.sweepOnce();

            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(1, records.size());
        }

        @Test
        @DisplayName("the sweep resolves a card whose conversation was decided without an event here (another pod, a cancel)")
        void sweepResolvesConversation() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.ENDED);

            notifier.sweepOnce();

            verify(slackApi).updateMessage(eq("Bearer xoxb-ops"), eq("C_APPROVALS"), eq(TS), eq(SlackPauseNotifier.RESOLVED_TEXT), any());
            assertEquals(0, records.size());
            assertEquals(1.0, count("resolved"));
        }

        @Test
        @DisplayName("the sweep resolves a card whose pause was replaced by a newer one")
        void sweepResolvesReplacedPause() throws Exception {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            conversationPaused(PAUSED_AT.plusSeconds(600));

            notifier.sweepOnce();

            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), eq(SlackPauseNotifier.RESOLVED_TEXT), any());
        }

        @Test
        @DisplayName("a subject that cannot be read is left for the next sweep")
        void sweepUnreadableKeeps() throws Exception {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            when(memoryStore.loadConversationMemorySnapshot(CONV)).thenThrow(new IResourceStore.ResourceStoreException("down"));

            notifier.sweepOnce();

            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(1, records.size());
        }

        @Test
        @DisplayName("the sweep reads a pending conversation without its history")
        void sweepDoesNotLoadTheHistory() throws Exception {
            var snapshot = conversationPaused(PAUSED_AT);
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            clearInvocations(memoryStore);
            doReturn(ConversationMemoryTail.ofFullSnapshot(snapshot)).when(memoryStore).loadConversationMemoryTail(CONV);

            notifier.sweepOnce();

            assertEquals(1, records.size(), "the pause is still the card's");
            verify(memoryStore).loadConversationMemoryTail(CONV);
            verify(memoryStore, never()).loadConversationMemorySnapshot(anyString());
        }

        /** A posted card whose conversation has gone on. */
        private SlackPauseNotifier withResolvedCard() {
            var notifier = notifier();
            notifier.onPauseCommitted(new HitlPauseCommittedEvent(CONV, PAUSE_ID));
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.READY);
            return notifier;
        }

        @Test
        @DisplayName("a resolved card whose integration is not found keeps its record, and is updated when the integration is back")
        void missingIntegrationKeepsRecord() {
            var notifier = withResolvedCard();
            when(router.getIntegrationByName("slack", INT)).thenReturn(Optional.empty());
            notifier.sweepOnce();
            notifier.sweepOnce();
            assertEquals(1, records.size(), "without the record nothing replaces the buttons any more");

            when(router.getIntegrationByName("slack", INT)).thenReturn(Optional.of(integration));
            notifier.sweepOnce();

            verify(slackApi).updateMessage(eq("Bearer xoxb-ops"), eq("C_APPROVALS"), eq(TS), eq(SlackPauseNotifier.RESOLVED_TEXT), any());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("an integration without a usable bot token (the vault does not answer) is treated the same way")
        void missingTokenKeepsRecord() {
            var notifier = withResolvedCard();
            changeConfig(pc -> pc.remove("botToken"));
            notifier.sweepOnce();
            assertEquals(1, records.size());

            changeConfig(pc -> pc.put("botToken", "xoxb-back"));
            notifier.sweepOnce();
            verify(slackApi).updateMessage(eq("Bearer xoxb-back"), anyString(), eq(TS), anyString(), any());
            assertEquals(0, records.size());
        }

        @Test
        @DisplayName("a deleted integration's card is given up after a day, counted anew when the integration was back in between")
        void missingIntegrationIsGivenUp() {
            var now = new AtomicLong(1_800_000_000_000L);
            var notifier = withResolvedCard();
            notifier.clock = now::get;
            when(router.getIntegrationByName("slack", INT)).thenReturn(Optional.empty());
            notifier.sweepOnce();
            now.addAndGet(Duration.ofHours(23).toMillis());
            notifier.sweepOnce();
            assertEquals(1, records.size());

            // back for one sweep, in which Slack does not answer
            when(router.getIntegrationByName("slack", INT)).thenReturn(Optional.of(integration));
            when(slackApi.updateMessage(anyString(), anyString(), anyString(), anyString(), any())).thenThrow(new SlackDeliveryException("HTTP 503"));
            notifier.sweepOnce();
            when(router.getIntegrationByName("slack", INT)).thenReturn(Optional.empty());
            now.addAndGet(Duration.ofHours(2).toMillis());
            notifier.sweepOnce();
            assertEquals(1, records.size(), "a new absence is a new wait");

            now.addAndGet(Duration.ofHours(24).toMillis());
            notifier.sweepOnce();
            assertEquals(0, records.size());
            assertEquals(0.0, count("resolved"));
        }

        @Test
        @DisplayName("group cards: a rejection and a cancel each say what happened")
        void sweepGroupOutcomes() throws Exception {
            var gc = groupPaused(PAUSED_AT);
            var notifier = notifier();
            notifier.onGroupPauseCommitted(new GroupHitlPauseCommittedEvent(GC, PAUSE_ID));

            notifier.sweepOnce();
            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());

            gc.setState(GroupConversationState.REJECTED);
            notifier.sweepOnce();
            verify(slackApi).updateMessage(anyString(), anyString(), eq(TS), eq(SlackPauseNotifier.GROUP_REJECTED_TEXT), any());
            assertEquals(0, records.size());

            gc.setState(GroupConversationState.CANCELLED);
            assertEquals(SlackPauseNotifier.GROUP_CANCELLED_TEXT,
                    notifier.resolutionText(new SlackApprovalRecord(INT, GROUP_SUBJECT, PAUSE_ID, "c", "C", PAUSED_AT, PAUSED_AT, TS)));
            gc.setState(GroupConversationState.IN_PROGRESS);
            assertEquals(SlackPauseNotifier.GROUP_DECIDED_TEXT,
                    notifier.resolutionText(new SlackApprovalRecord(INT, GROUP_SUBJECT, PAUSE_ID, "c", "C", PAUSED_AT, PAUSED_AT, TS)));
        }

        @Test
        @DisplayName("group cards: a later pause's rejection or cancel is not put on an earlier pause the discussion moved on from")
        void sweepGroupOutcomeBoundToItsPause() throws Exception {
            var gc = groupPaused(PAUSED_AT);
            Instant later = PAUSED_AT.plusSeconds(600);
            String laterId = HitlDecision.pauseIdOf(later);
            // the first pause was approved: the discussion went on (a turn after it),
            // paused
            // again, and that second pause was rejected (which clears the pause)
            gc.getTranscript().add(new GroupConversation.TranscriptEntry("agent-a", "Writer", "Draft v2", 2, "Revise",
                    GroupConversation.TranscriptEntryType.REVISION, PAUSED_AT.plusSeconds(120), null, null));
            gc.setState(GroupConversationState.REJECTED);
            gc.setPausedAt(null);
            var notifier = notifier();
            var earlier = new SlackApprovalRecord(INT, GROUP_SUBJECT, PAUSE_ID, "c1", "C", PAUSED_AT, PAUSED_AT, TS);
            var rejected = new SlackApprovalRecord(INT, GROUP_SUBJECT, laterId, "c2", "C", later, later, "ts-2");

            assertEquals(SlackPauseNotifier.GROUP_DECIDED_TEXT, notifier.resolutionText(earlier));
            assertEquals(SlackPauseNotifier.GROUP_REJECTED_TEXT, notifier.resolutionText(rejected));

            gc.setState(GroupConversationState.CANCELLED);
            assertEquals(SlackPauseNotifier.GROUP_DECIDED_TEXT, notifier.resolutionText(earlier));
            assertEquals(SlackPauseNotifier.GROUP_CANCELLED_TEXT, notifier.resolutionText(rejected));
        }

        @Test
        @DisplayName("group cards: an error entry is not a move on, a newer pause's card is")
        void sweepGroupOutcomeIgnoresErrorsSeesNewerCards() throws Exception {
            var gc = groupPaused(PAUSED_AT);
            // a resume aborted for config drift: an ERROR entry, the pause stays, then a
            // rejection
            gc.getTranscript().add(new GroupConversation.TranscriptEntry("system", "System", "Resume aborted", 1, "Review",
                    GroupConversation.TranscriptEntryType.ERROR, PAUSED_AT.plusSeconds(60), "drift", null));
            gc.setState(GroupConversationState.REJECTED);
            gc.setPausedAt(null);
            var notifier = notifier();
            var card = new SlackApprovalRecord(INT, GROUP_SUBJECT, PAUSE_ID, "c1", "C", PAUSED_AT, PAUSED_AT, TS);
            assertEquals(SlackPauseNotifier.GROUP_REJECTED_TEXT, notifier.resolutionText(card));

            // a later pause of the same discussion got a card: this one was approved
            records.tryRecord(INT, GROUP_SUBJECT, HitlDecision.pauseIdOf(PAUSED_AT.plusSeconds(600)), ISlackApprovalRecordStore.newCardId(),
                    "C_APPROVALS");
            assertEquals(SlackPauseNotifier.GROUP_DECIDED_TEXT, notifier.resolutionText(card));
        }

        @Test
        @DisplayName("a card posted by the Slack thread path (no ts) is not touched")
        void untrackedCardsUntouched() {
            records.tryRecord(INT, CONV, PAUSE_ID, ISlackApprovalRecordStore.newCardId(), "C_APPROVALS");
            when(memoryStore.getConversationState(CONV)).thenReturn(ConversationState.ENDED);

            notifier().sweepOnce();

            verify(slackApi, never()).updateMessage(anyString(), anyString(), anyString(), anyString(), any());
            assertEquals(1, records.size());
        }
    }
}
