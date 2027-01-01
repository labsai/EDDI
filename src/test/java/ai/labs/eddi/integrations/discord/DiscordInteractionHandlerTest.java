/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter.ResolvedTarget;
import ai.labs.eddi.integrations.channels.ChatThreadConversations;
import ai.labs.eddi.integrations.discord.DiscordInteractionHandler.Accepted;
import ai.labs.eddi.integrations.discord.DiscordInteractionHandler.Triage;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordInteractionHandler")
class DiscordInteractionHandlerTest {

    static final String APP = "111222333444555666";
    static final String GUILD = "123456789012345678";
    static final String CHANNEL = "987654321098765432";
    static final String THREAD = "444444444444444444";
    static final String USER = "555555555555555555";
    static final String INTERACTION = "333333333333333333";
    static final String ORIGINAL = "666666666666666666";
    static final String OWN = "777777777777777777";
    static final String KEY = "ab".repeat(32);
    static final String ALL_THREAD_PERMISSIONS = BigInteger.ONE.shiftLeft(35).or(BigInteger.ONE.shiftLeft(38)).toString();

    private final ObjectMapper mapper = new ObjectMapper();
    private ChannelTargetRouter router;
    private DiscordApiClient api;
    private ChatThreadConversations threads;
    private IConversationService conversationService;
    private DiscordGroupThreads groups;
    private DiscordHitlSupport hitl;
    private SimpleMeterRegistry meters;
    private AtomicReference<Instant> now;
    private DiscordInteractionHandler handler;
    private ChannelIntegrationConfiguration integration;
    private ChannelTarget agentTarget;

    @BeforeEach
    void setUp() throws Exception {
        router = mock(ChannelTargetRouter.class);
        api = mock(DiscordApiClient.class);
        threads = mock(ChatThreadConversations.class);
        conversationService = mock(IConversationService.class);
        meters = new SimpleMeterRegistry();
        now = new AtomicReference<>(Instant.ofEpochSecond(1_800_000_000L));
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        groups = mock(DiscordGroupThreads.class);
        hitl = mock(DiscordHitlSupport.class);
        handler = new DiscordInteractionHandler(router, api, threads, conversationService, new DiscordMetrics(meters), 5, clock, 4, groups, hitl);
        handler.originalRetryDelay = Duration.ZERO;

        integration = new ChannelIntegrationConfiguration();
        integration.setName("dev-community");
        integration.setChannelType("discord");
        Map<String, String> pc = new HashMap<>();
        pc.put("applicationId", APP);
        pc.put("publicKey", KEY);
        pc.put("connection", "discord-bot");
        pc.put("allowedGuildIds", GUILD);
        pc.put("channelId", CHANNEL);
        integration.setPlatformConfig(pc);
        when(router.getIntegration("discord", CHANNEL)).thenReturn(Optional.of(integration));

        agentTarget = new ChannelTarget();
        agentTarget.setName("assistant");
        agentTarget.setType(ChannelTarget.TargetType.AGENT);
        agentTarget.setTargetId("agent-1");
        integration.setTargets(List.of(agentTarget));
        when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString()))
                .thenAnswer(inv -> new ResolvedTarget(agentTarget, inv.getArgument(2), integration, null, null));

        when(threads.open(anyString(), anyString(), anyString())).thenReturn(new ChatThreadConversations.ThreadConversation("conv-1", false, null));
        answerWith("agent says hi");

        DiscordResponse ok = new DiscordResponse(200, mapper.readTree("{\"id\":\"" + OWN + "\"}"), 0);
        when(api.editOriginal(any(), any(), anyString())).thenReturn(ok);
        when(api.followup(any(), any(), anyString(), anyBoolean())).thenReturn(ok);
        when(api.createMessage(any(), anyString(), anyString())).thenReturn(ok);
        when(api.startThreadFromMessage(any(), anyString(), anyString(), anyString())).thenReturn(ok);
        when(api.originalMessageId(any(), any())).thenReturn(Optional.of(ORIGINAL));
    }

    private void answerWith(String text) throws Exception {
        doAnswer(inv -> {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output", List.of(text));
            snapshot.setConversationOutputs(List.of(output));
            inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
    }

    /** A slash command in the bound text channel, through the guild install. */
    ObjectNode command(String text) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", INTERACTION);
        node.put("type", 2);
        node.put("application_id", APP);
        node.put("token", "interaction-token");
        node.put("guild_id", GUILD);
        node.put("channel_id", CHANNEL);
        node.put("app_permissions", ALL_THREAD_PERMISSIONS);
        node.putObject("channel").put("id", CHANNEL).put("type", 0);
        node.putObject("member").putObject("user").put("id", USER);
        node.putObject("authorizing_integration_owners").put("0", GUILD);
        ObjectNode data = node.putObject("data");
        data.put("name", "eddi");
        data.putArray("options").addObject().put("name", "message").put("type", 3).put("value", text);
        return node;
    }

    ObjectNode inThread(String text) {
        ObjectNode node = command(text);
        node.put("channel_id", THREAD);
        node.putObject("channel").put("id", THREAD).put("type", 11).put("parent_id", CHANNEL);
        return node;
    }

    private Triage triage(JsonNode node) {
        return handler.triage(APP, KEY, node);
    }

    private double interactions(String outcome) {
        var counter = meters.find("eddi_discord_interactions_total").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private double threadsCreated(String source) {
        var counter = meters.find("eddi_discord_thread_created_total").tag("source", source).counter();
        return counter == null ? 0 : counter.count();
    }

    @Nested
    @DisplayName("triage")
    class TriageTests {

        @Test
        void acceptsACommandInTheBoundChannel() throws Exception {
            Triage triage = triage(command("hello"));
            assertNull(triage.ephemeralText());
            assertNotNull(triage.accepted());
            assertEquals(integration, triage.accepted().integration());
            assertEquals("hello", triage.accepted().interaction().text());
            assertEquals(1, interactions("handled"));
        }

        @Test
        @DisplayName("a command in a thread is routed by the thread's parent channel")
        void routesAThreadByItsParent() throws Exception {
            Triage triage = triage(inThread("again"));
            assertNotNull(triage.accepted());
            assertEquals(CHANNEL, triage.accepted().interaction().routingChannelId());
        }

        @Test
        @DisplayName("a guild outside allowedGuildIds gets an ephemeral refusal")
        void refusesAGuildOutsideTheAllowList() throws Exception {
            ObjectNode node = command("hello");
            node.put("guild_id", "223456789012345678");
            node.putObject("authorizing_integration_owners").put("0", "223456789012345678");
            assertEquals(DiscordInteractionHandler.GUILD_REFUSED_TEXT, triage(node).ephemeralText());
            assertEquals(1, interactions("guild_refused"));
        }

        @Test
        @DisplayName("a user install is refused: no guild-install owner for this guild")
        void refusesAUserInstall() throws Exception {
            ObjectNode node = command("hello");
            node.putObject("authorizing_integration_owners").put("1", USER);
            assertEquals(DiscordInteractionHandler.USER_INSTALL_REFUSED_TEXT, triage(node).ephemeralText());
            node.putObject("authorizing_integration_owners").put("0", "223456789012345678").put("1", USER);
            assertEquals(DiscordInteractionHandler.USER_INSTALL_REFUSED_TEXT, triage(node).ephemeralText());
            assertEquals(2, interactions("user_install_refused"));
        }

        @Test
        void refusesADirectMessage() throws Exception {
            ObjectNode node = command("hello");
            node.remove("guild_id");
            node.remove("member");
            node.putObject("user").put("id", USER);
            assertEquals(DiscordInteractionHandler.DM_REFUSED_TEXT, triage(node).ephemeralText());
        }

        @Test
        @DisplayName("forum, media, announcement and voice channels are refused")
        void refusesOtherChannelTypes() throws Exception {
            for (int type : List.of(2, 5, 10, 12, 15, 16)) {
                ObjectNode node = command("hello");
                node.putObject("channel").put("id", CHANNEL).put("type", type).put("parent_id", CHANNEL);
                assertEquals(DiscordInteractionHandler.UNSUPPORTED_CHANNEL_TEXT, triage(node).ephemeralText(), "type " + type);
            }
        }

        @Test
        void refusesAChannelNoIntegrationServes() throws Exception {
            ObjectNode node = command("hello");
            node.put("channel_id", "888888888888888888");
            node.putObject("channel").put("id", "888888888888888888").put("type", 0);
            when(router.getIntegration("discord", "888888888888888888")).thenReturn(Optional.empty());
            assertEquals(DiscordInteractionHandler.NOT_SERVED_TEXT, triage(node).ephemeralText());
        }

        @Test
        @DisplayName("the channel's integration must declare the path's application")
        void refusesAnIntegrationOfAnotherApplication() throws Exception {
            assertEquals(DiscordInteractionHandler.NOT_SERVED_TEXT, handler.triage("222222222222222222", KEY, command("hello")).ephemeralText());
        }

        @Test
        @DisplayName("the channel's integration must hold the key that verified the request")
        void refusesAnIntegrationWithAnotherKey() throws Exception {
            assertEquals(DiscordInteractionHandler.NOT_SERVED_TEXT, handler.triage(APP, "cd".repeat(32), command("hello")).ephemeralText());
        }

        @Test
        void refusesAnotherCommandName() throws Exception {
            ObjectNode node = command("hello");
            ((ObjectNode) node.path("data")).put("name", "other");
            assertEquals(DiscordInteractionHandler.UNKNOWN_COMMAND_TEXT, triage(node).ephemeralText());
        }

        @Test
        void blankOrHelpGetsTheHelpText() throws Exception {
            assertTrue(triage(command(" ")).ephemeralText().contains("/eddi"));
            assertTrue(triage(command("help")).ephemeralText().contains("/eddi"));
        }

        @Test
        void componentsAndModalsAreNotSupportedYet() throws Exception {
            ObjectNode node = command("hello");
            node.put("type", 3);
            assertEquals(DiscordInteractionHandler.UNSUPPORTED_TYPE_TEXT, triage(node).ephemeralText());
        }

        @Test
        void aMalformedUserOrTokenIsRefused() throws Exception {
            ObjectNode node = command("hello");
            ((ObjectNode) node.path("member").path("user")).put("id", "x:y");
            assertNull(triage(node).accepted());
            node = command("hello");
            node.put("token", "bad token/with slash");
            assertNull(triage(node).accepted());
        }
    }

    @Nested
    @DisplayName("a command in a text channel")
    class InChannel {

        private Accepted accepted(ObjectNode node) {
            return triage(node).accepted();
        }

        @Test
        @DisplayName("spike path: the thread starts from the deferred response, which becomes a pointer")
        void threadFromTheDeferredResponse() throws Exception {
            handler.handle(accepted(command("What is EDDI?")));
            verify(api).startThreadFromMessage(integration, CHANNEL, ORIGINAL, "What is EDDI?");
            verify(api).editOriginal(eq(integration), any(), eq("Answering in the thread <#" + ORIGINAL + ">."));
            verify(api).createMessage(integration, ORIGINAL, "agent says hi");
            assertEquals(1, threadsCreated("deferred_response"));
        }

        @Test
        @DisplayName("a paused turn posts the pause notice, then the approval card into the thread")
        void pausedTurnPostsTheCard() throws Exception {
            doAnswer(inv -> {
                var snapshot = new SimpleConversationMemorySnapshot();
                snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
                inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            var bookmark = new ConversationMemorySnapshot();
            when(hitl.loadBookmark(anyString())).thenReturn(bookmark);
            handler.handle(accepted(command("send the invoice")));
            // the waiting notice (it follows the answer in the thread) first, then the card
            var order = inOrder(api, hitl);
            order.verify(api).createMessage(eq(integration), eq(ORIGINAL), endsWith(DiscordInteractionHandler.AWAITING_NOTICE));
            order.verify(hitl).notifyApprovers(eq(integration), eq(ORIGINAL), anyString(), eq("agent-1"), eq(bookmark));
        }

        @Test
        @DisplayName("a conversation that ends again on the fresh one gets its own notice, not the error text")
        void aSecondEndIsNotAnError() throws Exception {
            doAnswer(inv -> {
                var snapshot = new SimpleConversationMemorySnapshot();
                snapshot.setConversationState(ConversationState.ENDED);
                inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onSkipped(snapshot);
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            when(threads.replaceEnded(anyString(), anyString(), anyString(), eq("conv-1"), any()))
                    .thenReturn(new ChatThreadConversations.ThreadConversation("conv-2", true, null));
            handler.handle(accepted(command("hello")));
            verify(api).createMessage(integration, ORIGINAL, DiscordInteractionHandler.CONVERSATION_ENDED_TEXT);
            verify(api, never()).createMessage(integration, ORIGINAL, DiscordInteractionHandler.ERROR_TEXT);
        }

        @Test
        @DisplayName("a blank agent reply is answered with a notice, so the thread is not left on thinking")
        void blankReplyIsSettled() throws Exception {
            answerWith("   ");
            handler.handle(accepted(command("hello")));
            verify(api).createMessage(integration, ORIGINAL, DiscordInteractionHandler.NO_OUTPUT_NOTICE);
        }

        @Test
        @DisplayName("the answer goes out with the connection the router holds now, not the one the command was admitted with")
        void usesTheRefreshedBinding() throws Exception {
            var admitted = accepted(command("hello"));
            var refreshed = new ChannelIntegrationConfiguration();
            refreshed.setName(integration.getName());
            refreshed.setChannelType("discord");
            Map<String, String> pc = new HashMap<>(integration.getPlatformConfig());
            pc.put("connection", "discord-bot-new");
            refreshed.setPlatformConfig(pc);
            refreshed.setTargets(integration.getTargets());
            when(router.getIntegration("discord", CHANNEL)).thenReturn(Optional.of(refreshed));
            when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString()))
                    .thenAnswer(inv -> new ResolvedTarget(agentTarget, inv.getArgument(2), refreshed, null, null));
            handler.handle(admitted);
            verify(api).createMessage(refreshed, ORIGINAL, "agent says hi");
        }

        @Test
        @DisplayName("an answered turn posts no approval card")
        void answeredTurnPostsNoCard() throws Exception {
            handler.handle(accepted(command("hello")));
            verify(hitl, never()).notifyApprovers(any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("the thread is the conversation: discord:<user> in an intent keyed by application, channel and thread")
        void conversationIsKeyedByTheThread() throws Exception {
            handler.handle(accepted(command("hello")));
            verify(threads).open("agent-1", "discord:" + USER, "channel:discord:" + APP + ":" + CHANNEL + ":" + ORIGINAL + ":agent-1");
            verify(router).claimThreadTarget("discord", CHANNEL, APP + "|" + ORIGINAL, agentTarget);
        }

        @Test
        @DisplayName("two first commands in one thread: the lock that landed first decides, and this command goes to that target too")
        void theFirstLockWins() throws Exception {
            ChannelTarget sales = new ChannelTarget();
            sales.setName("sales");
            sales.setType(ChannelTarget.TargetType.AGENT);
            sales.setTargetId("agent-sales");
            integration.setTargets(List.of(agentTarget, sales));
            // A copy, as a shared cache returns it: compared by type and id, not identity.
            ChannelTarget winner = new ChannelTarget();
            winner.setName("sales");
            winner.setType(ChannelTarget.TargetType.AGENT);
            winner.setTargetId("agent-sales");
            when(router.resolveTarget("discord", CHANNEL, "assistant: hello")).thenReturn(new ResolvedTarget(agentTarget, "hello", integration,
                    null, null));
            when(router.claimThreadTarget("discord", CHANNEL, APP + "|" + ORIGINAL, agentTarget)).thenReturn(winner);
            handler.handle(accepted(command("assistant: hello")));
            verify(threads).open(eq("agent-sales"), anyString(), anyString());
            verify(threads, never()).open(eq("agent-1"), anyString(), anyString());
            verify(router, never()).lockThreadTarget(anyString(), anyString(), anyString(), any());
            var input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(anyString(), any(), any(), any(), input.capture(), anyBoolean(), any());
            assertEquals("assistant: hello", input.getValue().getInput(), "the whole text: the trigger named is not the winner's");
        }

        @Test
        @DisplayName("without a thread (the channel fallback) no target lock is read or written: each command routes by its own trigger")
        void theChannelFallbackKeepsNoLock() throws Exception {
            ObjectNode node = command("hello");
            node.put("app_permissions", "0");
            handler.handle(accepted(node));
            verify(threads).open(eq("agent-1"), anyString(), anyString());
            verify(router, never()).resolveThreadTarget(anyString(), anyString(), anyString());
            verify(router, never()).claimThreadTarget(anyString(), anyString(), anyString(), any());
            verify(router, never()).lockThreadTarget(anyString(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("a pointer edit Discord refuses is posted as a follow-up, so the command still links to its thread")
        void aRefusedPointerIsFollowedUp() throws Exception {
            String pointer = "Answering in the thread <#" + ORIGINAL + ">.";
            when(api.editOriginal(any(), any(), eq(pointer))).thenReturn(new DiscordResponse(404, mapper.createObjectNode(), 10008));
            handler.handle(accepted(command("hello")));
            verify(api).followup(eq(integration), any(), eq(pointer), eq(false));
            verify(api).createMessage(integration, ORIGINAL, "agent says hi");
        }

        @Test
        @DisplayName("an accepted pointer edit is the only pointer")
        void anAcceptedPointerIsNotRepeated() throws Exception {
            handler.handle(accepted(command("hello")));
            verify(api, never()).followup(any(), any(), eq("Answering in the thread <#" + ORIGINAL + ">."), anyBoolean());
        }

        @Test
        @DisplayName("a turn skipped because the conversation is still paused gets its card even when the notice cannot be posted")
        void cardDespiteAFailedSkipNotice() throws Exception {
            doAnswer(inv -> {
                var snapshot = new SimpleConversationMemorySnapshot();
                snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
                inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onSkipped(snapshot);
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            when(api.createMessage(any(), eq(ORIGINAL), anyString())).thenThrow(new DiscordDeliveryException("HTTP 500"));
            handler.handle(accepted(command("again?")));
            verify(hitl).notifyApprovers(eq(integration), eq(ORIGINAL), eq("conv-1"), eq("agent-1"), any());
        }

        @Test
        @DisplayName("160004 (thread already exists for the message) counts as started")
        void threadAlreadyExists() throws Exception {
            when(api.startThreadFromMessage(any(), anyString(), eq(ORIGINAL), anyString()))
                    .thenReturn(new DiscordResponse(400, mapper.createObjectNode(), 160004));
            handler.handle(accepted(command("hello")));
            verify(api, never()).createMessage(eq(integration), eq(CHANNEL), anyString());
            verify(api).createMessage(integration, ORIGINAL, "agent says hi");
        }

        @Test
        @DisplayName("fallback: when the deferred response cannot carry a thread, the bot's own message does")
        void fallsBackToAnOwnMessage() throws Exception {
            when(api.startThreadFromMessage(any(), anyString(), eq(ORIGINAL), anyString()))
                    .thenReturn(new DiscordResponse(404, mapper.createObjectNode(), 10008));
            handler.handle(accepted(command("hello")));
            verify(api).createMessage(integration, CHANNEL, "🧵 hello");
            verify(api).startThreadFromMessage(integration, CHANNEL, OWN, "hello");
            verify(api).editOriginal(eq(integration), any(), eq("Answering in the thread <#" + OWN + ">."));
            verify(api).createMessage(integration, OWN, "agent says hi");
            assertEquals(1, threadsCreated("own_message"));
        }

        @Test
        @DisplayName("a 5xx on the deferred-message path still tries the bot's own message")
        void deferredPathFailureFallsBack() throws Exception {
            when(api.originalMessageId(any(), any())).thenThrow(new DiscordDeliveryException("HTTP 500"));
            handler.handle(accepted(command("hello")));
            verify(api).createMessage(integration, CHANNEL, "\uD83E\uDDF5 hello");
            verify(api).startThreadFromMessage(integration, CHANNEL, OWN, "hello");
            verify(api).createMessage(integration, OWN, "agent says hi");
            assertEquals(1, threadsCreated("own_message"));
            assertEquals(0, threadsCreated("failed"));
        }

        @Test
        @DisplayName("the deferred message is read again when Discord has not stored it yet")
        void retriesTheOriginalMessage() throws Exception {
            when(api.originalMessageId(any(), any())).thenReturn(Optional.empty(), Optional.of(ORIGINAL));
            handler.handle(accepted(command("hello")));
            verify(api).startThreadFromMessage(integration, CHANNEL, ORIGINAL, "hello");
        }

        @Test
        @DisplayName("without the thread permissions no thread call is made and the answer names them")
        void missingThreadPermissions() throws Exception {
            ObjectNode node = command("hello");
            node.put("app_permissions", BigInteger.ONE.shiftLeft(35).toString());
            handler.handle(accepted(node));
            verify(api, never()).startThreadFromMessage(any(), anyString(), anyString(), anyString());
            verify(api, never()).originalMessageId(any(), any());
            verify(api).editOriginal(eq(integration), any(), eq("agent says hi" + DiscordInteractionHandler.MISSING_THREAD_PERMISSIONS));
            assertEquals(1, threadsCreated("failed"));
        }

        @Test
        @DisplayName("when no thread can be made at all, the answer goes to the channel through the interaction")
        void noThreadAtAll() throws Exception {
            DiscordResponse refused = new DiscordResponse(403, mapper.createObjectNode(), 50013);
            when(api.startThreadFromMessage(any(), anyString(), anyString(), anyString())).thenReturn(refused);
            handler.handle(accepted(command("hello")));
            verify(api).editOriginal(eq(integration), any(), eq("agent says hi" + DiscordInteractionHandler.MISSING_THREAD_PERMISSIONS));
            assertEquals(1, threadsCreated("failed"));
        }

        @Test
        @DisplayName("Discord's active-thread limit (160006) is reported as the limit, not as missing permissions")
        void activeThreadLimit() throws Exception {
            DiscordResponse limit = new DiscordResponse(400, mapper.createObjectNode(), 160006);
            when(api.startThreadFromMessage(any(), anyString(), anyString(), anyString())).thenReturn(limit);
            handler.handle(accepted(command("hello")));
            verify(api).editOriginal(eq(integration), any(), eq("agent says hi" + DiscordInteractionHandler.THREAD_LIMIT_REACHED));
        }

        @Test
        @DisplayName("Discord failing on every thread request, with the permissions present, is not blamed on permissions")
        void aTransientFailureIsNotAPermissionProblem() throws Exception {
            DiscordResponse down = new DiscordResponse(500, mapper.createObjectNode(), 0);
            when(api.startThreadFromMessage(any(), anyString(), anyString(), anyString())).thenReturn(down);
            when(api.createMessage(any(), anyString(), anyString())).thenReturn(down);
            handler.handle(accepted(command("hello")));
            verify(api).editOriginal(eq(integration), any(), eq("agent says hi" + DiscordInteractionHandler.THREAD_UNAVAILABLE));
            assertEquals(1, threadsCreated("failed"));
        }

        @Test
        @DisplayName("a long answer is chunked into several thread messages")
        void longAnswersAreChunked() throws Exception {
            answerWith(("line\n").repeat(800));
            handler.handle(accepted(command("hello")));
            verify(api, times(3)).createMessage(eq(integration), eq(ORIGINAL), anyString());
        }

        @Test
        @DisplayName("an archived thread is unarchived and the message retried")
        void archivedThread() throws Exception {
            DiscordResponse archived = new DiscordResponse(400, mapper.createObjectNode(), 50083);
            DiscordResponse ok = new DiscordResponse(200, mapper.createObjectNode(), 0);
            when(api.createMessage(integration, ORIGINAL, "agent says hi")).thenReturn(archived, ok);
            when(api.unarchiveThread(integration, ORIGINAL)).thenReturn(ok);
            handler.handle(accepted(command("hello")));
            InOrder order = inOrder(api);
            order.verify(api).createMessage(integration, ORIGINAL, "agent says hi");
            order.verify(api).unarchiveThread(integration, ORIGINAL);
            order.verify(api).createMessage(integration, ORIGINAL, "agent says hi");
            verify(api, never()).createMessage(eq(integration), eq(CHANNEL), anyString());
        }

        @Test
        @DisplayName("a retried message whose answer was lost is not posted again in the parent channel")
        void lostRetryIsNotReposted() throws Exception {
            DiscordResponse archived = new DiscordResponse(400, mapper.createObjectNode(), 50083);
            DiscordResponse ok = new DiscordResponse(200, mapper.createObjectNode(), 0);
            when(api.createMessage(integration, ORIGINAL, "agent says hi")).thenReturn(archived).thenThrow(new DiscordDeliveryException("lost"));
            when(api.unarchiveThread(integration, ORIGINAL)).thenReturn(ok);
            handler.handle(accepted(command("hello")));
            verify(api, never()).createMessage(eq(integration), eq(CHANNEL), anyString());
        }

        @Test
        @DisplayName("a 5xx while reopening an archived thread still reaches the parent channel")
        void unarchiveFailureFallsBackToTheParent() throws Exception {
            DiscordResponse archived = new DiscordResponse(400, mapper.createObjectNode(), 50083);
            when(api.createMessage(integration, ORIGINAL, "agent says hi")).thenReturn(archived);
            when(api.unarchiveThread(integration, ORIGINAL)).thenThrow(new DiscordDeliveryException("HTTP 500"));
            handler.handle(accepted(command("hello")));
            verify(api).createMessage(integration, CHANNEL, "<#" + ORIGINAL + ">\nagent says hi");
        }

        @Test
        @DisplayName("the parent-channel fallback posts the whole answer, not only the chunk holding the thread link")
        void parentFallbackPostsEveryPart() throws Exception {
            // Distinct text everywhere, the split point included, so a part that is
            // changed, lost or reordered shows.
            StringBuilder text = new StringBuilder();
            for (int i = 0; text.length() < 1990; i++) {
                text.append(String.format("%04d|", i));
            }
            String full = text.substring(0, 1990);
            answerWith(full);
            DiscordResponse locked = new DiscordResponse(403, mapper.createObjectNode(), 160005);
            when(api.createMessage(integration, ORIGINAL, full)).thenReturn(locked);
            handler.handle(accepted(command("hello")));
            var parts = ArgumentCaptor.forClass(String.class);
            verify(api, times(2)).createMessage(eq(integration), eq(CHANNEL), parts.capture());
            // Every part, in order and unchanged: the linked answer as the chunker splits
            // it
            // (it drops the line break it splits at), and nothing but the link added.
            assertEquals(DiscordMessageChunker.chunk("<#" + ORIGINAL + ">\n" + full), parts.getAllValues());
            assertEquals("<#" + ORIGINAL + ">" + full, String.join("", parts.getAllValues()));
        }

        @Test
        @DisplayName("a paused turn whose answer cannot be posted still gets its approval card")
        void cardDespiteAFailedAnswer() throws Exception {
            doAnswer(inv -> {
                var snapshot = new SimpleConversationMemorySnapshot();
                snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
                inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            when(api.createMessage(any(), eq(ORIGINAL), anyString())).thenThrow(new DiscordDeliveryException("down"));
            handler.handle(accepted(command("send the invoice")));
            verify(hitl).notifyApprovers(eq(integration), eq(ORIGINAL), eq("conv-1"), eq("agent-1"), any());
        }

        @Test
        @DisplayName("a paused turn with no text says it is waiting, not that it completed without output")
        void pausedWithoutTextHasNoCompletionPlaceholder() throws Exception {
            doAnswer(inv -> {
                var snapshot = new SimpleConversationMemorySnapshot();
                snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
                inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            handler.handle(accepted(command("send the invoice")));
            verify(api).createMessage(integration, ORIGINAL, DiscordInteractionHandler.AWAITING_NOTICE);
            verify(hitl).notifyApprovers(eq(integration), eq(ORIGINAL), eq("conv-1"), eq("agent-1"), any());
        }

        @Test
        @DisplayName("a turn refused because the conversation is paused retries the approval card")
        void awaitingApprovalRetriesTheCard() throws Exception {
            doThrow(new IConversationService.ConversationAwaitingApprovalException("paused")).when(conversationService)
                    .say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            handler.handle(accepted(command("again?")));
            verify(api).createMessage(integration, ORIGINAL, DiscordInteractionHandler.AWAITING_NOTICE);
            verify(hitl).notifyApprovers(eq(integration), eq(ORIGINAL), eq("conv-1"), eq("agent-1"), any());
        }

        @Test
        @DisplayName("without a thread a group discussion is not started on the channel's key; the user is told why")
        void groupNeedsAThread() throws Exception {
            ChannelTarget group = new ChannelTarget();
            group.setName("team");
            group.setType(ChannelTarget.TargetType.GROUP);
            group.setTargetId("g");
            when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString())).thenReturn(new ResolvedTarget(group, "q", integration, null, null));
            ObjectNode node = command("hello");
            node.put("app_permissions", "0");
            handler.handle(accepted(node));
            verify(groups, never()).run(anyString(), anyString(), anyString(), anyString(), any());
            // Said once: the notice already names the missing permissions.
            verify(api).editOriginal(eq(integration), any(), eq(DiscordInteractionHandler.GROUP_NEEDS_THREAD));
        }

        @Test
        @DisplayName("when a follow-up fails, the error notice does not overwrite the part of the answer already shown")
        void originalIsMarkedAsSoonAsItIsEdited() throws Exception {
            ObjectNode node = command("hello");
            node.put("app_permissions", "0");
            String answer = ("line\n").repeat(800);
            answerWith(answer);
            // As the transport reports an HTTP 500: it throws, it returns no response.
            when(api.followup(any(), any(), anyString(), anyBoolean())).thenThrow(new DiscordDeliveryException("HTTP 500"));
            handler.handle(accepted(node));
            // The first chunk went into the original, and the failure notice did not
            // replace it.
            var edits = ArgumentCaptor.forClass(String.class);
            verify(api, times(1)).editOriginal(any(), any(), edits.capture());
            assertEquals(DiscordMessageChunker.chunk(answer).getFirst(), edits.getValue());
        }

        @Test
        @DisplayName("a thread that stays closed gets the answer in the parent channel with a link")
        void lockedThreadFallsBackToTheParent() throws Exception {
            DiscordResponse locked = new DiscordResponse(403, mapper.createObjectNode(), 160005);
            when(api.createMessage(integration, ORIGINAL, "agent says hi")).thenReturn(locked);
            handler.handle(accepted(command("hello")));
            verify(api).createMessage(integration, CHANNEL, "<#" + ORIGINAL + ">\nagent says hi");
        }

        @Test
        @DisplayName("a GROUP target runs the discussion keyed by application and thread, posting into the thread")
        void groupTargetsRunInTheThread() throws Exception {
            ChannelTarget group = new ChannelTarget();
            group.setName("team");
            group.setType(ChannelTarget.TargetType.GROUP);
            group.setTargetId("g");
            when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString())).thenReturn(new ResolvedTarget(group, "the question", integration,
                    null, null));
            handler.handle(accepted(command("hello")));
            var poster = ArgumentCaptor.forClass(DiscordGroupPauseNotices.Poster.class);
            verify(groups).run(eq(APP + "|" + ORIGINAL), eq("g"), eq("discord:" + USER), eq("the question"), poster.capture());
            poster.getValue().post("**Ada**\nhello");
            verify(api).createMessage(integration, ORIGINAL, "**Ada**\nhello");
            verify(conversationService, never()).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        }

        @Test
        @DisplayName("without the group service a GROUP target says so")
        void groupTargetsWithoutService() throws Exception {
            var noGroups = new DiscordInteractionHandler(router, api, threads, conversationService, new DiscordMetrics(meters), 5,
                    Clock.systemUTC(), 4, null, hitl);
            noGroups.originalRetryDelay = Duration.ZERO;
            ChannelTarget group = new ChannelTarget();
            group.setName("team");
            group.setType(ChannelTarget.TargetType.GROUP);
            group.setTargetId("g");
            when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString())).thenReturn(new ResolvedTarget(group, "x", integration, null, null));
            noGroups.handle(noGroups.triage(APP, KEY, command("hello")).accepted());
            verify(api).createMessage(integration, ORIGINAL, DiscordInteractionHandler.GROUP_NOT_SUPPORTED);
            noGroups.shutdown();
        }

        @Test
        @DisplayName("a route that belongs to another integration is not used")
        void foreignRoute() throws Exception {
            // A complete integration of the same application, bound to another channel.
            var other = new ChannelIntegrationConfiguration();
            other.setName("other");
            other.setChannelType("discord");
            Map<String, String> pc = new HashMap<>(integration.getPlatformConfig());
            pc.put("channelId", "999999999999999999");
            other.setPlatformConfig(pc);
            when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString())).thenReturn(new ResolvedTarget(agentTarget, "x", other, null, null));
            handler.handle(accepted(command("hello")));
            verify(conversationService, never()).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            // Answered, not silently dropped by an exception on the way.
            verify(api, atLeastOnce()).editOriginal(eq(integration), any(), anyString());
        }
    }

    private ChannelTarget groupTarget() {
        ChannelTarget group = new ChannelTarget();
        group.setName("team");
        group.setType(ChannelTarget.TargetType.GROUP);
        group.setTargetId("g");
        return group;
    }

    @Nested
    @DisplayName("review follow-ups")
    class ReviewFollowUps {

        @Test
        @DisplayName("a binding refreshed to another public key does not answer an interaction the old key verified")
        void aRefreshedKeyDoesNotAnswer() throws Exception {
            var rekeyed = new ChannelIntegrationConfiguration();
            rekeyed.setName(integration.getName());
            Map<String, String> pc = new HashMap<>(integration.getPlatformConfig());
            pc.put("publicKey", "cd".repeat(32));
            rekeyed.setPlatformConfig(pc);
            rekeyed.setTargets(List.of(agentTarget));
            Accepted accepted = triage(inThread("hello")).accepted();
            when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString()))
                    .thenAnswer(inv -> new ResolvedTarget(agentTarget, inv.getArgument(2), rekeyed, null, null));
            handler.handle(accepted);
            verify(threads, never()).open(anyString(), anyString(), anyString());
            verify(conversationService, never()).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            verify(api).editOriginal(eq(integration), any(), eq(DiscordInteractionHandler.HELP_TEXT.formatted("eddi")));
            assertEquals(false, DiscordInteractionHandler.sameBinding(integration, rekeyed));
            assertTrue(DiscordInteractionHandler.sameBinding(integration, integration));
        }

        @Test
        @DisplayName("a thread whose group discussion is still going is not taken by an agent once the group is no longer bound")
        void anActiveDiscussionKeepsTheThreadFromAnAgent() throws Exception {
            when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD)).thenReturn(null);
            when(groups.linkedDiscussionActive(APP + "|" + THREAD)).thenReturn(true);
            handler.handle(triage(inThread("hello")).accepted());
            verify(router, never()).claimThreadTarget(anyString(), anyString(), anyString(), any());
            verify(conversationService, never()).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            verify(api).editOriginal(eq(integration), any(), eq(DiscordGroupThreads.STILL_RUNNING));
        }

        @Test
        @DisplayName("a message that is only a group trigger is refused before the thread is locked to the group")
        void anEmptyRoutedQuestionDoesNotLockTheThread() throws Exception {
            integration.setTargets(List.of(agentTarget, groupTarget()));
            when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD)).thenReturn(null);
            when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString()))
                    .thenReturn(new ResolvedTarget(groupTarget(), "  ", integration, null, null));
            handler.handle(triage(inThread("research:")).accepted());
            verify(router, never()).claimThreadTarget(anyString(), anyString(), anyString(), any());
            verify(groups, never()).run(anyString(), anyString(), anyString(), anyString(), any());
            verify(api).editOriginal(eq(integration), any(), eq(DiscordInteractionHandler.HELP_TEXT.formatted("eddi")));
        }

        @Test
        @DisplayName("a group link that cannot be read refuses the command: no target is claimed and nothing runs")
        void anUnreadableGroupLinkIsNotAnAbsentOne() throws Exception {
            integration.setTargets(List.of(agentTarget, groupTarget()));
            when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD)).thenReturn(null);
            when(groups.linkedGroupId(APP + "|" + THREAD)).thenThrow(new ClusterUnavailableException("NATS is down (test)"));
            handler.handle(triage(inThread("more")).accepted());
            verify(router, never()).claimThreadTarget(anyString(), anyString(), anyString(), any());
            verify(threads, never()).open(anyString(), anyString(), anyString());
            verify(groups, never()).run(anyString(), anyString(), anyString(), anyString(), any());
            verify(api).editOriginal(eq(integration), any(), eq(DiscordInteractionHandler.THREAD_STATE_UNAVAILABLE));
        }

        @Test
        @DisplayName("Discord's active-thread limit on a group command is reported as the limit, not as missing permissions")
        void aGroupCommandReportsTheThreadLimit() throws Exception {
            DiscordResponse limit = new DiscordResponse(400, mapper.createObjectNode(), 160006);
            when(api.startThreadFromMessage(any(), anyString(), anyString(), anyString())).thenReturn(limit);
            when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString()))
                    .thenReturn(new ResolvedTarget(groupTarget(), "q", integration, null, null));
            handler.handle(triage(command("hello")).accepted());
            verify(groups, never()).run(anyString(), anyString(), anyString(), anyString(), any());
            verify(api).editOriginal(eq(integration), any(), eq(DiscordInteractionHandler.GROUP_THREAD_LIMIT));
        }

        @Test
        @DisplayName("a retried thread post that a rate limit refused still reaches the parent channel")
        void aRateLimitedRetryFallsBackToTheParent() throws Exception {
            DiscordResponse archived = new DiscordResponse(400, mapper.createObjectNode(), 50083);
            DiscordResponse ok = new DiscordResponse(200, mapper.createObjectNode(), 0);
            when(api.createMessage(integration, ORIGINAL, "agent says hi")).thenReturn(archived)
                    .thenThrow(DiscordDeliveryException.notApplied("rate-limited"));
            when(api.unarchiveThread(integration, ORIGINAL)).thenReturn(ok);
            handler.handle(triage(command("hello")).accepted());
            verify(api).createMessage(integration, CHANNEL, "<#" + ORIGINAL + ">\nagent says hi");
        }

        @Test
        @DisplayName("a first edit whose answer was lost is not overwritten by the delivery-error notice")
        void anUnconfirmedFirstEditIsNotEditedAgain() throws Exception {
            when(api.editOriginal(any(), any(), anyString())).thenThrow(new DiscordDeliveryException("lost the answer"));
            handler.handle(triage(inThread("hello")).accepted());
            verify(api, times(1)).editOriginal(any(), any(), anyString());
            verify(api).followup(eq(integration), any(), eq(DiscordInteractionHandler.DELIVERY_FAILED_TEXT), eq(false));
        }
    }

    @Nested
    @DisplayName("a command inside a thread")
    class InThread {

        @Test
        @DisplayName("within 15 minutes the answer replaces the deferred message")
        void answersThroughTheInteraction() throws Exception {
            handler.handle(triage(inThread("more")).accepted());
            verify(api, never()).startThreadFromMessage(any(), anyString(), anyString(), anyString());
            verify(api).editOriginal(eq(integration), any(), eq("agent says hi"));
            verify(api, never()).createMessage(any(), anyString(), anyString());
            verify(router).resolveTarget(eq("discord"), eq(CHANNEL), eq("more"));
            assertEquals(1, threadsCreated("existing"));
        }

        @Test
        @DisplayName("after the interaction token's lifetime the bot token posts into the thread")
        void answersWithTheBotTokenAfterTheWindow() throws Exception {
            Accepted accepted = triage(inThread("more")).accepted();
            doAnswer(inv -> {
                now.set(now.get().plus(Duration.ofMinutes(16)));
                var snapshot = new SimpleConversationMemorySnapshot();
                var output = new ConversationOutput();
                output.put("output", List.of("late answer"));
                snapshot.setConversationOutputs(List.of(output));
                inv.getArgument(6, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            handler.handle(accepted);
            verify(api, never()).editOriginal(any(), any(), anyString());
            verify(api).createMessage(integration, THREAD, "late answer");
        }

        @Test
        @DisplayName("a locked thread target of the same integration is reused")
        void usesTheThreadLock() throws Exception {
            ChannelTarget locked = new ChannelTarget();
            locked.setName("locked");
            locked.setType(ChannelTarget.TargetType.AGENT);
            locked.setTargetId("agent-2");
            integration.setTargets(List.of(agentTarget, locked));
            when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD))
                    .thenReturn(new ResolvedTarget(locked, null, integration, null, null));
            handler.handle(triage(inThread("more")).accepted());
            verify(router, never()).resolveTarget(anyString(), anyString(), anyString());
            try {
                verify(threads).open("agent-2", "discord:" + USER, "channel:discord:" + APP + ":" + CHANNEL + ":" + THREAD + ":agent-2");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }

    @Test
    @DisplayName("a thread locked to a target the binding no longer has is routed afresh, not to the removed target")
    void aRemovedLockedTargetIsNotUsed() throws Exception {
        ChannelTarget removed = new ChannelTarget();
        removed.setName("removed");
        removed.setType(ChannelTarget.TargetType.AGENT);
        removed.setTargetId("agent-removed");
        when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD))
                .thenReturn(new ResolvedTarget(removed, null, integration, null, null));
        handler.handle(triage(inThread("more")).accepted());
        verify(threads, never()).open(eq("agent-removed"), anyString(), anyString());
        verify(threads).open(eq("agent-1"), anyString(), anyString());
        verify(router, never()).lockThreadTarget(anyString(), anyString(), anyString(), eq(removed));
    }

    @Test
    @DisplayName("two commands that found the same obsolete lock: the replacement that landed first decides, and this command goes to that target")
    void anObsoleteLockIsReplacedAtomically() throws Exception {
        ChannelTarget removed = new ChannelTarget();
        removed.setName("removed");
        removed.setType(ChannelTarget.TargetType.AGENT);
        removed.setTargetId("agent-removed");
        ChannelTarget sales = new ChannelTarget();
        sales.setName("sales");
        sales.setType(ChannelTarget.TargetType.AGENT);
        sales.setTargetId("agent-sales");
        integration.setTargets(List.of(agentTarget, sales));
        when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD))
                .thenReturn(new ResolvedTarget(removed, null, integration, null, null));
        when(router.replaceThreadTarget("discord", CHANNEL, APP + "|" + THREAD, removed, agentTarget)).thenReturn(sales);
        handler.handle(triage(inThread("more")).accepted());
        verify(router).replaceThreadTarget("discord", CHANNEL, APP + "|" + THREAD, removed, agentTarget);
        verify(router, never()).lockThreadTarget(anyString(), anyString(), anyString(), any());
        verify(threads).open(eq("agent-sales"), anyString(), anyString());
        verify(threads, never()).open(eq("agent-1"), anyString(), anyString());
    }

    @Test
    @DisplayName("a follow-up after the target lock expired continues the thread's linked group, not the default target")
    void anExpiredLockKeepsTheLinkedGroup() throws Exception {
        ChannelTarget group = new ChannelTarget();
        group.setName("team");
        group.setType(ChannelTarget.TargetType.GROUP);
        group.setTargetId("g");
        integration.setTargets(List.of(agentTarget, group));
        when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD)).thenReturn(null);
        when(groups.linkedGroupId(APP + "|" + THREAD)).thenReturn(Optional.of("g"));
        handler.handle(triage(inThread("and now?")).accepted());
        verify(groups).run(eq(APP + "|" + THREAD), eq("g"), eq("discord:" + USER), eq("and now?"), any());
        verify(threads, never()).open(anyString(), anyString(), anyString());
        verify(router).claimThreadTarget(eq("discord"), eq(CHANNEL), eq(APP + "|" + THREAD), any());
    }

    @Test
    @DisplayName("a linked group the binding no longer has is not revived by the link")
    void aRemovedLinkedGroupIsNotUsed() throws Exception {
        when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD)).thenReturn(null);
        when(groups.linkedGroupId(APP + "|" + THREAD)).thenReturn(Optional.of("g-removed"));
        handler.handle(triage(inThread("more")).accepted());
        verify(groups, never()).run(anyString(), anyString(), anyString(), anyString(), any());
        verify(threads).open(eq("agent-1"), anyString(), anyString());
    }

    @Test
    @DisplayName("while the shared thread targets cannot be reached the user is told, and no turn runs")
    void anOutageOfTheTargetCacheIsReported() throws Exception {
        when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD))
                .thenThrow(new ClusterUnavailableException("NATS is down (test)"));
        handler.handle(triage(inThread("more")).accepted());
        // a command run inside a thread answers as the edit of the deferred message
        verify(api).editOriginal(eq(integration), any(), eq(DiscordInteractionHandler.THREAD_STATE_UNAVAILABLE));
        verify(threads, never()).open(anyString(), anyString(), anyString());
        verify(conversationService, never()).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("a lock is checked against the integration the router holds now, not the copy triage read")
    void aLockIsCheckedAgainstTheRefreshedIntegration() throws Exception {
        ChannelTarget removed = new ChannelTarget();
        removed.setName("removed");
        removed.setType(ChannelTarget.TargetType.AGENT);
        removed.setTargetId("agent-removed");
        // Triage's copy still binds the target; a refresh since removed it.
        integration.setTargets(List.of(agentTarget, removed));
        var refreshed = new ChannelIntegrationConfiguration();
        refreshed.setName(integration.getName());
        refreshed.setChannelType("discord");
        refreshed.setPlatformConfig(new HashMap<>(integration.getPlatformConfig()));
        refreshed.setTargets(List.of(agentTarget));
        when(router.resolveThreadTarget("discord", CHANNEL, APP + "|" + THREAD))
                .thenReturn(new ResolvedTarget(removed, null, refreshed, null, null));
        handler.handle(triage(inThread("more")).accepted());
        verify(threads, never()).open(eq("agent-removed"), anyString(), anyString());
        verify(threads).open(eq("agent-1"), anyString(), anyString());
    }

    @Test
    @DisplayName("a refresh that removed the server from the binding's allowedGuildIds stops the command before dispatch")
    void aRefreshedBindingThatNoLongerAdmitsTheGuildRefuses() throws Exception {
        var refreshed = new ChannelIntegrationConfiguration();
        refreshed.setName(integration.getName());
        refreshed.setChannelType("discord");
        Map<String, String> pc = new HashMap<>(integration.getPlatformConfig());
        pc.put("allowedGuildIds", "777777777777777777");
        refreshed.setPlatformConfig(pc);
        refreshed.setTargets(List.of(agentTarget));
        when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString()))
                .thenReturn(new ResolvedTarget(agentTarget, "hello", refreshed, null, null));
        handler.handle(triage(command("hello")).accepted());
        verify(conversationService, never()).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        verify(threads, never()).open(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("a notice that cannot be posted does not escape the background task")
    void helpThatCannotBePostedIsContained() throws Exception {
        when(router.resolveTarget(eq("discord"), eq(CHANNEL), anyString())).thenReturn(null);
        when(api.createMessage(any(), eq(ORIGINAL), anyString())).thenThrow(new DiscordDeliveryException("down"));
        handler.handle(triage(command("hello")).accepted());
        verify(api).createMessage(eq(integration), eq(ORIGINAL), anyString());
    }

    @Test
    @DisplayName("the same integration is the same application and channel, not the same display name")
    void sameIntegrationIsNotByName() throws Exception {
        var renamed = new ChannelIntegrationConfiguration();
        renamed.setName("another name");
        renamed.setPlatformConfig(new HashMap<>(integration.getPlatformConfig()));
        assertTrue(DiscordInteractionHandler.sameIntegration(integration, renamed));
        var sameName = new ChannelIntegrationConfiguration();
        sameName.setName(integration.getName());
        Map<String, String> pc = new HashMap<>(integration.getPlatformConfig());
        pc.put("channelId", "888888888888888888");
        sameName.setPlatformConfig(pc);
        assertEquals(false, DiscordInteractionHandler.sameIntegration(integration, sameName));
    }

    @Test
    @DisplayName("turns beyond eddi.discord.max-concurrent-turns are refused, and a finished turn frees its slot")
    void boundsConcurrentTurns() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        doAnswer(inv -> {
            started.countDown();
            release.await();
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
        var one = new DiscordInteractionHandler(router, api, threads, conversationService, new DiscordMetrics(meters), 1,
                Clock.systemUTC(), 1, groups, hitl);
        one.originalRetryDelay = Duration.ZERO;
        Accepted accepted = one.triage(APP, KEY, command("hello")).accepted();
        assertTrue(one.dispatch(accepted));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(false, one.dispatch(accepted));
        assertEquals(1, interactions("busy"));
        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        boolean freed = false;
        while (!freed && System.nanoTime() < deadline) {
            freed = one.dispatch(accepted);
            if (!freed) {
                Thread.sleep(20);
            }
        }
        assertTrue(freed);
        one.shutdown();
    }

    @Test
    @DisplayName("the missing-permissions note is shown on the first message only, not on every streamed one")
    void suffixShownOnce() throws Exception {
        Accepted accepted = triage(command("hello")).accepted();
        var reply = new DiscordInteractionHandler.Reply(accepted,
                new DiscordApiClient.InteractionRef(APP, INTERACTION, "interaction-token"), null, false, " (note)");
        handler.send(reply, "one");
        handler.send(reply, "two");
        verify(api).editOriginal(eq(integration), any(), eq("one (note)"));
        verify(api).followup(eq(integration), any(), eq("two"), eq(false));
    }

    @Test
    @DisplayName("a reply that outlasts the interaction token goes on with the bot token: only the unsent chunks, none twice")
    void windowClosesMidDelivery() throws Exception {
        Accepted accepted = triage(command("hello")).accepted();
        var reply = new DiscordInteractionHandler.Reply(accepted,
                new DiscordApiClient.InteractionRef(APP, INTERACTION, "interaction-token"), null, false, "");
        when(api.createMessage(any(), anyString(), anyString())).thenReturn(new DiscordResponse(200, mapper.createObjectNode(), 0));
        // the first follow-up lands after the 14 minute window has closed
        when(api.followup(any(), any(), anyString(), anyBoolean())).thenAnswer(inv -> {
            now.set(now.get().plus(DiscordInteractionHandler.FOLLOWUP_WINDOW).plusSeconds(1));
            return new DiscordResponse(200, mapper.createObjectNode(), 0);
        });
        String a = "a".repeat(1500);
        String b = "b".repeat(1500);
        String c = "c".repeat(1500);
        handler.send(reply, a + "\n" + b + "\n" + c);
        verify(api).editOriginal(eq(integration), any(), eq(a));
        verify(api).followup(eq(integration), any(), eq(b), eq(false));
        verify(api, times(1)).followup(any(), any(), anyString(), anyBoolean());
        verify(api).createMessage(eq(integration), eq(accepted.interaction().channelId()), eq(c));
        verify(api, times(1)).createMessage(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("Discord saying the interaction webhook is gone sends the rest with the bot token, from the chunk that failed")
    void goneWebhookFallsBackToTheBot() throws Exception {
        Accepted accepted = triage(command("hello")).accepted();
        var reply = new DiscordInteractionHandler.Reply(accepted,
                new DiscordApiClient.InteractionRef(APP, INTERACTION, "interaction-token"), null, false, "");
        when(api.createMessage(any(), anyString(), anyString())).thenReturn(new DiscordResponse(200, mapper.createObjectNode(), 0));
        when(api.followup(any(), any(), anyString(), anyBoolean())).thenReturn(new DiscordResponse(404, mapper.createObjectNode(), 10015));
        String a = "a".repeat(1500);
        String b = "b".repeat(1500);
        String c = "c".repeat(1500);
        handler.send(reply, a + "\n" + b + "\n" + c);
        verify(api).editOriginal(eq(integration), any(), eq(a));
        verify(api).createMessage(eq(integration), eq(accepted.interaction().channelId()), eq(b));
        verify(api).createMessage(eq(integration), eq(accepted.interaction().channelId()), eq(c));
    }

    @Test
    @DisplayName("a first edit Discord answers with 10008 (deferral not stored yet) sends the answer with the bot token")
    void unknownDeferredMessageFallsBackToTheBot() throws Exception {
        Accepted accepted = triage(command("hello")).accepted();
        var reply = new DiscordInteractionHandler.Reply(accepted,
                new DiscordApiClient.InteractionRef(APP, INTERACTION, "interaction-token"), null, false, "");
        when(api.createMessage(any(), anyString(), anyString())).thenReturn(new DiscordResponse(200, mapper.createObjectNode(), 0));
        when(api.editOriginal(any(), any(), anyString())).thenReturn(new DiscordResponse(404, mapper.createObjectNode(), 10008));
        handler.send(reply, "the answer");
        verify(api).createMessage(eq(integration), eq(accepted.interaction().channelId()), eq("the answer"));
    }

    @Test
    @DisplayName("after a 10008 fallback later sends stay on the bot route and never edit the deferral")
    void fallbackRouteIsKeptForLaterSends() throws Exception {
        Accepted accepted = triage(command("hello")).accepted();
        var reply = new DiscordInteractionHandler.Reply(accepted,
                new DiscordApiClient.InteractionRef(APP, INTERACTION, "interaction-token"), null, false, "");
        when(api.createMessage(any(), anyString(), anyString())).thenReturn(new DiscordResponse(200, mapper.createObjectNode(), 0));
        when(api.editOriginal(any(), any(), anyString())).thenReturn(new DiscordResponse(404, mapper.createObjectNode(), 10008));
        handler.send(reply, "first");
        handler.send(reply, "second");
        verify(api, times(1)).editOriginal(any(), any(), anyString());
        verify(api).createMessage(eq(integration), eq(accepted.interaction().channelId()), eq("first"));
        verify(api).createMessage(eq(integration), eq(accepted.interaction().channelId()), eq("second"));
    }

    @Test
    @DisplayName("an uncertain failure starting the thread asks the same message again before any second thread is made")
    void lostThreadAnswerIsReconciled() throws Exception {
        when(api.startThreadFromMessage(any(), anyString(), eq(ORIGINAL), anyString()))
                .thenThrow(new DiscordDeliveryException("Network error"))
                .thenReturn(new DiscordResponse(400, mapper.createObjectNode(), 160004));
        handler.handle(triage(command("hello")).accepted());
        verify(api, never()).createMessage(eq(integration), eq(CHANNEL), anyString());
        verify(api, times(2)).startThreadFromMessage(eq(integration), eq(CHANNEL), eq(ORIGINAL), anyString());
        verify(api).createMessage(integration, ORIGINAL, "agent says hi");
        assertEquals(1, threadsCreated("deferred_response"));
    }

    @Test
    void threadPermissionBits() throws Exception {
        assertTrue(DiscordInteractionHandler.hasThreadPermissions(ALL_THREAD_PERMISSIONS));
        assertEquals(false, DiscordInteractionHandler.hasThreadPermissions(BigInteger.ONE.shiftLeft(38).toString()));
        assertEquals(false, DiscordInteractionHandler.hasThreadPermissions(null));
        assertEquals(false, DiscordInteractionHandler.hasThreadPermissions("-1"));
    }
}
