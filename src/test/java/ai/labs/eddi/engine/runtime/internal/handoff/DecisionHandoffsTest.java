/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal.handoff;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.OptionsSource;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TiePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.VoteConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.VoteMethod;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionRecord;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptPolicy;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptRule;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.DecisionRule;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.GroupHandoffConfig;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.IntakeMode;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.internal.groups.VoteTallyEngine;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.TeamHandoffEvent;
import ai.labs.eddi.engine.security.TurnOrigin;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DecisionHandoffsTest {

    static final String TARGET = "target-group";

    HandoffFakes.WorkspaceStore workspaces;
    DecisionHandoffs decisionHandoffs;
    AgentGroupConfiguration sourceConfig;
    AgentGroupConfiguration targetConfig;
    List<TeamHandoffEvent> events;
    GroupDiscussionEventListener listener;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        workspaces = new HandoffFakes.WorkspaceStore();
        var groupStore = mock(IAgentGroupStore.class);
        targetConfig = new AgentGroupConfiguration();
        acceptFromSource(IntakeMode.AUTO, null);
        when(groupStore.getCurrentResourceId(TARGET)).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return TARGET;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        });
        when(groupStore.read(any(), any())).thenReturn(targetConfig);
        Instance<HandoffAdmission> admissions = mock(Instance.class);
        when(admissions.isUnsatisfied()).thenReturn(true);
        var service = new TeamHandoffService(workspaces, groupStore, new HandoffFakes.QuotaStore(), mock(AuditLedgerService.class),
                new SimpleMeterRegistry(),
                admissions, 3, Duration.ofDays(30), Clock.systemUTC());
        decisionHandoffs = new DecisionHandoffs(service);
        events = new ArrayList<>();
        listener = new GroupDiscussionEventListener() {
            @Override
            public void onTeamHandoff(TeamHandoffEvent event) {
                events.add(event);
            }
        };
        sourceConfig = configWith(
                new DecisionRule("desk", List.of("VOTE"), true, "Research account: {decision.winner}", "{decision.outcome}", 7, null));
    }

    void acceptFromSource(IntakeMode mode, Integer maxPerDay) {
        targetConfig.setHandoffConfig(new GroupHandoffConfig(null, null, 0, 0, 0, null,
                new AcceptPolicy(List.of(new AcceptRule("group:source-group", mode, maxPerDay)), 0, 0)));
    }

    AgentGroupConfiguration configWith(DecisionRule... rules) {
        var config = new AgentGroupConfiguration();
        config.setHandoffConfig(new GroupHandoffConfig(List.of(new HandoffTarget("desk", TARGET, null, 3)), null, 0, 0, 0, List.of(rules), null));
        return config;
    }

    GroupConversation discussion(DecisionRecord decision) {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("source-group");
        gc.setUserId("user-1");
        gc.setDecision(decision);
        return gc;
    }

    static DecisionRecord vote(String winner, String outcome) {
        return new DecisionRecord(DecisionType.VOTE, outcome, winner, Map.of(), List.of(), "PLURALITY", "Vote", null);
    }

    int backlogSize() throws Exception {
        return workspaces.readOrCreate(TARGET).getBacklog().size();
    }

    @Test
    void aMatchingVoteFilesATaskWithTheRenderedTemplates() throws Exception {
        decisionHandoffs.afterCompleted(discussion(vote("ACME", "ACME won 5 to 2")), sourceConfig, listener);
        var ws = workspaces.readOrCreate(TARGET);
        var task = ws.getBacklog().getTasks().get(0);
        assertEquals("Research account: ACME", task.subject());
        assertEquals("ACME won 5 to 2", task.description());
        assertEquals(7, task.priority());
        var origin = ws.getHandoffs().originOf(task.id());
        assertEquals("DECISION", origin.trigger().name());
        assertEquals("VOTE@Vote", origin.decisionRef());
        assertEquals(1, events.size());
        assertEquals("FILED", events.get(0).outcome());
        assertEquals("DECISION", events.get(0).trigger());
    }

    @Test
    void aTaintedDiscussionsDecisionFilesATaintedTask() throws Exception {
        var gc = discussion(vote("ACME", "ACME won"));
        gc.setOrigin(TurnOrigin.EMAIL);
        decisionHandoffs.afterCompleted(gc, sourceConfig, listener);
        var ws = workspaces.readOrCreate(TARGET);
        var task = ws.getBacklog().getTasks().get(0);
        assertEquals(TurnOrigin.EMAIL, task.origin());
        assertEquals(TurnOrigin.EMAIL, ws.getHandoffs().originOf(task.id()).turnOrigin());
    }

    @Test
    void theRulePriorityDefaultsToTheTargets() throws Exception {
        sourceConfig = configWith(new DecisionRule("desk", List.of("VOTE"), true, "s {decision.winner}", null, null, null));
        decisionHandoffs.afterCompleted(discussion(vote("X", "o")), sourceConfig, listener);
        assertEquals(3, workspaces.readOrCreate(TARGET).getBacklog().getTasks().get(0).priority());
    }

    @Test
    void aDecisionTypeThatIsNotListedFilesNothing() throws Exception {
        var verdict = new DecisionRecord(DecisionType.VERDICT, "o", "w", Map.of(), List.of(), "m", "p", null);
        decisionHandoffs.afterCompleted(discussion(verdict), sourceConfig, listener);
        assertEquals(0, backlogSize());
        assertTrue(events.isEmpty());
    }

    @Test
    void requireWinnerSkipsATie() throws Exception {
        decisionHandoffs.afterCompleted(discussion(vote(null, "tie")), sourceConfig, listener);
        decisionHandoffs.afterCompleted(discussion(vote("  ", "tie")), sourceConfig, listener);
        assertEquals(0, backlogSize());
        var lenient = configWith(new DecisionRule("desk", List.of("VOTE"), false, "Tie: {decision.outcome}", null, null, null));
        decisionHandoffs.afterCompleted(discussion(vote(null, "tie")), lenient, listener);
        assertEquals(1, backlogSize());
    }

    @Test
    void noDecisionOrNoRulesIsANoOp() throws Exception {
        decisionHandoffs.afterCompleted(discussion(null), sourceConfig, listener);
        decisionHandoffs.afterCompleted(discussion(vote("W", "o")), new AgentGroupConfiguration(), listener);
        decisionHandoffs.afterCompleted(discussion(vote("W", "o")), null, listener);
        decisionHandoffs.afterCompleted(null, sourceConfig, listener);
        assertEquals(0, backlogSize());
    }

    @Test
    void completingTwiceFilesOnce() throws Exception {
        var gc = discussion(vote("ACME", "o"));
        decisionHandoffs.afterCompleted(gc, sourceConfig, listener);
        decisionHandoffs.afterCompleted(gc, sourceConfig, listener);
        assertEquals(1, backlogSize());
        assertEquals("DUPLICATE", events.get(1).outcome());
    }

    @Test
    void aNewRoundIsANewDecision() throws Exception {
        var gc = discussion(vote("ACME", "o"));
        decisionHandoffs.afterCompleted(gc, sourceConfig, listener);
        gc.setRound(2);
        gc.setDecision(vote("Globex", "o2"));
        decisionHandoffs.afterCompleted(gc, sourceConfig, listener);
        assertEquals(2, backlogSize());
    }

    @Test
    void decisionDataIsSubstitutedAsDataAndNeverReEvaluated() throws Exception {
        String hostile = "{decision.outcome} {#include foo} {config:secret} {inject:x}";
        decisionHandoffs.afterCompleted(discussion(vote(hostile, "OUTCOME-TEXT")), sourceConfig, listener);
        var task = workspaces.readOrCreate(TARGET).getBacklog().getTasks().get(0);
        assertEquals("Research account: " + hostile, task.subject(),
                "the winner's own braces must come through literally, not be expanded a second time");
    }

    @Test
    void overlongValuesAreBoundedNotRefusedOutright() throws Exception {
        decisionHandoffs.afterCompleted(discussion(vote("W", "x".repeat(10_000))), sourceConfig, listener);
        var task = workspaces.readOrCreate(TARGET).getBacklog().getTasks().get(0);
        assertTrue(task.description().length() <= DecisionHandoffs.MAX_SUBSTITUTED_CHARS);
    }

    @Test
    void aTargetTheTeamDoesNotAcceptIsRecordedAsRefusedNotThrown() throws Exception {
        var stranger = new AgentGroupConfiguration();
        stranger.setHandoffConfig(new GroupHandoffConfig(List.of(new HandoffTarget("desk", TARGET, null, null)), null, 0, 0, 0,
                List.of(new DecisionRule("desk", List.of("VOTE"), true, "s", null, null, null)), null));
        var gc = discussion(vote("W", "o"));
        gc.setGroupId("not-listed-group");
        decisionHandoffs.afterCompleted(gc, stranger, listener);
        assertEquals(0, backlogSize());
        assertEquals("NOT_ACCEPTED", events.get(0).outcome());
        assertEquals(1, gc.getHandoffState().getFiled().size());
    }

    @Test
    void theDiscussionsLineageContinuesTheChain() throws Exception {
        var gc = discussion(vote("W", "o"));
        var state = gc.handoffStateOrCreate();
        state.setHop(1);
        state.setLineage(List.of("agent:first"));
        decisionHandoffs.afterCompleted(gc, sourceConfig, listener);
        var ws = workspaces.readOrCreate(TARGET);
        var origin = ws.getHandoffs().getOrigins().values().iterator().next();
        assertEquals(2, origin.hop());
        assertEquals(List.of("agent:first", "group:source-group"), origin.lineage());
    }

    @Test
    void aListenerThatThrowsDoesNotBreakCompletion() {
        var angry = new GroupDiscussionEventListener() {
            @Override
            public void onTeamHandoff(TeamHandoffEvent event) {
                throw new IllegalStateException("client went away");
            }
        };
        assertDoesNotThrow(() -> decisionHandoffs.afterCompleted(discussion(vote("W", "o")), sourceConfig, angry));
    }

    @Test
    void renderOnlyKnowsTheDecisionPlaceholders() {
        var d = vote("W", "O");
        assertEquals("W / O / VOTE / PLURALITY / Vote",
                DecisionHandoffs.render("{decision.winner} / {decision.outcome} / {decision.type} / {decision.method} / {decision.phase}", d));
        assertEquals("{decision.secret} {other.winner}", DecisionHandoffs.render("{decision.secret} {other.winner}", d));
        assertEquals("", DecisionHandoffs.render(null, d));
    }

    // ------------------------------------------------------------ ranked (topN)

    static final List<String> ACCOUNTS = List.of("Acme", "Globex", "Initech", "Umbrella", "Hooli", "Stark");

    static TranscriptEntry approval(String agentId, String... options) {
        String votes = String.join("\", \"", options);
        return new TranscriptEntry(agentId, agentId, "{\"votes\": [\"" + votes + "\"]}", 0, "Vote", TranscriptEntryType.VOTE, Instant.now(), null,
                null);
    }

    /**
     * The real producer's record: an APPROVAL vote over six accounts with totals
     * Acme 4, Globex 3, Initech 2, Hooli 1, Umbrella 1, Stark 0.
     */
    static DecisionRecord realVote() {
        var config = new VoteConfig(VoteMethod.APPROVAL, OptionsSource.EXPLICIT, ACCOUNTS, 0.5, Map.of(), false, TiePolicy.NO_DECISION);
        var ballots = List.of(approval("a1", "Acme", "Globex", "Initech"), approval("a2", "Acme", "Globex", "Hooli"),
                approval("a3", "Acme", "Initech", "Umbrella"), approval("a4", "Globex", "Acme"));
        DecisionRecord decision = VoteTallyEngine.tally(ballots, 4, ACCOUNTS, config, "Vote").decision();
        assertEquals(DecisionType.VOTE, decision.type(), "fixture: the tally must produce a winner");
        assertEquals("Acme", decision.winner());
        return decision;
    }

    DecisionRule ranked(Integer topN) {
        return new DecisionRule("desk", List.of("VOTE"), true, "#{decision.rank} Research {decision.candidate}",
                "{decision.candidate} got {decision.votes} votes; the vote was won by {decision.winner}", null, topN);
    }

    List<String> subjects() throws Exception {
        return workspaces.readOrCreate(TARGET).getBacklog().getTasks().stream().map(TaskItem::subject).toList();
    }

    @Test
    void withoutTopNARichTallyStillFilesOneTaskUnderTheOriginalKey() throws Exception {
        var gc = discussion(realVote());
        gc.setRound(3);
        decisionHandoffs.afterCompleted(gc, sourceConfig, listener);
        var ws = workspaces.readOrCreate(TARGET);
        assertEquals(1, ws.getBacklog().size());
        assertEquals("Research account: Acme", ws.getBacklog().getTasks().get(0).subject());
        assertEquals("decision:gc-1:3:0", ws.getHandoffs().getOrigins().values().iterator().next().dedupeKey(),
                "the absent-field path keeps today's exact dedupe key");
    }

    @Test
    void topNFilesTheRankedCandidatesInRankOrder() throws Exception {
        decisionHandoffs.afterCompleted(discussion(realVote()), configWith(ranked(5)), listener);
        assertEquals(List.of("#1 Research Acme", "#2 Research Globex", "#3 Research Initech", "#4 Research Hooli", "#5 Research Umbrella"),
                subjects(), "by weighted total; the Hooli/Umbrella tie is broken by option text");
        var first = workspaces.readOrCreate(TARGET).getBacklog().getTasks().get(0);
        assertEquals("Acme got 4 votes; the vote was won by Acme", first.description());
        assertEquals(5, events.size());
        assertTrue(events.stream().allMatch(e -> "FILED".equals(e.outcome()) && "DECISION".equals(e.trigger())));
    }

    @Test
    void topNSmallerThanTheCandidatesFilesOnlyTheTop() throws Exception {
        decisionHandoffs.afterCompleted(discussion(realVote()), configWith(ranked(2)), listener);
        assertEquals(List.of("#1 Research Acme", "#2 Research Globex"), subjects());
    }

    @Test
    void fewerVotedOptionsThanTopNFilesWhatExistsAndNeverAnUnvotedOption() throws Exception {
        decisionHandoffs.afterCompleted(discussion(realVote()), configWith(ranked(10)), listener);
        List<String> filed = subjects();
        assertEquals(5, filed.size());
        assertTrue(filed.stream().noneMatch(s -> s.contains("Stark")), "Stark received no vote and must not be handed off: " + filed);
    }

    @Test
    void aTieBrokenWinnerIsRankOneEvenWhenItDoesNotSortFirst() throws Exception {
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("Alpha", 2.0);
        totals.put("Zeta", 2.0);
        totals.put("Beta", 1.0);
        totals.put("Gamma", 2.0);
        var decision = new DecisionRecord(DecisionType.VOTE, "\"Zeta\" chosen by the moderator (tie break).", "Zeta", Map.of("totals", totals),
                List.of(), VoteTallyEngine.METHOD_TIEBREAK, "Vote", null);
        decisionHandoffs.afterCompleted(discussion(decision), configWith(ranked(3)), listener);
        assertEquals(List.of("#1 Research Zeta", "#2 Research Alpha", "#3 Research Gamma"), subjects(),
                "the tie-break's choice first, then the remaining tied options by text, regardless of the tally map's order");
    }

    @Test
    void theRankingDoesNotDependOnTheTallyMapsOrderOrNumberType() {
        Map<String, Object> reordered = new LinkedHashMap<>();
        reordered.put("Umbrella", 1);
        reordered.put("Stark", 0);
        reordered.put("Hooli", 1L);
        reordered.put("Initech", 2);
        reordered.put("Globex", 3.0f);
        reordered.put("Acme", 4);
        reordered.put("Broken", "lots");
        var decision = new DecisionRecord(DecisionType.VOTE, "o", "Acme", Map.of("totals", reordered), List.of(), "approval", "Vote", null);
        assertEquals(DecisionHandoffs.rankedCandidates(realVote(), 10), DecisionHandoffs.rankedCandidates(decision, 10));
    }

    @Test
    void theRankingSurvivesTheProductionSerializerRoundTripOfTheDiscussion() throws Exception {
        var json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        DecisionRecord original = realVote();
        DecisionRecord reloaded = json.deserialize(json.serialize(discussion(original)), GroupConversation.class).getDecision();
        assertEquals(DecisionHandoffs.rankedCandidates(original, 5), DecisionHandoffs.rankedCandidates(reloaded, 5));
        assertEquals("Hooli", DecisionHandoffs.rankedCandidates(reloaded, 5).get(3).name());
    }

    @Test
    void reprocessingARankedCompletionFilesEachCandidateOnce() throws Exception {
        var gc = discussion(realVote());
        gc.setRound(3);
        var config = configWith(ranked(3));
        decisionHandoffs.afterCompleted(gc, config, listener);
        decisionHandoffs.afterCompleted(gc, config, listener);
        assertEquals(3, backlogSize());
        assertEquals(List.of("DUPLICATE", "DUPLICATE", "DUPLICATE"), events.subList(3, 6).stream().map(TeamHandoffEvent::outcome).toList());
        var keys = workspaces.readOrCreate(TARGET).getHandoffs().getOrigins().values().stream().map(o -> o.dedupeKey()).toList();
        assertEquals(3, keys.stream().distinct().count(), "one key per candidate: " + keys);
        assertTrue(keys.stream().allMatch(k -> k.startsWith("decision:gc-1:3:0:")), keys.toString());
    }

    @Test
    void aCandidateWhoseRankShiftedIsStillADuplicate() throws Exception {
        var gc = discussion(realVote());
        decisionHandoffs.afterCompleted(gc, configWith(ranked(1)), listener);
        // The same decision re-read with Acme no longer first in the ranking would
        // still carry Acme as a candidate; its key does not include the rank.
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("Globex", 9);
        totals.put("Acme", 4);
        gc.setDecision(new DecisionRecord(DecisionType.VOTE, "o", "Globex", Map.of("totals", totals), List.of(), "approval", "Vote", null));
        decisionHandoffs.afterCompleted(gc, configWith(ranked(2)), listener);
        assertEquals(List.of("#1 Research Acme", "#1 Research Globex"), subjects());
        assertEquals("DUPLICATE", events.get(2).outcome());
    }

    @Test
    void theReceivingTeamsDayCapAppliesPerTaskAndStopsTheRule() throws Exception {
        acceptFromSource(IntakeMode.AUTO, 2);
        decisionHandoffs.afterCompleted(discussion(realVote()), configWith(ranked(5)), listener);
        assertEquals(List.of("#1 Research Acme", "#2 Research Globex"), subjects(), "the top ranks get the slots");
        assertEquals(List.of("FILED", "FILED", "DAY_CAPPED"), events.stream().map(TeamHandoffEvent::outcome).toList(),
                "the first day-capped candidate is recorded, and the ones after it are not attempted");
    }

    @Test
    void reviewIntakeQueuesEachCandidateForReview() throws Exception {
        acceptFromSource(IntakeMode.REVIEW, null);
        decisionHandoffs.afterCompleted(discussion(realVote()), configWith(ranked(3)), listener);
        assertEquals(0, backlogSize(), "REVIEW never lands on the backlog directly");
        assertEquals(List.of("QUEUED_FOR_REVIEW", "QUEUED_FOR_REVIEW", "QUEUED_FOR_REVIEW"),
                events.stream().map(TeamHandoffEvent::outcome).toList());
    }

    @Test
    void aNonVoteDecisionUnderARankedRuleFilesItsWinnerAlone() throws Exception {
        var rule = new DecisionRule("desk", List.of("VOTE", "VERDICT"), true, "#{decision.rank} {decision.candidate} [{decision.votes}]", null,
                null, 5);
        var verdict = new DecisionRecord(DecisionType.VERDICT, "o", "Pro", Map.of("Pro", 8, "Con", 6), List.of(), "debate-judgment", "J", null);
        var gc = discussion(verdict);
        decisionHandoffs.afterCompleted(gc, configWith(rule), listener);
        assertEquals(List.of("#1 Pro []"), subjects());
        assertEquals("decision:gc-1:" + gc.getRound() + ":0",
                workspaces.readOrCreate(TARGET).getHandoffs().getOrigins().values().iterator().next().dedupeKey(),
                "a non-VOTE decision files under the same key it would without topN");
    }

    @Test
    void aWinnerlessNonVoteDecisionUnderARankedRuleStillFilesItsOneTask() throws Exception {
        var rule = new DecisionRule("desk", List.of("VOTE", "AGREEMENT"), false, "Agreed: {decision.outcome}", null, null,
                5);
        var agreement = new DecisionRecord(DecisionType.AGREEMENT, "split the territory", null, null, List.of(), "negotiation", "N", null);
        decisionHandoffs.afterCompleted(discussion(agreement), configWith(rule), listener);
        assertEquals(List.of("Agreed: split the territory"), subjects(), "exactly what the rule files without topN");
    }

    @Test
    void aTieForFirstPlaceUnderNoDecisionFilesNothing() throws Exception {
        var config = new VoteConfig(VoteMethod.APPROVAL, OptionsSource.EXPLICIT, ACCOUNTS, 0.5, Map.of(), false, TiePolicy.NO_DECISION);
        var ballots = List.of(approval("a1", "Acme", "Globex", "Initech"), approval("a2", "Acme", "Globex"), approval("a3", "Hooli"));
        DecisionRecord tie = VoteTallyEngine.tally(ballots, 3, ACCOUNTS, config, "Vote").decision();
        assertEquals(DecisionType.NONE, tie.type(), "fixture: Acme and Globex tie for first");
        decisionHandoffs.afterCompleted(discussion(tie), configWith(ranked(5)), listener);
        assertEquals(0, backlogSize(), "a NONE decision matches no rule; a moderator or human tie-break makes it a VOTE");
        assertTrue(events.isEmpty());
    }

    @Test
    void aRankedCandidateIsSubstitutedAsData() throws Exception {
        String hostile = "{decision.winner} {#include foo}";
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("Acme", 3);
        totals.put(hostile, 2.5);
        var decision = new DecisionRecord(DecisionType.VOTE, "o", "Acme", Map.of("totals", totals), List.of(), "approval", "Vote", null);
        decisionHandoffs.afterCompleted(discussion(decision), configWith(ranked(2)), listener);
        assertEquals(List.of("#1 Research Acme", "#2 Research " + hostile), subjects());
        assertEquals(hostile + " got 2.50 votes; the vote was won by Acme",
                workspaces.readOrCreate(TARGET).getBacklog().getTasks().get(1).description());
    }

    @Test
    void anOutOfRangeTopNThatBypassedTheValidatorIsClampedAtRuntime() throws Exception {
        decisionHandoffs.afterCompleted(discussion(realVote()), configWith(ranked(0)), listener);
        assertEquals(List.of("#1 Research Acme"), subjects());
    }

    @Test
    void theNewPlaceholdersRenderTheWinnerWithoutTopN() {
        var d = new DecisionRecord(DecisionType.VOTE, "o", "Acme", Map.of("totals", Map.of("Acme", 4.0)), List.of(), "majority", "Vote", null);
        assertEquals("Acme #1 4", DecisionHandoffs.render("{decision.candidate} #{decision.rank} {decision.votes}", d));
        assertEquals("W #1 ", DecisionHandoffs.render("{decision.candidate} #{decision.rank} {decision.votes}", vote("W", "O")));
        assertEquals("2.75", DecisionHandoffs.formatVotes(2.75));
        assertEquals("3", DecisionHandoffs.formatVotes(3.0));
        assertEquals("", DecisionHandoffs.formatVotes(null));
    }
}
