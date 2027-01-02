/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.ServiceJudgeConfig;
import ai.labs.eddi.configs.groups.validation.ServiceJudgeVaultGrants;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.HumanMemberConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.OnHumanTimeout;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.OptionsSource;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TiePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.VoteConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.VoteMethod;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ArtifactConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupTaskConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.HumanTieBreakConfig;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link AgentGroupStore}'s save-time config checks (I3).
 * <p>
 * The preset case is the one that matters. A group saved as
 * {@code {"style":"DEBATE"}} stores no phases at all — the engine expands the
 * preset at discussion time — so a check that only reads {@code getPhases()} is
 * silent for exactly the configs that go on to hit the moderator-less fallback,
 * which is the substitution this warning exists to announce.
 *
 * @author tests
 */
class AgentGroupStoreTest {

    private AgentGroupConfiguration config(DiscussionStyle style, List<DiscussionPhase> phases, String moderator) {
        var c = new AgentGroupConfiguration();
        c.setName("G");
        c.setStyle(style);
        c.setPhases(phases);
        c.setModeratorAgentId(moderator);
        return c;
    }

    private DiscussionPhase phase(String name, String participants) {
        return new DiscussionPhase(name, PhaseType.SYNTHESIS, participants, TurnOrder.SEQUENTIAL,
                ContextScope.FULL, false, null, 1, false);
    }

    // ==================== B9 / B15 / W5 / W6 ====================

    @Test
    void groupMemberWithoutTypeIsAnAgent() {
        assertEquals(MemberType.AGENT, new GroupMember("a", "A", 1, null, null).memberType());
        assertEquals(MemberType.HUMAN, new GroupMember("h", "H", 1, null, MemberType.HUMAN).memberType());
    }

    @Test
    void memberWithoutAgentIdAndNegativeLimitsAreRejected() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember(null, "Nameless", 1, null), new GroupMember("a", "A", 2, null)));
        c.setMaxRounds(-1);
        c.setProtocol(new ProtocolConfig(30, null, -2, null, -5));
        var dynamic = new DynamicAgentConfig();
        dynamic.setMaxCreatedAgentsPerDiscussion(-3);
        c.setDynamicAgents(dynamic);

        String problems = String.join("; ", AgentGroupStore.memberAndLimitProblems(c));

        assertTrue(problems.contains("members[0] needs an agentId"), problems);
        assertTrue(problems.contains("maxRounds"), problems);
        assertTrue(problems.contains("protocol.maxRetries"), problems);
        assertTrue(problems.contains("protocol.maxTurns"), problems);
        assertTrue(problems.contains("dynamicAgents.maxCreatedAgentsPerDiscussion"), problems);
        assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateMembersAndLimits(c));
    }

    @Test
    void validRosterAndLimitsPass() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember("a", "A", 1, null), new GroupMember("h", "Human", 2, null, MemberType.HUMAN)));
        c.setProtocol(new ProtocolConfig(30, null, 0, null, 0));
        assertTrue(AgentGroupStore.memberAndLimitProblems(c).isEmpty());
    }

    @Test
    void allowedGroupTargets_tooManyOrBlank_isRejectedAtSaveTime_absentOrValidPasses() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        var dynamic = new DynamicAgentConfig();
        c.setDynamicAgents(dynamic);
        assertTrue(AgentGroupStore.memberAndLimitProblems(c).isEmpty());

        dynamic.setAllowedGroupTargets(List.of("0123456789abcdef01234567"));
        assertTrue(AgentGroupStore.memberAndLimitProblems(c).isEmpty());

        List<String> blank = new ArrayList<>();
        blank.add("0123456789abcdef01234567");
        blank.add(" ");
        dynamic.setAllowedGroupTargets(blank);
        assertTrue(String.join("; ", AgentGroupStore.memberAndLimitProblems(c)).contains("must not contain a blank group id"));

        List<String> many = new ArrayList<>();
        for (int i = 0; i <= DynamicAgentConfig.MAX_ALLOWED_GROUP_TARGETS; i++) {
            many.add("group-" + i);
        }
        dynamic.setAllowedGroupTargets(many);
        assertTrue(String.join("; ", AgentGroupStore.memberAndLimitProblems(c)).contains("allowedGroupTargets must hold at most"));
    }

    @Test
    void maxTurnsAboveTheCeiling_isRejectedAtSaveTime() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        c.setProtocol(new ProtocolConfig(30, null, 0, null, AgentGroupConfiguration.MAX_TURNS_LIMIT + 1));

        String problems = String.join("; ", AgentGroupStore.memberAndLimitProblems(c));

        assertTrue(problems.contains("protocol.maxTurns must be at most"), problems);
        c.setProtocol(new ProtocolConfig(30, null, 0, null, AgentGroupConfiguration.MAX_TURNS_LIMIT));
        assertTrue(AgentGroupStore.memberAndLimitProblems(c).isEmpty());
    }

    @Test
    void artifactCeilingAboveWhatTheQuotaCanCount_isRejectedAtSaveTime() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        c.setArtifactConfig(new AgentGroupConfiguration.ArtifactConfig(true, 20_000, List.of()));

        String problems = String.join("; ", AgentGroupStore.memberAndLimitProblems(c));

        assertTrue(problems.contains("artifactConfig.maxArtifactsPerDiscussion must be at most"), problems);
    }

    /**
     * Prompts name every speaker by display name, and a signature proves which
     * agent wrote an entry, not which seat it holds: two members under one name
     * could not be told apart, verified or not.
     */
    @Test
    void duplicateDisplayName_isRejectedAtSaveTime() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember("a", "Alice", 1, null), new GroupMember("b", "Bob", 2, null),
                new GroupMember("m", " alice ", 3, null), new GroupMember("n", null, 4, null), new GroupMember("o", null, 5, null)));

        var problems = AgentGroupStore.memberAndLimitProblems(c);

        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).startsWith("members[2] has the same displayName as members[0] ('alice')"), problems.get(0));
        assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateMembersAndLimits(c));
    }

    /**
     * A member that requires peer verification is shown an entry no agent wrote as
     * "User", "System" or "&lt;name&gt; (not an agent, unverified)". An agent
     * member under one of those names would let an entry under a non-agent speaker
     * id pass for its message. Other member types are shown with the suffix
     * themselves, so they may keep such a name.
     */
    @Test
    void agentDisplayNameANonAgentEntryIsShownUnder_isRejectedAtSaveTime() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember("a", " system ", 1, null), new GroupMember("d", "Bob (Not an agent, unverified)", 2, null),
                new GroupMember("e", "Systems", 3, null), new GroupMember("h", "User", 4, null, MemberType.HUMAN),
                new GroupMember("g", "Ops (not an agent, unverified)", 5, null, MemberType.GROUP)));
        var userAgent = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        userAgent.setMembers(List.of(new GroupMember("b", "USER", 1, null), new GroupMember("e", "Eve", 2, null)));

        var problems = AgentGroupStore.memberAndLimitProblems(c);

        assertEquals(List.of("members[0]", "members[1]"), problems.stream().map(p -> p.substring(0, p.indexOf(' '))).toList(), problems.toString());
        assertTrue(problems.get(0).contains("'system'"), problems.get(0));
        assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateMembersAndLimits(c));
        assertEquals(1, AgentGroupStore.memberAndLimitProblems(userAgent).size());
    }

    /**
     * The engine names a moderator that is not a member "Moderator" and signs the
     * facilitator's notes as "Facilitator". Another agent member under that name
     * would be a second verified voice under one name. A moderator or facilitator
     * that is itself a member keeps its own name, so the name is free then, and
     * only for a role the group actually has.
     */
    @Test
    void agentDisplayNameOfAnEngineRole_isRejectedWhenAnotherAgentHoldsTheRole() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setFacilitator(new AgentGroupConfiguration.FacilitatorConfig(true, "fac", null, null, 0, null));
        c.setMembers(List.of(new GroupMember("a", " moderator ", 1, null), new GroupMember("b", "FACILITATOR", 2, null),
                new GroupMember("h", "Moderator (human)", 3, null, MemberType.HUMAN), new GroupMember("c", "Facilitators", 4, null)));
        var roleHoldersAreMembers = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        roleHoldersAreMembers.setFacilitator(new AgentGroupConfiguration.FacilitatorConfig(true, "fac", null, null, 0, null));
        roleHoldersAreMembers.setMembers(List.of(new GroupMember("mod", "Moderator", 1, null), new GroupMember("fac", "Facilitator", 2, null)));
        var noSuchRoles = config(DiscussionStyle.ROUND_TABLE, null, null);
        noSuchRoles.setFacilitator(new AgentGroupConfiguration.FacilitatorConfig(false, "fac", null, null, 0, null));
        noSuchRoles.setMembers(List.of(new GroupMember("a", "Moderator", 1, null), new GroupMember("b", "Facilitator", 2, null)));

        var problems = AgentGroupStore.memberAndLimitProblems(c);

        assertEquals(List.of("members[0]", "members[1]"), problems.stream().map(p -> p.substring(0, p.indexOf(' '))).toList(), problems.toString());
        assertTrue(problems.get(0).contains("'moderator'") && problems.get(0).contains("moderator"), problems.get(0));
        assertTrue(problems.get(1).contains("facilitator"), problems.get(1));
        assertEquals(List.of(), AgentGroupStore.memberAndLimitProblems(roleHoldersAreMembers));
        assertEquals(List.of(), AgentGroupStore.memberAndLimitProblems(noSuchRoles));
    }

    /**
     * A blank moderatorAgentId is no moderator to the engine (resolveParticipants
     * falls back to the first member by speaking order, who speaks under its own
     * name), so no speaker is ever named "Moderator" and the name stays free.
     */
    @Test
    void agentDisplayNameModerator_isAllowedWhenTheModeratorIdIsBlank() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, " ");
        c.setMembers(List.of(new GroupMember("a", "Moderator", 1, null), new GroupMember("b", "Bob", 2, null)));

        assertEquals(List.of(), AgentGroupStore.memberAndLimitProblems(c));
    }

    @Test
    void duplicateMember_isRejectedAtSaveTime() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember("a", "Panelist 1", 1, null), new GroupMember("b", "B", 2, null),
                new GroupMember(" a ", "Panelist 2", 3, null)));

        String problems = String.join("; ", AgentGroupStore.memberAndLimitProblems(c));

        assertTrue(problems.contains("members[2] repeats members[0] ('a')"), problems);
        var e = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateMembersAndLimits(c));
        assertTrue(e.getMessage().contains("one seat"), e.getMessage());
    }

    @Test
    void sameIdOfDifferentMemberTypes_isStillADuplicate() {
        // The runtime keys member conversations, speakers and weights by agentId
        // alone, so an AGENT and a GROUP seat with one id would collide just the same.
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        c.setMembers(List.of(new GroupMember("x", "Agent", 1, null), new GroupMember("x", "Nested", 2, null, MemberType.GROUP)));
        assertTrue(String.join("; ", AgentGroupStore.memberAndLimitProblems(c)).contains("members[1] repeats members[0]"));

        var stored = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        stored.setMembers(new ArrayList<>(c.getMembers()));
        AgentGroupStore.dropDuplicateSeats("g1", stored);
        assertEquals(1, stored.getMembers().size());
    }

    @Test
    void legacyDebateWithOneAgentOnBothSides_namesTheSeatToFillBeforeItSaves() {
        // One agent seated as PRO and CON never had two sides. After the repeat is
        // dropped the save says exactly which role still needs an agent, and a second
        // agent in that seat makes it save.
        var debate = config(DiscussionStyle.DEBATE, null, "judge");
        debate.setMembers(new ArrayList<>(List.of(new GroupMember("a", "Pro", 1, "PRO"), new GroupMember("a", "Con", 2, "CON"))));

        AgentGroupStore.dropDuplicateSeats("g1", debate);

        String problems = String.join("; ", AgentGroupStore.memberAndLimitProblems(debate));
        assertTrue(problems.contains("role PRO and one with role CON"), problems);

        var repaired = new ArrayList<>(debate.getMembers());
        repaired.add(new GroupMember("b", "Con", 2, "CON"));
        debate.setMembers(repaired);
        assertTrue(AgentGroupStore.memberAndLimitProblems(debate).isEmpty());
    }

    @Test
    void storedDuplicate_loadsWithTheFirstSeatOnly() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "mod");
        var first = new GroupMember("a", "Panelist 1", 1, "PRO");
        var other = new GroupMember("b", "B", 2, null);
        var nameless = new GroupMember(null, "Human", 3, null, MemberType.HUMAN);
        c.setMembers(new ArrayList<>(List.of(first, other, new GroupMember("a", "Panelist 2", 4, "CON"), nameless)));

        AgentGroupStore.dropDuplicateSeats("g1", c);

        assertEquals(List.of(first, other, nameless), c.getMembers());
        // and the result now saves cleanly
        assertTrue(AgentGroupStore.memberAndLimitProblems(c).isEmpty());
    }

    @Test
    void presetStylesNeedTheRolesTheyAreBuiltOn() {
        var debate = config(DiscussionStyle.DEBATE, null, "judge");
        debate.setMembers(List.of(new GroupMember("a", "A", 1, "PRO"), new GroupMember("b", "B", 2, null)));
        assertEquals(1, AgentGroupStore.presetRoleProblems(debate).size());
        debate.setMembers(List.of(new GroupMember("a", "A", 1, "pro"), new GroupMember("b", "B", 2, "CON")));
        assertTrue(AgentGroupStore.presetRoleProblems(debate).isEmpty());

        var devil = config(DiscussionStyle.DEVIL_ADVOCATE, null, "mod");
        devil.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        assertEquals(1, AgentGroupStore.presetRoleProblems(devil).size());

        // Explicit phases route roles however they like.
        var custom = config(DiscussionStyle.DEBATE, List.of(phase("Wrap", "MODERATOR")), "judge");
        custom.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        assertTrue(AgentGroupStore.presetRoleProblems(custom).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void nestingCycleIsRejectedOnUpdate() {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        var store = spy(new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class)));

        // g1 → g2 → g1
        var child = config(DiscussionStyle.ROUND_TABLE, null, "m");
        child.setMembers(List.of(new GroupMember("g1", "Parent", 1, null, MemberType.GROUP)));
        doReturn(child).when(store).readChildConfig("g2");
        doReturn(null).when(store).readChildConfig("g1");
        var parent = config(DiscussionStyle.ROUND_TABLE, null, "m");
        parent.setMembers(List.of(new GroupMember("g2", "Child", 1, null, MemberType.GROUP)));

        var e = assertThrows(IllegalArgumentException.class, () -> store.rejectNestingCycle("g1", parent));
        assertTrue(e.getMessage().contains("g1"), e.getMessage());
        assertDoesNotThrow(() -> store.rejectNestingCycle("g3", parent));
    }

    @Test
    @SuppressWarnings("unchecked")
    void serviceJudgeVaultGrantProblemsRejectTheSave() {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        var store = new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class));
        var grants = mock(ServiceJudgeVaultGrants.class);
        store.serviceJudgeVaultGrants = grants;
        var service = new ServiceJudgeConfig("openai", "gpt-4o-mini", Map.of("apiKey", "${vault:k}"), null, null, null);
        var convergence = new AgentGroupConfiguration.ConvergenceConfig(true, 2, 0.8, "SERVICE", null, service);
        var c = config(DiscussionStyle.ROUND_TABLE, null, "m");
        c.setPhases(List.of(new AgentGroupConfiguration.DiscussionPhase("P", AgentGroupConfiguration.PhaseType.OPINION, "ALL",
                AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL, false, null, 1, false, convergence)));

        when(grants.problems(any(), any())).thenReturn(List.of());
        assertDoesNotThrow(() -> store.validateServiceJudgeGrants(c));

        when(grants.problems(eq("phases[0].convergence.service.parameters"), any())).thenReturn(List.of("x.apiKey needs a grant"));
        var e = assertThrows(IllegalArgumentException.class, () -> store.validateServiceJudgeGrants(c));
        assertTrue(e.getMessage().contains("x.apiKey needs a grant"), e.getMessage());
    }

    @Test
    void aPriceAboveTheRangeIsRefusedForEveryModelTheGroupPays() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "m");
        c.setContextWindow(new AgentGroupConfiguration.ContextWindowConfig(true, 3, true, "openai", "m", 1e12, 1.0));
        c.setStanceSummary(new AgentGroupConfiguration.StanceSummaryConfig(160, "openai", "m", 1.0, 1e308));
        c.setLessonConfig(new AgentGroupConfiguration.LessonConfig(null, null, null, new AgentGroupConfiguration.LessonConsolidationConfig(
                "openai", "m", Map.of(), null, Double.NaN, null, null, null, null, null)));
        var service = new ServiceJudgeConfig("openai", "m", Map.of(), 10_000.01, null, null);
        var convergence = new AgentGroupConfiguration.ConvergenceConfig(true, 2, 0.8, "SERVICE", null, service);
        c.setPhases(List.of(new AgentGroupConfiguration.DiscussionPhase("P", AgentGroupConfiguration.PhaseType.OPINION, "ALL",
                AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL, false, null, 1, false, convergence)));

        String message = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validatePrices(c)).getMessage();

        for (String field : List.of("contextWindow.inputPricePer1M", "stanceSummary.outputPricePer1M",
                "lessonConfig.consolidation.inputPricePer1M", "phases[0].convergence.service.inputPricePer1M")) {
            assertTrue(message.contains(field + " must be a number between 0 and 10000"), field + " missing in: " + message);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void lessonConsolidationVaultGrantProblemsRejectTheSave() {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        var store = new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class));
        var grants = mock(ServiceJudgeVaultGrants.class);
        store.serviceJudgeVaultGrants = grants;
        var c = config(DiscussionStyle.ROUND_TABLE, null, "m");
        c.setLessonConfig(new AgentGroupConfiguration.LessonConfig(null, null, null, new AgentGroupConfiguration.LessonConsolidationConfig(
                "openai", "gpt-4o-mini", Map.of("apiKey", "${vault:k}"), null, null, null, null, null, null, null)));

        when(grants.problems(any(), any())).thenReturn(List.of());
        assertDoesNotThrow(() -> store.validateServiceJudgeGrants(c));

        when(grants.problems(eq("lessonConfig.consolidation.parameters"), any())).thenReturn(List.of("y.apiKey needs a grant"));
        var e = assertThrows(IllegalArgumentException.class, () -> store.validateServiceJudgeGrants(c));
        assertTrue(e.getMessage().contains("y.apiKey needs a grant"), e.getMessage());
    }

    @Test
    void toolBackedFeaturesAreNamed() {
        var c = config(DiscussionStyle.ROUND_TABLE, null, "m");
        assertTrue(AgentGroupStore.builtInToolFeatures(c).isEmpty());
        c.setArtifactConfig(new ArtifactConfig(true, 5, List.of()));
        c.setTaskListConfig(new GroupTaskConfig(true, 5, 2));
        c.setDynamicAgents(new DynamicAgentConfig());
        assertEquals(List.of("shared artifacts", "agent task creation", "dynamic agents"), AgentGroupStore.builtInToolFeatures(c));
    }

    @Test
    void presetStyleWithoutModerator_warns() {
        // Every one of the six presets ends in a participants="MODERATOR" phase.
        for (DiscussionStyle style : DiscussionStyle.values()) {
            if (style == DiscussionStyle.CUSTOM) {
                continue;
            }
            assertFalse(AgentGroupStore.moderatorlessPhaseNames(config(style, null, null)).isEmpty(),
                    style + " expands to a MODERATOR phase and must be reported");
        }
    }

    @Test
    void presetStyleWithModerator_isSilent() {
        assertTrue(AgentGroupStore.moderatorlessPhaseNames(config(DiscussionStyle.DEBATE, null, "judge")).isEmpty());
    }

    @Test
    void blankModerator_countsAsAbsent() {
        assertFalse(AgentGroupStore.moderatorlessPhaseNames(config(DiscussionStyle.DEBATE, null, "   ")).isEmpty());
    }

    @Test
    void explicitPhases_areCheckedAsWritten() {
        var phases = List.of(phase("Open", "ALL"), phase("Wrap", "MODERATOR"), phase("Extra", "moderator"));

        var reported = AgentGroupStore.moderatorlessPhaseNames(config(DiscussionStyle.CUSTOM, phases, null));

        assertEquals(List.of("Wrap", "Extra"), reported, "the check is case-insensitive and skips non-moderator phases");
    }

    @Test
    void customStyleWithNoPhases_reportsNothing() {
        // CUSTOM expands to no phases; there is nothing to warn about, and falling
        // through to a default preset here would invent phases the author never wrote.
        assertTrue(AgentGroupStore.moderatorlessPhaseNames(config(DiscussionStyle.CUSTOM, List.of(), null)).isEmpty());
    }

    @Test
    void noModeratorPhasesAtAll_isSilent() {
        var phases = List.of(phase("Open", "ALL"), phase("Roles", "ROLE:PRO"));

        assertTrue(AgentGroupStore.moderatorlessPhaseNames(config(DiscussionStyle.CUSTOM, phases, null)).isEmpty());
    }

    // =================================================================
    // B2 — debate roles silently turn a synthesis into a scoring verdict
    // =================================================================

    /**
     * A grant board whose members carried {@code role: PRO} and {@code role: CON}
     * had its chair answer {@code {"winner":"CON","scores":{...}}} instead of the
     * recommendation its system prompt asked for. Nothing in the configuration says
     * that two distinct member roles plus argument phases switch the synthesis onto
     * the debate-judgment prompt, and the only way to find out was to run it.
     * <p>
     * The predicate mirrors {@code GroupContextBuilder.isDebateJudgment}; these
     * cases pin each of its conditions at config time.
     */
    private AgentGroupConfiguration debateBoard(String moderator, List<GroupMember> members) {
        var c = config(DiscussionStyle.DEBATE, null, moderator);
        c.setMembers(members);
        return c;
    }

    private DiscussionPhase typedPhase(String name, PhaseType type, String participants, String inputTemplate) {
        return new DiscussionPhase(name, type, participants, TurnOrder.SEQUENTIAL,
                ContextScope.FULL, false, inputTemplate, 1, false);
    }

    @Test
    void debateWithTwoSidesAndAnOutsideChair_isReported() {
        var board = debateBoard("chair", List.of(
                new GroupMember("a", "A", 1, "PRO"),
                new GroupMember("b", "B", 2, "CON")));

        assertEquals(List.of("Judgment"), AgentGroupStore.debateVerdictSynthesisPhaseNames(board),
                "the DEBATE preset's Judgment phase answers with winner/scores JSON, not the chair's own prose");
    }

    @Test
    void oneRoleOnly_isSilent() {
        // The judgment prompt scores one side against another; with no second side
        // the runtime refuses to invent a winner and concludes in prose.
        var board = debateBoard("chair", List.of(
                new GroupMember("a", "A", 1, "PRO"),
                new GroupMember("b", "B", 2, "PRO")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(board).isEmpty());
    }

    @Test
    void noRolesAtAll_isSilent() {
        var board = debateBoard("chair", List.of(
                new GroupMember("a", "A", 1, null),
                new GroupMember("b", "B", 2, "  ")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(board).isEmpty());
    }

    @Test
    void aChairThatIsItselfADebater_isSilent() {
        // A partisan may not score its own debate; the runtime falls back to prose.
        var board = debateBoard("a", List.of(
                new GroupMember("a", "A", 1, "PRO"),
                new GroupMember("b", "B", 2, "CON")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(board).isEmpty());
    }

    @Test
    void noModerator_fallsBackToTheFirstSpeakerWhoIsUsuallyADebater() {
        var board = debateBoard(null, List.of(
                new GroupMember("b", "B", 2, "CON"),
                new GroupMember("a", "A", 1, "PRO")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(board).isEmpty(),
                "the engine substitutes the first member by speakingOrder, and that member is a debater");
    }

    @Test
    void anExplicitInputTemplateSuppressesTheVerdict() {
        // The documented opt-out: the config author's own instruction always wins.
        var phases = List.of(
                typedPhase("Args", PhaseType.ARGUE, "ALL", null),
                typedPhase("Wrap", PhaseType.SYNTHESIS, "MODERATOR", "Summarise the board's recommendation."));
        var c = config(DiscussionStyle.CUSTOM, phases, "chair");
        c.setMembers(List.of(new GroupMember("a", "A", 1, "PRO"), new GroupMember("b", "B", 2, "CON")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(c).isEmpty());
    }

    @Test
    void aSynthesisWithNoArgumentsBeforeIt_isSilent() {
        var phases = List.of(
                typedPhase("Opinions", PhaseType.OPINION, "ALL", null),
                typedPhase("Wrap", PhaseType.SYNTHESIS, "MODERATOR", null));
        var c = config(DiscussionStyle.CUSTOM, phases, "chair");
        c.setMembers(List.of(new GroupMember("a", "A", 1, "PRO"), new GroupMember("b", "B", 2, "CON")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(c).isEmpty(),
                "a phase cannot judge arguments that no earlier phase produced");
    }

    @Test
    void argumentsAfterTheSynthesisDoNotCount() {
        // Order matters: only ARGUE/REBUTTAL phases BEFORE the synthesis can put
        // arguments on the transcript it reads.
        var phases = List.of(
                typedPhase("Wrap", PhaseType.SYNTHESIS, "MODERATOR", null),
                typedPhase("Args", PhaseType.ARGUE, "ALL", null));
        var c = config(DiscussionStyle.CUSTOM, phases, "chair");
        c.setMembers(List.of(new GroupMember("a", "A", 1, "PRO"), new GroupMember("b", "B", 2, "CON")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(c).isEmpty());
    }

    @Test
    void aRebuttalCountsAsArgumentsToo() {
        var phases = List.of(
                typedPhase("Rebut", PhaseType.REBUTTAL, "ALL", null),
                typedPhase("Wrap", PhaseType.SYNTHESIS, "MODERATOR", null));
        var c = config(DiscussionStyle.CUSTOM, phases, "chair");
        c.setMembers(List.of(new GroupMember("a", "A", 1, "PRO"), new GroupMember("b", "B", 2, "CON")));

        assertEquals(List.of("Wrap"), AgentGroupStore.debateVerdictSynthesisPhaseNames(c));
    }

    @Test
    void aSynthesisOpenToEveryone_isNotGuessedAt() {
        // Only a MODERATOR-restricted phase has a speaker resolvable from config.
        var phases = List.of(
                typedPhase("Args", PhaseType.ARGUE, "ALL", null),
                typedPhase("Wrap", PhaseType.SYNTHESIS, "ALL", null));
        var c = config(DiscussionStyle.CUSTOM, phases, "chair");
        c.setMembers(List.of(new GroupMember("a", "A", 1, "PRO"), new GroupMember("b", "B", 2, "CON")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(c).isEmpty());
    }

    /**
     * Nothing validates a phase name as non-null, {@code List.copyOf} throws on a
     * null element, and this helper runs on every create and update -- so one
     * unnamed phase would have made the whole group unsaveable with an NPE raised
     * from a advisory note.
     */
    @Test
    void anUnnamedPhaseIsSkippedRatherThanCrashingTheSave() {
        var phases = new ArrayList<DiscussionPhase>();
        phases.add(typedPhase("Args", PhaseType.ARGUE, "ALL", null));
        phases.add(typedPhase(null, PhaseType.SYNTHESIS, "MODERATOR", null));
        phases.add(typedPhase("Wrap", PhaseType.SYNTHESIS, "MODERATOR", null));
        var c = config(DiscussionStyle.CUSTOM, phases, "chair");
        c.setMembers(List.of(new GroupMember("a", "A", 1, "PRO"), new GroupMember("b", "B", 2, "CON")));

        assertEquals(List.of("Wrap"), AgentGroupStore.debateVerdictSynthesisPhaseNames(c),
                "the unnamed phase is skipped; the named one is still reported");
    }

    @Test
    void aRoundTableWithDebateRoles_isSilent() {
        // ROUND_TABLE expands to OPINION/CRITIQUE/REVISION phases, none of which
        // produce arguments — the roles alone are not enough.
        var c = config(DiscussionStyle.ROUND_TABLE, null, "chair");
        c.setMembers(List.of(new GroupMember("a", "A", 1, "PRO"), new GroupMember("b", "B", 2, "CON")));

        assertTrue(AgentGroupStore.debateVerdictSynthesisPhaseNames(c).isEmpty());
    }

    // =================================================================
    // I14 — VOTE phase validation: independence enforced, not advised
    // =================================================================

    private DiscussionPhase votePhase(TurnOrder turnOrder, ContextScope scope, VoteConfig voteConfig) {
        return new DiscussionPhase("Ballot", PhaseType.VOTE, "ALL", turnOrder, scope, false, null, 1, false, null, false, voteConfig);
    }

    private AgentGroupConfiguration voteGroup(DiscussionPhase phase) {
        return config(DiscussionStyle.CUSTOM, List.of(phase), "mod");
    }

    @Test
    void votePhase_parallelAndNone_isAccepted() {
        assertDoesNotThrow(() -> AgentGroupStore.validateVotePhases(voteGroup(
                votePhase(TurnOrder.PARALLEL, ContextScope.NONE,
                        new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("A", "B"), 0.5, Map.of(), false,
                                TiePolicy.MODERATOR_DECIDES)))));
        // A null scope behaves as NONE throughout the scope filter, so it is accepted.
        assertDoesNotThrow(() -> AgentGroupStore.validateVotePhases(voteGroup(votePhase(TurnOrder.PARALLEL, null, null))));
    }

    @Test
    void votePhase_sequential_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateVotePhases(voteGroup(
                votePhase(TurnOrder.SEQUENTIAL, ContextScope.NONE, null))));
        assertTrue(ex.getMessage().contains("PARALLEL"), ex.getMessage());
    }

    @Test
    void votePhase_contextfulScope_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateVotePhases(voteGroup(
                votePhase(TurnOrder.PARALLEL, ContextScope.FULL, null))));
        assertTrue(ex.getMessage().contains("NONE"), ex.getMessage());
    }

    @Test
    void votePhase_explicitWithTooFewOptions_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateVotePhases(voteGroup(
                votePhase(TurnOrder.PARALLEL, ContextScope.NONE,
                        new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("only one"), 0.5, Map.of(), false,
                                TiePolicy.NO_DECISION)))));
        assertTrue(ex.getMessage().contains("2 options"), ex.getMessage());
    }

    /**
     * HUMAN_DECIDES ships: accepted once a decider can be resolved — named, or the
     * group's single HUMAN member — and refused, naming the field, when not.
     */
    @Test
    void votePhase_humanDecides_isAcceptedWithAResolvableDecider() {
        var named = voteGroup(votePhase(TurnOrder.PARALLEL, ContextScope.NONE,
                new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("A", "B"), 0.5, Map.of(), false,
                        TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("founder@acme.com", "PT24H", null))));
        assertDoesNotThrow(() -> AgentGroupStore.validateVotePhases(named));

        var unnamed = voteGroup(votePhase(TurnOrder.PARALLEL, ContextScope.NONE,
                new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("A", "B"), 0.5, Map.of(), false,
                        TiePolicy.HUMAN_DECIDES)));
        var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateVotePhases(unnamed));
        assertTrue(ex.getMessage().contains("humanTieBreak.decider"), ex.getMessage());
    }

    /**
     * A nested group's tie-break pause would be cancelled by the parent's turn
     * (nested pauses are unsupported), so the tie would never be decided — refuse
     * it at save time, like a nested HUMAN member.
     */
    @Test
    void nestedGroupWithHumanDecidesVote_isRejected() throws Exception {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        var store = spy(new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class)));

        var child = voteGroup(votePhase(TurnOrder.PARALLEL, ContextScope.NONE,
                new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("A", "B"), 0.5, Map.of(), false,
                        TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("founder@acme.com", "PT24H", null))));
        doReturn(child).when(store).readChildConfig("g2");
        var parent = config(DiscussionStyle.ROUND_TABLE, null, "m");
        parent.setMembers(List.of(new GroupMember("g2", "Child", 1, null, MemberType.GROUP)));

        var ex = assertThrows(IllegalArgumentException.class, () -> store.validateHumanMembers(parent));
        assertTrue(ex.getMessage().contains("members['g2']") && ex.getMessage().contains("HUMAN_DECIDES"), ex.getMessage());

        var moderatorChild = voteGroup(votePhase(TurnOrder.PARALLEL, ContextScope.NONE,
                new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("A", "B"), 0.5, Map.of(), false,
                        TiePolicy.MODERATOR_DECIDES)));
        doReturn(moderatorChild).when(store).readChildConfig("g2");
        assertDoesNotThrow(() -> store.validateHumanMembers(parent));
    }

    /**
     * A HUMAN_DECIDES voteConfig left on a non-VOTE phase never starts a vote, so
     * it must not refuse the parent that nests the group.
     */
    @Test
    void nestedGroupWithHumanDecidesConfigOnNonVotePhase_isAccepted() throws Exception {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        var store = spy(new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class)));

        var staleVoteConfig = new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("A", "B"), 0.5, Map.of(), false,
                TiePolicy.HUMAN_DECIDES, new HumanTieBreakConfig("founder@acme.com", "PT24H", null));
        var opinion = new DiscussionPhase("Opinions", PhaseType.OPINION, "ALL", TurnOrder.PARALLEL, ContextScope.NONE, false, null, 1, false,
                null, false, staleVoteConfig);
        var child = voteGroup(opinion);
        assertFalse(AgentGroupStore.hasHumanDecidesVote(child));

        doReturn(child).when(store).readChildConfig("g2");
        var parent = config(DiscussionStyle.ROUND_TABLE, null, "m");
        parent.setMembers(List.of(new GroupMember("g2", "Child", 1, null, MemberType.GROUP)));
        assertDoesNotThrow(() -> store.validateHumanMembers(parent));
    }

    @Test
    void votePhase_negativeWeight_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateVotePhases(voteGroup(
                votePhase(TurnOrder.PARALLEL, ContextScope.NONE,
                        new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("A", "B"), 0.5,
                                Map.of("a1", -1.0), false, TiePolicy.NO_DECISION)))));
        assertTrue(ex.getMessage().contains("weights"), ex.getMessage());
    }

    @Test
    void votePhase_nonFiniteWeight_isRejected() {
        // NaN passes every < comparison; infinity would decide every vote alone.
        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY}) {
            var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateVotePhases(voteGroup(
                    votePhase(TurnOrder.PARALLEL, ContextScope.NONE,
                            new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT, List.of("A", "B"), 0.5,
                                    Map.of("a1", bad), false, TiePolicy.NO_DECISION)))),
                    "weight " + bad + " must be rejected");
            assertTrue(ex.getMessage().contains("finite"), ex.getMessage());
        }
    }

    // =================================================================
    // I6 — HUMAN member save-time matrix
    // =================================================================

    private GroupMember human(String id, String name) {
        return new GroupMember(id, name, 1, null, MemberType.HUMAN);
    }

    private AgentGroupConfiguration humanConfig(DiscussionStyle style, List<DiscussionPhase> phases, GroupMember... members) {
        var c = config(style, phases, null);
        c.setMembers(List.of(members));
        return c;
    }

    @Test
    void humanMember_withoutDisplayName_isRejected() {
        var problems = AgentGroupStore.humanMemberProblems(humanConfig(DiscussionStyle.CUSTOM,
                List.of(phase("Open", "ALL")), human("h-1", "  ")));

        assertEquals(1, problems.size());
        assertTrue(problems.get(0).contains("displayName"), problems.toString());
    }

    @Test
    void humanMember_asTaskForcePlanner_isRejected_presetExpanded() {
        // TASK_FORCE stores NO phases — the preset expansion is what makes this
        // check reach PLAN/VERIFY at all. Without a moderator the first member by
        // speaking order plans and verifies, and here that is the human.
        var problems = AgentGroupStore.humanMemberProblems(humanConfig(DiscussionStyle.TASK_FORCE,
                null, human("h-1", "Hannah")));

        assertFalse(problems.isEmpty());
        assertTrue(problems.stream().anyMatch(p -> p.contains("plan or verify")), problems.toString());
    }

    @Test
    void humanMember_asTaskForceExecutor_isAccepted() {
        var config = humanConfig(DiscussionStyle.TASK_FORCE, null, human("h-1", "Hannah"),
                new GroupMember("lead", "Lead", 2, null));
        config.setModeratorAgentId("lead");

        assertTrue(AgentGroupStore.humanMemberProblems(config).isEmpty());
    }

    @Test
    void humanMember_inTargetEachPeerPhase_isRejected() {
        var peerPhase = new DiscussionPhase("Critique", PhaseType.CRITIQUE, "ALL", TurnOrder.SEQUENTIAL,
                ContextScope.FULL, true, null, 1, false);
        var problems = AgentGroupStore.humanMemberProblems(humanConfig(DiscussionStyle.CUSTOM,
                List.of(peerPhase), human("h-1", "Hannah")));

        assertFalse(problems.isEmpty());
        assertTrue(problems.stream().anyMatch(p -> p.contains("targetEachPeer")), problems.toString());
    }

    @Test
    void humanMember_inPlainSequentialGroup_isAccepted() {
        var config = humanConfig(DiscussionStyle.CUSTOM, List.of(phase("Open", "ALL")),
                human("h-1", "Hannah"), new GroupMember("a-1", "Agent", 2, null));
        config.setHumanMemberConfig(new HumanMemberConfig("PT4H", OnHumanTimeout.SKIP_TURN));

        assertTrue(AgentGroupStore.humanMemberProblems(config).isEmpty());
    }

    @Test
    void humanTimeout_notIso8601_isRejected() {
        var config = humanConfig(DiscussionStyle.CUSTOM, List.of(phase("Open", "ALL")), human("h-1", "Hannah"));
        config.setHumanMemberConfig(new HumanMemberConfig("4 hours", null));

        var problems = AgentGroupStore.humanMemberProblems(config);

        assertEquals(1, problems.size());
        assertTrue(problems.get(0).contains("ISO-8601"), problems.toString());
    }

    @Test
    void humanTimeout_zeroOrNegative_isRejected() {
        // Duration.parse accepts both; armed, they would fire effectively
        // immediately and silently skip every human turn.
        for (String bad : new String[]{"PT0S", "PT-4H"}) {
            var config = humanConfig(DiscussionStyle.CUSTOM, List.of(phase("Open", "ALL")), human("h-1", "Hannah"));
            config.setHumanMemberConfig(new HumanMemberConfig(bad, null));

            var problems = AgentGroupStore.humanMemberProblems(config);

            assertEquals(1, problems.size(), bad);
            assertTrue(problems.get(0).contains("positive"), problems.toString());
        }
    }

    @Test
    void nonVotePhases_areNeverTouchedByVoteValidation() {
        assertDoesNotThrow(() -> AgentGroupStore.validateVotePhases(config(DiscussionStyle.CUSTOM,
                List.of(phase("Open", "ALL")), null)));
        assertDoesNotThrow(() -> AgentGroupStore.validateVotePhases(config(DiscussionStyle.DEBATE, null, null)));
    }

    @Test
    void humanValidation_nullMembersList_neverNPEs() {
        var config = config(DiscussionStyle.CUSTOM, List.of(phase("Open", "ALL")), "mod");
        config.setMembers(null);

        assertTrue(AgentGroupStore.humanMemberProblems(config).isEmpty());
        assertFalse(AgentGroupStore.hasHumanMembers(config));
    }

    @Test
    void agentOnlyGroups_produceNoHumanProblems() {
        assertTrue(AgentGroupStore.humanMemberProblems(config(DiscussionStyle.TASK_FORCE, null, null)).isEmpty(),
                "the whole matrix only applies when a HUMAN member exists");
        assertFalse(AgentGroupStore.hasHumanMembers(config(DiscussionStyle.CUSTOM, null, null)));
        assertTrue(AgentGroupStore.hasHumanMembers(humanConfig(DiscussionStyle.CUSTOM, null, human("h", "H"))));
    }

    // =================================================================
    // I12 — facilitator save-time matrix
    // =================================================================

    private AgentGroupConfiguration facilitatorConfig(AgentGroupConfiguration.FacilitatorConfig facilitator) {
        var c = config(DiscussionStyle.CUSTOM, List.of(phase("Open", "ALL")), null);
        c.setFacilitator(facilitator);
        return c;
    }

    @Test
    void facilitator_enabledWithoutAgentId_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateFacilitator(
                facilitatorConfig(new AgentGroupConfiguration.FacilitatorConfig(true, "  ", null, null, 0, null))));
        assertTrue(ex.getMessage().contains("agentId"), ex.getMessage());
    }

    @Test
    void facilitator_midPhaseMovesWithPhaseBoundaryCadence_isRejected() {
        // END_PHASE/EXTEND_PHASE act on remaining repeats; an EACH_PHASE checkpoint
        // has none — the config could only ever produce rejected attempts.
        for (var move : new AgentGroupConfiguration.FacilitatorMove[]{
                AgentGroupConfiguration.FacilitatorMove.END_PHASE,
                AgentGroupConfiguration.FacilitatorMove.EXTEND_PHASE}) {
            var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateFacilitator(
                    facilitatorConfig(new AgentGroupConfiguration.FacilitatorConfig(true, "fac", List.of(move),
                            AgentGroupConfiguration.FacilitatorCheckpoint.EACH_PHASE, 10, null))),
                    move.name());
            assertTrue(ex.getMessage().contains("EACH_REPEAT"), ex.getMessage());
        }
        assertDoesNotThrow(() -> AgentGroupStore.validateFacilitator(
                facilitatorConfig(new AgentGroupConfiguration.FacilitatorConfig(true, "fac",
                        List.of(AgentGroupConfiguration.FacilitatorMove.END_PHASE),
                        AgentGroupConfiguration.FacilitatorCheckpoint.EACH_REPEAT, 10, null))));
    }

    @Test
    void facilitator_escalateWithoutPrincipal_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateFacilitator(
                facilitatorConfig(new AgentGroupConfiguration.FacilitatorConfig(true, "fac",
                        List.of(AgentGroupConfiguration.FacilitatorMove.ESCALATE_HUMAN),
                        AgentGroupConfiguration.FacilitatorCheckpoint.EACH_PHASE, 10, "  "))));
        assertTrue(ex.getMessage().contains("escalateTo"), ex.getMessage());

        assertDoesNotThrow(() -> AgentGroupStore.validateFacilitator(
                facilitatorConfig(new AgentGroupConfiguration.FacilitatorConfig(true, "fac",
                        List.of(AgentGroupConfiguration.FacilitatorMove.ESCALATE_HUMAN),
                        AgentGroupConfiguration.FacilitatorCheckpoint.EACH_PHASE, 10, "boss@example.com"))));
    }

    @Test
    void facilitator_excessiveMoveBudget_isRejected() {
        var ex = assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateFacilitator(
                facilitatorConfig(new AgentGroupConfiguration.FacilitatorConfig(true, "fac", null, null, 101, null))));
        assertTrue(ex.getMessage().contains("100"), ex.getMessage());
    }

    @Test
    void facilitator_disabledOrAbsent_isNeverValidated() {
        assertDoesNotThrow(() -> AgentGroupStore.validateFacilitator(facilitatorConfig(null)));
        // Disabled: even a shape that would be rejected when enabled passes —
        // an operator may stage a config before switching it on.
        assertDoesNotThrow(() -> AgentGroupStore.validateFacilitator(
                facilitatorConfig(new AgentGroupConfiguration.FacilitatorConfig(false, null,
                        List.of(AgentGroupConfiguration.FacilitatorMove.ESCALATE_HUMAN),
                        AgentGroupConfiguration.FacilitatorCheckpoint.EACH_PHASE, 10, null))));
    }
    @Test
    @SuppressWarnings("unchecked")
    void onApprovedOnAnUngatedPhase_isRefusedAtSave_evenWithoutTheReferenceValidator() {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        var store = new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class));
        var draft = new DiscussionPhase("Draft", PhaseType.EXECUTE, "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1, false,
                null, false, null, null, new AgentGroupConfiguration.OnApprovedConfig(new AgentGroupConfiguration.ApprovedAction(null,
                        "eddi://ai.labs.apicalls/apicallstore/apicalls/6740a1b2c3d4e5f6a7b8c9d0?version=1", "post"), null));
        var c = config(DiscussionStyle.CUSTOM, List.of(draft), null);

        var e = assertThrows(IllegalArgumentException.class, () -> store.validateApprovedResultActions(c));

        assertTrue(e.getMessage().contains("phases[0].onApproved needs requiresApproval: true"), e.getMessage());
        assertTrue(e.getMessage().contains("hitlConfig.granularity: TASK"), e.getMessage());
    }

    // --- WP 3.1: a configured task's file parts ---

    private AgentGroupConfiguration configWithTaskParts(List<AgentGroupConfiguration.TaskAttachmentRef> refs) {
        var c = config(DiscussionStyle.TASK_FORCE, null, "mod");
        c.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        c.setTasks(List.of(new AgentGroupConfiguration.TaskDefinition("Chapter", "summarize", "ALL", List.of(), 0, null, refs, null)));
        return c;
    }

    @Test
    void taskFileParts_wellFormed_pass() {
        var c = configWithTaskParts(List.of(new AgentGroupConfiguration.TaskAttachmentRef(0, "u3", null),
                new AgentGroupConfiguration.TaskAttachmentRef(1, null, "12-19"), new AgentGroupConfiguration.TaskAttachmentRef(0, "u3.1", "4 - 9"),
                new AgentGroupConfiguration.TaskAttachmentRef(2, null, null)));

        assertTrue(AgentGroupStore.taskAttachmentProblems(c).isEmpty(), AgentGroupStore.taskAttachmentProblems(c).toString());
    }

    @Test
    void taskFileParts_malformed_areRejectedAtSaveTime_eachNamed() {
        var refs = new ArrayList<AgentGroupConfiguration.TaskAttachmentRef>();
        refs.add(new AgentGroupConfiguration.TaskAttachmentRef(-1, null, null));
        refs.add(new AgentGroupConfiguration.TaskAttachmentRef(null, "u1", null));
        refs.add(new AgentGroupConfiguration.TaskAttachmentRef(0, null, "nine to five"));
        refs.add(new AgentGroupConfiguration.TaskAttachmentRef(0, null, "9-5"));
        refs.add(new AgentGroupConfiguration.TaskAttachmentRef(0, "chapter three", null));
        refs.add(null);
        var c = configWithTaskParts(refs);

        String problems = String.join("; ", AgentGroupStore.memberAndLimitProblems(c));

        assertTrue(problems.contains("tasks[0].attachments[0].attachmentIndex must be 0 or more"), problems);
        assertTrue(problems.contains("tasks[0].attachments[1].attachmentIndex is required"), problems);
        assertTrue(problems.contains("tasks[0].attachments[2].pages"), problems);
        assertTrue(problems.contains("tasks[0].attachments[3].pages"), problems);
        assertTrue(problems.contains("tasks[0].attachments[4].unit must be a chapter id"), problems);
        assertTrue(problems.contains("tasks[0].attachments[5] is null"), problems);
        assertThrows(IllegalArgumentException.class, () -> AgentGroupStore.validateMembersAndLimits(c));
    }

    @Test
    void taskFileParts_tooMany_areRejectedAtSaveTime() {
        var refs = new ArrayList<AgentGroupConfiguration.TaskAttachmentRef>();
        for (int i = 0; i <= AgentGroupStore.MAX_TASK_ATTACHMENTS; i++) {
            refs.add(new AgentGroupConfiguration.TaskAttachmentRef(0, null, null));
        }

        String problems = String.join("; ", AgentGroupStore.taskAttachmentProblems(configWithTaskParts(refs)));

        assertTrue(problems.contains("at most " + AgentGroupStore.MAX_TASK_ATTACHMENTS), problems);
    }
}
