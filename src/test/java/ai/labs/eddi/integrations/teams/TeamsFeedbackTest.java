/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureMetrics;
import ai.labs.eddi.engine.gdpr.erasure.InMemoryErasureTombstoneStore;
import ai.labs.eddi.integrations.teams.feedback.TeamsFeedbackErasureWriter;
import jakarta.ws.rs.InternalServerErrorException;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.CommentSettings;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.MessageRatingSettings;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.RatingConfig;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.ratings.ConversationRatingMetrics;
import ai.labs.eddi.engine.ratings.ConversationRatingPolicy;
import ai.labs.eddi.engine.ratings.ConversationRatingWriter;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import ai.labs.eddi.integrations.teams.feedback.ITeamsReplyStore;
import ai.labs.eddi.integrations.teams.feedback.ITeamsReplyStore.TeamsReply;
import ai.labs.eddi.modules.output.model.types.TextOutputItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.doThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Feedback clicks become reply ratings — through the same checks as the rating
 * endpoints, and only from the conversation's owner.
 */
class TeamsFeedbackTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String APP = "11111111-2222-3333-4444-555555555555";
    private static final String TENANT = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    private static final String USER = "99999999-8888-7777-6666-555555555555";
    private static final String OTHER_USER = "88888888-8888-7777-6666-555555555555";
    private static final String OWNER = "teams:" + APP + ":" + TENANT + ":" + USER;
    private static final String CONVERSATION = "conv-1";
    private static final String AGENT = "6aba70011a25f8be7920e055";
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");

    private IConversationMemoryStore memoryStore;
    private IConversationRatingStore ratingStore;
    private IConversationDescriptorStore descriptorStore;
    private ConversationRatingPolicy policy;
    private final Map<String, TeamsReply> rows = new HashMap<>();
    private ITeamsReplyStore replies;
    private SimpleMeterRegistry registry;
    private TeamsFeedback feedback;
    private final InMemoryErasureTombstoneStore tombstones = new InMemoryErasureTombstoneStore();
    private TeamsFeedbackErasureWriter erasureWriter;
    private ErasureGuard guard;
    private final GdprComplianceService gdpr = mock(GdprComplianceService.class);
    private ConversationDescriptor descriptor;
    private ConversationMemorySnapshot snapshot;
    private RatingConfig config;

    @BeforeEach
    void setUp() throws Exception {
        memoryStore = mock(IConversationMemoryStore.class);
        ratingStore = mock(IConversationRatingStore.class);
        policy = mock(ConversationRatingPolicy.class);
        descriptorStore = mock(IConversationDescriptorStore.class);

        descriptor = new ConversationDescriptor();
        descriptor.setUserId(OWNER);
        descriptor.setAgentResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT + "?version=2"));
        descriptor.setLastModifiedOn(Date.from(NOW.minus(Duration.ofMinutes(5))));
        when(descriptorStore.readDescriptor(CONVERSATION, 0)).thenReturn(descriptor);

        // The conversation start (greeting) and two turns: steps 0, 1 and 2.
        snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId(AGENT);
        snapshot.setAgentVersion(2);
        List<ConversationOutput> outputs = new ArrayList<>();
        outputs.add(output("Hello!"));
        outputs.add(output("First answer"));
        outputs.add(output("Second answer"));
        snapshot.setConversationOutputs(outputs);
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenReturn(snapshot);
        when(memoryStore.loadConversationMemoryTail(CONVERSATION)).thenAnswer(inv -> ConversationMemoryTail.ofFullSnapshot(snapshot));

        config = new RatingConfig();
        config.setEnabled(true);
        MessageRatingSettings messages = new MessageRatingSettings();
        messages.setEnabled(true);
        config.setMessageRating(messages);
        config.setRatingWindowHours(24);
        when(policy.ratingConfigOf(AGENT, 2)).thenReturn(Optional.of(config));
        when(policy.requireRatingConfig(any(), any())).thenAnswer(inv -> policy.ratingConfigOf(inv.getArgument(0), inv.getArgument(1)));
        when(ratingStore.upsert(any())).thenAnswer(inv -> inv.getArgument(0));

        replies = mock(ITeamsReplyStore.class);
        doAnswer(inv -> {
            TeamsReply reply = inv.getArgument(0);
            rows.put(reply.appId() + "|" + reply.conversationId() + "|" + reply.messageId(), reply);
            return null;
        }).when(replies).put(any());
        when(replies.find(any(), any(), any())).thenAnswer(inv -> Optional.ofNullable(
                rows.get(inv.getArgument(0) + "|" + inv.getArgument(1) + "|" + inv.getArgument(2))));

        registry = new SimpleMeterRegistry();
        var writer = new ConversationRatingWriter(descriptorStore, null, memoryStore, policy, ratingStore, gdpr,
                new ConversationRatingMetrics(registry), Clock.fixed(NOW, ZoneOffset.UTC));
        doAnswer(inv -> rows.values().removeIf(row -> row.eddiConversationId().equals(inv.getArgument(0))
                && row.messageId().equals(inv.getArgument(1)))).when(replies).deleteMessage(any(), any());
        erasureWriter = new TeamsFeedbackErasureWriter(replies, ratingStore);
        guard = new ErasureGuard(tombstones, List.of(erasureWriter), new ErasureMetrics(registry), Duration.ofDays(400), Duration.ofSeconds(5),
                Duration.ZERO, Clock.fixed(NOW, ZoneOffset.UTC));
        feedback = new TeamsFeedback(writer, replies, memoryStore, MAPPER, new TeamsMetrics(registry), guard, erasureWriter,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ConversationOutput output(String text) {
        ConversationOutput output = new ConversationOutput();
        output.put("input", "hi");
        // As it is read back from the store: the output item as a map.
        output.put("output", List.of(Map.of("type", "text", "text", text, "delay", 0)));
        return output;
    }

    /**
     * The snapshot a turn returns: only its own step, its output still the object
     * the pipeline wrote.
     */
    private static SimpleConversationMemorySnapshot turnShowing(String text) {
        var turn = new SimpleConversationMemorySnapshot();
        turn.setAgentId(AGENT);
        turn.setAgentVersion(2);
        ConversationOutput output = new ConversationOutput();
        output.put("input", "hi");
        output.put("output", List.of(new TextOutputItem(text)));
        turn.setConversationOutputs(new ArrayList<>(List.of(output)));
        return turn;
    }

    private static ChannelIntegrationConfiguration integration() {
        var integration = new ChannelIntegrationConfiguration();
        integration.setPlatformConfig(new HashMap<>(Map.of("appId", APP)));
        return integration;
    }

    private static TeamsActivityHandler.Activity activity(String type, String aadObjectId, Map<String, Object> extra) {
        Map<String, Object> node = new HashMap<>();
        node.put("type", type);
        node.put("id", "act-1");
        node.put("serviceUrl", "https://smba.trafficmanager.net/emea/");
        node.put("from", Map.of("id", "29:user", "aadObjectId", aadObjectId));
        node.put("recipient", Map.of("id", "28:" + APP));
        node.put("conversation", Map.of("id", "19:chan@thread.tacv2;messageid=100", "conversationType", "channel", "tenantId", TENANT));
        node.putAll(extra);
        return TeamsActivityHandler.parse(MAPPER.valueToTree(node));
    }

    private static TeamsActivityHandler.Activity click(String aadObjectId, String reaction, String feedbackText) {
        Map<String, Object> actionValue = new HashMap<>();
        actionValue.put("reaction", reaction);
        if (feedbackText != null) {
            actionValue.put("feedback", feedbackText);
        }
        return activity("invoke", aadObjectId, Map.of("name", "message/submitAction", "replyToId", "msg-1", "value",
                Map.of("actionName", "feedback", "actionValue", actionValue)));
    }

    private void rememberLatestReply() {
        var options = feedback.optionsFor(integration(), CONVERSATION, turnShowing("Second answer"));
        assertTrue(options.feedback());
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-1", CONVERSATION, OWNER, options);
    }

    private double count(String outcome) {
        var counter = registry.find("eddi_teams_activities_total").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private ConversationRating stored() {
        ArgumentCaptor<ConversationRating> rating = ArgumentCaptor.forClass(ConversationRating.class);
        verify(ratingStore).upsert(rating.capture());
        return rating.getValue();
    }

    @Test
    @DisplayName("the step remembered for a reply is the one the rating check accepts: greeting and two turns rate step 2")
    void stepIndexRoundTrip() {
        rememberLatestReply();
        TeamsReply row = rows.values().iterator().next();
        assertEquals(2, row.stepIndex());
        assertEquals("19:chan@thread.tacv2", row.conversationId(), "keyed without the thread's messageid");
        assertEquals(NOW.plus(Duration.ofHours(24)).plus(Duration.ofDays(30)), row.expiresAt(),
                "the window moves with the conversation, so the row outlives it");

        feedback.handleFeedback(APP, TENANT, click(USER, "like", null));

        ConversationRating rating = stored();
        assertEquals(2, rating.stepIndex());
        assertEquals(1, rating.score());
        assertEquals("teams", rating.channel());
        assertEquals(OWNER, rating.userId());
        assertEquals(1, count(TeamsMetrics.FEEDBACK_RECORDED));
    }

    @Test
    @DisplayName("a dislike is score 0, and its text becomes the comment when the agent takes comments, cut to the limit")
    void dislikeWithComment() {
        CommentSettings comment = new CommentSettings();
        comment.setEnabled(true);
        comment.setMaxLength(10);
        config.setComment(comment);
        rememberLatestReply();

        feedback.handleFeedback(APP, TENANT, click(USER, "dislike", "{\"feedbackText\":\"far too long an answer\"}"));

        ConversationRating rating = stored();
        assertEquals(0, rating.score());
        assertEquals("far too lo", rating.comment());
    }

    @Test
    @DisplayName("feedback text is dropped, not refused, when the agent takes no comments")
    void commentDroppedWhenNotAccepted() {
        rememberLatestReply();
        feedback.handleFeedback(APP, TENANT, click(USER, "dislike", "plain words"));
        assertNull(stored().comment());
        assertEquals(1, count(TeamsMetrics.FEEDBACK_RECORDED));
    }

    @Test
    @DisplayName("a click by anyone but the conversation's owner is ignored")
    void notOwner() throws Exception {
        rememberLatestReply();
        feedback.handleFeedback(APP, TENANT, click(OTHER_USER, "like", null));
        verify(ratingStore, never()).upsert(any());
        assertEquals(1, count(TeamsMetrics.FEEDBACK_NOT_OWNER));
    }

    @Test
    @DisplayName("a conversation whose descriptor no longer names the clicker is not rated in their name")
    void descriptorOwnerChanged() {
        rememberLatestReply();
        descriptor.setUserId("someone-else");
        feedback.handleFeedback(APP, TENANT, click(USER, "like", null));
        verify(ratingStore, never()).upsert(any());
        assertEquals(1, count(TeamsMetrics.FEEDBACK_NOT_OWNER));
    }

    @Test
    @DisplayName("a click on a message that carried no ratable reply is ignored")
    void unknownMessage() {
        feedback.handleFeedback(APP, TENANT, click(USER, "like", null));
        verify(ratingStore, never()).upsert(any());
        assertEquals(1, count(TeamsMetrics.FEEDBACK_UNKNOWN_MESSAGE));
    }

    @Test
    @DisplayName("an unknown reaction is ignored")
    void invalidReaction() {
        rememberLatestReply();
        feedback.handleFeedback(APP, TENANT, click(USER, "meh", null));
        verify(ratingStore, never()).upsert(any());
        assertEquals(1, count(TeamsMetrics.FEEDBACK_INVALID));
    }

    @Test
    @DisplayName("the rating checks still apply: ratings switched off since are refused and counted")
    void ratingChecksApply() {
        rememberLatestReply();
        config.getMessageRating().setEnabled(false);
        feedback.handleFeedback(APP, TENANT, click(USER, "like", null));
        verify(ratingStore, never()).upsert(any());
        assertEquals(1, count(TeamsMetrics.FEEDBACK_REFUSED));
    }

    @Test
    @DisplayName("a click of a user whose processing is restricted is refused and counted, not an error")
    void processingRestricted() {
        rememberLatestReply();
        when(gdpr.isProcessingRestricted(OWNER)).thenReturn(true);
        feedback.handleFeedback(APP, TENANT, click(USER, "like", null));
        verify(ratingStore, never()).upsert(any());
        assertEquals(1, count(TeamsMetrics.FEEDBACK_REFUSED));
    }

    @Test
    @DisplayName("nothing is remembered for a reply posted without feedback buttons")
    void noRowWithoutButtons() {
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-1", CONVERSATION, OWNER,
                new TeamsFeedback.ReplyOptions(true, false, 24, -1, NOW));
        assertTrue(rows.isEmpty());
    }

    @Test
    @DisplayName("an agent without a rating window still gets an expiry: thirty days")
    void unlimitedWindowIsCapped() {
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-1", CONVERSATION, OWNER,
                new TeamsFeedback.ReplyOptions(true, true, 0, 2, NOW));
        assertEquals(NOW.plus(Duration.ofDays(30)), rows.values().iterator().next().expiresAt());
    }

    @Test
    @DisplayName("buttons follow the agent version's reply ratings; the label follows the integration")
    void options() {
        var integration = integration();
        var turn = turnShowing("Second answer");

        var options = feedback.optionsFor(integration, CONVERSATION, turn);
        assertTrue(options.aiLabel());
        assertTrue(options.feedback());
        assertEquals(24, options.ratingWindowHours());

        turn.setAgentVersion(3);
        assertFalse(feedback.optionsFor(integration, CONVERSATION, turn).feedback(), "a version without ratings gets no buttons");
        turn.setAgentVersion(2);

        config.getMessageRating().setEnabled(false);
        integration.setPlatformConfig(new HashMap<>(Map.of("appId", APP, "aiLabel", "false")));
        options = feedback.optionsFor(integration, CONVERSATION, turn);
        assertFalse(options.aiLabel());
        assertFalse(options.feedback());
    }

    @Test
    @DisplayName("a reply remembered after its user's erasure, or its conversation's delete, leaves no row")
    void erasedBeforeRemembering() {
        var options = feedback.optionsFor(integration(), CONVERSATION, turnShowing("Second answer"));
        guard.tombstoneUser(OWNER, List.of());
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-1", CONVERSATION, OWNER, options);
        guard.tombstoneConversation("conv-2");
        feedback.remember(APP, activity("message", OTHER_USER, Map.of()), "msg-2", "conv-2", OWNER + "x", options);
        verify(replies, never()).put(any());
    }

    @Test
    @DisplayName("an erasure that begins while a reply's row is being written takes the row back")
    void erasedWhileRemembering() {
        var options = feedback.optionsFor(integration(), CONVERSATION, turnShowing("Second answer"));
        doAnswer(inv -> {
            TeamsReply reply = inv.getArgument(0);
            rows.put("row", reply);
            guard.tombstoneUser(OWNER, List.of());
            return null;
        }).when(replies).put(any());
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-1", CONVERSATION, OWNER, options);
        verify(replies).put(any());
        assertTrue(rows.isEmpty(), "the row of an erased user stays: " + rows);
    }

    @Test
    @DisplayName("a click on an erased conversation stores no rating, and one overtaken by the erasure is taken back")
    void erasedWhileRating() {
        rememberLatestReply();
        when(ratingStore.upsert(any())).thenAnswer(inv -> {
            guard.tombstoneConversation(CONVERSATION);
            return inv.getArgument(0);
        });
        feedback.handleFeedback(APP, TENANT, click(USER, "like", null));
        verify(ratingStore).delete(CONVERSATION, 2);

        feedback.handleFeedback(APP, TENANT, click(USER, "dislike", null));
        verify(ratingStore, times(1)).upsert(any());
        assertEquals(2, count(TeamsMetrics.FEEDBACK_REFUSED));
        assertEquals(0, count(TeamsMetrics.FEEDBACK_RECORDED));
    }

    @Test
    @DisplayName("a store that fails for a moment still remembers the reply; one that stays down is given up without an error")
    void rememberRetries() {
        var options = feedback.optionsFor(integration(), CONVERSATION, turnShowing("Second answer"));
        doThrow(new IllegalStateException("down")).doAnswer(inv -> rows.put("row", inv.getArgument(0))).when(replies).put(any());
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-1", CONVERSATION, OWNER, options);
        assertEquals(1, rows.size());

        doThrow(new IllegalStateException("down")).when(replies).put(any());
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-2", CONVERSATION, OWNER, options);
        verify(replies, times(2 + TeamsFeedback.REMEMBER_ATTEMPTS)).put(any());
    }

    @Test
    @DisplayName("a click that cannot be stored is an error for its sender, not a refusal")
    void storeFailureIsThrown() throws Exception {
        rememberLatestReply();
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenThrow(new IResourceStore.ResourceStoreException("down"));
        var click = click(USER, "like", null);
        assertThrows(InternalServerErrorException.class, () -> feedback.handleFeedback(APP, TENANT, click));
        assertEquals(0, count(TeamsMetrics.FEEDBACK_REFUSED));
    }

    @Test
    @DisplayName("an unreadable descriptor, agent or tombstone is an error, not a refusal")
    void outagesAreErrors() throws Exception {
        rememberLatestReply();
        var click = click(USER, "like", "{\"feedbackText\":\"good\"}");

        doThrow(new InternalServerErrorException("down")).when(policy).requireRatingConfig(any(), any());
        assertThrows(InternalServerErrorException.class, () -> feedback.handleFeedback(APP, TENANT, click));
        doAnswer(inv -> Optional.of(config)).when(policy).requireRatingConfig(any(), any());

        tombstones.failReads = true;
        assertThrows(IllegalStateException.class, () -> feedback.handleFeedback(APP, TENANT, click));
        tombstones.failReads = false;

        when(descriptorStore.readDescriptor(CONVERSATION, 0)).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertThrows(InternalServerErrorException.class, () -> feedback.handleFeedback(APP, TENANT, click));

        verify(ratingStore, never()).upsert(any());
        assertEquals(0, count(TeamsMetrics.FEEDBACK_REFUSED));
        assertEquals(0, count(TeamsMetrics.FEEDBACK_NOT_OWNER));
        assertEquals(3, count(TeamsMetrics.FEEDBACK_FAILED));
    }

    @Test
    @DisplayName("an outage before the store is reached leaves the user's earlier rating alone, whatever the checks throw")
    void outageBeforeTheStoreKeepsTheEarlierRating() throws Exception {
        rememberLatestReply();
        var click = click(USER, "like", null);
        when(memoryStore.loadConversationMemorySnapshot(CONVERSATION)).thenAnswer(inv -> {
            tombstones.failReads = true;
            throw new IllegalStateException("connection pool exhausted");
        });
        assertThrows(InternalServerErrorException.class, () -> feedback.handleFeedback(APP, TENANT, click));

        tombstones.failReads = false;
        when(gdpr.isProcessingRestricted(OWNER)).thenAnswer(inv -> {
            tombstones.failReads = true;
            throw new ProcessingRestrictionUnavailableException("down", null);
        });
        assertThrows(ProcessingRestrictionUnavailableException.class, () -> feedback.handleFeedback(APP, TENANT, click));
        verify(ratingStore, never()).delete(any(), anyInt());
    }

    @Test
    @DisplayName("a stored output without a key the turn shows is not the turn's; the derived finish reason does not count")
    void everyShownKeyCounts() {
        ConversationOutput shown = output("Second answer");
        shown.put("finishReason", "length");
        assertTrue(feedback.sameTurn(shown, output("Second answer")));
        shown.put("actions", List.of("a"));
        assertFalse(feedback.sameTurn(shown, output("Second answer")));
    }

    @Test
    @DisplayName("another turn stored before the reply is posted: no buttons, rather than buttons that rate the other reply")
    void laterTurnMeansNoButtons() {
        // The conversation's last output is "Second answer"; this turn answered "First
        // answer".
        var options = feedback.optionsFor(integration(), CONVERSATION, turnShowing("First answer"));
        assertFalse(options.feedback());
        assertEquals(-1, options.stepIndex());
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-1", CONVERSATION, OWNER, options);
        assertTrue(rows.isEmpty());
    }

    @Test
    @DisplayName("a stored output that shares no key with the turn's is not the turn's")
    void nothingToCompare() {
        ConversationOutput shown = new ConversationOutput();
        shown.put("turnFinishReason", "length");
        assertFalse(feedback.sameTurn(shown, output("Second answer")));
    }

    @Test
    @DisplayName("the step is read once, before posting: remember stores the bound step and reads nothing")
    void rememberReadsNothing() throws Exception {
        var options = feedback.optionsFor(integration(), CONVERSATION, turnShowing("Second answer"));
        // A turn stored after the reply was posted no longer moves the rating.
        snapshot.getConversationOutputs().add(output("Third answer"));
        feedback.remember(APP, activity("message", USER, Map.of()), "msg-1", CONVERSATION, OWNER, options);
        assertEquals(2, rows.values().iterator().next().stepIndex());
        verify(memoryStore, times(1)).loadConversationMemoryTail(CONVERSATION);
    }

    @Test
    @DisplayName("feedback text is read from Teams' JSON string, or taken as it is")
    void feedbackText() {
        assertEquals("too long", feedback.feedbackText("{\"feedbackText\":\"too long\"}"));
        assertEquals("just text", feedback.feedbackText(" just text "));
        assertNull(feedback.feedbackText("{\"other\":1}"));
        assertNull(feedback.feedbackText(" "));
    }
}
