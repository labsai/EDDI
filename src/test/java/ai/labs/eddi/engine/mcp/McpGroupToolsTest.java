/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnOriginTestSupport;
import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.IRestAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.templates.GroupTemplateService;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IRestGroupConversation;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;

import java.security.Principal;
import io.smallrye.common.annotation.NonBlocking;
import io.smallrye.common.annotation.Blocking;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link McpGroupTools} — MCP tools for group management and
 * discussion orchestration.
 */
class McpGroupToolsTest {

    private IRestAgentGroupStore groupStore;
    private IGroupConversationService groupConversationService;
    private IJsonSerialization jsonSerialization;
    private IGroupWorkspaceStore workspaceStore;
    private ResourceAccessGuard resourceAccessGuard;
    private McpGroupTools tools;

    private static GroupTemplateService templateService() {
        var service = new GroupTemplateService(
                new ObjectMapper());
        service.loadTemplates();
        return service;
    }

    @BeforeEach
    void setUp() throws Exception {
        groupStore = mock(IRestAgentGroupStore.class);
        groupConversationService = mock(IGroupConversationService.class);
        jsonSerialization = mock(IJsonSerialization.class);
        workspaceStore = mock(IGroupWorkspaceStore.class);
        // Permissive by default, as workspaces-off is: the group gate has its own
        // tests.
        resourceAccessGuard = mock(ResourceAccessGuard.class);
        lenient().when(resourceAccessGuard.hasAccess(any(), any())).thenReturn(true);
        lenient().when(jsonSerialization.serialize(any())).thenReturn("{}");

        var mockIdentity = mock(SecurityIdentity.class);
        lenient().when(mockIdentity.isAnonymous()).thenReturn(true);
        // authorization disabled — OwnershipValidator's checks are no-ops, matching the
        // pre-existing tests. Ownership enforcement is covered separately below.
        tools = new McpGroupTools(groupStore, groupConversationService, jsonSerialization, strictConfigurationParser(),
                mockIdentity, new OwnershipValidator(false), workspaceStore, templateService(), resourceAccessGuard, false);
    }

    // --- describe_discussion_styles ---

    @Test
    void describeDiscussionStyles_returnsNonEmptyDescription() {
        String result = tools.describe_discussion_styles();

        assertNotNull(result);
        assertFalse(result.isBlank());
        assertTrue(result.contains("ROUND_TABLE"));
        assertTrue(result.contains("PEER_REVIEW"));
        assertTrue(result.contains("DEVIL_ADVOCATE"));
        assertTrue(result.contains("DELPHI"));
        assertTrue(result.contains("DEBATE"));
        assertTrue(result.contains("TASK_FORCE"));
    }

    /**
     * Enumerating the enum rather than listing the styles by hand: the previous
     * test hardcoded six names and stayed green for the whole life of NEGOTIATION,
     * which the tool never described. A caller picks a style from this text, so a
     * style missing from it is a style that effectively does not exist over MCP.
     * Driving the assertion off {@code DiscussionStyle} means the next style added
     * fails here until it is described.
     */
    @Test
    void describeDiscussionStyles_describesEveryDiscussionStyle() {
        String result = tools.describe_discussion_styles();

        for (AgentGroupConfiguration.DiscussionStyle style : AgentGroupConfiguration.DiscussionStyle.values()) {
            assertTrue(result.contains(style.name()), "describe_discussion_styles omits the style " + style.name());
        }
    }

    // --- list_groups ---

    @Test
    void listGroups_returnsDescriptors() throws Exception {
        when(groupStore.readGroupDescriptors("", 0, 20)).thenReturn(List.of(new DocumentDescriptor()));
        when(jsonSerialization.serialize(any())).thenReturn("[{}]");

        String result = tools.list_groups(null, null, null);

        assertNotNull(result);
        verify(groupStore).readGroupDescriptors("", 0, 20);
    }

    @Test
    void listGroups_withFilterAndPaging() throws Exception {
        when(groupStore.readGroupDescriptors("test", 2, 10)).thenReturn(List.of());
        when(jsonSerialization.serialize(any())).thenReturn("[]");

        tools.list_groups("test", "2", "10");

        verify(groupStore).readGroupDescriptors("test", 2, 10);
    }

    @Test
    void listGroups_handlesException() {
        when(groupStore.readGroupDescriptors(any(), anyInt(), anyInt())).thenThrow(new RuntimeException("DB down"));

        String result = tools.list_groups(null, null, null);

        assertTrue(result.contains("error"));
    }

    @Test
    void internalFailure_isNotEchoedToTheClient_butGetsAReference() {
        when(groupStore.readGroupDescriptors(any(), anyInt(), anyInt()))
                .thenThrow(new RuntimeException("Timed out connecting to mongodb://eddi:hunter2@db-internal:27017 collection descriptors"));

        String result = tools.list_groups(null, null, null);

        assertFalse(result.contains("db-internal"), result);
        assertFalse(result.contains("hunter2"), result);
        assertTrue(result.contains("\"errorCode\":\"INTERNAL\""), result);
        assertTrue(result.matches(".*\"reference\":\"[0-9a-f]{8}\".*"), result);
    }

    @Test
    void invalidTasksJson_getsACuratedMessage_notTheParserText() throws Exception {
        when(jsonSerialization.deserialize(eq("{not json"), eq(AgentGroupConfiguration.TaskDefinition[].class)))
                .thenThrow(new JsonParseException(null, "Unexpected character at [Source: ai.labs.eddi.configs.groups.model.TaskDefinition]"));

        String result = tools.create_group("G", null, "a,b", null, null, null, null, null, null, null, "{not json");

        assertTrue(result.contains("Invalid tasks JSON"), result);
        assertFalse(result.contains("ai.labs.eddi"), result);
        assertFalse(result.contains("Unexpected character"), result);
    }

    @Test
    void callerError_isStillDescribed() {
        when(groupStore.createGroup(any())).thenThrow(new IllegalArgumentException("members[1] repeats members[0] ('a')"));

        String result = tools.create_group("G", null, "a,a", null, null, null, null, null, null, null, null);

        assertTrue(result.contains("members[1] repeats members[0]"), result);
    }

    // --- read_group ---

    @Test
    void readGroup_success() throws Exception {
        when(groupStore.getCurrentVersion("g1")).thenReturn(1);
        when(groupStore.readGroup("g1", 1)).thenReturn(new AgentGroupConfiguration());

        tools.read_group("g1", "0");

        verify(groupStore).readGroup("g1", 1);
    }

    @Test
    void readGroup_specificVersion() throws Exception {
        when(groupStore.readGroup("g1", 3)).thenReturn(new AgentGroupConfiguration());

        tools.read_group("g1", "3");

        verify(groupStore).readGroup("g1", 3);
    }

    // --- create_group ---

    @Test
    void createGroup_defaultStyle_usesRoundTable() throws Exception {
        when(groupStore.createGroup(any())).thenReturn(Response.created(URI.create("/groupstore/groups/new-id?version=1")).build());

        String result = tools.create_group("Panel", "desc", "a1,a2", "Alice,Bob", null, null, null, null, null, null, null);

        assertTrue(result.contains("ROUND_TABLE"));
        assertTrue(result.contains("2 members"));

        ArgumentCaptor<AgentGroupConfiguration> captor = ArgumentCaptor.forClass(AgentGroupConfiguration.class);
        verify(groupStore).createGroup(captor.capture());

        var config = captor.getValue();
        assertEquals("Panel", config.getName());
        assertEquals(AgentGroupConfiguration.DiscussionStyle.ROUND_TABLE, config.getStyle());
        assertEquals(2, config.getMembers().size());
        assertEquals("Alice", config.getMembers().get(0).displayName());
        assertEquals("Bob", config.getMembers().get(1).displayName());
        assertEquals(2, config.getMaxRounds());
    }

    @Test
    void createGroup_peerReviewStyle() throws Exception {
        when(groupStore.createGroup(any())).thenReturn(Response.created(URI.create("/groupstore/groups/id?version=1")).build());

        String result = tools.create_group("Review", null, "a1,a2,a3", null, null, null, "mod1", "PEER_REVIEW", "1", null, null);

        assertTrue(result.contains("PEER_REVIEW"));

        ArgumentCaptor<AgentGroupConfiguration> captor = ArgumentCaptor.forClass(AgentGroupConfiguration.class);
        verify(groupStore).createGroup(captor.capture());

        var config = captor.getValue();
        assertEquals(AgentGroupConfiguration.DiscussionStyle.PEER_REVIEW, config.getStyle());
        assertEquals("mod1", config.getModeratorAgentId());
        assertEquals(1, config.getMaxRounds());
    }

    @Test
    void createGroup_withMemberRoles() throws Exception {
        when(groupStore.createGroup(any())).thenReturn(Response.created(URI.create("/groupstore/groups/id?version=1")).build());

        tools.create_group("DA Panel", null, "a1,a2,a3", "Optimist,Pragmatist,Skeptic", "PARTICIPANT,PARTICIPANT,DEVIL_ADVOCATE", null, "mod1",
                "DEVIL_ADVOCATE", null, null, null);

        ArgumentCaptor<AgentGroupConfiguration> captor = ArgumentCaptor.forClass(AgentGroupConfiguration.class);
        verify(groupStore).createGroup(captor.capture());

        var members = captor.getValue().getMembers();
        assertNull(members.get(0).role()); // PARTICIPANT → null (default)
        assertNull(members.get(1).role());
        assertEquals("DEVIL_ADVOCATE", members.get(2).role());
    }

    @Test
    void createGroup_unknownStyle_isRejectedNotSilentlyRoundTable() throws Exception {
        // Used to fall back to ROUND_TABLE without a word: the caller asked for one
        // protocol and got another.
        String result = tools.create_group("Test", null, "a1", null, null, null, null, "INVALID", null, null, null);

        assertTrue(result.startsWith("{\"error\":"), result);
        assertTrue(result.contains("Unknown discussion style 'INVALID'"), result);
        assertTrue(result.contains("TASK_FORCE"), "lists the valid styles: " + result);
        assertTrue(result.contains("BAD_REQUEST"), result);
        verify(groupStore, never()).createGroup(any());
    }

    @Test
    void createGroup_omittedStyle_defaultsToRoundTable() throws Exception {
        when(groupStore.createGroup(any())).thenReturn(Response.created(URI.create("/groupstore/groups/id")).build());

        tools.create_group("Test", null, "a1", null, null, null, null, null, null, null, null);

        ArgumentCaptor<AgentGroupConfiguration> captor = ArgumentCaptor.forClass(AgentGroupConfiguration.class);
        verify(groupStore).createGroup(captor.capture());
        assertEquals(AgentGroupConfiguration.DiscussionStyle.ROUND_TABLE, captor.getValue().getStyle());
        assertEquals(2, captor.getValue().getMaxRounds());
    }

    @Test
    void createGroup_withoutMembers_isAValidationErrorNotANullPointer() throws Exception {
        // memberAgentIds == null threw an NPE whose message is null, which reached the
        // caller as {"error":"null"}.
        String nullMembers = tools.create_group("Test", null, null, null, null, null, null, null, null, null, null);
        String blankMembers = tools.create_group("Test", null, " , ", null, null, null, null, null, null, null, null);

        for (String result : List.of(nullMembers, blankMembers)) {
            assertTrue(result.contains("memberAgentIds is required"), result);
            assertFalse(result.contains("\"null\""), result);
        }
        verify(groupStore, never()).createGroup(any());
    }

    @Test
    void createGroup_withoutName_isAValidationError() throws Exception {
        String result = tools.create_group(" ", null, "a1", null, null, null, null, null, null, null, null);

        assertTrue(result.contains("name is required"), result);
        verify(groupStore, never()).createGroup(any());
    }

    @Test
    void createGroup_serverFailure_doesNotEchoTheExceptionText() throws Exception {
        when(groupStore.createGroup(any())).thenThrow(new RuntimeException("mongodb://admin:secret@db-7:27017 timed out"));

        String result = tools.create_group("Test", null, "a1", null, null, null, null, null, null, null, null);

        assertTrue(result.contains("Failed to create group"), result);
        assertTrue(result.contains("INTERNAL"), result);
        assertFalse(result.contains("secret"), result);
        assertFalse(result.contains("db-7"), result);
    }

    @Test
    void readGroup_missingGroup_isReportedAsNotFound() throws Exception {
        // The store sneaky-throws its checked not-found exception, as the real one
        // does.
        when(groupStore.getCurrentVersion("nope")).thenAnswer(inv -> {
            throw new IResourceStore.ResourceNotFoundException("no resource nope in coll");
        });

        String result = tools.read_group("nope", null);

        assertTrue(result.contains("Failed to read group: not found"), result);
        assertTrue(result.contains("NOT_FOUND"), result);
        assertFalse(result.contains("coll"), result);
    }

    @Test
    void createGroupFromTemplate_invalidArgument_isDescribedToTheCaller() throws Exception {
        // An IllegalArgumentException is the caller's own mistake (an unknown
        // template, a missing role) and stays actionable.
        String result = tools.create_group_from_template("no-such-template", null, "{}");

        assertTrue(result.startsWith("{\"error\":"), result);
        assertTrue(result.contains("no-such-template"), result);
    }

    @Test
    void createGroupFromTemplate_malformedRoleAssignments_isDescribedNotInternal() throws Exception {
        // Unparseable roleAssignments JSON is the caller's mistake too: it must say
        // what did not parse, not answer a fixed INTERNAL message.
        String result = tools.create_group_from_template("research-pod", null, "{not json");

        assertTrue(result.startsWith("{\"error\":\"Failed to create group from template: "), result);
        assertFalse(result.contains("INTERNAL"), result);
        assertTrue(result.contains("roleAssignments is not valid JSON (line 1, column"), "it names the argument and where: " + result);
    }

    @Test
    void createGroupFromTemplate_roleAssignmentsOfTheWrongShape_saySo() throws Exception {
        String result = tools.create_group_from_template("research-pod", null, "[\"a1\"]");

        assertTrue(result.contains("a JSON argument does not have the expected shape"), result);
        assertFalse(result.contains("INTERNAL"), result);
    }

    /**
     * The store refuses an assigned agent the caller may not use (REST answers that
     * with 403). It is the caller's own missing access, not a server failure:
     * FORBIDDEN with the guard's text, never an INTERNAL reference.
     */
    @Test
    void createGroupFromTemplate_storeAccessRefusal_isForbiddenNotInternal() throws Exception {
        when(groupStore.createGroup(any())).thenThrow(new ForbiddenException("You do not have access to agent a1"));
        StringBuilder assignments = new StringBuilder("{");
        for (var role : templateService().find("research-pod").manifest().requiredRoles()) {
            assignments.append(assignments.length() > 1 ? "," : "").append('"').append(role.role()).append("\":\"a1\"");
        }
        assignments.append('}');

        String result = tools.create_group_from_template("research-pod", null, assignments.toString());

        assertTrue(result.contains("\"errorCode\":\"FORBIDDEN\""), result);
        assertTrue(result.contains("You do not have access to agent a1"), result);
        assertFalse(result.contains("INTERNAL"), result);
    }

    @Test
    void createGroup_storeAccessRefusal_isForbiddenNotInternal() {
        when(groupStore.createGroup(any())).thenThrow(new ForbiddenException("You do not have access to agent a1"));

        String result = tools.create_group("Test", null, "a1", null, null, null, null, null, null, null, null);

        assertTrue(result.contains("\"errorCode\":\"FORBIDDEN\""), result);
        assertFalse(result.contains("INTERNAL"), result);
    }

    @Test
    void createGroup_handlesException() {
        when(groupStore.createGroup(any())).thenThrow(new RuntimeException("Insert failed"));

        String result = tools.create_group("Test", null, "a1", null, null, null, null, null, null, null, null);

        assertTrue(result.contains("error"));
    }

    @Test
    void createGroup_withGroupMembers() throws Exception {
        when(groupStore.createGroup(any())).thenReturn(Response.created(URI.create("/groupstore/groups/id?version=1")).build());

        tools.create_group("Meta Panel", null, "g1,g2", "Team A,Team B", null, "GROUP,GROUP", "mod1", "ROUND_TABLE", null, null, null);

        ArgumentCaptor<AgentGroupConfiguration> captor = ArgumentCaptor.forClass(AgentGroupConfiguration.class);
        verify(groupStore).createGroup(captor.capture());

        var members = captor.getValue().getMembers();
        assertEquals(AgentGroupConfiguration.MemberType.GROUP, members.get(0).memberType());
        assertEquals(AgentGroupConfiguration.MemberType.GROUP, members.get(1).memberType());
    }

    @Test
    void describeDiscussionStyles_mentionsNestedGroups() {
        String result = tools.describe_discussion_styles();
        assertTrue(result.contains("Nested Groups"));
        assertTrue(result.contains("GROUP"));
    }

    // --- update_group ---

    @Test
    void updateGroup_success() throws Exception {
        when(jsonSerialization.deserialize(anyString(), eq(AgentGroupConfiguration.class))).thenReturn(new AgentGroupConfiguration());
        when(groupStore.updateGroup(any(), anyInt(), any())).thenReturn(Response.ok().build());

        String result = tools.update_group("g1", "1", "{}");

        assertEquals("Updated group g1", result);
        verify(groupStore).updateGroup(eq("g1"), eq(1), any());
    }

    // --- delete_group ---

    @Test
    void deleteGroup_success() {
        when(groupStore.deleteGroup("g1", 1, false)).thenReturn(Response.ok().build());

        String result = tools.delete_group("g1", "1");

        assertEquals("Deleted group g1", result);
    }

    // --- discuss_with_group ---

    @Test
    void discussWithGroup_success() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc1");
        when(groupConversationService.discuss("g1", "What?", "user1", 0)).thenReturn(gc);
        when(jsonSerialization.serialize(gc)).thenReturn("{\"id\":\"gc1\"}");

        String result = tools.discuss_with_group("g1", "What?", "user1", null);

        assertEquals("{\"id\":\"gc1\"}", result);
        verify(groupConversationService).discuss("g1", "What?", "user1", 0);
    }

    @Test
    void discussWithGroup_defaultsToMcpClient() throws Exception {
        GroupConversation gc = new GroupConversation();
        when(groupConversationService.discuss(any(), any(), any(), anyInt())).thenReturn(gc);

        tools.discuss_with_group("g1", "Q?", null, null);

        verify(groupConversationService).discuss("g1", "Q?", "mcp-client", 0);
    }

    @Test
    void discussWithGroup_handlesException() throws Exception {
        when(groupConversationService.discuss(any(), any(), any(), anyInt())).thenThrow(new RuntimeException("Failed"));

        String result = tools.discuss_with_group("g1", "Q?", null, null);

        assertTrue(result.contains("error"));
    }

    /**
     * rt681 library F4: a documentSplit cost refusal is a CONFLICT with its numbers
     * and the id.
     */
    @Test
    void discussWithGroup_discussionRefused_isConflictWithTheId() throws Exception {
        when(groupConversationService.discuss(any(), any(), any(), anyInt())).thenThrow(new IGroupConversationService.DiscussionRefusedException(
                "gc-42",
                "Document split refused before any model call: the 4 chapter tasks are estimated at $6.28, above protocol.maxCostPerDiscussion of $5.00"));

        String result = tools.discuss_with_group("g1", "Q?", null, null);

        assertTrue(result.contains("\"errorCode\":\"CONFLICT\""), result);
        assertTrue(result.contains("$6.28") && result.contains("$5.00"), result);
        assertTrue(result.contains("\"groupConversationId\":\"gc-42\""), result);
        assertFalse(result.contains("INTERNAL"), result);
    }

    // --- read_group_conversation ---

    @Test
    void readGroupConversation_success() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc1");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);
        when(jsonSerialization.serialize(gc)).thenReturn("{\"id\":\"gc1\"}");

        String result = tools.read_group_conversation("gc1");

        assertEquals("{\"id\":\"gc1\"}", result);
    }

    @Test
    void readGroupConversation_reRedactsTheStoredApprovalContext() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc1");
        var context = new RenderedApprovalContext();
        context.setItems(List.of(new RenderedApprovalContext.Item("Result", "key sk-ant-abcdefghijklmnopqrstuvwxyz0123456789 here", false,
                RenderedApprovalContext.SOURCE_AGENT, null, null)));
        gc.setHitlApprovalContext(context);
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);

        tools.read_group_conversation("gc1");

        var served = ArgumentCaptor.forClass(GroupConversation.class);
        verify(jsonSerialization).serialize(served.capture());
        String text = served.getValue().getHitlApprovalContext().getItems().getFirst().getText();
        assertFalse(text.contains("abcdefghijklmnopqrstuvwxyz0123456789"), text);
    }

    @Test
    void readGroupConversation_handlesException() throws Exception {
        when(groupConversationService.readGroupConversation(any())).thenThrow(new RuntimeException("Not found"));

        String result = tools.read_group_conversation("gc1");

        assertTrue(result.contains("error"));
    }

    // --- list_group_conversations ---

    @Test
    void listGroupConversations_success() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc1");
        when(groupConversationService.listGroupConversations("g1", 0, 20)).thenReturn(List.of(gc));
        when(jsonSerialization.serialize(any())).thenReturn("[{\"id\":\"gc1\"}]");

        String result = tools.list_group_conversations("g1", null, null);

        assertNotNull(result);
        verify(groupConversationService).listGroupConversations("g1", 0, 20);
    }

    @Test
    void listGroupConversations_oversizedPageKeepsConversationIds() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc-big");
        gc.setGroupId("g1");
        gc.setState(GroupConversation.GroupConversationState.IN_PROGRESS);
        gc.setOriginalQuestion("what now?");
        when(groupConversationService.listGroupConversations("g1", 0, 20)).thenReturn(List.of(gc));
        when(jsonSerialization.serialize(any())).thenReturn("[{\"id\":\"gc-big\",\"transcript\":\"" + "x".repeat(150_000) + "\"}]");

        String result = tools.list_group_conversations("g1", null, null);

        assertTrue(result.length() <= 100_000);
        assertTrue(result.contains("gc-big"), "the ID survives so the caller can read the conversation");
        assertTrue(result.contains("IN_PROGRESS"));
        assertTrue(result.contains("what now?"));
        assertFalse(result.contains("xxxxxxxxxx"), "no transcript");
    }

    @Test
    void listGroupConversations_handlesException() throws Exception {
        when(groupConversationService.listGroupConversations(any(), anyInt(), anyInt())).thenThrow(new RuntimeException("DB error"));

        String result = tools.list_group_conversations("g1", null, null);

        assertTrue(result.contains("error"));
    }

    // --- start_group_discussion (async) ---

    @Test
    void startGroupDiscussion_returnsIdAndState() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc-async-1");
        gc.setState(GroupConversation.GroupConversationState.IN_PROGRESS);
        when(groupConversationService.startAndDiscussAsync("g1", "Build it", "user1", null)).thenReturn(gc);
        when(jsonSerialization.serialize(any(Map.class))).thenReturn(
                "{\"groupConversationId\":\"gc-async-1\",\"state\":\"IN_PROGRESS\",\"message\":\"Discussion started.\"}");

        String result = tools.start_group_discussion("g1", "Build it", "user1");

        assertTrue(result.contains("gc-async-1"), "Should contain conversation ID");
        assertTrue(result.contains("IN_PROGRESS"), "Should indicate in-progress state");
        verify(groupConversationService).startAndDiscussAsync("g1", "Build it", "user1", null);

        // Verify the Map passed to serialize contains the right keys
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(jsonSerialization).serialize(captor.capture());
        var map = captor.getValue();
        assertEquals("gc-async-1", map.get("groupConversationId"));
        assertEquals("IN_PROGRESS", map.get("state"));
        assertNotNull(map.get("message"), "Should include polling instructions");
    }

    @Test
    void startGroupDiscussion_defaultsToMcpClient() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc-async-2");
        gc.setState(GroupConversation.GroupConversationState.IN_PROGRESS);
        when(groupConversationService.startAndDiscussAsync(any(), any(), any(), any())).thenReturn(gc);

        tools.start_group_discussion("g1", "Q?", null);

        verify(groupConversationService).startAndDiscussAsync("g1", "Q?", "mcp-client", null);
    }

    /**
     * Email plan v3 §5.3: {@code start_group_discussion} from a tainted MCP request
     * creates the discussion on the request's own thread, where
     * createGroupConversation reads the taint.
     */
    @Test
    void startGroupDiscussion_fromTaintedRequest_createsTheDiscussionTainted() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc-async-t");
        gc.setState(GroupConversation.GroupConversationState.IN_PROGRESS);
        String[] seen = new String[1];
        when(groupConversationService.startAndDiscussAsync(any(), any(), any(), any())).thenAnswer(inv -> {
            seen[0] = TurnOrigin.current();
            return gc;
        });

        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            tools.start_group_discussion("g1", "Q?", "user1");
        }

        assertEquals(TurnOrigin.EMAIL, seen[0]);
    }

    @Test
    void startGroupDiscussion_handlesBlankUserId() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc-async-3");
        gc.setState(GroupConversation.GroupConversationState.IN_PROGRESS);
        when(groupConversationService.startAndDiscussAsync(any(), any(), any(), any())).thenReturn(gc);

        tools.start_group_discussion("g1", "Q?", "  ");

        verify(groupConversationService).startAndDiscussAsync("g1", "Q?", "mcp-client", null);
    }

    @Test
    void startGroupDiscussion_handlesException() throws Exception {
        when(groupConversationService.startAndDiscussAsync(any(), any(), any(), any()))
                .thenThrow(new RuntimeException("connection refused to 10.0.0.7"));

        String result = tools.start_group_discussion("g1", "Q?", null);

        assertTrue(result.contains("Failed to start group discussion"), result);
        // The raw exception text stays in the server log.
        assertFalse(result.contains("10.0.0.7"), result);
    }

    // --- delete_group_conversation ---

    /**
     * delete/followup/continue/close now load the conversation first to enforce the
     * owner check (MCP parity with REST), so the read must be stubbed.
     */
    private void stubConversation(String id) throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId(id);
        when(groupConversationService.readGroupConversation(id)).thenReturn(gc);
    }

    @Test
    void deleteGroupConversation_success() throws Exception {
        stubConversation("gc-del-1");

        tools.delete_group_conversation("gc-del-1");

        verify(groupConversationService).deleteGroupConversation("gc-del-1");
    }

    @Test
    void deleteGroupConversation_returnsConfirmation() throws Exception {
        stubConversation("gc-del-1");

        String result = tools.delete_group_conversation("gc-del-1");

        assertEquals("Deleted group conversation gc-del-1", result);
    }

    @Test
    void deleteGroupConversation_handlesException() throws Exception {
        stubConversation("gc-bad");
        doThrow(new RuntimeException("E11000 at db-internal:27017")).when(groupConversationService).deleteGroupConversation("gc-bad");

        String result = tools.delete_group_conversation("gc-bad");

        assertTrue(result.contains("Failed to delete group conversation"), result);
        assertFalse(result.contains("db-internal"), "an internal failure's text stays in the server log: " + result);
        assertTrue(result.contains("reference"), result);
    }

    // --- execution model (must stay off the Vert.x event loop) ---

    /**
     * These two tests used to assert the presence/absence of {@code @Blocking}.
     * That was asserting the wrong thing, and it became actively wrong twice over.
     * <p>
     * quarkus-mcp-server resolves a {@code @Tool} method's execution model in this
     * order (see {@code McpServerProcessor.executionModel}):
     * {@code @RunOnVirtualThread} → {@code @Blocking} → {@code @NonBlocking} →
     * {@code @Transactional} → {@code hasBlockingSignature()}. That last step
     * treats every non-parameterized return type as blocking, so a
     * {@code String}-returning tool already resolves to {@code WORKER_THREAD} —
     * {@code @Blocking} added nothing. It also means the old "no {@code @Blocking},
     * therefore async" premise was false: {@code
     * start_group_discussion} runs on a worker thread too, for exactly the same
     * reason.
     * <p>
     * The redundant annotations were removed because Quarkus 3.38's
     * {@code ExecutionModelAnnotationsProcessor} rejects them outright, which
     * stopped {@code quarkus:dev} from starting at all. So assert the property that
     * actually keeps these off the event loop: a blocking signature, and no
     * {@code @NonBlocking}.
     */
    @Test
    void discussWithGroup_staysOffTheEventLoop() throws Exception {
        var method = McpGroupTools.class.getMethod("discuss_with_group", String.class, String.class, String.class, String.class);
        assertEquals(String.class, method.getReturnType(),
                "discuss_with_group must keep a non-reactive return type; returning Uni/Multi would make "
                        + "quarkus-mcp-server schedule this blocking work on the Vert.x event loop");
        assertNull(method.getAnnotation(NonBlocking.class),
                "discuss_with_group does blocking work and must never be marked @NonBlocking");
    }

    @Test
    void startGroupDiscussion_staysOffTheEventLoop() throws Exception {
        var method = McpGroupTools.class.getMethod("start_group_discussion", String.class, String.class, String.class);
        assertEquals(String.class, method.getReturnType(),
                "start_group_discussion must keep a non-reactive return type for the same reason");
        assertNull(method.getAnnotation(NonBlocking.class),
                "start_group_discussion must never be marked @NonBlocking");
    }

    /**
     * Regression guard for the dev-mode breakage: re-adding {@code @Blocking} to
     * any MCP tool method makes Quarkus 3.38's lint fail the build, and
     * {@code quarkus:dev} will not start. It buys nothing either — see the note
     * above. Fails here, in the plain unit suite, rather than the next time someone
     * runs dev mode.
     */
    @Test
    void noMcpToolMethodCarriesBlocking() {
        // EVERY class carrying @Tool methods — the javadoc's "any MCP tool method"
        // claim was previously a 3-of-8 sweep, so a @Blocking added to the other
        // five broke quarkus:dev with no unit-test red.
        for (Class<?> toolClass : List.of(McpGroupTools.class, McpHitlTools.class, McpConversationTools.class,
                McpAdminTools.class, McpSetupTools.class, McpMemoryTools.class, McpDocTools.class, McpGdprTools.class)) {
            for (var method : toolClass.getDeclaredMethods()) {
                assertNull(method.getAnnotation(Blocking.class),
                        toolClass.getSimpleName() + "." + method.getName() + " carries @Blocking. It is redundant "
                                + "(a non-reactive return type already resolves to WORKER_THREAD) and Quarkus 3.38's "
                                + "ExecutionModelAnnotationsProcessor rejects it, breaking quarkus:dev.");
            }
        }
    }

    // --- ownership enforcement (MCP must match the REST surface) ---

    /**
     * Builds the tools with auth ON, acting as {@code callerId} with the given
     * roles.
     */
    private McpGroupTools toolsAsUser(String callerId, String role) {
        var identity = mock(SecurityIdentity.class);
        lenient().when(identity.isAnonymous()).thenReturn(false);
        var principal = mock(Principal.class);
        lenient().when(principal.getName()).thenReturn(callerId);
        lenient().when(identity.getPrincipal()).thenReturn(principal);
        lenient().when(identity.hasRole(role)).thenReturn(true);
        return new McpGroupTools(groupStore, groupConversationService, jsonSerialization, strictConfigurationParser(),
                identity, new OwnershipValidator(true), workspaceStore, templateService(), resourceAccessGuard, true);
    }

    /**
     * An admin caller: holds eddi-admin (plus the baseline roles the tools
     * require).
     */
    private McpGroupTools toolsAsAdmin(String callerId) {
        var identity = mock(SecurityIdentity.class);
        lenient().when(identity.isAnonymous()).thenReturn(false);
        var principal = mock(Principal.class);
        lenient().when(principal.getName()).thenReturn(callerId);
        lenient().when(identity.getPrincipal()).thenReturn(principal);
        lenient().when(identity.hasRole(anyString())).thenReturn(true);
        return new McpGroupTools(groupStore, groupConversationService, jsonSerialization, strictConfigurationParser(),
                identity, new OwnershipValidator(true), workspaceStore, templateService(), resourceAccessGuard, true);
    }

    @Test
    void admin_mayActOnAnotherUsersConversation() throws Exception {
        GroupConversation gc = ownedBy("alice");
        when(groupConversationService.followUpWithMember("gc1", "Analyst", "why?")).thenReturn(gc);
        when(jsonSerialization.serialize(gc)).thenReturn("{\"id\":\"gc1\"}");

        // The other half of requireOwnerOrAdmin: an admin is NOT the owner but must
        // pass.
        String result = toolsAsAdmin("root").followup_with_member("gc1", "Analyst", "why?");

        assertFalse(result.contains("Access denied"));
        verify(groupConversationService).followUpWithMember("gc1", "Analyst", "why?");
    }

    @Test
    void admin_seesAllConversationsInTheGroupListing() throws Exception {
        var mine = new GroupConversation();
        mine.setId("gc-mine");
        mine.setUserId("bob");
        var theirs = new GroupConversation();
        theirs.setId("gc-theirs");
        theirs.setUserId("alice");
        when(groupConversationService.listGroupConversations("g1", 0, 20)).thenReturn(List.of(mine, theirs));

        toolsAsAdmin("root").list_group_conversations("g1", null, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GroupConversation>> captor = ArgumentCaptor.forClass(List.class);
        verify(jsonSerialization).serialize(captor.capture());
        assertEquals(2, captor.getValue().size(), "the owner filter must exempt admins");
    }

    @Test
    void namelessCaller_seesNoConversationsInTheGroupListing() throws Exception {
        var theirs = new GroupConversation();
        theirs.setId("gc-theirs");
        theirs.setUserId("alice");
        // A legacy row with no owner must not match a caller with no name.
        var unowned = new GroupConversation();
        unowned.setId("gc-unowned");
        when(groupConversationService.listGroupConversations("g1", 0, 20)).thenReturn(List.of(theirs, unowned));

        String result = toolsAsUser(null, "eddi-viewer").list_group_conversations("g1", null, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GroupConversation>> captor = ArgumentCaptor.forClass(List.class);
        verify(jsonSerialization).serialize(captor.capture());
        assertTrue(captor.getValue().isEmpty(), "a caller with no principal name owns nothing, got: " + result);
        verify(groupConversationService, never()).listGroupConversations(any(), anyInt(), anyInt());
    }

    private GroupConversation ownedBy(String userId) throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc1");
        gc.setUserId(userId);
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);
        return gc;
    }

    @Test
    void followupWithMember_deniedForNonOwner() throws Exception {
        ownedBy("alice");

        String result = toolsAsUser("bob", "eddi-viewer").followup_with_member("gc1", "Analyst", "why?");

        assertTrue(result.contains("Access denied"), "a non-owner must not follow up on someone else's conversation");
        verify(groupConversationService, never()).followUpWithMember(any(), any(), any());
    }

    @Test
    void continueGroupDiscussion_deniedForNonOwner() throws Exception {
        ownedBy("alice");

        String result = toolsAsUser("bob", "eddi-viewer").continue_group_discussion("gc1", "next?");

        assertTrue(result.contains("Access denied"), "a non-owner must not continue someone else's conversation");
        verify(groupConversationService, never()).continueDiscussion(any(), any(), any());
    }

    @Test
    void closeGroupConversation_deniedForNonOwner() throws Exception {
        ownedBy("alice");

        String result = toolsAsUser("bob", "eddi-editor").close_group_conversation("gc1");

        assertTrue(result.contains("Access denied"), "a non-owner must not close someone else's conversation");
        verify(groupConversationService, never()).closeGroupConversation(any());
    }

    @Test
    void readGroupConversation_deniedForNonOwner() throws Exception {
        ownedBy("alice");

        String result = toolsAsUser("bob", "eddi-viewer").read_group_conversation("gc1");

        assertTrue(result.contains("Access denied"), "a non-owner must not read someone else's transcript");
    }

    @Test
    void unownedConversation_refusedToNonAdmin_onEveryTool() throws Exception {
        // L2: a record with no owner is an administrator's alone. The lenient check
        // admitted every CONVERSE-role caller, eddi-viewer included.
        ownedBy(null);
        var viewer = toolsAsUser("bob", "eddi-viewer");
        var editor = toolsAsUser("bob", "eddi-editor");

        assertTrue(viewer.read_group_conversation("gc1").contains("Access denied"));
        assertTrue(viewer.followup_with_member("gc1", "Analyst", "why?").contains("Access denied"));
        assertTrue(viewer.continue_group_discussion("gc1", "next?").contains("Access denied"));
        assertTrue(editor.close_group_conversation("gc1").contains("Access denied"));
        assertTrue(editor.delete_group_conversation("gc1").contains("Access denied"));
        verify(groupConversationService, never()).followUpWithMember(any(), any(), any());
        verify(groupConversationService, never()).continueDiscussion(any(), any(), any());
        verify(groupConversationService, never()).closeGroupConversation(any());
        verify(groupConversationService, never()).deleteGroupConversation(any());
        verify(jsonSerialization, never()).serialize(any());
    }

    @Test
    void unownedConversation_stillReadableByAdmin() throws Exception {
        GroupConversation gc = ownedBy("");
        when(jsonSerialization.serialize(gc)).thenReturn("{\"id\":\"gc1\"}");

        assertFalse(toolsAsAdmin("root").read_group_conversation("gc1").contains("Access denied"));
    }

    @Test
    void deleteGroupConversation_deniedForNonOwner() throws Exception {
        ownedBy("alice");

        String result = toolsAsUser("bob", "eddi-editor").delete_group_conversation("gc1");

        assertTrue(result.contains("Access denied"), "a non-owner must not delete someone else's conversation");
        verify(groupConversationService, never()).deleteGroupConversation(any());
    }

    // --- curated error contract for the post-discussion mutation tools ---
    // The generic catch(Exception) must NOT echo the raw exception text to the MCP
    // caller (info exposure); it returns a stable curated message + INTERNAL code
    // and
    // logs the full throwable server-side. These pin that contract against
    // regression.

    @Test
    void followupWithMember_genericFailure_returnsCuratedErrorNotRawMessage() throws Exception {
        stubConversation("gc1");
        when(groupConversationService.followUpWithMember(eq("gc1"), any(), any()))
                .thenThrow(new RuntimeException("boom-internal-detail-42"));

        String result = tools.followup_with_member("gc1", "Analyst", "why?");

        assertFalse(result.contains("boom-internal-detail-42"),
                "the raw exception message must never reach the MCP caller");
        assertTrue(result.contains("Failed to process follow-up with member"),
                "a stable curated message is returned instead");
        assertTrue(result.contains("\"errorCode\":\"INTERNAL\""),
                "the curated error carries an INTERNAL errorCode");
    }

    @Test
    void lostEmailGate_isReportedWithItsReason() throws Exception {
        stubConversation("gc1");
        when(groupConversationService.continueDiscussion(eq("gc1"), any(), any()))
                .thenThrow(new IGroupConversationService.GroupEmailGateLostException());
        when(groupConversationService.followUpWithMember(eq("gc1"), any(), any()))
                .thenThrow(new IGroupConversationService.GroupEmailGateLostException());

        assertTrue(tools.continue_group_discussion("gc1", "next?").contains("EMAIL_GATE_LOST"));
        assertTrue(tools.followup_with_member("gc1", "Analyst", "why?").contains("EMAIL_GATE_LOST"));
    }

    @Test
    void continueGroupDiscussion_genericFailure_returnsCuratedErrorNotRawMessage() throws Exception {
        stubConversation("gc1");
        when(groupConversationService.continueDiscussion(eq("gc1"), any(), any()))
                .thenThrow(new RuntimeException("boom-internal-detail-42"));

        String result = tools.continue_group_discussion("gc1", "next?");

        assertFalse(result.contains("boom-internal-detail-42"),
                "the raw exception message must never reach the MCP caller");
        assertTrue(result.contains("Failed to continue group discussion"),
                "a stable curated message is returned instead");
        assertTrue(result.contains("\"errorCode\":\"INTERNAL\""),
                "the curated error carries an INTERNAL errorCode");
    }

    @Test
    void continueGroupDiscussion_discussionRefused_isConflictWithTheId() throws Exception {
        stubConversation("gc1");
        when(groupConversationService.continueDiscussion(eq("gc1"), any(), any()))
                .thenThrow(new IGroupConversationService.DiscussionRefusedException("gc1",
                        "Document split refused before any model call: estimated at $6.28, above protocol.maxCostPerDiscussion of $5.00"));

        String result = tools.continue_group_discussion("gc1", "next?");

        assertTrue(result.contains("\"errorCode\":\"CONFLICT\""), result);
        assertTrue(result.contains("$6.28") && result.contains("$5.00"), result);
        assertTrue(result.contains("\"groupConversationId\":\"gc1\""), result);
        assertFalse(result.contains("INTERNAL"), result);
    }

    @Test
    void closeGroupConversation_genericFailure_returnsCuratedErrorNotRawMessage() throws Exception {
        stubConversation("gc1");
        when(groupConversationService.closeGroupConversation("gc1"))
                .thenThrow(new RuntimeException("boom-internal-detail-42"));

        String result = tools.close_group_conversation("gc1");

        assertFalse(result.contains("boom-internal-detail-42"),
                "the raw exception message must never reach the MCP caller");
        assertTrue(result.contains("Failed to close group conversation"),
                "a stable curated message is returned instead");
        assertTrue(result.contains("\"errorCode\":\"INTERNAL\""),
                "the curated error carries an INTERNAL errorCode");
    }

    @Test
    void followupWithMember_allowedForOwner() throws Exception {
        GroupConversation gc = ownedBy("alice");
        when(groupConversationService.followUpWithMember("gc1", "Analyst", "why?")).thenReturn(gc);
        when(jsonSerialization.serialize(gc)).thenReturn("{\"id\":\"gc1\"}");

        String result = toolsAsUser("alice", "eddi-viewer").followup_with_member("gc1", "Analyst", "why?");

        assertEquals("{\"id\":\"gc1\"}", result);
        verify(groupConversationService).followUpWithMember("gc1", "Analyst", "why?");
    }

    // --- owner resolution on creation (the gate must not lock out the creator) ---

    @Test
    void startGroupDiscussion_recordsTheCallerAsOwner_notMcpClient() throws Exception {
        var gc = new GroupConversation();
        gc.setId("gc1");
        when(groupConversationService.startAndDiscussAsync(eq("g1"), eq("Q?"), eq("alice"), isNull()))
                .thenReturn(gc);

        toolsAsUser("alice", "eddi-viewer").start_group_discussion("g1", "Q?", null);

        // If the conversation were owned by the literal "mcp-client", the ownership
        // gate
        // would then deny the creator on every follow-up read/continue/close.
        verify(groupConversationService).startAndDiscussAsync("g1", "Q?", "alice", null);
    }

    @Test
    void startGroupDiscussion_cannotCreateAConversationOwnedByAnotherUser() throws Exception {
        String result = toolsAsUser("bob", "eddi-viewer").start_group_discussion("g1", "Q?", "alice");

        assertTrue(result.contains("Access denied"), "impersonating another owner must be rejected");
        verify(groupConversationService, never()).startAndDiscussAsync(any(), any(), any(), any());
    }

    @Test
    void discussWithGroup_recordsTheCallerAsOwner() throws Exception {
        var gc = new GroupConversation();
        gc.setId("gc1");
        when(groupConversationService.discuss("g1", "Q?", "alice", 0)).thenReturn(gc);

        toolsAsUser("alice", "eddi-viewer").discuss_with_group("g1", "Q?", null, null);

        verify(groupConversationService).discuss("g1", "Q?", "alice", 0);
    }

    // --- listing must be owner-filtered, else the per-conversation gate is
    // pointless ---

    @Test
    @SuppressWarnings("unchecked")
    void listGroupConversations_filtersToTheCallersOwnConversations() throws Exception {
        var mine = new GroupConversation();
        mine.setId("gc-mine");
        mine.setUserId("bob");
        var theirs = new GroupConversation();
        theirs.setId("gc-theirs");
        theirs.setUserId("alice");
        // Even if the store handed back a foreign row, the exact re-check drops it.
        when(groupConversationService.listGroupConversations("g1", "bob", 0, 20)).thenReturn(List.of(mine, theirs));

        toolsAsUser("bob", "eddi-viewer").list_group_conversations("g1", null, null);

        ArgumentCaptor<List<GroupConversation>> captor = ArgumentCaptor.forClass(List.class);
        verify(jsonSerialization).serialize(captor.capture());
        assertEquals(1, captor.getValue().size(), "a non-owner must not see another user's transcript via list");
        assertEquals("gc-mine", captor.getValue().get(0).getId());
        // The owner restriction is in the query, so paging covers only bob's
        // conversations — filtering a fetched page left non-admins short pages.
        verify(groupConversationService, never()).listGroupConversations("g1", 0, 20);
    }

    // --- I13: standing-team backlog ---

    private GroupWorkspace teamWorkspace() throws Exception {
        var workspace = new GroupWorkspace();
        workspace.setId("ws-1");
        workspace.setGroupId("g1");
        var resourceId = mock(IResourceStore.IResourceId.class);
        lenient().when(resourceId.getVersion()).thenReturn(1);
        lenient().when(groupStore.getCurrentResourceId("g1")).thenReturn(resourceId);
        lenient().when(workspaceStore.readOrCreate("g1")).thenReturn(workspace);
        lenient().when(workspaceStore.find("g1")).thenReturn(workspace);
        lenient().when(workspaceStore.casRevision(workspace)).thenReturn(true);
        return workspace;
    }

    @Test
    void addTeamTask_persistsWithPriority() throws Exception {
        var workspace = teamWorkspace();

        String result = tools.add_team_task("g1", "Ship the feature", "with tests", "7", null, null, null, null);

        assertFalse(result.contains("error"), result);
        assertEquals(1, workspace.getBacklog().size());
        assertEquals(7, workspace.getBacklog().getTasks().get(0).priority());
        verify(workspaceStore).casRevision(workspace);
    }

    @Test
    void addTeamTask_backlogCap_isActionable() throws Exception {
        var workspace = teamWorkspace();
        for (int i = 0; i < GroupWorkspace.MAX_BACKLOG_SIZE; i++) {
            workspace.getBacklog().addTask(
                    new TaskItem("Task " + i, "", 0));
        }

        String result = tools.add_team_task("g1", "One more", null, null, null, null, null, null);

        assertTrue(result.contains("complete or delete"), "the cap error says what to do about it: " + result);
        verify(workspaceStore, never()).casRevision(any());
    }

    @Test
    void addTeamTask_blankSubject_errors() throws Exception {
        assertTrue(tools.add_team_task("g1", "  ", null, null, null, null, null, null).contains("error"));
    }

    @Test
    void addTeamTask_lostCas_retriesThenGivesUp() throws Exception {
        teamWorkspace();
        // Each read returns a FRESH document — a re-read must reflect the
        // concurrent writer's state, never this caller's failed mutation.
        when(workspaceStore.readOrCreate("g1")).thenAnswer(inv -> {
            var w = new GroupWorkspace();
            w.setId("ws-1");
            w.setGroupId("g1");
            return w;
        });
        when(workspaceStore.casRevision(any())).thenReturn(false, true);
        assertFalse(tools.add_team_task("g1", "Ship it", null, null, null, null, null, null).contains("error"));
        verify(workspaceStore, times(2)).readOrCreate("g1");

        when(workspaceStore.casRevision(any())).thenReturn(false);
        String result = tools.add_team_task("g1", "Another", null, null, null, null, null, null);
        assertTrue(result.contains("error"), result);
        assertTrue(result.contains("concurrently"), "exhausted retries tell the caller to retry: " + result);
    }

    @Test
    void addTeamTask_oversizedFields_error() throws Exception {
        teamWorkspace();
        String longSubject = "s".repeat(SharedTaskList.MAX_AGENT_TASK_SUBJECT_LENGTH + 1);
        assertTrue(tools.add_team_task("g1", longSubject, null, null, null, null, null, null).contains("error"));
        String longDescription = "d".repeat(SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH + 1);
        assertTrue(tools.add_team_task("g1", "Ok", longDescription, null, null, null, null, null).contains("error"));
        verify(workspaceStore, never()).casRevision(any());
    }

    @Test
    void addTeamTask_duplicateSubject_errors() throws Exception {
        var workspace = teamWorkspace();
        workspace.getBacklog().addTask(new TaskItem("Ship it", "", 0));

        String result = tools.add_team_task("g1", "ship IT", null, null, null, null, null, null);

        assertTrue(result.contains("error"), result);
        assertTrue(result.contains("subject"), "the error names the conflict: " + result);
        assertEquals(1, workspace.getBacklog().size());
        verify(workspaceStore, never()).casRevision(any());
    }

    @Test
    void listTeamBacklog_serializesTasks_andEmptyWithoutWorkspace() throws Exception {
        teamWorkspace();
        tools.add_team_task("g1", "A task", null, null, null, null, null, null);

        tools.list_team_backlog("g1", null);
        verify(jsonSerialization, atLeastOnce()).serialize(any());

        when(workspaceStore.find("g1")).thenReturn(null);
        String result = tools.list_team_backlog("g1", null);
        assertFalse(result.contains("error"), "no workspace is an empty backlog, not an error: " + result);
    }

    /**
     * A parser that defers to this test's {@code jsonSerialization} mock, so the
     * existing {@code when(jsonSerialization.deserialize(...))} stubs keep
     * describing what these dispatch tests are about. Strictness itself is covered
     * by {@code StrictConfigurationParserTest}.
     */
    private StrictConfigurationParser strictConfigurationParser() {
        var parser = mock(StrictConfigurationParser.class);
        try {
            lenient().when(parser.parse(anyString(), any()))
                    .thenAnswer(invocation -> jsonSerialization.deserialize(invocation.getArgument(0), invocation.getArgument(1)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return parser;
    }

    // --- group access gates (H1 / H2d) ---

    @Test
    void discussWithGroup_withoutUse_isRefusedBeforeAnyMemberRuns() throws Exception {
        doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("g1", "group");

        String result = tools.discuss_with_group("g1", "question?", null, null);

        assertTrue(result.contains("Access denied"), result);
        verify(groupConversationService, never()).discuss(any(), any(), any(), anyInt());
    }

    @Test
    void startGroupDiscussion_withoutUse_isRefused() throws Exception {
        doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("g1", "group");

        String result = tools.start_group_discussion("g1", "question?", null);

        assertTrue(result.contains("Access denied"), result);
        verify(groupConversationService, never()).startAndDiscussAsync(any(), any(), any(), any());
    }

    @Test
    void continueGroupDiscussion_withoutUseOnTheGroup_isRefused() throws Exception {
        GroupConversation gc = ownedBy("mcp-client");
        gc.setGroupId("g1");
        doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("g1", "group");

        String result = tools.continue_group_discussion("gc1", "next?");

        assertTrue(result.contains("Access denied"), result);
        verify(groupConversationService, never()).continueDiscussion(any(), any(), any());
        verify(groupConversationService, times(1)).readGroupConversation("gc1");
    }

    @Test
    void followupWithMember_withoutUseOnTheGroup_isRefused() throws Exception {
        // Owning the transcript is not still being allowed to run the group's members.
        GroupConversation gc = ownedBy("mcp-client");
        gc.setGroupId("g1");
        doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("g1", "group");

        String result = tools.followup_with_member("gc1", "Analyst", "why?");

        assertTrue(result.contains("Access denied"), result);
        verify(groupConversationService, never()).followUpWithMember(any(), any(), any());
    }

    @Test
    void addTeamTask_withoutEditOnTheGroup_isRefused() throws Exception {
        var workspace = teamWorkspace();
        when(resourceAccessGuard.hasAccess("g1", AccessLevel.EDIT)).thenReturn(false);

        String result = tools.add_team_task("g1", "Sneak in", null, null, null, null, null, null);

        assertTrue(result.contains("Access denied"), result);
        assertEquals(0, workspace.getBacklog().size());
        verify(workspaceStore, never()).casRevision(any());
    }

    @Test
    void listTeamBacklog_withoutViewOnTheGroup_isRefused() throws Exception {
        teamWorkspace();
        when(resourceAccessGuard.hasAccess("g1", AccessLevel.VIEW)).thenReturn(false);

        String result = tools.list_team_backlog("g1", null);

        assertTrue(result.contains("Access denied"), result);
        verify(workspaceStore, never()).find(any());
    }

    @Test
    void addTeamTask_withBetFields_filesABet_andDueFilterListsIt() throws Exception {
        var workspace = teamWorkspace();

        String added = tools.add_team_task("g1", "Launch post", "d", "1", "a post gets replies", "replies", ">= 5", "2020-01-01");
        tools.add_team_task("g1", "Plain", "d", "1", null, null, null, null);

        assertFalse(added.contains("error"), added);
        assertEquals("replies", workspace.getBacklog().getTasks().get(0).bet().metric());
        var serialized = org.mockito.ArgumentCaptor.forClass(Object.class);
        tools.list_team_backlog("g1", true);
        tools.list_team_backlog("g1", false);
        verify(jsonSerialization, atLeastOnce()).serialize(serialized.capture());
        var values = serialized.getAllValues();
        @SuppressWarnings("unchecked")
        var dueList = (List<TaskItem>) values.get(values.size() - 2);
        @SuppressWarnings("unchecked")
        var allList = (List<TaskItem>) values.get(values.size() - 1);
        assertEquals(List.of("Launch post"), dueList.stream().map(TaskItem::subject).toList());
        assertEquals(2, allList.size());
    }

    @Test
    void addTeamTask_halfABet_isRefusedWithoutWriting() throws Exception {
        var workspace = teamWorkspace();

        String result = tools.add_team_task("g1", "Launch post", "d", "1", "only a hypothesis", null, null, null);

        assertTrue(result.contains("error") && result.contains("reviewDate"), result);
        assertEquals(0, workspace.getBacklog().size());
    }

    /**
     * The question ceilings REST re-checks by hand ({@code GroupQuestionLimits}).
     * An MCP tool calls the service in-process, so no Bean Validation constraint
     * ever sees its arguments: before this, a CONVERSE caller (eddi-viewer
     * included) could fan a multi-megabyte question out to every member in every
     * phase, or start a discussion about nothing. Each refusal comes before any
     * read, access check or service call.
     */
    @Nested
    class QuestionCeilings {

        private final String overLong = "q".repeat(IRestGroupConversation.MAX_QUESTION_CHARS + 1);
        private final String atCeiling = "q".repeat(IRestGroupConversation.MAX_QUESTION_CHARS);

        private void assertBadRequest(String result, String fragment) {
            assertTrue(result.contains("\"errorCode\":\"BAD_REQUEST\""), result);
            assertTrue(result.contains(fragment), result);
        }

        @Test
        void discussWithGroup_overLongOrBlankQuestion_isRefusedBeforeTheService() throws Exception {
            assertBadRequest(tools.discuss_with_group("g1", overLong, null, null), "at most 50000");
            assertBadRequest(tools.discuss_with_group("g1", "   ", null, null), "'question' is required");
            assertBadRequest(tools.discuss_with_group("g1", null, null, null), "'question' is required");
            assertBadRequest(tools.discuss_with_group("g1", "Q?", "u".repeat(IRestGroupConversation.MAX_IDENTIFIER_CHARS + 1), null),
                    "'userId' must be at most");

            verify(groupConversationService, never()).discuss(any(), any(), any(), anyInt());
            verify(resourceAccessGuard, never()).requireUseAccess(any(), any());
        }

        @Test
        void discussWithGroup_questionAtTheCeiling_runs() throws Exception {
            when(groupConversationService.discuss(any(), any(), any(), anyInt())).thenReturn(new GroupConversation());

            tools.discuss_with_group("g1", atCeiling, null, null);

            verify(groupConversationService).discuss("g1", atCeiling, "mcp-client", 0);
        }

        @Test
        void startGroupDiscussion_overLongOrBlankQuestion_isRefusedBeforeTheService() throws Exception {
            assertBadRequest(tools.start_group_discussion("g1", overLong, null), "at most 50000");
            assertBadRequest(tools.start_group_discussion("g1", "", null), "'question' is required");

            verify(groupConversationService, never()).startAndDiscussAsync(any(), any(), any(), any());
        }

        @Test
        void followupWithMember_overLongOrIncompleteArguments_areRefusedBeforeTheConversationIsRead() throws Exception {
            assertBadRequest(tools.followup_with_member("gc1", "Analyst", overLong), "at most 50000");
            assertBadRequest(tools.followup_with_member("gc1", "Analyst", " "), "Both 'question' and 'targetAgentId' are required");
            assertBadRequest(tools.followup_with_member("gc1", null, "why?"), "Both 'question' and 'targetAgentId' are required");
            assertBadRequest(tools.followup_with_member("gc1", "a".repeat(IRestGroupConversation.MAX_IDENTIFIER_CHARS + 1), "why?"),
                    "'targetAgentId' must be at most");

            verify(groupConversationService, never()).readGroupConversation(any());
            verify(groupConversationService, never()).followUpWithMember(any(), any(), any());
        }

        @Test
        void continueGroupDiscussion_overLongOrBlankQuestion_isRefusedBeforeTheConversationIsRead() throws Exception {
            assertBadRequest(tools.continue_group_discussion("gc1", overLong), "at most 50000");
            assertBadRequest(tools.continue_group_discussion("gc1", "\t"), "'question' is required");

            verify(groupConversationService, never()).readGroupConversation(any());
            verify(groupConversationService, never()).continueDiscussion(any(), any(), any());
        }

        @Test
        void continueGroupDiscussion_questionAtTheCeiling_runs() throws Exception {
            stubConversation("gc1");
            when(groupConversationService.continueDiscussion(any(), any(), any())).thenReturn(new GroupConversation());

            tools.continue_group_discussion("gc1", atCeiling);

            verify(groupConversationService).continueDiscussion("gc1", atCeiling, null);
        }
    }
}
