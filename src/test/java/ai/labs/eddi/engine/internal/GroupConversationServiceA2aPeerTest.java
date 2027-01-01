/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.modules.llm.tools.DelegateToGroupTool;
import ai.labs.eddi.modules.llm.tools.GroupDiscussionLauncher;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * A discussion {@code delegate_to_group} starts from a conversation an A2A peer
 * reached: its members run as the delegating user, so every member
 * conversation, a nested group's included, has to be started as a peer
 * conversation, or it would have that user's document library.
 */
class GroupConversationServiceA2aPeerTest {

    private static final String USER = "user-1";
    private static final String OUTER = "group-outer";
    private static final String INNER = "group-inner";

    private final IAgentGroupStore groupStore = mock(IAgentGroupStore.class);
    private final IGroupConversationStore conversationStore = mock(IGroupConversationStore.class);
    private final IConversationService conversationService = mock(IConversationService.class);
    private final IAgentFactory agentFactory = mock(IAgentFactory.class);
    /** Agent id to the start context of its member conversation. */
    private final Map<String, Map<String, Context>> starts = new ConcurrentHashMap<>();
    private final List<String> startUsers = new ArrayList<>();
    private final List<GroupConversation> discussions = new ArrayList<>();
    private GroupConversationService service;

    @BeforeEach
    void setUp() throws Exception {
        service = new GroupConversationService(groupStore, conversationStore, conversationService, agentFactory,
                mock(ITemplatingEngine.class), mock(IJsonSerialization.class), new SimpleMeterRegistry(), mock(AgentSigningService.class),
                mock(IAgentStore.class), mock(IScheduleStore.class), null, new CallerIdentityContext(null, null), "default", 3);
        group(OUTER, List.of(new GroupMember("outer-agent", "Outer", 1, null), new GroupMember(INNER, "Inner team", 2, null, MemberType.GROUP)));
        group(INNER, List.of(new GroupMember("inner-agent", "Inner", 1, null)));
        doAnswer(inv -> {
            discussions.add(inv.getArgument(0));
            return "gc-" + discussions.size();
        }).when(conversationStore).create(any());
        doReturn(mock(IAgent.class)).when(agentFactory).getLatestReadyAgent(any(), anyString());
        doAnswer(inv -> {
            String agentId = inv.getArgument(1);
            synchronized (startUsers) {
                startUsers.add(inv.getArgument(2));
            }
            starts.put(agentId, new LinkedHashMap<>(inv.<Map<String, Context>>getArgument(3)));
            return new IConversationService.ConversationResult("conv-" + agentId, null);
        }).when(conversationService).startConversation(any(), anyString(), anyString(), any());
        doAnswer(inv -> {
            IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output", List.of("Response"));
            snapshot.setConversationOutputs(new ArrayList<>(List.of(output)));
            handler.onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    private void group(String id, List<GroupMember> members) throws Exception {
        var config = new AgentGroupConfiguration();
        config.setName(id);
        config.setStyle(DiscussionStyle.CUSTOM);
        config.setPhases(List.of(new DiscussionPhase("Opinion", PhaseType.OPINION, "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL, false,
                null, 1, false)));
        config.setMembers(members);
        doReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        }).when(groupStore).getCurrentResourceId(id);
        doReturn(config).when(groupStore).read(id, 1);
    }

    private String delegate(boolean fromPeer) {
        GroupDiscussionLauncher launcher = new GroupDiscussionLauncher() {
            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId) {
                return () -> service.discussDelegated(groupId, question, userId, depth, listener, attachments, sourceConversationId);
            }

            @Override
            public int maxDepth() {
                return 3;
            }
        };
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowDelegation(true);
        config.setAllowedGroupTargets(List.of(OUTER));
        return new DelegateToGroupTool(launcher, USER, "delegating-conv", config, 0, null, null, TurnCounter.local(), null, 30_000)
                .markPeerOrigin(() -> fromPeer).delegateToGroup(OUTER, "What do you think?");
    }

    @Test
    @DisplayName("every member conversation of a peer's delegated discussion, nested ones included, starts as a peer conversation")
    void peerMarkReachesAllMembers() {
        String result = delegate(true);

        assertEquals(Set.of("outer-agent", "inner-agent"), starts.keySet(), result);
        starts.forEach((agent, context) -> assertTrue(context.containsKey(A2AConversations.CONTEXT_PEER), agent));
        assertEquals(List.of(USER, USER), startUsers, "as the delegating user");
        assertEquals(2, discussions.size());
        assertTrue(discussions.stream().allMatch(GroupConversation::isA2aPeer), "stored, for members that start later");
    }

    @Test
    @DisplayName("a discussion a withheld turn starts is stored as withheld, nested ones included, and so are its member turns after a resume")
    void withheldStartIsStoredWithTheDiscussion() throws Exception {
        // Every group would release, whoever is asked about.
        var policy = mock(CallerTokenChainPolicy.class);
        doReturn(true).when(policy).discussionReleasesCallerTokens(anyString(), any(), any());
        doReturn(true).when(policy).groupReleasesCallerTokens(anyString(), any());
        service.callerTokenChainPolicy = policy;

        CallerIdentityContext.withCredentialsWithheldIf(true,
                () -> service.discussDelegated(OUTER, "What do you think?", USER, 1, null, null, "delegating-conv"));

        assertEquals(2, discussions.size());
        for (GroupConversation discussion : discussions) {
            // As another node resumes it: on a thread that knows nothing of the start.
            var mapper = new ObjectMapper().findAndRegisterModules();
            var stored = mapper.readValue(mapper.writeValueAsString(discussion), GroupConversation.class);
            assertTrue(stored.isCredentialsWithheld());
            assertFalse(service.releasesCallerTokens(stored));
            assertFalse(service.releasesCallerTokensOutsideLeg(stored));
        }

        // Started from inside an agent nobody approved, without the flag on the thread.
        discussions.clear();
        doReturn(true).when(policy).outerChainWithholds();
        service.discussDelegated(OUTER, "What do you think?", USER, 1, null, null, "delegating-conv");
        assertTrue(discussions.stream().allMatch(GroupConversation::isCredentialsWithheld));

        // Any other discussion is judged by its group.
        discussions.clear();
        doReturn(false).when(policy).outerChainWithholds();
        service.discussDelegated(OUTER, "What do you think?", USER, 1, null, null, "delegating-conv");
        assertFalse(discussions.stream().anyMatch(GroupConversation::isCredentialsWithheld));
        assertTrue(service.releasesCallerTokensOutsideLeg(discussions.getFirst()));
    }

    @Test
    @DisplayName("a discussion delegated from any other conversation carries no mark")
    void noMarkOtherwise() {
        String result = delegate(false);

        assertEquals(Set.of("outer-agent", "inner-agent"), starts.keySet(), result);
        starts.forEach((agent, context) -> assertFalse(context.containsKey(A2AConversations.CONTEXT_PEER), agent));
        assertFalse(discussions.stream().anyMatch(GroupConversation::isA2aPeer));
    }
}
