/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.CallingDiscussion;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.internal.groups.PeopleFixtures;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.tools.DelegateToGroupAndFilesTool;
import ai.labs.eddi.modules.llm.tools.DelegateToGroupTool;
import ai.labs.eddi.modules.llm.tools.GroupDiscussionLauncher;
import ai.labs.eddi.modules.llm.tools.ToolNameResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * WP-7.5: when {@code delegate_to_group} is assembled (I8), what its
 * specification looks like, and that the policy field survives the stored-map
 * round trip.
 */
@DisplayName("DynamicAgentToolsProvider — delegate_to_group")
class DynamicAgentToolsProviderDelegateToGroupTest {

    private static final String CALLER = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String GROUP = "0123456789abcdef01234567";
    private static final String REPORT = "0123456789abcdef0123abcd";
    private static final List<String> WHITELIST = List.of("delegate_to_group");

    private ConversationMemory memory;
    private InMemoryAttachmentStore store;
    private final IAgentGroupStore groups = mock(IAgentGroupStore.class);
    private int maxDepth;

    private final GroupDiscussionLauncher launcher = new GroupDiscussionLauncher() {
        @Override
        public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                   GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                   String sourceConversationId) {
            launched = attachments;
            return GroupConversation::new;
        }

        @Override
        public int maxDepth() {
            return maxDepth;
        }
    };

    /** The files the last discussion was started with. */
    private List<Attachment> launched;

    @BeforeEach
    void setUp() {
        maxDepth = 3;
        memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
        store = spy(new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, CALLER));
    }

    private DynamicAgentToolsProvider provider(boolean withLauncher) {
        var sharing = new DynamicAgentToolsProvider.FileSharing(new AttachmentShareService(store, null, null), store, DocumentSettings.none(),
                5);
        var provider = new DynamicAgentToolsProvider(mock(AgentSetupService.class), mock(CapabilityRegistryService.class),
                mock(IConversationService.class), mock(IAgentFactory.class), mock(IAgentStore.class), mock(IDeploymentStore.class),
                new LiveDiscussionRegistry(), groups, null, sharing);
        return withLauncher ? provider.withGroupLauncher(launcher) : provider;
    }

    private static DynamicAgentConfig policy(List<String> targets) {
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowedGroupTargets(targets);
        return config;
    }

    private void governedBy(Object policyValue, String groupDepth) {
        memory.getCurrentStep().storeData(new Data<>(DynamicAgentToolsProvider.CONTEXT_DYNAMIC_AGENT_CONFIG,
                new Context(Context.ContextType.object, policyValue)));
        if (groupDepth != null) {
            memory.getCurrentStep().storeData(new Data<>("context:groupDepth", new Context(Context.ContextType.string, groupDepth)));
        }
    }

    private List<Object> assemble(DynamicAgentToolsProvider provider, List<String> whitelist, DocumentsConfig documents) {
        List<Object> tools = new ArrayList<>();
        provider.addDynamicAgentTools(tools, whitelist, memory, null, "t", documents, null, 120_000);
        return tools;
    }

    private static DocumentsConfig delegation() {
        var sharing = new DocumentsConfig.Sharing();
        sharing.setDelegation(true);
        var documents = new DocumentsConfig();
        documents.setSharing(sharing);
        return documents;
    }

    @Test
    @DisplayName("a governing policy naming a group, depth room left: the two-argument tool, slug and source as the dynamic tools")
    void assembledWhenAllowed() {
        governedBy(policy(List.of(GROUP)), "0");

        List<Object> tools = assemble(provider(true), WHITELIST, null);

        assertEquals(1, tools.size(), tools.toString());
        assertInstanceOf(DelegateToGroupTool.class, tools.get(0));
        var reflected = ToolObjectReflector.reflect(tools);
        ToolSpecification spec = reflected.specs().get(0);
        assertEquals("delegateToGroup", spec.name());
        assertEquals(List.of("groupId", "instruction"), new ArrayList<>(spec.parameters().properties().keySet()));
        assertEquals(Map.of("delegateToGroup", "dynamic"), reflected.toolSources());
        assertEquals(Map.of("delegateToGroup", "delegate_to_group"), reflected.toolCanonicalNames());
        assertEquals("delegate_to_group", ToolNameResolver.canonicalForClass(DelegateToGroupAndFilesTool.class.getSimpleName()));
    }

    @Test
    @DisplayName("an empty or absent allow-list: the tool is absent")
    void absentWithEmptyAllowList() {
        for (List<String> targets : Arrays.<List<String>>asList(null, List.of(), List.of(" "))) {
            memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
            governedBy(policy(targets), "0");
            assertTrue(assemble(provider(true), WHITELIST, null).isEmpty(), String.valueOf(targets));
        }
    }

    @Test
    @DisplayName("a standalone conversation never gets it, even with the slug whitelisted")
    void absentStandalone() {
        assertTrue(assemble(provider(true), WHITELIST, null).isEmpty());
    }

    @Test
    @DisplayName("not whitelisted, no launcher, policy disabled, delegation off, or depth unknown: absent")
    void absentWithoutEachGate() {
        governedBy(policy(List.of(GROUP)), "0");
        assertTrue(assemble(provider(true), List.of("converse_with_agent"), null).stream().noneMatch(DelegateToGroupTool.class::isInstance));
        assertTrue(assemble(provider(false), WHITELIST, null).isEmpty());

        memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
        var disabled = policy(List.of(GROUP));
        disabled.setEnabled(false);
        governedBy(disabled, "0");
        assertTrue(assemble(provider(true), WHITELIST, null).isEmpty());

        memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
        var noDelegation = policy(List.of(GROUP));
        noDelegation.setAllowDelegation(false);
        governedBy(noDelegation, "0");
        assertTrue(assemble(provider(true), WHITELIST, null).isEmpty());

        memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
        governedBy(policy(List.of(GROUP)), null);
        assertTrue(assemble(provider(true), WHITELIST, null).isEmpty());
    }

    @Test
    @DisplayName("a member turn at the deepest allowed level: absent (no nested group could run)")
    void absentAtMaxDepth() {
        maxDepth = 2;
        governedBy(policy(List.of(GROUP)), "2");
        assertTrue(assemble(provider(true), WHITELIST, null).isEmpty());

        memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
        governedBy(policy(List.of(GROUP)), "1");
        assertEquals(1, assemble(provider(true), WHITELIST, null).size());
    }

    @Test
    @DisplayName("delegation sharing on and a stored file in memory: the three-argument tool, built without touching the store")
    void filesVariant() {
        governedBy(policy(List.of(GROUP)), "0");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));

        List<Object> tools = assemble(provider(true), WHITELIST, delegation());

        assertInstanceOf(DelegateToGroupAndFilesTool.class, tools.get(0));
        ToolSpecification spec = ToolObjectReflector.reflect(tools).specs().get(0);
        assertEquals(List.of("groupId", "instruction", "attachments"), new ArrayList<>(spec.parameters().properties().keySet()));
        assertTrue(!spec.parameters().required().contains("attachments"));
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("sharing on but a file-less turn: the two-argument tool")
    void noFilesVariantOnFileLessTurn() {
        governedBy(policy(List.of(GROUP)), "0");

        assertInstanceOf(DelegateToGroupTool.class, assemble(provider(true), WHITELIST, delegation()).get(0));
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("the policy read back from a stored map keeps allowedGroupTargets; a stored null or a map without it stays absent")
    void storedMapRoundTrip() {
        Map<String, Object> stored = new ObjectMapper().convertValue(policy(List.of(GROUP)), Map.class);
        governedBy(stored, "0");
        assertEquals(List.of(GROUP), DynamicAgentToolsProvider.resolveDynamicAgentConfig(memory).getAllowedGroupTargets());
        assertEquals(1, assemble(provider(true), WHITELIST, null).size());

        Map<String, Object> withNull = new HashMap<>(stored);
        withNull.put("allowedGroupTargets", null);
        memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
        governedBy(withNull, "0");
        assertNull(DynamicAgentToolsProvider.resolveDynamicAgentConfig(memory).getAllowedGroupTargets());
        assertTrue(assemble(provider(true), WHITELIST, null).isEmpty());

        Map<String, Object> legacy = new HashMap<>(stored);
        legacy.remove("allowedGroupTargets");
        memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
        governedBy(legacy, "0");
        assertTrue(DynamicAgentToolsProvider.resolveDynamicAgentConfig(memory).isEnabled());
        assertTrue(assemble(provider(true), WHITELIST, null).isEmpty());
    }

    @Test
    @DisplayName("the wait ends inside the tool's execution timeout")
    void waitFitsTheToolTimeout() {
        var config = policy(List.of(GROUP));
        config.setDelegationTimeoutSeconds(300);
        assertEquals(115_000, DynamicAgentToolsProvider.groupWaitMillis(config, 120_000));
        assertEquals(300_000, DynamicAgentToolsProvider.groupWaitMillis(config, -1));
        config.setDelegationTimeoutSeconds(30);
        assertEquals(30_000, DynamicAgentToolsProvider.groupWaitMillis(config, 120_000));
        assertEquals(2_000, DynamicAgentToolsProvider.groupWaitMillis(config, 4_000));
    }

    private void storedGroup(String id, GroupMember... members) throws Exception {
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(members));
        storedGroup(id, config);
    }

    private void storedGroup(String id, AgentGroupConfiguration config) throws Exception {
        var resourceId = mock(IResourceId.class);
        when(resourceId.getVersion()).thenReturn(1);
        when(groups.getCurrentResourceId(id)).thenReturn(resourceId);
        when(groups.read(id, 1)).thenReturn(config);
    }

    @Test
    @DisplayName("the assembled tool reads the target group, nested ones included, and keeps a library file from its outsider")
    void libraryFileChecksTheTargetsPeople() throws Exception {
        storedGroup(GROUP, new GroupMember("sub-1", "Sub", 1, null, MemberType.GROUP));
        storedGroup("sub-1", new GroupMember("user-9", "Pat", 1, null, MemberType.HUMAN));
        store.owner(REPORT, new OwnerRef(OwnerScope.USER, "space-1", "user-1"));
        governedBy(policy(List.of(GROUP)), "0");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
        var tool = (DelegateToGroupAndFilesTool) assemble(provider(true), WHITELIST, delegation()).get(0);

        String refused = tool.delegateToGroup(GROUP, "x", List.of("report.pdf"));
        assertTrue(refused.contains("a person who is not this file's owner"), refused);
        assertEquals(List.of(), launched, "the discussion starts without the file");

        storedGroup("sub-1", new GroupMember("user-1", "Owner", 1, null, MemberType.HUMAN));
        String handed = tool.delegateToGroup(GROUP, "x", List.of("report.pdf"));
        assertTrue(!handed.contains("Not handed on"), handed);
        assertEquals(List.of(REPORT), launched.stream().map(Attachment::getStorageRef).toList());
    }

    @Test
    @DisplayName("who the target's facilitator may escalate to, and who decides a tie there, count as its people")
    void peopleTheTargetMayAskCount() throws Exception {
        store.owner(REPORT, new OwnerRef(OwnerScope.USER, "space-1", "user-1"));
        governedBy(policy(List.of(GROUP)), "0");
        for (boolean tie : new boolean[]{false, true}) {
            for (String person : List.of("boss", "user-1")) {
                // A turn of its own: what one turn may hand on is limited.
                memory.startNextStep();
                memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                        List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
                var config = tie
                        ? PeopleFixtures.tieDecidedBy(PeopleFixtures.groupOf(), person)
                        : PeopleFixtures.escalatingTo(PeopleFixtures.groupOf(), person);
                storedGroup(GROUP, config);
                var tool = (DelegateToGroupAndFilesTool) assemble(provider(true), WHITELIST, delegation()).get(0);
                String answer = tool.delegateToGroup(GROUP, "x", List.of("report.pdf"));
                boolean outsider = "boss".equals(person);
                assertEquals(outsider ? 0 : 1, launched.size(), person + (tie ? " decides a tie" : " may be escalated to"));
                assertEquals(outsider, answer.contains("a person who is not this file's owner"), answer);
            }
        }
    }

    @Test
    @DisplayName("who reads the group's answer where it goes back to counts as well, unless that discussion holds the file already")
    void readersOfTheAnswerCount() throws Exception {
        store.owner(REPORT, new OwnerRef(OwnerScope.USER, "space-1", "user-1"));
        storedGroup(GROUP, PeopleFixtures.groupOf());
        var environment = mock(TeamLibraryEnvironment.class);
        Map<GroupFacts, Integer> handedFor = new LinkedHashMap<>();
        handedFor.put(new GroupFacts("user-1", null, List.of("user-1"), false), 1);
        handedFor.put(new GroupFacts("user-1", null, List.of("user-1", "ben"), false), 0);
        handedFor.put(GroupFacts.unreadable(), 0);
        for (var expected : handedFor.entrySet()) {
            when(environment.callingDiscussion("gc-calling")).thenReturn(Optional.of(new CallingDiscussion(expected.getKey(), Set.of())));
            handReport(environment);
            assertEquals(expected.getValue(), launched.size(), expected.getKey().toString());
        }
        handReport(null);
        assertEquals(0, launched.size(), "nobody to ask who reads it");

        store.grantAccess(REPORT, "gc-calling");
        when(environment.callingDiscussion("gc-calling")).thenReturn(
                Optional.of(new CallingDiscussion(GroupFacts.unreadable(), Set.of(new AttachmentSelector(REPORT, "1-2", null, null)))));
        handReport(environment);
        assertEquals(0, launched.size(), "they have two of its pages");
        when(environment.callingDiscussion("gc-calling"))
                .thenReturn(Optional.of(new CallingDiscussion(GroupFacts.unreadable(), Set.of(AttachmentSelector.wholeFile(REPORT)))));
        handReport(environment);
        assertEquals(1, launched.size(), "its people have the file already");
    }

    @Test
    @DisplayName("the calling discussion is not read when the conversation owns every file handed on")
    void theCallingDiscussionIsNotReadForOwnFiles() throws Exception {
        storedGroup(GROUP, PeopleFixtures.groupOf());
        var environment = mock(TeamLibraryEnvironment.class);
        handReport(environment);
        assertEquals(1, launched.size());
        verify(environment, never()).callingDiscussion(any());
    }

    /** One turn of a discussion's member that hands the report to the group. */
    private void handReport(TeamLibraryEnvironment environment) {
        memory.startNextStep();
        governedBy(policy(List.of(GROUP)), "0");
        memory.getCurrentStep().storeData(
                new Data<>("context:" + ClientContextGuard.KEY_GROUP_CONVERSATION_ID, new Context(Context.ContextType.string, "gc-calling")));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
        launched = null;
        var tool = (DelegateToGroupAndFilesTool) assemble(provider(true).withTeamEnvironment(environment), WHITELIST, delegation()).get(0);
        tool.delegateToGroup(GROUP, "x", List.of("report.pdf"));
    }
}
