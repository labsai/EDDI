/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.approvals.ApprovalOverview;
import ai.labs.eddi.configs.rag.approvals.ApprovalOverview.State;
import ai.labs.eddi.configs.rag.approvals.ChainFixture;
import ai.labs.eddi.configs.rag.approvals.ChainPart;
import ai.labs.eddi.configs.rag.approvals.ChainUnreadableException;
import ai.labs.eddi.configs.rag.approvals.InMemoryKnowledgeBaseApprovalStore;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApproval;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.ReferringVersions;
import ai.labs.eddi.engine.model.DeploymentPreflight;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.utils.RestUtilities;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static ai.labs.eddi.configs.rag.approvals.ChainFixture.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Who may let an agent answer from a personal knowledge base, what holds an
 * approval, and what everybody is told.
 */
class KnowledgeBaseApprovalEndpointsTest {

    private final ChainFixture chain = new ChainFixture();
    private final InMemoryKnowledgeBaseApprovalStore store = new InMemoryKnowledgeBaseApprovalStore();
    private final IRagStore ragStore = mock(IRagStore.class);
    private final ResourceAccessGuard access = mock(ResourceAccessGuard.class);
    private final IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
    private final IDeploymentStore deployments = mock(IDeploymentStore.class);
    private final SpaceReferenceGuard spaces = mock(SpaceReferenceGuard.class);
    private final SecurityIdentity identity = mock(SecurityIdentity.class);
    private final RagConfiguration knowledgeBase = personal();
    private RestRagStore rest;
    private KnowledgeBaseApprovals approvals;

    @BeforeEach
    void setUp() throws Exception {
        when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(knowledgeBase);
        when(ragStore.getCurrentResourceId(KB)).thenReturn(id(KB, 1));
        when(ragStore.read(KB, 1)).thenReturn(knowledgeBase);
        when(access.hasAccess(anyString(), any())).thenReturn(true);
        when(descriptors.readCurrentDescriptor(anyString())).thenAnswer(call -> {
            var descriptor = new DocumentDescriptor();
            descriptor.setName("name of " + call.getArgument(0));
            return descriptor;
        });
        when(chain.workflowStore.getWorkflowDescriptorsWithRagStep(KB)).thenReturn(List.of());
        when(chain.workflowStore.findWorkflowVersionsReferencing(any())).thenReturn(new ReferringVersions(List.of(id(WORKFLOW, 1)), List.of()));
        when(chain.agentStore.findAgentVersionsListing(any())).thenReturn(new ReferringVersions(List.of(id(AGENT, 1)), List.of()));
        when(deployments.readReadableDeploymentInfos(any())).thenReturn(List.of());

        var ownerGuard = new KnowledgeBaseOwnerGuard();
        ownerGuard.securityIdentity = identity;
        approvals = new KnowledgeBaseApprovals(store, chain.reader, chain.namedValues, ragStore, ownerGuard, descriptors, () -> chain.workflowStore,
                () -> chain.agentStore, () -> deployments, access, spaces, new SimpleMeterRegistry());
        rest = new RestRagStore(ragStore, descriptors, mock(IJsonSchemaCreator.class), access, mock(RagSourceIngestionService.class),
                mock(EmbeddingStoreFactory.class));
        rest.useOwnerGuard(ownerGuard);
        rest.useApprovals(approvals);
        signIn("alice", false);
    }

    private static IResourceStore.IResourceId id(String id, int version) {
        return RestUtilities.extractResourceId(uri("ai.labs.things", id, version));
    }

    private void signIn(String user, boolean admin) {
        Principal principal = () -> user;
        when(identity.getPrincipal()).thenReturn(principal);
        when(access.isAdmin()).thenReturn(admin);
    }

    private boolean approved(int version) {
        return approvals.isApproved(KB, "alice", AGENT, version, null);
    }

    private static String refusal(Executable call) {
        return assertThrows(BadRequestException.class, call).getMessage();
    }

    @Test
    @DisplayName("the owner approves one version, sees it, and takes it back")
    void ownerApprovesAndRevokes() {
        assertFalse(approved(1));
        assertEquals(State.WAITING, rest.readApprovals(KB).agents().getFirst().state());

        assertEquals(State.APPROVED, rest.approveAgent(KB, AGENT, 1, null).state());

        assertTrue(approved(1));
        var listed = rest.readApprovals(KB).agents().getFirst();
        assertEquals(State.APPROVED, listed.state());
        assertEquals("name of " + AGENT, listed.name());
        assertEquals(2, listed.destinations().size());

        assertEquals(204, rest.revokeAgentApproval(KB, AGENT, 1).getStatus());
        assertFalse(approved(1));
    }

    @Test
    @DisplayName("nobody else approves: not an editor, not an administrator, not without a sign-in")
    void onlyTheOwnerApproves() {
        signIn("bob", false);
        assertThrows(ForbiddenException.class, () -> rest.approveAgent(KB, AGENT, 1, null));
        signIn("root", true);
        String message = assertThrows(ForbiddenException.class, () -> rest.approveAgent(KB, AGENT, 1, null)).getMessage();
        assertTrue(message.contains("Only the person who created this knowledge base"), message);
        when(identity.isAnonymous()).thenReturn(true);
        assertThrows(ForbiddenException.class, () -> rest.approveAgent(KB, AGENT, 1, null));
        assertFalse(approved(1));
    }

    @Test
    @DisplayName("an administrator sees the approvals and takes one back; an editor does neither")
    void administratorsRevoke() {
        rest.approveAgent(KB, AGENT, 1, null);
        signIn("bob", false);
        assertThrows(ForbiddenException.class, () -> rest.readApprovals(KB));
        assertThrows(ForbiddenException.class, () -> rest.revokeAgentApproval(KB, AGENT, 1));
        assertTrue(approved(1));

        signIn("root", true);
        assertEquals(1, rest.readApprovals(KB).agents().size());
        assertFalse(rest.readApprovals(KB).mayApprove());
        rest.revokeAgentApproval(KB, AGENT, null);
        assertFalse(approved(1));
    }

    @Test
    @DisplayName("an approval holds for a later version that does the same, and not for one that does not")
    void holdsForTheSameContent() {
        rest.approveAgent(KB, AGENT, 1, null);
        chain.put(LLM, 2, llm(parameters()));
        chain.put(WORKFLOW, 2, workflow(2, 1, 1));
        chain.put(AGENT, 2, agent(2));
        assertTrue(approved(2));

        chain.put(LLM, 3, llmWith("baseUrl", "https://elsewhere.example.com"));
        chain.put(WORKFLOW, 3, workflow(3, 1, 1));
        chain.put(AGENT, 3, agent(3));
        assertFalse(approved(3));

        when(chain.agentStore.findAgentVersionsListing(any())).thenReturn(new ReferringVersions(List.of(id(AGENT, 3)), List.of()));
        var listed = rest.readApprovals(KB).agents().getFirst();
        assertEquals(State.CHANGED, listed.state());
        assertEquals(1, listed.approvedVersion());
        assertEquals(List.of(ChainPart.MODEL_ADDRESS), listed.changes());
    }

    @Test
    @DisplayName("taking back a version that was approved through an earlier one works")
    void revokesWhatCoversTheVersion() {
        rest.approveAgent(KB, AGENT, 1, null);
        chain.put(AGENT, 2, agent(1));
        assertTrue(approved(2));
        rest.revokeAgentApproval(KB, AGENT, 2);
        assertFalse(approved(2));
        assertFalse(approved(1));
    }

    @Test
    @DisplayName("taking back one that can no longer be read takes back every approval of the agent")
    void revokesEverythingWhenItCannotTell() {
        rest.approveAgent(KB, AGENT, 1, null);
        chain.documents.remove(API + "#1");
        rest.revokeAgentApproval(KB, AGENT, 2);
        chain.put(API, 1, apiCalls("https://api.example.com"));
        assertFalse(approved(1));
    }

    @Test
    @DisplayName("a version that others could change later is refused, with what to do")
    void refusesWhatCouldChange() {
        for (String unnamed : List.of("{vars}", "{#each snippets}{it}{/each}", "{vars.get(context.a)}")) {
            chain.put(LLM, 1, llmWith("systemMessage", "Be " + unnamed));
            String message = refusal(() -> rest.approveAgent(KB, AGENT, 1, null));
            assertTrue(message.startsWith("This agent version has the expression {"), message);
            assertTrue(message.contains("in the language-model configuration 'name of " + LLM + "'"), message);
            assertTrue(message.contains("Name what it should read") && message.contains("\\{"), message);
        }
        chain.put(LLM, 1, llmWith("baseUrl", "${vars:url}"));
        assertTrue(refusal(() -> rest.approveAgent(KB, AGENT, 1, null)).contains("names vars.url in"));
        chain.put(LLM, 1, llmWith("baseUrl", "{properties.url}"));
        String message = refusal(() -> rest.approveAgent(KB, AGENT, 1, null));
        assertTrue(message.contains("'baseUrl'") && message.contains("Write the value out"), message);
        assertFalse(approved(1));
    }

    @Test
    void refusesWhatCannotBeReadOrDoesNotApply() {
        assertThrows(NotFoundException.class, () -> rest.approveAgent(KB, AGENT, 9, null));
        assertTrue(refusal(() -> rest.approveAgent(KB, AGENT, null, null)).contains("agentVersion"));

        doThrow(new ForbiddenException("no")).when(access).requireAccess(eq(AGENT), eq(AccessLevel.VIEW), anyString());
        assertThrows(ForbiddenException.class, () -> rest.approveAgent(KB, AGENT, 1, null));
        doReturn(AccessLevel.VIEW).when(access).requireAccess(eq(AGENT), eq(AccessLevel.VIEW), anyString());

        chain.documents.remove(API + "#1");
        assertTrue(refusal(() -> rest.approveAgent(KB, AGENT, 1, null)).contains("cannot be read"));

        chain.put(API, 1, apiCalls("https://api.example.com"));
        chain.put(AGENT, 1, new AgentConfiguration());
        assertTrue(refusal(() -> rest.approveAgent(KB, AGENT, 1, null)).contains("does not use this knowledge base"));

        knowledgeBase.setAudience(null);
        assertTrue(refusal(() -> rest.approveAgent(KB, AGENT, 1, null)).contains("answers every user"));
        assertTrue(refusal(() -> rest.readApprovals(KB)).contains("answers every user"));
    }

    @Test
    @DisplayName("lists deployed older versions, approved agents that no longer use it, and counts what the caller may not open")
    void overviewIsComplete() throws Exception {
        rest.approveAgent(KB, AGENT, 1, null);
        var deployed = new DeploymentInfo();
        deployed.setAgentId(AGENT);
        deployed.setAgentVersion(1);
        when(deployments.readReadableDeploymentInfos(any())).thenReturn(List.of(deployed));
        chain.put(AGENT, 3, agent(1));
        String hidden = "999999999999999999999999";
        when(access.hasAccess(eq(hidden), any())).thenReturn(false);
        when(chain.agentStore.findAgentVersionsListing(any()))
                .thenReturn(new ReferringVersions(List.of(id(AGENT, 3), id(hidden, 1)), List.of(id(AGENT, 1), id(AGENT, 2))));

        ApprovalOverview overview = rest.readApprovals(KB);
        assertEquals(List.of(3, 1), overview.agents().stream().map(ApprovalOverview.AgentApproval::version).toList());
        assertTrue(overview.agents().getLast().deployed());
        assertEquals(1, overview.notShown());
        assertTrue(overview.mayApprove());
        assertFalse(overview.more());

        when(access.hasAccess(eq(AGENT), any())).thenReturn(false);
        var closed = rest.readApprovals(KB).agents().getFirst();
        assertEquals(State.APPROVED, closed.state());
        assertNull(closed.name());
        assertEquals(List.of(), closed.destinations());

        when(chain.agentStore.findAgentVersionsListing(any())).thenReturn(ReferringVersions.none());
        assertEquals(State.UNUSED, rest.readApprovals(KB).agents().getFirst().state());
    }

    @Test
    void theOverviewIsBounded() {
        List<IResourceStore.IResourceId> many = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            many.add(id("%024x".formatted(i + 1), 1));
        }
        when(chain.agentStore.findAgentVersionsListing(any())).thenReturn(new ReferringVersions(many, List.of()));
        ApprovalOverview overview = rest.readApprovals(KB);
        assertEquals(50, overview.agents().size());
        assertTrue(overview.more());
        // None of them can be read: said, not left out.
        assertTrue(overview.agents().getFirst().problem().contains("cannot be read"));
    }

    @Test
    @DisplayName("an agent that cannot be followed to its end is listed with what to do, and the others are listed as they are")
    void oneUnreadableAgentDoesNotSpoilTheOthers() {
        String deep = "888888888888888888888888";
        for (int i = 1; i <= 1_900; i++) {
            chain.put("%024x".formatted(i), 1, Map.of("next", uri("ai.labs.parser", "%024x".formatted(i + 1), 1).toString()));
        }
        var workflow = workflow(1, 1, 1);
        workflow.getWorkflowSteps().add(step("ai.labs.parser", uri("ai.labs.parser", "%024x".formatted(1), 1)));
        chain.put(WORKFLOW, 7, workflow);
        chain.put(deep, 1, agent(7));
        when(chain.agentStore.findAgentVersionsListing(any()))
                .thenReturn(new ReferringVersions(List.of(id(deep, 1), id(AGENT, 1)), List.of()));

        var overview = rest.readApprovals(KB).agents();
        assertEquals(2, overview.size());
        for (var agent : overview) {
            assertEquals(State.WAITING, agent.state());
            assertEquals(agent.agentId().equals(deep), agent.problem() != null, agent.agentId());
        }
        assertFalse(approvals.isApproved(KB, "alice", AGENT, 1, null));
        assertThrows(ChainUnreadableException.class, () -> approvals.isApproved(KB, "alice", deep, 1, null));
        assertTrue(refusal(() -> rest.approveAgent(KB, deep, 1, null)).contains("10"));
    }

    @Test
    @DisplayName("the version asked for is listed although it is neither current nor deployed, and can be approved with what was seen")
    void listsTheVersionAskedFor() throws Exception {
        chain.put(AGENT, 2, agent(1));
        when(chain.agentStore.findAgentVersionsListing(any())).thenReturn(new ReferringVersions(List.of(id(AGENT, 2)), List.of(id(AGENT, 1))));
        when(chain.agentStore.getCurrentResourceId(AGENT)).thenReturn(id(AGENT, 2));
        assertEquals(List.of(2), versionsOf(rest.readApprovals(KB)));

        ApprovalOverview overview = rest.readApprovals(KB, AGENT, 1);
        assertEquals(List.of(2, 1), versionsOf(overview));
        var asked = overview.agents().getLast();
        assertFalse(asked.current() || asked.deployed());
        assertEquals(2, asked.destinations().size());
        assertEquals(State.APPROVED, rest.approveAgent(KB, AGENT, 1, asked.seen()).state());

        assertEquals(List.of(2), versionsOf(rest.readApprovals(KB, AGENT, 2)));
    }

    private static List<Integer> versionsOf(ApprovalOverview overview) {
        return overview.agents().stream().map(ApprovalOverview.AgentApproval::version).toList();
    }

    @Test
    @DisplayName("the version asked for is among the fifty of a knowledge base with more agents")
    void theVersionAskedForIsNotCutOff() {
        List<IResourceStore.IResourceId> many = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            many.add(id("%024x".formatted(i + 1), 1));
        }
        many.add(id(AGENT, 1));
        when(chain.agentStore.findAgentVersionsListing(any())).thenReturn(new ReferringVersions(many, List.of()));
        ApprovalOverview overview = rest.readApprovals(KB, AGENT, 1);
        assertEquals(50, overview.agents().size());
        assertTrue(overview.more());
        assertTrue(overview.agents().stream().anyMatch(agent -> AGENT.equals(agent.agentId()) && agent.current() && agent.seen() != null));
    }

    @Test
    @DisplayName("an agent that is unknown, closed to the caller or does not use the knowledge base changes nothing in the answer")
    void saysNothingAboutOtherAgents() throws Exception {
        String other = "999999999999999999999999";
        ApprovalOverview without = rest.readApprovals(KB);
        assertEquals(without, rest.readApprovals(KB, other, 1));
        assertEquals(without, rest.readApprovals(KB, AGENT, 9));
        assertEquals(without, rest.readApprovals(KB, AGENT, 0));
        assertEquals(without, rest.readApprovals(KB, AGENT, null));
        assertEquals(without, rest.readApprovals(KB, null, 1));

        chain.put(other, 1, new AgentConfiguration());
        assertEquals(without, rest.readApprovals(KB, other, 1));

        chain.put(other, 2, agent(1));
        when(access.hasAccess(eq(other), any())).thenReturn(false);
        assertEquals(without, rest.readApprovals(KB, other, 2));
        when(access.hasAccess(eq(other), any())).thenReturn(true);
        assertEquals(2, rest.readApprovals(KB, other, 2).agents().size());

        signIn("bob", false);
        assertThrows(ForbiddenException.class, () -> rest.readApprovals(KB, AGENT, 1));
    }

    @Test
    @DisplayName("the version asked for that cannot be read just now is a failure that passes; one with a missing part says so")
    void theVersionAskedForCannotBeRead() throws Exception {
        chain.put(LLM, 1, llmWith("systemMessage", "For {vars.company}"));
        when(chain.variableResolver.getTemplateData(anyString())).thenThrow(new IllegalStateException("down"));
        assertThrows(ServiceUnavailableException.class, () -> rest.readApprovals(KB, AGENT, 1));

        chain.put(LLM, 1, llm(parameters()));
        chain.documents.remove(API + "#1");
        chain.put(AGENT, 2, agent(1));
        var asked = rest.readApprovals(KB, AGENT, 2).agents().stream().filter(agent -> agent.version() == 2).findFirst().orElseThrow();
        assertTrue(asked.problem().contains("cannot be read"), asked.problem());
        assertNull(asked.seen());
    }

    @Test
    @DisplayName("whoever saves or deploys is told: the owner to approve, anybody else whom to ask")
    void noticesNameWhoCanAct() {
        DeploymentPreflight.Notice own = approvals.notices(AGENT, 1).getFirst();
        assertEquals(KnowledgeBaseApprovals.NEEDS_APPROVAL, own.code());
        assertFalse(own.blocking());
        assertEquals(new DeploymentPreflight.PersonalKnowledgeBase(KB, "Notes", true, true), own.knowledgeBase());
        assertTrue(own.message().startsWith("Your personal knowledge base 'Notes'"), own.message());

        signIn("bob", false);
        when(access.hasAccess(eq(KB), any())).thenReturn(false);
        DeploymentPreflight.Notice other = approvals.notices(AGENT, 1).getFirst();
        assertFalse(other.knowledgeBase().mine());
        assertEquals(KB, other.knowledgeBase().name());
        assertFalse(other.message().contains("alice"), other.message());
        assertTrue(other.message().contains("PUT /ragstore/rags/" + KB + "/approvals/" + AGENT + "?agentVersion=1"), other.message());

        signIn("alice", false);
        rest.approveAgent(KB, AGENT, 1, null);
        assertEquals(List.of(), approvals.notices(AGENT, 1));
        assertEquals(List.of(), approvals.notices(AGENT, 9));
        assertEquals(List.of(), approvals.notices(AGENT, null));
    }

    @Test
    @DisplayName("an agent without a personal knowledge base is not read as a whole for a notice")
    void noticesReadNoMoreThanNeeded() throws Exception {
        chain.put(KB, 1, new RagConfiguration());
        assertEquals(List.of(), approvals.notices(AGENT, 1));
        verify(chain.library, never()).getResource(argThat(uri -> !uri.toString().contains(KB)), any());

        var workflow = workflow(1, 1, 1);
        workflow.getWorkflowSteps().removeFirst();
        chain.put(WORKFLOW, 1, workflow);
        clearInvocations(chain.library);
        assertEquals(List.of(), approvals.notices(AGENT, 1));
        verifyNoInteractions(chain.library);
    }

    @Test
    @DisplayName("one that cannot be read is not read again at once, and approving looks again")
    void unreadableForAMoment() throws Exception {
        Object api = chain.documents.remove(API + "#1");
        assertThrows(ChainUnreadableException.class, () -> approved(1));
        int reads = mockingDetails(chain.agentStore).getInvocations().size();
        for (int i = 0; i < 5; i++) {
            assertThrows(ChainUnreadableException.class, () -> approved(1));
        }
        assertEquals(reads, mockingDetails(chain.agentStore).getInvocations().size());

        chain.put(API, 1, api);
        rest.approveAgent(KB, AGENT, 1, null);
        assertTrue(approved(1));
        assertTrue(KnowledgeBaseApprovals.KEPT_UNREADABLE.compareTo(Duration.ofMinutes(1)) <= 0);
    }

    @Test
    @DisplayName("a failure that passes by itself is not kept")
    void aFailureThatPasses() {
        rest.approveAgent(KB, AGENT, 1, null);
        chain.put(AGENT, 2, agent(1));
        Object api = chain.documents.get(API + "#1");
        chain.put(API, 1, new IllegalStateException("the database is not there"));
        assertThrows(RuntimeException.class, () -> approved(2));
        chain.put(API, 1, api);
        assertTrue(approved(2));
    }

    @Test
    @DisplayName("what a variable of a workspace closed to the caller holds changes nothing they are shown")
    void variablesOfAnotherWorkspace() throws Exception {
        String tenant = "space-abc";
        Map<String, Object> theirs = new HashMap<>(Map.of("model", "first"));
        when(chain.variableResolver.getTemplateData(tenant)).thenAnswer(call -> Map.copyOf(theirs));
        var parameters = parameters();
        parameters.put("modelName", "${vars:" + tenant + "/model}");
        chain.put(LLM, 1, llm(parameters));
        rest.approveAgent(KB, AGENT, 1, null);
        assertEquals(State.APPROVED, rest.readApprovals(KB).agents().getFirst().state());

        when(spaces.spacesClosedToCaller(Set.of(tenant))).thenReturn(List.of(tenant));
        var before = rest.readApprovals(KB).agents().getFirst();
        String notice = approvals.notices(AGENT, 1).getFirst().message();
        String refused = refusal(() -> rest.approveAgent(KB, AGENT, 1, "seen"));
        theirs.put("model", "second");
        assertEquals(before, rest.readApprovals(KB).agents().getFirst());
        assertEquals(notice, approvals.notices(AGENT, 1).getFirst().message());
        assertEquals(refused, refusal(() -> rest.approveAgent(KB, AGENT, 1, "seen")));

        assertNull(before.seen());
        assertEquals(List.of(), before.destinations());
        assertTrue(notice.contains("only with your approval") && !notice.contains("is not searched"), notice);

        signIn("bob", false);
        when(access.hasAccess(eq(KB), any())).thenReturn(false);
        String others = approvals.notices(AGENT, 1).getFirst().message();
        assertTrue(others.contains("only with its owner's approval") && !others.contains("you cannot approve"), others);
        assertTrue(before.problem().contains("not a member of (" + tenant + ")") && before.problem().contains("Take it back"), before.problem());
    }

    @Test
    @DisplayName("when many agents are read, who looks or approves is told to try again, a question goes on, a take-back takes all")
    void manyReadsAtATime() throws Exception {
        rest.approveAgent(KB, AGENT, 1, null);
        chain.put(LLM, 3, llm(Map.of("systemMessage", "Another one")));
        chain.put(WORKFLOW, 3, workflow(3, 1, 1));
        chain.put(AGENT, 3, agent(3));
        rest.approveAgent(KB, AGENT, 3, null);
        chain.put(AGENT, 2, agent(1));
        when(chain.agentStore.getCurrentResourceId(AGENT)).thenReturn(id(AGENT, 2));
        var started = new CountDownLatch(4);
        var end = new CountDownLatch(1);
        for (int version = 11; version <= 14; version++) {
            doAnswer(call -> {
                started.countDown();
                end.await();
                return agent(1);
            }).when(chain.agentStore).read(AGENT, version);
        }
        try (var others = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int version = 11; version <= 14; version++) {
                    int one = version;
                    others.submit(() -> approvals.isApproved(KB, "user" + one, AGENT, one, null));
                }
                assertTrue(started.await(10, TimeUnit.SECONDS));

                assertThrows(ServiceUnavailableException.class, () -> rest.approveAgent(KB, AGENT, 2, null));
                assertTrue(assertThrows(ServiceUnavailableException.class, () -> rest.readApprovals(KB, AGENT, 2)).getMessage()
                        .contains("Try again"));
                assertTrue(approved(2));
                rest.revokeAgentApproval(KB, AGENT, 1);
                assertFalse(approved(1));
                assertFalse(approved(3));
            } finally {
                end.countDown();
            }
        }
        rest.approveAgent(KB, AGENT, 2, null);
        assertTrue(approved(2));
    }

    @Test
    @DisplayName("one person does not take every turn: the others still read")
    void readsOfOnePerson() throws Exception {
        rest.approveAgent(KB, AGENT, 1, null);
        chain.put(AGENT, 2, agent(1));
        var started = new CountDownLatch(4);
        var end = new CountDownLatch(1);
        for (int version = 11; version <= 14; version++) {
            doAnswer(call -> {
                started.countDown();
                end.await();
                return agent(1);
            }).when(chain.agentStore).read(AGENT, version);
        }
        try (var several = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int version = 11; version <= 14; version++) {
                    int one = version;
                    several.submit(() -> approved(one));
                }
                assertTrue(started.await(10, TimeUnit.SECONDS));

                assertThrows(ServiceUnavailableException.class, () -> rest.approveAgent(KB, AGENT, 2, null));
                signIn("root", true);
                assertEquals(1, rest.readApprovals(KB, AGENT, 2).agents().stream().filter(one -> one.version() == 2).count());
            } finally {
                end.countDown();
            }
        }
    }

    @Test
    void aFailingStoreIsNoApproval() {
        chain.put(AGENT, 1, new IllegalStateException("down"));
        assertThrows(RuntimeException.class, () -> approved(1));
        assertFalse(approvals.isApproved(KB, null, AGENT, 1, null));
        assertFalse(approvals.isApproved(KB, "alice", AGENT, null, null));
    }

    @Test
    @DisplayName("deleting the knowledge base for good removes its approvals; a soft delete keeps them")
    void approvalsGoWithTheKnowledgeBase() throws Exception {
        rest.approveAgent(KB, AGENT, 1, null);
        approvals.forgetKnowledgeBase("other");
        assertTrue(approved(1));
        doAnswer(call -> {
            when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            return null;
        }).when(ragStore).deleteAllPermanently(KB);
        rest.deleteRag(KB, 1, true, false);
        assertEquals(0, store.findByOwner("alice", 10).size());
    }

    @Test
    @DisplayName("nothing is deleted for good while the approvals cannot be removed, and a refused delete leaves them")
    void approvalsGoFirst() throws Exception {
        rest.approveAgent(KB, AGENT, 1, null);
        when(ragStore.getCurrentResourceId(KB)).thenReturn(id(KB, 2));
        var stale = assertThrows(WebApplicationException.class, () -> rest.deleteRag(KB, 1, true, true));
        assertEquals(409, stale.getResponse().getStatus());
        when(ragStore.getCurrentResourceId(KB)).thenReturn(id(KB, 1));
        assertTrue(approved(1));

        store.failing = true;
        String message = assertThrows(ServiceUnavailableException.class, () -> rest.deleteRag(KB, 1, true, false)).getMessage();
        assertTrue(message.contains("Nothing was deleted") && message.contains("Repeat"), message);
        verify(ragStore, never()).delete(any(), any());
        verify(ragStore, never()).deleteAllPermanently(any());
        store.failing = false;
        assertTrue(approved(1));
    }

    @Test
    @DisplayName("an approval that is stored while the knowledge base goes to nobody, or goes away, is removed again")
    void approvingWhileItIsErased() throws Exception {
        store.afterApprove = () -> knowledgeBase.setOwner(KnowledgeBaseAudience.beingErased("alice"));
        String message = assertThrows(NotFoundException.class, () -> rest.approveAgent(KB, AGENT, 1, null)).getMessage();
        assertTrue(message.contains("nothing was approved"), message);
        assertEquals(List.of(), store.findByOwner("alice", 10));

        knowledgeBase.setOwner("alice");
        store.afterApprove = () -> knowledgeBase.setAudience(null);
        refusal(() -> rest.approveAgent(KB, AGENT, 1, null));
        assertEquals(List.of(), store.findByOwner("alice", 10));

        knowledgeBase.setAudience(KnowledgeBaseAudience.OWNER);
        store.afterApprove = () -> currentIs(new IResourceStore.ResourceNotFoundException("gone"));
        assertThrows(NotFoundException.class, () -> rest.approveAgent(KB, AGENT, 1, null));
        assertEquals(List.of(), store.findByOwner("alice", 10));
    }

    private void currentIs(Exception failure) {
        try {
            doThrow(failure).when(ragStore).getCurrentResourceId(KB);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("nor does one stay when the knowledge base cannot be read once more")
    void approvingWhileItCannotBeRead() {
        store.afterApprove = () -> currentIs(new IllegalStateException("down"));
        String message = assertThrows(ServiceUnavailableException.class, () -> rest.approveAgent(KB, AGENT, 1, null)).getMessage();
        assertTrue(message.contains("nothing was approved"), message);
        assertEquals(List.of(), store.findByOwner("alice", 10));

        store.afterApprove = () -> {
            currentIs(new IllegalStateException("down"));
            store.failing = true;
        };
        doReturnCurrent();
        message = assertThrows(ServiceUnavailableException.class, () -> rest.approveAgent(KB, AGENT, 1, null)).getMessage();
        assertTrue(message.contains("could not be removed again"), message);
    }

    @Test
    @DisplayName("and another version with the same content stays approved")
    void anotherVersionStaysApproved() {
        chain.put(AGENT, 3, agent(1));
        chain.put(AGENT, 5, agent(1));
        rest.approveAgent(KB, AGENT, 3, null);
        store.afterApprove = () -> currentIs(new IllegalStateException("down"));

        assertThrows(ServiceUnavailableException.class, () -> rest.approveAgent(KB, AGENT, 5, null));

        assertEquals(List.of(3), store.findByOwner("alice", 10).stream().map(KnowledgeBaseApproval::agentVersion).toList());
        assertTrue(approved(3));
    }

    private void doReturnCurrent() {
        try {
            doReturn(id(KB, 1)).when(ragStore).getCurrentResourceId(KB);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("an approved version is shown as approved when more approvals are stored than are read")
    void approvedAmongMoreThanAreRead() throws Exception {
        rest.approveAgent(KB, AGENT, 1, null);
        Instant later = Instant.now().plusSeconds(60);
        for (int i = 1; i < 1_000; i++) {
            store.approve(new KnowledgeBaseApproval(KB, "alice", "other", i, "digest " + i, "", later));
        }
        assertEquals(State.APPROVED, stateOf(AGENT));
        assertEquals(0, store.asked);

        store.approve(new KnowledgeBaseApproval(KB, "alice", "other", 1_000, "digest", "", later));
        assertEquals(State.APPROVED, stateOf(AGENT));
        assertEquals(1, store.asked);
        store.revokeAgent(KB, "alice", AGENT);
        assertEquals(State.WAITING, stateOf(AGENT));
    }

    private State stateOf(String agentId) {
        return rest.readApprovals(KB).agents().stream().filter(agent -> agent.agentId().equals(agentId)).findFirst().orElseThrow().state();
    }

    @Test
    @DisplayName("what a search went by is told, and stops counting when it is replaced or taken back")
    void theApprovalsASearchWentBy() {
        chain.put(LLM, 1, llmWith("systemMessage", "Be {snippets.tone}"));
        chain.put(AGENT, 2, agent(1));
        chain.snippets.put("tone", "kind");
        rest.approveAgent(KB, AGENT, 1, null);
        assertEquals(1, approvals.approvedBy(KB, "alice", AGENT, 1, null).size());
        chain.snippets.put("tone", "short");
        rest.approveAgent(KB, AGENT, 2, null);

        List<String> digests = approvals.approvedBy(KB, "alice", AGENT, 1, Map.of("snippets", Map.of("tone", "kind")));
        assertEquals(2, digests.size());
        assertFalse(digests.toString().contains("kind"));
        assertTrue(approvals.isStillApproved(KB, "alice", AGENT, digests));
        assertFalse(approvals.isStillApproved(KB, "bob", AGENT, digests));
        assertFalse(approvals.isStillApproved(KB, "alice", AGENT, List.of()));

        rest.approveAgent(KB, AGENT, 1, null);
        assertTrue(approved(1));
        assertFalse(approvals.isStillApproved(KB, "alice", AGENT, digests));
    }

    @Test
    @DisplayName("names the personal knowledge bases an agent is not approved for, and blocks no agent without one")
    void namesWhatIsNotApproved() throws Exception {
        assertEquals(List.of("Notes"), approvals.notApprovedFor(AGENT, 1, "alice", null));
        rest.approveAgent(KB, AGENT, 1, null);
        assertEquals(List.of(), approvals.notApprovedFor(AGENT, 1, "alice", null));
        when(ragStore.readNewestIncludingDeleted(KB)).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertThrows(RuntimeException.class, () -> approvals.notApprovedFor(AGENT, 1, "alice", null));

        chain.put(AGENT, 5, new AgentConfiguration());
        assertEquals(List.of(), approvals.notApprovedFor(AGENT, 5, "alice", null));
        assertThrows(RuntimeException.class, () -> approvals.notApprovedFor(AGENT, null, "alice", null));
        chain.put(AGENT, 6, new IllegalStateException("down"));
        assertThrows(RuntimeException.class, () -> approvals.notApprovedFor(AGENT, 6, "alice", null));
    }

    @Test
    @DisplayName("an agent written in a way that cannot be read is not taken for one without a personal knowledge base")
    void anUnreadableAgentIsNotOneWithout() {
        chain.put(AGENT, 7, new IllegalArgumentException("written in a way that cannot be read"));

        // Never approved: a variable is resolved as before, because nothing was found.
        assertEquals(Optional.empty(), approvals.variableNotNamed(AGENT, 7, "alice", List.of("${vars:region}")));
        // But an earlier release searched without asking; also when it is known
        // already.
        assertThrows(ChainUnreadableException.class, () -> approvals.notApprovedFor(AGENT, 7, "alice", null));
        assertThrows(ChainUnreadableException.class, () -> approvals.notApprovedFor(AGENT, 7, "alice", null));
    }

    private ApprovalOverview.AgentApproval listed() throws Exception {
        return rest.readApprovals(KB).agents().getFirst();
    }

    @Test
    @DisplayName("an approval covers what the named snippets and variables hold, and says which one changed")
    void coversTheValues() throws Exception {
        chain.put(LLM, 1, llmWith("systemMessage", "Be {snippets.tone} for {vars.company}"));
        chain.snippets.put("tone", "kind");
        chain.variables.put("company", "Example");
        rest.approveAgent(KB, AGENT, 1, null);
        assertTrue(approved(1));

        chain.snippets.put("unused", "anything");
        assertTrue(approved(1));

        chain.snippets.put("tone", "a secret tone");
        assertFalse(approved(1));
        assertEquals(State.CHANGED, listed().state());
        assertEquals(List.of(ChainPart.SNIPPETS_AND_VARIABLES), listed().changes());
        assertEquals(List.of("snippets.tone"), listed().changedValues());
        assertFalse(store.findByOwner("alice", 10).toString().contains("Example"));

        chain.snippets.remove("tone");
        assertFalse(approved(1));
        chain.snippets.put("tone", "kind");
        assertTrue(approved(1));

        chain.variables.put("company", "Other");
        assertEquals(List.of("vars.company"), listed().changedValues());
        rest.approveAgent(KB, AGENT, 1, null);
        assertTrue(approved(1));
    }

    @Test
    @DisplayName("the values a turn has rendered have to be approved, and so have the current ones")
    void coversWhatTheTurnRendered() {
        chain.put(LLM, 1, llmWith("systemMessage", "Be {snippets.tone}"));
        chain.snippets.put("tone", "kind");
        rest.approveAgent(KB, AGENT, 1, null);

        assertTrue(approvals.isApproved(KB, "alice", AGENT, 1, Map.of("snippets", Map.of("tone", "kind", "other", "x"))));
        assertFalse(approvals.isApproved(KB, "alice", AGENT, 1, Map.of("snippets", Map.of("tone", "rude"))));
        assertFalse(approvals.isApproved(KB, "alice", AGENT, 1, Map.of()));
        chain.snippets.put("tone", "rude");
        assertFalse(approvals.isApproved(KB, "alice", AGENT, 1, Map.of("snippets", Map.of("tone", "kind"))));
    }

    @Test
    @DisplayName("what is taken back stays taken back when a value returns to what it was")
    void revokesWhateverTheValuesAre() {
        chain.put(LLM, 1, llmWith("systemMessage", "Be {snippets.tone}"));
        chain.put(AGENT, 2, agent(1));
        chain.snippets.put("tone", "kind");
        rest.approveAgent(KB, AGENT, 1, null);
        chain.snippets.put("tone", "rude");
        rest.approveAgent(KB, AGENT, 2, null);

        rest.revokeAgentApproval(KB, AGENT, 2);
        assertFalse(approved(2));
        chain.snippets.put("tone", "kind");
        assertFalse(approved(2));
        assertFalse(approved(1));
    }

    @Test
    @DisplayName("values that cannot be read are no approval, and nothing is approved")
    void unreadableValues() {
        chain.put(LLM, 1, llmWith("systemMessage", "For {vars.company}"));
        rest.approveAgent(KB, AGENT, 1, null);
        when(chain.variableResolver.getTemplateData(anyString())).thenThrow(new IllegalStateException("down"));
        assertThrows(RuntimeException.class, () -> approved(1));
        assertThrows(ServiceUnavailableException.class, () -> rest.approveAgent(KB, AGENT, 1, null));
    }

    @Test
    @DisplayName("what changed between looking and approving is not approved")
    void approvesWhatWasSeen() throws Exception {
        chain.put(LLM, 1, llmWith("baseUrl", "${vars:url}"));
        chain.variables.put("url", "https://one.example.com");
        String seen = listed().seen();
        chain.variables.put("url", "https://two.example.com");
        var refused = assertThrows(ClientErrorException.class, () -> rest.approveAgent(KB, AGENT, 1, seen));
        assertEquals(409, refused.getResponse().getStatus());
        assertFalse(approved(1));
        rest.approveAgent(KB, AGENT, 1, listed().seen());
        assertTrue(approved(1));
    }
}
