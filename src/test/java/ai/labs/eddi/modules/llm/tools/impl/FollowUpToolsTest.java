/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.ConversationMemory;
import java.util.Set;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.modules.llm.model.AgentOpsConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.engine.security.TurnOrigin;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FollowUpToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-04T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String SOON = "2026-11-10T09:00:00Z";

    private IScheduleStore store;
    private final List<ScheduleConfiguration> stored = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IScheduleStore.class);
        when(store.createSchedule(any())).thenAnswer(inv -> {
            ScheduleConfiguration schedule = inv.getArgument(0);
            schedule.setId("sched-" + (stored.size() + 1));
            stored.add(schedule);
            return schedule.getId();
        });
        when(store.readSchedulesByAgentId(anyString(), anyInt(), anyInt(), anyBoolean())).thenAnswer(inv -> List.copyOf(stored));
    }

    private FollowUpTools tools(AgentOpsConfig.FollowUp limits, boolean inGroup) {
        return new FollowUpTools(new FollowUpTools.Booker("agent-1", "alice", "conv-1", inGroup, List.of("team-a")), limits, store, CLOCK);
    }

    private FollowUpTools tools() {
        return tools(null, false);
    }

    private static JsonNode parse(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    @Test
    void booksAOneShotForTheOwnConversationWithACostCeiling() throws Exception {
        JsonNode out = parse(tools().scheduleFollowup(SOON, "check the approvals", null));

        assertTrue(out.get("booked").asBoolean(), out.toString());
        ScheduleConfiguration schedule = stored.get(0);
        assertEquals(SOON, schedule.getOneTimeAt());
        assertEquals(Instant.parse(SOON), schedule.getNextFire());
        assertEquals("agent-1", schedule.getAgentId());
        assertEquals("alice", schedule.getUserId());
        assertEquals("alice", schedule.getCreatedBy());
        assertEquals("persistent", schedule.getConversationStrategy());
        assertEquals("conv-1", schedule.getPersistentConversationId());
        assertEquals(AgentOpsConfig.DEFAULT_MAX_COST_PER_FIRE_USD, schedule.getMaxCostPerFire(), "never unlimited");
        assertFalse(schedule.isCreatorAdmin());
        assertEquals(List.of("team-a"), schedule.getCreatorTeams());
        assertEquals(FollowUpTools.METADATA_TYPE_VALUE, schedule.getMetadata().get(FollowUpTools.METADATA_TYPE_KEY));
    }

    @Test
    void aCheckBackBookedUnderASenderRoleCarriesItsToolCeiling() throws Exception {
        // Email plan v3 §9: a "new"-strategy check-back starts a conversation that
        // must be under the same sender role's tool ceiling as the turn that booked it.
        var principals = new ResolutionPrincipalContext();
        principals.bind(new ResolutionPrincipal("email:x:ann@customer-a.com", ResolutionPrincipal.Provenance.SELF_ASSERTED, TurnOrigin.EMAIL,
                Set.of("kb_search", "scheduleFollowup")));
        try {
            assertTrue(parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        } finally {
            principals.clear();
        }
        assertEquals(Set.of("kb_search", "scheduleFollowup"), TurnToolCeiling.fromMetadata(stored.get(0).getMetadata()));

        assertTrue(parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        assertNull(TurnToolCeiling.fromMetadata(stored.get(1).getMetadata()), "a booking without a ceiling carries none");
    }

    @Test
    void aCheckBackBookedByAMailStartedTurnCarriesTheTaint() throws Exception {
        // Email plan v3 §5.3: a "new"-strategy check-back starts a conversation that
        // must be as tainted as the turn that booked it.
        var principals = new ResolutionPrincipalContext();
        principals.bind(new ResolutionPrincipal("alice", ResolutionPrincipal.Provenance.SELF_ASSERTED, TurnOrigin.EMAIL));
        try {
            assertTrue(parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        } finally {
            principals.clear();
        }
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(stored.get(0).getMetadata()));

        assertTrue(parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        assertNull(TurnOrigin.fromMetadata(stored.get(1).getMetadata()), "an untainted booking carries none");
    }

    @Test
    void aCheckBackBookedUnderAnEmailGateCarriesTheGateNextToTheOrigin() throws Exception {
        Map<String, Object> gate = Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"), "rejectedReply", "No.");
        var booker = new FollowUpTools.Booker("agent-1", "alice", "conv-1", false, List.of(), gate);
        var principals = new ResolutionPrincipalContext();
        principals.bind(new ResolutionPrincipal("alice", ResolutionPrincipal.Provenance.SELF_ASSERTED, TurnOrigin.EMAIL));
        try {
            assertTrue(parse(new FollowUpTools(booker, null, store, CLOCK).scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        } finally {
            principals.clear();
        }

        Map<String, Object> metadata = stored.get(0).getMetadata();
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(metadata));
        assertEquals(gate, metadata.get(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    void anUntaintedBookingCarriesNoGateEvenIfOneIsKnown() throws Exception {
        var booker = new FollowUpTools.Booker("agent-1", "alice", "conv-1", false, List.of(), Map.of("policy", "actions"));

        assertTrue(parse(new FollowUpTools(booker, null, store, CLOCK).scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());

        assertNull(stored.get(0).getMetadata().get(EmailApprovalGate.SCHEDULE_METADATA_KEY), "the gate is armed only with the taint");
    }

    @Test
    void aTaintedBookingWithoutAGateCarriesNone() throws Exception {
        var principals = new ResolutionPrincipalContext();
        principals.bind(new ResolutionPrincipal("alice", ResolutionPrincipal.Provenance.SELF_ASSERTED, TurnOrigin.EMAIL));
        try {
            assertTrue(parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        } finally {
            principals.clear();
        }

        assertFalse(stored.get(0).getMetadata().containsKey(EmailApprovalGate.SCHEDULE_METADATA_KEY));
    }

    @Test
    void theGateIsTakenFromTheTurnsMemory() {
        var memory = new ConversationMemory("conv-1", "agent-1", 1, "alice");
        memory.setOrigin(TurnOrigin.EMAIL);
        memory.setEmailApprovalGate(Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup")));

        Map<String, Object> carried = EmailApprovalGate.carriedBy(memory);

        assertEquals("everyTurn", carried.get("policy"));
        assertEquals(List.of("lookup"), carried.get("readOnlyTools"));
        assertFalse(carried.containsKey("preRun"), "the per-turn flag is not carried");
        assertNull(EmailApprovalGate.carriedBy(new ConversationMemory("c", "a", 1, "u")), "untainted: no gate");
    }

    @Test
    void theAgentTargetStartsAFreshConversation() throws Exception {
        assertTrue(parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        assertEquals("new", stored.get(0).getConversationStrategy());
        assertNull(stored.get(0).getPersistentConversationId());
        assertEquals(FollowUpTools.TARGET_AGENT, stored.get(0).getMetadata().get(FollowUpTools.METADATA_TARGET));
    }

    @Test
    void theBookingRecordsItsTarget_soOnlyAConversationTargetCheckBackSparesTheConversationItPointsAt() throws Exception {
        assertTrue(parse(tools().scheduleFollowup(SOON, "again", null)).get("booked").asBoolean());
        assertTrue(parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        ScheduleConfiguration ownChat = stored.get(0);
        ScheduleConfiguration fresh = stored.get(1);
        assertEquals(FollowUpTools.TARGET_CONVERSATION, ownChat.getMetadata().get(FollowUpTools.METADATA_TARGET));
        assertTrue(FollowUpTools.continuesBookersConversation(ownChat));

        // An edit switched the agent-target check-back to persistent and a fire
        // recorded the conversation it created.
        fresh.setConversationStrategy("persistent");
        fresh.setPersistentConversationId("fire-created");
        assertFalse(FollowUpTools.continuesBookersConversation(fresh));
    }

    @Test
    void aRowRelabelledAsAgentTarget_whileItStillRecordsItsBookedConversation_stillSparesThatConversation() throws Exception {
        // A genuine agent-target booking never records a booked conversation, so a
        // row with both was relabelled by an edit made before the markers were
        // carried over: the booked conversation decides, not the label.
        assertTrue(parse(tools().scheduleFollowup(SOON, "again", null)).get("booked").asBoolean());
        ScheduleConfiguration relabelled = stored.get(0);
        relabelled.getMetadata().put(FollowUpTools.METADATA_TARGET, FollowUpTools.TARGET_AGENT);
        assertTrue(FollowUpTools.continuesBookersConversation(relabelled));

        // Moved off the booked conversation (a rollover), it is the schedule's own.
        relabelled.setPersistentConversationId("fire-created");
        assertFalse(FollowUpTools.continuesBookersConversation(relabelled));
    }

    @Test
    void theMarkerAloneIsNoProof_aBookedConversationIdEqualToThePointerIsRequired() {
        // A row with the check-back marker but no booked conversation id (whatever its
        // target says) points at a conversation its own fire created.
        ScheduleConfiguration schedule = new ScheduleConfiguration();
        schedule.setPersistentConversationId("fire-created");
        schedule.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE,
                FollowUpTools.METADATA_TARGET, FollowUpTools.TARGET_CONVERSATION)));
        assertFalse(FollowUpTools.continuesBookersConversation(schedule));

        schedule.getMetadata().put(FollowUpTools.METADATA_CONVERSATION, " ");
        assertFalse(FollowUpTools.continuesBookersConversation(schedule), "a blank booked id is no id");

        schedule.getMetadata().put(FollowUpTools.METADATA_CONVERSATION, "fire-created");
        assertTrue(FollowUpTools.continuesBookersConversation(schedule));
    }

    @Test
    void stripCheckBackMarkers_dropsOnlyTheBookingMarkers() {
        ScheduleConfiguration body = new ScheduleConfiguration();
        body.setMetadata(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE, FollowUpTools.METADATA_TARGET,
                FollowUpTools.TARGET_CONVERSATION, FollowUpTools.METADATA_BOOKED_BY, "agent-1", "note", "kept"));

        FollowUpTools.stripCheckBackMarkers(body);

        assertEquals(Map.of("note", "kept"), body.getMetadata());
    }

    @Test
    void carryCheckBackMarkers_ontoAScheduleThatIsNoCheckBack_dropsTheBodysMarkers() {
        ScheduleConfiguration stored = new ScheduleConfiguration();
        stored.setMetadata(Map.of("note", "stored"));
        ScheduleConfiguration body = new ScheduleConfiguration();
        body.setMetadata(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE, FollowUpTools.METADATA_CONVERSATION,
                "sched-own"));

        FollowUpTools.carryCheckBackMarkers(stored, body);

        assertFalse(body.getMetadata().containsKey(FollowUpTools.METADATA_TYPE_KEY));
        body.setPersistentConversationId("sched-own");
        assertFalse(FollowUpTools.continuesBookersConversation(body));
    }

    @Test
    void carryCheckBackMarkers_keepsTheBookedToolCeilingWhenTheBodyReplacesMetadata() {
        ScheduleConfiguration stored = new ScheduleConfiguration();
        stored.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE,
                FollowUpTools.METADATA_TARGET, FollowUpTools.TARGET_AGENT, TurnToolCeiling.CONTEXT_KEY,
                List.of("kb_search"))));
        ScheduleConfiguration body = new ScheduleConfiguration();
        body.setMetadata(new LinkedHashMap<>());

        FollowUpTools.carryCheckBackMarkers(stored, body);

        assertEquals(List.of("kb_search"), body.getMetadata().get(TurnToolCeiling.CONTEXT_KEY));
    }

    private FollowUpTools toolsAtDepth(int depth, AgentOpsConfig.FollowUp limits) {
        return new FollowUpTools(new FollowUpTools.Booker("agent-1", "alice", "conv-1", false, List.of("team-a")).withChainDepth(depth), limits,
                store, CLOCK);
    }

    @Test
    void aTurnNoCheckBackStartedBooksTheFirstOfAChain() throws Exception {
        assertTrue(parse(toolsAtDepth(0, null).scheduleFollowup(SOON, "look again", null)).get("booked").asBoolean());

        assertEquals(1, stored.get(0).getMetadata().get(FollowUpTools.METADATA_DEPTH));
        assertEquals(1, FollowUpTools.chainDepthOf(stored.get(0)));
    }

    @Test
    void aTurnACheckBackStartedBooksTheNextUntilTheChainIsFull() throws Exception {
        assertTrue(parse(toolsAtDepth(2, null).scheduleFollowup(SOON, "look again", null)).get("booked").asBoolean());
        assertEquals(3, stored.get(0).getMetadata().get(FollowUpTools.METADATA_DEPTH));

        JsonNode refused = parse(toolsAtDepth(AgentOpsConfig.DEFAULT_MAX_CHAIN_LENGTH, null).scheduleFollowup(SOON, "look again", null));

        assertFalse(refused.get("booked").asBoolean(), refused.toString());
        assertEquals(1, stored.size(), "nothing is scheduled past the limit");
        String message = refused.get("message").asText();
        assertTrue(message.contains("at most 3"), message);
        assertTrue(message.contains("once they write again"), message);
    }

    @Test
    void theChainLengthIsConfigurableAndZeroStillLetsAPersonsTurnBook() throws Exception {
        var limits = new AgentOpsConfig.FollowUp();
        limits.setMaxChainLength(1);
        assertFalse(parse(toolsAtDepth(1, limits).scheduleFollowup(SOON, "again", null)).get("booked").asBoolean());
        assertTrue(parse(toolsAtDepth(0, limits).scheduleFollowup(SOON, "again", null)).get("booked").asBoolean());

        limits.setMaxChainLength(0);
        assertTrue(parse(toolsAtDepth(0, limits).scheduleFollowup(SOON, "again", null)).get("booked").asBoolean());
        assertFalse(parse(toolsAtDepth(1, limits).scheduleFollowup(SOON, "again", null)).get("booked").asBoolean());
        assertEquals(3, new AgentOpsConfig.FollowUp().effectiveMaxChainLength(), "a stored config without the field keeps the default");
    }

    @Test
    void carryCheckBackMarkers_keepsTheStoredDepthAndIgnoresTheBodys() {
        ScheduleConfiguration storedRow = new ScheduleConfiguration();
        storedRow.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE,
                FollowUpTools.METADATA_DEPTH, 3)));
        ScheduleConfiguration body = new ScheduleConfiguration();
        body.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_DEPTH, 1)));

        FollowUpTools.carryCheckBackMarkers(storedRow, body);
        assertEquals(3, body.getMetadata().get(FollowUpTools.METADATA_DEPTH));

        ScheduleConfiguration plain = new ScheduleConfiguration();
        plain.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_DEPTH, 1)));
        FollowUpTools.stripCheckBackMarkers(plain);
        assertFalse(plain.getMetadata().containsKey(FollowUpTools.METADATA_DEPTH));
    }

    @Test
    void theChainDepthOfATurnIsReadFromItsOwnStepOnly() {
        var memory = new ConversationMemory("conv-1", "agent-1", 1, "alice");
        assertEquals(0, FollowUpTools.chainDepthOf(memory));

        memory.getCurrentStep().storeData(new Data<>("context:followUpDepth", new Context(Context.ContextType.string, "2")));
        assertEquals(2, FollowUpTools.chainDepthOf(memory));

        // The next turn, a person's message, carries no depth: it starts afresh.
        memory.startNextStep();
        assertEquals(0, FollowUpTools.chainDepthOf(memory));

        // A turn the agent continued by itself counts like the turn it continues.
        memory.getCurrentStep().storeData(new Data<>("context:followUpDepth", new Context(Context.ContextType.string, "2")));
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>("context:selfContinuation", new Context(Context.ContextType.object, Map.of("number", 1))));
        assertEquals(2, FollowUpTools.chainDepthOf(memory));
    }

    @Test
    void aMemberOfADiscussionStartedFromTheThirdCheckBackCannotBookAnother() throws Exception {
        // What a member's turn of such a discussion carries (CheckBackChain).
        var memberTurn = new ConversationMemory("conv-1", "agent-1", 1, "alice");
        memberTurn.getCurrentStep().storeData(new Data<>("context:followUpDepth", new Context(Context.ContextType.string, "3")));
        var tools = new FollowUpTools(
                new FollowUpTools.Booker("agent-1", "alice", "conv-1", true, List.of("team-a"))
                        .withChainDepth(FollowUpTools.chainDepthOf(memberTurn)),
                null, store, CLOCK);

        JsonNode refused = parse(tools.scheduleFollowup(SOON, "look again", "agent"));

        assertFalse(refused.get("booked").asBoolean(), refused.toString());
        assertTrue(stored.isEmpty());
    }

    @Test
    void aCheckBackBookedByAWithheldTurnSaysSo_andAnEditCannotClearIt() throws Exception {
        assertTrue(CallerIdentityContext.withCredentialsWithheldIf(true,
                () -> parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean()));
        assertTrue(FollowUpTools.bookedWithheld(stored.get(0)));
        assertTrue(parse(tools().scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        assertFalse(FollowUpTools.bookedWithheld(stored.get(1)), "an ordinary booking carries nothing");

        ScheduleConfiguration body = new ScheduleConfiguration();
        body.setMetadata(new LinkedHashMap<>());
        FollowUpTools.carryCheckBackMarkers(stored.get(0), body);
        assertTrue(FollowUpTools.bookedWithheld(body));
    }

    @Test
    void inAGroupDiscussionOnlyTheAgentTargetIsOffered() throws Exception {
        assertFalse(parse(tools(null, true).scheduleFollowup(SOON, "again", null)).get("booked").asBoolean());
        assertTrue(parse(tools(null, true).scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
    }

    @Test
    void aConsultedAgentCannotBookACheckBackIntoItsOwnConversation_onlyAFreshOne() throws Exception {
        var consulted = new FollowUpTools(
                new FollowUpTools.Booker("agent-1", "email-consult:int1:0123abcd", "conv-1", false, List.of(), null, true), null, store, CLOCK);

        assertFalse(parse(consulted.scheduleFollowup(SOON, "again", null)).get("booked").asBoolean(), "its conversation ends once it has answered");
        assertTrue(stored.isEmpty(), "a refused booking stores nothing");
        assertTrue(parse(consulted.scheduleFollowup(SOON, "again", "agent")).get("booked").asBoolean());
        assertEquals(1, stored.size());
        assertEquals("new", stored.get(0).getConversationStrategy());
        assertNull(stored.get(0).getPersistentConversationId());
    }

    @Test
    void aDelegateThatStaysOpenBooksIntoItsOwnConversation_alsoAsTheConsultIdentity() throws Exception {
        var delegate = new FollowUpTools(new FollowUpTools.Booker("agent-1", "email-consult:int1:0123abcd", "conv-1", false, List.of()), null, store,
                CLOCK);

        assertTrue(parse(delegate.scheduleFollowup(SOON, "again", null)).get("booked").asBoolean());
        assertEquals("persistent", stored.get(0).getConversationStrategy());
        assertEquals("conv-1", stored.get(0).getPersistentConversationId());
    }

    @Test
    void theHorizonIsEnforcedAndNeverBeyondNinetyDays() throws Exception {
        assertTrue(parse(tools().scheduleFollowup("2026-12-04T12:00:00Z", "m", null)).get("booked").asBoolean(), "30 days is the default limit");
        assertFalse(parse(tools().scheduleFollowup("2026-12-04T12:00:01Z", "m", null)).get("booked").asBoolean());
        var limits = new AgentOpsConfig.FollowUp();
        limits.setMaxHorizonDays(AgentOpsConfig.MAX_HORIZON_DAYS);
        assertTrue(parse(tools(limits, false).scheduleFollowup("2027-02-02T12:00:00Z", "m", null)).get("booked").asBoolean(), "exactly 90 days");
        assertFalse(parse(tools(limits, false).scheduleFollowup("2027-02-02T12:00:01Z", "m", null)).get("booked").asBoolean());
    }

    @Test
    void aTimeInThePastOrWithinAMinuteIsRefused() throws Exception {
        assertFalse(parse(tools().scheduleFollowup("2026-11-04T11:00:00Z", "m", null)).get("booked").asBoolean());
        assertFalse(parse(tools().scheduleFollowup("2026-11-04T12:00:30Z", "m", null)).get("booked").asBoolean());
        assertTrue(parse(tools().scheduleFollowup("2026-11-04T12:01:00Z", "m", null)).get("booked").asBoolean());
    }

    @Test
    void anUnparseableTimeOrABlankOrOverlongMessageBooksNothing() throws Exception {
        assertFalse(parse(tools().scheduleFollowup("next tuesday", "m", null)).get("booked").asBoolean());
        assertFalse(parse(tools().scheduleFollowup(null, "m", null)).get("booked").asBoolean());
        assertFalse(parse(tools().scheduleFollowup(SOON, "  ", null)).get("booked").asBoolean());
        assertFalse(parse(tools().scheduleFollowup(SOON, "x".repeat(FollowUpTools.MAX_MESSAGE_CHARS + 1), null)).get("booked").asBoolean());
        assertFalse(parse(tools().scheduleFollowup(SOON, "m", "somewhere")).get("booked").asBoolean());
        verify(store, never()).createSchedule(any());
    }

    @Test
    void anOffsetTimeIsAccepted() throws Exception {
        assertTrue(parse(tools().scheduleFollowup("2026-11-10T10:00:00+01:00", "m", null)).get("booked").asBoolean());
        assertEquals(Instant.parse(SOON), stored.get(0).getNextFire());
    }

    @Test
    void oneTurnBooksAtMostMaxPerTurn() throws Exception {
        var tools = tools();
        assertTrue(parse(tools.scheduleFollowup(SOON, "one", null)).get("booked").asBoolean());
        assertTrue(parse(tools.scheduleFollowup(SOON, "two", null)).get("booked").asBoolean());
        JsonNode third = parse(tools.scheduleFollowup(SOON, "three", null));
        assertFalse(third.get("booked").asBoolean());
        assertEquals(2, stored.size());
    }

    @Test
    void aRefusedCallDoesNotUseUpTheTurnsQuota() throws Exception {
        var tools = tools();
        assertFalse(parse(tools.scheduleFollowup("next tuesday", "m", null)).get("booked").asBoolean());
        assertFalse(parse(tools.scheduleFollowup("2026-11-04T12:00:30Z", "m", null)).get("booked").asBoolean());
        doThrow(new IllegalStateException("db")).doAnswer(inv -> {
            ScheduleConfiguration schedule = inv.getArgument(0);
            schedule.setId("sched-" + (stored.size() + 1));
            stored.add(schedule);
            return schedule.getId();
        }).when(store).createSchedule(any());
        assertFalse(parse(tools.scheduleFollowup(SOON, "m", null)).get("booked").asBoolean(), "store failure");

        assertTrue(parse(tools.scheduleFollowup(SOON, "one", null)).get("booked").asBoolean());
        assertTrue(parse(tools.scheduleFollowup(SOON, "two", null)).get("booked").asBoolean());
        assertFalse(parse(tools.scheduleFollowup(SOON, "three", null)).get("booked").asBoolean());
        assertEquals(2, stored.size());
    }

    @Test
    void aCheckBackPastTheFirstPageOfSchedulesStillCounts() throws Exception {
        List<ScheduleConfiguration> firstPage = new ArrayList<>();
        for (int i = 0; i < FollowUpTools.SCAN_LIMIT; i++) {
            ScheduleConfiguration other = new ScheduleConfiguration();
            other.setId("other-" + i);
            other.setAgentId("agent-1");
            firstPage.add(other);
        }
        ScheduleConfiguration mine = new ScheduleConfiguration();
        mine.setId("late");
        mine.setEnabled(true);
        mine.setNextFire(Instant.parse(SOON));
        mine.setCreatedBy("alice");
        mine.setMetadata(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE, FollowUpTools.METADATA_BOOKED_BY, "agent-1"));
        when(store.readSchedulesByAgentId(anyString(), anyInt(), anyInt(), anyBoolean()))
                .thenAnswer(inv -> (int) inv.getArgument(2) == 0 ? firstPage : List.of(mine));

        assertEquals(1, parse(tools().listFollowups()).get("followups").size());
        assertTrue(parse(tools().cancelFollowup("late")).get("cancelled").asBoolean());
    }

    @Test
    void anAgentMayHaveOnlyMaxPendingWaiting() throws Exception {
        var limits = new AgentOpsConfig.FollowUp();
        limits.setMaxPending(2);
        for (int i = 0; i < 2; i++) {
            assertTrue(parse(tools(limits, false).scheduleFollowup(SOON, "m" + i, null)).get("booked").asBoolean());
        }
        JsonNode third = parse(tools(limits, false).scheduleFollowup(SOON, "m3", null));
        assertFalse(third.get("booked").asBoolean());
        assertTrue(third.get("message").asText().contains("2 check-backs waiting"), third.toString());
        assertEquals(2, stored.size());
    }

    @Test
    void aFiredOrDisabledCheckBackNoLongerCountsAgainstTheCap() throws Exception {
        var limits = new AgentOpsConfig.FollowUp();
        limits.setMaxPending(1);
        tools(limits, false).scheduleFollowup(SOON, "first", null);
        stored.get(0).setNextFire(null);

        assertTrue(parse(tools(limits, false).scheduleFollowup(SOON, "second", null)).get("booked").asBoolean());
    }

    @Test
    void listShowsOnlyThisAgentsOwnCheckBacks() throws Exception {
        tools().scheduleFollowup(SOON, "mine", null);
        ScheduleConfiguration foreign = new ScheduleConfiguration();
        foreign.setId("foreign");
        foreign.setAgentId("agent-1");
        foreign.setNextFire(Instant.parse(SOON));
        foreign.setCreatedBy("alice");
        foreign.setMetadata(Map.of("dreamType", "dream_consolidation"));
        stored.add(foreign);

        JsonNode out = parse(tools().listFollowups());

        assertEquals(1, out.get("followups").size());
        assertEquals("mine", out.get("followups").get(0).get("message").asText());
    }

    @Test
    void anotherUsersCheckBackIsNeitherListedNorCancellable() throws Exception {
        tools().scheduleFollowup(SOON, "alices", null);
        var bob = new FollowUpTools(new FollowUpTools.Booker("agent-1", "bob", "conv-9", false, List.of()), null, store, CLOCK);

        assertEquals(0, parse(bob.listFollowups()).get("followups").size());
        assertFalse(parse(bob.cancelFollowup("sched-1")).has("cancelled"));
        verify(store, never()).deleteSchedule(anyString());
    }

    @Test
    void whileOthersReadTheDiscussion_onlyThisConversationsCheckBacksAreListedAndCancelled() throws Exception {
        var privately = new FollowUpTools(new FollowUpTools.Booker("agent-1", "alice", "private-conv", false, List.of()), null, store, CLOCK);
        privately.scheduleFollowup(SOON, "ask about the salary", null);
        privately.scheduleFollowup(SOON, "private too", "agent");
        // Booked while the discussion was still the starter's alone.
        tools(null, true).scheduleFollowup(SOON, "check the vote", "agent");
        var shared = tools(null, true).refuseBookingWhen(() -> true);

        JsonNode listed = parse(shared.listFollowups());

        assertEquals(1, listed.get("followups").size(), listed.toString());
        assertEquals("check the vote", listed.get("followups").get(0).get("message").asText());
        assertTrue(listed.get("note").asText().contains("not shown here"), listed.toString());
        assertEquals(parse(shared.cancelFollowup("no-such-id")), parse(shared.cancelFollowup("sched-1")), "answers like an unknown id");
        assertFalse(parse(shared.cancelFollowup("sched-2")).has("cancelled"));
        verify(store, never()).deleteSchedule(anyString());
        assertTrue(parse(shared.cancelFollowup("sched-3")).get("cancelled").asBoolean());
    }

    @Test
    void whileOthersReadTheDiscussion_theNoteIsThereWithNothingLeftOut() throws Exception {
        var shared = tools(null, true).refuseBookingWhen(() -> true);

        assertTrue(parse(shared.listFollowups()).has("note"), "its presence must not say whether something was left out");
    }

    @Test
    void inTheUsersOwnConversation_everyCheckBackIsListedAndCancellable() throws Exception {
        tools(null, true).scheduleFollowup(SOON, "booked elsewhere", "agent");
        var own = new FollowUpTools(new FollowUpTools.Booker("agent-1", "alice", "conv-2", false, List.of()), null, store, CLOCK)
                .refuseBookingWhen(() -> false);

        JsonNode listed = parse(own.listFollowups());

        assertEquals(1, listed.get("followups").size());
        assertFalse(listed.has("note"));
        assertTrue(parse(own.cancelFollowup("sched-1")).get("cancelled").asBoolean());
    }

    /** One booked before the booking conversation was kept. */
    @Test
    void whileOthersReadTheDiscussion_aCheckBackOfUnknownOriginIsLeftOut() throws Exception {
        tools(null, true).scheduleFollowup(SOON, "older", "agent");
        stored.get(0).getMetadata().remove(FollowUpTools.METADATA_BOOKED_IN);

        assertEquals(0, parse(tools(null, true).refuseBookingWhen(() -> true).listFollowups()).get("followups").size());
    }

    @Test
    void theBookingConversationIsNeverTakenFromARequest() {
        ScheduleConfiguration plain = new ScheduleConfiguration();
        plain.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_BOOKED_IN, "conv-1")));
        FollowUpTools.stripCheckBackMarkers(plain);
        assertFalse(plain.getMetadata().containsKey(FollowUpTools.METADATA_BOOKED_IN));

        ScheduleConfiguration older = new ScheduleConfiguration();
        older.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE)));
        ScheduleConfiguration body = new ScheduleConfiguration();
        body.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_BOOKED_IN, "conv-1")));
        FollowUpTools.carryCheckBackMarkers(older, body);
        assertFalse(body.getMetadata().containsKey(FollowUpTools.METADATA_BOOKED_IN));

        older.getMetadata().put(FollowUpTools.METADATA_BOOKED_IN, "private-conv");
        FollowUpTools.carryCheckBackMarkers(older, body);
        assertEquals("private-conv", body.getMetadata().get(FollowUpTools.METADATA_BOOKED_IN));
    }

    @Test
    void cancelDeletesOnlyTheNamedOwnCheckBack() throws Exception {
        tools().scheduleFollowup(SOON, "mine", null);

        assertTrue(parse(tools().cancelFollowup("sched-1")).get("cancelled").asBoolean());

        ArgumentCaptor<String> id = ArgumentCaptor.forClass(String.class);
        verify(store).deleteSchedule(id.capture());
        assertEquals("sched-1", id.getValue());
        assertFalse(parse(tools().cancelFollowup("not-mine")).has("cancelled"));
        assertFalse(parse(tools().cancelFollowup(" ")).has("cancelled"));
    }

    @Test
    void aStoreFailureBooksNothingAndSaysSo() throws Exception {
        doThrow(new IllegalStateException("db")).when(store).createSchedule(any());
        JsonNode out = parse(tools().scheduleFollowup(SOON, "m", null));
        assertFalse(out.get("booked").asBoolean());
    }
}
