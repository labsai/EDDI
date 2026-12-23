/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * The group and agent-to-agent routes of the caller-token confused deputy: an
 * editor's group (or agent) around an administrator's caller-token agent hands
 * what that agent fetched with the next administrator's token to the editor's
 * other members. See {@link CallerTokenChainPolicy}.
 */
class CallerTokenGroupRouteTest {

    private static final String TOKEN_CALL = "eddi://ai.labs.httpcalls/httpcallsstore/httpcalls/0000000000000000000000c1?version=1";
    private static final String ADMIN_AGENT = "0000000000000000000000a1";
    private static final String FORWARDER = "0000000000000000000000a2";
    private static final String TOKEN_WORKFLOW = "0000000000000000000000f1";
    private static final String GROUP = "0000000000000000000000e1";
    private static final String INNER_GROUP = "0000000000000000000000e2";

    private SecurityIdentity identity;
    private IAgentStore agentStore;
    private IWorkflowStore workflowStore;
    private IAgentGroupStore groupStore;
    private final Map<String, Object> configs = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        identity = mock(SecurityIdentity.class);
        agentStore = mock(IAgentStore.class);
        workflowStore = mock(IWorkflowStore.class);
        groupStore = mock(IAgentGroupStore.class);
        configs.put(TOKEN_CALL, Map.of("headers", Map.of("Authorization", "Bearer ${caller:token}")));

        var tokenWorkflow = new WorkflowConfiguration();
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.httpcalls"));
        step.setConfig(new HashMap<>(Map.of("uri", TOKEN_CALL)));
        tokenWorkflow.getWorkflowSteps().add(step);
        when(workflowStore.read(TOKEN_WORKFLOW, 1)).thenReturn(tokenWorkflow);
        stubAgent(ADMIN_AGENT, List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + TOKEN_WORKFLOW + "?version=1")));
        stubAgent(FORWARDER, List.of());
    }

    @AfterEach
    void cleanUp() {
        CallerIdentityContext.bindExecutingChain(null);
    }

    private void stubAgent(String id, List<URI> workflows) throws Exception {
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(id);
        when(current.getVersion()).thenReturn(1);
        when(agentStore.getCurrentResourceId(id)).thenReturn(current);
        var agent = new AgentConfiguration();
        agent.setWorkflows(new ArrayList<>(workflows));
        when(agentStore.read(id, 1)).thenReturn(agent);
    }

    private void stubGroup(String id, Boolean mark, GroupMember... members) throws Exception {
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(id);
        when(current.getVersion()).thenReturn(1);
        // doReturn: a test may have stubbed this id to throw (a deleted group)
        doReturn(current).when(groupStore).getCurrentResourceId(id);
        var group = group(members);
        group.setCallerTokenAuthor(mark);
        when(groupStore.read(id, 1)).thenReturn(group);
    }

    private static AgentGroupConfiguration group(GroupMember... members) {
        var group = new AgentGroupConfiguration();
        group.setMembers(new ArrayList<>(List.of(members)));
        return group;
    }

    private static GroupMember agentMember(String id) {
        return new GroupMember(id, id, 1, null, MemberType.AGENT);
    }

    private CallerTokenChainPolicy policy(boolean grandfather, String... roles) throws Exception {
        reset(identity);
        for (String role : roles) {
            when(identity.hasRole(role)).thenReturn(true);
        }
        IJsonSerialization json = mock(IJsonSerialization.class);
        var mapper = new ObjectMapper();
        when(json.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
        IResourceClientLibrary library = mock(IResourceClientLibrary.class);
        when(library.getResource(any(URI.class), any())).thenAnswer(i -> configs.get(i.getArgument(0).toString()));
        var authorPolicy = new CallerTokenAuthorPolicy(identity, json, true, List.of("eddi-admin"));
        var policy = new CallerTokenChainPolicy(authorPolicy, () -> library, () -> workflowStore, () -> agentStore, grandfather);
        policy.groupStore = () -> groupStore;
        return policy;
    }

    private static String errorOf(ForbiddenException refused) {
        return String.valueOf(((Map<?, ?>) refused.getResponse().getEntity()).get("error"));
    }

    @Nested
    @DisplayName("saving a group")
    class SavingAGroup {

        @Test
        @DisplayName("an editor's group with an administrator's caller-token agent as member is refused, naming it and the policy")
        void editorGroupAroundTokenAgentIsRefused() throws Exception {
            var refused = assertThrows(ForbiddenException.class,
                    () -> policy(false, "eddi-editor").requireMayAssembleGroup(group(agentMember(FORWARDER), agentMember(ADMIN_AGENT))));
            assertTrue(errorOf(refused).contains(ADMIN_AGENT), errorOf(refused));
            assertTrue(errorOf(refused).contains(CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY), errorOf(refused));
        }

        @Test
        @DisplayName("the same group as the moderator, too")
        void tokenAgentAsModeratorIsRefused() throws Exception {
            var group = group(agentMember(FORWARDER));
            group.setModeratorAgentId(ADMIN_AGENT);
            assertThrows(ForbiddenException.class, () -> policy(false, "eddi-editor").requireMayAssembleGroup(group));
        }

        /**
         * The facilitator is a seat like the moderator, but only while it is enabled: a
         * facilitator that is switched off is never consulted.
         */
        @Test
        @DisplayName("and as an enabled facilitator; a facilitator that is switched off holds no seat")
        void tokenAgentAsFacilitatorIsRefusedOnlyWhenEnabled() throws Exception {
            var group = group(agentMember(FORWARDER));
            group.setFacilitator(new AgentGroupConfiguration.FacilitatorConfig(true, ADMIN_AGENT, null, null, 0, null));
            var refused = assertThrows(ForbiddenException.class, () -> policy(false, "eddi-editor").requireMayAssembleGroup(group));
            assertTrue(errorOf(refused).contains(ADMIN_AGENT), errorOf(refused));

            group.setFacilitator(new AgentGroupConfiguration.FacilitatorConfig(false, ADMIN_AGENT, null, null, 0, null));
            assertDoesNotThrow(() -> policy(false, "eddi-editor").requireMayAssembleGroup(group));
        }

        @Test
        @DisplayName("and through a nested group")
        void tokenAgentInANestedGroupIsRefused() throws Exception {
            stubGroup(INNER_GROUP, true, agentMember(ADMIN_AGENT));
            var outer = group(agentMember(FORWARDER), new GroupMember(INNER_GROUP, "inner", 2, null, MemberType.GROUP));
            var refused = assertThrows(ForbiddenException.class, () -> policy(false, "eddi-editor").requireMayAssembleGroup(outer));
            assertTrue(errorOf(refused).contains(INNER_GROUP), errorOf(refused));
        }

        @Test
        @DisplayName("an administrator may, and a group without such a member is open to editors")
        void othersPass() throws Exception {
            assertDoesNotThrow(() -> policy(false, "eddi-admin").requireMayAssembleGroup(group(agentMember(FORWARDER), agentMember(ADMIN_AGENT))));
            assertDoesNotThrow(() -> policy(false, "eddi-editor").requireMayAssembleGroup(group(agentMember(FORWARDER))));
        }
    }

    @Nested
    @DisplayName("running a group's member turns")
    class MemberTurns {

        @Test
        @DisplayName("credentials go to member turns only of a group an author saved")
        void onlyAnAuthorsGroupReleases() throws Exception {
            stubGroup(GROUP, true);
            assertTrue(policy(false).groupReleasesCallerTokens(GROUP));
            stubGroup(GROUP, false);
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP), "an editor's group");
            stubGroup(GROUP, null);
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP), "a group saved before the upgrade");
            assertTrue(policy(true).groupReleasesCallerTokens(GROUP), "unless the opt-out accepts pre-upgrade versions");
            stubGroup(GROUP, false);
            assertFalse(policy(true).groupReleasesCallerTokens(GROUP), "which never covers a false mark");
        }

        /**
         * A group names its members by id: an author's group would otherwise vouch for
         * whatever an editor's member agent became after the group was saved, and that
         * member reads the administrator's member's answer in the transcript.
         */
        @Test
        @DisplayName("every seat must be author-written: members, moderator, nested groups, runtime joiners")
        void coMembersMustBeAuthorWrittenToo() throws Exception {
            markAgent(ADMIN_AGENT, true);
            markAgent(FORWARDER, true);
            stubGroup(GROUP, true, agentMember(ADMIN_AGENT), agentMember(FORWARDER));
            assertTrue(policy(false).groupReleasesCallerTokens(GROUP), "an author's group of author-written agents");

            markAgent(FORWARDER, false);
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP), "an editor re-saved the forwarder after the group was saved");

            markAgent(FORWARDER, true);
            stubGroup(INNER_GROUP, true, agentMember("0000000000000000000000a3"));
            markAgent("0000000000000000000000a3", false);
            stubGroup(GROUP, true, agentMember(ADMIN_AGENT), new GroupMember(INNER_GROUP, "inner", 2, null, MemberType.GROUP));
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP), "a nested group's seat counts too");

            stubGroup(GROUP, true, agentMember(ADMIN_AGENT));
            assertTrue(policy(false).groupReleasesCallerTokens(GROUP, List.of()));
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP, List.of("0000000000000000000000a3")),
                    "an agent that joined at runtime and no author wrote");
        }

        private void markAgent(String id, boolean mark) throws Exception {
            stubAgent(id, List.of());
            agentStore.read(id, 1).setCallerTokenAuthor(mark);
        }

        @Test
        @DisplayName("the moderator's mark alone changes the release decision")
        void moderatorIsJudgedAtRelease() throws Exception {
            markAgent(ADMIN_AGENT, true);
            markAgent(FORWARDER, true);
            stubGroup(GROUP, true, agentMember(ADMIN_AGENT));
            groupStore.read(GROUP, 1).setModeratorAgentId(FORWARDER);
            assertTrue(policy(false).groupReleasesCallerTokens(GROUP), "an author's group with an author-written moderator");

            markAgent(FORWARDER, false);
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP), "the moderator reads every answer: an editor's moderator withholds");
        }

        @Test
        @DisplayName("an enabled facilitator is a seat at release; a facilitator that is switched off is not")
        void facilitatorIsJudgedAtReleaseOnlyWhenEnabled() throws Exception {
            markAgent(ADMIN_AGENT, true);
            markAgent(FORWARDER, false);
            stubGroup(GROUP, true, agentMember(ADMIN_AGENT));
            groupStore.read(GROUP, 1).setFacilitator(new AgentGroupConfiguration.FacilitatorConfig(true, FORWARDER, null, null, 0, null));
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP), "an editor's facilitator that is consulted");

            groupStore.read(GROUP, 1).setFacilitator(new AgentGroupConfiguration.FacilitatorConfig(false, FORWARDER, null, null, 0, null));
            assertTrue(policy(false).groupReleasesCallerTokens(GROUP), "switched off, it takes no turn and reads nothing");

            markAgent(FORWARDER, true);
            groupStore.read(GROUP, 1).setFacilitator(new AgentGroupConfiguration.FacilitatorConfig(true, FORWARDER, null, null, 0, null));
            assertTrue(policy(false).groupReleasesCallerTokens(GROUP), "an author-written facilitator");
        }

        /**
         * A leg executes the configuration it loaded when it started. A version an
         * author saves meanwhile is the current one, and must not vouch for the version
         * the leg still runs.
         */
        @Test
        @DisplayName("a running discussion is judged by the version it executes, and by the current one as well")
        void runningDiscussionIsJudgedByTheVersionItExecutes() throws Exception {
            markAgent(ADMIN_AGENT, true);
            markAgent(FORWARDER, true);
            // The leg started on a version no author saved, seating the forwarder too.
            var executing = group(agentMember(ADMIN_AGENT), agentMember(FORWARDER));
            // An author has saved the group since, without the forwarder.
            stubGroup(GROUP, true, agentMember(ADMIN_AGENT));
            var policy = policy(false);
            assertTrue(policy.groupReleasesCallerTokens(GROUP), "the current version alone would release");

            assertFalse(policy.discussionReleasesCallerTokens(GROUP, executing, List.of()), "the leg runs a version saved before the upgrade");
            executing.setCallerTokenAuthor(false);
            assertFalse(policy.discussionReleasesCallerTokens(GROUP, executing, List.of()), "or one an editor saved");
            executing.setCallerTokenAuthor(true);
            assertTrue(policy.discussionReleasesCallerTokens(GROUP, executing, List.of()), "an author's version, seating author-written agents");

            markAgent(FORWARDER, false);
            assertTrue(policy.groupReleasesCallerTokens(GROUP), "the current version does not seat the forwarder");
            assertFalse(policy.discussionReleasesCallerTokens(GROUP, executing, List.of()), "but the version the leg executes does");
            markAgent(FORWARDER, true);

            assertFalse(policy.discussionReleasesCallerTokens(GROUP, null, List.of()), "which version runs cannot be established");

            stubGroup(GROUP, false, agentMember(ADMIN_AGENT));
            assertFalse(policy.discussionReleasesCallerTokens(GROUP, executing, List.of()), "the current version still counts");

            when(groupStore.getCurrentResourceId(GROUP)).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));
            assertFalse(policy.discussionReleasesCallerTokens(GROUP, executing, List.of()), "and a group deleted mid-run releases nothing");
        }

        @Test
        @DisplayName("a group store failure withholds")
        void storeFailureWithholds() throws Exception {
            when(groupStore.getCurrentResourceId(anyString())).thenThrow(new IllegalStateException("db down"));
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP));
        }

        /**
         * A-d1: a discussion keeps running on the configuration it loaded at its start,
         * so a group deleted between two member turns must not release the next one.
         */
        @Test
        @DisplayName("a group deleted while its discussion runs withholds, and so does a deleted nested group")
        void deletedGroupWithholds() throws Exception {
            markAgent(ADMIN_AGENT, true);
            stubGroup(GROUP, true, agentMember(ADMIN_AGENT));
            assertTrue(policy(false).groupReleasesCallerTokens(GROUP));

            when(groupStore.getCurrentResourceId(GROUP)).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP), "the turn after the delete");

            stubGroup(GROUP, true, agentMember(ADMIN_AGENT), new GroupMember(INNER_GROUP, "inner", 2, null, MemberType.GROUP));
            when(groupStore.getCurrentResourceId(INNER_GROUP)).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));
            assertFalse(policy(false).groupReleasesCallerTokens(GROUP), "a nested group that is gone");
        }

        /**
         * A-d2: the member that speaks is a deployed version. An administrator's clean
         * current version does not vouch for the editor's older one deployed beside it.
         */
        @Test
        @DisplayName("every deployed version of a seat is judged, not only the stored current one")
        void deployedVersionsOfASeatAreJudged() throws Exception {
            markAgent(ADMIN_AGENT, true);
            markAgent(FORWARDER, true);
            stubGroup(GROUP, true, agentMember(ADMIN_AGENT), agentMember(FORWARDER));
            IAgentFactory factory = mock(IAgentFactory.class);
            var policy = policy(false);
            policy.agentFactory = () -> factory;
            assertTrue(policy.groupReleasesCallerTokens(GROUP), "nothing deployed besides the current versions");

            var editorVersion = new AgentConfiguration();
            editorVersion.setCallerTokenAuthor(false);
            when(agentStore.read(FORWARDER, 2)).thenReturn(editorVersion);
            IAgent deployed = mock(IAgent.class);
            when(deployed.getAgentId()).thenReturn(FORWARDER);
            when(deployed.getAgentVersion()).thenReturn(2);
            when(factory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(List.of(deployed));
            assertFalse(policy.groupReleasesCallerTokens(GROUP), "the editor's deployed v2 takes the turn, whatever v1 says");

            editorVersion.setCallerTokenAuthor(true);
            assertTrue(policy.groupReleasesCallerTokens(GROUP));

            when(agentStore.read(FORWARDER, 2)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            assertFalse(policy.groupReleasesCallerTokens(GROUP), "a deployed version that cannot be read is not author-written");
        }

        /**
         * Re-saving and redeploying an agent does not retire the version deployed
         * before it, and that version keeps the group withheld: the startup warning has
         * to name it.
         */
        @Test
        @DisplayName("what withholds a group is named with the version that blocks it")
        void blockersNameTheDeployedVersion() throws Exception {
            markAgent(ADMIN_AGENT, true);
            markAgent(FORWARDER, true);
            stubGroup(GROUP, true, agentMember(ADMIN_AGENT), agentMember(FORWARDER));
            IAgentFactory factory = mock(IAgentFactory.class);
            var policy = policy(false);
            policy.agentFactory = () -> factory;
            assertEquals(List.of(), policy.groupWithholdingBlockers(GROUP), "a group that releases has none");

            var olderVersion = new AgentConfiguration();
            when(agentStore.read(FORWARDER, 3)).thenReturn(olderVersion);
            IAgent deployed = mock(IAgent.class);
            when(deployed.getAgentId()).thenReturn(FORWARDER);
            when(deployed.getAgentVersion()).thenReturn(3);
            when(factory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(List.of(deployed));
            assertEquals(List.of("agent " + FORWARDER + " version 3 (deployed) was saved before the upgrade"),
                    policy.groupWithholdingBlockers(GROUP));

            // Every blocker is listed, not only the first.
            stubGroup(GROUP, false, agentMember(ADMIN_AGENT), agentMember(FORWARDER));
            olderVersion.setCallerTokenAuthor(false);
            assertEquals(List.of("group " + GROUP + " (current version) was saved without an author role",
                    "agent " + FORWARDER + " version 3 (deployed) was saved without an author role"), policy.groupWithholdingBlockers(GROUP));

            when(groupStore.getCurrentResourceId(GROUP)).thenThrow(new IResourceStore.ResourceNotFoundException("deleted"));
            assertEquals(List.of("group " + GROUP + " cannot be found"), policy.groupWithholdingBlockers(GROUP));
        }
    }

    @Nested
    @DisplayName("an agent calling an agent")
    class NestedTurns {

        private final CallerIdentity admin = new CallerIdentity("admin-token", "admin", "https://eddi.example:443",
                Map.of("crm", "secret"));

        @Test
        @DisplayName("a turn started from an editor's pipeline carries no credentials; from an author's it does; outside any it does")
        void nestedTurnFollowsTheCallingChain() throws Exception {
            var policy = policy(false);
            assertSame(admin, policy.forNestedTurn(admin), "a turn a request starts is not nested");

            // The editor's forwarder (false) calling the administrator's agent.
            var forwarder = new AgentConfiguration();
            forwarder.setWorkflows(new ArrayList<>());
            forwarder.setCallerTokenAuthor(false);
            when(agentStore.read(FORWARDER, 3)).thenReturn(forwarder);
            var plain = new WorkflowConfiguration();
            plain.setCallerTokenAuthor(false);
            when(workflowStore.read("0000000000000000000000f9", 1)).thenReturn(plain);
            CallerIdentityContext.bindExecutingChain(new ExecutingChain(FORWARDER, 3, "0000000000000000000000f9", 1));
            CallerIdentity nested = policy.forNestedTurn(admin);
            assertFalse(nested.hasToken());
            assertTrue(nested.connectionCredentials().isEmpty());
            assertEquals("admin", nested.userId(), "the user is still known");

            // An administrator's agent calling it keeps the caller's credentials.
            var authorAgent = new AgentConfiguration();
            authorAgent.setWorkflows(new ArrayList<>());
            authorAgent.setCallerTokenAuthor(true);
            when(agentStore.read(ADMIN_AGENT, 7)).thenReturn(authorAgent);
            var authorWorkflow = new WorkflowConfiguration();
            authorWorkflow.setCallerTokenAuthor(true);
            when(workflowStore.read("0000000000000000000000f8", 1)).thenReturn(authorWorkflow);
            CallerIdentityContext.bindExecutingChain(new ExecutingChain(ADMIN_AGENT, 7, "0000000000000000000000f8", 1));
            assertSame(admin, policy.forNestedTurn(admin));
        }
    }

    @Nested
    @DisplayName("withholding on a thread")
    class Withholding {

        @Test
        @DisplayName("captureOrCurrent hands out no credentials while withheld, even the request's own, and propagate carries it")
        void withheldIdentityHasNoCredentials() throws Exception {
            var context = spy(new CallerIdentityContext(null, null));
            var admin = new CallerIdentity("admin-token", "admin", "https://eddi.example:443", Map.of("crm", "secret"));
            doReturn(admin).when(context).capture();

            assertSame(admin, context.captureOrCurrent());
            AtomicReference<CallerIdentity> onOtherThread = new AtomicReference<>();
            CallerIdentity captured = CallerIdentityContext.withCredentialsWithheldIf(true, () -> {
                context.bind(admin);
                try {
                    Callable<Void> work = context.propagate(() -> {
                        onOtherThread.set(context.current());
                        return null;
                    });
                    var executor = Executors.newSingleThreadExecutor();
                    try {
                        executor.submit(work).get();
                    } finally {
                        executor.shutdownNow();
                    }
                    return context.captureOrCurrent();
                } finally {
                    context.clear();
                }
            });

            assertFalse(captured.hasToken());
            assertTrue(captured.connectionCredentials().isEmpty());
            assertFalse(onOtherThread.get().hasToken(), "a thread dispatched while withheld gets no token either");
            assertFalse(CallerIdentityContext.isCredentialsWithheld(), "and the flag is gone afterwards");
        }

        @Test
        @DisplayName("an inner call cannot lift an outer withholding")
        void innerCallDoesNotLift() throws Exception {
            boolean inner = CallerIdentityContext.withCredentialsWithheldIf(true,
                    () -> CallerIdentityContext.withCredentialsWithheldIf(false, CallerIdentityContext::isCredentialsWithheld));
            assertTrue(inner);
        }
    }
}
